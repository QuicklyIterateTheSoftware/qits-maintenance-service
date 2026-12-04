package eu.wohlben.qits.maintenance.githostsync;

import jakarta.enterprise.context.ApplicationScoped;
import java.nio.file.Path;
import java.util.Optional;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * TEMPORARY (qits-3140, removed in qits-3158): where the two git hosts are, and the switch.
 *
 * <p><b>The sync is off until {@code qits.maintenance.githost-sync.go-url} is set.</b> It has no
 * default: the Go githost is not deployed yet, and its address ({@code
 * https://githost-go.qits.<QITS_DOMAIN>} during the move) comes from the deployment, never from
 * code. Unset, the listener settles every frame and the schedule does nothing.
 */
@ApplicationScoped
public class GithostSyncSettings {

  @ConfigProperty(name = "qits.maintenance.githost-sync.go-url")
  Optional<String> goUrl;

  @ConfigProperty(name = "qits.maintenance.githost-sync.java-url")
  String javaUrl;

  /**
   * The {@code publisher} the Java githost stamps on its events: its Maven {@code
   * groupId:artifactId}, the qits-eventstream default. Every other publisher of the four push
   * events is the Go githost.
   */
  @ConfigProperty(name = "qits.maintenance.githost-sync.java-publisher")
  String javaPublisher;

  /** Where the local bare mirrors live, one per repository. Lost on restart, refilled by fetches. */
  @ConfigProperty(name = "qits.maintenance.githost-sync.work-dir")
  String workDir;

  /** Whether the sync runs at all: only once the Go githost's base url is configured. */
  public boolean enabled() {
    return goUrl.map(String::trim).filter(url -> !url.isEmpty()).isPresent();
  }

  /** A host's base url, with no trailing slash, such as {@code https://githost.qits.example}. */
  public String baseUrl(Side side) {
    String url = side == Side.JAVA ? javaUrl : goUrl.orElse("");
    url = url.trim();
    return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
  }

  /** A repository's id-addressed url on one host: {@code <base>/git/<repoId>}. */
  public String repositoryUrl(Side side, String repoId) {
    return baseUrl(side) + "/git/" + repoId;
  }

  public String javaPublisher() {
    return javaPublisher;
  }

  public Path workDir() {
    return Path.of(workDir);
  }
}

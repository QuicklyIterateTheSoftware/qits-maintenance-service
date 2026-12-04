package eu.wohlben.qits.maintenance.githostsync;

import jakarta.enterprise.context.ApplicationScoped;
import java.nio.file.Path;
import java.util.Optional;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * TEMPORARY (qits-3140, removed in qits-3158): where the two git hosts are, and the switch.
 *
 * <p><b>The sync is off until {@code qits.maintenance.githost-sync.enabled} is true.</b> Both urls
 * have defaults ({@code qits.maintenance.targets.githost-url} and {@code
 * qits.maintenance.targets.githost-go-url}), so the switch is what keeps it inert. Off, the
 * listener settles every frame and the schedule does nothing.
 */
@ApplicationScoped
public class GithostSyncSettings {

  @ConfigProperty(name = "qits.maintenance.githost-sync.enabled", defaultValue = "false")
  boolean enabled;

  @ConfigProperty(name = "qits.maintenance.targets.githost-go-url")
  String goUrl;

  @ConfigProperty(name = "qits.maintenance.targets.githost-url")
  String javaUrl;

  /**
   * The {@code publisher} the Java githost stamps on its events: its Maven {@code
   * groupId:artifactId}, the qits-eventstream default.
   */
  @ConfigProperty(name = "qits.maintenance.githost-sync.java-publisher")
  String javaPublisher;

  /**
   * The {@code publisher} the Go githost stamps on its events: {@code qits-githost-goservice}.
   * Blank, every Go frame is dropped and only the full reconcile copies Go's pushes.
   */
  @ConfigProperty(name = "qits.maintenance.githost-sync.go-publisher")
  Optional<String> goPublisher;

  /** Where the local bare mirrors live, one per repository. Lost on restart, refilled by fetches. */
  @ConfigProperty(name = "qits.maintenance.githost-sync.work-dir")
  String workDir;

  /** Whether the sync runs at all: only when switched on. */
  public boolean enabled() {
    return enabled;
  }

  /** A host's base url, with no trailing slash, such as {@code https://githost.qits.example}. */
  public String baseUrl(Side side) {
    String url = side == Side.JAVA ? javaUrl : goUrl;
    url = url.trim();
    return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
  }

  /** A repository's id-addressed url on one host: {@code <base>/git/<repoId>}. */
  public String repositoryUrl(Side side, String repoId) {
    return baseUrl(side) + "/git/" + repoId;
  }

  /**
   * Which host published a frame, by its {@code publisher}: an explicit allowlist of the two
   * configured ids. Empty for any other publisher, which the listener drops.
   */
  public Optional<Side> publishedBy(String publisher) {
    if (publisher == null || publisher.isBlank()) {
      return Optional.empty();
    }
    if (publisher.equals(javaPublisher)) {
      return Optional.of(Side.JAVA);
    }
    return goPublisher.map(String::trim).filter(publisher::equals).map(go -> Side.GO);
  }

  public Path workDir() {
    return Path.of(workDir);
  }
}

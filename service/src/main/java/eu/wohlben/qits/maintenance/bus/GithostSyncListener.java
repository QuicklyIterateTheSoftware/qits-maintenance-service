package eu.wohlben.qits.maintenance.bus;

import eu.wohlben.qits.eventstream.QitsDurableEventListener;
import eu.wohlben.qits.eventstream.control.CanonicalJson;
import eu.wohlben.qits.eventstream.control.EventFrame;
import eu.wohlben.qits.maintenance.githostsync.GithostSyncQueue;
import eu.wohlben.qits.maintenance.githostsync.GithostSyncSettings;
import eu.wohlben.qits.maintenance.githostsync.Side;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.Set;
import org.jboss.logging.Logger;

/**
 * TEMPORARY (qits-3140, removed in qits-3158): the githost sync's ear. Every push event of either
 * git host queues one ref for {@code githostsync/GithostSync}.
 *
 * <p><b>Which host published it is the frame's {@code publisher}</b> (qits-1770). The Java githost
 * stamps its Maven {@code groupId:artifactId}, {@code eu.wohlben.qits:qits-githost-service}
 * ({@code qits.maintenance.githost-sync.java-publisher}); nothing else on the platform publishes
 * these four events, so any other publisher is the Go githost. A frame with no publisher is older
 * than qits-1770 and is settled. The sync itself compares both hosts, so the publisher only labels
 * the log line: a frame from either host leads to the same three-way compare.
 *
 * <p><b>Nothing over the wire happens in the claim.</b> The frame is queued on the sync's own thread
 * and settled; a restart loses the queue, and the full reconcile finds what it lost.
 *
 * <p>Off (every frame settled, nothing queued) until the Go githost's base url is configured.
 */
@ApplicationScoped
public class GithostSyncListener implements QitsDurableEventListener {

  private static final Logger LOG = Logger.getLogger(GithostSyncListener.class);

  /** This consumption's storage key. <b>Never change it</b>: a consumer id is storage. */
  static final String CONSUMER_ID = "maintenance-githost-sync";

  static final Set<String> SIGNATURES =
      Set.of("SCMPublishCommit", "SCMPublishTag", "SCMDeleteBranch", "SCMDeleteTag");

  /**
   * The fields of the four payloads this listener reads, transcribed from qits-githost-events.
   * {@code branch} on the two branch events, {@code tagName} on the two tag events; {@code oldSha}
   * only on {@code SCMPublishCommit}; {@code sha} is the new tip on a publish and the old tip on a
   * delete.
   */
  public record GithostPushPayload(
      String repoId, String branch, String tagName, String oldSha, String sha) {}

  @Inject GithostSyncSettings settings;

  @Inject GithostSyncQueue queue;

  @Override
  public String consumerId() {
    return CONSUMER_ID;
  }

  @Override
  public Set<String> signatures() {
    return SIGNATURES;
  }

  @Override
  public void onFrame(EventFrame frame) {
    if (!settings.enabled()) {
      return;
    }
    if (frame.publisher() == null || frame.publisher().isBlank()) {
      LOG.debugf("%s %s names no publisher; the githost sync settles it", frame.name(), frame.id());
      return;
    }
    Side side = settings.javaPublisher().equals(frame.publisher()) ? Side.JAVA : Side.GO;
    GithostPushPayload push;
    try {
      push = CanonicalJson.payloadTo(frame.payload(), GithostPushPayload.class);
    } catch (RuntimeException unreadable) {
      LOG.warnf("%s %s carried an unreadable payload: %s", frame.name(), frame.id(), unreadable);
      return;
    }
    String ref = ref(frame.name(), push);
    if (push.repoId() == null || ref == null) {
      LOG.warnf("%s %s names no repository or ref; the githost sync skips it", frame.name(), frame.id());
      return;
    }
    String hint =
        switch (frame.name()) {
          case "SCMPublishCommit" -> push.oldSha();
          case "SCMDeleteBranch", "SCMDeleteTag" -> push.sha();
          default -> null;
        };
    LOG.debugf("githost sync: %s on the %s githost: %s %s", frame.name(), side.wire(), push.repoId(), ref);
    queue.requestRef(push.repoId(), ref, hint);
  }

  /** The full ref name the event is about, or null. */
  static String ref(String signature, GithostPushPayload push) {
    boolean tag = signature.endsWith("Tag");
    String name = tag ? push.tagName() : push.branch();
    if (name == null || name.isBlank()) {
      return null;
    }
    if (name.startsWith("refs/")) {
      return name;
    }
    return (tag ? "refs/tags/" : "refs/heads/") + name;
  }
}

package eu.wohlben.qits.maintenance.bus;

import eu.wohlben.qits.eventstream.QitsDurableEventListener;
import eu.wohlben.qits.eventstream.control.CanonicalJson;
import eu.wohlben.qits.eventstream.control.EventFrame;
import jakarta.enterprise.context.ApplicationScoped;
import java.util.Locale;
import java.util.Set;
import org.jboss.logging.Logger;

/**
 * Consumes qits-projects' {@code ReleaseRequestStateChanged} on {@code state=RELEASED}.
 *
 * <p>Kept registered under {@value #CONSUMER_ID} to preserve the durable consumer watermark after
 * the CI automation engine and {@code StrandedBumpReoffer} were retired (qits-3382).
 */
@ApplicationScoped
public class ReleaseReleasedListener implements QitsDurableEventListener {

  private static final Logger LOG = Logger.getLogger(ReleaseReleasedListener.class);

  /** This consumption's storage key. <b>Never change it</b>: a consumer id is storage. */
  static final String CONSUMER_ID = "maintenance-release-released";

  /** qits-projects' event name — the simple class name of its record. */
  static final String SIGNATURE = "ReleaseRequestStateChanged";

  /** The one state this listener acts on, as {@code ReleaseRequest.State} spells it. */
  static final String RELEASED = "RELEASED";

  /**
   * The {@code ReleaseRequestStateChanged} payload as this listener reads it. Public so {@code
   * bus/EventWireReflection} and the contract test can name it.
   */
  public record ReleasedPayload(
      String releaseRequestId,
      String releaseRequestQualifiedId,
      String repoId,
      String repoName,
      String state,
      String mergedSha) {}

  @Override
  public String consumerId() {
    return CONSUMER_ID;
  }

  @Override
  public Set<String> signatures() {
    return Set.of(SIGNATURE);
  }

  @Override
  public void onFrame(EventFrame frame) {
    ReleasedPayload changed = decode(frame);
    if (changed == null) {
      return;
    }
    String state = trimmed(changed.state());
    if (state == null || !RELEASED.equals(state.toUpperCase(Locale.ROOT))) {
      LOG.debugf(
          "%s %s moved %s to %s, which is not a release; it is settled",
          frame.name(), frame.id(), changed.releaseRequestQualifiedId(), changed.state());
      return;
    }
    String request = trimmed(changed.releaseRequestId());
    String mergedSha = trimmed(changed.mergedSha());
    if (request == null || mergedSha == null) {
      LOG.warnf(
          "%s %s released %s with no (releaseRequestId, mergedSha); it is skipped",
          frame.name(), frame.id(), changed.releaseRequestQualifiedId());
      return;
    }
    LOG.debugf(
        "%s %s released %s at %s; settled",
        frame.name(), frame.id(), changed.releaseRequestQualifiedId(), mergedSha);
  }

  /** Null on anything that will not read as this payload, warned about once, never thrown. */
  private static ReleasedPayload decode(EventFrame frame) {
    try {
      return CanonicalJson.payloadTo(frame.payload(), ReleasedPayload.class);
    } catch (RuntimeException unreadable) {
      LOG.warnf(
          "%s %s carried an unreadable payload: %s",
          frame.name(), frame.id(), unreadable.toString());
      return null;
    }
  }

  private static String trimmed(String value) {
    if (value == null) {
      return null;
    }
    String trimmed = value.trim();
    return trimmed.isEmpty() ? null : trimmed;
  }
}

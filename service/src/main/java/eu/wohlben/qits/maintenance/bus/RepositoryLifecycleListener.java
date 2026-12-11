package eu.wohlben.qits.maintenance.bus;

import eu.wohlben.qits.eventstream.QitsDurableEventListener;
import eu.wohlben.qits.eventstream.control.CanonicalJson;
import eu.wohlben.qits.eventstream.control.EventFrame;
import eu.wohlben.qits.maintenance.automation.UndeclaredRequestWithdrawal;
import eu.wohlben.qits.maintenance.entity.MtRepository;
import eu.wohlben.qits.maintenance.model.ScanScope;
import eu.wohlben.qits.maintenance.persistence.MaintenanceStore;
import eu.wohlben.qits.maintenance.scan.ScanService;
import eu.wohlben.qits.maintenance.scan.ScanTrigger;
import eu.wohlben.qits.maintenance.work.WorkQueue;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.jboss.logging.Logger;

/**
 * <b>Immediate event-driven cleanup on repository lifecycle transitions</b> (qits-3743, qits-3727):
 * reacts to {@code RepositoryArchived}, {@code RepositoryUnarchived}, {@code RepositoryDeleted} and
 * {@code RepositoryRenamed} without waiting for the nightly full scan.
 *
 * <ul>
 *   <li>{@code RepositoryArchived}: immediately marks the repository {@code ARCHIVED}, renames the
 *       row to {@code newName} when needed without colliding, deletes its {@code mt_pact_edge} (as
 *       consumer for both {@code oldName} and {@code newName}), {@code mt_pin}, {@code mt_group},
 *       {@code mt_gitlink_pin}, and {@code mt_main_pin}, and queues withdrawal of any open
 *       maintenance-only bump requests on {@link WorkQueue} (never HTTP inside the claim).
 *   <li>{@code RepositoryDeleted}: immediately marks the repository {@code ABSENT} and deletes its
 *       {@code mt_pact_edge} (as consumer), {@code mt_pin}, {@code mt_group}, {@code
 *       mt_gitlink_pin}, and {@code mt_main_pin}.
 *   <li>{@code RepositoryUnarchived}: renames the row back to {@code newName}, moves its status out
 *       of {@code ARCHIVED}, and queues an immediate single-repository scan so its pins and pact
 *       edges come back right away.
 *   <li>{@code RepositoryRenamed}: if an active row exists for {@code oldName} or {@code
 *       repositoryId}, retires it as {@code ABSENT} (dropping its cached pins/groups/pacts) and
 *       queues a single-repository scan for {@code newName}.
 * </ul>
 *
 * <p><b>Its own consumer id, and a NEW one</b>: {@value #CONSUMER_ID} initializes at the head of
 * the log so existing watermarks are untouched. Poison payloads (unreadable JSON or frames naming
 * no repository) are logged at WARN and settled; store errors are left to throw so the claim rolls
 * back and the event stays owed.
 */
@ApplicationScoped
public class RepositoryLifecycleListener implements QitsDurableEventListener {

  private static final Logger LOG = Logger.getLogger(RepositoryLifecycleListener.class);

  /** This consumption's storage key. <b>Never change it</b>: a consumer id is storage. */
  static final String CONSUMER_ID = "maintenance-repository-lifecycle";

  static final String ARCHIVED_SIGNATURE = "RepositoryArchived";
  static final String UNARCHIVED_SIGNATURE = "RepositoryUnarchived";
  static final String DELETED_SIGNATURE = "RepositoryDeleted";
  static final String RENAMED_SIGNATURE = "RepositoryRenamed";

  /** Transcribed {@code RepositoryArchived} wire payload. */
  public record RepositoryArchivedPayload(
      String projectId, String repositoryId, String oldName, String newName, String archivedAt) {}

  /** Transcribed {@code RepositoryUnarchived} wire payload. */
  public record RepositoryUnarchivedPayload(
      String projectId,
      String repositoryId,
      String oldName,
      String newName,
      String unarchivedAt) {}

  /** Transcribed {@code RepositoryDeleted} wire payload. */
  public record RepositoryDeletedPayload(
      String projectId, String repositoryId, String name, String deletedAt) {}

  /** Transcribed {@code RepositoryRenamed} wire payload. */
  public record RepositoryRenamedPayload(
      String projectId, String repositoryId, String oldName, String newName, String renamedAt) {}

  @Inject MaintenanceStore store;

  @Inject ScanService scans;

  @Inject UndeclaredRequestWithdrawal withdrawals;

  @Inject WorkQueue queue;

  @Override
  public String consumerId() {
    return CONSUMER_ID;
  }

  @Override
  public Set<String> signatures() {
    return Set.of(
        ARCHIVED_SIGNATURE, UNARCHIVED_SIGNATURE, DELETED_SIGNATURE, RENAMED_SIGNATURE);
  }

  @Override
  public void onFrame(EventFrame frame) {
    switch (frame.name()) {
      case ARCHIVED_SIGNATURE -> onArchived(frame);
      case UNARCHIVED_SIGNATURE -> onUnarchived(frame);
      case DELETED_SIGNATURE -> onDeleted(frame);
      case RENAMED_SIGNATURE -> onRenamed(frame);
      default ->
          LOG.debugf("%s %s is not a signature this listener acts on", frame.name(), frame.id());
    }
  }

  private void onArchived(EventFrame frame) {
    RepositoryArchivedPayload payload = decode(frame, RepositoryArchivedPayload.class);
    if (payload == null) {
      return;
    }
    String projectId = trimmed(payload.projectId());
    String repositoryId = trimmed(payload.repositoryId());
    String oldName = trimmed(payload.oldName());
    String newName = trimmed(payload.newName());
    if (repositoryId == null && oldName == null && newName == null) {
      LOG.warnf(
          "%s %s names neither a repositoryId nor a repository name; it is settled",
          frame.name(), frame.id());
      return;
    }
    Optional<MtRepository> archived =
        store.archiveRepository(
            projectId,
            repositoryId,
            oldName,
            newName,
            ScanService.ARCHIVED_IN_THE_CATALOG,
            Instant.now());
    if (archived.isPresent()) {
      MtRepository row = archived.get();
      LOG.infof(
          "%s %s archived %s (was %s, id %s); cleared cached pins/pacts and queued withdrawal",
          frame.name(), frame.id(), row.name, oldName, repositoryId);
      // Queued off the claim transaction: never hold a durable claim open across an HTTP call.
      queue.submit(
          "withdraw main-only requests of archived " + row.name,
          () -> withdrawals.withdrawArchived(row));
    }
  }

  private void onDeleted(EventFrame frame) {
    RepositoryDeletedPayload payload = decode(frame, RepositoryDeletedPayload.class);
    if (payload == null) {
      return;
    }
    String repositoryId = trimmed(payload.repositoryId());
    String name = trimmed(payload.name());
    if (repositoryId == null && name == null) {
      LOG.warnf(
          "%s %s names neither a repositoryId nor a repository name; it is settled",
          frame.name(), frame.id());
      return;
    }
    List<String> marked =
        store.deleteRepository(
            repositoryId, name, ScanService.DROPPED_FROM_THE_CATALOG, Instant.now());
    LOG.infof(
        "%s %s deleted %s (id %s); marked ABSENT and cleared cached pins/pacts for %s",
        frame.name(), frame.id(), name, repositoryId, marked);
  }

  private void onUnarchived(EventFrame frame) {
    RepositoryUnarchivedPayload payload = decode(frame, RepositoryUnarchivedPayload.class);
    if (payload == null) {
      return;
    }
    String projectId = trimmed(payload.projectId());
    String repositoryId = trimmed(payload.repositoryId());
    String oldName = trimmed(payload.oldName());
    String newName = trimmed(payload.newName());
    if (repositoryId == null && oldName == null && newName == null) {
      LOG.warnf(
          "%s %s names neither a repositoryId nor a repository name; it is settled",
          frame.name(), frame.id());
      return;
    }
    String targetName =
        store.unarchiveRepository(
            projectId,
            repositoryId,
            oldName,
            newName,
            "unarchived; scan queued",
            Instant.now());
    if (targetName == null) {
      return;
    }
    if (store.scanPending(targetName)) {
      LOG.debugf(
          "%s %s unarchived %s, and a scan of it is already queued or running",
          frame.name(), frame.id(), targetName);
      return;
    }
    UUID scanId = scans.request(ScanScope.INTERNAL, targetName, ScanTrigger.EVENT);
    LOG.infof(
        "%s %s unarchived %s (was %s, id %s); queued scan %s",
        frame.name(), frame.id(), targetName, oldName, repositoryId, scanId);
  }

  private void onRenamed(EventFrame frame) {
    RepositoryRenamedPayload payload = decode(frame, RepositoryRenamedPayload.class);
    if (payload == null) {
      return;
    }
    String repositoryId = trimmed(payload.repositoryId());
    String oldName = trimmed(payload.oldName());
    String newName = trimmed(payload.newName());
    if (repositoryId == null && oldName == null) {
      LOG.warnf(
          "%s %s names neither a repositoryId nor oldName; it is settled",
          frame.name(), frame.id());
      return;
    }
    boolean retired =
        store.retireRenamedRepository(
            repositoryId, oldName, newName, ScanService.DROPPED_FROM_THE_CATALOG, Instant.now());
    if (!retired) {
      LOG.debugf(
          "%s %s renamed %s -> %s (id %s), with no active row to retire",
          frame.name(), frame.id(), oldName, newName, repositoryId);
      return;
    }
    if (newName == null || store.scanPending(newName)) {
      LOG.infof(
          "%s %s retired renamed %s -> %s (id %s)",
          frame.name(), frame.id(), oldName, newName, repositoryId);
      return;
    }
    UUID scanId = scans.request(ScanScope.INTERNAL, newName, ScanTrigger.EVENT);
    LOG.infof(
        "%s %s retired renamed %s -> %s (id %s); queued scan %s",
        frame.name(), frame.id(), oldName, newName, repositoryId, scanId);
  }

  private static <P> P decode(EventFrame frame, Class<P> type) {
    try {
      return CanonicalJson.payloadTo(frame.payload(), type);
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

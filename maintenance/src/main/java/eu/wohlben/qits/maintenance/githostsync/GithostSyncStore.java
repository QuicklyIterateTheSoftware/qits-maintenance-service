package eu.wohlben.qits.maintenance.githostsync;

import eu.wohlben.qits.db.DbRetry;
import eu.wohlben.qits.maintenance.persistence.MaintenanceStore;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.control.ActivateRequestContext;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * TEMPORARY (qits-3140, removed in qits-3158): {@link SyncState} in the two V35 tables.
 *
 * <p>Native SQL on {@link MaintenanceStore}'s entity manager, with no entity: the tables go with the
 * sync, and an entity would put them on the exposure map for the few weeks they live. Every method
 * is its own {@code DbRetry.inNewTx}, the store's rule. Only the sync's own thread calls it, never a
 * bus claim.
 */
@ApplicationScoped
public class GithostSyncStore implements SyncState {

  @Inject MaintenanceStore store;

  @Override
  @ActivateRequestContext
  public Optional<String> base(String repoId, String ref) {
    return DbRetry.inNewTx(
        "read the githost sync base of " + repoId + " " + ref,
        () -> {
          List<?> rows =
              em().createNativeQuery(
                      "select sha from mt_githost_sync_ref where repo_id = ?1 and ref = ?2")
                  .setParameter(1, repoId)
                  .setParameter(2, ref)
                  .getResultList();
          return rows.isEmpty() ? Optional.empty() : Optional.of((String) rows.get(0));
        });
  }

  @Override
  @ActivateRequestContext
  public void agreed(String repoId, String ref, String sha) {
    DbRetry.runInNewTx(
        "record the githost sync base of " + repoId + " " + ref,
        () -> {
          em().createNativeQuery(
                  "delete from mt_githost_sync_conflict where repo_id = ?1 and ref = ?2")
              .setParameter(1, repoId)
              .setParameter(2, ref)
              .executeUpdate();
          if (sha == null) {
            em().createNativeQuery("delete from mt_githost_sync_ref where repo_id = ?1 and ref = ?2")
                .setParameter(1, repoId)
                .setParameter(2, ref)
                .executeUpdate();
          } else {
            em().createNativeQuery(
                    "insert into mt_githost_sync_ref (repo_id, ref, sha, synced_at)"
                        + " values (?1, ?2, ?3, ?4) on conflict (repo_id, ref)"
                        + " do update set sha = excluded.sha, synced_at = excluded.synced_at")
                .setParameter(1, repoId)
                .setParameter(2, ref)
                .setParameter(3, sha)
                .setParameter(4, Instant.now())
                .executeUpdate();
          }
        });
  }

  @Override
  @ActivateRequestContext
  public Optional<Conflict> conflict(String repoId, String ref) {
    return DbRetry.inNewTx(
        "read the githost sync conflict of " + repoId + " " + ref,
        () -> {
          List<?> rows =
              em().createNativeQuery(
                      "select java_sha, go_sha from mt_githost_sync_conflict"
                          + " where repo_id = ?1 and ref = ?2")
                  .setParameter(1, repoId)
                  .setParameter(2, ref)
                  .getResultList();
          if (rows.isEmpty()) {
            return Optional.empty();
          }
          Object[] row = (Object[]) rows.get(0);
          return Optional.of(new Conflict((String) row[0], (String) row[1]));
        });
  }

  @Override
  @ActivateRequestContext
  public void conflicted(
      String repoId, String ref, String javaSha, String goSha, String reason, String ticket) {
    DbRetry.runInNewTx(
        "record the githost sync conflict of " + repoId + " " + ref,
        () ->
            em().createNativeQuery(
                    "insert into mt_githost_sync_conflict"
                        + " (repo_id, ref, java_sha, go_sha, reason, ticket, reported_at)"
                        + " values (?1, ?2, ?3, ?4, ?5, ?6, ?7) on conflict (repo_id, ref) do update"
                        + " set java_sha = excluded.java_sha, go_sha = excluded.go_sha,"
                        + " reason = excluded.reason, ticket = excluded.ticket,"
                        + " reported_at = excluded.reported_at")
                .setParameter(1, repoId)
                .setParameter(2, ref)
                .setParameter(3, javaSha)
                .setParameter(4, goSha)
                .setParameter(5, reason.length() > 1024 ? reason.substring(0, 1024) : reason)
                .setParameter(6, ticket)
                .setParameter(7, Instant.now())
                .executeUpdate());
  }

  private EntityManager em() {
    return store.getEntityManager();
  }
}

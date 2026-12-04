package eu.wohlben.qits.maintenance.githostsync;

import io.quarkus.runtime.ShutdownEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import eu.wohlben.qits.maintenance.catalog.CatalogEntry;
import eu.wohlben.qits.maintenance.catalog.CatalogReader;
import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.jboss.logging.Logger;

/**
 * TEMPORARY (qits-3140, removed in qits-3158): the githost sync's one thread.
 *
 * <p>Its own thread, not {@code WorkQueue}'s: a first copy of every repository takes long, and the
 * scans and bumps must not wait behind it. One thread, because the local mirrors are not safe to
 * share. The queue is in memory: what a restart loses, the next full reconcile finds.
 *
 * <p>Everything here does nothing while {@link GithostSyncSettings#enabled()} is false, which is
 * until the Go githost's base url is configured.
 */
@ApplicationScoped
public class GithostSyncQueue {

  private static final Logger LOG = Logger.getLogger(GithostSyncQueue.class);

  @Inject GithostSyncSettings settings;

  @Inject ServiceBearer credential;

  @Inject CatalogReader catalog;

  @Inject GithostSyncStore store;

  @Inject TicketConflictReporter conflicts;

  /** What is queued and not started yet, so a burst of events for one ref is one sync. */
  private final Set<String> pending = ConcurrentHashMap.newKeySet();

  private volatile ExecutorService executor;

  private volatile GithostSync sync;

  /** Queues one ref after an event. */
  public void requestRef(String repoId, String ref) {
    if (!settings.enabled()) {
      return;
    }
    String key = repoId + " " + ref;
    if (!pending.add(key)) {
      return;
    }
    executor()
        .submit(
            () -> {
              pending.remove(key);
              try {
                Optional<Repo> repo = repo(repoId);
                if (repo.isEmpty()) {
                  LOG.infof("githost sync: %s is not in the catalog; %s waits", repoId, ref);
                  return;
                }
                sync().syncRef(repo.get(), ref);
              } catch (IOException | RuntimeException e) {
                LOG.warnf("githost sync of %s %s failed: %s", repoId, ref, e.toString());
              }
            });
  }

  /** Queues the full reconcile of every repository on both hosts. */
  public void requestReconcile() {
    if (!settings.enabled() || !pending.add("reconcile")) {
      return;
    }
    executor()
        .submit(
            () -> {
              pending.remove("reconcile");
              try {
                CatalogReader.Result read = catalog.read();
                if (!read.ok()) {
                  LOG.warnf("githost sync reconcile skipped: %s", read.error());
                  return;
                }
                sync().reconcile(repos(read.entries()));
              } catch (RuntimeException e) {
                LOG.warnf("githost sync reconcile failed: %s", e.toString());
              }
            });
  }

  private synchronized ExecutorService executor() {
    if (executor == null) {
      executor =
          Executors.newSingleThreadExecutor(
              runnable -> {
                Thread thread = new Thread(runnable, "githost-sync");
                thread.setDaemon(true);
                return thread;
              });
    }
    return executor;
  }

  private GithostSync sync() {
    if (sync == null) {
      sync =
          new GithostSync(
              new GitMirror(settings.workDir(), settings::repositoryUrl, credential),
              store,
              conflicts);
    }
    return sync;
  }

  /** One repository by the storage id an event carries, from qits-projects' catalog. */
  private Optional<Repo> repo(String repoId) {
    CatalogReader.Result read = catalog.read();
    if (!read.ok()) {
      LOG.warnf("githost sync: %s", read.error());
      return Optional.empty();
    }
    return repos(read.entries()).stream().filter(r -> r.id().equals(repoId)).findFirst();
  }

  /** The catalog's repositories that carry a row id: the key the sync state is stored under. */
  static List<Repo> repos(List<CatalogEntry> entries) {
    return entries.stream()
        .filter(e -> e.catalogId() != null)
        .map(e -> new Repo(e.catalogId(), e.project(), e.name()))
        .toList();
  }

  void onStop(@Observes ShutdownEvent event) {
    ExecutorService running = executor;
    if (running != null) {
      running.shutdownNow();
    }
  }
}

package eu.wohlben.qits.maintenance.githostsync;

import io.quarkus.runtime.ShutdownEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.io.IOException;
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

  @Inject SyncCredential credential;

  @Inject HttpHostAdmin admin;

  @Inject GithostSyncStore store;

  @Inject TicketConflictReporter conflicts;

  /** What is queued and not started yet, so a burst of events for one ref is one sync. */
  private final Set<String> pending = ConcurrentHashMap.newKeySet();

  private volatile ExecutorService executor;

  private volatile GithostSync sync;

  /** Queues one ref after an event; {@code hint} is its value before the event, or null. */
  public void requestRef(String repoId, String ref, String hint) {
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
                sync().syncRef(repoId, ref, hint);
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
                sync().reconcile();
              } catch (IOException | RuntimeException e) {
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
      GitMirror.Credential bearer =
          new GitMirror.Credential() {
            @Override
            public String token() throws IOException {
              return credential.token();
            }

            @Override
            public void refused() {
              credential.refused();
            }
          };
      sync =
          new GithostSync(
              new GitMirror(settings.workDir(), settings::repositoryUrl, bearer),
              admin,
              store,
              conflicts);
    }
    return sync;
  }

  void onStop(@Observes ShutdownEvent event) {
    ExecutorService running = executor;
    if (running != null) {
      running.shutdownNow();
    }
  }
}

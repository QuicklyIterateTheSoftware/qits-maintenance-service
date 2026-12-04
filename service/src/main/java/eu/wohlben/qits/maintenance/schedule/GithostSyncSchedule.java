package eu.wohlben.qits.maintenance.schedule;

import eu.wohlben.qits.maintenance.githostsync.GithostSyncQueue;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * TEMPORARY (qits-3140, removed in qits-3158): the githost sync's full reconcile, two minutes after
 * boot and then every {@code qits.maintenance.githost-sync.reconcile-every}. The first run copies
 * every repository; later runs catch what an event missed. Does nothing until the Go githost's base
 * url is configured.
 */
@ApplicationScoped
public class GithostSyncSchedule {

  @Inject GithostSyncQueue queue;

  @Scheduled(
      every = "${qits.maintenance.githost-sync.reconcile-every}",
      delayed = "2m",
      concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
  void onSchedule() {
    queue.requestReconcile();
  }
}

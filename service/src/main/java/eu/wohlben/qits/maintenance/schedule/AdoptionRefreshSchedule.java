package eu.wohlben.qits.maintenance.schedule;

import eu.wohlben.qits.maintenance.control.LatestAdoptionCache;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

/**
 * Keeps the held latest-adoption answers current (qits-3653): every tick recomputes the ones a
 * write made stale, and once a night all of them, in case a write was never counted.
 */
@ApplicationScoped
public class AdoptionRefreshSchedule {

  private static final Logger LOG = Logger.getLogger(AdoptionRefreshSchedule.class);

  @Inject LatestAdoptionCache cache;

  @Scheduled(
      every = "{qits.maintenance.adoption.refresh-every}",
      concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
  void onTick() {
    refresh(false);
  }

  @Scheduled(
      cron = "{qits.maintenance.adoption.nightly-cron}",
      timeZone = "{qits.maintenance.time-zone}",
      concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
  void onNight() {
    refresh(true);
  }

  private void refresh(boolean all) {
    try {
      int recomputed = cache.refresh(all);
      if (recomputed > 0) {
        LOG.debugf("Recomputed %d latest adoption answer(s).", recomputed);
      }
    } catch (RuntimeException e) {
      // A background chore's failure is a line in the log and a retry on the next tick.
      LOG.errorf(e, "The latest adoption refresh failed; the next one retries.");
    }
  }
}

package eu.wohlben.qits.maintenance.bump;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.List;

/**
 * HOW MUCH CI ROOM THE ESTATE HAS NOW — the one read both dispatchers start runs by (qits-1769,
 * qits-3233).
 *
 * <p>Two reads: qits-system's {@code GET /system/api/targets}, where the leases are granted, and
 * qits-ci's queue. Per connected, unquarantined target, {@link SystemClient.Target#freeCi()} is how
 * many more CI leases qits-system's {@code SlotAllocator} would grant there; the runs qits-ci holds
 * QUEUED claim that room first. A RUNNING run is not subtracted: its lease is in a target's {@code
 * used} already. There is no setting.
 *
 * <p><b>Who yields to whom.</b> The automation dispatch ({@code AutomationService}) sends a CI run
 * per row, so it takes {@link Reading#free(int) free(0)}. The bump dispatcher ({@link
 * BumpDispatcher}) opens release requests, which only make more runs later, so it also subtracts
 * every automation row not yet accepted by qits-ci. A free lease is therefore counted once: an
 * automation waiting for it holds it against the bumps, and a bump never takes it.
 */
@ApplicationScoped
public class CiRoom {

  @Inject CiClient ci;

  @Inject SystemClient system;

  /** One read of both peers. Never throws; an unreadable peer is a {@link Reading} that says so. */
  public Reading read() {
    CiClient.QueueState queue = ci.queue();
    SystemClient.Targets targets = system.targets();
    List<String> unread = new ArrayList<>();
    if (!targets.readable()) {
      unread.add(targets.error());
    }
    if (!queue.readable()) {
      unread.add("qits-ci's queue could not be read (" + queue.error() + ")");
    }
    return new Reading(targets, queue.queued(), unread.isEmpty() ? null : String.join("; ", unread));
  }

  /**
   * What the two peers said.
   *
   * @param targets qits-system's answer
   * @param ciQueued the runs qits-ci holds QUEUED, null when the queue could not be read
   * @param error why either read failed, null when both answered
   */
  public record Reading(SystemClient.Targets targets, Integer ciQueued, String error) {

    /** Whether both peers answered. <b>An unreadable room is not an empty one</b>: it starts nothing. */
    public boolean readable() {
      return error == null;
    }

    /** How many CI leases the connected, unquarantined targets could hold at once. */
    public int capacity() {
      return targets.ciCapacity();
    }

    /** How many more CI leases qits-system would grant now, before anything waiting is subtracted. */
    public int poolFree() {
      return targets.freeCi();
    }

    /**
     * The leases free for a new run: {@code max(0, poolFree − ciQueued − alsoWaiting)}, and 0 when
     * the room could not be read or no target can host CI at all.
     *
     * @param alsoWaiting runs this caller must leave room for besides qits-ci's queue
     */
    public int free(int alsoWaiting) {
      if (!readable() || capacity() == 0) {
        return 0;
      }
      return Math.max(0, poolFree() - ciQueued - alsoWaiting);
    }
  }
}

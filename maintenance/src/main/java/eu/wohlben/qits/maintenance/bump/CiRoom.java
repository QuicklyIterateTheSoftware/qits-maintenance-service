package eu.wohlben.qits.maintenance.bump;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * HOW MUCH CI ROOM THE ESTATE HAS NOW — read from qits-system's {@code GET /system/api/targets},
 * where the leases are granted (qits-1769).
 *
 * <p>Per connected, unquarantined target, {@link SystemClient.Target#freeCi()} is how many more CI
 * leases qits-system's {@code SlotAllocator} would grant there. A RUNNING run is not subtracted: its
 * lease is in a target's {@code used} already. There is no setting.
 */
@ApplicationScoped
public class CiRoom {

  @Inject SystemClient system;

  /** One read of qits-system. Never throws; an unreadable peer is a {@link Reading} that says so. */
  public Reading read() {
    SystemClient.Targets targets = system.targets();
    if (!targets.readable()) {
      return new Reading(targets, null, targets.error());
    }
    return new Reading(targets, 0, null);
  }

  /**
   * What qits-system said.
   *
   * @param targets qits-system's answer
   * @param ciQueued always 0 when readable (legacy field kept for BumpStandingDto compatibility),
   *     null when unreadable
   * @param error why the read failed, null when qits-system answered
   */
  public record Reading(SystemClient.Targets targets, Integer ciQueued, String error) {

    /** Whether qits-system answered. <b>An unreadable room is not an empty one</b>: it starts nothing. */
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
     * The leases free for a new run: {@code max(0, poolFree − alsoWaiting)}, and 0 when the room
     * could not be read or no target can host CI at all.
     *
     * @param alsoWaiting runs this caller must leave room for
     */
    public int free(int alsoWaiting) {
      if (!readable() || capacity() == 0) {
        return 0;
      }
      return Math.max(0, poolFree() - ciQueued - alsoWaiting);
    }
  }
}

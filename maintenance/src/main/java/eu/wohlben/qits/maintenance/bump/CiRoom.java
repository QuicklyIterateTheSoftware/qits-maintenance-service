package eu.wohlben.qits.maintenance.bump;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * HOW MUCH RELEASE ROOM THE ESTATE HAS NOW — read from qits-system's {@code GET
 * /system/api/targets}, where release memory is leased (qits-1769, updated for {@code
 * releaseMemory} in qits-3828).
 *
 * <p>Per connected, unquarantined target, {@link SystemClient.Target#freeRelease()} is how many
 * concurrent maintenance bumps its free {@code releaseMemory} can host (in units of {@link
 * SystemClient#BUMP_MEMORY_MB} MB). Running release steps are not subtracted again: their memory is
 * in {@code releaseMemory.used} already. There is no setting.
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

    /** How many concurrent bumps the connected, unquarantined targets' release memory can hold. */
    public int capacity() {
      return targets.releaseCapacity();
    }

    /** How many more bumps the targets' free release memory can host now. */
    public int poolFree() {
      return targets.freeRelease();
    }

    /**
     * The slots free for a new bump: {@code max(0, poolFree − ciQueued − alsoWaiting)}, and 0 when
     * the room could not be read or no target offers release memory at all.
     *
     * @param alsoWaiting rows this caller must leave room for
     */
    public int free(int alsoWaiting) {
      if (!readable() || capacity() == 0) {
        return 0;
      }
      return Math.max(0, poolFree() - ciQueued - alsoWaiting);
    }
  }
}

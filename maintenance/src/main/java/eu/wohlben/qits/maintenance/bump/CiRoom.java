package eu.wohlben.qits.maintenance.bump;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * HOW MANY MORE RELEASE REQUESTS THE ESTATE TAKES NOW — read from qits-system's {@code GET
 * /system/api/targets} (qits-1769; release memory in qits-3828; requests since qits-4019).
 *
 * <p>Per connected, unquarantined target, {@link SystemClient.Target#freeRequests()} is its
 * {@code requestsAtOnce} (qits-4005) less the requests it holds {@code provisioned}. A bump takes
 * only what is left once every node keeps its reserve for normal development ({@link
 * SystemClient.Target#freeForBumps(int)}).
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

    /** How many release requests the connected, unquarantined targets are given at once. */
    public int capacity() {
      return targets.requestsAtOnce();
    }

    /** How many more release requests those targets take now. */
    public int poolFree() {
      return targets.freeRequests();
    }

    /**
     * The requests free for new bumps: {@code max(0, Σ max(0, free_t − reserve) − ciQueued −
     * alsoWaiting)}, and 0 when the room could not be read or no target takes a release request.
     *
     * @param alsoWaiting requests this caller asked for that no node holds yet
     * @param reserve requests every node keeps free for normal development
     */
    public int free(int alsoWaiting, int reserve) {
      if (!readable() || capacity() == 0) {
        return 0;
      }
      return Math.max(0, targets.freeForBumps(reserve) - ciQueued - alsoWaiting);
    }
  }
}

package eu.wohlben.qits.maintenance.bump;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@link SystemClient.Target}'s release room in REQUESTS (qits-4019): each node's {@code
 * requestsFree}, the figure qits-system's placement admits requests by, and for bumps that less a
 * reserve kept on every node for normal development.
 */
class SystemTargetTest {

  /** A node whose memory and CPUs admit every request its count leaves free. */
  private static SystemClient.Target target(int requestsAtOnce, int provisioned) {
    return target(requestsAtOnce, provisioned, Math.max(0, requestsAtOnce - provisioned));
  }

  private static SystemClient.Target target(int requestsAtOnce, int provisioned, int requestsFree) {
    return new SystemClient.Target(
        "ws-proof",
        true,
        false,
        new SystemClient.ReleaseMemory(
            20000, 4000, 16000, requestsAtOnce, provisioned, requestsFree));
  }

  @Test
  void aTargetWithoutReleaseMemoryOffersNoRoom() {
    SystemClient.Target target = new SystemClient.Target("localhost", true, false, null);
    assertEquals(0, target.requestsAtOnce());
    assertEquals(0, target.provisioned());
    assertEquals(0, target.freeRequests());
    assertEquals(0, target.freeForBumps(0));
    assertEquals(0, target.releaseMemoryTotalMb());
    assertEquals(0, target.releaseMemoryFreeMb());
  }

  @Test
  void theRoomIsWhatQitsSystemsPlacementGives() {
    assertEquals(3, target(3, 0).freeRequests());
    assertEquals(1, target(3, 2).freeRequests());
    assertEquals(0, target(3, 3).freeRequests());
    // Never re-derived from the count: memory or busy CPUs may hold placement below it.
    assertEquals(1, target(6, 2, 1).freeRequests(), "its memory admits one more, not four");
    assertEquals(0, target(6, 0, 0).freeRequests(), "busy CPUs admit none");
  }

  @Test
  void bumpsKeepTheReserveOnEveryNode() {
    assertEquals(2, target(3, 0).freeForBumps(1));
    assertEquals(0, target(3, 2).freeForBumps(1), "the last free request is the reserve");
    assertEquals(1, target(3, 2).freeForBumps(0));
    assertEquals(3, target(3, 0).freeForBumps(-1), "a negative reserve keeps nothing");
  }

  @Test
  void theReserveIsNotLentAcrossNodes() {
    SystemClient.Targets targets =
        new SystemClient.Targets(List.of(target(6, 0), target(3, 3)), null);
    assertEquals(9, targets.requestsAtOnce());
    assertEquals(3, targets.provisioned());
    assertEquals(6, targets.freeRequests());
    assertEquals(5, targets.freeForBumps(1), "the full node keeps no reserve to lend");
    assertEquals(2, targets.releaseTargets());
  }

  @Test
  void zeroTotalOffersNoRoomEvenWithACap() {
    SystemClient.Target zero =
        new SystemClient.Target(
            "zero", true, false, new SystemClient.ReleaseMemory(0, 0, 4000, 2, 0, 2));
    assertEquals(0, zero.requestsAtOnce());
    assertEquals(0, zero.freeRequests());
  }
}

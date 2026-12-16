package eu.wohlben.qits.maintenance.contracts;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.maintenance.bump.SystemClient;
import eu.wohlben.qits.pact.consumer.GoldenInteraction;
import eu.wohlben.qits.pact.consumer.GoldenMasters;
import eu.wohlben.qits.pact.consumer.Trigger;
import java.util.List;

/**
 * <b>What qits-maintenance asks qits-system, and why</b> (qits-1769, qits-3828, qits-4019): {@link
 * SystemClient}'s one read, every target's connection state and release memory with its request
 * cap and provisioned requests, from which the dispatcher counts release room for maintenance bumps.
 *
 * <p>Three states cover all branches of the rule: a connected target offering release memory with
 * an active release lease (whose free release room the gate counts), a connected target offering no
 * release memory ({@code releaseMemory: null}), and a declared, unconnected target (ignored).
 */
final class SystemContract {

  static final GoldenMasters SYSTEM = GoldenMasters.of("qits-system-service", "qits-system");

  static final String A_TARGET_WITH_A_RELEASE_LEASE = "a target with a release lease";
  static final String A_CONNECTED_TARGET_WITH_LEASES = "a connected target with leases";
  static final String A_DECLARED_TARGET = "a declared target";

  /** {@link SystemClient#targets}: what the release room rule reads of each target. */
  static final List<String> TARGET =
      List.of("[].name", "[].connected", "[].quarantined", "[].releaseMemory");

  static final List<PeerRow> ROWS =
      List.of(
          new PeerRow(
              GoldenInteraction.of(
                      Trigger.schedule("BumpDispatcher.tick"),
                      A_TARGET_WITH_A_RELEASE_LEASE,
                      "listTargets")
                  .consumes(TARGET)
                  .anyLength("$"),
              (peers, p) -> {
                SystemClient.Targets targets = peers.system().targets();
                assertTrue(targets.readable(), targets.error());
                assertFalse(targets.eligible().isEmpty(), "the target is connected");
                // The node's request cap is read with what it holds, and the room is what its
                // placement still gives: never more than the difference.
                assertTrue(targets.requestsAtOnce() > 0, "the target takes release requests");
                assertTrue(
                    targets.freeRequests() <= targets.requestsAtOnce() - targets.provisioned());
                assertTrue(targets.releaseMemoryTotalMb() > 0);
              }),
          new PeerRow(
              GoldenInteraction.of(
                      Trigger.schedule("BumpDispatcher.tick"),
                      A_CONNECTED_TARGET_WITH_LEASES,
                      "listTargets")
                  .consumes(TARGET)
                  .anyLength("$"),
              (peers, p) -> {
                SystemClient.Targets targets = peers.system().targets();
                assertTrue(targets.readable(), targets.error());
                assertFalse(targets.eligible().isEmpty(), "the target is connected");
                // Connected target with releaseMemory: null offers no release room.
                assertEquals(0, targets.freeRequests());
                assertEquals(0, targets.requestsAtOnce());
              }),
          new PeerRow(
              GoldenInteraction.of(
                      Trigger.schedule("BumpDispatcher.tick"), A_DECLARED_TARGET, "listTargets")
                  .consumes(TARGET)
                  .anyLength("$"),
              (peers, p) -> {
                SystemClient.Targets targets = peers.system().targets();
                assertTrue(targets.readable(), targets.error());
                assertFalse(targets.targets().isEmpty());
                assertTrue(targets.eligible().isEmpty(), "a declared target is not connected");
                assertEquals(0, targets.requestsAtOnce());
              }));

  static final PeerRow.Contract CONTRACT = new PeerRow.Contract(SYSTEM, ROWS);

  private SystemContract() {}
}

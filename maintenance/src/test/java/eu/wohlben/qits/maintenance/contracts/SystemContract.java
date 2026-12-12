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
 * <b>What qits-maintenance asks qits-system, and why</b> (qits-1769, updated for {@code
 * releaseMemory} in qits-3828): {@link SystemClient}'s one read, every target's connection state
 * and release memory budget, from which the dispatcher counts release room for maintenance bumps.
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

  /** {@link SystemClient#targets}: what the release-memory room rule reads of each target. */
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
                // 8000 MB offered, 4000 MB used, 4000 MB free -> 2 bump slots total, 1 free.
                assertEquals(1, targets.freeRelease());
                assertEquals(2, targets.releaseCapacity());
                assertEquals(8000, targets.releaseMemoryTotalMb());
                assertEquals(4000, targets.releaseMemoryFreeMb());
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
                assertEquals(0, targets.freeRelease());
                assertEquals(0, targets.releaseCapacity());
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
                assertEquals(0, targets.releaseCapacity());
              }));

  static final PeerRow.Contract CONTRACT = new PeerRow.Contract(SYSTEM, ROWS);

  private SystemContract() {}
}

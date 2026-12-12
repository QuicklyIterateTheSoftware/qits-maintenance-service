package eu.wohlben.qits.maintenance.bump;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * {@link SystemClient.Target}'s release room from {@code releaseMemory} (qits-3828): bump capacity
 * and free room are derived from each connected, unquarantined target's release memory in units of
 * {@link SystemClient#BUMP_MEMORY_MB} MB rather than deprecated {@code ci} slots.
 */
class SystemTargetTest {

  private static SystemClient.Target target(int totalMb, int usedMb, int freeMb) {
    return new SystemClient.Target(
        "ws-proof", true, false, new SystemClient.ReleaseMemory(totalMb, usedMb, freeMb));
  }

  @Test
  void aTargetWithoutReleaseMemoryOffersNoRoom() {
    SystemClient.Target target = new SystemClient.Target("localhost", true, false, null);
    assertEquals(0, target.freeRelease());
    assertEquals(0, target.releaseCapacity());
    assertEquals(0, target.releaseMemoryTotalMb());
    assertEquals(0, target.releaseMemoryFreeMb());
  }

  @Test
  void freeAndCapacityAreCountedInBumpMemoryUnits() {
    SystemClient.Target laptop = target(6000, 0, 6000);
    assertEquals(1, laptop.releaseCapacity());
    assertEquals(1, laptop.freeRelease());

    SystemClient.Target wsProof = target(12000, 4000, 8000);
    assertEquals(3, wsProof.releaseCapacity());
    assertEquals(2, wsProof.freeRelease());

    SystemClient.Target workstation = target(24000, 12000, 12000);
    assertEquals(6, workstation.releaseCapacity());
    assertEquals(3, workstation.freeRelease());
  }

  @Test
  void freeBelowOneBumpUnitIsZeroRoom() {
    SystemClient.Target busy = target(12000, 9000, 3000);
    assertEquals(3, busy.releaseCapacity());
    assertEquals(0, busy.freeRelease());
  }

  @Test
  void zeroOrNegativeTotalOffersNoRoomEvenIfFreeIsPositive() {
    SystemClient.Target zero = target(0, 0, 4000);
    assertEquals(0, zero.releaseCapacity());
    assertEquals(0, zero.freeRelease());
  }
}

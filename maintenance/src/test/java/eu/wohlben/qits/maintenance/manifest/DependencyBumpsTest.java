package eu.wohlben.qits.maintenance.manifest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * {@link DependencyBumps} — the standalone {@code dependency-bumps} switch for live repositories
 * (qits-1784, updated qits-3743 to retire {@code repository.archived}).
 */
class DependencyBumpsTest {

  @Test
  void theSwitchDecidesForLiveRepositories() {
    assertEquals(DependencyBumps.ON, DependencyBumps.of(null));
    assertEquals(DependencyBumps.ON, DependencyBumps.of(true));
    assertEquals(new DependencyBumps(false, DependencyBumps.SWITCH), DependencyBumps.of(false));
    assertNull(DependencyBumps.ON.sentence());
    assertTrue(DependencyBumps.of(false).sentence().contains("dependency-bumps: false"));
  }

  @Test
  void storedReadsLegacyAndCurrentRowsCleanly() {
    assertEquals(DependencyBumps.ON, DependencyBumps.stored(true, null));
    assertEquals(
        new DependencyBumps(false, DependencyBumps.SWITCH),
        DependencyBumps.stored(false, DependencyBumps.SWITCH));
    assertEquals(
        new DependencyBumps(false, DependencyBumps.SWITCH),
        DependencyBumps.stored(false, "archived"));
    assertEquals(
        new DependencyBumps(false, DependencyBumps.SWITCH),
        DependencyBumps.stored(false, null));
  }
}

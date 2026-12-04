package eu.wohlben.qits.maintenance.bump;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The release order a bump's base is chosen by (qits-1081): numeric per segment, because the
 * estate's own versions are not zero-padded and a string compare ranks them the wrong way round.
 */
class CalverTest {

  /** The case from the ticket: 17:16:56 is later than 06:18:54, whatever the text says. */
  @Test
  void aLaterTimeOfDayIsNewerThoughItSortsFirstAsText() {
    assertTrue("2026.1007.171656".compareTo("2026.1007.61854") < 0, "the trap, as text");
    assertTrue(Calver.compare("2026.1007.171656", "2026.1007.61854") > 0);
    assertTrue(Calver.compare("2026.1007.61854", "2026.1007.171656") < 0);
  }

  @Test
  void aLaterMonthIsNewerThoughItIsShorter() {
    assertTrue(Calver.compare("2026.1006.40352", "2026.919.120127") > 0);
    assertTrue(Calver.compare("2027.101.1", "2026.1231.235959") > 0);
  }

  @Test
  void equalVersionsAndZeroPaddingCompareEqual() {
    assertEquals(0, Calver.compare("2026.1007.171656", "2026.1007.171656"));
    assertEquals(0, Calver.compare("2026.1007", "2026.1007.0"));
  }

  /**
   * The Go spelling (owner ruling, epic qits-3101): month and day padded INSIDE the date number,
   * the time unpadded, because semver forbids a leading zero.
   */
  @Test
  void aReleaseMapsToItsGoVersionAndBack() {
    assertEquals("v0.20261204.81632", Calver.toGo("2026.1204.81632").orElseThrow());
    assertEquals("v0.20261128.112701", Calver.toGo("2026.1128.112701").orElseThrow());
    assertEquals("v0.20260919.40352", Calver.toGo("2026.919.40352").orElseThrow());
    assertEquals("v0.20260101.0", Calver.toGo("2026.101.0").orElseThrow());

    assertEquals("2026.1204.81632", Calver.fromGo("v0.20261204.81632").orElseThrow());
    assertEquals("2026.919.40352", Calver.fromGo("v0.20260919.40352").orElseThrow());
    assertEquals("2026.101.0", Calver.fromGo("v0.20260101.0").orElseThrow());
  }

  /** A leading zero in the time is not semver, so it is never produced and never read. */
  @Test
  void theTimeIsNeverZeroPadded() {
    assertEquals("v0.20261204.81632", Calver.toGo("2026.1204.081632").orElseThrow());
    assertTrue(Calver.fromGo("v0.20261204.081632").isEmpty());
  }

  @Test
  void whatIsNotAReleaseHasNoGoSpelling() {
    assertTrue(Calver.toGo("1.2.3").isEmpty());
    assertTrue(Calver.toGo("2026.1301.1").isEmpty(), "no thirteenth month");
    assertTrue(Calver.toGo("latest").isEmpty());
    assertTrue(Calver.toGo(null).isEmpty());
    assertTrue(Calver.fromGo("v1.8.0").isEmpty());
    assertTrue(Calver.fromGo("v0.0.0-20260101120000-abcdef123456").isEmpty());
    assertTrue(Calver.fromGo("v0.2026124.1").isEmpty(), "the date is eight digits");
  }

  /** Something the platform did not cut is never chosen over something it did. */
  @Test
  void aNonCalverStringSortsBelowEveryRelease() {
    assertTrue(Calver.compare("latest", "2026.1.1") < 0);
    assertTrue(Calver.compare("2026.1.1", "2026.1.1-rc1") > 0);
    assertTrue(Calver.compare(null, "2026.1.1") < 0);
  }

  @Test
  void theOrderSortsAListOldestFirst() {
    List<String> versions =
        new ArrayList<>(
            List.of("2026.1007.171656", "2026.919.120127", "2026.1007.61854", "2026.1006.40352"));
    versions.sort(Calver.ORDER);
    assertEquals(
        List.of("2026.919.120127", "2026.1006.40352", "2026.1007.61854", "2026.1007.171656"),
        versions);
  }
}

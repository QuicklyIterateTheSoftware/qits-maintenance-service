package eu.wohlben.qits.maintenance.latest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.bootstrap.graph.Ecosystem;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Three ecosystems, three orders, and the rule about which version is offered. */
class VersionOrderTest {

  @Test
  void mavenCalverOrdersByItsSegments() {
    assertTrue(VersionOrder.newer(Ecosystem.MAVEN, "2026.813.161828", "2026.821.1"));
    assertFalse(VersionOrder.newer(Ecosystem.MAVEN, "2026.821.1", "2026.813.161828"));
    assertFalse(VersionOrder.newer(Ecosystem.MAVEN, "2026.821.1", "2026.821.1"));
  }

  @Test
  void aMavenSnapshotIsAPrerelease() {
    assertTrue(VersionOrder.prerelease(Ecosystem.MAVEN, "1.2.3-SNAPSHOT"));
    assertTrue(VersionOrder.prerelease(Ecosystem.MAVEN, "3.35.0.CR1"));
    assertFalse(VersionOrder.prerelease(Ecosystem.MAVEN, "3.34.6"));
  }

  @Test
  void npmRanksAPrereleaseBelowTheSameNumbersWithoutOne() {
    assertTrue(VersionOrder.newer(Ecosystem.NPM, "21.0.0-rc.1", "21.0.0"));
    assertFalse(VersionOrder.newer(Ecosystem.NPM, "21.0.0", "21.0.0-rc.1"));
  }

  @Test
  void npmComparesPrereleaseIdentifiersPartByPart() {
    assertTrue(VersionOrder.newer(Ecosystem.NPM, "1.0.0-alpha", "1.0.0-alpha.1"));
    assertTrue(VersionOrder.newer(Ecosystem.NPM, "1.0.0-alpha.1", "1.0.0-beta"));
    assertTrue(VersionOrder.newer(Ecosystem.NPM, "1.0.0-beta.2", "1.0.0-beta.11"));
  }

  @Test
  void npmComparesNumbersNumericallyRatherThanAsText() {
    assertTrue(VersionOrder.newer(Ecosystem.NPM, "1.0.9", "1.0.10"));
    assertTrue(VersionOrder.newer(Ecosystem.NPM, "1.9.0", "1.10.0"));
  }

  @Test
  void anOciTagThatIsNotAVersionIsNotRanked() {
    // A tag has to START with digits to be a version here. `latest` is a moving reference and
    // `jdk-25` is an upstream's naming, which v1 does not order at all — only qits/* images are
    // looked up, and those are calver.
    assertFalse(VersionOrder.readable(Ecosystem.DOCKER, "latest"));
    assertFalse(VersionOrder.readable(Ecosystem.DOCKER, "main"));
    assertFalse(VersionOrder.readable(Ecosystem.DOCKER, "jdk-25"));
    assertTrue(VersionOrder.readable(Ecosystem.DOCKER, "2026.821.110104"));
    assertTrue(VersionOrder.readable(Ecosystem.DOCKER, "1.2.3-alpine"));
  }

  @Test
  void aLeadingVIsATagConventionAndNotPartOfTheVersion() {
    assertFalse(VersionOrder.newer(Ecosystem.DOCKER, "1.2.3", "v1.2.3"));
    assertTrue(VersionOrder.newer(Ecosystem.DOCKER, "v1.2.3", "1.2.4"));
  }

  @Test
  void theHighestIsTheHighestRELEASE() {
    // A release candidate in this column would, by the pending rule, be offered to nobody with a
    // released pin — and three stable upgrades would sit behind it unreported.
    assertEquals(
        java.util.Optional.of("3.34.6"),
        VersionOrder.highest(Ecosystem.MAVEN, List.of("3.34.5", "3.34.6", "3.35.0.CR1")));
  }

  @Test
  void aPrereleaseIsTheAnswerOnlyWhenThereIsNoReleaseAtAll() {
    assertEquals(
        java.util.Optional.of("1.0.0-rc.2"),
        VersionOrder.highest(Ecosystem.NPM, List.of("1.0.0-rc.1", "1.0.0-rc.2")));
  }

  @Test
  void nothingRankableIsNoAnswerRatherThanAGuess() {
    assertTrue(VersionOrder.highest(Ecosystem.DOCKER, List.of("latest", "main")).isEmpty());
  }

  /**
   * Go orders as semver, and the time part is a number: 06:18:54 (unpadded 61854) is older than
   * 17:16:56 (171656), and a later day wins whatever the time.
   */
  @Test
  void goOrdersTheV0SpellingNumerically() {
    assertTrue(VersionOrder.newer(Ecosystem.GO, "v0.20261007.61854", "v0.20261007.171656"));
    assertTrue(VersionOrder.newer(Ecosystem.GO, "v0.20260919.235959", "v0.20261006.1"));
    assertTrue(VersionOrder.newer(Ecosystem.GO, "v1.8.0", "v1.10.0"));
    assertEquals(
        "v0.20261204.81632",
        VersionOrder.highest(
                Ecosystem.GO, List.of("v0.20261128.112701", "v0.20261204.81632", "v0.20260919.40352"))
            .orElseThrow());
  }

  /**
   * A finalized release names a calver and the registry lists the Go spelling: the two compare as
   * one version, which is what the adoption gate needs.
   */
  @Test
  void goReadsACalverAsItsV0Spelling() {
    assertEquals(
        0,
        VersionOrder.comparator(Ecosystem.GO).compare("2026.1204.81632", "v0.20261204.81632"));
    assertTrue(VersionOrder.newer(Ecosystem.GO, "2026.919.40352", "v0.20261204.81632"));
    assertFalse(VersionOrder.newer(Ecosystem.GO, "2026.1204.81632", "v0.20261128.112701"));
  }

  @Test
  void aGoPseudoVersionIsAPrereleaseAndALeadingZeroIsNoVersion() {
    assertTrue(VersionOrder.prerelease(Ecosystem.GO, "v0.0.0-20260101120000-abcdef123456"));
    assertFalse(VersionOrder.prerelease(Ecosystem.GO, "v0.20261204.81632"));
    assertFalse(VersionOrder.readable(Ecosystem.GO, "v0.20261204.081632"));
    assertTrue(VersionOrder.readable(Ecosystem.GO, "v2.0.0+incompatible"));
  }
}

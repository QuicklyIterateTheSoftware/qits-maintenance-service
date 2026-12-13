package eu.wohlben.qits.maintenance.bump;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

/**
 * {@link ReleaseRequestClient.Listed#verdict()} (qits-1199): a plain REJECTED is not itself a QA
 * verdict, because qits-projects also lands a request there when a pre-run automation fails, before
 * any QA ran — its {@code CI} gate is still PENDING at that point. A CI-rejected request has
 * {@code ciGate} FAILED, and a person's decline comes only after CI passed, {@code ciGate} PASSED,
 * so both of those still count.
 */
class ReleaseRequestClientTest {

  private static ReleaseRequestClient.Listed listed(String state, String ciGate) {
    return new ReleaseRequestClient.Listed("req-1", state, null, ciGate);
  }

  @Test
  void pendingWithAPendingGateIsNotAVerdict() {
    assertFalse(listed("PENDING", "PENDING").verdict());
  }

  @Test
  void anAutomationRejectionWithAPendingGateIsNotAVerdict() {
    assertFalse(listed("REJECTED", "PENDING").verdict());
  }

  @Test
  void aCiRejectionIsAVerdict() {
    assertTrue(listed("REJECTED", "FAILED").verdict());
  }

  @Test
  void aPersonsDeclineAfterCiPassedIsAVerdict() {
    assertTrue(listed("REJECTED", "PASSED").verdict());
  }

  @Test
  void readyWithAPendingGateIsAVerdict() {
    assertTrue(listed("READY", "PENDING").verdict());
  }

  @Test
  void aPassedGateIsAVerdictWhateverTheState() {
    assertTrue(listed("PENDING", "PASSED").verdict());
  }

  /**
   * {@link ReleaseRequestClient.Listed#inFlight()} (qits-1251): RELEASED holds exactly as long as
   * neither the PUBLISH phase nor the DEPLOYMENT gate has FAILED, because a release still going out
   * is what a main-only request opened now would obsolete and re-release with nothing new in it. A
   * FAILED publish or deployment does not hold — such a request stays RELEASED until a person retries
   * it, and a hold would starve bumps for good, so a main-only request overtaking it is the recovery.
   */
  private static ReleaseRequestClient.Listed listedInFlight(
      String state, String publish, String deploymentGate) {
    return new ReleaseRequestClient.Listed("req-1", state, null, null, publish, deploymentGate);
  }

  @Test
  void releasedWithNoPipelineAtAllIsInFlight() {
    assertTrue(listedInFlight("RELEASED", null, null).inFlight());
  }

  @Test
  void releasedWithAPassedOrPendingPublishIsInFlight() {
    assertTrue(listedInFlight("RELEASED", "PASSED", null).inFlight());
    assertTrue(listedInFlight("RELEASED", "PENDING", null).inFlight());
  }

  @Test
  void releasedWithAFailedPublishIsNotInFlight() {
    assertFalse(listedInFlight("RELEASED", "FAILED", null).inFlight());
  }

  @Test
  void releasedWithAFailedDeploymentGateIsNotInFlight() {
    assertFalse(listedInFlight("RELEASED", null, "FAILED").inFlight());
  }

  @Test
  void releasedWithAPassingDeploymentGateIsInFlight() {
    assertTrue(listedInFlight("RELEASED", null, "PASSED").inFlight());
  }

  @Test
  void aNonReleasedStateIsNeverInFlightWhateverThePublishAndTheGateSay() {
    assertFalse(listedInFlight("PENDING", null, null).inFlight());
    assertFalse(listedInFlight("FINALIZED", null, null).inFlight());
    assertFalse(listedInFlight("OBSOLETE", "FAILED", null).inFlight());
    assertFalse(listedInFlight("WITHDRAWN", null, "FAILED").inFlight());
  }

  // --- the fold in flight (qits-3008) -------------------------------------------------------

  private static ReleaseRequestClient.Listed fold(String state, String preRun, String qa) {
    return new ReleaseRequestClient.Listed(
        "req-1", state, "abc", "PENDING", null, null, preRun, qa);
  }

  @Test
  void aRunningPreRunIsAFoldInFlight() {
    assertTrue(fold("PENDING", "RUNNING", "WAITING_FOR_PRE_RUN").foldInFlight());
  }

  @Test
  void aQueuedOrRunningQaRunIsAFoldInFlight() {
    assertTrue(fold("PENDING", "PASSED", "PENDING").foldInFlight());
    assertTrue(fold("PENDING", "PASSED", "RUNNING").foldInFlight());
    assertTrue(fold("PENDING", "WAIVED", "RUNNING").foldInFlight());
  }

  @Test
  void aFoldHeldInFrontOfQaIsNotInFlight() {
    // The pre-run passed and the upstream-in-flight gate holds QA: no run, or the interrupted one.
    assertFalse(fold("PENDING", "PASSED", null).foldInFlight());
    assertFalse(fold("PENDING", "PASSED", "CANCELLED").foldInFlight());
    assertFalse(fold("PENDING", "PENDING", "WAITING_FOR_PRE_RUN").foldInFlight());
  }

  @Test
  void aFinishedOrFailedFoldIsNotInFlight() {
    assertFalse(fold("PENDING", "PASSED", "SUCCESS").foldInFlight());
    assertFalse(fold("PENDING", "FAILED", "WAITING_FOR_PRE_RUN").foldInFlight());
    assertFalse(fold("REJECTED", "PASSED", "FAILED").foldInFlight());
    assertFalse(fold("READY", "PASSED", "RUNNING").foldInFlight());
  }

  @Test
  void aListingWithoutEitherFieldIsNeverInFlight() {
    assertFalse(
        new ReleaseRequestClient.Listed("req-1", "PENDING", "abc", "PENDING").foldInFlight());
  }

  // --- qits-release's shapes (qits-3841) -------------------------------------------------------

  /**
   * FOLDED is qits-release's state for a request whose fold landed and whose gates are settling:
   * it still takes a branch, and it is on its way rather than stalled. Missing it read every such
   * request as closed — the dispatcher opened a second request beside it, and the sweep took it
   * for a request that had stopped.
   */
  @Test
  void aFoldedRequestIsOpenAndOnItsWay() {
    assertTrue(listed("FOLDED", "PENDING").open());
    ReleaseRequestClient.ReleaseState state =
        new ReleaseRequestClient.ReleaseState("FOLDED", null, null);
    assertTrue(state.open());
    assertFalse(state.stalled());
    assertFalse(state.withdrawn());
  }

  @Test
  void aFoldedFoldWithItsPreRunOrQaRunningIsInFlight() {
    assertTrue(fold("FOLDED", "RUNNING", "WAITING_FOR_PRE_RUN").foldInFlight());
    assertTrue(fold("FOLDED", "PASSED", "RUNNING").foldInFlight());
    assertFalse(fold("FOLDED", "PASSED", "SUCCESS").foldInFlight());
  }

  /**
   * qits-release answers no top-level {@code gates}: the CI and DEPLOYMENT gates are on {@code
   * pipeline.gates} (upper case) and the quality gates spell {@code ci} in lower case.
   */
  @Test
  void theGatesAreReadOffQitsReleasesPipelineAndQualityGates() throws Exception {
    ObjectMapper json = new ObjectMapper();
    var pipeline =
        json.readTree(
            "{\"pipeline\":{\"gates\":[{\"kind\":\"AUTOMATIONS\",\"state\":\"PASSED\"},"
                + "{\"kind\":\"CI\",\"state\":\"FAILED\"},"
                + "{\"kind\":\"DEPLOYMENT\",\"state\":\"PENDING\"}]},"
                + "\"qualityGates\":[{\"kind\":\"ci\",\"state\":\"FAILED\"}]}");
    assertEquals("FAILED", ReleaseRequestClient.gate(pipeline, "CI"));
    assertEquals("PENDING", ReleaseRequestClient.gate(pipeline, "DEPLOYMENT"));

    var qualityOnly =
        json.readTree("{\"qualityGates\":[{\"kind\":\"ci\",\"state\":\"PASSED\"}]}");
    assertEquals("PASSED", ReleaseRequestClient.gate(qualityOnly, "CI"));

    var topLevel = json.readTree("{\"gates\":[{\"kind\":\"CI\",\"state\":\"RUNNING\"}]}");
    assertEquals("RUNNING", ReleaseRequestClient.gate(topLevel, "CI"));

    assertNull(ReleaseRequestClient.gate(json.readTree("{\"pipeline\":{\"gates\":[]}}"), "CI"));
    assertNull(ReleaseRequestClient.gate(null, "CI"));
  }
}

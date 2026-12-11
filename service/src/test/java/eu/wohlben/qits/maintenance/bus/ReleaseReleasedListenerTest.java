package eu.wohlben.qits.maintenance.bus;

import static eu.wohlben.qits.maintenance.bus.ForeignEventContractTest.frame;
import static eu.wohlben.qits.maintenance.bus.ForeignEventContractTest.releaseRequestStateChangedPayload;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The release listener keeps its durable consumer registration and settles frames cleanly after the
 * CI automation engine was retired (qits-3382).
 */
class ReleaseReleasedListenerTest {

  private static final String REPO_ID = "daf73ae4-1c9a-4f8e-9a51-0b0d0e0f1234";

  private ReleaseReleasedListener listener;

  @BeforeEach
  void setUp() {
    listener = new ReleaseReleasedListener();
  }

  @Test
  void itSubscribesToTheOneSignatureUnderItsOwnNewStorageKey() {
    assertEquals(Set.of("ReleaseRequestStateChanged"), listener.signatures());
    assertEquals("maintenance-release-released", listener.consumerId());
  }

  @Test
  void releasedAndOtherStatesSettleCleanly() {
    for (String state :
        List.of(
            "PENDING", "READY", "RELEASED", "FINALIZED", "REJECTED", "FAILED", "CONFLICTED",
            "WITHDRAWN", "OBSOLETE")) {
      assertDoesNotThrow(
          () ->
              listener.onFrame(
                  frame(
                      "ReleaseRequestStateChanged",
                      releaseRequestStateChangedPayload(REPO_ID, state, "2026.901.1"))));
    }
  }

  @Test
  void poisonPayloadsAreSettledWithoutThrowing() {
    assertDoesNotThrow(
        () -> {
          listener.onFrame(
              frame(
                  "ReleaseRequestStateChanged",
                  "{\"releaseRequestId\":\"  \",\"state\":\"RELEASED\",\"mergedSha\":\"abc1234\"}"));
          listener.onFrame(
              frame(
                  "ReleaseRequestStateChanged",
                  "{\"releaseRequestId\":\"rr-uuid-1\",\"state\":\"RELEASED\"}"));
          listener.onFrame(frame("ReleaseRequestStateChanged", "not json at all"));
        });
  }
}

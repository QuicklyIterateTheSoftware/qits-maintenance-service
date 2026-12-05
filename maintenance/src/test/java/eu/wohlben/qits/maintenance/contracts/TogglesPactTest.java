package eu.wohlben.qits.maintenance.contracts;

import static org.junit.jupiter.api.Assertions.assertEquals;

import eu.wohlben.qits.maintenance.githost.GithostGoSwitch;
import eu.wohlben.qits.maintenance.githost.GithostGoSwitches;
import eu.wohlben.qits.pact.consumer.ConsumerPact;
import eu.wohlben.qits.pact.consumer.GoldenInteraction;
import eu.wohlben.qits.pact.consumer.GoldenMasters;
import eu.wohlben.qits.pact.consumer.Trigger;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/**
 * <b>What qits-maintenance asks qits-toggles</b> (epic qits-3133): {@link GithostGoSwitch}'s read
 * of each githost toggle it follows, one row per slug. Each row names the concrete slug in its
 * path, so qits-toggles' retirement run sees the toggle in use. TEMPORARY: goes with qits-3168.
 *
 * <p>Not a {@link PeerRow}: the switch calls with its own client, not a {@code PeerClient} (a
 * toggle read takes no retry window), so {@code CallCoverageTest} does not scan it. This test holds
 * the row for every slug the switch declares instead.
 *
 * <p>Rows bind the request and the whole body ({@code .consumes("$")}, qits-3173): the answer is a
 * bare JSON boolean, bound by a {@code type} matcher at {@code $} with the recorded JSON {@code
 * Content-Type}. The recorded answer is false either way.
 */
class TogglesPactTest {

  static {
    // pact-jvm reports usage metrics over the network unless told not to; a test never should.
    System.setProperty("pact_do_not_track", "true");
  }

  static final GoldenMasters TOGGLES = GoldenMasters.of("qits-toggles-service", "qits-toggles");

  /** The reads ({@code GitHostReader}, the {@code GitHostRefs} branch list) ask on the scan. */
  static final GoldenInteraction API_READS =
      row(Trigger.schedule("ScanService.run"), GithostGoSwitch.API_READS);

  /** The branch delete asks on the automation branch sweep. */
  static final GoldenInteraction WRITES =
      row(Trigger.schedule("AutomationBranchSweep.sweep"), GithostGoSwitch.WRITES);

  static final List<GoldenInteraction> ROWS = List.of(API_READS, WRITES);

  static final ConsumerPact PACT =
      ConsumerPact.of(
          eu.wohlben.qits.maintenance.testing.contracts.GoldenMasters.CONSUMER, TOGGLES, ROWS);

  private static GoldenInteraction row(Trigger trigger, String slug) {
    return GoldenInteraction.of(trigger, "toggle " + slug + " is declared", "getToggleBoolean")
        .header("Authorization", "{authorization}")
        .consumes("$");
  }

  @TestFactory
  Stream<DynamicTest> everyRowIsWhatTheSwitchAsks() {
    return ROWS.stream()
        .map(
            row ->
                DynamicTest.dynamicTest(
                    row.description() + " [" + row.state() + "]",
                    () ->
                        PACT.run(
                            row,
                            (url, recorded) -> {
                              String bearer =
                                  recorded.params().get("authorization").substring("Bearer ".length());
                              assertEquals(
                                  Optional.empty(),
                                  GithostGoSwitches.at(url, bearer)
                                      .goBase(recorded.params().get("slug")),
                                  "off: today's githost");
                            })));
  }

  @Test
  void theCommittedPactIsWhatTheRowsWrite() {
    PACT.compareOrWritePactFile();
    PACT.assertEveryInteractionCarriesBothReferences();
  }

  @Test
  void everySlugTheSwitchFollowsHasARow() {
    assertEquals(
        List.of(GithostGoSwitch.API_READS, GithostGoSwitch.WRITES),
        ROWS.stream().map(row -> TOGGLES.params(row.state()).get("slug")).toList());
  }
}

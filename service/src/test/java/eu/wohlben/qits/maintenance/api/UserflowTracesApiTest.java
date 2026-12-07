package eu.wohlben.qits.maintenance.api;

import static eu.wohlben.qits.maintenance.api.UserflowTraceFixture.CI;
import static eu.wohlben.qits.maintenance.api.UserflowTraceFixture.CONSUMER;
import static eu.wohlben.qits.maintenance.api.UserflowTraceFixture.GITHOST;
import static eu.wohlben.qits.maintenance.api.UserflowTraceFixture.INTERACTION;
import static eu.wohlben.qits.maintenance.api.UserflowTraceFixture.OTHER_INTERACTION;
import static eu.wohlben.qits.maintenance.api.UserflowTraceFixture.PACT_VERSION;
import static eu.wohlben.qits.maintenance.api.UserflowTraceFixture.PROJECTS;
import static eu.wohlben.qits.maintenance.api.UserflowTraceFixture.ROUTE;
import static eu.wohlben.qits.maintenance.api.UserflowTraceFixture.WORKSPACES;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

import eu.wohlben.qits.maintenance.control.DeployedPactInteractions;
import eu.wohlben.qits.maintenance.control.GoldenMasterIndexes;
import eu.wohlben.qits.maintenance.peer.FakePeers;
import eu.wohlben.qits.maintenance.peer.PeerTarget;
import eu.wohlben.qits.maintenance.persistence.MaintenanceStore;
import eu.wohlben.qits.maintenance.work.WorkQueue;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@code GET /userflows/traces} (qits-3316) over {@link UserflowTraceFixture}'s estate: the UI
 * roots, rule 2's grouping, a second hop through {@code kind: operation}, an event and its {@code
 * kind: event} reaction, the cycle, a provider that records no events, the unreadable jars, the
 * filter, the refusals — and that the answer is byte-identical when asked twice.
 */
@QuarkusTest
class UserflowTracesApiTest {

  private static final String URL = "/maintenance/api/userflows/traces";

  @Inject FakePeers peers;

  @Inject MaintenanceStore store;

  @Inject InventoryReset inventory;

  @Inject WorkQueue queue;

  @Inject DeployedPactInteractions interactions;

  @Inject GoldenMasterIndexes indexes;

  @BeforeEach
  void reset() {
    queue.awaitIdle(Duration.ofSeconds(30));
    inventory.clear();
    peers.reset();
    interactions.forgetJars();
    indexes.forget();
    UserflowTraceFixture.seed(store, peers);
  }

  private ValidatableResponse trace(String interaction) {
    var request =
        given().header("Authorization", SuiteBearers.platform()).queryParam("consumer", CONSUMER);
    if (interaction != null) {
      request = request.queryParam("interaction", interaction);
    }
    return request.when().get(URL).then().statusCode(200);
  }

  /** Rule 1 and 2: one trace per UI interaction; one call per (provider, operationId). */
  @Test
  void everyUiInteractionIsARootAndOneOperationInTwoStatesIsOneCall() {
    String root = "traces[2].calls[1]";
    trace(null)
        .body("consumer", equalTo(CONSUMER))
        .body("traces.interaction", contains("show-run", "show-work", INTERACTION))
        .body("traces[2].routes", contains(ROUTE))
        .body("traces[2].calls", hasSize(2))
        .body("traces[2].calls.provider", contains(CI, PROJECTS))
        .body("traces[2].calls.operationId", contains("listRuns", "moveWorkStatus"))
        .body(root + ".consumer", equalTo(CONSUMER))
        .body(root + ".method", equalTo("POST"))
        .body(root + ".path", equalTo("/projects/api/work/qits-1/status"))
        .body(root + ".states", contains("a refined ticket", "a ticket in review"))
        .body(root + ".pactVersion", equalTo(PACT_VERSION))
        .body(root + ".via", nullValue())
        .body(root + ".cycle", is(false))
        .body(root + ".unresolved", nullValue());
  }

  /** Rule 3: what projects calls when moveWorkStatus runs, read off its own pacts. */
  @Test
  void aSecondHopIsTheProvidersOwnPactTriggeredByTheOperation() {
    String hop = "traces[0].calls[1].calls";
    trace(INTERACTION)
        .body(hop + ".provider", contains(CI, GITHOST))
        .body(hop + ".operationId", contains("getRun", "getBranch"))
        .body(hop + ".consumer", contains(PROJECTS, PROJECTS))
        .body(hop + "[1].path", equalTo("/githost/api/branches/main"))
        .body(hop + "[1].states", contains("a branch"));
  }

  /** Rules 4 and 5: the events the index records, and who reacts to one. */
  @Test
  void aPublishedEventCarriesTheCallsThatReactToIt() {
    String call = "traces[0].calls[1]";
    trace(INTERACTION)
        .body(call + ".eventsRecorded", is(true))
        .body(call + ".publishes.event", contains("EntityCommented", "WorkStatusChanged"))
        .body(call + ".publishes[0].reactions", empty())
        .body(call + ".publishes[1].cycle", is(false))
        .body(call + ".publishes[1].reactions", hasSize(1))
        .body(call + ".publishes[1].reactions[0].consumer", equalTo(WORKSPACES))
        .body(call + ".publishes[1].reactions[0].provider", equalTo(CI))
        .body(call + ".publishes[1].reactions[0].operationId", equalTo("getRun"))
        .body(call + ".publishes[1].reactions[0].calls[0].provider", equalTo(PROJECTS))
        .body(call + ".publishes[1].reactions[0].calls[0].cycle", is(true));
  }

  /** Rule 5: the event is the trigger text before the first whitespace; {@code *} names none. */
  @Test
  void aTriggerNamesTheEventItStartsWithAndAWildcardReactsToNothing() {
    UserflowTraceFixture.seedExplainedTriggers(store, peers);
    interactions.forgetJars();
    indexes.forget();
    String reactions = "traces[0].calls[1].publishes[0].reactions";
    try {
      trace(INTERACTION)
          .body("traces[0].calls[1].publishes[0].event", equalTo("EntityCommented"))
          .body(reactions, hasSize(1))
          .body(reactions + "[0].consumer", equalTo(WORKSPACES))
          .body(reactions + "[0].path", equalTo("/ci/api/runs/run-2"))
          .body("traces[0].calls[1].publishes[1].reactions", hasSize(1))
          .body("traces[0].calls[1].publishes[1].reactions.operationId", not(contains("listRuns")));
    } finally {
      // The cached jars would otherwise outlive the test and reach the golden-master recording.
      interactions.forgetJars();
      indexes.forget();
    }
  }

  /** Rule 6: projects → ci getRun → projects moveWorkStatus again stops there. */
  @Test
  void aCycleEndsWithCycleTrueAndIsNotExpanded() {
    String back = "traces[0].calls[1].calls[0].calls[0]";
    trace(INTERACTION)
        .body("traces[0].calls[1].calls[0].calls", hasSize(1))
        .body(back + ".consumer", equalTo(CI))
        .body(back + ".provider", equalTo(PROJECTS))
        .body(back + ".operationId", equalTo("moveWorkStatus"))
        .body(back + ".cycle", is(true))
        .body(back + ".calls", empty())
        .body(back + ".publishes", empty());
  }

  /** A provider whose index has no publishesRecorded: not recorded, never "publishes nothing". */
  @Test
  void aProviderWithoutPublishesRecordedAnswersEventsNotRecorded() {
    trace(INTERACTION)
        .body("traces[0].calls[0].provider", equalTo(CI))
        .body("traces[0].calls[0].eventsRecorded", is(false))
        .body("traces[0].calls[0].publishes", empty())
        .body("traces[0].calls[0].unresolved", nullValue());
  }

  /** An unreadable golden-masters jar and a missing pact jar: named, and still a 200. */
  @Test
  void anUnreadableJarIsUnresolvedAndTheAnswerIsStillA200() {
    trace(INTERACTION)
        .body("traces[0].calls[1].calls[1].provider", equalTo(GITHOST))
        .body("traces[0].calls[1].calls[1].eventsRecorded", is(false))
        .body(
            "traces[0].calls[1].calls[1].unresolved",
            containsString("eu.wohlben.qits:qits-githost-golden-masters:2026.1201.2"))
        .body(
            "traces[0].calls[1].calls[1].unresolved",
            containsString("not a readable golden-masters jar"))
        .body("unresolved", hasSize(1))
        .body(
            "unresolved[0]",
            containsString("eu.wohlben.qits:qits-landing-app-pacts-qits-docs-service:2026.1201.1"))
        .body("unresolved[0]", containsString("no such jar in the registry"));
  }

  @Test
  void interactionFiltersToOneTrace() {
    trace(OTHER_INTERACTION)
        .body("traces", hasSize(1))
        .body("traces[0].interaction", equalTo(OTHER_INTERACTION))
        .body("traces[0].routes", contains("projects/:slug/ci/runs/:id"))
        .body("traces[0].calls.operationId", contains("getRun"));
  }

  @Test
  void theAnswerIsByteIdenticalAcrossTwoCalls() {
    String first = trace(null).extract().asString();
    interactions.forgetJars();
    indexes.forget();
    String second = trace(null).extract().asString();
    String third = trace(null).extract().asString();
    assertEquals(first, second);
    assertEquals(first, third);
  }

  @Test
  void noConsumerIsABadRequestAndAnUnknownOneIsEmpty() {
    given().header("Authorization", SuiteBearers.platform()).when().get(URL).then().statusCode(400);
    given()
        .header("Authorization", SuiteBearers.platform())
        .queryParam("consumer", "qits-nobody-app")
        .when()
        .get(URL)
        .then()
        .statusCode(200)
        .body("traces", empty())
        .body("unresolved", empty());
  }

  @Test
  void aDeployerThatCannotAnswerIsARefusal() {
    peers.answer(
        PeerTarget.DEPLOYMENTS,
        "/deployments/api/pins",
        FakePeers.Scripted.unreachable("connection refused"));
    given()
        .header("Authorization", SuiteBearers.platform())
        .queryParam("consumer", CONSUMER)
        .when()
        .get(URL)
        .then()
        .statusCode(503);
  }

  @Test
  void anAgentReadsItAndAReaderDoesNot() {
    given()
        .header("Authorization", SuiteBearers.bearer("an-agent", "qits:agent"))
        .queryParam("consumer", "qits-nobody-app")
        .when()
        .get(URL)
        .then()
        .statusCode(not(anyOf(is(401), is(403))));
    given()
        .header("Authorization", SuiteBearers.bearer("someone", "qits:reader"))
        .queryParam("consumer", CONSUMER)
        .when()
        .get(URL)
        .then()
        .statusCode(403);
  }
}

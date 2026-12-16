package eu.wohlben.qits.maintenance.schedule;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.bootstrap.graph.Ecosystem;
import eu.wohlben.qits.bootstrap.graph.manifest.ParsedPin;
import eu.wohlben.qits.maintenance.api.Fixture;
import eu.wohlben.qits.maintenance.api.InventoryReset;
import eu.wohlben.qits.maintenance.api.SuiteBearers;
import eu.wohlben.qits.maintenance.bump.BumpDispatcher;
import eu.wohlben.qits.maintenance.bump.BumpOrder;
import eu.wohlben.qits.maintenance.bump.ReleaseRequestClient;
import eu.wohlben.qits.maintenance.bump.SystemClient;
import eu.wohlben.qits.maintenance.dto.BumpStandingDto;
import eu.wohlben.qits.maintenance.entity.MtReleaseRequest;
import eu.wohlben.qits.maintenance.latest.GitlinkSha;
import eu.wohlben.qits.maintenance.manifest.DependencyBumps;
import eu.wohlben.qits.maintenance.manifest.GroupConfig;
import eu.wohlben.qits.maintenance.model.BumpMode;
import eu.wohlben.qits.maintenance.model.BumpStatus;
import eu.wohlben.qits.maintenance.model.BumpTrigger;
import eu.wohlben.qits.maintenance.model.GroupSource;
import eu.wohlben.qits.maintenance.model.PinKind;
import eu.wohlben.qits.maintenance.model.RepositoryStatus;
import eu.wohlben.qits.maintenance.model.ScanScope;
import eu.wohlben.qits.maintenance.peer.FakePeers;
import eu.wohlben.qits.maintenance.peer.PeerTarget;
import eu.wohlben.qits.maintenance.pending.Change;
import eu.wohlben.qits.maintenance.persistence.MaintenanceStore;
import eu.wohlben.qits.maintenance.scan.ScanService;
import eu.wohlben.qits.maintenance.scan.ScanTrigger;
import eu.wohlben.qits.maintenance.work.WorkQueue;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * THE GATE: a main-only release request for every repository owed a bump and without one, as many
 * at a time as the estate's targets have CI room for, and none when they have none.
 *
 * <p>The subject here is the DISPATCH DECISION rather than the selection — which repository goes
 * first is {@code BumpOrderTest}'s, stated against a graph. What this pins is the part no unit test
 * can: that qits-system's targets (the CI room, read since qits-1769 — see {@link
 * BumpDispatcher}'s class doc), qits-ci's queued runs, the automation rows still REQUESTED and the
 * release requests already open are actually wired to the thing that opens a request. Since qits-1133 R5 that thing is a MAIN-ONLY {@code
 * LOWEST} request, never a {@code maintenance/<group>} branch, and there is no window to open
 * first.
 *
 * <p><b>Every method drives {@link BumpDispatcher#tick()} by hand.</b> The suite's scheduler is off,
 * so a test that waited for the timer would be indistinguishable from a test that hung.
 */
@QuarkusTest
class BumpDispatchTest {

  @Inject BumpDispatcher dispatcher;

  @Inject ScanService scans;

  @Inject MaintenanceStore store;

  @Inject FakePeers peers;

  @Inject InventoryReset inventory;

  @Inject WorkQueue queue;

  @BeforeEach
  void scriptThePeers() {
    queue.awaitIdle(Duration.ofSeconds(30));
    inventory.clear();
    peers.reset();
    Fixture.scriptScan(peers);
    Fixture.seedProducers(store);
    Fixture.scriptBranchAbsent(peers);
    scans.request(ScanScope.ALL, null, ScanTrigger.MANUAL);
    queue.awaitIdle(Duration.ofSeconds(60));
    answersMainOnly(Fixture.CATALOG_ID, Fixture.REPOSITORY);
  }

  @AfterEach
  void drain() {
    queue.awaitIdle(Duration.ofSeconds(30));
  }

  /** The request id qits-projects answers for one repository's main-only ask — stable per name. */
  private static String requestIdOf(String repository) {
    return UUID.nameUUIDFromBytes(repository.getBytes(StandardCharsets.UTF_8)).toString();
  }

  private static String collection(String catalogId) {
    return ReleaseRequestClient.REQUESTS_PATH_PREFIX
        + catalogId
        + ReleaseRequestClient.REQUESTS_PATH_SUFFIX;
  }

  /**
   * qits-projects for one repository: no request open, and an ask answered with a fresh PENDING
   * one. One body serves both routes on the collection — the listing reads {@code requests}, the
   * ask reads {@code request}.
   */
  private void answersMainOnly(String catalogId, String repository) {
    String id = requestIdOf(repository);
    peers.answer(
        PeerTarget.RELEASE,
        collection(catalogId),
        FakePeers.Scripted.ok(
            "{\"requests\":[],\"request\":{\"id\":\"" + id + "\",\"state\":\"PENDING\"}}"));
    requestIs(catalogId, id, "PENDING");
  }

  /** What qits-projects says one request is now. */
  private void requestIs(String catalogId, String requestId, String state) {
    peers.answer(
        PeerTarget.RELEASE,
        collection(catalogId) + "/" + requestId,
        FakePeers.Scripted.ok(
            "{\"request\":{\"id\":\"" + requestId + "\",\"state\":\"" + state + "\"}}"));
  }

  /**
   * The release asks POSTed to one repository's collection — the listing's GETs carry no body and
   * are not asks. (Read through a method: {@code peers} is a client proxy, and a field read on it
   * would see the proxy's own empty list.)
   */
  private long asks(String catalogId) {
    return peers.bodiesFor(collection(catalogId)).stream()
        .filter(java.util.Objects::nonNull)
        .count();
  }

  private List<String> repositoriesOf(List<UUID> opened) {
    return opened.stream()
        .map(id -> store.releaseRequest(id.toString()).orElseThrow().repository)
        .toList();
  }

  /** The one request a tick opened, failing when it opened none or several. */
  private static UUID only(List<UUID> opened) {
    assertEquals(1, opened.size(), "exactly one request was expected: " + opened);
    return opened.get(0);
  }

  // --- what is opened ---------------------------------------------------------------------------

  /**
   * <b>Debt and a free slot are the whole of the reason.</b> No cron, no window: the owed repository
   * gets a MAIN-ONLY LOWEST request, remembered with the pending set it was opened for — and no
   * {@code mt_bump} row and no group branch at all.
   */
  @Test
  void anOwedRepositoryAndAnIdleQueueOpenAMainOnlyRequest() {
    Fixture.scriptCiQueueEmpty(peers);

    UUID id = only(dispatcher.tick());

    assertEquals(requestIdOf(Fixture.REPOSITORY), id.toString());
    String ask =
        peers.bodiesFor(Fixture.RELEASE_REQUESTS_PATH).stream()
            .filter(java.util.Objects::nonNull)
            .findFirst()
            .orElseThrow(() -> new AssertionError("no release ask was posted"));
    assertTrue(ask.contains("\"branch\":\"main\""), ask);
    assertTrue(ask.contains("\"priority\":\"LOWEST\""), ask);
    MtReleaseRequest opened = store.releaseRequest(id.toString()).orElseThrow();
    assertEquals(MtReleaseRequest.MAIN_ONLY, opened.purpose);
    assertTrue(opened.opened);
    assertTrue(opened.changes.contains("qits-eventstream"), opened.changes);
    assertTrue(store.bumps(Fixture.REPOSITORY, 50).isEmpty(), "no bump row, no group branch");
  }

  /**
   * <b>PUBLISH ONLY IF CHANGED (qits-3995).</b> Main moved past the commit the pins were read at — an
   * earlier bump landed, or a release scan read the tag — so main may already pin what the pending
   * set names, and a request opened on it would carry no commit. Nothing is asked for; the
   * repository is scanned again at main, and the next tick decides on what main pins now.
   */
  @Test
  void aMainThatMovedPastThePinsOpensNothingAndIsScannedAgain() {
    Fixture.scriptCiQueueEmpty(peers);
    String moved = "bb22cc33dd44ee55ff6677889900aabbccddeeff";
    Fixture.scriptForeignBranchAt(peers, "main", moved);

    assertTrue(dispatcher.tick().isEmpty());
    assertEquals(0, asks(Fixture.CATALOG_ID), "no release ask on pins main has moved past");
    queue.awaitIdle(Duration.ofSeconds(60));
    assertEquals(moved, store.repository(Fixture.REPOSITORY).orElseThrow().headSha);

    // Main, read again, pins nothing behind: nothing is owed and nothing is opened.
    assertTrue(dispatcher.tick().isEmpty());
    assertEquals(0, asks(Fixture.CATALOG_ID));
  }

  /** A main that cannot be read proves nothing about the pins, so it opens nothing either. */
  @Test
  void anUnreadableMainOpensNothing() {
    Fixture.scriptCiQueueEmpty(peers);
    Fixture.scriptForeignBranchUnreachable(peers, "main");

    assertTrue(dispatcher.tick().isEmpty());
    assertEquals(0, asks(Fixture.CATALOG_ID));
  }

  /** Nothing owed is nothing opened. */
  @Test
  void nothingIsOpenedWhenNothingIsOwed() {
    Fixture.scriptCiQueueEmpty(peers);
    inventory.clearLatest();

    assertEquals("NOTHING_OWED", dispatcher.explain(Instant.now()).outcome());
    assertTrue(dispatcher.tick().isEmpty());
    assertEquals(0, asks(Fixture.CATALOG_ID));
  }

  // --- what holds -------------------------------------------------------------------------------

  /** The request just opened is on its way: the same pending set is held, not asked for again. */
  @Test
  void aRequestOnItsWayHoldsItsRepository() {
    Fixture.scriptCiQueueEmpty(peers);
    only(dispatcher.tick());

    BumpDispatcher.Decision decision = dispatcher.explain(Instant.now());
    assertEquals("WAITING_ON_RELEASES", decision.outcome());
    assertEquals(1, decision.held());
    assertTrue(dispatcher.tick().isEmpty());
    assertEquals(1, asks(Fixture.CATALOG_ID), "asked once");
  }

  /**
   * A person's open request of an owed repository, as qits-release lists it, with the bump ask
   * answered on that same request: qits-release puts {@code main} on the active request.
   */
  private void aPersonsRequestIsOpen() {
    peers.answer(
        PeerTarget.RELEASE,
        Fixture.RELEASE_REQUESTS_PATH,
        FakePeers.Scripted.ok(
            "{\"requests\":[{\"id\":\"a-persons\",\"state\":\"PENDING\",\"mergedSha\":null}],"
                + "\"request\":{\"id\":\"a-persons\",\"state\":\"PENDING\"}}"));
  }

  /**
   * <b>Reproduction (qits-4019): a repository with ANY open request is held, and that request is
   * ASKED for the bump.</b> qits-release's dependency-bump writes only what it was asked for; with no
   * ask, qlana-rr-54 and qplam-rr-46 were open with no bump while their repositories owed 9 and 8.
   * Nothing new is opened, the ask names main and the owed change, and the row says asked, not
   * opened, so it holds nothing once the request ends.
   */
  @Test
  void anOpenRequestOfAnyKindHoldsItsRepositoryAndIsAskedForItsBump() {
    Fixture.scriptCiQueueEmpty(peers);
    aPersonsRequestIsOpen();

    assertTrue(dispatcher.tick().isEmpty(), "held: no request is opened");
    assertEquals(1, asks(Fixture.CATALOG_ID), "the open request is asked for the bump");
    String ask =
        peers.bodiesFor(Fixture.RELEASE_REQUESTS_PATH).stream()
            .filter(java.util.Objects::nonNull)
            .findFirst()
            .orElseThrow();
    assertTrue(ask.contains("\"branch\":\"main\""), ask);
    assertTrue(ask.contains("qits-eventstream"), ask);
    MtReleaseRequest asked = store.releaseRequest("a-persons").orElseThrow();
    assertFalse(asked.opened, "a person's request is not this service's");
    assertNull(asked.purpose);
    assertTrue(asked.changes.contains("qits-eventstream"), asked.changes);

    assertTrue(dispatcher.tick().isEmpty());
    assertEquals(1, asks(Fixture.CATALOG_ID), "the same set is asked for once");
    assertEquals(0, dispatcher.explain(Instant.now()).picks().size());
  }

  /**
   * <b>The ask holds nothing once the request ends (qits-4019)</b>: a person's request that ended
   * without the bump — its restarts used up, or the bump failed — leaves the repository owed, and
   * the dispatcher opens its main-only request as for any repository with none.
   */
  @Test
  void aPersonsRequestThatEndedLeavesTheBumpToAMainOnlyRequest() {
    Fixture.scriptCiQueueEmpty(peers);
    aPersonsRequestIsOpen();
    assertTrue(dispatcher.tick().isEmpty());

    answersMainOnly(Fixture.CATALOG_ID, Fixture.REPOSITORY);
    UUID id = only(dispatcher.tick());
    assertEquals(requestIdOf(Fixture.REPOSITORY), id.toString());
    assertTrue(store.releaseRequest(id.toString()).orElseThrow().opened);
  }

  /**
   * One repository's listing, scripted with the given {@code requests} array verbatim, keeping a
   * fresh ask answerable in case the pick is not held (qits-1251).
   */
  private void scriptListing(String catalogId, String repository, String requestsJson) {
    String id = requestIdOf(repository);
    peers.answer(
        PeerTarget.RELEASE,
        collection(catalogId),
        FakePeers.Scripted.ok(
            "{\"requests\":"
                + requestsJson
                + ",\"request\":{\"id\":\""
                + id
                + "\",\"state\":\"PENDING\"}}"));
  }

  /**
   * <b>Reproduction (qits-1251): a RELEASED request with no pipeline at all holds</b> — the tag is
   * cut and nothing says the publish has failed, so a main-only request must not overtake it.
   */
  @Test
  void aReleasedRequestWithNoPipelineHoldsItsRepository() {
    Fixture.scriptCiQueueEmpty(peers);
    scriptListing(
        Fixture.CATALOG_ID,
        Fixture.REPOSITORY,
        "[{\"id\":\"r-released\",\"state\":\"RELEASED\",\"mergedSha\":null}]");

    assertTrue(dispatcher.tick().isEmpty());
    assertEquals(0, asks(Fixture.CATALOG_ID));
  }

  /** A RELEASED request whose PUBLISH phase is still going (PASSED or PENDING) holds. */
  @ParameterizedTest
  @ValueSource(strings = {"PASSED", "PENDING"})
  void aReleasedRequestWithAPublishStillGoingHoldsItsRepository(String publishState) {
    Fixture.scriptCiQueueEmpty(peers);
    scriptListing(
        Fixture.CATALOG_ID,
        Fixture.REPOSITORY,
        "[{\"id\":\"r-released\",\"state\":\"RELEASED\",\"pipeline\":{\"phases\":[{\"phase\":"
            + "\"PUBLISH\",\"state\":\""
            + publishState
            + "\"}]}}]");

    assertTrue(dispatcher.tick().isEmpty());
    assertEquals(0, asks(Fixture.CATALOG_ID));
  }

  /**
   * A RELEASED request whose PUBLISH phase FAILED does not hold: nothing will retry it on its own,
   * so holding would starve the repository of every bump for good. The main-only request this tick
   * opens is the recovery.
   */
  @Test
  void aReleasedRequestWithAFailedPublishDoesNotHoldItsRepository() {
    Fixture.scriptCiQueueEmpty(peers);
    scriptListing(
        Fixture.CATALOG_ID,
        Fixture.REPOSITORY,
        "[{\"id\":\"r-released\",\"state\":\"RELEASED\",\"pipeline\":{\"phases\":[{\"phase\":"
            + "\"PUBLISH\",\"state\":\"FAILED\"}]}}]");

    assertEquals(1, dispatcher.tick().size());
    assertEquals(1, asks(Fixture.CATALOG_ID));
  }

  /** The same, for a FAILED DEPLOYMENT gate rather than a FAILED PUBLISH phase. */
  @Test
  void aReleasedRequestWithAFailedDeploymentGateDoesNotHoldItsRepository() {
    Fixture.scriptCiQueueEmpty(peers);
    scriptListing(
        Fixture.CATALOG_ID,
        Fixture.REPOSITORY,
        "[{\"id\":\"r-released\",\"state\":\"RELEASED\",\"gates\":[{\"kind\":\"DEPLOYMENT\","
            + "\"state\":\"FAILED\"}]}]");

    assertEquals(1, dispatcher.tick().size());
    assertEquals(1, asks(Fixture.CATALOG_ID));
  }

  /** A listing of only CLOSED requests (OBSOLETE, FINALIZED, WITHDRAWN) holds nothing. */
  @Test
  void onlyClosedRequestsDoNotHoldItsRepository() {
    Fixture.scriptCiQueueEmpty(peers);
    scriptListing(
        Fixture.CATALOG_ID,
        Fixture.REPOSITORY,
        "[{\"id\":\"r-obsolete\",\"state\":\"OBSOLETE\"},{\"id\":\"r-finalized\",\"state\":"
            + "\"FINALIZED\"},{\"id\":\"r-withdrawn\",\"state\":\"WITHDRAWN\"}]");

    assertEquals(1, dispatcher.tick().size());
    assertEquals(1, asks(Fixture.CATALOG_ID));
  }

  /**
   * Every OPEN state holds its repository, whatever it is: no request is opened for it, and the open
   * one is asked for the bump, so its pre-run writes it (qits-4019).
   */
  @ParameterizedTest
  @ValueSource(strings = {"PENDING", "READY", "REJECTED", "FAILED", "CONFLICTED"})
  void everyOpenStateHoldsItsRepository(String state) {
    Fixture.scriptCiQueueEmpty(peers);
    scriptListing(
        Fixture.CATALOG_ID,
        Fixture.REPOSITORY,
        "[{\"id\":\"r-open\",\"state\":\"" + state + "\"}]");

    assertTrue(dispatcher.tick().isEmpty());
    assertEquals(1, asks(Fixture.CATALOG_ID));
  }

  /** A listing that cannot be read holds, as every unreadable answer here does. */
  @Test
  void anUnreadableListingHolds() {
    Fixture.scriptCiQueueEmpty(peers);
    peers.answer(
        PeerTarget.RELEASE,
        Fixture.RELEASE_REQUESTS_PATH,
        FakePeers.Scripted.unreachable("connection refused"));

    assertTrue(dispatcher.tick().isEmpty());
  }

  /**
   * The main-only request was withdrawn by its own pre-run, which found nothing to write: the same
   * pending set would find nothing again, so it is held.
   */
  @Test
  void aRequestItsPreRunWithdrewHoldsTheSamePendingSet() {
    Fixture.scriptCiQueueEmpty(peers);
    UUID id = only(dispatcher.tick());
    store.requestWithdrawn(id.toString(), "nothing to bump", Instant.now());

    assertTrue(dispatcher.tick().isEmpty());
    assertEquals(1, asks(Fixture.CATALOG_ID));
  }

  /**
   * The same, short of {@code qits.maintenance.bump.dispatch.nothing-found-hold}'s shipped 6h: the
   * withdrawal is still within the hold, so it holds exactly as above (qits-1696).
   */
  @Test
  void aWithdrawalYoungerThanTheNothingFoundHoldStillHolds() {
    Fixture.scriptCiQueueEmpty(peers);
    UUID id = only(dispatcher.tick());
    store.requestWithdrawn(id.toString(), "nothing to bump", Instant.now().minus(Duration.ofHours(5)));

    assertTrue(dispatcher.tick().isEmpty());
    assertEquals(1, asks(Fixture.CATALOG_ID));
  }

  /**
   * <b>Past the hold, the same pending set is offered once more</b> (qits-1696). Until qits-1696's
   * own CI fix, the dependency-bump step silently failed to commit gitlink moves, so a main-only
   * request it withdrew as "nothing to bump" was not proof the set was ever really empty — holding
   * on that report forever would strand the repository on it for good. Past {@code
   * nothing-found-hold} the withdrawal no longer holds, whatever the pending set turns out to hold
   * this time.
   */
  @Test
  void aWithdrawalOlderThanTheNothingFoundHoldNoLongerHolds() {
    Fixture.scriptCiQueueEmpty(peers);
    UUID id = only(dispatcher.tick());
    store.requestWithdrawn(id.toString(), "nothing to bump", Instant.now().minus(Duration.ofHours(7)));

    assertEquals(1, dispatcher.tick().size(), "an aged-out withdrawal is asked for again");
    assertEquals(2, asks(Fixture.CATALOG_ID));
  }

  /**
   * <b>A withdrawal that carried a bump does not hold the repository</b> (qits-1173). The
   * dependency-bump history here is exactly what the qits-1226 bug left behind: a SUCCEEDED row
   * from an earlier fold, then a NOTHING_TO_DO row the pre-run's last fold ended on, which is what
   * the withdrawal read as "nothing to bump". The row DID write one, so the withdrawal must not
   * hold — the repository is asked again, not held on the same pending set for ever.
   */
  @Test
  void aWithdrawalThatCarriedABumpDoesNotHoldTheRepository() {
    Fixture.scriptCiQueueEmpty(peers);
    UUID id = only(dispatcher.tick());
    String branch = "maintenance/automations/" + id;
    store.openAutomation(
        new MaintenanceStore.AutomationOpening(
            Fixture.REPOSITORY,
            "dependency-bump",
            id.toString(),
            null,
            null,
            null,
            branch,
            null,
            "dev",
            BumpTrigger.MANUAL,
            List.of(),
            Map.of(),
            BumpStatus.SUCCEEDED,
            "wrote a bump"),
        false,
        Instant.now());
    store.openAutomation(
        new MaintenanceStore.AutomationOpening(
            Fixture.REPOSITORY,
            "dependency-bump",
            id.toString(),
            null,
            null,
            null,
            branch,
            null,
            "dev",
            BumpTrigger.MANUAL,
            List.of(),
            Map.of(),
            BumpStatus.NOTHING_TO_DO,
            "nothing left to write"),
        false,
        Instant.now().plusSeconds(1));
    store.requestWithdrawn(id.toString(), "nothing to bump", Instant.now());

    only(dispatcher.tick());
    assertEquals(2, asks(Fixture.CATALOG_ID));
  }

  /** A PERSON withdrew it: a withdrawn request counts as none, and the repository is asked again. */
  @Test
  void aRequestAPersonWithdrewFreesTheRepository() {
    Fixture.scriptCiQueueEmpty(peers);
    UUID id = only(dispatcher.tick());
    requestIs(Fixture.CATALOG_ID, id.toString(), "WITHDRAWN");

    assertEquals(1, dispatcher.tick().size(), "a withdrawn request is no request");
    assertEquals(2, asks(Fixture.CATALOG_ID));
  }

  /**
   * <b>qits-release withdrew it because its fold added nothing to main</b> (qits-3995): that is the
   * found-nothing withdrawal the hold is for, so it is recorded and the same pending set is held,
   * rather than asked for again on the next tick and withdrawn again, for ever.
   */
  @Test
  void aRequestQitsReleaseWithdrewAsEmptyHoldsTheSamePendingSet() {
    Fixture.scriptCiQueueEmpty(peers);
    UUID id = only(dispatcher.tick());
    peers.answer(
        PeerTarget.RELEASE,
        collection(Fixture.CATALOG_ID) + "/" + id,
        FakePeers.Scripted.ok(
            "{\"request\":{\"id\":\"" + id + "\",\"state\":\"WITHDRAWN\",\"detail\":\"Withdrawn: the"
                + " fold adds nothing to main once its source automations ran; nothing to build or"
                + " release (publish only if changed)\"}}"));

    assertTrue(dispatcher.tick().isEmpty());
    assertTrue(dispatcher.tick().isEmpty());
    assertEquals(1, asks(Fixture.CATALOG_ID));
    assertNotNull(store.releaseRequest(id.toString()).orElseThrow().withdrawnAt);
  }

  /** A newer upstream release is a different pending set, and a different request. */
  @Test
  void aPendingSetThatMovedIsAskedForAgain() {
    Fixture.scriptCiQueueEmpty(peers);
    only(dispatcher.tick());
    store.recordLatestIfNewer(
        Ecosystem.MAVEN, "eu.wohlben.qits:qits-eventstream", "2029.101.1", "test", Instant.now());

    assertEquals(1, dispatcher.tick().size(), "a new upstream release is a new bump");
    assertEquals(2, asks(Fixture.CATALOG_ID));
  }

  /**
   * <b>Reproduction (qits-3933): an upstream that releases after the request opened is asked onto
   * that request.</b> The request was opened for X and is still open, so it holds its repository;
   * Y finalizes before its bump runs. The tick asks the same request again with Y — no second
   * request — and asks once: the memo moved with it.
   */
  @Test
  void aLateReleaseIsAskedOntoTheOpenMainOnlyRequest() {
    Fixture.scriptCiQueueEmpty(peers);
    UUID id = only(dispatcher.tick());
    scriptListing(
        Fixture.CATALOG_ID, Fixture.REPOSITORY, "[{\"id\":\"" + id + "\",\"state\":\"FOLDED\"}]");
    assertFalse(
        store.releaseRequest(id.toString()).orElseThrow().changes.contains("2029.101.1"),
        "opened for the release before");

    store.recordLatestIfNewer(
        Ecosystem.MAVEN, "eu.wohlben.qits:qits-eventstream", "2029.101.1", "test", Instant.now());

    assertTrue(dispatcher.tick().isEmpty(), "held by its open request: nothing new is opened");
    List<String> asked =
        peers.bodiesFor(collection(Fixture.CATALOG_ID)).stream()
            .filter(java.util.Objects::nonNull)
            .toList();
    assertEquals(2, asked.size(), "the open request is asked again");
    String again = asked.get(1);
    assertTrue(again.contains("\"branch\":\"main\""), again);
    assertTrue(again.contains("\"to\":\"2029.101.1\""), again);
    assertTrue(
        store.releaseRequest(id.toString()).orElseThrow().changes.contains("2029.101.1"),
        "the memo moved to the newer set");

    assertTrue(dispatcher.tick().isEmpty());
    assertEquals(2, asks(Fixture.CATALOG_ID), "the same set is asked for once");
  }

  /**
   * A person's open request is asked again when the set moves (qits-4019): an upstream that released
   * after the first ask is a newer list, and qits-release runs the bump again with it.
   */
  @Test
  void aPersonsOpenRequestIsAskedAgainWhenTheSetMoves() {
    Fixture.scriptCiQueueEmpty(peers);
    aPersonsRequestIsOpen();
    assertTrue(dispatcher.tick().isEmpty());
    store.recordLatestIfNewer(
        Ecosystem.MAVEN, "eu.wohlben.qits:qits-eventstream", "2029.101.1", "test", Instant.now());

    assertTrue(dispatcher.tick().isEmpty());
    List<String> asked =
        peers.bodiesFor(collection(Fixture.CATALOG_ID)).stream()
            .filter(java.util.Objects::nonNull)
            .toList();
    assertEquals(2, asked.size());
    assertTrue(asked.get(1).contains("\"to\":\"2029.101.1\""), asked.get(1));
    assertTrue(store.releaseRequest("a-persons").orElseThrow().changes.contains("2029.101.1"));

    assertTrue(dispatcher.tick().isEmpty());
    assertEquals(2, asks(Fixture.CATALOG_ID));
  }

  /**
   * <b>A repository the wrapper no longer declares blocks nobody (qits-4019)</b>: a retired service
   * still owns an artifact its consumers pin, and still has a pending set of its own. It is no
   * candidate, so it is never dispatched and never holds its consumers back: the consumer is READY.
   */
  @Test
  void anUndeclaredProducerIsNeitherDispatchedNorBlocksItsConsumer() {
    inventory.clear();
    String retired = "qits-retired-service";
    String consumer = "qits-consumer-service";
    scanned(retired, "catalog-" + retired, internalPin("eu.wohlben.qits:qits-upstream"),
        RepositoryStatus.UNDECLARED);
    store.recordLatestIfNewer(
        Ecosystem.MAVEN, "eu.wohlben.qits:qits-upstream", "2026.913.1", "test", Instant.now());
    store.upsertArtifact(
        Ecosystem.MAVEN, "eu.wohlben.qits:qits-retired-golden-masters", "2026.913.1", retired,
        Instant.now());
    owes(consumer, "eu.wohlben.qits:qits-retired-golden-masters");
    Fixture.scriptCiQueueEmpty(peers);

    BumpStandingDto standing = dispatcher.standing(Instant.now());
    assertEquals(
        List.of(consumer),
        standing.standing().stream().map(BumpStandingDto.StandingEntryDto::repository).toList());
    assertEquals("READY", standing.standing().get(0).reason());
    assertEquals(List.of(consumer), repositoriesOf(dispatcher.tick()));
    assertEquals(0, asks("catalog-" + retired));
  }

  /**
   * A repository that cannot be asked for — no catalog id to address qits-projects with — is
   * refused once and set aside, still reported, rather than picked again every tick.
   */
  @Test
  void aRepositoryThatCannotBeAskedForIsRefusedAndSetAside() {
    inventory.clear();
    String repository = "qits-refused-" + UUID.randomUUID();
    scanned(repository, null, internalPin("eu.wohlben.qits:qits-refused"));
    store.recordLatestIfNewer(
        Ecosystem.MAVEN, "eu.wohlben.qits:qits-refused", "2026.913.1", "test", Instant.now());
    Fixture.scriptCiQueueEmpty(peers);

    assertTrue(dispatcher.tick().isEmpty());
    BumpDispatcher.Assessment after = dispatcher.assess();
    assertTrue(after.candidates().isEmpty());
    assertEquals(List.of(repository), after.refused());
  }

  /**
   * <b>An UNDECLARED repository is never dispatched</b> (qits-1695), even with pins a release has
   * moved past and a free queue. A full scan drops such a row's pins anyway; this pins the second
   * guard, the dispatcher's own status gate, against a row that still carries some.
   */
  @Test
  void anUndeclaredRepositoryIsNeverDispatched() {
    inventory.clear();
    String repository = "qits-retired-daemon";
    scanned(
        repository,
        "catalog-" + repository,
        internalPin("eu.wohlben.qits:qits-retired"),
        RepositoryStatus.UNDECLARED);
    store.recordLatestIfNewer(
        Ecosystem.MAVEN, "eu.wohlben.qits:qits-retired", "2026.913.1", "test", Instant.now());
    Fixture.scriptCiQueueEmpty(peers);

    assertTrue(dispatcher.assess().candidates().isEmpty(), "not a candidate");
    assertTrue(dispatcher.tick().isEmpty());
    assertEquals(0, asks("catalog-" + repository), "no release ask was posted");
  }

  /**
   * <b>An UNREACHABLE repository still stands on the pins it kept, and is dispatched</b>
   * (qits-3024). A nightly scan that met a git-host timeout marks the row UNREACHABLE and keeps its
   * pins; the walk used to skip every row that was not OK, so the repository stood nowhere — not in
   * the standing, not in a tick — until a push or the next night re-read it.
   */
  @Test
  void anUnreachableRepositoryStandsOnItsKeptPinsAndIsDispatched() {
    store.markRepository(
        Fixture.REPOSITORY,
        Fixture.PROJECT,
        Fixture.CATALOG_ID,
        null,
        RepositoryStatus.UNREACHABLE,
        "the git host could not list it: request timed out",
        Instant.now());
    Fixture.scriptCiQueueEmpty(peers);

    BumpStandingDto standing = dispatcher.standing(Instant.now());
    assertEquals(
        List.of(Fixture.REPOSITORY),
        standing.standing().stream().map(BumpStandingDto.StandingEntryDto::repository).toList(),
        "the standing lists it with its owed changes");
    assertFalse(standing.standing().get(0).changes().isEmpty());

    UUID id = only(dispatcher.tick());
    assertEquals(requestIdOf(Fixture.REPOSITORY), id.toString());
    assertTrue(
        store.releaseRequest(id.toString()).orElseThrow().changes.contains("qits-eventstream"));
  }

  /**
   * <b>…while a row the catalog dropped stays out</b>, even should it still carry pins: ABSENT is
   * not a peer that could not be asked, it is a repository that is gone.
   */
  @Test
  void anAbsentRepositoryIsNeverDispatched() {
    store.markRepository(
        Fixture.REPOSITORY,
        Fixture.PROJECT,
        Fixture.CATALOG_ID,
        null,
        RepositoryStatus.ABSENT,
        ScanService.DROPPED_FROM_THE_CATALOG,
        Instant.now());
    Fixture.scriptCiQueueEmpty(peers);

    assertTrue(dispatcher.assess().candidates().isEmpty(), "not a candidate");
    assertTrue(dispatcher.tick().isEmpty());
    assertEquals(0, asks(Fixture.CATALOG_ID), "no release ask was posted");
  }

  // --- bumps switched off (qits-1784, updated qits-3743) ----------------------------------------

  /**
   * Re-reads {@link Fixture#REPOSITORY} with this {@code maintenance.yml} at its head — null leaves
   * the file absent — by a scan of that one repository, the push path's scan.
   */
  private void rescanWith(String maintenanceYml) {
    String blob = "/git/" + Fixture.PROJECT + "/" + Fixture.REPOSITORY + "/blob/" + Fixture.HEAD_SHA;
    Map<String, String> sha = Map.of("Git-Commit-Sha", Fixture.HEAD_SHA);
    peers.answer(
        PeerTarget.GITHOST,
        blob + "/" + GroupConfig.PATH,
        maintenanceYml == null
            ? FakePeers.Scripted.status(404, "")
            : FakePeers.Scripted.ok(maintenanceYml, sha));
    scans.request(ScanScope.INTERNAL, Fixture.REPOSITORY, ScanTrigger.EVENT);
    queue.awaitIdle(Duration.ofSeconds(60));
  }

  /**
   * <b>An ARCHIVED repository is never dispatched and never stands</b> (qits-3743): {@code walked}
   * excludes {@link RepositoryStatus#ARCHIVED}.
   */
  @Test
  void anArchivedRepositoryIsNeverDispatchedAndIsAbsentFromStanding() {
    assertFalse(dispatcher.assess().candidates().isEmpty(), "the control: it is owed a bump");
    store.markRepository(
        Fixture.REPOSITORY,
        Fixture.PROJECT,
        Fixture.CATALOG_ID,
        "SERVICE",
        RepositoryStatus.ARCHIVED,
        "archived in the catalog, so not maintained",
        Instant.now());
    Fixture.scriptCiQueueEmpty(peers);

    var row = store.repository(Fixture.REPOSITORY).orElseThrow();
    assertEquals(RepositoryStatus.ARCHIVED.name(), row.status, row.message);

    assertTrue(dispatcher.assess().candidates().isEmpty(), "not a candidate");
    given()
        .header("Authorization", SuiteBearers.bearer("dyn-workspace-agent", "qits:agent"))
        .get("/maintenance/api/bumps/standing")
        .then()
        .statusCode(200)
        .body("owed", is(0))
        .body("standing", empty())
        .body("picks", empty());
    assertTrue(dispatcher.tick().isEmpty());
    assertEquals(0, asks(Fixture.CATALOG_ID), "no release ask was posted");
  }

  /** {@code dependency-bumps: false} stops a live repository. */
  @Test
  void dependencyBumpsFalseStopsALiveRepository() {
    rescanWith("dependency-bumps: false\n");
    Fixture.scriptCiQueueEmpty(peers);

    var row = store.repository(Fixture.REPOSITORY).orElseThrow();
    assertEquals(RepositoryStatus.OK.name(), row.status, row.message);
    assertFalse(row.dependencyBumps);
    assertEquals(DependencyBumps.SWITCH, row.dependencyBumpsReason);
    assertTrue(dispatcher.assess().candidates().isEmpty());
    assertTrue(dispatcher.tick().isEmpty());
    assertEquals(0, asks(Fixture.CATALOG_ID));
  }

  // --- the capacity gate (qits-1769, qits-4019: requests, READ from qits-system's targets) -------

  /** Five READY repositories, each owed one internal bump: more than any room below. */
  private void fiveReady() {
    inventory.clear();
    for (String name : List.of("qits-r1", "qits-r2", "qits-r3", "qits-r4", "qits-r5")) {
      owes(name, "eu.wohlben.qits:" + name);
    }
  }

  /**
   * <b>The room is requests, across targets (qits-4019)</b>: {@code workstation} is given 6
   * requests at once and holds 3, so it takes 3 more, one of which it keeps for normal development;
   * {@code lab} is given 4 and holds 4. Exactly two go.
   */
  @Test
  void aNodeWithThreeOfSixRequestsProvisionedTakesTwoBumps() {
    fiveReady();
    Fixture.scriptTargets(
        peers,
        Fixture.target("workstation", true, false, 6, 3),
        Fixture.target("lab", true, false, 4, 4));

    BumpDispatcher.Decision decision = dispatcher.explain(Instant.now());
    assertEquals("DISPATCH", decision.outcome(), decision.summary());
    assertEquals(10, decision.capacity());
    assertEquals(0, decision.ciQueued());
    assertEquals(2, decision.free());
    assertEquals(List.of("qits-r1", "qits-r2"), repositoriesOf(dispatcher.tick()));
    assertEquals(0, asks("catalog-qits-r3"));
  }

  /**
   * <b>The reserve is kept (qits-4019)</b>: a node whose only free request is its reserve takes no
   * bump, and says how it counted; a request that ends frees one.
   */
  @Test
  void aNodeWhoseOnlyFreeRequestIsItsReserveIsBusyAndAnEndedRequestOpensOne() {
    Fixture.scriptCiRoom(peers, 0);

    BumpDispatcher.Decision decision = dispatcher.explain(Instant.now());
    assertEquals("CI_BUSY", decision.outcome());
    assertEquals(
        "no release room is free for a bump: the nodes take 1 more of 5 release request(s) at once"
            + " (4 provisioned), 1 per node are kept for normal development (1 node(s)), and 0 bump"
            + " request(s) opened wait for a node",
        decision.summary());
    assertEquals(5, decision.capacity());
    assertEquals(0, decision.free());
    assertTrue(dispatcher.tick().isEmpty());
    assertEquals(0, asks(Fixture.CATALOG_ID));

    Fixture.scriptCiRoom(peers, 1);
    assertEquals(1, dispatcher.tick().size());
  }

  /**
   * <b>AN AUTOMATION ROW OF OURS STILL REQUESTED COUNTS AGAINST THE ROOM.</b> Once it moves out of
   * REQUESTED it stops being counted here.
   */
  @Test
  void aRequestedAutomationRowCountsAgainstTheRoom() {
    UUID requested =
        store.openAutomation(
            new MaintenanceStore.AutomationOpening(
                "qits-other-service",
                "estate-pins",
                null,
                null,
                null,
                null,
                "workspace/ws-7",
                null,
                "dev",
                BumpTrigger.MANUAL,
                List.of(),
                Map.of(),
                BumpStatus.REQUESTED,
                null),
            true,
            Instant.now());
    Fixture.scriptCiRoom(peers, 1);

    BumpDispatcher.Decision decision = dispatcher.explain(Instant.now());
    assertEquals("CI_BUSY", decision.outcome());
    assertEquals(5, decision.capacity());
    assertEquals(0, decision.free());
    assertEquals(1, decision.inFlight());
    assertTrue(
        decision.summary().contains("the nodes take 2 more of 5 release request(s) at once"),
        decision.summary());
    assertTrue(dispatcher.tick().isEmpty());

    store.bumpDispatched(requested, "e-other", List.of("run-other"));
    assertEquals(1, dispatcher.explain(Instant.now()).free(), "a dispatched row is not counted twice");
    assertEquals(1, dispatcher.tick().size());
  }

  /** QITS-882: every READY repository goes in one tick while there is room. */
  @Test
  void everyReadyRepositoryGoesInOneTickWhileThereIsRoom() {
    inventory.clear();
    owes("qits-aaa-service", "eu.wohlben.qits:qits-a");
    owes("qits-bbb-service", "eu.wohlben.qits:qits-b");
    owes("qits-ccc-service", "eu.wohlben.qits:qits-c");
    lastReached("qits-aaa-service", Instant.now().minus(Duration.ofHours(1)));
    lastReached("qits-bbb-service", Instant.now().minus(Duration.ofDays(2)));
    lastReached("qits-ccc-service", Instant.now().minus(Duration.ofDays(1)));
    Fixture.scriptCiRoom(peers, 3);

    BumpDispatcher.Decision decision = dispatcher.explain(Instant.now());
    assertEquals("DISPATCH", decision.outcome());
    assertEquals(5, decision.capacity());
    assertEquals(0, decision.ciQueued());
    assertEquals(3, decision.free());

    List<UUID> sent = dispatcher.tick();
    assertEquals(
        List.of("qits-bbb-service", "qits-ccc-service", "qits-aaa-service"),
        repositoriesOf(sent),
        "every READY one in one tick, the longest-waiting first");
  }

  /**
   * <b>ONLY A CONNECTED, UNQUARANTINED TARGET COUNTS</b> — the allocator grants nothing anywhere
   * else. Two idle targets that cannot be granted on, beside one that is full, are no room at all;
   * and nor do they count toward the capacity.
   */
  @Test
  void aQuarantinedOrDisconnectedTargetIsIgnored() {
    Fixture.scriptTargets(
        peers,
        Fixture.target("quarantined", true, true, 8, 0),
        Fixture.target("disconnected", false, false, 8, 0),
        Fixture.target("full", true, false, 4, 4));

    BumpDispatcher.Decision decision = dispatcher.explain(Instant.now());
    assertEquals("CI_BUSY", decision.outcome(), decision.summary());
    assertEquals(4, decision.capacity());
    assertTrue(dispatcher.tick().isEmpty());
  }

  /**
   * <b>THE RESERVE IS NOT LENT FROM ONE NODE TO ANOTHER</b> (qits-4019): a node with one request
   * free keeps it, however much room another node has free beyond its own reserve — here none —
   * while a target offering {@code releaseMemory: null} contributes neither capacity nor room.
   */
  @Test
  void aNodesReserveIsKeptOnThatNode() {
    Fixture.scriptTargets(
        peers,
        Fixture.targetWithoutReleaseMemory("localhost", true, false),
        Fixture.target("ws-proof", true, false, 3, 2));

    BumpDispatcher.Decision decision = dispatcher.explain(Instant.now());
    assertEquals("CI_BUSY", decision.outcome(), decision.summary());
    assertEquals(3, decision.capacity());
    assertEquals(0, decision.free());
    assertTrue(dispatcher.tick().isEmpty());
    assertEquals(0, asks(Fixture.CATALOG_ID));
  }

  /**
   * <b>LIVE ESTATE SHAPE (qits-4019, measured 2026-12-16)</b>: {@code localhost} offers no release
   * memory while {@code qits-laptop}, {@code ws-proof} and {@code workstation} are given 3 + 3 + 6 =
   * 12 requests at once and hold 1, 0 and 2. Each keeps one: 1 + 2 + 3 = 6 for bumps. The memory
   * rule of qits-3828 read 16 and 11 off the same nodes.
   */
  @Test
  void theLiveEstateTakesSixBumpsAndKeepsOneRequestPerNode() {
    fiveReady();
    Fixture.scriptTargets(
        peers,
        Fixture.targetWithoutReleaseMemory("localhost", true, false),
        Fixture.target("qits-laptop", true, false, 3, 1),
        Fixture.target("ws-proof", true, false, 3, 0),
        Fixture.target("workstation", true, false, 6, 2));

    BumpDispatcher.Decision decision = dispatcher.explain(Instant.now());
    assertEquals("DISPATCH", decision.outcome(), decision.summary());
    assertEquals(12, decision.capacity());
    assertEquals(6, decision.free(), "1 + 2 + 3 requests free for bumps");
    assertEquals(5, dispatcher.tick().size(), "all five owed go, several at once");
  }

  /** The request this dispatcher opened for {@code repository}, listed open; HELD by a node or not. */
  private void listsItsBumpRequest(String repository, boolean placed) {
    scriptListing(
        "catalog-" + repository,
        repository,
        "[{\"id\":\""
            + requestIdOf(repository)
            + "\",\"state\":\"FOLDED\",\"placement\":{\"volume\":"
            + (placed ? "\"HELD\"" : "null")
            + "}}]");
  }

  /**
   * <b>A BUMP REQUEST NO NODE HOLDS YET COUNTS AGAINST THE ROOM</b> (qits-4019): qits-system counts
   * a request in a node's {@code provisioned} only once its work volume is held, so the tick after
   * an opening, reading the same figure, must not open as many again. Once a node holds them they
   * are counted there, and only there.
   */
  @Test
  void aBumpRequestNoNodeHoldsYetCountsAgainstTheRoom() {
    fiveReady();
    Fixture.scriptCiRoom(peers, 2);

    assertEquals(List.of("qits-r1", "qits-r2"), repositoriesOf(dispatcher.tick()));
    // qits-release lists both, waiting for a node; qits-system's figure has not moved yet.
    listsItsBumpRequest("qits-r1", false);
    listsItsBumpRequest("qits-r2", false);
    BumpDispatcher.Decision decision = dispatcher.explain(Instant.now());
    assertEquals("CI_BUSY", decision.outcome(), decision.summary());
    assertTrue(
        decision.summary().contains("2 bump request(s) opened wait for a node"),
        decision.summary());
    assertTrue(dispatcher.tick().isEmpty(), "the same room is not handed out twice");

    // A node holds both now: qits-system counts them, and they are not counted twice.
    listsItsBumpRequest("qits-r1", true);
    listsItsBumpRequest("qits-r2", true);
    Fixture.scriptCiRoom(peers, 0);
    decision = dispatcher.explain(Instant.now());
    assertEquals("CI_BUSY", decision.outcome(), decision.summary());
    assertTrue(
        decision.summary().contains("0 bump request(s) opened wait for a node"),
        decision.summary());

    // One ended and its node gives one more request: exactly one more bump goes.
    Fixture.scriptCiRoom(peers, 1);
    assertEquals(List.of("qits-r3"), repositoriesOf(dispatcher.tick()));
  }

  /**
   * <b>THE QUOTA IS QITS-SYSTEM'S FIGURE, LESS THE RESERVE</b> (qits-4019, owner 2026-12-16): nodes
   * given 2, 3 and 6 requests at once, holding 1, 1 and 2 live requests, give 1 + 2 + 4 more; each
   * keeps 1 for normal development, so exactly 0 + 1 + 3 bumps open, however many are owed.
   */
  @Test
  void nodesOfTwoThreeAndSixOpenExactlyTheirFreeRequestsLessTheReserve() {
    inventory.clear();
    for (int i = 1; i <= 9; i++) {
      owes("qits-b" + i, "eu.wohlben.qits:qits-b" + i);
    }
    Fixture.scriptTargets(
        peers,
        Fixture.target("qits-laptop", true, false, 2, 1),
        Fixture.target("ws-proof", true, false, 3, 1),
        Fixture.target("workstation", true, false, 6, 2));

    BumpDispatcher.Decision decision = dispatcher.explain(Instant.now());
    assertEquals("DISPATCH", decision.outcome(), decision.summary());
    assertEquals(11, decision.capacity());
    assertEquals(4, decision.free());
    assertEquals(4, dispatcher.tick().size());
  }

  /**
   * <b>WHEN THE ALLOCATOR'S FIGURE CHANGES, THE QUOTA FOLLOWS</b> (qits-4019): the same nodes, but
   * qits-system's placement gives the workstation only 2 more now (its memory or CPUs say no to the
   * rest of its count). The bump quota reads that figure, never the count less what is held.
   */
  @Test
  void theQuotaFollowsTheAllocatorsFigure() {
    inventory.clear();
    for (int i = 1; i <= 9; i++) {
      owes("qits-b" + i, "eu.wohlben.qits:qits-b" + i);
    }
    Fixture.scriptTargets(
        peers,
        Fixture.target("qits-laptop", true, false, 2, 1, 1),
        Fixture.target("ws-proof", true, false, 3, 1, 2),
        Fixture.target("workstation", true, false, 6, 2, 2));

    BumpDispatcher.Decision decision = dispatcher.explain(Instant.now());
    assertEquals("DISPATCH", decision.outcome(), decision.summary());
    assertEquals(2, decision.free(), "0 + 1 + 1");
    assertEquals(2, dispatcher.tick().size());

    // Its CPUs are busy everywhere now: placement gives nothing, so no bump opens.
    Fixture.scriptTargets(
        peers,
        Fixture.target("qits-laptop", true, false, 2, 1, 0),
        Fixture.target("ws-proof", true, false, 3, 1, 0),
        Fixture.target("workstation", true, false, 6, 2, 0));
    assertEquals("CI_BUSY", dispatcher.explain(Instant.now()).outcome());
    assertTrue(dispatcher.tick().isEmpty());
  }

  /**
   * <b>NO TARGET OFFERING RELEASE MEMORY IS {@code NO_SLOTS}</b>, not a busy queue: none connected
   * and unquarantined, or every eligible one has {@code releaseMemory: null}.
   */
  @Test
  void noTargetThatCanHostCiIsNoSlots() {
    Fixture.scriptTargets(
        peers,
        Fixture.target("away", false, false, 6, 0),
        Fixture.targetWithoutReleaseMemory("localhost", true, false));

    BumpDispatcher.Decision decision = dispatcher.explain(Instant.now());
    assertEquals("NO_SLOTS", decision.outcome());
    assertEquals(0, decision.capacity());
    assertEquals(1, decision.owed(), "the work is owed and reported, it is simply never sent");
    assertTrue(decision.summary().contains("1 of 2 target(s)"), decision.summary());
    assertTrue(dispatcher.tick().isEmpty());

    Fixture.scriptTargets(peers);
    assertEquals("NO_SLOTS", dispatcher.explain(Instant.now()).outcome(), "no target at all");
    assertTrue(dispatcher.tick().isEmpty());
    assertEquals(0, asks(Fixture.CATALOG_ID));
  }

  /** <b>UNREADABLE IS BUSY.</b> Targets that cannot be read open nothing, and the sentence says so. */
  @Test
  void targetsThatCannotBeReadOpenNothing() {
    Fixture.scriptCiQueueEmpty(peers);
    peers.answer(
        PeerTarget.SYSTEM,
        SystemClient.TARGETS_PATH,
        FakePeers.Scripted.unreachable("connection refused"));

    BumpDispatcher.Decision decision = dispatcher.explain(Instant.now());
    assertEquals("CI_UNREADABLE", decision.outcome());
    assertTrue(decision.summary().contains("qits-system's targets"), decision.summary());
    assertFalse(decision.summary().contains("queue"), decision.summary());
    assertTrue(dispatcher.tick().isEmpty());
    assertEquals(0, asks(Fixture.CATALOG_ID));
  }

  /**
   * A releaseMemory without {@code requestsAtOnce}, {@code provisioned} and {@code requestsFree} — a
   * qits-system before qits-4005 and qits-4019 — is unreadable: a missing count guessed would be
   * room that is not there.
   */
  @Test
  void aReleaseMemoryWithoutRequestCountsIsUnreadable() {
    Fixture.scriptCiQueueEmpty(peers);
    peers.answer(
        PeerTarget.SYSTEM,
        SystemClient.TARGETS_PATH,
        FakePeers.Scripted.ok(
            "[{\"name\":\"lab\",\"connected\":true,\"quarantined\":false,\"releaseMemory\":"
                + "{\"total\":8000,\"used\":0,\"free\":8000,\"requestsAtOnce\":2}}]"));

    BumpDispatcher.Decision decision = dispatcher.explain(Instant.now());
    assertEquals("CI_UNREADABLE", decision.outcome());
    assertTrue(decision.summary().contains("requestsFree"), decision.summary());
    assertTrue(dispatcher.tick().isEmpty());

    // provisioned without requestsFree is unreadable too: the room is never re-derived from it.
    peers.answer(
        PeerTarget.SYSTEM,
        SystemClient.TARGETS_PATH,
        FakePeers.Scripted.ok(
            "[{\"name\":\"lab\",\"connected\":true,\"quarantined\":false,\"releaseMemory\":"
                + "{\"total\":8000,\"used\":0,\"free\":8000,\"requestsAtOnce\":2,"
                + "\"provisioned\":0}}]"));
    assertEquals("CI_UNREADABLE", dispatcher.explain(Instant.now()).outcome());
    assertTrue(dispatcher.tick().isEmpty());
  }

  /** A target missing {@code releaseMemory} is unreadable, never guessed as empty. */
  @Test
  void aTargetMissingReleaseMemoryIsUnreadable() {
    Fixture.scriptCiQueueEmpty(peers);
    peers.answer(
        PeerTarget.SYSTEM,
        SystemClient.TARGETS_PATH,
        FakePeers.Scripted.ok("[{\"name\":\"lab\",\"connected\":true,\"quarantined\":false}]"));

    BumpDispatcher.Decision decision = dispatcher.explain(Instant.now());
    assertEquals("CI_UNREADABLE", decision.outcome());
    assertTrue(decision.summary().contains("lab"), decision.summary());
    assertTrue(dispatcher.tick().isEmpty());
  }

  // --- the order ----------------------------------------------------------------------------------

  /**
   * <b>THE ALPHABET IS NOT THE TIEBREAK.</b> Two equally ready repositories, named so that the
   * alphabet would answer wrongly: the one the dispatcher reached a fortnight ago goes before the one
   * it reached an hour ago (measured 2026-09-13, when the alphabet starved the same repositories
   * every night).
   */
  @Test
  void theRepositoryReachedLongestAgoGoesFirstEvenWhenItsNameSortsLast() {
    inventory.clear();
    owes("qits-aaa-daemon", "eu.wohlben.qits:qits-agents-early");
    owes("qits-zzz-daemon", "eu.wohlben.qits:qits-agents-late");
    lastReached("qits-aaa-daemon", Instant.now().minus(Duration.ofHours(1)));
    lastReached("qits-zzz-daemon", Instant.now().minus(Duration.ofDays(14)));

    List<String> order =
        dispatcher.assess().candidates().stream().map(BumpOrder.Candidate::repository).toList();
    assertEquals(List.of("qits-zzz-daemon", "qits-aaa-daemon"), order);
  }

  /**
   * <b>Reproduction (qits-2094): THE REPOSITORY OWED LONGEST GOES FIRST, HOWEVER RECENTLY IT WAS
   * DISPATCHED.</b> Live, {@code qits-system-service} — released often, so always "recently
   * dispatched" — was owed from 19:15 and still waiting at 22:21 while repositories reached longer
   * ago took every slot that freed. With room for one, the one owed three hours goes before two
   * owed one hour and reached days ago; its request clears its stamp, theirs are kept.
   */
  @Test
  void theRepositoryOwedLongestGoesFirstEvenWhenItWasDispatchedMostRecently() {
    inventory.clear();
    owes("qits-aaa-service", "eu.wohlben.qits:qits-a");
    owes("qits-bbb-service", "eu.wohlben.qits:qits-b");
    owes("qits-system-service", "eu.wohlben.qits:qits-s");
    Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
    lastReached("qits-aaa-service", now.minus(Duration.ofDays(3)));
    lastReached("qits-bbb-service", now.minus(Duration.ofDays(2)));
    lastReached("qits-system-service", now.minus(Duration.ofMinutes(5)));
    store.recordOwed(Set.of("qits-system-service"), Set.of(), now.minus(Duration.ofHours(3)));
    store.recordOwed(
        Set.of("qits-aaa-service", "qits-bbb-service"), Set.of(), now.minus(Duration.ofHours(1)));
    // One CI slot free for bumps.
    Fixture.scriptCiRoom(peers, 1);

    assertEquals(
        List.of("qits-system-service", "qits-aaa-service", "qits-bbb-service"),
        dispatcher.assess().candidates().stream().map(BumpOrder.Candidate::repository).toList(),
        "owed longest first; the last dispatch only breaks a tie");
    assertEquals(List.of("qits-system-service"), repositoriesOf(dispatcher.tick()));
    assertEquals(0, asks("catalog-qits-aaa-service"), "it waits for the next tick");
    assertNull(
        store.repository("qits-system-service").orElseThrow().owedSince,
        "its main-only request ends the wait it was owed");
    assertEquals(
        now.minus(Duration.ofHours(1)),
        store.repository("qits-aaa-service").orElseThrow().owedSince,
        "a tick keeps a stamp already there");
  }

  /**
   * <b>A HELD REPOSITORY IS NOT STAMPED AFRESH</b> (qits-2094): a request already carries its debt —
   * right after the tick opened its own main-only one, which cleared the stamp — so its wait is
   * being served, and a stamp now would hand it, once that request lands, an age that counts from
   * before what it is owed next. A stamp it carried before the hold is kept, a read stamps nothing,
   * and once nothing is owed the next tick clears it.
   */
  @Test
  void aHeldRepositoryIsNotStampedAfreshKeepsAStampItHadAndIsClearedWhenNothingIsOwed() {
    inventory.clear();
    owes("qits-held-service", "eu.wohlben.qits:qits-h");
    scriptListing(
        "catalog-qits-held-service",
        "qits-held-service",
        "[{\"id\":\"open-one\",\"state\":\"PENDING\",\"mergedSha\":null}]");
    Fixture.scriptCiQueueEmpty(peers);

    assertTrue(dispatcher.assess().candidates().getFirst().held());
    assertTrue(dispatcher.tick().isEmpty());
    assertNull(owedSince("qits-held-service"), "a request carries it, so no wait starts");

    Instant before = Instant.now().minus(Duration.ofHours(2)).truncatedTo(ChronoUnit.MICROS);
    store.recordOwed(Set.of("qits-held-service"), Set.of(), before);
    dispatcher.explain(Instant.now());
    assertTrue(dispatcher.tick().isEmpty());
    assertEquals(before, owedSince("qits-held-service"), "a wait it had is kept while held");

    // The debt is paid: main pins the released version now.
    scanned(
        "qits-held-service",
        "catalog-qits-held-service",
        ParsedPin.of(
            Ecosystem.MAVEN,
            "pom.xml",
            "eu.wohlben.qits:qits-h",
            "2026.913.1",
            null,
            "dependency:eu.wohlben.qits:qits-h"));
    assertTrue(dispatcher.tick().isEmpty());
    assertNull(owedSince("qits-held-service"), "nothing owed, so no wait");
  }

  private Instant owedSince(String repository) {
    return store.repository(repository).orElseThrow().owedSince;
  }

  /**
   * <b>AND THE TOPOLOGY STILL OVERRULES IT.</b> An upstream that is itself owed goes before its
   * consumer whatever the clock last did to either, and an idle queue does not let the consumer go
   * beside it.
   */
  @Test
  void anOwedUpstreamGoesBeforeItsConsumerWhateverTheQueueAndTheWait() {
    inventory.clear();
    owes("qits-zzz-lib", "eu.wohlben.qits:qits-agents-lib");
    owesItsSubmodule("qits-aaa-consumer", "qits-zzz-lib");
    lastReached("qits-zzz-lib", Instant.now().minus(Duration.ofHours(1)));
    lastReached("qits-aaa-consumer", Instant.now().minus(Duration.ofDays(14)));
    Fixture.scriptCiQueueEmpty(peers);

    assertEquals(
        "qits-aaa-consumer",
        dispatcher.assess().candidates().get(0).repository(),
        "the starved one IS first in the order handed to BumpOrder");
    assertEquals(List.of("qits-zzz-lib"), repositoriesOf(dispatcher.tick()));
    assertEquals(0, asks("catalog-qits-aaa-consumer"), "it waits on the upstream's release");
  }

  // --- qits-1696: a knot beside READY work, and the door that shows it ---------------------------

  /**
   * Two repositories that each carry the other as a submodule — a knot — and one READY repository
   * beside them: the shape of 2026-10-28, where thirty READY bumps kept a cycle from ever being
   * broken.
   */
  private void aKnotBesideReadyWork() {
    inventory.clear();
    owesItsSubmodule("qits-knot-a", "qits-knot-b");
    owesItsSubmodule("qits-knot-b", "qits-knot-a");
    owes("qits-ready-c", "eu.wohlben.qits:qits-c");
    Fixture.scriptCiQueueEmpty(peers);
  }

  /**
   * <b>THE KNOT IS BROKEN IN THE SAME TICK AS THE READY WORK (qits-1696)</b> — after it, once, and
   * only because the READY work left room.
   */
  @Test
  void aKnotIsBrokenInTheSameTickAsReadyWork() {
    aKnotBesideReadyWork();

    BumpDispatcher.Decision decision = dispatcher.explain(Instant.now());
    assertEquals("DISPATCH", decision.outcome());
    assertEquals(
        "the next 2 bumps are qits-ready-c, qits-knot-a (breaking a cycle, it waits on"
            + " qits-knot-b) (4 of 5 release request(s) free for bumps, 1 per node kept for"
            + " normal development)",
        decision.summary());

    assertEquals(List.of("qits-ready-c", "qits-knot-a"), repositoriesOf(dispatcher.tick()));
    assertEquals(0, asks("catalog-qits-knot-b"), "one break per tick");
  }

  /**
   * <b>{@code GET /bumps/standing} SHOWS THE DECISION AND THE WHOLE OWED SET, AND SENDS NOTHING</b>
   * (qits-1696). Read as {@code qits:agent}, the role an agent investigating a stuck bump holds; the
   * tick after the read still opens exactly what the read said it would.
   */
  @Test
  void theStandingDoorShowsTheDecisionAndTheOwedSetAndSendsNothing() {
    aKnotBesideReadyWork();

    ValidatableResponse standing =
        given()
            .header("Authorization", SuiteBearers.bearer("dyn-workspace-agent", "qits:agent"))
            .get("/maintenance/api/bumps/standing")
            .then()
            .statusCode(200);

    standing
        .body("outcome", is("DISPATCH"))
        .body("capacity", is(5))
        .body("free", is(4))
        .body("ciQueued", is(0))
        .body("owed", is(3))
        .body("held", is(0))
        .body("picks.repository", contains("qits-ready-c", "qits-knot-a"))
        .body("picks.cycleBroken", contains(false, true))
        .body("picks[1].blockedBy", contains("qits-knot-b"))
        .body(
            "standing.repository",
            contains("qits-ready-c", "qits-knot-a", "qits-knot-b"))
        .body("standing.reason", contains("READY", "BLOCKED", "BLOCKED"))
        .body("standing[1].blockedBy", contains("qits-knot-b"))
        .body("standing[0].changes[0].ecosystem", is("maven"))
        .body("standing[0].changes[0].name", is("eu.wohlben.qits:qits-c"))
        .body("standing[0].changes[0].from", is("2026.901.1"))
        .body("standing[0].changes[0].to", is("2026.913.1"))
        .body("standing[1].changes[0].ecosystem", is("gitlink"))
        .body("standing[1].changes[0].name", is("qits-knot-b"))
        .body("refused", empty());

    assertEquals(0, asks("catalog-qits-ready-c"), "a read opens nothing");
    assertEquals(0, asks("catalog-qits-knot-a"));
    assertEquals(0, asks("catalog-qits-knot-b"));
    assertEquals(List.of("qits-ready-c", "qits-knot-a"), repositoriesOf(dispatcher.tick()));
  }

  /**
   * <b>THE STANDING SHOWS SINCE WHEN EACH REPOSITORY IS OWED</b> (qits-2094) — the stamp a tick
   * wrote, and none where no tick has walked yet: the read itself stamps nothing.
   */
  @Test
  void theStandingDoorShowsSinceWhenEachRepositoryIsOwed() {
    inventory.clear();
    owes("qits-early-service", "eu.wohlben.qits:qits-e");
    owes("qits-late-service", "eu.wohlben.qits:qits-l");
    store.recordOwed(Set.of("qits-early-service"), Set.of(), Instant.parse("2026-11-11T19:15:00Z"));
    Fixture.scriptCiQueueEmpty(peers);

    given()
        .header("Authorization", SuiteBearers.bearer("dyn-workspace-agent", "qits:agent"))
        .get("/maintenance/api/bumps/standing")
        .then()
        .statusCode(200)
        .body("standing.repository", contains("qits-early-service", "qits-late-service"))
        .body("standing[0].owedSince", is("2026-11-11T19:15:00Z"))
        .body("standing[1].owedSince", is((Object) null));

    assertNull(owedSince("qits-late-service"), "a read stamps nothing");
  }

  /**
   * <b>A REPOSITORY OWED A RE-OFFER GOES FIRST</b> (qits-1578). Its dependency bump was stranded on
   * a request that closed, so the dispatcher reached it recently — least-recently-dispatched alone
   * would put it behind one reached a fortnight ago, and with room for one it would wait a whole
   * tick or more. Marked, it goes first; the main-only request it is opened clears the mark, and
   * the order falls back to the clock.
   */
  @Test
  void aRepositoryOwedAReofferGoesBeforeAnOlderDispatchedOneAndItsMarkIsCleared() {
    inventory.clear();
    owes("qits-aaa-service", "eu.wohlben.qits:qits-agents-early");
    owes("qits-zzz-service", "eu.wohlben.qits:qits-agents-late");
    lastReached("qits-aaa-service", Instant.now().minus(Duration.ofDays(14)));
    lastReached("qits-zzz-service", Instant.now().minus(Duration.ofMinutes(5)));
    store.markReofferOwed("qits-zzz-service", Instant.now());
    // One CI slot free for bumps.
    Fixture.scriptCiRoom(peers, 1);

    assertEquals(1, dispatcher.explain(Instant.now()).free());
    assertEquals(
        List.of("qits-zzz-service", "qits-aaa-service"),
        dispatcher.assess().candidates().stream().map(BumpOrder.Candidate::repository).toList(),
        "the marked one ahead of the one reached longest ago");
    assertEquals(List.of("qits-zzz-service"), repositoriesOf(dispatcher.tick()));
    assertEquals(0, asks("catalog-qits-aaa-service"), "it waits for the next tick");
    assertNull(
        store.repository("qits-zzz-service").orElseThrow().reofferOwedAt,
        "the main-only request is the re-offer; the mark is cleared");
  }

  /**
   * <b>Reproduction (qits-1653): AN EMBEDDED SPA'S RELEASE PUTS THE SERVICE THAT EMBEDS IT FIRST.</b>
   * Three repositories are owed maven bumps and were reached days ago; the service embedding {@code
   * qits-system-frontend} owes only that gitlink, was reached five minutes ago and has no request
   * open. By the clock alone it sorts last and, with room for one, waits behind every other owed
   * repository while the released SPA is not live. The upstream hook marks it, and the next tick
   * opens it first.
   */
  @Test
  void anEmbeddedSpasReleasePutsTheServiceThatEmbedsItFirst() {
    inventory.clear();
    owes("qits-aaa-service", "eu.wohlben.qits:qits-a");
    owes("qits-bbb-service", "eu.wohlben.qits:qits-b");
    owes("qits-ccc-service", "eu.wohlben.qits:qits-c");
    owesItsSubmodule("qits-system-service", "qits-system-frontend");
    lastReached("qits-aaa-service", Instant.now().minus(Duration.ofDays(3)));
    lastReached("qits-bbb-service", Instant.now().minus(Duration.ofDays(2)));
    lastReached("qits-ccc-service", Instant.now().minus(Duration.ofDays(1)));
    lastReached("qits-system-service", Instant.now().minus(Duration.ofMinutes(5)));
    // One CI slot free for bumps.
    Fixture.scriptCiRoom(peers, 1);

    // Without the mark, least-recently-dispatched puts the just-served service last.
    assertEquals(
        List.of("qits-aaa-service", "qits-bbb-service", "qits-ccc-service", "qits-system-service"),
        dispatcher.assess().candidates().stream().map(BumpOrder.Candidate::repository).toList());

    store.markReofferOwed("qits-system-service", Instant.now());

    assertNotNull(store.repository("qits-system-service").orElseThrow().reofferOwedAt);
    assertEquals(
        "qits-system-service",
        dispatcher.assess().candidates().getFirst().repository(),
        "the marked one ahead of every repository reached longer ago");
    assertEquals(List.of("qits-system-service"), repositoriesOf(dispatcher.tick()));
    assertEquals(0, asks("catalog-qits-aaa-service"), "the rest wait for the next tick");
    assertNull(
        store.repository("qits-system-service").orElseThrow().reofferOwedAt,
        "the main-only request clears the mark");
  }

  /** The mark only reorders: a marked repository with an open request is still held. */
  @Test
  void aRepositoryOwedAReofferIsStillHeldByAnOpenRequest() {
    Fixture.scriptCiQueueEmpty(peers);
    scriptListing(
        Fixture.CATALOG_ID,
        Fixture.REPOSITORY,
        "[{\"id\":\"open-one\",\"state\":\"PENDING\",\"mergedSha\":null}]");
    store.markReofferOwed(Fixture.REPOSITORY, Instant.now());

    assertTrue(dispatcher.assess().candidates().getFirst().held());
    assertTrue(dispatcher.tick().isEmpty());
    assertNotNull(
        store.repository(Fixture.REPOSITORY).orElseThrow().reofferOwedAt,
        "nothing was opened, so the mark stays");
  }

  /** A legacy group row does not count as the dispatcher reaching a repository. */
  @Test
  void onlyMainOnlyRequestsCountAsTheDispatcherReachingARepository() {
    lastReached(Fixture.REPOSITORY, Instant.now().minus(Duration.ofDays(1)));
    store.recordOpenedRequest(
        "a-group-ask", Fixture.REPOSITORY, "maintenance/dependencies",
        MtReleaseRequest.GROUP_BUMP, null, Instant.now());

    Instant reached = store.lastDispatchedAt().get(Fixture.REPOSITORY);
    assertTrue(reached.isBefore(Instant.now().minus(Duration.ofHours(1))), reached.toString());
    assertFalse(store.lastDispatchedAt().containsKey("never-" + UUID.randomUUID()));
    assertTrue(
        store.bumps(Fixture.REPOSITORY, 50).stream()
            .noneMatch(row -> BumpMode.GROUP.name().equals(row.mode)));
  }

  // --- fixtures -----------------------------------------------------------------------------------

  /** A repository with one INTERNAL maven pin a release has moved past, and qits-projects scripted. */
  private void owes(String repository, String dependency) {
    scanned(repository, "catalog-" + repository, internalPin(dependency));
    store.recordLatestIfNewer(Ecosystem.MAVEN, dependency, "2026.913.1", "test", Instant.now());
  }

  private static ParsedPin internalPin(String dependency) {
    return ParsedPin.of(
        Ecosystem.MAVEN, "pom.xml", dependency, "2026.901.1", null, "dependency:" + dependency);
  }

  /** …and one whose pending change is the SUBMODULE it carries — the edge BumpOrder reads by name. */
  private void owesItsSubmodule(String repository, String submodule) {
    scanned(
        repository,
        "catalog-" + repository,
        ParsedPin.of(
            Ecosystem.GITLINK,
            ".gitmodules",
            submodule,
            "1111111111111111111111111111111111111111",
            null,
            "gitlink:webui"));
    store.recordLatestIfNewer(
        Ecosystem.GITLINK,
        submodule,
        "2026.913.1",
        GitlinkSha.of("2222222222222222222222222222222222222222"),
        Instant.now());
  }

  private void scanned(String repository, String catalogId, ParsedPin pin) {
    scanned(repository, catalogId, pin, RepositoryStatus.OK);
  }

  /** The same row under a status other than OK — what the dispatcher's status gate reads. */
  private void scanned(
      String repository, String catalogId, ParsedPin pin, RepositoryStatus status) {
    store.replaceInventory(
        repository,
        Fixture.PROJECT,
        catalogId,
        null,
        "main",
        status,
        "sha-" + repository,
        null,
        List.of(pin),
        List.of(GroupConfig.Group.ofKind(GroupConfig.DEFAULT_GROUP, PinKind.INTERNAL)),
        GroupSource.DEFAULT,
        candidate -> PinKind.INTERNAL,
        Instant.now());
    if (catalogId != null) {
      answersMainOnly(catalogId, repository);
    }
    // Main is still at the commit the pins were read at (qits-3995): the dispatcher reads it first.
    peers.answer(
        PeerTarget.GITHOST,
        "/git/" + Fixture.PROJECT + "/" + repository + "/tree/main",
        FakePeers.Scripted.ok("{\"entries\":[]}", Map.of("Git-Commit-Sha", "sha-" + repository)));
  }

  /**
   * A main-only request the dispatcher opened for this repository at that time, already gone.
   *
   * <p><b>It carries no changes on purpose</b>: it is history — what the tiebreak reads — and a row
   * whose changes matched the pending set would HOLD the repository instead, a different rule.
   */
  private void lastReached(String repository, Instant at) {
    String id = "reached-" + repository + "-" + at.toEpochMilli();
    store.recordOpenedRequest(
        id, repository, "main", MtReleaseRequest.MAIN_ONLY, List.<Change>of(), at);
  }
}

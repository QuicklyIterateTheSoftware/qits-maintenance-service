package eu.wohlben.qits.maintenance.automation;

import static eu.wohlben.qits.maintenance.automation.AutomationFixture.CURRENT_POM;
import static eu.wohlben.qits.maintenance.automation.AutomationFixture.EVENTSTREAM;
import static eu.wohlben.qits.maintenance.automation.AutomationFixture.FOLD_A;
import static eu.wohlben.qits.maintenance.automation.AutomationFixture.FOLD_B;
import static eu.wohlben.qits.maintenance.automation.AutomationFixture.PUSHED;
import static eu.wohlben.qits.maintenance.automation.AutomationFixture.REQUEST;
import static eu.wohlben.qits.maintenance.automation.AutomationFixture.STALE_POM;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.bootstrap.graph.Ecosystem;
import eu.wohlben.qits.bootstrap.graph.manifest.ParsedPin;
import eu.wohlben.qits.eventstream.control.EventFrame;
import eu.wohlben.qits.maintenance.api.Fixture;
import eu.wohlben.qits.maintenance.api.InventoryReset;
import eu.wohlben.qits.maintenance.bus.ReleaseReleasedListener;
import eu.wohlben.qits.maintenance.bump.BumpDispatcher;
import eu.wohlben.qits.maintenance.bump.BumpOrder;
import eu.wohlben.qits.maintenance.bump.BumpService;
import eu.wohlben.qits.maintenance.bump.CiClient;
import eu.wohlben.qits.maintenance.bump.ReleaseRequestClient;
import eu.wohlben.qits.maintenance.dto.ReleaseRequestAutomationsDto.AutomationDto;
import eu.wohlben.qits.maintenance.dto.ReleaseRequestAutomationsDto;
import eu.wohlben.qits.maintenance.entity.MtBump;
import eu.wohlben.qits.maintenance.entity.MtReleaseRequest;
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
import eu.wohlben.qits.maintenance.persistence.MaintenanceStore;
import eu.wohlben.qits.maintenance.scan.ScanService;
import eu.wohlben.qits.maintenance.scan.ScanTrigger;
import eu.wohlben.qits.maintenance.work.WorkQueue;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * <b>Upstream publication</b> (qits-1133): the "latest moved" hook re-planning an open request's
 * dependency bump, the starvation guard, the main-only LOWEST request the dispatcher opens where no
 * request is open, and its withdrawal when its pre-run finds nothing. Always on since qits-1133 R5
 * removed {@code qits.maintenance.pre-run.upstream.enabled}; the one switch left is the {@code
 * dependency-bump} kind's own, whose off arm {@code DependencyBumpSwitchedOffTest} pins.
 */
@QuarkusTest
@TestProfile(DependencyBumpOn.class)
class UpstreamReplanTest {

  private static final String RUN = "run-upstream";

  /** The main-only request the dispatcher opens. */
  private static final String MAIN_REQUEST = "8e1f0c3a-2b4d-4e6f-8a9b-0c1d2e3f4a5b";

  @Inject UpstreamReplan upstream;

  @Inject AutomationService automations;

  @Inject BumpDispatcher dispatcher;

  @Inject ReleaseReleasedListener released;

  @Inject BumpService bumps;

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
    Fixture.scriptBranchAbsent(peers);
    Fixture.scriptCiAccepts(peers, RUN);
    // Who publishes each internal pin: a bump's changelog ranges need a source repository (qits-893).
    Fixture.seedProducers(store);
    AutomationFixture.scriptFold(peers, FOLD_A, true);
    AutomationFixture.scriptManifests(peers, FOLD_A, STALE_POM, null);
    AutomationFixture.scriptRequest(peers, REQUEST, "PENDING", FOLD_A);
    Fixture.scriptForeignBranchAt(
        peers,
        AutomationFixture.branch(DependencyBumpAutomation.KIND, REQUEST),
        AutomationFixture.BEFORE);
    scans.request(ScanScope.ALL, null, ScanTrigger.MANUAL);
    queue.awaitIdle(Duration.ofSeconds(60));
  }

  @AfterEach
  void drain() {
    queue.awaitIdle(Duration.ofSeconds(30));
  }

  /** The repository's open-request listing: one request in this state with this CI gate. */
  private void listing(String state, String ciGate) {
    peers.answer(
        PeerTarget.PROJECTS,
        Fixture.RELEASE_REQUESTS_PATH,
        FakePeers.Scripted.ok(
            "{\"requests\":[{\"id\":\"" + REQUEST + "\",\"state\":\"" + state + "\",\"mergedSha\":\""
                + FOLD_A + "\",\"gates\":[{\"kind\":\"CI\",\"state\":\"" + ciGate
                + "\",\"detail\":null}]}]}"));
  }

  /** What qits-projects answers for the main-only request: PENDING at FOLD_A with these sources. */
  private void scriptMainRequestSources(String sources) {
    peers.answer(
        PeerTarget.PROJECTS,
        Fixture.RELEASE_REQUESTS_PATH + "/" + MAIN_REQUEST,
        FakePeers.Scripted.ok(
            "{\"request\":{\"id\":\"" + MAIN_REQUEST + "\",\"state\":\"PENDING\",\"mergedSha\":\""
                + FOLD_A + "\",\"sources\":[" + sources + "]}}"));
  }

  private List<MtBump> bumpRows(String requestId) {
    return store.automationHistory(requestId, DependencyBumpAutomation.KIND);
  }

  private void latestMoved() {
    upstream.latestMoved(Ecosystem.MAVEN, EVENTSTREAM);
    // Twice: the re-plan runs on the worker and queues its own dispatch behind the first barrier.
    queue.awaitIdle(Duration.ofSeconds(30));
    queue.awaitIdle(Duration.ofSeconds(30));
  }

  // --- an open request ----------------------------------------------------------------------

  /**
   * An open request that is not READY has its bump re-planned on its current fold, and the restart
   * is counted against the starvation guard.
   */
  @Test
  void anOpenRequestHasItsBumpReplannedOnItsFold() {
    listing("PENDING", "PENDING");

    latestMoved();

    List<MtBump> rows = bumpRows(REQUEST);
    assertEquals(1, rows.size(), rows.toString());
    MtBump row = rows.getFirst();
    assertEquals(BumpTrigger.UPSTREAM.name(), row.trigger);
    assertEquals(FOLD_A, row.foldSha);
    assertEquals(BumpStatus.RUNNING.name(), row.status, row.message);
    assertEquals(1, store.upstreamRestarts(REQUEST));
  }

  /**
   * The listing with the pre-run state and the QA phase as qits-projects draws them (qits-3008); a
   * null QA leaves the phase out.
   */
  private void listingInFlight(String preRun, String qa) {
    peers.answer(
        PeerTarget.PROJECTS,
        Fixture.RELEASE_REQUESTS_PATH,
        FakePeers.Scripted.ok(
            "{\"requests\":[{\"id\":\"" + REQUEST + "\",\"state\":\"PENDING\",\"mergedSha\":\""
                + FOLD_A + "\",\"gates\":[{\"kind\":\"CI\",\"state\":\"PENDING\","
                + "\"detail\":null}],\"preRun\":{\"state\":\"" + preRun + "\"},"
                + "\"pipeline\":{\"phases\":["
                + (qa == null ? "" : "{\"phase\":\"QA\",\"state\":\"" + qa + "\"}")
                + "]}}]}"));
  }

  /**
   * <b>A fold whose automations are at work is frozen</b> (qits-3008): an upstream release does not
   * re-plan its bump, which would re-fold it and start the automations over
   * (qits-workspaces-service-rr-399), and counts no restart.
   */
  @Test
  void aFoldWhosePreRunIsRunningIsNotReplanned() {
    listingInFlight("RUNNING", "WAITING_FOR_PRE_RUN");

    latestMoved();

    assertTrue(bumpRows(REQUEST).isEmpty(), bumpRows(REQUEST).toString());
    assertEquals(0, store.upstreamRestarts(REQUEST));
  }

  /** A fold whose QA run is queued or running is frozen the same way (qits-3008). */
  @Test
  void aFoldWhoseQaRunsIsNotReplanned() {
    listingInFlight("PASSED", "RUNNING");
    latestMoved();
    assertTrue(bumpRows(REQUEST).isEmpty(), bumpRows(REQUEST).toString());

    listingInFlight("PASSED", "PENDING");
    latestMoved();
    assertTrue(bumpRows(REQUEST).isEmpty(), bumpRows(REQUEST).toString());
    assertEquals(0, store.upstreamRestarts(REQUEST));
  }

  /**
   * A fold held in front of QA — the pre-run passed, the upstream-in-flight gate holds it, no run —
   * is not in flight: that gate waits for exactly this re-plan (qits-3008 keeps it).
   */
  @Test
  void aFoldHeldInFrontOfQaIsStillReplanned() {
    listingInFlight("PASSED", null);

    latestMoved();

    List<MtBump> rows = bumpRows(REQUEST);
    assertEquals(1, rows.size(), rows.toString());
    assertEquals(BumpTrigger.UPSTREAM.name(), rows.getFirst().trigger);
    assertEquals(1, store.upstreamRestarts(REQUEST));
  }

  /** A READY request has its verdict; an upstream release does not restart it (Q2). */
  @Test
  void aReadyRequestIsLeftAlone() {
    listing("READY", "PASSED");

    latestMoved();

    assertTrue(bumpRows(REQUEST).isEmpty());
  }

  /** A fold that already carries the upstream release opens nothing and counts nothing. */
  @Test
  void aFreshPlanOpensNothing() {
    AutomationFixture.scriptManifests(peers, FOLD_A, CURRENT_POM, null);
    listing("PENDING", "PENDING");

    latestMoved();

    assertTrue(bumpRows(REQUEST).isEmpty());
    assertEquals(0, store.upstreamRestarts(REQUEST));
  }

  /**
   * <b>The starvation guard.</b> Three upstream restarts without a QA verdict and the request is left
   * alone; its CI gate reaching a verdict resets the count and the next release re-plans it again.
   */
  @Test
  void threeRestartsWithoutAVerdictStopTheReplanning() {
    for (int restart = 0; restart < UpstreamReplan.STARVATION_RESTARTS; restart++) {
      store.recordUpstreamRestart(REQUEST, Fixture.REPOSITORY, Instant.now());
    }
    listing("PENDING", "PENDING");

    latestMoved();
    assertTrue(bumpRows(REQUEST).isEmpty(), "starved: left alone until it has a verdict");

    listing("PENDING", "FAILED");
    latestMoved();
    assertEquals(1, bumpRows(REQUEST).size(), "a verdict re-arms it");
    assertEquals(1, store.upstreamRestarts(REQUEST), "counted from zero again");
  }

  // --- an embedded SPA's release: the consumer owed first (qits-1653) ---------------------------

  /** The fixture's submodule: {@code webui}, a GITLINK INTERNAL by construction. */
  private static final String FRONTEND = "qits-ci-frontend";

  /** The repository's open-request listing: readable, and nothing open. */
  private void noOpenRequest() {
    peers.answer(
        PeerTarget.PROJECTS,
        Fixture.RELEASE_REQUESTS_PATH,
        FakePeers.Scripted.ok("{\"requests\":[]}"));
  }

  private Instant reofferOwedAt() {
    return store.repository(Fixture.REPOSITORY).orElseThrow().reofferOwedAt;
  }

  /**
   * <b>A GITLINK release with no open request marks its consumer owed a re-offer</b> (qits-1653):
   * the embedded SPA is not live until the service that embeds it releases, so the dispatcher sorts
   * that service first rather than behind its own recent dispatch.
   */
  @Test
  void aGitlinkReleaseWithNoOpenRequestMarksItsConsumerOwed() {
    noOpenRequest();
    assertNull(reofferOwedAt());

    upstream.replanConsumers(Ecosystem.GITLINK, FRONTEND);
    queue.awaitIdle(Duration.ofSeconds(30));

    assertNotNull(reofferOwedAt(), "first in the dispatcher's queue");
    assertTrue(bumpRows(REQUEST).isEmpty(), "nothing is re-planned where nothing is open");
  }

  /**
   * A maven release with no open request marks nothing: a library has cascades of consumers, and
   * putting every one first would erase the order the dispatcher keeps.
   */
  @Test
  void aMavenReleaseWithNoOpenRequestMarksNothing() {
    noOpenRequest();

    upstream.replanConsumers(Ecosystem.MAVEN, EVENTSTREAM);
    queue.awaitIdle(Duration.ofSeconds(30));

    assertNull(reofferOwedAt());
  }

  /**
   * A GITLINK release onto an open request re-plans it as every upstream does, and marks nothing:
   * the release is already on its way.
   */
  @Test
  void aGitlinkReleaseOntoAnOpenRequestReplansItAndMarksNothing() {
    listing("PENDING", "PENDING");

    upstream.replanConsumers(Ecosystem.GITLINK, FRONTEND);
    queue.awaitIdle(Duration.ofSeconds(30));
    queue.awaitIdle(Duration.ofSeconds(30));

    List<MtBump> rows = bumpRows(REQUEST);
    assertEquals(1, rows.size(), rows.toString());
    assertEquals(BumpTrigger.UPSTREAM.name(), rows.getFirst().trigger);
    assertEquals(1, store.upstreamRestarts(REQUEST));
    assertNull(reofferOwedAt());
  }

  /** A listing that could not be read is not "no open request": nothing is marked. */
  @Test
  void anUnreadableListingMarksNothing() {
    Fixture.scriptReleaseRequestUnreachable(peers);

    upstream.replanConsumers(Ecosystem.GITLINK, FRONTEND);
    queue.awaitIdle(Duration.ofSeconds(30));

    assertNull(reofferOwedAt());
    assertTrue(bumpRows(REQUEST).isEmpty());
  }

  // --- no open request: the dispatcher's main-only request -------------------------------------

  /**
   * With no open request, the dispatcher opens a MAIN-ONLY LOWEST request where it would have cut a
   * group branch — no {@code mt_bump} row, no branch — remembers it as its own, and holds the
   * repository while it is on its way.
   */
  @Test
  void theDispatcherOpensAMainOnlyLowestRequestInsteadOfAGroupBranch() {
    Fixture.scriptCiQueueEmpty(peers);
    // One body for both routes on the collection: the listing reads `requests` (none open), the ask
    // reads `request`.
    peers.answer(
        PeerTarget.PROJECTS,
        Fixture.RELEASE_REQUESTS_PATH,
        FakePeers.Scripted.ok(
            "{\"requests\":[],\"request\":{\"id\":\"" + MAIN_REQUEST + "\",\"state\":\"PENDING\"}}"));
    peers.answer(
        PeerTarget.PROJECTS,
        Fixture.RELEASE_REQUESTS_PATH + "/" + MAIN_REQUEST,
        FakePeers.Scripted.ok(
            "{\"request\":{\"id\":\"" + MAIN_REQUEST + "\",\"state\":\"PENDING\"}}"));

    List<UUID> sent = dispatcher.tick();
    queue.awaitIdle(Duration.ofSeconds(30));

    assertEquals(List.of(UUID.fromString(MAIN_REQUEST)), sent);
    String ask =
        peers.bodiesFor(Fixture.RELEASE_REQUESTS_PATH).stream()
            .filter(java.util.Objects::nonNull)
            .findFirst()
            .orElseThrow(() -> new AssertionError("no release ask was posted"));
    assertTrue(ask.contains("\"branch\":\"main\""), ask);
    assertTrue(ask.contains("\"priority\":\"LOWEST\""), ask);
    MtReleaseRequest opened =
        store.newestOpenedRequest(Fixture.REPOSITORY, MtReleaseRequest.MAIN_ONLY).orElseThrow();
    assertEquals(MAIN_REQUEST, opened.requestId);
    assertEquals("main", opened.branch);
    assertTrue(store.openedByMaintenance(MAIN_REQUEST));
    assertTrue(
        store.bumps(Fixture.REPOSITORY, 50).stream()
            .noneMatch(row -> BumpMode.GROUP.name().equals(row.mode)),
        "no maintenance/<group> branch was asked for");

    assertTrue(dispatcher.tick().isEmpty(), "held while its request is on its way");
  }

  /**
   * The main-only request's pre-run finds the fold already current: there is nothing to release, so
   * this service withdraws it — and the DERIVED kinds are not run on a request that is gone.
   */
  @Test
  void aMainOnlyRequestWhosePreRunFindsNothingIsWithdrawn() {
    store.recordOpenedRequest(
        MAIN_REQUEST, Fixture.REPOSITORY, "main", MtReleaseRequest.MAIN_ONLY, List.of(),
        Instant.now());
    AutomationFixture.scriptManifests(peers, FOLD_A, CURRENT_POM, null);
    scriptMainRequestSources("{\"kind\":\"BRANCH\",\"name\":\"main\"}");
    String withdraw = Fixture.RELEASE_REQUESTS_PATH + "/" + MAIN_REQUEST + "/withdraw";
    peers.answer(
        PeerTarget.PROJECTS,
        withdraw,
        FakePeers.Scripted.ok(
            "{\"request\":{\"id\":\"" + MAIN_REQUEST + "\",\"state\":\"WITHDRAWN\"}}"));

    ReleaseRequestAutomationsDto answer =
        automations.trigger(
            MAIN_REQUEST,
            new AutomationService.Fold(
                Fixture.REPOSITORY, FOLD_A, null, null, List.of("main"), null,
                List.of("WAITING", "NOT_APPLICABLE")));
    queue.awaitIdle(Duration.ofSeconds(30));

    assertEquals(
        AutomationState.FRESH.name(),
        AutomationFixture.entry(answer, DependencyBumpAutomation.KIND).state());
    assertEquals(1, peers.bodiesFor(withdraw).size());
    assertTrue(peers.bodiesFor(withdraw).getFirst().contains("nothing to bump"));
    assertNotNull(store.releaseRequest(MAIN_REQUEST).orElseThrow().withdrawnAt);
    AutomationDto screenshots =
        AutomationFixture.entry(answer, ScreenshotBaselinesAutomation.KIND);
    assertEquals(AutomationState.WAITING.name(), screenshots.state());
    assertTrue(screenshots.reason().contains("withdrawn"), screenshots.reason());
  }

  /**
   * <b>A request that carries more than main is never withdrawn</b> (qits-1166): qits-projects
   * folded a release tag into the request this service opened for main, so its pre-run finding
   * nothing to bump leaves the tag still to reach main — the request is kept.
   */
  @Test
  void aMainOnlyRequestThatAlsoCarriesATagIsKept() {
    store.recordOpenedRequest(
        MAIN_REQUEST, Fixture.REPOSITORY, "main", MtReleaseRequest.MAIN_ONLY, List.of(),
        Instant.now());
    AutomationFixture.scriptManifests(peers, FOLD_A, CURRENT_POM, null);
    scriptMainRequestSources(
        "{\"kind\":\"BRANCH\",\"name\":\"main\"},"
            + "{\"kind\":\"TAG\",\"name\":\"2026.1010.172542\"}");
    String withdraw = Fixture.RELEASE_REQUESTS_PATH + "/" + MAIN_REQUEST + "/withdraw";
    peers.answer(
        PeerTarget.PROJECTS,
        withdraw,
        FakePeers.Scripted.ok(
            "{\"request\":{\"id\":\"" + MAIN_REQUEST + "\",\"state\":\"WITHDRAWN\"}}"));

    ReleaseRequestAutomationsDto answer =
        automations.trigger(
            MAIN_REQUEST,
            new AutomationService.Fold(
                Fixture.REPOSITORY, FOLD_A, null, null, List.of("main"), null,
                List.of("WAITING", "NOT_APPLICABLE")));
    queue.awaitIdle(Duration.ofSeconds(30));

    assertEquals(
        AutomationState.FRESH.name(),
        AutomationFixture.entry(answer, DependencyBumpAutomation.KIND).state());
    assertTrue(peers.bodiesFor(withdraw).isEmpty(), "never asked to withdraw");
    assertTrue(
        store.releaseRequest(MAIN_REQUEST).orElseThrow().withdrawnAt == null, "and is kept");
    AutomationDto screenshots =
        AutomationFixture.entry(answer, ScreenshotBaselinesAutomation.KIND);
    assertFalse(
        screenshots.reason() != null && screenshots.reason().contains("withdrawn"),
        String.valueOf(screenshots.reason()));
  }

  /**
   * A main-only request whose fold is behind only on an EXTERNAL pin has nothing to release: the
   * bump never moves one (qits-1164), so its pre-run withdraws it like any current fold.
   */
  @Test
  void aMainOnlyRequestBehindOnlyExternallyIsWithdrawn() {
    store.recordOpenedRequest(
        MAIN_REQUEST, Fixture.REPOSITORY, "main", MtReleaseRequest.MAIN_ONLY, List.of(),
        Instant.now());
    AutomationFixture.scriptManifests(
        peers, FOLD_A, STALE_POM.replace("2026.811.1", "2026.821.3"), null);
    scriptMainRequestSources("{\"kind\":\"BRANCH\",\"name\":\"main\"}");
    String withdraw = Fixture.RELEASE_REQUESTS_PATH + "/" + MAIN_REQUEST + "/withdraw";
    peers.answer(
        PeerTarget.PROJECTS,
        withdraw,
        FakePeers.Scripted.ok(
            "{\"request\":{\"id\":\"" + MAIN_REQUEST + "\",\"state\":\"WITHDRAWN\"}}"));

    ReleaseRequestAutomationsDto answer =
        automations.trigger(
            MAIN_REQUEST,
            new AutomationService.Fold(
                Fixture.REPOSITORY, FOLD_A, null, null, List.of("main"), null,
                List.of("WAITING", "NOT_APPLICABLE")));
    queue.awaitIdle(Duration.ofSeconds(30));

    AutomationDto bump = AutomationFixture.entry(answer, DependencyBumpAutomation.KIND);
    assertEquals(AutomationState.FRESH.name(), bump.state(), bump.detail());
    assertEquals(1, peers.bodiesFor(withdraw).size());
    assertNotNull(store.releaseRequest(MAIN_REQUEST).orElseThrow().withdrawnAt);
  }

  /**
   * A main-only request whose pre-run DOES find a bump is the request that carries it — the
   * internal upgrade only, as every request (qits-1164).
   */
  @Test
  void aMainOnlyRequestWithABumpToWriteIsKept() {
    store.recordOpenedRequest(
        MAIN_REQUEST, Fixture.REPOSITORY, "main", MtReleaseRequest.MAIN_ONLY, List.of(),
        Instant.now());
    Fixture.scriptForeignBranchAt(
        peers,
        AutomationFixture.branch(DependencyBumpAutomation.KIND, MAIN_REQUEST),
        AutomationFixture.BEFORE);

    ReleaseRequestAutomationsDto answer =
        automations.trigger(
            MAIN_REQUEST,
            new AutomationService.Fold(
                Fixture.REPOSITORY, FOLD_A, null, null, List.of("main"), null, List.of()));
    queue.awaitIdle(Duration.ofSeconds(30));

    AutomationDto bump = AutomationFixture.entry(answer, DependencyBumpAutomation.KIND);
    assertEquals(AutomationState.REQUESTED.name(), bump.state(), bump.detail());
    assertEquals(
        List.of(EVENTSTREAM),
        eu.wohlben.qits.maintenance.bump.BumpService.changes(
                store.bump(UUID.fromString(bump.bumpId())).orElseThrow())
            .stream()
            .map(eu.wohlben.qits.maintenance.pending.Change::name)
            .toList(),
        "a main-only request carries no external upgrade");
    assertTrue(
        store.releaseRequest(MAIN_REQUEST).orElseThrow().withdrawnAt == null, "and is kept");
  }

  /**
   * <b>A request whose bump COMMITTED is never withdrawn as nothing to bump</b> (qits-1226). The
   * join is what makes qits-projects re-fold onto the bump's commit, and it asks for that fold's
   * pre-run before the join returns: the fold already carries the bump, so its pre-run is FRESH.
   * The committing row must already read SUCCEEDED by then — a row still RUNNING counted for
   * nothing, and qits-workspace-oci-rr-59..66 were withdrawn carrying the pin they were opened for.
   */
  @Test
  void aMainOnlyRequestWhoseBumpCommittedIsKeptThroughItsOwnRefold() {
    store.recordOpenedRequest(
        MAIN_REQUEST, Fixture.REPOSITORY, "main", MtReleaseRequest.MAIN_ONLY, List.of(),
        Instant.now());
    String branch = AutomationFixture.branch(DependencyBumpAutomation.KIND, MAIN_REQUEST);
    Fixture.scriptForeignBranchAt(peers, branch, AutomationFixture.BEFORE);
    scriptMainRequestSources(
        "{\"kind\":\"BRANCH\",\"name\":\"main\"},"
            + "{\"kind\":\"BRANCH\",\"name\":\"" + branch + "\"}");
    String withdraw = Fixture.RELEASE_REQUESTS_PATH + "/" + MAIN_REQUEST + "/withdraw";
    peers.answer(
        PeerTarget.PROJECTS,
        withdraw,
        FakePeers.Scripted.ok(
            "{\"request\":{\"id\":\"" + MAIN_REQUEST + "\",\"state\":\"WITHDRAWN\"}}"));
    AutomationDto planned =
        AutomationFixture.entry(
            automations.trigger(
                MAIN_REQUEST,
                new AutomationService.Fold(
                    Fixture.REPOSITORY, FOLD_A, null, null, List.of("main"), null, List.of())),
            DependencyBumpAutomation.KIND);
    queue.awaitIdle(Duration.ofSeconds(30));
    UUID id = UUID.fromString(planned.bumpId());
    assertEquals(BumpStatus.RUNNING.name(), store.bump(id).orElseThrow().status);

    // The run pushes its commit; the fold that commit makes is current, and qits-projects asks for
    // its pre-run INSIDE the join.
    Fixture.scriptForeignBranchAt(peers, branch, PUSHED);
    AutomationFixture.scriptManifests(peers, FOLD_B, CURRENT_POM, null);
    ReleaseRequestAutomationsDto[] refold = new ReleaseRequestAutomationsDto[1];
    AutomationFixture.scriptJoin(peers, MAIN_REQUEST, AutomationFixture.joined(MAIN_REQUEST));
    peers.onCall(
        PeerTarget.PROJECTS,
        AutomationFixture.joinPath(MAIN_REQUEST),
        () ->
            refold[0] =
                automations.trigger(
                    MAIN_REQUEST,
                    new AutomationService.Fold(
                        Fixture.REPOSITORY, FOLD_B, FOLD_A, List.of("pom.xml"),
                        List.of("main", branch), null,
                        List.of("WAITING", "NOT_APPLICABLE"))));
    Fixture.scriptRun(peers, RUN, "SUCCESS");

    bumps.poll(id);
    queue.awaitIdle(Duration.ofSeconds(30));

    assertNotNull(refold[0], "the join asked for the re-fold's pre-run");
    AutomationDto fresh = AutomationFixture.entry(refold[0], DependencyBumpAutomation.KIND);
    assertEquals(AutomationState.FRESH.name(), fresh.state(), fresh.detail());
    MtBump done = store.bump(id).orElseThrow();
    assertEquals(BumpStatus.SUCCEEDED.name(), done.status, done.message);
    assertEquals(PUSHED, done.resultSha);
    assertTrue(done.message.contains("joined to release request"), done.message);
    assertTrue(peers.bodiesFor(withdraw).isEmpty(), "never asked to withdraw");
    assertTrue(
        store.releaseRequest(MAIN_REQUEST).orElseThrow().withdrawnAt == null, "and is kept");
  }

  /**
   * <b>A head that could not be read is not "nothing to bump"</b> (qits-206). It used to end the
   * green run FRESH, and a main-only request whose bump had in fact been pushed was withdrawn as
   * carrying nothing. The row stays RUNNING and nothing is withdrawn; the next poll, with the head
   * readable, finds the push and joins it.
   */
  @Test
  void aMainOnlyRequestIsNotWithdrawnOnAnUnreadableHead() {
    store.recordOpenedRequest(
        MAIN_REQUEST, Fixture.REPOSITORY, "main", MtReleaseRequest.MAIN_ONLY, List.of(),
        Instant.now());
    String branch = AutomationFixture.branch(DependencyBumpAutomation.KIND, MAIN_REQUEST);
    Fixture.scriptForeignBranchAt(peers, branch, AutomationFixture.BEFORE);
    scriptMainRequestSources("{\"kind\":\"BRANCH\",\"name\":\"main\"}");
    String withdraw = Fixture.RELEASE_REQUESTS_PATH + "/" + MAIN_REQUEST + "/withdraw";
    peers.answer(
        PeerTarget.PROJECTS,
        withdraw,
        FakePeers.Scripted.ok(
            "{\"request\":{\"id\":\"" + MAIN_REQUEST + "\",\"state\":\"WITHDRAWN\"}}"));
    AutomationDto planned =
        AutomationFixture.entry(
            automations.trigger(
                MAIN_REQUEST,
                new AutomationService.Fold(
                    Fixture.REPOSITORY, FOLD_A, null, null, List.of("main"), null, List.of())),
            DependencyBumpAutomation.KIND);
    queue.awaitIdle(Duration.ofSeconds(30));
    UUID id = UUID.fromString(planned.bumpId());
    assertEquals(BumpStatus.RUNNING.name(), store.bump(id).orElseThrow().status);

    // The run pushes, and the git host fails the one read that would have seen it.
    Fixture.scriptForeignBranchUnreachable(peers, branch);
    Fixture.scriptRun(peers, RUN, "SUCCESS");
    bumps.poll(id);
    queue.awaitIdle(Duration.ofSeconds(30));

    MtBump waiting = store.bump(id).orElseThrow();
    assertEquals(BumpStatus.RUNNING.name(), waiting.status, waiting.message);
    assertTrue(peers.bodiesFor(withdraw).isEmpty(), "never asked to withdraw");
    assertTrue(
        store.releaseRequest(MAIN_REQUEST).orElseThrow().withdrawnAt == null, "and is kept");
    assertTrue(peers.bodiesFor(AutomationFixture.joinPath(MAIN_REQUEST)).isEmpty());

    Fixture.scriptForeignBranchAt(peers, branch, PUSHED);
    AutomationFixture.scriptJoin(peers, MAIN_REQUEST, AutomationFixture.joined(MAIN_REQUEST));
    bumps.poll(id);
    queue.awaitIdle(Duration.ofSeconds(30));

    MtBump done = store.bump(id).orElseThrow();
    assertEquals(BumpStatus.SUCCEEDED.name(), done.status, done.message);
    assertEquals(PUSHED, done.resultSha);
    assertEquals(1, peers.bodiesFor(AutomationFixture.joinPath(MAIN_REQUEST)).size());
    assertTrue(peers.bodiesFor(withdraw).isEmpty(), "still never asked to withdraw");
  }

  // --- the race: a request that releases while its re-planned bump waits (qits-1578) -----------

  /**
   * <b>Reproduction (qits-1578, qits-system-service-rr-67, run 934e4822).</b> An upstream release
   * re-plans the bump onto the consumer's open request while the automation slots are full; the
   * request releases before a slot frees, so the row that finally reaches the front would run onto
   * a fold branch that is gone. It ends SUPERSEDED with no CI run, and once the request finalized
   * with main still on the old pin, the dispatcher's next tick re-offers the bump against main —
   * FIRST, ahead of a repository it reached a fortnight ago, under a cap of one.
   */
  @Test
  void aBumpStrandedOnARequestThatReleasedWhileItWaitedIsReofferedAgainstMainFirst() {
    // 1. The consumer, pinned at 2026.811.1 on main, has an open main-only request at FOLD_A.
    store.recordOpenedRequest(
        REQUEST, Fixture.REPOSITORY, "main", MtReleaseRequest.MAIN_ONLY, List.of(),
        Instant.now());
    listing("PENDING", "PENDING");
    List<UUID> busy = new java.util.ArrayList<>();
    for (String other :
        List.of(
            "6e1f0c3a-2b4d-4e6f-8a9b-0c1d2e3f4a5b", "7e1f0c3a-2b4d-4e6f-8a9b-0c1d2e3f4a5b")) {
      busy.add(
          store.openAutomation(
              new MaintenanceStore.AutomationOpening(
                  Fixture.REPOSITORY,
                  ScreenshotBaselinesAutomation.KIND,
                  other,
                  FOLD_B,
                  null,
                  false,
                  AutomationFixture.branch(other),
                  null,
                  "test",
                  BumpTrigger.MANUAL,
                  List.of(),
                  Map.of(),
                  BumpStatus.RUNNING,
                  null),
              false,
              Instant.now()));
    }
    // Both hold CI leases, and the room has none left (qits-3233).
    Fixture.scriptCiRoom(peers, 0);

    // 2. The upstream is at 2026.821.3: its consumers are re-planned, and the row waits.
    upstream.replanConsumers(Ecosystem.MAVEN, EVENTSTREAM);
    queue.awaitIdle(Duration.ofSeconds(30));
    queue.awaitIdle(Duration.ofSeconds(30));
    List<MtBump> rows = bumpRows(REQUEST);
    assertEquals(1, rows.size(), rows.toString());
    UUID id = rows.getFirst().id;
    assertEquals(BumpStatus.REQUESTED.name(), rows.getFirst().status, rows.getFirst().message);
    assertTrue(peers.bodiesFor(CiClient.TRIGGER_PATH).isEmpty(), "waiting for a free CI lease");

    // 3. The request releases; then a slot frees and the waiting rows are dispatched.
    AutomationFixture.scriptRequest(peers, REQUEST, "RELEASED", FOLD_A);
    for (UUID running : busy) {
      store.bumpFinished(running, BumpStatus.NOTHING_TO_DO, "SUCCESS", "unchanged", Instant.now());
    }
    Fixture.scriptCiQueueEmpty(peers);
    automations.dispatchWaiting();
    queue.awaitIdle(Duration.ofSeconds(30));

    MtBump stranded = store.bump(id).orElseThrow();
    assertEquals(BumpStatus.SUPERSEDED.name(), stranded.status, stranded.message);
    assertTrue(stranded.message.contains("is RELEASED and takes no commit"), stranded.message);
    assertTrue(peers.bodiesFor(CiClient.TRIGGER_PATH).isEmpty(), "never sent onto a gone fold");
    assertNotNull(store.repository(Fixture.REPOSITORY).orElseThrow().reofferOwedAt);

    // 4. The request finalizes with main still on 2026.811.1. Another repository is owed too, and
    // was reached a fortnight ago — the clock alone would send it first.
    String olderCollection = finalizedBesideAnOlderOwedRepository();

    List<UUID> sent = dispatcher.tick();
    queue.awaitIdle(Duration.ofSeconds(30));

    assertEquals(List.of(UUID.fromString(MAIN_REQUEST)), sent, "the stranded consumer goes first");
    MtReleaseRequest reoffer = store.releaseRequest(MAIN_REQUEST).orElseThrow();
    assertEquals(Fixture.REPOSITORY, reoffer.repository);
    assertEquals(MtReleaseRequest.MAIN_ONLY, reoffer.purpose);
    assertEquals("main", reoffer.branch);
    assertTrue(reoffer.changes.contains(EVENTSTREAM), reoffer.changes);
    assertTrue(reoffer.changes.contains("2026.821.3"), "carrying the newer upstream: " + reoffer.changes);
    assertTrue(
        peers.bodiesFor(olderCollection).stream().noneMatch(java.util.Objects::nonNull),
        "the older one waits for the next tick");
    assertNull(store.repository(Fixture.REPOSITORY).orElseThrow().reofferOwedAt, "mark cleared");
    assertEquals(
        List.of(id), bumpRows(REQUEST).stream().map(row -> row.id).toList(),
        "nothing more was ever opened onto the closed request");
  }

  /**
   * The request FINALIZED at FOLD_A with main still on 2026.811.1, beside another repository that
   * is owed too and was reached a fortnight ago — the clock alone would send it first — under one
   * free CI slot. Answers that repository's release-request collection.
   */
  private String finalizedBesideAnOlderOwedRepository() {
    AutomationFixture.scriptRequest(peers, REQUEST, "FINALIZED", FOLD_A);
    peers.answer(
        PeerTarget.PROJECTS,
        Fixture.RELEASE_REQUESTS_PATH,
        FakePeers.Scripted.ok(
            "{\"requests\":[{\"id\":\"" + REQUEST + "\",\"state\":\"FINALIZED\","
                + "\"mergedSha\":\"" + FOLD_A + "\"}],"
                + "\"request\":{\"id\":\"" + MAIN_REQUEST + "\",\"state\":\"PENDING\"}}"));
    peers.answer(
        PeerTarget.PROJECTS,
        Fixture.RELEASE_REQUESTS_PATH + "/" + MAIN_REQUEST,
        FakePeers.Scripted.ok(
            "{\"request\":{\"id\":\"" + MAIN_REQUEST + "\",\"state\":\"PENDING\"}}"));
    String older = "qits-older-service";
    String olderCollection =
        ReleaseRequestClient.REQUESTS_PATH_PREFIX + "catalog-" + older
            + ReleaseRequestClient.REQUESTS_PATH_SUFFIX;
    store.replaceInventory(
        older,
        Fixture.PROJECT,
        "catalog-" + older,
        null,
        "main",
        RepositoryStatus.OK,
        "sha-" + older,
        null,
        List.of(
            ParsedPin.of(
                Ecosystem.MAVEN, "pom.xml", EVENTSTREAM, "2026.811.1", null,
                "dependency:" + EVENTSTREAM)),
        List.of(GroupConfig.Group.ofKind(GroupConfig.DEFAULT_GROUP, PinKind.INTERNAL)),
        GroupSource.DEFAULT,
        candidate -> PinKind.INTERNAL,
        Instant.now());
    peers.answer(
        PeerTarget.PROJECTS,
        olderCollection,
        FakePeers.Scripted.ok(
            "{\"requests\":[],\"request\":{\"id\":\"9e1f0c3a-2b4d-4e6f-8a9b-0c1d2e3f4a5b\","
                + "\"state\":\"PENDING\"}}"));
    store.recordOpenedRequest(
        "reached-" + older, older, "main", MtReleaseRequest.MAIN_ONLY, List.of(),
        Instant.now().minus(Duration.ofDays(14)));
    // One CI slot free for bumps.
    Fixture.scriptCiRoom(peers, 1);
    return olderCollection;
  }

  // --- the race: a bump committed past the fold that released (qits-2290) ------------------------

  /** A {@code kind} row of REQUEST that went green at {@code fold} and pushed PUSHED. */
  private UUID committedAt(String kind, String fold) {
    UUID id =
        store.openAutomation(
            new MaintenanceStore.AutomationOpening(
                Fixture.REPOSITORY,
                kind,
                REQUEST,
                fold,
                null,
                false,
                AutomationFixture.branch(kind, REQUEST),
                null,
                "test",
                BumpTrigger.UPSTREAM,
                List.of(),
                Map.of(),
                BumpStatus.RUNNING,
                null),
            false,
            Instant.now());
    store.bumpFinished(
        id, BumpStatus.SUCCEEDED, "SUCCESS", "committed", PUSHED, Instant.now());
    return id;
  }

  /** qits-projects announcing REQUEST in {@code state} at {@code mergedSha}, as the bus hands it. */
  private void announced(String state, String mergedSha) {
    released.onFrame(
        new EventFrame(
            UUID.randomUUID().toString(),
            "ReleaseRequestStateChanged",
            Instant.now(),
            "{\"releaseRequestId\":\"" + REQUEST + "\",\"releaseRequestQualifiedId\":\""
                + Fixture.REPOSITORY + "-rr-252\",\"repoId\":\"catalog-" + Fixture.REPOSITORY
                + "\",\"repoName\":\"" + Fixture.REPOSITORY + "\",\"state\":\"" + state
                + "\",\"previousState\":\"READY\",\"mergedSha\":\"" + mergedSha
                + "\",\"version\":\"2026.1117.1\"}",
            null,
            null,
            null));
  }

  /**
   * <b>Reproduction (qits-2290, qits-system-service-rr-252).</b> The request's fold F (FOLD_A) is
   * building when its {@code dependency-bump} goes green and pushes a newer pin onto the request's
   * source branch; qits-projects does not refold for that push and releases F. The commit is not in
   * the release, so the RELEASED event marks the repository owed a re-offer — once, however often
   * it is announced — and the dispatcher's next tick, once the request finalized, re-offers the bump
   * against main FIRST, ahead of a repository it reached a fortnight ago, under a cap of one.
   */
  @Test
  void aBumpCommittedPastTheFoldThatReleasedIsReofferedAgainstMainFirst() {
    // 1. The consumer has an open main-only request at FOLD_A, and its bump commits on top of it.
    store.recordOpenedRequest(
        REQUEST, Fixture.REPOSITORY, "main", MtReleaseRequest.MAIN_ONLY, List.of(),
        Instant.now());
    UUID id = committedAt(DependencyBumpAutomation.KIND, FOLD_A);
    MtBump committed = store.bump(id).orElseThrow();
    assertEquals(AutomationState.COMMITTED, AutomationState.of(committed.status));
    assertEquals(PUSHED, committed.resultSha);
    assertNull(reofferOwedAt(), "nothing is owed while the request is open");

    // 2. The request releases FOLD_A — without the commit — and says so twice.
    announced("RELEASED", FOLD_A);
    Instant marked = reofferOwedAt();
    assertNotNull(marked, "a bump committed past the released fold is owed again");
    announced("RELEASED", FOLD_A);
    assertEquals(marked, reofferOwedAt(), "a duplicated RELEASED marks once");

    // 3. Once it finalized, the stranded consumer goes first.
    String olderCollection = finalizedBesideAnOlderOwedRepository();
    List<UUID> sent = dispatcher.tick();
    queue.awaitIdle(Duration.ofSeconds(30));

    assertEquals(List.of(UUID.fromString(MAIN_REQUEST)), sent, "the stranded consumer goes first");
    MtReleaseRequest reoffer = store.releaseRequest(MAIN_REQUEST).orElseThrow();
    assertEquals(Fixture.REPOSITORY, reoffer.repository);
    assertEquals(MtReleaseRequest.MAIN_ONLY, reoffer.purpose);
    assertTrue(
        peers.bodiesFor(olderCollection).stream().noneMatch(java.util.Objects::nonNull),
        "the older one waits for the next tick");
    assertNull(reofferOwedAt(), "mark cleared");
  }

  /**
   * <b>A stranded bump stops reading as a success (qits-3592).</b> qits-system-service-rr-425: the
   * row COMMITTED d75d4b4 on top of the fold that then released without it, and the platform kept
   * reporting SUCCEEDED for a pin that never reached main. The RELEASED event moves it to
   * SUPERSEDED, with a sentence that says the released fold did not carry the commit — once, however
   * often the release is announced.
   */
  @Test
  void aBumpCommittedPastTheFoldThatReleasedNoLongerReadsSucceeded() {
    UUID id = committedAt(DependencyBumpAutomation.KIND, FOLD_A);
    UUID other = committedAt(ScreenshotBaselinesAutomation.KIND, FOLD_A);

    announced("RELEASED", FOLD_A);

    MtBump stranded = store.bump(id).orElseThrow();
    assertEquals(BumpStatus.SUPERSEDED.name(), stranded.status, stranded.message);
    assertEquals(AutomationState.SUPERSEDED, AutomationState.of(stranded.status));
    assertEquals(PUSHED, stranded.resultSha, "what it wrote is still recorded");
    assertNotNull(stranded.finishedAt);
    assertTrue(
        stranded.message.contains("released fold " + FOLD_A.substring(0, 12))
            && stranded.message.contains("did not carry"),
        stranded.message);
    assertEquals(
        BumpStatus.SUCCEEDED.name(),
        store.bump(other).orElseThrow().status,
        "another kind's commit is left as it ended");

    announced("RELEASED", FOLD_A);
    MtBump again = store.bump(id).orElseThrow();
    assertEquals(BumpStatus.SUPERSEDED.name(), again.status);
    assertEquals(stranded.message, again.message, "a duplicated RELEASED rewrites nothing");
    assertEquals(stranded.finishedAt, again.finishedAt);
  }

  /** The repository's listing: REQUEST FINALIZED at FOLD_A; the main-only ask answers MAIN_REQUEST. */
  private void finalizedWithNothingOpen() {
    AutomationFixture.scriptRequest(peers, REQUEST, "FINALIZED", FOLD_A);
    peers.answer(
        PeerTarget.PROJECTS,
        Fixture.RELEASE_REQUESTS_PATH,
        FakePeers.Scripted.ok(
            "{\"requests\":[{\"id\":\"" + REQUEST + "\",\"state\":\"FINALIZED\","
                + "\"mergedSha\":\"" + FOLD_A + "\"}],"
                + "\"request\":{\"id\":\"" + MAIN_REQUEST + "\",\"state\":\"PENDING\"}}"));
    peers.answer(
        PeerTarget.PROJECTS,
        Fixture.RELEASE_REQUESTS_PATH + "/" + MAIN_REQUEST,
        FakePeers.Scripted.ok(
            "{\"request\":{\"id\":\"" + MAIN_REQUEST + "\",\"state\":\"PENDING\"}}"));
    Fixture.scriptCiRoom(peers, 1);
  }

  /** The main-only memo REQUEST, opened for exactly the pending set the repository has now. */
  private void mainOnlyMemoForTheCurrentPendingSet() {
    BumpOrder.Candidate owed =
        dispatcher.candidates().stream()
            .filter(candidate -> candidate.repository().equals(Fixture.REPOSITORY))
            .findFirst()
            .orElseThrow(() -> new AssertionError("the fixture's repository is owed nothing"));
    assertFalse(owed.changes().isEmpty());
    store.recordOpenedRequest(
        REQUEST, Fixture.REPOSITORY, "main", MtReleaseRequest.MAIN_ONLY, owed.changes(),
        Instant.now().minus(Duration.ofHours(1)));
  }

  /**
   * <b>Reproduction (qits-3592, qits-system-service-rr-425).</b> The stranding request was itself
   * this service's main-only request, opened for exactly the pending set main still has. It
   * FINALIZED — not withdrawn — so its memo held the repository for as long as the set was
   * unchanged, and the re-offer mark only reordered candidates that never stood: nothing was opened
   * for two hours. A repository owed a re-offer is not held by that memo once nothing is open or in
   * flight; the main-only request opens and clears the mark.
   */
  @Test
  void aStrandedBumpsOwnMainOnlyMemoDoesNotHoldTheReoffer() {
    mainOnlyMemoForTheCurrentPendingSet();
    committedAt(DependencyBumpAutomation.KIND, FOLD_A);
    announced("RELEASED", FOLD_A);
    assertNotNull(reofferOwedAt());
    finalizedWithNothingOpen();

    List<UUID> sent = dispatcher.tick();
    queue.awaitIdle(Duration.ofSeconds(30));

    assertEquals(List.of(UUID.fromString(MAIN_REQUEST)), sent, "the re-offer is opened");
    MtReleaseRequest reoffer =
        store.newestOpenedRequest(Fixture.REPOSITORY, MtReleaseRequest.MAIN_ONLY).orElseThrow();
    assertEquals(MAIN_REQUEST, reoffer.requestId);
    assertTrue(reoffer.changes.contains(EVENTSTREAM), "main still pins the old one: " + reoffer.changes);
    assertNull(reofferOwedAt(), "mark cleared");
  }

  /** Without the mark, a shipped main-only memo for the same pending set still holds. */
  @Test
  void aShippedMainOnlyMemoStillHoldsARepositoryNotOwedAReoffer() {
    mainOnlyMemoForTheCurrentPendingSet();
    finalizedWithNothingOpen();
    assertNull(reofferOwedAt());

    List<UUID> sent = dispatcher.tick();
    queue.awaitIdle(Duration.ofSeconds(30));

    assertTrue(sent.isEmpty(), "held by the memo: " + sent);
    assertTrue(
        dispatcher.candidates().stream()
            .filter(candidate -> candidate.repository().equals(Fixture.REPOSITORY))
            .allMatch(BumpOrder.Candidate::held));
  }

  /** Marked, but a request is still open: its pre-run carries the bump, so it stays held. */
  @Test
  void aRepositoryOwedAReofferIsStillHeldByAnOpenRequest() {
    mainOnlyMemoForTheCurrentPendingSet();
    store.markReofferOwed(Fixture.REPOSITORY, Instant.now());
    listing("PENDING", "PENDING");
    Fixture.scriptCiRoom(peers, 1);

    List<UUID> sent = dispatcher.tick();
    queue.awaitIdle(Duration.ofSeconds(30));

    assertTrue(sent.isEmpty(), "held by the open request: " + sent);
    assertNotNull(reofferOwedAt(), "the mark waits for the re-offer");
  }

  /** A row COMMITTED at an older fold was folded into the one that released: nothing is owed. */
  @Test
  void aBumpCommittedAtAnOlderFoldIsShippedAndMarksNothing() {
    committedAt(DependencyBumpAutomation.KIND, FOLD_A);

    announced("RELEASED", FOLD_B);

    assertNull(reofferOwedAt());
  }

  /** Only a dependency bump is re-offered; another kind's commit is the next fold's to redo. */
  @Test
  void anotherKindCommittedPastTheReleasedFoldMarksNothing() {
    committedAt(ScreenshotBaselinesAutomation.KIND, FOLD_A);

    announced("RELEASED", FOLD_A);

    assertNull(reofferOwedAt());
  }

  /** Every other state settles without a mark — FINALIZED and PENDING included. */
  @Test
  void aStateOtherThanReleasedMarksNothing() {
    committedAt(DependencyBumpAutomation.KIND, FOLD_A);

    announced("PENDING", FOLD_A);
    announced("FINALIZED", FOLD_A);

    assertNull(reofferOwedAt());
  }

  // --- a consumer's first pact jar: the provider is re-planned for its adoption (qits-1952) ------

  /** The consumer that declares a pact against the fixture's repository. */
  private static final String PACT_CONSUMER = "qits-landing-app";

  /** Its jar, which the fixture's repository does not pin yet. */
  private static final String ADOPTED = "eu.wohlben.qits:qits-landing-app-pacts-" + Fixture.REPOSITORY;

  /** The pact the fixture's repository already pins — the sibling qits-ci's step clones. */
  private static final String SIBLING = "qits-docs-service-pacts-" + Fixture.REPOSITORY;

  private static final String ADOPTED_VERSION = "2026.1105.101010";

  /**
   * A fold whose pins are all current and whose root pom pins the SIBLING pact the estate's way — a
   * property, a {@code dependencyManagement} entry — with the module carrying its versionless test
   * dependency.
   */
  private static final String POM_WITH_SIBLING =
      CURRENT_POM.replace(
          "  <dependencies>\n",
          "  <properties>\n"
              + "    <qits." + SIBLING.substring("qits-".length()) + ".version>2026.1028.215301</qits."
              + SIBLING.substring("qits-".length()) + ".version>\n"
              + "  </properties>\n"
              + "  <modules>\n"
              + "    <module>service</module>\n"
              + "  </modules>\n"
              + "  <dependencyManagement>\n"
              + "    <dependencies>\n"
              + "      <dependency>\n"
              + "        <groupId>eu.wohlben.qits</groupId>\n"
              + "        <artifactId>" + SIBLING + "</artifactId>\n"
              + "        <version>${qits." + SIBLING.substring("qits-".length()) + ".version}</version>\n"
              + "      </dependency>\n"
              + "    </dependencies>\n"
              + "  </dependencyManagement>\n"
              + "  <dependencies>\n");

  private static final String MODULE_POM_WITH_SIBLING =
      "<project>\n"
          + "  <parent>\n"
          + "    <groupId>eu.wohlben.qits</groupId>\n"
          + "    <artifactId>qits-ci</artifactId>\n"
          + "    <version>2026.821.1</version>\n"
          + "  </parent>\n"
          + "  <artifactId>qits-ci-service</artifactId>\n"
          + "  <dependencies>\n"
          + "    <dependency>\n"
          + "      <groupId>eu.wohlben.qits</groupId>\n"
          + "      <artifactId>" + SIBLING + "</artifactId>\n"
          + "      <scope>test</scope>\n"
          + "    </dependency>\n"
          + "  </dependencies>\n"
          + "</project>\n";

  /** The consumer's jar published, and adopted: its release FINALIZED, so mt_latest holds it. */
  private void pactJarAdopted() {
    store.upsertArtifact(
        Ecosystem.MAVEN, ADOPTED, ADOPTED_VERSION, PACT_CONSUMER, Instant.parse("2026-11-05T10:10:10Z"));
    store.recordLatestIfNewer(Ecosystem.MAVEN, ADOPTED, ADOPTED_VERSION, "event:test", Instant.now());
    peers.answer(
        PeerTarget.MAVEN_REGISTRY,
        "/eu/wohlben/qits/" + PACT_CONSUMER + "-pacts-" + Fixture.REPOSITORY + "/maven-metadata.xml",
        FakePeers.Scripted.ok(
            "<metadata><versioning><versions><version>"
                + ADOPTED_VERSION
                + "</version></versions></versioning></metadata>"));
    AutomationFixture.scriptManifests(peers, FOLD_A, POM_WITH_SIBLING, null);
    AutomationFixture.scriptFile(peers, FOLD_A, "service/pom.xml", MODULE_POM_WITH_SIBLING);
  }

  /**
   * <b>The bug, reproduced</b>: the consumer's jar is adopted and the fixture's repository pins no
   * artifact of that name, so the pin walk finds no consumer and nothing was ever re-planned. With
   * the consumer's DECLARED edge, the provider's open request is re-planned, and the plan's one
   * change is the adoption in exactly the contract qits-ci's step reads — staging every pom the fold
   * holds, the module whose versionless test dependency is no pin of its own included.
   */
  @Test
  void aPactJarWithADeclaredEdgeReplansItsUnpinnedProvider() throws Exception {
    pactJarAdopted();
    store.replacePactEdges(PACT_CONSUMER, List.of(Fixture.REPOSITORY));
    listing("PENDING", "PENDING");

    upstream.latestMoved(Ecosystem.MAVEN, ADOPTED);
    queue.awaitIdle(Duration.ofSeconds(30));
    queue.awaitIdle(Duration.ofSeconds(30));

    List<MtBump> rows = bumpRows(REQUEST);
    assertEquals(1, rows.size(), "the provider was re-planned: " + rows);
    MtBump row = rows.getFirst();
    assertEquals(BumpTrigger.UPSTREAM.name(), row.trigger);
    assertEquals(BumpStatus.RUNNING.name(), row.status, row.message);
    assertEquals(
        List.of(
            new eu.wohlben.qits.maintenance.pending.Change(
                "maven", "pom.xml", ADOPTED, null, ADOPTED_VERSION, "pact-adopt:" + ADOPTED)),
        BumpService.changes(row));

    List<String> triggers = peers.bodiesFor(CiClient.TRIGGER_PATH);
    assertEquals(1, triggers.size(), triggers.toString());
    com.fasterxml.jackson.databind.JsonNode payload =
        new com.fasterxml.jackson.databind.ObjectMapper().readTree(triggers.getFirst()).get("payload");
    assertEquals("[\"pom.xml\",\"service/pom.xml\"]", payload.get("commitPaths").toString());
    com.fasterxml.jackson.databind.JsonNode change = payload.get("changes").get(0);
    assertTrue(change.has("from") && change.get("from").isNull(), change.toString());
    assertEquals("pact-adopt:" + ADOPTED, change.get("location").asText());
  }

  /** Without the edge, the jar's release re-plans nobody — the consumer declares no pact here. */
  @Test
  void aPactJarNobodyDeclaresReplansNobody() {
    pactJarAdopted();
    listing("PENDING", "PENDING");

    upstream.latestMoved(Ecosystem.MAVEN, ADOPTED);
    queue.awaitIdle(Duration.ofSeconds(30));
    queue.awaitIdle(Duration.ofSeconds(30));

    assertTrue(bumpRows(REQUEST).isEmpty());
  }

  /**
   * <b>The dispatcher's walk owes the provider the adoption</b> where no request is open: the change
   * is pending like a move, so the main-only request is opened for it.
   */
  @Test
  void theDispatcherOwesTheProviderTheAdoption() {
    pactJarAdopted();
    // Main as the fold: every pin current, the sibling pinned — what the walk reads from mt_pin.
    String blob = "/git/" + Fixture.PROJECT + "/" + Fixture.REPOSITORY + "/blob/" + Fixture.HEAD_SHA;
    Map<String, String> sha = Map.of("Git-Commit-Sha", Fixture.HEAD_SHA);
    peers.answer(PeerTarget.GITHOST, blob + "/pom.xml", FakePeers.Scripted.ok(POM_WITH_SIBLING, sha));
    peers.answer(
        PeerTarget.GITHOST,
        blob + "/service/pom.xml",
        FakePeers.Scripted.ok(MODULE_POM_WITH_SIBLING, sha));
    scans.request(ScanScope.ALL, null, ScanTrigger.MANUAL);
    queue.awaitIdle(Duration.ofSeconds(60));
    assertTrue(
        store.pins(Fixture.REPOSITORY).stream()
            .anyMatch(pin -> ("eu.wohlben.qits:" + SIBLING).equals(pin.name)),
        "the sibling is a pin at main");
    assertTrue(owedNames().stream().noneMatch(ADOPTED::equals), "not owed without the edge");

    store.replacePactEdges(PACT_CONSUMER, List.of(Fixture.REPOSITORY));

    assertEquals(
        1,
        owedNames().stream().filter(ADOPTED::equals).count(),
        "owed once, beside the fixture's other moves: " + owedNames());
  }

  /** What the dispatcher's walk owes the fixture's repository, by dependency name. */
  private List<String> owedNames() {
    return dispatcher.candidates().stream()
        .filter(candidate -> Fixture.REPOSITORY.equals(candidate.repository()))
        .flatMap(candidate -> candidate.changes().stream())
        .map(eu.wohlben.qits.maintenance.pending.Change::name)
        .toList();
  }

  /**
   * <b>A scan stores the edges its release.yml declares and replaces them wholesale</b>: an edge the
   * consumer stopped declaring is gone, and a file the git host would not serve keeps what was
   * stored.
   */
  @Test
  void aScanStoresTheDeclaredPactEdgesAndReplacesThem() {
    String path =
        "/git/" + Fixture.PROJECT + "/" + Fixture.REPOSITORY + "/blob/" + Fixture.HEAD_SHA + "/"
            + eu.wohlben.qits.maintenance.manifest.ReleaseConfig.PATH;
    peers.answer(
        PeerTarget.GITHOST,
        path,
        FakePeers.Scripted.ok(
            "contracts:\n  pacts:\n    qits-edge-service: { packages: [maven] }\n"
                + "    qits-projects-service: { packages: [maven] }\n",
            Map.of("Git-Commit-Sha", Fixture.HEAD_SHA)));
    scans.request(ScanScope.ALL, null, ScanTrigger.MANUAL);
    queue.awaitIdle(Duration.ofSeconds(60));
    assertEquals(List.of(Fixture.REPOSITORY), store.pactConsumers("qits-edge-service"));
    assertEquals(List.of(Fixture.REPOSITORY), store.pactConsumers("qits-projects-service"));

    peers.answer(PeerTarget.GITHOST, path, FakePeers.Scripted.unreachable("connection refused"));
    scans.request(ScanScope.ALL, null, ScanTrigger.MANUAL);
    queue.awaitIdle(Duration.ofSeconds(60));
    assertEquals(2, store.pactEdges().size(), "an unserved file keeps the edges");

    peers.answer(
        PeerTarget.GITHOST,
        path,
        FakePeers.Scripted.ok(
            "contracts:\n  pacts:\n    qits-edge-service: { packages: [maven] }\n",
            Map.of("Git-Commit-Sha", Fixture.HEAD_SHA)));
    scans.request(ScanScope.ALL, null, ScanTrigger.MANUAL);
    queue.awaitIdle(Duration.ofSeconds(60));
    assertEquals(List.of(Fixture.REPOSITORY), store.pactConsumers("qits-edge-service"));
    assertTrue(store.pactConsumers("qits-projects-service").isEmpty(), "no longer declared");

    peers.answer(PeerTarget.GITHOST, path, FakePeers.Scripted.ok("contracts: [not, a, map\n"));
    scans.request(ScanScope.ALL, null, ScanTrigger.MANUAL);
    queue.awaitIdle(Duration.ofSeconds(60));
    assertTrue(store.pactEdges().isEmpty(), "a malformed file declares nothing");
    assertEquals(
        RepositoryStatus.OK.name(),
        store.repository(Fixture.REPOSITORY).orElseThrow().status,
        "and is never the scan's failure");
  }
}

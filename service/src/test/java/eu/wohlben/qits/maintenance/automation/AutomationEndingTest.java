package eu.wohlben.qits.maintenance.automation;

import static eu.wohlben.qits.maintenance.automation.AutomationFixture.BEFORE;
import static eu.wohlben.qits.maintenance.automation.AutomationFixture.FOLD_A;
import static eu.wohlben.qits.maintenance.automation.AutomationFixture.FOLD_B;
import static eu.wohlben.qits.maintenance.automation.AutomationFixture.PUSHED;
import static eu.wohlben.qits.maintenance.automation.AutomationFixture.REQUEST;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.maintenance.api.Fixture;
import eu.wohlben.qits.maintenance.api.InventoryReset;
import eu.wohlben.qits.maintenance.bump.BumpService;
import eu.wohlben.qits.maintenance.control.Inventory;
import eu.wohlben.qits.maintenance.dto.FailureDto;
import eu.wohlben.qits.maintenance.dto.ReleaseRequestAutomationsDto.AutomationDto;
import eu.wohlben.qits.maintenance.entity.MtBump;
import eu.wohlben.qits.maintenance.model.BumpStatus;
import eu.wohlben.qits.maintenance.model.BumpTrigger;
import eu.wohlben.qits.maintenance.model.ScanScope;
import eu.wohlben.qits.maintenance.peer.FakePeers;
import eu.wohlben.qits.maintenance.peer.PeerTarget;
import eu.wohlben.qits.maintenance.persistence.MaintenanceStore;
import eu.wohlben.qits.maintenance.persistence.MaintenanceStore.AutomationOpening;
import eu.wohlben.qits.maintenance.scan.ScanService;
import eu.wohlben.qits.maintenance.scan.ScanTrigger;
import eu.wohlben.qits.maintenance.work.WorkQueue;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * <b>One ending for every kind</b>, one case per arm of an own-branch automation's: unmoved (FRESH,
 * nothing to do), moved and joined (COMMITTED), a join refused (FAILED), a join not answered
 * (COMMITTED, not joined yet), red (FAILED), a fold that moved on (SUPERSEDED), and the circuit
 * breaker.
 */
@QuarkusTest
class AutomationEndingTest {

  private static final String RUN = "run-automation-ending";

  @Inject AutomationService automations;

  @Inject BumpService bumps;

  @Inject ScanService scans;

  @Inject MaintenanceStore store;

  @Inject FakePeers peers;

  @Inject InventoryReset inventory;

  @Inject WorkQueue queue;

  @Inject Inventory inventoryApi;

  @BeforeEach
  void scriptThePeers() {
    queue.awaitIdle(Duration.ofSeconds(30));
    inventory.clear();
    peers.reset();
    Fixture.scriptScan(peers);
    Fixture.scriptBranchAbsent(peers);
    Fixture.scriptCiAccepts(peers, RUN);
    AutomationFixture.scriptFold(peers, FOLD_A, true);
    AutomationFixture.scriptRequest(peers, REQUEST, "PENDING", FOLD_A);
    AutomationFixture.scriptJoin(peers, REQUEST, AutomationFixture.joined(REQUEST));
    Fixture.scriptForeignBranchAt(peers, AutomationFixture.branch(REQUEST), BEFORE);
    scans.request(ScanScope.ALL, null, ScanTrigger.MANUAL);
    queue.awaitIdle(Duration.ofSeconds(60));
  }

  /** Fold A's screenshot run, dispatched and RUNNING. */
  private UUID running() {
    AutomationDto entry =
        automations
            .trigger(
                REQUEST,
                new AutomationService.Fold(
                    Fixture.REPOSITORY, FOLD_A, null, null, List.of("work"), "qits-998"))
            .automations()
            .stream().filter(AutomationFixture::screenshots).findFirst().orElseThrow();
    queue.awaitIdle(Duration.ofSeconds(30));
    UUID id = UUID.fromString(entry.bumpId());
    assertEquals(BumpStatus.RUNNING.name(), store.bump(id).orElseThrow().status);
    return id;
  }

  /** Ends the run with this CI status and lets the poll write the verdict. */
  private MtBump end(UUID id, String ciStatus) {
    Fixture.scriptRun(peers, RUN, ciStatus);
    bumps.poll(id);
    queue.awaitIdle(Duration.ofSeconds(30));
    return store.bump(id).orElseThrow();
  }

  private AutomationDto entry() {
    return automations.automations(REQUEST, FOLD_A).automations().stream().filter(AutomationFixture::screenshots).findFirst().orElseThrow();
  }

  @Test
  void anUnmovedBranchIsFreshAndJoinsNothing() {
    MtBump done = end(running(), "SUCCESS");

    assertEquals(BumpStatus.NOTHING_TO_DO.name(), done.status);
    assertTrue(done.message.startsWith("unchanged"), done.message);
    assertEquals(AutomationState.FRESH.name(), entry().state());
    assertTrue(peers.bodiesFor(AutomationFixture.joinPath(REQUEST)).isEmpty(), "nothing to join");
  }

  /**
   * <b>A branch that is not there is a fact</b> (qits-206): no start head and no head after, so the
   * run created nothing — FRESH, exactly as an unmoved branch is.
   */
  @Test
  void aBranchThatIsGoneBeforeAndAfterIsFresh() {
    Fixture.scriptForeignBranchGone(peers, AutomationFixture.branch(REQUEST));
    UUID id = running();
    assertNull(store.bump(id).orElseThrow().resultSha, "no branch, no start head");

    MtBump done = end(id, "SUCCESS");

    assertEquals(BumpStatus.NOTHING_TO_DO.name(), done.status, done.message);
    assertTrue(done.message.startsWith("unchanged"), done.message);
    assertEquals(AutomationState.FRESH.name(), entry().state());
    assertTrue(peers.bodiesFor(AutomationFixture.joinPath(REQUEST)).isEmpty(), "nothing to join");
  }

  /**
   * <b>A head the git host would not give after a green run is no verdict</b> (qits-206). It used to
   * read as "did not move", which stranded a pushed commit FRESH and unjoined. The row stays RUNNING
   * with its start head and says why, and the next poll — the head readable again — writes the
   * verdict the push earned, joining it exactly once.
   */
  @Test
  void anUnreadableHeadAfterAGreenRunWaitsForTheNextPoll() {
    UUID id = running();
    Fixture.scriptForeignBranchUnreachable(peers, AutomationFixture.branch(REQUEST));

    MtBump waiting = end(id, "SUCCESS");

    assertEquals(BumpStatus.RUNNING.name(), waiting.status, waiting.message);
    assertTrue(waiting.message.startsWith(AutomationService.HEAD_UNREADABLE), waiting.message);
    assertEquals(BEFORE, waiting.resultSha, "the start head is kept for the next comparison");
    assertNull(waiting.finishedAt);
    assertTrue(peers.bodiesFor(AutomationFixture.joinPath(REQUEST)).isEmpty(), "nothing joined");

    Fixture.scriptForeignBranchAt(peers, AutomationFixture.branch(REQUEST), PUSHED);
    MtBump done = end(id, "SUCCESS");

    assertEquals(BumpStatus.SUCCEEDED.name(), done.status, done.message);
    assertEquals(PUSHED, done.resultSha);
    assertTrue(done.message.contains("joined to release request " + REQUEST), done.message);
    assertEquals(AutomationState.COMMITTED.name(), entry().state());
    assertEquals(1, peers.bodiesFor(AutomationFixture.joinPath(REQUEST)).size(), "joined once");
  }

  /**
   * <b>A head read the git host answered 421 recovers within one poll period</b> (qits-2793), and
   * through the sweep itself — the scheduled job's own entry — not a poll called by hand.
   * qits-edge-service-rr-207's row sat RUNNING on {@code HTTP 421} for 75 minutes on 2026-11-28; the
   * sweep did re-read it every fifteen seconds, so what has to hold is that the row stays in the
   * sweep's set while the git host fails, and that the first sweep after it answers ends it.
   */
  @Test
  void aHeadReadAnswered421EndsOnTheFirstSweepOnceTheGitHostAnswers() {
    UUID id = running();
    Fixture.scriptForeignBranchMisdirected(peers, AutomationFixture.branch(REQUEST));
    Fixture.scriptRun(peers, RUN, "SUCCESS");

    for (int poll = 0; poll < 3; poll++) {
      bumps.sweep();
      queue.awaitIdle(Duration.ofSeconds(30));
      MtBump waiting = store.bump(id).orElseThrow();
      assertEquals(BumpStatus.RUNNING.name(), waiting.status, waiting.message);
      assertTrue(waiting.message.startsWith(AutomationService.HEAD_UNREADABLE), waiting.message);
      assertTrue(waiting.message.contains("HTTP 421"), waiting.message);
    }

    Fixture.scriptForeignBranchAt(peers, AutomationFixture.branch(REQUEST), PUSHED);
    bumps.sweep();
    queue.awaitIdle(Duration.ofSeconds(30));

    MtBump done = store.bump(id).orElseThrow();
    assertEquals(BumpStatus.SUCCEEDED.name(), done.status, done.message);
    assertEquals(PUSHED, done.resultSha);
    assertEquals(AutomationState.COMMITTED.name(), entry().state());
    assertEquals(1, peers.bodiesFor(AutomationFixture.joinPath(REQUEST)).size(), "joined once");
  }

  /**
   * <b>A start head that could not be read sends nothing</b> (qits-206). Stored as "no branch", a run
   * that wrote nothing onto a branch already at BEFORE would end at BEFORE and read as a push. The
   * row stays REQUESTED and says why; once the head is readable, the next dispatch sends it.
   */
  @Test
  void anUnreadableStartHeadLeavesTheRowRequested() {
    String branch = AutomationFixture.branch(REQUEST);
    Fixture.scriptForeignBranchUnreachable(peers, branch);
    AutomationDto entry =
        automations
            .trigger(
                REQUEST,
                new AutomationService.Fold(
                    Fixture.REPOSITORY, FOLD_A, null, null, List.of("work"), "qits-998"))
            .automations()
            .stream().filter(AutomationFixture::screenshots).findFirst().orElseThrow();
    queue.awaitIdle(Duration.ofSeconds(30));
    UUID id = UUID.fromString(entry.bumpId());

    MtBump waiting = store.bump(id).orElseThrow();
    assertEquals(BumpStatus.REQUESTED.name(), waiting.status, waiting.message);
    assertTrue(waiting.message.startsWith(AutomationService.HEAD_UNREADABLE), waiting.message);
    assertNull(waiting.resultSha);
    assertTrue(
        peers.bodiesFor(eu.wohlben.qits.maintenance.bump.CiClient.TRIGGER_PATH).isEmpty(),
        "no run was sent");

    Fixture.scriptForeignBranchAt(peers, branch, BEFORE);
    automations.dispatch(id);
    queue.awaitIdle(Duration.ofSeconds(30));

    MtBump sent = store.bump(id).orElseThrow();
    assertEquals(BumpStatus.RUNNING.name(), sent.status, sent.message);
    assertEquals(BEFORE, sent.resultSha);
    assertEquals(1, peers.bodiesFor(eu.wohlben.qits.maintenance.bump.CiClient.TRIGGER_PATH).size());

    MtBump done = end(id, "SUCCESS");
    assertEquals(BumpStatus.NOTHING_TO_DO.name(), done.status, "unmoved from a head that was read");
  }

  @Test
  void aMovedBranchIsJoinedAndCommitted() {
    UUID id = running();
    Fixture.scriptForeignBranchAt(peers, AutomationFixture.branch(REQUEST), PUSHED);

    MtBump done = end(id, "SUCCESS");

    assertEquals(BumpStatus.SUCCEEDED.name(), done.status, done.message);
    assertEquals(PUSHED, done.resultSha);
    assertTrue(done.message.contains("joined to release request " + REQUEST), done.message);
    AutomationDto entry = entry();
    assertEquals(AutomationState.COMMITTED.name(), entry.state());
    assertEquals(PUSHED, entry.resultSha());
    assertEquals(List.of(RUN), entry.runIds());
    List<String> joins = peers.bodiesFor(AutomationFixture.joinPath(REQUEST));
    assertEquals(1, joins.size());
    assertTrue(joins.getFirst().contains(AutomationFixture.branch(REQUEST)), joins.getFirst());
  }

  @Test
  void aRefusedJoinFails() {
    UUID id = running();
    Fixture.scriptForeignBranchAt(peers, AutomationFixture.branch(REQUEST), PUSHED);
    AutomationFixture.scriptJoin(
        peers, REQUEST, FakePeers.Scripted.status(409, "{\"message\":\"the request is settled\"}"));

    MtBump done = end(id, "SUCCESS");

    assertEquals(BumpStatus.FAILED.name(), done.status, done.message);
    assertTrue(done.message.contains("refused"), done.message);
    assertEquals(AutomationState.FAILED.name(), entry().state());
  }

  @Test
  void aJoinNobodyAnsweredIsCommittedAndSaysSo() {
    UUID id = running();
    Fixture.scriptForeignBranchAt(peers, AutomationFixture.branch(REQUEST), PUSHED);
    AutomationFixture.scriptJoin(peers, REQUEST, FakePeers.Scripted.unreachable("connection refused"));

    MtBump done = end(id, "SUCCESS");

    assertEquals(BumpStatus.SUCCEEDED.name(), done.status, done.message);
    assertTrue(done.message.contains("not joined yet"), done.message);
  }

  @Test
  void aRedRunFails() {
    MtBump done = end(running(), "FAILED");

    assertEquals(BumpStatus.FAILED.name(), done.status);
    assertTrue(done.message.contains("ended FAILED"), done.message);
    assertEquals(AutomationState.FAILED.name(), entry().state());
    assertTrue(peers.bodiesFor(AutomationFixture.joinPath(REQUEST)).isEmpty());
  }

  /** The run ends with a body carrying steps, the way qits-ci's {@code GET /ci/api/runs/{id}} does. */
  private MtBump endWithSteps(UUID id, String ciStatus, String steps) {
    peers.answer(
        PeerTarget.CI,
        "/ci/api/runs/" + RUN,
        FakePeers.Scripted.ok(
            "{\"id\":\"" + RUN + "\",\"status\":\"" + ciStatus + "\",\"steps\":" + steps + "}"));
    bumps.poll(id);
    queue.awaitIdle(Duration.ofSeconds(30));
    return store.bump(id).orElseThrow();
  }

  private static final String FAILED_STEPS =
      "[{\"stepIndex\":0,\"image\":\"maven-base:latest\",\"status\":\"FAILED\",\"exitCode\":1,"
          + "\"output\":\"[INFO] building\\n[ERROR] Failed to execute goal: boom\\n"
          + "[ERROR] -> [Help 1]\\n[ERROR] second reason\\n\"}]";

  /** A red run says which step failed it and why, on the row, in the sentence and on the wire. */
  @Test
  void aRedRunSaysWhichStepFailedAndWhy() {
    UUID id = running();
    MtBump done = endWithSteps(id, "FAILED", FAILED_STEPS);

    assertEquals(BumpStatus.FAILED.name(), done.status);
    assertEquals(0, done.failedStepIndex);
    assertEquals("maven-base:latest", done.failedStepImage);
    assertEquals(1, done.failedStepExit);
    assertEquals(
        "[ERROR] Failed to execute goal: boom\n[ERROR] second reason", done.failureExcerpt);
    assertTrue(
        done.message.endsWith(
            " run ended FAILED at step 0 (exit 1): [ERROR] Failed to execute goal: boom"),
        done.message);
    assertTrue(done.message.startsWith("the "), done.message);
    assertFalse(done.message.contains("its step log says why"), done.message);

    AutomationDto entry = entry();
    assertEquals(AutomationState.FAILED.name(), entry.state());
    assertNotNull(entry.failure(), "the entry exposes the failure");
    assertEquals(0, entry.failure().stepIndex());
    assertEquals("maven-base:latest", entry.failure().image());
    assertEquals(1, entry.failure().exitCode());
    assertEquals(done.failureExcerpt, entry.failure().excerpt());

    FailureDto onTheBump = inventoryApi.bump(id).failure();
    assertEquals(entry.failure(), onTheBump, "and so does the bump");
  }

  /** A red run whose steps name no failure keeps the sentence it always had. */
  @Test
  void aRedRunWithNoStepsKeepsTheOldSentence() {
    MtBump done = end(running(), "FAILED");

    assertEquals(BumpStatus.FAILED.name(), done.status);
    assertTrue(done.message.endsWith(" run ended FAILED; its step log says why"), done.message);
    assertNull(done.failedStepIndex);
    assertNull(done.failureExcerpt);
    assertNull(entry().failure());
  }

  /** A green run carries no failure, whatever its steps printed. */
  @Test
  void aGreenRunCarriesNoFailure() {
    MtBump done =
        endWithSteps(
            running(),
            "SUCCESS",
            "[{\"stepIndex\":0,\"status\":\"SUCCESS\",\"exitCode\":0,"
                + "\"output\":\"[ERROR] a warning dressed up\"}]");

    assertEquals(BumpStatus.NOTHING_TO_DO.name(), done.status, done.message);
    assertNull(done.failedStepIndex);
    assertNull(done.failureExcerpt);
    assertNull(entry().failure());
  }

  /** Red after the request re-folded: a verdict about a fold nobody will release, discarded. */
  @Test
  void aRedRunOnAFoldThatMovedOnIsSuperseded() {
    UUID id = running();
    AutomationFixture.scriptRequest(peers, REQUEST, "PENDING", FOLD_B);

    MtBump done = end(id, "FAILED");

    assertEquals(BumpStatus.SUPERSEDED.name(), done.status, done.message);
    assertEquals(AutomationState.SUPERSEDED.name(), entry().state());
    assertTrue(peers.bodiesFor(AutomationFixture.joinPath(REQUEST)).isEmpty(), "nothing joined");
  }

  /**
   * <b>Red on a request that RELEASED at the same fold is SUPERSEDED too</b> (qits-1578). A closed
   * request keeps its {@code mergedSha}, so the fold comparison alone read this as FAILED — a red
   * verdict holding a request that takes no commit any more. Only a dependency bump is owed a
   * re-offer; this screenshot run is not.
   */
  @Test
  void aRedRunOnARequestThatReleasedAtTheSameFoldIsSuperseded() {
    UUID id = running();
    AutomationFixture.scriptRequest(peers, REQUEST, "RELEASED", FOLD_A);

    MtBump done = end(id, "FAILED");

    assertEquals(BumpStatus.SUPERSEDED.name(), done.status, done.message);
    assertTrue(
        done.message.startsWith(
            "superseded: release request " + REQUEST + " is RELEASED and takes no commit"),
        done.message);
    assertEquals(AutomationState.SUPERSEDED.name(), entry().state());
    assertTrue(peers.bodiesFor(AutomationFixture.joinPath(REQUEST)).isEmpty(), "nothing joined");
    assertNull(
        store.repository(Fixture.REPOSITORY).orElseThrow().reofferOwedAt,
        "only a dependency bump is owed a re-offer");
  }

  /**
   * Green and unchanged after the request re-folded is still FRESH for the fold it ran on: the core
   * refuses a fold that is no longer {@code foldSha} before it starts, so what it found is a fact
   * about that fold.
   */
  @Test
  void aGreenUnchangedRunOnAFoldThatMovedOnIsFreshForItsOwnFold() {
    UUID id = running();
    AutomationFixture.scriptRequest(peers, REQUEST, "PENDING", FOLD_B);

    MtBump done = end(id, "SUCCESS");

    assertEquals(BumpStatus.NOTHING_TO_DO.name(), done.status, done.message);
    assertEquals(AutomationState.FRESH.name(), entry().state());
  }

  /**
   * <b>THE BRANCH IS ALREADY JOINED, so the run's own push re-folds the request</b> before the poll
   * sees it end. The outcome is COMMITTED against its own fold — joined again, which converges — and
   * the fold that push made, posted while the run was still going and waiting behind it, is carried
   * the moment it ends: FRESH, with no second dispatch.
   */
  @Test
  void aFoldMovedByTheRunsOwnPushIsCommittedAndTheNextFoldCarries() {
    UUID id = running();
    AutomationFixture.scriptFold(peers, FOLD_B, true);
    // The push lands and qits-projects re-folds; its trigger for the new fold arrives while the run
    // is still RUNNING, so the new fold waits behind it rather than carrying.
    Fixture.scriptForeignBranchAt(peers, AutomationFixture.branch(REQUEST), PUSHED);
    AutomationFixture.scriptRequest(peers, REQUEST, "PENDING", FOLD_B);
    // Fold B is A plus the run's own push, so it contains A: not a fold that is gone (qits-1850).
    Fixture.scriptContains(peers, FOLD_A, FOLD_B, true);
    AutomationDto waiting =
        automations
            .trigger(
                REQUEST,
                new AutomationService.Fold(
                    Fixture.REPOSITORY,
                    FOLD_B,
                    FOLD_A,
                    List.of("src/app/home/__screenshots__/home.png"),
                    List.of("work", AutomationFixture.branch(REQUEST)),
                    null))
            .automations()
            .stream().filter(AutomationFixture::screenshots).findFirst().orElseThrow();
    queue.awaitIdle(Duration.ofSeconds(30));
    assertEquals(AutomationState.REQUESTED.name(), waiting.state(), waiting.detail());
    int triggers = peers.bodiesFor(eu.wohlben.qits.maintenance.bump.CiClient.TRIGGER_PATH).size();

    MtBump done = end(id, "SUCCESS");

    assertEquals(BumpStatus.SUCCEEDED.name(), done.status, done.message);
    assertEquals(PUSHED, done.resultSha);
    assertEquals(AutomationState.COMMITTED.name(), entry().state());
    MtBump next = store.bump(UUID.fromString(waiting.bumpId())).orElseThrow();
    assertEquals(BumpStatus.NOTHING_TO_DO.name(), next.status, next.message);
    assertTrue(next.message.contains("carried"), next.message);
    assertEquals(
        triggers,
        peers.bodiesFor(eu.wohlben.qits.maintenance.bump.CiClient.TRIGGER_PATH).size(),
        "no second run for the fold the run's own push made");
    assertEquals(
        AutomationState.FRESH.name(),
        automations.automations(REQUEST, FOLD_B).automations().stream().filter(AutomationFixture::screenshots).findFirst().orElseThrow().state());
  }

  /** The git host's door that deletes the screenshot kind's own branch of the request. */
  private static String deletePath() {
    return "/githost/api/repositories/" + Fixture.CATALOG_ID + "/branches/"
        + AutomationFixture.branch(REQUEST) + "?projectId=" + Fixture.PROJECT + "&repoName="
        + Fixture.REPOSITORY;
  }

  /** Fold B's settle, posted while fold A's run is still RUNNING: its row waits behind it. */
  private AutomationDto waitingOnFoldB(List<String> sources) {
    AutomationFixture.scriptFold(peers, FOLD_B, true);
    AutomationDto waiting =
        automations
            .trigger(
                REQUEST,
                new AutomationService.Fold(
                    Fixture.REPOSITORY, FOLD_B, FOLD_A, List.of("src/app/home/home.ts"), sources,
                    null))
            .automations()
            .stream().filter(AutomationFixture::screenshots).findFirst().orElseThrow();
    queue.awaitIdle(Duration.ofSeconds(30));
    assertEquals(AutomationState.REQUESTED.name(), waiting.state(), waiting.detail());
    return waiting;
  }

  /**
   * <b>A GREEN RUN WHOSE FOLD IS GONE IS NOT JOINED</b> (qits-1850, qits-projects-service-rr-427).
   * The run pushed onto fold A's history, and meanwhile the request dropped its automation branches
   * (a person's source moved out, qits-1764) and re-folded from main to fold B, which does not
   * contain A. Joining that push is what conflicted with fold B and wedged the request: the row is
   * SUPERSEDED, its branch deleted, and fold B's own row — waiting behind it — is what runs next,
   * starting the branch afresh on B.
   */
  @Test
  void aGreenRunWhoseFoldWasReplacedIsSupersededAndItsBranchDeleted() {
    UUID id = running();
    AutomationDto waiting = waitingOnFoldB(List.of("work"));
    Fixture.scriptForeignBranchAt(peers, AutomationFixture.branch(REQUEST), PUSHED);
    AutomationFixture.scriptRequest(peers, REQUEST, "PENDING", FOLD_B);
    Fixture.scriptContains(peers, FOLD_A, FOLD_B, false);
    // The stale push is still the branch's head when fold B's row is sent: its recut finds it
    // outside B and unjoined, exactly as the ending did.
    Fixture.scriptContains(peers, PUSHED, FOLD_B, false);
    peers.answerDelete(PeerTarget.GITHOST, deletePath(), FakePeers.Scripted.status(204, ""));

    MtBump done = end(id, "SUCCESS");

    assertEquals(BumpStatus.SUPERSEDED.name(), done.status, done.message);
    assertTrue(
        done.message.contains("moved on to fold " + FOLD_B.substring(0, 12)), done.message);
    assertTrue(peers.bodiesFor(AutomationFixture.joinPath(REQUEST)).isEmpty(), "nothing joined");
    assertTrue(peers.deleted(PeerTarget.GITHOST, deletePath()), "the stale branch is deleted");
    assertEquals(AutomationState.SUPERSEDED.name(), entry().state());
    MtBump next = store.bump(UUID.fromString(waiting.bumpId())).orElseThrow();
    assertEquals(BumpStatus.RUNNING.name(), next.status, next.message);
    assertEquals(FOLD_B, next.foldSha);
    assertNull(next.resultSha, "fold B's run starts the branch afresh");
    List<String> sent = peers.bodiesFor(eu.wohlben.qits.maintenance.bump.CiClient.TRIGGER_PATH);
    assertTrue(sent.getLast().contains("\"foldSha\":\"" + FOLD_B + "\""), sent.getLast());
  }

  /**
   * <b>A fold that merely ADVANCED is no reason to hold a green run back</b> (qits-1850): fold B
   * contains fold A — a person pushed to a source — so the run's commit stands on B's history and
   * is joined, which is the ordinary case.
   */
  @Test
  void aGreenRunOnAFoldThatMerelyAdvancedIsStillJoined() {
    UUID id = running();
    Fixture.scriptForeignBranchAt(peers, AutomationFixture.branch(REQUEST), PUSHED);
    AutomationFixture.scriptRequest(peers, REQUEST, "PENDING", FOLD_B);
    Fixture.scriptContains(peers, FOLD_A, FOLD_B, true);
    peers.answerDelete(PeerTarget.GITHOST, deletePath(), FakePeers.Scripted.status(204, ""));

    MtBump done = end(id, "SUCCESS");

    assertEquals(BumpStatus.SUCCEEDED.name(), done.status, done.message);
    assertTrue(done.message.contains("joined to release request " + REQUEST), done.message);
    assertEquals(1, peers.bodiesFor(AutomationFixture.joinPath(REQUEST)).size(), "joined once");
    assertEquals(0, peers.deleteCount(), "the branch is kept");
  }

  /**
   * A containment the git host would not answer says nothing (qits-1850): the green run is joined
   * as it was before, exactly as {@code recut} keeps a head it could not place.
   */
  @Test
  void aGreenRunWhoseFoldCannotBePlacedIsStillJoined() {
    UUID id = running();
    Fixture.scriptForeignBranchAt(peers, AutomationFixture.branch(REQUEST), PUSHED);
    AutomationFixture.scriptRequest(peers, REQUEST, "PENDING", FOLD_B);
    // Unscripted, the ancestry door answers 404: a failed answer, never a false.

    MtBump done = end(id, "SUCCESS");

    assertEquals(BumpStatus.SUCCEEDED.name(), done.status, done.message);
    assertEquals(1, peers.bodiesFor(AutomationFixture.joinPath(REQUEST)).size(), "joined once");
    assertEquals(0, peers.deleteCount());
  }

  /**
   * <b>THE CIRCUIT BREAKER.</b> Three COMMITTED in a row, each fold after the first changed only by
   * automation output — and a fourth green run that moved the branch again is FAILED, not converging,
   * and is not joined.
   */
  @Test
  void aFourthConsecutiveCommitIsNotConverging() {
    String branch = AutomationFixture.branch(REQUEST);
    Instant at = Instant.parse("2026-10-06T10:00:00Z");
    List<String> folds =
        List.of(
            "e1e1e1e1e1e1e1e1e1e1e1e1e1e1e1e1e1e1e1e1",
            "e2e2e2e2e2e2e2e2e2e2e2e2e2e2e2e2e2e2e2e2",
            "e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3");
    for (int index = 0; index < folds.size(); index++) {
      store.openAutomation(
          opening(folds.get(index), null, index > 0, BumpStatus.SUCCEEDED, branch),
          false,
          at.plusSeconds(index));
    }
    // The fourth, opened behind a fold with no outcome of its own so carry-over cannot end it, and
    // dispatched by hand.
    UUID fourth =
        store.openAutomation(
            opening(FOLD_A, "f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0", true,
                BumpStatus.REQUESTED, branch),
            false,
            Instant.now());
    automations.dispatch(fourth);
    assertEquals(BumpStatus.RUNNING.name(), store.bump(fourth).orElseThrow().status);
    Fixture.scriptForeignBranchAt(peers, branch, PUSHED);

    MtBump done = end(fourth, "SUCCESS");

    assertEquals(BumpStatus.FAILED.name(), done.status, done.message);
    assertTrue(done.message.startsWith(AutomationService.NOT_CONVERGING), done.message);
    assertTrue(peers.bodiesFor(AutomationFixture.joinPath(REQUEST)).isEmpty(), "never joined");
  }

  private static AutomationOpening opening(
      String fold, String previous, boolean automationOnly, BumpStatus status, String branch) {
    return new AutomationOpening(
        Fixture.REPOSITORY,
        ScreenshotBaselinesAutomation.KIND,
        REQUEST,
        fold,
        previous,
        automationOnly,
        branch,
        null,
        "test",
        BumpTrigger.FOLD,
        List.of(),
        Map.of(),
        status,
        status == BumpStatus.SUCCEEDED ? "screenshot baselines written on " + branch : null);
  }
}

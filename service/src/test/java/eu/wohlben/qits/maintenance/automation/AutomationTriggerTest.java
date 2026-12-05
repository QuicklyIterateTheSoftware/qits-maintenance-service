package eu.wohlben.qits.maintenance.automation;

import static eu.wohlben.qits.maintenance.automation.AutomationFixture.FOLD_A;
import static eu.wohlben.qits.maintenance.automation.AutomationFixture.FOLD_B;
import static eu.wohlben.qits.maintenance.automation.AutomationFixture.FOLD_C;
import static eu.wohlben.qits.maintenance.automation.AutomationFixture.FOLD_D;
import static eu.wohlben.qits.maintenance.automation.AutomationFixture.REQUEST;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.maintenance.api.Fixture;
import eu.wohlben.qits.maintenance.api.InventoryReset;
import eu.wohlben.qits.maintenance.bump.BumpService;
import eu.wohlben.qits.maintenance.bump.CiClient;
import eu.wohlben.qits.maintenance.bump.SystemClient;
import eu.wohlben.qits.maintenance.dto.ReleaseRequestAutomationsDto;
import eu.wohlben.qits.maintenance.dto.ReleaseRequestAutomationsDto.AutomationDto;
import eu.wohlben.qits.maintenance.entity.MtBump;
import eu.wohlben.qits.maintenance.entity.MtScan;
import eu.wohlben.qits.maintenance.error.NoSuchRepositoryException;
import eu.wohlben.qits.maintenance.model.BumpMode;
import eu.wohlben.qits.maintenance.model.BumpStatus;
import eu.wohlben.qits.maintenance.model.BumpTrigger;
import eu.wohlben.qits.maintenance.model.ScanScope;
import eu.wohlben.qits.maintenance.model.ScanStatus;
import eu.wohlben.qits.maintenance.peer.FakePeers;
import eu.wohlben.qits.maintenance.peer.PeerTarget;
import eu.wohlben.qits.maintenance.persistence.MaintenanceStore;
import eu.wohlben.qits.maintenance.scan.ScanService;
import eu.wohlben.qits.maintenance.scan.ScanTrigger;
import eu.wohlben.qits.maintenance.work.WorkQueue;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * <b>Settling a fold</b>: applicability, carry-over, the row, the coalescing of folds that arrive
 * while one runs, the estate-wide cap, and the idempotence of a repeated trigger — the front half of
 * the release-request automations (qits-978), driven through {@code AutomationService.trigger} the
 * way qits-projects' post reaches it.
 */
@QuarkusTest
class AutomationTriggerTest {

  private static final String RUN = "run-automation-trigger";

  @Inject AutomationService automations;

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
    for (String fold : List.of(FOLD_A, FOLD_B, FOLD_C, FOLD_D)) {
      AutomationFixture.scriptFold(peers, fold, true);
    }
    AutomationFixture.scriptRequest(peers, REQUEST, "PENDING", FOLD_A);
    AutomationFixture.scriptJoin(peers, REQUEST, AutomationFixture.joined(REQUEST));
    Fixture.scriptForeignBranchAt(
        peers, AutomationFixture.branch(REQUEST), AutomationFixture.BEFORE);
    scans.request(ScanScope.ALL, null, ScanTrigger.MANUAL);
    queue.awaitIdle(Duration.ofSeconds(60));
  }

  private ReleaseRequestAutomationsDto trigger(
      String requestId, String fold, String previous, List<String> changed) {
    ReleaseRequestAutomationsDto answer =
        automations.trigger(
            requestId,
            new AutomationService.Fold(
                Fixture.REPOSITORY, fold, previous, changed, List.of("main", "work"), null));
    queue.awaitIdle(Duration.ofSeconds(30));
    return answer;
  }

  private AutomationDto screenshots(ReleaseRequestAutomationsDto answer) {
    return answer.automations().stream()
        .filter(entry -> ScreenshotBaselinesAutomation.KIND.equals(entry.kind()))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no screenshot entry in " + answer));
  }

  private List<MtBump> screenshotRows(String fold) {
    return store.automations(REQUEST, fold).stream()
        .filter(row -> ScreenshotBaselinesAutomation.KIND.equals(row.automationKind))
        .toList();
  }

  private MtBump row(AutomationDto entry) {
    return store.bump(UUID.fromString(entry.bumpId())).orElseThrow();
  }

  private int triggers() {
    return peers.bodiesFor(CiClient.TRIGGER_PATH).size();
  }

  /** Runs fold A to a COMMITTED outcome: a green run that moved the branch, joined. */
  private void commitFoldA() {
    AutomationDto entry = screenshots(trigger(REQUEST, FOLD_A, null, null));
    Fixture.scriptForeignBranchAt(
        peers, AutomationFixture.branch(REQUEST), AutomationFixture.PUSHED);
    Fixture.scriptRun(peers, RUN, "SUCCESS");
    bumps.poll(UUID.fromString(entry.bumpId()));
    queue.awaitIdle(Duration.ofSeconds(30));
    assertEquals(BumpStatus.SUCCEEDED.name(), row(entry).status, row(entry).message);
  }

  /**
   * A fold whose QA checks nothing — here it carries no {@code release.yml} at all: a caller that
   * accepts DEFERRED still gets today's pre-run (qits-1178).
   */
  @Test
  void whereQaChecksNothingDeferredIsNeverAnswered() {
    ReleaseRequestAutomationsDto answer =
        automations.trigger(
            REQUEST,
            new AutomationService.Fold(
                Fixture.REPOSITORY, FOLD_A, null, null, List.of("main", "work"), null,
                List.of("WAITING", "NOT_APPLICABLE", "DEFERRED")));
    queue.awaitIdle(Duration.ofSeconds(30));

    AutomationDto entry = screenshots(answer);
    assertEquals(AutomationState.REQUESTED.name(), entry.state(), entry.detail());
    assertEquals(1, screenshotRows(FOLD_A).size());
    assertEquals(1, triggers());
  }

  /**
   * A repository whose fold declares no {@code test:browser} is not listed at all — no row, no CI
   * run — which is what lets every ordinary repository release exactly as it did.
   */
  @Test
  void aRepositoryWithNoBrowserTestsIsNotListed() {
    AutomationFixture.scriptFold(peers, FOLD_A, false);

    ReleaseRequestAutomationsDto answer = trigger(REQUEST, FOLD_A, null, null);

    assertEquals(FOLD_A, answer.foldSha());
    assertTrue(
        answer.automations().stream().noneMatch(AutomationFixture::screenshots),
        "screenshots do not apply: " + answer);
    // The dependency bump ships ON since the cutover (qits-1133 R2) and is the one kind listed:
    // FRESH, because every pin at the fold already names its latest.
    assertEquals(1, answer.automations().size(), answer.toString());
    assertEquals(DependencyBumpAutomation.KIND, answer.automations().getFirst().kind());
    assertEquals(AutomationState.FRESH.name(), answer.automations().getFirst().state());
    assertTrue(screenshotRows(FOLD_A).isEmpty(), "and nothing was stored for screenshots");
    assertEquals(0, triggers(), "and no run was asked for");
  }

  /** A fold the git host cannot be asked about is UNKNOWN — answered, and not stored. */
  @Test
  void anUnreadableFoldIsUnknownAndNotStored() {
    AutomationFixture.scriptFoldUnreachable(peers, FOLD_A);

    AutomationDto entry = screenshots(trigger(REQUEST, FOLD_A, null, null));

    assertEquals(AutomationState.UNKNOWN.name(), entry.state());
    assertTrue(screenshotRows(FOLD_A).isEmpty(), "so the next ask decides again");
  }

  /** A repository that follows the convention gets one row and one run, on the kind's branch. */
  @Test
  void anApplicableKindOpensARowAndDispatchesIt() {
    AutomationDto entry = screenshots(trigger(REQUEST, FOLD_A, null, null));

    assertEquals(AutomationState.REQUESTED.name(), entry.state(), "answered before the dispatch");
    MtBump row = row(entry);
    assertEquals(BumpStatus.RUNNING.name(), row.status, row.message);
    assertEquals(BumpMode.AUTOMATION.name(), row.mode);
    assertEquals(ScreenshotBaselinesAutomation.KIND, row.automationKind);
    assertEquals(FOLD_A, row.foldSha);
    assertEquals(REQUEST, row.releaseRequestId);
    assertEquals(BumpTrigger.FOLD.name(), row.trigger);
    assertEquals(AutomationFixture.branch(REQUEST), row.branch);
    assertEquals(AutomationFixture.BEFORE, row.resultSha, "the start head, for the ending");
    assertEquals(1, triggers());
    String payload = peers.bodiesFor(CiClient.TRIGGER_PATH).getFirst();
    assertTrue(payload.contains("\"name\":\"ReleaseRequestAutomation\""), payload);
    assertTrue(payload.contains("\"foldSha\":\"" + FOLD_A + "\""), payload);
  }

  /**
   * THE MAIN TERMINATOR. The re-fold the kind's own join causes changes only its own paths, so the
   * new fold is FRESH, carried — and no second run is asked for.
   */
  @Test
  void onlyScreenshotPathsChangedCarriesTheOutcomeWithNoRun() {
    commitFoldA();
    int before = triggers();

    AutomationDto entry =
        screenshots(
            trigger(
                REQUEST,
                FOLD_B,
                FOLD_A,
                List.of(
                    "src/app/home/__screenshots__/home.png",
                    "src/testing/browser/renderer.txt",
                    "src/testing/browser/routes.json",
                    "src/testing/browser/freezes/home.html")));

    assertEquals(AutomationState.FRESH.name(), entry.state(), entry.detail());
    assertTrue(entry.detail().contains("carried"), entry.detail());
    assertEquals(before, triggers(), "no second run for the fold its own commit made");
  }

  /** A change somebody made is not the automation's output: the fold runs. */
  @Test
  void aSourceChangeIsNotCarried() {
    commitFoldA();

    AutomationDto entry =
        screenshots(
            trigger(
                REQUEST,
                FOLD_B,
                FOLD_A,
                List.of("src/app/home/__screenshots__/home.png", "src/app/x.ts")));

    assertEquals(AutomationState.REQUESTED.name(), entry.state(), entry.detail());
    assertEquals(BumpStatus.RUNNING.name(), row(entry).status);
  }

  /** A diff nobody could read never carries. */
  @Test
  void anUnknownDiffIsNotCarried() {
    commitFoldA();

    AutomationDto entry = screenshots(trigger(REQUEST, FOLD_B, FOLD_A, null));

    assertEquals(AutomationState.REQUESTED.name(), entry.state(), entry.detail());
    assertNull(row(entry).automationOnly, "an unread diff says nothing about the fold");
  }

  /**
   * <b>Three folds arrive while one runs: only the newest waits.</b> Each newer fold supersedes the
   * waiting one before it, and the running one is left to end.
   */
  @Test
  void foldsArrivingWhileOneRunsCoalesceToTheNewest() {
    AutomationDto first = screenshots(trigger(REQUEST, FOLD_A, null, null));
    assertEquals(BumpStatus.RUNNING.name(), row(first).status);

    List<String> changed = List.of("src/app/x.ts");
    AutomationDto second = screenshots(trigger(REQUEST, FOLD_B, FOLD_A, changed));
    AutomationDto third = screenshots(trigger(REQUEST, FOLD_C, FOLD_B, changed));
    AutomationDto fourth = screenshots(trigger(REQUEST, FOLD_D, FOLD_C, changed));

    assertEquals(BumpStatus.RUNNING.name(), row(first).status, "the running one is left to end");
    assertEquals(BumpStatus.SUPERSEDED.name(), row(second).status, row(second).message);
    assertEquals(BumpStatus.SUPERSEDED.name(), row(third).status, row(third).message);
    assertEquals(BumpStatus.REQUESTED.name(), row(fourth).status, "the newest fold waits");
    assertEquals(1, triggers(), "and nothing ran beside the first");
    long waiting =
        store.waitingAutomations().stream().filter(row -> REQUEST.equals(row.releaseRequestId)).count();
    assertEquals(1, waiting);
  }

  /**
   * <b>A fold the request returns to is decided again</b> (qits-3237): B waited, C superseded it,
   * and a source moved out of the request refolded it back onto B. The trigger of B no longer
   * answers from B's superseded row — it opens a new one, which supersedes C's.
   */
  @Test
  void aFoldTheRequestIsBackOnOpensANewRow() {
    AutomationDto second = leaveFoldBForC();
    AutomationFixture.scriptRequest(peers, REQUEST, "PENDING", FOLD_B);

    AutomationDto back = screenshots(trigger(REQUEST, FOLD_B, FOLD_C, List.of("src/app/x.ts")));

    assertEquals(AutomationState.REQUESTED.name(), back.state(), back.detail());
    assertTrue(!second.bumpId().equals(back.bumpId()), "a new row, not the superseded one");
    assertEquals(BumpStatus.REQUESTED.name(), row(back).status, row(back).message);
    assertEquals(BumpStatus.SUPERSEDED.name(), row(second).status);
    MtBump atC = screenshotRows(FOLD_C).getFirst();
    assertEquals(BumpStatus.SUPERSEDED.name(), atC.status);
    assertTrue(atC.message.contains("moved on to fold " + FOLD_B.substring(0, 12)), atC.message);
    assertEquals(
        AutomationState.REQUESTED.name(),
        screenshots(automations.automations(REQUEST, FOLD_B)).state(),
        "and the read door answers the new row");
  }

  /** A late post about a fold the request has left keeps answering from its superseded row. */
  @Test
  void aLatePostAboutALeftFoldOpensNothing() {
    AutomationDto second = leaveFoldBForC();
    AutomationFixture.scriptRequest(peers, REQUEST, "PENDING", FOLD_C);

    AutomationDto late = screenshots(trigger(REQUEST, FOLD_B, FOLD_A, List.of("src/app/x.ts")));

    assertEquals(AutomationState.SUPERSEDED.name(), late.state(), late.detail());
    assertEquals(second.bumpId(), late.bumpId());
    assertEquals(1, screenshotRows(FOLD_B).size(), "nothing opened at B");
    assertEquals(BumpStatus.REQUESTED.name(), screenshotRows(FOLD_C).getFirst().status);
  }

  /**
   * The read door of a fold the request is back on answers UNKNOWN for a kind with only superseded
   * rows there (qits-3237), which is what makes qits-projects' sweep post the fold again; about a
   * fold the request has left it still answers SUPERSEDED.
   */
  @Test
  void theReadDoorOfAFoldTheRequestIsBackOnIsUnknown() {
    leaveFoldBForC();

    assertEquals(
        AutomationState.SUPERSEDED.name(),
        screenshots(automations.automations(REQUEST, FOLD_B)).state());

    AutomationFixture.scriptRequest(peers, REQUEST, "PENDING", FOLD_B);
    AutomationDto read = screenshots(automations.automations(REQUEST, FOLD_B));
    assertEquals(AutomationState.UNKNOWN.name(), read.state(), read.detail());
    assertEquals(1, screenshotRows(FOLD_B).size(), "a read opens nothing");
  }

  /** A runs, B waits, C supersedes B: answers B's entry. */
  private AutomationDto leaveFoldBForC() {
    AutomationDto first = screenshots(trigger(REQUEST, FOLD_A, null, null));
    assertEquals(BumpStatus.RUNNING.name(), row(first).status);
    List<String> changed = List.of("src/app/x.ts");
    AutomationDto second = screenshots(trigger(REQUEST, FOLD_B, FOLD_A, changed));
    screenshots(trigger(REQUEST, FOLD_C, FOLD_B, changed));
    assertEquals(BumpStatus.SUPERSEDED.name(), row(second).status, row(second).message);
    return second;
  }

  /** Requests whose screenshot pre-runs need a run each, beside {@link AutomationFixture#REQUEST}. */
  private static final List<String> OTHERS =
      List.of(
          "6e1f0c3a-2b4d-4e6f-8a9b-0c1d2e3f4a5b",
          "7e1f0c3a-2b4d-4e6f-8a9b-0c1d2e3f4a5b",
          "8e1f0c3a-2b4d-4e6f-8a9b-0c1d2e3f4a5b",
          "9e1f0c3a-2b4d-4e6f-8a9b-0c1d2e3f4a5b");

  private void scriptOthers() {
    for (String request : OTHERS) {
      AutomationFixture.scriptRequest(peers, request, "PENDING", FOLD_A);
      Fixture.scriptForeignBranchAt(
          peers, AutomationFixture.branch(request), AutomationFixture.BEFORE);
    }
  }

  /**
   * qits-ci and qits-system as they behave: {@code free} CI leases now, and each run qits-ci accepts
   * takes one, so the next read sees one fewer.
   */
  private AtomicInteger leases(int free) {
    AtomicInteger room = new AtomicInteger(free);
    Fixture.scriptCiRoom(peers, free);
    peers.onCall(
        PeerTarget.CI,
        CiClient.TRIGGER_PATH,
        () -> Fixture.scriptCiRoom(peers, Math.max(0, room.decrementAndGet())));
    return room;
  }

  /**
   * <b>Free CI leases decide, not a constant</b> (qits-3233): with four leases free, four requests'
   * runs all start — more than the two the old cap allowed.
   */
  @Test
  void everyFreeLeaseStartsARunMoreThanTwo() {
    scriptOthers();
    leases(4);

    List<MtBump> rows = new java.util.ArrayList<>();
    rows.add(row(screenshots(trigger(REQUEST, FOLD_A, null, null))));
    for (String request : OTHERS.subList(0, 3)) {
      rows.add(row(screenshots(trigger(request, FOLD_A, null, null))));
    }

    for (MtBump row : rows) {
      assertEquals(BumpStatus.RUNNING.name(), store.bump(row.id).orElseThrow().status, row.message);
    }
    assertEquals(4, store.runningAutomationCount());
    assertEquals(4, triggers());

    MtBump fifth = row(screenshots(trigger(OTHERS.get(3), FOLD_A, null, null)));
    assertEquals(BumpStatus.REQUESTED.name(), fifth.status, "the four leases are taken");
    assertEquals(4, triggers());
  }

  /** <b>No free lease starts nothing</b>, and the row says why it waits. */
  @Test
  void noFreeLeaseStartsNone() {
    Fixture.scriptCiRoom(peers, 0);

    MtBump row = row(screenshots(trigger(REQUEST, FOLD_A, null, null)));

    assertEquals(BumpStatus.REQUESTED.name(), row.status);
    assertEquals(0, triggers());
    assertEquals(
        AutomationService.WAITS_FOR_A_SLOT
            + "0 free of " + Fixture.POOL_SLOTS + ", 0 queued in qits-ci; 0 automation run(s) running",
        row.message);

    // Runs qits-ci holds QUEUED claim free leases first.
    Fixture.scriptCiQueue(peers, 0, 1);
    Fixture.scriptTargets(
        peers,
        Fixture.target(
            "workstation", 1, Fixture.slots(0, 0, 0), Fixture.slots(0, 0, 0), true, false));
    automations.dispatchWaiting();
    queue.awaitIdle(Duration.ofSeconds(30));
    assertEquals(BumpStatus.REQUESTED.name(), store.bump(row.id).orElseThrow().status);
    assertEquals(0, triggers(), "the one free lease belongs to the queued run");

    Fixture.scriptCiQueueEmpty(peers);
    automations.dispatchWaiting();
    queue.awaitIdle(Duration.ofSeconds(30));
    assertEquals(BumpStatus.RUNNING.name(), store.bump(row.id).orElseThrow().status);
  }

  /**
   * <b>A room that cannot be read starts nothing</b> — no constant to fall back to — and says so at
   * WARN. The next sweep that can read it sends the row.
   */
  @Test
  void anUnreadableRoomStartsNoneAndWarns() {
    peers.answer(
        PeerTarget.SYSTEM, SystemClient.TARGETS_PATH, FakePeers.Scripted.status(503, "down"));

    List<String> warned = new CopyOnWriteArrayList<>();
    Handler counter =
        new Handler() {
          @Override
          public void publish(LogRecord record) {
            if (record.getLevel().intValue() >= Level.WARNING.intValue()
                && record.getMessage() != null
                && record.getMessage().contains("CI room could not be read")) {
              warned.add(record.getMessage());
            }
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    Logger log = Logger.getLogger(AutomationService.class.getName());
    log.addHandler(counter);
    MtBump row;
    try {
      row = row(screenshots(trigger(REQUEST, FOLD_A, null, null)));
    } finally {
      log.removeHandler(counter);
    }

    assertEquals(BumpStatus.REQUESTED.name(), row.status);
    assertEquals(0, triggers());
    assertTrue(
        row.message.startsWith(AutomationService.WAITS_FOR_A_SLOT + "the CI room could not be read"),
        row.message);
    assertTrue(!warned.isEmpty(), "the failed read is a WARN");

    Fixture.scriptCiQueueEmpty(peers);
    automations.dispatchWaiting();
    queue.awaitIdle(Duration.ofSeconds(30));
    assertEquals(BumpStatus.RUNNING.name(), store.bump(row.id).orElseThrow().status);
  }

  /**
   * <b>A sweep reads the room once and counts down</b>: three waiting rows and two free leases send
   * two, even while the room it read still says two.
   */
  @Test
  void aSweepSendsNoMoreThanTheLeasesItRead() {
    scriptOthers();
    Fixture.scriptCiRoom(peers, 0);
    List<MtBump> rows = new java.util.ArrayList<>();
    for (String request : OTHERS.subList(0, 3)) {
      rows.add(row(screenshots(trigger(request, FOLD_A, null, null))));
    }
    assertEquals(0, triggers());

    Fixture.scriptCiRoom(peers, 2);
    automations.dispatchWaiting();
    queue.awaitIdle(Duration.ofSeconds(30));

    assertEquals(2, triggers());
    assertEquals(2, store.runningAutomationCount());
  }

  /**
   * <b>One run per (request, kind) still holds</b> with leases to spare: a newer fold of the same
   * request waits for the running one.
   */
  @Test
  void freeLeasesNeverStartASecondRunOfOneRequestAndKind() {
    leases(4);
    MtBump first = row(screenshots(trigger(REQUEST, FOLD_A, null, null)));
    MtBump second =
        row(screenshots(trigger(REQUEST, FOLD_B, FOLD_A, List.of("src/app/x.ts"))));

    assertEquals(BumpStatus.RUNNING.name(), store.bump(first.id).orElseThrow().status);
    assertEquals(BumpStatus.REQUESTED.name(), second.status);
    assertEquals(1, triggers());
  }

  /**
   * <b>A run waits for a free CI lease</b>, and goes the moment one of the running ones ends and
   * frees its lease.
   */
  @Test
  void aRunWaitsForAFreeLeaseAndGoesWhenOneEnds() {
    scriptOthers();
    String second = OTHERS.get(0);
    String third = OTHERS.get(1);
    leases(2);

    MtBump one = row(screenshots(trigger(REQUEST, FOLD_A, null, null)));
    MtBump two = row(screenshots(trigger(second, FOLD_A, null, null)));
    MtBump three = row(screenshots(trigger(third, FOLD_A, null, null)));

    assertEquals(BumpStatus.RUNNING.name(), one.status);
    assertEquals(BumpStatus.RUNNING.name(), two.status);
    assertEquals(BumpStatus.REQUESTED.name(), three.status, "both leases are taken");

    Fixture.scriptRun(peers, RUN, "SUCCESS");
    Fixture.scriptCiRoom(peers, 1);
    bumps.poll(one.id);
    queue.awaitIdle(Duration.ofSeconds(30));

    assertEquals(
        BumpStatus.RUNNING.name(),
        store.bump(three.id).orElseThrow().status,
        "an ending frees a lease and the waiting one goes");
  }

  /**
   * <b>A row waiting for a lease says why</b> (qits-2226): what the room read and which automation
   * runs hold leases, by repository, kind and run, in the automations answer's {@code detail}. The
   * sweep's later offers write nothing while that stays the same, and once one ends and the row is
   * sent, the sentence is gone.
   */
  @Test
  void aWaitingRowNamesTheRoomAndTheHoldersOnceAndDropsThemWhenSent() {
    scriptOthers();
    String second = OTHERS.get(0);
    String third = OTHERS.get(1);
    leases(2);
    MtBump one = row(screenshots(trigger(REQUEST, FOLD_A, null, null)));
    MtBump two = row(screenshots(trigger(second, FOLD_A, null, null)));
    assertEquals(BumpStatus.RUNNING.name(), two.status);
    Fixture.scriptRun(peers, RUN, "RUNNING");

    // Every write of the sentence is logged once, at INFO: counted here across the first offer and
    // two sweeps.
    List<String> written = new CopyOnWriteArrayList<>();
    Handler counter =
        new Handler() {
          @Override
          public void publish(LogRecord record) {
            String text = record.getMessage();
            if (text != null && record.getParameters() != null) {
              text = String.format(text, record.getParameters());
            }
            if (text != null && text.contains(AutomationService.WAITS_FOR_A_SLOT)) {
              written.add(text);
            }
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    Logger log = Logger.getLogger(AutomationService.class.getName());
    log.addHandler(counter);
    MtBump three;
    try {
      three = row(screenshots(trigger(third, FOLD_A, null, null)));
      bumps.sweep();
      queue.awaitIdle(Duration.ofSeconds(30));
      bumps.sweep();
      queue.awaitIdle(Duration.ofSeconds(30));
    } finally {
      log.removeHandler(counter);
    }

    String held =
        Fixture.REPOSITORY + " " + ScreenshotBaselinesAutomation.KIND + " (run " + RUN + ")";
    String waits =
        AutomationService.WAITS_FOR_A_SLOT
            + "0 free of " + Fixture.POOL_SLOTS + ", 0 queued in qits-ci; 2 automation run(s) running: "
            + held + ", " + held;
    MtBump waiting = store.bump(three.id).orElseThrow();
    assertEquals(BumpStatus.REQUESTED.name(), waiting.status, "both leases are taken");
    assertEquals(waits, waiting.message);
    assertEquals(1, written.size(), "written once, not on every sweep: " + written);
    AutomationDto answered = screenshots(automations.automations(third, FOLD_A));
    assertEquals(AutomationState.REQUESTED.name(), answered.state());
    assertEquals(waits, answered.detail(), "the automations answer says why it waits");

    Fixture.scriptRun(peers, RUN, "SUCCESS");
    Fixture.scriptCiRoom(peers, 1);
    bumps.poll(one.id);
    queue.awaitIdle(Duration.ofSeconds(30));

    MtBump sent = store.bump(three.id).orElseThrow();
    assertEquals(BumpStatus.RUNNING.name(), sent.status, sent.message);
    assertNull(sent.message, "a row that was sent no longer waits for a lease");
  }

  private AutomationDto entityDiagram(ReleaseRequestAutomationsDto answer) {
    return answer.automations().stream()
        .filter(entry -> EntityDiagramAutomation.KIND.equals(entry.kind()))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no entity-diagram entry in " + answer));
  }

  /**
   * Runs fold A's {@code entity-diagram} to a COMMITTED outcome: a green run that joined. Screenshots
   * are turned off on fold A so the fixture's qits-ci shape exercises only the kind under test.
   */
  private AutomationDto commitEntityDiagramFoldA() {
    String branch = AutomationFixture.branch(EntityDiagramAutomation.KIND, REQUEST);
    AutomationFixture.scriptFold(peers, FOLD_A, false);
    AutomationFixture.scriptEntityDiagramApplies(peers, FOLD_A);
    Fixture.scriptForeignBranchAt(peers, branch, AutomationFixture.BEFORE);

    AutomationDto entry = entityDiagram(trigger(REQUEST, FOLD_A, null, null));
    Fixture.scriptForeignBranchAt(peers, branch, AutomationFixture.PUSHED);
    Fixture.scriptRun(peers, RUN, "SUCCESS");
    bumps.poll(UUID.fromString(entry.bumpId()));
    queue.awaitIdle(Duration.ofSeconds(30));
    assertEquals(BumpStatus.SUCCEEDED.name(), row(entry).status, row(entry).message);
    return entry;
  }

  /**
   * THE ENTITY-DIAGRAM TERMINATOR (qits-1031). {@code docs/database/**} is the kind's own output and
   * no kind's input, so the re-fold its own join causes — changing only {@code docs/database/ci.md}
   * — is carried, with no second run.
   */
  @Test
  void onlyEntityDiagramPathsChangedCarriesTheOutcomeWithNoRun() {
    commitEntityDiagramFoldA();
    AutomationFixture.scriptFold(peers, FOLD_B, false);
    AutomationFixture.scriptEntityDiagramApplies(peers, FOLD_B);
    int before = triggers();

    AutomationDto entry =
        entityDiagram(trigger(REQUEST, FOLD_B, FOLD_A, List.of("docs/database/ci.md")));

    assertEquals(AutomationState.FRESH.name(), entry.state(), entry.detail());
    assertTrue(entry.detail().contains("carried"), entry.detail());
    assertEquals(before, triggers(), "no second run for the fold its own commit made");
  }

  /** A change under the repository's own sources is not the automation's output: the fold runs. */
  @Test
  void aSourceChangeUnderSrcMainIsNotCarriedForEntityDiagram() {
    commitEntityDiagramFoldA();
    AutomationFixture.scriptFold(peers, FOLD_B, false);
    AutomationFixture.scriptEntityDiagramApplies(peers, FOLD_B);

    AutomationDto entry =
        entityDiagram(
            trigger(
                REQUEST,
                FOLD_B,
                FOLD_A,
                List.of(
                    "docs/database/ci.md", "ci/src/main/java/eu/wohlben/qits/ci/CiReport.java")));

    assertEquals(AutomationState.REQUESTED.name(), entry.state(), entry.detail());
    assertEquals(BumpStatus.RUNNING.name(), row(entry).status);
  }

  /** The same fold posted twice is answered from the rows the first one wrote. */
  @Test
  void aRepeatedTriggerForTheSameFoldIsIdempotent() {
    AutomationDto first = screenshots(trigger(REQUEST, FOLD_A, null, null));
    AutomationDto again = screenshots(trigger(REQUEST, FOLD_A, null, null));

    assertEquals(first.bumpId(), again.bumpId());
    assertEquals(AutomationState.RUNNING.name(), again.state());
    assertEquals(1, screenshotRows(FOLD_A).size());
    assertEquals(1, triggers(), "one fold, one run");
    assertEquals(
        again.bumpId(),
        screenshots(automations.automations(REQUEST, FOLD_A)).bumpId(),
        "and the read door answers the same row");
  }

  // --- a repository no scan has read yet (qits-1118) ---------------------------------------------

  private NoSuchRepositoryException unknown(String repository) {
    return assertThrows(
        NoSuchRepositoryException.class,
        () ->
            automations.trigger(
                REQUEST,
                new AutomationService.Fold(
                    repository, FOLD_A, null, null, List.of("main", "work"), null)));
  }

  private List<MtScan> scansOf(String repository) {
    return store.scans(1000).stream().filter(scan -> repository.equals(scan.repository)).toList();
  }

  /** Holds the single worker until the latch opens, so a queued scan stays pending meanwhile. */
  private CountDownLatch holdTheWorker() {
    CountDownLatch release = new CountDownLatch(1);
    queue.submit(
        "hold the worker",
        () -> {
          try {
            release.await(30, TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        });
    return release;
  }

  /**
   * A repository the inventory does not hold is still a 404 — but it queues exactly one scan of
   * itself, and a second ask while that scan is pending queues none. One the catalog does not list
   * fails its scan, which closes the row, so the next ask queues another rather than waiting on a
   * pending one for ever.
   */
  @Test
  void anUnknownRepositoryQueuesOneScanAndStillAnswers404() {
    String repository = "qits-never-scanned";
    CountDownLatch release = holdTheWorker();
    try {
      NoSuchRepositoryException first = unknown(repository);
      assertEquals(404, first.statusCode());
      assertEquals(
          "no repository '" + repository + "' in the inventory yet — a scan of it is queued; ask"
              + " again shortly",
          first.getMessage());
      List<MtScan> queued = scansOf(repository);
      assertEquals(1, queued.size(), "one scan of exactly that repository: " + queued);
      assertEquals(ScanStatus.REQUESTED.name(), queued.getFirst().status);
      assertEquals(ScanTrigger.EVENT.name(), queued.getFirst().trigger);
      assertEquals(ScanScope.INTERNAL.name(), queued.getFirst().scope);

      assertEquals(404, unknown(repository).statusCode());
      assertEquals(1, scansOf(repository).size(), "a pending scan is not asked for twice");
    } finally {
      release.countDown();
    }
    queue.awaitIdle(Duration.ofSeconds(30));

    assertEquals(ScanStatus.FAILED.name(), scansOf(repository).getFirst().status);
    unknown(repository);
    assertEquals(2, scansOf(repository).size(), "a failed scan does not hold the next ask");
    queue.awaitIdle(Duration.ofSeconds(30));
  }

  /**
   * The case qits-1118 is about: a repository the catalog lists and no scan has read yet. The first
   * ask is a 404 that queues its scan; once that scan has run, the next ask settles normally.
   */
  @Test
  void aNewRepositoryIsScannedAndTheNextAskSettles() {
    inventory.clear();

    unknown(Fixture.REPOSITORY);
    queue.awaitIdle(Duration.ofSeconds(60));

    MtScan scan = scansOf(Fixture.REPOSITORY).getFirst();
    assertEquals(ScanStatus.SUCCEEDED.name(), scan.status, scan.message);
    AutomationDto entry = screenshots(trigger(REQUEST, FOLD_A, null, null));
    assertEquals(AutomationState.REQUESTED.name(), entry.state(), entry.detail());
    assertEquals(1, scansOf(Fixture.REPOSITORY).size(), "and a known repository queues no scan");
  }
}

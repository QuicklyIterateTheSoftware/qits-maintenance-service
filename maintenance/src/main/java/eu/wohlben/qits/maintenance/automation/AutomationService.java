package eu.wohlben.qits.maintenance.automation;

import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.maintenance.bump.BumpPayload;
import eu.wohlben.qits.maintenance.bump.BumpService;
import eu.wohlben.qits.maintenance.bump.CiClient;
import eu.wohlben.qits.maintenance.bump.CiRoom;
import eu.wohlben.qits.maintenance.bump.ReleaseRequestClient;
import eu.wohlben.qits.maintenance.bump.changelog.ChangelogRange;
import eu.wohlben.qits.maintenance.bump.changelog.ChangelogRanges;
import eu.wohlben.qits.maintenance.bump.changelog.DependencyProvenance;
import eu.wohlben.qits.maintenance.config.MaintenanceConfig;
import eu.wohlben.qits.maintenance.dto.AutomationKindsDto;
import eu.wohlben.qits.maintenance.dto.AutomationKindsDto.KindDto;
import eu.wohlben.qits.maintenance.dto.FailureDto;
import eu.wohlben.qits.maintenance.dto.ReleaseRequestAutomationsDto;
import eu.wohlben.qits.maintenance.dto.ReleaseRequestAutomationsDto.AutomationDto;
import eu.wohlben.qits.maintenance.entity.MtAutomationDeferral;
import eu.wohlben.qits.maintenance.entity.MtBump;
import eu.wohlben.qits.maintenance.entity.MtReleaseRequest;
import eu.wohlben.qits.maintenance.entity.MtRepository;
import eu.wohlben.qits.maintenance.error.AutomationNotRunnableException;
import eu.wohlben.qits.maintenance.error.BadRequestException;
import eu.wohlben.qits.maintenance.error.BumpDisabledException;
import eu.wohlben.qits.maintenance.error.MaintenanceException;
import eu.wohlben.qits.maintenance.error.NoSuchAutomationException;
import eu.wohlben.qits.maintenance.error.NoSuchRepositoryException;
import eu.wohlben.qits.maintenance.error.ReleaseRequestNotOpenException;
import eu.wohlben.qits.maintenance.githost.FileLookup;
import eu.wohlben.qits.maintenance.githost.GitHostReader;
import eu.wohlben.qits.maintenance.githost.GitHostRefs;
import eu.wohlben.qits.maintenance.githost.TreeLookup;
import eu.wohlben.qits.maintenance.model.BumpMode;
import eu.wohlben.qits.maintenance.model.BumpStatus;
import eu.wohlben.qits.maintenance.model.BumpTrigger;
import eu.wohlben.qits.maintenance.model.ScanScope;
import eu.wohlben.qits.maintenance.pending.Change;
import eu.wohlben.qits.maintenance.persistence.MaintenanceStore;
import eu.wohlben.qits.maintenance.persistence.MaintenanceStore.AutomationOpening;
import eu.wohlben.qits.maintenance.scan.ScanService;
import eu.wohlben.qits.maintenance.scan.ScanTrigger;
import eu.wohlben.qits.maintenance.work.WorkQueue;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jboss.logging.Logger;

/**
 * <b>The one engine every release-request automation runs on</b> (epic qits-978): decide, open,
 * dispatch, follow, end, join — written once, for every kind.
 *
 * <p>Before this, the two regenerations that land inside a release request were two bump MODES with
 * their dispatch and their ending written twice ({@code finishTargeted}, {@code dispatchBaselines}/
 * {@code finishBaselines}) and an {@code if} in front of each. They differed in exactly one fact —
 * whose branch the commit lands on — which is now the kind's {@link Target}, and that is the only
 * place this class asks a kind how to read an ending.
 *
 * <h2>Settling a fold</h2>
 *
 * <p>qits-projects posts every fold of every request ({@link #trigger}). For each registered kind,
 * in this order:
 *
 * <ol>
 *   <li><b>Applicability</b>, from the repository at the fold. NOT_APPLICABLE is left out of the
 *       answer; UNKNOWN is answered and not stored, so the sweep over there asks again.
 *   <li><b>Carry-over — the main terminator.</b> An automation's own commit re-folds the request,
 *       which asks every automation again. When this kind's outcome on the previous fold was FRESH or
 *       COMMITTED and every path that changed since lies under the union of the applicable kinds'
 *       {@code committablePaths}, the new fold is FRESH with no run. It holds even when a generator
 *       is not byte-deterministic, and it rests on one invariant: no automation's output is another
 *       automation's input. An unknown diff never carries.
 *   <li><b>The plan</b>, which may answer FRESH with no run — estate pins ends its loop that way.
 *   <li><b>A row</b>: FRESH recorded, or REQUESTED and queued.
 * </ol>
 *
 * <p>Idempotent per (request, fold): a fold that already has rows is answered from them, so the
 * thirty-second re-ask costs one read.
 *
 * <p><b>The door does not call {@link #trigger} on its own thread</b> (qits-1258): {@link SettleGate}
 * runs one settle per request at a time on a small pool of its own and answers within a budget under
 * qits-projects' timeout, the kinds not decided yet UNKNOWN ({@link #settling}). A settle is still
 * expected to be cheap — each kind reads the fold a handful of times, never once per source branch —
 * and the gate is what keeps one that is not from holding up every other request's.
 *
 * <h2>Two stages (qits-1133)</h2>
 *
 * <p>The kinds are settled in their {@link Stage} order: every SOURCE kind first ({@code
 * estate-pins}, {@code dependency-bump} — build inputs), then every DERIVED one ({@code
 * screenshot-baselines}, {@code entity-diagram}, {@code entity-exposure} — output built from those
 * inputs). A DERIVED kind is
 * neither planned nor stored while any applicable SOURCE kind is not FRESH at the fold: it answers
 * WAITING, and the ask after the sources settle decides it. A SOURCE commit is a new fold, so the
 * DERIVED kinds run again on what it wrote; their carry-over is over their own stage's paths (and
 * their declared inputs), never over a SOURCE commit's. A kind that declares {@link
 * ReleaseRequestAutomation#inputPaths() inputs} carries over exactly when the fold touched none of
 * them. A plan that would write another applicable kind's path is refused FAILED before it runs.
 *
 * <h2>Kinds QA checks (qits-1180, qits-1178)</h2>
 *
 * <p>A kind that says {@link ReleaseRequestAutomation#checkedByQa()} and that the repository's QA
 * names under {@code check-outputs:} at the fold ({@link QaChecks}) is not planned or run before QA
 * when the trigger accepts DEFERRED: QA runs the same generator and fails on stale output, and the re-run door
 * regenerates on demand. Applicability is still decided, and the kind's paths stay in the union. A
 * caller that does not accept the word gets today's pre-run.
 *
 * <h2>Concurrency, on a platform whose CI slots are few</h2>
 *
 * <p><b>At most one RUNNING run per (request, kind)</b> — per branch, which for a kind's own branch
 * is the same thing. A newer fold arriving while one runs waits REQUESTED, and only the newest
 * waiting fold is kept: the older become SUPERSEDED. Nothing is cancelled (qits-ci's cancel door is a
 * person's); a stale run is simply discarded when it ends, and its push, if any, re-folds. <b>A run
 * starts only while a CI lease is free</b> (qits-3233): the room is read where the leases are
 * granted, by {@link CiRoom} — the read the bump dispatcher uses (qits-1769) — as qits-system's free
 * CI leases on the connected, unquarantined targets minus the runs qits-ci holds QUEUED. There is no
 * cap and no knob. The rest wait REQUESTED and the ordinary bump sweep dispatches them; a sweep reads
 * the room once and counts down each run qits-ci accepts. <b>A room that cannot be read starts
 * nothing</b> and logs a WARN: there is no constant to fall back to. The bump dispatcher subtracts
 * these waiting rows from the same room, so a free lease goes to an automation before a bump, and is
 * never counted by both. Both obey {@code qits.maintenance.bump.enabled}.
 *
 * <h2>The ending</h2>
 *
 * <p>One method, reading the target. OWN_BRANCH compares its branch head (unmoved is FRESH —
 * nothing to do — moved is a join) and SOURCE_BRANCHES takes the run's verdict and the commit it
 * left. Red is FAILED, and FAILED HOLDS the request: a push re-folds it, the re-run door retries it,
 * a person may waive it.
 *
 * <p><b>An OWN_BRANCH head the git host would not give is not a head</b> (qits-206). The comparison
 * needs both ends to be facts — a branch at a sha, or no such branch — so an unreachable read at
 * either end decides nothing: at the dispatch the row stays REQUESTED and is sent again, and at the
 * ending a green run stays RUNNING and the next poll reads the head again.
 *
 * <p><b>A green outcome is recorded against its OWN fold even when the request has moved on</b>,
 * because the commonest mover is the run itself: once a kind's own branch is a source of the
 * request, every later run's push re-folds it before the poll sees the run end (and a legacy
 * source-branch row's push always did). Superseding those would leave the next fold nothing to carry from and cost a
 * second run on every push. It is safe whatever moved the fold — the outcome is a statement about
 * the fold the run fetched (the core refuses a fold that is no longer {@code foldSha} before it
 * starts), the gate only ever reads the rows of the sha it is about to release, and carry-over onto
 * the newer fold still demands that every changed path is automation output, so a person's push is
 * never carried. <b>Except a fold that is GONE</b> (qits-1850): a green push whose fold the
 * request's current fold no longer contains — the request re-folded without it — is not joined,
 * since it would bring the old fold's history back in; it is SUPERSEDED and its branch deleted (see
 * {@code foldGone}). <b>Only a RED run on a fold that moved on is SUPERSEDED</b>: the core's own
 * "superseded before start" refusal is red, and a red verdict about a fold nobody will release must not hold
 * the request. <b>So is a red run, and a waiting row, whose request CLOSED</b> (qits-1578): a
 * RELEASED, FINALIZED, WITHDRAWN or OBSOLETE request takes no commit, so the dispatch asks again
 * before it sends a row and the ending asks before it fails one; a {@code dependency-bump} ended that
 * way marks its repository owed a re-offer, which the dispatcher sends first against main.
 *
 * <p><b>A door's re-run follows the request's fold</b> (qits-1726). Nothing but the door asks for
 * it again — a kind QA checks is only DEFERRED at the next fold — so one superseded by a re-fold is
 * opened again on the current fold, one still waiting on a fold the request left is moved there
 * before it is sent, and one of a DERIVED kind is not sent while a SOURCE kind's run at its fold is
 * in flight or has COMMITTED there. While it is on its way, the fold it is headed for answers the
 * kind WAITING, not DEFERRED. <b>The superseded row says what became of it</b> (qits-2065): it is
 * finished SUPERSEDED first — the door opens exclusively and would refuse it while it is active —
 * and its sentence is then rewritten with the outcome, "re-opened there as {@code <row id>}" (or
 * "as {@code <row id>} at fold {@code <sha>}" when the new row's fold is not the one the sentence
 * names) or "not opened again: {@code <reason>}", so nobody reading the old fold has to guess
 * whether to press again.
 *
 * <p><b>The circuit breaker</b> is the third terminator, behind carry-over and the plans: a fourth
 * consecutive COMMITTED for one (request, kind) whose folds changed nothing but automation output is
 * FAILED, "not converging after 3 commits", and is not re-triggered by the folds such a loop keeps
 * producing.
 */
@ApplicationScoped
public class AutomationService {

  private static final Logger LOG = Logger.getLogger(AutomationService.class);

  /** Every automation's own branch is under this prefix, then the kind, then the request. */
  public static final String BRANCH_PREFIX = "maintenance/automations/";

  /** The branch qits-projects folds a release request into, before the request id. */
  public static final String FOLD_BRANCH_PREFIX = "release/";

  /** The breaker trips on the commit after this many. */
  public static final int BREAKER_COMMITS = 3;

  /** What a tripped breaker says, and what keeps it tripped on the next automation-only fold. */
  public static final String NOT_CONVERGING = "not converging after " + BREAKER_COMMITS + " commits";

  /**
   * What a row says while its own branch's head cannot be read (qits-206) — before its run, which is
   * then sent again, or after a green one, whose verdict the next poll writes.
   */
  public static final String HEAD_UNREADABLE = "the head of the automation's branch could not be read";

  /**
   * What a re-run row says until the worker has read its plan (qits-1687); the plan's write clears
   * it.
   */
  public static final String PLANNING = "planning: the plan is read before the run is sent";

  /**
   * How a re-run row's sentence starts while its plan cannot be read because the git host could not
   * be asked (qits-2793); the rest is the plan's reason. The row stays REQUESTED and unplanned, and
   * the plan the next poll reads clears it.
   */
  public static final String PLAN_UNREADABLE = "planning waits for the git host: ";

  /**
   * How a row waiting for a free CI lease starts its sentence (qits-2226, qits-3233); the rest says
   * what the room read and names the automation runs that hold leases. Cleared when the row is sent.
   */
  public static final String WAITS_FOR_A_SLOT = "waits for a free CI lease: ";

  /** A release request id as qits-projects mints it. */
  private static final Pattern REQUEST_ID =
      Pattern.compile("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$");

  /** A work item's qualified id, the scope of a commit subject: {@code qits-112}. */
  private static final Pattern WORK_ITEM = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9-]*-[0-9]{1,18}$");

  /** A full commit sha, sha-1 or sha-256. The shared core checks the same before it fetches. */
  private static final Pattern SHA = Pattern.compile("^[0-9a-f]{40}(?:[0-9a-f]{24})?$");

  /** The states in which a release request still takes a branch. */
  private static final Set<String> OPEN =
      Set.of("PENDING", "READY", "REJECTED", "FAILED", "CONFLICTED");

  /** Which state of several rows a kind's fold reads as, most telling first. */
  private static final List<AutomationState> PRECEDENCE =
      List.of(
          AutomationState.SUPERSEDED,
          AutomationState.FAILED,
          AutomationState.RUNNING,
          AutomationState.REQUESTED,
          AutomationState.COMMITTED,
          AutomationState.FRESH);

  private static final ObjectMapper JSON = new ObjectMapper();

  @Inject MaintenanceStore store;

  @Inject StrandedBumpReoffer reoffers;

  @Inject MaintenanceConfig config;

  @Inject CiClient ci;

  /** How many CI leases are free: the read the bump dispatcher uses too (qits-3233). */
  @Inject CiRoom ciRoom;

  /**
   * The room one {@link #dispatchWaiting} sweep reads once and counts down, per thread: null outside
   * a sweep, and holding null until the sweep's first row asks.
   */
  private final ThreadLocal<SweepRoom> sweepRoom = new ThreadLocal<>();

  /** A sweep's room: what was read, and how many leases are still free after the runs it sent. */
  private static final class SweepRoom {
    CiRoom.Reading reading;
    int free;
  }

  @Inject GitHostReader gitHost;

  /** The one ref write: recutting a stale own branch (qits-1764). */
  @Inject GitHostRefs refs;

  @Inject QaChecks qaChecks;

  @Inject ReleaseRequestClient releases;

  @Inject WorkQueue queue;

  /** What a trigger for a repository no scan has read yet asks to read it. */
  @Inject ScanService scans;

  /** Which changelogs a run's changes pull in, and the proof they exist (qits-893). */
  @Inject ChangelogRanges changelogRanges;

  /** What each change moved and where it came from, recorded once the changelogs are proved
   * (qits-2994). */
  @Inject DependencyProvenance provenance;

  @Inject @Any Instance<ReleaseRequestAutomation> registered;

  /**
   * One fold, as qits-projects posts it.
   *
   * @param repository the repository, as the catalog spells it
   * @param foldSha the request's merged sha
   * @param previousFoldSha the fold before it, or null when this is the first
   * @param changedSincePrevious every path that changed between the two, or null when there was no
   *     previous fold or the diff could not be read — which never carries
   * @param sourceBranches the request's named branches
   * @param workItem the work item a commit subject names, or null
   * @param accepts the answer words the caller understands beyond the old ones — {@code WAITING},
   *     {@code NOT_APPLICABLE} (qits-1133); empty for a caller that predates them
   * @param backingBranch the branch the request is folded onto (qits-1158), or null — a caller that
   *     predates it sends none, and the branch is then read from qits-projects
   * @param qualifiedId the request's logical id, {@code <repository>-rr-<n>} (qits-1158), or null
   */
  public record Fold(
      String repository,
      String foldSha,
      String previousFoldSha,
      List<String> changedSincePrevious,
      List<String> sourceBranches,
      String workItem,
      List<String> accepts,
      String backingBranch,
      String qualifiedId) {

    public Fold {
      accepts = accepts == null ? List.of() : List.copyOf(accepts);
    }

    /** A fold that names no backing branch and no logical id. */
    public Fold(
        String repository,
        String foldSha,
        String previousFoldSha,
        List<String> changedSincePrevious,
        List<String> sourceBranches,
        String workItem,
        List<String> accepts) {
      this(
          repository, foldSha, previousFoldSha, changedSincePrevious, sourceBranches, workItem,
          accepts, null, null);
    }

    /** A fold from a caller that accepts no new word: the answer is exactly the old one. */
    public Fold(
        String repository,
        String foldSha,
        String previousFoldSha,
        List<String> changedSincePrevious,
        List<String> sourceBranches,
        String workItem) {
      this(
          repository, foldSha, previousFoldSha, changedSincePrevious, sourceBranches, workItem,
          List.of());
    }
  }

  /** Which of the qits-1133 and qits-1180 words a caller said it understands. */
  private static Set<AutomationState> accepted(List<String> accepts) {
    Set<AutomationState> words = new LinkedHashSet<>();
    for (String word : accepts == null ? List.<String>of() : accepts) {
      if (word == null) {
        continue;
      }
      String value = word.trim().toUpperCase(java.util.Locale.ROOT);
      if (AutomationState.WAITING.name().equals(value)) {
        words.add(AutomationState.WAITING);
      } else if (AutomationState.NOT_APPLICABLE.name().equals(value)) {
        words.add(AutomationState.NOT_APPLICABLE);
      } else if (AutomationState.DEFERRED.name().equals(value)) {
        words.add(AutomationState.DEFERRED);
      }
    }
    return words;
  }

  /**
   * Every kind this build offers (registered and switched on), ordered by id — the order every
   * answer lists them in.
   */
  public List<ReleaseRequestAutomation> kinds() {
    return registeredKinds().stream().filter(ReleaseRequestAutomation::enabled).toList();
  }

  /** Every registered kind, switched on or not, ordered by id. */
  private List<ReleaseRequestAutomation> registeredKinds() {
    List<ReleaseRequestAutomation> all = new ArrayList<>();
    for (ReleaseRequestAutomation kind : registered) {
      all.add(kind);
    }
    all.sort(Comparator.comparing(ReleaseRequestAutomation::kind));
    return List.copyOf(all);
  }

  /** The kind offered under that id: registered and switched on. */
  public Optional<ReleaseRequestAutomation> kind(String kind) {
    return kinds().stream().filter(candidate -> candidate.kind().equals(kind)).findFirst();
  }

  /**
   * <b>The catalogue</b> (epic qits-1038): {@code GET /maintenance/api/automations/kinds}'s answer,
   * built from {@link #kinds()} — already sorted by kind — with each kind's {@code approvalRoles}
   * sorted too, so qits-projects' {@code AutomationContentSource} can open an approval requirement
   * from a kind's own declaration without holding a kind table of its own.
   */
  public AutomationKindsDto kindsDto() {
    List<KindDto> entries =
        kinds().stream()
            .map(
                k ->
                    new KindDto(
                        k.kind(),
                        k.label(),
                        List.copyOf(k.committablePaths()),
                        k.approvalRoles().stream().sorted().toList()))
            .toList();
    return new AutomationKindsDto(entries);
  }

  /**
   * The kind registered under that id, switched on or not: what a row it already opened ends
   * against.
   */
  private Optional<ReleaseRequestAutomation> registeredKind(String kind) {
    return registeredKinds().stream()
        .filter(candidate -> candidate.kind().equals(kind))
        .findFirst();
  }

  // --- the every-fold trigger -------------------------------------------------------------------

  /**
   * A trigger for a repository the inventory does not hold yet, answered — and asked to be read.
   *
   * <p>A newly created repository's first release request is the ordinary case (qits-1118): nothing
   * else scans it before the nightly scan, so without this the request held on UNKNOWN until then.
   * The thirty-second re-ask is the debounce's other half — {@link MaintenanceStore#scanPending}
   * keeps it to one scan at a time, as on the bus, and a scan that fails (a name the catalog does
   * not list) closes FAILED, so the next ask queues another rather than waiting on it for ever.
   * INTERNAL scope for the bus's reason: every scan reads every manifest, and the external lookups
   * are the daily scan's job.
   */
  private NoSuchRepositoryException unscanned(String name) {
    if (!store.scanPending(name)) {
      UUID id = scans.request(ScanScope.INTERNAL, name, ScanTrigger.EVENT);
      LOG.infof(
          "a release request of %s was settled before any scan read it; queued the scan %s", name,
          id);
    }
    return NoSuchRepositoryException.scanQueued(name);
  }

  /**
   * Settles every kind at one fold of one request and answers where each stands.
   *
   * @throws BadRequestException not a request id, not a sha, not a work item — a 400
   * @throws NoSuchRepositoryException the inventory has no such repository yet — a 404, after
   *     queueing a scan of that one repository unless one is already queued or running
   */
  public ReleaseRequestAutomationsDto trigger(String requestId, Fold fold) {
    String foldSha = validate(requestId, fold);
    String previous =
        fold.previousFoldSha() == null || fold.previousFoldSha().isBlank()
            ? null
            : requireSha("previousFoldSha", fold.previousFoldSha());
    String item = workItem(fold.workItem());
    String name = fold.repository().trim();
    MtRepository row = store.repository(name).orElseThrow(() -> unscanned(name));
    RequestNames names = names(row, requestId, fold.backingBranch(), fold.qualifiedId());
    AutomationSubject subject =
        subject(
            row, requestId, foldSha, fold.sourceBranches(), item, names.foldRef(),
            names.qualifiedId());

    // A kind this fold already has rows for is answered from them — and it applied, or it would
    // have none, so its paths join the union without asking the git host again.
    //
    // A KIND WHOSE ROWS HERE WERE ALL SUPERSEDED IS NOT ANSWERED BY THEM when the request is back on
    // this fold (qits-3237): a fold the request held, left and returned to — a source moved out of
    // it refolds it onto an earlier fold — has only the rows a later fold superseded, so answering
    // from them told qits-projects SUPERSEDED for ever and nothing opened a row. Such a kind is
    // decided again here. Only on the request's own word that it stands on this fold: a late post
    // about a fold it has left keeps the rows' answer, and so does an unreadable request.
    Set<String> stored = new LinkedHashSet<>();
    Set<String> resettled = new LinkedHashSet<>();
    Set<String> supersededOnly = supersededOnly(requestId, foldSha);
    for (MtBump existing : store.automations(requestId, foldSha)) {
      if (!supersededOnly.contains(existing.automationKind)) {
        stored.add(existing.automationKind);
      }
    }
    if (!supersededOnly.isEmpty()) {
      if (backOn(row, requestId, foldSha)) {
        resettled.addAll(supersededOnly);
        LOG.infof(
            "Release request %s is back on fold %s, where %s held only superseded rows; deciding"
                + " them again",
            requestId, abbreviate(foldSha), String.join(", ", supersededOnly));
      } else {
        stored.addAll(supersededOnly);
      }
    }
    List<ReleaseRequestAutomation> kinds = kinds();
    Map<String, Applicability> decided = new LinkedHashMap<>();
    for (ReleaseRequestAutomation kind : kinds) {
      decided.put(
          kind.kind(),
          stored.contains(kind.kind()) ? Applicability.applies() : applicability(kind, subject));
    }

    // THE UNION IS OVER THE KINDS THAT APPLY, and that is what lets one kind's commit be carried by
    // another: the re-fold a screenshot join causes changes only __screenshots__ paths, which lie
    // under the union, so a kind that declares no inputs is carried on it too rather than asked to
    // plan again (estate pins and the bump declare theirs, and are carried on it for that reason). A
    // DERIVED kind reads its own stage's union only (qits-1133): a SOURCE commit is a build input,
    // never "automation output" as far as what is built from it is concerned.
    Map<String, List<String>> paths = new LinkedHashMap<>();
    List<String> union = new ArrayList<>();
    List<String> derivedUnion = new ArrayList<>();
    for (ReleaseRequestAutomation kind : kinds) {
      if (decided.get(kind.kind()).applied()) {
        List<String> own = committablePaths(kind, subject);
        paths.put(kind.kind(), own);
        union.addAll(own);
        if (kind.stage() == Stage.DERIVED) {
          derivedUnion.addAll(own);
        }
      }
    }

    Map<String, String> unknown = new LinkedHashMap<>();
    Map<String, String> waiting = new LinkedHashMap<>();
    Map<String, String> notApplicable = new LinkedHashMap<>();
    // QA CHECKS THESE KINDS (qits-1180), but only a caller that understands DEFERRED is told so;
    // every other caller gets the pre-run it always had. Which kinds QA checks is read from the
    // fold only when an applying kind could be deferred (qits-1178).
    Set<AutomationState> accepts = accepted(fold.accepts());
    Map<String, String> deferred =
        accepts.contains(AutomationState.DEFERRED) ? new LinkedHashMap<>() : null;
    boolean deferrable =
        deferred != null
            && kinds.stream()
                .anyMatch(
                    kind ->
                        kind.checkedByQa()
                            && !stored.contains(kind.kind())
                            && decided.get(kind.kind()).applied());
    Set<String> qaChecked = deferrable ? qaChecks.kinds(subject) : Set.of();
    // A RE-RUN A DOOR OPENED ON AN EARLIER FOLD (qits-1726) is still this request's ask for that
    // kind: it is moved onto this fold before it runs, or opened again here if it ends red on the
    // one it left. Until then a deferred kind must not read as settled at this fold.
    List<MtBump> active = store.activeAutomations(requestId);
    Map<String, MtBump> rerunsElsewhere = new LinkedHashMap<>();
    for (MtBump candidate : active) {
      if (door(candidate) && !foldSha.equals(candidate.foldSha)) {
        rerunsElsewhere.putIfAbsent(candidate.automationKind, candidate);
      }
    }
    // SOURCE FIRST, then DERIVED behind it: what the first stage writes is what the second is built
    // from, so the second is not asked until the first is FRESH at this fold.
    for (ReleaseRequestAutomation kind : kinds) {
      if (kind.stage() != Stage.DERIVED) {
        decide(kind, subject, previous, fold.changedSincePrevious(), stored, decided, paths, union,
            derivedUnion, unknown, notApplicable, null, waiting, deferred, qaChecked,
            rerunsElsewhere);
      }
    }
    String hold = sourcesNotFresh(kinds, decided, requestId, foldSha);
    if (hold == null && withdrawIfNothingToBump(row, requestId)) {
      hold = "the release request was withdrawn: its pre-run found nothing to bump";
    }
    for (ReleaseRequestAutomation kind : kinds) {
      if (kind.stage() == Stage.DERIVED) {
        decide(kind, subject, previous, fold.changedSincePrevious(), stored, decided, paths, union,
            derivedUnion, unknown, notApplicable, hold, waiting, deferred, qaChecked,
            rerunsElsewhere);
      }
    }
    reofferHeldReruns(requestId, active, foldSha, hold);
    return answer(
        requestId, foldSha, unknown, waiting, notApplicable,
        deferred == null ? Map.of() : deferred, Map.of(), accepts, resettled);
  }

  /**
   * The checks a trigger makes before it reads anything — what {@link SettleGate} asks before it
   * hands a settle to its pool, so a malformed ask is a 400 at once rather than a settle.
   *
   * @return the fold's sha, trimmed
   * @throws BadRequestException not a request id, not a sha, not a work item, no repository
   */
  public static String validate(String requestId, Fold fold) {
    requireRequestId(requestId);
    if (fold == null) {
      throw new BadRequestException("the trigger names the repository and the fold");
    }
    String foldSha = requireSha("foldSha", fold.foldSha());
    if (fold.previousFoldSha() != null && !fold.previousFoldSha().isBlank()) {
      requireSha("previousFoldSha", fold.previousFoldSha());
    }
    workItem(fold.workItem());
    if (fold.repository() == null || fold.repository().isBlank()) {
      throw new BadRequestException("the trigger names the repository the request belongs to");
    }
    return foldSha;
  }

  /**
   * <b>The answer while a settle of this fold is still running</b> (qits-1258): every row already
   * stored for the fold as usual, and every offered kind without one UNKNOWN with this sentence.
   * UNKNOWN is the word every caller already holds the request on and asks again about, so a caller
   * that predates the gate needs nothing new; nothing is decided or stored here.
   */
  public ReleaseRequestAutomationsDto settling(String requestId, String foldSha, String detail) {
    Map<String, String> unknown = new LinkedHashMap<>();
    for (ReleaseRequestAutomation kind : kinds()) {
      unknown.put(kind.kind(), detail);
    }
    return answer(
        requestId, foldSha, unknown, Map.of(), Map.of(), Map.of(), Map.of(), Set.of(), Set.of());
  }

  /**
   * One kind at the fold, after applicability: answered from rows, listed, deferred or settled.
   *
   * @param deferred where a kind QA checks is put instead of being run (qits-1180), or null when
   *     this fold defers nothing
   * @param qaChecked the kinds the repository's QA checks at this fold (qits-1178)
   * @param rerunsElsewhere per kind, a door's re-run still active on another fold of this request
   *     (qits-1726)
   */
  private void decide(
      ReleaseRequestAutomation kind,
      AutomationSubject subject,
      String previous,
      List<String> changed,
      Set<String> stored,
      Map<String, Applicability> decided,
      Map<String, List<String>> paths,
      List<String> union,
      List<String> derivedUnion,
      Map<String, String> unknown,
      Map<String, String> notApplicable,
      String hold,
      Map<String, String> waiting,
      Map<String, String> deferred,
      Set<String> qaChecked,
      Map<String, MtBump> rerunsElsewhere) {
    if (stored.contains(kind.kind())) {
      return;
    }
    Applicability applicability = decided.get(kind.kind());
    switch (applicability.state()) {
      case NOT_APPLICABLE -> notApplicable.put(kind.kind(), applicability.reason());
      case UNKNOWN -> unknown.put(kind.kind(), applicability.reason());
      case APPLIES -> {
        if (deferred != null && kind.checkedByQa() && qaChecked.contains(kind.kind())) {
          MtBump rerun = rerunsElsewhere.get(kind.kind());
          if (rerun != null) {
            // NOT DEFERRED WHILE SOMEBODY'S RE-RUN IS ON ITS WAY HERE (qits-1726): qits-projects
            // counts DEFERRED as fresh, and a pre-run that reads as done sends the fold to a QA that
            // finds the stale output the press was asking to regenerate. WAITING is answered and
            // never stored, so the ask after the re-run lands on this fold is answered from its row.
            waiting.put(
                kind.kind(),
                "a re-run of " + kind.label().toLowerCase(java.util.Locale.ROOT) + " is "
                    + rerun.status + " on fold " + abbreviate(rerun.foldSha)
                    + (BumpStatus.RUNNING.name().equals(rerun.status)
                        ? "; this fold waits for its ending"
                        : "; it is moved onto this fold before it runs"));
            return;
          }
          defer(kind, subject, previous, changed, union, derivedUnion, hold, deferred);
          return;
        }
        if (hold != null) {
          // WAITING is answered and never stored: the ask after the sources settle decides it.
          waiting.put(kind.kind(), hold);
          return;
        }
        Boolean carries = carries(kind, subject, previous, changed, union, derivedUnion);
        String undecided = settle(kind, subject, previous, carries, paths);
        if (undecided != null) {
          unknown.put(kind.kind(), undecided);
        }
      }
    }
  }

  /**
   * A kind QA checks, at a fold that defers it (qits-1180): no plan and no run. When the previous
   * fold's outcome carries over — an on-demand run there COMMITTED, and only its output changed
   * since — it is recorded FRESH exactly as today, so that run's result still shows on the request.
   * Otherwise it is answered DEFERRED and the deferral is stored beside the rows, never as one
   * (qits-1920): the read door lists it, and a later on-demand run on this fold has a row, which is
   * what the fold then reads as.
   */
  private void defer(
      ReleaseRequestAutomation kind,
      AutomationSubject subject,
      String previous,
      List<String> changed,
      List<String> union,
      List<String> derivedUnion,
      String hold,
      Map<String, String> deferred) {
    if (hold == null
        && Boolean.TRUE.equals(carries(kind, subject, previous, changed, union, derivedUnion))) {
      AutomationState before = foldState(subject.requestId(), kind.kind(), previous);
      if (before != null && before.carries()) {
        record(kind, subject, previous, true, BumpStatus.NOTHING_TO_DO, carried(previous, before));
        return;
      }
    }
    String why =
        "checked by QA: " + kind.label().toLowerCase(java.util.Locale.ROOT)
            + " is not run before QA for " + subject.repository().name
            + "; run it on demand to regenerate";
    deferred.put(kind.kind(), why);
    store.recordDeferral(subject.requestId(), subject.foldSha(), kind.kind(), why, Instant.now());
  }

  /**
   * Whether the paths that changed since the previous fold let this kind carry its outcome over —
   * null when there was no previous fold or its diff could not be read, which never carries.
   *
   * <p>A kind that declares {@link ReleaseRequestAutomation#inputPaths() inputs} is asked the
   * precise question: did the fold touch anything it reads. Every other kind is asked the union
   * question — did only automation output change — over its own stage's union for a DERIVED kind
   * and over every applicable kind's for a SOURCE one.
   */
  private static Boolean carries(
      ReleaseRequestAutomation kind,
      AutomationSubject subject,
      String previous,
      List<String> changed,
      List<String> union,
      List<String> derivedUnion) {
    if (previous == null || changed == null) {
      return null;
    }
    List<String> inputs = inputPaths(kind, subject);
    if (inputs != null) {
      return changed.stream().noneMatch(path -> Pathspecs.matchesAny(inputs, path));
    }
    List<String> scope = kind.stage() == Stage.DERIVED ? derivedUnion : union;
    return changed.stream().allMatch(path -> Pathspecs.matchesAny(scope, path));
  }

  /**
   * Why the DERIVED kinds wait at this fold, or null when every applicable SOURCE kind is FRESH
   * there — the gate between the two halves of the pre-run (qits-1133).
   */
  private String sourcesNotFresh(
      List<ReleaseRequestAutomation> kinds,
      Map<String, Applicability> decided,
      String requestId,
      String foldSha) {
    List<String> behind = new ArrayList<>();
    for (ReleaseRequestAutomation kind : kinds) {
      if (kind.stage() == Stage.DERIVED) {
        continue;
      }
      Applicability applicability = decided.get(kind.kind());
      if (applicability.state() == Applicability.State.NOT_APPLICABLE) {
        continue;
      }
      AutomationState state =
          applicability.applied() ? foldState(requestId, kind.kind(), foldSha) : null;
      if (state != AutomationState.FRESH) {
        behind.add(
            kind.label().toLowerCase(java.util.Locale.ROOT) + " "
                + (state == null ? AutomationState.UNKNOWN : state));
      }
    }
    return behind.isEmpty()
        ? null
        : "waiting for the source automations to be fresh at this fold: " + String.join(", ", behind);
  }

  /**
   * One kind at one fold, after it was found to apply: carry-over, the tripped breaker, the plan, the
   * disjointness check, a row.
   *
   * @param carries whether the fold's changed paths let this kind carry over (see {@link #carries});
   *     stored on the row as {@code automation_only}, where the dispatch and the breaker read it
   * @param paths the committable paths of every kind that applies at this fold
   * @return why it could not be decided — answered UNKNOWN and not stored — or null
   */
  private String settle(
      ReleaseRequestAutomation kind,
      AutomationSubject subject,
      String previous,
      Boolean carries,
      Map<String, List<String>> paths) {
    Boolean automationOnly = carries;
    if (Boolean.TRUE.equals(automationOnly)) {
      AutomationState before = foldState(subject.requestId(), kind.kind(), previous);
      if (before != null && before.carries()) {
        record(kind, subject, previous, automationOnly, BumpStatus.NOTHING_TO_DO,
            carried(previous, before));
        return null;
      }
      Optional<MtBump> last =
          store.automationHistory(subject.requestId(), kind.kind()).stream()
              .filter(row -> !BumpStatus.SUPERSEDED.name().equals(row.status))
              .findFirst();
      if (last.isPresent()
          && BumpStatus.FAILED.name().equals(last.get().status)
          && last.get().message != null
          && last.get().message.startsWith(NOT_CONVERGING)) {
        // THE BREAKER STAYS TRIPPED on the folds such a loop keeps producing. Only a change that is
        // not automation output — a push — or the re-run door asks this kind to run again.
        record(kind, subject, previous, automationOnly, BumpStatus.FAILED, last.get().message);
        return null;
      }
    }
    Plan plan = plan(kind, subject);
    switch (plan.kind()) {
      case FRESH -> {
        record(kind, subject, previous, automationOnly, BumpStatus.NOTHING_TO_DO,
            "fresh: " + plan.reason());
        return null;
      }
      case UNKNOWN -> {
        return plan.reason();
      }
      default -> {}
    }
    String clash = clash(kind, plan, paths);
    if (clash != null) {
      // A PLAN THAT WOULD WRITE ANOTHER KIND'S PATH IS REFUSED, not run: two kinds committing one
      // path is what breaks carry-over for both, and a refusal on the row is a sentence a person
      // reads, where a quiet skip would be a pre-run that never finishes.
      record(kind, subject, previous, automationOnly, BumpStatus.FAILED, clash);
      LOG.warnf("The %s automation of %s at %s: %s", kind.kind(), subject.repository().name,
          subject.foldSha(), clash);
      return null;
    }
    if (!config.bumpEnabled()) {
      return "bumping is disabled (qits.maintenance.bump.enabled=false), so "
          + kind.label().toLowerCase() + " cannot be regenerated";
    }
    for (Plan.Run run : plan.runs()) {
      UUID id =
          open(kind, subject, previous, automationOnly, run, BumpTrigger.FOLD, false);
      queueDispatch(id);
    }
    return null;
  }

  /**
   * <b>Disjointness, at run time</b> (qits-1133): the sentence when a RUN plan names a path another
   * applicable kind commits for this subject, or null. The registry test holds the static pathspecs
   * apart; this holds apart what a plan actually wants to write — a gitlink a wrapper's estate pins
   * owns, a manifest under another kind's output — which only the fold can say.
   *
   * @param paths every applicable kind's committable paths at this fold, the planning kind included
   */
  public static String clash(
      ReleaseRequestAutomation kind, Plan plan, Map<String, List<String>> paths) {
    for (Plan.Run run : plan.runs()) {
      for (String path : plannedPaths(run)) {
        for (Map.Entry<String, List<String>> other : paths.entrySet()) {
          if (other.getKey().equals(kind.kind())) {
            continue;
          }
          if (Pathspecs.matchesAny(other.getValue(), path)) {
            return "refused: " + kind.kind() + " planned to write " + path + ", which "
                + other.getKey() + " commits — the kinds' paths must stay disjoint, so nothing was"
                + " run";
          }
        }
      }
    }
    return null;
  }

  /** The files one run would write: its planned {@code commitPaths}, or its changes' manifests. */
  private static List<String> plannedPaths(Plan.Run run) {
    Object planned = run.extras().get(DependencyBumpAutomation.COMMIT_PATHS);
    List<String> out = new ArrayList<>();
    if (planned instanceof List<?> list) {
      for (Object path : list) {
        if (path != null) {
          out.add(path.toString());
        }
      }
      return out;
    }
    for (Change change : run.changes()) {
      if (change.manifestPath() != null) {
        out.add(change.manifestPath());
      }
    }
    return out;
  }

  // --- the read door ----------------------------------------------------------------------------

  /**
   * Where one request's automations stand at one fold — the newest fold anything was asked about
   * when none is named.
   *
   * <p><b>A kind the trigger deferred at the fold is listed DEFERRED</b> (qits-1920), with the
   * trigger's sentence, to every caller: the stored deferral is a fact about the fold, not an answer
   * shaped for the caller that asked. A kind with a row at the fold — the re-run door's — is read
   * from the row instead, and a fold where every kind was deferred is still the newest fold.
   */
  public ReleaseRequestAutomationsDto automations(String requestId, String foldSha) {
    requireRequestId(requestId);
    String fold =
        foldSha == null || foldSha.isBlank()
            ? store.newestAutomationFold(requestId).orElse(null)
            : requireSha("foldSha", foldSha);
    if (fold == null) {
      return new ReleaseRequestAutomationsDto(requestId, null, List.of());
    }
    Map<String, String> deferred = new LinkedHashMap<>();
    Map<String, Instant> deferredAt = new LinkedHashMap<>();
    for (MtAutomationDeferral row : store.deferrals(requestId, fold)) {
      deferred.putIfAbsent(row.automationKind, row.detail);
      deferredAt.putIfAbsent(row.automationKind, row.createdAt);
    }
    // A FOLD THE REQUEST IS BACK ON (qits-3237), where a kind holds only superseded rows, is read
    // UNKNOWN for that kind rather than SUPERSEDED: qits-projects' sweep re-reads a PENDING note
    // with this door and posts the fold again on an UNKNOWN, and that post decides the kind anew.
    Map<String, String> unknown = new LinkedHashMap<>();
    Set<String> supersededOnly = supersededOnly(requestId, fold);
    if (!supersededOnly.isEmpty()) {
      Optional<MtRepository> repository =
          store.automations(requestId, fold).stream()
              .map(row -> row.repository)
              .filter(name -> name != null && !name.isBlank())
              .findFirst()
              .flatMap(store::repository);
      if (repository.isPresent() && backOn(repository.get(), requestId, fold)) {
        for (String kind : supersededOnly) {
          unknown.put(
              kind,
              "superseded at fold " + abbreviate(fold) + ", which the release request is back on;"
                  + " the next trigger of this fold decides it again");
        }
      }
    }
    return answer(
        requestId, fold, unknown, Map.of(), Map.of(), deferred, deferredAt, Set.of(),
        unknown.keySet());
  }

  // --- the re-run door --------------------------------------------------------------------------

  /**
   * Runs one kind on a request's CURRENT fold now, and does not wait.
   *
   * <p><b>It skips carry-over and applicability</b>, so a repository's FIRST screenshot references
   * come from here: the kind applies only once the fold carries a renderer record, which is what the
   * first run writes. The kind's own precondition still holds over there — a fold with no {@code
   * test:browser} fails the run with a sentence. A kind that writes the request's own branches is
   * still planned, because its plan IS its change list.
   *
   * <p><b>The plan runs on the worker, not here</b> (qits-1687). qits-projects gives this door ten
   * seconds, and a plan can be whole-repository scans on the git host — a golden-recordings plan is
   * two — which took the door to fourteen and eighteen seconds on a slow git host: qits-projects
   * answered its user 503 while the run had in fact been opened. So the door answers only what it
   * can from its own reads — the switch, the ids, the kind, the repository, the request (one read
   * of qits-projects, which the not-open 409 needs) — and then opens ONE row REQUESTED, exclusively,
   * which is the "one is already active" 409 and the 202's id. That row carries no change list yet
   * ({@code changes} null, see {@link #planPending}); its dispatch plans first, and fills it from
   * the plan or ends it ({@link #planned}). What the plan says therefore no longer reaches the
   * caller: a kind whose plan is its change list ends its row NOTHING_TO_DO on a FRESH plan and
   * FAILED on an undecided one, where the second used to be a 409.
   *
   * @param repository the repository, or null: it is then the one this request's automations were
   *     last asked about
   * @return the id of the one row opened here, which the plan fills or ends on the worker
   * @throws BadRequestException not a request id, or not a work item — a 400
   * @throws NoSuchAutomationException no such kind — a 404
   * @throws NoSuchRepositoryException no such repository, or none known for the request — a 404
   * @throws ReleaseRequestNotOpenException the request is settled or cannot be read — a 409
   * @throws eu.wohlben.qits.maintenance.error.BumpAlreadyActiveException one is active for (request,
   *     kind) and was sent to qits-ci — a 409; one never sent is superseded instead (qits-2226)
   * @throws BumpDisabledException {@code qits.maintenance.bump.enabled} is false — a 409
   * @throws AutomationNotRunnableException no fold yet — a 409
   */
  public UUID run(
      String repository, String requestId, String kindName, String workItem, BumpTrigger trigger) {
    return start(repository, requestId, kindName, workItem, trigger, false, true);
  }

  /**
   * <b>Re-plans one kind on a request's CURRENT fold</b> — the upstream hook's door (qits-1133). The
   * re-run door's path, with one difference that is the whole point: the PLAN is honoured. A FRESH
   * plan opens nothing and answers null, because an upstream release that this request's fold
   * already carries (or holds) is not a reason to spend a CI run; a RUN plan is held to the
   * disjointness rule before it is opened. The work item is the one the request's automations
   * last named.
   *
   * @return the first row opened, or null when the plan was FRESH
   * @throws AutomationNotRunnableException no fold, an undecidable plan, or a plan that would write
   *     another kind's path
   * @throws eu.wohlben.qits.maintenance.error.BumpAlreadyActiveException one is active already
   */
  public UUID replan(String repository, String requestId, String kindName, BumpTrigger trigger) {
    String item = store.newestAutomation(requestId).map(row -> row.workItem).orElse(null);
    return start(repository, requestId, kindName, item, trigger, true, false);
  }

  /**
   * Both doors' synchronous half: the switch, the ids, the kind, the repository and the request,
   * each with its own answer. Then they part (qits-1687): the re-run door ({@code honourPlan}
   * false) opens one unplanned row and leaves its plan to the worker ({@link #planned}); the
   * upstream re-plan reads its plan here, because its answer is the plan's.
   *
   * @param replaceUnsent whether an active row of the kind that was never sent to qits-ci is
   *     superseded by the new one rather than answered with the 409 (qits-2226): a person's press,
   *     and nothing that re-opens a row on its own
   */
  private UUID start(
      String repository,
      String requestId,
      String kindName,
      String workItem,
      BumpTrigger trigger,
      boolean honourPlan,
      boolean replaceUnsent) {
    if (!config.bumpEnabled()) {
      throw new BumpDisabledException();
    }
    requireRequestId(requestId);
    String item = workItem(workItem);
    ReleaseRequestAutomation kind =
        kind(kindName).orElseThrow(() -> new NoSuchAutomationException(kindName));
    String name =
        repository != null && !repository.isBlank()
            ? repository.trim()
            : store
                .newestAutomation(requestId)
                .map(row -> row.repository)
                .orElseThrow(() -> NoSuchRepositoryException.forRequest(requestId));
    MtRepository row =
        store.repository(name).orElseThrow(() -> new NoSuchRepositoryException(name));
    if (row.catalogId == null || row.catalogId.isBlank()) {
      throw new ReleaseRequestNotOpenException(
          name + " has no catalog id, so its release requests cannot be addressed");
    }
    ReleaseRequestClient.ReleaseState state = releases.state(row.catalogId, requestId);
    if (!state.readable()) {
      throw new ReleaseRequestNotOpenException(state.sentence());
    }
    if (!OPEN.contains(state.state())) {
      throw new ReleaseRequestNotOpenException(
          "the release request " + state.name(requestId) + " is " + state.state()
              + " and takes no branch");
    }
    if (state.mergedSha() == null) {
      throw new AutomationNotRunnableException(
          "the release request " + state.name(requestId)
              + " has not been folded yet; there is no fold to run on");
    }
    AutomationSubject subject =
        subject(
            row, requestId, state.mergedSha(), state.branches(), item,
            foldRef(requestId, state.backingBranch()), state.qualifiedId());

    if (!honourPlan) {
      // THE RE-RUN DOOR STOPS HERE (qits-1687): one row, REQUESTED and unplanned, and its plan read
      // on the worker by its dispatch. Opened exclusively against a row with a CI run — a RUNNING
      // one meets the 409 — but on a press a row never sent to qits-ci, waiting for a CI lease or
      // not yet planned, is SUPERSEDED by this one rather than refusing it (qits-2226): a
      // regenerate must not be blocked by a row that holds nothing. A second quick press therefore
      // replaces the first press's row; each press still leaves exactly one live row. A superseded
      // door row re-opened on the current fold still meets the 409 from any active row there.
      AutomationOpening opening = unplanned(kind, subject, trigger);
      UUID id =
          replaceUnsent
              ? store.openRerun(opening, Instant.now())
              : store.openAutomation(opening, true, Instant.now());
      queueDispatch(id);
      LOG.infof(
          "Opened the %s re-run %s of %s for %s of %s at %s; it is planned on the worker",
          trigger, id, kind.kind(), requestId, name, state.mergedSha());
      return id;
    }

    // The upstream hook's re-plan (qits-1133) keeps its plan here: what it answers — null for a
    // FRESH plan, a 409 for an undecided or clashing one — IS the plan.
    Plan plan = plan(kind, subject);
    switch (plan.kind()) {
      case FRESH -> {
        LOG.infof(
            "Re-planned %s for %s of %s at %s on %s: fresh, nothing opened (%s)",
            kind.kind(), requestId, name, state.mergedSha(), trigger, plan.reason());
        return null;
      }
      case UNKNOWN ->
          throw new AutomationNotRunnableException(
              kind.label() + " could not be planned: " + plan.reason());
      default -> {}
    }
    String clash = clash(kind, plan, applicablePaths(subject));
    if (clash != null) {
      throw new AutomationNotRunnableException(clash);
    }
    UUID first = null;
    for (Plan.Run run : plan.runs()) {
      // EXCLUSIVE FOR THE FIRST RUN ONLY: that is the "one is already active" 409. A plan of two
      // branches opens its second beside its first, which would otherwise refuse it.
      UUID id = open(kind, subject, null, null, run, trigger, first == null);
      first = first == null ? id : first;
      queueDispatch(id);
    }
    LOG.infof(
        "Opened the %s re-run of %s for %s of %s at %s",
        trigger, kind.kind(), requestId, name, state.mergedSha());
    return first;
  }

  /**
   * <b>A re-run row's plan, read on the worker</b> (qits-1687) — the part of the re-run door that
   * used to keep its caller waiting on the git host. The row was opened exclusively and unplanned
   * by {@link #run}; this is the tail that door had, in the same words:
   *
   * <ul>
   *   <li>a kind whose plan IS its change list (estate pins, and any SOURCE_BRANCHES kind) ends the
   *       row NOTHING_TO_DO on a FRESH plan, because a run with nothing to change writes nothing,
   *       and FAILED on an undecided one — the sentence the door's 409 used to carry, now on the row
   *       where qits-projects' gate and a person read it — unless what it could not read was the git
   *       host's to answer ({@link Plan#unreachable()}, qits-2793): then the row stays REQUESTED and
   *       unplanned with {@link #PLAN_UNREADABLE}, and the next poll plans it again;
   *   <li>any other kind is run whatever its plan says, because somebody asked for it to be RUN: a
   *       FRESH or undecided plan does not talk an own-branch kind out of it, and only a RUN plan's
   *       own payload fields are kept;
   *   <li>a RUN plan's FIRST run is written onto this row — branch, changes, extras — and every
   *       further run is opened beside it non-exclusively, as the door opened them, since the
   *       exclusive open is the one this row already passed.
   * </ul>
   *
   * <p>The subject is rebuilt from the row with no source branches — no kind's plan reads them, and
   * the dispatch builds its subject the same way. The request is not asked again here: the door
   * just did, and the dispatch that follows asks on every later offer.
   *
   * @return the row, planned and still REQUESTED, for the dispatch to carry on with; empty when the
   *     plan ended it, or when it was superseded or ended while the plan was being read
   */
  private Optional<MtBump> planned(MtBump row, ReleaseRequestAutomation kind) {
    Optional<MtRepository> repository = store.repository(row.repository);
    if (repository.isEmpty()) {
      // Nothing to plan from: the dispatch fails it, "the repository left the inventory".
      return Optional.of(row);
    }
    AutomationSubject subject =
        subject(
            repository.get(), row.releaseRequestId, row.foldSha, List.of(), row.workItem,
            foldRef(row.releaseRequestId, row.foldRef), row.releaseRequestQualifiedId);
    Plan plan = plan(kind, subject);
    List<Plan.Run> runs;
    if (kind.planIsTheChangeList()) {
      switch (plan.kind()) {
        case FRESH -> {
          store.bumpFinished(
              row.id, BumpStatus.NOTHING_TO_DO, null, "fresh: " + plan.reason(), Instant.now());
          LOG.infof("The %s re-run %s of %s is fresh, nothing run: %s", kind.kind(), row.id,
              row.repository, plan.reason());
          return Optional.empty();
        }
        case UNKNOWN -> {
          if (plan.unreachable()) {
            // THE GIT HOST'S MOMENT, NOT THE ROW'S (qits-2793). Failing it held the request until
            // somebody pressed again: qits-mirror-service-rr-162's bump went FAILED on a 421 that a
            // stale connection answered. Left REQUESTED and unplanned, the sweep's re-dispatch plans
            // it again every poll-interval, and the first read the git host answers decides it.
            String waits = PLAN_UNREADABLE + plan.reason() + "; the next poll plans it again";
            // bumpWaits writes onto a row that is still REQUESTED only: one a second press
            // superseded meanwhile keeps its ending.
            if (!waits.equals(row.message) && store.bumpWaits(row.id, waits)) {
              LOG.infof("The %s re-run %s of %s waits for the git host: %s", kind.kind(), row.id,
                  row.repository, plan.reason());
            }
            return Optional.empty();
          }
          fail(row, kind.label() + " could not be planned: " + plan.reason());
          LOG.warnf("The %s re-run %s of %s could not be planned: %s", kind.kind(), row.id,
              row.repository, plan.reason());
          return Optional.empty();
        }
        default -> runs = plan.runs();
      }
    } else {
      runs =
          plan.kind() == Plan.Kind.RUN
              ? plan.runs()
              : List.of(new Plan.Run(null, List.of(), Map.of()));
    }
    Plan.Run first = runs.getFirst();
    String branch =
        first.branch() != null ? first.branch() : kind.branchPrefix() + row.releaseRequestId;
    if (!store.automationPlanned(row.id, branch, first.changes(), first.extras())) {
      LOG.infof("The %s re-run %s of %s ended while it was planned; nothing more is opened",
          kind.kind(), row.id, row.repository);
      return Optional.empty();
    }
    BumpTrigger trigger = BumpTrigger.valueOf(row.trigger);
    for (Plan.Run run : runs.subList(1, runs.size())) {
      queueDispatch(open(kind, subject, null, null, run, trigger, false));
    }
    LOG.infof("Planned the %s re-run %s of %s: %d run(s)", kind.kind(), row.id, row.repository,
        runs.size());
    return store.bump(row.id);
  }

  /**
   * Whether a row is a re-run the worker has not planned yet (qits-1687): an automation row of a
   * request's fold, opened by a door rather than a fold, with no change list at all. Every other
   * opening writes one — an empty array when its plan named none — so a null column means exactly
   * "not planned", and it survives a restart: the sweep that offers the row again plans it then.
   */
  static boolean planPending(MtBump row) {
    return row.changes == null
        && row.releaseRequestId != null
        && row.foldSha != null
        && !BumpTrigger.FOLD.name().equals(row.trigger);
  }

  /**
   * Whether a row is a door's re-run of a request's fold (qits-1726) — the re-run door's MANUAL or
   * the upstream hook's UPSTREAM — rather than a row a fold's settle opened. Only a fold's settle
   * asks for a FOLD row again; nothing asks for a door's but the door.
   */
  static boolean door(MtBump row) {
    return row.releaseRequestId != null
        && row.foldSha != null
        && (BumpTrigger.MANUAL.name().equals(row.trigger)
            || BumpTrigger.UPSTREAM.name().equals(row.trigger));
  }

  /**
   * <b>A door's re-run, carried onto the request's current fold</b> (qits-1726), once its own row
   * was superseded because the request moved on: the same door, with the same trigger — the re-run
   * door's unplanned row for MANUAL, the upstream re-plan, which honours its plan, for UPSTREAM —
   * so the new row is REQUESTED at the current fold and dispatched from there like any press.
   *
   * <p>It cannot loop: the door opens exclusively, so an active row of the kind — the fold's own,
   * or a second press — is the 409 it always was, and a request that closed, a kind switched off
   * or unregistered, or a switched-off engine each answer as they do to a press. Every such answer
   * opens nothing and is logged; the ending that asked carries on.
   *
   * <p><b>The row must already be SUPERSEDED</b> — no longer active — when this is called, or the
   * exclusive open refuses it as the active row of its own kind. What it answers is the outcome
   * (qits-2065), which the caller writes onto that row with {@link #recordRerun(MtBump, String,
   * Rerun, String)}: the new row's id and the fold it was opened at, read off the row itself, or
   * why nothing was opened.
   */
  private Rerun rerunOnTheCurrentFold(MtBump row, String why) {
    BumpTrigger trigger = BumpTrigger.valueOf(row.trigger);
    if (kind(row.automationKind).isEmpty()) {
      LOG.infof("The %s re-run %s of %s is not opened again (%s): the kind is not offered any more",
          row.automationKind, row.id, row.repository, why);
      return Rerun.refused("the kind is not offered any more");
    }
    try {
      UUID id =
          start(
              row.repository, row.releaseRequestId, row.automationKind, row.workItem, trigger,
              trigger == BumpTrigger.UPSTREAM, false);
      if (id == null) {
        // The upstream re-plan's FRESH answer: the current fold already carries what it would write.
        LOG.infof("The %s re-run %s of %s was superseded (%s) and is not opened again: its plan on"
            + " the current fold is fresh", row.automationKind, row.id, row.repository, why);
        return Rerun.refused("its plan on the current fold is fresh");
      }
      String fold = store.bump(id).map(opened -> opened.foldSha).orElse(null);
      LOG.infof("The %s re-run %s of %s was superseded (%s); opened it again as %s at %s",
          row.automationKind, row.id, row.repository, why, id, fold);
      return new Rerun(id, fold, null);
    } catch (MaintenanceException e) {
      LOG.infof("The %s re-run %s of %s was superseded (%s) and is not opened again: %s",
          row.automationKind, row.id, row.repository, why, e.getMessage());
      return Rerun.refused(e.getMessage());
    }
  }

  /**
   * What became of a superseded door's re-run on the request's current fold (qits-2065): the row it
   * was opened again as and that row's own fold, or why it was not.
   *
   * @param id the new row, or null when nothing was opened
   * @param foldSha the fold the new row was opened at, as stored on it
   * @param refusal why nothing was opened, or null when a row was
   */
  record Rerun(UUID id, String foldSha, String refusal) {

    static Rerun refused(String reason) {
      return new Rerun(null, null, reason == null || reason.isBlank() ? "no reason given" : reason);
    }

    /**
     * The clause appended to the superseded row's sentence.
     *
     * @param movedTo the fold that sentence already names as the one the request moved on to, or
     *     null when it names none the clause could point back to: "there" is said only when the
     *     new row was opened exactly at it
     */
    String clause(String movedTo) {
      if (id == null) {
        return "not opened again: " + refusal;
      }
      if (movedTo != null && movedTo.equals(foldSha)) {
        return "re-opened there as " + id;
      }
      return "re-opened as " + id + " at fold "
          + (foldSha == null ? "an unreadable fold" : abbreviate(foldSha));
    }
  }

  /**
   * Rewrites a SUPERSEDED door's re-run's sentence with what {@link #rerunOnTheCurrentFold} made of
   * it (qits-2065): {@code message} — what the ending that superseded it wrote — and the outcome
   * after it. Written last on purpose: the row had to be SUPERSEDED before the exclusive open ran,
   * and only that open knows the outcome.
   */
  private void recordRerun(MtBump row, String message, Rerun rerun, String movedTo) {
    store.bumpMessage(row.id, message + "; " + rerun.clause(movedTo));
  }

  /**
   * Why a door's re-run of a DERIVED kind waits at its fold (qits-1726), or null when it may go: a
   * SOURCE kind's run there is still REQUESTED or RUNNING, or it COMMITTED there — its commit is the
   * next fold, and what is built from this one is built without it.
   *
   * <p>Narrower than the settle's gate ({@link #sourcesNotFresh(List, Map, String, String)}) on
   * purpose: a SOURCE kind with no row at the fold — a fold no settle has stored yet, or one whose
   * plan was undecided — does not hold a press, which somebody made on the fold the door just read.
   * Only a SOURCE run in flight does, and that is read off the rows alone, without the git host.
   */
  private String sourcesInFlight(MtBump row) {
    List<String> behind = new ArrayList<>();
    for (ReleaseRequestAutomation kind : kinds()) {
      if (kind.stage() == Stage.DERIVED) {
        continue;
      }
      AutomationState state = foldState(row.releaseRequestId, kind.kind(), row.foldSha);
      if (state == AutomationState.REQUESTED
          || state == AutomationState.RUNNING
          || state == AutomationState.COMMITTED) {
        behind.add(kind.label().toLowerCase(java.util.Locale.ROOT) + " " + state);
      }
    }
    return behind.isEmpty()
        ? null
        : "waiting for the source automations to be fresh at this fold: " + String.join(", ", behind);
  }

  /**
   * <b>A fold's settle offers the request's held re-runs again</b> (qits-1726): every door row still
   * REQUESTED, when the SOURCE kinds are FRESH at this fold or the row waits on another fold. A
   * SOURCE commit's re-fold ends no run here — its bump is carried or planned FRESH by the settle
   * itself — so without this a re-run held behind it would wait for the next sweep. Queued on the
   * worker, where every dispatch runs, after the settle's own; each row is read again there.
   *
   * @param active the request's REQUESTED and RUNNING rows, as the settle read them
   */
  private void reofferHeldReruns(
      String requestId, List<MtBump> active, String foldSha, String hold) {
    List<UUID> held =
        active.stream()
            .filter(row -> door(row) && BumpStatus.REQUESTED.name().equals(row.status))
            .filter(row -> hold == null || !foldSha.equals(row.foldSha))
            .map(row -> row.id)
            .toList();
    if (!held.isEmpty()) {
      queue.submit(
          "re-offer the held re-runs of " + requestId,
          () -> held.forEach(id -> store.bump(id).ifPresent(this::dispatch)));
    }
  }

  // --- dispatch -----------------------------------------------------------------------------------

  /**
   * Queues one row's dispatch on the worker, straight off the open that just checked its request —
   * {@code start()}/{@code trigger()}, right before this is called.
   */
  private void queueDispatch(UUID id) {
    queue.submit("automation " + id, () -> store.bump(id).ifPresent(row -> dispatch(row, true)));
  }

  /** Sends one automation row to qits-ci, or leaves it waiting. */
  public void dispatch(UUID id) {
    store.bump(id).ifPresent(this::dispatch);
  }

  /**
   * Sends one automation row to qits-ci — or leaves it REQUESTED, which is waiting: behind a run of
   * the same branch, behind the estate-wide cap, or while bumping is switched off. The sweep asks
   * again, and so does every ending.
   */
  public void dispatch(MtBump row) {
    dispatch(row, false);
  }

  /**
   * @param justOpened whether this is the immediate dispatch off {@code queueDispatch}, straight
   *     after {@code start()}/{@code trigger()} asked the request — so it skips asking again
   */
  private void dispatch(MtBump row, boolean justOpened) {
    if (!BumpStatus.REQUESTED.name().equals(row.status)
        || !BumpMode.AUTOMATION.name().equals(row.mode)) {
      return;
    }
    if (!config.bumpEnabled()) {
      return;
    }
    if (row.dispatchRetryAt != null && Instant.now().isBefore(row.dispatchRetryAt)) {
      // The last send failed for a reason that can go away; wait out the backoff (qits-1183).
      return;
    }
    if (registeredKind(row.automationKind).filter(found -> !found.enabled()).isPresent()) {
      // Switched off after the row was opened: it ends FRESH rather than FAILED, so it holds
      // nothing.
      store.bumpFinished(
          row.id,
          BumpStatus.NOTHING_TO_DO,
          null,
          "the " + row.automationKind + " automation is switched off; nothing was run",
          Instant.now());
      return;
    }
    ReleaseRequestAutomation kind = kind(row.automationKind).orElse(null);

    // A DOOR'S RE-RUN RUNS ON THE REQUEST'S CURRENT FOLD, AND IN STAGE ORDER (qits-1726). Both asked
    // before its plan is read, since a plan read on a fold the run will not be sent on is wasted.
    ReleaseRequestClient.ReleaseState asked = null;
    if (kind != null && door(row)) {
      if (!justOpened) {
        asked = requestState(row, store.repository(row.repository));
        if (asked != null
            && asked.readable()
            && asked.open()
            && asked.mergedSha() != null
            && !asked.mergedSha().equals(row.foldSha)) {
          // A fold nobody will release: the core would refuse it red before it started. The row is
          // superseded and the door's own route opens it again on the fold the request is at — once
          // it is SUPERSEDED, since the exclusive open would refuse it while it is still active —
          // and its sentence then says which row that is, or why there is none (qits-2065).
          String message =
              "superseded before it ran: release request " + requestName(row) + " moved on to fold "
                  + abbreviate(asked.mergedSha());
          store.bumpFinished(row.id, BumpStatus.SUPERSEDED, null, message, Instant.now());
          recordRerun(
              row, message, rerunOnTheCurrentFold(row, "it waited on fold " + abbreviate(row.foldSha)),
              asked.mergedSha());
          return;
        }
      }
      if (kind.stage() == Stage.DERIVED) {
        String behind = sourcesInFlight(row);
        if (behind != null) {
          // Opened at once — the press answers its id, a second press meets the 409 — but not sent
          // while what it is built from is still being written. The ending of that SOURCE run, and
          // the settle of the fold it makes, offer it again (dispatchWaiting, reofferHeldReruns).
          if (!behind.equals(row.message)) {
            store.bumpFinished(row.id, BumpStatus.REQUESTED, null, behind, Instant.now());
          }
          LOG.debugf("The %s re-run %s waits: %s", row.automationKind, row.id, behind);
          return;
        }
      }
    }

    // A RE-RUN IS PLANNED HERE, before anything else is asked (qits-1687): the door opened it with
    // no plan so as to answer inside qits-projects' budget, and a FRESH plan of a kind whose plan is
    // its change list must end it rather than wait for a CI lease. Every dispatch runs on the one
    // worker, so the sweep and this row's own queued dispatch never plan it twice at once.
    if (kind != null && planPending(row)) {
      Optional<MtBump> planned = planned(row, kind);
      if (planned.isEmpty()) {
        return;
      }
      row = planned.get();
    }

    // CARRY-OVER, ASKED AGAIN. The trigger asked it too, but the fold this one was opened behind may
    // have had no outcome yet: an own-branch run joins and only then records COMMITTED, and the
    // re-fold its join causes can be posted in between. Asked here, that race costs no CI run.
    if (BumpTrigger.FOLD.name().equals(row.trigger)
        && Boolean.TRUE.equals(row.automationOnly)
        && row.previousFoldSha != null) {
      AutomationState before =
          foldState(row.releaseRequestId, row.automationKind, row.previousFoldSha);
      if (before != null && before.carries()) {
        store.bumpFinished(
            row.id,
            BumpStatus.NOTHING_TO_DO,
            null,
            carried(row.previousFoldSha, before),
            Instant.now());
        return;
      }
    }
    if (store.runningAutomation(row.repository, row.automationKind, row.branch).isPresent()) {
      return;
    }
    // A FREE CI LEASE, READ (qits-3233) — not a constant. Unreadable is no room.
    CiRoom.Reading room = room();
    if (freeLeases(room) <= 0) {
      // SAY WHY IT WAITS (qits-2226): a row with no lease is otherwise REQUESTED with no run and
      // no sentence, for as long as the room stays full. Written only when the sentence changed, as
      // the HELD recut's sentence is, so the sweep's offer every poll-interval writes nothing new.
      String waits = waitsForASlot(room);
      if (!waits.equals(row.message) && store.bumpWaits(row.id, waits)) {
        LOG.infof("The %s automation %s of %s %s", row.automationKind, row.id, row.repository,
            waits);
      } else {
        LOG.debugf("The automation %s waits: no free CI lease", row.id);
      }
      return;
    }
    Optional<MtRepository> repository = store.repository(row.repository);
    if (repository.isEmpty()) {
      store.bumpFinished(
          row.id, BumpStatus.FAILED, null, "the repository left the inventory", Instant.now());
      return;
    }
    // THE REQUEST, ASKED AGAIN BEFORE THE RUN (qits-1578) — unless this dispatch is justOpened.
    // start()/trigger() just asked whether it was open, so asking again here would cost that same
    // read twice for nothing; only a row left REQUESTED past that moment — waiting for a lease,
    // behind a run of its branch — can go stale, and a request that released meanwhile has no fold branch any
    // more, so a run sent onto it fails on exactly that. Every later offer re-asks, and costs no CI
    // run for it. An answer that cannot be read sends the row as before.
    if (!justOpened) {
      // A door's re-run already asked above (qits-1726); one read serves both questions.
      ReleaseRequestClient.ReleaseState request =
          asked != null
              ? (asked.readable() && !asked.open() ? asked : null)
              : closedRequest(row, repository);
      if (request != null) {
        store.bumpFinished(
            row.id,
            BumpStatus.SUPERSEDED,
            null,
            "superseded: release request " + requestName(row) + " is " + request.state()
                + " and takes no commit; nothing was run",
            Instant.now());
        owedAReoffer(row);
        LOG.infof(
            "The %s automation %s of %s was superseded before its run: release request %s is %s",
            row.automationKind, row.id, row.repository, requestName(row), request.state());
        return;
      }
    }
    if (target(row, kind) == Target.OWN_BRANCH) {
      dispatchOwnBranch(row, kind, repository.get());
    } else {
      dispatchSourceBranch(row, kind, repository.get());
    }
  }

  /**
   * An own-branch run on qits-ci's shared core. The branch head is read first: nothing else writes
   * {@code maintenance/automations/<kind>/<request>}, so the ending can tell a run that pushed from
   * one that found nothing to write.
   *
   * <p><b>A head that could not be read sends nothing</b> (qits-206). Stored as "no branch" it would
   * be a start the ending compares against: the branch already at X, a run that wrote nothing, and
   * an after-head of X read as a push — COMMITTED and joined for a commit the run never made. The
   * row stays REQUESTED, as it does on an unreadable docs store, and the bump sweep or the next
   * ending sends it again. A branch the git host says does not exist is a fact, and starts at null.
   */
  private void dispatchOwnBranch(
      MtBump row, ReleaseRequestAutomation kind, MtRepository repository) {
    if (kind == null) {
      fail(row, "no automation of kind " + row.automationKind + " is registered in this build");
      return;
    }
    if (row.releaseRequestId == null || row.foldSha == null) {
      fail(row, "an own-branch automation runs on a release request's fold, and this row names none");
      return;
    }
    if (!CiClient.AUTOMATION_EVENT_NAME.equals(kind.pipeline())) {
      fail(row, kind.kind() + " names the pipeline " + kind.pipeline()
          + ", which does not write a branch of its own");
      return;
    }
    String baseRef = foldRef(row.releaseRequestId, row.foldRef);
    List<String> problems = BumpPayload.problems(row.automationKind, row.branch, baseRef, List.of());
    if (!problems.isEmpty()) {
      fail(row, String.join("; ", problems));
      return;
    }
    // A PLAN'S CHANGES ARE BUMP COMMITS TOO (qits-893): the dependency bump's are proved against
    // the docs store exactly as a source-branch run's are, BEFORE the branch head is read or
    // anything is sent — a missing changelog FAILS the row, an unreadable store leaves it REQUESTED.
    List<Change> changes = BumpService.changes(row);
    Map<Change, ChangelogRange> changelogs = Map.of();
    if (!changes.isEmpty()) {
      Optional<Map<Change, ChangelogRange>> resolved = changelogs(row, changes);
      if (resolved.isEmpty()) {
        return;
      }
      changelogs = resolved.get();
    }
    TreeLookup start = headOf(repository, row.branch);
    if (start.status() == FileLookup.Status.UNREACHABLE) {
      store.bumpFinished(
          row.id,
          BumpStatus.REQUESTED,
          null,
          HEAD_UNREADABLE + " before the run (" + start.message()
              + "); the automation will be sent again",
          Instant.now());
      LOG.infof("The automation %s waits: the head of %s could not be read: %s", row.id,
          row.branch, start.message());
      return;
    }
    String startHead = start.found() ? start.headSha() : null;
    Recut recut = startHead == null ? Recut.KEPT : recut(row, repository, startHead);
    if (recut == Recut.HELD) {
      // A JOINED HEAD THE FOLD LACKS IS NOT SENT (qits-1839). qits-projects deferred the re-fold
      // its push asked for while a fold was in flight (qits-1570), so the request stands on a fold
      // without the branch's tip, and the core's plain push from that fold is refused — the row
      // ends FAILED for a commit the request is about to fold. Nothing is written but the
      // sentence: no start head, no run, so the row is exactly as re-offerable as it was. The
      // sweep offers it again every poll-interval; a door's row is superseded and opened again
      // once the request moves to a new fold (qits-1726), a FOLD row is superseded by the newer
      // fold's own, and a request that closes ends it (qits-1578).
      String held =
          "waits for release request " + requestName(row) + " to re-fold: its fold "
              + abbreviate(row.foldSha) + " lacks " + abbreviate(startHead) + " of " + row.branch;
      if (!held.equals(row.message)) {
        store.bumpFinished(row.id, BumpStatus.REQUESTED, null, held, Instant.now());
        LOG.infof("The %s automation %s of %s %s", row.automationKind, row.id, row.repository,
            held);
      }
      return;
    }
    if (recut == Recut.RECUT) {
      startHead = null;
    }
    store.bumpStartHead(row.id, startHead);
    AutomationSubject subject =
        subject(
            repository, row.releaseRequestId, row.foldSha, List.of(), row.workItem, baseRef,
            row.releaseRequestQualifiedId);
    // A PLAN THAT NAMED ITS FILES STAGES THOSE AND NOTHING ELSE (qits-1133): the dependency bump's
    // `commitPaths` are the manifests its changes touch, frozen on the row at the plan, and they
    // replace the kind's whole pathspec list. A plan's `changes` ride beside them in the
    // MaintenanceBump entry shape — the same records, and the same `changelog` field on each one
    // that has a range, serialized by the same CiClient code the bump pipeline is sent.
    Map<String, Object> extras = new LinkedHashMap<>(extras(row));
    Object planned = extras.remove(DependencyBumpAutomation.COMMIT_PATHS);
    // The kind's own paths are read from the fold only when the plan named none (qits-1258): a
    // planned list replaces them, so reading them anyway would be a git-host call for nothing.
    List<String> commitPaths =
        planned instanceof List<?> list && !list.isEmpty()
            ? list.stream().map(String::valueOf).toList()
            : committablePaths(kind, subject);
    if (!changes.isEmpty()) {
      extras.put("changes", CiClient.changes(changes, changelogs));
    }
    if (!stillRequested(row)) {
      return;
    }
    CiClient.TriggerResult result =
        ci.triggerAutomation(
            row.id.toString(),
            row.automationKind,
            row.repository,
            row.releaseRequestId,
            row.foldSha,
            baseRef,
            row.branch,
            commitPaths,
            row.workItem,
            extras);
    dispatched(row, result);
  }

  /**
   * What {@link #recut} made of an own branch's head against the row's fold (qits-1764, qits-1839).
   */
  private enum Recut {
    /**
     * The head stays the start and the run is sent: the fold contains it, either read went
     * unanswered, or the git host refused the delete.
     */
    KEPT,
    /** The branch was deleted, and the run starts it afresh on the fold. */
    RECUT,
    /**
     * The fold lacks the head and the request still joins the branch: the row is held REQUESTED,
     * nothing is sent, until the request re-folds or closes.
     */
    HELD
  }

  /**
   * <b>A stale own branch is recut, not fast-forwarded</b> (qits-1764) — <b>and a joined one is
   * held</b> (qits-1839): what to do with the branch at {@code head} before a run on {@code
   * row.foldSha}.
   *
   * <p>The core commits onto the fold and pushes plainly, never forced, so a branch whose tip does
   * not descend from the fold refuses that push ("the fold no longer contains it"). That is the
   * branch qits-projects left behind when it DROPPED it from the request — a person's source was
   * moved out, the request refolded from main and the sources that remain, and the old tip still
   * stands on the fold that carried the moved-out source. Nothing of it reaches the request any
   * more, so deleting it loses nothing: {@link Recut#RECUT}.
   *
   * <p><b>Only on two facts, both read</b>: the fold does not contain the head, and the request no
   * longer names the branch as a source. A branch still joined is never touched — a run sent just
   * before its join's refold would otherwise throw away the commit the request is folding.
   *
   * <p><b>A JOINED HEAD THE FOLD LACKS IS {@link Recut#HELD}, NOT SENT</b> (qits-1839). It is the
   * branch whose push qits-projects has not folded yet: the re-fold it asked for was deferred while
   * another fold was in flight (qits-1570), so the request's {@code mergedSha} stands on a fold
   * without the tip. A run sent there could only end in the refused push — measured live on
   * qits-qits-rr-292, an upstream re-plan opened at that fold and FAILED on exactly that. Held, the
   * row waits for the re-fold, which supersedes it.
   *
   * <p>Either answer unreadable, or a delete the git host refuses, keeps today's behaviour, {@link
   * Recut#KEPT}: the head stays the start, and the worst that can happen is the refused push this
   * used to end in. Holding on an unread answer instead would strand the row on every hiccup of
   * either peer. The containment read comes first, so the ordinary own branch — inside its own
   * fold — costs no request read.
   */
  private Recut recut(MtBump row, MtRepository repository, String head) {
    if (repository.catalogId == null || repository.catalogId.isBlank()) {
      return Recut.KEPT;
    }
    GitHostReader.Containment contained = gitHost.contains(repository.catalogId, head, row.foldSha);
    if (!contained.readable() || contained.contains()) {
      return Recut.KEPT;
    }
    ReleaseRequestClient.ReleaseState request =
        releases.state(repository.catalogId, row.releaseRequestId);
    if (!request.readable()) {
      return Recut.KEPT;
    }
    if (request.branches().contains(row.branch)) {
      return Recut.HELD;
    }
    GitHostRefs.Deletion deletion =
        refs.delete(repository.catalogId, repository.project, repository.name, row.branch);
    if (deletion.outcome() == GitHostRefs.Deleted.FAILED) {
      LOG.warnf("The automation %s keeps the stale head %s of %s: %s", row.id, abbreviate(head),
          row.branch, deletion.message());
      return Recut.KEPT;
    }
    LOG.infof(
        "Recutting %s for release request %s: its head %s is not in fold %s and the request no"
            + " longer joins it",
        row.branch, requestName(row), abbreviate(head), abbreviate(row.foldSha));
    return Recut.RECUT;
  }

  /**
   * A run that writes one of the request's own branches, in place, through the bump pipeline — the
   * payload the TARGETED mode sent, unchanged, so {@code maintenance-bump.yml} and the commit
   * subject it prints ({@code bump(targeted): N dependencies}) are what they were.
   */
  private void dispatchSourceBranch(
      MtBump row, ReleaseRequestAutomation kind, MtRepository repository) {
    List<Change> changes = BumpService.changes(row);
    if (changes.isEmpty()) {
      // Nothing to write, and no run is started for it: the honest ending of an empty list, and the
      // one a plan never asks for — it answers FRESH instead.
      store.bumpFinished(
          row.id,
          BumpStatus.NOTHING_TO_DO,
          null,
          "the bump named no changes to write onto " + row.branch,
          Instant.now());
      return;
    }
    // A kind that writes its own branch now (estate pins, qits-1258) still owns the source-branch
    // rows it opened before: those were planned for the bump pipeline and are sent to it.
    String pipeline =
        kind == null || kind.target() == Target.OWN_BRANCH ? CiClient.EVENT_NAME : kind.pipeline();
    if (!CiClient.EVENT_NAME.equals(pipeline)) {
      fail(row, row.automationKind + " names the pipeline " + pipeline
          + ", which does not write a request's own branches");
      return;
    }
    String baseRef = baseRef(repository);
    List<String> problems =
        BumpPayload.problems(EstatePinsAutomation.TARGETED_GROUP, row.branch, baseRef, changes);
    if (!problems.isEmpty()) {
      fail(row, String.join("; ", problems));
      return;
    }
    Optional<Map<Change, ChangelogRange>> changelogs = changelogs(row, changes);
    if (changelogs.isEmpty()) {
      return;
    }
    Map<String, String> extra = new LinkedHashMap<>();
    extra.put("kind", row.automationKind);
    if (row.releaseRequestId != null) {
      extra.put("requestId", row.releaseRequestId);
    }
    if (row.foldSha != null) {
      extra.put("foldSha", row.foldSha);
    }
    if (!stillRequested(row)) {
      return;
    }
    CiClient.TriggerResult result =
        ci.trigger(
            row.id.toString(),
            row.repository,
            EstatePinsAutomation.TARGETED_GROUP,
            row.branch,
            baseRef,
            changes,
            extra,
            changelogs.get());
    dispatched(row, result);
  }

  /**
   * THE CHANGELOGS, as a group bump proves them (qits-893), for either target's changes: the ranges
   * when every one resolved and is valid; otherwise empty, with the row already ended or left
   * waiting. In this order:
   *
   * <ol>
   *   <li>a missing changelog (or a range {@link BumpPayload#changelogProblems} refuses) FAILS it
   *       with the problems joined "; ";
   *   <li>a changelog still being published — its release RELEASED, its publish run not ended
   *       (qits-1235) — leaves it REQUESTED with {@link BumpService#changelogsPending}, and records
   *       when that was first found. The sweep sends it again every poll-interval and the range is
   *       recomputed then. Once {@code qits.maintenance.bump.changelog-wait} has passed since the
   *       first such answer, the pending releases are the missing-changelog sentence after all, and
   *       the row FAILS;
   *   <li>an unreadable docs store leaves it REQUESTED with {@link
   *       BumpService#CHANGELOGS_UNREADABLE} for the sweep to send again.
   * </ol>
   *
   * <p>The same answers a refused payload and a 503 get, and nothing is triggered by any of them.
   * No event wakes a waiting row: the changelog is stored by the publish run, and the sweep is what
   * asks again.
   */
  private Optional<Map<Change, ChangelogRange>> changelogs(MtBump row, List<Change> changes) {
    ChangelogRanges.Result resolved = changelogRanges.resolve(changes);
    List<String> problems = new ArrayList<>(resolved.problems());
    problems.addAll(BumpPayload.changelogProblems(resolved.ranges()));
    Instant now = Instant.now();
    if (problems.isEmpty() && !resolved.pending().isEmpty()) {
      Instant since = row.changelogPendingSince == null ? now : row.changelogPendingSince;
      if (Duration.between(since, now).compareTo(config.bumpChangelogWait()) <= 0) {
        String message = BumpService.changelogsPending(resolved.pending());
        store.bumpChangelogPending(row.id, since, message);
        LOG.infof("The automation %s waits: %s", row.id, message);
        return Optional.empty();
      }
      // A publish run that has not ended in all this time is one that broke.
      resolved.pending().forEach(pending -> problems.add(pending.problem()));
    }
    if (!problems.isEmpty()) {
      fail(row, String.join("; ", problems));
      LOG.warnf("The automation %s was not sent: %s", row.id, problems);
      return Optional.empty();
    }
    if (resolved.transientFailure()) {
      store.bumpFinished(
          row.id, BumpStatus.REQUESTED, null, BumpService.CHANGELOGS_UNREADABLE, now);
      return Optional.empty();
    }
    // What each pin moved and where it came from (qits-2994), recorded once everything above has
    // decided — it never throws and decides nothing, so the bump goes on whatever it records.
    provenance.record(row, changes, resolved.ranges());
    return Optional.of(resolved.ranges());
  }

  /**
   * The CI room for this dispatch (qits-3233). Inside a {@link #dispatchWaiting} sweep it is read
   * once, by the first row that gets this far; outside one it is read fresh. A read that fails logs
   * a WARN — once per read, so once per sweep — and counts as no room.
   */
  private CiRoom.Reading room() {
    SweepRoom sweep = sweepRoom.get();
    if (sweep != null && sweep.reading != null) {
      return sweep.reading;
    }
    CiRoom.Reading reading = ciRoom.read();
    if (!reading.readable()) {
      LOG.warnf("The CI room could not be read (%s); no automation run is started until it can be",
          reading.error());
    }
    if (sweep != null) {
      sweep.reading = reading;
      sweep.free = reading.free(0);
    }
    return reading;
  }

  /**
   * The leases free for an automation run: qits-system's free CI leases minus qits-ci's queue, and
   * within a sweep less the runs it already sent. Our own waiting rows are not subtracted: they are
   * the very queue this hands the room to. The bump dispatcher subtracts them instead.
   */
  private int freeLeases(CiRoom.Reading room) {
    SweepRoom sweep = sweepRoom.get();
    return sweep != null && sweep.reading == room ? sweep.free : room.free(0);
  }

  /**
   * The sentence of a row waiting for a free CI lease: what the room read, then the automation runs
   * that hold leases, by repository, kind and run — "not yet sent" for one RUNNING with no run
   * recorded.
   */
  private String waitsForASlot(CiRoom.Reading room) {
    String why =
        !room.readable()
            ? "the CI room could not be read (" + room.error() + ")"
            : room.capacity() == 0
                ? "no connected, unquarantined target can host a CI run"
                : room.poolFree() + " free of " + room.capacity() + ", " + room.ciQueued()
                    + " queued in qits-ci";
    List<MtBump> holders = store.runningAutomations();
    return WAITS_FOR_A_SLOT + why + "; " + holders.size() + " automation run(s) running"
        + (holders.isEmpty()
            ? ""
            : ": "
                + String.join(
                    ", ",
                    holders.stream()
                        .map(held -> held.repository + " " + held.automationKind + " (run "
                            + (held.ciRunId == null ? "not yet sent" : held.ciRunId) + ")")
                        .toList()));
  }

  /**
   * Whether the row is still REQUESTED, read again right before it is sent (qits-2226): the re-run
   * door supersedes a row that was never sent, and may do so while the worker is getting it ready.
   */
  private boolean stillRequested(MtBump row) {
    boolean requested =
        store.bump(row.id).map(read -> BumpStatus.REQUESTED.name().equals(read.status)).orElse(false);
    if (!requested) {
      LOG.infof("The %s automation %s of %s ended before it was sent; nothing is sent",
          row.automationKind, row.id, row.repository);
    }
    return requested;
  }

  /** What qits-ci said to a trigger, onto the row — the three answers every bump reads alike. */
  private void dispatched(MtBump row, CiClient.TriggerResult result) {
    switch (result.outcome()) {
      case ACCEPTED -> {
        String waited =
            row.message != null && row.message.startsWith(WAITS_FOR_A_SLOT) ? row.message : null;
        if (!store.bumpDispatched(row.id, result.eventId(), result.runIds(), waited)) {
          LOG.warnf(
              "qits-ci accepted the %s automation %s of %s as run(s) %s, but the row ended while"
                  + " it was sent; it stays ended",
              row.automationKind, row.id, row.repository, result.runIds());
          return;
        }
        LOG.infof(
            "qits-ci accepted the %s automation %s of %s as run(s) %s",
            row.automationKind, row.id, row.repository, result.runIds());
        // The sweep's room no longer has this lease free; the next read sees it queued in qits-ci.
        SweepRoom sweep = sweepRoom.get();
        if (sweep != null && sweep.reading != null) {
          sweep.free -= Math.max(1, result.runIds().size());
        }
      }
      case RETRY ->
          // Still REQUESTED, same event id next time. The sweep sends it again.
          store.bumpFinished(row.id, BumpStatus.REQUESTED, null, result.message(), Instant.now());
      case TRANSIENT -> deferOrFail(row, result.message());
      case FAILED -> {
        fail(row, result.message());
        LOG.warnf("The automation %s failed at the trigger: %s", row.id, result.message());
      }
    }
  }

  /**
   * A send that failed for a reason that can go away (qits-1183): qits-ci not reachable, a 5xx, or
   * no run recorded. The row stays REQUESTED and the sweep sends it again after a wait that doubles
   * each time. When the configured number of sends is spent, it ends FAILED and says how many.
   */
  private void deferOrFail(MtBump row, String message) {
    int attempts = (row.dispatchAttempts == null ? 0 : row.dispatchAttempts) + 1;
    int allowed = config.bumpDispatchRetryAttempts();
    if (attempts >= allowed) {
      fail(row, message + ". qits-ci was asked " + attempts + " times and started no run, so the"
          + " automation ends FAILED");
      LOG.warnf("The automation %s failed at the trigger after %d attempts: %s", row.id, attempts,
          message);
      return;
    }
    Duration wait = config.bumpDispatchRetryBackoff().multipliedBy(1L << Math.min(attempts - 1, 20));
    store.bumpDispatchDeferred(
        row.id,
        attempts,
        Instant.now().plus(wait),
        message + "; attempt " + attempts + " of " + allowed + ", sending again in "
            + wait.toSeconds() + "s");
    LOG.infof("The automation %s is sent again in %ss (attempt %d of %d): %s", row.id,
        wait.toSeconds(), attempts, allowed, message);
  }

  /** Every waiting row, offered a dispatch — what an ending does, so the newest fold goes next. */
  public void dispatchWaiting() {
    // One room read for the whole sweep, counted down per accepted run (qits-3233). A nested sweep
    // keeps the outer one's room.
    boolean outer = sweepRoom.get() == null;
    if (outer) {
      sweepRoom.set(new SweepRoom());
    }
    try {
      for (MtBump row : store.waitingAutomations()) {
        dispatch(row);
      }
    } finally {
      if (outer) {
        sweepRoom.remove();
      }
    }
  }

  // --- the ending ---------------------------------------------------------------------------------

  /**
   * The verdict, once every run is terminal: what the TARGET says a green run means — against the
   * run's own fold, whether or not the request has moved on (see the class javadoc), unless the fold
   * is gone (qits-1850, {@code foldGone}) — and for a red one SUPERSEDED when the fold moved on,
   * FAILED when it did not.
   *
   * <p>A red run says why (qits-1116): the failing step, its exit code and the first line of its
   * excerpt go into the sentence, and the whole failure onto the row's own columns, where {@code
   * GET /bumps/{id}} and the automations answer read it. A null failure — a run whose steps named
   * none — keeps the sentence it always had.
   */
  public void finish(MtBump row, boolean passed, String ciRunStatus, CiClient.Failure failure) {
    ReleaseRequestAutomation kind = registeredKind(row.automationKind).orElse(null);
    Target target = target(row, kind);
    Optional<MtRepository> repository = store.repository(row.repository);
    Instant now = Instant.now();
    String label = kind == null ? row.automationKind : kind.label();

    Supersession superseded = passed ? null : superseded(row, repository, ciRunStatus);
    if (superseded != null) {
      store.bumpFinished(row.id, BumpStatus.SUPERSEDED, ciRunStatus, superseded.message(), now);
      if (superseded.closed()) {
        owedAReoffer(row);
      }
      LOG.infof("The %s automation %s was %s", row.automationKind, row.id, superseded.message());
      if (!superseded.closed() && door(row)) {
        // SOMEBODY ASKED FOR THIS RUN, and the fold it ran on is gone (qits-1726). A FOLD row is
        // asked for again by the next fold's settle; a door's is not — a kind QA checks is only
        // DEFERRED there, which qits-projects counts as fresh — so the ask is carried onto the fold
        // the request is at now, through the door's own route. A closed request takes none.
        Rerun rerun =
            rerunOnTheCurrentFold(row, "its run on fold " + abbreviate(row.foldSha) + " ended "
                + ciRunStatus);
        recordRerun(row, superseded.message(), rerun, superseded.movedTo());
      }
    } else if (!passed) {
      store.bumpFailed(
          row.id,
          ciRunStatus,
          failedMessage(target == Target.OWN_BRANCH ? label : null, ciRunStatus, failure),
          failure,
          now);
      LOG.warnf("The %s automation %s of %s ended %s", row.automationKind, row.id, row.repository,
          ciRunStatus);
    } else if (target == Target.OWN_BRANCH) {
      finishOwnBranch(row, label, repository, ciRunStatus, now);
    } else {
      finishSourceBranch(row, repository, ciRunStatus, now);
    }
    // An ending frees a CI lease, and the newest waiting fold of this request may be behind it. A
    // green own-branch run whose head could not be read did not end (qits-206) and frees nothing —
    // it is still RUNNING, so it still holds its branch — and the dispatch
    // this asks for then declines exactly as it would have before the run went green.
    queue.submit("dispatch the waiting automations", this::dispatchWaiting);
  }

  /**
   * The sentence of a red run: {@code the <label> run ended FAILED at step 0 (exit 1): <line>} on
   * an own-branch kind, {@code the ci run ended FAILED at step 0 (exit 1): <line>} on a source-branch
   * one. With no failure it is exactly the sentence before qits-1116.
   *
   * @param label the kind's label on an own-branch kind, null on a source-branch one
   */
  static String failedMessage(String label, String ciRunStatus, CiClient.Failure failure) {
    String run = label == null ? "the ci run" : "the " + label.toLowerCase() + " run";
    if (failure == null) {
      return label == null
          ? run + " ended " + ciRunStatus
          : run + " ended " + ciRunStatus + "; its step log says why";
    }
    StringBuilder message =
        new StringBuilder(run).append(" ended ").append(ciRunStatus)
            .append(" at step ").append(failure.stepIndex());
    if (failure.exitCode() != null) {
      message.append(" (exit ").append(failure.exitCode()).append(')');
    }
    String line = failure.firstLine();
    if (line != null) {
      message.append(": ").append(line);
    }
    return message.toString();
  }

  /**
   * A green own-branch run: unmoved is FRESH (NOTHING_TO_DO), moved is joined to the request. A join
   * qits-projects refuses fails the outcome with its reason; one it did not answer leaves it
   * COMMITTED with the reason on the row — the commit is on the branch, and joining by hand adds it.
   * A moved branch is written COMMITTED before the join is sent, never after (qits-1226).
   *
   * <p><b>An unreadable head is no verdict at all</b> (qits-206). It used to read as "did not move":
   * the git host failing the one read after a green run that DID push left the commit stranded on
   * the branch — FRESH, never joined — and, for {@code dependency-bump}, withdrew a main-only
   * request as having nothing to bump. The row stays RUNNING with {@link #HEAD_UNREADABLE} as its
   * sentence, and the poll, which only follows RUNNING rows, calls this again and reads the head
   * again — the rule it already keeps for a ci run it could not read. A branch that is GONE is a
   * fact: with no start head either, the run never created it, which is unmoved.
   */
  private void finishOwnBranch(
      MtBump row, String label, Optional<MtRepository> repository, String ciRunStatus,
      Instant now) {
    TreeLookup read = repository.map(repo -> headOf(repo, row.branch)).orElse(null);
    if (read != null && read.status() == FileLookup.Status.UNREACHABLE) {
      // Not an ending: RUNNING, the start head untouched, nothing joined and nothing withdrawn.
      store.bumpFinished(
          row.id,
          BumpStatus.RUNNING,
          ciRunStatus,
          HEAD_UNREADABLE + " after the run passed (" + read.message()
              + "); the next poll reads it again",
          now);
      LOG.infof("The %s automation %s of %s passed and the head of %s could not be read: %s",
          row.automationKind, row.id, row.repository, row.branch, read.message());
      return;
    }
    String after = read != null && read.found() ? read.headSha() : null;
    String before = row.resultSha;
    if (after == null || after.equals(before)) {
      store.bumpFinished(
          row.id,
          BumpStatus.NOTHING_TO_DO,
          ciRunStatus,
          "unchanged: the run passed and " + row.branch + " did not move, so "
              + label.toLowerCase() + " are fresh at " + abbreviate(row.foldSha),
          before,
          now);
      if (DependencyBumpAutomation.KIND.equals(row.automationKind)) {
        repository.ifPresent(repo -> withdrawIfNothingToBump(repo, row.releaseRequestId));
      }
      return;
    }
    String gone = foldGone(row, repository, after);
    if (gone != null) {
      store.bumpFinished(row.id, BumpStatus.SUPERSEDED, ciRunStatus, gone, after, now);
      LOG.infof("The %s automation %s was %s", row.automationKind, row.id, gone);
      if (door(row)) {
        // The same carry as a red run's on a fold that moved on (qits-1726): a FOLD row is asked
        // for again by the current fold's own settle — usually already waiting behind this run —
        // and a door's is opened again there through its own route.
        // Its sentence names the fold the request moved on to before the branch clause, so the
        // outcome names the new row's fold rather than pointing back with "there".
        Rerun rerun =
            rerunOnTheCurrentFold(row, "its run on fold " + abbreviate(row.foldSha) + " was replaced");
        recordRerun(row, gone, rerun, null);
      }
      return;
    }
    String tripped = breaker(row);
    if (tripped != null) {
      // Not joined: a fourth commit of a loop that is not converging is exactly what must not be
      // folded in again.
      store.bumpFinished(row.id, BumpStatus.FAILED, ciRunStatus, tripped, after, now);
      LOG.warnf("The %s automation %s: %s", row.automationKind, row.id, tripped);
      return;
    }
    String base = label.toLowerCase() + " written on " + row.branch + " at " + after;
    // COMMITTED BEFORE THE JOIN (qits-1226): the join makes qits-projects re-fold onto this commit
    // and ask for that fold's pre-run before it answers, and that pre-run reads this row. Still
    // RUNNING, it counted for nothing — the fold already carries the bump, so dependency-bump was
    // FRESH there and the request was withdrawn as having nothing to bump while carrying one. The
    // join's answer then only refines the sentence, or fails the row when it was refused.
    store.bumpFinished(
        row.id,
        BumpStatus.SUCCEEDED,
        ciRunStatus,
        base + "; joining release request " + requestName(row),
        after,
        now);
    String repoId = repository.map(repo -> repo.catalogId).orElse(null);
    ReleaseRequestClient.RequestResult joined =
        repoId == null || repoId.isBlank()
            ? new ReleaseRequestClient.RequestResult(
                ReleaseRequestClient.RequestResult.Outcome.REFUSED,
                ReleaseRequestClient.REFUSED,
                row.repository + " has no catalog id")
            // LOWEST, for every kind (qits-1133): a request's priority is the max over its named
            // branches, and an automation's branch is never what anybody is waiting for.
            : releases.join(repoId, row.releaseRequestId, row.branch, ReleaseRequestClient.LOWEST);
    store.bumpJoined(row.id, joined.outcome().name(), joined.message(), now);
    switch (joined.outcome()) {
      case REQUESTED, CONVERGED ->
          store.bumpFinished(
              row.id,
              BumpStatus.SUCCEEDED,
              ciRunStatus,
              base + ", joined to release request " + requestName(row),
              after,
              now);
      case REFUSED ->
          store.bumpFinished(
              row.id, BumpStatus.FAILED, ciRunStatus, base + "; " + joined.message(), after, now);
      case RETRY ->
          store.bumpFinished(
              row.id,
              BumpStatus.SUCCEEDED,
              ciRunStatus,
              base + "; not joined yet: " + joined.message(),
              after,
              now);
    }
    LOG.infof("The %s automation %s of %s: %s", row.automationKind, row.id, row.repository,
        joined.message());
  }

  /**
   * <b>A green own-branch push onto a fold that is GONE is not joined</b> (qits-1850): the sentence
   * the row is SUPERSEDED with, or null when it is joined as ever.
   *
   * <p>The core checks the fold only when the run starts, and its push is plain, so a run that
   * outlives a re-fold still lands its commit — on the old fold's history. When the request moved
   * on by re-folding from main without that history (a person's source moved out, the request
   * dropped its automation branches and refolded, qits-1764), joining the push brings the old fold
   * back in beside the new one: measured live on qits-projects-service-rr-427, a golden-recordings
   * push on 19cc4221 joined after the request had re-folded to 9661f022, conflicted on pom.xml with
   * the dependency bump recut there, and wedged the request.
   *
   * <p><b>The rule: the fold is gone when the request's current fold is not the run's {@code
   * foldSha} AND does not contain it.</b> A fold that merely ADVANCED — a person's push, or the
   * run's own push re-folding a branch already joined (see the class javadoc) — still contains the
   * run's fold, and the commit, made on top of that fold, stands on the request's history: joined,
   * the ordinary case. Only a fold that no longer descends from the run's has lost the history the
   * commit was made on. The containment read is the one {@link #recut} makes, and is asked only when
   * the fold differs, so the ordinary ending costs one request read and no git-host read.
   *
   * <p>The branch is deleted, through the same door and on the same condition as {@link #recut}:
   * only when the request no longer names it, so a branch still joined is never touched. Then the
   * current fold's row starts it afresh on that fold instead of being held behind a head the fold
   * lacks (qits-1839). A delete the git host refuses only logs: that row's own recut asks again.
   *
   * <p>An answer that cannot be read — the request, or the containment — says nothing, and the run
   * is joined as before; so is a request that closed, whose join qits-projects refuses itself.
   */
  private String foldGone(MtBump row, Optional<MtRepository> repository, String after) {
    if (row.releaseRequestId == null || row.foldSha == null || repository.isEmpty()) {
      return null;
    }
    MtRepository repo = repository.get();
    ReleaseRequestClient.ReleaseState state = requestState(row, repository);
    if (state == null || !state.readable() || !state.open() || state.mergedSha() == null
        || state.mergedSha().equals(row.foldSha)) {
      return null;
    }
    GitHostReader.Containment contained =
        gitHost.contains(repo.catalogId, row.foldSha, state.mergedSha());
    if (!contained.readable() || contained.contains()) {
      return null;
    }
    String deleted;
    if (state.branches().contains(row.branch)) {
      deleted = "; " + row.branch + " is still joined and is kept";
    } else {
      GitHostRefs.Deletion deletion =
          refs.delete(repo.catalogId, repo.project, repo.name, row.branch);
      if (deletion.outcome() == GitHostRefs.Deleted.FAILED) {
        LOG.warnf("The automation %s could not delete %s, whose fold is gone: %s", row.id,
            row.branch, deletion.message());
        deleted = "; " + row.branch + " could not be deleted, and is recut before the next run";
      } else {
        deleted = "; " + row.branch + " was deleted, so the next run starts it on the current fold";
      }
    }
    return "superseded: release request " + requestName(row) + " moved on to fold "
        + abbreviate(state.mergedSha()) + ", which does not contain fold " + abbreviate(row.foldSha)
        + ", before this run's push " + abbreviate(after) + " could be joined" + deleted;
  }

  /**
   * A green run onto one of the request's own branches: <b>the run's verdict, and nothing about where
   * the head happens to be.</b> The branch belongs to whoever opened the request and moves while the
   * run goes, so a before/after comparison would credit their commits to this run, or call an
   * ff-rejection somebody's rewrite. The head is read once, afterwards, for the commit it reports; an
   * unreadable one costs the sha and a sentence, never the verdict.
   */
  private void finishSourceBranch(
      MtBump row, Optional<MtRepository> repository, String ciRunStatus, Instant now) {
    String after = repository.map(repo -> branchHead(repo, row.branch)).orElse(null);
    String tripped = breaker(row);
    if (tripped != null) {
      store.bumpFinished(row.id, BumpStatus.FAILED, ciRunStatus, tripped, after, now);
      LOG.warnf("The %s automation %s: %s", row.automationKind, row.id, tripped);
      return;
    }
    int written = BumpService.changes(row).size();
    String message =
        after == null
            ? written + " dependencies on " + row.branch
                + "; the run passed and its head could not be read"
            : written + " dependencies on " + row.branch + " at " + after;
    store.bumpFinished(row.id, BumpStatus.SUCCEEDED, ciRunStatus, message, after, now);
    LOG.infof(
        "The %s automation %s wrote %d change(s) onto %s of %s; it now stands at %s",
        row.automationKind, row.id, written, row.branch, row.repository,
        after == null ? "an unreadable head" : after);
  }

  /**
   * Why a red run is SUPERSEDED rather than FAILED.
   *
   * @param message the row's sentence
   * @param closed whether it is because the request closed (qits-1578) rather than re-folded
   * @param movedTo the fold the request moved on to, or null when it closed
   */
  private record Supersession(String message, boolean closed, String movedTo) {}

  /**
   * Why a red run's verdict is about a fold nobody will release, or null when it is not — or when
   * that cannot be said: a row with no request or no fold (the targeted door's), or a qits-projects
   * that would not answer. Not being able to ask is not evidence, and the ending carries on.
   *
   * <p>Two reasons, asked off one read. <b>The request CLOSED</b> (qits-1578): RELEASED, FINALIZED,
   * WITHDRAWN or OBSOLETE takes no commit whatever its fold says — a closed request keeps its
   * {@code mergedSha}, so the fold comparison alone read such a run as FAILED, and nothing re-offered
   * the bump. <b>The fold moved on</b>: an open request re-folded before the run ended.
   */
  private Supersession superseded(
      MtBump row, Optional<MtRepository> repository, String ciRunStatus) {
    if (row.releaseRequestId == null || row.foldSha == null) {
      return null;
    }
    ReleaseRequestClient.ReleaseState state = requestState(row, repository);
    if (state == null || !state.readable()) {
      return null;
    }
    if (!state.open()) {
      return new Supersession(
          "superseded: release request " + requestName(row) + " is " + state.state()
              + " and takes no commit; this run ended " + ciRunStatus,
          true,
          null);
    }
    if (state.mergedSha() == null || state.mergedSha().equals(row.foldSha)) {
      return null;
    }
    return new Supersession(
        "superseded: release request " + requestName(row) + " moved on to fold "
            + abbreviate(state.mergedSha()) + " before this run ended " + ciRunStatus,
        false,
        state.mergedSha());
  }

  /**
   * What qits-projects says about a row's request now, or null when the row names none or its
   * repository has no catalog id to ask with. An unreadable answer comes back as itself.
   */
  private ReleaseRequestClient.ReleaseState requestState(
      MtBump row, Optional<MtRepository> repository) {
    if (row.releaseRequestId == null) {
      return null;
    }
    String repoId = repository.map(repo -> repo.catalogId).orElse(null);
    if (repoId == null || repoId.isBlank()) {
      return null;
    }
    return releases.state(repoId, row.releaseRequestId);
  }

  /**
   * The row's request when it is readable and CLOSED — no longer taking a branch — else null: no
   * request, no catalog id, an unreadable answer, or an open request.
   */
  private ReleaseRequestClient.ReleaseState closedRequest(
      MtBump row, Optional<MtRepository> repository) {
    ReleaseRequestClient.ReleaseState state = requestState(row, repository);
    return state != null && state.readable() && !state.open() ? state : null;
  }

  /**
   * A {@code dependency-bump} stranded on a closed request leaves its repository owed a prompt
   * re-offer against main (qits-1578) — see {@link StrandedBumpReoffer}, which also marks one
   * COMMITTED onto a fold that released without it (qits-2290).
   */
  private void owedAReoffer(MtBump row) {
    reoffers.owedAReoffer(row);
  }

  /**
   * THE CIRCUIT BREAKER: the sentence when this COMMITTED would be the fourth in a row for one
   * (request, kind, branch) and the folds between them changed nothing but automation output — or
   * null. Carry-over makes that unreachable in the ordinary case; this is what stops a generator
   * that keeps disagreeing with itself when carry-over could not apply.
   */
  private String breaker(MtBump row) {
    if (!Boolean.TRUE.equals(row.automationOnly) || row.releaseRequestId == null) {
      return null;
    }
    List<MtBump> history = store.automationHistory(row.releaseRequestId, row.automationKind);
    List<MtBump> earlier = new ArrayList<>();
    boolean past = false;
    for (MtBump candidate : history) {
      if (candidate.id.equals(row.id)) {
        past = true;
        continue;
      }
      if (past
          && row.branch.equals(candidate.branch)
          && !BumpStatus.SUPERSEDED.name().equals(candidate.status)) {
        earlier.add(candidate);
      }
    }
    if (earlier.size() < BREAKER_COMMITS) {
      return null;
    }
    for (int index = 0; index < BREAKER_COMMITS; index++) {
      MtBump candidate = earlier.get(index);
      if (!BumpStatus.SUCCEEDED.name().equals(candidate.status)) {
        return null;
      }
      // The first commit of the chain may follow anybody's push; the ones after it must each have
      // been folded on automation output alone, or a person's work was between them.
      if (index < BREAKER_COMMITS - 1 && !Boolean.TRUE.equals(candidate.automationOnly)) {
        return null;
      }
    }
    return NOT_CONVERGING + ": each fold since the first changed only automation output, and "
        + row.automationKind + " wrote another commit every time; re-run it or push to try again";
  }

  // --- answers ------------------------------------------------------------------------------------

  /**
   * <b>Withdraws a request the upstream hook opened, once its pre-run found nothing to bump</b>
   * (qits-1133) — and answers whether the request is withdrawn by this service. A main-only request
   * exists only to carry the bump its pre-run writes, so a {@code dependency-bump} that ended FRESH
   * with no commit anywhere in the request's history leaves it nothing to release. Any other request
   * is never touched: a person's, a group bump's, or an upstream one whose bump already joined.
   *
   * <p><b>The memo is not enough</b> (qits-1166): qits-projects folds other sources into a request
   * this service opened — a release tag on its way back to main, a person's branch. Such a request
   * carries work, so it is withdrawn only when qits-projects reports main, and this service's own
   * automation branches, as its sole sources. An unreadable answer withdraws nothing.
   */
  public boolean withdrawIfNothingToBump(MtRepository repository, String requestId) {
    if (requestId == null) {
      return false;
    }
    Optional<MtReleaseRequest> memo = store.releaseRequest(requestId);
    if (memo.isEmpty()
        || !memo.get().opened
        || !MtReleaseRequest.MAIN_ONLY.equals(memo.get().purpose)) {
      return false;
    }
    if (memo.get().withdrawnAt != null) {
      return true;
    }
    List<MtBump> history =
        store.automationHistory(requestId, DependencyBumpAutomation.KIND).stream()
            .filter(row -> !BumpStatus.SUPERSEDED.name().equals(row.status))
            .toList();
    if (history.isEmpty()
        || !BumpStatus.NOTHING_TO_DO.name().equals(history.getFirst().status)
        || MaintenanceStore.wroteABump(history)) {
      return false;
    }
    if (repository.catalogId == null || repository.catalogId.isBlank()) {
      return false;
    }
    if (!carriesOnlyMain(repository, releases.state(repository.catalogId, requestId))) {
      LOG.infof("Kept the upstream release request %s of %s: it carries more than %s", requestId,
          repository.name, repository.mainBranchOrDefault());
      return false;
    }
    String reason =
        "qits-maintenance opened this request for a dependency bump, and its pre-run found nothing"
            + " to bump at fold " + abbreviate(history.getFirst().foldSha);
    ReleaseRequestClient.RequestResult result =
        releases.withdraw(repository.catalogId, requestId, reason);
    switch (result.outcome()) {
      case REQUESTED, CONVERGED -> {
        store.requestWithdrawn(requestId, reason, Instant.now());
        LOG.infof("Withdrew the upstream release request %s of %s: %s", requestId,
            repository.name, result.message());
        return true;
      }
      default -> {
        LOG.warnf("Could not withdraw the upstream release request %s of %s: %s", requestId,
            repository.name, result.message());
        return false;
      }
    }
  }

  /**
   * Whether qits-projects reports main, plus this service's own automation branches, as the
   * request's only sources (qits-1166). Any other source — a tag, a person's branch — or an
   * unreadable answer is false.
   */
  static boolean carriesOnlyMain(
      MtRepository repository, ReleaseRequestClient.ReleaseState state) {
    if (!state.readable() || state.sources().isEmpty()) {
      return false;
    }
    String main = repository.mainBranchOrDefault();
    return state.sources().stream()
        .allMatch(source -> source.equals(main) || source.startsWith(BRANCH_PREFIX));
  }

  /**
   * Every kind with a row at this fold, plus the undecided ones, in kind order — and, for a caller
   * that accepts them (qits-1133), the waiting and the inapplicable ones.
   *
   * @param waiting DERIVED kinds held behind their SOURCE kinds, with why: WAITING to a caller that
   *     accepts it, REQUESTED to one that does not
   * @param notApplicable kinds that do not apply, with why: listed only for a caller that accepts it
   * @param deferred kinds QA checks, with why: the trigger fills it only for a caller that accepts
   *     DEFERRED, the read door from the fold's stored deferrals (qits-1920)
   * @param deferredAt when each stored deferral was made, for the read door's entries; a kind
   *     missing here is answered now
   */
  private ReleaseRequestAutomationsDto answer(
      String requestId,
      String foldSha,
      Map<String, String> unknown,
      Map<String, String> waiting,
      Map<String, String> notApplicable,
      Map<String, String> deferred,
      Map<String, Instant> deferredAt,
      Set<AutomationState> accepts,
      Set<String> resettled) {
    Map<String, List<MtBump>> byKind = new TreeMap<>();
    for (MtBump row : store.automations(requestId, foldSha)) {
      byKind.computeIfAbsent(row.automationKind, ignored -> new ArrayList<>()).add(row);
    }
    // A kind decided again on a fold the request is back on (qits-3237) is not answered by the
    // superseded rows it had there: what this ask decided — a new row, or a sentence — is its word.
    for (String kind : resettled) {
      List<MtBump> rows = byKind.get(kind);
      if (rows != null && rows.stream().allMatch(AutomationService::superseded)) {
        byKind.remove(kind);
      }
    }
    boolean listInapplicable = accepts.contains(AutomationState.NOT_APPLICABLE);
    Set<String> listed = new java.util.TreeSet<>(byKind.keySet());
    listed.addAll(unknown.keySet());
    listed.addAll(waiting.keySet());
    listed.addAll(deferred.keySet());
    if (listInapplicable) {
      listed.addAll(notApplicable.keySet());
    }
    List<AutomationDto> entries = new ArrayList<>();
    for (String kind : listed) {
      String label = registeredKind(kind).map(ReleaseRequestAutomation::label).orElse(kind);
      List<MtBump> rows = byKind.get(kind);
      if (rows != null && !rows.isEmpty()) {
        entries.add(aggregate(kind, label, rows));
      } else if (unknown.containsKey(kind)) {
        entries.add(answered(kind, label, AutomationState.UNKNOWN, unknown.get(kind), null));
      } else if (deferred.containsKey(kind)) {
        // The trigger fills it only for a caller that accepts DEFERRED; the read door lists the
        // fold's stored deferrals to everyone (qits-1920). A row of the kind wins, above.
        String why = deferred.get(kind);
        entries.add(
            answered(
                kind, label, AutomationState.DEFERRED, why, why,
                deferredAt.getOrDefault(kind, Instant.now())));
      } else if (waiting.containsKey(kind)) {
        // THE OLD READER IS TOLD REQUESTED: "not run yet", which it holds the request on and asks
        // again about — exactly what WAITING asks of it. UNKNOWN would say nobody could decide,
        // which is false, and leaving the kind out would hide a gate that is holding.
        String why = waiting.get(kind);
        entries.add(
            accepts.contains(AutomationState.WAITING)
                ? answered(kind, label, AutomationState.WAITING, why, why)
                : answered(kind, label, AutomationState.REQUESTED, why, null));
      } else {
        String why = notApplicable.get(kind);
        entries.add(answered(kind, label, AutomationState.NOT_APPLICABLE, why, why));
      }
    }
    return new ReleaseRequestAutomationsDto(requestId, foldSha, List.copyOf(entries));
  }

  /** An entry with no row behind it: answered, never stored. */
  private static AutomationDto answered(
      String kind, String label, AutomationState state, String detail, String reason) {
    return answered(kind, label, state, detail, reason, Instant.now());
  }

  /** An entry with no {@code mt_bump} row behind it, as of {@code at}. */
  private static AutomationDto answered(
      String kind, String label, AutomationState state, String detail, String reason, Instant at) {
    return new AutomationDto(
        kind, label, state.name(), detail, null, List.of(), null, null, at, null, reason);
  }

  /**
   * One kind's rows at one fold, read as one outcome: the newest row per branch, and of those the
   * most telling state — FRESH only when every branch is fresh, FAILED when any is red.
   */
  private static AutomationDto aggregate(String kind, String label, List<MtBump> rows) {
    List<MtBump> current = newestPerBranch(withoutSupersededHistory(rows));
    AutomationState state = stateOf(current);
    MtBump deciding =
        current.stream()
            .filter(row -> AutomationState.of(row.status) == state)
            .max(Comparator.comparing(row -> row.startedAt))
            .orElse(current.get(current.size() - 1));
    List<String> runIds = new ArrayList<>();
    Instant updated = null;
    for (MtBump row : current) {
      for (String id : runIds(row)) {
        if (!runIds.contains(id)) {
          runIds.add(id);
        }
      }
      Instant at = row.finishedAt != null ? row.finishedAt : row.startedAt;
      updated = updated == null || at.isAfter(updated) ? at : updated;
    }
    String detail =
        current.size() == 1
            ? deciding.message
            : String.join(
                "; ",
                current.stream()
                    .map(row -> row.branch + ": " + (row.message == null ? row.status : row.message))
                    .toList());
    return new AutomationDto(
        kind,
        label,
        state.name(),
        detail,
        deciding.id.toString(),
        List.copyOf(runIds),
        deciding.branch,
        state == AutomationState.COMMITTED ? deciding.resultSha : null,
        updated,
        // Why it is red, from the row that makes it red — and only then (qits-1116).
        state == AutomationState.FAILED && BumpStatus.FAILED.name().equals(deciding.status)
            ? FailureDto.of(
                deciding.failedStepIndex,
                deciding.failedStepImage,
                deciding.failedStepExit,
                deciding.failureExcerpt)
            : null,
        null);
  }

  /** The state several rows of one kind and fold read as together. */
  private static AutomationState stateOf(List<MtBump> rows) {
    Set<AutomationState> states = new LinkedHashSet<>();
    for (MtBump row : rows) {
      states.add(AutomationState.of(row.status));
    }
    for (AutomationState candidate : PRECEDENCE) {
      if (states.contains(candidate)) {
        return candidate;
      }
    }
    return AutomationState.UNKNOWN;
  }

  private static List<MtBump> newestPerBranch(List<MtBump> rows) {
    Map<String, MtBump> newest = new LinkedHashMap<>();
    for (MtBump row : rows) {
      MtBump held = newest.get(row.branch);
      if (held == null || !row.startedAt.isBefore(held.startedAt)) {
        newest.put(row.branch, row);
      }
    }
    return new ArrayList<>(newest.values());
  }

  /** The state one kind's rows read as at one fold, or null when that fold has none. */
  private AutomationState foldState(String requestId, String kind, String foldSha) {
    if (requestId == null || foldSha == null) {
      return null;
    }
    List<MtBump> rows =
        store.automations(requestId, foldSha).stream()
            .filter(row -> kind.equals(row.automationKind))
            .toList();
    return rows.isEmpty() ? null : stateOf(newestPerBranch(withoutSupersededHistory(rows)));
  }

  /**
   * <b>The rows a kind's fold is read from, without the superseded history before its newest live
   * row</b> (qits-3237): a SUPERSEDED row that had already ended when a row that is not superseded
   * was opened at the same fold says nothing about that fold any more. That is the row a fold the
   * request returned to was left holding, beside the row its return opened, and the never-sent row
   * the re-run door replaced, beside the re-run. A row superseded after the live one was opened —
   * one branch of a plan of two, ended by a fold that moved on — still counts: the fold never got
   * that branch's outcome.
   */
  static List<MtBump> withoutSupersededHistory(List<MtBump> rows) {
    Instant newestLive =
        rows.stream()
            .filter(row -> !superseded(row))
            .map(row -> row.startedAt)
            .filter(java.util.Objects::nonNull)
            .max(Comparator.naturalOrder())
            .orElse(null);
    if (newestLive == null) {
      return rows;
    }
    List<MtBump> kept =
        rows.stream()
            .filter(
                row ->
                    !superseded(row) || row.finishedAt == null || row.finishedAt.isAfter(newestLive))
            .toList();
    return kept.isEmpty() ? rows : kept;
  }

  private static boolean superseded(MtBump row) {
    return BumpStatus.SUPERSEDED.name().equals(row.status);
  }

  /** The kinds whose every row at this fold of this request is SUPERSEDED (qits-3237). */
  private Set<String> supersededOnly(String requestId, String foldSha) {
    Map<String, Boolean> onlySuperseded = new LinkedHashMap<>();
    for (MtBump row : store.automations(requestId, foldSha)) {
      onlySuperseded.merge(row.automationKind, superseded(row), Boolean::logicalAnd);
    }
    Set<String> kinds = new LinkedHashSet<>();
    onlySuperseded.forEach(
        (kind, only) -> {
          if (only) {
            kinds.add(kind);
          }
        });
    return kinds;
  }

  /**
   * Whether qits-projects says the request is open and stands on exactly this fold (qits-3237) —
   * what lets a fold's superseded rows be decided again. False when it cannot be asked: the rows'
   * answer stands then, and the next ask tries again.
   */
  private boolean backOn(MtRepository repository, String requestId, String foldSha) {
    if (repository.catalogId == null || repository.catalogId.isBlank()) {
      return false;
    }
    ReleaseRequestClient.ReleaseState state = releases.state(repository.catalogId, requestId);
    return state.readable() && state.open() && foldSha.equals(state.mergedSha());
  }

  // --- rows -----------------------------------------------------------------------------------

  /** Opens a REQUESTED row for one run of a plan. */
  private UUID open(
      ReleaseRequestAutomation kind,
      AutomationSubject subject,
      String previous,
      Boolean automationOnly,
      Plan.Run run,
      BumpTrigger trigger,
      boolean exclusive) {
    String branch = run.branch() != null ? run.branch() : kind.branchPrefix() + subject.requestId();
    UUID id =
        store.openAutomation(
            new AutomationOpening(
                subject.repository().name,
                kind.kind(),
                subject.requestId(),
                subject.foldSha(),
                previous,
                automationOnly,
                branch,
                subject.workItem(),
                config.environment(),
                trigger,
                run.changes(),
                run.extras(),
                BumpStatus.REQUESTED,
                null,
                subject.foldRef(),
                subject.qualifiedId()),
            exclusive,
            Instant.now());
    LOG.infof(
        "Opened the %s automation %s of %s for %s at %s onto %s",
        kind.kind(), id, subject.repository().name, subject.requestId(), subject.foldSha(), branch);
    return id;
  }

  /** Records an outcome no run is needed for, on the fold's trigger. */
  private void record(
      ReleaseRequestAutomation kind,
      AutomationSubject subject,
      String previous,
      Boolean automationOnly,
      BumpStatus status,
      String message) {
    store.openAutomation(
        opening(kind, subject, previous, automationOnly, BumpTrigger.FOLD, status, message),
        false,
        Instant.now());
  }

  /**
   * The re-run door's one row (qits-1687): REQUESTED, with no change list — which is what {@link
   * #planPending} reads — on the branch an outcome with no run would name, which the plan replaces
   * when it asks for a run.
   */
  private AutomationOpening unplanned(
      ReleaseRequestAutomation kind, AutomationSubject subject, BumpTrigger trigger) {
    AutomationOpening outcome =
        opening(kind, subject, null, null, trigger, BumpStatus.REQUESTED, PLANNING);
    return new AutomationOpening(
        outcome.repository(), outcome.kind(), outcome.requestId(), outcome.foldSha(),
        outcome.previousFoldSha(), outcome.automationOnly(), outcome.branch(), outcome.workItem(),
        outcome.environment(), outcome.trigger(), null, Map.of(), outcome.status(),
        outcome.message(), outcome.foldRef(), outcome.qualifiedId());
  }

  private AutomationOpening opening(
      ReleaseRequestAutomation kind,
      AutomationSubject subject,
      String previous,
      Boolean automationOnly,
      BumpTrigger trigger,
      BumpStatus status,
      String message) {
    // An outcome with no run is about the fold rather than about a branch: an own-branch kind's is
    // still its own branch, and a kind that writes the request's branches records it against the
    // fold branch, which is the one ref every such outcome shares.
    String branch =
        kind.target() == Target.OWN_BRANCH
            ? kind.branchPrefix() + subject.requestId()
            : subject.foldRef();
    return new AutomationOpening(
        subject.repository().name,
        kind.kind(),
        subject.requestId(),
        subject.foldSha(),
        previous,
        automationOnly,
        branch,
        subject.workItem(),
        config.environment(),
        trigger,
        List.of(),
        Map.of(),
        status,
        message,
        subject.foldRef(),
        subject.qualifiedId());
  }

  // --- helpers --------------------------------------------------------------------------------

  /** The subject of one request at one fold, folded onto {@code release/<requestId>}. */
  public AutomationSubject subject(
      MtRepository repository,
      String requestId,
      String foldSha,
      List<String> sourceBranches,
      String workItem) {
    return subject(
        repository, requestId, foldSha, sourceBranches, workItem, foldRef(requestId, null), null);
  }

  /** The subject of one request at one fold, folded onto {@code foldRef}. */
  public AutomationSubject subject(
      MtRepository repository,
      String requestId,
      String foldSha,
      List<String> sourceBranches,
      String workItem,
      String foldRef,
      String qualifiedId) {
    String main = baseRef(repository);
    List<String> branches = new ArrayList<>();
    if (sourceBranches != null) {
      for (String branch : sourceBranches) {
        String name = branch == null ? "" : branch.trim();
        // MAIN IS A SOURCE AND NEVER A TARGET, and an automation's own branch is output rather than
        // work: neither is somewhere a kind writes the request's changes.
        if (!name.isEmpty()
            && !name.equals(main)
            && !name.startsWith(BRANCH_PREFIX)
            && !branches.contains(name)) {
          branches.add(name);
        }
      }
    }
    return new AutomationSubject(
        repository,
        requestId,
        foldSha,
        foldRef,
        branches,
        workItem,
        new FoldReader(gitHost, repository.project, repository.name, foldSha),
        qualifiedId == null || qualifiedId.isBlank() ? null : qualifiedId.trim());
  }

  /**
   * The branch a request is folded onto and its logical id (qits-1158).
   *
   * @param foldRef never null: the backing branch, or {@code release/<uuid>}
   * @param qualifiedId null when nobody said
   */
  record RequestNames(String foldRef, String qualifiedId) {}

  /**
   * <b>Where the trigger's request is folded, and what it is called.</b> What the caller sent wins.
   * A caller that sent no backing branch (one that predates qits-1158) costs one read of the
   * request; an unreadable answer, or one that names none, leaves {@code release/<uuid>}, which is
   * where every request such a caller can name is folded.
   */
  private RequestNames names(
      MtRepository repository, String requestId, String backingBranch, String qualifiedId) {
    if (!blank(backingBranch)) {
      return new RequestNames(foldRef(requestId, backingBranch), qualifiedId);
    }
    if (blank(repository.catalogId)) {
      return new RequestNames(foldRef(requestId, null), qualifiedId);
    }
    ReleaseRequestClient.ReleaseState state = releases.state(repository.catalogId, requestId);
    return new RequestNames(
        foldRef(requestId, state.backingBranch()),
        blank(qualifiedId) ? state.qualifiedId() : qualifiedId);
  }

  /**
   * <b>The one rule for a request's fold ref</b> (qits-1158): the backing branch qits-projects
   * named, else {@code release/<uuid>} — where every request was folded before logical ids, and
   * where every older one still is.
   */
  static String foldRef(String requestId, String backingBranch) {
    return blank(backingBranch) ? FOLD_BRANCH_PREFIX + requestId : backingBranch.trim();
  }

  /** What a sentence about a row calls its request: the logical id when known, else the uuid. */
  private static String requestName(MtBump row) {
    return blank(row.releaseRequestQualifiedId) ? row.releaseRequestId : row.releaseRequestQualifiedId;
  }

  private static boolean blank(String value) {
    return value == null || value.isBlank();
  }

  /**
   * Where a row's commit lands — the kind's answer, or the BRANCH's when the two disagree.
   *
   * <p>A kind this build no longer has is read from its branch alone. So is <b>a row of a kind that
   * has since moved to a branch of its own</b> (qits-1258): {@code estate-pins} answered
   * SOURCE_BRANCHES until then, and a release that changes the kind's answer may find its rows still
   * REQUESTED or RUNNING on a request's source branch. Such a row was planned, and must be sent and
   * ended, as what it is — its branch is not an automation's own, so it is a source-branch row,
   * whatever the kind says now.
   */
  static Target target(MtBump row, ReleaseRequestAutomation kind) {
    boolean ownShaped =
        row.branch != null
            && (row.branch.startsWith(BRANCH_PREFIX)
                || row.branch.startsWith("maintenance/baselines/"));
    if (kind == null) {
      return ownShaped ? Target.OWN_BRANCH : Target.SOURCE_BRANCHES;
    }
    if (kind.target() == Target.OWN_BRANCH && row.branch != null && !ownShaped) {
      return Target.SOURCE_BRANCHES;
    }
    return kind.target();
  }

  /**
   * The pipeline file qits-ci records a row's run under: the kind file the shared core composes, or
   * the bump pipeline.
   */
  public String configPath(MtBump row) {
    ReleaseRequestAutomation kind = registeredKind(row.automationKind).orElse(null);
    // A source-branch row is the bump pipeline's whatever its kind says now (qits-1258).
    boolean core =
        target(row, kind) == Target.OWN_BRANCH
            && (kind == null || CiClient.AUTOMATION_EVENT_NAME.equals(kind.pipeline()));
    return core
        ? CiClient.AUTOMATION_CONFIG_DIR + row.automationKind + ".yml"
        : CiClient.CONFIG_PATH;
  }

  private static Applicability applicability(
      ReleaseRequestAutomation kind, AutomationSubject subject) {
    try {
      Applicability answer = kind.applicability(subject);
      return answer == null ? Applicability.unknown(kind.kind() + " gave no answer") : answer;
    } catch (RuntimeException e) {
      LOG.warnf(e, "The %s automation could not decide whether it applies", kind.kind());
      return Applicability.unknown(kind.kind() + " could not decide whether it applies: " + e);
    }
  }

  private static Plan plan(ReleaseRequestAutomation kind, AutomationSubject subject) {
    try {
      Plan plan = kind.plan(subject);
      return plan == null ? Plan.unknown(kind.kind() + " gave no plan") : plan;
    } catch (RuntimeException e) {
      LOG.warnf(e, "The %s automation could not plan", kind.kind());
      return Plan.unknown(kind.kind() + " could not plan: " + e);
    }
  }

  /** Every kind that applies to the subject, with its committable paths — for a plan's clash check. */
  private Map<String, List<String>> applicablePaths(AutomationSubject subject) {
    Map<String, List<String>> paths = new LinkedHashMap<>();
    for (ReleaseRequestAutomation kind : kinds()) {
      if (applicability(kind, subject).applied()) {
        paths.put(kind.kind(), committablePaths(kind, subject));
      }
    }
    return paths;
  }

  private static List<String> inputPaths(ReleaseRequestAutomation kind, AutomationSubject subject) {
    try {
      return kind.inputPaths(subject);
    } catch (RuntimeException e) {
      // Everything is the conservative answer: no fold carries on an input nobody could name.
      LOG.warnf(e, "The %s automation could not name its inputs", kind.kind());
      return List.of(":(glob)**");
    }
  }

  private static List<String> committablePaths(
      ReleaseRequestAutomation kind, AutomationSubject subject) {
    try {
      List<String> paths = kind.committablePaths(subject);
      return paths == null ? List.of() : paths;
    } catch (RuntimeException e) {
      // No paths is the conservative answer: nothing carries on them.
      LOG.warnf(e, "The %s automation could not name its paths", kind.kind());
      return List.of();
    }
  }

  private static String carried(String previous, AutomationState before) {
    return "fresh: carried from fold " + abbreviate(previous) + ", where it was " + before
        + " — only automation output changed since";
  }

  private void fail(MtBump row, String message) {
    store.bumpFinished(row.id, BumpStatus.FAILED, null, message, Instant.now());
  }

  private Map<String, Object> extras(MtBump row) {
    if (row.automationExtras == null || row.automationExtras.isBlank()) {
      return Map.of();
    }
    try {
      @SuppressWarnings("unchecked")
      Map<String, Object> read = JSON.readValue(row.automationExtras, Map.class);
      return read == null ? Map.of() : read;
    } catch (Exception e) {
      return Map.of();
    }
  }

  /**
   * The branch's head as the git host answered it (qits-206): FOUND and GONE are facts about the
   * branch, UNREACHABLE is a fact about the git host — which is why an own-branch comparison reads
   * this and never {@link #branchHead}.
   */
  private TreeLookup headOf(MtRepository repository, String branch) {
    return gitHost.head(repository.project, repository.name, branch);
  }

  /** The branch's head, or null when there is none or it could not be read — a reporting read. */
  private String branchHead(MtRepository repository, String branch) {
    TreeLookup lookup = headOf(repository, branch);
    return lookup.found() ? lookup.headSha() : null;
  }

  private static List<String> runIds(MtBump row) {
    if (row.ciRunId == null || row.ciRunId.isBlank()) {
      return List.of();
    }
    return java.util.Arrays.stream(row.ciRunId.split(","))
        .map(String::trim)
        .filter(value -> !value.isEmpty())
        .toList();
  }

  private static String baseRef(MtRepository repository) {
    return repository.mainBranch == null || repository.mainBranch.isBlank()
        ? "main"
        : repository.mainBranch;
  }

  private static void requireRequestId(String requestId) {
    if (requestId == null || !REQUEST_ID.matcher(requestId).matches()) {
      throw new BadRequestException("a release request id is a UUID: " + requestId);
    }
  }

  private static String requireSha(String field, String sha) {
    String value = sha == null ? null : sha.trim();
    if (value == null || !SHA.matcher(value).matches()) {
      throw new BadRequestException(field + " is a full lower-case commit sha: " + sha);
    }
    return value;
  }

  /** The work item, trimmed, or null; refused when it is not one. */
  static String workItem(String workItem) {
    String item = workItem == null || workItem.isBlank() ? null : workItem.trim();
    if (item != null && !WORK_ITEM.matcher(item).matches()) {
      throw new BadRequestException("a work item is <project>-<n>, for example qits-112: " + item);
    }
    return item;
  }

  private static String abbreviate(String sha) {
    return sha == null || sha.length() <= 12 ? sha : sha.substring(0, 12);
  }
}

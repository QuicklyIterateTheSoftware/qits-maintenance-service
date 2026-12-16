package eu.wohlben.qits.maintenance.bump;

import eu.wohlben.qits.maintenance.config.MaintenanceConfig;
import eu.wohlben.qits.maintenance.config.QuietHours;
import eu.wohlben.qits.maintenance.control.ArtifactGraph;
import eu.wohlben.qits.maintenance.dto.BumpStandingDto;
import eu.wohlben.qits.maintenance.entity.MtBump;
import eu.wohlben.qits.maintenance.entity.MtGroup;
import eu.wohlben.qits.maintenance.entity.MtLatest;
import eu.wohlben.qits.maintenance.entity.MtPin;
import eu.wohlben.qits.maintenance.entity.MtReleaseRequest;
import eu.wohlben.qits.maintenance.entity.MtRepository;
import eu.wohlben.qits.maintenance.githost.FileLookup;
import eu.wohlben.qits.maintenance.githost.GitHostReader;
import eu.wohlben.qits.maintenance.githost.TreeLookup;
import eu.wohlben.qits.maintenance.latest.LatestResolver;
import eu.wohlben.qits.maintenance.manifest.GroupConfig;
import eu.wohlben.qits.maintenance.model.BumpStatus;
import eu.wohlben.qits.maintenance.model.RepositoryStatus;
import eu.wohlben.qits.maintenance.model.ScanScope;
import eu.wohlben.qits.maintenance.pending.Change;
import eu.wohlben.qits.maintenance.pending.PactAdoptions;
import eu.wohlben.qits.maintenance.pending.PendingChanges;
import eu.wohlben.qits.maintenance.persistence.MaintenanceStore;
import eu.wohlben.qits.maintenance.scan.ScanService;
import eu.wohlben.qits.maintenance.scan.ScanTrigger;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.jboss.logging.Logger;

/**
 * A MAIN-ONLY RELEASE REQUEST FOR EVERY REPOSITORY OWED A BUMP AND WITHOUT ONE — as many at a time
 * as the estate's targets have CI room for, and always from the bottom of the chain.
 *
 * <h2>What it does</h2>
 *
 * <p>A repository is OWED when one of its INTERNAL pins is behind the newest release ({@link
 * PendingChanges}, read off main). Where the repository already has an open release request — a
 * person's or this service's — the tick asks that request for the bump, and asks again when an
 * upstream releases after it ({@code reask}, qits-3933, qits-4019): qits-release's {@code
 * dependency-bump} writes only what it was asked for. Where it has none, this
 * opens one: a MAIN-ONLY {@code LOWEST} request, remembered as this service's ({@code
 * mt_release_request}, purpose {@code MAIN_ONLY}) with the pending set it was opened for. Its
 * pre-run writes the bump — one commit, one build — and a pre-run that finds nothing to write
 * withdraws it again.
 *
 * <p><b>This used to cut a {@code maintenance/<group>} branch</b>, under a dispatch window that a
 * cron, a door or the debt itself opened. qits-1133 replaced the branch with the request (R2) and
 * removed the group path and the window with it (R5). The gates the group path learned the hard way
 * are kept, because a main-only request is still a CI build: the capacity gate, bottom of the chain
 * first, longest owed first, the quiet hours and the refusal set.
 *
 * <h2>The capacity gate is READ from qits-system (qits-1769, qits-4019)</h2>
 *
 * <p>The room is read where the work volumes are granted: {@link SystemClient#targets()}, one read
 * of {@code GET /system/api/targets}. Since qits-4005 each node is given exactly as many release
 * requests as it builds at once ({@code releaseMemory.requestsAtOnce}) and the rest wait
 * unprovisioned. The room for a bump is how many more requests qits-system's placement gives the
 * node now ({@code releaseMemory.requestsFree}: the check that admits a request, asked once more for
 * each, so this service never re-derives it and the two cannot disagree), less {@link
 * MaintenanceConfig#bumpReservePerNode()} requests every node keeps for normal development. Summed
 * over the connected, unquarantined nodes, less the requests this service opened that no node holds
 * yet ({@link #unplacedBumps}): they wait for the same room. A bump request a node holds is in its
 * {@code provisioned} already, so every open bump is counted once: {@code free = max(0, Σ max(0,
 * requestsFree_t − reserve) − unplaced)}.
 *
 * <p>qits-3828 divided free release MB by a fixed 4000 MB instead. That counted room the per-node
 * cap does not give, and kept none for anybody else: measured 2026-12-16, 16 "slots" and 11 free on
 * nodes whose caps summed to 12, while bumps could take all of it. The throttle is on purpose (owner
 * 2026-12-16): bumps must not fill the nodes and hold up normal development, and an open request
 * carries its repository's bump anyway. Unreadable is {@code CI_UNREADABLE}; no node that takes a
 * release request is {@code NO_SLOTS}; no room left is {@code CI_BUSY}.
 *
 * <h2>The gates, in the order they are asked</h2>
 *
 * <ol>
 *   <li><b>The switches</b>: {@code qits.maintenance.bump.enabled}, {@code
 *       qits.maintenance.bump.internal.auto}, and the {@code dependency-bump} kind's own switch — a
 *       main-only request is only worth opening while something will write its bump.
 *   <li><b>Is anything owed</b> that is not HELD: a repository with an open release request of any
 *       kind is held (its own pre-run carries the bump), and so is one whose newest main-only
 *       request was opened for exactly the pending set it has now and is on its way, shipped, or was
 *       withdrawn by its pre-run — the same set would only find nothing again — for as long as that
 *       withdrawal is younger than {@link MaintenanceConfig#bumpNothingFoundHold()}: a withdrawal
 *       judged by a step that was itself broken must not hold forever (qits-1696). A person's
 *       withdrawal frees it. An unreadable answer holds, as every read here does.
 *   <li><b>Is this a quiet hour</b> ({@link MaintenanceConfig#bumpQuietHours()}). Empty by default.
 *   <li><b>How much release room the estate has</b> (qits-1769, qits-4019) — {@link
 *       SystemClient#targets()}, unreadable is {@code CI_UNREADABLE}; see above for the rule. No
 *       target that takes a release request at all is {@code NO_SLOTS} rather than {@code
 *       CI_BUSY}.
 *   <li><b>Which owed repositories are READY</b> — up to {@code free} of them, from {@link
 *       BumpOrder#nextUpTo}: an upstream that is itself owed goes before its consumer, and never more
 *       than one cycle break per tick — made with whatever room the READY ones left, so a knot is
 *       no longer starved by unrelated READY work (qits-1696).
 *   <li><b>Is main still where the pins were read</b> (qits-3995): main's head is read before a
 *       request is opened or asked again, and a head other than {@code head_sha} opens nothing and
 *       scans the repository again — see {@link #pinsBehindMain}.
 * </ol>
 *
 * <h2>The standing is readable (qits-1696)</h2>
 *
 * <p>{@link #standing(Instant)} is this same reasoning answered to a person — {@code GET
 * /maintenance/api/bumps/standing} — and it exists because the knot that starved for hours on
 * 2026-10-28 was invisible from every surface: a repository owed a bump and never sent one looks the
 * same as a scheduler that is dead. It opens nothing, refuses nothing and records nothing. What it
 * does share with {@link #tick()} is two pieces of memory, and neither moves a decision outside the
 * bounds a tick already lives with: the qits-projects answers {@link #held} caches, which a read
 * here may write — so the next tick can reuse an answer up to {@link
 * MaintenanceConfig#bumpReleaseStateTtl()} old where it would have asked afresh, which is the very
 * staleness every tick already accepts from the tick fifteen seconds before it — and the refusal
 * set, which a read here only ever forgives where the refusal has aged out, exactly as the next
 * tick would at the same instant. Nothing is ever added to the refusal set by a read, and no {@code
 * owed_since} is stamped or cleared by one (qits-2094): the standing shows the stamps the ticks
 * wrote, and a repository no tick has walked yet shows none.
 *
 * <h2>Recomputed every tick, never a frozen plan</h2>
 *
 * <p>{@link PendingChanges} is computed on every read, so the candidate list costs one inventory
 * walk and buys the whole point of the ordering: once the bottom repository releases and the next
 * scan has read it, its consumers' pending sets name the version that was just cut.
 *
 * <h2>Longest owed first</h2>
 *
 * <p>{@link BumpOrder} decides which candidates are ready, and among equally ready ones it takes the
 * first it was handed. So the walk's order is the arbiter of everything the topology does not
 * decide, and for as long as it was the store's — the alphabet — the tail of the alphabet was the
 * tail of every fan-out (measured 2026-09-13: {@code qits-workspace-daemon} dispatched nine
 * repositories after {@code qits-projects-daemon} for the same two jars, for no reason but its
 * name).
 *
 * <p><b>The arbiter is how long a repository has been owed, not when it was last served</b>
 * (qits-2094). The order used to be {@link MaintenanceStore#lastDispatchedAt()} ascending, and that
 * starves exactly the repository that releases most: it is always "recently dispatched", so under
 * scarce CI room every slot that freed went to one reached longer ago, without bound — measured
 * live, {@code qits-system-service} owed from 19:15 and still waiting at 22:21. Each tick's walk
 * now stamps {@code mt_repository.owed_since} the first time it finds a repository with a
 * non-empty pending set — BLOCKED and refused ones too, so a wait is kept while it waits, but not a
 * HELD one, whose debt a request already carries — and clears it when the walk finds nothing
 * pending and when the tick opens the main-only request. The candidates are ordered by {@code
 * owed_since} ascending (none sorts last), then by the last dispatch ({@link Instant#EPOCH} when
 * never reached) — which still decides among those stamped in the same walk — then by name. Only
 * {@link #tick()} writes the stamps; {@link #standing} and {@link #explain} read them.
 *
 * <p><b>Except a repository owed a RE-OFFER, which goes before all of them</b> (qits-1578). When a
 * {@code dependency-bump} ends SUPERSEDED because its release request closed before the bump could
 * land — or COMMITTED onto the very fold its request then released without it (qits-2290) — {@code
 * mt_repository.reoffer_owed_at} is set; such a repository's main-only request was
 * opened recently, which cleared its {@code owed_since}, so the order above alone would put it
 * behind the tick's free room. The mark sorts it ahead of every unmarked one (each group keeping the
 * order above), and is cleared when its main-only request is opened. <b>It also frees the
 * repository from its main-only memo</b> (qits-3592): the memo is the request that stranded the bump
 * or an older one, and "shipped for the same pending set" is exactly what a stranded bump is not.
 * Any open request, or a release in flight, still holds it — that request's pre-run carries the
 * bump.
 */
@ApplicationScoped
public class BumpDispatcher {

  private static final Logger LOG = Logger.getLogger(BumpDispatcher.class);

  @Inject MaintenanceStore store;

  @Inject MaintenanceConfig config;

  /**
   * Where the CI room is read: qits-system grants the leases (qits-1769). The automation dispatch
   * reads the same (qits-3233).
   */
  @Inject CiRoom ciRoom;

  @Inject ReleaseRequestClient releases;

  @Inject ArtifactGraph artifacts;

  /** The version lists a shared maven property is decided against (qits-1206). */
  @Inject LatestResolver resolver;

  /** Where main's head is read before a request is opened (qits-3995). */
  @Inject GitHostReader gitHost;

  /** What re-reads a repository whose main moved past its pins (qits-3995). */
  @Inject ScanService scans;

  /** The main head a rescan was last asked for, and when, per repository (qits-3995). */
  private record Rescan(String head, Instant at) {}

  private final Map<String, Rescan> rescanned = new ConcurrentHashMap<>();

  /** How long one rescan of one main head stands before it is asked for again: a scan can fail. */
  static final java.time.Duration RESCAN_AGAIN = java.time.Duration.ofMinutes(10);



  /**
   * Repositories whose request was REFUSED, and when — not asked for again for {@link
   * MaintenanceConfig#bumpRefusalTtl()}.
   *
   * <p>In memory on purpose: a refusal is a guess that something is wrong with one repository right
   * now, a restart forgives it, and the cost of forgiving too early is one more refused ask.
   */
  private final Map<String, Instant> refused = new LinkedHashMap<>();

  /** What qits-projects last said about a release request, and when it said it. */
  private record Seen(ReleaseRequestClient.ReleaseState state, Instant at) {}

  private final Map<String, Seen> releaseStates = new ConcurrentHashMap<>();

  /** A repository's open release requests, as last read — cached exactly as {@link Seen} is. */
  private record SeenListing(ReleaseRequestClient.Listing listing, Instant at) {}

  private final Map<String, SeenListing> listings = new ConcurrentHashMap<>();

  /**
   * Every repository owed a bump this tick that could still be sent one, and the ones this gate
   * declined to ask for until their refusal is forgiven.
   */
  public record Assessment(
      List<BumpOrder.Candidate> candidates, List<String> refused, Map<String, Instant> owedSince) {

    /** Since when a candidate has been owed (qits-2094), or null when no tick has stamped it. */
    public Instant owedSince(String repository) {
      return owedSince.get(repository);
    }
  }

  /**
   * What the gate decided and everything it decided it from.
   *
   * @param outcome the short name of the gate that answered
   * @param summary the sentence for a person
   * @param inFlight automation rows not yet ended, or null when the gate answered before asking
   * @param capacity how many release requests the connected, unquarantined targets are given at
   *     once ({@link SystemClient.Targets#requestsAtOnce()}), null when not asked or unreadable
   * @param free how many bumps this tick may send — each node's requestsAtOnce less what it holds
   *     provisioned and less the reserve, summed, less the requests opened but not yet provisioned,
   *     floored at zero — null when it was not asked or could not be read
   * @param ciQueued the runs qits-ci holds QUEUED, null when it was not asked or could not be read
   * @param owed how many repositories are owed a bump and could still be sent one
   * @param held how many of those are held by a request already on its way
   * @param picks what would be dispatched this tick, in order — empty on every outcome but DISPATCH
   */
  public record Decision(
      String outcome,
      String summary,
      Integer inFlight,
      Integer capacity,
      Integer free,
      Integer ciQueued,
      int owed,
      int held,
      List<BumpOrder.Pick> picks) {

    static Decision of(String outcome, String summary) {
      return new Decision(outcome, summary, null, null, null, null, 0, 0, List.of());
    }

    /** The first pick, or null. */
    public BumpOrder.Pick pick() {
      return picks.isEmpty() ? null : picks.get(0);
    }
  }

  /**
   * One dispatch decision, and every pick it made sent in order.
   *
   * <p><b>A refusal of one pick does not stop the rest.</b> It lands in {@link #refused} with its
   * WARN and the next pick goes: the picks are all READY, so none was waiting on the one that failed.
   *
   * @return the ids of the release requests that were opened, empty on every other outcome — none
   *     of which is a failure
   */
  public List<UUID> tick() {
    Instant now = Instant.now();
    // The one caller that RECORDS the walk (qits-2094): owed_since is stamped and cleared here and
    // nowhere else, so the standing and explain() stay reads.
    List<Assessment> walked = new ArrayList<>(1);
    Decision decision =
        explain(
            now,
            () -> {
              Assessment assessment = assess(now);
              walked.add(assessment);
              return assessment;
            });
    List<UUID> sent = new ArrayList<>();
    int stillOwed = decision.owed();
    for (BumpOrder.Pick pick : decision.picks()) {
      stillOwed--;
      dispatch(pick, decision.owed(), stillOwed).ifPresent(sent::add);
    }
    // The switches answered before the walk when it is empty: nothing is asked for then either.
    for (Assessment assessment : walked) {
      for (BumpOrder.Candidate candidate : assessment.candidates()) {
        if (candidate.held()) {
          reask(candidate);
        }
      }
    }
    return List.copyOf(sent);
  }

  /**
   * <b>An open release request of an owed repository is asked for the bump it owes, a person's
   * request too</b> (qits-3933, qits-4019).
   *
   * <p>qits-release writes a request's bump only when this service asked for it: its {@code
   * dependency-bump} automation writes exactly the change list it was asked for, and with no ask it
   * answers "qits-maintenance asked for no dependency bump on this request". The engine that used to
   * plan every pin at every request's fold went with qits-3382, and from then on only this service's
   * own main-only requests were asked. Yet an open request HOLDS its repository, on the belief that
   * its pre-run carries the bump. Measured 2026-12-16: qlana-rr-54, qplam-rr-46 and qrels-rr-141 were
   * open with no bump while their repositories owed 9, 8 and 3; each would release without them,
   * and each bump would then cost one more request.
   *
   * <p>The ask is the same main-only ask that opens a request: qits-release puts {@code main} on the
   * repository's active request, or on the one queued behind it when the active one is frozen, and
   * stores the change list there (qits-release {@code AskBump}). So a person's request carries the
   * bump in its own pre-run, and no request is opened for it. An upstream that releases after the
   * ask moves the owed set and asks again; qits-release runs a bump again for at most {@code
   * BumpRestarts} newer asks, so a person's request is never held back for long.
   *
   * <p><b>Asked once per set.</b> The memo of this service's own main-only request moves to the new
   * set as before. A person's request gets a row that says it was ASKED, not opened ({@link
   * MaintenanceStore#recordAskedRequest}): an opened memo would hold the repository on that set
   * once the request ends. A request past open has cut its tag and is never asked.
   */
  private void reask(BumpOrder.Candidate candidate) {
    Optional<MtRepository> row = store.repository(candidate.repository());
    String repoId = row.map(repository -> repository.catalogId).orElse(null);
    if (repoId == null || repoId.isBlank()) {
      return;
    }
    ReleaseRequestClient.Listing listing = requests(repoId);
    if (!listing.readable()) {
      return;
    }
    Set<String> open = new LinkedHashSet<>();
    for (ReleaseRequestClient.Listed request : listing.requests()) {
      if (request.open() && request.id() != null) {
        open.add(request.id());
      }
    }
    if (open.isEmpty()) {
      // Held by a release in flight, or by the memo of a request that ended: nothing takes a bump.
      return;
    }
    for (String id : open) {
      Optional<MtReleaseRequest> known = store.releaseRequest(id);
      if (known.isPresent()
          && known.get().changes != null
          && sameChanges(storedChanges(known.get().changes), candidate.changes())) {
        return;
      }
    }
    String main = row.get().mainBranchOrDefault();
    String stale = pinsBehindMain(row.get());
    if (stale != null) {
      LOG.infof(
          "The open request of %s is not asked for its bump: %s.", candidate.repository(), stale);
      return;
    }
    ReleaseRequestClient.RequestResult result =
        releases.requestMainOnly(repoId, main, candidate.changes());
    switch (result.outcome()) {
      case REQUESTED -> {
        boolean ours = store.openedByMaintenance(result.requestId());
        if (ours) {
          store.recordOpenedRequest(
              result.requestId(),
              candidate.repository(),
              main,
              MtReleaseRequest.MAIN_ONLY,
              candidate.changes(),
              Instant.now());
        } else {
          store.recordAskedRequest(
              result.requestId(), candidate.repository(), main, candidate.changes(), Instant.now());
        }
        listings.remove(repoId);
        LOG.infof(
            ours
                ? "Asked the open release request %2$s of %1$s again for its %3$d pending"
                    + " dependencies: an upstream released after it opened."
                : "Asked the open release request %2$s of %1$s for its %3$d pending dependencies:"
                    + " its pre-run writes the bump.",
            candidate.repository(),
            result.requestId(),
            candidate.changes().size());
      }
      case RETRY ->
          LOG.warnf(
              "The bump ask of %s on its open request was not answered: %s; the next tick asks"
                  + " again",
              candidate.repository(),
              result.message());
      default -> refuse(candidate, result.message());
    }
  }

  /** The gates, in the order they are asked, with nothing done about the answer. */
  public Decision explain(Instant now) {
    return explain(now, this::assess);
  }

  /**
   * THE STANDING: what {@link #explain} decides, and the whole owed set it decided it from, with
   * nothing done about either (qits-1696) — the read behind {@code GET
   * /maintenance/api/bumps/standing}.
   *
   * <p><b>One walk serves both halves.</b> {@link #assess} asks qits-projects about every owed
   * repository; reading it once and handing the same answer to the decision and to the listing means
   * the two can never disagree about who is held, and the door costs one walk, not two. The walk is
   * made even when a switch answers first, because "disabled, and here is what it would have
   * dispatched" is the very picture a person reaches for this door to see. See the class doc for the
   * little a read shares with the next tick.
   */
  public BumpStandingDto standing(Instant now) {
    Assessment assessment = assess();
    Decision decision = explain(now, () -> assessment);
    Map<String, String> producers = artifacts.producers();
    List<BumpStandingDto.StandingEntryDto> owed = new ArrayList<>();
    for (BumpOrder.Standing entry : BumpOrder.standing(assessment.candidates(), producers)) {
      List<BumpStandingDto.StandingChangeDto> changes = new ArrayList<>();
      for (Change change : entry.candidate().changes()) {
        changes.add(
            new BumpStandingDto.StandingChangeDto(
                change.ecosystem(), change.name(), change.from(), change.to()));
      }
      owed.add(
          new BumpStandingDto.StandingEntryDto(
              entry.candidate().repository(),
              entry.reason(),
              List.copyOf(new TreeSet<>(entry.blockedBy())),
              List.copyOf(changes),
              assessment.owedSince(entry.candidate().repository())));
    }
    List<BumpStandingDto.StandingPickDto> picks = new ArrayList<>();
    for (BumpOrder.Pick pick : decision.picks()) {
      picks.add(
          new BumpStandingDto.StandingPickDto(
              pick.candidate().repository(),
              pick.cycleBroken(),
              List.copyOf(new TreeSet<>(pick.blockedBy()))));
    }
    return new BumpStandingDto(
        decision.outcome(),
        decision.summary(),
        decision.capacity(),
        decision.free(),
        decision.ciQueued(),
        // Off the walk rather than the decision: a switch answers before the decision counts, and
        // "disabled, 0 owed" beside a listing of twelve would be the decision's bookkeeping talking.
        assessment.candidates().size(),
        (int) assessment.candidates().stream().filter(BumpOrder.Candidate::held).count(),
        List.copyOf(picks),
        List.copyOf(owed),
        assessment.refused());
  }

  private Decision explain(Instant now, Supplier<Assessment> assessment) {
    if (!config.bumpEnabled()) {
      return Decision.of("DISABLED", "qits.maintenance.bump.enabled is false");
    }
    if (!config.bumpInternalAuto()) {
      return Decision.of("DISABLED", "qits.maintenance.bump.internal.auto is false");
    }

    List<MtBump> active = store.activeBumps();
    int inFlight = active.size();
    // A REQUESTED row is a build this service asked qits-ci for and qits-ci has not accepted yet, so
    // it is in nobody's queue listing — it would be counted free twice. It is also the queue of the
    // automation dispatch, which starts its runs by the same room (qits-3233): subtracted here, a
    // free lease an automation waits for is never also handed to a bump.
    int requested =
        (int)
            active.stream().filter(bump -> BumpStatus.REQUESTED.name().equals(bump.status)).count();

    List<BumpOrder.Candidate> candidates = assessment.get().candidates();
    int held = (int) candidates.stream().filter(BumpOrder.Candidate::held).count();

    if (candidates.isEmpty()) {
      return new Decision(
          "NOTHING_OWED", "nothing is owed a bump", inFlight, null, null, null, 0, 0, List.of());
    }

    QuietHours quiet = config.bumpQuietHours();
    if (quiet.covers(now, config.timeZone())) {
      LOG.debugf(
          "%d bump(s) are owed but %s is a quiet hour; nothing is dispatched.",
          candidates.size(), now);
      return new Decision(
          "QUIET_HOURS",
          candidates.size()
              + " bump(s) are owed, and this hour is quiet"
              + " (qits.maintenance.bump.dispatch.quiet-hours="
              + quiet
              + ")",
          inFlight,
          null,
          null,
          null,
          candidates.size(),
          held,
          List.of());
    }

    // The room is qits-system's to report (qits-1769); qits-ci's queue says what already waits for it.
    // CiRoom is the read the automation dispatch starts its runs by too (qits-3233).
    CiRoom.Reading room = ciRoom.read();
    if (!room.readable()) {
      String why = room.error();
      LOG.debugf("The CI room could not be read (%s); nothing is dispatched.", why);
      return new Decision(
          "CI_UNREADABLE",
          why + ", which counts as busy",
          inFlight,
          null,
          null,
          room.ciQueued(),
          candidates.size(),
          held,
          List.of());
    }
    int ciQueued = room.ciQueued();
    int capacity = room.capacity();
    SystemClient.Targets targets = room.targets();
    if (capacity == 0) {
      return new Decision(
          "NO_SLOTS",
          "no connected, unquarantined target takes a release request ("
              + targets.eligible().size()
              + " of "
              + targets.targets().size()
              + " target(s) connected and unquarantined); nothing may be dispatched",
          inFlight,
          0,
          0,
          ciQueued,
          candidates.size(),
          held,
          List.of());
    }
    int poolFree = room.poolFree();
    int reserve = config.bumpReservePerNode();
    int opening = unplacedBumps(candidates);
    int free = room.free(requested + opening, reserve);
    if (free == 0) {
      return new Decision(
          "CI_BUSY",
          "no release room is free for a bump: the nodes take "
              + poolFree
              + " more of "
              + capacity
              + " release request(s) at once ("
              + targets.provisioned()
              + " provisioned), "
              + reserve
              + " per node are kept for normal development ("
              + targets.releaseTargets()
              + " node(s)), and "
              + opening
              + " bump request(s) opened wait for a node",
          inFlight,
          capacity,
          0,
          ciQueued,
          candidates.size(),
          held,
          List.of());
    }

    List<BumpOrder.Pick> picks = BumpOrder.nextUpTo(candidates, artifacts.producers(), free);
    if (picks.isEmpty()) {
      return new Decision(
          "WAITING_ON_RELEASES",
          "all "
              + candidates.size()
              + " owed bump(s) wait, directly or through another owed bump, on a release already on"
              + " its way",
          inFlight,
          capacity,
          free,
          ciQueued,
          candidates.size(),
          held,
          List.of());
    }
    List<String> names = new ArrayList<>();
    for (BumpOrder.Pick pick : picks) {
      // A cycle break rides along with READY work since qits-1696, so the summary has to say which
      // one is the guess — otherwise it reads as one more READY repository.
      names.add(
          pick.cycleBroken()
              ? pick.candidate().repository()
                  + " (breaking a cycle, it waits on "
                  + String.join(", ", new TreeSet<>(pick.blockedBy()))
                  + ")"
              : pick.candidate().repository());
    }
    return new Decision(
        "DISPATCH",
        (picks.size() == 1 ? "the next bump is " : "the next " + picks.size() + " bumps are ")
            + String.join(", ", names)
            + " ("
            + free
            + " of "
            + capacity
            + " release request(s) free for bumps, "
            + reserve
            + " per node kept for normal development)",
        inFlight,
        capacity,
        free,
        ciQueued,
        candidates.size(),
        held,
        List.copyOf(picks));
  }

  private Optional<UUID> dispatch(BumpOrder.Pick pick, int owed, int stillOwed) {
    BumpOrder.Candidate candidate = pick.candidate();
    if (pick.cycleBroken()) {
      // It and everything it waits on wait on each other. The graph is not guaranteed acyclic, and
      // since qits-1696 a knot is broken beside READY work rather than only once nothing at all is
      // READY — which an estate of thirty owed repositories never was.
      LOG.warnf(
          "%s and the owed bumps it waits on (%s) wait on each other in a cycle; it is dispatched"
              + " anyway to break it (%d bump(s) owed in all), and the next tick asks again.",
          candidate.repository(), pick.blockedBy(), owed);
    }
    return openMainOnly(candidate, stillOwed);
  }

  /**
   * Opens a MAIN-ONLY {@code LOWEST} release request for one owed repository, and remembers it as
   * this service's with the pending set it was opened for. The answer is the request's id, read as
   * a UUID.
   */
  private Optional<UUID> openMainOnly(BumpOrder.Candidate candidate, int stillOwed) {
    Optional<MtRepository> row = store.repository(candidate.repository());
    String repoId = row.map(repository -> repository.catalogId).orElse(null);
    if (row.isEmpty() || repoId == null || repoId.isBlank()) {
      refuse(candidate, "it has no catalog id to address qits-projects with");
      return Optional.empty();
    }
    String main = row.get().mainBranchOrDefault();
    String stale = pinsBehindMain(row.get());
    if (stale != null) {
      LOG.infof("The main-only release request of %s is not opened: %s.", candidate.repository(), stale);
      return Optional.empty();
    }
    ReleaseRequestClient.RequestResult result =
        releases.requestMainOnly(repoId, main, candidate.changes());
    switch (result.outcome()) {
      case REQUESTED -> {
        store.recordOpenedRequest(
            result.requestId(),
            candidate.repository(),
            main,
            MtReleaseRequest.MAIN_ONLY,
            candidate.changes(),
            Instant.now());
        // The re-offer a stranded bump was owed is this request (qits-1578).
        store.clearReofferOwed(candidate.repository());
        // And so is the wait it was owed it for (qits-2094): its age stops counting here.
        store.clearOwed(candidate.repository());
        listings.remove(repoId);
        LOG.infof(
            "Opened the main-only release request %s of %s for its pre-run to bump %d"
                + " dependencies; %d repositor(ies) are still owed one.",
            result.requestId(), candidate.repository(), candidate.changes().size(), stillOwed);
        try {
          return Optional.of(UUID.fromString(result.requestId()));
        } catch (IllegalArgumentException e) {
          return Optional.empty();
        }
      }
      case RETRY -> {
        LOG.warnf(
            "The main-only release request of %s was not answered: %s; the next tick asks again",
            candidate.repository(), result.message());
        return Optional.empty();
      }
      default -> {
        refuse(candidate, result.message());
        return Optional.empty();
      }
    }
  }

  /**
   * <b>Why this repository's pins cannot be trusted to name a bump main still lacks</b>, or null
   * when they can (qits-3995).
   *
   * <p>The pending set is computed from the pins the last scan read, at {@code head_sha}. When main
   * has moved since — an earlier request's bump landed, a release scan read the tag rather than
   * main, or the scan could not reach the git host and kept old pins (qits-3024) — main may already
   * pin every version the set names. Opened anyway, the request's bump writes nothing, and a
   * request with no commit used to hold the queue, run its automations and build. Measured
   * 2026-12-15/16: nine main-only requests released with a fold equal to main. So main's head is
   * read first, ONE git-host call, and a request is asked for only when it is the commit the pins
   * were read at. Otherwise that repository is scanned again, once per head, and the next tick
   * decides on what main pins now. An unreadable main opens nothing either.
   */
  String pinsBehindMain(MtRepository row) {
    String main = row.mainBranchOrDefault();
    TreeLookup head = gitHost.head(row.project, row.name, main);
    if (head.status() != FileLookup.Status.FOUND || head.headSha() == null) {
      return main + " could not be read ("
          + (head.message() == null ? head.status() : head.message())
          + "), so its pins are not proved current";
    }
    if (head.headSha().equals(row.headSha)) {
      rescanned.remove(row.name);
      return null;
    }
    Instant now = Instant.now();
    Rescan last = rescanned.get(row.name);
    if (last == null || !head.headSha().equals(last.head()) || last.at().plus(RESCAN_AGAIN).isBefore(now)) {
      rescanned.put(row.name, new Rescan(head.headSha(), now));
      scans.request(ScanScope.INTERNAL, row.name, ScanTrigger.EVENT);
    }
    return main + " is at " + head.headSha() + " and its pins were read at " + row.headSha
        + "; it is scanned again and the next tick decides on what main pins now";
  }

  /**
   * The requests this service opened that no node holds yet (qits-4019): open, on the listing of a
   * HELD candidate (the repository is owed until the request ships, and {@link #held} has read that
   * listing already), and without a work volume ({@link ReleaseRequestClient.Listed#placed}).
   * qits-system counts a request in a node's {@code provisioned} only once its volume is held, so
   * without these the tick after an opening would see the same room and open as many again.
   */
  private int unplacedBumps(List<BumpOrder.Candidate> candidates) {
    int unplaced = 0;
    for (BumpOrder.Candidate candidate : candidates) {
      if (!candidate.held()) {
        continue;
      }
      String repoId =
          store.repository(candidate.repository()).map(row -> row.catalogId).orElse(null);
      if (repoId == null || repoId.isBlank()) {
        continue;
      }
      ReleaseRequestClient.Listing listing = requests(repoId);
      for (ReleaseRequestClient.Listed request : listing.requests()) {
        if (request.open() && !request.placed() && store.openedByMaintenance(request.id())) {
          unplaced++;
        }
      }
    }
    return unplaced;
  }

  private void refuse(BumpOrder.Candidate candidate, String why) {
    synchronized (refused) {
      refused.put(candidate.repository(), Instant.now());
    }
    LOG.warnf(
        "Could not open the main-only release request of %s: %s; it is not asked for again for %s.",
        candidate.repository(), why, config.bumpRefusalTtl());
  }

  /**
   * Whether a repository owed a bump is HELD: it has ANY open release request — whose pre-run
   * carries the bump, and which {@code reask} asks again when it is this service's main-only one
   * and the pending set moved (qits-3933) — or a release of it is still going OUT
   * (qits-1251: {@code RELEASED}, its publish and deployment not yet FAILED — see {@link
   * ReleaseRequestClient.Listed#inFlight()}) — or the main-only request this service last opened for
   * the same pending set is on its way, shipped, or was withdrawn with no bump anywhere in its
   * history AND that withdrawal is still younger than {@link
   * MaintenanceConfig#bumpNothingFoundHold()}. A withdrawal that DID write one does not hold
   * (qits-1173): before qits-1226 a request was withdrawn as "nothing to bump" by the re-fold onto
   * its own bump commit, and that memo held the repository on the same pending set for good.
   *
   * <p><b>A withdrawal with no bump does not hold forever either</b> (qits-1696). "Found nothing to
   * write" is only as trustworthy as the step that reported it, and the step can itself be broken —
   * until this ticket's own CI fix, the dependency-bump step silently failed to commit gitlink moves,
   * so every main-only request it withdrew "found nothing" in the meantime stranded its repository on
   * that pending set for good. Once such a withdrawal is older than {@code bumpNothingFoundHold}, it
   * no longer holds: the dispatcher offers the same set once more, which writes a fresh newest memo
   * and starts the hold over, so a set that really is empty costs one cheap pre-run per hold period
   * rather than being held forever on a report nobody can re-check. A person's withdrawal frees it
   * outright, with no hold at all; an unreadable answer holds.
   *
   * <p><b>A release in flight holds so a main-only request never overtakes it</b> (qits-1251). A
   * {@code RELEASED} request is past {@link ReleaseRequestClient.Listed#open()} — the tag is already
   * cut — so a bare {@code open()} check would read it as free and open a second, main-only request
   * racing it; that request would obsolete the one in flight and re-release the same tag with nothing
   * new in it. A publish or deployment that FAILED is the one case excepted: such a request stays
   * {@code RELEASED} until a person retries it, and holding on it would starve this repository's
   * bumps for good, so the main-only request that overtakes it is the recovery.
   *
   * <p><b>A repository owed a re-offer is not held by its memo</b> (qits-3592): {@code
   * reoffer_owed_at} is set when its {@code dependency-bump} was stranded — superseded on a request
   * that closed, or committed past the fold that released — and the memo is then that very request
   * or an older one. A FINALIZED memo is not withdrawn, so without this it held for as long as the
   * pending set was unchanged, which is for ever: main still pins what the lost commit moved. Only
   * the open and in-flight checks above apply to it, and opening the main-only request clears the
   * mark.
   */
  private boolean held(MtRepository row, List<Change> pending) {
    if (row.catalogId == null || row.catalogId.isBlank()) {
      return false;
    }
    ReleaseRequestClient.Listing listing = requests(row.catalogId);
    if (!listing.readable()
        || listing.requests().stream().anyMatch(request -> request.open() || request.inFlight())) {
      return true;
    }
    // OWED A RE-OFFER, NOTHING OPEN OR IN FLIGHT (qits-3592): the memo below is the request that
    // stranded the bump, or an older one. Read as "shipped, same pending set", it held
    // qits-system-service for two hours after rr-425 FINALIZED without the bump committed onto it —
    // the mark reordered candidates that never stood. Main still pins what the stranded commit
    // moved, so the pending set is the same and the re-offer is exactly what is owed.
    if (row.reofferOwedAt != null) {
      return false;
    }
    Optional<MtReleaseRequest> newest =
        store.newestOpenedRequest(row.name, MtReleaseRequest.MAIN_ONLY);
    if (newest.isEmpty() || !sameChanges(storedChanges(newest.get().changes), pending)) {
      return false;
    }
    String requestId = newest.get().requestId;
    if (newest.get().withdrawnAt != null) {
      if (MaintenanceStore.wroteABump(
          store.automationHistory(requestId, "dependency-bump"))) {
        return false;
      }
      // qits-1696: "found nothing to write" is a report from the dependency-bump step, and the step
      // can itself be the thing that is broken — it silently failed to commit gitlink moves until
      // this ticket's own fix, so every withdrawal it produced in the meantime read as proof of an
      // empty set that was not actually empty. Holding on that report for good would strand such a
      // repository forever, so the hold expires: once the withdrawal is older than {@link
      // MaintenanceConfig#bumpNothingFoundHold()} it no longer holds, and the dispatcher offers the
      // same pending set once more. Opening a new request writes a new newest memo, so a set that
      // really is empty costs one cheap pre-run per hold period rather than being held forever.
      return newest.get().withdrawnAt.plus(config.bumpNothingFoundHold()).isAfter(Instant.now());
    }
    Instant now = Instant.now();
    Seen seen = releaseStates.get(requestId);
    ReleaseRequestClient.ReleaseState state;
    if (seen != null && seen.at().plus(config.bumpReleaseStateTtl()).isAfter(now)) {
      state = seen.state();
    } else {
      state = releases.state(row.catalogId, requestId);
      releaseStates.put(requestId, new Seen(state, now));
    }
    if (state.withdrawn() && foundNothing(state.detail())) {
      // qits-release withdrew it because its fold added nothing to main (qits-3995). That is the
      // "found nothing" the hold above is for, so it is recorded as one: without it the same
      // pending set was asked for again on the next tick, and withdrawn again, for ever.
      store.requestWithdrawn(requestId, state.detail(), now);
      return true;
    }
    return !state.withdrawn();
  }

  /**
   * What qits-release's withdrawal of a fold that adds nothing to main says (qits-3995), and what a
   * person who withdrew such a request by hand wrote before it did.
   */
  static final String ADDS_NOTHING = "adds nothing to main";

  static boolean foundNothing(String detail) {
    return detail != null && detail.contains(ADDS_NOTHING);
  }

  /**
   * A repository's whole release-request listing, open and {@code RELEASED} alike (qits-1251): the
   * unfiltered read {@link #held} needs to see a release in flight, cached exactly as every other
   * read here is, behind {@link MaintenanceConfig#bumpReleaseStateTtl()}.
   */
  private ReleaseRequestClient.Listing requests(String repoId) {
    Instant now = Instant.now();
    SeenListing seen = listings.get(repoId);
    if (seen != null && seen.at().plus(config.bumpReleaseStateTtl()).isAfter(now)) {
      return seen.listing();
    }
    ReleaseRequestClient.Listing listing = releases.requests(repoId);
    listings.put(repoId, new SeenListing(listing, now));
    return listing;
  }

  private static List<Change> storedChanges(String json) {
    List<Change> changes = new ArrayList<>();
    for (Map<String, Object> entry : MaintenanceStore.readObjects(json)) {
      changes.add(
          new Change(
              text(entry, "ecosystem"),
              text(entry, "manifestPath"),
              text(entry, "name"),
              text(entry, "from"),
              text(entry, "to"),
              text(entry, "location")));
    }
    return changes;
  }

  private static String text(Map<String, Object> entry, String key) {
    Object value = entry.get(key);
    return value == null ? null : value.toString();
  }

  /** Whether this repository's refusal is still standing, forgiving the ones that have aged out. */
  private boolean isRefused(String repository, Instant now) {
    synchronized (refused) {
      Instant at = refused.get(repository);
      if (at == null) {
        return false;
      }
      if (at.plus(config.bumpRefusalTtl()).isAfter(now)) {
        return true;
      }
      refused.remove(repository);
      return false;
    }
  }

  /** Every repository owed an INTERNAL bump right now, longest owed first. Records nothing. */
  public List<BumpOrder.Candidate> candidates() {
    return assess().candidates();
  }

  /**
   * The walk: every OK or UNREACHABLE repository ({@link #walked}) whose bumps are on and whose
   * INTERNAL group has something pending, flagged held when a request already carries it, with the
   * refused ones set aside.
   * Records nothing — {@code owed_since} is read as the ticks left it (qits-2094).
   *
   * <p><b>Held is a flag rather than a skip</b>: a held repository is still owed, and dropping it
   * would let its consumers go before the release they are waiting for.
   */
  public Assessment assess() {
    return assess(null);
  }

  /**
   * The walk, and — when {@code stampAt} is not null, which only {@link #tick()} passes — what it
   * found recorded as {@code owed_since} (qits-2094): stamped {@code stampAt} on every repository
   * with a non-empty pending set that carries none yet (refused and soon-to-be-blocked ones included,
   * so their wait is kept; a held one is not, a request already carries its debt), cleared on every
   * repository the walk finds owed nothing. A row that is UNREACHABLE is walked on the pins it kept
   * (qits-3024, {@link #walked}): a peer that could not be asked is not evidence that the debt was
   * paid. Only rows whose stamp actually changes are written.
   */
  private Assessment assess(Instant stampAt) {
    String group = GroupConfig.DEFAULT_GROUP;
    Instant now = Instant.now();
    Map<String, MtLatest> latest = PendingChanges.index(store.allLatest());
    List<BumpOrder.Candidate> candidates = new ArrayList<>();
    List<String> refusals = new ArrayList<>();
    Set<String> reofferOwed = new LinkedHashSet<>();
    Map<String, Instant> owedSince = new LinkedHashMap<>();
    Set<String> toStamp = new LinkedHashSet<>();
    Set<String> toClear = new LinkedHashSet<>();
    // The declared pact edges, read once for the walk (qits-1952): a provider owed a consumer's
    // first pact pin is owed a bump like any other, and its adoption rides the same request.
    Map<String, List<String>> pactConsumers =
        PactAdoptions.consumersByProvider(store.pactEdges());
    for (MtRepository row : store.repositories()) {
      if (!walked(row)) {
        if (row.owedSince != null) {
          toClear.add(row.name);
        }
        continue;
      }
      if (!row.dependencyBumps) {
        // OWED NOTHING, NOT HELD (qits-1784): archived, or `dependency-bumps: false`. Skipped before
        // its pending changes are even computed, so it never stands, is never picked and no
        // main-only request is opened for it — while its pins stay on the inventory for the GC.
        if (row.owedSince != null) {
          toClear.add(row.name);
        }
        continue;
      }
      List<MtGroup> groups = store.groups(row.name);
      if (groups.stream().noneMatch(candidate -> candidate.name.equals(group))) {
        if (row.owedSince != null) {
          toClear.add(row.name);
        }
        continue;
      }
      List<MtPin> pins =
          PactAdoptions.withAdoptions(
              row.name, store.pins(row.name), pactConsumers.getOrDefault(row.name, List.of()));
      List<Change> changes =
          PendingChanges.forGroup(pins, latest, groups, group, resolver::published);
      if (changes.isEmpty()) {
        // THE DEBT IS PAID (qits-2094): the next time it is owed, its wait starts afresh.
        if (row.owedSince != null) {
          toClear.add(row.name);
        }
        continue;
      }
      // OWED — refused or blocked, its wait goes on. A HELD one is not stamped afresh: a request
      // already carries it (its own main-only one, which cleared the stamp as it opened), so the
      // wait is being served; stamping it would hand it, once that request lands, an age that
      // counts from before the debt it is then owed (qits-2094). A stamp it already has is kept.
      Instant since = row.owedSince;
      if (isRefused(row.name, now)) {
        if (since == null && stampAt != null) {
          toStamp.add(row.name);
        }
        refusals.add(row.name);
        continue;
      }
      boolean held = held(row, changes);
      if (since == null && stampAt != null && !held) {
        since = stampAt;
        toStamp.add(row.name);
      }
      candidates.add(new BumpOrder.Candidate(row.name, group, changes, held));
      if (since != null) {
        owedSince.put(row.name, since);
      }
      if (row.reofferOwedAt != null) {
        reofferOwed.add(row.name);
      }
    }
    if (stampAt != null) {
      store.recordOwed(toStamp, toClear, stampAt);
    }
    if (!candidates.isEmpty()) {
      Map<String, Instant> lastDispatched = store.lastDispatchedAt();
      // OWED A RE-OFFER FIRST (qits-1578): a repository whose bump was stranded on a request that
      // closed was, by construction, reached recently — the order below alone would put it behind
      // the free room. held() above also lets it past its main-only memo (qits-3592).
      // THEN LONGEST OWED FIRST (qits-2094): the last dispatch alone starved a repository that
      // releases often — always "recently dispatched", it lost every freed slot for hours. It
      // still decides among repositories owed equally long, a fresh walk's stamps above all.
      candidates.sort(
          Comparator.comparing(
                  (BumpOrder.Candidate candidate) -> !reofferOwed.contains(candidate.repository()))
              .thenComparing(
                  (BumpOrder.Candidate candidate) -> owedSince.get(candidate.repository()),
                  Comparator.nullsLast(Comparator.naturalOrder()))
              .thenComparing(
                  (BumpOrder.Candidate candidate) ->
                      lastDispatched.getOrDefault(candidate.repository(), Instant.EPOCH))
              .thenComparing(BumpOrder.Candidate::repository));
    }
    return new Assessment(List.copyOf(candidates), List.copyOf(refusals), Map.copyOf(owedSince));
  }

  /**
   * <b>Whether the walk reads this row's pins at all: OK, and UNREACHABLE too</b> (qits-3024).
   *
   * <p>An UNREACHABLE row is one whose last scan could not ask the git host, and the scan keeps the
   * pins it had ({@code ScanService}: a peer that could not be asked is not evidence that a
   * repository stopped pinning anything). Its debt is therefore still stated, and skipping it made
   * the repository invisible to the dispatcher and to the standing until a push or the next nightly
   * scan read it again. Measured 2026-12-03: the 00:39Z scan met git-host timeouts and 502s on 28
   * repositories, and qits-agents-daemon, owed {@code qits/workspace-base}, stood nowhere for a day
   * while the standing answered NOTHING_OWED. Dispatching on the kept pins is safe: the main-only
   * request's pre-run plans every pin at its own fold, so a pin that went stale costs one withdrawn
   * request, never a wrong bump.
   *
   * <p>ABSENT, UNDECLARED and CONFIG_ERROR stay out: the catalog dropped or retired the first two,
   * and the third is a manifest nobody can plan against.
   */
  static boolean walked(MtRepository row) {
    return RepositoryStatus.OK.name().equals(row.status)
        || RepositoryStatus.UNREACHABLE.name().equals(row.status);
  }

  /**
   * Whether two change lists ask for the same thing, order-insensitively — compared on (ecosystem,
   * name, from, to): the manifest path and the location are how an edit is applied, not what it is.
   */
  private static boolean sameChanges(List<Change> recorded, List<Change> pending) {
    return keys(recorded).equals(keys(pending));
  }

  private static Set<String> keys(List<Change> changes) {
    Set<String> keys = new LinkedHashSet<>();
    for (Change change : changes) {
      keys.add(change.ecosystem() + "\0" + change.name() + "\0" + change.from() + "\0" + change.to());
    }
    return keys;
  }
}

package eu.wohlben.qits.maintenance.automation;

import eu.wohlben.qits.bootstrap.graph.Ecosystem;
import eu.wohlben.qits.maintenance.bump.ReleaseRequestClient;
import eu.wohlben.qits.maintenance.entity.MtPactEdge;
import eu.wohlben.qits.maintenance.entity.MtPin;
import eu.wohlben.qits.maintenance.entity.MtRepository;
import eu.wohlben.qits.maintenance.model.BumpTrigger;
import eu.wohlben.qits.maintenance.model.PinKind;
import eu.wohlben.qits.maintenance.model.RepositoryArchetype;
import eu.wohlben.qits.maintenance.pending.PactAdoptions;
import eu.wohlben.qits.maintenance.pending.PendingChanges;
import eu.wohlben.qits.maintenance.persistence.MaintenanceStore;
import eu.wohlben.qits.maintenance.work.WorkQueue;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.jboss.logging.Logger;

/**
 * <b>The one "latest moved" hook</b> (qits-1133): where {@code mt_latest} advances — a scan's poll,
 * a {@code SoftwareRelease}, and for a GITLINK a repository's {@code main} head moving to another
 * release ({@code latest/MainHeadLatest}, qits-1257; it was the {@code SCMRelease} before) — every
 * consumer of that dependency with an OPEN
 * release request has its {@code dependency-bump} re-planned on the request's current fold, so the
 * upgrade lands in the release that is already on its way instead of on a branch of its own.
 *
 * <p><b>Always on since R5</b>, which removed {@code qits.maintenance.pre-run.upstream.enabled}
 * with the group path it used to fall back to. The one switch left is the {@code dependency-bump}
 * kind's own ({@value DependencyBumpAutomation#SWITCH}): off, there is nothing to re-plan and this
 * is a no-op.
 *
 * <h2>What it does per consumer</h2>
 *
 * <ul>
 *   <li><b>An open request that is not READY</b> — PENDING, REJECTED, FAILED, CONFLICTED: {@link
 *       AutomationService#replan}. A FRESH plan opens nothing; a RUN plan's commit joins the request,
 *       re-folds it and (over there) cancels a QA run that was going. A READY request is not touched
 *       (Q2): it has its verdict and a person's push still re-folds it as before.
 *   <li><b>A fold in flight is frozen</b> (qits-3008): a request whose pre-run is RUNNING or whose
 *       QA run is queued or running is not re-planned for a {@code dependency-bump}, and no restart
 *       is counted. Its automations or its QA would start over for a bump the next request takes
 *       anyway. A fold held in front of QA by the upstream-in-flight gate is not in flight: that
 *       gate waits for exactly this re-plan.
 *   <li><b>The starvation guard.</b> A busy upstream could restart one request's pre-run for ever, so
 *       after {@value #STARVATION_RESTARTS} upstream restarts without a QA verdict — its {@code CI}
 *       gate PASSED or FAILED at the current fold, or the request past both PENDING and REJECTED —
 *       it is left alone until it has one. A plain REJECTED is not enough (qits-1199): qits-projects
 *       also lands a request there when a pre-run automation fails, before any QA ran. A verdict
 *       resets the count.
 *   <li><b>No open request</b>: nothing is re-planned. The dispatcher's next tick finds the
 *       repository owed and opens a main-only LOWEST request whose pre-run writes the bump —
 *       behind the same capacity gate and chain order every bump has always waited behind. <b>A
 *       GITLINK upstream also marks the consumer owed a re-offer</b> (qits-1653), which the
 *       dispatcher sorts first and clears when it opens that request: an embedded SPA — {@code
 *       qits-system-frontend} at {@code service/src/main/webui} — has one consumer and is not live
 *       until that consumer releases, and least-recently-dispatched puts a service it just served
 *       last, behind every other owed repository for hours. Maven, npm and the rest are never
 *       marked: a library has whole cascades of consumers, and marking them all would put every one
 *       first and erase the ordering. An unreadable listing marks nothing — it is not "no request".
 * </ul>
 *
 * <h2>And the estate (qits-1224)</h2>
 *
 * <p>A wrapper holds no INTERNAL pin — its gitlinks are {@code estate-pins}', never the bump's —
 * so the hook above never reaches it, and its {@code estate-pins} verdict is stored per fold: a
 * request folded before a member released is FRESH at that fold for ever. {@link #released} closes
 * that: a member whose {@code main} head moved to another release — its finalize merge, since
 * qits-1257; the cut tag before, which is how unfinalized releases reached a wrapper — re-plans
 * {@code estate-pins} on every open, not-READY
 * request of every wrapper of the member's project, through the same door, guard and restart
 * count. The plan itself reads the request's FOLD — its {@code .gitmodules} and one recursive tree
 * listing (qits-1258) — and answers FRESH where the member is not declared or its pin is current, so
 * "of the member's project" is the membership rule the plan already applies ({@code
 * EstatePinsAutomation.mainHeadRelease}), and nothing finer is guessed at from main's gitlinks — a
 * request's fold may declare a submodule main does not. A RUN plan is one commit on the kind's own
 * branch, joined like any other automation's.
 *
 * <p><b>Never inside the caller's transaction.</b> Two of the three callers are bus listeners whose
 * claim transaction must not hold an HTTP call open; the hook submits to {@link WorkQueue} and
 * returns, which is the outbox rule {@code SoftwareReleaseListener} already keeps.
 */
@ApplicationScoped
public class UpstreamReplan {

  private static final Logger LOG = Logger.getLogger(UpstreamReplan.class);

  /** Upstream restarts a request may have without a QA verdict before it is left alone. */
  public static final int STARVATION_RESTARTS = 3;

  @Inject DependencyBumpAutomation dependencyBump;

  @Inject EstatePinsAutomation estatePins;

  @Inject MaintenanceStore store;

  @Inject ReleaseRequestClient releases;

  @Inject AutomationService automations;

  @Inject WorkQueue queue;

  /** {@code mt_latest} advanced for one dependency. A no-op while dependency-bump is off. */
  public void latestMoved(Ecosystem ecosystem, String name) {
    if (!dependencyBump.enabled() || ecosystem == null || name == null) {
      return;
    }
    queue.submit(
        "re-plan the consumers of " + ecosystem.wireName() + " " + name,
        () -> replanConsumers(ecosystem, name));
  }

  /**
   * Every consumer of one dependency, each open request of each re-planned. Only an INTERNAL pin
   * makes a consumer: the bump never moves an EXTERNAL one (qits-1164), so its latest moving can
   * change no plan. A consumer's pact jar also makes its PROVIDER one before any pin exists — see
   * {@link #adopters} (qits-1952).
   */
  public void replanConsumers(Ecosystem ecosystem, String name) {
    if (!dependencyBump.enabled()) {
      return;
    }
    Set<String> consumers = new TreeSet<>();
    List<MtPin> pins = store.allPins();
    for (MtPin pin : pins) {
      if (ecosystem.wireName().equals(pin.ecosystem)
          && name.equals(pin.name)
          && PendingChanges.kindOf(pin) == PinKind.INTERNAL) {
        consumers.add(pin.repository);
      }
    }
    consumers.addAll(adopters(ecosystem, name, pins));
    for (String consumer : consumers) {
      try {
        Outcome outcome = replan(consumer, DependencyBumpAutomation.KIND);
        if (ecosystem == Ecosystem.GITLINK && outcome == Outcome.NO_OPEN_REQUEST) {
          // The embedding service is owed this release and nothing is on its way: first in the
          // dispatcher's queue, not last behind its own recent dispatch (qits-1653).
          store.markReofferOwed(consumer, Instant.now());
          LOG.infof("%s has no open release request; it is owed %s %s and goes first in the bump"
              + " queue", consumer, ecosystem.wireName(), name);
        }
      } catch (RuntimeException e) {
        // One consumer's failure costs that consumer, never the rest of the list.
        LOG.warnf("The upstream re-plan of %s for %s %s failed: %s", consumer,
            ecosystem.wireName(), name, e.toString());
      }
    }
  }

  /**
   * <b>The providers owed this jar as a FIRST pin</b> (qits-1952): a consumer's pact jar {@code
   * eu.wohlben.qits:<C>-pacts-<P>} has no pin in {@code P} until a bump adopts it, so the pin walk
   * above never finds {@code P} — and that was the whole bug: the jar's first adopted release
   * re-planned nobody. Every stored edge {@code C → P} whose coordinate is this name, where {@code P}
   * pins nothing of that name, is a provider to re-plan; once the pin exists it is found above like
   * any other consumer. Whether {@code P} has a sibling to clone is the plan's to decide.
   */
  private Set<String> adopters(Ecosystem ecosystem, String name, List<MtPin> pins) {
    Set<String> providers = new TreeSet<>();
    if (ecosystem != Ecosystem.MAVEN || !name.startsWith(PactAdoptions.GROUP + ":")) {
      return providers;
    }
    for (MtPactEdge edge : store.pactEdges()) {
      if (!name.equals(
          PactAdoptions.coordinate(edge.consumerRepository, edge.providerRepository))) {
        continue;
      }
      boolean pinned =
          pins.stream()
              .anyMatch(
                  pin ->
                      edge.providerRepository.equals(pin.repository)
                          && ecosystem.wireName().equals(pin.ecosystem)
                          && name.equals(pin.name));
      if (!pinned) {
        providers.add(edge.providerRepository);
      }
    }
    return providers;
  }

  /**
   * A consumer's scan stored a NEW pact edge (qits-1952): its provider's open requests are re-planned
   * for the adoption that may now be owed. A no-op while dependency-bump is off.
   */
  public void pactDeclared(String consumer, String provider) {
    if (!dependencyBump.enabled() || provider == null) {
      return;
    }
    queue.submit(
        "re-plan " + provider + " for the pact " + consumer + " declares",
        () -> {
          try {
            replan(provider, DependencyBumpAutomation.KIND);
          } catch (RuntimeException e) {
            LOG.warnf("The re-plan of %s for the pact %s declares failed: %s", provider, consumer,
                e.toString());
          }
        });
  }

  /**
   * One repository's GITLINK latest moved to the release its {@code main} head now carries
   * (qits-1224, qits-1257). A no-op while estate-pins is off.
   *
   * <p><b>After the row is written, and separate from {@link #latestMoved}</b>: the estate plan reads
   * a member's GITLINK latest, so a re-plan queued before that row is written could plan against the
   * previous release and answer FRESH; and {@link #latestMoved} is a no-op while dependency-bump is
   * off, which says nothing about estate pins. Until qits-1257 this fired on every ledger write of an
   * {@code SCMRelease} — on a tag that was cut, finalized or not, which is how qits-qits-rr-137 came
   * to pin two releases that never finalized.
   */
  public void released(String repository) {
    if (!estatePins.enabled() || repository == null) {
      return;
    }
    queue.submit(
        "re-plan the estate pins over " + repository, () -> replanWrappers(repository));
  }

  /**
   * Every wrapper of the released repository's project, each open request of each re-planned for
   * its estate pins. The repository itself is never its own member.
   */
  public void replanWrappers(String repository) {
    if (!estatePins.enabled()) {
      return;
    }
    Optional<MtRepository> member = store.repository(repository);
    if (member.isEmpty() || member.get().project == null) {
      return;
    }
    Set<String> wrappers = new TreeSet<>();
    for (MtRepository row : store.repositories()) {
      if (!repository.equals(row.name)
          && Objects.equals(member.get().project, row.project)
          && RepositoryArchetype.of(row.archetype)
              .filter(archetype -> archetype == RepositoryArchetype.PROJECT)
              .isPresent()) {
        wrappers.add(row.name);
      }
    }
    for (String wrapper : wrappers) {
      try {
        replan(wrapper, EstatePinsAutomation.KIND);
      } catch (RuntimeException e) {
        // One wrapper's failure costs that wrapper, never the rest of the list.
        LOG.warnf("The estate re-plan of %s for a release of %s failed: %s", wrapper, repository,
            e.toString());
      }
    }
  }

  /**
   * What {@link #replan} found (qits-1653): only {@link #NO_OPEN_REQUEST} is acted on, by {@link
   * #replanConsumers} for a GITLINK upstream.
   */
  enum Outcome {
    /** The listing was read and holds no open request: the dispatcher opens one when owed. */
    NO_OPEN_REQUEST,
    /** At least one open request was there; each was re-planned, or left alone by its own rule. */
    REPLANNED,
    /** Nothing could be asked: no catalog row to address, or a listing that could not be read. */
    SKIPPED
  }

  /**
   * One repository: re-plan one kind on each open, not-READY request, minding the guard. The answer
   * says whether the repository had no open request at all — an unreadable listing is {@link
   * Outcome#SKIPPED}, never that.
   */
  Outcome replan(String repository, String kind) {
    Optional<MtRepository> row = store.repository(repository);
    if (row.isEmpty() || row.get().catalogId == null || row.get().catalogId.isBlank()) {
      return Outcome.SKIPPED;
    }
    ReleaseRequestClient.Listing listing = releases.openRequests(row.get().catalogId);
    if (!listing.readable()) {
      LOG.warnf("The open release requests of %s could not be read: %s", repository,
          listing.error());
      return Outcome.SKIPPED;
    }
    List<ReleaseRequestClient.Listed> open = listing.requests();
    if (open.isEmpty()) {
      LOG.debugf("%s has no open release request; the dispatcher opens one when it is owed",
          repository);
      return Outcome.NO_OPEN_REQUEST;
    }
    for (ReleaseRequestClient.Listed request : open) {
      if ("READY".equals(request.state())) {
        LOG.debugf("The release request %s of %s is READY and is not re-planned by an upstream",
            request.id(), repository);
        continue;
      }
      Instant now = Instant.now();
      if (request.verdict()) {
        store.resetUpstreamRestarts(request.id(), now);
      }
      if (DependencyBumpAutomation.KIND.equals(kind) && request.foldInFlight()) {
        // THE FOLD IN FLIGHT IS FROZEN (qits-3008): its automations or its QA are at work on it, and
        // a bump commit now would re-fold it and start them over. The release goes to the next
        // request, whose pre-run plans it; nothing is opened, so no restart is counted.
        LOG.infof(
            "The release request %s of %s is in flight (pre-run %s, QA %s); an upstream release"
                + " does not re-plan its %s, the next request takes the bump",
            request.id(), repository, request.preRun(), request.qa(), kind);
        continue;
      }
      int restarts = store.upstreamRestarts(request.id());
      if (restarts >= STARVATION_RESTARTS) {
        LOG.infof(
            "The release request %s of %s was restarted %d times by upstream releases without a QA"
                + " verdict; it is left alone until it has one",
            request.id(), repository, restarts);
        continue;
      }
      try {
        UUID id =
            automations.replan(
                repository, request.id(), kind, BumpTrigger.UPSTREAM);
        if (id != null) {
          store.recordUpstreamRestart(request.id(), repository, now);
          LOG.infof("An upstream release re-planned the %s of %s for %s as %s", kind,
              repository, request.id(), id);
        }
      } catch (RuntimeException e) {
        // A 409 (one already active, the request settled) or an undecidable plan: the next upstream
        // release asks again, and the request's own fold trigger is what settles it meanwhile.
        LOG.infof("The upstream re-plan of %s's %s for %s was not opened: %s", repository, kind,
            request.id(), e.getMessage());
      }
    }
    return Outcome.REPLANNED;
  }
}

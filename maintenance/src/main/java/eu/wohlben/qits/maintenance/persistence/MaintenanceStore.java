package eu.wohlben.qits.maintenance.persistence;

import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.bootstrap.graph.Ecosystem;
import eu.wohlben.qits.bootstrap.graph.manifest.ParsedPin;
import eu.wohlben.qits.db.DbRetry;
import eu.wohlben.qits.id.Ids;
import eu.wohlben.qits.maintenance.bump.CiClient;
import eu.wohlben.qits.maintenance.bump.ReleaseRequestClient;
import eu.wohlben.qits.maintenance.entity.MtArtifact;
import eu.wohlben.qits.maintenance.entity.MtArtifactComponent;
import eu.wohlben.qits.maintenance.entity.MtArtifactEdge;
import eu.wohlben.qits.maintenance.entity.MtAutomationDeferral;
import eu.wohlben.qits.maintenance.entity.MtBranch;
import eu.wohlben.qits.maintenance.entity.MtBump;
import eu.wohlben.qits.maintenance.entity.MtBumpDependency;
import eu.wohlben.qits.maintenance.entity.MtFinalizedRelease;
import eu.wohlben.qits.maintenance.entity.MtGitlinkPin;
import eu.wohlben.qits.maintenance.entity.MtGitlinkTree;
import eu.wohlben.qits.maintenance.entity.MtGroup;
import eu.wohlben.qits.maintenance.entity.MtLatest;
import eu.wohlben.qits.maintenance.entity.MtLatestAdoption;
import eu.wohlben.qits.maintenance.entity.MtMainPin;
import eu.wohlben.qits.maintenance.entity.MtPactEdge;
import eu.wohlben.qits.maintenance.entity.MtPin;
import eu.wohlben.qits.maintenance.entity.MtPublishedArtifact;
import eu.wohlben.qits.maintenance.entity.MtRelease;
import eu.wohlben.qits.maintenance.entity.MtReleasePactProviders;
import eu.wohlben.qits.maintenance.entity.MtReleasePin;
import eu.wohlben.qits.maintenance.entity.MtReleaseRequest;
import eu.wohlben.qits.maintenance.entity.MtRepository;
import eu.wohlben.qits.maintenance.entity.MtSbomCheckRun;
import eu.wohlben.qits.maintenance.entity.MtSbomTicket;
import eu.wohlben.qits.maintenance.entity.MtSbomTicketVersion;
import eu.wohlben.qits.maintenance.entity.MtScan;
import eu.wohlben.qits.maintenance.dto.SkippedVersionDto;
import eu.wohlben.qits.maintenance.error.BumpAlreadyActiveException;
import eu.wohlben.qits.maintenance.latest.LatestLookup;
import eu.wohlben.qits.maintenance.latest.VersionOrder;
import eu.wohlben.qits.maintenance.manifest.DependencyBumps;
import eu.wohlben.qits.maintenance.manifest.GroupConfig;
import eu.wohlben.qits.maintenance.model.BranchState;
import eu.wohlben.qits.maintenance.model.BumpMode;
import eu.wohlben.qits.maintenance.model.BumpStatus;
import eu.wohlben.qits.maintenance.model.BumpTrigger;
import eu.wohlben.qits.maintenance.model.GroupSource;
import eu.wohlben.qits.maintenance.model.PinKind;
import eu.wohlben.qits.maintenance.model.ReleaseOrigin;
import eu.wohlben.qits.maintenance.model.RepositoryStatus;
import eu.wohlben.qits.maintenance.model.SbomStatus;
import eu.wohlben.qits.maintenance.model.ScanScope;
import eu.wohlben.qits.maintenance.model.ScanStatus;
import eu.wohlben.qits.maintenance.sbom.ParsedSbom;
import io.quarkus.hibernate.orm.panache.PanacheRepositoryBase;
import io.quarkus.panache.common.Sort;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.control.ActivateRequestContext;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * The only writer of every table in this schema, and the reader the API uses.
 *
 * <p><b>Every method activates a request context</b>, because the caller is usually the worker
 * thread and a Hibernate session is bound to that context. A route's call already has one and
 * activating a second is a no-op, so one annotation covers both callers.
 *
 * <p><b>Every METHOD is a {@code DbRetry.inNewTx} — reads included.</b> {@code inNewTx} owns the
 * transaction boundary, which is the only way a retry can tell "the body threw, so it certainly
 * never committed" from "the transaction manager reported it" — Narayana spells a lost commit and a
 * real rollback with the same exception. Each write ends with a flush, which keeps a lost connection
 * on the body's side of that line.
 *
 * <p><b>And the reads are in for a second reason, which is why the rule is UNIFORM rather than
 * audited.</b> A durable bus frame is handled INSIDE the eventstream datasource's claim
 * transaction. A BARE read on this datasource from that path enlists a second, non-XA connection
 * into that claim — and the next {@code inNewTx} then dies on "failed to enlist / exception in
 * association of connection to existing transaction", the frame is classified retryable, and the
 * consumer wedges for ever behind one frame. That was measured twice: 2026-09-02, through the graph
 * fix's new {@code repositoryName} read, and again on 2026-09-03 through {@link #groups(String)},
 * reached from {@code ScmEventListener.onMaintenanceBranchReleased}. The first fix spot-audited the
 * four methods a listener was then known to touch; the second wedge came through a fifth. <b>Spot-
 * auditing has failed twice, so it is not the rule any more</b> — a read from a bus path must never
 * enlist this datasource into somebody else's claim transaction, and the only way to know that of
 * every method is for every method to own its transaction. A caller that is not a listener pays one
 * transaction it did not need, which is the cheap side of this trade.
 *
 * <p>The entities here are flat — every column a scalar, no association and nothing LAZY — so an
 * entity read inside its own transaction is fully materialized before it detaches, and every listing
 * is a {@code list()} taken inside the same boundary. Nothing outside this class mutates a row it
 * was handed.
 *
 * <p><b>One repository's inventory is replaced in ONE transaction.</b> Pins and groups are deleted
 * and rewritten together with the row that carries the sha they were read at; a scan that committed
 * the delete and failed the insert would leave a repository looking as though it pins nothing,
 * which is also what "nothing pending" looks like.
 */
@ApplicationScoped
public class MaintenanceStore implements PanacheRepositoryBase<MtRepository, String> {

  private static final ObjectMapper JSON = new ObjectMapper();

  /**
   * The release-request states in which a green GROUP bump is still listed as pending —
   * qits-projects' re-armable set, the states in which a request still takes a branch. Read by
   * {@link #pendingBumps} and {@link #groupBumpsAwaitingRelease} alike, so the list a person reads
   * and the rows the legacy sweep reconciles cannot drift apart (qits-1895).
   */
  public static final List<String> GROUP_RELEASE_OPEN =
      List.of("PENDING", "READY", "REJECTED", "FAILED", "CONFLICTED");

  /** The {@code release_request_id} sentinels that say no request is owed at all. */
  private static final List<String> GROUP_RELEASE_ENDED =
      List.of(ReleaseRequestClient.CONVERGED, ReleaseRequestClient.REFUSED);

  // --- the inventory ------------------------------------------------------------------------

  /**
   * Replaces one repository's whole inventory: the row, its pins and its groups.
   *
   * @param kindOf what can be done with a pin — passed in rather than injected, because the rule is
   *     configuration and this class is storage
   * @param catalogId the catalog row's own id, kept so another context's spelling of this
   *     repository can be read back as a name. See {@link #repositoryName(String)}.
   * @param archetype what the catalog says this repository IS, verbatim and unvalidated —
   *     <b>written exactly as given, null included</b>. See the note at the assignment for why this
   *     one field does not follow {@code catalogId}'s never-null-an-existing-value rule.
   */
  @ActivateRequestContext
  public void replaceInventory(
      String name,
      String project,
      String catalogId,
      String archetype,
      String mainBranch,
      RepositoryStatus status,
      String headSha,
      String message,
      List<ParsedPin> pins,
      List<GroupConfig.Group> groups,
      GroupSource groupSource,
      java.util.function.Function<ParsedPin, PinKind> kindOf,
      Instant now) {
    try {
      replaceInventoryWrite(
          name,
          project,
          catalogId,
          archetype,
          mainBranch,
          status,
          headSha,
          message,
          pins,
          groups,
          groupSource,
          kindOf,
          now);
    } finally {
      adoptionInputsChanged();
    }
  }

  private void replaceInventoryWrite(
      String name,
      String project,
      String catalogId,
      String archetype,
      String mainBranch,
      RepositoryStatus status,
      String headSha,
      String message,
      List<ParsedPin> pins,
      List<GroupConfig.Group> groups,
      GroupSource groupSource,
      java.util.function.Function<ParsedPin, PinKind> kindOf,
      Instant now) {
    replaceInventory(
        name, project, catalogId, archetype, mainBranch, status, headSha, message, pins, groups,
        groupSource, kindOf, List.of(), now);
  }

  /**
   * The same replacement, with the npm pins the repository reaches THROUGH ITS GITLINKS written
   * beside its own — in the one transaction, so {@code GET /pins} never reads a repository whose
   * gitlink rows belong to a different scan than its gitlinks. See {@link MtGitlinkPin} for why
   * they are a table of their own rather than {@code mt_pin} rows.
   *
   * @param gitlinkPins every row to serve for this repository, the kept ones of an unreadable tree
   *     included — the caller decided which; this replaces the repository's rows with exactly these
   */
  @ActivateRequestContext
  public void replaceInventory(
      String name,
      String project,
      String catalogId,
      String archetype,
      String mainBranch,
      RepositoryStatus status,
      String headSha,
      String message,
      List<ParsedPin> pins,
      List<GroupConfig.Group> groups,
      GroupSource groupSource,
      java.util.function.Function<ParsedPin, PinKind> kindOf,
      List<GitlinkPin> gitlinkPins,
      Instant now) {
    try {
      replaceInventoryWrite(
          name,
          project,
          catalogId,
          archetype,
          mainBranch,
          status,
          headSha,
          message,
          pins,
          groups,
          groupSource,
          kindOf,
          gitlinkPins,
          now);
    } finally {
      adoptionInputsChanged();
    }
  }

  private void replaceInventoryWrite(
      String name,
      String project,
      String catalogId,
      String archetype,
      String mainBranch,
      RepositoryStatus status,
      String headSha,
      String message,
      List<ParsedPin> pins,
      List<GroupConfig.Group> groups,
      GroupSource groupSource,
      java.util.function.Function<ParsedPin, PinKind> kindOf,
      List<GitlinkPin> gitlinkPins,
      Instant now) {
    replaceInventory(
        name, project, catalogId, archetype, mainBranch, status, headSha, message, pins, groups,
        groupSource, kindOf, gitlinkPins, DependencyBumps.ON, now);
  }

  /**
   * The same replacement, with whether the repository is owed dependency bumps (qits-1784) written
   * on the row in the same transaction — so the dispatcher never reads fresh pins beside a stale
   * decision about them.
   *
   * <p><b>Off is not a status and costs no pin.</b> The row keeps the status the read gave it and
   * every pin is written as usual: unlike an UNDECLARED row, an archived repository is still a
   * repository whose pins the artifact GC must keep. Only {@code BumpDispatcher} and the withdrawal
   * read the two columns.
   *
   * @param bumps the read's decision; null reads as on
   */
  @ActivateRequestContext
  public void replaceInventory(
      String name,
      String project,
      String catalogId,
      String archetype,
      String mainBranch,
      RepositoryStatus status,
      String headSha,
      String message,
      List<ParsedPin> pins,
      List<GroupConfig.Group> groups,
      GroupSource groupSource,
      java.util.function.Function<ParsedPin, PinKind> kindOf,
      List<GitlinkPin> gitlinkPins,
      DependencyBumps bumps,
      Instant now) {
    try {
      replaceInventoryWrite(
          name,
          project,
          catalogId,
          archetype,
          mainBranch,
          status,
          headSha,
          message,
          pins,
          groups,
          groupSource,
          kindOf,
          gitlinkPins,
          bumps,
          now);
    } finally {
      adoptionInputsChanged();
    }
  }

  private void replaceInventoryWrite(
      String name,
      String project,
      String catalogId,
      String archetype,
      String mainBranch,
      RepositoryStatus status,
      String headSha,
      String message,
      List<ParsedPin> pins,
      List<GroupConfig.Group> groups,
      GroupSource groupSource,
      java.util.function.Function<ParsedPin, PinKind> kindOf,
      List<GitlinkPin> gitlinkPins,
      DependencyBumps bumps,
      Instant now) {
    DependencyBumps decided = bumps == null ? DependencyBumps.ON : bumps;
    DbRetry.runInNewTx(
        "replace the inventory of " + name,
        () -> {
          // EVERY FIELD BEFORE THE PERSIST. `MtPin.delete` below is a query, and Hibernate flushes
          // before one — so a row persisted with its not-null columns still unset fails the flush
          // rather than the insert, naming a column nobody was writing at the time.
          MtRepository row = findById(name);
          boolean fresh = row == null;
          if (fresh) {
            row = new MtRepository();
            row.name = name;
          }
          row.project = project;
          // NEVER NULLED BY A SCAN THAT DID NOT SEE ONE. A catalog listing without an id says
          // nothing about the id this row already carries, and clearing it would take the
          // translation away from every graph row that still needs it.
          if (catalogId != null && !catalogId.isBlank()) {
            row.catalogId = catalogId;
          }
          // AND THIS ONE IS WRITTEN UNCONDITIONALLY, null included — deliberately the opposite of
          // the line above. The catalog is authoritative about what a repository IS on every scan:
          // a repository re-classified over there, or one whose archetype was cleared, must read
          // that way here on the next pass. Nothing in this database survives on a stale archetype
          // the way the graph's rows survive on a stale catalog_id, so there is nothing for a
          // never-null guard to protect and a re-classification it would silently ignore.
          row.archetype = archetype;
          row.mainBranch = mainBranch;
          row.status = status.name();
          row.headSha = headSha;
          row.message = message;
          row.lastScanAt = now;
          row.dependencyBumps = decided.on();
          row.dependencyBumpsReason = decided.reason();
          if (fresh) {
            persist(row);
          }

          MtPin.delete("repository", name);
          for (ParsedPin pin : pins) {
            MtPin stored = new MtPin();
            stored.id = Ids.newId();
            stored.repository = name;
            stored.manifestPath = pin.manifestPath();
            stored.ecosystem = pin.ecosystem().wireName();
            stored.name = pin.name();
            stored.version = pin.version();
            stored.range = pin.range();
            stored.kind = kindOf.apply(pin).name();
            stored.location = pin.location();
            stored.persist();
          }

          MtGroup.delete("repository", name);
          int ordinal = 0;
          for (GroupConfig.Group group : groups) {
            MtGroup stored = new MtGroup();
            stored.id = Ids.newId();
            stored.repository = name;
            stored.name = group.name();
            stored.ordinal = ordinal++;
            stored.patterns = writeJson(group.patterns());
            // A KIND GROUP CLAIMS BY KIND AND CARRIES NO GLOBS; a configured one is the other way
            // round. The column is nullable because those are the two shapes, not three.
            stored.kind = group.kind() == null ? null : group.kind().name();
            stored.source = (groupSource == null ? GroupSource.DEFAULT : groupSource).name();
            stored.persist();
          }

          MtGitlinkPin.delete("repository", name);
          for (GitlinkPin pin : gitlinkPins == null ? List.<GitlinkPin>of() : gitlinkPins) {
            MtGitlinkPin stored = new MtGitlinkPin();
            stored.id = Ids.newId();
            stored.repository = name;
            stored.gitlinkPath = pin.gitlinkPath();
            stored.submodule = pin.submodule();
            stored.sha = pin.sha();
            stored.ecosystem = pin.ecosystem();
            stored.name = pin.name();
            stored.version = pin.version();
            stored.manifestPath = pin.manifestPath();
            stored.persist();
          }
          getEntityManager().flush();
        });
  }

  /**
   * One npm pin a repository reaches through a gitlink, as {@link #replaceInventory} writes it.
   *
   * @param gitlinkPath where the gitlink sits in the carrying repository
   * @param submodule the submodule's repository name
   * @param sha the commit the submodule's tree was read at
   * @param ecosystem the wire name — {@code npm}
   * @param name the package
   * @param version the lock's resolved version
   * @param manifestPath the submodule's manifest, prefixed by {@code gitlinkPath}
   */
  public record GitlinkPin(
      String gitlinkPath,
      String submodule,
      String sha,
      String ecosystem,
      String name,
      String version,
      String manifestPath) {

    /** A stored row back as the value it was written from — what a kept row is re-written as. */
    public static GitlinkPin of(MtGitlinkPin row) {
      return new GitlinkPin(
          row.gitlinkPath, row.submodule, row.sha, row.ecosystem, row.name, row.version,
          row.manifestPath);
    }
  }

  /**
   * One npm pin a submodule's tree declared, as {@link MtGitlinkTree#pins} holds it.
   *
   * @param manifestPath relative to the SUBMODULE's root
   */
  public record TreePin(String name, String version, String manifestPath) {}

  /**
   * What the submodule's tree at {@code sha} was read to pin, if it has been read — empty when it
   * never was, and a present empty list when it was and pins nothing.
   */
  @ActivateRequestContext
  public Optional<List<TreePin>> gitlinkTree(String submodule, String sha) {
    return DbRetry.inNewTx(
        "read the cached tree of " + submodule + " at " + sha,
        () -> {
          MtGitlinkTree row =
              MtGitlinkTree.find("submodule = ?1 and sha = ?2", submodule, sha).firstResult();
          if (row == null) {
            return Optional.<List<TreePin>>empty();
          }
          List<TreePin> pins = new java.util.ArrayList<>();
          for (Map<String, Object> pin : readObjects(row.pins)) {
            pins.add(
                new TreePin(
                    String.valueOf(pin.get("name")),
                    String.valueOf(pin.get("version")),
                    String.valueOf(pin.get("manifestPath"))));
          }
          return Optional.of(List.copyOf(pins));
        });
  }

  /**
   * Remembers what one submodule tree pins. <b>Write-once</b>: a commit's tree never changes, so a
   * row already there is left as it is rather than rewritten.
   */
  @ActivateRequestContext
  public void recordGitlinkTree(String submodule, String sha, List<TreePin> pins, Instant now) {
    DbRetry.runInNewTx(
        "remember the tree of " + submodule + " at " + sha,
        () -> {
          if (MtGitlinkTree.count("submodule = ?1 and sha = ?2", submodule, sha) > 0) {
            return;
          }
          MtGitlinkTree row = new MtGitlinkTree();
          row.id = Ids.newId();
          row.submodule = submodule;
          row.sha = sha;
          row.pins = writeJson(pins);
          row.readAt = now;
          row.persist();
          getEntityManager().flush();
        });
  }

  /** The npm rows one repository reaches through its gitlinks, as the last scan wrote them. */
  @ActivateRequestContext
  public List<MtGitlinkPin> gitlinkPins(String repository) {
    return DbRetry.inNewTx(
        "read the gitlink pins of one repository",
        () ->
            MtGitlinkPin.find(
                    "repository = ?1", Sort.by("gitlinkPath").and("name"), repository)
                .list());
  }

  /** Every npm row reached through a gitlink, on the platform — the GC's pin source reads it. */
  @ActivateRequestContext
  public List<MtGitlinkPin> allGitlinkPins() {
    return DbRetry.inNewTx(
        "read every gitlink pin",
        () ->
            MtGitlinkPin.findAll(Sort.by("repository").and("gitlinkPath").and("name")).list());
  }

  /**
   * Records an outcome that says nothing about the pins — an unreachable git host.
   *
   * <p><b>The pins are left standing.</b> A peer that could not be asked is not evidence that a
   * repository stopped pinning anything, and wiping the inventory on every hiccup would make the
   * UI's "pending" flicker to zero whenever the git host restarted.
   */
  @ActivateRequestContext
  public void markRepository(
      String name,
      String project,
      String catalogId,
      String archetype,
      RepositoryStatus status,
      String message,
      Instant now) {
    try {
      markRepositoryWrite(name, project, catalogId, archetype, status, message, now);
    } finally {
      adoptionInputsChanged();
    }
  }

  private void markRepositoryWrite(
      String name,
      String project,
      String catalogId,
      String archetype,
      RepositoryStatus status,
      String message,
      Instant now) {
    DbRetry.runInNewTx(
        "mark " + name + " " + status,
        () -> {
          MtRepository row = findById(name);
          boolean fresh = row == null;
          if (fresh) {
            row = new MtRepository();
            row.name = name;
          }
          if (project != null) {
            row.project = project;
          }
          if (catalogId != null && !catalogId.isBlank()) {
            row.catalogId = catalogId;
          }
          // Unconditionally, null included, and for the same reason {@link #replaceInventory}
          // gives: the caller of this method reached it holding a CatalogEntry, so the archetype
          // it passes is what the catalog answered this scan — including the catalog answering
          // nothing. A repository the git host would not talk about is still a repository
          // qits-projects has an opinion about.
          row.archetype = archetype;
          row.status = status.name();
          row.message = message;
          row.lastScanAt = now;
          if (fresh) {
            persist(row);
          }
          getEntityManager().flush();
        });
  }

  /**
   * <b>THE INVENTORY FOLLOWS THE CATALOG OUT, NOT ONLY IN.</b> Every row whose name the catalog no
   * longer lists is marked {@link RepositoryStatus#ABSENT} and loses its pins and its groups.
   *
   * <p>Until 2026-09-03 a scan only ever UPSERTED what the catalog listed, so a repository that was
   * renamed or deleted kept the status, the pins and the groups of the last scan that found it —
   * for ever, because nothing else writes those rows. Measured on the first nightly bump: 96
   * repository rows against a catalog of 48, ~800 pending changes counted against pins nothing can
   * edit, and 23 of 30 bumps FAILED with {@code no run recorded for MaintenanceBump} because the
   * clock was bumping pre-rename ghosts (qits-spa-artifacts, qits-stt, qits-projects,
   * qits-platform-spa-*). An inventory is a CACHE of the catalog's world, and a cache that only ever
   * grows is not one.
   *
   * <p><b>The row is KEPT rather than deleted</b>, and that is the point of ABSENT existing as a
   * status. The name still answers on {@code GET /repositories/{name}} with an honest sentence
   * instead of a 404 that says nothing about why, and {@code catalog_id} — the translation every
   * {@code mt_artifact} row written under another context's spelling still needs — survives with it.
   *
   * <p><b>The pins and the groups go</b>, because they are the cache: a repository the catalog
   * dropped contributes no pending change, is owed no bump (see {@code BumpDispatcher}, which
   * additionally skips everything that is not OK), and has no line anybody
   * could edit. <b>So do the pact edges it declares as a consumer</b> ({@code mt_pact_edge},
   * qits-3038): only its own scan ever replaced them, so a dropped consumer's edges outlived it and
   * every provider it had named was offered its pact jar as an adoption again, release after
   * release. <b>{@code mt_branch} is left standing</b>, with {@code mt_scan} and {@code mt_bump}:
   * those three are the LOG of what was asked and what came back, derivable from nothing, and a
   * repository leaving the catalog does not un-push a branch that was pushed.
   *
   * <p><b>A repository that RETURNS needs nothing from here.</b> The next scan lists it again and
   * {@link #replaceInventory} writes OK with fresh pins and fresh groups over the ABSENT row.
   *
   * <p><b>An empty listing reconciles NOTHING</b>, whatever the caller believes it read. That is the
   * one failure mode with teeth — a catalog that answered `[]`, or a caller that reached here with a
   * partial listing, would mark the whole inventory absent and wipe every pin in one transaction.
   * The caller guards it too (a scan of a single repository never calls this, and a failed catalog
   * read closes the scan before it gets here); this is the belt under that brace, because the cost
   * of the two guards disagreeing is the whole store.
   *
   * @param listed every name the catalog answered — the WHOLE catalog, never a filtered subset
   * @param message the sentence the dropped rows carry
   * @return the names newly dropped, which is what is worth a log line; a row already ABSENT for
   *     this reason is rewritten idempotently and not reported again
   */
  @ActivateRequestContext
  public List<String> reconcileCatalog(
      java.util.Collection<String> listed, String message, Instant now) {
    try {
      return reconcileCatalogWrite(listed, message, now);
    } finally {
      adoptionInputsChanged();
    }
  }

  private List<String> reconcileCatalogWrite(
      java.util.Collection<String> listed, String message, Instant now) {
    if (listed == null || listed.isEmpty()) {
      return List.of();
    }
    List<String> names = List.copyOf(listed);
    return DbRetry.inNewTx(
        "reconcile the inventory against the catalog",
        () -> {
          return markAbsent(find("name not in ?1", names).list(), message, now);
        });
  }

  /**
   * <b>Every row a RENAME left behind, marked ABSENT on every scan — a scan of one repository
   * included</b> (qits-1840).
   *
   * <p>A rename in qits-projects keeps the catalog row's id, so after one the store holds two rows
   * carrying the same {@code catalog_id}: the old name, still OK with the pins and the groups its
   * last scan wrote, and the new name, which the very next push scanned in as OK beside it. Only
   * {@link #reconcileCatalog} ever retired the old one, and only a FULL scan calls that — the
   * nightly cron. Until it ran, both rows were live, and every reader that resolves a shared id by
   * "live first, then the lowest name" handed the bump path the OLD name. Measured live:
   * {@code qits-platform-access-cli} and {@code qits-platform-access-monorepo}, one catalog id,
   * and bumps FAILING with {@code no changelog for qits-platform-access-cli} because the changelogs
   * are published under the name the repository has now.
   *
   * <p><b>Why this needs no full scan when {@code reconcileCatalog} does.</b> The rule that a scan
   * of one repository never reconciles is about EVIDENCE: a listing filtered down to one name says
   * nothing about the other forty-seven. But a scan of one repository does not read a filtered
   * listing — it reads the WHOLE catalog and filters it afterwards — and the evidence this method
   * acts on is narrower than "unlisted": the catalog answered this row's {@code catalog_id} under
   * a DIFFERENT name, and did not answer this row's name at all. That is the catalog saying, in so
   * many words, that the row was renamed. So:
   *
   * <ul>
   *   <li><b>a row whose name IS listed is never touched</b>, whatever its id — the query excludes
   *       it outright, so two listed repositories that somehow share an id both stay live;
   *   <li><b>a row with no {@code catalog_id} is never touched</b> — there is no rename to see;
   *   <li><b>an empty listing touches nothing</b>, the same belt as {@code reconcileCatalog}'s:
   *       the caller already closes a scan whose catalog read failed or listed nothing before it
   *       gets here.
   * </ul>
   *
   * <p><b>The treatment is {@code reconcileCatalog}'s, row for row</b> — status ABSENT, the given
   * sentence, pins, groups, gitlink pins and main pins gone, the row and its {@code catalog_id}
   * kept — and the caller passes the same sentence, so the next full scan rewrites the row
   * idempotently instead of reporting it dropped a second time.
   *
   * @param listedByCatalogId every catalog id the listing answered, to the name it answered it
   *     under; ids the listing did not carry are simply absent
   * @param listed every name the catalog answered — the WHOLE listing, never a filtered subset
   * @param message the sentence the retired rows carry
   * @return the names newly retired, which is what is worth a log line
   */
  @ActivateRequestContext
  public List<String> retireRenamed(
      Map<String, String> listedByCatalogId,
      Collection<String> listed,
      String message,
      Instant now) {
    try {
      return retireRenamedWrite(listedByCatalogId, listed, message, now);
    } finally {
      adoptionInputsChanged();
    }
  }

  private List<String> retireRenamedWrite(
      Map<String, String> listedByCatalogId,
      Collection<String> listed,
      String message,
      Instant now) {
    if (listedByCatalogId == null
        || listedByCatalogId.isEmpty()
        || listed == null
        || listed.isEmpty()) {
      return List.of();
    }
    Map<String, String> byId = Map.copyOf(listedByCatalogId);
    List<String> names = List.copyOf(listed);
    return DbRetry.inNewTx(
        "retire the repositories a rename left behind",
        () -> {
          List<MtRepository> renamed =
              find("catalogId in ?1 and name not in ?2", List.copyOf(byId.keySet()), names)
                  .list()
                  .stream()
                  .filter(row -> row.catalogId != null && !row.catalogId.isBlank())
                  // Implied by "name not in", and spelled out because it is the whole rule: the
                  // catalog answered this id under ANOTHER name.
                  .filter(row -> !java.util.Objects.equals(byId.get(row.catalogId), row.name))
                  .toList();
          return markAbsent(renamed, message, now);
        });
  }

  /**
   * The ABSENT treatment itself, inside the caller's transaction: the shared body of {@link
   * #reconcileCatalog} and {@link #retireRenamed}, so the two can never disagree about what a
   * retired row loses.
   *
   * @return the names newly marked — a row already ABSENT with this sentence is rewritten and not
   *     reported again
   */
  private List<String> markAbsent(List<MtRepository> gone, String message, Instant now) {
    if (gone.isEmpty()) {
      return List.of();
    }
    List<String> dropped = new java.util.ArrayList<>();
    List<String> absent = new java.util.ArrayList<>();
    for (MtRepository row : gone) {
      // NEWLY dropped, so a nightly scan does not report the same twenty-three names for ever.
      if (!RepositoryStatus.ABSENT.name().equals(row.status)
          || !java.util.Objects.equals(message, row.message)) {
        dropped.add(row.name);
      }
      row.status = RepositoryStatus.ABSENT.name();
      row.message = message;
      row.lastScanAt = now;
      absent.add(row.name);
    }
    // Two bulk deletes rather than two per row: this runs over the whole inventory on every
    // full scan, and the updates above are flushed by the first query anyway.
    MtPin.delete("repository in ?1", absent);
    MtGroup.delete("repository in ?1", absent);
    // …and what its gitlinks reached, which is the same cache one hop further out.
    MtGitlinkPin.delete("repository in ?1", absent);
    MtMainPin.delete("repository in ?1", absent);
    // …and the pact edges it declared as a CONSUMER (qits-3038), which are its scan's cache too:
    // only its own next scan ever replaced them, and a repository the catalog dropped is never
    // scanned again — so its edges stood for ever and PactAdoptions re-adopted the pact jar of a
    // deleted consumer into every provider it had named. An edge naming it as a PROVIDER is the
    // live consumer's declaration and stays; adoption skips it anyway, since an absent provider is
    // owed no bump.
    MtPactEdge.delete("consumerRepository in ?1", absent);
    getEntityManager().flush();
    return List.copyOf(dropped);
  }

  /**
   * One repository the catalog lists but its project no longer declares (qits-1695), as {@link
   * #undeclare} takes it.
   *
   * @param name the repository
   * @param project its project id
   * @param catalogId its catalog row id, or null
   * @param archetype its archetype, verbatim, or null
   */
  public record Undeclared(String name, String project, String catalogId, String archetype) {}

  /**
   * <b>Every listed row its project no longer declares is marked {@link RepositoryStatus#UNDECLARED}
   * and loses its pins and its groups</b> — {@link #reconcileCatalog}'s treatment, for a row that is
   * listed rather than gone (qits-1695).
   *
   * <p>A row the store has never held is CREATED with that status, so the name still answers with
   * the reason rather than a 404. What is deleted is exactly what {@code reconcileCatalog} deletes,
   * and for the same reason: the pins and the groups are the cache, {@code mt_branch} and the logs
   * are history. A row that comes back declared needs nothing from here — the next full scan reads
   * it and {@link #replaceInventory} writes over it.
   *
   * @param rows the undeclared rows of a full catalog read
   * @param message the sentence the rows carry
   * @return the names newly undeclared, which is what is worth a log line
   */
  @ActivateRequestContext
  public List<String> undeclare(List<Undeclared> rows, String message, Instant now) {
    try {
      return undeclareWrite(rows, message, now);
    } finally {
      adoptionInputsChanged();
    }
  }

  private List<String> undeclareWrite(List<Undeclared> rows, String message, Instant now) {
    if (rows == null || rows.isEmpty()) {
      return List.of();
    }
    List<Undeclared> copy = List.copyOf(rows);
    return DbRetry.inNewTx(
        "mark the undeclared repositories",
        () -> {
          List<String> newly = new ArrayList<>();
          List<String> names = new ArrayList<>();
          for (Undeclared undeclared : copy) {
            MtRepository row = findById(undeclared.name());
            boolean fresh = row == null;
            if (fresh) {
              row = new MtRepository();
              row.name = undeclared.name();
            }
            if (fresh
                || !RepositoryStatus.UNDECLARED.name().equals(row.status)
                || !java.util.Objects.equals(message, row.message)) {
              newly.add(undeclared.name());
            }
            if (undeclared.project() != null) {
              row.project = undeclared.project();
            }
            if (undeclared.catalogId() != null && !undeclared.catalogId().isBlank()) {
              row.catalogId = undeclared.catalogId();
            }
            row.archetype = undeclared.archetype();
            row.status = RepositoryStatus.UNDECLARED.name();
            row.message = message;
            row.lastScanAt = now;
            if (fresh) {
              persist(row);
            }
            names.add(undeclared.name());
          }
          MtPin.delete("repository in ?1", names);
          MtGroup.delete("repository in ?1", names);
          MtGitlinkPin.delete("repository in ?1", names);
          MtMainPin.delete("repository in ?1", names);
          // The consumer's pact edges, for markAbsent's reason (qits-3038).
          MtPactEdge.delete("consumerRepository in ?1", names);
          getEntityManager().flush();
          return List.copyOf(newly);
        });
  }

  /**
   * One repository the catalog lists as archived (qits-3743), as {@link #archive} takes it.
   *
   * @param name the repository
   * @param project its project id
   * @param catalogId its catalog row id, or null
   * @param archetype its archetype, verbatim, or null
   */
  public record Archived(String name, String project, String catalogId, String archetype) {}

  /**
   * <b>Every listed row the catalog marks archived is marked {@link RepositoryStatus#ARCHIVED} and
   * loses its pins, groups, gitlink pins, main pins and consumer pact edges</b> (qits-3743).
   *
   * @param rows the archived rows of a full catalog read
   * @param message the sentence the rows carry
   * @return the names newly archived, which is what is worth a log line
   */
  @ActivateRequestContext
  public List<String> archive(List<Archived> rows, String message, Instant now) {
    try {
      return archiveWrite(rows, message, now);
    } finally {
      adoptionInputsChanged();
    }
  }

  private List<String> archiveWrite(List<Archived> rows, String message, Instant now) {
    if (rows == null || rows.isEmpty()) {
      return List.of();
    }
    List<Archived> copy = List.copyOf(rows);
    return DbRetry.inNewTx(
        "mark the archived repositories",
        () -> {
          List<String> newly = new ArrayList<>();
          List<String> names = new ArrayList<>();
          for (Archived archived : copy) {
            MtRepository row = findById(archived.name());
            boolean fresh = row == null;
            if (fresh) {
              row = new MtRepository();
              row.name = archived.name();
            }
            if (fresh
                || !RepositoryStatus.ARCHIVED.name().equals(row.status)
                || !java.util.Objects.equals(message, row.message)) {
              newly.add(archived.name());
            }
            if (archived.project() != null) {
              row.project = archived.project();
            }
            if (archived.catalogId() != null && !archived.catalogId().isBlank()) {
              row.catalogId = archived.catalogId();
            }
            row.archetype = archived.archetype();
            row.status = RepositoryStatus.ARCHIVED.name();
            row.message = message;
            row.lastScanAt = now;
            if (fresh) {
              persist(row);
            }
            names.add(archived.name());
          }
          deleteInventoryCaches(names);
          getEntityManager().flush();
          return List.copyOf(newly);
        });
  }

  /**
   * Immediate event-driven archive of one repository (qits-3743, qits-3727): marks the row {@link
   * RepositoryStatus#ARCHIVED}, renames it to {@code newName} when needed without colliding, and
   * deletes its pins, groups, gitlink pins, main pins and consumer pact edges for both {@code
   * oldName} and {@code newName}.
   *
   * @return the resulting archived repository row, or empty when neither name nor catalog id matched
   *     or named a repository
   */
  @ActivateRequestContext
  public Optional<MtRepository> archiveRepository(
      String projectId,
      String repositoryId,
      String oldName,
      String newName,
      String message,
      Instant now) {
    try {
      return archiveRepositoryWrite(projectId, repositoryId, oldName, newName, message, now);
    } finally {
      adoptionInputsChanged();
    }
  }

  private Optional<MtRepository> archiveRepositoryWrite(
      String projectId,
      String repositoryId,
      String oldName,
      String newName,
      String message,
      Instant now) {
    return DbRetry.inNewTx(
        "archive repository " + (newName != null ? newName : oldName),
        () -> {
          MtRepository byOld = oldName != null ? findById(oldName) : null;
          MtRepository byNew = newName != null ? findById(newName) : null;
          List<MtRepository> byCatalog =
              repositoryId != null ? find("catalogId = ?1", repositoryId).list() : List.of();

          java.util.Set<String> namesToClean = new java.util.LinkedHashSet<>();
          if (oldName != null) {
            namesToClean.add(oldName);
          }
          if (newName != null) {
            namesToClean.add(newName);
          }
          for (MtRepository row : byCatalog) {
            if (row.name != null) {
              namesToClean.add(row.name);
            }
          }

          MtRepository source = pickSource(byOld, byCatalog, byNew);
          String targetName =
              newName != null ? newName : (source != null ? source.name : oldName);
          if (targetName == null) {
            return Optional.empty();
          }
          namesToClean.add(targetName);

          MtRepository target;
          if (byNew != null && targetName.equals(byNew.name)) {
            if (projectId != null) {
              byNew.project = projectId;
            } else if (byNew.project == null && source != null) {
              byNew.project = source.project;
            }
            if (repositoryId != null) {
              byNew.catalogId = repositoryId;
            } else if (byNew.catalogId == null && source != null) {
              byNew.catalogId = source.catalogId;
            }
            if (byNew.archetype == null && source != null) {
              byNew.archetype = source.archetype;
            }
            if (byNew.mainBranch == null && source != null) {
              byNew.mainBranch = source.mainBranch;
            }
            byNew.status = RepositoryStatus.ARCHIVED.name();
            byNew.message = message;
            byNew.lastScanAt = now;
            if (byOld != null && !byOld.name.equals(byNew.name)) {
              byOld.status = RepositoryStatus.ARCHIVED.name();
              byOld.message = message;
              byOld.lastScanAt = now;
            }
            target = byNew;
          } else if (source != null && !targetName.equals(source.name)) {
            MtRepository renamed = new MtRepository();
            renamed.name = targetName;
            renamed.project = projectId != null ? projectId : source.project;
            renamed.catalogId = repositoryId != null ? repositoryId : source.catalogId;
            renamed.archetype = source.archetype;
            renamed.mainBranch = source.mainBranch;
            renamed.headSha = source.headSha;
            renamed.status = RepositoryStatus.ARCHIVED.name();
            renamed.message = message;
            renamed.lastScanAt = now;
            renamed.dependencyBumps = source.dependencyBumps;
            renamed.dependencyBumpsReason = source.dependencyBumpsReason;
            delete(source);
            getEntityManager().flush();
            persist(renamed);
            target = renamed;
          } else if (source != null) {
            if (projectId != null) {
              source.project = projectId;
            }
            if (repositoryId != null) {
              source.catalogId = repositoryId;
            }
            source.status = RepositoryStatus.ARCHIVED.name();
            source.message = message;
            source.lastScanAt = now;
            target = source;
          } else {
            MtRepository fresh = new MtRepository();
            fresh.name = targetName;
            fresh.project = projectId;
            fresh.catalogId = repositoryId;
            fresh.status = RepositoryStatus.ARCHIVED.name();
            fresh.message = message;
            fresh.lastScanAt = now;
            persist(fresh);
            target = fresh;
          }

          for (MtRepository row : byCatalog) {
            if (row.name != null
                && !row.name.equals(target.name)
                && (source == null || !row.name.equals(source.name))
                && !RepositoryStatus.retired(row.status)) {
              row.status = RepositoryStatus.ARCHIVED.name();
              row.message = message;
              row.lastScanAt = now;
            }
          }

          deleteInventoryCaches(List.copyOf(namesToClean));
          getEntityManager().flush();
          return Optional.of(target);
        });
  }

  /**
   * Immediate event-driven deletion of one repository (qits-3743, qits-3727): marks matching rows
   * {@link RepositoryStatus#ABSENT} and deletes their pins, groups, gitlink pins, main pins and
   * consumer pact edges.
   */
  @ActivateRequestContext
  public List<String> deleteRepository(
      String repositoryId, String name, String message, Instant now) {
    try {
      return deleteRepositoryWrite(repositoryId, name, message, now);
    } finally {
      adoptionInputsChanged();
    }
  }

  private List<String> deleteRepositoryWrite(
      String repositoryId, String name, String message, Instant now) {
    return DbRetry.inNewTx(
        "mark deleted repository " + (name != null ? name : repositoryId),
        () -> {
          java.util.Map<String, MtRepository> matched = new java.util.LinkedHashMap<>();
          if (name != null) {
            MtRepository byName = findById(name);
            if (byName != null) {
              matched.put(byName.name, byName);
            }
          }
          if (repositoryId != null) {
            for (MtRepository row : find("catalogId = ?1", repositoryId).list()) {
              if (row.name != null) {
                matched.putIfAbsent(row.name, row);
              }
            }
          }
          java.util.Set<String> namesToClean = new java.util.LinkedHashSet<>(matched.keySet());
          if (name != null) {
            namesToClean.add(name);
          }
          List<String> marked = new ArrayList<>();
          for (MtRepository row : matched.values()) {
            row.status = RepositoryStatus.ABSENT.name();
            row.message = message;
            row.lastScanAt = now;
            marked.add(row.name);
          }
          if (!namesToClean.isEmpty()) {
            deleteInventoryCaches(List.copyOf(namesToClean));
          }
          getEntityManager().flush();
          return List.copyOf(marked);
        });
  }

  /**
   * Immediate event-driven unarchive of one repository (qits-3743): renames the row back to {@code
   * newName} (without colliding) and moves its status out of {@link RepositoryStatus#ARCHIVED} so a
   * queued single-repository scan refreshes its pins and pact edges right away.
   *
   * @return the repository name to scan, or null when no name could be resolved
   */
  @ActivateRequestContext
  public String unarchiveRepository(
      String projectId,
      String repositoryId,
      String oldName,
      String newName,
      String message,
      Instant now) {
    try {
      return unarchiveRepositoryWrite(projectId, repositoryId, oldName, newName, message, now);
    } finally {
      adoptionInputsChanged();
    }
  }

  private String unarchiveRepositoryWrite(
      String projectId,
      String repositoryId,
      String oldName,
      String newName,
      String message,
      Instant now) {
    return DbRetry.inNewTx(
        "unarchive repository " + (newName != null ? newName : oldName),
        () -> {
          MtRepository byOld = oldName != null ? findById(oldName) : null;
          MtRepository byNew = newName != null ? findById(newName) : null;
          List<MtRepository> byCatalog =
              repositoryId != null ? find("catalogId = ?1", repositoryId).list() : List.of();

          MtRepository source = pickSource(byOld, byCatalog, byNew);
          String targetName =
              newName != null ? newName : (source != null ? source.name : oldName);
          if (targetName == null) {
            return null;
          }

          if (byNew != null && targetName.equals(byNew.name)) {
            if (projectId != null) {
              byNew.project = projectId;
            } else if (byNew.project == null && source != null) {
              byNew.project = source.project;
            }
            if (repositoryId != null) {
              byNew.catalogId = repositoryId;
            } else if (byNew.catalogId == null && source != null) {
              byNew.catalogId = source.catalogId;
            }
            if (byNew.archetype == null && source != null) {
              byNew.archetype = source.archetype;
            }
            if (byNew.mainBranch == null && source != null) {
              byNew.mainBranch = source.mainBranch;
            }
            byNew.status = RepositoryStatus.UNREACHABLE.name();
            byNew.message = message;
            byNew.lastScanAt = now;
            if (byOld != null && !byOld.name.equals(byNew.name)) {
              byOld.status = RepositoryStatus.ABSENT.name();
              byOld.message = message;
              byOld.lastScanAt = now;
            }
          } else if (source != null && !targetName.equals(source.name)) {
            MtRepository restored = new MtRepository();
            restored.name = targetName;
            restored.project = projectId != null ? projectId : source.project;
            restored.catalogId = repositoryId != null ? repositoryId : source.catalogId;
            restored.archetype = source.archetype;
            restored.mainBranch = source.mainBranch;
            restored.headSha = source.headSha;
            restored.status = RepositoryStatus.UNREACHABLE.name();
            restored.message = message;
            restored.lastScanAt = now;
            restored.dependencyBumps = source.dependencyBumps;
            restored.dependencyBumpsReason = source.dependencyBumpsReason;
            delete(source);
            getEntityManager().flush();
            persist(restored);
          } else if (source != null) {
            if (projectId != null) {
              source.project = projectId;
            }
            if (repositoryId != null) {
              source.catalogId = repositoryId;
            }
            source.status = RepositoryStatus.UNREACHABLE.name();
            source.message = message;
            source.lastScanAt = now;
          } else {
            MtRepository fresh = new MtRepository();
            fresh.name = targetName;
            fresh.project = projectId;
            fresh.catalogId = repositoryId;
            fresh.status = RepositoryStatus.UNREACHABLE.name();
            fresh.message = message;
            fresh.lastScanAt = now;
            persist(fresh);
          }

          getEntityManager().flush();
          return targetName;
        });
  }

  /**
   * Immediate event-driven cleanup of a renamed repository (qits-3743): retires any active row
   * matching {@code oldName} or {@code repositoryId} (other than {@code newName}) as {@link
   * RepositoryStatus#ABSENT} and deletes its cached pins, groups and consumer pact edges.
   *
   * @return whether at least one active row was retired
   */
  @ActivateRequestContext
  public boolean retireRenamedRepository(
      String repositoryId, String oldName, String newName, String message, Instant now) {
    try {
      return retireRenamedRepositoryWrite(repositoryId, oldName, newName, message, now);
    } finally {
      adoptionInputsChanged();
    }
  }

  private boolean retireRenamedRepositoryWrite(
      String repositoryId, String oldName, String newName, String message, Instant now) {
    return DbRetry.inNewTx(
        "retire renamed repository " + (oldName != null ? oldName : repositoryId),
        () -> {
          java.util.Map<String, MtRepository> active = new java.util.LinkedHashMap<>();
          if (oldName != null && !oldName.equals(newName)) {
            MtRepository byOld = findById(oldName);
            if (byOld != null && !RepositoryStatus.retired(byOld.status)) {
              active.put(byOld.name, byOld);
            }
          }
          if (repositoryId != null) {
            for (MtRepository row : find("catalogId = ?1", repositoryId).list()) {
              if (row.name != null
                  && !row.name.equals(newName)
                  && !RepositoryStatus.retired(row.status)) {
                active.putIfAbsent(row.name, row);
              }
            }
          }
          if (active.isEmpty()) {
            return false;
          }
          markAbsent(List.copyOf(active.values()), message, now);
          return true;
        });
  }

  private static MtRepository pickSource(
      MtRepository byOld, List<MtRepository> byCatalog, MtRepository byNew) {
    if (byOld != null) {
      return byOld;
    }
    for (MtRepository row : byCatalog) {
      if (!RepositoryStatus.retired(row.status)) {
        return row;
      }
    }
    if (!byCatalog.isEmpty()) {
      return byCatalog.getFirst();
    }
    return byNew;
  }

  private static void deleteInventoryCaches(List<String> names) {
    if (names == null || names.isEmpty()) {
      return;
    }
    MtPin.delete("repository in ?1", names);
    MtGroup.delete("repository in ?1", names);
    MtGitlinkPin.delete("repository in ?1", names);
    MtMainPin.delete("repository in ?1", names);
    MtPactEdge.delete("consumerRepository in ?1", names);
  }

  /**
   * One dependency's latest, written whether the lookup succeeded or failed.
   *
   * @return whether the column ADVANCED: a known version replaced by a strictly newer one, in that
   *     ecosystem's order. A first row, a failed lookup and a downgrade are writes that moved nothing
   *     anybody pins forward — what the upstream hook (qits-1133) is told about is only the first
   */
  @ActivateRequestContext
  public boolean recordLatest(Ecosystem ecosystem, String name, LatestLookup lookup, Instant now) {
    return DbRetry.inNewTx(
        "record the latest of " + name,
        () -> {
          MtLatest row =
              MtLatest.find("ecosystem = ?1 and name = ?2", ecosystem.wireName(), name)
                  .firstResult();
          boolean fresh = row == null;
          if (fresh) {
            row = new MtLatest();
            row.id = Ids.newId();
            row.ecosystem = ecosystem.wireName();
            row.name = name;
          }
          boolean advanced =
              !fresh
                  && row.latest != null
                  && lookup.latest() != null
                  && VersionOrder.newer(ecosystem, row.latest, lookup.latest());
          row.latest = lookup.latest();
          row.sourceUrl = lookup.sourceUrl();
          row.error = lookup.error();
          row.checkedAt = now;
          if (fresh) {
            row.persist();
          }
          getEntityManager().flush();
          return advanced;
        });
  }

  /**
   * One dependency's latest, moved FORWARD ONLY — the bus's write, beside {@link #recordLatest}'s
   * polled one.
   *
   * <p><b>Why a second method rather than a flag on the first.</b> A poll ASKS a registry what the
   * newest version is and the answer replaces whatever was there, downgrades included: a package
   * that was unpublished really is behind now. An event ANNOUNCES one release, and an announcement
   * is only ever evidence that this version exists — never that a higher one does not. Letting the
   * bus write through {@code recordLatest} would let a catch-up frame from yesterday rewind a column
   * a scan filled this morning, and the whole inventory would show that dependency as up to date
   * until the next scan.
   *
   * <p>So the guard is {@link VersionOrder}'s, in that ecosystem's own order, and it is the same
   * comparison the pending rule makes. Three cases and only the first writes:
   *
   * <ul>
   *   <li>no row at all, or a row whose lookup FAILED ({@code latest} null) — the announcement is
   *       the first thing known about this dependency, so it is adopted;
   *   <li>a strictly newer version — the column moves and {@code error} is cleared;
   *   <li>anything else — an equal version (the ordinary redelivery), or an older one (a catch-up
   *       frame behind a scan) — and <b>nothing at all is written</b>, {@code checked_at} included.
   *       Stamping the timestamp would say a lookup happened, and none did.
   * </ul>
   *
   * <p>That makes it idempotent under redelivery by construction: the second offer of one release is
   * not newer than the first, so it is a read and a return.
   *
   * @param sourceUrl where the claim came from — the bus writes {@code event:<frame id>}, which is
   *     what tells a surprising row from a registry read
   * @return whether the column moved
   */
  @ActivateRequestContext
  public boolean recordLatestIfNewer(
      Ecosystem ecosystem, String name, String version, String sourceUrl, Instant now) {
    if (version == null || version.isBlank()) {
      return false;
    }
    return DbRetry.inNewTx(
        "record the announced latest of " + name,
        () -> {
          boolean moved = advanceLatest(ecosystem, name, version, sourceUrl, now);
          getEntityManager().flush();
          return moved;
        });
  }

  /**
   * The body of {@link #recordLatestIfNewer}, inside a transaction the caller already owns — so the
   * two adoption writes below can move the column in the SAME transaction that marks the artifact
   * adopted. Two transactions would let a crash between them strand an artifact marked adopted
   * whose latest never moved, and a redelivery would then find nothing left to adopt.
   */
  private static boolean advanceLatest(
      Ecosystem ecosystem, String name, String version, String sourceUrl, Instant now) {
    MtLatest row =
        MtLatest.find("ecosystem = ?1 and name = ?2", ecosystem.wireName(), name).firstResult();
    if (row != null && row.latest != null && !VersionOrder.newer(ecosystem, row.latest, version)) {
      return false;
    }
    boolean fresh = row == null;
    if (fresh) {
      row = new MtLatest();
      row.id = Ids.newId();
      row.ecosystem = ecosystem.wireName();
      row.name = name;
    }
    row.latest = version;
    row.sourceUrl = sourceUrl;
    row.error = null;
    row.checkedAt = now;
    if (fresh) {
      row.persist();
    }
    return true;
  }

  // --- adoption on finalization (qits-1472) ------------------------------------------------------

  /**
   * What one adoption did to one package: the version handed to the forward-only writer, and
   * whether {@code mt_latest} actually moved — which is what {@code UpstreamReplan.latestMoved} is
   * told about, and nothing else.
   */
  public record Adoption(Ecosystem ecosystem, String name, String version, boolean moved) {}

  /**
   * <b>A {@code SoftwareRelease} is RECORDED as published, and adopted only if its repository has
   * already finalized at or above its version</b> (qits-1472).
   *
   * <p>The row is written whatever happens next — it is the half of the join the later FINALIZED
   * looks for, and the package → repository map {@link #adoptionFacts} answers the poll gate from.
   * If {@code mt_finalized_release} holds {@code (repository, V)} with {@code V >= version} in the
   * artifact's own ecosystem order — the FINALIZED-then-SoftwareRelease order, which for a library
   * is a coin toss about 200 ms wide — the artifact is adopted on the spot, through the same
   * forward-only rule {@link #recordLatestIfNewer} applies.
   *
   * <p><b>Idempotent:</b> a redelivery finds its row, and a row already adopted is a read and a
   * return. <b>Serialized per repository</b> against {@link #adoptFinalized} by a transaction-scoped
   * advisory lock: without it the two frames' transactions could each miss the other's uncommitted
   * row — the announcement seeing no finalization, the finalization seeing no announcement — and
   * the artifact would never be adopted.
   *
   * @param repository qits-projects' repository row id, verbatim off the frame
   * @return the adoption, or empty while nothing finalized the artifact
   */
  @ActivateRequestContext
  public Optional<Adoption> recordPublished(
      String repository,
      Ecosystem ecosystem,
      String name,
      String version,
      String sourceUrl,
      Instant occurredAt,
      Instant now) {
    try {
      return recordPublishedWrite(repository, ecosystem, name, version, sourceUrl, occurredAt, now);
    } finally {
      adoptionInputsChanged();
    }
  }

  private Optional<Adoption> recordPublishedWrite(
      String repository,
      Ecosystem ecosystem,
      String name,
      String version,
      String sourceUrl,
      Instant occurredAt,
      Instant now) {
    return DbRetry.inNewTx(
        "record the published " + name + " " + version,
        () -> {
          lockAdoption(repository);
          MtPublishedArtifact row =
              MtPublishedArtifact.<MtPublishedArtifact>find(
                      "repository = ?1 and ecosystem = ?2 and name = ?3 and version = ?4",
                      repository,
                      ecosystem.wireName(),
                      name,
                      version)
                  .firstResult();
          if (row != null && row.adoptedAt != null) {
            return Optional.<Adoption>empty();
          }
          if (row == null) {
            row = new MtPublishedArtifact();
            row.id = Ids.newId();
            row.repository = repository;
            row.ecosystem = ecosystem.wireName();
            row.name = name;
            row.version = version;
            row.publishedAt = occurredAt;
            row.persist();
          }
          List<String> finalized = finalizedVersions(List.of(repository));
          if (!atOrBelowAny(ecosystem, version, finalized)) {
            getEntityManager().flush();
            return Optional.<Adoption>empty();
          }
          row.adoptedAt = now;
          boolean moved = advanceLatest(ecosystem, name, version, sourceUrl, now);
          getEntityManager().flush();
          return Optional.of(new Adoption(ecosystem, name, version, moved));
        });
  }

  /**
   * <b>A release request FINALIZED: record it, and adopt every artifact of its repository that was
   * published at or below its version and not adopted yet</b> (qits-1472).
   *
   * <p>"At or below", not "equal": an OBSOLETE request's tag is folded into the next request, which
   * finalizes past it, and qits-ci announces an {@code if-changed} artifact only at a version where
   * it changed — so an artifact first published at a version that went OBSOLETE has no announcement
   * at the version that finalizes. Of the eligible artifacts only the HIGHEST per package is handed
   * to the forward-only writer; every eligible one is marked adopted, because a finalization past it
   * is the verdict for all of them.
   *
   * <p><b>Idempotent, and it has to be:</b> FINALIZED is often announced twice under two event ids,
   * so the insert is {@code on conflict do nothing} on {@code (repository, version)} and a second
   * pass finds nothing left unadopted. One transaction for the row, the adoption marks and the
   * latest moves, serialized per repository with {@link #recordPublished} — see there.
   *
   * @param repository qits-projects' repository row id, verbatim off the frame
   * @return what was adopted, one entry per package; empty when nothing was waiting
   */
  @ActivateRequestContext
  public List<Adoption> adoptFinalized(
      String repository, String version, String sourceUrl, Instant finalizedAt, Instant now) {
    return DbRetry.inNewTx(
        "adopt what " + repository + " " + version + " finalized",
        () -> {
          lockAdoption(repository);
          getEntityManager()
              .createNativeQuery(
                  "insert into mt_finalized_release (id, repository, version, finalized_at)"
                      + " values (?1, ?2, ?3, ?4) on conflict (repository, version) do nothing")
              .setParameter(1, Ids.newId())
              .setParameter(2, repository)
              .setParameter(3, version)
              .setParameter(4, finalizedAt)
              .executeUpdate();
          List<MtPublishedArtifact> waiting =
              MtPublishedArtifact.<MtPublishedArtifact>find(
                      "repository = ?1 and adoptedAt is null", repository)
                  .list();
          Map<String, MtPublishedArtifact> highest = new LinkedHashMap<>();
          for (MtPublishedArtifact row : waiting) {
            Optional<Ecosystem> ecosystem = Ecosystem.of(row.ecosystem);
            if (ecosystem.isEmpty()
                || VersionOrder.newer(ecosystem.get(), version, row.version)) {
              continue;
            }
            row.adoptedAt = now;
            String key = row.ecosystem + ":" + row.name;
            MtPublishedArtifact best = highest.get(key);
            if (best == null || VersionOrder.newer(ecosystem.get(), best.version, row.version)) {
              highest.put(key, row);
            }
          }
          List<Adoption> adopted = new ArrayList<>();
          for (MtPublishedArtifact row : highest.values()) {
            Ecosystem ecosystem = Ecosystem.of(row.ecosystem).orElseThrow();
            boolean moved = advanceLatest(ecosystem, row.name, row.version, sourceUrl, now);
            adopted.add(new Adoption(ecosystem, row.name, row.version, moved));
          }
          getEntityManager().flush();
          return List.copyOf(adopted);
        });
  }

  /**
   * What the registry poll's gate needs about one package, in one transaction.
   *
   * @param repositories every repository that has ever announced this package — empty for a package
   *     nothing announced, which the gate leaves ungated
   * @param finalized every version those repositories finalized
   * @param latest the package's current {@code mt_latest}, or null
   */
  public record AdoptionFacts(Set<String> repositories, List<String> finalized, String latest) {}

  /** The facts {@code latest/AdoptionGate} decides one package's admissible versions from. */
  @ActivateRequestContext
  public AdoptionFacts adoptionFacts(Ecosystem ecosystem, String name) {
    return DbRetry.inNewTx(
        "read the adoption facts of " + name,
        () -> {
          List<String> repositories =
              getEntityManager()
                  .createQuery(
                      "select distinct p.repository from MtPublishedArtifact p"
                          + " where p.ecosystem = ?1 and p.name = ?2",
                      String.class)
                  .setParameter(1, ecosystem.wireName())
                  .setParameter(2, name)
                  .getResultList();
          if (repositories.isEmpty()) {
            return new AdoptionFacts(Set.of(), List.of(), null);
          }
          MtLatest row =
              MtLatest.find("ecosystem = ?1 and name = ?2", ecosystem.wireName(), name)
                  .firstResult();
          return new AdoptionFacts(
              Set.copyOf(repositories),
              finalizedVersions(repositories),
              row == null ? null : row.latest);
        });
  }

  /** Every published-artifact row of one repository — the tests' and an operator's read. */
  @ActivateRequestContext
  public List<MtPublishedArtifact> publishedArtifacts(String repository) {
    return DbRetry.inNewTx(
        "read the published artifacts of one repository",
        () ->
            MtPublishedArtifact.<MtPublishedArtifact>find(
                    "repository = ?1", Sort.by("ecosystem").and("name").and("version"), repository)
                .list());
  }

  /** Every finalized version of one repository. */
  @ActivateRequestContext
  public List<String> finalizedReleases(String repository) {
    return DbRetry.inNewTx(
        "read the finalized releases of one repository",
        () -> finalizedVersions(List.of(repository)));
  }

  private static List<String> finalizedVersions(Collection<String> repositories) {
    return MtFinalizedRelease.<MtFinalizedRelease>find(
            "repository in ?1", Sort.by("version"), repositories)
        .list()
        .stream()
        .map(row -> row.version)
        .toList();
  }

  /** Whether {@code version} is at or below any of {@code ceilings}, in that ecosystem's order. */
  public static boolean atOrBelowAny(
      Ecosystem ecosystem, String version, Collection<String> ceilings) {
    for (String ceiling : ceilings) {
      if (ceiling != null && version != null && !VersionOrder.newer(ecosystem, ceiling, version)) {
        return true;
      }
    }
    return false;
  }

  /**
   * One repository's adoption writes, one at a time: a transaction-scoped advisory lock, released
   * at commit or rollback. Two frames about two different repositories never wait on each other.
   */
  private void lockAdoption(String repository) {
    getEntityManager()
        .createNativeQuery(
            "select count(*) from (select pg_advisory_xact_lock(hashtext(?1))) as adoption")
        .setParameter(1, "mt-adoption:" + repository)
        .getSingleResult();
  }

  /**
   * A GITLINK latest set to the release one repository's {@code main} head carries — OVERWRITTEN,
   * not moved forward (qits-1257).
   *
   * <p><b>The third writer of {@code mt_latest}, and deliberately neither of the other two.</b>
   * {@link #recordLatestIfNewer} is forward-only because an announcement is evidence that a version
   * EXISTS and never that a higher one does not. That was the gitlink's writer until qits-1257, fed
   * by {@code SCMRelease} — and a release that is cut is not a release that is finalized: on this
   * platform the tag is merged into {@code main} only at FINALIZED, and qits-qits-rr-137 pinned
   * {@code qits-edge-service 2026.1014.232301}, cut, published FAILED, never finalized. Forward-only,
   * that row could never heal: every later finalized release of edge was older. The gitlink's
   * latest is now "the release the repository's {@code main} head carries", which every caller
   * resolves from a head it read at handling time, so a late caller cannot rewind it — and
   * repairing a row naming an unfinalized tag is precisely a move BACKWARDS in version order.
   *
   * <p>Like the forward-only writer it writes <b>nothing at all</b> when nothing differs — {@code
   * checked_at} included — so the sweeps that call it on every repository are reads where nothing
   * moved, and the caller's "it changed" is exactly what the re-plan hooks are told.
   *
   * @return whether the row was written: new, a different version or commit, or a failed lookup
   *     replaced
   */
  @ActivateRequestContext
  public boolean recordGitlinkLatest(String name, String version, String sourceUrl, Instant now) {
    if (name == null || name.isBlank() || version == null || version.isBlank()) {
      return false;
    }
    return DbRetry.inNewTx(
        "record the main-head gitlink latest of " + name,
        () -> {
          MtLatest row =
              MtLatest.find("ecosystem = ?1 and name = ?2", Ecosystem.GITLINK.wireName(), name)
                  .firstResult();
          if (row != null
              && version.equals(row.latest)
              && java.util.Objects.equals(sourceUrl, row.sourceUrl)
              && row.error == null) {
            return false;
          }
          boolean fresh = row == null;
          if (fresh) {
            row = new MtLatest();
            row.id = Ids.newId();
            row.ecosystem = Ecosystem.GITLINK.wireName();
            row.name = name;
          }
          row.latest = version;
          row.sourceUrl = sourceUrl;
          row.error = null;
          row.checkedAt = now;
          if (fresh) {
            row.persist();
          }
          getEntityManager().flush();
          return true;
        });
  }

  // --- what the adoption answers read (qits-3653) ----------------------------------------------

  /** Counts the writes to what the adoption answers read; see {@link #adoptionInputs}. */
  private static final AtomicLong ADOPTION_INPUTS = new AtomicLong();

  /**
   * How many writes have changed what the adoption answers read: releases, artifacts and their
   * documents, pins and the catalog. Each such write method counts one once it has returned, so an
   * answer computed after reading {@code n} saw every write counted up to {@code n}. The latest
   * adoption cache compares it to know when an answer is stale.
   */
  public long adoptionInputs() {
    return ADOPTION_INPUTS.get();
  }

  private static void adoptionInputsChanged() {
    ADOPTION_INPUTS.incrementAndGet();
  }

  // --- the read memo (qits-3653) ---------------------------------------------------------------

  /** The reads of the current {@link #memoized} call on this thread; null outside of one. */
  private static final ThreadLocal<Map<Object, Object>> MEMO = new ThreadLocal<>();

  /**
   * Runs {@code work} with the inventory reads memoized: inside it, each distinct read of {@link
   * #repositories}, {@link #repository}, {@link #allPins}, {@link #dependents}, {@link
   * #artifactsOfRepository}, {@link #releasesOf} and {@link #releasePinCarriers} goes to the
   * database once and is answered from memory after that.
   *
   * <p>The adoption answers need it. A journey asks the same coordinate's history once per parent
   * link, each read in a transaction of its own, so one library's journey made hundreds of reads
   * (9.5 s measured), and the batch of every library made thousands. The answer is a snapshot of
   * one moment either way, so reading each row set once changes nothing about it.
   *
   * <p>Only for reads: a write inside {@code work} is not seen by a read memoized before it. A
   * nested call joins the outer memo. Each caller gets its own copy of a memoized list.
   */
  public <T> T memoized(Supplier<T> work) {
    if (MEMO.get() != null) {
      return work.get();
    }
    MEMO.set(new HashMap<>());
    try {
      return work.get();
    } finally {
      MEMO.remove();
    }
  }

  /**
   * A value derived from memoized reads, computed once per {@link #memoized} call and shared by
   * every caller in it, so the caller must not change it. Outside of one, computed every time.
   */
  public <T> T remember(Object key, Supplier<T> compute) {
    return memo(key, compute, held -> held);
  }

  /** {@code query}, through the memo while a {@link #memoized} call runs; {@code copy} per caller. */
  @SuppressWarnings("unchecked")
  private static <T> T memo(Object key, Supplier<T> query, UnaryOperator<T> copy) {
    Map<Object, Object> held = MEMO.get();
    if (held == null) {
      return query.get();
    }
    if (!held.containsKey(key)) {
      held.put(key, query.get());
    }
    return copy.apply((T) held.get(key));
  }

  @ActivateRequestContext
  public List<MtRepository> repositories() {
    return memo(List.of("repositories"), () -> repositoriesRead(), ArrayList::new);
  }

  private List<MtRepository> repositoriesRead() {
    return DbRetry.inNewTx("read every repository row", () -> listAll(Sort.by("name")));
  }

  @ActivateRequestContext
  public Optional<MtRepository> repository(String name) {
    return memo(Arrays.asList("repository", name), () -> repositoryRead(name), held -> held);
  }

  private Optional<MtRepository> repositoryRead(String name) {
    return DbRetry.inNewTx(
        "read one repository row", () -> Optional.ofNullable(findById(name)));
  }

  /**
   * <b>ANOTHER CONTEXT'S SPELLING OF A REPOSITORY, READ BACK AS THE NAME THIS INVENTORY IS KEYED
   * BY.</b>
   *
   * <p>qits-ci's {@code SoftwareRelease} names the repository by qits-projects' ROW ID, not by the
   * catalog name — measured live 2026-09-02 — while every join on this side is name-keyed. This is
   * the whole translation, and it is deliberately a total function over three cases:
   *
   * <ul>
   *   <li>the value IS a name this catalog knows — answered unchanged, which is the ordinary case
   *       and the one a future qits-ci that publishes names lands in;
   *   <li>the value is a known {@code catalog_id} — answered with that row's name;
   *   <li>anything else — answered <b>unchanged</b>. A repository this inventory has never scanned,
   *       or one whose id arrived before the first scan after V5, still said something, and losing
   *       the string would lose the fact along with the spelling.
   * </ul>
   *
   * <p><b>One query</b>, {@code name = ?1 or catalog_id = ?1}, because the caller is the bus
   * listener and it runs inside the claim transaction of somebody else's release.
   *
   * <p><b>Several rows can match, and which one answers is decided here, not by the query plan</b>
   * (qits-1735). A rename keeps qits-projects' row id, so the ABSENT old row and the live new one
   * share a {@code catalog_id}; an unordered {@code firstResult} filed releases under the old name
   * at random, and the ledger then kept a release nothing would ever place on main. So: a row whose
   * NAME is the spelling answers first — a name is answered unchanged, always — then a row that is
   * not {@link RepositoryStatus#retired retired}, then the row scanned MOST RECENTLY, then the
   * lowest name.
   *
   * <p><b>The most recent scan breaks the tie between two LIVE rows</b> (qits-1840). Between a rename
   * and the scan that retires the old row ({@link #retireRenamed} now runs on every scan, but a row
   * written before it, or a scan that failed, can still leave both OK), the two rows are equally
   * live, and the lowest name answered — {@code qits-platform-access-cli} over {@code
   * qits-platform-access-monorepo}, measured live, so releases were filed under the name nothing
   * scans any more. The name the catalog lists is the one every scan since the rename has written,
   * and the old one's {@code last_scan_at} stopped the day it was renamed; a row never scanned
   * sorts last.
   *
   * @return the catalog name, or the spelling unchanged when the catalog knows neither
   */
  @ActivateRequestContext
  public String repositoryName(String spelling) {
    if (spelling == null || spelling.isBlank()) {
      return spelling;
    }
    // In its own transaction like every other method here — this one is where the wedge was first
    // measured (2026-09-02). See the class doctrine.
    return DbRetry.inNewTx(
        "resolve a repository spelling",
        () -> preferredRepository(spelling).map(row -> row.name).orElse(spelling));
  }

  /**
   * <b>The catalog project of a repository, by the same spelling {@link #repositoryName} takes</b>
   * (qits-3080) — {@code mt_repository.project}, which every scan copies from qits-projects' {@code
   * projectId}, the project's UUID.
   *
   * <p>It is how a {@code SoftwareRelease} that names its project by slug is filed under the UUID
   * every stored {@code mt_artifact.project_id} and {@code mt_sbom_ticket.project_id} already holds:
   * the release's repository belongs to exactly one project, so its row answers which, with no
   * HTTP call inside the listener's claim. The row is chosen by {@link #repositoryName}'s order.
   *
   * @return the project's UUID, or null when no scanned row matches or it records no project
   */
  @ActivateRequestContext
  public String repositoryProject(String spelling) {
    if (spelling == null || spelling.isBlank()) {
      return null;
    }
    return DbRetry.inNewTx(
        "resolve a repository's project",
        () -> preferredRepository(spelling).map(row -> row.project).orElse(null));
  }

  /** The row a spelling names, in {@link #repositoryName}'s order. Inside the caller's tx. */
  private Optional<MtRepository> preferredRepository(String spelling) {
    List<MtRepository> rows = list("name = ?1 or catalogId = ?1", spelling);
    return rows.stream()
        .min(
            Comparator.comparing((MtRepository row) -> !spelling.equals(row.name))
                .thenComparing(row -> RepositoryStatus.retired(row.status))
                .thenComparing(
                    (MtRepository row) -> row.lastScanAt,
                    Comparator.nullsLast(Comparator.<Instant>reverseOrder()))
                .thenComparing(row -> row.name));
  }

  @ActivateRequestContext
  public List<MtPin> pins(String repository) {
    return DbRetry.inNewTx(
        "read the pins of one repository",
        () ->
            MtPin.find("repository = ?1", Sort.by("manifestPath").and("name"), repository).list());
  }

  /**
   * Every pin on the platform, in one total order.
   *
   * <p>Two readers and they want it for opposite reasons. The GC's pin source serves these rows as
   * stored, so the order is the answer's — two reads over an unchanged store answer the same bytes.
   * {@code adoption/DownstreamResolver} folds them into an in-memory {@code (ecosystem, name) →
   * consumers} index and asks it once per coordinate per hop, which is why the per-coordinate
   * indexed read the release trains used is gone: dozens of round trips inside a human GET, for a
   * table of a few thousand rows.
   */
  @ActivateRequestContext
  public List<MtPin> allPins() {
    return memo(List.of("allPins"), () -> allPinsRead(), ArrayList::new);
  }

  private List<MtPin> allPinsRead() {
    return DbRetry.inNewTx(
        "read every pin",
        () -> MtPin.findAll(Sort.by("repository").and("manifestPath").and("name")).list());
  }

  // --- declared pact edges (qits-1952) ------------------------------------------------------------

  /**
   * <b>Replaces the pact edges one consumer declares</b> with exactly these providers — the
   * consumer's scan, from {@code contracts.pacts} in its {@code release.yml}. An edge the consumer
   * stopped declaring is deleted here and so is never adopted (the qits-1765 rule).
   *
   * @param consumer the scanned repository
   * @param providers every provider it declares now; blank names and itself are not edges
   * @return the providers that were NOT declared before this write — what {@code UpstreamReplan}
   *     re-plans, since each may now be owed an adoption; empty when nothing was added
   */
  @ActivateRequestContext
  public List<String> replacePactEdges(String consumer, Collection<String> providers) {
    java.util.TreeSet<String> wanted = new java.util.TreeSet<>();
    for (String provider : providers == null ? List.<String>of() : providers) {
      if (provider != null && !provider.isBlank() && !provider.trim().equals(consumer)) {
        wanted.add(provider.trim());
      }
    }
    return DbRetry.inNewTx(
        "replace the pact edges of " + consumer,
        () -> {
          Set<String> before = new java.util.HashSet<>();
          for (MtPactEdge edge :
              MtPactEdge.<MtPactEdge>find("consumerRepository = ?1", consumer).list()) {
            before.add(edge.providerRepository);
          }
          if (before.equals(wanted)) {
            return List.<String>of();
          }
          MtPactEdge.delete("consumerRepository = ?1", consumer);
          List<String> added = new ArrayList<>();
          for (String provider : wanted) {
            MtPactEdge edge = new MtPactEdge();
            edge.id = Ids.newId();
            edge.consumerRepository = consumer;
            edge.providerRepository = provider;
            edge.persist();
            if (!before.contains(provider)) {
              added.add(provider);
            }
          }
          getEntityManager().flush();
          return List.copyOf(added);
        });
  }

  /** Every declared pact edge, ordered by provider then consumer. */
  @ActivateRequestContext
  public List<MtPactEdge> pactEdges() {
    return DbRetry.inNewTx(
        "read every pact edge",
        () ->
            MtPactEdge.<MtPactEdge>findAll(
                    Sort.by("providerRepository").and("consumerRepository"))
                .list());
  }

  /**
   * The providers one consumer declares a pact against, sorted — the userflow trace's read of a
   * consumer's own pacts (qits-3316).
   */
  @ActivateRequestContext
  public List<String> pactProviders(String consumer) {
    return DbRetry.inNewTx(
        "read the pact providers of " + consumer,
        () ->
            MtPactEdge.<MtPactEdge>find(
                    "consumerRepository = ?1", Sort.by("providerRepository"), consumer)
                .list()
                .stream()
                .map(edge -> edge.providerRepository)
                .toList());
  }

  /** The consumers that declare a pact against one provider, sorted. */
  @ActivateRequestContext
  public List<String> pactConsumers(String provider) {
    return DbRetry.inNewTx(
        "read the pact consumers of " + provider,
        () ->
            MtPactEdge.<MtPactEdge>find(
                    "providerRepository = ?1", Sort.by("consumerRepository"), provider)
                .list()
                .stream()
                .map(edge -> edge.consumerRepository)
                .toList());
  }

  /**
   * The providers each recorded release of one repository declared a pact against (qits-3183), by
   * version. A version with no entry has not been read: see {@code control/ReleasedPactProviders}.
   */
  @ActivateRequestContext
  public Map<String, List<String>> releasePactProviders(String repository) {
    return DbRetry.inNewTx(
        "read the released pact providers of " + repository,
        () -> {
          Map<String, List<String>> byVersion = new LinkedHashMap<>();
          for (MtReleasePactProviders row :
              MtReleasePactProviders.<MtReleasePactProviders>find("repository = ?1", repository)
                  .list()) {
            byVersion.put(
                row.version,
                row.providers.isEmpty() ? List.of() : List.of(row.providers.split("\n")));
          }
          return byVersion;
        });
  }

  /**
   * Records the providers one release declared a pact against (qits-3183). A tag never moves, so a
   * second write for the same (repository, version) changes nothing: {@code on conflict do nothing}.
   *
   * @param providers sorted, distinct, none blank — {@code ReleaseConfig.Parsed#providers}
   */
  @ActivateRequestContext
  public void recordReleasePactProviders(
      String repository, String version, List<String> providers, Instant readAt) {
    DbRetry.inNewTx(
        "record the pact providers of " + repository + " " + version,
        () ->
            getEntityManager()
                .createNativeQuery(
                    "insert into mt_release_pact_providers (id, repository, version, providers,"
                        + " read_at) values (?1, ?2, ?3, ?4, ?5)"
                        + " on conflict (repository, version) do nothing")
                .setParameter(1, Ids.newId())
                .setParameter(2, repository)
                .setParameter(3, version)
                .setParameter(4, String.join("\n", providers))
                .setParameter(5, readAt)
                .executeUpdate());
  }

  /**
   * The groups one repository declares, in the order they claim pins in.
   *
   * <p>This is the read the second wedge came through — {@code
   * ScmEventListener.onMaintenanceBranchReleased} asks it about a released maintenance branch, one
   * line after a read that already owned its transaction. See the class doctrine.
   */
  @ActivateRequestContext
  public List<MtGroup> groups(String repository) {
    return DbRetry.inNewTx(
        "read the groups of one repository",
        () -> MtGroup.find("repository = ?1", Sort.by("ordinal"), repository).list());
  }

  @ActivateRequestContext
  public List<MtLatest> allLatest() {
    return DbRetry.inNewTx("read every latest row", () -> MtLatest.listAll());
  }

  /**
   * Every latest row of one ecosystem.
   *
   * <p>One reader: {@code work/ReleaseLedgerBackfill}, whose whole input is the GITLINK rows — the
   * only place on this platform where "this repository released this version, at this commit" is
   * written down for releases that predate the release ledger. Filtering {@link #allLatest()} in
   * java would answer the same question by reading every dependency the platform pins.
   */
  @ActivateRequestContext
  public List<MtLatest> latestOf(Ecosystem ecosystem) {
    return DbRetry.inNewTx(
        "read every latest row of one ecosystem",
        () -> MtLatest.find("ecosystem = ?1", Sort.by("name"), ecosystem.wireName()).list());
  }

  @ActivateRequestContext
  public Optional<MtLatest> latest(Ecosystem ecosystem, String name) {
    return DbRetry.inNewTx(
        "read the latest of one dependency",
        () ->
            Optional.ofNullable(
                MtLatest.find("ecosystem = ?1 and name = ?2", ecosystem.wireName(), name)
                    .firstResult()));
  }

  // --- scans --------------------------------------------------------------------------------

  /** Opens a scan row, REQUESTED, before it is queued. */
  @ActivateRequestContext
  public UUID openScan(ScanScope scope, String repository, String trigger, Instant now) {
    return DbRetry.inNewTx(
        "open a " + scope + " scan",
        () -> {
          MtScan row = new MtScan();
          row.id = Ids.newId();
          row.scope = scope.name();
          row.repository = repository;
          row.trigger = trigger;
          row.status = ScanStatus.REQUESTED.name();
          row.startedAt = now;
          row.persist();
          getEntityManager().flush();
          return row.id;
        });
  }

  /** Moves a scan along. A terminal status stamps {@code finished_at} and nothing else does. */
  @ActivateRequestContext
  public void scanStatus(UUID id, ScanStatus status, String message, Instant now) {
    DbRetry.runInNewTx(
        "set scan " + id + " " + status,
        () -> {
          MtScan row = MtScan.findById(id);
          if (row == null) {
            return;
          }
          row.status = status.name();
          if (message != null) {
            row.message = message;
          }
          if (status.terminal()) {
            row.finishedAt = now;
          }
          getEntityManager().flush();
        });
  }

  /**
   * Closes every scan a dead process left open, and answers how many there were.
   *
   * <p>A scan's work is entirely in this process — reads it made and rows it wrote — so a successor
   * cannot resume one and must not pretend it did. FAILED with a sentence is the honest record; the
   * next schedule scans again in minutes.
   */
  @ActivateRequestContext
  public long failInterruptedScans(String message, Instant now) {
    return DbRetry.inNewTx(
        "close the scans a restart interrupted",
        () -> {
          List<MtScan> open =
              MtScan.find(
                      "status in ?1",
                      List.of(ScanStatus.REQUESTED.name(), ScanStatus.RUNNING.name()))
                  .list();
          for (MtScan row : open) {
            row.status = ScanStatus.FAILED.name();
            row.message = message;
            row.finishedAt = now;
          }
          getEntityManager().flush();
          return (long) open.size();
        });
  }

  /**
   * Whether a scan of exactly this repository is already queued or running — the bus's debounce.
   *
   * <p>A push to a repository's main branch asks for that one repository to be re-read, and a burst
   * of pushes is the ordinary shape of a merge. Without this, five pushes in a minute are five scan
   * rows queued behind one worker thread, each re-reading a tree the one in front of it already
   * read.
   *
   * <p><b>It is repository-scoped exactly, and a whole-catalog scan is deliberately NOT counted.</b>
   * A full scan does cover this repository, so counting it would debounce correctly — but it runs
   * for minutes, and suppressing an event's rescan for the length of one would mean a push landing
   * during the nightly scan is read at whatever revision that scan happened to reach. One extra
   * git-host read behind a single-threaded queue is the cheaper mistake.
   */
  @ActivateRequestContext
  public boolean scanPending(String repository) {
    return DbRetry.inNewTx(
        "count pending scans",
        () ->
            MtScan.count(
                    "repository = ?1 and status in ?2",
                    repository,
                    List.of(ScanStatus.REQUESTED.name(), ScanStatus.RUNNING.name()))
                > 0);
  }

  @ActivateRequestContext
  public Optional<MtScan> scan(UUID id) {
    return DbRetry.inNewTx(
        "read one scan row", () -> Optional.ofNullable(MtScan.findById(id)));
  }

  /** The newest scans. */
  @ActivateRequestContext
  public List<MtScan> scans(int limit) {
    return DbRetry.inNewTx(
        "read the newest scans",
        () -> MtScan.findAll(Sort.by("startedAt").descending()).page(0, limit).list());
  }

  // --- branches -----------------------------------------------------------------------------

  @ActivateRequestContext
  public List<MtBranch> branches(String repository) {
    return DbRetry.inNewTx(
        "read the branches of one repository",
        () -> MtBranch.find("repository = ?1", Sort.by("groupName"), repository).list());
  }

  @ActivateRequestContext
  public Optional<MtBranch> branch(String repository, String group) {
    return DbRetry.inNewTx(
        "read one branch row",
        () ->
            Optional.ofNullable(
                MtBranch.find("repository = ?1 and groupName = ?2", repository, group)
                    .firstResult()));
  }

  /** Writes what the git host says about one group's branch. */
  @ActivateRequestContext
  public void recordBranch(
      String repository,
      String group,
      String branchName,
      BranchState state,
      String headSha,
      Instant now) {
    DbRetry.runInNewTx(
        "record the branch of " + repository + "/" + group,
        () -> {
          MtBranch row =
              MtBranch.find("repository = ?1 and groupName = ?2", repository, group).firstResult();
          boolean fresh = row == null;
          if (!fresh && BranchState.RETIRED.name().equals(row.state)) {
            // RETIRED IS TERMINAL (qits-1133 R2): a run that ended after the legacy sweep, or the
            // SCMDeleteBranch its own delete caused, must not bring the row back.
            return;
          }
          if (fresh) {
            row = new MtBranch();
            row.id = Ids.newId();
            row.repository = repository;
            row.groupName = group;
          }
          row.branch = branchName;
          row.state = state.name();
          row.headSha = headSha;
          row.updatedAt = now;
          if (fresh) {
            row.persist();
          }
          getEntityManager().flush();
        });
  }
  /**
   * <b>Retires one group's branch for good (qits-1133 R2)</b> — what the legacy sweep writes once
   * the branch is deleted or found gone: the row RETIRED with no head (written if there was none, so
   * the sweep's work is on record), and every GROUP bump of that group still owed a release ask
   * closed with the {@code converged} sentinel, so the release sweep never asks to release a branch
   * that no longer exists. Idempotent: a second call changes nothing.
   *
   * @return whether anything was written
   */
  @ActivateRequestContext
  public boolean retireBranch(
      String repository, String group, String branchName, String note, Instant now) {
    return DbRetry.inNewTx(
        "retire the branch of " + repository + "/" + group,
        () -> {
          boolean wrote = false;
          MtBranch row =
              MtBranch.find("repository = ?1 and groupName = ?2", repository, group).firstResult();
          if (row == null) {
            row = new MtBranch();
            row.id = Ids.newId();
            row.repository = repository;
            row.groupName = group;
            row.branch = branchName;
            row.state = BranchState.RETIRED.name();
            row.updatedAt = now;
            row.persist();
            wrote = true;
          } else if (!BranchState.RETIRED.name().equals(row.state)) {
            row.branch = branchName;
            row.state = BranchState.RETIRED.name();
            row.headSha = null;
            row.updatedAt = now;
            wrote = true;
          }
          List<MtBump> owed =
              MtBump.find(
                      "repository = ?1 and groupName = ?2 and mode = ?3 and status in ?4 and"
                          + " releaseRequestId is null",
                      repository,
                      group,
                      BumpMode.GROUP.name(),
                      List.of(BumpStatus.SUCCEEDED.name(), BumpStatus.NOTHING_TO_DO.name()))
                  .list();
          for (MtBump bump : owed) {
            bump.releaseRequestId = "converged";
            bump.message = note;
            wrote = true;
          }
          getEntityManager().flush();
          return wrote;
        });
  }


  // --- bumps --------------------------------------------------------------------------------

  /** Records the branch head a run starts from, so the ending can tell whether it moved. */
  @ActivateRequestContext
  public void bumpStartHead(UUID id, String head) {
    DbRetry.runInNewTx(
        "record the start head of bump " + id,
        () -> {
          MtBump row = MtBump.findById(id);
          if (row == null) {
            return;
          }
          row.resultSha = head;
          getEntityManager().flush();
        });
  }

  /**
   * Records what a group bump's payload is cut from and, when it is rebuilt, the head it replaces
   * (qits-1081). Written before the trigger, so a trigger that fails still says what it would have
   * sent.
   */
  @ActivateRequestContext
  public void bumpBase(UUID id, String baseRef, String replaceHead) {
    DbRetry.runInNewTx(
        "record the base of bump " + id,
        () -> {
          MtBump row = MtBump.findById(id);
          if (row == null) {
            return;
          }
          row.baseRef = baseRef;
          row.replaceHead = replaceHead;
          getEntityManager().flush();
        });
  }

  /** Records what qits-projects said to the join, without ending anything. */
  @ActivateRequestContext
  public void bumpJoined(UUID id, String releaseState, String releaseDetail, Instant now) {
    DbRetry.runInNewTx(
        "record the join of bump " + id,
        () -> {
          MtBump row = MtBump.findById(id);
          if (row == null) {
            return;
          }
          row.releaseState = releaseState;
          row.releaseDetail = releaseDetail;
          row.releaseStateAt = now;
          getEntityManager().flush();
        });
  }

  /**
   * Keeps a row REQUESTED after a send that failed for a reason that can go away (qits-1183), with
   * the failed sends counted and the earliest time to send it again.
   */
  @ActivateRequestContext
  public void bumpDispatchDeferred(UUID id, int attempts, Instant retryAt, String message) {
    DbRetry.runInNewTx(
        "defer bump " + id,
        () -> {
          MtBump row = MtBump.findById(id);
          if (row == null) {
            return;
          }
          row.status = BumpStatus.REQUESTED.name();
          row.dispatchAttempts = attempts;
          row.dispatchRetryAt = retryAt;
          row.message = message;
          row.finishedAt = null;
          getEntityManager().flush();
        });
  }

  /**
   * Keeps a row REQUESTED while a changelog of its changes is still being published (qits-1235),
   * with the time that was first found. A row that already has one keeps it: the wait is counted
   * from the first pending answer, not the last.
   */
  @ActivateRequestContext
  public void bumpChangelogPending(UUID id, Instant since, String message) {
    DbRetry.runInNewTx(
        "keep bump " + id + " waiting for its changelogs",
        () -> {
          MtBump row = MtBump.findById(id);
          if (row == null) {
            return;
          }
          row.status = BumpStatus.REQUESTED.name();
          if (row.changelogPendingSince == null) {
            row.changelogPendingSince = since;
          }
          row.message = message;
          row.finishedAt = null;
          getEntityManager().flush();
        });
  }

  /** Records that qits-ci accepted the trigger and named its runs. */
  @ActivateRequestContext
  public void bumpDispatched(UUID id, String eventId, List<String> runIds) {
    bumpDispatched(id, eventId, runIds, null);
  }

  /**
   * Records that qits-ci accepted the trigger and named its runs, and clears the sentence the row
   * waited with when it is still {@code waited} (qits-2226) — a row sent past the cap no longer
   * waits for a slot.
   *
   * <p><b>Only a REQUESTED row becomes RUNNING.</b> One the re-run door superseded while the worker
   * was sending it keeps its ending: the runs are written onto it so they can be found, but it is
   * not made live again beside the row that replaced it.
   *
   * @return whether the row is now RUNNING
   */
  @ActivateRequestContext
  public boolean bumpDispatched(UUID id, String eventId, List<String> runIds, String waited) {
    return DbRetry.inNewTx(
        "dispatch bump " + id,
        () -> {
          MtBump row = MtBump.findById(id);
          if (row == null) {
            return false;
          }
          row.ciEventId = eventId;
          row.ciRunId = runIds.isEmpty() ? null : String.join(",", runIds);
          boolean live = BumpStatus.REQUESTED.name().equals(row.status);
          if (live) {
            row.status = BumpStatus.RUNNING.name();
            if (waited != null && waited.equals(row.message)) {
              row.message = null;
            }
          }
          getEntityManager().flush();
          return live;
        });
  }

  /**
   * Writes why a REQUESTED row waits (qits-2226), onto a row that is still REQUESTED and nothing
   * else: a row superseded or sent since it was read keeps what that wrote.
   *
   * @return whether the sentence was written
   */
  @ActivateRequestContext
  public boolean bumpWaits(UUID id, String message) {
    return DbRetry.inNewTx(
        "say why bump " + id + " waits",
        () ->
            MtBump.update(
                    "message = ?1 where id = ?2 and status = ?3",
                    message,
                    id,
                    BumpStatus.REQUESTED.name())
                == 1);
  }

  /**
   * Adds qits-ci's automatic retry of one of a bump's runs to the runs it follows (qits-760), once:
   * the retry's verdict stands for the run it re-fires. Appended rather than substituted, so the
   * row keeps naming every run that was part of its answer.
   */
  @ActivateRequestContext
  public void bumpRunAdopted(UUID id, String runId) {
    DbRetry.runInNewTx(
        "adopt run " + runId + " into bump " + id,
        () -> {
          MtBump row = MtBump.findById(id);
          if (row == null) {
            return;
          }
          List<String> ids = new ArrayList<>();
          if (row.ciRunId != null) {
            for (String held : row.ciRunId.split(",")) {
              if (!held.isBlank()) {
                ids.add(held.trim());
              }
            }
          }
          if (ids.contains(runId)) {
            return;
          }
          ids.add(runId);
          row.ciRunId = String.join(",", ids);
          getEntityManager().flush();
        });
  }

  /** Records the CI run status a poll read, without ending the bump. */
  @ActivateRequestContext
  public void bumpRunStatus(UUID id, String ciRunStatus) {
    DbRetry.runInNewTx(
        "record the ci status of bump " + id,
        () -> {
          MtBump row = MtBump.findById(id);
          if (row == null) {
            return;
          }
          row.ciRunStatus = ciRunStatus;
          getEntityManager().flush();
        });
  }

  /** Closes a bump. */
  @ActivateRequestContext
  public void bumpFinished(
      UUID id, BumpStatus status, String ciRunStatus, String message, Instant now) {
    bumpFinished(id, status, ciRunStatus, message, null, now);
  }

  /**
   * Closes a bump, naming the commit it wrote.
   *
   * <p><b>The sha is written only where it is known, and never cleared.</b> Passing null leaves the
   * column alone rather than blanking it — every ending that pushed nothing goes through the shorter
   * overload above and has nothing to say about a commit, and an ending that DID read one must not
   * have it erased by a later write that did not.
   */
  @ActivateRequestContext
  public void bumpFinished(
      UUID id,
      BumpStatus status,
      String ciRunStatus,
      String message,
      String resultSha,
      Instant now) {
    DbRetry.runInNewTx(
        "finish bump " + id,
        () -> {
          MtBump row = MtBump.findById(id);
          if (row == null) {
            return;
          }
          row.status = status.name();
          if (ciRunStatus != null) {
            row.ciRunStatus = ciRunStatus;
          }
          if (resultSha != null) {
            row.resultSha = resultSha;
          }
          row.message = message;
          row.finishedAt = status.terminal() ? now : null;
          // Every ending but bumpFailed says nothing about a failing step, and a row must not
          // carry one it did not end on (qits-1116).
          clearFailure(row);
          getEntityManager().flush();
        });
  }

  /**
   * Rewrites a row's sentence and nothing else (qits-2065): its status, its ci status, its sha, its
   * failure columns and its finish time stay exactly as the ending wrote them. What a SUPERSEDED
   * door's re-run says about being opened again on the current fold can only be known after it is
   * finished, since the door opens exclusively and would refuse the row while it is still active.
   */
  @ActivateRequestContext
  public void bumpMessage(UUID id, String message) {
    DbRetry.runInNewTx(
        "rewrite the sentence of bump " + id,
        () -> {
          MtBump row = MtBump.findById(id);
          if (row == null) {
            return;
          }
          row.message = message;
          getEntityManager().flush();
        });
  }

  /**
   * Closes a bump FAILED, with why its run went red (qits-1116): the failing step, its image, its
   * exit code and the excerpt of its log. A null failure writes the four columns null, which is what
   * a run whose steps named no failure has to say.
   */
  @ActivateRequestContext
  public void bumpFailed(
      UUID id,
      String ciRunStatus,
      String message,
      CiClient.Failure failure,
      Instant now) {
    DbRetry.runInNewTx(
        "fail bump " + id,
        () -> {
          MtBump row = MtBump.findById(id);
          if (row == null) {
            return;
          }
          row.status = BumpStatus.FAILED.name();
          if (ciRunStatus != null) {
            row.ciRunStatus = ciRunStatus;
          }
          row.message = message;
          row.finishedAt = now;
          clearFailure(row);
          if (failure != null) {
            row.failedStepIndex = failure.stepIndex();
            row.failedStepImage = failure.image();
            row.failedStepExit = failure.exitCode();
            row.failureExcerpt = failure.excerpt();
          }
          getEntityManager().flush();
        });
  }

  private static void clearFailure(MtBump row) {
    row.failedStepIndex = null;
    row.failedStepImage = null;
    row.failedStepExit = null;
    row.failureExcerpt = null;
  }

  /**
   * Records what the release ask answered, without touching the bump's status.
   *
   * <p><b>The status is deliberately untouched and that is the whole failure policy.</b> A bump that
   * reached SUCCEEDED had a green run and a branch that moved — facts about this service's own work.
   * Whether qits-projects answered is not one of them, and flipping the row to FAILED because that
   * service was restarting would report somebody else's downtime as this service's, over a branch
   * that really is pushed.
   *
   * @param releaseRequestId the release request's id, or the {@code converged} / {@code refused}
   *     sentinel — or NULL to leave the column alone, which is what a retryable answer writes: the
   *     message is updated so a person can see what happened, and the sweep asks again on the next
   *     tick because the column is still empty
   */
  @ActivateRequestContext
  public void bumpReleaseAsked(UUID id, String releaseRequestId, String message) {
    DbRetry.runInNewTx(
        "record the release ask of bump " + id,
        () -> {
          MtBump row = MtBump.findById(id);
          if (row == null) {
            return;
          }
          if (releaseRequestId != null) {
            row.releaseRequestId = releaseRequestId;
          }
          if (message != null) {
            row.message = message;
          }
          getEntityManager().flush();
        });
  }

  /**
   * Records what qits-projects last said about the release request this bump opened.
   *
   * <p><b>Bookkeeping for a reader, never a gate.</b> Nothing gates on the column; see {@link
   * MtBump#releaseState}. A row whose state has not moved is still re-stamped, because "when was
   * this last true" is half of what the column is worth.
   *
   * <p><b>The one writer left is the legacy group-branch sweep</b> (qits-1895). The group path that
   * used to keep it current went with qits-1133 R5, which left every green GROUP row standing on
   * whatever state it last read — and {@link #pendingBumps} lists such a row for as long as that
   * state is open. {@code LegacyGroupBranchSweep} re-reads each one ({@link
   * #groupBumpsAwaitingRelease}) and writes the answer here: a closed state — WITHDRAWN included,
   * which is written as a state and no longer clears the request id — ends the row, an open one
   * only re-stamps it, and {@code UNKNOWN} is what it writes when qits-projects holds no such
   * request or the repository cannot be addressed.
   */
  @ActivateRequestContext
  public void bumpReleaseState(UUID id, String state, String detail, Instant at) {
    DbRetry.runInNewTx(
        "record the release state of bump " + id,
        () -> {
          MtBump row = MtBump.findById(id);
          if (row == null) {
            return;
          }
          row.releaseState = state;
          row.releaseDetail = detail;
          row.releaseStateAt = at;
          getEntityManager().flush();
        });
  }

  @ActivateRequestContext
  public Optional<MtBump> bump(UUID id) {
    return DbRetry.inNewTx(
        "read one bump row", () -> Optional.ofNullable(MtBump.findById(id)));
  }

  /** The newest bumps, of one repository or of all of them. */
  @ActivateRequestContext
  public List<MtBump> bumps(String repository, int limit) {
    return DbRetry.inNewTx(
        "read the newest bumps",
        () -> {
          Sort newestFirst = Sort.by("startedAt").descending();
          if (repository == null || repository.isBlank()) {
            List<MtBump> all = MtBump.findAll(newestFirst).page(0, limit).list();
            return all;
          }
          List<MtBump> ofOne =
              MtBump.find("repository = ?1", newestFirst, repository).page(0, limit).list();
          return ofOne;
        });
  }

  /**
   * One pin a bump moved, as {@link #replaceBumpDependencies} records it (qits-2994).
   *
   * @param upstreamRepository the repository whose releases {@code versions} walks; null for a change
   *     with no changelog range
   * @param versions the range, oldest first; empty for a change with no range
   */
  public record BumpDependency(
      String ecosystem,
      String manifestPath,
      String name,
      String from,
      String to,
      String upstreamRepository,
      List<SkippedVersionDto> versions) {}

  /**
   * <b>Replaces what one bump moved</b> (qits-2994): its rows deleted and the given ones written in
   * ONE transaction, positions in list order. A retried dispatch writes again, so a bump holds the
   * rows of its newest attempt and never a mix of two.
   */
  @ActivateRequestContext
  public void replaceBumpDependencies(UUID bumpId, List<BumpDependency> dependencies) {
    DbRetry.runInNewTx(
        "replace the dependency changes of bump " + bumpId,
        () -> {
          MtBumpDependency.delete("bumpId", bumpId);
          int position = 0;
          for (BumpDependency dependency : dependencies) {
            MtBumpDependency row = new MtBumpDependency();
            row.id = Ids.newId();
            row.bumpId = bumpId;
            row.position = position++;
            row.ecosystem = dependency.ecosystem();
            row.manifestPath = dependency.manifestPath() == null ? "" : dependency.manifestPath();
            row.name = dependency.name();
            row.fromVersion = dependency.from();
            row.toVersion = dependency.to();
            row.upstreamRepository = dependency.upstreamRepository();
            row.versions = writeJson(dependency.versions());
            row.persist();
          }
          getEntityManager().flush();
        });
  }

  /** What the given bumps moved, by bump and then in each bump's change order. */
  @ActivateRequestContext
  public List<MtBumpDependency> bumpDependencies(Collection<UUID> bumpIds) {
    if (bumpIds == null || bumpIds.isEmpty()) {
      return List.of();
    }
    return DbRetry.inNewTx(
        "read the dependency changes of " + bumpIds.size() + " bump(s)",
        () -> {
          List<MtBumpDependency> rows =
              MtBumpDependency.find(
                      "bumpId in ?1", Sort.by("bumpId").and("position"), List.copyOf(bumpIds))
                  .list();
          return rows;
        });
  }

  /**
   * The bumps that pushed one of {@code shas} ({@code result_sha}), newest finished first — a bump
   * still running has none.
   */
  @ActivateRequestContext
  public List<MtBump> bumpsByResultSha(Collection<String> shas) {
    if (shas == null || shas.isEmpty()) {
      return List.of();
    }
    return DbRetry.inNewTx(
        "read the bumps that pushed " + shas.size() + " commit(s)",
        () -> {
          List<MtBump> rows =
              MtBump.find(
                      "resultSha in ?1",
                      Sort.by(
                          "finishedAt", Sort.Direction.Descending, Sort.NullPrecedence.NULLS_LAST),
                      List.copyOf(shas))
                  .list();
          return rows;
        });
  }

  /**
   * The newest bumps still on their way. A bump is pending while it is asked for or running, and
   * after a green run while its branch is not released: the release is still owed (a pushed commit
   * and no answer yet), or the release request is still open. {@code converged} and {@code refused}
   * end it, as do a request that shipped, a failure and nothing to do.
   *
   * <p>The release arm is a GROUP bump's only, and since qits-1133 R5 nothing opens one: the rows it
   * matches are history, and the cached {@link MtBump#releaseState} it judges them by is written by
   * {@code LegacyGroupBranchSweep}'s reconcile step (qits-1895), which re-reads every row this arm
   * holds ({@link #groupBumpsAwaitingRelease}, the same predicate) until its request has closed —
   * WITHDRAWN, shipped, or {@code UNKNOWN} when qits-projects holds no such request.
   */
  @ActivateRequestContext
  public List<MtBump> pendingBumps(int limit) {
    return DbRetry.inNewTx(
        "read the pending bumps",
        () -> {
          List<MtBump> pending =
              MtBump.find(
                      // The release arm is a GROUP bump's: an automation's request id is the
                      // request it belongs to, never one it asked for, so a green one is over.
                      "status in ?1 or (status = ?2 and mode = ?5 and ((releaseRequestId is null"
                          + " and resultSha is not null) or (releaseRequestId not in ?3 and"
                          + " (releaseState is null or releaseState in ?4))))",
                      Sort.by("startedAt").descending(),
                      List.of(BumpStatus.REQUESTED.name(), BumpStatus.RUNNING.name()),
                      BumpStatus.SUCCEEDED.name(),
                      GROUP_RELEASE_ENDED,
                      GROUP_RELEASE_OPEN,
                      BumpMode.GROUP.name())
                  .page(0, limit)
                  .list();
          return pending;
        });
  }

  /**
   * <b>Every green GROUP bump whose release request is still open as far as the row knows</b> — the
   * release arm of {@link #pendingBumps} with no limit and none of its other arms: {@code mode =
   * GROUP}, SUCCEEDED, a real request id (not null, {@code converged} or {@code refused}), and a
   * cached {@link MtBump#releaseState} that is null or in {@link #GROUP_RELEASE_OPEN}.
   *
   * <p>What {@code LegacyGroupBranchSweep} reconciles (qits-1895): nothing has re-read these rows
   * since qits-1133 R5 removed the group path, so a request FINALIZED weeks ago still lists its bump
   * as pending. A row the sweep settles no longer matches, which is what makes the step idempotent.
   * Oldest first, so a log line reads in the order the rows were opened.
   */
  @ActivateRequestContext
  public List<MtBump> groupBumpsAwaitingRelease() {
    return DbRetry.inNewTx(
        "read the group bumps awaiting a release",
        () -> {
          List<MtBump> awaiting =
              MtBump.find(
                      "status = ?1 and mode = ?2 and releaseRequestId is not null and"
                          + " releaseRequestId not in ?3 and (releaseState is null or"
                          + " releaseState in ?4)",
                      Sort.by("startedAt"),
                      BumpStatus.SUCCEEDED.name(),
                      BumpMode.GROUP.name(),
                      GROUP_RELEASE_ENDED,
                      GROUP_RELEASE_OPEN)
                  .list();
          return awaiting;
        });
  }

  /** Every bump that has not ended — what the poller drives. */
  @ActivateRequestContext
  public List<MtBump> activeBumps() {
    return DbRetry.inNewTx(
        "read the bumps still running",
        () ->
            MtBump.find(
                    "status in ?1",
                    Sort.by("startedAt"),
                    List.of(BumpStatus.REQUESTED.name(), BumpStatus.RUNNING.name()))
                .list());
  }

  /**
   * WHEN THE DISPATCHER LAST REACHED EACH REPOSITORY — the newest {@code opened_at} of the MAIN-ONLY
   * release requests it opened there, one entry per repository that has ever had one.
   *
   * <p><b>It exists to break a tie, and the tie used to be broken by the alphabet.</b> The
   * dispatcher builds its candidates by walking {@link #repositories()}, which sorts by name, and
   * {@code BumpOrder} then hands out the first free candidate in the order it was given — so among
   * repositories that are equally ready, the arbiter was the first letter of the name, and a fan-out
   * of the whole estate always ended with the same repositories (measured 2026-09-13: {@code
   * qits-workspace-daemon} nine repositories after {@code qits-projects-daemon} for the same two
   * jars). Ordering the candidates by this map ascending puts the least-recently-reached first.
   *
   * <p><b>MAIN-ONLY requests only.</b> A person's request is not the dispatcher reaching a
   * repository. Until R5 this read the SCHEDULED group bumps; those are history now, and a map built
   * from them would freeze the order at the cutover.
   *
   * <p>A repository never reached is simply ABSENT: "never" is not a timestamp, and the caller
   * decides what it ranks as (the oldest).
   */
  @ActivateRequestContext
  public Map<String, Instant> lastDispatchedAt() {
    return DbRetry.inNewTx(
        "read when the dispatcher last reached each repository",
        () -> {
          List<Object[]> rows =
              getEntityManager()
                  .createQuery(
                      "select request.repository, max(request.openedAt) from MtReleaseRequest"
                          + " request where request.opened = true and request.purpose = :purpose"
                          + " and request.openedAt is not null group by request.repository",
                      Object[].class)
                  .setParameter("purpose", MtReleaseRequest.MAIN_ONLY)
                  .getResultList();
          Map<String, Instant> newest = new LinkedHashMap<>();
          for (Object[] row : rows) {
            newest.put((String) row[0], (Instant) row[1]);
          }
          return newest;
        });
  }

  /**
   * Marks a repository as owed a prompt re-offer (qits-1578): its {@code dependency-bump} ended
   * SUPERSEDED because its release request closed, or COMMITTED onto the very fold its request
   * then released without it (qits-2290) — or a GITLINK it embeds released while it had no open
   * request (qits-1653). The first mark is kept — a second stranding changes nothing about
   * how long it has waited. A repository this inventory does not hold is ignored.
   */
  @ActivateRequestContext
  public void markReofferOwed(String repository, Instant now) {
    DbRetry.runInNewTx(
        "mark " + repository + " as owed a re-offer",
        () -> {
          MtRepository row = findById(repository);
          if (row == null || row.reofferOwedAt != null) {
            return;
          }
          row.reofferOwedAt = now;
          getEntityManager().flush();
        });
  }

  /**
   * <b>A green {@code dependency-bump} whose commit missed the release is no success</b>
   * (qits-3592): moves the row from SUCCEEDED to SUPERSEDED and rewrites its sentence, keeping its
   * {@code resultSha} and finish time — what it wrote, and when, are still facts. Conditional on the
   * row still being SUCCEEDED, so a second announcement of the same release rewrites nothing.
   *
   * @return whether the row was moved
   */
  @ActivateRequestContext
  public boolean supersedeStranded(UUID id, String message) {
    return DbRetry.inNewTx(
        "supersede the stranded bump " + id,
        () ->
            MtBump.update(
                    "status = ?1, message = ?2 where id = ?3 and status = ?4",
                    BumpStatus.SUPERSEDED.name(),
                    message,
                    id,
                    BumpStatus.SUCCEEDED.name())
                == 1);
  }

  /** Clears a repository's re-offer mark — the dispatcher opened its main-only request. */
  @ActivateRequestContext
  public void clearReofferOwed(String repository) {
    DbRetry.runInNewTx(
        "clear the re-offer mark of " + repository,
        () -> {
          MtRepository row = findById(repository);
          if (row == null || row.reofferOwedAt == null) {
            return;
          }
          row.reofferOwedAt = null;
          getEntityManager().flush();
        });
  }

  /**
   * Records what one dispatcher walk found about who is owed a bump (qits-2094): every repository
   * in {@code owed} that carries no {@code owed_since} yet is stamped {@code now} — a stamp already
   * there is kept, because the wait it measures has not ended — and every repository in {@code
   * settled} loses its stamp. One transaction for the whole walk; a repository this inventory does
   * not hold is ignored.
   */
  @ActivateRequestContext
  public void recordOwed(Set<String> owed, Set<String> settled, Instant now) {
    if (owed.isEmpty() && settled.isEmpty()) {
      return;
    }
    DbRetry.runInNewTx(
        "record which repositories are owed a bump",
        () -> {
          for (String repository : owed) {
            MtRepository row = findById(repository);
            if (row != null && row.owedSince == null) {
              row.owedSince = now;
            }
          }
          for (String repository : settled) {
            MtRepository row = findById(repository);
            if (row != null) {
              row.owedSince = null;
            }
          }
          getEntityManager().flush();
        });
  }

  /** Clears a repository's {@code owed_since} — the dispatcher opened its main-only request. */
  @ActivateRequestContext
  public void clearOwed(String repository) {
    recordOwed(Set.of(), Set.of(repository), Instant.now());
  }

  // --- release-request automations -----------------------------------------------------------

  /**
   * One automation row to open — everything {@link #openAutomation} writes, named rather than
   * positional because eleven strings in a row are a transposition waiting to happen.
   *
   * @param repository the repository, as the catalog spells it
   * @param kind the kind's wire name, {@code mt_bump.automation_kind}; also the row's group label
   * @param requestId the release request, or null for a row the targeted door opens
   * @param foldSha the fold this outcome is for, or null for the same row
   * @param previousFoldSha the fold before it, as the trigger named it, or null
   * @param automationOnly whether only the applicable kinds' own paths changed since then, or null
   * @param branch the ref the run writes
   * @param workItem the commit subject's scope, or null
   * @param environment which environment's ci runs it
   * @param trigger FOLD, MANUAL — or SCHEDULED, which nothing here writes
   * @param changes a MaintenanceBump run's changes, frozen here as a bump's are; empty otherwise —
   *     and null for a re-run row whose plan the worker has not read yet (qits-1687), which {@link
   *     #automationPlanned} then fills
   * @param extras the kind's own payload fields, or empty
   * @param status REQUESTED to queue a run; NOTHING_TO_DO or FAILED to record an outcome no run is
   *     needed for (a FRESH plan, a carry-over, a breaker that is still tripped)
   * @param message the sentence, for a row opened already ended
   * @param foldRef the branch the request is folded onto, or null when not known (qits-1158)
   * @param qualifiedId the request's logical id, or null when not known (qits-1158)
   */
  public record AutomationOpening(
      String repository,
      String kind,
      String requestId,
      String foldSha,
      String previousFoldSha,
      Boolean automationOnly,
      String branch,
      String workItem,
      String environment,
      BumpTrigger trigger,
      List<?> changes,
      Map<String, Object> extras,
      BumpStatus status,
      String message,
      String foldRef,
      String qualifiedId) {

    /** An opening that names no fold ref and no logical id. */
    public AutomationOpening(
        String repository,
        String kind,
        String requestId,
        String foldSha,
        String previousFoldSha,
        Boolean automationOnly,
        String branch,
        String workItem,
        String environment,
        BumpTrigger trigger,
        List<?> changes,
        Map<String, Object> extras,
        BumpStatus status,
        String message) {
      this(
          repository, kind, requestId, foldSha, previousFoldSha, automationOnly, branch, workItem,
          environment, trigger, changes, extras, status, message, null, null);
    }
  }

  /**
   * Opens one release-request automation row, <b>locked per (repository, kind, request)</b>.
   *
   * <p><b>The lock is a transaction-scoped advisory lock</b>, taken before anything is read, because
   * the two callers that race here are ordinary rather than rare: qits-projects posts every fold and
   * then its thirty-second sweep posts the same fold again whenever the first answer was not final,
   * and a re-run press can land between the two. Without it both would read "no row for this fold",
   * both would insert, and one fold would carry two runs.
   *
   * <p>Inside the lock, in order:
   *
   * <ul>
   *   <li><b>{@code exclusive}</b> (the re-run door, the targeted door): an active row of this
   *       (request, kind) — or, with no request, of this (repository, kind, branch) — is a 409, named;
   *   <li><b>otherwise</b> (a fold): a FOLD row for the same (request, kind, fold, branch) is the
   *       answer already, and its id comes back unchanged — the trigger is idempotent per fold;
   *   <li><b>every WAITING row of this (request, kind) on another fold is SUPERSEDED</b>: only the
   *       newest waiting fold is kept, because a run for a fold the request has left answers nothing.
   *       A RUNNING one is left to end; its ending compares its fold and supersedes itself.
   * </ul>
   *
   * @return the row's id — the new one, or the one this fold already had
   */
  @ActivateRequestContext
  public UUID openAutomation(AutomationOpening opening, boolean exclusive, Instant now) {
    return openAutomation(opening, exclusive, false, now);
  }

  /**
   * The re-run door's exclusive open (qits-2226): as {@link #openAutomation} with {@code exclusive},
   * except that active rows of this (request, kind) that were <b>never sent</b> — REQUESTED with no
   * CI run, typically waiting behind the estate-wide cap — are SUPERSEDED by the new row in the same
   * transaction instead of refusing it. A row that holds a CI run, or is RUNNING, is still the 409:
   * that run writes the branch, and a second one beside it would race it.
   *
   * <p><b>The supersede is conditional</b> — {@code status = REQUESTED and ciRunId is null}, checked
   * by the update itself — because the worker may be sending that very row while the door opens: a
   * row qits-ci accepted in between is RUNNING by the time the update runs, matches nothing, and the
   * door answers the 409 after all, with nothing opened.
   */
  @ActivateRequestContext
  public UUID openRerun(AutomationOpening opening, Instant now) {
    return openAutomation(opening, true, true, now);
  }

  private UUID openAutomation(
      AutomationOpening opening, boolean exclusive, boolean replaceUnsent, Instant now) {
    String scope =
        opening.requestId() != null ? opening.requestId() : "branch:" + opening.branch();
    return DbRetry.inNewTx(
        "open the " + opening.kind() + " automation of " + opening.repository() + " for " + scope,
        () -> {
          getEntityManager()
              .createNativeQuery(
                  "select count(*) from (select pg_advisory_xact_lock(hashtext(?1))) as locked")
              .setParameter(
                  1, "automation|" + opening.repository() + "|" + opening.kind() + "|" + scope)
              .getSingleResult();
          UUID id = Ids.newId();
          if (exclusive) {
            List<MtBump> active =
                opening.requestId() != null
                    ? MtBump.<MtBump>find(
                            "mode = ?1 and releaseRequestId = ?2 and automationKind = ?3"
                                + " and status in ?4",
                            Sort.by("startedAt"),
                            BumpMode.AUTOMATION.name(),
                            opening.requestId(),
                            opening.kind(),
                            ACTIVE)
                        .list()
                    : MtBump.<MtBump>find(
                            "mode = ?1 and repository = ?2 and automationKind = ?3 and branch = ?4"
                                + " and status in ?5",
                            Sort.by("startedAt"),
                            BumpMode.AUTOMATION.name(),
                            opening.repository(),
                            opening.kind(),
                            opening.branch(),
                            ACTIVE)
                        .list();
            for (MtBump row : active) {
              if (!replaceUnsent || !supersedeUnsent(row, id, now)) {
                throw BumpAlreadyActiveException.onBranch(
                    opening.repository(), row.branch, row.id);
              }
            }
          } else if (opening.trigger() == BumpTrigger.FOLD
              && opening.requestId() != null
              && opening.foldSha() != null) {
            // A SUPERSEDED row is not this fold's answer (qits-3237): a request back on a fold it
            // left has only those there, and the trigger that decides the kind again must open one.
            MtBump existing =
                MtBump.find(
                        "mode = ?1 and releaseRequestId = ?2 and automationKind = ?3 and foldSha = ?4"
                            + " and branch = ?5 and trigger = ?6 and status <> ?7",
                        BumpMode.AUTOMATION.name(),
                        opening.requestId(),
                        opening.kind(),
                        opening.foldSha(),
                        opening.branch(),
                        opening.trigger().name(),
                        BumpStatus.SUPERSEDED.name())
                    .firstResult();
            if (existing != null) {
              return existing.id;
            }
          }
          if (opening.requestId() != null && opening.foldSha() != null) {
            supersedeWaitingRows(opening.requestId(), opening.kind(), opening.foldSha(), now);
          }
          MtBump row = new MtBump();
          row.id = id;
          row.repository = opening.repository();
          row.groupName = opening.kind();
          row.mode = BumpMode.AUTOMATION.name();
          row.automationKind = opening.kind();
          row.branch = opening.branch();
          row.environment = opening.environment();
          row.trigger = opening.trigger().name();
          row.status = opening.status().name();
          // Null stays null (qits-1687): it is how a re-run row says it has not been planned yet.
          row.changes = opening.changes() == null ? null : writeJson(opening.changes());
          row.automationExtras =
              opening.extras() == null || opening.extras().isEmpty()
                  ? null
                  : writeJson(opening.extras());
          row.releaseRequestId = opening.requestId();
          row.releaseRequestQualifiedId = opening.qualifiedId();
          row.foldRef = opening.foldRef();
          row.foldSha = opening.foldSha();
          row.previousFoldSha = opening.previousFoldSha();
          row.automationOnly = opening.automationOnly();
          row.workItem = opening.workItem();
          row.message = opening.message();
          row.startedAt = now;
          row.finishedAt = opening.status().terminal() ? now : null;
          row.persist();
          getEntityManager().flush();
          return row.id;
        });
  }

  /**
   * <b>Writes a re-run row's plan onto it</b> (qits-1687): the branch the plan's first run writes,
   * its changes and its extras, and clears the "planning" sentence. Only onto a row that is still
   * REQUESTED and still unplanned — a fold that moved on may have superseded it while the worker
   * read the plan, and that ending stands.
   *
   * @return whether the plan was written
   */
  @ActivateRequestContext
  public boolean automationPlanned(
      UUID id, String branch, List<?> changes, Map<String, Object> extras) {
    return DbRetry.inNewTx(
        "record the plan of automation " + id,
        () -> {
          MtBump row = MtBump.findById(id);
          if (row == null
              || !BumpStatus.REQUESTED.name().equals(row.status)
              || row.changes != null) {
            return false;
          }
          if (branch != null) {
            row.branch = branch;
          }
          row.changes = writeJson(changes);
          row.automationExtras = extras == null || extras.isEmpty() ? null : writeJson(extras);
          row.message = null;
          getEntityManager().flush();
          return true;
        });
  }

  /**
   * Every automation row of one request at one fold, oldest first — what the trigger and the read
   * door answer from.
   */
  @ActivateRequestContext
  public List<MtBump> automations(String requestId, String foldSha) {
    if (requestId == null || foldSha == null) {
      return List.of();
    }
    return DbRetry.inNewTx(
        "read the automations of one fold",
        () ->
            MtBump.<MtBump>find(
                    "mode = ?1 and releaseRequestId = ?2 and foldSha = ?3",
                    Sort.by("startedAt"),
                    BumpMode.AUTOMATION.name(),
                    requestId,
                    foldSha)
                .list());
  }

  /** Every row of one (request, kind), newest first — what the circuit breaker walks. */
  @ActivateRequestContext
  public List<MtBump> automationHistory(String requestId, String kind) {
    if (requestId == null || kind == null) {
      return List.of();
    }
    return DbRetry.inNewTx(
        "read the automation history of one request",
        () ->
            MtBump.<MtBump>find(
                    "mode = ?1 and releaseRequestId = ?2 and automationKind = ?3",
                    Sort.by("startedAt").descending(),
                    BumpMode.AUTOMATION.name(),
                    requestId,
                    kind)
                .list());
  }

  /** The newest row of one (request, kind), whatever became of it. */
  @ActivateRequestContext
  public Optional<MtBump> latestAutomation(String requestId, String kind) {
    return automationHistory(requestId, kind).stream().findFirst();
  }

  /**
   * Whether a {@code dependency-bump} history actually wrote a bump — any row that is not
   * SUPERSEDED and ended SUCCEEDED (qits-1173). Shared by {@code BumpDispatcher.held} and {@code
   * AutomationService.withdrawIfNothingToBump}: a withdrawn request's "nothing to bump" is only
   * true when this is false, never on the strength of a later NOTHING_TO_DO row alone.
   */
  public static boolean wroteABump(List<MtBump> history) {
    return history.stream()
        .filter(row -> !BumpStatus.SUPERSEDED.name().equals(row.status))
        .anyMatch(row -> BumpStatus.SUCCEEDED.name().equals(row.status));
  }

  /**
   * The fold the newest automation row of one request is for — what the read door answers when it
   * is not told which fold. Empty when the request has none.
   */
  @ActivateRequestContext
  public Optional<MtBump> newestAutomation(String requestId) {
    if (requestId == null) {
      return Optional.empty();
    }
    return DbRetry.inNewTx(
        "read the newest automation of one request",
        () ->
            Optional.ofNullable(
                (MtBump)
                    MtBump.find(
                            "mode = ?1 and releaseRequestId = ?2 and foldSha is not null",
                            Sort.by("startedAt").descending(),
                            BumpMode.AUTOMATION.name(),
                            requestId)
                        .firstResult()));
  }

  /**
   * The fold the read door answers when it is not told which (qits-1920): the newer of the newest
   * automation row's fold and the newest deferral's, by {@code startedAt} against {@code createdAt}.
   * A fold where every kind was deferred has no {@link MtBump} row, and without the deferrals the
   * door fell back to an older fold. Empty when the request has neither.
   */
  @ActivateRequestContext
  public Optional<String> newestAutomationFold(String requestId) {
    if (requestId == null) {
      return Optional.empty();
    }
    Optional<MtBump> row = newestAutomation(requestId);
    Optional<MtAutomationDeferral> deferral =
        DbRetry.inNewTx(
            "read the newest automation deferral of one request",
            () ->
                Optional.ofNullable(
                    (MtAutomationDeferral)
                        MtAutomationDeferral.find(
                                "requestId = ?1", Sort.by("createdAt").descending(), requestId)
                            .firstResult()));
    if (deferral.isPresent()
        && (row.isEmpty() || deferral.get().createdAt.isAfter(row.get().startedAt))) {
      return Optional.of(deferral.get().foldSha);
    }
    return row.map(bump -> bump.foldSha);
  }

  /**
   * Records that the trigger answered one kind DEFERRED at one fold (qits-1920), {@code on conflict
   * do nothing}: qits-projects asks about the same fold again until its answer is final, and the
   * first deferral's sentence and moment stand.
   *
   * @return whether this call wrote the row, rather than finding it there
   */
  @ActivateRequestContext
  public boolean recordDeferral(
      String requestId, String foldSha, String kind, String detail, Instant now) {
    return DbRetry.inNewTx(
        "record the deferral of " + kind + " for " + requestId,
        () ->
            getEntityManager()
                .createNativeQuery(
                    "insert into mt_automation_deferral"
                        + " (id, request_id, fold_sha, automation_kind, detail, created_at)"
                        + " values (?1, ?2, ?3, ?4, ?5, ?6)"
                        + " on conflict (request_id, fold_sha, automation_kind) do nothing")
                .setParameter(1, Ids.newId())
                .setParameter(2, requestId)
                .setParameter(3, foldSha)
                .setParameter(4, kind)
                .setParameter(5, detail)
                .setParameter(6, now)
                .executeUpdate()
                > 0);
  }

  /** Every kind deferred at one fold of one request, oldest first (qits-1920). */
  @ActivateRequestContext
  public List<MtAutomationDeferral> deferrals(String requestId, String foldSha) {
    if (requestId == null || foldSha == null) {
      return List.of();
    }
    return DbRetry.inNewTx(
        "read the automation deferrals of one fold",
        () ->
            MtAutomationDeferral.<MtAutomationDeferral>find(
                    "requestId = ?1 and foldSha = ?2", Sort.by("createdAt"), requestId, foldSha)
                .list());
  }

  /**
   * How many automation runs are RUNNING estate-wide — the cap's question. qits-ci's slots are few,
   * and automations queue as ordinary event runs beside the release requests' own QA.
   */
  @ActivateRequestContext
  public long runningAutomationCount() {
    return DbRetry.inNewTx(
        "count the running automations",
        () ->
            MtBump.count(
                "mode = ?1 and status = ?2",
                BumpMode.AUTOMATION.name(),
                BumpStatus.RUNNING.name()));
  }

  /**
   * Every RUNNING automation estate-wide, oldest first — the rows that hold the cap's slots, named
   * in the sentence of a row that waits for one (qits-2226).
   */
  @ActivateRequestContext
  public List<MtBump> runningAutomations() {
    return DbRetry.inNewTx(
        "read the running automations",
        () ->
            MtBump.<MtBump>find(
                    "mode = ?1 and status = ?2",
                    Sort.by("startedAt"),
                    BumpMode.AUTOMATION.name(),
                    BumpStatus.RUNNING.name())
                .list());
  }

  /**
   * The RUNNING automation writing one (repository, kind, branch), if there is one — which is what
   * "one active run per (request, kind)" means for a kind's own branch, and per source branch for a
   * kind that writes the request's.
   */
  @ActivateRequestContext
  public Optional<MtBump> runningAutomation(String repository, String kind, String branch) {
    return DbRetry.inNewTx(
        "read the running automation of one branch",
        () ->
            Optional.ofNullable(
                (MtBump)
                    MtBump.find(
                            "mode = ?1 and repository = ?2 and automationKind = ?3 and branch = ?4"
                                + " and status = ?5",
                            BumpMode.AUTOMATION.name(),
                            repository,
                            kind,
                            branch,
                            BumpStatus.RUNNING.name())
                        .firstResult()));
  }

  /**
   * Every automation row that wrote one branch of one repository, newest first — what the
   * automation-branch sweep reads to see whether the branch is still being worked on and how long
   * ago this service last touched it.
   */
  @ActivateRequestContext
  public List<MtBump> automationsOnBranch(String repository, String branch) {
    return DbRetry.inNewTx(
        "read the automations of one branch",
        () ->
            MtBump.<MtBump>find(
                    "mode = ?1 and repository = ?2 and branch = ?3",
                    Sort.by("startedAt").descending(),
                    BumpMode.AUTOMATION.name(),
                    repository,
                    branch)
                .list());
  }

  /** Every automation row still waiting for a run, oldest first — what an ending dispatches next. */
  @ActivateRequestContext
  public List<MtBump> waitingAutomations() {
    return DbRetry.inNewTx(
        "read the waiting automations",
        () ->
            MtBump.<MtBump>find(
                    "mode = ?1 and status = ?2",
                    Sort.by("startedAt"),
                    BumpMode.AUTOMATION.name(),
                    BumpStatus.REQUESTED.name())
                .list());
  }

  /**
   * Every automation row of one request still REQUESTED or RUNNING, on any fold, oldest first —
   * what a fold's settle reads for the re-runs a door opened on an earlier fold (qits-1726).
   */
  @ActivateRequestContext
  public List<MtBump> activeAutomations(String requestId) {
    if (requestId == null) {
      return List.of();
    }
    return DbRetry.inNewTx(
        "read the active automations of one request",
        () ->
            MtBump.<MtBump>find(
                    "mode = ?1 and releaseRequestId = ?2 and status in ?3",
                    Sort.by("startedAt"),
                    BumpMode.AUTOMATION.name(),
                    requestId,
                    ACTIVE)
                .list());
  }

  /**
   * Supersedes every WAITING row of one (request, kind) whose fold is not {@code exceptFold}: only
   * the newest waiting fold is kept. A RUNNING row is not touched — see {@link #openAutomation}. A
   * door's re-run superseded here is not opened again and its sentence promises nothing; the
   * re-open that names its new row (qits-1726, qits-2065) is {@code AutomationService}'s, on the
   * dispatch and ending paths.
   *
   * @return how many rows were superseded
   */
  @ActivateRequestContext
  public int supersedeWaiting(String requestId, String kind, String exceptFold) {
    return DbRetry.inNewTx(
        "supersede the waiting automations of one request",
        () -> {
          int count = supersedeWaitingRows(requestId, kind, exceptFold, Instant.now());
          getEntityManager().flush();
          return count;
        });
  }

  private static int supersedeWaitingRows(
      String requestId, String kind, String exceptFold, Instant now) {
    List<MtBump> waiting =
        MtBump.<MtBump>find(
                "mode = ?1 and releaseRequestId = ?2 and automationKind = ?3 and status = ?4"
                    + " and (foldSha is null or foldSha <> ?5)",
                BumpMode.AUTOMATION.name(),
                requestId,
                kind,
                BumpStatus.REQUESTED.name(),
                exceptFold)
            .list();
    for (MtBump row : waiting) {
      row.status = BumpStatus.SUPERSEDED.name();
      row.finishedAt = now;
      row.message =
          "superseded before it ran: the release request moved on to fold " + abbreviate(exceptFold);
    }
    return waiting.size();
  }

  /**
   * Supersedes one active row the re-run door replaces (qits-2226), if it was never sent: still
   * REQUESTED, with no CI run. The condition is the update's own, so a send the worker finished
   * meanwhile is not overwritten.
   *
   * @return whether it was superseded; false is the 409
   */
  private static boolean supersedeUnsent(MtBump row, UUID rerun, Instant now) {
    if (!BumpStatus.REQUESTED.name().equals(row.status) || row.ciRunId != null) {
      return false;
    }
    return MtBump.update(
            "status = ?1, finishedAt = ?2, message = ?3"
                + " where id = ?4 and status = ?5 and ciRunId is null",
            BumpStatus.SUPERSEDED.name(),
            now,
            "superseded by the re-run " + rerun + " before it was sent",
            row.id,
            BumpStatus.REQUESTED.name())
        == 1;
  }

  private static String abbreviate(String sha) {
    return sha == null || sha.length() <= 12 ? sha : sha.substring(0, 12);
  }

  private static final List<String> ACTIVE =
      List.of(BumpStatus.REQUESTED.name(), BumpStatus.RUNNING.name());

  // --- the sbom graph -------------------------------------------------------------------------

  /**
   * The row an announced release leaves behind, PENDING, for the ingest to pick up.
   *
   * <p><b>The row IS the outbox and this method is deliberately not an upsert of everything.</b> A
   * coordinate already known is LEFT ALONE — its status, its error and its graph are the reading of
   * an immutable released version, and a redelivered frame is not new evidence about it. Without
   * that, every catch-up sweep would re-queue every release it re-offered and the ingest would ask
   * qits-artifacts the same question about the same bytes for ever.
   *
   * @return the row's id, whether it was created here or was already there
   */
  @ActivateRequestContext
  public UUID upsertArtifact(
      Ecosystem ecosystem,
      String name,
      String version,
      String repository,
      Instant occurredAt) {
    try {
      return upsertArtifactWrite(ecosystem, name, version, repository, occurredAt);
    } finally {
      adoptionInputsChanged();
    }
  }

  private UUID upsertArtifactWrite(
      Ecosystem ecosystem,
      String name,
      String version,
      String repository,
      Instant occurredAt) {
    return upsertArtifact(
        ecosystem.wireName(), name, version, repository, occurredAt, ReleaseOrigin.NONE);
  }

  /**
   * The same, with where the release came from — the project, the release.yml section and the run
   * the SBOM check reads (V14).
   *
   * <p><b>Those three are the one exception to "a known coordinate is left alone", and only ever
   * from null.</b> They are facts about the release, not readings of its document, so a redelivered
   * frame that names one the row does not hold yet fills it in; a value already stored is never
   * overwritten.
   */
  @ActivateRequestContext
  public UUID upsertArtifact(
      Ecosystem ecosystem,
      String name,
      String version,
      String repository,
      Instant occurredAt,
      ReleaseOrigin origin) {
    try {
      return upsertArtifactWrite(ecosystem, name, version, repository, occurredAt, origin);
    } finally {
      adoptionInputsChanged();
    }
  }

  private UUID upsertArtifactWrite(
      Ecosystem ecosystem,
      String name,
      String version,
      String repository,
      Instant occurredAt,
      ReleaseOrigin origin) {
    return upsertArtifact(ecosystem.wireName(), name, version, repository, occurredAt, origin);
  }

  /**
   * <b>The row a released DAEMON BINARY leaves behind — PENDING, an outbox like any other.</b>
   *
   * <p>A sibling of the {@link Ecosystem} overload of {@code upsertArtifact}, sharing its write,
   * and separate only because that one takes an enum: the ecosystem column takes {@link
   * Ecosystem#DAEMON_WIRE_NAME} as the literal string — it is not an {@link Ecosystem} and must not
   * become one, and {@code varchar(32)} with no check constraint has always been able to hold it. Everything else is the same rule: a
   * coordinate already known is left alone, a new one is written PENDING, and the caller queues the
   * fetch ({@code SbomIngestService.announcedDaemon}).
   *
   * <p>The row does two jobs. It is what the pin source derives a keep for the binary from (see
   * {@code control/CarriedDaemons}), and it is the outbox for the binary's bill of materials, which
   * qits-artifacts stores under the {@code daemon} segment of the SBOM route and {@code SbomClient}
   * addresses by this stored word.
   *
   * <p><b>It used to be written terminal FAILED</b>, because the SBOM route was then addressed
   * through an {@link Ecosystem} and a daemon could not be named. That is gone, and V13 re-queues
   * the rows it wrote.
   *
   * @return the row's id, whether it was created here or was already there
   */
  @ActivateRequestContext
  public UUID upsertDaemonArtifact(
      String name, String version, String repository, Instant occurredAt) {
    return upsertDaemonArtifact(name, version, repository, occurredAt, ReleaseOrigin.NONE);
  }

  /** The same, with where the release came from. See the {@link ReleaseOrigin} overload above. */
  @ActivateRequestContext
  public UUID upsertDaemonArtifact(
      String name, String version, String repository, Instant occurredAt, ReleaseOrigin origin) {
    return upsertArtifact(
        Ecosystem.DAEMON_WIRE_NAME, name, version, repository, occurredAt, origin);
  }

  private UUID upsertArtifact(
      String type,
      String name,
      String version,
      String repository,
      Instant occurredAt,
      ReleaseOrigin origin) {
    ReleaseOrigin from = origin == null ? ReleaseOrigin.NONE : origin;
    return DbRetry.inNewTx(
        "record the released artifact " + name + " " + version,
        () -> {
          MtArtifact row = artifactRow(type, name, version);
          if (row != null) {
            // Left alone — except the release's own origin, filled in where it is still null.
            boolean filled = false;
            if (row.projectId == null && from.projectId() != null) {
              row.projectId = from.projectId();
              filled = true;
            }
            if (row.section == null && from.section() != null) {
              row.section = from.section();
              filled = true;
            }
            if (row.runId == null && from.runId() != null) {
              row.runId = from.runId();
              filled = true;
            }
            if (filled) {
              getEntityManager().flush();
            }
            return row.id;
          }
          row = new MtArtifact();
          row.id = Ids.newId();
          row.ecosystem = type;
          row.name = name;
          row.version = version;
          row.repository = repository;
          row.occurredAt = occurredAt;
          row.sbomStatus = SbomStatus.PENDING.name();
          row.projectId = from.projectId();
          row.section = from.section();
          row.runId = from.runId();
          row.persist();
          getEntityManager().flush();
          return row.id;
        });
  }

  /**
   * The manual backfill's write: create the row, or put an existing one back to PENDING.
   *
   * <p><b>The by-hand way to move a MISSING or FAILED row</b>; the other is the daily SBOM check,
   * which re-reads both. A person who knows a document has since been stored and will not wait for
   * the check asks for it by hand, and this is what that ask writes. The graph is left standing until the re-ingest replaces it: a row
   * with no components for a minute would read as an artifact that contains nothing.
   */
  @ActivateRequestContext
  public UUID requeueArtifact(
      Ecosystem ecosystem, String name, String version, String repository, Instant now) {
    return requeueArtifact(ecosystem.wireName(), name, version, repository, now);
  }

  /**
   * The same, keyed by the artifact's stored wire type — {@code maven}, {@code npm}, {@code docker}
   * or {@code daemon} — which is how a daemon row, not being an {@link Ecosystem}, is re-queued.
   */
  @ActivateRequestContext
  public UUID requeueArtifact(
      String type, String name, String version, String repository, Instant now) {
    return DbRetry.inNewTx(
        "re-queue the sbom of " + name + " " + version,
        () -> {
          MtArtifact row = artifactRow(type, name, version);
          if (row == null) {
            row = new MtArtifact();
            row.id = Ids.newId();
            row.ecosystem = type;
            row.name = name;
            row.version = version;
            row.repository = repository;
            // NOW, because nobody announced this one: a manual backfill of a release from months
            // ago has no frame to take a moment from, and inventing one would put it in the middle
            // of the ordering the dependents view is built on.
            row.occurredAt = now;
            row.sbomStatus = SbomStatus.PENDING.name();
            row.persist();
          } else {
            row.sbomStatus = SbomStatus.PENDING.name();
            row.sbomError = null;
            if (repository != null && !repository.isBlank()) {
              row.repository = repository;
            }
          }
          getEntityManager().flush();
          return row.id;
        });
  }

  /**
   * The whole of one artifact's graph, replaced in ONE transaction, and the row marked INGESTED.
   *
   * <p><b>Wholesale, for {@code replaceInventory}'s reason.</b> A document is one reading of one
   * immutable release; merging a second reading into the first would leave components from a parse
   * this build has since corrected. And a transaction that committed the delete and failed the
   * insert would leave an INGESTED artifact containing nothing, which is indistinguishable from a
   * release with no dependencies.
   *
   * <p>The edges are given by INDEX into {@code components}, with {@code -1} for the root, because
   * the caller cannot know the ids until they are minted here.
   *
   * @param components what the document listed, in document order
   * @param edges who pulled in whom, by position in that list
   */
  @ActivateRequestContext
  public void replaceGraph(
      UUID artifactId,
      List<ParsedSbom.Component> components,
      List<ParsedSbom.Edge> edges,
      Instant now) {
    try {
      replaceGraphWrite(artifactId, components, edges, now);
    } finally {
      adoptionInputsChanged();
    }
  }

  private void replaceGraphWrite(
      UUID artifactId,
      List<ParsedSbom.Component> components,
      List<ParsedSbom.Edge> edges,
      Instant now) {
    DbRetry.runInNewTx(
        "replace the sbom graph of " + artifactId,
        () -> {
          MtArtifact row = MtArtifact.findById(artifactId);
          if (row == null) {
            return;
          }
          // Edges first: they refer to the components, and the delete order is the insert order
          // reversed for the same reason a foreign key exists at all.
          MtArtifactEdge.delete("artifactId", artifactId);
          MtArtifactComponent.delete("artifactId", artifactId);

          List<UUID> ids = new java.util.ArrayList<>(components.size());
          for (ParsedSbom.Component component : components) {
            MtArtifactComponent stored = new MtArtifactComponent();
            // EVERY FIELD BEFORE THE PERSIST — the same rock replaceInventory names: a query below
            // makes Hibernate flush, and a row whose not-null columns are still unset fails the
            // flush rather than the insert.
            stored.id = Ids.newId();
            stored.artifactId = artifactId;
            stored.bomRef = component.bomRef();
            stored.purl = component.purl();
            stored.ecosystem =
                component.ecosystem() == null ? null : component.ecosystem().wireName();
            stored.name = component.name();
            stored.version = component.version();
            stored.direct = component.direct();
            stored.persist();
            ids.add(stored.id);
          }
          for (ParsedSbom.Edge edge : edges) {
            if (edge.child() < 0 || edge.child() >= ids.size() || edge.parent() >= ids.size()) {
              continue;
            }
            MtArtifactEdge stored = new MtArtifactEdge();
            stored.id = Ids.newId();
            stored.artifactId = artifactId;
            // -1 is the root, which is the artifact row itself and has no component id.
            stored.parentComponentId = edge.parent() < 0 ? null : ids.get(edge.parent());
            stored.childComponentId = ids.get(edge.child());
            stored.persist();
          }

          row.sbomStatus = SbomStatus.INGESTED.name();
          row.sbomError = null;
          row.ingestedAt = now;
          getEntityManager().flush();
        });
  }

  /**
   * qits-artifacts holds no document for this coordinate. Not terminal: the daily SBOM check
   * re-reads every MISSING row still in the store ({@code SbomIngestService#recheck}), so a document
   * backfilled since is ingested, and a manual {@link #requeueArtifact} asks again too.
   */
  @ActivateRequestContext
  public void markArtifactMissing(UUID artifactId) {
    try {
      markArtifactMissingWrite(artifactId);
    } finally {
      adoptionInputsChanged();
    }
  }

  private void markArtifactMissingWrite(UUID artifactId) {
    markArtifact(artifactId, SbomStatus.MISSING, null);
  }

  /** The document could not be read, and the sentence is what a person decides on. */
  @ActivateRequestContext
  public void markArtifactFailed(UUID artifactId, String error) {
    try {
      markArtifactFailedWrite(artifactId, error);
    } finally {
      adoptionInputsChanged();
    }
  }

  private void markArtifactFailedWrite(UUID artifactId, String error) {
    markArtifact(artifactId, SbomStatus.FAILED, error);
  }

  private void markArtifact(UUID artifactId, SbomStatus status, String error) {
    DbRetry.runInNewTx(
        "mark the sbom of " + artifactId + " " + status,
        () -> {
          MtArtifact row = MtArtifact.findById(artifactId);
          if (row == null) {
            return;
          }
          row.sbomStatus = status.name();
          row.sbomError = error;
          getEntityManager().flush();
        });
  }

  /** Every artifact still waiting for its document — what the sweep re-queues. */
  @ActivateRequestContext
  public List<MtArtifact> pendingArtifacts() {
    return DbRetry.inNewTx(
        "read the artifacts still owed an sbom",
        () ->
            MtArtifact.find(
                    "sbomStatus = ?1", Sort.by("occurredAt"), SbomStatus.PENDING.name())
                .list());
  }

  @ActivateRequestContext
  public Optional<MtArtifact> artifact(UUID id) {
    return DbRetry.inNewTx(
        "read one artifact row", () -> Optional.ofNullable(MtArtifact.findById(id)));
  }

  @ActivateRequestContext
  public Optional<MtArtifact> artifact(Ecosystem ecosystem, String name, String version) {
    return DbRetry.inNewTx(
        "read one artifact by coordinate",
        () -> Optional.ofNullable(artifactRow(ecosystem, name, version)));
  }

  private static MtArtifact artifactRow(Ecosystem ecosystem, String name, String version) {
    return artifactRow(ecosystem.wireName(), name, version);
  }

  private static MtArtifact artifactRow(String type, String name, String version) {
    return MtArtifact.find("ecosystem = ?1 and name = ?2 and version = ?3", type, name, version)
        .firstResult();
  }

  /**
   * One embedding of one dependency: the artifact that ships it, and the component row that says
   * so.
   *
   * @param artifact the released artifact whose document listed it
   * @param component what the document said about it
   */
  public record Dependent(MtArtifact artifact, MtArtifactComponent component) {}

  /**
   * <b>WHO SHIPS A COPY OF THIS.</b> Every ingested artifact whose bill of materials names the
   * dependency, direct or transitive.
   *
   * <p><b>Read in two steps rather than as one join, deliberately.</b> {@code
   * mt_artifact_component} carries a plain uuid rather than a mapped association — the same flat
   * shape every other table here uses — so the join would have to be native SQL. Two indexed reads
   * (the {@code (ecosystem, name)} index, then the artifacts by id) answer the same question, and
   * the set is bounded by how many versions of how many libraries embed one dependency.
   *
   * @param newestPerArtifactOnly the DEFAULT view: one row per dependent artifact NAME, the newest
   *     released version of it. A library released fifty times would otherwise answer this question
   *     fifty times over and bury the one fact anybody wanted — which of our things still ship it.
   */
  @ActivateRequestContext
  public List<Dependent> dependents(
      Ecosystem ecosystem, String name, boolean newestPerArtifactOnly) {
    return memo(
        Arrays.asList("dependents", ecosystem, name, newestPerArtifactOnly),
        () -> dependentsRead(ecosystem, name, newestPerArtifactOnly),
        ArrayList::new);
  }

  private List<Dependent> dependentsRead(
      Ecosystem ecosystem, String name, boolean newestPerArtifactOnly) {
    return DbRetry.inNewTx(
        "read the dependents of " + name,
        () -> {
          // BOTH reads inside the one transaction, which they wanted anyway: the second is keyed by
          // what the first answered.
          List<MtArtifactComponent> components =
              MtArtifactComponent.find(
                      "ecosystem = ?1 and name = ?2", ecosystem.wireName(), name)
                  .list();
          if (components.isEmpty()) {
            return List.<Dependent>of();
          }
          List<UUID> artifactIds =
              components.stream().map(component -> component.artifactId).distinct().toList();
          Map<UUID, MtArtifact> artifacts = new LinkedHashMap<>();
          for (MtArtifact row : MtArtifact.<MtArtifact>find("id in ?1", artifactIds).list()) {
            artifacts.put(row.id, row);
          }

          List<Dependent> found = new java.util.ArrayList<>();
          for (MtArtifactComponent component : components) {
            MtArtifact artifact = artifacts.get(component.artifactId);
            if (artifact != null) {
              found.add(new Dependent(artifact, component));
            }
          }
          // The dependent name, then newest first — the order the API serves and the order the
          // newest-per-name filter below reads.
          found.sort(dependentOrder());
          if (!newestPerArtifactOnly) {
            return List.copyOf(found);
          }
          List<Dependent> newest = new java.util.ArrayList<>();
          String previous = null;
          for (Dependent dependent : found) {
            String key = dependent.artifact().ecosystem + " " + dependent.artifact().name;
            if (!key.equals(previous)) {
              newest.add(dependent);
              previous = key;
            }
          }
          return List.copyOf(newest);
        });
  }

  /** Dependent name ascending, then the newest release of it first. */
  private static java.util.Comparator<Dependent> dependentOrder() {
    return java.util.Comparator.comparing(
            (Dependent dependent) -> dependent.artifact().ecosystem + " " + dependent.artifact().name)
        .thenComparing(
            dependent -> dependent.artifact().occurredAt,
            java.util.Comparator.nullsLast(java.util.Comparator.reverseOrder()))
        .thenComparing(dependent -> dependent.artifact().version);
  }

  /**
   * Every distinct {@code (ecosystem, name)} this platform has released, newest row first per
   * pair.
   *
   * <p>The listing the internal-libs page is built from. Distinct pairs of {@code mt_artifact}
   * rather than a union with the component table: a library nobody has released has nothing to say
   * about what it contains, and a component that is not itself an artifact of ours is somebody
   * else's package, which the dependency page already answers for.
   */
  @ActivateRequestContext
  public List<MtArtifact> newestArtifactPerName() {
    return DbRetry.inNewTx(
        "read the newest artifact per name",
        () -> {
          List<MtArtifact> all =
              MtArtifact.findAll(
                      Sort.by("ecosystem").and("name").and("occurredAt", Sort.Direction.Descending))
                  .list();
          List<MtArtifact> newest = new java.util.ArrayList<>();
          String previous = null;
          for (MtArtifact row : all) {
            String key = row.ecosystem + " " + row.name;
            if (!key.equals(previous)) {
              newest.add(row);
              previous = key;
            }
          }
          return List.copyOf(newest);
        });
  }

  /**
   * Every released version of ONE artifact, newest release first — what {@code
   * listArtifactVersions} answers (qits-2490).
   *
   * <p>One row per version by {@code uq_mt_artifact_identity}, and the read is the one {@code
   * idx_mt_artifact_name} exists for: {@code (ecosystem, name, occurred_at desc)}. The version breaks
   * a tie on {@code occurred_at} so two rows released in the same instant answer in one order.
   *
   * @param ecosystem the stored type — {@code maven}, {@code npm}, {@code docker} or {@code daemon}
   * @param name the artifact in {@code mt_pin}'s spelling
   */
  @ActivateRequestContext
  public List<MtArtifact> artifactVersions(String ecosystem, String name) {
    return DbRetry.inNewTx(
        "read every version of one artifact",
        () ->
            MtArtifact.find(
                    "ecosystem = ?1 and name = ?2",
                    Sort.by("occurredAt", Sort.Direction.Descending)
                        .and("version", Sort.Direction.Descending),
                    ecosystem,
                    name)
                .list());
  }

  /**
   * Every artifact one repository has released, newest first.
   *
   * <p>A pure delegate — the transaction is the one the overload below opens, and opening a second
   * around this call would be two boundaries for one read.
   */
  @ActivateRequestContext
  public List<MtArtifact> artifactsOfRepository(String repository) {
    return artifactsOfRepository(List.of(repository));
  }

  /**
   * The same listing for a repository under EVERY spelling its rows may carry.
   *
   * <p>{@code mt_artifact.repository} holds what the release announced, and until this deploy that
   * was qits-projects' row id rather than the name — so one repository's history is split across
   * two strings and a name-only read answers only the half written since. The caller supplies both
   * (see {@code ArtifactGraph}'s translation), and this stays a single indexed read.
   */
  @ActivateRequestContext
  public List<MtArtifact> artifactsOfRepository(List<String> spellings) {
    return memo(
        Arrays.asList("artifactsOfRepository", spellings == null ? null : List.copyOf(spellings)),
        () -> artifactsOfRepositoryRead(spellings),
        ArrayList::new);
  }

  private List<MtArtifact> artifactsOfRepositoryRead(List<String> spellings) {
    if (spellings == null || spellings.isEmpty()) {
      return List.of();
    }
    return DbRetry.inNewTx(
        "read the artifacts of one repository",
        () ->
            MtArtifact.find(
                    "repository in ?1",
                    Sort.by("ecosystem").and("name").and("occurredAt", Sort.Direction.Descending),
                    spellings)
                .list());
  }

  /**
   * What ONE REPOSITORY published at a named set of versions — every artifact of those releases.
   *
   * <p>The narrow read behind {@code ArtifactGraph.imagesReleasedWith}, and it is narrow on purpose:
   * the caller is the GC's pin source, which asks about the handful of versions somebody's manifest
   * currently pins rather than about a repository's whole history. {@link
   * #artifactsOfRepository(List)} would answer the same question by reading every release that
   * repository ever cut, once per repository, on every collection.
   *
   * <p>Both terms are {@code in} lists for the reason that overload spells out: the repository is
   * carried under every spelling its rows may hold, and the versions are the several a set of pins
   * named. Neither is ever empty here — an empty {@code in} answers nothing and costs a round trip
   * to find that out.
   */
  @ActivateRequestContext
  public List<MtArtifact> artifactsOfReleases(
      List<String> spellings, Collection<String> versions) {
    if (spellings == null || spellings.isEmpty() || versions == null || versions.isEmpty()) {
      return List.of();
    }
    return DbRetry.inNewTx(
        "read the artifacts of named releases of one repository",
        () ->
            MtArtifact.find(
                    "repository in ?1 and version in ?2",
                    Sort.by("ecosystem").and("name"),
                    spellings,
                    List.copyOf(versions))
                .list());
  }

  /**
   * EVERY released version of every artifact of one ecosystem whose name ends with {@code suffix} —
   * what {@code control/DeployedPacts} reads a provider's consumer pacts from.
   *
   * <p><b>Every version, not the newest per name</b>, which is what sets it apart from {@link
   * #newestArtifactPerName}: a pact is published only when it changes, so the version a deployed
   * consumer was built against is usually an older row than the newest.
   *
   * <p>The {@code like} is a narrowing and the {@code endsWith} the decision: {@code _} in a
   * suffix is a LIKE wildcard, and a looser match must never reach the caller.
   */
  @ActivateRequestContext
  public List<MtArtifact> artifactsNamedWithSuffix(Ecosystem ecosystem, String suffix) {
    if (suffix == null || suffix.isEmpty()) {
      return List.of();
    }
    return DbRetry.inNewTx(
        "read every version of the artifacts named *" + suffix,
        () ->
            MtArtifact.<MtArtifact>find(
                    "ecosystem = ?1 and name like ?2",
                    Sort.by("name").and("version"),
                    ecosystem.wireName(),
                    "%" + suffix)
                .stream()
                .filter(row -> row.name != null && row.name.endsWith(suffix))
                .toList());
  }

  /**
   * Every distinct name of one ecosystem's artifacts that contains {@code infix}, sorted — what
   * {@code control/DeployedPacts#providers} finds every provider with a pact row in (qits-3748).
   *
   * <p>As in {@link #artifactsNamedWithSuffix}, the {@code like} narrows and the {@code contains}
   * decides: {@code _} in an infix is a LIKE wildcard.
   */
  @ActivateRequestContext
  public List<String> artifactNamesContaining(Ecosystem ecosystem, String infix) {
    if (infix == null || infix.isEmpty()) {
      return List.of();
    }
    return DbRetry.inNewTx(
        "read the artifact names containing " + infix,
        () ->
            getEntityManager()
                .createQuery(
                    "select distinct a.name from MtArtifact a"
                        + " where a.ecosystem = ?1 and a.name like ?2 order by a.name",
                    String.class)
                .setParameter(1, ecosystem.wireName())
                .setParameter(2, "%" + infix + "%")
                .getResultList()
                .stream()
                .filter(name -> name != null && name.contains(infix))
                .toList());
  }

  /** Everything one artifact's document listed. */
  @ActivateRequestContext
  public List<MtArtifactComponent> components(UUID artifactId) {
    return DbRetry.inNewTx(
        "read the components of one artifact",
        () -> MtArtifactComponent.find("artifactId = ?1", Sort.by("name"), artifactId).list());
  }

  /** One artifact's adjacency, for walking "what pulled this in". */
  @ActivateRequestContext
  public List<MtArtifactEdge> edges(UUID artifactId) {
    return DbRetry.inNewTx(
        "read the edges of one artifact",
        () -> MtArtifactEdge.find("artifactId = ?1", artifactId).list());
  }

  /** One artifact row by its stored wire type — how a {@code daemon} row is looked up. */
  @ActivateRequestContext
  public Optional<MtArtifact> artifact(String type, String name, String version) {
    return DbRetry.inNewTx(
        "read one artifact by type and coordinate",
        () -> Optional.ofNullable(artifactRow(type, name, version)));
  }

  // --- the daily sbom check (V14) ----------------------------------------------------------------

  /**
   * Every row the SBOM check might count: one of the given types, from the {@code artifacts}
   * section (or from before sections existed), and not INGESTED. The pending grace and the presence
   * probe are the caller's — the first is a clock, the second a peer.
   *
   * <p><b>No cut-off, on purpose.</b> Every released version still in the store counts, however
   * old. What retires one is an INGESTED backfill — the check re-reads every MISSING and FAILED
   * row's document before it counts it — or the GC collecting it, which it does for every type
   * once nothing on any main branch still pins the version.
   */
  @ActivateRequestContext
  public List<MtArtifact> sbomCheckCandidates(Collection<String> types) {
    if (types == null || types.isEmpty()) {
      return List.of();
    }
    return DbRetry.inNewTx(
        "read the artifacts the sbom check may count",
        () ->
            MtArtifact.find(
                    "ecosystem in ?1 and (section is null or section = ?2) and sbomStatus in ?3",
                    Sort.by("ecosystem").and("name").and("occurredAt"),
                    List.copyOf(types),
                    "artifacts",
                    List.of(
                        SbomStatus.MISSING.name(),
                        SbomStatus.FAILED.name(),
                        SbomStatus.PENDING.name()))
                .list());
  }

  /**
   * Writes a project resolved from the catalog onto a row that carries none — once, and never over
   * a project the release itself named.
   */
  @ActivateRequestContext
  public void setArtifactProject(UUID artifactId, String projectId) {
    DbRetry.runInNewTx(
        "resolve the project of artifact " + artifactId,
        () -> {
          MtArtifact row = MtArtifact.findById(artifactId);
          if (row != null && row.projectId == null) {
            row.projectId = projectId;
            getEntityManager().flush();
          }
        });
  }

  /** Keeps one held latest adoption answer, replacing the one kept for that project. */
  @ActivateRequestContext
  public void keepLatestAdoption(String project, String answer, Instant computedAt) {
    DbRetry.runInNewTx(
        "keep the latest adoption of " + project,
        () -> {
          MtLatestAdoption row = MtLatestAdoption.findById(project);
          if (row == null) {
            row = new MtLatestAdoption();
            row.project = project;
            row.answer = answer;
            row.computedAt = computedAt;
            row.persist();
          } else {
            row.answer = answer;
            row.computedAt = computedAt;
          }
          getEntityManager().flush();
        });
  }

  /** Every kept latest adoption answer. */
  @ActivateRequestContext
  public List<MtLatestAdoption> keptLatestAdoptions() {
    return DbRetry.inNewTx(
        "read the kept latest adoptions", () -> MtLatestAdoption.<MtLatestAdoption>listAll());
  }

  /** Stores one check run and its report. */
  @ActivateRequestContext
  public void recordSbomCheckRun(UUID id, Instant ranAt, boolean filed, String report) {
    DbRetry.runInNewTx(
        "record an sbom check run",
        () -> {
          MtSbomCheckRun row = new MtSbomCheckRun();
          row.id = id;
          row.ranAt = ranAt;
          row.filed = filed;
          row.report = report;
          row.persist();
          getEntityManager().flush();
        });
  }

  /** The newest check run, if any has run. */
  @ActivateRequestContext
  public Optional<MtSbomCheckRun> latestSbomCheckRun() {
    return DbRetry.inNewTx(
        "read the newest sbom check run",
        () ->
            MtSbomCheckRun.<MtSbomCheckRun>findAll(Sort.by("ranAt", Sort.Direction.Descending))
                .firstResultOptional());
  }

  /** The current ticket row of one {@code (project, ecosystem, name)}, open or closed. */
  @ActivateRequestContext
  public Optional<MtSbomTicket> sbomTicket(String projectId, String ecosystem, String name) {
    return DbRetry.inNewTx(
        "read the sbom ticket of " + name,
        () ->
            MtSbomTicket.<MtSbomTicket>find(
                    "projectId = ?1 and ecosystem = ?2 and name = ?3", projectId, ecosystem, name)
                .firstResultOptional());
  }

  /** Every ticket row the check has not finished with. */
  @ActivateRequestContext
  public List<MtSbomTicket> openSbomTickets() {
    return DbRetry.inNewTx(
        "read the open sbom tickets",
        () ->
            MtSbomTicket.<MtSbomTicket>find(
                    "closedAt is null", Sort.by("projectId").and("ecosystem").and("name"))
                .list());
  }

  /** The versions reported on one ticket row, oldest report first. */
  @ActivateRequestContext
  public List<MtSbomTicketVersion> sbomTicketVersions(UUID ticketRow) {
    return DbRetry.inNewTx(
        "read the versions of one sbom ticket",
        () ->
            MtSbomTicketVersion.<MtSbomTicketVersion>find(
                    "ticketRow = ?1", Sort.by("reportedAt").and("version"), ticketRow)
                .list());
  }

  /**
   * The ticket a group is now reported on: a new row, or the existing one REPLACED — new ticket id
   * and slug, reopened, and its versions deleted, since they were reported on a ticket that is not
   * this one. One transaction, so the unique key never names a ticket half-swapped.
   *
   * @return the row's id
   */
  @ActivateRequestContext
  public UUID openSbomTicket(
      String projectId,
      String ecosystem,
      String name,
      UUID ticketId,
      String ticketSlug,
      Instant now) {
    return DbRetry.inNewTx(
        "open the sbom ticket of " + name,
        () -> {
          MtSbomTicket row =
              MtSbomTicket.<MtSbomTicket>find(
                      "projectId = ?1 and ecosystem = ?2 and name = ?3",
                      projectId,
                      ecosystem,
                      name)
                  .firstResult();
          if (row == null) {
            row = new MtSbomTicket();
            row.id = Ids.newId();
            row.projectId = projectId;
            row.ecosystem = ecosystem;
            row.name = name;
            row.ticketId = ticketId;
            row.ticketSlug = ticketSlug;
            row.openedAt = now;
            row.persist();
          } else {
            MtSbomTicketVersion.delete("ticketRow", row.id);
            row.ticketId = ticketId;
            row.ticketSlug = ticketSlug;
            row.openedAt = now;
            row.closedAt = null;
          }
          getEntityManager().flush();
          return row.id;
        });
  }

  /** Records that one version was reported on a ticket row. A second record of it is a no-op. */
  @ActivateRequestContext
  public void recordSbomTicketVersion(UUID ticketRow, String version, String reason, Instant now) {
    DbRetry.runInNewTx(
        "record a version on an sbom ticket",
        () -> {
          if (MtSbomTicketVersion.findById(new MtSbomTicketVersion.Key(ticketRow, version))
              != null) {
            return;
          }
          MtSbomTicketVersion row = new MtSbomTicketVersion();
          row.ticketRow = ticketRow;
          row.version = version;
          row.reason = reason;
          row.reportedAt = now;
          row.persist();
          getEntityManager().flush();
        });
  }

  /** The check is done with this ticket row. */
  @ActivateRequestContext
  public void closeSbomTicket(UUID ticketRow, Instant now) {
    DbRetry.runInNewTx(
        "close an sbom ticket row",
        () -> {
          MtSbomTicket row = MtSbomTicket.findById(ticketRow);
          if (row != null) {
            row.closedAt = now;
            getEntityManager().flush();
          }
        });
  }

  // --- the release ledger -----------------------------------------------------------------------

  /**
   * One dependency a released tree declared, on its way into {@code mt_release_pin}.
   *
   * @param version a version for the three registry ecosystems, and a COMMIT SHA for a gitlink
   */
  public record ReleasePin(Ecosystem ecosystem, String name, String version) {}

  /**
   * One release and one thing its tree declared — the release-pin half of an adoption's evidence.
   *
   * @param release the consumer's own release, which is what an adoption is REPORTED as
   * @param pin what that release's tree pinned the coordinate at, which is what PROVES it
   */
  public record ReleaseCarrier(MtRelease release, MtReleasePin pin) {}

  /**
   * <b>ONE RELEASE AND EVERYTHING ITS TREE DECLARED, replaced in ONE transaction.</b>
   *
   * <p><b>Wholesale, for {@link #replaceGraph}'s reason and then one more.</b> A tag is immutable,
   * so a second reading of one is a correction of the first and never a second fact; merging would
   * leave pins from a parse this build has since changed. And a transaction that committed the
   * delete and failed the insert would leave a release that declared nothing, which reads exactly
   * like a repository that pins nothing.
   *
   * <p><b>Idempotent by construction, which is what both writers need.</b> The bus redelivers a
   * frame whenever a claim rolls back and the backfill re-runs on every boot; the row is found by
   * {@code (repository, version)} and rewritten in place, so N attempts converge on one answer.
   * {@code sha} and {@code occurred_at} are replaced too — a re-record is a better reading, not an
   * older one.
   *
   * @return the row's id, whether it was created here or was already there
   */
  @ActivateRequestContext
  public UUID recordRelease(
      String repository,
      String version,
      String sha,
      Instant occurredAt,
      List<ReleasePin> pins) {
    try {
      return recordReleaseWrite(repository, version, sha, occurredAt, pins);
    } finally {
      adoptionInputsChanged();
    }
  }

  private UUID recordReleaseWrite(
      String repository,
      String version,
      String sha,
      Instant occurredAt,
      List<ReleasePin> pins) {
    return DbRetry.inNewTx(
        "record the release " + repository + " " + version,
        () -> {
          MtRelease row =
              MtRelease.find("repository = ?1 and version = ?2", repository, version).firstResult();
          boolean fresh = row == null;
          if (fresh) {
            row = new MtRelease();
            row.id = Ids.newId();
            row.repository = repository;
            row.version = version;
          }
          // EVERY FIELD BEFORE THE PERSIST — the rock replaceInventory names: the delete below
          // makes Hibernate flush, and a row whose not-null columns are still unset fails the flush
          // rather than the insert, naming a column nobody was writing at the time.
          row.sha = sha;
          row.occurredAt = occurredAt;
          if (fresh) {
            row.persist();
          }
          MtReleasePin.delete("releaseId", row.id);
          for (ReleasePin pin : pins) {
            if (pin.ecosystem() == null || pin.name() == null || pin.name().isBlank()) {
              continue;
            }
            MtReleasePin stored = new MtReleasePin();
            stored.id = Ids.newId();
            stored.releaseId = row.id;
            stored.ecosystem = pin.ecosystem().wireName();
            stored.name = pin.name();
            stored.version = pin.version();
            stored.persist();
          }
          getEntityManager().flush();
          return row.id;
        });
  }

  /**
   * The newest release of every repository in the ledger, by {@code occurredAt}, in one read
   * (qits-3653). Two releases of one repository at the same moment both come back; the caller
   * picks one.
   */
  @ActivateRequestContext
  public List<MtRelease> newestReleasePerRepository() {
    return DbRetry.inNewTx(
        "read the newest release of every repository",
        () ->
            MtRelease.<MtRelease>find(
                    "from MtRelease r where r.occurredAt = (select max(o.occurredAt)"
                        + " from MtRelease o where o.repository = r.repository)"
                        + " order by r.repository, r.version")
                .list());
  }

  /** Whether the ledger already holds this exact release. The backfill's "is there work here". */
  @ActivateRequestContext
  public boolean releaseRecorded(String repository, String version) {
    if (repository == null || version == null) {
      return false;
    }
    return DbRetry.inNewTx(
        "check whether one release is in the ledger",
        () -> MtRelease.count("repository = ?1 and version = ?2", repository, version) > 0);
  }

  /**
   * Every release of one repository, oldest first.
   *
   * <p>The read that resolves a GITLINK pin: an embedder pins a submodule at a COMMIT, so "which
   * release of the frontend is this service carrying" is this listing matched on {@code sha}
   * through {@code latest/GitlinkSha.same}. One indexed read per gitlink hop.
   */
  @ActivateRequestContext
  public List<MtRelease> releasesOf(String repository) {
    return memo(
        Arrays.asList("releasesOf", repository), () -> releasesOfRead(repository), ArrayList::new);
  }

  private List<MtRelease> releasesOfRead(String repository) {
    if (repository == null || repository.isBlank()) {
      return List.of();
    }
    return DbRetry.inNewTx(
        "read the releases of one repository",
        () -> MtRelease.find("repository = ?1", Sort.by("occurredAt"), repository).list());
  }

  /**
   * <b>WHICH RELEASES DECLARED THIS COORDINATE</b> — the release-pin evidence, beside {@link
   * #dependents} SBOM one.
   *
   * <p><b>Read in two steps rather than as one join, and the parallel with {@code dependents} is
   * exact.</b> {@code mt_release_pin.release_id} is a plain uuid rather than a mapped association —
   * the flat shape this schema takes everywhere outside V3's graph — so a join would have to be
   * native SQL. The {@code (ecosystem, name)} index answers the first read and the releases by id
   * answer the second, both inside the one transaction because the second is keyed by what the
   * first said.
   *
   * <p><b>Every release, never a newest-per-repository fold.</b> {@code dependents} offers that
   * choice because its default view is a page's; here the question is always "when did they FIRST
   * declare it", and a fold to the newest buries precisely that.
   */
  @ActivateRequestContext
  public List<ReleaseCarrier> releasePinCarriers(Ecosystem ecosystem, String name) {
    return memo(
        Arrays.asList("releasePinCarriers", ecosystem, name),
        () -> releasePinCarriersRead(ecosystem, name),
        ArrayList::new);
  }

  private List<ReleaseCarrier> releasePinCarriersRead(Ecosystem ecosystem, String name) {
    if (ecosystem == null || name == null || name.isBlank()) {
      return List.of();
    }
    return DbRetry.inNewTx(
        "read the releases declaring " + name,
        () -> {
          List<MtReleasePin> pins =
              MtReleasePin.<MtReleasePin>find(
                      "ecosystem = ?1 and name = ?2", ecosystem.wireName(), name)
                  .list();
          if (pins.isEmpty()) {
            return List.<ReleaseCarrier>of();
          }
          List<UUID> releaseIds = pins.stream().map(pin -> pin.releaseId).distinct().toList();
          Map<UUID, MtRelease> releases = new LinkedHashMap<>();
          for (MtRelease row : MtRelease.<MtRelease>find("id in ?1", releaseIds).list()) {
            releases.put(row.id, row);
          }
          List<ReleaseCarrier> found = new java.util.ArrayList<>();
          for (MtReleasePin pin : pins) {
            MtRelease release = releases.get(pin.releaseId);
            if (release != null) {
              found.add(new ReleaseCarrier(release, pin));
            }
          }
          return List.copyOf(found);
        });
  }

  // --- the GC's keep-set beyond the last scan (V24, qits-1172) ---------------------------------

  /**
   * One pin main declared, in the shape {@code GET /pins} serves it.
   *
   * @param via provenance, null for a pin a manifest wrote out
   * @param kind INTERNAL, or EXTERNAL for a docker pin {@code GET /pins/images} serves (V33)
   */
  public record MainPin(
      String ecosystem,
      String name,
      String version,
      String manifestPath,
      String via,
      PinKind kind) {}

  /**
   * Replaces what one repository's MAIN declared. Only a main scan calls this: a release scan reads
   * a tag, and a tag is kept through the ledger until it is on main.
   */
  @ActivateRequestContext
  public void replaceMainPins(String repository, String sha, List<MainPin> pins) {
    DbRetry.runInNewTx(
        "replace the main pins of " + repository,
        () -> {
          MtMainPin.delete("repository", repository);
          for (MainPin pin : pins) {
            if (pin.version() == null || pin.version().isBlank()) {
              continue;
            }
            MtMainPin stored = new MtMainPin();
            stored.id = Ids.newId();
            stored.repository = repository;
            stored.sha = sha;
            stored.ecosystem = pin.ecosystem();
            stored.name = pin.name();
            stored.version = pin.version();
            stored.manifestPath = pin.manifestPath() == null ? "" : pin.manifestPath();
            stored.via = pin.via();
            stored.kind = (pin.kind() == null ? PinKind.INTERNAL : pin.kind()).name();
            stored.persist();
          }
          getEntityManager().flush();
        });
  }

  /** Every pin any repository's main declared at its last main scan. */
  @ActivateRequestContext
  public List<MtMainPin> allMainPins() {
    return DbRetry.inNewTx(
        "read every main pin",
        () -> MtMainPin.findAll(Sort.by("repository").and("name")).list());
  }

  /** The releases of one repository whose commit is not known to be on main yet. */
  @ActivateRequestContext
  public List<MtRelease> releasesNotOnMain(String repository) {
    return DbRetry.inNewTx(
        "read the releases of " + repository + " not on main",
        () ->
            MtRelease.<MtRelease>find(
                    "repository = ?1 and onMain = false", Sort.by("occurredAt"), repository)
                .list());
  }

  /** Marks releases as on main. Never undone: a commit on main stays on main. */
  @ActivateRequestContext
  public void markReleasesOnMain(Collection<UUID> ids) {
    if (ids == null || ids.isEmpty()) {
      return;
    }
    List<UUID> list = List.copyOf(ids);
    DbRetry.runInNewTx(
        "mark releases as on main",
        () -> {
          MtRelease.update("onMain = true where id in ?1", list);
          getEntityManager().flush();
        });
  }

  /**
   * The releases whose declared pins the GC keeps beyond the last scan: every release not on main
   * yet, and every release at one of {@code versions} (what serves, and what a rollback restores).
   */
  @ActivateRequestContext
  public List<MtRelease> keptReleases(Collection<String> versions) {
    List<String> wanted = versions == null ? List.of() : List.copyOf(versions);
    return DbRetry.inNewTx(
        "read the releases the GC keeps",
        () ->
            wanted.isEmpty()
                ? MtRelease.<MtRelease>find("onMain = false", Sort.by("repository")).list()
                : MtRelease.<MtRelease>find(
                        "onMain = false or version in ?1", Sort.by("repository"), wanted)
                    .list());
  }

  /** Every pin the ledger holds for these releases. */
  @ActivateRequestContext
  public List<MtReleasePin> releasePins(Collection<UUID> releaseIds) {
    if (releaseIds == null || releaseIds.isEmpty()) {
      return List.of();
    }
    List<UUID> ids = List.copyOf(releaseIds);
    return DbRetry.inNewTx(
        "read the pins of releases", () -> MtReleasePin.<MtReleasePin>find("releaseId in ?1", ids).list());
  }

  // --- release requests this service remembers (V21, qits-1133) --------------------------------

  /** What this service remembers about one release request, if anything. */
  @ActivateRequestContext
  public Optional<MtReleaseRequest> releaseRequest(String requestId) {
    if (requestId == null || requestId.isBlank()) {
      return Optional.empty();
    }
    return DbRetry.inNewTx(
        "read what is remembered about release request " + requestId,
        () -> Optional.ofNullable((MtReleaseRequest) MtReleaseRequest.findById(requestId)));
  }

  /** Whether this service opened that request itself — a group bump's ask or the upstream hook's. */
  @ActivateRequestContext
  public boolean openedByMaintenance(String requestId) {
    return releaseRequest(requestId).map(row -> row.opened).orElse(false);
  }

  /**
   * Records that this service opened a request. Idempotent: the release ask converges onto the
   * request a branch already participates in, so the same id may come back twice.
   *
   * @param changes the pending set an UPSTREAM request was opened for, or null
   */
  @ActivateRequestContext
  public void recordOpenedRequest(
      String requestId,
      String repository,
      String branch,
      String purpose,
      List<?> changes,
      Instant now) {
    if (requestId == null || requestId.isBlank()) {
      return;
    }
    DbRetry.runInNewTx(
        "record that release request " + requestId + " was opened here",
        () -> {
          MtReleaseRequest row = MtReleaseRequest.findById(requestId);
          boolean fresh = row == null;
          if (fresh) {
            row = new MtReleaseRequest();
            row.requestId = requestId;
            row.repository = repository;
            row.openedAt = now;
          }
          if (!row.opened) {
            row.openedAt = now;
          }
          row.opened = true;
          row.purpose = purpose;
          row.branch = branch;
          if (changes != null) {
            row.changes = writeJson(changes);
          }
          row.updatedAt = now;
          if (fresh) {
            row.persist();
          }
          getEntityManager().flush();
        });
  }

  /** The newest request this service opened for one repository for one purpose. */
  @ActivateRequestContext
  public Optional<MtReleaseRequest> newestOpenedRequest(String repository, String purpose) {
    return DbRetry.inNewTx(
        "read the newest " + purpose + " request of " + repository,
        () ->
            MtReleaseRequest.<MtReleaseRequest>find(
                    "repository = ?1 and opened = true and purpose = ?2",
                    Sort.by("openedAt").descending(),
                    repository,
                    purpose)
                .firstResultOptional());
  }

  /** How many upstream-driven restarts a request has had since its last QA verdict. */
  @ActivateRequestContext
  public int upstreamRestarts(String requestId) {
    return releaseRequest(requestId).map(row -> row.upstreamRestarts).orElse(0);
  }

  /** One more upstream-driven restart of a request's pre-run. */
  @ActivateRequestContext
  public void recordUpstreamRestart(String requestId, String repository, Instant now) {
    DbRetry.runInNewTx(
        "count an upstream restart of release request " + requestId,
        () -> {
          MtReleaseRequest row = MtReleaseRequest.findById(requestId);
          boolean fresh = row == null;
          if (fresh) {
            row = new MtReleaseRequest();
            row.requestId = requestId;
            row.repository = repository;
          }
          row.upstreamRestarts = row.upstreamRestarts + 1;
          row.upstreamRestartedAt = now;
          row.updatedAt = now;
          if (fresh) {
            row.persist();
          }
          getEntityManager().flush();
        });
  }

  /** A request had a QA verdict: the starvation guard starts counting again from zero. */
  @ActivateRequestContext
  public void resetUpstreamRestarts(String requestId, Instant now) {
    DbRetry.runInNewTx(
        "reset the upstream restarts of release request " + requestId,
        () -> {
          MtReleaseRequest row = MtReleaseRequest.findById(requestId);
          if (row == null || row.upstreamRestarts == 0) {
            return;
          }
          row.upstreamRestarts = 0;
          row.updatedAt = now;
          getEntityManager().flush();
        });
  }

  /** This service withdrew a request it had opened. */
  @ActivateRequestContext
  public void requestWithdrawn(String requestId, String reason, Instant now) {
    DbRetry.runInNewTx(
        "record the withdrawal of release request " + requestId,
        () -> {
          MtReleaseRequest row = MtReleaseRequest.findById(requestId);
          if (row == null) {
            return;
          }
          row.withdrawnAt = now;
          row.withdrawnReason = reason;
          row.updatedAt = now;
          getEntityManager().flush();
        });
  }

  // --- json ---------------------------------------------------------------------------------
  //
  // THE THREE BELOW ARE THE ONLY METHODS HERE THAT OWN NO TRANSACTION, and they are static column
  // codecs rather than store methods: they touch no datasource, so there is nothing for them to
  // enlist. Everything that does reach the database is wrapped, without exception.

  /** A list into the text column that holds it. Two columns are json and neither is queried by. */
  static String writeJson(Object value) {
    try {
      return JSON.writeValueAsString(value == null ? List.of() : value);
    } catch (Exception e) {
      throw new IllegalStateException("could not write a json column", e);
    }
  }

  /** A json array column back as a list of strings, empty when it does not read. */
  public static List<String> readStrings(String json) {
    if (json == null || json.isBlank()) {
      return List.of();
    }
    try {
      return List.of(JSON.readValue(json, String[].class));
    } catch (Exception e) {
      return List.of();
    }
  }

  /** A json array column back as a list of maps — the stored bump changes. */
  public static List<Map<String, Object>> readObjects(String json) {
    if (json == null || json.isBlank()) {
      return List.of();
    }
    try {
      @SuppressWarnings("unchecked")
      List<Map<String, Object>> read = JSON.readValue(json, List.class);
      return read == null ? List.of() : read;
    } catch (Exception e) {
      return List.of();
    }
  }
}

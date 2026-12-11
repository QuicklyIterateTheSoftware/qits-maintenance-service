package eu.wohlben.qits.maintenance.control;

import eu.wohlben.qits.bootstrap.graph.Ecosystem;
import eu.wohlben.qits.maintenance.adoption.ReleaseLedger;
import eu.wohlben.qits.maintenance.adoption.ReleaseLedgerHeal;
import eu.wohlben.qits.maintenance.dto.BumpDto;
import eu.wohlben.qits.maintenance.dto.DependencyDto;
import eu.wohlben.qits.maintenance.dto.FailureDto;
import eu.wohlben.qits.maintenance.dto.GroupDto;
import eu.wohlben.qits.maintenance.dto.ImagePinDto;
import eu.wohlben.qits.maintenance.dto.PinDto;
import eu.wohlben.qits.maintenance.dto.PinSourceDto;
import eu.wohlben.qits.maintenance.dto.RepositoryDetailDto;
import eu.wohlben.qits.maintenance.dto.RepositoryDto;
import eu.wohlben.qits.maintenance.dto.ScanDto;
import eu.wohlben.qits.maintenance.entity.MtBranch;
import eu.wohlben.qits.maintenance.entity.MtBump;
import eu.wohlben.qits.maintenance.entity.MtGitlinkPin;
import eu.wohlben.qits.maintenance.entity.MtGroup;
import eu.wohlben.qits.maintenance.entity.MtLatest;
import eu.wohlben.qits.maintenance.entity.MtMainPin;
import eu.wohlben.qits.maintenance.entity.MtPin;
import eu.wohlben.qits.maintenance.entity.MtRelease;
import eu.wohlben.qits.maintenance.entity.MtReleasePin;
import eu.wohlben.qits.maintenance.entity.MtRepository;
import eu.wohlben.qits.maintenance.entity.MtScan;
import eu.wohlben.qits.maintenance.error.EmptyImageKeepSetException;
import eu.wohlben.qits.maintenance.error.EmptyInventoryException;
import eu.wohlben.qits.maintenance.error.NoSuchBumpException;
import eu.wohlben.qits.maintenance.error.NoSuchRepositoryException;
import eu.wohlben.qits.maintenance.error.NoSuchScanException;
import eu.wohlben.qits.maintenance.error.UnrecordedDeploymentException;
import eu.wohlben.qits.maintenance.latest.GitlinkSha;
import eu.wohlben.qits.maintenance.manifest.Globs;
import eu.wohlben.qits.maintenance.model.BranchState;
import eu.wohlben.qits.maintenance.model.BumpMode;
import eu.wohlben.qits.maintenance.model.PinKind;
import eu.wohlben.qits.maintenance.model.RepositoryStatus;
import eu.wohlben.qits.maintenance.pending.Change;
import eu.wohlben.qits.maintenance.pending.PactAdoptions;
import eu.wohlben.qits.maintenance.pending.PendingChanges;
import eu.wohlben.qits.maintenance.persistence.MaintenanceStore;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.jboss.logging.Logger;

/**
 * The read side: the inventory and the bump log, in the shapes the API serves.
 *
 * <p>It sits in the domain jar because the shapes are the context's, not the web layer's —
 * {@code service}'s controllers do routing, roles and status codes and nothing else.
 *
 * <p><b>Pending is computed here on every read</b>, from the pins, the latest rows and the groups.
 * Three tables and no cache: a stored count would go stale the moment either half moved, and the
 * two halves move on different schedules by design.
 */
@ApplicationScoped
public class Inventory {

  private static final Logger LOG = Logger.getLogger(Inventory.class);

  @Inject MaintenanceStore store;

  /** The other half of the dependency picture — what the releases CONTAIN. See {@link ArtifactGraph}. */
  @Inject ArtifactGraph graph;

  /** The images a maven or npm pin names through the release that stamped them both. */
  @Inject CarriedImages carried;

  @Inject CarriedDaemons carriedDaemons;

  /** What serves and what a rollback restores — releases whose pins the GC keeps (qits-1172). */
  @Inject DeployedVersions deployed;

  /** Records, in the background, the deployed releases the ledger lacks — see requireRecorded. */
  @Inject ReleaseLedgerHeal heal;

  /** The pact jar each deployed, rollback or carried consumer version was built against (qits-3748). */
  @Inject DeployedPacts deployedPacts;

  /** Every repository, with its groups and what each has pending. */
  public List<RepositoryDto> repositories() {
    Map<String, MtLatest> latest = PendingChanges.index(store.allLatest());
    Map<String, List<String>> pactConsumers =
        PactAdoptions.consumersByProvider(store.pactEdges());
    List<RepositoryDto> listing = new ArrayList<>();
    for (MtRepository row : store.repositories()) {
      List<MtPin> pins = store.pins(row.name);
      List<MtGroup> groups = store.groups(row.name);
      // An owed pact adoption counts as pending (qits-1952); it is no pin, so it is not listed as one.
      List<GroupDto> groupDtos =
          groups(
              row.name,
              PactAdoptions.withAdoptions(
                  row.name, pins, pactConsumers.getOrDefault(row.name, List.of())),
              latest,
              groups);
      listing.add(
          new RepositoryDto(
              row.name,
              row.project,
              // Verbatim, unparsed. See MtRepository.archetype: the vocabulary is qits-projects'
              // and a word this service has not heard of is still the honest answer to "what is
              // this".
              row.archetype,
              row.lastScanAt,
              row.headSha,
              row.status,
              row.message,
              groupDtos.stream().mapToInt(GroupDto::pending).sum(),
              groupDtos));
    }
    return List.copyOf(listing);
  }

  /**
   * One repository with every pin it holds, and what its releases contain that no pin names.
   *
   * <p><b>Two lists, two facts, one join key.</b> {@code pins} is read from manifests and every row
   * has a line a bump can edit; {@code transitives} is read from the bills of materials of the
   * artifacts this repository RELEASED, and no line anywhere names one. They meet on
   * {@code (ecosystem, name)} — which is what removes a pin from the transitive list — and they are
   * never merged into one array.
   */
  public RepositoryDetailDto repository(String name) {
    MtRepository row = store.repository(name).orElseThrow(() -> new NoSuchRepositoryException(name));
    Map<String, MtLatest> latest = PendingChanges.index(store.allLatest());
    List<MtPin> pins = store.pins(name);
    List<MtGroup> groups = store.groups(name);
    List<GroupDto> groupDtos =
        groups(
            name,
            PactAdoptions.withAdoptions(name, pins, store.pactConsumers(name)),
            latest,
            groups);
    List<PinDto> pinDtos = new ArrayList<>();
    for (MtPin pin : pins) {
      pinDtos.add(pin(pin, latest, groups));
    }
    return new RepositoryDetailDto(
        row.name,
        row.project,
        row.archetype,
        row.lastScanAt,
        row.headSha,
        row.status,
        row.message,
        groupDtos.stream().mapToInt(GroupDto::pending).sum(),
        groupDtos,
        List.copyOf(pinDtos),
        graph.transitives(name, pins));
  }

  /**
   * Every dependency whose name matches the glob, with everyone who pins it.
   *
   * <p>A blank glob is every dependency: the page it serves is a searchable list, and an empty box
   * should show the list rather than nothing.
   *
   * <p><b>The kind filter is SERVER-SIDE and that is not an optimisation.</b> The two halves are two
   * pages — the platform's own releases and everybody else's — and they are the same split every
   * default group, every branch and both scan schedules already make. A client filtering an
   * unfiltered list would be a fourth place the same rule is spelled, and the first to disagree.
   *
   * @param kind INTERNAL or EXTERNAL, or null for both. A pin whose kind is neither — REACTOR,
   *     UNRESOLVED — is excluded by any filter and included by none, because it is not a half of
   *     that split at all.
   */
  public List<DependencyDto> dependencies(String glob, PinKind kind) {
    String pattern = glob == null || glob.isBlank() ? "*" : glob.trim();
    Map<String, MtLatest> latest = PendingChanges.index(store.allLatest());
    Map<String, List<MtPin>> byDependency = new LinkedHashMap<>();
    for (MtPin pin : store.allPins()) {
      if (!Globs.matches(pattern, pin.name)) {
        continue;
      }
      if (kind != null && PendingChanges.kindOf(pin) != kind) {
        continue;
      }
      byDependency
          .computeIfAbsent(PendingChanges.key(pin.ecosystem, pin.name), key -> new ArrayList<>())
          .add(pin);
    }
    List<DependencyDto> listing = new ArrayList<>();
    for (Map.Entry<String, List<MtPin>> entry : byDependency.entrySet()) {
      MtPin first = entry.getValue().get(0);
      MtLatest row = latest.get(entry.getKey());
      List<DependencyDto.DependencyPinDto> pins = new ArrayList<>();
      for (MtPin pin : entry.getValue()) {
        pins.add(
            new DependencyDto.DependencyPinDto(
                pin.repository,
                pin.version,
                pin.manifestPath,
                PendingChanges.newerVersion(pin, latest).isPresent()));
      }
      listing.add(
          new DependencyDto(
              first.ecosystem,
              first.name,
              row == null ? null : row.latest,
              row == null ? null : row.checkedAt,
              row == null ? null : row.error,
              List.copyOf(pins)));
    }
    return List.copyOf(listing);
  }

  /**
   * <b>THE KEEP-SET THE ARTIFACT GC READS.</b> Every internal registry artifact any catalogued
   * repository's main branch still references, with the freshness of the inventory that says so.
   *
   * <p>qits-artifacts collects the registry against a handful of PIN SOURCES read once per run, and
   * this is the third: what the running services deploy, what the images name, and — here — what the
   * manifests pin. A version this answer carries is one a build would resolve tomorrow, so a
   * collection that dropped it would break a repository nobody has touched. The store already holds
   * exactly that fact, refreshed wholesale per repository on every main push and again nightly;
   * nothing is computed here beyond the filter and the order.
   *
   * <p><b>An empty inventory REFUSES rather than answering an empty keep-set</b>, and that is the
   * whole reason this method has a throw in it. The consumer is fail-closed — an unanswered or
   * unreadable source deletes nothing that run — while a successful answer is authoritative. So a
   * store that has never been filled must not say "nothing is referenced", because the sentence the
   * consumer would read is "every internal library on the platform is unreferenced". See
   * {@link EmptyInventoryException}, which also says why an UNREACHABLE repository is a different
   * case: it keeps the pins its last good scan read, so the keep-set is stale rather than absent,
   * and {@code lastScanAt} and {@code status} travel with the answer for the consumer to judge.
   *
   * <p><b>Two filters, and neither of them is a new rule.</b> The KIND is the one the scan already
   * stored on the row — {@link PendingChanges#kindOf(MtPin)}, so INTERNAL means here exactly what it
   * means on the repository page and in a bump's grouping. The ECOSYSTEM excludes GITLINK, which is
   * internal by construction and is the one ecosystem whose version is a commit sha rather than a
   * registry coordinate: a garbage collector handed one would look for an artifact of that name at
   * that version and find nothing. An ecosystem word this build does not know is excluded for the
   * same reason — there is no registry it names.
   *
   * <p><b>The rows are served as stored: no dedupe, no folding.</b> Five repositories pinning one
   * library are five rows, each naming its repository and its manifest path, because the consumer
   * folds and the fold it wants is its own. And the ORDER is total — ecosystem, name, version,
   * repository, manifest — so two reads over an unchanged store answer identically and a diff
   * between two runs is a change in the platform rather than in a query plan.
   *
   * <p><b>A gitlink's CONTENTS are served, though the gitlink itself is not.</b> A service builds
   * its frontend out of a submodule at the commit the gitlink records, so the INTERNAL npm pins of
   * that submodule's lock AT THAT COMMIT are versions the service's build installs — and the
   * frontend's own rows say only what the frontend's main pins. The scan resolves them and stores
   * them beside the repository's own pins ({@code scan/GitlinkNpmPins}); they are served here as
   * {@code npm} rows naming the CARRYING repository, with a {@code via} of {@code
   * gitlink:<path>@<sha>}.
   *
   * <p><b>The one thing this computes is {@link CarriedImages} and {@link CarriedDaemons}, and it is
   * the same fact in the store it will actually be fetched from.</b> Container image versions and
   * the qits CLI's version are pom pins now — a maven coordinate whose own version IS the image tag,
   * or the daemon binary's store coordinate — so a repository pinning one references something it
   * never spells out, and a keep-set of literal manifest lines would leave that image or that binary
   * held by retention alone for as long as the bump sits on main unreleased. The derived rows are
   * {@code docker} and {@code daemon} rows carrying a {@code via}; everything else about them, the
   * order included, is what a stored row gets.
   */
  public PinSourceDto pins() {
    List<MtRepository> rows = store.repositories();
    if (rows.isEmpty()) {
      throw new EmptyInventoryException();
    }
    List<PinSourceDto.RepositoryStateDto> repositories = new ArrayList<>();
    for (MtRepository row : rows) {
      repositories.add(
          new PinSourceDto.RepositoryStateDto(row.name, row.status, row.lastScanAt, row.headSha));
    }
    // Read once, filtered here rather than in a query: the whole set is small, and the kind is the
    // stored word this class reads through PendingChanges everywhere else.
    List<PinSourceDto.ArtifactPinDto> pins = new ArrayList<>();
    for (MtPin pin : store.allPins()) {
      if (PendingChanges.kindOf(pin) != PinKind.INTERNAL) {
        continue;
      }
      Optional<Ecosystem> ecosystem = Ecosystem.of(pin.ecosystem);
      if (ecosystem.isEmpty() || ecosystem.get() == Ecosystem.GITLINK) {
        continue;
      }
      pins.add(
          // The column is already the wire name — `replaceInventory` writes `Ecosystem.wireName()`
          // and the lookup above proved it is one this build knows — so it is served as stored.
          new PinSourceDto.ArtifactPinDto(
              pin.ecosystem, pin.name, pin.version, pin.repository, pin.manifestPath, null));
    }
    // …the npm pins each repository's gitlinks reach: the submodule's lock at the gitlinked
    // commit, which is what that repository's build installs. Resolved and stored by the scan (see
    // scan/GitlinkNpmPins), so this is a read like the one above. Already INTERNAL by the same rule.
    for (MtGitlinkPin pin : store.allGitlinkPins()) {
      pins.add(
          new PinSourceDto.ArtifactPinDto(
              pin.ecosystem,
              pin.name,
              pin.version,
              pin.repository,
              pin.manifestPath,
              gitlinkVia(pin.gitlinkPath, pin.sha)));
    }
    // …and the UNION beyond the last scan (qits-1172). A release scan replaces the rows above with
    // the TAG's pins, and a tag can run ahead of main and of the deployment, so the keep-set also
    // holds what main declared at its last main scan, what every release not yet on main declared
    // (of a repository still maintained — see keptReleases, qits-1735), and what every release that
    // serves or would be rolled back to declared. Read before the
    // dedupe, so a version three of these name is one row per provenance and never lost.
    // INTERNAL rows only: since V33 main also keeps its EXTERNAL docker pins, which are the
    // mirror's keep-set (images()) and never the GC's.
    List<MtMainPin> mainPins = ofKind(store.allMainPins(), PinKind.INTERNAL);
    for (MtMainPin pin : mainPins) {
      pins.add(
          new PinSourceDto.ArtifactPinDto(
              pin.ecosystem, pin.name, pin.version, pin.repository, pin.manifestPath, pin.via));
    }
    Map<String, java.util.Set<String>> deployedByApplication = deployed.byApplication();
    java.util.Set<String> deployedVersions =
        DeployedVersions.union(deployedByApplication.values());
    List<MtRelease> kept = requireComplete(rows, mainPins, deployedByApplication);
    pins.addAll(releasePins(kept, deployedVersions));
    pins = new ArrayList<>(new java.util.LinkedHashSet<>(pins));
    // …and the images and daemon binaries those maven and npm pins name without spelling out.
    // Derived from the STORED rows — snapshotted here, so the second derivation cannot read the
    // first one's output as if a manifest had written it — rather than from the store again, so the
    // halves of one answer can never be read at two different moments. See CarriedImages and
    // CarriedDaemons for why the keep would otherwise have a hole in it in each store.
    List<PinSourceDto.ArtifactPinDto> stored = List.copyOf(pins);
    pins.addAll(carried.resolve(stored));
    pins.addAll(carriedDaemons.resolve(stored));
    // …and the pact jar every deployed, rollback or pin-carried consumer version was built against
    // (qits-3748): a provider's release gate verifies exactly those (GET /deployed-pacts), and a
    // pact is published only when it changes, so the jar is usually older than anything a manifest
    // still names — held by retention alone until the GC deleted it under a gate that needed it.
    // Added AFTER the carried derivation (qits-3769): a pact jar carries nothing anyway (see
    // ArtifactGraph.isContract), and these rows are themselves derived, so they must never be read
    // as a manifest line that could carry — that let one phantom served version amplify itself.
    pins.addAll(deployedPactPins(deployedByApplication));
    pins = new ArrayList<>(new java.util.LinkedHashSet<>(pins));
    pins.sort(PIN_ORDER);
    return new PinSourceDto(Instant.now(), List.copyOf(repositories), List.copyOf(pins));
  }

  /**
   * <b>The EXTERNAL {@code docker} pins: the keep-set qits-mirror evicts its mirrored tags against</b>
   * (qits-2253).
   *
   * <p>Every tag this answer does not name is evicted, so it is a union exactly like {@link #pins()}'s
   * — each repository's last scan ({@code mt_pin}) and what its main declared at its last main scan
   * ({@code mt_main_pin}, V33), because a release scan replaces the first with a tag's pins — and it
   * refuses in exactly the cases {@link #pins()} refuses, through the same guards: an empty
   * inventory, a deployer that cannot answer, a deployed release the ledger never recorded. The
   * ledger itself holds INTERNAL pins only, so it adds nothing here; the refusal is kept anyway, so
   * the two keep-sets are answered or refused together.
   *
   * <p><b>And one refusal of its own: an EMPTY set is a 503</b> ({@link EmptyImageKeepSetException}).
   * Nothing on the platform runs without a base image, so an empty answer is a store that lost its
   * rows, never a fact — and handed to the mirror it would condemn every tag it holds.
   *
   * <p>Names are served exactly as the scan stored them ({@code hub/library/postgres}, a bare {@code
   * node}); one row per (name, version), ordered by name then version.
   */
  public List<ImagePinDto> images() {
    List<MtRepository> rows = store.repositories();
    if (rows.isEmpty()) {
      throw new EmptyInventoryException();
    }
    java.util.SortedSet<ImagePinDto> images =
        new java.util.TreeSet<>(
            Comparator.comparing(ImagePinDto::name).thenComparing(ImagePinDto::version));
    for (MtPin pin : store.allPins()) {
      if (PendingChanges.kindOf(pin) == PinKind.EXTERNAL && isDocker(pin.ecosystem)) {
        image(images, pin.name, pin.version);
      }
    }
    // Read once, so both halves below are the same moment's rows.
    List<MtMainPin> mainPins = store.allMainPins();
    for (MtMainPin pin : ofKind(mainPins, PinKind.EXTERNAL)) {
      if (isDocker(pin.ecosystem)) {
        image(images, pin.name, pin.version);
      }
    }
    requireComplete(rows, ofKind(mainPins, PinKind.INTERNAL), deployed.byApplication());
    if (images.isEmpty()) {
      throw new EmptyImageKeepSetException();
    }
    return List.copyOf(images);
  }

  private static boolean isDocker(String ecosystem) {
    return Ecosystem.of(ecosystem).filter(known -> known == Ecosystem.DOCKER).isPresent();
  }

  private static void image(
      java.util.SortedSet<ImagePinDto> images, String name, String version) {
    if (name != null && !name.isBlank() && version != null && !version.isBlank()) {
      images.add(new ImagePinDto(name, version));
    }
  }

  /** {@code mt_main_pin}'s rows of one kind. */
  private static List<MtMainPin> ofKind(List<MtMainPin> rows, PinKind kind) {
    return rows.stream().filter(pin -> kind.name().equals(pin.kind)).toList();
  }

  /**
   * <b>The refusals both keep-sets share</b>: the deployer's silence ({@link
   * eu.wohlben.qits.maintenance.error.DeploymentsUnansweredException}, thrown by the caller's {@code
   * deployed.byApplication()} read) and a deployed release the ledger never recorded ({@link
   * #requireRecorded}).
   *
   * @param mainPins main's INTERNAL rows — what {@link #requireRecorded} compares the main release
   *     against, exactly as before main kept anything else
   * @return the releases the ledger keeps
   */
  private List<MtRelease> requireComplete(
      List<MtRepository> rows,
      List<MtMainPin> mainPins,
      Map<String, java.util.Set<String>> deployedByApplication) {
    List<MtRelease> kept =
        keptReleases(rows, DeployedVersions.union(deployedByApplication.values()));
    // Before a single ledger pin is served: a deployed release the ledger never recorded is a
    // refusal, never a 200 that quietly lacks it.
    requireRecorded(deployedByApplication, kept, rows, mainPins);
    return kept;
  }

  /**
   * The releases the ledger keeps, less the not-on-main ones of a repository that is no longer
   * maintained (qits-1735).
   *
   * <p>"Not on main yet" is a promise that main will catch up, and {@code ScanService.keepMain} is
   * what notices when it has — for a repository it scans. A repository renamed away (ABSENT) or
   * dropped by its project (UNDECLARED) is never scanned again, so its {@code on_main} never flips
   * and {@link MaintenanceStore#keptReleases} kept those pins for ever: measured as {@code release
   * <v> (not on main yet)} rows under names the catalog no longer lists. Such a release is kept
   * only while the deployer serves or would roll back to its version, which is still a fact about
   * a running system whatever became of the repository. A release whose repository has no
   * inventory row at all is kept as before: the inventory saying nothing is not evidence.
   */
  private List<MtRelease> keptReleases(
      List<MtRepository> rows, java.util.Set<String> deployedVersions) {
    java.util.Set<String> retired = new java.util.HashSet<>();
    for (MtRepository row : rows) {
      if (RepositoryStatus.retired(row.status)) {
        retired.add(row.name);
      }
    }
    return store.keptReleases(deployedVersions).stream()
        .filter(
            release ->
                !retired.contains(release.repository)
                    || deployedVersions.contains(release.version))
        .toList();
  }

  /** The {@code via} of a row the release ledger holds: which release, and why it is kept. */
  public static String releaseVia(String version, boolean deployedOrRollback) {
    return "release " + version + (deployedOrRollback ? " (deployed or rollback)" : " (not on main yet)");
  }

  /** The {@code via} of a deployed pact row: who was built against it, and for whom. */
  public static String deployedPactVia(
      String consumer, List<String> deployedVersions, String provider) {
    return "deployed pact of "
        + consumer
        + " "
        + String.join(", ", deployedVersions)
        + " against "
        + provider;
  }

  /**
   * <b>EVERY PACT JAR {@code GET /deployed-pacts} NAMES</b> (qits-3748), for every provider some
   * pact row names: {@link DeployedPacts#of(String, java.util.function.Supplier)}'s rows as maven
   * pins of the consumer, at the tag of the newest consumer version built against it.
   *
   * <p>The served versions are worked out once, from the {@code byApplication} this answer already
   * read, so qits-deployments is asked once per {@code /pins} — and not at all here when no pact
   * row exists. A provider with no pact row adds nothing. It throws what {@link DeployedPacts}
   * throws, which is the same fail-closed 503 the rest of this answer gives.
   */
  private List<PinSourceDto.ArtifactPinDto> deployedPactPins(
      Map<String, java.util.Set<String>> byApplication) {
    List<String> providers = deployedPacts.providers();
    if (providers.isEmpty()) {
      return List.of();
    }
    java.util.concurrent.atomic.AtomicReference<Map<String, java.util.Set<String>>> memo =
        new java.util.concurrent.atomic.AtomicReference<>();
    java.util.function.Supplier<Map<String, java.util.Set<String>>> served =
        () ->
            memo.updateAndGet(
                known -> known != null ? known : deployedPacts.deployedByRepository(byApplication));
    List<PinSourceDto.ArtifactPinDto> rows = new ArrayList<>();
    for (String provider : providers) {
      for (var pact : deployedPacts.of(provider, served).pacts()) {
        rows.add(
            new PinSourceDto.ArtifactPinDto(
                Ecosystem.MAVEN.wireName(),
                pact.groupId() + ":" + pact.artifactId(),
                pact.pactVersion(),
                pact.consumerRepository(),
                // Newest first, never empty: a row exists only for a version that floored to it.
                "refs/tags/" + pact.deployedVersions().get(0),
                deployedPactVia(pact.consumerRepository(), pact.deployedVersions(), provider)));
      }
    }
    return rows;
  }

  /**
   * What the ledger says the kept releases declared: every release not on main yet, and every
   * release at a version qits-deployments serves or would roll back to. A GITLINK pin is served as
   * the npm pins the submodule's tree holds at that commit, when a scan has read that tree.
   */
  private List<PinSourceDto.ArtifactPinDto> releasePins(
      List<MtRelease> releases, java.util.Set<String> deployedVersions) {
    Map<java.util.UUID, MtRelease> byId = new LinkedHashMap<>();
    for (MtRelease release : releases) {
      byId.put(release.id, release);
    }
    List<PinSourceDto.ArtifactPinDto> rows = new ArrayList<>();
    // One read per submodule tree, however many releases embed the same commit.
    Map<String, List<MaintenanceStore.TreePin>> trees = new java.util.HashMap<>();
    for (MtReleasePin pin : store.releasePins(byId.keySet())) {
      MtRelease release = byId.get(pin.releaseId);
      if (release == null || pin.version == null || pin.version.isBlank()) {
        continue;
      }
      String manifest = "refs/tags/" + release.version;
      String via = releaseVia(release.version, deployedVersions.contains(release.version));
      Optional<Ecosystem> ecosystem = Ecosystem.of(pin.ecosystem);
      if (ecosystem.isEmpty()) {
        continue;
      }
      if (ecosystem.get() == Ecosystem.GITLINK) {
        for (MaintenanceStore.TreePin tree :
            trees.computeIfAbsent(
                pin.name + "@" + pin.version,
                key -> store.gitlinkTree(pin.name, pin.version).orElse(List.of()))) {
          rows.add(
              new PinSourceDto.ArtifactPinDto(
                  Ecosystem.NPM.wireName(),
                  tree.name(),
                  tree.version(),
                  release.repository,
                  manifest,
                  via + ", " + gitlinkVia(pin.name, pin.version)));
        }
        continue;
      }
      rows.add(
          new PinSourceDto.ArtifactPinDto(
              pin.ecosystem, pin.name, pin.version, release.repository, manifest, via));
    }
    return rows;
  }

  /**
   * <b>EVERY DEPLOYED OR ROLLBACK VERSION OF A REPOSITORY WE HOLD HAS A LEDGER ROW, OR THE ANSWER IS
   * A 503</b> (qits-1172).
   *
   * <p>{@link MaintenanceStore#keptReleases} matches {@code version in (…)} and nothing else, so a
   * deployed version whose release {@code adoption/ReleaseLedger} declined to record — its tag not
   * held when the frame arrived, say — matched no row, contributed no pins, and the answer was a
   * 200 without them: the one answer the GC believes completely. This asks the question per
   * repository instead, and refuses when it has no answer.
   *
   * <h2>Application to repository</h2>
   *
   * <p>The deployer names an APPLICATION ({@code qits-ci}); the ledger names a REPOSITORY ({@code
   * qits-ci-service}). They are joined through the release's own assertion, {@link
   * ArtifactGraph#applicationProducers} — the repository that released the docker package whose
   * last path segment is the application name, which is exactly how qits-deployments derived that
   * name from the same {@code SoftwareRelease}. Candidates are kept only when the inventory holds
   * a row of that name, since only those have a ledger this service writes — and only when that
   * row is not {@link RepositoryStatus#retired retired} (qits-1735). An ABSENT or UNDECLARED
   * repository is scanned by nobody, so a heal recorded under its name is a not-on-main row that
   * nothing would ever place on main; its renamed successor, sharing the catalog id, is the
   * candidate {@link ArtifactGraph#applicationProducers} answers once it has released an image.
   *
   * <h2>An application that maps to nothing is SKIPPED, with a WARN</h2>
   *
   * <p>qits-deployments also runs what no repository of ours releases through the scanner — a
   * deployable whose image row predates the release listener, one whose spec overrides {@code
   * application:}, anything this service never scans. Refusing for those would refuse every GC run
   * for as long as they are deployed, which is for ever, and the keep-set would gain nothing: this
   * service holds no ledger for them to have a row in. Their versions still reach {@link
   * MaintenanceStore#keptReleases} by version, exactly as before. The refusal is reserved for the
   * case this service can be wrong about — a repository it scans, at a version it should have
   * recorded.
   *
   * <h2>Unless it is the repository's main release</h2>
   *
   * <p>A deployed version equal to the release {@code main}'s head carries declared what {@code
   * mt_main_pin} already serves, ledger row or not. "The main release" is the GITLINK {@code
   * mt_latest} row of the repository, which {@code latest/MainHeadLatest} OVERWRITES from the
   * current {@code main} head on every push, every main scan and every boot — the one place the
   * store says which release main is AT. The alternatives are not that fact: {@code on_main} is set
   * for every ancestor release and never unset, so "newest on_main release" is a ledger lookup that
   * by definition has no row to find here, and a newest-version rule is the one qits-1257 retired.
   *
   * <p><b>And main's pins must have been read at THAT commit</b>: the row's sha has to be the sha
   * the repository's {@code mt_main_pin} rows carry — or, for a repository whose main declares no
   * internal pin at all, the commit its last scan read. Between a finalize merge's push frame
   * moving the latest and the scan that follows it, main's pins are still the previous head's; the
   * answer is a 503 for those minutes rather than a keep-set that is wrong for them.
   *
   * <h2>And it heals itself</h2>
   *
   * <p>The ledger is younger than the deployer's rollback set, and nothing can write a ledger row by
   * hand, so a refusal that only refused would stop the GC until the application redeployed. Each
   * missing pair is therefore handed to {@link ReleaseLedgerHeal}, which reads its tag on the work
   * queue — never on this request — and records it as an {@code SCMRelease} would have been. The
   * sentence says which state each pair is in; a tag the git host does not hold stays a 503 and says
   * that it needs a person, and it is not asked about again on every poll.
   *
   * <p>A commit-sha entry (a deployment older than the deployer's V7) names no release by version,
   * so it is not a ledger question and is passed over, as {@code keptReleases} always has.
   */
  private void requireRecorded(
      Map<String, java.util.Set<String>> deployedByApplication,
      List<MtRelease> kept,
      List<MtRepository> rows,
      List<MtMainPin> mainPins) {
    if (deployedByApplication.isEmpty()) {
      return;
    }
    Map<String, MtRepository> inventory = new LinkedHashMap<>();
    for (MtRepository row : rows) {
      inventory.put(row.name, row);
    }
    java.util.Set<String> recorded = new java.util.HashSet<>();
    for (MtRelease release : kept) {
      recorded.add(release.repository + " " + release.version);
    }
    Map<String, java.util.Set<String>> mainShas = new LinkedHashMap<>();
    for (MtMainPin pin : mainPins) {
      mainShas.computeIfAbsent(pin.repository, key -> new java.util.HashSet<>()).add(pin.sha);
    }
    Map<String, java.util.Set<String>> producers = graph.applicationProducers();
    // One read per candidate repository, however many versions it is asked about.
    Map<String, Optional<MtLatest>> mainRelease = new java.util.HashMap<>();
    List<String> unrecorded = new ArrayList<>();
    for (Map.Entry<String, java.util.Set<String>> deployment : deployedByApplication.entrySet()) {
      String application = deployment.getKey();
      List<String> repositories =
          producers.getOrDefault(application, java.util.Set.of()).stream()
              .filter(
                  name ->
                      inventory.containsKey(name)
                          && !RepositoryStatus.retired(inventory.get(name).status))
              .toList();
      if (repositories.isEmpty()) {
        LOG.warnf(
            "qits-deployments serves %s at %s, which maps to no repository this inventory"
                + " maintains; its versions are kept by version alone",
            application.isEmpty() ? "an unnamed application" : application,
            deployment.getValue());
        continue;
      }
      for (String version : deployment.getValue()) {
        if (COMMIT.matcher(version).matches()) {
          continue;
        }
        boolean covered = false;
        for (String repository : repositories) {
          if (recorded.contains(repository + " " + version)
              || isMainRelease(
                  mainRelease.computeIfAbsent(
                      repository, name -> store.latest(Ecosystem.GITLINK, name)),
                  version,
                  inventory.get(repository),
                  mainShas.getOrDefault(repository, java.util.Set.of()))) {
            covered = true;
            break;
          }
        }
        if (!covered) {
          // The refusal heals itself: every candidate's tag is read and recorded in the background,
          // once per window, and the GC run after that is answered. See ReleaseLedgerHeal.
          List<String> why = new ArrayList<>();
          for (String repository : repositories) {
            ReleaseLedgerHeal.State state =
                heal.request(inventory.get(repository).project, repository, version);
            why.add("repository " + repository + ": " + sentence(state, version));
          }
          unrecorded.add(application + " " + version + " (" + String.join("; ", why) + ")");
        }
      }
    }
    if (!unrecorded.isEmpty()) {
      throw new UnrecordedDeploymentException(unrecorded);
    }
  }

  /** What the refusal says about one pair, by what became of its record. */
  private static String sentence(ReleaseLedgerHeal.State state, String version) {
    return switch (state) {
      case IN_FLIGHT -> "being recorded from its tag now; the next read answers once it is";
      case NOT_HELD ->
          "the git host holds no tag " + ReleaseLedger.TAG_PREFIX + version
              + " — a deployment of a release that does not exist there, which needs a person";
      case FAILED -> "its tag could not be read; it is asked again shortly";
      case UNADDRESSABLE -> "its inventory row names no project, so its tag cannot be read yet";
    };
  }

  /**
   * Whether {@code version} is the release {@code main}'s head carries AND main's pins were read
   * at that head. See {@link #requireRecorded} for why each half is there.
   */
  private static boolean isMainRelease(
      Optional<MtLatest> latest,
      String version,
      MtRepository repository,
      java.util.Set<String> mainShas) {
    if (latest.isEmpty() || latest.get().error != null || !version.equals(latest.get().latest)) {
      return false;
    }
    Optional<String> head = GitlinkSha.read(latest.get().sourceUrl);
    if (head.isEmpty()) {
      return false;
    }
    if (mainShas.isEmpty()) {
      return repository != null && GitlinkSha.same(repository.headSha, head.get());
    }
    return mainShas.stream().allMatch(sha -> GitlinkSha.same(sha, head.get()));
  }

  /** A deployment's tag that is a commit rather than a release — rows older than the deployer's V7. */
  private static final java.util.regex.Pattern COMMIT =
      java.util.regex.Pattern.compile("[0-9a-f]{7,40}");

  /** The {@code via} of an npm row reached through a gitlink: the path, and the commit read. */
  public static String gitlinkVia(String gitlinkPath, String sha) {
    return "gitlink:" + gitlinkPath + "@" + sha;
  }

  /** The total order the pin source is served in. Every field is non-null on a stored row. */
  private static final Comparator<PinSourceDto.ArtifactPinDto> PIN_ORDER =
      Comparator.comparing(PinSourceDto.ArtifactPinDto::ecosystem)
          .thenComparing(PinSourceDto.ArtifactPinDto::name)
          .thenComparing(PinSourceDto.ArtifactPinDto::version)
          .thenComparing(PinSourceDto.ArtifactPinDto::repository)
          .thenComparing(PinSourceDto.ArtifactPinDto::manifestPath);

  /** The newest bumps, of one repository or of all of them. */
  public List<BumpDto> bumps(String repository, int limit) {
    return store.bumps(repository, limit).stream().map(this::bump).toList();
  }

  /** The newest bumps still on their way, of every repository. */
  public eu.wohlben.qits.maintenance.dto.PendingBumpsDto pendingBumps(int limit) {
    return new eu.wohlben.qits.maintenance.dto.PendingBumpsDto(
        store.pendingBumps(limit).stream().map(this::bump).toList());
  }

  /** One bump. */
  public BumpDto bump(UUID id) {
    return bump(store.bump(id).orElseThrow(() -> new NoSuchBumpException(id)));
  }

  /** One scan, which is what a client polls after a 202. */
  public ScanDto scan(UUID id) {
    MtScan row = store.scan(id).orElseThrow(() -> new NoSuchScanException(id));
    return new ScanDto(
        row.id,
        row.scope,
        row.repository,
        row.trigger,
        row.status,
        row.startedAt,
        row.finishedAt,
        row.message);
  }

  private static final String LEGACY_BRANCH_PREFIX = "maintenance/";
  private static final String LEGACY_BUMP_CONFIG_PATH =
      "ci/src/main/resources/platform-pipelines/maintenance-bump.yml";
  private static final String LEGACY_AUTOMATION_CONFIG_DIR =
      "ci/src/main/resources/platform-pipelines/automations/";

  private List<GroupDto> groups(
      String repository, List<MtPin> pins, Map<String, MtLatest> latest, List<MtGroup> groups) {
    Map<String, Integer> counts = PendingChanges.countByGroup(pins, latest, groups);
    Map<String, MtBranch> branches = new LinkedHashMap<>();
    for (MtBranch branch : store.branches(repository)) {
      branches.put(branch.groupName, branch);
    }
    List<GroupDto> listing = new ArrayList<>();
    for (MtGroup group : groups) {
      MtBranch branch = branches.get(group.name);
      listing.add(
          new GroupDto(
              group.name,
              group.source,
              group.kind,
              branch == null ? LEGACY_BRANCH_PREFIX + group.name : branch.branch,
              branch == null ? BranchState.NONE.name() : branch.state,
              branch == null ? null : branch.headSha,
              counts.getOrDefault(group.name, 0)));
    }
    return List.copyOf(listing);
  }

  private static PinDto pin(MtPin pin, Map<String, MtLatest> latest, List<MtGroup> groups) {
    MtLatest row = latest.get(PendingChanges.key(pin.ecosystem, pin.name));
    Optional<String> newer = PendingChanges.newerVersion(pin, latest);
    // DIRECT, always: a pin is a line an author wrote. The field exists because the detail page now
    // serves transitives beside these, and a row has to say which it is.
    return PinDto.direct(
        pin.manifestPath,
        pin.ecosystem,
        pin.name,
        pin.version,
        pin.range,
        pin.kind,
        row == null ? null : row.latest,
        row == null ? null : row.error,
        newer.isPresent(),
        PendingChanges.groupOf(pin, groups).orElse(null),
        pin.location);
  }

  private BumpDto bump(MtBump row) {
    BumpMode mode = BumpMode.of(row.mode);
    String configPath =
        mode == BumpMode.AUTOMATION && row.automationKind != null && !row.automationKind.isBlank()
            ? LEGACY_AUTOMATION_CONFIG_DIR + row.automationKind + ".yml"
            : LEGACY_BUMP_CONFIG_PATH;
    return new BumpDto(
        row.id,
        row.repository,
        row.groupName,
        // Read through the enum rather than passed straight out: a row written before the column
        // existed carries null, and GROUP is what it is rather than a gap in the answer.
        mode.name(),
        row.branch,
        row.environment,
        row.trigger,
        row.status,
        row.ciEventId,
        row.ciRunId,
        row.ciRunId == null || row.ciRunId.isBlank()
            ? List.of()
            : List.of(row.ciRunId.split(",")),
        configPath,
        row.ciRunStatus,
        row.startedAt,
        row.finishedAt,
        row.message,
        row.resultSha,
        row.releaseRequestId,
        row.releaseState,
        row.releaseDetail,
        row.releaseStateAt,
        row.baseRef,
        row.replaceHead,
        storedChanges(row),
        FailureDto.of(
            row.failedStepIndex, row.failedStepImage, row.failedStepExit, row.failureExcerpt));
  }

  /** The stored changes of one historical bump row, back as the records they went out as. */
  private static List<Change> storedChanges(MtBump bump) {
    List<Change> changes = new ArrayList<>();
    for (Map<String, Object> row : MaintenanceStore.readObjects(bump.changes)) {
      changes.add(
          new Change(
              string(row, "ecosystem"),
              string(row, "manifestPath"),
              string(row, "name"),
              string(row, "from"),
              string(row, "to"),
              string(row, "location")));
    }
    return changes;
  }

  private static String string(Map<String, Object> row, String key) {
    Object value = row.get(key);
    return value == null ? null : value.toString();
  }
}

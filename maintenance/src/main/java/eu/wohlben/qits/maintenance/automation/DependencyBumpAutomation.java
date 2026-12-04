package eu.wohlben.qits.maintenance.automation;

import eu.wohlben.qits.bootstrap.graph.Ecosystem;
import eu.wohlben.qits.bootstrap.graph.manifest.GitmodulesParser;
import eu.wohlben.qits.bootstrap.graph.manifest.ParsedPin;
import eu.wohlben.qits.maintenance.bump.CiClient;
import eu.wohlben.qits.maintenance.config.MaintenanceConfig;
import eu.wohlben.qits.maintenance.entity.MtLatest;
import eu.wohlben.qits.maintenance.entity.MtPin;
import eu.wohlben.qits.maintenance.githost.FileLookup;
import eu.wohlben.qits.maintenance.latest.LatestResolver;
import eu.wohlben.qits.maintenance.manifest.DependencyBumps;
import eu.wohlben.qits.maintenance.manifest.GroupConfig;
import eu.wohlben.qits.maintenance.manifest.ManifestScanner;
import eu.wohlben.qits.maintenance.manifest.RepositoryConfig;
import eu.wohlben.qits.maintenance.model.PinKind;
import eu.wohlben.qits.maintenance.model.RepositoryArchetype;
import eu.wohlben.qits.maintenance.pending.Change;
import eu.wohlben.qits.maintenance.pending.PactAdoptions;
import eu.wohlben.qits.maintenance.pending.PendingChanges;
import eu.wohlben.qits.maintenance.persistence.MaintenanceStore;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * <b>Dependency bump</b> (qits-1133): every pin a release request's FOLD carries that is behind its
 * latest, written as ONE commit onto {@code maintenance/automations/dependency-bump/<request>} and
 * joined to the request at {@code LOWEST} — before the request's first build, rather than as a
 * separate {@code maintenance/<group>} branch whose every push re-folded the request and restarted
 * its QA.
 *
 * <h2>Applies, plans, writes</h2>
 *
 * <ul>
 *   <li><b>Applies</b> when the inventory knows a pin of the repository a bump could move — an
 *       INTERNAL one, and in a wrapper not a gitlink (below). One store read, no git host.
 *   <li><b>Plans AT THE FOLD</b>, never at main: the fold's manifests are read through the scan's
 *       own discovery ({@link ManifestScanner#pinsAt}, the same parsers and the same {@code ignore:}),
 *       each pin is judged by the pending rule ({@link PendingChanges#resolve}) against {@code
 *       mt_latest} — a maven property several artifacts read decided once, at a version every one
 *       of them has published (qits-1206) — and what is left after the fold's own {@code hold:}
 *       list is the change list.
 *       Nothing behind is FRESH with no run, a re-run's included — the loop's terminator, as estate
 *       pins' is: the re-fold this kind's own commit causes is planned again and finds nothing.
 *   <li><b>Writes</b> through the shared core's {@code automations/dependency-bump.yml}: the payload
 *       carries {@code changes} in exactly the {@code MaintenanceBump} entry shape ({@link Change})
 *       and {@code commitPaths}, the manifests those changes touch.
 *   <li><b>Adopts a consumer's first pact jar</b> (qits-1952): a pact a consumer declares against
 *       this repository and the fold does not pin is planned as one more change, {@code from} null
 *       and location {@code pact-adopt:<name>} ({@link PactAdoptions}); with one in the list,
 *       {@code commitPaths} is every pom the fold's discovery read.
 *   <li><b>Proves its changelogs before anything is sent</b> (qits-893): its commit is a bump commit
 *       like any other, so at dispatch {@link AutomationService} resolves each change's range
 *       through {@link eu.wohlben.qits.maintenance.bump.changelog.ChangelogRanges} and each change
 *       that has one carries {@code "changelog": {"repository": "…", "versions": ["…"]}}, spelled by
 *       {@link CiClient#changes} exactly as the {@code MaintenanceBump} trigger spells it — a
 *       change whose repository predates changelogs carries no key. A missing changelog FAILS the run with the problems joined "; " and triggers nothing; a docs store
 *       that could not be read leaves it REQUESTED for the sweep.
 * </ul>
 *
 * <h2>Whose upgrades</h2>
 *
 * <p><b>Only the platform's own releases are planned, in every request</b> — INTERNAL pins,
 * decided by the same name rule the scan stores ({@link MaintenanceConfig#kindOf(ParsedPin)}).
 * Upgrading an EXTERNAL dependency is a person's change (USER RULING 2026-10-10, qits-1164). That
 * holds for the MAIN-ONLY request the dispatcher opens as well: it plans what a person's request
 * plans.
 *
 * <h2>Who owns which path</h2>
 *
 * <p><b>In a wrapper the gitlinks are {@code estate-pins}'</b>, and this kind never plans, applies to
 * or claims one there; everywhere else a gitlink is a pin like any other. {@link
 * #committablePaths(AutomationSubject)} is the manifests and, outside a wrapper, the gitlink paths
 * the fold's {@code .gitmodules} declares — which is what keeps the two kinds disjoint, and what the
 * engine checks again at run time before a plan is opened.
 */
@ApplicationScoped
public class DependencyBumpAutomation implements ReleaseRequestAutomation {

  public static final String KIND = "dependency-bump";

  /**
   * The switch, ON since the cutover (MT-5, qits-1133 R2), when group bumps were retired and this
   * kind became the only writer of a pin — and since R5, which removed the upstream switch, the one
   * kill switch left for the whole bump path. Off — an emergency — the kind is not listed, planned
   * or started, the upstream hook re-plans nothing and the dispatcher opens no main-only request.
   */
  public static final String SWITCH = "qits.maintenance.automations.dependency-bump.enabled";

  /**
   * The manifests the four parsers edit: every pom, the npm manifest with either lock it may keep
   * ({@code package-lock.json} for npm/yarn-shaped roots, {@code pnpm-lock.yaml} for a pnpm one —
   * only one is ever present, and naming both costs nothing on the one that is not), both Dockerfile
   * spellings, and a Go module's {@code go.mod} with its {@code go.sum} (qits-3115).
   */
  public static final List<String> MANIFESTS =
      List.of(
          ":(glob)**/pom.xml",
          ":(glob)**/package.json",
          ":(glob)**/" + ManifestScanner.PACKAGE_LOCK,
          ":(glob)**/" + ManifestScanner.PNPM_LOCK,
          ":(glob)**/Dockerfile",
          ":(glob)**/Dockerfile.*",
          ":(glob)**/*.Dockerfile",
          ":(glob)**/" + ManifestScanner.GO_MOD,
          ":(glob)**/" + ManifestScanner.GO_SUM);

  @Inject MaintenanceStore store;

  @Inject MaintenanceConfig config;

  @Inject ManifestScanner scanner;

  @Inject LatestResolver resolver;

  @ConfigProperty(name = SWITCH, defaultValue = "true")
  boolean enabled;

  @Override
  public boolean enabled() {
    return enabled;
  }

  @Override
  public String kind() {
    return KIND;
  }

  @Override
  public String label() {
    return "Dependency bump";
  }

  @Override
  public Stage stage() {
    return Stage.SOURCE;
  }

  /**
   * Internal pins only, moved by ruling (epic qits-1038): {@code dependency-bump} is already gated
   * by CI, so no approval is required.
   */
  @Override
  public Set<String> approvalRoles() {
    return Set.of();
  }

  @Override
  public Applicability applicability(AutomationSubject subject) {
    boolean wrapper = wrapper(subject);
    for (MtPin pin : store.pins(subject.repository().name)) {
      if (PendingChanges.kindOf(pin) != PinKind.INTERNAL) {
        continue;
      }
      if (wrapper && Ecosystem.GITLINK.wireName().equals(pin.ecosystem)) {
        continue;
      }
      return Applicability.applies();
    }
    return Applicability.notApplicable(
        "the inventory knows no internal pin of " + subject.repository().name + " a bump could move"
            + (wrapper ? " (a wrapper's gitlinks are estate-pins')" : ""));
  }

  @Override
  public String pipeline() {
    return CiClient.AUTOMATION_EVENT_NAME;
  }

  @Override
  public List<String> committablePaths() {
    return MANIFESTS;
  }

  /** The manifests, and outside a wrapper the gitlink paths the fold declares. */
  @Override
  public List<String> committablePaths(AutomationSubject subject) {
    if (wrapper(subject)) {
      return MANIFESTS;
    }
    FileLookup declaration = subject.fold().file(GitmodulesParser.PATH);
    if (!declaration.found()) {
      return MANIFESTS;
    }
    List<String> paths = new ArrayList<>(MANIFESTS);
    for (GitmodulesParser.Submodule module : GitmodulesParser.parse(declaration.content())) {
      if (module.path() != null && !module.path().isBlank() && !paths.contains(module.path())) {
        paths.add(module.path());
      }
    }
    return List.copyOf(paths);
  }

  /**
   * What the plan reads: its own manifests, the {@code .gitmodules} that names the gitlinks, the
   * config that says what is ignored and held, and the {@code repository.yml} whose {@code archived}
   * may switch the bumps off (qits-1784). A fold that touched none of them carries; one that
   * did — this kind's own commit included — is planned again, and the plan is what ends the loop.
   */
  @Override
  public List<String> inputPaths(AutomationSubject subject) {
    List<String> paths = new ArrayList<>(committablePaths(subject));
    paths.add(GitmodulesParser.PATH);
    paths.add(GroupConfig.PATH);
    paths.add(RepositoryConfig.PATH);
    return List.copyOf(paths);
  }

  @Override
  public List<String> inputPaths() {
    List<String> paths = new ArrayList<>(MANIFESTS);
    paths.add(GitmodulesParser.PATH);
    paths.add(GroupConfig.PATH);
    paths.add(RepositoryConfig.PATH);
    return List.copyOf(paths);
  }

  @Override
  public Target target() {
    return Target.OWN_BRANCH;
  }

  /**
   * The re-run door plans this kind too (qits-1766): its plan IS its change list, and a run sent
   * with none is refused by qits-ci's {@code dependency-bump.yml} — which turned the request
   * REJECTED rather than reading FRESH.
   */
  @Override
  public boolean planIsTheChangeList() {
    return true;
  }

  @Override
  public Plan plan(AutomationSubject subject) {
    FoldReader fold = subject.fold();
    FileLookup file = fold.file(GroupConfig.PATH);
    GroupConfig.Parsed declared =
        switch (file.status()) {
          case FOUND -> GroupConfig.parse(file.content());
          case ABSENT -> GroupConfig.fallback();
          default -> null;
        };
    if (declared == null) {
      return Plan.unknown(
          GroupConfig.PATH + " could not be read at the fold: "
              + (file.message() == null ? file.status().name() : file.message()),
          file.status() == FileLookup.Status.UNREACHABLE);
    }
    if (!declared.ok()) {
      // The scan's own rule: an invalid file is a CONFIG_ERROR and nothing is bumped for it. FRESH
      // rather than FAILED, because a person's request must not hold on a file that is theirs to fix.
      return Plan.fresh(declared.error() + " — nothing is bumped until it parses");
    }
    // THE FOLD'S OWN WORD ON WHETHER IT IS OWED BUMPS AT ALL (qits-1784), read at the same sha as
    // maintenance.yml. The dispatcher already skips a row the last scan found off, but a request
    // opened before that scan — or by a person, or re-planned by an upstream release — reaches here
    // regardless, and it is the fold, not the inventory, that says what this request would ship.
    FileLookup repositoryFile = fold.file(RepositoryConfig.PATH);
    RepositoryConfig.Parsed repository =
        switch (repositoryFile.status()) {
          case FOUND -> RepositoryConfig.parse(repositoryFile.content());
          case ABSENT -> RepositoryConfig.fallback();
          default -> null;
        };
    if (repository == null) {
      return Plan.unknown(
          RepositoryConfig.PATH + " could not be read at the fold: "
              + (repositoryFile.message() == null
                  ? repositoryFile.status().name()
                  : repositoryFile.message()),
          repositoryFile.status() == FileLookup.Status.UNREACHABLE);
    }
    if (!repository.ok()) {
      // The same rule as an invalid maintenance.yml, and for the same reason.
      return Plan.fresh(repository.error() + " — nothing is bumped until it parses");
    }
    DependencyBumps bumps = DependencyBumps.of(declared.dependencyBumps(), repository.archived());
    if (!bumps.on()) {
      // FRESH, the green that writes no branch: nothing is owed, so nothing is stale either.
      String reason = "dependency bumps are off at the fold: " + bumps.sentence();
      LOG.infof("%s plans no bump at %s: %s", subject.repository().name, fold.sha(), reason);
      return Plan.fresh(reason);
    }

    ManifestScanner.Pins read =
        scanner.pinsAt(subject.repository().project, subject.repository().name, fold.sha());
    if (read.status() != FileLookup.Status.FOUND) {
      return Plan.unknown(
          "the manifests at the fold could not be read: "
              + (read.message() == null ? read.status().name() : read.message()),
          read.status() == FileLookup.Status.UNREACHABLE);
    }

    boolean wrapper = wrapper(subject);
    Map<String, MtLatest> latest = PendingChanges.index(store.allLatest());
    List<MtPin> rows = new ArrayList<>();
    List<MtPin> declaredAtFold = new ArrayList<>();
    for (ParsedPin pin : read.pins()) {
      PinKind kind = config.kindOf(pin);
      declaredAtFold.add(asRow(pin, kind));
      if (wrapper && pin.ecosystem() == Ecosystem.GITLINK) {
        continue;
      }
      if (kind != PinKind.INTERNAL) {
        continue;
      }
      rows.add(asRow(pin, kind));
    }
    // THE PACT JARS A CONSUMER DECLARES AND THIS FOLD DOES NOT PIN YET (qits-1952): one transient
    // pin each, judged by the same rule. "Not pinned" and "a sibling to clone" are asked of the FOLD,
    // every kind and location, so the re-fold this kind's own commit makes finds the pin it wrote
    // and plans nothing more — the loop's terminator, as for every move.
    rows.addAll(
        PactAdoptions.adoptions(
            subject.repository().name,
            declaredAtFold,
            store.pactConsumers(subject.repository().name)));
    // A property several artifacts read is decided ONCE, against what every one of them has
    // published (qits-1206): a content-addressed reactor's release uploads only the modules that
    // changed, so one reader's latest can be a version its sibling was never uploaded at. Only such
    // a property costs a registry read.
    PendingChanges.Resolution resolution =
        PendingChanges.resolve(rows, latest, declared::holds, resolver::published);
    List<Change> changes = resolution.changes();
    List<String> held = resolution.held();
    List<String> blocked = resolution.blocked();
    if (changes.isEmpty()) {
      return Plan.fresh(
          "every internal pin at the fold names its latest"
              + (held.isEmpty() ? "" : "; held by " + GroupConfig.PATH + ": " + held)
              + (blocked.isEmpty() ? "" : "; not moved: " + String.join("; ", blocked)));
    }
    return Plan.runs(
        List.of(
            new Plan.Run(
                null, changes, Map.of(COMMIT_PATHS, commitPaths(changes, read.poms())))));
  }

  /** The payload field naming the files a run may stage, as the engine and qits-ci both read it. */
  public static final String COMMIT_PATHS = "commitPaths";

  private static final Logger LOG = Logger.getLogger(DependencyBumpAutomation.class);

  /**
   * The files a change list touches: each change's manifest, and beside an npm manifest BOTH lock
   * spellings it might keep — {@code package-lock.json} or {@code pnpm-lock.yaml}, whichever the
   * step actually rewrites. Naming the one a repository does not have is harmless: the qits-ci
   * postlude stages a commit path only if a file sits there, and skips any that match nothing. A
   * gitlink's "manifest" is its path, which is what is staged. Beside a {@code go.mod} its {@code
   * go.sum}: the step rewrites both, and qits-ci refuses a Go bump whose paths lack the go.sum.
   */
  static List<String> commitPaths(List<Change> changes) {
    return commitPaths(changes, List.of());
  }

  /**
   * The same, and with a pact adoption among the changes EVERY pom the fold's discovery read
   * (qits-1952): the step clones the sibling pact pin into the root pom and into each module pom
   * that carries the sibling's versionless test dependency — a line that is no pin of its own, so
   * no change names its manifest — and the postlude stages only what is listed here.
   */
  static List<String> commitPaths(List<Change> changes, List<String> poms) {
    Set<String> paths = new LinkedHashSet<>();
    if (changes.stream().anyMatch(PactAdoptions::isAdoption)) {
      paths.addAll(poms);
    }
    for (Change change : changes) {
      paths.add(change.manifestPath());
      if (Ecosystem.NPM.wireName().equals(change.ecosystem())) {
        int slash = change.manifestPath().lastIndexOf('/');
        String directory = slash < 0 ? "" : change.manifestPath().substring(0, slash + 1);
        paths.add(directory + ManifestScanner.PACKAGE_LOCK);
        paths.add(directory + ManifestScanner.PNPM_LOCK);
      }
      if (Ecosystem.GO.wireName().equals(change.ecosystem())) {
        int slash = change.manifestPath().lastIndexOf('/');
        String directory = slash < 0 ? "" : change.manifestPath().substring(0, slash + 1);
        paths.add(directory + ManifestScanner.GO_SUM);
      }
    }
    return List.copyOf(paths);
  }

  /** A pin read at the fold, in the shape the pending rule judges a stored one in. Never persisted. */
  private static MtPin asRow(ParsedPin pin, PinKind kind) {
    MtPin row = new MtPin();
    row.ecosystem = pin.ecosystem().wireName();
    row.manifestPath = pin.manifestPath();
    row.name = pin.name();
    row.version = pin.version();
    row.range = pin.range();
    row.kind = kind.name();
    row.location = pin.location();
    return row;
  }

  private static boolean wrapper(AutomationSubject subject) {
    return RepositoryArchetype.of(subject.repository().archetype)
        .filter(archetype -> archetype == RepositoryArchetype.PROJECT)
        .isPresent();
  }
}

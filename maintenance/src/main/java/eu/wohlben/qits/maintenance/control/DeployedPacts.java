package eu.wohlben.qits.maintenance.control;

import eu.wohlben.qits.bootstrap.graph.Ecosystem;
import eu.wohlben.qits.maintenance.bump.Calver;
import eu.wohlben.qits.maintenance.dto.DeployedPactsDto;
import eu.wohlben.qits.maintenance.dto.DeployedPactsDto.DeployedPactDto;
import eu.wohlben.qits.maintenance.dto.PinSourceDto;
import eu.wohlben.qits.maintenance.entity.MtArtifact;
import eu.wohlben.qits.maintenance.entity.MtPin;
import eu.wohlben.qits.maintenance.entity.MtRepository;
import eu.wohlben.qits.maintenance.error.BadRequestException;
import eu.wohlben.qits.maintenance.model.PinKind;
import eu.wohlben.qits.maintenance.model.RepositoryStatus;
import eu.wohlben.qits.maintenance.pending.PendingChanges;
import eu.wohlben.qits.maintenance.persistence.MaintenanceStore;
import eu.wohlben.qits.maintenance.persistence.RepositoryNames;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * <b>WHICH CONSUMER PACTS A PROVIDER'S RELEASE GATE MUST VERIFY</b> (qits-1765): for every consumer
 * repository that publishes a pact against the provider, the pact version each of its deployed or
 * rollback versions was built against.
 *
 * <p>A provider that verifies only the pact its consumers' {@code main} pins can ship a change the
 * consumer that is actually SERVING breaks. The versions that matter are the ones qits-deployments
 * runs and would roll back to — {@link DeployedVersions}, the same fail-closed read {@code GET
 * /pins} makes — mapped to the repository that built them through {@link
 * ArtifactGraph#applicationProducers}, the release's own assertion.
 *
 * <h2>The newest pact at or below the deployed version</h2>
 *
 * <p>A pact is published as {@code eu.wohlben.qits:<consumer>-pacts-<provider>}, and only when it
 * CHANGES, so its versions are sparse: a consumer release with no pact row of its own was built
 * against the newest pact released before it. Both are the consumer's own calver, ordered by {@link
 * Calver} — numerically per segment, never as text. A deployed version with no pact at or below it
 * (a commit sha from before the deployer's V7, or a release older than the first pact) names no
 * pact and is skipped.
 *
 * <h2>Only while the deployed release still declares it</h2>
 *
 * <p>A release that DROPS a pact publishes no jar either, so the floor alone would keep naming the
 * last jar for every later release, for good (qits-3183: qits-githost-service against
 * qits-projects-service, dropped in October, still listed in December). Each deployed version is
 * therefore also checked against its own tag's {@code release.yml} through {@link
 * ReleasedPactProviders}, and skipped when that release no longer declares the provider. A release
 * that cannot be read keeps the pact: verifying too much costs a run, verifying too little ships a
 * break.
 *
 * <h2>Images a pin carries</h2>
 *
 * <p>Not every image is launched by qits-deployments (qits-3673). qits-mirror-node-daemon releases
 * {@code qits/qits-mirror-node} beside the maven coordinate {@code
 * eu.wohlben.qits:qits-mirror-node-image} at the same calver, and qits-system-service launches that
 * image at the version its pom pins the coordinate at — so the deployer never names a version of
 * it, and its pacts were never listed. The served versions are therefore a UNION: what
 * qits-deployments runs, and every version a stored pin carries an image at, by exactly the rule
 * the GC keep-set uses ({@link CarriedImages}, {@link CarriedArtifacts}): an internal maven or npm
 * pin, the repository that released that coordinate ({@link ArtifactGraph#carrierProducers}, which
 * leaves contracts out — a pin of a pact package carries nothing), and that version counted only
 * when the same release published a docker artifact ({@link ArtifactGraph#imagesReleasedWith}).
 *
 * <p><b>The known limit: it reads main's pin.</b> {@code mt_pin} is what the pinning repository's
 * main branch declares, not the pin inside the version of it that is deployed, so the version
 * counted here can be one ahead of what is running until the pinner deploys. That errs the safe
 * way: verifying one pact more costs a run, verifying one less ships a break.
 *
 * <p><b>No pact row, no question.</b> A provider nobody publishes a pact against answers an empty
 * list without asking qits-deployments: that answer is complete whatever the deployer says.
 *
 * <p><b>The consumer is the artifact NAME's</b>, not {@code mt_artifact.repository}, which may hold
 * a qits-projects row id on old rows (see {@code ArtifactGraph.RepositoryNames}); the name is the
 * publish convention and spells the repository directly.
 */
@ApplicationScoped
public class DeployedPacts {

  /** The groupId every pact artifact of ours is published under. */
  public static final String GROUP_ID = "eu.wohlben.qits";

  /** Between the consumer and the provider in a pact artifactId. */
  static final String INFIX = "-pacts-";

  /**
   * Whether a maven coordinate ({@code groupId:artifactId}) is a pact jar of ours, {@code
   * eu.wohlben.qits:<consumer>-pacts-<provider>} with both halves non-empty. {@link
   * ArtifactGraph#carrierProducers} reads it so a pin of a pact jar never carries its consumer's
   * image or daemon (qits-3769).
   */
  public static boolean isPactArtifact(String name) {
    String prefix = GROUP_ID + ":";
    if (name == null || !name.startsWith(prefix)) {
      return false;
    }
    String artifactId = name.substring(prefix.length());
    int at = artifactId.indexOf(INFIX);
    return at > 0 && at + INFIX.length() < artifactId.length();
  }

  @Inject MaintenanceStore store;

  @Inject DeployedVersions deployed;

  @Inject ArtifactGraph graph;

  @Inject ReleasedPactProviders released;

  /**
   * The answer for one provider repository.
   *
   * @throws BadRequestException when no provider is named
   * @throws eu.wohlben.qits.maintenance.error.DeploymentsUnansweredException when qits-deployments
   *     cannot say what serves
   */
  public DeployedPactsDto of(String provider) {
    return of(provider, this::deployedByRepository);
  }

  /**
   * {@link #of(String)}, with the deployed versions handed in — for {@code UserflowTraces}
   * (qits-3316), which asks about many providers in one answer and must ask qits-deployments once.
   * {@code deployed} is asked only when the provider has a pact row, as {@link #of(String)} does.
   *
   * @param deployed {@link #deployedByRepository}, or a memo of it
   */
  public DeployedPactsDto of(
      String provider, java.util.function.Supplier<Map<String, Set<String>>> deployed) {
    String name = provider == null ? "" : provider.trim();
    if (name.isEmpty()) {
      throw new BadRequestException("provider names the provider repository, and is required");
    }
    Map<String, NavigableSet<String>> pactVersions = pactVersionsByConsumer(name);
    if (pactVersions.isEmpty()) {
      return new DeployedPactsDto(name, List.of());
    }
    Map<String, Set<String>> deployedByRepository = deployed.get();

    // consumer -> pact version -> deployed versions; both keys sorted, which IS the answer's order.
    Map<String, Map<String, Set<String>>> picked = new TreeMap<>();
    pactVersions.forEach(
        (consumer, versions) -> {
          Map<String, List<String>> declared = null;
          for (String version : deployedByRepository.getOrDefault(consumer, Set.of())) {
            if (!Calver.isCalver(version)) {
              continue;
            }
            String pact = versions.floor(version);
            if (pact == null) {
              continue;
            }
            if (declared == null) {
              declared = released.stored(consumer);
            }
            if (!stillDeclared(consumer, version, name, declared)) {
              continue;
            }
            picked
                .computeIfAbsent(consumer, key -> new TreeMap<>(Calver.ORDER))
                .computeIfAbsent(pact, key -> new TreeSet<>(Calver.ORDER.reversed()))
                .add(version);
          }
        });

    List<DeployedPactDto> pacts = new ArrayList<>();
    picked.forEach(
        (consumer, byPact) ->
            byPact.forEach(
                (pact, versions) ->
                    pacts.add(
                        new DeployedPactDto(
                            consumer,
                            GROUP_ID,
                            consumer + INFIX + name,
                            pact,
                            List.copyOf(versions)))));
    return new DeployedPactsDto(name, List.copyOf(pacts));
  }

  /**
   * Every provider repository some pact row names, sorted: the text after {@code -pacts-} in every
   * maven {@code eu.wohlben.qits:<consumer>-pacts-<provider>} in {@code mt_artifact} — what {@code
   * Inventory.pins} asks {@link #of(String, java.util.function.Supplier)} about (qits-3748).
   *
   * <p>A name holding the infix twice yields a provider per occurrence: which split is the real one
   * cannot be read off the name, and asking about one provider too many costs a store read and
   * answers nothing, since {@link #of} only lists a consumer qits-deployments serves.
   */
  public List<String> providers() {
    String prefix = GROUP_ID + ":";
    Set<String> providers = new TreeSet<>();
    for (String name : store.artifactNamesContaining(Ecosystem.MAVEN, INFIX)) {
      if (!name.startsWith(prefix)) {
        continue;
      }
      String artifactId = name.substring(prefix.length());
      for (int at = artifactId.indexOf(INFIX); at > 0; at = artifactId.indexOf(INFIX, at + 1)) {
        String provider = artifactId.substring(at + INFIX.length());
        if (!provider.isBlank()) {
          providers.add(provider);
        }
      }
    }
    return List.copyOf(providers);
  }

  /**
   * Whether the consumer's release {@code version} still declares its pact against the provider
   * (qits-3183): a release that dropped it publishes no jar, so the floor above still found the
   * last one. A release that could not be read keeps the pact — see {@link ReleasedPactProviders}.
   */
  private boolean stillDeclared(
      String consumer, String version, String provider, Map<String, List<String>> declared) {
    return released
        .of(consumer, version, declared)
        .map(providers -> providers.contains(provider))
        .orElse(true);
  }

  /**
   * Every published calver of every non-retired consumer's pact against the provider, by consumer.
   *
   * <p>A consumer whose {@code mt_repository} row is {@link RepositoryStatus#retired retired}
   * ({@code ARCHIVED}, {@code ABSENT}, or {@code UNDECLARED}) is excluded (qits-3743).
   */
  private Map<String, NavigableSet<String>> pactVersionsByConsumer(String provider) {
    List<MtRepository> repositories = store.repositories();
    RepositoryNames names = RepositoryNames.from(repositories);
    java.util.Set<String> retired = new java.util.HashSet<>();
    for (MtRepository row : repositories) {
      if (row.name != null && RepositoryStatus.retired(row.status)) {
        retired.add(row.name);
      }
    }
    String prefix = GROUP_ID + ":";
    String suffix = INFIX + provider;
    Map<String, NavigableSet<String>> byConsumer = new TreeMap<>();
    for (MtArtifact row : store.artifactsNamedWithSuffix(Ecosystem.MAVEN, suffix)) {
      if (!row.name.startsWith(prefix) || !Calver.isCalver(row.version)) {
        continue;
      }
      String consumer = row.name.substring(prefix.length(), row.name.length() - suffix.length());
      if (consumer.isEmpty()) {
        continue;
      }
      if (retired.contains(consumer)) {
        continue;
      }
      String resolvedOwner = row.repository == null ? null : names.of(row.repository);
      if (resolvedOwner != null && retired.contains(resolvedOwner)) {
        continue;
      }
      byConsumer.computeIfAbsent(consumer, key -> new TreeSet<>(Calver.ORDER)).add(row.version);
    }
    return byConsumer;
  }

  /**
   * The deployed and rollback versions of every repository, through the applications it produces:
   * a repository that two applications are built from serves the versions of both — and, unioned
   * in, every version another repository's pin carries an image of (qits-3673; see the class
   * javadoc, "Images a pin carries").
   *
   * @throws eu.wohlben.qits.maintenance.error.DeploymentsUnansweredException when qits-deployments
   *     cannot say what serves
   */
  public Map<String, Set<String>> deployedByRepository() {
    return deployedByRepository(deployed.byApplication());
  }

  /**
   * {@link #deployedByRepository()}, from a {@link DeployedVersions#byApplication} the caller has
   * already read — for {@code Inventory.pins} (qits-3748), which reads it for its own guards and
   * must not ask qits-deployments twice in one answer.
   */
  public Map<String, Set<String>> deployedByRepository(Map<String, Set<String>> byApplication) {
    Map<String, Set<String>> byRepository = new TreeMap<>();
    graph
        .applicationProducers()
        .forEach(
            (application, repositories) -> {
              Set<String> versions = byApplication.get(application);
              if (versions == null || versions.isEmpty()) {
                return;
              }
              for (String repository : repositories) {
                byRepository.computeIfAbsent(repository, key -> new TreeSet<>()).addAll(versions);
              }
            });
    pinCarriedImages()
        .forEach(
            (repository, versions) ->
                byRepository.computeIfAbsent(repository, key -> new TreeSet<>()).addAll(versions));
    return byRepository;
  }

  /**
   * Producing repository to every version of it a stored pin carries an image at: the GC
   * keep-set's walk ({@link CarriedArtifacts#byProducer}) over the internal pins, kept where that
   * release published a docker artifact.
   */
  private Map<String, Set<String>> pinCarriedImages() {
    List<PinSourceDto.ArtifactPinDto> pins = new ArrayList<>();
    for (MtPin pin : store.allPins()) {
      if (PendingChanges.kindOf(pin) == PinKind.INTERNAL) {
        pins.add(
            new PinSourceDto.ArtifactPinDto(
                pin.ecosystem, pin.name, pin.version, pin.repository, pin.manifestPath, null));
      }
    }
    if (pins.isEmpty()) {
      return Map.of();
    }
    Map<String, Set<String>> byRepository = new TreeMap<>();
    CarriedArtifacts.byProducer(pins, graph.carrierProducers(), graph::imagesReleasedWith)
        .forEach(
            (repository, byVersion) ->
                byVersion.forEach(
                    (version, images) -> {
                      if (!images.isEmpty()) {
                        byRepository
                            .computeIfAbsent(repository, key -> new TreeSet<>())
                            .add(version);
                      }
                    }));
    return byRepository;
  }
}

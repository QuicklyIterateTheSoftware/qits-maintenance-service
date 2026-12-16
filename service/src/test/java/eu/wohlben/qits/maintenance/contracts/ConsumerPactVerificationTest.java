package eu.wohlben.qits.maintenance.contracts;

import static org.junit.jupiter.api.Assertions.fail;

import au.com.dius.pact.core.model.Interaction;
import au.com.dius.pact.core.model.Pact;
import au.com.dius.pact.core.model.ProviderState;
import au.com.dius.pact.provider.ProviderResponse;
import au.com.dius.pact.provider.junit5.HttpTestTarget;
import au.com.dius.pact.provider.junit5.PactVerificationContext;
import au.com.dius.pact.provider.junit5.PactVerificationInvocationContextProvider;
import au.com.dius.pact.provider.junitsupport.Provider;
import au.com.dius.pact.provider.junitsupport.State;
import au.com.dius.pact.provider.junitsupport.loader.PactSource;
import eu.wohlben.qits.maintenance.api.SuiteBearers;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.net.URL;
import java.util.List;
import java.util.Map;
import org.apache.hc.core5.http.HttpRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestTemplate;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * <b>Verifies every consumer's pact against the running provider</b>, the way qits-projects-service
 * does.
 *
 * <p>The pacts come off the test classpath: each consumer publishes its pact as a jar holding
 * {@code pacts/<consumer>_qits-maintenance-service.json} (repository names on both sides), this repo
 * pins that jar as a test dependency, and qits-maintenance bumps the pin when the consumer releases
 * a changed pact. {@link ClasspathPactLoader} finds them all.
 *
 * <p><b>Pinned today: qits-projects-service</b> ({@code
 * qits-projects-service-pacts-qits-maintenance-service}), <b>qits-artifacts-goservice</b> ({@code
 * qits-artifacts-goservice-pacts-qits-maintenance-service}, the pins it reads),
 * <b>qits-orchestrator-service</b> ({@code qits-orchestrator-service-pacts-qits-maintenance-service},
 * the pins its GC schedule reads) <b>and the qits CLI</b> ({@code
 * qits-platform-access-monorepo-pacts-qits-maintenance-service}: bumps and release-request automations),
 * ticket qits-1149. {@link
 * ClasspathPactLoader#REQUIRED} is true, so a classpath that lost its pinned pacts fails rather than
 * verifying nothing.
 *
 * <p>Each interaction runs against this {@code @QuarkusTest} application over real HTTP, as the
 * {@code %test} synthetic user — exactly as {@link GoldenMasterRecordingTest}'s calls run. Every
 * {@code @State} method delegates to {@link ProviderStates}; {@link #target} fails an unknown state,
 * and an interaction without {@code comments.references.qits-call} or {@code qits-trigger}.
 *
 * <p><b>A pinned pact that is wrong is named in {@link #KNOWN_WRONG}, by its jar's version</b>, and
 * its interaction is reported as skipped with the reason — never answered by bending the provider
 * to it. The entry is for that version alone: the bump that carries the consumer's fix verifies the
 * interaction for real, and a bump that does not fix it goes red here, which is the point.
 */
@QuarkusTest
@Provider(ConsumerPactVerificationTest.PROVIDER)
@PactSource(ClasspathPactLoader.class)
class ConsumerPactVerificationTest {

  /** The provider's name in a pact: the repository name, not the application name. */
  static final String PROVIDER = "qits-maintenance-service";

  static {
    // pact-jvm reports usage metrics over the network unless told not to; a test never should.
    System.setProperty("pact_do_not_track", "true");
  }

  /** A pinned pact interaction this provider cannot honour, and why: the consumer must fix it. */
  record KnownWrong(String consumer, String version, String description, String reason) {

    boolean names(Pact pact, Interaction interaction) {
      return consumer.equals(pact.getConsumer().getName())
          && description.equals(interaction.getDescription())
          && String.valueOf(pact.getSource()).contains("/" + version + "/");
    }
  }

  /**
   * Retired Java release-request automation interactions still carried by qits-projects-service's
   * 2026.1201.221321 pact: qits-maintenance removed the automation engine in qits-3382, while the
   * Java release code in qits-projects-service stays until epic qits-3369 retires it.
   */
  private static final String RETIRED_PROJECTS_REASON =
      "Java release-request automations retired in qits-3382; qits-projects-service retires in"
          + " epic qits-3369";

  static final List<KnownWrong> KNOWN_WRONG =
      List.of(
          new KnownWrong(
              "qits-projects-service",
              "2026.1201.221321",
              "AutomationRefresh.attempt (unattended): triggerReleaseRequestAutomations",
              RETIRED_PROJECTS_REASON),
          new KnownWrong(
              "qits-projects-service",
              "2026.1201.221321",
              "AutomationRefresh.attempt: listReleaseRequestAutomations",
              RETIRED_PROJECTS_REASON),
          new KnownWrong(
              "qits-projects-service",
              "2026.1201.221321",
              "AutomationRefresh.attempt: triggerReleaseRequestAutomations",
              RETIRED_PROJECTS_REASON),
          new KnownWrong(
              "qits-projects-service",
              "2026.1201.221321",
              "approveReleaseRequest: listAutomationKinds",
              RETIRED_PROJECTS_REASON),
          new KnownWrong(
              "qits-projects-service",
              "2026.1201.221321",
              "rerunReleaseRequestAutomation: runReleaseRequestAutomation",
              RETIRED_PROJECTS_REASON));

  @Inject ProviderStates states;

  @TestHTTPResource("/")
  URL base;

  @BeforeEach
  void target(PactVerificationContext context, Pact pact, Interaction interaction) {
    String consumer = pact.getConsumer().getName();
    for (KnownWrong wrong : KNOWN_WRONG) {
      if (wrong.names(pact, interaction)) {
        Assumptions.abort(
            consumer + " " + wrong.version() + " '" + interaction.getDescription() + "': "
                + wrong.reason());
      }
    }
    for (ProviderState state : interaction.getProviderStates()) {
      if (!states.names().contains(state.getName())) {
        fail(
            "Consumer '"
                + consumer
                + "' needs the provider state '"
                + state.getName()
                + "' (interaction '"
                + interaction.getDescription()
                + "'), which qits-maintenance does not answer for — it answers for "
                + states.names());
      }
    }
    var references = interaction.getComments().get("references");
    for (String key : List.of("qits-call", "qits-trigger")) {
      if (references == null || !references.isObject() || !references.asObject().has(key)) {
        fail(
            "Consumer '"
                + consumer
                + "' interaction '"
                + interaction.getDescription()
                + "' carries no comments.references."
                + key);
      }
    }
    context.setTarget(new CallerTarget(base.getHost(), base.getPort(), consumer));
  }

  /**
   * The target, naming the caller of an interaction that carries no bearer (epic qits-543,
   * qits-1365) rather than leaning on a forward-auth dev user: a platform service sends its own
   * {@code qits:system} bearer, anything else — a frontend, the CLI — a signed-in operator's.
   */
  static final class CallerTarget extends HttpTestTarget {

    private final String consumer;

    CallerTarget(String host, int port, String consumer) {
      super(host, port);
      this.consumer = consumer;
    }

    @Override
    public ProviderResponse executeInteraction(Object client, Object request) {
      if (request instanceof HttpRequest http && !http.containsHeader("Authorization")) {
        http.setHeader("Authorization", callerOf(consumer));
      }
      return super.executeInteraction(client, request);
    }
  }

  /** The bearer a consumer's bearer-less interaction stands for, by what kind of consumer it is. */
  static String callerOf(String consumer) {
    return consumer.endsWith("-service")
        ? SuiteBearers.bearer(consumer, "qits:system")
        : SuiteBearers.operator();
  }

  @TestTemplate
  @ExtendWith(PactVerificationInvocationContextProvider.class)
  void consumerPactHolds(PactVerificationContext context) {
    context.verifyInteraction();
  }

  // --- the states: each one line into the registry -------------------------------------------

  @AfterEach
  void cleanUp() {
    states.cleanUp();
  }

  @State(ProviderStates.PENDING_BUMPS)
  Map<String, String> pendingBumps() {
    return states.params(ProviderStates.PENDING_BUMPS);
  }

  @State(ProviderStates.NO_PENDING_BUMPS)
  Map<String, String> noPendingBumps() {
    return states.params(ProviderStates.NO_PENDING_BUMPS);
  }

  @State(ProviderStates.MANIFESTS_THAT_PIN_ARTIFACTS)
  Map<String, String> manifestsThatPinArtifacts() {
    return states.params(ProviderStates.MANIFESTS_THAT_PIN_ARTIFACTS);
  }

  @State(ProviderStates.A_REPOSITORY_WITH_DOWNSTREAM_COMPONENTS)
  Map<String, String> aRepositoryWithDownstreamComponents() {
    return states.params(ProviderStates.A_REPOSITORY_WITH_DOWNSTREAM_COMPONENTS);
  }

  @State(ProviderStates.A_REPOSITORY_WHOSE_MANIFESTS_PIN_GOLDEN_MASTERS)
  Map<String, String> aRepositoryWhoseManifestsPinGoldenMasters() {
    return states.params(ProviderStates.A_REPOSITORY_WHOSE_MANIFESTS_PIN_GOLDEN_MASTERS);
  }

  @State(ProviderStates.A_PROVIDER_WHOSE_DEPLOYED_CONSUMERS_PUBLISH_PACTS)
  Map<String, String> aProviderWhoseDeployedConsumersPublishPacts() {
    return states.params(ProviderStates.A_PROVIDER_WHOSE_DEPLOYED_CONSUMERS_PUBLISH_PACTS);
  }

  @State(ProviderStates.A_PROVIDER_WHOSE_DEPLOYED_CONSUMERS_CALL_IT)
  Map<String, String> aProviderWhoseDeployedConsumersCallIt() {
    return states.params(ProviderStates.A_PROVIDER_WHOSE_DEPLOYED_CONSUMERS_CALL_IT);
  }

  @State(ProviderStates.A_CONSUMER_WHOSE_UI_INTERACTION_REACHES_TWO_PROVIDERS_AND_AN_EVENT)
  Map<String, String> aConsumerWhoseUiInteractionReachesTwoProvidersAndAnEvent() {
    return states.params(
        ProviderStates.A_CONSUMER_WHOSE_UI_INTERACTION_REACHES_TWO_PROVIDERS_AND_AN_EVENT);
  }

  @State(ProviderStates.BUMPS_OWED_TO_A_REPOSITORY)
  Map<String, String> bumpsOwedToARepository() {
    return states.params(ProviderStates.BUMPS_OWED_TO_A_REPOSITORY);
  }

  @State(ProviderStates.NOTHING_OWED_A_BUMP)
  Map<String, String> nothingOwedABump() {
    return states.params(ProviderStates.NOTHING_OWED_A_BUMP);
  }

  @State(ProviderStates.BUMPS_HELD_AND_BLOCKED)
  Map<String, String> bumpsHeldAndBlocked() {
    return states.params(ProviderStates.BUMPS_HELD_AND_BLOCKED);
  }

  @State(ProviderStates.A_STORED_SBOM_CHECK_REPORT)
  Map<String, String> aStoredSbomCheckReport() {
    return states.params(ProviderStates.A_STORED_SBOM_CHECK_REPORT);
  }

  @State(ProviderStates.A_FINISHED_SCAN)
  Map<String, String> aFinishedScan() {
    return states.params(ProviderStates.A_FINISHED_SCAN);
  }

  @State(ProviderStates.A_CATALOGUE_WIDE_SCAN)
  Map<String, String> aCatalogueWideScan() {
    return states.params(ProviderStates.A_CATALOGUE_WIDE_SCAN);
  }

  @State(ProviderStates.DEPENDENCIES_OF_A_PROJECT_SOME_BEHIND)
  Map<String, String> dependenciesOfAProjectSomeBehind() {
    return states.params(ProviderStates.DEPENDENCIES_OF_A_PROJECT_SOME_BEHIND);
  }

  @State(ProviderStates.EXTERNAL_DEPENDENCIES_OF_A_PROJECT_SOME_BEHIND)
  Map<String, String> externalDependenciesOfAProjectSomeBehind() {
    return states.params(ProviderStates.EXTERNAL_DEPENDENCIES_OF_A_PROJECT_SOME_BEHIND);
  }

  @State(ProviderStates.NO_DEPENDENCIES)
  Map<String, String> noDependencies() {
    return states.params(ProviderStates.NO_DEPENDENCIES);
  }

  @State(ProviderStates.NO_EXTERNAL_DEPENDENCIES)
  Map<String, String> noExternalDependencies() {
    return states.params(ProviderStates.NO_EXTERNAL_DEPENDENCIES);
  }

  @State(ProviderStates.RELEASED_ARTIFACTS_SOME_BEHIND)
  Map<String, String> releasedArtifactsSomeBehind() {
    return states.params(ProviderStates.RELEASED_ARTIFACTS_SOME_BEHIND);
  }

  @State(ProviderStates.AN_EXTERNAL_PACKAGE_OUR_RELEASES_EMBED)
  Map<String, String> anExternalPackageOurReleasesEmbed() {
    return states.params(ProviderStates.AN_EXTERNAL_PACKAGE_OUR_RELEASES_EMBED);
  }

  @State(ProviderStates.NO_RELEASED_ARTIFACTS)
  Map<String, String> noReleasedArtifacts() {
    return states.params(ProviderStates.NO_RELEASED_ARTIFACTS);
  }

  @State(ProviderStates.AN_ARTIFACT_RELEASED_IN_SEVERAL_VERSIONS)
  Map<String, String> anArtifactReleasedInSeveralVersions() {
    return states.params(ProviderStates.AN_ARTIFACT_RELEASED_IN_SEVERAL_VERSIONS);
  }

  @State(ProviderStates.DEPENDENCIES_MATCHING_A_GLOB_SOME_BEHIND)
  Map<String, String> dependenciesMatchingAGlobSomeBehind() {
    return states.params(ProviderStates.DEPENDENCIES_MATCHING_A_GLOB_SOME_BEHIND);
  }

  @State(ProviderStates.EXTERNAL_DEPENDENCIES_MATCHING_A_GLOB_SOME_BEHIND)
  Map<String, String> externalDependenciesMatchingAGlobSomeBehind() {
    return states.params(ProviderStates.EXTERNAL_DEPENDENCIES_MATCHING_A_GLOB_SOME_BEHIND);
  }

  @State(ProviderStates.NO_DEPENDENCIES_MATCHING_A_GLOB)
  Map<String, String> noDependenciesMatchingAGlob() {
    return states.params(ProviderStates.NO_DEPENDENCIES_MATCHING_A_GLOB);
  }

  @State(ProviderStates.NO_EXTERNAL_DEPENDENCIES_MATCHING_A_GLOB)
  Map<String, String> noExternalDependenciesMatchingAGlob() {
    return states.params(ProviderStates.NO_EXTERNAL_DEPENDENCIES_MATCHING_A_GLOB);
  }

  @State(ProviderStates.A_RELEASE_SOME_CONSUMERS_ADOPTED)
  Map<String, String> aReleaseSomeConsumersAdopted() {
    return states.params(ProviderStates.A_RELEASE_SOME_CONSUMERS_ADOPTED);
  }

  @State(ProviderStates.A_RELEASE_NOBODY_CONSUMES)
  Map<String, String> aReleaseNobodyConsumes() {
    return states.params(ProviderStates.A_RELEASE_NOBODY_CONSUMES);
  }

  @State(ProviderStates.RELEASED_LIBRARIES_SOME_ADOPTED)
  Map<String, String> releasedLibrariesSomeAdopted() {
    return states.params(ProviderStates.RELEASED_LIBRARIES_SOME_ADOPTED);
  }

  @State(ProviderStates.A_BUMP_THAT_CHANGED_NOTHING)
  Map<String, String> aBumpThatChangedNothing() {
    return states.params(ProviderStates.A_BUMP_THAT_CHANGED_NOTHING);
  }

  @State(ProviderStates.A_BUMP_THAT_RECORDED_ITS_DEPENDENCY_CHANGES)
  Map<String, String> aBumpThatRecordedItsDependencyChanges() {
    return states.params(ProviderStates.A_BUMP_THAT_RECORDED_ITS_DEPENDENCY_CHANGES);
  }

  @State(ProviderStates.A_FAILED_BUMP)
  Map<String, String> aFailedBump() {
    return states.params(ProviderStates.A_FAILED_BUMP);
  }

  @State(ProviderStates.NO_SUCH_BUMP)
  Map<String, String> noSuchBump() {
    return states.params(ProviderStates.NO_SUCH_BUMP);
  }

  @State(ProviderStates.A_REPOSITORY_WITH_PINS_AND_BUMPS)
  Map<String, String> aRepositoryWithPinsAndBumps() {
    return states.params(ProviderStates.A_REPOSITORY_WITH_PINS_AND_BUMPS);
  }

  @State(ProviderStates.A_REPOSITORY_WITH_NOTHING_PINNED)
  Map<String, String> aRepositoryWithNothingPinned() {
    return states.params(ProviderStates.A_REPOSITORY_WITH_NOTHING_PINNED);
  }

  @State(ProviderStates.NO_SUCH_REPOSITORY)
  Map<String, String> noSuchRepository() {
    return states.params(ProviderStates.NO_SUCH_REPOSITORY);
  }

  @State(ProviderStates.A_REPOSITORY_WITH_ARCHIVE_BLOCKERS)
  Map<String, String> aRepositoryWithArchiveBlockers() {
    return states.params(ProviderStates.A_REPOSITORY_WITH_ARCHIVE_BLOCKERS);
  }

}

package eu.wohlben.qits.maintenance.contracts;

import static io.restassured.RestAssured.given;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import eu.wohlben.qits.maintenance.api.SuiteBearers;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * <b>Records qits-maintenance's provider golden masters</b> — {@code golden-masters/} at the repository
 * root, the source of the published golden-master artifact consumers write their pacts against.
 *
 * <p>For each (state, operation) pair in {@link #INTERACTIONS} it runs the state ({@link
 * ProviderStates}), calls the endpoint through REST-assured as the {@code %test} dev user, keeps
 * only the list entries the state created, freezes ids, instants and unique tokens ({@link
 * Freezer}) and renders {@code golden-masters/<state-slug>/<operationId>.json}; then it renders
 * {@code golden-masters/index.json} describing all of them.
 *
 * <p>It <b>compares by default</b> and fails with a unified diff per differing file — including a
 * committed {@code .json} no interaction produces any more. {@code -Dgolden.update=true} (or {@code
 * QITS_GOLDEN_UPDATE=true}) rewrites instead, and deletes such stale files; see {@link
 * GoldenFiles}.
 */
@QuarkusTest
class GoldenMasterRecordingTest {

  static final int FORMAT_VERSION = 1;
  static final String PROVIDER = "qits-maintenance";

  /**
   * One recorded interaction.
   *
   * @param listFilteredTo the array (a {@code $.a.b} path) reduced to the entries the state created,
   *     or null — the index's {@code frozen.listFilteredTo}
   * @param sortedBy for an array the provider answers in no guaranteed order: {@code
   *     <$.path-to-array>:<field.path in each entry>}, sorted by that field's (seed-fixed) value
   *     before freezing, so ids are numbered in a stable order. Null when the order is the
   *     provider's own.
   * @param query the query, apart from the path; a value that is exactly {@code {param}} is
   *     expanded from the state's params and recorded unexpanded
   * @param requestBody the JSON a write sends, recorded into the index as the operation's {@code
   *     body}; null for a read and for a write whose operation takes no body (the served openapi
   *     says which, and the recording fails on a mismatch). A {@code {param}} in it is expanded from
   *     the state's params, and recorded unexpanded
   */
  record Interaction(
      String state,
      String operationId,
      String method,
      String path,
      Map<String, String> query,
      int status,
      String listFilteredTo,
      String sortedBy,
      List<String> dropped,
      String requestBody) {

    /** An interaction with no query, nothing dropped and no body. */
    Interaction(
        String state,
        String operationId,
        String method,
        String path,
        int status,
        String listFilteredTo,
        String sortedBy) {
      this(
          state, operationId, method, path, Map.of(), status, listFilteredTo, sortedBy, List.of(),
          null);
    }

    /** A read: no body, nothing dropped. */
    static Interaction read(
        String state, String operationId, String path, Map<String, String> query, String filter) {
      return new Interaction(
          state, operationId, "GET", path, query, 200, filter, null, List.of(), null);
    }

    /** A write. */
    static Interaction write(
        String state, String operationId, String path, int status, String requestBody) {
      return new Interaction(
          state, operationId, "POST", path, Map.of(), status, null, null, List.of(), requestBody);
    }
  }

  private static final String AUTOMATIONS =
      "/maintenance/api/release-requests/{requestId}/automations";

  /**
   * The pending bumps as the bumps menu asks for them: the newest 20, of every repository, filtered
   * to the state's own bumps; one of them in full; the estate reads qits-artifacts,
   * qits-orchestrator and qits-projects make; and a release request's automations as qits-projects
   * and the CLI settle, read and re-run them; and every other operation the landing app SDK and
   * qits-maintenance-frontend call, so each one has a golden master (qits-1930).
   */
  static final List<Interaction> INTERACTIONS =
      List.of(
          new Interaction(
              ProviderStates.PENDING_BUMPS,
              "listPendingBumps",
              "GET",
              "/maintenance/api/bumps/pending",
              Map.of("limit", "20"),
              200,
              "$.bumps",
              null,
              List.of(),
              null),
          new Interaction(
              ProviderStates.NO_PENDING_BUMPS,
              "listPendingBumps",
              "GET",
              "/maintenance/api/bumps/pending",
              Map.of("limit", "20"),
              200,
              "$.bumps",
              null,
              List.of(),
              null),
          Interaction.read(
              ProviderStates.PENDING_BUMPS,
              "getBump",
              "/maintenance/api/bumps/{releasedBumpId}",
              Map.of(),
              null),
          // The landing app's bump page (qits-2332): an automation that changed nothing, one that
          // failed with its failing step, and an id that names no bump.
          Interaction.read(
              ProviderStates.A_BUMP_THAT_CHANGED_NOTHING,
              "getBump",
              "/maintenance/api/bumps/{bumpId}",
              Map.of(),
              null),
          Interaction.read(
              ProviderStates.A_FAILED_BUMP,
              "getBump",
              "/maintenance/api/bumps/{bumpId}",
              Map.of(),
              null),
          // What each bump commit moved (qits-2994): one commit asked for by its sha, its internal
          // pin with the releases, requests and tickets it pulled in, and its external pin.
          Interaction.read(
              ProviderStates.A_BUMP_THAT_RECORDED_ITS_DEPENDENCY_CHANGES,
              "listDependencyChanges",
              "/maintenance/api/dependency-changes",
              Map.of("sha", "{sha}"),
              null),
          new Interaction(
              ProviderStates.NO_SUCH_BUMP,
              "getBump",
              "GET",
              "/maintenance/api/bumps/{bumpId}",
              Map.of(),
              404,
              null,
              null,
              List.of(),
              null),
          // The landing app's repository page (qits-2334): the four reads it makes by name, for a
          // repository with everything on it, one with nothing, and a name with no repository.
          new Interaction(
              ProviderStates.A_REPOSITORY_WITH_PINS_AND_BUMPS,
              "getRepository",
              "GET",
              "/maintenance/api/repositories/{repoName}",
              Map.of(),
              200,
              null,
              null,
              List.of(),
              null),
          Interaction.read(
              ProviderStates.A_REPOSITORY_WITH_PINS_AND_BUMPS,
              "listBumps",
              "/maintenance/api/bumps",
              Map.of("repository", "{repoName}", "limit", "20"),
              null),
          Interaction.read(
              ProviderStates.A_REPOSITORY_WITH_PINS_AND_BUMPS,
              "listRepositoryDependents",
              "/maintenance/api/repositories/{repoName}/dependents",
              Map.of(),
              null),
          Interaction.read(
              ProviderStates.A_REPOSITORY_WITH_PINS_AND_BUMPS,
              "getRepositoryDownstream",
              "/maintenance/api/repositories/{repoName}/downstream",
              Map.of(),
              null),
          new Interaction(
              ProviderStates.A_REPOSITORY_WITH_NOTHING_PINNED,
              "getRepository",
              "GET",
              "/maintenance/api/repositories/{repoName}",
              Map.of(),
              200,
              null,
              null,
              List.of(),
              null),
          Interaction.read(
              ProviderStates.A_REPOSITORY_WITH_NOTHING_PINNED,
              "listBumps",
              "/maintenance/api/bumps",
              Map.of("repository", "{repoName}", "limit", "20"),
              null),
          Interaction.read(
              ProviderStates.A_REPOSITORY_WITH_NOTHING_PINNED,
              "listRepositoryDependents",
              "/maintenance/api/repositories/{repoName}/dependents",
              Map.of(),
              null),
          Interaction.read(
              ProviderStates.A_REPOSITORY_WITH_NOTHING_PINNED,
              "getRepositoryDownstream",
              "/maintenance/api/repositories/{repoName}/downstream",
              Map.of(),
              null),
          Interaction.read(
              ProviderStates.A_REPOSITORY_WITH_NOTHING_PINNED,
              "getRepositoryArchiveBlockers",
              "/maintenance/api/repositories/{repoName}/archive-blockers",
              Map.of(),
              null),
          Interaction.read(
              ProviderStates.A_REPOSITORY_WITH_ARCHIVE_BLOCKERS,
              "getRepositoryArchiveBlockers",
              "/maintenance/api/repositories/{repoName}/archive-blockers",
              Map.of(),
              null),
          new Interaction(
              ProviderStates.NO_SUCH_REPOSITORY,
              "getRepository",
              "GET",
              "/maintenance/api/repositories/{repoName}",
              Map.of(),
              404,
              null,
              null,
              List.of(),
              null),
          Interaction.read(
              ProviderStates.NO_SUCH_REPOSITORY,
              "listBumps",
              "/maintenance/api/bumps",
              Map.of("repository", "{repoName}", "limit", "20"),
              null),
          Interaction.read(
              ProviderStates.NO_SUCH_REPOSITORY,
              "listRepositoryDependents",
              "/maintenance/api/repositories/{repoName}/dependents",
              Map.of(),
              null),
          Interaction.read(
              ProviderStates.NO_SUCH_REPOSITORY,
              "getRepositoryDownstream",
              "/maintenance/api/repositories/{repoName}/downstream",
              Map.of(),
              null),
          Interaction.read(
              ProviderStates.MANIFESTS_THAT_PIN_ARTIFACTS,
              "listDependencyPins",
              "/maintenance/api/pins",
              Map.of(),
              null),
          // qits-orchestrator reads this for qits-mirror's eviction keep-set (qits-2253).
          Interaction.read(
              ProviderStates.MANIFESTS_THAT_PIN_ARTIFACTS,
              "listImagePins",
              "/maintenance/api/pins/images",
              Map.of(),
              null),
          // qits-projects' ContractChangeSource reads this to see a consumer's pins[]
          // (HttpDownstreamPins.pinsOf, epic qits-1038).
          Interaction.read(
              ProviderStates.A_REPOSITORY_WHOSE_MANIFESTS_PIN_GOLDEN_MASTERS,
              "getRepository",
              "/maintenance/api/repositories/{repoName}",
              Map.of(),
              null),
          Interaction.read(
              ProviderStates.A_REPOSITORY_WITH_DOWNSTREAM_COMPONENTS,
              "getRepositoryDownstream",
              "/maintenance/api/repositories/{repositoryId}/downstream",
              Map.of(),
              null),
          // What qits-projects posts on every fold (HttpReleaseRequestAutomations.request).
          Interaction.write(
              ProviderStates.A_RELEASE_REQUEST_WITH_AUTOMATIONS,
              "triggerReleaseRequestAutomations",
              AUTOMATIONS,
              200,
              "{\"repository\":\"{repoName}\",\"foldSha\":\"{foldSha}\","
                  + "\"previousFoldSha\":null,\"changedSincePrevious\":null,"
                  + "\"sourceBranches\":[\"{branch}\"],\"workItem\":null,"
                  + "\"backingBranch\":\"{backingBranch}\",\"qualifiedId\":\"{qualifiedId}\"}"),
          Interaction.read(
              ProviderStates.A_RELEASE_REQUEST_WITH_AUTOMATIONS,
              "listReleaseRequestAutomations",
              AUTOMATIONS,
              Map.of("foldSha", "{foldSha}"),
              null),
          // qits-projects' re-run names the repository (HttpReleaseRequestAutomations.rerun)…
          Interaction.write(
              ProviderStates.A_RELEASE_REQUEST_WITH_A_FAILED_AUTOMATION,
              "runReleaseRequestAutomation",
              AUTOMATIONS + "/{kind}/runs",
              202,
              "{\"workItem\":null,\"repository\":\"{repoName}\"}"),
          // …the CLI's names nothing: the repository is the one the request's rows name…
          Interaction.write(
              ProviderStates.A_RELEASE_REQUEST_WITH_AN_AUTOMATION_TO_RERUN,
              "runReleaseRequestAutomation",
              AUTOMATIONS + "/{kind}/runs",
              202,
              "{}"),
          // …or only the work item, under --work-item (MaintenanceApi.runAutomation).
          Interaction.write(
              ProviderStates.A_RELEASE_REQUEST_WITH_AN_AUTOMATION_TO_RERUN_FOR_A_WORK_ITEM,
              "runReleaseRequestAutomation",
              AUTOMATIONS + "/{kind}/runs",
              202,
              "{\"workItem\":\"{workItem}\"}"),
          // The CLI's `qits maintenance automations` without --fold: the newest fold, no query.
          Interaction.read(
              ProviderStates.A_RELEASE_REQUEST_WITH_AUTOMATIONS_AT_ITS_NEWEST_FOLD,
              "listReleaseRequestAutomations",
              AUTOMATIONS,
              Map.of(),
              null),
          // The automation kinds catalogue (epic qits-1038): qits-projects' AutomationContentSource
          // reads it to open approval requirements from a kind's own declaration.
          Interaction.read(
              ProviderStates.THE_AUTOMATION_KINDS_CATALOGUE,
              "listAutomationKinds",
              "/maintenance/api/automations/kinds",
              Map.of(),
              null),
          // The CLI's provider release gate (qits-1765): which consumer pact versions the
          // deployed and rollback versions of each consumer were built against.
          Interaction.read(
              ProviderStates.A_PROVIDER_WHOSE_DEPLOYED_CONSUMERS_PUBLISH_PACTS,
              "listDeployedPacts",
              "/maintenance/api/deployed-pacts",
              Map.of("provider", "{provider}"),
              null),
          // What those pacts ask of the provider (qits-2702): qits-toggles' retirement run reads
          // which slugs a deployed consumer still evaluates.
          Interaction.read(
              ProviderStates.A_PROVIDER_WHOSE_DEPLOYED_CONSUMERS_CALL_IT,
              "listDeployedPactInteractions",
              "/maintenance/api/deployed-pacts/interactions",
              Map.of("provider", "{provider}"),
              null),
          // Where a consumer's UI interactions reach (qits-3316): the landing app's trace page and
          // `qits userflows trace`.
          Interaction.read(
              ProviderStates.A_CONSUMER_WHOSE_UI_INTERACTION_REACHES_TWO_PROVIDERS_AND_AN_EVENT,
              "listUserflowTraces",
              "/maintenance/api/userflows/traces",
              Map.of("consumer", "{consumer}"),
              null),
          // Every other operation (qits-1930): the landing app SDK, and qits-maintenance-frontend
          // through its MaintenanceApi.
          // The adoption journey of one release (MaintenanceApi.adoptionByRelease).
          Interaction.read(
              ProviderStates.A_REPOSITORY_WITH_DOWNSTREAM_COMPONENTS,
              "getAdoptionByRelease",
              "/maintenance/api/adoption/by-release",
              Map.of("repository", "{repoName}", "version", "2026.905.1"),
              null),
          // The landing app's adoption page (qits-2333): a journey some adopters took and others owe,
          // two levels deep with a merge, and a release nothing consumes.
          Interaction.read(
              ProviderStates.A_RELEASE_SOME_CONSUMERS_ADOPTED,
              "getAdoptionByRelease",
              "/maintenance/api/adoption/by-release",
              Map.of("repository", "{repoName}", "version", "{version}"),
              null),
          Interaction.read(
              ProviderStates.A_RELEASE_NOBODY_CONSUMES,
              "getAdoptionByRelease",
              "/maintenance/api/adoption/by-release",
              Map.of("repository", "{repoName}", "version", "{version}"),
              null),
          // The Components page's library tiles (qits-3653): how far each library's newest release
          // got adopted, one project's.
          Interaction.read(
              ProviderStates.RELEASED_LIBRARIES_SOME_ADOPTED,
              "listLatestAdoption",
              "/maintenance/api/adoption/latest",
              Map.of("project", "{projectId}"),
              null),
          // Every artifact this platform publishes (MaintenanceApi.artifacts); one row per name.
          new Interaction(
              ProviderStates.MANIFESTS_THAT_PIN_ARTIFACTS,
              "listArtifacts",
              "GET",
              "/maintenance/api/artifacts",
              200,
              null,
              "$:name"),
          // The landing app SDK's ingestArtifactSbom: read one released artifact's sbom now.
          Interaction.write(
              ProviderStates.MANIFESTS_THAT_PIN_ARTIFACTS,
              "ingestArtifactSbom",
              "/maintenance/api/artifacts/ingest",
              202,
              "{\"ecosystem\":\"maven\",\"name\":\"eu.wohlben.qits:qits-eventstream\","
                  + "\"version\":\"2026.811.1\"}"),
          // One repository's newest bumps (MaintenanceApi.bumps).
          Interaction.read(
              ProviderStates.PENDING_BUMPS,
              "listBumps",
              "/maintenance/api/bumps",
              Map.of("repository", "contract-service", "limit", "20"),
              "$"),
          // The dispatcher's standing (qits-1696): what an agent reads about a stuck bump.
          Interaction.read(
              ProviderStates.BUMPS_OWED_TO_A_REPOSITORY,
              "getBumpStanding",
              "/maintenance/api/bumps/standing",
              Map.of(),
              null),
          // The dependencies page (MaintenanceApi.dependencies), unfiltered; one row per name.
          new Interaction(
              ProviderStates.MANIFESTS_THAT_PIN_ARTIFACTS,
              "listDependencies",
              "GET",
              "/maintenance/api/dependencies",
              200,
              null,
              "$:name"),
          // Who embeds one dependency (MaintenanceApi.artifactDependents).
          Interaction.read(
              ProviderStates.MANIFESTS_THAT_PIN_ARTIFACTS,
              "listDependencyDependents",
              "/maintenance/api/dependencies/dependents",
              Map.of("ecosystem", "maven", "name", "eu.wohlben.qits:qits-eventstream"),
              null),
          // What this service remembers about a release request it opened (qits-1954).
          Interaction.read(
              ProviderStates.A_RELEASE_REQUEST_THIS_SERVICE_OPENED,
              "getReleaseRequestMemory",
              "/maintenance/api/release-requests/{requestId}",
              Map.of(),
              null),
          // The repositories page (MaintenanceApi.repositories); one row per name.
          new Interaction(
              ProviderStates.A_REPOSITORY_WITH_DOWNSTREAM_COMPONENTS,
              "listRepositories",
              "GET",
              "/maintenance/api/repositories",
              200,
              null,
              "$:name"),
          // Who embeds what one repository publishes (MaintenanceApi.repositoryDependents).
          Interaction.read(
              ProviderStates.A_REPOSITORY_WITH_DOWNSTREAM_COMPONENTS,
              "listRepositoryDependents",
              "/maintenance/api/repositories/{repoName}/dependents",
              Map.of(),
              null),
          // The SBOM check's report and its button, as the landing app SDK reads and presses them.
          Interaction.read(
              ProviderStates.A_STORED_SBOM_CHECK_REPORT,
              "getSbomCheckReport",
              "/maintenance/api/sbom-check",
              Map.of(),
              null),
          new Interaction(
              ProviderStates.A_STORED_SBOM_CHECK_REPORT,
              "runSbomCheck",
              "POST",
              "/maintenance/api/sbom-check/runs",
              Map.of(),
              202,
              null,
              null,
              List.of(),
              null),
          // The scan button (MaintenanceApi.startScan) and the scan it is followed through.
          Interaction.write(
              ProviderStates.A_FINISHED_SCAN,
              "requestScan",
              "/maintenance/api/scans",
              202,
              "{\"scope\":\"INTERNAL\",\"repository\":\"{repoName}\"}"),
          Interaction.read(
              ProviderStates.A_FINISHED_SCAN,
              "getScan",
              "/maintenance/api/scans/{scanId}",
              Map.of(),
              null),
          // The orchestrator's scan process (qits-2490): it requests whole-catalogue scans, with
          // no repository named.
          Interaction.write(
              ProviderStates.A_CATALOGUE_WIDE_SCAN,
              "requestScan",
              "/maintenance/api/scans",
              202,
              "{\"scope\":\"INTERNAL\"}"),
          Interaction.read(
              ProviderStates.A_CATALOGUE_WIDE_SCAN,
              "getScan",
              "/maintenance/api/scans/{scanId}",
              Map.of(),
              null),
          // The landing app's maintenance page (qits-2317): one project's repositories and the
          // dependencies they pin, of each kind; one row per name. The EXTERNAL read is kept under
          // a state of its own, since a state records one answer per operation.
          new Interaction(
              ProviderStates.DEPENDENCIES_OF_A_PROJECT_SOME_BEHIND,
              "listRepositories",
              "GET",
              "/maintenance/api/repositories",
              Map.of(),
              200,
              null,
              "$:name",
              List.of(),
              null),
          new Interaction(
              ProviderStates.DEPENDENCIES_OF_A_PROJECT_SOME_BEHIND,
              "listDependencies",
              "GET",
              "/maintenance/api/dependencies",
              Map.of("kind", "INTERNAL"),
              200,
              null,
              "$:name",
              List.of(),
              null),
          new Interaction(
              ProviderStates.EXTERNAL_DEPENDENCIES_OF_A_PROJECT_SOME_BEHIND,
              "listDependencies",
              "GET",
              "/maintenance/api/dependencies",
              Map.of("kind", "EXTERNAL"),
              200,
              null,
              "$:name",
              List.of(),
              null),
          new Interaction(
              ProviderStates.NO_DEPENDENCIES,
              "listRepositories",
              "GET",
              "/maintenance/api/repositories",
              Map.of(),
              200,
              null,
              "$:name",
              List.of(),
              null),
          new Interaction(
              ProviderStates.NO_DEPENDENCIES,
              "listDependencies",
              "GET",
              "/maintenance/api/dependencies",
              Map.of("kind", "INTERNAL"),
              200,
              null,
              "$:name",
              List.of(),
              null),
          new Interaction(
              ProviderStates.NO_EXTERNAL_DEPENDENCIES,
              "listDependencies",
              "GET",
              "/maintenance/api/dependencies",
              Map.of("kind", "EXTERNAL"),
              200,
              null,
              "$:name",
              List.of(),
              null),
          // The same page's name search (qits-2331): the dependencies of each kind whose name the
          // glob matches as a whole, and a glob matching none over a populated inventory.
          new Interaction(
              ProviderStates.DEPENDENCIES_MATCHING_A_GLOB_SOME_BEHIND,
              "listRepositories",
              "GET",
              "/maintenance/api/repositories",
              Map.of(),
              200,
              null,
              "$:name",
              List.of(),
              null),
          new Interaction(
              ProviderStates.DEPENDENCIES_MATCHING_A_GLOB_SOME_BEHIND,
              "listDependencies",
              "GET",
              "/maintenance/api/dependencies",
              Map.of("kind", "INTERNAL", "name", ProviderStates.MATCHING_GLOB),
              200,
              null,
              "$:name",
              List.of(),
              null),
          new Interaction(
              ProviderStates.EXTERNAL_DEPENDENCIES_MATCHING_A_GLOB_SOME_BEHIND,
              "listDependencies",
              "GET",
              "/maintenance/api/dependencies",
              Map.of("kind", "EXTERNAL", "name", ProviderStates.MATCHING_GLOB),
              200,
              null,
              "$:name",
              List.of(),
              null),
          new Interaction(
              ProviderStates.NO_DEPENDENCIES_MATCHING_A_GLOB,
              "listRepositories",
              "GET",
              "/maintenance/api/repositories",
              Map.of(),
              200,
              null,
              "$:name",
              List.of(),
              null),
          new Interaction(
              ProviderStates.NO_DEPENDENCIES_MATCHING_A_GLOB,
              "listDependencies",
              "GET",
              "/maintenance/api/dependencies",
              Map.of("kind", "INTERNAL", "name", ProviderStates.UNMATCHED_GLOB),
              200,
              null,
              "$:name",
              List.of(),
              null),
          new Interaction(
              ProviderStates.NO_EXTERNAL_DEPENDENCIES_MATCHING_A_GLOB,
              "listDependencies",
              "GET",
              "/maintenance/api/dependencies",
              Map.of("kind", "EXTERNAL", "name", ProviderStates.UNMATCHED_GLOB),
              200,
              null,
              "$:name",
              List.of(),
              null),
          // The landing app's artifacts page (qits-2330): what the project's repositories released,
          // one row per name, and who embeds the one artifact some of its dependents are behind on.
          new Interaction(
              ProviderStates.RELEASED_ARTIFACTS_SOME_BEHIND,
              "listRepositories",
              "GET",
              "/maintenance/api/repositories",
              Map.of(),
              200,
              null,
              "$:name",
              List.of(),
              null),
          new Interaction(
              ProviderStates.RELEASED_ARTIFACTS_SOME_BEHIND,
              "listArtifacts",
              "GET",
              "/maintenance/api/artifacts",
              Map.of(),
              200,
              null,
              "$:name",
              List.of(),
              null),
          Interaction.read(
              ProviderStates.RELEASED_ARTIFACTS_SOME_BEHIND,
              "listDependencyDependents",
              "/maintenance/api/dependencies/dependents",
              Map.of("ecosystem", "maven", "name", "eu.wohlben.qits:contract-core"),
              null),
          new Interaction(
              ProviderStates.NO_RELEASED_ARTIFACTS,
              "listRepositories",
              "GET",
              "/maintenance/api/repositories",
              Map.of(),
              200,
              null,
              "$:name",
              List.of(),
              null),
          new Interaction(
              ProviderStates.NO_RELEASED_ARTIFACTS,
              "listArtifacts",
              "GET",
              "/maintenance/api/artifacts",
              Map.of(),
              200,
              null,
              "$:name",
              List.of(),
              null),
          Interaction.read(
              ProviderStates.NO_RELEASED_ARTIFACTS,
              "listDependencyDependents",
              "/maintenance/api/dependencies/dependents",
              Map.of("ecosystem", "maven", "name", "eu.wohlben.qits:contract-core"),
              null),
          // The landing app's maven and npm package pages (qits-2490): every version of one
          // artifact with its sbom status, newest first, and an artifact nothing released.
          Interaction.read(
              ProviderStates.AN_ARTIFACT_RELEASED_IN_SEVERAL_VERSIONS,
              "listArtifactVersions",
              "/maintenance/api/artifacts/versions",
              Map.of("ecosystem", "{ecosystem}", "name", "{name}"),
              null),
          Interaction.read(
              ProviderStates.NO_RELEASED_ARTIFACTS,
              "listArtifactVersions",
              "/maintenance/api/artifacts/versions",
              Map.of("ecosystem", "maven", "name", "eu.wohlben.qits:contract-core"),
              null),
          // The landing app's mirror package page (qits-2488): who embeds and who pins left-pad.
          Interaction.read(
              ProviderStates.AN_EXTERNAL_PACKAGE_OUR_RELEASES_EMBED,
              "listDependencyDependents",
              "/maintenance/api/dependencies/dependents",
              Map.of("ecosystem", "npm", "name", ProviderStates.EMBEDDED_PACKAGE),
              null),
          new Interaction(
              ProviderStates.AN_EXTERNAL_PACKAGE_OUR_RELEASES_EMBED,
              "listDependencies",
              "GET",
              "/maintenance/api/dependencies",
              Map.of("kind", "EXTERNAL", "name", ProviderStates.EMBEDDED_PACKAGE),
              200,
              null,
              "$:name",
              List.of(),
              null));

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Pattern TEMPLATE_PARAM = Pattern.compile("\\{([^}]+)}");

  /** A {@code {param}} inside a JSON body: a name in braces, which JSON's own braces never are. */
  private static final Pattern BODY_PARAM = Pattern.compile("\\{([A-Za-z][A-Za-z0-9]*)}");

  @Inject ProviderStates states;

  /**
   * The committed index's frozen params, slug → param → frozen value: what pins a param's frozen id
   * numbers ({@link Freezer#seed(Map, Map)}), read once before recording.
   */
  private Map<String, Map<String, String>> committedParams = Map.of();

  @Test
  void goldenMastersMatchTheProvider() throws IOException {
    Path dir = GoldenFiles.repositoryRoot().resolve("golden-masters");
    boolean update = GoldenFiles.updating();
    List<String> failures = new ArrayList<>();
    Set<String> written = new TreeSet<>();

    // slug -> recorded state, sorted by slug; operations sorted by operationId below
    Map<String, ObjectNode> indexStates = new TreeMap<>();
    Map<String, Map<String, ObjectNode>> indexOperations = new TreeMap<>();

    committedParams = committedParams(dir.resolve("index.json"));
    Set<String> takesBody = operationsTakingABody();
    for (Interaction interaction : INTERACTIONS) {
      if ((interaction.requestBody() != null) != takesBody.contains(interaction.operationId())) {
        failures.add(
            interaction.operationId()
                + (interaction.requestBody() != null
                    ? " takes no request body, but the recording sends one: record null."
                    : " takes a request body, but the recording sends none."));
      }
      Recorded recorded = record(interaction);
      String slug = ProviderStates.slug(interaction.state());
      String file = slug + "/" + interaction.operationId() + ".json";

      ObjectNode state = indexStates.get(slug);
      if (state == null) {
        state = JsonNodeFactory.instance.objectNode();
        state.put("name", interaction.state());
        state.put("slug", slug);
        state.set("params", recorded.params());
        state.set("dependsOn", JsonNodeFactory.instance.arrayNode());
        indexStates.put(slug, state);
      } else if (!state.get("params").equals(recorded.params())) {
        failures.add("State '" + interaction.state() + "' froze to different params per operation");
      }

      ObjectNode operation = JsonNodeFactory.instance.objectNode();
      operation.put("operationId", interaction.operationId());
      operation.put("method", interaction.method());
      operation.put("path", interaction.path());
      if (!interaction.query().isEmpty()) {
        ObjectNode query = operation.putObject("query");
        new TreeMap<>(interaction.query()).forEach(query::put);
      }
      if (interaction.requestBody() != null) {
        operation.set("body", JSON.readTree(interaction.requestBody()));
      }
      operation.put("status", interaction.status());
      operation.put("file", file);
      ObjectNode frozen = operation.putObject("frozen");
      frozen.set("ids", strings(recorded.freezer().idPaths()));
      frozen.set("instants", strings(recorded.freezer().instantPaths()));
      frozen.set("strings", strings(recorded.freezer().stringPaths()));
      if (interaction.listFilteredTo() == null) {
        frozen.putNull("listFilteredTo");
      } else {
        frozen.put("listFilteredTo", interaction.listFilteredTo());
      }
      if (indexOperations
              .computeIfAbsent(slug, k -> new TreeMap<>())
              .put(interaction.operationId(), operation)
          != null) {
        failures.add("Duplicate interaction " + file);
      }

      written.add(file);
      check(dir.resolve(file), GoldenJson.render(recorded.body()), update, failures);
    }

    ObjectNode index = JsonNodeFactory.instance.objectNode();
    index.put("formatVersion", FORMAT_VERSION);
    index.put("provider", PROVIDER);
    ArrayNode stateArray = index.putArray("states");
    indexStates.forEach(
        (slug, state) -> {
          ArrayNode operations = state.putArray("operations");
          indexOperations.get(slug).values().forEach(operations::add);
          stateArray.add(state);
        });
    written.add("index.json");
    check(dir.resolve("index.json"), GoldenJson.render(index), update, failures);

    for (String stale : committedJson(dir)) {
      if (written.contains(stale)) {
        continue;
      }
      if (update) {
        Files.delete(dir.resolve(stale));
      } else {
        failures.add(
            dir.resolve(stale)
                + " is committed but no interaction records it any more — rerun with"
                + " -Dgolden.update=true to delete it.");
      }
    }

    if (!failures.isEmpty()) {
      throw new AssertionError(String.join("\n\n", failures));
    }
  }

  private static void check(Path golden, String actual, boolean update, List<String> failures) {
    String failure = GoldenFiles.check(golden, actual, update, UnaryOperator.identity());
    if (failure != null) {
      failures.add(failure);
    }
  }

  /** One interaction's frozen answer, its frozen params and what was frozen where. */
  record Recorded(JsonNode body, ObjectNode params, Freezer freezer) {}

  private Recorded record(Interaction interaction) throws IOException {
    ProviderStates.Setup setup = states.setUp(interaction.state());
    try {
      return recordIn(interaction, setup);
    } finally {
      states.cleanUp();
    }
  }

  private Recorded recordIn(Interaction interaction, ProviderStates.Setup setup) throws IOException {
    Map<String, String> params = setup.params();

    Map<String, String> query = new TreeMap<>();
    interaction.query().forEach((k, v) -> query.put(k, expand(v, params, TEMPLATE_PARAM)));
    // A recorded call names no caller of its own, so the suite names one rather than leaning on a
    // forward-auth dev user (epic qits-543, qits-1365): a signed-in operator, whom every door here
    // admits. The header is sent, not recorded, so the golden master stays the consumer's shape.
    var request = given().header("Authorization", SuiteBearers.operator()).queryParams(query);
    if (interaction.requestBody() != null) {
      request =
          request
              .contentType("application/json")
              .body(expand(interaction.requestBody(), params, BODY_PARAM));
    } else {
      // As a browser sends a body-less call: RestAssured would otherwise add a form content type.
      request = request.noContentType();
    }
    Response response =
        request.when().request(interaction.method(), expand(interaction.path(), params));
    String raw = response.asString();
    if (response.statusCode() != interaction.status()) {
      throw new AssertionError(
          interaction.method()
              + " "
              + interaction.path()
              + " in state '"
              + interaction.state()
              + "' answered "
              + response.statusCode()
              + ", expected "
              + interaction.status()
              + ": "
              + raw);
    }
    JsonNode body = JSON.readTree(raw);
    if (body.isObject()) {
      interaction.dropped().forEach(((ObjectNode) body)::remove);
    }
    body = recordable(body, interaction, params.values(), setup.uniqueTokens());

    Freezer freezer =
        new Freezer()
            .seed(
                params,
                committedParams.getOrDefault(ProviderStates.slug(interaction.state()), Map.of()))
            .uniqueTokens(setup.uniqueTokens());
    ObjectNode frozenParams = JsonNodeFactory.instance.objectNode();
    params.forEach((k, v) -> frozenParams.put(k, freezer.freezeParam(v)));
    return new Recorded(freezer.freeze(body), frozenParams, freezer);
  }

  /**
   * The answer reduced to what the state controls: the {@code listFilteredTo} array keeps only the
   * entries mentioning an id the state created (its param values), and a {@code sortedBy} array is
   * put in seed order — by the field's value with the state's unique tokens blanked out, since a
   * random token would otherwise decide where its entry sorts. Package-private for the machinery
   * test.
   */
  static JsonNode recordable(
      JsonNode body,
      Interaction interaction,
      Collection<String> createdIds,
      Collection<String> uniqueTokens) {
    JsonNode out = body.deepCopy();
    if (interaction.listFilteredTo() != null) {
      ArrayNode list = array(out, interaction.listFilteredTo());
      ArrayNode kept = JsonNodeFactory.instance.arrayNode();
      for (JsonNode entry : list) {
        String text = entry.toString();
        if (createdIds.stream().anyMatch(text::contains)) {
          kept.add(entry);
        }
      }
      list.removeAll();
      list.addAll(kept);
    }
    if (interaction.sortedBy() != null) {
      String[] parts = interaction.sortedBy().split(":", 2);
      ArrayNode list = array(out, parts[0]);
      List<JsonNode> entries = new ArrayList<>();
      list.forEach(entries::add);
      String[] field = parts[1].split("\\.");
      entries.sort(
          Comparator.comparing(
              entry -> {
                JsonNode node = entry;
                for (String f : field) {
                  node = node.path(f);
                }
                String key = node.asText();
                for (String token : uniqueTokens) {
                  key = key.replace(token, "");
                }
                return key;
              }));
      list.removeAll();
      list.addAll(entries);
    }
    return out;
  }

  /** The array at a {@code $.a.b} path, or the root itself at {@code $}. */
  private static ArrayNode array(JsonNode root, String path) {
    if (path.equals("$")) {
      if (!root.isArray()) {
        throw new IllegalStateException("$ is not an array in " + root);
      }
      return (ArrayNode) root;
    }
    if (!path.startsWith("$.")) {
      throw new IllegalArgumentException("Only $.a.b paths are supported: " + path);
    }
    JsonNode node = root;
    for (String segment : path.substring(2).split("\\.")) {
      node = node.path(segment);
    }
    if (!node.isArray()) {
      throw new IllegalStateException(path + " is not an array in " + root);
    }
    return (ArrayNode) node;
  }

  private static String expand(String template, Map<String, String> params) {
    return expand(template, params, TEMPLATE_PARAM);
  }

  private static String expand(String template, Map<String, String> params, Pattern pattern) {
    Matcher m = pattern.matcher(template);
    StringBuilder out = new StringBuilder();
    while (m.find()) {
      String value = params.get(m.group(1));
      if (value == null) {
        throw new IllegalStateException(
            "Path " + template + " names {" + m.group(1) + "}, which the state does not return");
      }
      m.appendReplacement(out, Matcher.quoteReplacement(value));
    }
    m.appendTail(out);
    return out.toString();
  }

  /** The operationIds whose operation declares a request body, read off the served openapi. */
  private static Set<String> operationsTakingABody() throws IOException {
    JsonNode paths =
        JSON.readTree(
                given()
                    .when()
                    .get("/maintenance/q/openapi?format=json")
                    .then()
                    .statusCode(200)
                    .extract()
                    .asString())
            .path("paths");
    Set<String> ids = new TreeSet<>();
    paths.forEach(
        path ->
            path.forEach(
                operation -> {
                  if (operation.has("operationId") && operation.has("requestBody")) {
                    ids.add(operation.get("operationId").asText());
                  }
                }));
    return ids;
  }

  private static ArrayNode strings(List<String> values) {
    ArrayNode out = JsonNodeFactory.instance.arrayNode();
    values.forEach(out::add);
    return out;
  }

  /**
   * slug → frozen params of every state in the committed index ({@code states[].slug}, {@code
   * states[].params}); empty when there is no index yet.
   */
  static Map<String, Map<String, String>> committedParams(Path index) throws IOException {
    if (!Files.isRegularFile(index)) {
      return Map.of();
    }
    Map<String, Map<String, String>> out = new TreeMap<>();
    for (JsonNode state : JSON.readTree(index.toFile()).path("states")) {
      Map<String, String> params = new TreeMap<>();
      state.path("params").fields().forEachRemaining(p -> params.put(p.getKey(), p.getValue().asText()));
      out.put(state.path("slug").asText(), params);
    }
    return out;
  }

  /** Every committed {@code .json} under the directory, relative and {@code /}-separated. */
  private static List<String> committedJson(Path dir) throws IOException {
    if (!Files.isDirectory(dir)) {
      return List.of();
    }
    try (Stream<Path> files = Files.walk(dir)) {
      return files
          .filter(Files::isRegularFile)
          .filter(p -> p.getFileName().toString().endsWith(".json"))
          .map(p -> dir.relativize(p).toString().replace('\\', '/'))
          .sorted()
          .toList();
    }
  }
}

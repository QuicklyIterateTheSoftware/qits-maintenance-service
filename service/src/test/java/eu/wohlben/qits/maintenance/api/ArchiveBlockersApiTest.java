package eu.wohlben.qits.maintenance.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;

import eu.wohlben.qits.bootstrap.graph.Ecosystem;
import eu.wohlben.qits.bootstrap.graph.manifest.ParsedPin;
import eu.wohlben.qits.maintenance.manifest.GroupConfig;
import eu.wohlben.qits.maintenance.model.GroupSource;
import eu.wohlben.qits.maintenance.model.PinKind;
import eu.wohlben.qits.maintenance.model.RepositoryStatus;
import eu.wohlben.qits.maintenance.persistence.MaintenanceStore;
import eu.wohlben.qits.maintenance.work.WorkQueue;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@code GET /maintenance/api/repositories/{name}/archive-blockers} (qits-3743): live non-wrapper
 * repositories that declare a pact toward or pin an internal artifact of the target repository.
 */
@QuarkusTest
class ArchiveBlockersApiTest {

  private static final String TARGET = "qits-target-service";
  private static final String TARGET_ID = "cat-target-1";
  private static final String CLIENT_JAR = "eu.wohlben.qits:qits-target-client";
  private static final String COMMON_JAR = "eu.wohlben.qits:qits-target-common";

  @Inject MaintenanceStore store;

  @Inject InventoryReset inventory;

  @Inject WorkQueue queue;

  @BeforeEach
  void reset() {
    queue.awaitIdle(Duration.ofSeconds(30));
    inventory.clear();
  }

  @Test
  void listsLiveNonWrapperBlockersSortedWithPactsAndPinsAndAcceptsCatalogId() {
    Instant now = Instant.now();
    repo(TARGET, TARGET_ID, "SERVICE", RepositoryStatus.OK, List.of(pin(Ecosystem.MAVEN, CLIENT_JAR)));
    store.upsertArtifact(Ecosystem.MAVEN, CLIENT_JAR, "2026.1201.1", TARGET, now);
    store.upsertArtifact(Ecosystem.MAVEN, COMMON_JAR, "2026.1201.1", TARGET, now);

    // Blocker 1: pact only
    repo("qits-alpha-service", "cat-alpha", "SERVICE", RepositoryStatus.OK, List.of());
    store.replacePactEdges("qits-alpha-service", List.of(TARGET));

    // Blocker 2: both pact and two pins (one repeated across two manifests -> deduplicated & sorted)
    repo(
        "qits-beta-service",
        "cat-beta",
        "SERVICE",
        RepositoryStatus.OK,
        List.of(
            pin(Ecosystem.MAVEN, COMMON_JAR, "pom.xml"),
            pin(Ecosystem.MAVEN, CLIENT_JAR, "pom.xml"),
            pin(Ecosystem.MAVEN, CLIENT_JAR, "service/pom.xml")));
    store.replacePactEdges("qits-beta-service", List.of(TARGET));

    // Blocker 3: pin only
    repo(
        "qits-gamma-service",
        "cat-gamma",
        "SERVICE",
        RepositoryStatus.OK,
        List.of(pin(Ecosystem.MAVEN, CLIENT_JAR)));

    // Excluded: PROJECT wrapper gitlink-pinning TARGET
    repo(
        "qits-qits",
        "cat-wrapper",
        "PROJECT",
        RepositoryStatus.OK,
        List.of(
            ParsedPin.of(
                Ecosystem.GITLINK,
                "components/qits-target/" + TARGET,
                TARGET,
                "abc123",
                null,
                "gitlink:components/qits-target/" + TARGET)));

    // Excluded: retired repositories (ARCHIVED, ABSENT, UNDECLARED)
    repo(
        "qits-archived-service",
        "cat-archived",
        "SERVICE",
        RepositoryStatus.ARCHIVED,
        List.of(pin(Ecosystem.MAVEN, CLIENT_JAR)));
    store.replacePactEdges("qits-archived-service", List.of(TARGET));
    repo(
        "qits-absent-service",
        "cat-absent",
        "SERVICE",
        RepositoryStatus.ABSENT,
        List.of(pin(Ecosystem.MAVEN, CLIENT_JAR)));
    repo(
        "qits-undeclared-service",
        "cat-undeclared",
        "SERVICE",
        RepositoryStatus.UNDECLARED,
        List.of(pin(Ecosystem.MAVEN, CLIENT_JAR)));

    // Excluded: TARGET itself
    store.replacePactEdges(TARGET, List.of(TARGET));

    for (String lookup : new String[] {TARGET, TARGET_ID}) {
      given()
          .header("Authorization", SuiteBearers.operator())
          .when()
          .get("/maintenance/api/repositories/{name}/archive-blockers", lookup)
          .then()
          .statusCode(200)
          .body("repository", equalTo(TARGET))
          .body("blocked", is(true))
          .body("blockers", hasSize(3))
          .body("blockers[0].repository", equalTo("qits-alpha-service"))
          .body("blockers[0].pacts", is(true))
          .body("blockers[0].pins", empty())
          .body("blockers[1].repository", equalTo("qits-beta-service"))
          .body("blockers[1].pacts", is(true))
          .body("blockers[1].pins", contains(CLIENT_JAR, COMMON_JAR))
          .body("blockers[2].repository", equalTo("qits-gamma-service"))
          .body("blockers[2].pacts", is(false))
          .body("blockers[2].pins", contains(CLIENT_JAR));
    }
  }

  @Test
  void liveServiceGitlinkPinningAFrontendBlocksArchivingWhileWrapperDoesNot() {
    String frontend = "qits-foo-frontend";
    repo(frontend, "cat-fe", "FRONTEND", RepositoryStatus.OK, List.of());
    repo(
        "qits-foo-service",
        "cat-svc",
        "SERVICE",
        RepositoryStatus.OK,
        List.of(
            ParsedPin.of(
                Ecosystem.GITLINK,
                "service/src/main/webui",
                frontend,
                "abc123",
                null,
                "gitlink:service/src/main/webui")));
    repo(
        "qits-qits",
        "cat-wrapper",
        "PROJECT",
        RepositoryStatus.OK,
        List.of(
            ParsedPin.of(
                Ecosystem.GITLINK,
                "components/qits-foo/" + frontend,
                frontend,
                "abc123",
                null,
                "gitlink:components/qits-foo/" + frontend)));

    given()
        .header("Authorization", SuiteBearers.platform())
        .when()
        .get("/maintenance/api/repositories/{name}/archive-blockers", frontend)
        .then()
        .statusCode(200)
        .body("repository", equalTo(frontend))
        .body("blocked", is(true))
        .body("blockers", hasSize(1))
        .body("blockers[0].repository", equalTo("qits-foo-service"))
        .body("blockers[0].pacts", is(false))
        .body("blockers[0].pins", contains(frontend));
  }

  @Test
  void unblockedAndUnknownRepositoriesReturnBlockedFalse() {
    repo(TARGET, TARGET_ID, "SERVICE", RepositoryStatus.OK, List.of());

    for (String lookup : new String[] {TARGET, "qits-unknown-service"}) {
      given()
          .header("Authorization", SuiteBearers.operator())
          .when()
          .get("/maintenance/api/repositories/{name}/archive-blockers", lookup)
          .then()
          .statusCode(200)
          .body("repository", equalTo(lookup))
          .body("blocked", is(false))
          .body("blockers", empty());
    }
  }

  @Test
  void enforcesAllowedRoles() {
    for (String role :
        new String[] {
          "qits:admin",
          "qits:admin-agent",
          "qits:desk-admin",
          "qits:desk",
          "qits:system",
          "qits:agent"
        }) {
      given()
          .header("Authorization", SuiteBearers.bearer("caller", role))
          .when()
          .get("/maintenance/api/repositories/{name}/archive-blockers", TARGET)
          .then()
          .statusCode(200);
    }
    given()
        .header("Authorization", SuiteBearers.bearer("reader", "qits:reader"))
        .when()
        .get("/maintenance/api/repositories/{name}/archive-blockers", TARGET)
        .then()
        .statusCode(403);
  }

  private void repo(
      String name,
      String catalogId,
      String archetype,
      RepositoryStatus status,
      List<ParsedPin> pins) {
    store.replaceInventory(
        name,
        Fixture.PROJECT,
        catalogId,
        archetype,
        "main",
        status,
        "sha-1",
        null,
        pins,
        List.of(GroupConfig.Group.ofKind("dependencies", PinKind.INTERNAL)),
        GroupSource.DEFAULT,
        p -> PinKind.INTERNAL,
        Instant.now());
  }

  private static ParsedPin pin(Ecosystem ecosystem, String name) {
    return pin(ecosystem, name, "pom.xml");
  }

  private static ParsedPin pin(Ecosystem ecosystem, String name, String manifest) {
    return ParsedPin.of(ecosystem, manifest, name, "2026.1201.1", null, "dependency:" + name);
  }
}

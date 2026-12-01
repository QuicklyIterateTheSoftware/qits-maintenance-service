package eu.wohlben.qits.maintenance.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;

import eu.wohlben.qits.maintenance.dto.SkippedVersionDto;
import eu.wohlben.qits.maintenance.entity.MtBump;
import eu.wohlben.qits.maintenance.model.BumpMode;
import eu.wohlben.qits.maintenance.persistence.MaintenanceStore;
import eu.wohlben.qits.maintenance.persistence.MaintenanceStore.BumpDependency;
import eu.wohlben.qits.maintenance.work.WorkQueue;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@code GET /dependency-changes?sha=} (qits-2994): each asked commit a bump pushed, with what that
 * bump recorded; the newest finished bump where two pushed one commit; an unknown sha left out; and
 * a call naming no sha, too many or a malformed one refused.
 */
@QuarkusTest
class DependencyChangesApiTest {

  private static final String URL = "/maintenance/api/dependency-changes";

  private static final String SHA = "abcdef0123456789abcdef0123456789abcdef01";

  private static final String OTHER_SHA = "0123456789abcdef0123456789abcdef01234567";

  private static final String UNKNOWN_SHA = "ffffffffffffffffffffffffffffffffffffffff";

  @Inject MaintenanceStore store;

  @Inject InventoryReset inventory;

  @Inject WorkQueue queue;

  @BeforeEach
  void reset() {
    queue.awaitIdle(Duration.ofSeconds(30));
    inventory.clear();
  }

  private static RequestSpecification agent() {
    return given().header("Authorization", SuiteBearers.bearer("dyn-workspace-agent", "qits:agent"));
  }

  private UUID bump(String repository, String sha, Instant finishedAt) {
    UUID id = UUID.randomUUID();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              MtBump row = new MtBump();
              row.id = id;
              row.repository = repository;
              row.groupName = "dependency-bump";
              row.mode = BumpMode.AUTOMATION.name();
              row.automationKind = "dependency-bump";
              row.branch = "maintenance/automations/dependency-bump/" + id;
              row.environment = "dev";
              row.trigger = "FOLD";
              row.status = "SUCCEEDED";
              row.changes = "[]";
              row.startedAt = finishedAt.minusSeconds(60);
              row.finishedAt = finishedAt;
              row.resultSha = sha;
              row.persist();
            });
    return id;
  }

  private static BumpDependency internal(String to, List<SkippedVersionDto> versions) {
    return new BumpDependency(
        "maven",
        "service/pom.xml",
        "eu.wohlben.qits:qits-eventstream",
        "2026.811.1",
        to,
        "qits-eventstream",
        versions);
  }

  @Test
  void eachAskedCommitIsAnsweredByTheNewestBumpThatPushedIt() {
    Instant now = Instant.parse("2026-12-01T10:00:00Z");
    UUID older = bump("qits-projects-service", SHA, now.minusSeconds(3600));
    UUID newer = bump("qits-projects-service", SHA, now);
    UUID other = bump("qits-ci-service", OTHER_SHA, now);
    store.replaceBumpDependencies(older, List.of(internal("2026.815.1", List.of())));
    store.replaceBumpDependencies(
        newer,
        List.of(
            internal(
                "2026.821.3",
                List.of(
                    new SkippedVersionDto(
                        "2026.821.3", "qits-eventstream-rr-821", List.of("qits-821"), true))),
            new BumpDependency(
                "maven", "pom.xml", "io.quarkus.platform:quarkus-bom", "3.40.0", "3.40.1", null,
                List.of())));

    agent()
        .queryParam("sha", OTHER_SHA)
        .queryParam("sha", UNKNOWN_SHA)
        .queryParam("sha", SHA.toUpperCase())
        .when()
        .get(URL)
        .then()
        .statusCode(200)
        .body("commits", hasSize(2))
        .body("commits[0].sha", equalTo(OTHER_SHA))
        .body("commits[0].bumpId", equalTo(other.toString()))
        .body("commits[0].repository", equalTo("qits-ci-service"))
        .body("commits[0].dependencies", hasSize(0))
        .body("commits[1].sha", equalTo(SHA))
        .body("commits[1].bumpId", equalTo(newer.toString()))
        .body("commits[1].branch", equalTo("maintenance/automations/dependency-bump/" + newer))
        .body("commits[1].dependencies", hasSize(2))
        .body("commits[1].dependencies[0].ecosystem", equalTo("maven"))
        .body("commits[1].dependencies[0].manifestPath", equalTo("service/pom.xml"))
        .body("commits[1].dependencies[0].from", equalTo("2026.811.1"))
        .body("commits[1].dependencies[0].to", equalTo("2026.821.3"))
        .body("commits[1].dependencies[0].upstreamRepository", equalTo("qits-eventstream"))
        .body("commits[1].dependencies[0].versions[0].version", equalTo("2026.821.3"))
        .body(
            "commits[1].dependencies[0].versions[0].releaseRequestQualifiedId",
            equalTo("qits-eventstream-rr-821"))
        .body("commits[1].dependencies[0].versions[0].tickets", contains("qits-821"))
        .body("commits[1].dependencies[0].versions[0].ticketsRead", equalTo(true))
        .body("commits[1].dependencies[1].name", equalTo("io.quarkus.platform:quarkus-bom"))
        .body("commits[1].dependencies[1].upstreamRepository", nullValue())
        .body("commits[1].dependencies[1].versions", hasSize(0));
  }

  /** A retried dispatch replaces what the bump recorded, never adds to it. */
  @Test
  void recordingAgainReplacesTheBumpsRows() {
    UUID id = bump("qits-projects-service", SHA, Instant.parse("2026-12-01T10:00:00Z"));
    store.replaceBumpDependencies(
        id, List.of(internal("2026.815.1", List.of()), internal("2026.816.1", List.of())));
    store.replaceBumpDependencies(id, List.of(internal("2026.821.3", List.of())));

    agent()
        .queryParam("sha", SHA)
        .when()
        .get(URL)
        .then()
        .statusCode(200)
        .body("commits[0].dependencies", hasSize(1))
        .body("commits[0].dependencies[0].to", equalTo("2026.821.3"));
  }

  @Test
  void noShaTooManyOrAMalformedOneIsRefused() {
    agent().when().get(URL).then().statusCode(400);
    agent().queryParam("sha", SHA.substring(0, 12)).when().get(URL).then().statusCode(400);
    agent().queryParam("sha", "z".repeat(40)).when().get(URL).then().statusCode(400);
    // An empty value is dropped by the framework before the door sees it, so a bare one is "none".
    agent().urlEncodingEnabled(false).when().get(URL + "?sha=").then().statusCode(400);
    List<String> many = new ArrayList<>();
    for (int i = 0; i < 51; i++) {
      many.add(String.format("%040x", i));
    }
    agent().queryParam("sha", many).when().get(URL).then().statusCode(400);
    agent().queryParam("sha", many.subList(0, 50)).when().get(URL).then().statusCode(200)
        .body("commits", hasSize(0));
  }
}

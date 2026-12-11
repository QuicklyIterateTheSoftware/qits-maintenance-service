package eu.wohlben.qits.maintenance.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.empty;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

/**
 * {@code GET /maintenance/api/automations/kinds} (epic qits-1038): the catalogue qits-projects'
 * {@code AutomationContentSource} reads to open an approval requirement from a kind's own
 * declaration, with no kind table of its own.
 *
 * <p><b>No test sends an identity header</b>, as {@link MaintenanceApiTest} notes: qits-auth-core
 * ships a {@code %test} dev user carrying {@code qits:admin} and {@code qits:system}, so the
 * shipped {@code @RolesAllowed} pair is exercised. {@link AgentReadAccessTest} covers {@code
 * qits:agent} and the 403 for a role outside the boundary.
 */
@QuarkusTest
class AutomationKindsApiTest {

  private static final String PATH = "/maintenance/api/automations/kinds";

  @Test
  void answersEveryKindSortedByKindWithItsRolesSorted() {
    given()
        .header("Authorization", SuiteBearers.operator())
        .when()
        .get(PATH)
        .then()
        .statusCode(200)
        .body("kinds.kind", contains(
                "cli-tapes",
                "dependency-bump",
                "entity-diagram",
                "entity-exposure",
                "estate-pins",
                "golden-recordings-maven",
                "golden-recordings-npm",
                "pacts-go",
                "screenshot-baselines"))
        .body("kinds.find { it.kind == 'screenshot-baselines' }.label", org.hamcrest.Matchers.is("Screenshot baselines"))
        .body(
            "kinds.find { it.kind == 'screenshot-baselines' }.committablePaths",
            contains(
                ":(glob)**/__screenshots__/**",
                ":(glob)**/testing/browser/renderer.txt",
                ":(glob)**/testing/browser/routes.json",
                ":(glob)**/testing/browser/freezes/**"))
        .body(
            "kinds.find { it.kind == 'screenshot-baselines' }.approvalRoles",
            contains("agent", "person"))
        .body(
            "kinds.find { it.kind == 'entity-diagram' }.approvalRoles", contains("agent", "person"))
        .body("kinds.find { it.kind == 'cli-tapes' }.label", org.hamcrest.Matchers.is("CLI tapes"))
        .body(
            "kinds.find { it.kind == 'cli-tapes' }.committablePaths",
            contains(":(glob)tapes/golden/**", ":(glob)tapes/recordings/**"))
        .body(
            "kinds.find { it.kind == 'cli-tapes' }.approvalRoles", contains("agent", "person"))
        .body(
            "kinds.find { it.kind == 'entity-exposure' }.label",
            org.hamcrest.Matchers.is("Entity exposure map"))
        .body(
            "kinds.find { it.kind == 'entity-exposure' }.committablePaths",
            contains("docs/entities.json"))
        .body(
            "kinds.find { it.kind == 'entity-exposure' }.approvalRoles",
            contains("agent", "person"))
        .body("kinds.find { it.kind == 'estate-pins' }.approvalRoles", empty())
        .body("kinds.find { it.kind == 'dependency-bump' }.approvalRoles", empty())
        .body(
            "kinds.find { it.kind == 'golden-recordings-maven' }.label",
            org.hamcrest.Matchers.is("Golden recordings (maven)"))
        .body("kinds.find { it.kind == 'golden-recordings-maven' }.committablePaths", empty())
        .body("kinds.find { it.kind == 'golden-recordings-maven' }.approvalRoles", empty())
        .body("kinds.find { it.kind == 'golden-recordings-npm' }.committablePaths", empty())
        .body("kinds.find { it.kind == 'golden-recordings-npm' }.approvalRoles", empty())
        .body(
            "kinds.find { it.kind == 'pacts-go' }.label", org.hamcrest.Matchers.is("Pacts (Go)"))
        .body("kinds.find { it.kind == 'pacts-go' }.committablePaths", empty())
        .body("kinds.find { it.kind == 'pacts-go' }.approvalRoles", empty())
        .body(
            "kinds.find { it.kind == 'dependency-bump' }.committablePaths",
            containsInAnyOrder(
                ":(glob)**/pom.xml",
                ":(glob)**/package.json",
                ":(glob)**/package-lock.json",
                ":(glob)**/pnpm-lock.yaml",
                ":(glob)**/Dockerfile",
                ":(glob)**/Dockerfile.*",
                ":(glob)**/*.Dockerfile",
                ":(glob)**/go.mod",
                ":(glob)**/go.sum"));
  }
}

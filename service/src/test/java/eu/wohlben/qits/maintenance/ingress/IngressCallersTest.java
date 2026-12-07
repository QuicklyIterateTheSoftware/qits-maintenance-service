package eu.wohlben.qits.maintenance.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.http.HttpMethod;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * qits-maintenance's callers through the gate (qits-3260), on 8080 (where the edge proxies) and on
 * 443 (where they land after the cutover), each in the credential form its code sends:
 *
 * <ul>
 *   <li>A pact provider's CI build ({@code qits artifacts fetch deployed-pacts} in the {@code
 *       java-service} archetype): the run's {@code qits_tok_}, a {@code qits:ci-run} credential.
 *   <li>qits-toggles ({@code GET /deployed-pacts/interactions}), qits-artifacts' gc ({@code GET
 *       /pins}), qits-projects (the release request automations) and qits-orchestrator (the scan
 *       and SBOM check processes): their client-credentials JWT ({@code qits:system}).
 *   <li>The landing app: a person's JWT with CORS.
 *   <li>The {@code qits} CLI and its MCP service: a person's JWT, or a {@code qits_tok_}.
 *   <li>A signed-in browser on swagger-ui ({@code api-docs}), with the {@code qits-session} cookie.
 *   <li>The deployer's probe: health, with no credential.
 * </ul>
 *
 * <p>A route's own answer proves the gate and the role check let the request through: neither is a
 * 401 or a 403.
 */
@QuarkusTest
@TestProfile(DirectIngressProfile.class)
class IngressCallersTest extends IngressCallers {

  private static final String API = "/maintenance/api";

  private static void routeAnswered(Answer answer, boolean ssl) {
    assertNotEquals(401, answer.status(), port(ssl) + ": " + answer.text());
    assertNotEquals(403, answer.status(), port(ssl) + ": " + answer.text());
  }

  @Test
  void aCiRunFetchesTheDeployedPactsWithItsToken() throws Exception {
    stubIntrospection("qits:ci-run");
    for (boolean ssl : PORTS) {
      Answer answer =
          send(
              ssl,
              HttpMethod.GET,
              API + "/deployed-pacts?provider=qits-idp-service",
              bearer("qits_tok_ci-run-0001"));
      routeAnswered(answer, ssl);
    }
  }

  @Test
  void thePeerServicesJwtsReachTheirRoutes() throws Exception {
    Map<String, String> peer = bearer(jwt("qits:system"));
    String request = "qits-qits-rr-" + UUID.randomUUID();
    for (boolean ssl : PORTS) {
      routeAnswered(
          send(
              ssl,
              HttpMethod.GET,
              API + "/deployed-pacts/interactions?provider=qits-toggles-service",
              peer),
          ssl);
      // The pins are read from qits-deployments, which is not there in this test: the route's 503.
      routeAnswered(send(ssl, HttpMethod.GET, API + "/pins", peer), ssl);
      routeAnswered(
          send(ssl, HttpMethod.GET, API + "/release-requests/" + request + "/automations", peer),
          ssl);
      routeAnswered(send(ssl, HttpMethod.GET, API + "/scans/" + UUID.randomUUID(), peer), ssl);
      assertEquals(
          200, send(ssl, HttpMethod.GET, API + "/automations/kinds", peer).status(), port(ssl));
    }
  }

  @Test
  void theLandingPageReadsWithAPersonsJwt() throws Exception {
    for (boolean ssl : PORTS) {
      Answer preflight =
          send(
              ssl,
              HttpMethod.OPTIONS,
              API + "/bumps",
              headers(
                  "Origin", LANDING,
                  "Access-Control-Request-Method", "GET",
                  "Access-Control-Request-Headers", "authorization"));
      assertEquals(204, preflight.status(), port(ssl));
      Answer read =
          send(
              ssl,
              HttpMethod.GET,
              API + "/bumps",
              with(bearer(jwt("qits:admin")), "Origin", LANDING));
      assertEquals(200, read.status(), port(ssl) + ": " + read.text());
      assertEquals(LANDING, read.headers().get("Access-Control-Allow-Origin"), port(ssl));
    }
  }

  @Test
  void theCliReadsWithACommissionedToken() throws Exception {
    stubIntrospection("qits:agent");
    for (boolean ssl : PORTS) {
      Answer read = send(ssl, HttpMethod.GET, API + "/bumps", bearer("qits_tok_agent-0001"));
      assertEquals(200, read.status(), port(ssl) + ": " + read.text());
    }
  }

  @Test
  void aSignedInBrowserReadsSwaggerWithItsCookie() throws Exception {
    stubSession();
    for (boolean ssl : PORTS) {
      Map<String, String> cookie = headers("Cookie", SESSION);
      assertEquals(200, send(ssl, HttpMethod.GET, "/maintenance/q/openapi", cookie).status());
      assertEquals(200, send(ssl, HttpMethod.GET, "/maintenance/q/swagger-ui/", cookie).status());
      assertEquals(401, send(ssl, HttpMethod.GET, API + "/bumps", cookie).status(), port(ssl));
    }
  }

  @Test
  void onlyHealthIsAnonymous() throws Exception {
    for (boolean ssl : PORTS) {
      assertEquals(
          200,
          send(ssl, HttpMethod.GET, "/maintenance/q/health/ready", Map.of()).status(),
          port(ssl));
      assertEquals(401, send(ssl, HttpMethod.GET, API + "/bumps", Map.of()).status(), port(ssl));
      Answer refused =
          send(ssl, HttpMethod.GET, API + "/deployed-pacts?provider=qits-idp-service", Map.of());
      assertEquals(401, refused.status(), port(ssl));
      assertTrue(refused.headers().get("WWW-Authenticate").startsWith("Bearer"));
    }
  }

  @Test
  void aTlsRequestForAnotherNameIs421() throws Exception {
    assertEquals(
        421,
        send(
                true,
                HttpMethod.GET,
                "/maintenance/q/health/ready",
                Map.of(),
                null,
                "mirror.qits.example.test")
            .status());
  }
}

package eu.wohlben.qits.maintenance.contracts;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import au.com.dius.pact.consumer.dsl.DslPart;
import au.com.dius.pact.consumer.dsl.PactBuilder;
import au.com.dius.pact.consumer.dsl.PactDslJsonBody;
import au.com.dius.pact.core.model.PactSpecVersion;
import au.com.dius.pact.core.model.V4Pact;
import com.fasterxml.jackson.databind.JsonNode;
import eu.wohlben.qits.maintenance.sbomcheck.TicketClient;
import eu.wohlben.qits.maintenance.testing.contracts.GoldenMasters;
import eu.wohlben.qits.maintenance.testing.contracts.GoldenMasters.Trigger;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * <b>What qits-maintenance asks qits-projects, and why</b> (epics qits-965, qits-546; tickets
 * qits-974, qits-1149) — the one table both {@code ProjectsConsumerPactTest} (each row against a
 * pact mock server) and {@code ProjectsPactFileTest} (the committed {@code
 * pacts/qits-maintenance-service_qits-projects-goservice.json}) are built from, so the file and the
 * verified behaviour cannot drift apart.
 *
 * <p><b>One row per (trigger, call).</b> The trigger names the scheduled method whose path makes
 * the call — this consumer's own trigger vocabulary: {@code SbomCheckService.file} / {@code
 * .closeIfResolved}, the daily SBOM check's ticket doors ({@link TicketClient}): file, read,
 * comment, drop.
 *
 * <p><b>The release-request rows are not here any more</b> (qits-3841). qits-projects no longer
 * serves those routes; {@link eu.wohlben.qits.maintenance.bump.ReleaseRequestClient} calls
 * qits-release, and its rows are {@code ReleaseContract}'s, against qits-release's golden masters.
 *
 * <p><b>Each row binds only what its client reads</b> ({@code consumes}, see {@link
 * GoldenMasters#interaction(PactBuilder, String, String, Trigger, DslPart, List)}); a row whose
 * client reads only the status consumes nothing. <b>Every request body is this consumer's OWN
 * expectation</b>, built from what the client sends for the literal arguments the row passes it —
 * never the golden master's recorded request.
 *
 * <p><b>{@code setWorkStatus}'s row targets DROPPED although no golden master records that
 * target.</b> {@link TicketClient#drop} reads only the status, so any recorded {@code
 * setWorkStatus} 200 proves what it depends on.
 *
 * <p><b>No call is pending</b> ({@link #PENDING} is empty).
 */
final class ProjectsContract {

  static final String A_PROJECT_WITH_NO_WORK = "a project with no work";
  static final String A_MAINTENANCE_TICKET_IN_DETAIL = "a maintenance ticket in detail";
  static final String A_TICKET_WITH_A_COMMENT = "a ticket with a comment";
  static final String A_REPORTED_TICKET = "a reported ticket";
  static final String CREATE_WORK = "createWork";
  static final String GET_WORK = "getWork";
  static final String ADD_WORK_COMMENT = "addWorkComment";
  static final String SET_WORK_STATUS = "setWorkStatus";

  private static final String TITLE = "SBOM missing for left-pad (npm)";
  private static final String IMPETUS =
      "left-pad 1.0.0 is in qits-artifacts with no usable SBOM (MISSING).";
  private static final String DESCRIPTION =
      "qits-maintenance's daily SBOM check found a software artifact in qits-artifacts without a"
          + " usable SBOM.";
  private static final String COMMENT_TEXT =
      "Also without a usable SBOM: `1.0.1` (published 2026-10-01T00:00:00Z) — MISSING.";
  private static final String CLOSING_TEXT =
      "Resolved: every version listed here now has an ingested SBOM or is no longer in"
          + " qits-artifacts (1.0.0: INGESTED). Closed by qits-maintenance's SBOM check.";

  /** {@code createWork}: the new ticket's id and qualified id. ({@code slug} is read only when
   * {@code qualifiedId} is missing, which qits-projects never answers.) */
  static final List<String> FILED = List.of("id", "qualifiedId");

  /** {@code getWork}: whether the ticket is still open, and still a MAINTENANCE one. */
  static final List<String> TICKET_STATE = List.of("status", "ticketType");

  /** The status alone. */
  static final List<String> STATUS_ONLY = List.of();

  /** What the consumer does with its clients for one row, asserting what that code path reads. */
  @FunctionalInterface
  interface Call {
    void run(Clients clients, Map<String, String> params);
  }

  /** One (trigger, call): the state, the operation, the request body (null for a GET), the body
   * paths the client reads, and the call itself. */
  record Case(
      Trigger trigger,
      String state,
      String operationId,
      Supplier<DslPart> requestBody,
      List<String> consumes,
      Call call) {

    String description() {
      return GoldenMasters.description(operationId, trigger);
    }
  }

  /** {@code POST /work}: a brand-new MAINTENANCE ticket. */
  private static final Call FILE =
      (clients, params) -> {
        TicketClient.Filed filed =
            clients.tickets().file(params.get("projectId"), TITLE, IMPETUS, DESCRIPTION);
        JsonNode recorded = GoldenMasters.json(A_PROJECT_WITH_NO_WORK, CREATE_WORK);
        assertEquals(UUID.fromString(recorded.path("id").asText()), filed.id());
        assertEquals(recorded.path("qualifiedId").asText(), filed.slug());
      };

  /** {@code GET /work/{qualifiedId}}: the status and type the group's open ticket now carries. */
  private static final Call READ =
      (clients, params) -> {
        TicketClient.TicketState state =
            clients.tickets().read(params.get("qualifiedId")).orElseThrow();
        JsonNode recorded = GoldenMasters.json(A_MAINTENANCE_TICKET_IN_DETAIL, GET_WORK);
        assertEquals(recorded.path("status").asText(), state.status());
        assertEquals(recorded.path("ticketType").asText(), state.ticketType());
        assertTrue(state.maintenance(), "a MAINTENANCE ticket is still this check's to close");
      };

  /** {@code POST /work/{qualifiedId}/comments}: a later version added to an open ticket. */
  private static final Call COMMENT =
      (clients, params) -> clients.tickets().comment(params.get("qualifiedId"), COMMENT_TEXT);

  /** {@code POST /work/{qualifiedId}/comments}: the sentence left when a ticket is dropped. */
  private static final Call CLOSE_COMMENT =
      (clients, params) -> clients.tickets().comment(params.get("qualifiedId"), CLOSING_TEXT);

  /** {@code POST /work/{qualifiedId}/status}: every version resolved, so the ticket closes. */
  private static final Call DROP =
      (clients, params) -> clients.tickets().drop(params.get("qualifiedId"));

  private static final Supplier<DslPart> CREATE_WORK_REQUEST =
      () ->
          new PactDslJsonBody()
              .stringValue("archetype", "TICKET")
              .stringType("project", "00000000-0000-4000-8000-000000000001")
              .stringValue("ticketType", "MAINTENANCE")
              .stringValue("title", TITLE)
              .stringValue("impetus", IMPETUS)
              .stringValue("description", DESCRIPTION);

  private static final Supplier<DslPart> COMMENT_REQUEST =
      () -> new PactDslJsonBody().stringValue("body", COMMENT_TEXT);

  private static final Supplier<DslPart> CLOSE_COMMENT_REQUEST =
      () -> new PactDslJsonBody().stringValue("body", CLOSING_TEXT);

  private static final Supplier<DslPart> DROP_REQUEST =
      () -> new PactDslJsonBody().stringValue("target", "DROPPED").stringValue("outcome", "OBSOLETE");

  static final List<Case> CASES =
      List.of(
          new Case(
              Trigger.schedule("SbomCheckService.file"),
              A_PROJECT_WITH_NO_WORK,
              CREATE_WORK,
              CREATE_WORK_REQUEST,
              FILED,
              FILE),
          new Case(
              Trigger.schedule("SbomCheckService.file"),
              A_MAINTENANCE_TICKET_IN_DETAIL,
              GET_WORK,
              null,
              TICKET_STATE,
              READ),
          new Case(
              Trigger.schedule("SbomCheckService.file"),
              A_TICKET_WITH_A_COMMENT,
              ADD_WORK_COMMENT,
              COMMENT_REQUEST,
              STATUS_ONLY,
              COMMENT),
          new Case(
              Trigger.schedule("SbomCheckService.closeIfResolved"),
              A_MAINTENANCE_TICKET_IN_DETAIL,
              GET_WORK,
              null,
              TICKET_STATE,
              READ),
          new Case(
              Trigger.schedule("SbomCheckService.closeIfResolved"),
              A_REPORTED_TICKET,
              SET_WORK_STATUS,
              DROP_REQUEST,
              STATUS_ONLY,
              DROP),
          new Case(
              Trigger.schedule("SbomCheckService.closeIfResolved"),
              A_TICKET_WITH_A_COMMENT,
              ADD_WORK_COMMENT,
              CLOSE_COMMENT_REQUEST,
              STATUS_ONLY,
              CLOSE_COMMENT));

  /**
   * The rows waiting for a qits-projects state, each with the sentence {@code
   * ProjectsConsumerPactTest} reports it skipped with. They are in no pact file until the state is
   * recorded; then they move into {@link #CASES}.
   *
   * @param waitsFor the consumed path the recorded state does not hold yet, or null when the state
   *     itself is what is missing
   */
  record Pending(
      Trigger trigger, String state, String operationId, List<String> consumes, String waitsFor) {
    String reason() {
      return "needs provider state '" + state + "' for " + operationId + " in "
          + GoldenMasters.PROVIDER + (waitsFor == null ? "" : " recording " + waitsFor);
    }
  }

  static final List<Pending> PENDING = List.of();

  private ProjectsContract() {}

  /** The whole contract as one V4 pact, interactions in table order (the file test sorts). */
  static V4Pact pact() {
    return pact(CASES);
  }

  /** A pact holding only {@code cases} — one mock server per row, see the pact test. */
  static V4Pact pact(List<Case> cases) {
    PactBuilder builder =
        new PactBuilder(GoldenMasters.CONSUMER, GoldenMasters.PROVIDER, PactSpecVersion.V4);
    for (Case c : cases) {
      DslPart requestBody = c.requestBody() == null ? null : c.requestBody().get();
      GoldenMasters.interaction(
          builder, c.state(), c.operationId(), c.trigger(), requestBody, c.consumes());
    }
    return builder.toPact();
  }
}

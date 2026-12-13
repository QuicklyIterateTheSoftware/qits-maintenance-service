package eu.wohlben.qits.maintenance.contracts;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import eu.wohlben.qits.maintenance.bump.ReleaseRequestClient;
import eu.wohlben.qits.pact.consumer.GoldenInteraction;
import eu.wohlben.qits.pact.consumer.GoldenMasters;
import eu.wohlben.qits.pact.consumer.Trigger;
import java.util.ArrayList;
import java.util.List;

/**
 * <b>What qits-maintenance asks qits-release, and why</b> (qits-3841): every call {@link
 * ReleaseRequestClient} makes. They were pacted against qits-projects until the release-request
 * routes left it at the qits-3381 cutover; qits-projects serves none of them any more, so the rows
 * moved here, against qits-release's own golden masters ({@code
 * eu.wohlben.qits:qits-release-golden-masters}), and the qits-projects pact keeps only the SBOM
 * check's ticket calls.
 *
 * <p>The triggers are the ones the qits-projects rows carried:
 *
 * <ul>
 *   <li>{@code BumpService.sweep} — {@link ReleaseRequestClient#state} (has the fold moved?), {@link
 *       ReleaseRequestClient#withdraw} (nothing left to bump) and {@link ReleaseRequestClient#join};
 *   <li>{@code BumpDispatcher.tick} — {@link ReleaseRequestClient#openRequests}, to find a request
 *       to join;
 *   <li>the {@code triggerReleaseRequestAutomations} and {@code runReleaseRequestAutomation} doors
 *       and {@code AutomationBranchSweep.sweep} — {@link ReleaseRequestClient#state};
 *   <li>the {@code SoftwareRelease} and {@code SCMRelease} events — {@code UpstreamReplan}'s {@link
 *       ReleaseRequestClient#openRequests}.
 * </ul>
 *
 * <p><b>Two calls have no row yet, because qits-release records neither the way this client
 * sends it</b> (both are named in {@code CallCoverageTest.NO_ROW_OF_ITS_OWN}):
 *
 * <ul>
 *   <li>{@link ReleaseRequestClient#requestRelease} / {@code requestMainOnly} — {@code
 *       createReleaseRequest} is recorded with a body of {@code branch} alone, and the ask always
 *       sends {@code priority} (and a bump's {@code changes}); the pact mock refuses the extra
 *       keys, and a row built on the recorded body would pact a request this service never sends;
 *   <li>{@link ReleaseRequestClient#history} — {@code ?state=all} on {@code
 *       listRepositoryReleaseRequests}, which no state records with that query.
 * </ul>
 *
 * Each gets its row the release of {@code qits-release-golden-masters} that records it.
 *
 * <p><b>The open listing is recorded on a FOLDED request</b> — qits-release's state for a fold that
 * landed and whose gates are settling — so the row also proves that the client counts FOLDED as
 * open: a client that did not would read the listing as empty.
 */
final class ReleaseContract {

  static final GoldenMasters RELEASE = GoldenMasters.of("qits-release-service", "qits-release");

  static final String A_GREEN_BUILD = "a mirrored release request with a green build";
  static final String A_FOLDED_REQUEST = "a folded release request with two branches";

  static final String GET_RELEASE_REQUEST = "getReleaseRequest";
  static final String LIST_REPOSITORY_RELEASE_REQUESTS = "listRepositoryReleaseRequests";
  static final String WITHDRAW_RELEASE_REQUEST = "withdrawReleaseRequest";
  static final String ADD_RELEASE_REQUEST_SOURCE = "addReleaseRequestSource";

  /**
   * {@link ReleaseRequestClient#state}: the request's state, its fold, the branch it is folded
   * onto, its logical id and its sources. ({@code detail} and {@code conflict} are read too and are
   * not bound: every recorded state answers them null.)
   */
  static final List<String> RELEASE_STATE =
      List.of(
          "request.state",
          "request.mergedSha",
          "request.backingBranch",
          "request.qualifiedId",
          "request.sources[].kind",
          "request.sources[].name");

  /**
   * {@link ReleaseRequestClient#openRequests}: each request's id, state and fold, and its pipeline
   * phases (the QA phase is what {@code foldInFlight} reads). The gates are read too and are not
   * bound: the recorded FOLDED request has none settled yet.
   */
  static final List<String> OPEN_REQUESTS =
      List.of(
          "requests[].id",
          "requests[].state",
          "requests[].mergedSha",
          "requests[].pipeline.phases[].phase",
          "requests[].pipeline.phases[].state");

  /** {@link ReleaseRequestClient#join}: the request's state after the join. */
  static final List<String> JOINED = List.of("request.state");

  /** The branch the recorded join adds — the body the golden master was recorded with. */
  private static final String JOINED_BRANCH = "ticket/qits-14";

  /** The reason the recorded withdrawal carries. */
  private static final String WITHDRAW_REASON = "Superseded by a smaller change.";

  private static PeerRow.Call releaseState() {
    return (peers, p) -> {
      ReleaseRequestClient.ReleaseState read =
          peers.releases().state(p.get("repoId"), p.get("requestId"));
      assertTrue(read.readable(), read.sentence());
      JsonNode recorded = RELEASE.json(A_GREEN_BUILD, GET_RELEASE_REQUEST).path("request");
      assertEquals(recorded.path("state").asText(), read.state());
      assertEquals(recorded.path("mergedSha").asText(), read.mergedSha());
      assertEquals(recorded.path("backingBranch").asText(), read.backingBranch());
      assertEquals(recorded.path("qualifiedId").asText(), read.qualifiedId());
      assertTrue(read.open(), "a READY request is open");
      assertFalse(read.stalled(), "a READY request is on its way");
      // The mock serves every element of an array as the one merged template, so the names
      // repeat; what the contract proves is that each BRANCH source comes back as a branch name.
      assertEquals(recorded.path("sources").size(), read.branches().size());
      read.branches().forEach(name -> assertFalse(name.isBlank()));
    };
  }

  private static final PeerRow.Call OPEN =
      (peers, p) -> {
        ReleaseRequestClient.Listing listing = peers.releases().openRequests(p.get("repoId"));
        assertTrue(listing.readable(), listing.error());
        JsonNode recorded =
            RELEASE.json(A_FOLDED_REQUEST, LIST_REPOSITORY_RELEASE_REQUESTS)
                .path("requests")
                .path(0);
        assertEquals("FOLDED", recorded.path("state").asText());
        assertEquals(1, listing.requests().size(), "a FOLDED request is open");
        ReleaseRequestClient.Listed listed = listing.requests().get(0);
        assertEquals(recorded.path("id").asText(), listed.id());
        assertEquals("FOLDED", listed.state());
        assertEquals(recorded.path("mergedSha").asText(), listed.mergedSha());
        assertTrue(listed.open());
        assertEquals("PENDING", listed.qa());
        assertTrue(listed.foldInFlight(), "a FOLDED request whose QA is pending is in flight");
      };

  private static final PeerRow.Call WITHDRAW =
      (peers, p) -> {
        ReleaseRequestClient.RequestResult result =
            peers.releases().withdraw(p.get("repoId"), p.get("requestId"), WITHDRAW_REASON);
        assertEquals(ReleaseRequestClient.RequestResult.Outcome.REQUESTED, result.outcome());
      };

  private static final PeerRow.Call JOIN =
      (peers, p) -> {
        ReleaseRequestClient.RequestResult result =
            peers.releases().join(p.get("repoId"), p.get("requestId"), JOINED_BRANCH);
        assertEquals(ReleaseRequestClient.RequestResult.Outcome.REQUESTED, result.outcome());
      };

  private static PeerRow row(Trigger trigger, String state, String operationId, List<String> consumes,
      PeerRow.Call call) {
    GoldenInteraction interaction = GoldenInteraction.of(trigger, state, operationId);
    if (!consumes.isEmpty()) {
      interaction = interaction.consumes(consumes);
    }
    if (consumes.stream().anyMatch(path -> path.startsWith("requests[]"))) {
      interaction = interaction.anyLength("requests");
    }
    return new PeerRow(interaction, call);
  }

  static final List<PeerRow> ROWS = rows();

  private static List<PeerRow> rows() {
    List<PeerRow> rows = new ArrayList<>();
    for (Trigger trigger :
        List.of(
            Trigger.schedule("BumpService.sweep"),
            Trigger.operation("triggerReleaseRequestAutomations"),
            Trigger.operation("runReleaseRequestAutomation"),
            Trigger.schedule("AutomationBranchSweep.sweep"))) {
      rows.add(row(trigger, A_GREEN_BUILD, GET_RELEASE_REQUEST, RELEASE_STATE, releaseState()));
    }
    rows.add(
        row(
            Trigger.schedule("BumpService.sweep"),
            A_FOLDED_REQUEST,
            WITHDRAW_RELEASE_REQUEST,
            List.of(),
            WITHDRAW));
    for (Trigger trigger :
        List.of(
            Trigger.schedule("BumpDispatcher.tick"),
            Trigger.event("SoftwareRelease"),
            Trigger.event("SCMRelease"))) {
      rows.add(row(trigger, A_FOLDED_REQUEST, LIST_REPOSITORY_RELEASE_REQUESTS, OPEN_REQUESTS, OPEN));
    }
    rows.add(
        row(
            Trigger.schedule("BumpService.sweep"),
            A_FOLDED_REQUEST,
            ADD_RELEASE_REQUEST_SOURCE,
            JOINED,
            JOIN));
    return List.copyOf(rows);
  }

  static final PeerRow.Contract CONTRACT = new PeerRow.Contract(RELEASE, ROWS);

  private ReleaseContract() {}
}

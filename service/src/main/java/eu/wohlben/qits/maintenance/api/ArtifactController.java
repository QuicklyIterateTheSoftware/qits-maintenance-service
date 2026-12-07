package eu.wohlben.qits.maintenance.api;

import eu.wohlben.qits.bootstrap.graph.Ecosystem;
import eu.wohlben.qits.maintenance.config.MaintenanceConfig;
import eu.wohlben.qits.maintenance.control.ArtifactGraph;
import eu.wohlben.qits.maintenance.dto.ArtifactDto;
import eu.wohlben.qits.maintenance.dto.ArtifactVersionDto;
import eu.wohlben.qits.maintenance.error.BadRequestException;
import eu.wohlben.qits.maintenance.sbom.SbomClient;
import eu.wohlben.qits.maintenance.sbom.SbomIngestService;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;

/**
 * What this platform PUBLISHES, and the bills of materials behind it.
 *
 * <p>The listing is the internal-libs page: one row per artifact this platform has released, with
 * how many of our own things ship a copy of it and how many of those are behind. It is the inverse
 * of the repository page — that one asks what a repository depends ON, this one asks what depends
 * on IT.
 *
 * <p>Every route takes the same pair of roles as the rest of this API.
 */
@Path("/artifacts")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class ArtifactController {

  @Inject ArtifactGraph graph;

  @Inject SbomIngestService sboms;

  @Inject MaintenanceConfig config;

  /** The one sentence both doors refuse an unknown type with. */
  static final String UNKNOWN_ECOSYSTEM = "ecosystem must be maven, npm, docker, go or daemon, not '";

  /**
   * The manual backfill's body.
   *
   * @param ecosystem the artifact type: maven, npm, docker, go or daemon
   * @param name the artifact in {@code mt_pin}'s spelling; a go module by its path or its bare
   *     declared name
   * @param version the released version whose document to read
   */
  public record IngestRequest(String ecosystem, String name, String version) {

    /** What a 202 answers with — the artifact row to look at. */
    public record Accepted(UUID id) {}
  }

  @GET
  @Operation(
      operationId = "listArtifacts",
      summary = "Every artifact this platform publishes, with its reach")
  @APIResponse(responseCode = "200", description = "The artifacts")
  @RolesAllowed({"qits:admin", "qits:admin-agent", "qits:desk-admin", "qits:desk", "qits:system", "qits:agent"})
  public List<ArtifactDto> artifacts() {
    return graph.artifacts();
  }

  /**
   * Every released version of one artifact, newest release first, with how far each one's bill of
   * materials got (qits-2490).
   *
   * <p>{@link #artifacts} answers the newest version of each artifact only, so it cannot say WHICH
   * version is MISSING or FAILED — and that is the version {@link #ingest} is asked about. The name
   * is in {@code mt_pin}'s spelling, exactly as the ingest takes it; an artifact nothing released
   * answers an empty list rather than a 404, as the dependents door does. A go module is named by
   * its module path or by its bare declared name (qits-3216) — see {@link #artifactName}.
   */
  @GET
  @Path("/versions")
  @Operation(
      operationId = "listArtifactVersions",
      summary = "Every released version of one artifact, with its sbom status")
  @APIResponse(responseCode = "200", description = "The versions, newest release first")
  @APIResponse(responseCode = "400", description = "Unknown ecosystem, or no name")
  @RolesAllowed({"qits:admin", "qits:admin-agent", "qits:desk-admin", "qits:desk", "qits:system", "qits:agent"})
  public List<ArtifactVersionDto> versions(
      @QueryParam("ecosystem") String ecosystem, @QueryParam("name") String name) {
    // The ingest's own test and sentence: a daemon binary's rows are keyed `daemon`, which is not
    // an Ecosystem, and a page asking about one must not be refused where the re-read is accepted.
    if (!SbomClient.addressable(ecosystem)) {
      throw new BadRequestException(UNKNOWN_ECOSYSTEM + ecosystem + "'");
    }
    String type = ecosystem.trim().toLowerCase(Locale.ROOT);
    String artifact = trimmed(name);
    if (artifact == null) {
      throw new BadRequestException("name is required");
    }
    return graph.versions(type, artifactName(type, artifact));
  }

  /**
   * Reads (or re-reads) one released artifact's bill of materials NOW.
   *
   * <p><b>The immediate path, beside a nightly one.</b> A 404 from qits-artifacts is the ordinary
   * answer for anything released before the SBOM route existed, and a released version is
   * immutable, so no timer of its own retries a MISSING or a FAILED row. The daily SBOM check does
   * re-read both (qits-739): every MISSING or FAILED row whose version qits-artifacts now holds is
   * fetched again before the check counts it ({@code SbomCheckService}). This route is for not
   * waiting until then — somebody stored a document for an old release, or fixed the producer, and
   * wants the graph now.
   *
   * <p><b>202 and no waiting</b>, like every other write here: the fetch and the parse happen on the
   * one worker thread. Creating the row is the whole of the request.
   */
  @POST
  @Path("/ingest")
  @Operation(operationId = "ingestArtifactSbom", summary = "Read one released artifact's sbom now")
  @APIResponse(responseCode = "202", description = "Queued; the id is the artifact row")
  @APIResponse(responseCode = "400", description = "Unknown ecosystem, or no name or version")
  @RolesAllowed({"qits:admin", "qits:admin-agent", "qits:desk-admin", "qits:desk", "qits:system"})
  public Response ingest(IngestRequest request) {
    if (request == null) {
      throw new BadRequestException("an ingest names an ecosystem, a name and a version");
    }
    // The released artifact's TYPE, which is wider than an Ecosystem by one word: a daemon binary's
    // document is addressed by `daemon` exactly as a jar's is by `maven`.
    if (!SbomClient.addressable(request.ecosystem())) {
      throw new BadRequestException(UNKNOWN_ECOSYSTEM + request.ecosystem() + "'");
    }
    String type = request.ecosystem().trim().toLowerCase(Locale.ROOT);
    String name = trimmed(request.name());
    if (name != null) {
      name = artifactName(type, name);
    }
    String version = trimmed(request.version());
    if (name == null || version == null) {
      throw new BadRequestException("an ingest names both a name and a version");
    }
    // The repository is left null: nothing announced this one, and guessing which repository
    // produced a release would put a name on the row that no event ever said.
    UUID id = sboms.requeue(type, name, version, null, Instant.now());
    return Response.status(Response.Status.ACCEPTED)
        .entity(new IngestRequest.Accepted(id))
        .type(MediaType.APPLICATION_JSON)
        .build();
  }

  /**
   * <b>A go artifact's row name is its module path</b> (qits-3180), while the release declared it,
   * the frame announced it and qits-artifacts stores its SBOM by the bare name below the platform's
   * module prefix. A caller may use either: a bare go name is given the prefix, exactly as {@code
   * SoftwareReleaseListener.goRelease} does, and one that already carries it is kept. Every other
   * type is in {@code mt_pin}'s spelling already.
   */
  String artifactName(String type, String name) {
    if (!Ecosystem.GO.wireName().equals(type)) {
      return name;
    }
    String prefix = config.goModulePrefix().orElse(null);
    if (prefix == null || name.startsWith(prefix + "/")) {
      return name;
    }
    return prefix + "/" + name;
  }

  private static String trimmed(String value) {
    if (value == null) {
      return null;
    }
    String trimmed = value.trim();
    return trimmed.isEmpty() ? null : trimmed;
  }
}

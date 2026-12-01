package eu.wohlben.qits.maintenance.api;

import eu.wohlben.qits.maintenance.bump.changelog.DependencyProvenance;
import eu.wohlben.qits.maintenance.dto.DependencyChangesDto;
import eu.wohlben.qits.maintenance.error.BadRequestException;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import java.util.List;
import java.util.regex.Pattern;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;

/**
 * <b>What a bump commit moved, and where each move came from</b> (qits-2994, epic qits-2913): for
 * each commit asked about, the bump that pushed it, every pin it moved, and per pin the releases of
 * its upstream repository it pulled in — each with its release request and the tickets its
 * changelog names. The parts of a bump subject's ticket list, kept apart.
 *
 * <p>Its own root rather than a child of {@code /bumps}, where {@code /bumps/{id}} already takes
 * every single segment: the question is asked by commit, of commits a release request carries.
 */
@Path("/dependency-changes")
@Produces(MediaType.APPLICATION_JSON)
public class DependencyChangesController {

  /** How many commits one call may ask about. */
  static final int MAX_SHAS = 50;

  private static final Pattern FULL_SHA = Pattern.compile("[0-9a-fA-F]{40}");

  @Inject DependencyProvenance provenance;

  /**
   * The bump commits among {@code sha}, in the order asked; a sha no bump pushed is left out rather
   * than refused. Where several bumps pushed one commit, the newest finished one answers.
   */
  @GET
  @Operation(
      operationId = "listDependencyChanges",
      summary = "What each bump commit moved, with the releases, requests and tickets it pulled in")
  @APIResponse(responseCode = "200", description = "The bump commits found among the shas")
  @APIResponse(
      responseCode = "400",
      description = "No sha, more than " + MAX_SHAS + ", or one that is not a full 40-hex sha")
  @RolesAllowed({"qits:admin", "qits:admin-agent", "qits:desk-admin", "qits:desk", "qits:system", "qits:agent"})
  public DependencyChangesDto dependencyChanges(@QueryParam("sha") List<String> shas) {
    if (shas == null || shas.isEmpty()) {
      throw new BadRequestException("name at least one commit: ?sha=<40-hex sha>");
    }
    if (shas.size() > MAX_SHAS) {
      throw new BadRequestException(
          "at most " + MAX_SHAS + " commits per call, and " + shas.size() + " were named");
    }
    for (String sha : shas) {
      if (sha == null || !FULL_SHA.matcher(sha).matches()) {
        throw new BadRequestException("not a full 40-hex commit sha: " + sha);
      }
    }
    return provenance.commits(shas);
  }
}

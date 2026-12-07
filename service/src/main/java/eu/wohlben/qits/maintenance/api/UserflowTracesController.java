package eu.wohlben.qits.maintenance.api;

import eu.wohlben.qits.maintenance.control.UserflowTraces;
import eu.wohlben.qits.maintenance.dto.UserflowTracesDto;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;

/**
 * <b>Where a consumer's UI interactions reach on the estate</b> (qits-3316). The join and its rules
 * are {@code UserflowTraces}'s; this does routing, roles and status codes.
 *
 * <p>The roles of {@code listDeployedPacts}: it says nothing the deployed pact jars and the
 * published golden masters do not. <b>503 when qits-deployments cannot answer</b>, as there: what is
 * "deployed" is the whole question. A jar or an index that cannot be read is NOT a failure here —
 * the node says so in {@code unresolved} and the answer is a 200, because a trace is read by people
 * and a partial one says where it stops.
 */
@Path("/userflows/traces")
@Produces(MediaType.APPLICATION_JSON)
public class UserflowTracesController {

  @Inject UserflowTraces traces;

  @GET
  @Operation(
      operationId = "listUserflowTraces",
      summary =
          "Where a consumer's UI interactions reach: the calls, the events they publish, who reacts"
              + " and what the providers call in turn")
  @APIResponse(
      responseCode = "200",
      description = "The traces; empty for a consumer that declares no pact")
  @APIResponse(responseCode = "400", description = "No consumer named")
  @APIResponse(
      responseCode = "503",
      description = "The deployed versions could not be read from qits-deployments")
  @RolesAllowed({
    "qits:admin",
    "qits:admin-agent",
    "qits:desk-admin",
    "qits:desk",
    "qits:system",
    "qits:agent",
    "qits:ci-run"
  })
  public UserflowTracesDto userflowTraces(
      @QueryParam("consumer") String consumer, @QueryParam("interaction") String interaction) {
    return traces.of(consumer, interaction);
  }
}

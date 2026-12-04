package eu.wohlben.qits.maintenance.githostsync;

import eu.wohlben.qits.maintenance.sbomcheck.TicketClient;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

/**
 * TEMPORARY (qits-3140, removed in qits-3158): a githost sync conflict as a MAINTENANCE ticket in
 * the repository's project, through qits-projects' {@code /work} API ({@link TicketClient}, the SBOM
 * check's client). The ticket asks a person to make the two hosts agree; the sync never overwrites.
 */
@ApplicationScoped
public class TicketConflictReporter implements ConflictReporter {

  private static final Logger LOG = Logger.getLogger(TicketConflictReporter.class);

  @Inject TicketClient tickets;

  @Override
  public String report(
      String projectId, String repoId, String ref, String javaSha, String goSha, String reason) {
    String what = "githost sync conflict on " + ref + " of repository " + repoId;
    if (projectId == null) {
      LOG.warnf("%s (%s), and no host names its project, so no ticket is filed", what, reason);
      return null;
    }
    String description =
        "The temporary githost sync (qits-3140) found "
            + ref
            + " different on the two git hosts and did not copy it: "
            + reason
            + ".\n\n"
            + "- repository (storage id): "
            + repoId
            + "\n- Java githost: "
            + (javaSha == null ? "no such ref" : javaSha)
            + "\n- Go githost: "
            + (goSha == null ? "no such ref" : goSha)
            + "\n\nThe sync never forces a push and never deletes a protected ref. Make the two"
            + " hosts hold the same value by hand; the sync then records them as agreed. Until"
            + " either value changes, the sync leaves this ref alone.";
    try {
      TicketClient.Filed filed =
          tickets.file(
              projectId,
              "githost sync conflict: " + ref,
              "The Java and the Go githost disagree on " + ref + " and the sync will not overwrite.",
              description);
      return filed.slug() != null ? filed.slug() : filed.id().toString();
    } catch (RuntimeException e) {
      LOG.warnf("%s (%s), and filing the ticket failed: %s", what, reason, e.getMessage());
      return null;
    }
  }
}

package eu.wohlben.qits.maintenance.githostsync;

/**
 * TEMPORARY (qits-3140, removed in qits-3158): where a conflict goes. The shipped one files a
 * MAINTENANCE ticket, the way the SBOM check reports its findings.
 */
public interface ConflictReporter {

  /**
   * Reports one conflict.
   *
   * @param projectId the repository's project, or null when no host names one
   * @return the ticket's qualified id or id, or null when nothing was filed
   */
  String report(
      String projectId, String repoId, String ref, String javaSha, String goSha, String reason);
}

package eu.wohlben.qits.maintenance.dto;

import java.util.List;

/**
 * Live repositories that still depend on a repository and therefore block archiving it (qits-3743).
 *
 * @param repository the resolved catalog name of the repository being checked
 * @param blocked whether at least one live non-wrapper repository still depends on it
 * @param blockers the live blocking repositories, sorted by repository name
 */
public record ArchiveBlockersDto(
    String repository, boolean blocked, List<BlockerDto> blockers) {

  /**
   * One live repository blocking archival.
   *
   * @param repository the blocking repository's catalog name
   * @param pacts whether it declares a pact toward the target repository in {@code mt_pact_edge}
   * @param pins internal coordinates published by the target repository that this repository pins
   *     in {@code mt_pin}, sorted ascending (empty when none)
   */
  public record BlockerDto(String repository, boolean pacts, List<String> pins) {}
}

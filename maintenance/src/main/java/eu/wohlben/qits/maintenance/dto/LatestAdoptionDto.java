package eu.wohlben.qits.maintenance.dto;

import java.util.List;

/**
 * <b>How far each repository's newest release got adopted</b>, in one answer (qits-3653).
 *
 * <p>One entry per repository that released an artifact somebody consumes. The counts are over the
 * same adopters {@link AdoptionJourneyDto} names for that repository's newest release. A page that
 * shows many libraries reads this once instead of one journey per library.
 *
 * @param repositories by repository name, ascending
 */
public record LatestAdoptionDto(List<EntryDto> repositories) {

  /**
   * One repository's newest release and how many of its downstream repositories carry it.
   *
   * @param repository the releasing repository's catalog name
   * @param catalogId qits-projects' row id for it, or null when this inventory has no row
   * @param version its newest released version
   * @param adopted how many downstream repositories are ADOPTED
   * @param adopters how many downstream repositories there are, at every depth
   */
  public record EntryDto(
      String repository, String catalogId, String version, int adopted, int adopters) {}
}

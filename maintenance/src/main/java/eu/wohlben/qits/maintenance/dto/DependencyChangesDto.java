package eu.wohlben.qits.maintenance.dto;

import java.util.List;

/**
 * {@code GET /dependency-changes}: the bump commits asked for, each with the pins it moved and where
 * each move came from (qits-2994).
 *
 * <p>An object rather than a bare array, so a consumer's pact can bind the list under a name.
 *
 * @param commits one entry per asked sha a bump pushed, in the order asked; a sha no bump pushed is
 *     left out
 */
public record DependencyChangesDto(List<DependencyCommitDto> commits) {

  public DependencyChangesDto {
    commits = commits == null ? List.of() : List.copyOf(commits);
  }
}

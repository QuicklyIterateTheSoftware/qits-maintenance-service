package eu.wohlben.qits.maintenance.dto;

import java.util.List;

/**
 * One bump commit: the bump that pushed it and the pins it moved (qits-2994).
 *
 * @param sha the commit, as asked — the bump's {@code resultSha}
 * @param bumpId the bump; the newest finished one when several pushed the same commit
 * @param repository the repository the commit is in
 * @param branch the branch the bump wrote
 * @param dependencies every change the bump sent, in its order; empty when the bump recorded none
 */
public record DependencyCommitDto(
    String sha,
    String bumpId,
    String repository,
    String branch,
    List<DependencyChangeDto> dependencies) {

  public DependencyCommitDto {
    dependencies = dependencies == null ? List.of() : List.copyOf(dependencies);
  }
}

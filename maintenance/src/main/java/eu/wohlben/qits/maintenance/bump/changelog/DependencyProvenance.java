package eu.wohlben.qits.maintenance.bump.changelog;

import eu.wohlben.qits.maintenance.dto.DependencyChangeDto;
import eu.wohlben.qits.maintenance.dto.DependencyChangesDto;
import eu.wohlben.qits.maintenance.dto.DependencyCommitDto;
import eu.wohlben.qits.maintenance.entity.MtBump;
import eu.wohlben.qits.maintenance.entity.MtBumpDependency;
import eu.wohlben.qits.maintenance.persistence.MaintenanceStore;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * <b>WHAT A BUMP COMMIT MOVED, AND WHERE EACH MOVE CAME FROM</b> (qits-2994, epic qits-2913): the
 * {@code mt_bump_dependency} rows, read by commit.
 *
 * <p><b>Read by commit</b>: {@code GET /dependency-changes?sha=} matches {@code mt_bump.result_sha},
 * the newest finished bump winning where several pushed one commit.
 */
@ApplicationScoped
public class DependencyProvenance {

  @Inject MaintenanceStore store;

  /**
   * The bump commits among {@code shas}, in the order given; a sha no bump pushed is left out.
   *
   * @param shas full commit shas, any case; each is matched lower-cased
   */
  public DependencyChangesDto commits(List<String> shas) {
    List<String> asked =
        shas.stream().map(sha -> sha.toLowerCase(Locale.ROOT)).distinct().toList();
    Map<String, MtBump> newest = new LinkedHashMap<>();
    for (MtBump bump : store.bumpsByResultSha(asked)) {
      newest.putIfAbsent(bump.resultSha.toLowerCase(Locale.ROOT), bump);
    }
    Map<UUID, List<DependencyChangeDto>> moved = new HashMap<>();
    for (MtBumpDependency row :
        store.bumpDependencies(newest.values().stream().map(bump -> bump.id).toList())) {
      moved.computeIfAbsent(row.bumpId, id -> new ArrayList<>()).add(DependencyChangeDto.from(row));
    }
    List<DependencyCommitDto> commits = new ArrayList<>();
    for (String sha : asked) {
      MtBump bump = newest.get(sha);
      if (bump != null) {
        commits.add(
            new DependencyCommitDto(
                sha,
                bump.id.toString(),
                bump.repository,
                bump.branch,
                moved.getOrDefault(bump.id, List.of())));
      }
    }
    return new DependencyChangesDto(commits);
  }
}

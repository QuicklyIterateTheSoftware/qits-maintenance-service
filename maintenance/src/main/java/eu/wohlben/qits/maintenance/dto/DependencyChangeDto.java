package eu.wohlben.qits.maintenance.dto;

import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.maintenance.entity.MtBumpDependency;
import java.util.List;

/**
 * One pin a bump commit moved, and the releases of its upstream repository the move pulled in
 * (qits-2994) — one {@code mt_bump_dependency} row.
 *
 * @param ecosystem the pin's ecosystem, as the bump payload spells it ({@code maven}, {@code gitlink})
 * @param manifestPath the manifest the pin is in; the gitlink's path for a gitlink
 * @param name the coordinate; the submodule's repository for a gitlink
 * @param from the old pin, or null when there was none
 * @param to the new pin
 * @param upstreamRepository the repository whose releases {@code versions} walks; null for a change
 *     with no changelog range (an external pin, or a repository that predates changelogs)
 * @param versions every release after {@code from} up to {@code to}, oldest first; empty when {@code
 *     upstreamRepository} is null
 */
public record DependencyChangeDto(
    String ecosystem,
    String manifestPath,
    String name,
    String from,
    String to,
    String upstreamRepository,
    List<SkippedVersionDto> versions) {

  private static final ObjectMapper JSON = new ObjectMapper();

  public DependencyChangeDto {
    versions = versions == null ? List.of() : List.copyOf(versions);
  }

  /** One stored row, its {@code versions} column read back; a column that does not read is empty. */
  public static DependencyChangeDto from(MtBumpDependency row) {
    return new DependencyChangeDto(
        row.ecosystem,
        row.manifestPath,
        row.name,
        row.fromVersion,
        row.toVersion,
        row.upstreamRepository,
        versions(row.versions));
  }

  private static List<SkippedVersionDto> versions(String json) {
    if (json == null || json.isBlank()) {
      return List.of();
    }
    try {
      SkippedVersionDto[] read = JSON.readValue(json, SkippedVersionDto[].class);
      return read == null ? List.of() : List.of(read);
    } catch (Exception e) {
      return List.of();
    }
  }
}

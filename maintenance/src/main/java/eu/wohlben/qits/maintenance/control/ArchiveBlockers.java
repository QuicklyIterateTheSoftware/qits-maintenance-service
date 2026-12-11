package eu.wohlben.qits.maintenance.control;

import eu.wohlben.qits.bootstrap.graph.Ecosystem;
import eu.wohlben.qits.maintenance.adoption.ReleaseCoordinates.Coordinate;
import eu.wohlben.qits.maintenance.dto.ArchiveBlockersDto;
import eu.wohlben.qits.maintenance.dto.ArchiveBlockersDto.BlockerDto;
import eu.wohlben.qits.maintenance.entity.MtArtifact;
import eu.wohlben.qits.maintenance.entity.MtPin;
import eu.wohlben.qits.maintenance.entity.MtRepository;
import eu.wohlben.qits.maintenance.model.PinKind;
import eu.wohlben.qits.maintenance.model.RepositoryArchetype;
import eu.wohlben.qits.maintenance.model.RepositoryStatus;
import eu.wohlben.qits.maintenance.persistence.MaintenanceStore;
import eu.wohlben.qits.maintenance.persistence.RepositoryNames;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * <b>Pre-archive dependency check</b> (qits-3743): finds every LIVE (non-retired) non-{@code
 * PROJECT} repository (excluding the target itself) that either declares a pact toward the target
 * in {@code mt_pact_edge} or pins any internal artifact published by the target in {@code mt_pin}.
 *
 * <p>Accepts either the repository's catalog name or its {@code catalog_id}. Excludes {@code
 * PROJECT} wrapper repositories (whose {@code GITLINK} entry archiving removes) and retired
 * repositories ({@code ABSENT}, {@code UNDECLARED}, {@code ARCHIVED}).
 */
@ApplicationScoped
public class ArchiveBlockers {

  @Inject MaintenanceStore store;

  /** Computes the archive blockers for one repository, addressed by catalog name or catalog id. */
  public ArchiveBlockersDto of(String spelling) {
    String trimmed = spelling == null ? "" : spelling.trim();
    if (trimmed.isEmpty()) {
      return new ArchiveBlockersDto("", false, List.of());
    }
    List<MtRepository> rows = store.repositories();
    Map<String, MtRepository> byName = new LinkedHashMap<>();
    for (MtRepository row : rows) {
      if (row.name != null) {
        byName.put(row.name, row);
      }
    }
    RepositoryNames names = RepositoryNames.from(rows);
    String resolved = names.of(trimmed);

    Map<String, MutableBlocker> found = new TreeMap<>();

    // 1. Live non-wrapper repositories declaring a pact toward the target.
    for (String consumer : store.pactConsumers(resolved)) {
      String live = names.of(consumer);
      if (isLiveNonWrapper(live, resolved, byName)) {
        found.computeIfAbsent(live, k -> new MutableBlocker()).pacts = true;
      }
    }

    // 2. Live non-wrapper repositories pinning an internal artifact published by the target.
    // Matches DownstreamResolver's producer-to-pin resolution: artifacts released under any
    // spelling of the target plus the target's own GITLINK coordinate (PROJECT wrappers are
    // excluded by isLiveNonWrapper; a live service embedding a frontend as a webui submodule is
    // still a real blocker).
    Set<Coordinate> published = publishedBy(resolved, names);
    for (MtPin pin : store.allPins()) {
      if (!PinKind.INTERNAL.name().equals(pin.kind)) {
        continue;
      }
      Optional<Ecosystem> ecosystem = Ecosystem.of(pin.ecosystem);
      if (ecosystem.isEmpty()) {
        continue;
      }
      if (!published.contains(new Coordinate(ecosystem.get(), pin.name))) {
        continue;
      }
      String pinner = names.of(pin.repository);
      if (isLiveNonWrapper(pinner, resolved, byName)) {
        found.computeIfAbsent(pinner, k -> new MutableBlocker()).pins.add(pin.name);
      }
    }

    List<BlockerDto> blockers = new ArrayList<>(found.size());
    found.forEach(
        (repo, blocker) ->
            blockers.add(new BlockerDto(repo, blocker.pacts, List.copyOf(blocker.pins))));
    return new ArchiveBlockersDto(resolved, !blockers.isEmpty(), List.copyOf(blockers));
  }

  private Set<Coordinate> publishedBy(String repository, RepositoryNames names) {
    Set<Coordinate> published = new LinkedHashSet<>();
    published.add(new Coordinate(Ecosystem.GITLINK, repository));
    for (MtArtifact artifact : store.artifactsOfRepository(names.spellings(repository))) {
      Ecosystem.of(artifact.ecosystem)
          .filter(ecosystem -> ecosystem != Ecosystem.GITLINK)
          .ifPresent(ecosystem -> published.add(new Coordinate(ecosystem, artifact.name)));
    }
    return published;
  }

  private static boolean isLiveNonWrapper(
      String candidate, String target, Map<String, MtRepository> byName) {
    if (candidate == null || candidate.isBlank() || candidate.equals(target)) {
      return false;
    }
    MtRepository row = byName.get(candidate);
    if (row == null) {
      return true;
    }
    if (RepositoryStatus.retired(row.status)) {
      return false;
    }
    return RepositoryArchetype.of(row.archetype)
        .filter(archetype -> archetype == RepositoryArchetype.PROJECT)
        .isEmpty();
  }

  private static final class MutableBlocker {
    boolean pacts;
    final Set<String> pins = new TreeSet<>();
  }
}

package eu.wohlben.qits.maintenance.control;

import eu.wohlben.qits.maintenance.adoption.AdoptionEvaluator;
import eu.wohlben.qits.maintenance.adoption.DownstreamResolver;
import eu.wohlben.qits.maintenance.adoption.ReleaseCoordinates;
import eu.wohlben.qits.maintenance.dto.AdoptionJourneyDto;
import eu.wohlben.qits.maintenance.dto.DownstreamDto;
import eu.wohlben.qits.maintenance.dto.LatestAdoptionDto;
import eu.wohlben.qits.maintenance.entity.MtArtifact;
import eu.wohlben.qits.maintenance.entity.MtRelease;
import eu.wohlben.qits.maintenance.entity.MtRepository;
import eu.wohlben.qits.maintenance.model.RepositoryArchetype;
import eu.wohlben.qits.maintenance.persistence.MaintenanceStore;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The read side of "who is downstream, and did they take it", beside {@link Inventory}'s read side
 * of the inventory and {@link ArtifactGraph}'s of the dependency graph.
 *
 * <p>It sits in the domain jar for the reason those two do: the shapes are the context's, not the
 * web layer's, and {@code service}'s controllers do routing, roles and status codes and nothing
 * else.
 *
 * <h2>Nothing here is stored and nothing here writes</h2>
 *
 * <p>This replaces the read side of the release trains, which read a LOG — rows frozen at the
 * release, in the two tables V8 dropped. Both answers below are computed on every read out of
 * {@code mt_pin} and the SBOM graph, for the reason pending counts are: they are a join of two
 * halves that move on different schedules, and a stored copy is stale between the release that
 * moved one and the scan that moved the other. It is also what fixes the bug the trains had — a
 * membership derived once, one hop deep, could never name the service behind the frontend.
 *
 * <h2>The uuid-vs-name duality, once more</h2>
 *
 * <p>Every repository this inventory holds is known under two spellings: its catalog NAME, which is
 * what every join here is keyed by, and qits-projects' row id, which is what a CALLER is likely to
 * be holding — the release-request page has nothing else, and qits-projects' own adapter addresses
 * this route by the repository row id it already has. Both routes take either, resolved inside the
 * walk against one read of {@code mt_repository}. Answering 404 to a caller holding the id of the
 * very repository that released would be the wedge V5 measured, wearing a different route.
 */
@ApplicationScoped
public class Adoption {

  @Inject DownstreamResolver resolver;

  @Inject AdoptionEvaluator evaluator;

  @Inject MaintenanceStore store;

  /**
   * <b>Contract A</b> — everything downstream of one repository, ordered upstream first.
   *
   * @param spelling the repository by catalog name or by catalog id
   */
  public DownstreamDto downstream(String spelling) {
    return store.memoized(() -> downstreamNow(spelling));
  }

  private DownstreamDto downstreamNow(String spelling) {
    DownstreamResolver.Closure closure = resolver.of(spelling);
    List<DownstreamDto.EntryDto> entries = new ArrayList<>();
    for (DownstreamResolver.Downstream entry : closure.downstream()) {
      entries.add(
          new DownstreamDto.EntryDto(
              entry.repository(),
              entry.catalogId(),
              entry.archetype(),
              entry.depth(),
              entry.via()));
    }
    return new DownstreamDto(closure.repository(), closure.catalogId(), List.copyOf(entries));
  }

  /**
   * How far one released {@code (repository, version)} got.
   *
   * <p><b>No refusal for an unknown release</b> — see {@link AdoptionJourneyDto}. The closure is
   * real whatever was released; a release nothing here knows simply published no coordinate for
   * anybody to be carrying.
   *
   * @param spelling the releasing repository by catalog name or by catalog id
   */
  public AdoptionJourneyDto byRelease(String spelling, String version) {
    return store.memoized(() -> byReleaseNow(spelling, version));
  }

  private AdoptionJourneyDto byReleaseNow(String spelling, String version) {
    AdoptionEvaluator.Journey journey = evaluator.of(spelling, version);

    List<AdoptionJourneyDto.PackageDto> packages = new ArrayList<>();
    for (ReleaseCoordinates.Coordinate coordinate : journey.packages()) {
      packages.add(
          new AdoptionJourneyDto.PackageDto(
              coordinate.ecosystem().wireName(), coordinate.name()));
    }

    List<AdoptionJourneyDto.AdopterDto> adopters = new ArrayList<>();
    for (AdoptionEvaluator.Adopter adopter : journey.adopters()) {
      adopters.add(
          new AdoptionJourneyDto.AdopterDto(
              adopter.repository(),
              adopter.catalogId(),
              adopter.repositoryStatus(),
              adopter.archetype(),
              adopter.depth(),
              adopter.via(),
              adopter.state().name(),
              adopter.adoptedVersion(),
              adopter.adoptedAt()));
    }

    return new AdoptionJourneyDto(
        journey.repository(),
        journey.catalogId(),
        journey.version(),
        List.copyOf(packages),
        List.copyOf(adopters));
  }

  /**
   * How far each library's newest release got adopted (qits-3653).
   *
   * <p>A library is listed when it released an artifact and its newest release has at least one
   * downstream repository. Only libraries: a library's tile is the one place this is shown, and
   * every other repository of this estate would quadruple the answer's cost for nothing. A
   * repository is a library when its inventory row says so ({@code LIBRARY}); one the inventory has
   * no row for is not listed.
   *
   * <p>Its newest release is the newest by {@code occurredAt} of its artifact rows and its ledger
   * rows: a release that published no changed artifact is still a release, and {@link #byRelease}
   * counts what it carries through the versions it left unchanged.
   *
   * <p>The newest releases are read in two queries for the whole estate. Each listed repository
   * then costs one journey, the same computation {@link #byRelease} makes. All journeys share one
   * read memo ({@link MaintenanceStore#memoized}), so each coordinate's history is read once for
   * the whole answer rather than once per parent link of every journey.
   *
   * @param project only repositories of this project, as {@code mt_repository.project} holds it;
   *     null for every project
   */
  public LatestAdoptionDto latest(String project) {
    return store.memoized(() -> latestNow(project));
  }

  private LatestAdoptionDto latestNow(String project) {
    Map<String, MtRepository> byName = new HashMap<>();
    Map<String, String> nameByCatalogId = new HashMap<>();
    for (MtRepository row : store.repositories()) {
      if (row.name == null) {
        continue;
      }
      byName.put(row.name, row);
      if (row.catalogId != null && !row.catalogId.isBlank()) {
        nameByCatalogId.put(row.catalogId, row.name);
      }
    }

    // Only a repository that released an artifact is a candidate. Older artifact rows may still
    // name it by its catalog id, so every spelling is read back as the name.
    Map<String, Newest> newest = new TreeMap<>();
    for (MtArtifact artifact : store.newestArtifactPerName()) {
      if (artifact.repository == null || artifact.version == null) {
        continue;
      }
      String name = nameByCatalogId.getOrDefault(artifact.repository, artifact.repository);
      newest.merge(name, new Newest(artifact.version, artifact.occurredAt), Newest::newer);
    }
    for (MtRelease release : store.newestReleasePerRepository()) {
      newest.computeIfPresent(
          release.repository,
          (name, held) -> held.newer(new Newest(release.version, release.occurredAt)));
    }

    List<LatestAdoptionDto.EntryDto> entries = new ArrayList<>();
    for (Map.Entry<String, Newest> candidate : newest.entrySet()) {
      MtRepository row = byName.get(candidate.getKey());
      if (row == null || !RepositoryArchetype.LIBRARY.name().equals(row.archetype)) {
        continue;
      }
      if (project != null && !project.equals(row.project)) {
        continue;
      }
      AdoptionEvaluator.Journey journey =
          evaluator.of(candidate.getKey(), candidate.getValue().version());
      if (journey.adopters().isEmpty()) {
        continue;
      }
      int adopted = 0;
      for (AdoptionEvaluator.Adopter adopter : journey.adopters()) {
        if (adopter.state() == AdoptionEvaluator.State.ADOPTED) {
          adopted++;
        }
      }
      entries.add(
          new LatestAdoptionDto.EntryDto(
              journey.repository(),
              journey.catalogId(),
              journey.version(),
              adopted,
              journey.adopters().size()));
    }
    return new LatestAdoptionDto(List.copyOf(entries));
  }

  /** A release version and its moment, either of which an older row may lack. */
  private record Newest(String version, Instant occurredAt) {

    /**
     * The later of the two. A moment beats no moment. A tie takes {@code other}, so a ledger row
     * wins over an artifact row of the same moment.
     */
    Newest newer(Newest other) {
      if (other.occurredAt() == null) {
        return this;
      }
      return occurredAt == null || !other.occurredAt().isBefore(occurredAt) ? other : this;
    }
  }
}

package eu.wohlben.qits.maintenance.adoption;

import eu.wohlben.qits.bootstrap.graph.Ecosystem;
import eu.wohlben.qits.maintenance.entity.MtArtifact;
import eu.wohlben.qits.maintenance.entity.MtRepository;
import eu.wohlben.qits.maintenance.latest.VersionOrder;
import eu.wohlben.qits.maintenance.persistence.MaintenanceStore;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * <b>WHAT ONE RELEASE PUT INTO A REGISTRY</b> — the coordinates both halves of an adoption question
 * join on.
 *
 * <p>A release is a {@code (repository, version)}, and everything asked about one is asked against
 * the {@code (ecosystem, name)} pairs it published: the closure asks who PINS one of them ({@link
 * DownstreamResolver}), and the journey asks whose bill of materials CONTAINS one of them ({@link
 * AdoptionEvaluator}). Both need the same answer out of the same table, so it is read in one place
 * rather than derived twice with two chances of disagreeing.
 *
 * <p><b>GITLINK never appears here.</b> {@code mt_artifact} holds the three registry ecosystems only
 * (V3), and the filter below says so out loud rather than relying on it. The gitlink edge — a
 * frontend that is a service's {@code webui} submodule — is not a released coordinate at all: it is
 * a PIN, and {@link DownstreamResolver} unions it in on the pin side under the repository's own
 * name. Evidence for that edge still rides a registry coordinate; see {@link AdoptionEvaluator}.
 */
@ApplicationScoped
public class ReleaseCoordinates {

  @Inject MaintenanceStore store;

  /** One released package, as both the pin side and the SBOM side name it. */
  public record Coordinate(Ecosystem ecosystem, String name) {}

  /**
   * Every registry coordinate this release carries, as far as anything here knows — the keys of
   * {@link #versionsOf}.
   */
  public Set<Coordinate> of(String repository, String version) {
    return new LinkedHashSet<>(versionsOf(repository, version).keySet());
  }

  /**
   * <b>Every registry coordinate this release carries, each at the version it carries it at.</b>
   *
   * <p><b>Release version is not artifact version</b> (publish-if-changed, 2026-10-09). A release
   * {@code V} publishes only the artifacts whose content changed; an unchanged one stays at the
   * version {@code U} it was last published at ("unchanged since U"), and {@code X@V} does not
   * exist. So each coordinate's version is the newest one this repository published at or before
   * {@code V}, in the ecosystem's own order: {@code V} itself for an artifact the release
   * published, {@code U} for one it left unchanged. A consumer carrying {@code U} or later carries
   * what {@code V} shipped of it. Reading only artifacts at exactly {@code V} dropped the unchanged
   * ones, and their consumers read PENDING for ever.
   *
   * <p><b>Only for a release this service knows</b>: one with an {@code mt_release} row, or one that
   * published something at exactly {@code V}. Any other version names no release, carries nothing,
   * and answers empty, as before.
   *
   * <p>Empty is an ordinary answer rather than a gap: a {@code docs}-only release names no
   * coordinate at all, a {@code daemon} release names nothing any manifest pins, and a release whose
   * {@code mt_artifact} rows have not been written yet is one whose sibling consumer has simply not
   * run. Every caller here treats an empty map as "nothing to match on", which is PENDING rather
   * than a refusal.
   */
  public Map<Coordinate, String> versionsOf(String repository, String version) {
    Map<Coordinate, String> versions = new LinkedHashMap<>();
    if (repository == null || version == null) {
      return versions;
    }
    History history = history(repository);
    boolean known =
        history.versions().contains(version)
            || store.releasesOf(repository).stream()
                .anyMatch(release -> version.equals(release.version));
    if (!known) {
      return versions;
    }
    // Each coordinate at the newest version published at or before this release, in the order the
    // artifact rows first name an eligible version of it.
    List<Map.Entry<Integer, Map.Entry<Coordinate, String>>> found = new ArrayList<>();
    for (Map.Entry<Coordinate, Published> entry : history.published().entrySet()) {
      Published published = entry.getValue();
      int at = published.lastAtOrBefore(version);
      if (at < 0) {
        // Everything of it was published after this release: not what it carried.
        continue;
      }
      found.add(
          Map.entry(
              published.firstSeen()[at],
              Map.entry(entry.getKey(), published.versions().get(at))));
    }
    found.sort(Map.Entry.comparingByKey());
    for (Map.Entry<Integer, Map.Entry<Coordinate, String>> entry : found) {
      versions.put(entry.getValue().getKey(), entry.getValue().getValue());
    }
    return versions;
  }

  /**
   * What one repository ever published, read once per answer ({@link MaintenanceStore#remember}),
   * qits-3653. {@link #versionsOf} runs once per adopter of every journey, and scanning the
   * repository's every artifact row with a version parse per row each time was most of the
   * adoption answers' cost.
   *
   * @param versions every artifact version it published, for "is this a release we know"
   * @param published each registry coordinate's versions, in its ecosystem's order
   */
  private record History(Set<String> versions, Map<Coordinate, Published> published) {}

  /**
   * One coordinate's published versions, ascending and without versions its order ranks equal (the
   * first row's spelling stays, as the scan this replaces kept it). {@code firstSeen[i]} is the
   * earliest artifact row naming any of {@code versions[0..i]}, which orders the coordinates as the
   * scan inserted them.
   */
  private record Published(Comparator<String> order, List<String> versions, int[] firstSeen) {

    /** The index of the newest version at or before {@code release}; -1 when there is none. */
    int lastAtOrBefore(String release) {
      int low = 0;
      int high = versions.size() - 1;
      int answer = -1;
      while (low <= high) {
        int middle = (low + high) >>> 1;
        if (order.compare(versions.get(middle), release) <= 0) {
          answer = middle;
          low = middle + 1;
        } else {
          high = middle - 1;
        }
      }
      return answer;
    }
  }

  private History history(String repository) {
    return store.remember(
        Arrays.asList("coordinates.history", repository),
        () -> {
          List<MtArtifact> artifacts = store.artifactsOfRepository(spellings(repository));
          Set<String> versions = new HashSet<>();
          Map<Coordinate, List<Map.Entry<String, Integer>>> rows = new LinkedHashMap<>();
          for (int index = 0; index < artifacts.size(); index++) {
            MtArtifact artifact = artifacts.get(index);
            if (artifact.version != null) {
              versions.add(artifact.version);
            }
            Optional<Ecosystem> ecosystem =
                Ecosystem.of(artifact.ecosystem).filter(found -> found != Ecosystem.GITLINK);
            if (ecosystem.isEmpty() || artifact.version == null || artifact.version.isBlank()) {
              continue;
            }
            rows.computeIfAbsent(
                    new Coordinate(ecosystem.get(), artifact.name), key -> new ArrayList<>())
                .add(Map.entry(artifact.version, index));
          }
          Map<Coordinate, Published> published = new LinkedHashMap<>();
          for (Map.Entry<Coordinate, List<Map.Entry<String, Integer>>> entry : rows.entrySet()) {
            Comparator<String> order = VersionOrder.comparator(entry.getKey().ecosystem());
            // A stable sort, so of versions ranked equal the first row's comes first.
            List<Map.Entry<String, Integer>> sorted = new ArrayList<>(entry.getValue());
            sorted.sort((left, right) -> order.compare(left.getKey(), right.getKey()));
            List<String> distinct = new ArrayList<>();
            List<Integer> first = new ArrayList<>();
            for (Map.Entry<String, Integer> row : sorted) {
              int last = distinct.size() - 1;
              if (last >= 0 && order.compare(distinct.get(last), row.getKey()) == 0) {
                first.set(last, Math.min(first.get(last), row.getValue()));
                continue;
              }
              distinct.add(row.getKey());
              first.add(row.getValue());
            }
            int[] firstSeen = new int[first.size()];
            for (int i = 0; i < firstSeen.length; i++) {
              firstSeen[i] = i == 0 ? first.get(i) : Math.min(firstSeen[i - 1], first.get(i));
            }
            published.put(entry.getKey(), new Published(order, List.copyOf(distinct), firstSeen));
          }
          return new History(Set.copyOf(versions), published);
        });
  }

  /**
   * Every string this repository's artifact rows may carry: its catalog name, and the catalog id
   * that rows written before the listener learned to resolve it still hold.
   */
  public List<String> spellings(String repository) {
    Optional<MtRepository> row = store.repository(repository);
    String catalogId = row.map(found -> found.catalogId).orElse(null);
    return catalogId == null || catalogId.isBlank()
        ? List.of(repository)
        : List.of(repository, catalogId);
  }
}

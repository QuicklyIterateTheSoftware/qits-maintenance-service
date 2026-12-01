package eu.wohlben.qits.maintenance.bump.changelog;

import static org.junit.jupiter.api.Assertions.assertEquals;

import eu.wohlben.qits.bootstrap.graph.Ecosystem;
import eu.wohlben.qits.maintenance.dto.SkippedVersionDto;
import eu.wohlben.qits.maintenance.pending.Change;
import eu.wohlben.qits.maintenance.persistence.MaintenanceStore.BumpDependency;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The rows {@link DependencyProvenance} records for one bump's changes (qits-2994): one per change
 * in its order, an internal one with its range's versions, requests and tickets, an external one
 * with none — and a changelog that cannot be read is "not read", never a failure.
 */
class DependencyProvenanceTest {

  private static final Change INTERNAL =
      Change.of(
          Ecosystem.MAVEN,
          "service/pom.xml",
          "eu.wohlben.qits:qits-platform-access-monorepo-pacts-qits-projects-service",
          "2026.1127.205740",
          "2026.1130.173024",
          "property:pacts.version");

  private static final Change EXTERNAL =
      Change.of(
          Ecosystem.MAVEN, "pom.xml", "io.quarkus.platform:quarkus-bom", "3.40.0", "3.40.1", null);

  private static final Change GITLINK =
      Change.of(
          Ecosystem.GITLINK,
          "components/qits-ci/qits-ci-frontend",
          "qits-ci-frontend",
          "0123456789abcdef0123456789abcdef01234567",
          "2026.1130.1",
          null);

  private static final String UPSTREAM = "qits-platform-access-monorepo";

  @Test
  void eachChangeIsOneRowWithItsRangeOrNone() {
    Map<Change, ChangelogRange> ranges = new LinkedHashMap<>();
    ranges.put(
        INTERNAL,
        new ChangelogRange(
            UPSTREAM,
            List.of("2026.1128.82456", "2026.1130.173024"),
            Map.of("2026.1128.82456", UPSTREAM + "-rr-269")));
    ranges.put(GITLINK, new ChangelogRange("qits-ci-frontend", List.of("2026.1130.1")));
    List<String> asked = new ArrayList<>();

    List<BumpDependency> rows =
        DependencyProvenance.dependencies(
            List.of(INTERNAL, EXTERNAL, GITLINK),
            ranges,
            (repository, version) -> {
              asked.add(repository + " " + version);
              return switch (version) {
                case "2026.1128.82456" -> Optional.of(List.of("qits-2743"));
                case "2026.1130.1" -> throw new IllegalStateException("the docs store fell over");
                default -> Optional.empty();
              };
            });

    assertEquals(
        List.of(
            new BumpDependency(
                "maven",
                "service/pom.xml",
                INTERNAL.name(),
                "2026.1127.205740",
                "2026.1130.173024",
                UPSTREAM,
                List.of(
                    new SkippedVersionDto(
                        "2026.1128.82456", UPSTREAM + "-rr-269", List.of("qits-2743"), true),
                    new SkippedVersionDto("2026.1130.173024", null, List.of(), false))),
            new BumpDependency(
                "maven",
                "pom.xml",
                "io.quarkus.platform:quarkus-bom",
                "3.40.0",
                "3.40.1",
                null,
                List.of()),
            new BumpDependency(
                "gitlink",
                "components/qits-ci/qits-ci-frontend",
                "qits-ci-frontend",
                "0123456789abcdef0123456789abcdef01234567",
                "2026.1130.1",
                "qits-ci-frontend",
                List.of(new SkippedVersionDto("2026.1130.1", null, List.of(), false)))),
        rows);
    assertEquals(
        List.of(
            UPSTREAM + " 2026.1128.82456",
            UPSTREAM + " 2026.1130.173024",
            "qits-ci-frontend 2026.1130.1"),
        asked);
  }

  /** Two coordinates of one reactor share a range: each changelog is read once per bump. */
  @Test
  void aChangelogSharedByTwoChangesIsReadOnce() {
    Change other =
        Change.of(
            Ecosystem.MAVEN,
            "pom.xml",
            "eu.wohlben.qits:qits-platform-access-commands",
            "2026.1127.205740",
            "2026.1130.173024",
            null);
    ChangelogRange range = new ChangelogRange(UPSTREAM, List.of("2026.1130.173024"));
    List<String> asked = new ArrayList<>();

    List<BumpDependency> rows =
        DependencyProvenance.dependencies(
            List.of(INTERNAL, other),
            Map.of(INTERNAL, range, other, range),
            (repository, version) -> {
              asked.add(version);
              return Optional.of(List.of("qits-2844"));
            });

    assertEquals(List.of("2026.1130.173024"), asked);
    assertEquals(rows.get(0).versions(), rows.get(1).versions());
  }
}

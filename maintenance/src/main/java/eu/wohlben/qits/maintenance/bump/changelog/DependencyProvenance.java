package eu.wohlben.qits.maintenance.bump.changelog;

import eu.wohlben.qits.maintenance.bump.Calver;
import eu.wohlben.qits.maintenance.dto.DependencyChangeDto;
import eu.wohlben.qits.maintenance.dto.DependencyChangesDto;
import eu.wohlben.qits.maintenance.dto.DependencyCommitDto;
import eu.wohlben.qits.maintenance.dto.SkippedVersionDto;
import eu.wohlben.qits.maintenance.entity.MtBump;
import eu.wohlben.qits.maintenance.entity.MtBumpDependency;
import eu.wohlben.qits.maintenance.pending.Change;
import eu.wohlben.qits.maintenance.persistence.MaintenanceStore;
import eu.wohlben.qits.maintenance.persistence.MaintenanceStore.BumpDependency;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiFunction;
import org.jboss.logging.Logger;

/**
 * <b>WHAT A BUMP COMMIT MOVED, AND WHERE EACH MOVE CAME FROM</b> (qits-2994, epic qits-2913): the
 * {@code mt_bump_dependency} rows, written and read.
 *
 * <p><b>Written in the pass that proves the changelogs</b> ({@code AutomationService.changelogs}),
 * once every range resolved and the bump is about to be sent: one row per change, its range's
 * versions each with the release request the docs listing names and the tickets the last line of
 * its {@code CHANGELOG.md} names — the line {@code qits changelog bump-message} reads a few minutes
 * later for the subject, so the two agree. A change with no range (an external pin, a repository
 * that predates changelogs) is a row with no upstream and no versions.
 *
 * <p><b>Provenance never fails, delays or blocks a bump.</b> It is recorded AFTER the checks that
 * decide, it decides nothing, and every failure in it is absorbed: a document that cannot be read
 * is {@code ticketsRead: false}, and a write that fails is a WARN line and no rows. A bump that
 * recorded nothing still ships.
 *
 * <p><b>Read by commit</b>: {@code GET /dependency-changes?sha=} matches {@code mt_bump.result_sha},
 * the newest finished bump winning where several pushed one commit.
 */
@ApplicationScoped
public class DependencyProvenance {

  private static final Logger LOG = Logger.getLogger(DependencyProvenance.class);

  @Inject MaintenanceStore store;

  @Inject ChangelogClient changelogs;

  /**
   * Records what {@code row} is about to send, replacing whatever an earlier attempt recorded.
   * Never throws.
   */
  public void record(MtBump row, List<Change> changes, Map<Change, ChangelogRange> ranges) {
    try {
      store.replaceBumpDependencies(
          row.id, dependencies(changes, ranges, changelogs::associatedTickets));
    } catch (RuntimeException e) {
      LOG.warnf(
          e,
          "The dependency changes of bump %s (%s) were not recorded; the bump goes on",
          row.id,
          row.repository);
    }
  }

  /**
   * The rows of one bump's changes, in their order. {@code tickets} is asked once per (repository,
   * version) and its failures read as "not read".
   */
  static List<BumpDependency> dependencies(
      List<Change> changes,
      Map<Change, ChangelogRange> ranges,
      BiFunction<String, String, Optional<List<String>>> tickets) {
    Map<String, Optional<List<String>>> read = new HashMap<>();
    List<BumpDependency> rows = new ArrayList<>();
    for (Change change : changes == null ? List.<Change>of() : changes) {
      ChangelogRange range = ranges == null ? null : ranges.get(change);
      List<SkippedVersionDto> versions = new ArrayList<>();
      if (range != null) {
        for (String version : range.versions().stream().sorted(Calver.ORDER).toList()) {
          Optional<List<String>> named =
              read.computeIfAbsent(
                  range.repository() + " " + version,
                  key -> ticketsOf(tickets, range.repository(), version));
          versions.add(
              new SkippedVersionDto(
                  version,
                  range.releaseRequests().get(version),
                  named.orElse(List.of()),
                  named.isPresent()));
        }
      }
      rows.add(
          new BumpDependency(
              change.ecosystem(),
              change.manifestPath(),
              change.name(),
              change.from(),
              change.to(),
              range == null ? null : range.repository(),
              versions));
    }
    return rows;
  }

  private static Optional<List<String>> ticketsOf(
      BiFunction<String, String, Optional<List<String>>> tickets,
      String repository,
      String version) {
    try {
      Optional<List<String>> named = tickets.apply(repository, version);
      return named == null ? Optional.empty() : named;
    } catch (RuntimeException e) {
      return Optional.empty();
    }
  }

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

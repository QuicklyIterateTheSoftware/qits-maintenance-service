package eu.wohlben.qits.maintenance.control;

import eu.wohlben.qits.maintenance.adoption.ReleaseLedger;
import eu.wohlben.qits.maintenance.entity.MtRepository;
import eu.wohlben.qits.maintenance.githost.FileLookup;
import eu.wohlben.qits.maintenance.githost.GitHostReader;
import eu.wohlben.qits.maintenance.manifest.ReleaseConfig;
import eu.wohlben.qits.maintenance.persistence.MaintenanceStore;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jboss.logging.Logger;

/**
 * <b>WHICH PROVIDERS ONE RELEASE DECLARED A PACT AGAINST</b> (qits-3183): the {@code
 * contracts.pacts} keys of {@code .config/qits/release.yml} at {@code refs/tags/<version>}.
 *
 * <p>The pact jars cannot answer it. A jar is published only when the pact CHANGES, and a release
 * that drops the pact publishes nothing, so the newest jar at or below a deployed version names a
 * pact that version may no longer have. Only the release's own tree says, and {@code main} would
 * be the wrong tree: a rollback version may still declare what {@code main} has dropped.
 *
 * <p><b>Read once.</b> A tag never moves, so an answer is stored in {@code
 * mt_release_pact_providers} and never asked again. A file the tag does not carry declares nothing,
 * and that is an answer too.
 *
 * <p><b>Unknown is not "none".</b> A repository with no inventory row (no project to address it
 * by), a git host that cannot be asked, a tag it does not hold, or a file that does not parse is
 * {@link Optional#empty()}, and nothing is stored. The caller keeps the pact then: a gate that
 * verifies one pact too many costs a run, and one that skips a pact a serving consumer still makes
 * ships a break.
 */
@ApplicationScoped
public class ReleasedPactProviders {

  private static final Logger LOG = Logger.getLogger(ReleasedPactProviders.class);

  @Inject MaintenanceStore store;

  @Inject GitHostReader gitHost;

  Clock clock = Clock.systemUTC();

  /** Every answer stored for one repository, by version, to look versions up in. */
  public Map<String, List<String>> stored(String repository) {
    return store.releasePactProviders(repository);
  }

  /**
   * The providers {@code repository}'s release {@code version} declared a pact against, from
   * {@code stored} when it holds the version, else read at the tag and stored.
   *
   * @param stored what {@link #stored} answered for this repository
   * @return the providers, sorted; empty when the release could not be read
   */
  public Optional<List<String>> of(
      String repository, String version, Map<String, List<String>> stored) {
    List<String> known = stored.get(version);
    if (known != null) {
      return Optional.of(known);
    }
    Optional<String> project = store.repository(repository).map((MtRepository row) -> row.project);
    if (project.isEmpty() || project.get() == null || project.get().isBlank()) {
      LOG.debugf("%s has no inventory row to address its tag %s by", repository, version);
      return Optional.empty();
    }
    FileLookup file =
        gitHost.blob(
            project.get(), repository, ReleaseLedger.TAG_PREFIX + version, ReleaseConfig.PATH);
    List<String> providers;
    switch (file.status()) {
      case FOUND -> {
        ReleaseConfig.Parsed parsed = ReleaseConfig.parse(file.content());
        if (parsed.problem() != null) {
          LOG.warnf("%s %s: %s; its pacts are kept", repository, version, parsed.problem());
          return Optional.empty();
        }
        providers = parsed.providers();
      }
      case ABSENT -> providers = List.of();
      default -> {
        LOG.warnf(
            "%s %s's %s could not be read (%s%s); its pacts are kept",
            repository,
            version,
            ReleaseConfig.PATH,
            file.status(),
            file.message() == null ? "" : ": " + file.message());
        return Optional.empty();
      }
    }
    try {
      store.recordReleasePactProviders(repository, version, providers, Instant.now(clock));
    } catch (RuntimeException e) {
      // The answer stands; only the memory of it is lost, and the next ask reads the tag again.
      LOG.warnf("The pact providers of %s %s could not be stored: %s", repository, version, e);
    }
    return Optional.of(providers);
  }
}

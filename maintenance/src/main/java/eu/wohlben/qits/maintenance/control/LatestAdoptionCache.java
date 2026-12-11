package eu.wohlben.qits.maintenance.control;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.maintenance.dto.LatestAdoptionDto;
import eu.wohlben.qits.maintenance.entity.MtLatestAdoption;
import eu.wohlben.qits.maintenance.persistence.MaintenanceStore;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * {@link Adoption#latest} as it last answered, per project (qits-3653).
 *
 * <p>The answer walks every library's downstream closure over the whole estate's release history,
 * which takes seconds, and the Components page reads it on every visit. What it reads changes only
 * when a write lands: a release, an artifact or its document, a scan of the pins, a catalog change.
 * The store counts those writes ({@link MaintenanceStore#adoptionInputs}), so a held answer is
 * served at once, and {@link #refresh} recomputes the ones whose inputs changed since. A project
 * asked for the first time is computed while the caller waits, and held from then on if the
 * inventory knows it; a name it does not know is computed on every read and never held.
 *
 * <p>Every held answer is also kept in {@code mt_latest_adoption}. After a restart the kept answers
 * are loaded on first use and served at once, but marked stale: the count of writes starts again
 * at zero and says nothing about what changed while the service was down, so the next refresh
 * recomputes them.
 *
 * <p>Between a write and the next refresh the answer is one refresh old: the page shows the counts
 * of a minute ago rather than waiting for them.
 *
 * <p>Off in the test profile ({@code qits.maintenance.adoption.latest-cache}): a test writes rows
 * and reads the answer at once, and a held answer would be the previous test's.
 */
@ApplicationScoped
public class LatestAdoptionCache {

  private static final Logger LOG = Logger.getLogger(LatestAdoptionCache.class);

  /** The input count of an answer loaded from the table: below any count, so always stale. */
  private static final long STALE = -1;

  @Inject Adoption adoption;

  @Inject MaintenanceStore store;

  @Inject ObjectMapper json;

  @ConfigProperty(name = "qits.maintenance.adoption.latest-cache", defaultValue = "true")
  boolean enabled;

  /** An answer, and the count of input writes it saw. */
  private record Held(long inputs, LatestAdoptionDto answer) {}

  /** By project; the empty string for every project. */
  private final Map<String, Held> held = new ConcurrentHashMap<>();

  /** Whether the kept answers were loaded since the start. */
  private volatile boolean loaded;

  /** The answer for {@code project}, held when there is one; see the class comment. */
  public LatestAdoptionDto latest(String project) {
    if (!enabled) {
      return adoption.latest(project);
    }
    load();
    Held answer = held.get(key(project));
    if (answer != null) {
      return answer.answer();
    }
    // Only a project the inventory knows is held: any other name would add an entry that every
    // refresh walks again, and the caller chooses the name.
    return known(project) ? compute(project).answer() : adoption.latest(project);
  }

  /**
   * Recomputes every held answer whose inputs changed since it was computed, or every held answer
   * when {@code all}.
   *
   * @return how many were recomputed
   */
  public int refresh(boolean all) {
    if (!enabled) {
      return 0;
    }
    load();
    long inputs = store.adoptionInputs();
    int recomputed = 0;
    for (Map.Entry<String, Held> entry : List.copyOf(held.entrySet())) {
      if (!all && entry.getValue().inputs() >= inputs) {
        continue;
      }
      String project = entry.getKey().isEmpty() ? null : entry.getKey();
      try {
        compute(project);
        recomputed++;
      } catch (RuntimeException e) {
        // The held answer stays; the next refresh tries again.
        LOG.warnf(e, "The latest adoption of %s could not be recomputed.", entry.getKey());
      }
    }
    return recomputed;
  }

  /** Forgets every held answer in memory; the kept ones are loaded again on next use. */
  public void forget() {
    held.clear();
    loaded = false;
  }

  /** Loads the kept answers once, as stale; a held answer computed meanwhile wins. */
  private void load() {
    if (loaded) {
      return;
    }
    synchronized (this) {
      if (loaded) {
        return;
      }
      try {
        for (MtLatestAdoption row : store.keptLatestAdoptions()) {
          try {
            LatestAdoptionDto answer = json.readValue(row.answer, LatestAdoptionDto.class);
            held.putIfAbsent(row.project, new Held(STALE, answer));
          } catch (JsonProcessingException e) {
            LOG.warnf(e, "The kept latest adoption of '%s' is unreadable; it is computed again.",
                row.project);
          }
        }
        loaded = true;
      } catch (RuntimeException e) {
        // Without the kept answers each project is computed on its first read; try again later.
        LOG.warnf(e, "The kept latest adoptions could not be read.");
      }
    }
  }

  private Held compute(String project) {
    // Read the count first: a write landing during the walk leaves the answer older than the
    // count, and the next refresh recomputes it.
    long inputs = store.adoptionInputs();
    Held answer = new Held(inputs, adoption.latest(project));
    Held kept =
        held.merge(
            key(project), answer, (old, fresh) -> fresh.inputs() >= old.inputs() ? fresh : old);
    if (kept == answer) {
      keep(key(project), answer.answer());
    }
    return answer;
  }

  /** Writes an answer to the table; a failure leaves it held in memory only. */
  private void keep(String key, LatestAdoptionDto answer) {
    try {
      store.keepLatestAdoption(key, json.writeValueAsString(answer), Instant.now());
    } catch (JsonProcessingException | RuntimeException e) {
      LOG.warnf(e, "The latest adoption of '%s' could not be kept.", key);
    }
  }

  private boolean known(String project) {
    return project == null
        || store.repositories().stream().anyMatch(row -> project.equals(row.project));
  }

  private static String key(String project) {
    return project == null ? "" : project;
  }
}

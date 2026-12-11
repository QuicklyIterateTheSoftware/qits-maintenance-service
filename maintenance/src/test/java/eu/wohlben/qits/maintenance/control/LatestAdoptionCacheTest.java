package eu.wohlben.qits.maintenance.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.maintenance.dto.LatestAdoptionDto;
import eu.wohlben.qits.maintenance.entity.MtLatestAdoption;
import eu.wohlben.qits.maintenance.entity.MtRepository;
import eu.wohlben.qits.maintenance.persistence.MaintenanceStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class LatestAdoptionCacheTest {

  /** Counts the walks and answers a fresh value each time. */
  private static final class Walks extends Adoption {
    final List<String> asked = new ArrayList<>();

    @Override
    public LatestAdoptionDto latest(String project) {
      asked.add(String.valueOf(project));
      return new LatestAdoptionDto(
          List.of(new LatestAdoptionDto.EntryDto("lib", "r-lib", "v" + asked.size(), 1, 2)));
    }
  }

  /** The write count, moved by the test, and an inventory of the projects qits and other. */
  private static final class Writes extends MaintenanceStore {
    long inputs;

    @Override
    public long adoptionInputs() {
      return inputs;
    }

    @Override
    public List<MtRepository> repositories() {
      return List.of(row("qits"), row("other"));
    }

    private static MtRepository row(String project) {
      MtRepository row = new MtRepository();
      row.project = project;
      return row;
    }

    /** The kept answers, by project, as the table would hold them. */
    final Map<String, String> kept = new LinkedHashMap<>();

    @Override
    public void keepLatestAdoption(String project, String answer, Instant computedAt) {
      kept.put(project, answer);
    }

    @Override
    public List<MtLatestAdoption> keptLatestAdoptions() {
      return kept.entrySet().stream()
          .map(
              entry -> {
                MtLatestAdoption row = new MtLatestAdoption();
                row.project = entry.getKey();
                row.answer = entry.getValue();
                return row;
              })
          .toList();
    }
  }

  private final Walks walks = new Walks();
  private final Writes writes = new Writes();
  private final LatestAdoptionCache cache = new LatestAdoptionCache();

  @BeforeEach
  void wire() {
    cache.adoption = walks;
    cache.store = writes;
    cache.json = new ObjectMapper();
    cache.enabled = true;
  }

  /** A cache over the same store and walks, as the service is after a restart. */
  private LatestAdoptionCache restarted() {
    LatestAdoptionCache next = new LatestAdoptionCache();
    next.adoption = walks;
    next.store = writes;
    next.json = new ObjectMapper();
    next.enabled = true;
    return next;
  }

  @Test
  void theFirstReadWalksAndLaterReadsAreHeld() {
    LatestAdoptionDto first = cache.latest("qits");

    assertSame(first, cache.latest("qits"));
    assertEquals(List.of("qits"), walks.asked);
  }

  @Test
  void eachProjectAndTheWholeEstateAreHeldApart() {
    cache.latest("qits");
    cache.latest(null);
    cache.latest("other");
    cache.latest(null);

    assertEquals(List.of("qits", "null", "other"), walks.asked);
  }

  @Test
  void aRefreshWithoutWritesWalksNothing() {
    cache.latest("qits");

    assertEquals(0, cache.refresh(false));
    assertEquals(1, walks.asked.size());
  }

  @Test
  void aWriteMakesTheNextRefreshWalkAndTheNewAnswerIsServed() {
    LatestAdoptionDto old = cache.latest("qits");
    writes.inputs++;

    // Until the refresh, the held answer is served at once.
    assertSame(old, cache.latest("qits"));
    assertEquals(1, cache.refresh(false));

    LatestAdoptionDto fresh = cache.latest("qits");
    assertEquals("v2", fresh.repositories().get(0).version());
    assertEquals(0, cache.refresh(false));
  }

  @Test
  void theNightlyRefreshWalksEveryHeldAnswer() {
    cache.latest("qits");
    cache.latest(null);

    assertEquals(2, cache.refresh(true));
    assertEquals(4, walks.asked.size());
  }

  @Test
  void aProjectTheInventoryDoesNotKnowIsNeverHeld() {
    cache.latest("nobody");
    cache.latest("nobody");

    assertEquals(List.of("nobody", "nobody"), walks.asked);
    assertEquals(0, cache.refresh(true));
  }

  @Test
  void aComputedAnswerIsKept() {
    cache.latest("qits");
    cache.latest(null);

    assertEquals(List.of("qits", ""), List.copyOf(writes.kept.keySet()));
  }

  @Test
  void afterARestartTheKeptAnswerIsServedAtOnceAndRecomputedByTheNextRefresh() {
    cache.latest("qits");
    LatestAdoptionCache next = restarted();

    assertEquals("v1", next.latest("qits").repositories().get(0).version());
    assertEquals(1, walks.asked.size(), "served from the table, not walked");

    // Kept answers are stale: the write count started again and says nothing about the downtime.
    assertEquals(1, next.refresh(false));
    assertEquals("v2", next.latest("qits").repositories().get(0).version());
    assertEquals("v2", restarted().latest("qits").repositories().get(0).version());
  }

  @Test
  void anUnknownProjectIsNeverKept() {
    cache.latest("nobody");

    assertTrue(writes.kept.isEmpty());
  }

  @Test
  void offItWalksOnEveryRead() {
    cache.enabled = false;

    cache.latest("qits");
    cache.latest("qits");

    assertEquals(2, walks.asked.size());
    assertEquals(0, cache.refresh(true));
  }
}

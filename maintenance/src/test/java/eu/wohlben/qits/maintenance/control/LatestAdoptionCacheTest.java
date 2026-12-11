package eu.wohlben.qits.maintenance.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import eu.wohlben.qits.maintenance.dto.LatestAdoptionDto;
import eu.wohlben.qits.maintenance.entity.MtRepository;
import eu.wohlben.qits.maintenance.persistence.MaintenanceStore;
import java.util.ArrayList;
import java.util.List;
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
  }

  private final Walks walks = new Walks();
  private final Writes writes = new Writes();
  private final LatestAdoptionCache cache = new LatestAdoptionCache();

  @BeforeEach
  void wire() {
    cache.adoption = walks;
    cache.store = writes;
    cache.enabled = true;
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
  void offItWalksOnEveryRead() {
    cache.enabled = false;

    cache.latest("qits");
    cache.latest("qits");

    assertEquals(2, walks.asked.size());
    assertEquals(0, cache.refresh(true));
  }
}

package eu.wohlben.qits.maintenance.bump;

import com.fasterxml.jackson.databind.JsonNode;
import eu.wohlben.qits.maintenance.peer.PeerAnswer;
import eu.wohlben.qits.maintenance.peer.PeerClient;
import eu.wohlben.qits.maintenance.peer.PeerTarget;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.List;

/**
 * The one call this service makes to qits-system: how much release room the estate's targets have
 * (qits-1769, updated for {@code releaseMemory} in qits-3828), from one read of {@code GET
 * /system/api/targets}.
 *
 * <p><b>Why {@code releaseMemory} and not {@code ci} slots.</b> Since qits-release replaced qits-ci
 * (epic qits-3367), release builds run as memory-metered {@code RELEASE} leases against each
 * target's {@code releaseMemory} budget (in MB) rather than deprecated {@code ci} slot counts. A
 * connected, unquarantined target with {@code releaseMemory == null} offers no release capacity.
 *
 * <p><b>Nothing throws.</b> An unreachable qits-system, a body that is not an array, or a target
 * missing one of the fields the rule needs is an UNREADABLE {@link Targets}, carrying the sentence
 * — never an empty pool, which would read as "no room" for the wrong reason.
 */
@ApplicationScoped
public class SystemClient {

  /** Every target qits-system knows, with its release memory budget. */
  public static final String TARGETS_PATH = "/system/api/targets";

  /**
   * Release memory budget counted as one concurrent maintenance bump slot, in megabytes (qits-3828).
   * Matches the canonical 4 GB release step unit (4000 MB).
   */
  public static final int BUMP_MEMORY_MB = 4000;

  @Inject PeerClient peers;

  /**
   * Release memory offered and in use on one target, in megabytes.
   *
   * @param total megabytes the target offers to release steps ({@code releaseMemory.total})
   * @param used megabytes currently leased by release steps ({@code releaseMemory.used})
   * @param free megabytes currently free for new release steps ({@code releaseMemory.free})
   */
  public record ReleaseMemory(int total, int used, int free) {}

  /**
   * One target as the maintenance bump gate sees it.
   *
   * @param name the target's name, for a sentence
   * @param connected whether its runner is connected
   * @param quarantined whether it is quarantined
   * @param releaseMemory the target's release memory budget in MB, or null when it offers none
   */
  public record Target(
      String name, boolean connected, boolean quarantined, ReleaseMemory releaseMemory) {

    /** What the allocator grants on at all: connected and not quarantined. */
    public boolean eligible() {
      return connected && !quarantined;
    }

    /**
     * How many more concurrent bumps this target's currently free release memory can host, in units
     * of {@link #BUMP_MEMORY_MB}. Zero when the target offers no release memory.
     */
    public int freeRelease() {
      if (releaseMemory == null || releaseMemory.total() <= 0) {
        return 0;
      }
      return Math.max(0, releaseMemory.free()) / BUMP_MEMORY_MB;
    }

    /**
     * How many concurrent bumps this target could hold at once when idle, in units of {@link
     * #BUMP_MEMORY_MB}. Zero when the target offers no release memory.
     */
    public int releaseCapacity() {
      if (releaseMemory == null || releaseMemory.total() <= 0) {
        return 0;
      }
      return releaseMemory.total() / BUMP_MEMORY_MB;
    }

    /** Total release memory offered by this target, in MB (0 when none). */
    public int releaseMemoryTotalMb() {
      return releaseMemory == null ? 0 : Math.max(0, releaseMemory.total());
    }

    /** Free release memory on this target, in MB (0 when none). */
    public int releaseMemoryFreeMb() {
      if (releaseMemory == null || releaseMemory.total() <= 0) {
        return 0;
      }
      return Math.max(0, releaseMemory.free());
    }
  }

  /**
   * What qits-system said about its targets.
   *
   * @param targets every target it listed, eligible or not; empty when unreadable
   * @param error why the listing could not be read, or null
   */
  public record Targets(List<Target> targets, String error) {

    /** Whether the listing answered. An unreadable one is not an empty pool. */
    public boolean readable() {
      return error == null;
    }

    /** Connected, unquarantined targets: the only ones the allocator grants on. */
    public List<Target> eligible() {
      return targets.stream().filter(Target::eligible).toList();
    }

    /** Concurrent bump slots free across the eligible targets' release memory, summed. */
    public int freeRelease() {
      return eligible().stream().mapToInt(Target::freeRelease).sum();
    }

    /** Concurrent bump slots the eligible targets' release memory can hold at once, summed. */
    public int releaseCapacity() {
      return eligible().stream().mapToInt(Target::releaseCapacity).sum();
    }

    /** Total release memory offered by eligible targets, in MB. */
    public int releaseMemoryTotalMb() {
      return eligible().stream().mapToInt(Target::releaseMemoryTotalMb).sum();
    }

    /** Free release memory across eligible targets, in MB. */
    public int releaseMemoryFreeMb() {
      return eligible().stream().mapToInt(Target::releaseMemoryFreeMb).sum();
    }

    static Targets unreadable(String error) {
      return new Targets(List.of(), error);
    }
  }

  /**
   * Every target qits-system lists, from one read of {@code GET /system/api/targets}.
   *
   * <p>A target must carry {@code connected}, {@code quarantined} and {@code releaseMemory} (either
   * {@code null} or an object with integer {@code total}, {@code used} and {@code free}), or the
   * whole answer is unreadable: guessing a missing field as empty would read as "no room" for the
   * wrong reason.
   */
  public Targets targets() {
    PeerAnswer answer = peers.get(PeerTarget.SYSTEM, TARGETS_PATH).answer();
    if (!answer.ok()) {
      return Targets.unreadable("qits-system's targets could not be read: " + answer.failure());
    }
    JsonNode body = answer.json();
    if (body == null || !body.isArray()) {
      return Targets.unreadable("qits-system's targets answer was not a JSON array");
    }
    List<Target> targets = new ArrayList<>();
    for (JsonNode node : body) {
      String name = node.path("name").asText("target #" + targets.size());
      if (!node.path("connected").isBoolean()
          || !node.path("quarantined").isBoolean()
          || !node.has("releaseMemory")) {
        return Targets.unreadable(
            "qits-system's target "
                + name
                + " carried no connected, quarantined or releaseMemory");
      }
      JsonNode memoryNode = node.get("releaseMemory");
      ReleaseMemory releaseMemory = null;
      if (!memoryNode.isNull()) {
        if (!memoryNode.isObject()
            || !memoryNode.path("total").isInt()
            || !memoryNode.path("used").isInt()
            || !memoryNode.path("free").isInt()) {
          return Targets.unreadable(
              "qits-system's target "
                  + name
                  + " carried releaseMemory without integer total, used and free");
        }
        releaseMemory =
            new ReleaseMemory(
                Math.max(0, memoryNode.get("total").asInt()),
                Math.max(0, memoryNode.get("used").asInt()),
                Math.max(0, memoryNode.get("free").asInt()));
      }
      targets.add(
          new Target(
              name,
              node.get("connected").asBoolean(),
              node.get("quarantined").asBoolean(),
              releaseMemory));
    }
    return new Targets(List.copyOf(targets), null);
  }
}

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
 * The one call this service makes to qits-system: how many release requests the estate's targets
 * can still take, from one read of {@code GET /system/api/targets} (qits-1769; by memory in
 * qits-3828, by requests since qits-4019).
 *
 * <p><b>Why requests and not memory.</b> Since qits-4005 qits-system gives each node exactly as
 * many release requests as it builds at once, {@code releaseMemory.requestsAtOnce}, and leaves the
 * rest waiting unprovisioned. A bump is one more release request, so the room for one is how many
 * more requests the node is given now, {@code releaseMemory.requestsFree}: qits-system's own
 * admission check, asked once more for each, so this service never re-derives the figure and the
 * two cannot disagree. Dividing free MB by a fixed request size (qits-3828) counted room the
 * per-node cap does not give, and counted a request that waits at a gate, holding memory and
 * building nothing, as busy. A connected, unquarantined target with {@code releaseMemory == null}
 * takes no release request.
 *
 * <p><b>Nothing throws.</b> An unreachable qits-system, a body that is not an array, or a target
 * missing one of the fields the rule needs is an UNREADABLE {@link Targets}, carrying the sentence
 * — never an empty pool, which would read as "no room" for the wrong reason.
 */
@ApplicationScoped
public class SystemClient {

  /** Every target qits-system knows, with its release memory and request cap. */
  public static final String TARGETS_PATH = "/system/api/targets";

  @Inject PeerClient peers;

  /**
   * Release memory and release requests on one target.
   *
   * @param total megabytes the target offers to release steps ({@code releaseMemory.total})
   * @param used megabytes currently leased by release steps ({@code releaseMemory.used})
   * @param free megabytes currently free for new release steps ({@code releaseMemory.free})
   * @param requestsAtOnce how many release requests qits-system gives it at once (qits-4005)
   * @param provisioned how many release requests it holds provisioned now (qits-4019)
   * @param requestsFree how many more release requests qits-system's placement gives it now
   *     (qits-4019): at most requestsAtOnce less provisioned, fewer while its memory or CPUs say no
   */
  public record ReleaseMemory(
      int total, int used, int free, int requestsAtOnce, int provisioned, int requestsFree) {}

  /**
   * One target as the maintenance bump gate sees it.
   *
   * @param name the target's name, for a sentence
   * @param connected whether its runner is connected
   * @param quarantined whether it is quarantined
   * @param releaseMemory the target's release memory and request cap, or null when it offers none
   */
  public record Target(
      String name, boolean connected, boolean quarantined, ReleaseMemory releaseMemory) {

    /** What the allocator grants on at all: connected and not quarantined. */
    public boolean eligible() {
      return connected && !quarantined;
    }

    /** How many release requests it is given at once; 0 when it offers no release memory. */
    public int requestsAtOnce() {
      if (releaseMemory == null || releaseMemory.total() <= 0) {
        return 0;
      }
      return Math.max(0, releaseMemory.requestsAtOnce());
    }

    /** How many release requests it holds provisioned now; 0 when it offers no release memory. */
    public int provisioned() {
      return releaseMemory == null || releaseMemory.total() <= 0
          ? 0
          : Math.max(0, releaseMemory.provisioned());
    }

    /**
     * How many more release requests it takes now: qits-system's {@code requestsFree}, the figure
     * its placement admits requests by; 0 when it offers no release memory.
     */
    public int freeRequests() {
      return releaseMemory == null || releaseMemory.total() <= 0
          ? 0
          : Math.max(0, releaseMemory.requestsFree());
    }

    /**
     * How many more release requests it takes for BUMPS: {@link #freeRequests()} less {@code
     * reserve}, floored at 0. The reserve is kept on every node, for the requests of normal
     * development (qits-4019), and is not lent from one node to another.
     */
    public int freeForBumps(int reserve) {
      return Math.max(0, freeRequests() - Math.max(0, reserve));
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

    /** The eligible targets that take release requests at all. */
    public int releaseTargets() {
      return (int) eligible().stream().filter(target -> target.requestsAtOnce() > 0).count();
    }

    /** How many release requests the eligible targets are given at once, summed. */
    public int requestsAtOnce() {
      return eligible().stream().mapToInt(Target::requestsAtOnce).sum();
    }

    /** How many release requests the eligible targets hold provisioned now, summed. */
    public int provisioned() {
      return eligible().stream().mapToInt(Target::provisioned).sum();
    }

    /** How many more release requests the eligible targets take now, summed. */
    public int freeRequests() {
      return eligible().stream().mapToInt(Target::freeRequests).sum();
    }

    /** How many more the eligible targets take for bumps, each keeping {@code reserve}, summed. */
    public int freeForBumps(int reserve) {
      return eligible().stream().mapToInt(target -> target.freeForBumps(reserve)).sum();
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
   * {@code null} or an object with integer {@code total}, {@code used}, {@code free}, {@code
   * requestsAtOnce}, {@code provisioned} and {@code requestsFree}), or the whole answer is unreadable: guessing a missing
   * field as empty would read as "no room" for the wrong reason, and guessing it as zero
   * provisioned as room that is not there.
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
            || !memoryNode.path("free").isInt()
            || !memoryNode.path("requestsAtOnce").isInt()
            || !memoryNode.path("provisioned").isInt()
            || !memoryNode.path("requestsFree").isInt()) {
          return Targets.unreadable(
              "qits-system's target "
                  + name
                  + " carried releaseMemory without integer total, used, free, requestsAtOnce,"
                  + " provisioned and requestsFree");
        }
        releaseMemory =
            new ReleaseMemory(
                Math.max(0, memoryNode.get("total").asInt()),
                Math.max(0, memoryNode.get("used").asInt()),
                Math.max(0, memoryNode.get("free").asInt()),
                Math.max(0, memoryNode.get("requestsAtOnce").asInt()),
                Math.max(0, memoryNode.get("provisioned").asInt()),
                Math.max(0, memoryNode.get("requestsFree").asInt()));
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

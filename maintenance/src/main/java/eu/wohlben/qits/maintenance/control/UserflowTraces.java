package eu.wohlben.qits.maintenance.control;

import eu.wohlben.qits.maintenance.bump.Calver;
import eu.wohlben.qits.maintenance.control.PactJars.TracedInteraction;
import eu.wohlben.qits.maintenance.control.PactJars.Trigger;
import eu.wohlben.qits.maintenance.dto.CallDto;
import eu.wohlben.qits.maintenance.dto.DeployedPactInteractionsDto.ProviderStateDto;
import eu.wohlben.qits.maintenance.dto.DeployedPactsDto;
import eu.wohlben.qits.maintenance.dto.DeployedPactsDto.DeployedPactDto;
import eu.wohlben.qits.maintenance.dto.PublishedEventDto;
import eu.wohlben.qits.maintenance.dto.TraceDto;
import eu.wohlben.qits.maintenance.dto.UserflowTracesDto;
import eu.wohlben.qits.maintenance.entity.MtArtifact;
import eu.wohlben.qits.maintenance.entity.MtPactEdge;
import eu.wohlben.qits.maintenance.error.BadRequestException;
import eu.wohlben.qits.maintenance.persistence.MaintenanceStore;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Supplier;

/**
 * <b>THE USERFLOW TRACE</b> (qits-3316): where one consumer's UI interactions reach on the estate,
 * joined from what is deployed — the consumers' deployed pact jars ({@link DeployedPacts}, {@link
 * PactJars}, read through {@link DeployedPactInteractions}' cache) and the providers' newest golden
 * masters ({@link GoldenMasterIndexes}).
 *
 * <h2>The join rules</h2>
 *
 * <ol>
 *   <li><b>Roots</b>: every interaction of the consumer's deployed pacts — for each provider it
 *       declares in {@code mt_pact_edge}, the pact its newest deployed version was built against —
 *       whose {@code qits-trigger.kind} is {@code ui}, grouped by {@code qits-trigger.interaction};
 *       {@code routes} is the distinct {@code qits-trigger.route} values, sorted.
 *   <li>The same {@code (provider, operationId)} under one interaction in several states is ONE
 *       call; {@code states} lists the state names, sorted.
 *   <li>{@code calls} of a call to {@code (P, op)}: P's own deployed pacts' interactions whose
 *       {@code qits-trigger} is {@code {kind: operation, operationId: op}}.
 *   <li>{@code publishes} of a call to {@code (P, op)}: the union of {@code publishes} over the
 *       index entries for {@code op} in the call's states. {@code eventsRecorded} is the index's
 *       {@code publishesRecorded}; when false, {@code publishes} is empty.
 *   <li>{@code reactions} of event {@code E}: every deployed consumer pact interaction on the
 *       estate whose {@code qits-trigger} is {@code {kind: event, event: E}}, as calls, expanded by
 *       rules 3 to 5. The event a trigger names is its {@code event} text before the first
 *       whitespace, so {@code "E (why it listens)"} reacts to {@code E}; {@code *} or blank names
 *       no single event.
 *   <li><b>Cycle guard</b>: a {@code (provider, operationId)} or event already on the path from the
 *       root is emitted once more with {@code cycle: true} and not expanded. Depth cap {@value
 *       #DEPTH_CAP}, past which a call is emitted with {@code unresolved: "depth"}.
 *   <li><b>Order</b> everywhere: provider, then operationId, then event name (then consumer, method
 *       and path, so no two siblings tie). Two identical asks answer identical bytes.
 * </ol>
 *
 * <p><b>Partial, never failed.</b> A pact jar or an index that cannot be read leaves the trace
 * short where it would have joined in, and says so in {@code unresolved}; only qits-deployments'
 * silence fails the answer (a 503, as {@code /deployed-pacts}), since without it nothing is
 * "deployed".
 */
@ApplicationScoped
public class UserflowTraces {

  /** How many calls deep a trace goes before it stops with {@code unresolved: "depth"}. */
  public static final int DEPTH_CAP = 8;

  /** What {@code unresolved} says of a call past {@link #DEPTH_CAP}. */
  public static final String DEPTH = "depth";

  @Inject MaintenanceStore store;

  @Inject DeployedPacts deployedPacts;

  @Inject DeployedPactInteractions interactions;

  @Inject GoldenMasterIndexes indexes;

  /**
   * The traces of one consumer repository.
   *
   * @param consumer the consumer repository, required
   * @param interaction one UI interaction slug to answer alone, or null/blank for all of them
   * @throws BadRequestException when no consumer is named
   * @throws eu.wohlben.qits.maintenance.error.DeploymentsUnansweredException when qits-deployments
   *     cannot say what serves
   */
  public UserflowTracesDto of(String consumer, String interaction) {
    String name = consumer == null ? "" : consumer.trim();
    if (name.isEmpty()) {
      throw new BadRequestException("consumer names the consumer repository, and is required");
    }
    String only = interaction == null || interaction.isBlank() ? null : interaction.trim();
    Walk walk = new Walk();

    // Rule 1: the consumer's UI interactions, by slug.
    Map<String, List<Entry>> byInteraction = new TreeMap<>();
    for (Entry entry : walk.pactsOf(name)) {
      Trigger trigger = entry.traced().trigger();
      if (trigger == null || !"ui".equals(trigger.kind()) || trigger.interaction() == null) {
        continue;
      }
      if (only != null && !only.equals(trigger.interaction())) {
        continue;
      }
      byInteraction.computeIfAbsent(trigger.interaction(), key -> new ArrayList<>()).add(entry);
    }
    List<TraceDto> traces = new ArrayList<>();
    byInteraction.forEach(
        (slug, entries) -> {
          Set<String> routes = new TreeSet<>();
          entries.stream()
              .map(entry -> entry.traced().trigger().route())
              .filter(Objects::nonNull)
              .forEach(routes::add);
          traces.add(new TraceDto(slug, List.copyOf(routes), walk.calls(entries, List.of(), 1)));
        });
    return new UserflowTracesDto(name, List.copyOf(traces), List.copyOf(walk.unreadable));
  }

  /** One pact interaction of {@code consumer} against {@code provider}, at its deployed version. */
  private record Entry(
      String consumer, String provider, String pactVersion, TracedInteraction traced) {}

  /** What one consumer's deployed pacts hold, and what of them could not be read. */
  private record Pacts(List<Entry> entries, Set<String> unreadable) {}

  /** A group of entries that is one call by rule 2. */
  private record CallKey(String consumer, String provider, String operationId, String request) {}

  private static final Comparator<String> NULLS_LAST =
      Comparator.nullsLast(Comparator.<String>naturalOrder());

  /** Rule 7, on calls. */
  static final Comparator<CallDto> CALL_ORDER =
      Comparator.comparing(CallDto::provider, NULLS_LAST)
          .thenComparing(CallDto::operationId, NULLS_LAST)
          .thenComparing(CallDto::consumer, NULLS_LAST)
          .thenComparing(CallDto::method, NULLS_LAST)
          .thenComparing(CallDto::path, NULLS_LAST);

  /** One answer's memo: every peer and store read is made at most once per ask. */
  private final class Walk {

    private boolean deployedRead;

    private Map<String, Set<String>> deployedValue;

    private final Map<String, DeployedPactsDto> deployedPactsByProvider = new HashMap<>();

    private final Map<String, Pacts> pactsByConsumer = new HashMap<>();

    private final Map<String, GoldenMasterIndexes.Index> indexByProvider = new HashMap<>();

    private List<MtArtifact> released;

    private Map<String, List<Entry>> reactionsByEvent;

    /** Every jar the answer needed and could not read, sorted. */
    final Set<String> unreadable = new TreeSet<>();

    private final Supplier<Map<String, Set<String>>> deployedOnce =
        () -> {
          if (!deployedRead) {
            deployedValue = deployedPacts.deployedByRepository();
            deployedRead = true;
          }
          return deployedValue;
        };

    /** The interactions of every pact {@code consumer} declares, at its newest deployed version. */
    List<Entry> pactsOf(String consumer) {
      return pacts(consumer).entries();
    }

    private Pacts pacts(String consumer) {
      Pacts known = pactsByConsumer.get(consumer);
      if (known != null) {
        return known;
      }
      List<Entry> entries = new ArrayList<>();
      Set<String> failed = new TreeSet<>();
      for (String provider : store.pactProviders(consumer)) {
        DeployedPactsDto deployedPacts =
            deployedPactsByProvider.computeIfAbsent(
                provider, key -> UserflowTraces.this.deployedPacts.of(key, deployedOnce));
        DeployedPactDto newest = null;
        for (DeployedPactDto pact : deployedPacts.pacts()) {
          if (consumer.equals(pact.consumerRepository())
              && (newest == null
                  || Calver.ORDER.compare(pact.pactVersion(), newest.pactVersion()) > 0)) {
            newest = pact;
          }
        }
        if (newest == null) {
          continue;
        }
        PactJars.Result jar = interactions.jar(newest, provider);
        if (!jar.read()) {
          String why =
              "the pact "
                  + DeployedPactInteractions.coordinate(newest)
                  + " could not be read: "
                  + jar.reason();
          failed.add(why);
          unreadable.add(why);
          continue;
        }
        for (TracedInteraction traced : jar.traced()) {
          entries.add(new Entry(consumer, provider, newest.pactVersion(), traced));
        }
      }
      Pacts pacts = new Pacts(List.copyOf(entries), Set.copyOf(failed));
      pactsByConsumer.put(consumer, pacts);
      return pacts;
    }

    private GoldenMasterIndexes.Index index(String provider) {
      return indexByProvider.computeIfAbsent(
          provider,
          key -> {
            if (released == null) {
              released = indexes.released();
            }
            return indexes.of(key, released);
          });
    }

    /**
     * The event a trigger names: its text before the first whitespace; {@code null} for blank or
     * {@code *}, which name no single event.
     */
    static String eventName(String triggerEvent) {
      String trimmed = triggerEvent.trim();
      String name = trimmed.split("\\s", 2)[0];
      return name.isEmpty() || "*".equals(name) ? null : name;
    }

    /** Rule 5's lookup: every deployed pact interaction on the estate triggered by an event. */
    private List<Entry> reactions(String event) {
      if (reactionsByEvent == null) {
        Map<String, List<Entry>> byEvent = new HashMap<>();
        Set<String> consumers = new TreeSet<>();
        for (MtPactEdge edge : store.pactEdges()) {
          consumers.add(edge.consumerRepository);
        }
        for (String consumer : consumers) {
          for (Entry entry : pacts(consumer).entries()) {
            Trigger trigger = entry.traced().trigger();
            if (trigger != null && "event".equals(trigger.kind()) && trigger.event() != null) {
              String name = eventName(trigger.event());
              if (name != null) {
                byEvent.computeIfAbsent(name, key -> new ArrayList<>()).add(entry);
              }
            }
          }
        }
        reactionsByEvent = byEvent;
      }
      return reactionsByEvent.getOrDefault(event, List.of());
    }

    /** Rules 2 to 7 over a set of entries that are siblings, {@code depth} calls deep. */
    List<CallDto> calls(List<Entry> entries, List<String> path, int depth) {
      Map<CallKey, List<Entry>> grouped = new HashMap<>();
      for (Entry entry : entries) {
        String operationId = entry.traced().interaction().operationId();
        String request =
            operationId != null
                ? null
                : entry.traced().interaction().method() + " " + entry.traced().interaction().path();
        grouped
            .computeIfAbsent(
                new CallKey(entry.consumer(), entry.provider(), operationId, request),
                key -> new ArrayList<>())
            .add(entry);
      }
      List<CallDto> calls = new ArrayList<>();
      grouped.forEach((key, group) -> calls.add(call(key, group, path, depth)));
      calls.sort(CALL_ORDER);
      return List.copyOf(calls);
    }

    private CallDto call(CallKey key, List<Entry> group, List<String> path, int depth) {
      Set<String> states = new TreeSet<>();
      Set<String> vias = new TreeSet<>();
      Set<String> pactVersions = new TreeSet<>(Calver.ORDER.reversed());
      Entry first = null;
      for (Entry entry : group) {
        for (ProviderStateDto state : entry.traced().interaction().providerStates()) {
          if (state.name() != null) {
            states.add(state.name());
          }
        }
        if (entry.traced().via() != null) {
          vias.add(entry.traced().via());
        }
        pactVersions.add(entry.pactVersion());
        if (first == null || requestOrder(entry, first) < 0) {
          first = entry;
        }
      }
      String method = first.traced().interaction().method();
      String requestPath = first.traced().interaction().path();
      String via = vias.isEmpty() ? null : vias.iterator().next();
      String pactVersion = pactVersions.iterator().next();
      String node = "call " + key.provider() + " " + (key.operationId() != null ? key.operationId() : key.request());
      GoldenMasterIndexes.Index index = index(key.provider());
      boolean recorded = index.read() && index.publishesRecorded();

      if (path.contains(node)) {
        return new CallDto(
            key.consumer(), key.provider(), key.operationId(), method, requestPath,
            List.copyOf(states), pactVersion, via, recorded, List.of(), List.of(), null, true);
      }
      if (depth > DEPTH_CAP) {
        return new CallDto(
            key.consumer(), key.provider(), key.operationId(), method, requestPath,
            List.copyOf(states), pactVersion, via, recorded, List.of(), List.of(), DEPTH, false);
      }
      List<String> below = new ArrayList<>(path);
      below.add(node);
      Set<String> unresolved = new LinkedHashSet<>();

      // Rule 4.
      Set<String> events = new TreeSet<>();
      if (!index.read() && index.reason() != null) {
        unresolved.add(index.reason());
      }
      if (recorded && key.operationId() != null) {
        List<String> missing = new ArrayList<>();
        for (String state : states) {
          index
              .publishes(state, key.operationId())
              .ifPresentOrElse(events::addAll, () -> missing.add(state));
        }
        if (!missing.isEmpty()) {
          unresolved.add(
              "the golden masters "
                  + index.coordinate()
                  + " record no "
                  + key.operationId()
                  + " in "
                  + String.join(", ", missing.stream().map(s -> "'" + s + "'").toList()));
        }
      }
      List<PublishedEventDto> publishes = new ArrayList<>();
      for (String event : events) {
        String eventNode = "event " + event;
        if (below.contains(eventNode)) {
          publishes.add(new PublishedEventDto(event, List.of(), true));
          continue;
        }
        List<String> afterEvent = new ArrayList<>(below);
        afterEvent.add(eventNode);
        publishes.add(
            new PublishedEventDto(event, calls(reactions(event), afterEvent, depth + 1), false));
      }

      // Rule 3.
      List<CallDto> calls = List.of();
      if (key.operationId() != null) {
        Pacts own = pacts(key.provider());
        unresolved.addAll(own.unreadable());
        List<Entry> triggered = new ArrayList<>();
        for (Entry entry : own.entries()) {
          Trigger trigger = entry.traced().trigger();
          if (trigger != null
              && "operation".equals(trigger.kind())
              && key.operationId().equals(trigger.operationId())) {
            triggered.add(entry);
          }
        }
        calls = calls(triggered, below, depth + 1);
      }
      return new CallDto(
          key.consumer(), key.provider(), key.operationId(), method, requestPath,
          List.copyOf(states), pactVersion, via, recorded, List.copyOf(publishes), calls,
          unresolved.isEmpty() ? null : String.join("; ", new TreeSet<>(unresolved)), false);
    }
  }

  private static int requestOrder(Entry a, Entry b) {
    int byPath =
        Objects.compare(
            a.traced().interaction().path(), b.traced().interaction().path(), NULLS_LAST);
    return byPath != 0
        ? byPath
        : Objects.compare(
            a.traced().interaction().method(), b.traced().interaction().method(), NULLS_LAST);
  }
}

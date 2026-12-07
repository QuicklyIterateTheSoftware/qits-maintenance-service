package eu.wohlben.qits.maintenance.control;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.bootstrap.graph.Ecosystem;
import eu.wohlben.qits.maintenance.bump.Calver;
import eu.wohlben.qits.maintenance.entity.MtArtifact;
import eu.wohlben.qits.maintenance.peer.PeerBytes;
import eu.wohlben.qits.maintenance.persistence.MaintenanceStore;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * <b>What a provider's golden masters say each operation publishes</b> (qits-3316): {@code
 * golden-masters/index.json} out of the provider's newest {@code
 * eu.wohlben.qits:<application>-golden-masters} jar, read off the hosted maven repository the way
 * {@link PactJars} reads a pact jar.
 *
 * <p><b>Which jar.</b> The pact names a provider by REPOSITORY, the jar by APPLICATION ({@code
 * contracts.application} of the provider's release.yml), and this service never stores the latter.
 * It does not need to: the provider's release published the jar, so {@code mt_artifact} — the
 * dependency graph every release announcement fills — holds a maven row {@code
 * eu.wohlben.qits:*-golden-masters} under the provider's repository, at every version that was
 * published. The row with the newest release ({@code occurred_at}, then {@link Calver}) names both
 * the application and the version. A repository that released two such names (qits-githost-goservice
 * did, before its application was renamed) is read at the one it released last.
 *
 * <p><b>Never throws.</b> A provider that released no golden masters, a jar that is missing or not
 * a jar, and an index that does not parse are each an {@link Index} saying so. Only a READ index is
 * cached, by coordinate and bounded: a released jar never changes.
 */
@ApplicationScoped
public class GoldenMasterIndexes {

  private static final ObjectMapper JSON = new ObjectMapper();

  /** The groupId every golden-masters jar of ours is published under. */
  static final String GROUP_PREFIX = DeployedPacts.GROUP_ID + ":";

  /** How a golden-masters artifact's name ends. */
  public static final String SUFFIX = "-golden-masters";

  /** The index's entry in the jar. */
  static final String ENTRY = "golden-masters/index.json";

  /** How many indexes are kept in memory. */
  static final int CACHE_SIZE = 256;

  @Inject PactJars jars;

  @Inject MaintenanceStore store;

  @Inject ArtifactGraph graph;

  private final Map<String, Index> cache =
      new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Index> eldest) {
          return size() > CACHE_SIZE;
        }
      };

  /**
   * One provider's index.
   *
   * @param coordinate {@code groupId:artifactId:version} read, null when the provider released no
   *     golden masters
   * @param publishesRecorded the index's {@code publishesRecorded}; false when it is absent, and
   *     whenever the index was not read
   * @param operations state name → operationId → the events its entries publish, sorted
   * @param reason why the index could not be read, null when it was or when there is none to read
   */
  public record Index(
      String coordinate,
      boolean publishesRecorded,
      Map<String, Map<String, Set<String>>> operations,
      String reason) {

    /** The index of a provider that released no golden masters. */
    static Index none() {
      return new Index(null, false, Map.of(), null);
    }

    /** Whether the index was read. */
    public boolean read() {
      return coordinate != null && reason == null;
    }

    /**
     * The events the index records for {@code operationId} under {@code state}, empty when it holds
     * no such entry.
     */
    public Optional<Set<String>> publishes(String state, String operationId) {
      Map<String, Set<String>> byOperation = operations.get(state);
      if (byOperation == null) {
        return Optional.empty();
      }
      return Optional.ofNullable(byOperation.get(operationId));
    }
  }

  /** Every released golden-masters version on the estate — one read, handed to {@link #of}. */
  public List<MtArtifact> released() {
    return store.artifactsNamedWithSuffix(Ecosystem.MAVEN, SUFFIX);
  }

  /**
   * The index of {@code provider}'s newest golden masters among {@code released}.
   *
   * @param released {@link #released}
   */
  public Index of(String provider, List<MtArtifact> released) {
    Set<String> spellings = new HashSet<>(graph.spellings(provider));
    Optional<MtArtifact> newest =
        released.stream()
            .filter(row -> row.name != null && row.name.startsWith(GROUP_PREFIX))
            .filter(row -> row.repository != null && spellings.contains(row.repository))
            .filter(row -> row.name.length() > GROUP_PREFIX.length() + SUFFIX.length())
            .max(
                Comparator.comparing((MtArtifact row) -> row.occurredAt)
                    .thenComparing(row -> row.version, Calver.ORDER)
                    .thenComparing(row -> row.name));
    if (newest.isEmpty()) {
      return Index.none();
    }
    String artifactId = newest.get().name.substring(GROUP_PREFIX.length());
    return read(artifactId, newest.get().version);
  }

  /** Forgets every cached index — for a test that re-publishes a coordinate with other content. */
  public void forget() {
    synchronized (cache) {
      cache.clear();
    }
  }

  private Index read(String artifactId, String version) {
    String coordinate = GROUP_PREFIX + artifactId + ":" + version;
    synchronized (cache) {
      Index cached = cache.get(coordinate);
      if (cached != null) {
        return cached;
      }
    }
    PeerBytes answer = jars.download(DeployedPacts.GROUP_ID, artifactId, version);
    Index index;
    if (answer.notFound()) {
      index = failed(coordinate, "no such jar in the registry");
    } else if (!answer.ok()) {
      index = failed(coordinate, answer.failure());
    } else {
      try {
        index = parse(coordinate, answer.body());
      } catch (IOException | RuntimeException e) {
        index = failed(coordinate, "not a readable golden-masters jar: " + e.getMessage());
      }
    }
    if (index.read()) {
      synchronized (cache) {
        cache.put(coordinate, index);
      }
    }
    return index;
  }

  private static Index failed(String coordinate, String why) {
    return new Index(
        coordinate, false, Map.of(), "the golden masters " + coordinate + " could not be read: " + why);
  }

  /** The index entry of one jar. */
  static Index parse(String coordinate, byte[] jar) throws IOException {
    if (jar == null || jar.length == 0) {
      throw new IOException("the body is empty");
    }
    JsonNode index = null;
    boolean anEntry = false;
    try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(jar))) {
      ZipEntry entry;
      while ((entry = zip.getNextEntry()) != null) {
        anEntry = true;
        if (!entry.isDirectory() && ENTRY.equals(entry.getName())) {
          index = JSON.readTree(zip.readAllBytes());
        }
      }
    }
    if (!anEntry) {
      throw new IOException("the body is not a zip");
    }
    if (index == null) {
      return failed(coordinate, "the jar holds no " + ENTRY);
    }
    if (!index.isObject() || !index.path("states").isArray()) {
      return failed(coordinate, ENTRY + " carries no 'states' array");
    }
    Map<String, Map<String, Set<String>>> operations = new TreeMap<>();
    for (JsonNode state : index.path("states")) {
      String name = state.path("name").asText("");
      if (name.isBlank()) {
        continue;
      }
      Map<String, Set<String>> byOperation =
          operations.computeIfAbsent(name, key -> new TreeMap<>());
      for (JsonNode operation : state.path("operations")) {
        String operationId = operation.path("operationId").asText("");
        if (operationId.isBlank()) {
          continue;
        }
        Set<String> events = byOperation.computeIfAbsent(operationId, key -> new TreeSet<>());
        for (JsonNode event : operation.path("publishes")) {
          if (event.isTextual() && !event.asText().isBlank()) {
            events.add(event.asText());
          }
        }
      }
    }
    Map<String, Map<String, Set<String>>> frozen = new TreeMap<>();
    operations.forEach(
        (state, byOperation) -> {
          Map<String, Set<String>> copy = new TreeMap<>();
          byOperation.forEach(
              (operation, events) ->
                  copy.put(operation, Collections.unmodifiableSet(new TreeSet<>(events))));
          frozen.put(state, Collections.unmodifiableMap(copy));
        });
    return new Index(
        coordinate,
        index.path("publishesRecorded").asBoolean(false),
        Collections.unmodifiableMap(frozen),
        null);
  }
}

package eu.wohlben.qits.maintenance.control;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.maintenance.dto.DeployedPactInteractionsDto.InteractionDto;
import eu.wohlben.qits.maintenance.dto.DeployedPactInteractionsDto.ProviderStateDto;
import eu.wohlben.qits.maintenance.peer.PeerBytes;
import eu.wohlben.qits.maintenance.peer.PeerClient;
import eu.wohlben.qits.maintenance.peer.PeerTarget;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * <b>The interactions one consumer pact jar holds against one provider</b> (qits-2702), read off
 * qits-artifacts' hosted maven repository — the same jar {@code qits artifacts fetch
 * deployed-pacts} downloads, and the same {@code pacts/*_<provider>.json} entries it keeps.
 *
 * <p><b>Nothing throws</b>, the rule every peer client here follows: a jar that cannot be read comes
 * back as a {@link Result} saying why. Whether that fails the caller is the caller's decision —
 * {@code DeployedPactInteractions} fails closed.
 *
 * <p><b>What an interaction is reduced to</b>: its method, its concrete path, the {@code
 * operationId} the consumer named ({@code comments.references.qits-call.operationId}, absent on a
 * pact not written through the golden-master helper) and its provider states with their params. An
 * interaction with no HTTP request (a message pact) is skipped; identical ones are kept once.
 *
 * <p><b>What the userflow trace keeps on top</b> (qits-3316): each interaction's {@code
 * comments.references.qits-trigger} (kind, interaction, route, operationId, event) and {@code
 * qits-via}, as {@link TracedInteraction}s beside the reduced {@link InteractionDto}s. The reduced
 * list is unchanged by it — {@code /deployed-pacts/interactions} is pacted by its consumers.
 */
@ApplicationScoped
public class PactJars {

  private static final ObjectMapper JSON = new ObjectMapper();

  /** Where a pact file sits inside a pact jar. */
  static final String DIRECTORY = "pacts/";

  @Inject PeerClient peers;

  /** How one read of a pact jar came out. */
  public enum Outcome {
    /** The jar was read and holds at least one pact file against the provider. */
    READ,

    /** The registry holds no such jar (404). */
    MISSING,

    /** The registry could not be asked, or answered something that is not a pact jar. */
    FAILED
  }

  /**
   * One answer.
   *
   * @param outcome which of the three
   * @param interactions the jar's interactions against the provider, only on {@link Outcome#READ}
   * @param url what was read
   * @param reason one line, on anything but {@link Outcome#READ}
   * @param traced every interaction with its trigger and via, only on {@link Outcome#READ}
   */
  public record Result(
      Outcome outcome,
      List<InteractionDto> interactions,
      String url,
      String reason,
      List<TracedInteraction> traced) {

    public boolean read() {
      return outcome == Outcome.READ;
    }
  }

  /**
   * What made the consumer make a call: its {@code qits-trigger} reference, every field null when
   * the pact does not say it.
   *
   * @param kind {@code ui}, {@code operation}, {@code event}, {@code schedule}, {@code command}, …
   * @param app the application or repository the trigger belongs to
   * @param interaction a {@code ui} trigger's interaction slug
   * @param route a {@code ui} trigger's route, when the pact names one
   * @param operationId an {@code operation} trigger's own operation of the consumer
   * @param event an {@code event} trigger's event name
   */
  public record Trigger(
      String kind, String app, String interaction, String route, String operationId, String event) {}

  /**
   * One interaction as the userflow trace reads it (qits-3316).
   *
   * @param interaction the reduced interaction, as {@code /deployed-pacts/interactions} answers it
   * @param trigger its {@code qits-trigger}, null when the pact carries none
   * @param via the library repository of its {@code qits-via}, null for a direct call
   */
  public record TracedInteraction(InteractionDto interaction, Trigger trigger, String via) {}

  /** What a pact jar's files hold: the reduced interactions and the traced ones. */
  record Parsed(List<InteractionDto> interactions, List<TracedInteraction> traced) {}

  /** The maven repository path of {@code groupId:artifactId:version}'s jar. */
  static String jarPath(String groupId, String artifactId, String version) {
    return "/"
        + groupId.replace('.', '/')
        + "/"
        + artifactId
        + "/"
        + version
        + "/"
        + artifactId
        + "-"
        + version
        + ".jar";
  }

  /**
   * The bytes of one jar off the hosted maven repository — the same GET {@link #interactions}
   * makes, for {@code GoldenMasterIndexes}' golden-masters jars. Package-private on purpose: it is
   * the one call {@link #interactions} already makes, not a second client method.
   */
  PeerBytes download(String groupId, String artifactId, String version) {
    return peers.getBytes(PeerTarget.MAVEN_REGISTRY, jarPath(groupId, artifactId, version));
  }

  /**
   * The interactions of the jar {@code groupId:artifactId:version} against {@code provider}.
   *
   * @param provider the provider repository; a pact file is {@code pacts/<…>_<provider>.json}
   */
  public Result interactions(String groupId, String artifactId, String version, String provider) {
    PeerBytes answer = download(groupId, artifactId, version);
    if (answer.notFound()) {
      return new Result(
          Outcome.MISSING, List.of(), answer.url(), "no such jar in the registry", List.of());
    }
    if (!answer.ok()) {
      return new Result(Outcome.FAILED, List.of(), answer.url(), answer.failure(), List.of());
    }
    try {
      Parsed parsed = parse(answer.body(), provider);
      if (parsed == null) {
        return new Result(
            Outcome.FAILED,
            List.of(),
            answer.url(),
            "the jar holds no " + DIRECTORY + "*_" + provider + ".json",
            List.of());
      }
      return new Result(Outcome.READ, parsed.interactions(), answer.url(), null, parsed.traced());
    } catch (IOException | RuntimeException e) {
      return new Result(
          Outcome.FAILED,
          List.of(),
          answer.url(),
          "not a readable pact jar: " + e.getMessage(),
          List.of());
    }
  }

  /**
   * Every interaction in the jar's top-level {@code pacts/*_<provider>.json} files, files in name
   * order; null when the jar holds no such file.
   */
  static List<InteractionDto> read(byte[] jar, String provider) throws IOException {
    Parsed parsed = parse(jar, provider);
    return parsed == null ? null : parsed.interactions();
  }

  /** {@link #read}, with every interaction's trigger and via kept too; null as {@link #read}. */
  static Parsed parse(byte[] jar, String provider) throws IOException {
    if (jar == null || jar.length == 0) {
      throw new IOException("the body is empty");
    }
    String suffix = "_" + provider + ".json";
    Map<String, JsonNode> files = new TreeMap<>();
    boolean anEntry = false;
    try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(jar))) {
      ZipEntry entry;
      while ((entry = zip.getNextEntry()) != null) {
        anEntry = true;
        String name = entry.getName();
        if (entry.isDirectory()
            || !name.startsWith(DIRECTORY)
            || name.indexOf('/', DIRECTORY.length()) >= 0
            || !name.endsWith(suffix)) {
          continue;
        }
        files.put(name, JSON.readTree(zip.readAllBytes()));
      }
    }
    if (!anEntry) {
      throw new IOException("the body is not a zip");
    }
    if (files.isEmpty()) {
      return null;
    }
    Set<InteractionDto> interactions = new LinkedHashSet<>();
    Set<TracedInteraction> traced = new LinkedHashSet<>();
    for (JsonNode pact : files.values()) {
      for (JsonNode interaction : pact.path("interactions")) {
        JsonNode request = interaction.path("request");
        String method = text(request.path("method"));
        String path = text(request.path("path"));
        if (method == null || path == null) {
          continue;
        }
        String operationId =
            text(
                interaction
                    .path("comments")
                    .path("references")
                    .path("qits-call")
                    .path("operationId"));
        List<ProviderStateDto> states = new ArrayList<>();
        for (JsonNode state : interaction.path("providerStates")) {
          Map<String, String> params = new TreeMap<>();
          Iterator<Map.Entry<String, JsonNode>> fields = state.path("params").fields();
          while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            JsonNode value = field.getValue();
            params.put(field.getKey(), value.isValueNode() ? value.asText() : value.toString());
          }
          states.add(
              new ProviderStateDto(
                  text(state.path("name")), java.util.Collections.unmodifiableMap(params)));
        }
        InteractionDto reduced =
            new InteractionDto(
                method.toUpperCase(java.util.Locale.ROOT), path, operationId, List.copyOf(states));
        interactions.add(reduced);
        JsonNode references = interaction.path("comments").path("references");
        traced.add(
            new TracedInteraction(
                reduced,
                trigger(references.path("qits-trigger")),
                text(references.path("qits-via").path("repository"))));
      }
    }
    return new Parsed(List.copyOf(interactions), List.copyOf(traced));
  }

  /** A {@code qits-trigger} group, or null when the interaction carries none. */
  private static Trigger trigger(JsonNode trigger) {
    if (!trigger.isObject()) {
      return null;
    }
    return new Trigger(
        text(trigger.path("kind")),
        text(trigger.path("app")),
        text(trigger.path("interaction")),
        text(trigger.path("route")),
        text(trigger.path("operationId")),
        text(trigger.path("event")));
  }

  private static String text(JsonNode node) {
    if (node == null || node.isMissingNode() || node.isNull()) {
      return null;
    }
    String value = node.asText();
    return value.isBlank() ? null : value;
  }
}

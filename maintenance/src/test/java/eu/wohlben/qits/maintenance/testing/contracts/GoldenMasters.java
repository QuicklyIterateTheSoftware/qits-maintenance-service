package eu.wohlben.qits.maintenance.testing.contracts;

import au.com.dius.pact.consumer.dsl.DslPart;
import au.com.dius.pact.consumer.dsl.Matchers;
import au.com.dius.pact.consumer.dsl.PactBuilder;
import au.com.dius.pact.consumer.dsl.PactDslJsonArray;
import au.com.dius.pact.consumer.dsl.PactDslJsonBody;
import au.com.dius.pact.consumer.dsl.PactDslJsonRootValue;
import au.com.dius.pact.core.model.matchingrules.MatchingRule;
import au.com.dius.pact.core.model.matchingrules.NullMatcher;
import au.com.dius.pact.core.model.matchingrules.RegexMatcher;
import au.com.dius.pact.core.model.matchingrules.TypeMatcher;
import au.com.dius.pact.core.support.Json;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * <b>qits-projects' recorded answers, as this repository's tests consume them</b> (epic qits-546,
 * extended to the {@code /work} family by qits-965/qits-974) — a copy of
 * qits-workspaces-service's class of the same name and purpose, adjusted for this repository's
 * consumer (qits-maintenance-service) and for the fact that {@link TicketClient}'s calls, unlike
 * qits-workspaces' {@code RepositoryLookup}, carry request bodies ({@link #interaction} therefore
 * takes an optional one, which the workspaces copy has no need for).
 *
 * <p>qits-projects records what it answers for each provider state — {@code
 * golden-masters/index.json} plus one JSON per (state, operation) — and publishes the tree as
 * {@code eu.wohlben.qits:qits-projects-golden-masters}, a test-scoped pin in the root pom. This
 * class reads it off the classpath and offers it two ways:
 *
 * <ul>
 *   <li>{@link #body} — the recorded JSON verbatim, for a fake to serve instead of a hand-written
 *       document;
 *   <li>{@link #interaction} — a pact-jvm V4 interaction for the same (state, operation), with
 *       matchers derived from the index's {@code frozen} lists, for {@code
 *       ProjectsConsumerPactTest}.
 * </ul>
 *
 * <p><b>The frozen lists are read from the index, never inferred from a value's shape.</b> A string
 * that happens to look like a UUID is still type-matched unless the recorder listed its path under
 * {@code frozen.ids}. The mapping:
 *
 * <ul>
 *   <li>{@code frozen.ids} — the whole value is a UUID: {@code uuid} matcher;
 *   <li>{@code frozen.instants} — an ISO-8601 timestamp: a regex matcher ({@link #ISO_INSTANT}),
 *       which accepts any fraction length and offset, unlike a fixed {@code datetime} format;
 *   <li>{@code frozen.strings} — a string carrying a frozen value: type match;
 *   <li>{@code frozen.listFilteredTo} — the array the recorder reduced to the state's own
 *       entities: {@code minArrayLike(recorded length)}, "contains", never equals;
 *   <li>every other leaf — type match ({@code null} only where the recording holds nothing else).
 * </ul>
 *
 * <p><b>Every other non-empty array is {@code minMaxArrayLike(n, n)}</b> with n the recorded length:
 * exactly that many elements, each matched against ONE template, so the contract does not depend on
 * the provider's element order — which qits-projects does not guarantee (its recorder sorts
 * repository entries by name; the live answer need not). The template is the MERGE of every
 * recorded element: a leaf null in one element and a string in another becomes {@code type OR null}
 * (a V4 combined matcher), so a nullable field such as {@code component} matches in any position,
 * and an array whose length differs between elements becomes {@code minMaxArrayLike(shortest,
 * longest)}.
 * Unknown keys in {@code frozen} are tolerated.
 */
public final class GoldenMasters {

  /** The consumer, as the pact names it: the repository name, never the bare application name. */
  public static final String CONSUMER = "qits-maintenance-service";

  /** The provider, as the pact names it: the repository name, never the bare application name. */
  public static final String PROVIDER = "qits-projects-goservice";

  /** The provider as the golden-master index names it: the application name. */
  public static final String INDEX_PROVIDER = "qits-projects";

  /** Where the jar puts the tree on the classpath. */
  public static final String ROOT = "golden-masters/";

  /** An ISO-8601 timestamp, any fraction length, Z or a numeric offset. */
  public static final String ISO_INSTANT =
      "^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}(:\\d{2}(\\.\\d{1,9})?)?(Z|[+-]\\d{2}:?\\d{2})$";

  private static final String UUID_REGEX =
      "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$";

  private static final Pattern PARAM = Pattern.compile("\\{([A-Za-z0-9_]+)}");

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private static volatile JsonNode index;

  private GoldenMasters() {}

  // --- the index --------------------------------------------------------------------------------

  /** One recorded (state, operation), as the index describes it. */
  public record Operation(
      String state,
      Map<String, String> params,
      String operationId,
      String method,
      String path,
      Map<String, String> query,
      int status,
      String file,
      Set<String> ids,
      Set<String> instants,
      Set<String> strings,
      String listFilteredTo) {

    /** The path with every {@code {param}} replaced by the state's frozen example. */
    public String examplePath() {
      return substitute(path, name -> params.get(name));
    }

    /** {@code template} with every {@code {param}} replaced by the state's frozen example. */
    public String example(String template) {
      return substitute(template, name -> params.get(name));
    }

    /** {@code template} as a provider-state expression: {@code {param}} becomes {@code ${param}}. */
    public String expression(String template) {
      return substitute(template, name -> "${" + name + "}");
    }

    /** Whether {@code template} names a state param. */
    public boolean hasParam(String template) {
      return PARAM.matcher(template).find();
    }

    /** The path as a provider-state expression: {@code {param}} becomes {@code ${param}}. */
    public String expressionPath() {
      return substitute(path, name -> "${" + name + "}");
    }

    /**
     * Whether the path template names at least one {@code {param}}. A path with none is a
     * constant, and must never get a provider-state generator: pact-jvm's expression evaluator
     * treats a string with no {@code ${...}} in it as a literal context KEY rather than literal
     * text, so {@code fromProviderState("/projects/api/work", "/projects/api/work")} looks up
     * "/projects/api/work" in the provider-state params, finds nothing, and resolves to {@code
     * null} — sending the real request to {@code /null}.
     */
    public boolean hasPathParams() {
      return PARAM.matcher(path).find();
    }

    private String substitute(String template, java.util.function.Function<String, String> value) {
      Matcher m = PARAM.matcher(template);
      StringBuilder out = new StringBuilder();
      while (m.find()) {
        String name = m.group(1);
        if (!params.containsKey(name)) {
          throw new IllegalStateException(
              "golden master " + state + "/" + operationId + ": path " + template
                  + " names {" + name + "}, which the state's params do not hold");
        }
        m.appendReplacement(out, Matcher.quoteReplacement(value.apply(name)));
      }
      m.appendTail(out);
      return out.toString();
    }
  }

  /** The provider state's frozen example params (e.g. {@code qualifiedId}). */
  public static Map<String, String> params(String state) {
    Map<String, String> params = new LinkedHashMap<>();
    stateNode(state).path("params").fields().forEachRemaining(e -> params.put(e.getKey(), e.getValue().asText()));
    return params;
  }

  /** The index entry for one (state, operation); fails naming both when the index has none. */
  public static Operation operation(String state, String operationId) {
    JsonNode stateNode = stateNode(state);
    for (JsonNode op : stateNode.path("operations")) {
      if (operationId.equals(op.path("operationId").asText())) {
        JsonNode frozen = op.path("frozen");
        JsonNode filtered = frozen.path("listFilteredTo");
        return new Operation(
            state,
            params(state),
            operationId,
            op.path("method").asText(),
            op.path("path").asText(),
            query(op.path("query")),
            op.path("status").asInt(),
            op.path("file").asText(),
            strings(frozen.path("ids")),
            strings(frozen.path("instants")),
            strings(frozen.path("strings")),
            filtered.isTextual() ? filtered.asText() : null);
      }
    }
    throw new IllegalArgumentException(
        "qits-projects' golden masters record no operation " + operationId + " in state '" + state
            + "'");
  }

  /** The recorded JSON for one (state, operation), byte for byte as the jar carries it. */
  public static String body(String state, String operationId) {
    return read(base() + operation(state, operationId).file());
  }

  /** The recorded query of one operation, each name with its one value; empty for none. */
  private static Map<String, String> query(JsonNode query) {
    Map<String, String> out = new java.util.TreeMap<>();
    query.fields().forEachRemaining(e -> out.put(e.getKey(), e.getValue().asText()));
    return java.util.Collections.unmodifiableMap(out);
  }

  /** {@link #body}, parsed — a fresh tree each call, so a caller may edit it. */
  public static JsonNode json(String state, String operationId) {
    try {
      return MAPPER.readTree(body(state, operationId));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  // --- the pact ---------------------------------------------------------------------------------

  /**
   * What made this service make the call — the {@code qits-trigger} reference every interaction
   * carries. One of four kinds, each naming the entry point by the key the kind uses:
   *
   * <ul>
   *   <li>{@code operation} — {@code operationId}, the consumer's own openapi operationId;
   *   <li>{@code event} — {@code event}, the bus event type that enters the path;
   *   <li>{@code schedule} — {@code schedule}, the scheduled method or job;
   *   <li>{@code ui} — {@code interaction}, a UI interaction of {@code app}.
   * </ul>
   */
  public record Trigger(String kind, String app, String key, String value) {

    public Trigger {
      Objects.requireNonNull(kind, "kind");
      Objects.requireNonNull(app, "app");
      Objects.requireNonNull(key, "key");
      Objects.requireNonNull(value, "value");
    }

    public static Trigger operation(String operationId) {
      return new Trigger("operation", CONSUMER, "operationId", operationId);
    }

    public static Trigger event(String eventType) {
      return new Trigger("event", CONSUMER, "event", eventType);
    }

    public static Trigger schedule(String schedule) {
      return new Trigger("schedule", CONSUMER, "schedule", schedule);
    }

    public static Trigger ui(String app, String interaction) {
      return new Trigger("ui", app, "interaction", interaction);
    }

    /** The {@code qits-trigger} group, all values strings, in a fixed key order. */
    public Map<String, String> reference() {
      Map<String, String> ref = new LinkedHashMap<>();
      ref.put("kind", kind);
      ref.put("app", app);
      ref.put(key, value);
      return ref;
    }
  }

  /** The interaction's description: the trigger first, so (description, state) stays unique. */
  public static String description(String operationId, Trigger trigger) {
    return trigger.value() + ": " + operationId;
  }

  /** {@link #interaction(PactBuilder, String, String, Trigger, DslPart, List)} with no request
   * body and no consumed path: a GET whose caller reads the status alone. */
  public static PactBuilder interaction(
      PactBuilder builder, String state, String operationId, Trigger trigger) {
    return interaction(builder, state, operationId, trigger, null, List.of());
  }

  /**
   * Add the V4 HTTP interaction for one recorded (state, operation), reached from {@code trigger}.
   *
   * <p>{@code given(state, params)}; the request path from the index template, each {@code
   * {param}} as a provider-state expression with the frozen example, and {@code requestBody} when
   * the call carries one (null for a GET); the status exact; the parts of the recorded response
   * body named in {@code consumes}, with the matchers the class javadoc lists; and the
   * per-interaction {@code comments.references} — {@code qits-call} (the provider operation) and
   * {@code qits-trigger}.
   *
   * <p><b>The pact binds only what the consumer reads</b> (epic qits-546, ticket qits-1149), the
   * same rule as {@code @qits/angular/testing}'s {@code addGoldenInteraction}. {@code consumes}
   * names those body paths: dot-separated keys, {@code []} after a key for the elements of an
   * array ({@code requests[].gates[].kind}); a path ending in {@code []} reads the elements but
   * none of their fields. {@code [field=value]} in place of {@code []} reads only the elements whose
   * {@code field} is that text ({@code requests[].gates[kind=CI].state}): the consumer looks one
   * element up by a key, so the recorded order of the others must not decide the example. Such an
   * array is built like {@code frozen.listFilteredTo} — {@code minArrayLike} of the selected
   * elements, "contains", never equals. Every other field stays free for the provider to change. An empty list
   * means the caller reads the status alone: the response then has no body and no {@code
   * Content-Type}. A path the recording does not hold throws.
   *
   * <p><b>{@code requestBody} is this consumer's OWN expectation, never the recording's request.</b>
   * The index's {@code body} field is what qits-projects' recorder happened to send while filling
   * that state — useful context, not a contract — so a POST row builds its matcher from what the
   * client actually sends. Only the recorded RESPONSE is read off the golden master.
   *
   * @throws NullPointerException when {@code trigger} is null: an interaction nobody can attribute
   *     to an entry point is exactly what the references exist to prevent
   */
  public static PactBuilder interaction(
      PactBuilder builder,
      String state,
      String operationId,
      Trigger trigger,
      DslPart requestBody,
      List<String> consumes) {
    Objects.requireNonNull(trigger, "trigger: every interaction names the entry point that makes it");
    Objects.requireNonNull(consumes, "consumes: name the body paths the caller reads, or none");
    Operation op = operation(state, operationId);
    DslPart body = responseBody(op, consumes);
    Map<String, Object> references = new LinkedHashMap<>();
    Map<String, String> call = new LinkedHashMap<>();
    call.put("app", PROVIDER);
    call.put("operationId", operationId);
    references.put("qits-call", call);
    references.put("qits-trigger", trigger.reference());
    return builder.expectsToReceiveHttpInteraction(
        description(operationId, trigger),
        http -> {
          http.state(state, new LinkedHashMap<String, Object>(op.params()));
          http.withRequest(
              request -> {
                request.method(op.method());
                if (op.hasPathParams()) {
                  request.path(Matchers.fromProviderState(op.expressionPath(), op.examplePath()));
                } else {
                  // A constant path: no generator, see Operation#hasPathParams.
                  request.path(op.examplePath());
                }
                // The recorded query (qits-1149): a value that is a {param} is a provider-state
                // expression, as the path is; a literal is sent as recorded.
                op.query()
                    .forEach(
                        (name, value) -> {
                          if (op.hasParam(value)) {
                            request.queryParameter(
                                name,
                                Matchers.fromProviderState(
                                    op.expression(value), op.example(value)));
                          } else {
                            request.queryParameter(name, value);
                          }
                        });
                return requestBody == null ? request : request.body(requestBody);
              });
          http.willRespondWith(
              response -> {
                response.status(op.status());
                if (body == null) {
                  return response; // the status alone: no body, no Content-Type
                }
                return response
                    .header("Content-Type", Matchers.regexp("application/json.*", "application/json"))
                    .body(body);
              });
          // pact-jvm 4.6's DSL has no setter for an arbitrary comment group (only `comment(text)`
          // and the test name), but the V4 model's comments map is mutable and written verbatim.
          http.getInteraction().getComments().put("references", Json.toJson(references));
          return http;
        });
  }

  /** The recorded body cut to {@code consumes}, with the index's matchers; null when the caller
   * reads the status alone. */
  static DslPart responseBody(Operation op, List<String> consumes) {
    JsonNode recorded = json(op.state(), op.operationId());
    if (!recorded.isObject()) {
      throw new IllegalStateException(
          "golden master " + op.state() + "/" + op.operationId()
              + ": only an object body is supported, got " + recorded.getNodeType());
    }
    JsonNode kept = consumed(recorded, consumes, op);
    if (kept == null) {
      return null;
    }
    PactDslJsonBody root = new PactDslJsonBody();
    fillObject(root, Shape.of(kept), "$", op, selectedArrays(consumes));
    return root;
  }

  // --- what the consumer reads ------------------------------------------------------------------

  /** The paths of {@code consumes} as a tree: which keys to keep, and what to keep in elements. */
  private static final class Pick {
    boolean whole;
    final LinkedHashMap<String, Pick> keys = new LinkedHashMap<>();
    Pick elements;
    /** The {@code [field=value]} step that reached {@link #elements}; {@code []} when none. */
    String selector = "[]";
  }

  /** One path's steps: a key, {@code []} for the elements of an array, or {@code [field=value]}
   * for the elements whose {@code field} is that text. */
  static List<String> steps(String path) {
    List<String> out = new ArrayList<>();
    for (String segment : path.split("\\.", -1)) {
      Matcher m = STEP.matcher(segment);
      if (!m.matches() || (m.group(1).isEmpty() && m.group(2).isEmpty())) {
        throw new IllegalArgumentException("consumes '" + path + "' is not a path");
      }
      if (!m.group(1).isEmpty()) {
        out.add(m.group(1));
      }
      Matcher bracket = BRACKET.matcher(m.group(2));
      while (bracket.find()) {
        out.add(bracket.group());
      }
    }
    return out;
  }

  private static final Pattern STEP =
      Pattern.compile("^([^\\[\\]]*)((?:\\[(?:[A-Za-z0-9_]+=[^\\]]+)?\\])*)$");

  private static final Pattern BRACKET = Pattern.compile("\\[[^\\]]*\\]");

  /** Whether a step reads array elements: {@code []} or {@code [field=value]}. */
  private static boolean isElements(String step) {
    return step.startsWith("[");
  }

  /** Whether {@code element} passes the step {@code [field=value]}; every element passes {@code []}. */
  private static boolean selects(String step, JsonNode element) {
    if (step.equals("[]")) {
      return true;
    }
    int eq = step.indexOf('=');
    String field = step.substring(1, eq);
    String value = step.substring(eq + 1, step.length() - 1);
    return element.isObject() && element.path(field).isTextual() && element.get(field).asText().equals(value);
  }

  /** The pact paths ({@code $.requests[*].gates}) of the arrays a {@code [field=value]} step selects
   * from. */
  static Set<String> selectedArrays(List<String> consumes) {
    Set<String> out = new HashSet<>();
    for (String path : consumes) {
      StringBuilder at = new StringBuilder("$");
      for (String step : steps(path)) {
        if (!isElements(step)) {
          at.append('.').append(step);
        } else {
          if (!step.equals("[]")) {
            out.add(at.toString());
          }
          at.append("[*]");
        }
      }
    }
    return out;
  }

  /**
   * The recorded body cut down to the paths of {@code consumes}, or null when the list is empty.
   * Throws naming the state, the operation and the path when a path is not in the body.
   */
  static JsonNode consumed(JsonNode body, List<String> consumes, Operation op) {
    if (consumes.isEmpty()) {
      return null;
    }
    Pick root = new Pick();
    for (String path : consumes) {
      List<String> walk = steps(path);
      if (!holds(body, walk)) {
        throw new IllegalArgumentException(
            "golden master " + op.state() + "/" + op.operationId() + ": consumes '" + path
                + "', which the recorded body does not hold");
      }
      Pick node = root;
      for (String step : walk) {
        if (isElements(step)) {
          if (node.elements != null && !node.selector.equals(step)) {
            throw new IllegalArgumentException(
                "consumes '" + path + "' reads an array as " + step + ", another path as "
                    + node.selector + ": name one");
          }
          node.selector = step;
          node = node.elements == null ? (node.elements = new Pick()) : node.elements;
        } else {
          node = node.keys.computeIfAbsent(step, k -> new Pick());
        }
      }
      // `entries[]` reads the elements, not their fields: only a path ending in a key reads it whole.
      if (!isElements(walk.get(walk.size() - 1))) {
        node.whole = true;
      }
    }
    return project(body, root);
  }

  /** Whether {@code value} holds the path {@code walk}: in at least one element, across an array. */
  private static boolean holds(JsonNode value, List<String> walk) {
    if (walk.isEmpty()) {
      return true;
    }
    String step = walk.get(0);
    List<String> rest = walk.subList(1, walk.size());
    if (isElements(step)) {
      if (!value.isArray()) {
        return false;
      }
      if (value.isEmpty()) {
        return step.equals("[]"); // nothing recorded there to bind; a selector must find one
      }
      for (JsonNode element : value) {
        if (selects(step, element) && holds(element, rest)) {
          return true;
        }
      }
      return false;
    }
    return value.isObject() && value.has(step) && holds(value.get(step), rest);
  }

  /** {@code value} with only what {@code node} keeps. An object element read without fields becomes
   * {@code {}}. */
  private static JsonNode project(JsonNode value, Pick node) {
    if (node.whole || value.isNull()) {
      return value;
    }
    if (value.isArray()) {
      if (node.elements == null) {
        return value;
      }
      com.fasterxml.jackson.databind.node.ArrayNode out = MAPPER.createArrayNode();
      value.forEach(
          element -> {
            if (selects(node.selector, element)) {
              out.add(project(element, node.elements));
            }
          });
      return out;
    }
    if (value.isObject()) {
      ObjectNode out = MAPPER.createObjectNode();
      node.keys.forEach(
          (key, child) -> {
            if (value.has(key)) {
              out.set(key, project(value.get(key), child));
            }
          });
      return out;
    }
    return value;
  }

  // --- the body ---------------------------------------------------------------------------------

  private static void fillObject(
      PactDslJsonBody target, Shape shape, String path, Operation op, Set<String> selected) {
    for (Map.Entry<String, Shape> field : shape.fields.entrySet()) {
      String name = field.getKey();
      Shape child = field.getValue();
      String childPath = path + "." + name;
      switch (child.kind) {
        case NULL -> target.nullValue(name);
        case LEAF -> leaf(target, name, child, childPath, op);
        case OBJECT -> {
          if (child.nullable) {
            throw unsupported(op, childPath, "an object that is null in some elements");
          }
          PactDslJsonBody nested = target.object(name);
          fillObject(nested, child, childPath, op, selected);
          nested.closeObject();
        }
        case ARRAY -> array(target, name, child, childPath, op, selected);
      }
    }
  }

  private static void leaf(
      PactDslJsonBody target, String name, Shape leaf, String path, Operation op) {
    JsonNode example = leaf.example;
    if (op.ids().contains(path)) {
      requireText(example, path, op, "ids");
      if (leaf.nullable) {
        target.or(name, example.asText(), new RegexMatcher(UUID_REGEX, example.asText()), NullMatcher.INSTANCE);
      } else {
        target.uuid(name, example.asText());
      }
    } else if (op.instants().contains(path)) {
      requireText(example, path, op, "instants");
      if (leaf.nullable) {
        target.or(name, example.asText(), new RegexMatcher(ISO_INSTANT, example.asText()), NullMatcher.INSTANCE);
      } else {
        target.stringMatcher(name, ISO_INSTANT, example.asText());
      }
    } else if (leaf.nullable) {
      // frozen.strings or an ordinary leaf: type match, widened to null where a sibling had null.
      target.or(name, scalar(example), TypeMatcher.INSTANCE, NullMatcher.INSTANCE);
    } else if (example.isTextual()) {
      target.stringType(name, example.asText());
    } else if (example.isNumber()) {
      target.numberType(name, example.numberValue());
    } else if (example.isBoolean()) {
      target.booleanType(name, example.asBoolean());
    } else {
      throw unsupported(op, path, "a " + example.getNodeType() + " leaf");
    }
  }

  private static void array(
      PactDslJsonBody target, String name, Shape array, String path, Operation op, Set<String> selected) {
    if (array.nullable) {
      throw unsupported(op, path, "an array that is null in some elements");
    }
    boolean filtered = path.equals(op.listFilteredTo()) || selected.contains(path);
    int n = array.length;
    // An array nested in merged elements may differ in length between them: it matches anything
    // from the shortest recorded to the longest, never only the shortest.
    int most = array.maxLength;
    if (n == 0) {
      // Nothing to build a template from: the recording says "empty", and an empty array with no
      // rule is compared as exactly that.
      target.array(name).closeArray();
      return;
    }
    Shape element = array.element;
    String elementPath = path + "[*]";
    switch (element.kind) {
      case OBJECT -> {
        PactDslJsonBody template =
            filtered ? target.minArrayLike(name, n, n) : target.minMaxArrayLike(name, n, most, n);
        fillObject(template, element, elementPath, op, selected);
        DslPart closed = template.closeObject();
        ((PactDslJsonArray) closed).closeArray();
      }
      case LEAF -> {
        PactDslJsonRootValue value = rootLeaf(element, elementPath, op);
        if (filtered) {
          target.minArrayLike(name, n, value, n);
        } else {
          target.minMaxArrayLike(name, n, most, value, n);
        }
      }
      default -> throw unsupported(op, elementPath, "an array of " + element.kind);
    }
  }

  private static PactDslJsonRootValue rootLeaf(Shape leaf, String path, Operation op) {
    if (leaf.nullable) {
      throw unsupported(op, path, "an array holding nulls");
    }
    JsonNode example = leaf.example;
    if (op.ids().contains(path)) {
      requireText(example, path, op, "ids");
      return PactDslJsonRootValue.uuid(example.asText());
    }
    if (op.instants().contains(path)) {
      requireText(example, path, op, "instants");
      return PactDslJsonRootValue.stringMatcher(ISO_INSTANT, example.asText());
    }
    if (example.isTextual()) {
      return PactDslJsonRootValue.stringType(example.asText());
    }
    if (example.isNumber()) {
      return PactDslJsonRootValue.numberType(example.numberValue());
    }
    if (example.isBoolean()) {
      return PactDslJsonRootValue.booleanType(example.asBoolean());
    }
    throw unsupported(op, path, "a " + example.getNodeType() + " array element");
  }

  private static Object scalar(JsonNode example) {
    if (example.isTextual()) {
      return example.asText();
    }
    if (example.isNumber()) {
      return example.numberValue();
    }
    if (example.isBoolean()) {
      return example.asBoolean();
    }
    throw new IllegalStateException("not a scalar: " + example);
  }

  private static void requireText(JsonNode example, String path, Operation op, String list) {
    if (!example.isTextual()) {
      throw new IllegalStateException(
          "golden master " + op.state() + "/" + op.operationId() + ": frozen." + list + " names "
              + path + ", which holds " + example.getNodeType() + ", not a string");
    }
  }

  private static IllegalStateException unsupported(Operation op, String path, String what) {
    return new IllegalStateException(
        "golden master " + op.state() + "/" + op.operationId() + ": " + path + " is " + what
            + ", which GoldenMasters cannot express as a pact matcher yet");
  }

  /**
   * The structure of a recorded value, with an array's elements MERGED into one template: field
   * union, a leaf's first non-null example, and {@code nullable} wherever any element held null
   * (or lacked the field). Used for structure and examples only — which matcher a leaf gets is the
   * index's decision, by path.
   */
  private static final class Shape {
    enum Kind {
      NULL,
      LEAF,
      OBJECT,
      ARRAY
    }

    Kind kind;
    boolean nullable;
    JsonNode example;
    final LinkedHashMap<String, Shape> fields = new LinkedHashMap<>();
    Shape element;
    int length;
    int maxLength;

    static Shape of(JsonNode node) {
      Shape shape = new Shape();
      if (node == null || node.isNull() || node.isMissingNode()) {
        shape.kind = Kind.NULL;
        shape.nullable = true;
      } else if (node.isObject()) {
        shape.kind = Kind.OBJECT;
        Iterator<Map.Entry<String, JsonNode>> it = node.fields();
        while (it.hasNext()) {
          Map.Entry<String, JsonNode> e = it.next();
          shape.fields.put(e.getKey(), of(e.getValue()));
        }
      } else if (node.isArray()) {
        shape.kind = Kind.ARRAY;
        shape.length = node.size();
        shape.maxLength = node.size();
        for (JsonNode e : node) {
          shape.element = shape.element == null ? of(e) : merge(shape.element, of(e));
        }
      } else {
        shape.kind = Kind.LEAF;
        shape.example = node;
      }
      return shape;
    }

    static Shape merge(Shape a, Shape b) {
      if (a.kind == Kind.NULL) {
        b.nullable = true;
        return b;
      }
      if (b.kind == Kind.NULL) {
        a.nullable = true;
        return a;
      }
      if (a.kind != b.kind) {
        throw new IllegalStateException(
            "golden master array elements disagree: " + a.kind + " and " + b.kind);
      }
      a.nullable |= b.nullable;
      switch (a.kind) {
        case OBJECT -> {
          List<String> keys = new ArrayList<>(a.fields.keySet());
          for (String key : b.fields.keySet()) {
            if (!keys.contains(key)) {
              keys.add(key);
            }
          }
          LinkedHashMap<String, Shape> merged = new LinkedHashMap<>();
          for (String key : keys) {
            Shape left = a.fields.get(key);
            Shape right = b.fields.get(key);
            merged.put(
                key,
                left == null ? merge(of(null), right) : right == null ? merge(left, of(null)) : merge(left, right));
          }
          a.fields.clear();
          a.fields.putAll(merged);
        }
        case ARRAY -> {
          a.length = Math.min(a.length, b.length);
          a.maxLength = Math.max(a.maxLength, b.maxLength);
          a.element =
              a.element == null ? b.element : b.element == null ? a.element : merge(a.element, b.element);
        }
        default -> {
          // LEAF: keep a's example; the matcher is a type match, so one example stands for all.
        }
      }
      return a;
    }
  }

  // --- reading the jar --------------------------------------------------------------------------

  /**
   * qits-projects' index, picked out of every {@code golden-masters/index.json} on the test
   * classpath by its {@code provider} field (qits-1149): this module pins several providers' golden
   * masters, every jar puts its tree at the same root, and the first one the class loader happens to
   * list need not be qits-projects'. Each recording is then read beside the index it came with.
   */
  private static JsonNode index() {
    JsonNode loaded = index;
    if (loaded == null) {
      List<String> seen = new ArrayList<>();
      try {
        java.util.Enumeration<java.net.URL> found = loader().getResources(ROOT + "index.json");
        while (found.hasMoreElements() && loaded == null) {
          java.net.URL url = found.nextElement();
          JsonNode candidate = MAPPER.readTree(read(url.toString()));
          seen.add(candidate.path("provider").asText());
          if (INDEX_PROVIDER.equals(candidate.path("provider").asText())) {
            loaded = candidate;
            String text = url.toString();
            indexBase = text.substring(0, text.length() - "index.json".length());
          }
        }
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
      if (loaded == null) {
        throw new IllegalStateException(
            "no golden-masters/index.json on the test classpath is "
                + INDEX_PROVIDER
                + "'s (found "
                + seen
                + ") — is eu.wohlben.qits:qits-projects-golden-masters a test dependency of this"
                + " module?");
      }
      if (loaded.path("formatVersion").asInt() != 1) {
        throw new IllegalStateException(
            "golden-masters/index.json is formatVersion " + loaded.path("formatVersion")
                + "; GoldenMasters reads formatVersion 1");
      }
      index = loaded;
    }
    return loaded;
  }

  /** Where qits-projects' index was found: its recordings sit beside it. */
  private static volatile String indexBase;

  private static String base() {
    index();
    return indexBase;
  }

  private static JsonNode stateNode(String state) {
    for (JsonNode node : index().path("states")) {
      if (state.equals(node.path("name").asText())) {
        return node;
      }
    }
    throw new IllegalArgumentException("qits-projects' golden masters record no state '" + state + "'");
  }

  private static Set<String> strings(JsonNode array) {
    Set<String> out = new java.util.LinkedHashSet<>();
    for (JsonNode e : array) {
      out.add(e.asText());
    }
    return Set.copyOf(out);
  }

  /** This class's own loader first: a stub answering on its own threads may carry a different
   * context loader, and the jar is on this class's test classpath regardless. */
  private static ClassLoader loader() {
    ClassLoader own = GoldenMasters.class.getClassLoader();
    return own != null ? own : Thread.currentThread().getContextClassLoader();
  }

  private static String read(String url) {
    try (InputStream in = java.net.URI.create(url).toURL().openStream()) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(url + " cannot be read", e);
    }
  }
}

package eu.wohlben.qits.maintenance.api;

import eu.wohlben.qits.bootstrap.graph.Ecosystem;
import eu.wohlben.qits.maintenance.peer.FakePeers;
import eu.wohlben.qits.maintenance.peer.PeerTarget;
import eu.wohlben.qits.maintenance.persistence.MaintenanceStore;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * <b>A small estate a userflow trace walks</b> (qits-3316), seeded into the store and the scripted
 * peers — shared by {@code UserflowTracesApiTest} and the provider state {@code a consumer whose ui
 * interaction reaches two providers and an event}, so the golden master and the test read the same
 * thing.
 *
 * <ul>
 *   <li>{@link #CONSUMER} declares pacts on {@link #PROJECTS}, {@link #CI} and {@link #DOCS}. Its UI
 *       interaction {@link #INTERACTION} calls {@code moveWorkStatus} on projects in two states and
 *       {@code listRuns} on ci; {@code show-work} and {@link #OTHER_INTERACTION} are two more. Its
 *       pact on docs is deployed and its jar is not in the registry.
 *   <li>projects' own pacts: {@code moveWorkStatus} calls ci's {@code getRun} and githost's {@code
 *       getBranch} ({@code kind: operation}). ci's own pact: {@code getRun} calls projects' {@code
 *       moveWorkStatus} — the cycle.
 *   <li>{@link #WORKSPACES} reacts to {@code WorkStatusChanged} by calling ci's {@code getRun}
 *       ({@code kind: event}).
 *   <li>Golden masters: projects records its events ({@code moveWorkStatus} publishes {@code
 *       WorkStatusChanged}, and {@code EntityCommented} too in one state); ci's index has no {@code
 *       publishesRecorded}; githost's jar is not a jar.
 * </ul>
 */
public final class UserflowTraceFixture {

  public static final String CONSUMER = "qits-landing-app";
  public static final String PROJECTS = "qits-projects-service";
  public static final String CI = "qits-ci-service";
  public static final String GITHOST = "qits-githost-service";
  public static final String WORKSPACES = "qits-workspaces-service";
  public static final String DOCS = "qits-docs-service";

  public static final String INTERACTION = "transition-work-status";
  public static final String OTHER_INTERACTION = "show-run";
  public static final String ROUTE = "projects/:slug/work/:id";

  public static final String PACT_VERSION = "2026.1201.1";
  public static final String DEPLOYED = "2026.1201.100";

  public static final String PROJECTS_GOLDEN_MASTERS = "qits-projects-golden-masters";
  public static final String CI_GOLDEN_MASTERS = "qits-ci-golden-masters";
  public static final String GITHOST_GOLDEN_MASTERS = "qits-githost-golden-masters";
  public static final String GOLDEN_MASTERS_VERSION = "2026.1201.2";

  private static final Instant RELEASED = Instant.parse("2026-12-01T00:00:00Z");

  private UserflowTraceFixture() {}

  /** Seeds the estate; the caller empties the store and the peers before and after. */
  public static void seed(MaintenanceStore store, FakePeers peers) {
    Map<String, String> applications = new LinkedHashMap<>();
    applications.put(CONSUMER, "qits-landing-app");
    applications.put(PROJECTS, "qits-projects");
    applications.put(CI, "qits-ci");
    applications.put(GITHOST, "qits-githost");
    applications.put(WORKSPACES, "qits-workspaces");
    StringBuilder pins = new StringBuilder();
    for (Map.Entry<String, String> app : applications.entrySet()) {
      store.upsertArtifact(
          Ecosystem.DOCKER, "qits/" + app.getValue(), DEPLOYED, app.getKey(), RELEASED);
      pins.append(pins.length() == 0 ? "" : ",")
          .append("{\"applicationName\":\"")
          .append(app.getValue())
          .append("\",\"shas\":[\"")
          .append(DEPLOYED)
          .append("\"]}");
    }
    peers.answer(
        PeerTarget.DEPLOYMENTS,
        "/deployments/api/pins",
        FakePeers.Scripted.ok("{\"pins\":[" + pins + "]}"));

    store.replacePactEdges(CONSUMER, List.of(PROJECTS, CI, DOCS));
    store.replacePactEdges(PROJECTS, List.of(CI, GITHOST));
    store.replacePactEdges(CI, List.of(PROJECTS));
    store.replacePactEdges(WORKSPACES, List.of(CI));

    pact(
        store,
        peers,
        CONSUMER,
        PROJECTS,
        List.of(
            ui(INTERACTION, ROUTE, "POST", "/projects/api/work/qits-1/status", "moveWorkStatus",
                "a refined ticket"),
            ui(INTERACTION, ROUTE, "POST", "/projects/api/work/qits-1/status", "moveWorkStatus",
                "a ticket in review"),
            ui("show-work", ROUTE, "GET", "/projects/api/work/qits-1", "getWork",
                "a refined ticket")));
    pact(
        store,
        peers,
        CONSUMER,
        CI,
        List.of(
            ui(INTERACTION, null, "GET", "/ci/api/runs", "listRuns", "some runs"),
            ui(OTHER_INTERACTION, "projects/:slug/ci/runs/:id", "GET", "/ci/api/runs/run-1",
                "getRun", "a run")));
    // Deployed, and its jar is not in the registry: the trace names it and carries on.
    store.upsertArtifact(
        Ecosystem.MAVEN,
        "eu.wohlben.qits:" + CONSUMER + "-pacts-" + DOCS,
        PACT_VERSION,
        CONSUMER,
        RELEASED);
    pact(
        store,
        peers,
        PROJECTS,
        CI,
        List.of(operation("moveWorkStatus", "GET", "/ci/api/runs/run-1", "getRun", "a run")));
    pact(
        store,
        peers,
        PROJECTS,
        GITHOST,
        List.of(
            operation(
                "moveWorkStatus", "GET", "/githost/api/branches/main", "getBranch", "a branch")));
    pact(
        store,
        peers,
        CI,
        PROJECTS,
        List.of(
            operation(
                "getRun", "POST", "/projects/api/work/qits-1/status", "moveWorkStatus",
                "a refined ticket")));
    pact(
        store,
        peers,
        WORKSPACES,
        CI,
        List.of(event("WorkStatusChanged", "GET", "/ci/api/runs/run-1", "getRun", "a run")));

    goldenMasters(
        store,
        peers,
        PROJECTS,
        PROJECTS_GOLDEN_MASTERS,
        index(
            "qits-projects",
            true,
            "{\"name\":\"a refined ticket\",\"operations\":["
                + "{\"operationId\":\"moveWorkStatus\",\"method\":\"POST\",\"status\":200,"
                + "\"publishes\":[\"WorkStatusChanged\"]},"
                + "{\"operationId\":\"getWork\",\"method\":\"GET\",\"status\":200}]},"
                + "{\"name\":\"a ticket in review\",\"operations\":["
                + "{\"operationId\":\"moveWorkStatus\",\"method\":\"POST\",\"status\":200,"
                + "\"publishes\":[\"WorkStatusChanged\",\"EntityCommented\"]}]}"));
    goldenMasters(
        store,
        peers,
        CI,
        CI_GOLDEN_MASTERS,
        index(
            "qits-ci",
            false,
            "{\"name\":\"a run\",\"operations\":[{\"operationId\":\"getRun\",\"method\":\"GET\","
                + "\"status\":200}]}"));
    store.upsertArtifact(
        Ecosystem.MAVEN,
        "eu.wohlben.qits:" + GITHOST_GOLDEN_MASTERS,
        GOLDEN_MASTERS_VERSION,
        GITHOST,
        RELEASED);
    peers.answerBytes(
        PeerTarget.MAVEN_REGISTRY,
        PactJarFixture.path(GITHOST_GOLDEN_MASTERS, GOLDEN_MASTERS_VERSION),
        "not a jar".getBytes(StandardCharsets.UTF_8));
  }

  /**
   * Re-seeds {@link #WORKSPACES}' pact on ci with two more event rows: {@code EntityCommented (why
   * it listens)} calling {@code getRun} on run-2, and {@code * (anything)} calling {@code listRuns}.
   * Only for the test that wants them; the provider state does not call it.
   */
  public static void seedExplainedTriggers(MaintenanceStore store, FakePeers peers) {
    pact(
        store,
        peers,
        WORKSPACES,
        CI,
        List.of(
            event("WorkStatusChanged", "GET", "/ci/api/runs/run-1", "getRun", "a run"),
            event(
                "EntityCommented (why it listens)", "GET", "/ci/api/runs/run-2", "getRun", "a run"),
            event("* (anything)", "GET", "/ci/api/runs", "listRuns", "some runs")));
  }

  /** One interaction of a pact: its trigger, request, operation and state. */
  private record Row(String trigger, String method, String path, String operationId, String state) {}

  private static Row ui(
      String interaction, String route, String method, String path, String op, String state) {
    return new Row(
        "{\"kind\":\"ui\",\"app\":\"" + CONSUMER + "\",\"interaction\":\"" + interaction + "\""
            + (route == null ? "" : ",\"route\":\"" + route + "\"")
            + "}",
        method,
        path,
        op,
        state);
  }

  private static Row operation(
      String trigger, String method, String path, String op, String state) {
    return new Row(
        "{\"kind\":\"operation\",\"operationId\":\"" + trigger + "\"}", method, path, op, state);
  }

  private static Row event(String trigger, String method, String path, String op, String state) {
    return new Row("{\"kind\":\"event\",\"event\":\"" + trigger + "\"}", method, path, op, state);
  }

  /** A pact row in the store and its jar in the registry. */
  private static void pact(
      MaintenanceStore store, FakePeers peers, String consumer, String provider, List<Row> rows) {
    String artifactId = consumer + "-pacts-" + provider;
    store.upsertArtifact(
        Ecosystem.MAVEN, "eu.wohlben.qits:" + artifactId, PACT_VERSION, consumer, RELEASED);
    List<String> interactions = new ArrayList<>();
    for (Row row : rows) {
      interactions.add(
          "{\"type\":\"Synchronous/HTTP\",\"description\":\""
              + row.operationId()
              + " in "
              + row.state()
              + "\",\"comments\":{\"references\":{\"qits-call\":{\"app\":\""
              + provider
              + "\",\"operationId\":\""
              + row.operationId()
              + "\"},\"qits-trigger\":"
              + row.trigger()
              + "}},\"providerStates\":[{\"name\":\""
              + row.state()
              + "\"}],\"request\":{\"method\":\""
              + row.method()
              + "\",\"path\":\""
              + row.path()
              + "\"},\"response\":{\"status\":200}}");
    }
    String pact =
        "{\"consumer\":{\"name\":\""
            + consumer
            + "\"},\"provider\":{\"name\":\""
            + provider
            + "\"},\"interactions\":["
            + String.join(",", interactions)
            + "],\"metadata\":{\"pactSpecification\":{\"version\":\"4.0\"}}}";
    peers.answerBytes(
        PeerTarget.MAVEN_REGISTRY,
        PactJarFixture.path(artifactId, PACT_VERSION),
        PactJarFixture.jar(Map.of("pacts/" + consumer + "_" + provider + ".json", pact)));
  }

  /** A golden-masters row in the store and its jar, holding {@code index}, in the registry. */
  private static void goldenMasters(
      MaintenanceStore store, FakePeers peers, String repository, String artifactId, String index) {
    store.upsertArtifact(
        Ecosystem.MAVEN,
        "eu.wohlben.qits:" + artifactId,
        GOLDEN_MASTERS_VERSION,
        repository,
        RELEASED);
    peers.answerBytes(
        PeerTarget.MAVEN_REGISTRY,
        PactJarFixture.path(artifactId, GOLDEN_MASTERS_VERSION),
        PactJarFixture.jar(Map.of("golden-masters/index.json", index)));
  }

  private static String index(String provider, boolean publishesRecorded, String states) {
    return "{\"formatVersion\":1,\"provider\":\""
        + provider
        + "\""
        + (publishesRecorded ? ",\"publishesRecorded\":true" : "")
        + ",\"states\":["
        + states
        + "]}";
  }
}

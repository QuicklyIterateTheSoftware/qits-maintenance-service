package eu.wohlben.qits.maintenance.bus;

import static eu.wohlben.qits.maintenance.bus.ForeignEventContractTest.frame;
import static eu.wohlben.qits.maintenance.bus.ForeignEventContractTest.repositoryArchivedPayload;
import static eu.wohlben.qits.maintenance.bus.ForeignEventContractTest.repositoryDeletedPayload;
import static eu.wohlben.qits.maintenance.bus.ForeignEventContractTest.repositoryRenamedPayload;
import static eu.wohlben.qits.maintenance.bus.ForeignEventContractTest.repositoryUnarchivedPayload;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.bootstrap.graph.Ecosystem;
import eu.wohlben.qits.bootstrap.graph.manifest.ParsedPin;
import eu.wohlben.qits.maintenance.api.Fixture;
import eu.wohlben.qits.maintenance.api.InventoryReset;
import eu.wohlben.qits.maintenance.catalog.CatalogReader;
import eu.wohlben.qits.maintenance.entity.MtReleaseRequest;
import eu.wohlben.qits.maintenance.entity.MtRepository;
import eu.wohlben.qits.maintenance.manifest.GroupConfig;
import eu.wohlben.qits.maintenance.model.GroupSource;
import eu.wohlben.qits.maintenance.model.PinKind;
import eu.wohlben.qits.maintenance.model.RepositoryStatus;
import eu.wohlben.qits.maintenance.peer.FakePeers;
import eu.wohlben.qits.maintenance.peer.PeerTarget;
import eu.wohlben.qits.maintenance.persistence.MaintenanceStore;
import eu.wohlben.qits.maintenance.work.WorkQueue;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * End-to-end tests for {@link RepositoryLifecycleListener} (qits-3743, qits-3727 AC#1): immediate
 * cleanup on {@code RepositoryArchived}, {@code RepositoryDeleted}, {@code RepositoryUnarchived},
 * and {@code RepositoryRenamed}.
 */
@QuarkusTest
class RepositoryLifecycleListenerTest {

  private static final String REPO = "qits-lifecycle-service";
  private static final String ARCHIVED_NAME = "archived-qits-lifecycle-service";
  private static final String RENAMED_NAME = "qits-lifecycle-renamed-service";
  private static final String REPO_ID = "repo-lifecycle-id-1";
  private static final String PROVIDER = "qits-projects-service";

  @Inject RepositoryLifecycleListener listener;

  @Inject MaintenanceStore store;

  @Inject FakePeers peers;

  @Inject InventoryReset inventory;

  @Inject WorkQueue queue;

  @BeforeEach
  void reset() {
    queue.awaitIdle(Duration.ofSeconds(30));
    inventory.clear();
    peers.reset();
    Fixture.scriptScan(peers);
  }

  @Test
  void subscribesToAllFourLifecycleEventsUnderItsOwnStorageKey() {
    assertEquals("maintenance-repository-lifecycle", listener.consumerId());
    assertEquals(
        Set.of(
            "RepositoryArchived",
            "RepositoryUnarchived",
            "RepositoryDeleted",
            "RepositoryRenamed"),
        listener.signatures());
  }

  @Test
  void repositoryArchivedMarksArchivedRenamesDeletesCachesAndWithdrawsMainOnlyRequest() {
    seedActiveRepository(REPO, REPO_ID);
    store.replacePactEdges(REPO, List.of(PROVIDER));
    store.replacePactEdges(ARCHIVED_NAME, List.of(PROVIDER));
    String requests = "/projects/api/repositories/" + REPO_ID + "/release-requests";
    String ours = "rr-ours-" + UUID.randomUUID();
    String shared = "rr-shared-" + UUID.randomUUID();
    store.recordOpenedRequest(ours, REPO, "main", MtReleaseRequest.MAIN_ONLY, null, Instant.now());
    store.recordOpenedRequest(
        shared, REPO, "main", MtReleaseRequest.MAIN_ONLY, null, Instant.now());
    peers.answer(
        PeerTarget.PROJECTS,
        requests,
        FakePeers.Scripted.ok(
            "{\"requests\":[{\"id\":\"" + ours + "\",\"state\":\"PENDING\"},"
                + "{\"id\":\"" + shared + "\",\"state\":\"PENDING\"}]}"));
    peers.answer(
        PeerTarget.PROJECTS,
        requests + "/" + ours,
        FakePeers.Scripted.ok(
            "{\"request\":{\"id\":\"" + ours + "\",\"state\":\"PENDING\","
                + "\"sources\":[{\"kind\":\"BRANCH\",\"name\":\"main\"}]}}"));
    peers.answer(
        PeerTarget.PROJECTS,
        requests + "/" + shared,
        FakePeers.Scripted.ok(
            "{\"request\":{\"id\":\"" + shared + "\",\"state\":\"PENDING\","
                + "\"sources\":[{\"kind\":\"BRANCH\",\"name\":\"main\"},"
                + "{\"kind\":\"BRANCH\",\"name\":\"feature/human\"}]}}"));
    peers.answer(
        PeerTarget.PROJECTS,
        requests + "/" + ours + "/withdraw",
        FakePeers.Scripted.ok("{\"request\":{\"id\":\"" + ours + "\",\"state\":\"WITHDRAWN\"}}"));

    listener.onFrame(
        frame(
            "RepositoryArchived",
            repositoryArchivedPayload(Fixture.PROJECT, REPO_ID, REPO, ARCHIVED_NAME)));
    queue.awaitIdle(Duration.ofSeconds(30));

    assertTrue(store.repository(REPO).isEmpty(), "renamed cleanly to archived name");
    MtRepository archived = store.repository(ARCHIVED_NAME).orElseThrow();
    assertEquals(RepositoryStatus.ARCHIVED.name(), archived.status);
    assertEquals(REPO_ID, archived.catalogId);
    assertTrue(store.pins(REPO).isEmpty());
    assertTrue(store.pins(ARCHIVED_NAME).isEmpty());
    assertTrue(store.groups(REPO).isEmpty());
    assertTrue(store.gitlinkPins(REPO).isEmpty());
    assertTrue(store.allMainPins().stream().noneMatch(p -> REPO.equals(p.repository)));
    assertTrue(
        store.pactConsumers(PROVIDER).isEmpty(),
        "consumer pact edges deleted for both oldName and newName");
    assertEquals(1, peers.bodiesFor(requests + "/" + ours + "/withdraw").size());
    assertNotNull(store.releaseRequest(ours).orElseThrow().withdrawnAt);
    assertFalse(peers.called(PeerTarget.PROJECTS, requests + "/" + shared + "/withdraw"));
    assertNull(store.releaseRequest(shared).orElseThrow().withdrawnAt);
  }

  @Test
  void repositoryArchivedHandlesCollisionWhenNewNameRowAlreadyExists() {
    seedActiveRepository(REPO, REPO_ID);
    seedActiveRepository(ARCHIVED_NAME, REPO_ID);

    listener.onFrame(
        frame(
            "RepositoryArchived",
            repositoryArchivedPayload(Fixture.PROJECT, REPO_ID, REPO, ARCHIVED_NAME)));
    queue.awaitIdle(Duration.ofSeconds(30));

    assertEquals(
        RepositoryStatus.ARCHIVED.name(), store.repository(ARCHIVED_NAME).orElseThrow().status);
    assertEquals(RepositoryStatus.ARCHIVED.name(), store.repository(REPO).orElseThrow().status);
    assertTrue(store.pins(REPO).isEmpty());
    assertTrue(store.pins(ARCHIVED_NAME).isEmpty());
  }

  @Test
  void repositoryDeletedMarksAbsentAndDeletesAllCaches() {
    seedActiveRepository(REPO, REPO_ID);
    store.replacePactEdges(REPO, List.of(PROVIDER));

    listener.onFrame(
        frame("RepositoryDeleted", repositoryDeletedPayload(Fixture.PROJECT, REPO_ID, REPO)));

    MtRepository deleted = store.repository(REPO).orElseThrow();
    assertEquals(RepositoryStatus.ABSENT.name(), deleted.status);
    assertTrue(store.pins(REPO).isEmpty());
    assertTrue(store.groups(REPO).isEmpty());
    assertTrue(store.gitlinkPins(REPO).isEmpty());
    assertTrue(store.allMainPins().stream().noneMatch(p -> REPO.equals(p.repository)));
    assertTrue(store.pactConsumers(PROVIDER).isEmpty());
  }

  @Test
  void repositoryUnarchivedRenamesBackMovesOutOfArchivedAndQueuesImmediateScan() {
    seedActiveRepository(REPO, REPO_ID);
    listener.onFrame(
        frame(
            "RepositoryArchived",
            repositoryArchivedPayload(Fixture.PROJECT, REPO_ID, REPO, ARCHIVED_NAME)));
    queue.awaitIdle(Duration.ofSeconds(30));
    assertEquals(
        RepositoryStatus.ARCHIVED.name(), store.repository(ARCHIVED_NAME).orElseThrow().status);

    scriptRepositoryInCatalogAndGitHost(REPO, REPO_ID, PROVIDER);

    listener.onFrame(
        frame(
            "RepositoryUnarchived",
            repositoryUnarchivedPayload(Fixture.PROJECT, REPO_ID, ARCHIVED_NAME, REPO)));
    queue.awaitIdle(Duration.ofSeconds(60));

    assertTrue(store.repository(ARCHIVED_NAME).isEmpty());
    MtRepository live = store.repository(REPO).orElseThrow();
    assertEquals(RepositoryStatus.OK.name(), live.status, live.message);
    assertFalse(store.pins(REPO).isEmpty(), "pins restored by immediate scan");
    assertEquals(List.of(REPO), store.pactConsumers(PROVIDER), "pact edges restored by immediate scan");
  }

  @Test
  void repositoryRenamedRetiresActiveOldRowAndQueuesScanForNewName() {
    seedActiveRepository(REPO, REPO_ID);
    store.replacePactEdges(REPO, List.of(PROVIDER));
    scriptRepositoryInCatalogAndGitHost(RENAMED_NAME, REPO_ID, PROVIDER);

    listener.onFrame(
        frame(
            "RepositoryRenamed",
            repositoryRenamedPayload(Fixture.PROJECT, REPO_ID, REPO, RENAMED_NAME)));
    queue.awaitIdle(Duration.ofSeconds(60));

    assertEquals(RepositoryStatus.ABSENT.name(), store.repository(REPO).orElseThrow().status);
    assertTrue(store.pins(REPO).isEmpty());
    assertEquals(RepositoryStatus.OK.name(), store.repository(RENAMED_NAME).orElseThrow().status);
    assertEquals(List.of(RENAMED_NAME), store.pactConsumers(PROVIDER));
  }

  @Test
  void poisonPayloadsAreSettledWithoutThrowing() {
    listener.onFrame(frame("RepositoryArchived", "not json"));
    listener.onFrame(frame("RepositoryArchived", "{}"));
    listener.onFrame(frame("RepositoryDeleted", "{}"));
    listener.onFrame(frame("RepositoryUnarchived", "{}"));
    listener.onFrame(frame("RepositoryRenamed", "{}"));
    assertTrue(store.repositories().isEmpty());
  }

  private void seedActiveRepository(String name, String catalogId) {
    Instant now = Instant.now();
    store.replaceInventory(
        name,
        Fixture.PROJECT,
        catalogId,
        "SERVICE",
        "main",
        RepositoryStatus.OK,
        "sha-1",
        null,
        List.of(
            ParsedPin.of(
                Ecosystem.MAVEN,
                "pom.xml",
                "eu.wohlben.qits:qits-eventstream",
                "2026.811.1",
                null,
                "dependency:eu.wohlben.qits:qits-eventstream")),
        List.of(GroupConfig.Group.ofKind("dependencies", PinKind.INTERNAL)),
        GroupSource.DEFAULT,
        pin -> PinKind.INTERNAL,
        List.of(
            new MaintenanceStore.GitlinkPin(
                "webui", "qits-lifecycle-frontend", "sha-sub", "npm", "@qits/ui", "2026.811.1", "package.json")),
        now);
    store.replaceMainPins(
        name,
        "sha-1",
        List.of(
            new MaintenanceStore.MainPin(
                "maven",
                "eu.wohlben.qits:qits-eventstream",
                "2026.811.1",
                "pom.xml",
                null,
                PinKind.INTERNAL)));
  }

  private void scriptRepositoryInCatalogAndGitHost(
      String name, String catalogId, String pactProvider) {
    String sha = "1234567890abcdef1234567890abcdef12345678";
    peers.answer(
        PeerTarget.GITHOST,
        CatalogReader.PATH,
        FakePeers.Scripted.ok(
            "{\"repositories\":[{\"id\":\"" + catalogId + "\",\"projectId\":\"" + Fixture.PROJECT
                + "\",\"name\":\"" + name
                + "\",\"mainBranch\":\"main\",\"archetype\":\"SERVICE\","
                + "\"declared\":true,\"archived\":false}]}"));
    String tree = "/git/" + Fixture.PROJECT + "/" + name + "/tree/";
    String blob = "/git/" + Fixture.PROJECT + "/" + name + "/blob/" + sha + "/";
    String root = "{\"entries\":[{\"name\":\"pom.xml\",\"type\":\"blob\"}]}";
    Map<String, String> headers = Map.of("Git-Commit-Sha", sha);
    peers.answer(PeerTarget.GITHOST, tree + "main", FakePeers.Scripted.ok(root, headers));
    peers.answer(PeerTarget.GITHOST, tree + sha, FakePeers.Scripted.ok(root, headers));
    peers.answer(
        PeerTarget.GITHOST,
        blob + "pom.xml",
        FakePeers.Scripted.ok(
            """
            <project>
              <groupId>eu.wohlben.qits</groupId>
              <artifactId>%s</artifactId>
              <version>2026.900.1</version>
              <dependencies>
                <dependency>
                  <groupId>eu.wohlben.qits</groupId>
                  <artifactId>qits-eventstream</artifactId>
                  <version>2026.821.3</version>
                </dependency>
              </dependencies>
            </project>
            """
                .formatted(name),
            headers));
    peers.answer(
        PeerTarget.GITHOST,
        blob + ".config/qits/release.yml",
        FakePeers.Scripted.ok(
            "contracts:\n  pacts:\n    " + pactProvider + ": { packages: [maven] }\n", headers));
  }
}

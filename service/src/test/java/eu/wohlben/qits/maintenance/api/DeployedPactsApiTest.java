package eu.wohlben.qits.maintenance.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;

import eu.wohlben.qits.bootstrap.graph.Ecosystem;
import eu.wohlben.qits.maintenance.entity.MtPin;
import eu.wohlben.qits.maintenance.entity.MtRepository;
import eu.wohlben.qits.maintenance.model.ReleaseOrigin;
import eu.wohlben.qits.maintenance.peer.FakePeers;
import eu.wohlben.qits.maintenance.peer.PeerTarget;
import eu.wohlben.qits.maintenance.persistence.MaintenanceStore;
import eu.wohlben.qits.maintenance.work.WorkQueue;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@code GET /deployed-pacts} (qits-1765): the newest pact at or below each deployed consumer
 * version, compared as calver, one row per (consumer, pact version) — and the refusals.
 */
@QuarkusTest
class DeployedPactsApiTest {

  private static final String URL = "/maintenance/api/deployed-pacts";

  private static final String PROVIDER = "qits-projects-service";

  private static final String CONSUMER = "qits-maintenance-service";

  private static final String ARTIFACT = CONSUMER + "-pacts-" + PROVIDER;

  /** What qits-deployments calls the consumer: the last segment of its image. */
  private static final String APPLICATION = "qits-maintenance";

  @Inject FakePeers peers;

  @Inject MaintenanceStore store;

  @Inject InventoryReset inventory;

  @Inject WorkQueue queue;

  @BeforeEach
  void reset() {
    queue.awaitIdle(Duration.ofSeconds(30));
    inventory.clear();
    peers.reset();
    store.upsertArtifact(
        Ecosystem.DOCKER,
        "qits/" + APPLICATION,
        "2026.1030.204903",
        CONSUMER,
        Instant.parse("2026-10-30T20:49:03Z"));
  }

  /**
   * Pacts at 312 and 1200 of one day — text order would put 1200 first — and deployed versions at
   * 900 and 1300: 900 takes 312 (1200 is above it), 1300 takes 1200.
   */
  @Test
  void eachDeployedVersionTakesTheNewestPactAtOrBelowItNumerically() {
    pact(CONSUMER, "2026.1030.312");
    pact(CONSUMER, "2026.1030.1200");
    deployed(APPLICATION, "2026.1030.900", "2026.1030.1300");

    given()
        .header("Authorization", SuiteBearers.ciRun())
        .queryParam("provider", PROVIDER)
        .when()
        .get(URL)
        .then()
        .statusCode(200)
        .body("provider", equalTo(PROVIDER))
        .body("pacts", hasSize(2))
        .body("pacts[0].consumerRepository", equalTo(CONSUMER))
        .body("pacts[0].groupId", equalTo("eu.wohlben.qits"))
        .body("pacts[0].artifactId", equalTo(ARTIFACT))
        .body("pacts[0].pactVersion", equalTo("2026.1030.312"))
        .body("pacts[0].deployedVersions", contains("2026.1030.900"))
        .body("pacts[1].pactVersion", equalTo("2026.1030.1200"))
        .body("pacts[1].deployedVersions", contains("2026.1030.1300"));
  }

  /**
   * Sparse pacts: two deployed versions after the same pact are ONE row naming both, newest first;
   * a deployed version older than every pact, and a commit sha, name none.
   */
  @Test
  void deployedVersionsSharingAPactAreOneRowAndOnesBelowEveryPactAreSkipped() {
    pact(CONSUMER, "2026.1028.235307");
    pact(CONSUMER, "2026.1031.1");
    deployed(
        APPLICATION,
        "2026.1030.192107",
        "2026.1030.204903",
        "2026.1027.1",
        "3f1a9c0b7d2e4f5a6b8c9d0e1f2a3b4c5d6e7f80");

    given()
        .header("Authorization", SuiteBearers.ciRun())
        .queryParam("provider", PROVIDER)
        .when()
        .get(URL)
        .then()
        .statusCode(200)
        .body("pacts", hasSize(1))
        .body("pacts[0].pactVersion", equalTo("2026.1028.235307"))
        .body(
            "pacts[0].deployedVersions", contains("2026.1030.204903", "2026.1030.192107"));
  }

  /** An exact match is "at or below"; consumers are sorted; another provider's pacts stay out. */
  @Test
  void consumersAreSortedAndOnlyTheNamedProvidersPactsCount() {
    String other = "qits-ci-service";
    store.upsertArtifact(
        Ecosystem.DOCKER, "qits/qits-ci", "2026.1029.5", other, Instant.parse("2026-10-29T00:00:05Z"));
    pact(CONSUMER, "2026.1030.204903");
    pact(other, "2026.1029.5");
    store.upsertArtifact(
        Ecosystem.MAVEN,
        "eu.wohlben.qits:" + CONSUMER + "-pacts-qits-ci-service",
        "2026.1030.1",
        CONSUMER,
        Instant.parse("2026-10-30T00:00:01Z"));
    peers.answer(
        PeerTarget.DEPLOYMENTS,
        "/deployments/api/pins",
        FakePeers.Scripted.ok(
            "{\"pins\":[{\"applicationName\":\""
                + APPLICATION
                + "\",\"shas\":[\"2026.1030.204903\"]},{\"applicationName\":\"qits-ci\",\"shas\":[\"2026.1029.5\"]}]}"));

    given()
        .header("Authorization", SuiteBearers.ciRun())
        .queryParam("provider", PROVIDER)
        .when()
        .get(URL)
        .then()
        .statusCode(200)
        .body("pacts.consumerRepository", contains(other, CONSUMER))
        .body("pacts.pactVersion", contains("2026.1029.5", "2026.1030.204903"))
        .body("pacts[0].artifactId", equalTo(other + "-pacts-" + PROVIDER));
  }

  @Test
  void anUnknownProviderIsAnEmptyList() {
    pact(CONSUMER, "2026.1028.235307");
    deployed(APPLICATION, "2026.1030.204903");

    given()
        .header("Authorization", SuiteBearers.ciRun())
        .queryParam("provider", "qits-nobody-service")
        .when()
        .get(URL)
        .then()
        .statusCode(200)
        .body("provider", equalTo("qits-nobody-service"))
        .body("pacts", empty());
  }

  /**
   * qits-3183: a pact jar is published only when it changes, so a release that DROPS the pact
   * publishes nothing and the floor still finds the last jar. The deployed version whose own tag no
   * longer declares the provider leaves the list; the rollback version that still declares it stays.
   */
  @Test
  void aReleaseThatDropsThePactLeavesTheListOnceDeployed() {
    repository(CONSUMER);
    pact(CONSUMER, "2026.1030.312");
    deployed(APPLICATION, "2026.1030.900", "2026.1030.1300");
    releaseYml(CONSUMER, "2026.1030.900", PROVIDER, "qits-events-service");
    releaseYml(CONSUMER, "2026.1030.1300", "qits-events-service");

    given()
        .header("Authorization", SuiteBearers.ciRun())
        .queryParam("provider", PROVIDER)
        .when()
        .get(URL)
        .then()
        .statusCode(200)
        .body("pacts", hasSize(1))
        .body("pacts[0].pactVersion", equalTo("2026.1030.312"))
        .body("pacts[0].deployedVersions", contains("2026.1030.900"));

    // Once the dropping release is all that serves, the consumer is gone from the list — and the
    // answer per tag is remembered, so the git host is not asked again.
    org.junit.jupiter.api.Assertions.assertEquals(
        java.util.Map.of(
            "2026.1030.900", java.util.List.of("qits-events-service", PROVIDER),
            "2026.1030.1300", java.util.List.of("qits-events-service")),
        store.releasePactProviders(CONSUMER));
    deployed(APPLICATION, "2026.1030.1300");
    long readsBefore = readsOf(blob(CONSUMER, "2026.1030.1300"));
    org.junit.jupiter.api.Assertions.assertEquals(1, readsBefore);
    given()
        .header("Authorization", SuiteBearers.ciRun())
        .queryParam("provider", PROVIDER)
        .when()
        .get(URL)
        .then()
        .statusCode(200)
        .body("pacts", empty());
    org.junit.jupiter.api.Assertions.assertEquals(
        readsBefore, readsOf(blob(CONSUMER, "2026.1030.1300")));
  }

  /** A tag without a release.yml declares no pact, which is an answer and drops the row. */
  @Test
  void aReleaseWithoutAReleaseYmlDeclaresNoPact() {
    repository(CONSUMER);
    pact(CONSUMER, "2026.1030.312");
    deployed(APPLICATION, "2026.1030.900");
    peers.answer(
        PeerTarget.GITHOST,
        "/git/qits/" + CONSUMER + "/tree/refs%2Ftags%2F2026.1030.900",
        FakePeers.Scripted.ok("{\"entries\":[]}"));

    given()
        .header("Authorization", SuiteBearers.ciRun())
        .queryParam("provider", PROVIDER)
        .when()
        .get(URL)
        .then()
        .statusCode(200)
        .body("pacts", empty());
  }

  /**
   * A release.yml the git host cannot serve says nothing about the pact: the version keeps it, and
   * nothing is remembered, so the next ask reads the tag again.
   */
  @Test
  void aReleaseThatCannotBeReadKeepsItsPact() {
    repository(CONSUMER);
    pact(CONSUMER, "2026.1030.312");
    deployed(APPLICATION, "2026.1030.900");
    peers.answer(
        PeerTarget.GITHOST,
        blob(CONSUMER, "2026.1030.900"),
        FakePeers.Scripted.unreachable("connection refused"));

    given()
        .header("Authorization", SuiteBearers.ciRun())
        .queryParam("provider", PROVIDER)
        .when()
        .get(URL)
        .then()
        .statusCode(200)
        .body("pacts", hasSize(1))
        .body("pacts[0].deployedVersions", contains("2026.1030.900"));
    org.junit.jupiter.api.Assertions.assertTrue(
        store.releasePactProviders(CONSUMER).isEmpty());
  }

  /** A consumer qits-deployments never runs: its image is launched at a version another pins. */
  private static final String PINNED_CONSUMER = "qits-mirror-node-daemon";

  /** The maven coordinate whose version IS the image tag, released beside the image. */
  private static final String CARRIER = "eu.wohlben.qits:qits-mirror-node-image";

  /** The repository whose pom pins {@link #CARRIER}. */
  private static final String PINNER = "qits-system-service";

  private static final String PINNED_VERSION = "2026.1201.200";

  /**
   * qits-3673: the consumer has no deployment, but another repository's maven pin names a carrier
   * jar its release published beside an image at that version. That version serves, so it takes the
   * newest pact at or below it — 100, never 300 above it.
   */
  @Test
  void aVersionAPinCarriesAnImageAtServesLikeADeployedOne() {
    pactOf(PINNED_CONSUMER, "2026.1201.100", null);
    pactOf(PINNED_CONSUMER, "2026.1201.300", null);
    carrierRelease(PINNED_VERSION, true);
    pin(PINNER, CARRIER, PINNED_VERSION);
    deployed("qits-system", "2026.1201.1");

    given()
        .header("Authorization", SuiteBearers.ciRun())
        .queryParam("provider", PROVIDER)
        .when()
        .get(URL)
        .then()
        .statusCode(200)
        .body("pacts", hasSize(1))
        .body("pacts[0].consumerRepository", equalTo(PINNED_CONSUMER))
        .body("pacts[0].artifactId", equalTo(PINNED_CONSUMER + "-pacts-" + PROVIDER))
        .body("pacts[0].pactVersion", equalTo("2026.1201.100"))
        .body("pacts[0].deployedVersions", contains(PINNED_VERSION));
  }

  /**
   * A pin of a contract — here the consumer's own pact package, released under {@code contracts:}
   * beside an image at the same version — carries nothing (qits-2807's rule), so no version serves.
   */
  @Test
  void aPinOfAContractCarriesNoVersion() {
    // Both pact rows under `contracts:`, as a release announces them: the newest row per name
    // decides the section the carrier lookup reads.
    pactOf(PINNED_CONSUMER, "2026.1201.100", "contracts");
    pactOf(PINNED_CONSUMER, PINNED_VERSION, "contracts");
    store.upsertArtifact(
        Ecosystem.DOCKER,
        "qits/qits-mirror-node",
        PINNED_VERSION,
        PINNED_CONSUMER,
        Instant.parse("2026-12-01T00:02:00Z"),
        new ReleaseOrigin(null, "artifacts", null));
    pin(PINNER, "eu.wohlben.qits:" + PINNED_CONSUMER + "-pacts-" + PROVIDER, PINNED_VERSION);
    deployed("qits-system", "2026.1201.1");

    given()
        .header("Authorization", SuiteBearers.ciRun())
        .queryParam("provider", PROVIDER)
        .when()
        .get(URL)
        .then()
        .statusCode(200)
        .body("pacts", empty());
  }

  /** A carrier whose release put no image in the registry at the pinned version adds nothing. */
  @Test
  void aPinWhoseReleaseHasNoImageAddsNothing() {
    pactOf(PINNED_CONSUMER, "2026.1201.100", null);
    carrierRelease(PINNED_VERSION, false);
    pin(PINNER, CARRIER, PINNED_VERSION);
    deployed("qits-system", "2026.1201.1");

    given()
        .header("Authorization", SuiteBearers.ciRun())
        .queryParam("provider", PROVIDER)
        .when()
        .get(URL)
        .then()
        .statusCode(200)
        .body("pacts", empty());
  }

  /**
   * qits-3748: the GC keeps what {@code GET /pins} names, and a pact jar is published only when it
   * changes — so the jar a served consumer version floors to is usually one no manifest names, and
   * it was deleted under a provider gate that verifies it. {@code /pins} now names it, as a maven
   * row of the consumer's, and asks qits-deployments once for the whole answer.
   */
  @Test
  void pinsKeepsThePactAServedConsumerVersionFloorsTo() {
    repository(PINNER);
    pactOf(PINNED_CONSUMER, "2026.1201.100", null);
    pactOf(PINNED_CONSUMER, "2026.1201.300", null);
    carrierRelease(PINNED_VERSION, true);
    pin(PINNER, CARRIER, PINNED_VERSION);
    deployed("qits-system", "2026.1201.1");
    String artifact = "eu.wohlben.qits:" + PINNED_CONSUMER + "-pacts-" + PROVIDER;

    List<Map<String, Object>> pins = pins();

    List<Map<String, Object>> pacts =
        pins.stream().filter(pin -> artifact.equals(pin.get("name"))).toList();
    org.junit.jupiter.api.Assertions.assertEquals(
        List.of(
            Map.of(
                "ecosystem", "maven",
                "name", artifact,
                "version", "2026.1201.100",
                "repository", PINNED_CONSUMER,
                "manifestPath", "refs/tags/" + PINNED_VERSION,
                "via",
                    "deployed pact of "
                        + PINNED_CONSUMER
                        + " "
                        + PINNED_VERSION
                        + " against "
                        + PROVIDER)),
        pacts);
    org.junit.jupiter.api.Assertions.assertEquals(
        1, peers.urls().stream().filter(url -> url.endsWith("/deployments/api/pins")).count());
  }

  /** A provider with no pact row adds nothing to {@code /pins}; neither does an unserved pact. */
  @Test
  void pinsNamesNoPactNothingServesOrNoProviderHas() {
    repository(PINNER);
    pin(PINNER, CARRIER, PINNED_VERSION);
    deployed("qits-system", "2026.1201.1");
    org.junit.jupiter.api.Assertions.assertTrue(
        pins().stream().noneMatch(pin -> String.valueOf(pin.get("name")).contains("-pacts-")));

    // A pact row, but no version of its consumer serves: still nothing.
    pact(CONSUMER, "2026.1030.312");
    org.junit.jupiter.api.Assertions.assertTrue(
        pins().stream().noneMatch(pin -> String.valueOf(pin.get("name")).contains("-pacts-")));
  }

  /** Every row of {@code GET /pins}. */
  private List<Map<String, Object>> pins() {
    return given()
        .header("Authorization", SuiteBearers.platform())
        .when()
        .get("/maintenance/api/pins")
        .then()
        .statusCode(200)
        .extract()
        .jsonPath()
        .getList("pins");
  }

  @Test
  void aMissingOrBlankProviderIsABadRequest() {
    given().header("Authorization", SuiteBearers.ciRun()).when().get(URL).then().statusCode(400);
    given()
        .header("Authorization", SuiteBearers.ciRun())
        .queryParam("provider", "  ")
        .when()
        .get(URL)
        .then()
        .statusCode(400);
  }

  @Test
  void aDeployerThatCannotAnswerIsARefusal() {
    pact(CONSUMER, "2026.1028.235307");
    peers.answer(
        PeerTarget.DEPLOYMENTS,
        "/deployments/api/pins",
        FakePeers.Scripted.unreachable("connection refused"));

    given()
        .header("Authorization", SuiteBearers.ciRun())
        .queryParam("provider", PROVIDER)
        .when()
        .get(URL)
        .then()
        .statusCode(503)
        .body("message", containsString("deployed versions could not be read"));
  }

  /** A CI step's token carries {@code qits:ci-run} and nothing else; a reader is still refused. */
  @Test
  void aCiRunReadsItAndAReaderDoesNot() {
    given()
        .header("Authorization", SuiteBearers.bearer("tok-ci-run", "qits:ci-run"))
        .queryParam("provider", PROVIDER)
        .when()
        .get(URL)
        .then()
        .statusCode(not(anyOf(is(401), is(403))));
    given()
        .header("Authorization", SuiteBearers.bearer("someone", "qits:reader"))
        .queryParam("provider", PROVIDER)
        .when()
        .get(URL)
        .then()
        .statusCode(403);
  }

  /** Retired consumers (ARCHIVED, ABSENT, UNDECLARED) are excluded from deployed pacts (qits-3743). */
  @Test
  void retiredConsumersAreExcluded() {
    pact(CONSUMER, "2026.1030.312");
    deployed(APPLICATION, "2026.1030.900");
    for (String status : new String[] {"ARCHIVED", "ABSENT", "UNDECLARED"}) {
      QuarkusTransaction.requiringNew()
          .run(
              () -> {
                MtRepository row = MtRepository.findById(CONSUMER);
                if (row == null) {
                  row = new MtRepository();
                  row.name = CONSUMER;
                  row.project = "qits";
                  row.status = status;
                  row.persist();
                } else {
                  row.status = status;
                }
              });
      given()
          .header("Authorization", SuiteBearers.ciRun())
          .queryParam("provider", PROVIDER)
          .when()
          .get(URL)
          .then()
          .statusCode(200)
          .body("pacts", empty());
    }
  }

  private void repository(String name) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              MtRepository row = new MtRepository();
              row.name = name;
              row.project = "qits";
              row.status = "OK";
              row.persist();
            });
  }

  /** How many times the git host was asked for this path. */
  private long readsOf(String path) {
    return peers.urls().stream().filter(url -> url.endsWith(path)).count();
  }

  private static String blob(String repository, String version) {
    return "/git/qits/" + repository + "/blob/refs%2Ftags%2F" + version + "/.config/qits/release.yml";
  }

  private void releaseYml(String repository, String version, String... providers) {
    StringBuilder yml = new StringBuilder("contracts:\n  application: x\n  pacts:\n");
    for (String provider : providers) {
      yml.append("    ").append(provider).append(": { packages: [maven] }\n");
    }
    peers.answer(PeerTarget.GITHOST, blob(repository, version), FakePeers.Scripted.ok(yml.toString()));
  }

  private void pact(String consumer, String version) {
    store.upsertArtifact(
        Ecosystem.MAVEN,
        "eu.wohlben.qits:" + consumer + "-pacts-" + PROVIDER,
        version,
        consumer,
        Instant.parse("2026-10-30T00:00:00Z"));
  }

  /** A pact of {@code consumer}'s against the provider, under the given release.yml section. */
  private void pactOf(String consumer, String version, String section) {
    store.upsertArtifact(
        Ecosystem.MAVEN,
        "eu.wohlben.qits:" + consumer + "-pacts-" + PROVIDER,
        version,
        consumer,
        Instant.parse("2026-12-01T00:00:00Z"),
        new ReleaseOrigin(null, section, null));
  }

  /** The pinned consumer's release as the frame left it: the carrier jar, and the image or not. */
  private void carrierRelease(String version, boolean withImage) {
    Instant at = Instant.parse("2026-12-01T00:02:00Z");
    store.upsertArtifact(
        Ecosystem.MAVEN,
        CARRIER,
        version,
        PINNED_CONSUMER,
        at,
        new ReleaseOrigin(null, "artifacts", null));
    if (withImage) {
      store.upsertArtifact(
          Ecosystem.DOCKER,
          "qits/qits-mirror-node",
          version,
          PINNED_CONSUMER,
          at,
          new ReleaseOrigin(null, "artifacts", null));
    }
  }

  /** An INTERNAL maven pin on {@code repository}'s main, as a scan stores it. */
  private void pin(String repository, String name, String version) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              MtPin row = new MtPin();
              row.id = UUID.randomUUID();
              row.repository = repository;
              row.manifestPath = "pom.xml";
              row.ecosystem = Ecosystem.MAVEN.wireName();
              row.name = name;
              row.version = version;
              row.kind = "INTERNAL";
              row.location = "dependency:" + name;
              row.persist();
            });
  }

  private void deployed(String application, String... versions) {
    String shas =
        Arrays.stream(versions).map(v -> "\"" + v + "\"").collect(Collectors.joining(","));
    peers.answer(
        PeerTarget.DEPLOYMENTS,
        "/deployments/api/pins",
        FakePeers.Scripted.ok(
            "{\"pins\":[{\"applicationName\":\"" + application + "\",\"shas\":[" + shas + "]}]}"));
  }
}

package eu.wohlben.qits.maintenance.contracts;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.bootstrap.graph.Ecosystem;
import eu.wohlben.qits.maintenance.bump.changelog.ChangelogClient;
import eu.wohlben.qits.maintenance.control.PactJars;
import eu.wohlben.qits.maintenance.error.SbomCheckFailedException;
import eu.wohlben.qits.maintenance.latest.LatestLookup;
import eu.wohlben.qits.maintenance.model.PinKind;
import eu.wohlben.qits.maintenance.sbom.CycloneDxParser;
import eu.wohlben.qits.maintenance.sbom.ParsedSbom;
import eu.wohlben.qits.maintenance.sbom.SbomClient;
import eu.wohlben.qits.pact.consumer.GoldenInteraction;
import eu.wohlben.qits.pact.consumer.GoldenMasters;
import eu.wohlben.qits.pact.consumer.Trigger;
import java.util.List;
import java.util.Optional;

/**
 * <b>What qits-maintenance asks qits-artifacts, and why</b> (ticket qits-1149): an artifact's SBOM
 * ({@link SbomClient}), a repository's published changelogs ({@link ChangelogClient}), and what the
 * hosted registries hold — the latest version of an internal pin ({@code LatestResolver}) and every
 * version of a released artifact ({@code ArtifactPresence}).
 *
 * <p><b>The registry reads</b> bind qits-artifacts' recordings of its maven, npm and OCI mounts,
 * each read in a state that holds the name and one that does not: a 404 (or, for OCI, an empty
 * {@code tags}) is what {@code ArtifactPresence} counts as collected. {@code maven-metadata.xml} is
 * XML: its 200 rows bind the status and the recorded {@code Content-Type} only, since the recorder
 * and the consumer helper carry JSON bodies alone — binding the {@code <versions>} the client reads
 * waits on XML support.
 */
final class ArtifactsContract {

  static final GoldenMasters ARTIFACTS = GoldenMasters.of("qits-artifacts-goservice", "qits-artifacts");

  static final String AN_SBOM_PUBLISHED = "an sbom published for the coordinate";
  static final String NO_SBOM_PUBLISHED = "no sbom published for the coordinate";

  /**
   * A go module's CycloneDX document (cyclonedx-gomod), recorded under the name its release declared
   * — {@code contract-module}, below the platform prefix (qits-3302).
   */
  static final String A_GO_MODULE_WITH_AN_SBOM = "a go module with an sbom";

  /**
   * The platform's Go module prefix as the contract's SBOM client is configured with it: the one the
   * recorded document's purls carry. A go row holds the full module path; the client drops this.
   */
  static final String GO_MODULE_PREFIX = "qits.wohlben.eu";
  static final String A_REPOSITORY_WITH_PUBLISHED_CHANGELOGS =
      "a repository with published changelogs";
  static final String A_REPOSITORY_WITH_NO_CHANGELOG = "a repository with no changelog";
  static final String A_DAEMON_WITH_TWO_VERSIONS = "a daemon with two versions";
  static final String A_MAVEN_ARTIFACT_PUBLISHED = "a maven artifact published at a version";
  static final String NO_MAVEN_ARTIFACT_PUBLISHED = "no maven artifact published at the version";
  static final String A_MAVEN_JAR_PUBLISHED = "a maven jar published at a version";
  static final String NO_MAVEN_JAR_PUBLISHED = "no maven jar published at the version";
  static final String AN_NPM_PACKAGE_PUBLISHED = "an npm package published at a version";
  static final String NO_NPM_PACKAGE = "no npm package with the given name";
  static final String AN_IMAGE_PUSHED = "an image pushed under a tag";
  static final String NO_IMAGE = "no image with the given name";

  /**
   * qits-artifacts' hosted GOPROXY (qits-3108, not recorded yet): the rows wait for the provider to
   * record these states, and until then only the call guard runs them. The {@code @v/list} body is
   * plain text, one version per line, so nothing in it is bound.
   */
  static final String A_GO_MODULE_PUBLISHED = "a go module published at a version";

  static final String NO_GO_MODULE = "no go module with the given path";

  private static final Trigger SCAN = Trigger.schedule("ScanService.run");
  private static final Trigger PROBE = Trigger.schedule("SbomCheckService.probe");
  private static final Trigger PACT_READ = Trigger.operation("listDeployedPactInteractions");

  /** The operations qits-artifacts' registry mounts would be recorded under. */
  static final String GET_MAVEN_METADATA = "getMavenMetadata";

  static final String GET_MAVEN_FILE = "getMavenFile";

  /** One file of a docs bundle — a changelog's {@code CHANGELOG.md}. */
  static final String GET_DOCS_FILE = "getDocsFile";

  static final String GET_NPM_PACKUMENT = "getNpmPackument";
  static final String LIST_IMAGE_TAGS = "listImageTags";
  static final String LIST_GO_MODULE_VERSIONS = "listGoModuleVersions";

  /** What the maven reader makes of a 200 that carries no document (the body is not bound). */
  static final String METADATA_WITHOUT_A_DOCUMENT = "the metadata document did not parse";

  /** A maven name the clients will address: a groupId:artifactId. */
  static final String MAVEN_NAME = "eu.wohlben.qits:contract-artifact";

  /** {@code SbomIngestService}: the graph an SBOM is parsed into. */
  static final List<String> SBOM =
      List.of(
          "metadata.component.bom-ref",
          "components[].bom-ref",
          "components[].purl",
          "components[].name",
          "components[].version",
          "dependencies[].ref",
          "dependencies[].dependsOn[]");

  static final List<PeerRow> ROWS =
      List.of(
          new PeerRow(
              GoldenInteraction.of(Trigger.event("SoftwareRelease"), AN_SBOM_PUBLISHED, "getSbom")
                  .consumes(SBOM)
                  .anyLength("components", "dependencies", "dependencies[].dependsOn"),
              (peers, p) -> {
                SbomClient.SbomAnswer answer =
                    peers.sboms().fetch(p.get("packageType"), p.get("packageName"), p.get("version"));
                assertEquals(SbomClient.Outcome.FOUND, answer.outcome(), answer.reason());
              }),
          // A go row holds the module path (qits-3180); qits-artifacts keys the document by the
          // declared name, so the client drops the platform prefix before it asks (qits-3216).
          // The row hands it the full path and the mock answers only the bare-name path.
          new PeerRow(
              GoldenInteraction.of(
                      Trigger.event("SoftwareRelease"), A_GO_MODULE_WITH_AN_SBOM, "getSbom")
                  .consumes(SBOM)
                  .anyLength("components", "dependencies", "dependencies[].dependsOn"),
              (peers, p) -> {
                String declared = p.get("packageName", "contract-module");
                String version = p.get("version", "2100.101.10101");
                SbomClient.SbomAnswer answer =
                    peers.sboms().fetch("go", GO_MODULE_PREFIX + "/" + declared, version);
                assertEquals(SbomClient.Outcome.FOUND, answer.outcome(), answer.reason());
                assertTrue(
                    answer.url().endsWith("/artifacts/sboms/go/" + declared + "/-/" + version),
                    answer.url());
                ParsedSbom sbom = CycloneDxParser.parse(answer.document());
                assertEquals(List.of(), sbom.problems());
                assertEquals(
                    "pkg:golang/" + GO_MODULE_PREFIX + "/contract-module@v0.21000101.10101?type=module",
                    sbom.rootRef());
                // The arrays are bound at any length, so the mock answers each with its first
                // recorded element: the golib the module itself depends on.
                assertFalse(sbom.components().isEmpty());
                ParsedSbom.Component golib = sbom.components().get(0);
                assertEquals(Ecosystem.GO, golib.ecosystem());
                assertEquals(GO_MODULE_PREFIX + "/contract-golib", golib.name());
                assertEquals("v0.21000101.10000", golib.version());
                assertTrue(golib.direct(), "the module's own dependsOn names it");
              }),
          new PeerRow(
              GoldenInteraction.of(Trigger.event("SoftwareRelease"), NO_SBOM_PUBLISHED, "getSbom"),
              (peers, p) ->
                  assertEquals(
                      SbomClient.Outcome.MISSING,
                      peers
                          .sboms()
                          .fetch(p.get("packageType"), p.get("packageName"), p.get("version"))
                          .outcome())),
          new PeerRow(
              GoldenInteraction.of(
                      Trigger.schedule("BumpDispatcher.tick"),
                      A_REPOSITORY_WITH_PUBLISHED_CHANGELOGS,
                      "listDocsVersions")
                  .consumes("versions[].version")
                  .anyLength("versions"),
              (peers, p) -> {
                ChangelogClient.Result result = peers.changelogs().versions(p.get("repository"));
                assertEquals(ChangelogClient.Outcome.PUBLISHED, result.outcome(), result.reason());
                assertFalse(result.versions().isEmpty());
              }),
          new PeerRow(
              GoldenInteraction.of(
                  Trigger.schedule("BumpDispatcher.tick"),
                  A_REPOSITORY_WITH_NO_CHANGELOG,
                  "listDocsVersions"),
              (peers, p) ->
                  assertEquals(
                      ChangelogClient.Outcome.NONE,
                      peers.changelogs().versions(p.get("repository")).outcome())),
          // One version's CHANGELOG.md, read for the tickets its last line names (qits-2994).
          // Markdown, so — as for maven-metadata.xml below — the 200 is bound by its status alone
          // and the mock answers it without the document: the row asserts the client took the 200
          // and found no tickets line in it, which it records as "not read". A 404 is the same.
          new PeerRow(
              GoldenInteraction.of(
                  Trigger.schedule("BumpDispatcher.tick"),
                  A_REPOSITORY_WITH_PUBLISHED_CHANGELOGS,
                  GET_DOCS_FILE),
              (peers, p) ->
                  assertEquals(
                      Optional.empty(),
                      peers
                          .changelogs()
                          .associatedTickets(p.get("repository"), p.get("version", "2100.1.0")))),
          new PeerRow(
              GoldenInteraction.of(
                  Trigger.schedule("BumpDispatcher.tick"),
                  A_REPOSITORY_WITH_NO_CHANGELOG,
                  GET_DOCS_FILE),
              (peers, p) ->
                  assertEquals(
                      Optional.empty(),
                      peers
                          .changelogs()
                          .associatedTickets(p.get("repository"), p.get("version", "2100.1.0")))),
          new PeerRow(
              GoldenInteraction.of(
                      Trigger.schedule("SbomCheckService.probe"),
                      A_DAEMON_WITH_TWO_VERSIONS,
                      "listDaemonVersions")
                  .consumes("versions[].version")
                  .anyLength("versions"),
              (peers, p) ->
                  assertFalse(
                      peers.presence().versions(Ecosystem.DAEMON_WIRE_NAME, p.get("daemon")).isEmpty())),
          // --- the hosted registries ------------------------------------------------------
          // maven-metadata.xml: the status and the recorded Content-Type are bound; the
          // <versions> the client reads are not, since the recorder and qits-pact-consumer carry
          // JSON bodies only. So the mock answers the 200 without the document, and the row
          // asserts the client took the 200 and found no document — never a failed request. When
          // XML bodies are supported these rows bind the versions and assert the lookup instead.
          new PeerRow(
              GoldenInteraction.of(SCAN, A_MAVEN_ARTIFACT_PUBLISHED, GET_MAVEN_METADATA)
                  .readsHeader("Content-Type"),
              (peers, p) ->
                  assertEquals(
                      METADATA_WITHOUT_A_DOCUMENT,
                      peers
                          .latest()
                          .resolve(Ecosystem.MAVEN, PinKind.INTERNAL, p.get("name", MAVEN_NAME))
                          .error())),
          new PeerRow(
              GoldenInteraction.of(PROBE, A_MAVEN_ARTIFACT_PUBLISHED, GET_MAVEN_METADATA)
                  .readsHeader("Content-Type"),
              (peers, p) -> {
                SbomCheckFailedException e =
                    assertThrows(
                        SbomCheckFailedException.class,
                        () -> peers.presence().versions("maven", p.get("name", MAVEN_NAME)));
                assertTrue(e.getMessage().contains("did not parse"), e.getMessage());
              }),
          new PeerRow(
              GoldenInteraction.of(SCAN, NO_MAVEN_ARTIFACT_PUBLISHED, GET_MAVEN_METADATA),
              (peers, p) ->
                  assertFalse(
                      peers.latest().resolve(Ecosystem.MAVEN, PinKind.INTERNAL, p.get("name", MAVEN_NAME)).ok())),
          new PeerRow(
              GoldenInteraction.of(PROBE, NO_MAVEN_ARTIFACT_PUBLISHED, GET_MAVEN_METADATA),
              (peers, p) -> assertTrue(peers.presence().versions("maven", p.get("name", MAVEN_NAME)).isEmpty())),
          // A consumer pact jar (qits-2702, GET /deployed-pacts/interactions). The jar is binary,
          // so the 200 is bound by its status alone and the mock answers it without the bytes:
          // the row asserts the client took the 200 and found no jar in it — never a failed
          // request — and that a 404 is MISSING.
          new PeerRow(
              GoldenInteraction.of(PACT_READ, A_MAVEN_JAR_PUBLISHED, GET_MAVEN_FILE),
              (peers, p) -> {
                PactJars.Result result =
                    peers
                        .pactJars()
                        .interactions(
                            p.get("groupPath", "eu/wohlben/qits").replace('/', '.'),
                            p.get("artifact"),
                            p.get("version", "2100.1.0"),
                            "contract-provider-service");
                assertEquals(PactJars.Outcome.FAILED, result.outcome(), result.reason());
                assertTrue(result.reason().startsWith("not a readable pact jar"), result.reason());
              }),
          new PeerRow(
              GoldenInteraction.of(PACT_READ, NO_MAVEN_JAR_PUBLISHED, GET_MAVEN_FILE),
              (peers, p) ->
                  assertEquals(
                      PactJars.Outcome.MISSING,
                      peers
                          .pactJars()
                          .interactions(
                              p.get("groupPath", "eu/wohlben/qits").replace('/', '.'),
                              p.get("artifact"),
                              p.get("version", "2100.1.0"),
                              "contract-provider-service")
                          .outcome())),
          new PeerRow(
              GoldenInteraction.of(SCAN, AN_NPM_PACKAGE_PUBLISHED, GET_NPM_PACKUMENT)
                  .consumes("versions", "dist-tags.latest"),
              (peers, p) -> {
                LatestLookup latest =
                    peers.latest().resolve(Ecosystem.NPM, PinKind.INTERNAL, p.get("package"));
                assertTrue(latest.ok(), latest.error());
                assertEquals(p.get("version"), latest.latest());
              }),
          new PeerRow(
              GoldenInteraction.of(PROBE, AN_NPM_PACKAGE_PUBLISHED, GET_NPM_PACKUMENT)
                  .consumes("versions"),
              (peers, p) ->
                  assertTrue(peers.presence().versions("npm", p.get("package")).contains(p.get("version")))),
          new PeerRow(
              GoldenInteraction.of(SCAN, NO_NPM_PACKAGE, GET_NPM_PACKUMENT),
              (peers, p) ->
                  assertFalse(peers.latest().resolve(Ecosystem.NPM, PinKind.INTERNAL, p.get("package")).ok())),
          new PeerRow(
              GoldenInteraction.of(PROBE, NO_NPM_PACKAGE, GET_NPM_PACKUMENT),
              (peers, p) -> assertTrue(peers.presence().versions("npm", p.get("package")).isEmpty())),
          new PeerRow(
              GoldenInteraction.of(SCAN, AN_IMAGE_PUSHED, LIST_IMAGE_TAGS)
                  .consumes("tags[]")
                  .anyLength("tags"),
              (peers, p) -> {
                LatestLookup latest =
                    peers.latest().resolve(Ecosystem.DOCKER, PinKind.INTERNAL, p.get("name"));
                assertTrue(latest.ok(), latest.error());
                assertEquals(p.get("tag"), latest.latest());
              }),
          new PeerRow(
              GoldenInteraction.of(PROBE, AN_IMAGE_PUSHED, LIST_IMAGE_TAGS)
                  .consumes("tags[]")
                  .anyLength("tags"),
              (peers, p) ->
                  assertTrue(peers.presence().versions("docker", p.get("name")).contains(p.get("tag")))),
          new PeerRow(
              GoldenInteraction.of(SCAN, NO_IMAGE, LIST_IMAGE_TAGS).consumes("tags"),
              (peers, p) ->
                  assertFalse(peers.latest().resolve(Ecosystem.DOCKER, PinKind.INTERNAL, p.get("name")).ok())),
          new PeerRow(
              GoldenInteraction.of(PROBE, NO_IMAGE, LIST_IMAGE_TAGS).consumes("tags"),
              (peers, p) -> assertTrue(peers.presence().versions("docker", p.get("name")).isEmpty())),
          // qits-artifacts records this answer as status and content type only, with no body
          // (qits-3108), so the mock answers 200 with an empty list. The row proves the path
          // and that a 200 is read as a list, not as a failed call: an empty list is still a
          // failed lookup. Reading versions out of the lines is LatestResolverTest's.
          new PeerRow(
              GoldenInteraction.of(SCAN, A_GO_MODULE_PUBLISHED, LIST_GO_MODULE_VERSIONS),
              (peers, p) -> {
                LatestLookup latest =
                    peers.latest().resolve(Ecosystem.GO, PinKind.INTERNAL, p.get("module", "qits.example.org/contract-module"));
                assertFalse(latest.ok());
                assertEquals("the module lists no versions", latest.error());
              }),
          new PeerRow(
              GoldenInteraction.of(SCAN, NO_GO_MODULE, LIST_GO_MODULE_VERSIONS),
              (peers, p) ->
                  assertFalse(peers.latest().resolve(Ecosystem.GO, PinKind.INTERNAL, p.get("module", "qits.example.org/contract-module")).ok())),
          // The SBOM check's presence probe of a go row (qits-3216): the same list, read as
          // "which versions are still held". The recorded 200 carries no body, so the mock's
          // empty list is an empty set rather than a failed run; a 404 is "collected".
          new PeerRow(
              GoldenInteraction.of(PROBE, A_GO_MODULE_PUBLISHED, LIST_GO_MODULE_VERSIONS),
              (peers, p) ->
                  assertTrue(
                      peers.presence().versions("go", p.get("module", "qits.example.org/contract-module")).isEmpty())),
          new PeerRow(
              GoldenInteraction.of(PROBE, NO_GO_MODULE, LIST_GO_MODULE_VERSIONS),
              (peers, p) ->
                  assertTrue(
                      peers.presence().versions("go", p.get("module", "qits.example.org/contract-module")).isEmpty())));

  static final PeerRow.Contract CONTRACT = new PeerRow.Contract(ARTIFACTS, ROWS);

  private ArtifactsContract() {}
}

package eu.wohlben.qits.maintenance.catalog;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.maintenance.model.RepositoryArchetype;
import com.sun.net.httpserver.HttpServer;
import eu.wohlben.qits.maintenance.peer.PeerTarget;
import eu.wohlben.qits.maintenance.peer.TestPeerClient;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * <b>Reading one row of somebody else's listing.</b>
 *
 * <p>Every field here belongs to the githost (qits-projects before qits-3387), and the whole subject of this class is what happens
 * when a field is missing, null, or a word this service has never heard of. A parser that treated
 * any of the three as an error would turn the next change over there into a scan that stops.
 *
 * <p>The row tests read {@code entry} directly: that decision is taken on one {@code JsonNode}. The
 * tests at the end drive {@link CatalogReader#read()} over HTTP against a stand-in githost.
 */
class CatalogReaderTest {

  private static final ObjectMapper JSON = new ObjectMapper();

  /** The archetype the wrapper repository itself answers — see {@link RepositoryArchetype#PROJECT}. */
  @Test
  void anArchetypeIsReadVerbatimFromTheRow() {
    CatalogEntry entry =
        parse(
            "{\"id\":\"r1\",\"projectId\":\"qits\",\"name\":\"qits-ci-service\","
                + "\"mainBranch\":\"main\",\"archetype\":\"SERVICE\"}");
    assertEquals("SERVICE", entry.archetype());
    assertEquals("r1", entry.catalogId());
    assertEquals("main", entry.mainBranch());
    assertEquals(
        Optional.of(RepositoryArchetype.SERVICE), RepositoryArchetype.of(entry.archetype()));
  }

  /**
   * <b>Absent and null are the same fact and neither is a skip.</b> The key is nullable over there
   * and an older answer carries none at all; a repository nobody classified still pins things, and
   * dropping it here would take it out of the inventory over a label.
   */
  @Test
  void aRowWithNoArchetypeIsStillARowAndIsCarriedWithANullOne() {
    CatalogEntry absent =
        parse("{\"id\":\"r1\",\"projectId\":\"qits\",\"name\":\"qits-ci-service\"}");
    assertNull(absent.archetype(), "an absent key is null, not a failure");
    assertEquals("qits-ci-service", absent.name(), "and the row is kept");

    CatalogEntry explicitNull =
        parse(
            "{\"id\":\"r1\",\"projectId\":\"qits\",\"name\":\"qits-ci-service\","
                + "\"archetype\":null}");
    assertNull(explicitNull.archetype());
    assertEquals("qits-ci-service", explicitNull.name());

    assertTrue(RepositoryArchetype.of(null).isEmpty());
  }

  /**
   * <b>AND AN UNKNOWN SPELLING IS CARRIED TOO.</b> The vocabulary is qits-projects' and it grows
   * without asking this service: a value added over there must cost a repository whatever a reader
   * of the archetype would have done with it — decided on {@code RepositoryArchetype.of} answering
   * empty — and never its inventory row. So the string survives the read intact.
   */
  @Test
  void anArchetypeThisServiceHasNeverHeardOfIsCarriedRatherThanDropped() {
    CatalogEntry entry =
        parse(
            "{\"id\":\"r1\",\"projectId\":\"qits\",\"name\":\"qits-ci-service\","
                + "\"archetype\":\"QUANTUM_MESH\"}");
    assertEquals("QUANTUM_MESH", entry.archetype(), "stored what arrived, verbatim");
    assertEquals("qits-ci-service", entry.name(), "and the row is addressable as ever");
    assertTrue(
        RepositoryArchetype.of(entry.archetype()).isEmpty(),
        "the parse is where the word is judged, and it judges by answering nothing");
  }

  /**
   * The three foreign values that name something other than a deployable. {@code PROJECT} is the
   * one this service acts on — the downstream closure excludes the wrapper by it — and all three
   * are read like any other word.
   */
  @Test
  void theArchetypesThatNameNoDeployableAreReadLikeAnyOther() {
    for (String spelling : new String[] {"PROJECT", "FORK", "SERVICE_TEMPLATE"}) {
      CatalogEntry entry =
          parse(
              "{\"id\":\"r1\",\"projectId\":\"qits\",\"name\":\"qits-qits\",\"archetype\":\""
                  + spelling
                  + "\"}");
      assertEquals(spelling, entry.archetype());
      assertEquals(
          spelling,
          RepositoryArchetype.of(entry.archetype()).orElseThrow().wireName(),
          "this service knows the word; whether it can be placed is not decided here");
    }
  }

  /**
   * <b>{@code APP} is a word this service knows.</b> qits-projects derives it from the {@code -app}
   * role suffix for a server-rendered application, and it is transcribed here for the same reason
   * every other value is: an archetype {@code RepositoryArchetype.of} cannot place costs a
   * repository its place on a train, so the first {@code -app} repository would drop out of the bump
   * train silently. The assertion is that it does not answer empty — the failure mode the unknown
   * spelling above documents.
   */
  @Test
  void theServerRenderedApplicationArchetypeIsRecognised() {
    CatalogEntry entry =
        parse(
            "{\"id\":\"r1\",\"projectId\":\"qits\",\"name\":\"qits-shop-app\","
                + "\"archetype\":\"APP\"}");
    assertEquals("APP", entry.archetype());
    assertEquals(
        Optional.of(RepositoryArchetype.APP), RepositoryArchetype.of(entry.archetype()));
    assertEquals("APP", RepositoryArchetype.APP.wireName());
  }

  /**
   * <b>Only an explicit {@code false} undeclares a row</b> (qits-1695). It is a repository its
   * project no longer carries, and it is still READ — a full scan marks it rather than forgetting
   * it, which is the difference between UNDECLARED and ABSENT.
   */
  @Test
  void aRowDeclaredFalseIsReadAsUndeclared() {
    CatalogEntry entry =
        parse(
            "{\"id\":\"r1\",\"projectId\":\"qits\",\"name\":\"qits-ci-runner-daemon\","
                + "\"declared\":false}");
    assertFalse(entry.declared());
    assertEquals("qits-ci-runner-daemon", entry.name(), "and the row is kept");
    assertTrue(
        parse("{\"projectId\":\"qits\",\"name\":\"qits-ci-service\",\"declared\":true}")
            .declared());
  }

  /** Optional {@code archived} boolean defaults to false when absent or non-boolean (qits-3743). */
  @Test
  void archivedIsOptionalAndDefaultsToFalse() {
    assertTrue(
        parse(
                "{\"id\":\"r1\",\"projectId\":\"qits\",\"name\":\"archived-old\","
                    + "\"declared\":false,\"archived\":true}")
            .archived());
    assertFalse(
        parse(
                "{\"id\":\"r1\",\"projectId\":\"qits\",\"name\":\"live\","
                    + "\"declared\":true,\"archived\":false}")
            .archived());
    assertFalse(
        parse("{\"id\":\"r1\",\"projectId\":\"qits\",\"name\":\"legacy\",\"declared\":true}")
            .archived());
    assertFalse(
        parse(
                "{\"id\":\"r1\",\"projectId\":\"qits\",\"name\":\"null-archived\","
                    + "\"declared\":true,\"archived\":null}")
            .archived());
  }

  // --- the whole read, over HTTP, against a stand-in githost (qits-3387) --------------------------

  /** The listing is asked of the githost, with the bearer, and every addressable row is kept. */
  @Test
  void theCatalogIsReadFromTheGithostWithTheBearer() throws Exception {
    try (Stand githost = Stand.answering(200, LISTING)) {
      CatalogReader.Result read = githost.reader().read();
      assertTrue(read.ok(), read.error());
      assertEquals(List.of(PeerTarget.GITHOST), githost.peers.asked);
      assertEquals("/githost/api/repository-records", githost.path);
      assertEquals("Bearer a-contract-test-bearer", githost.authorization);
      assertEquals(2, read.entries().size(), "the nameless row is skipped: " + read.entries());
      CatalogEntry first = read.entries().get(0);
      assertEquals(
          new CatalogEntry("qits", "qits-ci-service", "trunk", "r1", "SERVICE", true), first);
      CatalogEntry second = read.entries().get(1);
      assertEquals("main", second.mainBranch(), "a missing main branch reads as main");
      assertFalse(second.declared());
    }
  }

  /** An empty listing is a read that succeeded: the scan decides what an empty catalog means. */
  @Test
  void anEmptyListingIsAnEmptyCatalogAndNoFailure() throws Exception {
    try (Stand githost = Stand.answering(200, "{\"repositories\":[]}")) {
      CatalogReader.Result read = githost.reader().read();
      assertTrue(read.ok(), read.error());
      assertTrue(read.entries().isEmpty());
    }
  }

  /** A githost that is down is a failed read, never an exception and never an empty catalog. */
  @Test
  void aGithostThatIsDownIsAFailedRead() throws Exception {
    Stand githost = Stand.answering(200, LISTING);
    githost.close();
    CatalogReader.Result read = githost.reader().read();
    assertFalse(read.ok());
    assertTrue(read.entries().isEmpty());
    assertTrue(read.error().startsWith("the catalog could not be read"), read.error());
  }

  /** An error status, a refusal or a 404 alike, is a failed read. */
  @Test
  void anErrorStatusIsAFailedRead() throws Exception {
    for (int status : new int[] {404, 403, 503}) {
      try (Stand githost = Stand.answering(status, "{\"error\":\"no\"}")) {
        CatalogReader.Result read = githost.reader().read();
        assertFalse(read.ok(), "status " + status);
        assertTrue(read.entries().isEmpty());
        assertTrue(read.error().startsWith("the catalog could not be read"), read.error());
      }
    }
  }

  /** A body with no repositories array is a failed read. */
  @Test
  void anAnswerWithNoRepositoriesArrayIsAFailedRead() throws Exception {
    for (String body : new String[] {"{}", "{\"repositories\":{}}", "[]", "not json"}) {
      try (Stand githost = Stand.answering(200, body)) {
        CatalogReader.Result read = githost.reader().read();
        assertFalse(read.ok(), body);
        assertTrue(read.entries().isEmpty());
      }
    }
  }

  /**
   * <b>A row without a boolean {@code declared} makes the whole answer malformed</b> (qits-3387).
   * Reading it as true would make this service bump repositories their project no longer
   * declares, so nothing is read from such an answer — not even its well-formed rows.
   */
  @Test
  void aRowWithoutABooleanDeclaredFailsTheWholeRead() throws Exception {
    for (String declared : new String[] {"", ",\"declared\":null", ",\"declared\":\"true\""}) {
      String body =
          "{\"repositories\":["
              + "{\"id\":\"r1\",\"projectId\":\"qits\",\"name\":\"qits-ci-service\",\"declared\":true},"
              + "{\"id\":\"r2\",\"projectId\":\"qits\",\"name\":\"qits-ci-daemon\"" + declared + "}]}";
      try (Stand githost = Stand.answering(200, body)) {
        CatalogReader.Result read = githost.reader().read();
        assertFalse(read.ok(), "declared " + declared);
        assertTrue(read.entries().isEmpty(), "nothing is scanned from a malformed answer");
        assertTrue(read.error().contains("without a boolean declared (id r2)"), read.error());
      }
    }
  }

  /** The nameless row is checked too: a malformed answer is malformed whichever row shows it. */
  @Test
  void aNamelessRowWithoutDeclaredFailsTheReadToo() throws Exception {
    try (Stand githost =
        Stand.answering(200, "{\"repositories\":[{\"projectId\":\"qits\",\"name\":null}]}")) {
      CatalogReader.Result read = githost.reader().read();
      assertFalse(read.ok());
      assertTrue(read.error().contains("(id none)"), read.error());
    }
  }

  private static final String LISTING =
      "{\"repositories\":["
          + "{\"id\":\"r1\",\"projectId\":\"qits\",\"name\":\"qits-ci-service\","
          + "\"mainBranch\":\"trunk\",\"archetype\":\"SERVICE\",\"declared\":true},"
          + "{\"id\":\"r2\",\"projectId\":\"qits\",\"name\":\"qits-old-daemon\","
          + "\"mainBranch\":null,\"declared\":false},"
          + "{\"id\":\"r3\",\"projectId\":\"qits\",\"name\":null,\"declared\":true}]}";

  /** A one-route githost on a loopback port: it answers every request the same and keeps the last. */
  private static final class Stand implements AutoCloseable {
    final HttpServer server;
    final TestPeerClient peers;
    volatile String path;
    volatile String authorization;

    private Stand(HttpServer server) {
      this.server = server;
      this.peers = new TestPeerClient("http://127.0.0.1:" + server.getAddress().getPort());
    }

    static Stand answering(int status, String body) throws IOException {
      HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
      Stand stand = new Stand(server);
      server.createContext(
          "/",
          exchange -> {
            stand.path = exchange.getRequestURI().getPath();
            stand.authorization = exchange.getRequestHeaders().getFirst("Authorization");
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (var out = exchange.getResponseBody()) {
              out.write(bytes);
            }
          });
      server.start();
      return stand;
    }

    CatalogReader reader() {
      CatalogReader reader = new CatalogReader();
      reader.peers = peers;
      return reader;
    }

    @Override
    public void close() {
      server.stop(0);
    }
  }

  /** A row with no addressable name is still skipped, archetype or no archetype. */
  @Test
  void aRowWithNoNameIsSkippedEvenWhenItCarriesAnArchetype() {
    assertTrue(
        CatalogReader.entry(
                node("{\"id\":\"r1\",\"projectId\":\"qits\",\"name\":null,\"archetype\":\"SERVICE\"}"))
            .isEmpty());
  }

  private static CatalogEntry parse(String json) {
    return CatalogReader.entry(node(json)).orElseThrow();
  }

  private static JsonNode node(String json) {
    try {
      return JSON.readTree(json);
    } catch (Exception e) {
      throw new AssertionError(e);
    }
  }
}

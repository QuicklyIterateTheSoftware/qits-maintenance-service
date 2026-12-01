package eu.wohlben.qits.maintenance.bump.changelog;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.sun.net.httpserver.HttpServer;
import eu.wohlben.qits.maintenance.peer.TestPeerClient;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * What {@link ChangelogClient} reads off the docs store for provenance (qits-2994): the release
 * request of each listed version, and the tickets line of one version's {@code CHANGELOG.md}.
 *
 * <p>A real HTTP server and a real client through {@link TestPeerClient}, as in {@link
 * ChangelogRangesTest}: the document's path is the production one, so a drifted segment fails here.
 */
class ChangelogClientTest {

  private static final String REPO = "qits-platform-access-monorepo";

  private HttpServer server;

  /** Raw path → (status, body). Unscripted is 404. */
  private final Map<String, Object[]> answers = new ConcurrentHashMap<>();

  private ChangelogClient client;

  @BeforeEach
  void start() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          Object[] scripted = answers.get(exchange.getRequestURI().getRawPath());
          int status = scripted == null ? 404 : (Integer) scripted[0];
          byte[] body =
              (scripted == null ? "" : (String) scripted[1]).getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
          if (body.length > 0) {
            try (OutputStream out = exchange.getResponseBody()) {
              out.write(body);
            }
          }
          exchange.close();
        });
    server.start();
    client = new ChangelogClient();
    client.peers = new TestPeerClient("http://127.0.0.1:" + server.getAddress().getPort());
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private void document(String version, int status, String body) {
    answers.put(
        "/artifacts/docs/docs/@changelog/" + REPO + "/-/" + version + "/CHANGELOG.md",
        new Object[] {status, body});
  }

  /** The listing's metadata names the request of each version; a version without one is absent. */
  @Test
  void theListingKeepsTheReleaseRequestOfEachVersion() {
    answers.put(
        "/artifacts/docs/docs/@changelog/" + REPO,
        new Object[] {
          200,
          "{\"name\":\"@changelog/" + REPO + "\",\"versions\":["
              + "{\"version\":\"2026.1128.82456\",\"metadata\":{\"git.repository.name\":\"" + REPO
              + "\",\"release.request.qualified-id\":\"" + REPO + "-rr-269\"}},"
              + "{\"version\":\"2026.1130.173024\",\"metadata\":{}},"
              + "{\"version\":\"2026.1129.214127\"}]}"
        });

    ChangelogClient.Result result = client.versions(REPO);

    assertEquals(ChangelogClient.Outcome.PUBLISHED, result.outcome());
    assertEquals(
        List.of("2026.1128.82456", "2026.1130.173024", "2026.1129.214127"), result.versions());
    assertEquals(Map.of("2026.1128.82456", REPO + "-rr-269"), result.releaseRequests());
  }

  /** The last line names the tickets, in its order — the line the CLI writes and reads back. */
  @Test
  void theTicketsAreTheLastLineOfTheChangelog() {
    document(
        "2026.1130.173024",
        200,
        "# qits-platform-access-monorepo 2026.1130.173024\n\n- feat(qits-2844): a thing\n\n"
            + "associated tickets: `qits-1945` `qits-2806` `qits-2844`\n\n");

    assertEquals(
        Optional.of(List.of("qits-1945", "qits-2806", "qits-2844")),
        client.associatedTickets(REPO, "2026.1130.173024"));
  }

  /** A bare line is a release that resolved no ticket: read, and empty. */
  @Test
  void aBareLineIsReadAsNoTickets() {
    document("2026.1130.173024", 200, "# notes\r\n\r\nassociated tickets:\r\n");

    assertEquals(Optional.of(List.of()), client.associatedTickets(REPO, "2026.1130.173024"));
  }

  /** A document that does not end in the line, or cannot be read at all, is not known. */
  @Test
  void aDocumentWithoutTheLineOrUnreadableIsNotKnown() {
    document("2026.1.1", 200, "associated tickets: `qits-1`\n\nsomething after it\n");
    document("2026.1.2", 200, "associated tickets: `qits-1`,`qits-2`\n");
    document("2026.1.3", 503, "busy");
    document("2026.1.4", 200, "");

    assertEquals(Optional.empty(), client.associatedTickets(REPO, "2026.1.1"));
    assertEquals(Optional.empty(), client.associatedTickets(REPO, "2026.1.2"));
    assertEquals(Optional.empty(), client.associatedTickets(REPO, "2026.1.3"));
    assertEquals(Optional.empty(), client.associatedTickets(REPO, "2026.1.4"));
    assertEquals(Optional.empty(), client.associatedTickets(REPO, "2026.1.5"), "404");
  }
}

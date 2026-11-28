package eu.wohlben.qits.maintenance.peer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import eu.wohlben.qits.http.QitsHttpClients;
import io.opentelemetry.api.OpenTelemetry;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * <b>A {@code 421} is answered by a fresh connection, not by the same one again</b> (qits-2793).
 * On 2026-11-28 a green golden-recordings run's head was read every fifteen seconds for 75 minutes
 * over one pooled HTTP/2 connection to the public edge, which answered every read 421 after
 * qits-githost went private (qits-2743) and never closed the connection; only a restart opened a
 * new one.
 *
 * <p>The stand-in is the edge's own behaviour: the <b>first connection</b> it sees — keyed by the
 * client's source port, kept alive by the JDK client — answers 421 for as long as it lives, and any
 * other connection answers 200. Without a fresh connection the second attempt rides the same socket
 * and is misdirected again. No CDI: the fields are set directly.
 */
class MisdirectedConnectionTest {

  private HttpServer server;

  private PeerClient peers;

  /** The source port of the misdirected connection; set by the first request that arrives. */
  private final AtomicReference<Integer> misdirected = new AtomicReference<>();

  /** When set, every connection is misdirected: the route is wrong whichever socket asks. */
  private final AtomicBoolean everyConnection = new AtomicBoolean();

  private final AtomicInteger requests = new AtomicInteger();
  private final AtomicInteger answered421 = new AtomicInteger();
  private final Set<Integer> connections = ConcurrentHashMap.newKeySet();

  @AfterEach
  void tearDown() {
    if (peers != null) {
      peers.close();
    }
    if (server != null) {
      server.stop(0);
    }
  }

  private String startServer() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          exchange.getRequestBody().readAllBytes();
          requests.incrementAndGet();
          int port = exchange.getRemoteAddress().getPort();
          connections.add(port);
          misdirected.compareAndSet(null, port);
          boolean wrongRoute = everyConnection.get() || misdirected.get() == port;
          if (wrongRoute) {
            answered421.incrementAndGet();
          }
          byte[] bytes =
              (wrongRoute ? "{\"error\":\"misdirected\"}" : "{\"entries\":[]}")
                  .getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(wrongRoute ? 421 : 200, bytes.length);
          try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
          }
        });
    server.start();
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  private PeerClient peers() {
    PeerClient client = new PeerClient();
    client.callTimeout = Duration.ofSeconds(5);
    client.clients = QitsHttpClients.of(OpenTelemetry.noop(), null);
    client.tokens =
        new PeerTokens() {
          @Override
          public Optional<String> token() {
            return Optional.of("machine-token");
          }
        };
    peers = client;
    return client;
  }

  /** The automation's head read: answered on a second connection, and the next read stays on it. */
  @Test
  void aMisdirectedReadIsAnsweredOnAFreshConnection() throws Exception {
    String url = startServer() + "/githost/api/repositories/repo-1/tree/main";
    PeerClient client = peers();

    PeerAnswer answer = client.send(new PeerCall("GET", url, null));

    assertTrue(answer.ok(), "the retry on a fresh connection read it: " + answer.failure());
    assertEquals(1, answered421.get(), "the misdirected connection was asked exactly once");
    assertEquals(2, connections.size(), "the retry went out on a different connection");

    PeerAnswer again = client.send(new PeerCall("GET", url, null));
    assertTrue(again.ok(), again.failure());
    assertEquals(1, answered421.get(), "the stale connection is gone, not merely skipped once");
    assertEquals(3, requests.get());
  }

  /** A binary read — a pact jar — takes the same fresh connection. */
  @Test
  void aMisdirectedBinaryReadIsAnsweredOnAFreshConnection() throws Exception {
    String url = startServer() + "/artifacts/maven/a.jar";

    PeerBytes bytes = peers().sendForBytes(url);

    assertEquals(200, bytes.httpStatus(), bytes.error());
    assertEquals(1, answered421.get());
    assertEquals(2, connections.size());
  }

  /** A route that is wrong from every socket is asked once more, then answered as it came. */
  @Test
  void aPersistent421IsRetriedOnceThenAnsweredAsItCame() throws Exception {
    everyConnection.set(true);
    String url = startServer() + "/githost/api/repositories/repo-1/tree/main";

    PeerAnswer answer = peers().send(new PeerCall("GET", url, null));

    assertFalse(answer.ok());
    assertEquals(421, answer.httpStatus());
    assertEquals("HTTP 421", answer.failure());
    assertEquals(2, requests.get(), "one retry, not a loop");
  }
}

package eu.wohlben.qits.maintenance.peer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * <b>A terminated HTTP client is replaced, not ridden until a restart</b> (qits-3036). On
 * 2026-12-03 an OutOfMemoryError killed the selector thread of the client {@link PeerClient} reads
 * the git host with, and every read answered {@code selector manager closed} for 7.5 h.
 *
 * <p>The stand-in for that death is {@link HttpClient#shutdownNow()} followed by {@link
 * HttpClient#awaitTermination}: both end the same selector thread, after which {@link
 * HttpClient#isTerminated()} is true and every send fails with that same {@code IOException}.
 */
class DeadClientTest {

  private HttpServer server;

  private final List<HttpClient> built = new CopyOnWriteArrayList<>();

  @AfterEach
  void tearDown() {
    built.forEach(HttpClient::shutdownNow);
    if (server != null) {
      server.stop(0);
    }
  }

  private URI startServer() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          exchange.getRequestBody().readAllBytes();
          byte[] bytes = "{}".getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(200, bytes.length);
          try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
          }
        });
    server.start();
    return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/githost/api/x");
  }

  private Supplier<HttpClient> factory() {
    return () -> {
      HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
      built.add(client);
      return client;
    };
  }

  private static void kill(HttpClient client) throws InterruptedException {
    client.shutdownNow();
    assertTrue(client.awaitTermination(Duration.ofSeconds(10)), "the selector thread exited");
    assertTrue(client.isTerminated());
  }

  private static HttpRequest get(URI uri) {
    return HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).GET().build();
  }

  @Test
  void theDeadClientItselfAnswersSelectorManagerClosed() throws Exception {
    URI uri = startServer();
    HttpClient client = factory().get();
    kill(client);

    IOException failure =
        assertThrows(
            IOException.class, () -> client.send(get(uri), HttpResponse.BodyHandlers.ofString()));
    assertTrue(
        String.valueOf(failure.getMessage()).contains("closed"),
        "the stand-in fails the way 2026-12-03 did: " + failure);
  }

  @Test
  void aCallOnATerminatedClientIsSentOnAFreshOne() throws Exception {
    URI uri = startServer();
    FreshConnectionOnMisdirected client = new FreshConnectionOnMisdirected(factory());
    assertEquals(200, client.send(get(uri), HttpResponse.BodyHandlers.ofString()).statusCode());

    kill(built.get(0));

    HttpResponse<String> answer = client.send(get(uri), HttpResponse.BodyHandlers.ofString());
    assertEquals(200, answer.statusCode(), "the git host is read again, without a restart");
    assertEquals(2, built.size(), "the dead client was replaced once");

    client.send(get(uri), HttpResponse.BodyHandlers.ofString());
    assertEquals(2, built.size(), "a living client is kept");
  }

  @Test
  void aPeerThatCannotBeReachedDoesNotReplaceALivingClient() throws Exception {
    int closedPort;
    try (ServerSocket socket = new ServerSocket(0)) {
      closedPort = socket.getLocalPort();
    }
    FreshConnectionOnMisdirected client = new FreshConnectionOnMisdirected(factory());

    assertThrows(
        IOException.class,
        () ->
            client.send(
                get(URI.create("http://127.0.0.1:" + closedPort + "/x")),
                HttpResponse.BodyHandlers.ofString()));
    assertEquals(1, built.size(), "a refused connection is the peer's failure, not the client's");
    assertTrue(client.alive());
  }

  @Test
  void theReadinessProbeReplacesATerminatedClient() throws Exception {
    URI uri = startServer();
    FreshConnectionOnMisdirected client = new FreshConnectionOnMisdirected(factory());
    kill(built.get(0));

    assertTrue(client.alive(), "a fresh client replaced the dead one");
    assertEquals(2, built.size());
    assertEquals(200, client.send(get(uri), HttpResponse.BodyHandlers.ofString()).statusCode());
  }

  @Test
  void theReadinessProbeFailsWhenTheReplacementIsDeadToo() throws Exception {
    Supplier<HttpClient> living = factory();
    FreshConnectionOnMisdirected client =
        new FreshConnectionOnMisdirected(
            () -> {
              HttpClient fresh = living.get();
              if (built.size() > 1) {
                try {
                  kill(fresh);
                } catch (InterruptedException e) {
                  throw new IllegalStateException(e);
                }
              }
              return fresh;
            });
    kill(built.get(0));

    assertFalse(client.alive(), "nothing this process sends would leave it");
  }

  @Test
  void theReadinessProbeFailsWhenNoReplacementCanBeBuilt() throws Exception {
    Supplier<HttpClient> living = factory();
    FreshConnectionOnMisdirected client =
        new FreshConnectionOnMisdirected(
            () -> {
              if (!built.isEmpty()) {
                throw new IllegalStateException("no client today");
              }
              return living.get();
            });
    kill(built.get(0));

    assertFalse(client.alive());
  }

  @Test
  void aPeerClientThatNeverCalledHasNothingDead() {
    assertTrue(new PeerClient().alive());
  }
}

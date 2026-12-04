package eu.wohlben.qits.maintenance.githost;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import eu.wohlben.qits.maintenance.peer.PeerAnswer;
import eu.wohlben.qits.maintenance.peer.PeerCall;
import eu.wohlben.qits.maintenance.peer.PeerClient;
import eu.wohlben.qits.maintenance.peer.PeerTarget;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The githost toggles (epic qits-3133, removed by qits-3168): off, on and unreadable, and which
 * host the reads and the branch delete then reach.
 */
class GithostGoSwitchTest {

  private static final String GO = "https://githost-go.example.test";

  private HttpServer server;
  private final AtomicReference<String> answer = new AtomicReference<>("false");
  private final AtomicReference<Integer> status = new AtomicReference<>(200);
  private final List<String> asked = new CopyOnWriteArrayList<>();

  @BeforeEach
  void start() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/toggles/api/toggle/",
        exchange -> {
          asked.add(exchange.getRequestURI().getPath() + " " + exchange.getRequestHeaders().getFirst("Authorization"));
          byte[] body = answer.get().getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(status.get(), body.length);
          try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
          }
        });
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private GithostGoSwitch toggles(String togglesUrl) {
    Map<String, String> config =
        togglesUrl == null
            ? Map.of(GithostGoSwitch.GITHOST_GO_URL, GO + "/")
            : Map.of(GithostGoSwitch.GITHOST_GO_URL, GO + "/", GithostGoSwitch.TOGGLES_URL, togglesUrl);
    return new GithostGoSwitch() {
      @Override
      Optional<String> config(String key) {
        return Optional.ofNullable(config.get(key));
      }

      @Override
      Optional<String> bearer() {
        return Optional.of("system-bearer");
      }
    };
  }

  private String toggles() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  @Test
  void offMeansTodaysGithost() {
    answer.set("false");
    assertEquals(Optional.empty(), toggles(toggles()).goBase(GithostGoSwitch.API_READS));
    assertEquals(
        List.of("/toggles/api/toggle/githost-go-api-reads/boolean Bearer system-bearer"), asked);
  }

  @Test
  void onMeansTheGoGithost() {
    answer.set("true");
    assertEquals(Optional.of(GO), toggles(toggles()).goBase(GithostGoSwitch.WRITES));
    assertEquals(List.of("/toggles/api/toggle/githost-go-writes/boolean Bearer system-bearer"), asked);
  }

  @Test
  void aFailedToggleReadMeansTodaysGithost() {
    status.set(500);
    answer.set("boom");
    assertEquals(Optional.empty(), toggles(toggles()).goBase(GithostGoSwitch.API_READS));
  }

  @Test
  void anUnreachableTogglesServiceMeansTodaysGithost() {
    String dead = toggles();
    server.stop(0);
    assertEquals(Optional.empty(), toggles(dead).goBase(GithostGoSwitch.API_READS));
  }

  @Test
  void noTogglesUrlMeansTodaysGithostAndNoCall() {
    answer.set("true");
    assertEquals(Optional.empty(), toggles(null).goBase(GithostGoSwitch.API_READS));
    assertTrue(asked.isEmpty());
  }

  @Test
  void anAnswerIsKeptForAFewSecondsOnly() {
    answer.set("true");
    GithostGoSwitch toggles = toggles(toggles());
    assertTrue(toggles.on(GithostGoSwitch.API_READS));
    answer.set("false");
    assertTrue(toggles.on(GithostGoSwitch.API_READS));
    assertEquals(1, asked.size());
    assertTrue(GithostGoSwitch.CACHE.getSeconds() <= 5);
  }

  /** A peer client that records every url it is asked and answers 200 with an empty body. */
  private static final class Calls extends PeerClient {
    final List<String> urls = new CopyOnWriteArrayList<>();

    @Override
    public String url(PeerTarget target, String path) {
      return "https://githost.example.test" + path;
    }

    @Override
    public PeerAnswer send(PeerCall call) {
      urls.add(call.method() + " " + call.url());
      return new PeerAnswer(200, "{}", null, Map.of(), null);
    }
  }

  private static GithostGoSwitch fixed(boolean reads, boolean writes) {
    return new GithostGoSwitch() {
      @Override
      Optional<String> config(String key) {
        return Optional.of(GO);
      }

      @Override
      boolean on(String slug) {
        return GithostGoSwitch.API_READS.equals(slug) ? reads : writes;
      }
    };
  }

  @Test
  void readsAndTheDeleteEachFollowTheirOwnToggle() {
    Calls peers = new Calls();
    GitHostReader reader = new GitHostReader();
    reader.peers = peers;
    GitHostRefs refs = new GitHostRefs();
    refs.peers = peers;

    reader.goSwitch = fixed(true, false);
    refs.goSwitch = fixed(true, false);
    reader.blob("qits", "repo", "main", "pom.xml");
    refs.branches("id-1");
    refs.delete("id-1", "qits", "repo", "maintenance/automations/x");

    reader.goSwitch = fixed(false, true);
    refs.goSwitch = fixed(false, true);
    reader.blob("qits", "repo", "main", "pom.xml");
    refs.delete("id-1", "qits", "repo", "maintenance/automations/x");

    assertEquals(
        List.of(
            "GET " + GO + "/git/qits/repo/blob/main/pom.xml",
            "GET " + GO + "/githost/api/repositories/id-1",
            "DELETE https://githost.example.test/githost/api/repositories/id-1/branches/maintenance/automations/x?projectId=qits&repoName=repo",
            "GET https://githost.example.test/git/qits/repo/blob/main/pom.xml",
            "DELETE " + GO + "/githost/api/repositories/id-1/branches/maintenance/automations/x?projectId=qits&repoName=repo"),
        peers.urls);
  }

  @Test
  void aHandBuiltClientUsesTodaysGithost() {
    Calls peers = new Calls();
    GitHostReader reader = new GitHostReader();
    reader.peers = peers;
    reader.blob("qits", "repo", "main", "pom.xml");
    assertFalse(peers.urls.get(0).startsWith("GET " + GO));
  }
}

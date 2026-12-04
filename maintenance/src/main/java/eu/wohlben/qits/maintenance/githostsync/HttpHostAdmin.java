package eu.wohlben.qits.maintenance.githostsync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * TEMPORARY (qits-3140, removed in qits-3158): {@link HostAdmin} over HTTP, with this service's
 * own {@code qits:system} bearer ({@link ServiceBearer}). Both hosts admit {@code qits:system} to
 * their storage scheme: it may call any API (owner ruling, qits-3092).
 */
@ApplicationScoped
public class HttpHostAdmin implements HostAdmin {

  private static final Duration TIMEOUT = Duration.ofSeconds(30);

  private static final ObjectMapper JSON = new ObjectMapper();

  @Inject GithostSyncSettings settings;

  @Inject ServiceBearer credential;

  /** An instance field: a static HttpClient is a native-image hazard. */
  private volatile HttpClient http;

  @Override
  public List<String> list(Side side) throws IOException {
    HttpResponse<String> answer = send(side, "", "GET", null);
    require(answer, 200, "list the repositories of", side);
    List<String> ids = new ArrayList<>();
    for (JsonNode id : JSON.readTree(answer.body()).path("repositories")) {
      if (id.isTextual()) {
        ids.add(id.asText());
      }
    }
    return ids;
  }

  @Override
  public Optional<String> defaultBranch(Side side, String repoId) throws IOException {
    HttpResponse<String> answer = send(side, "/" + repoId, "GET", null);
    if (answer.statusCode() == 404) {
      return Optional.empty();
    }
    require(answer, 200, "describe " + repoId + " on", side);
    String branch = JSON.readTree(answer.body()).path("defaultBranch").asText("");
    return Optional.of(branch.isBlank() ? "main" : branch);
  }

  @Override
  public void create(Side side, String repoId, String defaultBranch) throws IOException {
    ObjectNode body = JSON.createObjectNode().put("defaultBranch", defaultBranch);
    HttpResponse<String> answer = send(side, "/" + repoId, "PUT", body.toString());
    if (answer.statusCode() != 200 && answer.statusCode() != 201) {
      throw failed(answer, "create " + repoId + " on", side);
    }
  }

  @Override
  public Optional<Names> names(Side side, String repoId) throws IOException {
    HttpResponse<String> answer = send(side, "/" + repoId + "/names", "GET", null);
    if (answer.statusCode() == 404) {
      return Optional.empty();
    }
    require(answer, 200, "read the names of " + repoId + " on", side);
    JsonNode names = JSON.readTree(answer.body());
    String projectId = names.path("projectId").isTextual() ? names.get("projectId").asText() : null;
    return Optional.of(new Names(projectId, answer.body()));
  }

  @Override
  public void putNames(Side side, String repoId, Names names) throws IOException {
    JsonNode read = JSON.readTree(names.json());
    if (!read.path("projectId").isTextual()) {
      return; // Nobody stated names for it on the source host: nothing to copy.
    }
    ObjectNode body = JSON.createObjectNode();
    body.set("projectId", read.get("projectId"));
    body.set("projectSlug", read.get("projectSlug"));
    body.set("names", read.get("names"));
    body.set("revision", read.get("revision"));
    HttpResponse<String> answer = send(side, "/" + repoId + "/names", "PUT", body.toString());
    require(answer, 200, "put the names of " + repoId + " on", side);
  }

  private HttpResponse<String> send(Side side, String path, String method, String body)
      throws IOException {
    HttpResponse<String> answer = attempt(side, path, method, body);
    if (answer.statusCode() == 401) {
      credential.refused();
      answer = attempt(side, path, method, body);
    }
    return answer;
  }

  private HttpResponse<String> attempt(Side side, String path, String method, String body)
      throws IOException {
    if (http == null) {
      http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    }
    HttpRequest.Builder request =
        HttpRequest.newBuilder(URI.create(settings.baseUrl(side) + "/git" + path))
            .timeout(TIMEOUT)
            .header("Authorization", "Bearer " + credential.token());
    if (body == null) {
      request.method(method, HttpRequest.BodyPublishers.noBody());
    } else {
      request
          .header("Content-Type", "application/json")
          .method(method, HttpRequest.BodyPublishers.ofString(body));
    }
    try {
      return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("interrupted calling the " + side.wire() + " githost", e);
    }
  }

  private static void require(HttpResponse<String> answer, int status, String what, Side side)
      throws IOException {
    if (answer.statusCode() != status) {
      throw failed(answer, what, side);
    }
  }

  private static IOException failed(HttpResponse<String> answer, String what, Side side) {
    String body = answer.body() == null ? "" : answer.body();
    return new IOException(
        "could not "
            + what
            + " the "
            + side.wire()
            + " githost: "
            + answer.statusCode()
            + " "
            + (body.length() > 200 ? body.substring(0, 200) : body));
  }
}

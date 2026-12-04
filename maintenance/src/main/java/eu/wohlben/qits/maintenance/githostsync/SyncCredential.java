package eu.wohlben.qits.maintenance.githostsync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Optional;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * TEMPORARY (qits-3140, removed in qits-3158): the githost sync's own credential.
 *
 * <p>A qits-idp commissioned token of context kind {@value #CONTEXT_KIND}, commissioned by this
 * service with its own client pair ({@code POST /idp/api/tokens}). qits-idp gives that kind no
 * role, so no door on the platform admits it; the two git hosts admit it to their git routes and
 * their storage scheme, and let it past their ref rules, but never to force, move a tag or delete
 * a default branch. It is never this service's {@code qits:system} bearer.
 *
 * <p>The value lives in memory only. The first commission of a process deletes the tokens of this
 * kind an earlier process left behind, so restarts do not pile them up.
 */
@ApplicationScoped
public class SyncCredential {

  private static final Logger LOG = Logger.getLogger(SyncCredential.class);

  static final String CONTEXT_KIND = "githost-sync";

  static final String CONTEXT_ID = "qits-maintenance";

  private static final Duration TIMEOUT = Duration.ofSeconds(15);

  private static final ObjectMapper JSON = new ObjectMapper();

  @ConfigProperty(name = "quarkus.oidc-client.qits.auth-server-url")
  String idpUrl;

  @ConfigProperty(name = "quarkus.oidc-client.qits.client-id")
  String clientId;

  // Optional: the shipped default is empty, which SmallRye reads as missing.
  @ConfigProperty(name = "quarkus.oidc-client.qits.credentials.secret")
  Optional<String> clientSecret;

  /** An instance field: a static HttpClient is a native-image hazard. */
  private volatile HttpClient http;

  private volatile String token;

  private volatile boolean leftoversCleared;

  /** The token, commissioned on first use. */
  public synchronized String token() throws IOException {
    if (token == null) {
      if (!leftoversCleared) {
        clearLeftovers();
        leftoversCleared = true;
      }
      token = commission();
    }
    return token;
  }

  /** Forget the token after a host refused it, so the next {@link #token} commissions a new one. */
  public synchronized void refused() {
    token = null;
  }

  private String commission() throws IOException {
    String body =
        JSON.createObjectNode()
            .put("contextKind", CONTEXT_KIND)
            .put("contextId", CONTEXT_ID)
            .toString();
    HttpResponse<String> answer =
        send(
            request("/api/tokens")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build());
    if (answer.statusCode() != 201) {
      throw new IOException(
          "qits-idp answered " + answer.statusCode() + " to the githost sync's token commission");
    }
    JsonNode token = JSON.readTree(answer.body()).get("token");
    if (token == null || !token.isTextual() || token.asText().isBlank()) {
      throw new IOException("qits-idp commissioned the githost sync's token without a value");
    }
    LOG.info("Commissioned the githost sync credential");
    return token.asText();
  }

  /** Deletes the tokens of {@value #CONTEXT_KIND} this client commissioned before. Best effort. */
  private void clearLeftovers() {
    try {
      HttpResponse<String> listing = send(request("/api/tokens").GET().build());
      if (listing.statusCode() != 200) {
        LOG.warnf("qits-idp answered %d listing this service's tokens", listing.statusCode());
        return;
      }
      JsonNode root = JSON.readTree(listing.body());
      JsonNode rows = root.isArray() ? root : root.path("tokens");
      for (JsonNode row : rows) {
        if (CONTEXT_KIND.equals(row.path("contextKind").asText())) {
          String id = row.path("tokenId").asText();
          send(request("/api/tokens/" + id).DELETE().build());
          LOG.infof("Deleted the githost sync token %s an earlier process left behind", id);
        }
      }
    } catch (IOException e) {
      LOG.warnf("Could not clear the githost sync's old tokens: %s", e.toString());
    }
  }

  private HttpRequest.Builder request(String path) {
    String base = idpUrl.endsWith("/") ? idpUrl.substring(0, idpUrl.length() - 1) : idpUrl;
    String pair = clientId + ":" + clientSecret.orElse("");
    return HttpRequest.newBuilder(URI.create(base + path))
        .timeout(TIMEOUT)
        .header(
            "Authorization",
            "Basic " + Base64.getEncoder().encodeToString(pair.getBytes(StandardCharsets.UTF_8)));
  }

  private HttpResponse<String> send(HttpRequest request) throws IOException {
    if (http == null) {
      http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    }
    try {
      return http.send(request, HttpResponse.BodyHandlers.ofString());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("interrupted calling qits-idp", e);
    }
  }
}

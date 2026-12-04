package eu.wohlben.qits.maintenance.githost;

import eu.wohlben.qits.http.CallerHeader;
import eu.wohlben.qits.http.QitsHttpClients;
import eu.wohlben.qits.http.RetryPolicy;
import io.opentelemetry.api.OpenTelemetry;
import eu.wohlben.qits.maintenance.peer.PeerTokens;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.eclipse.microprofile.config.ConfigProvider;
import org.jboss.logging.Logger;

/**
 * Which git host a call goes to: the Java githost of today, or the Go githost (epic qits-3133).
 *
 * <p>TEMPORARY: removed with the four githost toggles by qits-3168.
 *
 * <p>Each call asks qits-toggles {@code GET /toggles/api/toggle/<slug>/boolean} at call time, with
 * this service's own bearer. An answer is kept for {@link #CACHE} only, so a flip back takes effect
 * at once. When the toggle is off, the toggles call fails or times out, or a url is not configured,
 * the answer is empty and the caller uses today's githost unchanged.
 */
@ApplicationScoped
public class GithostGoSwitch {

  private static final Logger LOG = Logger.getLogger(GithostGoSwitch.class);

  /** Every service's REST reads of githost (qits-3168). */
  public static final String API_READS = "githost-go-api-reads";

  /** Git pushes and every repository-changing API call (qits-3168). */
  public static final String WRITES = "githost-go-writes";

  static final String TOGGLES_URL = "qits.maintenance.targets.toggles-url";
  static final String GITHOST_GO_URL = "qits.maintenance.targets.githost-go-url";

  static final Duration TIMEOUT = Duration.ofSeconds(2);
  static final Duration CACHE = Duration.ofSeconds(5);
  private static final Duration WARN_EVERY = Duration.ofMinutes(1);

  @Inject PeerTokens tokens;

  /** For the CLIENT span; the toggle read's own client is NOT retried (see {@link #client}). */
  @Inject Instance<OpenTelemetry> openTelemetry;

  private record Cached(boolean on, long at) {}

  private final Map<String, Cached> cache = new ConcurrentHashMap<>();
  private volatile long lastWarn;
  private volatile HttpClient client;

  /** The Go githost base url when {@code slug} is on; empty means: use today's githost. */
  public Optional<String> goBase(String slug) {
    if (!on(slug)) {
      return Optional.empty();
    }
    return config(GITHOST_GO_URL).map(GithostGoSwitch::trimTrailingSlash);
  }

  boolean on(String slug) {
    long now = System.nanoTime();
    Cached cached = cache.get(slug);
    if (cached != null && now - cached.at() < CACHE.toNanos()) {
      return cached.on();
    }
    boolean on = ask(slug);
    cache.put(slug, new Cached(on, now));
    return on;
  }

  /** The toggle's answer; false on every failure. */
  private boolean ask(String slug) {
    Optional<String> base = config(TOGGLES_URL);
    if (base.isEmpty()) {
      return false;
    }
    String url = trimTrailingSlash(base.get()) + "/toggles/api/toggle/" + slug + "/boolean";
    Optional<String> token = bearer();
    if (token.isEmpty()) {
      warn("no bearer to read toggle " + slug + "; using today's githost");
      return false;
    }
    try {
      HttpRequest request =
          HttpRequest.newBuilder(URI.create(url))
              .timeout(TIMEOUT)
              .header("Authorization", "Bearer " + token.get())
              .header("Accept", "application/json")
              .GET()
              .build();
      HttpResponse<String> response = client().send(request, HttpResponse.BodyHandlers.ofString());
      String body = response.body() == null ? "" : response.body().trim();
      if (response.statusCode() == 200 && ("true".equals(body) || "false".equals(body))) {
        return "true".equals(body);
      }
      warn(url + " answered " + response.statusCode() + "; using today's githost");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      warn(url + " was interrupted; using today's githost");
    } catch (Exception e) {
      warn(url + " could not be called: " + e + "; using today's githost");
    }
    return false;
  }

  /** The bearer the toggle read carries; a test replaces it. */
  Optional<String> bearer() {
    return tokens == null ? Optional.empty() : tokens.token();
  }

  private HttpClient client() {
    HttpClient existing = client;
    if (existing == null) {
      synchronized (this) {
        existing = client;
        if (existing == null) {
          HttpClient plain = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
          // No retry: a toggle read that fails means "off" at once, never a 30 s retry window.
          OpenTelemetry otel =
              openTelemetry != null && openTelemetry.isResolvable()
                  ? openTelemetry.get()
                  : OpenTelemetry.noop();
          existing =
              QitsHttpClients.wrap(
                  plain, otel, CallerHeader.value().orElse(null), RetryPolicy.none());
          client = existing;
        }
      }
    }
    return existing;
  }

  @PreDestroy
  void close() {
    HttpClient existing = client;
    if (existing != null) {
      existing.shutdownNow();
    }
  }

  private void warn(String message) {
    long now = System.nanoTime();
    if (lastWarn == 0 || now - lastWarn >= WARN_EVERY.toNanos()) {
      lastWarn = now;
      LOG.warn(message);
    }
  }

  /** A url key, read at call time; blank counts as not configured. A test replaces it. */
  Optional<String> config(String key) {
    try {
      return ConfigProvider.getConfig()
          .getOptionalValue(key, String.class)
          .map(String::strip)
          .filter(value -> !value.isEmpty());
    } catch (RuntimeException e) {
      // An expansion that cannot resolve (no QITS_DOMAIN) counts as not configured: today's githost.
      warn(key + " cannot be read: " + e.getMessage());
      return Optional.empty();
    }
  }

  private static String trimTrailingSlash(String url) {
    return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
  }
}

package eu.wohlben.qits.maintenance.bump.changelog;

import com.fasterxml.jackson.databind.JsonNode;
import eu.wohlben.qits.maintenance.peer.PeerAnswer;
import eu.wohlben.qits.maintenance.peer.PeerClient;
import eu.wohlben.qits.maintenance.peer.PeerExchange;
import eu.wohlben.qits.maintenance.peer.PeerTarget;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jboss.logging.Logger;

/**
 * "Which releases of this repository published a changelog" — the read a bump makes of
 * qits-artifacts' docs store (epic qits-893).
 *
 * <p><b>Every release publishes {@code @changelog/<repository>} at its version</b>, one {@code
 * CHANGELOG.md}, through the docs store. This service composes nothing from a changelog's TEXT: the
 * bump step's {@code qits changelog bump-message} does, because the text cannot ride a payload that
 * reaches the step as one environment string. What decides is the listing — the version list —
 * which is all {@link ChangelogRanges} needs to decide the range and prove every changelog in it
 * exists.
 *
 * <p><b>The site name goes into the path LITERALLY</b>, {@code @} and slash included: {@code
 * @changelog/qits-ci-service} is two path segments on the docs route, exactly as the publishing
 * CLI wrote it. Encoding the slash would address a site with a per-cent sign in its name.
 *
 * <p><b>Three answers, and they mean different things.</b>
 *
 * <ul>
 *   <li>a listing → {@link Outcome#PUBLISHED} with its versions, in the store's order — which is
 *       PUBLISH time, not version order, so a caller that wants an order sorts;
 *   <li>404 → {@link Outcome#NONE}: the repository never published a changelog. That is every
 *       repository whose newest release predates the epic, and it is not an error;
 *   <li>anything else — a 5xx, a refused grant, a transport failure, a 200 that is not a listing —
 *       → {@link Outcome#UNREACHABLE}, which says nothing about the changelogs themselves. A bump
 *       that meets it is RETRIED, the same as a trigger qits-ci answered 503.
 * </ul>
 *
 * <p><b>One document is read, and only for provenance</b> (qits-2994): {@link #associatedTickets}
 * reads one version's {@code CHANGELOG.md} for its last line, the tickets the release brings in. It
 * is what {@code mt_bump_dependency} records per version, and it is never asked to decide anything:
 * an unreadable document is an empty answer, not a retry.
 *
 * <p><b>Through {@link PeerClient}</b>, for the reasons {@code SbomClient} gives: one shared client,
 * the shipped timeout, the forward-auth pair, the optional bearer, the response bound — and {@code
 * FakePeers}, which is how the service suite replaces the network.
 */
@ApplicationScoped
public class ChangelogClient {

  /** The docs route's own prefix and the changelog scope. Code, not configuration — see {@code
   * PeerTarget.ARTIFACTS_DOCS}. */
  static final String PREFIX = "/artifacts/docs/docs/@changelog/";

  /** The listing's metadata key naming the release request that cut a version. */
  static final String RELEASE_REQUEST_KEY = "release.request.qualified-id";

  /**
   * The last line of every published changelog — the grammar of the CLI's {@code AssociatedTickets},
   * which writes it and reads it back for a bump's subject. Kept identical, so what is recorded here
   * is exactly what the subject names.
   */
  private static final Pattern TICKETS_LINE =
      Pattern.compile("^associated tickets:((?: `[A-Za-z0-9][A-Za-z0-9-]*-[0-9]{1,18}`)*)$");

  private static final Pattern TICKET_ID = Pattern.compile("`([^`]+)`");

  private static final Logger LOG = Logger.getLogger(ChangelogClient.class);

  @Inject PeerClient peers;

  /** What one listing read came to. */
  public enum Outcome {
    /** The store answered a listing; its versions are on the result. */
    PUBLISHED,

    /** The store holds no changelog for the repository at all — it predates changelogs. */
    NONE,

    /** The store could not be read, so nothing is known. Retry. */
    UNREACHABLE
  }

  /**
   * One answer.
   *
   * @param outcome which of the three
   * @param versions the published versions, in the store's (publish-time) order; empty unless
   *     {@link Outcome#PUBLISHED}
   * @param url what was read, so a surprising answer can be reproduced by hand
   * @param reason one line on {@link Outcome#UNREACHABLE}, else null
   * @param releaseRequests version → the qualified id of the release request that cut it, from each
   *     entry's {@code metadata["release.request.qualified-id"]}; a version without one is absent
   *     (qits-2994)
   */
  public record Result(
      Outcome outcome,
      List<String> versions,
      String url,
      String reason,
      Map<String, String> releaseRequests) {

    public Result {
      versions = versions == null ? List.of() : List.copyOf(versions);
      releaseRequests =
          releaseRequests == null
              ? Map.of()
              : Collections.unmodifiableMap(new LinkedHashMap<>(releaseRequests));
    }

    /** An answer whose listing named no release request. */
    public Result(Outcome outcome, List<String> versions, String url, String reason) {
      this(outcome, versions, url, reason, Map.of());
    }

    /** Whether the store could not be read. */
    public boolean transientFailure() {
      return outcome == Outcome.UNREACHABLE;
    }
  }

  /** {@code /artifacts/docs/docs/@changelog/<repository>}, the repository name verbatim. */
  static String path(String repository) {
    return PREFIX + repository.trim();
  }

  /**
   * Every version of {@code repository} that published a changelog.
   *
   * @param repository the catalog repository name — the site's second segment, exactly as the
   *     publishing CLI names it
   */
  public Result versions(String repository) {
    if (repository == null || repository.isBlank()) {
      return new Result(Outcome.NONE, List.of(), null, null);
    }
    PeerExchange exchange = peers.get(PeerTarget.ARTIFACTS_DOCS, path(repository));
    String url = exchange.call().url();
    PeerAnswer answer = exchange.answer();
    if (answer.notFound()) {
      return new Result(Outcome.NONE, List.of(), url, null);
    }
    if (!answer.ok()) {
      return new Result(Outcome.UNREACHABLE, List.of(), url, answer.failure());
    }
    JsonNode listing = answer.json();
    JsonNode entries = listing == null ? null : listing.get("versions");
    if (entries == null || !entries.isArray()) {
      return new Result(
          Outcome.UNREACHABLE, List.of(), url, "the changelog listing did not parse as one");
    }
    List<String> versions = new ArrayList<>();
    Map<String, String> releaseRequests = new LinkedHashMap<>();
    for (JsonNode entry : entries) {
      JsonNode version = entry == null ? null : entry.get("version");
      if (version != null && version.isTextual() && !version.asText().isBlank()) {
        versions.add(version.asText().trim());
        JsonNode request = entry.path("metadata").get(RELEASE_REQUEST_KEY);
        if (request != null && request.isTextual() && !request.asText().isBlank()) {
          releaseRequests.put(version.asText().trim(), request.asText().trim());
        }
      }
    }
    return new Result(Outcome.PUBLISHED, versions, url, null, releaseRequests);
  }

  /** {@code /artifacts/docs/docs/@changelog/<repository>/-/<version>/CHANGELOG.md}. */
  static String documentPath(String repository, String version) {
    return path(repository) + "/-/" + version.trim() + "/CHANGELOG.md";
  }

  /**
   * The tickets one release's changelog names on its last line (qits-2994).
   *
   * <p><b>Nothing here throws, and nothing here is retried</b>: the answer only feeds a record, so a
   * document that cannot be read — any status but 200, a transport failure, a last line that is not
   * the tickets line — is empty, and the caller records that it did not know.
   *
   * @return the ids in the line's order, an empty list for a bare line; empty when the document
   *     could not be read or does not end in the line
   */
  public Optional<List<String>> associatedTickets(String repository, String version) {
    if (repository == null || repository.isBlank() || version == null || version.isBlank()) {
      return Optional.empty();
    }
    try {
      PeerExchange exchange = peers.get(PeerTarget.ARTIFACTS_DOCS, documentPath(repository, version));
      PeerAnswer answer = exchange.answer();
      if (!answer.ok()) {
        LOG.debugf(
            "The changelog of %s %s could not be read (%s): %s",
            repository, version, exchange.call().url(), answer.failure());
        return Optional.empty();
      }
      return parseAssociatedTickets(answer.body());
    } catch (RuntimeException e) {
      LOG.debugf(e, "The changelog of %s %s could not be read", repository, version);
      return Optional.empty();
    }
  }

  /**
   * The ids the document's last non-blank line names, as the CLI's {@code AssociatedTickets.parse}
   * reads them; empty when there is no such line.
   */
  static Optional<List<String>> parseAssociatedTickets(String markdown) {
    String last = null;
    for (String line : (markdown == null ? "" : markdown).split("\\r?\\n", -1)) {
      if (!line.isBlank()) {
        last = line;
      }
    }
    if (last == null) {
      return Optional.empty();
    }
    Matcher matcher = TICKETS_LINE.matcher(last);
    if (!matcher.matches()) {
      return Optional.empty();
    }
    List<String> ids = new ArrayList<>();
    Matcher id = TICKET_ID.matcher(matcher.group(1));
    while (id.find()) {
      ids.add(id.group(1));
    }
    return Optional.of(List.copyOf(ids));
  }
}

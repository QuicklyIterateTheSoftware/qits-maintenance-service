package eu.wohlben.qits.maintenance.githostsync;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiFunction;
import org.eclipse.jgit.errors.NoRemoteRepositoryException;
import org.eclipse.jgit.errors.TransportException;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.NullProgressMonitor;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevObject;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.transport.FetchConnection;
import org.eclipse.jgit.transport.PushResult;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.RemoteRefUpdate;
import org.eclipse.jgit.transport.TagOpt;
import org.eclipse.jgit.transport.Transport;
import org.eclipse.jgit.transport.TransportHttp;
import org.eclipse.jgit.transport.URIish;

/**
 * TEMPORARY (qits-3140, removed in qits-3158): the git half of the githost sync.
 *
 * <p>One local bare repository per synced repository under the work directory. A fetch puts a
 * host's ref at {@code refs/sync/<side>/<ref minus refs/>}, so both hosts' tips are in one object
 * store: that is what lets the sync test ancestry and send the other host only what it lacks. The
 * mirror is a cache: lost on restart, filled again by the next fetch.
 *
 * <p>Not thread-safe: the sync runs on one thread ({@code GithostSyncQueue}).
 */
public class GitMirror {

  /** What a host holds of one repository: every branch and tag, or nothing (no such repository). */
  public record Refs(boolean exists, Map<String, ObjectId> refs) {

    static final Refs MISSING = new Refs(false, Map.of());

    public ObjectId get(String ref) {
      return refs.get(ref);
    }
  }

  /** One ref to set on a host: {@code newId} null deletes it. Never forced. */
  public record Update(String ref, ObjectId newId, ObjectId expectedOld) {}

  private final Path workDir;

  private final BiFunction<Side, String, String> urls;

  private final Credential credential;

  /** The sync credential, as a bearer for the http transport. Absent in tests on file urls. */
  public interface Credential {
    String token() throws IOException;

    void refused();
  }

  public GitMirror(
      Path workDir, BiFunction<Side, String, String> urls, Credential credential) {
    this.workDir = workDir;
    this.urls = urls;
    this.credential = credential;
  }

  /** Every {@code refs/heads/*} and {@code refs/tags/*} of the repository on one host. */
  public Refs refs(Side side, String repoId) throws IOException {
    try (Repository local = open(repoId)) {
      return withTransport(
          local,
          side,
          repoId,
          transport -> {
            try (FetchConnection connection = transport.openFetch()) {
              Map<String, ObjectId> refs = new LinkedHashMap<>();
              for (Ref ref : connection.getRefs()) {
                String name = ref.getName();
                if ((name.startsWith(Constants.R_HEADS) || name.startsWith(Constants.R_TAGS))
                    && !name.endsWith("^{}")
                    && ref.getObjectId() != null) {
                  refs.put(name, ref.getObjectId());
                }
              }
              return new Refs(true, refs);
            }
          });
    } catch (NoRemoteRepositoryException e) {
      // A 404 over http, a missing directory over file: the host does not store it.
      return Refs.MISSING;
    }
  }

  /** Copies {@code refs} from one host into the mirror. */
  public void fetch(Side side, String repoId, Collection<String> refs) throws IOException {
    if (refs.isEmpty()) {
      return;
    }
    try (Repository local = open(repoId)) {
      List<RefSpec> specs = new ArrayList<>();
      for (String ref : refs) {
        specs.add(new RefSpec("+" + ref + ":" + localRef(side, ref)));
      }
      withTransport(
          local,
          side,
          repoId,
          transport -> {
            transport.setTagOpt(TagOpt.NO_TAGS);
            transport.fetch(NullProgressMonitor.INSTANCE, specs);
            return null;
          });
    }
  }

  /** Whether {@code ancestor} is reachable from {@code descendant}; both must be in the mirror. */
  public boolean isAncestor(String repoId, ObjectId ancestor, ObjectId descendant)
      throws IOException {
    try (Repository local = open(repoId);
        RevWalk walk = new RevWalk(local)) {
      RevObject a = walk.peel(walk.parseAny(ancestor));
      RevObject d = walk.peel(walk.parseAny(descendant));
      if (!(a instanceof RevCommit ac) || !(d instanceof RevCommit dc)) {
        return false;
      }
      return walk.isMergedInto(ac, dc);
    }
  }

  /**
   * Sets refs on one host, never forced. The objects must be in the mirror (fetched from the
   * other host); the host's current value must be too, or JGit cannot prove a fast-forward.
   *
   * @return each ref's status
   */
  public Map<String, RemoteRefUpdate.Status> push(Side side, String repoId, List<Update> updates)
      throws IOException {
    if (updates.isEmpty()) {
      return Map.of();
    }
    try (Repository local = open(repoId)) {
      List<RemoteRefUpdate> commands = new ArrayList<>();
      for (Update update : updates) {
        ObjectId expected = update.expectedOld() == null ? ObjectId.zeroId() : update.expectedOld();
        commands.add(
            update.newId() == null
                ? new RemoteRefUpdate(local, (String) null, update.ref(), false, null, expected)
                : new RemoteRefUpdate(
                    local, null, update.newId(), update.ref(), false, null, expected));
      }
      return withTransport(
          local,
          side,
          repoId,
          transport -> {
            PushResult result = transport.push(NullProgressMonitor.INSTANCE, commands);
            Map<String, RemoteRefUpdate.Status> statuses = new LinkedHashMap<>();
            for (RemoteRefUpdate update : result.getRemoteUpdates()) {
              statuses.put(update.getRemoteName(), update.getStatus());
            }
            return statuses;
          });
    }
  }

  static String localRef(Side side, String ref) {
    return "refs/sync/" + side.wire() + "/" + ref.substring("refs/".length());
  }

  private interface WithTransport<T> {
    T run(Transport transport) throws IOException;
  }

  /** Opens a transport to one host, retrying once with a fresh credential after a 401. */
  private <T> T withTransport(Repository local, Side side, String repoId, WithTransport<T> body)
      throws IOException {
    try {
      return attempt(local, side, repoId, body);
    } catch (TransportException e) {
      if (credential == null || !String.valueOf(e.getMessage()).contains("not authorized")) {
        throw e;
      }
      credential.refused();
      return attempt(local, side, repoId, body);
    }
  }

  private <T> T attempt(Repository local, Side side, String repoId, WithTransport<T> body)
      throws IOException {
    URIish uri;
    try {
      uri = new URIish(urls.apply(side, repoId));
    } catch (java.net.URISyntaxException e) {
      throw new IOException("not a git url for " + repoId + " on " + side.wire(), e);
    }
    try (Transport transport = Transport.open(local, uri)) {
      transport.setTimeout(120);
      if (credential != null && transport instanceof TransportHttp http) {
        http.setAdditionalHeaders(Map.of("Authorization", "Bearer " + credential.token()));
      }
      return body.run(transport);
    }
  }

  private Repository open(String repoId) throws IOException {
    if (!repoId.matches("[A-Za-z0-9][A-Za-z0-9._-]*")) {
      throw new IOException("not a repository id: " + repoId);
    }
    Path dir = workDir.resolve(repoId + ".git");
    Repository repo = new FileRepositoryBuilder().setGitDir(dir.toFile()).setBare().build();
    if (!Files.exists(dir.resolve("objects"))) {
      Files.createDirectories(workDir);
      repo.create(true);
      // Never follow a redirect: the sync's bearer must reach the two configured hosts and no other
      // origin. JGit's TransportHttp reads http.followRedirects from this repository's config.
      repo.getConfig().setString("http", null, "followRedirects", "false");
      repo.getConfig().save();
    }
    return repo;
  }

  /** The tip the mirror holds for a host's ref, if it was fetched. */
  public Optional<ObjectId> fetched(String repoId, Side side, String ref) throws IOException {
    try (Repository local = open(repoId)) {
      return Optional.ofNullable(local.resolve(localRef(side, ref)));
    }
  }
}

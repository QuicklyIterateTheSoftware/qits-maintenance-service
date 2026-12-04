package eu.wohlben.qits.maintenance.githostsync;

import java.io.IOException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.transport.RemoteRefUpdate;
import org.jboss.logging.Logger;

/**
 * TEMPORARY (qits-3140, removed in qits-3158): keeps the Java and the Go githost equal, both ways.
 *
 * <p><b>One rule for an event and for the full reconcile: a three-way compare.</b> For one ref it
 * reads both hosts' values and the BASE, the value both last held at once ({@link SyncState}). The
 * host still at the base did not move, so the other host's value is copied to it. With no base
 * known, a ref only one host holds is copied to the other, and a branch one host holds AHEAD of the
 * other is fast-forwarded. <b>Only a stored base can make a delete</b>: a delete is copied only when
 * the host that still has the ref holds exactly the stored base. An event says nothing the sync
 * trusts beyond "look at this ref" — its own old value never stands in for a base — so with no
 * stored base a ref only one host has is copied back, never deleted.
 *
 * <p><b>It never forces.</b> Every push names the value it expects to replace. Anything else — two
 * branches that diverged, a tag with two values, a ref deleted on one host and moved on the other,
 * or a push the host refused — is a CONFLICT: reported once ({@link ConflictReporter}), never
 * retried, and left alone until either value changes.
 *
 * <p><b>An echo is a no-op.</b> The push to the second host makes that host publish its own event.
 * When it arrives both hosts are equal, so the sync records the base and pushes nothing, and the two
 * directions do not loop.
 *
 * <p><b>It pushes as this service, with its {@code qits:system} bearer, by the public clone url
 * {@code /git/<project>/<name>}</b> — the ordinary ref rules of a {@code qits:system} client with no
 * scope. A push to the host's default branch carries {@code -o qits.release}, which the hosts'
 * default-branch protection accepts for a fast-forward only.
 *
 * <p><b>It creates no repository.</b> Creating one, and naming it, is qits-projects' through the
 * storage scheme, which is closed to every other client. A repository only one host holds is logged
 * and counted as {@link Outcome#MISSING} until it exists on both.
 *
 * <p><b>A first copy is one push.</b> When one host holds no ref of a repository, every ref of the
 * other goes over in a single push, which the hosts' commit message check adopts unchecked as
 * history written elsewhere. Ref by ref, every push after the first would meet that check, and
 * history from before it (qits-706) would be refused.
 *
 * <p><b>{@code refs/heads/maintenance/*} is never synced</b> ({@link Outcome#SKIPPED}). The hosts
 * refuse every pusher there but qits-maintenance's own bump runs, a {@code qits:system} client
 * included, and the sync takes no exemption. The branches are short-lived: a bump run makes them
 * again on whichever host is current.
 */
public class GithostSync {

  private static final Logger LOG = Logger.getLogger(GithostSync.class);

  /** The push option the default branch's protection accepts, for a fast-forward only. */
  static final String RELEASE_OPTION = "qits.release";

  /** What one ref (or repository) came to. */
  public enum Outcome {
    AGREED,
    COPIED,
    CONFLICT,
    KNOWN_CONFLICT,
    RETRY_LATER,
    MISSING,
    SKIPPED
  }

  /** The prefix the hosts reserve to qits-maintenance's bump runs; see the class comment. */
  static final String MAINTENANCE_PREFIX = Constants.R_HEADS + "maintenance/";

  private final GitMirror git;

  private final SyncState state;

  private final ConflictReporter conflicts;

  public GithostSync(GitMirror git, SyncState state, ConflictReporter conflicts) {
    this.git = git;
    this.state = state;
    this.conflicts = conflicts;
  }

  /** One ref, after an event. */
  public Outcome syncRef(Repo repo, String ref) throws IOException {
    if (ref.startsWith(MAINTENANCE_PREFIX)) {
      return Outcome.SKIPPED;
    }
    Optional<Pair> refs = bothHosts(repo);
    if (refs.isEmpty()) {
      return Outcome.MISSING;
    }
    Optional<Side> empty = seedTarget(refs.get());
    if (empty.isPresent()) {
      return seed(repo, empty.get(), refs.get()).getOrDefault(Outcome.COPIED, 0) > 0
          ? Outcome.COPIED
          : Outcome.RETRY_LATER;
    }
    return syncOne(repo, ref, refs.get());
  }

  /** Every branch and tag of one repository. */
  public Map<Outcome, Integer> syncRepository(Repo repo) throws IOException {
    Map<Outcome, Integer> counts = new EnumMap<>(Outcome.class);
    Optional<Pair> refs = bothHosts(repo);
    if (refs.isEmpty()) {
      counts.put(Outcome.MISSING, 1);
      return counts;
    }
    Optional<Side> empty = seedTarget(refs.get());
    if (empty.isPresent()) {
      return seed(repo, empty.get(), refs.get());
    }
    Set<String> names = new TreeSet<>(refs.get().java().refs().keySet());
    names.addAll(refs.get().go().refs().keySet());
    for (String ref : names) {
      Outcome outcome =
          ref.startsWith(MAINTENANCE_PREFIX) ? Outcome.SKIPPED : syncOne(repo, ref, refs.get());
      counts.merge(outcome, 1, Integer::sum);
    }
    return counts;
  }

  /** Every repository of the catalog. The first run copies them all. */
  public Map<Outcome, Integer> reconcile(List<Repo> repos) {
    Map<Outcome, Integer> counts = new EnumMap<>(Outcome.class);
    int failed = 0;
    for (Repo repo : repos) {
      try {
        syncRepository(repo).forEach((outcome, n) -> counts.merge(outcome, n, Integer::sum));
      } catch (IOException | RuntimeException e) {
        failed++;
        LOG.warnf("githost sync: could not reconcile %s: %s", repo, e.toString());
      }
    }
    LOG.infof(
        "githost sync: reconciled %d repositories (%d failed): %s", repos.size(), failed, counts);
    return counts;
  }

  private record Pair(GitMirror.Refs java, GitMirror.Refs go) {
    GitMirror.Refs of(Side side) {
      return side == Side.JAVA ? java : go;
    }
  }

  /** Both hosts' refs; empty when either host does not hold the repository. */
  private Optional<Pair> bothHosts(Repo repo) throws IOException {
    GitMirror.Refs java = git.refs(Side.JAVA, repo);
    GitMirror.Refs go = git.refs(Side.GO, repo);
    if (!java.exists() || !go.exists()) {
      if (java.exists() || go.exists()) {
        LOG.warnf(
            "githost sync: %s is not on the %s githost, and only qits-projects creates a"
                + " repository; it is synced once it exists on both",
            repo, (java.exists() ? Side.GO : Side.JAVA).wire());
      }
      return Optional.empty();
    }
    return Optional.of(new Pair(java, go));
  }

  /** The host that holds no syncable ref while the other holds some, if there is one. */
  private static Optional<Side> seedTarget(Pair refs) {
    boolean java = syncable(refs.java()).isEmpty();
    boolean go = syncable(refs.go()).isEmpty();
    if (java == go) {
      return Optional.empty();
    }
    return Optional.of(java ? Side.JAVA : Side.GO);
  }

  private static Map<String, ObjectId> syncable(GitMirror.Refs refs) {
    Map<String, ObjectId> out = new TreeMap<>(refs.refs());
    out.keySet().removeIf(ref -> ref.startsWith(MAINTENANCE_PREFIX));
    return out;
  }

  /** Every ref of the other host to an empty one, in one push. */
  private Map<Outcome, Integer> seed(Repo repo, Side target, Pair refs) throws IOException {
    Map<String, ObjectId> source = syncable(refs.of(target.other()));
    git.fetch(target.other(), repo, source.keySet());
    List<GitMirror.Update> updates = new ArrayList<>();
    source.forEach((ref, id) -> updates.add(new GitMirror.Update(ref, id, null)));
    Map<String, RemoteRefUpdate> result = git.push(target, repo, updates, List.of());
    Map<Outcome, Integer> counts = new EnumMap<>(Outcome.class);
    for (Map.Entry<String, ObjectId> entry : source.entrySet()) {
      RemoteRefUpdate update = result.get(entry.getKey());
      RemoteRefUpdate.Status status =
          update == null ? RemoteRefUpdate.Status.NOT_ATTEMPTED : update.getStatus();
      if (status == RemoteRefUpdate.Status.OK || status == RemoteRefUpdate.Status.UP_TO_DATE) {
        state.agreed(repo.id(), entry.getKey(), entry.getValue().name());
        counts.merge(Outcome.COPIED, 1, Integer::sum);
      } else {
        LOG.warnf(
            "githost sync: first copy of %s to the %s githost: %s %s %s",
            repo, target.wire(), entry.getKey(), status, update == null ? "" : update.getMessage());
        counts.merge(Outcome.RETRY_LATER, 1, Integer::sum);
      }
    }
    LOG.infof("githost sync: first copy of %s to the %s githost: %s", repo, target.wire(), counts);
    return counts;
  }

  private Outcome syncOne(Repo repo, String ref, Pair refs) throws IOException {
    String key = repo.id();
    ObjectId java = refs.java().get(ref);
    ObjectId go = refs.go().get(ref);
    if (Objects.equals(java, go)) {
      state.agreed(key, ref, name(java));
      return Outcome.AGREED;
    }
    Optional<SyncState.Conflict> known = state.conflict(key, ref);
    if (known.isPresent()
        && Objects.equals(known.get().javaSha(), name(java))
        && Objects.equals(known.get().goSha(), name(go))) {
      return Outcome.KNOWN_CONFLICT;
    }
    ObjectId base = state.base(key, ref).map(GithostSync::id).orElse(null);
    if (java != null) {
      git.fetch(Side.JAVA, repo, List.of(ref));
    }
    if (go != null) {
      git.fetch(Side.GO, repo, List.of(ref));
    }

    Side target;
    if (base != null && Objects.equals(java, base)) {
      target = Side.JAVA;
    } else if (base != null && Objects.equals(go, base)) {
      target = Side.GO;
    } else if (java == null || go == null) {
      if (base != null) {
        return conflict(repo, ref, java, go, "deleted on one host and moved on the other");
      }
      target = java == null ? Side.JAVA : Side.GO;
    } else if (ref.startsWith(Constants.R_TAGS)) {
      return conflict(repo, ref, java, go, "the tag has a different value on each host");
    } else if (git.isAncestor(repo, java, go)) {
      target = Side.JAVA;
    } else if (git.isAncestor(repo, go, java)) {
      target = Side.GO;
    } else {
      return conflict(repo, ref, java, go, "the branch has diverged between the two hosts");
    }

    ObjectId value = refs.of(target.other()).get(ref);
    ObjectId current = refs.of(target).get(ref);
    String head = refs.of(target).head();
    List<String> options =
        ref.equals(head == null ? Constants.R_HEADS + "main" : head)
            ? List.of(RELEASE_OPTION)
            : List.of();
    Map<String, RemoteRefUpdate> result =
        git.push(target, repo, List.of(new GitMirror.Update(ref, value, current)), options);
    RemoteRefUpdate update = result.get(ref);
    RemoteRefUpdate.Status status =
        update == null ? RemoteRefUpdate.Status.NOT_ATTEMPTED : update.getStatus();
    switch (status) {
      case OK, UP_TO_DATE -> {
        state.agreed(key, ref, name(value));
        LOG.infof(
            "githost sync: %s %s on the %s githost: %s",
            repo, ref, target.wire(), value == null ? "deleted" : value.name());
        return Outcome.COPIED;
      }
      case NON_EXISTING -> {
        state.agreed(key, ref, null);
        return Outcome.COPIED;
      }
      case REJECTED_REMOTE_CHANGED, NOT_ATTEMPTED, AWAITING_REPORT -> {
        // The host moved while we looked, or never answered: the next event or reconcile decides.
        LOG.infof("githost sync: %s %s on the %s githost: %s", repo, ref, target.wire(), status);
        return Outcome.RETRY_LATER;
      }
      default -> {
        String message =
            update == null || update.getMessage() == null ? "" : ": " + update.getMessage();
        return conflict(
            repo,
            ref,
            java,
            go,
            "the " + target.wire() + " githost refused the copy (" + status + message + ")");
      }
    }
  }

  private Outcome conflict(Repo repo, String ref, ObjectId java, ObjectId go, String reason) {
    LOG.warnf("githost sync conflict: %s %s: %s", repo, ref, reason);
    String ticket =
        conflicts.report(repo.project(), repo.toString(), ref, name(java), name(go), reason);
    if (ticket != null) {
      // Recorded, so it is reported once and left alone. A ticket that could not be filed is not
      // recorded, so the next reconcile tries again.
      state.conflicted(repo.id(), ref, name(java), name(go), reason, ticket);
    }
    return Outcome.CONFLICT;
  }

  private static String name(ObjectId id) {
    return id == null ? null : id.name();
  }

  private static ObjectId id(String sha) {
    return ObjectId.isId(sha) && !ObjectId.zeroId().name().equals(sha)
        ? ObjectId.fromString(sha)
        : null;
  }
}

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
 * <p><b>Every push carries {@code -o qits.sync}</b>, so the receiving host publishes no push
 * events for it: the platform reacts to a push once, on the host that took it. An echo, should one
 * come, is still a no-op: both hosts are equal, so the sync records the base and pushes nothing.
 *
 * <p><b>It works as this service, with its {@code qits:system} bearer, on the storage scheme</b>
 * ({@code /git/<repoId>}; {@code qits:system} may call any API, owner ruling qits-3092). Pushes meet
 * the ordinary ref rules of a {@code qits:system} client with no scope. A push to the host's
 * default branch carries {@code -o qits.release}, which the hosts' default-branch protection
 * accepts for a fast-forward only.
 *
 * <p>A repository one host does not store yet is first created there through the storage scheme,
 * with the other host's default branch and names ({@link HostAdmin}). qits-projects knows one
 * githost only, so this is how the other gets its repositories.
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

  /**
   * The push option on every push the sync makes: the receiving host publishes no push events for
   * it, because the other host already announced the push. The hosts take it from qits:system only.
   */
  static final String SYNC_OPTION = "qits.sync";

  /**
   * The release requests' backing branches. qits-projects rebuilds each on every fold, by force, from
   * its sources, so the sync copies them by force too (owner ruling, qits-3140): with a lease on the
   * value the target held, and never as a conflict ticket. Every other ref is never forced.
   */
  static final String DERIVED_PREFIX = Constants.R_HEADS + "release/";

  /** What one ref (or repository) came to. */
  public enum Outcome {
    AGREED,
    COPIED,
    CONFLICT,
    KNOWN_CONFLICT,
    RETRY_LATER,
    SKIPPED
  }

  /** The prefix the hosts reserve to qits-maintenance's bump runs; see the class comment. */
  static final String MAINTENANCE_PREFIX = Constants.R_HEADS + "maintenance/";

  private final GitMirror git;

  private final HostAdmin admin;

  private final SyncState state;

  private final ConflictReporter conflicts;

  public GithostSync(GitMirror git, HostAdmin admin, SyncState state, ConflictReporter conflicts) {
    this.git = git;
    this.admin = admin;
    this.state = state;
    this.conflicts = conflicts;
  }

  /** One ref, after an event. */
  public Outcome syncRef(String repoId, String ref) throws IOException {
    if (ref.startsWith(MAINTENANCE_PREFIX)) {
      return Outcome.SKIPPED;
    }
    Optional<Pair> refs = bothHosts(repoId);
    if (refs.isEmpty()) {
      return Outcome.AGREED;
    }
    Optional<Side> empty = seedTarget(refs.get());
    if (empty.isPresent()) {
      return seed(repoId, empty.get(), refs.get()).getOrDefault(Outcome.COPIED, 0) > 0
          ? Outcome.COPIED
          : Outcome.RETRY_LATER;
    }
    return syncOne(repoId, ref, refs.get());
  }

  /** Every branch and tag of one repository. */
  public Map<Outcome, Integer> syncRepository(String repoId) throws IOException {
    Map<Outcome, Integer> counts = new EnumMap<>(Outcome.class);
    Optional<Pair> refs = bothHosts(repoId);
    if (refs.isEmpty()) {
      return counts;
    }
    Optional<Side> empty = seedTarget(refs.get());
    if (empty.isPresent()) {
      return seed(repoId, empty.get(), refs.get());
    }
    Set<String> names = new TreeSet<>(refs.get().java().refs().keySet());
    names.addAll(refs.get().go().refs().keySet());
    for (String ref : names) {
      Outcome outcome =
          ref.startsWith(MAINTENANCE_PREFIX) ? Outcome.SKIPPED : syncOne(repoId, ref, refs.get());
      counts.merge(outcome, 1, Integer::sum);
    }
    return counts;
  }

  /** Every repository either host stores. The first run copies them all. */
  public Map<Outcome, Integer> reconcile() throws IOException {
    Set<String> repos = new TreeSet<>(admin.list(Side.JAVA));
    repos.addAll(admin.list(Side.GO));
    Map<Outcome, Integer> counts = new EnumMap<>(Outcome.class);
    int failed = 0;
    for (String repoId : repos) {
      try {
        syncRepository(repoId).forEach((outcome, n) -> counts.merge(outcome, n, Integer::sum));
      } catch (IOException | RuntimeException e) {
        failed++;
        LOG.warnf("githost sync: could not reconcile %s: %s", repoId, e.toString());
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

  /** Both hosts' refs, creating the repository where only one host stores it; empty for neither. */
  private Optional<Pair> bothHosts(String repoId) throws IOException {
    GitMirror.Refs java = git.refs(Side.JAVA, repoId);
    GitMirror.Refs go = git.refs(Side.GO, repoId);
    if (!java.exists() && !go.exists()) {
      return Optional.empty();
    }
    if (!java.exists()) {
      provision(Side.GO, Side.JAVA, repoId);
      java = git.refs(Side.JAVA, repoId);
    } else if (!go.exists()) {
      provision(Side.JAVA, Side.GO, repoId);
      go = git.refs(Side.GO, repoId);
    }
    return Optional.of(new Pair(java, go));
  }

  private void provision(Side from, Side to, String repoId) throws IOException {
    String defaultBranch = admin.defaultBranch(from, repoId).orElse("main");
    admin.create(to, repoId, defaultBranch);
    Optional<HostAdmin.Names> names = admin.names(from, repoId);
    if (names.isPresent()) {
      admin.putNames(to, repoId, names.get());
    }
    LOG.infof("githost sync: created %s on the %s githost", repoId, to.wire());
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
  private Map<Outcome, Integer> seed(String repoId, Side target, Pair refs) throws IOException {
    Map<String, ObjectId> source = syncable(refs.of(target.other()));
    git.fetch(target.other(), repoId, source.keySet());
    List<GitMirror.Update> updates = new ArrayList<>();
    source.forEach((ref, id) -> updates.add(new GitMirror.Update(ref, id, null)));
    Map<String, RemoteRefUpdate> result = git.push(target, repoId, updates, List.of(SYNC_OPTION));
    Map<Outcome, Integer> counts = new EnumMap<>(Outcome.class);
    for (Map.Entry<String, ObjectId> entry : source.entrySet()) {
      RemoteRefUpdate update = result.get(entry.getKey());
      RemoteRefUpdate.Status status =
          update == null ? RemoteRefUpdate.Status.NOT_ATTEMPTED : update.getStatus();
      if (status == RemoteRefUpdate.Status.OK || status == RemoteRefUpdate.Status.UP_TO_DATE) {
        state.agreed(repoId, entry.getKey(), entry.getValue().name());
        counts.merge(Outcome.COPIED, 1, Integer::sum);
      } else {
        LOG.warnf(
            "githost sync: first copy of %s to the %s githost: %s %s %s",
            repoId, target.wire(), entry.getKey(), status, update == null ? "" : update.getMessage());
        counts.merge(Outcome.RETRY_LATER, 1, Integer::sum);
      }
    }
    LOG.infof("githost sync: first copy of %s to the %s githost: %s", repoId, target.wire(), counts);
    return counts;
  }

  private Outcome syncOne(String repoId, String ref, Pair refs) throws IOException {
    ObjectId java = refs.java().get(ref);
    ObjectId go = refs.go().get(ref);
    if (Objects.equals(java, go)) {
      state.agreed(repoId, ref, name(java));
      return Outcome.AGREED;
    }
    boolean derived = ref.startsWith(DERIVED_PREFIX);
    Optional<SyncState.Conflict> known =
        derived ? Optional.empty() : state.conflict(repoId, ref);
    if (known.isPresent()
        && Objects.equals(known.get().javaSha(), name(java))
        && Objects.equals(known.get().goSha(), name(go))) {
      return Outcome.KNOWN_CONFLICT;
    }
    ObjectId base = state.base(repoId, ref).map(GithostSync::id).orElse(null);
    if (java != null) {
      git.fetch(Side.JAVA, repoId, List.of(ref));
    }
    if (go != null) {
      git.fetch(Side.GO, repoId, List.of(ref));
    }

    Side target;
    if (base != null && Objects.equals(java, base)) {
      target = Side.JAVA;
    } else if (base != null && Objects.equals(go, base)) {
      target = Side.GO;
    } else if (java == null || go == null) {
      if (base != null) {
        return conflict(
            derived, repoId, ref, java, go, "deleted on one host and moved on the other");
      }
      target = java == null ? Side.JAVA : Side.GO;
    } else if (ref.startsWith(Constants.R_TAGS)) {
      return conflict(repoId, ref, java, go, "the tag has a different value on each host");
    } else if (git.isAncestor(repoId, java, go)) {
      target = Side.JAVA;
    } else if (git.isAncestor(repoId, go, java)) {
      target = Side.GO;
    } else {
      return conflict(
          derived, repoId, ref, java, go, "the branch has diverged between the two hosts");
    }

    ObjectId value = refs.of(target.other()).get(ref);
    ObjectId current = refs.of(target).get(ref);
    String head = refs.of(target).head();
    List<String> options =
        ref.equals(head == null ? Constants.R_HEADS + "main" : head)
            ? List.of(SYNC_OPTION, RELEASE_OPTION)
            : List.of(SYNC_OPTION);
    Map<String, RemoteRefUpdate> result =
        git.push(
            target, repoId, List.of(new GitMirror.Update(ref, value, current, derived)), options);
    RemoteRefUpdate update = result.get(ref);
    RemoteRefUpdate.Status status =
        update == null ? RemoteRefUpdate.Status.NOT_ATTEMPTED : update.getStatus();
    switch (status) {
      case OK, UP_TO_DATE -> {
        state.agreed(repoId, ref, name(value));
        LOG.infof(
            "githost sync: %s %s on the %s githost: %s",
            repoId, ref, target.wire(), value == null ? "deleted" : value.name());
        return Outcome.COPIED;
      }
      case NON_EXISTING -> {
        state.agreed(repoId, ref, null);
        return Outcome.COPIED;
      }
      case REJECTED_REMOTE_CHANGED, NOT_ATTEMPTED, AWAITING_REPORT -> {
        // The host moved while we looked, or never answered: the next event or reconcile decides.
        LOG.infof("githost sync: %s %s on the %s githost: %s", repoId, ref, target.wire(), status);
        return Outcome.RETRY_LATER;
      }
      default -> {
        String message =
            update == null || update.getMessage() == null ? "" : ": " + update.getMessage();
        return conflict(
            derived,
            repoId,
            ref,
            java,
            go,
            "the " + target.wire() + " githost refused the copy (" + status + message + ")");
      }
    }
  }

  /**
   * A conflict, or for a release backing branch ({@link #DERIVED_PREFIX}) a wait: no ticket and no
   * record, because its next fold rebuilds it and the next event or reconcile copies that.
   */
  private Outcome conflict(
      boolean derived, String repoId, String ref, ObjectId java, ObjectId go, String reason) {
    if (derived) {
      LOG.infof(
          "githost sync: %s %s waits, no ticket for a release branch: %s", repoId, ref, reason);
      return Outcome.RETRY_LATER;
    }
    return conflict(repoId, ref, java, go, reason);
  }

  private Outcome conflict(String repoId, String ref, ObjectId java, ObjectId go, String reason) {
    String projectId = projectOf(repoId);
    LOG.warnf("githost sync conflict: %s %s: %s", repoId, ref, reason);
    String ticket = conflicts.report(projectId, repoId, ref, name(java), name(go), reason);
    if (ticket != null || projectId == null) {
      // Recorded, so it is reported once and left alone. A ticket that could not be filed is not
      // recorded, so the next reconcile tries again.
      state.conflicted(repoId, ref, name(java), name(go), reason, ticket);
    }
    return Outcome.CONFLICT;
  }

  private String projectOf(String repoId) {
    for (Side side : Side.values()) {
      try {
        Optional<HostAdmin.Names> names = admin.names(side, repoId);
        if (names.isPresent() && names.get().projectId() != null) {
          return names.get().projectId();
        }
      } catch (IOException e) {
        LOG.debugf("githost sync: no names for %s on %s: %s", repoId, side.wire(), e);
      }
    }
    return null;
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

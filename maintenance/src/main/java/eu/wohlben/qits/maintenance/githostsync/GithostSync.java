package eu.wohlben.qits.maintenance.githostsync;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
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
 * other is fast-forwarded. An event passes the value its ref had before ({@code hint}), which stands
 * in for a base the store does not hold yet: that is what makes a delete on one host a delete on the
 * other, rather than a copy back.
 *
 * <p><b>It never forces.</b> Every push names the value it expects to replace. Anything else — two
 * branches that diverged, a tag with two values, a ref deleted on one host and moved on the other,
 * or a push the host refused (the hosts refuse the sync a non-fast-forward, a moved tag and a delete
 * of a protected ref) — is a CONFLICT: reported once ({@link ConflictReporter}), never retried, and
 * left alone until either value changes.
 *
 * <p><b>An echo is a no-op.</b> The push to the second host makes that host publish its own event.
 * When it arrives both hosts are equal, so the sync records the base and pushes nothing, and the two
 * directions do not loop.
 *
 * <p>A repository one host does not store yet is first created there through the storage scheme,
 * with the other host's default branch and names ({@link HostAdmin}).
 */
public class GithostSync {

  private static final Logger LOG = Logger.getLogger(GithostSync.class);

  /** What one ref came to. */
  public enum Outcome {
    AGREED,
    COPIED,
    CONFLICT,
    KNOWN_CONFLICT,
    RETRY_LATER
  }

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

  /**
   * One ref, after an event.
   *
   * @param ref the full ref name
   * @param hint the ref's value before the event on the host that published it, or null
   */
  public Outcome syncRef(String repoId, String ref, String hint) throws IOException {
    Optional<Pair> refs = bothHosts(repoId);
    if (refs.isEmpty()) {
      return Outcome.AGREED;
    }
    return syncOne(repoId, ref, refs.get(), hint);
  }

  /** Every branch and tag of one repository. */
  public Map<Outcome, Integer> syncRepository(String repoId) throws IOException {
    Map<Outcome, Integer> counts = new java.util.EnumMap<>(Outcome.class);
    Optional<Pair> refs = bothHosts(repoId);
    if (refs.isEmpty()) {
      return counts;
    }
    Set<String> names = new TreeSet<>(refs.get().java().refs().keySet());
    names.addAll(refs.get().go().refs().keySet());
    for (String ref : names) {
      counts.merge(syncOne(repoId, ref, refs.get(), null), 1, Integer::sum);
    }
    return counts;
  }

  /** Every repository either host stores. The first run copies them all. */
  public Map<Outcome, Integer> reconcile() throws IOException {
    Set<String> ids = new TreeSet<>(admin.list(Side.JAVA));
    ids.addAll(admin.list(Side.GO));
    Map<Outcome, Integer> counts = new java.util.EnumMap<>(Outcome.class);
    int failed = 0;
    for (String id : ids) {
      try {
        syncRepository(id).forEach((outcome, n) -> counts.merge(outcome, n, Integer::sum));
      } catch (IOException | RuntimeException e) {
        failed++;
        LOG.warnf("githost sync: could not reconcile %s: %s", id, e.toString());
      }
    }
    LOG.infof(
        "githost sync: reconciled %d repositories (%d failed): %s", ids.size(), failed, counts);
    return counts;
  }

  private record Pair(GitMirror.Refs java, GitMirror.Refs go) {
    ObjectId on(Side side, String ref) {
      return (side == Side.JAVA ? java : go).get(ref);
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

  private Outcome syncOne(String repoId, String ref, Pair refs, String hint) throws IOException {
    ObjectId java = refs.java().get(ref);
    ObjectId go = refs.go().get(ref);
    if (Objects.equals(java, go)) {
      state.agreed(repoId, ref, name(java));
      return Outcome.AGREED;
    }
    Optional<SyncState.Conflict> known = state.conflict(repoId, ref);
    if (known.isPresent()
        && Objects.equals(known.get().javaSha(), name(java))
        && Objects.equals(known.get().goSha(), name(go))) {
      return Outcome.KNOWN_CONFLICT;
    }
    ObjectId base =
        state.base(repoId, ref).or(() -> Optional.ofNullable(hint)).map(GithostSync::id).orElse(null);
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
        return conflict(repoId, ref, java, go, "deleted on one host and moved on the other");
      }
      target = java == null ? Side.JAVA : Side.GO;
    } else if (ref.startsWith(Constants.R_TAGS)) {
      return conflict(repoId, ref, java, go, "the tag has a different value on each host");
    } else if (git.isAncestor(repoId, java, go)) {
      target = Side.JAVA;
    } else if (git.isAncestor(repoId, go, java)) {
      target = Side.GO;
    } else {
      return conflict(repoId, ref, java, go, "the branch has diverged between the two hosts");
    }

    ObjectId value = refs.on(target.other(), ref);
    ObjectId current = refs.on(target, ref);
    Map<String, RemoteRefUpdate.Status> result =
        git.push(target, repoId, List.of(new GitMirror.Update(ref, value, current)));
    RemoteRefUpdate.Status status = result.getOrDefault(ref, RemoteRefUpdate.Status.NOT_ATTEMPTED);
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
        return conflict(
            repoId,
            ref,
            java,
            go,
            "the " + target.wire() + " githost refused the copy (" + status + ")");
      }
    }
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
    return ObjectId.isId(sha) && !ObjectId.zeroId().name().equals(sha) ? ObjectId.fromString(sha) : null;
  }
}

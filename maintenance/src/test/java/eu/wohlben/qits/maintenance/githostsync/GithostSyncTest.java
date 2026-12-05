package eu.wohlben.qits.maintenance.githostsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.maintenance.githostsync.GithostSync.Outcome;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * TEMPORARY (qits-3140, removed in qits-3158): the githost sync against two local "hosts" — bare
 * repositories on disk, reached over JGit's file transport, so the git half is real.
 */
class GithostSyncTest {

  private static final String REPO = "0f6c1a52-3c1e-4c1b-9d0a-6d1e7f8a9b0c";

  private static final String MAIN = "refs/heads/main";

  @TempDir Path root;

  private FakeAdmin admin;

  private MemoryState state;

  private final List<String> reported = new ArrayList<>();

  /** Each push's ref and options, as {@code <ref> [options]}. */
  private final List<String> pushes = new ArrayList<>();

  private int pushCalls;

  private GithostSync sync;

  @BeforeEach
  void setUp() {
    admin = new FakeAdmin();
    state = new MemoryState();
    // The file transport takes no push options, so the mirror drops them and this records them.
    GitMirror mirror =
        new GitMirror(
            root.resolve("mirror"), (side, id) -> host(side).toUri().toString(), null, false) {
          @Override
          public Map<String, org.eclipse.jgit.transport.RemoteRefUpdate> push(
              Side side, String repoId, List<GitMirror.Update> updates, List<String> options)
              throws IOException {
            pushCalls++;
            updates.forEach(update -> pushes.add(update.ref() + " " + options));
            return super.push(side, repoId, updates, options);
          }
        };
    sync =
        new GithostSync(
            mirror,
            admin,
            state,
            (project, repo, ref, java, go, reason) -> {
              reported.add(ref + ": " + reason);
              return "qits-1";
            });
  }

  @Test
  void theFirstRunCopiesEveryRef() throws Exception {
    createHost(Side.JAVA);
    createHost(Side.GO);
    RevCommit first = commit(Side.JAVA, MAIN, "first");
    tag(Side.JAVA, "refs/tags/v1", first);

    reconcile();

    assertEquals(first, ref(Side.GO, MAIN));
    assertEquals(first, ref(Side.GO, "refs/tags/v1"));
    // One push, so the hosts adopt the history unchecked, as written elsewhere.
    assertEquals(1, pushCalls);
    assertTrue(pushes.stream().allMatch(p -> p.contains("qits.sync")), pushes.toString());
  }

  /** Bump branches are copied too, and a rewritten one by force (qits-3140). */
  @Test
  void maintenanceBranchesAreCopiedAndARewrittenBumpByForce() throws Exception {
    createHost(Side.JAVA);
    createHost(Side.GO);
    RevCommit first = commit(Side.JAVA, MAIN, "first");
    String bump = "refs/heads/maintenance/automations/dependency-bump/r-1";
    String group = "refs/heads/maintenance/dependencies";
    commit(Side.JAVA, bump, "bump");
    commit(Side.JAVA, group, "group");
    reconcile();
    assertEquals(ref(Side.JAVA, bump), ref(Side.GO, bump));
    assertEquals(ref(Side.JAVA, group), ref(Side.GO, group));

    // The bump run rebuilds its branch from main.
    try (Repository repo = open(Side.JAVA)) {
      setRef(repo, bump, first);
    }
    RevCommit rebuilt = commit(Side.JAVA, bump, "bump rebuilt");

    assertEquals(Outcome.COPIED, sync.syncRef(REPO, bump));
    assertEquals(rebuilt, ref(Side.GO, bump));
    assertEquals(List.of(), reported);
  }

  /** qits-projects knows one githost only: the sync creates the repository the other lacks. */
  @Test
  void aRepositoryOnOneHostOnlyIsCreatedAndCopied() throws Exception {
    createHost(Side.JAVA);
    RevCommit first = commit(Side.JAVA, MAIN, "first");

    reconcile();

    assertTrue(Files.exists(host(Side.GO)));
    assertEquals(first, ref(Side.GO, MAIN));
    assertEquals(List.of(Side.GO), admin.created);
  }

  /** The default branch is pushed with -o qits.release, which its protection takes for a ff. */
  @Test
  void everyPushCarriesTheSyncOptionAndOnlyTheDefaultBranchTheReleaseOption() throws Exception {
    createHost(Side.JAVA);
    createHost(Side.GO);
    commit(Side.JAVA, MAIN, "first");
    reconcile();
    commit(Side.JAVA, MAIN, "second");
    commit(Side.JAVA, "refs/heads/feature", "feature");
    tag(Side.JAVA, "refs/tags/v1", ref(Side.JAVA, MAIN));
    pushes.clear();

    reconcile();

    assertTrue(pushes.contains(MAIN + " [qits.sync, qits.release]"), pushes.toString());
    assertTrue(pushes.contains("refs/heads/feature [qits.sync]"), pushes.toString());
    assertTrue(pushes.contains("refs/tags/v1 [qits.sync]"), pushes.toString());
  }

  @Test
  void aPushReachesTheOtherHostBothWaysAndItsEchoIsANoOp() throws Exception {
    createHost(Side.JAVA);
    createHost(Side.GO);
    RevCommit first = commit(Side.JAVA, MAIN, "first");
    reconcile();

    RevCommit second = commit(Side.JAVA, MAIN, "second");
    assertEquals(Outcome.COPIED, sync.syncRef(REPO, MAIN));
    assertEquals(second, ref(Side.GO, MAIN));
    // The Go host's own event for that push: both equal, nothing pushed.
    assertEquals(Outcome.AGREED, sync.syncRef(REPO, MAIN));

    RevCommit third = commit(Side.GO, MAIN, "third");
    assertEquals(Outcome.COPIED, sync.syncRef(REPO, MAIN));
    assertEquals(third, ref(Side.JAVA, MAIN));
  }

  @Test
  void aDeleteReachesTheOtherHost() throws Exception {
    createHost(Side.JAVA);
    createHost(Side.GO);
    RevCommit first = commit(Side.JAVA, MAIN, "first");
    commit(Side.JAVA, "refs/heads/feature", "feature");
    reconcile();
    ObjectId feature = ref(Side.JAVA, "refs/heads/feature");

    delete(Side.JAVA, "refs/heads/feature");
    assertEquals(Outcome.COPIED, sync.syncRef(REPO, "refs/heads/feature"));

    assertNull(ref(Side.GO, "refs/heads/feature"));
    assertEquals(first, ref(Side.GO, MAIN));
  }

  /** An event never authorises a delete: with no stored base, the one-sided ref is copied back. */
  @Test
  void withNoStoredBaseADeletedRefIsCopiedBackNeverDeleted() throws Exception {
    createHost(Side.JAVA);
    createHost(Side.GO);
    RevCommit feature = commit(Side.JAVA, "refs/heads/feature", "feature");
    copyRef(Side.JAVA, Side.GO, "refs/heads/feature");

    delete(Side.JAVA, "refs/heads/feature");
    assertEquals(Outcome.COPIED, sync.syncRef(REPO, "refs/heads/feature"));

    assertEquals(feature, ref(Side.GO, "refs/heads/feature"));
    assertEquals(feature, ref(Side.JAVA, "refs/heads/feature"));
  }

  /** A delete is copied only when the host that still has the ref holds the stored base. */
  @Test
  void aDeleteIsNotCopiedOverAMoveOnTheOtherHost() throws Exception {
    createHost(Side.JAVA);
    createHost(Side.GO);
    commit(Side.JAVA, MAIN, "first");
    commit(Side.JAVA, "refs/heads/feature", "feature");
    reconcile();
    RevCommit moved = commit(Side.GO, "refs/heads/feature", "moved on go");

    delete(Side.JAVA, "refs/heads/feature");
    assertEquals(Outcome.CONFLICT, sync.syncRef(REPO, "refs/heads/feature"));

    assertEquals(moved, ref(Side.GO, "refs/heads/feature"));
    assertEquals(1, reported.size(), reported.toString());
  }

  @Test
  void theMirrorNeverFollowsARedirect() throws Exception {
    createHost(Side.JAVA);
    createHost(Side.GO);
    commit(Side.JAVA, MAIN, "first");
    reconcile();

    try (Repository mirror =
        new FileRepositoryBuilder()
            .setGitDir(root.resolve("mirror").resolve(REPO + ".git").toFile())
            .setBare()
            .build()) {
      assertEquals("false", mirror.getConfig().getString("http", null, "followRedirects"));
    }
  }

  @Test
  void aBranchAheadOnOneHostIsFastForwardedWithNoBase() throws Exception {
    createHost(Side.JAVA);
    createHost(Side.GO);
    commit(Side.JAVA, MAIN, "first");
    copyRef(Side.JAVA, Side.GO, MAIN);
    RevCommit ahead = commit(Side.GO, MAIN, "ahead");

    reconcile();

    assertEquals(ahead, ref(Side.JAVA, MAIN));
  }

  @Test
  void aDivergedBranchIsAConflictReportedOnceAndNeverOverwritten() throws Exception {
    createHost(Side.JAVA);
    createHost(Side.GO);
    commit(Side.JAVA, MAIN, "first");
    reconcile();
    RevCommit java = commit(Side.JAVA, MAIN, "java");
    RevCommit go = commit(Side.GO, MAIN, "go");

    assertEquals(Outcome.CONFLICT, sync.syncRef(REPO, MAIN));
    reconcile();

    assertEquals(1, reported.size(), reported.toString());
    assertTrue(reported.get(0).startsWith(MAIN), reported.toString());
    assertEquals(java, ref(Side.JAVA, MAIN));
    assertEquals(go, ref(Side.GO, MAIN));
  }

  @Test
  void aRewriteOnOneHostIsNeverForcedOntoTheOther() throws Exception {
    createHost(Side.JAVA);
    createHost(Side.GO);
    RevCommit first = commit(Side.JAVA, MAIN, "first");
    commit(Side.JAVA, MAIN, "second");
    reconcile();
    ObjectId before = ref(Side.JAVA, MAIN);
    // A force-push on the Go host: main goes back to first and on in another direction.
    try (Repository repo = open(Side.GO)) {
      setRef(repo, MAIN, first);
    }
    commit(Side.GO, MAIN, "rewritten");

    assertEquals(Outcome.CONFLICT, sync.syncRef(REPO, MAIN));
    assertEquals(Outcome.KNOWN_CONFLICT, sync.syncRef(REPO, MAIN));

    assertEquals(before, ref(Side.JAVA, MAIN));
    assertEquals(1, reported.size(), reported.toString());
  }

  private static final String RELEASE = "refs/heads/release/qits-x-rr-1";

  /** Owner ruling: a release backing branch is rebuilt by force on each fold, and copied so. */
  @Test
  void aRefoldedReleaseBranchIsCopiedByForce() throws Exception {
    createHost(Side.JAVA);
    createHost(Side.GO);
    RevCommit first = commit(Side.JAVA, MAIN, "first");
    commit(Side.JAVA, RELEASE, "fold 1");
    reconcile();
    // qits-projects refolds: the backing branch starts again from main.
    try (Repository repo = open(Side.JAVA)) {
      setRef(repo, RELEASE, first);
    }
    RevCommit refold = commit(Side.JAVA, RELEASE, "fold 2");

    assertEquals(Outcome.COPIED, sync.syncRef(REPO, RELEASE));

    assertEquals(refold, ref(Side.GO, RELEASE));
    assertEquals(List.of(), reported);
  }

  /** The force carries a lease, and a release branch that moved on both hosts waits: no ticket. */
  @Test
  void aReleaseBranchMovedOnBothHostsWaitsWithNoTicket() throws Exception {
    createHost(Side.JAVA);
    createHost(Side.GO);
    RevCommit first = commit(Side.JAVA, MAIN, "first");
    commit(Side.JAVA, RELEASE, "fold 1");
    reconcile();
    try (Repository repo = open(Side.JAVA)) {
      setRef(repo, RELEASE, first);
    }
    commit(Side.JAVA, RELEASE, "fold 2 on java");
    RevCommit go = commit(Side.GO, RELEASE, "moved on go");

    assertEquals(Outcome.RETRY_LATER, sync.syncRef(REPO, RELEASE));

    assertEquals(go, ref(Side.GO, RELEASE));
    assertEquals(List.of(), reported);
  }

  /** A release branch's conflict recorded before the ruling does not hold it back. */
  @Test
  void aReleaseBranchConflictRecordedEarlierHeals() throws Exception {
    createHost(Side.JAVA);
    createHost(Side.GO);
    RevCommit first = commit(Side.JAVA, MAIN, "first");
    commit(Side.JAVA, RELEASE, "fold 1");
    reconcile();
    try (Repository repo = open(Side.JAVA)) {
      setRef(repo, RELEASE, first);
    }
    RevCommit refold = commit(Side.JAVA, RELEASE, "fold 2");
    state.conflicted(
        REPO.toString(), RELEASE, refold.name(), ref(Side.GO, RELEASE).name(), "old", "qits-9");

    assertEquals(Outcome.COPIED, sync.syncRef(REPO, RELEASE));
    assertEquals(refold, ref(Side.GO, RELEASE));
  }

  @Test
  void aTagWithTwoValuesIsAConflict() throws Exception {
    createHost(Side.JAVA);
    createHost(Side.GO);
    tag(Side.JAVA, "refs/tags/v1", commit(Side.JAVA, MAIN, "java"));
    tag(Side.GO, "refs/tags/v1", commit(Side.GO, MAIN, "go"));

    reconcile();

    assertTrue(reported.stream().anyMatch(line -> line.startsWith("refs/tags/v1")), reported.toString());
    assertFalse(ref(Side.JAVA, "refs/tags/v1").equals(ref(Side.GO, "refs/tags/v1")));
  }

  // --- the two hosts ----------------------------------------------------------------------------

  private Map<Outcome, Integer> reconcile() {
    try {
      return sync.reconcile();
    } catch (IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  private Path host(Side side) {
    return host(side, REPO);
  }

  private Path host(Side side, String repoId) {
    return root.resolve(side.wire()).resolve(repoId);
  }

  private void createHost(Side side) throws IOException {
    try (Repository repo = open(side)) {
      repo.create(true);
    }
  }

  private Repository open(Side side) throws IOException {
    return new FileRepositoryBuilder().setGitDir(host(side).toFile()).setBare().build();
  }

  private RevCommit commit(Side side, String ref, String message) throws Exception {
    try (Repository repo = open(side);
        Git git = new Git(repo)) {
      ObjectId parent = repo.resolve(ref);
      var inserter = repo.newObjectInserter();
      ObjectId tree = inserter.insert(new org.eclipse.jgit.lib.TreeFormatter());
      var builder = new org.eclipse.jgit.lib.CommitBuilder();
      builder.setTreeId(tree);
      if (parent != null) {
        builder.setParentId(parent);
      }
      PersonIdent who = new PersonIdent("test", "test@example.invalid");
      builder.setAuthor(who);
      builder.setCommitter(who);
      builder.setMessage(message);
      ObjectId id = inserter.insert(builder);
      inserter.flush();
      setRef(repo, ref, id);
      try (var walk = new org.eclipse.jgit.revwalk.RevWalk(repo)) {
        return walk.parseCommit(id);
      }
    }
  }

  private void tag(Side side, String ref, ObjectId target) throws IOException {
    try (Repository repo = open(side)) {
      setRef(repo, ref, target);
    }
  }

  private void copyRef(Side from, Side to, String ref) throws Exception {
    try (Repository target = open(to);
        Git git = new Git(target)) {
      git.fetch()
          .setRemote(host(from).toUri().toString())
          .setRefSpecs("+" + ref + ":" + ref)
          .call();
    }
  }

  private void delete(Side side, String ref) throws IOException {
    try (Repository repo = open(side)) {
      RefUpdate update = repo.updateRef(ref);
      update.setForceUpdate(true);
      update.delete();
    }
  }

  private ObjectId ref(Side side, String ref) throws IOException {
    try (Repository repo = open(side)) {
      return repo.resolve(ref);
    }
  }

  private static void setRef(Repository repo, String ref, ObjectId id) throws IOException {
    RefUpdate update = repo.updateRef(ref);
    update.setNewObjectId(id);
    update.setForceUpdate(true);
    update.update();
  }

  private final class FakeAdmin implements HostAdmin {

    final List<Side> created = new ArrayList<>();

    @Override
    public List<String> list(Side side) throws IOException {
      Path dir = root.resolve(side.wire());
      if (!Files.isDirectory(dir)) {
        return List.of();
      }
      try (Stream<Path> repos = Files.list(dir)) {
        return repos.map(path -> path.getFileName().toString()).toList();
      }
    }

    @Override
    public Optional<String> defaultBranch(Side side, String repoId) {
      return Files.exists(host(side, repoId)) ? Optional.of("main") : Optional.empty();
    }

    @Override
    public void create(Side side, String repoId, String defaultBranch) throws IOException {
      created.add(side);
      try (Repository repo =
          new FileRepositoryBuilder().setGitDir(host(side, repoId).toFile()).setBare().build()) {
        repo.create(true);
      }
    }

    @Override
    public Optional<Names> names(Side side, String repoId) {
      return Optional.of(new Names("project-1", "{\"projectId\":\"project-1\"}"));
    }

    @Override
    public void putNames(Side side, String repoId, Names names) {}
  }

  private static final class MemoryState implements SyncState {

    private final Map<String, String> bases = new HashMap<>();

    private final Map<String, Conflict> conflicts = new HashMap<>();

    @Override
    public Optional<String> base(String repoId, String ref) {
      return Optional.ofNullable(bases.get(repoId + " " + ref));
    }

    @Override
    public void agreed(String repoId, String ref, String sha) {
      conflicts.remove(repoId + " " + ref);
      if (sha == null) {
        bases.remove(repoId + " " + ref);
      } else {
        bases.put(repoId + " " + ref, sha);
      }
    }

    @Override
    public Optional<Conflict> conflict(String repoId, String ref) {
      return Optional.ofNullable(conflicts.get(repoId + " " + ref));
    }

    @Override
    public void conflicted(
        String repoId, String ref, String javaSha, String goSha, String reason, String ticket) {
      conflicts.put(repoId + " " + ref, new Conflict(javaSha, goSha));
    }
  }
}

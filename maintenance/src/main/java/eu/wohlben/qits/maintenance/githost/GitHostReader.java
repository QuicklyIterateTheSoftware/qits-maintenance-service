package eu.wohlben.qits.maintenance.githost;

import com.fasterxml.jackson.databind.JsonNode;
import eu.wohlben.qits.maintenance.peer.PeerAnswer;
import eu.wohlben.qits.maintenance.peer.PeerCall;
import eu.wohlben.qits.maintenance.peer.PeerClient;
import eu.wohlben.qits.maintenance.peer.PeerTarget;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Files and directories from qits-githost, read at one revision.
 *
 * <p><b>The model is qits-ci's {@code HttpGitConfigSource}</b> and so is the reason for it: the git
 * host answers "no such revision" and "no such path" with the same bare 404, so a 404 on a file is
 * followed by a listing of the repository root at that same revision. A root that answers means the
 * commit is there and the file is not — ABSENT. A root that 404s means the commit itself is not
 * there — GONE.
 *
 * <p><b>The routes are name-addressed</b>, {@code /git/<project>/<repo>/…}, which is the scheme the
 * repository-identity ruling makes the only clone URL. The id-addressed scheme beside it is
 * qits-projects' own and is refused to anyone else. The one exception is {@link #contains}, a REST
 * primitive that exists only under the storage id.
 *
 * <p><b>A revision is one path segment</b>, so a slash in a branch name is percent-encoded. It
 * matters for {@code maintenance/dependencies}, which is exactly the shape of every branch this
 * service reads.
 */
@ApplicationScoped
public class GitHostReader {

  /** The header every tree and blob answer carries: the commit the revision resolved to. It is
   * deliberately not an {@code X-Qits-*} name — the gateway strips that prefix. */
  public static final String COMMIT_SHA_HEADER = "Git-Commit-Sha";

  /** The git host refuses a blob past 8 MiB; nothing this service reads is near it, and a manifest
   * that is would be a repository problem rather than a limit to raise. */
  public static final int MAX_FILE_BYTES = 8 * 1024 * 1024;

  @Inject PeerClient peers;

  /** Null outside CDI (a hand-built reader in a test): then today's githost. */
  @Inject GithostGoSwitch goSwitch;

  /**
   * A GET on the git host the {@code githost-go-api-reads} toggle picks (epic qits-3133; removed by
   * qits-3168). Off, or the toggle unreadable: today's {@link PeerTarget#GITHOST}, unchanged.
   */
  private PeerAnswer read(String route) {
    Optional<String> go =
        goSwitch == null ? Optional.empty() : goSwitch.goBase(GithostGoSwitch.API_READS);
    if (go.isPresent()) {
      return peers.send(new PeerCall("GET", go.get() + route, null));
    }
    return peers.get(PeerTarget.GITHOST, route).answer();
  }

  /**
   * The commit a revision resolves to, proved by reading the repository's root tree.
   *
   * <p>This is the FIRST call of every repository's scan and the only one that resolves a branch.
   * Every manifest read afterwards names the sha, so the whole inventory of one repository is a
   * snapshot of one tree.
   */
  public TreeLookup head(String project, String repository, String revision) {
    return tree(project, repository, revision, "");
  }

  /** One directory listing. An empty path is the repository root. */
  public TreeLookup tree(String project, String repository, String revision, String path) {
    return listing(project, repository, revision, path, treePath(project, repository, revision, path));
  }

  /** What a tree route takes to answer every entry under the directory rather than its children. */
  public static final String RECURSIVE_QUERY = "?recursive=true";

  /**
   * <b>The whole tree under the repository root, in ONE call</b> (qits-1258) — {@code GET
   * /git/<project>/<repo>/tree/<rev>?recursive=true}, answered with a top-level {@code "recursive":
   * true} and every blob and gitlink under the root, each entry carrying its {@code path} beside
   * {@code name}, {@code type} and, for a gitlink, {@code sha} and {@code mode}.
   *
   * <p><b>Why one call</b>: the wrapper's estate pins used to list every component directory one
   * call at a time, for every source branch — hundreds of reads per settle — and a nine-branch
   * request queued the git host behind it until no request on the estate could be settled inside
   * qits-projects' timeout.
   *
   * <p><b>Read {@link TreeLookup#recursive()} before believing the entries are all of them.</b> A git
   * host that predates the parameter ignores it and answers the root's own listing, with no {@code
   * "recursive"} field; that answer is passed back as an ordinary FOUND listing of the root, so the
   * caller can fall back to the per-directory listings rather than read "absent" into every path
   * below the root.
   */
  public TreeLookup recursiveTree(String project, String repository, String revision) {
    return listing(
        project, repository, revision, "",
        treePath(project, repository, revision, "") + RECURSIVE_QUERY);
  }

  private TreeLookup listing(
      String project, String repository, String revision, String path, String route) {
    PeerAnswer answer = read(route);
    if (answer.ok()) {
      Optional<String> sha = answer.header(COMMIT_SHA_HEADER);
      if (sha.isEmpty() || sha.get().isBlank()) {
        // A 200 with no sha is not an answer about a revision: nothing read at it could be pinned
        // to a commit, and a scan that recorded pins with no sha would be an inventory of nothing
        // in particular.
        return TreeLookup.unreachable(
            "the git host answered a tree of " + repository + " with no " + COMMIT_SHA_HEADER);
      }
      JsonNode body = answer.json();
      boolean recursive =
          body != null && body.hasNonNull("recursive") && body.get("recursive").asBoolean(false);
      return recursive
          ? TreeLookup.foundRecursive(sha.get(), entries(body))
          : TreeLookup.found(sha.get(), entries(body));
    }
    if (!answer.notFound()) {
      return TreeLookup.unreachable(
          "the git host could not list " + repository + "/" + path + ": " + answer.failure());
    }
    // 404 on the ROOT of a repository is the revision, not the path — there is no path left to be
    // missing. Deeper, the second call tells them apart.
    if (path == null || path.isEmpty()) {
      return TreeLookup.gone();
    }
    return switch (rootStatus(project, repository, revision)) {
      case FOUND -> TreeLookup.absent();
      case GONE -> TreeLookup.gone();
      default -> TreeLookup.unreachable(
          "the git host could not be asked whether " + repository + " holds " + revision);
    };
  }

  /** The git host's ancestry door, under the repository's storage id. */
  public static final String REPOSITORIES_API = "/githost/api/repositories/";

  /**
   * What the ancestry door answered.
   *
   * @param contains whether {@code commit} is reachable from {@code in}, or null when unanswered
   * @param error why it was not answered, or null
   */
  public record Containment(Boolean contains, String error) {

    public boolean readable() {
      return contains != null;
    }
  }

  /**
   * Whether {@code commit} is an ancestor of (or equal to) {@code in} — {@code GET
   * /githost/api/repositories/{repoId}/contains?commit=&in=}, answering {@code {"repoId", "commit",
   * "in", "contains"}}.
   *
   * <p><b>Addressed by STORAGE ID, unlike every other read here.</b> The door is one of the git
   * host's REST primitives and has no name-addressed twin; its {@code repoId} is the id qits-projects
   * mints a repository's storage under, which is the same row id the catalog answers and this
   * service keeps as {@code mt_repository.catalog_id} — the address the release ask already uses.
   * The door admits {@code qits:system}, which is what {@link PeerClient} presents.
   *
   * <p><b>A 404 is a FAILED answer and never a false.</b> It is {@code no-such-repository} or
   * {@code no-such-commit}: a fact about the question, not an answer to it. Only a 200 carrying a
   * boolean is read as one.
   */
  public Containment contains(String repoId, String commit, String in) {
    if (repoId == null || repoId.isBlank() || commit == null || in == null) {
      return new Containment(null, "nothing to ask the git host about");
    }
    String path =
        REPOSITORIES_API
            + encode(repoId)
            + "/contains?commit="
            + encode(commit)
            + "&in="
            + encode(in);
    PeerAnswer answer = read(path);
    if (!answer.ok()) {
      return new Containment(
          null,
          "the git host could not say whether " + commit + " is in " + in + ": " + answer.failure());
    }
    JsonNode body = answer.json();
    if (body == null || !body.hasNonNull("contains") || !body.get("contains").isBoolean()) {
      return new Containment(
          null, "the git host answered a containment read with no answer: " + answer.body());
    }
    return new Containment(body.get("contains").asBoolean(), null);
  }

  private static String encode(String value) {
    return java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8);
  }

  /** One file, as text. */
  public FileLookup blob(String project, String repository, String revision, String path) {
    PeerAnswer answer = read(blobPath(project, repository, revision, path));
    if (answer.ok()) {
      String content = answer.body();
      if (content == null) {
        return FileLookup.invalid(path + " is larger than this service reads");
      }
      return FileLookup.found(content);
    }
    if (answer.httpStatus() != null && answer.httpStatus() == 413) {
      return FileLookup.invalid(path + " is larger than the git host serves");
    }
    if (!answer.notFound()) {
      return FileLookup.unreachable(
          "the git host could not serve " + repository + "/" + path + ": " + answer.failure());
    }
    return switch (rootStatus(project, repository, revision)) {
      case FOUND -> FileLookup.absent();
      case GONE -> FileLookup.gone();
      default -> FileLookup.unreachable(
          "the git host could not be asked whether " + repository + " holds " + revision);
    };
  }

  /**
   * The second call: does this repository hold this revision at all?
   *
   * <p>It reads the ROOT tree, which every commit has, so the only thing it can be missing is the
   * commit.
   */
  private FileLookup.Status rootStatus(String project, String repository, String revision) {
    PeerAnswer answer = read(treePath(project, repository, revision, ""));
    if (answer.ok()) {
      return FileLookup.Status.FOUND;
    }
    if (answer.notFound()) {
      return FileLookup.Status.GONE;
    }
    return FileLookup.Status.UNREACHABLE;
  }

  static String treePath(String project, String repository, String revision, String path) {
    String base = "/git/" + project + "/" + repository + "/tree/" + encodeRevision(revision);
    return path == null || path.isEmpty() ? base : base + "/" + path;
  }

  static String blobPath(String project, String repository, String revision, String path) {
    return "/git/" + project + "/" + repository + "/blob/" + encodeRevision(revision) + "/" + path;
  }

  /** A revision is ONE path segment on this route, so a slashy branch has to be encoded. Every
   * branch this service reads is {@code maintenance/<group>}. */
  static String encodeRevision(String revision) {
    return revision.replace("/", "%2F");
  }

  /** One optional textual field of a tree entry, null when the host does not report it. */
  private static String text(JsonNode entry, String field) {
    JsonNode value = entry.get(field);
    return value != null && value.isTextual() && !value.asText().isBlank() ? value.asText() : null;
  }

  private static List<TreeLookup.TreeEntry> entries(JsonNode body) {
    List<TreeLookup.TreeEntry> entries = new ArrayList<>();
    if (body == null || !body.hasNonNull("entries") || !body.get("entries").isArray()) {
      return entries;
    }
    for (JsonNode entry : body.get("entries")) {
      JsonNode name = entry.get("name");
      JsonNode type = entry.get("type");
      if (name != null && name.isTextual() && type != null && type.isTextual()) {
        // `mode` and `sha` are OPTIONAL, and a host that answers neither is the shipped one: the
        // two-field listing has been the contract since this reader was written. They are read
        // rather than required so a git host that starts reporting them arms the gitlink half
        // without a second release here — and so that until it does, no gitlink is pinned at a sha
        // this service made up. See TreeLookup.TreeEntry.
        // `path` is a recursive listing's (qits-1258): where the entry sits under the listed
        // directory. A plain listing carries none, and the name is the whole of it there.
        entries.add(
            new TreeLookup.TreeEntry(
                name.asText(),
                type.asText(),
                text(entry, "mode"),
                text(entry, "sha"),
                text(entry, "path")));
      }
    }
    return entries;
  }
}

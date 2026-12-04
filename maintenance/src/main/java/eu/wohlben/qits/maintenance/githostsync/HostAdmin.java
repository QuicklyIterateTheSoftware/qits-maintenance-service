package eu.wohlben.qits.maintenance.githostsync;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

/**
 * TEMPORARY (qits-3140, removed in qits-3158): the git hosts' storage scheme, as far as the sync
 * needs it. The Java githost's routes; the Go githost serves the same ones (REST parity, qits-3139).
 *
 * <ul>
 *   <li>{@code GET /git} — every repository id the host stores.
 *   <li>{@code GET /git/<repoId>} — {@code defaultBranch}; 404 when not stored.
 *   <li>{@code PUT /git/<repoId>} {@code {"defaultBranch"}} — create, idempotent.
 *   <li>{@code GET}/{@code PUT /git/<repoId>/names} — the name index entry, copied verbatim.
 * </ul>
 */
public interface HostAdmin {

  /** A repository's names as a host holds them: the raw JSON the names door answers. */
  record Names(String projectId, String json) {}

  /** Every repository id one host stores. */
  List<String> list(Side side) throws IOException;

  /** The repository's default branch on one host, or empty when it does not store it. */
  Optional<String> defaultBranch(Side side, String repoId) throws IOException;

  void create(Side side, String repoId, String defaultBranch) throws IOException;

  Optional<Names> names(Side side, String repoId) throws IOException;

  void putNames(Side side, String repoId, Names names) throws IOException;
}

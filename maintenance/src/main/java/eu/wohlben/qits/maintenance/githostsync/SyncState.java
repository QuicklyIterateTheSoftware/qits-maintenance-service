package eu.wohlben.qits.maintenance.githostsync;

import java.util.Optional;

/** TEMPORARY (qits-3140, removed in qits-3158): what the githost sync remembers. See V35. */
public interface SyncState {

  /** A conflict as recorded: the two values it was found at. */
  record Conflict(String javaSha, String goSha) {}

  /** The value the ref last had on both hosts at once. */
  Optional<String> base(String repoId, String ref);

  /** Both hosts hold {@code sha} for the ref, or neither holds it ({@code sha} null). */
  void agreed(String repoId, String ref, String sha);

  Optional<Conflict> conflict(String repoId, String ref);

  void conflicted(
      String repoId, String ref, String javaSha, String goSha, String reason, String ticket);
}

package eu.wohlben.qits.maintenance.manifest;

/**
 * <b>Whether a live repository is owed dependency bumps</b> (qits-1784, updated qits-3743).
 *
 * <p>Decided solely by {@code dependency-bumps} in {@link GroupConfig#PATH} ({@code
 * .config/qits/maintenance.yml}): {@code false} switches bumps off for a live repository; absent or
 * {@code true} keeps them on. Archiving is now a catalog-level state ({@code
 * RepositoryStatus.ARCHIVED}, qits-3743) rather than a {@code repository.yml} flag.
 *
 * <p><b>Off is not a status.</b> The repository row stays OK and its pins are still read, stored and
 * served — the artifact GC's keep-set and the dependency page need them whether or not anything is
 * bumped. What it changes is that the dispatcher skips the row, the {@code dependency-bump}
 * automation plans nothing at its folds, and a main-only request this service already opened for it
 * is withdrawn.
 *
 * @param on whether bumps are dispatched and planned for this repository
 * @param reason {@link #SWITCH} when off, null when on — the short word stored on {@code
 *     mt_repository.dependency_bumps_reason}
 */
public record DependencyBumps(boolean on, String reason) {

  /** Off because {@code dependency-bumps: false} says so. */
  public static final String SWITCH = "switch";

  /** What a repository that says nothing gets — and what an unusable read carries. */
  public static final DependencyBumps ON = new DependencyBumps(true, null);

  /**
   * The effective rule for a live repository.
   *
   * @param dependencyBumps the {@code dependency-bumps} switch, or null when it is not set
   */
  public static DependencyBumps of(Boolean dependencyBumps) {
    return Boolean.FALSE.equals(dependencyBumps) ? new DependencyBumps(false, SWITCH) : ON;
  }

  /** The decision a row stored, read back. */
  public static DependencyBumps stored(boolean on, String reason) {
    if (on) {
      return ON;
    }
    return new DependencyBumps(false, SWITCH);
  }

  /** Why the bumps are off, as a sentence for a log line or a withdrawal; null when they are on. */
  public String sentence() {
    if (on) {
      return null;
    }
    return GroupConfig.PATH + " sets `dependency-bumps: false`";
  }
}

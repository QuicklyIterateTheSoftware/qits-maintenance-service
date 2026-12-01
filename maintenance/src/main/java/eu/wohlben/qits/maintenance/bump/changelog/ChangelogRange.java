package eu.wohlben.qits.maintenance.bump.changelog;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The changelogs one change pulls in: the {@code changelog} field of a change on the {@code
 * MaintenanceBump} payload (epic qits-893).
 *
 * <p><b>It names changelogs and never carries one.</b> The payload reaches the bump step as a single
 * environment string, capped at about 128 KiB, and a twenty-dependency bump with several releases
 * each would cross it; {@code qits changelog bump-message} fetches each {@code
 * @changelog/<repository>} at each version from the docs store and composes the commit message.
 * Every changelog named here was proved to exist before the trigger was sent.
 *
 * @param repository the source repository — the docs site's second segment and the {@code ## }
 *     heading of the commit body
 * @param versions every release after the old pin up to and including the new one, oldest first in
 *     calver order; never empty. When the new pin failed for good, the last is the later release
 *     whose changelog carries the pin's commits (qits-1209)
 * @param releaseRequests version → the qualified id of the release request that cut it, as the docs
 *     listing names it (qits-2994); a version the listing names no request for is absent. Never
 *     sent: the payload's {@code changelog} field is {@code repository} and {@code versions} only
 */
public record ChangelogRange(
    String repository, List<String> versions, Map<String, String> releaseRequests) {

  public ChangelogRange {
    versions = versions == null ? List.of() : List.copyOf(versions);
    releaseRequests =
        releaseRequests == null
            ? Map.of()
            : Collections.unmodifiableMap(new LinkedHashMap<>(releaseRequests));
  }

  /** A range whose listing named no release request. */
  public ChangelogRange(String repository, List<String> versions) {
    this(repository, versions, Map.of());
  }
}

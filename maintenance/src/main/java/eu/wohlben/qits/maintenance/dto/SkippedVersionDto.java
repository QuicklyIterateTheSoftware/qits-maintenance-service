package eu.wohlben.qits.maintenance.dto;

import java.util.List;

/**
 * One release a moved pin pulled in, as its changelog and the docs listing name it (qits-2994).
 *
 * <p>Also the element of {@code mt_bump_dependency.versions}, which holds these as JSON text.
 *
 * @param version the release, a calver
 * @param releaseRequestQualifiedId the release request that cut it, as the docs listing's {@code
 *     release.request.qualified-id} spells it ({@code qits-platform-access-monorepo-rr-269}); null
 *     when the listing named none
 * @param tickets the tickets the last line of its {@code CHANGELOG.md} names, in that line's order;
 *     empty when the line is bare or the document could not be read
 * @param ticketsRead whether {@code CHANGELOG.md} was read and its last line parsed: false says
 *     {@code tickets} is unknown rather than empty
 */
public record SkippedVersionDto(
    String version, String releaseRequestQualifiedId, List<String> tickets, boolean ticketsRead) {

  public SkippedVersionDto {
    tickets = tickets == null ? List.of() : List.copyOf(tickets);
  }
}

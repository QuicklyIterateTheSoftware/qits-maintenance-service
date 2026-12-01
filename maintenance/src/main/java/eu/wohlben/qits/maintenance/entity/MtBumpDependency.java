package eu.wohlben.qits.maintenance.entity;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.util.UUID;

/**
 * One pin an {@link MtBump} moved, and the releases the move pulled in (V34, qits-2994).
 *
 * <p>Written when the bump's changelogs are proved, in the same pass, and replaced whole when the
 * dispatch is tried again. {@code GET /dependency-changes} reads it by the commit the bump pushed.
 */
@Entity
@Table(name = "mt_bump_dependency")
public class MtBumpDependency extends PanacheEntityBase {

  @Id public UUID id;

  @Column(name = "bump_id", nullable = false)
  public UUID bumpId;

  /** The change's place in the bump's change list, from 0. */
  @Column(nullable = false)
  public int position;

  @Column(nullable = false, length = 32)
  public String ecosystem;

  /** The manifest the pin is in; a gitlink's path for a gitlink. */
  @Column(name = "manifest_path", nullable = false, length = 512)
  public String manifestPath;

  @Column(nullable = false, length = 512)
  public String name;

  @Column(name = "from_version", length = 255)
  public String fromVersion;

  @Column(name = "to_version", nullable = false, length = 255)
  public String toVersion;

  /** The repository whose releases the range walks; null for a change with no changelog range. */
  @Column(name = "upstream_repository", length = 255)
  public String upstreamRepository;

  /**
   * The range as JSON text, oldest first: {@code [{version, releaseRequestQualifiedId, tickets,
   * ticketsRead}]}; {@code []} for a change with no range.
   */
  @Column(nullable = false, columnDefinition = "text")
  public String versions;
}

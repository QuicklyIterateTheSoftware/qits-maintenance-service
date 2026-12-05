package eu.wohlben.qits.maintenance.entity;

import eu.wohlben.qits.db.exposure.Technical;
import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

/**
 * <b>The pacts one release declared</b> (V36, qits-3183): the {@code contracts.pacts} keys of
 * {@code .config/qits/release.yml} at {@code refs/tags/<version>}, read once by {@code
 * control/ReleasedPactProviders} and never rewritten, since a tag never moves.
 *
 * <p>What it is for: {@code control/DeployedPacts} drops a deployed version whose own release no
 * longer declares the pact, which the sparse pact jars alone cannot tell.
 */
@Technical(
    reason =
        "A cache of the contracts.pacts keys each released tag's release.yml declares, written once"
            + " per (repository, version) and read only by DeployedPacts; the tag is the record.")
@Entity
@Table(name = "mt_release_pact_providers")
public class MtReleasePactProviders extends PanacheEntityBase {

  @Id public UUID id;

  /** The repository that released, as {@code mt_repository.name} spells it. */
  @Column(nullable = false, length = 255)
  public String repository;

  /** The released version, which is also the tag's name. */
  @Column(nullable = false, length = 255)
  public String version;

  /** Every provider the release declared a pact against, sorted, newline-joined; empty for none. */
  @Column(nullable = false, columnDefinition = "text")
  public String providers;

  @Column(name = "read_at", nullable = false)
  public Instant readAt;
}

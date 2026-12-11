package eu.wohlben.qits.maintenance.entity;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/** A held latest adoption answer, kept across restarts (qits-3653). */
@Entity
@Table(name = "mt_latest_adoption")
public class MtLatestAdoption extends PanacheEntityBase {

  /** {@code mt_repository.project}, or the empty string for every project. */
  @Id
  @Column(length = 255)
  public String project;

  /** {@code LatestAdoptionDto}, serialized. */
  @Column(nullable = false, columnDefinition = "text")
  public String answer;

  @Column(name = "computed_at", nullable = false)
  public Instant computedAt;
}

package eu.wohlben.qits.maintenance.health;

import eu.wohlben.qits.maintenance.peer.PeerClient;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.health.HealthCheck;
import org.eclipse.microprofile.health.HealthCheckResponse;
import org.eclipse.microprofile.health.Readiness;

/**
 * {@code maintenance-peer-client}: DOWN when the HTTP client every peer call rides — the git host's
 * reads above all — is terminated and could not be replaced (qits-3036).
 *
 * <p>On 2026-12-03 an OutOfMemoryError killed that client's selector thread. Every git host read
 * answered {@code selector manager closed} for 7.5 h, no release request could start its pre-run,
 * and {@code /maintenance/q/health/ready} stayed green, so Swarm never replaced the task. The check
 * first replaces a terminated client ({@link PeerClient#alive()}), which heals the process without a
 * restart. It reports DOWN only when that fails, and the deployer's probe on this endpoint then has
 * Swarm start a fresh task.
 */
@Readiness
@ApplicationScoped
public class PeerClientReadiness implements HealthCheck {

  static final String NAME = "maintenance-peer-client";

  @Inject PeerClient peers;

  @Override
  public HealthCheckResponse call() {
    if (peers.alive()) {
      return HealthCheckResponse.up(NAME);
    }
    return HealthCheckResponse.named(NAME)
        .down()
        .withData(
            "reason",
            "the HTTP client to the git host and every other peer is terminated and could not be"
                + " replaced")
        .build();
  }
}

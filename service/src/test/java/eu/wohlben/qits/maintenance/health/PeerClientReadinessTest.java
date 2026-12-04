package eu.wohlben.qits.maintenance.health;

import static org.junit.jupiter.api.Assertions.assertEquals;

import eu.wohlben.qits.maintenance.peer.PeerClient;
import org.eclipse.microprofile.health.HealthCheckResponse;
import org.junit.jupiter.api.Test;

/**
 * The readiness check Swarm's probe reads (qits-3036): DOWN exactly while the peer HTTP client is
 * dead past replacing, so a process that can no longer read the git host is restarted rather than
 * left running green, as it was for 7.5 h on 2026-12-03.
 */
class PeerClientReadinessTest {

  private static PeerClientReadiness readiness(boolean alive) {
    PeerClientReadiness check = new PeerClientReadiness();
    check.peers =
        new PeerClient() {
          @Override
          public boolean alive() {
            return alive;
          }
        };
    return check;
  }

  @Test
  void upWhileTheClientCanSend() {
    HealthCheckResponse response = readiness(true).call();
    assertEquals(HealthCheckResponse.Status.UP, response.getStatus());
    assertEquals(PeerClientReadiness.NAME, response.getName());
  }

  @Test
  void downWhenTheClientIsDeadAndCannotBeReplaced() {
    HealthCheckResponse response = readiness(false).call();
    assertEquals(HealthCheckResponse.Status.DOWN, response.getStatus());
    assertEquals(PeerClientReadiness.NAME, response.getName());
  }
}

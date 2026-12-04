package eu.wohlben.qits.maintenance.githostsync;

import eu.wohlben.qits.maintenance.peer.PeerTokens;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;

/**
 * TEMPORARY (qits-3140, removed in qits-3158): the githost sync's credential is this service's own
 * {@code qits:system} bearer, the one every service-to-service call carries ({@link PeerTokens}).
 * It meets the hosts' ordinary rules for a {@code qits:system} client with no push scope; no rule
 * names the sync.
 */
@ApplicationScoped
public class ServiceBearer implements GitMirror.Credential {

  @Inject PeerTokens tokens;

  @Override
  public String token() throws IOException {
    return tokens.token().orElseThrow(() -> new IOException("no qits:system bearer to sync with"));
  }

  @Override
  public void refused() {
    // The oidc client refreshes the token itself; a refusal has nothing to reset here.
  }
}

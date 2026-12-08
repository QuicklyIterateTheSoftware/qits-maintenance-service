package eu.wohlben.qits.maintenance.ingress;

import eu.wohlben.qits.certificates.client.CertificatesAccess;
import eu.wohlben.qits.trust.BearerSource;
import jakarta.enterprise.context.ApplicationScoped;
import java.security.cert.TrustAnchor;
import java.util.Set;
import javax.net.ssl.X509TrustManager;

/**
 * What qits-certificates-client trusts and sends in the tests: {@link TestCa} as the public root
 * and as the server of the fake qits-certificates, and a fixed bearer, which the fake checks. In
 * production the library's default, the {@code qits} oidc client's bearer and the platform anchors,
 * does this.
 */
@ApplicationScoped
public class TestCertificatesAccess implements CertificatesAccess {

  static final String BEARER = "maintenance-system-bearer";

  @Override
  public BearerSource.Lookup bearer(boolean fresh) {
    return BearerSource.Lookup.of(BEARER);
  }

  @Override
  public X509TrustManager apiTrust() {
    return TestCa.trust();
  }

  @Override
  public Set<TrustAnchor> publicRoots() {
    return Set.of(new TrustAnchor(TestCa.ROOT, null));
  }

  @Override
  public Set<TrustAnchor> platformAnchors() {
    return Set.of();
  }
}

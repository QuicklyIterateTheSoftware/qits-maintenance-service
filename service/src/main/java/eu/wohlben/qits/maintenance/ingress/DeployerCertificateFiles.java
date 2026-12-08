package eu.wohlben.qits.maintenance.ingress;

import eu.wohlben.qits.ingress.DirectIngress;
import io.quarkus.runtime.StartupEvent;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.net.PemKeyCertOptions;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.eclipse.microprofile.config.Config;

/**
 * The service refuses to start when {@code tls: wildcard} names certificate files it cannot use,
 * as it did before qits-3258. qits-certificates-client serves a placeholder in that case instead,
 * so this check keeps the old refusal: the files must be readable and a usable pair. It does not
 * need qits-certificates: the files alone are enough to start.
 */
@ApplicationScoped
public class DeployerCertificateFiles {

  void check(@Observes StartupEvent ignored, Config config, Vertx vertx) {
    if (!DirectIngress.active(name -> config.getOptionalValue(name, String.class).orElse(null))) {
      return;
    }
    Path cert = Path.of(config.getValue(DirectIngress.CERT_FILE, String.class).strip());
    Path key = Path.of(config.getValue(DirectIngress.KEY_FILE, String.class).strip());
    try {
      new PemKeyCertOptions()
          .addCertValue(Buffer.buffer(Files.readString(cert, StandardCharsets.US_ASCII)))
          .addKeyValue(Buffer.buffer(Files.readString(key, StandardCharsets.US_ASCII)))
          .loadKeyStore(vertx);
    } catch (IOException unreadable) {
      throw new IllegalStateException(
          "cannot read the TLS certificate " + cert + " and key " + key, unreadable);
    } catch (Exception unusable) {
      throw new IllegalStateException("the TLS certificate and key are not a usable pair", unusable);
    }
  }
}

package eu.wohlben.qits.maintenance.ingress;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfigBuilder;
import io.vertx.core.Vertx;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.eclipse.microprofile.config.Config;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * With {@code tls: wildcard} the service starts from the deployer's files alone, and refuses to
 * start when they are missing or not a pair, as before qits-3258 (qits-certificates-client alone
 * would serve a placeholder).
 */
class DeployerCertificateFilesTest {

  private static final Vertx VERTX = Vertx.vertx();

  @TempDir Path directory;

  @AfterAll
  static void close() {
    VERTX.close();
  }

  private static void check(Map<String, String> values) {
    Config config =
        new SmallRyeConfigBuilder().withSources(new PropertiesConfigSource(values, "test", 300)).build();
    new DeployerCertificateFiles().check(null, config, VERTX);
  }

  @Test
  void theFilesAloneAreEnough() throws Exception {
    TlsFiles files = new TlsFiles(directory);
    files.write(1);
    assertDoesNotThrow(
        () -> check(Map.of("QITS_TLS_CERT_FILE", files.cert.toString(), "QITS_TLS_KEY_FILE", files.key.toString())));
  }

  @Test
  void missingFilesRefuseTheStart() {
    assertThrows(
        IllegalStateException.class,
        () ->
            check(
                Map.of(
                    "QITS_TLS_CERT_FILE", directory.resolve("none.crt").toString(),
                    "QITS_TLS_KEY_FILE", directory.resolve("none.key").toString())));
  }

  @Test
  void aBrokenPairRefusesTheStart() throws Exception {
    TlsFiles files = new TlsFiles(directory);
    files.write(1);
    Files.writeString(files.key, Files.readString(files.cert));
    assertThrows(
        IllegalStateException.class,
        () -> check(Map.of("QITS_TLS_CERT_FILE", files.cert.toString(), "QITS_TLS_KEY_FILE", files.key.toString())));
  }

  @Test
  void withoutTheFilesOrWithTheSwitchOffNothingIsChecked() {
    assertDoesNotThrow(() -> check(Map.of()));
    assertDoesNotThrow(
        () ->
            check(
                Map.of(
                    "QITS_TLS_CERT_FILE", directory.resolve("none.crt").toString(),
                    "QITS_TLS_KEY_FILE", directory.resolve("none.key").toString(),
                    "QITS_INGRESS_TLS_ENABLED", "false")));
  }
}

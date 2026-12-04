package eu.wohlben.qits.maintenance.githostsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/** TEMPORARY (qits-3140, removed in qits-3158): the publisher allowlist. */
class GithostSyncSettingsTest {

  @Test
  void onlyTheTwoConfiguredPublishersAreAHost() {
    GithostSyncSettings settings = new GithostSyncSettings();
    settings.javaPublisher = "eu.wohlben.qits:qits-githost-service";
    settings.goPublisher = Optional.of("qits-githost-goservice");

    assertEquals(
        Optional.of(Side.JAVA), settings.publishedBy("eu.wohlben.qits:qits-githost-service"));
    assertEquals(Optional.of(Side.GO), settings.publishedBy("qits-githost-goservice"));
    assertEquals(Optional.empty(), settings.publishedBy("eu.wohlben.qits:qits-projects-service"));
    assertEquals(Optional.empty(), settings.publishedBy(null));
  }

  @Test
  void withNoGoPublisherConfiguredNoFrameIsGo() {
    GithostSyncSettings settings = new GithostSyncSettings();
    settings.javaPublisher = "eu.wohlben.qits:qits-githost-service";
    settings.goPublisher = Optional.empty();

    assertEquals(Optional.empty(), settings.publishedBy("qits-githost-goservice"));
  }

  /** Both urls have defaults now, so the shipped switch alone keeps the sync off. */
  @Test
  void theShippedConfigurationKeepsTheSyncOffAndNamesTheGoPublisher() throws IOException {
    Properties shipped = new Properties();
    try (InputStream in =
        getClass().getResourceAsStream("/META-INF/microprofile-config.properties")) {
      shipped.load(in);
    }
    assertEquals("false", shipped.getProperty("qits.maintenance.githost-sync.enabled"));
    assertEquals(
        "qits-githost-goservice", shipped.getProperty("qits.maintenance.githost-sync.go-publisher"));
    assertEquals(null, shipped.getProperty("qits.maintenance.githost-sync.go-url"));
    assertFalse(new GithostSyncSettings().enabled());
  }
}

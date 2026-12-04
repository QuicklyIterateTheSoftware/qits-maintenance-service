package eu.wohlben.qits.maintenance.githostsync;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Optional;
import org.junit.jupiter.api.Test;

/** TEMPORARY (qits-3140, removed in qits-3158): the publisher allowlist. */
class GithostSyncSettingsTest {

  @Test
  void onlyTheTwoConfiguredPublishersAreAHost() {
    GithostSyncSettings settings = new GithostSyncSettings();
    settings.javaPublisher = "eu.wohlben.qits:qits-githost-service";
    settings.goPublisher = Optional.of("qits-githost-go");

    assertEquals(
        Optional.of(Side.JAVA), settings.publishedBy("eu.wohlben.qits:qits-githost-service"));
    assertEquals(Optional.of(Side.GO), settings.publishedBy("qits-githost-go"));
    assertEquals(Optional.empty(), settings.publishedBy("eu.wohlben.qits:qits-projects-service"));
    assertEquals(Optional.empty(), settings.publishedBy(null));
  }

  @Test
  void withNoGoPublisherConfiguredNoFrameIsGo() {
    GithostSyncSettings settings = new GithostSyncSettings();
    settings.javaPublisher = "eu.wohlben.qits:qits-githost-service";
    settings.goPublisher = Optional.empty();

    assertEquals(Optional.empty(), settings.publishedBy("qits-githost-go"));
  }
}

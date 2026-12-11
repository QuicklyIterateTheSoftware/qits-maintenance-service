package eu.wohlben.qits.maintenance.contracts.eventstream;

import eu.wohlben.qits.eventstream.contracts.EventstreamPact;
import eu.wohlben.qits.maintenance.bus.ReleaseFinalizedListener;
import eu.wohlben.qits.maintenance.bus.ReleaseReleasedListener;
import eu.wohlben.qits.maintenance.bus.RepositoryLifecycleListener;
import eu.wohlben.qits.maintenance.bus.ScmEventListener;
import eu.wohlben.qits.maintenance.bus.SoftwareReleaseListener;
import eu.wohlben.qits.maintenance.ingress.CertificateEvents;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/**
 * <b>What qits-eventstream asks qits-events on this service's behalf</b> (qits-1163): the catch-up
 * reads of the five durable listeners in {@code bus/}, and the live certificate events listener
 * (qits-3258). This service publishes nothing. The rows come
 * from the pinned library's kit and are committed as {@code
 * pacts/qits-maintenance-service_qits-eventstream-javalib_qits-events-service.json}; the guard fails
 * naming any listener or publisher in {@code target/classes} not passed here.
 */
class EventstreamPactTest {

  static final EventstreamPact PACT =
      EventstreamPact.forConsumer("qits-maintenance-service")
          .listeners(
              new SoftwareReleaseListener(),
              new ScmEventListener(),
              new ReleaseFinalizedListener(),
              new ReleaseReleasedListener(),
              new RepositoryLifecycleListener(),
              // qits-3258: the certificate events, live only (no catch-up read).
              new CertificateEvents())
          .publishes(false)
          .guard(Path.of("target/classes"));

  @TestFactory
  Stream<DynamicTest> rows() {
    return PACT.tests();
  }

  @Test
  void pactFile() {
    PACT.compareOrWritePactFile();
  }
}

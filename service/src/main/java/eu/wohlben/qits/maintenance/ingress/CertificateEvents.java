package eu.wohlben.qits.maintenance.ingress;

import eu.wohlben.qits.certificates.client.PublicCertificateHolder;
import eu.wohlben.qits.eventstream.QitsRawEventListener;
import eu.wohlben.qits.eventstream.control.EventFrame;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.Set;

/**
 * qits-certificates' {@code CertificateIssued} and {@code CertificateExpiring} ask the holder to
 * fetch at once (qits-3258). The holder decodes the payload itself; live delivery is enough, since
 * its poll and deadline repair a missed event.
 */
@ApplicationScoped
public class CertificateEvents implements QitsRawEventListener {

  @Inject PublicCertificateHolder holder;

  @Override
  public Set<String> signatures() {
    return PublicCertificateHolder.EVENTS;
  }

  @Override
  public void onFrame(EventFrame frame) {
    holder.handleEvent(frame.name(), frame.payload());
  }
}

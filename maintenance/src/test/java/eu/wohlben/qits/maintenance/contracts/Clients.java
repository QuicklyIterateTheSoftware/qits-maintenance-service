package eu.wohlben.qits.maintenance.contracts;

import eu.wohlben.qits.maintenance.bump.ReleaseRequestClient;
import eu.wohlben.qits.maintenance.catalog.CatalogReader;
import eu.wohlben.qits.maintenance.config.MaintenanceConfig;
import eu.wohlben.qits.maintenance.peer.PeerClient;
import eu.wohlben.qits.maintenance.peer.TestPeerClient;
import eu.wohlben.qits.maintenance.sbomcheck.TicketClient;
import java.util.List;

/**
 * The real clients a contract row drives, each pointed at one pact mock server.
 *
 * <p>Every client takes its one dependency, {@code PeerClient peers}, by field injection, and the
 * field is package-private in each client's own package. Setting it by reflection keeps the
 * contract tests in one package without widening a production field for a test.
 */
record Clients(TicketClient tickets, ReleaseRequestClient releases, CatalogReader catalog) {

  static Clients against(String baseUrl) {
    return against(new TestPeerClient(baseUrl));
  }

  /** The same clients over any {@link PeerClient} — the call guard's recording one, too. */
  static Clients against(PeerClient peers) {
    return new Clients(
        wire(new TicketClient(), peers),
        wire(new ReleaseRequestClient(), peers),
        wire(new CatalogReader(), peers));
  }

  static <T> T wire(T client, PeerClient peers) {
    return set(client, "peers", peers);
  }

  /**
   * A configuration holding only the platform's Go module prefix (qits-3304): what the SBOM client
   * drops off a go row's module path before it asks qits-artifacts. Every other setting is unset,
   * which no contract row reads.
   */
  static MaintenanceConfig goModulePrefix(String prefix) {
    return set(new MaintenanceConfig(), "internalGoPrefixes", List.of(prefix));
  }

  /** Sets one package-private injected field — {@link #wire}'s reflection, for any field. */
  static <T> T set(T target, String name, Object value) {
    try {
      var field = target.getClass().getDeclaredField(name);
      field.setAccessible(true);
      field.set(target, value);
      return target;
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(target.getClass().getSimpleName() + " has no " + name + " field", e);
    }
  }
}

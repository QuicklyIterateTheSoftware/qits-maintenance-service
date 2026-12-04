package eu.wohlben.qits.maintenance.githost;

import java.util.Map;
import java.util.Optional;

/**
 * The shipped {@link GithostGoSwitch}, aimed at any qits-toggles — a pact mock server included —
 * presenting the given bearer. TEMPORARY: goes with the toggles, qits-3168.
 */
public final class GithostGoSwitches {

  /** The Go githost base url every switch built here answers when a toggle is on. */
  public static final String GO_BASE = "http://githost-go.invalid";

  private GithostGoSwitches() {}

  public static GithostGoSwitch at(String togglesUrl, String bearer) {
    Map<String, String> config =
        Map.of(GithostGoSwitch.TOGGLES_URL, togglesUrl, GithostGoSwitch.GITHOST_GO_URL, GO_BASE);
    return new GithostGoSwitch() {
      @Override
      Optional<String> config(String key) {
        return Optional.ofNullable(config.get(key));
      }

      @Override
      Optional<String> bearer() {
        return Optional.of(bearer);
      }
    };
  }
}

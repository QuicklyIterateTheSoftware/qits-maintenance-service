package eu.wohlben.qits.maintenance.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.bootstrap.graph.Ecosystem;
import eu.wohlben.qits.bootstrap.graph.manifest.ParsedPin;
import eu.wohlben.qits.maintenance.model.PinKind;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The name rule that decides which registry answers — and the one ecosystem that has no name rule
 * at all.
 *
 * <p>No Quarkus: the three lists are the whole of the policy, so a configured instance is three
 * assignments.
 */
class MaintenanceConfigTest {

  private static MaintenanceConfig config() {
    MaintenanceConfig config = new MaintenanceConfig();
    config.internalMavenGroups = List.of("eu.wohlben.qits");
    config.internalNpmScopes = List.of("@qits");
    config.internalImagePrefixes = List.of("qits/");
    config.internalGoPrefixes = List.of("qits.example.org");
    return config;
  }

  /**
   * A Go module is internal when its path IS the prefix or sits below it as a path (qits-3115).
   * The prefix holds the platform's domain, so a look-alike domain is not ours.
   */
  @Test
  void aGoModuleBelowTheConfiguredPrefixIsInternal() {
    MaintenanceConfig config = config();

    assertEquals(PinKind.INTERNAL, config.kindOf(Ecosystem.GO, "qits.example.org/access-client"));
    assertEquals(PinKind.INTERNAL, config.kindOf(Ecosystem.GO, "qits.example.org/a/b/v2"));
    assertEquals(PinKind.INTERNAL, config.kindOf(Ecosystem.GO, "qits.example.org"));
    assertEquals(PinKind.EXTERNAL, config.kindOf(Ecosystem.GO, "qits.example.org.evil/x"));
    assertEquals(PinKind.EXTERNAL, config.kindOf(Ecosystem.GO, "golang.org/x/sys"));
    assertEquals(PinKind.EXTERNAL, config.kindOf(Ecosystem.GO, "github.com/qits/thing"));
  }

  /**
   * A module path that breaks Go's rules is never internal, even below the prefix: the name comes
   * from a go.mod a repository controls, and an internal name becomes a request path.
   */
  @Test
  void anInvalidGoModulePathIsNeverInternal() {
    MaintenanceConfig config = config();

    for (String path :
        List.of(
            "qits.example.org/../../x",
            "qits.example.org/./x",
            "qits.example.org/x?y",
            "qits.example.org/x#y",
            "qits.example.org/x%2e%2e",
            "qits.example.org/x\\y",
            "qits.example.org//x",
            "qits.example.org/x/",
            "qits.example.org/.x")) {
      assertEquals(PinKind.EXTERNAL, config.kindOf(Ecosystem.GO, path), path);
    }
  }

  /** An invalid path is logged in its printable form, and keyed by it, never raw (qits-3115). */
  @Test
  void anInvalidGoModulePathIsLoggedPrintable() {
    String hostile = "qits.example.org/x\n2026-12-04 INFO forged\r\u001b[31mred";

    assertEquals(PinKind.EXTERNAL, config().kindOf(Ecosystem.GO, hostile));

    assertTrue(
        MaintenanceConfig.LOGGED_INVALID_GO_PATHS.contains(
            "qits.example.org/x?2026-12-04 INFO forged??[31mred"));
    assertTrue(
        MaintenanceConfig.LOGGED_INVALID_GO_PATHS.stream()
            .allMatch(key -> key.chars().allMatch(c -> c >= 0x20 && c <= 0x7e)));
  }

  /** The shipped default is derived from the platform domain and never names one. */
  @Test
  void theShippedGoPrefixIsTheDomainTheyWereBootstrappedWith() throws Exception {
    java.util.Properties shipped = new java.util.Properties();
    try (var in =
        MaintenanceConfig.class.getResourceAsStream("/META-INF/microprofile-config.properties")) {
      shipped.load(in);
    }
    assertEquals("qits.${QITS_DOMAIN}", shipped.getProperty("qits.maintenance.internal.go-prefixes"));
  }

  @Test
  void theThreeNameRulesSplitInternalFromExternal() {
    MaintenanceConfig config = config();

    assertEquals(PinKind.INTERNAL, config.kindOf(Ecosystem.MAVEN, "eu.wohlben.qits:qits-eventstream"));
    assertEquals(PinKind.EXTERNAL, config.kindOf(Ecosystem.MAVEN, "io.quarkus:quarkus-core"));
    assertEquals(PinKind.INTERNAL, config.kindOf(Ecosystem.NPM, "@qits/ui-components"));
    assertEquals(PinKind.EXTERNAL, config.kindOf(Ecosystem.NPM, "@angular/core"));
    assertEquals(PinKind.INTERNAL, config.kindOf(Ecosystem.DOCKER, "qits/build-images/node-base"));
    assertEquals(PinKind.EXTERNAL, config.kindOf(Ecosystem.DOCKER, "eclipse-temurin"));
  }

  /**
   * A GITLINK IS INTERNAL BY CONSTRUCTION, and there is no key to get it wrong with. A submodule is
   * a repository on this platform's own git host — nothing else can be one — so classifying one
   * EXTERNAL would send it to a maven mirror that has never heard of a git repository.
   */
  @Test
  void aGitlinkIsInternalWhateverItIsNamed() {
    MaintenanceConfig config = config();

    assertEquals(PinKind.INTERNAL, config.kindOf(Ecosystem.GITLINK, "qits-artifacts-frontend"));
    assertEquals(PinKind.INTERNAL, config.kindOf(Ecosystem.GITLINK, "something-nobody-configured"));
    assertEquals(
        PinKind.INTERNAL,
        config.kindOf(
            new ParsedPin(
                Ecosystem.GITLINK,
                "service/src/main/webui",
                "qits-artifacts-frontend",
                "aa11bb22cc33dd44ee55ff6677889900aabbccdd",
                null,
                "gitlink:service/src/main/webui",
                false)));
  }
}

package eu.wohlben.qits.maintenance.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Go's module path rules (CheckPath), which a go.mod name must pass before any use (qits-3115). */
class GoModulePathTest {

  @ParameterizedTest
  @ValueSource(
      strings = {
        "qits.example.org/access-client",
        "qits.example.org",
        "qits.example.org/a/b/v2",
        "github.com/BurntSushi/toml",
        "golang.org/x/sys",
        "example.com/a_b~c-d.e"
      })
  void aValidModulePathPasses(String path) {
    assertTrue(GoModulePath.valid(path), path);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "qits.example.org/../../x",
        "qits.example.org/./x",
        "qits.example.org/..",
        "qits.example.org/x?y",
        "qits.example.org/x#y",
        "qits.example.org/x%2f..",
        "qits.example.org\\x",
        "qits.example.org/x\\..\\y",
        "/qits.example.org/x",
        "qits.example.org/x/",
        "qits.example.org//x",
        "qits.example.org/.hidden",
        "qits.example.org/trailing.",
        "qits.example.org/x y",
        "qits.example.org/x:y",
        "qits.example.org/@v",
        "nodot/x",
        "Qits.Example.org/x",
        "-qits.example.org/x",
        ".qits.example.org/x"
      })
  void anInvalidModulePathIsRefused(String path) {
    assertFalse(GoModulePath.valid(path), path);
  }

  /** A hostile name, printed: no control character or escape survives, and nothing forges a line. */
  static final String HOSTILE = "qits.example.org/x\n2026-12-04 INFO forged\r\u001b[31mred";

  @org.junit.jupiter.api.Test
  void aPrintedNameHoldsOnlyPrintableAscii() {
    assertEquals(
        "qits.example.org/x?2026-12-04 INFO forged??[31mred", GoModulePath.printable(HOSTILE));
    assertEquals("caf?", GoModulePath.printable("caf\u00e9"));
    assertEquals("null", GoModulePath.printable(null));
  }

  @org.junit.jupiter.api.Test
  void aLongNameIsCutWithAnEllipsis() {
    String printed = GoModulePath.printable("a".repeat(500));
    assertEquals(GoModulePath.MAX_PRINTED + 3, printed.length());
    assertTrue(printed.endsWith("..."));
  }

  /** The reasons quote elements of the name, so they are printed too. */
  @org.junit.jupiter.api.Test
  void aReasonHoldsOnlyPrintableAscii() {
    for (String path :
        java.util.List.of(
            HOSTILE, "\u001b[31m.x/y", "qits.example.org/.\r\n", "no\ndot/x", "a.b/x\u001b.")) {
      String reason = GoModulePath.problem(path).orElseThrow();
      assertTrue(reason.chars().allMatch(c -> c >= 0x20 && c <= 0x7e), reason);
    }
  }

  @org.junit.jupiter.api.Test
  void nullIsRefused() {
    assertFalse(GoModulePath.valid(null));
  }
}

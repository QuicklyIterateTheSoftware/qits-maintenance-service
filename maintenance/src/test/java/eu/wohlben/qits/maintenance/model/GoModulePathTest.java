package eu.wohlben.qits.maintenance.model;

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

  @org.junit.jupiter.api.Test
  void nullIsRefused() {
    assertFalse(GoModulePath.valid(null));
  }
}

package eu.wohlben.qits.maintenance.automation;

import eu.wohlben.qits.bootstrap.graph.Ecosystem;
import eu.wohlben.qits.bootstrap.graph.manifest.GoModParser;
import eu.wohlben.qits.bootstrap.graph.manifest.ParsedPin;
import eu.wohlben.qits.maintenance.githost.FileLookup;
import jakarta.enterprise.context.ApplicationScoped;
import java.util.List;
import java.util.regex.Pattern;

/**
 * <b>Pacts, Go</b> (qits-3737): a Go service's committed {@code pacts/*.json}, re-recorded when the
 * fold moved a {@code <prefix>/<app>-golden-masters} require — or, for a three-part library-kit pact
 * such as {@code *_qits-integrations-golib_qits-idp-service.json}, the library's module, {@code
 * qits.wohlben.eu/qits-integrations-golib} — see {@link GoldenRecordingsAutomation} for the whole of
 * the kind. qits-ci's {@code automations/pacts-go.yml} runs each package's {@code TestOwnPacts} with
 * {@code QITS_GOLDEN_UPDATE=true} and commits {@code pacts/*.json}.
 *
 * <p>Before it, a {@code qits-integrations-golib} bump failed QA on {@code TestOwnPacts … is stale}
 * until somebody re-recorded by hand: eight dependency bumps did on 2026-12-11.
 *
 * <p><b>Owns a fold with a root {@code go.mod} and neither a root {@code pom.xml} nor a root {@code
 * package.json}</b>: those are {@link GoldenRecordingsMavenAutomation}'s and {@link
 * GoldenRecordingsNpmAutomation}'s, which is what keeps the three kinds from naming one fold's
 * pacts twice — and qits-ci's kind file refuses a root pom too. It applies when the root {@code
 * go.mod} requires a module whose last path element ends in {@code -golden-masters}, or, failing
 * that, when the fold commits a library-kit pact, which the base decides from the {@code pacts/}
 * listing.
 *
 * <p><b>Not {@link #checkedByQa() checked by QA}</b>, although the go-service QA declares {@code
 * check-outputs: [pacts-go]}: that declaration makes a stale pact a stale-outputs report naming
 * this kind, while answering true here would hold the kind DEFERRED until QA — and a bump that only
 * moved the library would then reach QA with stale pacts, which is the failure this kind removes.
 */
@ApplicationScoped
public class PactsGoAutomation extends GoldenRecordingsAutomation {

  public static final String KIND = "pacts-go";

  /** The module a consumer requires a provider's golden masters as. */
  static final Pattern MODULE = Pattern.compile(".+/[^/]+-golden-masters");

  @Override
  public String kind() {
    return KIND;
  }

  @Override
  public String label() {
    return "Pacts (Go)";
  }

  @Override
  Ecosystem ecosystem() {
    return Ecosystem.GO;
  }

  @Override
  Applicability shape(FoldReader fold) {
    FileLookup pom = fold.file(POM);
    switch (pom.status()) {
      case FOUND -> {
        return Applicability.notApplicable(
            "a root pom.xml: a maven build records the pacts (" + GoldenRecordingsMavenAutomation.KIND
                + ")");
      }
      case ABSENT -> {}
      default -> {
        return Applicability.unknown(unread(POM, pom));
      }
    }
    FileLookup manifest = fold.file(PACKAGE_JSON);
    switch (manifest.status()) {
      case FOUND -> {
        return Applicability.notApplicable(
            "a root package.json: an npm build records the pacts (" + GoldenRecordingsNpmAutomation.KIND
                + ")");
      }
      case ABSENT -> {}
      default -> {
        return Applicability.unknown(unread(PACKAGE_JSON, manifest));
      }
    }
    FileLookup goMod = fold.file(GO_MOD);
    return switch (goMod.status()) {
      case FOUND -> Applicability.applies();
      case ABSENT -> Applicability.notApplicable("no root go.mod, so no Go build records pacts");
      default -> Applicability.unknown(unread(GO_MOD, goMod));
    };
  }

  @Override
  Applicability pinsGoldenMasters(FoldReader fold) {
    List<ParsedPin> pins;
    try {
      pins = GoModParser.parse(GO_MOD, fold.file(GO_MOD).content());
    } catch (RuntimeException e) {
      return Applicability.notApplicable("the root go.mod does not parse");
    }
    for (ParsedPin pin : pins) {
      if (goldenMasters(pin)) {
        return Applicability.applies();
      }
    }
    return Applicability.notApplicable(
        "go.mod requires no */*-golden-masters module, so it records no pacts against one");
  }

  /** Every Go file and the module files: see {@link GoldenRecordingsAutomation#GO_SOURCES}. */
  @Override
  List<String> sourceInputs() {
    return GO_SOURCES;
  }

  @Override
  boolean goldenMasters(ParsedPin pin) {
    return pin.name() != null && MODULE.matcher(pin.name()).matches();
  }
}

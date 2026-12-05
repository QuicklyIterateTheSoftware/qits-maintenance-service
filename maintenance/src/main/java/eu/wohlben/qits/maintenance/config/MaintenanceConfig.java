package eu.wohlben.qits.maintenance.config;

import eu.wohlben.qits.bootstrap.graph.manifest.ParsedPin;
import eu.wohlben.qits.maintenance.model.GoModulePath;
import eu.wohlben.qits.maintenance.model.PinKind;
import jakarta.enterprise.context.ApplicationScoped;
import java.time.Duration;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * The policy this service runs on: what counts as internal, whether the clock may scan, whether the
 * dispatcher may open bump requests, and which environment's CI applies one.
 *
 * <p><b>Nothing here decides what a manifest says or what a registry holds</b> — those are read.
 * What lives here is the handful of decisions a platform makes about its own maintenance, each one
 * an environment variable rather than a rebuild.
 */
@ApplicationScoped
public class MaintenanceConfig {

  private static final Logger LOG = Logger.getLogger(MaintenanceConfig.class);

  /** The invalid Go module paths already logged, so each is logged once per process. */
  static final Set<String> LOGGED_INVALID_GO_PATHS = ConcurrentHashMap.newKeySet();

  /** A bound on that set, so a hostile repository cannot grow it without end. */
  private static final int MAX_LOGGED_INVALID_GO_PATHS = 1000;

  @ConfigProperty(name = "qits.maintenance.environment")
  String environment;

  @ConfigProperty(name = "qits.maintenance.bump.enabled")
  boolean bumpEnabled;

  @ConfigProperty(name = "qits.maintenance.bump.internal.auto")
  boolean bumpInternalAuto;

  @ConfigProperty(name = "qits.maintenance.bump.dispatch.refusal-ttl", defaultValue = "6h")
  Duration bumpRefusalTtl;

  @ConfigProperty(name = "qits.maintenance.bump.dispatch.nothing-found-hold", defaultValue = "6h")
  Duration bumpNothingFoundHold;

  @ConfigProperty(name = "qits.maintenance.bump.dispatch.retry-attempts", defaultValue = "5")
  int bumpDispatchRetryAttempts;

  @ConfigProperty(name = "qits.maintenance.bump.dispatch.retry-backoff", defaultValue = "30s")
  Duration bumpDispatchRetryBackoff;

  @ConfigProperty(name = "qits.maintenance.bump.changelog-wait", defaultValue = "PT1H")
  Duration bumpChangelogWait;

  @ConfigProperty(name = "qits.maintenance.bump.dispatch.release-state-ttl")
  Duration bumpReleaseStateTtl;

  // OPTIONAL BECAUSE THE DEFAULT IS THE EMPTY STRING, and SmallRye converts an empty value to a
  // missing one: declared as a plain String this refuses to boot on the shipped default.
  @ConfigProperty(name = "qits.maintenance.bump.dispatch.quiet-hours")
  Optional<String> bumpQuietHours;

  @ConfigProperty(name = "qits.maintenance.time-zone")
  String timeZone;

  /** {@link #bumpQuietHours()}, parsed once. */
  private volatile QuietHours quietHours;

  @ConfigProperty(name = "qits.maintenance.internal.maven-groups")
  List<String> internalMavenGroups;

  @ConfigProperty(name = "qits.maintenance.internal.npm-scopes")
  List<String> internalNpmScopes;

  @ConfigProperty(name = "qits.maintenance.internal.image-prefixes")
  List<String> internalImagePrefixes;

  /**
   * The Go module path prefixes this platform publishes (qits-3115). The shipped default is
   * {@code qits.${QITS_DOMAIN}}: the module prefix holds the platform's domain, so it is derived
   * from the domain the platform was set up with and never written down.
   */
  @ConfigProperty(name = "qits.maintenance.internal.go-prefixes")
  List<String> internalGoPrefixes;

  /**
   * <b>The prefix this platform's own releases publish their Go modules under</b> (qits-3180): the
   * first configured {@link #internalGoPrefixes} entry, without a trailing slash — {@code
   * qits.<QITS_DOMAIN>} as shipped.
   *
   * <p>A {@code SoftwareRelease} of {@code packageType: go} names its module BELOW this prefix, as
   * the release declared it ({@code name: qits-eventstream-golib}), because no declaration may
   * spell the platform's domain; qits-ci's go-library recipe refuses to publish a {@code go.mod}
   * whose {@code module} line is anything but {@code qits.$QITS_DOMAIN/<name>}. So the module the
   * release published is this prefix, a slash and the declared name, and that is the spelling every
   * consumer's {@code go.mod} pins. Empty when nothing is configured.
   */
  public Optional<String> goModulePrefix() {
    if (internalGoPrefixes == null) {
      return Optional.empty();
    }
    for (String configured : internalGoPrefixes) {
      String prefix = configured == null ? "" : configured.trim();
      while (prefix.endsWith("/")) {
        prefix = prefix.substring(0, prefix.length() - 1);
      }
      if (!prefix.isEmpty()) {
        return Optional.of(prefix);
      }
    }
    return Optional.empty();
  }

  /**
   * The git host project of the repository that holds qits-ci's packaged release recipes, which
   * {@code automation.QaChecks} reads (qits-1178).
   */
  @ConfigProperty(name = "qits.maintenance.automations.packaged-recipes.project")
  String packagedRecipesProject;

  /** That repository's name. */
  @ConfigProperty(name = "qits.maintenance.automations.packaged-recipes.repository")
  String packagedRecipesRepository;

  /** Which environment's qits-ci applies a bump. Recorded on every bump row. */
  public String environment() {
    return environment;
  }

  /**
   * Whether a bump may be dispatched at all.
   *
   * <p>False stops the dispatcher and every automation run that would write a commit, and the UI
   * still shows what is pending: a platform that wants to watch the changes for a week before
   * letting anything push sets this and reads the inventory.
   */
  public boolean bumpEnabled() {
    return bumpEnabled;
  }

  /** The git host project of the repository holding qits-ci's packaged release recipes. */
  public String packagedRecipesProject() {
    return packagedRecipesProject;
  }

  /** The repository holding qits-ci's packaged release recipes. */
  public String packagedRecipesRepository() {
    return packagedRecipesRepository;
  }

  /**
   * Whether the DISPATCHER may open main-only release requests for the repositories owed a bump.
   *
   * <p>It gates {@code bump.BumpDispatcher} and nothing else: a release request a person opened is
   * still bumped in its pre-run, and the upstream hook still re-plans it. The jar defaults it true,
   * because a platform that installs this service wants its own releases to travel.
   */
  public boolean bumpInternalAuto() {
    return bumpInternalAuto;
  }

  /**
   * How long a repository the dispatcher could not open a request for is left alone before it is
   * asked again.
   *
   * <p>Without it a candidate that cannot be asked for at all — a repository with no catalog id, a
   * request qits-projects refuses — is picked again every fifteen seconds and, being the bottom of
   * its chain, holds up everything behind it. The refusal lives in memory, so a restart forgives it
   * too; the worst case of forgiving too early is one more refused ask.
   */
  /**
   * How many times an automation is sent to qits-ci when the answer can go away — qits-ci not
   * reachable, a 5xx, or no run recorded — before it ends FAILED (qits-1183). At least one.
   */
  public int bumpDispatchRetryAttempts() {
    return Math.max(1, bumpDispatchRetryAttempts);
  }

  /**
   * The wait before the second send; it doubles before each later one (qits-1183). With the
   * shipped 30s and five sends, the last one goes about seven and a half minutes after the first,
   * which covers a qits-ci restart.
   */
  public Duration bumpDispatchRetryBackoff() {
    return bumpDispatchRetryBackoff == null || bumpDispatchRetryBackoff.isNegative()
        ? Duration.ofSeconds(30)
        : bumpDispatchRetryBackoff;
  }

  /**
   * How long an automation waits for a changelog whose release is still publishing it (qits-1235)
   * before the missing changelog FAILS it. Counted from the first dispatch that found it pending.
   * An hour is several times the length of any publish run; one still not done is one that broke.
   */
  public Duration bumpChangelogWait() {
    return bumpChangelogWait == null || bumpChangelogWait.isNegative()
        ? Duration.ofHours(1)
        : bumpChangelogWait;
  }

  public Duration bumpRefusalTtl() {
    return bumpRefusalTtl == null || bumpRefusalTtl.isNegative()
        ? Duration.ofHours(6)
        : bumpRefusalTtl;
  }

  /**
   * How long a withdrawal that found nothing to bump holds its repository on the same pending set
   * (qits-1696) — see {@code BumpDispatcher#held}. Once a withdrawal this old, the same set is
   * offered once more rather than held for good: a step that silently fails to write a bump looks,
   * from here, exactly like a pending set with nothing in it, and only time — a fix landing, or
   * genuinely nothing to do — tells the two apart. A zero duration means never held on this ground
   * at all. Never negative.
   */
  public Duration bumpNothingFoundHold() {
    return bumpNothingFoundHold == null || bumpNothingFoundHold.isNegative()
        ? Duration.ofHours(6)
        : bumpNothingFoundHold;
  }

  /**
   * How long qits-projects' answer about one release request is reused before it is asked again.
   *
   * <p>The dispatcher asks it of every owed candidate on every tick — which open requests the
   * repository has, and whether the main-only request it last opened is still coming — and a chain
   * waiting on ten releases would make ten calls every fifteen seconds for hours. Never negative, and zero is honoured: it means ask every
   * tick, which is what a suite that drives ticks back to back wants.
   */
  public Duration bumpReleaseStateTtl() {
    if (bumpReleaseStateTtl == null || bumpReleaseStateTtl.isNegative()) {
      return Duration.ofMinutes(1);
    }
    return bumpReleaseStateTtl;
  }

  /**
   * The hours in which a bump may NOT be dispatched — <b>the only thing that says "not now"</b>.
   *
   * <p>Dispatch is armed by debt (see {@code BumpDispatcher}), so the hour does not decide whether
   * the work may start. What an hour can still decide is whether a release request full of bumps is
   * welcome to arrive in somebody's working afternoon, and that is this key rather than an
   * implication of a cron. Empty by default: a platform that never asked for a quiet period does not
   * silently have one.
   *
   * <p><b>Parsed once and kept</b>, because the tick asks for it every fifteen seconds and an
   * injected config field does not move under a running process anyway. Parsing it per read would
   * also repeat the typo WARN four thousand times a day, which is how a line worth reading becomes
   * one nobody does.
   */
  public QuietHours bumpQuietHours() {
    QuietHours parsed = quietHours;
    if (parsed == null) {
      parsed = QuietHours.parse(bumpQuietHours.orElse(null));
      quietHours = parsed;
    }
    return parsed;
  }

  /**
   * The zone every clock here is read in — the crons already declare it, and quiet hours are the
   * same fact from the other side. UTC is the platform's convention, so "18:00" in a config value
   * is the 18:00 a reader sees on a row.
   */
  public ZoneId timeZone() {
    if (timeZone == null || timeZone.isBlank()) {
      return ZoneOffset.UTC;
    }
    try {
      return ZoneId.of(timeZone.trim());
    } catch (RuntimeException e) {
      return ZoneOffset.UTC;
    }
  }

  /**
   * What can be done with one pin.
   *
   * <p><b>The two "nothing" answers come first, and they are not about who published it.</b> A pin
   * carrying an expression this service could not resolve is UNRESOLVED; one that is this
   * repository's own artifact — a version from maven's coordinates, or a coordinate that is a
   * module of this same reactor — is REACTOR. Both are recorded, because a person reading a
   * repository expects to see every dependency it declares, and neither is ever looked up or
   * bumped.
   */
  public PinKind kindOf(ParsedPin pin) {
    if (pin.unresolved()) {
      return PinKind.UNRESOLVED;
    }
    if (pin.reactorOwn()) {
      return PinKind.REACTOR;
    }
    return kindOf(pin.ecosystem(), pin.name());
  }

  /**
   * Whether this platform publishes the named dependency.
   *
   * <p><b>A name rule, not a lookup.</b> Asking a registry whether it holds a package would make
   * every scan a round trip per dependency, and a registry that is briefly down would reclassify
   * half the inventory as external — which would then be looked up against Maven Central, where
   * {@code eu.wohlben.qits} does not exist, and every internal pin would report no latest at all.
   *
   * <p><b>A GITLINK is INTERNAL by construction and has no key.</b> A submodule is a repository on
   * this platform's own git host — nothing else can be one — so there is no name rule to configure
   * and no external half for the answer to be wrong about. A key for it would be a knob whose only
   * correct setting is the default, and setting it would send gitlink pins to a registry that has
   * never heard of a git repository.
   */
  public PinKind kindOf(eu.wohlben.qits.bootstrap.graph.Ecosystem ecosystem, String name) {
    if (name == null) {
      return PinKind.EXTERNAL;
    }
    String value = name.trim();
    boolean internal =
        switch (ecosystem) {
          case MAVEN -> matchesGroup(value);
          case NPM -> startsWithAny(value, internalNpmScopes, true);
          case DOCKER -> startsWithAny(value, internalImagePrefixes, false);
          case GITLINK -> true;
          case GO -> matchesModule(value);
        };
    return internal ? PinKind.INTERNAL : PinKind.EXTERNAL;
  }

  /**
   * A maven name is {@code groupId:artifactId}, and a configured group matches the whole groupId or
   * a parent of it — {@code eu.wohlben.qits} claims {@code eu.wohlben.qits.something} and does not
   * claim {@code eu.wohlben.qitsy}.
   */
  private boolean matchesGroup(String name) {
    int colon = name.indexOf(':');
    String groupId = colon < 0 ? name : name.substring(0, colon);
    for (String configured : internalMavenGroups) {
      String prefix = configured.trim();
      if (prefix.isEmpty()) {
        continue;
      }
      if (groupId.equals(prefix) || groupId.startsWith(prefix + ".")) {
        return true;
      }
    }
    return false;
  }

  /**
   * A Go module path is internal when it IS a configured prefix or sits below one as a path: {@code
   * qits.example.org} claims {@code qits.example.org/access-client} and does not claim {@code
   * qits.example.org.evil/x}. Everything else is third party, and a third-party module is never
   * looked up or bumped.
   */
  private boolean matchesModule(String module) {
    // VALIDATED FIRST: the name comes from a go.mod a repository controls, and an internal name
    // becomes part of a request path. An invalid one is never internal, so never looked up.
    Optional<String> problem = GoModulePath.problem(module);
    if (problem.isPresent()) {
      // The name is the repository's: logged only in its printable form, so it cannot forge a line.
      String printed = GoModulePath.printable(module);
      if (LOGGED_INVALID_GO_PATHS.size() < MAX_LOGGED_INVALID_GO_PATHS
          && LOGGED_INVALID_GO_PATHS.add(printed)) {
        LOG.warnf(
            "'%s' is not a valid Go module path (%s); it is not internal and is never looked up",
            printed, problem.get());
      }
      return false;
    }
    if (internalGoPrefixes == null) {
      return false;
    }
    for (String configured : internalGoPrefixes) {
      String prefix = configured.trim();
      while (prefix.endsWith("/")) {
        prefix = prefix.substring(0, prefix.length() - 1);
      }
      if (prefix.isEmpty()) {
        continue;
      }
      if (module.equals(prefix) || module.startsWith(prefix + "/")) {
        return true;
      }
    }
    return false;
  }

  /**
   * @param caseInsensitive npm names are lower case by rule but a manifest can spell one otherwise;
   *     an image name is case-sensitive and a prefix that differs in case is a different registry
   *     path
   */
  private static boolean startsWithAny(
      String value, List<String> prefixes, boolean caseInsensitive) {
    String candidate = caseInsensitive ? value.toLowerCase(Locale.ROOT) : value;
    for (String configured : prefixes) {
      String prefix = configured.trim();
      if (prefix.isEmpty()) {
        continue;
      }
      String compare = caseInsensitive ? prefix.toLowerCase(Locale.ROOT) : prefix;
      if (candidate.startsWith(compare)) {
        return true;
      }
    }
    return false;
  }
}

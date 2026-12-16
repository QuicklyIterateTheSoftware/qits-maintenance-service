# qits-platform-maintenance

**The dependency inventory of every repository in the catalog**, the latest version of everything
they pin, and the maintenance branches that close the gap between the two.

It edits no file and pushes no branch. It reads manifests from the git host, asks the registries what
is newest, groups the pending upgrades per each repository's own configuration, and asks qits-ci to
apply one group as one branch. **This service decides *what* changes; a CI step applies them.**

It replaces the 71 per-repository `.config/qits/ci-event-upstream-*.yml` hop files: those followed
one internal release each, one branch per dependency, and force-pushed. The fifteen
`ci-event-upstream-frontend.yml` files are the same story one layer down — a service following its
own SPA submodule — and they are what the `gitlink` ecosystem retires.

The contract — routes, model, config keys, schedules and the bump payload — is pinned by
`qits-maintenance-plan.md` in the qits-qits wrapper. Three repositories build against it.

## What it reads, and from where

| Fact | Peer | How |
|---|---|---|
| the catalog | qits-githost | `GET /githost/api/repository-records` (qits-projects before qits-3387; the githost follows its rows, up to about a minute behind); a row with no `name` has no address and is skipped, and a row without a boolean `declared` makes the whole answer malformed, so the read fails and nothing is scanned from it. The row's `id` is kept as `mt_repository.catalog_id` — never an address here, and the only way another context's spelling of a repository is read back as a name. Its nullable `archetype` (SERVICE, DAEMON, LIBRARY, FRONTEND, CLI, IMAGE, PROJECT, SERVICE_TEMPLATE, FORK) is kept beside it as `mt_repository.archetype` (V6) and served on both repository DTOs, so what a repository IS is a column rather than a read per row; the vocabulary is qits-projects' own, so it is stored **verbatim, unvalidated and with no check constraint**, and an unrecognised word costs a repository nothing but a typed reading — the one archetype anything acts on is `PROJECT`, which the downstream closure excludes. **The listing is authoritative in both directions**: what it stops naming goes ABSENT — see below |
| manifests at `main` | qits-githost | `GET /git/<project>/<repo>/tree/<rev>[/<path>]` and `…/blob/<rev>/<path>` |
| whether a repository is owed bumps | qits-githost | `.config/qits/maintenance.yml` (`dependency-bumps`) and `.config/qits/repository.yml` (`repository.archived`), read at the same sha as the manifests on a scan and at the fold by the `dependency-bump` automation; see **Switching the bumps off** (qits-1784) |
| internal latest | qits-artifacts | maven `maven-metadata.xml`, npm packument, OCI `/<name>/tags/list` |
| external latest | qits-mirror | `central` maven-metadata, `npmjs` packument |
| applying a bump | qits-ci | `POST /ci/api/events/trigger`, event `MaintenanceBump` |
| the bump's outcome | qits-ci + qits-githost | `GET /ci/api/runs/{id}`, then the branch head |
| how much room CI has | qits-system + qits-ci | `GET /system/api/targets` — every connected, unquarantined target's free CI slots by qits-system's own allocation rule — minus the runs `GET /ci/api/runs/queue` holds `queued`; the dispatch gate (qits-1769), and either read unreadable counts as busy |
| an internal release | qits-events | `SoftwareRelease` off the durable bus — see **The event bus** |
| a release is usable | qits-events | `ReleaseRequestStateChanged` with `state=FINALIZED` (qits-projects) — see **The event bus** |
| a branch's life | qits-events | `SCMRelease`, `SCMDeleteBranch`, `SCMPublishCommit` |
| what a release CONTAINS | qits-artifacts | `GET /artifacts/sboms/<type>/<name>/-/<version>` — one CycloneDX document per released artifact; see **The dependency graph** |
| what a release DECLARED | qits-githost | the same manifests, read at `refs/tags/<version>` instead of at the main branch; see **The release ledger** |

**The head sha is resolved once per repository and every manifest is read at it.** The git host
stamps `Git-Commit-Sha` on every tree and blob answer, so one read of the root tree at `main` both
resolves the branch and proves the repository is readable. A scan that read each file at `main`
would be an inventory of whatever moved while it ran.

**A 404 from the git host is followed by a second read.** It answers "no such revision" and "no such
path" identically, so the root tree at the same sha is what tells ABSENT from GONE — qits-ci's
`HttpGitConfigSource` model, copied on purpose.

**THE INVENTORY FOLLOWS THE CATALOG OUT, NOT ONLY IN.** A scan that read the whole catalog marks
every `mt_repository` row the listing does not name `ABSENT` with `dropped from the catalog`, and
deletes its `mt_pin` and `mt_group` rows. Until 2026-09-03 a scan only ever upserted what the catalog
listed, so a renamed or removed repository kept the status its last successful scan wrote — OK — with
its pins, its groups and its pending count, for ever, because nothing else writes those rows.
**Measured on the first live nightly bump, 2026-09-03**: 48 repositories in the catalog against 96
rows here and ~800 pending changes; the clock asked for 30 bumps and 23 came back FAILED with `no run
recorded for MaintenanceBump`, every one of them a pre-rename ghost (`qits-spa-artifacts`,
`qits-stt`, `qits-projects`, `qits-platform-spa-*`).

- **The row is KEPT, not deleted.** The name still answers on `GET /repositories/{name}` with an
  honest status instead of a 404 that says nothing about why, and `catalog_id` — the translation
  every `mt_artifact` row written under another context's spelling reads back through — survives
  with it. `mt_branch`, `mt_scan` and `mt_bump` stay too: those are the LOG of what was asked and
  what came back, and a repository leaving the catalog does not un-push a branch that was pushed.
- **The pins and the groups go**, because they are a cache of the catalog's world. A repository the
  catalog dropped contributes no pending change and is owed no bump; the dispatcher skips everything
  that is not OK.
- **Three things never reconcile, and each of them would mark the whole platform absent.** A scan of
  ONE repository (`POST /scans {repository}`, and every `ScanTrigger.EVENT` push) read a listing of
  one and is evidence about nothing else; a catalog read that FAILED carries an empty list and is one
  peer's outage; and a read that succeeded and listed NOTHING closes the scan FAILED before the
  reconciliation is reached. The last guard is spelled twice, in `ScanService` and again in
  `MaintenanceStore.reconcileCatalog`, because the cost of the two disagreeing is the whole store.
- **A repository that RETURNS needs nothing of its own**: the next scan lists it and the ordinary
  upsert writes OK over the ABSENT row with fresh pins and fresh groups.

## What it scans

| Manifest | Ecosystem | Pins read | `location` |
|---|---|---|---|
| `pom.xml` + the poms its `<modules>` name | maven | `dependencies`, `dependencyManagement`, `parent` | `property:<name>`, `dependency:<g>:<a>`, `parent:<g>:<a>` |
| `package.json` + `package-lock.json` | npm | `dependencies`, `devDependencies` | `dependencies` / `devDependencies` |
| `Dockerfile`, `*.Dockerfile` | docker | every `FROM <image>:<tag>` | `line:<n>` |
| `.gitmodules` + the tree's `160000` entries | gitlink | every submodule | `gitlink:<path>` |

`kind` says what can be done with a pin, which is not the same question as who published it:

| `kind` | meaning |
|---|---|
| `INTERNAL` / `EXTERNAL` | a real version, comparable and bumpable; the name rule decides which registry answers |
| `REACTOR` | **this repository's own artifact** — its version comes from maven's coordinates (`${project.version}`), or its `groupId:artifactId` is a module of this same reactor. It moves with this repository's own release and no line anywhere holds it. |
| `UNRESOLVED` | an expression this service could not resolve. Recorded so a person sees what the repository wrote. |

`REACTOR` and `UNRESOLVED` pins are shown, and are never looked up, never pending and never in a
bump payload. **A gitlink is always `INTERNAL`, by construction rather than by a name rule** — a
submodule is a repository on this platform's own git host and nothing else can be one, so there is
no key to configure and no external half.

Discovery is the repository ROOT plus the reactor, and nothing else. `service/src/main/webui` is
never *scanned*: it is a gitlink to the SPA's own repository, which the catalog lists in its own
right. **The gitlink itself is a pin**, which is a different fact from what it contains — one line
this repository owns and can move, where its contents belong to the submodule's own row.

- **A gitlink's name is the URL's basename**, `qits-artifacts-frontend`, not the `[submodule "..."]`
  entry's: a rename leaves the section behind and the url is what a clone resolves. Both spellings on
  this platform give the same answer — the wrapper writes them relative, the service repositories
  absolute.
- **A gitlink's version is a COMMIT SHA**, read from the mode-`160000` entry in the tree rather than
  from `.gitmodules`, which names a submodule and never its version. A git host that does not report
  that sha yields **no gitlink pin at all** rather than one at a guessed version — see *Rollout
  needs*.
- **An unparseable `.gitmodules` is not `CONFIG_ERROR`.** That status is for
  `.config/qits/maintenance.yml`, this service's own configuration surface. `.gitmodules` is git's
  file: what parses is used and the rest is dropped.

**The whole reactor is read before any of it is parsed**, because two of the rules below cannot be
answered from a single pom.

- **Expressions are resolved in the groupId and the artifactId too, not only the version** — from
  the pom's properties and from maven's own built-in coordinates (`${project.groupId}`,
  `${project.version}`, their `project.parent.*` siblings, the deprecated `pom.*` and the bare
  spellings), with a module that declares no groupId or version inheriting its parent's.
- **A property reference is resolved and remembered**, so the location is the property rather than
  the dependency element — rewriting the element would replace an expression with a literal. A pin
  whose property lives in the ROOT pom is recorded against the root pom, because that is the file
  holding the line. A BUILT-IN is never such a location: no file holds `${project.version}`.
- **A parent that is this repository's own root pom is not recorded at all.** It is the reactor's
  shape, not a dependency. A parent from OUTSIDE the reactor — a shared `qits-parent` from the
  registry — stays a pin and is bumpable.
- **A dependency with no version of its own is not a pin.** It takes one from a BOM; there is no
  line here to edit.
- **npm's version is the LOCK's, and the manifest's range rides beside it as `range`.** A range is
  not a version and cannot be compared with a registry's answer.
- **A digest or a tagless `FROM` is not a pin**, and v1 looks up only `qits/*` images: ordering base
  tags across vendors is a later decision.

## Grouping — the kind split, and `.config/qits/maintenance.yml`

**Every repository's pins split by KIND into two groups**: `dependencies` claims every `INTERNAL`
pin and `external` every `EXTERNAL` one. The dispatcher reads the first to decide what a repository
is owed; the repository page shows both, with their pending counts.

**`groups:` is retired (qits-1133 R5), and IGNORED with a WARN rather than refused.** A repository
could once declare finer groups of its own — globs on dependency names, each its own
`maintenance/<group>` branch. Those branches are gone (see "The bump"), so a group a file declares
decides nothing any more; a file written for the old service must not turn its repository into a
`CONFIG_ERROR`, which would hide every pin it has. `ignore:` and `hold:` below apply exactly as
before, beside a `groups:` key or without one. **Any other mistake in this file is still
`CONFIG_ERROR` on the repository row, and nothing is bumped for it.**

The same file also carries `ignore:`, which takes a whole **ecosystem** off the repository:

```yaml
ignore: [gitlink]        # maven | npm | docker | gitlink
```

`ignore` says the pin is not one at all. An ignored
ecosystem is **not parsed, not stored, not grouped and never pending** — the manifests it would have
read are not even fetched, and because an inventory is replaced wholesale, pins an earlier scan
stored disappear on the first scan after the line is committed. **An unknown ecosystem name is
`CONFIG_ERROR`**, like any other mistake in this file: a typo quietly dropped would read as a working
opt-out while the ecosystem the author meant to protect went on being bumped nightly.

And `hold:` (qits-1133), which keeps one **dependency** where it is without taking it off the
inventory:

```yaml
hold: ["@angular/*", "io.quarkus.platform:quarkus-bom"]   # names, or globs (`*` and `?`)
```

A held pin is still read, stored, shown and reported behind; the `dependency-bump` automation simply
never plans it. It is the escape hatch for a breaking upstream. A `hold` entry that is not a
non-empty string is `CONFIG_ERROR`, for `ignore`'s reason: a hold quietly skipped is the very
dependency somebody wrote down to protect, bumped.

### Switching the bumps off — `dependency-bumps`, and `repository.archived` (qits-1784)

A repository can stop being bumped as a whole without leaving the inventory. Two keys, both in its
own `.config/qits/`, both read at the same sha:

```yaml
# .config/qits/maintenance.yml
dependency-bumps: false     # true | false; absent decides nothing
```

```yaml
# .config/qits/repository.yml — the workspace tooling's file; only this key is read here
version: 1
repository:
  archived: true            # true | false; absent is false
```

**The effective rule: `dependency-bumps`, when present, decides. Absent, bumps are on unless
`repository.archived` is true.** So `dependency-bumps: true` keeps an archived repository's bumps
coming, and `dependency-bumps: false` stops a live one's.

- **A scan writes the decision on the row** — `mt_repository.dependency_bumps` and
  `dependency_bumps_reason` (`archived` | `switch` | null), V29 — every scan that reads the tree,
  the push-to-main scan of one repository included. **Off is not a status**: the row stays `OK`,
  every pin is still read, stored, served to the GC and shown. The dispatcher skips the row, so it
  never stands, is never picked and no main-only request is opened for it.
- **The `dependency-bump` automation reads both files at the FOLD** and plans nothing (FRESH, no
  branch) when they turn the bumps off — whatever the inventory last said. `repository.yml` is one of
  its input paths, so archiving a repository inside a request re-plans it.
- **Requests already open are withdrawn**: a full scan sweeps every OK row whose bumps are off, and a
  scan of one repository that found them off sweeps that one — under the undeclared withdrawal's
  guard (the store remembers opening it as `MAIN_ONLY` AND it carries only main plus this service's
  own automation branches). The reason names the archive or the switch, and qits-1784.
- **Strict where it reads.** `dependency-bumps` that is not a boolean is `CONFIG_ERROR`, as any other
  mistake in `maintenance.yml` is. In `repository.yml`, yaml that does not parse, a root or
  `repository` section that is not a mapping, or an `archived` that is not a boolean is
  `CONFIG_ERROR` naming that file; **every other key in it is ignored** — it belongs to the
  workspace tooling. An absent or empty `repository.yml` is not archived; one the git host would not
  serve leaves the row `UNREACHABLE` (pins and last decision kept) rather than reading as "not
  archived" for a scan.

The case `ignore` was built for is the **qits-qits wrapper**, whose forty-seven submodule gitlinks are
deliberately lagging bank markers rather than version pins — its own README says they exist so
`git submodule update --init` works on a fresh clone while the submodules follow their branches, and
every entry carries `ignore = all` for the same reason. Without the opt-out this service would read
those forty-seven lagging shas as forty-seven upgrades and open a nightly bump against a doctrine
the repository states in writing. The mechanism is general; the wrapper is why it exists.

## Pending

`mt_pin ⋈ mt_latest`, read through `mt_group`, computed on every read and never stored. A pin has to
be `INTERNAL` or `EXTERNAL` before anything is offered at all; then two rules decide:

1. it is strictly newer in that ecosystem's own order — maven's `ComparableVersion` for a pom, real
   semver for npm, the maven order over calver tags for an image;
2. **a prerelease is offered only when the pin is a prerelease too.**

`mt_latest.latest` is the highest **release**, falling back to a prerelease only when a dependency
has never published one. One column serves every pin of a dependency, and a release candidate
sitting in it would — by rule 2 — hide three stable upgrades from everyone.

A latest that could not be read offers nothing and says so: the pin carries `latestError`, because
"we could not find out" must not look like a green tick.

**Neither rule reaches a `gitlink`, and forcing one would be arithmetic on a hash.** A gitlink pin is
a commit sha, which no order ranks and which is neither a release nor a prerelease. So the question
is the only one that can be asked honestly — *is the submodule pinned at the commit the newest
release was cut from* — and **both shas have to be known** for the answer to be no: `mt_latest`
carries the release's commit in `source_url` as `sha:<hex>`, and a row without one offers nothing.
The change's `to` is then the calver **version** (the step fetches `refs/tags/<to>`) while its `from`
is the sha the tree holds now.

## The bump

**Since qits-1133 a repository's pins are bumped INSIDE the release request they belong to.** The
`dependency-bump` release-request automation runs in the request's pre-run, before QA: it plans every
pending INTERNAL pin at the fold (minus `ignore:` and `hold:`, never a wrapper's gitlinks, which are
`estate-pins`'), writes one commit and joins it to the request at `LOWEST` — one commit, one build.
A library release re-plans the bump of every open, not-READY consumer request
(`automation/UpstreamReplan`; three upstream restarts without a QA verdict and a request is left
alone until it has one); a member's release recorded in the ledger likewise re-plans the
`estate-pins` of every open, not-READY request of every wrapper of its project (qits-1224), whose
per-fold FRESH would otherwise never be asked again. `estate-pins` works the same way since
qits-1258: it plans the wrapper's FOLD (its `.gitmodules` and one recursive tree read, never the
request's source branches) and writes one commit onto `maintenance/automations/estate-pins/<request>`. The automation engine — kinds, stages, carry-over, the payload, the
changelog ranges every internal change proves before it is sent (qits-893) — is under "The event
bus" and in AGENTS.md.

### The dispatcher: a main-only request where there is none

A repository that is owed a bump and has NO open release request gets one: `bump/BumpDispatcher`,
ticking every `bump.poll-interval` (`BumpDispatchSchedule`), opens a **MAIN-ONLY `LOWEST` release
request** whose pre-run writes the bump, and withdraws it again when that pre-run finds nothing to
write. It is remembered as this service's (`mt_release_request`, purpose `MAIN_ONLY`, V21) with the
pending set it was opened for, and it is the one kind of request that plans EXTERNAL upgrades too.

| gate | question | when it says no |
|---|---|---|
| switches | `bump.enabled`, `bump.internal.auto`, `automations.dependency-bump.enabled` | `DISABLED` |
| owed | is any OK repository's `dependencies` group pending, and not HELD | `NOTHING_OWED` |
| clock | is this a `bump.dispatch.quiet-hours` hour | `QUIET_HOURS` |
| capacity | how many more release requests the nodes take for bumps (`Σ max(0, requestsFree_t - bump.dispatch.reserve-per-node) - bump requests no node holds yet`, qits-1769, qits-4019) | `CI_UNREADABLE` (busy), `NO_SLOTS`, `CI_BUSY` |
| order | which owed repositories are READY — bottom of the chain first | `WAITING_ON_RELEASES` |

**HELD** is a repository with any open release request, or one
whose newest main-only request was opened for exactly the pending set it has now and is on its way,
shipped, or was withdrawn by its pre-run — the same set would only find nothing again. A person's
withdrawal frees it, and a newer upstream release is a different pending set. An unreadable answer
holds. A repository owed a **re-offer** (its `dependency-bump` was stranded — superseded on a closed
request, or committed past the fold that released) is never held by that memo, only by an open
request or a release in flight (qits-3592). A repository whose ask cannot be made — no catalog id, a 4xx — is set aside for
`bump.dispatch.refusal-ttl`.

**An open request is asked for the bump, a person's too** (qits-4019). qits-release's
`dependency-bump` writes only the change list this service asked for. So every tick asks the open
request of each HELD repository for its owed set, through the same main-only ask: qits-release puts
`main` on the active request (or the one queued behind a frozen one) and stores the list, and that
request's pre-run writes the bump. It is asked again when the owed set moves (an upstream released),
and qits-release runs the bump again for at most three newer asks. The last ask is kept in
`mt_release_request` (a person's request as asked, never as opened), so a restart repeats none.

**The room is requests, not memory** (qits-4019). qits-system gives each node `requestsAtOnce`
release requests (qits-4005) and reports how many more its placement gives it now, `requestsFree`:
the check that admits a request, asked once more for each, so this service never re-derives it. A
bump is opened only into what is left once every node keeps `bump.dispatch.reserve-per-node`
(default 1) free for normal development, less the bump requests it opened that no node holds yet
(a node that holds one counts it as `provisioned`, so none is counted twice). The throttle is on purpose: bumps must not fill the nodes, and an open request carries
its repository's bump anyway.

**Bottom of the chain first.** `bump/BumpOrder` picks the candidates nothing else owed sits below,
read off the **changes**: a candidate waits only while one of its own pending changes names
something another candidate publishes — matched through `ArtifactGraph#producers()` for a maven,
npm or docker coordinate, and by name for a GITLINK, whose `name` IS its repository. A cycle
degrades to a pick with a WARN, never to a stall: after the READY picks, if they left room, ONE
member of a knot of free candidates goes, marked `cycleBroken` — at most one per tick, and only a
candidate whose every owed upstream is free and waits back on it (qits-1696: the break used to wait
for a tick with nothing READY at all, which an estate of thirty owed repositories never had).
`GET /maintenance/api/bumps/standing` answers the dispatcher's decision and the whole owed set
(READY / BLOCKED / HELD, with `blockedBy`, the changes and `owedSince`) without dispatching
anything. **Among equally ready candidates the one owed longest goes first** (qits-2094:
`mt_repository.owed_since`, V32, stamped by a tick the first time its walk finds the repository with
a pending set — held and blocked ones too — and cleared when nothing is pending or its main-only
request opens; the standing only reads it), then **least recently dispatched**
(`MaintenanceStore.lastDispatchedAt`, the newest main-only request per repository; never reached
counts as oldest), then the name. The tiebreak used to be the alphabet, which starved the same
repositories every night (measured 2026-09-13), and then the last dispatch alone, which starved
the repository that releases most — always "recently dispatched", `qits-system-service` waited
from 19:15 to 22:21 while older-dispatched repositories took every freed slot.

**Free slots are read, not configured (qits-1769)**: since a CI run is a lease (epic qits-1481)
qits-ci holds no runner to report slots from, so the room is read from qits-system, which grants the
leases. One `GET /system/api/targets`: per connected, unquarantined target, `free_t` is how many
more CI leases its `SlotAllocator.fits` would admit — `T - n_total - Σ_{u≠ci} max(0, r[u] - n[u])`,
or `T - n_total` when `Σ r > T` and the reservations are ignored, floored at zero, and capped at
`max(0, maximums.ci - used.ci)` where the target declares a CI maximum (qits-2094; an absent
`maximums`, or a null type in it, is no cap). Then
`free = max(0, Σ free_t - ciQueued - requested)`: the runs qits-ci holds `queued` (one `GET
/ci/api/runs/queue`) and this service's rows qits-ci has not accepted yet claim that room first; a
running run's lease is in `used` already. No eligible target able to host CI at all is `NO_SLOTS`.
The configured cap that stood in between (epic qits-1481) is gone, with no replacement setting.

### Group bumps are retired (qits-1133)

There used to be a second path: a `maintenance/<group>` branch per group, written by a
`MaintenanceBump` run this service dispatched, head-compared, and released by a release request it
asked for — pressed through `POST /repositories/{name}/groups/{group}/bumps` or handed out by a
02:00 cron and a debt-armed dispatch window (`mt_bump_window`, `GET/POST/DELETE /bumps/window`). R2
switched it off and **R5 removed it**: the doors answer 404, the cron, the window and its table
(V22) are gone, as is `qits.maintenance.pre-run.upstream.enabled`. V22 closed every GROUP row that
was still going (NOTHING_TO_DO, `converged`); the rows stay as history on `GET /bumps`.

`bump/LegacyGroupBranchSweep` stays (5 minutes after boot, then hourly, beside the automation-branch
sweep): it withdraws every bump-only request still standing on a `maintenance/<group>` branch
(reason naming qits-1133), leaves a person's request open, deletes the branch and marks its
`mt_branch` row `RETIRED`, a state nothing rewrites. It is idempotent, and it cleans up a group
branch somebody pushes by hand.

### The bump log

`GET /bumps`, `GET /bumps/pending` and `GET /bumps/{id}` read `mt_bump`: every automation run, and
the retired group bumps' history. A row's `releaseRequestId` is the request an automation belongs
to; on a group row it was the request it asked for, or a sentinel (`converged`, `refused`).

**What each bump commit moved** (qits-2994): when an automation's changelogs are proved and it is
about to be sent, `AutomationService.changelogs` records one `mt_bump_dependency` row per change
(V34) — its range's versions, each with the release request the docs listing names and the tickets
the last line of its `CHANGELOG.md` names. A retried dispatch replaces them. Recording never fails,
delays or blocks a bump: an unreadable document is `ticketsRead: false`, a failed write a WARN line.
`GET /dependency-changes?sha=` reads them by the commit the bump pushed.

**Four answers from qits-ci and they mean different things:**

| answer | outcome |
|---|---|
| 200 with run ids | RUNNING; the poller follows them, through qits-ci's automatic retries |
| **503** | RETRY. The row stays REQUESTED with its changes and the sweep sends the same payload under the same event id. |
| **200 with no run id, no answer at all, or another 5xx** | Sent again (qits-1183). qits-ci records no run when a read or a step image's digest lookup missed, and a restarting qits-ci answers nothing. The row stays REQUESTED and the sweep sends it again under the same event id after `bump.dispatch.retry-backoff`, doubling each time, up to `bump.dispatch.retry-attempts` sends; then FAILED, with the count in the message. |
| **any other non-2xx** | FAILED: a refusal with a reason is final. |

## The event bus

**This service subscribes and publishes nothing.** Four durable listeners on the platform's
`qits-eventstream` bus turn five facts other services know into inventory writes within seconds,
where v1 waited up to six hours for a poll.

| listener | `consumerId` (storage — never change it) | events | what it does |
|---|---|---|---|
| `bus/SoftwareReleaseListener` | `maintenance-internal-latest` | `SoftwareRelease` (qits-ci) | writes the artifact row and records the package as **published** (`mt_published_artifact`); moves `mt_latest` **forward only** only once its repository has finalized at or above that version (qits-1472) |
| `bus/ReleaseFinalizedListener` | `maintenance-release-finalized` | `ReleaseRequestStateChanged` (qits-projects), `state=FINALIZED` only | records the finalized `(repoId, version)` (`mt_finalized_release`, idempotent) and **adopts** every published, unadopted artifact of that repository at or below it — the highest per package — into `mt_latest` |
| `bus/ReleaseReleasedListener` | `maintenance-release-released` | `ReleaseRequestStateChanged` (qits-projects), `state=RELEASED` only | marks the repository owed a prompt **re-offer** when a `dependency-bump` row COMMITTED at exactly the released `mergedSha` — its commit is not in the release (qits-2290) — and moves that row from SUCCEEDED to SUPERSEDED (qits-3592) |
| `bus/ScmEventListener` | `maintenance-branch-tracking` | `SCMRelease` (qits-projects), `SCMDeleteBranch`, `SCMPublishCommit` (qits-githost) | records every release in the **release ledger**, clears a maintenance branch when it is deleted, and after a push to a repository's main branch sets its **gitlink** latest to the release main's head carries and re-reads its manifests |

- **FINALIZATION is the green light, not the publish (qits-1472).** qits-ci announces
  `SoftwareRelease` after a request is RELEASED and before it FINALIZES (or goes OBSOLETE, never
  finalizing), so an announcement alone adopts nothing. An artifact of repository R at version v is
  adopted iff a finalized `(R, V)` with `V >= v` exists; the join key is the repository ROW ID
  verbatim on both frames. Either arrival order adopts. The registry poll (`LatestResolver`) and the
  shared-property target (`PendingChanges.shared`, via `LatestResolver.published`) go through the
  same rule in `latest/AdoptionGate` for every INTERNAL package something has announced; a version
  at or below the package's current `mt_latest` counts as adopted, which is the backfill.
- **The adoption is the only writer of `mt_latest` that moves it forward only**, and that is the
  difference between an announcement and a poll. A poll ASKS a registry what the newest version is
  and the answer replaces what was there, downgrades included; an announcement is evidence that THIS
  version exists and never that a higher one does not. Without the guard, a catch-up frame from
  yesterday would rewind a column this morning's scan filled, and the whole inventory would report
  that dependency as up to date until the next scan. `packageName` joins `mt_pin`'s naming directly:
  maven `g:a`, npm `@scope/name`, docker `qits/<name>`. A `docs` release settles — an api-docs
  bundle is a real fact and nothing pins it.
- **A `daemon` release writes the artifact row and NOT the latest column**, which is the one type
  that makes exactly one of the two writes. The qits CLI's version is a pom pin now — qits-ci pins
  `eu.wohlben.qits:qits-platform-access-cli-binary`, whose version IS the `daemons`-store coordinate
  of the binary the same release published — so a daemon release that left no `mt_artifact` row left
  the GC nothing to derive a keep from, and a store collecting at `window=P0D` took the binary out
  from under a pin that still named it. No `mt_latest`: that column is compared against a pin of the
  same ecosystem and there is none (the pom holds the *maven* coordinate), and `LatestResolver` has
  no registry to refresh it from. `daemon` stays **out of the `Ecosystem` enum** — a fifth constant
  costs a parser, a resolver and a bump step, and a daemon binary has none of the three — so the row
  carries the literal string and `Ecosystem.of("daemon")` still answers empty. The row is written
  **PENDING and its document is ingested like any other artifact's**: the SBOM route is keyed by the
  released artifact's *type* (`/artifacts/sboms/daemon/<name>/-/<version>`), not by an ecosystem,
  and `SbomClient` addresses a row by its stored word — so a library's dependents include the daemon
  binaries that carry it. (Until qits-703 the row was written terminal `FAILED`, because the route
  was then addressed through an `Ecosystem`; `V13__requeue_daemon_sboms.sql` put those rows back to
  PENDING and the boot's `RestartRecovery` read them.)
- **The artifact row also keeps where the release came from** (V14): `projectId`, `section`
  (`artifacts`|`contracts`) and `runId`, the three facts the daily SBOM check reads. All optional on
  the wire; filled when a frame names them, never overwriting a stored value, and a `runId` that is
  not a uuid is dropped rather than failing the decode.
- **A gitlink's latest is its repository's `main` head (qits-1257), and `SCMRelease` no longer
  writes it.** There is no registry to poll — a submodule is a git repository and nothing publishes
  one — so `LatestResolver.resolvable` refuses the ecosystem outright. Until qits-1257 the row moved
  on every `SCMRelease`, to the tag just cut; but a release request tags at RELEASED and merges the
  tag into `main` only at FINALIZED, and qits-qits-rr-137 was rejected for pinning
  `qits-edge-service 2026.1014.232301` and `qits-workspace-oci 2026.1015.21231`, cut, publish FAILED,
  never finalized. Only finalization merges into `main`, so `main`'s head is the newest finalized
  release: `latest/MainHeadLatest` reads it, names its version through the release ledger row whose
  commit it is, and **overwrites** the row (`MaintenanceStore.recordGitlinkLatest`) — the calver
  `version`, which is what the step fetches as `refs/tags/<version>`, and the commit, carried in
  `source_url` as `sha:<hex>`. Three callers: a push to a repository's main branch (the finalize
  merge is one since qits-886), ahead of the scan debounce; every scan at main, from the head it
  already resolved; and once after every boot, one head read per repository, which heals rows the
  old rule wrote. A head carrying no known release leaves the row alone — no version is invented.
  A row that changed tells both re-plan hooks, the gitlink bump's and the estate's.
- **`SCMRelease` writes the release ledger.** The tag is resolved at the git host and the tree at
  `refs/tags/<version>` is read and its INTERNAL pins are recorded as what that release DECLARED —
  see **The release ledger**. A ledger row answers "what did THIS release declare", and a
  late-announced older release deserves its row exactly as much as this morning's does; its commit
  is also how a `main` head is later named. An unreachable git host is thrown, a tag it does not
  hold is a WARN, and a manifest that would not parse records whatever parsed.
- **`SCMRelease` says nothing about a maintenance branch any more, and `BranchState.RELEASED` is a
  word nothing writes.** It used to: qits-workspaces' door published the event naming the branch it
  had just tagged over, which was the one fact nothing else could tell this service. A release is now
  a tag on a release request's fold, `release/<id>`, published by qits-projects — so `branch` on that
  event names the fold and never a `maintenance/` one. A maintenance branch's whole ending is the
  `SCMDeleteBranch` that follows the release (a request's named sources are deleted when it lands),
  which is the same signal a person deleting it by hand sends, and `NONE` — "the next bump starts
  fresh from main" — is the right answer to both. That delete is also the only thing that clears a
  `STALE` row. `RELEASED` stays in the enum because old rows hold it.
- **A push to a repository's own main branch queues a scan of that ONE repository**, through the same
  path `POST /scans {repository}` takes, with `trigger: EVENT`. It **never bumps** — a push changes a
  manifest, and whether the pending set becomes a branch is still the clock's standing instruction or
  a person's press. A burst of pushes is debounced against a scan of that repository already queued
  or running.
- **`SoftwareRelease` makes a SECOND write, and it is a different fact.** `mt_latest` says a version
  EXISTS; an `mt_artifact` row says THIS release has contents worth reading, PENDING, picked up off
  the worker queue afterwards. The row is written whether or not the column moved — a catch-up frame
  is not the newest version and its contents are still unrecorded. See **The dependency graph**.
- **The daily scans are the reconciliation belt, not the mechanism.** qits-orchestrator runs them
  now (qits-2490) — its `scan` kind at 00:30 UTC, INTERNAL then EXTERNAL, through `POST
  /maintenance/api/scans` and `GET /scans/{id}` — rather than a cron inside this service. The daily
  pass still covers three things no listener can: an event that was never published or was settled
  as poison, a repository added to the catalog (which announces nothing here), and the window after
  a new consumer starts at the head of the log and skips everything published before it.
- **Delivery is durable, so a disconnect is a delay rather than a hole.** A claim and the handler run
  in one transaction and a watermark is paged forward from qits-events' log at startup and on a
  schedule. The failure rule is the seam's: a payload that will not parse, or one naming a repository
  or group this inventory does not hold, is poison — a WARN and a settle; a database that will not
  answer is left to throw, and the event stays owed for the next sweep.
- **The consumed payloads are TRANSCRIPTIONS of records in three other repositories**, decoded into
  local records so no foreign jar is on the path, and pinned by `bus/ForeignEventContractTest`. A
  rename over there is a change to that file in the same campaign.
- **The bus brings a second database.** `.config/qits/deployments.yml` declares
  `postgresql:eventstream:qits_platform_maintenance_eventstream`, and the resource name is
  load-bearing — the jar reads `QITS_RESOURCE_EVENTSTREAM_*`. It is dark in `%dev` and `%test`
  (`qits.eventstream.enabled=false`), and **dark is not absent**: the datasource is opened and
  migrated at boot regardless.

## The dependency graph — what a release CONTAINS

**An SBOM says what a released artifact CONTAINS; `mt_pin` says what a bump EDITS.** They are
related by `(ecosystem, name)` and they never merge, because neither can answer the other's
question:

- **an SBOM cannot name a pom property.** It holds resolved coordinates and versions; a bump needs
  the LINE — `property:qits.eventstream.version` — which only a manifest read gives.
- **a pin cannot see a transitive.** A manifest holds what its author wrote down; everything the
  resolver pulled in behind it exists only in the built artifact's bill of materials.

So an inventory built from SBOMs would be unbumpable, and an inventory built from manifests cannot
answer "who ships a copy of this". Both are kept, joined at read time, and neither is derived from
the other.

**The row is the OUTBOX.** A `SoftwareRelease` frame writes an `mt_artifact` row PENDING and
returns; the document is fetched afterwards on the one worker thread. A listener that fetched inline
would hold a bus claim open across another service's HTTP call, and a slow qits-artifacts would turn
one release into an event redelivered for ever.

**A 404 is MISSING, it is the ORDINARY answer, and no timer of its own retries it.** The SBOM route
is newer than most of what this platform has released, so most coordinates have no document — and a
released version is immutable, so asking again every hour asks about the same bytes. What supplies an
answer is the NEXT release of that artifact, which brings its own row; the daily SBOM check, which
re-reads every MISSING or FAILED row whose version qits-artifacts now holds (qits-739); or a person
who knows a document has since been stored and asks now with `POST /artifacts/ingest`.
`GET /artifacts/versions?ecosystem=&name=` (`listArtifactVersions`) lists every released version of
one artifact with its status, newest first, so a page can tell which version to re-read.

**Direct is the root component's own `dependsOn` list and nothing else.** That is the whole value of
reading the document: a direct component is something a manifest could hold a line for, and a
transitive one is something no line anywhere names. A component whose purl names a world this
service does not inventory (`pkg:golang/…`) is stored with a **null ecosystem** — shown, never
matched.

Three tables, and the graph's foreign keys: `mt_artifact` (one row per released
version), `mt_artifact_component` (what it contains, with the purl verbatim), `mt_artifact_edge`
(who pulled in whom — adjacency, not a closure, because the question is the PATH).

**`SoftwareRelease.repository` is qits-projects' ROW ID, not the catalog name, and
`mt_repository.catalog_id` (V5) is the translation.** Measured live on 2026-09-02: the field arrives
as `daf73ae4-…`, so `mt_artifact.repository` filled up with uuids while every read that joins it —
the detail page's transitives, `GET /repositories/{name}/dependents`, and `DependentDto.repository`,
which the client renders as the link to that page — joins on the NAME, and all of them answered
nothing without saying so. The catalog is where both spellings are known at once: qits-projects'
listing answers `id` beside `name`, `CatalogReader` keeps it, and every scan writes it. The frame is
resolved at the WRITE now (`SoftwareReleaseListener`), and `ArtifactGraph` translates in both
directions at READ time for the rows written before that — an id the catalog does not know passes
through untouched in either arm, because an unknown spelling must not lose the fact that a release
said it.

## The release ledger — what a release DECLARED

**An SBOM says what a release CONTAINS; the release ledger says what it DECLARED.** Two tables,
`mt_release` (one row per released `(repository, version)`, with the commit its tag resolved to) and
`mt_release_pin` (the INTERNAL pins the tree at that tag held). Written by `bus/ScmEventListener` on
every `SCMRelease`, through `adoption/ReleaseLedger`.

**It exists because the SBOM rule cannot reach the npm world at all, and that was measured.** On
2026-09-08 the adoption journey of `qits-ui-components-jslib 2026.906.164412` named fifteen
frontends at depth 1 and fifteen services at depth 2 and reported every one of them PENDING, while
every one of them had picked the release up weeks earlier:

- **a frontend publishes no registry artifact.** Its release is a git tag, and what consumes it is
  the embedding service's gitlink bump — so there is no `mt_artifact` row of the frontend to hold a
  component, and `dependents(npm, @qits/ui-components)` answered the empty list;
- **a service's docker-image SBOM holds maven components only.** The compiled Angular dist carries
  no npm metadata, so `qits-ci-service`'s newest document listed 239 maven components and 0 npm
  ones, and the frontend→service hop was equally unprovable.

**Why a pin is allowed to be evidence here, when a pin on `main` still is not.** The objection to a
pin was never that it is a pin: it is that a pin read at `main` is a fact about somebody's WORKING
TREE — nothing polls it, it moves under you, it is revertible, and a verdict computed from one would
flicker. A pin read at `refs/tags/<version>` is a different fact. A tag is immutable and it is tied
to the consumer's own released version, which is exactly what the adoption answer REPORTS. So the
rule stands as it always did — the evidence is about a release, not a working tree — and the ledger
is what makes it obtainable for a repository that publishes nothing.

- **INTERNAL pins only**, by the same `kindOf` the inventory uses. EXTERNAL is somebody else's
  package and nothing of ours releasing it makes anybody downstream; REACTOR and UNRESOLVED name no
  version anything could compare. **GITLINK survives that filter without a special case**, because a
  submodule is INTERNAL by construction — and it is the half that matters most.
- **A gitlink pin's version is a COMMIT SHA**, kept verbatim, the same asymmetry `mt_pin.version`
  carries. A reader resolves it through the submodule repository's own `mt_release` rows.
- **The write is idempotent**: one row per `(repository, version)`, and re-recording rewrites the
  pins rather than adding to them, because the second reading of one tag is a correction of the
  first. That is what makes a durable redelivery and a backfill re-run converge.
- **The reads are the manifest scanner's own**, at a revision instead of a branch — one head
  resolution, the four parsers, the per-line dedupe. A second copy of that discovery would be a
  second answer to "what does this repository declare", and the two would disagree the first time a
  parser changed.
- **It is a LOG, like `mt_artifact`, and unlike `mt_pin`.** A scan replaces `mt_pin` wholesale
  because that question is about the main branch TODAY; a row here is the reading of one immutable
  tree and nothing a repository does afterwards invalidates it.

**A backfill fills in what the estate already released**, at boot, on the single worker thread
(`work/ReleaseLedgerBackfill`). Its input is `mt_latest`'s GITLINK rows — the only place on this
platform where "this repository released this version, at this commit" is written down, filled in by
that same listener since long before this table existed. One release per repository, which is all
`mt_latest` keeps and all this question needs: a journey asks who is carrying a release NOW, and a
consumer's newest release is the one that answers. A repository with no inventory row is skipped (a
ledger read needs a project to address the git host with), and a failure is one repository's rather
than the run's.

## API

Under `/maintenance/api`, on `maintenance.qits.<domain>`. Every route takes `qits:admin` (a person)
or `qits:system` (a machine, via a bearer); `qits:admin-agent`
(an ADMIN workspace's coding agent) is admitted too, wherever `qits:admin` is (qits-628 follow-up),
and so is `qits:desk-admin` (epic qits-1621), wherever `qits:admin-agent` is.
Every `GET` also takes `qits:agent` (a commissioned agent); no write does. There is no anonymous
route. Every error body is `{"message": "..."}`.

```
GET  /repositories                                → [{name, project, lastScanAt, headSha, status,
                                                      message, pending,
                                                      groups:[{name, source, kind, branch, state,
                                                               headSha, pending}]}]
GET  /repositories/{name}                         → the above, plus
                                                    pins:[{manifestPath, ecosystem, name, version,
                                                           range, kind, latest, latestError,
                                                           pending, group, location,
                                                           scope: "DIRECT"}]
                                                    transitives:[{ecosystem, name, version, via,
                                                                  behind}]
GET  /dependencies?name=<glob>[&kind=]            → [{ecosystem, name, latest, checkedAt, error,
                                                      pins:[{repository, version, manifestPath,
                                                             pending}]}]
GET  /dependencies/dependents?ecosystem=&name=    → {ecosystem, name, latest,
     [&all=true]                                     dependents:[{artifactEcosystem, artifactName,
                                                                  artifactVersion, repository,
                                                                  embeddedVersion, direct,
                                                                  occurredAt, sbomStatus}]}
GET  /pins                                        → {generatedAt,
                                                     repositories:[{name, status, lastScanAt,
                                                                    headSha}],
                                                     pins:[{ecosystem, name, version, repository,
                                                            manifestPath, via}]}
                                                                503 the inventory holds no row at all,
                                                                    the deployer did not answer, or a
                                                                    deployed release of ours has no
                                                                    ledger row
GET  /pins/images                                 → [{name, version}]
                                                                503 every case /pins refuses, and an
                                                                    empty set
GET  /deployed-pacts?provider=<repository>         → {provider,
                                                     pacts:[{consumerRepository, groupId,
                                                             artifactId, pactVersion,
                                                             deployedVersions:[…]}]}
                                                                400 no provider
                                                                503 the deployer did not answer
GET  /deployed-pacts/interactions?provider=<repo>  → {provider,
                                                     pacts:[{consumerRepository, pactVersion,
                                                             deployedVersions:[…],
                                                             interactions:[{method, path,
                                                               operationId, providerStates:
                                                               [{name, params}]}]}]}
                                                                400 no provider
                                                                502 a pact jar could not be read
                                                                503 the deployer did not answer
GET  /userflows/traces?consumer=<repository>       → {consumer,
     [&interaction=<slug>]                           traces:[{interaction, routes:[…],
                                                       calls:[{consumer, provider, operationId,
                                                         method, path, states:[…], pactVersion,
                                                         via, eventsRecorded,
                                                         publishes:[{event, reactions:[call…],
                                                                     cycle}],
                                                         calls:[call…], unresolved, cycle}]}],
                                                     unresolved:[…]}
                                                                400 no consumer
                                                                503 the deployer did not answer
GET  /artifacts                                   → [{ecosystem, name, repository, latest, version,
                                                      occurredAt, sbomStatus, dependentCount,
                                                      behindCount}]
GET  /artifacts/versions?ecosystem=&name=         → [{version, repository, occurredAt, sbomStatus,
                                                      sbomError, ingestedAt}]  newest first;
                                                      [] unknown name; 400 unknown ecosystem/no name
POST /artifacts/ingest {ecosystem,name,version}   → 202 {id}    400 unknown ecosystem
GET  /repositories/{name}/dependents              → {repository,
                                                     artifacts:[{ecosystem, name,
                                                                 dependents:[…as above]}]}
POST /scans {scope, repository?}                  → 202 {id}    400 unknown scope
GET  /scans/{id}                                  → {id, scope, repository, trigger, status,
                                                     startedAt, finishedAt, message}
GET  /bumps?repository=&limit=20                  → [the bump below]
GET  /bumps/pending?limit=20                      → {bumps:[the bump below]} — still on their way
GET  /bumps/{id}                                  → {id, repository, group, branch, environment,
                                                     trigger, status, ciEventId, ciRunId, ciRunIds,
                                                     configPath, ciRunStatus, startedAt, finishedAt,
                                                     message, changes:[…]}
GET  /dependency-changes?sha=<40-hex>[&sha=…]     → {commits:[{sha, bumpId, repository, branch,
                                                     dependencies:[{ecosystem, manifestPath, name,
                                                       from, to, upstreamRepository,
                                                       versions:[{version,
                                                         releaseRequestQualifiedId, tickets,
                                                         ticketsRead}]}]}]}
                                                    by mt_bump.result_sha, newest finished bump;
                                                    unknown shas left out; 400 none/>50/malformed
POST /release-requests/{id}/automations           → {requestId, foldSha,
     {repository, foldSha, previousFoldSha?,            automations:[{kind, label, state, detail,
      changedSincePrevious?:[path]|null,                             bumpId, runIds, branch,
      sourceBranches:[…], workItem?,                                 resultSha, updatedAt,
      accepts?:["WAITING","NOT_APPLICABLE",                          failure, reason}]}
                "DEFERRED"],
      backingBranch?, qualifiedId?}
                                                    the every-fold trigger, idempotent per fold;
                                                    state FRESH|REQUESTED|RUNNING|COMMITTED|
                                                    FAILED|UNKNOWN|SUPERSEDED (qits-978), and
                                                    WAITING|NOT_APPLICABLE with a reason — only
                                                    when `accepts` names them (qits-1133); without
                                                    it a waiting kind reads REQUESTED and an
                                                    inapplicable one is not listed; DEFERRED
                                                    (qits-1180) for a kind the repository's QA
                                                    checks at the fold (`check-outputs:`,
                                                    qits-1178) — only when `accepts` names it,
                                                    and the kind is then not run;
                                                    `backingBranch` is the fold an own-branch run
                                                    starts from — absent, it is read from
                                                    qits-projects, else `release/<id>` (qits-1158);
                                                    answered within `automations.settle.budget`
                                                    (qits-1258): a settle still running then reads
                                                    UNKNOWN "settling: …" for every kind it has
                                                    not stored yet, and the next ask joins it
                                                                400 not a uuid/sha  404 unknown repo
GET  /release-requests/{id}/automations[?foldSha=] → the same answer, newest fold when unnamed
POST /release-requests/{id}/automations/{kind}/runs
     {workItem?, repository?}                     → 202 {id}    404 unknown kind or repo
                                                                409 not open, no fold, one active
                                                                    and sent to qits-ci, or bumping
                                                                    is off (an active row never sent
                                                                    is SUPERSEDED instead, qits-2226)
GET  /repositories/{name}/downstream              → {repository, catalogId,
                                                     downstream:[{repository, catalogId,
                                                                  archetype, depth, via:[…]}]}
GET  /adoption/by-release?repository=&version=    → {repository, catalogId, version,
                                                     packages:[{ecosystem, name}],
                                                     adopters:[{repository, catalogId,
                                                                repositoryStatus, archetype,
                                                                depth, via:[…],
                                                                state: ADOPTED|PENDING,
                                                                adoptedVersion, adoptedAt}]}
                                                                400 half a key is not a lookup
GET  /adoption/latest[?project=]                  → {repositories:[{repository, catalogId,
                                                     version, adopted, adopters}]}
                                                     one per repository that released an
                                                     artifact somebody consumes; its newest
                                                     release, counted over by-release's adopters
GET  /sbom-check                                  → {ranAt, filed,
                                                     entries:[{project, repository, ecosystem, name,
                                                               version, reason}],
                                                     warnings:[…],
                                                     tickets:[{project, ecosystem, name, ticketSlug,
                                                               versions:[…]}]}
                                                                404 no check has run yet
POST /sbom-check/runs                             → 202 the report above, once the run finished
                                                                502 qits-artifacts could not be asked
```

- **The SBOM check** (`sbomcheck/SbomCheckService`, run daily at 02:15 UTC by qits-orchestrator's
  `sbom-check` kind via `POST /maintenance/api/sbom-check/runs`, qits-2490): every `mt_artifact` row
  of type
  maven, npm, docker, go or daemon, from the `artifacts` section (or from before sections), whose SBOM is
  MISSING, FAILED, or PENDING past `pending-grace`, whose version is still in qits-artifacts, and
  which names a project — no cut-off on age. `reason` is MISSING, FAILED or PENDING. A row with no
  project (released before V14) has it resolved from its repository through the catalog listing
  (`GET /githost/api/repository-records`) — exact catalog id, or an exact name exactly one project carries
  — and written back; ambiguous, unknown or an unreadable catalog is a `warnings` line, never a
  ticket. Presence is read from listings that record no access
  (`maven-metadata.xml`, the packument, `/v2/<name>/tags/list`,
  `/artifacts/api/repositories/daemons/daemons/<name>/versions`, the Go `@v/list`) so the probe never keeps alive
  what it reports; a 404 is "collected" and any other failure fails the run (502 on the door, nothing
  stored). `tickets` is every ticket row still open after the run. `GET` takes `qits:agent` too;
  `POST` is `qits:admin`/`qits:admin-agent`/`qits:desk-admin`/`qits:system`. Shipped report-only —
  `filed: false`.

- `scope` is `INTERNAL`, `EXTERNAL` or `ALL`. **Every scan re-reads every manifest whatever the
  scope says** — the scope governs only which half of the registry lookups refresh.
- **`POST` answers 202 and does not wait.** A scan is one git-host read per repository plus a
  registry lookup per dependency; a bump is a CI run. The client polls `GET /scans/{id}` or
  `GET /bumps/{id}`.
- A scan `FAILED` means the scan did nothing — the catalog was unreadable, or the run hit an
  exception. One unreachable repository is that repository's status, not the scan's.
- **A scan row is never left RUNNING.** Any exception closes it FAILED with the sentence, and at
  boot every scan a dead process left open is closed `interrupted by restart`: a scan's work is
  entirely in-process, so a successor cannot resume one and must not pretend it did. **Bumps are
  resumed instead** — their work is qits-ci's, the run outlived this service, and the first sweep
  after boot re-dispatches a REQUESTED bump under the same event id or polls a RUNNING one to its
  end.
- `GET /bumps` carries `changes` too; a change list is small.
- **`kind` on `/dependencies` is INTERNAL or EXTERNAL and nothing else.** REACTOR and UNRESOLVED are
  refused with a 400 rather than answered with an empty list: neither is a half of the split the
  filter serves, and an empty list would read as "there are none of those". The filter is
  server-side because the two halves are two pages — the same split every default group, every
  branch and both scan schedules already make.
- **`/dependencies` and `/dependencies/dependents` are two routes because they are two facts.** A
  pin is a line a bump can edit; a dependent is a component inside a published package, transitives
  included. The default view of `dependents` is the NEWEST released version of each dependent —
  forty-nine older releases of one library are answers about versions nobody can change any more —
  and `all=true` is the archaeology.
- **`transitives` on the repository detail is what its RELEASES contain that no manifest names.** It
  is read from the newest INGESTED document of each artifact the repository publishes, with anything
  that is also a pin removed (that row is already on the page, with a verdict). `via` is the direct
  component whose subtree pulled it in — the first by name where several do, because a graph has
  many paths and a page needs one. **Empty means "we do not know"**, not "there are none": a
  repository whose releases have no stored document is the ordinary state during the rollout.
- **`/pins` is the artifact GC's dependency-pin source and is read by a machine, not a page.**
  qits-artifacts collects the registry against a few keep-sets read once per run — what the running
  services deploy, what the images name, and this one: every internal maven, npm and docker version
  a catalogued repository's main branch still references. Rows are served **as stored** — no dedupe
  and no folding, because the consumer folds and each row names the repository and manifest that
  make a keep decision explainable — in one total order (ecosystem, name, version, repository,
  manifest), so two reads over an unchanged store answer the same bytes. `gitlink` is excluded: it
  is INTERNAL by construction and its version is a commit sha, which is not an artifact anything
  could collect. `repositories` carries the freshness the consumer judges the answer by.
- **`/pins/images` is qits-mirror's keep-set** (qits-2253), read through the orchestrator: every
  EXTERNAL `docker` tag a repository's last scan (`mt_pin`) or its main at its last main scan
  (`mt_main_pin`, which keeps main's EXTERNAL docker pins beside its INTERNAL ones since V33) pins,
  named as the scan stored it (`hub/library/postgres`, a bare `node`), one row per (name, version),
  ordered by name then version. The mirror evicts every tag it does not name, so it is answered or
  refused together with `/pins` — the same guards, in `Inventory.requireComplete` — and an EMPTY set
  is a 503 of its own, never a 200 that condemns every mirrored tag. `/pins` serves `mt_main_pin`'s
  INTERNAL rows only, exactly as before.
- **A deployed or rollback version of a repository we hold must have a ledger row, or `/pins` is a
  503** (qits-1172). The deployer names an application (`qits-ci`), the ledger a repository
  (`qits-ci-service`); they are joined by `ArtifactGraph.applicationProducers` — the repository
  whose released docker package's last path segment is that application name, the deployer's own
  derivation. The one exemption is the release `main`'s head carries (the GITLINK `mt_latest` row),
  provided `mt_main_pin` was read at that very commit. An application that maps to no repository of
  this inventory is skipped with a WARN, not refused: this service keeps no ledger for it, and
  refusing would stop the GC for as long as it is deployed.
  **The refusal heals itself**: `adoption/ReleaseLedgerHeal` reads each missing pair's
  `refs/tags/<version>` on the work queue and records it through `ReleaseLedger.record`, so a later
  GC run is answered. One attempt per pair per window (in flight: none; tag not held: 6 h; git host
  unreachable: 15 min); a tag the git host does not hold stays a 503 that says it needs a person.
- **`/deployed-pacts` is a provider release gate's list of consumer pacts to verify** (qits-1765),
  read by a CI step and the one route that also takes `qits:ci-run`. For every
  `eu.wohlben.qits:<consumer>-pacts-<provider>` maven row in `mt_artifact`, each deployed or
  rollback version of an application the consumer produces (`control/DeployedVersions` through
  `ArtifactGraph.applicationProducers`, as `/pins` joins them) takes the NEWEST pact version at or
  below it — pacts are published only when they change — compared numerically per calver segment
  (`bump/Calver`). A version with no pact at or below it, or a commit sha, names none. One row per
  (consumer, pact version), ordered by both; `deployedVersions` newest first. A provider with no
  pact rows answers an empty list without asking the deployer; otherwise the deployer's silence is
  a 503, as on `/pins`. The served versions have a second source, unioned in (qits-3673): images a
  pin carries, for a repository whose image something other than qits-deployments launches at the
  version another repository pins — qits-mirror-node-daemon, whose image qits-system-service pins
  as `eu.wohlben.qits:qits-mirror-node-image`. The rule is the GC keep-set's
  (`control/CarriedArtifacts`): an INTERNAL maven or npm `mt_pin`, the repository that released
  that coordinate outside `contracts:` and not itself a pact jar (a pact pin carries nothing), and the pinned version counts
  when that release also published a docker artifact. It reads main's pin, not the one inside the
  pinner's deployed version, so it can run one version ahead until the pinner deploys — verifying
  one pact more costs a run, one less ships a break. The logic is `control/DeployedPacts`.
  **`/pins` keeps every jar this lists** (qits-3748), for every provider some pact row names: a
  maven row of the consumer's at `refs/tags/<newest deployed version>`, via `deployed pact of
  <consumer> <versions> against <provider>`. A pact is published only when it changes, so the jar
  a serving version floors to is usually one no manifest names, and the GC deleted it under the
  gate that verifies it. The served versions are worked out once per `/pins`, from the deployer
  answer `/pins` already read.
- **`/deployed-pacts/interactions` is what those consumers actually call** (qits-2702), read by
  qits-toggles' retirement run (qits-2696) to tell a toggle some serving consumer still evaluates
  from one nobody does. It is `/deployed-pacts`' rows, minus every consumer that no longer declares a
  pact on the provider (`mt_pact_edge`, its latest scan of `contracts.pacts`) — otherwise a consumer
  that dropped the provider would count as calling it for ever through its last jar — each with the
  HTTP interactions of its jar's top-level `pacts/*_<provider>.json` files (`control/PactJars`, off
  the hosted maven repository through `PeerClient.getBytes`, the same files `qits artifacts fetch
  deployed-pacts` keeps): method, concrete path, the `qits-call` operationId and the provider states.
  It FAILS CLOSED: a jar that is missing, unreachable, not a jar or without a pact on the provider is
  a 502 naming the coordinate, never a shorter list. A read jar is cached by coordinate (bounded,
  per process): a released jar never changes. The logic is `control/DeployedPactInteractions`.
- **`/userflows/traces` is where a consumer's UI interactions reach on the estate** (qits-3316),
  read by `qits userflows trace` and the landing app's trace page. Same roles as `/deployed-pacts`.
  `consumer` is required (400 without); a consumer that declares no pact answers an empty list
  without asking the deployer; without `interaction` every UI interaction is answered. It is joined
  from what is DEPLOYED — each consumer's pact at its newest deployed version (`/deployed-pacts`'
  rows, for the providers its latest scan declares in `mt_pact_edge`) with every interaction's
  `qits-trigger` and `qits-via` (`control/PactJars`), and each provider's newest
  `golden-masters/index.json` (`control/GoldenMasterIndexes`). The join rules
  (`control/UserflowTraces`):
  1. Roots: every interaction of the consumer's deployed pacts whose `qits-trigger.kind` is `ui`,
     grouped by `qits-trigger.interaction`; `routes` is the distinct `qits-trigger.route` values,
     sorted.
  2. The same `(provider, operationId)` under one interaction in several states is one call;
     `states` lists them, sorted.
  3. `calls` of a call to `(P, op)`: P's own deployed pacts' interactions whose `qits-trigger` is
     `{kind: operation, operationId: op}`.
  4. `publishes` of a call to `(P, op)`: the union of `publishes` over the entries for `op` in the
     call's states of P's golden-master index. `eventsRecorded` is the index's `publishesRecorded`.
  5. `reactions` of event `E`: every deployed consumer pact interaction on the estate whose
     `qits-trigger` is `{kind: event, event: E}`, as calls, expanded by rules 3 to 5. The event a
     trigger names is its `event` text before the first whitespace (`E (why it listens)` reacts to
     `E`); `*` or blank names no single event.
  6. A `(provider, operationId)` or event already on the path from the root is emitted once more
     with `cycle: true` and not expanded (its `publishes` and `calls` are empty). Past 8 calls deep a
     call is emitted with `unresolved: "depth"`.
  7. Order everywhere: provider, then operationId, then event name (then consumer, method, path).
     Two identical asks answer byte-identical bodies.

  **`eventsRecorded: false` means NOT RECORDED, never "publishes nothing"**: the provider's index
  has no `publishesRecorded` (every provider whose recording does not observe its event bus, and
  every Go provider), it released no `eu.wohlben.qits:*-golden-masters`, or its index could not be
  read. `publishes` is then `[]`. Events published after the response returned are never recorded.
  **`unresolved` says where a trace stops short, and is never a failure**: a provider's index that
  cannot be read, a provider whose own pact jar cannot be read (its `calls` may be missing some), a
  state the index does not record the operation in (the consumer's pact and the provider's golden
  masters disagree), or `depth`. A root pact jar — or, when an event is published, any consumer's
  jar on the estate — that cannot be read is listed in the top-level `unresolved`. Only the
  deployer's silence is a 503, as on `/deployed-pacts`. **Which golden masters**: the pact names a
  provider by repository and the jar by application, and this service stores no
  `contracts.application` — it does not need to: the provider's release published the jar, so
  `mt_artifact` holds a maven row `eu.wohlben.qits:<application>-golden-masters` under the
  provider's repository; the newest such row (by release time, then calver) names both the
  artifactId and the version. Jars and indexes are cached by coordinate (bounded, per process); the
  first uncached ask downloads them one after another. The calls below the first hop come from
  hand-declared `kind: operation` triggers, which nothing checks against code: the trace is as right
  as the pacts.
- **The docker rows include the images a pom pins WITHOUT SPELLING THEM OUT, and `via` is how you
  tell.** Container image versions are maven pins now — qits-workspaces pins
  `qits-workspace-daemon-protocol` and `qits-workspace-editor-image`, qits-projects pins
  `qits-projects-daemon-protocol`, and each of those artifact versions IS the tag of an image the
  same release published. So `control/CarriedImages` resolves them: for every internal maven or npm
  pin, the repository that released that coordinate, and every docker artifact **that same repository
  released at that same version**. The mapping is the release's own assertion —
  `.config/qits/release.yml` through the `SoftwareRelease` frame into `mt_artifact` — and never a
  table anybody has to maintain. Without it the image of a bump that has landed on main but not yet
  deployed is named by no pin source on the platform and is held by retention alone, which for OCI is
  a `P0D` window and `RELEASES_KEPT=2`. A derived row carries `via` (`maven eu.wohlben.qits:…`) and
  the repository and manifest of the **pinning** pom; a row a `FROM` line really wrote carries none,
  and where both exist the stored row wins.
  **A contract carries nothing (qits-2807).** A coordinate its release declared under `contracts:`
  — a pact package or a golden-master package, `mt_artifact.section = 'contracts'` off the
  `SoftwareRelease` frame — keeps itself and no image or daemon. Consumers pin their providers'
  contracts and let them lag for weeks; counted as carriers, those pins kept 783 of 828 served docker
  rows alive on 2026-11-28. The rule reads the release's own section (`ArtifactGraph.carrierProducers`)
  — and, because qits-landing-app and qits-projects-service announce their pact jars under
  `artifacts`, also the pact NAME, `eu.wohlben.qits:<consumer>-pacts-<provider>` (qits-3769): a
  provider's pin on its consumer's pact jar was being read as the consumer's image at that version,
  which `/deployed-pacts` then served as running and floored to pacts the registry never held. The
  `deployed pact of` rows are added after the carried derivation, so they cannot feed it either.
- **The same rule one artifact type over: the `daemon` rows.** `control/CarriedDaemons` is
  `control/CarriedImages` with the platform's binary store in place of the registry — for every
  internal maven or npm pin, the repository that released that coordinate, and every **daemon**
  artifact that same repository released at that same version — and the two call one walk
  (`control/CarriedArtifacts`), because they differ in two tokens and nothing else. It exists for the
  `qits` CLI: qits-ci pins `eu.wohlben.qits:qits-platform-access-cli-binary`, whose version IS the
  store coordinate of the binary, and the `daemons` store collects at `window=P0D` keeping the last
  two versions — so the pin rotted with nothing bumping it and nothing holding it back, and release
  pipelines 404'd on the fetch. The derived rows are served with `ecosystem: "daemon"`, which is a
  **contract**: qits-artifacts' `MaintenanceHttpDependencyPins` files a row by exactly that word and
  refuses the whole pin source on one it cannot file, so it is deployed before this service serves
  one or every GC run fails closed. `daemon` is not an `Ecosystem` and never becomes one; only a
  derived row is ever spelled with it, since no manifest this service parses pins a daemon.
- **An inventory with no rows at all answers 503 rather than an empty keep-set.** The consumer is
  fail-closed on a source it could not read — that run deletes nothing — and treats an answer as
  authoritative, so "this service has never scanned" must never arrive as "nothing on the platform
  is referenced". A scanned inventory in which some repositories are UNREACHABLE still answers 200:
  those rows keep the pins their last good scan read, so the keep-set is stale rather than absent,
  and `status` and `lastScanAt` say so on the row.
- **`scope` on a pin is always `DIRECT`, and it is a constant on purpose.** The detail now serves two
  lists whose rows look alike, and a client rendering them in one table needs the distinction on the
  row rather than derived from which array it came out of.
- **`/repositories/{name}/downstream` IS A WIRE CONTRACT**, not merely a page's shape: qits-projects
  reads it on its release-request announce path and folds the names into
  `ReleaseRequestChanged.downstreamTechnicalComponents`, which qits-ci orders its build queue by.
  The shape is pinned in `qits-maintenance-plan.md` in the qits-qits wrapper, and **the ORDER is the
  information** — depth ascending then name, so reading it top to bottom reads "upstream first".
- **The closure is TRACED TO THE END, and it is a query rather than a table.** It replaced the
  persisted release trains, whose membership was written down ONCE at the release by a single
  one-hop pass — so a library release named the frontend that pins it and could never name the
  service behind that frontend. Two sides are unioned: every INTERNAL `mt_pin` on a coordinate the
  repository publishes (the DECLARED side) and every artifact whose bill of materials names one (the
  EVIDENCE side). Cycles terminate on a visited set, and two bounds truncate rather than throw —
  depth 10 and 500 repositories.
- **A repository's own NAME is a coordinate, in the `gitlink` ecosystem, and that is the second
  hop.** A frontend is a service's `service/src/main/webui` submodule; `GitmodulesParser` records the
  submodule's repository name as the pin's `name`, so "who submodules this repository" is already an
  indexed answer. **The wrapper is excluded by its `PROJECT` archetype** rather than by pretending
  gitlinks do not exist — it pins every submodule on the platform, so including it would put it on
  every answer and then expand it into the whole estate.
- **Both routes take a catalog NAME or a catalog id**, because the caller usually holds the latter:
  qits-projects addresses repositories by its own row id, which IS this inventory's `catalog_id`.
  The answer is always spelled as the catalog names it.
- **Neither route 404s.** An unknown repository is an empty closure — the caller is an announce path
  and must not have to classify a refusal — and an unknown release is empty `packages` with a real,
  wholly PENDING closure. The retired `/trains/by-release` answered 404 for a release that had opened
  no station, which was a fact about the log rather than about the release.
- **`state` is `ADOPTED` or `PENDING` and there is no third.** ADOPTED means one of the
  repository's OWN releases proves it is carrying the coordinate at or above the required version,
  compared inclusively in that ecosystem's own order — a consumer that skipped straight past the
  version has adopted it too. `adoptedVersion` is **the adopter's OWN released version**, never the
  dependency version it took: it is half of the address
  `release-requests/by-release/<catalogId>/<adoptedVersion>`, and a dependency version there
  resolves to nothing. The EARLIEST matching release wins, by `occurredAt`.
- **TWO EVIDENCE KINDS PROVE IT, and both are about a RELEASE.** What the release CONTAINS — a
  component in its bill of materials (`mt_artifact_component`), which sees transitives no manifest
  names. And what the release DECLARED — a pin in the tree at its own tag (`mt_release_pin`), which
  sees what nothing ever published. The second is not "a pin moved on a branch", which this service
  still refuses: a pin read at `main` is a fact about somebody's working tree, revertible and
  unpolled, while a pin read at `refs/tags/<version>` is immutable and is tied to the consumer's own
  released version — the very thing `adoptedVersion` reports. See **The release ledger**.
- **A PENDING hop leaves everything behind it PENDING**, because there is no version of it to
  require yet — a service cannot be shipping a library through a frontend that has not shipped the
  library.
- **The GITLINK hop is provable now, and it used to be the one that never closed.** A repository's
  own name is a coordinate in the `gitlink` ecosystem, so it joins the requirement at every hop
  beside whatever the release put into a registry; the evidence for it is the ledger and only the
  ledger, because no SBOM component is ever a gitlink. The pin's version is a COMMIT, so it is
  resolved through the SUBMODULE repository's own releases (matched abbreviation-tolerantly) to the
  version that commit belongs to, and that version is what the comparison sees. A commit the ledger
  cannot place is no match — the embedder pinned an off-release commit, or a release older than
  anything recorded.
- **`repositoryStatus` is joined LIVE from `mt_repository`**; `ABSENT` beside a PENDING row says the
  journey is waiting on something the catalog no longer lists.
- **`packages` is what the release put into a registry**, read from its `mt_artifact` rows through
  the same `ReleaseCoordinates` the closure derives coordinates from — so the label and the adopters
  cannot disagree about what was released. It carries no version, because every row of it is at the
  release's. Empty is ordinary: a `docs`-only release names no coordinate, and nothing pins a
  daemon.

The document is at `/maintenance/q/openapi`, the browsable UI at `/maintenance/q/swagger-ui`, and
readiness at `/maintenance/q/health/ready`. The client is served at `/` — this service has a host of
its own, `maintenance.<env>.<domain>`, and the `/maintenance` segment is the wire surface alone.

## Configuration

Every key below is defaulted in the domain jar
(`maintenance/src/main/resources/META-INF/microprofile-config.properties`) and overridable by
environment without a rebuild.

| key | default | what it decides |
|---|---|---|
| `qits.maintenance.targets.projects-url` | `https://projects.qits.${QITS_DOMAIN}` | where the SBOM check files its tickets |
| `qits.maintenance.targets.release-url` | `https://release.qits.${QITS_DOMAIN}` | where release requests are opened, read, joined and withdrawn (qits-release; qits-3841) |
| `qits.maintenance.targets.githost-url` | `https://githost.qits.${QITS_DOMAIN}` | where the manifests are |
| `qits.maintenance.targets.ci-url` | `https://ci.qits.${QITS_DOMAIN}` | which CI applies a bump |
| `qits.maintenance.targets.deployments-url` | `https://deployments.qits.${QITS_DOMAIN}` | which versions serve or would roll back; `GET /pins` keeps what those releases declared |
| `qits.maintenance.targets.system-url` | `https://system.qits.${QITS_DOMAIN}` | where the CI room is read: the targets' slots and leases (qits-1769) |
| `qits.maintenance.targets.artifacts-url` | `https://registry.qits.${QITS_DOMAIN}` | where the SBOM documents and the changelog listings are — a bare host, because both routes' whole paths belong to the caller |
| `qits.maintenance.registries.maven-url` | `https://registry.qits.${QITS_DOMAIN}/artifacts/maven/maven` | internal maven |
| `qits.maintenance.registries.npm-url` | `https://registry.qits.${QITS_DOMAIN}/artifacts/npm/npm` | internal npm |
| `qits.maintenance.registries.oci-url` | `https://registry.qits.${QITS_DOMAIN}/v2` | internal images |
| `qits.maintenance.registries.go-url` | `https://registry.qits.${QITS_DOMAIN}/artifacts/go/go` | internal Go modules, read as a GOPROXY (`<module>/@v/list`) |
| `qits.maintenance.mirror.maven-url` | `https://mirror.qits.${QITS_DOMAIN}/artifacts/maven/central` | Maven Central, cached |
| `qits.maintenance.mirror.npm-url` | `https://mirror.qits.${QITS_DOMAIN}/npm/npmjs` | npmjs, cached |
| `qits.maintenance.call-timeout` | `PT60S` | how long one peer call may take |
| `qits.maintenance.internal.maven-groups` | `eu.wohlben.qits` | which maven groups this platform publishes |
| `qits.maintenance.internal.npm-scopes` | `@qits` | which npm scopes it publishes |
| `qits.maintenance.internal.image-prefixes` | `qits/` | which images it publishes |
| `qits.maintenance.internal.go-prefixes` | `qits.${QITS_DOMAIN}` | which Go module paths it publishes: the prefix itself or a path below it. Third-party Go modules are never looked up or bumped |
| `qits.maintenance.sbom.sweep-cron` | `0 5 * * * ?` | re-queue artifact rows still PENDING, hourly. It never retries MISSING or FAILED |
| `qits.maintenance.sbom.check.pending-grace` | `PT24H` | how long a PENDING row is a queued fetch rather than a finding |
| `qits.maintenance.sbom.check.file-tickets` | `true` | **shipped on**: a check run files, comments and drops MAINTENANCE tickets; off returns to report-only, where a run calls nothing in qits-projects |
| `qits.maintenance.time-zone` | `UTC` | the zone the sbom sweep's cron and the bump dispatcher's quiet hours are read in |
| `qits.maintenance.bump.enabled` | `true` | whether a bump may be written at all: the dispatcher and every automation run that would commit |
| `qits.maintenance.bump.internal.auto` | `true` | whether the dispatcher opens main-only release requests for the repositories owed a bump and without a request |
| `qits.maintenance.bump.poll-interval` | `15s` | how often an unfinished automation run is looked at — and how often a dispatch is considered |
| `qits.maintenance.bump.dispatch.reserve-per-node` | `1` | how many release requests every node keeps free for normal development; bumps take only what is left of its `requestsAtOnce` (qits-4019) |
| `qits.maintenance.bump.dispatch.release-state-ttl` | `60s` | how long qits-projects' answer about one repository's open requests, or one request's state, is reused. `0` asks every tick |
| `qits.maintenance.bump.dispatch.quiet-hours` | *(empty)* | hours the dispatcher opens nothing in: `HH:MM-HH:MM[,…]` in `time-zone`, end exclusive, midnight-wrapping allowed |
| `qits.maintenance.bump.dispatch.retry-attempts` | `5` | how many times an automation is sent when qits-ci cannot be reached, answers 5xx (not 503) or records no run, before it ends FAILED |
| `qits.maintenance.bump.dispatch.retry-backoff` | `30s` | the wait before the second such send; it doubles before each later one |
| `qits.maintenance.bump.changelog-wait` | `PT1H` | how long an automation waits for a changelog whose release is RELEASED and still publishing (qits-1235), counted from the first dispatch that found it pending; it stays REQUESTED and is sent again every `poll-interval`, and once the wait is spent the missing changelog FAILS it |
| `qits.maintenance.bump.dispatch.refusal-ttl` | `6h` | how long a repository whose main-only request could not be opened (no catalog id, a refusal) is left alone before it is asked again |
| `qits.maintenance.environment` | `${QITS_ENVIRONMENT:dev}` | which environment's CI is recorded on a bump row |
| `qits.maintenance.automations.dependency-bump.enabled` | `true` | **the `dependency-bump` automation (qits-1133), and since R5 the one kill switch of the bump path.** Off (emergency only): the kind is not listed, planned or started, a row it opened before ends FRESH, a moved `mt_latest` re-plans nothing and the dispatcher opens no main-only request |
| `qits.maintenance.automations.packaged-recipes.project` / `.repository` | `qits` / `qits-ci-service` | where qits-ci's packaged release recipes live (qits-1178). `entity-diagram`, `screenshot-baselines` and qits-881's `cli-tapes` are answered DEFERRED and not run before QA, for a trigger that accepts `DEFERRED`, when the repository's QA names them under `check-outputs:`. That is read from the fold's `.config/qits/release.yml` (its own `release-request:` slot wins), else the repository's own recipe copy, else the packaged recipe read here at `main`. In doubt, the pre-run stays. The re-run door still runs them |
| `qits.maintenance.automations.settle.budget` | `5s` | how long `POST /release-requests/{id}/automations` waits for its settle (qits-1258, `SettleGate`) before answering what is stored and UNKNOWN "settling" for the rest; the settle keeps running. Keep it well under qits-projects' 10 s |
| `qits.maintenance.automations.settle.threads` | `4` | how many settles run at once, each of a different request (one per request at a time), on a pool of their own |

**Moved to qits-orchestrator, now inert (qits-2490)**: `qits.maintenance.scan.enabled`,
`qits.maintenance.scan.internal.cron`, `qits.maintenance.scan.external.cron` and
`qits.maintenance.sbom.check.cron`. The clocks they drove are qits-orchestrator's `scan` (00:30 UTC)
and `sbom-check` (02:15 UTC) kinds now, which call this service's doors on its own schedule. Nothing
here reads these keys any more; remove them from the deployment's extras at the next edit.

**The registry keys carry a PATH as well as a host**, because a registry is mounted under a prefix
and the prefix names the repository row it serves. Moving a row is then a deployment's decision.
**`targets.artifacts-url` deliberately does not**: `/artifacts/sboms/…` and
`/artifacts/docs/docs/@changelog/…` are qits-artifacts' own API rather than a mount, so the whole path belongs to the caller and lives in the code.

**Every peer is its own host** (qits-1424, feature qits-1406): `https://<label>.qits.${QITS_DOMAIN}`,
the label being the peer's published host (`registry` for qits-artifacts). No address names a wire
alias or an environment, and `QITS_DOMAIN` has no default: the tenant's
`quarkus.oidc.auth-server-url` (`https://idp.qits.${QITS_DOMAIN}/idp`) expands it at boot, so a
process without it refuses to start. Every call — the registry and mirror reads included — carries
the `qits` client's minted `Bearer <jwt>`, which the peer's own gate checks; nothing
here does the docker token dance or sends Basic. The npmjs cache moved first (qits-533).

**`bump.enabled` stops every write as well as the dispatcher**, which is the point: a platform that
wants to watch what *would* change for a week reads the inventory and pushes nothing.
`bump.internal.auto` only stops the dispatcher. **No scan bumps under any setting** — pressing Scan
asks what is out of date, and a bump is a release request's pre-run.

**Retired keys (qits-1133 R5), now inert**: `qits.maintenance.pre-run.upstream.enabled`,
`qits.maintenance.bump.internal.cron`, `qits.maintenance.bump.external.auto`,
`qits.maintenance.bump.dispatch.gated` and `qits.maintenance.bump.internal.window`. Nothing reads
them; remove them from the deployment's extras at the next edit, as below.

**`QITS_MAINTENANCE_BUMP_AUTO` is now inert.** Nothing reads it; MicroProfile does not fail on an
environment variable no key claims, so a live platform still carrying it is misleading rather than
broken. Remove it from the deployment's extras at the next edit of that file.

**One tier service by configured url.** qits-ci is per environment (`dev-qits-ci`) while this
service is platform tier, so a live platform injects the qualified name. Known debt, the same one
qits-configuration and qits-orchestrator carry.

**Outbound credentials are one named oidc client, `qits`** (epic qits-540 dossier, 'Plan (as of
2026-09-13)', C4). It used to be five — a token was cut for one service's own audience, so a
peer-scoped call needed a peer-scoped client — but every token now asks the one platform audience,
`qits-platform`, which every receiver accepts, so one client mints for every peer. Its id, secret and
idp address come from the deployer's `idp:client` resource alone: `.config/qits/deployments.yml`
declares it, and qits-deployments injects `QITS_RESOURCE_IDP_URL`, `QITS_RESOURCE_IDP_CLIENT_ID` and
`QITS_RESOURCE_IDP_CLIENT_SECRET`. Configure none of them, and the old `projects` client's extras set
nothing.

Three old named blocks are still shipped, `projects`, `ci` and `githost`, and none is a stub for a
client nobody configures: the container still carries `QUARKUS_OIDC_CLIENT_PROJECTS_{CLIENT_ID,
CREDENTIALS_SECRET,CLIENT_ENABLED}` and one leftover `_AUTH_SERVER_URL` apiece for `ci` and
`githost` — one such variable is enough to mint each map key, and both `client-enabled` and
`discovery-enabled` default to true when nothing says otherwise. Each block's three keys,
`client-enabled=false`, `discovery-enabled=false` and `token-path=token`, are what keep that client
from dialling its issuer during runtime init and failing the boot — `ci` and `githost` are pointed at
the now-retired `dev-qits-platform-idp` alias, so left alone either would fail outright rather than
build an inert client. Nothing injects any of them and no code asks them for anything. They go once
no such variable reaches the container any more — the config GC deletes the retired entries and the
deployer's extras file stops stating them (qits-375) — not before.

**One toggle reaches every peer, and there is no fallback any more (owner ruling 2026-10-18,
qits-543).** With the client on, all five peers — qits-projects, qits-githost, qits-ci,
qits-artifacts and qits-mirror — are called with a bearer and nothing else. With the client off, or
when it cannot mint, the call fails closed before a socket opens, naming the missing
`quarkus.oidc-client.qits` client: `PeerClient` no longer sends the forwarded `X-Qits-User`/
`X-Qits-Roles` pair at all, so there is no second credential left for an off client to fall back to.
There is no per-peer arming, and every one of the five accepts `qits-platform`.

**There was a sixth, `configuration`, and it went with the release trains** — as did
`qits.maintenance.targets.configuration-url` and `qits.maintenance.train.sweep-cron`. Nothing here
polls qits-configuration any more: the two release-train ends that were polled (an image becoming a
runtime pin, a daemon climbing qits-ci's ladder) were each the owning service's fact one click away,
and re-reading two peers on a timer bought failure modes for them. A deployment still setting
`QITS_MAINTENANCE_TARGETS_CONFIGURATION_URL`, `QITS_MAINTENANCE_TRAIN_SWEEP_CRON` or
`QUARKUS_OIDC_CLIENT_CONFIGURATION_*` is setting keys nothing reads; remove them at the next edit of
that file.

**The release ask needs no client of its own.** It is a qits-projects route, so it rides the `qits`
client's bearer every catalog read already mints; the route admits `qits:admin` and
`qits:system`, and `qits:system` is what every call here carries. There was a client for it once —
audience `qits-workspaces`, for the release door — and it went with the door, the same way the
`configuration` one went with the trains. A deployment still setting
`QUARKUS_OIDC_CLIENT_WORKSPACES_*` is setting keys nothing reads.

**The store** is its own PostgreSQL database, `qits_platform_maintenance`, declared by
`resources: postgresql:db` in `.config/qits/deployments.yml`. Twelve tables in four families:
`mt_repository`, `mt_pin`, `mt_group`, `mt_latest` (an inventory a scan replaces wholesale);
`mt_scan`, `mt_branch`, `mt_bump` (a log of what was asked and what came back, derivable from
nothing); `mt_artifact`, `mt_artifact_component`, `mt_artifact_edge` (what each released
artifact CONTAINS, replaced per artifact by each ingest — and the only foreign keys in the schema,
because both ends are this context's own); `mt_release`, `mt_release_pin` (what each released
TREE declared, rewritten per release by each recording); and `mt_sbom_check_run`, `mt_sbom_ticket`,
`mt_sbom_ticket_version` (V14 — the daily SBOM check's reports and the ticket it holds per
artifact, the last carrying one more part-of foreign key).

**A second database, `qits_platform_maintenance_eventstream`**, declared by
`postgresql:eventstream:<name>` beside it, holds the bus's outbox and the two durable consumers'
claim ledger and watermarks. It is qits-eventstream's, with its own Flyway lineage, and it is never
shared with the store above.

## Rollout needs

**The idp client `qits-platform-maintenance` is the orchestrator's shape plus one claim.** The
claim is not optional — it is a route this service cannot use without it.

| what | why |
|---|---|
| role `qits:system` | the machine role qits-orchestrator's client carries. It covers qits-projects' catalog, qits-githost's content policy, qits-ci's trigger and — since qits-ci a3ecce2 — the read-only run and repository routes the bump poller follows. |
| a qits-release serving `POST /release/api/repositories/{repoId}/release-requests` | **The release ask, and it needs nothing new here.** That route admits `qits:system` beside `qits:admin`, so the `qits` client's bearer already opens it and no `qits:admin` lands on a service — the bootstrap's "qits:admin is a person's role" doctrine stands. The routes left qits-projects at the qits-3381 cutover; since qits-3841 every release-request call goes to `qits.maintenance.targets.release-url` and none to qits-projects. |
| claim `project` = `*` | qits-ci's trigger calls `machineAuth.requireProject("*")`, which passes only for a token literally granted every project. The bump names one repository but the trigger route demands them all. Today the only such grant is qits-artifacts'; this service needs its own. |
| audience `qits-platform` | **The only audience the `qits` client asks for now** (C4) — one platform audience for every peer, not one per service. Nothing to grant beyond it: C2 makes `qits-platform` always allowed for any client, so the per-service audience list below is no longer needed for this service's own calls. |

In `qits-configuration` / `.qits-bootstrap.env` terms that is a client with `_ROLES` carrying
`qits:system` and `_CLAIMS_PROJECT: "*"`. The `_AUDIENCES` list that used to name `<env>-qits-ci`, `qits-projects`, `qits-githost`,
`qits-artifacts` and `qits-mirror` is inert now — every call asks for
`qits-platform` alone — and is removed once this repository's C5 cutover lands (C9).

**Gitlinks need the git host to report a tree entry's sha — written (qits-githost 33b0ccf), not
yet deployed.** That commit teaches `GET /git/<project>/<repo>/tree/<rev>[/<path>]` to answer a
gitlink entry as `{"name","type":"commit","sha","mode":"160000"}` while every other entry keeps its
two-field shape; `blob`/`tree` of a gitlink path stay 404 because the sha on the entry is the whole
answer. Against the deployed githost, which still collapses a gitlink to `blob` with no `mode` and
no object name, this service reads `mode` and `sha` off a tree entry when they are there and pins
**nothing** when they are not — a made-up version would be compared by the pending rule and then
applied into somebody else's repository. Both spellings (`mode` or `type`) are accepted here. Until
that githost release deploys, the fifteen `ci-event-upstream-frontend.yml` hop files still do the
work and nothing is lost.

**qits-ci answers the events with its packaged platform pipelines**:
`ci/src/main/resources/platform-pipelines/maintenance-bump.yml` for `MaintenanceBump` (its
`estate-pins` arm, left for the source-branch rows opened before qits-1258 — the group arm is
retired with qits-1133), and the shared
release-request-automation core for `ReleaseRequestAutomation`, which composes one kind file per
kind under `ci/src/main/resources/platform-pipelines/automations/<kind>.yml` (qits-978; this service no
longer sends `ScreenshotBaselines`). Until 2026-10-02 the bump pipeline was a wrapper file. A qits-ci without them records no run, and every bump ends FAILED with `no run
recorded for …`, which is the honest answer rather than a silent success.

**The bus needs one deploy and one check, in that order.**

- **Deploy A — the resource.** The second `resources:` line is read at the built sha, so the first
  deployment carrying it is what creates `qits_platform_maintenance_eventstream` and injects
  `QITS_RESOURCE_EVENTSTREAM_*`. The variables have no defaults on purpose: a container started
  without them dies at Flyway naming what is missing, and the health gate keeps the previous one — a
  loud, safe failure rather than a fallback store nobody meant. `QITS_EVENTS_URL` defaults to the
  qits-net alias `http://qits-events:8080` and needs nothing.
- **Deploy B — confirm the maven `packageName` against ONE live frame.** The three name spellings
  the release listener assumes are read off the `artifacts:` declarations committed in the
  platform's own `ci-event-release.yml` files, which qits-ci copies into the payload verbatim; maven
  is the one worth checking by hand, because it is the only name carrying a separator and a frame
  arriving as `qits-eventstream` rather than `eu.wohlben.qits:qits-eventstream` would write a row
  nothing joins to and say nothing about it. After the first internal release following the deploy,
  read that frame's payload and compare it with the same artifact's `mt_pin.name`.
- **Every consumer starts at the HEAD of the log.** `maintenance-internal-latest`,
  `maintenance-branch-tracking` and `maintenance-release-finalized` were each new storage keys, so every release published before the deploy
  is skipped. That is what qits-orchestrator's 00:30 scan is for (qits-2490); nothing has to be
  replayed by hand.

## Direct ingress (qits-3260)

The service serves `maintenance.qits.<domain>` itself, with `qits-ingress-core`. No edge sits in
front of it. `deployments.yml` sets two keys:

| `deployments.yml` | What happens |
| --- | --- |
| `tls: wildcard` | The deployer hands over the platform certificate from qits-certificates. At run time the library turns on TLS on 443 (`certificate_reload: restart`), the gate on 8080 and 443, CORS, 421 for a TLS request to another name, and a 5 s shutdown delay. |
| `ingress: direct` | qits-dns points the name at the service. This is the only mode. |

**The gate** accepts a `qits-platform` JWT, a `qits_tok_` (as a bearer or a Basic password,
introspected at idp with this service's own idp client), `Basic oauth2:<JWT>` and a Basic client id
and secret. The routes always see `Authorization: Bearer <JWT>`, so `@RolesAllowed` judges as
before. Without a credential only `/maintenance/q/health/*` answers, and the paths below; anything else is
401. If idp cannot be reached, the answer is 503. Inbound `X-Qits-*` headers are dropped unless the
caller holds a `qits:system` JWT.

**No anonymous path; session paths for swagger-ui.** `/maintenance/q/swagger-ui` and
`/maintenance/q/openapi` open with the `qits-session` cookie alone.

**Blast radius.** A wrong 401 here stops every pact provider's release build (the deployed-pacts
fetch is hard) and the release request automations. Such a release can still be rolled back: the
rollback is a qits-deployments call, which does not pass this service.

**What the native image resolves.** A native image reads `application.properties` (and
`META-INF/microprofile-config.properties`) at ordinal 0; the JVM build at 250. A line there for one
of the library's keys could hold in every test and not ship. `NativeConfigResolutionTest` resolves
the configuration the way the native image does and fails on such a line.

**Every caller, proven on 8080 and 443** (`ingress/IngressCallersTest`), in the credential form its
code sends:

| Caller | Credential | What the test does |
| --- | --- | --- |
| A pact provider's CI build (`qits artifacts fetch deployed-pacts`, `java-service` archetype) | the run's `qits_tok_` (`qits:ci-run`) | `GET /deployed-pacts?provider=` reaches the route |
| qits-toggles, qits-artifacts' gc, qits-projects, qits-orchestrator | their client-credentials JWT (`qits:system`) | deployed-pact interactions, pins, release request automations, a scan and the automation kinds reach their routes |
| The landing app | a person's JWT, from the landing origin | CORS preflight and the bump list |
| The `qits` CLI and its MCP service | a person's JWT; a `qits_tok_` | the bump list |
| A signed-in browser (`api-docs`) | `qits-session` cookie | swagger-ui and the API document; the API stays refused |
| The deployer's probe | none | `/maintenance/q/health/ready`; everything else is 401 |

The gate's idp calls are in the idp pact, made by the library's own `IdpCalls` in
`IngressIdpPactTest`.

**Revert:** delete `tls: wildcard`, or set `QITS_INGRESS_TLS_ENABLED=false` with `qits deployments
settings set` and deploy again.

## Building and testing

```
./mvnw clean verify -Dquarkus.http.test-port=0
```

Green on a clone with **no docker and no credentials** — the suite spawns its own PostgreSQL from a
Maven artifact (zonky) and the six peers are faked. It needs no node: this service serves no web
client.

`-Dquarkus.http.test-port=0` is not optional on the deployment host: Quarkus' default test port 8081
is the platform's own npm registry there.

Integration tests are skipped by default. `-DskipITs=false` runs `PackagedSurfaceIT` against the
fast-jar; `-Dnative` builds the GraalVM binary (`.sdkmanrc` names `25.0.2-graalce`) and runs it
against that.

The image is `docker/Dockerfile`, built from the repo root with the client bundle already in the
context — see `AGENTS.md`.

Release requests opened by this service always ask at the LOWEST priority — a dependency bump is never what anybody is waiting for.

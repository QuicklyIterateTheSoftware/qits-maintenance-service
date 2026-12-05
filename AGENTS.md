# qits-platform-maintenance — working notes

Read `README.md` first: it defines the model, the parsers, the pending rule, the bump round trip,
the routes and the config keys. This file is the working conventions on top of it.

## The rules that shape everything

**This service DECIDES; a CI step APPLIES.** It clones nothing, edits no file and pushes no ref. A
bump is a payload naming a file, a location and two versions, and the step that reads it is the only
thing that touches a repository. Anything that would have this process write into somebody else's
tree goes in the pipeline instead.

**The contract is pinned by `qits-maintenance-plan.md` in the qits-qits wrapper.** The route shapes,
the model, the config keys and the bump payload are written down there and three repositories build
against them. Changing one of those shapes is a plan edit and a conversation, not a commit here.

**A clone of this repo alone builds and tests green** — no monorepo, no docker, no prior `mvn
install` elsewhere, no credentials. That is why the poms duplicate versions instead of inheriting
them, why the suite spawns its own PostgreSQL from a Maven artifact, and why the peers are faked at
the client rather than stubbed with a server.

**The one thing it needs besides Maven Central** is the platform's own Maven repository, for
`qits-db-core`, `qits-auth-core` and `qits-arch-rules`. `<repositories>` in the root pom points at
`${qits.maven.repository.url}` (`https://registry.qits.wohlben.eu/artifacts/maven/maven` by
default), which answers 401 without the commissioned client; the image build overrides it through
`.qits-maven-settings.xml`, which mirrors the exact repository id `qits-maven` — an exact id match
is what gets past Maven's `external:http:*` blocker.

**The gate is `./mvnw clean verify -Dquarkus.http.test-port=0`**, and it needs BOTH a node on PATH
and `git submodule update --init`. Always `clean` — incremental compilation leaves stale generated
classes behind when a shape changes. Port 0 is not optional on the deployment host: 8081 is the
platform's own npm registry there.

**Anything returned as `Response.entity(...)` is invisible to the build-time Jackson analysis**,
which is what `api/ApiWireReflection` exists for. The 202 from a queued scan, the 202 from a
requested bump and the 202 from a manual sbom ingest are exactly such responses. A new response type joins that list in the commit that
adds it; the failure is a 500 in the native binary while every JVM test stays green.

**`bus/EventWireReflection` is the second registration and the same rule from the other side**: the
event bus binds through an `ObjectMapper` the library builds by hand, so every frame and payload type
is invisible to the same analysis. A new listener's payload record joins that list in the commit that
adds it. See "The event bus".

## The githost sync (TEMPORARY, qits-3140; removed in qits-3158)

**The one exception to "pushes no ref", and it goes with the cutover.** While the Java and the Go
githost run side by side (epic qits-3133), `githostsync/` keeps them equal, both ways. It is off
until `qits.maintenance.githost-sync.enabled` is true (default false). It uses
`qits.maintenance.targets.githost-url` and `qits.maintenance.targets.githost-go-url`. `bus/GithostSyncListener`
(`maintenance-githost-sync`) queues one ref per `SCMPublishCommit`, `SCMPublishTag`,
`SCMDeleteBranch` and `SCMDeleteTag` of either host. Only a frame whose `publisher` is on the
allowlist is taken: `java-publisher` (`eu.wohlben.qits:qits-githost-service`) and `go-publisher`
(`qits-githost-goservice`); any other is logged and dropped. The frame names a ref and nothing more.
`schedule/GithostSyncSchedule` runs the full reconcile; its first run copies every repository,
creating it on the missing host through the storage scheme (`/git/<repoId>`), with the other
host's default branch and names. qits-projects knows one githost only, so this is how the other
gets its repositories.

- **One thread of its own** (`GithostSyncQueue`), never the `WorkQueue`, and never inside a claim.
  Local bare mirrors under `work-dir` hold both hosts' tips: a cache.
- **A three-way compare per ref** against `mt_githost_sync_ref`, the value both hosts last held
  (V35). The host still at that base did not move, so the other's value is copied; with no base, a
  ref on one host only is copied, and a branch ahead on one host is fast-forwarded. **Only a stored
  base makes a delete**: copied only when the host still holding the ref holds exactly that base.
  An event never authorises a delete; with no stored base, a one-sided ref is copied back.
- **A first copy is one push**: when one host holds no ref of a repository, all the other's refs go
  in a single push, which the hosts' commit message check adopts unchecked as history written
  elsewhere. Ref by ref, history from before qits-706 would be refused.
- **Every branch and tag is synced**, `refs/heads/maintenance/*` included: bump runs and folds read
  those branches on whichever host serves reads. The hosts let a `-o qits.sync` push past their
  maintenance-prefix rule.
- **Its transport follows no redirect** (`http.followRedirects=false` in each mirror), so the
  bearer never leaves the two configured hosts.
- **`refs/heads/release/*` and `refs/heads/maintenance/automations/*` are copied by force** (owner
  ruling): qits-projects rebuilds each backing branch on every fold, and a bump run rewrites its own
  branch. The push still carries a lease on the value the target
  held, and such a branch never becomes a conflict ticket; if both hosts moved it, it waits for the
  next fold.
- **Never forced otherwise.** Anything else is a conflict: a MAINTENANCE ticket (`TicketClient`) filed once,
  recorded in `mt_githost_sync_conflict`, and left alone until either value changes. A push the
  host refuses is a conflict too. A push to the default branch carries `-o qits.release`, which
  the default branch's protection accepts for a fast-forward only.
- **Every push carries `-o qits.sync`**: the receiving host publishes no push events for it (the
  hosts accept the option from `qits:system` only), so qits-ci, qits-projects and the rest react to
  a push once, on the host that took it. The sync then sees no echo of its own pushes; were one to
  come, it would find both hosts equal and push nothing.
- **The credential is this service's own `qits:system` bearer** (`ServiceBearer` over
  `PeerTokens`), the one every service-to-service call carries. The hosts admit `qits:system` to
  the storage scheme (owner ruling qits-3092: it may call any API), and its pushes meet their
  ordinary rules for a `qits:system` client with no push scope; no rule names the sync.

## Reading another repository

**Resolve the head sha once, read every file at it.** `GitHostReader.head` reads the root tree at
`main` and takes `Git-Commit-Sha` off the answer, which resolves the branch AND proves the
repository is readable in one call. A scan that read manifests at `main` would produce an inventory
of whatever moved while it ran — pins that correspond to no commit that ever existed.

**A tree entry carries a name, a type and — where the host reports them — a mode and a sha.** The
last two are optional and absent on the deployed git host, which is what makes a gitlink readable in
principle and unpinnable in practice. Read them; never require them; never substitute for them.

**A 404 is not an answer until it has been asked twice.** The git host spells "no such revision" and
"no such path" the same way, so a 404 on a file is followed by the root tree at the same sha:
answered means ABSENT, 404 means GONE. The five-outcome vocabulary is qits-ci's
`HttpGitConfigSource`; keep them matching.

**Discovery is the ROOT plus the reactor and nothing else.** A recursive walk would read every
vendored file in every repository on the platform for a handful of pins, and it would pull in
`service/src/main/webui` — a gitlink to an SPA's own repository, which the catalog lists in its own
right. The module walk refuses any path containing `src/main/webui` outright. The gitlink ITSELF is
a pin — see GITLINK under "Parsers" — and that is a different fact from what it contains.
The one exception is `go.mod` (qits-3115): a Go module lives wherever its go.mod is, so ONE
recursive tree listing finds them at any depth. It reads only the go.mod files, never the rest, and
a repository that ignores `go` is not listed at all.

**Nothing over the wire throws.** A scan reads every repository in the catalog; one unreachable git
host must cost one row's status, not the run. Every failure comes back as a `PeerAnswer` carrying
the sentence.

**An unreachable repository KEEPS ITS PINS.** `markRepository` writes the status and leaves the
inventory alone — a peer that could not be asked is not evidence that a repository stopped pinning
anything, and wiping on every hiccup would make "pending" flicker to zero whenever the git host
restarted.

**A manifest the tree lists and the git host will not serve is that same UNREACHABLE** (qits-1172).
`root.hasBlob("pom.xml")` followed by a failed blob read used to parse as "no pom", and the scan
wrote the reduced set over `mt_pin` and `mt_main_pin` — which `GET /pins` hands the GC as complete.
`ManifestScanner.UnservedManifest` turns any non-FOUND read of a LISTED file (root pom, package.json
and its lock, a Dockerfile, `.gitmodules`, the `docker/` listing) into an UNREACHABLE `Read` or
`Pins`. A `<module>` pom the commit does not carry, or a `.gitmodules` path the tree lacks, is still
genuinely absent: no listing named it.

**A repository the CATALOG dropped does not, and that is the opposite case rather than the same
one.** `ScanService.reconcile` marks every unlisted row ABSENT with `dropped from the catalog` and
deletes its `mt_pin` and `mt_group` rows; the row itself, its `catalog_id` and the three log tables
stay. The scan used to only ever upsert, so a rename left the old name at OK with its pins for ever
— **measured 2026-09-03**: 96 rows against a catalog of 48, ~800 pending, and 23 of the first 30
nightly bumps FAILED with `no run recorded for MaintenanceBump` against ghosts. The difference
between the two rules is the EVIDENCE: an unreachable git host says nothing about anything, while a
catalog that answered its whole listing and did not name a repository has said something. That is
why the three refusals are absolute — a scan of ONE repository never reconciles (a listing of one is
evidence about one, and `ScanTrigger.EVENT` fires it on every push), a FAILED catalog read never
does, and a listing that is EMPTY never does. The last is spelled twice, in `ScanService` and again
in `MaintenanceStore.reconcileCatalog`, because reconciling against nothing empties the whole store
in one transaction. `ScanReconciliationTest` is where all five arms are pinned.

**A RENAMED row is retired by EVERY scan, a scan of one repository included (qits-1840).** A rename
keeps qits-projects' row id, so the old name and the new one share a `catalog_id`, and both stayed
OK until the nightly full scan — measured live with `qits-platform-access-cli` beside
`qits-platform-access-monorepo`, and bumps FAILING with `no changelog for qits-platform-access-cli`
in between. Every scan reads the WHOLE listing and filters it afterwards, and "the catalog answers
this row's id under another name and does not answer this row's name" is evidence about that row
alone, so `ScanService.retireRenamed` → `MaintenanceStore.retireRenamed` gives it the ABSENT
treatment with the same sentence. A listed name is never retired, a row with no `catalog_id` never,
and the failed-read and empty-listing guards hold as above. The readers agree: a shared id resolves
to the live row scanned MOST RECENTLY (`repositoryName`, `ArtifactGraph.names`), and
`ArtifactGraph.RepositoryNames` reads a retired old name OUT as the live name on its id and IN as one
of the live name's spellings, which `ChangelogRanges.ledgerOf` reads the release ledger under.

## Parsers

**XML-aware, never a regular expression.** A pom is read to find WHERE a version is set, and the
step edits by that location — so a wrong location is a wrong edit in somebody else's repository. A
line-based reader cannot tell a `<version>` inside `dependencyManagement` from one inside a plugin,
or a commented-out block from a live one. `manifest/Xml` is the DOM, with external entities and the
DOCTYPE off: every document comes off another service over HTTP.

**Expressions are resolved in the groupId and the artifactId, not only the version.** That is not a
refinement: the first live scan over 49 repositories DIED on `${project.groupId}` reaching
`URI.create` verbatim, because only the version was ever expanded. Maven's built-in coordinates are
resolved from the pom's own — with a module inheriting its parent's groupId and version, which is
maven's rule — and every spelling is known, `project.*`, the deprecated `pom.*` and the bare ones.

**A property is remembered, not merely expanded**, and a property defined in the ROOT pom makes the
pin belong to the ROOT pom. Recording the module would send the step to a file that does not hold
the value. A BUILT-IN is never a `property:` location: no file holds `${project.version}`.

**Anything still carrying `${` after that is RECORDED, not dropped and not guessed at.** It is
visible on the repository page as `kind: UNRESOLVED`, and nothing is asked of a registry about it.
A value that never became a version must never become a URL.

**THE REACTOR IS READ BEFORE IT IS PARSED, and that ordering is load-bearing.** "Is this dependency
one of our own modules" cannot be answered from a single pom, and it is what decides whether a pin
is bumpable at all. A one-pass parser offered `eu.wohlben.qits:qits-ci-domain` as an upgrade to
qits-ci — an offer to overwrite what its own release stamps. Two consequences, both in
`ManifestScanner`: a dependency whose `g:a` is in the reactor is `REACTOR`, and a **parent** that is
in the reactor is not recorded at all. A parent from outside it stays a pin.

**Only what has a line is a pin.** A maven dependency with no version takes one from a BOM; an npm
dependency the lock does not resolve is a lock out of step with its manifest; a `FROM` with a digest
or no tag has no order. None of them is recorded — an inventory entry nothing can bump is noise on
every page it appears on.

**Adding an ecosystem is a parser, a resolver and a pipeline step together.** Two of the three is a
column that fills up and never moves.

**GITLINK is the fourth, and its "resolver" is the BUS.** `manifest/GitmodulesParser` reads
`.gitmodules` for a submodule's path and — off the URL's basename, never the `[submodule "..."]`
entry — its repository name; the VERSION is the mode-`160000` entry the tree carries at that path,
because `.gitmodules` names a submodule and never its version. There is no registry to poll, so
`LatestResolver.resolvable` refuses the ecosystem and `bus/ScmEventListener` is the only writer of
its `mt_latest` row. `kindOf` hardcodes INTERNAL: a submodule is a repository on this platform's own
git host, so a config key for it would be a knob whose only correct setting is the default.

**And the half arms only against a git host that reports a tree entry's sha** — qits-githost
33b0ccf teaches `serveTree` to answer a gitlink as `type: "commit"` with `sha` and `mode: "160000"`;
the DEPLOYED githost predates it and still answers `name` and a two-valued `type`, collapsing a
gitlink to `blob`.
`GitHostReader` reads an optional `mode`/`sha` when they are there; `ManifestScanner` pins nothing
when they are not, which is deliberate — a made-up version here is compared by the pending rule and
then applied by the step, into somebody else's repository. `ManifestScannerTest` pins both arms.

## Versions

**A GITLINK PIN HAS NO ORDER AT ALL, and that is the one to get right.** It is a commit sha; nothing
ranks two of those, and maven's order would happily call one "newer" by reading the leading hex as
digits. `pending/PendingChanges.gitlink` therefore asks a DIFFERENCE — is the pin the commit the
repository's `main` head is — over `latest/GitlinkSha`, and refuses to answer when either half is
missing. **The gitlink latest is the release `main`'s head carries, never the newest tag cut**
(qits-1257): a release request tags at RELEASED and merges into `main` only at FINALIZED, and
qits-qits-rr-137 was rejected for pinning two releases whose publish failed. `latest/MainHeadLatest`
is the one rule, and it OVERWRITES (`recordGitlinkLatest`) because it reads the current head each
time — healing a row that named an unfinalized tag is a move backwards in version order.

**Three orders, because three ecosystems disagree.** Maven's is `ComparableVersion` — the class a
resolver ranks with, so this service and a build agree. npm's is real semver, which ranks
prereleases by rules maven does not share and disagrees outright on `1.0.0-1` against
`1.0.0-alpha`. An OCI tag is read as a version when it starts with digits and ignored when it does
not: `latest` is a moving reference and `jdk-25` is an upstream's naming.

**`mt_latest.latest` is the highest RELEASE**, falling back to a prerelease only when a dependency
has never published one. One column serves every pin of that dependency, so a release candidate
sitting in it would — by the pending rule — hide every stable upgrade from everyone with a released
pin. The fallback is what keeps SNAPSHOT-only artifacts visible, which is the case the pending
rule's "unless the pin is one too" is written for.

## The worker

**ONE THREAD for the whole service**, scans and bumps alike. A scan rewrites the inventory a bump
reads to compose its payload; two at once would let a bump send a payload computed from a repository
half-rewritten. It also means the git host and the registries see one caller.

**A second run onto one branch is refused earlier still**, by `MaintenanceStore.openAutomation`,
whose active-row check is **inside** the opening transaction — a person and a fold arriving together
is the ordinary case, not a race worth losing. **The property being protected is a REF**: an
AUTOMATION row locked exclusively — `AutomationService`'s re-run door — locks on `(repository, kind,
branch)`. (The retired group bump locked on `(repository, group)` through `openBump`; both went with
qits-1133 R5.)

**A task never throws out of `WorkQueue`.** A thrown exception would lose the sentence; every task
logs its own failure and ends.

**AND THE ROW IS CLOSED BY THE TASK, not by the queue.** `WorkQueue` logs and moves on, which is all
it can do — it does not know what a task was writing. The first live scan died inside a latest
lookup, the queue logged it, and the scan row stayed RUNNING for ever: a scan that is not running
and does not say so is worse than a failed one, because nothing can tell it from a slow one. Every
level now closes what it opened — the lookup answers with an error column, the repository loop marks
one row UNREACHABLE, and `ScanService.run` closes the scan FAILED with the sentence.

**A restart FAILS scans and RESUMES bumps** (`work/RestartRecovery`), because the work lives in
different places. A scan's is in the process — reads it made, a position in a loop nothing recorded
— so a successor cannot resume it and must not pretend to; the next schedule is minutes away. A
bump's is qits-ci's: the run outlived this service and its answer is still there to read, so failing
the row would throw away a branch that may already have been pushed. The ordinary sweep is the
recovery, and recovery only starts it early.

**`awaitIdle` is a barrier task, not a queue-length check.** The executor is single-threaded, so
work that reaches the front after the barrier does not exist yet.

## Bumping

**EVERY ROW THIS SERVICE STILL WRITES IS AN AUTOMATION (qits-1133 R5).** The GROUP bump — a
`maintenance/<group>` branch this service named, created, tracked in `mt_branch`, released and let
the release delete — is retired: R2 switched it off and R5 removed its code, its doors, its window
and its cron. `BumpMode.GROUP` stays as a read-only word for the history rows `GET /bumps` still
lists (and the fallback `BumpMode.of` reads an unknown word as); V22 closed every GROUP row that was
still going. See "Group bumps are retired" below.

**TARGETED and BASELINES were two more modes, each written by hand with its own dispatch and its own
ending, and V18 folded both into AUTOMATION** (see the next paragraph): a TARGETED bump wrote a branch
the CALLER named and owned, a workspace branch whose release request wanted its gitlink pins *in the
fold* CI gates rather than banked by the release afterwards; BASELINES rendered screenshot references
onto a branch of this service's own and joined it to the request. `BumpMode.TARGETED` and
`BumpMode.BASELINES` still exist, **read-only, because something still reads the word, not a row**:
`Inventory.bump` composes the wire's `mode` field as `BumpMode.of(row.mode).name()`, and
`golden-masters/pending-bumps/listPendingBumps.json` pins a `mode: "TARGETED"` row on the wire —
dropping the constant would silently reclassify that row as GROUP rather than removing anything dead.
`V12__bump_mode.sql` introduced the column and argues what TARGETED got right that GROUP would not;
`V16__bump_work_item.sql` added the `work_item` column BASELINES needed for its commit subject's
scope, with no migration of its own for the word itself — `mode` was already free text.

**Both doors that wrote those two modes are retired (qits-1006).** `POST
/repositories/{name}/branches/bumps` (`BumpService.requestTargeted`) and `POST
/repositories/{name}/release-requests/{requestId}/screenshot-baselines`
(`BumpService.requestBaselines`, CLI `qits maintenance screenshot-baselines`) both answer 404 now;
nothing calls either delegate, which is gone with them. The one address left for either regeneration
is the automation engine below — the fold trigger for the automatic case, `POST
/release-requests/{id}/automations/{kind}/runs` for a manual re-run.

**SINCE V18 BOTH ARE RELEASE-REQUEST AUTOMATIONS (qits-978), AND A KIND IS A COLUMN.** TARGETED and
BASELINES were the same machine written twice; they differed only in whose branch the commit lands
on. `automation/ReleaseRequestAutomation` is the interface (kind, label, applicability, plan,
pipeline, committable paths, target), every implementation is a CDI bean, and
`automation/AutomationService` is the one engine: qits-projects posts every fold to `POST
/release-requests/{id}/automations`, each kind is settled (applicability → carry-over → plan → a row
or FRESH), runs go out at most one per (request, kind, branch) and only while a CI lease is free
(qits-3233: `bump/CiRoom`, the read the bump dispatcher uses — qits-system's free CI leases minus
qits-ci's `queued`; a sweep reads it once and counts down per accepted run; unreadable starts nothing
and WARNs; no cap, no knob), and one ending reads the target — an own branch is head-compared and joined, a source branch is the
run's verdict. Rows are `mode = AUTOMATION` with `automation_kind`, `fold_sha`, `previous_fold_sha`,
`automation_only` and `automation_extras`; `BumpMode.TARGETED`/`BASELINES` are read-only words for
rows V18 has not reached. **Carry-over is the loop's terminator**: a fold whose changed paths all lie
under the applicable kinds' committable paths, after a FRESH or COMMITTED fold, is FRESH with no
run — which only holds while no automation's output is another automation's input, so keep kinds'
paths disjoint (`AutomationRegistryTest`). The re-run door opens a row the
same way the retired doors used to, through `AutomationService.run`; a kind whose plan IS its
change list (`planIsTheChangeList()`: `estate-pins`, and any SOURCE_BRANCHES kind) is planned there
too, and a FRESH plan is recorded rather than run. **`estate-pins` is qits-projects'
`EstatePinRefresh`, ported** (qits-999): a wrapper (archetype `PROJECT`), each `.gitmodules` entry
naming a sibling of the same project with an `mt_release` is compared against the gitlink at its
path, and the change list is byte for byte what `HttpEstatePins` used to send — which is why
`automation/WrapperGitmodules` ports the wrapper's own reader rather than using `GitmodulesParser`.
No difference is FRESH with no run, and that is the estate loop's terminator.

**A RE-RUN THE DOOR OPENED FOLLOWS THE REQUEST'S FOLD (qits-1726), AND ITS OLD ROW SAYS WHERE IT
WENT (qits-2065).** Only the door asks for a run again (a kind QA checks is just DEFERRED at the next
fold), so `AutomationService.rerunOnTheCurrentFold` opens a door row that a re-fold superseded again
on the current fold. That covers the dispatch path, a red ending and a fold that is gone. The order
matters: the old row is finished SUPERSEDED first, because `start` opens exclusively and would 409 on
the still-active row. Only then is the re-run opened, and `MaintenanceStore.bumpMessage` rewrites the
old row's sentence with the outcome: `re-opened there as <row id>`, `re-opened as <row id> at fold
<sha12>` when the new row's fold is not the one the sentence already names, or `not opened again:
<reason>` (the 409's message, a closed request, a kind no longer offered, or a FRESH re-plan). Read
it with `qits maintenance automations --request <rr> --fold <old fold>`. A row that
`MaintenanceStore.supersedeWaitingRows` supersedes, a waiting row overtaken by a fold row of its
kind, is not a door re-run and keeps its own sentence.

**A FOLD THE REQUEST IS BACK ON IS DECIDED AGAIN (qits-3237).** A request can return to a fold it
left: a source moved out refolds it onto an earlier fold, such as the commit of the one source left.
That fold's waiting rows were superseded by the fold that followed, and answering from them told
qits-projects SUPERSEDED for ever (qits-githost-goservice-rr-6, stalled an hour). Now, when every row
of a kind at the fold is SUPERSEDED and qits-projects says the request stands on exactly that fold,
`trigger` decides the kind again, and the FOLD dedupe in `openAutomation` skips SUPERSEDED rows. The
read door answers such a kind UNKNOWN, so qits-projects' sweep posts the fold again. A late post
about a fold the request has left, or an unreadable request, still gets the rows' answer.
`withoutSupersededHistory` keeps a SUPERSEDED row that ended before the kind's newest live row was
opened out of the fold's state. `AutomationTriggerTest` pins all three.

**SINCE qits-1258 ESTATE PINS ARE AN OWN-BRANCH KIND, PLANNED AT THE FOLD.** It used to be the one
SOURCE_BRANCHES kind: per source branch (never main) it read the root, `.gitmodules` and one listing
per component directory, and wrote one `bump(targeted)` commit onto each lagging branch. A
nine-branch wrapper request (qits-qits-rr-137) made that hundreds of git-host reads per settle —
past qits-projects' 10 s timeout, whose retries then piled up until no request on the estate moved
for an hour — and dozens of commits on agents' branches that folded into each other until the
breaker tripped. Now it reads the FOLD: `.gitmodules` and ONE recursive listing
(`GitHostReader.recursiveTree`, `GET …/tree/<sha>?recursive=true`, answered with `"recursive":
true` and every entry's `path`); a git host that answers without the flag gets the old
per-directory listings, each directory once. A RUN plan is ONE commit onto
`maintenance/automations/estate-pins/<request>` through the shared core (`automations/
estate-pins.yml` in qits-ci: `changes` in the `Change` entry shape, gitlinks only, plus
`commitPaths`), joined at `LOWEST`. Its `inputPaths` are `.gitmodules` and the declared gitlink
paths, so its own commit's re-fold is planned again (and found FRESH), while a fold that touched
none of them carries. **Rows opened before qits-1258 are still on source branches**:
`AutomationService.target` reads a row of an OWN_BRANCH kind whose branch is not an automation's own
as SOURCE_BRANCHES, so it is still sent through `maintenance-bump.yml` under the sentinel
`EstatePinsAutomation.TARGETED_GROUP` (`"targeted"`, a LABEL rather than a key — `mt_bump.mode` is
the discriminator) and ended by its run's verdict. `Target.SOURCE_BRANCHES`, `dispatchSourceBranch`
and `finishSourceBranch` stay for exactly those rows.

**THE SETTLE DOOR IS GATED (qits-1258, `automation/SettleGate`).** `POST
/release-requests/{id}/automations` no longer settles on the HTTP thread: one settle per request at
a time (an ask for the fold in flight joins it; a newer fold waits for the older, within its
budget), on a pool of its own (`qits.maintenance.automations.settle.threads`, 4 named daemon
threads, a bounded queue of 64 — never the `WorkQueue` thread), and the door answers within
`qits.maintenance.automations.settle.budget` (5 s): what is stored for the fold, every other kind
UNKNOWN "settling: …" (`AutomationService.settling`). The settle keeps running and stores its rows;
the next ask joins it or, once it has finished and left the table, runs `trigger` again, which is
answered from those rows. The cheap checks (`AutomationService.validate`) run before anything goes
to the pool, and a settle that fails within the budget rethrows its own exception, so a 400 or a
404 reaches the caller as before (`SettleGateTest`).

**THE PRE-RUN HAS TWO STAGES (qits-1133), AND `dependency-bump` IS THE FOURTH KIND.** Every kind
says its `Stage`: SOURCE (`estate-pins`, `dependency-bump` — build inputs) is settled first, DERIVED
(`screenshot-baselines`, `entity-diagram`, qits-881's `cli-tapes`, qits-1516's `golden-recordings-*`, qits-1958's
`entity-exposure` — built from those inputs) is neither planned nor stored
until every applicable SOURCE kind is FRESH at the fold, and answers WAITING until then. Carry-over is
per stage: a DERIVED kind's union is its own stage's paths, so a SOURCE commit (a pom the bump moved)
re-runs it, and a kind that declares `inputPaths()` (`entity-diagram`: `**/*.java`, `**/pom.xml`;
`entity-exposure`: those two and `.config/qits/release.yml`, never the `docs/entities.json` it writes;
`dependency-bump`: its manifests, `.gitmodules`, `maintenance.yml`, `repository.yml`; `estate-pins`: `.gitmodules` and
its gitlinks) carries exactly when the fold
touched none of them. `committablePaths` stay pairwise disjoint across ALL kinds; "no output is
another's input" holds within a stage and from DERIVED to SOURCE (`AutomationRegistryTest`), and a
RUN plan naming another applicable kind's path is refused FAILED at run time (`AutomationService.clash`).
`dependency-bump` plans AT THE FOLD through `ManifestScanner.pinsAt` and the pending rule, minus
`ignore:` and the new `hold:`, never a wrapper's gitlinks (estate-pins' own), nothing at all (FRESH)
when the fold's own `dependency-bumps` / `repository.archived` turn the bumps off (qits-1784, see
below), and INTERNAL pins only
— EXTERNAL ones solely in a MAIN-ONLY request the dispatcher opened (`mt_release_request.purpose =
MAIN_ONLY`, V21); a person's request, and a legacy group bump's, get internal pins only. Its
payload carries `changes` in the `MaintenanceBump` entry shape
— each internal one with its `changelog` range, proved at dispatch (qits-893) — and `commitPaths`, the
files they touch; every own-branch join is sent at `LOWEST`. WAITING and NOT_APPLICABLE reach the
wire only when the trigger body `accepts` them; otherwise the answer is the pre-1133 one. The
upstream hook (`automation/UpstreamReplan`) and the dispatcher's main-only LOWEST requests are
always on: R5 removed `qits.maintenance.pre-run.upstream.enabled` with the group path it fell back
to. **The one kill switch left is `qits.maintenance.automations.dependency-bump.enabled`** (default
true): off, the kind is not listed, planned or run, a row it opened ends FRESH, the hook re-plans
nothing and the dispatcher answers DISABLED (`DependencyBumpSwitchedOffTest`). **The same hook
re-plans `estate-pins` (qits-1224)**: `ScmEventListener` calls `UpstreamReplan.released` once the
ledger row is written — not off `latestMoved`, which fires before it, and the estate plan reads
`mt_release` — and every open, not-READY request of every `PROJECT` repository of the released
repository's project is re-planned through `AutomationService.replan`, past its stored per-fold
FRESH (`EstatePinsUpstreamReplanTest`).

**KINDS QA CHECKS ARE DEFERRED (qits-1180).** `entity-diagram`, `screenshot-baselines` and
qits-881's `cli-tapes` say `checkedByQa()`. Where the repository's QA names them under
`check-outputs:` at the fold (`QaChecks`, qits-1178:
its `release.yml` slot, else its own recipe copy, else qits-ci's packaged recipe; in doubt, no) and the trigger
`accepts` DEFERRED, they are not planned or run: answered DEFERRED, never
stored, unless the previous fold's outcome carries over (then FRESH, as today). Applicability is still
decided and their paths stay in the union. Any other caller gets today's pre-run. The re-run door
runs them either way (`QaCheckedAutomationTest`).

**`entity-exposure` (qits-1958) is not one of them.** It regenerates the entity exposure map
(qits-1945) by running `EntityExposureTest` with `-Dgolden.update=true` at the fold, and applies
exactly when the fold's `.config/qits/release.yml` declares `contracts.entities` — never from the
repository's name. It commits exactly that declared path (`docs/entities.json` by convention). Its
`checkedByQa()` is false, as for `golden-recordings-*`: the gate's own `EntityExposureTest.map`
fails a stale map as a test failure, so the kind runs before QA instead of being DEFERRED. Its
other rules still fail in update mode on an unmarked entity, so that run fails and commits nothing.

**GROUP BUMPS ARE RETIRED (qits-1133: switched off in R2, removed in R5).** Nothing writes a
`maintenance/<group>` branch, and there is no code left that could: no `BumpService.request`, no
group dispatch, poll ending or release ask, no `BumpBase`, no `schedule/BumpSchedule` (the 02:00
cron and its ungated loop), no dispatch window (`mt_bump_window`, dropped by V22, and the `GET/POST/
DELETE /bumps/window` doors), and no group door (`POST /repositories/{name}/groups/{group}/bumps`
answers 404). `groups:` in `maintenance.yml` is IGNORED with a WARN rather than parsed — a file
written for the old service must not turn its repository into a CONFIG_ERROR — while `ignore:` and
`hold:` apply as before, and every repository's groups are the kind pair (`dependencies` INTERNAL,
`external` EXTERNAL). A GROUP row found REQUESTED or RUNNING (V22 closed them all, so only a hand
insert gets here) is closed NOTHING_TO_DO with `converged`, unsent and unread. The only
`CiClient.trigger` with the MaintenanceBump event left is `AutomationService.dispatchSourceBranch`
(`estate-pins` rows opened on a request's source branch before qits-1258, label `targeted`). **`bump/LegacyGroupBranchSweep`
is kept** — idempotent, and it cleans up a group branch somebody pushes by hand: it rides
`AutomationBranchSweepSchedule`, per repository it lists the branches, retires `mt_branch` rows whose
branch is gone, and for each `maintenance/<group>` (one segment — never `automations/` or
`baselines/`) withdraws every open request whose BRANCH sources are all main or `maintenance/`
(reason naming qits-1133), leaves a person's open, deletes the branch through `GitHostRefs` and marks
the row `RETIRED` — terminal, `recordBranch` never rewrites it. It waits rather than guesses: a
RELEASED request naming the branch, an unreadable read or an untaken withdrawal keeps the branch for
the next pass. `bump/GroupRetirementTest` pins all of it.

**AN OWN-BRANCH AUTOMATION'S BRANCH IS DELETED BY THIS SERVICE ONCE ITS REQUEST IS CLOSED** — the
one ref this service writes itself, confined to `maintenance/automations/`. A request that releases
deletes its named sources; one that ends any other way (WITHDRAWN, OBSOLETE, FINALIZED without the
branch ever joined) left it behind for ever, and no agent may push to the namespace.
`automation/AutomationBranchSweep`, on the worker via `schedule/AutomationBranchSweepSchedule` (5
minutes after boot, then hourly — no event announces a withdrawal), lists each catalogued
repository's branches (`GET /githost/api/repositories/{catalogId}`) and deletes through
`githost/GitHostRefs` (`DELETE …/branches/{name}`, `qits:system`). **Closed is qits-projects'
`ENDED` set and nothing else** — FINALIZED, WITHDRAWN, OBSOLETE; REJECTED, FAILED and CONFLICTED
re-arm on the next fold and RELEASED is mid-pipeline, so they are open. A request qits-projects
404s goes once this service's last row on the branch is older than seven days (or there is none);
any other unreadable answer keeps it, and a branch with a REQUESTED or RUNNING row is never
touched. A failed delete is a WARN and the next pass's retry; an already-gone branch is success.

**THE DISPATCHER OPENS A MAIN-ONLY REQUEST WHERE A REPOSITORY HAS NONE (`bump/BumpDispatcher`).**
Every 15 seconds (`BumpDispatchSchedule`) it walks the inventory: a repository is OWED when it is
OK, its bumps are on (`mt_repository.dependency_bumps`, V29, qits-1784 — off for `dependency-bumps:
false` in its `maintenance.yml`, or for `repository.archived: true` in its `repository.yml` with no
switch set; the row stays OK and keeps its pins, and `UndeclaredRequestWithdrawal.sweepBumpsOff`
withdraws its open main-only requests on a full scan and on a scan of that one repository) and an
INTERNAL pin is behind its latest (the `dependencies` group of `PendingChanges`, read off main), and
HELD when it has any open release request (its pre-run carries the bump, and `UpstreamReplan`
re-plans it) or when the main-only request this service last opened for the exact same pending set
is on its way, shipped, or was withdrawn by its own pre-run. A person's withdrawal frees it; an
unreadable answer holds. Gates in order: `bump.enabled`, `bump.internal.auto`, the dependency-bump
switch; nothing owed; `bump.dispatch.quiet-hours`; the CI room (qits-1769: qits-system's connected,
unquarantined targets' free CI slots by its `SlotAllocator` rule, minus qits-ci's `queued` runs and
our REQUESTED rows, so a lease a waiting automation needs never goes to a bump; one `bump/CiRoom`
read for both; a target's `maximums.ci` caps its share, qits-2094; either read unreadable is
busy, no target able to host CI is NO_SLOTS); then `BumpOrder.nextUpTo`, bottom of the chain first
and LONGEST OWED first (qits-2094: `mt_repository.owed_since`, V32, stamped by `tick()` only — blocked
and refused repositories included, held ones not, a request already carries their debt — and cleared when the walk finds nothing pending or the
main-only request opens; least-recently-dispatched alone starved a repository that releases often),
then least-recently-dispatched (`MaintenanceStore.lastDispatchedAt`, the newest MAIN_ONLY
`opened_at`, so the alphabet is never the tiebreak) — except that a repository owed a
RE-OFFER (`mt_repository.reoffer_owed_at`, V28, qits-1578) sorts before every unmarked one. The mark
is set when a `dependency-bump` row ends SUPERSEDED because its request CLOSED — asked again at
dispatch, so a row that waited REQUESTED while its request released is never sent onto a fold
branch that is gone, and asked at a red ending, since a closed request keeps its `mergedSha` — or
when its request RELEASES at the very fold a COMMITTED `dependency-bump` row pushed on top of
(qits-2290, `bus/ReleaseReleasedListener` → `automation/StrandedBumpReoffer`: qits-projects does not
refold for that push, so the commit is not in the release) — and cleared when the main-only request
is opened. It only reorders: `held()` never reads it. A pick is
`ReleaseRequestClient.requestMainOnly` — `POST …/release-requests` with `branch = main` and
`priority = LOWEST` — recorded with `recordOpenedRequest(MAIN_ONLY, changes)`; a repository with no
catalog id, or a refused ask, is set aside for `bump.dispatch.refusal-ttl` (in memory). No
`mt_bump` row is written for it: the bump is the pre-run's `dependency-bump` row. `explain()` is the
same reasoning with nothing done, and `standing()` serves it with the whole owed set at `GET
/bumps/standing` (qits-1696, the read roles); a read shares only `held()`'s TTL caches and the
forgiving of aged refusals with the next tick, never adds a refusal and never opens a request.
**A cycle break rides beside READY picks** (qits-1696): at most one per tick, with room the READY
ones left, and only for a free candidate whose every owed upstream is free and waits back on it.
A scan never asks for a bump: a scan is a READ whose schedule is set by how fast facts go stale.

**The event id IS the bump row id**, and qits-ci dedupes on (event id, repository, config path). A
dispatch whose answer was lost records no second run when it is retried. Never generate a fresh one.

**Four answers, four meanings.** 503 is RETRY and the bump stays REQUESTED with its changes. A 200
with no run id, no answer at all, and any other 5xx are TRANSIENT (qits-1183): qits-ci records a run
only if the payload's repository and step images could be read in that evaluation, and a restarting
qits-ci answers nothing, so the row stays REQUESTED and is sent again with a doubling backoff, a
bounded number of times (`mt_bump.dispatch_attempts`, `dispatch_retry_at`), then FAILED. Anything
else non-2xx is FAILED at once. Treating an empty `runIds` as success would report a branch that was
never written.

**A bump proves its changelogs before it is sent (epic qits-893).** `bump/changelog/ChangelogRanges`
decides, per INTERNAL change, the releases of its source repository after the old pin up to the new
one, floored at the repository's oldest published changelog, and `ChangelogClient` reads the docs
store's listing (`PeerTarget.ARTIFACTS_DOCS`, the same bare-host key as the SBOM route). A missing
changelog, or an internal coordinate `ArtifactGraph.producers()` cannot name a repository for, FAILS
the bump with the sentence — the owner's rule is "error, not workaround" — and an unreadable store
is a RETRY. **A changelog still being published is a WAIT (qits-1235)**: a tag re-plans the estate
pins within seconds, minutes before the release's PUBLISH run stores the changelog, so a version no
FINALIZED request cut and some RELEASED request cut with its publish run not begun, PENDING, RUNNING
or UNKNOWN stays in the range and leaves the row REQUESTED (`BumpService.changelogsPending`). The
sweep sends it again; `mt_bump.changelog_pending_since` (V26) counts from the first such answer, and
past `bump.changelog-wait` the pending release is the missing-changelog sentence and the row FAILS. Every path that carries changes proves them: the own-branch payloads of `estate-pins` and
`dependency-bump`, and a legacy estate-pins source-branch run (`AutomationService.changelogs`, serialized by the
shared `CiClient.changes`). The payload NAMES the changelogs (`changelog: {repository, versions}`) and never carries
their text: it reaches the step as one environment string, so the step's CLI fetches them. Tests
that bump the fixture's internal pins seed the producers first (`Fixture.seedProducers`,
`StoryCatalog.seedProducers`); without them every such bump fails, by design.

**`BumpPayload.problems` refuses on this side what the step refuses on that one.** The step holds
`to`, `group`, the refs and the manifest path to the same rules; failing here puts the reason on the
bump row instead of in a step log somebody has to go and read.

**The dispatcher's ask is addressed by `mt_repository.catalog_id`**, the `id` qits-projects' own
listing answers, which `CatalogReader` has copied onto the row since V5: that route resolves its path
parameter against qits-projects' repository table and nothing else. Nothing merges and nothing is
released at that call — a release REQUEST is OPENED, its pre-run writes the bump, the quality gates
settle the fold and Auto Release tags it. A 401/403 is classified RETRY rather than refused, so a
grant that has not landed heals by itself; any other 4xx is a refusal; the bearer is the one `qits`
client every catalog read mints.

## Persistence

`MaintenanceStore` is the only writer. **Every METHOD is a `DbRetry.inNewTx` — reads included — and
every write ends in a flush**: `inNewTx` owns the transaction boundary, which is the only way a
retry can tell "the body threw, so it certainly never committed" from "the transaction manager
reported it" — Narayana spells a lost commit and a real rollback with the same exception.

**The reads are in for a second reason, and it is why the rule is UNIFORM rather than audited.** A
durable frame is handled inside the eventstream datasource's claim transaction. Neither datasource
is XA and Narayana admits one last resource, so a BARE read on the `maintenance` datasource from a
bus path enlists a second one into that claim — "Failed to enlist / Exception in association of
connection to existing transaction" — every frame is then classified retryable and the consumer
wedges for ever behind one of them. Measured twice: **2026-09-02** through `repositoryName`, and
**2026-09-03** through `groups`, reached from `ScmEventListener.onMaintenanceBranchReleased`. The
first fix spot-audited the four methods a listener was then known to touch and the second wedge came
through a fifth, so spot-auditing is not the rule any more. The only three methods here that own no
transaction are `writeJson`, `readStrings` and `readObjects`, which are static column codecs and
touch no datasource. A caller that is not a listener pays one transaction it did not need, which is
the cheap side of the trade; the entities are flat — no association, nothing LAZY — so a row read
inside its own transaction is fully materialized before it detaches, and nothing outside the store
mutates one.

**`bus/ClaimTransactionTest` is what holds that.** It opens a transaction with the eventstream
datasource enlisted, walks every read the store offers and then writes, and drives `onFrame` inside
the same sandwich. The other bus tests drive `onFrame` against a store whose tables are maps, which
is exactly why they stayed green through both outages.

**Every method is `@ActivateRequestContext`**, because the caller is usually the worker thread and a
Hibernate session is bound to that context. A route's call already has one, so the annotation covers
both callers.

**Set every field BEFORE `persist`.** `replaceInventory` runs a delete query right after, and
Hibernate flushes before a query — a row persisted with its not-null columns still unset fails the
flush rather than the insert, naming a column nobody was writing at the time. Measured, not
theoretical.

**One repository's inventory is replaced in ONE transaction.** A scan that committed the delete and
failed the insert would leave a repository looking as though it pins nothing — which is also what
"nothing pending" looks like.

Schema changes go in `maintenance/src/main/resources/db/maintenance/migration/`, hand-written, its
own lineage on its own datasource. Keep appending, never edit an applied migration.

New ids are UUIDv7: mint them with `eu.wohlben.qits.id.Ids.newId()`; a SQL backfill that mints ids
uses `uuidv7()`. `UUID.randomUUID()` only for secrets, nonces or kept prefixes, under `@RandomUuid`
(qits-2910).

**`ScanTrigger` and the five status enums are `@Enumerated`-style string columns under no check
constraint, so a new value is one enum constant and no migration.** `ScanTrigger.EVENT` arrived that
way. The invariant lives where the writes are — `ScanService.request` is the only writer of
`mt_scan.trigger` and it takes the enum.

## The dependency graph

**An SBOM says what a released artifact CONTAINS; `mt_pin` says what a bump EDITS. They relate by
`(ecosystem, name)` and they never merge.** That sentence is written into `V3__sbom_graph.sql`,
`MtArtifact`, `ArtifactGraph` and `RepositoryDetailDto` because it is the one thing a later change
will be tempted to undo. Neither can answer the other's question: an SBOM holds resolved coordinates
and cannot name `property:qits.eventstream.version`, and a manifest holds what its author wrote down
and cannot see what the resolver pulled in behind it. Merging them would produce either an inventory
nothing can bump or a page that cannot answer an advisory.

**THE ROW IS THE OUTBOX AND THE FETCH IS NEVER INSIDE THE CLAIM.** `SoftwareReleaseListener` writes
an `mt_artifact` row PENDING and submits to `WorkQueue`; `SbomIngestService` does the call. A
listener that fetched inline would hold a durable claim open across another service's HTTP call, and
a qits-artifacts that was slow would make one release an event redelivered for ever with this
consumer's watermark stuck behind it.

**404 is MISSING, no timer of its own retries it, and that is not laziness.** The route is newer than
most of what the platform has released and a released version is immutable, so a retry asks about the
same bytes. The next release brings its own row; the daily SBOM check re-reads every MISSING or FAILED
row whose version qits-artifacts now holds (qits-739); `POST /artifacts/ingest` is the move for *now*.
`SbomSweepSchedule` and `RestartRecovery` re-queue **PENDING only**. `GET /artifacts/versions`
(`listArtifactVersions`, qits-2490) lists one artifact's versions with their status, which is how a
page finds the version to re-read.

**`direct` is the ROOT's own `dependsOn` list and nothing else.** It is the only reason to read the
document at all. A parser that marked every listed component direct would leave the whole
transitives section empty with nothing saying why.

**A null `ecosystem` on a component is a purl type this service does not map**, and it is a state
rather than a gap: stored, shown, never matched. `Purl.parse` answers empty for such a type rather
than guessing a mapping, because a guessed name in a join key means something else.

**The two reverse reads go through the store in TWO steps rather than one join**, because
`mt_artifact_component.artifact_id` is a plain uuid like every other relation in this schema and a
join would have to be native SQL. The default view is **newest per dependent artifact NAME**; `all`
is the archaeology. Both are computed on every read, for the reason pending is.

**`mt_artifact_component` and `mt_artifact_edge` carry the only FOREIGN KEYS in this schema.** Every
other relation here is a string another context owns. These two are allowed because both ends are
this context's own tables in this context's own database, and a component has no meaning at all
apart from the artifact it was read out of. **`mt_release_pin.release_id` is deliberately NOT a
third one** — the same part-of shape, but those rows are rewritten by a delete keyed on that column
inside the transaction that replaces the release row, so the constraint would buy nothing the writer
does not already guarantee. **`mt_sbom_ticket_version.ticket_row` (V14) is the third**, for the same
part-of reason the graph's two are: a reported version means nothing apart from the ticket row it
was reported on, and both ends are this context's own.

## The daily SBOM check

**`sbomcheck/SbomCheckService` (V14), run daily at 02:15 UTC by qits-orchestrator's `sbom-check`
kind via `POST /maintenance/api/sbom-check/runs` (qits-2490; this service carries no clock of its
own any more), and SHIPPED ON** (`qits.maintenance.sbom.check.file-tickets=true`): a run computes
which released artifact still in
qits-artifacts has no usable SBOM, stores the report in `mt_sbom_check_run`, files one MAINTENANCE
ticket per `(project, ecosystem, name)`, and drops it again once every listed version is INGESTED or
collected — the semantics of qits-projects' `TicketUnattendedGateTickets`, which is the precedent.
Setting the key back to `false` returns to report-only: the report is still computed and stored, but
NOTHING is called in qits-projects.

**No cut-off; the GC is the retirement.** Every row counts however old, so an old version pinned
somewhere is a finding until the pin moves and the GC collects it — at which point it stops counting
and its ticket closes itself.

**The presence probe must never RECORD AN ACCESS**, which is why it reads listings
(`maven-metadata.xml`, the packument, `tags/list`, the daemon browse listing) and never a
version-addressed GET or HEAD: qits-artifacts moves `accessed_at` on every one of those, and a daily
probe that touched what it reports would keep those versions alive for ever. A 404 is "collected";
anything else that is not a listing FAILS THE RUN rather than guessing either way, and every probe is
made before anything is written.

**A null `project_id` is RESOLVED, not guessed.** Rows written before the listener stored
`SoftwareRelease.projectId` (V14) carry none — and after the GC those old pinned versions are exactly
what the check finds — so a counted row's repository is matched against qits-projects' catalog
listing (`GET /projects/api/repositories`, `CatalogReader`, admits `qits:system`), once per run and
report-only too: an exact catalog id, or an exact name exactly one project carries. The project is
written back onto the row, so it is resolved once. Ambiguous, unknown, or a catalog that would not
answer stays a warning, never a ticket.

**The ticket doors admit `qits:admin`/`qits:agent` in qits-projects today, and this service presents
`qits:system`** — so filing answers 403 until that is settled. Harmless report-only; it is the first
thing to fix before the key is flipped.

## The release ledger

**There is a THIRD fact beside those two, and it is what the adoption view runs on.** An SBOM says
what a release CONTAINS; `mt_pin` says what a bump EDITS; `mt_release` / `mt_release_pin` (V9) say
what a release DECLARED — the INTERNAL pins in the tree at `refs/tags/<version>`. They join the
other two on `(ecosystem, name)` and merge with neither.

**The measurement is the whole argument.** 2026-09-08: the journey of `qits-ui-components-jslib
2026.906.164412` named 15 frontends and 15 services and called every one PENDING while every one had
adopted it. `dependents(npm, @qits/ui-components)` was EMPTY — a frontend publishes no registry
artifact, its release is a tag — and `qits-ci-service`'s newest document held 239 maven components
and 0 npm ones, because a compiled Angular dist carries no npm metadata. Neither hop had a document
that could ever have named the coordinate. One evidence kind was structurally blind to half the
estate.

**A PIN AT A TAG IS NOT A PIN AT `main`, and that distinction is the licence for this whole
feature.** The objection `AdoptionEvaluator` was built on is not "a pin is weak evidence": it is
that a pin read at `main` is a fact about a WORKING TREE — unpolled, revertible, moving. A tag is
immutable and is tied to the consumer's own released version, which is the value the answer reports.
Anything that starts reading pins at a branch for this has thrown the argument away.

**GITLINK is the half that pays, and its version is a COMMIT.** `kindOf` hardcodes GITLINK→INTERNAL,
so a submodule survives the kind filter with no special case; its recorded `version` is the embedded
sha, and a reader RESOLVES it through the submodule repository's own `mt_release` rows (`GitlinkSha.same`,
abbreviation-tolerant) before comparing. A sha the ledger cannot place is no match — honest, not
defensive. No SBOM component is ever a gitlink, so `AdoptionEvaluator` skips the `dependents` read
for that coordinate outright.

**`mt_release.repository` is the CATALOG NAME under both writers and must stay that way.** The
listener writes `SCMRelease.repositoryName` and the backfill writes a gitlink `mt_latest.name`, which
is a repository name by construction — which is why the evaluator compares it directly, with none of
the id↔name translation `mt_artifact.repository` needs (V5). Writing another context's spelling into
it would be silent.

**The tree is read through `ManifestScanner.pinsAt`, not through a copy of the discovery.** Same head
resolution, same four parsers, same per-line dedupe as `read(CatalogEntry)`; what a scan wraps around
it — a status, a grouping, a sentence for the row — has no meaning about a tag nobody can push to. A
second copy would be a second answer to "what does this repository declare".

**The write is IDEMPOTENT and both writers need it to be.** `recordRelease` finds the row by
`(repository, version)` and rewrites it and its pins in one transaction, so a durable redelivery and
a boot backfill converge rather than accumulate.

**`work/ReleaseLedgerBackfill` is a fourth startup class and deliberately not a fourth step in
`RestartRecovery`.** Nothing was in flight: it fills in releases that predate the table, which is
SBOM-shaped work (one idempotent read of an immutable tag) rather than recovery of an abandoned row.
Its only possible input is `mt_latest`'s GITLINK rows — the one place "this repository released this
version, at this commit" is written down — so it is one release per repository and that is all this
question needs.

**`PeerTarget.ARTIFACTS_SBOM` is a ninth address and the fourth on qits-artifacts, and its key
carries no path.** The three registry keys name a MOUNT whose prefix is a repository row a
deployment may move; `/artifacts/sboms/…` is qits-artifacts' own API, so its prefix is code. The
name goes into the path LITERALLY — slashes kept — because `/-/` is what separates it from the
version, which is why that separator exists.

**`SbomClient` goes through `PeerClient` rather than opening a second HttpClient.** That gets the
shared instance field (a static one is the native-image hazard), the shipped `call-timeout`, the
forward-auth pair, the optional bearer, the response bound — and `FakePeers`, which is how the whole
suite replaces the network.

**`SoftwareRelease.repository` IS THE ROW ID, and `mt_repository.catalog_id` (V5) is the
translation.** Measured live on 2026-09-02: qits-ci names the repository by qits-projects' row uuid,
not by the catalog name — so `mt_artifact.repository` held `daf73ae4-…` while `RepositoryDetailDto`'s
transitives, `GET /repositories/{name}/dependents` and `DependentDto.repository` (the SPA's link
target) all join it on a NAME, and every one of them was dark without saying so. The catalog answers
`id` beside `name`, `CatalogReader` keeps it and every scan writes it, so the same repository is
known under both spellings. **Two arms and both are needed**: `SoftwareReleaseListener` resolves the
frame before the row is written (one query, inside the failure policy it already has), and
`ArtifactGraph.RepositoryNames` translates both ways at read time for the immutable rows written
before that — out, so a listing hands the client a name, and in, so a name-keyed lookup finds the
uuid rows. **An unknown spelling passes through untouched in every arm**: a release of a repository
this inventory has never scanned still happened, and guessing a name here would put one on a page
that no event ever carried.

**No `mt_artifact` row is ever a `gitlink`, and a `daemon` row is an artifact like any other.** A
gitlink is a submodule rather than a published package and no release announces one as its
`packageType`; GITLINK reaches `mt_latest` through the OTHER listener, off the `SCMPublishCommit`
that moves a repository's `main` (and through every scan at main — see `latest/MainHeadLatest`). A `daemon` release writes the artifact row (never `mt_latest`) under
the literal word — it is not an `Ecosystem` — PENDING, and its document is fetched and ingested like
a jar's: **the SBOM route is keyed by the released artifact's TYPE, so `SbomClient` takes the stored
wire string, not an `Ecosystem`.** That is what qits-703 corrected — the row used to be written
terminal FAILED (`DAEMON_SBOM_UNREAD`) because the fetch took an `Ecosystem`; V13 re-queued those.
`SoftwareReleaseListener.ECOSYSTEMS` maps the four ecosystems and filters `docs` and unknown types.
**A `go` frame is the one whose names are translated (qits-3180)**: qits-ci announces the module below
the platform's prefix at the release's calver, so the listener records it under
`<qits.maintenance.internal.go-prefixes>/<name>` (the module the go-library recipe enforces) with the
Go version on the published and latest rows and the calver on `mt_artifact`. That row is what
`ArtifactGraph.producers` maps a bump's `go` change to its repository by. Its SBOM is not read yet:
`SbomClient.TYPES` has no `go`, so the row settles FAILED as any unaddressable type does.

## The event bus

`service/…/bus/` is the whole of the wiring, and the machinery is the published `qits-eventstream`
jar. Its rules live in that library's own repository and are not restated here. **This service
subscribes and publishes nothing.**

- **Four listeners, and their `consumerId()`s are STORAGE.** `maintenance-internal-latest`
  (`SoftwareRelease`), `maintenance-branch-tracking` (`SCMRelease`, `SCMDeleteBranch`,
  `SCMPublishCommit`), `maintenance-release-finalized` (`ReleaseRequestStateChanged`, qits-1472) and
  `maintenance-release-released` (`ReleaseRequestStateChanged` at RELEASED, qits-2290). Change one and you mint a brand-new consumer that initializes at the head of
  the log, silently skipping everything in between; the old watermark is orphaned. Reuse one and a
  listener inherits another's watermark, believing it has handled events it was never offered. Both
  are pinned as literals in `bus/ForeignEventContractTest` for that reason.
- **THERE IS A THIRD ID AND IT IS ABANDONED: `maintenance-release-trains`.** It was a second durable
  consumer of `SoftwareRelease`, opening the station of the release train that release belonged to.
  The trains were retired (`V8__retire_release_trains.sql`) and the listener went with them — but its
  `consumed_event` rows and its `consumer_watermark` are in the eventstream database and are
  deliberately **left alone**, which is the abandoned-consumer rule: a consumer id is storage, and
  deleting a watermark and deleting a consumer are not the same operation. **Never reuse the
  string.** A future listener adopting it would inherit a watermark saying it had already handled
  every release up to the day the trains were removed — it would start deaf, with nothing in any log.
  It is pinned as a literal in `bus/ForeignEventContractTest` beside the two that are live, with the
  assertion that no live listener claims it.
- **A publish is not an adoption; a FINALIZATION is (qits-1472).** `SoftwareRelease` arrives after
  RELEASED and before FINALIZED, and a request that goes OBSOLETE never finalizes. So the release
  listener only records the artifact (`mt_published_artifact`, V27) beside the artifact row, and
  `ReleaseFinalizedListener` records each FINALIZED `(repoId, version)` (`mt_finalized_release`,
  `on conflict do nothing` — FINALIZED is often announced twice under two event ids). An artifact of
  R at v is adopted iff a finalized `(R, V >= v)` exists, in either arrival order, the highest per
  package, through `recordLatestIfNewer`'s forward-only body, in one transaction serialized per
  repository by an advisory lock. **The join key is qits-projects' repository ROW ID verbatim on
  both sides — never the `repositoryName` translation**, which depends on what the catalog held when
  each frame arrived. The poll and the shared-property target pass through `latest/AdoptionGate`,
  whose backfill rule is "at or below the current `mt_latest` counts as adopted"; a package nothing
  has announced is ungated.
- **`mt_latest` has three writers now and they are deliberately different methods.**
  `MaintenanceStore.recordLatest` is the POLL's and replaces the column whatever it says;
  `recordLatestIfNewer` is the BUS's (its body is what `recordPublished` / `adoptFinalized` apply on
  an adoption) and only ever moves it forward. A poll asks
  a registry what the newest version is — a downgrade is a real answer, because a package can be
  unpublished. An announcement is evidence that THIS version exists and never that a higher one does
  not, so letting the bus write through `recordLatest` would let a catch-up frame from yesterday
  rewind a column this morning's scan filled, and every pin of that dependency would read as up to
  date until the next scan. The guard is `VersionOrder`'s, the same comparison the pending rule
  makes. A frame that is not newer writes **nothing at all**, `checked_at` included: stamping it
  would say a lookup happened. The third, `recordGitlinkLatest`, is GITLINK's alone and OVERWRITES
  (qits-1257) — see the next bullet.
- **The GITLINK latest is the release a repository's `main` head carries, and `SCMRelease` no
  longer writes it (qits-1257).** It used to: every release moved it to the tag just cut. A release
  request tags at RELEASED and merges into `main` only at FINALIZED, so that rule pinned
  qits-qits-rr-137 to `qits-edge-service 2026.1014.232301` and `qits-workspace-oci 2026.1015.21231`,
  cut, publish FAILED, never finalized — and, forward-only, those rows could never heal.
  `latest/MainHeadLatest` is the one rule now: the head's commit, named by the ledger row whose
  `sha` it is (never "the newest ledger row"), written over whatever was there. A `SCMPublishCommit`
  on a repository's main branch reads the head at the git host and writes it **before** the scan
  debounce, so a member is pinnable minutes after its finalize merge — UNREACHABLE throws, a main the
  host does not hold settles, and a repository the inventory does not hold yet is addressed by the
  payload's project on `main`, like the release half. Every scan at main writes it again from the
  head it already resolved, and a boot task (queued after `ReleaseLedgerBackfill`) does it for every
  repository, one head read each. A head with no known release leaves the row alone and says so. A
  row that changed tells `UpstreamReplan.latestMoved` and `.released`.
- **`SCMRelease` writes the release LEDGER, and nothing else here.** `adoption/ReleaseLedger` reads
  the tree at `refs/tags/<version>`, resolved at the git host, and records its INTERNAL pins. A
  ledger row is "what did THIS release declare" — a fact about a version rather than about the
  newest one — so a late-announced older release gets its row too; its commit is also how a `main`
  head is later named. The failure split is the seam's: a tag the host does not HOLD is poison
  (WARN, settle), a host that cannot be ASKED is retryable and thrown. The tag sha is handed over
  already resolved rather than resolved twice. See "The release ledger".
- **The maintenance-branch arm of `SCMRelease` is GONE, and `BranchState.RELEASED` is a word nothing
  writes.** It was there because qits-workspaces' door published the event naming the branch it had
  just tagged over, which was the one fact nothing else could tell this service. A release is now a
  tag on a release request's fold, `release/<id>`, published by qits-projects — so `branch` on that
  event names the fold and never a `maintenance/` one, and the arm could not fire. A maintenance
  branch's whole ending is the `SCMDeleteBranch` that follows the release (a request's named sources
  are deleted when it lands), which is the same signal a person deleting it by hand sends, and `NONE`
  is the right answer to both. That delete is also the only thing that ever clears a `STALE` row.
  `RELEASED` stays in the enum because old rows hold it.
- **A main-branch push is a SCAN and never a bump.** `ScanTrigger.EVENT`, one repository, through
  `ScanService.request` — the same path `POST /scans {repository}` takes, so it is a row a client can
  follow, it is behind the one worker thread, and it closes itself on failure. What a push changes is
  a manifest; whether the pending set becomes a branch is still the clock's standing instruction or a
  person's press, and a bump per push would put a branch on every repository somebody touched today.
  The debounce is `MaintenanceStore.scanPending`, against the store rather than a field, so it
  survives a restart and sees a scan a person queued a second earlier.
- **`selects()` is left at its default in both, and the filtering is inside `onFrame`.** The seam
  wants a predicate that is PURE and cheap; every question worth asking here is a database read (is
  this repository in the catalog, is that its main branch, is that group one of its own), it would be
  asked once and then asked again in the handler, and one that threw on a blip would leave the event
  owed for ever. The price is a claim row per frame of those four signatures, and it is bounded: the
  library's sweeper prunes claims the watermark has passed by more than `prune-horizon`.
- **Every handler failure is a decision between two.** A throw rolls the claim back and the event
  stays owed — offered again for ever, with this listener's watermark stuck behind it, because the
  seam has no dead letter. So: **poison** (a payload that will not parse, one naming no version, one
  naming a repository or group this inventory does not hold) is a WARN or a DEBUG and a return;
  **retryable** (the store will not answer) is left to throw. Both listener tests assert both arms.
- **The consumed payloads are TRANSCRIPTIONS and `bus/ForeignEventContractTest` is where they are
  kept.** qits-projects keeps its `SCMRelease` in its own `bus/` package, and taking qits-ci-events or
  qits-githost-events would be a compile-time dependency on another context for four field lists. So
  each record copies a component list, the canonical bytes are produced by the library's own
  serializer rather than by a JSON fixture, and the tests drive those bytes through the listeners'
  records. **A rename over there is a change to that file in the same campaign**; landing it there and
  not here leaves this suite green and a listener deaf.
- **`bus/EventWireReflection` is the second member of `api/ApiWireReflection`'s family** and is there
  for a related but distinct reason: `CanonicalJson` builds its OWN `ObjectMapper` — deliberately and
  permanently, because the canonical form is a wire contract another service compares byte for byte —
  so everything it binds is invisible to the build step that scans for what needs reflecting on. On a
  JVM these reflect whether anyone registered them or not, which is what lets the omission survive a
  green suite; the failure is in the binary, on the first frame. `EventPage` and the
  `CanonicalJson$QitsEventMixin` are named as STRINGS because both are non-public in the library, and
  `EventWireReflectionTest` resolves both so a rename cannot rot silently. Leaving `EventPage` out
  costs **catch-up alone** — the half that only matters after a cutover. Do not "fix" a recurrence by
  injecting the CDI mapper.
- **The jar brings a MANDATORY deployment resource, and the resource NAME is load-bearing.**
  `.config/qits/deployments.yml` declares
  `postgresql:eventstream:qits_platform_maintenance_eventstream`; the jar reads
  `QITS_RESOURCE_EVENTSTREAM_*`, whose names follow it. `qits.eventstream.enabled=false` (`%dev`,
  `%test`) stops publishing, sweeping and dialling — never the datasource, which Quarkus opens and
  Flyway migrates at boot regardless. That is why the suite hands out a second database
  (`testdb/EmbeddedPgConfigSource`) and why `PackagedSurfaceIT` supplies a second triple **and** turns
  the bus off by hand: a launched artifact runs in NORMAL mode, where `%test` does not apply.
- **Nothing about the bus is configured in `application.properties` except the darkness.**
  `qits.events.url`, the outbox datasource and its resilience baseline, the timeouts, the retry budget
  and the catch-up schedule are ordinal-100 defaults in the jar. A copy here would be a second place
  to change. (That also means `DatasourceBaselineTest` passes for the second datasource without a line
  in this repository — the jar ships the three.)

## Identity: two tracks, one set of roles

A request with no `Authorization` header is USER traffic — qits-gateway performed the login and
asserted `X-Qits-User` / `X-Qits-Roles`. A request WITH a bearer is MACHINE traffic, validated by
quarkus-oidc against qits-idp.

**Both land as roles, which is why every route is `@RolesAllowed({"qits:admin", "qits:system"})`.**
An operator presses Bump in a browser; a machine may post the same request. There is no anonymous
route here and there must never be one — the write surface pushes branches into every repository on
the platform. `qits:admin-agent` is admitted too (qits-628 follow-up): an ADMIN workspace's coding
agent carries it alongside `qits:agent`, and for now it may use everything `qits:admin` may use.
`qits:desk-admin` (epic qits-1621) is admitted everywhere `qits:admin-agent` is, this door included.

**Outbound, this service is a MACHINE and nothing else**: every call presents only this service's
own bearer from the named `qits` oidc client, carrying `qits:system` — never a forwarded
`X-Qits-User`/`X-Qits-Roles` pair, which `PeerClient` no longer sends at all, with or without the
client enabled (owner ruling 2026-10-18, qits-543: a client that cannot mint fails the call closed
rather than falling back to the pair). `qits:admin` is the human role and this service never holds
it, not even to read a CI run: qits-ci a3ecce2 made its read-only run and repository routes take
`qits:system`. What the client needs beyond the orchestrator's is one claim, `project = *`, because
qits-ci's trigger demands every project. See README's "Rollout needs".

`qits.auth.machine.required=true` and `quarkus.oidc.tenant-enabled=true` ship as a PAIR of literals
(qits-765: a deployment no longer supplies `QITS_AUTH_MACHINE_REQUIRED`), with `%dev.`/`%test.`
turning both off — validation follows the rollout gate rather than standing on its own, so with the
gate off there is no OIDC tenant, nothing fetches a JWKS, and a clone-alone build needs no issuer.
There is no third state. A packaged IT runs in normal mode, so `PackagedSurfaceIT.PackagedUnderTarget`
turns the pair off by hand and `StoryProfile` turns it back on; `PackagedSurfaceIT` itself runs
under `PackagedWithIdp`, which turns the tenant alone back on with the mock idp's key and issuer
handed over directly (no discovery, so the mock's recording stays the stories' evidence), because
an operator's bearer is the only way a person names itself once forward-auth is gone.

**THE ISSUER IS PINNED BY DISCOVERY, NEVER BY CONFIGURATION** (qits-708). Discovery is on (the
default): the tenant reads `<auth-server-url>/.well-known/openid-configuration` at startup, fetches
the JWKS its `jwks_uri` names, and checks every bearer's `iss` against the `issuer` that document
publishes. There is no `quarkus.oidc.token.issuer` and there must never be one (qits-730). Before
qits-708 discovery was off with no issuer set, and quarkus-oidc then checks no `iss` at all. The
idp pact carries both reads as framework rows (`IdpContract.DISCOVERY`, issuer bound by value, and
`IdpContract.JWKS`); `IdpTenantReadsPactTest` holds them to the shipped config, and
`api/BearerIssuerTest` proves a correctly signed bearer with a foreign `iss` is a 401.

**ONE AUDIENCE AND IT IS A LITERAL**: `quarkus.oidc.token.audience=qits-platform`. qits-idp
stamps that value onto every token it mints whatever the client asked for, so the tenant admits
every caller there is and the ROLES above are the whole of what separates them. Nothing here
configures `qits.auth.machine.audience` any more — qits-auth-core's `MachineAuth` reads the platform
audience from its own shipped `qits.auth.machine.platform-audience=qits-platform` default, so no
profile has to state one either.

## Tests

- App-level config lives in `service/src/main/resources/application.properties` and **the tests
  inherit it** — Quarkus merges the test resources over it rather than replacing it. Never
  re-declare an app-level setting in test resources.
- **No dev services and no containers, ever.** `EmbeddedPg` starts zonky's postgres and
  `EmbeddedPgConfigSource` hands its coordinates to every `@QuarkusTest` at an ordinal above
  `application.properties`, because the port is chosen at run time. Both are **copied** per module
  rather than shared: a test-jar dependency between two modules that have none is the higher price.
  **Every (module, datasource) pair names its own database** — `maintenance_domain`,
  `maintenance_svc`, `maintenance_svc_eventstream`, and the two ITs' pairs — so no two suites can
  mean one schema. `service` hands out six values rather than three because the bus jar opens a
  second datasource whether it is dark or not.
- **`FakePeers` is an `@Alternative` over `PeerClient.get` / `.post`** — replacing those two is
  replacing the network, at no port and no dependency, and the urls in the assertions stay the real
  ones because the inherited `url()` still resolves them from the shipped target configuration. It
  keys on the TARGET as well as the path: three of the eight targets are one service behind three
  prefixes, and a path alone would let a maven lookup answer for the mirror's.
- **An unscripted path answers 404**, because that is what the git host says about a file a
  repository does not carry — the ordinary case in a scan, and it keeps a fixture to what it means
  to say.
- **Every poll is a fresh HTTP request, and that is load-bearing.** A `@QuarkusTest` holds ONE
  request context for the whole method, so one Hibernate session would answer every read from its
  first-level cache — the row would look unchanged for ever while the worker closed it in another
  session.
- **The same rock reached `MaintenanceStoreTest`, and the shape that avoids it is "every write, then
  one read".** It used to be that a store read outside a transaction was answered by the
  request-bound session while every store WRITE ran in `DbRetry.inNewTx` on a session bound to its
  own transaction — so a read between two writes was answered from the first session's cache and an
  assertion about the last write failed against a store that was perfectly correct. Measured
  2026-09-01 writing the forward-only latest tests. **The uniform wrap of 2026-09-03 took that away**
  — a read now runs in its own transaction like a write does — but keep the shape: it is the one
  that says what a test means, and it costs nothing.
- **`InventoryReset` empties the store between methods, after `WorkQueue.awaitIdle`.** The graph
  goes first there — `mt_artifact_component` and `mt_artifact_edge` carry a foreign key to
  `mt_artifact`, and the SBOM check's `mt_sbom_ticket_version` one to `mt_sbom_ticket`, so those go
  before what they point at. The ledger pair goes with it, pins before
  releases: nothing enforces that order (see "The release ledger"), but the two read as unrelated
  tables written the other way round. Flyway's
  `clean-at-start` runs per Quarkus start, not per test, and an active bump row holds its branch's
  lock: without the reset the second test of a class is answered 409 by the first test's leftovers.
  The drain first, or the delete lands between a running task's read and its write.
- **The scheduler is off in the suite** (`quarkus.scheduler.enabled=false`). The sbom sweep cron
  would fire once an hour for nobody's reason; the bump sweep is an INTERVAL and would fire, racing
  every test that drives a bump by hand. (The manifest scan and the daily SBOM check carry no cron
  here at all any more — qits-orchestrator holds both, qits-2490.) **The story catalogue is the one
  exception and it is deliberate**: a bump is closed by the sweep and by nothing else, so
  `StoryProfile` turns the scheduler back on and removes every other timer at its own key. See "The
  userflows".
- **No test uses forward-auth (epic qits-543, qits-1365).** `X-Qits-User` / `X-Qits-Roles` and the
  `%test` dev user leave qits-auth-core with qits-1338, and the suite already runs without them: the
  test config blanks the dev user and renames the forward headers (`%test.qits.auth.forward.*` in
  `service/src/test/resources/application.properties`, which go with qits-1338), so a header-less
  request is anonymous. Every `@QuarkusTest` request presents a bearer from `api/SuiteBearers`, the
  suite's own authentication mechanism (asked before the shipped ones, idle unless a test granted
  the bearer): `platform()` (`qits:system`) for the pin reads, the SBOM ingest, the scans and the
  automation trigger, `operator()` (`qits:admin`) for the inventory reads and the operator levers,
  `ciRun()` for the deployed-pacts read, and `bearer(subject, roles...)` for a door test's exact
  caller (`AgentReadAccessTest`, `DeskAccessTest`, `SbomCheckApiTest`, the automation and
  deployed-pacts role rows). The shipped `@RolesAllowed` sets are therefore exercised with the role
  each caller really holds. The pact verification sends one for an interaction that carries none (a
  `-service` consumer as `qits:system`, anything else as an operator), the golden master as an
  operator.
- **Dev mode needs a bearer.** The `%dev` dev user goes with qits-1338, and `%dev` keeps the OIDC
  tenant off, so `quarkus:dev` answers 401 on every route until the tenant is pointed at an idp
  (`-Dqits.auth.machine.required=true -Dquarkus.oidc.tenant-enabled=true
  -Dquarkus.oidc.auth-server-url=https://idp.qits.${QITS_DOMAIN}/idp`); then call it with a person's
  token, for example `curl -H "Authorization: Bearer $(qits-token qits-platform)" ...`, or through
  the `qits` CLI.
- **Every `@QuarkusTest` here is a fake identity away from a deployment; the six ITs are not.** An IT
  runs against the ARTIFACT, so the roles arrive in a bearer the run's `MockIdp` minted (a person's
  as much as a machine's) and the datasource
  arrives as the shipped `QITS_RESOURCE_DB_*` indirection rather than as the datasource keys.
  `PackagedSurfaceIT` is the one that is about the artifact itself — the route prefixes, Flyway's
  migration surviving as a classpath resource, and **peers that are real
  calls to a dead loopback port**, which is the honest end-to-end proof that a failure reaches a
  readable row with none of the suite's fakes involved. The other five are the story catalogue
  below, and they point those same peers at recording stand-ins instead. ITs are skipped by default;
  `-DskipITs=false` runs against the fast-jar and `-Dnative` against the binary.
- **`TokenValidationBootstrapIT` is the second, and the only place the OIDC tenant is ever ON.** The
  shipped tenant is gated on `qits.auth.machine.required`, which every other suite here leaves
  false, so the whole `quarkus.oidc.*` block runs nowhere else. Its far side is qits-service-mock's
  `MockIdp`, which serves a real JWKS for a generated keypair, mints tokens against it and records
  what it answered — so "the service fetched the keys at startup" is an assertion, not an inference.
  It is also the **first class of the story catalogue** below.

## The userflows

Nine `@UserStory` methods across five classes, emitting `service/target/userstories/` and published
as `@userflows/qits-platform-maintenance` by the second step of the release-request phase of
`.config/qits/release.yml` — once per release-request fold, not per commit. `skipITs` stays true and
the pipeline names the classes:
`-DskipITs=false "-Dit.test=TokenValidationBootstrapIT,ScanCycleIT,InventoryIT,BumpIT,MaintenanceRefusalIT"`.

| class | category | what it is about |
|---|---|---|
| `api/TokenValidationBootstrapIT` | authentication | the JWKS fetched at boot, and the three tokens that open nothing |
| `stories/scan/ScanCycleIT` | the scan | every manifest at one commit, every registry asked by KIND — and a git host that goes dark mid-story |
| `stories/inventory/InventoryIT` | the inventory | what an operator reads, and the five arrows that are not there |
| `stories/bump/BumpIT` | the bump | a payload for somebody else's pipeline, and the two endings a green run has |
| `stories/refusals/MaintenanceRefusalIT` | refusals | 401, 403, and the requests that start no work |

**ONE PROFILE, ONE LAUNCH, ONE DATABASE.** `stories/support/StoryProfile` extends
`PackagedSurfaceIT.PackagedUnderTarget` and every story class names it, the bootstrap IT included. A
second profile would be a second boot with a second inventory, and every story after the first reads
what an earlier story's scan wrote. The database is `maintenance_userflows_it`, its own, because
`PackagedSurfaceIT` is a different launch of the same artifact and a shared schema would have each
reading the other's rows.

**The network diagram is observed, never narrated.** `Interactions.happened()` was removed from the
framework in 2026.829 and there is nothing to replace it with. `stories/support/StoryNetwork.install()`
is the whole wiring in one call: the framework's **shipped** `NetworkTaps.restAssured(SERVICE)` for
what a story sends in (the per-repo `StoryNetworkFilter` copy this repo used to carry is deleted —
`NetworkTaps` is where it lives now), and five cumulative `NetworkCapture.source` registrations for
what left. A story sets `NetworkCapture.actor(...)` **before** each call, because the tap sees a
request and never a narrative role, and then only asserts and notes.

**The five peers are real sockets that record.** `stories/support/StoryPeers` is a `com.sun`
HttpServer per service — qits-projects, qits-githost, qits-ci, qits-artifacts,
qits-mirror — armed by `StoryCatalog` with a two-repository platform, and the launched
process is handed their addresses as its shipped `qits.maintenance.*-url` keys. It is **not**
`FakePeers` and it is not a `MockService`, for three reasons that are each independently fatal: a
CDI alternative does not exist in a launched fast-jar; a recording of the CALL cannot label an edge
with the status that came BACK; and neither can stop answering mid-story, which is what
`reachable(false)` does — the connection goes away with no status, recorded as the word `dropped`.
A path is armed by its DECODED form and recorded in its RAW one, because `%2f` is one segment to a
registry and two to `URI.getPath()`.

**The store is the one declared edge, everywhere.** Every JDBC read happens inside the launched
process where no tap of ours stands, so each story `network.declare`s it; declared edges carry
`"declared": true` and render muted and dashed, so a claim never reads like evidence. **An absence
is never an edge** — it is `assertNoEdgesTo(<peer>)`, which is the assertion that pays: the
inventory story's whole subject is that the peers were up and answering and none of them was asked.
Every story also pins `assertEdgeCount` and `assertOnlyEdgesFrom`, so a call appearing later shows
rather than passing quietly.

**Ordering is load-bearing rather than tidy.** A cumulative source is attributed by a cursor, so a
"no peer was asked" claim is only checkable once the story that DID ask has drained — and that is
all it decides now; who owns the boot calls is the next paragraph. Every story method carries
`@UserflowRunsAfter` and `UserflowClassOrderer` (junit's secondary orderer, registered in
`service/src/test/resources/application.properties`) turns that into the chain
`TokenValidationBootstrapIT → ScanCycleIT → InventoryIT → MaintenanceRefusalIT` (the bump stories,
`BumpIT`, went with the group door in qits-1133 R5). Two
multi-story classes also pin `@TestMethodOrder`.

**Who owns the boot calls is claimed, not raced for.** The idp's two boot reads — discovery and the
JWKS fetch — predate every story, so under the cursor rule they used to land in whichever story
drained first, and a class run alone (`-Dit.test=ScanCycleIT`) failed its own edge count by two.
`TokenValidationBootstrapIT` now installs through `StoryNetwork.installClaimingBootCalls()` and keeps
them; every other class's `install()` skips the idp backlog recorded before its first registration
unless that claim came first. The skip is fixed once per JVM (a system property, so every
classloader's copy agrees) and never recomputed, which keeps the idp list prefix-stable under the
kept cursor — so a claim arriving after a plain install changes nothing and the bootstrap fails its
JWKS `assertEdge` loudly. An idp request a story itself causes still lands in that story. So a story
class runs without the bootstrap ahead of it — `ScanCycleIT` and `MaintenanceRefusalIT` alone,
`InventoryIT` behind the scan whose rows it reads — and the full chain draws the diagrams it did.

**Namespacing, not resetting.** `InventoryReset` has no equivalent in a launched process, so the
catalogue keeps stories apart by giving them different repositories: `qits-ci` carries the rich
reactor and every reading story, and `qits-eventstream` is the second repository the scan stories
read.

**The clock.** `StoryProfile` turns the scheduler back **on** and then removes every timer a story
could trip over at its own shipped key — the sbom sweep is `off` (the scheduler's own value for "do
not register this trigger") and `bump.internal.auto=false` so the dispatcher opens nothing
mid-story. The scan and the daily SBOM check carry no cron here to turn off: qits-orchestrator holds
both clocks now (qits-2490) and this process is only ever asked through the door. No story drives a
bump since the group door went; the dispatcher's coverage is `schedule/BumpDispatchTest`, and the
automations' `automation/*Test`.

**What the catalogue does not show, because this service does not do it.** There is no story of a
commit being made, a file being written or a ref being pushed: this service decides, a CI step
applies and the platform releases, so the furthest arrows out of it are a CI trigger and a release
ASK — neither of which touches a tree. And nothing here
transitively resolves, orders an external base image or runs `ng update`; each is a decision recorded
under "Deliberately not here yet", not a gap in the stories.

**There is still no `event` edge in any story, and that is now a gap rather than an absence.** The
two bus listeners are real (see "The event bus" above), and `StoryProfile` inherits the parent
profile's `qits.eventstream.enabled=false` — so the launched process dials nothing and no story
walks an arriving frame. Covering one would mean a qits-events stand-in on the far side of a
websocket, which is a stand-in of a different kind from the six `StoryPeers` and a decision worth
making deliberately. The listeners' own coverage is `bus/*Test`, driving `onFrame` directly.

## No web client

This service serves no web client: the platform's one UI is qits-landing-app (epic qits-3038). The
host root answers 404.

## Deliberately not here yet

Each is a decision, not an omission:

- **Bumping a transitive.** They are READ now — see "The dependency graph" — and shown on the
  repository page beside the pins. What is still not here is doing anything about one: a manifest
  holds direct pins and only those have a line to edit, so a transitive upgrade means somebody
  adding a managed version, which is a decision about their own build.
- **Retrying a MISSING sbom on a timer of its own.** A released version is immutable and a 404 is
  the ordinary answer for anything published before qits-artifacts had that route. The daily SBOM
  check re-reads MISSING and FAILED rows whose version qits-artifacts now holds (qits-739), and
  `POST /artifacts/ingest` is the move for now; nothing retries more often than that.
- **External base image tags.** `FROM eclipse-temurin:…` — ordering tags across vendors is a later
  decision, and the mirror would answer with an upstream's whole tag history with no rule to rank
  it by. `FROM qits/*` is in scope.
- **`ng update` and tool-driven upgrades.** The step edits lines. A migration is a person's job.
- **Polling the release request's PROGRESS.** qits-projects answers an id and this service stores it
  and stops. Its job ends at "request opened": the gates settle it, Auto Release tags it, and two
  mechanisms watching one fact would be two ways to disagree about it.
  <br>**What the dispatcher does ask is a different question**: not "how far along is the
  release" but "is the main-only request I opened for this pending set still coming" — on the tick
  that needs it, cached for `bump.dispatch.release-state-ttl`. Withdrawn by a person counts as no
  request (qits-886); anything else, unreadable included, holds.
- **Automatic EXTERNAL bumps outside a main-only request.** A person's request gets INTERNAL pins
  only; somebody else's framework major in their release is an opinion.
- **Cancelling a bump.** There is no route and no column. The CI run has its own cancel, and a bump
  row saying CANCELLED would be a claim this service cannot make about a step that may already have
  pushed.
- **A second environment.** Every bump row records the environment it ran in, so a second one is a
  config entry — but the routing that would pick between two CIs is not written.

## OpenAPI document, pact provider and golden masters (epic qits-112)

`docs/openapi.yml` is written by `OpenApiSchemaExportTest` from the running app; commit it with
any API change. `BumpController`'s reads carry `operationId`s (`listBumps`, `listPendingBumps`,
`getBump`), which generated clients name their functions after. The window doors (`getBumpWindow`,
`POST/DELETE /bumps/window`) and the group door went with qits-1133 R5.

qits-maintenance is a pact provider, set up like qits-githost-service and qits-events-service.
The test package `service/src/test/java/eu/wohlben/qits/maintenance/contracts/` holds it:

- `ProviderStates`: "pending bumps" (seven bump rows in the year 2100, so they are the newest:
  requested, running, green with its release owed, green with its request open, and three that
  are over: converged, released, failed) and "no
  pending bumps". The rows are written straight to `mt_bump` and deleted again (`cleanUp()`), so
  the dispatcher and the other suites never see them.
- `GoldenMasterRecordingTest` records `listPendingBumps` with `?limit=20` into `golden-masters/`.
  It compares by default; `-Dgolden.update=true` rewrites.
- `ConsumerPactVerificationTest` verifies `pacts/*_qits-maintenance-service.json` on the test
  classpath. It passes with no pact until the first consumer pact jar is pinned; then drop
  `@IgnoreNoPactsToVerify` and set `ClasspathPactLoader.REQUIRED = true`.

**Give a consumer an object, not a bare array.** pact-jvm (4.6.21) takes a consumer's rule at the
body root (`$`) as a whole-body matcher and runs `arrayContains` on the raw bytes, which passes
whatever the provider answers. That is why `listPendingBumps` answers `{ "bumps": [...] }`.

`.config/qits/release.yml` declares the golden masters as a contract, so the platform publishes
`eu.wohlben.qits:qits-maintenance-golden-masters` and `@qits/maintenance-golden-masters` when they
change.

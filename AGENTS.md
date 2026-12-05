# qits-workspaces-service — working notes

Read `README.md` first: it defines the boundary (host side vs. workspace-daemon) and lists the
ports. This file is the working conventions on top of it.

## The two rules that shape everything

**A clone builds against the platform Maven repository** — no monorepo and no prior `mvn install`.
`qits-eventstream:1.0.0` is resolved from local qits-artifacts; `qits-local-up.sh` publishes it before
this repository enters the pipeline.

That is why: the poms duplicate versions instead of inheriting them, the daemon protocol is
vendored, tests build their own git origins (`TestOrigin`) instead of using fixtures, and the
container runtime is faked in tests rather than reaching a real one.

**No submodules and no web client** (qits-1245). The qits-workspaces-frontend SPA that sat at
`service/src/main/webui/` is gone with Quinoa; the workspace pages are qits-landing-app's. A plain
clone is a complete checkout, and no build needs node. qits-eventstream is a normal Maven dependency
and must not return as a gitlink or reactor module.

**`service/` compiles to a GraalVM native image**, the rule qits-workspace-daemon and qits-gateway
already carry. `.sdkmanrc` names `25.0.2-graalce`, so `sdk env` is the whole toolchain and
`./mvnw package -Dnative` produces `service/target/qits-workspaces` in about a minute with no
container involved.

Two consequences, and this repo learned both the expensive way — every one of them shipped green
through `mvn verify` and was only found by running the binary:

- **A missing GraalVM does not fail the build.** Quarkus logs `Cannot find the native-image ...
  Attempting to fall back to container build` and shells docker with a 1.8 GB Mandrel image. Green
  either way, so the fallback is easy to be in without noticing — recognise it by the image pull,
  and grep the log for that line rather than trusting the exit code.
- **The suite cannot see a native-image defect, by construction.** Native-image resolves everything
  at build time, so reflection, dynamic proxies, `ServiceLoader` and resources loaded by computed
  name have to be registered — and on the JVM none of that is needed, so the tests pass regardless.
  Three real ones landed here at once: a datasource url the suite overrides (`AUTO_SERVER`, see
  `domain`'s mp-config), two Jackson payloads reached only through a bare `ObjectMapper`
  (`WorkspaceMetadata`, `CaptureResource`'s records), and a raw Vert.x route reading a build-time
  config key that does not exist at runtime in a binary (`CaptureCorsRoute`, below).
  `NativeImageContractTest` in each module pins what a JVM run can still hold; the rest is only
  provable by booting the artifact.

**Build-time config keys are not readable at runtime in a native image.** Any `quarkus.*` key that
Quarkus fixes at augmentation is absent from the binary's runtime config, so
`@ConfigProperty(name = "quarkus.something")` silently takes its `defaultValue` there and works fine
on the JVM fast-jar, where `application.properties` is just another runtime config source. If
application code needs such a value, spell it as an application-owned key and derive the Quarkus one
from it — `qits.rest.path` / `quarkus.rest.path=${qits.rest.path}` is the worked example. A system
property still reaches a binary's runtime config, which is the only reason `ContainerProxyRoute` may
keep reading `quarkus.http.root-path`.

## Package and module conventions

`eu.wohlben.qits.workspaces.*`, split across maven modules with disjoint sub-packages so there is no
split package:

- `gitmirror/` — `gitmirror`, and nothing else. **The git substrate**, and the one module here with
  no Quarkus in it at all: no CDI, no MicroProfile config, no Jackson. It owns the local mirror per
  repository, the worktrees a merge is built in, and the push primitives — and it takes its
  collaborators as constructor arguments, so its tests run offline against throwaway local bares
  with no container, no database and no augmentation. `domain` builds it from config in exactly one
  bean (`GitMirrorRegistry`) and calls it through a handful of records. The boundary is deliberate:
  the same machinery could move into a daemon of its own, or into qits-artifacts as in-process JGit,
  without the integrate flow noticing.
- `domain/` — `entity`, `persistence`, `dto`, `mapper`, `control`, `error`. Framework-free in the
  sense that matters: no JAX-RS, no websockets. Entities are Panache active-record with public
  fields; mappers are MapStruct `@Mapper(componentModel = "jakarta")`. It depends on
  qits-eventstream for the causation persistence trio and the `QitsEvent` vocabulary the lifecycle
  events implement, and nothing else out of that jar — see "The causation stamp on every push" for
  why the boundary reads *seams* rather than *the bus*.
- `service/` — `api` (JAX-RS + SSE, including the raw vertx routes), `daemonhost` (the control
  socket and registry), `bus` (the event-bus wiring: the lifecycle announcer and the native
  registration of what it publishes, the declared-wait listener, the push causation stamp),
  `wiring`, `security`.
- `workspaces-events/` — `events` and nothing else: the lifecycle vocabulary (qits-1236), plain
  records over qits-eventstream, artifact `qits-workspaces-events`. See "The lifecycle events".

**The module is back, and why that is not a contradiction.** There was a `workspaces-events/`
module holding `SCMRelease`; it went with the release door on 2026-09-03, because qits-projects
publishes that event now, and the rule then was "do not reintroduce the module for an event this
service does not publish". qits-1236 is the case that rule left open: this service publishes again
— the agent and workspace lifecycle — so its vocabulary has a home of its own, between
qits-eventstream and everything else, depending on nothing but that jar. A consumer depends on it
and gets records, not this service's domain. It is still never a home for an event somebody else
publishes.

`control/` is flat on purpose, and deliberately stayed flat as the context grew: the monorepo split
it across `domain.repository`, `domain.workspace`, `domain.service`, `domain.bootstrap`,
`domain.process` and `domain.capture` to break cycles that do not exist here. Six aggregates, one
package per layer.

## Adding a dependency on another context

Don't. Declare a port in `domain/…/control/`, inject it as `Instance<T>`, and make absent a
supported configuration with a documented behaviour — see the table in the README. `RepositoryLookup`
is the sole mandatory one, because a workspace genuinely cannot exist without a repository.

Never add a JPA relation to another context's entity. Workspaces reference repositories by string
id; the two are in different databases and a foreign key cannot span them.

## Schema changes

`domain/src/main/resources/db/workspaces/migration/`, hand-written, its own lineage on its own
datasource. Never touch the monorepo's `db/migration` — that is a different database.

New ids are UUIDv7: mint them with `eu.wohlben.qits.id.Ids.newId()`; a SQL backfill that mints ids uses `uuidv7()`. `UUID.randomUUID()` only for secrets, nonces or kept prefixes, under `@RandomUuid` (qits-2910).

**The lineage is one `V1`, and it starts again there.** The four H2 files (`V1` workspace +
workspace_event, `V2` the four host tables, `V3` one active workspace per branch, `V4`
service_event.workspace_row_id) were deleted rather than continued when the store moved to
PostgreSQL: the move is an unwrap and a re-bootstrap, so no postgres database ever ran them and no
`V5__move_to_postgres.sql` had a reader. `V1`'s header records what the translation changed and what
it deliberately kept. **From here the ordinary rule is back**: extend, never renumber, and never edit
an applied file's body — Flyway checksums it.

**`V2__causation.sql` is that rule being followed**, and the first file to follow it: `causation_id`
(qits-eventstream's generic `CausedRow` column) on `workspace` and `workspace_event` — nullable, no
backfill, part of no constraint and never a foreign key, because the event it names lives in
qits-events' store. The decisions behind it are enforced by `ArchRulesTest` in `domain`: every
`@Entity` here implements `CausedRow` or declares `@Uncaused` with its reason in the javadoc, and a
new entity that skips the decision fails the build naming the class. Three in, three out:

- **`Workspace`** — in. Its creators run on the request thread or behind the agent scheduler; the
  `CausationStamp` listener reads whatever scope stands, and a slot written by a scheduler pass
  records none.
- **`WorkspaceEvent`** — in, and it is the one that carries the trace. The workspace row says why
  the unit of work exists; a MERGED/INTEGRATED entry answers to whatever asked for *that* landing.
  All six `recordEvent` sites are on the flow's own thread, including the ones a machine caller
  drives with a bearer of its own.
- **`AgentWorktree`** (qits-1152) — in. The dispatch door and a person's door write it on the
  request thread; the stamp says why the agent exists, and later updates do not move it.
- **`AgentBranch`** (qits-1152) — out: a native upsert on the daemon registry's thread, where no
  scope stands, recording the agent's own push.
- **`WorkspacePromptDraft`** — out, twice: the row is only ever written by the native `insert … on
  conflict` upsert, which no `@PrePersist` can see, and it is an updatable singleton besides.
- **`WorkspacePromptAttachment`** — out, following the draft it is the payload of: composition
  state, written one browser paste at a time, deleted wholesale with the draft.

The lesson to carry to the next entity: `CausationScope` is a plain ThreadLocal, so a row written
behind an executor or queue hop has no ambient scope and the stamp records null. Where the cause
exists as data at such a write site, set `causationId` explicitly — qits-ci paid for that one live.

**`V3__commissioned_credential.sql` adds two nullable `text` columns to `workspace`** — the idp
client a container was commissioned with, and its secret. **No `ArchRulesTest` decision to make**:
they are columns on an entity that is already a `CausedRow`, not a new entity, and the rule is about
the entity. **Legacy since qits-876: nothing writes them any more** — every container holds a
workspace token (`V13`) or no credential. **Gone since qits-1683**: `Workspace` stopped
naming them in one release, and `V34__drop_commissioned_client_columns.sql` dropped them in the
next, so the old instance draining during the rolling deploy never lost a column it still mapped.

**`V5__workspace_subject.sql` adds two more**, `ticket_id` and `epic_id` — what a *dispatched*
workspace is for, where qits-projects said so. Same shape and same non-decision: columns on an entity
that is already a `CausedRow`, nullable, no backfill, part of no constraint, and **not** foreign keys,
because both name rows in another context's database exactly as `repository_id` does. Two independent
columns rather than a `(kind, id)` pair: a workspace names at most one in practice and the schema does
not need to enforce that. See "Dispatching an agent onto a branch" for why it is a field at all.

**`V6__workspace_git_refs.sql` added `git_refs` and `git_refs_pending`** — what the container may
push, and whether a narrowing had still to reach qits-idp. **`V27__drop_workspace_git_refs.sql`
drops both** (qits-1385): the push scope is the agent's since qits-1152, and a workspace states
`gitRefs: []`. See "The Git refs a workspace may push".

**`V12__workspace_runners.sql` adds the `workspace_runner` table and the placement columns**
(epic qits-624). `WorkspaceRunner` is a new entity and takes the `ArchRulesTest` decision: **in**, a
`CausedRow`, because an operator's request creates it, as qits-ci's `ci_runner`. On `workspace`:
`placement` (`DIRECT` | `RUNNER`, default `DIRECT`), `runner_id` (no foreign key: a runner that owns
an ACTIVE row is not deleted, and a resolved row keeps the id as history) and `queued_at`. Two checks
hold the rules: only a RUNNER row names a runner, and an admin or editor row is never RUNNER. V1's
inline `runtime_status` check is replaced by `ck_workspace_runtime_status`, which admits `QUEUED`;
`UNAVAILABLE` is computed on read and the column refuses it.

**`V13__workspace_token.sql` adds `commissioned_token_id`, `_subject` and `commissioned_token`**
(qits-625, qits-802): a workspace `qits_tok_`, the credential that replaced `V3`'s pair. Columns on a `CausedRow` again; see "The credential a workspace container holds". **Its header
says "a DIRECT row is never minted a token", and since qits-1084 that sentence is wrong**: a DIRECT
admin or editor row on an edge plane holds one too. It is a SQL comment and not a constraint — no
check in any migration (`ck_workspace_runner_posture`, `ck_workspace_runner_placement`,
`ck_workspace_direct_only_admin_editor`) mentions the token columns — so nothing forbids it, no
migration was added, and the applied file is left as Flyway checksums it. Read this paragraph, not
that header.

**`V14__runner_workspace_memory_limits.sql` adds `workspace_memory_limit` and
`workspace_memory_swap_limit` to `workspace_runner`** (qits-951), qits-ci's `step_memory_limit`
pointed at workspaces: nullable docker sizes an operator sets per runner, null meaning the platform's
`qits.workspace.memory-limit`/`memory-swap-limit`. `WorkspaceRunners` validates them (a swap needs a
memory and is at least it, or `-1`); `RunnerReservations` reads the row at each take and
`RunnerWorkspaceSpecs.limitsFor` lays it over the defaults, a memory with no swap being a hard cap.
DIRECT workspaces never read them. Columns on a `CausedRow`, so no `ArchRulesTest` decision.

**`V16__resolved_runner_rows_stopped.sql` sets `runtime_status = 'STOPPED'` on resolved RUNNER
rows** (qits-1064): `discardOnRunner` never wrote it and the runner's `Deleted` never reaches a
resolved row, so they kept reading RUNNING. The code writes it now.

**`V17__pending_agent_launch.sql` adds `pending_agent_launch`** (qits-1064): the agent launch held for
a QUEUED runner workspace, keyed by the workspace id, with a `claimed_by`/`claimed_at` claim.
`PendingAgentLaunch` is **`@Uncaused`**, for the prompt draft's reasons — a native insert, and a row
rewritten by its claim. See "Dispatching an agent onto a branch".

**`V20__remove_editor_and_bootstrap.sql`** (qits-1152) resolves the editor's row, drops
`uq_workspace_active_editor`, rewrites `ck_workspace_runner_posture` and the V15 check (now
`ck_workspace_direct_only_admin`) to name the admin posture alone, and drops
`workspace_bootstrap_run`. **`V21__agent_worktrees.sql`** adds `agent_worktree` and `agent_branch` (see
"Agents and the workspaces they run in"). **`V22__agent_prompt_and_held_launch.sql`** drops
`pending_agent_launch` (the agent row's `pending_text` holds what is still to be said) and re-keys the
prompt draft and its images on the agent (`agent_prompt_draft`, `agent_prompt_attachment`), dropping
the old composition state rather than migrating it. V17 and V18 below describe columns and a table
no code reads any more. **`V23__agent_waits.sql`** (qits-1153) adds `agent_wait`, an agent's declared
waits; `AgentWait` is a `CausedRow` (the agent's own request writes it). See "Declared waits".
**`V24__yield_keeps_the_harness.sql`** (qits-1212) drops `uq_agent_worktree_running`: a yield no
longer stops the harness, so a workspace may hold several RUNNING agents.
**`V25__agent_start_refusal.sql`** (qits-1217) adds `start_refusal` and `start_refused_at` to
`agent_worktree`: why the daemon last refused to start the agent, and since when. Nullable columns on
a `CausedRow`, so no `ArchRulesTest` decision; see "Agents and the workspaces they run in", Drive.
**`V28__agent_nudge.sql`** (qits-1460) adds `nudged_at` (nullable) and `nudge_count` (`not null
default 0`) to `agent_worktree`: when the scheduler last nudged an idle agent, and how many nudges
in a row it has had. Columns on a `CausedRow`, so no `ArchRulesTest` decision; see "Agents and the
workspaces they run in", Nudge.
**`V29__agent_block_author.sql`** (qits-1511) adds `block_author` (nullable `text`) to
`agent_worktree`: the subject qits-projects names as having set the item's explicit block. An agent
whose own subject set an `EXPLICIT` or `BOTH` block is still nudged. A column on a `CausedRow`, so no
`ArchRulesTest` decision; see "Agents and the workspaces they run in", Nudge.
**`V31__agent_branch_consumed.sql`** (qits-1605) adds `branch_consumed_at`, `consumed_version` and
`consumed_commit` (all nullable) to `agent_worktree`: that a release consumed the agent's wrapper
branch while it was ACTIVE, and that release's refs. A release no longer ends an open item's agent;
it is OBSOLETE once its item is closed too. A dispatch on the same wrapper branch, or a revive,
clears the three. Columns on a `CausedRow`, so no `ArchRulesTest` decision; see "Agents and the
workspaces they run in", Clean up.
**`V32__desk_waits.sql`** (qits-1618) gives `agent_wait` a second holder: `agent_id` becomes
nullable beside a new `desk_project_id` (the qits-projects project uuid, no foreign key), and
`ck_agent_wait_holder` holds exactly one of them. `closed_event_id`, `closed_turn` and `announced_at`
carry a closed desk wait's `DeskWaitClosed` until the bus has taken it. Columns on a `CausedRow`, so
no `ArchRulesTest` decision; see "Declared waits".
**`V33__agent_attention.sql`** (epic qits-1681) adds what a wait waits on to `agent_wait`
(`subject_kind`, `subject_ref`, `subject_id`, `subject_qualified_id`, `target_states`,
`subject_state`, `subject_state_at`, `subject_expected_by`, `subject_resolved_at`, `subject_error`)
and what an agent needs to `agent_worktree` (`blocked_at`, backfilled with `now()` for the explicit
blocks standing at migration, `desk_asked_at`, `attention_code`, `attention_reason`,
`attention_since`, `attention_wait_id`). All nullable, on two `CausedRow`s, so no `ArchRulesTest`
decision; see "Declared waits".
**`V35__agent_stopped.sql`** (epic qits-1667) admits `STOPPED` in `run_state`: it drops V21's inline
check by the name postgres gave it, `agent_worktree_run_state_check` (`<table>_<column>_check`, the
rule V12 relied on for `workspace_runtime_status_check`), adds `ck_agent_worktree_run_state`, and
rewrites `ck_agent_worktree_placed` to `run_state in ('QUEUED','STOPPED') or workspace_id is not
null`: an agent stopped while queued has no workspace. `AgentSchemaTest` inserts both shapes.
**`V36__wait_waiter_subject.sql`** (qits-1759) adds `agent_wait.waiter_subject` (nullable): the
principal that waits, whose own `EntityCommented` never matches the wait. Not shown by any door. A
column on a `CausedRow`, so no `ArchRulesTest` decision; see "Declared waits".
**`V38__wait_broken.sql`** (qits-1961) admits `BROKEN` in `agent_wait.state` — it drops V23's
inline check by the name postgres gave it, `agent_wait_state_check`, and adds
`ck_agent_wait_state` — and adds `broken_reason` (nullable `text`, the platform's one line on why
a wait broke) and `expiry_is_ceiling` (`not null default false`: the expiry is the platform's
ceiling, not a timeout the waiter asked for). It gives the OPEN rows standing at migration a
ceiling: no expiry becomes `greatest(created_at + 8 h, now() + 1 h)`, an expiry later than
`created_at + 24 h` becomes `greatest(created_at + 24 h, now() + 1 h)`, both marked
`expiry_is_ceiling`. Columns on a `CausedRow`, so no `ArchRulesTest` decision; see "Declared waits".
**`V39__agent_phase_times.sql`** (qits-2007) adds `placed_at`, `started_at` and `queued_at` (all
nullable, no backfill) to `agent_worktree`: when the agent was last placed in its slot, when its
harness was last started there (`AgentStarted`), and when it last became QUEUED. The agent views
compute `phase` (QUEUED, PROVISIONING, STARTING, READY) and `phaseSince` from them, the slot's
runtime status and its daemon's connection (`AgentPhases`); `runState` and `activity` keep their
meanings. A requeue and a stop clear the first two; a yield keeps both, since a yielded agent keeps
its harness. A row placed before the migration falls back to whether this process started it or its
daemon reports it. Columns on a `CausedRow`, so no `ArchRulesTest` decision.
**`V40__wait_timer.sql`** (qits-2309) drops `not null` from `agent_wait.selection` and
`event_name`: a timer has neither. No backfill. Columns on a `CausedRow`, so no `ArchRulesTest`
decision; see "Declared waits".
**`V41__project_agent_waits.sql`** (qits-2596) gives `agent_wait` a third holder, a project agent:
`project_agent_subject` (its token's principal), `project_agent_project_id` (its `project` claim),
`work_id` and `work_qualified_id` (the item the wait is held for). `ck_agent_wait_holder` is
rewritten to "exactly one of `agent_id`, `desk_project_id`, `project_agent_subject`";
`ck_agent_wait_project_agent` holds that such a wait names its project and its item; the partial
index `agent_wait_project_agent_open` serves the per-item cap and relay. Columns on a `CausedRow`,
so no `ArchRulesTest` decision; see "Declared waits".
**`V43__transcript_usage.sql`** (qits-2675) adds `transcript_usage_message` (`session_id`,
`message_id`, `agent_id`, `recorded_at`; key `(session_id, message_id)`): the assistant messages
already counted into `AgentUsageRecorded`. **No entity maps it** — its one writer is the native
`insert … on conflict do nothing` in `persistence/TranscriptUsageMessageRepository` — so there is no
`ArchRulesTest` or `EntityExposureTest` decision, and the entity diagram does not show it. See
"Agent transcripts".
**`V30__workspace_leases.sql`** (epic qits-1481, qits-1532) retires the workspace runners: it first
copies every row with a `runner_id` into `legacy_placement(row_id, old_runner_id, engine_id,
hostname, runner_name)` — `engine_id` and `hostname` from the runner's `capabilities ->> 'engineId'`
/ `'hostname'`, which qits-workspaces-runner-daemon never reported, so both are null on every row
and the runner's name is copied as the last way to find its node — then adds `workspace.lease_id`,
`target_id` and `adopted_volume`, renames placement RUNNER to TARGET (`ck_workspace_placement`,
`ck_workspace_direct_only_admin` and the new `ck_workspace_lease_placement` rewritten around it),
stops the rows that were QUEUED or PROVISIONING for a runner, and drops `workspace.runner_id` and
`workspace_runner`. `LegacyPlacement` is **`@Uncaused`**: the migration writes every row. See
"Placement: DIRECT and TARGET".

**`V18__dispatch_command_id.sql` adds `dispatch_command_id` to `workspace`** (qits-895): the daemon
command the last launch this service made started, replaced by every accepted launch
(`DispatchService.recordLaunchedCommand`). A column on a `CausedRow`, so no `ArchRulesTest` decision.
**It is mapped `insertable = false, updatable = false` and written only by
`WorkspaceRepository.recordDispatchCommand`, a bulk update**: `Workspace` has no `@DynamicUpdate`,
so any other transaction's flush of a row it loaded before the launch committed would put the old
id back. See "The agent-activity rollup", the relay paragraph.

**The target is PostgreSQL 18.4** — the tag `components/qits-database/qits-database-oci` is built
from, and the version the suites' embedded binaries are, so a migration is proved against the engine it ships on.
Two H2 habits are gone with it: a rule that applies to some rows is a **partial unique index** now
(`create unique index … where …`, which is what `uq_workspace_active_branch` finally is, instead of
the generated column H2 forced), and `clob`/`blob` are `text`/`bytea`. The second is also an entity
rule — see below.

**`@Lob` is banned on this context's entities.** On H2 a `@Lob String` was a clob and the two agreed;
on postgres `@Lob` means a LARGE OBJECT, so Hibernate binds an oid and the insert fails against the
column the migration declares. Spell it `@Column(columnDefinition = "text")` — or `"bytea"` for
bytes — as `Workspace.preamble`, `WorkspacePromptDraft.content` and `WorkspacePromptAttachment.bytes` do.

**Native SQL is postgres SQL.** `WorkspacePromptDraftRepository.upsert` is `insert … on conflict (…)
do update` — H2's `merge into … key (…)` until the move — and `AgentWaitRepository.lockDesk` takes a
`pg_advisory_xact_lock` keyed on the project, because a desk has no row of its own to lock while its
cap is counted (qits-1618); `lockProjectAgent` takes one keyed on the project agent's subject and
work item, for the same reason (qits-2596). `TranscriptUsageMessageRepository.claim` is `insert …
on conflict do nothing` (qits-2675).

Remember that workspace rows are **soft-deleted**. A child table in another context gets no cascade;
publish through `WorkspaceResolved` instead, and fire it synchronously inside the resolving
transaction so observers can join it.

## Surviving a postgres cutover

The platform restarts its own postgres, and this service has to still be there afterwards. Two
layers, and they are not interchangeable.

**Layer 1 is three config lines per postgresql datasource**, and all three are needed:
`jdbc.driver=eu.wohlben.qits.db.PatientPgDriver`, `jdbc.validate-on-borrow=true`,
`jdbc.acquisition-timeout=15S`. The driver (qits-db-core) delegates to pgjdbc and **holds** a
connection request while postgres is coming back — refused, unreachable and `57P03` only, so an auth
failure still fails at once. `validate-on-borrow` turns a dead pooled connection into a fresh
creation attempt, which is the thing the driver makes patient, and the acquisition timeout keeps the
pool's waiter alive while it works. Measured: Agroal does **not** spend its acquisition budget on a
failed connection *creation*, so the last two lines alone never held anything.

`DatasourceBaselineTest` (in `service`) fails the build when a datasource is missing a line. It runs
there and not in `domain` because **two** postgresql datasources reach the deployable — `workspaces`
from the domain jar and `eventstream` from the qits-eventstream jar — and only this module sees both.
The eventstream one's three lines currently sit in `service`'s `application.properties` as a
stand-in, because the released jar predates them; the comment there says when to delete them.

**Layer 2 is `DbRetry` at read seams, and it is placement-sensitive.** Layer 1 cannot help a request
whose connection died *after* statements ran; a plain `DbRetry.call` re-runs the block, which is
safe for a read and not for an arbitrary write, so it is explicit and rare. Today there is exactly
one: `DaemonForwarder.resolve` (both proxy routes call it), the daemon lookup that
backs the proxy's 404s — the only path to a workspace-daemon's API, so a blip there takes the file
browser, the terminals and the coding-agent surface down and calls a live workspace missing.

Three rules govern where a wrap may go, and the first is why this one is at the caller rather than
inside `DaemonProxyTargets.resolve`:

- **Outside the transaction.** `resolve` is `@Transactional`; retrying inside it would re-run
  statements on a transaction already marked for rollback. The retry has to surround the
  transactional call so each attempt gets a new one.
- **Never inside a `synchronized` monitor.** Several `WorkspaceService` methods are synchronized —
  sleeping in one holds the lock for the whole deadline. Stay away from them.
- **Never split a deliberate multi-op bracket.** Wrap what runs *after* irreversible work, never a
  bare insert: a commit whose ack was lost would be duplicated.

`ContainerProxyDbPatienceTest` proves both halves — a severed connection is retried once and answers,
and a genuine absence still 404s on the **first** attempt, because an absent row is an answer rather
than a failure. Widen the retry to "anything that went wrong" and every unknown id would sit on the
deadline before 404ing.

**Layer 3 is `DbRetry.inNewTx` at write seams**, which is a different method for a real reason:
`call` retries a block, and when the block is a write, a connection that died inside the *commit*
round trip would be retried into a second write. `inNewTx` owns the transaction boundary, so it can
tell the two apart — it retries only a failure **thrown out of the body** that is connection-classed
(Quarkus rolls a failed body back and never commits it, so that position is known), and rethrows
everything the transaction manager reports, a `RollbackException` included. Narayana spells "the
commit failed, outcome unknown" and "rolled back before committing" with the same exception type, so
a rollback it claims is not evidence of anything.

Three things follow, and each is a way to get this wrong:

- **The wrapped method loses its `@Transactional`.** `inNewTx` opens the transaction per attempt;
  an annotation on top of it would only be the interceptor joining the one already open. The wrap
  goes at the public method and the retried unit is a private one.
- **The body is DATABASE-ONLY.** It re-runs, so anything in it that is not a row — a push, a
  container call, an HTTP call, an event — happens once per attempt. Every wrap here fires its
  `WorkspaceChangePublisher` hint *after* the unit, and hands the repository id out of it so the
  hint needs no second query.
- **The unit ends with a `flush()`, or the retry buys nothing.** Hibernate sends a `persist` at
  commit by default, which is precisely the phase `inNewTx` reports rather than repeats. Flushing
  last moves the write into the statement phase, where a lost connection is a certain no-commit.
  The draft's own writes need no flush: they are native `insert … on conflict` / `delete`
  statements, which execute where they stand.

**Three writes are wrapped, and they were chosen for what a lost one costs**, not for being writes:

- **`WorkspacePromptDraftService.saveDraft`** — the autosave, on a debounce while someone types. It
  is also the perfect first adopter: one `insert … on conflict`, idempotent by construction, which
  is why `WorkspacePromptDraft` is `@Uncaused` in the first place.
- **`WorkspacePromptDraftService.deleteDraft`** — delete-if-present, twice, in one transaction
  deliberately: a draft kept with its images gone is a broken composition.
- **`WorkspacePromptAttachmentService.addAttachment`** — a paste, whose bytes nothing else holds a
  copy of. The row id is minted **before** the retried unit so every attempt writes the same primary
  key; generated inside, a retry would be a second row.
**What is deliberately not wrapped**, beyond the read-seam rules above (which all still hold — stay
outside `WorkspaceService`'s `synchronized` methods, and never split a multi-op bracket):

- **The workflow verbs** — `createWorkspace`, `createSlot`, `mergeBranch`, `cleanupBranch`,
  `discardWorkspace`, and every agent scheduler pass. They orchestrate pushes and containers, so their bodies are not database-only
  and re-running one is not a re-run of a write.
- **The fail-soft diagnostics**: dropping one is the designed behaviour.
- **`updateAttachment` / `deleteAttachment`** — verbs on an image already on screen and already in
  the database. A failed one is the same click again, which is worth less than a wider wrapped set
  costs to review.

`PromptDraftWritePatienceTest` proves the pair, and it is shaped unlike the read test on purpose:
its wound fires *after* the real statement has run, because only that arrangement can tell a retry
that re-executed rolled-back work from one that added a second effect. `prompt_version` is the
witness — the upsert bumps it once per execution, so a save that survived one severed connection
reads **1**. Its second case is a SQLState `23505` violation surfacing on the **first** attempt,
which is the same narrowness assertion the read test makes about an absent row.

The measurements are in the superproject's `db-patience-plan.md`; the doctrine is step 9 of
`docs/project-setup-quinoa-angular.md`.

## What identifies a workspace

`Workspace.id` — the generated `Long`. It is what routes, the ports and every FK'd child table use,
and it needs no `repositoryId` beside it, because a unique id is already unique.

`workspaceId` (the string) is a **branch-derived label**, not an identifier: unique only per
repository, only among ACTIVE rows, and reusable once a workspace resolves. It stays the
path/container-name segment — `containerName(workspaceId, repoId)` and the on-disk workspaces dir
both keep it deliberately — and it is still guarded for uniqueness among ACTIVE rows so those paths
stay unambiguous. Do not reintroduce it as an identity: that is what let two ACTIVE workspaces own
one branch.

The **branch** is the resource a workspace claims. At most one ACTIVE workspace per
`(repositoryId, branch)`, enforced in `createWorkspace` and structurally by `UQ_workspace_active_branch`.

The **daemon control plane** is keyed on the id too: `DaemonControlSocket` is
`/workspaces/daemon/{id}` and `WorkspaceDaemonRegistry`'s maps are `Map<Long, …>`. A daemon
still announces its own label in its `Hello`, and the registry keeps it (`DaemonConnection.label`)
purely so events and log lines read readably.

The socket takes that id as a **`String` and parses it**: websockets-next rejects the endpoint at
build time — `@PathParam must be java.lang.String` — and the failure surfaces as an unloadable test
class, not as a compile error, so it is worth knowing before you type `Long`.

`LegacyDaemonControlSocket`, which served the old label path (`/api/workspace-daemon/{label}`) for
containers provisioned before the move, is **deleted** (qits-780): measured live, no daemon had
dialled it in seven days, and every container carries the id-addressed URL. Its label branch in
`DaemonAgentBindingCheck` went with it. A container that still dialled the label path would simply
have no control socket until recreated.

## Where this service answers

One surface. This service has a host of its own, `workspaces.<env>.<domain>`, but serves **no web
client** there any more (qits-1245): `/`, `/workspaces` and `/workspaces/` are plain 404s. Every route is
`/workspaces/<second level>/…`, always: the edge routes **verbatim by prefix**, so the service serves
the prefixed path itself, on its own host and on every other one; there is no unprefixed form, on the
edge or on `qits-net`. `README.md` has the table.

The one thing to know before you add a route: **`quarkus.rest.path` moves the JAX-RS routes and
nothing else.** A raw Vert.x route or a `@WebSocket` path registers straight onto the router with a
literal and must carry `/workspaces` itself. Five do, each for its own reason:

- `DaemonControlSocket` — `/workspaces/daemon/{id}`, and a **cross-repo contract**:
  `WorkspaceContainerFactory` injects `ws://<host>:<port>/workspaces/daemon/<id>` as
  `QITS_WORKSPACE_DAEMON_URL` and qits-workspace-daemon dials exactly that. Change both together.
  A daemon holding a workspace token presents it at the edge, which forwards a platform-audience
  JWT on every upgrade; the endpoint requires `qits:system` or `qits:agent`. The bearer is checked
  by the same quarkus-oidc tenant as every REST door: discovery on, so its `iss` must be the issuer
  qits-idp publishes in its discovery document — there is no `quarkus.oidc.token.issuer` and never
  will be (qits-708, qits-730; `security.BearerIssuerTest`). A caller with
  `qits:agent` and not `qits:system` may open only its own workspace's socket: `DaemonAgentBindingCheck`
  (an `HttpUpgradeCheck`, so the refusal is a real 403 before the upgrade) compares the token's `sub`
  with the row's `commissioned_token_subject` (qits-812; `Workspace.boundSubject`). A row holding no
  token binds nobody, and a client id never matches (qits-876). Every TARGET row holds a token, and
  so does a DIRECT admin row on an edge plane (qits-1084), whose daemon then dials
  `wss://workspaces.qits.<domain>/workspaces/daemon/<id>` through the edge rather than the
  `ws://` qits-net address. `DaemonSocketBearerLifetime` drops the bearer's expiry on this path for a
  `tok-` subject only, so a token daemon's socket outlives the edge's 300 s JWT.
  `qits:system` is not bound until agents switch to their own role (phase 4 of epic qits-543,
  dossier page "Plan (as of 2026-09-13)"). The local/no-IdP topology
  stays anonymous only while the machine-auth rollout gate is off. Do not make this path public to
  repair a failed dial-home: a missing bearer is an integration failure, not a routing exception.
- `ContainerProxyRoute` — `ContainerProxyPath.PREFIX`, `/workspaces/container/`, **the only path by
  which anything reaches a workspace-daemon's HTTP API.** `container` and not `daemon` because the
  control socket already owns that segment, and that literal is the one hardest to change (it is
  baked into every running container). Not a gateway route, and there must never be a `DAEMON`
  constant in the gateway's `QitsService`: a daemon is one process per container with no stable
  address to configure, and this service owns the row and the lifecycle.
  **It rewrites no path**: the daemon receives `/workspaces/container/{id}/files`, not `/files`, and
  is told that prefix is its own address via `QITS_WORKSPACE_DAEMON_API_BASE_PATH`
  (`ContainerProxyPath.base`, injected by `WorkspaceContainerFactory`). A hop that rewrites a path leaves
  the two ends disagreeing about the destination's address; do not add a `substring` here.
  **A WebSocket upgrade does not go through `vertx-http-proxy` at all** — `proxyUpgrade` does it by
  hand. Two reasons, both read out of 4.5.26. The library skips its whole interceptor chain on an
  upgrade, so the bearer never reached the daemon and both interactive sockets answered 401 (the
  same defect the gateway works around in `EdgeHeaders.applyToUpgrade`). And the pipe it then builds
  is bare `a.handler(b::write)` installs with **no `writeQueueFull`, no `pause`, no `drainHandler`**
  and a failure arm that prints `"Handle this case"` and a stack trace — so a chatty process on a
  terminal socket piles up in this process's heap. The hand-rolled path pauses and drains in both
  directions (the discipline `DaemonStreamRoute` already had one hop further in) and forwards a
  refused handshake with the daemon's own status instead of a bare 502. It pipes **raw bytes, never
  frames**: re-framing would break the terminal's close semantics.
  A stub origin that accepts any handshake shows neither defect, which is why
  `ContainerProxyRouteTest` rejects on a bad bearer and parks a reader mid-flood.
- `AgentProxyRoute` — `AgentProxyPath.PREFIX`, `/workspaces/agent/` (singular, so it shadows nothing
  under `/workspaces/api/agents`; epic qits-1667): the daemon of the workspace an agent is placed in
  **now**, addressed by the agent. It is the one hop that **does** rewrite a path, and it is not the
  exception the container route's rule forbids: its own sub-paths (`terminal`, `chat`, `log`,
  `files[/…]`, `detection`, `component-map`, `prompt-refinements`) are not the daemon's address, and each is mapped onto
  the daemon's own path under `ContainerProxyPath.base(agent.workspaceId)` — the daemon still sees
  only `/workspaces/container/{id}/…`. The forwarding half (`resolve`, `route`, the hand-rolled
  upgrade, the pipe, `bearer`, `hostRewrite`) lives in `DaemonForwarder`, which both routes call with
  `(rc, resolved, daemonUri)`: the container route passes the inbound URI, so its behaviour is the
  one it always had. The agent row is read off the event loop in `QuarkusTransaction.requiringNew()`
  inside `DbRetry.call`, as the container route reads its binding. Admission: `qits:system`,
  `qits:admin`, `qits:admin-agent` every agent and route; `qits:agent` its **own** agent only
  (`DaemonAgentBindingCheck.subjectOf` equals `commissioned_token_subject` — not the workspace's
  `boundSubject`, the rule qits-1575 calls too wide); `qits:desk`/`qits:desk-admin` the GET routes of
  every agent and no socket; else 403, logged with subject, roles and agent id.
  `quarkus.http.auth.permission.agent-proxy` keeps anonymous out. `AgentProxyRouteTest` pins the map,
  `AgentProxyAuthorizationTest` the roles.
- `DaemonStreamRoute` — `WorkspaceTunnels.STREAM_PATH_PREFIX`, `/workspaces/daemon/stream/`, where a
  daemon's reverse-tunnel dial-back lands. It shares a prefix with `DaemonControlSocket` and does not
  collide (`{id}` matches one segment, so no daemon can be named `stream`), and it is a **raw** route
  rather than websockets-next for a hard reason: `io.quarkus.websockets.next.Connection` exposes
  `sendBinary` and no `writeQueueFull`/`drainHandler`, and a byte tunnel with no backpressure signal
  is an unbounded heap buffer. `request.toWebSocket()` gives a real `WriteStream`. A token row's
  dial-back — every TARGET row, and a DIRECT admin or editor row on an edge plane (qits-1084) —
  comes through the edge and must also carry a validated bearer whose `sub` is the row's token
  subject (`WorkspaceTunnels.DialBack.tokenBound`, captured when the tunnel opens); otherwise the
  same bare 404 an unknown nonce gets. A row holding no token dials back on the nonce alone.
- `CaptureCorsRoute` — derives its path from the REST prefix instead of repeating it, because a
  preflight on a different path from the POST it clears is worth nothing, and the client reads a 404
  there as "hide the button" rather than as an error. It reads **`qits.rest.path`**, not
  `quarkus.rest.path`: the Quarkus key is build-time and resolves to the `@ConfigProperty`
  `defaultValue` in a native image, which put the preflight on `/capture` and left the real endpoint
  answering browsers with RESTEasy's bare 200 and no CORS headers — green suite, dead button.
  `application.properties` spells `qits.rest.path` once and derives `quarkus.rest.path` from it, so
  there is still no second value to drift. `RootPath` normalizes both that key and
  `quarkus.http.root-path`; use it rather than doing the string arithmetic by hand.

`/workspaces/q/*` (openapi, swagger-ui) sits outside `quarkus.rest.path` and moves only with
`quarkus.http.non-application-root-path`. `quarkus.swagger-ui.path` is relative and follows on its
own — do not pin it.

**There is no SPA fallback any more**, so nothing has to be kept off it: a path under
`/workspaces` that no route claims is a 404 on its own. The `quarkus.quinoa.ignored-path-prefixes`
key, and the `WebUiRedirect` that sent the bare `/workspaces` to the client, went with Quinoa
(qits-1245). `WebUiGoneTest` pins the 404s.

**A workspace is not a sub-resource of a repository.** This context holds a repository id as a
string, in another database, with no FK — so collections filter by `?repositoryId=` and an item is
`{id}` alone. `/branches/{merge,cleanup,resolution}` take `?repositoryId=` too: a branch has no id of its own,
so the repository narrows and the body names the branch. `history/{id}` carries no repository at
all; it was decoration on the item routes and a real filter only on the collection.

**The bootstrap chain is gone (qits-1152, D19)**: the host's runner, `workspace_bootstrap_run`
(`V20`), its `bootstrap-runs` read and the protocol's bootstrap frames. Agents set up what they need
themselves.

**Workspace services are gone, not moved (qits-947).** The dev servers a repository could declare
under `services:` — run by the daemon's `ServiceSupervisor`, projected here by a host
`ServiceSupervisor`, framed through `/workspaces/service/{row}/{svc}/**` and recorded in
`service_event` — were taken out of scope and removed end to end, with nothing replacing them:
`ServiceProxyRoute`, `/workspaces/api/service-events`, the `SERVICES`/`SERVICE_EVENTS` hint topics,
the `qits.services.*` keys, every `SERVICE*` container env var and the table (`V19`). Two
tolerances stay on purpose, for daemons built before the removal: `QitsConfig` ignores unknown properties, so
an old daemon's `services:` key does not degrade its config view to empty; and the sealed-protocol
switches (`WorkspaceDaemonRegistry.onMessage`, `WorkspaceTunnels.capabilityFor`) end in a `default`
arm instead of naming the service records and the `SERVICE` stream target, so this compiles against
the protocol jar both with and without them. Do not reintroduce a host-side service concept on the
strength of those remnants.

**A streamed start ends when its provision does** (`finishProvision`); the bootstrap phase that
used to follow it went with the chain.

Host-owned surfaces are plain JAX-RS under `qits.rest.path`:

- `GET /workspaces/api/workspaces/{id}` — the single-workspace read. The same `WorkspaceDto` the
  collection serves, so a detail page opens from a bare id; ACTIVE only, 404 for a resolved one
  (whose live half would be uniformly null — `history/{id}` is where that record stays readable).
- `GET`/`PUT`/`DELETE /workspaces/api/agents/{id}/prompt-draft` — the composition the agent's next
  turn is written in (keyed on the agent since qits-1152). Database rows, no container.
- `GET`/`POST`/`DELETE /workspaces/api/agents/{id}/prompt-attachments[/{attachmentId}]` — its
  images, on their own SSE topic so a debounced text autosave does not re-download every picture.

Resolving an id costs a query, which matters on the **SSE routes**: a `Multi`-returning method runs
on the IO thread, so a lookup in one throws `BlockingOperationNotAllowedException` (a 500) unless
the method is `@Blocking` — see `WorkspaceEventsController`. Ordinary JAX-RS methods are dispatched
to worker threads already and need nothing.

## The agent-activity rollup, and why `ENDED` is kept

`WorkspaceDaemonRegistry` caches each daemon's agent-activity reports per `commandId` and rolls them
up per workspace: **BUSY > WAITING > IDLE > ENDED**, else null. `WorkspaceDto.agentActivity` is that
rollup, and it is RUNNING-only and self-healing like `clean` — a disconnect drops the whole
workspace's entries and a reconnect re-reports them.

`ENDED` used to be **evicted on arrival**, which meant the host could never report it. That is not a
missing field, it is a deleted workspace: the agent-activity bar is ordered by when a workspace's
state last changed, so a session that has just stopped belongs at the front — it is the one waiting
for your next prompt — and eviction made it vanish at precisely that moment. It is kept now and
expires on `qits.workspace.agent-activity.ended-ttl-ms` (30 min: survives a reload and a coffee
break, does not still claim a slot hours later).

Two properties worth not simplifying away:

- **The TTL is evaluated on every read**, not only by the sweep, so the rollup is correct the instant
  it passes. `sweepEndedSessions` exists to *announce* the expiry — nothing on the detail page polls,
  so an `AGENT_ACTIVITY` hint is the only way a fade reaches a browser.
- **A live report always wins.** A resume overwrites the same `commandId`'s entry, so the TTL only
  ever governs a session that stayed finished.

`ENDED` is lowest precedence deliberately: a workspace with one finished session and one still idling
has a live conversation in it.

**A killed agent is an `ENDED` plus a `runtimeError`** (qits-951). The OOM killer takes the agent and
leaves the container — PID 1 survives, docker still says `running` — and a SIGKILLed agent fires no
hook, so the rollup used to keep the `IDLE` it last heard and the workspace read exactly like a turn
that finished. A daemon at capability 7 sends `ENDED` itself with `hookEvent` `OomKilled`/`Killed`;
`WorkspaceDaemonRegistry.onAgentKill` writes `AGENT_OOM_KILLED: …`/`AGENT_KILLED: …` onto the row
through `AgentKills` and takes it back off on the next `BUSY`. Every re-provision clears it as it
clears any `runtimeError`; a runner inventory deliberately does **not** (the container is running,
which is no news to an agent kill). Until the protocol pin carries `AgentActivity.message()` the
sentence is the host's own and names no memory cap.

**An agent's waiting state is relayed to qits-projects** (qits-895; per agent since qits-1152),
which derives a work item's BLOCKED from it. A daemon sets `AgentActivity.awaitingInput` (null =
unknown, never relayed) and, at capability 10, `agentId`. `AgentService.onActivity` stores the flip on
the agent row (`waiting_since`) and relays only a flip (and, since qits-1460, every frame names the
agent's open waits in `waitingOn` — see "Declared waits"), through the `AgentWaitingReporter` port
(`wiring/HttpAgentWaitingReporter` → `POST /projects/api/work/{workId}/agent-waiting`). A frame naming
no agent is a person's own session and relays nothing. The registry also keeps the last state per
agent (`AgentActivityView`), which the scheduler reads to say a turn at a turn boundary.
**Typing a turn does not clear `waiting_since`** (qits-1511): neither the drive nor a wait's wake
touches it, only the BUSY frame of the turn's `UserPromptSubmit` does — an ordinary flip, relayed
like any other, so the item's "waiting for you" clears when the agent starts working. The drive
used to clear it and relay `TurnDelivered` at once; a turn the harness swallowed (typed into a
permission dialog) then left an idle agent that read as busy, never nudged and never yielded. The
drive stamps `last_activity_at`, which restarts the nudge's and the yield's quiet clocks, so
neither acts in the seconds before the BUSY frame arrives.

## The protocol is a dependency, and its version is the workspace image

`workspace-daemon-protocol/` used to be a module here — a byte-identical copy of the daemon repo's,
same java package, different artifactId, because that module was published nowhere. **It is gone.**
qits-workspace-daemon publishes it as `eu.wohlben.qits:qits-workspace-daemon-protocol`, and this
reactor depends on it. Its own pom always said this would be the day: the package was kept identical
precisely so the swap would be a pom change with no source edits, and it was.

**The version of that jar IS the `qits/workspace` tag this service starts containers from.** One
artifact carries both, because the thing this service must *speak* and the thing it must *start* are
one release. `WorkspaceImage.VERSION` is the constant; `WorkspaceContainerFactory.imageVersion()`
reads it. (The editor image's pin went with the editor, qits-1152.)

**What that replaced, because the failure is the reason for all of it.** Both versions used to
arrive as `env.QITS_WORKSPACE_IMAGE_VERSION` / `env.QITS_EDITOR_IMAGE_VERSION`, qits-configuration
entries its release listener rewrote the moment an image was pushed. So a new daemon was used by the
next workspace with nothing having tested the pair, and the fallback defaults shipped in `domain`'s
properties file aged in silence until they named images the registry's retention had deleted — any
run *without* the injection started from a reference that could not be pulled. A dependency cannot
age that way: it has to **resolve** for this reactor to build.

Three consequences worth keeping straight:

- **A protocol change reaches this service as a version bump, gated here.** Add a message in the
  daemon repo, release it, let qits-platform-maintenance move the pom line, handle the new case in
  `WorkspaceDaemonRegistry.onMessage`. Slower than editing a vendored copy, and that is the point —
  the host that must understand a frame is the one whose gate now sees the change.
- **`WorkspaceDaemonPinIT` is what makes the pin mean something.** It downloads the daemon at exactly
  the pinned version, runs it as a process and round-trips the real protocol. It is named in
  `.config/qits/userflow-stories`, the one-class-per-line list the composed QA pipeline turns into
  `-Dit.test`; a test not named there never runs, so the two move together.
- **The two config keys survive as emergency overrides and must stay unset.** They are `Optional`
  with no shipped default, so absent is the ordinary state. Setting one pins an image nothing has
  tested against this service, which is the honest reading of an override.

**qits-projects-service still vendors a copy of the same module.** Until it takes the dependency too,
`diff -r` against the daemon repo is still the drift detector over there.

## The mirror, and what it replaced

Nothing here opens the shared volume of bare origins any more — there is no config key naming it and
a deployment does not mount it. Each repository is **mirrored** under
`qits.workspaces.data-dir` (`mirrors/<repoId>.git`, worktrees beside it), filled by `git clone
--mirror` and kept current by `git fetch --prune` — qits-ci's own cache pattern, one size larger
because this service has to merge and not only read config.

Three kinds of git call, and the distinction decides correctness:

- **Wire reads** (`ls-remote`) answer *does this branch exist* and *what sha does the host hold*.
  Authoritative, and deliberately not cached: `ensureContainer` **abandons a workspace** on that
  answer, and a mirror one fetch behind would report a live branch as gone. An unreachable host
  **throws** rather than answering "gone", because "I could not ask" and "it is not there" were one
  value while the origin was a directory and must not be over the wire.
- **Local reads** (`rev-list`, `merge-tree`, `merge-base`) need objects, so they run in the mirror
  and the caller refreshes first. `qits.workspace.git.mirror-freshness-ms` bounds how stale one may
  be; it is 5 s because the workspace listing computes ahead/behind per workspace and a browser
  polls it. Nothing that *decides* anything reads through the window — `canCleanupBranch` forces a
  refresh, and a refresh that fails leaves the counts UNKNOWN, which refuses.
- **Writes** are pushes. All of them. `createBranch` is `push <from>:refs/heads/<new>`, cleanup and
  discard are `push :refs/heads/<branch>`, and a merge is a worktree on the mirror plus
  `push HEAD:refs/heads/<target>`. There is no other door, which is the property the whole change
  exists to establish.

**No push option is left.** `-o qits.release` went with the release door — the git host's
protection hook guards the default branch alone, and nothing here writes one — and so did the push
option that used to quiet a release's trunk push and `RepoMirror.createBranch`'s own copy of it: CI
is gated only by release requests now, so there is nothing left for a push to suppress, and every
push this module makes, including a branch create, is an ordinary one. The mirror is a **cache**:
delete it and the next request re-clones.

## The release door left, and what stayed

**Until 2026-09-03 this service released.** `POST /workspaces/api/workspaces/{id}/release` and
`POST /workspaces/api/branches/{release,execute-release}` merged a branch into the repository's
default branch, stamped a CalVer `YYYY.MMDD.HHMMSS` version into the same index, committed both as
one `release(<version>): <summary>` commit, pushed it atomically with an annotated tag under
`-o qits.release`, published `SCMRelease`, and promoted the same sha onto an `environment/*` entry
branch. **All of it is gone**, along with `Mode.RELEASE`, `VersionStamp`, `VersionBumper`,
`MavenVersionBumper`, `NpmVersionBumper`, `PomVersions`, `PackageJsonVersions`, `TextSplice`,
`DeploymentSpecReader`, `ReleaseAnnouncer`, `SCMReleaseAnnouncer`, the `workspaces-events` module
that held `SCMRelease` (the name came back with qits-1236 for the lifecycle events, and holds
nothing of the release), and `qits.workspaces.release.entry-branch`.

**A release is a release request in qits-projects now**: it folds `main`, the named branches and
every released-but-unmerged tag onto a `release/<id>` branch through qits-githost's in-core git
primitives, the QA pipeline builds that fold, and a green gate stamps the manifests, tags the fold
and publishes `SCMRelease`. `main` is finalized after the deployment. The bump engine's logic was
ported to qits-projects (`PomVersions` there carries the note); the version-uniqueness guarantee is
now githost's refusal to overwrite a tag ref rather than an atomic branch+tag push.

**`/workspaces/{id}/integrate` and `/workspaces/{id}/merge` are gone (qits-1152, D21)**, and
`BranchIntegrator` with them: a workspace is a slot with no branch, and the "done" signal is the work
item's VERIFIED, which opens a release request in qits-projects for the agent's branches. What
stayed is the branch-keyed pair below and the `gitmirror` primitives.

**`POST /workspaces/api/branches/{merge,cleanup}`** are the branch-keyed pair, and both are a
person's door (`@RolesAllowed("qits:admin")` at class level, restated in each body — see
`BranchController`'s comment for the measurement behind the belt-and-braces). `merge` takes an
arbitrary target and answers with conflicts rather than throwing; `cleanup` removes a branch when
that loses no work.

**`POST /workspaces/api/branches/resolution?repositoryId=<id>` is the one door a release calls, and
it is not a release door.** Body `{branch, target?, commit?, result?}`, answering
`{resolved, workspaceId?}`; `{qits:admin, qits:system}` on `BranchResolutionController`, a class of
its own — `BranchController`'s class role is a person's, and a class-level `@RolesAllowed` is
enforced on ArC's internal calls too, so widening that class is the 403 of 2026-09-03 pointed the
other way. It exists because of an **absence**: qits-projects' Auto Release deletes each released
branch through a githost primitive that writes the ref in core and fires no event, so the workspace
standing on that branch stayed ACTIVE forever, holding a container, a volume and a commissioned
credential for a ref nobody can fetch (measured live 2026-09-05, the storage-creep wrapper
workspace). What arrives is a fact about a branch; what happens is the resolution this service
already performs whenever a branch stops existing. `target`/`commit` are the release's version and
sha carried onto the history event and read as nothing else — nothing here merges, stamps, tags,
pushes or announces, and the events module does not come back for it.

Four things about it are decided rather than incidental:

- **No workspace is the normal answer**, `resolved:false` and not a 404 — most released branches
  carry none — which is also what a second call answers, and the caller is best-effort and retries.
  That path asks qits-projects nothing at all: the common answer must not cost a round trip.
- **The main workspace is refused on BOTH belts** — `parent == null` on the row, and the branch
  equalling the repository's default branch — because they are independent readings (ours and
  qits-projects') and a main branch renamed between them leaves exactly one right. An ordinary
  discard still resolves a main workspace, but since qits-780 `doDiscard` keeps its branch on the
  same two belts.
- **`doDiscard` gained a `deleteBranch` flag rather than a copy.** The ref is already gone, so the
  push would be a round trip whose only outcome is the failure that method's catch swallows — a
  stated no-op instead of a silent one, the reading `ensureContainer`'s branch-gone abandon already
  makes. The flag and not a second sequence because the ORDER is the part worth having one of
  (`fireStopping` before `rm` is pinned by `WorkspaceContainerStoppingRecorder`).
- **An agent's leftover work is LOGGED, never refused.** This is the one place this service
  knowingly discards uncommitted work: there is nothing left to push to, and an immortal workspace on
  a deleted branch is worse. The probe is the agents' cleanup check (`AgentWorktreeGuard`, qits-1263),
  and an agent it cannot check counts as holding work. It is deliberately **not** routed through `cleanupBranch`/`canCleanupBranch`/
  `sweepMergedBranches`: those decide whether a branch *may* be deleted and fail closed on a ref they
  cannot resolve, and here the deletion already happened.

**Every ref this service moves is moved by a push, and that is the point.** The bare origins used to
be on our own disk, on the volume the git host serves, so a branch could be created, merged or
deleted by writing the ref — which is exactly what this service did, and it is why **no branch
creation, no merge and no cleanup it ever performed produced a CI run**: a filesystem ref update
fires no `post-receive`. Pushing over HTTP through qits-githost makes receive-pack the sole writer
of every ref. The address is `qits.githost.url` behind the `GitHostAddress` port.

Three properties, each of which is why a step is where it is:

- **`git worktree add --detach` on the MIRROR is what makes "no partial state" true.** The merge and
  the commit happen against a `HEAD` that is not a branch, in a repository nobody serves, so a
  conflict or a crash leaves the target branch **byte-identical**. A failed run needs no unwind —
  only a worktree removal, which `MirrorWorktree` does on close. The orphaned commit is git's to
  collect.
- **`git merge --no-ff --no-commit` is what makes the landing one commit.** `MERGE_HEAD` stays set
  and the index stays staged; the single `git commit` that follows is a two-parent merge. No amend,
  no second commit. (It is also what let the release's bump write into the same index, back when
  there was one.)
- **The push is the compare-and-swap**, with no option and none needed: an ordinary push is
  fast-forward-only, which is receive-pack's property rather than an option's. A target that moved
  is `NOT_FAST_FORWARD` — nothing landed, try again. The repository lease turns the common case from
  "one fails" into "one waits".

**The 409s carry a `reason`, and it is additive.** The envelope is still `{"message": …}`; an
`IntegrateConflictException` adds `reason` ∈ `CONFLICT` / `MERGE_CONFLICT` / `NOT_FAST_FORWARD` /
`ALREADY_INTEGRATED` / `PUSH_REJECTED` / `RELEASE_REQUIRED`, plus `conflicts` (the conflicted paths)
for the two conflict modes. `WorkspacesExceptionMapper` is where that happens and it is the only type
it special-cases. `PUSH_REJECTED` is the git host's protection hook refusing: **that must surface as
a 4xx carrying the hook's own message, never a 500**, because the message is the only thing on screen
that says what to do instead — and it is **not retryable**, which is how the client treats it, so
never reuse the value for a race. `RELEASE_REQUIRED` is the wrong-door refusal and the only one where
nothing was attempted. The set also **shrinks when a flow leaves**: `VERSION_ALREADY_RELEASED` and
`HEAD_MOVED` went with the release door and nothing here can produce either.

The enum reaches `docs/openapi.yml` through `api/ApiError`, a schema-only record declared on the
`@APIResponse`s and returned by nothing — the mapper still builds the body, because the extra fields
are present only when they apply and a record would write them as explicit nulls.

**`branches/merge` 409s with `RELEASE_REQUIRED` when the target resolves to the default branch.** It
keeps every other target, answers a conflict rather than throwing, and needs no workspace.

One consequence, recorded because it is a real loss rather than an oversight: **a plain branch can no
longer be auto-cleaned up after integration.** A plain branch's cleanup parent is the main branch by
definition (`canCleanupBranch`), so it is eligible only once merged *into* that branch — and nothing
here merges into that branch.

**Three inherited sharp edges this flow had to fix rather than inherit**, and two of them were
platform-wide:

- **Stale worktrees were never pruned** anywhere in this service. A crashed merge left its admin
  registered and the *next* one failed with "already checked out" — a failure outliving the process
  that caused it. `RepoMirror.worktree` prunes before adding, and removes a surviving directory the
  prune cannot (prune drops the registration, not the files).
- **`.tmp-merge-<System.currentTimeMillis()>` collides** within a millisecond. The worktree is named
  after the **slugged source branch**, unique per repository by construction and the reason the flow
  is keyed by branch rather than by a workspace row.
- **`GitExecutor` had no timeout at all.** Every git call that talks to the git host — the mirror's
  clone and fetch, `ls-remote`, and every push — now carries one
  (`qits.workspace.git.network-timeout-ms`, which widened and replaced
  `qits.workspace.integrate.push-timeout-ms` when the push stopped being the only network call).
  The bound covers the whole call, not just `waitFor` — a transport that connects and then says
  nothing blocks in `readLine()`, so the drain runs on its own thread and `destroyForcibly` is what
  unblocks it. Local git **inside the mirror** keeps its unbounded wait, where a bound would only
  turn slow into broken. The machinery lives in `gitmirror`'s `GitCli`; `GitExecutor` delegates to
  it rather than carrying a second copy.

**`gitmirror` still carries more than the flow above uses** — `tag`, `--atomic`, `withOption` — and
that is deliberate: the module is the git substrate, its primitives are git's rather than a flow's,
and `RepoMirrorTest` proves them offline. Do not read an unused primitive there as a leftover of the
release door.

**`TestOrigin` sets `receive.advertisePushOptions`**, and it is load-bearing rather than tidy. JGit
advertises push options in production; a local `receive-pack` does **not** by default, and `git push
--push-option` fails outright against a server that did not advertise them. Nothing this service
pushes carries one today, and the line stays because the fixture must be able to refuse the exact
argv that ships rather than a laxer one. `FakeGitHostAddress` points the mirror at the local bare and
replaces the **transport only** — the clone, the fetch, the `ls-remote`, the push, the ref
negotiation and the fast-forward check are all real.

**`GitHostAddress` has two methods returning one string, and the split is why.** `fetchUrl` is asked
by every read; `pushUrl` is asked once, immediately before a push. `FakeGitHostAddress.beforeNextPush`
hangs its staged second writer on the second of those, so it fires at the one instant a race is about
rather than on the mirror's first fetch. A deployment returns the same value from both
(`ConfiguredGitHostAddress` literally does). Staged rather than raced, because a real race is
nondeterministic about which side loses.

## The causation stamp on every push

The git host publishes an SCM event per ref a push moves — `SCMPublishCommit`, `SCMPublishTag`,
`SCMDeleteBranch`, `SCMDeleteTag` — and it publishes them **under whatever `X-Qits-Causation-Id` the
push carried**, read off the receive-pack request. Every ref this service moves is moved by a push,
so this hop is where a chain would otherwise break: an ask → push → commit event → CI run is one
chain only because the producer says what it was doing.

`domain/…/control/PushCausation` is the port and `service/…/bus/EventstreamPushCausation` reads
`CausationScope` — the port-in-`domain`, implementation-in-`service` split the `SCMRelease`
announcer used to share, and the only one left: `domain` stays free of the bus's **seams**. `GitMirrorRegistry` injects it as
`Instance<T>` and hands `GitMirrors` a `Supplier<String>`; `RepoMirror.push(cwd, spec)` turns the
answer into `-c http.extraHeader=X-Qits-Causation-Id: <uuid>`.

**The word is SEAMS, not "the bus", and the narrowing was deliberate (2026-08-10).** The
eventstream jar also carries the platform's causation *persistence vocabulary* — `CausedRow`,
`CausationStamp`, `@Uncaused`, three jakarta-persistence-shaped types with no publish, no subscribe
and no wire in them — and `Workspace` and `WorkspaceEvent` implement it, so the jar sits in
`domain/`'s pom now. What the rule still forbids is control flow: no listener, no publisher, no
`EventFrame`, no `QitsEventBus` anywhere in `domain`, and the announcement ports stay ports —
`LifecycleAnnouncer` (qits-1236) takes a built `QitsEvent` record and is implemented in `service`. The
`PushCausation` port above is untouched by the narrowing — reading the ambient scope to build a
header is a bus seam, and it stays in `service`. What the dependency costs is honest and paid in
the suite: the jar's persistence unit boots in this module's tests too, so
`testdb/EmbeddedPgConfigSource` feeds it a database of its own and the test properties keep the bus
dark — the same consumer contract `service` has always honoured.

Four things are deliberate:

- **It is attached in `push(Path, PushSpec)` and nowhere else.** Both `push` overloads, both
  worktree pushes, `createBranch` and `deleteBranch` all funnel through it, so no call site has to
  remember — and there is no external remote in this service that could pick it up by accident.
- **The header name is a literal in `gitmirror`**, because that module has no Quarkus in it and
  stays that way. `EventstreamPushCausationTest` asserts it equals `CausationHeader.NAME`; nothing
  else connects the two strings.
- **A value that will not parse as a UUID is dropped rather than interpolated.** A cause is
  advisory and must never fail a push, and a newline in an HTTP header would be injection. The
  parse is the check and the sanitiser at once.
- **Absent is a supported configuration.** No implementation, no cause, no header — which is exactly
  how every push behaved before the git host published anything.

Nothing in the suites can assert the header *arriving*: the fixtures are local bares and
`http.extraHeader` is inert over a file transport. `CausedPushWiringTest` asserts the part that is
this repo's — that a push made inside a scope, through the injected registry, still lands — and
qits-githost owns the far end.

## The SCMRelease event, which is not published here any more

**qits-projects publishes it.** `SCMRelease {projectId, repository, repositoryName, branch,
version}` says source control has this release and nothing more — the statement that an artifact
exists is qits-ci's `SoftwareRelease`, a whole build later. This service published it from the
instant a release push was accepted until 2026-09-03; the publisher moved with the release door, and
`ReleaseAnnouncer`, `SCMReleaseAnnouncer`, the `workspaces-events` module that held the record and
`bus/EventWireReflection` all went with it (the last two are back since qits-1236, for the lifecycle
events, and hold no `SCMRelease`). **The wire name is the class name**
(`QitsEvent.signature()` returns the simple class name), so qits-projects' own identical record is
the same event on the wire; nothing keying on the signature noticed the move.

What the file `.config/qits/ci-event-release.yml` in this repository does is unchanged: it selects
`SCMRelease` for **this** repository and builds the released tag. The publisher is somebody else's
now, the consumer is still ours.

**What else of the bus is here**: the causation half (above) — `EventstreamPushCausation` reading
the ambient scope onto every push, and the eventstream jar's persistence trio on the entities; one
listener, `bus/AgentWaitListener` (qits-1153, "Declared waits"), and since epic qits-1681 a second,
`bus/DeskMentionListener` (durable, consumer id `qits-workspaces.desk-mentions`, on
`EntityCommented`: "Attention"), both rows of `wiring/EventstreamPactTest`; and since qits-1236 one publisher,
the lifecycle events ("The lifecycle events"). `qits.eventstream.enabled` stays off in
`%dev`/`%test`: a clone-alone suite has no qits-events to reach, and the tests assert the events at
the `LifecycleAnnouncer` port instead.

Two things the move left behind here, both worth not re-deriving:

- **`RepositoryLookup.RepositoryView` carries `name` and `projectId`** because `SCMRelease` needed a
  coordinate a committed CI selection could address — a row id is per-platform (a self-seeded
  repository's is a UUID) and `repository: { exact: … }` on an id matched nothing, silently. The
  fields stayed for the workspace daemon, which clones by the public `(project, name)` pair. Both
  are nullable.
- **A `@DefaultBean` on a wiring implementation is load-bearing** wherever the suite has a double:
  two unqualified beans of one type fail the build at `ArcProcessor#validate`, for every test at
  once. `HttpRepositoryLookup` carries it; `SCMReleaseAnnouncer` did.

## Authentication

Authentication happens at `qits-gateway`. This service resolves a principal from a trusted header
(`X-Qits-User`, read by `workspaces/security/ForwardAuthMechanism`) and authenticates nothing.

**`identity.isAnonymous()` is not a security state** — it means "no name for the audit row". A check
of the form `if (identity.isAnonymous()) deny` would look like a security control and be worth
nothing, because reaching this service at all already implies you are inside the trusted network.

There is no auth variant to select in this service. The shared `qits-auth-core` resolves both
`X-Qits-User` and `X-Qits-Roles`; human-facing REST boundaries use Jakarta
`@RolesAllowed("qits:admin")`. Machine-facing boundaries require an authenticated identity and
retain their narrower `MachineAuth` audience/scope checks.

**Every read also takes `qits:agent`; no write does** (phase 4 of epic qits-543, dossier page
"Plan (as of 2026-09-13)": agents keep every read and lose only writes) — with two stated
exceptions until qits-1481 (a workspace runner's health check, gone with the runner), and an agent's own declared waits
(qits-1153, below). It is stated on
each read METHOD — every `GET`, the three event streams — and never on a class, so a write added to
a class later does not inherit the agent role. A method-level list replaces the class's, so each one
repeats the class's roles beside `qits:agent`. `AgentReadAccessTest` has one test per class. The
raw Vert.x proxy routes carry no role list here and are not part of this rule.
**The daemon proxy is bound, not open to every agent** (qits-1386): `/workspaces/container/{id}/*`
opens a shell and writes files, so `ContainerProxyRoute` checks the caller itself.
`quarkus.http.auth.permission.container-proxy` keeps anonymous out (upgrades included; the path is
relative so it follows `quarkus.http.root-path`). `qits:system`, `qits:admin` and `qits:admin-agent`
reach any workspace; `qits:agent` only one whose `boundSubject` is its `sub`, or that holds a live
agent whose token subject it is; anything else is 403. `ContainerProxyAuthorizationTest` pins it.
**The one agent write door: declared waits** (qits-1153, W4). `qits:agent` and `qits:admin-agent` may
create, list and cancel waits on `/workspaces/api/agents/{agentId}/waits`, but only for the agent
their token belongs to: the principal must equal the agent row's `commissioned_token_subject`.
`qits:admin` and `qits:system` act on any agent. `qits:desk-admin` is admitted there too and bound
the same way (it is not unbound, so it changes nothing; qits-1622 has every door that admits
`qits:admin-agent` admit it). `AgentWaitAccessTest` pins it.
**The front desk's own waits** (qits-1618) are `/workspaces/api/desks/{projectId}/waits`
(`DeskWaitController`): `qits:admin` and `qits:system` act on any project; `qits:desk-admin` (the
desk's role, qits-1622) only where its token's `project` claim is the path's project
(`MachineIdentity.claimMatches`, `QitsClaims.PROJECT`, as `DeskBinding` reads it), else 403. Nothing
else is admitted — not `qits:agent`, `qits:admin-agent` or the delivery desk's plain `qits:desk` —
and no `context_kind` is read: the role is the whole test. `DeskWaitAccessTest` pins it.
**`qits:desk` holds the coordinator's writes, bound to its project** (qits-1493 for `POST
/workspaces/api/agent-dispatches/delivery`, qits-1596 for the rest). The delivery desk's token
(`qits:agent` + `qits:desk`, a `project` claim, no Git refs) is admitted beside `qits:admin-agent` on
every write of `WorkspaceController`, `AgentController`, `AgentDispatchController`,
`BranchResolutionController`, the prompt draft and attachment controllers, the history `PATCH` and
the capture. `api/DeskBinding` binds it: a caller holding `qits:desk` and none of
`qits:admin`/`qits:admin-agent`/`qits:system` acts only where the resource's project — a
repository's, a workspace row's repository's, an agent's repository's, a work item's ACTIVE agent's
(`AgentService.projectOfActiveAgent`) — is its token's `project` claim (`MachineIdentity.claimMatches`,
`QitsClaims.PROJECT`, next to `CredentialCommissioner.PROJECT_CLAIM` on the minting side); otherwise
403 and nothing happens. An unresolvable project (the editor row, a registry blink) is 403 for the
desk; a resource that does not exist is left to the door's own 404, and a work item with no ACTIVE
agent still answers `agentId: null`. `qits:desk` is never an unbound role. Refused outright, whatever
the project: an ADMIN agent (it would mint a `workspace-admin` credential, the coordinator's rights
with pushes), `BranchController` (merge and cleanup are pushes), a real `/gc/branches` sweep (branch
deletion is a push; a dry run is admitted), a workspace discard on a row that stands on a branch
(the discard deletes it), and `ContainerProxyRoute` (a shell beside the agents' push tokens; the desk
is judged as the plain `qits:agent` it also is). Its reads come with `qits:agent`. The actor of a
desk write is its token subject, the principal this service already uses. `DeskWriteAccessTest`
pins it.
**`qits:admin-agent` is admitted wherever `qits:admin` is** (qits-628 follow-up, owner's request
2026-10-07). It is the role qits-idp issues, beside `qits:agent`, to an ADMIN workspace's container
credential (context kind `workspace-admin`), whose agent holds the host's docker socket. It is named
explicitly right after `qits:admin` at every check — every `@RolesAllowed` list,
`BranchController.requireAdmin` —
and never implied by code, so a door that must stay human-only can drop it on its own. A new door
that admits `qits:admin` lists it too. `AdminAgentAccessTest` pins it, door by door, against
`qits:agent` alone.
**`X-Qits-*` is the gateway's reserved namespace, stripped from every inbound request
unconditionally**, so a client cannot forge one. Forward-auth itself leaves qits-auth-core with
qits-1338 (epic qits-543): `ForwardAuthTest` now proves the pair authenticates nothing, and it is
the one test that still sends it.

**No test uses forward-auth (epic qits-543, qits-1372).** The `%test` dev user goes with qits-1338,
and the suite already runs without it: the test config blanks it and renames the forward headers
(`%test.qits.auth.forward.*` in `service/src/test/resources/application.properties`, which go with
qits-1338), so a header-less request is anonymous. A test that needs a caller sends
`ContractBearers.caller(subject, roles...)` in `Authorization` — a plain principal holding exactly
those roles, answered by the test-only `contracts/SuiteCallerMechanism` (its scheme is not `Bearer`,
so it works beside the gate-on profiles' real bearers); a single-caller class may use
`@TestSecurity` instead. Contract recordings and pact verifications without a credential run as
`ContractBearers.consumerCaller()` (`dev`, `qits:admin` + `qits:system`, the old dev user), so no
golden master moves. The packaged story ITs send `MockIdp` bearers for a person as for a machine.

**Dev mode needs a bearer.** The `%dev` dev user goes with qits-1338, so a `quarkus:dev` request
without one is anonymous and every guarded door answers 401. Turn the tenant on against an idp
(`-Dqits.auth.machine.required=true -Dquarkus.oidc.auth-server-url=...`) and call it with a
person's token, for example `curl -H "Authorization: Bearer $(qits-token qits-platform)" ...`, or
through the `qits` CLI.

The daemon control socket is the exception that proves the rule. `/workspaces/daemon/{id}` is
token-free by necessity — its callers are daemons inside containers, holding no user token — and it
names its caller with a path parameter, so anything on `qits-net` can claim to be any workspace's
daemon (`migration-plan.md` §9 item 22). Edge auth neither touches nor fixes that.

## The workspace image, and who pulls it

`qits.workspace.image` is a **registry-qualified reference at a pinned calver**, and there is no
`defaultValue` behind it in code — a deployment that loses the key must fail at startup naming it
rather than launch something a host happens to have lying around. The properties file carries the
reasoning; here is what surrounds it.

**There is no hand-built image any more, and no recipe for one.** `qits/workspace:latest` was a
local tag on one machine: no version, no registry, no pipeline, and a platform unwrap swept it,
after which every workspace launch died with "no workspace-daemon dialed home". What publishes the
image is **qits-workspace-daemon's own release pipeline**, which builds two docker artifacts —
`qits/workspace-daemon`, the small one qits-deployments reads, and `qits/workspace`, the released
toolchain with the daemon copied in as its entrypoint. **This pin names the second.** Only that one
is startable as a workspace, and the difference is one hyphen.

**`.config/qits/ci-event-upstream-workspace-daemon.yml` is what moves the pin**, on
**`SoftwareRelease`** — the artifact-published event, not `SCMRelease`, which fires at tag time and
would pin a version whose 3.4 GB image is still uploading or never uploads at all. It selects on
`packageName` rather than on the repository, because `SoftwareRelease` carries a repository ROW ID
and this daemon's is a per-platform UUID; the file says so at length, along with why it probes the
registry's `manifests/<tag>` and never `tags/list`.

**qits-containers pulls it, not this service.** The pin travels in the ensure request's spec —
`containershost/WorkspaceContainers.ensureRequest` — under **`PullPolicy.MISSING`**, which is the
same inspect-then-pull rule the deleted `DockerExecutor.ensureImage` followed, enforced one hop out
where the daemon actually is. A present image is never re-checked against the registry: the
reference is a version, so what is local under that name *is* the release. Three things follow:

- **The bound is the client's, and it is not a key of this repo's.** `qits.workspace.image-pull-timeout-ms`
  is gone with `qits.workspace.container-runtime`; the ceiling is
  `qits.containers.client.ensure-timeout` (PT10M, shipped in the client jar and twenty times the
  other deadline for exactly this reason — the base alone is ~3.4 GB). Setting either deleted key
  sets a key nothing reads.
- **A wrong pin comes back as a refusal, and the launch fails naming it.** The orchestrator answers
  409 `IMAGE_MISSING` (`ContainersAnswer.imageMissing()`), which `WorkspaceContainers.holdThrough`
  deliberately does **not** hold through — only 401/403 and unreachable are about the moment, and no
  retry helps until something pushes the image. That failure is *expected*: the tag is written by a
  release train and the image is published by another repository's pipeline, so the two can
  disagree. What it must never do is hang or fall back to something stale.
- **`WorkspaceContainersTest` is what pins both halves** — the literal spec including
  `PullPolicy.MISSING`, and an `IMAGE_MISSING` refusal surfacing in the thrown message. It runs
  against a stub HTTP origin; no docker and no orchestrator involved.

**Measured 2026-08-10, and worth knowing before you debug a launch:** the platform registry holds no
tag under `qits/workspace`, none under `qits/workspace-daemon` and none under the toolchain base
`qits/workspace-base`. The shipped pin is therefore a **placeholder** naming nothing, and the first
real value will arrive through the train (or by hand at the first published calver). Until then a
workspace launch fails at the orchestrator's pull, which is the loud version of what used to be
silent.

## The web editor: removed (qits-1152)

The shared editor workspace — its door (`POST /workspaces/api/editor/ensure`), its proxy route on the
`editor.*` vhost, its keepalive and idle-stop switch, its `EditorState` frame and
`StreamTarget.EDITOR` tunnel target, its image pin (`qits-workspace-editor-image`) and the
`qits.editor.*` keys — went with epic qits-1152 (D11) and is rethought in epic qits-1150. `V20`
resolved its row; the `editor` column stays, unread.

## Agents and the workspaces they run in (epic qits-1152)

A **workspace** is a slot: one container under a WORKSPACE lease on an execution target (an admin one DIRECT on the platform host),
scoped to a project's wrapper, holding one long-lived clone. An **agent** is one work item's coding
agent and its worktree inside a workspace (`/workspace/agents/<agentId>/<wrapper name>` on the
daemon). A workspace hosts many agents, and each keeps its harness running while it is placed. The decisions are D1–D26 of the
superproject's `agent-workspace-decoupling-plan.md`; `AgentService` holds the semantics.

**The rows.** `agent_worktree` (`V21`, `AgentWorktree`, a `CausedRow`): work item, wrapper branch,
slot, `state` ACTIVE → OBSOLETE → REMOVED, `run_state` QUEUED → RUNNING ⇄ YIELDED (and STOPPED, a
person's stop: epic qits-1667, below), session, the turn still to be said (`pending_text`), the agent's own token and Git refs. `agent_branch` (`@Uncaused`, a
native upsert on the registry's thread) holds every (repository, branch) the daemon reported pushed:
what the agent's views list, never what a release's resolution looks up.
A unique index keeps one ACTIVE agent per work item. A workspace may hold several RUNNING agents:
`V24` dropped the one-RUNNING-per-workspace index (qits-1212). A slot is a
`workspace` row with **no branch**; the old work columns on `workspace` stay, unread by slots (D20).

**`slot` says whether an agent's workspace holds its lease** (qits-2573), on every `AgentDto`
(`/agent-dispatches/references` included), computed on read by `control/AgentSlots` from the same
one workspace read the phase uses: `HELD` for a DIRECT workspace or a TARGET one with `leaseId` and
`targetId` set and not QUEUED; `QUEUED` with no workspace yet (`runState` QUEUED) or in a workspace
whose `runtimeStatus` is QUEUED — the first agent of a new TARGET workspace is set RUNNING at once
while its lease still waits, so `runState` alone cannot tell; `NONE` otherwise (REMOVED, a FAILED or
resolved workspace, a TARGET row with no lease). A YIELDED agent in a held workspace reads `HELD`.
qits-projects' delivery desk counts `HELD` as running and `QUEUED` as waiting. Additive: a reader
that predates it falls back to `runState` and `workspaceRowId`.

**The doors write rows; one scheduler talks to the daemons.** Dispatch, delivery, entity, a person's
create and a release's resolution write the agent row and answer at once. `AgentService.reconcile`
makes every daemon call, one pass at a time, kicked after each door and every
`qits.workspace.agent.sweep-interval` (`wiring/AgentSweep`):

1. **Resume** — every YIELDED agent with something to hear is RUNNING again at once, even beside
   another RUNNING agent. A resume goes before a new agent (D17).
2. **Place** — a QUEUED agent goes to an empty workspace of its wrapper and posture, else to a new
   one while no TARGET workspace of this service waits QUEUED for a slot (an admin agent always gets
   a new DIRECT admin workspace, D10), else to a workspace whose agents have all yielded, else it
   waits. Never to a workspace where another live agent (ACTIVE or OBSOLETE) of the repository holds
   its wrapper branch: git checks a branch out in one worktree at a time (qits-1217).
3. **Yield** — a RUNNING agent waiting for input longer than `qits.workspace.agent.yield-after` (30 s)
   yields when another agent wants its slot (D14, D16). A yield frees the slot and nothing else: no
   daemon call, the harness keeps running, and its terminal, turns and entity updates keep working
   (qits-1212). The write is the yield: a candidate that is no longer RUNNING when its row is read
   again yields nothing, so nothing is logged and nobody is placed on its account. A yielded agent
   that works again (`awaitingInput: false`, say a person typed in its terminal) is RUNNING again.
   The wait is counted from the later of `waiting_since` and `last_activity_at` (qits-1511), so a
   turn just typed — which leaves `waiting_since` until its BUSY frame — is not yielded from under
   it; an agent on a declared wait yields at once only while no frame or turn came since it stopped.
4. **Nudge** (qits-1460, `nudgeIdle`) — nothing else wakes a dispatched agent that ends its turn
   without declaring a wait or a block: it used to sit idle, its item showing "waiting for you",
   until a person noticed (qits-1149, qits-1163 and qits-1383 sat ~8 h on 2026-10-19). An agent is
   nudged when it is ACTIVE, RUNNING or YIELDED with no start refused, on a work item that is not
   VERIFIED, DONE or DROPPED and not between phases — REFINED, READY_FOR_DEV or IMPLEMENTED
   (`BETWEEN_PHASES`, case-insensitive): there the phase is finished and the next turn is the
   platform's own dispatch (a person approves REFINED→READY_FOR_DEV, the platform starts implement
   and verify), so "carry on with the phase" would push it into work nobody started — with no pending text, no OPEN wait and no explicit block
   (`entity_blocked` with `block_source` `EXPLICIT` or `BOTH`, or no source at all; the derived
   `AGENT_WAITING` block alone is the stall itself and does not exempt it) — **except a block the
   agent set itself** (qits-1511): `EXPLICIT` or `BOTH`, with `block_author` equal to its own
   `commissioned_token_subject` — `BOTH` is the normal state of exactly the agent this nudge is for,
   since the derived `AGENT_WAITING` block joins an idle self-blocked agent's explicit one within
   qits-projects' debounce. That agent is nudged like an unblocked one, same clock, limit and
   spacing, with a text of its own ("You blocked <workId> yourself and have no open wait. If what you
   wait on is a release request, a CI run or a work item, declare it with `qits wait …` …; if only a
   person can move it, leave the block …") and `reason` `SELF_BLOCKED`; a block with no source, or
   one set by anybody else, still exempts it — and has been quiet for
   `qits.workspace.agent.nudge-after` (20 min; zero or negative switches it off) counted from the
   later of `waiting_since` and `last_activity_at`. `waiting_since` is the clock because hooks fire
   only at turn boundaries — a 40-minute build sends no frame, so `last_activity_at` alone would
   nudge busy agents — and qits-workspace-daemon's background-work grace is what keeps it honest
   for a Stop that still lists a subagent, a monitor or a session cron. The nudge is the wake path:
   re-checked on the locked row, written to `pending_text` ("You ended your turn with no open wait
   and no block on <workId>. Carry on…; or … `qits wait …` …; or … `work_block` …"), `nudged_at`
   and `nudge_count` stamped (`V28`), `AgentNudged` announced, the pass kicked; a YIELDED agent is
   resumed for it. **At most `qits.workspace.agent.nudge-limit` (3) nudges in a row, each waiting
   twice as long as the one before** (qits-1511): the k-th needs `nudge-after × 2^(k-1)` of quiet on
   the same clock — 20, 40 and 80 minutes by default. Every frame, the nudge's own delivery
   included, moves `last_activity_at`, so the guard is the counter, not activity since the nudge. `nudge_count` goes back to 0 where a turn that is not a nudge is
   written — the dispatch instruction, a delivery (`appendTurn`), a wait's wake — and when a wait is
   declared, never in `drive`. An agent that answers its nudge with nothing stays idle for a person.
   Every agent has a work item (D24), so a person-created agent is nudged like a dispatched one; a
   turn a person types in its terminal does not reset the count. The domain suite pins `nudge-after`
   at a year, because its fixtures backdate `waiting_since`, and drives `nudgeIdle(after, limit)`.

   **Stale idle** (qits-1511, `repairStaleIdle`, run just before the yield): the yield and the nudge
   both need `waiting_since`, and a qits-workspace-daemon from before qits-1511 could swallow a
   turn's Stop — a running workspace keeps the daemon it booted with — leaving an agent idle with no
   `waiting_since` for good (qits-950's agent sat 11 h so on 2026-10-22). So a placed ACTIVE agent
   (RUNNING or YIELDED, no start refused) with no `waiting_since` and no pending text, which its
   daemon reads IDLE or WAITING (never BUSY; no reading or ENDED is left alone) and which sent no
   frame for `qits.workspace.agent.stale-idle-after` (65 min, just past the daemon's 60 min
   background-work grace; zero or negative switches it off), gets `waiting_since = last_activity_at`
   on the locked row, relayed to qits-projects as a waiting flip with cause `StaleIdle` at that
   time. Its quiet clock is then already past `nudge-after`, so it is nudged in the same pass. The
   domain suite pins the key at a year and drives `repairStaleIdle(after)`.
5. **Drive** — a RUNNING agent whose daemon answers is started with `POST agent-worktrees` (its
   instruction, session, entity facts and credential; `mode: INTERACTIVE`, the harness's TUI in a
   terminal), and its pending turn is said at a turn boundary (`/turn`; BUSY waits up to the launch
   window). The daemon holds a turn until the harness has started and types it on one line. The daemon keeps the agent credential in
   memory only, so every placed agent is started again after its daemon connects
   (`onDaemonConnection`) or this service restarts — a YIELDED one included, since it keeps its
   harness (qits-1212). A YIELDED agent is only started: no instruction, its pending turn left on
   the row and its run state YIELDED, for the resume to make it RUNNING and the drive to say the
   turn. The daemon's start is idempotent — a harness that still runs is answered as started and
   left alone — so a start after a lost `started` map never gives an agent a second harness.
   A refused start (409) is stored on the row once per distinct detail (`start_refusal`,
   `start_refused_at`, `AgentDto.startRefusal`/`startRefusedAt`) and tried again every pass; the
   next accepted start clears it (qits-1217). A RUNNING agent whose workspace is FAILED (it never
   came up: `TargetLeaseStates.awaitDaemon`, or a FAILED lease) is queued for another workspace —
   whether or not its daemon is live, since one can connect and never answer (qits-1750) — the reason stored as its start refusal; `WorkspaceUnqueued` kicks the pass that does
   it, and a FAILED workspace is never offered as a slot. Only an agent that never started there:
   `started_workspace_id` (`V26`) records where a start was last accepted, which is where the
   worktree lives, and an agent whose worktree is in the FAILED volume stays placed and, with no
   daemon, waits for that workspace, the reason stored once. A row from before `V26` (null) with a command id counts
   as started where it is placed. A second failure in a row holds the agent
   back from placement 1 min, doubling to 30 min, until an accepted start (qits-1233).
6. **Obsolete** (qits-1276, qits-1605) — an ACTIVE agent becomes OBSOLETE once its item is closed
   and its wrapper branch's work has been released: DROPPED at once (`obsoleteDropped`; a dropped
   item's branch is never released), VERIFIED or DONE once a release consumed its wrapper branch
   (`branch_consumed_at`, `V31`) or the branch is gone from the git host or merged into the
   repository's default branch (`obsoleteReleasedClosed`), in whichever order the two happen. The
   git question (`ls-remote` for the tip, then a forced mirror fetch and `merge-base --is-ancestor`
   against the default branch, `WorkspaceService.branchHoldsNothingBeyond`) is asked of VERIFIED or
   DONE agents with no consumed mark only, at most once per agent per
   `qits.workspace.agent.closed-branch-check-every` (5 min), outside any transaction, and fails
   closed: any error leaves the agent ACTIVE. It exists because a closed item's branch can miss its
   release: qits-1596's wrapper branch was re-created at main for a release request that had
   already folded, no release ever called the resolution door for it, and its agent sat ACTIVE for
   2.5 h. A VERIFIED item whose branch is still ahead of main keeps its agent until its release. A release alone never ends an
   agent: the wrapper can release before the item's other repositories and before VERIFIED, and an
   agent made OBSOLETE then had its waits cancelled with no wake, new ones refused
   `AGENT_NOT_ACTIVE`, and no nudge, wake or stale-idle repair. The `AgentObsolete` of a release
   that came first carries that release's version and commit, stored when it consumed the branch;
   one for a branch gone or merged carries neither.
   A dispatch on the same wrapper branch clears the mark: the agent may have work that release
   does not hold, and the next release records it again.

   **Clean up** (D4, D5, D7) — an OBSOLETE agent whose item is VERIFIED (the status the entity door
   stores) and that has been idle for `qits.workspace.agent.cleanup-idle` (30 s) is checked
   (`cleanup-check`): clean → `DELETE agent-worktrees/{id}`, token deleted, REMOVED; leftover work →
   the D7 prompt is its next turn, never a deletion. It is prompted again only after it has worked.
   Work on the git host that is not on the default branch yet (`inRelease`: a release that has not
   finalized, or one superseded by a request that has not) is neither removed nor prompted; the
   sweep waits until the release reaches the default branch (qits-1688). A dropped item does not
   wait: its work never gets there.
   A check that says `busy` (background work in the harness after its main turn ended) is neither
   removed nor prompted, nor is a removal the daemon refuses as busy; a check answered 404 is an
   agent the daemon no longer knows, and the row is REMOVED. Every pass that leaves an agent alone
   logs why, once per agent and reason (qits-1233).
7. **Remove empty workspaces** (D2) — a slot whose agents are all REMOVED is discarded: container,
   volume and daemon credential.

Every pending thing is a row, so a restart loses nothing. What is in memory — which agents this
process started on the current daemon connection, the per-agent activity — is rebuilt by the next
pass and the next frames: every placed agent, RUNNING or YIELDED, is started again (qits-1212).

**STOPPED: a person stopped it** (epic qits-1667, `V35`). No step above ever places, resumes,
nudges, repairs or drives a STOPPED agent, and it holds no slot: a workspace whose agents are all
YIELDED with nothing to say, or STOPPED, takes a queued agent. A wait that fires for it is closed and
its wake appended to `pending_text` as for any agent — heard once it is restarted, prompted or its
item dispatched again (qits-1973), not before; so is a turn the machine delivery door relays
(qits-1970). The resume takes each YIELDED
candidate's row with a pessimistic lock and reads it again before writing RUNNING, so a stop
committed after its read is not undone. It keeps its `workspace_id` when it had one; one stopped while still QUEUED has none (`V35`
rewrote `ck_agent_worktree_placed` to admit that). Its attention is never `IDLE_NO_WAIT` (rule 4
holds for RUNNING only). The old instance draining during a rolling deploy cannot read a STOPPED row
(its enum lacks the word); a stop in that minute fails there and is the same click again.

**The doors** (machine doors `{qits:admin, qits:admin-agent, qits:system}`, reads add `qits:agent`):

- `POST /workspaces/api/agent-dispatches` `{repositoryId, wrapperBranch, workId, entityId,
  entityTitle, entityStatus, entityBlocked, ticketId?, epicId?, harness?, instruction}` →
  `{agent, fresh, agentLaunch: SCHEDULED|SKIPPED_RUNNING|QUEUED, agentIdentity}`. Idempotent per
  `workId`: the ACTIVE agent is the answer (`fresh:false`). With none, the item's newest OBSOLETE
  agent on the same wrapper branch is made ACTIVE again (its obsolete, cleanup and consumed marks
  cleared) and is the answer, told the instruction whatever its run state (qits-1217): a closed
  item can be reopened, and a second agent on that branch would collide with the first's worktree.
  An ACTIVE agent found on the same wrapper branch has its consumed mark cleared (qits-1605). A
  STOPPED agent found, revived or not, is started again (qits-1973): a dispatch is a deliberate press
  by a person or the delivery desk, so it acts as a prompt or a restart does, not as the machine
  delivery door — the instruction is appended after whatever turns waited on the row (it used to be
  set only when nothing waited, and lost), the row becomes YIELDED (QUEUED with no workspace, offered
  a slot at once as a fresh agent is), the audit line reads `dispatched by the dispatch door`, and
  the answer is SCHEDULED (QUEUED while no slot is free); the next resume makes it RUNNING with
  `AgentResumed(TURN_PENDING)`. Before, it was answered SCHEDULED and left STOPPED, and nothing ran.
  An OBSOLETE agent on another wrapper branch gets a new agent beside it. `admin: true` is refused (400): an admin
  agent holds the host's docker socket, so only the person door below makes one, never a door
  `qits:system` may press.
- `GET …/agent-dispatches/references?workId=…` (repeating; `ticketId`/`epicId` read as work ids) →
  `entries[].agent`.
- `POST …/delivery` `{workId, text, compactFirst}` → `{agentId, delivered, launched, resumed,
  detail}`; `agentId: null` is "nobody works on it", never a 404, and nothing is created.
- `POST …/entity` `{workId, title, status, blocked, blockSource?, blockedBy?}` and `…/blocked`
  `{workId, blocked, blockSource?, blockedBy?}` → `{agentId, applied}`. `blockedBy` (qits-1511) is
  the subject that set an `EXPLICIT` or `BOTH` block, as qits-projects names it; stored as
  `block_author`, rewritten on every mark.
- `POST /workspaces/api/branches/resolution?repositoryId=` → `{resolved, agentIds}`: every ACTIVE
  agent whose wrapper branch it is records the release (`V31`); one whose item is already closed
  becomes OBSOLETE and is named in `agentIds`, one whose item is open stays ACTIVE until it closes
  (qits-1605). `resolved` is true whenever an ACTIVE agent owned the branch. A branch an agent
  merely pushed marks nobody. An old-model workspace on the branch resolves as before when no agent
  owned it.
- `GET /workspaces/api/agents?workId=&workspaceId=&state=&projectId=`, `GET /workspaces/api/agents/{id}`
  (every `AgentDto`, here and on the other doors, carries `waits` — its OPEN waits as the wait doors'
  `WaitView`, oldest first, read for the whole listing in one query — `attention`
  (`{code, reason, since, waitId}` or null), `blockedAt` and `deskAskedAt`; epic qits-1681).
  `projectId` keeps the agents whose repository is that project's, each distinct repository's
  project looked up once and remembered (`AgentWaits.projectOf`); it combines with the others;
  person doors `{qits:admin, qits:admin-agent}`: `POST /workspaces/api/agents` (an agent for an
  existing work item, D24; `wrapperBranch` defaults to `ticket|epic/<entityId>`) and `POST
  /workspaces/api/agents/{id}/discard` (`409 AGENT_BUSY` for a still-working harness, or
  `AGENT_HAS_LEFTOVER_WORK`, unless `force`; qits-1238).
- The prompt draft and its images are the agent's: `/workspaces/api/agents/{id}/prompt-draft` and
  `/prompt-attachments` (`V22` re-keyed the tables; composition state was dropped, not migrated).
- **An agent's controls** (epic qits-1667; `AgentController`, `AgentService.deliver(UUID, …)`,
  `stop`, `restart`, `yieldSlot`, `interrupt`), `{qits:admin, qits:admin-agent, qits:system,
  qits:desk-admin, qits:desk}` with the desk bound by `DeskBinding.requireAgent`:
  `POST …/agents/{id}/prompt` `{text, compactFirst?}` → the delivery's answer — the work-item form
  (`agent-dispatches/delivery`) resolves `findLiveByWorkId` and calls the UUID form; a REMOVED agent
  is `409 AGENT_REMOVED`; a STOPPED one is handed back as YIELDED (QUEUED with no workspace), detail
  "The agent was stopped; it starts again with this turn." — but only on this door, a person's
  (`by` set): the work-item form is the machine door qits-projects relays every comment, phase
  advance and hand-on through, so there a STOPPED agent stays STOPPED, the turn is appended to
  `pending_text` and nothing is brought up, answered `delivered` and neither `launched` nor
  `resumed` (qits-1970; a desk's "stopped it because…" comment used to restart what it had just
  stopped). `POST …/stop` → `AgentDto`: the row is
  written STOPPED **first**, so no pass drives what is being stopped, then a placed RUNNING or
  YIELDED agent's harness is stopped with the daemon's `POST agent-worktrees/{id}/yield`
  (`AgentDaemon.yield`) — YIELDED too, because a yielded harness keeps running since qits-1212; no
  daemon answering is a WARN and still STOPPED; QUEUED gives up its place with no daemon call;
  STOPPED again is a no-op. A stop that is not a no-op announces `AgentStopped` after the daemon's
  yield. A stop that lands while a start waits on the daemon wins (qits-1970): the start re-reads
  the row under its lock once the daemon answered, and a STOPPED or REMOVED row is neither recorded
  started nor announced `AgentStarted` — the harness just launched is yielded again on that
  workspace's daemon. A STOPPED agent starts again only from a person's prompt, a restart or a
  dispatch of its item (qits-1973). `POST …/restart` → `AgentDto`: RUNNING is the daemon's yield, then the
  next pass's start resumes `session_id` (no daemon is `503 AGENT_DAEMON_UNREACHABLE`); STOPPED or
  YIELDED become YIELDED (QUEUED with no workspace) and go through the resume path; QUEUED is `409
  AGENT_NOT_STARTED`. `POST …/yield` → `AgentDto`: the scheduler's own `writeYield` and
  `AgentYielded` — no daemon call, the harness keeps running, the slot is free at once; anything but
  RUNNING is `409 AGENT_NOT_RUNNING`. `qits:agent` is admitted here for its **own** agent only
  (`AgentService.requireOwnAgent`: the token's subject, `DaemonAgentBindingCheck.subjectOf`, equals
  `commissioned_token_subject`). `POST …/interrupt` → `{agentId, interrupted, detail}`: only a
  RUNNING agent with a `command_id` (else `409 AGENT_NOT_RUNNING`), through the daemon's `POST
  agent-worktrees/{id}/interrupt` (`AgentDaemon.interrupt`): its 409 sentence is answered as `409
  AGENT_NOT_INTERRUPTIBLE`, a 404 "No such endpoint" (a daemon older than the route) as the same 409
  saying to recreate the container, no daemon as 503; it never changes the run state. Unlike every
  other door here, stop, restart and interrupt call a daemon on the request thread — a person waits
  for the answer. Each write logs `Agent <id> <verb> by <principal> (workspace <row>, runState <before>
  -> <after>)` at INFO.
- **What anyone may read of an agent** (epic qits-1667), the roles above plus `qits:agent`, the desk
  unbound (it reads everything): `GET …/agents/{id}/sessions` and `…/sessions/{sessionId}/transcript`
  (`WorkspaceHistoryService.agentSessionsOf`/`agentTranscriptOf` over
  `ArchivedAgentTranscripts.sessionsFor(AgentWorktree)`: what the agent's daemon shipped — see
  "Agent transcripts" below — so a REMOVED agent answers too and another agent's session is a 404), and `GET …/agents/{id}/active-process` (its workspace's, as
  `WorkspaceController.activeProcess`; null with no workspace). An agent reads every other agent's
  transcripts, read-only (the owner's ruling on qits-1575). `AgentControlAccessTest` pins role ×
  door, own agent and another's.
- `/work/workspaces` and `/work/{ref}/workspaces` keep their shape (the landing app's pact): one entry
  per placed agent, its slot's row id and label, the wrapper branch as `branch`, ACTIVE/INTEGRATED
  (obsolete)/ABANDONED; old-model rows follow.

**The agent credential** (D3, D18): a token of the workspace kind (`workspace-admin` for an admin
agent), context id `agent-<id>`, scoped to the project, with Git refs `[refs/heads/<wrapperBranch>,
refs/heads/<wrapperBranch>-*]` (a trailing `*` is a prefix glob, `GitRefs`). Its claims state
`agent` = the agent id beside `project` (qits-1213); no other workspace credential states it. Minted only where there is
an edge plane, stored on the row, handed to the daemon as the harness `env` (`QITS_TOKEN`,
`QITS_TOKEN_SUBJECT`) and nowhere else, deleted when the agent is REMOVED. `CommissionReconciler`
counts it claimed while the agent is not REMOVED. The slot keeps its own token for the daemon, with
`gitRefs []`: every push is an agent's.

**What the daemon reports** (protocol capability 10): `AgentActivity.agentId` — the activity time,
session id and waiting flip are stored on the agent, and a flip is relayed to qits-projects
(`AgentWaitingReporter`, per agent now); `AgentBranchPushed {agentId, repository name, branch, sha}` —
the name is mapped to a repository id through the agent's project and upserted into `agent_branch`.

**Agent transcripts** (qits-1752; `transcripthost/`, `daemonhost/TranscriptIngest`). A TARGET
workspace's harness writes its JSONL to the execution target's `/claude-home`, which this service
cannot mount, so the session doors answered empty for every TARGET agent. A daemon at capability 13
ships its own agents' files as `TranscriptChunk {agentId?, commandId, sessionId, file, offset,
data}`:

- **Ingest.** `WorkspaceDaemonRegistry` hands each chunk to `TranscriptIngest` on a single thread of
  its own (`daemon-transcript-ingest`, apart from `sinkDispatch`: a reconnecting daemon re-ships whole
  files, and order is the append rule). The agent is the frame's `agentId`, else the agent whose
  `command_id` it names; it is accepted only when that agent's `workspace_id` or
  `started_workspace_id` is the socket's workspace row, else dropped and logged (WARN for a named
  agent, DEBUG for no agent: the sign-in terminal) and never written.
- **The store** (`TranscriptStore`, framework-free; `ShippedClaudeTranscripts` the bean) is
  `qits.workspace.transcript-store-root` (`${qits.workspaces.data-dir}/transcripts`, on `/data`):
  `<root>/<agentId>/<sessionId>.jsonl` and `<root>/<agentId>/<sessionId>/subagents/agent-<id>.jsonl`.
  A chunk is appended only when its `offset` (UTF-8 bytes) equals the size held, per file under a
  striped lock; anything else is answered with `TranscriptResync {sessionId, file, size}` on the same
  socket, and the held size never goes down. A chunk need not end in a newline (one long line is
  split across chunks). The agent segment is a UUID and the session id and file are checked against
  the protocol's `TranscriptFiles` again before they become a path. Nothing prunes the store yet.
- **The read.** `AgentTranscripts` is the one `ArchivedAgentTranscripts`, and the store is its only
  source (qits-368): per agent, what its daemon shipped; a slot's history iterates its agents; an
  old-model branch workspace answers no sessions, and any session id asked of it is a 404. The
  shared harness volume is not mounted here any more — the fallback that read it
  (`/claude-home`, attributed by branch and time window) served nothing live and was removed. The
  store is read by `ClaudeTranscriptArchive.ofDirectory` — every session in the agent's directory
  belonging — and a requested id is resolved against the listing, never joined onto a path. The daemon
  ships no `agent-<id>.meta.json`, so a shipped sidechain's marker carries no `agentType`,
  `description` or `toolUseId`.
- **The usage** (qits-2675, epic qits-2521; `transcripthost/TranscriptUsage`,
  `TranscriptUsageRecorder`, `TranscriptUsageBackfill`). After a chunk is appended, the complete
  lines it newly appended (`TranscriptStore.completeLines`: a line split across chunks is read whole
  by the chunk that ends it; a refused chunk reads nothing) are read by `TranscriptUsage.of`: a
  `"type":"assistant"` line with a `message.usage` object, `message.id`, `message.model` and the four
  token counts (`input_tokens`, `output_tokens`, `cache_creation_input_tokens`,
  `cache_read_input_tokens`; missing is 0), a line that does not parse skipped at DEBUG. Every line
  of one message carries the same id and usage, so a message counts once per session: its first line
  wins in the chunk, and it is claimed in `transcript_usage_message` (`V43`) before it is counted.
  Each `(sessionId, model)` with a newly counted message is announced as one `AgentUsageRecorded`
  after the claims committed, ids from the agent row, `projectId` from its repository. Main file and
  sidechains alike. A failure to count is a WARN and never costs the append. **The backfill**: at
  every boot, on a thread of its own (readiness never waits for it), every session held for the
  agents created at or after `qits.workspace.usage.backfill-since` (`2026-11-25T00:00:00Z`) is read
  the same way, one call per session; the claims make it idempotent, and it logs what it published.
  `qits.workspace.usage.backfill.enabled` is off in `%test`.

**Declared waits** (qits-1153, W1–W8; `AgentWaits`, `AgentWaitController`, `bus/AgentWaitListener`).
An agent says which event it waits on (`agent_wait`: label, qits-eventstream `EventSelection` JSON,
event name, expiry) and gets a turn when it happens — or when it never can (BROKEN), or when the
wait times out. **Every wait ends** (qits-1961): one that asks for no timeout expires after the
platform's ceiling, `AgentWaits.DEFAULT_TIMEOUT` (8 h, which clears every machine wait measured),
and none may ask for more than `MAX_TIMEOUT` (24 h; a 400 names the cap). `expires_at` is never null
on a wait declared since; `expiry_is_ceiling` says the expiry is the ceiling:

- **Matching.** `AgentWaitListener` is this service's wait listener: durable, consumer id
  `qits-workspaces.agent-waits` (never change it), signatures `*`. `selects` looks the event name up
  in an in-memory set of the OPEN waits' names (read from the database on first use, refreshed on
  every create, close and scheduler pass). `onFrame` evaluates the OPEN waits of that name with
  `EventSelectionEvaluator`; a match is closed MATCHED and its wake written to the agent's
  `pending_text` in one transaction on this service's datasource, before the claim commits. A throw
  leaves the event owed; a repeat finds the wait closed. With the bus dark (`%dev`, `%test`), tests
  call the listener directly.
- **The wake** is the qits-1152 turn path: a running agent hears it once it is not BUSY, or after
  the launch window regardless; a yielded one resumes for it (resume goes first, D17). The platform
  writes every sentence: label, event name, `occurredAt`, event id, and a `qits events query` line
  that reads the whole event.
  **The payload is never inlined**: it carries text other people wrote, and a turn reads as
  instructions. Only the values at the selection's own paths are shown (JSON-quoted, at most 80
  characters and 3 per path) inside a block marked as event-log data, not instructions.
- **The sweep** (first step of every scheduler pass): an OPEN wait past `expires_at` is TIMED_OUT and
  wakes its agent — the turn says when that was the platform's ceiling rather than a timeout it
  asked for, and that a wait on a person may ask for up to 24 h; an OPEN wait of an agent that is
  no longer ACTIVE is CANCELLED, with no wake.
- **Waiting on** (W5). Declaring a wait does not yield the agent. While it has an OPEN wait, the
  waiting relay says `cause: "Wait"` and `waitingOn: <labels>` (`AgentWaitingReporter`), and an agent
  waiting for input on a wait gives up its slot at once when another agent wants it (no
  `yield-after`); its harness keeps running.
  A match, a break or a timeout relays `waiting: false` (`WaitMatched`, `WaitBroken`, `WaitTimedOut`).
  **Every relay names the OPEN waits, busy or idle** (qits-1460): `waitingOn` is the labels of the
  waits still open whatever `waiting` says — after a match or timeout, the waits that stayed open,
  read after the close committed — so an item whose agent is working still shows what it waits on.
  A declare and a cancel always relay, with `waiting` = whether the agent waits for input and cause
  `Wait` while a label remains, else `WaitCancelled`; a wait is normally declared mid-turn, which
  used to relay nothing at all. A busy relay keeps its own cause (`AgentDispatched`,
  the hook); qits-projects stores the label regardless and the cause only while
  waiting. The one relay that names no label is a removal's (`AgentRemoved`): its OPEN waits are
  cancelled by the next sweep, which relays nothing, so the label would outlive the agent.
  `AgentDto.waitingOn` shows the labels,
  `AgentDto.waitingOnSince` when the oldest of them was declared (qits-1229; not `waitingSince`,
  the hook's clock). A wait opening or closing fires `AGENTS` on the agent's workspace channel after
  it commits; an agent with no workspace fires nothing.
- **The subject** (epic qits-1681, `V33`, `WaitSubjects`). An agent's wait records what it waits
  on, parsed from its selection at declaration: `subject_kind` (`RELEASE_REQUEST` from
  `ReleaseRequestStateChanged` naming `releaseRequestQualifiedId` or `releaseRequestId`; `CI_RUN` from
  `BuildStatusChanged`, `BuildSuccessful` or `BuildFailed` naming `runId`; `WORK_ITEM` from
  `EntityTransitioned` naming `entities[].entityId`; `COMMENTS` from `EntityCommented` naming
  `entityId`; `BRANCH` from `BranchDeliveryChanged` naming `branch`, its target states the union of
  `step` and `everywhere`'s exact values; else `OTHER`), `subject_ref` (the value, as written, and
  only when every group names the same one with `exact`) and `target_states` (the state values the
  groups wait for, a JSON array). Before matching, every event of the wait's name that names its
  subject writes `subject_state` and `subject_state_at`, and a change is announced as
  `AgentWaitChanged`; the selection and the matching are untouched. A `BRANCH` wait's state is
  read at the path it targets (qits-1736): a selection with any `exact` `everywhere` group records
  the event's `everywhere` (the branch's least advanced step across the project; none when it is
  null), never one repository's `step` — so its early `step` groups (FAILED, CONFLICTED, WITHDRAWN)
  still fire it but never show as its state; otherwise it records `step`, and when every group names
  the same `repository` with `exact` (`--repository`), only that repository's events say it. A desk's wait records its kind,
  ref and target states too since qits-1668, and is looked up below, but no event writes its state
  and nothing about it is announced but its `DeskWaitClosed`. `qits wait branch <branch> [--repository <r>] --until joined|released|live|failed` is the
  CLI's BRANCH preset, built the same way the release request and run presets are.
  **The subject is looked up once the wait is committed** (`WaitSubjectResolver`, a port; absent,
  nothing is): outside the create's transaction, `wiring/HttpWaitSubjectResolver` asks qits-projects
  for a release request (`getProjectReleaseRequest`, under the agent's project) or a work item
  (`getWork`, for `WORK_ITEM` and `COMMENTS`), and qits-ci for a run (`getRun`, `wiring/CiRuns`).
  A desk's request is read under the desk's own project (qits-1668).
  **Since qits-1961 a branch is looked up too**: `getBranchDeliveries` (`wiring/ProjectsBranchDeliveries`,
  `?branch=&project=`, under the agent's or the desk's project; no `repository`, the wait picks its
  row out of the whole answer). Its state is read as the wait reads its events
  (`WaitSubjects.branchReading`): `everywhere` for a wait targeting it, the row of the wait's
  `repository` when it names one, else the newest row in a target state or the newest at all. A
  branch the ledger never followed is no failure: 200, no rows. A request's answer now carries
  `detail`, which a broken wait quotes.
  It writes `subject_id`, `subject_qualified_id`, `subject_state` (a request's `state`, an item's
  `status`, a run's `status`; comments have none) since `subject_state_at` (`updatedAt`; a run's
  `finishedAt ?: startedAt ?: createdAt`), a run's `subject_expected_by`, `subject_resolved_at` and
  no `subject_error`, and a state it moved is announced as `AgentWaitChanged`. A lookup older than
  the state an event recorded (its `stateAt` before `subject_state_at`) leaves that state. A failure
  — no such subject (404), another status, no answer within the client's timeouts, no project for
  a request — writes one sentence to `subject_error` and fails neither the create, a match nor the
  pass. **A looked-up target state closes the wait** (qits-1668): when the state a lookup wrote is
  one of the wait's `target_states`, the wait is closed MATCHED in that write's transaction, on the
  locked OPEN row exactly as an event's match closes it (so whichever comes second finds it closed),
  with no `matched_event_id`, `AgentWaitClosed` MATCHED, the wake, the relay (`WaitMatched`) and a
  kick — a desk's through `DeskWaitClosed`. It is what fires a wait whose subject got there before
  the look-back reaches. The wake is the platform's own sentence: `Your wait "<label>" matched when
  its subject was looked up: run 9677c59a is already SUCCESS since 10:42 UTC, as looked up. …` (the
  subject named as Attention names it; no "since" when the provider gave no time). Comments
  and a lookup with no state match nothing. A declaration its lookup matched answers MATCHED and
  skips its look-back.
  **A lookup that did not match may break the wait** (qits-1961, `control/WaitBreaks`, pure, beside
  `WaitSubjects.isFinal`): the subject is final for its kind and not a target (a request FINALIZED,
  WITHDRAWN or OBSOLETE; a run not QUEUED or RUNNING; an item DONE or DROPPED; a branch LIVE or
  WITHDRAWN); stuck and not a target for `STUCK_AFTER` (30 min: a request REJECTED or CONFLICTED, a
  branch step FAILED or CONFLICTED — a REJECTED request reopens on a push, qits-1731); the provider
  answered 404 (`WaitSubjectResolver.NotFound`; a 5xx or no answer is only retried); or a branch
  with no row (none in the wait's repository) 30 min after the declaration — a maintenance branch
  the ledger does not follow (qits-1952). A branch is judged on the wait's repository's row; an
  `everywhere` wait on `everywhere`, and on any row stuck for the grace (the least advanced step
  cannot pass it); a wait naming neither only when every row ended or is stuck and none is a
  target. COMMENTS break only on a 404, OTHER never. Only while the row still holds what the lookup
  read: an event that recorded another state since is newer. A broken wait is closed BROKEN in the
  lookup's transaction on the locked row, `broken_reason` holds `<subject> is <state> since HH:mm
  UTC[ in <request>][: <detail>]`, `AgentWaitClosed` BROKEN carries `label` and `reason`, and the
  agent's turn (relay `WaitBroken`) is the platform's: `Your wait "<label>" can no longer be
  satisfied and is closed (BROKEN): <reason>. It waited for <targets>. Re-plan: …`. A desk's is
  announced as `DeskWaitClosed` BROKEN with that turn. It replaced `WAIT_SUBJECT_PASSED`'s "ended"
  case, which only told people.
  **Every scheduler pass looks up again** (a re-check since qits-1961) the OPEN waits (an agent's
  or, since qits-1668, a desk's) of a parsed kind other than OTHER never resolved or last resolved
  at least `AgentWaits.RECHECK_EVERY` (5 min) ago (`AgentWaits.resolveUnresolved`, right after the
  sweep): the longest unread first (`coalesce(subject_resolved_at, created_at)`), each at most once,
  at most 20 and for at most 10 s per pass, and a wait whose lookup failed not before
  `qits.workspaces.waits.subject-retry-every` (PT1M) passed. Before, a resolved wait was never read
  again, so a missed event left it stale for good. **A run's expected finish**: with
  qits-ci's `expectedStepDurationsMillis` non-empty, `(startedAt ?: now) + run-overdue-factor ×
  Σ + run-overdue-grace`; otherwise `createdAt + run-unpredicted-after`
  (`qits.workspaces.attention.run-overdue-factor` 2, `…run-overdue-grace` PT15M,
  `…run-unpredicted-after` PT2H). The service suite's `FakeWaitSubjectResolver` resolves nothing;
  the domain suite's is scripted per ref.
- **The waiter's own comment** (qits-1759, `V36`). A wait records who waits in `waiter_subject`:
  an agent's commissioned token subject (also when an admin declares for it), or the principal
  that declared a desk's wait. An `EntityCommented` whose `changedBy` is that subject — or, for an
  agent's wait, whose `author` is the agent's id — skips the wait, which stays OPEN, live and on
  the look-back alike (`AgentWaits.ownComment`). Only comments: a state event the waiter caused
  still matches. A wait from before `V36` has no subject and is held to the author check alone.
- **A timer** (qits-2309, `V40`). A body with a `timeout` and no `selection` (absent or JSON null)
  declares one, on both wait doors; with neither it is a 400 ("A wait needs a selection … or, for a
  timer, a timeout"). It is a row with `selection` and `event_name` null, `subject_kind` `TIMER`,
  no ref, `target_states` `[]`, `expiry_is_ceiling` false, and label `timer until <expiresAt>` to
  the second when none is given. It names no event, so it never matches and is not in the
  listener's name set; it replays no look-back, is never looked up (`findOpenDue` skips it) and
  never breaks. The sweep closes it TIMED_OUT and wakes its holder with `Your timer "<label>" is up
  (set <duration> ago).`; a desk's is announced as `DeskWaitClosed` TIMED_OUT with no `eventName`.
  `AgentWaitOpened` says `subjectKind` `TIMER` and no `eventName`; `WaitView.selection` is null.
  It counts toward the cap and the 24 h limit like any wait. Agents used to fake one with a
  selection nothing matched.
- **Limits.** 8 OPEN waits per agent, timeout 8 h when none is given and at most 24 h (qits-1961), label at most 200 characters (default:
  the selection in one line). The native image registers `EventSelection`, its `Condition` and `Op`
  on `AgentWaitController`.
- **Paths its event never carries are refused** (qits-1849, `control/EventPayloadCatalog`).
  `AgentWaitController.selectionOf`, which every wait door uses, checks every condition's path
  against `event-fields.json` beside that class (event name → payload field tree, `eventId` and
  `occurredAt` left out): an unknown segment, `[]` on a field that is no list, a segment below a
  single value, a list passed through without `[]` (`entities.status`) and `exact`/`prefix` on a
  whole list or object are a 400 naming the closest field (`did you mean 'repoName'?`) and every
  field. `exists`/absent hold on any declared field, a bare list included. An event the catalog does
  not name is a 400 too (qits-1964), naming the closest event it does (`did you mean
  'ReleaseRequestChanged'?`, none for a name of one or two letters): a misspelled event, or one
  nobody transcribed, was a wait that never matched. So the catalog lists every event the estate
  publishes, and a new event needs its entry before a wait can name it. This repository's events
  are pinned against their records by `EventPayloadCatalogDriftTest`; every other entry (qits-ci,
  qits-projects, qits-githost, qits-deployments, qits-system, qits-agents-service,
  qits-observability; the resource's `_comment` names them) is transcribed by hand and pinned by
  nothing, because no publisher ships an event schema to pin it against. So the catalog is not the
  last word (qits-3226, `control/LiveEventFields`, which all three wait doors use): a condition it
  refuses is admitted when a payload of that event published within
  `qits.workspaces.waits.field-witness-window` (P7D; read over PT1H, P1D, then the window, through
  the look-back's `RecentEvents`) resolves the path the way the matcher walks it, and an
  uncatalogued event needs one published event of its name besides. Each such admission is a WARN
  (`admitted on live evidence`) naming the event, the path and the witnessing event: the drift
  signal, so transcribe what it names. A path no recent payload carries keeps the catalog's refusal
  and hint; an unreadable log, or `PT0S` (as `%test` sets), leaves the catalog's answer final. An event with several publishers (`TargetLeaseChanged`,
  `ReleaseRequestStateChanged`, `ApprovalRequirementChanged`, `RepositoryRenamed`) lists the union
  of their fields. The resource
  is listed in `quarkus.native.resources.includes` (`NativeImageContractTest`).
- **Branches the delivery ledger never follows are refused** (qits-1960, `control/UnfollowedBranches`).
  A `BranchDeliveryChanged` wait naming `branch` exactly or by prefix as `main`, `release/*`,
  `maintenance/*` or a tag (`refs/tags/…`, or the released `YYYY.MMDD.HHMMSS` form) is a 400, same
  seam as qits-1849's: it transcribes qits-projects-service's `BranchDeliveries.considered` by hand,
  with no compile-time link and nothing pinning it against a rename or a widened rule over there.
  The 400 points at waiting on the branch's request instead (`ReleaseRequestStateChanged`
  `branches[]`), named or, for a bump whose name is not known yet, by `repoName` and a
  `maintenance/` prefix.
- **The desk's waits** (qits-1618, `V32`, `DeskWaitController`). A project's front desk — a Claude
  session qits-projects runs, with no agent row — declares waits on its project id, with the agent
  door's bodies (`agentId: null`), selection rules and limits (8 OPEN per project, counted under a
  per-project advisory lock). The listener's name set holds them like any other. A match or timeout
  closes one with the agent's own turn text, but there is no agent to wake, relay to, hint or kick:
  the close writes a fresh `closed_event_id` and the rendered `closed_turn` on the row **in the
  closing transaction**, and after the commit `DeskWaitClosed` is announced through
  `LifecycleAnnouncer.announce(event, taken)`. `taken` runs on the publishing thread once
  `QitsEventBus.publish` returned (delivered, or held by the bus's outbox) and stamps
  `announced_at`; every sweep publishes again each closed desk wait with no `announced_at`, rebuilt
  from the row under the same id, which qits-events takes as the same event. That is why the outbox
  is not written in the closing transaction: it is the eventstream jar's, on its own datasource and
  database, written in a transaction of its own and only when the inline PUT fails, so the row is
  the record that survives a crash. One gap remains, and it is the bus's: `publish` logs and returns
  when the inline PUT and the outbox write both fail, and the row is then marked all the same. A
  desk wait is never cancelled by the sweep — only a match, its timeout or the door's cancel closes
  it — and a cancel announces nothing.
- **A project agent's waits** (qits-2596, epic qits-2520, `V41`, `ProjectAgentWaitController` at
  `/workspaces/api/project-agent/waits`). The long-running agent qits-agents-service runs for a
  project has no agent row; it is a caller with `qits:agent`, claim `context_kind` =
  `project-agent` and a uuid `project` claim (`api/ProjectAgentCaller`, the one test; anyone else
  is 403 `only a project's long-running agent holds these waits`). The holder is that bearer —
  principal name plus project — so no path names an agent. Every wait names its work item:
  `work` (qualified id or uuid, required; missing is 400 `a project agent's wait names its work
  item: work`), read through qits-projects' `getWork` (`control/WorkItemLookup`,
  `wiring/HttpWorkItemLookup`, the client the work-item lookup uses) and held only for an EPIC or
  TICKET of the caller's project (unknown 404, else 400). The agent door's body and rules otherwise;
  8 OPEN per (holder, item), counted under an advisory lock. `GET ?work=&state=open|all` (default
  open), newest first; `DELETE /{id}` 204, 404 for another holder's wait. The answer is
  `dto/ProjectAgentWaitView`: `WaitView`'s fields plus `work` (qualified id) and `workId` — a record
  of its own, so the other doors' answers stay as pinned. The matcher, the sweep, the lookups and
  the breaks are the others' (`AgentWaits`, nothing forked); a subject's release request or branch
  is read under the holder's project. **A close is a fact, not a turn**: where an agent's wakes
  its agent and a desk's stores a turn, a project agent's records a fresh `closed_event_id` on the
  row in the closing transaction (no `closed_turn`) and, after the commit, announces
  `ProjectAgentWaitClosed` — MATCHED, TIMED_OUT, BROKEN and CANCELLED alike — exactly through the
  desk's machinery: marked `announced_at` once the bus took it, re-published by every sweep under
  the same id until then. That, and not the eventstream outbox, is the "in the closing
  transaction" record: the outbox is the eventstream jar's, on its own datasource, and cannot join
  this one's transaction. qits-agents-service renders the turn (qits-2597). **Per-item relay**:
  after every declaration and close, the item (`AgentWaitingReporter`, `workId` the item's uuid,
  no session) is told `waiting: true`, cause `Wait`, `waitingOn` = every project agent's OPEN
  labels on it, oldest first, joined by `; ` — qits-projects reads that as "waiting on <labels>",
  and a frame with `waitingOn` derives no `AGENT_WAITING` block; once none is left, `waiting:
  false`, the close's cause (`WaitMatched`, `WaitTimedOut`, `WaitBroken`, `WaitCancelled`) and no
  label. Not `Wait` then: qits-projects stores a `Wait` frame with no label as "waiting on a
  declared wait" (`AgentWaitingService.declaredWait`), which would outlive every wait. The item
  shares its one waiting column with a workspace agent's relay, so whichever reports last wins.

**Attention** (epic qits-1681; `control/AgentAttention`, pure, and `control/AgentAttentions`, the
bean). What an ACTIVE agent needs a person for, in one code and one line, stored on the row
(`attention_code`, `attention_reason`, `attention_since`, `attention_wait_id`, `V33`) and served as
`AgentDto.attention`. The first rule that holds wins:

| # | `code` | holds when | `since` | reason, e.g. |
|---|---|---|---|---|
| 1 | `TARGET_LOGIN_ABSENT` | `run_state` RUNNING, and the execution target the agent's workspace runs on (`workspace.target_id`) is reported signed out of the agent's harness (`claude`, or `kimi` for a KIMI agent): qits-system's latest value is `ABSENT` (qits-2088, `control/TargetLogins`). First because it is the cause behind every other rule: the harness acts on no wake, desk answer or nudge until a person signs the target in | when the target was first seen `ABSENT` (the probe's `checkedAt`) | `Target lab lost its claude sign-in at 10:42` |
| 2 | `WAIT_SUBJECT_PASSED` | an OPEN wait whose `subject_state` is one of its `target_states` (a final state that is not one of them breaks the wait since qits-1961, "Declared waits") | `subject_state_at` | `Waits on qits-projects-service-rr-368 to end; it is FINALIZED since 10:42` |
| 3 | `BLOCKED_NO_DESK` | `entity_blocked` with `block_source` `EXPLICIT` or `BOTH`, `blocked_at` at least `blocked-after` ago, and no `desk_asked_at` at or after `blocked_at` | `blocked_at` | `Blocked 50 min by <blockAuthor>, no @desk comment since` |
| 4 | `IDLE_NO_WAIT` | `run_state` RUNNING, `waiting_since` at least `idle-after` ago, no OPEN wait, no `pending_text`, no explicit block (as the nudge reads it: `EXPLICIT`, `BOTH` or no source; the derived `AGENT_WAITING` block alone does not excuse it), not `BETWEEN_PHASES` | `waiting_since` | `Idle 42 min with no wait and no block` |
| 5 | `WAIT_OVERDUE` | an OPEN `CI_RUN` wait QUEUED or RUNNING past `subject_expected_by`; or an OPEN `RELEASE_REQUEST` wait in a state that is not final, unchanged for `request-overdue-after` | `subject_expected_by`, or `subject_state_at + request-overdue-after` | `Run 9677c59a RUNNING for 1 h 40 min, expected about 35 min` / `qits-qits-rr-12 PENDING, unchanged for 3 h 10 min` |

Times are UTC `HH:mm`, durations `N min` or, from an hour, `N h M min` (whole minutes, rounded
down). A run is named `run <first 8 of its id>`, anything else by its qualified id, else its ref.
"Expected about" is `subject_expected_by − subject_state_at` (a RUNNING run's start); a QUEUED one
says `past its expected finish at HH:mm`. Codes 2 and 5 name the wait. Keys:
`qits.workspaces.attention.idle-after` (PT30M), `…blocked-after` (PT30M) and
`…request-overdue-after` (PT3H), beside the run's three above.

- **When it is evaluated** (`AgentAttentions.reevaluate`): after an agent's wait opens (`create`,
  after its lookup), changes, matches, times out, is cancelled or goes with its agent (every
  `AgentWaits` announcement); after a waiting flip (`onActivity`); after `markBlocked` /
  `markEntity`, for every live agent of the item; after an `@desk` comment; and at the end of every
  scheduler pass for every ACTIVE agent and every other still storing an attention
  (`reevaluateAll`: one read of the rows and their OPEN waits, a write only where the answer
  differs). The pass is what announces the codes time alone brings. Never throws into a caller.
- **Announced once per change.** A different code or wait id writes the row (on its locked row,
  re-evaluated there) and, after the commit, publishes `AgentAttentionChanged`; a cleared one
  publishes it with no `code`. A reason whose minutes moved (or its `since`) is written silently.
  An agent that is no longer ACTIVE clears quietly, and `AgentDto.attention` is null for it
  whatever the row holds.
- **Block time.** `blocked_at` is set (`stampBlockTime`, in `markBlocked`, `markEntity` and the
  dispatch's facts) when the block turns `EXPLICIT` or `BOTH` and none is recorded, kept while it
  stays explicit, and cleared when it ends or only the derived `AGENT_WAITING` block is left, so
  the next explicit block is timed from its own start. `V33` backfilled `now()` for the explicit
  blocks standing at migration.
- **The desk was asked** (`bus/DeskMentionListener`, durable, consumer id
  `qits-workspaces.desk-mentions`, never change it): qits-projects' `EntityCommented` whose
  `mentions` (lower case) hold `desk` sets `desk_asked_at = commentedAt` on the item's ACTIVE agent
  (`work_id = entityId`; an older comment never moves it back) and evaluates it again. The payload
  binds to `bus/EntityCommented`, a transcribed record of the three fields read (`entityId`,
  `mentions`, `commentedAt`), registered in `EventWireReflection`; one that does not bind is
  settled with a WARN.
- **A target's sign-in** (qits-2088; `targethost/TargetLoginEvents`, a live `QitsEventListener` on
  the transcribed `targethost/TargetLoginChanged`, registered in `EventWireReflection`, and
  `control/TargetLogins`). qits-system's `TargetLoginChanged` as it happens, and its target listing
  (`listTargets`, each target's `login`) every `qits.workspaces.target-logins.reconcile-interval`
  (PT5M; `off` in `%test` and the stories), whose first run is at boot. **In memory, no table**:
  the listing carries the whole state, so the boot pass is the seed the stream (no replay) cannot
  give, and a missed event costs at most an interval; what a restart loses is only when an absence
  began (the seed takes the newest probe's `checkedAt`). Only `ABSENT` is an absence — `PRESENT`
  and `UNKNOWN` clear it — and a confirming probe keeps its start. An absence that began or ended,
  or a target no longer listed, evaluates every agent (`reevaluateAll`); the scheduler pass picks up
  an agent whose workspace moved onto or off such a target. The workspace rows are read only while
  some target is signed out. The reconcile's `listTargets` is its own row of `SystemContract`
  (trigger `TargetLoginEvents.reconcile`, `a declared target`, the `login` fields bound).

**The lifecycle events** (qits-1236; the records in `workspaces-events/`, the port
`control/LifecycleAnnouncer`, the publisher `bus/EventstreamLifecycleAnnouncer`). What the scheduler
does to an agent and its workspace is announced on the bus, one event per fact, so an agent or a
person can wait on it — `qits wait --event AgentRemoved --when 'agentId=<id>'` selects on the
payload's top-level fields:

| Event | Fields (besides `eventId`/`occurredAt`, which ride the envelope) | Reason words |
|---|---|---|
| `AgentPlaced` | `agentId`, `workId`, `workspaceId`, `repositoryId` | |
| `AgentStarted` | the four, `commandId`, `launched`, `resumed` (the daemon's answer) | |
| `AgentStartRefused` | the four, `detail` (the daemon's refusal, or the never-came-up sentence) | |
| `AgentRequeued` | the four (`workspaceId` is the one it left), `reason`, `detail` | `WORKSPACE_FAILED`, `WORKSPACE_GONE` |
| `AgentYielded` | the four | |
| `AgentNudged` | the four, `nudgeCount` (this nudge included), `reason` | `IDLE`, `SELF_BLOCKED` |
| `AgentResumed` | the four, `reason` | `TURN_PENDING`, `WORKS_AGAIN` |
| `AgentStopped` | the four, `by` (the stopping caller's principal, absent when unknown), `byName` (its readable twin: a person's qits-idp username, an agent's or service client's `tok-…` id unchanged; absent when unknown or qits-idp could not be asked, qits-2953), `previous` (the run state it had: `RUNNING`, `YIELDED` or `QUEUED`) — a person's or the desk's stop, once; a stop of a STOPPED agent says nothing (qits-1970) | |
| `AgentObsolete` | the four, `branch`, `version`, `commitSha` (the release's refs, as stored when it consumed the branch if the item closed later; both absent for a dropped item, and for a closed item whose branch was gone or merged with no release) — one per agent | |
| `AgentCleanupDeferred` | the four, `reason`, `detail` | `ITEM_NOT_CLOSED`, `RECENTLY_ACTIVE`, `TURN_PENDING`, `HARNESS_BUSY`, `DAEMON_NOT_CONNECTED`, `NO_DAEMON_CLIENT`, `CHECK_UNANSWERED`, `BUSY_IN_BACKGROUND`, `REMOVAL_UNANSWERED`, `LEFTOVER_WORK_PROMPTED`, `IN_RELEASE` |
| `AgentRemoved` | the four, `reason`, `harnessStopped`, `detail`, `discardedBy` (qits-1694: the discarding caller's own principal, present only for `DISCARDED` and only when known) | `OBSOLETE_NEVER_PLACED`, `OBSOLETE_WORKSPACE_GONE`, `UNKNOWN_TO_DAEMON`, `RELEASED_IDLE_CLEAN`, `DROPPED_IDLE_CLEAN`, `DISCARDED` |
| `AgentHarnessExited` | the four, `commandId`, `status`, `exitCode`, `stoppedBy`, `remoteSession`, `remoteArchive` (qits-1779: a claude harness's Remote Control session and its last archive outcome, absent for everything else and for a daemon older than capability 14) | `stoppedBy`: `DAEMON_REMOVE`, `DAEMON_YIELD`, `KILLED`, `SELF` |
| `WorkspaceStarted` | `workspaceId`, `repositoryId` | |
| `WorkspaceFailed` | `workspaceId`, `repositoryId`, `runtimeError` | |
| `WorkspaceStopped` | `workspaceId`, `repositoryId`, `stoppedBy` (the stopping caller's principal, absent for a lease that ended on its own), `reason` (the `?reason=` sent qits-system, or the lease's detail), `affectedAgentIds` (the live agents the slot hosted) — qits-2265 | |
| `WorkspaceRemoved` | `workspaceId`, `repositoryId`, `reason` | `NO_AGENT_LEFT` |
| `DeskWaitClosed` | `waitId`, `projectId`, `label`, `state`, `eventName`, `matchedEventId` (absent on a timeout or a break), `turn`, `closedAt` — not a lifecycle fact but a project desk's wake (qits-1618, "Declared waits") | `state`: `MATCHED`, `TIMED_OUT`, `BROKEN` (qits-1961) |
| `ProjectAgentWaitClosed` | `waitId`, `projectId`, `agentSubject`, `workId`, `workQualifiedId`, `label`, `state`, `eventName` (absent for a timer), `matchedEventId` (an event's match only), `reason` (BROKEN only) — a project agent's wait closed (qits-2596); its id is fixed at the close and kept across re-publishes; qits-agents-service renders the turn | `state`: `MATCHED`, `TIMED_OUT`, `BROKEN`, `CANCELLED` |
| `AgentWaitOpened` | the four, `projectId`, `waitId`, `label`, `eventName` (absent for a timer), `subjectKind`, `subjectRef` (absent for OTHER and TIMER), `targetStates` — an agent's wait declared (epic qits-1681) | `subjectKind`: `RELEASE_REQUEST`, `CI_RUN`, `WORK_ITEM`, `COMMENTS`, `BRANCH`, `OTHER`, `TIMER` (qits-2309) |
| `AgentWaitChanged` | the four, `projectId`, `waitId`, `subjectKind`, `subjectRef`, `subjectQualifiedId`, `subjectState`, `subjectStateAt` — an event of the wait's name moved its subject's recorded state (epic qits-1681) | |
| `AgentWaitClosed` | the four, `projectId`, `waitId`, `state`, `matchedEventId` (a match only), `label` and `reason` (BROKEN only, qits-1961) — an agent's wait matched, broke, timed out, was cancelled, or went with its agent (epic qits-1681) | `state`: `MATCHED`, `TIMED_OUT`, `BROKEN`, `CANCELLED` |
| `AgentActivityChanged` | the four, `projectId`, `activity`, `waitingSince` (absent once it works), `at` — the waiting flip `onActivity` relays to qits-projects, and no other frame (epic qits-1681) | `activity`: `IDLE`, `BUSY`, `WAITING`, `ENDED` |
| `AgentUsageRecorded` | `agentId`, `workId`, `workspaceId` (placed in, else last started in), `projectId`, `sessionId`, `model`, `messages`, `inputTokens`, `outputTokens`, `cacheCreationTokens`, `cacheReadTokens` — the Claude usage newly counted from one transcript chunk, or one session of the boot backfill, per session and model; a message counts once per session, ever (qits-2675, "Agent transcripts"). Its `occurredAt` is the newest counted message's own time | |
| `AgentAttentionChanged` | the four, `projectId`, `code` (absent once cleared), `reason` (this service's one line), `since`, `waitId` (codes 2 and 5) — what an ACTIVE agent needs a person for changed code or wait ("Attention"; epic qits-1681) | `code`: `WAIT_SUBJECT_PASSED`, `BLOCKED_NO_DESK`, `IDLE_NO_WAIT`, `WAIT_OVERDUE` |

The rules they keep:

- **`projectId` is the project's slug** (epic qits-2909, qits-2953): `EventTwins` replaces a UUID
  `projectId` on the publishing thread with the slug `wiring/ProjectSlugs` reads from qits-projects'
  `listProjects` (kept, re-read on an unknown id at most once a minute, or after 15 minutes). A
  project no list names, or no `qits` bearer, keeps the UUID, and the event is published anyway;
  every consumer reads either form. Rows, the API and the wait doors keep the id.
- **Ids are strings, flat and top-level.** `workspaceId` is the workspace ROW id (the number in
  `/workspaces/daemon/<id>`), not the `ws-…` name; `workId` is the agent row's `work_id`. An absent
  value (a never-placed agent's workspace) is an absent key.
- **No text a person or an agent wrote.** No instruction, pending turn, prompt draft, work item title
  or a release's `result`; a `detail` is a sentence this service wrote, or a daemon's refusal.
  `AgentAttentionChanged`'s `reason` is this service's sentence; it may name the block's author (a
  subject), and a subject's qualified id or ref, never a label unless the wait names no subject.
  `DeskWaitClosed` is the one exception, by contract with its consumer: its `label` is the desk's own
  and its `turn` is the wake, fenced matched values included — what the desk asked to be told.
  Its id is fixed when the wait closes and kept across re-publishes, unlike every other event's.
- **Published after the write committed**, from the site that wrote it: the
  `QuarkusTransaction.requiringNew()` block has returned (or, for `WorkspaceRemoved`, the
  `@Transactional` `discardWorkspace`). Where the write happens inside a lambda (`resumeYielded`,
  `onActivity`, `resolveReleasedBranch`, `markRemoved`) the event is built there and announced after.
- **Once per transition.** `AgentRemoved` only from the call that flipped the row; `AgentStopped`
  only from a stop that found the agent not STOPPED;
  `WorkspaceStarted`/`WorkspaceFailed` only when the runtime status changed (a RUNNING row found
  running again by an inventory, or re-stamped by the DIRECT ladder's already-running short-circuit,
  says nothing); `WorkspaceStopped` only from the write that turned the row STOPPED — a
  stop-container's, or a lease's EXITED or ENDED on a live row — so the ENDED that follows a door's
  stop finds the row STOPPED and says nothing, and delete-container, recreate and a start retiring
  the previous lease (which write the row themselves) say nothing either; `AgentStartRefused`
  under the `lastRefusal` throttle; `AgentCleanupDeferred` under the `lastSkip` throttle, which is
  keyed on the reason WORD, so a detail that moves under one reason (the workspace's runtime status,
  the item's status) is neither a new log line nor a new event.
- **`harnessStopped` is true exactly when `AgentDaemon.remove` answered OK** for that removal.
- **`AgentHarnessExited` is wired from the daemon's `AgentHarnessExit` frame** (capability 11):
  `WorkspaceDaemonRegistry.onMessage` dispatches it to `AgentService.onHarnessExited` on
  `sinkDispatch`, never the socket thread, skipping a null `agentId` (the sign-in terminal, which no
  agent of this service owns). An older daemon simply never sends the frame, so the event never
  fires for it — nothing here falls back to inferring an exit any other way. `remoteSession` and
  `remoteArchive` (qits-1779, capability 14) ride the same frame and the same pass-through: a daemon
  older than 14 never names the keys, so both decode null and the event carries them as absent,
  exactly as the four fields before them.
- **A harness that died unasked is put back** (qits-2809): `KILLED`, or `SELF` with a non-zero exit
  code, under a RUNNING row in the reporting workspace makes it YIELDED and forgets it as started,
  so the next pass starts it again on its `session_id`; a `waiting_since` it held is cleared and
  relayed as over (cause `HarnessDied`). `DAEMON_YIELD`/`DAEMON_REMOVE`, a clean exit and a
  STOPPED, YIELDED, QUEUED or REMOVED row are left alone, and a second unasked death of the same
  session within `qits.workspace.agent.unasked-exit-requeue-window` (PT10M, in memory per
  instance) is a WARN and no put-back. Its mirror in `onActivity`: a waiting frame whose hook is
  `SessionEnd`, `Killed` or `OomKilled` on a STOPPED or YIELDED row — a harness the platform
  ended after writing that run state — sets no `waiting_since` and relays nothing.
- **Off the caller's thread, in order.** `EventstreamLifecycleAnnouncer` reads the causation scope on
  the caller's thread and publishes on one thread of its own (qits-ci's `RunnerLifecycleAnnouncer`),
  with a request context activated for the outbox's fallback. `bus/EventWireReflection` registers
  every record for the native image; `EventWireReflectionTest` guards the list.
- **The tests** assert at the port: `RecordingLifecycleAnnouncer` (domain tests) records, and
  `LifecycleEventsTest` and `WorkspaceTargetPlacementTest` drive the transitions;
  `workspaces-events/…/LifecycleEventsContractTest` pins every wire name and payload field.

**What a slot would lose is asked per agent** (qits-1263, `AgentWorktreeGuard`). The daemon sends
no `GitStatus` frame since protocol 10, so there is no slot-wide clean/dirty any more:
`WorkspaceDto.clean` is always null, and `WorkspaceGitStatus` is gone. Every verb that destroys a
container — recreate (both placements), abandon, integrate's source check, branch cleanup, a
release's resolution (which only logs) — asks the cleanup check of each live (ACTIVE or OBSOLETE)
agent on the slot, the check an agent's discard asks. A slot with no live agent passes whatever its
daemon's state; an agent the daemon does not know (404) holds nothing, and one that never started
on the slot (`AgentWorktreeGuard.mayHoldWorktree`, qits-1750) is not asked at all. Leftover work, a busy harness
and a live agent whose daemon cannot be asked refuse with a 400 naming the agent, `code`
`AGENT_HAS_LEFTOVER_WORK`, `AGENT_BUSY` or `AGENT_DAEMON_UNREACHABLE` — 400 and not discard's 409,
because recreate has always refused with 400 and qits-landing-app's pact pins it. Abandon,
integrate and cleanup ask only when a DIRECT container exists, as before; recreate always asks.

**Capture files a ticket and stops** (D25): `POST /workspaces/api/capture` asks qits-projects `POST
/projects/api/work` for an IMPROVEMENT ticket in the captured repository's project (`WorkFiler`,
`wiring/HttpWorkFiler`) and answers `{work: {id, qualifiedId}}`. No workspace, branch or agent.

**A start may carry its own `qits-agent-config` checkout** (qits-1382):
`qits.workspace.agent-config.repository-id` and `qits.workspace.agent-config.repository-path`
(`<projectId>/<repoName>`), read in `AgentService` beside its other config. Blanking either
switches the feature off — `AgentDaemon.Start.agentConfig()` is null, exactly as it is where
neither is set. With both set, the daemon checks the agent's own branch of that repository out
under `/workspace/agent-config/<agentId>/tree` and launches Claude with it in place. The branch the
daemon pushes back is named for the agent's wrapper branch, and `releaseAgentBranches` is what
releases it, at VERIFIED, behind manual-review approval — the same gate every other agent branch
gets.

**Known limits.** The person door derives the wrapper branch from what it is told; it does
not read the work item. Sessions from before a daemon shipped them (pre-qits-1752) are not served.

## The credential a workspace container holds

A workspace container gets a **credential of its own** — a workspace token (`QITS_TOKEN`, one
opaque non-expiring `qits_tok_`), minted at provision, deleted at teardown: for TARGET rows always,
and for the DIRECT admin rows since qits-1084. **The hourly idp client pair is gone** (qits-876):
nothing commissions one, no spec carries `QITS_COMMISSIONED_CLIENT_*`, and a DIRECT provision with
no edge plane is refused rather than handed a pair (below). README has the operator's half; here is
what the code decides and why.

**The lifetime is the CONTAINER's, and that is the one thing to keep straight.** Not the row's:
`deleteContainer` leaves an ACTIVE workspace with no credential, and the next ensure mints a fresh
one. Nothing expires on its own, which is what makes "no TTL, no refresh" a property rather than an
omission.

**The token lives on the workspace row, and the container factory looks it up.** It is not handed
to `forWorkspace` as an argument, and the reason is `ContainerRuntime.start`: the orchestrator has
no start verb, so a stopped container is started by presenting its spec **again**, under
`Recreate.ifChanged`. A spec whose environment differs from the running container's is a spec change,
and the orchestrator **replaces** the container — writable layer and all. A credential that arrived
as a parameter on the provision path and was absent on the start path would therefore destroy a
container on every resume. The row makes the spec reproducible at every ensure, which is also why the
**value** is a column and not something re-fetched: qits-idp hands it out once
(`WorkspaceCredentials.tokenFor`, `PersistedWorkspaceCredentials`). `WorkspaceContainersTest`
asserts the two specs differ, which is the same fact from the other side.

**The mint says which project, and that is the whole of per-context scoping on this side.**
`commissionFor` resolves `repoId` to its project through `RepositoryLookup` and passes it to
`CredentialCommissioner.commissionToken(rowId, projectId, gitRefs, admin)`, where it becomes
`claims.project` on the request. The row id and the project are deliberately different arguments
carrying different facts: the row id is the `contextId` a reconcile compares against live
workspaces, and the project is the scope a resource service judges the token on. **An unresolved
project is null and means unscoped**, matching `WorkspaceContainerFactory`'s standing reading that a
project the registry cannot name costs a label and never a workspace. It is never sent as `"*"`;
qits-idp refuses a commission that tries to widen itself.

**Four seams, and the reason there is no `WorkspaceResolved` observer.** Minting is in
`provisionContainer` alone — the fresh arm of `ensureContainer` and, through it, recreate, so nothing
else has to remember. Deletion is at three: `doDiscard` (every resolution verb), the branch-gone
abandon in `ensureContainer`, and `deleteContainer`. An observer on `WorkspaceResolved` would cover
the first two and **not** the third, which fires no event at all — so one mechanism would still need
a second call site, and two mechanisms for one rule drift apart. It would also put an HTTP call
inside the resolving transaction, which is fired synchronously so observers can join it. Each call
therefore sits beside `containers.rm`, itself an HTTP call and best-effort for the same reason.

**Minting fails a launch; deletion never fails a teardown.** The first is patient
(`qits.workspace.commission.patience`, and 401/403 are held through for the idp-cutover reason
`WorkspaceContainers.holdThrough` records), then throws — a workspace with no identity would pull as
nobody and only discover it much later. The second logs and moves on, because everything after an
accepted removal must not pretend it did not happen. **`CommissionReconciler` is what makes that
safe**: hourly and at boot it asks qits-idp what it holds for this service and gives back every
workspace token no ACTIVE row holds for a container (or no live agent holds). It only ever deletes
what a listing just returned, and an unreadable listing comes back empty, so a blip reaps nothing
rather than everything. **It has no client arm any more** (qits-1683): nothing commissions a client
(qits-876), and the arm that gave back orphaned `workspace`/`workspace-admin` clients was retired
once it had none left to reap. The port keeps `list()` and `decommission(clientId)` only for
`targethost/LegacyRunnerClients`, which gives back the retired runner's clients at boot; it has no
verb that commissions a client.

**An ADMIN row mints kind `workspace-admin`, every other row `workspace`** (qits-628 follow-up).
`commissionFor` reads `wt.admin` and passes it to `commissionToken`; `contextKindFor(admin)` picks
the kind, which qits-idp issues `qits:agent` + `qits:admin-agent`. The flag changes nothing else in
the request and never reaches the spec. The reconcile matches both kinds through
`CredentialCommissioner.isWorkspaceKind`. A TARGET row is never admin and passes false.

**A TARGET row holds a workspace token per lease** (qits-625, qits-802, epic qits-1481): one opaque
`qits_tok_` of the `workspace` kind (`CredentialCommissioner.commissionToken`, `POST
/idp/api/tokens`), minted by the TARGET start immediately before `createLease` and outside every
transaction, stored on the row (`V13`) and composed into the spec as `QITS_TOKEN`/`QITS_TOKEN_SUBJECT`.
Its lifetime is the lease's: deleted when the lease reports ENDED, EXITED or FAILED, and a token a
row still holds at its next start is given back before a fresh one is minted. The reconcile reaps
every `workspace` token no ACTIVE row holds for a container — a DIRECT row, a TARGET row with a
lease, or one a retired runner still runs (sparing one younger than `TOKEN_GRACE`). **Absent is not
supported here**: a TARGET container has no other credential, so a start that cannot mint fails the
row with `WORKSPACE_TOKEN_UNAVAILABLE` and asks for nothing. The test double mints tokens by default for
that reason (`unwireTokens()` is the no-issuer case); its `isWired()` answers true only after
`wire()`, so the suite's DIRECT launches — on no edge plane — are the no-issuer case and not refused.

**A DIRECT admin row holds a workspace token, and needs an edge for it** (qits-1084, qits-876).
`commissionFor` gives back whatever token the row holds, then asks `WorkspaceAddressPlanes.plane()`:
when it resolves, the container is minted the TARGET row's `qits_tok_` — `workspace-admin`, stating
`gitRefs: []` — through the same `mintToken`/`storeToken` helpers `mintLeaseToken` uses, onto the
same three `V13` columns. **When it does not (no public `QITS_DOMAIN`) and an issuer is wired
(`CredentialCommissioner.isWired()`, a configuration question that costs no call), the provision is
refused**: 503 `EDGE_PLANE_UNCONFIGURED`, a message naming `QITS_DOMAIN` and the public edge, thrown
before anything is minted or run, so the row holds nothing, no container exists, and
`ensureContainer` marks the row FAILED with the reason — the same shape a failed mint takes. With no
issuer wired the container launches with no credential, as on every deployment with no idp.
`DirectWorkspaceTokenTest` covers both, and `ClientPairRetiredTest` keeps the pair from coming back.
(The editor row this used to cover is gone, qits-1152: an ACTIVE DIRECT row is admin by
constraint.)

- **The spec follows what the row holds.** `WorkspaceContainerFactory` asks
  `WorkspaceCredentials.tokenFor`; a token row gets `QITS_TOKEN`, `QITS_TOKEN_SUBJECT`,
  `GIT_CONFIG_GLOBAL` and `QITS_GIT_AUTH_HOST` on the plane's githost (`tokenEnv`), and its daemon
  URL, MCP URL and git base from the plane (`addressEnv`) — both shared with
  `RunnerWorkspaceSpecs` — and nothing to mint with: no token url, no audience. A token only works
  through the edge (which exchanges it for a JWT), which is why the addresses move with it.
  Everything else DIRECT stays: qits-net, the extra host, the docker socket, the host-to-daemon
  tunnel. A row with no token gets the internal addresses and no credential env at all;
  `WorkspaceContainerFactoryGoldenSpecTest` pins both. A token row whose plane has since gone fails
  its start with `EDGE_PLANE_UNCONFIGURED` rather than launch on addresses it cannot spend.
- **Every check reads what the row holds, not its placement**: the socket binding, the tunnel's
  dial-back and a dispatch's `agentIdentity` all go through `Workspace.boundSubject`, which is the
  token subject or null.
- **Teardown** is the TARGET row's: `deleteDirectContainer` and the DIRECT arm of `doDiscard`
  delete the token (`deleteToken(clearToken(…))`); recreate, abandon and a failed provision go
  through `decommissionFor`. The reconcile reaps both token kinds by `isWorkspaceKind`.
- **The `V3` columns** (`commissioned_client_id`/`_secret`) are gone: qits-1683 unmapped them
  and retired the reconcile's client arm that read them, then dropped them in `V34`, a release
  later, so the draining old instance never lost a column it still mapped.

**Absent is a supported configuration in two spellings and they behave identically**: no
implementation of `CredentialCommissioner`, or one wired against no issuer. The switch is
`quarkus.oidc-client.qits.client-enabled` — the extension's own, read a third time here for the
reason `ContainersClientProducer` reads it a second time (epic qits-540 dossier, 'Plan (as of 2026-09-13)', C4).
There is no key of ours, and there must not be.

## The Git refs a workspace may push

None. Contracts C4 and C5 of epic qits-543, dossier page "Plan (as of 2026-09-13)" gave each
workspace a list of its own, stated in its commission and narrowed when another workspace took a
branch. Since qits-1152 the push scope is the **agent's**: `AgentService.gitRefsFor` works it out,
`agent_worktree.git_refs` stores it, and the agent's token carries it (see "Agents and the
workspaces they run in"). A workspace is a slot with no branch, and its credential — pair or token —
states `gitRefs: []`: it may push nothing, and the daemon pushes with each agent's token.

- **The list is stated, never omitted.** An absent `gitRefs` would let the credential push every
  ref, so `commissionFor` and the TARGET mint always pass `List.of()`.
- **The narrowing is gone** (qits-1385): the narrowing bean, the `PUT …/git-refs` updates on both
  doors and the reconcile's resend were removed with nothing to narrow. `V27` drops
  `workspace.git_refs` and `git_refs_pending`; `agent_worktree.git_refs` (`V21`) stays.
- **The 400 fallback is in `IdpCredentialCommissioner`, and it fails closed.** A 400 to a commission
  that states a non-empty list means qits-idp refused that list; the commission is asked again with
  `gitRefs: []` and an ERROR names the row and the idp's reason. It is never asked again without
  `gitRefs`. A 400 to `[]` is a failed launch.

## Admin workspaces: the one privilege a workspace can be granted

An **admin workspace** is an ordinary workspace whose container holds the **host's docker socket**,
so that platform administration can be done from inside a workspace. Since qits-1152 it is asked for
per agent — `admin: true` on `POST /workspaces/api/agents` or the dispatch door — and an admin agent
runs only in an admin workspace (D10), which the scheduler creates DIRECT for it. It is the only thing
about a workspace container that is not the same for every workspace.

**A container holding that socket is root-equivalent on the host.** Everything below follows from
that one sentence, and each piece is a place the property could be lost:

- **The posture is a column on the row** (`Workspace.admin`, `V4`), not a flag on a launch. The
  orchestrator has no start verb — a stopped container is started by presenting its spec *again*
  under `Recreate.ifChanged` — so a posture that arrived as an argument on the provision path and
  was missing on the start path would make every resume a spec change, and a spec change **replaces
  the container**. That is the same reasoning the commissioned credential's columns carry, and it is
  why `WorkspacePostures` is a lookup by row id rather than a parameter threaded through
  `ContainerRuntime`.
- **It is decided once, in the request that created the workspace.** There is no promote verb and
  there must not be one: the point of the posture is that the socket belongs to the few workspaces
  somebody deliberately created for it, and a workspace that has been running for a week cannot
  acquire it. `recordWorkspace` is the only writer, private, with both its callers in
  `WorkspaceService`.
- **Every absence falls to false.** No port wired, no row, a read that threw — all of them mean *no
  socket*. That asymmetry with the credential lookup beside it is deliberate and is asserted:
  a credential lookup that stumbles costs a container something it was meant to have, while a
  posture lookup that stumbles must never **give** it something it was not.
- **Nothing else about the container changes.** Same image, same user, same limits, same mounts,
  same environment — `WorkspaceContainersTest` makes that claim as the admin spec with the socket
  taken back out, which fails if any other field moved. A posture that quietly relaxed the sandbox
  as well would be a privilege nobody asked for riding along with the one somebody did.
- **The socket is usable despite the host uid because qits-containers joins the socket's own
  group** beside the bind (`--group-add`, read off the socket by the orchestrator —
  qits-containers-service's README, "The docker socket"). A workspace-side group would be a privilege assembled here rather
  than granted there, and this service does not get to name a group. The client that talks to it is
  the workspace image's business: `components/qits-workspaces/qits-workspace-oci` carries the docker
  CLI, because a socket with nothing to speak to it is a bind and not a capability.
- **The read model says so.** `WorkspaceDto.admin` rides the listing and the create response,
  because a client that cannot see which workspaces are privileged cannot say so, and "which ones
  hold the socket" is the question the whole posture exists to keep answerable.

Who may ask is `WorkspaceController`'s standing `@RolesAllowed("qits:admin")`: creating **any**
workspace already requires the platform admin role, and the socket is granted per workspace rather
than per caller. A second role invented here would be a vocabulary qits-idp does not issue.

## Placement: DIRECT and TARGET (epics qits-624, qits-1481)

A workspace's container runs either **DIRECT** (the platform host, through qits-containers) or
**TARGET** (a WORKSPACE slot of an execution target, under a qits-system lease). `Workspace.placement`
is written once, by `recordWorkspace`, from `WorkspacePlacements.forNewRow(admin)`: **a regular
workspace is always TARGET, and only admin workspaces are DIRECT** (qits-774). The workspace runner
this service registered and spoke to over `/workspaces/runners/socket` — its registry, health gate,
doors (`/workspaces/api/runners/**`), install line, login command, pins, `qits.workspaces.runner.*`
keys, protocol and toolkit dependencies, golden-master frames and pacts — was deleted in qits-1532;
`V30` dropped its table. The refusal codes live in `error/TargetRefusals`.

**No regular row is DIRECT, and three things hold that** (qits-780): `ck_workspace_direct_only_admin`
(an ACTIVE row is TARGET or admin; `V20`, `V30`), the create rule above, and **the router's
refusal** — `WorkspacePlacements.requireDirectAllowed(Workspace)`, called at every DIRECT branch
before `ContainerRuntime` is touched. Tests that prove the DIRECT ladder use **admin** rows. A
discard never deletes a main workspace's branch (qits-780), on both placements.

- **One branch per verb, at its top.** `beginEnsureContainer`, `stopContainer`, `deleteContainer`,
  `beginRecreateContainer` and `doDiscard` each test `placement == TARGET` first and hand the row to
  the "TARGET placement" section of `WorkspaceService`.
  `WorkspaceTargetPlacementTest.aDirectRowNeverReachesThePortAndKeepsItsLadder` is the seam's test.
- **The port is `control/TargetPlacement`**, implemented by `targethost/TargetLeasePlacement` over
  qits-system's doors (`targethost/SystemLeases`: `createLease`, `listLeases`, `getLease`,
  `endLease`, `refreshLease`, `purgeWorkVolume`, `listTargets`; `qits.system.url`, the `qits` oidc client's bearer,
  `@DefaultBean` so the suites' `FakeTargetPlacement` wins). Absent reads as "no target can be had".
- **Start** (`beginTargetStart`): the edge plane first (`EDGE_PLANE_UNCONFIGURED` fails the row);
  a previous lease the row still names is ended and waited for (`TargetPlacement.ENDING_DEADLINE`,
  else 504 `TARGET_TIMEOUT`), since qits-system holds one live lease per owner ref; then the lease's
  token is minted (`WORKSPACE_TOKEN_UNAVAILABLE` fails the row), the spec composed
  (`RunnerWorkspaceSpecs`: image, env without `HOME`/`CLAUDE_CONFIG_DIR`/`BUILDKIT_HOST`, user
  `1000`, the `qits.workspace.*` limits), and `createLease` asked with `ownerRef <rowId>`, `workKey
  ws-<rowId>`, `priority 0`. A 4xx refusal fails the row (`TARGET_REFUSED: …`); no answer, a 5xx or
  a 409 is 409 `TARGET_UNAVAILABLE` with the row untouched; either way the token is deleted. The
  lease is recorded by a compare-and-swap (`WorkspaceRepository.recordLease`), the row QUEUED with
  the lease's `detail` as its `runtimeError` (the DTO's existing reason field).
- **The lease's state is the row's** (`control/TargetLeaseStates`, the runner's `RunnerClaims`
  successor): `targethost/TargetLeaseEvents` hands it every `TargetLeaseChanged` of owner
  `qits-workspaces` and slot type WORKSPACE (a live `QitsEventListener` on a transcribed record,
  `targethost/TargetLeaseChanged`), and every
  `qits.workspaces.target-leases.reconcile-interval` (PT30S) the listing, where a lease no longer
  listed reads as ENDED and a live lease no row names, older than two minutes, is ended. QUEUED →
  QUEUED (detail shown), GRANTED → PROVISIONING (`target_id`), RUNNING → the daemon's self-clone is
  awaited as rung 3 waits for it, then RUNNING (a RUNNING lease this process never asked for, on a
  PROVISIONING row, is a restart and reads RUNNING at once), EXITED → STOPPED, FAILED → FAILED with
  the detail, ENDED → STOPPED with lease and target cleared. EXITED, FAILED and ENDED delete the
  lease's token; EXITED and FAILED also end the lease, so the next start can ask for another. A row is
  found by its `lease_id`, never by the owner ref.
- **Every lease end says why** (qits-2265): `DELETE /system/api/leases/{id}?reason=`, at most
  `TargetPlacement.REASON_MAX` (500, qits-system's `LeaseController.REASON_MAX`), which lands in the
  lease's detail — `stop-container by <principal>`, `delete-container by <principal>`, `recreate by
  <principal>`, `retired by a new start`, `start lost the lease race`, `released: workspace
  resolved`, `orphan: no workspace row names it`, and for an EXITED or FAILED lease `the container
  exited, so its lease ends` / `the target failed the lease`.
- **A stopped slot's agents are YIELDED** (qits-2265). A stop-container that turns a row STOPPED,
  and a lease EXITED or ENDED under a live row, fire `WorkspaceContainerStopped`;
  `AgentService.onContainerStopped` yields the slot's RUNNING agents (`AgentYielded`), forgets them
  as started, and announces `WorkspaceStopped`. STOPPED, QUEUED and YIELDED agents are left alone.
  A yielded agent with nothing to hear leaves the slot stopped; a turn (a wait's wake, a delivery)
  resumes it, and the pass that drives a RUNNING agent in a STOPPED slot whose lease is over starts
  the slot (`AgentService.startStoppedSlot`), at once the first time and then under the requeue
  backoff (`REQUEUE_BACKOFF` doubling to `REQUEUE_BACKOFF_MAX`) while the row stays STOPPED, so a
  refused start is not asked every pass. A QUEUED, PROVISIONING or still-ENDING row is left to its
  lease. Before, such an agent stayed RUNNING and every pass returned at "no daemon", so its wake
  was never said. A STOPPED agent is never resumed by a wake, so its slot is not started either.
- **Stop** ends the lease and writes STOPPED; the ENDED that follows clears it. **Delete-container**
  ends it, waits for ENDED, purges `ws-<rowId>`, and clears `lease_id`, `target_id`,
  `adopted_volume` and the row's `legacy_placement` entry. **Recreate** is that, then a start. A
  **resolution** ends the lease after its commit; the resolved row keeps naming it until it is ENDED,
  when its work volume is purged.
- **Legacy adoption.** A row in `legacy_placement` asks its first lease with `adopt{container,
  volume}` = `qits-workspaces-runner-ws-<rowId>-<oldRunnerId8>` and `pinTargetId` the target whose
  `engineId`, else `hostname`, else name matches the runner's (`listTargets`'
  `engineId`/`hostname`; the retired runners never reported either, so for their rows the name is
  the practical match). **No match is a wait, never an unpinned lease** (which would start the
  workspace fresh elsewhere and strand its volume): the row stays QUEUED with no lease and no token,
  `runtimeError` `waiting for target <oldRunnerName> to be installed (it holds this workspace's
  volume)`, and every lease reconcile retries it (`WorkspaceService.startWaitingLegacyRows`); an
  unreadable target listing waits too. Only an entry that names nothing of its runner (no name,
  engine id or host name: the runner row was gone at `V30`) counts its volume as gone, and is asked
  for unpinned, adopting nothing, its entry deleted. A waiting row is not counted by the scheduler's
  capacity rule, which counts only QUEUED rows holding a lease. The
  name is kept on the row (`adopted_volume`) and every later lease carries it — the runner mounts an
  adopted volume only when the lease names it. The entry goes once the lease is RUNNING.
- **A live row with no lease** (qits-1592): `V30` reset only QUEUED and PROVISIONING rows, so a row a
  retired runner held RUNNING kept that status with no lease, and no lease event or listing ever
  names it. The lease reconcile (`TargetLeaseStates.stopLeaseless`) writes such a row (ACTIVE,
  TARGET, RUNNING or PROVISIONING, `lease_id` null) STOPPED with `runtimeError` `the container is
  gone: …` once no workspace-daemon has been connected for it for
  `qits.workspaces.target-leases.leaseless-grace` (PT5M), counted in memory from the first pass that
  sees it so (a restart starts the grace again). A connected daemon leaves it alone; a row holding a
  lease is never looked at there. A start no-ops only for a live row that holds a lease, so a
  lease-less RUNNING row starts again and asks for its lease (`recordLease`'s compare-and-swap
  admits it).
- **Stale resolvers** (qits-2091, `control/StaleResolverRefresh`, run by `targethost/StaleResolverSweep`
  every `qits.workspaces.target-leases.resolver-refresh-interval`, PT5M, `off` in the suites). The
  runner decides a lease container's DNS resolvers only at create, so a container created before
  its node's tunnel answered keeps public DNS; qits-system says so as the lease's `resolversStale`.
  One `listLeases` per pass; a RUNNING, stale lease whose row is ACTIVE, TARGET and RUNNING is
  refreshed (`POST /system/api/leases/{id}/refresh`: its `generation` raised, the runner recreates
  the container on the same work volume — files kept, every process in it restarted) **only when
  the slot is idle**: `AgentWorktreeGuard.notIdle`, the recreate gate's busy question without its
  leftover-work one (a live agent whose daemon says `busy`, or cannot be asked, holds it). The
  check and the refresh run inside `AgentService.betweenPasses` — the scheduler's pass lock, under
  which every agent start and turn is said — and the pass then waits there up to
  `qits.workspaces.target-leases.refresh-settle` (PT60S) for the daemon's socket to drop. A busy
  slot is skipped (DEBUG) and asked again next pass; a refresh is one INFO line (row, lease,
  generation, `resolvers stale`); a refusal (409 `LEASE_NOT_RUNNING`) is an INFO and the pass goes
  on. A lease this process refreshed is not refreshed again at the generation the refresh answered
  for `qits.workspaces.target-leases.refresh-cooldown` (PT30M); after it, one still stale there (the
  tunnel was down at the recreate) is refreshed again, idle and under the lock as before.
  Never the delete or recreate path: they purge the volume. The recreated container's daemon
  dials home as after any daemon restart: its disconnect re-starts the agents on reconnect
  (`onDaemonConnection`), and the lease, still RUNNING, moves nothing on the row.
  **The DIRECT leg** (qits-2231), in the same pass and independent of it (it runs with no
  `TargetPlacement` at all): a DIRECT admin container is run with `privateEdge`, and qits-containers
  makes the private edge's swarm VIP its first resolver only at that run, so a recreated edge service
  leaves it on a dead VIP (private names then fall through to the public edge, 421). Each ACTIVE,
  DIRECT, RUNNING row's container is asked `GET …/resolvers` (`ContainerRuntime.resolversStale`,
  empty on unreachable, a refusal or 404, which is never stale); a stale one, idle and under
  `betweenPasses` as above, is recreated by `WorkspaceService.recreateDirectContainerKeepingVolume`:
  a graceful stop, `rm` (volume kept), and `run` with the provision's own arguments
  (`branchParentOf`), no new credential (the row's workspace token rides the spec), the row left
  RUNNING; a stop counted meanwhile wins and the run is not made. A row this process recreated is
  not asked again for the same `refresh-cooldown`. A run that throws marks the row FAILED (its container is
  gone; the volume is kept for the next start), is a WARN, and the pass goes on. Never `removeWorkspaceVolume`.
- **`targethost/LegacyRunnerClients`** gives back, at every boot, the idp clients and tokens of
  kinds `workspaces-runner` and `workspaces-runner-registration`; idempotent, a failure is a WARN.
- **The agent scheduler** asks for a new regular workspace only while no TARGET row waits QUEUED
  (`AgentService.targetCapacity`): qits-system decides who has room, this service only keeps from
  piling up waiting leases.
- **No direct path to any daemon** (qits-812, qits-780): a TARGET row is `NOT_CONNECTED` in
  `DaemonProxyTargets` without asking the runtime; its daemon dials home through the edge.

## The contract with qits-projects: golden masters in, a pact out

Epic qits-546. `HttpRepositoryLookup` makes two calls to qits-projects — `getRepository` behind
`find`/`require`, `listProjectRepositories` behind `listByProject` — and both ends of that contract
are now files rather than prose.

**In: the provider's golden masters.** qits-projects records what it answers per provider state and
publishes the tree as `eu.wohlben.qits:qits-projects-golden-masters`, pinned in the root pom as
`qits.projects-golden-masters.version` (test scope, declared version-less in `service`). It moves
like every internal pin — a qits-maintenance bump on that property, gated here — and
`testing/contracts/GoldenMasters` (service test sources) reads `golden-masters/index.json` off the
classpath. `GoldenMasters.body(state, operationId)` is what the fakes serve now:
`HttpRepositoryLookupTest`'s ordinary answers and `stories/support/StoryPeers`' qits-projects routes
(StoryPeers lays each registered row's id/name/projectId/mainBranch over the recorded repository;
everything else — `archetype: SERVICE`, `backupUrl`, `declared`, the listing's `wrapper` shape — is
the recording's). The deliberately malformed answers in `HttpRepositoryLookupTest` (no name, an
unknown field, a 500, not JSON) stay hand-written: they are what the provider does not say.

**Out: the consumer pact, `pacts/qits-workspaces-service_qits-projects-service.json`.** Consumer
`qits-workspaces-service`, provider `qits-projects-service`: repository names, so a frontend and a
backend of one component stay apart. Pact V4. Three test classes in `service/…/wiring/`:

- `ProjectsContract` — the table, one row per **(trigger, call)**. The trigger is the workspaces
  entry point that reaches qits-projects, named by its openapi `operationId` (or the daemon frame), and
  it is what tells apart the rows that send the identical request. Since qits-1152: `dispatchAgent`,
  `createAgent`, `workspace-daemon:agent-branch-pushed` and `captureWork` (on an `@Operation(hidden =
  true)`, so in no document) — the last also files the ticket, `createWork` in state `a project with
  no work`, with this service's own request body. `createAgentWait` (epic qits-1681) also looks the
  wait's subject up: `getProjectReleaseRequest` in `a project with release requests in every state`
  and `getWork` in `a bug ticket in detail`, through `HttpWaitSubjectResolver`. `createProjectAgentWait`
  (qits-2596) reads the item with `getWork` (id, qualified id, archetype, project) and relays it with
  `reportWorkAgentWaiting` (no `sessionId`). The schedule `AgentService.reconcile` (qits-3007)
  blocks the item of an agent stopped for its provision failures with `setWorkBlocked` in `a
  reported ticket`, falling back to `addWorkComment` in `a ticket with a comment` where the block is
  refused (`HttpWorkItemBlocker`). The schedule `EventTwins.fill` (epic qits-2909, qits-2953) reads
  `listProjects` in `two projects exist` for each project's id and slug (`ProjectSlugs`). The class javadoc traces each one from the call
  site up; renaming an `operationId` renames a trigger in the pact.
- `ProjectsConsumerPactTest` — a real `HttpRepositoryLookup` with the real generated REST clients
  against a pact-jvm mock server, one mock server per row. **A `@QuarkusTest`, by necessity**: the
  reactive REST client refuses to build outside a running application ("needs to be built within the
  context of a Quarkus application with a valid ArC (CDI) context running"), and a hand-rolled client
  would prove a contract for a client that does not ship. It boots the default profile, so no
  `@TestProfile`. It drives pact-jvm's programmatic `runConsumerTest` rather than
  `PactConsumerTestExt`: the extension serves a whole pact from one mock server, which cannot tell
  five identical `GET /projects/api/repositories/{id}` rows apart, and injects that server as a
  method parameter across Quarkus' classloader.
- `ProjectsPactFileTest` — plain JUnit. pact-jvm's writer serialises the table's pact (raw copy in
  `service/target/pacts/`), the test normalises it (interactions sorted by description then state,
  `metadata.pact-jvm` stripped so a library bump is not a contract change, 2-space indent, trailing
  newline) and **compares** it to the committed file. `-Dgolden.update=true` (or
  `QITS_GOLDEN_UPDATE=true`) rewrites it — the provider's switch, through a copy of its
  `GoldenFiles`. It also asserts the references below on every interaction of the committed file.

**Matchers come from the index's `frozen` lists, never from a value's shape**: `ids` → `uuid`,
`instants` → an ISO-8601 regex, `strings` → type, `listFilteredTo` → `minArrayLike(recorded
length)`, every other leaf → type. Every other non-empty array is `minMaxArrayLike(n, n)` against ONE
template merged from all recorded elements, because qits-projects does not guarantee element order;
a leaf that is null in one element and set in another becomes a V4 `type OR null` combined matcher.

**Every interaction carries `comments.references`**: `qits-call` `{app: qits-projects,
operationId}` and `qits-trigger` `{kind, app: qits-workspaces, operationId | event | schedule}` (or
`{kind: ui, app, interaction}`). **pact-jvm 4.6.21 has no DSL for it** — `comment(text)` and the test
name are all its builder offers — but the V4 model's `comments` map is mutable and its writer emits
every key, so `GoldenMasters.interaction` puts the group there directly; no post-processing of the
written JSON. `ProjectsPactFileTest.everyInteractionCarriesBothReferences` is what notices if a
pact-jvm upgrade stops writing it. `trigger` is required: a null one throws.

**Published only on change.** `release.yml` declares one `contracts.pacts` entry per provider
(`qits-events-service`, `qits-projects-service`, `qits-idp-service`, `qits-containers-service`,
`qits-workspace-daemon`, since qits-1481 `qits-system-service`, and since epic qits-1681
`qits-ci-service`), and
qits-ci packages each `pacts/qits-workspaces-service_<provider>.json` as
`eu.wohlben.qits:qits-workspaces-service-pacts-<provider>`, published only when it changed since the
newest published jar — there is no repository-side gate or module anymore; `pacts-jar/` and
`published-tree-changed.sh` are gone. Since qits-1163
`pacts/` also holds `qits-workspaces-service_qits-eventstream-javalib_qits-events-service.json`,
what the eventstream library asks qits-events for this service, written by
`wiring/EventstreamPactTest` from the pinned `qits-eventstream-contracts` kit and declared in
`release.yml` as `qits-events-service`; a library's pact file is three-part, the provider last.

**The other three providers (qits-1149)** are tables of `testing/contracts/ContractRow`s —
`wiring/IdpContract`, `containershost/ContainersContract`, `daemonhost/WorkspaceDaemonContract` —
each bound to that provider's pinned golden masters (`qits.<app>-golden-masters.version` in the root
pom). A table's consumer test runs every live row against a mock server of its own;
`testing/contracts/ConsumerPactFilesTest` compares the committed files, and fails when a pending row
(`.waiting()`, a state the provider has not recorded yet) is recorded after a pin moves — switch it
on then. `wiring/OutboundCallsGuardTest` reads the calls off the code (the REST client interfaces,
`ContainersClient` references in the bytecode, `DaemonAgentClient`'s `AgentDaemon` methods, every
class holding an HTTP client, the oidc config) and fails on one without a row.

**qits-containers, via its client (qits-1163).** `ContainersContract` keeps this service's own rows —
the `workspace` workload, its place and its real launch spec, against qits-containers'
workspace-place recordings — and takes two things from the client's kit,
`eu.wohlben.qits:qits-containers-client-contracts` (test scope, pinned at
`qits.containers-client.version`, the same release as the client): `ContainersClientPact.VIA`, which
stamps `qits-via` (the client's repository, artifact and version) on every interaction through
`ContractTable.via`; and `ClientUsage.scan`, which `OutboundCallsGuardTest` uses to read the
`ContainersClient` calls off `target/classes`. The committed file is compared with the via version
masked, so a client bump alone is no contract change. The file keeps the two-part name, because the
client ships from the provider's own repository. The kit's own fixed rows (the `editor` workload, a
minimal ensure body) are not used: they pact requests this service never sends.

**qits-system (epic qits-1481)** is `targethost/SystemContract`, bound to
`qits.system-golden-masters.version`, its file `pacts/qits-workspaces-service_qits-system-service.json`
(`release.yml`: `qits-system-service`). Every row is live since the golden masters
2026.1023.213531. They are written against the states qits-system records for this tenant (`a
queued workspace lease`, `a running workspace lease`, `an unused workspace work volume`, `a declared
target`). `OutboundCallsGuardTest`'s `PENDING_ROUTES` is the fallback for a row that waits. The runner's
frame golden masters and message pacts (qits-950) went with the runner.

**qits-ci (epic qits-1681)** is `wiring/CiContract`, bound to `qits.ci-golden-masters.version`, its
file `pacts/qits-workspaces-service_qits-ci-service.json` (`release.yml`: `qits-ci-service`), run by
`wiring/CiConsumerPactTest`. One call, `getRun`, from `createAgentWait` (and the pass's retry), in
`a running run` (the `qits` bearer the state records; the answer's `id`, `status`, `createdAt` and
`startedAt` bound — `finishedAt` and `expectedStepDurationsMillis` are null there and read as
absent) and `no run with the given id` (a 404, read by its status, which becomes `subject_error`).
The client is `wiring/CiRuns` on `quarkus.rest-client.qits-ci.url=${qits.ci.url}` (connect 2000 ms,
read 5000 ms), and `qits.ci.url` is provided exactly as `qits.system.url` is: defaulted in
`application.properties` to qits-ci's edge host `https://ci.qits.${QITS_DOMAIN}` (qits-1412), read
from `env.QITS_CI_URL` with no deployer extra behind it.

## Tests

- **App-level config lives in `service/src/main/resources/application.properties`, and the tests
  inherit it.** That file is on the test classpath and Quarkus merges it, so
  `service/src/test/resources/application.properties` holds test-only *overrides* (the test port,
  `flyway…clean-at-start`, the on-disk trees under `target/`) and nothing else. Never
  re-declare a shipped setting such as `quarkus.rest.path` there: the copy is free to drift from
  what ships, and then a green suite proves nothing.
- `OpenApiSchemaExportTest` writes `docs/openapi.yml`
  (`./mvnw -pl service test -Dtest=OpenApiSchemaExportTest`). It runs as a `@QuarkusTest` and indexes
  the test classpath, so a `@Path` resource under `src/test` lands in the committed document unless
  it is `@Operation(hidden = true)` — hence the annotation on `IdentityEchoResource`. The raw Vert.x
  routes and the daemon control socket are in no document; they are not JAX-RS.
- **`mvn verify` passing does not mean the app starts.** Augmentation runs per `@QuarkusTest`
  regardless of packaging, and `FakeRepositoryLookup` is on the *test* classpath — so the suite
  cannot see either a missing `quarkus-maven-plugin` execution or a missing production
  `RepositoryLookup`. Both were invisible here until the jar was actually run. `<packaging>quarkus</packaging>`
  closed the first of those; nothing closes the second, and the native build widened the gap —
  see "the two rules" above for what else only the artifact can tell you.
- `NativeImageContractTest` (one per module) holds the native-image invariants a JVM run *can*
  hold: the shipped datasource being the bare `QITS_RESOURCE_DB_*` contract with no `${user.home}`
  anywhere behind it — the two spellings of "config the binary cannot boot on" this repo paid for,
  `AUTO_SERVER` and a home-rooted file path — every nested record of `QitsConfig` and of
  `CaptureResource`'s payloads present in its `@RegisterForReflection(targets)`, and
  `CaptureCorsRoute` reading an application-owned config key. None of them proves a binary works —
  they prevent the silent re-introduction of what booting one already caught.
- **The suites run on a real postgres they spawn themselves.** Zonky resolves the binaries as
  ordinary Maven artifacts and `EmbeddedPg` starts one child process per surefire JVM — never
  Testcontainers, never a dev service, so the clone-alone no-docker rule survives the move off H2.
  Its port is chosen at run time, which is why the url/username/password are not in any properties
  file: `EmbeddedPgConfigSource` supplies them at ordinal 500, registered through
  `META-INF/services`. Both classes are **copied per module** (`domain`'s `…workspaces.testdb`,
  `service`'s `…workspaces.wiring.testdb`), because sharing them would mean a test-jar dependency
  between two modules that deliberately have none — the same reason the `Fake*` doubles are
  duplicated. **Every (module, datasource) pair names a distinct database** so two suites on one host
  cannot mean the same one.
- **The event bus is dark in `%dev` and `%test`, but its datasource is not.**
  `qits.eventstream.enabled=false` stops publishing and sweeping; Quarkus still opens the connection
  and runs Flyway at boot, so `service`'s `EmbeddedPgConfigSource` supplies the `eventstream`
  datasource's triple beside the `workspaces` one. Without it every run would try to open the
  database a deployment injects, and fail on an unresolvable expression. A test that wants the bus
  real turns it back on for itself against a stub, never against a live qits-events.
- `FakeRepositoryLookup` still wins over `wiring/HttpRepositoryLookup` with no change on your part:
  the latter is `@DefaultBean`, which yields to any other bean of the type. **Keep that annotation.**
  Drop it and the two are an ambiguous dependency — the build fails at `ArcProcessor#validate`, not
  at runtime, and it fails for every test at once. If you ever see the "qits.projects.url is unset"
  warning in a test, a fake is missing rather than broken. Note this is about **injection only**:
  the `@DefaultBean` losing the contest keeps its `@Observes StartupEvent`, so the startup check
  still runs (downgraded to a warning outside `LaunchMode.NORMAL`).
- Deleting a bean is not enough on an incremental build. Removing `UnconfiguredRepositoryLookup`
  left its `.class` in `target/`, and the next `-Dnative` run failed with an ambiguous
  `RepositoryLookup` naming a class no longer in `src/`. `mvn clean` — the symptom names a file you
  cannot find, which is the confusing part.
- `Port already bound: 8081` is settled rather than flaky now: `service`'s test properties set
  `quarkus.http.test-port=0`, so the OS picks and RestAssured is told. It was two failures wearing
  one message — `@QuarkusTest` restarts racing each other for the default test port
  (`migration-plan.md` §9 item 14), and 8081 being where the platform's own npm registry answers on
  the machine this repo is most likely built on. Keep the line; it is a test-only value and belongs
  in that file.
- `TestOrigin.create(dataDir)` builds a real bare origin (master + a diverging feature branch) and
  returns a repo id; pair it with `FakeRepositoryLookup.register`. Where those origins go is
  **`qits.test.origins-dir`, a key no deployment has** — the suite needs somewhere to put a fixture
  git host, and nothing in `src/main` reads it. It is deliberately a **different** directory from
  `qits.workspaces.data-dir`: the service's own tree must not be the tree it fetches from, or a
  suite would prove nothing about the separation. The properties files also set
  `qits.workspace.git.mirror-freshness-ms=0`, because a fixture that changes between two assertions
  must never be served from a window.
- `TestOrigin.recordPushOptions` installs a real `pre-receive` hook on a fixture origin that logs
  each ref with the push options it arrived under, and `pushOptionsFor` reads one back. It is the
  only way to see a `--push-option` from outside the pushing process, and it is what makes "a branch
  create is a quiet push" an assertion about the shipped argv rather than about a constant. Install
  it *after* the fixture commits: it records every push from then on, and the reader takes the first
  line for a ref.
- `TestGit.exec` is how a test runs git in one of those fixture directories. It is a thin static
  helper over `gitmirror`'s `GitCli`, and it replaced `GitExecutor` — a production CDI bean whose
  only remaining callers were tests. `GitCli`'s own properties (the per-line tap, the unterminated
  final line, `GIT_TERMINAL_PROMPT=0`) are asserted in `gitmirror`'s `GitCliTest`, offline and with
  no augmentation, rather than through a `@QuarkusTest` on a bean that only delegated.
- `gitmirror/`'s own suite (`RepoMirrorTest`) is the one that proves the substrate: clone, fetch,
  prune, `ls-remote` answering while the mirror is stale, a branch create and delete arriving as
  pushes, the worktree merge/commit/tag/atomic-push sequence, and a leftover worktree being pruned
  rather than inherited. No Quarkus, no database — 14 cases, about a second. It still covers the tag
  and the atomic push, which no flow in this service uses any more: they are git primitives of the
  substrate, not leftovers of the release door.
- The `Fake*` doubles are duplicated between `domain/src/test` and `service/src/test`. That is
  deliberate and matches the monorepo — the two modules do not share a test classpath.
- **`FakeCredentialCommissioner`'s `isWired()` starts FALSE, and must stay that way for everyone
  else.** A bean in `src/test` is a bean for every `@QuarkusTest` in its module, and the suites pin
  `qits.workspace.domain` empty — so a double that answered wired by default would have every DIRECT
  launch in the suite refused for want of an edge plane (qits-876) and quietly change what dozens of
  unrelated tests are about. `wire()` turns it on (and its client listing with it), `reset()` turns
  it off, and a test class that wires it resets in `@AfterEach` — a class that forgets leaks its
  issuer into whatever runs next. Its TOKEN mint is on by default instead (a TARGET start cannot ask
  for a lease without one); that changes no DIRECT container, because an admin row only mints a token
  where a test installs a `WorkspaceAddressPlanes` mock (`DirectWorkspaceTokenTest`,
  `WorkspaceTargetPlacementTest`, `ReleasedBranchResolutionTest`).
- Integration tests needing real docker, a built `qits/workspace` image and the daemon binary **are**
  in this repo — `Daemon*IT`, tagged `extended`, `DaemonApiGateIT` the largest of them. They
  self-skip (`assumeTrue`) when docker or the image is absent, and `skipITs=true` is the default
  anyway, so a clone-alone `mvn verify` never reaches them. Run them with
  `./mvnw verify -DskipITs=false`. Keep both properties: the default keeps `mvn verify` runnable
  anywhere, and the self-skip keeps a deliberate `-DskipITs=false` from failing on a machine that
  simply has no image.
  - Their image name comes from `-Dqits.workspace.image=`, falling back to
    `localhost:8081/qits/workspace:latest`. The check behind that fallback is `docker image
    inspect`, which **never pulls** — deliberately, and unlike a real launch, where qits-containers
    pulls the pin (see "The workspace image, and who pulls it"). An IT that pulled 3.4 GB to decide
    whether to skip would not be a self-skip.
    Nothing publishes a `latest` tag, so the fallback normally means "skip", and passing a real
    reference is the way to run them:
    `./mvnw verify -DskipITs=false -Dqits.workspace.image=localhost:8081/qits/workspace:<calver>`.
    The fallback is deliberately not a copy of the pin; the release train moves the pin and would
    not move five test literals. It used to be the bare `qits/workspace:latest`, which was a
    hand-built local tag on one machine — the whole disease the pin exists to end, and a spelling
    that must not come back anywhere as a default.

## The story catalogue: the packaged run, and what it documents

`api/TokenValidationBootstrapIT` was the artifact-level integration test the `service` pom's
`native` profile said could not be written yet. It could not, while the deployable refused to start
without a `RepositoryLookup` — a `@QuarkusIntegrationTest` would have failed on the documented
behaviour rather than on a defect. `wiring/HttpRepositoryLookup` replaced that scaffold, so the
address is now something a test profile supplies. It is no longer one IT: it is the first class of a
**story catalogue** under `service/src/test/java/…/workspaces/stories/`, and everything below is
about the whole of it.

**Ten stories, five classes, one launched process.** Every class names
`stories.support.StoryProfile`, because a `@TestProfile` is what failsafe launches a process for and
two profiles would be two qits-workspaces — two boots, two discovery reads and JWKS fetches, two database sets, two
mirror trees, and a diagram whose startup traffic landed in whichever process happened to be
running.

| class | category | what it is about |
| --- | --- | --- |
| `api.TokenValidationBootstrapIT` | authentication | the boot: the discovery read and JWKS fetch, the commission reconcile, the event-bus listener's first calls, and a bearer cut for another audience |
| `stories.creation.WorkspaceProvisionIT` | workspaces | a workspace provisioned end to end, daemon dial included |
| `stories.operations.OperatorReadsIT` | operations | what a live read costs, and what a stored read does not |
| `stories.refusals.MergeDoorRefusalIT` | refusals | four ways not to get through a door, told at `/branches/merge` |

**Every override the profile sets is a RUNTIME key**, including the two that only look like
environment (`QITS_RESOURCE_DB_*`, `QITS_RESOURCE_EVENTSTREAM_*` — spelled as the deployer spells
them, so the shipped `${…}` expressions stay under test). A packaged process cannot be handed a
build-time key; it would silently take the default, which is this repo's own worst bug class.

**It is opted in by NAME, not by `skipITs`.** The root pom keeps `skipITs=true`, because failsafe
has one run per module and flipping it would turn the five docker-backed `Daemon*IT` back on with
it. Run it — and the composed QA pipeline's verify runs it — as a comma list:

    ./mvnw verify -DskipITs=false \
      -Dit.test=TokenValidationBootstrapIT,WorkspaceProvisionIT,OperatorReadsIT,MergeDoorRefusalIT

Adding a story class means adding it there **and** in `.config/qits/userflow-stories`, which is
what that selection is composed from. `-Dit.test` alone still runs the
surefire suites, which is the honest gate; a run that wants only the stories adds
`-Dtest=NoSuchUnitTest -Dsurefire.failIfNoSpecifiedTests=false`.

### The far sides, and why there are three of them

Nothing about a packaged run can be faked with a CDI bean: `FakeGitHostAddress`,
`FakeRepositoryLookup` and `FakeContainerRuntime` are on the *test* classpath and the launched jar
has never heard of them. So every peer is a real listener on loopback, and every one of them
**records**, because a story's evidence for what the service did is the far side's own account of
being asked.

- **`stories.support.StoryGitHost` — qits-githost, over real smart HTTP.** The JDK's `HttpServer`
  shelling `git http-backend` over a project root of bare repositories, at the real
  `/git/<projectId>/<repoName>` route. It has to be real: `ConfiguredGitHostAddress` is what a
  packaged process carries, and `RepoMirror.platformArgv` **refuses to run any http(s) git argv**
  without a machine bearer to hang on `-c http.extraHeader`. It also installs the `pre-receive` hook
  that records push options, which is the only way to see a `--push-option` from outside the pushing
  process — and therefore the only way "the trunk push goes quiet exactly when there is somewhere to
  promote to" is an assertion about the argv that ships.
- **`stories.support.StoryPeers` — qits-projects, qits-containers, qits-platform-idp's outbound
  half, and qits-events**, one stub answering as four and told apart by path prefix. Stateless
  except for the container table (a provision asks whether a container is there, puts one, and later
  lists them) and the file-armed `refuse(prefix)` the registry-outage story uses.
- **`MockIdp` — the idp's inbound half**, serving the discovery document (whose `issuer` every
  bearer's `iss` is checked against, qits-708) and the JWKS the gate validates against. It draws as
  the same node `StoryPeers`' `/idp/*` routes do, because it is the same component.

Both stubs and the git host are started by the **test profile** and read by story methods, which a
launched-artifact run may instantiate in different classloaders — so every recording is a **file**,
and every cursor is taken over that file.

### What the diagrams are, and the four rules that keep them stable

The network section is **observed, never narrated**: `Interactions` records notes only.
`NetworkTaps.restAssured` (the framework ships it now — this repo's hand-copied
`StoryNetworkFilter` was deleted when the catalogue was written) taps what a story sends *into* this
service; the three recordings above supply what it sent *out*; `StoryDaemon` instruments the control
socket by hand, because the framework ships no socket tap and a frame is not a request.

1. **Order is load-bearing and the package names carry it.** `UserflowClassOrderer` sorts by
   fully-qualified class name, so `…workspaces.api` drains before `…workspaces.stories.*` and the
   boot story owns the startup traffic; within `stories`, `creation` < `editor` < `operations` <
   `refusals`. `@UserflowRunsAfter` states the ones that are real dependencies as
   well — `editor` runs after `creation` because the containers-client token the editor's container
   PUT reuses is first minted there.
2. **A cached fetch belongs to whichever story paid for it.** quarkus-oidc-client caches its mint
   for an hour (`StoryPeers` answers `expires_in: 3600` on purpose), so `POST /idp/token` lands in
   the first story that needs the one named client `qits` (epic qits-540 dossier, 'Plan (as of 2026-09-13)', C4) —
   today the workspace provision — and in no story after. Running one class alone inherits the arrow
   and fails its own edge count, loudly, which is the right way for that assumption to break.
3. **An id that reaches a label inside a segment has to be AUTHORED.** `Labels` rewrites whole
   segments it can tell were generated, so a uuid row id scrubs to `{id}` in
   `/projects/api/repositories/{id}` — but the workspace fixture's id also travels *inside* a
   container name (`qits-ws-<label>-<repoId[0:8]>`), where eight hex characters are not a whole
   segment and are not rewritten. That fixture's id is a literal for exactly that reason.
4. **Asynchronous far-side traffic is awaited before the story returns.** The commission reconcile
   runs from a `StartupEvent` observer on its own thread; the boot story polls `StoryPeers`'
   recording for its listing rather than hoping. An edge that lands after the drain is an edge in
   the next story's diagram. **Repeating** background traffic is the same problem with no end: the
   event-stream redial and the catch-up sweep (qits-1153's `AgentWaitListener`) would land in
   random stories at their shipped intervals, so `StoryProfile` sets both to an hour and the boot
   story owns the one call of each.

**`assertEdgeCount` is what every class ends with**, because a count is how an absence is asserted
when the peer itself was legitimately reached — "the refused caller never reached the git host" is
one edge in and none out, and no presence check can say that.

### What is deliberately not covered, and why

- **The bootstrap chain.** `qits.bootstrap.autorun-enabled` is `false` in the profile: its observer
  is async, and the bootstrap await holds the technical process open for its whole chain timeout —
  which is what the workspace story polls to learn the provision is over. It is covered by the
  `@QuarkusTest` suites and by the docker-backed `Daemon*IT`, where a real daemon really runs it.
- **The reconcile's sweep.** Its listing is covered (the boot story); the listing is empty, so no
  credential is ever given back.
- **The container-to-edge credential exchange.** The workspace story runs under a public domain
  (`StoryProfile.STORY_DOMAIN`), reads the workspace token out of the workload spec — the only place
  it exists, and exactly where a container finds it — and then mints its dial bearer directly,
  because there is no edge here and the stub idp's value is no JWT a gate could validate. That the
  token travelled is proved; that it can be exchanged is the edge's own claim.
- **The git host's protection hook and its authorization.** `StoryGitHost` exports what it serves
  unconditionally. Who may push a protected ref is qits-githost-service's suite's question.
- **A landing losing a race.** The lease serialises this flow's own integrates, and staging a
  writer *outside* the flow needs a hook on the far side of a socket from the launched process. It
  is a `@QuarkusTest`'s, with `FakeGitHostAddress.beforeNextPush`.

Every story is **browserless** (an `Interactions` parameter and no `Flow`), so the framework's
transitive Playwright never launches anything and no Chromium is needed to build this module. The
class orderer is installed the one way Quarkus permits — the
`junit.quarkus.orderer.secondary-orderer` line in `service`'s test properties; a local
`junit-platform.properties` hard-fails surefire.

The composed QA pipeline's verify publishes the reports as the docs bundle
`@userflows/qits-workspaces` — once per release-request fold, since per-push CI retired. It **gates**,
like every step of the composed pipeline: a step that did not gate would make the run a verdict
qits-projects' gate matches neither arm of, so there is no way to declare one — qits-ci refuses the
key outright — and a red story holds the fold.

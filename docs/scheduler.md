# Scheduler Specification

**Status:** v1.15 (slices 1–4 of #9 — optional notification delivery implemented; the application credential remains pending)
**Owner:** datapipelines.co core
**Depends on:** [REST API §20](rest-api.md#20-schedules), [Auth](auth.md), [DAG Executor](dag-executor.md), [Metadata DB §4.22–§4.25](metadata-db.md#422-schedules), [Configuration §3.29](configuration.md#329-scheduler-9)
**Design record:** [scheduler design revision](superpowers/specs/2026-09-22-scheduler-design-revision.md) (ratified 2026-09-25) — the why; this page is the what
**Last updated:** 2026-12-23

---

## 1. Purpose

A **schedule** runs a job at the occurrences of a cron pattern in a timezone. In v1 the one job is a **pipeline run**: the schedule names a pipeline and one exact version of it (#786) — never whichever version is current when a run comes due — and passes literal parameter values, plus — since slice 3 — optional per-parameter bindings that resolve on the run's frozen reference time (§2.2). This spec defines:

- when a schedule fires, including across daylight-saving changes (§3);
- what happens to occurrences missed while no instance was dispatching, while a run was still going, or while the schedule was paused (§4);
- what a **run** is, the states it passes through and why it ends where it ends (§5);
- who a schedule runs as and what that identity may do (§6);
- how many scheduled runs execute at once (§7);
- how instances divide the work and how a deploy ends in-flight runs (§8).

A schedule is **not** a versioned artifact. It has no draft or release, is never promoted and is edited in place; its revision number exists only so two people editing it cannot overwrite each other. Nothing about a schedule is exposed over MCP.

---

## 2. Concepts

| Term | Meaning |
|---|---|
| **Schedule** | A named, workspace-owned row: a cron pattern, an IANA timezone, a missed-run policy, and an executor payload (§2.1). Names are folder paths, like pipelines — `finance/daily/revenue` |
| **Occurrence** | One instant the pattern matches, as a UTC instant. Occurrences are computed by ONE function (§3), used by the dispatcher and by every preview |
| **Run** | One attempt to act on an occurrence (or on a Run now). Every run is a row that exists before anything is launched, and it ends in exactly one final state (§5) |
| **Trail** | A run's append-only history: one row per thing that happened to it — recorded, claimed, started, finished, retried for capacity, blocked, updated |
| **Execution** | The pipeline execution a run launched. The run carries its id; the execution's own events stay in the execution record ([REST API §10.3A](rest-api.md#103a-durable-event-record-json)) and are never copied into the trail |
| **Executor** | The component that knows what a payload means. The scheduler stores the payload, validates it through the executor, and passes it back at run time; it never reads a pipeline itself |
| **Blocked** | A schedule that fires nothing until a person unblocks it, because a run's outcome is unknown or the executor refused in a way a person must fix (§5.2) |

### 2.1 The pipeline payload

```json
{ "pipeline": "finance/daily/revenue", "version": 3 }
```

This is payload **schema 2** (`payload_schema_version: 2`, #786; dependency-graph record §24): the schedule pins ONE exact pipeline version, and every run executes exactly that version — never what the pipeline's current-version pointer names when the run comes due. A release, a switch of the pointer or a new draft does not move a schedule; a person edits the schedule to pick another version. The payload may also carry the optional, additive `parameter_bindings` object (§2.2); the pipeline name and the version are the only required keys.

At SAVE (create, and an update that changes the pin) the version must be a positive JSON integer — `"current"` and `"latest"` are refused by name (`400 schedule.validation.payload_invalid`, `details.reason` `version_current_refused` / `version_latest_refused`; a missing version is `version_missing`, anything else `version_invalid`). The pinned version must exist (`400 schedule.validation.target_not_found`, `details.version`) and be one this deployment runs (`400 schedule.validation.target_not_released`): RELEASED everywhere, a DRAFT only where authoring is enabled ([Versioning §7](versioning.md)). The save validates the pin under the pinned pipeline's workspace writer guard and writes under the schedule's revision, so a save racing the discard of the version it pins is ordered: the discard either sees the new pin and refuses (`pipeline.version.pinned`), or commits first and the save then refuses the discarded version (#786 D.3).

At RUN the executor loads exactly the pinned version, and checks its status again — at preparation and once more at launch, with the same policy as the save — refusing a version this deployment no longer runs `not_started` / `version_not_eligible`, blocking (§5). A live schedule's pin protects only its present target: a run's payload is its own frozen copy, so a run queued or prepared on v1 can outlive an edit that repins the schedule to v2, and the now-unpinned v1 can then be discarded through the ordinary lifecycle before that run launches. At launch the status, the body hash and the body that runs come from one read of the version, and a refusal reaches no runner and records no execution. Each run freezes what it actually ran — `{pipeline_id, version, body_sha256}` and, since slice 3, `resolved_parameters` — before it launches. A pinned DRAFT is mutable under its number: if it is edited between that freeze and the launch, the run is refused `not_started` / `version_changed` rather than run on a body nobody reviewed.

**Schema 1 is refused, never upgraded at read time.** Before #786 the payload was `{"pipeline": …, "version": "current"}` (schema 1), which followed the pointer at each run. The upgrade converts every live schema-1 schedule in place at startup, before the scheduler dispatches: the version selector becomes the exact version CURRENT names at that moment, and nothing else changes — bindings, parameters, cron, timezone, missed-run policy and notification settings are untouched ([Deployment §8.2](deployment.md)). A schedule whose pipeline has no CURRENT version refuses the startup instead. Afterwards a schema-1 row can only be one written behind the application's back: update, unblock and Run now refuse it `400 schedule.validation.payload_schema_unsupported` (`details.stored`, `details.supported`), and its runs refuse `not_started` / `payload_schema_unsupported` and block.

A schedule's **parameters** are literal values for the pipeline's declared parameters, checked by the same binder an interactive run uses — at save, again at unblock, and again when each run is prepared. A value that no longer binds (the pipeline's parameters changed) refuses the run and blocks the schedule; it is never silently dropped.

### 2.2 Bindings: TODAY and YESTERDAY

A binding computes ONE parameter's value per run, on the run's **frozen reference time** — the schedule's own logical occurrence time in its timezone, frozen on the run row when it was recorded (never the actual start: a run due 23:55 that starts 00:05 the next day still resolves TODAY to the day it was due for):

| Binding | Value each run gets |
|---|---|
| `{"source": "keyword", "name": "TODAY"}` | The date of the frozen reference instant in the schedule's timezone |
| `{"source": "keyword", "name": "YESTERDAY"}` | The calendar day before TODAY — a calendar day, never 24 hours, so DST's 25-hour fall-back day is one `YESTERDAY` like any other |
| `{"source": "literal", "value": …}` | The value as given, checked by the binder like any literal |

The rules an operator can rely on:

- **Keywords are an exact allowlist** — `TODAY` and `YESTERDAY`, uppercase — matched only inside an explicit `{"source": "keyword"}` binding. A literal STRING `"TODAY"` in `parameters` reaches the pipeline as the string; nothing is ever scanned for magic words.
- **One source per parameter.** The same name in `parameters` and `parameter_bindings` is refused (`400 schedule.validation.binding_conflict`); there is no precedence rule to wonder about.
- **A binding must fit the version.** A bound name the pinned version does not declare, or declares as anything but `DATE`, is refused at save (`400 schedule.validation.binding_invalid` with a `reason`) and — if it stopped fitting after the save — refuses the run `not_started` / `parameters_invalid` and blocks, exactly like a literal that no longer binds.
- **The run's time is not a client field.** A `reference`, `reference_at` or `reference_timezone` key inside the payload or a binding is refused `400 schedule.validation.payload_invalid`; the reference time is minted by the scheduler and frozen on the run.
- **A bound run executes as the system identity exactly as a literal one** — resolution changes VALUES, never the principal (§6).

Each run's detail shows `prepared.resolved_parameters` — the literal map the execution actually launched with, bindings already resolved to dates — beside the frozen `parameters` the schedule holds. A keyword binding is checked structurally at save (the keyword exists, the type fits) and resolved fresh at every run, so a schedule saved on Friday resolves each day's value when it fires.

The execution's `current_date` uses its actual start time in the deployment's `org_timezone`. A delayed run or a schedule in a different time zone can therefore have a `TODAY` binding for a different date.

---

### 2.3 Notification settings (#442)

Each schedule stores recipients as a list (entered comma-separated in the form); an empty list means off. The five event checkboxes are **start, success, failure, unknown, blocked**. Failure, unknown and blocked default on; start and success default off. Addresses are validated and deduplicated server-side, with the configured recipient limit (default 20), one WHATWG valid e-mail address grammar and at most 254 characters. Invalid settings report only a field/index and reason, never an address.

The delivery policy is the owner's 2026-10-03 ruling: start means execution confirmed running, success means successful completion; failure covers `failed`, every `not_started` reason (Could not start), `cancelled` (Stopped — cancelled) and `aborted` (Stopped — instance shut down), each with its own subject. Unknown is never described as a stop; its later reconciled outcome is an update about the same run under the unknown checkbox. Blocked is a separate schedule-level notice only on the actual transition to blocked. No mail for skipped ticks or pause/resume. Manual runs use the same policy.

Recipient addresses are visible only to roles with `schedule.update` (author, workspace admin, super admin and their MCP counterparts). Every other schedule reader sees a count and the event set; details never display addresses. Writing settings uses the existing schedule create/update permissions. Audit rows carry counts/events, never addresses. PUT omission preserves stored settings, including omitted members of a present object (the frozen additive REST contract).

**Delivery (#442b).** Scheduler mail is **off unless `datapipelines.scheduler.notifications.enabled` is `true`** ([Configuration §3.29](configuration.md#329-scheduler-9)); `true` needs the shared mail transport and `datapipelines.auth.base-url`, or startup refuses. The deployment's state is computed, never stored, and every schedule shows it (`notifications.delivery`, [REST §20](rest-api.md#20-schedules)): `on`, or `off` with a reason — `disabled` (the flag), `mail_unconfigured`, or `no_allowlist` (the `development` posture with an empty `recipient-domains` allowlist: nothing sends until a domain is listed; under `hardened` an empty allowlist means no domain restriction). While off, saved settings are kept, nothing is queued and nothing leaves; the form and details say so, and saved settings are never described as delivered.

While on, each transition the schedule's event set selects writes ONE notice — `schedule_notification_events`, [Metadata DB §4.39](metadata-db.md#439-schedule_notification_events) — in the transition's own transaction, beside its trail row, plus one delivery per recipient ([§4.40](metadata-db.md#440-schedule_notification_deliveries)), the address snapshotted at that moment. A run reaches each outcome at most once, so a replayed reconciliation or a duplicate callback writes no second notice. A recipient removed later still receives what was already queued, and a schedule deleted after its notice was queued still sends it; a deleted schedule queues nothing new. A recipient outside a non-empty allowlist is written `failed` / `domain_not_allowed` at once, and more than `backlog-max` pending deliveries writes the rest `failed` / `backlog_full` — visible on the run, never dropped silently.

Notices render the run's target summary and reference timezone frozen at creation, due/start/end times and generic execution reference when known. Older runs with no frozen target omit “Runs”; executor payloads remain opaque. The schedule's name stays live because a rename retains its identity.

The **sender** (the `schedule-notifier` task, every `tick-interval-seconds`, on dispatching instances only — §8.1) claims due deliveries in batches and sends each as **its own message**: `To` is that one address, the subject is `<schedule name> — <state words>` ([Enums §43](enums.md#43-notificationoutcome--what-one-notice-reports-442b)), the plain-text and HTML bodies name the schedule, the run's outcome and its times, and link to `<base-url>/schedules?id=<schedule>&run=<run>`. A body never carries rows, SQL, parameter values, error text, a bearer link or any other address. The `Message-ID` is fixed when the delivery is queued. The sender re-checks the flag and the allowlist at send: a delivery queued while mail was on and sent after it was turned off, or after its domain was narrowed out, ends `failed` with that reason.

| State ([Enums §44](enums.md#44-deliverystate--one-recipients-copy-of-a-notice-442b)) | Meaning | Next |
|---|---|---|
| `pending` | Queued, or due again after a send that provably never reached the relay (connection refused, SMTP 4xx, credentials) | Sent at `next_attempt_at`; after `max-attempts` tries (default 3, waits `retry-backoff-seconds` 30, 120, 600) it is `failed` |
| `accepted` | The relay took the message — not proof it reached an inbox | Final |
| `failed` | Refused (5xx, an address the transport rejects), out of tries, refused at enqueue, or found with mail off / its domain outside the allowlist at send; `last_error_code` says which | Final unless resent |
| `uncertain` | The message may have been sent: the connection failed after the data went out, or an instance died holding the claim (`interrupted`, recovered once the claim is older than the start grace) | **Never retried automatically**, final unless resent |

A person holding `schedule.update` may **resend** a `failed` or `uncertain` delivery ([REST §20.13](rest-api.md#2013-resend-a-notification)): it is queued again under the same `Message-ID`, its tries kept — so a retryable failure after a resend is final. Resending an `uncertain` one warns that the recipient may receive it twice. Each send is a trail row on the run (`notification_sent` / `notification_failed` / `notification_uncertain`, ids and codes, never an address); the resend itself is the person's act and is audited (`schedule.notification_resent`, [Auth §10](auth.md#10-audit-log)). The run dialog's **Notifications** table lists the run's deliveries and offers the resend ([UI Screens §4.20](ui-screens.md#420-schedules)); addresses there follow the same rule as the settings.

## 3. Occurrences and the DST rule

Patterns are **five-field Unix cron** — `minute hour day-of-month month day-of-week`. A six-field (seconds) pattern is refused; so is the library's disabled pattern `-`. The timezone is an **IANA region id** (`America/New_York`); a fixed offset (`+02:00`) is refused, because it cannot follow a region's daylight-saving rules.

The pattern is matched on the **local wall clock** of the timezone, and each matching local time becomes a UTC instant by these rules:

| Local time | Becomes |
|---|---|
| Ordinary | The one instant it names |
| Inside a **spring-forward gap** (it never happens on the clock) | The first instant after the gap — the transition itself. A daily job never silently skips a day |
| Inside a **fall-back overlap** (it happens twice) | Its **first** pass only, for every pattern — an hourly job does not run twice in the repeated hour |
| Several local times mapping to one instant (e.g. `*/15 2 * * *` across a whole gap) | One occurrence |

Measured in America/New_York (the unit suite's cases; the library's own cron evaluation, which the scheduler does not use for timing, is shown for contrast):

| Pattern | Day | This scheduler | The library alone |
|---|---|---|---|
| `30 2 * * *` | 2026-03-08 (spring forward) | once, 03:00 EDT (07:00Z) | skips the day |
| `30 1 * * *` | 2026-11-01 (fall back) | once, 01:30 EDT | once |
| `*/30 1 * * *` | 2026-11-01 (fall back) | twice — 01:00 and 01:30 EDT | four times |

`GET /schedules/preview` ([REST API §20.3](rest-api.md#203-preview-a-pattern)) shows the next occurrences of any pattern with their local time and offset, from the same function, before anything is saved.

**Save-time guards.** A pattern whose consecutive occurrences come closer than `datapipelines.scheduler.min-interval-seconds` (default 300 s) anywhere in the 14 days after the save is refused (`schedule.validation.interval_too_short`). The 14-day horizon covers every weekday twice; a pattern whose only tight pair straddles a month end beyond it is not caught, and the per-workspace cap (`max-schedules-per-workspace`, default 100) still bounds it.

---

## 4. Missed occurrences, overlap and Run now

A dispatcher tick (§8) records what fell due since the schedule's `next_due_at`. What it records depends on how late it is and on the schedule's **missed-run policy**:

| Situation | Recorded |
|---|---|
| Due, and the tick is within `lateness-seconds` (default 600) of it | A `queued` run (`origin = cron`) |
| Several were due — an outage, or no dispatching instance — under `skip` (the default) | ONE `skipped` / `missed` summary row for everything before the latest, however many; the latest still runs if it is within its lateness window, else it joins the summary |
| The same, under `latest` | The latest missed occurrence runs once (`origin = catch_up`) if it is at most `catch-up-max-age-seconds` (default 24 h) old; the rest are summarized as missed |
| Due while a run of the schedule is still queued, starting or running | `skipped` / `overlap` — at most one active run per schedule, across every instance |
| Due while the schedule is paused or blocked | Nothing. Paused and blocked time is not "missed": resume and unblock recompute `next_due_at` from now |
| Due while the workspace is deactivated | Nothing while deactivated; on reactivation the backlog is handled as an outage, by the policy |

Editing a schedule's pattern or timezone also recomputes from now — the old pattern's occurrences are not missed.

**Run now** ([REST API §20.12](rest-api.md#2012-run-now)) records a `manual` run with the request time as its reference time. It runs like any other run — as the system identity (§6), through the same capacity and admission — and is allowed on a paused schedule (a person asked for it), refused on a blocked one (`409 schedule.blocked`) and refused while another run is active (`409 schedule.run.overlap`). It is not a retry: re-running an occurrence whose outcome was unknown is deliberately not offered, because a new execution may repeat effects.

---

## 5. Runs: states and reasons

A run is admitted by a worker: capacity first (§7), then the executor prepares it (loads the pinned version, checks the parameters, freezes the snapshot), then the start is **claimed** — a conditional write that only one worker can win — and only then launched. That order is what makes the states below honest: nothing is ever launched without a committed claim, and a claim is never made without capacity.

| State | Reasons | Meaning |
|---|---|---|
| `queued` | — | Recorded, waiting for admission |
| `starting` | — | Claimed; the launch is in progress |
| `running` | — | The execution's record exists |
| `succeeded` | — | The execution succeeded |
| `failed` | `execution_failed` | The execution failed (a node failure or the execution timeout) |
| `cancelled` | `cancelled` | Someone cancelled the execution |
| `aborted` | `shutdown` | An instance shut down under it (§8.2). An execution record that reads ABORTED with an UNREADABLE abort payload (#336) records `aborted` with NO reason: the record proves the run ended by abort, only the reason is lost — the executor logs `scheduler.outcome_evidence_unreadable`, and `unknown` (which blocks) would overstate what is uncertain |
| `unknown` | `instance_lost`, `start_unconfirmed`, `start_failed`, `execution_missing`, `outcome_unreadable` (#336) | Nobody can say whether its work happened: its instance died mid-run; a claim whose execution never appeared; a launch that threw; a running execution whose record vanished; an ABORTED execution whose `error_json` — the place the sweeper's `instance_lost` marker lives — cannot be read, so "not instance_lost" cannot be concluded. **Blocks the schedule** |
| `not_started` | `capacity`, `executor_unavailable`, `pointer_null` (schema 1 only — history), `version_not_eligible`, `payload_schema_unsupported`, `target_not_found`, `payload_invalid`, `parameters_invalid`, `version_changed`, `workspace_inactive`, `authority_refused`, `start_refused`, `snapshot_unresolved`, `record_unwritable` | Definitively never started — nothing ran. `snapshot_unresolved` is the bindings fail-closed refusal (#269): a schedule with `parameter_bindings` whose frozen snapshot carries no resolved map — a rolling deploy between prepare and start — is never launched on its raw parameters, and does not block |
| `skipped` | `missed`, `overlap`, `schedule_paused`, `schedule_blocked`, `schedule_deleted` | By policy; never attempted |

### 5.1 Not started means nothing ran

A scheduled launch **fails closed**: the execution may begin only after its `RUNNING` record is written, under an id minted at the claim. So a launch that could not write its record is `not_started` / `record_unwritable` — no node ran — rather than a run in an unknown state. Every `not_started` run still has its trail, which says why. The barrier is now trivially true of the wire too (#306): the RUNNING row is committed before the first frame leaves the emitter, so the every-surface assumption "an id that reached a client resolves" holds for the scheduled path and the interactive ones alike. The insert itself is bounded (`datapipelines.executor.lifecycle-write-timeout-seconds`, #311): a past-bound insert is the same `recorded = false` refusal — fail-closed here, a WARN on the interactive paths. The start barrier waits 30 s for the row, so boot refuses a bound above 25 s (#325, [Configuration §3.2](configuration.md#32-executor)): past it the barrier would give up first and the run would end `unknown` instead of `record_unwritable`. A past-bound insert may still land once the database answers; the refused run has no terminal event, so that RUNNING row is reaped by the stale sweep as ABORTED `pipeline.execution.instance_lost` beside the run's `record_unwritable` trail — stated, not fixed: the interactive paths order their terminal write behind such an insert ([DAG Executor §10.1](dag-executor.md#101-how-an-emitted-event-becomes-durable-266)), but a refused scheduled run has no terminal write to order.

### 5.2 What blocks

`unknown` always blocks: a scheduler that fired again after an unknown outcome could run a non-idempotent load twice. Most executor refusals block too, because a person has to fix something — the pinned version is no longer one this deployment runs (`version_not_eligible`; before #786, a pointer with nothing to follow was `pointer_null`), it is gone (`target_not_found`), the saved payload or parameters no longer validate, its payload is in a schema the executor no longer runs (`payload_schema_unsupported`), the system identity was refused (`authority_refused`), the launch path refused before recording (`start_refused`), or no executor is registered under the run's id (`executor_unavailable`).

Four do **not** block, because nothing about the schedule is wrong: `capacity` (the instance was busy), `record_unwritable` (the metadata database refused one write), `workspace_inactive` (a reactivated workspace is handled as an outage) and `version_changed` (a draft edited between preparation and launch; the next occurrence prepares afresh).

A block names its cause (`blocked.reason`) and the run that caused it (`blocked.run_id`); the first cause is kept until a person unblocks. **Unblock** re-validates the saved payload and parameters, then recomputes `next_due_at` from now; resume never clears a block.

### 5.3 A late truth about an unknown run

An `unknown` run is watched for 24 hours. If its execution later reports a real terminal — a worker that was stalled, not dead, finished after all — the SAME run is updated to that state and its trail gains `updated_after_unknown`. The schedule stays blocked: an answer arriving late is information for the person, not permission to resume.

---

## 6. Who a schedule runs as

A schedule fires as the **system identity** — the one `System` account every deployment provisions ([Auth §4.5](auth.md#45-the-system-service-account-r7)) — never as the person who created it. So a creator who is demoted to viewer, removed from the workspace or deactivated does not stop their schedules, and a schedule never gains or loses power when its creator's role changes.

The system identity holds exactly five permissions: in every workspace `pipeline.read`, `pipeline.execute`, `execution.read` and `lake.append`; and, as the instance with no workspace, `lake.maintain` alone, which no person, role or key can hold (#957, [Auth §4.5](auth.md#45-the-system-service-account-r7)). A lake-writing pipeline additionally requires `lake.append` when its schedule is created or updated; launch checks the system actor’s own authority. It holds no role, no instance permission and no credential: there is no API key, no session and no password for it, and a request that tried to present it is refused. Every launch still ASKS for `pipeline.execute` — a scheduled run is not exempt from permissions because it is internal.

What people may do (auth.md §7.6): every member **reads** schedules (a promoter through the promoter lens — the list pages over the schedules the lens admits, read in keyset windows so a create or delete between two windows neither duplicates nor drops a visible one, #257, #277); authors, workspace admins and super admins **create, edit, pause, resume, unblock, delete and Run now**. Executions a schedule fired are visible to every member with `execution.read`, not only to their executor — visibility, not ownership: cancelling one still needs `execution.cancel_all`.

Isolation is per workspace: a schedule, its runs and the pipeline it names all belong to one workspace, and an id from another answers `404`.

---

## 7. Capacity and budget

At most `datapipelines.scheduler.max-concurrent-runs` (default 4) scheduled executions run at once **per instance**. The limit is taken before the start is claimed; a run that finds no slot is retried every 30 seconds within its lateness window, each retry on its trail and counted (`datapipelines.scheduler.capacity.retries`), and ends `not_started` / `capacity` when the window closes. The instance-wide execution ceiling (`datapipelines.executor.max-concurrent-executions-per-instance`) still applies on top, shared with people's runs.

A scheduled execution has the instance's ordinary execution timeout (`datapipelines.executor.execution-timeout-seconds`) and asks for the maximum result TTL (`datapipelines.result.ttl-max-seconds`). A scheduled pipeline's durable output is what it writes to its targets; its caller result, if any, is inspection material that expires within the hour.

---

## 8. Instances, deploys and failure

### 8.1 One dispatcher, any number of instances

Every instance serves the schedule REST routes. An instance with `datapipelines.scheduler.enabled: true` also dispatches; `false` is **API mode** — it runs no scheduler task, so it never sends scheduler mail (§2.3's sender runs only on dispatching instances). Among dispatching instances there is ONE dispatcher: the tick is a single cluster-wide task, and each tick locks the due schedules it handles, so two instances never record the same occurrence twice and never launch one occurrence twice (an occurrence is a unique row, and a start claim is a conditional write). Run tasks are spread over the dispatching instances' worker threads (`threads`, default 3: with the managed lake enabled it must be at least `datapipelines.lake.admission.max-concurrent-maintenance` + 2, §8.5); a worker holds a thread only while it admits and launches, never for the pipeline's runtime.

If an instance dies, its in-progress tasks are revived elsewhere after six missed heartbeats (`heartbeat-interval-seconds`, default 30 s). A revived task never launches again: it finds the claim, and either the execution exists (the run is `running`) or it does not (the run is `unknown`, and the schedule blocks).

### 8.2 Deploys and shutdown

For notification activation on a mixed-version fleet and rollback to an image predating V51's trail kinds, follow [Deployment §8.3](deployment.md#83-upgrade-procedure-recommended) and [§8.4](deployment.md#84-rollback).

On shutdown the instance first stops admitting — a run not yet claimed stays `queued` and is picked up by another instance or after restart — then waits up to `shutdown-wait-seconds` (default 5) for launches in progress to reach "started", and only then do the local executions drain. A scheduled execution cut off by the drain ends `aborted` / `shutdown`: a conclusive outcome that does not block. Under `skip` that occurrence does not run again.

The drain can need 20 seconds, and the admission gate's wait up to 15 more. A container runtime whose stop grace is shorter (Docker's default is 10 s) kills the process first; the executions it cut off then end as lost instances, which the scheduler records as `unknown`, blocking. The shipped `deploy/compose.yml` gives the application container a stop grace period of 50 s, and the Helm chart's `terminationGracePeriodSeconds` matches (#251, #277). The arithmetic, at the configured maximum: the admission wait (at most 15 s) + the drain (20 s) + Tomcat's graceful shutdown (10 s) = 45 s, plus Helm's 5 s `preStop` sleep = 50 s — at 40 s the three scheduler phases alone reached 40 under Helm and left Tomcat nothing ([Deployment §8.3.2](deployment.md#832-kubernetes-pod-lifecycle); `ShutdownGraceArithmeticTest` pins it).

### 8.2A The installed settings (#1363)

A dispatching instance starts polling after it has read the settings held in PostgreSQL and recorded its first status. While
it cannot confirm the settings it runs ([Deployment §6.2](deployment.md#62-multi-instance-horizontal-scaling-production)),
a worker that takes a run which needs a managed setting puts it back for 10 seconds, before it asks for capacity and
without claiming the run; every other run goes on. When the instance finds a settings history it must not go on with, its
admission gate closes for good, for every run. The gate reads that decision itself at each delivery, so nothing starts after
it, a revived delivery is not examined, and a refused run stays `queued` without an attempt counted. The rest follows on a
thread of its own: polling stops, launches in progress get the wait of §8.2, and running executions are cancelled. The system
jobs of §8.5 do not pass the gate; they end when polling stops. Only a restart opens the gate again. Its queued runs are taken
by the other instances.

### 8.3 Watching it

Metrics ([Observability §4.1](observability.md#41-metric-naming)): `datapipelines.scheduler.occurrences{outcome}`, `datapipelines.scheduler.runs.finished{state}`, `datapipelines.scheduler.capacity.retries`, `datapipelines.scheduler.runs.in_flight` and the notices' `datapipelines.scheduler.notifications.{sent,failed,uncertain}`. Log events: [Observability §3.4E](observability.md#34e-the-scheduler-events-9) — `scheduler.schedule_blocked` is the one that needs a person. There is no scheduler health component: an API-mode instance never starts the scheduler, and a stalled dispatcher is not a reason to restart a pod.

### 8.4 The page

People manage schedules on the **Schedules** page (`/schedules`, in the rail's Operate group — [UI Screens §4.20](ui-screens.md#420-schedules), slice 2). The rail's Schedules item lands on the **Schedules home** (`/overview/schedules`, [UI Screens §4.20a](ui-screens.md#420a-schedules-home-584), #584) — the workspace's schedules counted by condition and by how each one's latest run ended, what fires next and what changed last, all from one read of the same §20.1 list through the reader's lens — and its View all opens this page. It adds nothing to this spec: every read and every write it makes is a call to [REST §20](rest-api.md#20-schedules) with the person's session, so what the page can do is exactly what §20 and [Auth §7.6](auth.md#76-operation-matrix--the-permission-catalog-authoritative) allow — every member reads, authors and admins write, a hidden button is never the authority. What it shows is this spec made visible: the next five occurrences as §3's function computes them, a blocked schedule's reason (§5.2) beside **Unblock**, and a run's history with its trail and — for a reader who may read executions — the execution's own messages merged in time order (the design revision's R10). Its preview of a pattern is §20.3, the same function the dispatcher uses. Elsewhere in the UI the same truth is pre-read before the fact: the pipelines explorer's **discard dialog lists the schedules that run the pipeline** (the Usage tab's by-target read, [UI Screens §4.3d](ui-screens.md#43d-lifecycle-verbs--the-two-workspaces-102-the-explorers-legs-retired-by-401-and-398), #273) — a discard succeeds, and each listed schedule then blocks at its next run per §5.2 (`pointer_null`, `target_not_found`) until it is repointed or deleted.

### 8.5 System jobs

Another module's internal work runs on this queue without knowing db-scheduler (#957). It declares a bean of one of two
types, and the scheduler's auto-configuration builds its task in `SchedulerTasks.kt`, still the only place a task is
defined:

- **`KeyedSystemJob`**: one durable task instance per KEY. `run(key)` answers `Done` (the instance is removed) or
  `AgainAt(instant)` (the same instance comes again then). Instances are enqueued and moved through
  **`SystemJobQueue`**: `enqueueIfAbsent(job, key, at)` enqueues unless the instance exists (one per job and key,
  cluster-wide); `move(job, key, at)` moves a QUEUED instance and answers false, changing nothing, for one that is
  running or absent. Queued instances are handed out in due-time order.
- **`RecurringSystemJob`**: `run()` every `fixedDelay` after the previous run ended, on one instance at a time
  cluster-wide; a run still going when the next is due makes that one skip.

The library stays inside this module: a module that declares a job compiles against the scheduler, not against
db-scheduler. The managed lake's `lake-maintenance` task is the first keyed job
([Lake §11](lake.md#11-maintenance-runs)): one instance per table, each run on the thread that took it, which is why
`threads` must leave two threads beyond `max-concurrent-maintenance` (one for the maintenance planner, one always free
for the dispatcher, the reconciler and the notifier); the boot refuses a smaller value
([Configuration §7](configuration.md#7-config-validation)).

---

## 9. Not in slice 1

- ~~**The Schedules page.**~~ Delivered by slice 2 — §8.4.
- ~~**Notifications.**~~ Settings delivered by slice 4 part a, delivery by part b — §2.3.
- ~~**Parameter bindings** (values computed per run, e.g. "the day before the occurrence").~~ Delivered by slice 3 — §2.2.
- **An application credential.** Slice 1's routes are session-only; organizations that offer scheduling to their own customers call them from a backend with a management credential in slice 5.
- **Background one-time runs** of a pipeline — slice 6.

---

## Appendix A: Change Log

| Date | Version | Author | Change |
|---|---|---|---|
| 2026-12-23 | v1.15 | configuration refresh (#1363) | New **§8.2A**: polling starts after the first read of the installed settings, a run that needs a managed setting waits while they cannot be confirmed, and an incompatible history closes the admission gate, at the moment it is found, until a restart. |
| 2026-11-14 | v1.14 | 957 (#957) | §6: the system identity holds five permissions, `lake.maintain` only with no workspace. §8.1: `threads` default 2 → 3. New **§8.5 System jobs**: `KeyedSystemJob`, `RecurringSystemJob` and `SystemJobQueue` (enqueue-if-absent, move a queued instance only); the lake's `lake-maintenance` task is the first; threads ≥ maintenance slots + 2. |
| 2026-11-12 | v1.13 | 325 (#325) | §5.1: the lifecycle-write bound is capped at 25 s below the 30 s start wait (else a fail-closed run ends `unknown`, not `record_unwritable`); a refused run's late RUNNING insert is reaped by the stale sweep beside its `record_unwritable` trail — stated, not fixed. |
| 2026-11-11 | v1.12 | #786 U2 schedules pin exact versions | §1, §2.1: payload schema 2 — `{"pipeline", "version": <int>}` pins one exact version; `current`/`latest` refused by name; the pin is validated at save under the pinned pipeline's workspace guard (eligible: RELEASED, or DRAFT where authoring is enabled); a stored schema-1 payload is refused `payload_schema_unsupported`, never upgraded at read time; the upgrade converts live schema-1 schedules in place (only the version selector changes). §5: `not_started` gains `version_not_eligible` and `payload_schema_unsupported` (both block); `pointer_null` is schema-1 history. Round 7: the launch re-checks the pinned version's eligibility on the same read as the body (a prepared copy can outlive a repin and the old version's discard); the conversion pins each queued run to ITS OWN pipeline's CURRENT. |
| 2026-11-05 | v1.11 | 799 (#799), ruling (c) | §6 adds lake append to the system actor’s fixed permission set; lake-writing schedule saves also require the caller’s lake append permission. |
| 2026-10-25 | v1.10 | 442c (#442) | §2.3: notices use the run’s frozen target and reference timezone with known due/start/end and execution reference. §8.2: activation and rollback pointers. |
| 2026-10-24 | v1.9 | 442b (#442) | §2.3: scheduler notification mail is delivered — off unless enabled (computed `on`/`off` + reason), one notice per selected transition written with it, one message per recipient with a fixed Message-ID, the four delivery states with bounded retries for provably-unsent sends only, `uncertain` never retried, re-checks at send, the resend (REST §20.13). §8.1: API mode sends no mail. §8.3: the three notification counters. §9: notifications struck through. |
| 2026-10-19 | v1.8 | #584 | §8.4: the rail's Schedules item lands on the Schedules home (`/overview/schedules`, UI Screens §4.20a); the explorer at `/schedules` is its View all. No behaviour of the scheduler changes. |
| 2026-10-03 | v1.7 | 442a (#442) | Saved schedule notification settings: recipients and five event choices, validated and shown by role; omitted PUT settings preserved; mail remains off pending part b. |
| 2026-09-30 | v1.6 | lane 336 (#336 D6) | §5's tables: `unknown` gains the `outcome_unreadable` reason (an ABORTED row whose `error_json` — where the sweeper's `instance_lost` marker lives — is unreadable; blocks, because "not instance_lost" cannot be concluded), and `aborted` states the unreadable-payload case (state `aborted`, no reason — the record proves the abort; `unknown` would block an outcome that IS known). The executor logs `scheduler.outcome_evidence_unreadable` (observability §3.4E). Reasons are strings, not a closed enum (enums §24); no migration — the V38 CHECK constrains `state`, never `reason`. |
| 2026-09-28 | v1.5 | 301 (#273) | §8.4: the pipelines discard dialog pre-reads §5.2's consequence before the fact — it lists the schedules whose target names the pipeline (the Usage tab's by-target read, UI Screens §4.3d), because the discard succeeds and each of them then blocks (`pointer_null` / `target_not_found`) at its next run. No scheduler code, route or query changed. |
| 2026-09-28 | v1.4 | 286 (#277) | §8.2: the stop grace is 50 s in both shipped files, with the arithmetic at the configured maximum (admission ≤ 15 + drain 20 + Tomcat 10, + Helm's 5 s preStop); at 40 s Tomcat had nothing left under Helm. §6: the promoter's list reads its windows by keyset (`ScheduleRepository.listLiveAfter`): a create or delete committing between two windows of one walk can no longer duplicate or drop a visible row. |
| 2026-09-27 | v1.3 | #280 | §2.1: a SAVE whose pipeline has no current version to follow is refused `400 schedule.validation.target_not_released` (§13.19's new row — it was `payload_invalid` / `pointer_null`, one code shared with the shape refusals); the run side's `pointer_null` refusal and block are untouched. The form names the absence at pick time with the same words (UI Screens v1.79). |
| 2026-09-26 | v1.2 | scheduler lane 3 (#9) | §2.1: the payload's optional additive `parameter_bindings` key and the snapshot's `resolved_parameters`. New **§2.2 Bindings**: the two keywords on the frozen reference time (the schedule's zone, its logical occurrence day — not the actual start), the calendar-day YESTERDAY, the exact allowlist, the one-source rule, binding fit and blocking, and what the run detail shows. §9 records bindings as delivered. |
| 2026-09-26 | v1.1 | scheduler lane 2 (#9) | §8.4 **the page**: the Schedules page (UI Screens §4.20) is a client of REST §20 and nothing more — what it shows (the next five, the blocked reason beside Unblock, a run's merged messages) is this spec made visible. §9 records the page as delivered. |
| 2026-09-25 | v1.0 | scheduler lane 1 (#9) | Initial spec for slice 1: occurrences and the DST rule, missed/overlap/Run now, run states and reasons with what blocks, the system identity, capacity, one dispatcher across instances, shutdown. Written from the ratified design revision and the shipped code. |

# Enumerations Reference

**Status:** v1.97 (living document — updated as enums evolve)
**Owner:** datapipelines.co core
**Purpose:** Single source of truth for every enum value used across the system. Prevents spelling drift across specs and across the codebase.

---

## How to use this document

- Every enum used in datapipelines.co is cataloged here.
- Specs may inline enum values for readability, but this document is the **authoritative reference**.
- If a value appears in code or a spec that doesn't match this document, the spec/code is wrong.
- When adding a new enum value: add it here first, then propagate to specs and code.
- Values are **additive-only** per the stability promises in individual specs.
- Each enum has exactly ONE authoring spec (see the cross-reference table). Other specs are consumers.
- Values marked **(reserved)** are registered for future use — they MUST NOT appear in generated code or be accepted by validators in v1.

### Case & serialization convention

The strings cataloged here are the **wire values** — what appears in JSON payloads, exactly as written (case included). Kotlin enum classes use UPPER_SNAKE_CASE constants with an explicit mapping to the wire value:

```kotlin
enum class WriteMode(@JsonValue val wire: String) {
    REPLACE("replace"),
    APPEND("append");

    companion object {
        @JsonCreator @JvmStatic
        fun fromWire(v: String) = entries.firstOrNull { it.wire == v }
            ?: throw IllegalArgumentException("Unknown WriteMode: $v")
    }
}
```

Where the cataloged value is already UPPER (`DQL`, `POSTGRES`, `SUCCESS`), wire and constant coincide. Never rely on default `Enum.name` serialization for lowercase/kebab/snake wire values — the explicit `@JsonValue` mapping is mandatory so the catalog string stays the single source of truth.

---

## 1. `LogicalType` — canonical data types

**Source:** [Type System §3](type-system.md#3-canonical-types-v1)
**Used by:** every spec — this is the foundational type vocabulary.

| Value | Wire | Description |
|---|---|---|
| `NULL` | `null` | All-null column; type could not be inferred |
| `BOOLEAN` | `boolean` | Two-valued logic: true / false / null |
| `INTEGER` | `number` | Exact integer, int32 range (≤ 2^31 − 1) |
| `BIGINTEGER` | `string` | Exact integer, int64 range (≤ 2^63 − 1). Exceeds IEEE 754 double safe integer range. |
| `DECIMAL` | `number` | Numeric with precision ≤ 15. Scale present = exact origin; scale omitted = approximate origin (REAL → `DECIMAL(7)`, DOUBLE → `DECIMAL(15)`) — see [Type System §3.4](type-system.md#34-why-realdouble-collapse-into-decimal) |
| `BIGDECIMAL` | `string` | Numeric with precision > 15 (or unbounded — precision omitted) |
| `STRING` | `string` | Variable-length text. Includes source UUIDs, JSON, XML, enums, intervals. |
| `BINARY` | `string` (base64) | Variable-length bytes |
| `DATE` | `string` (ISO 8601 date) | Calendar date, no time |
| `TIME` | `string` (ISO 8601 time) | Time of day, no date, no timezone |
| `TIMESTAMP` | `string` (ISO 8601 datetime, UTC) | Date and time, normalized to UTC on ingest |

**Excluded from `parameters` declarations:** `NULL` (only the other 10 may be parameter types).

---

## 2. `NodeType` — pipeline node SQL category

**Source:** [Pipeline Contract §4.6](pipeline-contract.md#46-field-reference)
**Used by:** pipeline-contract, dag-executor.

| Value | Description |
|---|---|
| `DQL` | Data Query Language — `SELECT`. Produces a ResultSet. May have an `output` block (tempdb / caller / datasource). |
| `DML` | Data Manipulation Language — `INSERT`, `UPDATE`, `DELETE`, `MERGE`. Produces a row count. No `output` block. |
| `DDL` | Data Definition Language — `CREATE`, `ALTER`, `DROP`, `TRUNCATE`. Produces success/failure. No `output` block. |
| `PIPELINE` | Executes another pipeline as a child execution (pipeline composition). Carries a `pipeline` ref `{name, version}`, never `source`/`template`; may carry an `output` block only when the pinned child has a caller node ([Pipeline Contract §4.9](pipeline-contract.md#49-json-structure-pipeline-node), §8.5). |
| `CALCULATOR` | Evaluates a catalog calculator and writes ONE typed value — or, on a multi-output kind (121), a named set of them — into the execution Context. Carries `kind`, `inputs` and `context_key` (single) or `context_keys` (multi — never both, never neither), never `source`/`template`/`output` — it runs no SQL and produces no table ([Pipeline Contract §4.10](pipeline-contract.md#410-json-structure-calculator-node), [Calculators](calculators.md)). |
| `SCRIPT` | Evaluates a pinned `jsonata`/`javascript` template as a pure function over staged data and the Context. Carries `template`, `inputs`, `output` (`row`/`table` modes) or `context_key` (`value` mode) and `strict`, never `source` — tempdb-only by construction ([Pipeline Contract §4.12](pipeline-contract.md#412-json-structure-script-node), [DAG Executor §6.3](dag-executor.md#63-behavior-by-node-type)). |

**Reserved for future:** `EXPRESSION`, `HTTP` (non-SQL node types — see [ROADMAP](ROADMAP.md)).

---

## 3. `OutputTarget` — where a node's ResultSet goes

**Source:** [Pipeline Contract §4.7](pipeline-contract.md#47-output-block-reference)
**Used by:** pipeline-contract, dag-executor, staging.

| Value | Required fields | Description |
|---|---|---|
| `tempdb` | `table` | Stage ResultSet into in-memory tempdb table for downstream nodes to query. |
| `caller` | (none) | Return ResultSet as the pipeline's result. **Default when a DQL node omits its `output` block.** A DML node must declare its output explicitly (§4.4 of the Pipeline Contract). At most one node per pipeline may resolve to `caller`; zero is legal (pure write-back pipelines emit no `data_ready`). |
| `datasource` | `datasource`, `table`, `mode` | Stream ResultSet to an external datasource's table. |
| `discard` | (none) | DML nodes only (#1034, [Pipeline Contract §4.4](pipeline-contract.md#44-json-structure-dml-node)): the statement's write is the node's only effect; no rows are staged or returned. |

**Reserved for future:** `kafka`, `s3`, `email`, `webhook` (see [ROADMAP](ROADMAP.md)).

---

## 4. `WriteMode` — for `output.target: "datasource"`

**Source:** [Pipeline Contract §4.7](pipeline-contract.md#47-output-block-reference)
**Used by:** pipeline-contract, dag-executor.

| Value | Description |
|---|---|
| `replace` | TRUNCATE (or DELETE) + INSERT in one transaction |
| `append` | INSERT only; existing rows preserved |

---

## 5. `Dialect` — supported source database dialects

**Source:** [Type System §5](type-system.md#5-source-to-canonical-mapping-tables) (single authority)
**Used by:** datasources (driver dispatch), templates (template targets a dialect), pipeline-contract (validation: template dialect must match datasource dialect).

| Value | JDBC driver |
|---|---|
| `POSTGRES` | `org.postgresql:postgresql` (bundled) |
| `ORACLE` | `com.oracle.database.jdbc:ojdbc11` (optional `-Poracle` profile) |
| `MSSQL` | `com.microsoft.sqlserver:mssql-jdbc` (bundled) |
| `MYSQL` | `com.mysql:mysql-connector-j` (optional `-Pmysql` profile) |
| `H2` | `com.h2database:h2` (bundled; also used for staging) |
| `DUCKDB` | `org.duckdb:duckdb_jdbc` (bundled) |
| `SQLITE` | `org.xerial:sqlite-jdbc` (bundled) |
| `LAKE` | `org.duckdb:duckdb_jdbc` (bundled) — object storage read in place (Parquet/Iceberg); DuckDB is the engine, with a different §5.6 posture from `DUCKDB`. See [Datasources §4.1](datasources.md#41-dialect-catalog). |

**Reserved for future:** `SNOWFLAKE`, `BIGQUERY`, `REDSHIFT` (see [ROADMAP](ROADMAP.md)).

---

## 5A. `CredentialKind` — what a datasource's stored credential IS

**Source:** [Datasources §3.4](datasources.md#34-credential-kinds) (single authority)
**Used by:** datasources (validation, pool build, encryption), rest-api (`POST /api/v1/datasources`), mcp-server (`datasources_get` reports the kind; there is no MCP create — [MCP Server §6.2.22](mcp-server.md#6222-removed--no-datasource-writes-on-this-surface)), metadata-db (`datasources.credential_kind`).

Wire values are lowercase snake_case, so the `@JsonValue` mapping is explicit per the case convention above.

| Value | Wire | `username` | `secret` | Description |
|---|---|---|---|---|
| `PASSWORD` | `password` | required | required on create | A database login. The default when a payload names no kind, and what the legacy top-level `username`/`password` pair means. |
| `TOKEN` | `token` | optional | required on create | A bearer or personal access token, placed where the pinned driver wants it by the adapter. |
| `PRIVATE_KEY` | `private_key` | absent | required on create | A PEM private key. Catalogued for the reference targets; no shipped dialect accepts it yet. |
| `SERVICE_ACCOUNT_JSON` | `service_account_json` | absent | required on create | One service-account JSON document. Catalogued for the reference targets; no shipped dialect accepts it yet. |
| `NONE` | `none` | absent | absent | Nothing is stored — an IAM role, OS auth, or an embedded file database with no authentication. |

These are **not** `(reserved)` values in the enums.md sense: all five are accepted by the validator and stored by the column. What a shipped dialect can USE is narrower and is the adapter's declaration (`supportedCredentialKinds`, [Datasources §3.4](datasources.md#34-credential-kinds)) — a kind outside a dialect's set is refused at save with `datasource.validation.properties_invalid`, never stored and ignored.

---

## 6. `TemplateEngine` — template language

**Source:** [Templates §4](templates.md#4-freemarker-integration)
**Used by:** templates (engine dispatch).

| Value | Description |
|---|---|
| `freemarker` | Apache Freemarker template engine — the engine of `sql` and `html` templates. |
| `none` | No rendering engine — the engine of the script types (`jsonata`, `javascript`), whose body is evaluated by the scripting engine seam as a pure function of its input (transform-nodes design §2.1, since 7b). The pairing is enforced both ways: `engine` must match the template's `type` (`template.validation.engine_unsupported`). |

**Reserved for future:** `pebble`, `handlebars`, `thymeleaf-sql` (see [ROADMAP](ROADMAP.md)).

---

## 6A. `TemplateType` — template kind

**Source:** [Template Hierarchy §5](template-hierarchy-design.md); the script types: [transform-nodes design §2.1](superpowers/specs/2026-09-09-transform-nodes-design.md) (7b)
**Used by:** templates (engine-configuration dispatch, type/dialect consistency), pipeline-contract (reference legality).

| Value | Description |
|---|---|
| `sql` | The template renders SQL for pipeline nodes. Requires a `dialect`. Default, and the only kind that existed before 2026-09-02 (046) — every stored template backfilled to it. |
| `html` | The template renders HTML through a second, auto-escaping engine configuration (design §6). Declares no `dialect`; **no pipeline node may reference it** (`pipeline.validation.template_type_mismatch`). |
| `jsonata` | A script: the body is one JSONata expression evaluated as a pure function of its input object (7b). `engine: none`, no `dialect`, no `imports`, `is_library` false; the version carries `contract` / `invariants` / `tests` blocks inside its `body_hash`. |
| `javascript` | A script in the GraalJS isolate. The body stores the statements of `main(input)`; save runs its cases on the pool. Absent isolate → `script.js.unavailable` (D-T16; #8 lane 8b). |

Fixed at template **create** and identical on every version of a template (`template.validation.type_immutable`). Serialization is the lowercase wire value (`"sql"` / `"html"` / `"jsonata"` / `"javascript"`), per the case convention above. There are no reserved future values — component sub-typing (kpi, aggrid, svg, form, …) belongs to the future dashboard abstraction and is deliberately absent here (design §2).

---

## 7. `StagingEngine` — tempdb engine

**Source:** [Pipeline Contract §5](pipeline-contract.md#5-settings)
**Declared in:** `typesystem` (`co.datapipelines.typesystem.StagingEngine`) — the one declaration all three users import.
**Used by:** pipeline-contract (`settings.tempdb.engine`), staging (factory dispatch), dag-executor (instantiation).

| Value | Description |
|---|---|
| `H2` | In-memory H2 database. Default when `settings.tempdb` is omitted ([Staging §3](staging.md#3-lifecycle)). |
| `DUCKDB` | A file-backed DuckDB database per execution — bounded by DuckDB's `memory_limit`, its spill bounded by a scratch reservation, its configuration locked before author SQL runs ([Staging §8.5](staging.md#85-the-duckdb-engine); dp-lake P1, #795). Templates on `source: tempdb` are then written in the `DUCKDB` dialect. |

> **Declaration (2026-11-03, #795).** Until the second engine, `pipeline-contract` declared this enum for the wire value and `staging` declared an identical local copy, because the frozen dependency graph ([module-structure §4.2](module-structure.md#42-the-dependency-rule-machine-checkable)) forbids `staging` from depending on `pipeline-contract`; `dag` mapped between the two. This section's earlier rule — when `DUCKDB` lands, move the enum into `typesystem`, the shared lower layer, exactly as `Dialect` resolved the same problem — is now done: one declaration in `typesystem`, no mapping. `StagingEngine.dialect` derives the tempdb dialect (`H2 → H2`, `DUCKDB → DUCKDB`); `StagingEngineSpecDriftTest` (typesystem) holds this table and the enum together.

---

## 8. `UserKind` — what a `users` row is

**Source:** [Auth §4.7](auth.md#47-key-identities); [metadata-db §4.1](metadata-db.md#41-users) (`users.kind`, V34, CHECK `chk_users_kind`)
**Used by:** auth (`UserKind`, `User.isHuman`, `UserService`, `UserRepository`), the session filter, every user-administration route, `ActorNames` (history's "<key name> (API key)").

| Value | Description |
|---|---|
| `human` | A person — the only kind that can log in, be linked to an OIDC identity, hold a membership, be invited or be administered on the admin users page |
| `service` | An `endpoint` or `server` key's own identity (#215, PK5): provider `key`, email `<key id>@keys.invalid`, no password, never an admin. Created and deactivated with its key; managed only through it |
| `system` | The System service account (auth §4.5, R7) — the actor for writes no human made; nothing authenticates as it |

One predicate — `kind = 'human'` — guards every login, linking and administration path (auth §4.7). V34 backfilled `system` on the System row and `human` on every other; the wire and database token is the lowercase name.

(Until #215 slice (b) this section was `Scope`, the API-key credential axis; scopes were removed — see §8D.)

---

## 8B. `Permission` — an action a role may perform (was `Capability`)

**Source:** [Auth §7.6](auth.md#76-operation-matrix--the-permission-catalog-authoritative) — **the catalog table is the single authority** (the value set, the roles each value admits, the surfaces placed on it); the [permissions and keys record](superpowers/specs/2026-09-23-permissions-and-keys-design.md) §2 (#215, ratified 2026-09-23) is its design.
**Used by:** auth (`Permission`, `RolePermissions`, `ScopeMatrix.allowed`, `AuthenticatedPrincipal.holds`), every REST handler (`@RequiredScope(Permission.X)`), every MCP tool (its catalog entry, `McpToolCatalog.Entry.permission`), and the service checks that ask for one (`execution.read_all`, `server_key.create`, …).

Since #215 slice (a) a permission is a **`<functionality>.<permission>` catalog value** — `pipeline.read`, `template.release`, `workspace.members.manage` — one per piece of functionality a person can take separately (PK1); 65 on this version. The wire form is the dotted token; the Kotlin constant is its upper-snake spelling (`PIPELINE_READ`). The seven coarse values of v1.16 (`view`, `execute`, `author`, `promotion_read`, `promote`, `ws_admin`, `super_admin`) are retired: every one maps onto the catalog values whose surfaces it covered, with each surface's roles unchanged. The values are not restated here — a second list is a second thing to keep true; read them in auth §7.6.

It is the ROLE axis. It travels with a **membership**, not with a credential: the same person is a viewer in one workspace and an author in another. **Not a hierarchy**: the roles are not a chain, so the ONE role table (`RolePermissions`) lists each role's permissions outright. A super admin (`users.is_admin`) holds every value in every workspace (D7) except the two **fenced** promotion-receiving values, which no member role holds — only the `promotion_receiver` key role (§8D) does. Code asks whether a principal holds a permission; it never compares role names (PK1).

**One axis since slice (b):** scopes were removed (#215, PK8), so a permission is held by ROLES only — the four member roles and super admin (the §7.6 member columns), and the two key roles (§8D).

---

## 8C. `WorkspaceRole` — the ONE role a membership holds

**Source:** [Auth §11A](auth.md#11a-roles); [metadata-db §4.12](metadata-db.md#412-workspace_members) (`workspace_members.role`, V29) and §4.17 (`workspace_invitations.role`)
**Used by:** auth (`WorkspaceRole`, the role table `RolePermissions`), the REST `role` field of the workspace surface (rest-api §17), the members dropdown (ui-screens §4.13).

Exactly one per membership (roles design D1, 2026-09-20). Super admin is NOT a value: it is `users.is_admin`, a property of the user, held in every workspace. The wire and database token is the lowercase name; the UI prints it with a space (`workspace admin`).

| Value | Description |
|---|---|
| `viewer` | Reads the workspace and executes pipelines (D3). Nothing else |
| `author` | Viewer + creates, edits, releases, switches, publishes, registers lake tables, records facts (D4, D8) |
| `promoter` | The ops role (D5): reads datasources and (R2) released-and-newer objects; promotes. Executes nothing, reads no executions, authors nothing, releases nothing |
| `workspace_admin` | Everything in the workspace, members and promotion included (D6) |

V23's three additive booleans (`author` / `promoter` / `admin`) were folded back into this value by V29 with the precedence `admin → workspace_admin, else promoter → promoter, else author → author, else viewer`; the database CHECK (`chk_workspace_member_role`, `chk_workspace_invitation_role`) keeps the set closed.

---

## 8A. `ApiKeyKind` — what an API key IS

**Source:** [Auth §7.7](auth.md#77-key-kinds-and-published-endpoint-bindings)
**Used by:** auth, web, mcp-server, persistence (`api_keys.kind`).

| Value | Description |
|---|---|
| `mcp` (V37, renamed from `user` — A19; kind is the transport and the word says which) | The agent's key: CREATED on the Keys page (A15 — the login mint is retired) by someone holding `mcp_key.create`, with the role chosen at creation under the subset rule (A14); acts as its own `service` identity holding that member role (A13); presented on `/mcp` and nowhere else (#215 B2) |
| `endpoint` | A credential for published endpoints only: acts as its own identity with the `api_caller` role (§8D), workspace-pinned, and serves exactly the endpoints its bindings cover plus the metadata and result cursor of executions it started |
| `server` | The promotion peer's credential (091): created by a super admin, presented as `DP-Promotion-Key` by a SENDING deployment, and accepted on the promotion receiver's routes and nowhere else. Acts as its own identity with the `promotion_receiver` role (§8D), for any workspace (B6) |
| `dashboard` (L5, #367, V45) | An external application's credential for the dashboard runtime: created on the Keys page by an `api_key.create` holder, acts as its own identity with the `dashboard_viewer` role (§8D), presented on the runtime and refreshes routes of the dashboards its `dashboard_key_bindings` folders cover and NOWHERE ELSE — refused centrally everywhere else with `endpoint.key_kind_refused` (`details.reason` `dashboard_key_off_surface`) |

> A kind answers "where may this credential be presented?"; its ROLE (§8D, or the chosen member role for the `mcp` key) answers "what may it do there?". Each kind carries exactly one role — the database CHECK (`chk_api_keys_role`) makes it a fact. The wire form is the lowercase name.

> **A `server` key authenticates nothing outside the promotion routes.** Presented as an ordinary `DP-API-Key` it is refused on every route — REST, htmx partials, `/mcp` and every UI page — with `endpoint.key_kind_refused`. Same rule as the endpoint kind, different family.

> **An endpoint key with no binding on any ancestor of the path it presents at authorises nothing.** The absence of a binding is never a fall-through (since #215 B3 an unbound path serves no key at all); if it were, publishing a new endpoint would silently widen every existing endpoint key's reach at the moment of publication.

> **A `dashboard` key with no binding on any ancestor of the dashboard's name serves nothing** (L5, R-EP2 verbatim): an unbound key, a key bound elsewhere and a key of another workspace all get the dashboard family's ordinary 404, and a deeper binding REPLACES an inherited one.

---

## 8D. `KeyRole` — the role a key carries

**Source:** [Auth §7.5](auth.md#75-key-roles) and the key-role columns of the §7.6 catalog; the [permissions and keys record](superpowers/specs/2026-09-23-permissions-and-keys-design.md) §3.2
**Used by:** auth (`KeyRole`, `RolePermissions.of(KeyRole)`, `AuthenticatedPrincipal.keyRole`), persistence (`api_keys.role`, V34, CHECK `chk_api_keys_role`), the REST `role` field of key creation (rest-api §16.1), the Keys page's Role column.

| Value | Carried by | Permissions |
|---|---|---|
| `author` | an `mcp` key CHOSEN at creation (A13/A14 — the subset rule decides which member roles a creator may offer) | the §7.6 `mcp:author` column — the author member's permissions, exactly |
| `promoter` | an `mcp` key CHOSEN at creation | the §7.6 `mcp:promoter` column — the promoter member's permissions, exactly |
| `workspace_admin` | an `mcp` key CHOSEN at creation | the §7.6 `mcp:workspace_admin` column — the workspace-admin member's permissions, exactly |
| `api_caller` | every `endpoint` key | `endpoint.serve` (the paths bound to the key), `execution.read` and `execution.result.read` (the executions it started) |
| `promotion_receiver` | every `server` key (and the deprecated config-value peer) | `promotion.inventory.read`, `promotion.push` — for any workspace (B6) |
| `dashboard_viewer` (L5, #367) | every `dashboard` key | `dashboard.read` (the BINDINGS are the lens — `dashboard_key_bindings`' folders; unbound = unservable) and `dashboard.execute`, on the runtime routes only |

Pre-created and fixed: the three member roles are the ONLY roles an `mcp` key can carry (A15 — viewer is never a key role; B1 — `super_admin` is neither offerable nor acceptable), and no key role holds workspace admin or super admin AUTHORITY over people (PK3). `snake_case` everywhere (A5); the UI prints it with a space (`api caller`, `workspace admin`).

---

## 9. `NodeStatus` — per-node execution outcome

**Source:** [DAG Executor §7](dag-executor.md#7-node-stats-collection)
**Used by:** dag-executor (node_stats), rest-api (response envelope).

| Value | Description |
|---|---|
| `SUCCESS` | Node completed without error |
| `FAILED` | Node threw an exception; pipeline aborted |
| `ABORTED` | Node never started because a dependency failed |
| `RUNNING` | The node is executing **right now**. Appears only in the LIVE progress snapshot a `RUNNING` execution's row carries (108 §D, [Metadata DB §8.3](metadata-db.md#83-stale-execution-sweep)); a TERMINAL snapshot never contains it — a node that had started and never reported is `ABORTED` there, which is [DAG Executor §7.2](dag-executor.md#72-noderesult--nodestats)'s row and is unchanged. A node that has not started yet is ABSENT from the live snapshot rather than given a status |

---

## 10. `ExecutionStatus` — whole-pipeline execution outcome

**Source:** [REST API §6.4](rest-api.md#64-event-types), [DAG Executor §5](dag-executor.md#5-execution-lifecycle)
**Used by:** rest-api, dag-executor, mcp-server, persistence (`pipeline_executions.status`).

| Value | Description |
|---|---|
| `RUNNING` | Execution in progress |
| `SUCCESS` | All nodes completed; result returned |
| `FAILED` | A node failed; execution aborted |
| `ABORTED` | Execution cancelled: client disconnect beyond `sse.disconnect-grace-seconds`, explicit `DELETE /api/v1/executions/{id}`, server shutdown, or the crash sweep ([Metadata DB §8](metadata-db.md#8-operational-jobs)) |
| `OUTCOME_UNKNOWN` | Terminal (#1035, V66): the family's shared local write transaction was attempted and its acknowledgement was lost — the database may or may not hold the writes, and the engine never replays them to find out. A child of that family inherits it. Carried on the `pipeline_failed` event's `status`; never produced when no commit was attempted ([DAG Executor §16.5](dag-executor.md#165-the-commit-boundary-and-outcome_unknown-1035)) |

**Reserved for future:** `PARTIAL` (partial-result mode where some nodes succeeded but a non-critical path failed — see [ROADMAP](ROADMAP.md)).

> **Declaration reality (2026-08-10).** Declared in the `dag` module, for the same layering reason `SseEventType` is (§11): `web` implements rest-api at layer 5 and depends on `dag` at layer 3, never the reverse ([module-structure §4.2](module-structure.md#42-the-dependency-rule-machine-checkable)). The executor is what produces the status and what writes `pipeline_executions.status`, so the enum lives at the lowest layer that needs it and `web` consumes it. This document, [rest-api](rest-api.md) and [metadata-db](metadata-db.md) remain the **wire authorities** — the declaration site is an implementation consequence, not a change of ownership.

---

## 11. `SseEventType` — pipeline execution event types

**Source:** [REST API §6.4](rest-api.md#64-event-types), [DAG Executor §10](dag-executor.md#10-sse-event-integration)
**Used by:** rest-api (SSE endpoint), dag-executor (event emitter), mcp-server (event forwarding).

| Value | Emitted when | Order |
|---|---|---|
| `execution_started` | Execution begins | First event, exactly once |
| `node_started` | A node begins executing | After its dependencies completed |
| `node_progress` | A measured sample of the node's operation — state, destination, cumulative counts, per-state wall time ([REST API §6.4.9](rest-api.md#649-node_progress)) | Zero or more, strictly between the node's `node_started` and its `node_completed`/`node_failed`; never terminal |
| `node_completed` | A node finishes successfully | After matching `node_started` |
| `node_failed` | A node fails | After matching `node_started`; pipeline then halts |
| `pipeline_completed` | All nodes succeeded; final result imminent | After all `node_completed` |
| `pipeline_failed` | Execution halts due to node failure | After the matching `node_failed` |
| `execution_aborted` | Execution cancelled (explicit `DELETE`, disconnect grace elapsed, shutdown) | Terminal; replaces `pipeline_completed`/`pipeline_failed` |
| `data_ready` | Result stored; payload carries schema, inline first page, and `result_url` cursor | Last event when a caller node exists; follows `pipeline_completed` |

**Order guarantees:** see [REST API §6.5](rest-api.md#65-event-ordering-guarantee).

**Reserved for future:** `data_chunk` (streaming row chunks for incremental processing — see [ROADMAP](ROADMAP.md)).

---

## 12. `ResultDelivery` — REMOVED (v1.1)

**Removed 2026-08-07** ([SPEC-REVIEW-2026-08](SPEC-REVIEW-2026-08.md), decision D9). The inline-vs-claim-check split no longer exists: every caller result is stored in Redis and `data_ready` always carries schema + inline first page + `result_url` cursor. See [REST API §7](rest-api.md#7-result-delivery). Section number retained so later sections keep their numbering.

---

## 13. `ResultFormat` — wire format for result data

**Source:** [REST API §7](rest-api.md#7-result-delivery)
**Used by:** rest-api, mcp-server.

| Value | MIME type | Description |
|---|---|---|
| `json` | `application/json` | JSON array-of-arrays with separate schema. Default. |
| `arrow` | `application/vnd.apache.arrow.ipc` | Apache Arrow IPC binary stream with embedded schema. Efficient for large analytical clients. |
| `csv` | `text/csv` | CSV with header row. All values as their wire-encoded strings. |

---

## 14. `SslMode` — datasource TLS mode

**Source:** [Datasources §5](datasources.md#5-connection-pool-configuration)
**Used by:** datasources (PG-idiomatic; analogous config for other dialects).

| Value | Description |
|---|---|
| `disable` | No TLS |
| `prefer` | TLS if available, plain if not |
| `require` | TLS required; certificate not verified |
| `verify-ca` | TLS required; CA verified |
| `verify-full` | TLS required; CA + hostname verified (recommended for production) |

---

## 15. `AuthAuditEvent` — auth audit log events

**Source:** [Auth §10.1](auth.md#101-events)
**Used by:** auth, observability.

| Value | Trigger |
|---|---|
| `auth.login.success` | Login succeeded, JWT issued (OIDC or local — the details' `provider` names the method; `authenticator_verified` says whether this sign-in verified an authenticator code, #1417) |
| `auth.login.domain_not_allowed` | User's email domain not in allowlist |
| `auth.login.user_inactive` | User account is deactivated (OIDC or local — same event) |
| `auth.login.oidc_error` | OIDC provider returned an error |
| `auth.login.email_verified_assumed` | No longer written since #1337; rows from earlier releases remain. An OIDC login was accepted WITHOUT an `email_verified` claim under the provider's `trust-email-without-verified-claim` knob (#187, [Auth §4.2](auth.md#42-user-provisioning)) |
| `auth.login.identity_mismatch` | Provider sign-in refused because someone else owns the address or the credential — nothing was updated. Every ownership class gives the one `identity_mismatch` answer; `details.reason` keeps the class: `local_only_account`, `linked_to_another_credential`, `cross_registration` (the subject is bound through another registration of the same `oauth2` service), or the directory reason `login_email_unavailable`, `credential_unavailable`, `identity_owner_mismatch`, `identity_side_mismatch`. `details` also carry `incoming_provider` and, for a System account, `stored_provider`; never a subject and nothing of another side (#187, #1337 r11, [Auth §4.2](auth.md#42-user-provisioning)) |
| `auth.session.login_identity_inactive` | A System session was refused because the account's directory login no longer maps it: no `ACTIVE` System identity at `users.email` (a disputed upgraded address, a disabled identity, a moved address). The answer is the ordinary `auth.session.invalid` and the cookie is cleared; `details.reason` is `login_identity_inactive` (#1337 r11, [Auth §4.2](auth.md#42-user-provisioning)) |
| `auth.login.bad_credentials` | Local login failed: unknown email, OIDC-only account, or wrong password — deliberately indistinguishable ([Auth §5A.5](auth.md#5a5-enumeration-resistance-and-the-password-policy)) |
| `auth.login.locked` | Local account locked after `lockout.max-failures` consecutive failures ([Auth §5A.3](auth.md#5a3-lockout)) |
| `auth.password.seeded` | Config seeded the bootstrap admin's one-time local credential ([Auth §5A.2](auth.md#5a2-seeding-the-first-admin)) |
| `auth.password.changed` | User changed their own password (self-service or forced, [Auth §5A.4](auth.md#5a4-forced-password-change)) |
| `auth.password.reset` | Admin reset a user's password — new one-time credential ([Auth §5A.1](auth.md#5a1-accounts)) |
| `auth.password.disabled` | Admin disabled a user's local access — account is OIDC-only ([Auth §5A.1](auth.md#5a1-accounts)) |
| `auth.password.change_failed` | Self-service password change failed (wrong current password) — counted on the same §5A.3 lockout counter as `POST /login` ([Auth §5A.4](auth.md#5a4-forced-password-change)) |
| `auth.password.change_locked` | Self-service change refused because the account's §5A.3 lockout was already engaged — consulted before any Argon2 work ([Auth §5A.4](auth.md#5a4-forced-password-change)) |
| `auth.user.created` | Admin created a local account ([Auth §5A.1](auth.md#5a1-accounts); details carry the acting admin) |
| `auth.user.unlocked` | Admin cleared a local account's lockout ([Auth §5A.3](auth.md#5a3-lockout)) |
| `auth.logout` | User logged out (cookie cleared) |
| `auth.oauth_code.issued` | A signed-in member's authorization request was allowed and one short-lived code was issued (#1239). `details`: `client_id`, `code_id`, `workspace_id`; never the code or its digest |
| `auth.oauth_grant.issued` | A System resource token was issued, in the transaction that stored its grant (#1239). `details`: `client_id`, `grant_id`, `grant_type`, `scope`, `workspace_id` (empty for an instance token); never the token |
| `auth.oauth_issuer_key.command_accepted` | A host operator's request to rotate or revoke a token signing key was accepted, once per command id (#1239). `details`: `command_id`, `action`, `side`, `kid`, `reason_code`, `host_operator`, `correlation_id`; never key material or the operator's evidence |
| `auth.oauth_issuer_key.rotated` | An accepted rotation took effect: a replacement signs, the old key verifies only until its last token has expired (#1239). `details`: the accepted row's fields without `action`, plus `replacement_kid` and the applying `executor` |
| `auth.oauth_issuer_key.revoked` | An accepted revocation took effect: the key neither signs nor verifies from this commit and its private material is erased (#1239). `details`: as for a rotation; no `replacement_kid` when the replacement is still owed or none was needed |
| `auth.oauth_issuer_key.replaced` | The replacement a revocation still owed was installed (#1239). `details`: as for a rotation |
| `auth.oauth_issuer_key.command_conflict` | An accepted command ended without effect because the key was no longer where the command expected it (#1239). `details`: as for a rotation; `reason_code` says why it had no effect |
| `auth.api_key.created` | New API key issued |
| `auth.api_key.revoked` | API key revoked |
| `auth.api_key.revoked_by_admin` | A workspace admin or super admin revoked a member's login-minted key — with the membership's removal (`reason: member_removed`) or as an explicit act that keeps the member (`reason: admin_revoked`; the member's session keeps working, the next sign-in mints fresh) (#200, [Auth §7.4](auth.md#74-issuance)) |
| `auth.api_key.used` | API key validated (sampled 1/100) |
| `auth.api_key.rejected` | API key validation failed |
| `auth.scope.denied` | Request refused by the authorization layer — a role that lacks the permission, an undeclared handler, or a key off its kind's surface (the event keeps its historical name) |
| `auth.user.deactivated` | Admin deactivated a user |
| `auth.user.activated` | Admin reactivated a user |
| `auth.user.admin_granted` | Admin granted admin scope to user |
| `auth.user.admin_revoked` | Admin revoked admin scope from user |
| `auth.user.identity_reset` | Admin reset a user's linked sign-in identity to the bootstrap placeholder so the next OIDC sign-in with that email claims the row — the explicit answer to `auth.login.identity_mismatch` (#187, [Auth §4.2](auth.md#42-user-provisioning)) |
| `auth.workspace.created` | Workspace created — by a super admin through the service path, or by the boot seeder for `demo` (details carry `actor: system`) |
| `auth.workspace.updated` | A workspace's display name was changed |
| `auth.workspace.deleted` | A workspace was soft-deleted (empty only) — distinct from `workspace.deactivated`, which purges nothing |
| `auth.workspace.stranded_content` | Content committed into a workspace concurrently with its deletion and is now invisible with its name held — the detector, not a refusal |
| `auth.workspace.header_rejected` | `DP-Workspace` presented on an API-key request |
| `auth.super_admin_acting` | A super admin acted in a workspace they hold no explicit membership in (RBAC design D-R8). Emitted at the scope interceptor's one choke point on every governed handler, READS INCLUDED — the 404 rule's whole promise is that a workspace is invisible from outside, and the one principal exempt from it is the one whose reads most need to be on the record. `details` carry the operation, the workspace, the path and `acting_via: super_admin` |
| `workspace.member_added` | A member was added, with their role (`details.role`). The first-login demo join carries `reason: first_login_demo_viewer` |
| `workspace.member_invited` | An invitation was created — or an existing one's role replaced by a re-invite (the latest admin decision wins, audited every time; [Auth §4.6](auth.md#46-invitations)). `details` carry workspace, email, role |
| `workspace.invitation_revoked` | A pending invitation was revoked ([Auth §4.6](auth.md#46-invitations)). `details` carry workspace and email |
| `workspace.invitation_materialised` | A pending invitation became a real membership at login — the inviter's decision being executed by the invitee's first sign-in ([Auth §4.6](auth.md#46-invitations)). `details` carry workspace, email, role and `inviter` |
| `workspace.member_removed` | A member was removed |
| `workspace.member_role_changed` | A member's role was replaced (D1, 2026-09-20; was `workspace.member_flags_changed`) — `details.from` and `details.to` carry both roles, because a membership row keeps no history of its own |
| `workspace.deactivated` | A workspace was deactivated (RBAC design D-R10). Nothing it owns is purged; the five effects follow from readers consulting its state |
| `workspace.reactivated` | A deactivated workspace was restored |
| `datasource.granted` | A datasource was granted to a workspace (D-R7) — the verb that decides who can see a live database credential's data. `details.already_granted` distinguishes a new grant from an idempotent re-grant |
| `datasource.revoked` | A datasource's grant to a workspace was removed. The datasource itself is untouched |
| `endpoint.served` | A published endpoint served a request (074). Details carry the endpoint id, the execution id and the outcome; the key id is the row's own `key_id`. This row is also what proves an endpoint key may read that execution's result |
| `endpoint.key_bound` | An API key was bound to a node of the endpoint tree |
| `endpoint.key_unbound` | An API key's binding to a node was removed |
| `endpoint.key_namespace_writes` (#1111) | An explicit `"allow": true` or `"allow": false` on a key's GET node binding ([Auth §7.7](auth.md#77-key-kinds-and-published-endpoint-bindings)). `details` carry `path_prefix`, `workspace_id`, `method` (`GET`), `requested` (the value sent) and the RESULTING `allow`, `bound` and `created` — the stored state after the one atomic statement, never a value read before it. No credential, no request body |
| `dashboard.key_bound` (L5, #367) | A `dashboard` key was bound to a folder of the dashboard name space; `details.name_prefix` and `workspace_id` |
| `dashboard.key_unbound` (L5, #367) | A `dashboard` key's folder binding was removed; `details.name_prefix` |
| `endpoint.published` | An endpoint was published over a released pipeline. **Retired from new writes by #786** (an API is created as its v1 DRAFT, `endpoint.draft_saved`); kept for the history rows written before it |
| `endpoint.unpublished` | An endpoint was deleted |
| `endpoint.draft_saved` (#786) | An API version DRAFT was saved — the create's v1 included; `details` carry the path, the version, the pinned `pipeline` and `pipeline_version` and the body hash |
| `endpoint.released` (#786) | An API version was released, by its own release or as the root of a release cascade (strict audit: the release rolls back if this row cannot be written) |
| `endpoint.version_discarded` (#786) | A RELEASED API version was discarded (reversible) |
| `endpoint.version_restored` (#786) | A DISCARDED API version was restored after its pin was rechecked |
| `endpoint.version_purged` (#786) | An API DRAFT version was purged |
| `endpoint.current_switched` (#786) | The API's runtime current version was switched; `details.from` and `details.to` carry both numbers |
| `execution.capture.started` | (#1043) A workspace administrator or super admin opened a runtime capture window on a published mutation route ([Auth §10.1](auth.md#101-events)); `details` carry identities and times, never the correlation filter, a request or a captured output |
| `execution.capture.stopped` | (#1043) The window was stopped (`details.end_reason`: `STOPPED` / `EXPIRED`); a repeated stop of an ended window writes no row |
| `execution.capture.inspected` | (#1043) An administrator read a captured execution's private details; a refused read (absent, expired) writes no row, and `details` never carry a value |
| `auth.factor.enrolled` | (#1237) A member started MFA enrollment (`stage=start`, `via`: the enrollment authorization's `admin_recovery` or `host_bootstrap`) or activated an initial/replacement TOTP authenticator (`stage=verified`, `reason`, `epoch`); never carries secrets, codes, URIs, or tokens ([Auth §10.1](auth.md#101-events)) |
| `auth.factor.verified` | (#1237) A member verified a TOTP code for login, step-up, or replacement (`purpose`); never carries codes or secrets ([Auth §10.1](auth.md#101-events)) |
| `auth.factor.reset` | (#1237) A super admin (`admin_recovery`) or host operator (`host_bootstrap`) reset a member's authenticator, incremented `epoch`, and issued a single-use 15-minute enrollment authorization; never carries the token ([Auth §10.1](auth.md#101-events)) |

> Password and lockout events exist only for the optional local accounts ([Auth §5A](auth.md#5a-local-password-accounts-optional)); an OIDC-only deployment never writes them. No event in this table ever carries credential material.

**Datasource audit events** (same `audit_log` table, defined in [Datasources §7.4](datasources.md#74-decryption-points-and-audit-log)):

| Value | Trigger |
|---|---|
| `datasource.pool_build` | Credential decrypted to build a connection pool |
| `datasource.pool_rebuild` | Update-triggered eviction of a live pool; carries the initiating operator (the decryption itself is the subsequent `pool_build`) — see [Datasources §7.4](datasources.md#74-decryption-points-and-audit-log) |
| `datasource.connection_test` | Explicit connection test (`POST .../test`) |
| `datasource.key_rotation` | Master-key rotation re-encryption pass |

**Promotion audit events** (same `audit_log` table, defined in [Versioning §10](versioning.md#10-promotion-ui-driven-separate-use-case)):

| Value | Trigger |
|---|---|
| `auth.promotion.rejected` | A request on `/api/v1/promotion/**` was refused by the peer-credential gate — wrong key, missing key, or no key configured on this receiver. `details` carries the path and a `reason` of `key_mismatch` or `no_key_configured`; it never carries the credential ([Versioning §10.6](versioning.md#106-the-promotion-peer-credential--a-shared-server-key-ratified-2026-09-01)) |
| `auth.promotion.accepted` | ONE promotion step was saved by the receiver (#523): one row per step, written LAST inside the step's own transaction, so a saved step has its row and a step without its row is not saved; a step of all-`unchanged` releases writes one too. The rejected/accepted pair is the promotion CHANNEL's two outcomes, which is why both sit in the auth domain beside the credential that gates them. An exact retry is answered from the stored receipt and writes none, and neither does a settlement. `details` carries `source_env` (the sender's `deployment.name`), `workspace`, `peer_key_id` (the RECEIVER's id of the `server` key that authenticated the request, or `system_promotion_peer` for the configured key: never a key or a fingerprint of one, and never a value the sender wrote), the operation and its digests (`operation_id`, `step_id`, `plan_sha256`, `payload_sha256`), `family`, `format_version`, `counts` (`objects`, `added`, `unchanged`, `staged`), (#791) `lake_compared` (true when the sender supplied a non-null list and matched all resolved positions of the releases this step added, with at least one position) and `lake_warnings` (how many matched positions resolve to a different table here, including in a partial comparison; never a row of either list), and `objects`: the receipt's rows in their order, each with `identity`, `object_created` and `outcomes` (`version`, `body_hash`, `result`, `visibility`). The actor is the system service account every promoted row is stamped with ([Auth §4.5](auth.md#45-the-system-service-account-r7)) |

**MCP audit events** (same `audit_log` table, defined in [MCP §14](mcp-server.md#14-audit)):

| Value | Trigger |
|---|---|
| `mcp.tool.called` | Every MCP tool call, success or failure — tool, actor (key id + owner), target, outcome, `elapsed_ms`, correlation id. Emitted by the dispatcher for every outcome including the §7.6 scope refusal ([MCP §14](mcp-server.md#14-audit)) |
| `mcp.tool.write` | Every call to a tool the MCP catalog declares **mutating** — a write to stored definitions or to customer data, `pipelines_execute_node` node runs included — one event after the tool returns, on success and on failure (the failure carries the error code). The trace that an `author`-scoped key exercised a write path ([MCP §14](mcp-server.md#14-audit)) |
| `mcp.execution.launched` | One per `pipelines_execute` launch (107), emitted BEFORE the blocking run begins — key id, correlation id, pipeline/execution id. `executions_cancel`'s same-credential rule joins on it, because the dispatcher's end-of-call `mcp.tool.called` row cannot exist while the launching call is still blocking ([MCP §14](mcp-server.md#14-audit)) |
| `mcp.resource.read` | Every `resources/read`, success or failure (120) — emitted at `McpResourceReader.read`, the one place every read passes through. `details` carries `uri` (never the content), `outcome`, the failure's `code` as a name (`resource_not_found` \| `forbidden` \| `internal_error`), `elapsed_ms` and the correlation id ([MCP §14](mcp-server.md#14-audit)) |

**Version lifecycle audit events** (same `audit_log` table, defined in [Versioning §3](versioning.md#3-version-lifecycle); emitted by the 101 REST verbs, all session-only — an API key cannot produce one):

| Value | Trigger |
|---|---|
| `pipeline.version.discarded` | A RELEASED pipeline version was discarded (`POST /pipelines/{id}/versions/{v}/discard`). `details` carries the pipeline id, version, and the pointer before/after ([Versioning §3.1](versioning.md#31-statuses-and-verbs)) |
| `pipeline.version.restored` | A DISCARDED pipeline version was restored to RELEASED. `details` carries the pointer before/after — restore moving the pointer is the interesting case ([Versioning §3.1](versioning.md#31-statuses-and-verbs)) |
| `pipeline.version.purged` | A DRAFT pipeline version was purged — the row and its executions deleted, irreversible. `details` carries the execution-row count that went with it ([Versioning §3.1](versioning.md#31-statuses-and-verbs)) |
| `pipeline.purged` | A pipeline ENTITY was purged (only-draft, no inbound edges) — the entity row went with its draft. `details` carries `exclusive_draft_templates` offered/purged and, since #320, `kept_draft_templates` — the ids of the draft-only templates the offer skipped because a parameter set or a visualization also pins them ([Versioning §3.2](versioning.md#32-entity-status-is-derived-names-are-unique-forever), [§3.5.3](versioning.md#353-the-reverse-arrows-into-other-families-320)) |
| `pipeline.current_switched` | The sticky pointer was moved by the manual switch verb (`POST /pipelines/{id}/current`) — including on a promotion receiver, where this is the rollout/rollback lever. `details` carries from/to versions ([Versioning §3.4](versioning.md#34-current_version-is-sticky-and-event-driven-d60)) |
| `pipeline.version.released` | A DRAFT pipeline version was RELEASED — the D4 human step, on every surface that offers it (REST `POST /pipelines/{id}/release`, the explorer dialog, the editor). `details` carries `pipeline_id`, `pipeline_name`, `version`, and `via` (`session` or `api_key`; `key_id` is on the row) — the record of WHO released and THROUGH WHAT ([Versioning D4](versioning.md#2-decision-log)). Added at T187 (2026-09-10): releases were the one lifecycle verb 101 left unaudited. Since 140, a release past failing checks also carries `checks_overridden: [check ids]` and `override_reason` — the escape hatch is on the record, never silent. Since 142 it always carries `templates_released: [{template_id, version}]` — the DRAFT template versions the release cascaded to with the promoter's consent (versioning §5.3), an empty list when none. **Since #517 one row per actual flip**: a release that flips dependencies writes one `*.version.released` row per flipped version — dependencies first in release order, the root last — strictly, in the release's own transaction (auth §10.1A). Three detail keys join every such row: `scope` (the word `version`: the row records one version's flip), `release_id` (one id shared by every row of the same release) and, on a cascaded dependency's row, `cascade_root: {family, id, version}` (the release's root); the root's row adds `dependencies_released: [{family, name, version}]` (an empty list when nothing cascaded). A child pipeline the release flipped writes its own `pipeline.version.released` with these keys |
| `template.version.released` | The template twin of `pipeline.version.released`: `template_id`, `version`, `via`. Since 142 a release the PIPELINE cascade made (versioning §5.3) carries the same shape plus `cascade_from_pipeline_id` and `cascade_from_version` — "who released template X v2 and why" reads off this one event. Since #517 a cascaded row also carries `scope`, `release_id` and `cascade_root` (the `pipeline.version.released` row above). Since #894 a release the API cascade made (`cascade_root.family` = `api_endpoint`) carries `cascade_from_api_endpoint_id` and `cascade_from_version` — the API's id and version — and no `cascade_from_pipeline_id` (release-dependencies record §11, amended 2026-11-11); a row written before #894 under an API root carries `cascade_from_pipeline_id` holding the API's id, and `cascade_root.family` tells the two apart. |
| `visualization.exported` / `dashboard.exported` | A visualization or dashboard CURRENT release was exported (`GET /api/v1/visualizations|dashboards/{id}/export`, #10 L1c). `details` carry the artifact id and the exported version — ids and versions only, like every lifecycle event |
| `visualization.imported` / `dashboard.imported` | A visualization or dashboard import LANDED (`POST /api/v1/visualizations|dashboards/import`, #10 L1c). `details` carry the artifact id, the landed version, the dashboard twin's bundled-visualization count, and `imported_with_evidence` — the envelope manifest's evidence summary recorded VERBATIM (`false` until the test sessions land, L4; the manifest says `evidence: null`) — the D56 question on the record |
| `visualization.test.screenshot_uploaded` | The visualization test workflow's ONE screenshot was stored (`POST /api/v1/visualizations/{id}/tests/sessions/{sessionId}/screenshot`, #353; audited by #164, the one write an agent makes over REST). The route reads no principal — its only credential is the single-use upload capability — so `user_id` is the run's STARTER (`started_by`) and `key_id` is null; the source IP is on the row. `details` carry `workspace_id`, `visualization_id`, `run_id`, `media_type`, `size_bytes` and, when the upload named one, `case` — never the token, its hash or the image bytes. A refused upload (a wrong, consumed or expired capability, an invalid image) stores nothing and writes no row |
| `template.version.discarded` / `template.version.restored` / `template.version.purged` / `template.purged` / `template.current_switched` | The template twins, by name — same triggers, template surfaces ([Versioning §3.5's notation rule](versioning.md#35-the-lifecycle-table)) |
| `parameter_set.version.discarded` / `parameter_set.version.restored` / `parameter_set.version.purged` / `parameter_set.purged` / `parameter_set.current_switched` | The parameter-set twins (#332), by name — same triggers, rest-api §21's surfaces (the draft purge is `POST .../draft/discard`, the pipelines spelling). `details` carry the set's id and name and the version — and, since #372, the pipelines mould's full shape on every verb: the pointer pair `current_version_before`/`current_version_after` on a discard AND a restore, `from`/`to` on a switch, and `scope` (`entity` when the sole draft took the set, `version` otherwise) on every purge — the values come from the verbs' own results, never a re-read after the fact ([Versioning §3.5's notation rule](versioning.md#35-the-lifecycle-table)) |
| `visualization.version.discarded` / `visualization.version.restored` / `visualization.version.purged` / `visualization.purged` / `visualization.current_switched` | The visualization twins (#332), by name — same triggers, rest-api §22's surfaces. `details` carry the artifact's id, name and the version (ids, names and versions only, like every lifecycle event) — and, since #372, the same additions as the parameter-set row: the pointer pair `current_version_before`/`current_version_after` on a discard AND a restore, `from`/`to` on a switch, and `scope` on every purge (the artifact services answer the pair and the scope from their own statements, inside the write's transaction) |
| `dashboard.version.discarded` / `dashboard.version.restored` / `dashboard.version.purged` / `dashboard.purged` / `dashboard.current_switched` | The dashboard twins (#332), by name — same triggers, rest-api §23's surfaces. Same `details` as the visualization twins |
| `parameter_set.version.released` / `visualization.version.released` / `dashboard.version.released` | The family twins of `pipeline.version.released` (#332): the D4 human step on each family's release route (`POST .../{id}/release`, session-style in practice — no MCP tool releases anything). `details` carry the artifact's id, name, `version` and `via` (`session` or `api_key`; `key_id` is on the row), plus the cascade the release carried: `templates_released` (`{template_id, version}`) for a set or a visualization, `visualizations_released` (`{name, version}`) for a dashboard — an empty list when none. Each cascaded release carries its OWN event first, the 142 order: `template.version.released` with `cascade_from_parameter_set_id` or `cascade_from_visualization_id` and `cascade_from_version`, `visualization.version.released` with `cascade_from_dashboard_id` — then the family's own event naming them |

**Learned-semantics audit events** (same `audit_log` table, defined in the [learned-semantic-layer design record](superpowers/specs/2026-09-11-learned-semantic-layer-design.md) §9; emitted by `SemanticsService` for the `semantics_record` / `semantics_retire` MCP tools — 118):

| Value | Trigger |
|---|---|
| `semantics.recorded` | One learned fact was recorded. `details` carries `fact_id`, `kind`, `scope`, `datasource`, `refs` (as `table.column` keys), `trust`, `via` (`mcp` \| `session` \| `api_key`), `evidence` (whether a probe backed it), and `supersedes` / `source_pipeline_id` when present — never the fact text or the evidence SQL. The row the §9 acceptance counts ("facts recorded per session") |
| `semantics.retired` | One learned fact was retired (`semantics_retire`). `details` carries `fact_id`, `kind`, `scope`, `datasource`, `reason`, and `recorded_in_this_workspace` — false when a workspace admin retired a DATASOURCE fact another workspace established |

**Mail audit events** (same `audit_log` table, defined in [Auth §5A.8](auth.md#5a8-mail-the-welcome-mail-and-the-new-user-notice); emitted by `MailNotifier` off the request thread, after the transport answered — 137):

| Value | Trigger |
|---|---|
| `mail.sent` | The transport accepted a notice — the welcome / password-reset mail to a user or the "New user" notice to sys-ops. `details` carries `kind` (`welcome` \| `password_reset` \| `new_user`), `to`, `act_id` (the `mail_sends` claim's act) and `message_id` (the `Message-ID` it went out under). NEVER the body, NEVER the one-time password — the password exists in exactly one place, the message body handed to the transport |
| `mail.failed` | The transport refused or failed a notice. `details` carries `kind`, `to`, `act_id` and `error` (the exception's class and message — a relay's refusal line, never a body). The `mail_sends` row carries the same error; the admin screen shows it |

**Schedule audit events** (same `audit_log` table; emitted by the schedule REST routes, [REST API §20](rest-api.md#20-schedules), all session-only in slice 1 — #9). A person's acts only: what a schedule does when it FIRES is its runs' trail ([Metadata DB §4.24](metadata-db.md#424-schedule_run_events)), not an audit row, because nobody acted.

| Value | Trigger |
|---|---|
| `schedule.created` | A schedule was created (an idempotent replay writes no second row). `details` carries `schedule_id`, `name`, `revision`, `recipient_count` and notification `events` (#442a) — never recipient addresses, the payload or the parameters |
| `schedule.updated` | A schedule was edited (rename/move included). Same `details` |
| `schedule.paused` | Paused. Same `details` (an already-paused schedule's pause still writes one — the act happened) |
| `schedule.resumed` | Resumed. Same `details` |
| `schedule.unblocked` | A block was cleared after the saved payload re-validated. Same `details` |
| `schedule.deleted` | Soft-deleted. `details` carries `schedule_id` |
| `schedule.run_requested` | Run now recorded a manual run (a replay writes no second row). `details` carries `schedule_id`, `run_id` |
| `schedule.notification_resent` | A person queued one of a run's `failed` or `uncertain` notifications again (#442b, [REST API §20.13](rest-api.md#2013-resend-a-notification)). `details` carries `schedule_id`, `run_id`, `delivery_id` and `prior_state` — never the recipient address. The sends themselves are the run's trail (`notification_sent` / `_failed` / `_uncertain`), not audit rows: nobody acted |

**Dashboard audit events** (same `audit_log` table; emitted by the dashboard runtime's refresh, [Dashboards §5](dashboards.md#5-the-runtime), #10 L2). ONE row per refresh, AWAITED (audit rows are authorization inputs — never the fire-and-forget path) and written at the refresh's END whatever its ending, the client gone or the process stopping included. `user_id` is the refreshing person. `details` carries `refresh_id`, `dashboard_id`, `dashboard_version`, `workspace_id`, `instance_id`, `scope`, `status` (a [`RefreshStatus`](#38-refreshstatus--a-dashboard-refreshs-state-10)), `targets` (name → outcome) and `execution_ids` — never a selection, a row or a driver message. A refresh refused at admission (`429`) writes no row and so no event.

| Value | Trigger |
|---|---|
| `dashboard.refresh` | A dashboard refresh ended — COMPLETED, PARTIAL, FAILED, ABORTED or TIMED_OUT |
| `dashboard.end_users.search` | An authorized search ended. Records the dashboard, workspace, resolved version when visible, and final result count |
| `dashboard.view_as` | A privileged member started a refresh with an admitted end-user id. Records the dashboard, version, workspace and end-user id |

**Lake definition audit events** (same `audit_log` table; emitted by the managed lake's table definitions, [Lake §2](lake.md#2-lifecycle) and [§3](lake.md#3-apply-states), #798). Each row is written INSIDE the transaction of the state change it records (strict: a refused audit insert rolls the change back). `user_id` is the acting person, or NULL when the system applies a definition (a promotion landing, a settle pass). `details` carries `table_id`, `namespace`, `table` and `version`; never a definition body, a column name list, a storage location or a credential.

| Value | Trigger |
|---|---|
| `lake.definition.released` | A table definition's DRAFT became RELEASED and the table's current definition. `details` also carries `via` (`session` \| `api_key` \| `mcp`) |
| `lake.definition.applied` | An apply attempt stamped the table `applied`: the Iceberg table holds the current definition (committed by this attempt, or found already there after a crash). `details` also carries `operation_id` |
| `lake.definition.apply_failed` | An apply attempt stamped the table `failed`: a reviewed or breaking change, drift, or a change Iceberg refused. `details` also carries `operation_id` and `code` (a `lake.definition.*` code, [Pipeline Contract §13.25](pipeline-contract.md#1325-managed-lake)). A retryable give-up (`pending`) writes no row |
| `lake.definition.discarded` | A RELEASED definition version became DISCARDED (#814). `details` also carries `via` (`session` \| `api_key` \| `mcp`) and `current_version`: the table's current definition after the discard, the highest version still RELEASED, or null when none is left. A refused discard writes no row |
| `lake.definition.draft_purged` | A table's DRAFT was deleted (#814). `version` is the draft's; `details` also carries `via` and `table_deleted`: true when the table was never released and its row went with the draft (its namespace row too, when that was its last table). A refused purge writes no row |

**Lake delivery audit events** (same `audit_log` table, #799). Each event is written inside the transaction of its conditional delivery and attempt stamps. `user_id` is the execution's actor, or NULL for settlement. Details contain identifiers and outcomes only.

| Value | Trigger |
|---|---|
| `lake.delivery.published` | Conditional delivery and attempt stamps recorded a committed publication. Details: `table_id`, `delivery_id`, `operation_id`, `outcome`; no row data, SQL or credentials. |
| `lake.delivery.failed` | Conditional delivery and attempt stamps recorded a definite failure. The delivery row records its phase and safe failure code. Same details as `lake.delivery.published`. |
| `lake.delivery.unknown` | Publication has no confirmed verdict and remains eligible for settlement. Same details as `lake.delivery.published`. |
| `lake.delivery.settled` | A takeover and fresh revision observation, or an ended execution before publication, established a terminal delivery outcome. Written with the outcome's audit event in the same transaction. Same details as `lake.delivery.published`. |

**Lake profile audit events** (same `audit_log` table; emitted by the managed lake's maintenance profiles and table pauses, [Lake "Profiles"](lake.md#11-profiles), #956). Each row is written by the service INSIDE the transaction of the change it records (strict: a refused audit insert rolls the change back), once per change; a save that changes nothing writes no row. `user_id` is the acting person: a service write without one is refused. The start-up seed of the `production` profile and the migration's two built-in profiles write no row (the system wrote them; `updated_by` stays NULL). `details` carries ids, names, key paths and instants; never a credential.

| Value | Trigger |
|---|---|
| `lake.profile.created` | A profile was created. `details` carries `profile_id` and `profile` (the name) |
| `lake.profile.updated` | A profile's values changed, or the default mark moved to it. `details` carries `profile_id`, `profile` and `changed`: the dotted keys whose values changed, or `["default"]` when the mark moved (then also `previous_default`, the profile that lost it) |
| `lake.profile.assigned` | A managed table was moved to another profile. `details` carries `table_id`, `namespace`, `table`, `profile` and `previous_profile` |
| `lake.table.pause_changed` | One of a table's two pause keys was set or cleared. `details` carries `table_id`, `namespace`, `table`, `key` (`pause.compaction_until` \| `pause.cleanup_until`), `until` (the new instant, null when cleared) and `previous` |

**Lake maintenance audit events** (same `audit_log` table, #957, [Lake: maintenance runs](lake.md#11-maintenance-runs)). One row per ADMITTED run, written when the run ends, outside any transaction of the table (a refused insert is logged, never retried, and does not change the run). `user_id` is the provisioned system user's id. A task that admitted nothing (no permission, the catalog not `normal`, no slot, an earlier run live) writes no row.

| Value | Trigger |
|---|---|
| `lake.maintenance.run_finished` | An admitted maintenance run ended. `details` carry `table_id`, `run_id`, `kind` (§52), `state` (§53: `finished`, `failed`, or `abandoned` when its close was refused because a successor had taken the table), `outcome_confirmed` (false only for that refused close), `error_code`, and `parts`: each part's `name`, `outcome` (§54) and `attempted`. No figures beyond those, no paths, no message text, no credentials. |

---

## 16. Error Code Domains (prefix catalog)

**Source:** [Pipeline Contract §13](pipeline-contract.md#13-error-code-catalog) — the ONLY catalog of concrete error codes. This section registers domains; deliberately no code list here, so there is exactly one place a code can drift from.
**Used by:** every spec that defines error codes.

Error codes follow `{domain}.{entity}.{failure}` — three segments, all lowercase snake_case, dot-separated, ASCII. Two-segment codes exist only where the domain has no entity dimension (`datasource.in_use`, `datasource.driver_not_loaded`, `datasource.not_found`, `datasource.lease_in_transaction`, `datasource.table_not_found`, `datasource.table_forbidden`, `template.not_found`, the bare `template.*` block and citation codes (`template.contract_invalid`, …, `template.implements_unresolved` — about the version's own content, 7b/7e), `rate_limit.exceeded`, `rate_limit.unavailable`, every `semantics.*` code — a learned fact has no sub-entity — `mcp.doc_not_found`, the schedule's own states: `schedule.not_found`, `schedule.name_taken`, `schedule.revision_conflict`, `schedule.blocked`, `schedule.not_blocked`, and `parameter.not_found` and `parameter.in_use` (#320) — a parameter set is the entity, and "a dashboard pins it" is a state of the set, the `template.in_use` shape; `visualization.not_found` and `dashboard.not_found` likewise; and the request cap's `request.body_too_large` — the body itself is the refused thing). Additive-only — never reused, never renamed.

| Domain | Description | Catalog section |
|---|---|---|
| `pipeline.validation.*` | Pipeline JSON validation failures (write-time) | pipeline-contract §13.1 |
| `pipeline.import.*` | Pipeline import failures | pipeline-contract §13.2 |
| `pipeline.execution.*` | Pipeline execution failures (run-time) | pipeline-contract §13.3 |
| `pipeline.node.*` | Individual node execution failures | pipeline-contract §13.4 |
| `pipeline.staging.*` | Tempdb / staging failures | pipeline-contract §13.5 |
| `type_mapping.*` | Type mapping warnings (not errors — in response `warnings` array) | pipeline-contract §13.6 |
| `auth.api_key.*`, `auth.permission.*`, `auth.session.*`, `auth.login.*`, `auth.csrf.*`, `auth.password.*` | Authentication / authorization errors | pipeline-contract §13.7 (defined in [Auth §9](auth.md#9-auth-errors)) |
| `datasource.*` (incl. `datasource.validation.*`) | Datasource CRUD, validation, driver availability | pipeline-contract §13.8 (defined in [Datasources §9](datasources.md#9-validation-rules)) |
| `template.*` (incl. `template.validation.*`) | Template CRUD, validation failures (incl. import cycles: `template.validation.import_cycle`) | pipeline-contract §13.9 (defined in [Templates §7](templates.md#7-validation-rules)) |
| `result.*` | Result cursor retrieval failures | pipeline-contract §13.10 (defined in [REST API §7](rest-api.md#7-result-delivery)) |
| `rate_limit.exceeded` | Rate limit hit (single code for all layers) | pipeline-contract §13.11 |
| `rate_limit.unavailable` | The limiter could not decide; the request is refused (fail closed) | pipeline-contract §13.11 |
| `idempotency.*` | Idempotency-key conflicts | pipeline-contract §13.11 |
| `page.*` | Private page designs, site settings, and saved samples | pipeline-contract §13.29 |
| `shape.*` | Private shape versions | pipeline-contract §13.30 |
| `content.*` | Private editorial content records | pipeline-contract §13.31 |
| `workspace.*` | Workspace resolution, membership and provisioning refusals | pipeline-contract §13.12 (defined in [Auth §5](auth.md#5-oidc-login-flow)) |
| `pipeline.version.*`, `pipeline.release.*`, `pipeline.promotion.*` | Draft/release version lifecycle and environment promotion — plus one WARNING, `pipeline.release.template_needs_review` (7e), returned in the release response's `warnings` array, never as an error | pipeline-contract §13.13 (defined in [Versioning](versioning.md)) |
| `pipeline.check.*` | Release checks — the server-run cross-checks gating release | pipeline-contract §13.17 |
| `pipeline.script.*` | SCRIPT node execution-time refusals (input contract, pool, gate, invariants, strict) | pipeline-contract §13.18 |
| `template.version.*` | Template draft/release lifecycle | pipeline-contract §13.9 (defined in [Versioning](versioning.md)) |
| `semantics.*` | The learned semantic layer: recording, evidence, duplicate and drift refusals | pipeline-contract §13.15 (defined in the [learned-semantic-layer design record](superpowers/specs/2026-09-11-learned-semantic-layer-design.md)) |
| `mcp.*` | The MCP surface's own refusals (the resource surface's not-found is the JSON-RPC protocol's, not a code) | pipeline-contract §13.16 (defined in [MCP §6.2](mcp-server.md#62-tool-definitions)) |
| `parameter.*` (`parameter.validation.*`, `parameter.evaluate.*`, `parameter.version.*`, `parameter.release.*`, `parameter.import.*`, `parameter.authoring.*`, `parameter.not_found`, `parameter.in_use`) | The parameter engine (#194): a parameter set's save-time validation, the evaluate runtime's whole-request and per-parameter refusals (the per-parameter ones are reported in `state.errors[]` of a 200, never as a response status), and the `template.*` twins of the lifecycle | pipeline-contract §13.20 (defined in the [parameter-engine design record](superpowers/specs/2026-09-21-parameter-engine-design.md) §10) |
| `visualization.*` (`visualization.validation.*`, `visualization.version.*`, `visualization.release.*`, `visualization.import.*`, `visualization.authoring.*`, `visualization.test.*`, `visualization.not_found`) | The visualization artifact (#10): save-time validation, the lifecycle, the D56 release gate, the test sessions | pipeline-contract §13.22 (defined in [Dashboards](dashboards.md)) |
| `dashboard.*` (`dashboard.validation.*`, `dashboard.version.*`, `dashboard.release.*`, `dashboard.import.*`, `dashboard.authoring.*`, `dashboard.runtime.*`, `dashboard.refresh.*`, `dashboard.key.*`, `dashboard.not_found`) | The dashboard artifact (#10): save-time validation, the lifecycle, the runtime and the `dashboard` key kind | pipeline-contract §13.23 (defined in [Dashboards](dashboards.md)) |
| `schedule.*` (incl. `schedule.validation.*`, `schedule.run.*`, `schedule.limit.*`) | Schedule save-time validation, state conflicts and not-found (#9) — never raised while a schedule fires; a run that could not start is a `not_started` run (§24) | pipeline-contract §13.19 (defined in [Scheduler](scheduler.md)) |
| `request.*` | The platform's request refusals: `413 request.body_too_large` from the body-cap filter on `/api/v1` and `/mcp`, before any handler or parser (#279); and `400 request.query_too_long` from the search-owning services for a search term over 200 characters after the trim (#504b) | pipeline-contract §13.21 |
| `navigation.*` (`navigation.request.*`, `navigation.view.*`, `navigation.metadata.*`) | The session-only navigation trees (#464): a malformed, foreign or stale tree request or continuation (400), an unavailable promotion view (503, `Retry-After`), one node over the page budget (503) | pipeline-contract §13.24 (defined in [REST API §24](rest-api.md#24-first-party-navigation-trees)) |
| `lake.catalog.*` | The managed lake's catalog refusals (#785): a write the lease fence refused (`lake.catalog.fenced`), a catalog in restore (`lake.catalog.restoring`), and a commit whose outcome the connection lost (`lake.catalog.outcome_unknown` — never retried blind) | pipeline-contract §13.25 |
| `lake.delivery.*` | Delivery structure and landing refusals | pipeline-contract §13.25 |
| `lake.append.*` | Managed append structure, barrier and publication refusals | pipeline-contract §13.25 |
| `lake.definition.*` | The managed lake's table definitions (#798): an unknown table or version, a lifecycle refusal (`not_draft`, `not_released`, `version_conflict`, `applied_version`, `name_taken`), an invalid body, a change the supported-change policy will not apply (`reviewed_change`, `breaking_change`), a table changed outside DP (`drift`), a table another operation holds (`table_busy`), and authoring off in this environment (`authoring_disabled`) | pipeline-contract §13.25 (defined in [Lake §4](lake.md#4-the-supported-change-policy)) |
| `lake.maintenance.*` | The managed lake's maintenance passes (#958): the remover's clock-skew refusal (`lake.maintenance.clock_skew`), a pass's result and never a route's status; and its maintenance runs (#957): a commit refused because the run's deadline had passed (`lake.maintenance.deadline`, recorded in the run row, never an HTTP response) | pipeline-contract §13.25 (defined in [Lake §10](lake.md#10-removal-and-cleanup) and [Lake §11](lake.md#11-maintenance-runs)) |

**Removed 2026-08-07** (D5): the `auth.rate_limit.*` domain (folded into `rate_limit.exceeded`), the `template.import.*` domain (folded into `template.validation.*`), the `idempotency_key.*` spelling (now `idempotency.*`), and `result.claim_check_expired` (now `result.expired` under the D9 result model).

---

## 17. HTTP Status Code Conventions

**Source:** [REST API §2](rest-api.md#2-design-principles)
**Used by:** every spec that defines HTTP behavior.

| Code | Meaning | When used |
|---|---|---|
| `200 OK` | Success (synchronous); SSE stream established | GET, PUT (update), successful POST |
| `201 Created` | Resource created | POST that creates a new entity |
| `204 No Content` | Success, no body | DELETE |
| `400 Bad Request` | Client-side validation failure | All `pipeline.validation.*`, `template.validation.*`, `datasource.validation.*`, `result.format_unsupported` |
| `401 Unauthorized` | Auth missing or invalid | `auth.api_key.missing`, `auth.api_key.invalid`, `auth.session.*` |
| `403 Forbidden` | Auth valid but the role does not hold the permission, or the route declares none | `auth.role_required`, `auth.permission.undeclared`, `auth.csrf.*` |
| `404 Not Found` | Resource doesn't exist | `pipeline.execution.not_found`, `result.execution_not_found`, etc. |
| `409 Conflict` | State conflict | `pipeline.import.version_conflict`, `result.execution_incomplete`, `idempotency.key_reused_for_different_request` |
| `410 Gone` | Resource expired / terminally unavailable | `result.expired`, `result.execution_failed` |
| `429 Too Many Requests` | Rate limited | `rate_limit.exceeded`, `rate_limit.unavailable`, `pipeline.execution.concurrency_limit` |
| `413 Content Too Large` | Request body over the platform cap (#279) | `request.body_too_large` |
| `500 Internal Server Error` | Server error | Uncaught exceptions, `pipeline.staging.*` |
| `502 Bad Gateway` | Upstream failure | `pipeline.node.datasource_connection_failed`, `pipeline.node.query_execution_failed` |
| `503 Service Unavailable` | Service not ready, or a transient fault of a store it depends on | Readiness check failure, `result.storage_unavailable` (#487), `pipeline.script.pool_exhausted` |
| `504 Gateway Timeout` | Execution timeout | `pipeline.execution.timeout`, `pipeline.node.query_timeout` |

---

## 18. `ExecutionTrigger` — how execution was initiated

**Source:** [REST API §10.2](rest-api.md#102-get-execution-metadata)
**Used by:** rest-api, mcp-server, persistence.

| Value | Description |
|---|---|
| `UI` | User clicked "Run" in the pipeline editor |
| `REST` | Direct REST API call (programmatic client) |
| `MCP` | MCP tool invocation (agent) |
| `PIPELINE` | Spawned by a parent execution's PIPELINE node (pipeline composition; metadata-db §4.6 lineage columns link the family) |
| `ENDPOINT` | A published endpoint served a `GET` request on the published tree (074; re-rooted to `/api/<category>/<version>/<path…>` by 172). The execution runs in-process as the endpoint's workspace, `executed_by` is the key's owner with `executed_by_key_kind = endpoint` (§18A — the run lists for admins only, D11), and the serve's audit row carries the key id |
| `SCHEDULE` | A schedule fired it (#9, V38) — a cron occurrence, a `latest` catch-up or a Run now. `executed_by` is the system identity, `executed_by_key_kind` is null, and the run is visible to every member with `execution.read` (R3); the schedule's run (`schedule_runs.execution_id`) links back to it |
| `DASHBOARD` | A dashboard refresh started it (#10 L2, V43). The delegated act (D50): `executed_by` is the refreshing person, who needs `dashboard.execute` and not `pipeline.execute`; the run streams into the refresh's bounded collector, writes NO stored result, is linked to its refresh by `dashboard_refresh_executions` and is cancelled only through that refresh's abort ([Dashboards §5](dashboards.md#5-the-runtime)) |
| `SCHEDULED` | **Never shipped — superseded by `SCHEDULE` (#9) before any row carried it.** The old future placeholder, kept here only because this document never removes a value; no CHECK admits it |
| `WEBHOOK` | (Future) External webhook trigger |

> **Declaration reality (2026-08-10).** Declared in the `dag` module, for the same layering reason as `ExecutionStatus` (§10) and `SseEventType` (§11): the executor owns the execution repository that persists `pipeline_executions.trigger`, and it sits below `web`. This document, [rest-api](rest-api.md) and [metadata-db](metadata-db.md) remain the wire authorities.

---

---

## 18A. `ExecutedByKeyKind` — which kind of credential started an execution

**Source:** [metadata-db §4.6](metadata-db.md#46-pipeline_executions) (`pipeline_executions.executed_by_key_kind`, V30), [REST API §10.2](rest-api.md#102-get-execution-metadata)
**Used by:** dag (`ExecutedByKeyKind`, the own-runs predicate), rest-api, mcp-server.

Roles design D11 (2026-09-20). `executed_by` names the user a run belongs to — the session's user, or a key's OWNER. This value says which KIND of credential started it when a key did; **null means a signed-in session**. The values mirror [`ApiKeyKind`](#8a-apikeykind--what-an-api-key-is)'s wire names, but the enum is `dag`'s own: the executor does not depend on auth and does not care what a key IS, only how the run is attributed.

| Value | Description |
|---|---|
| `user` | A user API key (REST or MCP): the run is the key owner's, listed as their own |
| `endpoint` | A published endpoint's key. `executed_by` still names the key's owner (the concurrency slot and the audit trail need a user), but the run is NOT that person's: the own-runs filter excludes it, so it lists for workspace admins only — and for the endpoint key itself through the serve audit row (auth.md §7.7) |
| `server` | Reserved for the promotion peer's credential; nothing writes it today |
| `dashboard` (L5, #367, V45) | A delegated dashboard refresh's key (D50): `executed_by` names the key's own `service` identity and the run is the key's — the own-runs predicate reads it as the key's own, and the refresh's row names the key in `principal_key_id` |

The CHECK (`chk_executions_executed_by_key_kind`) admits these four and NULL. V30 backfilled `ENDPOINT`-triggered rows to `endpoint` and `MCP` rows to `user`; REST and UI rows stayed NULL (a REST run may have been a key or a cookie, and NULL reads as "a person's run", which is what those rows meant).

---

## 19. `LearnedFactKind` — what a learned fact is about

**Source:** [Learned semantic layer design §4](superpowers/specs/2026-09-11-learned-semantic-layer-design.md) (the ruling); the `chk_learned_facts_kind` CHECK of [Metadata DB §4.18](metadata-db.md#418-learned_facts) is the enforcing copy.
**Used by:** datasources (`LearnedFactKind`, the recorder), mcp-server (`semantics_record`'s `kind` enum, derived), the introspection enrichment, the UI.

**Closed.** No `type`, `nullable`, `key`, `comment`, `partition` or `row_count` kind exists and none will (D-S2: nothing JDBC metadata already provides is stored — introspection stays the source for those and is what facts are checked against). Each kind belongs to exactly one scope; the database states the same rule in `chk_learned_facts_kind_scope`. Three sources — this table, the CHECK's list, the Kotlin enum — are held to one truth by `LearnedFactKindSpecDriftTest`.

| Value | Scope | Meaning | Example fact |
|---|---|---|---|
| `unit` | `DATASOURCE` | The unit of a numeric column | "reading is in the standard unit named by `unit` (°C, mm, m/s) — never tenths" |
| `time_zone` | `DATASOURCE` | What a timestamp's wall-clock means | "occurred_at is naive local time (Europe/Berlin); no UTC offset" |
| `sampling` | `DATASOURCE` | The population relation of a table | "1-in-16 deterministic hash sample of all events; multiply counts by 16 to estimate" |
| `grain` | `DATASOURCE` | One row is one what | "one row per (sensor, day, element)" |
| `window` | `DATASOURCE` | The data's coverage in time | "2024-01-01 → 2025-12-31 inclusive" |
| `enum_meaning` | `DATASOURCE` | What a coded value means | "status 3 = shipped, 4 = returned" |
| `join` | `DATASOURCE` | How two tables relate | "orders.customer_id → customers.id, many-to-one" |
| `caveat` | `DATASOURCE` | A trap | "cal_date is ISO-8601 TEXT — cast to DATE before joining a DATE column" |
| `format` | `DATASOURCE` | Encoding of a text column | "holiday_name is '' (never NULL) on a non-holiday" |
| `definition` | `WORKSPACE` | A business measure or entity | "revenue = SUM(amount); tips and tolls excluded" |
| `exclusion` | `WORKSPACE` | What a business question leaves out | "regions means the five named ones; drop 'Unknown' and 'N/A'" |
| `preference` | `WORKSPACE` | How this organisation wants a thing computed | "share comparisons within mode only — the events feed is a sample" |

**Trust** (the companion state, design §5 — not an enum a caller supplies): `asserted` (no evidence — or a `definition`/`exclusion`/`preference`, a choice, whatever it carries; C.2 2026-09-13) → `observed` (evidence ran at record time, data-kind facts only) → `verified` (a human confirmed); the mechanical demotions `needs_review` (the table's column set changed around a still-resolving ref) and `stale` (a referenced column or table no longer exists); and `retired` (explicit, with a reason — never a delete). Written as the `chk_learned_facts_trust` CHECK.

## 20. `CheckRunVerdict` — a release check's outcome (140)

**Source:** [pipeline-contract §13.17](pipeline-contract.md#1317-release-checks); the `chk_pipeline_check_runs_verdict` CHECK of [Metadata DB §4.20](metadata-db.md#420-pipeline_check_runs) is the enforcing copy; the Kotlin enum is `CheckRunVerdict` (pipeline-contract `ReleaseCheckGate.kt`).
**Used by:** pipeline-contract (the release gate), application (the check runner), mcp-server (`pipelines_run_checks`), rest-api (§5.16), the UI.

| Value | Meaning |
|---|---|
| `pass` | The server's observed value satisfied the check's expectation |
| `fail` | The run produced a value and it did NOT satisfy the expectation |
| `error` | No verdict could be formed — datasource unreachable, statement refused, or a result shape the expectation cannot compare (a `value`/`range` check requires exactly one row and one column). The run row's `message` says which. Never silently a `fail` |

**Closed.** A release refuses on `fail` OR `error` alike (versioning §5.3 precondition 4) — the distinction exists for the human reading the dialog, not for the gate.

---

## 21. `CheckRunVia` — who commissioned a check run (140)

**Source:** [pipeline-contract §13.17](pipeline-contract.md#1317-release-checks); the `chk_pipeline_check_runs_via` CHECK of [Metadata DB §4.20](metadata-db.md#420-pipeline_check_runs); the Kotlin enum is `CheckRunVia`.
**Used by:** application (the check runner), mcp-server, rest-api, the UI.

| Value | Meaning |
|---|---|
| `mcp` | The `pipelines_run_checks` tool |
| `rest` | `POST /pipelines/{id}/versions/{version}/checks/run` |
| `ui` | The release dialog / version page's run action |
| `release` | The release gate's own fresh run (versioning §5.3 precondition 4) |

**Closed.** The run rows are append-only; `via` is the record of WHICH surface commissioned each one.

---

## 22. `MissedRunPolicy` — what a schedule does about occurrences it missed (#9)

**Source:** [Scheduler §4](scheduler.md#4-missed-occurrences-overlap-and-run-now); the `chk_schedules_missed_run_policy` CHECK of [Metadata DB §4.22](metadata-db.md#422-schedules); the Kotlin enum is `MissedRunPolicy` (scheduler `ScheduleModel.kt`).
**Used by:** scheduler, rest-api §20.

| Value | Meaning |
|---|---|
| `skip` | The default. Occurrences missed during an outage are recorded as ONE `skipped` / `missed` summary run; the next future occurrence runs |
| `latest` | The latest missed occurrence runs once (`origin = catch_up`) if it is at most `catch-up-max-age-seconds` old; the earlier ones are summarized as missed |

**Closed.** Paused and blocked time is never "missed" under either policy — resume and unblock recompute from now.

---

## 23. `RunOrigin` — why a schedule run exists (#9)

**Source:** [Metadata DB §4.23](metadata-db.md#423-schedule_runs) (`chk_schedule_runs_origin`); the Kotlin enum is `RunOrigin`.
**Used by:** scheduler, rest-api §20.

| Value | Meaning |
|---|---|
| `cron` | An occurrence of the schedule's pattern, recorded by the dispatcher; `scheduled_at` is the occurrence |
| `catch_up` | The `latest` policy's one run for an outage; keeps the missed occurrence's `scheduled_at` |
| `manual` | Run now; `scheduled_at` is null, `requested_by` names the person |

---

## 24. `RunState` — a schedule run's state (#9)

**Source:** [Scheduler §5](scheduler.md#5-runs-states-and-reasons) (states and every reason); [Metadata DB §4.23](metadata-db.md#423-schedule_runs) (`chk_schedule_runs_state`); the Kotlin enum is `RunState`.
**Used by:** scheduler, web (the pipeline executor maps execution terminals onto it), rest-api §20.

| Value | Meaning |
|---|---|
| `queued` | Recorded, waiting for admission |
| `starting` | The start claim is committed; the launch is in progress |
| `running` | The execution's record exists |
| `succeeded` | The execution succeeded |
| `failed` | The execution failed |
| `cancelled` | Someone cancelled the execution |
| `aborted` | The execution was aborted — an instance shutdown |
| `unknown` | Nobody can say whether its work happened. **Blocks the schedule** |
| `not_started` | Definitively never started (capacity, a refusal before launch) |
| `skipped` | Never attempted, by policy (missed, overlap, paused, blocked, deleted) |

`queued`, `starting` and `running` are ACTIVE — at most one per schedule. The run's `reason` column carries the why; the reasons are strings the scheduler and the executor define (Scheduler §5), not a closed enum.

---

## 25. `TrailKind` — one row of a run's trail (#9)

**Source:** [Metadata DB §4.24](metadata-db.md#424-schedule_run_events) (`chk_schedule_run_events_kind`); the Kotlin enum is `TrailKind`.
**Used by:** scheduler, rest-api §20.11.

| Value | Meaning |
|---|---|
| `recorded` | The run was recorded — an occurrence, a catch-up or a Run now |
| `capacity_retry` | No capacity slot; retried 30 s later |
| `claimed` | The start claim committed; `details.execution_id` is the minted reference |
| `execution_started` | The execution's record exists |
| `not_started` | Definitively not started; `reason` says why |
| `skipped` | Skipped by policy |
| `finished` | A terminal outcome, read from the execution |
| `unknown` | The outcome is unknown; the schedule blocks |
| `updated_after_unknown` | A real terminal arrived after `unknown` — the same run, updated; the block stays |
| `unblocked` | A person unblocked the schedule this run had blocked |
| `notification_enqueued` | The outbox queued a notice for this run's transition (V51, #442b); `details` carry the notice id, its outcome and the queued/refused counts — never an address |
| `notification_sent` | The relay accepted one delivery ([§44](#44-deliverystate--one-recipients-copy-of-a-notice-442b) `accepted`) |
| `notification_failed` | One delivery ended `failed`; `details.code` says why |
| `notification_uncertain` | One delivery may have been sent and is not retried automatically (`uncertain`) |

**Append-only.** A trail row is never changed or removed; the run row is the projection of its latest row.

---

## 26. `ParameterCardinality` — how many values one parameter carries (#194)

**Source:** [Pipeline Contract §6.1/§6.2](pipeline-contract.md#61-schema) (a pipeline parameter's optional `cardinality`) and the [parameter-engine record §3.2](superpowers/specs/2026-09-21-parameter-engine-design.md) (a parameter set's); the Kotlin enum is `ParameterCardinality` (`typesystem`, `ParameterDeclaration.kt`).
**Used by:** pipeline-contract, the parameter engine (#194's later lanes).

| Value | Meaning |
|---|---|
| `SINGLE` | One value. The default when the key is omitted, and the only value a pipeline parameter accepts today |
| `MULTI` | A JSON array of distinct values of the declared type; `[]` reads as nothing chosen. Refused on a pipeline parameter (`pipeline.validation.cardinality_unsupported`) until the dashboard round adopts list binding |

**Closed.** Any other value is refused where it arrives (`cardinality_unsupported` on a pipeline).

---

## 27. `ParameterKind` — the two kinds of control (#194)

**Source:** the [parameter-engine record §3.2, P23](superpowers/specs/2026-09-21-parameter-engine-design.md); the Kotlin enum is `ParameterKind` (`parameters`, `ParameterSetModel.kt`).
**Used by:** the parameter engine; its REST/MCP surfaces (lane D).

| Value | Meaning |
|---|---|
| `INPUT` | A value the user TYPES. Always `SINGLE`; its initial value is hard-coded (`default_value`) or comes from a one-row template (`source.template`) |
| `SELECT` | A value the user PICKS. `SINGLE` or `MULTI`; its options are hard-coded (`source.constants`) or come from a template (`source.template`) |

**Closed.** Any other value is `parameter.validation.kind_invalid`. A third, caller-supplied `FIXED` kind was considered and rejected by the owner (the record's §13).

---

## 28. `SelectorSourceKind` — where a parameter's options or initial value come from (#194)

**Source:** the [parameter-engine record §3.3/§3.4](superpowers/specs/2026-09-21-parameter-engine-design.md); the Kotlin enum is `SelectorSourceKind` (`parameters`), DERIVED from which of `source`'s keys is present — it is never a wire key itself.
**Used by:** the parameter engine.

| Value | The `source` shape | Meaning |
|---|---|---|
| `constants` | `{"constants": [{value, display_value, is_default}, …]}` | Options the author wrote into the definition — the default way to populate a select; no datasource, no query. `SELECT` only |
| `template` | `{"template": {"id", "version"}, "datasource": "<name>"}` | A pinned `sql` template run on a datasource: a `SELECT`'s option rows, or an `INPUT`'s one-row initial value |

**Closed.** A `source` stating both or neither is `parameter.validation.source_ambiguous`; `constants` on an `INPUT` is `source_not_allowed`.

---

## 29. `PresentationControl` — how a renderer may show a parameter (#194)

**Source:** the [parameter-engine record §3.7, P23c](superpowers/specs/2026-09-21-parameter-engine-design.md); the Kotlin enum is `PresentationControl` (`parameters`). Which values a parameter may name depends on kind × cardinality × type — the record's §3.7 table; the first allowed value of a row is the derived default a renderer receives when none is stated.
**Used by:** the parameter engine (validation and echo only — nothing reads it for meaning, binding or evaluation).

| Value | Allowed on |
|---|---|
| `text` | `INPUT` of every type but `BOOLEAN` (the derived default for `STRING`/`BINARY`) |
| `textarea` | `INPUT` `STRING`/`BINARY` |
| `number` | `INPUT` numeric (`INTEGER`, `BIGINTEGER`, `DECIMAL`, `BIGDECIMAL`) — the derived default |
| `toggle` | `INPUT` `BOOLEAN` — the derived default |
| `checkbox` | `INPUT` `BOOLEAN` |
| `calendar` | `INPUT` `DATE` — the derived default |
| `clock` | `INPUT` `TIME` — the derived default |
| `datetime` | `INPUT` `TIMESTAMP` — the derived default |
| `dropdown` | `SELECT` `SINGLE` and `MULTI` — the derived default of both |
| `radio` | `SELECT` `SINGLE` |
| `list` | `SELECT` `SINGLE` and `MULTI` |
| `checkboxes` | `SELECT` `MULTI` |

**Closed but additive** — a new value is a change-log row, never a bump. An unknown value is `parameter.validation.presentation_invalid`; a known one outside its row is `control_not_applicable`.

---

## 30. `NumericFormatKind` — a numeric parameter's display format (#194)

**Source:** the [parameter-engine record §3.7](superpowers/specs/2026-09-21-parameter-engine-design.md); the Kotlin enum is `NumericFormatKind` (`parameters`), the `kind` of a numeric `presentation.format`. A temporal type's format is a `pattern` instead; `STRING`/`BOOLEAN`/`BINARY` take none.
**Used by:** the parameter engine (validation and echo only).

| Value | Meaning |
|---|---|
| `plain` | The number as it is |
| `currency` | The deployment's currency, carried once per evaluate response as `org` (`datapipelines.org.currency-symbol` / `-name`). Decimal places come from `scale`, never from here |
| `percent` | As a percentage |

**Closed.** Any other value — or a `kind` on a non-numeric type — is `parameter.validation.format_invalid`.

---

## 31. `RendererKind` — what a visualization's configuration targets (#10)

**Source:** the [dashboard implementation spec §3.1](superpowers/specs/2026-09-28-dashboard-implementation-spec.md) (D4, D13) and, for `chart`, the neutral chart grammar design record (2026-11-06, §4.2 and §5.1; issue #860); the Kotlin enum is `RendererKind` (`visualization`, `VisualizationModel.kt`), `renderer.kind` of a visualization ([Dashboards §2.1](dashboards.md)).
**Used by:** the visualization module; the client runtime's adapters (L3).

| Value | Meaning |
|---|---|
| `chart` | A chart document v1 (`renderer.version` `"1"`): a library-neutral `mark` + `encoding`, judged by the JSON Schema served at `/schemas/chart/1/` and drawn by the product's own chart engine; v1 has the fifteen types of [§63](#63-charttype--the-chart-types-the-engine-draws-985) |
| `table` | A table of labelled columns ([Dashboards §2.1.2](dashboards.md)) |
| `kpi` | A single value with no label of its own, titled by its card heading; optional format and comparison (`comparison.label` names the comparison line) |
| `html` | RESERVED — authored HTML (D13, D46); refused in round one |
| `svg` | RESERVED — authored SVG (D13, D46); refused in round one |

**Closed.** An unknown value — and, in round one, `html` or `svg` — is `visualization.validation.renderer_unsupported`; an unknown value carries `details.reason` `unknown_kind` and the message lists the allowed kinds. A kind retired earlier (#860) is refused the same way, as any unknown kind.

---

## 32. `AssertionKind` — what a visualization test case asserts (#10)

**Source:** the spec's §3.1 `tests.cases[].assertions` (D34, D56 (a)); the Kotlin enum is `AssertionKind` (`visualization`).
**Used by:** the visualization module; the agent's test session (L4).

| Value | Argument | Meaning |
|---|---|---|
| `rendered` | — | The renderer reported completion; on a chart the mechanical check judges it from the chart engine's canonical render (`state` `rendered` with at least one mark, or `no-data` over zero rows) |
| `mark_count` | `equals` (≥ 0) | A chart's drawn marks, counted by its type — for a bar, one of the fifteen types of [§63](#63-charttype--the-chart-types-the-engine-draws-985), the distinct category × series cells with a non-null value; every type's count is the visualization tools' `tests` description ([MCP server §6.2.52](mcp-server.md#6252-visualizations_create)); the mechanical check judges it from the chart engine's canonical render of the case's rows at 640 × 400 (a `refused` or `too-small` render fails it) |
| `no_console_errors` | — | No console error while rendering |
| `text_visible` | `text` | A title, legend or cell string is visible; on a chart the mechanical check judges it against the texts the canonical render SHOWS (a cut label shows its cut text) and fails it when none contains the string — unjudged only on a host without the JavaScript runtime |
| `no_data` | — | The case expects the empty state (a chart: no mark to draw) |
| `value_visible` | `text` | A KPI value is visible |

**Closed.** An unknown kind, a missing argument or an argument the kind does not take is `visualization.validation.test_case_invalid`.

---

## 33. `TestRunStatus` — a visualization test run's state (#10)

**Source:** the spec's §2.1 and §11.2; the `CHECK` of `visualization_test_runs.status` (V42, [metadata-db §4.32](metadata-db.md)). The Kotlin enum is `TestRunStatus` (`visualization`); the tests lane (L4) writes the rows.
**Used by:** the release gate (L4), the test-session routes.

| Value | Meaning |
|---|---|
| `RUNNING` | A session is open; no verdict yet |
| `GREEN` | Every case's verdict green AND the server's mechanical test passed at submit |
| `RED` | A case red, or the mechanical test failed |
| `INCOMPLETE` | A case has no verdict |
| `EXPIRED` | The session timed out unsubmitted, or the version's content moved on — never qualifies a release |

**Closed.** The database's `chk_visualization_test_runs_status` refuses any other value.

---

## 34. `DashboardObjectType` — the `type` of a dashboard object (#10)

**Source:** the spec's §3.2 (D15, D17); the Kotlin enum is `DashboardObjectType` (`visualization`). Every object carries its type, and each list admits exactly one.
**Used by:** the visualization module; the runtime's object-directed events (L2, the spec's §8.3).

| Value | The list it sits in |
|---|---|
| `visualization` | `visualizations[]` — an occurrence of a pinned visualization release |
| `group` | `groups[]` — a container (D47) |
| `refresh` | `actions[]` — the one action kind of round one |
| `action_control` | `action_controls[]` — a button, or a parameter's automatic binding |

**Closed.** A missing type, or one that is not its list's, is `dashboard.validation.body_invalid` (`details.reason = wrong_object_type`).

---

## 35. `ActionScope` — what a refresh action targets (#10)

**Source:** D55 (superseding R11/D18's empty-list shorthand); the Kotlin enum is `ActionScope` (`visualization`).
**Used by:** the visualization module; the runtime's refresh request (L2).

| Value | Meaning |
|---|---|
| `all` | Every visualization of the dashboard; the action carries no targets |
| `targets` | Exactly the action's non-empty `targets` list |

**Closed.** Any other value is `dashboard.validation.body_invalid`; `targets` with no list, or `all` with one, is `dashboard.validation.empty_targets`.

---

## 36. `StateSetting` — a parameter-state override (#10)

**Source:** D20 and the record's §4.4; the Kotlin enum is `StateSetting` (`visualization`), each dimension (`visible`, `enabled`) of a `parameter_state` override.
**Used by:** the visualization module; the runtime's parameter operation (L2).

| Value | Meaning |
|---|---|
| `inherit` | The parameter engine's own state |
| `force_true` | Shown / enabled whatever the engine says |
| `force_false` | Hidden / disabled whatever the engine says — the value is still submitted (D23) |

**Closed.** Any other value is `dashboard.validation.body_invalid`.

---

## 37. `LayoutPosition` — a layout region (#10)

**Source:** R6 and the record's §7.4; the Kotlin enum is `LayoutPosition` (`visualization`) — `layout.parameter_set.position` and a parameter placement's `region`.
**Used by:** the visualization module; the client runtime's layout (L3).

| Value | Meaning |
|---|---|
| `left` | The left region |
| `right` | The right region |
| `top` | Above the grid |
| `bottom` | Below the grid |

**Closed.** Any other value is `dashboard.validation.body_invalid`.

---

## 38. `RefreshStatus` — a dashboard refresh's state (#10)

**Source:** [Dashboards §5](dashboards.md#5-the-runtime), the implementation spec's §2.2; the Kotlin enum is `RefreshStatus` (`visualization`) — the CHECK of `dashboard_refreshes.status` (V43) and `refresh_completed.status` on the stream.
**Used by:** the visualization module, the dashboard runtime, rest-api §23.3, metadata-db §4.34.

| Value | Meaning |
|---|---|
| `RUNNING` | Admitted and running. The only non-terminal value; a row with `finished_at` NULL |
| `COMPLETED` | Every target produced data (or the no-data state) |
| `PARTIAL` | Some targets did, some did not — including a refresh that crossed `max-bytes-per-refresh` |
| `FAILED` | No target produced anything |
| `ABORTED` | An abort was requested, the client stayed away past the disconnect grace, or the process stopped |
| `TIMED_OUT` | The refresh's own deadline passed — or a `RUNNING` row an instance crash left was closed by the sweeper |

**Closed.** A refresh refused at admission has NO status: it writes no row.

---

## 39. `EvaluationCaller` — who ran a parameter-set evaluation (#376)

**Source:** the [parameter-set workspace spec](superpowers/specs/2026-10-02-parameter-set-workspace-spec.md) §2.1 (R2) and the owner's §11.10 ruling; the Kotlin enum is `EvaluationCaller` (`parameters`) — the CHECK of `parameter_evaluations.caller` (V48). Every evaluate names one in its REQUIRED `EvaluationAttempt`.
**Used by:** the parameter engine's recorder, the History tab's Caller column, metadata-db §4.37.

| Value | Meaning |
|---|---|
| `PAGE` | The Parameter Sets page's observed evaluation (`POST /api/v1/parameter-sets/{id}/evaluations`, rest-api §21.5) — the record's id is the client-minted `evaluation_id` |
| `DASHBOARD` | The dashboard runtime — its parameters route, or a refresh's evaluation (the record's `correlation_id` is then the refresh id) |
| `PIPELINE` | **Dormant.** Declared so no migration widens the CHECK later; the recorder refuses it until a pipeline binds a parameter set (the engine record's §13) |
| `REST` | `POST /api/v1/parameter-sets/{id}/evaluate` |
| `MCP` | The `parameter_sets_evaluate` tool |

**Closed.** The value is code-chosen per call site, never read from a request.

---

## 40. `ParameterEvaluationStatus` — a parameter-set evaluation record's state (#376)

**Source:** the workspace spec §2.1 with the owner's §11.7 ruling (`ABORTED`); the Kotlin enum is `ParameterEvaluationStatus` (`parameters`) — the CHECK of `parameter_evaluations.status` (V48). Its four terminal words are `EvaluationOutcome`'s (#375).
**Used by:** the recorder, the stale sweep (metadata-db §8.5), the History tab, metadata-db §4.37.

| Value | Meaning |
|---|---|
| `RUNNING` | Admitted, not yet ended. The only non-terminal value; a row with `finished_at` NULL |
| `COMPLETED` | A response was produced; `valid` carries its flag (an invalid form is COMPLETED with `valid = false`, never a failure) |
| `ABORTED` | The caller stopped it — the observed route's disconnect grace or a shutdown |
| `TIMEOUT` | The whole-request `parameter.evaluate.timeout` (`outcome_code` names it) |
| `FAILED` | A whole-request refusal after work began (`outcome_code`, e.g. `parameter.evaluate.response_too_large`), or a defect (`outcome_code` NULL) |
| `INCOMPLETE` | No terminal write ever landed (an instance crash, a refused write) — written ONLY by the stale sweep; never claims a timeout |

**Closed.** A request refused before admission (`parameter.evaluate.unknown_parameter`) has NO status: it writes no row.

---

## 41. `QueryAttemptOutcome` — one statement attempt's outcome (#376)

**Source:** the workspace spec §2.2 with the owner's §11.7 ruling (`ABORTED`); the Kotlin enum is `QueryAttemptOutcome` (`parameters`) — the CHECK of `parameter_evaluation_queries.outcome` (V48). NULL while the statement is in flight.
**Used by:** the recorder, the record detail's attempt table, metadata-db §4.38.

| Value | Meaning |
|---|---|
| `EXECUTED` | The statement ran and its rows were read (`row_count`) — whatever the parameter then made of them |
| `REFUSED` | It never ran: a render failure, a datasource the workspace cannot see or reach, a missing bind, too many binds, the read-only gate, a full bulkhead — `refusal_code` names which |
| `FAILED` | It ran and failed — a driver error, its own statement timeout, a forbidden table (`error_code`; none for a runtime defect) |
| `TIMEOUT` | The evaluate deadline abandoned it (cancel + discard); the worker may still be running — no end stamp |
| `ABORTED` | Its evaluation's caller stopped it, so it was abandoned the same way — never claimed as a TIMEOUT |

**Closed.** A constants selector and a plain-default input run no statement and have no row.

---

## Cross-Reference: Where Each Enum Is Authored

| Enum | Authoring spec | Consuming specs |
|---|---|---|
| `LogicalType` | type-system | pipeline-contract, templates, dag-executor, staging, mcp-server |
| `NodeType` | pipeline-contract | dag-executor |
| `OutputTarget` | pipeline-contract | dag-executor, staging |
| `WriteMode` | pipeline-contract | dag-executor |
| `Dialect` | type-system | datasources, templates, pipeline-contract, mcp-server |
| `CredentialKind` | [datasources.md §3.4](datasources.md#34-credential-kinds) | metadata-db, rest-api, mcp-server |
| `TemplateEngine` | templates | templates |
| `TemplateType` | template-hierarchy-design | templates, pipeline-contract |
| `StagingEngine` | pipeline-contract | staging, dag-executor |
| `UserKind` | [auth.md §4.7](auth.md#47-key-identities) | auth, metadata-db (the V34 CHECK) |
| `KeyRole` | [auth.md §7.5](auth.md#75-key-roles) | auth, metadata-db (the V34 CHECK), rest-api §16.1 |
| `Permission` | [auth.md §11A](auth.md#11a-roles) / §7.6 | auth, every endpoint and MCP tool |
| `WorkspaceRole` | [auth.md §11A](auth.md#11a-roles) | auth, metadata-db (the V29 CHECKs), rest-api §17, the members dropdown |
| `NodeStatus` | dag-executor | rest-api, mcp-server |
| `ExecutionStatus` | rest-api | dag-executor, mcp-server, persistence |
| `SseEventType` | rest-api | dag-executor, mcp-server |
| `ResultFormat` | rest-api | mcp-server |
| `SslMode` | datasources | datasources |
| `AuthAuditEvent` | auth (+ datasource/mcp event tables in §15) | observability |
| `ExecutionTrigger` | rest-api | mcp-server, persistence |
| `ExecutedByKeyKind` | metadata-db §4.6 (`dag` declares it; §18A here is the wire table) | rest-api, mcp-server, persistence |
| `ApiKeyKind` | [auth.md §7.7](auth.md#77-key-kinds-and-published-endpoint-bindings) | metadata-db, rest-api, mcp-server |
| `LearnedFactKind` | [learned-semantic-layer design §4](superpowers/specs/2026-09-11-learned-semantic-layer-design.md) (§19 here is the wire table) | datasources, metadata-db (the V25 CHECK), mcp-server, rest-api |
| `CheckRunVerdict` | pipeline-contract (`ReleaseCheckGate.kt`; §20 here is the wire table) | metadata-db (the V28 CHECK), application, mcp-server, rest-api, the UI |
| `CheckRunVia` | pipeline-contract (`ReleaseCheckGate.kt`; §21 here is the wire table) | metadata-db (the V28 CHECK), application, mcp-server, rest-api, the UI |
| `MissedRunPolicy`, `RunOrigin`, `RunState`, `TrailKind` | [scheduler.md](scheduler.md) (`scheduler` declares them; §22–§25 here are the wire tables) | metadata-db (the V38 CHECKs), rest-api §20 |
| `ParameterCardinality` | pipeline-contract §6.1 (`typesystem` declares it; §26 here is the wire table) | the parameter engine (#194), rest-api, mcp-server |
| `ParameterKind`, `SelectorSourceKind`, `PresentationControl`, `NumericFormatKind` | the [parameter-engine record §3](superpowers/specs/2026-09-21-parameter-engine-design.md) (`parameters` declares them; §27–§30 here are the wire tables) | rest-api, mcp-server (#194 lane D) |
| `RefreshStatus` | [Dashboards §5](dashboards.md#5-the-runtime) (`visualization` declares it; §38 here is the wire table) | metadata-db (the V43 CHECK), rest-api §23.3, the dashboard runtime |
| `EvaluationCaller`, `ParameterEvaluationStatus`, `QueryAttemptOutcome` | the [parameter-set workspace spec §2](superpowers/specs/2026-10-02-parameter-set-workspace-spec.md) (`parameters` declares them; §39–§41 here are the wire tables) | metadata-db (the V48 CHECKs), the History tab (ui-screens §4.23) |
| `LakeTableStatus`, `LakeApplyState`, `LakeChangeClass` | [lake.md](lake.md) (`lake` declares them; §46–§48 here are the wire tables) | metadata-db (the V54 CHECKs), the lake surfaces (P8) |
| `MaintenanceRunKind`, `MaintenanceRunState`, `MaintenanceOutcome` | [lake.md](lake.md#11-maintenance-runs) (`lake` declares them; §52–§54 here are the wire tables) | metadata-db (the V60 CHECKs), the run's audit event (§15) |
| `IncompleteReason`, `ObserverOutcome`, `ObservedRefType` | [lake.md](lake.md#10-removal-and-cleanup) (`lake` declares them in `maintenance/cleanup`; §58–§60 here are the wire tables) | the run row's `parts_json`, `lake.cleanup.stopped`, the cleanup observer (#964) |
| `StorageRow` | [lake.md](lake.md#10-removal-and-cleanup) (`lake` declares it in `maintenance/inventory`; §62 here is the wire table) | metadata-db (the V64 CHECK), the storage breakdown's read for P8 |
| `LakeDeliveryState`, `LakeDeliveryFailurePhase`, `LakeDeliveryAttemptOutcome` | metadata-db §4.53–§4.54 (`lake` declares them; §49–§51 here are the wire tables) | delivery landing, publication and settlement (the V55 CHECKs) |
| `RendererKind`, `AssertionKind`, `TestRunStatus`, `DashboardObjectType`, `ActionScope`, `StateSetting`, `LayoutPosition` | the [dashboard implementation spec §3](superpowers/specs/2026-09-28-dashboard-implementation-spec.md) (`visualization` declares them; §31–§37 here are the wire tables) | [Dashboards](dashboards.md), metadata-db (the V42 CHECK), rest-api and mcp-server (L1b) |
| The OAuth codes of §65 | [auth.md §8.6](auth.md) (`auth` declares them; §65 here is the wire table) | metadata-db (the V81 and Business V7 CHECKs) |
| `ScheduledJob` | [observability §4.1](observability.md) (`persistence` declares it; §66 here lists the tags) | the `tick_failed` meter |
| `ChartType` | the js-rendered charts design record (2026-11-14, §4.2; `visualization` declares it; §63 here is the wire table) | the `js-rendered` engine module (its templates register the same names and descriptors), the save path from lane F2 |

---

## Validation Discipline

When a spec or code change introduces or renames an enum value:

1. **Update this document first.** This is the source of truth.
2. **Search all specs** for the old spelling — `grep` for the value across `docs/*.md`.
3. **Search the codebase** — `grep` for the value across `modules/**/*.kt`.
4. **Bump the spec's `schema_version`** if the change is non-additive (per the spec's stability promise).
5. **Document the change** in the spec's Change Log appendix and in [ROADMAP](ROADMAP.md) if it was previously tracked there.
6. **Run `scripts/docs-audit.sh`** — it mechanically enforces steps 2's doc sweep (cross-references, error codes, config keys, forbidden legacy spellings, cited test files) and must exit 0 before the change lands.

This document itself is **additive-only** — values are never removed (only marked deprecated). The authoring spec governs its own stability promise; this doc tracks usage.

---

## 42. `NotificationEvent` — a schedule's notification choices (#442)

Stored in `schedules.notification_events` (Metadata DB §4.22), serialized in declaration order by REST §20. These settings select which transitions mail is sent for (#442 part b): each outcome of [§43](#43-notificationoutcome--what-one-notice-reports-442b) belongs to one event (Scheduler §2.3).

| Enum | Wire value | Meaning | Default |
|---|---|---|---|
| `START` | `start` | Execution confirmed running | Off |
| `SUCCESS` | `success` | Successful completion | Off |
| `FAILURE` | `failure` | Failed, not started, cancelled or aborted | On |
| `UNKNOWN` | `unknown` | Outcome unknown and its later reconciled update | On |
| `BLOCKED` | `blocked` | Transition of the schedule to blocked | On |

No mail for skipped ticks or pause/resume. Empty recipients means off; recipient addresses are never audit fields.

---

## 43. `NotificationOutcome` — what one notice reports (#442b)

Stored in `schedule_notification_events.outcome` ([Metadata DB §4.39](metadata-db.md#439-schedule_notification_events)), the `notice` of a delivery in REST §20.11, and the trail rows' `reason` for the notification kinds (§25). Each outcome belongs to one §42 event — the schedule's choice of that event decides whether the notice is written — and fixes the subject's state words; the subject is `<schedule name> — <state words>`, with control characters stripped from the name.

| Enum | Wire value | Event (§42) | Subject state words | Written when |
|---|---|---|---|---|
| `STARTED` | `started` | `start` | Started | The run reached `running` |
| `COMPLETED` | `completed` | `success` | Completed | The run `succeeded` |
| `FAILED` | `failed` | `failure` | Failed | The run `failed` |
| `COULD_NOT_START` | `could_not_start` | `failure` | Could not start | The run is `not_started` |
| `CANCELLED` | `cancelled` | `failure` | Stopped — cancelled | The run was `cancelled` |
| `ABORTED` | `aborted` | `failure` | Stopped — instance shut down | The run was `aborted` |
| `UNKNOWN` | `unknown` | `unknown` | Outcome unknown — action required | The run's outcome is `unknown` |
| `UNKNOWN_UPDATE` | `unknown_update` | `unknown` | Update on an unknown run | A real terminal arrived after `unknown` (`updated_after_unknown`) |
| `BLOCKED` | `blocked` | `blocked` | Schedule blocked | The schedule moved to blocked |

No notice for `queued`, `starting` or `skipped`. One notice per (run, outcome) — a duplicate callback writes none.

---

## 44. `DeliveryState` — one recipient's copy of a notice (#442b)

Stored in `schedule_notification_deliveries.state` ([Metadata DB §4.40](metadata-db.md#440-schedule_notification_deliveries)), shown in REST §20.11's `deliveries`. Never "delivered": the product knows only what the relay said.

| Enum | Wire value | Meaning |
|---|---|---|
| `PENDING` | `pending` | Queued, or due again after a send that provably never reached the relay |
| `ACCEPTED` | `accepted` | The SMTP relay accepted the message — not proof it reached an inbox |
| `FAILED` | `failed` | Never sent, refused, or out of tries; `last_error_code` says which |
| `UNCERTAIN` | `uncertain` | The send may have reached the relay; never retried automatically — a `schedule.update` holder may resend it (REST §20.13), which may duplicate |

A resend (REST §20.13) returns a `failed` or `uncertain` delivery to `pending` under the same Message-ID; nothing else moves a settled delivery.

**`last_error_code`** — sanitized, never transport text or an address:

| Code | Meaning | Retried automatically |
|---|---|---|
| `domain_not_allowed` | The recipient's domain is outside the allowlist (at enqueue, or re-checked at send) | No |
| `backlog_full` | At least `backlog-max` deliveries were pending; never queued for sending | No — admission is serialized across the deployment; resend at the hard cap is refused with `409 schedule.notification.backlog_full` |
| `invalid_address` | The address fails strict parsing at send | No |
| `connect_failed` | The relay could not be reached; nothing was sent | Yes, until `max-attempts` |
| `smtp_transient` | The relay answered 4xx; nothing was accepted | Yes, until `max-attempts` |
| `auth_failed` | The relay refused the credentials; nothing was sent | Yes, until `max-attempts` |
| `smtp_refused` | The relay refused the message (5xx) | No |
| `io_after_connect` | The connection failed after the message may have been submitted (`uncertain`) | No |
| `interrupted` | A claimed send never reported back — the instance stopped mid-send (`uncertain`) | No |
| `render_failed` | The notice could not be rendered; nothing was sent | No |
| `disabled` / `mail_unconfigured` / `no_allowlist` | Mail was off when the delivery was due (the deployment's off reason, Scheduler §2.3) | No |

---

## 45. `LakeScanStatus` — what the lake reference index can say about one version (#778)

Stored in `lake_reference_scans.status` ([Metadata DB §4.41](metadata-db.md#441-lake_reference_scans)). The scan's verdict for one RELEASED pipeline or parameter-set version is that of its weakest LAKE site ([Datasources §8C.9](datasources.md#8c9-which-versions-read-which-table--the-lake-reference-index)).

| Enum | Wire value | Meaning |
|---|---|---|
| `EXACT` | `exact` | Every LAKE site's template body prints the same text whatever the values, so the one render shows every table position it can produce. A version with no LAKE site is `exact`, with no references |
| `PARTIAL` | `partial` | At least one site's body has a construct that can change its text: an interpolation, `if`, `switch`, `list`, `include`, macro call, imported library or other directive. The stored references are those of the sample render; other branches are not seen |
| `UNSCANNABLE` | `unscannable` | At least one site could not be rendered, its template version is missing, or the engine's parser refused the rendered SQL. That site has no references |

`reasons_json` names each site's findings `{site, kind, detail}`: `site` is `node:<id>` or `selector:<name>`. `kind` is a classifier word (`interpolation`, `if`, `switch`, `list`, `include`, `macro_call`, `import`, `syntax_error`, `directive:<type>`) or a scanner word (`render_failed`, `template_missing`, `unparseable`). `detail` is a bounded construct spelling, a template reference or the parser's error TYPE, never the rendered SQL. A promotion receiver refuses on a resolved reference to an unregistered table, whatever the status, and admits what the status says it could not see (pipeline-contract §13.13 `pipeline.promotion.lake_table_unavailable`).

---

## 46. `LakeTableStatus` — a managed lake table's lifecycle

Stored in `lake_tables_managed.status` and, without `purged`, `lake_namespaces.status` ([Metadata DB §4.48](metadata-db.md#448-lake_namespaces), [§4.49](metadata-db.md#449-lake_tables_managed)). #798 writes `active` only; the transitions (super admin only) belong to the lake surfaces (P8) and the purge sequence (dp-lake record §9).

| Enum | Wire value | Meaning |
|---|---|---|
| `ACTIVE` | `active` | In use: readable, open to ingestion appends, and its definition can change |
| `DEPRECATED` | `deprecated` | Still readable; ingestion appends are refused and maintenance continues (dp-lake record D5; the refusal code lands with the phase that builds the refusal) |
| `ARCHIVED` | `archived` | Off the read surface (a query naming it fails; the code lands with that phase); can be restored, or purged after its cooling-off window |
| `PURGED` | `purged` | The Iceberg pointer was dropped; the row stays so its name and history can be explained. Tables only |

---

## 47. `LakeApplyState` — a managed table's apply state

Stored in `lake_tables_managed.apply_state` ([Metadata DB §4.49](metadata-db.md#449-lake_tables_managed)): whether THIS environment's Iceberg table holds the table's current definition. NULL before the first release. The transitions are [Lake §3](lake.md#3-apply-states).

| Enum | Wire value | Meaning |
|---|---|---|
| `PENDING` | `pending` | A released definition waits to be applied, or a retryable attempt gave up (another operation held the table, the catalog fenced or restored, the attempt's commit did not happen) |
| `APPLYING` | `applying` | An attempt owns the row (`apply_operation_id`); only that attempt, or a verify of it, moves the row on |
| `APPLIED` | `applied` | The Iceberg table holds the current definition (`applied_version_here = current_definition_version`) |
| `FAILED` | `failed` | The apply refused: a reviewed or breaking change, drift, or a change Iceberg refused. `apply_error_json` carries the code and the changes; a new release supersedes it |

---

## 48. `LakeChangeClass` — the supported-change policy's classes

Computed, never stored on its own: the class of the change from the Iceberg table's shape to a definition's ([Lake §4](lake.md#4-the-supported-change-policy)). It appears in `apply_error_json.change_class` of a refused apply.

| Enum | Wire value | Meaning |
|---|---|---|
| `COMPATIBLE` | `compatible` | Applied: an optional column added, a type widened (int→long, float→double, decimal precision), a doc or tags changed, a partition field added, a required column added to an empty table |
| `REVIEWED` | `reviewed` | Refused in the first release (`lake.definition.reviewed_change`, dp-lake record R2): a drop, rename, reorder, a column made optional, a partition field removed or reordered |
| `BREAKING` | `breaking` | Refused (`lake.definition.breaking_change`); the remedy is a replacement table and deprecating the old one: a narrowing or incompatible type change, a decimal scale change, a column made required, a required column added to a table with rows, the identifier fields changed |

---

## 49. `LakeDeliveryState` — a permanent managed delivery

Stored in `lake_deliveries.state` ([Metadata DB §4.53](metadata-db.md#453-lake_deliveries)). State changes are conditional on the previous state and the current operation id.

| Enum | Wire value | Meaning |
|---|---|---|
| `RECEIVED` | `RECEIVED` | Listed and claimed; publication has not started |
| `PUBLISHING` | `PUBLISHING` | The append attempt has started under its table lease |
| `PUBLISHED` | `PUBLISHED` | Commit returned normally or the permanent revision log proves publication |
| `FAILED` | `FAILED` | A definite failure, with its phase; retry requires a fresh operation id |
| `UNKNOWN` | `UNKNOWN` | Commit may have happened; settlement must establish the verdict before retry |

---

## 50. `LakeDeliveryFailurePhase` — where a delivery failed

Stored in `lake_deliveries.failure_phase` ([Metadata DB §4.53](metadata-db.md#453-lake_deliveries)); NULL without a definite failure.

| Enum | Wire value | Meaning |
|---|---|---|
| `LISTING` | `listing` | Trusted manifest acquisition or target admission |
| `STAGING` | `staging` | Delivery materialization, delivery SQL or post-read manifest comparison |
| `VALIDATION` | `validation` | A later pipeline node failed before the publication barrier |
| `PUBLISH` | `publish` | A definite negative publication verdict |

---

## 51. `LakeDeliveryAttemptOutcome` — one permanent publication attempt

Stored in `lake_delivery_attempts.outcome` ([Metadata DB §4.54](metadata-db.md#454-lake_delivery_attempts)); NULL before an outcome is recorded. An UNKNOWN attempt may later be settled as PUBLISHED or FAILED; a concluded attempt is retained when the delivery is retried.

| Enum | Wire value | Meaning |
|---|---|---|
| `PUBLISHED` | `PUBLISHED` | This attempt committed |
| `FAILED` | `FAILED` | This attempt definitely failed or was superseded before publication |
| `UNKNOWN` | `UNKNOWN` | Its commit outcome awaits durable evidence and lease takeover |

---

## 52. `MaintenanceRunKind` — what a maintenance run was admitted to do

Stored in `lake_maintenance_runs.kind` ([Metadata DB §4.55](metadata-db.md#455-lake_maintenance_runs)), decided at admission from the table's status ([Lake: maintenance runs](lake.md#11-maintenance-runs)).

| Enum | Wire value | Meaning |
|---|---|---|
| `MAINTENANCE` | `maintenance` | The registered maintenance parts, in the record's order (cleanup, manifest rewrite, compaction) |
| `PURGE` | `purge` | A purged table: its deletion part alone |

---

## 53. `MaintenanceRunState` — one maintenance run's state

Stored in `lake_maintenance_runs.state`. At most one row per table is `running`; every write after admission is conditional on `running`.

| Enum | Wire value | Meaning |
|---|---|---|
| `RUNNING` | `running` | Admitted and not yet closed; its `deadline_at` is every lease's deadline |
| `FINISHED` | `finished` | Closed by its worker after every part was recorded (a `busy` or `deadline` part ends the run `finished`: those words live in the parts) |
| `FAILED` | `failed` | Closed by its worker after a part threw, an unknown commit outcome or an interrupt; `error_code` names it |
| `ABANDONED` | `abandoned` | Closed by its SUCCESSOR's admitting statement once its deadline had passed (`error_code = outcome_not_confirmed`); its late worker never overwrites it and nothing is concluded from it |

---

## 54. `MaintenanceOutcome` — one maintenance part's outcome

Carried in `lake_maintenance_runs.parts_json[].outcome` and in `lake.maintenance.run_finished`'s `parts` (§15). A part answers one of the first seven; `failed` is recorded by the worker only.

| Enum | Wire value | Meaning |
|---|---|---|
| `DONE` | `done` | The part did its work |
| `NOTHING_TO_DO` | `nothing_to_do` | The part was not due, or found nothing to do; also every part of a run with none due |
| `BUSY` | `busy` | The table lease was refused: the run ends, later due parts are recorded `busy` with `attempted: false` |
| `DEADLINE` | `deadline` | The run's deadline passed (`lake.maintenance.deadline`): the run ends, later due parts are recorded `deadline` with `attempted: false` |
| `CAPACITY` | `capacity` | The part needs scratch the run does not hold; not started, it comes again with the table's next task |
| `OUTSIDE_WINDOW` | `outside_window` | The gate holds the part outside its window |
| `PAUSED_UNTIL` | `paused_until` | The gate holds the part until the instant in `until` |
| `FAILED` | `failed` | Recorded only: the part threw; the run ends `failed` and later parts are not run |

---

## 55. `KeepNotKeptReason` — why a period a keep rule asks for has no keep

Carried in the keep reconcile's result (`KeepPlan.notKept`, #960), which the cleanup part reports per period ([Lake §11 Profiles](lake.md#11-profiles)); the table page shows it as "not kept: …". Never stored by #960.

| Enum | Wire value | Meaning |
|---|---|---|
| `HISTORY_NOT_AVAILABLE` | `history_not_available` | The table's snapshot log does not reach the period's end (its history has expired, or the table had no snapshot then): no tag is made, on no snapshot |
| `NAME_TAKEN_BY_BRANCH` | `name_taken_by_branch` | A branch holds the keep's tag name: no tag is made and the branch is left as it is |

---

## 56. `FiguresState` — whether a table's planner figures may be used

Returned by the planner's figures read method (`PlanFiguresReader.figures`, for P8) beside the small-files and candidate-bytes figures ([Metadata DB §4.57](metadata-db.md#457-lake_table_measurements)); not stored.

| Enum | Wire value | Meaning |
|---|---|---|
| `CURRENT` | `current` | The profile-dependent figures were computed under the table's current profile id and that profile's current `updated_at` |
| `STALE` | `stale` | They were computed under another profile, or before the profile's last save: the plan treats compaction as not due (`not measured (profile changed)`) until a measurement under the current profile succeeds |
| `NEVER_MEASURED` | `never_measured` | No measurement has succeeded: every figure is NULL, never zero |

---

## 57. The lake maintenance planner's error codes and not-due reasons

**Error codes** stamped in `lake_table_measurements.error_code` by a measurement attempt that did not succeed (the last good figures are kept): `timeout` (the read did not end within `plan-table-timeout` and was abandoned), `metadata_too_large` (the table's metadata file inflates past the metadata read cap), otherwise the failure's catalogued code or `unclassified` (the maintenance worker's mapping).

**Not-due reasons** the plan reports for a part with no task (`MaintenanceDue`, [Lake: maintenance runs](lake.md#11-maintenance-runs)); a part held by the gate carries the gate's words instead (`outside window`, `paused until <instant>`, §54):

| Reason | Meaning |
|---|---|
| `not measured` | Never measured, or the last measurement failed: no rewrite work |
| `not measured (profile changed)` | The figures are stale (§56): compaction is not due until remeasured |
| `not registered` | The operation's part is not registered with the worker: measured and reported, never a task |
| `capacity` | Every unsorted file left is larger than the profile's cap: it fits no run; or the deployment's compaction declaration ceiling is zero (#1019: `max-delivery-bytes × staging-expansion-factor` equals `scratch-bytes`, so no run can be granted scratch), whatever the table's candidates — the score is kept and a table with no other work gets no task |
| `capacity (waiting)` | The last rewrite attempt ended `capacity` with nothing committed and nothing left for a fresh run: not due again before `maintenance.cleanup_interval_hours`, unless the profile or the assignment changed since |
| `rule silent` | No rule says whether the work is due: not due, counted in the plan row (`tables_rule_silent`) |

---

## 58. `IncompleteReason` — why a cleanup did not finish its removal (#962)

The `details.reason` of `lake.maintenance.cleanup_incomplete` ([Pipeline Contract §13.25](pipeline-contract.md#1325-managed-lake)) and the `reason` of `lake.cleanup.stopped`; the run ends `failed` and the next plan finds the work due again ([Lake §10](lake.md#10-removal-and-cleanup)).

| Enum | Wire value | Meaning |
|---|---|---|
| `MODE` | `mode` | The catalog is not in `normal` mode: at the part's own check before its first write, at the remover's start, or between two delete batches |
| `DELETE_FAILED` | `delete_failed` | A key's delete failed, a batch's outcome is unknown (its keys `outcome_unknown`, the rest `not_attempted`), or the pass's own clock marker could not be removed as planned |

---

## 59. `ObserverOutcome` — the cleanup observer's call (#962)

The `observer` field of a cleanup part's `parts_json` entry and of `lake.cleanup.stopped`.

| Enum | Wire value | Meaning |
|---|---|---|
| `OK` | `ok` | The observer was called once and returned |
| `FAILED` | `failed` | The observer threw an exception: logged as `lake.cleanup.observer_failed`; the cleanup's outcome is unchanged |
| `NOT_CALLED` | `not_called` | The remover's pass returned no inventory (refused, or never reached), or the part is a purge deletion |

---

## 60. `ObservedRefType` — a ref's type in a cleanup observation (#962)

A ref of the table's metadata after the expiry, as the cleanup hands it to the observer (`CleanupObservation.refs`, for #964); not stored by #962.

| Enum | Wire value | Meaning |
|---|---|---|
| `TAG` | `tag` | An Iceberg tag (a `dp-keep-` keep, or any other tag) |
| `BRANCH` | `branch` | An Iceberg branch, `main` included |

---

## 61. The cleanup's expiry floor spelling (#962)

The `floor` of a cleanup part's `parts_json` entry and of `lake.cleanup.stopped` is the instant the expiry used (ISO-8601, UTC), or `not_applicable` for a table with no snapshot, which expires nothing; before the expiry step (a part that ended `busy` or `deadline` first, or stopped earlier) the key is absent from `parts_json` and `none` in `lake.cleanup.stopped`. A purge deletion records no floor.

---

## 62. `StorageRow` — a row of a table's storage breakdown (#964)

`lake_storage_inventory.row_name` (V64's CHECK, [Metadata DB §4.60](metadata-db.md#460-lake_storage_inventory)): the six rows of the inventory a cleanup stores ([Lake §10](lake.md#10-removal-and-cleanup), *The storage breakdown*). Listed in their first-fit order — an object falls in the first row that fits it, so every listed object is in exactly one row and the six add up to the listing.

| Enum | Wire value | Meaning |
|---|---|---|
| `DP_RECORDS` | `dp_records` | Every object under the table's `dp/`: the recipes and the remover's clock markers |
| `TABLE_METADATA` | `table_metadata` | Metadata files, manifest lists, manifests and statistics files reachable from a protected revision, the current one included |
| `CURRENT` | `current` | Data and delete files the current snapshot names |
| `HISTORY` | `history` | Data and delete files, not current, that a history snapshot reaches |
| `KEEP_HELD` | `keep_held` | Data and delete files that only keep-held snapshots reach ("held by keep rules") |
| `NOT_REFERENCED` | `not_referenced` | Every other object: files awaiting removal after grace, and files a run in flight has written and not committed |

---

## 63. `ChartType` — the chart types the engine draws (#985)

**Source:** the js-rendered charts design record (2026-11-14, §4.2 and §4.5; issue #985, lane F1); the Kotlin enum is `ChartType` (`visualization`, `ChartType.kt`), the wire value is a chart document's `config.mark.type`. Each entry carries its channel descriptor as data (the record's O-12) and derives by name its schema file `schemas/chart/1/<wire>.schema.json`, its engine template `types/<wire>.js` (module `js-rendered`) and its fixtures directory.
**Used by:** the registry guard `ChartTypeRegistryTest` (`application` tests), which holds this table, the enum, the schema files' `mark.type` constants, the skeleton's `familyConfig`, the engine's template files and the names the engine registers to one set; `ChartTypeTest` holds the table to the enum. The save path judges a document by the schema file of the entry its `config.mark.type` names (#989), and its column rules walk the entry's descriptor (lane F2).

| Value | Meaning |
|---|---|
| `bar` | Bars over categories or time bands, vertical or horizontal (the quantitative channel decides), grouped or stacked by a colour channel; channels `x`, `y` (each a band or a value), `color` (series or shade), `tooltip` (up to six details) |
| `line` | A line per series over categories (a band) or a continuous axis (a position: time or a number), smooth by default, a dot on each line's last point, the series' names at the lines' ends for 2 to 4 series (#989); channels `x` (a band or a position; a temporal `x` is always a position), `y` (a value: one field or 2 to 8 `fields`, linear or log), `color` (series), `tooltip` (up to six details) |
| `area` | As `line`, each series filled down to zero, or stacked on the series below it (zero or normalized), with a fade from the line down (#989); the value axis always holds zero and has no log scale; channels as `line` |
| `scatter` | One point per row over two continuous axes, no aggregation; with `size` it is the bubble chart (#1062); channels `x` (a position: a number or time axis), `y` (a position narrowed to a number axis, linear or log), `color` (series or shade), `size` (diameters from `range`, the area following the value), `tooltip` (up to six details) |
| `pie` | Parts of a whole, a ring by default (`inner` 0 draws a disc); channels `theta` (one value) and `color` (series); at most eight slices, smallest parts folded into Other, negative parts refused (#1068) |
| `combo` | Two to four layers (`bar`, `line`, `area`, `point`) over one category band `x`; one value `y` per layer, a left and optional right axis, layer legend switches and up to six `tooltip` details (#1069) |
| `heatmap` | One shaded cell per pair of category bands; channels `x`, `y` (bands) and required `color` (shade); missing cells are empty, labels optional, at most 1,000 cells (#1070) |
| `histogram` | One numeric distribution on nice bin edges, optionally stacked by series; `bins` targets 5 to 50 bins. |
| `box` | One distribution per optional category band `x`; quantitative position `y`, no aggregation; median, interpolated quartiles, whiskers at the last values inside 1.5 × IQR and optional outside points; at most 50 boxes (#1072) |
| `waterfall` | Running changes over required band `x` and one aggregated value `y`; opening and optional closing total, three direction colours, connectors, fitted labels and a key-only legend; at most 50 bars including the total (#1073) |
| `funnel` | Centred stage bars: required `stage` band and one aggregated `value`; value or first/previous shares, one colour, no legend, at most 12 stages (#1074) |
| `gauge` | One aggregate `value` on a required domain; 240° open arc, optional target and up to four tone bands; one mark (#1075) |
| `sparkline` | One line without axes, title or legend; required `x` (band or position) and one value `y`; `last` none, dot or value (default), `fill` true by default; data-range scale and last-point card (#1076) |
| `radar` | Three to twelve category axes (`theta` band), one aggregated value `r`, optional series `color`; one zero-based radial scale, at most six series and 72 points (#1077) |
| `treemap` | Nested squarified rectangles: `path` (one to three levels), `size` (one value), optional `color` (series or shade); whole labels that fit, key-only legend, no negative leaves, at most 500 positive leaves (#1078) |

**Closed.** Each later type lane adds its row with its enum entry, its schema file, its template and at least five fixtures (one of them the empty case) in the same commit; the registry guard is red on any one of them alone.

---

## 64. Business Metadata Enumerations (#1292)

**Source:** [Metadata DB §4B](metadata-db.md#4b-optional-business-schema-business_auth-1292); Kotlin enums live in `modules/authorization` (`BusinessContracts.kt`), matched by `V1__business_metadata.sql` CHECK constraints.

| Enum | Wire values | Meaning |
|---|---|---|
| `BusinessServiceState` | `ENABLED`, `DISABLED` | Optional `business_auth.installation.service_state` lifecycle state |
| `BusinessPrincipalKind` | `human`, `service` | Business principal category (`service` requires a human `owner_principal_id`) |
| `BusinessPrincipalStatus` | `ACTIVE`, `DISABLED`, `REVOKED` | Lifecycle status of a Business principal (`REVOKED` is terminal) |
| `BusinessIdentityLinkStatus` | `PENDING`, `ACTIVE`, `REVOKED`, `QUARANTINED` | Lifecycle status of an `(issuer, subject)` link (`REVOKED` is a terminal tombstone; `QUARANTINED` holds pending links across restore/re-enable) |
| `BusinessMembershipStatus` | `ACTIVE`, `DISABLED`, `REVOKED` | Lifecycle status of a tenant membership |
| `BusinessClientKind` | `browser`, `native`, `confidential` | Registered Business OAuth/OIDC client category (`service_mappings` requires `confidential`) |
| `BusinessClientAdmissionStatus` | `ACTIVE`, `DISABLED`, `REVOKED` | Per-client principal audience admission status (`DISABLED` added in #1293; `REVOKED` is terminal) |
| `RegistrySide` | `SYSTEM`, `BUSINESS` | Side discriminator for `ProviderRegistry.resolve(side, providerId)` (#1293) |
| `ProviderProtocol` | `oidc`, `oauth2` | Supported shared identity provider protocol (`oauth2` is System-only) |
| `ProviderState` | `ACTIVE`, `DISABLED`, `REVOKED` | Shared identity provider lifecycle state (`REVOKED` is terminal) |
| `ServiceKeySource` | `public_jwk`, `managed_jwks` | Pinned public key source for confidential Business service clients (#1293) |
| `BusinessScopeKind` | `tenant`, `business` | Authorization scope of a Business grant or command |
| `BusinessRoleNamespace` | `standard`, `custom` | Role namespace distinguishing P02-portable standard roles from deployment-local custom roles |
| `BusinessDefinitionKind` | `permission`, `standard_role`, `policy` | Portable Business definition family kind |
| `BusinessDefinitionStatus` | `DRAFT`, `RELEASED`, `DISCARDED` | Immutable version lifecycle status for portable and custom role definitions |
| `BusinessAssignmentStatus` | `ACTIVE`, `DISABLED`, `REVOKED` | Lifecycle status of a Business role assignment |
| `BusinessCustomRoleStatus` | `ACTIVE`, `DISABLED`, `RETIRED` | Lifecycle status of a local custom role |
| `BusinessSessionState` | `UNBOUND`, `NO_ACCESS`, `CHOOSING`, `ACTIVE`, `ACTING`, `PENDING_TRANSITION`, `ENDED`, `REVOKED`, `EXPIRED` | Lifecycle status of a Business session row. A session opened through OAuth ([Metadata DB §7.22](metadata-db.md)) uses all nine; an older one uses only `ACTIVE`, `PENDING_TRANSITION`, `REVOKED` and `EXPIRED` |
| `BusinessTenantStatus` | `ACTIVE`, `DISABLED` | Lifecycle status of a Business tenant (built-in default tenant cannot be disabled) |
| `BusinessControlledAuthorityKind` | `approval`, `definition`, `acting`, `cache_eviction` | A power the built-in role does not include and that no stored permission grants. Until the lane that owns it supplies an implementation, the answer is unavailable and the command ends `IMPAIRED` with `<kind>_authority_unconfigured` |
| `AuditOutcome` (`business_auth.audit_events.outcome`) | `ALLOWED`, `DENIED`, `IMPAIRED`, `REPEATED`, `PENDING` | How one attempt ended ([Observability §7](observability.md#7-audit-log)). Every attempt leaves exactly one row |

### 64.1 Why a Business command, resolution or setup attempt was refused

A refusal is a `BusinessError` and one reason code. The code is what the audit row stores. `DENIED` and `CONCEALED` never tell "does not exist" from "exists but is not yours": an administration command answers both with one code.

`ActivateIdentityLink` and `CreateSession` require independent approval for a principal with an active, unexpired
assignment whose resolved role pins a privileged or non-delegable permission. Future-dated assignments count.
The caller, proof actor, and principal receiving the login or session cannot approve it.

| `BusinessError` | Reason codes |
|---|---|
| `DENIED`, the caller | `caller_not_authorized` (unknown, disabled, expired and not permitted alike), `reduction_requires_human_caller` |
| `DENIED`, approval and delegation | `approval_required`, `approval_initiator_mismatch`, `self_approval_refused`, `approver_not_eligible`, `scope_escalation_refused`, `grant_exceeds_caller_validity`, `permission_not_delegable` |
| `CONFLICT`, approval | `approval_already_used`, `approval_expired`, `approval_scope_mismatch`, `approval_digest_mismatch`, `approval_revision_mismatch` |
| `INVALID_INPUT`, approval | `approval_digest_invalid`, `approval_expiry_in_past`, `approval_revisions_invalid` |
| `CONCEALED` or not found | `assignment_not_found`, `principal_not_found`, `subject_not_found`, `actor_not_found`, `service_owner_not_found`, `service_principal_not_found`, `tenant_not_found`, `client_not_found`, `client_admission_not_found`, `identity_link_not_found`, `membership_not_found`, `custom_role_not_found`, `custom_role_version_not_found`, `role_not_found`, `definition_not_found`, `definition_version_not_found`, `reduction_target_not_found` |
| `CONFLICT`, revision and repeat | `authorization_revision_mismatch`, `idempotency_digest_mismatch`, `lock_set_drift` (a row changed hands before it was locked), `stale_source_revision`, `reduction_already_applied`, `constraint_conflict` |
| `CONFLICT`, people | `last_admin_required`, `principal_not_active`, `revoked_principal_is_terminal`, `service_owner_inactive_or_non_human`, `identity_link_already_claimed` (a link or a live enrollment attempt holds the link ID), `identity_link_already_active`, `principal_ineligible_for_link`, `revoked_link_cannot_be_reactivated` |
| `CONFLICT`, tenants and mode | `single_tenant_mode_active`, `tenant_disabled`, `default_tenant_cannot_be_disabled`, `non_default_tenants_have_active_access`, `non_default_tenants_occupied`, `membership_inactive` |
| `CONFLICT`, clients and services | `client_disabled`, `client_not_admitted`, `service_client_must_be_confidential`, `service_principal_ineligible` |
| `CONFLICT`, grants | `assignment_id_taken`, `overlapping_active_assignment`, `revoked_assignment_is_terminal`, `role_inactive`, `role_version_not_assignable`, `already_applied` (fresh duplicate human tenant revoke), `settlement_pending` (unsettled predecessor or unverified restore scope) |
| Sessions, at creation | `session_expiry_in_past`, `session_actor_is_subject`, `session_principal_ineligible`, `assignment_revoked`, `assignment_disabled`, `assignment_not_started`, `assignment_expired` |
| Definitions and custom roles | `built_in_definition_immutable`, `definition_code_immutable`, `definition_code_taken`, `definition_retired`, `definition_not_releasable`, `release_requires_released_status`, `version_digest_conflict`, `owner_workspace_mismatch`, `permission_pin_unresolved`, `role_code_already_reserved`, `custom_role_code_invalid`, `custom_role_code_wildcard_or_space`, `custom_role_code_reserved_prefix`, `custom_role_empty_permissions`, `custom_role_not_active`, `custom_role_retired`, `custom_role_version_not_released` |
| `INVALID_INPUT`, the command itself | `human_owner_forbidden`, `service_owner_required`, `content_json_invalid`, `content_digest_mismatch`, `text_out_of_bounds`, `source_revision_invalid`, `transition_proof_required` |
| Grant resolution | `principal_inactive`, `service_owner_inactive`, `actor_inactive`, `actor_assignment_inactive`, `acting_not_allowed`, `assignment_inactive` (somebody else's and an unknown one alike), `tenant_assignment_conflict` (a verified human tenant pair has a hold or overlapping active intervals), and the tenant, client, membership and role codes above |
| Live authority of a write | `invalid_subject_id`, `invalid_client_id`, `invalid_actor_id`, `unsupported_scope_for_business_authority`, `assignment_unresolved`, `role_mismatch`, `scope_not_allowed`, `grant_revision_stale`, `context_revision_stale`, `session_not_found`, `session_not_active`, `session_expired`, `session_binding_mismatch`, `session_revision_stale`, `session_restore_epoch_stale`, `oauth_grant_missing` (the write was admitted by an OAuth grant and is asked about without one), `oauth_grant_not_judged` (the caller holds an OAuth grant and this installation has no judge for it, #1239), and the codes of grant resolution |
| Transition of a reduction | `non_business_authority_namespace`, `authority_not_found`, `authority_revision_stale`, `business_command_required`, `business_command_refused`, `business_reduction_changed`, `evidence_not_ready`, `transition_failed` |
| Tenant hold release audit | `assignment_intervals_reconciled` (the pair's closures settled and its surviving active intervals are disjoint) |
| `IMPAIRED` | `business_disabled`, `business_not_installed`, `metadata_unavailable`, `tenant_assignment_unavailable` (the primary cardinality snapshot could not be read), `audit_unavailable`, `role_generation_missing`, `domain_occupancy_unconfigured`, `transition_runtime_unavailable`, `approval_authority_unconfigured`, `definition_authority_unconfigured`, `acting_authority_unconfigured`, `cache_eviction_authority_unconfigured` |
| Disabling the installation | `unsettled_business_work` |
| Registry & post-settlement reactivation (#1293, #1325) | `settlement_pending`, `revoked_client_is_terminal`, `revoked_client_admission_is_terminal`, `last_system_auth_method_required`, `provider_binding_required`, `provider_not_eligible`, `client_inactive`, `service_owner_inactive`, `page_context_missing`, `page_context_stale`, `acting_forbidden`, `config_drift_detected`, `namespace_backfilled` (#1337: the start-up backfill wrote a provider's namespace, audit action `provider.namespace_backfill`) |
| Registry commands (#1293) | `one_authority_per_command` (a command that ends two authorities or ends one and restores another), `metadata_refresh_stale`, `revoked_is_terminal`, `registry_unavailable` (the System registry state row is missing), `transition_failed` (a failed or terminated closure), `registry_command_required`, `registry_command_refused`, `registry_row_changed`, `registry_ledger_missing`, `registry_ledger_unavailable`, `transition_runtime_unavailable`, `settlement_pending`, `idempotency_digest_mismatch`, `lock_set_drift` and the approval codes above |
| Registry validation | `service_principal_immutable`, `client_revoked_is_terminal`, `browser_origin_forbidden`, `services_manage_required` |
| Credential and provider pins (#1293 round 5) | `INVALID_INPUT` (400) on a service key or client command: `invalid_public_key` (a `public_jwk` that is not an object, whose `use`, `key_ops`, `alg` or `kid` is not a signature verification key for the pinned `kid`, or that the JDK cannot load as an RSA key of at least 2048 bits or an EC key on P-256, P-384 or P-521; private or symmetric material keeps `private_or_symmetric_key_forbidden`), `invalid_managed_jwks_uri`, `managed_jwks_origin_not_approved` (the key set origin is not in `datapipelines.business.auth.managed-jwks-origins`), `managed_jwks_kid_missing` (the fetched key set holds no key with the pinned `kid`), `native_redirect_not_approved` (a native redirect whose origin is not in `native-redirect-origins`). Provider resolution `Unavailable`: `provider_version_missing` (the version row the provider row names is absent). Sign-in: `provider_unavailable` is the reason recorded when the callback or MFA completion refuses a provider pin that is missing, unparsable, moved to another revision, disabled or expired |
| `dp-admin` setup (`BusinessSetupException.code`) | `already_bootstrapped`, `recovery_not_eligible`, `principal_ineligible`, `principal_conflict`, `proof_invalid`, `proof_expired_or_used`, `proof_consumed`, `proof_binding_mismatch`, `admin_predicate_failed`, `identity_link_conflict`, `evidence_conflict`, `revision_mismatch`, `invalid_reviewer`, `invalid_input`, `service_disabled`, `audit_unavailable`, `legacy_identity_fields_forbidden`, `directory_unavailable` |
| Shared login directory (#1337, `SharedLoginDirectoryReasons`) | `login_email_unavailable`, `credential_unavailable`, `invalid_or_reserved_email`, `invalid_credential_input`, `directory_readiness_held`, `directory_unavailable`, `provider_namespace_unverified`, `identity_owner_mismatch`, `identity_side_mismatch`, `identity_inactive`, `binding_inactive`, `binding_quarantined`, `binding_revoked`, `generation_mismatch`, `revision_mismatch`, `release_forbidden_ever_active`, `intent_mismatch`, `pending_email_mismatch`, `domain_receipt_unconfirmed`, `raw_link_intent_unverified`, `link_intent_withdrawn` (the target intent of the attempt's link ID was revoked), `link_intent_mismatch` (the attempt names another principal, issuer or subject than that intent). They name what was refused, never the address, the subject or the side that holds it |
| Shared login directory upgrade (#1337, `auth_directory_inventory.disposition`, `auth_directory_readiness.hold_reason`) | Dispositions: `STAGED`, `RECONCILED`, `QUARANTINED_NO_EMAIL`, `CONFLICT_DUPLICATE_EMAIL`, `CONFLICT_RESERVED_EMAIL`, `CONFLICT_UNREPRESENTABLE_EMAIL`, `CONFLICT_UNREPRESENTABLE_CREDENTIAL`, `CONFLICT_DUPLICATE_CREDENTIAL`, `CONFLICT_UNMAPPED_NAMESPACE`, `CONFLICT_DISPUTED_NAMESPACE`, `CONFLICT_AMBIGUOUS_OWNER`. Hold reasons: `awaiting_directory_finalization`, `awaiting_business_reconciliation`, `business_enablement_reconciliation`, `inventory_conflicts_outstanding`, `legacy_inventory_missing`, `repair_unaudited`, `legacy_source_missing`, `missing_prior_business_inventory`, `business_schema_unreconciled`, `disputed_provider_namespace`, `system_inventory_count_mismatch`, `business_bindings_unmatched`, `business_inventory_count_mismatch`. Audit actions in `auth_directory_audit` (actor side `migration`): `directory.reconciliation` (outcome `HELD` with the hold reason, or `READY`), `directory.repair` (reason `operator_repair`, one row per released source row; `decision_outcome` is `released`, or `source_removed` when the operator removed the person or link the row names). What each asks of the operator: [Metadata DB §7.17](metadata-db.md#717-rolling-back-v78-publicauth_-shared-login-directory-and-business-v3-1337) |
| Provider subject space (#1337) | `409` on a provider change that would move reserved credentials to another subject space: `namespace_split_forbidden`, `client_id_changes_subject_space`, `oidc_issuer_missing`, `oauth2_protocol_mismatch`, `oauth2_endpoint_pin_mismatch`, `alias_contract_pin_mismatch`, `unclassified_provider` |
| Verified Business enrollment (#1337) | `attempt_not_found`, `attempt_not_pending`, `provider_pin_mismatch`, `principal_ineligible`, `service_disabled`, `stale_source_revision` (the attempt is older than the administrator's target intent), `verifier_unavailable` (no verifier is registered in this build), and the directory reasons above |
| Application entries (#1338, `auth_entry_approvals.state`, `auth_system_entries.status`, `business_auth.client_entries.status`) | Stored: approval `ACTIVE`, `WITHDRAWN`; entry `ACTIVE`, `ENDED`; kind `browser`, `native`; side `system`, `business`. Effective state on the entry view: `ACTIVE`, `WITHDRAWN`, `SUPERSEDED` (the provider's trust revision moved or the provider is not active), `ENDED`. Resolution: `entry_selection_required` (an interactive client resolved without a verified entry), `entry_not_approved` (no live approval and binding match the exact request: a crossed pair, an ended or unknown entry), `entry_ambiguous`, `entry_mismatch`, `entry_not_interactive`, `entry_tenant_mismatch`; a matched entry that no longer holds answers its first refusing check: `entry_approval_withdrawn`, `entry_trust_superseded`, `entry_installation_mismatch`, `provider_inactive`, `provider_ineligible`, `client_disabled`, `registration_replaced`, `entry_origin_invalid`, `entry_origin_changed`, `entry_redirect_invalid`, `entry_redirect_inactive`, `audience_not_approved`, `provider_binding_inactive`, `tenant_inactive`, `entry_tenant_not_allowed` (a recheck of earlier pins also `entry_ended`, `entry_changed`); unavailable: `entry_registry_unavailable`, `business_entry_reader_unavailable`, `system_client_reader_unavailable`, `business_disabled`, `primary_unavailable`. Management: `entry_media_required`, `idempotency_key_required`, `invalid_entry_command`, `invalid_parameter`, `invalid_cursor`, `invalid_side`, `invalid_kind`, `invalid_revision`, `invalid_sibling`, `invalid_audience`, `native_origin_forbidden`, `entry_origin_invalid`, `entry_redirect_invalid`, `reason_required`, `reason_too_long`, `entry_approval_exists`, `entry_approval_not_found`, `entry_approval_withdrawn`, `entry_trust_superseded`, `provider_inactive`, `provider_not_business_eligible`, `provider_not_system_enabled`, `provider_not_eligible`, `entry_not_interactive`, `entry_kind_mismatch`, `entry_origin_mismatch`, `entry_redirect_not_registered`, `entry_exists`, `entry_group_conflict`, `entry_not_found`, `entry_ended`, `tenant_not_covered`, `entry_store_unavailable`, `client_entries_must_be_ended` (a client update that changes the origin, or drops a redirect, that a live entry uses), `entry_approvals_must_be_withdrawn` (a provider replacement while an approval is live or unsettled). Internal writer and closure: `management_intent_requires_registry_command`, `transaction_required`, `r5_not_verified`, `r5_sibling_forbidden`, `r5_fixed_tenant_forbidden`, `installation_not_pristine`, `repair_requires_history`, `repair_client_not_fresh` (the repair names a client that already has an entry or an admission of any status, or whose key an application carries), `entry_parent_missing` (a repair retains an application that does not exist), `entry_not_ended`, `closure_unproven` (the receipt, transition and fence of the end are missing, duplicated or contradict each other). Audit and receipt actions: `entry.approve`, `entry.withdraw`, `client_entry.bind`, `client_entry.end` |

---

## 65. OAuth enumerations (#1239)

What the OAuth tables of both sides store ([Metadata DB §4.104](metadata-db.md#4104-oauth-grants-oauth_-1239-v81) and Business V7). A value exists on
one side only where the table says so. Codes with a Kotlin constant are compared with it by `OauthEnumsSpecDriftTest`.

| Enum | Values | Meaning |
|---|---|---|
| `OauthTrigger` (`oauth_revocations.trigger_kind`) | `token_revoke`, `code_replay`, `factor_reset`, `signing_key_retirement`, `consent_withdrawal`, `action_withdrawal`, `sign_in_closure` | What a closure receipt ends authority for. Business stores only `token_revoke`, `code_replay`, `signing_key_retirement` and `consent_withdrawal` |
| `OauthTargetKind` (`oauth_revocation_targets.target_kind`, `oauth_families.kind`) | `code_child`, `consent`, `service`, `origin_authority`, `signing_key` | What a receipt closes. The first three are also the family kinds; `origin_authority` is System only |
| `SystemGrantType` (`oauth_grants.grant_type`) | `authorization_code`, `client_credentials`, `delegation_subject`, `token_exchange` | How a System token was issued |
| `BusinessGrantType` (`business_auth.oauth_grants.grant_type`) | `client_credentials`, `authorization_code`, `session`, `delegation_subject`, `token_exchange` | How a Business token was issued; `session` is a resource token of a browser session |
| `IssuerKeyState` (`oauth_signing_keys.state`) | `SIGNING`, `VERIFYING`, `RETIRED`, `QUARANTINED` | `VERIFYING` signs nothing and verifies until its last token has expired; the last two verify nothing |
| `IssuerKeyRetirement` (`oauth_signing_keys.retire_cause`) | `rotated`, `revoked` | Why a signing key no longer verifies. The column also admits `restored`, for a key set aside after a database restore |
| `IssuerKeyAction` (`oauth_issuer_key_commands.action`) | `rotate`, `revoke` | What a host operator asked for |
| `IssuerKeyCommandState` (`oauth_issuer_key_commands.state`) | `PENDING`, `APPLIED`, `CONFLICT` | Where an accepted command stands |
| `IssuerKeyProgress` (`oauth_issuer_key_commands.progress`) | `ACCEPTED`, `REPLACEMENT_DUE`, `KEY_APPLIED` | How far it got; `REPLACEMENT_DUE` means the old key is refused and no replacement signs yet |
| `OauthPurpose` (`oauth_attempts.purpose`, `oauth_codes.purpose`) | `ordinary`, `system_delegation_pickup` | What a System code is good for |
| `OauthCodeState` (`oauth_codes.state`) | `ISSUED`, `CONSUMED`, `CLOSED` | One authorization code; an opening grant and a sign-in proof use the same three |
| `CeremonyCloseCause` (`oauth_system_ceremonies.close_cause`) | `logout`, `factor_replaced`, `factor_reset` | Why a management sign-in ended before its time. The column also admits `expired` |

Stored without a constant of their own:

| Column | Values |
|---|---|
| `oauth_attempts.state` | `PENDING`, `CONSUMED`, `REFUSED` |
| `oauth_families.state`, `oauth_grants.state` | `OPEN`, `CLOSED`; `ACTIVE`, `REVOKED` |
| `oauth_families.close_cause` | System: `token_revoked`, `code_replayed`, `factor_changed`, `member_withdrawal`, `action_withdrawal`, `sign_in_closed`, `expired`. Business: `token_revoked`, `code_replayed`, `member_withdrawal`, `session_closed`, `expired` |
| `oauth_revocations.state` | `PENDING`, `SETTLED`, `CONFLICT` |
| `oauth_revocations.origin_kind` | System: `client`, `member`, `administrator`, `host`. Business: `client`, `human`, `host` |
| `oauth_system_ceremonies.state`, `oauth_system_origin_authorities.state` | `LIVE`, `CLOSED`; `LIVE`, `ENDED` |
| The sign-in account: `factor_epoch`, `revocation_epoch` of `oauth_system_ceremonies`, `oauth_attempts`, `oauth_families`, `oauth_codes`, `oauth_grants` | Exactly one on a member's row: `factor_epoch` (1 or more) when an authenticator code was verified, or `revocation_epoch` (0 or more) when none was, because MFA was not required (#1417). Neither on a service row |
| `oauth_system_origin_authorities.end_cause` | `member_withdrawal`, `sign_in_closed`, `factor_changed`, `pin_changed` |
| `oauth_system_clients.kind` | `browser`, `native`, `confidential`, `delegation` |
| `oauth_system_clients.profile` | `serving_browser`, `serving_native`, `serving_service`, `serving_delegation`, `mcp_browser`, `mcp_native`, `mcp_service`, `promotion_peer` (reserved) |
| `business_auth.oauth_attempts.purpose` | `sign_in`, `identity_link`. The first leads to a code; the second adds a provider identity to a signed-in person |
| `business_auth.oauth_sign_in_proofs.purpose` | `managed_onboarding`, `identity_link`, `transition_status` |
| `business_auth.session_bearers.state`, `business_auth.page_proofs.state` | `LIVE`, `CLOSED` |
| `write_transitions.proof_kind` | `browser`, `admin`, `oauth_internal`. The last is written by a closure executor only, in the shapes of [Metadata DB §4.104](metadata-db.md#4104-oauth-grants-oauth_-1239-v81), and never leaves the server |

## 66. `ScheduledJob` — the `job` tag of a failed tick

The closed set of `datapipelines.scheduled_jobs.tick_failed` ([Observability §4.1](observability.md)), in declaration order:

| Value | The tick |
|---|---|
| `stale_sweep` | The stale execution sweep |
| `event_retention` | The execution events' retention |
| `audit_retention` | The audit log's retention |
| `keys_purge` | The purge of ended keys |
| `dashboard_refresh_sweep` | The stale dashboard refresh sweep |
| `dashboard_refresh_retention` | The dashboard refreshes' retention |
| `parameter_evaluation_sweep` | The stale parameter evaluation sweep |
| `parameter_evaluation_retention` | The parameter evaluations' retention |
| `capture_retention` | The runtime capture detail's purge |
| `mfa_retention` | The second-factor challenges' and authorizations' purge |
| `provider_metadata_renewal` | The renewal of provider metadata before it expires (#1411) |
| `result_retention` | The Redis result retention cleanup |
| `oauth_retention` | The OAuth closure receipts and the expired OAuth evidence (#1239) |

---

## Appendix A: Change Log

| Date | Version | Author | Change |
|---|---|---|---|
| 2026-12-25 | v1.97 | #1348 — renumbered at merge after v1.96 | §16 identifies private page and shape design errors. |
| 2026-12-27 | v1.96 | 1239 round 3 (#1239) | §65: the two kinds of sign-in account a record and its rows hold, and that a record without a verified code holds `revocation_epoch`. |
| 2026-12-27 | v1.95 | local sign-in (#1417) | §15: `auth.login.success` carries `authenticator_verified` (`true`/`false`) in its details. |
| 2026-12-27 | v1.94 | 1239 round 2 (#1239, OAuth grants) | **§65** names the two purposes of a Business sign-in attempt and where the shapes of `oauth_internal` are listed. **§66** gains `provider_metadata_renewal` (#1411), missing since the two changes met. |
| 2026-12-26 | v1.93 | 1239 (#1239, OAuth grants) | New **§65**: the states, causes, triggers and origins of the OAuth tables, with the stored-only `oauth_internal` proof kind. New **§66** `ScheduledJob`, with `oauth_retention`. §15 gains the OAuth audit events; §64 the protocol session states. |
| 2026-12-24 | v1.92 | 1338 round 4 (#1338, browser entry approval) | New `client_entries_must_be_ended` (409). Internal writer and closure: `repair_client_not_fresh` replaces `repair_application_exists`, `closure_unproven` replaces `closure_not_recorded`. `entry_approvals_must_be_withdrawn` is now listed. |
| 2026-12-24 | v1.91 | 1337 r11 (#1337, shared login directory) | `auth.login.identity_mismatch` now covers every ownership refusal at sign-in and records its class in `details.reason` (`local_only_account`, `linked_to_another_credential`, `cross_registration` and the four directory ownership reasons). New `auth.session.login_identity_inactive`: a session ended because its directory login no longer maps the account. |
| 2026-12-23 | v1.90 | 1338 round 2 (#1338, browser entry approval) | Internal writer reasons: a repair never reuses an application it does not name (`repair_application_exists`); `entry_parent_missing` also covers a retained application that does not exist. |
| 2026-12-23 | v1.89 | 1338 (#1338, browser entry approval) | Application entry states, kinds and sides, and the reason codes of entry resolution, management and the internal writer; the four entry actions. |
| 2026-12-22 | v1.88 | 1337 (#1337, shared login directory) — renumbered at merge after #1019's v1.87 | Reason codes of the shared login directory, provider subject spaces and verified Business enrollment; two `dp-admin` codes. `auth.login.email_verified_assumed` is no longer written. Round 3: the two link-intent reasons, the upgrade dispositions and hold reasons. Round 4: the dispositions and hold reason of values the directory can not hold and of a vanished source, the decision outcomes, and `stale_source_revision` for an enrollment. |
| 2026-12-21 | v1.87 | 1019 (#1019) | §57 not-due reason `capacity` covers both causes: every unsorted file left larger than the profile's cap, and a zero deployment compaction declaration ceiling (`max-delivery-bytes × staging-expansion-factor` equals `scratch-bytes`), whatever the table's candidates. No new word. |
| 2026-12-18 | v1.86 | 1293 (#1293, provider registry, round 5) | Reason codes: the credential and provider pin row — `invalid_public_key`, `invalid_managed_jwks_uri`, `managed_jwks_origin_not_approved`, `managed_jwks_kid_missing`, `native_redirect_not_approved`, `provider_version_missing`, and `provider_unavailable` for a refused provider pin at sign-in. |
| 2026-12-17 | v1.85 | #1291 | The accepted promotion audit records whether the sender covered every resolved position and retains the count of differences from a partial comparison. |
| 2026-12-17 | v1.84 | 1291 (#1291, P01b promotion transport) | `auth.promotion.accepted`: `details` is the envelope v1 step — `peer_key_id`, `operation_id`, `step_id`, the two digests, `family`, `format_version`, `counts`, and `objects` rows with `identity` and per-outcome `visibility`. The sender's `key_fingerprint`, the press's `run_id` and the per-arm counts are retired. |
| 2026-12-12 | v1.83 | 1237 (#1237, management member MFA, round 8) | **§15:** `auth.factor.enrolled` with `stage=start` carries `via` (the enrollment authorization's `admin_recovery` or `host_bootstrap`), as [Auth §10.1](auth.md#101-events) has it. |
| 2026-12-09 | v1.82 | 1079 (#1079, conformance and docs) | **§31:** the `chart` row says the product's own chart engine draws it and names the fifteen types of §63 (it still said one family and a converter). **§32:** `mark_count` is counted by the chart's type; the bar's cells are the example of one of fifteen, the visualization tools' `tests` description the count of every type; the 640 × 400 rule unchanged. |
| 2026-12-04 | v1.81 | promotion-tree-walk, APIs as rows | `auth.promotion.accepted`: an `objects` row's `family` may be `api_endpoint` (level 2; `id` the route key). `pipeline.promotion.step_malformed`'s reasons gain `entry_invalid` ([REST §18.2](rest-api.md#182-promotion-push) row 10a). |
| 2026-12-02 | v1.80 | #523 promotion walks the tree | `auth.promotion.accepted`: one row per saved STEP, inside the step's transaction; `details` gains `run_id` and `objects` (the answer's rows, in its order and keys); the per-arm counts named. |
| 2026-12-01 | v1.79 | #791 promotion lake check | `auth.promotion.accepted`: `details` gains `lake_compared` and `lake_warnings`. |
| 2026-11-27 | v1.78 | 1077 (#1077) | Radar: category spokes, shared radial scale, polygons and selected-point cards. |
| 2026-11-27 | v1.77 | 1076 (#1076) | Sparkline: one measure, bare frame, last-value fit and selected-point card. |
| 2026-11-27 | v1.76 | 1071 (#1071) | **§63:** Add histogram with a quantitative position, fieldless count and optional series. |
| 2026-11-27 | v1.75 | 1069 (#1069) | **§63:** Combo: two to four bar, line, area or point layers on a category axis. |
| 2026-11-26 | v1.74 | 1078 (#1078) | **§63:** Add treemap nested leaf rectangles, labels and a key-only legend. |
| 2026-11-26 | v1.73 | 1075 (#1075) | **§63:** Add gauge: one aggregate on a required domain, optional target and tone bands. |
| 2026-11-26 | v1.72 | 1074 (#1074) | **§63:** Add funnel: centred bars for up to twelve ordered stages, one aggregate and no legend. |
| 2026-11-26 | v1.71 | 1073 (#1073) | Add waterfall running changes and total. |
| 2026-11-25 | v1.70 | 1072 (#1072) | Add box: median, quartiles and whiskers per category. |
| 2026-11-24 | v1.69 | 1070 (#1070) | Add heatmap: two category axes and a sequential or diverging shade per cell. |
| 2026-11-24 | v1.68 | 1068 (#1068) | Add the pie family: parts of a whole, one value split by series, a ring or disc, at most eight slices. |
| 2026-11-23 | v1.67 | 1111 (#1111, authoring namespace key) | **§15:** `endpoint.key_namespace_writes` audits the requested and resulting state of an explicit namespace-writes change. |
| 2026-11-22 | v1.66 | 1062 (#1062, js-rendered T1) | **§63 `ChartType`:** row `scatter`, with its enum entry, schema file, template and fixtures; its `y` is a position narrowed to `quantitative` by the schema. |
| 2026-11-22 | v1.65 | 1043 (#1043) | **§15:** the three runtime capture audit events `execution.capture.started`, `.stopped` and `.inspected`, mirrored from [Auth §10.1](auth.md#101-events). |
| 2026-11-20 | v1.64 | 1035 (#1035) | **§10 `ExecutionStatus`:** gains `OUTCOME_UNKNOWN` (V66) — terminal; the family's shared commit was attempted and not acknowledged. Carried on `pipeline_failed`'s `status`; the metric tag `status` gains `outcome_unknown`. |
| 2026-11-21 | v1.63 | #1034 review F1 | §3 scopes the omitted-output `caller` default to DQL; DML always declares its output explicitly. |
| 2026-11-20 | v1.62 | 1034 (#1034) | **§3 `OutputTarget`:** gains `discard`, the DML-only target whose write is the node's only effect (pipeline contract §4.4). |
| 2026-11-15 | v1.61 | 989 (#989, js-rendered F5) | **§63 `ChartType`:** rows `line` and `area`, each with its enum entry, schema file, template and fixtures; their `x` is a band or a position (a temporal `x` has the one form `position`). |
| 2026-11-15 | v1.60 | 988 (#988, js-rendered F4) | **§31 `RendererKind`:** the closing paragraph no longer names the kind retired by #860; it is refused as any unknown kind, as before. Text only: the closed set and its refusal are unchanged. |
| 2026-11-15 | v1.59 | 986 (#986, js-rendered F2) | **§31 `RendererKind`:** the retired `plotly` is refused as any unknown kind (`details.reason` `unknown_kind`, the message listing the allowed kinds). **§32 `AssertionKind`:** on a chart, `rendered`, `mark_count` and `text_visible` are judged by the mechanical check from the chart engine's canonical render at 640 × 400 (`text_visible`: a text the chart shows), unjudged only on a host without the JavaScript runtime. No value added or removed. |
| 2026-11-14 | v1.58 | 985 (#985, js-rendered F1) | New **§63 `ChartType`**: the chart types the engine draws, `bar` alone in this lane, each entry carrying its channel descriptor; held to the Kotlin enum by `ChartTypeTest` and, with the schema files, the engine's templates and its registered names, by `ChartTypeRegistryTest`. |
| 2026-11-14 | v1.57 | 964 (#964, dp-lake P6) | New **§62 `StorageRow`**: the six rows of a table's storage breakdown in their first-fit order (`dp_records`, `table_metadata`, `current`, `history`, `keep_held`, `not_referenced`; V64's CHECK), held to the Kotlin enum by `InventoryGuardsTest`. |
| 2026-11-14 | v1.56 | 962 (#962, dp-lake P6) | New **§58 `IncompleteReason`** (`mode`, `delete_failed`: `lake.maintenance.cleanup_incomplete`'s reason), **§59 `ObserverOutcome`** (`ok`, `failed`, `not_called`), **§60 `ObservedRefType`** (`tag`, `branch`) and **§61** the expiry floor's spelling (an instant or `not_applicable`), held to the Kotlin values by `CleanupEnumsSpecDriftTest`. |
| 2026-11-14 | v1.55 | 959 (#959) — renumbered at the spec merge after #960's §55 and v1.54 | New **§56 `FiguresState`** (current, stale, never measured: the planner figures' read state, D3a) and **§57** the planner's error codes and not-due reasons, held to the Kotlin values by `PlanEnumsSpecDriftTest`. |
| 2026-11-14 | v1.54 | 960 (#960, dp-lake P6) | New **§55 `KeepNotKeptReason`**: the two reasons a period a keep rule asks for gets no keep (`history_not_available`, `name_taken_by_branch`), held to the Kotlin enum by `KeepEnumsSpecDriftTest`. |
| 2026-11-14 | v1.53 | 956 (#956) — renumbered at the spec merge after #957's v1.52 | **§15 lake profile audit events:** `lake.profile.created`, `lake.profile.updated`, `lake.profile.assigned` and `lake.table.pause_changed`, each written by the service inside its change's transaction, once per change; held to `LakeProfileAuditEvents` by `LakeProfileAuditEventsSpecDriftTest`. |
| 2026-11-14 | v1.52 | 957 (#957) — renumbered at the spec merge after #958's v1.51 | New **§52 `MaintenanceRunKind`**, **§53 `MaintenanceRunState`** (V60's CHECKs) and **§54 `MaintenanceOutcome`** (the parts' outcome words), held to the Kotlin enums by `MaintenanceEnumsSpecDriftTest`; **§15** gains `lake.maintenance.run_finished` (held to `LakeMaintenanceAuditEvents.ALL` by `MaintenanceEnumsSpecDriftTest`); **§16**: #958's `lake.maintenance.*` row gains `lake.maintenance.deadline` (pipeline-contract §13.25; one domain, one row). |
| 2026-11-14 | v1.51 | 958 (#958) | **§16** registers the `lake.maintenance.*` domain (pipeline-contract §13.25): the lake remover's `lake.maintenance.clock_skew`. |
| 2026-11-13 | v1.50 | 814 (#814) | **§15 lake definition audit events:** `lake.definition.discarded` (`via`, `current_version`) and `lake.definition.draft_purged` (`via`, `table_deleted`), each written inside its write's transaction (dp-lake record §12, erratum 2026-11-12); held to `LakeAuditEvents` by `LakeAuditEventsSpecDriftTest`, which now counts five events. |
| 2026-11-11 | v1.49 | #894 endpoint-root audit provenance | **§15 `template.version.released`:** under an API root the cascaded row names the API — `cascade_from_api_endpoint_id` + the API's `cascade_from_version`, no `cascade_from_pipeline_id` (the owner's 2026-11-11 exception to the frozen release-dependencies record §11). Pipeline-root rows and every other event unchanged; rows written before #894 are not rewritten (`cascade_root.family` tells them apart). |
| 2026-11-08 | v1.48 | 860 (#860) | **§31 `RendererKind`:** `chart` (the chart document v1, judged by the schema served at `/schemas/chart/1/`) replaces `plotly`, which is retired and refused as `visualization.validation.renderer_unsupported` with a message naming `chart`. **§32 `AssertionKind`:** `mark_count` replaces `trace_count`; `text_visible` on a chart is proven by the mechanical check or left unjudged, never refused. |
| 2026-11-05 | v1.47 | 799 (#799) | New §49 delivery states, §50 failure phases and §51 attempt outcomes, matching V55's CHECKs and the Kotlin vocabularies; §15 gains the four strict delivery audit events. |
| 2026-11-04 | v1.46 | 799 (#799) | §16 registers `lake.delivery.*` and `lake.append.*` domains for delivery and managed append structure/publication. |
| 2026-11-04 | v1.45 | 798 (#798) | New **§46 `LakeTableStatus`**, **§47 `LakeApplyState`** and **§48 `LakeChangeClass`** (V54's two CHECKs and the supported-change policy's classes, held to their Kotlin enums by `LakeDefinitionEnumsSpecDriftTest`); **§15** gains the three lake definition audit events (`lake.definition.released` / `applied` / `apply_failed`, held by `LakeAuditEventsSpecDriftTest`); **§16** registers the `lake.definition.*` domain (pipeline-contract §13.25). Section numbers follow #778's §45; a lane merging after this one with its own §46 renumbers. |
| 2026-11-02 | v1.42 | 778 (#778) | New **§45 `LakeScanStatus`** (`exact` / `partial` / `unscannable`, `lake_reference_scans.status`, V52) with the `reasons_json` kind words. |
| 2026-11-02 | v1.43 | 785 (#785) | **§16** (row renumbered at merge after #778's v1.42): registers the `lake.catalog.*` domain (pipeline-contract §13.25), the managed lake's three catalog refusals. |
| 2026-11-03 | v1.44 | 795 (#795) | **§7 `StagingEngine`** gains `DUCKDB` (dp-lake P1: a file-backed, memory-bounded, scratch-reserved, configuration-locked DuckDB staging database per execution) and is consolidated into `typesystem` per this section's own rule for the second engine — `staging`'s local copy and `dag`'s mapping are gone; new `StagingEngineSpecDriftTest`. |
| 2026-11-01 | v1.41 | 759 (#759) | **§16:** the `request.*` domain names both the 413 body-cap refusal and the 400 search-term length refusal. |
| 2026-10-27 | v1.40 | 464 (#464) | **§16:** registers the `navigation.*` domain (pipeline-contract §13.24): the three refusals of the session-only navigation trees. |
| 2026-10-24 | v1.39 | #517 release dependencies, core (S1) | **§15:** `pipeline.version.released` and its twins: one row per actual flip, dependencies first, root last; the detail keys `scope`, `release_id`, `cascade_root` and the root's `dependencies_released`. No new event name. |
| 2026-10-25 | v1.38 | 442c (#442) | §44: backlog_full is decided by serialized deployment admission; explicit resend at the hard cap is refused. |
| 2026-10-24 | v1.37 | 442b (#442) | **§25 `TrailKind`** gains the four V51 notification kinds; new **§43 `NotificationOutcome`** and **§44 `DeliveryState`** with the sanitized `last_error_code` set; §42 no longer says nothing is sent; §15 gains `schedule.notification_resent`. |
| 2026-10-22 | v1.36 | 8b (#8) | The JavaScript type is enabled with the isolate and stores main(input) statements. |
| 2026-10-21 | v1.35 | #640 the script-node rename (script-node-rename lane, V50, owner ruling 2026-10-20) | **The `node_type` row `TRANSFORM` is `SCRIPT`**; the template-type rows say "the script types" / "a script"; the error-prefix row is `pipeline.script.*`; the JavaScript save refusal is `script.js.unavailable`; the 503 example names `pipeline.script.pool_exhausted`. A rename only: no behaviour, route, permission or key change beyond the names, and no alias (the ruling). The visualization block's `transform` key, `transform.template` / `transform.inputs` and the CSS/SVG sense keep their word. |
| 2026-10-09 | v1.34 | 487 (#487) | The HTTP status table moves `result.storage_unavailable` from 500 to 503 ([Pipeline Contract §13.10](pipeline-contract.md#1310-result-retrieval) v1.56) and names `pipeline.transform.pool_exhausted` beside it, the 503 the catalog already carried. |
| 2026-10-03 | v1.33 | 442a (#442) | §15 audit details gain counts/events without addresses; new §42 defines NotificationEvent and its defaults. Settings delivered; mail remains off pending part b. |
| 2026-10-02 | v1.32 | S3 (#376) the parameter-set evaluation history | **§39 `EvaluationCaller`** (PAGE, DASHBOARD, PIPELINE — dormant, REST, MCP; the owner's §11.10 ruling), **§40 `ParameterEvaluationStatus`** (the spec's five plus `ABORTED`, the §11.7 ruling) and **§41 `QueryAttemptOutcome`** (the spec's four plus `ABORTED`) — the three V48 CHECKs, each pinned to its Kotlin enum by `ParameterEnumsSpecDriftTest`. No audit event (§15 unchanged): recording is the evaluate's side effect, visible through the History tab; the spec names an awaited `parameter.evaluation` row only if review rules one necessary. |
| 2026-10-02 | v1.31 | 372 (#372, #373) the families' lifecycle rows carry the mould's full shape | §15's three family rows now promise the pointer pair `current_version_before`/`current_version_after` on a discard AND a restore, `from`/`to` on a switch and `scope` on every purge — produced by the verbs' own results inside the write's transaction (the artifact services' discard/restore/switch statements answer the pair; the purge's own version-count branch is the scope), never a controller re-read. The false "the artifact services answer no record read" clause is gone. Authority: rest-api §21/§22/§23; versioning §7. |
| 2026-10-02 | v1.30 | 235 (#164) the screenshot upload's audit row | §15 gains **`visualization.test.screenshot_uploaded`** — the one audited write an agent makes over REST: actor = the run's starter, no key, ids/size/type only, never the token. The Status line read v1.27 under a v1.28 row (332); it now reads the current version. |
| 2026-10-01 | v1.29 | L5 (#367, #10) the `dashboard` key kind | **§8A gains `dashboard`** (V45) — the runtime routes' credential, `dashboard_key_bindings` folders are its reach, unbound = unservable; **§8D gains `dashboard_viewer`** — exactly `dashboard.read` (bindings as the lens) and `dashboard.execute`; **§15 gains `dashboard.key_bound` / `dashboard.key_unbound`**; **§18A gains `dashboard`** (V45) — a delegated refresh's attribution (`executed_by` the key's identity), the CHECK widens with it. |
| 2026-10-01 | v1.28 | 332 (#332, #330, #331) the three families' lifecycle audit | §15 gains the parameter-set, visualization and dashboard twins of the five human verbs' events, and the family twins of `pipeline.version.released` with their cascade provenance (`cascade_from_parameter_set_id` / `cascade_from_visualization_id` / `cascade_from_dashboard_id`) — emitted by the three families' REST verbs, the pipelines mould's `LifecycleVerbs.audit`; the family drift guards carry the five-event non-vacuity floor. Authority: rest-api §21/§22/§23; versioning §7's "every verb emits its audit event". |
| 2026-09-29 | v1.27 | L1c (#10 L1c) the transfer's audit events — renumbered at merge after L2's v1.26 | §15 gains the four transfer events — `visualization.exported` / `visualization.imported` and the dashboard twins — the pipelines' lifecycle-audit shape (ids, versions, counts) plus `imported_with_evidence` recorded verbatim from the envelope manifest (the #332 review's rule for the transfer verbs; the lifecycle verbs' own rows remain that issue's). Authority: rest-api §22/§23; emitted by the two transfer controllers. |
| 2026-09-29 | v1.26 | L2 (#10) the dashboard runtime — renumbered at merge after 320's v1.25 | §15 gains the **dashboard audit event** `dashboard.refresh` (one awaited row per refresh, at its end). §18 gains **`DASHBOARD`** (V43): the delegated-act trigger — `executed_by` the refreshing person, no stored result, cancelled only through its refresh. New **§38 `RefreshStatus`**. |
| 2026-09-30 | v1.25 | 320 (#320) dependency guards | §16 registers `parameter.in_use` (pipeline-contract §13.20, 409 — a dashboard pins the set) as a two-segment code beside `parameter.not_found`: a parameter set is the entity, and "a dashboard pins it" is a state of the set, the `template.in_use` shape; the `parameter.*` domain row lists it. The `pipeline.purged` audit row gains `kept_draft_templates`. |
| 2026-09-29 | v1.24 | L1a (#10) the visualization module | New **§31 `RendererKind`**, **§32 `AssertionKind`**, **§33 `TestRunStatus`**, **§34 `DashboardObjectType`**, **§35 `ActionScope`**, **§36 `StateSetting`**, **§37 `LayoutPosition`** — the dashboard documents' closed vocabularies, each held to its Kotlin enum by `VisualizationEnumsSpecDriftTest`; §16 registers the `visualization.*` and `dashboard.*` domains (pipeline-contract §13.22/§13.23) and their entity-level `not_found`s as two-segment. |
| 2026-09-28 | v1.23 | 279 (#279) the request-body cap | §16 registers the `request.*` domain (pipeline-contract §13.21) with `request.body_too_large` as its one two-segment code; §17 gains the `413 Content Too Large` row. |
| 2026-09-26 | v1.22 | 194b (#194) parameter engine lane B | New **§27 `ParameterKind`** (`INPUT`, `SELECT`), **§28 `SelectorSourceKind`** (`constants`, `template` — derived, never a wire key), **§29 `PresentationControl`** (twelve controls, the record's §3.7 table) and **§30 `NumericFormatKind`** (`plain`, `currency`, `percent`); §16 registers the `parameter.*` domain (pipeline-contract §13.20) and `parameter.not_found` as its one two-segment code. |
| 2026-09-26 | v1.21 | 194a (#194) parameter engine lane A | New **§26 `ParameterCardinality`** (`SINGLE`, `MULTI`) — a pipeline parameter's optional `cardinality`, shared with the parameter engine; `MULTI` is refused on a pipeline until the dashboard round. Cross-reference row added. |
| 2026-09-25 | v1.20 | scheduler lane 1 (#9) | §18 gains **`SCHEDULE`** (V38); the never-shipped `SCHEDULED` placeholder is marked superseded (kept — this document never removes a value). §15 gains the seven **schedule audit events** (`schedule.created` … `schedule.run_requested`). §16 registers the `schedule.*` domain (pipeline-contract §13.19). New **§22 `MissedRunPolicy`**, **§23 `RunOrigin`**, **§24 `RunState`**, **§25 `TrailKind`**. |
| 2026-09-25 | v1.19 | 7e (#7) the semantic link | §16: the `pipeline.release.*` row names its one WARNING code (`pipeline.release.template_needs_review`, in the release response's `warnings`, never an error), and the two-segment list names the bare `template.*` block/citation codes (7b's, and 7e's `template.implements_unresolved`). No enum value added, removed or renamed. |
| 2026-09-24 | v1.18 | 215b (#215) key identities, key roles | **§8 `Scope` is replaced by §8 `UserKind`** (`human` / `service` / `system`, V34) and new **§8D `KeyRole`** (`api_caller`, `promotion_receiver`) — scopes were removed (PK8). §8A's kinds restated as where a credential may be presented, the role as what it may do; §8B is one axis. §15's `auth.scope.denied` keeps its name, now for every authorization refusal; §16/§17 name `auth.permission.undeclared`. Cross-reference rows for the two new enums. |
| 2026-09-24 | v1.17 | 215a (#215) the permission catalog | **§8B `Permission` is the catalog**: the seven coarse values (`view` … `super_admin`) are replaced by the 65 `<functionality>.<permission>` values of auth §7.6, which is now their single authority — this section points there instead of restating them. §8 and §8C name the new code homes (`RolePermissions`, the permission key-scope table). Status caught up with the change log (it read v1.15 while the rows had reached v1.16). |
| 2026-09-21 | v1.14 | 179 (#179) keys | §8A `user`: minted ONLY by the login/switch hook, one per user per workspace (D16) — the "default for any key minted without an explicit kind" sentence is gone with on-demand minting. No value added, removed or renamed; the wire set is unchanged |
| 2026-09-20 | v1.16 | 177 (#177) roles R1 | §8B `Capability` → **`Permission`** (D21), redefined as the role SETS of the ratified matrix: `switch` gone (release and switch are the author's, D8), **`promotion_read`** new (owner rule 13), `execute` no longer admits the promoter (D5), `ws_admin` gains the workspaces page (D13). New **§8C `WorkspaceRole`** — the ONE role a membership holds (V29; `viewer` \| `author` \| `promoter` \| `workspace_admin`). New **§18A `ExecutedByKeyKind`** (`user` \| `endpoint` \| `server`, V30) beside the `executed_by` rename in §18. §15: `workspace.member_flags_changed` → `workspace.member_role_changed`; the member-added / invited / materialised rows carry `role`, not `flags`. |
| 2026-09-19 | v1.15 | 172 (#172) | §18's `ENDPOINT` row reworded for the re-rooted published-endpoint URL shape (R-EP5); the enum and its wire value are unchanged. |
| 2026-09-16 | v1.14 | 149 / #125 node_progress | §11 gains **`node_progress`** — the measured per-node operation sample ([REST API §6.4.9](rest-api.md#649-node_progress)); zero or more between a node's `node_started` and its terminal event, never terminal. |
| 2026-09-15 | v1.12 | 142 release cascade | §15's `pipeline.version.released` row gains `templates_released`; `template.version.released` gains the cascade source (`cascade_from_pipeline_id`, `cascade_from_version`) when the pipeline release made it. |
| 2026-09-14 | v1.11 | 140 release checks | New **§20 `CheckRunVerdict`** (`pass` \| `fail` \| `error`) and **§21 `CheckRunVia`** (`mcp` \| `rest` \| `ui` \| `release`) — the wire values of `pipeline_check_runs` (metadata-db §4.20, V28), authored in pipeline-contract `ReleaseCheckGate.kt`. §15's `pipeline.version.released` row gains the override record (`checks_overridden`, `override_reason`); §16 registers the `pipeline.check.*` domain (pipeline-contract §13.17). |
| 2026-09-14 | v1.10 | 137 mail notices | §15 gains the **mail audit events** sub-table: `mail.sent` / `mail.failed` (`MailAuditEvents`, drift-guarded by `MailAuditEventsSpecDriftTest`) — kind, recipients, act and Message-ID or error in `details`; never a body, never a password. |
| 2026-09-09 | v1.9 | T202 node query timeout | §17's 504 row gains `pipeline.node.query_timeout`. |
| 2026-09-08 | v1.8 | 091 keys | §8A `ApiKeyKind` gains **`server`** — the promotion peer's credential as a stored key (auth.md §7.7, V15). Three kinds now, and the note that a scopeless kind is refused everywhere off its own family, `/mcp` and the UI pages included. |
| 2026-09-02 | v1.7 | 046 typed templates | New §6A `TemplateType` (`sql` \| `html`, template-hierarchy-design §5) beside `TemplateEngine` — a template's kind, chosen at create and immutable across versions; the cross-reference table gains its row. |
| 2026-08-05 | v1.0 | initial draft | Initial enums reference: 18 enum categories cataloged, cross-reference table, validation discipline |
| 2026-08-07 | v1.1 | consistency campaign | Case/serialization convention added; `OutputTarget` default → `caller` (D1); `ResultDelivery` removed (D9); `execution_aborted` SSE event added (D7); `AuthAuditEvent` synced to auth §10.1 (no password/lockout events); §16 reduced to domain registry pointing at the single concrete catalog (pipeline-contract §13), D5 renames applied; single authority per enum; broken source links fixed. See [SPEC-REVIEW-2026-08](SPEC-REVIEW-2026-08.md) |
| 2026-08-11 | v1.2 | gate C review | §16: registered `template.not_found` / `datasource.not_found` as two-segment codes (read/mutate-path misses; pipeline-contract §13 v1.3); template domain row widened to `template.*`. |
| 2026-08-16 | v1.3 | pipeline composition | §18 `ExecutionTrigger` gains `PIPELINE` — a child execution spawned by a parent's PIPELINE node (V3 migration widens `chk_triggered_via` to match). |
| 2026-08-17 | v1.4 | pipeline composition | §2 `NodeType` gains `PIPELINE` — a node that executes a version-pinned pipeline as a child execution (pipeline-contract §4.9/§8.5; guarded by the new `NodeTypeSpecDriftTest` in pipeline-contract). |
| 2026-08-31 | v1.6 | 026 post-merge follow-up | §15 registers `auth.password.change_failed` / `auth.password.change_locked` — the self-service change path's failure and lockout events added by the session-only credential fix (22be7b2) after the v1.5 sync. Unregistered, docs-audit check C flagged them at auth.md:487; they are audit events, not pipeline-contract error codes. |
| 2026-08-30 | v1.5 | local password auth | §15 `AuthAuditEvent` gains the local-account events: `auth.login.bad_credentials`, `auth.login.locked`, `auth.password.{seeded,changed,reset,disabled}`, `auth.user.{created,unlocked}`; `auth.login.success`/`user_inactive` re-described as shared OIDC/local. The "no password or lockout events" note is replaced — they exist for the optional local accounts only (auth.md §5A). |
| 2026-09-02 | v1.7 | MCP audit (052) | §15 gains the **MCP audit events** table: `mcp.tool.called` (registered here for the first time — the dispatcher has emitted it since the original mcp-server build) and `mcp.tool.write` (new, 052/R4: one event per mutating tool call, node runs included). Authority for both: MCP §14; same `audit_log` sink as the auth/datasource events. Cross-reference row widened to name the §15 sub-tables. |
| 2026-09-08 | v1.8 | 101 version lifecycle | §15 gains the **version lifecycle audit events** table: `pipeline.version.discarded`/`restored`/`purged`, `pipeline.purged`, `pipeline.current_switched`, and the template twins — the first lifecycle audit events anywhere (release and draft writes were previously unaudited). Authority: Versioning §3/§7; emitted by the 101 REST verbs, all session-only. `scripts/docs-audit.sh`'s §15 event extraction widened to the `pipeline`/`template` domains (the endpoint/074 and mcp/052 precedent) so these are recognised as events, not demanded as §13 error codes. |
| 2026-09-07 | v1.5 | 087 connector seams | New **§5A `CredentialKind`** (`password` \| `token` \| `private_key` \| `service_account_json` \| `none`) — what a datasource's stored credential IS, authored by [Datasources §3.4](datasources.md#34-credential-kinds); the cross-reference table gains its row. §5 `Dialect` gains **`LAKE`** (object storage read in place; DuckDB is the engine, with a different §5.6 posture from `DUCKDB`) — not a reserved value: it ships with an adapter, a driver mapping and a CHECK. |
| 2026-09-10 | v1.9 | 112 RBAC round 1 | New **§8B `Capability`** — the ROLE axis, carried by the workspace MEMBERSHIP rather than by a credential (D-R1), and deliberately not a hierarchy: an author may not `release` and a promoter may not author, so each value is a predicate over the membership row, never an ordinal. §8 `Scope` gains an "issuable to a key?" column: `admin` left the key wire (O-2), and a session carries no scopes at all. §15 gains the round's audit events — `auth.super_admin_acting` (D-R8, emitted on READS too, because the 404 rule's promise is that a workspace is invisible from outside and the one principal exempt from it is the one whose reads most need recording), `workspace.member_added`/`removed`/`flags_changed`, `workspace.deactivated`/`reactivated`, `datasource.granted`/`revoked` — and loses `auth.workspace.provisioned` with the `auto-per-user` mode that emitted it. Cross-reference table gains the `Capability` row. |
| 2026-09-11 | v1.11 | 118 learned semantic layer | New **§19 `LearnedFactKind`** — the closed kind list of the learned semantic layer (twelve kinds, each with its scope; no JDBC-provided kind by design, D-S2) and its companion trust states; three sources (this table, the V25 CHECK, the Kotlin enum) drift-tested to one truth. §15 gains `semantics.recorded` / `semantics.retired`; §16 registers the `semantics.*` error domain (§13.15, two-segment). |
| 2026-09-10 | v1.10 | 113 workspace invitations | §15 gains the invitation audit events — `workspace.member_invited` (also fired on every RE-INVITE, because the upsert is the latest admin decision winning and it is audited every time), `workspace.invitation_revoked`, and `workspace.invitation_materialised` (fired at login, carrying `inviter` — the actor whose decision the invitee's sign-in is executing). Authority: [Auth §4.6](auth.md#46-invitations); emitted by `WorkspaceService`. |
| 2026-09-12 | v1.12 | 120 docs as tools + resource-read audit | §16 registers the `mcp.*` error domain (§13.16, two-segment `mcp.doc_not_found` — the tool-surface answer to a resource read's not-found, which is the JSON-RPC protocol's RESOURCE_NOT_FOUND and carries no §13 code). §15's MCP table gains `mcp.resource.read` — every `resources/read` audited at the reader's one choke point; until now the read side of the MCP surface left no trace at all. |
| 2026-09-13 | v1.13 | 123 table-not-found | §16's two-segment enumeration gains `datasource.table_not_found` and `datasource.table_forbidden` (§13.8 — the introspector's table resolution; the datasource domain has no entity dimension, same shape as its siblings). |

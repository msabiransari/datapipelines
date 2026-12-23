# The Managed Lake: Definitions, Deliveries, Publication and Reads

**Status:** v1.55 (#798, dp-lake P3; #810, #811, #812; #799, delivery and append; #818, managed reads and reader leases; #845, the reads' egress proxy; #851, the abandoned metadata read's bound; #824, the managed retire ceiling; #858, the settlement tick's socket bound; #866, the abandoned read's derived end; #822, the apply returns an outcome on every path; #814, discard and purge-draft audited; #878, the catalog connection's socket bound; #939, the protection window from configuration; #935, the sort columns; #967, the truncate partition refusal; #958, the remover; #957, maintenance runs; #956, profiles; #961, lateness per feed; #960, keep rules; #968, ordered appends; #959, the maintenance planner; #963, the manifest rewrite; #962, the cleanup and purge deletion parts; #964, the storage breakdown; #969, compaction; #994, a streamed scan that ended short; #997, the read test after compaction; #971, floating sort columns; #1264, compaction written by DuckDB `COPY`; #1265, appends written by DuckDB `COPY`; #996, the newest storage breakdown stays; #1015, planner isolation of invalid stored profiles; #1016, when large ordered appends are compaction candidates; #820, refuse incompatible field ids against an unapplied current release; #1013, two-CPU ordered delivery deadline measurements under shipped defaults; #1019, compaction at a zero scratch ceiling; #1020, a failed compaction keeps its committed groups; #1022, managed generation retirement triggers and projection-repair comparison; #1252, the retries of a throttled read; #1021, staged append TABLE-lease wait within admitted and executor clocks; #1317, loaded-host measurements for the wide ordered append; #1273, output row-group settings and measured legacy input coverage)
**Owner:** datapipelines.co core
**Purpose:** What a managed lake table's definition is, how it moves through its lifecycle, how an environment brings
its Iceberg table to the released definition, which schema changes are applied, and how a pipeline publishes an
immutable delivery. The design is the dp-lake design record (§5–§9); definitions are §1–§5 and delivery/append is §6–§8.

**Scope at v1.0:** the definitions exist as a service in the `lake` module ([Module Structure §5.21](module-structure.md#521-lake)).
No REST route, MCP tool or screen reaches them yet; the lake surfaces (P8) add them with their roles. The storage is
[Metadata DB §4.48–§4.52](metadata-db.md#448-lake_namespaces); the vocabularies are [Enums §46–§48](enums.md#46-laketablestatus--a-managed-lake-tables-lifecycle);
the error codes are [Pipeline Contract §13.25](pipeline-contract.md#1325-managed-lake).

---

## 1. The definition body

A table's definition is versioned like every authored artifact: DRAFT, then RELEASED, then possibly DISCARDED
(`lake_table_definition_versions`, one DRAFT per table). The body is a JSON object with four keys; any other key, at
any level, is refused. Parsing consumes one complete JSON value; trailing values are refused.

```json
{
  "fields": [
    {"id": 1, "name": "id", "type": "BIGINTEGER", "required": true, "doc": "order id"},
    {"id": 2, "name": "customer", "type": "STRING", "tags": ["pii"]},
    {"id": 3, "name": "amount", "type": "DECIMAL", "precision": 12, "scale": 2},
    {"id": 4, "name": "ordered_at", "type": "TIMESTAMP", "required": true}
  ],
  "partition": [{"field_id": 4, "transform": "day"}],
  "identifier_field_ids": [1],
  "sort_field_ids": [4, 1]
}
```

| Key | Rule |
|---|---|
| `fields` | Required, 1–500 objects with keys `id`, `name`, `type`, `precision`, `scale`, `required`, `doc`, `tags`. `id`, `name` and `type` are required |
| `fields[].id` | The column's Iceberg field id, the same on every environment. A table's first definition numbers its fields 1..n in listed order (Iceberg numbers a new table that way). A later version keeps the released version's ids; a new column takes the next id after the highest, in listed order. Unique |
| `fields[].name` | `[a-z0-9_]{1,63}`, unique in the body |
| `fields[].type` | One of the closed type list below |
| `fields[].precision`, `scale` | Only on `DECIMAL` (precision 1–15, optional — absent means the approximate decimal) and `BIGDECIMAL` (precision 16–38, required); `scale` is in 0..precision and present exactly when `precision` is |
| `fields[].required` | Boolean, default `false` |
| `fields[].doc` | At most 1,000 characters; no control character but newline and tab |
| `fields[].tags` | At most 16 tags, each `[a-z0-9_]{1,63}`, unique. Tags are DP's semantics; they are not written to Iceberg |
| `partition` | Optional, at most 8 objects `{field_id, transform}`. `transform` is `identity`, `year`, `month`, `day`, `hour`, `bucket[N]` or `truncate[N]` (N in 1–10,000, written without leading zeroes), and must be one Iceberg accepts for the column's type. The same field takes at most one time transform; no entry repeats. A numeric `truncate[N]` stays valid, but an append refuses the lowest values of the column's range that it cannot hold ([§7](#7-append-publication)) |
| `identifier_field_ids` | Optional ids of required fields, each listed once; an approximate `DECIMAL` cannot be one |
| `sort_field_ids` | The table's sort columns: 1–4 field ids of the body, each listed once, in significant order; a sort column may be optional. Required while the table has never been released (`missing`); an empty array is `empty`, more than 4 `too_many`, a non-integer `wrong_type`, an id no field has `unknown_field`, a repeat `duplicate`, and a `BINARY` field `unsupported_type`. An approximate `DECIMAL` (a floating-point column) may be a sort column ([#971](https://github.com/msabiransari/datapipelines/issues/971)): its rows are written in Iceberg's order, `-0.0` before `+0.0` and `NaN` last (see §7). Once the table has been released, the list is fixed: see below (`locked`) |

**Unapplied current releases and field-ID compatibility ([#820](https://github.com/msabiransari/datapipelines/issues/820)).**
The released-intent allocator stays unchanged across environments: new fields take the next ids after the current
released definition's highest, and DP never rewrites a field id. When this environment's current released version has
not applied (`current_definition_version != applied_version_here`), both draft writes (after the `If-Match` hash
check) and releases (under the table row lock, after the sort-column recheck) also verify that the candidate's field
ids match what Iceberg will assign here: `1..n` in listed order when no version has ever applied, or
`appliedMaxId + 1, +2, …` in encounter order for every field whose id is absent from the locally applied version
(existing applied ids consume no position, while fields introduced by the unapplied release still count in order).
The first mismatch is refused before storage or release as `lake.definition.unapplied_release` with `table_id`,
`current_version`, `applied_version`, `apply_state`, `field`, `expected_id` and `given_id`. A correction that keeps
the unapplied release's new fields in order is admitted without changing their ids. To drop or replace fields from a
rejected release when an applied version exists, discard the unapplied current release (rechecking the current
pointer if earlier unapplied releases remain) and redraft from the applied version: ids introduced only by a
discarded unapplied release were never committed to Iceberg and can be reused starting at the applied maximum plus
one when redrafting from that version. When no version has applied here, supply field ids `1..n` in listed order
while staying valid against the current release (never discard a sole release with no open draft). When the current
release is `pending` or `applying`, the author may also retry after it applies successfully.

The closed type list maps each DP logical type to exactly one Iceberg type:

| DP type | Iceberg type |
|---|---|
| `BOOLEAN` | `boolean` |
| `INTEGER` | `int` |
| `BIGINTEGER` | `long` |
| `DECIMAL` (no precision) | `double` |
| `DECIMAL(p,s)`, p ≤ 15 | `decimal(p, s)` |
| `BIGDECIMAL(p,s)`, 16 ≤ p ≤ 38 | `decimal(p, s)` |
| `STRING` | `string` |
| `BINARY` | `binary` |
| `DATE` | `date` |
| `TIME` | `time` |
| `TIMESTAMP` | `timestamptz` |

`NULL` is not a column type. Iceberg types with no DP spelling (`float`, `timestamp` without zone, `uuid`, `fixed`,
nested types) cannot be defined, and a table holding one cannot be read back as a definition.

**Sort columns are fixed by the table's first release.** The first version EVER released (the lowest version with a
release time, RELEASED or DISCARDED) fixes `sort_field_ids`: every later draft, and every later release, must carry
exactly its list, the same ids in the same order, or is refused `locked`; another order needs a replacement table.
Discarding that release frees nothing. Before the first release the author may change the list freely. A table first
released without the key (a legacy table, stored before the key existed) stays without it: a draft that adds the key
is `locked`, and the table stays unsorted. The order is always ascending with nulls first, per column; the first apply
writes it as the Iceberg table's sort order, and nothing changes it afterwards (§4). A sort column cannot be dropped
(its id would be `unknown_field`) and cannot leave the list (`locked`).

**Not in the body:** the table's name and namespace (they are the table row's), Iceberg properties (DP sets a closed
list itself, `dp.definition.version` among them, and one `write.metadata.metrics.column.<name>` = `truncate(16)` per
sort column, so every writer keeps the sort columns' bounds) and the table's maintenance and write tuning (its
profile, §11; the table row names it in `profile_id`, and its `policy_json` holds only the two pause keys).

**Validation before storage.** A body is parsed and checked before anything is written; the first broken rule is
refused as `lake.definition.invalid_body` with `details.path` (for example `fields[2].precision`) and `details.reason`
(`grammar`, `duplicate`, `id_sequence`, `unknown_key`, `unknown_type`, `out_of_range`, …). An invalid body never
reaches `body_json` or `body_hash`. A valid body is stored in canonical form; `body_hash` is the SHA-256 of the
stored JSON, and every later write names the hash it read (optimistic concurrency).

---

## 2. Lifecycle

`D` is a DRAFT, `R` RELEASED, `X` DISCARDED; `cur` is the table's current definition version. **dev** is an
authoring deployment (`datapipelines.deployment.authoring-enabled=true`); **hard** is any other. In a hard deployment every
verb below is refused `lake.definition.authoring_disabled`, with nothing changed: definitions reach it only by
promotion (P9). Lifecycle mutations lock the managed-table row before version rows, so eligibility checks serialize with apply claims and final stamps.

| Before | Event | Posture | Outcome | After |
|---|---|---|---|---|
| no table | create (namespace, table, body) | dev | allowed: the namespace row is created if absent, the table row and `1D`, `apply_state` NULL. Nothing in Iceberg yet | `1D cur=∅` |
| table exists | create, same names | dev | refused `lake.definition.name_taken` | unchanged |
| `1D cur=∅` | write (body, hash of `1D`) | dev | allowed: `1D` is overwritten in place | `1D cur=∅` |
| `1D cur=∅` | write with another hash | dev | refused `lake.definition.version_conflict` | unchanged |
| `1D cur=∅` | release(v1) | dev | allowed: `1R`, `cur=1`, `pending`; then applied (§3) | `1R cur=1` |
| any draft `nD` | release(vn) of a draft whose stored `sort_field_ids` break the sort-column rule (§1) against the table's first version ever released — a draft stored before the rule, or none when the table was never released (`missing`) | dev | refused `lake.definition.invalid_body` (`details.path` `sort_field_ids`); nothing released, no audit row. Release rechecks the sort-column rule and, for an unapplied current release, the field-id rule below; the other body rules held when the draft was stored | unchanged |
| `cur` unapplied (`cur ≠ applied`) | write (body, matching hash) whose field ids disagree with Iceberg's assignment against the applied version (or `1..n` when none has applied; §1) | dev | refused `lake.definition.unapplied_release` (after `version_conflict` on a stale hash); nothing stored | unchanged |
| any draft `nD`, `cur` unapplied (`cur ≠ applied`) | release(vn) whose stored body's field ids disagree with Iceberg's assignment against the now-locked applied version (or `1..n` when none has applied; §1) | dev | refused `lake.definition.unapplied_release` (after missing-target, status, hash and sort-column checks); nothing released, no audit row | unchanged |
| `1D cur=∅` | purge draft | dev | allowed: the draft goes; a table left with no version goes, and a namespace left empty goes | no table |
| `1R cur=1` | write (body, hash of `1R`) | dev | allowed: copy-on-write opens `2D` | `1R 2D cur=1` |
| `1R cur=1` | write with another hash | dev | refused `lake.definition.version_conflict` | unchanged |
| `1R cur=1` | release(v1) | dev | refused `lake.definition.not_draft` | unchanged |
| `1R 2D cur=1` | write (body, hash of `2D`) | dev | allowed: `2D` is overwritten in place | `1R 2D cur=1` |
| `1R 2D cur=1` | release(v2) | dev | allowed: `2R`, `cur=2`, `pending`; then applied (§3) | `1R 2R cur=2` |
| `1R 2D cur=1` | release(v2) naming a stale hash | dev | refused `lake.definition.version_conflict` | unchanged |
| `1R 2D cur=1` | purge draft | dev | allowed: `2D` goes, the table stays | `1R cur=1` |
| `1R cur=1` | purge draft | dev | refused `lake.definition.not_draft` | unchanged |
| `1R 2R cur=2`, applied here = 1 | discard(v2) | dev | allowed: `2X`; `cur` falls to the highest RELEASED (1); the state becomes `applied` (1 is applied here) | `1R 2X cur=1` |
| `1R 2R cur=2`, applied here = 2 | discard(v2) | dev | refused `lake.definition.applied_version`: this environment's Iceberg table holds v2 | unchanged |
| any current version, `applying` | discard(any version) | dev | refused `lake.definition.table_busy` | unchanged |
| `1R 2D cur=1` | discard(v2) | dev | refused `lake.definition.not_released` | unchanged |
| `1R cur=1`, the table changed outside DP (drift) | write the live shape (hash of `1R`), release(v2) | dev | allowed: `2R`, `cur=2`; the apply sets only the table's `dp.definition.version` (§4 rule 2) | `1R 2R cur=2`, applied here = 2 |
| any | any verb on an unknown table or version | both | refused `lake.definition.not_found` | unchanged |
| any | any verb | hard | refused `lake.definition.authoring_disabled` | unchanged |

Release writes `lake.definition.released`, discard `lake.definition.discarded` and purge-draft
`lake.definition.draft_purged`, each in its own transaction with the acting user and the surface it came through
([Enums §15](enums.md#15-authauditevent--auth-audit-log-events)): a failed audit insert rolls the step back, and a
refused step writes no row. The apply that follows a release writes its own event. A release's answer carries the apply's outcome; a refused apply never
undoes the release (landed is not applied, dp-lake record ruling 8).

---

## 3. Apply states

`apply_state` says whether THIS environment's Iceberg table holds the table's current definition. It is NULL until
the first release.

```
release / promotion landing ──► pending ──(attempt owns the row)──► applying ──► applied
                                   ▲                                   │  └────► failed
                                   └──────── retryable give-up ◄────────┘
```

| From | Event | To |
|---|---|---|
| NULL, `applied`, `failed`, `pending` | a release makes a version current | `pending` (`applying` stays `applying`) |
| `pending`, `failed`, `applying` | an attempt marks the row with its operation id | `applying` |
| `applying` | the attempt finds the Iceberg table already at the definition (a crash after its commit) | `applied`, no commit |
| `applying` | the attempt finds the table's shape already equal to the definition under another version stamp, or none (drift adopted, a tags-only version) | `applied`, one commit that sets only `dp.definition.version` |
| `applying` | the attempt commits the change | `applied` |
| `applying` | the change is refused (§4), drifted, or refused by Iceberg before the commit | `failed`, `apply_error_json` holds `code` and the detail |
| `applying` | the namespace or table lease is busy past the wait, the catalog fenced or restored, or a step before the commit failed with an error the catalog does not classify (`lake.definition.apply_unclassified`) | `pending` |
| `applying` | the attempt cannot say what it left: the catalog connection failed while the commit was in flight, the commit step failed with an error the catalog does not classify, or DP's metadata store failed at or after the `applying` mark so the row could not be stamped (`lake.definition.apply_unclassified`) | stays `applying`; a verify settles it |
| `applying` | a verify finds no catalog revision by the attempt's operation | `pending` |
| `applying` | a verify finds the attempt's revision | `applied` |

**One attempt.** An attempt takes the NAMESPACE lease first when the Iceberg namespace does not exist yet, then the
TABLE lease `<namespace>.<table>`, polling until the earlier of `datapipelines.lake.admission.lease-wait-seconds`
and the attempt's deadline. A lease still held by another operation ends the attempt `table_busy` with nothing
changed. Each try waits at most `datapipelines.lake.catalog.lock-timeout-seconds` on a lease row that another
transaction holds, such as a dead attempt's catalog transaction that is still open, and then counts as busy (#812).
The final row-lock wait can therefore finish up to one lock timeout after the polling horizon, including the
attempt's deadline. It marks the row `applying` under its own operation id, creates the namespace if needed, heartbeats the
table lease, plans (§4), commits through the fenced catalog, and only then stamps the row. Every stamp is conditional
on `apply_state = 'applying'` AND the attempt's own operation id: an attempt that was overtaken (a newer release, a
verify) changes nothing. Leases are released when the attempt ends, whatever its outcome.

**Crash between commit and stamp.** The catalog's revision log records every commit with its operation id. If the
process dies after the commit, the row stays `applying`. A later attempt finds the table already at the definition
(same shape, `dp.definition.version` = the version) and stamps `applied` without a commit; a verify of the dead
attempt reads the revision log and stamps `applied` (a revision exists) or `pending` (none does). A verify leaves
alone a row whose table lease is still held, or whose lease row another transaction holds past the lock timeout.

**An unclassified failure at any step.** Any step of the apply can fail with an exception that is not one of the
catalog's refusals: the release's deadline read, opening or closing a catalog session, loading or planning the table,
the commit, or DP's own metadata store (the leases, the `applying` mark, the stamps). The attempt never throws it: the
failure is logged once at ERROR naming the step ([Observability §3.4R](observability.md#34r-the-lake-table-definition-apply-events-798))
and the attempt's outcome is `lake.definition.apply_unclassified`. Before the commit nothing was committed, so the row
is put back to `pending`, or stays `pending` when it was never marked. From the commit on, or wherever the row could
not be stamped, the outcome is unknown and the row is left for a verify, which settles an `applying` row from the
revision log; a row whose mark never landed stays `pending` for the retry verb (P8). A failed lease release or table
session close is logged and dropped: the leases end by their own deadline and the outcome stands. A namespace session
that fails to close ends the attempt `pending` before the table step. A release that reaches any of these returns the
outcome rather than throwing, because its landing has already committed; after the landing it refuses only a table or
version that does not exist (`lake.definition.not_found`).

**A catalog server that never answers (#878).** Every catalog connection is opened with pgjdbc's `socketTimeout` =
`datapipelines.lake.catalog.statement-timeout-seconds` + 5 s — B, 35 s as shipped — derived in one place (the fenced
pool) and read back from the connection before the lease settings are sent; a connection that does not report B is
closed and refused, never used. The server-side `statement_timeout` cannot end a statement on a server that accepts
and never answers: the catalog sets no JDBC `queryTimeout`, so the driver sends no cancel, and the read ends at B
alone with SQLState `08006` (measured: 8.0 s at a 3-second setting, pgjdbc 42.7.13, a paused server). An apply whose
session open, namespace create, table read or table create ends this way returns `pending` with
`lake.catalog.outcome_unknown`, and the next attempt reads the catalog again before it decides (a create that did land
is found by that read); a table commit that ends this way is unknown and stays `applying` for a verify (the table
above). Nothing is replayed (design record §8a).
**Opening a connection.** The bound is on the socket before the first handshake read, so a silent server ends the
open with `08001` (connect), not `08006` (an established session): within B under `sslmode=disable`, and within
`min(sslResponseTimeout, B) + B` under the default `sslmode=prefer` — the SSL request's wait, then the driver's own
attempt without TLS, which is handshake fallback and sends no catalog statement (measured at B = 6 s: 6.0 s and
11.0 s). Each TCP connect is bounded separately by `connectTimeout` (the driver's default 10 s), and
`gssEncMode=prefer` or `require` adds one `min(gssResponseTimeout, B)` wait per attempt. `sslmode`, `connectTimeout`
and `sslResponseTimeout` are the inputs of this envelope; a catalog URL carrying `socketTimeout`, or a zero
`connectTimeout`, `sslResponseTimeout` or `gssResponseTimeout` (zero means no timeout), is refused when a catalog
session opens ([Configuration §3.36](configuration.md#336-managed-lake-dp-lake-785)). The assumptions: pgjdbc honours
`socketTimeout` (read back on every connection) and applies it before the handshake (`ConnectionFactoryImpl.tryConnect`
at 42.7.13).

**What `applied` writes,** in one transaction with the stamp: the column semantics projection
(`lake_column_semantics`, rebuilt from the definition: field id, name, DP and Iceberg type, required, doc, tags) and,
when the lake's datasource row exists, the `lake_tables` registry row (`origin = 'managed'`, namespace
`[lake, namespace]`, the current revision's metadata location and sequence, never moved backwards), and the
`lake.definition.applied` audit row. `failed` writes `lake.definition.apply_failed`.

---

## 4. The supported-change policy

An apply compares three shapes by field id: the Iceberg table's current one (S: its columns, partition fields,
identifier fields and sort order, the order read whole, with each column's transform, direction and null order), the
definition it was last applied from (named by its `dp.definition.version` property) and the intent (the current
definition).

1. S equals the intent and the property already names the version: nothing to do, `applied`.
2. S equals the intent but the property names another version, or none: one commit sets only the property (no
   schema, spec or data change), `applied`. A version that changes only tags takes this path too.
3. S differs from the definition it says it was applied from: someone changed the table outside DP.
   `failed`, `lake.definition.drift`, with `details.diff` listing the changes between that definition and S.
   The exit is rule 2: write the live shape as a new draft and release it. Build the draft on the version applied
   here; if an unapplied current release holds other field ids, a draft write or release that conflicts with the
   applied version is refused `lake.definition.unapplied_release` (§1) — discard the unapplied current release
   (rechecking the pointer if earlier unapplied releases remain) before redrafting the live shape from the applied
   version ([#820](https://github.com/msabiransari/datapipelines/issues/820)).
   A sort order changed outside DP has no such exit, since the sort columns are fixed by the first release (§1): put
   the order back with the tool that changed it, and the next apply finds the shapes equal.
4. Otherwise the change from S to the intent is classified, and only a COMPATIBLE change is staged and committed.

| Change | Class | Refusal |
|---|---|---|
| add an optional column | compatible | — |
| add a required column to a table with no rows | compatible | — |
| widen `int`→`long`, `float`→`double`, a decimal's precision (same scale) | compatible | — |
| change a column doc; change tags | compatible | — |
| add a partition field (it applies to new data) | compatible | — |
| drop a column | reviewed | `lake.definition.reviewed_change` |
| rename a column | reviewed | `lake.definition.reviewed_change` |
| reorder columns (a new column placed before an existing one included) | reviewed | `lake.definition.reviewed_change` |
| make a column optional | reviewed | `lake.definition.reviewed_change` |
| remove or reorder partition fields | reviewed | `lake.definition.reviewed_change` |
| add a required column to a table with rows | breaking | `lake.definition.breaking_change` |
| narrow or otherwise change a type; change a decimal's scale | breaking | `lake.definition.breaking_change` |
| make a column required | breaking | `lake.definition.breaking_change` |
| change the identifier fields | breaking | `lake.definition.breaking_change` |
| change the sort columns | breaking | `lake.definition.breaking_change` (authoring refuses it earlier, `lake.definition.invalid_body` with reason `locked`, §1) |

Whether a table holds rows is read from its current snapshot. A table with no snapshot has none. Otherwise
the snapshot summary's `total-records` decides, and a summary without that key counts as rows, the conservative answer
for the required-column rule.

A version holding several changes takes the strictest class. Reviewed changes are refused in the first release; a
breaking change's remedy is a replacement table and deprecating the old one. A refusal's `apply_error_json` carries
`change_class`, `table_has_rows` and `changes`, each change `{kind, field_id, detail}`; a drift carries `reason`,
`applied_definition_version` and `diff` in the same change shape. The staged transaction is read back before the
commit: if it does not equal the intent, the apply fails as drift (`reason: staged_mismatch`) with nothing committed.
A change Iceberg itself refuses while staging fails as `breaking_change` (`reason: iceberg_validation`).

Every release that changes anything is one Iceberg commit, a doc- or tags-only release included (the version
property moves).

---

## 5. Names

| Name | Form | Where |
|---|---|---|
| Namespace | `[a-z0-9_]{1,63}`; one level | `lake_namespaces.name`, the Iceberg namespace |
| Table | `[a-z0-9_]{1,63}`, unique in its namespace | `lake_tables_managed.name`, the Iceberg table |
| Table location | `<storage root>/<namespace>/<table id>` (the table row's UUID, never a name: a dropped and re-created name gets a new location) | the Iceberg table's `location` |
| Table lease | `<namespace>.<table>` | `lake_leases` (kind `table`) |
| Registry namespace | `[<lake name>, <namespace>]` | `lake_tables.namespace` |
| Lease operation | `lake.definition.apply`, `lake.definition.verify` | `lake_leases.operation` |

Both names are checked before any catalog call or SQL; a name outside the grammar is refused
`lake.definition.invalid_body` with `details.path` `namespace` or `table`.

---

## 6. Deliveries

A delivery is one immutable folder under the configured landing prefix:
`<landing-prefix>/<feed>/<delivery-id>/`. The sender uploads one or more CSV files or one or more Parquet
files, then an **empty `_done` object last**. Mixing file formats is refused. Feed and delivery id each match
`[a-z0-9_-]{1,64}`; neither can contain a slash. Keep source folders for at least the recovery protection window
and enable bucket versioning. DP never moves or deletes landing objects.

The guarantee requires the sender to leave the folder unchanged after `_done`. DP records a trusted,
paginated S3 listing of exact keys, sizes and ETags; its fingerprint covers the sorted triples. It materializes
only those exact objects into `delivery` and exposes their metadata as `delivery_files(key, size, etag)`.
After the delivery node's SQL, DP lists again. A changed fingerprint fails as
`lake.delivery.changed_during_read` with phase `staging`. This detects changes after reading; it is not an
atomic conditional object read and cannot detect a sender changing an object and restoring its original ETag
between observations. Versioning helps the operator investigate; this release does not pin reads to version ids.

One pipeline may declare one delivery node, a DQL node using DuckDB tempdb:

```yaml
settings:
  tempdb:
    engine: DUCKDB
nodes:
  - id: land
    type: DQL
    source: tempdb
    delivery: {feed: orders, id: "$batch_id"}
    template: {id: ingestion/read_delivery.sql, version: 1}
    output: {target: tempdb, table: staged_orders}
```

The template reads `FROM delivery`; author SQL never needs a path. `id` may be literal or the standard
`$context_key` reference to a resolved parameter. The resolved value is validated before any S3 request.
DP loads extensions and writer credentials on its trusted root, materializes the tables, then locks the
database before author access. External reads and configuration changes remain refused on author connections.

Admission holds one ingestion slot and reserves
`max-delivery-bytes × staging-expansion-factor` scratch **before listing or opening the database**. Both share
one `lease-wait-seconds` wait budget (60 s shipped); exhaustion is retryable `lake.capacity.busy`. Once admitted,
the delivery keeps that ingestion slot and scratch reservation through staging and while polling for a busy TABLE
lease at writeback (#1021): the writeback wait is bounded by the earliest of the original admitted `job-timeout`
deadline, remaining node wall-clock time, remaining execution wall-clock time, or explicit caller cancellation
rather than `lease-wait-seconds`, and polling provides no FIFO or ordering guarantee against other deliveries or
maintenance. Oversize input is refused from the listing. The database closes at execution cleanup; a quarantined
native lease keeps its scratch and ingestion slot until physical finalization. The PostgreSQL admission clock fixes
the job deadline once; later lease acquisition and heartbeat do not extend it.

**The shipped largest delivery and its scratch** (#997; owner ruling 2026-11-16). `max-delivery-bytes` ships at 1GB
(2GB before). A delivery reserves `max-delivery-bytes × staging-expansion-factor` whatever its real size, so at the
shipped values each delivery holds 10 GiB and two deliveries hold the whole shipped `scratch-bytes` (20GB).
Compaction declares at most `scratch-bytes` less one delivery's reservation (§11, *Compaction*): 10 GiB at the
shipped values, where 2GB left it 0. While two deliveries hold their reservations, a due compaction is refused
`capacity` / `scratch_refused` and is planned again: in #997's control at the shipped values, six runs a minute apart
were refused during two concurrent 1 GB deliveries, and the first run after both published committed its group. A
delivery above the limit is refused `lake.delivery.too_large` (HTTP 413, "Delivery exceeds the configured byte
limit.") by the listing when the execution opens, before any node runs: #997's 1,998,764,149-byte delivery failed
19 ms after its execution started, with no ledger row and no new snapshot, and the table's row count unchanged. A
deployment that needs larger deliveries raises `max-delivery-bytes` and `scratch-bytes` together (the reservation
must not exceed `scratch-bytes`, [Configuration §3.36](configuration.md#336-managed-lake-dp-lake-785)). The one
measured example is 2 GiB deliveries: two of them (20 GiB each) beside a compaction declaring 14 GiB (7 × a 2 GiB
per-run cap) need 54 GiB of scratch, which #997's third round admitted at a 13 GiB container. In that historical
November 2026 run (before #1021, when `lease-wait-seconds` still capped staged writeback waits at 60 s), the first
2 GiB delivery held the TABLE lease for about 2,110 s and the second failed `lake.table.busy` after 60 s; after
#1021 a staged delivery waits past 60 s while its clocks remain, though a 2,110 s hold still outlasts the shipped
300 s node and 600 s execution wall clocks (#1013, #1021). Reserving scratch by a delivery's real size instead of
by the limit is #1024.

The permanent ledger key is `(table, feed, delivery-id)`. The same fingerprint after PUBLISHED skips that
table's append and reports **already published**. A different fingerprint under the same key always refuses
`lake.delivery.changed`; corrected input needs a new delivery id. A FAILED delivery may retry with a fresh
operation id; permanent attempts retain the older evidence. An unresolved live publication stays busy.
Targets must be ACTIVE: DEPRECATED refuses ingestion, and ARCHIVED or PURGED is unavailable.

## 7. Append publication

Each target is a DQL/tempdb node with
`output: {target: datasource, datasource: <managed-lake-name>, table: "namespace.table", mode: append}`.
There is at most one append per target table; `replace` is refused. Every append's transitive `depends_on`
must contain **every non-append node**, including the delivery and all validation nodes. A SCRIPT node with
rejects must be strict. Append nodes may run in parallel with each other; publication is atomic per target
table, not across several targets. An author who filters rows in SQL publishes the filtered result; those
omitted rows cannot be published later under the same delivery id.

**Delivery timing under shipped defaults (#1013).** Four clocks govern an ordered delivery execution.
Executor JDBC statement budgets — `node-query-timeout-seconds` 60 s on tempdb (land, append metadata,
append materialization, Scan 1, Scan 2 and each individual wide-fallback batch query) and
`node-query-timeout-seconds-by-dialect.lake` 180 s on managed reads — govern only the JDBC driver calls
(`Statement.execute*`, `PreparedStatement.getMetaData`): a query span ends when `executeQuery` returns its
cursor or throws, and the time then spent draining that cursor is not statement time. Internal statements
carry other budgets: landing materialization and the append writer's `COPY` run with the seconds remaining
before `admission.job-timeout` (2 h) as their JDBC timeout, and fenced catalog calls with
`catalog.statement-timeout-seconds` (30 s). Once `StableInput.scan` returns from `executeQuery` into
`rows.use(consume)`, the enclosing node wall clock (`node-timeout-seconds` 300 s), the execution wall clock
(`execution-timeout-seconds` 600 s) and the admitted-job clock (`admission.job-timeout` 2 h, on the catalog
clock from admission through release) keep running through post-query cursor draining and writer staging;
on the wide path each wide-fallback batch query opened while draining is timed separately at 60 s.

Measured at two CPUs, 13 GiB container memory/swap, 20 GiB disk-backed scratch and shipped defaults on the
DuckDB 2.0.1.0 writer (`#1265`, zero node or pipeline timeout overrides, 90% acceptance ceilings: 54 s
tempdb statement, 162 s reader, 27 s catalog, 270 s node, 540 s execution, 6,480 s admitted job). The two
shapes keep their source and target apart. *Wide* is an unsorted descending-key `k,s` CSV delivery
(deterministic non-repeating 100,000-byte ASCII payloads, the last row's payload trimmed so the delivery
lands on an exact byte count) appended into an ascending target table sorted on `k`, with
`lake.append.ordered_scan_batched` active. *Mixed* is an unsorted Parquet delivery — rows generated in
increasing `id` with a modular `customer_id = (id * 7919) % 50000`, written as Zstandard Parquet bulk parts
plus an uncompressed `PLAIN` tail part (no dictionary, no statistics) that lands the delivery on an exact
byte count — appended into a target table sorted on `customer_id, id`. The deliveries are never pre-sorted;
only the target tables are.

At 1 GiB (1,024 MiB, 1,073,741,824 B), Wide (10,737 rows) passed three consecutive runs. The runs recorded
node 82.64–83.99 s, execution 120.51–122.59 s, max tempdb statement 15.18–16.53 s, managed reader 0.49–0.62
s, scratch peak 4.29–5.09 GiB, writer `COPY` 4.32–4.69 s. Each included 132 timed `executeQuery` calls
within 142 observed Wide fallback JDBC calls. Mixed reached `pipeline.node.timeout` at 305.05 s during Scan
2 cursor draining and writer staging before `COPY`. The longest tempdb JDBC call took 17.20 s. The Mixed
input had 49,332,200 rows. Scan 1 returned its cursor after 0.005 s, followed by 64.43 s of draining. Scan 2
returned its cursor after 13.59 s. The cursor drain lasted 209.28 s within 224.23 s of writer staging, with
a 8.51 GiB simultaneous scratch peak.

The adjacent single-trial Mixed bracket was 720 MiB passing (269.60 s node) and 721 MiB exceeding the 270 s
acceptance ceiling (273.79 s node). The **experimental timing ceiling was 672 MiB** (704,643,072 B), with
three consecutive passes on each shape. Mixed (32,371,026 rows) recorded node 247.71–249.84 s, execution
272.22–274.45 s, max tempdb statement 10.54–11.05 s, managed reader 1.78–1.85 s, scratch peak 5.44–5.54 GiB,
writer `COPY` 21.77–22.15 s. Wide (7,047 rows) recorded node 48.38–50.00 s, execution 71.89–74.11 s, max
tempdb statement 7.14–8.08 s, managed reader 0.32–0.34 s, scratch peak 2.16–2.57 GiB, writer `COPY`
2.95–3.17 s. The 22 earlier trials remain partial because they lack trial-window activity records. The 860
MiB timeout remains partial because the observer missed writer-unwind spans. The first fresh 1 GiB Wide run
remains partial because committed-data verification did not complete.

These measurements use the shipped lease wait before #1021. A2 confirmation at the shipped 1 GiB maximum
remains open. The [`1GB` delivery maximum](configuration.md#336-managed-lake-dp-lake-785) remains the
shipped default. #997 owns calibration, any replacement default and §4 step 2 / A2 / A11 verification at the
adopted bound.

In the separate **overridden comparison** (2 GiB Mixed, `max-delivery-bytes=2GB`, `scratch-bytes=32GB`,
3,600 s execution/node/query ceilings, 3,600 s node and query requests, both egress ages at 3,630 s and a 1
min maintenance plan interval, 98,680,231 rows), publication took 768.08 s node, 840.78 s execution and
841.45 s admitted job. The maximum tempdb statement took 32.71 s, writer `COPY` took 66.54 s and the paired
managed-reader statement took 4.84 s. Simultaneous scratch peaked at 17.95 GiB. The comparison preserved
`orphan-grace-hours × 3600 > job-timeout + catalog.statement-timeout-seconds + 3600`.

The effective member or key role needs `lake.append` as well as execute permission. Authors, workspace admins,
super admins and the system actor hold it; viewers and promoter keys do not. Entry points stamp the grant,
children inherit it, schedule save checks it, and the runner refuses a missing grant before taking a lease.
The grant never derives from the user id alone. Draft execution on an authoring server is permitted and its
recipe records the actual draft body. Receivers may append to their applied definitions.

The DAG evaluates author SQL once into a stable native result and preserves its original column labels and
types. Before claiming `RECEIVED → PUBLISHING`, the runner polls for the target's TABLE lease until the
earliest of the delivery's unchanged original admitted deadline (`admission.job-timeout`), remaining node
wall-clock time, remaining execution wall-clock time, or explicit caller cancellation — never cutting the
wait short at `admission.lease-wait-seconds` (#1021; apply leases in §3 and maintenance runs in §11 keep
their own clocks). The delivery retains its ingestion slot and scratch reservation while polling, with no
FIFO or ordering guarantee against other deliveries or maintenance; the JDBC statement clock
(`node-query-timeout-seconds`) governs statements rather than the poll. Each winning stop produces its own
outcome and releases the slot and scratch on cleanup: admitted deadline expiry throws `lake.table.busy`
with `table_lease` and `admitted_deadline` (filtered under bounded diagnostics; `lake_deliveries` records
`FAILED / validation / lake.table.busy`), node expiry reports `pipeline.node.timeout` with
`timeout_seconds`, `elapsed_ms` and `phase = writeback` (`FAILED / validation / pipeline.node.timeout`),
execution expiry reports `pipeline.execution.timeout` with `elapsed_ms` (`FAILED / validation / NULL`),
and explicit caller cancellation reports `execution_aborted` with the original reason and no failure code
(`FAILED / validation / NULL`). Once the TABLE lease is acquired, the runner rechecks caller activity inside
its release-and-settle scope, conditionally claims `RECEIVED → PUBLISHING` (an ownership refusal remains
distinct from admitted-deadline expiry, and post-acquisition lease/heartbeat loss reports
`lake.append.authority_lost` while an already-fenced commit still settles), and validates before creating
files. Names match using DuckDB's ASCII case-insensitive identifier rule; ambiguous or extra columns are refused.
Missing optional fields become null; missing required fields, required nulls and incompatible or narrowing
types are refused. Decimal precision/scale must fit the applied Iceberg schema. Two scans of the stable result
perform the required-null prepass and file writing without rerunning volatile author SQL.

**A value a `truncate` partition cannot hold (#967).** Iceberg's `truncate[N]` keeps the column's type and rounds
toward negative infinity, so at the lowest values of an `INTEGER`, `BIGINTEGER`, `DECIMAL(p,s)` or `BIGDECIMAL`
column's range its result leaves the type: a decimal gains a digit (`DECIMAL(15,3)` `truncate[2]` of
`-999999999999.999` is `-1000000000000.000`), which the catalog commit then fails on; an integer wraps far above
the row (`INTEGER` `truncate[10]` of `-2147483648` is `2147483646`), which would publish a partition that a reader's
pruning skips. Which values are hit depends on N (`truncate[3]` hits none of a decimal's; `truncate[2]` none of an
integer's). The first scan therefore also applies Iceberg's own function to every such value, as it would be written,
and refuses the delivery with `lake.append.partition_value_out_of_range` and a per-partition-field row count, after a
required-null refusal and before any file is written. Strings, `identity`, `bucket` and the time transforms are not
checked. The definition stays valid (owner ruling 2026-11-13). The refusal is temporary: it goes when Iceberg keeps
the value inside its type, decimal in apache/iceberg issue 17027, `int` and `long` in issue 13105 (closed as not
planned) and 17027's discussion; a tripwire test in the lake module goes red when either changes.

Files go under the table's `data/` prefix, using Zstandard Parquet and the applied
partition transforms: identity, year, month, day, hour, bucket or truncate. **The writer (#1265)** is the shared
DuckDB `COPY … (FORMAT parquet, RETURN_STATS true)` that compaction uses. The second scan feeds each row, with its
partition's ordinal (Iceberg computes the partition), into one staged table in the delivery's **append writer
database** — a sub-scratch database inside the delivery's staging reservation ([Staging §8.5](staging.md)), with
`min(staging-memory-limit, 512 MiB)` of memory, one thread and insertion order kept, created at the first append
and reused by every target of the delivery in turn. Then one `COPY` per partition (one for an unpartitioned table)
writes that partition's rows, in staged order, into a fresh folder `data/<operation>-<ordinal>/`, and DuckDB's
returned statistics become the data files. Each partition's written row count must equal its staged count, then the
total. The profile's targets apply unchanged, except that a row group is never larger than 8 MiB (the stored group
target, the file target and 8 MiB: the smallest wins). Every eligible column chunk DuckDB dictionary-encodes gets its
default Parquet bloom filter; a chunk that falls back to plain encoding (high cardinality) has none. Exceeding
`max-open-partitions-per-append` fails while staging, before any `COPY`, so no object is written. A first-scan or
second-scan refusal or cancellation writes no object either; a failure after the first `COPY` leaves that
partition's files uncommitted for the remover. An empty result still creates a publication snapshot and permanent
duplicate evidence, with no data file. The worker never deletes its files, even after a failure or unknown
outcome. Every Iceberg FileIO refuses and records library deletion requests for later maintenance. Files that
Iceberg's Java writer wrote before #1265 stay in their tables and read alongside the new ones.

**TEMPORARY (duckdb/duckdb-httpfs#560, #1271).** The pinned DuckDB rejects a fresh S3 output folder as nonempty when
literal-name mode is on, so the append writer database never sets that mode, holds the lake's one secret and reads
nothing from the object store. Before anything is staged, the writer requires the table's
`<table>/data/<operation>-` prefix to be a plain path (letters, digits, `.`, `_`, `-`, `=` and `/`); a lake whose
bucket prefix holds another character fails the append before any row is staged, leaving the table as it was. The
rule goes away once the pinned DuckDB carries the fix.

**Very compressible wide text (#1304).** KNOWN LIMIT (#1304). An append that writes a large amount of unique, wide
text that compresses extremely well to one partition in one delivery can run the append writer out of memory (512 MiB
at shipped settings) while DuckDB writes the file to S3. Measured: 300,000 rows with a unique text of about 1,950
characters each (585 MB of text that compresses to 5 MB) fail; 200,000 rows of the same text pass. Ordinary data is
not affected: non-repeating text of the same size, a few repeated wide values and 8 million narrow rows all passed at
512 MiB. The caller sees `lake.append.failed`; the delivery is recorded failed in phase publish with
`pipeline.staging.memory_limit_exceeded`; no object is written and the table is unchanged. The way out is smaller
deliveries, so that less of such text goes to one partition at a time. The same write to a local file needs about
30 MiB. DuckDB tracks the difference in [duckdb/duckdb-httpfs#561](https://github.com/duckdb/duckdb-httpfs/issues/561).
`CopyS3WideTextMemoryTripwireTest` turns red on a driver that no longer fails.

**Files are written in the table's order (#968).** On a table with sort columns the second scan of the stable result,
the one that writes, reads it ordered by the sort columns, each ascending with nulls first (the first scan stays in
arrival order); a string sort column is compared by Unicode code points, Iceberg's string order, whatever collation the
pipeline's SQL gave it (a `COLLATE NOCASE` column is still written upper case before lower case), and every file is stamped with the table's sort order id: the order and the stamp come from one value,
so a file never claims an order it was not written in. Each partition's files are in that order, and within one
partition consecutive files overlap on the first sort column at most at one boundary value. A sort column the result
does not supply (an optional column left out) is all nulls, so the order by the others is the table's. A legacy table
without sort columns is written as before: in arrival order, stamped unsorted (sort order id 0), with no ordering in
the scan. The sort spills into the delivery's existing scratch reservation (`max-delivery-bytes` ×
`staging-expansion-factor`) on the staging connection's own memory limit; a sort that does not fit fails the append
with `pipeline.staging.scratch_limit_exceeded`, the delivery ends `FAILED` in phase `publish` with that code, and
nothing is committed. When the rows are too
wide for one full-row sort in the staging memory limit (#1306), the scan first resolves the order over the sort keys and
the rows' physical ids, then reads the staged rows in bounded batches, within the same memory and scratch limits. Each
batch reads the staged result once, so such an append takes longer, under the node's usual timeout.

Measured on 2026-12-23 (#1317) at revision `aa4bc2c67` with DuckDB 2.0.1.0 and NVMe scratch under load and the
shipped limits of 1 GiB staging memory, 4 staging threads, a 10 GiB reservation per delivery, a 1 GiB landing-input
ceiling, and a 512 MiB single-thread writer. The statement, node and execution timeouts were 60 s, 300 s and 600 s.
The runs took place on a host with 96 online logical CPUs. The JVM reported 80 available processors and affinity
`0-95`. The verification slice capped CPU at 80 CPU equivalents and memory at 200 GiB.

The standing case published 4,096 rows of 100,000 bytes in 48.2 s through the execute response. The attached
observer spent 0.1 s reading Scan 1 payloads. Host CPU busy was 6%, I/O full pressure was 78%, and minimum available
host memory was 251 GiB.

**large-a.** The append SQL expanded the compact landing input to 400,000 rows of 8,000 bytes. Scan 1 counted
3,200,000,000 bytes of text and the batched scan ran. The deciding clock was the configured 300 s node timeout in
writeback. The interrupted scan exited 246.1 s after the fallback marker. The client saw the node failure 246.9 s
after the marker, after the writer and append port exited. The delivery ended `FAILED` in phase `publish` with its
snapshot and revision count unchanged. The observed interval was right-censored with 274,432 rows fed to the writer.
The append stopped during writer feed, before `COPY`. The observer measured 32.3 s for cursor reads and getters and
212.0 s for feeding the writer. Sampled live scratch peaked at 5.37 GiB. Host CPU busy was 7%, I/O full pressure was
75%, and minimum available host memory was 247 GiB.

**large-b.** The append SQL expanded the compact landing input to 400,000 rows of 8,000 bytes. Scan 1 counted
3,200,000,000 bytes of text and the batched scan ran. The deciding clock was the configured 300 s node timeout in
writeback. The interrupted scan exited 251.1 s after the fallback marker. The client saw the node failure 251.3 s
after the marker, after the writer and append port exited. The delivery ended `FAILED` in phase `publish` with its
snapshot and revision count unchanged. The observed interval was right-censored with 294,912 rows fed to the writer.
The append stopped during writer feed, before `COPY`. The observer measured 34.5 s for cursor reads and getters and
214.8 s for feeding the writer. Sampled live scratch peaked at 5.13 GiB. Host CPU busy was 7%, I/O full pressure was
74%, and minimum available host memory was 247 GiB.

Publication and completed timing for a batched append of at least 3 GB remain open on #1317.

A scan that still
exhausts the memory limit is reported as `lake.append.failed`, with `pipeline.staging.memory_limit_exceeded` in the delivery's failure code. A floating-point sort column (#971) is ordered
as Iceberg orders it: nulls first, then `-Infinity`, negative values, `-0.0` before `+0.0`, positive values,
`+Infinity` and `NaN` last. The engine ranks the two zeros as equal, so the scan adds a tie-breaker on the sign of zero;
no value is changed, and signed zeros and `NaN` are written bit for bit. Compaction orders its rewrite the same way.

Before committing, DP conditionally creates
`<table-location>/dp/recipes/<feed>/<delivery-id>/<operation-id>.json` with `If-None-Match: *`.
A precondition failure is `lake.append.recipe_exists`, a bug signal; DP neither overwrites nor retries that PUT.
The recipe contains the trusted manifest/fingerprint, actual pipeline body/hash and version or draft marker,
actual referenced template and child pipeline versions/hashes, resolved parameters, applied definition
version/body, operation id, worker, time and restore epoch. Raw execute inputs do not invent parameter-set pins;
the current execution request has no parameter-set provenance. The snapshot records the recipe key and SHA-256.

Parameters support optional **`redact_in_recipe: false` by default**. Opting in replaces that parameter's resolved
value, default/constraints and supplied child override with `<redacted>` in copied recipe content. Redaction
does not mutate the executed body or its recorded hash; omitted/false metadata preserves legacy canonical hashes.
`exact_replay_possible=false` and redacted paths identify recipes requiring
operator-supplied inputs. This is declared-input redaction, not a scrubber for secrets placed in SQL text,
descriptions or data. This parameter model has no separate secret logical type.

The recipe's replay flag is also false when a parallel sibling has not resolved its templates yet;
`unresolved_nodes` names those nodes. A recipe records only artifact hashes actually observed before publication,
and never guesses a future draft's contents. Such a recipe needs directed reprocessing. Once every node has
resolved, the flag can be true, provided no input was redacted. Recovery must still verify that every recorded
artifact hash remains available; a draft reference can change after execution.

Publication refreshes the table and checks permanent revision/attempt evidence before each bounded CAS retry.
One Iceberg transaction appends all files and sets `dp.delivery.key`, `dp.operation.id`, `dp.recipe` and
`dp.recipe.sha256`. A normal return stamps PUBLISHED. An in-memory CAS conflict may retry three times;
classified authority refusals fail, while an unconfirmed commit stays UNKNOWN. Classification uses exception
types and SQLSTATEs through the bounded cause chain, never localized messages. Periodic heartbeat preserves
only a live lease, capped by the admitted deadline; loss, deadline or cancellation stops further mutations.

**A catalog server that never answers (#878).** Publication's catalog session is bounded as §3 states: each read and
the commit end at B = `catalog.statement-timeout-seconds` + 5 s with `08006`, and opening the session ends with
`08001` within §3's envelope. Before the commit is entered — the session open, the table load, the first refresh —
the delivery ends `FAILED` in phase `publish`: this operation sent no commit, and its files stay for maintenance.
Once the commit is entered — its CAS, or a refresh before a later CAS retry — the delivery is `UNKNOWN` and settlement
(§8) decides it from the revision log; nothing is replayed. The ended client says nothing about the server: a server
that resumes before its own `statement_timeout` can still commit the statement the client gave up on, which is why the
outcome is unknown rather than failed (measured once: the interrupted commit left no revision row, its backend
cancelled by its `statement_timeout` when the server resumed). The bound changes no grace rule: commit completion was
never clock-bounded (design record §8a), so `orphan-grace-hours` keeps its argument.

## 8. Settlement and recovery

Permanent `lake_table_revisions` rows, joined with delivery attempts, are the commit evidence. Snapshot expiry
cannot erase it. A request settles only the delivery it waits on, through
`DeliverySettler.settleDelivery(deliveryId, deadline)`: after its own publication, and before retrying a delivery key
whose earlier attempt is unresolved; the sweep settles the rest of the table. A live lease stays unresolved. For a
dead PUBLISHING/UNKNOWN attempt, the settler first takes over the table lease, waiting out the fence transaction,
then reads the revision log in a **separate
statement**: evidence means PUBLISHED, absence means FAILED(publish). A lock timeout leaves it unresolved;
expiry alone never establishes failure. Conditional state and operation predicates protect newer attempts.

Normal execution cleanup marks unstarted RECEIVED attempts FAILED with listing, staging or validation phase.
After a crash, the sweep does so once the execution is terminal or gone. An unknown attempt is never treated
as safe to retry solely because its worker stopped. Recipes and data files remain for recovery/maintenance.

The `LakeSettlementScheduler` starts a tick 60 seconds after the previous one ends, in normal mode. A tick visits a
rotating page of up to 100 managed tables and, per table, one page of up to 50 unsettled deliveries after that
table's row cursor, under a ten-second work budget. The budget is minted from the database clock with a JVM
monotonic mirror: its work checks read the mirror and send no statement, while every lease and verdict still compares
against the database clock. It is checked before each of the protection step's two statements, the table page, each
table (before and after the table's mode read), the table's target and delivery page reads, each delivery and each statement group inside it,
the projection repair, and every statement group inside the P3 `applying` verification and the semantics repair. Once
the budget is spent nothing new starts: a verification or repair stopped this way reaches no verdict and stamps
nothing, releases any lease it took and leaves its row for a later tick.

**A tick ends at most 16 seconds after its budget**, with PostgreSQL answering and the default Redis timeouts:

| Part of the overrun | At most | Why |
|---|---|---|
| The unit in flight at the deadline | 6 s | A statement group's or lease acquire's five-second transaction. Spring rounds a transaction's remaining time up to whole seconds for each statement, so five seconds can run to almost six. Whichever timer ends a lease acquire's wait, its lock timeout or this one, the acquire answers busy with the row unchanged. |
| The statement that must follow it | 5 s | The release of a lease that unit holds, or a refused takeover's deadline comparison. A takeover that was refused holds no lease and releases nothing. |
| The `last_sweep_at` heartbeat | 5 s | One statement with its own five-second timeout. |

The tick's first mode read runs before the budget is minted, so a tick's whole wall clock is at most 31 seconds: 5, then
10, then 16. The protection step is two statements, the window alignment and the stamp, each with its own five-second
bound. The budget's clock starts before the statement that mints it, so that statement and the alignment can spend it
all; the budget is therefore checked again before the stamp, and a stamp in flight at the deadline is one five-second
statement, inside the first row of the table. A projection repair in flight at the deadline holds no lease: its transaction is followed by at most 1 s of local comparison against the live managed generation (bounded by one monotonic second on a single worker with immediate mandatory fallback if occupied), one invalidation publish, at most 2 s by `datapipelines.redis.command-timeout`'s default and 2 s more to reconnect, and the heartbeat, 16 s in all. Raising those Redis timeouts widens that one path.

The Iceberg metadata read leaves the tick's thread. Verification and repair read the table's `metadata_location` from
the catalog row with a five-second statement, open no catalog session, and read the metadata JSON on one dedicated
daemon thread, `dp-lake-metadata`, waiting at most what remains of the budget. So an object store that stops answering
adds nothing to the 16 seconds. A read that outlives the wait is abandoned and counted
(`lake.settle.metadata_read_stuck`). It holds no lease and no database connection, and it stops itself: the read
checks between every chunk the store returns, so an abandoned read ends at its next chunk. On a store that trickles
bytes it therefore ends within one gap between bytes; closing the stream then reads at most one more chunk, under the
same timeout, before the client aborts the connection. A read blocked on a store that has stopped answering sees the
stop only when the client gives up. Its conditional network-wait envelope is derived in
`SettlementObjectReadEnd.stalledReadEndByMillis`, in milliseconds starting at the first GetObject request.
The stalled-store model assumes prompt request writes and TLS setup, no throttles or redirects, and each request
either times out waiting for headers or returns complete headers promptly followed by a stalled body. Headers and
bodies do not trickle or make intermittent progress in this model. From the effective catalog properties and
Iceberg's configured SDK retry policy, each request allows six attempts at 2 000 ms connect plus 10 000 ms socket,
and five full-jitter backoff caps of 100 + 200 + 400 + 800 + 1 600 ms (100 ms base, 20 000 ms ceiling):
75 100 ms per request. Each answered stream adds three socket timeouts — body read, close's abort probe, and close.
Iceberg 1.12.0 permits three body-read retries, each closing the old stream and reopening with another request.
Conservatively counting four requests and four stream tails gives
4 × (75 100 + 3 × 10 000): **at most 420 400 ms — about 420 seconds — after its first request in this model**.
This is model arithmetic, not an observed stalled-store runtime upper bound. The earlier ~62 s measurement
characterized one unanswered request with real jitter; it did not prove a maximum.
DNS resolution, credential-chain fetches, blocked request writes, TLS setup, JVM scheduling and local processing
have no total bound here; the number is conditional on those phases completing promptly and is no arbitrary
network or end-to-end guarantee. Throttled responses use a separate backoff; trickling headers are outside this
model, and a body returning chunks follows the ordinary abandonment stop above. The SDK API-call and attempt
timeouts are unset, so no enclosing total timer covers these phases. The pinned private Iceberg reopen policy,
SDK version, configured retry/backoff policy, abort probes and close counts are guarded by
`SettlementObjectReadEndCompatTest`. Neither the 16 s scheduler overrun nor the 31 s whole-tick bound includes
this off-thread work. The file is read whole and capped at 64 MiB of JSON after decompression; a larger one fails the read,
so every tick defers that table as failed (`lake.settle.deferred`, cause `MetadataFileTooLarge`) until its metadata
file is back under the cap. The cap is this read's alone: the catalog's own table loads are not capped. While an
abandoned read runs, every table's verification and repair are deferred on every tick without sending a read: the one
thread is the cap, so one stuck read delays verification for the whole lake, while deliveries keep settling. Its result
is discarded; once it has ended (`lake.settle.metadata_read_ended`, `cause=abandoned`) the next tick reads the file
again from its first byte.

A tick cannot promise more than this. Against a stalled PostgreSQL every statement it started runs to its timeout;
a connection checkout is bounded by the metadata pool's `connection-timeout` (10 s since #837). Against a server that
accepts and never answers, a timeout's cancel does not end the blocked read: the cancel is a second connection that
server never reads. So every statement the runtime's template sends also carries a socket bound, like the other four
jobs' on this thread (#837, #858): before each statement the template sets its connection's network timeout to the
statement's 5 s plus 5 s. Against that server the statement ends with SQLState `08006` at the later of those 10 s and
its 5 s plus the driver's cancel wait (pgjdbc's `cancelSignalTimeout`, 10 s by default): **15 s after it began**,
observed on the real tick (`LakeSettlementMetadataBoundsE2eTest`), which then logs `lake.settle.sweep_deferred`. Inside
one of the runtime's five-second transactions the connection keeps that bound until it goes back to the pool, which
restores its own value, so the transaction's later statements, its joined audit row and its commit or rollback read
under it too. The limit assumes two things: that the driver honours the network timeout (one that refuses it fails the
statement rather than running it unbounded), and the driver's default cancel wait (a longer `cancelSignalTimeout`
moves the 15 s with it). The 16 and 31 seconds above hold with PostgreSQL answering; against a server that has
stopped, these per-statement and checkout bounds are what holds. A healthy tick still reads the store once per table
for the semantics repair's version check.

The row cursor passes over live, busy and failing deliveries and wraps when a page comes back short, so deliveries
behind them are reached on a later tick. Cursors are held in memory; after a restart each table starts again at its
first unsettled delivery. Large backlogs drain across ticks at up to 50 deliveries per table per tick: when every page
fits the budget, a table's N unsettled deliveries are all visited within ⌈N/50⌉ + 1 of its turns, and a pass over
more than 100 tables takes several ticks. The sweep settles deliveries, verifies P3 `applying` rows, repairs semantics
under a table lease only when their applied definition differs, and records `lake_control.last_sweep_at`. Restoring
and replaying modes keep the sweep silent.

The protection window is `datapipelines.lake.retention.protection-days`. In normal mode the sweep first makes
`lake_control.protection_interval` equal to it, writing only when the two differ and then logging
`lake.settle.protection_window_aligned`. It then finalizes protection only for committed, visible supersessions, using
the observation statement's `now()` plus the configured `retention.protection-days`; NULL remains protected until
observed. The column mirrors the setting for whoever reads the catalog; no deadline is computed from it, so an instance
stamps with its own setting even when another instance aligned the row in between (every instance must carry the same
value). A deadline already stamped is never changed, so lowering the setting affects only revisions finalized
afterwards.
Registry repair uses P3's monotone revision-sequence upsert. A changed row bumps `datasources.updated_at` in
the same transaction; after commit, the local callback compares any live managed generation against a fresh read-only
`REPEATABLE READ` metadata snapshot (1 s total caller wait on a dedicated worker with immediate mandatory fallback) and
suppresses redundant rotation on a positive match while advancing that generation's recorded row version to the verified
`updated_at`. Peer invalidation is always published with `cause=projection_repair` so peers run the same comparison and
retire mandatorily on any mismatch, timeout, saturation or read failure. A no-op repair rebuilds and publishes nothing.
The authoritative catalog remains the source for managed reads; the registry is its display projection.

## 9. Reads

A managed table is read through the **managed lake datasource**, the one `LAKE` datasource DP creates from
configuration when the lake is enabled ([Datasources §8C.10](datasources.md#8c10-the-managed-lake-datasource), #818,
dp-lake P5). A query names a table `<lake>.<namespace>.<table>`, for example `warehouse.sales.orders` when
`datapipelines.lake.name` is `warehouse`.

**What a reader sees.** Each server reads through a generation: one DuckDB instance whose views were built from the
Iceberg catalog rows at one instant. A query reads the snapshot its table's catalog row named at that instant. A table's
state is read at that instant too: a table archived or restored afterwards keeps its old row below until the
generation is replaced.

| Table state | What a query sees |
|---|---|
| `active` | Its view |
| `deprecated` | Its view; the deprecation notice appears in the table listing's remarks |
| `archived`, `purged`, no catalog row, no lifecycle row, or the lake disabled | No view. A node that names it is refused before it runs with `lake.table.unavailable` (409, `details.table` and `details.reason`) |

**When it sees new data.** After a committed projection repair, the write path runs a bounded (1 s) comparison of any
live managed generation against a fresh consistent metadata snapshot and always publishes peer invalidation with
`cause=projection_repair` so peers perform the same check. When a live generation was already built from the current
datasource configuration, credentials, external registrations, authoritative catalog snapshot, lifecycle and lake-enabled
state, redundant rotation is suppressed and that generation's recorded row version advances to the verified
`datasources.updated_at`; any mismatch, unavailable baseline, timeout, saturation or read failure retires mandatorily
even at `reads.max-retired-generations`. Each server also compares its generation with the authoritative catalog on the
configured fixed-delay freshness tick (60 s by default). Every actual `LAKE` generation retirement logs
`lake.generation_retired` with its initiating trigger ([Observability §3.4C](observability.md#34c-the-lake-instance-events-152)).
The next query after retirement builds a new generation; queries already running retain their original snapshot and its
reader pins. If post-publication repair is deferred, the freshness tick still detects the changed catalog pointer
independently of the projection.

**The bound.** The pool reaper retires generations older than `reads.max-generation-age-seconds`,
including generations with no later borrower. It runs on `dp-reaper`, every 5 s, and issues no statement.
The reaper delay is 7 s (cadence plus twice its 1 s pass bound); closes run on `dp-pool-close` threads.
Boot checks the staleness rule: age + 2 × reaper delay + managed retire ceiling + freshness tick must fit
`retention.protection-days × 86400 / 24`. The managed retire ceiling is the one a retired managed generation is held to
(`datapipelines.datasources.managed-retire-ceiling-seconds`, else `node-query-timeout-max-seconds` + 30; #824), not the
general pool ceiling. With shipped values: 900 + 14 + 930 + 60 = 1904 ≤ 25 200 s.
This bounds the age handed to new queries. Reader termination is not a safety premise: DuckDB's
HTTP settings bound a silent store and one that throttles without trickling (the egress proxy, below), but cannot
bound a trickling response (duckdb-httpfs#519).

**The egress proxy (#845).** When `reads.egress-proxy` is set, every object-store request of the managed datasource
leaves through that proxy (DuckDB's `http_proxy`, set before the generation's lockdown, which then refuses any change).
`deploy/compose.yml` and the Helm chart ship one ON: Envoy, pinned by digest, which resets every stream at
`reads.egress-max-age-seconds` whatever its activity and retires every keep-alive connection at the same age.
A managed read's object-store connection lives at most `egress-max-age-seconds`; a trickling store's connection is
cut there, and the reader ends by the end-by bound below. This
is a hygiene bound, not a safety premise: reader leases are the safety premise. A healthy keep-alive connection older
than the max-age is also cut, and the next request retries on a fresh one (`http_retries`); measured 2026-11-07 with DuckDB 1.5.5,
a query's proxy connections close when the query ends, so within the max-age floor below a healthy query does not meet
one. The bound is per connection, not per query. httpfs retries a cut transfer too, so a store that trickles on EVERY
attempt ends a reader, counted from its first GET, by **end-by = (`http_retries` + 1) × max-age + slack**, where
`http_retries` is the value the LAKE adapter SETs and slack is one per-cut allowance per attempt (the proxy's reset was
measured landing 1.0 s after the max-age; the allowance adds 1 s for the fresh connection's setup) plus the sleeps
between retries. The formula lives in one place, `LakeHttpBounds.egressReaderEndByMillis`, whose test pins the shipped figure, and the
boot line `event=lake.egress_proxy_verified` prints it as `reader_end_by_ms` (measured at a 20 s max-age: three cut
attempts, the reader ended at 63.1 s; without the cap it was still reading at 80 s). It counts cut transfers only. From
DuckDB 2.0 a request answered with 429 or 503 gets five retries more than `http_retries`: eight attempts at the shipped
two (measured 2026-12-21 on driver 2.0.1.0 for both statuses, against three for a 500; all retries of a request use one
counter). `LakeHttpBounds.throttledRequestMillis` models one such request, each attempt taking at most one connect, one
write and one read timeout: at most 308.5 s, of which 68.5 s are sleeps, or 380 s when the store sends a `Retry-After`,
which can raise each of the seven sleeps to the engine's 20 s cap. With `http_retries` at 0 there is no retry at all.
Both figures are below the 2,886.5 s end-by bound at the shipped 960 s max-age, but that bound does not cover a
throttling store: an answer that arrives slowly and completes with 429 or 503 before the proxy cuts it is retried up to
seven times, and the requests of one query add up (their retries share one quota per host: 500 tokens, 5 for each such
retry, given back when the request succeeds). A live reader's lease protects its snapshot in every case. The
max-age must be at least `datapipelines.executor.node-query-timeout-max-seconds` + 30 (startup refuses less), so a
healthy response is never cut before its own query's timeout would have ended it. Boot refuses with
`lake.boot.egress_proxy` when the proxy does not answer, declares a different max-age at `GET /dp-egress`, or cannot
reach the store. For a plain-`http://` store endpoint, the proxy sees the signed S3 requests in clear; for `https://`
it sees only `CONNECT host:443`. It holds no credential. The proxy is a temporary accommodation until
[duckdb-httpfs#519](https://github.com/duckdb/duckdb-httpfs/issues/519) lands; deployment:
[Deployment §4.3](deployment.md#43-network-egress).

**Reader pins.** Before serving, a managed generation acquires one reader lease per available table,
pinning the exact catalog metadata location its view reads. A failed pin refuses the build with
`lake.unavailable`. Its UUID identifies the operation. A dedicated daemon thread, `dp-reader-lease`,
heartbeats the instance's rows in one statement every 5 s while any physical handle remains, including
handles retiring, closing or blocked in `close()`. Pins are released only after physical closure is
confirmed. Graceful shutdown keeps the scheduler, scheduled-task registrar and metadata pool alive until every physical
handle is confirmed closed, then releases its rows. A stuck native reader can therefore hold graceful shutdown;
a killed process instead leaves rows that lapse at TTL.
A dead process's rows lapse at TTL; expired or deadlined rows cannot renew. The deadline is
the build instant plus the full protection window. A reader older than one twenty-fourth of that window
logs `lake.reader_lease_overlong`; it stays pinned until its deadline or confirmed close.

The TTL is derived from the metadata pool's actual acquisition timeout and the 5 s statement timeout:
`previous statement tail + 2 × (cadence + acquire wait + statement timeout)`, 85 s for the shipped 30 s acquisition timeout.
This covers a failed round followed by the next successful round under fixed-delay scheduling.
New admission also checks the monotonic age of the last confirmed heartbeat, so a delayed keeper cannot admit a read after protection lapses.
A short heartbeat or a failed round retires the generation, logs `lake.reader_lease_lost` and counts it;
existing readers can continue. A round exceeding its cadence logs `lake.reader_lease_round_slow`.

P6 must treat every live pinned metadata revision as protected regardless of `protected_until`.
`ReaderPins.pinnedLocations` supplies its pins; `SnapshotExpiryFloor.compute` returns both the expiry
floor (the minimum of now minus the window and every protected revision's current snapshot timestamp)
and the protected revisions for the orphan walker. The remover itself belongs to P6.

**Residual.** If an instance stays alive but cannot heartbeat for a full TTL, its pins lapse while
its readers may still be reading. Expiry may then remove a snapshot such a reader holds and the reader
fails with a missing-file error, never a wrong result: a planned scan names files, and a missing file
is an error. The same loss applies when the full protection-window deadline is reached.

**The operator knobs** ([Configuration §3.36](configuration.md#336-managed-lake-dp-lake-785)):

| Key (`datapipelines.lake.`) | Default | Effect |
|---|---|---|
| `reads.max-generation-age-seconds` | `900` | The age bound. Lower means fresher reads and more rebuilds |
| `reads.freshness-tick-seconds` | `60` | How often each server compares its generation with the catalog. Must be below the age bound |
| `reads.memory-limit` | `512MB` | The memory each managed instance may use. It cannot spill to disk, so a query that needs more fails |
| `storage.reader-access-key` / `reader-secret-key` | (empty) | A read-only key pair for the reads; without it the writer pair is used. Read-only is the operator's contract: DP cannot verify the pair's permissions |
| `name` | `lake` | The managed datasource's name and the first part of every table name. A datasource already holding the name refuses the boot (`lake.boot.datasource_name_taken`) |
| `reads.egress-proxy` | (empty) | The `host:port` every managed object-store request leaves through. Compose and the Helm chart set their own proxy. Empty = direct, uncapped |
| `reads.egress-max-age-seconds` | `960` | The age at which the proxy cuts a connection. At least the node query timeout maximum + 30; the proxy must declare the same value or the boot is refused |

---

## 10. Removal and cleanup

The remover (#958, dp-lake P6; `modules/lake`'s `maintenance/remove` package) is the only code that deletes an object
of the managed lake (design record §8b "One remover, one policy"). Iceberg never deletes: the catalog's FileIO refuses
every request (§7) and hands the key on as a hint. All S3 deletes are in one file, `LakeObjectDeleter.kt`, and
`LakeDeletionArchitectureTest` fails when `deleteObject`, `deleteObjects`, `DeleteObjectRequest` or
`DeleteObjectsRequest` appears in any other main source. Its production callers are the two maintenance parts below,
`cleanup` and `purge_deletion` (#962, `maintenance/cleanup`): each holds the table lease, calls the remover and records
its result on the run row ([§11 Maintenance runs](#11-maintenance-runs)).

**Two passes.** `removeOrphans` reclaims files of a live table that nothing protected reaches; `purge` empties a table
whose status is `purged`. Each takes the table id (resolved from `lake_tables_managed` to its location
`<storage root>/<namespace>/<table id>`, never a path from a request), the caller's held table lease and the run id.
The remover takes no lease of its own.

**The order inside a pass is fixed:**

1. Refuse unless `lake_control.mode` is `normal` and the caller's lease answers a heartbeat.
2. The clock-skew probe (below).
3. A fresh reachability read, inside the pass, on its own statements; nothing read before the call is reused.
4. The listing of every key under the table's location.
5. The candidates.
6. Delete batches of at most 1000 keys, each after a lease check and a mode check. A no stops the pass, deleting
   nothing more.
7. The pass's own marker, last.

**Reachable** (record §9). The protected revisions are the current pointer, every revision whose `protected_until` is
null or ahead of the catalog's `now()`, and every reader-pinned revision (§9 reader leases). From each revision's
metadata file the walker reaches:

- the file itself;
- the direct entries of its metadata log, one level only;
- for every snapshot: its manifest list, its manifests, and every live (`ADDED`/`EXISTING`) data and delete file;
- the statistics and partition-statistics files.

A metadata file or manifest it cannot read fails the pass, and nothing is deleted.

**A candidate** is a listed key under the location that is:

- not reached;
- older than the orphan grace (`retention.orphan-grace-hours`), its age being the catalog's clock minus the listing's
  `LastModified`;
- not under `dp/`.

Keys Iceberg handed the refusing FileIO are hints only. The same tests decide them, and a hint that fails one is counted
as deferred with its reason (`reached`, `young`, `under_dp`, `outside_location`, `not_listed`). A key outside the
location is never deleted.

**The `dp/` rule.** Nothing under `dp/recipes/` is ever deleted, by either pass, at any age. The only other `dp/` keys
deleted are clock markers, each by exact key:

- *The pass's own marker* `dp/clock/<run id>` is deleted at the end (and on a skew refusal), whatever its age, but only
  after a lease check and a mode check both answer yes. Otherwise it is left, and the result says why.
- *Another run's marker* is deleted only when it is older than grace AND its run is terminal (the `RunStates` port: an
  unknown run keeps it).

Any other `dp/` key is never deleted. It is logged once per pass (`lake.removal.unexpected_dp_key`) and keeps a purge at
*more to do*.

**The clock-skew probe.** The probe works in four steps:

1. Read the catalog clock (`clock_timestamp()`, the one function the remover reads time from).
2. PUT the marker.
3. Read the clock again.
4. Read the marker's `LastModified`.

The skew interval is [`LastModified − after`, `LastModified + 1 s − before`]. The pass runs only when both ends lie
within ±3600 s; otherwise it is refused with `lake.maintenance.clock_skew` ([Pipeline Contract
§13.25](pipeline-contract.md#1325-managed-lake)), nothing listed, and its one delete is its own marker under the rule
above.

**Purge** keeps every protection: a revision still protected or reader-pinned keeps its files. It answers *finished*
when every listed key, the pass's own marker included, was confirmed deleted or is a recipe. Otherwise it answers
*more to do*, with the keys left counted by reason: `young`, `reached`, `marker_run_live`, `marker_run_unknown`,
`other_dp_key`, `delete_failed`, `outcome_unknown`, `not_attempted`. Purge never stamps the table.

**What counts as deleted.** Only a key the store's response names in `deleted()`:

- a key in `errors()`, or named in neither collection, is `delete_failed`, and later batches still run;
- a call that throws or whose answer is lost leaves its whole batch `outcome_unknown` and the keys not yet sent
  `not_attempted`, and the pass stops (`stopped: delete_failed`);
- an unconfirmed marker delete leaves the marker.

Nothing throws out of a pass for a delete failure. A later pass lists again and finishes the work.

**The result** (the storage figures' input, 964):

- the counts;
- the stop reason and the marker's fate;
- the purge answer;
- the **inventory**: the listing (key, size, `LastModified`) minus the confirmed deletes;
- the **visits**: one per (key, revision, snapshot) the walker reached, with the kind it was reached as (`metadata`,
  `manifest_list`, `manifest`, `data`, `delete`, `statistics`, `partition_statistics`) and the snapshot id (none for a
  metadata file).

A refused pass returns neither. The events are [Observability §3.4T](observability.md#34t-the-lake-removers-events-958).

### What a cleanup does, in order

The `cleanup` part runs for a table whose status is `active`, `deprecated` or `archived`, when the planner finds it due
(never cleaned, or the last cleanup that ended `done` or `nothing_to_do` in a `finished` run is older than the profile's
`maintenance.cleanup_interval_hours`; the part checks this again after admission). It declares no scratch. It takes the
table lease once and holds it to the end; a concurrent staged append meanwhile polls for the table lease until the
earliest of its original admitted deadline (`admission.job-timeout`), remaining node or execution wall-clock time, or
explicit caller cancellation, with no FIFO guarantee (#1021).

1. Refuse unless `lake_control.mode` is `normal` (a restore can begin between admission and the part): nothing written.
2. Load the table fresh from the catalog.
3. **Keeps first.** The profile's keep plan ([§11 Profiles](#11-profiles), *Keep rules*) is applied: one commit when the
   plan creates, re-ages or removes a `dp-keep-` tag, none when it only reports periods. A kept snapshot is therefore
   tagged before the expiry below could reach it.
4. **Expiry.** The floor is the earlier of `now() − retention.protection-days` (the DEPLOYMENT's window, never a profile
   value) and the commit time of the oldest protected revision's snapshot (protected: `protected_until` null or ahead,
   or the revision pinned by a reader, §9). Snapshots older than the floor that no kept ref points at are expired in one
   commit; Iceberg's file deletes are refused and handed to the remover as hints. No snapshot older than the floor, no
   commit.
5. Read the catalog's clock (the listing time), then the remover's orphan pass with those hints.
6. The cleanup observer (one call, only when the pass listed the table; an observer failure is logged and recorded as
   `observer: failed`, and never changes the cleanup).
7. Release the lease.

A table that was never published (no snapshot) does steps 1, 5, 6 and 7, and its floor is recorded as
`not_applicable`. A tag or expiry commit made before a later step stops stays committed; the next cleanup starts
from a fresh read.

**How a cleanup ends.** Only the first row counts as a finished cleanup and resets the interval; after every other row
the next plan finds the cleanup due again.

| What happened | The part | The run |
|---|---|---|
| The remover's pass completed (keys left young, reached, protected or under `dp/` are normal) | `done` when a tag commit, an expiry commit or a deletion happened, else `nothing_to_do` | goes on |
| The table lease was refused at the acquire | `busy`; later parts not attempted | `finished` |
| The run's deadline had passed, or the remover stopped `lease_lost` | `deadline`; later parts not attempted | `finished` |
| The remover refused for clock skew | throws `lake.maintenance.clock_skew` | `failed` |
| The mode is not `normal` (the part's own check, the remover's refusal, or a stop between batches) | throws `lake.maintenance.cleanup_incomplete`, `details.reason` = `mode` | `failed` |
| A key's delete failed, a batch's outcome is unknown, or the pass's own marker could not be removed | throws `lake.maintenance.cleanup_incomplete`, `details.reason` = `delete_failed` | `failed` |
| Anything else thrown (the load, a commit) | propagates as it is | `failed` |

A failed run records no figures, so before it throws the part logs them, counts only, in `lake.cleanup.stopped`
([Observability §3.4W](observability.md#34w-lake-cleanup-events-962)). The part's figures on the run row
(`parts_json`, [Metadata DB §4.55](metadata-db.md#455-lake_maintenance_runs), scalars only): `tags_created`,
`tags_changed`, `tags_removed`, `not_kept_<reason>` per reason, `snapshots_expired`, `floor` (absent before the expiry
step), `listed`, `deleted`, `left_<reason>` per reason the remover left a key for, `hints_deferred_<reason>`,
`observer` (`ok` | `failed` | `not_called`), `purge` (a purge deletion's answer), `purge_stamped`; a reason that did not
occur has no key. The run's sums: files and bytes deleted, and deferred deletions (the keys left that a later pass may
still delete: young, a marker whose run is live or unknown, a failed or unknown delete, a batch not attempted). The
pass's own clock marker is not counted as deleted.

### What is never deleted

- Anything a protected revision reaches: the current pointer, every revision whose `protected_until` is null or ahead,
  every reader-pinned revision (§9), whatever the table's profile says.
- A snapshot a live keep tag holds, until the keep ends.
- Any key younger than `retention.orphan-grace-hours`, and any key outside the table's location.
- Every recipe under `dp/recipes/`, by either pass, at any age; any `dp/` key that is not a clock marker.
- No further candidate is deleted when removal cannot establish safety: outside `normal` mode, with the lease not
  answering, with the clocks disagreeing, or with an unreadable metadata file or manifest. The pass's own clock marker
  follows its separate rule above. Keep-tag and expiry commits made before a later removal check fails remain committed.

### Purge deletion, and when it is finished

The `purge_deletion` part is the only part a `purged` table runs; it declares no scratch and does not consult keep tags
(a purge ends the table's keeps). It checks again, itself, under the table lease: the status is `purged`,
`purge_deleted_at` is null, and the final revision (the newest dropped revision of this table id) has a
`protected_until` that is set and has passed by more than `retention.orphan-grace-hours`. Then the remover's purge pass.

- *Finished* (every listed key deleted or a recipe): `purge_deleted_at` is stamped in the same pass, and the planner
  never enqueues the table again.
- *More to do*: no stamp; the keys left are the run's deferred deletions, and the next plan enqueues the table again.
- Both are `done`, or `nothing_to_do` when no key was deleted. Every other ending is the cleanup's table above, and
  never stamps.

### The storage breakdown

Every cleanup whose remover pass listed the table (a complete pass, or one stopped after its listing) measures the
table's **storage breakdown**: the cleanup's own listing, as it stands after its expiry and removals, and its own walk,
sorted into six rows. It is stored unless the table already has one listed at the same time or later. No second listing
and no second walk; nothing is read from the store for it. Every listed object falls in exactly one row, the first that
fits, in this order, so the rows add up to the listing's total by construction:

| Row (`lake_storage_inventory.row_name`) | What falls in it |
|---|---|
| DP's own records (`dp_records`) | every object under the table's `dp/`: the recipes, which are never deleted, and the remover's clock markers |
| table metadata (`table_metadata`) | metadata files, manifest lists, manifests and statistics files reachable from a protected revision, the current one included |
| current (`current`) | data and delete files the current snapshot names |
| held by history (`history`) | data and delete files, not current, that a history snapshot reaches |
| held by keep rules (`keep_held`) | data and delete files that only keep-held snapshots reach |
| not referenced (`not_referenced`) | every other object: files awaiting removal after the grace, and files a run in flight has written and not yet committed (a listing cannot tell the two apart, so the row is named for what is known) |

**Held by keep rules.** A snapshot is *keep-held* when the current metadata lists it, it is older than the floor this
cleanup's expiry used, and a `dp-keep-` or `dp-hold-` tag points at it: without the tag this cleanup would have
expired it. Every other snapshot the walk reaches a file through is a *history* snapshot, including a tagged one the
window still covers; an earlier protected revision listing a keep-held snapshot does not make it history. So "held by
keep rules" is what the table would stop holding, once the protection window has passed, if every keep on it ended
now: a file a keep-held snapshot shares with a history or the current snapshot is counted there, and moves to this row
only when the keep is the last thing holding it. A table never published has no snapshot and no floor: its three
snapshot rows are zero, and its committed metadata is still table metadata.

**As old as the last cleanup.** The six rows carry one time, the catalog's clock at the cleanup's listing, and the run
that measured them; the total is "in the bucket at" that time, never the bucket now. The planner's current size
([§11 Maintenance runs](#11-maintenance-runs)) is fresher and can differ: two sources, two times, never summed. A
cleanup replaces the table's six rows in one transaction ([Metadata DB §4.60](metadata-db.md#460-lake_storage_inventory)),
and only when its listing is strictly newer than the stored one: a cleanup that reaches the write after a later cleanup
has stored its breakdown changes nothing, and of two with the same time, to the microsecond, the first stored stays, with
its run. A write skipped this way is not a failure (`observer: ok`). Writers of one table take turns, the first
breakdown included. A refused cleanup and a purge deletion leave the rows as they were, so a purged table keeps its last
breakdown. A table with no stored breakdown is "not measured yet", never zero. If the rows ever fail to add up to the
listing, nothing is stored, the previous rows stay, `lake.inventory.totals_mismatch` logs the two totals
([Observability §3.4X](observability.md#34x-lake-storage-breakdown-events-964)) and the cleanup records
`observer: failed`; the cleanup itself is unchanged. The breakdown is figures only: nothing that decides a deletion
reads it.

## 11. Profiles

A **profile** is a named set of maintenance and write values (design record §11a call 35; [Metadata DB
§4.56](metadata-db.md#456-lake_profiles)). Every managed table names exactly one (`lake_tables_managed.profile_id`,
NOT NULL); every maintenance run and every append of the table reads its tuning from that profile and from nowhere
else, so there is one place to read why a table behaves as it does. Profiles are per environment and never promoted.

**The built-ins.** The migration creates `production` (the default) and `development` (the same values, window
`00:00-00:00`, the whole day). A new table takes the default profile in its own `INSERT`; a new definition version
of a table leaves its profile unchanged. With the lake enabled, the first start copies
`datapipelines.lake.maintenance.window` and `.max-bytes-rewritten-per-run` into `production` once, in one statement
guarded by `seed_pending` (`lake.profile.seeded`); an edited profile is never overwritten, and nothing reads those two
keys afterwards ([Configuration §3.36](configuration.md#336-managed-lake-dp-lake-785)). The boot refuses a cap under
128 MiB, so the seeded profile passes its own rule.

**The keys** (the list is closed; every key is required; byte sizes are whole bytes):

| Key | Built-in | Rule at save |
|---|---|---|
| `maintenance.window` | `02:00-05:00` (`development`: `00:00-00:00`) | `HH:MM-HH:MM` in UTC; start = end is the whole day |
| `maintenance.max_bytes_rewritten_per_run` | 50 GiB | at least twice `maintenance.target_file_bytes` |
| `maintenance.target_file_bytes` | 64 MiB | 16 MiB – 512 MiB |
| `maintenance.compact_min_small_files` | 5 | at least 2 |
| `maintenance.compact_small_file_ratio` | 0.75 | above 0, below 1 |
| `maintenance.rewrite_manifests_min_count` | 100 | at least 2 |
| `maintenance.cleanup_interval_hours` | 24 | at least 1 |
| `write.row_group_bytes` | 1 MiB | at least 64 KiB, at most the target file size (both writers apply the effective setting below) |
| `retention.keep` | `[]` | a list of `{period, keep_for: {n, unit}}`, below |
| `retention.keep_time_zone` | `UTC` | an IANA zone the JVM resolves |
| `reporting.lateness_sample` | 20 | 2 – 200 |
| `reporting.lateness_overdue_factor` | 2 | above 1, at most 100 |
| `reporting.lateness_min_deliveries` | 5 | 2 – the sample |

The two fractional rules hold for the number as the profile keeps it (a double) as well as for the number written: a
value nearer to a bound than a double can tell apart from it (`0.99999999999999999` for the ratio, `1e-400`, or
`1.00000000000000001` for the factor) is the bound itself once kept, and is refused `out_of_range`.

`retention.keep`: `period` is one of `day`, `week`, `month`, `quarter`, `year`, at most one rule per period; `unit` is
`days`, `months` or `years`, with `n` a whole number in 1–146,100, 1–4,800 or 1–400. Two limits, decided the same on
any save date and in any zone: `keep_for` is at least one period long (in days at least the period's longest length,
1/7/31/92/366; in months at least 1, or 3 for a quarter, 12 for a year; in years at least 1), and a rule keeps at most
400 live keeps (`keep_for` in months ÷ the period's months, for a month, quarter or year rule counted in months or
years; otherwise the longest `keep_for` in days over a 400-year Gregorian cycle ÷ the period's shortest length,
1/7/28/90/365; both rounded up).

A refusal is `lake.profile.invalid` with `details.path` (the key) and `details.reason` (`unknown_key`, `required`,
`type`, `whole_number`, `out_of_range`, `grammar`, `time_zone`, `below_twice_target`, `above_target`, `above_sample`,
`duplicate_period`, …), before anything is written; a profile that does not exist is `lake.profile.not_found`.

**Not in a profile** (record call 35): `retention.protection_days` and `retention.orphan_grace_hours` are one value per
deployment (configuration) and are refused as unknown keys; the admission values, the codec (zstd), commit attempts
and timeouts stay where they are.

**Changes.** `LakeProfiles` creates, edits, moves the default mark and assigns a table; each change is one transaction
with its audit row (`lake.profile.created`, `lake.profile.updated`, `lake.profile.assigned`; [Enums
§15](enums.md#15-authauditevent--auth-audit-log-events)), takes effect at the next read and rewrites nothing (no Iceberg commit, no revision). A
change that changes nothing writes nothing. No route, tool or screen reaches it yet (P8 adds them with their roles).

**Pauses** stay on the table: `policy_json` holds only `pause.compaction_until` and `pause.cleanup_until` (record call
38), each an instant at most 7 days after the catalog's `now()`, or absent. `LakeTablePauses` sets or clears one key at
a time with a `lake.table.pause_changed` audit row; a set beyond 7 days is refused `lake.profile.invalid` with the key's
path, and a `purged` table takes no pause (clearing is always allowed).

**The append writer** reads the table's profile at the start of each append (`LakeProfiles.forTable`). An edit or
reassignment applies at the next append, with no restart. It rolls files at `maintenance.target_file_bytes` and passes
the smallest of `write.row_group_bytes`, the file target and 8 MiB as DuckDB's row-group byte setting. A saved group
target of 512 MiB with a 512 MiB file target therefore gives an 8 MiB row-group setting.

**Compaction's writer** (#1264) uses the same DuckDB `COPY` settings with the table profile it reads for the run. Both writers
also use DuckDB's native 122,880-row target, so narrow groups may fill by row count first. Encoding and batch
boundaries can produce footer sizes above the byte setting. The setting applies to new output only. Legacy input files
keep their original row groups until rewritten, and compaction must read those groups within its memory and scratch
budget.

On 2026-12-23, one workstation trial used 300,000 rows across two columns with 8,192-byte text values, 1 GiB of DuckDB
memory, four threads and managed scratch factor 7. Unsorted reads reached EOF with row groups up to 537,659,597 B of
uncompressed footer size. Ordered reads hit the DuckDB memory limit in all six bands, starting with the band whose
largest group was 1,050,218 B. Managed compaction in those bands exhausted scratch after receiving its grant and left
the published state unchanged. A separate positive control verified a replacement with a 16,801,936 B input group. These
results apply to the tested fixtures and workstation.

**Lateness** (record §11b call 46; `co.datapipelines.lake.reporting`, #961) is judged per feed from the delivery
ledger ([§6](#6-deliveries)) with the table's three `reporting.*` values, when asked; nothing is stored and nothing is
scheduled. A feed's **usual interval** is the median gap between the `published_at` of its last
`reporting.lateness_sample` deliveries whose state is `PUBLISHED` (an even number of gaps takes the mean of the two
middle ones), and the feed is **late** when the time since its last such delivery exceeds
`reporting.lateness_overdue_factor` times that interval; exactly that much is on time. The answer is **not enough
deliveries to say**, never late and never on time, when fewer than `reporting.lateness_min_deliveries` published
deliveries are in the sample or the median gap is zero (gaps 0, 0, 0, 10 min already give zero). Each feed is judged
on its own, so two rhythms on one table do not make each other late. A `FAILED`, `UNKNOWN` or unpublished delivery
adds no interval and is never the "last delivery"; a feed with only such deliveries is still listed, as not enough
deliveries to say. A
`deprecated`, `archived` or `purged` table is never flagged: every feed is **not judged**. `LakeFeedLateness.forTable`
reads the profile through `LakeProfiles.forTable` and then the ledger in one statement whose `now()` is the
catalog's clock and the answer's computed-at time. That statement finds the feeds with one probe per feed of the
unique key `uq_lake_deliveries_key` and takes each feed's sample with one scan of `idx_lake_deliveries_published` that
stops at `reporting.lateness_sample` entries, never a scan of the table's whole ledger; the work behind that shape also
depends on the indexes' depth, on visibility and on dead entries
([Metadata DB §4.53](metadata-db.md#453-lake_deliveries)). A reassignment or an edit applies at the next read. No
route, tool or screen calls it yet (P8 shows it, and decides how a feed stopped on purpose is cleared). Nobody types
an expected schedule.

**Keep rules** (`retention.keep`, record §11b call 42; #960). A rule keeps *the table as it stood at the end of
every* day, week, month, quarter or year, for its `keep_for`, as an Iceberg TAG on that snapshot; Iceberg's own
snapshot expiry then keeps the snapshot and its files until the tag's maximum age runs out, and removes the tag at the
first expiry after that. Nobody names, creates or deletes a keep.

- *The names* are computed from the period and its label, never from user text: `dp-keep-day-2026-10-31`,
  `dp-keep-week-2026-W44` (the ISO week, Monday to Sunday, numbered in its ISO week-year: 28 December 2026 is
  `2026-W53`, 30 December 2024 is `2025-W01`), `dp-keep-month-2026-10`, `dp-keep-quarter-2026-Q4`, `dp-keep-year-2026`.
- *The period's end* E is the first instant of the next period in `retention.keep_time_zone`, the profile's CURRENT
  zone: a load at 21:00 New York time on the 31st belongs to the 31st under `America/New_York` and to the 1st under
  UTC. Only closed periods are kept (E strictly before now) and never one that ended before the table's row was
  created.
- *The kept snapshot* is the one current at E, proved by the table's snapshot log alone: the newest log entry at or
  before E. A period with no commit keeps the snapshot of the period before it (one snapshot can carry several tags).
  When the log does not reach E (that history has expired, or the table had no snapshot then) no tag is made, on no
  snapshot, and the period is reported **not kept: history not available** (`history_not_available`, [Enums
  §55](enums.md#55-keepnotkeptreason--why-a-period-a-keep-rule-asks-for-has-no-keep)). A snapshot that merely
  survives from before E is never taken instead.
- *The end* of a keep is `E + keep_for` by calendar arithmetic on E's date in the profile's zone (31 January + 1 month
  is the last day of February, 29 February + 1 year is 28 February; a day can be 23 or 25 hours). Because Iceberg
  counts a tag's age from its snapshot's commit time, the tag's maximum age is `the end − the snapshot's commit time`,
  never the rule's duration. A keep stands up to and including its end; one whose end is past is not created.
- *Reconciled by name.* A keep asked for and absent is created; one that exists is never moved to another snapshot and
  never judged against the log again, and its maximum age is set again only when the end now asked for differs (a
  lengthened or shortened rule, or a changed zone, which moves every end by the zones' difference); one no rule asks
  for any more is removed (its snapshot then expires like any other, under §9's protection). A tag whose period the
  current zone has not closed yet (the zone just moved later) stands, and is not made again when the period closes:
  so a rule holds at most its 400 keeps, plus for some hours after a zone change at most two day periods (one of
  any longer period) that the new zone has reopened.
- *Never touched:* only a ref that is a TAG and whose name starts with `dp-keep-` is ever created, re-aged or removed.
  `main`, every branch whatever its name, and `dp-hold-` tags (named keeps, call 43) are not. A branch holding a keep's
  name gets no tag beside it and the period is reported **not kept: name taken by a branch** (`name_taken_by_branch`).
- *One commit.* `KeepReconcile` computes the plan as a pure function; `KeepTags` applies it as ONE table commit
  through the maintenance run (the lease, the fence and the revision trigger), and commits nothing when the plan
  creates, re-ages and removes nothing (`lake.maintenance.keep_reconciled`). It deletes no file. The cleanup part
  runs it before it expires anything (#962); until then nothing calls it, and an `archived` table is reconciled like
  an active one, a `purged` one never.

**The guard** (`LakeTuningSourceGuardTest`, record M8) is a source scan, not a data-flow analysis. It is red when code
under `append/` or `maintenance/` (a) holds a numeric literal other than 0 and 1 that its allowlist does not name,
(b) refers to a numeric constant declared anywhere else in the main sources, `profiles/` included, whatever the case
of its name — a `const val`, or a `val` set from a number, a `Duration` or a `DataSize`, at top level, in an `object`
or in a companion object — read as `Owner.name`, `Class.Companion.name`, a fully qualified `package.name`, through an
import, or bare in the declaring package (a constructor parameter, an instance property such as every `LakeProfile`
property, and a local value are not constants), (c) reads an
Iceberg table property or a `LakeProperties` group its allowlist does not name; when (d) anything in the lake, web or
app main sources but the seed, its wiring and the boot rule reads the two seed keys; and when (e) code under
`maintenance/` reads protection days or the orphan grace from anything but `LakeProperties`. Each allowlist entry is
one line with its reason. What it cannot see: a value computed from an admitted constant or from 0 and 1 (a `val`
whose initialiser does not start with a number, a `Duration` or a `DataSize`, a getter or a function returning a
number); a number reached by reflection, a resource or a string parsed at run time; a constant reached through an
import alias of its owner; a `LakeProperties` read through a receiver not named `properties` or `lakeProperties`. M8
claims exactly these five rules.

---

## 11. Maintenance runs

A maintenance run is the frame every maintenance operation executes in (#957; dp-lake record §11, §11a call 34). This
section describes the frame, the planner that enqueues runs (#959), the manifest rewrite (#963) and compaction
(#969); the cleanup and the purged table's deletion (#962) are [§10](#10-removal-and-cleanup)'s.

**One task per table.** `lake-maintenance` is a keyed scheduler task whose key is the table id
([Scheduler: system jobs](scheduler.md#85-system-jobs)): enqueueing an instance that already exists changes nothing, so a
table has at most one task, cluster-wide. Its beans exist only when `datapipelines.lake.enabled=true`. The run
executes on the scheduler thread that took the task.

**The order, and what may be read when.** Rows of the metadata database may be read before admission; the table
itself (its Iceberg metadata, its files) only after.

1. The permission `lake.maintain` ([Auth §7.6](auth.md#76-operation-matrix--the-permission-catalog-authoritative)), held only by the system identity with
   no workspace (`SystemActorPrincipals.forInstance`); refused → `lake.maintenance.refused`, no row. Then the
   catalog's mode: not `normal` → no row.
2. A slot: one of `datapipelines.lake.admission.max-concurrent-maintenance`, tried without waiting; none free → the
   task comes again in 30 s, no row.
3. Each registered part declares, from database rows only, whether it expects to be due and the scratch it would need
   (zero for none). A part is handed the table's row, never an Iceberg handle.
4. Scratch for the sum of the declarations; a sum of zero reserves nothing. Refused → nothing is reserved and the run
   goes on without scratch.
5. **The run row** ([Metadata DB §4.55](metadata-db.md#455-lake_maintenance_runs)), one statement: it closes an
   earlier `running` row of the table whose deadline has passed as `abandoned` and inserts the new `running` row with
   `deadline_at = now() + admission.job-timeout` on the catalog's clock. An earlier `running` row not yet past its
   deadline → no row, the slot and scratch are released, the task comes again at that deadline.
6. Settlement: one page of the table's unsettled deliveries ([§8](#8-settlement-and-recovery)), from the first, with
   the sweep's page size and a budget capped at the run's deadline. No maintenance lease is held while it runs (the
   settler takes the table lease itself). A failure is logged (`lake.maintenance.settlement_deferred`) and recorded in
   the row's `settlement_json`; the parts run either way.
7. The parts, in the record's order (§54's outcomes, [Enums](enums.md#54-maintenanceoutcome--one-maintenance-parts-outcome)).
   Before each one the worker checks the run's deadline and the thread's interrupt flag, then asks the gate (it may
   hold a part `outside_window` or `paused_until`, with a reason; the others still run). A part not due now records
   `nothing_to_do`; a part that needs scratch the run does not hold records `capacity` and is not started.
8. The row is closed `finished` or `failed`, then the scratch and the slot are released, in a `finally`.

**The run's deadline is every lease's deadline.** Every commit goes through the run: it acquires the table lease with
the run's `deadline_at`, never a fresh job timeout, loads the table inside the lease, commits once, releases. The
catalog fence ([§7](#7-append-publication)) refuses a write whose catalog transaction starts after the deadline.
A write that already passed the fence may finish later, even after a successor marked the run `abandoned`; the
successor's lease acquire waits behind that transaction's lease-row lock. A deadline already passed →
`lake.maintenance.deadline` and the part ends `deadline`. A refused lease
(another operation holds the table) → the part ends `busy`. Either ends the RUN: no later part is started, each later
part the declarations expected to be due is recorded with the same outcome and `attempted: false`, the row closes
`finished`, and the table's next run comes from a later plan. A part that throws, an unknown commit outcome or an
interrupt ends the run `failed` with the error's code and the failure's class name, never a message or a stack. The
failed part's own entry keeps the figures of what it had already committed (compaction's confirmed groups, below), so
the run row counts them; a part that had committed nothing keeps none. The planner still reads finished runs only.

**Nothing is concluded from an abandoned row.** Every write after admission is conditional on `state = 'running'`. A
worker whose row its successor marked `abandoned` keeps nothing: its close changes no row, it logs
`lake.maintenance.close_refused` and its audit event says `state: abandoned`, `outcome_confirmed: false`. A row left
`running` by a process that died is closed only by the next admission of its table.

**Threads.** With the lake and the scheduler enabled, `datapipelines.scheduler.threads` must be at least
`max-concurrent-maintenance` + 2 (one per admitted run, one for the planner, one always free for the dispatcher, the
reconciler and the notifier); the boot refuses otherwise, naming both keys
([Configuration §7](configuration.md#7-config-validation)). The default is 3.

**Records.** One audit event per admitted run when it ends, `lake.maintenance.run_finished`
([Enums §15](enums.md#15-authauditevent--auth-audit-log-events)), actor the system user; log events
[Observability §3.4U](observability.md#34u-lake-maintenance-run-events-957).

**The planner** (#959; record §11a call 34, §11b call 46; the P6 lane cut L3, L8, L13, L18). `lake-maintenance-planner`
is a recurring scheduler task, one run at a time cluster-wide, every `datapipelines.lake.maintenance.plan-interval`
after the previous run ended ([Configuration §3.36](configuration.md#336-managed-lake-dp-lake-785)); its beans exist only
with the lake enabled. Each run measures, decides, then enqueues; it writes only its three tables and the scheduler's
queue, and table ids come from the catalog rows, never from a request.

1. **Measure** ([Metadata DB §4.57](metadata-db.md#457-lake_table_measurements)). The `plan-page-size` managed tables
   (not purged) whose last attempt is oldest; a table never attempted, or not yet attempted under its current profile
   (id and `updated_at`), counts as never attempted, once: that attempt stamps the current pair whether it succeeds or
   fails. One table at a time, each under `plan-table-timeout`: the measurer reads the table's profile once, then the
   current snapshot's manifests through the delete-refusing metadata FileIO — no data file, no lease, no maintenance
   slot — and computes the figures under that copy of the profile: current bytes, rows, data and delete files,
   manifests and files not stamped with the table's sort order (profile-independent), and the small files in candidate
   partitions, the unsorted files larger than the profile's cap and the candidate bytes (profile-dependent; a file both
   small and unsorted counts once, a file larger than the cap is left out). A table with no snapshot is measured with
   every figure NULL. A failure (also a reader client that cannot be built) or a timeout stamps the attempt and its
   error and keeps the last good figures.

   A stored profile that fails validation (`lake.profile.invalid`, e.g. a row edited directly in SQL outside its rules)
   is isolated to the tables using it (#1015): during measurement the attempt is stamped with the current profile pair
   and `lake.profile.invalid`, the last good figures and usage rows stay intact, and the table counts as not measured
   without obtaining or submitting a reader; during decision those rows are skipped before `MaintenanceDue` without
   enqueuing, moving or cancelling any task, while healthy tables keep being measured, decided and enqueued. The planner
   emits one WARN `lake.maintenance.plan_profile_invalid` per refused profile id per pass
   ([Observability §3.4V](observability.md#34v-lake-maintenance-planner-events-959)) carrying only the constrained
   profile name, id, allowlisted key, closed rule and static bound — never a value, unknown key text, exception message
   or stack trace.
2. **The planner's own readers.** Each measurement runs on a reader: one daemon thread with the object-store client it
   built, reused for the next table when the measurement ends in time. A read still running at the bound is
   **abandoned**: the reader is retired with the read (never reused, never interrupted into a second use) and only then
   is its error (`timeout`) stamped, so a stamp that fails still leaves the read counted and its table excluded (the
   failure ends the plan as thrown); the next table gets a new reader, so one stalled read cannot stop the page. A
   table with an abandoned read still running is not picked again until that read ends. At most
   `plan-max-abandoned-reads` are outstanding; at the limit the plan measures nothing more, counts the page's rest as
   not measured (`lake.maintenance.plan_reads_exhausted`), and still decides from the stored figures. Building the
   client is part of the read: an abandoned read that ends, also one whose client construction failed late, writes
   nothing, closes whatever client it holds on its own thread, and frees one.
3. **One winner per attempt.** An attempt moves `running` → `publishing` (the reader, before it writes) or `running` →
   `abandoned` (the pass, at the bound) by one compare-and-set; an abandoned attempt never publishes, and a reader that
   won a moment before the bound gets its one bounded write waited for. The figures' write is also conditional on the
   row's attempt stamp still being this attempt's (a restart or another instance may have attempted the table since).
4. **Daily usage** ([§4.58](metadata-db.md#458-lake_storage_usage)): each successful measurement with a snapshot keeps
   the UTC day's latest current bytes, rows and files; the pass deletes rows measured more than 35 days ago. Growth per
   week = current bytes minus those of the newest row measured at least 7 days ago, returned with that row's real time
   (it can be more than seven days old); none → NULL, never zero.
5. **Decide** — `MaintenanceDue`, a pure function of the stored rows, the profile, the table's pauses, the run history
   and `now`, exactly the record's "Which table gets which work", "Due, per operation" and "Order", plus: a table never
   measured, or whose measurement failed, has no rewrite work (cleanup and purge deletion are due by time alone); stale
   figures (another profile, or measured before the profile's last save) make compaction not due —
   `not measured (profile changed)` — and add nothing to the score, while manifest rewrite is still decided from the
   manifest count and the current threshold; an unsorted file larger than the cap is left out of the score, and a table
   with nothing else to rewrite reports `capacity`; after a rewrite attempt that ended `capacity` with nothing committed
   and nothing left for a fresh run, rewrite work waits `maintenance.cleanup_interval_hours` unless the profile or the
   assignment changed since, while `deadline`, or `capacity` with a file left for a fresh run, is due again at the next
   plan (L18); purge deletion is due for a `purged` table whose `purge_deleted_at` is NULL once the final revision's
    `protected_until` plus the orphan grace have passed; an operation whose part is not registered is never due; while
    the deployment's declaration ceiling is zero (#1019: `max-delivery-bytes × staging-expansion-factor` equals
    `scratch-bytes`, so no run can be granted scratch), compaction is not due whatever its candidates and is reported
    `capacity`, its score kept — a table whose only work is compaction gets no task, a task queued for other work is
    left as it is, and the reasons and holds above keep their words. When no
    rule says, the work is not due and the table is counted (`tables_rule_silent`). The not-due words are
   [Enums §57](enums.md#57-the-lake-maintenance-planners-error-codes-and-not-due-reasons).
6. **Run history**: ONE statement per plan over the finished runs only (a `failed`, `abandoned` or `running` run supplies
   nothing) and their attempted part entries: the last finished cleanup, the last finished rewrite (`manifest_rewrite` or
   `compaction` `done` / `nothing_to_do`, or `compaction` `capacity` with something committed; the order's tie-break),
   and the last rewrite attempt (an attempted `compaction` entry, with #969's `committed` and `left_for_fresh_run`; a
   `capacity` entry without them gets no wait and is counted silent).
7. **The gate** (L13) is one function used by the plan and, through #957's port, by the worker before each part: the
   profile's window (`HH:MM-HH:MM`, UTC; it may cross midnight; a start equal to the end is the whole day) holds
   compaction only; `pause.compaction_until` holds compaction and manifest rewrite; `pause.cleanup_until` holds cleanup;
   nothing holds purge deletion. The worker records a held part `outside_window` (`outside window`) or `paused_until`
   (`paused until <instant>`).
8. **Enqueue.** A table gets a task only when at least one due part is not held. Every such table is ranked, whether its
   task is new or still queued: rank reaches the scheduler as a due time, plan time + one millisecond per position —
   `enqueueIfAbsent` for a new one, a move for one still queued, each its own statement; a running task is left, and a
   queued task whose table has nothing due any more is left alone. The plan row
   ([§4.59](metadata-db.md#459-lake_maintenance_plan)) is overwritten with the counts, `tasks_still_queued` being the
   "falling behind" count; log events [Observability §3.4V](observability.md#34v-lake-maintenance-planner-events-959).

**The figures read method** (`PlanFiguresReader.figures`, for P8) returns, per table, current size, rows and files, the
small files and candidate bytes with their state (`current`, `stale`, `never_measured`,
[Enums §56](enums.md#56-figuresstate--whether-a-tables-planner-figures-may-be-used)), growth per week with its baseline's
time, and the measurement's times; a figure whose source was not read is NULL.

**The manifest rewrite** (#963; record §11, §11a call 34, §8a, §8b; the P6 lane cut L10, L14). The part
`manifest_rewrite` runs second in a run (after cleanup, before compaction), needs no scratch, and applies to `active`
and `deprecated` tables with a snapshot (never `archived` or `purged`).

- **When.** After admission the part re-reads the table: it is due when the current snapshot lists at least the
  profile's `maintenance.rewrite_manifests_min_count` manifests (data and delete), otherwise `nothing_to_do`.
  `pause.compaction_until` holds it (`paused_until`); the window does not (the gate above).
- **What folds.** From the current snapshot's manifest list alone (no manifest is opened), a candidate is a data
  manifest shorter than half the table's `commit.manifest.target-size-bytes` (Iceberg's 8 MiB when unset). Candidates
  are grouped by partition spec; a group with at least two candidates folds. Delete manifests and manifests at or over
  half the target are left as they are.
- **Due with nothing to fold.** The count rule decides due; the candidate rule decides progress. A table whose
  manifests are all near the target, or one small manifest per spec, stays due by the count and gets a run that reads
  the manifest list and records `nothing_to_do` with the reason `nothing to fold`: no lease, no commit, no revision row.
  This is accepted: the threshold is the record's, and the planner is not changed.
- **What it changes.** One commit through the run (the table lease with the run's deadline, the fence, the revision
  trigger): the folding candidates are read and rewritten, every spec's entries into one writer that rolls at the target
  size. Only which manifests list the files changes: the live data and delete files, the rows, every snapshot's totals,
  earlier snapshots and tags are unchanged. The new manifests are written inside the commit, under the lease. The
  replaced manifests stay in the bucket (the library's deletes are refused) until the remover takes them at a later
  cleanup, once no protected revision reaches them; a reader pinned to an earlier revision still reads it.
- **Fewer is not promised.** The new manifests carry the current schema in their headers and roll on their new size,
  so after a schema or documentation change a rewrite can come out with as many manifests, or more. The part compares
  the counts after the commit: fewer → `done` with `folded: true`; not fewer → `done` with `folded: false`; never a
  retry in the same run. The next run decides afresh from the new list.
- **Recorded** on its `parts_json` entry ([Metadata DB §4.55](metadata-db.md#455-lake_maintenance_runs)): `files` =
  the manifests replaced, `bytes` = their lengths, and `folded`, `manifests_before`, `manifests_after` (when the new
  list was read), `lease_held_millis`; a run with nothing to fold records `reason` and `manifests_before`. `busy`,
  `deadline` and an unknown commit outcome are the run's (above). No log event of its own.
- **The lease.** The rewrite holds the table lease while it reads and writes the folded manifests. Measured on the
  lane's machine (module Postgres and MinIO, files with column metrics, every manifest a candidate): 1,000 or 10,000
  data files in 200 or 1,000 manifests folded to one manifest with the lease held 0.2–0.5 s.

**Compaction** (#969; record §11a call 34 "Progress inside a table", call 36 items 4–5, call 41; the P6 lane cut L18,
L19). The run's third part, `compaction`, after cleanup and manifest rewrite. It is registered whenever the lake is
enabled: the web module supplies the run's scratch reservation (the staging factory's `prepareDelivery`, from the
aggregate deliveries reserve from) and the part's scratch database.

- **What it rewrites.** The candidates of ONE rule, the same function the planner measures with
  (`CompactionCandidateRule`), so a table the plan calls due is a table the part finds work in. A file is *small* below
  `maintenance.compact_small_file_ratio × target_file_bytes`; a partition of one partition spec holding at least
  `compact_min_small_files` small files is a *candidate partition*; on a table with sort columns a file not stamped with
  the table's sort order is *unsorted* whatever its size (a legacy table has none). A *candidate* is unsorted, or small in
  a candidate partition. A table holding a delete file is not rewritten: the part fails (DP writes none).
- **Declared and due.** At admission, from database rows only, the part declares `compaction-scratch-factor` × the
  smaller of the profile's `max_bytes_rewritten_per_run` and the stored measurement's candidate bytes, never more than
   `admission.scratch-bytes` less one delivery's reservation; a table not `active`/`deprecated`, never measured or
   measured under another profile declares zero and is not due — and at a zero ceiling (#1019: that reservation equals
   `scratch-bytes`) every table declares zero, so a task queued for other work records the part `nothing_to_do` with
   nothing reserved. After admission the table is read again (one pinned
  snapshot): with a positive admission declaration the part is due when it holds a candidate. A refused
  reservation records `capacity`, `attempted:false`, reason `scratch_refused`; it opens no scratch database and
  rewrites nothing. A table with no current measurement declares zero and remains `nothing_to_do`.
- **The group.** One partition of one spec. A file's *need* is its size when it is unsorted, and its size plus the
  smallest other candidate of its partition when it is a small file already in order (no other candidate → it waits;
  it is never rewritten alone). Groups are formed per partition from the eligible files, oldest first (data sequence
  number, then location), each taking files while their sizes stay within the limit now; the group holding the oldest
  candidate runs first. Before every group the part reads the clock and plans again with the time left; a group that
  would cross what is left of the run's cap is not started and not shrunk.
- **The rewrite.** The group's rows are read by field id and ordered by the table's sort order (ascending, nulls
  first) in the run's scratch database ([Staging §8.5](staging.md#85-the-duckdb-engine), *The trusted scratch
  database*), the file locations bound as one array, never spliced into the statement. One DuckDB `COPY … TO` (#1264)
  writes the outputs straight to the object store, before any lease: zstd level 3, the table's current field ids
  applied to every column, row groups and files at the profile's targets (*Compaction's writer* in
  [§11 Profiles](#11-profiles)), into a new directory of the table's `data/` named for the run and the group (never
  overwriting: a directory that already holds files fails the statement). The scratch database runs it with insertion order preserved, so
  several threads keep the sort across row groups and files. The same statement returns each output's file statistics
  (`RETURN_STATS`): its path, row count, size and per-column sizes, value and null counts, `NaN` counts and bounds. The
  part turns them into the Iceberg data files under the table's metrics configuration (no bounds, counts only, a
  truncated bound or the full bound, per column; a bound DuckDB marks inexact, or truncates past the limit, is left
  out rather than guessed; `-0.0`/`+0.0` bounds are written as Iceberg writes them), stamped with the table's sort
  order and the group's partition, and refuses the group when the returned rows do not add up to its inputs' rows.
  Every eligible column chunk the writer dictionary-encodes gets DuckDB's default Parquet bloom filter; a chunk that
  falls back to plain encoding (high cardinality) has none, and `BOOLEAN` and fixed-length (`DECIMAL` above 18 digits)
  chunks never have one. The commit is ONE `RewriteFiles` through the run's
  lease, the catalog fence and the revision trigger (`validateFromSnapshot` the planned snapshot): the inputs are
  replaced by the outputs and **nothing is deleted** — the old files stay for the remover. One scratch database per run,
  opened when the first group starts, closed (files deleted, reservation released) in a `finally`.

  **TEMPORARY (duckdb/duckdb-httpfs#560, #1271).** The pinned DuckDB rejects a fresh S3 output directory as nonempty when
  literal-name mode is on. The run's scratch database holds a second secret that applies only under its own
  `<table>/data/<run id>-` output prefix, where DuckDB interprets names as patterns. Every input is outside that prefix and
  is read literally. A lake whose bucket prefix contains a character outside letters, digits, `.`, `_`, `-`, `=` and `/`
  fails compaction before the scratch database opens, leaving the table as it was. The second secret goes away once the
  pinned DuckDB carries the fix.

  **Very wide rows (#1272).** With a 512 MiB file and row-group profile (8 MiB effective row groups), a sorted rewrite
  of 600,000 rows with about 1,950 characters of text each completed within the 1 GiB DuckDB limit. At 900,000 rows of the
  same data, DuckDB ran out of memory. When this happens the run fails, the failed group commits nothing, and its input
  files stay in the table. Appends and reads continue as before.

- **The limits, and what `capacity` means.** The *whole-run limit* is the smallest of the profile's cap (source `cap`),
  the most scratch any run can be granted ÷ the factor (`scratch`) and a whole `job-timeout` at
  `compaction-bytes-per-second` (`time`); the *limit now* is the smallest of that, this run's grant ÷ the factor and the
  time left at the same rate. A file whose need is above the whole-run limit is **blocked**: left exactly as it is, still
  a candidate, and the part ends `capacity` with the blocked count, the largest need, the limit and its source. A file
  within the whole-run limit but above the limit now is **left for a fresh run** (the earlier parts or groups used the
  time or the grant): not `capacity`; with nothing blocked the part ends `deadline` and the next plan enqueues it again.
  The scratch database running out mid-sort blocks that group with source `scratch` (the factor was too low for it;
  the blocked event carries its input bytes and the grant).
- **The three remedies** for a file blocked by the cap or by scratch: raise the profile's
  `maintenance.max_bytes_rewritten_per_run`; or give the table a profile with a larger one; or, when `scratch` set the
  limit, raise the server's `admission.scratch-bytes` (or `compaction-scratch-factor`, when the blocked event shows the
   sort needed more than the factor allowed). A file blocked by `time` needs a longer `admission.job-timeout` or a higher
   measured `compaction-bytes-per-second` ([Configuration §3.36](configuration.md#336-managed-lake-dp-lake-785)). None
   of these applies when no run can be granted anything at all (#1019): `max-delivery-bytes × staging-expansion-factor`
   equals `admission.scratch-bytes`, the ceiling is zero, compaction is not due and startup logs
   `lake.maintenance.compaction_unavailable`. Raise `admission.scratch-bytes` or lower `max-delivery-bytes` until the
   ceiling is positive; the next plan queues the candidates again. A temporary refusal at a positive ceiling
   (`capacity` / `scratch_refused` while deliveries hold their reservations) needs neither: the table stays due and
   its next task retries.
- **The deadline.** A deadline that passes during a group's `COPY` (the statement carries the time left as its timeout,
  decided by the clock, never by the driver's message) or while its file statistics are read abandons the group: what
  it wrote is not committed (the remover deletes it as an orphan), and the unstarted groups are left for a fresh run. A lease another operation
  holds ends the part `busy`. Precedence of the outcome: `busy`, `capacity`, `deadline`, `done`, else `nothing_to_do`.
- **What the run row keeps.** The part's `parts_json` entry ([Metadata DB §4.55](metadata-db.md#455-lake_maintenance_runs))
  carries, besides the common keys, `committed` (whether any group committed), `left_for_fresh_run` (files), `blocked`
  (files), and for a blocked result `largest_need_bytes`, `limit_bytes` and `limit_source`; `groups` lists each committed
  group's `input_files`, `input_bytes`, `output_files`, `output_bytes`, `rows`, `read_write_seconds`, `lease_seconds`
  and `scratch_peak_bytes`. The planner reads `committed` and `left_for_fresh_run` (step 6 above) of finished runs. A
  part that ends `failed` after at least one group's commit was confirmed keeps the same keys and its `files` and
  `bytes`, counting only the confirmed groups; one that fails before its first confirmed commit has zero figures and none
  of these keys. A process that dies mid-part records none of the part's groups. An unexpected failure of the scratch database is
  logged once with a fixed category word, the group's input bytes and the grant, never the engine's text. Log events
  [Observability §3.4Y](observability.md#34y-lake-compaction-events-969).
- **What compaction did to reads, measured once (#997).** On the object store, through the managed reader, two
  synthetic tables sorted on `customer_id` (480,000,000 rows in 156 files of 10 GB; 49,228,399 rows in 17 files of
  1 GB), before and after the product's compaction rewrote them into 20 and 2 files (row counts and content checksums
  unchanged). A point filter on the sort column read 5 of 156 files before and 3 of 20 after; on the smaller table 4 of
  17, then 1 of 2. A 1 % range read the same numbers; a filter on a column outside the sort order read every file both
  times. So compaction cut the files a sort-column filter opens and the files a table has, while the fraction of the
  table's files the filter opens rose, because each file is larger; the median DuckDB time of the selective queries
  did not fall on that machine (27 ms before, 80 ms after on the large table, on a shared machine). These are figures
  for those two tables, not a guarantee: files of different rewrite groups can overlap on the sort columns. The two
  tables were not due under the seeded `production` profile (their files, about 64 MiB each, were stamped in order and
  few were small), so the measurement gave them a profile that made them due and opened the window all day: a
  condition of the measurement, not a recommendation.

  **When a table of large ordered appends is a candidate (#1016).** The one rule under *What it rewrites* is the whole
  of it, and sort ranges that overlap across separately ordered deliveries are not a reason to rewrite. A file stamped
  with the table's sort order is never a candidate for its order; it is one only when it is small in a partition of
  one spec that holds at least `compact_min_small_files` small files. Under `production` (a 64 MiB target, ratio 0.75,
  minimum five) a file is small only strictly below 48 MiB. An ordered delivery writes its files at the target, so
  only the tail of a partition is small: a partition of correctly stamped files is a candidate only when at least five
  of its files are that small, and a table whose partitions hold fewer has no candidate and is left as it is, however
  many full-size files they hold and however much those overlap on the sort columns. Enough small files in ONE
  partition do qualify, and so does one file not stamped with the table's sort order, whatever its size.

  A profile of the table's own can make such a table eligible. The one the measurement above used, as a whole
  document: `maintenance.target_file_bytes` 536870912 (512 MiB, the largest admitted),
  `maintenance.compact_min_small_files` 2, `maintenance.compact_small_file_ratio` 0.75 and
  `maintenance.max_bytes_rewritten_per_run` 1073741824 bytes (1 GiB) or more (twice the target is the save rule's
  floor; one byte less is refused `below_twice_target`), every other required value valid and the window left as the
  operator chose it. Under it a file is small strictly below 384 MiB: two sorted 64 MiB files in the same partition are
  both small and their partition is a candidate, while one such file in each of two partitions is not, a 64 MiB file
  beside one of exactly 384 MiB is not, and under `production` the same two files are left as they are.

  Assign that profile to the table, or edit the one it has (*Changes* in [§11 Profiles](#11-profiles)): the planner
  measures the table again under the changed profile before it decides from the new values (a table not yet measured
  under its current profile comes first in its page), and the figures stored under the old profile no longer count.
  Compaction is still held by the profile's window and by `pause.compaction_until`, and the run needs scratch: the part
  declares `compaction-scratch-factor` times the smaller of the cap and the measured candidate bytes, and a refused
  reservation records `capacity` and rewrites nothing (*The limits, and what `capacity` means*).
  Being eligible is what the planner needs to enqueue the table's task, and it promises nothing more: not when the run
  starts (the window, a pause, the order of the other tables, a free slot and the scratch decide that), not that the
  rewritten files' sort ranges are disjoint (only the files of one rewrite group are cut from one ordered stream; files
  of different groups can overlap), and not that a query gets faster. The target file size is also where the append
  writer rolls a data file (*The append writer* in [§11 Profiles](#11-profiles)), so a table on this profile receives
  appends of up to 512 MiB as well.

---

## Appendix A: Change Log

| Date | Version | Author | Change |
|---|---|---|---|
| 2026-12-23 | v1.55 | 1273 (#1273) — renumbered at merge after #1317's v1.54 | Document the shared append and compaction row-group setting and the observed read and rewrite outcomes for existing groups in §11 Profiles. |
| 2026-12-23 | v1.54 | 1317 (#1317) | §7 *Files are written in the table's order*. Loaded-host measurements at revision `aa4bc2c67`. on a host with 96 online logical CPUs. The JVM reported 80 available processors and affinity `0-95`. The verification slice capped CPU at 80 CPU equivalents and memory at 200 GiB. The observer-attached 409,600,000-byte case published in 48.2 s through the response. large-a (3,200,000,000 bytes of text). The deciding clock was the configured 300 s node timeout in writeback. The interrupted scan exited 246.1 s after the fallback marker. The client saw the node failure 246.9 s after the marker, after the writer and append port exited. The delivery ended `FAILED` in phase `publish` with its snapshot and revision count unchanged. large-b (3,200,000,000 bytes of text). The deciding clock was the configured 300 s node timeout in writeback. The interrupted scan exited 251.1 s after the fallback marker. The client saw the node failure 251.3 s after the marker, after the writer and append port exited. The delivery ended `FAILED` in phase `publish` with its snapshot and revision count unchanged. Publication and completed timing for a batched append of at least 3 GB remain open on #1317. |
| 2026-12-21 | v1.53 | 1021 (#1021) — renumbered at merge after #1252's v1.52 | **§6, §7, §10:** remove the independent `admission.lease-wait-seconds` cutoff from staged append TABLE-lease acquisition; a staged delivery retains its ingestion slot and scratch while polling within the earliest of its original admitted `admission.job-timeout` deadline (`lake.table.busy` with `table_lease` and `admitted_deadline`), remaining node wall-clock time (`pipeline.node.timeout`, `phase = writeback`), remaining execution wall-clock time (`pipeline.execution.timeout`), or explicit caller cancellation (`execution_aborted`), with no FIFO guarantee. Date and qualify the November 2026 #997 two-delivery observation, retain §3 apply and §6 slot/scratch admission waits, and update §10's concurrent cleanup wait sentence. |
| 2026-12-21 | v1.52 | 1252 (#1252) — renumbered at merge after #1022's v1.51 | §9 Reads: *The egress proxy* replaces "outlasts it" with the measured retries of a request answered 429 or 503 (eight attempts at the shipped settings, against three for a 500) and the modelled time of one such request (308.5 s, or 380 s under a `Retry-After`), and says what neither that figure nor the end-by bound covers. *The bound* names the throttling store beside the silent one. No setting changes. |
| 2026-12-21 | v1.51 | 1022 (#1022) — renumbered at merge after #1020's v1.50 | §8 projection-repair overrun derivation adds the 1 s local comparison allowance (6 + 1 + 4 + 5 = 16 s, preserving the 16 s permitted overrun and 31 s total) and documents bounded comparison with unconditional peer publication; §9 *When it sees new data* documents duplicate projection-repair suppression, row-version advancement, mandatory fallback even at K, and `lake.generation_retired`. |
| 2026-12-21 | v1.50 | 1020 (#1020) — renumbered at merge after #1019's v1.49 | §11 Maintenance runs: a failed part's entry keeps the figures of what it had committed, so a compaction run that fails after a confirmed group still counts that group on its run row (*What the run row keeps*); an unexpected scratch-database failure is logged once by category, with the group's input bytes and the grant, and never the engine's text. The planner's history is unchanged: finished runs only. |
| 2026-12-21 | v1.49 | 1019 (#1019) — renumbered at merge after #1013's v1.48 | §11 Maintenance runs, *Decide*: compaction is not due — reported `capacity`, score kept — while the deployment's declaration ceiling is zero (`max-delivery-bytes × staging-expansion-factor` equals `scratch-bytes`); a table whose only work is compaction gets no task, and the other reasons and holds keep their words. Compaction, *Declared and due*: at a zero ceiling the part declares nothing for every table, so a task queued for other work records it `nothing_to_do` with nothing reserved. *The three remedies*: raise `admission.scratch-bytes` or lower `max-delivery-bytes` until the ceiling is positive, and how a temporary refusal at a positive ceiling differs. |
| 2026-12-21 | v1.48 | 1013 (#1013) — renumbered at merge after #820's v1.47 | **§7** traces the four governing clocks, distinguishes unsorted sources from sorted targets, and reports two-CPU ordered delivery trials with measured workload activity. The 1 GiB Wide series passed and the 1 GiB Mixed append reached the node timeout at 305.05 s. The observed adjacent Mixed bracket was 720/721 MiB. Both shapes passed three runs at 672 MiB. The overridden 2 GiB Mixed comparison published in 768.08 s node. #997 owns calibration and acceptance at the adopted bound. |
| 2026-12-21 | v1.47 | 820 (#820) — renumbered at merge after #996's v1.44, #1015's v1.45 and #1016's v1.46 | §1 replaces the field-ID limitation paragraph with the unapplied-release field-id refusal (`lake.definition.unapplied_release`) and recovery rule (released-intent allocator preserved; no field-id rewriting; `1..n` when no version has applied here, `appliedMaxId + 1, +2, …` in encounter order for fields absent from the locally applied version; discard unapplied release and redraft from applied version to reuse uncommitted ids, or supply `1..n` when none has applied, or retry after `pending`/`applying` succeeds). §2 lifecycle table records both the write-time refusal (after `version_conflict`) and the release-time recheck (after missing-target, status, hash and sort-column checks). §4 rule 3 aligns its drift-adoption remedy with the refusal. |
| 2026-12-21 | v1.46 | 1016 (#1016) | §11 Maintenance runs, *Compaction → What compaction did to reads, measured once (#997)*: the read test's two tables were not due under `production` and were made due by a profile with a 512 MiB target, a minimum of two and the window open all day, a condition of the measurement and not a recommendation; new *When a table of large ordered appends is a candidate (#1016)*: the candidate rule is unchanged — sort ranges overlapping across separately ordered deliveries are not a reason to rewrite, a file stamped with the table's sort order is a candidate only when it is small in a partition of one spec holding `compact_min_small_files` small files (under `production`: strictly below 48 MiB, at least five), and a file not stamped with the table's sort order is one at any size; the whole example profile under which two sorted 64 MiB files in one partition are candidates (target 536870912, minimum 2, ratio 0.75, a cap of at least 1073741824 bytes or refused `below_twice_target`, every other required value valid, the operator's own window) and what it leaves alone (one such file per partition, a file of exactly 384 MiB); a changed profile is measured before the next decision; the window, a pause and the scratch still hold; eligibility is neither scheduling, disjoint sort ranges nor a faster query; the target is also the append writer's roll size. No runtime, default, window or profile-schema change. |
| 2026-12-21 | v1.45 | 1015 (#1015) — renumbered at merge after #996's v1.44 | **§11 Maintenance runs → The planner → 1. Measure**: a stored profile that fails validation (`lake.profile.invalid`) is isolated to the tables using it across both measurement and decision reads — measurement stamps the attempt pair and `lake.profile.invalid` while keeping last good figures and usage without starting a reader, decision skips those rows, healthy tables continue planning, and the planner emits one WARN `lake.maintenance.plan_profile_invalid` per refused profile id per pass with static safe fields only. |
| 2026-12-20 | v1.44 | 996 (#996) | §10 *The storage breakdown*: a cleanup stores its breakdown only when its listing time is strictly newer than the stored one, so a cleanup that writes late cannot replace a newer breakdown; at the same time, to the microsecond, the first stored stays; a skipped write is `observer: ok`; writers of one table take turns, the first breakdown included. |
| 2026-12-13 | v1.43 | 1265 (#1265) | §7 Append publication: the files are written by the shared DuckDB `COPY` with `RETURN_STATS` from a staged table in the delivery's append writer database (a sub-scratch of its staging database, `min(staging-memory-limit, 512 MiB)`, one thread, insertion order kept, reused by every target), one fresh `data/<operation>-<ordinal>/` folder per partition, row counts checked per partition and in total; the profile's targets with the 8 MiB row-group ceiling; default bloom filters on dictionary-encoded chunks; the open-partition limit refused before any `COPY`, so an early refusal writes no object. Java-written files stay readable beside the new ones. A temporary plain-path rule for the output prefix (#1271). Two known limits: very compressible wide text written to S3 can run the append writer out of memory (#1304), and text values of about 100,000 bytes fail in the ordered read before the writer, as before #1265 (#1306). |
| 2026-12-12 | v1.42 | 1264 (#1264) | §11 Profiles gains *Compaction's writer*: the target file size and the row-group size at the smallest of `write.row_group_bytes`, the target and an 8 MiB ceiling (the save rule, 64 KiB – the target, default 1 MiB, is unchanged; DuckDB's native 122,880-row group limit). §11 Maintenance runs, *The rewrite*: DuckDB `COPY` writes the outputs (zstd, field ids, insertion order preserved, a fresh directory per group, never overwriting) and `RETURN_STATS` gives the metrics, turned into Iceberg data files under the table's metrics configuration; dictionary-encoded eligible chunks carry the default bloom filter. *The deadline*: stopped inside the `COPY`. A temporary scoped S3 secret preserves literal input keys (#1271). The wide-row run completed at 600,000 rows and ran out of memory at 900,000 (#1272). |
| 2026-12-12 | v1.41 | 971 (#971) | §1 `sort_field_ids`: an approximate `DECIMAL` is admitted as a sort column (the temporary refusal is lifted; `BINARY` stays `unsupported_type`). §7, *Files are written in the table's order*: a floating-point sort column is ordered as Iceberg orders it, `-0.0` before `+0.0` and `NaN` last, with signed zeros and `NaN` kept bit for bit; compaction orders the same way. |
| 2026-12-10 | v1.40 | 1229 (#1229) | §7, *Files are written in the table's order*: the sentence about a scan that ended short is removed with #994's guard. On the pinned driver (2.0.1.0) an engine error during a scan throws and fails the append. §9: the egress end-by bound states what DuckDB 2.0's retries of a throttled request do to it. |
| 2026-11-16 | v1.39 | 997 (#997, dp-lake P6 evidence, round 4) | **§6 Deliveries** gains *The shipped largest delivery and its scratch*: `max-delivery-bytes` 2GB → 1GB (owner ruling 2026-11-16), what a delivery reserves whatever its size, the compaction ceiling at the shipped values (10 GiB, 0 before) and what #997's control observed beside two deliveries, the refusal of a delivery above the limit (code, stage, timing), raising `max-delivery-bytes` with `scratch-bytes` (the measured 2 GiB example, #1013, #1021), and #1024. |
| 2026-11-16 | v1.38 | 997 (#997, dp-lake P6 evidence) | **§11 Compaction** gains *What compaction did to reads, measured once*: the object-store read test's files read before and after compaction on two synthetic tables, with its limits. |
| 2026-11-15 | v1.37 | 994 (#994) | §7, *Files are written in the table's order*: one sentence — a managed append whose scan ended short reports `lake.append.failed` with the staging cause `pipeline.staging.result_incomplete` (TEMPORARY, with #994's guard). |
| 2026-11-14 | v1.36 | #969 merge review F1 | **§11 Compaction:** due work is decided by its positive declaration and current candidates; a refused scratch reservation is `capacity` / `scratch_refused`, with nothing opened or rewritten. |
| 2026-11-14 | v1.35 | 969 (#969, dp-lake P6) — renumbered at the spec merge after #963's v1.32, #962's v1.33 and #964's v1.34 | **§11 Maintenance runs** gains *Compaction*: the one candidate rule shared with the planner, the declaration and the due check, the rewrite group (one partition of one spec, the need of a small in-order file, oldest first, re-planned before each group), the rewrite (sorted by field id in the run's trusted scratch database, written before the lease, one `RewriteFiles` commit, nothing deleted), the whole-run limit and the limit now, `capacity` and its three remedies, the deadline, and the run row's compaction keys. The section's opening names compaction among the landed parts. |
| 2026-11-14 | v1.34 | 964 (#964, dp-lake P6) | **§10 Removal and cleanup** gains *The storage breakdown*: one inventory per cleanup from its own listing and walk, six rows in first-fit order (DP's own records, table metadata, current, held by history, held by keep rules, not referenced), what "held by keep rules" means, one time per inventory (as old as the last cleanup), replaced per cleanup, "not measured yet", and the totals check. |
| 2026-11-14 | v1.33 | 962 (#962, dp-lake P6) — renumbered at the spec merge after #963's v1.32 | **§10 Removal and cleanup** gains its callers: *What a cleanup does, in order* (mode check, fresh load, keeps first, expiry over the deployment window's floor with Iceberg's deletes handed to the remover, the listing time and the orphan pass, the observer, the release; a never-published table's `not_applicable` floor), *How a cleanup ends* (one row per ending; only a completed pass resets the interval; `lake.maintenance.cleanup_incomplete` with reason `mode` or `delete_failed`; the figures on the run row and in `lake.cleanup.stopped`), *What is never deleted*, and *Purge deletion, and when it is finished* (the part's own re-check, the stamp only on *finished*). Replaces "No production code calls the remover yet". |
| 2026-11-14 | v1.32 | 963 (#963, dp-lake P6) | **§11 Maintenance runs** gains the manifest rewrite: the part `manifest_rewrite` (second, no scratch, `active` and `deprecated`), due by the manifest count and held only by the compaction pause, the candidate rule (data manifests under half the target, two per spec), due with nothing to fold, the one commit and what it leaves unchanged, the replaced manifests left for the remover, `folded` and the counts on the run row, the lease measurement. The section's opening no longer says no part is registered. |
| 2026-11-14 | v1.31 | 959 (#959, dp-lake P6) — renumbered at the spec merge after #961's v1.28, #960's v1.29 and #968's v1.30 | **§11 Maintenance runs** gains the planner: the recurring `lake-maintenance-planner` task and its four keys; measuring from the manifests on the planner's own readers (abandoned reads retired before their stamp, their limit, the client built inside the read, one winner per attempt, the stamp fence); stale figures and the measured-first rule; daily usage and growth; the due function, the one run-history statement, the gate shared with the worker, and the ranked enqueue; the figures read method. |
| 2026-11-14 | v1.30 | 968 (#968, dp-lake P6) — renumbered at the spec merge after #961's v1.28 and #960's v1.29 | §7: on a table with sort columns the append's writing scan is ordered by the sort columns (ascending, nulls first) and every file is stamped with the table's order, from one value; an unsupplied optional sort column is skipped; a legacy table keeps arrival order and the unsorted stamp; a sort that does not fit the scratch reservation fails with `pipeline.staging.scratch_limit_exceeded` (ledger `FAILED`, phase `publish`, that code), a memory-limit failure stays `lake.append.failed` with its staging code in the ledger; a string sort column is compared by code points whatever its collation (round 2). Replaces #935's "files stay stamped unsorted". |
| 2026-11-14 | v1.29 | 960 (#960, dp-lake P6) — renumbered at the spec merge after #961's v1.28 | **§11 Profiles** gains *Keep rules*: the computed `dp-keep-` tag names, the period's end in the profile's current zone, the kept snapshot proved by the snapshot log alone ("not kept: history not available"), the keep's end and the tag's maximum age, reconcile by name (a changed zone moves ends, never snapshots; a reopened period's tag stands), what is never touched (branches, `main`, `dp-hold-`; "not kept: name taken by a branch"), and the one commit. |
| 2026-11-14 | v1.28 | 961 (#961, dp-lake P6) | §11 **Profiles** gains **Lateness**: what the three `reporting.*` values mean — the median gap of a feed's last published deliveries, late beyond the factor (exactly at it is on time), "not enough deliveries to say" under the minimum or at a zero median, each feed on its own, every feed of the ledger listed, a deprecated, archived or purged table never flagged; computed when asked by `LakeFeedLateness.forTable` (profile first, then one ledger statement on the catalog's clock), served by V62's index. No route, tool or screen yet (P8). |
| 2026-11-14 | v1.27 | 956 (#956, dp-lake P6) — renumbered at the spec merge after #957's v1.26 | New **§11 Profiles**: the profile table and its two built-ins, the start-up seed of `production` from the two `maintenance.*` keys, the closed key list with its rules (incl. `retention.keep`'s two limits and the three `reporting.*` keys), what is not in a profile, the service changes and their audit, the two pause keys left on the table, the append writer reading the profile at each append, and the tuning-source guard with its limits (rule (b) sees a numeric constant whatever the case of its name, and a fully qualified top-level read); a fractional value that rounds onto its bound is refused. §1 "Not in the body": the table's tuning is its profile; `policy_json` holds only the pause keys. |
| 2026-11-14 | v1.26 | 957 (#957) — renumbered at the spec merge after #958's v1.25 | New **§11 Maintenance runs** (§10 at the lane's base; #958's §10 landed first): one `lake-maintenance` task per table; the admission order (permission and mode, slot, declarations, scratch, one-statement run row, settlement, parts); the run's deadline on every lease; `busy` and `deadline` end the run; nothing concluded from an abandoned row; threads ≥ maintenance slots + 2. |
| 2026-11-14 | v1.25 | 958 (#958) | New §10 **Removal and cleanup**: the remover's two passes (orphans, purge), their fixed order, the reachable set, the candidates and hints, the `dp/` rule and its two marker cases, the clock-skew probe (`lake.maintenance.clock_skew`), the purge answer, what counts as deleted, and the result (inventory and visits). No production caller before 962; no configuration key or migration. |
| 2026-11-13 | v1.24 | 967 (#967) — renumbered at the spec sync after #935's v1.23 | §1 `partition` row and §7: the append's first scan refuses a value a numeric `truncate[N]` partition cannot hold (`lake.append.partition_value_out_of_range`, counts per partition field, never a value), after a required-null refusal and before any file is written; the definition stays valid. Temporary until apache/iceberg 17027 (decimal) and 13105 (int, long). |
| 2026-11-13 | v1.23 | 935 (#935) — renumbered at the spec sync after #939's v1.22 | §1: the body's fourth key, `sort_field_ids` (1–4 field ids, required before the first release, refused for `BINARY` and, for now, the approximate `DECIMAL`), fixed by the table's first release ever, also after its discard (`locked`); a legacy keyless table stays unsorted; the order (ascending, nulls first) is written to Iceberg at creation with one `write.metadata.metrics.column.<name>` = `truncate(16)` property per sort column. §2: a release is refused `invalid_body` when its stored draft breaks the sort-column rule. §4: S includes the sort order; changing the sort columns is breaking, a sort order changed outside DP is drift whose exit is to put it back. §7: files stay stamped unsorted on a sorted table (dp-lake record §11a call 36). |
| 2026-11-13 | v1.22 | 939 (#939) | §8: the protection stamp is `now()` plus `datapipelines.lake.retention.protection-days`, no longer `lake_control.protection_interval`, which the normal-mode sweep keeps equal to the setting (a write only when they differ, `lake.settle.protection_window_aligned`); a stamped deadline is never changed. The budget is checked before each of the protection step's two statements; the 16 s overrun and the 31 s wall clock are unchanged. No migration. |
| 2026-11-13 | v1.21 | 878 (#878) — renumbered at merge after #814's v1.20 | §3 and §7: every catalog connection carries pgjdbc's `socketTimeout` = `catalog.statement-timeout-seconds` + 5 s, read back before use; against a server that never answers a statement ends at that bound alone with `08006` (no cancel is sent: the catalog sets no `queryTimeout`), and opening ends with `08001` within B (`sslmode=disable`) or `min(sslResponseTimeout, B) + B` (default `prefer`). States what each apply and publication step leaves (pending, applying, FAILED, UNKNOWN), that nothing is replayed, and the URL settings refused when a session opens. |
| 2026-11-13 | v1.20 | 814 (#814) | §2: discard writes `lake.definition.discarded` and purge-draft `lake.definition.draft_purged` in their own transactions (both verbs now take the acting user and `via`); an audit failure rolls the step back, a refusal writes no row (dp-lake record §12, erratum 2026-11-12). |
| 2026-11-13 | v1.19 | 822 (#822) | §3: every failure of an apply step is returned as the attempt's outcome, never thrown after a release's landing: `pending` before the commit, unknown (left for a verify) from the commit on or when the row could not be stamped; a failed lease release or table session close keeps the outcome; a failed namespace session close ends the attempt `pending`. The state table's `pending` and unknown rows and the paragraph (now "An unclassified failure at any step") say so; the #822 sentence goes. |
| 2026-11-08 | v1.18 | 866 (#866) | §8: the abandoned metadata read's conditional stalled-store network-wait envelope is derived in `SettlementObjectReadEnd.stalledReadEndByMillis` from effective connect/socket values and Iceberg's configured retry policy: four request allowances plus all body and close reads, 420 400 ms with the shipped inputs. Pins the library assumptions and states residual phases without an end-to-end timer. Corrects the v1.15 row's one-timeout claim; the measured ~62 s remains an observation. |
| 2026-11-08 | v1.17 | 858 (#858) | §8: the settlement tick's statements carry a socket bound (5 s + 5 s) through the runtime's own template, so against a server that accepts and never answers a statement ends with `08006` at max(10, 5 + 10) = 15 s; the exception for this tick is gone, and the paragraph states the limit's two assumptions and that a transaction's later statements and commit read under the bound. The conditional 16 s overrun and 31 s tick are unchanged. |
| 2026-11-08 | v1.16 | 833 (#824) managed retire ceiling | §9 "The bound.": the staleness rule's ceiling term is the managed retire ceiling (`managed-retire-ceiling-seconds`, else `node-query-timeout-max-seconds` + 30); shipped 900 + 14 + 930 + 60 = 1904 ≤ 25 200 s. |
| 2026-11-08 | v1.15 | 851 (#851) | §8: an abandoned metadata read stops itself at its next chunk, or after the store's 10-second socket timeout; the read is capped at 64 MiB of JSON after decompression; the trickle is no longer unbounded. |
| 2026-11-07 | v1.14 | 837 (#837) | §8: the sentence on what a tick cannot promise states the connection checkout's bound (10 s) and that the other jobs on `dp-scheduled` end a statement against an unresponsive server at a socket bound while this tick's statements do not yet (#858). |
| 2026-11-07 | v1.13 | #845 managed reads egress proxy | §9 "The egress proxy": the managed reads leave through a proxy that cuts each object-store connection at `reads.egress-max-age-seconds`, a hygiene bound and not a safety premise; httpfs's retries make a trickling store's reader bound (`http_retries` + 1) × max-age + slack, derived in one place (`LakeHttpBounds.egressReaderEndByMillis`) and printed at boot; the boot refusal; what the proxy sees; a temporary accommodation until duckdb-httpfs#519. The key table gains both keys. |
| 2026-11-07 | v1.12 | #818 merge review | §9 describes the now-integrated P4 projection-repair invalidation and its independent freshness-tick fallback. |
| 2026-11-06 | v1.11 | 818e (#818) | §9: reader leases pin metadata revisions through physical close; five-term staleness rule, dedicated heartbeat, expiry/orphan consumer contract and stalled-metadata residual. |
| 2026-11-05 | v1.10 | 818d (#818) | §9 "The bound.": the reaper runs on its own `dp-reaper` thread and hands each close to a close thread, so the reaper delay is 7 s; the bound and boot rule gain the reader termination (92 s, derived from the managed lake's object-store request bounds). |
| 2026-11-05 | v1.9 | 818c (#818) | §9 "The bound.": the pool reaper retires an over-age generation nobody leases from, and the bound and boot rule gain 2 × the reaper delay (260 s, derived from the scheduled jobs). |
| 2026-11-04 | v1.8 | 818b (#818) | §9: a table's state, like its snapshot, is the one the reader's generation was built with. |
| 2026-11-04 | v1.7 | 818 (#818) | New **§9 Reads**: what a reader sees per table state, when new data becomes visible (the committing-server half waits for #799), the age bound and the boot rule that keeps it inside the snapshot protection window, and the operator keys. |
| 2026-11-06 | v1.6 | 799c (#799, #843) | The settlement tick is bounded as a whole (§8): the budget is checked inside verification and the semantics repair, the Iceberg metadata read leaves the tick's thread and opens no catalog session, one lease acquire is a five-second transaction, and the stated overrun is 16 seconds, derived term by term; a stuck read defers verification for every table until it ends. |
| 2026-11-06 | v1.5 | 799b (#799) | Settlement work is bounded per tick (§8): a page of 50 deliveries per table behind an in-memory row cursor, the ten-second budget checked before every step, delivery and statement group, and a stated overrun of at most 20 seconds. A request settles only the delivery it waits on. The applying verification and semantics repair keep a separate clause (#843); the 20 seconds assume the pool hands out connections and the server answers its cancels (#837). |
| 2026-11-05 | v1.4 | 799 (#799) | Deliveries, publication and settlement (§6–§8), including sender immutability, admission and physical resource ownership, the validation barrier, effective authority, immutable recipes, opt-in redaction default false, permanent commit evidence and bounded normal-mode recovery. |
| 2026-11-04 | v1.3 | 810 merge review | §3 distinguishes the polling horizon from the final row-lock wait, which can overrun either the lease wait or the caller's deadline by one lock timeout. |
| 2026-11-04 | v1.2 | 810 (#810, #811, #812) | Drift has an exit: a definition whose shape equals the live table applies as one commit that sets only `dp.definition.version` (§2 row, §3 row, §4 rule 2). An unclassified failure of the commit step leaves the row `applying` as `lake.definition.apply_unclassified`, and the release returns that outcome (§3 row and paragraph). A lease takeover waits at most the catalog lock timeout on a lease row another transaction holds, then counts as busy (§3 "One attempt" and "Crash between commit and stamp"). |
| 2026-11-04 | v1.1 | 798 merge review | Serialize lifecycle eligibility with apply, refuse discard during any apply, require canonical partition parameters and complete JSON input; record the field-ID correction limitation (#820). |
| 2026-11-03 | v1.0 | 798 (#798) | New document: the definition body and its closed type list, the lifecycle, the apply states, the supported-change policy and the names, as dp-lake P3 built them. Not packaged in the product jar (the lake surfaces, P8, decide its audience). |

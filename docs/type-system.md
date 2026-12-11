# Type System Specification

**Status:** v1.6 (frozen contract — additive-only changes after this point)
**Owner:** datapipelines.co core
**Depends on:** none (foundational spec — other specs depend on this)
**Last updated:** 2026-12-11

---

## 1. Purpose

The Type System is the **API contract** between datapipelines.co and every client — whether that client is an agentic tool (Claude/GLM/Copilot) calling via MCP, a .NET service calling the REST API, a browser dashboard rendering results, or another pipeline reading this pipeline's output.

It defines:

1. A **canonical set of logical types** that represent the union of what any supported source database can produce.
2. **Wire encoding rules** for each logical type when serialized to JSON.
3. **Per-dialect source-to-canonical mappings** for every supported database (PG, Oracle, MSSQL, MySQL, H2, DuckDB, SQLite).
4. **H2 staging type mappings** for the in-memory staging layer.
5. The **schema envelope structure** that travels with every result set.

The canonical types are deliberately small (11 types) and **versioned with an additive-only stability promise** ([§9](#9-stability-promise)). Clients build against this contract; churn breaks them.

---

## 2. Design Principles

1. **Generic over specialized.** Collapse types whose distinctions are academic for the analytics/federated-query use case (e.g., REAL/DOUBLE collapse into DECIMAL with their representable precision).
2. **Type name is the wire contract.** The presence of `BIG` in a type name (`BIGINTEGER`, `BIGDECIMAL`) signals "serializes as JSON string because the value space exceeds IEEE 754 double safe range." Clients switching on type name know what to expect on the wire without consulting additional metadata.
3. **Lossless where loss matters, pragmatic elsewhere.** Numeric precision is preserved for types that exceed IEEE 754 (BIG*). Approximate numerics (REAL/DOUBLE) collapse to DECIMAL with their representable precision because they were never exact to begin with — false precision is not a virtue.
4. **Mapping by type and precision, never by value.** A DECIMAL(18,2) column serializes as BIGDECIMAL → string, even if every actual value would fit in a double. Wire format is stable per-column, declared once in the schema, joins and parsers do not break.
5. **Source-timezone normalization.** All timestamp-bearing types normalize to UTC on ingest. The canonical type system has no notion of "TIMESTAMP WITH source TIME ZONE" — UTC is the canonical zone.
6. **Additive-only evolution.** Types and rules never removed or renamed; new types added under new version bumps. Clients coded against v1 will continue to work against vN. The full promise is stated in [§9 Stability Promise](#9-stability-promise); its client-side counterpart is the unknown-field rule in [§7.1](#71-column-descriptor-json-schema) — clients MUST ignore fields they do not recognize.

---

## 3. Canonical Types (v1)

The canonical type set is **11 types**.

| LogicalType | Wire | Description | Boundary |
|---|---|---|---|
| `NULL` | `null` | Column contains only NULL values; type could not be inferred. | — |
| `BOOLEAN` | `boolean` | Two-valued logic: `true` / `false` / `null`. | — |
| `INTEGER` | `number` | Exact integer fitting in int32 (≤ 2^31 − 1, ~2.1 × 10^9). | int32 and smaller |
| `BIGINTEGER` | `string` | Exact integer up to int64 (≤ 2^63 − 1, ~9.2 × 10^18). Exceeds IEEE 754 double safe integer range (2^53 − 1). | int64 |
| `DECIMAL(p, s?)` | `number` | Exact numeric with precision ≤ 15. Scale is required for exact-numeric origins, omitted for approximate-numeric origins. | precision ≤ 15 |
| `BIGDECIMAL(p, s)` | `string` | Exact numeric with precision > 15. Scale is declared when the source declares a precision. Precision and scale are **omitted** together when the source numeric is unsized (unbounded precision, unknown scale — see [§4](#4-precision-and-scale-semantics)). | precision > 15 or unsized |
| `STRING` | `string` | Variable-length text. Includes source JSON/JSONB, XML, enums, UUIDs, intervals, geospatial WKT, and any type without a clean canonical mapping. | — |
| `BINARY` | `string` (base64) | Variable-length bytes. | — |
| `DATE` | `string` (ISO 8601 date) | Calendar date, no time component. | — |
| `TIME` | `string` (ISO 8601 time) | Time of day, no date component. No timezone (timezone-of-day is a non-concept). | — |
| `TIMESTAMP` | `string` (ISO 8601 datetime, UTC) | Date and time, normalized to UTC on ingest. Always carries `Z` suffix. | — |

### 3.1 Wire encoding summary

```
number    → INTEGER, DECIMAL(p,s) where p ≤ 15
string    → BIGINTEGER, BIGDECIMAL(p,s) where p > 15, STRING, BINARY, DATE, TIME, TIMESTAMP
boolean   → BOOLEAN
null      → NULL
```

### 3.2 Why INTEGER/BIGINTEGER are split, not collapsed

JS `Number.MAX_SAFE_INTEGER` = 2^53 − 1. Int32 max = 2^31 − 1. Int64 max = 2^63 − 1.

- Integer types whose entire value space fits in double-safe range (≤ 2^53 − 1) serialize as JSON number.
- Integer types whose value space exceeds double-safe range (> 2^53 − 1) serialize as JSON string.

In practice, no source database has a type in the 2^31 to 2^53 range — they have either int32 or int64. So the boundary collapses cleanly: int32-and-smaller → INTEGER (number); int64 → BIGINTEGER (string).

### 3.3 Why DECIMAL/BIGDECIMAL are split at precision 15

IEEE 754 double holds ~15–17 significant decimal digits. Conservative threshold is 15 (round down for safety margin).

- DECIMAL with precision ≤ 15 → all values in the column's value space are losslessly representable as double → JSON number.
- DECIMAL with precision > 15 → some values lose precision in double → JSON string.

### 3.4 Why REAL/DOUBLE collapse into DECIMAL

Approximate numerics (REAL/FLOAT/DOUBLE) are IEEE 754 floats — by definition not exact. Treating them as DECIMAL with their representable precision is honest:

- REAL (float32, ~7 sig digits) → `DECIMAL(7)` (no scale — scale is meaningless for approximate)
- DOUBLE (float64, ~15 sig digits) → `DECIMAL(15)` (no scale)

The schema marks these by **omitting the scale field**: `{type: "DECIMAL", precision: 15}`. Exact-numeric DECIMALs always include scale: `{type: "DECIMAL", precision: 15, scale: 4}`.

This collapses the type system (no separate REAL/DOUBLE) without losing meaningful information — clients that need to know "this was approximate" infer it from the absent scale field.

### 3.5 Egress serialization rules (normative)

These rules fix the exact bytes a client receives. They apply to every egress path uniformly — SSE `data_ready` payloads, the REST result cursor, and MCP tool results.

1. **`TIMESTAMP`** — ISO 8601 with a literal `Z` suffix and **exactly 6 fractional digits** (microseconds), zero-padded: `"2026-08-05T19:30:00.123456Z"`, `"2026-08-05T19:30:00.000000Z"`. Never fewer digits, never more; sub-microsecond source precision is truncated (not rounded up) at ingest. Fixed width means clients can parse and sort lexicographically.
2. **`TIME`** — ISO 8601 time-of-day with **exactly 6 fractional digits**, zero-padded, and **no** zone designator: `"14:30:00.123456"`, `"00:00:00.000000"`.
3. **`DATE`** — ISO 8601 calendar date, no time component, no zone: `"2026-08-05"`.
4. **`BINARY`** — **standard** base64 as defined by [RFC 4648 §4](https://www.rfc-editor.org/rfc/rfc4648#section-4), **with** `=` padding. The URL-safe alphabet (RFC 4648 §5, `-`/`_`) is **not** used, and the encoded string carries no line breaks and no `data:` prefix.
5. **`BIGINTEGER` / `BIGDECIMAL`** — JSON string holding the plain decimal representation; no exponent notation, no thousands separators. `BIGDECIMAL` preserves the source's trailing zeros to its declared scale (`"12345.60"`, not `"12345.6"`); an exact-unsized `BIGDECIMAL` (scale omitted, §4) renders each value with the value's own scale.
6. **`NULL` values** — a NULL in any column serializes as JSON `null`, regardless of the column's canonical type.

---

## 4. Precision and Scale Semantics

| Source kind | Precision | Scale | Example schema entry |
|---|---|---|---|
| Exact numeric (`NUMERIC(p,s)`, `DECIMAL(p,s)`) | from source metadata | from source metadata | `{"type": "DECIMAL", "precision": 12, "scale": 2}` (p ≤ 15) or `{"type": "BIGDECIMAL", "precision": 20, "scale": 4}` (p > 15) |
| Approximate numeric (`REAL`, `FLOAT`, `DOUBLE`) | fixed by source bit-width (7 or 15) | **omitted** | `{"type": "DECIMAL", "precision": 7}` or `{"type": "DECIMAL", "precision": 15}` |
| Money/currency (e.g., PG `money`, MSSQL `money`) | from source (PG money = 19, MSSQL money = 19, smallmoney = 10) | from source (PG = 2, MSSQL = 4) | `{"type": "BIGDECIMAL", "precision": 19, "scale": 2}` |
| Unsized exact numeric (`numeric` / `decimal` in PG with no precision, Oracle `NUMBER` with no precision, **or any exact-numeric expression whose typmod the engine drops** — `SUM(fare)`, `AVG(fare)`, `fare/2`) | **omitted** (= unbounded) | **omitted** (= unknown) | `{"type": "BIGDECIMAL"}` |

**Omitted precision on BIGDECIMAL means unbounded; omitted scale on BIGDECIMAL means unknown (normative).** There is exactly **one** rule for an unsized source numeric (today: PostgreSQL `numeric`/`decimal` declared without precision, Oracle `NUMBER` declared without precision, and any exact-numeric expression that carries no typmod): the envelope reports **`BIGDECIMAL` with both the `precision` and `scale` fields omitted**. Omitted precision is normative shorthand for "the source declares no precision limit; assume unbounded"; omitted scale is normative shorthand for "the source declares no scale; every value carries its own."

- The envelope never reports a synthetic ceiling for this case — neither PostgreSQL's internal maximum digit count nor another dialect's storage maximum may be substituted. A fabricated bound would be a lie about the source column and would break clients that size their local decimal buffers from it. (Oracle's 38 digits for a bare `NUMBER` is Oracle's *storage maximum*, not a declared bound — and ojdbc reports scale `−127` for that column, its scale-unspecified marker, while typmod-less Oracle expressions report scale `0`; both mean *unknown*. Measured 2026-09-08, Oracle 21c XE.)
- **`scale` is omitted, not `0` (adjudicated 2026-09-08, defect 100).** The driver reports scale `0` for *unknown* when the typmod is gone — pgjdbc reports `precision=0 scale=0` for `SUM(fare)` over a `NUMERIC(10,2)` column. Declaring `scale: 0` asserts "integer", and the first exact store enforced that lie: H2 staged the column as `DECIMAL(100000, 0)` and every fractional cent was truncated on insert (the live `nyc/mobility` `borough_od_matrix`, `airport_access_by_borough` and `weather_sensitivity_by_borough` pipelines returned whole-dollar totals until this fix — and `mobility_briefing`, which composes `borough_od_matrix`, inherited the truncation). The BIGDECIMAL wire contract — a JSON string carrying the exact decimal — is unchanged: each value renders with its own scale.
- Clients that need a bound must impose their own (or `CAST` in the source query — the readable contract, e.g. `SUM(x)::NUMERIC(14,2)`). Staging applies its own ceiling separately: see the H2 overflow policy in [§6](#6-h2-staging-type-mapping-canonical--h2) and the DuckDB one in [§6a](#6a-duckdb-staging-type-mapping-canonical--duckdb), which refuses an unsized numeric outright.
- **Defensive generalization (2026-08-08):** ANY driver reporting precision ≤ 0 on an exact numeric takes this same unbounded encoding (`BIGDECIMAL`, precision omitted) — a `DECIMAL(0)` descriptor would violate §7.1's `minimum: 1`, and throwing on a driver quirk would violate §8.2's never-fail rule. Written for PG; applies everywhere the situation arises.

### 4.1 Why scale is omitted for approximate numerics

Approximate numerics have variable scale per value: `3.14` and `6.022e23` are both valid doubles, with zero and many fractional digits respectively. Declaring a fixed scale would be a lie. Clients consuming a DECIMAL without scale should treat it as "IEEE 754 double rendered as JSON number; do not assume fixed fractional digits."

### 4.2 H2 staging behavior for approximate numerics

Staging in H2 uses H2's native `DOUBLE` type for approximate-numeric origins (lossless round-trip), not `DECIMAL(p, ?)`. The canonical label `DECIMAL(15)` is the API contract; the H2 storage choice is internal and invisible to clients.

**Approximate precision is not preserved across staging (adjudicated 2026-08-08).** A single-precision origin (`DECIMAL(7)`) that passes through tempdb reads back as `DECIMAL(15)` — H2 `DOUBLE` metadata cannot distinguish the two. The same source column therefore advertises `DECIMAL(7)` when read directly and `DECIMAL(15)` after staging. This widening is accepted: the value is approximate by definition, scale stays omitted either way, and widening is the safe direction for clients sizing buffers — treat any approximate `DECIMAL` as "≤ 15 representable digits".

---

## 5. Source-to-Canonical Mapping Tables

Each supported source dialect has a deterministic mapping from JDBC `java.sql.Types` + column metadata (precision, scale, type name) to a canonical LogicalType. Mappings are mechanical and exhaustive — every JDBC type in each dialect maps to exactly one canonical type.

### 5.1 PostgreSQL

| PG type | JDBC type code | Canonical | Notes |
|---|---|---|---|
| `int2`, `smallint`, `int2vector` | `SMALLINT` (5) | `INTEGER` | |
| `int4`, `integer`, `int`, `serial` | `INTEGER` (4) | `INTEGER` | |
| `int8`, `bigint`, `bigserial` | `BIGINT` (-5) | `BIGINTEGER` | |
| `real`, `float4` | `REAL` (7) | `DECIMAL(7)` | no scale |
| `float8`, `double precision`, `double` | `DOUBLE` (8) | `DECIMAL(15)` | no scale |
| `numeric`, `decimal` (no precision, or expression with no typmod) | `NUMERIC` (2) | `BIGDECIMAL`, **precision and scale omitted** | PG reports `precision=0 scale=0` for "unknown" — both keys are omitted, never declared 0 (§4) |
| `numeric(p,s)`, `decimal(p,s)` (p ≤ 15) | `NUMERIC` (2) | `DECIMAL(p, s)` | |
| `numeric(p,s)`, `decimal(p,s)` (p > 15) | `NUMERIC` (2) | `BIGDECIMAL(p, s)` | |
| `money` | — | `BIGDECIMAL(19, 2)` | PG fixed at 19,2 |
| `boolean`, `bool` | `BIT` / `BOOLEAN` (-7 / 16) | `BOOLEAN` | |
| `char`, `bpchar`, `character` | `CHAR` (1) | `STRING` | |
| `varchar`, `character varying` | `VARCHAR` (12) | `STRING` | |
| `text` | `VARCHAR` (12) | `STRING` | |
| `bytea` | `BINARY` (-2) | `BINARY` | |
| `uuid` | `OTHER` (1111) | `STRING` | canonical UUID text form |
| `json`, `jsonb` | `OTHER` (1111) | `STRING` | JSON-serialized |
| `xml` | `OTHER` (1111) | `STRING` | |
| `date` | `DATE` (91) | `DATE` | |
| `time`, `timetz` | `TIME` (92) | `TIME` | TZ info dropped (TIME has no canonical TZ) |
| `timestamp` | `TIMESTAMP` (93) | `TIMESTAMP` | normalized to UTC |
| `timestamptz` | `TIMESTAMP_WITH_TIMEZONE` (2014) | `TIMESTAMP` | normalized to UTC |
| `interval` (all variants) | `OTHER` (1111) | `STRING` | PG interval format string |
| `bit(n)`, `varbit(n)` | `BIT` / `VARCHAR` | `STRING` | bit-string text representation |
| `enum` types | `OTHER` (1111) | `STRING` | enum label |
| `array` types | `ARRAY` (2003) | `STRING` | serialized representation |
| `oid`, system integers | `BIGINT` | `BIGINTEGER` | |
| geometric / network types | `OTHER` (1111) | `STRING` | WKT / text form |

### 5.2 Oracle

Oracle has significant quirks; the **most important gotcha is that Oracle's `DATE` type stores both date AND time** — it is semantically a TIMESTAMP, not a DATE. Our mapper reflects this.

| Oracle type | JDBC type code | Canonical | Notes |
|---|---|---|---|
| `NUMBER(p)` or `NUMBER(p,0)` or `INTEGER` (Oracle pseudo-type), `INT`, `SMALLINT` (p ≤ 9, scale = 0) | `INTEGER` / `NUMERIC` | `INTEGER` | fits int32 |
| `NUMBER(p)` or `NUMBER(p,0)` (9 < p ≤ 18, scale = 0) | `NUMERIC` | `BIGINTEGER` | fits int64 |
| `NUMBER(p)` or `NUMBER(p,0)` (p > 18, scale = 0) | `NUMERIC` | `BIGDECIMAL(p, 0)` | exceeds int64 |
| `NUMBER(p,s)` (s > 0, p ≤ 15) | `NUMERIC` (2) | `DECIMAL(p, s)` | |
| `NUMBER(p,s)` (s > 0, p > 15) | `NUMERIC` (2) | `BIGDECIMAL(p, s)` | |
| `NUMBER` (no precision/scale, or typmod-less expression) | `NUMERIC` (2) | `BIGDECIMAL`, precision and scale omitted | bare NUMBER reports scale −127 (scale-unspecified), expressions report scale 0 — both mean *unknown* (§4); measured 2026-09-08 |
| `FLOAT(p)` (Oracle's FLOAT — p in binary bits, 1-126) | `FLOAT` (6) | `DECIMAL(15)` | treated as double-precision |
| `BINARY_FLOAT` | `REAL` (7) | `DECIMAL(7)` | no scale |
| `BINARY_DOUBLE` | `DOUBLE` (8) | `DECIMAL(15)` | no scale |
| `DATE` (Oracle DATE has time component!) | `TIMESTAMP` (93) — some driver versions report `DATE` (91) | `TIMESTAMP` | **Gotcha**: not a DATE, whichever JDBC code the driver reports — the §5.2 policy is unconditional and canonical `DATE` is unreachable from Oracle |
| `TIMESTAMP` | `TIMESTAMP` (93) | `TIMESTAMP` | normalized to UTC |
| `TIMESTAMP WITH TIME ZONE` | `TIMESTAMP_WITH_TIMEZONE` (2014) | `TIMESTAMP` | normalized to UTC |
| `TIMESTAMP WITH LOCAL TIME ZONE` | `TIMESTAMP_WITH_TIMEZONE` (2014) | `TIMESTAMP` | normalized to UTC |
| `INTERVAL YEAR TO MONTH` | `OTHER` (1111) | `STRING` | |
| `INTERVAL DAY TO SECOND` | `OTHER` (1111) | `STRING` | |
| `CHAR`, `NCHAR` | `CHAR` (1) | `STRING` | |
| `VARCHAR2`, `NVARCHAR2` | `VARCHAR` (12) | `STRING` | |
| `CLOB`, `NCLOB`, `LONG` | `LONGVARCHAR` / `CLOB` | `STRING` | |
| `BLOB`, `RAW`, `LONG RAW`, `BFILE` | `LONGVARBINARY` / `BLOB` | `BINARY` | |
| `ROWID`, `UROWID` | `ROWID` | `STRING` | |
| `XMLType` | `STRUCT` / `OTHER` | `STRING` | serialized XML |
| `BOOLEAN` (23c+ only) | `BOOLEAN` (16) | `BOOLEAN` | rare; PL/SQL-only before 23c |

**Oracle `DATE` gotcha — explicit policy:** Oracle's `DATE` type stores both date and time-of-day (no fractional seconds). Mapping it to canonical `DATE` would silently truncate the time component — a data-loss bug. **The mapper always maps Oracle `DATE` → canonical `TIMESTAMP`.** If a source table truly has date-only data in an Oracle `DATE` column, the canonical `TIMESTAMP` value will simply carry `T00:00:00Z`. This is honest and lossless.

**`NUMBER(1)` is NOT auto-promoted to BOOLEAN.** Some frameworks infer boolean from `NUMBER(1)`. We do not — that's heuristic and lossy of intent. `NUMBER(1)` → `INTEGER`.

### 5.3 Microsoft SQL Server

| MSSQL type | JDBC type code | Canonical | Notes |
|---|---|---|---|
| `bit` | `BIT` (-7) | `BOOLEAN` | semantically boolean (0/1/null) |
| `tinyint` | `TINYINT` (-6) | `INTEGER` | unsigned 8-bit (0-255) |
| `smallint` | `SMALLINT` (5) | `INTEGER` | |
| `int`, `integer` | `INTEGER` (4) | `INTEGER` | |
| `bigint` | `BIGINT` (-5) | `BIGINTEGER` | |
| `decimal(p,s)`, `numeric(p,s)` (p ≤ 15) | `DECIMAL` / `NUMERIC` (3 / 2) | `DECIMAL(p, s)` | |
| `decimal(p,s)`, `numeric(p,s)` (p > 15) | `DECIMAL` / `NUMERIC` | `BIGDECIMAL(p, s)` | |
| `money` | — | `BIGDECIMAL(19, 4)` | MSSQL fixed at 19,4 |
| `smallmoney` | — | `DECIMAL(10, 4)` | MSSQL fixed at 10,4 |
| `real` | `REAL` (7) | `DECIMAL(7)` | no scale |
| `float(p)` (p ≤ 24) | `FLOAT` (6) | `DECIMAL(7)` | single-precision |
| `float(p)` (24 < p ≤ 53) | `FLOAT` (6) | `DECIMAL(15)` | double-precision |
| `float` (no p, defaults to 53) | `FLOAT` (6) | `DECIMAL(15)` | |
| `date` | `DATE` (91) | `DATE` | |
| `time` | `TIME` (92) | `TIME` | |
| `datetime`, `datetime2`, `smalldatetime` | `TIMESTAMP` (93) | `TIMESTAMP` | normalized to UTC |
| `datetimeoffset` | `TIMESTAMP_WITH_TIMEZONE` (2014) | `TIMESTAMP` | normalized to UTC |
| `char`, `nchar` | `CHAR` (1) | `STRING` | |
| `varchar`, `nvarchar` | `VARCHAR` (12) | `STRING` | |
| `text`, `ntext` | `LONGVARCHAR` | `STRING` | deprecated in MSSQL but still mapped |
| `binary`, `varbinary` | `BINARY` / `VARBINARY` | `BINARY` | |
| `image` | `LONGVARBINARY` | `BINARY` | deprecated but mapped |
| `uniqueidentifier` | `CHAR` (1) | `STRING` | UUID canonical form |
| `xml` | `LONGVARCHAR` / `SQLXML` | `STRING` | serialized XML |
| `sql_variant` | `OTHER` (1111) | `STRING` | heterogeneous — see note |

**`sql_variant` policy:** MSSQL's `sql_variant` can hold values of different types per row. The mapper cannot pick a single canonical type per column. Policy: map to `STRING`, serialize each value via its underlying type's toString, and emit a warning in the response (`warnings` array — see Response Envelope spec). Pipeline authors should `CAST` sql_variant values to a concrete type in their source query template.

### 5.4 MySQL / MariaDB

MySQL's `BOOLEAN` is an alias for `TINYINT(1)`. The JDBC driver reports the column type — we map by what the driver reports, not by declared name.

| MySQL type | JDBC type code | Canonical | Notes |
|---|---|---|---|
| `boolean`, `bool`, `tinyint(1)` (when JDBC reports `BIT`/`BOOLEAN`) | `BIT` (-7) / `BOOLEAN` (16) | `BOOLEAN` | driver-dependent |
| `tinyint` (signed 8-bit, NOT reported as BOOLEAN) | `TINYINT` (-6) | `INTEGER` | |
| `smallint` | `SMALLINT` (5) | `INTEGER` | |
| `mediumint` | `INTEGER` (4) | `INTEGER` | 24-bit |
| `int`, `integer` | `INTEGER` (4) | `INTEGER` | |
| `bigint` | `BIGINT` (-5) | `BIGINTEGER` | |
| `decimal(p,s)`, `numeric(p,s)` (p ≤ 15) | `DECIMAL` (3) | `DECIMAL(p, s)` | |
| `decimal(p,s)`, `numeric(p,s)` (p > 15) | `DECIMAL` (3) | `BIGDECIMAL(p, s)` | |
| `float` | `REAL` (7) | `DECIMAL(7)` | no scale |
| `double`, `double precision`, `real` | `DOUBLE` (8) | `DECIMAL(15)` | no scale |
| `date` | `DATE` (91) | `DATE` | |
| `time` (with optional fractional seconds, fsp) | `TIME` (92) | `TIME` | fractional seconds preserved in ISO string |
| `datetime`, `timestamp` | `TIMESTAMP` (93) | `TIMESTAMP` | normalized to UTC |
| `year(2)`, `year(4)` | `INTEGER` / `DATE` | `INTEGER` | 4-digit year as integer |
| `char` | `CHAR` (1) | `STRING` | |
| `varchar` | `VARCHAR` (12) | `STRING` | |
| `tinytext`, `text`, `mediumtext`, `longtext` | `LONGVARCHAR` (-1) | `STRING` | |
| `enum`, `set` | `CHAR` / `VARCHAR` | `STRING` | enum/set label |
| `binary`, `varbinary` | `BINARY` (-2) / `VARBINARY` (-3) | `BINARY` | |
| `tinyblob`, `blob`, `mediumblob`, `longblob` | `LONGVARBINARY` (-4) | `BINARY` | |
| `bit(n)` (n > 1) | `BIT` (-7) | `BINARY` | bit-string, binary representation |
| `json` | `LONGVARCHAR` (-1) | `STRING` | JSON-serialized |
| geometry types | `BINARY` (-2) | `STRING` | WKT representation; v1 fallback |

### 5.5 H2 (staging layer — used internally)

H2 is the staging database. We map H2 → canonical when reading back from staging for the OUTPUT node.

| H2 type | Canonical | Notes |
|---|---|---|
| `TINYINT`, `SMALLINT`, `INTEGER`, `INT`, `MEDIUMINT` | `INTEGER` | |
| `BIGINT` | `BIGINTEGER` | |
| `NUMERIC(p,s)`, `DECIMAL(p,s)` (p ≤ 15) | `DECIMAL(p, s)` | |
| `NUMERIC(p,s)`, `DECIMAL(p,s)` (p > 15) | `BIGDECIMAL(p, s)` | |
| `DECFLOAT` (any precision) | `BIGDECIMAL`, precision and scale omitted | exact, arbitrary-scale; the declared precision counts digits, scale is genuinely undeclared (§4) |
| `REAL` | `DECIMAL(7)` | no scale |
| `DOUBLE`, `DOUBLE PRECISION`, `FLOAT` | `DECIMAL(15)` | no scale (H2 FLOAT aliases DOUBLE) |
| `BOOLEAN`, `BOOL`, `BIT`, `TRUE`, `FALSE` | `BOOLEAN` | |
| `DATE` | `DATE` | |
| `TIME`, `TIME WITHOUT TIME ZONE` | `TIME` | |
| `TIMESTAMP`, `TIMESTAMP WITHOUT TIME ZONE` | `TIMESTAMP` | |
| `TIMESTAMP WITH TIME ZONE` | `TIMESTAMP` | normalized to UTC |
| `VARCHAR`, `VARCHAR_IGNORECASE`, `CHAR`, `CHARACTER`, `CLOB`, `TEXT`, `STRING`, `LONGVARCHAR` | `STRING` | |
| `BINARY`, `VARBINARY`, `BLOB`, `BINARY VARYING`, `LONGVARBINARY` | `BINARY` | |
| `UUID` | `STRING` | canonical UUID form |
| `JSON` | `STRING` | |
| `ENUM` | `STRING` | enum label |
| `GEOMETRY` | `STRING` | WKT |
| `INTERVAL *` (all variants) | `STRING` | interval text form |

### 5.6 DuckDB

DuckDB has 128-bit integers (`HUGEINT`) — unusual but supported.

| DuckDB type | Canonical | Notes |
|---|---|---|
| `tinyint` | `INTEGER` | signed 8-bit |
| `smallint` | `INTEGER` | signed 16-bit |
| `integer`, `int`, `signed` | `INTEGER` | signed 32-bit |
| `bigint` | `BIGINTEGER` | signed 64-bit |
| `hugeint` | `BIGDECIMAL(38, 0)` | 128-bit; no canonical INTEGER can hold it |
| `uhugeint` (unsigned 128-bit) | `BIGDECIMAL(38, 0)` | as above |
| `decimal(p,s)`, `numeric(p,s)` (p ≤ 15) | `DECIMAL(p, s)` | |
| `decimal(p,s)` (p > 15) | `BIGDECIMAL(p, s)` | DuckDB supports up to 38 |
| `float` | `DECIMAL(7)` | no scale |
| `double` | `DECIMAL(15)` | no scale |
| `boolean`, `bool`, `logical` | `BOOLEAN` | |
| `date` | `DATE` | |
| `time`, `time without time zone` | `TIME` | |
| `time with time zone` | `TIME` | TZ info dropped |
| `timestamp`, `timestamp without time zone` | `TIMESTAMP` | normalized to UTC |
| `timestamp with time zone`, `timestamptz` | `TIMESTAMP` | normalized to UTC |
| `varchar`, `char`, `text`, `string`, `bpchar` | `STRING` | |
| `blob`, `bytea`, `varbinary`, `binary` | `BINARY` | |
| `uuid` | `STRING` | |
| `json` | `STRING` | |
| `interval` | `STRING` | |
| `list`, `struct`, `map`, `union` (nested types) | `STRING` | serialized; v1 fallback |

### 5.7 SQLite

SQLite is **dynamically typed**: columns have "type affinity" (INTEGER, TEXT, BLOB, REAL, NUMERIC), not fixed types. Mapping is based on declared column type string parsing and (where possible) actual value inspection.

| SQLite declared type / affinity | Canonical | Notes |
|---|---|---|
| `INTEGER` affinity (declared type contains `INT`) | `INTEGER` | |
| `REAL` affinity (declared type contains `REAL`, `FLOA`, or `DOUB`) | `DECIMAL(15)` | no scale |
| `NUMERIC` affinity (mixed int/float) | `DECIMAL(15)` | conservative; no scale |
| `TEXT` affinity (declared type contains `CHAR`, `CLOB`, or `TEXT`) | `STRING` | |
| `BLOB` affinity — column **has** a declared type containing `BLOB` | `BINARY` | an explicit `BLOB` declaration is a real byte column |
| **No declared type at all** (SQLite assigns BLOB affinity by default) | `STRING` | untyped column; no declaration to trust, so the conservative text fallback wins over `BINARY` |

**The two BLOB-affinity rows are not in conflict — the discriminator is the declared type string, not the affinity:** a column *declared* `BLOB` (or any type whose name contains `BLOB`) maps to canonical `BINARY`; a column declared with **no type at all** (e.g. `CREATE TABLE t (c)`), which SQLite also gives BLOB affinity, maps to canonical `STRING`. Untyped SQLite columns in practice hold text, and base64-encoding text as `BINARY` would be the more damaging error. Affinity names follow the SQLite determination rules (substring match on the declared type, in order INT → CHAR/CLOB/TEXT → BLOB/none → REAL/FLOA/DOUB → NUMERIC).

**SQLite DATE/TIME/TIMESTAMP policy:** SQLite has no native temporal types. Conventions vary widely: ISO 8601 text, Unix epoch seconds (INTEGER), Unix epoch millis (INTEGER), Julian day (REAL). In v1, we map all temporal-looking columns from SQLite to `STRING` and do not attempt heuristic parsing. Pipeline authors who know their storage convention should `CAST` in their query template or post-process the result.

### 5.8 LAKE (Parquet / Iceberg through DuckDB)

`LAKE` is a distinct dialect ([Datasources §4.1](datasources.md#41-dialect-catalog)) whose engine is DuckDB, so its ingress mapping is **§5.6's, verbatim** — the same engine reporting the same `getColumns` metadata for the same JDBC type codes. `TypeMappers.forDialect(LAKE)` returns `DuckDbTypeMapper` rather than a second copy, because two identical tables are two tables to drift.

What Parquet and Iceberg add is nested types (`STRUCT`, `LIST`, `MAP`), which DuckDB reports through the same catalog. They fall under §8.2's unknown-type policy today — canonical `STRING` with a warning — exactly as they do on an embedded DuckDB file, and nested-type support is v2 for every dialect at once ([§12](#12-open-questions--future-additions)).

---

## 6. H2 Staging Type Mapping (Canonical → H2)

When the executor stages data from a source into H2 (`CREATE TABLE staging.x ...`), each canonical type maps to a specific H2 column type.

**Round-trip rule (normative, 2026-08-08; storage amended 2026-09-08):** an exact-unsized `BIGDECIMAL` (precision and scale omitted, §4) stages as `DECFLOAT(100000)` — H2 2.x's exact, arbitrary-scale decimal at the same 100000-digit ceiling — and on the way BACK (reading staged data through the H2 ingress mapper), a reported exact-numeric precision **at the ceiling (≥ 100000) reads as the unbounded encoding again**: `BIGDECIMAL` with precision and scale omitted. Without this rule the storage ceiling leaks into the schema envelope as exactly the fabricated bound §4 forbids. Consequence, accepted as truthful: a genuine H2 *source* column declared `DECIMAL(100000, s)` also reports unbounded — it sits at H2's own maximum, so "unbounded" is not a lie about it.

| Canonical | H2 type | Notes |
|---|---|---|
| `NULL` | `VARCHAR` | H2 requires a type; all values will be NULL |
| `BOOLEAN` | `BOOLEAN` | |
| `INTEGER` | `INTEGER` | |
| `BIGINTEGER` | `BIGINT` | H2 BIGINT = int64 |
| `DECIMAL(p, s?)` (exact, scale declared) | `DECIMAL(p, s)` | |
| `DECIMAL(p)` (approximate, no scale) | `DOUBLE` | preserve IEEE 754 representation |
| `BIGDECIMAL(p, s)` | `DECIMAL(p, s)` | H2 2.x `DECIMAL` supports precision up to 100000 — every bounded source precision fits. See the overflow policy below. |
| `BIGDECIMAL` (exact-unsized, precision and scale omitted) | `DECFLOAT(100000)` | exact, arbitrary-scale decimal at the same 100000-digit ceiling. `DECIMAL(100000, 0)` was the defect-100 truncation: it forced scale 0 onto values whose scale is unknown. Reads back as `NUMERIC` with precision 100000 — the round-trip rule above recovers the unsized encoding. |
| `STRING` | `VARCHAR` | length unbounded; H2 supports `VARCHAR` with no length spec |
| `BINARY` | `VARBINARY` | |
| `DATE` | `DATE` | |
| `TIME` | `TIME` | |
| `TIMESTAMP` | `TIMESTAMP WITH TIME ZONE` | H2 stores in UTC; egress reads back as UTC ISO 8601 |

**Overflow policy:** H2 2.x supports `DECIMAL` precision up to **100000**. Every bounded precision any supported dialect can declare fits well inside that. If a staged value's precision exceeds **100000** digits — only reachable from an unbounded source numeric (§4) carrying an extreme value — the staging step fails with error code `pipeline.staging.precision_overflow`. Pipeline authors should reduce precision in the source query (`CAST` to a smaller type) or restructure. The same threshold is stated in [Staging §5.2](staging.md#52-precision-overflow-handling); the two MUST stay identical.

---

## 6a. DuckDB Staging Type Mapping (Canonical → DuckDB)

When a pipeline declares `settings.tempdb.engine: DUCKDB` ([Enums §7](enums.md#7-stagingengine--tempdb-engine)), the executor stages into a file-backed DuckDB database ([Staging §8.5](staging.md#85-the-duckdb-engine)) and each canonical type maps to the DuckDB column type below. Staged tables are read back through the §5.6 table, so every row is chosen to read back as the canonical type it came from.

| Canonical | DuckDB type | Notes |
|---|---|---|
| `NULL` | `VARCHAR` | DuckDB requires a type; all values will be NULL. Reads back as `STRING`, as on H2 |
| `BOOLEAN` | `BOOLEAN` | |
| `INTEGER` | `INTEGER` | |
| `BIGINTEGER` | `BIGINT` | DuckDB `BIGINT` = int64, exactly §3's range. Not `HUGEINT`: §5.6 reads a 128-bit integer back as `BIGDECIMAL(38, 0)` |
| `DECIMAL(p, s?)` (exact, scale declared) | `DECIMAL(p, s)` | |
| `DECIMAL(p)` (approximate, no scale) | `DOUBLE` | preserves the IEEE 754 representation; widens to `DECIMAL(15)` on read, as on H2 (§4.2) |
| `BIGDECIMAL(p, s)`, p ≤ 38 | `DECIMAL(p, s)` | |
| `BIGDECIMAL(p, s)`, p > 38 | — | refused: `pipeline.staging.precision_overflow` (overflow policy below) |
| `BIGDECIMAL` (exact-unsized, precision and scale omitted) | — | refused: `pipeline.staging.precision_overflow` (overflow policy below) |
| `STRING` | `VARCHAR` | length unbounded |
| `BINARY` | `BLOB` | |
| `DATE` | `DATE` | |
| `TIME` | `TIME` | microsecond resolution, §3.5's six digits |
| `TIMESTAMP` | `TIMESTAMP WITH TIME ZONE` | DuckDB's `TIMESTAMPTZ`: an instant. The pinned driver reads it back at the JVM zone's offset whatever the session's `TimeZone`, the instant unchanged, and egress normalizes it to UTC (§8.4). The staging session's `TimeZone` is `UTC`, so SQL-side date arithmetic (`CAST(ts AS DATE)`, `strftime`) is in UTC |

**Overflow policy (owner ruling 2026-11-03, #795):** DuckDB's `DECIMAL` holds at most **38** digits and DuckDB has no exact arbitrary-precision type — there is no counterpart to H2's `DECFLOAT(100000)`. A column declaring a precision above 38, and an exact-unsized `BIGDECIMAL` (§4: unbounded precision, unknown scale), are therefore refused with `pipeline.staging.precision_overflow` naming the column, before any table is created. Staging the unsized case as `DOUBLE` would round exact values, and as `DECIMAL(38, s)` would invent the scale §4 forbids (defect 100). The author makes the bound explicit in the source query — `CAST(SUM(fare) AS DECIMAL(14, 2))` — which is the readable contract §4 already recommends. A **value** wider than its staged column (more integer digits than `p − s`) fails as `pipeline.staging.value_overflow`, checked before the value is appended: measured on the pinned driver, a `BigDecimal` of more than 38 digits otherwise binds as NULL without an error through `setObject` ([Staging §8.5](staging.md#85-the-duckdb-engine)). The same threshold is stated in Staging §8.5; the two MUST stay identical.

---

## 7. Schema Envelope Structure

Every result set carries a **schema** describing its columns. The schema is an array of column descriptors.

### 7.1 Column descriptor (JSON Schema)

```json
{
  "$schema": "https://datapipelines.co/schema/column.schema.json",
  "type": "object",
  "additionalProperties": true,
  "required": ["name", "type"],
  "properties": {
    "name": {
      "type": "string",
      "description": "Column name as returned by the OUTPUT node's SQL.",
      "minLength": 1
    },
    "type": {
      "type": "string",
      "enum": [
        "NULL", "BOOLEAN", "INTEGER", "BIGINTEGER",
        "DECIMAL", "BIGDECIMAL",
        "STRING", "BINARY",
        "DATE", "TIME", "TIMESTAMP"
      ]
    },
    "precision": {
      "type": "integer",
      "minimum": 1,
      "description": "Required for DECIMAL. Present for BIGDECIMAL except when the source numeric is unsized — an omitted precision on BIGDECIMAL means unbounded (see §4)."
    },
    "scale": {
      "type": "integer",
      "minimum": 0,
      "description": "Required for exact-numeric DECIMAL and for BIGDECIMAL with a declared precision. Omitted for approximate-numeric DECIMAL (source was REAL/DOUBLE) and for exact-unsized BIGDECIMAL (source numeric unsized — the driver reports 0 for *unknown*; see §4)."
    },
    "nullable": {
      "type": "boolean",
      "description": "Optional. True when the source column may contain NULL, false when the source declares it NOT NULL. Omitted when the driver does not report nullability (JDBC columnNullableUnknown) — an absent field means unknown, NOT 'not nullable'."
    }
  },
  "allOf": [
    {
      "if": { "properties": { "type": { "const": "DECIMAL" } } },
      "then": { "required": ["precision"] }
    },
    {
      "if": { "properties": { "type": { "const": "BIGDECIMAL" } }, "required": ["precision"] },
      "then": { "required": ["scale"] }
    }
  ]
}
```

**Unknown fields (normative).** `additionalProperties` is `true` by design: [§9.2](#92-what-is-not-frozen) promises that new *optional* fields may be added to the schema envelope without a version bump, and a closed schema would make every such addition breaking. Therefore:

- Producers MUST emit only the fields defined here plus fields introduced by a later revision of this spec.
- **Clients MUST ignore fields they do not recognize.** A client MUST NOT reject, error on, or fail validation of a column descriptor because it carries an unknown property. Strict-mode deserializers (Jackson `FAIL_ON_UNKNOWN_PROPERTIES`, `System.Text.Json` `UnmappedMemberHandling.Disallow`, Pydantic `extra="forbid"`) MUST be configured off for this type.
- A client that rejects unknown fields is non-conformant, and breakage from a future additive field is that client's defect, not a contract break.
- Field *removal* or *meaning change* remains forbidden ([§9.3](#93-evolution-rules)) — the open object buys additive room, not licence to churn.

### 7.2 Schema envelope example

```json
{
  "schema_version": 1,
  "schema": [
    {"name": "customer_id",   "type": "INTEGER", "nullable": false},
    {"name": "customer_name", "type": "STRING", "nullable": false},
    {"name": "total_amount",  "type": "BIGDECIMAL", "precision": 18, "scale": 2, "nullable": true},
    {"name": "unbounded_total", "type": "BIGDECIMAL"},
    {"name": "lifetime_value", "type": "DECIMAL", "precision": 12, "scale": 2},
    {"name": "measurement",   "type": "DECIMAL", "precision": 15},
    {"name": "order_count",   "type": "INTEGER"},
    {"name": "is_vip",        "type": "BOOLEAN"},
    {"name": "first_order_at", "type": "TIMESTAMP"},
    {"name": "renewal_date",  "type": "DATE"},
    {"name": "support_time",  "type": "TIME"},
    {"name": "logo",          "type": "BINARY"}
  ]
}
```

### 7.3 Field-by-field rules

- `name` — always present. From the OUTPUT node's SQL column alias.
- `type` — always present. One of the 11 canonical types.
- `precision` — present iff `type ∈ {DECIMAL, BIGDECIMAL}`, with one exception: omitted for `BIGDECIMAL` when the source numeric is unsized/unbounded (§4). Omitted precision on `BIGDECIMAL` means unbounded; it never means "unknown".
- `scale` — present iff:
  - `type = BIGDECIMAL` AND the source numeric declares a precision (bounded), or
  - `type = DECIMAL` AND the source was exact-numeric (NUMERIC/DECIMAL/MONEY).
  - Omitted when `type = DECIMAL` AND the source was approximate-numeric (REAL/FLOAT/DOUBLE), and when `type = BIGDECIMAL` AND the source numeric is unsized (§4 — the driver reports scale 0 for *unknown*; a declared 0 asserts "integer" and truncates at the first exact store).
- `nullable` — **optional**, any type. `true`/`false` mirror the driver's `ResultSetMetaData.isNullable()` verdict (`columnNullable` / `columnNoNulls`); the field is omitted when the driver reports `columnNullableUnknown`. Absence means unknown — clients MUST NOT read an absent `nullable` as `false`. Being optional and additive, it does not bump `schema_version` ([§9.2](#92-what-is-not-frozen)).

---

## 8. Edge Cases and Policies

### 8.1 All-NULL columns

When a source query returns a column where every value is NULL (common with conditional `CASE WHEN` expressions), JDBC metadata still declares a type, but the column may not have a meaningful one. **Policy:** trust JDBC metadata. If the driver reports a type, use the standard mapping. If the driver reports `NULL` type (JDBC `Types.NULL`, code 0), emit canonical `NULL`.

### 8.2 Unknown / unmappable types

When a source column has a type the dialect mapper doesn't recognize (exotic Oracle object types, PG extension types, custom MSSQL CLR types, etc.), **Policy:** fall back to `STRING`, serialize the value via its `toString()`, and add a warning to the response envelope:

```json
{
  "schema": [
    {"name": "weird_column", "type": "STRING"}
  ],
  "warnings": [
    {
      "code": "type_mapping.unknown_source_type",
      "message": "Source type 'pgvector' on column 'weird_column' has no canonical mapping; falling back to STRING.",
      "column": "weird_column",
      "source_type": "pgvector"
    }
  ]
}
```

The pipeline does not fail. The pipeline author sees the warning and fixes it (usually with a `CAST` in the template). The dispatch-level and mapper-level fallback branches that implement this policy are shown in [§11.2](#112-mapper-dispatch).

### 8.3 Mixed-precision values in a single column (impossible in practice)

Cannot occur: a single column has one declared type in any source database, and the mapper is deterministic. Documented here for completeness only.

### 8.4 Timestamp timezone normalization

**On ingest:** when a source column has timezone info (`TIMESTAMPTZ` in PG, `TIMESTAMP WITH TIME ZONE` in Oracle/MSSQL/H2, `datetimeoffset` in MSSQL), the value is converted to UTC at read time. The original timezone is **dropped** — canonical TIMESTAMP carries UTC only.

**For TIMESTAMP WITHOUT TIME ZONE:** the source value is assumed to be in UTC (no conversion possible — the source has no TZ info). This is the documented assumption; pipeline authors working with non-UTC naive timestamps should declare their convention in source SQL.

**Policy rationale:** federated queries joining multiple sources with different TZ conventions produce inconsistent results if TZ is preserved per-source. UTC normalization is the only defensible default. Matches industry practice (Snowflake, BigQuery, Databricks).

**Deployment precondition — the JVM default zone MUST be UTC (normative).** The server **REQUIRES** `-Duser.timezone=UTC` (equivalently, `TZ=UTC` in the container environment). This is a hard precondition of every rule above, not an operational nicety:

- JDBC reads of zone-less types (`ResultSet.getTimestamp()` / `getTime()` / `getDate()` without an explicit `Calendar`) resolve against the **JVM default zone**. Under a non-UTC default, a source `TIMESTAMP WITHOUT TIME ZONE` is silently shifted by the offset before it ever reaches the mapper — a correctness bug the type system cannot detect or repair downstream.
- Zone-aware source values are likewise rendered through the default zone by several drivers on the way back out, so egress ISO 8601 strings would carry the wrong instant while still ending in `Z`. Silent, plausible, and wrong: the worst failure shape.
- The same precondition backs "TIMESTAMP WITHOUT TIME ZONE is assumed UTC" above and the `TIMESTAMPTZ`-everywhere rule for internal metadata storage.

The flag is baked into the Docker image entrypoint; bare-JVM and JAR deployments MUST pass it themselves — see [Deployment §3.1](deployment.md#31-docker-image). Deployments that cannot guarantee a UTC JVM are unsupported: every timestamp guarantee in this document is void without it.

### 8.5 Boolean-from-non-boolean sources

Some sources fake booleans:
- Oracle: `NUMBER(1)` with 0/1 (pre-23c, no native boolean)
- MySQL: `TINYINT(1)` — handled by JDBC driver detection
- MSSQL: `BIT` — semantically boolean

**Policy:** map by source type, not by inferred intent. `NUMBER(1)` in Oracle → INTEGER (not BOOLEAN). Pipeline authors who want boolean semantics should wrap in their query: `CASE WHEN col = 1 THEN true ELSE false END AS col`.

### 8.6 UUID and GUID types

Mapped to `STRING` (canonical UUID text form: `xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx`). No canonical UUID type in v1. Most clients handle UUIDs as strings naturally.

### 8.7 JSON / JSONB / XML types

Mapped to `STRING`, value is the serialized JSON/XML text. Clients parse as they see fit. No canonical JSON type in v1 — collapsing to STRING keeps the type system small while preserving the data.

### 8.8 Money / currency types

Mapped to DECIMAL/BIGDECIMAL with the source's native precision and scale. PG `money` → `BIGDECIMAL(19, 2)`. MSSQL `money` → `BIGDECIMAL(19, 4)`, `smallmoney` → `DECIMAL(10, 4)`. MySQL has no native money type — typically stored as `DECIMAL(p, 2)`.

### 8.9 Out-of-range integers on ingest

If a source column is declared as INTEGER but contains a value that overflows int32 (rare bug in source schema), the ingest step fails with `pipeline.staging.value_overflow`. Pipeline author fixes via `CAST` in source SQL.

---

## 9. Stability Promise

The canonical type system is a **versioned, additive-only contract.**

### 9.1 What is frozen in v1

- The 11 canonical type names and their spellings.
- The wire encoding for each type (number/string/boolean/null).
- The precision-15 threshold between DECIMAL and BIGDECIMAL.
- The int32/int64 boundary between INTEGER and BIGINTEGER.
- The UTC normalization policy for TIMESTAMP.
- The H2 staging type mapping.

### 9.2 What is NOT frozen

- Per-dialect source mappings (a new database version may introduce types we map differently; mappings are versioned per dialect).
- The list of warning codes (additive).
- The schema envelope's optional fields (new optional fields may be added non-breakingly).

### 9.3 Evolution rules

- **Never** remove or rename a canonical type.
- **Never** change the wire encoding of an existing type.
- **Never** change the precision-15 or int32/int64 boundaries.
- New canonical types are **added only** under a `schema_version` bump.
- New canonical types are added with documented: source mapping rules, wire encoding, H2 staging mapping, and migration notes.
- Clients coded against v1 continue to work against vN without modification.

### 9.4 Versioning

- `schema_version` field on every schema envelope and every response envelope.
- v1 starts at `schema_version: 1`.
- Bumps are integers, monotonic, never reused.
- A bump's release notes document the additive change.

---

## 10. Worked Examples

### 10.1 End-to-end: PG `numeric(18,2)` → staging H2 → JSON response

1. **Source:** PG column `total_amount` declared as `numeric(18, 2)`.
2. **Ingest mapping:** precision 18 > 15 → canonical `BIGDECIMAL(18, 2)`.
3. **H2 staging:** `BIGDECIMAL(18, 2)` → H2 `DECIMAL(18, 2)`. Value `12345.67` stored exactly.
4. **Egress:** read back from H2 via JDBC `ResultSet.getBigDecimal()`. Serialize as JSON string `"12345.67"` (lossless).
5. **Schema entry:** `{"name": "total_amount", "type": "BIGDECIMAL", "precision": 18, "scale": 2}`.
6. **Client (.NET):** parses string via `decimal.Parse("12345.67")` → `System.Decimal`. Lossless.
7. **Client (JS):** sees string `"12345.67"`; parses with `Number()` only if approximate is acceptable for the use case (e.g., chart rendering), otherwise uses `Decimal.js` or displays as-is.

### 10.2 End-to-end: PG `bigint` ID → staging → JSON response

1. **Source:** PG column `event_id` declared as `bigint`.
2. **Ingest mapping:** int64 → canonical `BIGINTEGER`.
3. **H2 staging:** `BIGINTEGER` → H2 `BIGINT`. Value `9223372036854775807` stored exactly.
4. **Egress:** read back via `ResultSet.getLong()`. Serialize as JSON string `"9223372036854775807"` (lossless).
5. **Schema entry:** `{"name": "event_id", "type": "BIGINTEGER"}`.
6. **Client (.NET):** `long.Parse("9223372036854775807")` → `System.Int64`. Lossless.
7. **Client (JS):** sees string `"9223372036854775807"`; uses `BigInt()` for arithmetic or displays as-is. JSON.parse does not corrupt the value (it stays a string).

### 10.3 End-to-end: PG `timestamptz` → staging → JSON response

1. **Source:** PG column `created_at` declared as `timestamptz`, value `2026-08-05 14:30:00.123456-05:00` (US Eastern).
2. **Ingest mapping:** `timestamptz` → canonical `TIMESTAMP` (TZ info to be normalized).
3. **At read time:** JDBC `getTimestamp()` returns the value in JVM default TZ (UTC-configured), so value read is `2026-08-05 19:30:00.123456 UTC`.
4. **H2 staging:** stored as `TIMESTAMP WITH TIME ZONE` value `2026-08-05 19:30:00.123456+00`.
5. **Egress:** read back, format as ISO 8601 UTC string: `"2026-08-05T19:30:00.123456Z"`.
6. **Schema entry:** `{"name": "created_at", "type": "TIMESTAMP"}`.
7. **Client:** parses ISO 8601 string. Always UTC, always `Z` suffix. No TZ conversion logic needed on client.

### 10.4 End-to-end: Oracle `DATE` (with time component)

1. **Source:** Oracle column `order_date` declared as `DATE`, value `2026-08-05 14:30:00`.
2. **Ingest mapping:** Oracle `DATE` → canonical `TIMESTAMP` (NOT canonical `DATE` — see §5.2).
3. **H2 staging:** stored as `TIMESTAMP WITH TIME ZONE` value `2026-08-05 14:30:00.000000+00` (assumed UTC since Oracle DATE has no TZ).
4. **Egress:** `"2026-08-05T14:30:00.000000Z"`.
5. **Schema entry:** `{"name": "order_date", "type": "TIMESTAMP"}`.

### 10.5 End-to-end: MSSQL `sql_variant` column

1. **Source:** MSSQL column `mixed_values` declared as `sql_variant`, contains INT in some rows, VARCHAR in others.
2. **Ingest mapping:** `sql_variant` → canonical `STRING` (with warning).
3. **H2 staging:** stored as `VARCHAR`, value is the underlying type's toString.
4. **Egress:** all values as strings.
5. **Schema entry:** `{"name": "mixed_values", "type": "STRING"}`.
6. **Warning in response:**
   ```json
   {
     "code": "type_mapping.sql_variant",
     "message": "Column 'mixed_values' is MSSQL sql_variant; values serialized as text. CAST to a concrete type in source SQL for typed access.",
     "column": "mixed_values"
   }
   ```

---

## 11. Implementation Notes (Non-Normative)

This section is informational; the normative content is in Sections 3–10.

### 11.1 Where this lives in the codebase

The type system is implemented in the `typesystem` Gradle module:

- `LogicalType` enum (the 11 types)
- `Dialect` enum (the 7 dialects, §5 — declared HERE, not in datasources: `forDialect` below needs it and this module depends on nothing internal; consumers get it transitively)
- `ColumnSchema` data class (name, type, precision?, scale?, nullable?)
- `IngressTypeMapper` interface + per-dialect implementations (`PostgresTypeMapper`, `OracleTypeMapper`, `MssqlTypeMapper`, `MysqlTypeMapper`, `H2IngressMapper`, `DuckDbTypeMapper`, `SqliteTypeMapper`)
- `FallbackTypeMapper` (unknown dialect / unrecognized JDBC type → `STRING` + warning, per §8.2)
- `H2EgressMapper` (canonical → H2 column type). Note the split: `H2IngressMapper` reads H2 JDBC metadata back into canonical types, `H2EgressMapper` produces the H2 DDL type for a canonical type. There is no `H2TypeMapper` — see [Staging §5.3](staging.md#53-mappers-and-helper-signatures).
- `DuckDbEgressMapper` (canonical → DuckDB column type, §6a) — the DuckDB staging engine's twin of `H2EgressMapper`. Its ingress half is the existing `DuckDbTypeMapper`; it has no `java.sql.Types` half, because DuckDB staging binds values untyped ([Staging §8.5](staging.md#85-the-duckdb-engine)).
- `StagingEngine` (the tempdb engines, [Enums §7](enums.md#7-stagingengine--tempdb-engine)) — declared here for the reason `Dialect` is: `pipeline-contract`, `staging` and `dag` all need it and share only this module.
- `JsonEncoder` (canonical → wire representation)
- `SchemaEnvelope` data class (schema_version + schema array)
- `ParameterCoercion` / `ParameterWireEncoder` — one parameter value from its §3.1 wire form to its typed value and back ([Pipeline Contract §6.3](pipeline-contract.md#63-wire-encoding-of-input-parameter-values)); strict, nothing trimmed
- `ParameterValueValidator` (+ `ParameterDeclaration`, `ParameterConstraints`, `ParameterCardinality`, `TypeWidening`) — the ONE judge of a parameter value (#194)

**Why the parameter validator lives here.** A parameter value arrives at more than one place — a pipeline's execute API, a published endpoint's query string, and (from #194's later lanes) the parameter engine's evaluate — and every one must accept exactly the same values, or two surfaces drift apart on what `12.345` means for a `DECIMAL(12,2)`. The judge therefore sits in the one module every such place already depends on, beside the canonical types it judges by: `typesystem` depends on nothing internal, `pipeline-contract` and the engine both depend on it, and neither depends on the other. It judges a declaration (`type`, `precision`, `scale`, `required`, `default`, `constraints`, `cardinality`) against one wire value — the §3.1 coercion, the declared precision/scale (a value with more places than `scale` or more integer digits than `precision − scale` is refused, never rounded), then the constraints, with a read-budgeted, statically scanned regex — and answers accepted, refused with the rule, or **unsupplied** for `null`/absent (the caller resolves those: a pipeline by its `default`). `TypeWidening` is the descriptor-level twin (parameter-engine record §6.4): whether a value of one declared type flows losslessly into another, decided from precision and scale, never from values.

### 11.2 Mapper dispatch

Per-source mapping is dispatched by dialect identifier:

```kotlin
interface IngressTypeMapper {
    fun map(sqlType: Int, precision: Int, scale: Int, typeName: String): LogicalTypeMapping
}

data class LogicalTypeMapping(
    val type: LogicalType,
    val precision: Int? = null,
    val scale: Int? = null
)

object TypeMappers {
    fun forDialect(dialect: Dialect): IngressTypeMapper = when (dialect) {
        POSTGRES    -> PostgresTypeMapper
        ORACLE      -> OracleTypeMapper
        MSSQL       -> MssqlTypeMapper
        MYSQL       -> MysqlTypeMapper
        H2          -> H2IngressMapper
        DUCKDB      -> DuckDbTypeMapper
        SQLITE      -> SqliteTypeMapper
        LAKE        -> DuckDbTypeMapper   // §5.8 — DuckDB is the engine
        // Documented else path: a Dialect value this build does not know
        // (e.g. one added to the enum ahead of its mapper) degrades instead
        // of throwing — every column maps to STRING with the §8.2 warning.
        else        -> FallbackTypeMapper
    }
}

/**
 * Implements the §8.2 unknown-type policy. Also the delegate every
 * per-dialect mapper calls for a JDBC type code it does not recognize:
 * never throw, map to STRING, and attach one
 * `type_mapping.unknown_source_type` warning per affected column.
 */
object FallbackTypeMapper : IngressTypeMapper {
    override fun map(sqlType: Int, precision: Int, scale: Int, typeName: String) =
        LogicalTypeMapping(type = LogicalType.STRING)   // + warning, see §8.2
}
```

**Fallback contract (§8.2 restated for implementers):** unrecognized input never fails an execution. Both fallback paths — unknown `Dialect` at dispatch, and unknown JDBC type code inside a per-dialect mapper — resolve to canonical `STRING`, serialize values via `toString()`, and emit exactly one `type_mapping.unknown_source_type` warning naming the column and the source type.

**Egress dispatch is by staging engine, not by dialect.** The canonical → storage direction exists only for the tempdb, so it is chosen by `settings.tempdb.engine`: `H2` stages through `H2EgressMapper` (§6), `DUCKDB` through `DuckDbEgressMapper` (§6a). Each staging implementation names its own mapper rather than looking one up — there is exactly one per engine and no fallback, because an unstageable type must fail at `CREATE TABLE` with a catalogued code, never degrade to `STRING`. Staged tables read back through the ingress table of the engine's dialect (`StagingEngine.dialect`: `H2IngressMapper`, `DuckDbTypeMapper`).

> **The block above is illustrative, not compilable (2026-08-08).** A `when` over the enum is exhaustive, so Kotlin flags the `else` as redundant — a hard error under §7.1's `allWarningsAsErrors`. Implementations use any equivalent total dispatch (v1 ships a map lookup with an elvis fallback); since neither form gets compile-time exhaustiveness back, a test must assert every `Dialect` resolves to a non-fallback mapper — that test is the guard when a dialect is added. Additionally, `IngressTypeMapper` carries a `mapColumn(...)` overload alongside `map(...)`: §8.2's warning must name the affected column, which `map`'s signature cannot do.

### 11.3 Testing the type system

The type system must have:

- **Unit tests** for every per-dialect mapper covering every JDBC type code that dialect produces.
- **Round-trip tests**: source value → H2 staging → JSON wire → client parsed value (lossless where expected).
- **Edge case tests**: NULL columns, mixed-precision overflow, Oracle `DATE` (not `DATE`), MSSQL `sql_variant` warnings, etc.
- **Wire encoding tests**: every canonical type serializes to the declared wire representation; `JSON.parse` on the serialized output preserves exact values for BIG* types.
- **Egress format tests** (§3.5): TIMESTAMP and TIME render exactly 6 fractional digits including the all-zero case; BINARY round-trips through a standard padded base64 decoder and contains no `-`/`_` characters.
- **Fallback tests** (§8.2/§11.2): an unrecognized JDBC type code yields `STRING` plus exactly one `type_mapping.unknown_source_type` warning, and never throws.
- **Unbounded-precision tests** (§4): a PG `numeric` with no declared precision — or an exact-numeric expression whose typmod the engine drops — produces a `BIGDECIMAL` descriptor with no `precision` and no `scale` key, and that descriptor validates against the §7.1 JSON Schema.
- **Unknown-field tests** (§7.1): a column descriptor carrying an unrecognized property still deserializes successfully in the reference clients.

---

## 12. Open Questions / Future Additions

These are explicitly **out of scope for v1** but tracked for future versions. Listed here so they are not forgotten.

- **Nested types** (struct, list/array, map): currently fall back to STRING. Future v2 could add canonical `STRUCT`, `ARRAY`, `MAP` types with schema-declared shapes.
- **Geospatial types**: currently fall back to STRING (WKT). Future v2 could add canonical `GEOMETRY`, `GEOGRAPHY` types with declared SRID.
- **Intervals**: currently STRING. Future v2 could add canonical `INTERVAL_YEAR_MONTH`, `INTERVAL_DAY_TIME`.
- **UUID**: currently STRING. Future v2 could add canonical `UUID`.
- **ENUM**: currently STRING. Future v2 could add canonical `ENUM` with declared allowed values.
- **JSON**: currently STRING. Future v2 could add canonical `JSON` with declared schema.
- **BIT / bit strings**: currently STRING (PG) or BINARY (MySQL). Future v2 could add canonical `BIT_STRING`.
- **Schema-introspection endpoint**: a `/types` or `/schema` endpoint exposing this canonical type list to clients and to MCP for tool-discovery. To be specified in REST API spec.

---

## 13. Presentation

How a value *looks* is not how it travels. The wire encoding of [§3.5](#35-egress-serialization-rules-normative) is the same in every deployment and for every client. A **display** is text for a person, in the deployment's locale, made from a wire value and never read back: nothing stores it, returns it from an API or parses it. The `locale` module writes it (`SitePresentation`; [module-structure.md §5.25](module-structure.md#525-locale)), for a surface that renders pages. No such surface ships yet.

**A display preset is not a type.** It is a named choice of display for one type. A field keeps its logical type, its wire encoding and its schema whichever preset it carries. The names are frozen the way type names are: a name is never changed, and never comes to mean a different display.

| Preset | Types | Displays |
|---|---|---|
| `identifier` | `INTEGER`, `BIGINTEGER` | The canonical digits, ungrouped. An identifier with leading zeros is a `STRING`. |
| `date-medium` | `DATE` | The locale's medium date. The ordinary display of the type. |
| `time-medium` | `TIME` | The locale's medium time. The ordinary display of the type. |
| `datetime-medium` | `TIMESTAMP` | The locale's medium date and time, in the deployment's time zone. The ordinary display of the type. |

**Every type has one ordinary display**, used when a field names no preset:

| Type | Display | Canonical value it reads |
|---|---|---|
| a null, of any type | The locale's text for an empty value. A null in a field its shape requires is refused. | `null` |
| `BOOLEAN` | The locale's words for true and false. | boolean |
| `INTEGER`, `BIGINTEGER` | Grouped digits. | number within int32; string of plain digits within int64 |
| `DECIMAL` with a scale, `BIGDECIMAL` | Grouped, with the declared scale. An unsized `BIGDECIMAL` shows each value's own. | number; plain decimal string |
| `DECIMAL` without a scale | Grouped, with the digits the number has on the wire. | number |
| `STRING` | Itself. | string |
| `DATE`, `TIME` | Medium, on its own day and at its own hour: no zone applies. | string, §3.5 form |
| `TIMESTAMP` | Medium, moved into the deployment's time zone. | string, §3.5 form |
| `BINARY` | None: a `BINARY` field is refused. | — |

A value in any other form is refused, not repaired: a `BIG` string with an exponent, a leading `+`, a leading zero, a space, or a zero with a minus sign; a `BIGINTEGER` outside int64; a year written with more digits than the wire writes; a time without its six fraction digits.

**Money** is a display of a number, like a preset. A field says whether its amounts are in the deployment's own currency, in one fixed currency, or in the currency a sibling `STRING` field names in each row. An amount is in whole major units: an `INTEGER`, a `BIGINTEGER`, a `BIGDECIMAL`, or a `DECIMAL` **with** a scale. A `DECIMAL` without one is an approximation and cannot be money. A currency code is three capital ASCII letters, of a currency with a defined minor unit. The deployment's own currency shows its local symbol; every other shows its code.

**Fraction digits.** A field may set its own display scale. Otherwise an amount shows its currency's minor units, and a decimal shows its scale as above. Rounding is half-even and happens only in the display: the value keeps every digit. A negative number that rounds to zero shows no sign.

**The limit.** A display has at most 1,024 digits, written out plainly. The zero before a decimal point and padded zeros count; a sign, a separator and a currency do not. A longer number is refused before it is expanded.

---

## Appendix A: Change Log

| Date | Version | Author | Change |
|---|---|---|---|
| 2026-08-05 | v1.0 | initial draft | Initial type system specification: 11 canonical types, wire encoding, 7 dialect mappings, edge cases, stability promise |
| 2026-08-07 | v1.1 | spec review | Per [SPEC-REVIEW-2026-08 §2.17](SPEC-REVIEW-2026-08.md#217-type-systemmd) (all [M]): §7.1 column descriptor gains optional `nullable` and opens `additionalProperties` with a normative clients-MUST-ignore-unknown-fields rule (resolves the §9.2 additive-evolution contradiction); PG unsized `numeric` adjudicated to `BIGDECIMAL` with **precision omitted = unbounded** — §3/§4/§5.1/§6/§7.1/§7.3 aligned on that single rule and the two conflicting synthetic-ceiling values deleted; §6 H2 `DECIMAL` limit and `pipeline.staging.precision_overflow` threshold both fixed at 100000 (matches staging.md §5.2); §5.7 REAL-affinity typo fixed and the two BLOB-affinity rows disambiguated (declared BLOB → `BINARY`, no declared type → `STRING`); §1/§2 principle 6 stability-promise pointer corrected to §9; new §3.5 normative egress rules (TIMESTAMP/TIME exactly 6 fractional digits, BINARY = RFC 4648 §4 base64 with padding); §8.4 promotes the UTC-JVM deployment precondition (`-Duser.timezone=UTC`) to a normative rule linked to deployment.md §3.1; §11.2 `forDialect` gains the documented `else` fallback wired to §8.2 (`FallbackTypeMapper` → STRING + `type_mapping.unknown_source_type`); §11.1 `H2TypeMapper` split into `H2IngressMapper`/`H2EgressMapper` per staging.md §5.3; §11.3 test list extended to cover the new rules. |
| 2026-09-07 | v1.2 | 087 connector seams | New **§5.8 LAKE**: the dialect's ingress mapping is §5.6's verbatim — DuckDB is the engine, and `TypeMappers.forDialect(LAKE)` returns `DuckDbTypeMapper` rather than a second table to drift. §11.2's dispatch sketch gains the row. Nested Parquet/Iceberg types (`STRUCT`, `LIST`, `MAP`) fall under §8.2's unknown-type policy today, exactly as on an embedded DuckDB file. |
| 2026-09-08 | v1.3 | defect 100 (unsized-numeric truncation) | An exact numeric whose driver reports `precision ≤ 0` now maps to `BIGDECIMAL` with **both precision and scale omitted** — the driver reports scale 0 for *unknown*, and declaring `scale: 0` asserted "integer", so H2 staged the column as `DECIMAL(100000, 0)` and truncated every fraction on insert (measured: `SUM(fare)` over `NUMERIC(10,2)` values 5.09 + 10.99 returned `16`). §4's unbounded row and bullets, §5.1's unsized row, §7.1's scale description and BIGDECIMAL `allOf` (now scoped to declared precision), §7.2's example and §7.3's scale rule aligned. §5.2's unsized-`NUMBER` row joins the same encoding: measured on ojdbc, a bare `NUMBER` reports scale `−127` (scale-unspecified, not a binary float) and typmod-less Oracle expressions report `0` — the old `BIGDECIMAL(38, 0)` had the same truncation; the 38-digit figure is a storage maximum, not a declared bound. §6: exact-unsized storage becomes `DECFLOAT(100000)` (exact, arbitrary-scale; reads back as `NUMERIC` at the ceiling, so the round-trip rule recovers the unsized encoding); §5.5 gains the `DECFLOAT` ingress row. Live impact: `nyc/mobility`'s `borough_od_matrix`, `airport_access_by_borough` and `weather_sensitivity_by_borough` returned whole-dollar totals until this fix, and `mobility_briefing` inherited the truncation by composing `borough_od_matrix`; all four baselines were re-recorded with the cents. |
| 2026-09-26 | v1.4 | 194a (#194) parameter engine lane A | §11.1: `ParameterCoercion` and `ParameterWireEncoder` moved here from `pipeline-contract` (strict — nothing trimmed), and the shared `ParameterValueValidator` with its declaration model and the §6.4 widening rule (`TypeWidening`) joins them; the paragraph under §11.1 says why they live in this module. Non-normative; no type, mapping or wire rule changed. |
| 2026-11-03 | v1.5 | 795 (#795) dp-lake P1 DuckDB staging | New **§6a DuckDB Staging Type Mapping**: the canonical → DuckDB table for `settings.tempdb.engine: DUCKDB` — `BIGINTEGER` as int64 `BIGINT` (not `HUGEINT`, which §5.6 reads back as `BIGDECIMAL(38, 0)`), approximate `DECIMAL` as `DOUBLE`, `BINARY` as `BLOB`, `TIMESTAMP` as `TIMESTAMP WITH TIME ZONE`; DuckDB's 38-digit ceiling refuses a wider declared precision **and** an exact-unsized `BIGDECIMAL` with `pipeline.staging.precision_overflow` (owner ruling 2026-11-03 — the author CASTs; DuckDB has no exact unbounded decimal), and a value wider than its column is `value_overflow`, checked before binding. §4's staging-ceiling pointer names §6a. §11.1 lists `DuckDbEgressMapper` and `StagingEngine` (moved here from `staging`/`pipeline-contract`); §11.2 states egress dispatch is by staging engine. Additive: no ingress mapping, wire rule or H2 row changed. |
| 2026-12-11 | v1.6 | 1248 (#1248, DP Locale typed presentation) | New **§13 Presentation**: the display presets and the ordinary display of each type, told apart from the wire types. No type, mapping or wire rule changed. |

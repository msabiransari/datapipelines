---
area: pipelines
layer: reference
purpose: Writing or reading a pipeline body — the parameter block's fields and types, timeouts, checks, and a minimal complete pipeline to copy.
---

# The pipeline JSON document

**Parameters** — typed with the canonical logical types: `BOOLEAN`, `INTEGER`, `BIGINTEGER`,
`DECIMAL`, `BIGDECIMAL`, `STRING`, `DATE`, `TIMESTAMP`, etc. (11 total — see type-system.md
§3). Each declares `type`, `required`, optional `default`, `description`. **`DECIMAL`
parameters must also declare `precision`** — omitting it fails the save with
`pipeline.validation.parameter_precision_missing`; `BIGDECIMAL` precision is optional
(omitted = unbounded). `required: true` and `default` are exclusive — a parameter with a
default is optional by definition.

Optional `redact_in_recipe` defaults to **false**. Set it to true to replace this parameter's values in a
managed-lake recovery recipe with `<redacted>`; execution and binding stay the same. See the `lake` guide for
the redaction boundary and the operator-supplied inputs required for replay.

Minimal single-node pipeline (Postgres source, the single DQL node IS the caller node):

```json
{
  "schema_version": 1,
  "name": "acme/finance/active_users",
  "display_name": "Active Users",
  "description": "List all active users from local PG",
  "parameters": {},
  "nodes": [{
    "id": "fetch_active_users",
    "description": "Fetch active users",
    "type": "DQL",
    "source": "pg-local",
    "template": {"id": "acme/finance/active_users.sql", "version": 1},
    "depends_on": []
  }]
}
```

**SCRIPT nodes** — `type: "SCRIPT"` pins a `jsonata` template and conforms to the
pinned contract: `inputs` maps each contract input to a staged table or a `"$context_key"`,
`strict` fails the node on any reject, and `output` is `{ "target": "tempdb", "table",
"rejects"? }` or `{ "target": "caller" }` in `row`/`table` mode, or absent in `value` mode
(the node writes `context_key` instead, bindable downstream as `:context_key`). See
`scripts-evaluation`:

```json
{
  "id": "shape_orders",
  "type": "SCRIPT",
  "template": {"id": "acme/shape/order_lines.jsonata", "version": 3},
  "inputs": {"orders": "stg_orders", "tz": "$org_timezone"},
  "output": {"target": "tempdb", "table": "order_lines", "rejects": "order_lines_rejected"},
  "strict": false,
  "depends_on": ["stage_orders"]
}
```

**Request body** — a pipeline that takes one JSON object or array of objects declares
top-level `"request_body": {"required": true}` (or `false`; omitted = no body). A SCRIPT node
whose pinned contract declares a body input binds it as `"inputs": {"order": "@request_body"}`
and turns it into rows; the body never enters `parameters`, a `:name` bind or a SQL template. The
caller sends it as `request_body` beside `parameters` (on `pipelines_execute` too); `parameters`
may not name a body reader's `context_key`. Malformed JSON, a duplicate member, a scalar root
or a body the pipeline does not accept is refused before any node runs
(`pipeline.execution.request_body_invalid`); `pipelines_execute` refuses a repeated member too and
keeps every number exact, like framework execute. A test or evaluation fixture for a body input
obeys the same depth and size budget as a real body, refuses a repeated member and keeps every
number exact; its failure reports the code, the case and a rule word, never its text or console
lines. A failed run that read a body reports its code and node only — never a value from the body, a transformer's message or a rejection reason. Send an
identifier that JavaScript must not round as a string. See `pipeline-contract` §3.4.

**Timeouts** — a pipeline may declare `settings.query_timeout_seconds` (the default SQL
statement timeout for every DQL/DML/DDL node that sets none of its own), and any DQL/DML/DDL
node may declare its own `settings.query_timeout_seconds`, overriding the pipeline's.
Precedence: node > pipeline > the datasource's own `query_timeout_seconds` > the operator's
per-dialect default > the flat application default. Distinct from `settings.timeout_seconds`
(a node's own WALL-CLOCK deadline) — a node's `query_timeout_seconds` bounds one SQL statement
and must not exceed that same node's own `timeout_seconds`, or the save is refused naming both
numbers. Illegal on `PIPELINE`/`CALCULATOR` nodes, which run no statement. The three budgets
and which one to reach for: `pipelines-dag` § Timeouts.

**Result reuse and retention** — optional `settings.result` declares `cache` (JSON boolean,
default `false`) and `retention` (`"SHORT"`, `"STANDARD"`, `"LONG"`, or `"EXTENDED"`):
- Omitting `settings.result` (or `{"cache": false}`) keeps caller-controlled result TTL and
  omits `settings.result` from the canonical stored body.
- `{"cache": true}` defaults to `SHORT` retention while storing `{"cache": true}` (distinct
  from explicit `SHORT`). In R01, declared reuse is inactive: every call computes independently
  under its own execution result key with zero cross-call sharing.
- Both `cache: true` and an explicit `retention` need a caller output node
  (`pipeline.validation.result_output_invalid`, reason `no_caller_output`, checked first).
- `cache: true` is also refused (reason `ineligible_graph`) when the pipeline itself has a
  `DML` or `DDL` node, a datasource write-back (`output.target = "datasource"`), or a managed
  `delivery`. The same refusal covers the whole pinned graph: a child that writes or has no
  caller output, and any read of `execution_id`, `current_timestamp`, `current_date`, a SQL clock
  or random function, or a script's clock or random call. `details.cause`, `pipeline`, `node` and
  `names` say where. Pass such a value in as a parameter instead. With `cache` omitted or
  `false`, such a pipeline may still declare `retention` for its caller output.
- Unknown nested keys, nulls, string booleans, and wrong-case profile names are refused
  (`pipeline.validation.result_settings_invalid`).
- Draft saves check the pipeline contract only. Local deployment policy approves `SHORT` and
  `STANDARD` by default; `LONG` and `EXTENDED` require explicit local operator bindings (and
  `EXTENDED` requires deployment opt-in). Unapproved declarations are refused at release or
  activation (`pipeline.validation.result_policy_invalid`), import or promotion
  (`pipeline.import.result_policy_conflict`), and root execution (`result.policy_unavailable`).

**Checks** — optional top-level `checks[]`: server-run cross-checks that gate a human's
release. You write the query and the expectation; only the server's own run produces
`observed`. One check:

```json
"checks": [{
  "id": "orders_total_reconciles",
  "name": "Orders total for the window, from the raw orders table",
  "datasource": "pg-local",
  "sql": "SELECT ... ",
  "expected": {"kind": "value", "value": 74.62, "tolerance": 0.01}
}]
```

`expected.kind` is `value` (numeric, ± `tolerance`, default 0), `range` (`min`..`max`
inclusive) or `rows` (exact row count). `:name` binds come from the pipeline's declared
parameters only; `${}` is refused (a check has no rendering); `tempdb` is not a check
datasource. Expectations are STATIC, and the release gate binds the declared defaults: label
a baseline-specific expectation in the check's `name`, and bind parameters only when the
expectation holds for every input — `pipelines-verification` lays out the two check shapes
and the output reconciliation that is not a check.

## The `current_version` pointer (read it honestly)

Responses carry `current_version` — the version every dependent (a published endpoint,
promotion) runs. Five lines:

1. It is NULL until a human releases, and after the release it named was discarded with no
   survivor.
2. It moves only on: release, discard-of-the-named-version, restore-above-it, a human's
   manual switch.
3. It names the highest *eligible* live version when it moves — a draft only on a development
   server.
4. An import NEVER moves it; a human switches after reviewing.
5. Running with no version is NOT a pointer read — it runs your draft when one exists.

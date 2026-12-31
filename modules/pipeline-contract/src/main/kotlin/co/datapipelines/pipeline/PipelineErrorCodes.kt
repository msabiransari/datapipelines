package co.datapipelines.pipeline

/**
 * The system-wide error-code catalog, transcribed from
 * [pipeline-contract §12 and §13](../../../../../../../docs/pipeline-contract.md).
 *
 * pipeline-contract.md is the **single authority** for concrete error codes (README house
 * rules; enums.md §16 registers only the domain prefixes and points here). Every other
 * module reads its codes from this object rather than writing string literals, so there is
 * exactly one place a code can be misspelled — and `PipelineErrorCodesSpecDriftTest` reads
 * the document and fails if this object and §12/§13 ever disagree in either direction.
 *
 * Codes are `{domain}.{entity}.{failure}`, lowercase, dot-separated, ASCII, and
 * **additive** — never reused, never renamed (§13). Two-segment codes exist only where the
 * domain has no entity dimension (`datasource.in_use`, `rate_limit.exceeded`).
 *
 * The catalog carries codes this module never raises (auth, template, datasource, result,
 * staging, node execution). That is deliberate: the catalog is system-wide, and a module
 * that owns half a list is a list that drifts.
 */
object PipelineErrorCodes {
    /** §12 — pipeline validation, all write-time, all HTTP 400. */
    object Validation {
        /** §12.1 — `schema_version` is supported (currently only `1`). */
        const val SCHEMA_VERSION_UNSUPPORTED = "pipeline.validation.schema_version_unsupported"

        /** §12.1 — `name` matches `[a-z0-9_]+`, length 1–63. */
        const val NAME_INVALID = "pipeline.validation.name_invalid"

        /**
         * §12.1 (094) — an AGENT asked to create a pipeline under a top-level folder that has
         * nothing in it yet, without `confirm_new_root: true`. `details.existing_roots` lists
         * the roots that do exist. MCP-only: a person choosing a folder in the UI, and an
         * operator over REST, have already decided.
         */
        const val NEW_ROOT_REQUIRES_CONFIRMATION = "pipeline.validation.new_root_requires_confirmation"

        /**
         * §12.11 (139) — an AGENT saved a pipeline whose template names a table this API key
         * never read the columns of (`datasources_get_columns`), over MCP. `details.tables`
         * lists each `{datasource, table}` and the one call that clears it. MCP-only: the
         * check reads the caller's own audit rows, which only the agent loop has.
         */
        const val TABLE_NOT_LEARNED = "pipeline.validation.table_not_learned"

        /**
         * §12.11 (139) — an AGENT saved a pipeline whose door is a raw DATE pair (two DATE
         * parameters, no INTEGER period parameter, no window calculator) without passing
         * `door_acknowledged: true`. `details.parameters` names the pair. MCP-only, the same
         * shape as [NEW_ROOT_REQUIRES_CONFIRMATION]: the flag forces the decision instead of
         * a copy.
         */
        const val DOOR_UNACKNOWLEDGED = "pipeline.validation.door_unacknowledged"

        /** §12.1 — all node `id` values are unique. */
        const val DUPLICATE_NODE_ID = "pipeline.validation.duplicate_node_id"

        /**
         * §12.1 — the pipeline `name` is not already taken. HTTP 409.
         *
         * The only §12 code raised from the **database**, not from the document:
         * [PipelineRepository] maps the `pipelines.name` UNIQUE violation to it. A read-then-write
         * pre-check cannot replace that — two concurrent creates both pass the read and one still
         * violates the constraint — so the constraint stays the authority and this is its
         * translation.
         */
        const val DUPLICATE_NAME = "pipeline.validation.duplicate_name"

        /** §12.1 — `output.table` values are unique per namespace (§10.1). */
        const val DUPLICATE_OUTPUT_TABLE = "pipeline.validation.duplicate_output_table"

        /** §12.1 — `output.table` and node `id` match `[a-z0-9_]+`. */
        const val INVALID_IDENTIFIER = "pipeline.validation.invalid_identifier"

        /** §12.1 — no node id or table name is `tempdb` or matches the reserved `__…__` shape. */
        const val RESERVED_IDENTIFIER = "pipeline.validation.reserved_identifier"

        /** §12.1 — no scanned field carries an env-specific value (§11.4). */
        const val FORBIDDEN_ENV_SPECIFIC_VALUE = "pipeline.validation.forbidden_env_specific_value"

        /** §12.2 — every id in every `depends_on` exists in `nodes`. */
        const val DANGLING_DEPENDENCY = "pipeline.validation.dangling_dependency"

        /** §12.2 — the dependency graph is acyclic. */
        const val CYCLE_DETECTED = "pipeline.validation.cycle_detected"

        /** §12.2 — `nodes` is non-empty. */
        const val EMPTY_PIPELINE = "pipeline.validation.empty_pipeline"

        /**
         * §12.2 — `nodes` count ≤ 1000. HTTP 400.
         *
         * Defence in depth on top of §12.2's crash-safety rule, not a substitute for it: the
         * validator must survive hostile input at any size, and this caps the work one save can
         * commission.
         */
        const val PIPELINE_TOO_LARGE = "pipeline.validation.pipeline_too_large"

        /** §12.3 / §9.2 — at most one node resolves to `output.target: "caller"` (D1). */
        const val MULTIPLE_CALLER_NODES = "pipeline.validation.multiple_caller_nodes"

        /** §12.4 — each node `type` is one of `DQL`, `DML`, `DDL`. */
        const val TYPE_INVALID = "pipeline.validation.type_invalid"

        /**
         * §12.4 — a DML node's `output` block names a target a DML result cannot take. Since
         * #1034 a DML node DOES have an output (its result rows: `tempdb`, `caller` or
         * `discard`); the frozen code (§15.1) now names the one refused shape, a `datasource`
         * target — a DML node writes through its own statement, never through a write-back.
         */
        const val DML_HAS_OUTPUT = "pipeline.validation.dml_has_output"

        /** §12.4 (#1034) — a DML node declares no `operation` (operation-less DML, waived legacy shape). */
        const val DML_OPERATION_REQUIRED = "pipeline.validation.dml_operation_required"

        /** §12.4 (#1034) — a DML node's `operation` is not `insert`, `update` or `delete`. */
        const val DML_OPERATION_INVALID = "pipeline.validation.dml_operation_invalid"

        /**
         * §12.4 (#1034) — an insert's `key` is missing, names no valid column identifier, or
         * declares a type outside INTEGER / BIGINTEGER / STRING; or an update/delete declares one.
         */
        const val DML_KEY_INVALID = "pipeline.validation.dml_key_invalid"

        /**
         * §12.4 (#1034) — an insert's `input` is missing, declares both or neither of
         * `parameters` / `table`, names an undeclared parameter, or names a tempdb table no
         * ancestor stages; or an update/delete declares one.
         */
        const val DML_INPUT_INVALID = "pipeline.validation.dml_input_invalid"

        /** §12.4 (#1034) — a DML node omits `output`: its result goes to `tempdb`, `caller` or `discard`, explicitly. */
        const val DML_OUTPUT_REQUIRED = "pipeline.validation.dml_output_required"

        /** §12.4 (#1034) — `operation`, `key` or `input` on a node that is not DML. */
        const val DML_FIELD_FORBIDDEN = "pipeline.validation.dml_field_forbidden"

        /** §12.4 — DDL nodes must NOT have an `output` block. */
        const val DDL_HAS_OUTPUT = "pipeline.validation.ddl_has_output"

        /**
         * §9.2 — a DML/DDL node carries an `output` block, stated from the caller-node
         * angle. §9.2 defines it as the *same check* as [DML_HAS_OUTPUT] / [DDL_HAS_OUTPUT],
         * so the validator emits those two and never this alias; the constant exists so the
         * catalog is complete and the spelling has one home.
         */
        const val NON_DQL_CALLER_TARGET = "pipeline.validation.non_dql_caller_target"

        /** §12.4 — `output.target` (when the block is present) is `tempdb`, `caller` or `datasource`. */
        const val OUTPUT_TARGET_INVALID = "pipeline.validation.output_target_invalid"

        /** §12.4 — `output.target: "tempdb"` requires `output.table`. */
        const val OUTPUT_TABLE_MISSING = "pipeline.validation.output_table_missing"

        /** §12.4 — `output.target: "datasource"` requires `output.datasource` and `output.table`. */
        const val OUTPUT_DATASOURCE_MISSING = "pipeline.validation.output_datasource_missing"

        /** §12.4 — `output.mode` is `replace` or `append`. */
        const val OUTPUT_MODE_INVALID = "pipeline.validation.output_mode_invalid"

        /** §12.5 — every `source` (except `tempdb`) and every `output.datasource` is registered. */
        const val UNKNOWN_DATASOURCE = "pipeline.validation.unknown_datasource"

        /**
         * §12.5 — no write-shaped use names a readonly datasource (workspaces design §6, D6).
         *
         * The three and only three write shapes: a `DML` node's `source`, a `DDL` node's
         * `source`, and any node's `output.target: "datasource"`. `details` carries the node
         * id, the datasource name, and which shape fired (`dml_source` / `ddl_source` /
         * `output_target`) — the agent needs the pointer, not three enum values. DQL reads and
         * everything `tempdb` are untouched.
         */
        const val DATASOURCE_READONLY = "pipeline.validation.datasource_readonly"

        /** §12.6 — every `template.id` exists in the template registry. */
        const val TEMPLATE_NOT_FOUND = "pipeline.validation.template_not_found"

        /** §12.6 — every `template.version` exists for that template id. */
        const val TEMPLATE_VERSION_NOT_FOUND = "pipeline.validation.template_version_not_found"

        /** §12.6 — the template's dialect matches the node's source dialect. */
        const val TEMPLATE_DIALECT_MISMATCH = "pipeline.validation.template_dialect_mismatch"

        /**
         * §12.6 (046, template-hierarchy-design §7) — a DQL/DML/DDL node references a
         * `type='html'` template. Every template a node can legally reference is `sql`;
         * `details` carries `template_type`.
         */
        const val TEMPLATE_TYPE_MISMATCH = "pipeline.validation.template_type_mismatch"

        /** §12.6 — save-time dry-render found a Freemarker variable no parameter declares (D3). */
        const val TEMPLATE_PARAMETER_UNDECLARED = "pipeline.validation.template_parameter_undeclared"

        /**
         * §12.6 — the save-time dry render failed for a reason other than an undeclared
         * variable: a type-mismatched built-in, an unresolvable imported macro, an expression
         * error. HTTP 400.
         *
         * **Not** [Node.TEMPLATE_RENDER_FAILED.](PipelineErrorCodes.Node) That one is
         * `pipeline.node.template_render_failed` from §13.4 — HTTP 500, raised by the executor
         * when a render fails at *run* time. Same English, different domain segment, different
         * status, different section; collapsing them would make a 400 an author can fix
         * indistinguishable from a 500 an operator must page on.
         */
        const val TEMPLATE_RENDER_FAILED = "pipeline.validation.template_render_failed"

        /** §12.7 — each parameter `type` is one of the 10 allowed canonical types (NULL excluded). */
        const val PARAMETER_TYPE_INVALID = "pipeline.validation.parameter_type_invalid"

        /** §12.7 / §6.1 — every parameter key matches `[a-z0-9_]+`. */
        const val PARAMETER_NAME_INVALID = "pipeline.validation.parameter_name_invalid"

        /**
         * §12.7 — `precision` present when the type is `DECIMAL`.
         *
         * `BIGDECIMAL` precision is **optional**: omitted means unbounded, exactly as in
         * type-system §4 (adjudicated 2026-08-08 — a declared parameter follows the same
         * semantics as a derived column).
         */
        const val PARAMETER_PRECISION_MISSING = "pipeline.validation.parameter_precision_missing"

        /** §12.7 — `scale` present when the type is `BIGDECIMAL` (or `DECIMAL` with exact semantics). */
        const val PARAMETER_SCALE_MISSING = "pipeline.validation.parameter_scale_missing"

        /** §12.7 / §6.2 — `required: true` and `default` are not both set. */
        const val CONFLICTING_REQUIRED_DEFAULT = "pipeline.validation.conflicting_required_default"

        /** §12.7 — the `default` value's JSON type matches the declared type's wire encoding. */
        const val DEFAULT_TYPE_MISMATCH = "pipeline.validation.default_type_mismatch"

        /**
         * §12.7 (#194) — the `default` coerces but breaks the parameter's own rules: a
         * `constraints` bound, length or pattern, or its declared precision/scale (`min: 0` with
         * `default: -1`; `"1.234"` for a scale-2 `BIGDECIMAL`). `details.reason` names the rule —
         * the same reasons `pipeline.execution.parameter_constraint_violation` carries.
         */
        const val DEFAULT_INVALID = "pipeline.validation.default_invalid"

        /**
         * §12.7 (#194) — a `constraints` key on a type it does not apply to (`pattern` on an
         * `INTEGER`, `min` on a `STRING`); `details.constraint` names the key.
         */
        const val CONSTRAINT_NOT_APPLICABLE = "pipeline.validation.constraint_not_applicable"

        /**
         * §12.7 (#194) — a malformed `constraints` block: not an object, an unknown key, a bound
         * not wire-encoded in the parameter's type, `min > max`, a length that is not a
         * non-negative integer, `min_length > max_length`. `details.reason` names which.
         */
        const val CONSTRAINT_INVALID = "pipeline.validation.constraint_invalid"

        /**
         * §12.7 (#194) — a `pattern` over 256 characters, one that does not compile, or one using
         * a construct the regex budget refuses (backreference, lookaround, possessive quantifier,
         * atomic group, the COMMENTS flag). `details.reason`: `too_long` / `syntax` /
         * `unsafe_construct`.
         */
        const val PATTERN_INVALID = "pipeline.validation.pattern_invalid"

        /**
         * §12.7 (#194) — `cardinality` other than `SINGLE`. `MULTI` is part of the declaration
         * contract (shared with the parameter engine) and refused here until the dashboard round
         * adopts list binding; any other value is not a cardinality at all.
         */
        const val CARDINALITY_UNSUPPORTED = "pipeline.validation.cardinality_unsupported"

        /**
         * §12.7 (#1124 D3) — a parameter named `end_user_id` that is not a required, single `STRING`.
         * `details.reason`: `type` / `not_required` / `cardinality`, one failure each.
         */
        const val END_USER_PARAMETER_SHAPE = "pipeline.validation.end_user_parameter_shape"

        /** §12.8 — `settings.tempdb.engine` is `H2` (v1). */
        const val TEMPDB_ENGINE_UNSUPPORTED = "pipeline.validation.tempdb_engine_unsupported"

        /** §12.8 — `settings.tempdb.config` keys are valid for the chosen engine. */
        const val TEMPDB_CONFIG_INVALID = "pipeline.validation.tempdb_config_invalid"

        /**
         * §12.8 (108) — a node's `settings.timeout_seconds` is not a positive integer, or it
         * exceeds `datapipelines.executor.node-timeout-max-seconds` (default 900).
         *
         * Refused at SAVE time rather than clamped at run time: an author who asks for 4 hours
         * and silently gets 15 minutes debugs the wrong thing. `details` carries the requested
         * value and the ceiling.
         */
        const val NODE_TIMEOUT_INVALID = "pipeline.validation.node_timeout_invalid"

        /**
         * §12.8 (156, #2) — `settings.query_timeout_seconds` (the pipeline-wide SQL statement
         * timeout) is not a positive integer, or it exceeds
         * `datapipelines.executor.node-query-timeout-max-seconds` (default 900).
         *
         * Refused at SAVE time, same reasoning as [NODE_TIMEOUT_INVALID]: a silently clamped
         * value debugs a timeout the author never asked for. `details` carries the requested
         * value and the ceiling.
         */
        const val PIPELINE_QUERY_TIMEOUT_INVALID = "pipeline.validation.pipeline_query_timeout_invalid"

        /**
         * §12.8 (156, #2) — a node's `settings.query_timeout_seconds` (this node's own SQL
         * statement timeout) is invalid: not a positive integer, greater than
         * `datapipelines.executor.node-query-timeout-max-seconds` (default 900), declared on a
         * node type that runs no SQL statement (`PIPELINE`, `CALCULATOR`), or greater than this
         * node's own effective wall-clock deadline (`settings.timeout_seconds`, else
         * `datapipelines.executor.node-timeout-seconds`) — a statement budget longer than the
         * node's own lifecycle can never be reached and is never what an author meant.
         *
         * `details` names which check failed, the requested value, and the number it was
         * compared against (the ceiling, or the node's own deadline).
         */
        const val NODE_QUERY_TIMEOUT_INVALID = "pipeline.validation.node_query_timeout_invalid"

        /**
         * §12.8 (#1287) — `settings.result` is malformed: explicit null, wrong JSON type,
         * unknown nested property, or unknown/wrong-case retention profile.
         * `details.reason` is one of `null`, `type`, `unknown_property`, `unsupported_profile`.
         */
        const val RESULT_SETTINGS_INVALID = "pipeline.validation.result_settings_invalid"

        /**
         * §12.8 (#1287) — `settings.result` declares `cache: true` or explicit `retention` on a
         * pipeline that cannot satisfy it: no caller output (`no_caller_output`, takes precedence)
         * or local graph ineligible for caching (`ineligible_graph`).
         */
        const val RESULT_OUTPUT_INVALID = "pipeline.validation.result_output_invalid"

        /**
         * §12.8 (#1287) — local result retention policy refuses release or activation of a
         * pipeline's declared profile (`details.reason`: `missing_profile`, `disabled`, `data_class`,
         * `budget`, `deadline`).
         */
        const val RESULT_POLICY_INVALID = "pipeline.validation.result_policy_invalid"

        /** §12.9 — a PIPELINE node's `pipeline.name` exists in the pipeline registry. */
        const val PIPELINE_NOT_FOUND = "pipeline.validation.pipeline_not_found"

        /** §12.9 — the pinned `pipeline.version` exists for that name. */
        const val PIPELINE_VERSION_NOT_FOUND = "pipeline.validation.pipeline_version_not_found"

        /**
         * §12.9 — a PIPELINE node pinned a lifecycle-ineligible child: release/import
         * require RELEASED; authoring admits DRAFT or RELEASED (#459).
         * A DISCARDED child version is refused in either mode.
         */
        const val PIPELINE_REFERENCE_NOT_RELEASED = "pipeline.validation.pipeline_reference_not_released"

        /** §12.9 — a PIPELINE node must not reference its containing pipeline. */
        const val PIPELINE_SELF_REFERENCE = "pipeline.validation.pipeline_self_reference"

        /**
         * §12.9 — the referenced pipeline's entity is DISCARDED (every version discarded;
         * derived since V19 — the old `is_deleted` read). Blocks NEW references at save
         * time only; existing pinned references keep resolving (D7).
         */
        const val PIPELINE_REFERENCE_DELETED = "pipeline.validation.pipeline_reference_deleted"

        /** §12.9 — a PIPELINE node carries no `source` (it runs no SQL of its own). */
        const val PIPELINE_NODE_HAS_SOURCE = "pipeline.validation.pipeline_node_has_source"

        /** §12.9 — a PIPELINE node carries no `template` (it runs no SQL of its own). */
        const val PIPELINE_NODE_HAS_TEMPLATE = "pipeline.validation.pipeline_node_has_template"

        /** §12.9 — every required-without-default child parameter is supplied. */
        const val PIPELINE_PARAMETER_UNMAPPED = "pipeline.validation.pipeline_parameter_unmapped"

        /**
         * §12.9 — every supplied key exists in the child's `parameters` or names one of its
         * CALCULATOR `context_key`s (078 A5-composition: a supplied key skips the child's node).
         */
        const val PIPELINE_PARAMETER_UNKNOWN = "pipeline.validation.pipeline_parameter_unknown"

        /**
         * §12.9 — a literal obeys the child target's §6.3 wire encoding; a `${ref}` resolves
         * against the parent's Context tiers (a declared parameter, a parent calculator
         * `context_key`, an org/platform key) to a value of the identical type. An ANY-output
         * key on either side skips the check — typed only by the run.
         */
        const val PIPELINE_PARAMETER_TYPE_MISMATCH = "pipeline.validation.pipeline_parameter_type_mismatch"

        /**
         * §12.9 (#264) — a literal coerces but breaks the child parameter's own declaration:
         * a `constraints` bound, length or pattern, or the child's declared precision/scale —
         * the composition twin of `default_invalid` (§12.7), judged by the same shared
         * validator, so a value the child's binder would refuse at run is refused at save.
         * `details.reason` names the rule, as `parameter_constraint_violation` does; the
         * value text never travels. Also the code for a same-type `${ref}` whose parent
         * descriptor does not widen losslessly into the child's (`reason: narrowing`).
         */
        const val PIPELINE_PARAMETER_INVALID = "pipeline.validation.pipeline_parameter_invalid"

        /** §12.9 — `output` is absent when the pinned child has zero caller nodes. */
        const val PIPELINE_OUTPUT_ON_SIDEEFFECT_CHILD = "pipeline.validation.pipeline_output_on_sideeffect_child"

        /** §12.9 — the static reference-tree depth is within the configured maximum. */
        const val COMPOSITION_TOO_DEEP = "pipeline.validation.composition_too_deep"

        /**
         * §12.12 (140) — a `checks[]` entry is malformed: the id fails the §15.1 identifier
         * grammar or is duplicated, the name is blank, the datasource is `tempdb` or not
         * visible to the workspace, the SQL carries a `${}` interpolation or binds an
         * undeclared parameter, the `expected.kind` is outside `value | range | rows`, or a
         * kind's required member is absent or contradictory. One code for every save-time
         * defect because to the author they are one category: this check cannot stand as
         * written.
         */
        const val CHECK_INVALID = "pipeline.validation.check_invalid"

        /**
         * §12.10 — a CALCULATOR node declares `kind` and `inputs`. A missing key mapping is
         * not reported here: [CALCULATOR_OUTPUT_SHAPE_MISMATCH] names both legal fields
         * (`context_key` / `context_keys`), which is the guidance an author needs (121).
         */
        const val CALCULATOR_NODE_INCOMPLETE = "pipeline.validation.calculator_node_incomplete"

        /** §12.10 — no other node type carries `kind`, `inputs` or `context_key`. */
        const val CALCULATOR_FIELDS_ON_NON_CALCULATOR = "pipeline.validation.calculator_fields_on_non_calculator"

        /** §12.10 — a CALCULATOR node carries no `template`, `source` or `output`. */
        const val CALCULATOR_NODE_HAS_SQL_FIELDS = "pipeline.validation.calculator_node_has_sql_fields"

        /** §12.10 — `kind` names a kind in the registry (calculators.md §2). */
        const val CALCULATOR_UNKNOWN = "pipeline.validation.calculator_unknown"

        /** §12.10 — every input the kind declares `required` is present. */
        const val CALCULATOR_INPUT_MISSING = "pipeline.validation.calculator_input_missing"

        /**
         * §12.10 — a supplied input name the kind does not declare, or a `$reference` naming a
         * Context key nothing provides.
         *
         * One code for both because they are one authoring mistake seen from two sides: the node
         * names something that is not there. `details` carries which (`input` / `reference`) and
         * what WAS available, which is the part an author acts on.
         */
        const val CALCULATOR_INPUT_UNKNOWN = "pipeline.validation.calculator_input_unknown"

        /** §12.10 — a literal input's JSON type contradicts the kind's declared input type. */
        const val CALCULATOR_INPUT_TYPE_MISMATCH = "pipeline.validation.calculator_input_type_mismatch"

        /**
         * §12.10 — a reference to another node's `context_key` from a node that does not
         * `depends_on` its producer. Covers both shapes: a calculator's `$ref` and a SQL node's
         * `:bind`. Sequencing is topology, never array order (§0.3), and without the edge the
         * reader's value depends on which node the scheduler happened to reach first.
         */
        const val CALCULATOR_INPUT_UNORDERED = "pipeline.validation.calculator_input_unordered"

        /**
         * §12.10 — `context_key` collides with a declared parameter or another node's key.
         *
         * Shadowing an org or platform key is legal (§0.2 tier 5); shadowing a PARAMETER is not,
         * because a parameter is the caller's input and a silently overwritten one makes an
         * execute request a lie.
         */
        const val CALCULATOR_OUTPUT_COLLISION = "pipeline.validation.calculator_output_collision"

        /** §12.10 / §6.1 — `context_key` matches `[a-z_][a-z0-9_]*`. */
        const val CALCULATOR_OUTPUT_NAME_INVALID = "pipeline.validation.calculator_output_name_invalid"

        /**
         * §12.10 (121) — the key mapping does not fit the kind's output shape: `context_keys`
         * on a single-output kind, `context_key` on a multi-output kind, BOTH fields present,
         * or neither. `context_key` XOR `context_keys` — one field per kind shape.
         */
        const val CALCULATOR_OUTPUT_SHAPE_MISMATCH = "pipeline.validation.calculator_output_shape_mismatch"

        /**
         * §12.10 (121) — a `context_keys` entry names an output the kind does not declare.
         * `details.known_outputs` lists the names it does.
         */
        const val CALCULATOR_OUTPUT_UNKNOWN = "pipeline.validation.calculator_output_unknown"

        /**
         * §12.10 (121) — a multi-output kind's declared output is not mapped in `context_keys`.
         * No partial mapping: a caller who needs one value still maps every output, so no
         * reader can bind a key the node never writes. `details.missing` lists the unmapped.
         */
        const val CALCULATOR_OUTPUTS_INCOMPLETE = "pipeline.validation.calculator_outputs_incomplete"

        /** §12.13 (7c, #7) — a SCRIPT node's pinned template is not `jsonata`/`javascript`. */
        const val SCRIPT_TEMPLATE_TYPE = "pipeline.validation.script_template_type"

        /** §12.13 — a SCRIPT node carries `source`; it is tempdb-only by construction. */
        const val SCRIPT_SOURCE_FORBIDDEN = "pipeline.validation.script_source_forbidden"

        /**
         * §12.13 — a SCRIPT `inputs` entry names a tempdb table no ancestor stages, or a
         * `$key` no tier and no node writes.
         */
        const val SCRIPT_INPUT_UNKNOWN = "pipeline.validation.script_input_unknown"

        /**
         * §12.13 — the node's `inputs` key set differs from the pinned contract's input names
         * (`details.missing` / `details.extra`), or a value input's Context type does not fit
         * the contract's declared type.
         */
        const val SCRIPT_INPUT_CONTRACT = "pipeline.validation.script_input_contract"

        /**
         * §12.13 — the `output` block does not fit the contract's mode: a `target` on `value`
         * mode (R3 — a value-mode SCRIPT writes a Context key only), a table mode without
         * `{ target: tempdb, table }` or `{ target: caller }`.
         */
        const val SCRIPT_OUTPUT_SHAPE = "pipeline.validation.script_output_shape"

        /** §12.13 — `output.rejects` is present but the pinned contract declares no rejects. */
        const val SCRIPT_REJECTS_UNDECLARED = "pipeline.validation.script_rejects_undeclared"

        /** §12.13 — the pinned contract declares rejects and the node's `output` names no rejects table. */
        const val SCRIPT_REJECTS_MISSING = "pipeline.validation.script_rejects_missing"

        /**
         * §12.13 (R5) — `rejects` on a `caller` output, or a rejects-declaring contract pinned
         * by a caller node. Rejects are never silently dropped.
         */
        const val SCRIPT_REJECTS_ON_CALLER = "pipeline.validation.script_rejects_on_caller"

        /** §12.13 — `strict: true` on a node whose pinned contract declares no rejects. */
        const val SCRIPT_STRICT_WITHOUT_REJECTS = "pipeline.validation.script_strict_without_rejects"

        /**
         * §12.13 (R4) — a SQL `:bind`, a calculator `inputs` `$reference` or a PIPELINE
         * `parameters` `${ref}` naming a Context key whose writer's contract output is
         * `kind: object`. An object key has ONE reader: another SCRIPT's `inputs`.
         */
        const val SCRIPT_OBJECT_KEY_BOUND = "pipeline.validation.script_object_key_bound"
    }

    /** §13.2 — pipeline import. */
    object Import {
        const val MISSING_DATASOURCE = "pipeline.import.missing_datasource"
        const val MISSING_TEMPLATE = "pipeline.import.missing_template"
        const val VERSION_CONFLICT = "pipeline.import.version_conflict"

        /** §13.2 / versioning §9.2 — declared body_hash ≠ hash recomputed from the payload body. */
        const val HASH_MISMATCH = "pipeline.import.hash_mismatch"

        /**
         * §13.2 (072, calculators design §0.5) — the imported body binds a Context key this
         * deployment does not provide, an `org_*` key the target's yml does not define. HTTP 409.
         *
         * Refused rather than defaulted, and refused at IMPORT rather than at the first run: a
         * promoted pipeline reading a made-up currency or fiscal start produces wrong numbers
         * with no error anywhere, which is the one failure shape promotion exists to prevent.
         */
        const val CONTEXT_KEY_MISSING = "pipeline.import.context_key_missing"

        /**
         * §13.2 (#1287) — a valid imported or promoted pipeline's declared result retention policy
         * is incompatible with the receiving deployment's local configuration (409, before persistence).
         * `details.reason` is one of `missing_profile`, `disabled`, `data_class`, `budget`, `deadline`.
         */
        const val RESULT_POLICY_CONFLICT = "pipeline.import.result_policy_conflict"
    }

    /** §13.3 — pipeline execution (run-time). */
    object Execution {
        const val NOT_FOUND = "pipeline.execution.not_found"
        const val PARAMETER_REQUIRED = "pipeline.execution.parameter_required"
        const val INVALID_PARAMETER_TYPE = "pipeline.execution.invalid_parameter_type"
        const val ABORTED = "pipeline.execution.aborted"
        const val TIMEOUT = "pipeline.execution.timeout"
        const val CONCURRENCY_LIMIT = "pipeline.execution.concurrency_limit"
        const val NOT_RUNNING = "pipeline.execution.not_running"
        const val INSTANCE_LOST = "pipeline.execution.instance_lost"

        /**
         * §13.3 (#1038) — the execution's structured request body is refused before any node runs:
         * a fixture that is not one bounded JSON object or array of objects, a missing body the
         * pipeline requires, a body on a pipeline that declares none, or a `parameters` key naming
         * the output of a SCRIPT node that reads the body. `details.reason` names which
         * (`malformed_json`, `invalid_encoding`, `duplicate_member`, `invalid_root`,
         * `number_out_of_range`, `too_many_bytes`, `too_deep`, `token_too_large`, `required`,
         * `not_accepted`, `override_refused`); a supplied value is never echoed. HTTP 400.
         */
        const val REQUEST_BODY_INVALID = "pipeline.execution.request_body_invalid"

        /**
         * §13.3 (121) — the caller supplied a PROPER SUBSET of a multi-output node's keys.
         * Override is all-or-nothing per node: every key supplied and the node is skipped
         * (`provided_by: "caller"` on its stats), none and it computes; some is refused before
         * any node runs, with the same shape as [INVALID_PARAMETER_TYPE]. `details` carries
         * `supplied` and `missing`. HTTP 400.
         */
        const val CALCULATOR_KEYS_PARTIAL = "pipeline.execution.calculator_keys_partial"

        /**
         * §13.3 (#194) — a supplied value (or an applied default) breaks a declared rule of its
         * parameter: a `constraints` bound, length or pattern, the pattern's read budget, or the
         * declared precision/scale. `details.reason` names the rule (`min`, `max`, `min_length`,
         * `max_length`, `pattern`, `pattern_budget`, `scale`, `precision`). HTTP 400; nothing is
         * rounded or clamped.
         */
        const val PARAMETER_CONSTRAINT_VIOLATION = "pipeline.execution.parameter_constraint_violation"

        /**
         * §13.3 (#268) — the STORED declaration of a parameter being judged is one save refuses
         * today: a `constraints` problem (`constraint_invalid`, `constraint_not_applicable`,
         * `pattern_invalid`) or a `cardinality` other than `SINGLE` (`cardinality_unsupported`).
         * Only a body saved before #194 carries one — `Parameter` ignored unknown keys then, so
         * the block rode in unchecked. Refused where the declaration is USED (a supplied value,
         * or a default being applied); `details.reasons` lists the save-time codes, and the fix
         * is to re-save the pipeline. HTTP 409: the request is well formed and the stored
         * pipeline is what conflicts with today's rules.
         */
        const val PARAMETER_DECLARATION_INVALID = "pipeline.execution.parameter_declaration_invalid"

        /** §13.8 — pre-execution reachability check failed for a referenced datasource. */
        const val DATASOURCE_UNREACHABLE = "pipeline.execution.datasource_unreachable"

        /**
         * (write-transactions §4 row 1) — run admission refused this plan's durable write set:
         * an eligible writer participates but the plan holds a second durable destination
         * (eligible, excluded or external DDL — two registrations for one server count as
         * two), an external DDL node, or a child whose body could not be read. `details.reason`
         * names which (`second_durable_destination` / `external_ddl` / `unknown_child_writes`
         * / `registration_ineligible` for a repoint discovered at enlist). Refused BEFORE any
         * business write; a run already accepted ends FAILED.
         */
        const val LOCAL_WRITE_REFUSED = "pipeline.execution.local_write_refused"

        /**
         * (write-transactions §4/§5) — the single local write transaction's commit refused
         * after every required node succeeded. The root attempts rollback; the run ends
         * FAILED. Telemetry records the outcome honestly (a lost acknowledgement is
         * `unknown`), because "a blocked database cannot justify claiming rollback".
         */
        const val LOCAL_WRITE_COMMIT_FAILED = "pipeline.execution.local_write_commit_failed"

        /**
         * §13.3 (139) — an AGENT executed a DRAFT pipeline version over MCP while one of its
         * pinned template versions is a DRAFT that was written AFTER this key's last
         * `templates_render` of it. `details.templates` carries each `{id, version, updated_at,
         * last_render}`. MCP-only: the render-then-run loop the skill describes, enforced at
         * the entry point. RELEASED pins are exempt — they cannot change.
         */
        const val TEMPLATE_UNRENDERED = "pipeline.execution.template_unrendered"
    }

    /**
     * §13.27 (#1043, published-mutation-apis §6, §7 "Runtime capture") — a workspace administrator's temporary capture
     * of a published mutation's declared transformer outputs. Every code here answers an interactive session only; no
     * value, filter text or captured output is ever echoed.
     */
    object ExecutionCapture {
        /** 409: a capture window is already active for this route and method; `details.capture_id` names it. */
        const val ALREADY_ACTIVE = "execution.capture.already_active"

        /**
         * 404: no capture window with that id on that route, or no captured detail for that execution, in the
         * selected workspace — an execution that was never captured answers exactly as an absent one.
         */
        const val NOT_FOUND = "execution.capture.not_found"

        /** 410: the execution was captured, but its private details passed their expiry (`details.expired_at`). */
        const val EXPIRED = "execution.capture.expired"

        /**
         * 400: the capture request is refused before anything is written — a GET route (`details.reason` =
         * `method_not_capturable`) or a correlation filter that is not one UUID (`correlation_id_invalid`).
         */
        const val INVALID = "execution.capture.invalid"
    }

    /** §13.4 — node execution. */
    object Node {
        const val TEMPLATE_NOT_FOUND = "pipeline.node.template_not_found"
        const val TEMPLATE_RENDER_FAILED = "pipeline.node.template_render_failed"
        const val DATASOURCE_NOT_FOUND = "pipeline.node.datasource_not_found"

        /**
         * §13.4 / mcp-server §6.2.20 — a node-run debug query named a node id the resolved
         * pipeline version does not hold (037 E2). HTTP 404. `details` carries the node id and
         * the version that was searched — after versioning, "no such node" almost always means
         * "you are looking at the released body while the node lives in the draft" (the tool's
         * E5 default already prefers the draft, so this fires mostly on genuine typos).
         */
        const val NOT_FOUND = "pipeline.node.not_found"

        /**
         * §13.4 / mcp-server §6.2.20 — a node-run debug query refused because the node cannot
         * run standalone (037 §A/E2): its `source` is `tempdb` (the staging database exists
         * only inside a full execution — use `pipelines_execute`), or it is a PIPELINE node
         * (it runs a child pipeline, not SQL). HTTP 400. `details.reason` names which
         * (`tempdb_source` / `pipeline_node`); one code because both are the same verdict —
         * this node has no standalone SQL to run.
         */
        const val STANDALONE_EXECUTION_REFUSED = "pipeline.node.standalone_execution_refused"

        /**
         * §13.4 — a write-shaped node reached execution against a datasource whose live
         * registry entry is readonly (workspaces design §6 layer 2a, D10). Same HTTP class and
         * shape as [DATASOURCE_NOT_FOUND]: the datasource resolved at write-time, but the flag
         * flipped (or the stored version predates it) — the backstop re-checks the LIVE entry
         * at node execution time so the flip window between save and run cannot ship a write.
         */
        const val DATASOURCE_READONLY = "pipeline.node.datasource_readonly"
        const val DATASOURCE_CONNECTION_FAILED = "pipeline.node.datasource_connection_failed"
        const val QUERY_EXECUTION_FAILED = "pipeline.node.query_execution_failed"

        /**
         * §13.4 — the node's statement outlived its JDBC query timeout (the datasource's
         * `query_timeout_seconds`, else `node-query-timeout-seconds`) and the driver cancelled
         * it. HTTP 504, the sibling of [Execution.TIMEOUT]. Distinct from
         * [QUERY_EXECUTION_FAILED] on purpose: "your query is too slow for the budget" and "your
         * SQL is wrong" call for different fixes, and the driver text that used to be the only
         * clue (`INTERRUPT Error: Interrupted!`, `canceling statement due to user request`,
         * `Statement was canceled`) names none of ours.
         */
        const val QUERY_TIMEOUT = "pipeline.node.query_timeout"

        /**
         * §13.4 (108) — the node outlived its WALL-CLOCK deadline
         * (`node.settings.timeout_seconds`, else `datapipelines.executor.node-timeout-seconds`)
         * and the executor stopped it. HTTP 504.
         *
         * Distinct from [QUERY_TIMEOUT], which is one *statement's* budget enforced by the
         * driver. This one is the executor's own, spans the node's whole lifecycle — render,
         * connect, execute, stage, materialize — and fires whatever the driver does: a driver
         * that ignores `Statement.cancel()` is not waited on past
         * `datapipelines.executor.cancel-grace-seconds`, so the node fails on schedule and the
         * abandoned statement is logged once. That is the difference measured in 108 §1: a
         * Postgres node stopped at its statement budget while H2 tempdb nodes in the same
         * pipeline ran minutes past it, because no bound above the statement existed.
         *
         * `details` carries `timeout_seconds`, `elapsed_ms` and `phase` — the phase is what
         * tells an author whether to make the QUERY cheaper or the STAGE smaller.
         */
        const val TIMEOUT = "pipeline.node.timeout"
        const val STAGING_FAILED = "pipeline.node.staging_failed"
        const val WRITEBACK_FAILED = "pipeline.node.writeback_failed"
        const val WRITEBACK_TARGET_MISSING = "pipeline.node.writeback_target_missing"

        /**
         * §13.4 — a PIPELINE node's child execution failed; the detail carries the child's
         * error code and execution id, so the debugging trail leads to a real execution record.
         */
        const val CHILD_EXECUTION_FAILED = "pipeline.node.child_execution_failed"

        /**
         * §13.4 — the rendered SQL references a `:name` bind parameter the execution context
         * does not declare (042 C2). Raised before anything executes: a missing value bound as
         * null would return wrong data instead of an error, so the refusal is loud and names
         * the parameter.
         */
        const val SQL_PARAMETER_MISSING = "pipeline.node.sql_parameter_missing"

        /**
         * §13.4 (#1034) — an insert could not correlate one input row with exactly one key from
         * the SAME statement: the driver returned no key, several, a column other than the
         * declared key, a null, a value of another type, or a value different from the supplied
         * `id` (a trigger rewrote it). The node fails before any output row is published; a
         * participating transaction rolls back, an ordinary connection rolls back the node's own
         * statements. `details.reason` names which.
         */
        const val DML_KEY_CORRELATION_FAILED = "pipeline.node.dml_key_correlation_failed"

        /** §13.4 (#1034) — an insert statement affected a row count other than exactly one for its input row. */
        const val DML_AFFECTED_ROWS_MISMATCH = "pipeline.node.dml_affected_rows_mismatch"

        /**
         * §13.4 (#1034) — an insert targets a dialect whose generated-key return has not been
         * qualified for one-to-one correlation (write-transactions §5). Refused before any SQL.
         */
        const val DML_INSERT_UNQUALIFIED = "pipeline.node.dml_insert_unqualified"

        /**
         * §13.4 (072) — a CALCULATOR node's evaluation failed. HTTP 500.
         *
         * Save-time validation (§12.10) has already refused everything decidable from the body,
         * so reaching here means the RUN produced the offending value: a `$reference` that
         * resolved to null, text that did not match its pattern, a zero denominator. The detail
         * carries the node id, the `kind` and the input at fault.
         */
        const val CALCULATOR_FAILED = "pipeline.node.calculator_failed"

        /**
         * §13.4 — the run-time composition-depth backstop fired. Reaching it means save-time
         * validation (§12.9 `composition_too_deep`) was bypassed, since the static depth check
         * over immutable pins should have caught the chain first.
         */
        const val COMPOSITION_DEPTH_EXCEEDED = "pipeline.node.composition_depth_exceeded"

        /**
         * §13.4 (#336) — a streamed DQL node's finalizing commit was refused, so the
         * autocommit-equivalent net effect its multi-statement author SQL is promised
         * (dag-executor §6.4.2) did not happen. HTTP 502: the failure is the source
         * connection's, not the SQL's. A success that hides it would report a node whose
         * durability is unknown as done. On a node that failed for its own reasons the commit
         * refusal rides along as a suppressed cause instead — the primary failure stays the
         * result.
         */
        const val COMMIT_FAILED = "pipeline.node.commit_failed"
    }

    /** §13.5 — staging (tempdb). */
    object Staging {
        const val VALUE_OVERFLOW = "pipeline.staging.value_overflow"
        const val PRECISION_OVERFLOW = "pipeline.staging.precision_overflow"
        const val ENGINE_UNAVAILABLE = "pipeline.staging.engine_unavailable"
        const val CREATION_FAILED = "pipeline.staging.creation_failed"
        const val CLEANUP_FAILED = "pipeline.staging.cleanup_failed"
        const val MEMORY_LIMIT_EXCEEDED = "pipeline.staging.memory_limit_exceeded"
        const val INVALID_COLUMN_NAME = "pipeline.staging.invalid_column_name"
        const val TABLE_ALREADY_EXISTS = "pipeline.staging.table_already_exists"
        const val SCRATCH_EXHAUSTED = "pipeline.staging.scratch_exhausted"
        const val SCRATCH_BLOCKED = "pipeline.staging.scratch_blocked"
        const val SCRATCH_LIMIT_EXCEEDED = "pipeline.staging.scratch_limit_exceeded"
    }

    /** §13.6 — type mapping. Warnings, not errors: they travel in the response `warnings` array. */
    object TypeMapping {
        const val UNKNOWN_SOURCE_TYPE = "type_mapping.unknown_source_type"
        const val SQL_VARIANT = "type_mapping.sql_variant"
    }

    /** §13.7 — authentication / authorization. Defined in auth.md §9; cataloged here (D5). */
    object Auth {
        const val API_KEY_MISSING = "auth.api_key.missing"
        const val API_KEY_INVALID = "auth.api_key.invalid"
        const val API_KEY_EXPIRED = "auth.api_key.expired"
        const val SESSION_INVALID = "auth.session.invalid"
        const val SESSION_EXPIRED = "auth.session.expired"

        /**
         * §13.7 (#215 slice (b)) — the handler or tool called declares no catalog permission, so
         * nothing can judge it and it is refused: a build defect the coverage guards already fail,
         * kept as the runtime defence. Replaced `auth.scope.insufficient`, which retired with scopes.
         */
        const val PERMISSION_UNDECLARED = "auth.permission.undeclared"
        const val CSRF_INVALID = "auth.csrf.invalid"
        const val LOGIN_DOMAIN_NOT_ALLOWED = "auth.login.domain_not_allowed"
        const val LOGIN_USER_INACTIVE = "auth.login.user_inactive"
        const val LOGIN_BAD_CREDENTIALS = "auth.login.bad_credentials"
        const val LOGIN_LOCKED = "auth.login.locked"
        const val PASSWORD_CHANGE_REQUIRED = "auth.password.change_required"
        const val SESSION_REQUIRED = "auth.session.required"

        /**
         * §13.7 (091) — key issuance named an expiry this surface cannot use: an unknown
         * preset, an unparseable custom date, a date already past, or `custom` with none.
         * The one `auth.api_key.` code that is a 400: the credential is fine, the body is not.
         */
        const val API_KEY_EXPIRY_INVALID = "auth.api_key.expiry_invalid"

        /**
         * §13.7 / versioning §10.6 — the promotion peer's pre-shared server key was absent,
         * malformed, or did not match. The SAME code answers a receiver with no key
         * configured: promotion is disabled there, fail-closed, and one code keeps the
         * response from distinguishing a wrong key from a disabled receiver.
         */
        const val PROMOTION_KEY_INVALID = "auth.promotion.key_invalid"

        /**
         * §13.7 — the principal's ROLE does not hold the permission the operation needs (RBAC
         * design §2, D-R1): a session's membership role, an MCP key's member role capped at author,
         * or a key's own role (`api_caller`, `promotion_receiver` — #215). Since #215 it is the ONE
         * authorization refusal: the MCP ownership rules ride it too, told apart by
         * `details.reason`. Two segments, not three: the role axis has no ENTITY dimension.
         */
        const val ROLE_REQUIRED = "auth.role_required"

        /** §13.7 — the MCP key was valid; its member's role (capped at author) does not reach the call (D-R12, #215 §4). */
        const val KEY_ISSUER_ROLE_LOST = "auth.key_issuer_role_lost"

        /**
         * §13.7 (179, D16) — on-demand issuance asked for a `user` key. User keys are minted
         * by the login/switch hook only, one per user per workspace; no surface may mint one
         * on demand. A 400: the credential is fine, the KIND is not mintable.
         */
        const val KEY_KIND_NOT_MINTABLE = "auth.key_kind_not_mintable"

        /** §13.7 — the workspace this key is pinned to has been deactivated (D-R10). */
        const val KEY_WORKSPACE_INACTIVE = "auth.key_workspace_inactive"

        /** §13.7 (keys v2 A18) — the create path named a key that already exists live in the workspace (409). */
        const val KEY_NAME_TAKEN = "auth.key_name_taken"

        /**
         * §13.7 (180, D15) — the principal's USER is deactivated: a session's or MCP key's
         * member, or an `endpoint`/`server` key's own identity (#215). One predicate judges it where the
         * credential becomes a principal; a deactivated WORKSPACE keeps the 404 rule instead.
         */
        const val PRINCIPAL_DEACTIVATED = "auth.principal_deactivated"

        /**
         * §13.7 (#847) — 503: the native Argon2 verification of a password or key secret failed for a
         * reason that is not a mismatch (allocation, a stored hash that does not decode). Fail closed,
         * counted as no attempt, and answered identically on the unknown-email path.
         */
        const val SECRET_VERIFICATION_UNAVAILABLE = "auth.secret_verification.unavailable"

        /**
         * §13.7 (#1237) — 401: the human management session lacks valid, live authenticator assurance
         * (missing claims, future/stale `mfa_at`, inactive factor, or `mfa_epoch` predating a reset).
         */
        const val MFA_REQUIRED = "auth.mfa_required"

        /**
         * §13.7 (#1237) — 503: authoritative primary PostgreSQL or the shared Redis MFA/OAuth admission
         * limiter could not be reached. Fails closed without clearing a valid session cookie.
         */
        const val AUTHORIZATION_UNAVAILABLE = "auth.authorization_unavailable"

        /**
         * §13.7 (#1237) — 429: shared MFA/OAuth admission rate limit exceeded. Carries `Retry-After`.
         */
        const val RATE_LIMITED = "auth.rate_limited"
    }

    /** §13.8 — datasource. Defined in datasources.md §9–10; cataloged here (D5). */
    object Datasource {
        const val NAME_INVALID = "datasource.validation.name_invalid"
        const val DIALECT_INVALID = "datasource.validation.dialect_invalid"
        const val JDBC_URL_MALFORMED = "datasource.validation.jdbc_url_malformed"
        const val JDBC_URL_SCHEME_INVALID = "datasource.validation.jdbc_url_scheme_invalid"
        const val PASSWORD_MISSING = "datasource.validation.password_missing"
        const val PROPERTIES_INVALID = "datasource.validation.properties_invalid"

        /**
         * §13.8 (109 §B) — a DECLARED dialect property carries an empty, whitespace-only or null
         * value: refused at register/update (and bootstrap) rather than stored as `""`. 400 —
         * the fix is the caller's; the field names the key.
         */
        const val PROPERTY_EMPTY = "datasource.validation.property_empty"

        /**
         * §13.8 (#1236) — the datasource reaches the application's own metadata database, or signs in as one of its
         * logins. 400 at save and at use: the fix is a separate database and a separate login.
         */
        const val METADATA_TARGET_FORBIDDEN = "datasource.validation.metadata_target_forbidden"
        const val QUERY_TIMEOUT_INVALID = "datasource.validation.query_timeout_invalid"
        const val DUPLICATE_NAME = "datasource.validation.duplicate_name"

        /** §13.8 — a D8 refusal: non-admin attempted `global`/readonly-on-global, or a workspace binding they are not in. */
        const val WORKSPACE_FORBIDDEN = "datasource.validation.workspace_forbidden"

        const val IN_USE = "datasource.in_use"

        /**
         * #818, #823 — the server owns the managed lake datasource and its workspace grants (§13.8): the
         * registry refuses an edit or a delete, and the REST and UI grant handlers refuse a revoke of a
         * workspace grant. 409.
         */
        const val MANAGED = "datasource.managed"

        /**
         * #841 (G0) — a datasource definition, credential, delete or grant write waited past the writer guard's
         * cumulative `lock-wait-seconds` for the datasource's prerequisite key or an affected workspace; nothing was
         * written (§13.8). 409; `details` exactly `{lock_wait_seconds}`.
         */
        const val WRITE_BUSY = "datasource.write.busy"
        const val NOT_FOUND = "datasource.not_found"
        const val DRIVER_NOT_LOADED = "datasource.driver_not_loaded"

        /**
         * A customer-database connection was requested while a METADATA transaction was open on
         * the thread — refused by design (056 §E.2; the model is dag-executor §16). A server
         * fault, not a caller error: nothing a caller sends can produce it.
         */
        const val LEASE_IN_TRANSACTION = "datasource.lease_in_transaction"

        /** §13.8 (089 §A) — a lake-table operation was attempted on a datasource whose dialect is not `LAKE`. */
        const val LAKE_DIALECT_REQUIRED = "datasource.validation.lake_dialect_required"

        /** §13.8 (089 §A) — a lake table's `namespace` fails the segment grammar (the §4.1 segment, minus `.`). */
        const val LAKE_NAMESPACE_INVALID = "datasource.validation.lake_namespace_invalid"

        /** §13.8 (089 §A) — a lake table's `name` fails the segment grammar. */
        const val LAKE_NAME_INVALID = "datasource.validation.lake_name_invalid"

        /** §13.8 (089 §A) — a lake table's `format` is not `parquet` or `iceberg` (metadata-db §4.15's closed set). */
        const val LAKE_FORMAT_INVALID = "datasource.validation.lake_format_invalid"

        /** §13.8 (089 §A) — a lake table's `location` fails the scheme allowlist or the total injection refusal. */
        const val LAKE_LOCATION_INVALID = "datasource.validation.lake_location_invalid"

        /** §13.8 (089 §A) — an import manifest URL outside the datasource's own endpoint/bucket (the SSRF boundary). */
        const val LAKE_MANIFEST_URL_FORBIDDEN = "datasource.validation.lake_manifest_url_forbidden"

        /** §13.8 (089 §A) — the (datasource, namespace, name) triple is already registered (409). */
        const val LAKE_TABLE_DUPLICATE = "datasource.lake_table_duplicate"

        /** §13.8 (089 §A) — unregister named a lake table that is not registered (404). */
        const val LAKE_TABLE_NOT_FOUND = "datasource.lake_table_not_found"

        /**
         * §13.8 — the datasource exists on the instance but is not GRANTED to the caller's
         * workspace (D-R7). A 404, because an ungranted datasource is INVISIBLE: "this exists,
         * you may not see it" turns the flat, global datasource namespace into an enumeration
         * oracle one request at a time.
         */
        const val GRANT_REQUIRED = "datasource.grant_required"

        /**
         * §13.8 (123 §A) — a table-addressed read (columns, table stats, preview rows) named a
         * table the namespace's catalog listing does not contain (404). Where the dialect's
         * catalog is complete the table does not exist; where it is privilege-filtered the table
         * may only be invisible to the datasource's credentials — the message says which, and
         * names the nearest listed table when one is close.
         */
        const val TABLE_NOT_FOUND = "datasource.table_not_found"

        /**
         * §13.8 (123 §A) — the table IS in the catalog listing but the read failed with a
         * permission SQLSTATE: the datasource's credentials cannot read it (403). A table on a
         * GRANTED datasource is not invisible — the listing already told the caller it exists —
         * so, unlike [GRANT_REQUIRED], saying "exists, not for you" leaks nothing.
         */
        const val TABLE_FORBIDDEN = "datasource.table_forbidden"

        /**
         * §13.8 (109 §A) — a pipeline node referenced a registered lake table whose connect-time
         * view creation is recorded as failed (`lake_tables.last_error`, V20): the table's view
         * is skipped on every connection, so the engine could only answer "table not found".
         * 502 — a party behind us (the object store's content) failed; `details` carry `table`
         * and the recorded `last_error`.
         */
        const val LAKE_TABLE_UNAVAILABLE = "datasource.lake.table_unavailable"

        /**
         * §13.8 (109 §A) — a lake-table registration/import named a table the pre-flight could
         * not read (its view would not create, or a one-row scan through it failed). Refused
         * BEFORE storing, with the bounded engine error as the message — 400: the fix is the
         * caller's (the location, the format, the file).
         */
        const val LAKE_TABLE_UNREADABLE = "datasource.validation.lake_table_unreadable"

        /**
         * §13.8 (158, #129) — a LAKE pool build whose registry's EVERY table was refused at the
         * SQL-emission boundary (an unmappable namespace, an unutterable location, an unknown
         * format): nothing would be queryable, so the build is refused instead of serving a pool
         * whose search path and views are all absent. The message names every refused table and
         * its reason; each refusal is also recorded on its registry row. 400 like the validation
         * family: the fix is the operator's registered content.
         */
        const val LAKE_NO_HEALTHY_TABLES = "datasource.validation.lake_no_healthy_tables"
    }

    /** §13.9 — template. Defined in templates.md §7; cataloged here (D5). */
    object Template {
        const val SYNTAX_ERROR = "template.validation.syntax_error"
        const val DANGEROUS_CONSTRUCT = "template.validation.dangerous_construct"
        const val ID_INVALID = "template.validation.id_invalid"

        /**
         * §13.9 (094) — the template twin of
         * [Validation.NEW_ROOT_REQUIRES_CONFIRMATION]: an AGENT asked to create a template
         * under a top-level folder that has nothing in it yet, without `confirm_new_root: true`.
         */
        const val NEW_ROOT_REQUIRES_CONFIRMATION = "template.validation.new_root_requires_confirmation"
        const val DIALECT_INVALID = "template.validation.dialect_invalid"

        /**
         * §13.9 (046, template-hierarchy-design §5.2/§7) — `dialect` is present on a
         * `type='html'` template. Deliberately distinct from [DIALECT_INVALID] (unknown
         * dialect value): a different failure gets a different, greppable code.
         */
        const val DIALECT_NOT_ALLOWED = "template.validation.dialect_not_allowed"

        /**
         * §13.9 (046, template-hierarchy-design §5.4) — `type` is not `sql` or `html`. The
         * wire-value refusal for the new optional field, exactly the [DIALECT_INVALID] pattern;
         * without it an unknown value would surface as a raw Jackson enum-coercion failure.
         */
        const val TYPE_INVALID = "template.validation.type_invalid"

        /**
         * §13.9 (046, template-hierarchy-design §5.3) — a payload attempted to change a
         * template's `type`, which is fixed at creation and identical across every version.
         */
        const val TYPE_IMMUTABLE = "template.validation.type_immutable"

        /**
         * §13.9 — the body contains an HTML entity for a SQL operator (`&lt;`, `&gt;`, `&amp;`,
         * `&quot;`, `&#39;`). No SQL dialect reads those; a body carrying one was HTML-escaped
         * somewhere between the author and the server (an agent client, a copy from a rendered
         * page) and would fail at execution with an H2/driver syntax error far from its cause
         * (pipeline-3 audit, 2026-09-11: `WHERE rn &lt;= :top_n`). Refused at save with the
         * entity named, so the fix is one edit and not a full run.
         */
        const val HTML_ENTITY = "template.validation.html_entity"
        const val ENGINE_UNSUPPORTED = "template.validation.engine_unsupported"
        const val SCHEMA_VERSION_UNSUPPORTED = "template.validation.schema_version_unsupported"
        const val IS_LIBRARY_WITHOUT_MACROS = "template.validation.is_library_without_macros"
        const val IMPORT_NOT_FOUND = "template.validation.import_not_found"
        const val IMPORT_NOT_LIBRARY = "template.validation.import_not_library"
        const val IMPORT_CYCLE = "template.validation.import_cycle"
        const val IMPORT_DEPTH_EXCEEDED = "template.validation.import_depth_exceeded"
        const val DUPLICATE_ALIAS = "template.validation.duplicate_alias"

        /**
         * §13.9 — a declared pipeline parameter name appears inside a `${}` interpolation
         * (042 B2): declared parameters are values and must be referenced as `:name`, bound
         * as SQL parameters. Interpolation is for structure only, and this refusal is what
         * makes the bind form the *only* way a value can reach SQL from a new template.
         */
        const val PARAMETER_INTERPOLATED = "template.validation.parameter_interpolated"

        /**
         * §13.9 — name already exists in this workspace (UNIQUE(workspace_id, name),
         * soft-deleted included); mirrors `pipeline.validation.duplicate_name`.
         */
        const val DUPLICATE_NAME = "template.validation.duplicate_name"

        const val NOT_FOUND = "template.not_found"

        /**
         * §13.9 (040 D4) — delete refused while any pipeline version pins any version of the
         * template (the any-version scan; `details` names the referencing pipelines, nodes and
         * carrying pipeline versions). The `datasource.in_use` / `workspace.in_use` shape: an
         * in-use refusal, not a validation failure. Soft delete stays the only deletion — this
         * code guards it, it does not harden it into hard deletion.
         */
        const val IN_USE = "template.in_use"

        /** §13.9 / versioning §4.2 — hash precondition failed on a template draft mutation. */
        const val VERSION_CONFLICT = "template.version.conflict"

        /** §13.9 / versioning §3 — release/discard requested but no DRAFT version exists. */
        const val VERSION_NOT_DRAFT = "template.version.not_draft"

        /**
         * §13.9 / versioning §3.1 (101) — discard targeted a version that is not RELEASED
         * (a DRAFT is purged, never discarded; a DISCARDED version is already retired).
         */
        const val VERSION_NOT_RELEASED = "template.version.not_released"

        /** §13.9 / versioning §3.1 (101) — restore targeted a version that is not DISCARDED. */
        const val VERSION_NOT_DISCARDED = "template.version.not_discarded"

        /**
         * §13.9 / versioning §3.5 (101, D57) — the purge path refused: a RELEASED version
         * is never purged, and an entity holding any non-draft version is never purged.
         * Discard is per version, the entity stays; restore or release something first.
         */
        const val VERSION_LAST_RELEASE = "template.version.last_release"

        /**
         * §13.9 / versioning §3.4 (101, D60) — manual switch targeted a version that is not
         * a live, posture-eligible version (DISCARDED, or a DRAFT under a hardened posture).
         */
        const val VERSION_NOT_ELIGIBLE = "template.version.not_eligible"

        /**
         * §13.9 / ui-screens §5.1 typed-confirm (102) — the typed-confirm guard on the
         * irreversible template purge dialogs: the `confirm` form field did not name what
         * the dialog asked the user to type (the version, or the template name on the
         * entity purge). Checked BEFORE the lifecycle service runs.
         */
        const val VERSION_CONFIRM_MISMATCH = "template.version.confirm_mismatch"

        /**
         * §13.13 / versioning §5.5 — the template-surface mirror of
         * `pipeline.authoring.disabled`.
         */
        const val AUTHORING_DISABLED = "template.authoring.disabled"

        /**
         * §13.9 (7b, transform-nodes design §2.1 / D-T9) — a script-typed template
         * (`jsonata` / `javascript`) carried `imports` or `is_library`, or its body contains a
         * Freemarker construct (`${`, `<#`, `<@`). A script body is evaluated, never
         * rendered; `details` names which (`imports`, `is_library`, `body`).
         */
        const val FREEMARKER_FORBIDDEN = "template.validation.freemarker_forbidden"

        /**
         * §13.9 (7b, transform-nodes design §2.2) — the `contract` block failed a §2.2 rule;
         * `details.rule` names which (`row_mode_inputs`, `type_unsupported`,
         * `mode_output_mismatch`, `empty_case_missing`, `row_case_lists_table`, …).
         */
        const val CONTRACT_INVALID = "template.contract_invalid"

        /**
         * §13.9 (7b, transform-nodes design §2.2) — an invariant does not compile, or produced
         * a non-boolean on a test case; `details` names the invariant (and the case).
         */
        const val INVARIANT_INVALID = "template.invariant_invalid"

        /**
         * §13.9 (7b, transform-nodes design §8.1) — a test case failed at save or release:
         * `details` names the case, the assertion, and a diff bounded to 2 000 chars.
         */
        const val TEST_FAILED = "template.test_failed"

        /**
         * §13.9 (7b, transform-nodes design §2.2) — `contract` / `invariants` / `tests` on an
         * `sql` / `html` template: the blocks belong to the script types only.
         */
        const val BLOCKS_NOT_ALLOWED = "template.blocks_not_allowed"

        /**
         * §13.9 (7b, transform-nodes design §9.1) — `templates_render` / `POST
         * /api/v1/templates/render` on a script type; `details.use` points at
         * `templates_evaluate`.
         */
        const val RENDER_NOT_APPLICABLE = "template.render_not_applicable"

        /**
         * §13.9 (7e, transform-nodes design §2.3) — an `implements` entry does not resolve to a
         * learned fact the writing workspace may cite: absent, invisible from the workspace, a
         * DATASOURCE fact, or a WORKSPACE fact of a kind other than `definition`, `exclusion`
         * or `preference`. One answer for all of them — not-found semantics, never "it exists
         * but you cannot see it"; `details.fact_id` names the first offending entry.
         */
        const val IMPLEMENTS_UNRESOLVED = "template.implements_unresolved"

        /** §13.9 — 409: a visible missing/discarded pin or an unticked required draft; shared `blockers` details. */
        const val RELEASE_DEPENDENCY_NOT_RELEASED = "template.release.dependency_not_released"

        /** §13.9 — 409: a consented snapshot fact changed between the preview and the submit. */
        const val RELEASE_PLAN_CONFLICT = "template.release.plan_conflict"

        /** §13.9 — 428: cascade consent without a preview `tree_hash`. */
        const val RELEASE_PLAN_REQUIRED = "template.release.plan_required"

        /** §13.9 — 400: a malformed digest or selection, unknown or duplicate ids, or incompatible aliases. */
        const val RELEASE_PLAN_INVALID = "template.release.plan_invalid"

        /** §13.9 — 409: the closure repeats an exact node on its active path. */
        const val RELEASE_DEPENDENCY_CYCLE = "template.release.dependency_cycle"

        /** §13.9 — 422: the complete closure exceeds a configured bound; `details.limit`, `details.maximum`. */
        const val RELEASE_DEPENDENCY_LIMIT = "template.release.dependency_limit"

        /** §13.9 — 409: the workspace mutation guard's lock wait ran out; nothing was written. */
        const val RELEASE_BUSY = "template.release.busy"

        /** Record §25.4 erratum (6): the planning walk's metadata deadline expired — 503, `Retry-After: 5`, no partial plan. */
        const val RELEASE_METADATA_UNAVAILABLE = "template.release.metadata_unavailable"
    }

    /** §13.10 — result retrieval. Defined in rest-api.md §7; cataloged here (D5/D9). */
    object Result {
        const val EXECUTION_NOT_FOUND = "result.execution_not_found"
        const val EXECUTION_INCOMPLETE = "result.execution_incomplete"
        const val EXECUTION_FAILED = "result.execution_failed"
        const val EXPIRED = "result.expired"
        const val FORMAT_UNSUPPORTED = "result.format_unsupported"
        const val TOO_LARGE = "result.too_large"
        const val STORAGE_UNAVAILABLE = "result.storage_unavailable"

        /**
         * §13.10 (#1287) — local result retention binding is unavailable or workspace budget is
         * exhausted before starting policy-controlled work (503).
         * `details.reason` is one of `missing_profile`, `disabled`, `data_class`, `budget`, `deadline`.
         */
        const val POLICY_UNAVAILABLE = "result.policy_unavailable"
    }

    /**
     * §13.21 (#279) — request limits. Two-segment like `rate_limit.exceeded`: the domain has
     * no entity dimension — the request body itself is the thing refused. Raised by `web`'s
     * request-body cap filter, before any handler and before any parser.
     */
    object Request {
        /**
         * §13.21 — the request body is larger than `datapipelines.web.max-request-bytes`.
         * HTTP 413, refused at the filter on both JSON surfaces (`/api/v1` and `/mcp`),
         * before authentication reads a principal and before any parser reads the body.
         * `details.limit_bytes` names the cap in effect.
         */
        const val BODY_TOO_LARGE = "request.body_too_large"

        /**
         * §13.21 (#504b) — a search needle (`q`) longer than [co.datapipelines.pipeline.SearchNeedle.MAX_LENGTH]
         * after trimming. HTTP 400 on every REST surface that reads a `q`, `-32602 invalid params`
         * on both MCP list tools — one rule, one code, wherever a search term arrives.
         * `details.limit` names the bound and `details.length` the refused length.
         */
        const val QUERY_TOO_LONG = "request.query_too_long"
    }

    /**
     * §13.24 (#464) — the session-only navigation trees (rest-api §24). Three segments: the
     * refused thing is the tree request or the view it reads, never an artifact family. Raised by
     * `web`'s tree controller and projection; the static messages echo no caller input.
     */
    object Navigation {
        /**
         * §13.24 — 400: a malformed, foreign or stale continuation, a parent outside its root, or a
         * path or search shape the tree refuses. The client retries from the beginning.
         */
        const val REQUEST_INVALID = "navigation.request.invalid"

        /**
         * §13.24 — 503, retryable: the caller's promotion view cannot be computed (its promotion
         * target's inventory could not be read). `Retry-After` names the wait; logged at WARN.
         */
        const val VIEW_UNAVAILABLE = "navigation.view.unavailable"

        /** §13.24 — 503: one node's metadata alone exceeds the tree's 1 MiB page budget. */
        const val METADATA_TOO_LARGE = "navigation.metadata.too_large"
    }

    /**
     * The session-only dependency tree routes, `GET /api/v1/dependencies/<family>` (#875 G4; rest-api "Dependency trees",
     * dependency-graph record §11.1). Three segments, like [Navigation]: the refused thing is the tree request or the
     * metadata read behind it, never an artifact family — a hidden or absent ROOT answers its family's own not-found code.
     * Raised by `web`'s dependency tree service; the static messages echo no caller input. Only codes live here: every
     * string constant of this object is a catalogued code to `PipelineErrorCodesSpecDriftTest` and to the MCP
     * `core-error-codes` generator, so the `details.reason` tokens stay G1's `RefusalReason` and the `details` keys
     * stay with the service.
     */
    object Dependencies {
        /**
         * 400: the request does not name one root the family's route can read. `details.field` names the query field
         * (`name`, `id`, `version`) and `details.reason` one of G1's `RefusalReason` tokens — never the refused value.
         */
        const val REQUEST_INVALID = "dependencies.request.invalid"

        /**
         * 503, retryable: the metadata walk ran out of its deadline, a statement hit its bound, or a provider's read
         * failed. No partial tree is answered. `Retry-After` names the wait; logged at WARN without a stack.
         */
        const val METADATA_UNAVAILABLE = "dependencies.metadata.unavailable"

        /**
         * 503: the projected tree is larger than `max-wire-bytes` although the walk stayed inside its traversal limits — the
         * configured limits and byte budget disagree. Never a truncated tree; logged at ERROR with a stack.
         */
        const val RESPONSE_TOO_LARGE = "dependencies.response.too_large"
    }

    /** §13.11 — rate limiting / idempotency. */
    object Limits {
        /** Single code for every layer — REST, MCP, login (D5). */
        const val RATE_LIMIT_EXCEEDED = "rate_limit.exceeded"

        /**
         * §13.11 (083, owner ruling 2026-09-06) — the limiter itself could not decide, so the
         * request is refused rather than admitted.
         *
         * Deliberately a DIFFERENT code from [RATE_LIMIT_EXCEEDED] at the same 429: a client that
         * cannot tell "you are over your budget" from "the limiter is down" backs off identically
         * to both, and only one of them is its own doing. The distinct code is what lets an agent
         * retry an outage while honouring a real throttle, and what lets an operator alert on the
         * second without drowning in the first.
         */
        const val RATE_LIMIT_UNAVAILABLE = "rate_limit.unavailable"
        const val IDEMPOTENCY_KEY_REUSED = "idempotency.key_reused_for_different_request"

        /**
         * #1039 (published-mutation-apis §4) — 503: a published mutation's durable reservation could not be read or
         * recorded, or its state is indeterminate. Refused BEFORE any new business SQL: without a reservation the
         * platform cannot promise a retry will not run the request twice, so it runs nothing.
         */
        const val IDEMPOTENCY_RESERVATION_UNAVAILABLE = "idempotency.reservation_unavailable"
    }

    /**
     * §13.12 — workspace resolution and CRUD (design 2026-08-16-workspaces §5/§7/§8/§9).
     * The resolution codes are raised by the `auth` module's resolution layer; the CRUD
     * codes by the workspace REST surface. The `auth`-side constants mirror these exactly
     * and `AuthErrorSpecDriftTest` asserts both against the doc — the same duplication
     * pattern as [Auth] vs §13.7.
     */
    object Workspace {
        /**
         * §13.12 — the principal has NO active workspace at all (zero memberships). Not the
         * answer for an ADDRESSED workspace: since D-R5 that is [NOT_FOUND], and this code
         * survives only where no name was supplied and so none can leak.
         */
        const val MEMBERSHIP_REQUIRED = "workspace.membership_required"

        /** §13.12 — `DP-Workspace` on an API-key request; a key's workspace is pinned at issuance (D3). */
        const val HEADER_FORBIDDEN = "workspace.header_forbidden"

        /**
         * §13.12 — an API-key principal reached a session-only workspace action (the UI's
         * create/members/delete/switch). A key cannot hold — let alone mint — a
         * `dp_session`, and `switch` mints one from the USER's scopes, so the class of
         * action is refused for the credential outright (025 A2; the 96240ed hotfix
         * carried `workspace.header_forbidden` as the interim code).
         */
        const val SESSION_REQUIRED = "workspace.session_required"

        /**
         * §13.12 — the addressed workspace does not exist FOR THIS CALLER (D-R5): unknown name,
         * non-member, or deactivated, all one answer so nothing about a workspace is probeable.
         * Also refuses a promotion batch naming a workspace the receiver does not have (O-4).
         */
        const val NOT_FOUND = "workspace.not_found"

        /** §13.12 — the membership change would leave the workspace with no admin. */
        const val LAST_ADMIN = "workspace.last_admin"

        /** §13.12 — the caller addressed their OWN membership (role, key, removal); somebody else does that (#208). */
        const val SELF_MEMBERSHIP = "workspace.self_membership"

        /** §13.12 — a super admin addressed a DEACTIVATED workspace on a path that must refuse it. */
        const val INACTIVE = "workspace.inactive"

        /**
         * §13.12 — the invitation addressed does not exist (113): revoked already, never
         * created, or created for another workspace. Its own code rather than [NOT_FOUND]:
         * the WORKSPACE resolved fine, so the not-found thing is the invitation — and a
         * caller probing emails must not be able to use the workspace's 404 to tell an
         * existing invitation from a missing workspace.
         */
        const val INVITATION_NOT_FOUND = "workspace.invitation.not_found"

        /** §13.12 — workspace name fails `[a-z0-9_-]+`, 1–63. */
        const val NAME_INVALID = "workspace.validation.name_invalid"

        /** §13.12 — workspace name exists (global namespace, soft-deleted included). */
        const val DUPLICATE_NAME = "workspace.validation.duplicate_name"

        /**
         * §13.12 — delete blocked: workspace still owns non-deleted
         * pipelines/templates/datasources. Deactivation (D-R10) needs no such check: it
         * purges nothing.
         */
        const val IN_USE = "workspace.in_use"

        /** The workspace writer wait expired before deletion (§13.12). */
        const val WRITE_BUSY = "workspace.write.busy"
    }

    /** §13.28 — private page operations. */
    object Page {
        const val INVALID_DESIGN = "page.invalid_design"
        const val RESERVED_SELECTOR = "page.reserved_selector"
        const val INVALID_REQUEST = "page.invalid_request"
        const val UNSAFE_HTML = "page.unsafe_html"
        const val INVALID_ASSET = "page.invalid_asset"
        const val AUTHORING_DISABLED = "page.authoring_disabled"
        const val NOT_FOUND = "page.not_found"
        const val LIMIT_EXCEEDED = "page.limit_exceeded"
        const val CONFLICT = "page.conflict"
        const val REQUIREMENT_MISSING = "page.requirement_missing"
        const val ENROLLMENT_REQUIRED = "page.enrollment_required"
        const val INCOMPATIBLE = "page.incompatible"
        const val RECOVERY_HOLD = "page.recovery_hold"
        const val BUSY = "page.busy"
        const val BINDING_INVALID = "page.binding_invalid"
        const val UNAVAILABLE = "page.unavailable"
        const val RELEASE_BUSY = "page.release.busy"
        const val RELEASE_METADATA_UNAVAILABLE = "page.release.metadata_unavailable"
    }

    /** §13.29 — private shape operations. */
    object Shape {
        const val INVALID_DESIGN = "shape.invalid_design"
        const val AUTHORING_DISABLED = "shape.authoring_disabled"
        const val NOT_FOUND = "shape.not_found"
        const val CONFLICT = "shape.conflict"
        const val RELEASE_BUSY = "shape.release.busy"
        const val RELEASE_METADATA_UNAVAILABLE = "shape.release.metadata_unavailable"
    }

    /** §13.30 — private editorial content operations. */
    object Content {
        const val INVALID_RECORD = "content.invalid_record"
        const val NOT_FOUND = "content.not_found"
        const val CONFLICT = "content.conflict"
        const val QUOTA = "content.quota"
    }

    /**
     * §13.13 — the draft/release version lifecycle and environment promotion
     * (versioning.md). Semantics live there; this object is the constant spelling.
     */
    object Versioning {
        /** §13.13 / versioning §4.2 — hash precondition failed; another writer got there first. */
        const val VERSION_CONFLICT = "pipeline.version.conflict"

        /** §13.13 / versioning §3 — release or discard requested but no DRAFT version exists. */
        const val NOT_DRAFT = "pipeline.version.not_draft"

        /**
         * §13.13 / versioning §3.1 (101) — discard targeted a version that is not RELEASED
         * (a DRAFT is purged, never discarded; a DISCARDED version is already retired).
         */
        const val NOT_RELEASED = "pipeline.version.not_released"

        /** §13.13 / versioning §3.1 (101) — restore targeted a version that is not DISCARDED. */
        const val NOT_DISCARDED = "pipeline.version.not_discarded"

        /**
         * §13.13 / versioning §3.5 (101, graph rule 1) — discard or purge refused: a LIVE
         * (non-discarded) version of another pipeline — or, since #320, of a DASHBOARD whose
         * source pins it — exact-pins this version. `details` names the pinning entities:
         * `pinned_by` the pipelines, `referencing_dashboards` the dashboards.
         */
        const val PINNED = "pipeline.version.pinned"

        /**
         * §13.13 / versioning §3.5 (101, D57) — the purge path refused: a RELEASED version
         * is never purged, and an entity holding any non-draft version is never purged.
         * Discard is per version, the entity stays; restore or release something first.
         */
        const val LAST_RELEASE = "pipeline.version.last_release"

        /**
         * §13.13 / versioning §3.4 (101, D60) — manual switch targeted a version that is
         * not a live, posture-eligible version (DISCARDED, missing, or a DRAFT under a
         * hardened posture).
         */
        const val NOT_ELIGIBLE = "pipeline.version.not_eligible"

        /**
         * §13.13 / ui-screens §5.1 typed-confirm (102) — the typed-confirm guard on the
         * irreversible purge dialogs: the `confirm` form field did not name the version the
         * dialog asked the user to type. Checked BEFORE the lifecycle service runs.
         */
        const val CONFIRM_MISMATCH = "pipeline.version.confirm_mismatch"

        /** §13.13 — 409: a visible missing/discarded pin or an unticked required draft; shared `blockers` details. */
        const val RELEASE_DEPENDENCY_NOT_RELEASED = "pipeline.release.dependency_not_released"

        /** §13.13 — 409: a consented snapshot fact changed between the preview and the submit. */
        const val RELEASE_PLAN_CONFLICT = "pipeline.release.plan_conflict"

        /** §13.13 — 428: cascade consent without a preview `tree_hash`. */
        const val RELEASE_PLAN_REQUIRED = "pipeline.release.plan_required"

        /** §13.13 — 400: a malformed digest or selection, unknown or duplicate ids, or incompatible aliases. */
        const val RELEASE_PLAN_INVALID = "pipeline.release.plan_invalid"

        /** §13.13 — 409: the closure repeats an exact node on its active path. */
        const val RELEASE_DEPENDENCY_CYCLE = "pipeline.release.dependency_cycle"

        /** §13.13 — 422: the complete closure exceeds a configured bound; `details.limit`, `details.maximum`. */
        const val RELEASE_DEPENDENCY_LIMIT = "pipeline.release.dependency_limit"

        /** §13.13 — 409: the workspace mutation guard's lock wait ran out; nothing was written. */
        const val RELEASE_BUSY = "pipeline.release.busy"

        /** Record §25.4 erratum (6): the planning walk's metadata deadline expired — 503, `Retry-After: 5`, no partial plan. */
        const val RELEASE_METADATA_UNAVAILABLE = "pipeline.release.metadata_unavailable"

        /**
         * §13.13 (7e, transform-nodes design §8.2) — a WARNING, never an error: the released
         * pipeline pins a template version that reads `needs_review` (it cites a retired learned
         * fact). Carried in the release response's `warnings` array and the release dialog's pin
         * row; the release proceeds — a fact edit never blocks a release on its own. Never
         * returned as an error status (`ApiErrorCatalog.NEVER_RETURNED_LIVE`, the §13.6 shape).
         */
        const val RELEASE_TEMPLATE_NEEDS_REVIEW = "pipeline.release.template_needs_review"

        /** §13.13 / versioning §10.3 — promotion selected a non-RELEASED version. */
        const val PROMOTION_NOT_RELEASED = "pipeline.promotion.not_released"

        /** §13.13 / versioning §10.3 — push of a version not newer than the target's current. */
        const val PROMOTION_NOT_NEWER = "pipeline.promotion.not_newer"

        /**
         * §13.13 / versioning §10.1 (#523, promotion-tree-walk R4.1) — 409: the target reports fewer promotion steps
         * than the selection needs (an older target, or an API at level 1). `details.required`, `details.reported`.
         */
        const val PROMOTION_STEPS_UNSUPPORTED = "pipeline.promotion.steps_unsupported"

        /** §13.13 — 409: the protected selection guard refused or could not classify a direct pointer switch. */
        const val PROMOTION_ACTIVATION_CONFLICT = "pipeline.promotion.activation_conflict"

        /** §13.13 (#523, R10) — 409: a push without `envelope_version: 1` — an older sender; refused whole, nothing written. */
        const val PROMOTION_SENDER_OUTDATED = "pipeline.promotion.sender_outdated"

        /**
         * §13.13 (#1291, A2/A3) — 409: an existing step key or stopped marker was retried with a different
         * recomputed `payload_sha256` or changed `plan_sha256` (including a changed body with the old digest). No write.
         */
        const val PROMOTION_RECEIPT_CONFLICT = "pipeline.promotion.receipt_conflict"

        /**
         * §13.13 (#523, R10) — 400: a step the receiver cannot read as one object, or one group, of one family.
         * `details.reason` names the rule; a step that cannot be read is a bad request whatever the target holds.
         */
        const val PROMOTION_STEP_MALFORMED = "pipeline.promotion.step_malformed"

        /**
         * §13.13 (#523, R7.4) — 409: a release that was stored at the receiver's first look was gone under the guard.
         * `details.object`, `details.version`; nothing of the step was written.
         */
        const val PROMOTION_TARGET_CHANGED = "pipeline.promotion.target_changed"

        /**
         * §13.13 (#523, R4.3, R11) — 409: planning stopped at one of its two limits before any push. `details.limit`,
         * `details.maximum`; reported alone.
         */
        const val PROMOTION_PLAN_LIMIT_EXCEEDED = "pipeline.promotion.plan_limit_exceeded"

        /**
         * §13.13 (#523, R3, R4.4) — 409: the planned releases cannot be put in an order of steps (`release_cycle`), or
         * objects that need each other belong to different families (`mixed_families`). Before any push.
         */
        const val PROMOTION_CANNOT_BE_ORDERED = "pipeline.promotion.cannot_be_ordered"

        /**
         * §13.13 (#523, R4.4) — 409: the name an object would show on the target is held there by another object of its
         * family. Before any push.
         */
        const val PROMOTION_NAME_HELD = "pipeline.promotion.name_held"

        /**
         * §13.13 (#523, R4a) — 409: a release pins a pipeline by a name the target does not know that pipeline by
         * (`established`), or will not know it by after this selection (`not_yet_named`). Before any push.
         */
        const val PROMOTION_PIN_NAME_UNKNOWN = "pipeline.promotion.pin_name_unknown"

        /**
         * §13.13 (#523, R7.4) — 409: the receiver found another object under a name a pin names.
         * `details.family`, `details.key`, `details.expected_id`, `details.found_id`.
         */
        const val PROMOTION_PIN_IDENTITY_MISMATCH = "pipeline.promotion.pin_identity_mismatch"

        /**
         * §13.13 / versioning §10.5 — the batch references datasource names the target does
         * not have. Collected across the WHOLE batch and reported once, before anything is
         * pushed, so a missing name never leaves the target half-promoted.
         */
        const val PROMOTION_MISSING_DATASOURCES = "pipeline.promotion.missing_datasources"

        /**
         * §13.13 / versioning §10.5 (#778, dp-lake §7) — a promoted pipeline or parameter-set version reads a lake table
         * the RECEIVER's registry does not hold. Checked by the receiver inside the batch transaction against the
         * versions the batch landed, collected across the whole batch and reported once; the batch rolls back whole.
         */
        const val PROMOTION_LAKE_TABLE_UNAVAILABLE = "pipeline.promotion.lake_table_unavailable"

        /**
         * §13.13 / versioning §10.1 (D7) — promotion into a deployment whose authoring
         * capability is ON. Dev is where drafts live; a receiver never authors. Raised by the
         * RECEIVER, so a misconfigured sender cannot push into an authoring deployment.
         */
        const val PROMOTION_TARGET_IS_AUTHORING = "pipeline.promotion.target_is_authoring"

        /**
         * §13.13 / versioning §10 — the SENDER could not reach its target, or the target
         * answered something that is not this API. A transport failure, never a refusal: a
         * receiver that refuses does so with its own §13 code, which the sender re-raises
         * verbatim rather than flattening into this one.
         */
        const val PROMOTION_TARGET_UNREACHABLE = "pipeline.promotion.target_unreachable"

        /**
         * §13.13 / versioning §5.5 — an authoring write (create, update/draft, release,
         * discard, delete) on a deployment with `datapipelines.deployment.authoring-enabled=false`. Drafts
         * are a capability of authoring environments; a promotion receiver never authors
         * (D7), so its write path refuses, naming the reason. Reads, execution and import
         * are unaffected.
         */
        const val AUTHORING_DISABLED = "pipeline.authoring.disabled"
    }

    /**
     * §13.14 — published endpoints (published-endpoints design, round 074): a released pipeline
     * served as `GET /api/{category}/{version}/{path}` (R-EP5, 172 — the old fixed-letter root is retired).
     *
     * Two families in one object because they are one surface:
     *  - the bare `endpoint.*` codes are **publish-time and resolution-time** refusals — the path
     *    grammar, the read-only rule, the key model;
     *  - `endpoint.request.*` are the **request validator's** (§5.3), and they are the only ones a
     *    caller of a published endpoint can provoke by changing their query string.
     *
     * The bare codes are two-segment (`endpoint.path_conflict`) because the `endpoint` domain has
     * no entity dimension — the same shape as `datasource.in_use` and `template.not_found`, and
     * `PipelineErrorCodesSpecDriftTest.KNOWN_TWO_SEGMENT_CODES` lists each one deliberately.
     */
    object Endpoint {
        /**
         * #841 (G0) — a publish or unpublish waited past the writer guard's cumulative `lock-wait-seconds` for its
         * workspace or the endpoint registry key; nothing was written (§13.14). 409; `details` exactly
         * `{lock_wait_seconds}`.
         */
        const val WRITE_BUSY = "endpoint.write.busy"

        /**
         * §4.1 — a `path_pattern` that is not a legal path: wrong segment alphabet, fewer than
         * three or more than 10 segments, over 200 characters, a trailing slash, a `**`, a
         * malformed `{variable}`, or a variable in the category or version segment (R-EP5).
         */
        const val PATH_INVALID = "endpoint.path_invalid"

        /**
         * §4.1 / R-EP5 (172) — the pattern's CATEGORY segment is reserved: it matches `v[0-9]+`
         * (the product's own API namespace — `/api/v1/…` today, any `v<n>` tomorrow, so a
         * published path can never shadow a product route by construction) or it is the literal
         * `api` (a normalised `/api/api/…` pattern). `details.segment` names it. Checked at
         * publish and re-checked when the serve registry is built, so a row written around the
         * publish path is never served.
         *
         * #1037 (published-mutation-apis §3.1) — the same code refuses a pattern that could
         * match the reserved result-polling suffixes of an endpoint's own executions
         * (`…/executions/{id}` and `…/executions/{id}/result`, the keys-v2 A16/B3 reads): the
         * serve handler recognises those URLs before the registry, so a route beneath them would
         * be silently shadowed exactly there. `details.segment` names the colliding suffix.
         */
        const val PATH_RESERVED = "endpoint.path_reserved"

        /**
         * §4.1 — the pattern could match the same URL as one already published (`/a/{x}` against
         * `/a/b`). `details.conflicting_path` names the other. Ambiguity is REFUSED, never
         * resolved by precedence: at request time at most one pattern may match.
         *
         * #1037 (published-mutation-apis §2) — a route is a method+path pair, so the refusal is
         * per method: the SAME method in the SAME workspace conflicts (named as above — the
         * caller owns that workspace's tree); ANY method in ANOTHER workspace conflicts with a
         * REDACTED body that names nothing but the caller's own pattern — no other path, no
         * method, no workspace — because whether some other workspace publishes at a path is
         * exactly what this refusal must not reveal.
         */
        const val PATH_CONFLICT = "endpoint.path_conflict"

        /** §4.2 — a `{variable}` in the path names no declared parameter of the released version. */
        const val PATH_VARIABLE_UNKNOWN = "endpoint.path_variable_unknown"

        /**
         * §4.2/§5.1 — the pipeline is not side-effect-free: some node is `DML`/`DDL`, or a DQL
         * node writes back to a datasource, transitively through PIPELINE children.
         * `details.node_id` names the offender. **409 at publish, 503 at serve** — the same fact
         * has two meanings depending on when it is discovered, which is why the catalog lists it
         * once and the two surfaces choose the status (§5.6).
         */
        const val PIPELINE_NOT_READONLY = "endpoint.pipeline_not_readonly"

        /**
         * #1038 (published-mutation-apis §3.3) — the route's method cannot deliver the pinned pipeline's structured
         * request body: a GET route pinning a pipeline whose `request_body` is `required` (a GET carries no body, so
         * every call would be refused). Raised at publish, draft save, release, current switch and import. 409.
         */
        const val REQUEST_BODY_INCOMPATIBLE = "endpoint.request_body_incompatible"

        /**
         * §5.1 — the published pipeline has no servable version: nothing the pointer names is
         * eligible (RELEASED always; a DRAFT only under development posture — D63).
         */
        const val PIPELINE_NOT_RELEASED = "endpoint.pipeline_not_released"

        /**
         * §5.6 — no endpoint matches, or no method of the addressed path is visible to this
         * caller. Deliberately identical for an unknown path and a DISABLED one: distinguishing
         * them would let an unauthenticated caller enumerate the registry.
         */
        const val NOT_FOUND = "endpoint.not_found"

        /**
         * §5.6 — a method the addressed path does not serve THIS caller: some method is visible
         * (a live route plus a grant the presenting key holds) but the requested one is not
         * published there or not granted. `Allow` carries exactly the visible methods, and
         * `details.method` the requested one. A path with NO visible method is
         * [NOT_FOUND], not this — the caller must not learn it exists.
         */
        const val METHOD_NOT_ALLOWED = "endpoint.method_not_allowed"

        /**
         * #1037 (published-mutation-apis §3.1) — 400: a publish names a method this surface does
         * not publish (`PATCH` today, and any unknown verb): a route's method is one of GET,
         * POST, PUT, DELETE, stated at publish and immutable like the path.
         */
        const val METHOD_INVALID = "endpoint.method_invalid"

        /**
         * #1037 (published-mutation-apis §7) — 503: the request is an otherwise-authorized
         * mutation route (`datapipelines.endpoints.mutations-enabled` off, or the writing side
         * not enabled on this deployment), refused BEFORE any durable business work. The
         * identity checks — route resolution, grants, the 404/405 discipline — answered the same
         * either way; only the run is withheld.
         */
        const val MUTATIONS_DISABLED = "endpoint.mutations_disabled"

        /**
         * #1039 (published-mutation-apis §4) — 503: a dependency the published mutation needs before admission was
         * unavailable and no more specific code applies (the metadata store while the route's pin is resolved, the run's
         * fail-closed execution record). Nothing ran; the same key may be retried.
         */
        const val DEPENDENCY_UNAVAILABLE = "endpoint.dependency_unavailable"

        /** §5.3 — an `Accept` this surface cannot satisfy (v1 serves `application/json` only). */
        const val NOT_ACCEPTABLE = "endpoint.not_acceptable"

        /**
         * §5.2 — the presented key is not among those bound at the first ancestor of the request
         * path that carries any binding. A deeper binding REPLACES an inherited one, so a key
         * bound higher up is refused here rather than inherited (ruling R-EP2).
         */
        const val KEY_NOT_BOUND = "endpoint.key_not_bound"

        /**
         * §5.2 — the key's KIND is wrong for what it is doing: an `endpoint` key anywhere but its
         * bound endpoints and the cursor of executions it started, or an `endpoint` key presented
         * to an endpoint that has no binding on any ancestor (where only `user` keys with
         * `execute` are accepted — an unbound endpoint key authorises nothing).
         */
        const val KEY_KIND_REFUSED = "endpoint.key_kind_refused"

        /**
         * level 2 (promotion-tree-walk R8 (a)) — 400: a promoted API release's `body_hash` is not the hash this receiver
         * recomputes from its four hashed fields (the pinned name and number, the timeout, the description) with the ONE
         * hash expression; `details` `path`, `method`, `version`. Nothing of the step is saved.
         */
        const val PROMOTION_HASH_MISMATCH = "endpoint.promotion.hash_mismatch"

        /**
         * level 2 (R8 (c)) — 409: a promoted API release the target lacks carries a timeout outside this target's two bounds
         * (`datapipelines.endpoints.timeout-min-seconds` / `-max-seconds`). Never clamped: the release is stored as sent or
         * not at all. `details` `path`, `method`, `version`, `timeout_seconds`, `minimum`, `maximum`.
         */
        const val PROMOTION_TIMEOUT_OUT_OF_BOUNDS = "endpoint.promotion.timeout_out_of_bounds"

        /** #786 (record §24) — 404: the API has no version with that number (or the API is not visible). */
        const val VERSION_NOT_FOUND = "endpoint.version.not_found"

        /**
         * #786 — 409: the draft save's `If-Match` is not the body hash of the version the edit is based on (the working
         * draft, or the current version when no draft exists); `details.current_body_hash` names what is stored.
         */
        const val VERSION_CONFLICT = "endpoint.version.conflict"

        /** #786 — 409: the verb needs a DRAFT (save, purge) and the addressed version is not one. */
        const val VERSION_NOT_DRAFT = "endpoint.version.not_draft"

        /** #786 — 409: a second working DRAFT was attempted; an API holds at most one (the V58 partial unique index). */
        const val VERSION_DRAFT_EXISTS = "endpoint.version.draft_exists"

        /** #786 (§14) — 409: something pins this API version; the hook APIs keep although nothing pins one today. */
        const val VERSION_PINNED = "endpoint.version.pinned"

        /** #786 — 409: a discard addresses a version that is not RELEASED (a draft is purged, never discarded). */
        const val VERSION_NOT_RELEASED = "endpoint.version.not_released"

        /** #786 — 409: a restore addresses a version that is not DISCARDED. */
        const val VERSION_NOT_DISCARDED = "endpoint.version.not_discarded"

        /**
         * #786 (R1, versioning §3.2 — the `parameter.version.last_release` rule) — 409: an API entity deletion
         * (`DELETE /api/v1/endpoints`, MCP `endpoints_delete`) found a version that is not a DRAFT. An API that was ever
         * released keeps its history: discard is per version, the entity stays. Nothing is deleted.
         */
        const val VERSION_LAST_RELEASE = "endpoint.version.last_release"

        /**
         * #786 — 400: the purge dialog's typed confirm (ui-screens §5.1) did not name the version it asked for (`v2`);
         * checked before the lifecycle service runs. The pipeline and template purge twins are `*.version.confirm_mismatch`.
         */
        const val VERSION_CONFIRM_MISMATCH = "endpoint.version.confirm_mismatch"

        /**
         * #786 (R3) — 409: the current switch names an API version this deployment's posture may not serve (a DRAFT
         * where authoring is disabled, or a DISCARDED version anywhere).
         */
        const val VERSION_NOT_ELIGIBLE = "endpoint.version.not_eligible"

        /**
         * #786 (R3, A37) — 409: the exact pipeline version a save or a current switch pins exists but is not eligible
         * under this deployment's posture (`eligibleForPointer`: RELEASED always, a DRAFT only where authoring is enabled).
         */
        const val PIPELINE_VERSION_NOT_ELIGIBLE = "endpoint.pipeline_version.not_eligible"

        /** #786 — 400: the pinned pipeline, or its exact version, does not exist (or is DISCARDED). */
        const val PIPELINE_VERSION_NOT_FOUND = "endpoint.pipeline_version.not_found"

        /**
         * #786 (§12) — 409: this deployment has authoring disabled; every API draft save, release, discard, restore,
         * purge and current switch is refused regardless of role. Serving and reads are unaffected.
         */
        const val AUTHORING_DISABLED = "endpoint.authoring_disabled"

        /** #786 (record §14) — 409: a visible missing/discarded pin or an unticked required draft; shared `blockers` details. */
        const val RELEASE_DEPENDENCY_NOT_RELEASED = "endpoint.release.dependency_not_released"

        /** #786 — 409: a consented snapshot fact changed between the preview and the submit. */
        const val RELEASE_PLAN_CONFLICT = "endpoint.release.plan_conflict"

        /** #786 — 428: cascade consent without a preview `tree_hash`. */
        const val RELEASE_PLAN_REQUIRED = "endpoint.release.plan_required"

        /** #786 — 400: a malformed digest or selection, or unknown or duplicate ids. */
        const val RELEASE_PLAN_INVALID = "endpoint.release.plan_invalid"

        /** #786 — 409: the closure repeats an exact node on its active path. */
        const val RELEASE_DEPENDENCY_CYCLE = "endpoint.release.dependency_cycle"

        /** #786 — 422: the complete closure exceeds a configured bound; `details.limit`, `details.maximum`. */
        const val RELEASE_DEPENDENCY_LIMIT = "endpoint.release.dependency_limit"

        /** #786 — 409: the workspace mutation guard's lock wait ran out; nothing was written. */
        const val RELEASE_BUSY = "endpoint.release.busy"

        /** Record §25.4 erratum (6): the planning walk's metadata deadline expired — 503, `Retry-After: 5`, no partial plan. */
        const val RELEASE_METADATA_UNAVAILABLE = "endpoint.release.metadata_unavailable"
    }

    /**
     * §13.14 — the published-endpoint REQUEST validator (§5.3).
     *
     * Every code here is reported inside ONE `400` whose `details.errors[]` carries every defect
     * the request has, because a client fixes a request once. The envelope code is
     * [EndpointRequest.INVALID]; the per-defect codes below (and the two existing
     * `pipeline.execution.*` parameter codes, reused rather than re-spelled) appear in the
     * entries.
     */
    object EndpointRequest {
        /** §5.3 — the envelope: one or more request defects, each named in `details.errors[]`. */
        const val INVALID = "endpoint.request.invalid"

        /**
         * §5.3 — a query parameter the version does not declare. Strict on purpose: a typo that
         * silently ran the default would return plausible, wrong rows, which is worse than a 400.
         */
        const val PARAMETER_UNKNOWN = "endpoint.request.parameter_unknown"

        /** §5.3 — the same query key appeared more than once; the endpoint takes one value each. */
        const val PARAMETER_REPEATED = "endpoint.request.parameter_repeated"

        /** §5.3 — a single parameter value over 4 KB. */
        const val VALUE_TOO_LARGE = "endpoint.request.value_too_large"

        /**
         * #1038 — one entry of [INVALID]'s `details.errors[]` for the structured request body: malformed JSON, a
         * duplicate member, an invalid root or array element, invalid UTF-8, a missing body the route requires, or a
         * body on a route that takes none. `parameter` is null; `reason` names which; no value is echoed.
         */
        const val BODY_INVALID = "endpoint.request.body_invalid"

        /**
         * #1039 — one entry of [INVALID]'s `details.errors[]`: a published POST, PUT or DELETE without an
         * `Idempotency-Key`, or with one outside its grammar (1–128 of `A–Z a–z 0–9 . _ : -`). `parameter` is null;
         * `reason` is `missing` or `malformed`; the supplied value is never echoed.
         */
        const val IDEMPOTENCY_KEY_INVALID = "endpoint.request.idempotency_key_invalid"

        /**
         * #1038 — the request body exceeds `body-max-bytes` (counted while reading, chunked included) or `body-max-depth`.
         * 413.
         */
        const val TOO_LARGE = "endpoint.request.too_large"

        /**
         * #1038 — a body whose media type is not `application/json` (charset absent or UTF-8), or a content encoding
         * other than identity. 415.
         */
        const val UNSUPPORTED_MEDIA_TYPE = "endpoint.request.unsupported_media_type"
    }

    /**
     * §13.15 — the learned semantic layer (118; the 2026-09-11 learned-semantic-layer design
     * record). Two-segment like `datasource.not_found`: the domain has no entity dimension —
     * every code is about ONE thing, a fact. Raised by `modules/datasources`'s recorder and
     * `modules/application`'s service; mirrored in `SemanticsErrorCodes` beside the recorder
     * (the same layering as [Datasource]), drift-tested from both sides.
     */
    object Semantics {
        /** `kind` is not in the closed list, or not a kind of the requested `scope` (§4). */
        const val KIND_INVALID = "semantics.kind_invalid"

        /** `fact` is outside its 8–1000 character window, `refs` is empty, or `evidence_summary` is over 300 characters. */
        const val FACT_INVALID = "semantics.fact_invalid"

        /** A ref does not resolve against live introspection: the table or the column is not there (§3.1). */
        const val REF_UNRESOLVED = "semantics.ref_unresolved"

        /**
         * The `fact`/`evidence_summary` text names a table the `refs` do not — an exact catalog
         * spelling missing from `refs`, or a near-miss (edit distance ≤ 2) of one (125 §B);
         * `details.token` and, for the near-miss, `details.suggestion`.
         */
        const val REF_MISMATCH = "semantics.ref_mismatch"

        /** `evidence_sql` is not a single read-only SELECT/WITH, or names a parameter — refused before any connection opens. */
        const val EVIDENCE_REFUSED = "semantics.evidence_refused"

        /** `evidence_sql` ran and the database refused it or it timed out; the fact is not recorded (§7.1). */
        const val EVIDENCE_FAILED = "semantics.evidence_failed"

        /**
         * O-4 — an identical live fact `(scope, workspace, datasource, kind, refs, fact)` already
         * exists; `details.existing_id` names it.
         */
        const val DUPLICATE = "semantics.duplicate"

        /** The fact addressed by id does not exist or is not visible to the caller's workspace (D-R5). */
        const val NOT_FOUND = "semantics.not_found"
    }

    /**
     * §13.16 — the MCP surface itself (120). Two-segment like `semantics.not_found`: the domain
     * has no entity dimension. Raised by `modules/mcp-server`'s tools. The resource surface's
     * not-found is deliberately NOT here — it is the JSON-RPC protocol's RESOURCE_NOT_FOUND
     * (mcp-server §9.1), which never travels in a §9.2 content envelope.
     */
    object Mcp {
        /** `docs_get` named a document the shipped skill does not carry; `details.known_docs` lists them. */
        const val DOC_NOT_FOUND = "mcp.doc_not_found"
    }

    /**
     * §13.17 (140) — release checks: the server-run cross-checks a pipeline body carries in
     * `checks[]` (§3.3). Run-time codes, raised on the release path and by the check runner.
     */
    object Check {
        /**
         * §13.17 / versioning §5.3 — release REFUSED because the version's fresh check run
         * (via `release`) produced a `fail` or `error` verdict and the request carried no
         * `override_checks_reason` (a non-empty string, ≥ 10 characters). `details.checks`
         * lists every failing check with its expected and observed values and the run
         * message. HTTP 409, the release-path conflict class. Never raised for a version
         * with no checks — checks are opt-in.
         */
        const val FAILED = "pipeline.check.failed"
    }

    /**
     * §13.18 (7c, #7; the transform-nodes design record's §7) — the SCRIPT node's
     * execution-time refusals. Raised by `modules/dag`'s script runner and, through
     * `templates_evaluate` and the save-time test suite, surfaced inside
     * `template.test_failed` (400) or the tool's own status. The scripting module's typed
     * exceptions carry [EVALUATION_FAILED], [TIMEOUT], [RESOURCE_LIMIT] and [POOL_EXHAUSTED]
     * as string literals (layer 0 — it cannot import this catalog); a dag-side test pins the
     * strings equal.
     */
    object Script {
        /** §13.18 / record §5.1 — an input violates the contract's declared inputs. HTTP 500. */
        const val INPUT_CONTRACT_VIOLATION = "pipeline.script.input_contract_violation"

        /** §13.18 / record §4.3 — an input above `max-input-rows`, refused BEFORE loading. HTTP 500. */
        const val INPUT_TOO_LARGE = "pipeline.script.input_too_large"

        /** §13.18 — the script threw; the detail carries the engine message bounded to 2 000 chars. HTTP 500. */
        const val EVALUATION_FAILED = "pipeline.script.evaluation_failed"

        /**
         * §13.18 — the engine's own wall-clock bound fired (`pipeline.node.timeout` is the
         * outer backstop). HTTP 504, like its statement-level siblings.
         */
        const val TIMEOUT = "pipeline.script.timeout"

        /** §13.18 — depth (JSONata); heap/statements (JavaScript). `details.kind` names which. HTTP 500. */
        const val RESOURCE_LIMIT = "pipeline.script.resource_limit"

        /** §13.18 / record §4.3 — the evaluation pool's admission bound is full. HTTP 503. */
        const val POOL_EXHAUSTED = "pipeline.script.pool_exhausted"

        /** §13.18 / record §5.3 — a returned row's key set is not exactly the declared column set. HTTP 500. */
        const val ROW_SHAPE_MISMATCH = "pipeline.script.row_shape_mismatch"

        /** §13.18 / record §5.3 — a returned value does not fit its column's wire form. HTTP 500. */
        const val VALUE_TYPE_MISMATCH = "pipeline.script.value_type_mismatch"

        /** §13.18 / record §5.3 (R1) — a numeric value does not fit its declared precision/scale. HTTP 500. */
        const val PRECISION_LOST = "pipeline.script.precision_lost"

        /** §13.18 / record §4.3 — a value/object output or a single string above the byte caps. HTTP 500. */
        const val VALUE_TOO_LARGE = "pipeline.script.value_too_large"

        /** §13.18 / record §5.4 — an invariant evaluated to other than `true`; names it and its message. HTTP 500. */
        const val INVARIANT_FAILED = "pipeline.script.invariant_failed"

        /** §13.18 / record §5.4 — the invariants' read-back exceeded `max-input-rows`. HTTP 500. */
        const val INVARIANTS_TOO_LARGE = "pipeline.script.invariants_too_large"

        /** §13.18 / record §5.4 — `strict: true` and the rejects table is non-empty (count + first ten reasons). HTTP 500. */
        const val REJECTS_STRICT = "pipeline.script.rejects_strict"

        /**
         * §13.18 / D-T16 — the isolate is not installed; JavaScript is disabled, reported once
         * at boot, and refused at save/evaluate with HTTP 400 (never a boot-time 503).
         */
        const val JS_UNAVAILABLE = "script.js.unavailable"
    }

    /**
     * §13.19 (#9) — the scheduler's refusals, the catalog's copy. `modules/scheduler` raises them
     * through its own `ScheduleErrorCodes` (its boundary admits nothing of this module but the name
     * grammar); `SchedulerUnitTest` pins that set equal to this one, so the two cannot drift.
     */
    object Schedule {
        /** 404 — no live schedule with that id in the caller's workspace. */
        const val NOT_FOUND = "schedule.not_found"

        /** 404 — no run with that id under that schedule. */
        const val RUN_NOT_FOUND = "schedule.run.not_found"

        /** 409 — another live schedule of the workspace holds the name. */
        const val NAME_TAKEN = "schedule.name_taken"

        /** 409 — `If-Match` named a revision that is no longer current. */
        const val REVISION_CONFLICT = "schedule.revision_conflict"

        /** 409 — Run now while a run of the schedule is queued, starting or running. */
        const val RUN_OVERLAP = "schedule.run.overlap"

        /** 409 — Run now against a blocked schedule. */
        const val BLOCKED = "schedule.blocked"

        /** 409 — unblock on a schedule that is not blocked. */
        const val NOT_BLOCKED = "schedule.not_blocked"

        /** 409 — the workspace already holds `max-schedules-per-workspace` live schedules. */
        const val LIMIT_PER_WORKSPACE = "schedule.limit.per_workspace"

        /**
         * 409 — #841 (G0): a create, or an edit that changes the schedule's target reference, waited past the writer
         * guard's cumulative `lock-wait-seconds` for its workspace; nothing was written. `details` exactly
         * `{lock_wait_seconds}`.
         */
        const val WRITE_BUSY = "schedule.write.busy"

        /** 404 — no notification delivery with that id on that run (#442b). */
        const val NOTIFICATION_NOT_FOUND = "schedule.notification.not_found"

        /** 409 — resend of a notification that is not `failed` or `uncertain` (#442b). */
        const val NOTIFICATION_NOT_RESENDABLE = "schedule.notification.not_resendable"

        /** Resend refused by the deployment-wide pending cap (409). */
        const val NOTIFICATION_BACKLOG_FULL = "schedule.notification.backlog_full"

        /** 400 — a missing or ill-typed request field. */
        const val REQUEST_INVALID = "schedule.validation.request_invalid"

        /** 400 — the name breaks the folder-path grammar. */
        const val NAME_INVALID = "schedule.validation.name_invalid"

        /** 400 — not a five-field Unix cron. */
        const val CRON_INVALID = "schedule.validation.cron_invalid"

        /** 400 — not an IANA region id. */
        const val TIMEZONE_INVALID = "schedule.validation.timezone_invalid"

        /** 400 — two consecutive occurrences closer than `min-interval-seconds`. */
        const val INTERVAL_TOO_SHORT = "schedule.validation.interval_too_short"

        /** 400 — no executor is registered under that id. */
        const val EXECUTOR_UNKNOWN = "schedule.validation.executor_unknown"

        /** 400 — the executor refused the payload, or it breaks the size/depth limits. */
        const val PAYLOAD_INVALID = "schedule.validation.payload_invalid"

        /** 400 — the payload names a target the workspace does not hold. */
        const val TARGET_NOT_FOUND = "schedule.validation.target_not_found"

        /** 400 — the payload pins a pipeline version the deployment's posture does not run (#280; #786 D.1). */
        const val TARGET_NOT_RELEASED = "schedule.validation.target_not_released"

        /** 400 — the stored payload's schema is one the executor no longer accepts (#786 D.2); `details.stored`, `details.supported`. */
        const val PAYLOAD_SCHEMA_UNSUPPORTED = "schedule.validation.payload_schema_unsupported"

        /** 400 — a `parameter_bindings` entry cannot be resolved (#9 slice 3); `details` names why. */
        const val BINDING_INVALID = "schedule.validation.binding_invalid"

        /** 400 — the same parameter supplied in `parameters` and `parameter_bindings` (#9 slice 3). */
        const val BINDING_CONFLICT = "schedule.validation.binding_conflict"

        /** 400 — notification settings refusal; details contain only field/index and reason (#442a). */
        const val NOTIFICATIONS_INVALID = "schedule.validation.notifications_invalid"
    }

    /**
     * §13.20 — the parameter engine (#194, record §10). The catalog's copy of `ParameterErrorCodes`
     * (`modules/parameters`), pinned equal by reflection there (`ParameterErrorCodesTest`); `web`'s
     * `ApiErrorCatalog` reads these until it depends on the engine (lane D). Lane B's one temporary
     * code, `selector_probe_unavailable`, left with #194 lane C (the selector runtime made the probe
     * required).
     */
    object Parameters {
        const val NAME_INVALID = "parameter.validation.name_invalid"

        const val NAME_RESERVED = "parameter.validation.name_reserved"

        const val END_USER_UNSUPPORTED = "parameter.validation.end_user_unsupported"

        const val NEW_ROOT_REQUIRES_CONFIRMATION = "parameter.validation.new_root_requires_confirmation"

        const val DUPLICATE_NAME = "parameter.validation.duplicate_name"

        const val DUPLICATE_PARAMETER = "parameter.validation.duplicate_parameter"

        const val TOO_MANY_PARAMETERS = "parameter.validation.too_many_parameters"

        const val BODY_INVALID = "parameter.validation.body_invalid"

        const val LABEL_INVALID = "parameter.validation.label_invalid"

        const val DESCRIPTION_TOO_LONG = "parameter.validation.description_too_long"

        const val TYPE_INVALID = "parameter.validation.type_invalid"

        const val PRECISION_MISSING = "parameter.validation.precision_missing"

        const val SCALE_MISSING = "parameter.validation.scale_missing"

        const val KIND_INVALID = "parameter.validation.kind_invalid"

        const val CARDINALITY_INVALID = "parameter.validation.cardinality_invalid"

        const val DEFAULT_TYPE_MISMATCH = "parameter.validation.default_type_mismatch"

        const val DEFAULT_NOT_AN_OPTION = "parameter.validation.default_not_an_option"

        const val DEFAULT_INVALID = "parameter.validation.default_invalid"

        const val SOURCE_MISSING = "parameter.validation.source_missing"

        const val SOURCE_AMBIGUOUS = "parameter.validation.source_ambiguous"

        const val SOURCE_NOT_ALLOWED = "parameter.validation.source_not_allowed"

        const val CONSTRAINTS_ON_SELECT = "parameter.validation.constraints_on_select"

        const val CONSTRAINT_NOT_APPLICABLE = "parameter.validation.constraint_not_applicable"

        const val CONSTRAINT_INVALID = "parameter.validation.constraint_invalid"

        const val PATTERN_INVALID = "parameter.validation.pattern_invalid"

        const val FORMAT_INVALID = "parameter.validation.format_invalid"

        const val PRESENTATION_INVALID = "parameter.validation.presentation_invalid"

        const val CONTROL_NOT_APPLICABLE = "parameter.validation.control_not_applicable"

        const val FORMAT_PATTERN_INVALID = "parameter.validation.format_pattern_invalid"

        const val OPTION_INVALID = "parameter.validation.option_invalid"

        const val OPTION_DUPLICATE = "parameter.validation.option_duplicate"

        const val MULTIPLE_DEFAULTS = "parameter.validation.multiple_defaults"

        const val TOO_MANY_OPTIONS = "parameter.validation.too_many_options"

        const val DEPENDENCY_UNKNOWN = "parameter.validation.dependency_unknown"

        const val DEPENDENCY_SELF = "parameter.validation.dependency_self"

        const val DEPENDENCY_CYCLE = "parameter.validation.dependency_cycle"

        const val BIND_UNDECLARED = "parameter.validation.bind_undeclared"

        const val REF_UNDECLARED = "parameter.validation.ref_undeclared"

        const val EXPRESSION_INVALID = "parameter.validation.expression_invalid"

        const val EXPRESSION_DEPTH_EXCEEDED = "parameter.validation.expression_depth_exceeded"

        const val EXPRESSION_TOO_LARGE = "parameter.validation.expression_too_large"

        const val EXPRESSION_CARDINALITY = "parameter.validation.expression_cardinality"

        const val EXPRESSION_LITERAL_TYPE = "parameter.validation.expression_literal_type"

        const val EXPRESSION_TYPE_UNSUPPORTED = "parameter.validation.expression_type_unsupported"

        const val TEMPLATE_NOT_FOUND = "parameter.validation.template_not_found"

        const val TEMPLATE_VERSION_NOT_FOUND = "parameter.validation.template_version_not_found"

        const val TEMPLATE_TYPE_MISMATCH = "parameter.validation.template_type_mismatch"

        const val TEMPLATE_DIALECT_MISMATCH = "parameter.validation.template_dialect_mismatch"

        const val TEMPLATE_RENDER_FAILED = "parameter.validation.template_render_failed"

        const val DATASOURCE_NOT_FOUND = "parameter.validation.datasource_not_found"

        const val DATASOURCE_UNREACHABLE = "parameter.validation.datasource_unreachable"

        const val SELECTOR_QUERY_FAILED = "parameter.validation.selector_query_failed"

        const val SELECTOR_COLUMNS_INVALID = "parameter.validation.selector_columns_invalid"

        const val SELECTOR_VALUE_TYPE_MISMATCH = "parameter.validation.selector_value_type_mismatch"

        const val INPUT_SOURCE_MULTIPLE_ROWS = "parameter.validation.input_source_multiple_rows"

        const val SELECTOR_ORDER_BY_MISSING = "parameter.validation.selector_order_by_missing"

        const val EVALUATE_UNKNOWN_PARAMETER = "parameter.evaluate.unknown_parameter"

        const val EVALUATE_TOO_MANY_VALUES = "parameter.evaluate.too_many_values"

        const val EVALUATE_TOO_MANY_BINDS = "parameter.evaluate.too_many_binds"

        const val EVALUATE_SELECTOR_ROWS_INVALID = "parameter.evaluate.selector_rows_invalid"

        const val EVALUATE_RESPONSE_TOO_LARGE = "parameter.evaluate.response_too_large"

        const val EVALUATE_INVALID_VALUE_TYPE = "parameter.evaluate.invalid_value_type"

        const val EVALUATE_CONSTRAINT_VIOLATION = "parameter.evaluate.constraint_violation"

        const val EVALUATE_REQUIRED_MISSING = "parameter.evaluate.required_missing"

        const val EVALUATE_TOO_MANY_OPTIONS = "parameter.evaluate.too_many_options"

        const val EVALUATE_INPUT_SOURCE_MULTIPLE_ROWS = "parameter.evaluate.input_source_multiple_rows"

        const val EVALUATE_SELECTOR_VALUE_TYPE_MISMATCH = "parameter.evaluate.selector_value_type_mismatch"

        const val EVALUATE_TEMPLATE_UNRENDERED = "parameter.evaluate.template_unrendered"

        const val EVALUATE_TIMEOUT = "parameter.evaluate.timeout"

        const val EVALUATE_SELECTORS_SATURATED = "parameter.evaluate.selectors_saturated"

        const val EVALUATE_END_USER_REQUIRED = "parameter.evaluate.end_user_required"

        const val NOT_FOUND = "parameter.not_found"

        const val IN_USE = "parameter.in_use"

        const val VERSION_CONFLICT = "parameter.version.conflict"

        const val VERSION_NOT_DRAFT = "parameter.version.not_draft"

        const val VERSION_NOT_RELEASED = "parameter.version.not_released"

        const val VERSION_NOT_DISCARDED = "parameter.version.not_discarded"

        const val VERSION_LAST_RELEASE = "parameter.version.last_release"

        const val VERSION_NOT_ELIGIBLE = "parameter.version.not_eligible"

        const val VERSION_CONFIRM_MISMATCH = "parameter.version.confirm_mismatch"

        /** §13.20 — 409: a visible missing/discarded pin or an unticked required draft; shared `blockers` details. */
        const val RELEASE_DEPENDENCY_NOT_RELEASED = "parameter.release.dependency_not_released"

        /** §13.20 — 409: a consented snapshot fact changed between the preview and the submit. */
        const val RELEASE_PLAN_CONFLICT = "parameter.release.plan_conflict"

        /** §13.20 — 428: cascade consent without a preview `tree_hash`. */
        const val RELEASE_PLAN_REQUIRED = "parameter.release.plan_required"

        /** §13.20 — 400: a malformed digest or selection, unknown or duplicate ids, or incompatible aliases. */
        const val RELEASE_PLAN_INVALID = "parameter.release.plan_invalid"

        /** §13.20 — 409: the closure repeats an exact node on its active path. */
        const val RELEASE_DEPENDENCY_CYCLE = "parameter.release.dependency_cycle"

        /** §13.20 — 422: the complete closure exceeds a configured bound; `details.limit`, `details.maximum`. */
        const val RELEASE_DEPENDENCY_LIMIT = "parameter.release.dependency_limit"

        /** §13.20 — 409: the workspace mutation guard's lock wait ran out; nothing was written. */
        const val RELEASE_BUSY = "parameter.release.busy"

        /** Record §25.4 erratum (6): the planning walk's metadata deadline expired — 503, `Retry-After: 5`, no partial plan. */
        const val RELEASE_METADATA_UNAVAILABLE = "parameter.release.metadata_unavailable"

        const val IMPORT_MISSING_TEMPLATE = "parameter.import.missing_template"

        const val AUTHORING_DISABLED = "parameter.authoring.disabled"
    }

    /**
     * §13.22 — the visualization artifact (#10, the dashboard implementation spec §14). The catalog's copy of
     * `VisualizationErrorCodes` (`modules/visualization`), pinned equal by reflection there (`VisualizationErrorCodesTest`);
     * `web`'s `ApiErrorCatalog` reads these until it depends on the module (L1b).
     */
    object Visualization {
        const val BODY_INVALID = "visualization.validation.body_invalid"

        const val NAME_INVALID = "visualization.validation.name_invalid"

        const val NEW_ROOT_REQUIRES_CONFIRMATION = "visualization.validation.new_root_requires_confirmation"

        const val NAME_TAKEN = "visualization.validation.name_taken"

        const val RENDERER_UNSUPPORTED = "visualization.validation.renderer_unsupported"

        const val INPUT_CONTRACT_INVALID = "visualization.validation.input_contract_invalid"

        const val TRANSFORM_BINDING_INVALID = "visualization.validation.transform_binding_invalid"

        const val CONFIG_SCHEMA_INVALID = "visualization.validation.config_schema_invalid"

        const val BINDING_UNBOUND = "visualization.validation.binding_unbound"

        const val TEST_CASE_INVALID = "visualization.validation.test_case_invalid"

        const val NOT_FOUND = "visualization.not_found"

        const val VERSION_CONFLICT = "visualization.version.conflict"

        const val VERSION_NOT_DRAFT = "visualization.version.not_draft"

        const val VERSION_NOT_RELEASED = "visualization.version.not_released"

        const val VERSION_NOT_DISCARDED = "visualization.version.not_discarded"

        const val VERSION_LAST_RELEASE = "visualization.version.last_release"

        const val VERSION_NOT_ELIGIBLE = "visualization.version.not_eligible"

        const val VERSION_PINNED = "visualization.version.pinned"

        const val RELEASE_TESTS_MISSING = "visualization.release.tests_missing"

        const val RELEASE_TESTS_STALE = "visualization.release.tests_stale"

        const val RELEASE_TESTS_RED = "visualization.release.tests_red"

        const val RELEASE_MECHANICAL_FAILED = "visualization.release.mechanical_failed"

        const val RELEASE_DEPENDENCY_NOT_RELEASED = "visualization.release.dependency_not_released"

        /** §13.22 — 409: a consented snapshot fact changed between the preview and the submit. */
        const val RELEASE_PLAN_CONFLICT = "visualization.release.plan_conflict"

        /** §13.22 — 428: cascade consent without a preview `tree_hash`. */
        const val RELEASE_PLAN_REQUIRED = "visualization.release.plan_required"

        /** §13.22 — 400: a malformed digest or selection, unknown or duplicate ids, or incompatible aliases. */
        const val RELEASE_PLAN_INVALID = "visualization.release.plan_invalid"

        /** §13.22 — 409: the closure repeats an exact node on its active path. */
        const val RELEASE_DEPENDENCY_CYCLE = "visualization.release.dependency_cycle"

        /** §13.22 — 422: the complete closure exceeds a configured bound; `details.limit`, `details.maximum`. */
        const val RELEASE_DEPENDENCY_LIMIT = "visualization.release.dependency_limit"

        /** §13.22 — 409: the workspace mutation guard's lock wait ran out; nothing was written. */
        const val RELEASE_BUSY = "visualization.release.busy"

        /** Record §25.4 erratum (6): the planning walk's metadata deadline expired — 503, `Retry-After: 5`, no partial plan. */
        const val RELEASE_METADATA_UNAVAILABLE = "visualization.release.metadata_unavailable"

        const val IMPORT_ID_TAKEN = "visualization.import.id_taken"

        const val IMPORT_MISSING_TEMPLATE = "visualization.import.missing_template"

        const val AUTHORING_DISABLED = "visualization.authoring.disabled"

        const val TEST_SESSION_NOT_FOUND = "visualization.test.session_not_found"

        const val TEST_SESSION_EXPIRED = "visualization.test.session_expired"

        const val TEST_SCREENSHOT_TOO_LARGE = "visualization.test.screenshot_too_large"

        const val TEST_SCREENSHOT_INVALID = "visualization.test.screenshot_invalid"
    }

    /**
     * §13.23 — the dashboard artifact (#10, the dashboard implementation spec §14). The catalog's copy of
     * `DashboardErrorCodes` (`modules/visualization`), pinned equal by reflection there (`DashboardErrorCodesTest`);
     * `web`'s `ApiErrorCatalog` reads these until it depends on the module (L1b).
     */
    object Dashboard {
        const val BODY_INVALID = "dashboard.validation.body_invalid"

        const val NAME_INVALID = "dashboard.validation.name_invalid"

        const val NEW_ROOT_REQUIRES_CONFIRMATION = "dashboard.validation.new_root_requires_confirmation"

        const val NAME_TAKEN = "dashboard.validation.name_taken"

        const val DUPLICATE_NAME = "dashboard.validation.duplicate_name"

        const val UNKNOWN_OBJECT = "dashboard.validation.unknown_object"

        const val TARGET_NOT_VISUALIZATION = "dashboard.validation.target_not_visualization"

        const val EMPTY_TARGETS = "dashboard.validation.empty_targets"

        const val PARENT_ACTION_BINDING = "dashboard.validation.parent_action_binding"

        const val TOO_MANY_INVOCATIONS = "dashboard.validation.too_many_invocations"

        const val SCOPE_OMITS_CONSUMER = "dashboard.validation.scope_omits_consumer"

        const val SOURCE_NOT_RELEASED = "dashboard.validation.source_not_released"

        const val SOURCE_NOT_READ_ONLY = "dashboard.validation.source_not_read_only"

        const val PARAMETER_UNBOUND = "dashboard.validation.parameter_unbound"

        const val INPUT_UNBOUND = "dashboard.validation.input_unbound"

        const val INPUT_CONTRACT_MISMATCH = "dashboard.validation.input_contract_mismatch"

        const val LAYOUT_INVALID = "dashboard.validation.layout_invalid"

        const val DEPENDENCY_NOT_FOUND = "dashboard.validation.dependency_not_found"

        const val NOT_FOUND = "dashboard.not_found"

        const val VERSION_CONFLICT = "dashboard.version.conflict"

        const val VERSION_NOT_DRAFT = "dashboard.version.not_draft"

        const val VERSION_NOT_RELEASED = "dashboard.version.not_released"

        const val VERSION_NOT_DISCARDED = "dashboard.version.not_discarded"

        const val VERSION_LAST_RELEASE = "dashboard.version.last_release"

        const val VERSION_NOT_ELIGIBLE = "dashboard.version.not_eligible"

        const val RELEASE_DEPENDENCY_NOT_RELEASED = "dashboard.release.dependency_not_released"

        /** §13.23 — 409: a consented snapshot fact changed between the preview and the submit. */
        const val RELEASE_PLAN_CONFLICT = "dashboard.release.plan_conflict"

        /** §13.23 — 428: cascade consent without a preview `tree_hash`. */
        const val RELEASE_PLAN_REQUIRED = "dashboard.release.plan_required"

        /** §13.23 — 400: a malformed digest or selection, unknown or duplicate ids, or incompatible aliases. */
        const val RELEASE_PLAN_INVALID = "dashboard.release.plan_invalid"

        /** §13.23 — 409: the closure repeats an exact node on its active path. */
        const val RELEASE_DEPENDENCY_CYCLE = "dashboard.release.dependency_cycle"

        /** §13.23 — 422: the complete closure exceeds a configured bound; `details.limit`, `details.maximum`. */
        const val RELEASE_DEPENDENCY_LIMIT = "dashboard.release.dependency_limit"

        /** §13.23 — 409: the workspace mutation guard's lock wait ran out; nothing was written. */
        const val RELEASE_BUSY = "dashboard.release.busy"

        /** Record §25.4 erratum (6): the planning walk's metadata deadline expired — 503, `Retry-After: 5`, no partial plan. */
        const val RELEASE_METADATA_UNAVAILABLE = "dashboard.release.metadata_unavailable"

        const val IMPORT_ID_TAKEN = "dashboard.import.id_taken"

        const val IMPORT_MISSING_DEPENDENCY = "dashboard.import.missing_dependency"

        const val AUTHORING_DISABLED = "dashboard.authoring.disabled"

        const val RUNTIME_CONFIGURATION_STALE = "dashboard.runtime.configuration_stale"

        const val RUNTIME_DEPENDENCY_MISSING = "dashboard.runtime.dependency_missing"

        const val REFRESH_SATURATED = "dashboard.refresh.saturated"

        const val REFRESH_RESULT_TOO_LARGE = "dashboard.refresh.result_too_large"

        const val REFRESH_NOT_FOUND = "dashboard.refresh.not_found"

        const val KEY_KIND_REFUSED = "dashboard.key.kind_refused"

        /**
         * 400 — a dashboard binding's folder prefix fails the folder grammar, or names no folder
         * of the caller's own tree (#191's rule).
         */
        const val BINDING_PATH_INVALID = "dashboard.binding.path_invalid"

        /**
         * §13.23 — client-side (`—`, no route returns it): the embedded client's action gate
         * after the dashboard container was disposed (#1156).
         */
        const val DISPOSED = "dashboard.disposed"

        /**
         * §13.23 (#1124 D1, D2) — the `DP-End-User-Id` header is malformed (400: `empty`, `too_long`,
         * `bad_character`, `repeated`) or sent by a caller that may not send it (403: `caller_may_not_send`).
         */
        const val END_USER_REFUSED = "dashboard.end_user.refused"

        /** §13.23 (#1124 D5) — 400: a dashboard that reads the end user was asked to run without the header. */
        const val END_USER_MISSING = "dashboard.end_user.missing"

        const val LOOKUP_INVALID_REQUEST = "dashboard.end_user_lookup.invalid_request"
        const val LOOKUP_ABSENT = "dashboard.end_user_lookup.absent"
        const val LOOKUP_DEPENDENCY_UNAVAILABLE = "dashboard.end_user_lookup.dependency_unavailable"
        const val LOOKUP_INVALID_ROW = "dashboard.end_user_lookup.invalid_row"
        const val LOOKUP_TIMEOUT = "dashboard.end_user_lookup.timeout"
        const val LOOKUP_SATURATED = "dashboard.end_user_lookup.saturated"
        const val LOOKUP_QUERY_FAILED = "dashboard.end_user_lookup.query_failed"
    }

    /**
     * §13.25 — the managed lake's catalog outcomes (#785, dp-lake P2). The two refusals are raised by
     * the Flyway-owned fence trigger as SQLSTATEs `DP001` / `DP002`; the third is a lost connection
     * mid-write. `modules/lake` surfaces each as a `LakeCatalogException` carrying its code. No route returns them in P2 (§13.25's HTTP
     * column is `—`, `ApiErrorCatalog.NEVER_RETURNED_LIVE`); P8 brings the surfaces and their statuses.
     */
    object Lake {
        const val CAPACITY_BUSY = "lake.capacity.busy"
        const val APPEND_GRANT_MISSING = "lake.append.grant_missing"
        const val APPEND_OUTCOME_UNKNOWN = "lake.append.outcome_unknown"
        const val APPEND_FAILED = "lake.append.failed"
        const val APPEND_PROVENANCE_MISSING = "lake.append.provenance_missing"
        const val APPEND_AUTHORITY_LOST = "lake.append.authority_lost"
        const val COMMIT_CONTENDED = "lake.commit.contended"
        const val TABLE_BUSY = "lake.table.busy"
        const val TABLE_DEPRECATED = "lake.table.deprecated"
        const val DELIVERY_CHANGED = "lake.delivery.changed"
        const val DELIVERY_CHANGED_DURING_READ = "lake.delivery.changed_during_read"
        const val APPEND_FORBIDDEN = "lake.append.forbidden"
        const val APPEND_AMBIGUOUS_COLUMN = "lake.append.ambiguous_column"
        const val APPEND_UNKNOWN_COLUMN = "lake.append.unknown_column"
        const val APPEND_MISSING_REQUIRED_COLUMN = "lake.append.missing_required_column"
        const val APPEND_NULL_IN_REQUIRED = "lake.append.null_in_required"
        const val APPEND_TYPE_MISMATCH = "lake.append.type_mismatch"
        const val APPEND_TOO_MANY_PARTITIONS = "lake.append.too_many_partitions"
        const val APPEND_PARTITION_VALUE_OUT_OF_RANGE = "lake.append.partition_value_out_of_range"
        const val APPEND_RECIPE_EXISTS = "lake.append.recipe_exists"
        const val APPEND_RECIPE_WRITE_FAILED = "lake.append.recipe_write_failed"
        const val DELIVERY_INVALID_KEY = "lake.delivery.invalid_key"
        const val DELIVERY_INCOMPLETE = "lake.delivery.incomplete"
        const val DELIVERY_TOO_LARGE = "lake.delivery.too_large"
        const val DELIVERY_UNSUPPORTED_FORMAT = "lake.delivery.unsupported_format"
        const val DELIVERY_INVALID_MANIFEST = "lake.delivery.invalid_manifest"
        const val DELIVERY_LISTING_FAILED = "lake.delivery.listing_failed"
        const val DELIVERY_ADMISSION_FAILED = "lake.delivery.admission_failed"

        const val DELIVERY_ONE_PER_PIPELINE = "lake.delivery.one_per_pipeline"
        const val APPEND_ONE_PER_TABLE = "lake.append.one_per_table"
        const val APPEND_REQUIRES_DELIVERY = "lake.append.requires_delivery"
        const val APPEND_REJECTS_NOT_STRICT = "lake.append.rejects_not_strict"
        const val APPEND_INVALID_NODE = "lake.append.invalid_node"
        const val APPEND_BARRIER = "lake.append.barrier"
        const val APPEND_REPLACE_REFUSED = "lake.append.replace_refused"
        const val DELIVERY_INVALID_NODE = "lake.delivery.invalid_node"
        const val DELIVERY_REQUIRES_DUCKDB = "lake.delivery.requires_duckdb"

        /** `DP001`: a catalog write without a live lease of its operation on the row's name (§8a). */
        const val CATALOG_FENCED = "lake.catalog.fenced"

        /** `DP002`: a catalog write while `lake_control.mode = 'restoring'` (§9). */
        const val CATALOG_RESTORING = "lake.catalog.restoring"

        /**
         * The catalog connection failed while a write was in flight (SQLSTATE class `08`): the write may have
         * committed. Never retried (E1 #774 F3); settle decides (P4).
         */
        const val CATALOG_OUTCOME_UNKNOWN = "lake.catalog.outcome_unknown"

        // #798 (dp-lake P3) — the managed table definitions' lifecycle and apply outcomes (§13.25). No route returns
        // them before P8 (HTTP `—`); the apply outcomes are also recorded on the table's `apply_error_json`.

        /** No managed table (or no such definition version of it) by that id or (namespace, table). */
        const val DEFINITION_NOT_FOUND = "lake.definition.not_found"

        /** The version named is not the table's DRAFT (release, purge-draft). */
        const val DEFINITION_NOT_DRAFT = "lake.definition.not_draft"

        /** Discard names a version that is not RELEASED. */
        const val DEFINITION_NOT_RELEASED = "lake.definition.not_released"

        /** The caller's `expected_body_hash` is not the draft's current hash: someone else wrote first. */
        const val DEFINITION_VERSION_CONFLICT = "lake.definition.version_conflict"

        /** The body breaks a rule of lake.md §1; `details.path` names the offending element. */
        const val DEFINITION_INVALID_BODY = "lake.definition.invalid_body"

        /** A managed table of that name already exists in the namespace. */
        const val DEFINITION_NAME_TAKEN = "lake.definition.name_taken"

        /** Discard names the version this environment has applied. */
        const val DEFINITION_APPLIED_VERSION = "lake.definition.applied_version"

        /**
         * #820 — a draft write or release against an unapplied current release carries field ids that disagree with
         * what Iceberg would assign on this environment's applied schema (or 1..n before any version has applied).
         */
        const val DEFINITION_UNAPPLIED_RELEASE = "lake.definition.unapplied_release"

        /** The change from the applied definition is in the policy's reviewed class (lake.md §4); recorded on the table as `failed`. */
        const val DEFINITION_REVIEWED_CHANGE = "lake.definition.reviewed_change"

        /** The change from the applied definition is in the policy's breaking class (lake.md §4); recorded on the table as `failed`. */
        const val DEFINITION_BREAKING_CHANGE = "lake.definition.breaking_change"

        /**
         * The Iceberg table holds neither the target definition nor the last applied one (it was changed outside DP);
         * recorded on the table as `failed` with the field diff.
         */
        const val DEFINITION_DRIFT = "lake.definition.drift"

        /** Another operation holds the table (its lease, or an apply in flight); nothing changed. */
        const val DEFINITION_TABLE_BUSY = "lake.definition.table_busy"

        /** This deployment has authoring disabled: definitions are written where authoring is enabled and promoted. */
        const val DEFINITION_AUTHORING_DISABLED = "lake.definition.authoring_disabled"

        /**
         * #811, #822 — a step of the apply failed with an exception that is none of the catalog's classified refusals:
         * before the commit the row is `pending` again; from the commit on, or when the row could not be stamped, it is
         * left for `verifyApplying`. Never recorded as `failed`, and a release that reached it returns it as its apply outcome.
         */
        const val DEFINITION_APPLY_UNCLASSIFIED = "lake.definition.apply_unclassified"

        // #818 (dp-lake P5) — the managed reads (§13.25, design record §10).

        /**
         * The managed lake datasource has no live generation and the catalog read a new one needs failed:
         * no generation is built from an unverified read. 503; `details.cause` names the failure.
         */
        const val UNAVAILABLE = "lake.unavailable"

        /**
         * A managed table is unavailable for ingestion or has no view in the reader generation:
         * archived, purged, unknown to the catalog, or the lake is disabled. 409; read details name
         * the table and reason. Shared by the P4 delivery ledger and the P5 read gate.
         */
        const val TABLE_UNAVAILABLE = "lake.table.unavailable"

        // #957 (dp-lake P6) — the maintenance run (§13.25, design record §11).

        /**
         * A maintenance run's commit was refused because the run's deadline (`lake_maintenance_runs.deadline_at`) had
         * passed by the catalog's clock: at the acquire, or at the fenced write. The part ends `deadline`, nothing was
         * committed. No route returns it (HTTP `—`); it is recorded in the run row's parts.
         */
        const val MAINTENANCE_DEADLINE = "lake.maintenance.deadline"
        // #958 (dp-lake P6) — the remover (§13.25, design record §8a (iii); the cut's L7 spells it in snake_case).

        /**
         * The remover's clock-skew probe found the catalog and the object store more than 3600 s apart: the pass listed
         * nothing and deleted no candidate. Recorded on the maintenance run, never returned by a route.
         */
        const val MAINTENANCE_CLOCK_SKEW = "lake.maintenance.clock_skew"

        // #962 (dp-lake P6) — the cleanup pass and the purge deletion (§13.25, the cut's §3).

        /**
         * A cleanup or purge deletion did not finish its removal: the catalog left `normal` mode (`details.reason` =
         * `mode`), or a delete failed or its outcome is unknown (`delete_failed`). The run ends `failed`; a tag or expiry
         * commit made before stays, nothing more is deleted, and the next plan finds the work due again. Not retryable by
         * the caller; recorded on the maintenance run, never returned by a route.
         */
        const val MAINTENANCE_CLEANUP_INCOMPLETE = "lake.maintenance.cleanup_incomplete"

        // #956 (dp-lake P6) — the maintenance profiles and the table pauses (§13.25, design record §11a calls 35
        // and 38). No route returns them before P8 (HTTP `—`): the services have no handler yet.

        /**
         * A profile document, or a table pause, broke a rule of lake.md "Profiles": an unknown or missing key, a wrong
         * type, a value outside its range, a pause more than 7 days ahead or on a purged table, a taken profile name.
         * `details.path` names the key, `details.reason` the rule; nothing was written.
         */
        const val PROFILE_INVALID = "lake.profile.invalid"

        /** No lake profile by that name. */
        const val PROFILE_NOT_FOUND = "lake.profile.not_found"
    }

    /**
     * §13.28 (#1365, dp-configuration §7) — the administration of the installation's managed settings under
     * `/api/system/v1/admin/configuration`. Every code answers a live System super admin's interactive session only; a
     * refused authority keeps the existing auth answer and none of these. No rejected input, stored value or database
     * text is ever echoed.
     */
    object Configuration {
        /**
         * 400: the request is not one the service can judge — a malformed, weak, wildcard or repeated tag, a missing or
         * malformed save UUID, an invalid proposal, cursor or limit, an unchanged batch (`no_change`) or a restore of a
         * key the named revision lacks (`key_absent_at_revision`). `details.reason` names the rule.
         */
        const val INVALID = "configuration.invalid"

        /** 428: a preview or a save carried no `If-Match`. */
        const val PRECONDITION_REQUIRED = "configuration.precondition_required"

        /** 403: an authorized edit names a setting this installation does not let an administrator change. */
        const val READ_ONLY = "configuration.read_only"

        /** 404: the history of the current generation holds no such revision. */
        const val REVISION_MISSING = "configuration.revision_missing"

        /** 412: the tag names an earlier generation or revision than the current head. */
        const val STALE = "configuration.stale"

        /** 409: the operation ID was used for another command, or by another administrator. No receipt is given. */
        const val COMMAND_CONFLICT = "configuration.command_conflict"

        /** 409: the installed catalog is newer than this server can write; a preview or a save waits for its upgrade. */
        const val INCOMPATIBLE = "configuration.incompatible"

        /**
         * 503: the store could not be read or written, or this server may not serve its managed settings now (degraded,
         * starting, or closed until a compatible restart).
         */
        const val UNAVAILABLE = "configuration.unavailable"
    }
}

/** One availability refusal shared by save, evaluate and node runs (D-T16); not an error code. */
const val JAVASCRIPT_UNAVAILABLE_MESSAGE =
    "the JavaScript isolate is not installed on this instance (datapipelines.script.js.isolate-dir)"

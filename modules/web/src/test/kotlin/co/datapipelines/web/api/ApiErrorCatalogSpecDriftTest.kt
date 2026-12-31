package co.datapipelines.web.api

import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.web.TestRepoFiles
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus

/**
 * The standing guard that [ApiErrorCatalog] stays a projection of the §13 tables
 * (pipeline-contract.md) — the single error-code catalog.
 *
 * Both directions are asserted: every documented code's HTTP column equals the catalog's status
 * for it, and the codes §13 marks "—" (never returned live) are exactly
 * [ApiErrorCatalog.NEVER_RETURNED_LIVE]. The §12 validation tables (which §13.1 delegates to)
 * carry no HTTP column; their rows are all 400 by §13.1's own sentence, with the one exception
 * `duplicate_name`, whose row documents 409 inline. Row-count guards fail the build when the doc
 * gains a row, so a new code must be wired here, not silently absorbed by a family default.
 */
class ApiErrorCatalogSpecDriftTest {
    @Test
    fun `every documented section-13 code maps to its documented HTTP status`() {
        val rows = parseStatusRows(TestRepoFiles.read(TestRepoFiles.CONTRACT_SPEC_PATH))
        rows.size shouldBe SECTION_13_ROW_COUNT

        rows.forEach { (code, statuses) ->
            if (statuses == null) {
                ApiErrorCatalog.NEVER_RETURNED_LIVE.contains(code) shouldBe true
            } else if (statuses.size == 1) {
                // One code, one status: the ordinary row.
                ApiErrorCatalog.statusFor(code).value() shouldBe statuses.single()
                ApiErrorCatalog.statusesFor(code).map { it.value() }.toSet() shouldBe statuses
            } else {
                // A `400 / 403` row: the catalog answers exactly the documented set, per reason.
                ApiErrorCatalog.statusesFor(code).map { it.value() }.toSet() shouldBe statuses
            }
        }
    }

    @Test
    fun `the end user refusal answers 403 for a caller that may not send the header and 400 for a malformed value`() {
        val rows = parseStatusRows(TestRepoFiles.read(TestRepoFiles.CONTRACT_SPEC_PATH)).toMap()
        val code = PipelineErrorCodes.Dashboard.END_USER_REFUSED
        rows[code] shouldBe setOf(400, 403)
        ApiErrorCatalog.statusFor(code, mapOf("reason" to "caller_may_not_send")) shouldBe HttpStatus.FORBIDDEN
        listOf("empty", "too_long", "bad_character", "repeated").forEach { reason ->
            ApiErrorCatalog.statusFor(code, mapOf("reason" to reason)) shouldBe HttpStatus.BAD_REQUEST
        }
        // The overlap: a caller that may not send it AND a malformed value is refused as the caller, 403 — the runtime
        // judges the sender before it reads the value, so the reason it raises is caller_may_not_send.
        ApiErrorCatalog.statusFor(code, mapOf("reason" to "caller_may_not_send", "malformed" to true)) shouldBe HttpStatus.FORBIDDEN
        ApiErrorCatalog.statusFor(PipelineErrorCodes.Dashboard.END_USER_MISSING, emptyMap()) shouldBe HttpStatus.BAD_REQUEST
    }

    @Test
    fun `every other code has exactly one status, whatever its details say`() {
        val rows = parseStatusRows(TestRepoFiles.read(TestRepoFiles.CONTRACT_SPEC_PATH))
        rows.filter { it.second != null && it.first != PipelineErrorCodes.Dashboard.END_USER_REFUSED }.forEach { (code, _) ->
            ApiErrorCatalog.statusesFor(code).size shouldBe 1
            ApiErrorCatalog.statusFor(code, mapOf("reason" to "caller_may_not_send")) shouldBe ApiErrorCatalog.statusFor(code)
        }
    }

    @Test
    fun `the never-returned-live set is exactly the documented dash rows`() {
        val rows = parseStatusRows(TestRepoFiles.read(TestRepoFiles.CONTRACT_SPEC_PATH))
        ApiErrorCatalog.NEVER_RETURNED_LIVE shouldBe rows.filter { it.second == null }.map { it.first }.toSet()
    }

    @Test
    fun `every section-12 validation code is 400, except duplicate_name which its row documents as 409`() {
        val codes = parseValidationCodes(TestRepoFiles.read(TestRepoFiles.CONTRACT_SPEC_PATH))
        codes.size shouldBe SECTION_12_CODE_COUNT

        codes.forEach { code ->
            val expected =
                if (code == PipelineErrorCodes.Validation.DUPLICATE_NAME) HttpStatus.CONFLICT else HttpStatus.BAD_REQUEST
            ApiErrorCatalog.statusFor(code) shouldBe expected
        }
    }

    @Test
    fun `the truncate partition refusal is a 400 with its own message, not the lake family line (#967)`() {
        val code = PipelineErrorCodes.Lake.APPEND_PARTITION_VALUE_OUT_OF_RANGE
        ApiErrorCatalog.statusFor(code) shouldBe HttpStatus.BAD_REQUEST
        ApiErrorCatalog.userMessageFor(code) shouldBe "The staged result has values a truncate partition cannot hold."
    }

    /**
     * §13.2–§13.12 rows: `| \`code\` | HTTP | … |` with a numeric or em-dash HTTP cell — or `400 / 403`, a row whose
     * status depends on `details.reason` (#1124). Null for the em dash.
     */
    private fun parseStatusRows(spec: String): List<Pair<String, Set<Int>?>> =
        spec
            .lineSequence()
            .mapNotNull { STATUS_ROW_REGEX.find(it) }
            .map { match ->
                val cell = match.groupValues[2].trim()
                match.groupValues[1] to if (cell == "—") null else cell.split("/").map { it.trim().toInt() }.toSet()
            }.toList()

    /** §12 rows: `| \`pipeline.validation.code\` | rule |` — two columns, no HTTP cell. */
    private fun parseValidationCodes(spec: String): Set<String> =
        spec
            .lineSequence()
            .mapNotNull { VALIDATION_ROW_REGEX.find(it) }
            .map { it.groupValues[1] }
            .toSet()

    private companion object {
        val STATUS_ROW_REGEX = Regex("""^\|\s*`([a-z][a-z0-9_.]+)`\s*\|\s*([0-9]{3}(?:\s*/\s*[0-9]{3})*|—)\s*\|""")
        val VALIDATION_ROW_REGEX = Regex("""^\| `(pipeline\.validation\.[a-z_]+)`\s*\|""")

        /**
         * §13.2–§13.12's row count. Both parallel lanes added rows and each bumped this
         * literal from the SAME base of 84 — 025b to 85 (§13.12 `workspace.session_required`),
         * 026 to 87 (§13.7's three local-auth rows) — so neither lane's number is right for
         * the merged document. Re-derived at merge from the merged spec, which is the only
         * way a hand-maintained count survives a parallel merge (P8).
         *
         * 88 → 89 in the post-merge 026 security fix: §13.7 gains `auth.session_required`,
         * landed in the SAME commit as its constant and catalog row (MISTAKES.md — a
         * catalogued code split from its constant leaves `main` red between the two).
         *
         * 89 → 97 with the versioning spec (versioning.md): the draft/release lifecycle,
         * preserved-version import and promotion add their rows to §13. Re-derived from
         * the merged document's own parse, not by adding up the rows a diff showed — this literal
         * is the one thing in the file that cannot be checked by the parse it guards.
         *
         * 97 → 99 with 039 C: §13.13 gains the authoring-capability refusals
         * (`pipeline.authoring.disabled`, `template.authoring.disabled`), landed in the
         * SAME commit as their constants and catalog rows.
         *
         * 99 → 101 with 042: §13.4 gains `pipeline.node.sql_parameter_missing` and §13.9
         * gains `template.validation.parameter_interpolated`, landed in the SAME commit as
         * their constants and catalog rows.
         *
         * 101 → 103 with 037: §13.4 gains the node-run debug query's refusals
         * (`pipeline.node.not_found`, `pipeline.node.standalone_execution_refused`), landed
         * in the SAME commit as their constants and catalog rows.
         *
         * 103 → 106 with 046: §13.9 gains `template.validation.type_invalid`,
         * `template.validation.dialect_not_allowed` and `template.validation.type_immutable`
         * (typed templates), landed in the SAME commit as their constants and catalog rows.
         * Re-derived from the merged document's own parse.
         *
         * 106 → 107 with 040: §13.9 gains `template.in_use` (the used-by delete refusal),
         * landed in the SAME commit as its constant and catalog row. Re-derived from the
         * merged document's own parse.
         *
         * 107 → 111 with 055 (promotion): §13.7 gains `auth.promotion.key_invalid` and §13.13
         * gains `pipeline.promotion.missing_datasources`, `.target_is_authoring` and
         * `.target_unreachable`, each landed in the SAME commit as its constant and catalog
         * row. Re-derived from the merged document's own parse.
         *
         * 112 → 114 with 072 (calculators): §13.2 gains `pipeline.import.context_key_missing`
         * and §13.4 gains `pipeline.node.calculator_failed`, both landed in the SAME commit as
         * their constants and catalog rows. Re-derived from the document's own parse.
         *
         * 129 → 130 with 083 (the limiter fails closed): §13.11 gains
         * `rate_limit.unavailable`, landed in the SAME commit as its constant and its 429
         * catalog row. Re-derived from the document's own parse.
         *
         * 130 → 138 with 089 §A (the dp-lake registry): §13.8 gains the eight lake-table codes
         * (six `datasource.validation.lake_*` 400s, the 409 duplicate and the 404 not-found),
         * landed in the SAME commit as their constants and catalog rows. Re-derived from the
         * document's own parse.
         *
         * 138 → 139 with 091 (`auth.api_key.expiry_invalid`, §13.7) and 139 → 140 with 094
         * (`template.validation.new_root_requires_confirmation`, §13.9 — its pipeline twin is a
         * §12 code counted by [SECTION_12_CODE_COUNT]). Re-derived from the document's own parse.
         *
         * 140 → 149 with 101 (the version lifecycle): §13.13 gains the five pipeline rows
         * (`pipeline.version.not_released` / `not_discarded` / `pinned` / `last_release` /
         * `not_eligible`, all 409 like the family default) and §13.9 the four template twins
         * (`template.version.not_released` / `not_discarded` / `last_release` / `not_eligible`),
         * landed in the SAME commit as their constants and catalog rows. Re-derived from the
         * document's own parse.
         *
         * 149 → 150 with T202 (`pipeline.node.query_timeout`, §13.4 — a statement cancelled
         * by its own JDBC query timeout reports the timeout as 504, not a failed execution).
         *
         * 150 → 152 with 102 (the lifecycle dialogs): §13.13 gains
         * `pipeline.version.confirm_mismatch` and §13.9 `template.version.confirm_mismatch`,
         * both 400 AGAINST their families' 409 default — the caller's typed confirm was
         * wrong; nothing about the version refused. Landed in the SAME commit as their
         * constants and explicit catalog rows. Re-derived from the document's own parse.
         *
         * 152 → 153 with 108 (`pipeline.node.timeout`, §13.4 — the executor's own wall-clock
         * bound on a node, 504 like its statement-level sibling). Merged 2026-09-10; re-derived
         * from the merged document's own parse.
         *
         * 153 → 155 with 109 §A (the lake per-table view isolation): §13.8 gains
         * `datasource.lake.table_unavailable` (502 — the gateway partition test classifies it
         * caller-downstream in the same commit) and `datasource.validation.lake_table_unreadable`
         * (400, the registration pre-flight refusal), landed in the SAME commit as their
         * constants and catalog rows. Re-derived from the document's own parse.
         *
         * 155 → 156 with 109 §B (the empty-dialect-property refusal): §13.8 gains
         * `datasource.validation.property_empty` (400), landed in the SAME commit as its
         * constants and catalog row.
         *
         * 156 → 162 with RBAC round 1 (112): four `auth.*` rows (`role_required`,
         * `key_issuer_role_lost`, `key_scope_unavailable`, `key_workspace_inactive`), one
         * §13.8 (`datasource.grant_required`) and two §13.12 (`workspace.last_admin`,
         * `workspace.inactive`), less one retired — `workspace.creation_forbidden` went with
         * the provisioning modes. Re-derived from the parse, not from the arithmetic.
         *
         * 162 → 163 with 113 (workspace invitations): §13.12 gains
         * `workspace.invitation.not_found` (404), landed in the SAME commit as its constants
         * (both sides of the auth mirror) and its catalog row. Re-derived from the parse.
         *
         * 163 → 170 with 118 (learned semantic layer): the seven `semantics.*` rows of the new
         * §13.15, landed in the SAME commit as their constants (pipeline-contract and the
         * datasources mirror) and their catalog rows. Re-derived from the parse.
         *
         * 171 → 172 with 120 (docs as tools): the one `mcp.*` row of the new §13.16, landed in
         * the SAME commit as its constant and its catalog row. Re-derived from the parse.
         *
         * 172 → 173 with 121 (calculator multi-output): §13.3 gains
         * `pipeline.execution.calculator_keys_partial` (400 — a proper subset of a multi-output
         * node's keys), landed in the SAME commit-chain as its constant and its catalog row.
         * Re-derived from the document's own parse.
         *
         * 173 → 175 with 123 (a table that is not there says so): §13.8 gains
         * `datasource.table_not_found` (404) and `datasource.table_forbidden` (403) — the
         * three-state table resolution every table-addressed read surface applies — landed in
         * the SAME commit as their constants (both sides of the datasources mirror) and their
         * catalog rows. Re-derived from the document's own parse.
         *
         * 175 → 176 with 125 §B (a fact names real tables): §13.15 gains
         * `semantics.ref_mismatch` (400 — the fact's text names a table its `refs` do not),
         * landed in the SAME commit as its constants (both sides of the datasources mirror)
         * and their catalog rows. Re-derived from the document's own parse.
         *
         * 176 → 177 with 139 (the MCP entry-point checks): §13.3 gains
         * `pipeline.execution.template_unrendered` (400 — the execute request is premature,
         * nothing ran; wired explicitly in [ApiErrorCatalog] EXCEPTIONS against the family's
         * 500 default), landed in the SAME commit as its constant and its catalog row.
         * Re-derived from the document's own parse.
         *
         * 177 → 178 with 140 (release checks): the one `pipeline.check.*` row of the new
         * §13.17, landed in the SAME commit as its constant and its catalog row. Re-derived
         * from the document's own parse.
         *
         * 178 → 179 with 158 (#129, the all-refused lake registry): §13.8 gains
         * `datasource.validation.lake_no_healthy_tables` (400 — the family default, so no
         * catalog row), landed in the SAME commit as its `DatasourceErrorCodes` constant.
         * Re-derived from the document's own parse.
         *
         * 179 → 180 with 172 (#172, the endpoint URL shape): §13.14 gains
         * `endpoint.path_reserved` (400 — the `endpoint.` family default, so no catalog row),
         * landed in the SAME commit as its `PipelineErrorCodes.Endpoint` constant. Re-derived
         * from the document's own parse.
         *
         * 180 → 181 with 179 (roles R3, D16): §13.7 gains `auth.key_kind_not_mintable`
         * (400 — on-demand `user` key issuance is refused on every surface; the login hook
         * mints those), landed in the SAME commit as its constants (both mirrors) and its
         * catalog row. Re-derived from the document's own parse.
         *
         * 181 → 182 with 180 (roles R4, D15): §13.7 gains `auth.principal_deactivated` (401 —
         * the deactivated-user refusal on every surface but the promotion peer), landed in
         * the SAME commit as its constants (both mirrors), its exception class and its catalog
         * row. Re-derived from the document's own parse.
         *
         * 183 → 189 with 7b (#7, the script template types): §13.9 gains
         * `template.validation.freemarker_forbidden` and the five block/surface codes
         * (`contract_invalid`, `invariant_invalid`, `test_failed`, `blocks_not_allowed`,
         * `render_not_applicable`), all 400, landed in the SAME commit as their constants and
         * their catalog rows. Re-derived from the document's own parse.
         *
         * 189 → 188 with #215 slice (b) (scopes removed, record PK8): §13.7 retires
         * `auth.scope.insufficient` and `auth.key_scope_unavailable` and gains
         * `auth.permission.undeclared` (403 — a route or tool that declares no permission), landed
         * in the SAME commit as the constants (both mirrors) and the exception class. Re-derived
         * from the document's own parse.
         *
         * 188 → 202 with 7c (#7, the SCRIPT node): the new §13.18's fourteen rows (the
         * `pipeline.script.*` execution-time family plus `script.js.unavailable`), landed in
         * the SAME commit as the constants, the catalog rows (500 family default, 503/504
         * exceptions) and the AuthErrors anchor. Re-derived from the document's own parse.
         *
         * 202 → 203 with keys v2 (#233): §13.7 gains `auth.key_name_taken` (409 — the A18
         * name conflict's own code, replacing the borrowed `pipeline.validation.duplicate_name`
         * stand-in), landed in the SAME commit as the constant, the exception and the catalog
         * row. Re-derived from the document's own parse.
         *
         * 203 → 205 with 7e (#7, the semantic link): §13.9 gains `template.implements_unresolved`
         * (400, an explicit catalog row — the bare `template.` codes have no family default) and
         * §13.13 gains `pipeline.release.template_needs_review` with HTTP `—` (a warning in the
         * release response, listed in NEVER_RETURNED_LIVE like the §13.6 type-mapping warnings),
         * landed in the SAME commit as their constants. Re-derived from the document's own parse.
         *
         * 205 → 221 with #9 (the scheduler): the new §13.19's sixteen `schedule.*` rows (two
         * 404s with explicit catalog rows, the 409 `schedule.` and 400 `schedule.validation.`
         * family defaults), landed in the SAME commit as `ScheduleErrorCodes`. Re-derived from
         * the document's own parse.
         *
         * 221 → 222 with #194 lane A: §13.3's `pipeline.execution.parameter_constraint_violation`
         * (400, an explicit catalog row — the `pipeline.execution.` family default is 500), landed
         * in the SAME commit as its constant; 222 → 224 with #9 slice 3 (the bindings): §13.19 gains
         * `schedule.validation.binding_invalid` and `schedule.validation.binding_conflict`
         * (400 — the `schedule.validation.` family default, so no explicit catalog row), landed
         * in the SAME commit as their `ScheduleErrorCodes` constants, the catalog's mirror in
         * `PipelineErrorCodes.Schedule` and the adapter that raises them. Both lanes bumped from 221;
         * re-derived from the MERGED document's own parse at the scheduler-3 merge.
         *
         * 224 → 304 with #194 lane B: the new §13.20 (Parameter sets) — 80 rows, one code each, landed
         * in the SAME commit as `ParameterErrorCodes`, its mirror `PipelineErrorCodes.Parameters` and
         * these catalog rows (the family defaults, five EXCEPTIONS, ten NEVER_RETURNED_LIVE per-parameter
         * evaluate codes). Re-derived from the document's own parse on the lane's base 2e32943e; a lane
         * merging beside it re-derives again. 304 → 305 in the same lane: the owner's third ruling
         * (2026-09-27) adds `parameter.validation.input_source_multiple_rows` (400, the family default).
         *
         * 305 → 304 with #194 lane C: §13.20 loses `parameter.validation.selector_probe_unavailable` —
         * the one code lane B documented as temporary — in the SAME commit as its constant, its mirror
         * and the selector runtime that made the probe required. Re-derived from the document's own
         * parse on the lane's base 3790e778 (305 there); a lane merging beside it re-derives again.
         *
         * 305 → 306 with #280 (on its own base): §13.19 gains `schedule.validation.target_not_released` (400 — the
         * `schedule.validation.` family default, so no explicit catalog row), landed in the SAME
         * commit as its constants in `ScheduleErrorCodes` and `PipelineErrorCodes.Schedule` and the
         * executor that raises it. Re-derived from the document's own parse.
         *
         * 304 + 1 = 305 at the 280 merge (2026-09-27): the two lanes moved the count in opposite
         * directions on the same base; re-derived from the merged document's own parse.
         *
         * 305 → 306 with #279: the new §13.21 (Request limits) gains `request.body_too_large` (413),
         * landed in the SAME commit as its `PipelineErrorCodes.Request` constant, its catalog row and
         * the `AuthErrors` anchor. Re-derived from the document's own parse.
         *
         * 306 → 307 at the 286 merge with #268 (lane 286, on origin/main dd7d807a): §13.3 gains
         * `pipeline.execution.parameter_declaration_invalid` (409, an explicit catalog row — the
         * `pipeline.execution.` family default is 500), landed in the SAME commit as its constant.
         * 279's §13.21 row (above) landed first; the merged document parses to 307.
         *
         * 307 → 371 with #10 L1a: the new §13.22 (Visualizations, 30 rows) and §13.23 (Dashboards, 34 rows) —
         * the spec §14's 21 + 24 codes (its "18" and "22" miscount its own lists) plus the lifecycle rows the
         * verbs need — landed in the SAME commit as their constants (`PipelineErrorCodes.Visualization` /
         * `.Dashboard` and the module's mirrors), these catalog rows and the two `AuthErrors` anchors.
         * Re-derived from the document's own parse.
         *
         * 371 → 372 with #320: `parameter.in_use` (§13.20, 409 — the consumer binding the parameter record reserved),
         * landed in the SAME commit as `ParameterErrorCodes.IN_USE`, its `PipelineErrorCodes.Parameters` mirror and its
         * explicit catalog row (it shares no family prefix with the `parameter.version.` 409s).
         *
         * 372 → 373 at the L2 merge (#10): `dashboard.validation.too_many_invocations` (§13.23, 400 — a dashboard whose
         * distinct source invocations exceed `max-executions-per-refresh`). L2 and #320 had each moved 371 → 372 on their
         * own bases, so the identical edits merged silently; the merged document parses to 373.
         *
         * 373 → 374 with #336: §13.4 gains `pipeline.node.commit_failed` (502 — the streamed read's
         * finalizing commit refused, an explicit catalog row beside its `query_execution_failed`
         * sibling), landed in the SAME commit as its constant. Re-derived from the document's own parse.
         *
         * 374 → 375 with L5 (#367): §13.23 gains `dashboard.binding.path_invalid` (400 — a dashboard
         * binding's folder fails the grammar, or names no folder of the caller's own tree), landed in
         * the SAME commit as its constants (pipeline-contract v1.49).
         *
         * 375 → 376 with #442a: schedule.validation.notifications_invalid (400).
         *
         * 376 → 377 with #490: §13.20 gains `parameter.validation.query_too_long` (400 — the
         * parameter-set search needle over its bound), landed in the SAME commit as its constants
         * (pipeline-contract v1.56). Re-derived from the document's own parse.
         *
         * 377 stays 377 with #504b: §13.20's `parameter.validation.query_too_long` row RETIRES and
         * §13.21 gains `request.query_too_long` (400 — the shared search-needle refusal), landed in
         * the SAME commit as its constant, the catalog rows and the retirement. Re-derived from the
         * document's own parse.
         *
         * 377 → 379 with #442b: §13.19 gains `schedule.notification.not_found` (404, an explicit
         * catalog row) and `schedule.notification.not_resendable` (409 — the `schedule.` family
         * default, so no explicit row), landed in the SAME commit as their constants in
         * `ScheduleErrorCodes` and `PipelineErrorCodes.Schedule` and the resend that raises them.
         * 379 → 380 with #442c: schedule.notification.backlog_full (409, schedule family default).
         *
         * 380 → 416 with #517: the release-dependency switch (record §14, no deprecation window) —
         * eight `<family>.release.*` rows in each of §13.9, §13.13, §13.20, §13.22 and §13.23 (40),
         * minus the four rows they replace (the pipeline and parameter template-only refusals,
         * renamed to `dependency_not_released`, and the visualization/dashboard
         * `dependency_not_released` rows, rewritten in place). Re-derived from the document's own parse.
         *
         * 416 → 419 with #464: the new §13.24 gains `navigation.request.invalid` (400, the
         * `navigation.` family default), `navigation.view.unavailable` and
         * `navigation.metadata.too_large` (both 503, explicit catalog rows), landed in the SAME
         * commit as their `PipelineErrorCodes.Navigation` constants. Re-derived from the document's
         * own parse (this regex over the file: 416 at the base, 419 after).
         *
         * 419 → 420 with #778: §13.13's `pipeline.promotion.lake_table_unavailable` (409, an
         * explicit catalog row), landed in the SAME commit as its `PipelineErrorCodes.Versioning`
         * constant. Re-derived from the document's own parse (419 at the base, 420 after).
         * 420 → 423 with #785 (re-derived at the merge after #778): the new §13.25 gains `lake.catalog.fenced`,
         * `lake.catalog.restoring` and `lake.catalog.outcome_unknown`, all `—` rows
         * (NEVER_RETURNED_LIVE: they arise inside DP's own catalog writes and no route reaches them
         * before P8), landed in the SAME commit as their `PipelineErrorCodes.Lake` constants.
         * 423 → 425 with #795: §13.5 gains `pipeline.staging.scratch_exhausted` and
         * `pipeline.staging.scratch_limit_exceeded` (both 500, the `pipeline.staging.` family
         * default — no explicit catalog row), landed in the SAME commit as their
         * `PipelineErrorCodes.Staging` and `StagingErrorCodes` constants.
         * 425 → 437 with #798: §13.25 gains the twelve `lake.definition.*` rows, all `—`, landed in the SAME
         * commit as their `PipelineErrorCodes.Lake` constants. Re-derived from the document's own parse.
         * 437 → 438 with #811: §13.25 gains `lake.definition.apply_unclassified` (`—`, NEVER_RETURNED_LIVE), landed
         * in the SAME commit as its `PipelineErrorCodes.Lake` constant.
         * #799 adds the delivery/append refusals, bringing the count to 475.
         * 475 → 477 with #818: datasource.managed and lake.unavailable. Both lanes share lake.table.unavailable.
         * The merged document, constants and catalog rows carry the same union.
         * 477 → 480 with #841 (G0): `datasource.write.busy`, `endpoint.write.busy` and `schedule.write.busy`, all 409,
         * landed in the SAME commit as their constants and catalog rows.
         * 480 → 505 with #786: §13.14 gains the API version lifecycle, pin and authoring rows (11) and the API
         * family's nine `endpoint.release.*` refusals; §13.9/§13.13/§13.20/§13.22/§13.23 each gain
         * `<family>.release.metadata_unavailable` (503) — 20 + 5. Re-derived from the document's own parse with
         * [STATUS_ROW_REGEX], landed in the SAME commit as the constants and catalog rows.
         * 505 → 506 with #786: §13.14 gains `endpoint.version.confirm_mismatch` (400), the API purge dialog's typed
         * confirm, landed in the SAME commit as its constant and catalog row.
         * 506 → 507 with #786 R1: §13.14 gains `endpoint.version.last_release` (409, the `endpoint.version.` family
         * default), the guarded entity deletion's refusal, landed in the SAME commit as its constant.
         * 507 → 508 with #786 U2 (recounted with [STATUS_ROW_REGEX]): §13.19 gains
         * `schedule.validation.payload_schema_unsupported` (400, the `schedule.validation.` family default), the
         * stored schema-1 payload's refusal, landed in the SAME commit as its constants.
         * 508 → 511 with #875 (G4, recounted with [STATUS_ROW_REGEX]): the new §13.26 Dependency trees gains
         * `dependencies.request.invalid` (400), `dependencies.metadata.unavailable` (503) and
         * `dependencies.response.too_large` (503), landed in the SAME commit as their constants, catalog rows and routes.
         * 511 → 512 with #847 (recounted with [STATUS_ROW_REGEX] on the merged document): §13.7 gains
         * `auth.secret_verification.unavailable` (503), landed in the SAME commit as its constants and
         * catalog row.
         * 512 → 513 with #803: §13.5 gains `pipeline.staging.scratch_blocked` (500, the `pipeline.staging.`
         * family default — no explicit catalog row), the permanent scratch refusal beside leftover files, landed
         * in the SAME commit as its `PipelineErrorCodes.Staging` and `StagingErrorCodes` constants.
         * 513 → 514 with #967 (recounted with [STATUS_ROW_REGEX]): §13.25 gains
         * `lake.append.partition_value_out_of_range` (400), the append's refusal of a value a numeric `truncate`
         * partition cannot hold, landed in the SAME commit as its constant and catalog rows.
         *
         * 514 → 515 with #958: §13.25's `lake.maintenance.clock_skew` (HTTP `—`), the lake remover's clock-skew
         * refusal, listed in `NEVER_RETURNED_LIVE`; landed in the SAME commit as its constant.
         * 515 → 516 with #957 (recounted with [STATUS_ROW_REGEX] on the merged document, after #958's row):
         * §13.25 gains `lake.maintenance.deadline` (—), a maintenance run's deadline refusal, landed in the SAME
         * commit as its constant and its NEVER_RETURNED_LIVE entry.
         * 516 → 518 with #956 (recounted with [STATUS_ROW_REGEX] on the merged document, after #957's row): §13.25
         * gains `lake.profile.invalid` and `lake.profile.not_found` (HTTP `—`, no route before P8), landed in the
         * SAME commit as their constants and `NEVER_RETURNED_LIVE` entries.
         * 518 → 519 with #962: §13.25 gains `lake.maintenance.cleanup_incomplete` (HTTP `—`), a cleanup or purge
         * deletion that did not finish its removal, landed in the SAME commit as its constant and its
         * `NEVER_RETURNED_LIVE` entry.
         * 519 → 520 with #994: §13.5 gains `pipeline.staging.result_incomplete` (500, the staging family default; no
         * `ApiErrorCatalog` row), TEMPORARY, landed in the SAME commit as its constants.
         *
         * 520 → 522 with #1033 (recounted with [STATUS_ROW_REGEX]): §13.3 gains
         * `pipeline.execution.local_write_refused` (400, an explicit catalog row against the
         * family's 500 default) and `pipeline.execution.local_write_commit_failed` (502, an
         * explicit catalog row beside node commit_failed), landed in the SAME commit as their
         * constants, the §4.1 meter row and the gateway-partition classification.
         *
         * 522 → 525 with #1037: §13.14 gains `endpoint.method_invalid` (400, an explicit catalog
         * row), `endpoint.mutations_disabled` (503, explicit) and
         * `endpoint.promotion.method_unsupported` (409, the promotion family default), landed in
         * the SAME commit as their constants and `PipelineErrorCodesSpecDriftTest`'s
         * `KNOWN_TWO_SEGMENT_CODES` additions.
         *
         * 525 → 528 with #1034: §13.4 gains `pipeline.node.dml_key_correlation_failed`,
         * `pipeline.node.dml_affected_rows_mismatch` and `pipeline.node.dml_insert_unqualified`,
         * all 500 through the `pipeline.node.` family default (no explicit catalog row), landed
         * in the SAME commit as their constants.
         *
         * 528 → 533 with #1038: §13.3 gains `pipeline.execution.request_body_invalid` (400) and
         * §13.14 gains `endpoint.request_body_incompatible` (409), `endpoint.request.body_invalid`
         * (400), `endpoint.request.too_large` (413) and `endpoint.request.unsupported_media_type`
         * (415), each an explicit catalog row landed in the SAME commit as its constant.
         *
         * 533 → 536 with #1039: §13 gains `idempotency.reservation_unavailable` (503, explicit
         * catalog row), `endpoint.dependency_unavailable` (503, explicit catalog row) and
         * `endpoint.request.idempotency_key_invalid` (400 through the `endpoint.request.` family
         * default), landed in the SAME commit as their constants.
         *
         * 536 → 540 with #1043: §13.27 gains `execution.capture.already_active` (409),
         * `execution.capture.not_found` (404), `execution.capture.expired` (410) and
         * `execution.capture.invalid` (400), each an explicit catalog row landed in the SAME commit
         * as its constant.
         *
         * 540 → 539 with #1153: §13.14 retires `endpoint.promotion.key_missing` (409) — a promotion
         * carries no key name — its constant, catalog row and document row removed in the SAME commit.
         *
         * 539 → 542 with #523 (promotion-tree-walk): §13.13 gains nine `pipeline.promotion.*` codes and §13.9, §13.13,
         * §13.14, §13.20, §13.22 and §13.23 each lose the promotion peer's full-closure refusal (six rows): 9 − 6 = 3.
         *
         * 542 → 543 with promotion-tree-walk's APIs as rows: §13.14 gains `endpoint.promotion.hash_mismatch` (400) and
         * `endpoint.promotion.timeout_out_of_bounds` (409) and retires `endpoint.promotion.method_unsupported` (409):
         * 2 − 1 = 1, each in the SAME commit as its constant and catalog row.
         *
         * 543 → 544 with #1127 r2: §13.23 gains `dashboard.disposed` (HTTP `—`, the embedded
         * client's action-gate refusal, listed in NEVER_RETURNED_LIVE; #1156), landed in the SAME
         * commit as its constants.
         *
         * 544 → 546 with #1124: §13.23 gains `dashboard.end_user.refused` (`400 / 403` — 403 for
         * `caller_may_not_send`, 400 for a malformed value; the one row with two statuses) and
         * `dashboard.end_user.missing` (400), landed in the SAME commit as their constants.
         *
         * 546 → 547 with #1135: §13.20 gains `parameter.evaluate.end_user_required` (409), landed with its constant.
         *
         * 547 → 548 with #1135 r5: §13.20 gains `parameter.validation.end_user_unsupported` (400), landed with its constant.
         *
         * 548 → 555 with #1133: §13.23 gains the seven `dashboard.end_user_lookup.*` rows, landed with their constants.
         *
         * 555 → 554 with #1229: §13.5 loses #994's temporary `result_incomplete` row, with its constants.
         *
         * 554 → 555 with #1236: §13.8 gains `datasource.validation.metadata_target_forbidden` (400), landed with its
         * constants.
         *
         * 555 → 558 with #1237: §13.7 gains `auth.mfa_required` (401),
         * `auth.authorization_unavailable` (503), and `auth.rate_limited` (429).
         *
         * 558 → 560 with #1287: §13.2 gains `pipeline.import.result_policy_conflict` (409) and
         * §13.10 gains `result.policy_unavailable` (503).
         *
         * 560 → 561 with #1291: §13.13 gains `pipeline.promotion.receipt_conflict` (409).
         *
         * 561 → 562 with #820: §13.25 gains `lake.definition.unapplied_release` (HTTP `—`, NEVER_RETURNED_LIVE).
         * 562 → 570 with #1365: the new §13.28 holds the eight `configuration.*` codes.
         * 570 → 593 with #1348: two writer and selection refusals plus 21 private design codes.
         * 593 → 595 with #1353: §13.29 gains `page.busy` (429) and `page.binding_invalid` (500).
         * 595 → 600 with #1354: §13.29 gains `page.enrollment_required` (409) and §13.31 gains
         * `content.invalid_record` (400), `content.not_found` (404), `content.conflict` (409) and `content.quota` (409).
         */
        const val SECTION_13_ROW_COUNT = 600

        /**
         * §12's distinct validation codes.
         *
         * 48 → 58 with 072: §12.10's ten CALCULATOR-node rules, landed in the SAME commit as
         * their constants.
         *
         * 58 → 59 with 094: `pipeline.validation.new_root_requires_confirmation` — the MCP
         * surface's refusal of a name that mints a new top-level folder without confirmation.
         * A 400 like every other §12 code; landed in the SAME commit as its constant.
         *
         * 59 → 60 with 101: `pipeline.validation.pipeline_reference_not_released` — a PIPELINE
         * node pinning a child version that is not RELEASED (D58). Landed in the SAME commit
         * as its constant.
         *
         * 60 → 61 with 108: `pipeline.validation.node_timeout_invalid` — a node's own
         * `settings.timeout_seconds` outside `1..node-timeout-max-seconds` (§4.11). Landed in
         * the SAME commit as its constant.
         *
         * 61 → 64 with 121 (calculator multi-output): §12.10's three mapping rules
         * (`calculator_output_shape_mismatch`, `calculator_output_unknown`,
         * `calculator_outputs_incomplete`), landed in the SAME commit-chain as their constants.
         *
         * 64 → 66 with 139 (the MCP entry-point checks): §12.11's two gates
         * (`pipeline.validation.table_not_learned`, `pipeline.validation.door_unacknowledged`),
         * both 400 like the family default, landed in the SAME commit as their constants.
         * Re-derived from the document's own parse.
         *
         * 66 → 67 with 140 (release checks): §12.12's `pipeline.validation.check_invalid` —
         * one code for every `checks[]` declaration defect. A 400 like every other §12 code;
         * landed in the SAME commit as its constant.
         *
         * 67 → 69 with 156 (#2): `pipeline.validation.pipeline_query_timeout_invalid` and
         * `pipeline.validation.node_query_timeout_invalid` (§12.8) — both resolve through the
         * `pipeline.validation.` family default (400), no `ApiErrorCatalog` entry needed.
         *
         * 69 → 79 with 7c (#7, the SCRIPT node): §12.13's ten rules
         * (`pipeline.validation.script_*`), landed in the SAME commit as their constants. All
         * 400 like the family default; re-derived from the document's own parse.
         *
         * 79 → 84 with #194 lane A (the shared parameter validator): §12.7's `default_invalid`,
         * `constraint_not_applicable`, `constraint_invalid`, `pattern_invalid` and
         * `cardinality_unsupported` — all 400 through the family default, landed in the SAME
         * commit as their constants. Re-derived from the document's own parse.
         *
         * 84 → 85 with #264: §12.9's `pipeline_parameter_invalid` — the composition twin of
         * `default_invalid`, 400 through the family default (which is why the brief's
         * `SECTION_13_ROW_COUNT` does not move: a §12 row carries no HTTP column), landed in
         * the SAME commit as its constant. Re-derived from the document's own parse.
         *
         * 85 → 91 with #1034: §12.4's DML shape rules (`dml_output_required`,
         * `dml_operation_required`, `dml_operation_invalid`, `dml_key_invalid`,
         * `dml_input_invalid`, `dml_field_forbidden`) — all 400 through the family default,
         * landed in the SAME commit as their constants.
         *
         * 91 → 92 with #1124: §12.7's `end_user_parameter_shape` — a parameter named `end_user_id` that is
         * not a required, single STRING; 400 through the family default, landed in the SAME commit as its
         * constant.
         *
         * 92 → 95 with #1287: §12.8's `result_settings_invalid`, `result_output_invalid`, and
         * `result_policy_invalid` — all 400 through the family default, landed in the SAME commit as their constants.
         */
        const val SECTION_12_CODE_COUNT = 95
    }
}

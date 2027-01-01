package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.pages.witness.WorkspacePrefix
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.containers.GenericContainer
import java.security.SecureRandom
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.util.Base64
import java.util.UUID
import javax.sql.DataSource

/**
 * The migration test required by module-structure.md §5.10: Flyway runs against a
 * clean Postgres container and the resulting schema is asserted against
 * metadata-db.md §4/§5.
 *
 * It boots the application rather than driving the Flyway API directly, for two
 * reasons. First, that is the path production actually takes — Flyway is applied by
 * Spring Boot autoconfiguration on startup (metadata-db.md §7.2), so testing the API
 * in isolation would verify a code path nothing runs. Second, §3.1 rule 2 confines
 * the Flyway dependency to `app`; a compile-time Flyway import here would put it in
 * a second module.
 *
 * Assertions are plain JDBC over `information_schema` / `pg_catalog` deliberately:
 * they describe the schema the way the spec does, so a reviewer can diff this file
 * against metadata-db.md §4 line by line.
 */
@SpringBootTest(classes = [DatapipelinesApplication::class])
@Suppress("LargeClass") // one class per shipped migration family, asserted schema-line-by-schema-line (§5.10)
class FlywayMigrationIntegrationTest {
    /**
     * The catalog as the login that OWNS it sees it: `information_schema` shows a login only what it may touch, and the
     * application may not even read the migration history (V70, #1236). What the application itself may do is
     * `MetadataPrivilegeSplitIntegrationTest`'s subject.
     */
    private val dataSource: DataSource by lazy {
        DriverManagerDataSource(postgres.jdbcUrl, MetadataLogins.MIGRATOR, postgres.password)
    }

    // One row per shipped migration: the list grows with every migration by design (#785 took it past 60 lines).
    @Test
    @Suppress("LongMethod") // the inventory IS the assertion: one line per shipped migration, in order
    fun `every shipped migration is recorded as applied and successful`() {
        val rows =
            query(
                "SELECT COALESCE(version, 'R') || '|' || description || '|' || success FROM flyway_schema_history ORDER BY installed_rank",
            ) { it.getString(1) }

        rows shouldContainExactly
            listOf(
                "1|initial schema|true",
                "2|datasource introspection include schemas|true",
                "3|execution lineage|true",
                "4|workspaces rekey|true",
                "5|local password auth|true",
                "6|version lifecycle|true",
                "7|hierarchical template names|true",
                "8|typed templates|true",
                "9|datasource last test outcome|true",
                // 068 (renumbered V11→V10 at merge: it landed before 066, which now takes V11).
                "10|datasource credential key version|true",
                // 074 — published endpoints (066 is shelved, so this takes V11).
                "11|published endpoints|true",
                // 077 — the §4.1 folder requirement's deploy gate. No DDL: a DO-block
                // pre-check only, which is why no other assertion in this file moves.
                "12|folder required|true",
                // 087 §A — the credential-kind rename + columns + three CHECKs.
                "13|datasource credential kind|true",
                // 087 §C — LAKE joins chk_datasource_dialect. No data change.
                "14|lake dialect|true",
                // 089 §A — the dp-lake catalog: one table, one named UNIQUE, one CHECK.
                "15|lake tables|true",
                // 089 §F — LAKE joins template_versions.chk_dialect (the 088 showcase's
                // LAKE template insert, and every LAKE DQL template, violated the V8 set).
                "16|lake template dialect|true",
                // 091 §A — `server` joins chk_api_keys_kind. No data change: no existing row
                // can hold a value the CHECK did not admit until now.
                "17|api key kind server|true",
                // 099 — D55: `pipelines.current_version` / `templates.current_version` become
                // nullable and lose their DEFAULT 0 (NULL = never released). The two UPDATEs are
                // expected to touch zero rows — no writer ever left the sentinel behind.
                "18|draft first create|true",
                // 101 — the version lifecycle: discard stamps + the is_deleted retirement.
                "19|version lifecycle|true",
                // 102 — the write-surface stamps on both version tables (owner ruling
                // 2026-09-09): created_via / updated_via, CHECK'd, defaulting 'session'.
                "20|version write surface|true",
                // 108 §D — the instance heartbeat the crash sweep reads (V20 was taken by 102 at merge).
                "21|execution heartbeat|true",
                // 109 §A — the per-table lake view-creation outcome columns (both NULL = healthy).
                "22|lake table view errors|true",
                // 112 — RBAC round 1: capability onto the membership, workspace deactivation,
                // the `demo` seed, and the datasource grant table that replaced "global".
                "23|rbac core|true",
                // 113 — workspace invitations: the email-keyed membership-waiting-for-its-user
                // (auth.md §4.6); the login path materialises it.
                "24|workspace invitations|true",
                // 118 — the learned semantic layer's store (metadata-db §4.18).
                "25|learned facts|true",
                // 136 §B — chk_learned_facts_refs re-created scope-aware: a WORKSPACE rule may
                // carry no refs. Same constraint name, so the CHECK inventory below does not move.
                "26|learned facts workspace rule refs|true",
                // 137 — mail_sends: the claim row behind every notice (metadata-db §4.19).
                "27|mail sends|true",
                // 140 — pipeline_check_runs: the server-side record of every release check run
                // (metadata-db §4.20).
                "28|pipeline check runs|true",
                // 177 (#177) roles R1 — ONE role per membership and invitation (D1/D20), replacing
                // V23's three flags; `WorkspaceRolesMigrationTest` proves the backfill and the down path.
                "29|workspace roles|true",
                // 177 (#177) D11 — `triggered_by` → `executed_by` + `executed_by_key_kind`
                // (metadata-db §4.6).
                "30|executions executed by|true",
                // 179 — D16: the login-minted MCP key (sealed secret, the flag, one live
                // `user` key per (user, workspace)).
                "31|login minted mcp keys|true",
                // 213 — show-once (D16 amended 2026-09-23): every pre-amendment sealed copy
                // cleared, the fleet hash-only; data-only, no DDL.
                "32|mcp key sealed copy cleared|true",
                // 7b (#7) — the transform blocks: three jsonb columns, chk_template_type's
                // four values, chk_type_dialect required-iff-sql, chk_transform_blocks.
                "33|transform template blocks|true",
                // 215b (#215) — users.kind, api_keys.created_by + role + chk_api_keys_role, one
                // service identity per endpoint/server key, api_keys.scopes dropped.
                "34|key identities and roles|true",
                // 7e (#7) — template_implements (a transform version's cited facts, outside the
                // hash) and the partial successor index on learned_facts.supersedes.
                "36|template implements|true",
                // keys v2 (#233) — kind `user`→`mcp` (A19), the login-minted keys converted or
                // revoked (A15/B4), `minted_at_login` dropped (A15), the CHECK replaced with the
                // robot-member matrix (A13/A14) and the live `(workspace_id, name)` uniqueness (A18).
                // Renumbered V37 → V37 at the 233c base refresh (V36 landed first).
                "37|keys v2 robot members|true",
                // #9 scheduler lane 1 — schedules, schedule_runs, schedule_run_events (append-only by
                // trigger), db-scheduler 16.12.0's own scheduled_tasks, and SCHEDULE in chk_triggered_via.
                "38|scheduler core|true",
                // #194 lane B — parameter_sets + parameter_set_versions (the templates shape, one-draft index).
                "39|parameter sets|true",
                // #258 (V40) — the run carries the execution's own timing (scheduler follow-ups, lane 253).
                "40|schedule run execution timing|true",
                "41|retire pre rep5 endpoint rows|true",
                // #10 L1a — visualizations + dashboards (the V39 shape twice, one-draft index each) and the two
                // test-evidence tables L4 writes (a run per session over one version, one capped screenshot per run).
                "42|visualizations and dashboards|true",
                // #10 L2 — DASHBOARD in chk_triggered_via, dashboard_refreshes and its execution link.
                "43|dashboard refreshes|true",
                // #10 L4a — the screenshot upload capability's durable columns on the runs table.
                "44|visualization test capabilities|true",
                // #10 L5 (#367) — the `dashboard` key kind: the three CHECKs widen, dashboard_key_bindings lands.
                "45|dashboard key kind|true",
                // #331 (V46) — the pins path the containment probe reads; the up-and-down rehearsal
                // on a demo-shaped copy is the lane's evidence.
                "46|dashboard pins gin|true",
                // #328 (V47) — the release's caller-output record: two nullable JSONB columns
                // (pipeline_executions.result_schema_json, pipeline_versions.caller_output_json).
                "47|release result columns|true",
                // #376 (V48) — the parameter-set evaluation history: parameter_evaluations + parameter_evaluation_queries.
                "48|parameter evaluations|true",
                "49|schedule notification settings|true",
                // script-node-rename (V50) — the TRANSFORM→SCRIPT node-type rename: stored
                // pipeline bodies rewritten with their hashes re-stamped, V33's blocks
                // constraint renamed (the V33 file itself byte-identical).
                "50|script node type|true",
                // #442b (V51) — the schedule notification outbox: one event per selected run transition
                // (or schedule block), one delivery per recipient, and the trail's four notification kinds.
                "51|schedule notification outbox|true",
                // #778 (V52) — the lake reference index: one scan row per released pipeline / parameter-set
                // version, one row per table position its renderings name (metadata-db §4.41–§4.42).
                "52|lake reference index|true",
                // #785 (V53) — the managed lake's catalog core: Iceberg's two catalog tables in the V1 shape,
                // lake_control / lake_leases / lake_table_revisions, the dp_fence and revision triggers.
                "53|lake catalog core|true",
                // #798 (V54) — managed lake table definitions: namespaces, managed tables, definition versions, the
                // column-semantics projection, and lake_tables' origin / revision_seq.
                "54|lake definitions|true",
                "55|lake deliveries|true",
                "56|lake reader leases|true",
                // #844 (V57) — the settlement page's (table_id, id) partial index replaces V55's (table_id, state) one.
                "57|lake deliveries keyset index|true",
                // #786 (V58) — API versions with exact pipeline pins and the entity's own current pointer
                // (metadata-db §4.13a); no data backfill in SQL (the conversion is code).
                "58|published endpoint versions|true",
                // #874 (V59) — the datasource's local incarnation UUID and generation counter (metadata-db §4.10),
                // backfilled by their DEFAULTs on every row, soft-deleted ones included.
                "59|datasource incarnation|true",
                // #957 (V60) — lake maintenance runs: one row per admitted run, one `running` row per table
                // (partial unique index), the run's deadline (metadata-db §4.55).
                "60|lake maintenance runs|true",
                // #956 (V61) — lake maintenance profiles: the profile table with its two built-ins, every managed table's
                // profile reference, and policy_json emptied to the table's pause keys (metadata-db §4.49, §4.56).
                "61|lake profiles|true",
                // #961 (V62) — the published deliveries' index: a feed's newest published deliveries of one table in
                // order, for lateness per feed (metadata-db §4.53).
                "62|lake deliveries published index|true",
                // #959 (V63) — the lake maintenance planner: measurements, daily usage, the one plan row, the purge
                // deletion stamp and the run-history index (metadata-db §4.57–§4.59).
                "63|lake maintenance plan|true",
                // #964 (V64) — the lake storage breakdown: the latest six-row inventory per table (metadata-db §4.60).
                "64|lake storage inventory|true",
                // #1037 (V65) — method identity for published endpoints, exact mutation grants for bindings (§4.13/§4.14).
                "65|published endpoint methods|true",
                // #1035 (V66) — execution commit outcomes: OUTCOME_UNKNOWN status, the commit attempt/confirmation stamps,
                // the family settlement flag and the result-unavailable flag (metadata-db §4.6).
                "66|execution commit outcomes|true",
                // #1039 (V67) — the durable Idempotency-Key reservation and the origin of every published mutation run
                // (metadata-db §4.61).
                "67|published mutation reservations|true",
                // #1043 (V68) — runtime capture: administrator windows, the reservation's admission-time capture
                // decision, a captured run's private values and its closing summary (metadata-db §4.61–§4.64).
                "68|execution capture|true",
                // #1111 (V69) — the namespace-writes opt-in on a GET binding, false by default and on every existing row,
                // CHECKed to GET rows only (metadata-db §4.14).
                "69|endpoint binding namespace writes|true",
                // #1236 (V70) — the application stops owning its own database: the empty schema `customer_auth`, and
                // grants that leave the runtime login able to read and write rows and no more (metadata-db §7.9).
                "70|metadata privilege split|true",
                // #1237 (V71) — management member MFA: authenticators, single-use enrollment authorizations, challenges.
                "71|member mfa|true",
                // #1285 (V72) — write admission and revocation fences: write_fences, write_admissions, write_admission_fences.
                "72|write admission|true",
                // #1286 (V73) — write recovery and access transitions: write_transitions, write_transition_fences,
                // write_transition_decisions, write_recovery_work (seeded from admitted rows), write_restore_holds.
                "73|write recovery|true",
                // #1288 (V74) — durable result references: execution_result_references, and the marker on
                // pipeline_executions that keeps a missing binding from being read as a legacy result.
                "74|execution result references|true",
                // #1289 (V75) — who computes a reusable result, who waits for it and what may never be served again:
                // result_restore_state, result_fill_heads, result_fill_attempts, result_waiters, result_purge_targets
                // and result_purge_markers.
                "75|result fill recovery|true",
                // #1291 (V76) — durable promotion transport, receipts and inert staged versions:
                // promotion_send, promotion_receive, promotion_receipt, promotion_staged_version.
                "76|promotion transport|true",
                // #1293 (V77) — shared identity provider registry, versions, commands and audit:
                // auth_registry_state, auth_providers, auth_provider_versions, auth_registry_commands, auth_registry_audit.
                "77|provider registry|true",
                // #1337 (V78) — shared login directory, provider namespaces, readiness, inventory and audit:
                // auth_provider_namespaces, auth_identities, auth_identity_bindings, auth_directory_readiness,
                // auth_directory_inventory, auth_directory_audit.
                "78|shared login directory|true",
                // #1338 (V79) — exact System entry approvals, System entry bindings and the approval on registry audit:
                // auth_entry_approvals, auth_system_entries (metadata-db §4.96–§4.97).
                "79|browser entry approval|true",
                "80|system configuration|true",
                // #1239 (V81) — OAuth clients, attempts, codes, grants, revocations and issuer keys (metadata-db §4.104).
                "81|oauth grants|true",
                "82|page and shape designs|true",
                "83|site continuity|true",
                "84|site first use|true",
                "85|pages source certifications|true",
                // #1338 — the repeatable downgrade barrier of V79 (metadata-db §7.18; repeatables run in description order,
                // so it comes first; BrowserEntryApprovalDowngradeBarrierIntegrationTest).
                "R|browser entry approval downgrade barrier|true",
                // #1035 — the repeatable downgrade barrier of V66 (repeatables run in description order, so it precedes
                // #1037's): a binary that does not resolve it refuses to start on V66 metadata (metadata-db §7.5;
                // ExecutionCommitOutcomeDowngradeBarrierIntegrationTest).
                "R|execution commit outcome downgrade barrier|true",
                // #1239 — the repeatable downgrade barrier of V81 (metadata-db §7.22).
                "R|oauth grants downgrade barrier|true",
                // #1037 — the repeatable downgrade barrier (version column NULL, shown as R): a binary that does not resolve it
                // refuses to start on V65 metadata (metadata-db §7.4; PublishedMethodDowngradeBarrierIntegrationTest).
                "R|published endpoint method downgrade barrier|true",
                // #1337 — the repeatable downgrade barrier of V78 (metadata-db §7.7).
                "R|shared login directory downgrade barrier|true",
            )
    }

    /**
     * 137 (V27) — the claim table: one row per message identity `(user, kind, act)`, the
     * closed kind list checked, the user FK cascading. The UNIQUE is what makes "the welcome
     * mail carrying a password never goes twice" a database fact — proven by a second INSERT
     * being refused, the V17 rule (a constraint that parses but does not bind is invisible to
     * a text assertion).
     */
    @Test
    fun `V27 claims one row per user, kind and act, and refuses a kind outside the closed list`() {
        val userId = UUID.randomUUID()
        val actId = UUID.randomUUID()
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    SharedE2e.withHumanDirectory(
                        "INSERT INTO users (id, email, display_name, provider, provider_subject) " +
                            "VALUES ('$userId', 'v27-$userId@datapipelines.test', 'V27', 'local', 'v27-$userId')",
                    ),
                )
                statement.execute(
                    "INSERT INTO mail_sends (id, user_id, kind, act_id, recipient) " +
                        "VALUES ('${UUID.randomUUID()}', '$userId', 'welcome', '$actId', 'v27@datapipelines.test')",
                )
                val duplicate =
                    shouldThrow<SQLException> {
                        statement.execute(
                            "INSERT INTO mail_sends (id, user_id, kind, act_id, recipient) " +
                                "VALUES ('${UUID.randomUUID()}', '$userId', 'welcome', '$actId', 'v27@datapipelines.test')",
                        )
                    }
                duplicate.message.orEmpty() shouldContain "uq_mail_sends_message"
                val badKind =
                    shouldThrow<SQLException> {
                        statement.execute(
                            "INSERT INTO mail_sends (id, user_id, kind, act_id, recipient) VALUES " +
                                "('${UUID.randomUUID()}', '$userId', 'newsletter', '${UUID.randomUUID()}', 'v27@datapipelines.test')",
                        )
                    }
                badKind.message.orEmpty() shouldContain "chk_mail_sends_kind"
                // The row proves an attempt: claimed now, nothing else stamped yet.
                statement.execute("DELETE FROM users WHERE id = '$userId'")
                statement.execute("DELETE FROM auth_identities WHERE side = 'system' AND local_account_id = '$userId'")
            }
        }
        query("SELECT COUNT(*) FROM mail_sends WHERE user_id = '$userId'") { it.getInt(1) }.single() shouldBe 0
    }

    /**
     * 140 (V28) — the check-run table: append-only history keyed by (pipeline, version, check),
     * both closed lists proven by INSERT (the V17 rule — a constraint that parses but does not
     * bind is invisible to a text assertion). The FK is to `pipelines(id)` only, so a check row
     * for a version NUMBER no stored version row still carries is legal — a purged draft's runs
     * are history the table keeps (metadata-db §4.20).
     */
    @Test
    fun `V28 records a check run and refuses a via or verdict outside the closed lists`() {
        val userId = UUID.randomUUID()
        val pipelineId = UUID.randomUUID()
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    SharedE2e.withHumanDirectory(
                        "INSERT INTO users (id, email, display_name, provider, provider_subject) " +
                            "VALUES ('$userId', 'v28-$userId@datapipelines.test', 'V28', 'local', 'v28-$userId')",
                    ),
                )
                statement.execute(
                    "INSERT INTO pipelines (id, name, display_name, description, owner_id, workspace_id, current_version)" +
                        " VALUES ('$pipelineId', 'v28/probe', 'V28 probe', '', '$userId'," +
                        " (SELECT id FROM workspaces LIMIT 1), NULL)",
                )
                // Version 7 has no pipeline_versions row at all — the plain FK admits the run.
                statement.execute(
                    "INSERT INTO pipeline_check_runs (id, pipeline_id, version, check_id, ran_by, via, verdict, duration_ms) " +
                        "VALUES ('${UUID.randomUUID()}', '$pipelineId', 7, 'share_q4', '$userId', 'release', 'pass', 12)",
                )
                val badVia =
                    shouldThrow<SQLException> {
                        statement.execute(
                            "INSERT INTO pipeline_check_runs (id, pipeline_id, version, check_id, via, verdict) VALUES " +
                                "('${UUID.randomUUID()}', '$pipelineId', 7, 'share_q4', 'cron', 'pass')",
                        )
                    }
                badVia.message.orEmpty() shouldContain "chk_pipeline_check_runs_via"
                val badVerdict =
                    shouldThrow<SQLException> {
                        statement.execute(
                            "INSERT INTO pipeline_check_runs (id, pipeline_id, version, check_id, via, verdict) VALUES " +
                                "('${UUID.randomUUID()}', '$pipelineId', 7, 'share_q4', 'mcp', 'maybe')",
                        )
                    }
                badVerdict.message.orEmpty() shouldContain "chk_pipeline_check_runs_verdict"
                // Plain FK, no cascade: the history row goes first, then its pipeline.
                statement.execute("DELETE FROM pipeline_check_runs WHERE pipeline_id = '$pipelineId'")
                statement.execute("DELETE FROM pipelines WHERE id = '$pipelineId'")
                statement.execute("DELETE FROM users WHERE id = '$userId'")
                statement.execute("DELETE FROM auth_identities WHERE side = 'system' AND local_account_id = '$userId'")
            }
        }
        query("SELECT COUNT(*) FROM pipeline_check_runs WHERE pipeline_id = '$pipelineId'") { it.getInt(1) }
            .single() shouldBe 0
    }

    @Test
    fun `V23 puts permission on the membership and visibility in the grant table - V29 makes it ONE role`() {
        // The column inventory, read from the SHIPPED database: V23's three flags were folded
        // back into one `role` by V29 (177, D1), and the datasource binding split into
        // ownership + grants.
        columnsOf("workspace_members") shouldContainExactly
            listOf("joined_at", "role", "user_id", "workspace_id")

        columnsOf("datasource_workspaces") shouldContainExactly
            listOf("datasource_name", "granted_at", "granted_by", "workspace_id")

        columnsOf("datasources").contains("workspace_id") shouldBe false
        columnsOf("datasources").contains("owner_workspace_id") shouldBe true

        columnsOf("workspaces").contains("deactivated_at") shouldBe true
        columnsOf("workspaces").contains("deactivated_by") shouldBe true
    }

    @Test
    fun `V23's two indexes exist - the last-admin count and the selectable-workspace lookup`() {
        // Named, because both back a rule rather than a query someone happened to write: the
        // partial admin index is what makes the last-admin count cheap, and the active-workspace
        // index is what every selection reads.
        query(
            "SELECT indexname FROM pg_indexes WHERE schemaname = 'public'" +
                " AND indexname IN ('idx_workspace_members_admins', 'idx_workspaces_active'," +
                " 'idx_datasource_workspaces_workspace') ORDER BY 1",
        ) { it.getString(1) } shouldContainExactly
            listOf("idx_datasource_workspaces_workspace", "idx_workspace_members_admins", "idx_workspaces_active")
    }

    @Test
    fun `V46 indexes the dashboard pins path - the expression the containment probe reads (#331)`() {
        // The GIN index must be on the EXACT expression `livePinsOf` probes (`body_json ->
        // 'visualizations'`); an index on `body_json` alone would not serve it. Named, because it
        // backs the pin guards' and `visualizations_get`'s per-probe read rather than a query that
        // happens to exist.
        val expected =
            "CREATE INDEX idx_dashboard_versions_pins ON public.dashboard_versions" +
                " USING gin (((body_json -> 'visualizations'::text)))"
        query(
            "SELECT indexdef FROM pg_indexes WHERE schemaname = 'public' AND indexname = 'idx_dashboard_versions_pins'",
        ) { it.getString(1) } shouldContainExactly listOf(expected)
    }

    /** Every column of [table] in the shipped database, name order. */
    private fun columnsOf(table: String): List<String> =
        query(
            "SELECT column_name FROM information_schema.columns" +
                " WHERE table_schema = 'public' AND table_name = '$table' ORDER BY 1",
        ) { it.getString(1) }

    @Test
    fun `V24 creates the invitation table keyed by workspace and normalized email`() {
        // The column inventory, read from the SHIPPED database (113, auth.md §4.6): an
        // invitation is a membership waiting for its user — the member's ONE role (V29), the
        // inviter, and the email in the one canonical form, keyed so one email holds one
        // invitation per workspace and a re-invite REPLACES the role (the latest admin decision wins).
        columnsOf("workspace_invitations") shouldContainExactly
            listOf("email", "invited_at", "invited_by", "role", "workspace_id")

        // The database keeps the two invariants: the role is one of the four (the membership's
        // own CHECK, mirrored), and no row stores a mixed-case email.
        query(
            "SELECT conname FROM pg_constraint WHERE connamespace = 'public'::regnamespace" +
                " AND conrelid = 'workspace_invitations'::regclass AND contype = 'c' ORDER BY 1",
        ) { it.getString(1) } shouldContainExactly
            listOf("chk_workspace_invitation_email_lower", "chk_workspace_invitation_role")

        // The materialise lookup walks by email; the listing walks the PK prefix.
        query(
            "SELECT indexname FROM pg_indexes WHERE schemaname = 'public'" +
                " AND tablename = 'workspace_invitations' ORDER BY 1",
        ) { it.getString(1) } shouldContainExactly
            listOf("idx_workspace_invitations_email", "workspace_invitations_pkey")
    }

    @Test
    fun `V25 creates the learned facts table with its closed kind list, checked and cascading`() {
        // 118 (learned-semantic-layer §3): the column inventory, read from the SHIPPED database.
        columnsOf("learned_facts") shouldContainExactly
            listOf(
                "datasource_name",
                "evidence_sql",
                "evidence_summary",
                "fact",
                "id",
                "kind",
                "recorded_at",
                "recorded_by",
                "recorded_in",
                "recorded_via",
                "refs_json",
                "retired_at",
                "retired_reason",
                "schema_fingerprint",
                "scope",
                "source_pipeline_id",
                "source_version",
                "supersedes",
                "trust",
                "verified_at",
                "verified_by",
                "workspace_id",
            )

        // The kind CHECK is the §4 list — proven by its definition text, because enums.md §19
        // and the Kotlin enum are drift-tested against this exact list.
        query(
            "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = 'chk_learned_facts_kind'",
        ) { it.getString(1) }.single() shouldContain
            "'unit'::text, 'time_zone'::text, 'sampling'::text, 'grain'::text, 'window'::text, 'enum_meaning'::text, " +
            "'join'::text, 'caveat'::text, 'format'::text, 'definition'::text, 'exclusion'::text, 'preference'::text"

        // D-S11: a datasource delete cascades its facts; a purged source pipeline only detaches.
        query(
            "SELECT confdeltype FROM pg_constraint WHERE conrelid = 'learned_facts'::regclass AND contype = 'f'" +
                " AND confrelid IN ('datasources'::regclass, 'pipelines'::regclass) ORDER BY confrelid::regclass::text",
        ) { it.getString(1) } shouldContainExactly listOf("c", "n")
    }

    /**
     * 136 §B (V26) — the ref floor is scope-aware in the database too: the re-created
     * `chk_learned_facts_refs` keeps the array half and applies `≥ 1` to a DATASOURCE fact
     * only, so a WORKSPACE rule that spans datasources may store `[]`. Proven by its
     * definition text, the V25 way — the recorder's own suite proves the INSERT binds.
     */
    @Test
    fun `V26 lets a WORKSPACE rule carry no refs while a DATASOURCE fact still needs one`() {
        val definition =
            query(
                "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = 'chk_learned_facts_refs'",
            ) { it.getString(1) }.single()

        definition shouldContain "jsonb_typeof(refs_json) = 'array'::text"
        definition shouldContain "scope = 'WORKSPACE'::text"
        definition shouldContain "jsonb_array_length(refs_json) >= 1"
    }

    /**
     * 7e (V36, transform-nodes design §2.3/§8.2) — the citation table, read from the SHIPPED
     * database: the three key columns and nothing else (no hash, no stored mark — `needs_review`
     * is computed on read), a purged or deleted version takes its citations with it (CASCADE on
     * the composite key), and a cited fact can never be deleted out from under a citation (no
     * action on the fact key — facts are retired, never deleted, D-S11). Proven by the FKs' own
     * definitions and delete actions, the V25 way; the behaviour is the templates module's suite.
     */
    @Test
    fun `V36 creates the citation table cascading from the version and never from the fact`() {
        columnsOf("template_implements") shouldContainExactly listOf("fact_id", "template_id", "version")

        query(
            "SELECT conname || '|' || confdeltype::text || '|' || pg_get_constraintdef(oid) FROM pg_constraint" +
                " WHERE conrelid = 'template_implements'::regclass AND contype = 'f' ORDER BY conname",
        ) { it.getString(1) } shouldContainExactly
            listOf(
                "fk_template_implements_fact|a|FOREIGN KEY (fact_id) REFERENCES learned_facts(id)",
                "fk_template_implements_version|c|FOREIGN KEY (template_id, version) " +
                    "REFERENCES template_versions(template_id, version) ON DELETE CASCADE",
            )

        query(
            "SELECT pg_get_indexdef(indexrelid) FROM pg_index" +
                " WHERE indexrelid IN ('idx_template_implements_fact'::regclass, 'idx_learned_facts_supersedes'::regclass)" +
                " ORDER BY indexrelid::regclass::text",
        ) { it.getString(1) } shouldContainExactly
            listOf(
                "CREATE INDEX idx_learned_facts_supersedes ON public.learned_facts USING btree (supersedes) " +
                    "WHERE (supersedes IS NOT NULL)",
                "CREATE INDEX idx_template_implements_fact ON public.template_implements USING btree (fact_id)",
            )
    }

    /**
     * #194 (V39) — the parameter engine's two tables, read from the SHIPPED database: the status and
     * stamp CHECKs the lifecycle relies on and the one-draft partial index (versioning §3.3). The
     * lifecycle itself is `modules/parameters`' own container suite; this pins that production Flyway
     * builds the schema that suite runs on.
     */
    @Test
    fun `V39 creates the parameter sets' tables with the lifecycle's checks and the one-draft index`() {
        query(
            "SELECT conname FROM pg_constraint WHERE conrelid = 'parameter_set_versions'::regclass AND contype = 'c' ORDER BY conname",
        ) { it.getString(1) } shouldContainExactly
            listOf(
                "chk_parameter_set_versions_body",
                "chk_parameter_set_versions_discard_stamps",
                "chk_parameter_set_versions_release_stamps",
                "chk_parameter_set_versions_status",
                "chk_parameter_set_versions_version",
                "chk_parameter_set_versions_via",
            )
        query(
            "SELECT pg_get_indexdef(indexrelid) FROM pg_index WHERE indexrelid = 'uq_parameter_set_versions_one_draft'::regclass",
        ) { it.getString(1) } shouldContainExactly
            listOf(
                "CREATE UNIQUE INDEX uq_parameter_set_versions_one_draft ON public.parameter_set_versions USING btree (parameter_set_id) " +
                    "WHERE (status = 'DRAFT'::text)",
            )
        columnsOf("parameter_sets") shouldContainExactlyInAnyOrder
            listOf("id", "workspace_id", "name", "display_name", "description", "current_version", "created_at", "updated_at", "created_by")
    }

    /**
     * #10 L1a (V42) — the two artifact families, read from the SHIPPED database: V39's lifecycle CHECKs and
     * one-draft partial index, twice, with the names changed (the dashboard implementation spec §2.1). The
     * lifecycle itself is `modules/visualization`'s own container suite; this pins that production Flyway
     * builds the schema that suite runs on.
     */
    @Test
    fun `V42 creates the visualization and dashboard tables with the lifecycle's checks and the one-draft indexes`() {
        listOf("visualization", "dashboard").forEach { family ->
            query(
                "SELECT conname FROM pg_constraint WHERE conrelid = '${family}_versions'::regclass AND contype = 'c' ORDER BY conname",
            ) { it.getString(1) } shouldContainExactly
                listOf("body", "discard_stamps", "release_stamps", "status", "version", "via").map { "chk_${family}_versions_$it" }
            query(
                "SELECT pg_get_indexdef(indexrelid) FROM pg_index WHERE indexrelid = 'uq_${family}_versions_one_draft'::regclass",
            ) { it.getString(1) } shouldContainExactly
                listOf(
                    "CREATE UNIQUE INDEX uq_${family}_versions_one_draft ON public.${family}_versions USING btree (${family}_id) " +
                        "WHERE (status = 'DRAFT'::text)",
                )
            columnsOf("${family}s") shouldContainExactlyInAnyOrder
                listOf(
                    "id",
                    "workspace_id",
                    "name",
                    "display_name",
                    "description",
                    "current_version",
                    "created_at",
                    "updated_at",
                    "created_by",
                )
            query(
                "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = 'chk_${family}_versions_body'",
            ) { it.getString(1) } shouldContainExactly
                listOf("CHECK (((jsonb_typeof(body_json) = 'object'::text) AND (NOT (body_json ? 'name'::text))))")
        }
    }

    /**
     * #10 L2 (V43) — a dashboard's refreshes, read from the SHIPPED database (metadata-db §4.34–§4.35): the
     * column inventory (one execution link per source, the client-minted refresh id as the PK), the CHECKs that make
     * the row honest (a person XOR a key; RUNNING iff unfinished; the 64 KiB selections cap on the STORED size), and
     * the cascades (a purged dashboard drops its refreshes, a purged refresh its links — never the execution).
     * The BEHAVIOUR (an insert refused, a cascade taken) is `DashboardRefreshRepositoryIntegrationTest`'s.
     */
    @Test
    fun `V43 creates the refresh tables with the principal, status and stamp checks and the cascading links`() {
        columnsOf("dashboard_refreshes") shouldContainExactlyInAnyOrder
            listOf(
                "id",
                "dashboard_id",
                "dashboard_version",
                "workspace_id",
                "instance_id",
                "principal_user_id",
                "principal_key_id",
                "scope",
                "targets_json",
                "parameter_revision",
                "selections_json",
                "status",
                "started_at",
                "finished_at",
                "summary_json",
            )
        columnsOf("dashboard_refresh_executions") shouldContainExactlyInAnyOrder
            listOf("refresh_id", "source_name", "execution_id", "shared")
        query(
            "SELECT conname || '|' || pg_get_constraintdef(oid) FROM pg_constraint" +
                " WHERE conrelid = 'dashboard_refreshes'::regclass AND contype = 'c' ORDER BY conname",
        ) { it.getString(1) } shouldContainExactly
            listOf(
                "chk_dashboard_refreshes_finished|CHECK ((((status = 'RUNNING'::text) AND (finished_at IS NULL)) OR " +
                    "((status <> 'RUNNING'::text) AND (finished_at IS NOT NULL))))",
                "chk_dashboard_refreshes_principal|CHECK ((((principal_user_id IS NOT NULL) AND (principal_key_id IS NULL)) OR " +
                    "((principal_user_id IS NULL) AND (principal_key_id IS NOT NULL))))",
                "chk_dashboard_refreshes_scope|CHECK ((scope = ANY (ARRAY['ALL'::text, 'TARGETS'::text])))",
                "chk_dashboard_refreshes_selections_size|CHECK ((pg_column_size(selections_json) <= 65536))",
                "chk_dashboard_refreshes_status|CHECK ((status = ANY (ARRAY['RUNNING'::text, 'COMPLETED'::text, " +
                    "'PARTIAL'::text, 'FAILED'::text, 'ABORTED'::text, 'TIMED_OUT'::text])))",
            )
        // The two cascades and the one deliberate non-cascade: the link references the EXECUTION without ON DELETE.
        query(
            "SELECT conrelid::regclass::text || '->' || confrelid::regclass::text || ' ' || confdeltype::text FROM pg_constraint" +
                " WHERE contype = 'f' AND conrelid IN ('dashboard_refreshes'::regclass, 'dashboard_refresh_executions'::regclass)" +
                " ORDER BY 1",
        ) { it.getString(1) } shouldContainExactlyInAnyOrder
            listOf(
                "dashboard_refreshes->dashboards c",
                "dashboard_refreshes->workspaces a",
                "dashboard_refreshes->users a",
                "dashboard_refreshes->api_keys a",
                "dashboard_refresh_executions->dashboard_refreshes c",
                "dashboard_refresh_executions->pipeline_executions a",
            )
    }

    /**
     * #376 (V48) — the evaluation history. **The column SETS equal the spec's §2.1/§2.2 lists exactly** (equality, never
     * containment): a column that could carry a value, a bind, a selection, a result row, a driver message or SQL text
     * cannot exist unnoticed (the brief's Security item 1). Then every CHECK's text, both cascades and the absent FKs (no
     * version FK, no key FK), the indexes, and the CHECKs proven by INSERT — the planted oversize `outcomes_json` is
     * refused by the DATABASE, the V17 rule (a constraint that parses but does not bind is invisible to a text assertion).
     */
    @Test
    @Suppress("LongMethod") // the inventory IS the assertion (the V43 case's shape); splitting it hides what is asserted
    fun `V48 creates the evaluation history - exactly the spec's columns, the checks, the cascades, and an oversize row refused`() {
        columnsOf("parameter_evaluations") shouldContainExactlyInAnyOrder
            listOf(
                "id",
                "workspace_id",
                "parameter_set_id",
                "parameter_set_version",
                "caller",
                "principal_user_id",
                "principal_key_id",
                "correlation_id",
                "status",
                "outcome_code",
                "valid",
                "outcomes_json",
                "started_at",
                "finished_at",
            )
        columnsOf("parameter_evaluation_queries") shouldContainExactlyInAnyOrder
            listOf(
                "id",
                "evaluation_id",
                "parameter",
                "datasource",
                "template_id",
                "template_version",
                "queued_at",
                "started_at",
                "ended_at",
                "outcome",
                "refusal_code",
                "error_code",
                "row_count",
            )
        query(
            "SELECT conname || '|' || pg_get_constraintdef(oid) FROM pg_constraint" +
                " WHERE conrelid IN ('parameter_evaluations'::regclass, 'parameter_evaluation_queries'::regclass) AND contype = 'c'" +
                " ORDER BY conname COLLATE \"C\"",
        ) { it.getString(1) } shouldContainExactly
            listOf(
                "chk_parameter_evaluation_queries_codes|CHECK ((((refusal_code IS NULL) OR (outcome = 'REFUSED'::text)) AND " +
                    "((error_code IS NULL) OR (outcome = 'FAILED'::text)) AND ((row_count IS NULL) OR " +
                    "((outcome = 'EXECUTED'::text) AND (row_count >= 0)))))",
                "chk_parameter_evaluation_queries_outcome|CHECK ((outcome = ANY (ARRAY['EXECUTED'::text, 'REFUSED'::text, " +
                    "'FAILED'::text, 'TIMEOUT'::text, 'ABORTED'::text])))",
                "chk_parameter_evaluations_caller|CHECK ((caller = ANY (ARRAY['PAGE'::text, 'DASHBOARD'::text, 'PIPELINE'::text, " +
                    "'REST'::text, 'MCP'::text])))",
                "chk_parameter_evaluations_finished|CHECK ((((status = 'RUNNING'::text) AND (finished_at IS NULL)) OR " +
                    "((status <> 'RUNNING'::text) AND (finished_at IS NOT NULL))))",
                "chk_parameter_evaluations_outcomes_size|CHECK ((pg_column_size(outcomes_json) <= 8192))",
                "chk_parameter_evaluations_principal|CHECK ((((principal_user_id IS NOT NULL) AND (principal_key_id IS NULL)) OR " +
                    "((principal_user_id IS NULL) AND (principal_key_id IS NOT NULL))))",
                "chk_parameter_evaluations_status|CHECK ((status = ANY (ARRAY['RUNNING'::text, 'COMPLETED'::text, 'ABORTED'::text, " +
                    "'TIMEOUT'::text, 'FAILED'::text, 'INCOMPLETE'::text])))",
                "chk_parameter_evaluations_valid|CHECK (((status = 'COMPLETED'::text) = (valid IS NOT NULL)))",
                "chk_parameter_evaluations_version|CHECK ((parameter_set_version >= 1))",
            )
        query(
            "SELECT conrelid::regclass::text || '->' || confrelid::regclass::text || ' ' || confdeltype::text FROM pg_constraint" +
                " WHERE contype = 'f' AND conrelid IN ('parameter_evaluations'::regclass, 'parameter_evaluation_queries'::regclass)" +
                " ORDER BY 1",
        ) { it.getString(1) } shouldContainExactlyInAnyOrder
            listOf(
                "parameter_evaluations->workspaces a",
                "parameter_evaluations->parameter_sets c",
                "parameter_evaluations->users a",
                "parameter_evaluation_queries->parameter_evaluations c",
            )
        query(
            "SELECT pg_get_indexdef(indexrelid) FROM pg_index" +
                " WHERE indrelid IN ('parameter_evaluations'::regclass, 'parameter_evaluation_queries'::regclass) AND NOT indisprimary" +
                " ORDER BY 1",
        ) { it.getString(1) } shouldContainExactlyInAnyOrder
            listOf(
                "CREATE INDEX idx_parameter_evaluations_set_started ON public.parameter_evaluations USING btree " +
                    "(workspace_id, parameter_set_id, started_at DESC)",
                "CREATE INDEX idx_parameter_evaluations_running ON public.parameter_evaluations USING btree (started_at) " +
                    "WHERE (status = 'RUNNING'::text)",
                "CREATE INDEX idx_parameter_evaluations_finished ON public.parameter_evaluations USING btree (started_at) " +
                    "WHERE (finished_at IS NOT NULL)",
                "CREATE INDEX idx_parameter_evaluation_queries_evaluation ON public.parameter_evaluation_queries " +
                    "USING btree (evaluation_id)",
            )

        val userId = UUID.randomUUID()
        val setId = UUID.randomUUID()
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    SharedE2e.withHumanDirectory(
                        "INSERT INTO users (id, email, display_name, provider, provider_subject) " +
                            "VALUES ('$userId', 'v48-$userId@datapipelines.test', 'V48', 'local', 'v48-$userId')",
                    ),
                )
                statement.execute(
                    "INSERT INTO parameter_sets (id, workspace_id, name, display_name, created_by) " +
                        "VALUES ('$setId', '$DEFAULT_WORKSPACE_UUID', 'v48/sets/s${userId.toString().take(8)}', 'V48', '$userId')",
                )

                fun evaluation(
                    outcomes: String,
                    principal: String = "'$userId', NULL",
                ) = "INSERT INTO parameter_evaluations (id, workspace_id, parameter_set_id, parameter_set_version, caller, " +
                    "principal_user_id, principal_key_id, status, valid, outcomes_json, finished_at) VALUES ('${UUID.randomUUID()}', " +
                    "'$DEFAULT_WORKSPACE_UUID', '$setId', 1, 'REST', $principal, 'COMPLETED', TRUE, $outcomes, NOW())"
                // Positive control: a bounded record lands.
                statement.execute(evaluation("'[{\"name\": \"a\", \"outcome\": \"resolved\"}]'::jsonb"))
                val oversize =
                    shouldThrow<SQLException> {
                        // 2,000 md5 strings: ~70 KB of JSONB, far past the cap whether or not it would compress.
                        statement.execute(evaluation("(SELECT jsonb_agg(md5(i::text)) FROM generate_series(1, 2000) i)"))
                    }
                oversize.message.orEmpty() shouldContain "chk_parameter_evaluations_outcomes_size"
                shouldThrow<SQLException> { statement.execute(evaluation("NULL", principal = "'$userId', 'dpk_both'")) }
                    .message
                    .orEmpty() shouldContain "chk_parameter_evaluations_principal"
                // A purged SET takes its history (the cascade).
                statement.execute("DELETE FROM parameter_sets WHERE id = '$setId'")
                statement.execute("DELETE FROM users WHERE id = '$userId'")
                statement.execute("DELETE FROM auth_identities WHERE side = 'system' AND local_account_id = '$userId'")
            }
        }
        query("SELECT COUNT(*) FROM parameter_evaluations WHERE parameter_set_id = '$setId'") { it.getInt(1) }.single() shouldBe 0
    }

    /**
     * #10 L1a (V42) — the test-evidence tables L4 writes (spec §2.1, §11.2, §17): a run hangs off ONE
     * version (purging a draft takes its evidence), one run per session, the closed status list; a
     * screenshot is PNG or WebP and at most 4 MiB — the cap is the schema's, not only the route's.
     */
    @Test
    fun `V42 creates the test-evidence tables - a run per version and session, a capped screenshot per run`() {
        query(
            "SELECT conname || '|' || pg_get_constraintdef(oid) FROM pg_constraint" +
                " WHERE conname IN ('fk_visualization_test_runs_version', 'uq_visualization_test_runs_session'," +
                " 'chk_visualization_test_runs_status', 'chk_visualization_test_screenshots_media_type'," +
                " 'chk_visualization_test_screenshots_size') ORDER BY conname",
        ) { it.getString(1) } shouldContainExactly
            listOf(
                "chk_visualization_test_runs_status|CHECK ((status = ANY (ARRAY['RUNNING'::text, 'GREEN'::text, 'RED'::text, " +
                    "'INCOMPLETE'::text, 'EXPIRED'::text])))",
                "chk_visualization_test_screenshots_media_type|CHECK ((media_type = ANY (ARRAY['image/png'::text, 'image/webp'::text])))",
                "chk_visualization_test_screenshots_size|CHECK (((octet_length(bytes) >= 1) AND (octet_length(bytes) <= 4194304)))",
                "fk_visualization_test_runs_version|FOREIGN KEY (visualization_id, version) " +
                    "REFERENCES visualization_versions(visualization_id, version) ON DELETE CASCADE",
                "uq_visualization_test_runs_session|UNIQUE (visualization_id, version, session_id)",
            )
        columnsOf("visualization_test_runs") shouldContainExactlyInAnyOrder
            listOf(
                "id",
                "visualization_id",
                "version",
                "body_hash",
                "session_id",
                "preview_token_hash",
                "expires_at",
                "started_by",
                "started_at",
                "completed_at",
                "status",
                "cases_json",
                "environment_json",
                "mechanical_json",
                // #10 L4a (V44) — the upload capability: hash-only at rest, deadline ≤ the session's, consumed once.
                "upload_token_hash",
                "upload_expires_at",
                "upload_consumed_at",
            )
        columnsOf("visualization_test_screenshots") shouldContainExactlyInAnyOrder
            listOf("run_id", "media_type", "bytes", "sha256", "width", "height", "depicted_case", "uploaded_by", "uploaded_at")
    }

    /**
     * #10 L4a (V44) — the upload capability's durable columns (metadata-db §4.32): hash-only at rest, the
     * three columns are one capability (nothing without the hash, nothing beside a minted one), and the
     * consumption stamp only before the deadline. A constraint that parses but does not bind is invisible —
     * each rule is refused by an INSERT that tries to violate it (the V17 rule).
     */
    @Test
    fun `V44 adds the upload capability columns with the all-or-nothing and consumed-before-deadline checks`() {
        query(
            "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = 'chk_visualization_test_runs_upload'",
        ) { it.getString(1) }.single().let { def ->
            org.junit.jupiter.api.Assertions
                .assertTrue("upload_token_hash IS NULL" in def, def)
            org.junit.jupiter.api.Assertions
                .assertTrue("upload_consumed_at < upload_expires_at" in def, def)
        }
        val probe = visualizationTestRunRow()

        fun update(set: String): Int =
            dataSource.connection.use { c ->
                c.createStatement().use { s -> s.executeUpdate("UPDATE visualization_test_runs SET $set WHERE id = '$probe'") }
            }
        // A capability: hash + deadline, unconsumed — fine. Consumed before the deadline — fine.
        org.junit.jupiter.api.Assertions.assertEquals(
            1,
            update("upload_token_hash = '${"a".repeat(64)}', upload_expires_at = '2036-01-01T00:00:00Z'"),
        )
        org.junit.jupiter.api.Assertions.assertEquals(
            1,
            update(
                "upload_token_hash = '${"a".repeat(
                    64,
                )}', upload_expires_at = '2036-01-01T00:00:00Z', upload_consumed_at = '2035-06-01T00:00:00Z'",
            ),
        )

        // A hash without a deadline, a deadline without a hash, a consumption without a capability:
        // each is the CHECK refusing the UPDATE. Every probe sets all three columns, so the refused
        // state is self-contained, never a residue of the case before it. Each refusal names its probe.
        fun refused(probe: String) =
            org.junit.jupiter.api.Assertions.assertThrows(
                java.sql.SQLException::class.java,
                { update(probe) },
                "the CHECK did not refuse: $probe (live constraint: ${liveUploadConstraint()})",
            )

        refused("upload_token_hash = NULL, upload_expires_at = '2036-01-01T00:00:00Z', upload_consumed_at = NULL")
        refused("upload_token_hash = '${"a".repeat(64)}', upload_expires_at = NULL, upload_consumed_at = NULL")
        refused("upload_token_hash = NULL, upload_expires_at = NULL, upload_consumed_at = '2035-06-01T00:00:00Z'")
        // Consumed at the deadline is refused — the capability never outlives the session.
        refused(
            "upload_token_hash = '${"a".repeat(
                64,
            )}', upload_expires_at = '2036-01-01T00:00:00Z', upload_consumed_at = '2036-01-01T00:00:00Z'",
        )
    }

    /** The upload CHECK as the SHIPPED database carries it — the probes' refusal message names it. */
    private fun liveUploadConstraint(): String =
        query(
            "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = 'chk_visualization_test_runs_upload'",
        ) { it.getString(1) }
            .singleOrNull() ?: "constraint absent"

    /** One RUNNING run row to hang capability columns off — the ids the FKs demand, seeded once. */
    private fun visualizationTestRunRow(): UUID {
        val ws = UUID.fromString("defa0000-0000-0000-0000-00000000f100")
        val user = UUID.fromString("defa0000-0000-0000-0000-00000000f101")
        val run = UUID.randomUUID()
        dataSource.connection.use { c ->
            c.createStatement().use { s ->
                s.execute(
                    "INSERT INTO workspaces (id, name, display_name, is_personal, created_by)" +
                        " VALUES ('$ws', 'flyway44', 'Flyway44', FALSE, NULL) ON CONFLICT (id) DO NOTHING",
                )
                s.execute(
                    SharedE2e.withHumanDirectory(
                        "INSERT INTO users (id, email, display_name, provider, provider_subject, kind) VALUES " +
                            "('$user', 'flyway44@migration.test', 'Flyway44', 'local', 'flyway44@migration.test', 'human')" +
                            " ON CONFLICT (id) DO NOTHING",
                    ),
                )
                val viz = UUID.randomUUID()
                s.execute(
                    "INSERT INTO visualizations (id, workspace_id, name, display_name, current_version, created_by) VALUES " +
                        "('$viz', '$ws', 'finance/flyway44/viz', 'Viz', 1, '$user')",
                )
                s.execute(
                    "INSERT INTO visualization_versions (visualization_id, version, body_json, status, body_hash, " +
                        "created_by, updated_by, created_via, updated_via) VALUES " +
                        "('$viz', 1, '{}', 'DRAFT', '${"a".repeat(64)}', '$user', '$user', 'mcp', 'mcp')",
                )
                s.execute(
                    "INSERT INTO visualization_test_runs (id, visualization_id, version, body_hash, session_id, " +
                        "expires_at, started_by) VALUES " +
                        "('$run', '$viz', 1, '${"a".repeat(64)}', '${UUID.randomUUID()}', NOW() + INTERVAL '1 hour', '$user')",
                )
            }
        }
        return run
    }

    @Test
    fun `V49 adds non-null notification arrays with defaults and the five-event constraint`() {
        query(
            "SELECT column_name || '|' || udt_name || '|' || is_nullable || '|' || column_default " +
                "FROM information_schema.columns WHERE table_schema = 'public' AND table_name = 'schedules' " +
                "AND column_name IN ('notification_recipients', 'notification_events') ORDER BY column_name",
        ) { it.getString(1) } shouldContainExactly
            listOf(
                "notification_events|_text|NO|'{failure,unknown,blocked}'::text[]",
                "notification_recipients|_text|NO|'{}'::text[]",
            )
        query(
            "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = 'chk_schedules_notification_events'",
        ) { it.getString(1) } shouldContainExactly
            listOf(
                "CHECK ((notification_events <@ ARRAY['start'::text, 'success'::text, 'failure'::text, 'unknown'::text, 'blocked'::text]))",
            )
    }

    /**
     * #442b (V51) — the notification outbox, read from the SHIPPED database: the trail's kind list gains the four
     * notification kinds, an event's outcome is bound to its checkbox, a delivery is due exactly while pending, and
     * the two identities (a run reaches each outcome once; a recipient once per event) are named UNIQUEs. Behaviour —
     * enqueue in the transition's transaction, a replay writing nothing — is the scheduler module's own suite
     * (`ScheduleNotificationOutboxIntegrationTest`); this pins that production Flyway builds what it runs on.
     */
    @Test
    fun `V51 creates the notification outbox and widens the trail kinds`() {
        query(
            "SELECT data_type || '|' || is_nullable FROM information_schema.columns " +
                "WHERE table_name = 'schedule_runs' AND column_name = 'target_ref'",
        ) { it.getString(1) } shouldContainExactly
            listOf("text|YES")
        query(
            "SELECT conname || '|' || pg_get_constraintdef(oid) FROM pg_constraint WHERE conname IN " +
                "('chk_schedule_run_events_kind', 'chk_schedule_notification_events_outcome', " +
                "'chk_schedule_notification_deliveries_due', 'uq_schedule_notification_events_run_outcome', " +
                "'uq_schedule_notification_deliveries_event_recipient') ORDER BY conname COLLATE \"C\"",
        ) { it.getString(1) } shouldContainExactly
            listOf(
                "chk_schedule_notification_deliveries_due|CHECK (((state = 'pending'::text) = (next_attempt_at IS NOT NULL)))",
                "chk_schedule_notification_events_outcome|CHECK ((((event = 'start'::text) AND (outcome = 'started'::text)) OR " +
                    "((event = 'success'::text) AND (outcome = 'completed'::text)) OR ((event = 'failure'::text) AND " +
                    "(outcome = ANY (ARRAY['failed'::text, 'could_not_start'::text, 'cancelled'::text, 'aborted'::text]))) OR " +
                    "((event = 'unknown'::text) AND (outcome = ANY (ARRAY['unknown'::text, 'unknown_update'::text]))) OR " +
                    "((event = 'blocked'::text) AND (outcome = 'blocked'::text))))",
                "chk_schedule_run_events_kind|CHECK ((kind = ANY (ARRAY['recorded'::text, 'capacity_retry'::text, 'claimed'::text, " +
                    "'execution_started'::text, 'not_started'::text, 'skipped'::text, 'finished'::text, 'unknown'::text, " +
                    "'updated_after_unknown'::text, 'unblocked'::text, 'notification_enqueued'::text, 'notification_sent'::text, " +
                    "'notification_failed'::text, 'notification_uncertain'::text])))",
                "uq_schedule_notification_deliveries_event_recipient|UNIQUE (event_id, recipient)",
                "uq_schedule_notification_events_run_outcome|UNIQUE (run_id, outcome)",
            )
        columnsOf("schedule_notification_deliveries") shouldContainExactlyInAnyOrder
            listOf(
                "attempts",
                "created_at",
                "event_id",
                "id",
                "last_error_code",
                "message_id",
                "next_attempt_at",
                "recipient",
                "resend_count",
                "sending_since",
                "sent_at",
                "state",
                "updated_at",
            )
        columnsOf("schedule_notification_events") shouldContainExactlyInAnyOrder
            listOf("created_at", "event", "id", "occurred_at", "outcome", "reason", "run_id", "run_state", "schedule_id", "sequence")
    }

    /**
     * #778 (V52) — the lake reference index, read from the SHIPPED database: the scan's closed lists, the reference's
     * resolved-identity pairing, the cascade from the scan row (a re-scan replaces a version's rows) and the by-table
     * lookup. Behaviour is `LakeReferenceIndexRepositoryTest`'s; this pins that production Flyway builds what it runs on.
     */
    @Test
    fun `V52 creates the lake reference index with its closed lists, the cascade and the by-table lookup`() {
        query(
            "SELECT conname || '|' || pg_get_constraintdef(oid) FROM pg_constraint WHERE conname IN " +
                "('chk_lake_reference_scans_family', 'chk_lake_reference_scans_status', 'chk_lake_table_references_site', " +
                "'fk_lake_table_references_scan') ORDER BY conname COLLATE \"C\"",
        ) { it.getString(1) } shouldContainExactly
            listOf(
                "chk_lake_reference_scans_family|CHECK ((family = ANY (ARRAY['pipeline'::text, 'parameter_set'::text])))",
                "chk_lake_reference_scans_status|CHECK ((status = ANY (ARRAY['exact'::text, 'partial'::text, 'unscannable'::text])))",
                "chk_lake_table_references_site|CHECK (((node_id IS NULL) <> (selector IS NULL)))",
                "fk_lake_table_references_scan|FOREIGN KEY (workspace_id, family, entity_id, version) REFERENCES " +
                    "lake_reference_scans(workspace_id, family, entity_id, version) ON DELETE CASCADE",
            )
        query(
            "SELECT indexdef FROM pg_indexes WHERE schemaname = 'public' AND indexname = 'idx_lake_table_references_table'",
        ) { it.getString(1) } shouldContainExactly
            listOf(
                "CREATE INDEX idx_lake_table_references_table ON public.lake_table_references USING btree " +
                    "(datasource_name, namespace, table_name)",
            )
        columnsOf("lake_reference_scans") shouldContainExactlyInAnyOrder
            listOf("entity_id", "family", "name", "reasons_json", "scanned_at", "scanner_version", "status", "version", "workspace_id")
        columnsOf("lake_table_references") shouldContainExactlyInAnyOrder
            listOf(
                "datasource_name",
                "entity_id",
                "family",
                "namespace",
                "node_id",
                "ordinal",
                "resolved",
                "selector",
                "statement_index",
                "table_name",
                "template_id",
                "template_version",
                "time_travel",
                "version",
                "workspace_id",
                "written_catalog",
                "written_schema",
                "written_table",
            )
    }

    /**
     * #957 (V60) — the maintenance run row: the closed kind and state lists, ended iff not running, and the partial
     * unique index that makes "one running run per table" a database fact.
     */
    @Test
    fun `V60 creates lake maintenance runs with one running row per table`() {
        query(
            "SELECT conname || '|' || pg_get_constraintdef(oid) FROM pg_constraint WHERE conname IN " +
                "('chk_lake_maintenance_runs_kind', 'chk_lake_maintenance_runs_state', 'chk_lake_maintenance_runs_ended') " +
                "ORDER BY conname COLLATE \"C\"",
        ) { it.getString(1) } shouldContainExactly
            listOf(
                "chk_lake_maintenance_runs_ended|CHECK (((state = 'running'::text) = (ended_at IS NULL)))",
                "chk_lake_maintenance_runs_kind|CHECK ((kind = ANY (ARRAY['maintenance'::text, 'purge'::text])))",
                "chk_lake_maintenance_runs_state|CHECK ((state = ANY (ARRAY['running'::text, 'finished'::text, " +
                    "'failed'::text, 'abandoned'::text])))",
            )
        query(
            "SELECT indexdef FROM pg_indexes WHERE schemaname = 'public' AND indexname = 'uq_lake_maintenance_runs_running'",
        ) { it.getString(1) } shouldContainExactly
            listOf(
                "CREATE UNIQUE INDEX uq_lake_maintenance_runs_running ON public.lake_maintenance_runs USING btree " +
                    "(table_id) WHERE (state = 'running'::text)",
            )
        columnsOf("lake_maintenance_runs") shouldContainExactlyInAnyOrder
            listOf(
                "bytes_touched",
                "deadline_at",
                "deferred_deletions",
                "ended_at",
                "error_code",
                "error_message",
                "files_touched",
                "id",
                "kind",
                "parts_json",
                "scratch_reserved_bytes",
                "settlement_json",
                "started_at",
                "state",
                "table_id",
            )
    }

    /**
     * #964 (V64) — the latest storage breakdown: the six row names (the `StorageRow` wire values) and non-negative
     * figures as CHECKs, one row per table and row name, and every column. Behaviour is the lake module's
     * `StorageInventoryIntegrationTest`; this pins that production Flyway builds what it runs on.
     */
    @Test
    fun `V64 creates the lake storage inventory with its six row names`() {
        query(
            "SELECT conname || '|' || pg_get_constraintdef(oid) FROM pg_constraint WHERE conrelid = 'lake_storage_inventory'::regclass " +
                "ORDER BY conname COLLATE \"C\"",
        ) { it.getString(1) } shouldContainExactly
            listOf(
                "chk_lake_storage_inventory_figures|CHECK (((object_count >= 0) AND (bytes >= 0)))",
                "chk_lake_storage_inventory_row|CHECK ((row_name = ANY (ARRAY['dp_records'::text, 'table_metadata'::text, " +
                    "'current'::text, 'history'::text, 'keep_held'::text, 'not_referenced'::text])))",
                "lake_storage_inventory_pkey|PRIMARY KEY (table_id, row_name)",
                "lake_storage_inventory_table_id_fkey|FOREIGN KEY (table_id) REFERENCES lake_tables_managed(id) ON DELETE CASCADE",
            )
        columnsOf("lake_storage_inventory") shouldContainExactlyInAnyOrder
            listOf("bytes", "measured_at", "object_count", "row_name", "run_id", "table_id")
    }

    /**
     * #1037 (V65) — method identity for published routes and exact mutation grants, read from the SHIPPED
     * database: the closed method list on both tables, the bindings' shape rule (a GET row has no entity, a
     * mutation row must), the per-method path unique that replaced V11's path-only one, the widened binding
     * PK and the grant's entity pointer with its cascade. Behaviour is `PublishedMethodIdentityIntegrationTest`'s;
     * this pins that production Flyway builds what it runs on.
     */
    @Test
    fun `V65 gives published endpoints method identity and bindings exact mutation grants`() {
        query(
            "SELECT conname || '|' || pg_get_constraintdef(oid) FROM pg_constraint WHERE conrelid IN " +
                "('published_endpoints'::regclass, 'endpoint_key_bindings'::regclass) AND conname IN " +
                "('chk_published_endpoints_method', 'chk_endpoint_key_bindings_method', 'chk_endpoint_key_bindings_shape', " +
                "'pk_endpoint_key_bindings', 'uq_published_endpoints_path_method', 'endpoint_key_bindings_endpoint_id_fkey') " +
                "ORDER BY conname COLLATE \"C\"",
        ) { it.getString(1) } shouldContainExactly
            listOf(
                "chk_endpoint_key_bindings_method|CHECK ((method = ANY (ARRAY['GET'::text, 'POST'::text, 'PUT'::text, " +
                    "'DELETE'::text])))",
                "chk_endpoint_key_bindings_shape|CHECK ((((method = 'GET'::text) AND (endpoint_id IS NULL)) OR " +
                    "((method <> 'GET'::text) AND (endpoint_id IS NOT NULL))))",
                "chk_published_endpoints_method|CHECK ((method = ANY (ARRAY['GET'::text, 'POST'::text, 'PUT'::text, " +
                    "'DELETE'::text])))",
                "endpoint_key_bindings_endpoint_id_fkey|FOREIGN KEY (endpoint_id) REFERENCES published_endpoints(id) ON DELETE CASCADE",
                "pk_endpoint_key_bindings|PRIMARY KEY (path_prefix, api_key_id, method)",
                "uq_published_endpoints_path_method|UNIQUE (path_pattern, method)",
            )
        // The backfill IS the default: every pre-V65 row is GET, and DEFAULT 'GET' keeps the
        // application's GET-only writes (the ones that never name a method) on GET rows.
        query(
            "SELECT table_name || '|' || column_default FROM information_schema.columns" +
                " WHERE table_schema = 'public' AND column_name = 'method'" +
                " AND table_name IN ('published_endpoints', 'endpoint_key_bindings') ORDER BY 1",
        ) { it.getString(1) } shouldContainExactly
            listOf(
                "endpoint_key_bindings|'GET'::text",
                "published_endpoints|'GET'::text",
            )
        // V11's deployment-wide path unique is GONE — a URL is one meaning per METHOD now.
        query(
            "SELECT indexname FROM pg_indexes WHERE schemaname = 'public' AND indexname = 'published_endpoints_path_pattern_key'",
        ) { it.getString(1) } shouldBe emptyList()
    }

    /**
     * #1111 (V69) — the namespace-writes opt-in, read from the SHIPPED database: a NOT NULL boolean whose constant
     * `DEFAULT FALSE` is what every row written before V69 reads (PostgreSQL fills an added column's constant default
     * into existing rows), and the CHECK that admits `TRUE` on GET rows only — an exact route grant can never carry it.
     * Behaviour is `AuthoringNamespaceKeyIntegrationTest`'s; this pins that production Flyway builds what it runs on.
     */
    @Test
    fun `V69 adds the namespace-writes opt-in to bindings, false by default and refused on an exact grant`() {
        query(
            "SELECT data_type || '|' || is_nullable || '|' || column_default FROM information_schema.columns " +
                "WHERE table_schema = 'public' AND table_name = 'endpoint_key_bindings' AND column_name = 'allow_namespace_writes'",
        ) { it.getString(1) } shouldContainExactly listOf("boolean|NO|false")
        query(
            "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conrelid = 'endpoint_key_bindings'::regclass " +
                "AND conname = 'chk_endpoint_key_bindings_namespace_writes'",
        ) { it.getString(1) } shouldContainExactly
            listOf("CHECK (((NOT allow_namespace_writes) OR (method = 'GET'::text)))")
    }

    /**
     * #1035 (V66) — the commit boundary, read from the SHIPPED database: the four columns with their types, nullability
     * and defaults (the flags default FALSE so every pre-V66 row reads "nothing pending, result delivered"), the status
     * CHECK that admits `OUTCOME_UNKNOWN`, and the partial index the family settlement rides. Behaviour is
     * `PipelineCommitOutcomeIntegrationTest`'s; this pins that production Flyway builds what it runs on.
     */
    @Test
    fun `V66 adds the commit boundary columns the OUTCOME_UNKNOWN status and the settlement index`() {
        query(
            "SELECT column_name || '|' || data_type || '|' || is_nullable || '|' || COALESCE(column_default, '-') " +
                "FROM information_schema.columns WHERE table_schema = 'public' AND table_name = 'pipeline_executions' " +
                "AND column_name IN ('commit_attempted_at', 'commit_confirmed_at', 'settlement_pending', 'result_unavailable') " +
                "ORDER BY column_name COLLATE \"C\"",
        ) { it.getString(1) } shouldContainExactly
            listOf(
                "commit_attempted_at|timestamp with time zone|YES|-",
                "commit_confirmed_at|timestamp with time zone|YES|-",
                "result_unavailable|boolean|NO|false",
                "settlement_pending|boolean|NO|false",
            )
        query(
            "SELECT pg_get_constraintdef(oid) FROM pg_constraint " +
                "WHERE conrelid = 'pipeline_executions'::regclass AND conname = 'chk_status'",
        ) {
            it.getString(1)
        } shouldContainExactly
            listOf(
                "CHECK ((status = ANY (ARRAY['RUNNING'::text, 'SUCCESS'::text, 'FAILED'::text, 'ABORTED'::text, " +
                    "'OUTCOME_UNKNOWN'::text])))",
            )
        query(
            "SELECT indexdef FROM pg_indexes WHERE schemaname = 'public' AND indexname = 'idx_executions_settlement_pending'",
        ) {
            it.getString(1)
        } shouldContainExactly
            listOf(
                "CREATE INDEX idx_executions_settlement_pending ON public.pipeline_executions USING btree (root_execution_id) " +
                    "WHERE settlement_pending",
            )
    }

    /**
     * #1043 (V68) — runtime capture, read from the SHIPPED database: every foreign key with its delete rule (a window
     * and its private rows go with their workspace; values and summaries go with their reservation; a window has NO
     * key to the route, so a republished route matches no older window), the capture decision's both-or-neither CHECK,
     * and the partial indexes that make "one open window per route entity and method" a database fact. Behaviour is
     * `PublishedMutationCaptureIntegrationTest`'s; this pins that production Flyway builds what it runs on.
     */
    @Test
    fun `V68 creates the capture tables with their cascades, the decision pairing and the one-open-window index`() {
        query(
            "SELECT conrelid::regclass::text || '|' || pg_get_constraintdef(oid) FROM pg_constraint " +
                "WHERE contype = 'f' AND conrelid IN ('execution_capture_sessions'::regclass, " +
                "'execution_capture_values'::regclass, 'execution_capture_runs'::regclass, " +
                "'published_mutation_reservations'::regclass) " +
                "ORDER BY conrelid::regclass::text || '|' || pg_get_constraintdef(oid) COLLATE \"C\"",
        ) { it.getString(1) } shouldContainExactly
            listOf(
                "execution_capture_runs|FOREIGN KEY (execution_id) REFERENCES published_mutation_reservations(execution_id) " +
                    "ON DELETE CASCADE",
                "execution_capture_runs|FOREIGN KEY (session_id) REFERENCES execution_capture_sessions(id)",
                "execution_capture_runs|FOREIGN KEY (workspace_id) REFERENCES workspaces(id) ON DELETE CASCADE",
                "execution_capture_sessions|FOREIGN KEY (started_by) REFERENCES users(id)",
                "execution_capture_sessions|FOREIGN KEY (stopped_by) REFERENCES users(id)",
                "execution_capture_sessions|FOREIGN KEY (workspace_id) REFERENCES workspaces(id) ON DELETE CASCADE",
                "execution_capture_values|FOREIGN KEY (execution_id) REFERENCES published_mutation_reservations(execution_id) " +
                    "ON DELETE CASCADE",
                "execution_capture_values|FOREIGN KEY (workspace_id) REFERENCES workspaces(id) ON DELETE CASCADE",
                "published_mutation_reservations|FOREIGN KEY (api_key_id) REFERENCES api_keys(id) ON DELETE CASCADE",
                "published_mutation_reservations|FOREIGN KEY (capture_session_id) REFERENCES execution_capture_sessions(id)",
                "published_mutation_reservations|FOREIGN KEY (workspace_id) REFERENCES workspaces(id) ON DELETE CASCADE",
            )
        query(
            "SELECT pg_get_constraintdef(oid) FROM pg_constraint " +
                "WHERE conname = 'chk_published_mutation_reservations_capture'",
        ) { it.getString(1) } shouldContainExactly
            listOf("CHECK (((capture_session_id IS NULL) = (capture_expires_at IS NULL)))")
        query(
            "SELECT indexdef FROM pg_indexes WHERE schemaname = 'public' AND indexname IN " +
                "('uq_execution_capture_sessions_open', 'idx_published_mutation_reservations_capture') ORDER BY indexname COLLATE \"C\"",
        ) { it.getString(1) } shouldContainExactly
            listOf(
                "CREATE INDEX idx_published_mutation_reservations_capture ON public.published_mutation_reservations " +
                    "USING btree (capture_session_id) WHERE (capture_session_id IS NOT NULL)",
                "CREATE UNIQUE INDEX uq_execution_capture_sessions_open ON public.execution_capture_sessions " +
                    "USING btree (workspace_id, endpoint_id, method) WHERE (stopped_at IS NULL)",
            )
    }

    /**
     * #798 (V54) — managed lake table definitions, read from the SHIPPED database: the closed lists the
     * `lake.definitions` enums mirror (table status, apply state, version status, origin), the pointer/state pairing,
     * the one-DRAFT index and every column. Behaviour is `LakeDefinitionRepositoryIntegrationTest`'s; this pins
     * that production Flyway builds what it runs on.
     */
    @Test
    @Suppress("LongMethod") // the inventory IS the assertion
    fun `V54 creates the managed lake definitions with their closed lists, the one-draft index and lake_tables' origin`() {
        query(
            "SELECT conname || '|' || pg_get_constraintdef(oid) FROM pg_constraint WHERE conname IN " +
                "('chk_lake_namespaces_status', 'chk_lake_tables_managed_status', 'chk_lake_tables_managed_apply_state', " +
                "'chk_lake_tables_managed_apply_pointer', 'chk_lake_table_definition_versions_status', " +
                "'chk_lake_tables_origin', 'chk_lake_tables_revision_seq') ORDER BY conname COLLATE \"C\"",
        ) { it.getString(1) } shouldContainExactly
            listOf(
                "chk_lake_namespaces_status|CHECK ((status = ANY (ARRAY['active'::text, 'deprecated'::text, 'archived'::text])))",
                "chk_lake_table_definition_versions_status|CHECK ((status = ANY (ARRAY['DRAFT'::text, 'RELEASED'::text, " +
                    "'DISCARDED'::text])))",
                "chk_lake_tables_managed_apply_pointer|CHECK (((apply_state IS NULL) = (current_definition_version IS NULL)))",
                "chk_lake_tables_managed_apply_state|CHECK ((apply_state = ANY (ARRAY['pending'::text, 'applying'::text, " +
                    "'applied'::text, 'failed'::text])))",
                "chk_lake_tables_managed_status|CHECK ((status = ANY (ARRAY['active'::text, 'deprecated'::text, " +
                    "'archived'::text, 'purged'::text])))",
                "chk_lake_tables_origin|CHECK ((origin = ANY (ARRAY['managed'::text, 'external'::text])))",
                "chk_lake_tables_revision_seq|CHECK (((origin = 'managed'::text) OR (revision_seq IS NULL)))",
            )
        query(
            "SELECT indexdef FROM pg_indexes WHERE schemaname = 'public' AND " +
                "indexname = 'uq_lake_table_definition_versions_one_draft'",
        ) { it.getString(1) } shouldContainExactly
            listOf(
                "CREATE UNIQUE INDEX uq_lake_table_definition_versions_one_draft ON public.lake_table_definition_versions " +
                    "USING btree (table_id) WHERE (status = 'DRAFT'::text)",
            )
        columnsOf("lake_namespaces") shouldContainExactlyInAnyOrder
            listOf(
                "archived_at",
                "archived_by",
                "created_at",
                "created_by",
                "deprecated_at",
                "deprecated_by",
                "description",
                "id",
                "name",
                "replacement_id",
                "status",
            )
        columnsOf("lake_tables_managed") shouldContainExactlyInAnyOrder
            listOf(
                "applied_at",
                "applied_version_here",
                "apply_error_json",
                "apply_operation_id",
                "apply_state",
                "archived_at",
                "archived_by",
                "created_at",
                "created_by",
                "current_definition_version",
                "deprecated_at",
                "deprecated_by",
                "id",
                "name",
                "namespace_id",
                "policy_json",
                // #956 (V61) — the table's profile and when it was assigned (§4.49).
                "profile_assigned_at",
                "profile_id",
                "purge_allowed_after",
                // #959 (V63) — when a purge deletion finished; 962 stamps it, the planner reads it (§4.49).
                "purge_deleted_at",
                "purged_at",
                "purged_by",
                "replacement_id",
                "status",
            )
        columnsOf("lake_table_definition_versions") shouldContainExactlyInAnyOrder
            listOf(
                "body_hash",
                "body_json",
                "created_at",
                "created_by",
                "created_via",
                "discarded_at",
                "discarded_by",
                "released_at",
                "released_by",
                "status",
                "table_id",
                "updated_at",
                "updated_by",
                "updated_via",
                "version",
            )
        columnsOf("lake_column_semantics") shouldContainExactlyInAnyOrder
            listOf(
                "applied_version",
                "doc",
                "field_id",
                "iceberg_type",
                "logical_type",
                "name",
                "ordinal",
                "required",
                "table_id",
                "tags_json",
            )
        query(
            "SELECT column_name || '|' || is_nullable || '|' || coalesce(column_default, '') FROM information_schema.columns " +
                "WHERE table_schema = 'public' AND table_name = 'lake_tables' AND column_name IN ('origin', 'revision_seq') " +
                "ORDER BY column_name COLLATE \"C\"",
        ) { it.getString(1) } shouldContainExactly listOf("origin|NO|'external'::text", "revision_seq|YES|")
    }

    /**
     * #9 (V38) — the scheduler's schema, read from the SHIPPED database: the CHECK lists that R6's
     * table and the trail kinds live in, the partial one-active index (the durable overlap guard) and
     * SCHEDULE joining the trigger CHECK. The trail is append-only by construction, not by a
     * trigger (this schema has none outside the lake catalog — `emits no triggers but the four of the
     * lake catalog` below). Behaviour is the scheduler module's own suites; this pins that production
     * Flyway builds the same thing they run on.
     */
    @Test
    fun `V38 creates the scheduler's tables with R6's states, the overlap guard and SCHEDULE`() {
        query(
            "SELECT conname || '|' || pg_get_constraintdef(oid) FROM pg_constraint" +
                " WHERE conname IN ('chk_schedule_runs_state', 'chk_triggered_via', 'chk_schedules_missed_run_policy') ORDER BY conname",
        ) { it.getString(1) } shouldContainExactly
            listOf(
                "chk_schedule_runs_state|CHECK ((state = ANY (ARRAY['queued'::text, 'starting'::text, 'running'::text, " +
                    "'succeeded'::text, 'failed'::text, 'cancelled'::text, 'aborted'::text, 'unknown'::text, " +
                    "'not_started'::text, 'skipped'::text])))",
                "chk_schedules_missed_run_policy|CHECK ((missed_run_policy = ANY (ARRAY['skip'::text, 'latest'::text])))",
                "chk_triggered_via|CHECK ((triggered_via = ANY (ARRAY['UI'::text, 'REST'::text, 'MCP'::text, " +
                    "'PIPELINE'::text, 'ENDPOINT'::text, 'SCHEDULE'::text, 'DASHBOARD'::text])))",
            )
        query(
            "SELECT pg_get_indexdef(indexrelid) FROM pg_index WHERE indexrelid = 'uq_schedule_runs_one_active'::regclass",
        ) { it.getString(1) } shouldContainExactly
            listOf(
                "CREATE UNIQUE INDEX uq_schedule_runs_one_active ON public.schedule_runs USING btree (schedule_id) " +
                    "WHERE (state = ANY (ARRAY['queued'::text, 'starting'::text, 'running'::text]))",
            )
        columnsOf("scheduled_tasks") shouldContainExactlyInAnyOrder
            listOf(
                "consecutive_failures",
                "execution_time",
                "last_failure",
                "last_heartbeat",
                "last_success",
                "picked",
                "picked_by",
                "priority",
                "task_data",
                "task_instance",
                "task_name",
                "version",
            )
    }

    @Test
    fun `V20 stamps the write surface on both version tables, checked and defaulted`() {
        // The ruling's schema half, read from the SHIPPED database: the columns exist on BOTH
        // tables, carry the default (existing rows "backfill" by it), and the CHECK admits
        // exactly the three surfaces — an INSERT proves it, not the constraint's text (the
        // V17 rule: a CHECK that parses but does not bind is invisible to a text assertion).
        val columns =
            query(
                """
                SELECT table_name || '|' || column_name || '|' || is_nullable || '|' || column_default
                  FROM information_schema.columns
                 WHERE table_schema = 'public'
                   AND column_name IN ('created_via', 'updated_via')
                   AND table_name IN ('pipeline_versions', 'template_versions')
                  ORDER BY 1
                """.trimIndent(),
            ) { it.getString(1) }

        columns shouldContainExactly
            listOf(
                "pipeline_versions|created_via|NO|'session'::text",
                "pipeline_versions|updated_via|NO|'session'::text",
                "template_versions|created_via|NO|'session'::text",
                "template_versions|updated_via|NO|'session'::text",
            )

        // The CHECK: the three surfaces land, a fourth is refused — on BOTH tables.
        assertAll(
            { viaAccepted("pipeline_versions", "mcp") shouldBe true },
            { viaAccepted("pipeline_versions", "api_key") shouldBe true },
            { viaAccepted("pipeline_versions", "cli") shouldBe false },
            { viaAccepted("template_versions", "mcp") shouldBe true },
            { viaAccepted("template_versions", "session") shouldBe true },
            { viaAccepted("template_versions", "agent") shouldBe false },
        )
    }

    /**
     * V20's insert-probe: does the via CHECK admit [value] on [table]? The probe's FK targets
     * are seeded REAL rows first (a bogus UUID would fail the FK, not the CHECK — the exact
     * confusion the V17 shape guards against by naming the constraint). Rolled back either way.
     */
    @Suppress("NestedBlockDepth", "LongMethod") // the probe is one transaction's shape: seed, insert, classify, roll back
    private fun viaAccepted(
        table: String,
        value: String,
    ): Boolean {
        val probeUser = UUID.randomUUID()
        val pipelineId = UUID.randomUUID()
        dataSource.connection.use { conn ->
            conn.autoCommit = false
            try {
                conn.createStatement().use { statement ->
                    statement.execute(
                        SharedE2e.withHumanDirectory(
                            "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active)" +
                                " VALUES ('$probeUser', 'v20-probe@datapipelines.test', 'V20 probe', 'test', 'v20-probe', TRUE)",
                        ),
                    )
                    statement.execute(
                        "INSERT INTO pipelines (id, name, display_name, description, owner_id, workspace_id, current_version)" +
                            " VALUES ('$pipelineId', 'v20/probe', 'V20 probe', '', '$probeUser'," +
                            " (SELECT id FROM workspaces LIMIT 1), NULL)",
                    )
                    statement.execute(
                        "INSERT INTO templates (id, name, display_name, description, current_version, workspace_id, created_by)" +
                            " VALUES ('${UUID.randomUUID()}', 'v20-probe-tpl', 'V20 probe', '', NULL," +
                            " (SELECT id FROM workspaces LIMIT 1), '$probeUser')",
                    )
                }
                when (table) {
                    "pipeline_versions" -> {
                        conn
                            .prepareStatement(
                                "INSERT INTO pipeline_versions (pipeline_id, version, body_json, body_hash, created_by, created_via)" +
                                    " VALUES ('$pipelineId', 99, '{}', 'probe-hash', '$probeUser', ?)",
                            ).use {
                                it.setString(1, value)
                                it.executeUpdate()
                            }
                    }

                    else -> {
                        conn
                            .prepareStatement(
                                // template_versions is keyed by the templates SURROGATE (V4); the
                                // probe seeds the parent row in the same transaction.
                                "INSERT INTO template_versions" +
                                    " (template_id, version, body, body_hash, engine, dialect, created_by, created_via)" +
                                    " VALUES ((SELECT id FROM templates WHERE name = 'v20-probe-tpl'), 99, 'x'," +
                                    " 'probe-hash', 'freemarker', 'POSTGRES', '$probeUser', ?)",
                            ).use {
                                it.setString(1, value)
                                it.executeUpdate()
                            }
                    }
                }
                return true
            } catch (e: SQLException) {
                // Only the CHECK's own refusal is the assertion — anything else (an FK, a
                // syntax slip) is an unexpected failure and must not read as "refused".
                check(e.message.orEmpty().contains("chk_") || e.message.orEmpty().contains("via")) {
                    "unexpected SQL failure: ${e.message}"
                }
                return false
            } finally {
                conn.rollback()
                conn.autoCommit = true
            }
        }
    }

    @Test
    fun `V17 lets api_keys hold the server kind, and still refuses an unknown one`() {
        // The CHECK is the database's half of §7.7 (metadata-db §4.10: a bad kind reaching this
        // table would break every credential decision made from it). Asserted by INSERTING, not
        // by reading the constraint's text — a constraint that parses and does not admit the
        // value is exactly the failure a text assertion cannot see. Both rows are rolled back.
        assertAll(
            { kindAccepted("server") shouldBe true },
            { kindAccepted("endpoint") shouldBe true },
            { kindAccepted("wizard") shouldBe false },
        )
    }

    @Test
    fun `V18 makes both current_version pointers nullable with no default`() {
        // D55's schema half, read from the SHIPPED database rather than from the migration text:
        // NULL is how "never released" is stored, and the DEFAULT is GONE — a column whose absence
        // means "not released" is one an accidental INSERT could get right by luck.
        val columns =
            query(
                """
                SELECT table_name || '|' || is_nullable || '|' || COALESCE(column_default, 'NONE')
                  FROM information_schema.columns
                 WHERE table_schema = 'public' AND column_name = 'current_version'
                   AND table_name IN ('pipelines', 'templates')
                 ORDER BY 1
                """.trimIndent(),
            ) { it.getString(1) }

        columns shouldContainExactly
            listOf(
                "pipelines|YES|NONE",
                "templates|YES|NONE",
            )
    }

    private fun roleFor(kind: String): String =
        when (kind) {
            "mcp" -> "'author'"

            "endpoint" -> "'api_caller'"

            "server" -> "'promotion_receiver'"

            // L5 — the kind's role reaches chk_api_keys_kind first (Postgres checks CHECKs in
            // name order), which is the constraint this probe exists to name.
            "dashboard" -> "'dashboard_viewer'"

            else -> "NULL"
        }

    @Test
    fun `V34 gives keys a creator and a role, users a kind, and drops scopes`() {
        // Record §3.2/§3.3 (PK5, PK6, PK8), read from the SHIPPED database.
        assertAll(
            { columnsOf("api_keys").contains("scopes") shouldBe false },
            { columnsOf("api_keys").containsAll(listOf("created_by", "role")) shouldBe true },
            { columnsOf("users").contains("kind") shouldBe true },
        )
        // users.kind is closed: the list holds three kinds and a fourth is refused.
        query("SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = 'chk_users_kind'") { it.getString(1) }
            .single() shouldBe "CHECK ((kind = ANY (ARRAY['human'::text, 'service'::text, 'system'::text])))"
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            try {
                val refused =
                    runCatching {
                        connection.createStatement().use {
                            it.execute(
                                SharedE2e.withHumanDirectory(
                                    "INSERT INTO users (id, email, display_name, provider, provider_subject, kind)" +
                                        " VALUES (gen_random_uuid(), 'v34-kind@datapipelines.test', 'x', 'test', 'v34-kind', 'robot')",
                                ),
                            )
                        }
                    }.exceptionOrNull()
                // PostgreSQL checks CHECKs in name order, so V78's rule (every kind it knows) is the one that answers.
                (refused?.message.orEmpty().contains("chk_users_human_auth_identity")) shouldBe true
            } finally {
                connection.rollback()
            }
        }
    }

    /**
     * Keys v2 (#233) on the SHIPPED database: the kind matrix is the robot-member one (A19),
     * the role CHECK is the per-kind family matrix (A13/A14), `minted_at_login` is gone (A15),
     * and the live `(workspace_id, name)` uniqueness (A18) is a database fact. The CHECK is
     * asserted by INSERTING (the V17 rule); the conversion of the login-minted ROWS is proven
     * against a populated pre-V37 database by `KeysV2MigrationTest`.
     */
    @Test
    fun `V37 makes every key a robot member - kind mcp, one role family per kind, no login mint`() {
        assertAll(
            { columnsOf("api_keys").contains("minted_at_login") shouldBe false },
            {
                query("SELECT indexname FROM pg_indexes WHERE tablename = 'api_keys'") { it.getString(1) } shouldContain
                    "uq_api_keys_live_workspace_name"
            },
        )
        // The dropped V31 index, by absence: a name the old mint created is no longer there.
        query("SELECT indexname FROM pg_indexes WHERE tablename = 'api_keys'") { it.getString(1) }
            .contains("api_keys_one_live_user_key") shouldBe false

        // Kind set (A19): `mcp` in, `user` out.
        assertAll(
            { kindAccepted("mcp") shouldBe true },
            { kindAccepted("endpoint") shouldBe true },
            { kindAccepted("server") shouldBe true },
            { kindAccepted("user") shouldBe false },
        )
        // Role matrix (A13/A14): an `mcp` key carries one of the three MEMBER roles — never
        // viewer (A15), never a transport role, never NULL while live; the transport kinds keep
        // their fixed roles and refuse every other; a revoked pre-v2 `mcp` row may carry NULL.
        assertAll(
            { roleAccepted("mcp", "author") shouldBe true },
            { roleAccepted("mcp", "promoter") shouldBe true },
            { roleAccepted("mcp", "workspace_admin") shouldBe true },
            { roleAccepted("mcp", "viewer") shouldBe false },
            { roleAccepted("mcp", "api_caller") shouldBe false },
            { roleAccepted("mcp", "promotion_receiver") shouldBe false },
            { roleAccepted("mcp", "super_admin") shouldBe false },
            { roleAccepted("mcp", null) shouldBe false },
            { roleAccepted("mcp", null, revoked = true) shouldBe true },
            { roleAccepted("endpoint", "api_caller") shouldBe true },
            { roleAccepted("endpoint", null) shouldBe false },
            { roleAccepted("endpoint", "author") shouldBe false },
            { roleAccepted("server", "promotion_receiver") shouldBe true },
            { roleAccepted("server", null) shouldBe false },
            { roleAccepted("server", "api_caller") shouldBe false },
        )
        // A18: a second LIVE key of the same name in one workspace is refused by the index.
        liveNameDuplicateRefused() shouldBe true
    }

    /**
     * L5 (#367, V45) on the SHIPPED database: the fourth kind with its one fixed role, the
     * executed-by attribution value, and the bindings table. The CHECK is asserted by
     * INSERTING (the V17 rule); the `IS NOT NULL` arm is the V37 lesson — a NULL role must be
     * refused on the new arm exactly as on the old ones.
     */
    @Test
    fun `V45 admits the dashboard key kind with its fixed role and lands its bindings table`() {
        assertAll(
            { kindAccepted("dashboard") shouldBe true },
            { roleAccepted("dashboard", "dashboard_viewer") shouldBe true },
            { roleAccepted("dashboard", null) shouldBe false },
            { roleAccepted("dashboard", "api_caller") shouldBe false },
            { roleAccepted("dashboard", "promotion_receiver") shouldBe false },
            { roleAccepted("dashboard", "author") shouldBe false },
            { roleAccepted("dashboard", null, revoked = true) shouldBe false },
        )
        // The delegated execution attribution (D50, V37:116-122's CHECK widened). The constraint's
        // EXISTENCE is the inventory test's (the pipeline_executions constraint list); this reads
        // the shipped definition so the closed value list is asserted on the database that runs.
        query("SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = 'chk_executions_executed_by_key_kind'") {
            it.getString(1)
        }.single().contains("'dashboard'") shouldBe true
        // The bindings table: the twin's shape, present and keyed.
        assertAll(
            {
                columnsOf(
                    "dashboard_key_bindings",
                ).containsAll(listOf("name_prefix", "api_key_id", "workspace_id", "created_by", "created_at")) shouldBe
                    true
            },
            {
                query(
                    "SELECT indexdef FROM pg_indexes WHERE tablename = 'dashboard_key_bindings' " +
                        "AND indexname = 'dashboard_key_bindings_pkey'",
                ) { it.getString(1) }.single().contains("(name_prefix, api_key_id)") shouldBe true
            },
        )
    }

    /**
     * True when the live `(workspace_id, name)` unique index refuses a duplicate; the probe
     * rows are always rolled back.
     */
    @Suppress("NestedBlockDepth") // the probe rolls back inside one connection block; extracting the SQL would hide the rollback boundary
    private fun liveNameDuplicateRefused(): Boolean =
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            try {
                connection.createStatement().use { statement ->
                    statement.execute(
                        SharedE2e.withHumanDirectory(
                            "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active)" +
                                " VALUES ('$KIND_PROBE_USER', 'v17-probe@datapipelines.test', 'V17 probe', 'test', 'v17-probe', TRUE)" +
                                " ON CONFLICT (id) DO NOTHING",
                        ),
                    )
                    listOf("dpk_V37PROBE01", "dpk_V37PROBE02").forEach { id ->
                        statement.execute(
                            "INSERT INTO api_keys (id, user_id, created_by, name, key_hash, workspace_id, kind, role)" +
                                " VALUES ('$id', '$KIND_PROBE_USER', '$KIND_PROBE_USER', 'probe-dup', 'h'," +
                                " (SELECT id FROM workspaces LIMIT 1), 'mcp', 'author')",
                        )
                    }
                }
                false
            } catch (e: java.sql.SQLException) {
                check(e.message.orEmpty().contains("uq_api_keys_live_workspace_name")) { "unexpected SQL failure: ${e.message}" }
                true
            } finally {
                connection.rollback()
            }
        }

    /** True when `api_keys` accepts ([kind], [role], [revoked]); the probe row is always rolled back. */
    private fun roleAccepted(
        kind: String,
        role: String?,
        revoked: Boolean = false,
    ): Boolean =
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            try {
                connection.createStatement().use { statement ->
                    statement.execute(
                        SharedE2e.withHumanDirectory(
                            "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active)" +
                                " VALUES ('$KIND_PROBE_USER', 'v17-probe@datapipelines.test', 'V17 probe'," +
                                " 'test', 'v17-probe', TRUE) ON CONFLICT (id) DO NOTHING",
                        ),
                    )
                    statement.execute(
                        "INSERT INTO api_keys (id, user_id, created_by, name, key_hash, workspace_id, kind, role, is_revoked)" +
                            " VALUES ('dpk_V34PROBE01', '$KIND_PROBE_USER', '$KIND_PROBE_USER', 'probe', 'h'," +
                            " (SELECT id FROM workspaces LIMIT 1), '$kind', ${role?.let { "'$it'" } ?: "NULL"}, $revoked)",
                    )
                }
                true
            } catch (e: java.sql.SQLException) {
                check(e.message.orEmpty().contains("chk_api_keys_role")) { "unexpected SQL failure: ${e.message}" }
                false
            } finally {
                connection.rollback()
            }
        }

    /** True when `api_keys.kind` accepts [kind]; the probe row is always rolled back. */
    private fun kindAccepted(kind: String): Boolean =
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            try {
                connection.createStatement().use { statement ->
                    statement.execute(
                        SharedE2e.withHumanDirectory(
                            "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active)" +
                                " VALUES (\'$KIND_PROBE_USER\', \'v17-probe@datapipelines.test\', \'V17 probe\'," +
                                " \'test\', \'v17-probe\', TRUE) ON CONFLICT (id) DO NOTHING",
                        ),
                    )
                    statement.execute(
                        // V34: the role follows the kind (chk_api_keys_role), so the probe states
                        // the matching one; an unknown kind reaches chk_api_keys_kind first —
                        // Postgres checks CHECK constraints in name order.
                        "INSERT INTO api_keys (id, user_id, created_by, name, key_hash, workspace_id, kind, role)" +
                            " VALUES (\'dpk_V17PROBE01\', \'$KIND_PROBE_USER\', \'$KIND_PROBE_USER\', \'probe\', \'h\'," +
                            " (SELECT id FROM workspaces LIMIT 1), \'$kind\', ${roleFor(kind)})",
                    )
                }
                true
            } catch (e: java.sql.SQLException) {
                // The CHECK's own refusal IS the assertion — not an unexpected failure.
                check(e.message.orEmpty().contains("chk_api_keys_kind")) { "unexpected SQL failure: ${e.message}" }
                false
            } finally {
                connection.rollback()
            }
        }

    @Test
    fun `V9 adds the last-test-outcome columns to datasources`() {
        // datasources §8.1B (061/T84): three additive, NULLABLE columns with no default —
        // NULL across all three is "never tested", which is the truthful state of every
        // pre-V9 row. A default would have to invent an outcome nobody observed.
        //
        // They are the ONE documented exception to metadata-db §2's "every UPDATE sets
        // updated_at": recordTestOutcome writes these three and nothing else, because a test
        // outcome is an observation ABOUT the datasource, not a change TO it — which is what
        // keeps §8A.3 rule 1's byte-untouched guarantee mechanically checkable.
        val columns =
            query(
                """
                SELECT column_name || '|' || data_type || '|' || is_nullable || '|' || COALESCE(column_default, 'NONE')
                  FROM information_schema.columns
                 WHERE table_schema = 'public' AND table_name = 'datasources'
                   AND column_name IN ('last_test_at', 'last_test_ok', 'last_test_message')
                 ORDER BY 1
                """.trimIndent(),
            ) { it.getString(1) }

        columns shouldContainExactly
            listOf(
                "last_test_at|timestamp with time zone|YES|NONE",
                "last_test_message|text|YES|NONE",
                "last_test_ok|boolean|YES|NONE",
            )
    }

    /**
     * #874 (V59, metadata-db §4.10) — the datasource's local identity beside its name key: `incarnation_id` minted by
     * its DEFAULT and unique across every row, `generation` starting at 1 and never below it. Both constraints are
     * proven by a refused INSERT/UPDATE (the V17 rule: a constraint that parses but does not bind is invisible to a
     * text assertion); the row a plain INSERT leaves carries both values with nothing supplied.
     */
    @Test
    @Suppress("LongMethod") // one linear probe over two seeded rows
    fun `V59 mints a unique incarnation and a generation from 1 on every datasource row`() {
        query(
            """
            SELECT column_name || '|' || data_type || '|' || is_nullable || '|' || COALESCE(column_default, 'NONE')
              FROM information_schema.columns
             WHERE table_schema = 'public' AND table_name = 'datasources'
               AND column_name IN ('incarnation_id', 'generation')
             ORDER BY 1
            """.trimIndent(),
        ) { it.getString(1) } shouldContainExactly
            listOf(
                "generation|bigint|NO|1",
                "incarnation_id|uuid|NO|gen_random_uuid()",
            )
        val userId = UUID.randomUUID()
        val first = "v59-a-${userId.toString().take(8)}"
        val second = "v59-b-${userId.toString().take(8)}"
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    SharedE2e.withHumanDirectory(
                        "INSERT INTO users (id, email, display_name, provider, provider_subject) " +
                            "VALUES ('$userId', 'v59-$userId@datapipelines.test', 'V59', 'local', 'v59-$userId')",
                    ),
                )
                listOf(first, second).forEach { name ->
                    statement.execute(
                        "INSERT INTO datasources (name, display_name, dialect, jdbc_url, credential_kind, created_by) " +
                            "VALUES ('$name', 'V59', 'H2', 'jdbc:h2:mem:$name', 'none', '$userId')",
                    )
                }
                val duplicate =
                    shouldThrow<SQLException> {
                        statement.execute(
                            "UPDATE datasources SET incarnation_id = (SELECT incarnation_id FROM datasources " +
                                "WHERE name = '$first') WHERE name = '$second'",
                        )
                    }
                duplicate.message.orEmpty() shouldContain "uq_datasources_incarnation"
                val belowOne =
                    shouldThrow<SQLException> {
                        statement.execute("UPDATE datasources SET generation = 0 WHERE name = '$first'")
                    }
                belowOne.message.orEmpty() shouldContain "chk_datasources_generation"
            }
        }
        query(
            "SELECT (incarnation_id IS NOT NULL) || '|' || generation FROM datasources " +
                "WHERE name IN ('$first', '$second') ORDER BY name",
        ) { it.getString(1) } shouldContainExactly listOf("true|1", "true|1")
        query("SELECT COUNT(DISTINCT incarnation_id) FROM datasources WHERE name IN ('$first', '$second')") {
            it.getInt(1)
        }.single() shouldBe 2
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("DELETE FROM datasources WHERE name IN ('$first', '$second')")
                statement.execute("DELETE FROM users WHERE id = '$userId'")
                statement.execute("DELETE FROM auth_identities WHERE side = 'system' AND local_account_id = '$userId'")
            }
        }
    }

    @Test
    fun `V5 adds the local password auth columns to users`() {
        // metadata-db §4.1 (auth.md §5A): password_hash NULL = OIDC-only account;
        // must_change_password forces the first-login change; failed_login_count and
        // locked_until back the per-account lockout. All additive — existing rows keep
        // password_hash NULL and behave exactly as before.
        val columns =
            query(
                """
                SELECT column_name || '|' || is_nullable || '|' || COALESCE(column_default, 'NONE')
                  FROM information_schema.columns
                 WHERE table_schema = 'public' AND table_name = 'users'
                   AND column_name IN ('password_hash', 'password_changed_at', 'must_change_password',
                                       'failed_login_count', 'locked_until')
                 ORDER BY 1
                """.trimIndent(),
            ) { it.getString(1) }

        columns shouldContainExactly
            listOf(
                "failed_login_count|NO|0",
                "locked_until|YES|NONE",
                "must_change_password|NO|false",
                "password_changed_at|YES|NONE",
                "password_hash|YES|NONE",
            )
    }

    @Test
    fun `V71 keeps the pending notice on users and the runtime login can take it`() {
        val field =
            query(
                """
                SELECT data_type || '|' || is_nullable || '|' || column_default
                  FROM information_schema.columns
                 WHERE table_schema = 'public' AND table_name = 'users' AND column_name = 'new_user_notice_pending'
                """.trimIndent(),
            ) { it.getString(1) }
        field shouldContainExactly listOf("boolean|NO|false")
        columnsOf("member_mfa_challenges") shouldContainExactlyInAnyOrder
            listOf(
                "id",
                "token_digest",
                "member_id",
                "purpose",
                "login_method",
                "provider",
                "primary_authenticated_at",
                "return_to",
                "handoff_id",
                "enrollment_auth_id",
                "pending_secret_sealed",
                "pending_encryption_key_version",
                "authorized_factor_epoch",
                "failed_attempts",
                "max_attempts",
                "expires_at",
                "consumed_at",
                "created_at",
                // #1293 round 5 (V77, R5-D3) — the provider pin a provider challenge carries through MFA.
                "provider_id",
                "provider_revision",
                // #1337 (V78) — the login identity binding a provider challenge carries through MFA.
                "auth_binding_id",
                "auth_binding_revision",
                // #1239 (V81) — the sign-in that asked for a step-up.
                "ceremony_id",
            )

        val runtime = DriverManagerDataSource(postgres.jdbcUrl, MetadataLogins.RUNTIME, postgres.password)
        runtime.connection.use { connection ->
            connection.autoCommit = false
            try {
                val id = UUID.randomUUID()
                insertMemberWithDefaultNotice(connection, id)
                connection.prepareStatement("UPDATE public.users SET new_user_notice_pending = ? WHERE id = ?").use { statement ->
                    statement.setObject(2, id)
                    statement.setBoolean(1, true)
                    statement.executeUpdate() shouldBe 1
                    statement.setBoolean(1, false)
                    statement.executeUpdate() shouldBe 1
                }
            } finally {
                connection.rollback()
            }
        }
    }

    @Test
    fun `V71 enforces authorized_factor_epoch on REPLACE challenges only`() {
        val runtime = DriverManagerDataSource(postgres.jdbcUrl, MetadataLogins.RUNTIME, postgres.password)
        runtime.connection.use { connection ->
            connection.autoCommit = false
            try {
                val memberId = UUID.randomUUID()
                insertMemberWithDefaultNotice(connection, memberId)
                assertChallengeEpochCheckRejected(connection, memberId, purpose = "REPLACE", authorizedFactorEpoch = null)
                assertChallengeEpochCheckRejected(connection, memberId, purpose = "REPLACE", authorizedFactorEpoch = 0)
                assertChallengeEpochCheckRejected(connection, memberId, purpose = "LOGIN_CHALLENGE", authorizedFactorEpoch = 1)
                insertChallengeRow(connection, memberId, purpose = "REPLACE", authorizedFactorEpoch = 1)
                insertChallengeRow(connection, memberId, purpose = "LOGIN_CHALLENGE", authorizedFactorEpoch = null)
            } finally {
                connection.rollback()
            }
        }
    }

    private fun assertChallengeEpochCheckRejected(
        connection: Connection,
        memberId: UUID,
        purpose: String,
        authorizedFactorEpoch: Int?,
    ) {
        val savepoint = connection.setSavepoint()
        try {
            val ex =
                shouldThrow<SQLException> {
                    insertChallengeRow(connection, memberId, purpose, authorizedFactorEpoch)
                }
            ex.sqlState shouldBe "23514"
            ex.message.shouldNotBeNull().shouldContain("chk_member_mfa_challenges_authorized_epoch")
        } finally {
            connection.rollback(savepoint)
        }
    }

    private fun insertChallengeRow(
        connection: Connection,
        memberId: UUID,
        purpose: String,
        authorizedFactorEpoch: Int?,
    ) {
        val challengeId = UUID.randomUUID()
        connection
            .prepareStatement(
                """
                INSERT INTO public.member_mfa_challenges (
                    id, token_digest, member_id, purpose, login_method, provider,
                    primary_authenticated_at, authorized_factor_epoch, expires_at
                ) VALUES (?, ?, ?, ?, 'pwd', 'local', NOW(), ?, NOW() + INTERVAL '5 minutes')
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, challengeId)
                statement.setString(2, "v71-epoch-$challengeId")
                statement.setObject(3, memberId)
                statement.setString(4, purpose)
                if (authorizedFactorEpoch == null) {
                    statement.setNull(5, java.sql.Types.INTEGER)
                } else {
                    statement.setInt(5, authorizedFactorEpoch)
                }
                statement.executeUpdate() shouldBe 1
            }
    }

    private fun insertMemberWithDefaultNotice(
        connection: Connection,
        id: UUID,
    ) {
        connection
            .prepareStatement(
                SharedE2e.withHumanDirectory(
                    """
                    INSERT INTO public.users (id, email, display_name, provider, provider_subject)
                    VALUES (?, ?, 'V71 migration test', 'test', ?) RETURNING new_user_notice_pending
                    """.trimIndent(),
                ),
            ).use { statement ->
                statement.setObject(1, id)
                statement.setString(2, "v71-$id@example.test")
                statement.setString(3, id.toString())
                statement.executeQuery().use { result ->
                    result.next() shouldBe true
                    result.getBoolean(1) shouldBe false
                }
            }
    }

    @Test
    fun `V72 creates write admission and fence tables with ON DELETE RESTRICT FKs and enforced CHECKs`() {
        columnsOf("write_fences") shouldContainExactly listOf("closed", "epoch", "fence_key", "transition_id")
        columnsOf("write_admission_fences") shouldContainExactly listOf("decision_id", "epoch", "fence_key")
        columnsOf("write_admissions") shouldContainExactlyInAnyOrder
            listOf(
                "decision_id",
                "command_id",
                "command_digest",
                "admitted_at",
                "deadline_at",
                "state",
                "receipt_ref",
                "settled_at",
                "caller_kind",
                "caller_id",
                "client_id",
                "subject_id",
                "subject_kind",
                "acting",
                "actor_id",
                "channel",
                "audience",
                "scope",
                "tenant_id",
                "workspace_id",
                "resource_workspace_id",
                "datasource_id",
                "operation_id",
                "resource_id",
                "policy_id",
                "role_id",
                "action",
                "version",
                "resource_version",
                "policy_version",
                "grant_revision",
                "sid",
                "session_revision",
                "context_revision",
            )
        query(
            "SELECT confrelid::regclass::text || ':' || confdeltype::text FROM pg_constraint " +
                "WHERE conrelid = 'write_admission_fences'::regclass AND contype = 'f' ORDER BY 1",
        ) { it.getString(1) } shouldContainExactly listOf("write_admissions:r", "write_fences:r")

        dataSource.connection.use { conn ->
            conn.createStatement().use { stmt ->
                val badClosedFence =
                    shouldThrow<SQLException> {
                        stmt.execute(
                            "INSERT INTO public.write_fences (fence_key, epoch, closed, transition_id) " +
                                "VALUES (decode(repeat('ab', 32), 'hex'), 1, TRUE, NULL)",
                        )
                    }
                badClosedFence.message.orEmpty() shouldContain "chk_write_fences_closed_transition"
            }
        }
    }

    @Test
    fun `V73 creates the transition and recovery tables with RESTRICT FKs, a partial pending index and enforced CHECKs`() {
        assertV73Columns()
        query(
            "SELECT conrelid::regclass::text || '->' || confrelid::regclass::text || ':' || confdeltype::text FROM pg_constraint " +
                "WHERE contype = 'f' AND conrelid IN ('write_transition_fences'::regclass, 'write_transition_decisions'::regclass, " +
                "'write_recovery_work'::regclass, 'write_transitions'::regclass, 'write_restore_holds'::regclass, " +
                "'write_hold_permits'::regclass) ORDER BY 1",
        ) { it.getString(1) } shouldContainExactly
            listOf(
                "write_recovery_work->write_admissions:r",
                "write_transition_decisions->write_admissions:r",
                "write_transition_decisions->write_transitions:r",
                "write_transition_fences->write_fences:r",
                "write_transition_fences->write_transitions:r",
                "write_transitions->write_fences:r",
            )
        query("SELECT pg_get_expr(indpred, indrelid) FROM pg_index WHERE indexrelid = 'idx_write_transitions_pending'::regclass") {
            it.getString(1)
        } shouldContainExactly listOf("(state = 'pending'::text)")
        query("SELECT count(*) FROM pg_trigger WHERE tgrelid::regclass::text LIKE 'write_%' AND NOT tgisinternal") {
            it.getLong(1)
        } shouldContainExactly
            listOf(0L)
        assertV73ChecksEnforced()
        assertV73Round2ChecksEnforced()
    }

    private fun assertV73Columns() {
        columnsOf("write_transition_fences") shouldContainExactly listOf("advanced_epoch", "fence_key", "transition_id")
        columnsOf("write_transition_decisions") shouldContainExactly listOf("decision_id", "transition_id")
        columnsOf("write_recovery_work") shouldContainExactly
            listOf("attempts", "datasource_id", "decision_id", "lease_id", "lease_until", "next_attempt_at")
        columnsOf("write_transitions") shouldContainExactlyInAnyOrder
            listOf(
                "transition_id",
                "command_id",
                "command_digest",
                "caller_kind",
                "caller_id",
                "client_id",
                "subject_id",
                "action",
                "namespace",
                "scope",
                "target_ref",
                "actor_id",
                "tenant_id",
                "workspace_id",
                "sid",
                "target_pins_json",
                "original_proof_digest",
                "proof_kind",
                "proof_digest",
                "proof_expires_at",
                "expected_revision",
                "pending_revision",
                "active_revision",
                "state",
                "created_at",
                "completed_at",
                "exchanged_at",
                "provisioned_fence_key",
                "authority_namespace",
                "authority_kind",
                "authority_id",
            )
        assertV73HoldColumns()
    }

    private fun assertV73HoldColumns() {
        columnsOf("write_restore_holds") shouldContainExactly
            listOf(
                "active",
                "datasource_id",
                "held_at",
                "hold_epoch",
                "key_pin_sha256",
                "metadata_checkpoint_at",
                "reactivated_at",
                "reason",
                "writer_checkpoint_at",
            )
        columnsOf("write_hold_permits") shouldContainExactly
            listOf(
                "acquired_at",
                "command_digest",
                "datasource_id",
                "deadline_at",
                "decision_id",
                "hold_epoch",
                "operation_kind",
                "permit_id",
                "quiesced_at",
                "state",
            )
    }

    private fun assertV73ChecksEnforced() {
        val insert =
            "INSERT INTO public.write_transitions (transition_id, command_id, command_digest, caller_kind, " +
                "caller_id, client_id, subject_id, action, namespace, scope, target_ref, sid, target_pins_json, " +
                "original_proof_digest, proof_kind, proof_digest, proof_expires_at, expected_revision, " +
                "pending_revision, active_revision, state, created_at, completed_at) VALUES (gen_random_uuid(), " +
                "decode(repeat('a1', 32), 'hex'), decode(repeat('a2', 32), 'hex'), 'human', 'u', 'c', 'u', %s, " +
                "'ns', 'business', 't', gen_random_uuid(), %s::jsonb, decode(repeat('a3', 32), 'hex'), %s, " +
                "decode(repeat('a4', 32), 'hex'), now() + INTERVAL '5 minutes', 1, %s, %s, %s, now(), %s)"
        val pins = "'{\"v\":\"1\",\"action\":\"session.logout\"}'"
        val violations =
            mapOf(
                "chk_write_transitions_revisions" to insert.format("'session.logout'", pins, "'browser'", "3", "1", "'pending'", "NULL"),
                "chk_write_transitions_terminal_time" to
                    insert.format("'session.logout'", pins, "'browser'", "2", "1", "'terminated'", "NULL"),
                "chk_write_transitions_proof_kind" to insert.format("'session.logout'", pins, "'admin'", "2", "1", "'pending'", "NULL"),
                "chk_write_transitions_pins" to
                    insert.format(
                        "'session.logout'",
                        "'{\"v\":\"1\",\"action\":\"acting.end\"}'",
                        "'browser'",
                        "2",
                        "1",
                        "'pending'",
                        "NULL",
                    ),
                "chk_write_recovery_work_lease" to
                    "INSERT INTO public.write_recovery_work (decision_id, datasource_id, next_attempt_at, lease_id) " +
                    "VALUES (gen_random_uuid(), 'ds', now(), gen_random_uuid())",
            )
        dataSource.connection.use { conn ->
            violations.forEach { (constraint, sql) ->
                conn.createStatement().use { stmt ->
                    shouldThrow<SQLException> { stmt.execute(sql) }.message.orEmpty() shouldContain constraint
                }
            }
            conn.createStatement().use { stmt ->
                stmt.execute(insert.format("'session.logout'", pins, "'browser'", "2", "1", "'pending'", "NULL"))
                stmt.executeQuery("SELECT count(*) FROM public.write_transitions WHERE state = 'pending'").use { rs ->
                    rs.next() shouldBe true
                    rs.getLong(1) shouldBe 1L
                }
                stmt.execute("DELETE FROM public.write_transitions")
            }
        }
    }

    /** The acting-session fence, closed-authority rules, restore-hold states, and hold-permit CHECKs, each refused by name. */
    private fun assertV73Round2ChecksEnforced() {
        val hold = "INSERT INTO public.write_restore_holds (datasource_id, active, reason, held_at%s) VALUES (%s, %s, %s, now()%s)"
        val released = ", reactivated_at, metadata_checkpoint_at, writer_checkpoint_at, key_pin_sha256"
        val pin = "repeat('a', 64)"
        val violations =
            listOf(
                "chk_write_transitions_provisioned_fence" to
                    V73Row("acting.start", "business:1", "business", "browser", "completed", 2, "now() + INTERVAL '1 second'").insert(),
                "chk_write_transitions_authority" to adminTransition("business:1", "business", "business:2"),
                "chk_write_transitions_authority" to adminTransition("business:1", "business", "system"),
                "chk_write_transitions_authority" to adminTransition("business:1", "business", "shared"),
                "chk_write_transitions_authority" to adminTransition("system", "system", "business:1"),
                "chk_write_transitions_authority" to adminTransition("system", "business", "shared"),
                "chk_write_transitions_authority" to adminTransition("business:1", "business", null),
                "chk_write_transitions_authority" to adminTransition("system", "system", "shared", authorityKind = "principal"),
                "chk_write_transitions_authority" to adminTransition("business:1", "business", "business:1", authorityKind = "bogus"),
                "chk_write_transitions_authority" to
                    adminTransition("business:1", "tenant", "business:1", authorityKind = "upstream", tenantId = "t-1"),
                "chk_write_transitions_authority" to
                    adminTransition("system", "workspace", "system", authorityKind = "upstream", workspaceId = "ws-1"),
                "chk_write_restore_holds_datasource" to hold.format("", "' '", "TRUE", "'restore'", ""),
                "chk_write_restore_holds_epoch" to hold.format(", hold_epoch", "'ds'", "TRUE", "'restore'", ", 0"),
                "chk_write_restore_holds_reason" to hold.format("", "'ds'", "TRUE", "' '", ""),
                "chk_write_restore_holds_state" to hold.format("", "'ds'", "FALSE", "'restore'", ""),
                "chk_write_restore_holds_state" to
                    hold.format(released, "'ds'", "TRUE", "'restore'", ", now(), now(), now(), $pin"),
                "chk_write_restore_holds_state" to
                    hold.format(released, "'ds'", "FALSE", "'restore'", ", now(), now(), now() - INTERVAL '1 second', $pin"),
            )
        val accepted =
            listOf(
                adminTransition("business:1", "business", "business:1"),
                adminTransition("system", "system", "shared", authorityKind = "upstream"),
                hold.format("", "'ds-held'", "TRUE", "'restore'", ""),
                hold.format(released, "'ds-released'", "FALSE", "'restore'", ", now(), now(), now(), $pin"),
            )
        assertSqlChecks(violations, accepted)
        assertV73PermitChecksEnforced()
    }

    private fun assertV73PermitChecksEnforced() {
        val permit =
            "INSERT INTO public.write_hold_permits (permit_id, datasource_id, decision_id, command_digest, operation_kind, " +
                "hold_epoch, state, acquired_at, deadline_at) VALUES (gen_random_uuid(), %s, gen_random_uuid(), %s, %s, %s, %s, " +
                "now(), %s)"
        val d32 = "decode(repeat('b1', 32), 'hex')"
        val violations =
            listOf(
                "chk_write_hold_permits_datasource" to
                    permit.format("' '", d32, "'write'", "0", "'in_flight'", "now() + INTERVAL '5 seconds'"),
                "chk_write_hold_permits_digest_len" to
                    permit.format("'ds'", "decode('aa', 'hex')", "'write'", "0", "'in_flight'", "now() + INTERVAL '5 seconds'"),
                "chk_write_hold_permits_kind" to permit.format("'ds'", d32, "'lookup'", "0", "'in_flight'", "now() + INTERVAL '5 seconds'"),
                "chk_write_hold_permits_epoch" to
                    permit.format(
                        "'ds'",
                        d32,
                        "'write'",
                        "-1",
                        "'in_flight'",
                        "now() + INTERVAL '5 seconds'",
                    ),
                // An unknown state fails both checks. PostgreSQL checks quiescence first by constraint name.
                "chk_write_hold_permits_quiesced" to
                    permit.format(
                        "'ds'",
                        d32,
                        "'write'",
                        "0",
                        "'expired'",
                        "now() + INTERVAL '5 seconds'",
                    ),
                "chk_write_hold_permits_window" to
                    permit.format("'ds'", d32, "'write'", "0", "'in_flight'", "now() + INTERVAL '31 seconds'"),
            )
        val accepted =
            listOf(
                permit.format("'ds-1'", d32, "'write'", "0", "'in_flight'", "now() + INTERVAL '5 seconds'"),
                permit.format("'ds-1'", d32, "'cancel'", "2", "'uncertain'", "now() + INTERVAL '5 seconds'"),
            )
        assertSqlChecks(violations, accepted)
        assertV73PermitQuiescenceCheck()
    }

    private fun assertV73PermitQuiescenceCheck() {
        val sql =
            """
            INSERT INTO public.write_hold_permits (
                permit_id, datasource_id, decision_id, command_digest, operation_kind,
                hold_epoch, state, acquired_at, deadline_at, quiesced_at
            )
            VALUES (gen_random_uuid(), 'ds', gen_random_uuid(), decode(repeat('b1', 32), 'hex'), 'write',
                    0, '%s', now(), now() + interval '5 seconds', %s)
            """.trimIndent()
        val checkName = "chk_write_hold_permits_quiesced"
        val violations =
            listOf(
                checkName to sql.format("quiesced", "NULL"),
                checkName to sql.format("quiesced", "now() - interval '1 second'"),
                checkName to sql.format("in_flight", "now()"),
                checkName to sql.format("uncertain", "now()"),
            )
        assertSqlChecks(violations, listOf(sql.format("quiesced", "now()")))
    }

    private fun assertSqlChecks(
        violations: List<Pair<String, String>>,
        accepted: List<String>,
    ) {
        dataSource.connection.use { conn ->
            violations.forEach { (constraint, sql) ->
                conn.createStatement().use { stmt ->
                    shouldThrow<SQLException> { stmt.execute(sql) }.message.orEmpty() shouldContain constraint
                }
            }
            conn.autoCommit = false
            accepted.forEach { sql -> conn.createStatement().use { it.executeUpdate(sql) shouldBe 1 } }
            conn.rollback()
        }
    }

    @Test
    fun `V81 stores a private closure only as one of its nine exact shapes`() {
        dataSource.connection.use { conn ->
            conn.autoCommit = false
            val probe = conn.isolatedProofChecks()
            OauthInternalRow.EXACT.size shouldBe 9
            OauthInternalRow.EXACT
                .filter { (_, row) -> conn.refusal(row.insert()) != null || conn.refusal(row.insert(probe)) != null }
                .keys shouldBe emptySet()

            // A CHECK passes on NULL, so a refusal by the constraint alone proves that its expression is false.
            val varied = OauthInternalRow.EXACT.flatMap { (label, row) -> variationsOf(label, row) } + sideVariations()
            varied
                .filterNot { (_, constraint, row) -> conn.refusal(row.insert(probe)).orEmpty().contains("\"$constraint\"") }
                .map { it.first } shouldBe emptyList()
            varied.filter { (_, _, row) -> conn.refusal(row.insert()) == null }.map { it.first } shouldBe emptyList()
        }
    }

    @Test
    fun `V81 holds exactly one sign-in account where a person is pinned and none where nobody is`() {
        dataSource.connection.use { conn ->
            conn.autoCommit = false
            val wrong =
                ACCOUNT_SHAPES.flatMap { shape ->
                    val table = conn.isolatedCheck(shape.table, shape.constraint)
                    shape.cases().mapNotNull { (label, columns, accepted) ->
                        val refused = conn.refusal(insertInto(table, columns))
                        val byCheck = refused.orEmpty().contains("\"${shape.constraint}\"")
                        "${shape.constraint} $label".takeIf { if (accepted) refused != null else !byCheck }
                    }
                }
            wrong shouldBe emptyList()
            ACCOUNT_SHAPES.sumOf { it.cases().size } shouldBe ACCOUNT_CASES
        }
    }

    /** One CHECK of [table], alone on a copy of its columns with no other constraint, so only it can refuse a row. */
    private fun Connection.isolatedCheck(
        table: String,
        constraint: String,
    ): String {
        val copy = "account_$table"
        createStatement().use { stmt ->
            val definition =
                stmt
                    .executeQuery(
                        "SELECT pg_get_constraintdef(oid) FROM pg_constraint " +
                            "WHERE conrelid = 'public.$table'::regclass AND conname = '$constraint'",
                    ).use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
                    .single()
            stmt.execute("DROP TABLE IF EXISTS $copy")
            stmt.execute("CREATE TEMP TABLE $copy AS SELECT * FROM public.$table WITH NO DATA")
            stmt.execute("ALTER TABLE $copy ADD CONSTRAINT $constraint $definition")
        }
        commit()
        return copy
    }

    private fun insertInto(
        table: String,
        columns: Map<String, String>,
    ): String = "INSERT INTO $table (${columns.keys.joinToString()}) VALUES (${columns.values.joinToString()})"

    /**
     * One row shape of a V81 table whose CHECK decides the sign-in account (#1239 round 3): [person] is the shape's other
     * columns when it pins a person's sign-in, [nobody] the shapes that pin no person. [bounded] says the CHECK also holds the
     * lower bounds of the two epochs.
     */
    private class AccountShape(
        val table: String,
        val constraint: String,
        val person: List<Map<String, String>>,
        val nobody: List<Map<String, String>>,
        val bounded: Boolean,
    ) {
        fun cases(): List<Triple<String, Map<String, String>, Boolean>> =
            person.flatMapIndexed { i, base ->
                listOf(
                    Triple("person $i with a factor epoch", base + account("1", "NULL"), true),
                    Triple("person $i with a revocation epoch", base + account("NULL", "0"), true),
                    Triple("person $i with both", base + account("1", "0"), false),
                    Triple("person $i with neither", base + account("NULL", "NULL"), false),
                ) +
                    if (bounded) {
                        listOf(
                            Triple("person $i with factor epoch 0", base + account("0", "NULL"), false),
                            Triple("person $i with revocation epoch -1", base + account("NULL", "-1"), false),
                        )
                    } else {
                        emptyList()
                    }
            } +
                nobody.flatMapIndexed { i, base ->
                    listOf(
                        Triple("nobody $i with no account", base + account("NULL", "NULL"), true),
                        Triple("nobody $i with a stray factor epoch", base + account("1", "NULL"), false),
                        Triple("nobody $i with a stray revocation epoch", base + account("NULL", "0"), false),
                    )
                }

        private fun account(
            factor: String,
            revocation: String,
        ) = mapOf("factor_epoch" to factor, "revocation_epoch" to revocation)
    }

    /** The three checks V81 rewrote, alone on a copy of the table: no older constraint can answer first. */
    private fun Connection.isolatedProofChecks(): String {
        createStatement().use { stmt ->
            stmt.execute("CREATE TEMP TABLE proof_checks (LIKE public.write_transitions)")
            val definitions =
                stmt
                    .executeQuery(
                        "SELECT conname, pg_get_constraintdef(oid) FROM pg_constraint " +
                            "WHERE conrelid = 'public.write_transitions'::regclass AND conname IN " +
                            "('$PROOF_KIND', '$PROOF_DIGEST', '$PROOF_EXPIRY')",
                    ).use { rs -> buildList { while (rs.next()) add(rs.getString(1) to rs.getString(2)) } }
            definitions.size shouldBe 3
            definitions.forEach { (name, check) -> stmt.execute("ALTER TABLE proof_checks ADD CONSTRAINT $name $check") }
        }
        commit()
        return "proof_checks"
    }

    /** Why the database refuses [sql], or null when it takes it; nothing stays either way. */
    private fun Connection.refusal(sql: String): String? =
        try {
            createStatement().use { it.executeUpdate(sql) shouldBe 1 }
            null
        } catch (e: SQLException) {
            e.message.orEmpty()
        } finally {
            rollback()
        }

    /** What every shape refuses when exactly one thing of it changes. */
    private fun variationsOf(
        label: String,
        row: OauthInternalRow,
    ): List<Triple<String, String, OauthInternalRow>> {
        val system = label.startsWith("system")
        val other = if (system) "business" else "system"
        val columns =
            mapOf(
                "other executor" to row.executedBy("oauth-closure-$other"),
                "foreign executor" to row.executedBy("other-maintenance"),
                "other scope" to row.withText("scope", other),
                "other namespace" to row.withText("namespace", "$other:1").withText("authority_namespace", "$other:1"),
                "unknown kind" to row.withText("target_ref", "oauth:synthetic"),
                "unknown kind with an id" to row.withText("target_ref", "oauth:session:${OauthInternalRow.ID}"),
                "text after the target" to row.with("target_ref", "'oauth:code_child:${OauthInternalRow.ID}' || chr(10)"),
                "sid" to row.with("sid", "gen_random_uuid()"),
                "actor" to row.withText("actor_id", "someone"),
                "tenant" to row.withText("tenant_id", "t-1"),
                "workspace" to row.withText("workspace_id", "ws-1"),
                "human caller" to row.withText("caller_kind", "human"),
                "client that is not the executor" to row.withText("client_id", "c"),
                "null authority id" to row.with("authority_id", "NULL"),
                "null authority kind" to row.with("authority_kind", "NULL"),
                "null authority namespace" to row.with("authority_namespace", "NULL"),
                "binding that only contains the key" to
                    row.withText("authority_kind", "binding").withText("authority_id", "x|18:issuer-signing-key|y"),
                "authority of another id" to
                    row.with("authority_id", "replace(${row.authorityId()}, '${OauthInternalRow.ID}', '${OauthInternalRow.OTHER_ID}')"),
            )
        return columns.map { (name, varied) -> Triple("$label: $name", PROOF_KIND, varied) } +
            Triple("$label: proof digest", PROOF_DIGEST, row.with("proof_digest", "sha256('proof')")) +
            Triple("$label: proof expiry", PROOF_EXPIRY, row.with("proof_expires_at", "now() + INTERVAL '4 minutes'"))
    }

    /** What only one side or one kind can get wrong, and the row the first rehearsal stored. */
    private fun sideVariations(): List<Triple<String, String, OauthInternalRow>> {
        val id = OauthInternalRow.ID
        val exact = OauthInternalRow.EXACT
        val systemKey = exact.getValue("system signing key")
        val businessKey = exact.getValue("business signing key")
        return mapOf(
            "business originating action" to OauthInternalRow.family("business", "origin_authority", "oauth-action"),
            "synthetic target of a family" to
                exact.getValue("system code child").withText("target_ref", "oauth:synthetic"),
            "upper-case id" to
                exact
                    .getValue("system code child")
                    .withText("target_ref", "oauth:code_child:${id.uppercase()}")
                    .withText("authority_id", "oauth-family:${id.uppercase()}"),
            "prefix of another kind" to exact.getValue("system service").withText("authority_id", "oauth-consent:$id"),
            "system key with the business prefix" to systemKey.withText("target_ref", "oauth:signing_key:business-$id"),
            "business key with the system prefix" to businessKey.withText("target_ref", "oauth:signing_key:system-$id"),
            "system key with the business token type" to
                systemKey.withText("authority_id", "18:issuer-signing-key|15:dp-business+jwt|43:system-$id"),
            "business key with the system token type" to
                businessKey.withText("authority_id", "18:issuer-signing-key|13:dp-system+jwt|45:business-$id"),
            "key with a wrong length" to systemKey.withText("authority_id", "18:issuer-signing-key|13:dp-system+jwt|44:system-$id"),
            "key removed as a grant" to systemKey.withText("action", "grant.remove").withText("authority_kind", "grant"),
        ).map { (name, row) -> Triple(name, PROOF_KIND, row) }
    }

    @Test
    fun `V74 binds an execution to one stored content, refuses a foreign locator and leaves older rows unmarked`() {
        query(
            "SELECT is_nullable || '|' || column_default FROM information_schema.columns WHERE table_schema = 'public' " +
                "AND table_name = 'pipeline_executions' AND column_name = 'result_reference_required'",
        ) { it.getString(1) } shouldContainExactly listOf("NO|false")
        query(
            "SELECT confrelid::regclass::text || ':' || confdeltype::text FROM pg_constraint " +
                "WHERE conrelid = 'execution_result_references'::regclass AND contype = 'f'",
        ) { it.getString(1) } shouldContainExactly listOf("pipeline_executions:c")
        query("SELECT count(*) FROM pg_trigger WHERE tgrelid = 'execution_result_references'::regclass AND NOT tgisinternal") {
            it.getLong(1)
        } shouldContainExactly listOf(0L)

        val fill = UUID.randomUUID()
        val digest = "a1".repeat(32)
        val shared = "'REUSABLE', 'dp:cache:{$digest}:$fill'"
        assertSqlChecks(
            violations =
                listOf(
                    // Another execution's content, a fill of another id, a digest that is not 64 lower-case hex digits,
                    // and an unbraced digest: a binding never points at anything but its own id or the fill it names.
                    "chk_execution_result_references_locator" to
                        referenceRow("'EXECUTION_SPECIFIC', 'dp:result:${UUID.randomUUID()}'", "NULL"),
                    "chk_execution_result_references_locator" to referenceRow(shared, "'${UUID.randomUUID()}'"),
                    "chk_execution_result_references_locator" to referenceRow(shared, "NULL"),
                    "chk_execution_result_references_locator" to
                        referenceRow("'REUSABLE', 'dp:cache:{${digest.uppercase()}}:$fill'", "'$fill'"),
                    "chk_execution_result_references_locator" to
                        referenceRow("'REUSABLE', 'dp:cache:$digest:$fill'", "'$fill'"),
                    "chk_execution_result_references_audience" to referenceRow(shared, "'$fill'", audience = "anyone"),
                    "chk_execution_result_references_nonblank" to referenceRow(shared, "'$fill'", route = " "),
                    "chk_execution_result_references_version" to referenceRow(shared, "'$fill'", version = -1),
                    "chk_execution_result_references_json" to referenceRow(shared, "'$fill'", scope = "[]"),
                ),
            accepted = emptyList(),
        )
        // Valid in every CHECK, so the refusals above are theirs: only the missing execution stops this row.
        dataSource.connection.use { conn ->
            conn.createStatement().use { stmt ->
                shouldThrow<SQLException> { stmt.execute(referenceRow(shared, "'$fill'")) }.message.orEmpty() shouldContain
                    "execution_result_references_execution_id_fkey"
            }
        }
        // V74 chk_executions_result_access_json: non-object JSONB payloads are refused on pipeline_executions.
        assertSqlChecks(
            violations =
                listOf(
                    "chk_executions_result_access_json" to executionAccessRow("'[]'::jsonb"),
                    "chk_executions_result_access_json" to executionAccessRow("'\"str\"'::jsonb"),
                ),
            accepted = emptyList(),
        )
    }

    @Test
    fun `V75 records one computation per shared result and keeps what must outlive it`() {
        query(
            "SELECT conrelid::regclass::text || ' -> ' || confrelid::regclass::text || ':' || confdeltype::text FROM pg_constraint " +
                "WHERE conrelid::regclass::text IN ('${V75_TABLES.joinToString("', '")}') AND contype = 'f' ORDER BY 1",
        ) { it.getString(1) } shouldContainExactly
            listOf(
                "result_purge_targets -> result_fill_attempts:r",
                "result_waiters -> pipeline_executions:c",
                "result_waiters -> result_fill_attempts:r",
            )
        query(
            "SELECT count(*) FROM pg_trigger WHERE NOT tgisinternal " +
                "AND tgrelid::regclass::text IN ('${V75_TABLES.joinToString("', '")}')",
        ) { it.getLong(1) } shouldContainExactly listOf(0L)
        assertWaiterGenerationColumn()

        assertSqlChecks(
            violations =
                listOf(
                    "chk_result_restore_state_singleton" to restoreRow(singleton = false),
                    "chk_result_restore_state_epoch" to restoreRow(epoch = 0),
                    "chk_result_restore_state_mode" to restoreRow(mode = "OPEN"),
                    "chk_result_fill_heads_digest_len" to
                        "INSERT INTO public.result_fill_heads (restore_epoch, digest) VALUES (1, decode('ab', 'hex'))",
                    "chk_result_fill_attempts_hash_len" to attemptRow(scope = "decode('ab', 'hex')"),
                    "chk_result_fill_attempts_counters" to attemptRow(fence = 0),
                    "chk_result_fill_attempts_lease" to attemptRow(lease = "now() + interval '1 hour'"),
                    "chk_result_fill_attempts_retry" to attemptRow(retry = 2),
                    "chk_result_fill_attempts_state" to attemptRow(state = "DONE"),
                    // Publication commits the expiry, and nothing before or instead of it has one.
                    "chk_result_fill_attempts_expiry" to attemptRow(state = "PUBLISHING"),
                    "chk_result_fill_attempts_expiry" to attemptRow(expires = "now()"),
                    "chk_result_fill_attempts_failure" to attemptRow(state = "FAILED"),
                    "chk_result_fill_attempts_failure" to attemptRow(state = "FAILED", failure = "'free text, and more'"),
                    "chk_result_purge_targets_hash_len" to
                        "INSERT INTO public.result_purge_targets VALUES " +
                        "(gen_random_uuid(), decode('ab', 'hex'), gen_random_uuid(), gen_random_uuid(), now())",
                    "chk_result_purge_markers_reason" to
                        "INSERT INTO public.result_purge_markers VALUES (gen_random_uuid(), 1, now(), now(), 'BECAUSE')",
                    "chk_result_waiters_generation" to waiterRow(generation = 0),
                    "result_waiters_execution_id_fkey" to waiterRow(generation = 1),
                ),
            accepted =
                listOf(
                    attemptRow(),
                    attemptRow(fence = 2, state = "SUCCEEDED", expires = "now()"),
                    attemptRow(fence = 3, state = "FAILED", failure = "'result.storage_unavailable:abandoned'"),
                ),
        )
        dataSource.connection.use { conn ->
            conn.autoCommit = false
            conn.createStatement().use { it.executeUpdate(attemptRow()) }
            conn.createStatement().use { stmt ->
                shouldThrow<SQLException> { stmt.execute(attemptRow(fence = 2)) }.message.orEmpty() shouldContain
                    "uq_result_fill_attempts_active"
            }
            conn.rollback()
        }
    }

    private fun assertWaiterGenerationColumn() {
        query(
            "SELECT data_type, is_nullable FROM information_schema.columns WHERE table_schema = 'public' " +
                "AND table_name = 'result_waiters' AND column_name = 'min_eviction_generation'",
        ) { it.getString("data_type") to it.getString("is_nullable") } shouldContainExactly listOf("bigint" to "NO")
    }

    private fun waiterRow(generation: Long): String =
        """
        INSERT INTO public.result_waiters
            (execution_id, attempt_id, min_eviction_generation, original_context_json, deadline, heartbeat_at, retain_until)
        VALUES (gen_random_uuid(), gen_random_uuid(), $generation, '{}', now(), now(), now())
        """.trimIndent()

    private fun restoreRow(
        singleton: Boolean = true,
        epoch: Int = 1,
        mode: String = "READY",
    ) = "INSERT INTO public.result_restore_state (singleton, installation_id, restore_epoch, namespace_id, mode) VALUES " +
        "($singleton, gen_random_uuid(), $epoch, gen_random_uuid(), '$mode')"

    /** One computation of the digest this test owns; every column not named is valid. */
    private fun attemptRow(
        fence: Int = 1,
        state: String = "PRODUCING",
        scope: String = "decode(repeat('cd', 32), 'hex')",
        lease: String = "now()",
        retry: Int = 0,
        expires: String = "NULL",
        failure: String = "NULL",
    ) = "INSERT INTO public.result_fill_attempts (attempt_id, restore_epoch, namespace_id, digest, workspace_id, scope_hash, fill_id, " +
        "fence, eviction_generation, owner_id, lease_until, deadline, retry_count, state, expires_at, failure_code, retain_until) " +
        "VALUES (gen_random_uuid(), 1, gen_random_uuid(), decode(repeat('75', 32), 'hex'), gen_random_uuid(), $scope, " +
        "gen_random_uuid(), $fence, 1, gen_random_uuid(), $lease, now() + interval '1 minute', $retry, '$state', $expires, " +
        "$failure, now())"

    private fun executionAccessRow(accessJson: String): String =
        "INSERT INTO public.pipeline_executions (execution_id, root_execution_id, pipeline_id, pipeline_version, status, " +
            "parameters_json, executed_by, triggered_via, started_at, result_access_json) VALUES " +
            "(gen_random_uuid(), gen_random_uuid(), gen_random_uuid(), 1, 'RUNNING', '{}'::jsonb, gen_random_uuid(), " +
            "'ENDPOINT', now(), $accessJson)"

    private fun referenceRow(
        kindAndLocator: String,
        fillId: String,
        audience: String = "endpoint",
        route: String = "/orders/{id}",
        version: Int = 1,
        scope: String = "{}",
    ): String =
        "INSERT INTO public.execution_result_references (execution_id, kind, locator, fill_id, caller_id, actor_id, workspace_id, " +
            "audience, method, normalized_route, operation_id, operation_version, resource_json, scope_json, revisions_json, " +
            "attribution_json, expires_at) VALUES (gen_random_uuid(), $kindAndLocator, $fillId, gen_random_uuid(), " +
            "gen_random_uuid(), gen_random_uuid(), '$audience', 'GET', '$route', 'op', $version, '{}', '$scope', '{}', '{}', now())"

    /** One `write_transitions` row as V73's CHECKs see it; every column not named here is valid. */
    private data class V73Row(
        val action: String,
        val namespace: String,
        val scope: String,
        val proofKind: String,
        val state: String = "pending",
        val activeRevision: Int = 1,
        val completedAt: String = "NULL",
        val authorityNamespace: String? = null,
        val authorityKind: String = "principal",
        val tenantId: String? = null,
        val workspaceId: String? = null,
    ) {
        fun insert(): String {
            val digests = List(4) { "sha256(gen_random_uuid()::text::bytea)" }.joinToString(", ")
            val authority = authorityNamespace?.let { "'$it', '$authorityKind', 'p-1'" } ?: "NULL, NULL, NULL"
            val tenant = tenantId?.let { "'$it'" } ?: "NULL"
            val workspace = workspaceId?.let { "'$it'" } ?: "NULL"
            return "INSERT INTO public.write_transitions (transition_id, caller_kind, caller_id, client_id, subject_id, action, " +
                "namespace, scope, tenant_id, workspace_id, target_ref, sid, target_pins_json, command_id, command_digest, " +
                "original_proof_digest, proof_digest, proof_kind, proof_expires_at, expected_revision, pending_revision, " +
                "active_revision, state, created_at, completed_at, authority_namespace, authority_kind, authority_id) VALUES " +
                "(gen_random_uuid(), 'human', 'u', 'c', 'u', '$action', '$namespace', '$scope', $tenant, $workspace, 't', " +
                "gen_random_uuid(), jsonb_build_object('v', '1', 'action', '$action'), $digests, '$proofKind', " +
                "now() + INTERVAL '4 minutes', 1, 2, $activeRevision, '$state', now(), $completedAt, $authority)"
        }
    }

    private fun adminTransition(
        namespace: String,
        scope: String,
        authorityNamespace: String?,
        authorityKind: String = "principal",
        tenantId: String? = null,
        workspaceId: String? = null,
    ): String =
        V73Row(
            action = "authority.invalidate",
            namespace = namespace,
            scope = scope,
            proofKind = "admin",
            authorityNamespace = authorityNamespace,
            authorityKind = authorityKind,
            tenantId = tenantId,
            workspaceId = workspaceId,
        ).insert()

    @Test
    fun `V8 adds the typed-template column and relaxes dialect to nullable`() {
        // template-hierarchy-design §5.1 (046): `type` is NOT NULL backfilled 'sql' — every
        // pre-V8 template is SQL by construction, so the default IS the truthful value — and
        // `dialect` becomes nullable, because an `html` template declares none. The pairing
        // (sql ⇔ dialect present, html ⇔ dialect null) is enforced by chk_type_dialect,
        // asserted by name in the CHECK-constraint set above and by shape in the templates
        // module's TypedTemplatesMigrationTest.
        val columns =
            query(
                """
                SELECT column_name || '|' || is_nullable || '|' || COALESCE(column_default, 'NONE')
                  FROM information_schema.columns
                 WHERE table_schema = 'public' AND table_name = 'template_versions'
                   AND column_name IN ('type', 'dialect')
                 ORDER BY 1
                """.trimIndent(),
            ) { it.getString(1) }

        columns shouldContainExactly
            listOf(
                "dialect|YES|NONE",
                "type|NO|'sql'::text",
            )
    }

    @Test
    @Suppress("LongMethod") // the inventory IS the assertion: one line per table of metadata-db §4 (64 after #1043)
    fun `creates exactly the metadata tables listed in metadata-db §4`() {
        val tables =
            query(
                """
                SELECT tablename FROM pg_tables
                WHERE schemaname = 'public' AND tablename <> 'flyway_schema_history'
                ORDER BY tablename
                """.trimIndent(),
            ) { it.getString(1) }

        // In-any-order for the same collation reason as the index assertion below.
        tables shouldContainExactlyInAnyOrder
            listOf(
                "pages",
                "page_versions",
                "pages_source_certifications",
                "site_content_stores",
                "sites",
                "site_origins",
                "site_routes",
                "site_editor_shapes",
                "site_static_sizes",
                "site_assets",
                "site_release_assets",
                "site_exposure_grants",
                "site_continuity",
                "site_operations",
                "shapes",
                "shape_versions",
                "api_keys",
                "audit_log",
                // #1293 (V77) — shared identity provider registry, versions, commands and audit (metadata-db §4.85–§4.89).
                "auth_provider_versions",
                "auth_providers",
                "auth_registry_audit",
                "auth_registry_commands",
                "auth_registry_state",
                // #1337 (V78) — shared login directory, provider namespaces, readiness, inventory, legacy registrations and audit
                // (metadata-db §4.90–§4.95).
                "auth_directory_audit",
                "auth_directory_inventory",
                "auth_directory_legacy_registrations",
                "auth_directory_readiness",
                "auth_identities",
                "auth_identity_bindings",
                "auth_provider_namespaces",
                // #1338 (V79) — exact System entry approvals and System entry bindings (metadata-db §4.96–§4.97).
                "auth_entry_approvals",
                "auth_system_entries",
                // #1239 (V81) — OAuth clients, attempts, codes, grants and issuer keys (metadata-db §4.104).
                "oauth_assertion_ids",
                "oauth_attempts",
                "oauth_codes",
                "oauth_families",
                "oauth_grant_authorities",
                "oauth_grants",
                "oauth_issuer_key_commands",
                "oauth_revocation_targets",
                "oauth_revocations",
                "oauth_signing_keys",
                "oauth_system_admissions",
                "oauth_system_ceremonies",
                "oauth_system_clients",
                "oauth_system_delegation_keys",
                "oauth_system_origin_authorities",
                "oauth_system_service_keys",
                "oauth_system_services",
                "oauth_write_provenance",
                "system_config_audit",
                "system_config_commands",
                "system_config_instances",
                "system_config_revisions",
                "system_config_settings",
                "system_config_state",
                "datasource_workspaces",
                "datasources",
                // 074 (V11) — the published-endpoint registry and its key bindings.
                "endpoint_key_bindings",
                // L5 (#367, V45) — the `dashboard` key's folder bindings (§4.36).
                "dashboard_key_bindings",
                "execution_events",
                // #1043 (V68) — runtime capture: windows, private values, closing summaries (metadata-db §4.62–§4.64).
                "execution_capture_runs",
                "execution_capture_sessions",
                "execution_capture_values",
                // #1288 (V74) — which stored content an execution's caller result is (metadata-db §4.74).
                "execution_result_references",
                // #785 (V53) — Iceberg's JdbcCatalog tables, owned by Flyway (metadata-db §4.43–§4.44).
                "iceberg_namespace_properties",
                "iceberg_tables",
                // #778 (V52) — the lake reference index (metadata-db §4.41–§4.42).
                "lake_reference_scans",
                "lake_table_references",
                // 089 §A (V15) — the dp-lake catalog.
                "lake_tables",
                // #785 (V53) — the managed lake's mode row, leases and revision log (metadata-db §4.45–§4.47).
                "lake_control",
                "lake_leases",
                "lake_table_revisions",
                // #798 (V54) — managed table definitions and their projection (metadata-db §4.48–§4.51).
                "lake_namespaces",
                "lake_tables_managed",
                "lake_table_definition_versions",
                "lake_column_semantics",
                // #1237 (V71) — management member MFA tables (metadata-db §5A, §8.7).
                "member_authenticators",
                "member_mfa_challenges",
                "member_mfa_enrollment_authorizations",
                "lake_deliveries",
                "lake_delivery_attempts",
                // #957 (V60) — the maintenance run rows (metadata-db §4.55).
                "lake_maintenance_runs",
                // #956 (V61) — lake maintenance profiles (metadata-db §4.56).
                "lake_profiles",
                // #959 (V63) — the planner's measurements, daily usage and its one plan row (metadata-db §4.57–§4.59).
                "lake_table_measurements",
                "lake_storage_usage",
                "lake_maintenance_plan",
                // #964 (V64) — the latest storage breakdown per table (metadata-db §4.60).
                "lake_storage_inventory",
                // 118 (V25) — the learned semantic layer.
                "learned_facts",
                // 137 (V27) — the mail claim rows.
                "mail_sends",
                // #194 (V39) — the parameter engine's sets and their versions (metadata-db §4.26/§4.27).
                "parameter_set_versions",
                "parameter_sets",
                // #376 (V48) — the parameter-set evaluation history (metadata-db §4.37/§4.38).
                "parameter_evaluation_queries",
                "parameter_evaluations",
                // #10 L1a (V42) — the two artifact families and the test evidence (metadata-db §4.28–§4.33).
                // #10 L2 (V43) — a dashboard's refreshes and their execution links (§4.34–§4.35).
                "dashboard_refresh_executions",
                "dashboard_refreshes",
                "dashboard_versions",
                "dashboards",
                "visualization_test_runs",
                "visualization_test_screenshots",
                "visualization_versions",
                "visualizations",
                // #9 (V38) — the scheduler: db-scheduler's queue, the schedules, their runs and the runs' trail.
                "scheduled_tasks",
                // #442b (V51) — the notification outbox (metadata-db §4.39–§4.40).
                "schedule_notification_deliveries",
                "schedule_notification_events",
                "schedule_run_events",
                "schedule_runs",
                "schedules",
                // 140 (V28) — the release check run history.
                "pipeline_check_runs",
                "pipeline_executions",
                "pipeline_versions",
                "pipelines",
                // #1291 (V76) — durable promotion transport, receipts and inert staged versions (metadata-db §4.81–§4.84).
                "promotion_receipt",
                "promotion_receive",
                "promotion_send",
                "promotion_staged_version",
                // #786 (V58) — one row per API version, the exact pipeline pin (metadata-db §4.13a).
                "published_endpoint_versions",
                "published_endpoints",
                // #1039 (V67) — one row per admitted published mutation: its reservation and origin (metadata-db §4.61).
                "published_mutation_reservations",
                // #1289 (V75) — coordinated result fills and their recovery (metadata-db §4.75–§4.80).
                "result_fill_attempts",
                "result_fill_heads",
                "result_purge_markers",
                "result_purge_targets",
                "result_restore_state",
                "result_waiters",
                // 7e (V36) — a transform version's cited facts (metadata-db §4.21).
                "template_implements",
                "template_versions",
                "templates",
                "users",
                "workspace_invitations",
                "workspace_members",
                "workspaces",
                // #1285 (V72) — write admission and revocation fences (metadata-db §4.65–§4.67, §5A environment-local).
                "write_admission_fences",
                "write_admissions",
                "write_fences",
                // #1286 (V73) — write recovery and access transitions (metadata-db §4.68–§4.73, §5A environment-local).
                "write_hold_permits",
                "write_recovery_work",
                "write_restore_holds",
                "write_transition_decisions",
                "write_transition_fences",
                "write_transitions",
            )
    }

    @Test
    @Suppress("LongMethod") // the inventory IS the assertion; splitting it hides what is asserted
    fun `creates exactly the indexes of metadata-db §5 and no others`() {
        // The negative half matters most: §5 deliberately does NOT create
        // idx_events_execution (duplicate of the uq_events_execution_event
        // constraint index on the highest-volume table) and does NOT create
        // uq_users_email (a UNIQUE constraint, whose index Postgres names itself).
        // An extra CREATE INDEX here is a silent write-amplification regression,
        // which is why this asserts the exact set. V4 replaced the implicit
        // pipelines_name_key with the explicitly named uq_pipelines_workspace_name
        // (per-workspace uniqueness) and re-keyed the templates PK onto the surrogate.
        val indexes =
            query(
                """
                SELECT tablename || '.' || indexname FROM pg_indexes
                WHERE schemaname = 'public' AND tablename <> 'flyway_schema_history'
                ORDER BY 1
                """.trimIndent(),
            ) { it.getString(1) }

        // In-any-order, deliberately. The CONTENT is the contract — "exactly these indexes and
        // no others" — and the ORDER is Postgres's `en_US.UTF-8` collation, which does not
        // sort `_` where codepoint order would: `datasource_workspaces` versus `datasources`
        // lands differently in the database than in a Kotlin list literal. Asserting the order
        // too would make this guard fail for a reason that has nothing to do with indexes,
        // which is the collation trap this project has already paid for once.
        indexes shouldContainExactlyInAnyOrder
            listOf(
                "pages.pk_pages",
                "pages.uq_pages_workspace_name",
                "pages.uq_pages_workspace_id",
                "shapes.pk_shapes",
                "shapes.uq_shapes_workspace_name",
                "shapes.uq_shapes_workspace_id",
                "shape_versions.pk_shape_versions",
                "shape_versions.uq_shape_versions_scope",
                "shape_versions.uq_shape_versions_draft",
                "page_versions.pk_page_versions",
                "page_versions.uq_page_versions_scope",
                "page_versions.uq_page_versions_draft",
                "pages_source_certifications.pages_source_certifications_pkey",
                "site_assets.site_assets_pkey",
                "site_content_stores.site_content_stores_binding_id_key",
                "site_content_stores.site_content_stores_database_identity_schema_name_key",
                "site_content_stores.site_content_stores_pkey",
                "site_content_stores.site_content_stores_workspace_id_binding_id_key",
                "site_continuity.site_continuity_pkey",
                "site_editor_shapes.site_editor_shapes_pkey",
                "site_exposure_grants.site_exposure_grants_pkey",
                "site_operations.site_operations_pkey",
                "site_operations.site_operations_workspace_id_reserved_sequence_key",
                "site_origins.idx_site_origins_site",
                "site_origins.site_origins_pkey",
                "site_release_assets.uq_site_release_assets_owner",
                "site_routes.idx_site_routes_page",
                "site_routes.site_routes_pkey",
                "site_routes.site_routes_site_id_page_id_exposed_version_key",
                "site_routes.uq_site_routes_active",
                "site_static_sizes.site_static_sizes_pkey",
                "sites.sites_pkey",
                "sites.sites_workspace_id_id_key",
                "sites.sites_workspace_id_name_key",
                "api_keys.api_keys_pkey",
                // #1239 (V81) — OAuth clients, attempts, codes, grants and issuer keys (metadata-db §4.104, §5).
                "oauth_assertion_ids.idx_oauth_assertion_ids_expiry",
                "oauth_assertion_ids.pk_oauth_assertion_ids",
                "oauth_attempts.idx_oauth_attempts_challenge",
                "oauth_attempts.idx_oauth_attempts_client",
                "oauth_attempts.idx_oauth_attempts_expiry",
                "oauth_attempts.idx_oauth_attempts_member",
                "oauth_attempts.pk_oauth_attempts",
                "oauth_attempts.uq_oauth_attempts_locator",
                "oauth_codes.idx_oauth_codes_attempt",
                "oauth_codes.idx_oauth_codes_ceremony",
                "oauth_codes.idx_oauth_codes_client",
                "oauth_codes.idx_oauth_codes_expiry",
                "oauth_codes.idx_oauth_codes_family",
                "oauth_codes.idx_oauth_codes_member",
                "oauth_codes.pk_oauth_codes",
                "oauth_codes.uq_oauth_codes_digest",
                "oauth_codes.uq_oauth_codes_minted_family",
                "oauth_families.idx_oauth_families_authority",
                "oauth_families.idx_oauth_families_backend",
                "oauth_families.idx_oauth_families_ceremony",
                "oauth_families.idx_oauth_families_client",
                "oauth_families.idx_oauth_families_subject",
                "oauth_families.pk_oauth_families",
                "oauth_families.uq_oauth_families_authorization",
                "oauth_grant_authorities.idx_oauth_grant_authorities_authority",
                "oauth_grant_authorities.pk_oauth_grant_authorities",
                "oauth_grants.idx_oauth_grants_ceremony",
                "oauth_grants.idx_oauth_grants_client",
                "oauth_grants.idx_oauth_grants_expiry",
                "oauth_grants.idx_oauth_grants_family",
                "oauth_grants.idx_oauth_grants_parent",
                "oauth_grants.idx_oauth_grants_signing_key",
                "oauth_grants.idx_oauth_grants_subject",
                "oauth_grants.pk_oauth_grants",
                "oauth_grants.uq_oauth_grants_code",
                "oauth_issuer_key_commands.idx_oauth_issuer_key_commands_pending",
                "oauth_issuer_key_commands.pk_oauth_issuer_key_commands",
                "oauth_issuer_key_commands.uq_oauth_issuer_key_commands_revocation",
                "oauth_revocation_targets.idx_oauth_revocation_targets_target",
                "oauth_revocation_targets.pk_oauth_revocation_targets",
                "oauth_revocation_targets.uq_oauth_revocation_targets_transition",
                "oauth_revocations.idx_oauth_revocations_ceremony",
                "oauth_revocations.idx_oauth_revocations_due",
                "oauth_revocations.idx_oauth_revocations_subject",
                "oauth_revocations.pk_oauth_revocations",
                "oauth_revocations.uq_oauth_revocations_command",
                "oauth_signing_keys.pk_oauth_signing_keys",
                "oauth_signing_keys.uq_oauth_signing_keys_kid",
                "oauth_signing_keys.uq_oauth_signing_keys_one_signing",
                "oauth_system_admissions.idx_oauth_system_admissions_subject",
                "oauth_system_admissions.idx_oauth_system_admissions_workspace",
                "oauth_system_admissions.pk_oauth_system_admissions",
                "oauth_system_admissions.uq_oauth_system_admissions_live_system",
                "oauth_system_admissions.uq_oauth_system_admissions_live_workspace",
                "oauth_system_ceremonies.idx_oauth_system_ceremonies_expiry",
                "oauth_system_ceremonies.idx_oauth_system_ceremonies_member",
                "oauth_system_ceremonies.pk_oauth_system_ceremonies",
                "oauth_system_ceremonies.uq_oauth_system_ceremonies_receipt",
                "oauth_system_clients.idx_oauth_system_clients_owner",
                "oauth_system_clients.pk_oauth_system_clients",
                "oauth_system_clients.uq_oauth_system_clients_id_kind",
                "oauth_system_delegation_keys.pk_oauth_system_delegation_keys",
                "oauth_system_delegation_keys.uq_oauth_system_delegation_keys_kid",
                "oauth_system_origin_authorities.idx_oauth_system_origin_authorities_client",
                "oauth_system_origin_authorities.idx_oauth_system_origin_authorities_member",
                "oauth_system_origin_authorities.pk_oauth_system_origin_authorities",
                "oauth_system_origin_authorities.uq_oauth_system_origin_authorities_tuple",
                "oauth_system_service_keys.pk_oauth_system_service_keys",
                "oauth_system_service_keys.uq_oauth_system_service_keys_kid",
                "oauth_system_services.pk_oauth_system_services",
                "oauth_system_services.uq_oauth_system_services_client",
                "oauth_system_services.uq_oauth_system_services_user",
                "oauth_write_provenance.idx_oauth_write_provenance_grant",
                "oauth_write_provenance.pk_oauth_write_provenance",
                "users.uq_users_id_kind",
                "system_config_audit.pk_system_config_audit",
                "system_config_commands.pk_system_config_commands",
                "system_config_instances.idx_system_config_instances_prune",
                "system_config_instances.pk_system_config_instances",
                "system_config_revisions.pk_system_config_revisions",
                "system_config_settings.pk_system_config_settings",
                "system_config_state.pk_system_config_state",
                // Keys v2 (V37, A18): live `(workspace_id, name)` is unique — the mint's V31
                // index is gone with the login mint.
                "api_keys.uq_api_keys_live_workspace_name",
                // 215b (V34): the keys a person CREATED, now that user_id names a key's identity.
                "api_keys.idx_api_keys_created_by",
                "api_keys.idx_api_keys_endpoint_kind",
                "api_keys.idx_api_keys_expires",
                "api_keys.idx_api_keys_user",
                "audit_log.audit_log_pkey",
                "audit_log.idx_audit_event",
                "audit_log.idx_audit_timestamp",
                "audit_log.idx_audit_user",
                // #1293 (V77) — shared identity provider registry indexes and unique constraints (metadata-db §5).
                "auth_provider_versions.pk_auth_provider_versions",
                "auth_providers.idx_auth_providers_state",
                "auth_providers.idx_auth_providers_system_enabled",
                "auth_providers.pk_auth_providers",
                "auth_providers.uq_auth_providers_id_issuer",
                "auth_providers.uq_auth_providers_id_issuer_protocol",
                "auth_providers.uq_auth_providers_id_protocol",
                "auth_providers.uq_auth_providers_oidc_issuer",
                "auth_providers.uq_auth_providers_registration_id",
                // #1338 (V79): approvals, System entries and the approval named on registry audit (metadata-db §5).
                "auth_entry_approvals.pk_auth_entry_approvals",
                "auth_entry_approvals.uq_auth_entry_approvals_tuple",
                "auth_entry_approvals.uq_auth_entry_approvals_live_browser",
                "auth_entry_approvals.uq_auth_entry_approvals_live_native",
                "auth_entry_approvals.idx_auth_entry_approvals_provider",
                "auth_system_entries.pk_auth_system_entries",
                "auth_system_entries.uq_auth_system_entries_live",
                "auth_system_entries.idx_auth_system_entries_client",
                "auth_system_entries.idx_auth_system_entries_approval",
                "auth_registry_audit.idx_auth_registry_audit_approval",
                "auth_registry_audit.idx_auth_registry_audit_correlation",
                "auth_registry_audit.idx_auth_registry_audit_created",
                "auth_registry_audit.idx_auth_registry_audit_provider",
                "auth_registry_audit.pk_auth_registry_audit",
                "auth_registry_commands.idx_auth_registry_commands_actor",
                "auth_registry_commands.idx_auth_registry_commands_transition",
                "auth_registry_commands.pk_auth_registry_commands",
                "auth_registry_commands.uq_auth_registry_commands_key",
                "auth_registry_state.pk_auth_registry_state",
                // #1337 (V78) — shared login directory indexes and unique constraints (metadata-db §5).
                "auth_directory_audit.idx_auth_directory_audit_correlation",
                "auth_directory_audit.idx_auth_directory_audit_created",
                "auth_directory_audit.pk_auth_directory_audit",
                "auth_directory_inventory.idx_auth_directory_inventory_disp",
                "auth_directory_inventory.pk_auth_directory_inventory",
                "auth_directory_legacy_registrations.pk_auth_directory_legacy_registrations",
                "auth_directory_readiness.pk_auth_directory_readiness",
                "auth_identities.idx_auth_identities_side_owner",
                "auth_identities.pk_auth_identities",
                "auth_identities.uq_auth_identities_email",
                "auth_identities.uq_auth_identities_id_side_owner",
                "auth_identities.uq_auth_identities_id_side_owner_email",
                "auth_identities.uq_auth_identities_system_owner",
                "auth_identity_bindings.idx_auth_identity_bindings_identity",
                "auth_identity_bindings.idx_auth_identity_bindings_provider",
                "auth_identity_bindings.idx_auth_identity_bindings_side_owner",
                "auth_identity_bindings.pk_auth_identity_bindings",
                "auth_identity_bindings.uq_auth_identity_bindings_business_ref",
                "auth_identity_bindings.uq_auth_identity_bindings_namespace_subject",
                "auth_identity_bindings.uq_auth_identity_bindings_system_active",
                "auth_provider_namespaces.idx_auth_provider_namespaces_verified_ns",
                "auth_provider_namespaces.pk_auth_provider_namespaces",
                "users.uq_users_auth_identity_id",
                "datasource_workspaces.datasource_workspaces_pkey",
                "datasource_workspaces.idx_datasource_workspaces_workspace",
                "datasources.datasources_pkey",
                "datasources.idx_datasources_active",
                // #874 (V59) — the incarnation UUID is unique across every row, live or soft-deleted.
                "datasources.uq_datasources_incarnation",
                "dashboard_key_bindings.dashboard_key_bindings_pkey",
                "dashboard_key_bindings.idx_dashboard_key_bindings_key",
                "endpoint_key_bindings.pk_endpoint_key_bindings",
                "endpoint_key_bindings.idx_endpoint_key_bindings_key",
                // #1037 (V65) — the mutation grant's entity lookup, partial on endpoint_id IS NOT NULL.
                "endpoint_key_bindings.idx_endpoint_key_bindings_endpoint",
                // #1035 (V66) — the family settlement's lookup, partial on settlement_pending.
                "pipeline_executions.idx_executions_settlement_pending",
                "execution_events.execution_events_pkey",
                "execution_events.uq_events_execution_event",
                // #1043 (V68) — the one open window per route entity and method, a route's history, the two PKs and the
                // purge's two expiry scans (metadata-db §5).
                "execution_capture_runs.execution_capture_runs_pkey",
                "execution_capture_runs.idx_execution_capture_runs_expires",
                "execution_capture_sessions.execution_capture_sessions_pkey",
                "execution_capture_sessions.idx_execution_capture_sessions_endpoint",
                "execution_capture_sessions.uq_execution_capture_sessions_open",
                "execution_capture_values.execution_capture_values_pkey",
                "execution_capture_values.idx_execution_capture_values_expires",
                // #1288 (V74) — the binding's key is its execution; the purge's expiry scan (metadata-db §5).
                "execution_result_references.execution_result_references_pkey",
                "execution_result_references.idx_execution_result_references_expiry",
                // #785 (V53) — the two catalog tables' library PKs; the control row's PK; a lease per (kind, name) and
                // release by operation; the revision log's per-table walk, per-operation lookup, one current row.
                "iceberg_namespace_properties.iceberg_namespace_properties_pkey",
                "iceberg_tables.iceberg_tables_pkey",
                "lake_control.lake_control_pkey",
                "lake_leases.idx_lake_leases_operation",
                "lake_leases.idx_lake_leases_reader_location",
                "lake_leases.lake_leases_pkey",
                "lake_table_revisions.idx_lake_table_revisions_operation",
                "lake_table_revisions.idx_lake_table_revisions_table",
                "lake_table_revisions.lake_table_revisions_pkey",
                "lake_table_revisions.uq_lake_table_revisions_current",
                // #778 (V52) — a scan's PK; a reference's PK and the by-table lookup (datasource, namespace, table).
                "lake_reference_scans.lake_reference_scans_pkey",
                "lake_table_references.idx_lake_table_references_table",
                "lake_table_references.lake_table_references_pkey",
                "lake_tables.lake_tables_pkey",
                "lake_tables.uq_lake_tables_datasource_namespace_name",
                // #1237 (V71) — management member MFA PKs, digest UNIQUEs, open partial indexes, expiry indexes, and
                // the challenge → enrollment-authorization FK index the authorization purge probes (r2 C7).
                "member_authenticators.member_authenticators_pkey",
                "member_mfa_challenges.idx_member_mfa_challenges_enrollment_auth",
                "member_mfa_challenges.idx_member_mfa_challenges_expires_at",
                "member_mfa_challenges.idx_member_mfa_challenges_member_open",
                "member_mfa_challenges.member_mfa_challenges_pkey",
                "member_mfa_challenges.uq_member_mfa_challenges_digest",
                "member_mfa_enrollment_authorizations.idx_member_mfa_enroll_auth_expires_at",
                "member_mfa_enrollment_authorizations.idx_member_mfa_enroll_auth_member_open",
                "member_mfa_enrollment_authorizations.member_mfa_enrollment_authorizations_pkey",
                "member_mfa_enrollment_authorizations.uq_member_mfa_enroll_auth_digest",
                // #798 (V54) — the four PKs, a namespace / table name each registered once, one DRAFT per table.
                "lake_deliveries.lake_deliveries_pkey",
                "lake_deliveries.uq_lake_deliveries_key",
                "lake_deliveries.idx_lake_deliveries_unsettled_page",
                // #961 (V62) — a feed's newest published deliveries, partial on PUBLISHED (lateness, metadata-db §4.53).
                "lake_deliveries.idx_lake_deliveries_published",
                "lake_delivery_attempts.lake_delivery_attempts_pkey",
                "lake_delivery_attempts.lake_delivery_attempts_operation_id_key",
                "lake_delivery_attempts.idx_lake_delivery_attempts_delivery",
                // #957 (V60) — the run's identity, one running run per table, a table's history (metadata-db §5).
                "lake_maintenance_runs.lake_maintenance_runs_pkey",
                "lake_maintenance_runs.uq_lake_maintenance_runs_running",
                "lake_maintenance_runs.idx_lake_maintenance_runs_table_started",
                // #959 (V63) — the planner's run-history read (finished runs, newest first); its three tables' keys and
                // the usage prune.
                "lake_maintenance_runs.idx_lake_maintenance_runs_finished",
                "lake_table_measurements.lake_table_measurements_pkey",
                "lake_storage_usage.lake_storage_usage_pkey",
                "lake_storage_usage.idx_lake_storage_usage_measured",
                "lake_maintenance_plan.lake_maintenance_plan_pkey",
                // #964 (V64) — one row per table and storage row.
                "lake_storage_inventory.lake_storage_inventory_pkey",
                "lake_column_semantics.lake_column_semantics_pkey",
                "lake_namespaces.lake_namespaces_pkey",
                "lake_namespaces.uq_lake_namespaces_name",
                "lake_table_definition_versions.lake_table_definition_versions_pkey",
                "lake_table_definition_versions.uq_lake_table_definition_versions_one_draft",
                "lake_tables_managed.lake_tables_managed_pkey",
                "lake_tables_managed.uq_lake_tables_managed_namespace_name",
                // #956 (V61) — a profile's PK, its name once, at most one default; the tables a profile governs.
                "lake_profiles.lake_profiles_pkey",
                "lake_profiles.uq_lake_profiles_name",
                "lake_profiles.uq_lake_profiles_one_default",
                "lake_tables_managed.idx_lake_tables_managed_profile",
                // 118 (V25) — every read is per datasource; the workspace half is partial.
                "learned_facts.idx_learned_facts_datasource",
                // 7e (V36) — the successor of a retired fact (partial: few facts supersede one).
                "learned_facts.idx_learned_facts_supersedes",
                "learned_facts.idx_learned_facts_workspace",
                "learned_facts.learned_facts_pkey",
                // 137 (V27) — one claim per message identity (user, kind, act).
                "mail_sends.mail_sends_pkey",
                "mail_sends.uq_mail_sends_message",
                // #194 (V39) — a version's (set, version) fetch, the one-draft rule; the set's id and per-workspace name.
                "parameter_set_versions.parameter_set_versions_pkey",
                "parameter_set_versions.uq_parameter_set_versions_one_draft",
                "parameter_sets.parameter_sets_pkey",
                "parameter_sets.uq_parameter_sets_workspace_name",
                // #376 (V48) — the History tab, the stale sweep, the retention cutoff, the queries' FK and the two PKs.
                "parameter_evaluations.parameter_evaluations_pkey",
                "parameter_evaluations.idx_parameter_evaluations_set_started",
                "parameter_evaluations.idx_parameter_evaluations_running",
                "parameter_evaluations.idx_parameter_evaluations_finished",
                "parameter_evaluation_queries.parameter_evaluation_queries_pkey",
                "parameter_evaluation_queries.idx_parameter_evaluation_queries_evaluation",
                // #10 L1a (V42) — the same four per family; a run's (visualization, version, session) uniqueness
                // is also its per-version lookup; a screenshot's PK is its run.
                // #10 L2 (V43) — a refresh's list (newest first), the sweeper's RUNNING scan, the retention cutoff, and the
                // execution link's PK (refresh, source) with its reverse lookup.
                "dashboard_versions.idx_dashboard_versions_pins",
                "dashboard_refresh_executions.idx_dashboard_refresh_executions_execution",
                "dashboard_refresh_executions.pk_dashboard_refresh_executions",
                "dashboard_refreshes.dashboard_refreshes_pkey",
                "dashboard_refreshes.idx_dashboard_refreshes_dashboard_started",
                "dashboard_refreshes.idx_dashboard_refreshes_finished",
                "dashboard_refreshes.idx_dashboard_refreshes_running",
                "dashboard_versions.dashboard_versions_pkey",
                "dashboard_versions.uq_dashboard_versions_one_draft",
                "dashboards.dashboards_pkey",
                "dashboards.uq_dashboards_workspace_name",
                "visualization_test_runs.uq_visualization_test_runs_session",
                "visualization_test_runs.visualization_test_runs_pkey",
                "visualization_test_screenshots.visualization_test_screenshots_pkey",
                "visualization_versions.uq_visualization_versions_one_draft",
                "visualization_versions.visualization_versions_pkey",
                "visualizations.uq_visualizations_workspace_name",
                "visualizations.visualizations_pkey",
                // 140 (V28) — the latest-run-per-check read.
                "pipeline_check_runs.idx_pipeline_check_runs_latest",
                "pipeline_check_runs.pipeline_check_runs_pkey",
                "pipeline_executions.idx_executions_correlation",
                "pipeline_executions.idx_executions_heartbeat",
                "pipeline_executions.idx_executions_pipeline",
                "pipeline_executions.idx_executions_root",
                "pipeline_executions.idx_executions_status_running",
                "pipeline_executions.idx_executions_user",
                "pipeline_executions.pipeline_executions_pkey",
                "pipeline_versions.pipeline_versions_pkey",
                "pipeline_versions.uq_pipeline_versions_one_draft",
                "pipelines.idx_pipelines_owner",
                "pipelines.pipelines_pkey",
                "pipelines.uq_pipelines_workspace_name",
                // #1291 (V76) — durable promotion transport, receipts and staged version lookups (metadata-db §5).
                "promotion_receipt.promotion_receipt_pkey",
                "promotion_receive.promotion_receive_pkey",
                "promotion_send.idx_promotion_send_actor_status",
                "promotion_send.promotion_send_pkey",
                "promotion_send.uq_promotion_send_submission",
                "promotion_staged_version.idx_promotion_staged_lookup",
                "promotion_staged_version.idx_promotion_staged_name",
                "promotion_staged_version.idx_promotion_staged_operation",
                "promotion_staged_version.promotion_staged_version_pkey",
                // #786 (V58) — the PK, the one-draft partial index and the "who pins this pipeline version?" lookup.
                "published_endpoint_versions.idx_published_endpoint_versions_pin",
                "published_endpoint_versions.published_endpoint_versions_pkey",
                "published_endpoint_versions.uq_published_endpoint_versions_one_draft",
                "published_endpoints.idx_published_endpoints_pipeline",
                "published_endpoints.idx_published_endpoints_workspace",
                // #1037 (V65) — one meaning per URL PER METHOD; replaced V11's published_endpoints_path_pattern_key.
                "published_endpoints.uq_published_endpoints_path_method",
                "published_endpoints.published_endpoints_pkey",
                // #1039 (V67) — the PK (the execution id), the live scope digest's UNIQUE and the credential cascade's lookup.
                "published_mutation_reservations.idx_published_mutation_reservations_key",
                "published_mutation_reservations.published_mutation_reservations_pkey",
                "published_mutation_reservations.uq_published_mutation_reservations_scope",
                // #1043 (V68) — a window's captured runs, partial on capture_session_id IS NOT NULL.
                "published_mutation_reservations.idx_published_mutation_reservations_capture",
                // #1289 (V75) — one active computation and one fence per shared result; the lease, retention, scope,
                // waiter and purge scans (metadata-db §5).
                "result_fill_attempts.idx_result_fill_attempts_lease",
                "result_fill_attempts.idx_result_fill_attempts_retain",
                "result_fill_attempts.idx_result_fill_attempts_scope",
                "result_fill_attempts.result_fill_attempts_pkey",
                "result_fill_attempts.uq_result_fill_attempts_active",
                "result_fill_attempts.uq_result_fill_attempts_fence",
                "result_fill_attempts.uq_result_fill_attempts_fill",
                "result_fill_heads.result_fill_heads_pkey",
                "result_purge_markers.idx_result_purge_markers_retain",
                "result_purge_markers.result_purge_markers_pkey",
                "result_purge_targets.idx_result_purge_targets_attempt",
                "result_purge_targets.idx_result_purge_targets_fill",
                "result_purge_targets.idx_result_purge_targets_retain",
                "result_purge_targets.result_purge_targets_pkey",
                "result_restore_state.result_restore_state_pkey",
                "result_waiters.idx_result_waiters_attempt",
                "result_waiters.idx_result_waiters_deadline",
                "result_waiters.idx_result_waiters_retain",
                "result_waiters.result_waiters_pkey",
                // #9 (V38) — db-scheduler's own three indexes (its DDL, verbatim) and its PK.
                "scheduled_tasks.execution_time_idx",
                "scheduled_tasks.last_heartbeat_idx",
                "scheduled_tasks.priority_execution_time_idx",
                "scheduled_tasks.scheduled_tasks_pkey",
                // #442b (V51) — the sender's due scan, an event's deliveries, the two uniquenesses (a recipient once per
                // event, a Message-ID once) and the PK; an event's schedule FK, its (run, outcome) uniqueness and the PK.
                "schedule_notification_deliveries.idx_schedule_notification_deliveries_due",
                "schedule_notification_deliveries.idx_schedule_notification_deliveries_event",
                "schedule_notification_deliveries.schedule_notification_deliveries_pkey",
                "schedule_notification_deliveries.uq_schedule_notification_deliveries_event_recipient",
                "schedule_notification_deliveries.uq_schedule_notification_deliveries_message_id",
                "schedule_notification_events.idx_schedule_notification_events_schedule",
                "schedule_notification_events.schedule_notification_events_pkey",
                "schedule_notification_events.uq_schedule_notification_events_run_outcome",
                // #9 (V38) — the trail's PK (run_id, seq) is its one access path.
                "schedule_run_events.schedule_run_events_pkey",
                // #9 (V38) — a schedule's history, the reconciler's worklist, the execution join,
                // the three uniquenesses (occurrence, Run now key, one active run) and the PK.
                "schedule_runs.idx_schedule_runs_execution",
                "schedule_runs.idx_schedule_runs_open",
                "schedule_runs.idx_schedule_runs_schedule",
                "schedule_runs.schedule_runs_pkey",
                "schedule_runs.uq_schedule_runs_manual_idempotency",
                "schedule_runs.uq_schedule_runs_occurrence",
                "schedule_runs.uq_schedule_runs_one_active",
                // #9 (V38) — the dispatcher's due scan, the target lookup (B15), live-name and create-key uniqueness.
                "schedules.idx_schedules_due",
                "schedules.idx_schedules_target",
                "schedules.schedules_pkey",
                "schedules.uq_schedules_create_idempotency",
                "schedules.uq_schedules_workspace_name_live",
                // 7e (V36) — the reverse arrow (which versions cite this fact) and the PK.
                "template_implements.idx_template_implements_fact",
                "template_implements.template_implements_pkey",
                "template_versions.idx_template_versions_dialect",
                "template_versions.template_versions_pkey",
                "template_versions.uq_template_versions_one_draft",
                "templates.idx_templates_active",
                "templates.templates_pkey",
                "templates.uq_templates_workspace_name",
                "users.uq_users_provider_subject",
                "users.users_email_key",
                "users.users_pkey",
                "workspace_invitations.idx_workspace_invitations_email",
                "workspace_invitations.workspace_invitations_pkey",
                "workspace_members.idx_workspace_members_admins",
                "workspace_members.workspace_members_pkey",
                "workspaces.idx_workspaces_active",
                "workspaces.workspaces_name_key",
                "workspaces.workspaces_pkey",
                // #1285 (V72) — write admission and revocation fences (metadata-db §4.65–§4.67, §5).
                "write_admission_fences.idx_write_admission_fences_fence",
                "write_admission_fences.write_admission_fences_pkey",
                "write_admissions.idx_write_admissions_admitted",
                "write_admissions.uq_write_admissions_command_id",
                "write_admissions.write_admissions_pkey",
                "write_fences.write_fences_pkey",
                // #1286 (V73) — write recovery and access transitions (metadata-db §4.68–§4.73, §5).
                "write_hold_permits.idx_write_hold_permits_datasource",
                "write_hold_permits.write_hold_permits_pkey",
                "write_recovery_work.idx_write_recovery_work_due",
                "write_recovery_work.write_recovery_work_pkey",
                "write_restore_holds.write_restore_holds_pkey",
                "write_transition_decisions.idx_write_transition_decisions_decision",
                "write_transition_decisions.write_transition_decisions_pkey",
                "write_transition_fences.idx_write_transition_fences_fence",
                "write_transition_fences.write_transition_fences_pkey",
                "write_transitions.idx_write_transitions_pending",
                "write_transitions.uq_write_transitions_command_id",
                "write_transitions.uq_write_transitions_proof_digest",
                "write_transitions.write_transitions_pkey",
            )
    }

    @Test
    fun `the composite FK to pipeline_versions exists and targets its primary key`() {
        // metadata-db.md §4.6: "the point of this table's integrity" — without it,
        // pipeline_version is a free-floating integer and "which JSON actually ran?"
        // has no reliable answer.
        val definition =
            query(
                "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = 'fk_executions_pipeline_version'",
            ) { it.getString(1) }

        definition shouldContainExactly
            listOf(
                "FOREIGN KEY (pipeline_id, pipeline_version) REFERENCES pipeline_versions(pipeline_id, version)",
            )
    }

    @Test
    @Suppress("LongMethod") // the assertion IS the list: every named CHECK of metadata-db §4, sorted
    fun `creates exactly the named CHECK constraints of metadata-db §4`() {
        val checks =
            query(
                """
                SELECT conname FROM pg_constraint
                WHERE connamespace = 'public'::regnamespace AND contype = 'c' AND conname LIKE 'chk_%'
                ORDER BY conname
                """.trimIndent(),
            ) { it.getString(1) }

        checks shouldContainExactly
            listOf(
                // 074 (V11) — the api_keys.kind enum column. Sorted first, like every other row:
                // the query is ORDER BY'd and the assertion is order-sensitive.
                "chk_api_keys_kind",
                // 215b (V34) — a key's role follows its kind (api_caller | promotion_receiver | NULL),
                // each non-null arm spelled `role IS NOT NULL AND …` (a NULL role would pass otherwise).
                "chk_api_keys_role",
                // #1337 (V78) — the shared login directory: audit, inventory, readiness, identities, bindings and provider namespaces.
                "chk_auth_directory_audit_action",
                "chk_auth_directory_audit_actor_id",
                "chk_auth_directory_audit_actor_side",
                "chk_auth_directory_audit_details",
                "chk_auth_directory_audit_outcome",
                "chk_auth_directory_audit_reason",
                "chk_auth_directory_audit_target_side",
                // r11 D4: a link credential an accepted repair decision names, both columns or neither.
                "chk_auth_directory_inventory_accepted",
                "chk_auth_directory_inventory_decision",
                "chk_auth_directory_inventory_disp",
                "chk_auth_directory_inventory_gen",
                "chk_auth_directory_inventory_kind",
                "chk_auth_directory_inventory_rev",
                "chk_auth_directory_inventory_side",
                // r16 W1: legacy registration record constraints (metadata-db §4.94a).
                "chk_auth_directory_legacy_registrations_decision",
                "chk_auth_directory_legacy_registrations_id",
                "chk_auth_directory_legacy_registrations_ns_kind",
                "chk_auth_directory_legacy_registrations_ns_val",
                "chk_auth_directory_legacy_registrations_provider_rev",
                "chk_auth_directory_legacy_registrations_source",
                "chk_auth_directory_readiness_checkpoint",
                "chk_auth_directory_readiness_consistency",
                "chk_auth_directory_readiness_counts",
                "chk_auth_directory_readiness_gen",
                "chk_auth_directory_readiness_phase",
                "chk_auth_directory_readiness_rev",
                "chk_auth_directory_readiness_schema",
                "chk_auth_directory_readiness_singleton",
                // #1338 (V79) — entry approvals and System entries (metadata-db §4.96–§4.97).
                "chk_auth_entry_approvals_ended",
                "chk_auth_entry_approvals_kind",
                "chk_auth_entry_approvals_origin",
                "chk_auth_entry_approvals_redirect",
                "chk_auth_entry_approvals_revisions",
                "chk_auth_entry_approvals_side",
                "chk_auth_entry_approvals_state",
                "chk_auth_identities_email_format",
                "chk_auth_identities_ever_active",
                "chk_auth_identities_generation",
                "chk_auth_identities_revision",
                "chk_auth_identities_revoked",
                "chk_auth_identities_side",
                "chk_auth_identities_state",
                "chk_auth_identity_bindings_ever_active",
                "chk_auth_identity_bindings_generation",
                "chk_auth_identity_bindings_identity",
                "chk_auth_identity_bindings_ns_kind",
                "chk_auth_identity_bindings_ns_val",
                "chk_auth_identity_bindings_provider_rev",
                "chk_auth_identity_bindings_revision",
                "chk_auth_identity_bindings_revoked",
                "chk_auth_identity_bindings_side",
                "chk_auth_identity_bindings_state",
                "chk_auth_identity_bindings_subject",
                "chk_auth_provider_namespaces_evidence",
                "chk_auth_provider_namespaces_kind",
                "chk_auth_provider_namespaces_rev",
                "chk_auth_provider_namespaces_rule",
                "chk_auth_provider_namespaces_state",
                "chk_auth_provider_namespaces_value",
                // #1293 (V77) — shared identity provider registry CHECK constraints (metadata-db §4.85–§4.89).
                "chk_auth_provider_versions_digest",
                "chk_auth_provider_versions_expiry",
                "chk_auth_provider_versions_jwks",
                "chk_auth_provider_versions_meta",
                "chk_auth_provider_versions_rev",
                "chk_auth_providers_callback",
                "chk_auth_providers_client_id",
                "chk_auth_providers_credential_ref",
                "chk_auth_providers_credential_ver",
                "chk_auth_providers_display_name",
                "chk_auth_providers_json_arrays",
                "chk_auth_providers_owner",
                "chk_auth_providers_protocol",
                "chk_auth_providers_protocol_fields",
                "chk_auth_providers_registration_id",
                "chk_auth_providers_revoked",
                "chk_auth_providers_secret_seal",
                "chk_auth_providers_state",
                "chk_auth_providers_trust_revision",
                "chk_auth_providers_versions",
                "chk_auth_registry_audit_action",
                "chk_auth_registry_audit_details",
                "chk_auth_registry_audit_outcome",
                "chk_auth_registry_audit_reason",
                "chk_auth_registry_commands_digest",
                "chk_auth_registry_commands_key",
                "chk_auth_registry_commands_kind",
                "chk_auth_registry_commands_rev",
                "chk_auth_registry_commands_state",
                "chk_auth_registry_state_digest",
                "chk_auth_registry_state_drift",
                "chk_auth_registry_state_init",
                "chk_auth_registry_state_rev",
                "chk_auth_registry_state_singleton",
                // #1338 (V79) — System entry bindings (metadata-db §4.97).
                "chk_auth_system_entries_audience",
                "chk_auth_system_entries_ended",
                "chk_auth_system_entries_kind",
                "chk_auth_system_entries_revisions",
                "chk_auth_system_entries_side",
                "chk_auth_system_entries_status",
                // #10 L1a (V42) — dashboard_versions' body shape, stamps, status, version floor and write surface,
                // then dashboards' pointer floor: pg_constraint's collation sorts `dashboard_versions` first.
                // #10 L2 (V43) — a refresh's principal (a person XOR a key), scope, status, the 64 KiB selections cap and
                // the finished stamp; sorted BEFORE `dashboard_versions` (`r` < `v`).
                "chk_dashboard_refreshes_finished",
                "chk_dashboard_refreshes_principal",
                "chk_dashboard_refreshes_scope",
                "chk_dashboard_refreshes_selections_size",
                "chk_dashboard_refreshes_status",
                "chk_dashboard_versions_body",
                "chk_dashboard_versions_discard_stamps",
                "chk_dashboard_versions_release_stamps",
                "chk_dashboard_versions_status",
                "chk_dashboard_versions_version",
                "chk_dashboard_versions_via",
                "chk_dashboards_current_version",
                // 087 §A (V13) — the three credential CHECKs of metadata-db §4.10: the kind is
                // in the enums.md §5A set, `kind = 'none'` iff no ciphertext (which is what makes
                // `password_set` derivable), and `username` is present exactly when the kind
                // allows it.
                "chk_datasource_credential_kind",
                "chk_datasource_credential_present",
                "chk_datasource_credential_username",
                "chk_datasource_dialect",
                "chk_datasource_name",
                "chk_datasource_query_timeout",
                // #874 (V59) — the generation counter starts at 1 and only ever advances.
                "chk_datasources_generation",
                "chk_dialect",
                // #1037 (V65) — the closed method list on the bindings table, and its shape rule: a GET row
                // has no entity, a mutation row must (metadata-db §4.14).
                "chk_endpoint_key_bindings_method",
                // #1111 (V69) — the namespace-writes opt-in lives on GET rows only (metadata-db §4.14).
                "chk_endpoint_key_bindings_namespace_writes",
                "chk_endpoint_key_bindings_shape",
                // #1043 (V68) — a captured run's non-negative counts; a window's end (open xor ended inside its own
                // span with a closed reason), method list and positive span; a value is captured xor omitted with a
                // closed reason (metadata-db §4.62–§4.64). `capture` < `executions` (byte order).
                "chk_execution_capture_runs_counts",
                "chk_execution_capture_sessions_end",
                "chk_execution_capture_sessions_method",
                "chk_execution_capture_sessions_window",
                "chk_execution_capture_values_state",
                // #1288 (V74) — a binding's closed lists, its locator grammar (the execution's own id or one fill), its
                // object-shaped facts and its non-blank route pin (metadata-db §4.74).
                "chk_execution_result_references_audience",
                "chk_execution_result_references_json",
                "chk_execution_result_references_kind",
                "chk_execution_result_references_locator",
                "chk_execution_result_references_nonblank",
                "chk_execution_result_references_version",
                // V30 (177, D11): the credential kind behind an execution — 'user' | 'endpoint' | 'server' | NULL.
                "chk_executions_executed_by_key_kind",
                "chk_executions_result_access_json",
                // #798 (V54) — the semantics projection's floors and tags shape (§4.51), then the namespace's name grammar,
                // description cap, lifecycle stamps and status (§4.48); `c` < `n` < `r`, so both sort before #778's rows.
                "chk_lake_column_semantics_field",
                "chk_lake_column_semantics_tags",
                "chk_lake_deliveries_delivery_id",
                "chk_lake_deliveries_failure_phase",
                "chk_lake_deliveries_feed",
                "chk_lake_deliveries_fingerprint",
                "chk_lake_deliveries_replay_mode",
                "chk_lake_deliveries_state",
                "chk_lake_delivery_attempts_outcome",
                "chk_lake_delivery_attempts_sha256",
                // #959 (V63) — the one plan row and its non-negative counts (§4.59); `plan` sorts before `runs`.
                "chk_lake_maintenance_plan_counts",
                "chk_lake_maintenance_plan_one",
                // #957 (V60) — the run row's lists, ended iff not running, non-negative figures, the parts array (§4.55).
                "chk_lake_maintenance_runs_ended",
                "chk_lake_maintenance_runs_figures",
                "chk_lake_maintenance_runs_kind",
                "chk_lake_maintenance_runs_parts",
                "chk_lake_maintenance_runs_state",
                "chk_lake_namespaces_description",
                "chk_lake_namespaces_name",
                "chk_lake_namespaces_stamps",
                "chk_lake_namespaces_status",
                // #956 (V61) — a profile's name grammar and its object-shaped values (§4.56); `p` sorts between
                // `namespaces` and `reference` (the database collation skips `_` at the first level).
                "chk_lake_profiles_name",
                "chk_lake_profiles_values",
                // #778 (V52) — the scan's family/status lists, version floors and reasons shape (§4.41), sorted before
                // `chk_lake_table_format` (`r` < `t`); the reference's counters, resolved-identity pairing and site
                // (§4.42), sorted after it (`f` < `r`).
                "chk_lake_reference_scans_family",
                "chk_lake_reference_scans_reasons",
                "chk_lake_reference_scans_scanner_version",
                "chk_lake_reference_scans_status",
                "chk_lake_reference_scans_version",
                // #964 (V64) — an inventory row's non-negative figures and its six row names (§4.60); `inventory` sorts
                // before `usage`.
                "chk_lake_storage_inventory_figures",
                "chk_lake_storage_inventory_row",
                // #959 (V63) — a usage row's non-negative figures (§4.58); `s` sorts between `reference` and `table`.
                "chk_lake_storage_usage_figures",
                // #798 (V54) — the definition version's body shape, stamps, status, floor and surface (§4.50), before
                // `chk_lake_table_format` (`d` < `f`).
                "chk_lake_table_definition_versions_body",
                "chk_lake_table_definition_versions_discard_stamps",
                "chk_lake_table_definition_versions_release_stamps",
                "chk_lake_table_definition_versions_status",
                "chk_lake_table_definition_versions_version",
                "chk_lake_table_definition_versions_via",
                // 089 §A (V15) — lake_tables.format is parquet|iceberg; a third value would
                // generate bad view SQL later, and the database is the last place to catch it.
                "chk_lake_table_format",
                // #959 (V63) — a measurement's non-negative figures, the measured-time/profile-pair pairing, and every
                // figure NULL without a snapshot (§4.57); `measurements` sorts between `format` and `references`.
                "chk_lake_table_measurements_figures",
                "chk_lake_table_measurements_measured",
                "chk_lake_table_measurements_snapshot",
                "chk_lake_table_references_counters",
                "chk_lake_table_references_resolved",
                "chk_lake_table_references_site",
                // #798 (V54) — the managed table's apply state machine, lifecycle and policy shape (§4.49); then
                // lake_tables' origin and the managed-only revision sequence (§4.52). The database's collation skips
                // `_` at the first level (measured on postgres:16-alpine), so `applied` < `apply_error` < `applying`.
                "chk_lake_tables_managed_applied",
                "chk_lake_tables_managed_applied_at",
                "chk_lake_tables_managed_apply_error",
                "chk_lake_tables_managed_apply_pointer",
                "chk_lake_tables_managed_apply_state",
                "chk_lake_tables_managed_applying",
                "chk_lake_tables_managed_name",
                "chk_lake_tables_managed_policy",
                "chk_lake_tables_managed_purge_stamps",
                "chk_lake_tables_managed_stamps",
                "chk_lake_tables_managed_status",
                "chk_lake_tables_managed_versions",
                "chk_lake_tables_origin",
                "chk_lake_tables_revision_seq",
                // 118 (V25) — learned_facts: the closed kind list, the kind↔scope rule, the
                // fact/summary length windows, refs ≥ 1 (V26: for a DATASOURCE fact; a WORKSPACE
                // rule may carry none), the trust set, the write surface, the scope↔workspace
                // rule and the retired stamp (learned-semantic-layer §3/§4/§5).
                "chk_learned_facts_fact_length",
                "chk_learned_facts_kind",
                "chk_learned_facts_kind_scope",
                "chk_learned_facts_refs",
                "chk_learned_facts_retired",
                "chk_learned_facts_scope",
                "chk_learned_facts_scope_workspace",
                "chk_learned_facts_summary_length",
                "chk_learned_facts_trust",
                "chk_learned_facts_via",
                // 137 (V27) — mail_sends.kind is the closed welcome | password_reset | new_user list.
                "chk_mail_sends_kind",
                // #1237 (V71) — management member MFA state, epoch, step, purpose, method, attempt, expiry, seed checks.
                "chk_member_authenticators_active_seed",
                "chk_member_authenticators_epoch",
                "chk_member_authenticators_last_step",
                "chk_member_authenticators_status",
                "chk_member_mfa_challenges_attempts",
                "chk_member_mfa_challenges_authorized_epoch",
                // #1337 (V78) — the binding pin: both columns null, or both set.
                "chk_member_mfa_challenges_binding_pin",
                // #1239 (V81) — only a step-up names a sign-in.
                "chk_member_mfa_challenges_ceremony",
                "chk_member_mfa_challenges_expiry",
                "chk_member_mfa_challenges_login_method",
                "chk_member_mfa_challenges_pending_seed",
                // #1293 round 5 (V77, R5-D3) — both pin columns null, or both set with a revision of at least 1.
                "chk_member_mfa_challenges_provider_pin",
                "chk_member_mfa_challenges_purpose",
                "chk_member_mfa_enroll_auth_expiry",
                "chk_member_mfa_enroll_auth_via",
                // #1239 (V81) — OAuth grants (metadata-db §4.104).
                "chk_oauth_assertion_ids_digest",
                "chk_oauth_assertion_ids_expiry",
                "chk_oauth_attempts_digest",
                "chk_oauth_attempts_expiry",
                "chk_oauth_attempts_member",
                "chk_oauth_attempts_pins",
                "chk_oauth_attempts_purpose",
                "chk_oauth_attempts_request",
                "chk_oauth_attempts_revisions",
                "chk_oauth_attempts_state",
                // #1239 round 3 — a code holds exactly one account of its sign-in: a factor or a revocation epoch.
                "chk_oauth_codes_account",
                "chk_oauth_codes_digest",
                "chk_oauth_codes_expiry",
                "chk_oauth_codes_pins",
                "chk_oauth_codes_purpose",
                "chk_oauth_codes_request",
                "chk_oauth_codes_revisions",
                "chk_oauth_codes_state",
                "chk_oauth_families_closed",
                "chk_oauth_families_expiry",
                "chk_oauth_families_kind",
                "chk_oauth_families_revisions",
                "chk_oauth_families_state",
                "chk_oauth_grant_authorities_revision",
                "chk_oauth_grants_audience",
                "chk_oauth_grants_expiry",
                "chk_oauth_grants_kid",
                "chk_oauth_grants_pins",
                "chk_oauth_grants_revisions",
                "chk_oauth_grants_scope",
                "chk_oauth_grants_state",
                "chk_oauth_grants_type",
                "chk_oauth_issuer_key_commands_action",
                "chk_oauth_issuer_key_commands_digests",
                "chk_oauth_issuer_key_commands_evidence",
                "chk_oauth_issuer_key_commands_progress",
                "chk_oauth_issuer_key_commands_revisions",
                "chk_oauth_issuer_key_commands_state",
                "chk_oauth_issuer_key_commands_text",
                "chk_oauth_issuer_key_commands_type",
                "chk_oauth_revocation_targets_id",
                "chk_oauth_revocation_targets_kind",
                "chk_oauth_revocation_targets_revision",
                "chk_oauth_revocation_targets_settled",
                "chk_oauth_revocations_attempts",
                "chk_oauth_revocations_digests",
                "chk_oauth_revocations_lease",
                "chk_oauth_revocations_state",
                "chk_oauth_revocations_text",
                "chk_oauth_revocations_trigger",
                "chk_oauth_signing_keys_kid",
                "chk_oauth_signing_keys_material",
                "chk_oauth_signing_keys_public",
                "chk_oauth_signing_keys_retired",
                "chk_oauth_signing_keys_revisions",
                "chk_oauth_signing_keys_rotated",
                "chk_oauth_signing_keys_state",
                "chk_oauth_signing_keys_type",
                "chk_oauth_system_admissions_ended",
                "chk_oauth_system_admissions_revision",
                "chk_oauth_system_admissions_scope",
                "chk_oauth_system_admissions_state",
                // #1239 round 3 — a sign-in record holds exactly one account: a factor or a revocation epoch.
                "chk_oauth_system_ceremonies_account",
                "chk_oauth_system_ceremonies_closed",
                "chk_oauth_system_ceremonies_expiry",
                "chk_oauth_system_ceremonies_method",
                "chk_oauth_system_ceremonies_origin",
                "chk_oauth_system_ceremonies_revisions",
                "chk_oauth_system_ceremonies_state",
                "chk_oauth_system_clients_label",
                "chk_oauth_system_clients_origin",
                "chk_oauth_system_clients_owner_kind",
                "chk_oauth_system_clients_profile",
                "chk_oauth_system_clients_redirects",
                "chk_oauth_system_clients_resource",
                "chk_oauth_system_clients_revisions",
                "chk_oauth_system_clients_revoked",
                "chk_oauth_system_clients_state",
                "chk_oauth_system_delegation_keys_jwk",
                "chk_oauth_system_delegation_keys_kid",
                "chk_oauth_system_delegation_keys_kind",
                "chk_oauth_system_delegation_keys_retired",
                "chk_oauth_system_delegation_keys_revision",
                "chk_oauth_system_delegation_keys_state",
                "chk_oauth_system_delegation_keys_validity",
                "chk_oauth_system_origin_authorities_action",
                "chk_oauth_system_origin_authorities_ended",
                "chk_oauth_system_origin_authorities_expiry",
                "chk_oauth_system_origin_authorities_pins",
                "chk_oauth_system_origin_authorities_revisions",
                "chk_oauth_system_origin_authorities_state",
                "chk_oauth_system_service_keys_jwk",
                "chk_oauth_system_service_keys_kid",
                "chk_oauth_system_service_keys_kind",
                "chk_oauth_system_service_keys_retired",
                "chk_oauth_system_service_keys_revision",
                "chk_oauth_system_service_keys_state",
                "chk_oauth_system_service_keys_validity",
                "chk_oauth_system_services_kinds",
                "chk_oauth_system_services_revision",
                "chk_oauth_system_services_revoked",
                "chk_oauth_system_services_state",
                "chk_oauth_write_provenance_digest",
                // #376 (V48) — the evaluation history's state machine, closed lists and the outcomes bound (§4.37/§4.38).
                "chk_page_versions_body",
                "chk_page_versions_discard",
                "chk_page_versions_format",
                "chk_page_versions_hash",
                "chk_page_versions_pins",
                "chk_page_versions_release",
                "chk_page_versions_requirements",
                "chk_page_versions_status",
                "chk_page_versions_version",
                "chk_pages_name",
                "chk_pages_revision",
                "chk_pages_source_certifications_evidence_ref_bytes",
                "chk_parameter_evaluation_queries_codes",
                "chk_parameter_evaluation_queries_outcome",
                "chk_parameter_evaluations_caller",
                "chk_parameter_evaluations_finished",
                "chk_parameter_evaluations_outcomes_size",
                "chk_parameter_evaluations_principal",
                "chk_parameter_evaluations_status",
                "chk_parameter_evaluations_valid",
                "chk_parameter_evaluations_version",
                // #194 (V39) — parameter_sets' pointer floor and parameter_set_versions' version floor, body shape,
                // release and discard stamps, status and write surface (metadata-db §4.26/§4.27).
                "chk_parameter_set_versions_body",
                "chk_parameter_set_versions_discard_stamps",
                "chk_parameter_set_versions_release_stamps",
                "chk_parameter_set_versions_status",
                "chk_parameter_set_versions_version",
                "chk_parameter_set_versions_via",
                "chk_parameter_sets_current_version",
                // 140 (V28) — the surface and verdict closed lists (metadata-db §4.20).
                "chk_pipeline_check_runs_verdict",
                "chk_pipeline_check_runs_via",
                // 101 (V19): discard stamps — both NULL unless DISCARDED, a stamp when it is.
                "chk_pipeline_versions_discard_stamps",
                "chk_pipeline_versions_status",
                // 102 (V20): the write-surface stamps — 'session' | 'api_key' | 'mcp', both
                // columns, the ruling's CHECK so a key id can never drift back in as a value.
                "chk_pipeline_versions_via",
                // #1291 (V76) — promotion transport digests, pairs, closed statuses and JSONB shapes (metadata-db §4.81–§4.84).
                "chk_promotion_receipt_bytes",
                "chk_promotion_receipt_family",
                "chk_promotion_receipt_format_version",
                "chk_promotion_receipt_payload_sha256",
                "chk_promotion_receipt_step_id",
                "chk_promotion_receive_deployment",
                "chk_promotion_receive_next_step",
                "chk_promotion_receive_peer_key",
                "chk_promotion_receive_plan_sha256",
                "chk_promotion_receive_stopped_pair",
                "chk_promotion_send_json_types",
                "chk_promotion_send_next_step",
                "chk_promotion_send_pending_pair",
                "chk_promotion_send_plan_sha256",
                "chk_promotion_send_revision",
                "chk_promotion_send_status",
                "chk_promotion_send_target_nonblank",
                "chk_promotion_staged_body_hash",
                "chk_promotion_staged_bytes",
                "chk_promotion_staged_family",
                "chk_promotion_staged_format_version",
                "chk_promotion_staged_identity",
                "chk_promotion_staged_json_types",
                "chk_promotion_staged_name",
                "chk_promotion_staged_step_id",
                "chk_promotion_staged_version",
                // #786 (V58) — the API version's stamps, exact pin floor, status and version floor, and the
                // entity pointer's floor (its row link is the deferrable composite FK, not a CHECK).
                "chk_published_endpoint_versions_discard_stamps",
                "chk_published_endpoint_versions_pin",
                "chk_published_endpoint_versions_release_stamps",
                "chk_published_endpoint_versions_status",
                "chk_published_endpoint_versions_version",
                "chk_published_endpoints_current_version",
                // #1037 (V65) — the closed method list on the route table (metadata-db §4.13).
                "chk_published_endpoints_method",
                // #1039 (V67) — a reservation is live (both digests) xor retired (neither), and its closed method list
                // (metadata-db §4.61); `live` < `method`.
                // #1043 (V68) — the capture decision is both columns or neither (metadata-db §4.61); `capture` < `live`.
                "chk_published_mutation_reservations_capture",
                "chk_published_mutation_reservations_live",
                "chk_published_mutation_reservations_method",
                // #1289 (V75) — lengths, floors and closed lists of the coordination rows; an expiry exactly while a fill is
                // published or being published, a failure code exactly where one ended (metadata-db §4.75–§4.80).
                "chk_result_fill_attempts_counters",
                "chk_result_fill_attempts_expiry",
                "chk_result_fill_attempts_failure",
                "chk_result_fill_attempts_hash_len",
                "chk_result_fill_attempts_lease",
                "chk_result_fill_attempts_retry",
                "chk_result_fill_attempts_state",
                "chk_result_fill_heads_counters",
                "chk_result_fill_heads_digest_len",
                "chk_result_purge_markers_epoch",
                "chk_result_purge_markers_reason",
                "chk_result_purge_targets_hash_len",
                "chk_result_restore_state_epoch",
                "chk_result_restore_state_mode",
                "chk_result_restore_state_singleton",
                "chk_result_waiters_context",
                "chk_result_waiters_failure",
                "chk_result_waiters_generation",
                "chk_result_waiters_state",
                // #442b (V51) — the outbox's CHECKs (metadata-db §4.39–§4.40): a delivery's state list, its due/sending/
                // accepted/failure pairings and counts; an event's checkbox list, its event/outcome pairing and sequence.
                "chk_schedule_notification_deliveries_accepted",
                "chk_schedule_notification_deliveries_counts",
                "chk_schedule_notification_deliveries_due",
                "chk_schedule_notification_deliveries_failure",
                "chk_schedule_notification_deliveries_sending",
                "chk_schedule_notification_deliveries_state",
                "chk_schedule_notification_events_event",
                "chk_schedule_notification_events_outcome",
                "chk_schedule_notification_events_sequence",
                // #9 (V38) — the trail's, the runs' and the schedules' CHECKs (metadata-db §4.22–§4.24),
                // sorted as pg_constraint sorts them (the `_` is not a first-level sort key).
                "chk_schedule_run_events_kind",
                "chk_schedule_run_events_seq",
                "chk_schedule_runs_claimed",
                "chk_schedule_runs_idempotency",
                "chk_schedule_runs_occurrence",
                "chk_schedule_runs_origin",
                "chk_schedule_runs_state",
                "chk_schedules_blocked",
                "chk_schedules_idempotency",
                "chk_schedules_missed_run_policy",
                "chk_schedules_notification_events",
                "chk_schedules_revision",
                // 7b (V33) created it as chk_transform_blocks; script-node-rename (V50) renamed
                // it — the blocks exist exactly on the script types (metadata-db §4.9).
                "chk_script_blocks",
                "chk_shape_versions_body",
                "chk_shape_versions_discard",
                "chk_shape_versions_format",
                "chk_shape_versions_hash",
                "chk_shape_versions_pins",
                "chk_shape_versions_release",
                "chk_shape_versions_requirements",
                "chk_shape_versions_status",
                "chk_shape_versions_version",
                "chk_shapes_name",
                "chk_shapes_revision",
                "chk_site_assets_bytes",
                "chk_site_content_stores_generation",
                "chk_site_continuity_binding",
                "chk_site_continuity_first_use",
                "chk_site_continuity_marker",
                "chk_site_exposure_grants_revision",
                "chk_site_operations_revision",
                "chk_site_operations_sequence",
                "chk_site_operations_status",
                "chk_site_origins_authority",
                "chk_site_release_assets_owner",
                "chk_site_static_sizes_digest",
                "chk_site_static_sizes_result",
                "chk_sites_revision",
                "chk_status",
                "chk_system_config_audit_action",
                "chk_system_config_audit_actor",
                "chk_system_config_audit_changes",
                "chk_system_config_audit_outcome",
                "chk_system_config_command_action",
                "chk_system_config_command_actor",
                "chk_system_config_command_json",
                "chk_system_config_command_result",
                "chk_system_config_instance_health",
                "chk_system_config_instance_labels",
                "chk_system_config_instance_observations",
                "chk_system_config_instance_sequence",
                "chk_system_config_instance_times",
                "chk_system_config_revision_action",
                "chk_system_config_revision_actor",
                "chk_system_config_revision_floor",
                "chk_system_config_revision_json",
                "chk_system_config_revision_lineage",
                "chk_system_config_settings_payload",
                "chk_system_config_settings_policy",
                "chk_system_config_settings_version",
                "chk_system_config_state_initialization",
                "chk_system_config_state_singleton",
                "chk_template_type",
                "chk_template_versions_discard_stamps",
                "chk_template_versions_status",
                "chk_template_versions_via",
                "chk_triggered_via",
                "chk_type_dialect",
                // #1337 (V78) — a human has a System login identity and no address of the reserved kinds.
                "chk_users_human_auth_identity",
                "chk_users_human_reserved_email",
                // 215b (V34) — users.kind is human | service (a key's identity) | system.
                "chk_users_kind",
                // #10 L1a (V42) — the test evidence (status list, completion stamp, JSON kinds; media type, the 4 MiB
                // cap, digest shape, dimensions), then the visualization family's twins of the dashboard rows above.
                "chk_visualization_test_runs_completed",
                "chk_visualization_test_runs_json",
                "chk_visualization_test_runs_status",
                "chk_visualization_test_runs_upload",
                "chk_visualization_test_screenshots_dimensions",
                "chk_visualization_test_screenshots_media_type",
                "chk_visualization_test_screenshots_sha256",
                "chk_visualization_test_screenshots_size",
                "chk_visualization_versions_body",
                "chk_visualization_versions_discard_stamps",
                "chk_visualization_versions_release_stamps",
                "chk_visualization_versions_status",
                "chk_visualization_versions_version",
                "chk_visualization_versions_via",
                "chk_visualizations_current_version",
                // V24 (113) — the invitation row stores the email in the one canonical form §4.2
                // mandates; V29 (177) gave it the same ONE-role CHECK the membership carries (D20).
                // Sorted BEFORE the members' CHECK: pg_constraint's ORDER BY conname puts
                // "workspace_invitation_*" ahead of "workspace_member_*".
                "chk_workspace_invitation_email_lower",
                "chk_workspace_invitation_role",
                // V29 (177, D1): one role per membership — viewer | author | promoter |
                // workspace_admin; the V23 admin-implies-author CHECK left with the flags.
                "chk_workspace_member_role",
                // #1285 (V72) — write admission and revocation fence CHECKs (metadata-db §4.65–§4.67).
                "chk_write_admission_fences_epoch",
                "chk_write_admission_fences_key_len",
                "chk_write_admissions_acting",
                "chk_write_admissions_caller_kind",
                "chk_write_admissions_caller_subject",
                "chk_write_admissions_channel",
                "chk_write_admissions_command_digest_len",
                "chk_write_admissions_command_id_len",
                "chk_write_admissions_deadline",
                "chk_write_admissions_nonblank",
                "chk_write_admissions_scope",
                "chk_write_admissions_scope_targets",
                "chk_write_admissions_session",
                "chk_write_admissions_settlement",
                "chk_write_admissions_state",
                "chk_write_admissions_subject_kind",
                "chk_write_admissions_versions",
                "chk_write_fences_closed_transition",
                "chk_write_fences_epoch",
                "chk_write_fences_key_len",
                // #1286 (V73) — write recovery and access transition CHECKs (metadata-db §4.68–§4.73).
                "chk_write_hold_permits_datasource",
                "chk_write_hold_permits_digest_len",
                "chk_write_hold_permits_epoch",
                "chk_write_hold_permits_kind",
                "chk_write_hold_permits_quiesced",
                "chk_write_hold_permits_state",
                "chk_write_hold_permits_window",
                "chk_write_recovery_work_attempts",
                "chk_write_recovery_work_datasource",
                "chk_write_recovery_work_lease",
                "chk_write_restore_holds_datasource",
                "chk_write_restore_holds_epoch",
                "chk_write_restore_holds_reason",
                "chk_write_restore_holds_state",
                "chk_write_transition_fences_epoch",
                "chk_write_transition_fences_key_len",
                "chk_write_transitions_action",
                "chk_write_transitions_actor",
                "chk_write_transitions_authority",
                "chk_write_transitions_caller_kind",
                "chk_write_transitions_caller_subject",
                "chk_write_transitions_digest_len",
                "chk_write_transitions_exchange",
                "chk_write_transitions_nonblank",
                "chk_write_transitions_pins",
                "chk_write_transitions_proof_expiry",
                "chk_write_transitions_proof_kind",
                "chk_write_transitions_provisioned_fence",
                "chk_write_transitions_revisions",
                "chk_write_transitions_scope",
                "chk_write_transitions_scope_targets",
                "chk_write_transitions_state",
                "chk_write_transitions_terminal_time",
            )
    }

    @Test
    fun `V6 adds the version lifecycle columns to both version tables`() {
        // metadata-db §4.5/§4.9 (versioning.md §11): status backfills RELEASED via the
        // column default; body_hash is backfilled by the SAME sha256 expression the
        // repositories use and then forced NOT NULL; released_at is DB-generated at
        // release and NULL until then; updated_by/updated_at carry the last DRAFT write.
        val columns =
            query(
                """
                SELECT table_name || '|' || column_name || '|' || is_nullable || '|' || COALESCE(column_default, 'NONE')
                  FROM information_schema.columns
                 WHERE table_schema = 'public'
                   AND table_name IN ('pipeline_versions', 'template_versions')
                   AND column_name IN ('status', 'body_hash', 'released_at', 'released_by', 'updated_by', 'updated_at')
                 ORDER BY 1
                """.trimIndent(),
            ) { it.getString(1) }

        columns shouldContainExactly
            listOf(
                "pipeline_versions|body_hash|NO|NONE",
                "pipeline_versions|released_at|YES|NONE",
                "pipeline_versions|released_by|YES|NONE",
                "pipeline_versions|status|NO|'RELEASED'::text",
                "pipeline_versions|updated_at|YES|NONE",
                "pipeline_versions|updated_by|YES|NONE",
                "template_versions|body_hash|NO|NONE",
                "template_versions|released_at|YES|NONE",
                "template_versions|released_by|YES|NONE",
                "template_versions|status|NO|'RELEASED'::text",
                "template_versions|updated_at|YES|NONE",
                "template_versions|updated_by|YES|NONE",
            )
    }

    /**
     * The D17 promotion classification registry (metadata-db §5A, 035/G): every live table
     * must be classified, and every classified table must exist.
     *
     * The twelve-name literal in `creates exactly the twelve tables…` asks "is this table
     * EXPECTED?"; this asks the second question — "is it CLASSIFIED?" — by parsing §5A's
     * table and comparing both directions, the `verifyModuleDependencies` shape: a
     * mechanical enumeration compared against a declared list that mirrors a doc section.
     * A new table fails here until its §5A row lands, and a §5A row for a table that does
     * not exist fails here too — a one-directional guard would let the doc rot.
     */
    @Test
    fun `every live table is classified in metadata-db 5A and every classified table exists`() {
        val classified = promotionClassification()

        val live =
            query(
                """
                SELECT tablename FROM pg_tables
                WHERE schemaname = 'public' AND tablename <> 'flyway_schema_history'
                """.trimIndent(),
            ) { it.getString(1) }

        val unclassified = live - classified.keys
        val nonexistent = classified.keys - live.toSet()

        if (unclassified.isNotEmpty()) {
            io.kotest.assertions.fail(
                "Table(s) ${unclassified.sorted()} exist in the schema but have no row in metadata-db.md §5A " +
                    "Promotion Classification. Add a row there (| table | verdict | resource | version series | " +
                    "export key | why |, verdict one of promotable / environment-local / derived) AND to this " +
                    "test's expected-table list — in the SAME commit. The classification is what keeps the schema " +
                    "and the promotion design in step (D17).",
            )
        }
        if (nonexistent.isNotEmpty()) {
            io.kotest.assertions.fail(
                "metadata-db.md §5A classifies ${nonexistent.sorted()}, which do not exist in the schema — the " +
                    "registry has drifted from the migrations. Ship the migration the row describes, or remove " +
                    "the row; a classified-but-absent table is a row that will mislead the next migration author.",
            )
        }
        classified.size shouldBe live.size
    }

    /** §5A's rows as `{table → verdict}`; a malformed or absent section fails the parse rather than being skipped. */
    private fun promotionClassification(): Map<String, String> {
        val doc = repoFile("docs/metadata-db.md").readText()
        val match =
            Regex(
                "^## 5A\\. Promotion Classification$(.*?)^## ",
                setOf(RegexOption.MULTILINE, RegexOption.DOT_MATCHES_ALL),
            ).find(doc) ?: error(
                "metadata-db.md has no '## 5A. Promotion Classification' section — the classification registry " +
                    "FlywayMigrationIntegrationTest parses is missing. Add the section (one row per §4 table) or " +
                    "update this test's parser if the section moved.",
            )
        val rows =
            Regex("""^\|\s*`([a-z_]+)`\s*\|\s*(promotable|environment-local|derived)\s*\|""", RegexOption.MULTILINE)
                .findAll(match.groupValues[1])
                .associate { it.groupValues[1] to it.groupValues[2] }
        if (rows.isEmpty()) {
            error(
                "metadata-db.md §5A parsed zero classification rows — the table's columns must be " +
                    "`| table | verdict | resource | version series | export key | why |` with the verdict one of " +
                    "promotable / environment-local / derived.",
            )
        }
        return rows
    }

    /** Walks up from the working directory to locate a repo file (the shared test pattern). */
    private fun repoFile(relativePath: String): java.io.File {
        var dir: java.io.File? = java.io.File("").absoluteFile
        while (dir != null) {
            val candidate = java.io.File(dir, relativePath)
            if (candidate.isFile) return candidate
            dir = dir.parentFile
        }
        error("$relativePath not found walking up from ${java.io.File("").absolutePath}")
    }

    @Test
    fun `emits no triggers but the four of the lake catalog and the reserved-name guard`() {
        // metadata-db.md §2/§7.2: updated_at is application-maintained. A generator
        // that "helpfully" adds a BEFORE UPDATE trigger contradicts the spec.
        // The exceptions are V53's (#785, dp-lake design record §8a): the lease fence on both Iceberg catalog
        // tables and the revision log on iceberg_tables. They guard writes made by a library DP does not control,
        // which no application-side check can reach. And V78's reserved-name guard on auth_providers (#1337 r18 D1),
        // which refuses a registration ID and writes nothing. Exactly these five, named; any other trigger stays red.
        val triggers =
            query(
                """
                SELECT c.relname || '.' || t.tgname
                FROM pg_trigger t
                JOIN pg_class c ON c.oid = t.tgrelid
                JOIN pg_namespace n ON n.oid = c.relnamespace
                WHERE n.nspname = 'public' AND NOT t.tgisinternal
                """.trimIndent(),
            ) { it.getString(1) }

        triggers shouldContainExactlyInAnyOrder
            listOf(
                "auth_providers.trg_auth_providers_reserved_registration_id",
                "iceberg_namespace_properties.dp_fence",
                "iceberg_tables.dp_fence",
                "iceberg_tables.dp_revlog",
                "iceberg_tables.dp_revlog_drop",
            )
    }

    @Test
    fun `every timestamp column is TIMESTAMPTZ`() {
        // metadata-db.md §2: never TIMESTAMP without time zone. flyway_schema_history
        // is Flyway's own table and is not ours to constrain.
        val naive =
            query(
                """
                SELECT table_name || '.' || column_name
                FROM information_schema.columns
                WHERE table_schema = 'public'
                  AND table_name <> 'flyway_schema_history'
                  AND data_type = 'timestamp without time zone'
                ORDER BY 1
                """.trimIndent(),
            ) { it.getString(1) }

        naive shouldBe emptyList()
    }

    @Test
    fun `the _json suffix and the JSONB type agree in both directions`() {
        // metadata-db.md §2: "The suffix is a naming rule, not a hint: a column
        // without it is not JSONB." Both directions are asserted, because either
        // half alone lets a mismatch through.
        val jsonbWithoutSuffix =
            query(
                """
                SELECT table_name || '.' || column_name FROM information_schema.columns
                WHERE table_schema = 'public' AND data_type = 'jsonb' AND column_name NOT LIKE '%\_json'
                """.trimIndent(),
            ) { it.getString(1) }

        val suffixWithoutJsonb =
            query(
                """
                SELECT table_name || '.' || column_name FROM information_schema.columns
                WHERE table_schema = 'public' AND column_name LIKE '%\_json' AND data_type <> 'jsonb'
                """.trimIndent(),
            ) { it.getString(1) }

        jsonbWithoutSuffix shouldBe emptyList()
        suffixWithoutJsonb shouldBe emptyList()
    }

    @Test
    fun `V3 creates the root_execution_id lineage index`() {
        // metadata-db §4.6/§5: one indexed query returns the whole execution family;
        // cancellation keys off root_execution_id. The exact-set test above pins the full
        // index list — this names the one V3 adds.
        val indexes =
            query(
                """
                SELECT indexname FROM pg_indexes
                WHERE schemaname = 'public' AND tablename = 'pipeline_executions'
                """.trimIndent(),
            ) { it.getString(1) }

        indexes shouldContain "idx_executions_root"
    }

    @Test
    fun `V3 refuses an execution row without root_execution_id`() {
        // metadata-db §4.6: backfilled to execution_id, NOT NULL from V3 on — family queries
        // and cancellation never special-case NULL. ExecutionRepository.create always binds it
        // (record.rootExecutionId ?: record.executionId); this pins the database floor under that.
        val userId = UUID.randomUUID()
        val pipelineId = UUID.randomUUID()
        dataSource.connection.use { connection ->
            connection
                .prepareStatement(
                    SharedE2e.withHumanDirectory(
                        "INSERT INTO users (id, email, display_name, provider, provider_subject) VALUES (?, ?, 'T', 'google', ?)",
                    ),
                ).use {
                    it.setObject(1, userId)
                    it.setString(2, "u$userId@example.com")
                    it.setString(3, "sub-$userId")
                    it.executeUpdate()
                }
            connection
                .prepareStatement(
                    """
                    INSERT INTO pipelines (id, name, display_name, owner_id, current_version, workspace_id)
                    VALUES (?, ?, 'T', ?, 1, 'defa0000-0000-0000-0000-000000000001')
                    """.trimIndent(),
                ).use {
                    it.setObject(1, pipelineId)
                    it.setString(2, "p_" + pipelineId.toString().replace("-", ""))
                    it.setObject(3, userId)
                    it.executeUpdate()
                }
            connection
                .prepareStatement(
                    "INSERT INTO pipeline_versions (pipeline_id, version, body_json, body_hash," +
                        " status, created_by, released_by, released_at) " +
                        "VALUES (?, 1, CAST('{}' AS jsonb), 'seed-hash', 'RELEASED', ?, ?, NOW())",
                ).use {
                    it.setObject(1, pipelineId)
                    it.setObject(2, userId)
                    it.setObject(3, userId)
                    it.executeUpdate()
                }

            val violation =
                shouldThrow<SQLException> {
                    connection
                        .prepareStatement(
                            """
                            INSERT INTO pipeline_executions (
                                execution_id, pipeline_id, pipeline_version, status, executed_by, triggered_via
                            ) VALUES (?, ?, 1, 'RUNNING', ?, 'REST')
                            """.trimIndent(),
                        ).use {
                            it.setObject(1, UUID.randomUUID())
                            it.setObject(2, pipelineId)
                            it.setObject(3, userId)
                            it.executeUpdate()
                        }
                }
            violation.message shouldContain "root_execution_id"
        }
    }

    @Test
    fun `V4 seeds the default workspace with the constant UUID and no creator`() {
        // metadata-db §4.11 (R1/R2): the seed carries the well-known constant — slice-1
        // repositories pin it, slice 2 finds every pin by grepping it — and created_by NULL
        // (system-provisioned; a fresh install has no user to reference).
        val rows =
            query(
                "SELECT id::TEXT || '|' || name || '|' || is_personal || '|' || COALESCE(created_by::TEXT, 'NULL')" +
                    " FROM workspaces WHERE name = 'default'",
            ) { it.getString(1) }

        rows shouldContainExactly listOf("defa0000-0000-0000-0000-000000000001|default|false|NULL")
    }

    @Test
    fun `V4 re-keys templates onto a surrogate UUID PK and template_versions follows`() {
        // metadata-db §4.8/§4.9: today's TEXT id is the `name` column; the PK and the
        // template_versions reference are the surrogate UUID. Pipeline-JSON and imports_json
        // {id, version} refs keep meaning `name` — stored payloads are not rewritten.
        val columns =
            query(
                """
                SELECT table_name || '.' || column_name || '.' || data_type
                  FROM information_schema.columns
                 WHERE table_schema = 'public'
                   AND ((table_name = 'templates' AND column_name IN ('id', 'name'))
                    OR (table_name = 'template_versions' AND column_name = 'template_id'))
                 ORDER BY 1
                """.trimIndent(),
            ) { it.getString(1) }

        columns shouldContainExactly
            listOf(
                "template_versions.template_id.uuid",
                "templates.id.uuid",
                "templates.name.text",
            )
    }

    @Test
    fun `V23 leaves the datasource OWNER column and the readonly flag, workspace_id gone`() {
        // metadata-db §4.10: V4's `workspace_id` (NULL = global) was replaced in V23 by
        // `owner_workspace_id` (NULL = an instance datasource) plus the `datasource_workspaces`
        // grant table (§4.16). Ownership and visibility were one column and are now two
        // concepts, so the column this test used to assert must be ABSENT — its presence would
        // mean the drop did not run.
        val columns =
            query(
                """
                SELECT column_name || '|' || is_nullable || '|' || COALESCE(column_default, 'NONE')
                  FROM information_schema.columns
                 WHERE table_schema = 'public' AND table_name = 'datasources'
                   AND column_name IN ('workspace_id', 'owner_workspace_id', 'is_readonly')
                 ORDER BY 1
                """.trimIndent(),
            ) { it.getString(1) }

        columns shouldContainExactly
            listOf(
                "is_readonly|NO|false",
                "owner_workspace_id|YES|NONE",
            )
    }

    @Test
    fun `V4 scopes pipeline name uniqueness per workspace, soft-deleted rows included`() {
        // metadata-db §4.4: the mechanism is unchanged — a plain UNIQUE constraint, no
        // partial index — re-keyed (workspace_id, name). The same name is legal in two
        // workspaces and violated in one, and a soft-deleted row still holds its name
        // within its workspace. The constraint name is pinned: PipelineRepository maps
        // its violation to pipeline.validation.duplicate_name.
        val userId = UUID.randomUUID()
        val secondWorkspace = UUID.randomUUID()
        dataSource.connection.use { connection ->
            connection
                .prepareStatement(
                    SharedE2e.withHumanDirectory(
                        "INSERT INTO users (id, email, display_name, provider, provider_subject) VALUES (?, ?, 'T', 'google', ?)",
                    ),
                ).use {
                    it.setObject(1, userId)
                    it.setString(2, "u$userId@example.com")
                    it.setString(3, "sub-$userId")
                    it.executeUpdate()
                }
            connection
                .prepareStatement(
                    "INSERT INTO workspaces (id, name, display_name, created_by) VALUES (?, 'second', 'Second', ?)",
                ).use {
                    it.setObject(1, secondWorkspace)
                    it.setObject(2, userId)
                    it.executeUpdate()
                }

            fun insertPipeline(
                name: String,
                workspaceId: UUID,
            ) {
                connection
                    .prepareStatement(
                        """
                        INSERT INTO pipelines (id, name, display_name, owner_id, current_version, workspace_id)
                        VALUES (?, ?, 'T', ?, 1, ?)
                        """.trimIndent(),
                    ).use {
                        it.setObject(1, UUID.randomUUID())
                        it.setString(2, name)
                        it.setObject(3, userId)
                        it.setObject(4, workspaceId)
                        it.executeUpdate()
                    }
            }

            insertPipeline("shared_name", DEFAULT_WORKSPACE_UUID)
            insertPipeline("shared_name", secondWorkspace) // legal across workspaces
            shouldThrow<SQLException> { insertPipeline("shared_name", DEFAULT_WORKSPACE_UUID) }
                .message shouldContain "uq_pipelines_workspace_name"

            // 101/D59: names are unique FOREVER — every version DISCARDED (the derived
            // retired state since V19) keeps the name taken exactly like a live row; there
            // is no is_deleted column to set any more.
            insertPipeline("retired_name", DEFAULT_WORKSPACE_UUID)
            connection.createStatement().use {
                it.executeUpdate(
                    """
                    UPDATE pipeline_versions SET status = 'DISCARDED', discarded_at = NOW()
                     WHERE pipeline_id = (SELECT id FROM pipelines WHERE name = 'retired_name')
                    """.trimIndent(),
                )
            }
            insertPipeline("retired_name", secondWorkspace) // legal in the other workspace
            shouldThrow<SQLException> { insertPipeline("retired_name", DEFAULT_WORKSPACE_UUID) }
                .message shouldContain "uq_pipelines_workspace_name"
        }
    }

    @Test
    fun `V76 creates promotion transport tables with deferred FK and strict checks`() {
        val tables = listOf("promotion_send", "promotion_receive", "promotion_receipt", "promotion_staged_version")
        val triggers =
            query(
                "SELECT tgname FROM pg_trigger t JOIN pg_class c ON c.oid = t.tgrelid " +
                    "JOIN pg_namespace n ON n.oid = c.relnamespace " +
                    "WHERE n.nspname = 'public' AND NOT t.tgisinternal AND c.relname IN " +
                    "('promotion_send','promotion_receive','promotion_receipt','promotion_staged_version')",
            ) { it.getString(1) }
        triggers shouldBe emptyList()

        val stagedChecks =
            query(
                "SELECT pg_get_constraintdef(c.oid) FROM pg_constraint c JOIN pg_class t ON t.oid = c.conrelid " +
                    "WHERE t.relname = 'promotion_staged_version' AND c.contype = 'c'",
            ) { it.getString(1) }
        stagedChecks.none { "DRAFT" in it || "RELEASED" in it } shouldBe true

        val deferred =
            query(
                "SELECT condeferrable, condeferred FROM pg_constraint WHERE conname = 'fk_promotion_staged_version_receipt'",
            ) { it.getBoolean(1) to it.getBoolean(2) }.single()
        deferred shouldBe (true to true)

        probeV76ConstraintsInRolledBackTx()
        tables.forEach { t -> columnsOf(t).isNotEmpty() shouldBe true }
    }

    @Suppress("LongMethod") // one linear probe in a rolled-back transaction
    private fun probeV76ConstraintsInRolledBackTx() {
        dataSource.connection.use { conn ->
            conn.autoCommit = false
            try {
                val userId = UUID.randomUUID()
                val opId = UUID.randomUUID()
                val subId = UUID.randomUUID()
                val digest = "a".repeat(64)
                conn.createStatement().use { st ->
                    st.executeUpdate(
                        SharedE2e.withHumanDirectory(
                            "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) " +
                                "VALUES ('$userId', 'v76-$userId@example.test', 'V76 Probe', 'test', 'v76-$userId', TRUE, TRUE)",
                        ),
                    )
                    st.executeUpdate(
                        "INSERT INTO promotion_staged_version (" +
                            "workspace_id, family, canonical_identity, logical_name, display_name, version, " +
                            "portable_bytes, body_hash, format_version, pins_json, local_requirements_json, impact_facts_json, " +
                            "source_operation_id, source_step_id) VALUES (" +
                            "'$DEFAULT_WORKSPACE_UUID', 'pipeline', 'id1', 'n1', 'N1', 1, " +
                            "'\\x7b7d', '$digest', 1, '[]'::jsonb, '[]'::jsonb, '{}'::jsonb, '$opId', 1)",
                    )
                    st.executeUpdate(
                        "INSERT INTO promotion_receive (" +
                            "workspace_id, operation_id, peer_actor_id, peer_key_id, target_deployment, " +
                            "plan_sha256, next_expected_step) VALUES (" +
                            "'$DEFAULT_WORKSPACE_UUID', '$opId', '$userId', 'system_promotion_peer', 'uat', '$digest', 2)",
                    )
                    st.executeUpdate(
                        "INSERT INTO promotion_receipt (" +
                            "workspace_id, operation_id, step_id, family, format_version, payload_sha256, receipt_bytes) VALUES (" +
                            "'$DEFAULT_WORKSPACE_UUID', '$opId', 1, 'pipeline', 1, '$digest', '\\x7b7d')",
                    )
                    st.executeUpdate("SET CONSTRAINTS fk_promotion_staged_version_receipt IMMEDIATE")

                    val sp1 = conn.setSavepoint("sp1")
                    shouldThrow<SQLException> {
                        st.executeUpdate(
                            "UPDATE promotion_receive SET stopped_step = 1, stopped_payload_sha256 = '$digest' " +
                                "WHERE workspace_id = '$DEFAULT_WORKSPACE_UUID' AND operation_id = '$opId'",
                        )
                    }.message shouldContain "chk_promotion_receive_stopped"
                    conn.rollback(sp1)

                    val sp2 = conn.setSavepoint("sp2")
                    shouldThrow<SQLException> {
                        st.executeUpdate(
                            "INSERT INTO promotion_send (" +
                                "workspace_id, operation_id, submission_id, actor_id, target_identity, " +
                                "selected_roots_json, plan_sha256, step_pushes_json, receipts_json, plan_summary_json, " +
                                "next_step, pending_step, pending_intent, status) VALUES (" +
                                "'$DEFAULT_WORKSPACE_UUID', '$opId', '$subId', '$userId', 'http://uat.test', " +
                                "'{}'::jsonb, '$digest', '[]'::jsonb, '{}'::jsonb, '{}'::jsonb, 1, 1, NULL, 'running')",
                        )
                    }.message shouldContain "chk_promotion_send_pending"
                    conn.rollback(sp2)
                }
            } finally {
                conn.rollback()
            }
        }
    }

    @Test
    fun `V84 rehearsal A - runtime grants, the pair's constraint, and a rollback that refuses before its first change`() {
        val rig = rehearsal.value
        rig.clone("a") { database ->
            database.migrate("84")
            val used = rig.workspace(database, "first")
            val refused = { fence: Long?, operation: UUID?, sequence: Long ->
                val problem =
                    shouldThrow<DataIntegrityViolationException> { rig.marker(database, used, sequence, fence, operation) }
                problem.message shouldContain "chk_site_continuity_first_use"
            }
            refused(1, null, 0)
            refused(null, UUID.randomUUID(), 0)
            refused(1, UUID.randomUUID(), 1)

            rig.marker(database, used, 0, 1, UUID.randomUUID()) shouldBe 1
            withClue("a live record") { refusesUntouched(database, "a first use is still recorded") }
            database.runtime.update(
                "UPDATE site_continuity SET committed_sequence = 1, first_use_fence = NULL, first_use_operation_id = NULL " +
                    "WHERE workspace_id = ?",
                used,
            ) shouldBe 1
            val denied = shouldThrow<Exception> { database.runtime.update("DELETE FROM site_continuity WHERE workspace_id = ?", used) }
            generateSequence<Throwable>(denied) { it.cause }.filterIsInstance<SQLException>().first().sqlState shouldBe "42501"

            historyTwins(database)
        }
    }

    /** Each twin differs from the clean, rollback-ready database in one member of the migration history. */
    private fun historyTwins(database: FirstUseMigrationRig.Database) {
        val clean = database.state()
        val row = "UPDATE flyway_schema_history SET"
        val restore = "WHERE version = '84'"
        val later =
            "INSERT INTO flyway_schema_history(installed_rank, version, description, type, script, checksum, installed_by, " +
                "execution_time, success) SELECT installed_rank + 1, '85', 'later', type, 'V85__later.sql', 1, installed_by, 0, TRUE " +
                "FROM flyway_schema_history WHERE version = '84'"
        val shipped = "does not record exactly the shipped V84"
        listOf(
            Triple(later, "DELETE FROM flyway_schema_history WHERE version = '85'", "later migrations are still applied"),
            Triple("$row script = 'V84__other.sql' $restore", "$row script = 'V84__site_first_use.sql' $restore", shipped),
            Triple("$row success = FALSE $restore", "$row success = TRUE $restore", shipped),
            Triple("$row checksum = checksum + 1 $restore", "$row checksum = checksum - 1 $restore", shipped),
        ).forEach { (damage, repair, reason) ->
            withClue(damage) {
                database.migrator.update(damage) shouldBe 1
                refusesUntouched(database, reason)
                database.migrator.update(repair) shouldBe 1
                database.state() shouldBe clean
            }
        }
    }

    private fun refusesUntouched(
        database: FirstUseMigrationRig.Database,
        reason: String,
    ) {
        val before = database.state()
        shouldThrow<SQLException> { database.rollback() }.message shouldContain reason
        database.state() shouldBe before
        database.firstUseColumns() shouldBe 2
    }

    @Test
    fun `V84 rehearsal B - up, down and up again keeps every V83 row byte for byte`() {
        val rig = rehearsal.value
        val checksum = FirstUseMigrationRig.checksum("V84__site_first_use.sql")
        Regex("""checksum = (-?\d+)""")
            .findAll(FirstUseMigrationRig.documented())
            .map { it.groupValues[1].toInt() }
            .toList() shouldBe listOf(checksum, checksum)
        rig.baseline.mapValues { it.value.substringBefore(':').toInt() } shouldBe
            mapOf("workspaces" to 2, "pipelines" to 6, "templates" to 20, "site_continuity" to 2, "site_operations" to 2)
        rig.clone("b") { database ->
            val migrated = {
                database.migrate("84")
                database.evidence() shouldBe rig.baseline
                database.history() shouldBe listOf("84|V84__site_first_use.sql|SQL|$checksum|true")
                database.migrator.queryForObject(
                    "SELECT count(*) FROM site_continuity WHERE first_use_fence IS NULL AND first_use_operation_id IS NULL",
                    Int::class.java,
                ) shouldBe 2
            }
            val before = database.state()
            migrated()
            database.rollback()
            database.state() shouldBe before
            database.history() shouldBe emptyList()
            database.firstUseColumns() shouldBe 0
            migrated()
        }
    }

    @Test
    fun `V84 rehearsal C - a V83 startup refuses the pending first use that V84 settles without loss`() {
        val rig = rehearsal.value
        rig.clone("c") { database ->
            rig.witness.verifyAsV83(database.runtime)
            database.migrate("84")
            val used = rig.workspace(database, "interrupted")
            val peer = RehearsalPeer(rig, database)
            peer.seedDesigns(used)
            val operation = peer.stoppedBeforeSettlement(used)
            val written = database.evidence()

            withClue("V84 starts over the pending operation, V83 does not") {
                peer.start()
                shouldThrow<IllegalStateException> { rig.witness.verifyAsV83(database.runtime) }
                    .message shouldBe "V83 startup: PENDING"
            }
            withClue("the block cannot see the witness: run too early it leaves the V83 startup to refuse") {
                database.rollback()
                shouldThrow<IllegalStateException> { rig.witness.verifyAsV83(database.runtime) }
                    .message shouldBe "V83 startup: PENDING"
                database.migrate("84")
                database.evidence() shouldBe written
                peer.receipt(used) shouldBe "$operation|1|COMMITTED"
            }

            peer.recover()
            rig.witness.prefix(used).state shouldBe WorkspacePrefix.State.READY
            rig.witness
                .prefix(used)
                .markers
                ?.metadata
                ?.committedSequence shouldBe 1L
            database.rollback()
            database.firstUseColumns() shouldBe 0
            rig.witness.verifyAsV83(database.runtime)
            peer.verifyRetained()
            database.evidence() shouldBe written
            peer.receipt(used) shouldBe "$operation|1|COMMITTED"
            peer.effect(used) shouldBe "After"
        }
    }

    @Test
    fun `configuration migration admits linked history and refuses broken identities`() {
        val database = ConfigurationBootDatabase("configuration_schema")
        database.migrateThrough("80")
        val fixture = ConfigurationSchemaFixture(database.migrator)
        fixture.commitHistory()
        fixture.rejectInvalidChanges()
    }

    private fun <T> query(
        sql: String,
        row: (ResultSet) -> T,
    ): List<T> =
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(sql).use { rs ->
                    buildList { while (rs.next()) add(row(rs)) }
                }
            }
        }

    companion object {
        /** The populated V83 installation the V84 rehearsals copy, built by the first of them. */
        private val rehearsal = lazy { FirstUseMigrationRig() }

        private const val ID = "gen_random_uuid()"

        /** Six cases for each of the three person shapes of a bounded check, four for the four others, three per shape of nobody. */
        const val ACCOUNT_CASES = 3 * 6 + 4 * 4 + 3 * 3

        private val ACCOUNT_SHAPES =
            listOf(
                AccountShape("oauth_system_ceremonies", "chk_oauth_system_ceremonies_account", listOf(emptyMap()), emptyList(), true),
                AccountShape("oauth_codes", "chk_oauth_codes_account", listOf(emptyMap()), emptyList(), true),
                AccountShape(
                    "oauth_attempts",
                    "chk_oauth_attempts_member",
                    listOf(mapOf("member_id" to ID, "ceremony_id" to ID)),
                    listOf(mapOf("member_id" to "NULL", "ceremony_id" to "NULL")),
                    true,
                ),
                AccountShape(
                    "oauth_families",
                    "chk_oauth_families_kind",
                    listOf(
                        mapOf("kind" to "'code_child'", "ceremony_id" to ID, "generation" to "0"),
                        mapOf(
                            "kind" to "'consent'",
                            "ceremony_id" to ID,
                            "authority_id" to ID,
                            "authorization_id" to ID,
                            "authorization_revision" to "1",
                            "backend_client_id" to ID,
                            "generation" to "0",
                        ),
                    ),
                    listOf(mapOf("kind" to "'service'", "generation" to "0")),
                    false,
                ),
                AccountShape(
                    "oauth_grants",
                    "chk_oauth_grants_type",
                    listOf(
                        mapOf(
                            "grant_type" to "'authorization_code'",
                            "code_id" to ID,
                            "principal_type" to "'human'",
                            "ceremony_id" to ID,
                            "entry_id" to ID,
                            "provider_id" to ID,
                        ),
                        mapOf(
                            "grant_type" to "'token_exchange'",
                            "parent_grant_id" to ID,
                            "principal_type" to "'human'",
                            "ceremony_id" to ID,
                            "entry_id" to ID,
                            "provider_id" to ID,
                            "client_kid" to "'kid'",
                            "generation" to "1",
                        ),
                    ),
                    listOf(mapOf("grant_type" to "'client_credentials'", "principal_type" to "'service'", "client_kid" to "'kid'")),
                    false,
                ),
            )
        private const val PROOF_KIND = "chk_write_transitions_proof_kind"
        private const val PROOF_DIGEST = "chk_write_transitions_digest_len"
        private const val PROOF_EXPIRY = "chk_write_transitions_proof_expiry"

        private val V75_TABLES =
            listOf(
                "result_restore_state",
                "result_fill_heads",
                "result_fill_attempts",
                "result_waiters",
                "result_purge_targets",
                "result_purge_markers",
            )

        /** The module's shared containers — started on first touch, migrated by the first context's Flyway. */
        private val postgres get() = SharedE2e.postgres

        private val redis get() = SharedE2e.redis

        private const val SECRET_BYTES = 32

        /** The V15 probe's own user row — rolled back with the probe, never committed. */
        private const val KIND_PROBE_USER = "f15b0000-0000-0000-0000-000000000015"

        /** The seeded `default` workspace (metadata-db §4.11, R2) the V4 assertions pin against. */
        private val DEFAULT_WORKSPACE_UUID: UUID = UUID.fromString("defa0000-0000-0000-0000-000000000001")

        /**
         * In-process OIDC discovery (auth.md §5.2) for the configured providers — the
         * real `OidcConfig` fetches this at startup; nothing here authenticates anyone.
         */
        private val oidc = OidcDiscoveryStub()

        private fun randomSecret(): String =
            Base64
                .getEncoder()
                .encodeToString(ByteArray(SECRET_BYTES).also { SecureRandom().nextBytes(it) })

        /**
         * The OIDC property block every full-context test in this module needs (P7):
         * the provider list is re-declared in full — Spring takes a bound list wholesale
         * from the highest-precedence source containing any element of it, and BOTH
         * indices must be covered because a lookup for an index absent here falls
         * through to application.yml's `${GOOGLE_CLIENT_ID}` placeholder, which
         * resolves to nothing in tests. (application.yml ships google only; the
         * second entry here merely exercises multi-provider discovery against the stub.)
         */
        internal fun oidcProperties(registry: DynamicPropertyRegistry) {
            listOf("google", "microsoft").forEachIndexed { index, name ->
                registry.add("datapipelines.auth.oidc.providers[$index].name") { name }
                registry.add("datapipelines.auth.oidc.providers[$index].client-id") { "test-$name-client-id" }
                registry.add("datapipelines.auth.oidc.providers[$index].client-secret") { "test-$name-client-secret" }
                registry.add("datapipelines.auth.oidc.providers[$index].issuer-uri") { oidc.issuerFor(name) }
                registry.add("datapipelines.auth.oidc.providers[$index].display-name") { "Test $name" }
            }
            registry.add("datapipelines.auth.base-url") { "http://localhost:8080" }
        }

        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) {
            // Random management port — see observability.md §4.2.
            registry.add("management.server.port") { "0" }

            registry.add("spring.datasource.url") { postgres.jdbcUrl }
            registry.add("spring.datasource.username") { postgres.username }
            registry.add("spring.datasource.password") { postgres.password }

            registry.add("datapipelines.redis.password") { "" }
            registry.add("datapipelines.redis.host") { redis.host }
            registry.add("datapipelines.redis.port") { SharedE2e.redisPort }

            // Generated per run — no literal secret in any test fixture (HIGH-2).
            registry.add("datapipelines.jwt.secret") { randomSecret() }
            registry.add("datapipelines.db.encryption-key") { randomSecret() }

            oidcProperties(registry)
        }

        @JvmStatic
        @AfterAll
        fun tearDown() {
            oidc.close()
            if (rehearsal.isInitialized()) rehearsal.value.close()
        }
    }
}

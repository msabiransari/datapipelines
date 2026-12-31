package co.datapipelines.integration

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate
import java.sql.SQLException
import java.util.UUID

/** Exercises the configuration schema with the supplied database login. */
internal class ConfigurationSchemaFixture(
    private val jdbc: JdbcTemplate,
) {
    private val generation = UUID.randomUUID()
    private val rotated = UUID.randomUUID()
    private val operation = UUID.randomUUID()
    private val boot = UUID.randomUUID()

    fun commitHistory() {
        val descriptor =
            """
            {"key":"datapipelines.fixture.window-days","aliases":[],"category":"Schema fixture","label":"Window",
            "description":"A bounded fixture duration.","example":7,"example_help":"Only changes the fixture.",
            "type":"integer","unit":"days","constraints":{"min":1,"max":36500},"default":{"kind":"literal","value":14},
            "scope":"installation","owner":"database","change_via":"configuration","apply_mode":"next_request"}
            """.trimIndent()
        jdbc.update(
            """
            INSERT INTO public.system_config_settings (key, version, policy, release_json, descriptor_json)
            VALUES ('datapipelines.fixture.window-days', 1, 'BOTH',
                CAST(? AS jsonb) || '{"version":1,"minimum_reader_version":1,"policy":"BOTH"}'::jsonb, CAST(? AS jsonb))
            """.trimIndent(),
            descriptor,
            descriptor,
        ) shouldBe 1

        revision(generation, 1, "import", null, null)
        revision(generation, 2, "upgrade", generation, 1)
        revision(generation, 3, "save", generation, 2)
        revision(generation, 4, "repair", generation, 3)
        revision(rotated, 1, "rotate", generation, 4)
        jdbc.update(
            """
            UPDATE public.system_config_state SET first_run = FALSE, generation = ?, head_revision = 1,
                initialized_at = CURRENT_TIMESTAMP WHERE singleton_key = 1
            """.trimIndent(),
            rotated,
        ) shouldBe 1

        appendReceipt()
        jdbc.queryForObject("SELECT result_generation FROM public.system_config_commands", UUID::class.java) shouldBe rotated
        appendReport()
    }

    fun rejectInvalidChanges() {
        reject("23514", "chk_system_config_state_singleton") {
            jdbc.update("INSERT INTO public.system_config_state (singleton_key, first_run) VALUES (2, TRUE)")
        }
        reject("23514", "chk_system_config_state_initialization") {
            jdbc.update("UPDATE public.system_config_state SET generation = NULL WHERE singleton_key = 1")
        }
        reject("23503", "fk_system_config_state_head") {
            jdbc.update("UPDATE public.system_config_state SET head_revision = 99 WHERE singleton_key = 1")
        }
        reject("23505", "pk_system_config_commands") { appendReceipt() }
        jdbc.queryForObject(
            "SELECT generation FROM public.system_config_state WHERE singleton_key = 1 AND NOT first_run AND head_revision = 1",
            UUID::class.java,
        ) shouldBe rotated
        jdbc.queryForObject("SELECT count(*) FROM public.system_config_revisions", Int::class.java) shouldBe 5
        jdbc.queryForObject("SELECT count(*) FROM public.system_config_audit", Int::class.java) shouldBe 5
        jdbc.queryForObject("SELECT count(*) FROM public.system_config_commands", Int::class.java) shouldBe 1
    }

    /** The same linked target and empty changes must permit a refusal and reject a success. */
    fun checkPreviewAudit() {
        val correlation = UUID.randomUUID()
        val insert =
            """
            INSERT INTO public.system_config_audit
                (actor, action, generation, revision, changes_json, outcome, reason_code, correlation_id)
            SELECT 'operator', 'preview', generation, head_revision, '[]', ?, ?, ?
            FROM public.system_config_state WHERE singleton_key = 1
            """.trimIndent()
        jdbc.update(insert, "failure", "unavailable", correlation) shouldBe 1
        jdbc.queryForObject(
            "SELECT reason_code FROM public.system_config_audit WHERE correlation_id = ? AND action = 'preview' AND outcome = 'failure'",
            String::class.java,
            correlation,
        ) shouldBe "unavailable"
        reject("23514", "chk_system_config_audit_action") {
            jdbc.update(insert, "success", null, UUID.randomUUID())
        }
    }

    private fun revision(
        identity: UUID,
        revision: Long,
        action: String,
        parentGeneration: UUID?,
        parentRevision: Long?,
    ) {
        jdbc.update(
            """
            INSERT INTO public.system_config_revisions
                (generation, revision, versions_json, minimum_reader_version, values_json, origins_json,
                 parent_generation, parent_revision, actor, action)
            VALUES (?, ?, '{"datapipelines.fixture.window-days":1}', 1, '{"datapipelines.fixture.window-days":14}',
                '{"datapipelines.fixture.window-days":{"value":14,"input_kind":"packaged_default","alias":null,"initial_absent":false}}',
                ?, ?, 'fixture:operator', ?)
            """.trimIndent(),
            identity,
            revision,
            parentGeneration,
            parentRevision,
            action,
        ) shouldBe 1
        val changes =
            """
            [{"key":"fixture.a","action":"set","before":{"version":1,"value":1},"after":{"version":1,"value":2}},
             {"key":"fixture.b","action":"reset","before":{"version":1,"value":1},"after":{"version":1,"value":2}},
             {"key":"fixture.c","action":"restore","before":{"version":1,"value":1},"after":{"version":1,"value":2}},
             {"key":"fixture.d","action":"define","before":null,"after":{"version":1}},
             {"key":"fixture.e","action":"both","before":null,"after":{"version":1,"value":2}}]
            """.trimIndent()
        jdbc.update(
            """
            INSERT INTO public.system_config_audit (actor, action, generation, revision, changes_json, outcome, correlation_id)
            VALUES ('fixture:operator', ?, ?, ?, CAST(? AS jsonb), 'success', ?)
            """.trimIndent(),
            action,
            identity,
            revision,
            changes,
            UUID.randomUUID(),
        ) shouldBe 1
    }

    private fun appendReceipt() {
        jdbc.update(
            """
            INSERT INTO public.system_config_commands
                (request_generation, operation_id, base_revision, actor, action, command_json,
                 result_generation, result_revision, receipt_json)
            VALUES (?, ?, 4, 'fixture:operator', 'rotate', '{"backup_ref":"fixture-backup"}', ?, 1,
                jsonb_build_object('head_revision', 1, 'new_generation', CAST(? AS uuid)))
            """.trimIndent(),
            generation,
            operation,
            rotated,
            rotated,
        ) shouldBe 1
    }

    private fun appendReport() {
        jdbc.update(
            """
            INSERT INTO public.system_config_instances
                (generation, boot_id, instance_id, build_id, report_sequence, applied_revision,
                 attempted_revision, observations_json, health, sampled_at, attempted_at, expires_at, prune_at)
            VALUES (?, ?, 'fixture', 'test', 1, 1, 1, '{}', 'applied', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP,
                CURRENT_TIMESTAMP + INTERVAL '30 seconds', CURRENT_TIMESTAMP + INTERVAL '1 day')
            """.trimIndent(),
            rotated,
            boot,
        ) shouldBe 1
        jdbc.update(
            """
            UPDATE public.system_config_instances SET report_sequence = 2, retired_at = CURRENT_TIMESTAMP,
                prune_at = CURRENT_TIMESTAMP + INTERVAL '1 day' WHERE generation = ? AND boot_id = ? AND report_sequence = 1
            """.trimIndent(),
            rotated,
            boot,
        ) shouldBe 1
        jdbc.queryForObject(
            "SELECT report_sequence FROM public.system_config_instances WHERE generation = ? AND boot_id = ? AND retired_at IS NOT NULL",
            Long::class.java,
            rotated,
            boot,
        ) shouldBe 2L
    }

    private fun reject(
        state: String,
        constraint: String,
        statement: () -> Unit,
    ) {
        val failure = shouldThrow<DataIntegrityViolationException>(statement)
        val cause = failure.mostSpecificCause as SQLException
        cause.sqlState shouldBe state
        cause.message.orEmpty() shouldContain constraint
    }
}

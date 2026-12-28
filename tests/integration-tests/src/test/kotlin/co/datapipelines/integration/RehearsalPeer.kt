package co.datapipelines.integration

import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.DesignFleetFence
import co.datapipelines.application.pages.DesignWriter
import co.datapipelines.application.pages.PagesRecoverySweep
import co.datapipelines.application.promotion.PromotionStagedVersionRepository
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.PortableDesign
import co.datapipelines.pages.witness.WitnessKind
import co.datapipelines.typesystem.guard.MetadataWriterGuard
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.util.UUID

/** One V84 process of the rehearsal: its writer, its sweep and its startup over one database and the shared witness. */
internal class RehearsalPeer(
    private val rig: FirstUseMigrationRig,
    database: FirstUseMigrationRig.Database,
) {
    private val runtime = database.runtime
    private val transactions = TransactionTemplate(DataSourceTransactionManager(checkNotNull(runtime.dataSource)))
    private val witness = rig.witness
    private val rules = DesignCompatibility(witness.fleet, witness.startup().continuity(witness.fleet, runtime), witness.authority)
    private val staged = PromotionStagedVersionRepository(NamedParameterJdbcTemplate(runtime))
    private var now = 0L

    /** Verified admission over the whole installation, as a starting process runs it. */
    fun start() {
        witness.startup().verify(witness.fleet, runtime) { verifyRetained() }
    }

    fun verifyRetained() {
        rules.verifyRetained(runtime, staged)
    }

    /** The first change of [workspace] commits, and the process stops before the witness hears of it. */
    fun stoppedBeforeSettlement(workspace: UUID): UUID {
        val writer = DesignWriter(MetadataWriterGuard.NONE, transactions, runtime, DesignFleetFence(runtime, BUDGET), rules)
        witness.stopBefore = WitnessKind.SETTLE
        shouldThrow<ProcessStopped> {
            writer.mutate(DesignAddress(workspace, DesignKind.PAGE, UUID.randomUUID()), {}) {
                runtime.update("UPDATE workspaces SET display_name = 'After' WHERE id = ?", workspace)
            }
        }
        witness.stopBefore = null
        runtime.queryForObject(
            "SELECT count(*) FROM site_continuity WHERE first_use_fence IS NOT NULL OR first_use_operation_id IS NOT NULL",
            Int::class.java,
        ) shouldBe 0
        return checkNotNull(witness.prefix(workspace).pending).operationId
    }

    /** Two ticks of one sweep, far enough apart that the second one acts. */
    fun recover() {
        val sweep = PagesRecoverySweep(rules, transactions, runtime, AGE, clock = { now })
        sweep.tick().awaiting shouldBe 1
        now += AGE.toNanos()
        sweep.tick().recovered shouldBe 1
    }

    fun receipt(workspace: UUID): String? =
        runtime.queryForObject(
            "SELECT operation_id || '|' || reserved_sequence || '|' || status FROM site_operations WHERE workspace_id = ?",
            String::class.java,
            workspace,
        )

    fun effect(workspace: UUID): String? =
        runtime.queryForObject("SELECT display_name FROM workspaces WHERE id = ?", String::class.java, workspace)

    /** One retained page version and one staged page version, both within the fleet's catalog. */
    fun seedDesigns(workspace: UUID) {
        val page = UUID.randomUUID()
        val digest = FirstUseMigrationRig.sha256(PAGE.toByteArray())
        runtime.update("INSERT INTO pages(id, workspace_id, name, next_version) VALUES (?, ?, 'About', 2)", page, workspace) shouldBe 1
        runtime.update(
            "INSERT INTO page_versions(workspace_id, object_id, version, status, schema_format, body_json, body_hash, pins_json, " +
                "requirements_json, created_by, released_at, released_by) " +
                "VALUES (?, ?, 1, 'RELEASED', 1, ?::jsonb, ?, '[]'::jsonb, '[]'::jsonb, ?, NOW(), ?)",
            workspace,
            page,
            PAGE,
            digest,
            rig.actor,
            rig.actor,
        ) shouldBe 1
        stage(workspace)
    }

    private fun stage(workspace: UUID) {
        val bytes = """{"version":1,"definition":$PAGE,"pins":[]}""".toByteArray()
        val design = PortableDesign.decode(DesignKind.PAGE, bytes, 1, bytes.size, Int.MAX_VALUE)
        val operation = UUID.randomUUID()
        val plan = FirstUseMigrationRig.sha256(bytes)
        runtime.update(
            "INSERT INTO promotion_receive(workspace_id, operation_id, peer_actor_id, peer_key_id, target_deployment, plan_sha256, " +
                "next_expected_step) VALUES (?, ?, ?, 'rehearsal', 'uat', ?, 2)",
            workspace,
            operation,
            rig.actor,
            plan,
        ) shouldBe 1
        runtime.update(
            "INSERT INTO promotion_receipt(workspace_id, operation_id, step_id, family, format_version, payload_sha256, receipt_bytes) " +
                "VALUES (?, ?, 1, 'page', 1, ?, ?)",
            workspace,
            operation,
            plan,
            "{}".toByteArray(),
        ) shouldBe 1
        runtime.update(
            "INSERT INTO promotion_staged_version(workspace_id, family, canonical_identity, logical_name, display_name, version, " +
                "portable_bytes, body_hash, format_version, pins_json, local_requirements_json, impact_facts_json, " +
                "source_operation_id, source_step_id) VALUES (?, 'page', ?, ?, ?, 1, ?, ?, 1, '[]'::jsonb, '[]'::jsonb, " +
                "'{}'::jsonb, ?, 1)",
            workspace,
            "${design.name.toByteArray().size}:${design.name}",
            design.name,
            design.name,
            bytes,
            design.digest,
            operation,
        ) shouldBe 1
    }

    private companion object {
        const val BUDGET = 4
        val AGE: Duration = Duration.ofSeconds(30)
        val PAGE =
            """
            {"name":"About","site":"community","route":"/about","title":"About us",
             "metadata":{"description":"Who we are","index":true},"layout":"single-column@1",
             "theme":{"preset":"light"},"access_policy":"public-directory",
             "slots":{"main":[{"id":"intro","component":"heading@1","props":{"text":"Welcome"}}]},
             "parameters":{},"bindings":{}}
            """.trimIndent()
    }
}

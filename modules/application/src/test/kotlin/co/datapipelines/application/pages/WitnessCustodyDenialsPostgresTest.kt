package co.datapipelines.application.pages

import co.datapipelines.pages.witness.PostgresCustodyExtension
import co.datapipelines.pages.witness.WitnessRefusedException
import co.datapipelines.pages.witness.WitnessReportRecord
import co.datapipelines.pages.witness.WitnessUnavailableException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.nio.file.Path
import java.sql.SQLException
import java.util.UUID

/** Section E.3 Test 5: who may call what (`D1a`), which arguments a caller may vary (`D2a-arg`), and the catalog invariant (`D3`). */
class WitnessCustodyDenialsPostgresTest {
    @TempDir
    lateinit var work: Path

    @Test
    fun `D1a every login is denied each routine and write that is not its own`() {
        CustodyWitnessRig(CustodyBackend.POSTGRES, work).use { rig ->
            rig.held(UUID.randomUUID())
            val before = rig.head()
            role("cr_app") { application ->
                CustodyPostgres.admin.execute("""ALTER ROLE "$application" PASSWORD 'custody-rig'""")
                val all = CUSTODIAN + RUNTIME
                for ((login, denied) in mapOf(rig.pg.runtime to CUSTODIAN, rig.pg.operator to RUNTIME, application to all)) {
                    denied.forEach { withClue("$login calls $it") { call(rig.pg, login, it) shouldBe DENIED } }
                }
                CUSTODIAN.forEach { withClue("custodian calls $it") { call(rig.pg, rig.pg.operator, it) shouldNotBe DENIED } }
                RUNTIME.forEach { withClue("runtime calls $it") { call(rig.pg, rig.pg.runtime, it) shouldNotBe DENIED } }
                for (statement in structuralWrites(rig.pg)) {
                    listOf(rig.pg.runtime, rig.pg.operator, application).forEach { login ->
                        withClue("$login runs $statement") { failure(rig.pg, login, statement) shouldBe DENIED }
                    }
                    withClue("owner runs $statement") { ownerMay(rig.pg, statement) }
                }
            }
            rig.head() shouldBe before
            TABLES.sumOf { rig.pg.count(it) } shouldBe 0
            (rig.port as PostgresCustodyExtension).verifyInstalled()
        }
    }

    @ParameterizedTest
    @EnumSource(CustodyBackend::class)
    internal fun `D2a-arg one substituted argument refuses with no write and the exact arguments then succeed`(backend: CustodyBackend) {
        CustodyWitnessRig(backend, work).use { rig ->
            val workspace = UUID.randomUUID()
            val other = UUID.randomUUID()
            rig.held(workspace)
            rig.held(other)
            val evidence = rig.report(workspace)
            val report = rig.port.findReport(evidence).shouldNotBeNull()
            val sibling = rig.port.findReport(rig.report(other)).shouldNotBeNull()
            val head = rig.head()
            val site = UUID.randomUUID()

            for ((argument, changed) in substitutions(report, sibling)) {
                withClue(argument) {
                    shouldThrow<WitnessRefusedException> { rig.port.beginReconciliation(changed, site, 1L, UUID.randomUUID()) }
                    rig.port.pendingOperation(evidence).shouldBeNull()
                    rig.port.pendingOperation(sibling.evidenceId).shouldBeNull()
                }
            }
            val operation = UUID.randomUUID()
            rig.port.beginReconciliation(report, site, 1L, operation) shouldBe operation
            verifyBoundArguments(rig, report, sibling, site, operation)
            rig.head() shouldBe head
            rig.port.reconciledRelease(evidence, operation, report.canonicalReleasePayload).sequence shouldBe head.sequence + 1
        }
    }

    private fun substitutions(
        report: WitnessReportRecord,
        sibling: WitnessReportRecord,
    ) = mapOf(
        "evidence" to report.copy(evidenceId = UUID.randomUUID()),
        "installation" to report.copy(installation = UUID.randomUUID()),
        "workspace" to report.copy(workspaceId = sibling.workspaceId),
        "hold generation" to report.copy(holdGeneration = sibling.holdGeneration),
        "manifest digest" to report.copy(manifestDigest = "f".repeat(report.manifestDigest.length)),
    )

    @Suppress("LongParameterList")
    private fun verifyBoundArguments(
        rig: CustodyWitnessRig,
        report: WitnessReportRecord,
        sibling: WitnessReportRecord,
        site: UUID,
        operation: UUID,
    ) {
        val evidence = report.evidenceId
        val port = rig.port
        val stranger = UUID.randomUUID()
        val refused =
            mapOf<String, () -> Unit>(
                "another site" to { port.beginReconciliation(report, stranger, 1L, operation) },
                "another revision" to { port.beginReconciliation(report, site, 2L, operation) },
                "an operation of another report" to { port.beginReconciliation(sibling, site, 1L, operation) },
                "consume by another operation" to { port.consumeReport(evidence, stranger) },
                "step of an unknown operation" to { port.recordStep(stranger, "probe", byteArrayOf(1)) },
                "release before consume" to { port.reconciledRelease(evidence, operation, report.canonicalReleasePayload) },
            )
        refused.forEach { (name, call) -> withClue(name) { shouldThrow<WitnessRefusedException> { call() } } }
        port.pendingOperation(evidence) shouldBe operation
        port.pendingOperation(sibling.evidenceId).shouldBeNull()
        port
            .findReport(evidence)
            .shouldNotBeNull()
            .consumedBy
            .shouldBeNull()
        port.recordStep(operation, "probe", byteArrayOf(1))
        shouldThrow<WitnessRefusedException> { port.recordStep(operation, "probe", byteArrayOf(2)) }
        port.consumeReport(evidence, operation)
        shouldThrow<WitnessRefusedException> { port.reconciledRelease(evidence, stranger, report.canonicalReleasePayload) }
        shouldThrow<WitnessRefusedException> { port.reconciledRelease(evidence, operation, sibling.canonicalReleasePayload) }
        rig.releases() shouldBe 0
    }

    @Test
    fun `D3 each single catalog drift closes both callers while the base protocol still answers`() {
        CustodyWitnessRig(CustodyBackend.POSTGRES, work).use { rig ->
            val extensions = listOf(rig.port, rig.writer).map { it as PostgresCustodyExtension }
            role("cr_unrelated") { unrelated ->
                role("cr_unused", "NOLOGIN") { group ->
                    val drifts = drifts(rig.pg, unrelated, group)
                    drifts shouldHaveSize DRIFTS
                    extensions.forEach { it.verifyInstalled() }
                    for (drift in drifts) {
                        drift.apply.forEach { rig.pg.execute(drift.login, it) }
                        withClue(drift.name) {
                            extensions.forEach { shouldThrow<WitnessUnavailableException> { it.verifyInstalled() } }
                            if (drift.baseUntouched) rig.runtime.observe(rig.scope(UUID.randomUUID()))
                        }
                        drift.revert.forEach { rig.pg.execute(drift.login, it) }
                        withClue("reverted ${drift.name}") { extensions.forEach { it.verifyInstalled() } }
                    }
                }
            }
        }
    }

    private class Drift(
        val name: String,
        val login: String,
        val apply: List<String>,
        val revert: List<String>,
        val baseUntouched: Boolean = true,
    )

    private fun drifts(
        pg: CustodyPostgres,
        unrelated: String,
        group: String,
    ): List<Drift> = grantDrifts(pg, unrelated, group) + membershipDrifts(pg, unrelated, group) + objectDrifts(pg)

    private fun grantDrifts(
        pg: CustodyPostgres,
        unrelated: String,
        group: String,
    ): List<Drift> {
        fun grant(
            what: String,
            to: String,
        ) = Drift("$what to $to", pg.owner, listOf("GRANT $what TO $to"), listOf("REVOKE $what FROM $to"))

        fun defaults(where: String) =
            "ALTER DEFAULT PRIVILEGES FOR ROLE \"${pg.owner}\" $where".let {
                Drift(
                    "default table privilege $where",
                    pg.owner,
                    listOf("$it GRANT SELECT ON TABLES TO \"$unrelated\""),
                    listOf("$it REVOKE SELECT ON TABLES FROM \"$unrelated\""),
                )
            }
        val schema = "ON SCHEMA \"${pg.extension}\""
        val column = "SELECT (evidence_id) ON \"${pg.extension}\".recovery_reports"
        val signature = checkNotNull(signature(pg, "record_report"))
        return listOf(
            defaults("IN SCHEMA \"${pg.extension}\""),
            defaults(""),
            grant("USAGE $schema", "PUBLIC"),
            grant("CREATE $schema", "PUBLIC"),
            grant("USAGE $schema", "\"$unrelated\""),
            grant("USAGE $schema", "\"$group\""),
            grant(column, "\"${pg.runtime}\""),
            grant(column, "\"$group\""),
            grant("EXECUTE ON FUNCTION \"${pg.extension}\".record_report($signature)", "\"${pg.runtime}\""),
        )
    }

    private fun membershipDrifts(
        pg: CustodyPostgres,
        unrelated: String,
        group: String,
    ): List<Drift> {
        fun membership(
            role: String,
            options: String,
            reach: Pair<List<String>, List<String>> = emptyList<String>() to emptyList(),
        ) = Drift(
            "$role member WITH $options",
            CustodyPostgres.server.username,
            reach.first + "GRANT \"$role\" TO \"$unrelated\" WITH $options",
            listOf("REVOKE \"$role\" FROM \"$unrelated\"") + reach.second,
        )
        val reader = listOf("GRANT pg_read_all_data TO \"$group\"") to listOf("REVOKE pg_read_all_data FROM \"$group\"")
        return listOf(
            membership(group, "INHERIT TRUE, SET FALSE, ADMIN FALSE", reader),
            membership(group, "INHERIT FALSE, SET TRUE, ADMIN FALSE", reader),
            membership(group, "INHERIT FALSE, SET FALSE, ADMIN TRUE", reader),
            membership(pg.owner, "INHERIT TRUE, SET FALSE, ADMIN FALSE"),
            membership(pg.owner, "INHERIT FALSE, SET TRUE, ADMIN FALSE"),
            membership(pg.owner, "INHERIT FALSE, SET FALSE, ADMIN TRUE"),
        )
    }

    private fun objectDrifts(pg: CustodyPostgres): List<Drift> {
        val schema = "\"${pg.extension}\""
        val body = definition(pg, "is_current_report")
        val find = "$schema.find_report(${signature(pg, "find_report")})"
        val trigger = "TABLE \"${pg.base}\".journal"
        return listOf(
            Drift("routine body", pg.owner, listOf(body.replaceFirst("RETURN false;", "RETURN true;")), listOf(body)),
            Drift(
                "missing routine",
                pg.owner,
                listOf("ALTER FUNCTION $find RENAME TO find_report_gone"),
                listOf("ALTER FUNCTION ${find.replace(".find_report(", ".find_report_gone(")} RENAME TO find_report"),
            ),
            Drift(
                "disabled release trigger",
                pg.owner,
                listOf("ALTER $trigger DISABLE TRIGGER trg_custody_v1_post_cutover_release"),
                listOf("ALTER $trigger ENABLE TRIGGER trg_custody_v1_post_cutover_release"),
            ),
        )
    }

    @Test
    fun `Plant 8b one operation binds one report by constraint, by the catalog check and by the call`() {
        CustodyWitnessRig(CustodyBackend.POSTGRES, work).use { rig ->
            val (first, second) = twoReports(rig)
            val operation = UUID.randomUUID()
            rig.port.beginReconciliation(first, UUID.randomUUID(), 1L, operation) shouldBe operation
            shouldThrow<WitnessRefusedException> { rig.port.beginReconciliation(second, UUID.randomUUID(), 1L, operation) }

            val bound = "operation_id = '$operation'"
            val duplicate =
                "INSERT INTO \"${rig.pg.extension}\".reconciliation_pending(installation, evidence_id, operation_id, site_id, " +
                    "expected_revision) VALUES ('${rig.identity.installation}', '${second.evidenceId}', '$operation', " +
                    "'${UUID.randomUUID()}', 1)"
            failure(rig.pg, rig.pg.owner, duplicate) shouldBe UNIQUE_VIOLATION
            rig.pg.count("reconciliation_pending", bound) shouldBe 1

            rig.pg.execute(
                rig.pg.owner,
                "ALTER TABLE \"${rig.pg.extension}\".reconciliation_pending DROP CONSTRAINT uq_reconciliation_pending_operation CASCADE",
            )
            shouldThrow<WitnessUnavailableException> { rig.port.beginReconciliation(second, UUID.randomUUID(), 1L, UUID.randomUUID()) }
            rig.pg.count("reconciliation_pending") shouldBe 1
            rig.pg.execute(rig.pg.owner, duplicate)
            rig.pg.count("reconciliation_pending", bound) shouldBe 2
        }
    }

    @Test
    fun `Plant 8b a directory witness binds one operation to one report`() {
        CustodyWitnessRig(CustodyBackend.DIRECTORY, work).use { rig ->
            val (first, second) = twoReports(rig)
            val operation = UUID.randomUUID()
            rig.port.beginReconciliation(first, UUID.randomUUID(), 1L, operation) shouldBe operation
            runCatching { rig.port.beginReconciliation(second, UUID.randomUUID(), 1L, operation) }
                .exceptionOrNull()
                .let { it is WitnessRefusedException } shouldBe true
            listOf(first, second).count { rig.port.pendingOperation(it.evidenceId) == operation } shouldBe 1
        }
    }

    @Test
    fun `Plant 14c a release whose pending and consumed rows are gone closes every consistency read`() {
        CustodyWitnessRig(CustodyBackend.POSTGRES, work).use { rig ->
            val report = twoReports(rig).first
            val evidence = report.evidenceId
            val operation = rig.port.beginReconciliation(report, UUID.randomUUID(), 1L, UUID.randomUUID())
            rig.port.consumeReport(evidence, operation)
            rig.port.reconciledRelease(evidence, operation, report.canonicalReleasePayload)
            val custodian = rig.writer as PostgresCustodyExtension
            custodian.verifyConsistency() shouldBe true
            rig.port
                .operationView(evidenceId = evidence)
                .shouldNotBeNull()
                .operationId shouldBe operation

            for (table in listOf("reconciliation_consumed", "reconciliation_pending")) {
                rig.pg.execute(rig.pg.owner, "DELETE FROM \"${rig.pg.extension}\".$table WHERE evidence_id = '$evidence'")
                withClue("without its $table row") {
                    custodian.verifyConsistency() shouldBe false
                    shouldThrow<WitnessUnavailableException> { rig.port.operationView(evidenceId = evidence) }
                }
            }
        }
    }

    private fun twoReports(rig: CustodyWitnessRig): Pair<WitnessReportRecord, WitnessReportRecord> {
        val workspaces = List(2) { UUID.randomUUID().also(rig::held) }
        val (first, second) = workspaces.map { rig.port.findReport(rig.report(it)).shouldNotBeNull() }
        return first to second
    }

    private fun structuralWrites(pg: CustodyPostgres): List<String> {
        val schema = "\"${pg.extension}\""
        val journal = "\"${pg.base}\".journal"
        return TABLES.flatMap { listOf("DELETE FROM $schema.$it", "ALTER TABLE $schema.$it ADD COLUMN extra int") } +
            listOf(
                "CREATE TABLE $schema.extra(value int)",
                "CREATE FUNCTION $schema.extra() RETURNS int LANGUAGE sql AS 'SELECT 1'",
                definition(pg, "is_current_report"),
                "DROP TRIGGER trg_custody_v1_post_cutover_release ON $journal",
                "ALTER TABLE $journal DISABLE TRIGGER trg_custody_v1_post_cutover_release",
                "ALTER TABLE $schema.cutover DISABLE TRIGGER trg_custody_v1_immutable_cutover",
                "INSERT INTO $journal DEFAULT VALUES",
                "DROP SCHEMA $schema CASCADE",
            )
    }

    /** The single-change control: the same statement passes the privilege check for the owner, and is rolled back. */
    private fun ownerMay(
        pg: CustodyPostgres,
        statement: String,
    ) = pg.asOwner { db ->
        db.autoCommit = false
        val state = runCatching { db.createStatement().use { it.execute(statement) } }.exceptionOrNull() as SQLException?
        db.rollback()
        (state?.message.orEmpty().contains("permission denied")) shouldBe false
    }

    private fun failure(
        pg: CustodyPostgres,
        login: String,
        statement: String,
    ): String? = (runCatching { pg.execute(login, statement) }.exceptionOrNull() as SQLException?)?.sqlState

    private fun call(
        pg: CustodyPostgres,
        login: String,
        routine: String,
    ): String? {
        val types = checkNotNull(signature(pg, routine)).split(", ").joinToString { "NULL::$it" }
        return failure(pg, login, "SELECT \"${pg.extension}\".$routine($types)")
    }

    private fun signature(
        pg: CustodyPostgres,
        routine: String,
    ): String? =
        CustodyPostgres.admin.queryForObject(
            "SELECT string_agg(pg_catalog.format_type(a.t, NULL), ', ' ORDER BY a.n) FROM pg_catalog.pg_proc p " +
                "CROSS JOIN LATERAL unnest(p.proargtypes) WITH ORDINALITY a(t, n) " +
                "WHERE p.pronamespace = to_regnamespace(?) AND p.proname = ?",
            String::class.java,
            pg.extension,
            routine,
        )

    private fun definition(
        pg: CustodyPostgres,
        routine: String,
    ): String =
        checkNotNull(
            CustodyPostgres.admin.queryForObject(
                "SELECT pg_catalog.pg_get_functiondef(oid) FROM pg_catalog.pg_proc WHERE pronamespace = to_regnamespace(?) AND proname = ?",
                String::class.java,
                pg.extension,
                routine,
            ),
        )

    private fun role(
        prefix: String,
        login: String = "LOGIN",
        block: (String) -> Unit,
    ) {
        val name = "${prefix}_${UUID.randomUUID().toString().take(8)}"
        CustodyPostgres.admin.execute("""CREATE ROLE "$name" $login""")
        try {
            block(name)
        } finally {
            CustodyPostgres.admin.execute("""DROP OWNED BY "$name" CASCADE""")
            CustodyPostgres.admin.execute("""DROP ROLE "$name"""")
        }
    }

    private companion object {
        const val DENIED = "42501"
        const val UNIQUE_VIOLATION = "23505"
        const val DRIFTS = 18
        val CUSTODIAN = listOf("record_report", "append_registered_migration_pin")
        val RUNTIME = listOf("begin_reconciliation", "record_step", "consume_report", "reconciled_release")
        val TABLES = listOf("recovery_reports", "reconciliation_pending", "reconciliation_steps", "reconciliation_consumed")
    }
}

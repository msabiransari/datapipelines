package co.datapipelines.integration

import co.datapipelines.application.admission.SettledWriteExecutionOutcome
import co.datapipelines.application.admission.WriterCompatibilityCli
import co.datapipelines.application.admission.WriterSettlementPackage
import co.datapipelines.authorization.WriterCompatibilityStatus
import co.datapipelines.authorization.WriterLookupOutcome
import co.datapipelines.authorization.WriterSettlementOutcome
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.sql.Connection
import java.sql.SQLException

/** Every way the installed v1 contract or the runtime login's rights can drift is refused by every check. */
internal class WriterDriftScenarios(
    contractHarness: WriteAdmissionContractHarness,
) {
    private val harness = contractHarness

    private class Drift(
        val name: String,
        val apply: String,
        val undo: String = "",
        val asAdmin: Boolean = false,
    )

    fun verifyEveryDriftIsRefused() {
        for (drift in DRIFTS) {
            withClue(drift.name) { verifyDrift(drift) }
        }
        assertPackagedChecksAccept()
    }

    /** PostgreSQL stores no per-schema revoke of PUBLIC's default EXECUTE, so a clean install leaves no default ACL. */
    fun verifyCleanInstallStoresNoDefaultAcl() {
        harness.reinstallCleanWriterSettlement()
        harness.countWriterTable("pg_catalog.pg_default_acl") shouldBe 0L
    }

    private fun verifyDrift(drift: Drift) {
        harness.reinstallCleanWriterSettlement()
        harness.withScenario {
            val admitted = admit("drift-${drift.name}")
            connection(drift).use { it.run(drift.apply) }
            try {
                shouldThrow<SQLException> { harness.writerRuntimeConnection().use { it.run(WriterSettlementPackage.verifySql()) } }
                shouldThrow<SQLException> { harness.writerMigratorConnection().use { it.run(WriterSettlementPackage.verifySql()) } }
                val script = harness.runPackagedSettlementScript(scriptEnv())
                (script.exitCode to script.stdout + script.stderr) shouldBe (1 to "INCOMPATIBLE\n")

                settle(admitted).shouldBeInstanceOf<WriterSettlementOutcome.WriterUnavailable>()
                lookup(admitted).shouldBeInstanceOf<WriterLookupOutcome.WriterUnavailable>()
                write(admitted).shouldBeInstanceOf<SettledWriteExecutionOutcome.Unavailable>()
                activationStatus() shouldBe WriterCompatibilityStatus.INCOMPATIBLE
                callbacks.get() shouldBe 0
                assertNothingWritten(admitted)
            } finally {
                connection(drift).use { it.run(drift.undo) }
            }
            harness.reinstallCleanWriterSettlement()
            harness.reactivate(writer)
            assertUsable("restored-${drift.name}")
        }
    }

    private fun assertPackagedChecksAccept() {
        harness.writerRuntimeConnection().use { it.run(WriterSettlementPackage.verifySql()) }
        harness.writerMigratorConnection().use { it.run(WriterSettlementPackage.verifySql()) }
        harness.runPackagedSettlementScript(scriptEnv()).stdout shouldBe "OK writer_contract_version=1\n"
    }

    private fun connection(drift: Drift): Connection =
        if (drift.asAdmin) harness.writerAdminConnection() else harness.writerMigratorConnection()

    private fun Connection.run(sql: String) {
        if (sql.isNotEmpty()) createStatement().use { it.execute(sql) }
    }

    private fun scriptEnv(): Map<String, String> =
        mapOf(
            WriterCompatibilityCli.ENV_JDBC_URL to harness.writerContainer.jdbcUrl,
            WriterCompatibilityCli.ENV_USER to RUNTIME,
            WriterCompatibilityCli.ENV_PASSWORD to WriteAdmissionContractHarness.WRITER_RUNTIME_PASSWORD,
        )

    private companion object {
        const val RUNTIME = WriteAdmissionContractHarness.WRITER_RUNTIME_USER
        const val OTHER_LOGIN = WriteAdmissionContractHarness.AUTHORED_SQL_USER
        const val MIGRATOR = WriteAdmissionContractHarness.WRITER_MIGRATOR_USER

        // The undo of an object drift is the reinstall; only role and database-wide drift outlives the schema.
        val DRIFTS =
            listOf(
                Drift(
                    name = "check-expression",
                    apply =
                        """
                        ALTER TABLE dp_settlement.receipts DROP CONSTRAINT chk_dp_settlement_receipts_digest_len;
                        ALTER TABLE dp_settlement.receipts ADD CONSTRAINT chk_dp_settlement_receipts_digest_len
                            CHECK (pg_catalog.octet_length(command_digest) >= 32);
                        """.trimIndent(),
                ),
                Drift(
                    name = "disabled-trigger",
                    apply = "ALTER TABLE dp_settlement.receipts DISABLE TRIGGER trg_dp_settlement_enforce_immutability",
                ),
                Drift(
                    name = "altered-trigger",
                    apply =
                        """
                        DROP TRIGGER trg_dp_settlement_enforce_immutability ON dp_settlement.receipts;
                        CREATE TRIGGER trg_dp_settlement_enforce_immutability BEFORE DELETE ON dp_settlement.receipts
                            FOR EACH ROW EXECUTE FUNCTION dp_settlement.enforce_immutability();
                        """.trimIndent(),
                ),
                Drift(
                    name = "column-grant",
                    apply = "GRANT SELECT (outcome) ON dp_settlement.receipts TO $RUNTIME",
                ),
                Drift(
                    name = "inherited-role",
                    apply =
                        """
                        CREATE ROLE dp_extra_1285 NOLOGIN;
                        GRANT INSERT ON dp_settlement.receipts TO dp_extra_1285;
                        GRANT dp_extra_1285 TO $RUNTIME;
                        """.trimIndent(),
                    undo = "DROP OWNED BY dp_extra_1285; DROP ROLE dp_extra_1285",
                    asAdmin = true,
                ),
                Drift(
                    name = "global-default-acl",
                    apply = "ALTER DEFAULT PRIVILEGES FOR ROLE $MIGRATOR GRANT SELECT ON TABLES TO $RUNTIME",
                    undo = "ALTER DEFAULT PRIVILEGES FOR ROLE $MIGRATOR REVOKE SELECT ON TABLES FROM $RUNTIME",
                    asAdmin = true,
                ),
                Drift(
                    name = "second-login",
                    apply = "GRANT dp_settlement_runtime TO $OTHER_LOGIN",
                    undo = "REVOKE dp_settlement_runtime FROM $OTHER_LOGIN",
                    asAdmin = true,
                ),
            )
    }
}

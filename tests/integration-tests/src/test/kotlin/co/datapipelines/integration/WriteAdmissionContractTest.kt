package co.datapipelines.integration

import co.datapipelines.application.admission.SettledWriteExecutionOutcome
import co.datapipelines.authorization.FenceDimension
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteCloseOutcome
import co.datapipelines.authorization.WriterLookupOutcome
import co.datapipelines.authorization.WriterSettlementOutcome
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Two-database PostgreSQL contract suite for #1285 (F02a — Order write admission and revocation across databases).
 *
 * Uses plain JUnit 5 (no `@SpringBootTest`) with explicit Spring `@Transactional` proxy, real metadata-backed
 * `LiveWriteAuthority`, independent autocommit `pg_stat_activity` lock observations (zero sleeps), and the
 * packaged `scripts/check-write-settlement.sh` operator script.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WriteAdmissionContractTest {
    private val harness: WriteAdmissionContractHarness by lazy { WriteAdmissionContractHarness() }
    private val helpers: WriteAdmissionContractHelpers by lazy { WriteAdmissionContractHelpers(harness) }
    private val benchmarks: WriteAdmissionBenchmarks by lazy { WriteAdmissionBenchmarks(harness) }

    @BeforeAll
    fun startHarness() {
        harness
    }

    @AfterAll
    fun stopHarness() {
        harness.close()
    }

    @BeforeEach
    fun cleanState() {
        harness.resetAllState()
    }

    @Test
    fun `gate 1 - close wins before admit and reverse across session, principal, actor, grant, and reduced binding`() {
        val cases =
            listOf(
                WriteAdmissionContractHelpers.FenceCase("session", FenceDimension.SESSION, acting = false),
                WriteAdmissionContractHelpers.FenceCase("principal_multi_device", FenceDimension.PRINCIPAL, acting = false),
                WriteAdmissionContractHelpers.FenceCase("actor", FenceDimension.ACTOR, acting = true),
                WriteAdmissionContractHelpers.FenceCase("grant", FenceDimension.GRANT, acting = false),
                WriteAdmissionContractHelpers.FenceCase("reduced_binding", FenceDimension.OPERATION_BINDING, acting = false),
            )
        for (tc in cases) {
            harness.resetAllState()
            helpers.verifyCloseFirstAndAdmitFirst(tc)
        }
    }

    @Test
    fun `gate 2 - cancellation commits before delayed claim with null receipt, zero mutation, and zero audit`() {
        val fences = harness.defaultFences()
        harness.seedLiveGrant(
            grantId = "grant-1",
            subjectId = "user-1",
            sessionId = WriteAdmissionContractHarness.DEFAULT_SESSION_ID,
            fenceTargets = fences,
        )
        harness.createApplicationContext().use { spring ->
            spring.store.provisionFences(fences.map(harness.digests::fenceKey))
            harness.createWriterFixture(spring).use { writer ->
                val admitted =
                    spring.store
                        .admit(harness.buildCommand(retryKey = "gate2-cancel"))
                        .shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
                        .record
                val settled =
                    writer.settlement.settle(
                        admitted.decisionId,
                        admitted.commandDigest,
                        WriteAdmissionContractHarness.DEFAULT_DATASOURCE_ID,
                        admitted.deadlineAt,
                    )
                settled shouldBe WriterSettlementOutcome.Cancelled

                harness.readWriterReceipt(admitted.decisionId) shouldBe ("cancelled" to null)
                harness.countWriterTable("app_settings") shouldBe 0L
                harness.countWriterTable("domain_audit") shouldBe 0L

                val callbackRan = AtomicInteger(0)
                val execOutcome =
                    writer.executeBlocking(admitted) { conn, rec ->
                        callbackRan.incrementAndGet()
                        harness.applySettingsChange(conn, rec, "theme", "should-not-run")
                    }
                execOutcome.shouldBeInstanceOf<SettledWriteExecutionOutcome.Cancelled>()
                callbackRan.get() shouldBe 0
                harness.countWriterTable("app_settings") shouldBe 0L
                harness.countWriterTable("domain_audit") shouldBe 0L
            }
        }
    }

    @Test
    fun `gate 3 - pause after claim and effect, observe blocked cancellation on pg_stat_activity, commit yields same receipt`() {
        val (execOutcome, cancelOutcome) =
            helpers.runWriterBarrierScenario(retryKey = "gate3-commit", settingValue = "committed-v1", forceRollback = false)
        val committed = execOutcome.shouldBeInstanceOf<SettledWriteExecutionOutcome.Committed>()
        val cancelCommitted = cancelOutcome.shouldBeInstanceOf<WriterSettlementOutcome.Committed>()
        cancelCommitted.receiptRef shouldBe committed.receiptRef

        harness.readWriterReceipt(committed.decisionId) shouldBe ("committed" to committed.receiptRef)
        harness.countWriterTable("app_settings", "setting_value = 'committed-v1'") shouldBe 1L
        harness.countWriterTable("domain_audit", "outcome = 'applied'") shouldBe 1L
    }

    @Test
    fun `gate 4 - same barrier then rollback leaves zero orphans, cancellation wins, retry gives zero effects`() {
        val (execOutcome, cancelOutcome) =
            helpers.runWriterBarrierScenario(retryKey = "gate4-rollback", settingValue = "rolled-back", forceRollback = true)
        val rolledBack = execOutcome.shouldBeInstanceOf<SettledWriteExecutionOutcome.FailedRolledBack>()
        cancelOutcome shouldBe WriterSettlementOutcome.Cancelled

        harness.readWriterReceipt(rolledBack.decisionId) shouldBe ("cancelled" to null)
        harness.countWriterTable("app_settings") shouldBe 0L
        harness.countWriterTable("domain_audit") shouldBe 0L

        harness.createApplicationContext().use { spring ->
            harness.createWriterFixture(spring).use { writer ->
                val adm = requireNotNull(spring.store.findAdmission(rolledBack.decisionId))
                writer
                    .executeBlocking(adm) { conn, rec -> harness.applySettingsChange(conn, rec, "theme", "retry") }
                    .shouldBeInstanceOf<SettledWriteExecutionOutcome.Cancelled>()
                harness.countWriterTable("app_settings") shouldBe 0L
            }
        }
    }

    @Test
    fun `gate 5 - locked domain predicate rejects with refusal audit, and SQL failure leaves zero durable claim or effect`() {
        val fences = harness.defaultFences(subjectId = "user-1", actorId = "actor-1")
        harness.seedLiveGrant(
            grantId = "grant-1",
            subjectId = "user-1",
            actorId = "actor-1",
            sessionId = WriteAdmissionContractHarness.DEFAULT_SESSION_ID,
            fenceTargets = fences,
        )
        harness.createApplicationContext().use { spring ->
            spring.store.provisionFences(fences.map(harness.digests::fenceKey))
            harness.createWriterFixture(spring).use { writer ->
                val actingCmd =
                    harness.buildCommand(
                        retryKey = "gate5-refuse",
                        callerKind = WriteCallerKind.HUMAN,
                        callerId = "actor-1",
                        subjectId = "user-1",
                        acting = true,
                        actorId = "actor-1",
                        fenceTargets = fences,
                    )
                val admRefuse =
                    spring.store
                        .admit(actingCmd)
                        .shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
                        .record
                val refused =
                    writer
                        .executeBlocking(admRefuse) { conn, rec ->
                            harness.applySettingsChange(conn, rec, "theme", "blocked", predicateAllowed = false)
                        }.shouldBeInstanceOf<SettledWriteExecutionOutcome.Refused>()

                harness.readWriterReceipt(admRefuse.decisionId) shouldBe ("refused" to refused.receiptRef)
                harness.countWriterTable("app_settings") shouldBe 0L
                harness.countWriterTable("domain_audit", "outcome = 'refused' AND actor_id = 'actor-1'") shouldBe 1L

                val admSqlFail =
                    spring.store
                        .admit(actingCmd.copy(retryKey = "gate5-sql-fail"))
                        .shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
                        .record
                writer
                    .executeBlocking(admSqlFail) { conn, _ ->
                        conn.createStatement().use { it.execute("SELECT 1 / 0") }
                        error("unreachable")
                    }.shouldBeInstanceOf<SettledWriteExecutionOutcome.FailedRolledBack>()

                harness.readWriterReceipt(admSqlFail.decisionId) shouldBe null
                harness.countWriterTable("app_settings") shouldBe 0L
                writer.settlement.lookup(
                    admSqlFail.decisionId,
                    admSqlFail.commandDigest,
                    WriteAdmissionContractHarness.DEFAULT_DATASOURCE_ID,
                    admSqlFail.deadlineAt,
                ) shouldBe WriterLookupOutcome.NotFound
            }
        }
    }

    @Test
    fun `gate 6 - competing identical requests, changed digest conflict, and lost commit acknowledgement recovery`() {
        val fences = harness.defaultFences()
        harness.seedLiveGrant(
            grantId = "grant-1",
            subjectId = "user-1",
            sessionId = WriteAdmissionContractHarness.DEFAULT_SESSION_ID,
            fenceTargets = fences,
        )
        harness.createApplicationContext().use { spring ->
            spring.store.provisionFences(fences.map(harness.digests::fenceKey))
            harness.createWriterFixture(spring).use { writer ->
                helpers.verifyCompetingAndConflict(spring, writer)
                helpers.verifyLostCommitAck(spring, writer)
            }
        }
    }

    @Test
    fun `gate 7 - revoke before retry or disclosure, context isolation, unrelated caller namespace, and delegated acting rules`() {
        helpers.verifyRevocationAndContextIsolation()
    }

    @Test
    fun `gate 8 - writer contract drift, privilege drift, identity swap, isolation, packaged CLI script, and recovery`() {
        val fences = harness.defaultFences()
        harness.seedLiveGrant(
            grantId = "grant-1",
            subjectId = "user-1",
            sessionId = WriteAdmissionContractHarness.DEFAULT_SESSION_ID,
            fenceTargets = fences,
        )
        helpers.verifyPackagedScriptAndVerifySql()

        harness.createApplicationContext().use { spring ->
            spring.store.provisionFences(fences.map(harness.digests::fenceKey))
            harness.createWriterFixture(spring).use { writer ->
                helpers.verifyDriftAndIdentitySwap(spring, writer)
                helpers.verifyDatabaseIsolation()

                val adm =
                    spring.store
                        .admit(harness.buildCommand(retryKey = "gate8-restored"))
                        .shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
                        .record
                val committed =
                    writer
                        .executeBlocking(adm) { conn, rec -> harness.applySettingsChange(conn, rec, "restored", "yes") }
                        .shouldBeInstanceOf<SettledWriteExecutionOutcome.Committed>()
                writer
                    .executeBlocking(spring.store.findAdmission(adm.decisionId)!!) { _, _ -> error("must replay") }
                    .shouldBeInstanceOf<SettledWriteExecutionOutcome.Committed>()
                    .receiptRef shouldBe committed.receiptRef
                val admCancel =
                    spring.store
                        .admit(harness.buildCommand(retryKey = "gate8-cancel"))
                        .shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
                        .record
                writer.settlement.settle(
                    admCancel.decisionId,
                    admCancel.commandDigest,
                    WriteAdmissionContractHarness.DEFAULT_DATASOURCE_ID,
                    admCancel.deadlineAt,
                ) shouldBe WriterSettlementOutcome.Cancelled
            }
        }
    }

    @Test
    fun `gate 9 - V70 privileges, empty customer_auth schema, and metadata reversal rehearsal`() {
        harness.metadataAdminConnection().use { conn ->
            conn.createStatement().use { stmt ->
                stmt.executeQuery("SELECT COUNT(*) FROM pg_tables WHERE schemaname = 'customer_auth'").use { rs ->
                    rs.next()
                    rs.getLong(1) shouldBe 0L
                }
            }
        }
        harness.metadataRuntimeConnection().use { conn ->
            conn.createStatement().use { stmt ->
                shouldThrow<SQLException> { stmt.execute("TRUNCATE TABLE write_admissions") }
                shouldThrow<SQLException> { stmt.execute("DROP TABLE write_fences") }
            }
        }

        val fences = harness.defaultFences()
        harness.seedLiveGrant(
            grantId = "grant-1",
            subjectId = "user-1",
            sessionId = WriteAdmissionContractHarness.DEFAULT_SESSION_ID,
            fenceTargets = fences,
        )
        harness.createApplicationContext().use { spring ->
            spring.store.provisionFences(fences.map(harness.digests::fenceKey))
            harness.createWriterFixture(spring).use { writer ->
                val adm =
                    spring.store
                        .admit(harness.buildCommand(retryKey = "gate9-rev"))
                        .shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
                        .record
                val sessionKey = harness.digests.fenceKey(fences.first { it.dimension == FenceDimension.SESSION })

                val closed =
                    spring.store
                        .close(UUID.randomUUID(), mapOf(sessionKey to 1L))
                        .shouldBeInstanceOf<WriteCloseOutcome.Closed>()
                closed.unsettledDecisionIds shouldContainExactly setOf(adm.decisionId)

                for (id in closed.unsettledDecisionIds) {
                    val rec = requireNotNull(spring.store.findAdmission(id))
                    val outcome =
                        writer.settlement.settle(rec.decisionId, rec.commandDigest, rec.authority.datasourceId, rec.deadlineAt)
                    spring.store.recordTerminalOutcome(rec.decisionId, rec.commandDigest, outcome)
                }
                harness.countMetadataTable("write_admissions", "state = 'admitted'") shouldBe 0L
                harness.countMetadataTable("write_admissions", "state = 'cancelled'") shouldBe 1L
                harness.countMetadataTable("write_fences", "closed = TRUE") shouldBe 1L
            }
        }
    }

    @Test
    fun `gate 10 - 1-client and 16-client x 100 ops benchmarks cold, warm, and impaired recovery with zero duplicates`() {
        val runs =
            listOf(
                benchmarks.runWorkload(label = "1-client-cold", clients = 1, ops = 100),
                benchmarks.runWorkload(label = "1-client-warm", clients = 1, ops = 100),
                benchmarks.runWorkload(label = "16-client-cold", clients = 16, ops = 100),
                benchmarks.runWorkload(label = "16-client-warm", clients = 16, ops = 100),
                benchmarks.runImpairedRecoveryWorkload(),
            )
        for (stats in runs) {
            stats.deadlineOverruns shouldBe 0
            stats.duplicateEffects shouldBe 0
            stats.receipts shouldBe stats.requests.toLong()
            stats.effects shouldBe stats.requests.toLong()
            stats.storageBytes shouldBeGreaterThan 0L
            println(
                "BENCHMARK[${stats.label}] requests=${stats.requests} leases=${stats.leases} " +
                    "receipts=${stats.receipts} effects=${stats.effects} storageBytes=${stats.storageBytes} " +
                    "throughputOpsPerSec=${"%.1f".format(stats.throughput)} " +
                    "medianMs=${"%.2f".format(stats.medianMs)} p95Ms=${"%.2f".format(stats.p95Ms)} " +
                    "overruns=${stats.deadlineOverruns} duplicates=${stats.duplicateEffects}",
            )
        }
    }
}

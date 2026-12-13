package co.datapipelines.lake.append

import co.datapipelines.lake.LakeMinio
import co.datapipelines.lake.delivery.LakeDeliveryState
import co.datapipelines.pipeline.LakeAppendInput
import co.datapipelines.pipeline.LakeOrderKey
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.sql.ResultSet
import java.sql.SQLException
import java.util.UUID

/**
 * #968 D7 (O9's units): a failure of the WRITE scan reaches the caller as `pipeline.staging.scratch_limit_exceeded`
 * when that is its code (a sort that outgrew the scratch reservation) and as `lake.append.failed` otherwise, a staging
 * memory-limit failure and a raw [SQLException] included. The ledger row is FAILED, phase `publish`, with the typed
 * code as it is (none for a raw exception); no snapshot.
 *
 * #1265 B.4: the append writer's own exhaustion — an allocation failure of its database while staging or inside a
 * `COPY` — is `lake.append.failed` for the caller with the public sentence and `pipeline.staging.memory_limit_exceeded`
 * in the ledger; the writer's combined disk refusal is `pipeline.staging.scratch_limit_exceeded` for both. In each case
 * the snapshot is unchanged and the staged table was cleared (the writer's cleanup completed).
 */
class LakeWritebackRunnerScanFailureIntegrationTest {
    private val h = AppendPublicationHarness()

    @BeforeEach
    fun reset() = h.reset()

    @Test
    fun `a scratch-limit failure of the write scan reaches the caller and the ledger with its own code`() {
        val failure = publishFailing(DatapipelinesException(PipelineErrorCodes.Staging.SCRATCH_LIMIT_EXCEEDED, "spill limit"))
        failure.caller shouldBe PipelineErrorCodes.Staging.SCRATCH_LIMIT_EXCEEDED
        failure.ledger shouldBe Triple(LakeDeliveryState.FAILED.name, "publish", PipelineErrorCodes.Staging.SCRATCH_LIMIT_EXCEEDED)
    }

    @Test
    fun `another staging code is still replaced for the caller and recorded in the ledger`() {
        val failure = publishFailing(DatapipelinesException(PipelineErrorCodes.Staging.MEMORY_LIMIT_EXCEEDED, "memory limit"))
        failure.caller shouldBe PipelineErrorCodes.Lake.APPEND_FAILED
        failure.ledger shouldBe Triple(LakeDeliveryState.FAILED.name, "publish", PipelineErrorCodes.Staging.MEMORY_LIMIT_EXCEEDED)
    }

    @Test
    fun `a raw SQLException is still replaced for the caller and leaves no ledger code`() {
        val failure = publishFailing(SQLException("Out of Memory Error: unclassified"))
        failure.caller shouldBe PipelineErrorCodes.Lake.APPEND_FAILED
        failure.ledger shouldBe Triple(LakeDeliveryState.FAILED.name, "publish", null)
    }

    @Test
    fun `B4 - the writer's allocation failure while staging is lake append failed for the caller and memory in the ledger`() {
        val scratch = FailingScratch(failAt = "stage", thrown = memory())
        val failure = publishWith(scratch)
        failure.caller shouldBe PipelineErrorCodes.Lake.APPEND_FAILED
        failure.message shouldBe "The append could not be published; inspect its recorded delivery outcome."
        failure.ledger shouldBe Triple(LakeDeliveryState.FAILED.name, "publish", PipelineErrorCodes.Staging.MEMORY_LIMIT_EXCEEDED)
        scratch.clears shouldBe 1
        h.dataKeys() shouldBe emptyList()
    }

    @Test
    fun `B4 - the writer's allocation failure inside a COPY is the same, its cleanup completed`() {
        val scratch = FailingScratch(failAt = "copy", thrown = memory())
        val failure = publishWith(scratch)
        failure.caller shouldBe PipelineErrorCodes.Lake.APPEND_FAILED
        failure.ledger shouldBe Triple(LakeDeliveryState.FAILED.name, "publish", PipelineErrorCodes.Staging.MEMORY_LIMIT_EXCEEDED)
        scratch.clears shouldBe 1
    }

    @Test
    fun `B4 - the writer's combined disk refusal reaches the caller and the ledger as the scratch limit`() {
        val thrown = DatapipelinesException(PipelineErrorCodes.Staging.SCRATCH_LIMIT_EXCEEDED, "The staging scratch limit was exceeded.")
        val scratch = FailingScratch(failAt = "stage", thrown = thrown)
        val failure = publishWith(scratch)
        failure.caller shouldBe PipelineErrorCodes.Staging.SCRATCH_LIMIT_EXCEEDED
        failure.ledger shouldBe Triple(LakeDeliveryState.FAILED.name, "publish", PipelineErrorCodes.Staging.SCRATCH_LIMIT_EXCEEDED)
        scratch.clears shouldBe 1
        h.dataKeys() shouldBe emptyList()
    }

    /**
     * Staging's two refusals as the lake sees them: the lake module does not depend on staging, so each stand-in
     * carries staging's code exactly as `StagingEngineMemoryLimitException` and `StagingScratchLimitException` do.
     */
    private fun memory() =
        DatapipelinesException(PipelineErrorCodes.Staging.MEMORY_LIMIT_EXCEEDED, "The staging memory limit was exceeded.")

    /** A writer session that throws [thrown] at [failAt] (`stage` or `copy`) after the real step ran; counts clears. */
    private class FailingScratch(
        private val failAt: String,
        private val thrown: Exception,
    ) : AppendScratchSession {
        private val real = DuckDbTestAppendScratch().session()
        var clears = 0

        override fun stage(
            createSql: String,
            feed: ((Int, List<Any?>) -> Unit) -> Unit,
        ) {
            real.stage(createSql, feed)
            if (failAt == "stage") throw thrown
        }

        override fun copy(
            sql: String,
            consume: (ResultSet) -> Unit,
        ) {
            if (failAt == "copy") throw thrown
            real.copy(sql, consume)
        }

        override fun clear() {
            clears++
            real.clear()
        }

        override fun close() = real.close()
    }

    /** Publishes through [scratch] with the real two scans; the caller's code and message and the ledger row. */
    private fun publishWith(scratch: FailingScratch): Outcome {
        var outcome: Outcome? = null
        scratch.use {
            LakeMinio.client().use { client ->
                h.withRequest { request, rows ->
                    val failure = shouldThrow<DatapipelinesException> { h.runner(client).publish(request.copy(scratch = scratch)) {} }
                    rows.scans shouldBe 2
                    h.h.revisions(AppendPublicationHarness.NAMESPACE, AppendPublicationHarness.TABLE) shouldBe 1
                    h.deliveries.committedEvidence(request.delivery.id) shouldBe null
                    outcome = Outcome(failure.code, ledger(request.delivery.id), failure.message)
                }
            }
        }
        return requireNotNull(outcome)
    }

    private fun ledger(id: UUID): Triple<String, String?, String?> =
        h.jdbc
            .query(
                "SELECT state, failure_phase, failure_code FROM lake_deliveries WHERE id = ?",
                { rs, _ -> Triple(rs.getString(1), rs.getString(2), rs.getString(3)) },
                id,
            ).single()

    private data class Outcome(
        val caller: String,
        val ledger: Triple<String, String?, String?>,
        val message: String? = null,
    )

    /** Publishes with a write scan (the second) that throws [thrown]; the check scan is the real one. */
    private fun publishFailing(thrown: Exception): Outcome {
        var outcome: Outcome? = null
        LakeMinio.client().use { client ->
            h.withRequest { request, rows ->
                val failing =
                    object : LakeAppendInput by rows {
                        override fun scan(
                            orderBy: List<LakeOrderKey>,
                            consume: (ResultSet) -> Unit,
                        ) {
                            if (rows.scans == 1) throw thrown
                            rows.scan(orderBy, consume)
                        }
                    }
                val caller = shouldThrow<DatapipelinesException> { h.runner(client).publish(request.copy(rows = failing)) {} }.code
                rows.scans shouldBe 1
                val ledger = ledger(request.delivery.id)
                h.h.revisions(AppendPublicationHarness.NAMESPACE, AppendPublicationHarness.TABLE) shouldBe 1
                h.deliveries.committedEvidence(request.delivery.id) shouldBe null
                outcome = Outcome(caller, ledger)
            }
        }
        return requireNotNull(outcome)
    }
}

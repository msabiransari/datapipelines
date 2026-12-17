package co.datapipelines.web.pipelines

import co.datapipelines.application.dependencies.RegistryIncomingRows
import co.datapipelines.application.dependencies.SchedulePipelineConsumers
import co.datapipelines.application.dependencies.StatementCeiling
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.PromotableExtensionTestSpi
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.SharedPostgres
import co.datapipelines.web.api.ApiErrorCatalog
import co.datapipelines.web.release.ReleaseConfiguration
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.jdbc.datasource.DelegatingDataSource
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.ServiceLoader
import java.util.UUID
import javax.sql.DataSource

/**
 * #1291 R3-D5 - the receiver's exposure walk under the workspace lock, over a real PostgreSQL and the production receiver
 * ([PromotionEngineRig]): its schedule read is one statement whatever the number of pipelines, and a walk that runs out of
 * its budget refuses the step and leaves nothing behind.
 */
class PromotionExposureWalkTest {
    private val statements = StatementLog(SharedPostgres.dataSource())
    private val clock = SteppingClock()

    private fun rig() =
        PromotionEngineRig(ServiceLoader.load(PromotableExtensionTestSpi::class.java).first(), statements) { rig ->
            PromotionExposureClassifier(
                scheduleConsumers = rig.schedules(),
                walkBound = PromotionExposureWalk.Bound(BUDGET, rig.ceiling, clock),
            )
        }

    private fun PromotionEngineRig.schedules() =
        SchedulePipelineConsumers(RegistryIncomingRows(registry.toGraphRegistry()), jdbc, ReleaseConfiguration.SCHEDULE_TARGET)

    /** One pushed pipeline, its source release gone as on another server. */
    private fun PromotionEngineRig.stepOfNewPipeline(): GenericPromotionStep {
        releasePipeline(PUSHED, 1)
        val step = stepsOf(plan(mapOf(FamilyKey.PIPELINE to listOf(PUSHED)))).single()
        forgetSourcePipelines()
        return step
    }

    private fun PromotionEngineRig.schedule(
        name: String,
        pipeline: String,
        version: Int,
    ) = jdbc.update(
        "INSERT INTO schedules (id, workspace_id, name, executor_id, payload_schema_version, payload_json, target_ref, cron, " +
            "timezone, created_by, updated_by) VALUES (:id, :ws, :name, 'pipeline', 2, CAST(:payload AS jsonb), :target, " +
            "'0 3 * * *', 'UTC', :actor, :actor)",
        mapOf(
            "id" to UUID.randomUUID(),
            "ws" to target,
            "name" to name,
            "payload" to """{"pipeline":"$pipeline","version":$version}""",
            "target" to "pipeline:$pipeline",
            "actor" to actor,
        ),
    )

    private fun PromotionEngineRig.rows(): Map<String, Int> =
        listOf("pipeline_versions", "promotion_staged_version", "promotion_receive", "promotion_receipt", "audit_log")
            .associateWith { checkNotNull(jdbc.jdbcTemplate.queryForObject("SELECT COUNT(*) FROM $it", Int::class.java)) }

    @Test
    fun `one receive step reads the schedules once for 5 stored pipelines and for 50`() {
        fun receive(stored: Int): List<String> {
            val rig = rig()
            repeat(stored) { rig.releasePipeline("stored/p_$it", 1, rig.target) }
            repeat(SCHEDULED) { rig.schedule("stored/s_$it", "stored/p_$it", 1) }
            val step = rig.stepOfNewPipeline()
            statements.sql.clear()
            rig.receiver.applyGenericStep(step, rig.peer).objects shouldHaveSize 1
            return statements.sql.toList()
        }

        val small = receive(SMALL)
        val large = receive(LARGE)

        small.count { "FROM schedules" in it } shouldBe 1
        large.count { "FROM schedules" in it } shouldBe 1
        // The same scheduled pipelines are expanded, so nothing else grew with the unscheduled ones either.
        large.size shouldBe small.size
    }

    @Test
    fun `a pipeline reached only through a schedule is staged, and one no schedule runs is not`() {
        listOf(true, false).forEach { scheduled ->
            val rig = rig()
            val id = rig.releasePipeline(PUSHED, 2, parameterised = true)
            val steps = rig.stepsOf(rig.plan(mapOf(FamilyKey.PIPELINE to listOf(PUSHED))))
            rig.forgetSourcePipelines()
            val (first, second) = steps.single().entries.let { listOf(it.take(1), it.drop(1)) }
            rig.receiver.applyGenericStep(steps.single().copy(entries = first, runId = UUID.randomUUID().toString()), rig.peer)
            if (scheduled) rig.schedule("stored/only", PUSHED, 1)

            rig.receiver.applyGenericStep(steps.single().copy(entries = second, runId = UUID.randomUUID().toString()), rig.peer)

            fun count(table: String) = rig.jdbc.jdbcTemplate.queryForObject("SELECT COUNT(*) FROM $table", Int::class.java)
            count("pipeline_versions WHERE pipeline_id = '$id'") shouldBe if (scheduled) 1 else 2
            count("promotion_staged_version WHERE logical_name = '$PUSHED' AND version = 2") shouldBe if (scheduled) 1 else 0
        }
    }

    @Test
    fun `an object two consumers reach at two versions is followed through both`() {
        val rig = rig()
        // Each version has its own child, so whichever the walk meets first, dropping the other loses one.
        val children = (1..2).map { rig.releasePipeline("stored/leaf_$it", 1, rig.target) }
        rig.releasePipeline("stored/shared", 2, rig.target) { version -> "stored/leaf_$version" to 1 }
        rig.releasePipeline("stored/first", 1, rig.target) { "stored/shared" to 1 }
        rig.releasePipeline("stored/second", 1, rig.target) { "stored/shared" to 2 }
        rig.schedule("stored/a", "stored/first", 1)
        rig.schedule("stored/b", "stored/second", 1)

        val exposed =
            PromotionExposureWalk(null, rig.schedules(), PromotionExposureWalk.Bound(BUDGET, StatementCeiling.NONE))
                .exposedObjects(rig.target, rig.registry, FamilyKey.PIPELINE)

        exposed shouldHaveSize 5
        children.forEach { child ->
            (FamilyKey.PIPELINE to PromotionIdentities.logicalKeyOf(FamilyKey.PIPELINE, child.toString()) in exposed) shouldBe true
        }
    }

    @Test
    fun `a walk past its budget refuses with the family's metadata_unavailable, saves nothing, and the same step then lands`() {
        val rig = rig()
        repeat(SMALL) { rig.releasePipeline("stored/p_$it", 1, rig.target) }
        repeat(SCHEDULED) { rig.schedule("stored/s_$it", "stored/p_$it", 1) }
        val step = rig.stepOfNewPipeline()
        val before = rig.rows()

        // Each look at the clock is a second later, so the budget ends inside the walk, after it began.
        clock.step = Duration.ofSeconds(1)
        val refused = shouldThrow<DatapipelinesException> { rig.receiver.applyGenericStep(step, rig.peer) }

        refused.code shouldBe "pipeline.release.metadata_unavailable"
        ApiErrorCatalog.statusFor(refused.code) shouldBe HttpStatus.SERVICE_UNAVAILABLE
        clock.reads shouldBeGreaterThan BUDGET.toSeconds().toInt()
        rig.rows() shouldBe before

        clock.step = Duration.ZERO
        rig.receiver.applyGenericStep(step, rig.peer).objects shouldHaveSize 1
        rig.rows() shouldBe
            before.mapValues { (table, rows) -> if (table == "promotion_staged_version") rows else rows + 1 }
    }

    /** A clock that moves by [step] at every reading. */
    private class SteppingClock : Clock() {
        var step: Duration = Duration.ZERO
        var reads = 0
        private var now = Instant.EPOCH

        override fun instant(): Instant {
            reads++
            now += step
            return now
        }

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this
    }

    /** Every statement text prepared on the rig's connections. */
    private class StatementLog(
        target: DataSource,
    ) : DelegatingDataSource(target) {
        val sql = ArrayList<String>()

        override fun getConnection(): Connection {
            val connection = super.getConnection()
            return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Connection::class.java)) { _, method, args ->
                if (method.name == "prepareStatement") sql += args[0] as String
                try {
                    method.invoke(connection, *(args ?: emptyArray()))
                } catch (e: InvocationTargetException) {
                    throw e.targetException
                }
            } as Connection
        }
    }

    private companion object {
        const val PUSHED = "pushed/orders"
        const val SMALL = 5
        const val LARGE = 50
        const val SCHEDULED = 3
        val BUDGET: Duration = Duration.ofSeconds(8)
    }
}

package co.datapipelines.web.pipelines

import co.datapipelines.application.dashboards.DashboardKeyBindingRepository
import co.datapipelines.application.dependencies.PostgresStatementCeiling
import co.datapipelines.application.dependencies.RegistryIncomingRows
import co.datapipelines.application.dependencies.SchedulePipelineConsumers
import co.datapipelines.application.dependencies.StatementCancelled
import co.datapipelines.application.dependencies.StatementCeiling
import co.datapipelines.application.promotion.PromotionPayloadJson
import co.datapipelines.application.promotion.PromotionReceiveRepository
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.PromotableExtensionTestSpi
import co.datapipelines.pipeline.ScheduleConsumers
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.SharedPostgres
import co.datapipelines.web.api.ApiErrorCatalog
import co.datapipelines.web.config.PromotionExposureConfiguration
import co.datapipelines.web.release.ReleaseConfiguration
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.jdbc.datasource.DelegatingDataSource
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException
import java.sql.Statement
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
    private val clock = SteppingClock()
    private val statements = StatementLog(SharedPostgres.dataSource()) { clock.now }

    private fun rig() =
        PromotionEngineRig(ServiceLoader.load(PromotableExtensionTestSpi::class.java).first(), statements) { rig ->
            PromotionExposureClassifier(
                exposureWalk = PromotionExposureConfiguration.postgresWalk(rig.ceiling, rig.registry.toGraphRegistry(), BUDGET, clock),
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

    @Test
    fun `each production walk statement takes the current bound on its own connection`() {
        val rig = rig()
        repeat(SCHEDULED) {
            rig.releasePipeline("stored/p_$it", 1, rig.target)
            rig.schedule("stored/s_$it", "stored/p_$it", 1)
        }
        val step = rig.stepOfNewPipeline()
        clock.step = Duration.ofMillis(11)
        val expires = clock.now.plus(clock.step).plus(BUDGET)
        statements.executions.clear()

        rig.receiver.applyGenericStep(step, rig.peer).objects shouldHaveSize 1

        val walk = statements.walkStatements()
        val data = walk.withIndex().filterNot { it.value.isBound }
        data.size shouldBeGreaterThan 9
        val pipelineReads = data.map { it.value.text }
        pipelineReads.count { "FROM pipelines WHERE id = ?" in it } shouldBe SCHEDULED
        pipelineReads.count { "AND v.pipeline_id = ?" in it } shouldBe SCHEDULED
        pipelineReads.count { "SELECT v.body_json::TEXT AS body_json" in it } shouldBe SCHEDULED
        pipelineReads.count { "SELECT v.pipeline_id, v.version, v.released_at" in it } shouldBe SCHEDULED
        data.forEach { (index, read) ->
            withClue(read.text) {
                val previous = walk[index - 1]
                previous.isBound shouldBe true
                (previous.connection === read.connection) shouldBe true
            }
        }
        val bounds = walk.filter { it.isBound }
        val applied = bounds.map { checkNotNull(it.value).removeSuffix("ms").toLong() }
        applied shouldBe bounds.map { PostgresStatementCeiling.millis(Duration.between(it.at, expires)) }
        applied shouldBe applied.sortedDescending()
        applied.drop(1).all { it < applied.first() } shouldBe true
    }

    @Test
    fun `a late plain reader is cancelled by PostgreSQL and the refused step can be retried`() {
        var slow = true
        var completed = 0
        val rig =
            PromotionEngineRig(ServiceLoader.load(PromotableExtensionTestSpi::class.java).first(), statements) { engine ->
                val bindings = mockk<DashboardKeyBindingRepository>()
                val schedules = mockk<ScheduleConsumers>()
                every { bindings.findByWorkspace(engine.target) } answers {
                    if (slow) {
                        engine.sleepInReader()
                        completed++
                    }
                    emptyList()
                }
                every { schedules.workspaceVersionPins(engine.target) } answers {
                    if (slow) engine.sleepInReader()
                    emptyMap()
                }
                PromotionExposureClassifier(
                    exposureWalk = PromotionExposureWalk(bindings, schedules, PromotionExposureWalk.Bound(LATE_BUDGET, engine.ceiling)),
                )
            }
        val step = rig.stepOfNewPipeline().signedPush()
        val repo = PromotionReceiveRepository(rig.jdbc)
        val operation = UUID.fromString(step.operationId)
        repo.insertReceive(
            rig.target,
            operation,
            rig.peer.userId,
            PromotionInventoryService.peerKeyIdOf(rig.peer),
            PromotionReceiveService.DEFAULT_DEPLOYMENT_NAME,
            step.planSha256,
        )
        val before = rig.rows()

        val refused = shouldThrow<DatapipelinesException> { rig.receiver.applyPush(step, rig.peer) }

        refused.code shouldBe "pipeline.release.metadata_unavailable"
        ApiErrorCatalog.statusFor(refused.code) shouldBe HttpStatus.SERVICE_UNAVAILABLE
        completed shouldBe 1
        val cancellation = refused.cause.shouldBeInstanceOf<StatementCancelled>()
        generateSequence<Throwable>(cancellation) { it.cause }
            .filterIsInstance<SQLException>()
            .map { it.sqlState }
            .toList() shouldContain PostgresStatementCeiling.QUERY_CANCELED
        rig.rows() shouldBe before
        repo.findReceive(rig.target, operation)?.nextExpectedStep shouldBe 1

        slow = false
        rig.receiver
            .applyPush(step, rig.peer)
            .path("counts")
            .path("added")
            .asInt() shouldBe 1
        repo.findReceive(rig.target, operation)?.nextExpectedStep shouldBe 2
        rig.rows() shouldBe
            before.mapValues { (table, rows) ->
                if (table in setOf("promotion_staged_version", "promotion_receive")) rows else rows + 1
            }
    }

    @Test
    fun `a final reader returning after the deadline still refuses the step`() {
        val rig =
            PromotionEngineRig(ServiceLoader.load(PromotableExtensionTestSpi::class.java).first(), statements) { engine ->
                val schedules = mockk<ScheduleConsumers>()
                every { schedules.workspaceVersionPins(engine.target) } answers {
                    clock.step = BUDGET
                    emptyMap()
                }
                PromotionExposureClassifier(
                    exposureWalk = PromotionExposureWalk(null, schedules, PromotionExposureWalk.Bound(BUDGET, engine.ceiling, clock)),
                )
            }
        val step = rig.stepOfNewPipeline()
        val before = rig.rows()

        val refused = shouldThrow<DatapipelinesException> { rig.receiver.applyGenericStep(step, rig.peer) }

        refused.code shouldBe "pipeline.release.metadata_unavailable"
        rig.rows() shouldBe before
    }

    private fun PromotionEngineRig.sleepInReader() {
        jdbc.jdbcTemplate.queryForObject("SELECT 1 FROM pg_sleep(4)", Int::class.java) shouldBe 1
    }

    private fun GenericPromotionStep.signedPush(): PromotionWire.PushStep {
        val entry = entries.single()
        entry.pins shouldHaveSize 0
        val payload = PromotionPayloadJson.read(entry.payloadBytes)
        val draft =
            PromotionWire.PushStep(
                envelopeVersion = PromotionWire.ENVELOPE_VERSION,
                workspace = workspace,
                sourceEnv = sourceEnv,
                operationId = runId,
                stepId = 1,
                planSha256 = "0".repeat(64),
                family = family.wire,
                formatVersion = formatVersion,
                entries = listOf(PromotionWire.StepEntry(entry.key.components, entry.version, entry.bodyHash, payload, emptyList())),
                lakeReferences = emptyList(),
                stageRequired = false,
                payloadSha256 = "0".repeat(64),
            )
        val planned = draft.copy(planSha256 = PromotionWireParser.planSha256(listOf(draft)))
        return planned.copy(payloadSha256 = PromotionWireParser.payloadSha256(planned))
    }

    /** A clock that moves by [step] at every reading. */
    private class SteppingClock : Clock() {
        var step: Duration = Duration.ZERO
        var reads = 0
        var now: Instant = Instant.EPOCH
            private set

        override fun instant(): Instant {
            reads++
            now += step
            return now
        }

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this
    }

    /** Records SQL, the connection and the clock when PostgreSQL receives a prepared statement. */
    private class StatementLog(
        target: DataSource,
        private val now: () -> Instant,
    ) : DelegatingDataSource(target) {
        data class Execution(
            val text: String,
            val connection: Connection,
            val at: Instant,
            val value: String?,
        ) {
            val isBound: Boolean get() = text.startsWith("SELECT set_config('statement_timeout',")
        }

        val sql = ArrayList<String>()
        val executions = ArrayList<Execution>()

        fun walkStatements(): List<Execution> {
            val entry = executions.indexOfFirst { it.text == "SELECT current_setting('statement_timeout')" }
            val exit = executions.indexOfLast { it.isBound }
            check(entry >= 0 && exit > entry) { "expected the walk's timeout read and restore" }
            return executions.subList(entry + 1, exit)
        }

        override fun getConnection(): Connection {
            val connection = super.getConnection()
            return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Connection::class.java)) { proxy, method, args ->
                val result = invoke(method, connection, args)
                when {
                    method.name == "prepareStatement" && result is PreparedStatement -> {
                        val text = args[0] as String
                        sql += text
                        track(result, PreparedStatement::class.java, proxy as Connection, text)
                    }

                    method.name == "createStatement" && result is Statement -> {
                        track(result, Statement::class.java, proxy as Connection)
                    }

                    else -> {
                        result
                    }
                }
            } as Connection
        }

        private fun track(
            statement: Statement,
            type: Class<*>,
            connection: Connection,
            preparedSql: String? = null,
        ): Any {
            var value: String? = null
            return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(type)) { _, method, args ->
                if (method.name == "getConnection") return@newProxyInstance connection
                if (method.name == "setString" && args[0] == 1) value = args[1] as String?
                if (method.name.startsWith("execute")) {
                    val text = preparedSql ?: args?.firstOrNull() as? String
                    if (text != null) executions += Execution(text, connection, now(), value)
                }
                invoke(method, statement, args)
            }
        }

        private fun invoke(
            method: Method,
            target: Any,
            args: Array<out Any?>?,
        ): Any? =
            try {
                method.invoke(target, *(args ?: emptyArray()))
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
    }

    private companion object {
        const val PUSHED = "pushed/orders"
        const val SMALL = 5
        const val LARGE = 50
        const val SCHEDULED = 3
        val BUDGET: Duration = Duration.ofSeconds(8)
        val LATE_BUDGET: Duration = Duration.ofSeconds(6)
    }
}

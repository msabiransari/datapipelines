package co.datapipelines.executor

import co.datapipelines.pipeline.ResultRetentionProfile
import co.datapipelines.typesystem.ColumnSchema
import co.datapipelines.typesystem.LogicalType
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** #1288 A.2 — the binding and the success are one commit, and an execution without one is never read as a legacy one. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ExecutionResultReferenceRepositoryIntegrationTest {
    private val jdbc by lazy { NamedParameterJdbcTemplate(SharedPostgres.dataSource()) }
    private val executions by lazy { ExecutionRepository(jdbc) }
    private val bindings by lazy { ExecutionResultReferenceRepository(jdbc, writeTimeoutSeconds = 10) }
    private lateinit var userId: UUID
    private lateinit var pipelineId: UUID
    private val expiresAt = Instant.now().plusSeconds(300).truncatedTo(ChronoUnit.MILLIS)

    @BeforeEach
    fun setUp() {
        SharedPostgres.ownerJdbc.execute("TRUNCATE users CASCADE")
        jdbc.jdbcTemplate.execute("INSERT INTO workspaces (id, name, display_name) VALUES ('$WORKSPACE', 'default', 'Default')")
        userId = UUID.randomUUID()
        pipelineId = UUID.randomUUID()
        jdbc.jdbcTemplate.execute(
            "INSERT INTO users (id, email, display_name, provider, provider_subject)" +
                " VALUES ('$userId', 'u@example.com', 'Test User', 'google', 'sub')",
        )
        jdbc.jdbcTemplate.execute(
            "INSERT INTO pipelines (id, name, display_name, owner_id, current_version, workspace_id)" +
                " VALUES ('$pipelineId', 'reports/x', 'X', '$userId', 1, '$WORKSPACE')",
        )
        jdbc.jdbcTemplate.execute(
            "INSERT INTO pipeline_versions (pipeline_id, version, body_json, body_hash, status, created_by, released_by, released_at)" +
                " VALUES ('$pipelineId', 1, CAST('{}' AS jsonb), 'h', 'RELEASED', '$userId', '$userId', NOW())",
        )
    }

    @Test
    fun `a binding commits the success, the counts and every pin together, and reads back whole`() {
        listOf(
            { id: UUID -> ResultReference.ExecutionSpecific(id) },
            { _: UUID -> ResultReference.Reusable(ResultDigest("0f".repeat(32)), UUID.randomUUID()) },
        ).forEach { referenceOf ->
            val id = running(required = true)
            val binding = binding(id, referenceOf(id))

            bindings.bindSuccess(binding, success()) shouldBe true

            (bindings.locate(id) as ResultLocation.Bound).binding shouldBe binding
            val row = executions.findById(WORKSPACE, id).shouldNotBeNull()
            row.status shouldBe ExecutionStatus.SUCCESS
            row.resultAccess shouldBe binding.pins
            row.resultRowCount shouldBe 240
            row.resultSizeBytes shouldBe 4_096
            row.durationMs shouldBe 12
            row.completedAt.shouldNotBeNull()
        }
    }

    @Test
    fun `a child's binding is written and its row stays RUNNING until its family settles`() {
        val id = running(required = true)

        bindings.bindSuccess(binding(id), success().copy(settlesStatus = false)) shouldBe true

        executions.findById(WORKSPACE, id).shouldNotBeNull().status shouldBe ExecutionStatus.RUNNING
        (bindings.locate(id) as ResultLocation.Bound).binding.executionId shouldBe id
    }

    @Test
    fun `an ended, an unknown and an unmarked execution are never bound`() {
        val ended = running(required = true)
        executions.complete(ended, ExecutionStatus.ABORTED, Instant.now(), 1, "[]")
        val cases = mapOf("ended" to ended, "unknown" to UUID.randomUUID(), "unmarked" to running(required = false))

        cases.forEach { (what, id) ->
            withClue(what) {
                bindings.bindSuccess(binding(id), success()) shouldBe false
                count(id) shouldBe 0
            }
        }
        executions.findById(WORKSPACE, ended).shouldNotBeNull().status shouldBe ExecutionStatus.ABORTED
        executions.findById(WORKSPACE, cases.getValue("unmarked")).shouldNotBeNull().status shouldBe ExecutionStatus.RUNNING
    }

    /** The sweep's record is a guess about another instance; a run that is alive after all replaces it, error and all. */
    @Test
    fun `a live run another instance recorded as lost is bound and its record corrected, a child of one is not`() {
        val lost = listOf(true, false).associateWith { running(required = true) }
        executions.sweepStaleRunning(Instant.now().plusSeconds(60), Instant.now().plusSeconds(60))
        lost.values.forEach { executions.findById(WORKSPACE, it).shouldNotBeNull().status shouldBe ExecutionStatus.ABORTED }

        lost.forEach { (settles, id) -> bindings.bindSuccess(binding(id), success().copy(settlesStatus = settles)) shouldBe settles }

        val corrected = executions.findById(WORKSPACE, lost.getValue(true)).shouldNotBeNull()
        corrected.status shouldBe ExecutionStatus.SUCCESS
        corrected.errorJson.shouldBeNull()
        executions.findById(WORKSPACE, lost.getValue(false)).shouldNotBeNull().status shouldBe ExecutionStatus.ABORTED
    }

    @Test
    fun `a binding the database refuses leaves the execution running`() {
        val id = running(required = true)
        val blank = binding(id).let { it.copy(pins = it.pins.copy(operationId = " ")) }
        val anothers = binding(id, ResultReference.ExecutionSpecific(UUID.randomUUID()))

        listOf(blank, anothers).forEach { refused ->
            shouldThrow<DataIntegrityViolationException> { bindings.bindSuccess(refused, success()) }
            executions.findById(WORKSPACE, id).shouldNotBeNull().status shouldBe ExecutionStatus.RUNNING
        }
        bindings.locate(id) shouldBe ResultLocation.Unbound
    }

    @Test
    fun `only a row from before references may be read by its own id`() {
        val legacy = running(required = false)
        val marked = running(required = true)

        bindings.locate(legacy) shouldBe ResultLocation.Legacy(ResultReference.ExecutionSpecific(legacy))
        bindings.locate(marked) shouldBe ResultLocation.Unbound
        bindings.locate(UUID.randomUUID()) shouldBe ResultLocation.Unbound
    }

    @Test
    fun `an execution has one binding for good, and it goes with the execution`() {
        val id = running(required = true)
        bindings.bindSuccess(binding(id), success()) shouldBe true
        bindings.bindSuccess(binding(id).copy(expiresAt = expiresAt.plusSeconds(1)), success()) shouldBe false
        (bindings.locate(id) as ResultLocation.Bound).binding.expiresAt shouldBe expiresAt

        SharedPostgres.ownerJdbc.update("DELETE FROM pipeline_executions WHERE execution_id = ?", id)
        count(id) shouldBe 0
    }

    @Test
    fun `expired bindings go oldest first and at most the batch, and their executions then answer as expired`() {
        val ids =
            (1..3).map { n ->
                running(
                    required = true,
                ).also { bindings.bindSuccess(binding(it).copy(expiresAt = expiresAt.plusSeconds(n.toLong())), success()) }
            }

        val firstPins = (bindings.locate(ids[0]) as ResultLocation.Bound).binding.pins
        bindings.deleteExpiredBefore(expiresAt.plusSeconds(3), limit = 1) shouldBe 1
        bindings.locate(ids[0]) shouldBe ResultLocation.Admitted(ids[0], firstPins, referenceRequired = true)
        bindings.deleteExpiredBefore(expiresAt.plusSeconds(3), limit = 10) shouldBe 1
        count(ids[2]) shouldBe 1
        executions.findById(WORKSPACE, ids[0]).shouldNotBeNull().status shouldBe ExecutionStatus.SUCCESS
    }

    private fun running(required: Boolean): UUID =
        UUID.randomUUID().also { id ->
            executions.create(
                ExecutionRecord(
                    executionId = id,
                    pipelineId = pipelineId,
                    pipelineVersion = 1,
                    status = ExecutionStatus.RUNNING,
                    parametersJson = "{}",
                    executedBy = userId,
                    triggeredVia = ExecutionTrigger.ENDPOINT,
                    resultReferenceRequired = required,
                ),
            )
            executions.findById(WORKSPACE, id)?.completedAt.shouldBeNull()
        }

    private fun count(id: UUID): Int =
        jdbc.queryForObject("SELECT COUNT(*) FROM execution_result_references WHERE execution_id = :id", mapOf("id" to id), Int::class.java)
            ?: -1

    private fun success() = BoundSuccess(Instant.now(), 12, 240, 4_096, listOf(ColumnSchema("n", LogicalType.INTEGER)))

    private fun binding(
        id: UUID,
        reference: ResultReference = ResultReference.ExecutionSpecific(id),
    ) = ExecutionResultBinding(
        executionId = id,
        reference = reference,
        pins =
            ResultAccessPins(
                callerId = userId,
                actorId = UUID.randomUUID(),
                workspaceId = WORKSPACE,
                audience = ResultAudience.ENDPOINT,
                method = "GET",
                normalizedRoute = "/orders/1",
                operationId = "endpoint:7",
                operationVersion = 3,
                scope = mapOf("tenant" to "t-1"),
                revisions = mapOf("role" to "4"),
                keyId = "fixture-key",
                policyGranted = true,
            ),
        resource = PinnedResource(pipelineId, 1, "h"),
        attribution =
            ResultAttribution(
                triggeredVia = "ENDPOINT",
                correlationId = UUID.randomUUID(),
                keyKind = "api",
                profile = ResultRetentionProfile.LONG,
                pipelineName = "reports/x",
                bodyHash = "h",
                writtenAt = expiresAt.minusSeconds(60),
            ),
        expiresAt = expiresAt,
    )

    private companion object {
        val WORKSPACE: UUID = UUID.fromString("defa0000-0000-0000-0000-000000000001")
    }
}

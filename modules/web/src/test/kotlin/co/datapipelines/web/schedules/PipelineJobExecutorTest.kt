package co.datapipelines.web.schedules

import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import co.datapipelines.application.dependencies.schedule.ExecutorTarget
import co.datapipelines.auth.PermissionResolver
import co.datapipelines.auth.PermissionResolverInstallation
import co.datapipelines.auth.RolePermissionsResolver
import co.datapipelines.auth.User
import co.datapipelines.auth.UserKind
import co.datapipelines.auth.UserService
import co.datapipelines.auth.Workspace
import co.datapipelines.auth.WorkspaceRepository
import co.datapipelines.dependencies.Selector
import co.datapipelines.executor.ExecuteRequest
import co.datapipelines.executor.ExecutionEventRecord
import co.datapipelines.executor.ExecutionEventRepository
import co.datapipelines.executor.ExecutionRecord
import co.datapipelines.executor.ExecutionReference
import co.datapipelines.executor.ExecutionRepository
import co.datapipelines.executor.ExecutionResult
import co.datapipelines.executor.ExecutionStatus
import co.datapipelines.executor.ExecutionTrigger
import co.datapipelines.executor.ExecutorConfig
import co.datapipelines.executor.ResultConfig
import co.datapipelines.executor.ResultRetentionPolicy
import co.datapipelines.executor.RetentionBinding
import co.datapipelines.pipeline.AuthoringGuard
import co.datapipelines.pipeline.Parameter
import co.datapipelines.pipeline.Pipeline
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineRecord
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineService
import co.datapipelines.pipeline.PipelineSettings
import co.datapipelines.pipeline.PipelineVersionDetail
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.pipeline.ResultRetentionProfile
import co.datapipelines.pipeline.ResultSettings
import co.datapipelines.scheduler.Admission
import co.datapipelines.scheduler.ExecutionOutcome
import co.datapipelines.scheduler.Launch
import co.datapipelines.scheduler.Preparation
import co.datapipelines.scheduler.RunOrigin
import co.datapipelines.scheduler.RunState
import co.datapipelines.scheduler.ScheduleErrorCodes
import co.datapipelines.scheduler.ScheduleException
import co.datapipelines.scheduler.StartOutcome
import co.datapipelines.scheduler.TargetViewer
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.LogicalType
import co.datapipelines.web.pipelines.RecordingExecutionRunner
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.TextNode
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

/**
 * The pipeline executor's own decisions, with its collaborators mocked — the parts no fake
 * executor in the scheduler's suites can reach:
 *
 * - **R6's table from the execution record** (`inspect`): `SUCCESS` → succeeded, `FAILED` →
 *   failed / `execution_failed`, an abort by a person → cancelled, by the drain → aborted /
 *   `shutdown`, and the stale sweeper's `instance_lost` → **unknown** (A5 — the worker may be alive;
 *   never a conclusive abort), a vanished record → absent;
 * - **the reconciler asks with authority**: a system identity refused `execution.read` decides
 *   nothing (every run stays "running") rather than reading "absent" and blocking;
 * - **the payload contract** (schema version 2, #786 D.1): an exact positive integer version,
 *   `current` and `latest` refused by name, no extra field, a real pipeline name; the pin must
 *   exist and be eligible under the posture (released; a draft only where authoring is enabled);
 * - **the stored schema is read** (D.2, A33): a schema-1 payload is refused at validate and at
 *   prepare (blocking), never re-read as a pin;
 * - **preparation refusals** that need no pipeline body: an inactive workspace does not block, an
 *   absent pipeline, a missing pinned version and an ineligible pin block — and preparation never
 *   reads the pipeline's CURRENT pointer.
 *
 * The launch path and the binder run end to end in `SchedulerE2eTest`.
 */
@Suppress("LargeClass") // one executor contract: payload validation, preparation and its graph target (#874), one fixture
class PipelineJobExecutorTest {
    private val mapper = ObjectMapper()
    private val pipelines = mockk<PipelineRepository>()
    private val workspaces = mockk<WorkspaceRepository>()
    private val users = mockk<UserService>()
    private val executions = mockk<ExecutionRepository>()
    private val events = mockk<ExecutionEventRepository>()
    private val pipelineService = mockk<PipelineService>()
    private val runner = mockk<RecordingExecutionRunner>()
    private val executorConfig = mockk<ExecutorConfig>()
    private val adapter = executor(draftsEligible = false)

    private fun executor(
        draftsEligible: Boolean,
        retentionPolicy: ResultRetentionPolicy? = null,
    ) =
        PipelineJobExecutor(
            pipelines = pipelines,
            pipelineService = pipelineService,
            authoring = AuthoringGuard(draftsEligible),
            workspaces = workspaces,
            users = users,
            runner = runner,
            executions = executions,
            events = events,
            lens = mockk(),
            executorConfig = executorConfig,
            scope = CoroutineScope(Dispatchers.Unconfined),
            mapper = mapper,
            resultRetentionPolicy = retentionPolicy,
        )

    private val workspace = Workspace(UUID.randomUUID(), "acme", "Acme", false, null, false, Instant.EPOCH)
    private val executionId = UUID.randomUUID()
    private val recordId = UUID.randomUUID()

    init {
        every { users.systemActor() } returns systemRow()
        every { workspaces.findById(workspace.id) } returns workspace
    }

    // ------------------------------------------------------------------------------ R6 — inspect

    @Test
    fun `R6 - success, failure and an absent record map as the table says`() {
        val success = record(ExecutionStatus.SUCCESS)
        val failure = record(ExecutionStatus.FAILED)
        outcomeFor(success) shouldBe
            ExecutionOutcome.Finished(RunState.SUCCEEDED, null, success.startedAt, success.completedAt)
        outcomeFor(failure) shouldBe
            ExecutionOutcome.Finished(RunState.FAILED, PipelineJobExecutor.EXECUTION_FAILED, failure.startedAt, failure.completedAt)
        outcomeFor(record(ExecutionStatus.RUNNING)) shouldBe ExecutionOutcome.Running
        outcomeFor(null) shouldBe ExecutionOutcome.Absent
    }

    /**
     * #1035: an OUTCOME_UNKNOWN run may have committed, so the scheduler must treat it like an unreadable outcome
     * (UNKNOWN blocks the next run, scheduler.md section 5.2) — never FAILED, which would invite a replay.
     */
    @Test
    fun `an OUTCOME_UNKNOWN run is unknown with its own reason, never failed, and reads no events`() {
        val record = record(ExecutionStatus.OUTCOME_UNKNOWN)

        outcomeFor(record) shouldBe
            ExecutionOutcome.Finished(RunState.UNKNOWN, PipelineJobExecutor.COMMIT_OUTCOME_UNKNOWN, record.startedAt, record.completedAt)
        verify(exactly = 0) { events.findByExecution(any()) }
    }

    @Test
    fun `R6 - an abort is cancelled when a person asked, aborted with its reason when the drain did`() {
        val record = record(ExecutionStatus.ABORTED)
        every { events.findByExecution(executionId) } returns listOf(abortEvent("cancelled"))
        outcomeFor(record) shouldBe ExecutionOutcome.Finished(RunState.CANCELLED, "cancelled", record.startedAt, record.completedAt)

        every { events.findByExecution(executionId) } returns listOf(abortEvent("shutdown"))
        outcomeFor(record) shouldBe ExecutionOutcome.Finished(RunState.ABORTED, "shutdown", record.startedAt, record.completedAt)
    }

    @Test
    fun `A5 - the stale sweeper's instance_lost is unknown, never a conclusive abort, and reads no events`() {
        val record = record(ExecutionStatus.ABORTED).copy(errorJson = """{"code":"pipeline.execution.instance_lost"}""")

        outcomeFor(record) shouldBe
            ExecutionOutcome.Finished(RunState.UNKNOWN, PipelineJobExecutor.INSTANCE_LOST, record.startedAt, record.completedAt)
        verify(exactly = 0) { events.findByExecution(any()) }
    }

    @Test
    fun `an unreadable error_json is unknown - it may have said instance_lost (#336)`() {
        val record = record(ExecutionStatus.ABORTED).copy(errorJson = """{"code": not-json""")
        every { events.findByExecution(executionId) } returns listOf(abortEvent("cancelled"))

        // The readable abort payload WOULD have said cancelled — that is exactly the lie the
        // old runCatching told: the unreadable row may have been the sweeper's instance_lost
        // marker, and instance_lost blocks (scheduler.md §5.2) while cancelled does not.
        outcomeFor(record) shouldBe
            ExecutionOutcome.Finished(RunState.UNKNOWN, "outcome_unreadable", record.startedAt, record.completedAt)
    }

    @Test
    fun `an unreadable abort payload stays aborted with one WARN - the record proves the abort, only the reason is lost (#336)`() {
        val record =
            record(ExecutionStatus.ABORTED).copy(errorJson = """{"code":"pipeline.node.query_execution_failed"}""")
        every { events.findByExecution(executionId) } returns
            listOf(ExecutionEventRecord(executionId, 7, "execution_aborted", Instant.EPOCH, """{"reason": not-json"""))

        val logger = org.slf4j.LoggerFactory.getLogger(PipelineJobExecutor::class.java) as ch.qos.logback.classic.Logger
        // raw-list-appender: synchronous — inspect runs on the test thread over mocks
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        val outcome =
            try {
                outcomeFor(record)
            } finally {
                logger.detachAppender(appender)
            }

        // `unknown` would BLOCK the schedule on an outcome the execution record itself proves
        // ended by abort — the state stays `aborted`; the unreadable evidence gets its WARN.
        outcome shouldBe ExecutionOutcome.Finished(RunState.ABORTED, null, record.startedAt, record.completedAt)
        val warns = appender.list.filter { it.level == ch.qos.logback.classic.Level.WARN }
        warns.shouldHaveSize(1)
        warns.single().formattedMessage.shouldContain("abort_payload")
        warns.single().formattedMessage.shouldContain("JsonParse")
    }

    @Test
    fun `a system identity refused execution_read decides nothing - never absent, which would block`() {
        // The installation restores the production resolver when it closes.
        val outcomes = PermissionResolverInstallation(SystemArmWithoutReads).use { adapter.inspect(workspace.id, listOf(executionId)) }

        outcomes shouldBe mapOf(executionId to ExecutionOutcome.Running)
        verify(exactly = 0) { executions.findById(any(), any()) }
    }

    // ------------------------------------------------------------------------------ the payload

    @Test
    fun `the payload pins an exact version - current and latest by name, a missing, textual or non-positive one refused`() {
        reasonOf("""{"pipeline":"a/p","version":"current"}""") shouldBe PipelineJobExecutor.VERSION_CURRENT_REFUSED
        reasonOf("""{"pipeline":"a/p","version":"latest"}""") shouldBe PipelineJobExecutor.VERSION_LATEST_REFUSED
        reasonOf("""{"pipeline":"a/p"}""") shouldBe PipelineJobExecutor.VERSION_MISSING
        reasonOf("""{"pipeline":"a/p","version":null}""") shouldBe PipelineJobExecutor.VERSION_MISSING
        reasonOf("""{"pipeline":"a/p","version":"3"}""") shouldBe PipelineJobExecutor.VERSION_INVALID
        reasonOf("""{"pipeline":"a/p","version":0}""") shouldBe PipelineJobExecutor.VERSION_INVALID
        reasonOf("""{"pipeline":"a/p","version":-2}""") shouldBe PipelineJobExecutor.VERSION_INVALID
        reasonOf("""{"pipeline":"a/p","version":2.5}""") shouldBe PipelineJobExecutor.VERSION_INVALID
        reasonOf("""{"pipeline":"a/p","version":99999999999}""") shouldBe PipelineJobExecutor.VERSION_INVALID
        reasonOf("""{"pipeline":"a/p","version":[1]}""") shouldBe PipelineJobExecutor.VERSION_INVALID
        verify(exactly = 0) { pipelines.findByNameAnyStatus(any(), any()) }
    }

    @Test
    fun `the payload names a real pipeline and nothing else`() {
        reasonOf("""["a/p"]""") shouldBe "not_an_object"
        reasonOf("""{"pipeline":"a/p","version":1,"sql":"DROP TABLE x"}""") shouldBe "unknown_field"
        reasonOf("""{"version":1}""") shouldBe "pipeline_missing"
        reasonOf("""{"pipeline":"../etc","version":1}""") shouldBe "pipeline_name_invalid"
        verify(exactly = 0) { pipelines.findByNameAnyStatus(any(), any()) }
    }

    // ------------------------------------------------------------------------------ the graph's executor target (#874 G3)

    @Test
    fun `the extractor reads a schema-2 payload as the pipeline at its exact pin - with no read`() {
        adapter.executorId shouldBe PipelineJobExecutor.EXECUTOR_ID
        targetOf(SCHEMA, """{"pipeline":"a/p","version":7}""") shouldBe
            ExecutorTarget.Pipeline("a/p", Selector.ExactVersion(7), "/pipeline")
        targetOf(SCHEMA, """{"pipeline":"a/p","version":2,"parameter_bindings":{}}""") shouldBe
            ExecutorTarget.Pipeline("a/p", Selector.ExactVersion(2), "/pipeline")
        verify(exactly = 0) { pipelines.findByNameAnyStatus(any(), any()) }
    }

    @Test
    fun `the extractor reads a schema-1 payload as the pipeline at the current pointer`() {
        targetOf(1, """{"pipeline":"a/p","version":"current"}""") shouldBe ExecutorTarget.Pipeline("a/p", Selector.Current, "/pipeline")
        targetOf(1, """{"pipeline":"a/p","version":3}""") shouldBe ExecutorTarget.Unreadable("a/p", 3, "/pipeline")
        targetOf(1, """{"pipeline":"../etc","version":"current"}""") shouldBe ExecutorTarget.Unreadable("../etc", null, "/pipeline")
    }

    @Test
    fun `every payload the executor refuses is an unreadable target keeping what it spelled - never an exception`() {
        targetOf(SCHEMA, """{"pipeline":"a/p","version":"current"}""") shouldBe ExecutorTarget.Unreadable("a/p", null, "/pipeline")
        targetOf(SCHEMA, """{"pipeline":"a/p"}""") shouldBe ExecutorTarget.Unreadable("a/p", null, "/pipeline")
        targetOf(SCHEMA, """{"pipeline":"a/p","version":0}""") shouldBe ExecutorTarget.Unreadable("a/p", null, "/pipeline")
        targetOf(SCHEMA, """{"pipeline":"a/p","version":99999999999}""") shouldBe ExecutorTarget.Unreadable("a/p", null, "/pipeline")
        targetOf(SCHEMA, """{"pipeline":"../etc","version":4}""") shouldBe ExecutorTarget.Unreadable("../etc", 4, "/pipeline")
        targetOf(SCHEMA, """{"version":4}""") shouldBe ExecutorTarget.Unreadable(null, 4, "/pipeline")
        targetOf(SCHEMA, """{"pipeline":"a/p","version":1,"sql":"x"}""") shouldBe ExecutorTarget.Unreadable("a/p", 1, "/pipeline")
        targetOf(SCHEMA, """["a/p"]""") shouldBe ExecutorTarget.Unreadable(null, null, "/pipeline")
        targetOf(3, """{"pipeline":"a/p","version":1}""") shouldBe ExecutorTarget.Unreadable("a/p", 1, "/pipeline")
    }

    @Test
    fun `a payload naming a pipeline the workspace does not hold is target_not_found`() {
        every { pipelines.findByNameAnyStatus(workspace.id, "a/p") } returns null

        shouldThrow<ScheduleException> { adapter.validate(workspace.id, payload("a/p"), mapper.createObjectNode(), SCHEMA) }
            .code shouldBe ScheduleErrorCodes.TARGET_NOT_FOUND
    }

    @Test
    fun `a pinned version the pipeline does not have is target_not_found, naming the version`() {
        val record = pipeline(currentVersion = 1)
        every { pipelines.findByNameAnyStatus(workspace.id, "a/p") } returns record
        every { pipelines.findVersionDetail(workspace.id, record.id, 7) } returns null

        val refused =
            shouldThrow<ScheduleException> {
                adapter.validate(workspace.id, payload("a/p", version = 7), mapper.createObjectNode(), SCHEMA)
            }

        refused.code shouldBe ScheduleErrorCodes.TARGET_NOT_FOUND
        refused.details shouldBe mapOf("pipeline" to "a/p", "version" to 7)
    }

    @Test
    fun `R3 - a discarded pin is target_not_released everywhere, a draft pin only where authoring is off`() {
        val bound = executable()
        every { pipelines.findByNameAnyStatus(workspace.id, "a/p") } returns bound.record
        every { pipelineService.findExecutable(workspace.id, ReadLens.Everything, bound.record, 1) } returns bound

        every { pipelines.findVersionDetail(workspace.id, bound.record.id, 1) } returns detail(PipelineVersionStatus.DISCARDED)
        listOf(adapter, executor(draftsEligible = true)).forEach { executor ->
            shouldThrow<ScheduleException> { executor.validate(workspace.id, payload("a/p"), mapper.createObjectNode(), SCHEMA) }
                .let {
                    it.code shouldBe ScheduleErrorCodes.TARGET_NOT_RELEASED
                    it.details shouldBe mapOf("pipeline" to "a/p", "version" to 1, "status" to "DISCARDED")
                }
        }

        every { pipelines.findVersionDetail(workspace.id, bound.record.id, 1) } returns detail(PipelineVersionStatus.DRAFT)
        shouldThrow<ScheduleException> { adapter.validate(workspace.id, payload("a/p"), mapper.createObjectNode(), SCHEMA) }
            .code shouldBe ScheduleErrorCodes.TARGET_NOT_RELEASED
        executor(draftsEligible = true).validate(workspace.id, payload("a/p"), mapper.createObjectNode(), SCHEMA) shouldBe "pipeline:a/p"
    }

    @Test
    fun `D2 - a stored schema-1 payload is refused payload_schema_unsupported at save, never read as a pin`() {
        val refused =
            shouldThrow<ScheduleException> {
                adapter.validate(workspace.id, payload("a/p", version = null), mapper.createObjectNode(), 1)
            }

        refused.code shouldBe ScheduleErrorCodes.PAYLOAD_SCHEMA_UNSUPPORTED
        refused.details shouldBe mapOf("stored" to 1, "supported" to PipelineJobExecutor.PAYLOAD_SCHEMA_VERSION)
        verify(exactly = 0) { pipelines.findByNameAnyStatus(any(), any()) }
    }

    // ------------------------------------------------------------------------------ preparation

    @Test
    fun `preparation - an inactive workspace does not block, an absent pipeline, a missing pin and an ineligible pin do`() {
        every { workspaces.findById(workspace.id) } returns workspace.copy(deactivatedAt = Instant.EPOCH)
        (adapter.prepare(admission()) as Preparation.Refused).let {
            it.reason shouldBe PipelineJobExecutor.WORKSPACE_INACTIVE
            it.block shouldBe false
        }

        every { workspaces.findById(workspace.id) } returns workspace
        every { pipelines.findByNameAnyStatus(workspace.id, "a/p") } returns null
        (adapter.prepare(admission()) as Preparation.Refused).let {
            it.reason shouldBe PipelineJobExecutor.TARGET_NOT_FOUND
            it.block shouldBe true
        }

        val record = pipeline(currentVersion = null)
        every { pipelines.findByNameAnyStatus(workspace.id, "a/p") } returns record
        every { pipelines.findVersionDetail(workspace.id, record.id, 1) } returns null
        (adapter.prepare(admission()) as Preparation.Refused).let {
            it.reason shouldBe PipelineJobExecutor.TARGET_NOT_FOUND
            it.block shouldBe true
        }

        every { pipelines.findVersionDetail(workspace.id, record.id, 1) } returns detail(PipelineVersionStatus.DRAFT)
        (adapter.prepare(admission()) as Preparation.Refused).let {
            it.reason shouldBe PipelineJobExecutor.VERSION_NOT_ELIGIBLE
            it.block shouldBe true
        }
    }

    @Test
    fun `D1 - preparation loads exactly the pinned version and never reads the CURRENT pointer`() {
        // A strict record whose CURRENT getter is NOT stubbed: reading it throws, so a prepare that
        // consulted the pointer would fail here instead of preparing v2.
        val record =
            mockk<PipelineRecord> {
                every { name } returns "a/p"
                every { id } returns recordId
            }
        val body = executable()
        every { pipelines.findByNameAnyStatus(workspace.id, "a/p") } returns record
        every { pipelines.findVersionDetail(workspace.id, recordId, 2) } returns detail()
        every { pipelineService.findExecutable(workspace.id, ReadLens.Everything, record, 2) } returns body.copy(version = 2)

        val snapshot = (adapter.prepare(admission(payload = payload("a/p", version = 2))) as Preparation.Prepared).snapshot

        snapshot["version"].asInt() shouldBe 2
        snapshot["body_sha256"].asText() shouldBe "h"
        verify(exactly = 0) { pipelines.findCurrentVersionDetail(any(), any()) }
    }

    @Test
    fun `A33 - a run whose payload is stored in schema 1 is refused payload_schema_unsupported and blocks`() {
        val refused = adapter.prepare(admission(payload = payload("a/p", version = null), payloadSchemaVersion = 1))

        (refused as Preparation.Refused).let {
            it.reason shouldBe PipelineJobExecutor.PAYLOAD_SCHEMA_UNSUPPORTED
            it.block shouldBe true
        }
        verify(exactly = 0) { pipelines.findByNameAnyStatus(any(), any()) }
    }

    @Test
    fun `preparation - a system identity without pipeline_execute is refused and blocks`() {
        val refused = PermissionResolverInstallation(SystemArmWithoutReads).use { adapter.prepare(admission()) }

        (refused as Preparation.Refused).let {
            it.reason shouldBe PipelineJobExecutor.AUTHORITY_REFUSED
            it.block shouldBe true
        }
    }

    @Test
    fun `a viewer that is not a principal sees every target - the lens is the web's, not the scheduler's`() {
        adapter.visibleTargets(TargetViewer.EVERYONE, workspace.id, listOf("pipeline:a/p", "pipeline:b/q")) shouldBe
            setOf("pipeline:a/p", "pipeline:b/q")
    }

    // ------------------------------------------------------------------------------ bindings (slice 3)

    @Test
    fun `save - a keyword binding on a required DATE parameter passes the binder, on a STRING it is type_mismatch`() {
        val datePipeline = executable("as_of_date" to LogicalType.DATE)
        val stringPipeline = executable("as_of_date" to LogicalType.STRING)
        every { pipelines.findByNameAnyStatus(workspace.id, "a/p") } returns datePipeline.record
        every { pipelines.findVersionDetail(workspace.id, datePipeline.record.id, 1) } returns detail()
        every { pipelineService.findExecutable(workspace.id, ReadLens.Everything, datePipeline.record, 1) } returns datePipeline

        adapter.validate(
            workspace.id,
            payloadJson(todayBindingJson),
            mapper.createObjectNode(),
            SCHEMA,
        ) shouldBe "pipeline:a/p"

        every { pipelineService.findExecutable(workspace.id, ReadLens.Everything, datePipeline.record, 1) } returns stringPipeline
        val refused =
            shouldThrow<ScheduleException> {
                adapter.validate(
                    workspace.id,
                    payloadJson(todayBindingJson),
                    mapper.createObjectNode(),
                    SCHEMA,
                )
            }
        refused.code shouldBe ScheduleErrorCodes.BINDING_INVALID
        refused.details["reason"] shouldBe "type_mismatch"
        refused.details["parameter"] shouldBe "as_of_date"
    }

    @Test
    fun `save - the same name in parameters and parameter_bindings is the conflict, and a reference key is payload_invalid`() {
        val bound = executable("as_of_date" to LogicalType.DATE)
        every { pipelines.findByNameAnyStatus(workspace.id, "a/p") } returns bound.record
        every { pipelines.findVersionDetail(workspace.id, bound.record.id, 1) } returns detail()
        every { pipelineService.findExecutable(workspace.id, ReadLens.Everything, bound.record, 1) } returns bound

        val conflict =
            shouldThrow<ScheduleException> {
                adapter.validate(
                    workspace.id,
                    payloadJson(literalBindingJson),
                    mapper.readTree("""{"as_of_date":"2026-02-02"}"""),
                    SCHEMA,
                )
            }
        conflict.code shouldBe ScheduleErrorCodes.BINDING_CONFLICT
        conflict.details["parameter"] shouldBe "as_of_date"

        reasonOf("""{"pipeline":"a/p","version":1,"reference_at":"2026-01-01T00:00:00Z"}""") shouldBe "unknown_field"
        reasonOf(referenceSpoofJson) shouldBe "unknown_field"
    }

    @Test
    fun `prepare - bindings resolve on the frozen reference and the snapshot carries resolved_parameters`() {
        val bound = executable("as_of_date" to LogicalType.DATE, "previous_date" to LogicalType.DATE)
        every { pipelines.findByNameAnyStatus(workspace.id, "a/p") } returns bound.record
        every { pipelines.findVersionDetail(workspace.id, bound.record.id, 1) } returns detail()
        every { pipelineService.findExecutable(workspace.id, ReadLens.Everything, bound.record, 1) } returns bound

        // The record's New York example: the occurrence 2026-09-22 23:55 NY, the actual start the next day.
        val prepared =
            adapter.prepare(
                admission(
                    payload =
                        payloadJson(
                            """{"pipeline":"a/p","version":1,"parameter_bindings":""" +
                                """{"as_of_date":{"source":"keyword","name":"TODAY"},""" +
                                """"previous_date":{"source":"keyword","name":"YESTERDAY"}}}""",
                        ),
                    referenceAt = Instant.parse("2026-09-23T03:55:00Z"),
                    referenceTimezone = "America/New_York",
                ),
            )

        val snapshot = (prepared as Preparation.Prepared).snapshot
        snapshot["resolved_parameters"]["as_of_date"].asText() shouldBe "2026-09-22"
        snapshot["resolved_parameters"]["previous_date"].asText() shouldBe "2026-09-21"
    }

    @Test
    fun `prepare - a binding the current version no longer declares is parameters_invalid, naming the binding`() {
        val noLonger = executable("other_date" to LogicalType.DATE)
        every { pipelines.findByNameAnyStatus(workspace.id, "a/p") } returns noLonger.record
        every { pipelines.findVersionDetail(workspace.id, noLonger.record.id, 1) } returns detail()
        every { pipelineService.findExecutable(workspace.id, ReadLens.Everything, noLonger.record, 1) } returns noLonger

        val refused =
            adapter.prepare(
                admission(
                    payload = payloadJson(todayBindingJson),
                    referenceTimezone = "UTC",
                ),
            )

        (refused as Preparation.Refused).let {
            it.reason shouldBe PipelineJobExecutor.PARAMETERS_INVALID
            it.block shouldBe true
            it.message.contains("as_of_date") shouldBe true
        }
    }

    @Test
    fun `start - the request carries the resolved parameters and the frozen reference`() {
        val bound = executable("as_of_date" to LogicalType.DATE).copy(writesManagedLake = true)
        every { pipelines.findById(workspace.id, bound.record.id) } returns bound.record
        every { pipelines.findVersionDetail(workspace.id, bound.record.id, 1) } returns detail()
        every { pipelineService.findExecutable(workspace.id, ReadLens.Everything, bound.record, 1) } returns bound
        every { executorConfig.result } returns mockk { every { ttlMaxSeconds } returns 3600 }
        var captured: ExecuteRequest? = null
        coEvery { runner.run(any(), any(), any(), any(), any()) } coAnswers {
            captured = firstArg()
            arg<(UUID) -> Unit>(4).invoke(requireNotNull(captured!!.executionId))
            ExecutionResult(
                executionId = captured!!.executionId!!,
                status = ExecutionStatus.RUNNING,
                nodeStats = emptyList(),
                resultRef = null,
                startedAt = Instant.now(),
                completedAt = Instant.now(),
                durationMs = 1,
            )
        }

        val outcome =
            adapter.start(
                Launch(
                    admission(
                        payload = payload("a/p"),
                        referenceAt = Instant.parse("2026-09-23T03:55:00Z"),
                        referenceTimezone = "America/New_York",
                    ),
                    executionId = executionId,
                    snapshot =
                        mapper.readTree(
                            """{"pipeline_id":"${bound.record.id}","version":1,"body_sha256":"h",""" +
                                """"resolved_parameters":{"as_of_date":"2026-09-22"}}""",
                        ),
                    capacity = mockk(),
                ),
            )

        outcome.shouldBeInstanceOf<StartOutcome.Started>()
        captured!!.reference shouldBe ExecutionReference(Instant.parse("2026-09-23T03:55:00Z"), ZoneId.of("America/New_York"))
        captured!!.parameters["as_of_date"] shouldBe TextNode("2026-09-22")
        val grant = requireNotNull(captured!!.lakeAppendGrant)
        grant.grantedBy shouldBe captured!!.userId
        grant.principalKind shouldBe "system"
    }

    @Test
    fun `start - a refusal before the row exists carries only catalogued values, never the exception's text (#253)`() {
        val bound = executable("as_of_date" to LogicalType.DATE)
        every { pipelines.findById(workspace.id, bound.record.id) } returns bound.record
        every { pipelines.findVersionDetail(workspace.id, bound.record.id, 1) } returns detail()
        every { pipelineService.findExecutable(workspace.id, ReadLens.Everything, bound.record, 1) } returns bound
        every { executorConfig.result } returns mockk { every { ttlMaxSeconds } returns 3600 }

        fun launch() =
            Launch(
                admission(payload = payload("a/p")),
                executionId = executionId,
                snapshot = mapper.readTree("""{"pipeline_id":"${bound.record.id}","version":1,"body_sha256":"h"}"""),
                capacity = mockk(),
            )

        // One of ours: the trail may name the catalogued code and nothing else.
        coEvery { runner.run(any(), any(), any(), any(), any()) } coAnswers {
            throw DatapipelinesException("pipeline.execution.driver_exploded", "ORA-01756: quoted string not properly terminated")
        }
        val coded = adapter.start(launch()).shouldBeInstanceOf<StartOutcome.NotStarted>()
        coded.reason shouldBe PipelineJobExecutor.START_REFUSED
        coded.block shouldBe true
        coded.message shouldBe "pipeline.execution.driver_exploded"

        // Anything else: the fixed reason — never the exception's message.
        coEvery { runner.run(any(), any(), any(), any(), any()) } coAnswers {
            throw IllegalStateException("poucha pond driver exploded mid-connect")
        }
        val uncoded = adapter.start(launch()).shouldBeInstanceOf<StartOutcome.NotStarted>()
        uncoded.message shouldBe PipelineJobExecutor.LAUNCH_REFUSED_WITHOUT_CODE
        uncoded.message.contains("poucha") shouldBe false
    }

    @Test
    fun `start - a budget store outage names its code and does not block the schedule (#1287)`() {
        val released = launchable(status = PipelineVersionStatus.RELEASED, currentVersion = 1)
        coEvery { runner.run(any(), any(), any(), any(), any()) } throws
            DatapipelinesException(PipelineErrorCodes.Result.STORAGE_UNAVAILABLE, "Result storage is unavailable.")

        val refused = adapter.start(launchOf(released)).shouldBeInstanceOf<StartOutcome.NotStarted>()

        refused.reason shouldBe PipelineErrorCodes.Result.STORAGE_UNAVAILABLE
        refused.block shouldBe false
        refused.message shouldBe "Result storage is unavailable."
    }

    @Test
    fun `start - an omitted result setting keeps the schedule's maximum, an explicit profile wins over it (#1287)`() {
        val binding = RetentionBinding("approved", setOf(ResultRetentionProfile.LONG))
        // A maximum no profile shares, so neither answer can pass for the other.
        val config = ResultConfig(ttlMaxSeconds = 2_400, retentionBindings = mapOf(workspace.id to mapOf("a/p" to binding)))

        requestFor(settings = null, config).let {
            it.resultTtlSeconds shouldBe 2_400L
            it.resolvedResultRetention?.ttlSeconds shouldBe 2_400L
            it.resolvedResultRetention?.isPolicyControlled shouldBe false
        }
        requestFor(ResultSettings(retention = ResultRetentionProfile.LONG), config).let {
            it.resolvedResultRetention?.ttlSeconds shouldBe 86_400L
            it.resolvedResultRetention?.isPolicyControlled shouldBe true
        }
        val unbound = config.copy(retentionBindings = emptyMap())
        requestFor(ResultSettings(retention = ResultRetentionProfile.STANDARD), unbound).let {
            it.resolvedResultRetention?.ttlSeconds shouldBe 3_600L
            it.resolvedResultRetention?.isPolicyControlled shouldBe true
        }
    }

    /** The request a schedule hands the runner for a pipeline declaring [settings] under [config]. */
    private fun requestFor(
        settings: ResultSettings?,
        config: ResultConfig,
    ): ExecuteRequest {
        val base = launchable(status = PipelineVersionStatus.RELEASED, currentVersion = 1)
        val declared = base.copy(pipeline = base.pipeline.copy(settings = PipelineSettings(result = settings)))
        every { pipelineService.findExecutable(workspace.id, ReadLens.Everything, base.record, 1) } returns declared
        every { executorConfig.result } returns config
        val requests = mutableListOf<ExecuteRequest>()
        recordingRunner(requests)
        executor(draftsEligible = false, retentionPolicy = ResultRetentionPolicy(config))
            .start(launchOf(declared))
            .shouldBeInstanceOf<StartOutcome.Started>()
        return requests.single()
    }

    @Test
    fun `start - a bindings-carrying schedule whose snapshot lacks resolved_parameters never launches raw (#269)`() {
        val bound = executable("as_of_date" to LogicalType.DATE)
        every { pipelines.findById(workspace.id, bound.record.id) } returns bound.record
        every { pipelines.findVersionDetail(workspace.id, bound.record.id, 1) } returns detail()
        every { pipelineService.findExecutable(workspace.id, ReadLens.Everything, bound.record, 1) } returns bound
        every { executorConfig.result } returns mockk { every { ttlMaxSeconds } returns 3600 }
        val outcome =
            adapter.start(
                Launch(
                    admission(
                        payload = payloadJson(todayBindingJson),
                        referenceAt = Instant.parse("2026-09-23T03:55:00Z"),
                        referenceTimezone = "America/New_York",
                    ),
                    executionId = executionId,
                    // A slice-3 prepare always froze the map; its absence is a rolling deploy
                    // between prepare and start.
                    snapshot = mapper.readTree("""{"pipeline_id":"${bound.record.id}","version":1,"body_sha256":"h"}"""),
                    capacity = mockk(),
                ),
            )

        val refused = outcome.shouldBeInstanceOf<StartOutcome.NotStarted>()
        refused.reason shouldBe PipelineJobExecutor.SNAPSHOT_UNRESOLVED
        refused.block shouldBe false // nothing about the schedule is wrong — the next occurrence re-prepares
        coVerify(exactly = 0) { runner.run(any(), any(), any(), any(), any()) }
    }

    // ------------------------------------------------------------------------------ #786 R2 — launch eligibility

    @Test
    fun `#786 R2 - prepared on v1, schedule repinned to v2, v1 discarded - start refuses version_not_eligible, blocking, no runner`() {
        // The live pipeline is at CURRENT 2 (the schedule's new pin); the already prepared run still pins v1, whose
        // row is now DISCARDED with its original body hash. A stale metadata read still saying RELEASED must not
        // authorize it: the status that decides is the one read with the body.
        val discarded = launchable(status = PipelineVersionStatus.DISCARDED, currentVersion = 2)
        every { pipelines.findVersionDetail(workspace.id, discarded.record.id, 1) } returns detail(PipelineVersionStatus.RELEASED)
        recordingRunner() // a launch that got past the checks would start: the refusal is the executor's, not the runner's

        val refused = adapter.start(launchOf(discarded)).shouldBeInstanceOf<StartOutcome.NotStarted>()

        refused.reason shouldBe PipelineJobExecutor.VERSION_NOT_ELIGIBLE
        refused.block shouldBe true
        refused.message shouldContain "v1 is discarded"
        coVerify(exactly = 0) { runner.run(any(), any(), any(), any(), any()) }
        // No execution side effect: nothing reached the runner, the execution store or its events.
        confirmVerified(runner, executions, events)
    }

    @Test
    fun `#786 R2 - the released control launches`() {
        val released = launchable(status = PipelineVersionStatus.RELEASED, currentVersion = 2)
        recordingRunner()

        adapter.start(launchOf(released)).shouldBeInstanceOf<StartOutcome.Started>()

        coVerify(exactly = 1) { runner.run(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `#786 R2 - a pinned DRAFT launches where authoring is enabled and is refused in a hardened posture`() {
        val draft = launchable(status = PipelineVersionStatus.DRAFT, currentVersion = 1)
        recordingRunner()

        executor(draftsEligible = true).start(launchOf(draft)).shouldBeInstanceOf<StartOutcome.Started>()

        val refused = executor(draftsEligible = false).start(launchOf(draft)).shouldBeInstanceOf<StartOutcome.NotStarted>()
        refused.reason shouldBe PipelineJobExecutor.VERSION_NOT_ELIGIBLE
        refused.block shouldBe true
        coVerify(exactly = 1) { runner.run(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `#786 R2 - a body changed after preparation is still version_changed, not blocking, and never launches`() {
        // A draft edited under its number after preparation: the row read at launch carries the new hash.
        val prepared = launchable(status = PipelineVersionStatus.DRAFT, currentVersion = 1)
        val edited = prepared.copy(bodyHash = "edited")
        every { pipelineService.findExecutable(workspace.id, ReadLens.Everything, prepared.record, 1) } returns edited

        val refused = executor(draftsEligible = true).start(launchOf(edited)).shouldBeInstanceOf<StartOutcome.NotStarted>()

        refused.reason shouldBe PipelineJobExecutor.VERSION_CHANGED
        refused.block shouldBe false
        coVerify(exactly = 0) { runner.run(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `#786 R2 - a pinned version whose row is gone since preparation is version_changed and never launches`() {
        val gone = launchable(status = PipelineVersionStatus.RELEASED, currentVersion = 1)
        every { pipelineService.findExecutable(workspace.id, ReadLens.Everything, gone.record, 1) } returns null

        val refused = adapter.start(launchOf(gone)).shouldBeInstanceOf<StartOutcome.NotStarted>()

        refused.reason shouldBe PipelineJobExecutor.VERSION_CHANGED
        coVerify(exactly = 0) { runner.run(any(), any(), any(), any(), any()) }
    }

    /** A v1 executable of `a/p` in [status], its record at [currentVersion], stubbed for `start`'s reads. */
    private fun launchable(
        status: PipelineVersionStatus,
        currentVersion: Int,
    ): PipelineService.ExecutablePipeline {
        val base = executable()
        val bound = base.copy(record = base.record.copy(currentVersion = currentVersion), status = status)
        every { pipelines.findById(workspace.id, bound.record.id) } returns bound.record
        every { pipelines.findVersionDetail(workspace.id, bound.record.id, 1) } returns detail(status)
        every { pipelineService.findExecutable(workspace.id, ReadLens.Everything, bound.record, 1) } returns bound
        every { executorConfig.result } returns mockk { every { ttlMaxSeconds } returns 3600 }
        return bound
    }

    /** The launch of a run prepared on v1 with body hash `h` (what `prepare` froze). */
    private fun launchOf(executable: PipelineService.ExecutablePipeline) =
        Launch(
            admission(payload = payload("a/p")),
            executionId = executionId,
            snapshot =
                mapper.readTree(
                    """{"pipeline_id":"${executable.record.id}","version":1,"body_sha256":"h","resolved_parameters":{}}""",
                ),
            capacity = mockk(),
        )

    /** A runner that writes its RUNNING row at once (A14) and records the request. */
    private fun recordingRunner(requests: MutableList<ExecuteRequest> = mutableListOf()) {
        coEvery { runner.run(any(), any(), any(), any(), any()) } coAnswers {
            val request = firstArg<ExecuteRequest>().also(requests::add)
            arg<(UUID) -> Unit>(4).invoke(requireNotNull(request.executionId))
            ExecutionResult(
                executionId = request.executionId!!,
                status = ExecutionStatus.RUNNING,
                nodeStats = emptyList(),
                resultRef = null,
                startedAt = Instant.now(),
                completedAt = Instant.now(),
                durationMs = 1,
            )
        }
    }

    // ------------------------------------------------------------------------------ fixtures

    private fun outcomeFor(record: ExecutionRecord?): ExecutionOutcome {
        every { executions.findById(workspace.id, executionId) } returns record
        return adapter.inspect(workspace.id, listOf(executionId)).getValue(executionId).also {
            it.shouldBeInstanceOf<ExecutionOutcome>()
        }
    }

    private fun targetOf(
        schema: Int,
        payload: String,
    ): ExecutorTarget = adapter.targetOf(schema, mapper.readTree(payload))

    private fun reasonOf(payload: String): Any? =
        shouldThrow<ScheduleException> { adapter.validate(workspace.id, mapper.readTree(payload), mapper.createObjectNode(), SCHEMA) }
            .also { it.code shouldBe ScheduleErrorCodes.PAYLOAD_INVALID }
            .details["reason"]

    /** A schema-2 payload pinning [version]; a null [version] is schema 1's `"current"` selector. */
    private fun payload(
        name: String,
        version: Int? = 1,
    ) = mapper.readTree("""{"pipeline":"$name","version":${version ?: "\"current\""}}""")

    /** A payload spelled out in full — bindings included. */
    private fun payloadJson(json: String) = mapper.readTree(json)

    private val todayBindingJson =
        """{"pipeline":"a/p","version":1,"parameter_bindings":""" +
            """{"as_of_date":{"source":"keyword","name":"TODAY"}}}"""

    private val literalBindingJson =
        """{"pipeline":"a/p","version":1,"parameter_bindings":""" +
            """{"as_of_date":{"source":"literal","value":"2026-01-01"}}}"""

    private val referenceSpoofJson =
        """{"pipeline":"a/p","version":1,"parameter_bindings":""" +
            """{"as_of_date":{"source":"keyword","name":"TODAY","reference_at":"2026-01-01T00:00:00Z"}}}"""

    private fun admission(
        payload: com.fasterxml.jackson.databind.JsonNode = payload("a/p"),
        parameters: com.fasterxml.jackson.databind.JsonNode = mapper.createObjectNode(),
        referenceAt: Instant = Instant.EPOCH,
        referenceTimezone: String = "UTC",
        payloadSchemaVersion: Int = SCHEMA,
    ) = Admission(
        UUID.randomUUID(),
        workspace.id,
        UUID.randomUUID(),
        RunOrigin.MANUAL,
        null,
        referenceAt,
        referenceTimezone,
        payload,
        parameters,
        payloadSchemaVersion,
    )

    /** A record + parsed body declaring [params], the shape `findExecutable` returns. */
    private fun executable(vararg params: Pair<String, LogicalType>): PipelineService.ExecutablePipeline {
        // A REAL record, not a mock: `start` reads the id back out of the frozen snapshot, and a
        // mock's unstubbed getter answer would not survive the string interpolation.
        val record =
            PipelineRecord(
                id = recordId,
                name = "a/p",
                displayName = "A P",
                description = "",
                ownerId = SYSTEM_ID,
                currentVersion = 1,
                createdAt = Instant.EPOCH,
                updatedAt = Instant.EPOCH,
            )
        val body =
            Pipeline(
                schemaVersion = 1,
                name = "a/p",
                displayName = "A P",
                description = "",
                settings = PipelineSettings(),
                parameters = params.toMap().mapValues { Parameter(type = it.value) },
                nodes = emptyList(),
            )
        // The executable carries ITS OWN row's hash and status (one read, `findExecutionSnapshot`): what `start` checks.
        return PipelineService.ExecutablePipeline(record, 1, "{}", body, bodyHash = "h", status = PipelineVersionStatus.RELEASED)
    }

    private fun detail(versionStatus: PipelineVersionStatus = PipelineVersionStatus.RELEASED) =
        mockk<PipelineVersionDetail> {
            every { status } returns versionStatus
            every { bodyHash } returns "h"
        }

    private fun pipeline(currentVersion: Int?): PipelineRecord =
        mockk {
            every { this@mockk.currentVersion } returns currentVersion
            every { name } returns "a/p"
            every { id } returns UUID.randomUUID()
        }

    private fun record(status: ExecutionStatus) =
        ExecutionRecord(
            executionId = executionId,
            pipelineId = UUID.randomUUID(),
            pipelineVersion = 1,
            status = status,
            parametersJson = "{}",
            executedBy = SYSTEM_ID,
            triggeredVia = ExecutionTrigger.SCHEDULE,
        )

    private fun abortEvent(reason: String) =
        ExecutionEventRecord(executionId, 7, "execution_aborted", Instant.EPOCH, """{"reason":"$reason"}""")

    private fun systemRow() =
        User(
            id = SYSTEM_ID,
            email = UserService.SYSTEM_ACTOR_EMAIL,
            displayName = UserService.SYSTEM_ACTOR_DISPLAY_NAME,
            provider = UserService.SYSTEM_PROVIDER,
            providerSubject = UserService.SYSTEM_ACTOR_SUBJECT,
            isActive = true,
            isAdmin = false,
            createdAt = Instant.EPOCH,
            updatedAt = Instant.EPOCH,
            kind = UserKind.SYSTEM,
        )

    /** A resolver whose system arm holds NOTHING — the configuration defect `scheduler.inspect_refused` names. */
    private object SystemArmWithoutReads : PermissionResolver by RolePermissionsResolver {
        override fun holdsAsSystemActor(
            workspaceId: UUID?,
            permission: co.datapipelines.auth.Permission,
        ): Boolean = false
    }

    private companion object {
        val SYSTEM_ID: UUID = UUID.fromString("5a570000-0000-0000-0000-000000000001")
        const val SCHEMA = PipelineJobExecutor.PAYLOAD_SCHEMA_VERSION
    }
}

package co.datapipelines.web.ui

import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.executor.ExecutionEventRepository
import co.datapipelines.executor.ExecutionRecord
import co.datapipelines.executor.ExecutionRepository
import co.datapipelines.executor.ExecutionResults
import co.datapipelines.executor.ExecutionStatus
import co.datapipelines.executor.ExecutionTrigger
import co.datapipelines.executor.ResultAccessPins
import co.datapipelines.executor.ResultAudience
import co.datapipelines.executor.ResultBindings
import co.datapipelines.executor.ResultConfig
import co.datapipelines.executor.ResultLocation
import co.datapipelines.executor.ResultReference
import co.datapipelines.executor.ResultRetentionPolicy
import co.datapipelines.executor.ResultSharingProvider
import co.datapipelines.executor.ResultStore
import co.datapipelines.executor.ResultUrlFactory
import co.datapipelines.executor.StoredResultView
import co.datapipelines.pipeline.PipelineRecord
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.web.ownedResults
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.ui.ExtendedModelMap
import org.springframework.web.server.ResponseStatusException
import java.time.Instant
import java.util.UUID

/**
 * [ExecutionDetailController] — the detail page's model contract beside the partial's
 * (ExecutionDetailPartialControllerTest). Pins the 404 that is really invisibility, the
 * four-way resultState derivation (D5's shared semantics at page level), the cancel
 * affordance's scope+status gate, and the lineage family read.
 */
class ExecutionDetailControllerTest {
    private val executions = mockk<ExecutionRepository>()
    private val pipelines =
        mockk<PipelineRepository>().also {
            // §8's draft-run marker: no release timestamps in these fixtures, so the badge shows.
            every { it.releasedAtFor(any(), any()) } returns emptyMap()
        }
    private val resultStore = mockk<ResultStore>()
    private val resultUrlFactory = mockk<ResultUrlFactory>(relaxed = true)
    private val events =
        mockk<ExecutionEventRepository>().also { every { it.findByExecution(any()) } returns emptyList() }
    private val controller = ExecutionDetailController(executions, pipelines, ownedResults(resultStore), resultUrlFactory, events)

    private val userId = UUID.randomUUID()
    private val workspaceId = UUID.randomUUID()
    private val executionId = UUID.randomUUID()

    @AfterEach
    fun clearContext() = SecurityContextHolder.clearContext()

    private fun authenticate(asUser: UUID = userId) {
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken(
                AuthenticatedPrincipal(asUser, "a@b.c", "A", AuthMethod.OIDC, workspace = WorkspaceContext(workspaceId, "acme")),
                null,
                emptyList(),
            )
    }

    private fun record(
        status: ExecutionStatus,
        rowCount: Long? = 10,
    ) = ExecutionRecord(
        executionId = executionId,
        pipelineId = UUID.randomUUID(),
        pipelineVersion = 1,
        status = status,
        parametersJson = "{}",
        executedBy = userId,
        triggeredVia = ExecutionTrigger.REST,
        resultRowCount = rowCount,
    )

    private fun view() =
        StoredResultView(
            reference = ResultReference.ExecutionSpecific(executionId),
            schema = emptyList(),
            firstPage = emptyList(),
            totalRows = 10,
            bytes = 100,
            expiresAt = Instant.EPOCH,
        )

    private fun stubReads(
        record: ExecutionRecord,
        view: StoredResultView?,
    ) {
        every { resultStore.describe(ResultReference.ExecutionSpecific(executionId)) } returns view
        every { pipelines.findById(workspaceId, record.pipelineId) } returns mockk()
        every { executions.findByRoot(workspaceId, executionId) } returns listOf(record)
    }

    @Test
    fun `the page model carries the node operations derived from the durable events (149)`() {
        authenticate()
        val record = record(ExecutionStatus.SUCCESS)
        every { executions.findById(workspaceId, executionId) } returns record
        stubReads(record, view())
        every { events.findByExecution(executionId) } returns
            listOf(
                co.datapipelines.executor.ExecutionEventRecord(
                    executionId,
                    3,
                    "node_progress",
                    Instant.EPOCH,
                    """{"node_id":"a","sequence":2,"operation":"stage","destination":{"kind":"tempdb","table":"t"},
                       "state":"completed","rows_written":5,"committed":true}""",
                ),
            )

        val model = ExtendedModelMap()
        controller.detail(executionId, model)

        @Suppress("UNCHECKED_CAST")
        val ops = model["nodeOperations"] as List<NodeOperationRow>
        ops.single().nodeId shouldBe "a"
        ops.single().committed shouldBe true
    }

    @Test
    fun `another user's execution is a 404 - never a hint it exists`() {
        authenticate(asUser = UUID.randomUUID())
        every { executions.findById(workspaceId, executionId) } returns record(ExecutionStatus.SUCCESS)

        val error = shouldThrow<ResponseStatusException> { controller.detail(executionId, ExtendedModelMap()) }
        error.statusCode shouldBe HttpStatus.NOT_FOUND
    }

    @Test
    fun `a successful run with a live result is available`() {
        authenticate()
        val record = record(ExecutionStatus.SUCCESS)
        every { executions.findById(workspaceId, executionId) } returns record
        stubReads(record, view())

        val model = ExtendedModelMap()
        controller.detail(executionId, model)

        model["resultState"] shouldBe "available"
        model["record"] shouldBe record
    }

    @Test
    fun `a successful run whose result expired is expired`() {
        authenticate()
        val record = record(ExecutionStatus.SUCCESS)
        every { executions.findById(workspaceId, executionId) } returns record
        stubReads(record, null)

        val model = ExtendedModelMap()
        controller.detail(executionId, model)
        model["resultState"] shouldBe "expired"
    }

    @Test
    fun `a confirmed success whose result was never delivered is unavailable - not available, expired or no-caller-result`() {
        authenticate()
        // #1035: the stored key may still exist (an announcement that could not be built) or be gone (a lost store);
        // either way the page must not offer it, and must not read as a run with no caller result.
        listOf(view(), null).forEach { stored ->
            val record = record(ExecutionStatus.SUCCESS).copy(resultUnavailable = true)
            every { executions.findById(workspaceId, executionId) } returns record
            stubReads(record, stored)

            val model = ExtendedModelMap()
            controller.detail(executionId, model)
            model["resultState"] shouldBe "unavailable"
        }
    }

    @Test
    fun `a success with zero rows is no-caller-result, not expired`() {
        authenticate()
        val record = record(ExecutionStatus.SUCCESS, rowCount = 0)
        every { executions.findById(workspaceId, executionId) } returns record
        stubReads(record, null)

        val model = ExtendedModelMap()
        controller.detail(executionId, model)
        model["resultState"] shouldBe "no-caller-result"
    }

    @Test
    fun `a failed run is not-applicable - there is no result to page`() {
        authenticate()
        val record = record(ExecutionStatus.FAILED)
        every { executions.findById(workspaceId, executionId) } returns record
        stubReads(record, null)

        val model = ExtendedModelMap()
        controller.detail(executionId, model)
        model["resultState"] shouldBe "not-applicable"
    }

    @Test
    fun `the cancel affordance needs a RUNNING row - any workspace member may cancel`() {
        // 112 (merge review): a session carries no scopes; EXECUTE is viewer-level capability
        // (D-R3), so the affordance turns on the row's status alone for every member. The
        // scope-based form rendered no Cancel button for ANY human — the defect this pins.
        authenticate()
        val running = record(ExecutionStatus.RUNNING)
        every { executions.findById(workspaceId, executionId) } returns running
        stubReads(running, null)

        val model = ExtendedModelMap()
        controller.detail(executionId, model)
        model["canCancel"] shouldBe true

        SecurityContextHolder.clearContext()
        authenticate()
        val done = record(ExecutionStatus.SUCCESS)
        every { executions.findById(workspaceId, executionId) } returns done
        stubReads(done, view())

        val model2 = ExtendedModelMap()
        controller.detail(executionId, model2)
        model2["canCancel"] shouldBe false
    }

    @Test
    fun `a running row with execute scope offers cancel`() {
        authenticate()
        val running = record(ExecutionStatus.RUNNING)
        every { executions.findById(workspaceId, executionId) } returns running
        stubReads(running, null)

        val model = ExtendedModelMap()
        controller.detail(executionId, model)
        model["canCancel"] shouldBe true
    }

    @Test
    fun `the lineage family rides the root's index`() {
        authenticate()
        val record = record(ExecutionStatus.SUCCESS, rowCount = null)
        every { executions.findById(workspaceId, executionId) } returns record
        every { resultStore.describe(ResultReference.ExecutionSpecific(executionId)) } returns null
        every { pipelines.findById(workspaceId, record.pipelineId) } returns mockk()
        every { executions.findByRoot(workspaceId, executionId) } returns listOf(record, record(ExecutionStatus.SUCCESS))

        val model = ExtendedModelMap()
        controller.detail(executionId, model)

        (model["family"] as List<*>).size shouldBe 2
    }

    @Test
    fun `detail returns 404 when live result policy denies the execution`() {
        authenticate()
        val pins = ResultAccessPins(userId, userId, workspaceId, ResultAudience.WORKSPACE, "REST", "/p", "op", 1, policyGranted = true)
        val record = record(ExecutionStatus.FAILED, rowCount = null).copy(resultAccess = pins, resultReferenceRequired = true)
        val bindings = mockk<ResultBindings>()
        every { bindings.locate(executionId) } returns ResultLocation.Admitted(executionId, pins, referenceRequired = true)
        every { executions.findById(workspaceId, executionId) } returns record
        val deniedResults =
            ExecutionResults(resultStore, bindings, ResultRetentionPolicy(ResultConfig()), sharing = ResultSharingProvider.NONE)
        val deniedController = ExecutionDetailController(executions, pipelines, deniedResults, resultUrlFactory, events)

        shouldThrow<ResponseStatusException> { deniedController.detail(executionId, ExtendedModelMap()) }.statusCode shouldBe
            HttpStatus.NOT_FOUND
    }
}

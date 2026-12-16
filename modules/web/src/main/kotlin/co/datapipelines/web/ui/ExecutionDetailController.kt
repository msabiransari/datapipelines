package co.datapipelines.web.ui

import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.Permission
import co.datapipelines.auth.RequiredScope
import co.datapipelines.executor.ExecutionEventRepository
import co.datapipelines.executor.ExecutionRecord
import co.datapipelines.executor.ExecutionRepository
import co.datapipelines.executor.ExecutionResults
import co.datapipelines.executor.ExecutionStatus
import co.datapipelines.executor.ExecutorJson
import co.datapipelines.executor.ResultUrlFactory
import co.datapipelines.executor.StoredResultView
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.api.CorrelationId
import co.datapipelines.web.api.currentPrincipal
import co.datapipelines.web.api.visibleTo
import co.datapipelines.web.executions.ResultReaders
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.server.ResponseStatusException
import java.util.UUID

@Controller
class ExecutionDetailController(
    private val executions: ExecutionRepository,
    private val pipelines: PipelineRepository,
    private val results: ExecutionResults,
    private val resultUrlFactory: ResultUrlFactory,
    private val events: ExecutionEventRepository,
) : ShellPage {
    @GetMapping("/executions/{id}")
    @RequiredScope(Permission.EXECUTION_READ)
    fun detail(
        @PathVariable id: UUID,
        model: Model,
    ): String {
        val principal = currentPrincipal()
        val workspaceId = principal.requireWorkspace().id
        val record =
            executions.findById(workspaceId, id)?.takeIf { it.visibleTo(principal) }
                ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "Execution not found")
        requireAuthorized(record.executionId, principal)

        val pipeline = pipelines.findById(workspaceId, record.pipelineId)
        val result = resultOf(record, principal)
        val resultView = result.view

        val resultState = resultStateOf(record, result)

        model.addAttribute("record", record)
        model.addAttribute("pipeline", pipeline)
        // versioning §8, and now the everyday case (D55/D56): the version this ran may have been
        // a DRAFT, so the screen says so instead of leaving "v1" to mean two different things.
        // Same derivation as the REST `draft_run` field — no released_at, or started before it.
        model.addAttribute("draftRun", draftRun(workspaceId, record))
        model.addAttribute("resultState", resultState)
        model.addAttribute("resultUrl", resultUrlFactory.urlFor(record.executionId))
        model.addAttribute("resultView", resultView)
        model.addAttribute("correlationId", record.correlationId?.toString() ?: CorrelationId.current())
        // RBAC (112 merge review): a session holds capability, never scopes — the scope form
        // rendered no Cancel button for any human.
        val canExecute = principal.holds(Permission.EXECUTION_CANCEL)
        RoleModel.stamp(model, principal)
        // State AND role: the verb needs a RUNNING execution as well as the capability, and
        // `canExecute` on the model is the role half alone (§B's Execution detail row).
        model.addAttribute("canCancel", record.status == ExecutionStatus.RUNNING && canExecute)
        model.addAttribute("isAdmin", principal.holds(Permission.EXECUTION_READ_ALL))

        val nodeStats = record.nodeStatsJson?.let { ExecutorJson.mapper.readTree(it) }
        model.addAttribute("nodeStats", nodeStats)
        // 149: what each node did, from the durable `node_progress` record. The row is
        // workspace-scoped above (a 404 never reaches this read) and the event table is keyed
        // by the execution, so the read adds no visibility question of its own. Beyond event
        // retention the list is empty and the page says "not recorded" — never a guess.
        model.addAttribute("nodeOperations", NodeOperationHistory.from(events.findByExecution(record.executionId)))

        // Design D6: children are ordinary execution rows, linked by the lineage columns — the
        // detail page shows the whole family (root + descendants) via the root's index.
        val family = executions.findByRoot(workspaceId, record.rootExecutionId ?: record.executionId)
        model.addAttribute("family", family)

        val errorJson = record.errorJson?.let { ExecutorJson.mapper.readTree(it) }
        model.addAttribute("errorJson", errorJson)
        model.addAttribute("failedNodeId", record.failedNodeId)
        // 057: the fragment's parsed model — code, message, correlation id, node line, sql,
        // root-first chain. Plain values keep the template markup, not string surgery.
        ExecutionErrorView.attributes(errorJson).forEach { (k, v) -> model.addAttribute(k, v) }

        return "executions/detail"
    }

    private fun requireAuthorized(
        executionId: UUID,
        principal: AuthenticatedPrincipal,
    ) {
        try {
            results.requireAuthorized(executionId, ResultReaders.screen(principal))
        } catch (e: DatapipelinesException) {
            if (e.code == PipelineErrorCodes.Result.EXECUTION_NOT_FOUND) {
                throw ResponseStatusException(HttpStatus.NOT_FOUND, "Execution not found")
            }
            throw e
        }
    }

    /** §8's draft-run derivation for one execution: `started_at < released_at`, or no release. */
    private fun draftRun(
        workspaceId: UUID,
        record: ExecutionRecord,
    ): Boolean {
        val releasedAt =
            pipelines
                .releasedAtFor(workspaceId, listOf(record.pipelineId to record.pipelineVersion))[
                record.pipelineId to record.pipelineVersion,
            ]
        return releasedAt == null || record.startedAt.isBefore(releasedAt)
    }

    /** The stored result this reader may see: [view] null when there is none now, [unreadable] when there should be one. */
    private data class DetailResult(
        val view: StoredResultView?,
        val unreadable: Boolean = false,
    )

    /**
     * #1288: the run's access pins are judged before its state is shown — a refusal is this page's ordinary 404 — and a
     * live result that cannot be read whole is "unavailable", never "expired".
     */
    private fun resultOf(
        record: ExecutionRecord,
        principal: AuthenticatedPrincipal,
    ): DetailResult =
        try {
            DetailResult(results.describe(record.executionId, ResultReaders.screen(principal)))
        } catch (e: DatapipelinesException) {
            when (e.code) {
                PipelineErrorCodes.Result.STORAGE_UNAVAILABLE -> DetailResult(view = null, unreadable = true)
                PipelineErrorCodes.Result.EXECUTION_NOT_FOUND -> throw ResponseStatusException(HttpStatus.NOT_FOUND, "Execution not found")
                else -> throw e
            }
        }

    private fun resultStateOf(
        record: ExecutionRecord,
        result: DetailResult,
    ): String =
        when {
            record.status != ExecutionStatus.SUCCESS -> "not-applicable"

            // #1035: the commit is confirmed but the caller result was never delivered — neither "no caller result"
            // nor "expired", and never "available" even while the stored key still exists.
            record.resultUnavailable -> "unavailable"

            record.resultRowCount == null || record.resultRowCount == 0L -> "no-caller-result"

            result.unreadable -> "unavailable"

            result.view != null -> "available"

            else -> "expired"
        }
}

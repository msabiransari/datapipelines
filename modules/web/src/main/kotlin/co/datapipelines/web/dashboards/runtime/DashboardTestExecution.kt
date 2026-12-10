package co.datapipelines.web.dashboards.runtime

import co.datapipelines.application.dashboards.RefreshEngine
import co.datapipelines.application.dashboards.RefreshJob
import co.datapipelines.application.dashboards.RefreshPlanner
import co.datapipelines.application.dashboards.RefreshPorts
import co.datapipelines.auth.AuditEventSink
import co.datapipelines.parameters.EvaluateResponse
import co.datapipelines.parameters.ParameterErrorCodes
import co.datapipelines.parameters.SelectionKeys
import co.datapipelines.visualization.DashboardRefreshRepository
import co.datapipelines.visualization.RefreshStatus
import java.time.Duration

/** Non-streaming test entry into the shared dashboard evaluation, admission and refresh engine. */
internal class DashboardTestExecution(
    private val runtime: DashboardRuntime,
    private val planner: RefreshPlanner,
    private val refreshes: DashboardRefreshRepository,
    private val abortSignal: RefreshAbortSignal,
    private val engine: RefreshEngine,
    private val audit: AuditEventSink,
    private val canceller: ServiceExecutionCanceller,
    private val metrics: DashboardMetrics,
) {
    /** Runs the resolved, validated dashboard as an authoring test without opening a dashboard stream. */
    suspend fun run(test: DashboardTestRefresh): Any {
        val resolved = test.resolved
        val principal = test.ctx.principal
        val request = test.request
        val preflight = test.preflight
        val reads = runtime.requiresEndUser(resolved, preflight?.reading)
        val identity = EndUserHeader.toolArgument(test.endUserArgument, reads)
        SelectionKeys.refuseReserved(request.selections)
        val boundIdentity = identity.takeIf { reads }
        val response = runtime.evaluate(principal, resolved, request, preflight, boundIdentity, test)
        if (response != null) {
            test.lifetime.evaluated(response)
            val executionFailure = pickerFailure(response)
            if (executionFailure != null) return test.lifetime.summary(null, "failed", executionFailure)
        }
        val values = response?.let(runtime::valuesOf).orEmpty()
        val plan =
            planner.plan(
                resolved.served.body,
                request.scope,
                request.targets,
                values,
                runtime.endUserArgument(resolved, boundIdentity),
            )
        val workspaceId = principal.requireWorkspace().id
        val admitted = runtime.admitSuspending(workspaceId, resolved, plan)
        try {
            val job = runtime.jobs.job(principal, resolved, request, plan, admitted, test)
            val state = runTestJob(test, job, identity)
            return test.lifetime.summary(job.refreshId, state)
        } finally {
            admitted.close()
        }
    }

    private fun pickerFailure(response: EvaluateResponse): String? {
        val errors = response.parameters.flatMap { it.state.errors }
        if (errors.any { it.code in TEST_SELECTION_REFUSALS }) return null
        return errors.firstOrNull()?.code
    }

    @Suppress("TooGenericExceptionCaught") // an admitted row must be ended even if starting it fails
    private suspend fun runTestJob(test: DashboardTestRefresh, job: RefreshJob, identity: EndUserId?): String {
        val refreshId = job.refreshId
        abortSignal.register(refreshId)
        val began = System.nanoTime()
        var rowCommitted = false
        try {
            test.transactions.executeWithoutResult {
                test.lifetime.checkpoint()
                if (!refreshes.insertRunning(runtime.jobs.recordOf(test.ctx.principal, test.resolved, test.request, job))) {
                    throw RuntimeRequests.bad("refresh_id", RuntimeRequests.REUSED)
                }
                test.lifetime.admitted(refreshId)
            }
            rowCommitted = true
            runtime.auditViewAs(test.ctx.principal, job, identity, allowed = true)
            val result =
                engine.run(
                    job,
                    RefreshPorts(
                        test.lifetime::event,
                        RepositoryRefreshLedger(refreshes),
                        AuditingRefreshAudit(audit, refreshes),
                        abortSignal,
                        canceller,
                    ),
                )
            metrics.refreshEnded(result.status, Duration.ofNanos(System.nanoTime() - began))
            return DashboardTestResult.state(result.status)
        } catch (failure: Throwable) {
            if (rowCommitted) {
                val state = test.lifetime.ended() ?: RefreshStatus.FAILED
                runCatching { refreshes.finish(refreshId, state, "{}") }.onFailure(failure::addSuppressed)
            }
            throw failure
        } finally {
            abortSignal.forget(refreshId)
        }
    }

    private companion object {
        val TEST_SELECTION_REFUSALS =
            setOf(ParameterErrorCodes.EVALUATE_INVALID_VALUE_TYPE, ParameterErrorCodes.EVALUATE_CONSTRAINT_VIOLATION)
    }
}

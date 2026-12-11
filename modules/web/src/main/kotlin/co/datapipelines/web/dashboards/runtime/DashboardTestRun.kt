package co.datapipelines.web.dashboards.runtime

import co.datapipelines.application.lens.PromoterLens
import co.datapipelines.executor.ExecutorConfig
import co.datapipelines.mcp.DashboardTestCancellationRegistry
import co.datapipelines.mcp.McpToolContext
import co.datapipelines.parameters.EndUserReadings
import co.datapipelines.parameters.SetPreflight
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.visualization.ActionScope
import co.datapipelines.visualization.ArtifactValidation
import co.datapipelines.visualization.ArtifactVersion
import co.datapipelines.visualization.DashboardBody
import co.datapipelines.visualization.DashboardDocument
import co.datapipelines.visualization.DashboardErrorCodes
import co.datapipelines.visualization.DashboardRuntimeConfig
import co.datapipelines.visualization.DashboardService
import co.datapipelines.visualization.LookupPreparation
import co.datapipelines.web.dashboards.LookupQueries
import co.datapipelines.web.visualizations.ArtifactFamily
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runInterruptible
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Resolves and validates the working version, then hands the resulting inputs to the dashboard runtime. */
@Suppress("LongParameterList") // one collaborator for each preflight and runtime boundary
internal class DashboardTestRun(
    private val dashboards: DashboardService,
    private val lens: PromoterLens,
    private val resolver: DashboardRuntimeResolver,
    private val pins: DashboardTestPins,
    private val lookups: LookupQueries,
    private val readings: EndUserReadings,
    private val runtime: DashboardRuntime,
    private val transformer: WebDashboardTransformer,
    private val runtimeConfig: DashboardRuntimeConfig,
    private val executorConfig: ExecutorConfig,
    private val scope: CoroutineScope,
    manager: PlatformTransactionManager,
    private val residual: AtomicInteger,
) {
    private val capture =
        TransactionTemplate(manager).apply {
            isReadOnly = true
            isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
            timeout = executorConfig.executionTimeoutSeconds.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
    private val writes = TransactionTemplate(manager)

    private sealed interface Prepared {
        val served: ArtifactVersion<DashboardBody>

        class Invalid(
            override val served: ArtifactVersion<DashboardBody>,
            val verdict: ArtifactValidation.Invalid,
        ) : Prepared

        class Ready(
            val resolved: ResolvedDashboard,
            val pins: DashboardTestPins.Captured,
            val preflight: SetPreflight?,
            val query: LookupQueries.Query?,
        ) : Prepared {
            override val served get() = resolved.served
        }
    }

    suspend fun run(
        ctx: McpToolContext,
        id: UUID,
        endUserId: Any?,
        selections: String?,
        cancellation: DashboardTestCancellationRegistry.Handle,
    ): Any {
        val lifetime =
            DashboardTestLifetime(ctx, cancellation, executorConfig.executionTimeoutSeconds, executorConfig.cancelGraceSeconds, residual)
        return lifetime.run(scope, runtime::stopTestRefresh) {
            when (val prepared = runInterruptible { requireNotNull(capture.execute { capture(ctx, id, lifetime) }) }) {
                is Prepared.Invalid -> {
                    DashboardTestResult(prepared.served, emptyList(), ctx.correlationId).invalid(prepared.verdict.result.failures)
                }

                is Prepared.Ready -> {
                    finishValidation(ctx, prepared, endUserId, selections, lifetime)
                }
            }
        }
    }

    private fun capture(
        ctx: McpToolContext,
        id: UUID,
        lifetime: DashboardTestLifetime,
    ): Prepared {
        val workspaceId = ctx.principal.requireWorkspace().id
        val served =
            dashboards.findWorking(workspaceId, lens.viewFor(ctx.principal).dashboards, id)
                ?: throw ArtifactFamily.DASHBOARD.notFound(id.toString())
        val effectiveSeconds = RuntimeViews.refreshSeconds(served.body, runtimeConfig)
        if (effectiveSeconds > 0) lifetime.clamp(effectiveSeconds)
        val document = DashboardDocument(served.record.name, served.body)
        val shape = dashboards.validateDefinition(workspaceId, document)
        val templateSession = pins.session(workspaceId)
        val query =
            try {
                served.body.endUserLookup?.let { lookups.inspect(workspaceId, it, requireReleased = false, snapshot = templateSession) }
            } catch (failure: LookupQueries.CannotPrepare) {
                val verdict = dashboards.withLookupFailures(shape, listOf(failure.failure) + failure.additional)
                return Prepared.Invalid(served, verdict as ArtifactValidation.Invalid)
            }
        if (shape is ArtifactValidation.Invalid) return Prepared.Invalid(served, shape)
        lifetime.checkpoint()
        val resolved = resolver.resolveDependencies(workspaceId, served)
        val captured = pins.capture(workspaceId, resolved, templateSession)
        val preflight = resolved.set?.let { readings.preflightCaptured(it.body, captured.templates.snapshot) }
        return Prepared.Ready(resolved, captured, preflight, query)
    }

    private suspend fun finishValidation(
        ctx: McpToolContext,
        prepared: Prepared.Ready,
        identity: Any?,
        selectionText: String?,
        lifetime: DashboardTestLifetime,
    ): Any {
        val parameters =
            prepared.resolved.set
                ?.body
                ?.parameters
                ?.map { it.name }
                .orEmpty()
        val projection = DashboardTestResult(prepared.served, parameters, ctx.correlationId)
        lifetime.checkpoint()
        val trial = prepared.query?.let { lookups.trial(it, lifetime::worker) }
        if (trial is LookupPreparation.Refused) {
            if (trial.failures.any { it.details["reason"] == "end_user_lookup_changed" }) {
                throw DatapipelinesException(DashboardErrorCodes.RUNTIME_CONFIGURATION_STALE, "Dashboard content changed after validation.")
            }
            return projection.invalid(trial.failures)
        }
        lifetime.validated(projection)
        val (selections, stored) =
            RuntimeRequests.selectionObject(
                selectionText?.let { RuntimeRequests.tree("{\"selections\":$it}").get("selections") },
            )
        val request =
            RefreshRequest(
                prepared.resolved.configurationId,
                UUID.randomUUID(),
                UUID.randomUUID(),
                0,
                selections,
                stored,
                ActionScope.ALL,
                emptyList(),
            )
        return runtime.testRefresh(
            DashboardTestRefresh(
                ctx,
                prepared.resolved,
                request,
                prepared.preflight,
                prepared.pins,
                transformer.captured(prepared.pins.templates, lifetime.deadlineNanos(), lifetime::worker),
                identity,
                lifetime,
                writes,
            ),
        )
    }
}

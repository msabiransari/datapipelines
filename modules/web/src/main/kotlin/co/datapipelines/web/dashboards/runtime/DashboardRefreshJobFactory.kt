package co.datapipelines.web.dashboards.runtime

import co.datapipelines.application.dashboards.Admission
import co.datapipelines.application.dashboards.InvocationSpec
import co.datapipelines.application.dashboards.RefreshJob
import co.datapipelines.application.dashboards.RefreshPlan
import co.datapipelines.application.dashboards.TargetSpec
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.visualization.DashboardRuntimeConfig
import co.datapipelines.visualization.RefreshRecord
import co.datapipelines.visualization.RefreshStatus
import co.datapipelines.web.pipelines.executedByKeyKind
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import java.time.Instant

/** Builds the same refresh job and durable record for both dashboard surfaces. */
internal class DashboardRefreshJobFactory(
    private val config: DashboardRuntimeConfig,
) {
    fun job(
        principal: AuthenticatedPrincipal,
        resolved: ResolvedDashboard,
        request: RefreshRequest,
        plan: RefreshPlan,
        admitted: Admission,
        test: DashboardTestRefresh? = null,
    ): RefreshJob {
        val body = resolved.served.body
        return RefreshJob(
            refreshId = request.refreshId,
            workspaceId = principal.requireWorkspace().id,
            userId = principal.userId,
            executedByKeyKind = principal.executedByKeyKind(),
            dashboardId = resolved.served.record.id,
            dashboardVersion = resolved.served.detail.version,
            scope = request.scope,
            instanceId = request.instanceId,
            plan = plan,
            targets =
                body.visualizations.filter { it.name in plan.targets }.associate { occurrence ->
                    val pinned = resolved.visualizations.getValue(occurrence.name)
                    occurrence.name to
                        TargetSpec(
                            occurrence.name,
                            occurrence.visualization,
                            pinned.body,
                            occurrence.inputs.mapValues { it.value.source },
                            occurrence.timeoutSeconds,
                        )
                },
            invocations =
                plan.invocations.associate { invocation ->
                    val source = resolved.sources.getValue(invocation.sources.first())
                    invocation.id to
                        InvocationSpec(invocation.id, source.record.id, source.version, source.executable.pipeline, invocation.parameters)
                },
            deadlineSeconds = RuntimeViews.refreshSeconds(body, config),
            reservation = admitted.reservation,
            startedAt = Instant.now(),
            allowDraftDependencies = resolved.served.detail.status == co.datapipelines.pipeline.PipelineVersionStatus.DRAFT,
            templatePins = test?.pins?.templates,
            requirePinnedPipeline =
                test?.let {
                    { body, id, version ->
                        it.lifetime.checkpoint()
                        it.pins.requirePipeline(body, id, version)
                    }
                },
            requirePinnedBodyHash = test?.pins?.requireBodyHash,
            correlationId = test?.ctx?.correlationId ?: request.refreshId,
            physicalWorker = test?.lifetime?.let { run -> run::worker },
            finishTest = test?.lifetime?.let { run -> run::ended },
            testResult = test?.lifetime?.let { run -> run::resultReady },
            capturedTransformer = test?.transformer,
        )
    }

    fun recordOf(
        principal: AuthenticatedPrincipal,
        resolved: ResolvedDashboard,
        request: RefreshRequest,
        job: RefreshJob,
    ) = RefreshRecord(
        id = request.refreshId,
        dashboardId = resolved.served.record.id,
        dashboardVersion = resolved.served.detail.version,
        workspaceId = principal.requireWorkspace().id,
        instanceId = request.instanceId,
        // V43's CHECK wants exactly one: a session names its person, a key its credential (L5).
        principalUserId = principal.takeIf { it.keyId == null }?.userId,
        principalKeyId = principal.keyId,
        scope = request.scope,
        targetsJson =
            JsonNodeFactory.instance
                .arrayNode()
                .also { array -> job.plan.targets.forEach(array::add) }
                .toString(),
        parameterRevision = request.parameterRevision,
        selectionsJson = request.selectionsJson,
        status = RefreshStatus.RUNNING,
        startedAt = job.startedAt,
        finishedAt = null,
        summaryJson = "{}",
    )
}

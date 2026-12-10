package co.datapipelines.web.dashboards.runtime

import co.datapipelines.application.dashboards.Admission
import co.datapipelines.application.dashboards.AdmissionResult
import co.datapipelines.application.dashboards.RefreshAdmission
import co.datapipelines.application.dashboards.RefreshEngine
import co.datapipelines.application.dashboards.RefreshEvent
import co.datapipelines.application.dashboards.RefreshJob
import co.datapipelines.application.dashboards.RefreshPlan
import co.datapipelines.application.dashboards.RefreshPlanner
import co.datapipelines.application.dashboards.RefreshPorts
import co.datapipelines.application.dashboards.RefreshResult
import co.datapipelines.application.lens.PromoterLens
import co.datapipelines.auth.ApiKeyKind
import co.datapipelines.auth.AuditEventSink
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.KeyRole
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.executor.ExecutionCancellationService
import co.datapipelines.executor.ExecutionSlots
import co.datapipelines.executor.RefreshAbortFlags
import co.datapipelines.executor.RefreshStartMarker
import co.datapipelines.executor.RefreshStartMarkers
import co.datapipelines.executor.StartMarkerRegistration
import co.datapipelines.parameters.ParameterEvaluator
import co.datapipelines.parameters.ParameterSetVersion
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.visualization.ActionScope
import co.datapipelines.visualization.ArtifactRecord
import co.datapipelines.visualization.ArtifactVersion
import co.datapipelines.visualization.DashboardBody
import co.datapipelines.visualization.DashboardRefreshRepository
import co.datapipelines.visualization.DashboardRuntimeConfig
import co.datapipelines.visualization.DashboardService
import co.datapipelines.visualization.RefreshStatus
import co.datapipelines.web.config.SseProperties
import co.datapipelines.web.sse.ExecutionStreamRegistry
import co.datapipelines.web.sse.SseJson
import co.datapipelines.web.sse.StreamVerdict
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.atomic.AtomicLong

/**
 * A [DashboardRuntime] whose stream accounting is REAL (#1136): the registry, the admission, the abort signal and the
 * meters are production's, and the start markers keep the store's own rules in memory. Everything a refresh COMPUTES
 * is a double: the dashboard resolves to an empty plain board, the planner answers [invocations], and the engine runs
 * until [ended] completes and then writes its last frame, as the real one does.
 */
internal class StreamBudgetRuntime(
    perUser: Int = 2,
    perEndUser: Int = 2,
    perKey: Int = 4,
    config: DashboardRuntimeConfig = DashboardRuntimeConfig(maxWaitSeconds = 0, maxConcurrentRefreshesPerWorkspace = 100),
    set: ParameterSetVersion? = null,
) {
    val workspaceId: UUID = UUID.randomUUID()
    val dashboardId: UUID = UUID.randomUUID()
    val clock = AtomicLong(1_000_000L)
    val meters = SimpleMeterRegistry()
    val markers = InFlightMarkers()
    val ended = CompletableDeferred<Unit>()
    val evaluator = mockk<ParameterEvaluator>()
    val planner = mockk<RefreshPlanner>()
    val refreshes = mockk<DashboardRefreshRepository>()
    val audit = mockk<AuditEventSink>(relaxed = true)
    val abort = spyk(RefreshAbortSignal(mockk<RefreshAbortFlags>(relaxed = true), remotePollMillis = 15_000L, nowMillis = clock::get))
    val admission = RefreshAdmission(ExecutionSlots(EXECUTIONS, EXECUTIONS), config)
    private val properties =
        SseProperties(
            heartbeatIntervalSeconds = 1,
            disconnectGraceSeconds = GRACE_SECONDS,
            maxStreamsPerUser = perUser,
            maxStreamsPerEndUser = perEndUser,
            maxStreamsPerDashboardKey = perKey,
        )
    val executions = ExecutionStreamRegistry(properties, mockk(relaxed = true), SseJson.mapper, mockk(relaxed = true))
    val streams =
        spyk(
            RefreshStreamRegistry(
                properties,
                executions,
                abort,
                SseJson.mapper,
                mockk<ScheduledExecutorService>(relaxed = true),
                clock::get,
            ),
        )
    private val engine = mockk<RefreshEngine>()
    private val resolver = mockk<DashboardRuntimeResolver>()
    private val authority = mockk<RefreshStreamAuthority>()

    private val runtime =
        DashboardRuntime(
            resolver,
            evaluator,
            refreshes,
            admission,
            engine,
            streams,
            authority,
            abort,
            mockk<RefreshAbortFlags>(relaxed = true),
            markers,
            mockk<ExecutionCancellationService>(relaxed = true),
            audit,
            mockk<DashboardService>(),
            mockk<PromoterLens>(relaxed = true),
            config,
            CoroutineScope(Dispatchers.Default),
            mockk(),
            DashboardMetrics(meters),
            RuntimeFixtures.nonReadingSets(),
            planner,
        )

    init {
        val served = mockk<ArtifactVersion<DashboardBody>>()
        every { served.record } returns mockk<ArtifactRecord> { every { id } returns dashboardId }
        every { served.body } returns
            mockk<DashboardBody> {
                every { visualizations } returns emptyList()
                every { timeouts } returns null
            }
        every { served.detail } returns
            mockk {
                every { version } returns 1
                every { status } returns PipelineVersionStatus.RELEASED
            }
        every { resolver.resolve(workspaceId, any(), dashboardId, any()) } returns
            ResolvedDashboard(served, emptyMap(), set, emptyMap(), CONFIGURATION_ID)
        every { refreshes.find(any(), any()) } returns null
        every { refreshes.insertRunning(any()) } returns true
        every { refreshes.finish(any(), any(), any()) } returns true
        every { authority.access(any()) } returns RefreshStreamAccess(StreamVerdict.ALLOWED, executionRead = false)
        plans(0)
        coEvery { engine.run(any(), any()) } coAnswers {
            ended.await()
            val refreshId = firstArg<RefreshJob>().refreshId
            secondArg<RefreshPorts>().events.emit(RefreshEvent.Completed(refreshId, "COMPLETED", emptyMap()))
            RefreshResult(RefreshStatus.COMPLETED, emptyMap(), JsonNodeFactory.instance.objectNode())
        }
    }

    /** The plan needs [invocations] executions, read by the admission alone. */
    fun plans(invocations: Int) {
        every { planner.plan(any(), any(), any(), any(), any()) } returns
            RefreshPlan(emptyList(), List(invocations) { mockk() }, emptyMap(), emptyMap())
    }

    /** One `POST /runtime/visualizations`, its `DP-End-User-Id` occurrences being [header]. */
    fun start(
        principal: AuthenticatedPrincipal,
        vararg header: String,
        refreshId: UUID = UUID.randomUUID(),
        selections: Map<String, JsonNode?> = emptyMap(),
        configurationId: String = CONFIGURATION_ID,
    ): SseEmitter =
        runtime.startRefresh(
            principal,
            dashboardId,
            RefreshRequest(
                configurationId = configurationId,
                instanceId = UUID.randomUUID(),
                refreshId = refreshId,
                parameterRevision = 1,
                selections = selections,
                selectionsJson = "{}",
                scope = ActionScope.ALL,
                targets = emptyList(),
            ),
            endUserHeader = header.toList(),
        )

    /** Takes one of the admission's places, as another refresh of the workspace does. */
    fun occupyAdmission(): Admission = runBlocking { (admission.admit(workspaceId, 0) as AdmissionResult.Admitted).admission }

    /** A refresh stream opened without the runtime, for a capacity the test did not earn through a start. */
    fun openStream(
        principal: AuthenticatedPrincipal,
        person: String?,
    ): RefreshStream = streams.open(UUID.randomUUID(), principal, authority, person?.let(::EndUserId))

    /** The refusals counted so far, by `reason` — every reason the metric has, zero included. */
    fun refusals(): Map<String, Int> =
        REASONS.associateWith { meters.counter(DashboardMetrics.REFRESHES_REFUSED, "reason", it).count().toInt() }

    fun dashboardKey(
        id: String = "dpk-one",
        userId: UUID = UUID.nameUUIDFromBytes(id.toByteArray()),
    ): AuthenticatedPrincipal = key(id, userId, ApiKeyKind.DASHBOARD, KeyRole.DASHBOARD_VIEWER)

    fun key(
        id: String,
        userId: UUID,
        kind: ApiKeyKind,
        role: KeyRole,
    ) = AuthenticatedPrincipal(
        userId = userId,
        email = "$id@key.test",
        displayName = id,
        authMethod = AuthMethod.API_KEY,
        keyId = id,
        keyKind = kind,
        keyRole = role,
        workspace = WorkspaceContext(workspaceId, "acme", WorkspaceRole.VIEWER),
    )

    fun member(
        role: WorkspaceRole = WorkspaceRole.AUTHOR,
        userId: UUID = UUID.randomUUID(),
    ) = AuthenticatedPrincipal(
        userId = userId,
        email = "member@example.test",
        displayName = "Member",
        authMethod = AuthMethod.OIDC,
        workspace = WorkspaceContext(workspaceId, "acme", role),
    )

    /**
     * The start-marker store's contract (`RedisRefreshStartMarkers`) in memory: written once per refresh id, bounded
     * per principal, the newest refused at the bound.
     */
    class InFlightMarkers : RefreshStartMarkers {
        private val held = ConcurrentHashMap<UUID, RefreshStartMarker>()

        /** The `perPrincipalLimit` of every registration, in order. */
        val limits = CopyOnWriteArrayList<Int>()

        /** Every refresh id a start cleared. */
        val cleared = CopyOnWriteArrayList<UUID>()

        val inFlight: Int get() = held.size

        /** A marker another instance of the deployment wrote. */
        fun seed(marker: RefreshStartMarker) {
            held[marker.refreshId] = marker
        }

        @Synchronized
        override fun register(
            marker: RefreshStartMarker,
            ttlSeconds: Long,
            perPrincipalLimit: Int,
        ): StartMarkerRegistration {
            limits += perPrincipalLimit
            return when {
                held.containsKey(marker.refreshId) -> {
                    StartMarkerRegistration.ALREADY_IN_FLIGHT
                }

                held.values.count { it.principalUserId == marker.principalUserId } >= perPrincipalLimit -> {
                    StartMarkerRegistration.AT_BOUND
                }

                else -> {
                    held[marker.refreshId] = marker
                    StartMarkerRegistration.REGISTERED
                }
            }
        }

        override fun find(
            workspaceId: UUID,
            refreshId: UUID,
        ): RefreshStartMarker? = held[refreshId]

        override fun clear(
            workspaceId: UUID,
            principalUserId: UUID,
            refreshId: UUID,
        ) {
            cleared += refreshId
            held.remove(refreshId)
        }
    }

    companion object {
        const val CONFIGURATION_ID = "cid"
        const val GRACE_SECONDS = 2L
        private const val EXECUTIONS = 100
        private val REASONS =
            listOf(
                DashboardMetrics.REASON_STREAM_LIMIT,
                DashboardMetrics.REASON_STREAM_LIMIT_END_USER,
                DashboardMetrics.REASON_STREAM_LIMIT_KEY,
                DashboardMetrics.REASON_SATURATED,
                DashboardMetrics.REASON_NEVER_ADMISSIBLE,
            )
    }
}

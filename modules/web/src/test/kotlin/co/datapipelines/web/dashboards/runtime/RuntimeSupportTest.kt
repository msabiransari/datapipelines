package co.datapipelines.web.dashboards.runtime

import co.datapipelines.application.dashboards.AdmissionResult
import co.datapipelines.application.dashboards.RefreshAdmission
import co.datapipelines.executor.ExecutionSlots
import co.datapipelines.persistence.FailureShape
import co.datapipelines.persistence.ScheduledJob
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.typesystem.LogicalType
import co.datapipelines.visualization.ActionScope
import co.datapipelines.visualization.ArtifactJson
import co.datapipelines.visualization.ArtifactRecord
import co.datapipelines.visualization.ArtifactRef
import co.datapipelines.visualization.ArtifactVersion
import co.datapipelines.visualization.ArtifactVersionDetail
import co.datapipelines.visualization.DashboardBody
import co.datapipelines.visualization.DashboardLayout
import co.datapipelines.visualization.DashboardObjectType
import co.datapipelines.visualization.DashboardRefreshRepository
import co.datapipelines.visualization.DashboardRuntimeConfig
import co.datapipelines.visualization.DashboardTimeouts
import co.datapipelines.visualization.RefreshExecutionLink
import co.datapipelines.visualization.RefreshRecord
import co.datapipelines.visualization.RefreshStatus
import co.datapipelines.visualization.RendererKind
import co.datapipelines.visualization.RendererSpec
import co.datapipelines.visualization.VisualizationBody
import co.datapipelines.visualization.VisualizationOccurrence
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.dao.QueryTimeoutException
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** The small pieces around the runtime: the revision counter, the views' pure parts, the housekeeping and the metrics. */
class RuntimeSupportTest {
    // ---- ParameterRevisions ---------------------------------------------------------------------------------

    @Test
    fun `revisions climb per instance from one, independently`() {
        val revisions = ParameterRevisions()
        val a = UUID.randomUUID()
        val b = UUID.randomUUID()

        listOf(revisions.next(a), revisions.next(a), revisions.next(b), revisions.next(a)) shouldBe listOf(1, 2, 1, 3)
    }

    @Test
    fun `the tracked instances are bounded - the least recently used starts again from one`() {
        val revisions = ParameterRevisions(maxInstances = 2)
        val first = UUID.randomUUID()
        revisions.next(first)
        revisions.next(first)
        revisions.next(UUID.randomUUID())
        revisions.next(UUID.randomUUID()) // evicts `first`

        revisions.tracked() shouldBe 2
        revisions.next(first) shouldBe 1
    }

    // ---- RuntimeViews -----------------------------------------------------------------------------------------

    @Test
    fun `the refresh deadline is the dashboard's own or the default - never above the cap`() {
        val runtime = DashboardRuntimeConfig(defaultRefreshSeconds = 100, maxRefreshSeconds = 300)
        val body = { seconds: Int? ->
            DashboardBody("d", visualizations = emptyList(), layout = DashboardLayout(), timeouts = seconds?.let { DashboardTimeouts(it) })
        }

        RuntimeViews.refreshSeconds(body(null), runtime) shouldBe 100
        RuntimeViews.refreshSeconds(body(250), runtime) shouldBe 250
        // the validator refuses this at save; the view would still not exceed it
        RuntimeViews.refreshSeconds(body(9_999), runtime) shouldBe 300
    }

    @Test
    fun `the runtime config carries each pinned visualization's display name and description for the card headings - 473`() {
        val at = Instant.parse("2026-10-06T00:00:00Z")
        val user = UUID.randomUUID()

        fun pinned(
            displayName: String,
            description: String?,
        ): ArtifactVersion<VisualizationBody> {
            val id = UUID.randomUUID()
            return ArtifactVersion(
                ArtifactRecord(id, UUID.randomUUID(), "dbr/viz", "v", "", 1, at, at, user),
                ArtifactVersionDetail(id, 1, PipelineVersionStatus.RELEASED, "h", at, user),
                VisualizationBody(
                    displayName = displayName,
                    description = description,
                    renderer = RendererSpec(RendererKind.TABLE, "1"),
                    inputs = emptyMap(),
                    config = ArtifactJson.mapper.readTree("""{"columns":[]}""") as ObjectNode,
                ),
            )
        }

        val occurrence =
            VisualizationOccurrence(
                name = "rev",
                type = DashboardObjectType.VISUALIZATION,
                visualization = ArtifactRef("v", 1),
            )
        val dashboardId = UUID.randomUUID()
        val servedId = UUID.randomUUID()
        val served =
            ArtifactVersion(
                ArtifactRecord(servedId, dashboardId, "dbr/dashboard", "Board", "", 3, at, at, user),
                ArtifactVersionDetail(servedId, 3, PipelineVersionStatus.RELEASED, "h", at, user),
                DashboardBody(
                    displayName = "Board",
                    visualizations = listOf(occurrence),
                    layout = DashboardLayout(),
                ),
            )
        val resolved =
            ResolvedDashboard(
                served = served,
                visualizations = mapOf("rev" to pinned("Revenue by region", "Monthly revenue, every region")),
                set = null,
                sources = emptyMap(),
                configurationId = "cfg-1",
            )

        val config = RuntimeViews.config(resolved, DashboardRuntimeConfig(), emptyMap(), 15L)
        // The configuration's members, whole and in order (#987 D5, O-13: the page learns nothing about a chart
        // library from the wire).
        config.fieldNames().asSequence().toList() shouldBe CONFIG_MEMBERS
        val visualization = config["visualizations"][0]

        visualization["name"].asText() shouldBe "rev"
        // The card heading's wire source: the pinned VERSION's display name and description,
        // version-scoped — not the artifact record's name ("v"), not the dashboard's ("Board").
        visualization["display_name"].asText() shouldBe "Revenue by region"
        visualization["description"].asText() shouldBe "Monthly revenue, every region"

        // An optional description the body omits rides as JSON null, never a missing key —
        // the client reads the field unconditionally.
        val withoutDescription =
            ResolvedDashboard(
                served = served,
                visualizations = mapOf("rev" to pinned("Revenue by region", null)),
                set = null,
                sources = emptyMap(),
                configurationId = "cfg-1",
            )
        val noDescription = RuntimeViews.config(withoutDescription, DashboardRuntimeConfig(), emptyMap(), 15L)
        noDescription["visualizations"][0]["description"].isNull shouldBe true
    }

    @Test
    fun `the served configuration carries the heartbeat interval for the stall watchdog - 1123`() {
        val at = Instant.parse("2026-10-06T00:00:00Z")
        val user = UUID.randomUUID()
        val dashboardId = UUID.randomUUID()
        val servedId = UUID.randomUUID()
        val served =
            ArtifactVersion(
                ArtifactRecord(servedId, dashboardId, "dbr/dashboard", "Board", "", 1, at, at, user),
                ArtifactVersionDetail(servedId, 1, PipelineVersionStatus.RELEASED, "h", at, user),
                DashboardBody(displayName = "Board", visualizations = emptyList(), layout = DashboardLayout()),
            )
        val resolved =
            ResolvedDashboard(
                served = served,
                visualizations = emptyMap(),
                set = null,
                sources = emptyMap(),
                configurationId = "cfg-1",
            )
        // A non-default configured heartbeat (7 s) is projected, whole, into timeouts.heartbeat_seconds.
        RuntimeViews.config(resolved, DashboardRuntimeConfig(), emptyMap(), 7L)["timeouts"]["heartbeat_seconds"].asLong() shouldBe 7L
    }

    @Test
    fun `a chart occurrence carries its columns as wire types and a table occurrence carries none - 860`() {
        val at = Instant.parse("2026-11-08T00:00:00Z")
        val user = UUID.randomUUID()

        fun pinned(
            kind: RendererKind,
            config: String,
        ): ArtifactVersion<VisualizationBody> {
            val id = UUID.randomUUID()
            return ArtifactVersion(
                ArtifactRecord(id, UUID.randomUUID(), "dbr/viz", "v", "", 1, at, at, user),
                ArtifactVersionDetail(id, 1, PipelineVersionStatus.RELEASED, "h", at, user),
                VisualizationBody(
                    displayName = "v",
                    renderer = RendererSpec(kind, "1"),
                    inputs = emptyMap(),
                    config = ArtifactJson.mapper.readTree(config) as ObjectNode,
                ),
            )
        }
        val occurrence = { name: String ->
            VisualizationOccurrence(name = name, type = DashboardObjectType.VISUALIZATION, visualization = ArtifactRef("v", 1))
        }
        val servedId = UUID.randomUUID()
        val resolved =
            ResolvedDashboard(
                served =
                    ArtifactVersion(
                        ArtifactRecord(servedId, UUID.randomUUID(), "dbr/dashboard", "Board", "", 1, at, at, user),
                        ArtifactVersionDetail(servedId, 1, PipelineVersionStatus.RELEASED, "h", at, user),
                        DashboardBody(
                            displayName = "Board",
                            visualizations = listOf(occurrence("bars"), occurrence("rows")),
                            layout = DashboardLayout(),
                        ),
                    ),
                visualizations =
                    mapOf(
                        "bars" to pinned(RendererKind.CHART, """{"mark":{"type":"bar"}}"""),
                        "rows" to pinned(RendererKind.TABLE, """{"columns":[]}"""),
                    ),
                set = null,
                sources = emptyMap(),
                configurationId = "cfg-1",
            )
        val columns =
            mapOf(
                "bars" to linkedMapOf("amount" to LogicalType.BIGINTEGER, "region" to LogicalType.STRING),
                "rows" to mapOf("ignored" to LogicalType.STRING),
            )

        val entries = RuntimeViews.config(resolved, DashboardRuntimeConfig(), columns, 15L)["visualizations"]

        entries[0]["columns"].toString() shouldBe """{"amount":"BIGINTEGER","region":"STRING"}"""
        entries[1].has("columns") shouldBe false
        // A chart whose contract is unknowable still carries the key: the runtime reads `{}` as "no contract".
        RuntimeViews.config(resolved, DashboardRuntimeConfig(), emptyMap(), 15L)["visualizations"][0]["columns"].toString() shouldBe "{}"
    }

    @Test
    fun `a refresh view lists executions only for a reader of executions`() {
        val record =
            RefreshRecord(
                UUID.randomUUID(),
                UUID.randomUUID(),
                2,
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                null,
                ActionScope.ALL,
                "[]",
                4,
                """{"year":2026}""",
                RefreshStatus.PARTIAL,
                Instant.parse("2026-09-29T10:00:00Z"),
                Instant.parse("2026-09-29T10:00:03Z"),
                """{"targets":{}}""",
            )
        val links = listOf(RefreshExecutionLink(record.id, "s", UUID.randomUUID(), shared = true))

        val withLinks = RuntimeViews.refresh(record, links, showExecutions = true)
        val without = RuntimeViews.refresh(record, links, showExecutions = false)

        withLinks["executions"][0]["source"].asText() shouldBe "s"
        withLinks["executions"][0]["shared"].asBoolean() shouldBe true
        without.has("executions") shouldBe false // a promoter's refresh names no execution
        withLinks["status"].asText() shouldBe "PARTIAL"
        withLinks["scope"].asText() shouldBe "all"
        withLinks["selections"]["year"].asInt() shouldBe 2026
        withLinks["finished_at"].asText() shouldBe "2026-09-29T10:00:03Z"
    }

    // ---- housekeeping -----------------------------------------------------------------------------------------

    @Test
    fun `the sweeper reports the rows it closed, and a store fault is a zero tick - retried, never thrown`() {
        val repository = mockk<DashboardRefreshRepository>()
        val ids = listOf(UUID.randomUUID(), UUID.randomUUID())
        every { repository.sweepStale(915) } returns ids
        DashboardRefreshSweeper(repository, 915).sweepOnce() shouldBe 2

        every { repository.sweepStale(915) } throws DataAccessResourceFailureException("db down: SECRET-ROW")
        DashboardRefreshSweeper(repository, 915).sweepOnce() shouldBe 0
        shouldThrow<IllegalArgumentException> { DashboardRefreshSweeper(repository, 0) }
        FailureShape.cause(DataAccessResourceFailureException("x")) shouldBe "DataAccessResourceFailureException"
    }

    @Test
    fun `retention purges finished refreshes on the event cutoff, and a store fault is a zero step`() {
        val repository = mockk<DashboardRefreshRepository>()
        every { repository.deleteFinishedOlderThan(7) } returns 3
        DashboardRefreshRetention(repository, 7).retainOnce() shouldBe 3
        verify(exactly = 1) { repository.deleteFinishedOlderThan(7) }

        every { repository.deleteFinishedOlderThan(7) } throws DataAccessResourceFailureException("down")
        DashboardRefreshRetention(repository, 7).retainOnce() shouldBe 0
        shouldThrow<IllegalArgumentException> { DashboardRefreshRetention(repository, 0) }
    }

    /**
     * #636: a failed sweep tick — a statement that threw, or was cancelled at its bound (`57014`) — is one
     * `tick_failed{job=dashboard_refresh_sweep}`; a tick that succeeds, empty or not, is none.
     */
    @Test
    fun `a failed sweep tick is counted once under job=dashboard_refresh_sweep - a good tick never`() {
        val repository = mockk<DashboardRefreshRepository>()
        val registry = SimpleMeterRegistry()
        val sweeper = DashboardRefreshSweeper(repository, 915, registry)
        every { repository.sweepStale(915) } returns listOf(UUID.randomUUID())
        sweeper.sweepOnce()
        every { repository.sweepStale(915) } returns emptyList()
        sweeper.sweepOnce()
        failedTicks(registry, "dashboard_refresh_sweep") shouldBe 0.0

        every { repository.sweepStale(915) } throws QueryTimeoutException("canceling statement due to statement timeout")
        sweeper.sweepOnce() shouldBe 0

        failedTicks(registry, "dashboard_refresh_sweep") shouldBe 1.0
    }

    @Test
    fun `a failed retention step is counted once under job=dashboard_refresh_retention - a good step never`() {
        val repository = mockk<DashboardRefreshRepository>()
        val registry = SimpleMeterRegistry()
        val retention = DashboardRefreshRetention(repository, 7, registry)
        every { repository.deleteFinishedOlderThan(7) } returns 3
        retention.retainOnce()
        failedTicks(registry, "dashboard_refresh_retention") shouldBe 0.0

        every { repository.deleteFinishedOlderThan(7) } throws QueryTimeoutException("canceling statement due to statement timeout")
        retention.retainOnce() shouldBe 0

        failedTicks(registry, "dashboard_refresh_retention") shouldBe 1.0
    }

    private fun failedTicks(
        registry: SimpleMeterRegistry,
        job: String,
    ): Double = registry.counter(ScheduledJob.FAILED_TICK_METER, ScheduledJob.JOB_TAG, job).count()

    // ---- DashboardMetrics -------------------------------------------------------------------------------------

    @Test
    fun `the metrics count endings by status, time them, count refusals and gauge the admission`() {
        val registry = SimpleMeterRegistry()
        val metrics = DashboardMetrics(registry)
        val admission = RefreshAdmission(ExecutionSlots(1, 10), DashboardRuntimeConfig(maxWaitSeconds = 0))

        metrics.bind(admission)
        metrics.refreshEnded(RefreshStatus.COMPLETED, Duration.ofMillis(250))
        metrics.refreshEnded(RefreshStatus.COMPLETED, Duration.ofMillis(750))
        metrics.refreshEnded(RefreshStatus.ABORTED, Duration.ofMillis(5))
        metrics.refused(DashboardMetrics.REASON_SATURATED)
        metrics.refused(DashboardMetrics.REASON_NEVER_ADMISSIBLE)

        registry.counter(DashboardMetrics.REFRESHES, "status", "COMPLETED").count() shouldBe 2.0
        registry.counter(DashboardMetrics.REFRESHES, "status", "ABORTED").count() shouldBe 1.0
        registry
            .timer(
                DashboardMetrics.REFRESH_DURATION,
                "status",
                "COMPLETED",
            ).totalTime(java.util.concurrent.TimeUnit.MILLISECONDS) shouldBe
            1000.0
        registry.counter(DashboardMetrics.REFRESHES_REFUSED, "reason", "saturated").count() shouldBe 1.0
        registry.counter(DashboardMetrics.REFRESHES_REFUSED, "reason", "never_admissible").count() shouldBe 1.0
        registry.get(DashboardMetrics.REFRESHES_ACTIVE).gauge().value() shouldBe 0.0
        val held = (runBlocking { admission.admit(UUID.randomUUID(), executions = 1) } as AdmissionResult.Admitted).admission
        registry.get(DashboardMetrics.REFRESHES_ACTIVE).gauge().value() shouldBe 1.0
        registry.get(DashboardMetrics.EXECUTIONS_RESERVED).gauge().value() shouldBe 1.0
        held.close()
        registry.get(DashboardMetrics.EXECUTIONS_RESERVED).gauge().value() shouldBe 0.0
    }

    private companion object {
        /** The runtime configuration's members, whole and in order: no chart library's name or bundle among them (#987 O-13). */
        val CONFIG_MEMBERS =
            listOf(
                "configuration_id",
                "dashboard",
                "layout",
                "parameter_set",
                "visualizations",
                "groups",
                "actions",
                "action_controls",
                "parameter_scopes",
                "parameter_state",
                "timeouts",
                "budgets",
            )
    }
}

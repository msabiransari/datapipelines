package co.datapipelines.web.pipelines

import co.datapipelines.application.dependencies.ReleasePlanningWalk
import co.datapipelines.application.dependencies.StatementCancelled
import co.datapipelines.application.dependencies.StatementCeiling
import co.datapipelines.application.endpoints.EndpointMethod
import co.datapipelines.application.endpoints.PublishedEndpointVersionRepository
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.DeadlineExceeded
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.parameters.ParameterSetRepository
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.release.StoredReleaseVersion
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.visualization.DashboardRepository
import co.datapipelines.visualization.VisualizationRepository
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.springframework.transaction.support.TransactionOperations
import java.sql.SQLException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID

/**
 * #523 R1 (1), R11 — the planner's two reads outside the walk ([PromotionSource.releases], [PromotionSource.exists]) run
 * under the press's deadline: each statement is handed the smaller of the statement limit and the time left, inside a
 * transaction; a read the press's deadline ended is [DeadlineExceeded] (the planner's `plan_limit_exceeded`), one the
 * statement limit ended first is the family's `metadata_unavailable`, a spent deadline issues nothing, and a result read
 * past the deadline is refused. Shown at layer I by `PromotionSenderIntegrationTest`'s A13 case 3 run 2, whose blocked
 * LAST data read is the RELEASED numbers of the pinned template: before the fix that read ignored the deadline and the
 * press returned when the test's lock was released, 30 s later.
 */
class PromotionSourceReadsBoundTest {
    private val workspace = UUID.randomUUID()
    private val templates = mockk<TemplateRepository>()
    private val endpoints = mockk<PublishedEndpointVersionRepository>()
    private val pipelines = mockk<PipelineRepository>()
    private val parameterSets = mockk<ParameterSetRepository>()
    private val visualizations = mockk<VisualizationRepository>()
    private val dashboards = mockk<DashboardRepository>()
    private val clock = MutableClock(Instant.parse("2026-12-02T12:00:00Z"))
    private val bounds = ArrayList<Duration?>()
    private var transactions = 0

    /** A ceiling that records the bound each read starts with, runs [during] (the database's time), then [cancel]s when asked to. */
    private var cancel = false
    private var during: () -> Unit = {}
    private val ceiling =
        object : StatementCeiling {
            override fun <T> within(
                bound: () -> Duration?,
                read: () -> T,
            ): T {
                bounds += bound()
                during()
                if (cancel) throw StatementCancelled(SQLException("canceling statement due to statement timeout", "57014"))
                return read()
            }
        }

    private val counting =
        object : TransactionOperations {
            override fun <T> execute(action: org.springframework.transaction.support.TransactionCallback<T>): T? {
                transactions++
                return action.doInTransaction(
                    org.springframework.transaction.support
                        .SimpleTransactionStatus(),
                )
            }
        }

    private fun source() = sourceReads().forPress(workspace, UUID.randomUUID())

    private fun sourceReads() =
        PromotionSourceReads(
            PromotionStoredReleases(pipelines, templates, parameterSets, visualizations, dashboards, endpoints),
            mockk<ReleasePlanningWalk>(),
            mockk<PipelineRepository>(),
            templates,
            mockk<ParameterSetRepository>(),
            mockk<VisualizationRepository>(),
            mockk<DashboardRepository>(),
            ceiling = ceiling,
            transactions = counting,
            statementLimit = Duration.ofSeconds(STATEMENT_LIMIT_SECONDS),
        )

    @Test
    fun `a read inside the deadline is bounded by the time left, in its own transaction`() {
        every { templates.findReleasedVersions(workspace, NAME, any()) } returns listOf(StoredReleaseVersion(1, HASH, NAME))
        val deadline = Deadline.after(Duration.ofSeconds(DEADLINE_SECONDS), clock)

        source().releases(FamilyKey.TEMPLATE, NAME, deadline).map { it.version } shouldContainExactly listOf(1)

        bounds shouldContainExactly listOf(Duration.ofSeconds(DEADLINE_SECONDS))
        transactions shouldBe 1
    }

    @Test
    fun `the statement limit bounds a read when it is the smaller of the two`() {
        every { templates.existsId(workspace, NAME) } returns true

        source().exists(FamilyKey.TEMPLATE, NAME, Deadline.after(Duration.ofSeconds(LONG_DEADLINE_SECONDS), clock)) shouldBe true

        bounds shouldContainExactly listOf(Duration.ofSeconds(STATEMENT_LIMIT_SECONDS))
    }

    @Test
    fun `a read cancelled after the press deadline ran out is the press's DeadlineExceeded`() {
        val deadline = Deadline.after(Duration.ofSeconds(DEADLINE_SECONDS), clock)
        cancel = true
        during = { clock.advance(Duration.ofSeconds(DEADLINE_SECONDS)) }

        val ended = shouldThrow<DeadlineExceeded> { source().releases(FamilyKey.TEMPLATE, NAME, deadline) }

        ended.cause.shouldBeInstanceOf<StatementCancelled>()
    }

    @Test
    fun `a read cancelled at the statement limit while the press has time left is the family's metadata_unavailable`() {
        cancel = true

        val refused =
            shouldThrow<DatapipelinesException> {
                source().releases(FamilyKey.TEMPLATE, NAME, Deadline.after(Duration.ofSeconds(LONG_DEADLINE_SECONDS), clock))
            }

        refused.code shouldBe "template.release.metadata_unavailable"
    }

    @Test
    fun `a spent deadline issues no read`() {
        val deadline = Deadline.after(Duration.ofSeconds(DEADLINE_SECONDS), clock)
        clock.advance(Duration.ofSeconds(DEADLINE_SECONDS))

        shouldThrow<DeadlineExceeded> { source().releases(FamilyKey.TEMPLATE, NAME, deadline) }

        bounds shouldBe emptyList()
        verify(exactly = 0) { templates.findReleasedVersions(any(), any(), any()) }
    }

    @Test
    fun `a result read past the deadline is refused, never returned`() {
        val deadline = Deadline.after(Duration.ofSeconds(DEADLINE_SECONDS), clock)
        every { templates.findReleasedVersions(workspace, NAME, any()) } answers {
            clock.advance(Duration.ofSeconds(DEADLINE_SECONDS))
            listOf(StoredReleaseVersion(1, HASH, NAME))
        }

        shouldThrow<DeadlineExceeded> { source().releases(FamilyKey.TEMPLATE, NAME, deadline) }
    }

    // ---- r2.6: the API arm of exists, releases and the projection, by the class's existing cases ----------

    @Test
    fun `an API's releases inside the deadline - bounded by the time left, its own transaction, the route key's method and path`() {
        every { endpoints.findReleasedNumbers(workspace, EndpointMethod.POST, API_PATH, any()) } returns
            listOf(StoredReleaseVersion(1, HASH, API_KEY), StoredReleaseVersion(2, HASH, API_KEY))
        val deadline = Deadline.after(Duration.ofSeconds(DEADLINE_SECONDS), clock)

        source().releases(FamilyKey.API_ENDPOINT, API_KEY, deadline).map { it.version } shouldContainExactly listOf(1, 2)

        bounds shouldContainExactly listOf(Duration.ofSeconds(DEADLINE_SECONDS))
        transactions shouldBe 1
    }

    @Test
    fun `an API's exists - the statement limit bounds it when smaller, and a spelling that is not canonical reads nothing`() {
        every { endpoints.findEntity(workspace, EndpointMethod.POST, API_PATH) } returns
            PublishedEndpointVersionRepository.EntityPointer(UUID.randomUUID(), null)
        val deadline = Deadline.after(Duration.ofSeconds(LONG_DEADLINE_SECONDS), clock)

        source().exists(FamilyKey.API_ENDPOINT, API_KEY, deadline) shouldBe true
        bounds shouldContainExactly listOf(Duration.ofSeconds(STATEMENT_LIMIT_SECONDS))

        source().exists(FamilyKey.API_ENDPOINT, "POST /acme/v1/orders/", deadline) shouldBe false
        source().exists(FamilyKey.API_ENDPOINT, "PATCH $API_PATH", deadline) shouldBe false
        verify(exactly = 1) { endpoints.findEntity(any(), any(), any()) }
    }

    @Test
    fun `an API read cancelled at the statement limit while the press has time left is the API family's metadata_unavailable`() {
        cancel = true

        val refused =
            shouldThrow<DatapipelinesException> {
                source().releases(FamilyKey.API_ENDPOINT, API_KEY, Deadline.after(Duration.ofSeconds(LONG_DEADLINE_SECONDS), clock))
            }

        refused.code shouldBe "endpoint.release.metadata_unavailable"
    }

    @Test
    fun `a spent deadline issues no API read - not exists, not releases, not the projection's sixth read`() {
        val deadline = Deadline.after(Duration.ofSeconds(DEADLINE_SECONDS), clock)
        clock.advance(Duration.ofSeconds(DEADLINE_SECONDS))
        val reads = sourceReads()

        shouldThrow<DeadlineExceeded> { source().exists(FamilyKey.API_ENDPOINT, API_KEY, deadline) }
        shouldThrow<DeadlineExceeded> { source().releases(FamilyKey.API_ENDPOINT, API_KEY, deadline) }
        shouldThrow<DeadlineExceeded> { reads.projection(workspace, deadline) }

        bounds shouldBe emptyList()
        verify(exactly = 0) { endpoints.findEntity(any(), any(), any()) }
        verify(exactly = 0) { endpoints.findReleasedNumbers(any(), any(), any(), any()) }
        verify(exactly = 0) { endpoints.findStoredReleases(any(), any()) }
    }

    @Test
    fun `an API result read past the deadline is refused, never returned - releases, and the projection's sixth read`() {
        every { endpoints.findReleasedNumbers(workspace, EndpointMethod.POST, API_PATH, any()) } answers {
            clock.advance(Duration.ofSeconds(DEADLINE_SECONDS))
            listOf(StoredReleaseVersion(1, HASH, API_KEY))
        }
        shouldThrow<DeadlineExceeded> {
            source().releases(FamilyKey.API_ENDPOINT, API_KEY, Deadline.after(Duration.ofSeconds(DEADLINE_SECONDS), clock))
        }.family shouldBe FamilyKey.API_ENDPOINT

        every { templates.findStoredReleases(workspace, any()) } returns emptyList()
        every { pipelines.findStoredReleases(workspace, any()) } returns emptyList()
        every { parameterSets.findStoredReleases(workspace, any()) } returns emptyList()
        every { visualizations.findStoredReleases(workspace, any()) } returns emptyList()
        every { dashboards.findStoredReleases(workspace, any()) } returns emptyList()
        every { endpoints.findStoredReleases(workspace, any()) } answers {
            clock.advance(Duration.ofSeconds(DEADLINE_SECONDS))
            emptyList()
        }
        val ended =
            shouldThrow<DeadlineExceeded> {
                sourceReads().projection(workspace, Deadline.after(Duration.ofSeconds(DEADLINE_SECONDS), clock))
            }
        ended.family shouldBe FamilyKey.API_ENDPOINT
        withClue("the five grouped reads ran first, each bounded; the sixth is the API's") { bounds.size shouldBe 1 + 6 }
    }

    @Test
    fun `an API's exists read past the deadline is refused, never returned`() {
        every { endpoints.findEntity(workspace, EndpointMethod.POST, API_PATH) } answers {
            clock.advance(Duration.ofSeconds(DEADLINE_SECONDS))
            PublishedEndpointVersionRepository.EntityPointer(UUID.randomUUID(), null)
        }

        val ended =
            shouldThrow<DeadlineExceeded> {
                source().exists(FamilyKey.API_ENDPOINT, API_KEY, Deadline.after(Duration.ofSeconds(DEADLINE_SECONDS), clock))
            }

        ended.family shouldBe FamilyKey.API_ENDPOINT
        withClue("the read ran, bounded by the time left: the refusal is of its result") {
            bounds shouldContainExactly listOf(Duration.ofSeconds(DEADLINE_SECONDS))
        }
    }

    private class MutableClock(
        private var now: Instant,
    ) : Clock() {
        fun advance(by: Duration) {
            now = now.plus(by)
        }

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = now
    }

    private companion object {
        const val NAME = "acme/read.sql"
        const val HASH = "a"
        const val DEADLINE_SECONDS = 2L
        const val LONG_DEADLINE_SECONDS = 60L
        const val STATEMENT_LIMIT_SECONDS = 20L
        const val API_PATH = "/acme/v1/orders"
        const val API_KEY = "POST $API_PATH"
    }
}

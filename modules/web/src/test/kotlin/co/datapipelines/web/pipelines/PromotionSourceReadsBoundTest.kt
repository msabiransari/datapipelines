package co.datapipelines.web.pipelines

import co.datapipelines.application.dependencies.ReleasePlanningWalk
import co.datapipelines.application.dependencies.StatementCancelled
import co.datapipelines.application.dependencies.StatementCeiling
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

    private fun source() =
        PromotionSourceReads(
            PromotionStoredReleases(mockk<PipelineRepository>(), templates, mockk<ParameterSetRepository>(), mockk(), mockk()),
            mockk<ReleasePlanningWalk>(),
            mockk<PipelineRepository>(),
            templates,
            mockk<ParameterSetRepository>(),
            mockk<VisualizationRepository>(),
            mockk<DashboardRepository>(),
            ceiling = ceiling,
            transactions = counting,
            statementLimit = Duration.ofSeconds(STATEMENT_LIMIT_SECONDS),
        ).forPress(workspace, UUID.randomUUID())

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
    }
}

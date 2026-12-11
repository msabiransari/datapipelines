package co.datapipelines.application.dependencies

import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.dependencies.ReleasePlanningSnapshotWorkTest.MutableClock
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.GraphLimits
import co.datapipelines.parameters.ParameterSetRepository
import co.datapipelines.parameters.ParametersKey
import co.datapipelines.pipeline.Node
import co.datapipelines.pipeline.NodeOutput
import co.datapipelines.pipeline.NodeType
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.pipeline.release.ReleaseNodeIdentity
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.spyk
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import java.time.Duration
import java.time.Instant

/**
 * #523 r14 (D60, third bullet) — the provider passes that cannot hold more than one meter interval in any fixture the
 * validators and limits admit get no expiry control: their held-clock parity is kept here, at their largest admitted size,
 * over PostgreSQL with the production providers inside the production snapshot walk.
 *
 * - [Shape.PARAMETER_SET]: the parameter-set provider's four passes over one set's parameters (`dialectsOf`,
 *   `selectorDialects`, `templatePins`, `DatasourceEdges.ofParameterSet`). A set holds at most
 *   `datapipelines.parameters.max-parameters-per-set` parameters, whose maximum is 256 (`ParametersConfig.kt:23`), and a
 *   walk reaches at most one set: the only §6 row into a parameter set is a dashboard's single `parameter_set`, and nothing
 *   references a dashboard. The fixture is a set at that maximum.
 * - [Shape.ARTIFACT_BASE] and [Shape.DATASOURCE]: `ArtifactReleaseProvider.resolveMany`'s per-request loops (requests,
 *   keys, rows, answers) and the datasource provider's filter, names, groups, rows and answers. Each runs over ONE call's
 *   requests, at most `datapipelines.release.dependencies.max-resolve-batch-size` of them, whose maximum is 256
 *   (`GraphLimits.MAX_RESOLVE_BATCH_SIZE`). The fixtures need three calls, the last one partial.
 *
 * Held clock: every element visited, and the metered snapshot equals the unmetered walk's.
 */
class ShortPassParityPostgresTest {
    private val jdbc = NamedParameterJdbcTemplate(SharedPostgres.dataSource())
    private val seed = ReleaseArtifactSeed(jdbc, SharedPostgres.ownerJdbc)

    /** The fixture, the statement it marks, and that statement's rows per call. */
    enum class Shape(
        val marker: String,
        val rows: List<Int>,
    ) {
        PARAMETER_SET("parameter_set_versions", listOf(1)),
        ARTIFACT_BASE("visualization_versions", listOf(BATCH, BATCH, WIDE - 2 * BATCH)),
        DATASOURCE("d.is_deleted = FALSE AND d.name = ANY(", listOf(BATCH, BATCH, WIDE - 2 * BATCH)),
    }

    @BeforeEach
    fun reset() {
        seed.reset()
    }

    @ParameterizedTest
    @EnumSource(Shape::class)
    fun `the held clock - every element visited, and the metered snapshot is the unmetered walk's`(shape: Shape) {
        val root = store(shape)
        val clock = MutableClock(START)
        val taken = Tally(clock, moveAt = null, by = Duration.ZERO)
        val reads = ObservedReads(SharedPostgres.dataSource(), shape.marker, column = "-") {}
        val ceiling = PostgresStatementCeiling(reads.dataSource)
        val manager = DataSourceTransactionManager(reads.dataSource)
        val sets =
            spyk(ParameterSetRepository(ceiling.jdbc)).also { spy ->
                every { spy.findVersionsByName(any(), any(), any()) } answers {
                    callOriginal().map { version ->
                        taken.armed = false
                        version.copy(body = version.body.copy(parameters = CountingList(version.body.parameters, taken::take))).also {
                            taken.armed = true
                        }
                    }
                }
            }
        val registry = ProductionPlanning.registry(ceiling, sets = sets)

        val metered = ProductionPlanning.walk(registry, manager, clock, OWN).snapshot(root, seed.userId, Deadline.after(CALLER, clock))
        val rows = reads.statements.map { it.rows }
        val visited = taken.visited
        val unmetered = ProductionPlanning.unmetered(registry, manager, clock, root, seed.userId)

        println("event=promotion.r14.short.control shape=$shape rows=$rows parameters_taken=$visited nodes=${metered.nodes.size}")
        withClue("the largest admitted pass is at most one interval: ${shape.rows} rows per call") { rows shouldBe shape.rows }
        if (shape == Shape.PARAMETER_SET) {
            withClue("each of the four passes took every parameter") { visited shouldBe 4 * MAX_PARAMETERS }
        }
        ProductionPlanning.requireSame(metered, unmetered)
    }

    /** Stores [shape]'s fixture; answers the root's identity. */
    private fun store(shape: Shape): ReleaseNodeIdentity =
        when (shape) {
            Shape.PARAMETER_SET -> {
                seed.template(SELECTOR, 1)
                NonArtifactSeed(jdbc, SharedPostgres.ownerJdbc).apply {
                    adopt(seed.userId, seed.workspaceId)
                    datasource("warehouse")
                }
                seed.parameterSet(SET, 1, selectors = List(MAX_PARAMETERS) { SELECTOR to 1 })
                seed.identity(ReleaseFamily.PARAMETER_SET, SET, 1)
            }

            Shape.ARTIFACT_BASE -> {
                val charts = List(WIDE) { "acme/charts/c$it" to 1 }
                charts.forEach { (name, version) -> seed.visualization(name, version) }
                seed.dashboard(BOARD, 1, visualizations = charts)
                seed.identity(ReleaseFamily.DASHBOARD, BOARD, 1)
            }

            Shape.DATASOURCE -> {
                seed.template(SELECTOR, 1)
                val names = List(WIDE) { "ds$it" }
                NonArtifactSeed(jdbc, SharedPostgres.ownerJdbc).apply {
                    adopt(seed.userId, seed.workspaceId)
                    names.forEach { datasource(it) }
                }
                seed.pipelineNodes(
                    PIPELINE,
                    1,
                    PipelineVersionStatus.RELEASED,
                    names.mapIndexed { index, name ->
                        Node(
                            id = "n$index",
                            description = "",
                            type = NodeType.DQL,
                            source = name,
                            template = TemplateRef(SELECTOR, 1),
                            output = NodeOutput.Caller,
                            dependsOn = emptyList(),
                        )
                    },
                )
                seed.identity(ReleaseFamily.PIPELINE, PIPELINE, 1)
            }
        }

    private companion object {
        val MAX_PARAMETERS: Int = checkNotNull(ParametersKey.MAX_PARAMETERS_PER_SET.max).toInt()
        const val BATCH = GraphLimits.MAX_RESOLVE_BATCH_SIZE
        const val WIDE = 600
        const val SELECTOR = "acme/sql/selector"
        const val SET = "acme/sets/filters"
        const val BOARD = "acme/boards/wide"
        const val PIPELINE = "acme/feeds/wide"
        val START: Instant = Instant.parse("2026-12-03T00:00:00Z")
        val OWN: Duration = Duration.ofSeconds(30)
        val CALLER: Duration = Duration.ofSeconds(20)
    }
}

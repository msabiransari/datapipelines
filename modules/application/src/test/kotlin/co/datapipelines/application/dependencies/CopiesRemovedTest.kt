package co.datapipelines.application.dependencies

import co.datapipelines.application.dependencies.KeyPreparationWorkTest.CountingMeter
import co.datapipelines.application.dependencies.KeyPreparationWorkTest.MutableClock
import co.datapipelines.application.dependencies.KeyPreparationWorkTest.RecordingJdbc
import co.datapipelines.application.dependencies.datasource.DatasourceDependencyFamily
import co.datapipelines.application.dependencies.parameterset.ParameterSetReleaseProvider
import co.datapipelines.datasources.DatasourceRepository
import co.datapipelines.dependencies.Authority
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.DeadlineExceeded
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LookupScope
import co.datapipelines.dependencies.MetadataSnapshot
import co.datapipelines.dependencies.ObjectAddress
import co.datapipelines.dependencies.ObjectRequest
import co.datapipelines.dependencies.Purpose
import co.datapipelines.dependencies.ReadIsolation
import co.datapipelines.dependencies.ResolveContext
import co.datapipelines.dependencies.Selector
import co.datapipelines.dependencies.WorkMeter
import co.datapipelines.parameters.ParameterDefinition
import co.datapipelines.parameters.ParameterKind
import co.datapipelines.parameters.ParameterSetBody
import co.datapipelines.parameters.ParameterSetRecord
import co.datapipelines.parameters.ParameterSetRepository
import co.datapipelines.parameters.ParameterSetVersion
import co.datapipelines.parameters.ParameterSetVersionDetail
import co.datapipelines.parameters.SelectorSource
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.pipeline.release.ReadProgress
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.pipeline.release.ReleaseNodeIdentity
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.typesystem.LogicalType
import io.kotest.assertions.withClue
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * #523 r16 (D69) — three copies made after a counted pass are gone, and each removal keeps its result: the same names in
 * the same order reach the datasource statement, the same keys in the same order reach the dialect read, and
 * `selectorDialects` answers an equal map. The dialect path also takes the long-pass control through the parameter-set
 * provider's read: its keys are counted where the template read prepares them.
 */
class CopiesRemovedTest {
    @Test
    fun `the datasource names - the distinct names in first-seen order reach the statement, metered or not`() {
        val names = listOf("ds_b", "ds_a", "ds_b", "ds_c", "ds_a", "ds_d")
        for (meter in listOf(WorkMeter.NONE, CountingMeter(WorkMeter.reading(Deadline.none(), FamilyKey.DATASOURCE)))) {
            val jdbc = RecordingJdbc()
            val provider = DatasourceDependencyFamily.descriptor(DatasourceRepository(jdbc), StatementCeiling.NONE).provider
            val requests = names.map { ObjectRequest(ObjectAddress(FamilyKey.DATASOURCE, LookupScope(WORKSPACE), it), Selector.Entity) }

            provider.resolveMany(requests, context(), meter)

            withClue("$meter: one statement with the distinct names, first-seen order") {
                jdbc.statements shouldBe 1
                jdbc.bound shouldBe listOf("ds_b", "ds_a", "ds_c", "ds_d").map { listOf(it) }
            }
        }
    }

    @Test
    fun `the dialect read - the wanted template keys in first-seen order reach the statement, metered or not`() {
        val pins = listOf("test/t/b" to 2, "test/t/a" to 1, "test/t/b" to 2, "test/t/c" to 3, "test/t/a" to 1)
        for (meter in listOf(WorkMeter.NONE, CountingMeter(WorkMeter.reading(Deadline.none(), FamilyKey.PARAMETER_SET)))) {
            val templates = RecordingJdbc()
            val provider = ParameterSetReleaseProvider(sets(pins), TemplateRepository(templates), StatementCeiling.NONE)

            provider.resolveMany(listOf(SET_REQUEST), context(), meter)

            withClue("$meter: one template statement with the distinct pinned keys, first-seen order") {
                templates.statements shouldBe 1
                templates.bound shouldBe listOf(listOf("test/t/b", 2), listOf("test/t/a", 1), listOf("test/t/c", 3))
            }
        }
    }

    @Test
    fun `selectorDialects - an equal map, in parameter order, whatever the progress`() {
        val body =
            ParameterSetBody(
                displayName = "Set",
                parameters =
                    listOf(
                        parameter("p0", "ds", "test/t/a" to 1),
                        parameter("p1", null, "test/t/b" to 1),
                        parameter("p2", "ds", "test/t/missing" to 1),
                        parameter("p3", "ds", null),
                        parameter("p4", "ds", "test/t/b" to 1),
                        parameter("p5", null, null),
                    ),
            )
        val dialects = mapOf(("test/t/a" to 1) to "postgres", ("test/t/b" to 1) to "duckdb")
        // The r15 expression, kept here as the oracle: mapNotNull over the indexed parameters, then toMap.
        val before =
            body.parameters
                .withIndex()
                .mapNotNull { (index, parameter) ->
                    val source = parameter.source?.takeIf { it.datasource != null } ?: return@mapNotNull null
                    val template = source.template ?: return@mapNotNull null
                    dialects[template.id to template.version]?.let { index to it }
                }.toMap()
        var units = 0

        val after = ParameterSetReleaseProvider.selectorDialects(body, dialects) { units++ }

        after shouldBe before
        after shouldBe mapOf(0 to "postgres", 4 to "duckdb")
        after.keys.toList() shouldBe listOf(0, 4)
        ParameterSetReleaseProvider.selectorDialects(body, dialects, ReadProgress.NONE) shouldBe before
        withClue("one unit per parameter") { units shouldBe body.parameters.size }
    }

    @Test
    fun `the dialect read's long pass - the clock moved inside its key preparation stops it, keys left, no template statement`() {
        val pins = List(WANTED) { "test/t/t_%04d".format(it) to 1 }
        val templates = RecordingJdbc()
        val provider = ParameterSetReleaseProvider(sets(pins), TemplateRepository(templates), StatementCeiling.NONE)
        val clock = MutableClock(Instant.parse("2026-12-03T00:00:00Z"))
        val reading = WorkMeter.reading(Deadline.after(Duration.ofHours(1), clock), FamilyKey.PARAMETER_SET)
        // Before the key preparation: the request, its key and one unit per parameter of the dialect pass.
        val before = 2 + WANTED
        val trigger = before + MOVE_AT
        var units = 0
        val moving =
            object : WorkMeter {
                override fun unit() {
                    if (++units == trigger) clock.advance(Duration.ofHours(2))
                    reading.unit()
                }

                override fun check() = reading.check()
            }

        val failure = runCatching { provider.resolveMany(listOf(SET_REQUEST), context(), moving) }.exceptionOrNull()

        val prepared = units - before
        println("event=promotion.r16.keys.dialect wanted=$WANTED move_at=$MOVE_AT prepared=$prepared statements=${templates.statements}")
        withClue("the key preparation left keys unprepared: $prepared of $WANTED") { prepared shouldBeLessThan WANTED }
        withClue("it stopped within one interval of the move") {
            prepared - MOVE_AT shouldBeLessThanOrEqual WorkMeter.INTERVAL
            WANTED shouldBeGreaterThan MOVE_AT + WorkMeter.INTERVAL
        }
        withClue("zero template statements") { templates.statements shouldBe 0 }
        failure.shouldBeInstanceOf<DeadlineExceeded>()
    }

    /** A parameter-set reader answering the one set whose parameters pin [pins], each with a datasource. */
    private fun sets(pins: List<Pair<String, Int>>): ParameterSetRepository {
        val body =
            ParameterSetBody(
                displayName = "Set",
                parameters = pins.mapIndexed { index, pin -> parameter("p_%04d".format(index), "ds", pin) },
            )
        val now = Instant.parse("2026-12-03T00:00:00Z")
        val version =
            ParameterSetVersion(
                ParameterSetRecord(SET_ID, WORKSPACE, SET_NAME, "Set", "", 1, now, now, ACTOR),
                ParameterSetVersionDetail(SET_ID, 1, PipelineVersionStatus.RELEASED, "hash", now, ACTOR),
                body,
            )
        val sets = mockk<ParameterSetRepository>()
        every { sets.findVersionsByName(WORKSPACE, any(), any()) } returns listOf(version)
        return sets
    }

    private fun parameter(
        name: String,
        datasource: String?,
        template: Pair<String, Int>?,
    ) = ParameterDefinition(
        name = name,
        label = name,
        type = LogicalType.STRING,
        kind = ParameterKind.SELECT,
        source = SelectorSource(template = template?.let { TemplateRef(it.first, it.second) }, datasource = datasource),
    )

    private fun context() =
        ResolveContext(
            WORKSPACE,
            MetadataSnapshot.SINGLE_REPEATABLE_READ,
            Purpose.RELEASE_PLANNING,
            Authority.Member(ACTOR),
            Deadline.none(),
            ReadIsolation.NONE,
        )

    private companion object {
        const val WANTED = 1000
        const val MOVE_AT = 300
        const val SET_NAME = "test/sets/set"
        val WORKSPACE: UUID = UUID.fromString("00000000-0000-4000-8000-0000000016c1")
        val ACTOR: UUID = UUID.fromString("00000000-0000-4000-8000-0000000016c2")
        val SET_ID: UUID = UUID.fromString("00000000-0000-4000-8000-0000000016c3")
        val SET_REQUEST = ReleaseDependencyFamilies.request(ReleaseNodeIdentity(WORKSPACE, ReleaseFamily.PARAMETER_SET, SET_NAME, 1))
    }
}

package co.datapipelines.pages

import co.datapipelines.pages.PagesFixtures.DIRECTORY
import co.datapipelines.pages.PagesFixtures.DIRECTORY_FACTS
import co.datapipelines.pages.PagesFixtures.bytes
import co.datapipelines.pages.PagesFixtures.context
import co.datapipelines.pages.consumer.PagesApiConsumer
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/**
 * The Directory behavior of #1347 Gates through the compiled public consumer: the same eligible pageable design
 * compiled three times with only the describe answer changing, then the two behavior-record examples round-tripped
 * through the one compiler, and the release-pin rule.
 */
class PagesDesignCompilerTest {
    private val compiler = Pages.compiler()

    @Test
    fun `with evidence for both paging inputs the Directory compiles to a typed design and ordered plan`() {
        val reader = PagesFixtures.Reader()
        val result = PagesApiConsumer.compile(compiler, bytes(DIRECTORY), context(reader = reader))

        result.status shouldBe 200
        result.issues.shouldBeEmpty()
        result.pins shouldContainExactly listOf("shape:StaffSummary@1", "pipeline:people/staff-directory@3")
        val plan = result.plan.shouldNotBeNull()
        plan.components.map { it.instanceId to it.bindingId } shouldContainExactly listOf("staff" to "people")
        plan.bindings.single().pageSize shouldBe 20
        plan.bindings
            .single()
            .fields
            .map { it.id } shouldContainExactly listOf("name", "title")
        reader.describes.get() shouldBe 1
        reader.executions.get() shouldBe 0
    }

    @Test
    fun `evidence missing for one paging input is that input's issue, a 400 page invalid_design`() {
        val reader = PagesFixtures.Reader(DIRECTORY_FACTS.copy(evidence = setOf("job", "fetch_rows")))
        val result = PagesApiConsumer.compile(compiler, bytes(DIRECTORY), context(reader = reader))

        result.status shouldBe 400
        result.code shouldBe PagesErrorCodes.PAGE_INVALID_DESIGN
        result.issues shouldContainExactly listOf("/bindings/people/paging/offset_input" to PagesErrorCodes.PAGE_INVALID_DESIGN)
        result.plan.shouldBeNull()
        reader.executions.get() shouldBe 0
    }

    @Test
    fun `a provider outage is the typed unavailable result with no design, plan, pins, requirements or issues`() {
        val reader = PagesFixtures.Reader(DescribeOutcome.ProviderUnavailable)
        val result = PagesApiConsumer.compile(compiler, bytes(DIRECTORY), context(reader = reader))

        result.status shouldBe 503
        result.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        result.issues.shouldBeEmpty()
        result.pins.shouldBeEmpty()
        result.requirements.shouldBeEmpty()
        result.plan.shouldBeNull()
        result.digest.shouldBeNull()
        reader.executions.get() shouldBe 0
    }

    @Test
    fun `both behavior-record examples round-trip through the one compiler to the same canonical digest`() {
        val shape = compiler.compile(bytes(PagesFixtures.FAQ_ENTRY), context(kind = DesignKind.SHAPE))
        val page = compiler.compile(bytes(DIRECTORY), context())

        for (result in listOf(shape, page)) {
            val compiled = (result as CompileResult.Compiled).design
            val kind = compiled.kind
            val again = compiler.compile(compiled.canonical, context(kind = kind, origin = BodyOrigin.STORED))
            (again as CompileResult.Compiled).design.digest shouldBe compiled.digest
        }
        (shape as CompileResult.Compiled).design.shapeSummary?.publicProjection shouldBe listOf("question", "answer")
    }

    @Test
    fun `a whole-valued decimal reads as an integer and a fraction does not`() {
        compiler.compile(bytes(DIRECTORY.replace("\"size\":20", "\"size\":2E+1")), context()).status shouldBe 200
        val fraction = PagesApiConsumer.compile(compiler, bytes(DIRECTORY.replace("\"size\":20", "\"size\":20.5")), context())
        fraction.status shouldBe 400
        fraction.issues.map { it.first }.contains("/bindings/people/paging/size") shouldBe true
    }

    @Test
    fun `the same canonical body compiles in validate, save, receive and release`() {
        for (operation in DesignOperation.entries) {
            val result = compiler.compile(bytes(DIRECTORY), context(operation = operation))
            result.status shouldBe 200
        }
    }

    @Test
    fun `a release with a draft shape pin or a draft pipeline pin is a 409 page conflict with zero executions`() {
        val draftShape =
            PagesFixtures.Resolver(shapes = mapOf("StaffSummary@1" to (PagesFixtures.STAFF_SUMMARY to false)))
        val draftPipeline = PagesFixtures.Resolver(pipelines = mapOf("people/staff-directory@3" to false))

        for ((resolver, path) in listOf(draftShape to "/bindings/people/shape", draftPipeline to "/bindings/people/pipeline")) {
            val reader = PagesFixtures.Reader()
            val releaseContext = context(DesignOperation.RELEASE, resolver = resolver, reader = reader)
            val release = PagesApiConsumer.compile(compiler, bytes(DIRECTORY), releaseContext)
            release.status shouldBe 409
            release.code shouldBe PagesErrorCodes.PAGE_CONFLICT
            release.issues shouldContainExactly listOf(path to PagesErrorCodes.PAGE_CONFLICT)
            reader.executions.get() shouldBe 0
            // A private development draft may still refer to a same-workspace draft.
            compiler.compile(bytes(DIRECTORY), context(DesignOperation.SAVE, resolver = resolver)).status shouldBe 200
        }
    }

    @Test
    fun `the public pins carry the declared identity and version`() {
        val compiled = compiler.compile(bytes(DIRECTORY), context()) as CompileResult.Compiled
        compiled.pins.map { Triple(it.family, it.name, it.version) } shouldContainExactly
            listOf(Triple("shape", "StaffSummary", 1), Triple("pipeline", "people/staff-directory", 3))
    }
}

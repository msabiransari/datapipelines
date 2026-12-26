package co.datapipelines.pages

import co.datapipelines.pages.PagesFixtures.bytes
import co.datapipelines.pages.PagesFixtures.context
import co.datapipelines.pages.consumer.PagesApiConsumer
import co.datapipelines.pages.internal.BodyDecoder
import co.datapipelines.pages.internal.PagesDesignCompiler
import co.datapipelines.pages.internal.StructuredDecoder
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.util.concurrent.atomic.AtomicInteger

/**
 * Saved limits (B 102–104, 176, 184, 215, 514): the same valid saved bytes revalidated twice per row, at exact fit
 * and with only the named ceiling lowered by one. Every fact is counted here independently of the compiler.
 */
class PagesSavedLimitsTest {
    private val decodes = AtomicInteger()
    private val counting = BodyDecoder { body, max -> decodes.incrementAndGet().let { StructuredDecoder.decode(body, max) } }
    private val compiler = PagesDesignCompiler(counting)

    /** A Directory with multibyte rows, three components and an unpaged second binding of three rows. */
    private val saved: String =
        PagesFixtures.DIRECTORY
            .replace(
                "\"rows\":{\"people\":[{\"name\":\"موظف تجريبي\",\"title\":\"مهندس\"}]}",
                "\"rows\":{\"people\":[{\"name\":\"موظف تجريبي\",\"title\":\"مهندس\"}]," +
                    "\"others\":[{\"name\":\"أ\",\"title\":\"ب\"},{\"name\":\"ج\",\"title\":\"د\"},{\"name\":\"هـ\",\"title\":\"و\"}]}",
            ).replace(
                "\"bindings\":{",
                "\"bindings\":{\"others\":{\"pipeline\":\"people/staff-directory@3\",\"shape\":\"StaffSummary@1/public\"," +
                    "\"cardinality\":\"many\",\"required\":false,\"inputs\":{}," +
                    "\"fields\":{\"name\":\"display_name\",\"title\":\"job_title\"}},",
            ).replace(
                "\"slots\":{\"main\":[",
                "\"slots\":{\"main\":[{\"id\":\"intro\",\"component\":\"heading@1\",\"props\":{\"text\":\"دليل\"}}," +
                    "{\"id\":\"more\",\"component\":\"list@1\",\"binding\":\"others\",\"props\":{\"text_field\":\"name\"}},",
            )

    private val savedBytes = bytes(saved)

    /** The independently counted saved facts, one per limit. */
    private fun fact(setting: LimitSetting): Long =
        when (setting) {
            LimitSetting.MAX_COMPONENTS -> 3

            LimitSetting.MAX_BINDINGS -> 2

            LimitSetting.MAX_ROWS -> 20

            // the declared page size; unpaged "others" holds 3, below both
            LimitSetting.MAX_DESIGN_BYTES -> savedBytes.size.toLong()

            LimitSetting.MAX_PROJECTED_BYTES -> projectedBytes()
        }

    private fun projectedBytes(): Long =
        listOf(
            """{"name":"موظف تجريبي","title":"مهندس"}""",
            """{"name":"أ","title":"ب"}""",
            """{"name":"ج","title":"د"}""",
            """{"name":"هـ","title":"و"}""",
        ).sumOf { it.toByteArray(Charsets.UTF_8).size.toLong() }

    private fun limits(
        setting: LimitSetting,
        value: Long,
    ): DesignLimits =
        when (setting) {
            LimitSetting.MAX_COMPONENTS -> DesignLimits(maxComponents = value)
            LimitSetting.MAX_BINDINGS -> DesignLimits(maxBindings = value)
            LimitSetting.MAX_ROWS -> DesignLimits(maxRows = value)
            LimitSetting.MAX_DESIGN_BYTES -> DesignLimits(maxDesignBytes = value)
            LimitSetting.MAX_PROJECTED_BYTES -> DesignLimits(maxProjectedBytes = value)
        }

    @ParameterizedTest
    @EnumSource(LimitSetting::class)
    fun `a saved design fits at its exact fact and is refused with the setting one below`(setting: LimitSetting) {
        val reader = PagesFixtures.Reader()
        val exact = fact(setting)
        val fit = PagesApiConsumer.compile(compiler, savedBytes, stored(limits(setting, exact), reader))
        fit.status shouldBe 200

        decodes.set(0)
        val lowered = PagesApiConsumer.compile(compiler, savedBytes, stored(limits(setting, exact - 1), reader))
        lowered.status shouldBe 413
        lowered.code shouldBe PagesErrorCodes.PAGE_LIMIT_EXCEEDED
        lowered.limit shouldBe setting.key
        lowered.plan shouldBe null
        reader.executions.get() shouldBe 0
        if (setting == LimitSetting.MAX_DESIGN_BYTES) decodes.get() shouldBe 0
    }

    @Test
    fun `the projected-row limit refuses before any value is formatted`() {
        val presentation = PagesPresentations.productionDefault(null)
        val limit = projectedBytes() - 1
        compiler.compile(savedBytes, stored(DesignLimits(maxProjectedBytes = limit), presentation = presentation)).status shouldBe 413
        presentation.core.formatCalls.get() shouldBe 0
        compiler.compile(savedBytes, stored(DesignLimits(), presentation = presentation)).status shouldBe 200
        (presentation.core.formatCalls.get() > 0) shouldBe true
    }

    @Test
    fun `an unpaged many binding's stored row count has its own replayable max-rows pair`() {
        val paging = ",\"paging\":{\"size\":20,\"offset_input\":\"start_row\",\"limit_input\":\"fetch_rows\",\"order\":[\"staff_id\"]}"
        val unpaged = saved.replace(Regex(",\\s*\"paging\""), ",\"paging\"").replace(paging, "")
        unpaged.contains("\"paging\"") shouldBe false
        val body = bytes(unpaged)
        // "others" (unpaged, 3 stored rows) is now the largest row fact.
        compiler.compile(body, stored(DesignLimits(maxRows = 3))).status shouldBe 200
        val refused = compiler.compile(body, stored(DesignLimits(maxRows = 2)))
        (refused as CompileResult.LimitRefused).setting shouldBe LimitSetting.MAX_ROWS
    }

    @Test
    fun `thirty-two parameters fit, a thirty-third is invalid when submitted and incompatible when stored`() {
        fun page(count: Int): ByteArray {
            val ids = (1..count).map { "q$it" }
            val parameters =
                ids.joinToString(",") { "\"$it\":{\"from\":\"query\",\"type\":\"STRING\",\"label\":\"$it\",\"nullable\":true}" }
            val inputs = ids.joinToString(",") { "\"i_$it\":{\"parameter\":\"$it\"}" }
            val values = ids.joinToString(",") { "\"$it\":null" }
            val text =
                PagesFixtures.DIRECTORY
                    .replace(Regex("\"parameters\":\\{.*?\\}\\},\n"), "\"parameters\":{$parameters},\n")
                    .replace("\"inputs\":{\"job\":{\"parameter\":\"title_filter\"}}", "\"inputs\":{$inputs}")
                    .replace("\"inputs\":{\"title_filter\":\"مهندس\"}", "\"inputs\":{$values}")
            return bytes(text)
        }
        val facts = { count: Int ->
            PagesFixtures.DIRECTORY_FACTS.copy(
                parameters =
                    PagesFixtures.DIRECTORY_FACTS.parameters + (1..count).map { PipelineParameter("i_q$it", PagesType.STRING, true) },
            )
        }
        compiler.compile(page(32), context(reader = PagesFixtures.Reader(facts(32)))).status shouldBe 200
        val submitted = compiler.compile(page(33), context(reader = PagesFixtures.Reader(facts(33))))
        submitted.status shouldBe 400
        submitted.code shouldBe PagesErrorCodes.PAGE_INVALID_DESIGN
        val storedRead = compiler.compile(page(33), context(origin = BodyOrigin.STORED, reader = PagesFixtures.Reader(facts(33))))
        storedRead.status shouldBe 409
        storedRead.code shouldBe PagesErrorCodes.PAGE_INCOMPATIBLE
    }

    @Test
    fun `an excessive submitted collection or page size stays a 400`() {
        val submitted = compiler.compile(savedBytes, context(limits = DesignLimits(maxComponents = 2)))
        submitted.status shouldBe 400
        compiler.compile(savedBytes, context(limits = DesignLimits(maxRows = 19))).status shouldBe 400
    }

    private fun stored(
        limits: DesignLimits,
        reader: PagesFixtures.Reader = PagesFixtures.Reader(),
        presentation: PagesPresentation = PagesPresentations.productionDefault(null),
    ) = context(DesignOperation.SAVE, BodyOrigin.STORED, limits = limits, reader = reader, presentation = presentation)
}

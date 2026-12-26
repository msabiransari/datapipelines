package co.datapipelines.pages

import co.datapipelines.pages.PagesFixtures.DETAIL
import co.datapipelines.pages.PagesFixtures.Resolver
import co.datapipelines.pages.PagesFixtures.bytes
import co.datapipelines.pages.PagesFixtures.context
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

internal fun assertDesignIssue(
    body: String,
    path: String,
    kind: DesignKind = DesignKind.SHAPE,
) {
    val code = if (kind == DesignKind.SHAPE) PagesErrorCodes.SHAPE_INVALID_DESIGN else PagesErrorCodes.PAGE_INVALID_DESIGN
    for (operation in DesignOperation.entries) {
        for (origin in BodyOrigin.entries) {
            val result = Pages.compiler().compile(bytes(body), context(operation, origin, kind))
            val issues =
                when (origin) {
                    BodyOrigin.SUBMITTED -> (result as CompileResult.Invalid).issues
                    BodyOrigin.STORED -> (result as CompileResult.Incompatible).issues
                }
            issues.map { it.path to it.code } shouldBe listOf(path to code)
        }
    }
}

internal fun pinnedSummary(change: String): CompileResult {
    val shape =
        """
        {"name":"StaffSummary","fields":[
          {"id":"name","label":"Name","type":"STRING","nullable":false},
          {"id":"title","label":"Title","type":"STRING","nullable":false},
          {"id":"pay","label":"Pay","type":"DECIMAL","nullable":true,"precision":10,"scale":0,"display_scale":0},
          {"id":"grade","label":"Grade","type":"STRING","nullable":true,"choices":["a","b"]}],
         "projections":{"public":["name","title"],"editor":["name","title","pay","grade"]}}
        """.trimIndent()
    val member = change.substringBefore(':')
    val replacement = if (change.isEmpty()) shape else shape.replace(Regex("""$member:(?:\d+|\[.*?])"""), change)
    val resolver = Resolver(shapes = mapOf("StaffSummary@1" to (replacement to true)))
    return Pages.compiler().compile(bytes(DETAIL), context(resolver = resolver))
}

internal fun checkPins(change: String) {
    val issues = (pinnedSummary(change) as CompileResult.Invalid).issues
    issues.filter { it.code == PagesErrorCodes.PAGE_INVALID_DESIGN && it.path.startsWith("/bindings/") }.map { it.path }.toSet() shouldBe
        setOf("/bindings/profile/records", "/bindings/people/shape")
}

internal fun fieldBody(properties: String) =
    """{"name":"FaqEntry","fields":[{"id":"amount","label":"Amount",$properties}],""" +
        """"projections":{"public":["amount"],"editor":["amount"]}}"""

internal fun compileShape(body: String): CompiledDesign {
    val ctx = context(kind = DesignKind.SHAPE)
    val design = (Pages.compiler().compile(bytes(body), ctx) as CompileResult.Compiled).design
    val stored = (Pages.compiler().compile(design.canonical, ctx.copy(origin = BodyOrigin.STORED)) as CompileResult.Compiled).design
    stored.digest shouldBe design.digest
    stored.shapeSummary shouldBe design.shapeSummary
    return design
}

class PagesFieldLimitsTest {
    private fun decimal(
        precision: String,
        scale: String,
        display: String = "0",
    ) = fieldBody(""""type":"DECIMAL","nullable":false,"precision":$precision,"scale":$scale,"display_scale":$display""")

    @Test
    fun `scale is bounded by the supplied precision`() {
        assertDesignIssue(decimal("10", "11"), "/fields/0/scale")
        assertDesignIssue(decimal("10", "-1"), "/fields/0/scale")
        assertDesignIssue(decimal("0", "0"), "/fields/0/precision")
    }

    private val overflow = listOf("-4294967295", "4294967297", "2147483648", "-2147483649", "4294967296", "4.294967297E+9")

    @Test
    fun `precision is checked before conversion`() {
        overflow.forEach { withClue(it) { assertDesignIssue(decimal(it, "0"), "/fields/0/precision") } }
    }

    @Test
    fun `scale is checked before conversion`() {
        overflow.forEach { withClue(it) { assertDesignIssue(decimal("10", it), "/fields/0/scale") } }
    }

    @Test
    fun `display scale is checked before conversion including local money`() {
        for (number in overflow) {
            withClue(number) {
                assertDesignIssue(decimal("10", "2", number), "/fields/0/display_scale")
                val money = """"type":"BIGDECIMAL","nullable":true,"display":{"money":"local"},"display_scale":$number"""
                assertDesignIssue(fieldBody(money), "/fields/0/display_scale")
            }
        }
    }

    @Test
    fun `negative display scale is rejected at the number itself`() {
        assertDesignIssue(decimal("10", "2", "-1"), "/fields/0/display_scale")
    }

    @Test
    fun `both pin kinds reject an out of range member on a hidden field`() {
        val changes =
            listOf(""""display_scale":-1""", """"precision":4294967297""", """"scale":4294967296""", """"display_scale":4294967296""")
        for (change in changes) {
            withClue(change) { checkPins(change) }
        }
    }

    @Test
    fun `both references resolve when the shape is valid`() {
        pinnedSummary("").status shouldBe 200
    }

    @Test
    fun `representable members round trip exactly`() {
        for ((precision, scale) in listOf(1 to 0, 18 to 2, 10 to 2, Int.MAX_VALUE to 0)) {
            val field =
                compileShape(
                    decimal(precision.toString(), scale.toString()),
                ).let { requireNotNull(it.shapeSummary) }.fields.single()
            field.precision shouldBe precision
            field.scale shouldBe scale
            field.displayScale shouldBe 0
        }
        val money = """"type":"BIGDECIMAL","nullable":true,"display":{"money":"local"},"display_scale":0"""
        compileShape(fieldBody(money))
            .let { requireNotNull(it.shapeSummary) }
            .fields
            .single()
            .displayScale shouldBe 0
        compileShape(PagesFixtures.FAQ_ENTRY)
            .let { requireNotNull(it.shapeSummary) }
            .fields
            .first()
            .maxLength shouldBe 200
        assertDesignIssue(PagesFixtures.FAQ_ENTRY.replace("200", "4294967297"), "/fields/0/max_length")
    }
}

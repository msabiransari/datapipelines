package co.datapipelines.pages

import co.datapipelines.pages.PagesFixtures.DIRECTORY
import co.datapipelines.pages.PagesFixtures.bytes
import co.datapipelines.pages.PagesFixtures.context
import io.kotest.matchers.shouldBe
import org.jsoup.Jsoup
import org.junit.jupiter.api.Test

class PagesChoicesTest {
    private fun choices(nullable: Boolean) =
        DIRECTORY.replace(
            """"nullable":true,"choices":["مهندس","مدير"]""",
            """"nullable":$nullable,"default":"مهندس","choices":["مهندس","مدير",""]""",
        )

    private fun options(body: String): List<Pair<String, String>> {
        val plan = requireNotNull((Pages.compiler().compile(bytes(body), context()) as CompileResult.Compiled).plan)
        val request =
            RenderRequest(
                plan,
                mapOf("people" to BindingValues.Rows(emptyList(), hasNext = false)),
                RenderAssets(null, null, "/runtime.js"),
                PagesPresentations.productionDefault(null),
                PageNavigation("directory", 3, "/directory"),
            )
        val html = (Pages.renderer().render(request) as RenderResult.Html).text
        return Jsoup.parse(html).select("select[name=title_filter] option").map { it.attr("value") to it.text() }
    }

    @Test
    fun `an empty query choice cannot compete with null`() {
        val body = DIRECTORY.replace(""""مدير"]""", """"مدير",""]""")
        assertDesignIssue(body, "/parameters/title_filter/choices", DesignKind.PAGE)
    }

    @Test
    fun `a query default does not make a nullable choice unambiguous`() {
        assertDesignIssue(choices(true), "/parameters/title_filter/choices", DesignKind.PAGE)
    }

    @Test
    fun `non nullable query options include only declared values`() {
        options(choices(false)) shouldBe listOf("مهندس" to "مهندس", "مدير" to "مدير", "" to "")
    }

    @Test
    fun `null and unconstrained text keep their own empty values`() {
        val any = PagesText.english(PagesTextKey.INPUT_ANY)
        options(DIRECTORY) shouldBe listOf("" to any, "مهندس" to "مهندس", "مدير" to "مدير")
        Pages.compiler().compile(bytes(DIRECTORY.replace("موظف تجريبي", "")), context()).status shouldBe 200
    }

    private fun field(nullable: Boolean) = fieldBody(""""type":"STRING","nullable":$nullable,"choices":["","a"]""")

    @Test
    fun `empty is reserved for null on a nullable field`() {
        assertDesignIssue(field(true), "/fields/0/choices")
    }

    @Test
    fun `a required string keeps its empty choice across storage`() {
        compileShape(field(false))
            .let { requireNotNull(it.shapeSummary) }
            .fields
            .single()
            .choices shouldBe listOf("", "a")
    }

    @Test
    fun `nullable editor choices are checked through both pin kinds`() {
        checkPins(""""choices":["a","b",""]""")
    }
}

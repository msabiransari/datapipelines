package co.datapipelines.pages

import co.datapipelines.pages.PagesFixtures.staticPage
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.jsoup.Jsoup
import org.junit.jupiter.api.Test

class PagesDestinationsTest {
    private val scope = "/preview/about/hash"
    private val body =
        staticPage().replace(
            """</a></p>""",
            """</a> and <a href=\"https://example.org/x\" title=\"Elsewhere\">out</a></p>""",
        )

    private fun about(preview: Boolean): RenderRequest {
        val path = if (preview) scope else "/about"
        val base = if (preview) scope else "/_pages"
        val url = if (preview) runtime.previewPath(base) else runtime.path()
        return RenderRequest(
            requireNotNull(compiled(body).plan),
            emptyMap(),
            RenderAssets(null, null, url),
            englishSite,
            PageNavigation("about", 1, path, assetBase = base),
            if (preview) RenderVariant.PREVIEW else RenderVariant.CUSTOMER,
        )
    }

    @Test
    fun `customer gets navigation and both passive anchors`() {
        val result = parsed(about(false))
        result.select("nav a").attr("href") shouldBe "/"
        result.select(".dp-passive a").map { it.attr("href") } shouldBe listOf("/faq", "https://example.org/x")
    }

    @Test
    fun `preview leaves navigation and passive links readable and inert`() {
        val request = about(true)
        val doc = parsed(request)
        doc.select("a[href]").size shouldBe 0
        doc
            .select("div.dp-passive[hx-disable]")
            .single()
            .select("[href],[title]")
            .size shouldBe 0
        doc.within(scope)
        for ((id, labels) in mapOf("nav" to listOf("Home"), "block" to listOf("the FAQ", "out"))) {
            val fragment = parsed(request.copy(instance = id))
            fragment.select("[href],[title]").size shouldBe 0
            for (label in labels) {
                doc.text() shouldContain label
                fragment.text() shouldContain label
            }
        }
    }

    @Test
    fun `navigation has no preview destination`() {
        val request = about(true)
        for (id in listOf(null, "nav")) parsed(request.copy(instance = id)).select("#dp-c-nav a[href]").size shouldBe 0
    }

    @Test
    fun `passive anchors keep neither href nor title`() {
        val request = about(true)
        for (id in listOf(
            null,
            "block",
        )) {
            parsed(request.copy(instance = id)).select("#dp-c-block [href],#dp-c-block [title]").size shouldBe 0
        }
    }

    @Test
    fun `samples retain authored text alone`() {
        val result = Pages.sampleRenderer().render(compiled(body).design, englishSite, null, 1, RenderRequest.MAX_RESPONSE_BYTES)
        val doc = Jsoup.parse((result as SampleResult.Document).text)
        doc.select("[href]").size shouldBe 0
        for (label in listOf("Home", "the FAQ", "out", "Read", "Use {{ x }} and <b>literal</b>")) {
            doc.text() shouldContain label
        }
        doc.select("b,script,form,a[href],[hx-get],[hx-post]").size shouldBe 0
    }

    @Test
    fun `customer list has a link and preview has only the scoped pager`() {
        parsed(directory(staffList(), preview = false)).select("li a").attr("href") shouldBe "/directory/engineer-1"
        val preview = directory(staffList())
        for (instance in listOf(null, "staff")) {
            val doc = parsed(preview.copy(instance = instance))
            doc.select("li").text() shouldContain "Alex"
            doc.select("li a").size shouldBe 0
            doc.select("#dp-c-staff-prev[href][hx-get],#dp-c-staff-next[href][hx-get]").size shouldBe 2
            doc.within(SCOPE)
        }
        val bad = mapOf("name" to PagesValue.Text("Alex"), "title" to PagesValue.Text("../admin"))
        rendered(preview.copy(values = mapOf("people" to team.copy(rows = listOf(bad))))) shouldBe "rejected:/values/people/0/title"
    }
}

package co.datapipelines.components.packaged

import co.datapipelines.components.DocumentVariant
import co.datapipelines.components.LayoutTemplate
import co.datapipelines.components.PageDocumentRenderer
import co.datapipelines.components.RenderOutcome
import co.datapipelines.components.StatusView
import co.datapipelines.components.packaged.PackagedFixtures.ENGLISH
import co.datapipelines.components.packaged.PackagedFixtures.HOSTILE
import co.datapipelines.components.packaged.PackagedFixtures.view
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/**
 * Packaged markup from the BUILT JAR (#1347 Gates): renderer-owned isolation of every untrusted position, zero inline
 * style attributes anywhere, an inert saved sample, the live head and focus rules, fragment parity, and the exact
 * response bound with inline CSS and the PNG data URL included.
 */
class PackagedMarkupTest {
    companion object {
        const val LIMIT: Long = 1_048_576

        private val EXPECTED_TEXT = HOSTILE.trim().replace(Regex("\\s+"), " ")

        /** The index of every entry in the untrusted position inventory. */
        @JvmStatic
        fun positionIndexes(): List<Int> = (0 until POSITION_COUNT).toList()

        private const val POSITION_COUNT = 7
    }

    private val renderer = PageDocumentRenderer()

    private fun html(outcome: RenderOutcome): String = (outcome as RenderOutcome.Html).text

    private fun document(
        variant: DocumentVariant,
        untrusted: String = HOSTILE,
        layout: LayoutTemplate = LayoutTemplate.SINGLE_COLUMN,
    ): Document = Jsoup.parse(html(renderer.document(view(variant, layout, untrusted), ENGLISH, LIMIT)))

    /** The selectors of every position that prints untrusted inline text, each a template-owned bdi. */
    private val positions =
        listOf(
            "#dp-c-para > bdi",
            "#dp-c-rows tbody td:first-child > bdi",
            "#dp-c-nav li a > bdi",
            "#dp-c-head > bdi",
            "#dp-c-items li a > bdi",
            "#dp-c-rows caption > bdi",
            "#dp-c-rows th:first-child > bdi",
        )

    /** In previews and saved samples the two link positions print inert text instead of anchors. */
    private val samplePositions =
        positions.map {
            it.replace("#dp-c-nav li a > bdi", "#dp-c-nav li span > bdi").replace("#dp-c-items li a > bdi", "#dp-c-items li > bdi")
        }

    private fun selector(
        variant: DocumentVariant,
        position: Int,
    ): String = (if (variant != DocumentVariant.CUSTOMER) samplePositions else positions)[position]

    /** One case per position, so removing one wrapper turns exactly that position's case red. */
    @ParameterizedTest(name = "position {0}")
    @MethodSource("positionIndexes")
    fun `the untrusted position holds the exact input as text in one template-owned bdi`(position: Int) {
        positions.size shouldBe POSITION_COUNT
        for (variant in DocumentVariant.entries) {
            val found = document(variant).select(selector(variant, position))
            withClue("$variant ${selector(variant, position)}") {
                found.size shouldBe 1
                found.single().text() shouldBe EXPECTED_TEXT
                found.single().children().size shouldBe 0
            }
        }
    }

    /** Text and escaping at each position, read from the element that holds the wrapper and independent of it. */
    @ParameterizedTest(name = "position {0}")
    @MethodSource("positionIndexes")
    fun `the untrusted position prints the input as escaped text with no injected element`(position: Int) {
        for (variant in DocumentVariant.entries) {
            val holder = selector(variant, position).removeSuffix(" > bdi")
            val found = document(variant).select(holder)
            withClue("$variant $holder") {
                found.size shouldBe 1
                found.single().text() shouldBe EXPECTED_TEXT
                found.single().select("b, [onclick]").size shouldBe 0
            }
        }
    }

    @Test
    fun `template-looking authored text is printed literally`() {
        val parsed = document(DocumentVariant.CUSTOMER, untrusted = "\${doc.title} <#if x>")
        parsed.select("#dp-c-para > bdi").text() shouldBe "\${doc.title} <#if x>"
    }

    @Test
    fun `no render in the inventory carries a style attribute, passive descendants included`() {
        for (variant in DocumentVariant.entries) {
            for (layout in LayoutTemplate.entries) {
                document(variant, layout = layout).select("[style]").size shouldBe 0
            }
            val fragment = html(renderer.fragment(view(variant), "rows", ENGLISH, LIMIT))
            Jsoup.parseBodyFragment(fragment).select("[style]").size shouldBe 0
        }
        val statusView = StatusView("Refused", "Too large", "page.limit_exceeded", "max-response-bytes")
        val status = html(renderer.status(statusView, ":root{}", ENGLISH, LIMIT))
        Jsoup.parse(status).select("[style]").size shouldBe 0
    }

    @Test
    fun `the saved sample has no script, link, form, event, htmx attribute or remote load`() {
        val parsed = document(DocumentVariant.SAMPLE)
        parsed.select("script, form, [href], [src^=http], [src^=/], link[rel=stylesheet]").size shouldBe 0
        val attributes = parsed.getAllElements().flatMap { it.attributes().asList() }
        attributes.filter { it.key.startsWith("on") || it.key.startsWith("hx-") } shouldBe emptyList()
        parsed.select(".dp-passive *").all { it.attributes().size() == 0 } shouldBe true
        parsed.select(".dp-passive").text() shouldContain "the FAQ"
        parsed.select("img").attr("src").startsWith("data:image/png;base64,") shouldBe true
        parsed.select("meta[name=htmx-config]").size shouldBe 0
    }

    @Test
    fun `a full live page configures htmx before its runtime and puts no autofocus anywhere`() {
        val raw = html(renderer.document(view(DocumentVariant.CUSTOMER), ENGLISH, LIMIT))
        val config = raw.indexOf("<meta name=\"htmx-config\"")
        val script = raw.indexOf("<script src=")
        (config in 0 until script) shouldBe true
        val parsed = Jsoup.parse(raw)
        parsed.select("[autofocus]").size shouldBe 0
        parsed.select("#dp-c-rows-prev").attr("hx-get") shouldBe "/_pages/fragment/d/1/rows/fp"
        parsed.select("#dp-c-rows-next").hasAttr("hx-get") shouldBe false
        parsed.select("#dp-c-block[hx-disable]").size shouldBe 1
    }

    @Test
    fun `a fragment is the one component, with one autofocus target on its result heading`() {
        val full = document(DocumentVariant.CUSTOMER, untrusted = "Plain")
        val raw = html(renderer.fragment(view(DocumentVariant.CUSTOMER, untrusted = "Plain"), "rows", ENGLISH, LIMIT))
        raw.contains("<html") shouldBe false
        val body = Jsoup.parseBodyFragment(raw).body()
        body.children().size shouldBe 1
        val section: Element = body.child(0)
        section.id() shouldBe "dp-c-rows"
        val focus = section.select("[autofocus]")
        focus.size shouldBe 1
        focus.single().tagName() shouldBe "h2"
        focus.single().attr("tabindex") shouldBe "-1"
        section.select("#dp-c-rows-prev, #dp-c-rows-next").map { it.id() } shouldBe listOf("dp-c-rows-prev", "dp-c-rows-next")
        // Parity with the same component in the full render, apart from the swap focus.
        val inFull = full.select("#dp-c-rows").single()
        section.text() shouldBe inFull.text()
        section.select("[autofocus]").removeAttr("autofocus")
        section.outerHtml() shouldBe inFull.outerHtml()
    }

    @Test
    fun `the sample fits at its exact UTF-8 length, inline sheet and PNG included, and one byte less overflows`() {
        val sample = view(DocumentVariant.SAMPLE, untrusted = "مرحبا")
        val body = html(renderer.document(sample, ENGLISH, LIMIT)).toByteArray(Charsets.UTF_8)
        val exact = body.size.toLong()
        (renderer.document(sample, ENGLISH, exact) as RenderOutcome.Html).length.toLong() shouldBe exact
        renderer.document(sample, ENGLISH, exact - 1) shouldBe RenderOutcome.Overflow
        renderer.document(sample, ENGLISH, exact, countOnly = true) shouldBe RenderOutcome.Counted(exact)
    }

    @Test
    fun `preview filters are read only in either layout`() {
        for (layout in LayoutTemplate.entries) {
            val preview = document(DocumentVariant.PREVIEW, layout = layout)
            preview.select("form,select,input,button").size shouldBe 0
            preview.select("dl.dp-filters dd").text() shouldBe "eng"
            document(DocumentVariant.CUSTOMER, layout = layout).select("form[action=/d]").size shouldBe 1
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(LayoutTemplate::class)
    fun `only the customer keeps authored destinations`(layout: LayoutTemplate) {
        val preview = document(DocumentVariant.PREVIEW, "Read me", layout)
        preview.select("a[href]").eachAttr("href").sorted() shouldBe listOf("/d?p_rows=1", "/d?p_rows=3")
        preview.select("#dp-c-nav li").text() shouldBe "Read me"
        preview.select("#dp-c-items li").text() shouldBe "Read me"
        preview.select("#dp-c-block a").text() shouldBe "the FAQ"
        val customer = document(DocumentVariant.CUSTOMER, "Read me", layout)
        customer.select("#dp-c-nav a,#dp-c-items a,#dp-c-block a").eachAttr("href") shouldBe listOf("/faq", "/about", "/d/one")
    }
}

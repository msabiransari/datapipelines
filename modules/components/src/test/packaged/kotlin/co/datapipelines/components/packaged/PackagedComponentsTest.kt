package co.datapipelines.components.packaged

import co.datapipelines.components.ComponentTemplate
import co.datapipelines.components.DocumentVariant
import co.datapipelines.components.LayoutTemplate
import co.datapipelines.components.PageDocumentRenderer
import co.datapipelines.components.PagesTemplates
import co.datapipelines.components.RenderOutcome
import co.datapipelines.components.StatusView
import co.datapipelines.components.TemplateLookupObserver
import co.datapipelines.components.packaged.PackagedFixtures.ARABIC
import co.datapipelines.components.packaged.PackagedFixtures.ENGLISH
import co.datapipelines.components.packaged.PackagedFixtures.view
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldEndWith
import org.jsoup.Jsoup
import org.junit.jupiter.api.Test
import java.util.Locale
import java.util.zip.ZipFile

/**
 * The components catalog consumed from the BUILT JAR (#1347 Gates, B line 562): the archive holds every fixed
 * template at its catalog path, a renderer looks up only mapped resources whatever the caller locale, and the first
 * response's root carries the presentation's lang and dir in every layout and variant.
 */
class PackagedComponentsTest {
    private val archive = ZipFile(requireNotNull(System.getProperty("components.archive")) { "components.archive is unset" })

    private fun render(
        renderer: PageDocumentRenderer,
        variant: DocumentVariant,
        layout: LayoutTemplate = LayoutTemplate.SINGLE_COLUMN,
        presentation: co.datapipelines.locale.SitePresentation = ENGLISH,
        locale: Locale = Locale.ROOT,
    ): String = (renderer.document(view(variant, layout), presentation, LIMIT, locale) as RenderOutcome.Html).text

    @Test
    fun `the suite runs against the archive, not the module's directories`() {
        PageDocumentRenderer::class.java.protectionDomain.codeSource.location.path shouldEndWith ".jar"
    }

    @Test
    fun `every layout and catalog item is packaged at its archive path and suffix`() {
        for (path in PagesTemplates.inventory) {
            path shouldEndWith ".ftlh"
            (archive.getEntry(path.removePrefix("/")) != null) shouldBe true
        }
        LayoutTemplate.entries.map { it.archivePath } shouldBe
            listOf(PagesTemplates.ROOT + "layout/single-column-1.ftlh", PagesTemplates.ROOT + "layout/main-plus-aside-1.ftlh")
        ComponentTemplate.entries.map { it.archivePath.removePrefix(PagesTemplates.ROOT) } shouldBe
            listOf(
                "component/heading-1.ftlh",
                "component/text-1.ftlh",
                "component/passive-html-1.ftlh",
                "component/navigation-1.ftlh",
                "component/list-1.ftlh",
                "component/table-1.ftlh",
            )
    }

    @Test
    fun `a known ID loads its mapped template, an unknown or path-like ID fails before any lookup`() {
        for (template in ComponentTemplate.entries) {
            val looked = mutableListOf<String>()
            val fresh = PageDocumentRenderer(TemplateLookupObserver { looked += it })
            val component = PackagedFixtures.components("x").first { it.template == template }
            fresh.fragment(view(DocumentVariant.CUSTOMER, components = listOf(component)), component.instanceId, ENGLISH, LIMIT)
            looked.toSet() shouldBe setOf(template.archivePath.removePrefix(PagesTemplates.ROOT))
        }
        for (wire in listOf("carousel@1", "../layout/single-column-1.ftlh", "component/text-1.ftlh", "text@1/../../x")) {
            val looked = mutableListOf<String>()
            PageDocumentRenderer(TemplateLookupObserver { looked += it })
            ComponentTemplate.fromWire(wire) shouldBe null
            looked shouldBe emptyList()
        }
    }

    @Test
    fun `the caller locale never changes the resource selected or the values' presentation`() {
        val bodies =
            listOf(Locale.ROOT, Locale.forLanguageTag("ar-EG"), Locale.FRANCE).map { locale ->
                val looked = mutableListOf<String>()
                val body = render(PageDocumentRenderer(TemplateLookupObserver { looked += it }), DocumentVariant.CUSTOMER, locale = locale)
                looked.distinct().sorted() to body
            }
        bodies.map { it.first }.distinct().size shouldBe 1
        bodies.map { it.second }.distinct().size shouldBe 1
    }

    @Test
    fun `each layout and variant emits exactly one root with the presentation's lang and dir`() {
        val renderer = PageDocumentRenderer()
        for (layout in LayoutTemplate.entries) {
            for (variant in DocumentVariant.entries) {
                for ((presentation, tag, dir) in listOf(Triple(ENGLISH, "en-US", "ltr"), Triple(ARABIC, "ar-AE", "rtl"))) {
                    val html = render(renderer, variant, layout, presentation, Locale.forLanguageTag("en-US"))
                    Regex("<html[^>]*>").find(html)?.value shouldBe "<html lang=\"$tag\" dir=\"$dir\">"
                    val parsed = Jsoup.parse(html)
                    parsed.select("html[lang=\"$tag\"][dir=\"$dir\"]").size shouldBe 1
                    val count =
                        co.datapipelines.locale.CanonicalValue
                            .Integral(1234567)
                    val expected = presentation.format(PackagedFixtures.COUNT_FIELD, count).text
                    parsed.select("#dp-c-rows td").last()?.text() shouldBe expected
                }
            }
        }
    }

    @Test
    fun `landmarks keep their reading order in both directions`() {
        val renderer = PageDocumentRenderer()
        val orders =
            listOf(ENGLISH, ARABIC).map { presentation ->
                val html = render(renderer, DocumentVariant.CUSTOMER, LayoutTemplate.MAIN_PLUS_ASIDE, presentation)
                Jsoup.parse(html).select("header, main, h1, form, section, nav, aside").map { it.tagName() + "#" + it.id() }
            }
        orders[0] shouldBe orders[1]
    }

    @Test
    fun `the standalone status document carries lang and dir under both presentations`() {
        val renderer = PageDocumentRenderer()
        val roots = listOf(ENGLISH to "<html lang=\"en-US\" dir=\"ltr\">", ARABIC to "<html lang=\"ar-AE\" dir=\"rtl\">")
        for ((presentation, root) in roots) {
            val status = StatusView("No sample data", "Nothing saved", "page.requirement_missing", "datapipelines.org.currency.code")
            val html = (renderer.status(status, ":root{}", presentation, LIMIT) as RenderOutcome.Html).text
            Regex("<html[^>]*>").find(html)?.value shouldBe root
            Jsoup.parse(html).select("[style]").size shouldBe 0
        }
    }

    companion object {
        const val LIMIT: Long = 1_048_576
    }
}

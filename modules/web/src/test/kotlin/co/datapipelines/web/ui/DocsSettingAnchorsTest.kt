package co.datapipelines.web.ui

import co.datapipelines.application.configuration.SettingsCatalogLoader
import co.datapipelines.application.configuration.SettingsProjection
import co.datapipelines.application.configuration.SettingsReferenceRenderer
import co.datapipelines.web.ui.site.SitePageRenderer
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.ints.shouldBeAtLeast
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.junit.jupiter.api.Test

/**
 * #1392: the Configuration page links each setting to `/docs/configuration#<help_anchor>`. That link lands only if the
 * rendered page carries exactly one element with that id. The setting anchor provider of [DocsCatalog] gives it to the
 * `<code>` that prints the setting's key in key position: alone in the first cell of a table body row, or alone in a
 * heading for a setting the release layout does not place. The first such place in the document gets the id, and the
 * heading ids that existed before do not change.
 *
 * Ids are read from the parsed page, never found by a text search: several keys carry characters the source escapes.
 */
class DocsSettingAnchorsTest {
    /** The website export, through its own controller: each published anchor resolves to exactly one element that prints the key. */
    @Test
    fun `the export gives every setting's help anchor to exactly one element`() {
        val settings = releaseSettings()
        withClue("the release settings the case reads") { settings.size shouldBeAtLeast MIN_SETTINGS }
        val byId = ids(SitePageRenderer.renderDoc(DocsCatalog.CONFIGURATION_SLUG))
        val missing = settings.filter { byId[it.anchor].orEmpty().size == 0 }.map { it.key }
        val repeated = settings.filter { byId[it.anchor].orEmpty().size > 1 }.map { it.key }
        val strangers =
            settings
                .filter { setting -> byId[setting.anchor].orEmpty().any { !it.prints(setting.key) } }
                .map { it.key }
        val verdict = "of ${settings.size} settings: missing $missing, repeated $repeated, printing something else $strangers"
        withClue(verdict) { (missing + repeated + strangers).shouldBeEmpty() }
    }

    /** The heading ids are those of the render without settings, and the page writes no id twice. */
    @Test
    fun `heading ids are unchanged and no id is written twice`() {
        val plain = requireNotNull(DocsCatalog(javaClass.classLoader).render(DocsCatalog.CONFIGURATION_SLUG))
        val configured = requireNotNull(SitePageRenderer.docs.render(DocsCatalog.CONFIGURATION_SLUG))
        val headings = headingIds(plain.html)
        withClue("the headings the case compares") { headings.shouldNotBeEmpty() }
        headingIds(configured.html) shouldBe headings
        val anchors = releaseSettings().map { it.anchor }.toSet()
        configured.anchors shouldBe plain.anchors + anchors
        Jsoup.parse(configured.html).select("[id]").size shouldBe configured.anchors.size
    }

    /** Three keys are printed again as the first cell of a hand-written table further down. The first place keeps the id. */
    @Test
    fun `a key printed again later keeps its anchor on the first place`() {
        val page = Jsoup.parse(SitePageRenderer.renderDoc(DocsCatalog.CONFIGURATION_SLUG))
        val anchors = releaseSettings().associate { it.key to it.anchor }
        for (key in PRINTED_TWICE) {
            val places = page.select("td:first-child > code").filter { it.text() == key }
            withClue("$key: places that print the key alone in a first cell") { places.size shouldBeAtLeast 2 }
            val carrying = places.filter { it.id() == anchors.getValue(key) }
            withClue("$key: the place that carries the id is not the first one") {
                carrying.size shouldBe 1
                (carrying.single() === places.first()) shouldBe true
            }
        }
    }

    /**
     * The first place is a generated row. In the packaged manual the first line of every release key's row lies between
     * the markers of its table, where only the renderer writes, never in a hand-written table.
     */
    @Test
    fun `the first row of every release key lies inside a marked section`() {
        val release = SettingsCatalogLoader.loadPackagedReference()
        val lines = packagedManual().lines()
        val markers = lines.mapIndexedNotNull { index, line -> MARKER.find(line)?.let { index to it.value } }
        val expected =
            release.reference.flatMap {
                listOf(SettingsReferenceRenderer.beginMarker(it.id), SettingsReferenceRenderer.endMarker(it.id))
            }
        markers.map { it.second } shouldBe expected
        val sections = markers.chunked(2).map { (begin, end) -> begin.first..end.first }
        withClue("the marked sections") { sections.shouldNotBeEmpty() }
        val outside =
            releaseSettings().filterNot { setting ->
                val first = lines.indexOfFirst { it.startsWith("| `${setting.key}` |") }
                sections.any { first in it }
            }
        withClue("keys whose first row lies outside every marked section") { outside.map { it.key }.shouldBeEmpty() }
    }

    /**
     * An installed catalog can hold a setting the release layout does not place. The renderer prints it under a heading
     * that is the key alone: the heading keeps its slug and the code inside carries the anchor. The second copy declares
     * an anchor with `<` and `>`, which the attribute escapes, so none of it reaches the page as markup.
     */
    @Test
    fun `an installed setting the release does not place carries its anchor in the code of its heading`() {
        val release = SettingsCatalogLoader.loadPackagedReference()
        val fields =
            SettingsProjection.of(release).let { descriptors ->
                val one = descriptors.first()
                descriptors +
                    listOf(
                        one + mapOf("key" to PLACED.key, "help_anchor" to PLACED.anchor),
                        one + mapOf("key" to ESCAPED.key, "help_anchor" to ESCAPED.anchor),
                    )
            }
        val doc =
            requireNotNull(
                DocsCatalog(javaClass.classLoader)
                    .withConfiguration(fields) { SettingsReferenceRenderer.render(release, fields, it) }
                    .render(DocsCatalog.CONFIGURATION_SLUG),
            )
        val byId = ids(doc.html)
        withClue("elements carrying ${PLACED.anchor}") { byId[PLACED.anchor].orEmpty().size shouldBe 1 }
        val code = byId.getValue(PLACED.anchor).single()
        code.tagName() shouldBe "code"
        val heading = requireNotNull(code.parent()) { "the code sits in no element" }
        heading.tagName() shouldBe "h3"
        heading.id() shouldBe "testextrasetting"
        withClue("elements carrying ${ESCAPED.anchor}") { byId[ESCAPED.anchor].orEmpty().size shouldBe 1 }
        doc.html shouldContain "id=\"test.extra.&lt;name&gt;\""
        doc.html shouldNotContain "<name>"
    }

    /** One public descriptor's two fields these cases read. */
    private data class Setting(
        val key: String,
        val anchor: String,
    )

    /** The elements of the rendered [html] that carry an id, by id. */
    private fun ids(html: String): Map<String, List<Element>> = Jsoup.parse(html).select("[id]").groupBy { it.id() }

    private fun headingIds(html: String): List<String> = Jsoup.parse(html).select("h1, h2, h3, h4, h5, h6").map { it.id() }

    /** The element is a code span whose text is [key]. */
    private fun Element.prints(key: String): Boolean = tagName() == "code" && text() == key

    private fun releaseSettings(): List<Setting> =
        SettingsProjection.of(SettingsCatalogLoader.loadPackagedReference()).map { descriptor ->
            Setting(descriptor.getValue("key") as String, descriptor.getValue("help_anchor") as String)
        }

    /** The manual as [DocsCatalog] loads it: the classpath resource. */
    private fun packagedManual(): String =
        checkNotNull(javaClass.classLoader.getResource("docs/${DocsCatalog.CONFIGURATION_SLUG}.md")) {
            "docs/${DocsCatalog.CONFIGURATION_SLUG}.md is not on the classpath"
        }.readText()

    private companion object {
        /** Below this the release lost most of its settings, and a sweep over the rest would prove little. */
        const val MIN_SETTINGS = 300

        /** Keys with a first-cell row in a generated table and again in a hand-written one. */
        val PRINTED_TWICE =
            listOf(
                "datapipelines.demo",
                "datapipelines.web.max-request-bytes",
                "datapipelines.visualization.session-ttl-minutes",
            )

        /** An installed setting the release does not place, with an anchor of its own. */
        val PLACED = Setting("test.extra.setting", "test.extra")

        /** The same, whose key and anchor carry characters an attribute must escape. */
        val ESCAPED = Setting("test.extra.<name>", "test.extra.<name>")

        /** A section marker of the manual, as [SettingsReferenceRenderer] writes it. */
        val MARKER = Regex("""^\[//\]: # \(settings ([a-z0-9-]+) (begin|end)\)$""")
    }
}

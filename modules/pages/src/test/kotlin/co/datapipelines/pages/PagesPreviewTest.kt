package co.datapipelines.pages

import co.datapipelines.components.BundledLogo
import co.datapipelines.components.DocumentVariant
import co.datapipelines.pages.internal.ViewBuilder
import co.datapipelines.pages.internal.ViewInputs
import co.datapipelines.styles.PagesStylesheets
import co.datapipelines.styles.Theme
import co.datapipelines.styles.ThemeAccent
import co.datapipelines.styles.ThemePreset
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import java.security.MessageDigest

class PagesPreviewTest {
    private val preview = directory()
    private val query = "title_filter=%D9%85%D8%AF%D9%8A%D8%B1"
    private val fragment = "$SCOPE/fragment/staff/fp"
    private val script = "$SCOPE/assets/${runtime.sha256Hex}.js"

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private val css = digest(PagesStylesheets.theme(Theme(ThemePreset.LIGHT, ThemeAccent.OCEAN)).bytes)
    private val logo = digest(BundledLogo.png.bytes)

    @Test
    fun `the preview logo is served under assets`() {
        parsed(preview).select("img").attr("src") shouldBe "$SCOPE/assets/$logo.png"
    }

    @Test
    fun `preview refuses invalid page identifiers even with matching asset scopes`() {
        for (id in listOf("", "a/b", "a.b", "a".repeat(129))) {
            val base = "/preview/$id/hash"
            val nav = preview.navigation.copy(pageId = id, path = base, assetBase = base)
            refused(preview.copy(navigation = nav, assets = RenderAssets(null, null, runtime.previewPath(base))))
        }
    }

    @Test
    fun `preview displays request filters without editing and scopes every URL`() {
        val doc = parsed(preview)
        doc.select("form,select,input,button").size shouldBe 0
        val filters = doc.select("dl.dp-filters").single()
        filters.select("dt").text() shouldBe "المسمى الوظيفي"
        filters.select("dd").text() shouldBe "مدير"
        doc.select("link[rel=stylesheet]").attr("href") shouldBe "$SCOPE/assets/$css.css"
        doc.select("img").attr("src") shouldBe "$SCOPE/assets/$logo.png"
        doc.select("script").attr("src") shouldBe script
        doc.checkPager(SCOPE, fragment, query)
        doc.within(SCOPE)
        val html = doc.outerHtml()
        for (wrong in listOf("/_pages/", "/css/", "/logo/", "/runtime/", "/fragment/directory/3/")) html shouldNotContain wrong
    }

    @Test
    fun `preview fragment links stay under the handoff`() {
        val doc = parsed(preview.copy(instance = "staff"))
        doc.checkPager(SCOPE, fragment, query)
        doc.within(SCOPE)
    }

    @Test
    fun `absent query uses default or Any and never the demo`() {
        val empty = preview.navigation.copy(query = emptyMap())
        val body = PagesFixtures.DIRECTORY.replace(""""choices":""", """"default":"مدير","choices":""")
        parsed(directory(body).copy(navigation = empty)).select("dl.dp-filters dd").text() shouldBe "مدير"
        parsed(preview.copy(navigation = empty)).select("dl.dp-filters dd").text() shouldBe PagesText.english(PagesTextKey.INPUT_ANY)
    }

    @Test
    fun `customer keeps editable filters and versioned fragment URLs`() {
        val doc = parsed(directory(preview = false))
        val form = doc.select("form.dp-filters").single()
        form.attr("method") shouldBe "get"
        form.attr("action") shouldBe "/directory"
        form.select("select,button[type=submit]").size shouldBe 2
        doc.select("link[rel=stylesheet]").attr("href") shouldBe "/_pages/css/$css.css"
        doc.select("img").attr("src") shouldBe "/_pages/logo/$logo.png"
        doc.select("script").attr("src") shouldBe "/_pages/runtime/${runtime.sha256Hex}.js"
        doc.checkPager("/directory", "/_pages/fragment/directory/3/staff/fp", query)
    }

    @Test
    fun `producer exposes a filter action only for customers`() {
        for (variant in DocumentVariant.entries) {
            val request = if (variant == DocumentVariant.CUSTOMER) directory(preview = false) else preview
            val inputs = ViewInputs(variant, people, request.navigation, BundledLogo.png, "DP", request.assets.runtimeUrl, "fp")
            val filters = requireNotNull(ViewBuilder(request.plan.page, inputs).document().filters)
            filters.action shouldBe if (variant == DocumentVariant.CUSTOMER) "/directory" else null
            filters.controls.single().value shouldBe if (variant == DocumentVariant.SAMPLE) "مهندس" else "مدير"
        }
    }

    private fun refused(call: RenderRequest) {
        withClue(call.navigation.assetBase + " " + call.assets.runtimeUrl) {
            shouldThrow<IllegalArgumentException> { Pages.renderer().render(call) }
        }
    }

    @Test
    fun `scope identifies this page and one hash`() {
        parsed(preview).checkPager(SCOPE, fragment, query)
        for (base in listOf(
            "/preview/other/hash",
            "/preview/directory",
            "$SCOPE/extra",
            "$SCOPE/",
            "/preview/directory/ha.sh",
            "/_pages",
        )) {
            val navigation = preview.navigation.copy(path = base, assetBase = base)
            refused(preview.copy(navigation = navigation, assets = RenderAssets(null, null, runtime.previewPath(base))))
        }
        for (path in listOf("$SCOPE/x", "/directory")) refused(preview.copy(navigation = preview.navigation.copy(path = path)))
    }

    @Test
    fun `only the scoped runtime script is admitted`() {
        val bad =
            listOf(
                script.replace(".js", ".png"),
                script.replace(".js", ".css"),
                script.replace("/assets/", "/assets/../assets/"),
                script.replace(runtime.sha256Hex, runtime.sha256Hex.drop(1)),
                script.replace(runtime.sha256Hex, runtime.sha256Hex.uppercase()),
                runtime.path(),
                "/preview/other/hash/assets/${runtime.sha256Hex}.js",
            )
        bad.forEach { refused(preview.copy(assets = RenderAssets(null, null, it))) }
    }
}

package co.datapipelines.pages

import co.datapipelines.pages.PagesFixtures.DIRECTORY
import co.datapipelines.pages.PagesFixtures.bytes
import co.datapipelines.pages.PagesFixtures.context
import co.datapipelines.pages.consumer.PagesApiConsumer
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test

/**
 * The public renderer and the saved-sample renderer of #1347: the canonical measurement P3 and P7 consume, fragment
 * URLs carrying the caller's fingerprint, the first response's lang and dir, and the three sample states with zero
 * reads.
 */
class PagesRendererTest {
    private val compiler = Pages.compiler()
    private val renderer = Pages.renderer()
    private val runtime = "/_pages/runtime/${"a".repeat(64)}.js"
    private val assets = RenderAssets(localBranding = null, brandingAlt = null, runtimeUrl = runtime)
    private val english = PagesPresentations.productionDefault(null)

    private fun plan(
        body: String,
        reader: PagesFixtures.Reader = PagesFixtures.Reader(),
    ): Pair<CompiledDesign, RenderPlan> {
        val compiled = compiler.compile(bytes(body), context(reader = reader)) as CompileResult.Compiled
        return compiled.design to requireNotNull(compiled.plan)
    }

    @Test
    fun `the canonical size is the exact escaped body length, and one byte less overflows`() {
        val reader = PagesFixtures.Reader()
        val (_, plan) = plan(PagesFixtures.staticPage(), reader)
        val navigation = PageNavigation("about", 1, "/about")
        val full = renderer.render(RenderRequest(plan, emptyMap(), assets, english, navigation)) as RenderResult.Html
        val counted = full.body.size.toLong() // counted here from the full customer body, independently of the measurement

        PagesApiConsumer.measure(renderer, plan, assets, english, navigation, counted) shouldBe counted
        PagesApiConsumer.measure(renderer, plan, assets, english, navigation, counted - 1) shouldBe -1
        PagesApiConsumer.render(renderer, RenderRequest(plan, emptyMap(), assets, english, navigation, limit = counted - 1)) shouldBe
            "overflow:max-response-bytes"
        reader.executions.get() shouldBe 0
    }

    @Test
    fun `a multibyte page fits exactly at its UTF-8 length`() {
        val (_, plan) = plan(PagesFixtures.staticPage().replace("Welcome", "مرحبا بكم"))
        val navigation = PageNavigation("about", 1, "/about")
        val body = (renderer.render(RenderRequest(plan, emptyMap(), assets, english, navigation)) as RenderResult.Html).text
        val length = body.toByteArray(Charsets.UTF_8).size.toLong()
        (length > body.length) shouldBe true
        PagesApiConsumer.measure(renderer, plan, assets, english, navigation, length) shouldBe length
    }

    @Test
    fun `every fragment URL carries exactly the supplied fingerprint`() {
        val (_, plan) = plan(DIRECTORY)
        val rows = BindingValues.Rows(listOf(mapOf("name" to PagesValue.Text("موظف"), "title" to PagesValue.Text("مدير"))), hasNext = true)
        val navigation =
            PageNavigation("directory", 3, "/directory", query = mapOf("title_filter" to "مدير"), positions = mapOf("people" to 2))
        val request = RenderRequest(plan, mapOf("people" to rows), assets, english, navigation, fingerprint = "fp-fixture-1")
        val html = PagesApiConsumer.render(renderer, request)

        val fragments = Regex("/_pages/fragment/[^\"']+").findAll(html).map { it.value }.toList()
        fragments.size shouldBe 2
        fragments.forEach { url -> url.substringBefore('?').split('/').last() shouldBe "fp-fixture-1" }
        html shouldNotContain "p_people=1" // page 1 is the default and carries no key
        html shouldContain "p_people=3"
    }

    @Test
    fun `a live row links only through a route slug, and any other slug rejects the render`() {
        val list =
            """{"id":"staff","component":"list@1","binding":"people",""" +
                """"props":{"text_field":"name","detail_path":"/directory/{person}","slug_field":"title"}}"""
        val body =
            DIRECTORY
                .replace(Regex("""\{"id":"staff","component":"table@1".*?\]\}\}""", RegexOption.DOT_MATCHES_ALL), list)
                .replace(""""title":"مهندس"}]""", """"title":"engineer-1"}]""")
        val (_, plan) = plan(body)
        val navigation = PageNavigation("directory", 3, "/directory")

        fun request(slug: String): RenderRequest {
            val row = mapOf("name" to PagesValue.Text("Synthetic person"), "title" to PagesValue.Text(slug))
            return RenderRequest(plan, mapOf("people" to BindingValues.Rows(listOf(row), hasNext = false)), assets, english, navigation)
        }
        PagesApiConsumer.render(renderer, request("engineer-1")) shouldContain "href=\"/directory/engineer-1\""
        for (hostile in listOf("../admin", "//evil.example", "a/b", "x?y=1", "Engineer")) {
            PagesApiConsumer.render(renderer, request(hostile)) shouldBe "rejected:/values/people/0/title"
        }
    }

    @Test
    fun `lang and dir come from the presentation on the first response`() {
        val (_, plan) = plan(PagesFixtures.staticPage())
        val navigation = PageNavigation("about", 1, "/about")
        val arabic = PagesPresentations.create("ar-AE", "Asia/Dubai", null)
        val en = PagesApiConsumer.render(renderer, RenderRequest(plan, emptyMap(), assets, english, navigation))
        val ar = PagesApiConsumer.render(renderer, RenderRequest(plan, emptyMap(), assets, arabic, navigation))
        Regex("<html[^>]*>").find(en)?.value shouldBe "<html lang=\"en-US\" dir=\"ltr\">"
        Regex("<html[^>]*>").find(ar)?.value shouldBe "<html lang=\"ar-AE\" dir=\"rtl\">"
    }

    @Test
    fun `saved samples render populated, empty and absent with no reader at all`() {
        val reader = PagesFixtures.Reader()
        val samples = Pages.sampleRenderer()
        val populated = plan(DIRECTORY, reader).first
        val empty = plan(DIRECTORY.replace("[{\"name\":\"موظف تجريبي\",\"title\":\"مهندس\"}]", "[]"), reader).first
        val absent = plan(DIRECTORY.replace(Regex(",\\s*\"demo\":\\{.*\\}\\}\\s*\\}\\s*$", RegexOption.DOT_MATCHES_ALL), "}"), reader).first

        val shown = samples.render(populated, english, null, 3, RenderRequest.MAX_RESPONSE_BYTES) as SampleResult.Document
        shown.status shouldBe 200
        shown.text shouldContain "موظف تجريبي"
        shown.contentSecurityPolicy shouldBe SampleDocumentPolicy.CONTENT_SECURITY_POLICY
        val none = samples.render(empty, english, null, 3, RenderRequest.MAX_RESPONSE_BYTES) as SampleResult.Document
        none.status shouldBe 200
        none.text shouldContain PagesText.english(PagesTextKey.EMPTY)
        val missing = samples.render(absent, english, null, 3, RenderRequest.MAX_RESPONSE_BYTES) as SampleResult.Document
        missing.status shouldBe 200
        missing.text shouldContain PagesText.english(PagesTextKey.DEMO_NO_SAMPLES)
        reader.executions.get() shouldBe 0
        for (document in listOf(shown, none, missing)) {
            document.text shouldNotContain "<script"
            document.text shouldNotContain "href="
            document.text shouldNotContain "hx-"
        }
    }

    @Test
    fun `the sample document policy holds exactly the five packaged hash sources`() {
        val policy = SampleDocumentPolicy.CONTENT_SECURITY_POLICY
        policy shouldContain "sandbox; default-src 'none'; base-uri 'none'; form-action 'none'; frame-ancestors 'self'; img-src data:;"
        Regex("'sha256-[A-Za-z0-9+/=]+'").findAll(policy).count() shouldBe 5
    }
}

package co.datapipelines.pages

import co.datapipelines.pages.PagesFixtures.bytes
import co.datapipelines.pages.PagesFixtures.context
import co.datapipelines.pages.consumer.PagesApiConsumer
import co.datapipelines.pages.internal.SampleDocuments
import co.datapipelines.styles.PagesStylesheets
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.jsoup.Jsoup
import org.junit.jupiter.api.Test
import java.security.MessageDigest
import java.util.Base64

class PagesStatusDocumentTest {
    private val compiler = Pages.compiler()
    private val reader = PagesFixtures.Reader(DescribeOutcome.Described(CallerKind.SQL, emptyList(), emptySet(), columns = null))
    private val unset = PagesPresentations.productionDefault(null)
    private val configured = PagesPresentations.productionDefault("USD")
    private val empty = """{"inputs":{},"rows":{"prices":[]}}"""
    private val populated = """{"inputs":{},"rows":{"prices":[{"item":"Sample marker","amount":"17"}]}}"""
    private val entry = Pages.statusDocuments()
    private val title = PagesTextKey.STATUS_LIMIT_EXCEEDED
    private val message = PagesTextKey.NAVIGATION_ERROR
    private val limits = LimitSetting.entries.map { it.key } + SampleResult.Overflow.setting

    private val priceShape =
        """
        {"name":"Prices","fields":[
          {"id":"item","label":"Item","type":"STRING","nullable":false},
          {"id":"amount","label":"Amount","type":"BIGDECIMAL","nullable":true,"display":{"money":"local"}}],
         "projections":{"public":["item","amount"],"editor":["item","amount"]}}
        """.trimIndent()

    private val columns = """{"field":"item","label":"Item"},{"field":"amount","label":"Amount"}"""

    private fun page(demo: String?): ByteArray =
        bytes(
            """
            {"name":"PriceList","site":"shop","route":"/prices","title":"Private price title",
             "metadata":{"description":"Our prices","index":true},"layout":"single-column@1","theme":{"preset":"dark"},
             "access_policy":"public-prices",
             "slots":{"main":[{"id":"list","component":"table@1","binding":"prices","props":{"caption":"Prices","columns":[$columns]}}]},
             "parameters":{},
             "bindings":{"prices":{"pipeline":"shop/prices@1","shape":"Prices@1/public","cardinality":"many","required":true,
               "inputs":{},"fields":{"item":"item","amount":"amount"}}}${demo?.let { ",\"demo\":$it" }.orEmpty()}}
            """.trimIndent(),
        )

    private fun compileSample(
        demo: String?,
        currency: String? = null,
    ): CompiledDesign {
        val resolver =
            PagesFixtures.Resolver(
                shapes = mapOf("Prices@1" to (priceShape to true)),
                pipelines = mapOf("shop/prices@1" to true),
            )
        val ctx =
            context(
                DesignOperation.SAVE,
                resolver = resolver,
                reader = reader,
                presentation = PagesPresentations.productionDefault(currency),
            )
        val result = compiler.compile(page(demo = demo), ctx) as CompileResult.Compiled
        reader.executions.get() shouldBe 0
        return result.design
    }

    private fun sample(
        design: CompiledDesign,
        presentation: PagesPresentation,
        limit: Long = RenderRequest.MAX_RESPONSE_BYTES,
    ) = Pages.sampleRenderer().render(design, presentation, null, 1, limit)

    @Test
    fun `absent samples precede unmet currency but an empty demo still requires it`() {
        val absent = compileSample(null)
        for (site in listOf(unset, configured)) {
            val doc = sample(absent, site) as SampleResult.Document
            doc.status shouldBe 200
            doc.text.contains("No sample data") shouldBe true
            sample(absent, site, 1) shouldBe SampleResult.Overflow
        }
        val demo = compileSample(empty)
        (sample(demo, unset) as SampleResult.Document).status shouldBe 409
        (sample(demo, configured) as SampleResult.Document).status shouldBe 200
    }

    @Test
    fun `standalone status follows the caller even for identical bodies`() {
        val first = entry.render(401, title, message, null, unset)
        for (status in listOf(400, 401, 403, 404, 409, 413, 500, 503, 599)) {
            val doc = entry.render(status, title, message, null, unset)
            doc.status shouldBe status
            doc.code shouldBe null
            doc.contentSecurityPolicy shouldBe SampleDocuments.POLICY
            doc.body.contentEquals(first.body) shouldBe true
            Jsoup.parse(doc.text).select(".dp-status-detail").size shouldBe 0
        }
        for (key in limits) {
            val doc = entry.render(413, title, message, key, unset)
            doc.status shouldBe 413
            doc.code shouldBe "page.limit_exceeded"
            Jsoup.parse(doc.text).select(".dp-status-detail").eachText() shouldBe listOf("page.limit_exceeded", key)
        }
    }

    @Test
    fun `reject invalid statuses placeholders and diagnostics`() {
        for (status in listOf(399, 600)) {
            shouldThrow<IllegalArgumentException> { entry.render(status, title, message, null, unset) }
        }
        shouldThrow<IllegalArgumentException> { entry.render(409, title, message, "max-rows", unset) }
        shouldThrow<IllegalArgumentException> { entry.render(413, title, message, "unknown", unset) }
        shouldThrow<IllegalArgumentException> { entry.render(401, PagesTextKey.DEMO_VERSION, message, null, unset) }
        shouldThrow<IllegalArgumentException> { entry.render(403, title, PagesTextKey.POSITION, null, unset) }
    }

    @Test
    fun `packaged refusals fit in both directions with the packaged status hash`() {
        val plain = PagesTextKey.entries.filter { it.placeholders.isEmpty() }
        val longest = limits.maxBy { it.length }
        val arabic = PagesPresentations.create("ar-AE", "Asia/Dubai", "AED")
        var largest = 0
        for (site in listOf(unset, arabic)) {
            for (setting in listOf(null, longest)) {
                for (key in plain) {
                    // Each key occurs in both positions. The title is repeated, so the longest escaped
                    // string in both positions bounds any pair in this fixed template.
                    val doc = entry.render(413, key, key, setting, site)
                    largest = maxOf(largest, doc.body.size)
                    checkSheet(doc, site)
                }
            }
        }
        println("Largest status document: $largest bytes")
        (largest <= 4096) shouldBe true
        STATUS_DOCUMENT_BYTES shouldBe 4096L
    }

    private fun checkSheet(
        doc: SampleResult.Document,
        site: PagesPresentation,
    ) {
        val html = Jsoup.parse(doc.text)
        html.selectFirst("html")?.attr("lang") shouldBe site.settings.languageTag
        html.selectFirst("html")?.attr("dir") shouldBe site.settings.direction.attribute
        val css =
            html
                .select("style")
                .single()
                .data()
                .toByteArray()
        val hash = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(css))
        "'sha256-$hash'" shouldBe PagesStylesheets.status.hashSource
    }

    @Test
    fun `currency refusal keeps the typed code outside the bounded document`() {
        val doc = sample(compileSample(empty), unset, 1) as SampleResult.Document
        checkRefusal(
            doc,
            PagesErrorCodes.PAGE_REQUIREMENT_MISSING,
            PagesTextKey.STATUS_REQUIREMENT_MISSING,
            PagesTextKey.CURRENCY_UNCONFIGURED,
        )
    }

    @Test
    fun `incompatible refusal hides the authored title across presentations`() {
        // JPY needs no fractional digits. AED adds two beyond the formatter's 1,024-digit budget.
        val boundary = populated.replace("17", "9".repeat(1024))
        val design = compileSample(boundary, "JPY")
        val yen = PagesPresentations.productionDefault("JPY")
        (sample(design, yen) as SampleResult.Document).status shouldBe 200
        val site = PagesPresentations.create("ar-AE", "Asia/Dubai", "AED")
        val doc = sample(design, site) as SampleResult.Document
        val reason = PagesTextKey.STATUS_INCOMPATIBLE
        checkRefusal(doc, PagesErrorCodes.PAGE_INCOMPATIBLE, reason, message, site)
    }

    private fun checkRefusal(
        doc: SampleResult.Document,
        code: String,
        heading: PagesTextKey,
        detail: PagesTextKey,
        site: PagesPresentation = unset,
    ) {
        val control = entry.render(409, heading, detail, null, site)
        control.code shouldBe null
        doc.status shouldBe 409
        doc.code shouldBe code
        doc.contentSecurityPolicy shouldBe SampleDocuments.POLICY
        doc.body.contentEquals(control.body) shouldBe true
        val text = Jsoup.parse(doc.text).text()
        text.contains(site.text(heading)) shouldBe true
        text.contains(site.text(detail)) shouldBe true
        for (hidden in listOf(code, "datapipelines.org.currency.code", "Private price title")) {
            text.contains(hidden) shouldBe false
        }
    }

    @Test
    fun `consumer reads an exact fit and maps a one byte overflow to a bounded refusal`() {
        val design = compileSample(populated)
        val size = (sample(design, configured) as SampleResult.Document).body.size.toLong()
        val fit = PagesApiConsumer.sample(design, configured, size)
        fit.status shouldBe 200
        fit.bytes.size.toLong() shouldBe size
        fit.bytes.decodeToString().contains("Sample marker") shouldBe true
        sample(design, configured, size - 1) shouldBe SampleResult.Overflow
        val refusal = PagesApiConsumer.sample(design, configured, size - 1)
        refusal.status shouldBe 413
        refusal.code shouldBe "page.limit_exceeded"
        refusal.policy shouldBe SampleDocuments.POLICY
        (refusal.bytes.size <= STATUS_DOCUMENT_BYTES) shouldBe true
        val body = refusal.bytes.decodeToString()
        body.contains("max-response-bytes") shouldBe true
        body.contains("Private price title") shouldBe false
        body.contains("Sample marker") shouldBe false
        reader.executions.get() shouldBe 0
    }
}

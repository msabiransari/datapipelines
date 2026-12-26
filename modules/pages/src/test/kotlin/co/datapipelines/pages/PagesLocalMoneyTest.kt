package co.datapipelines.pages

import co.datapipelines.pages.PagesFixtures.bytes
import co.datapipelines.pages.PagesFixtures.context
import co.datapipelines.pages.consumer.PagesApiConsumer
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/**
 * Portable local money (B 64, 102, 514, 532): a displayed local amount is a plan requirement whether or not the
 * deployment meets it, reported apart from issues; its descriptor and every sample value are still checked with the
 * domestic currency unset, through the JPY validation copy.
 */
class PagesLocalMoneyTest {
    private val compiler = Pages.compiler()
    private val currencySetting = "datapipelines.org.currency.code"
    private val amountPath = "/slots/main/0/props/columns/1/field"

    private fun shape(
        amount: String = """{"money":"local"}""",
        amountScale: Int = 0,
    ) = """
        {"name":"Prices","fields":[
          {"id":"item","label":"Item","type":"STRING","nullable":false},
          {"id":"amount","label":"Amount","type":"BIGDECIMAL","nullable":true,"display":$amount,"display_scale":$amountScale},
          {"id":"fee","label":"Fee","type":"BIGDECIMAL","nullable":true,"display":{"money":"local"},"display_scale":0},
          {"id":"cur","label":"Currency","type":"STRING","nullable":true},
          {"id":"hidden","label":"Hidden","type":"BIGDECIMAL","nullable":true,"display":{"money":"local"},"display_scale":0}],
         "projections":{"public":["item","amount","fee","cur"],"editor":["item","amount","fee","cur","hidden"]}}
        """.trimIndent()

    private fun page(
        columns: String = """{"field":"item","label":"Item"},{"field":"amount","label":"Amount"}""",
        demo: String? = """{"inputs":{},"rows":{"prices":[]}}""",
    ): ByteArray =
        bytes(
            """
            {"name":"PriceList","site":"shop","route":"/prices","title":"Prices",
             "metadata":{"description":"Our prices","index":true},"layout":"single-column@1","theme":{"preset":"dark"},
             "access_policy":"public-prices",
             "slots":{"main":[{"id":"list","component":"table@1","binding":"prices","props":{"caption":"Prices","columns":[$columns]}}]},
             "parameters":{},
             "bindings":{"prices":{"pipeline":"shop/prices@1","shape":"Prices@1/public","cardinality":"many","required":true,
               "inputs":{},"fields":{"item":"item","amount":"amount","fee":"fee","cur":"cur"}}}${demo?.let { ",\"demo\":$it" }.orEmpty()}}
            """.trimIndent(),
        )

    private val facts = DescribeOutcome.Described(CallerKind.SQL, emptyList(), emptySet(), columns = null)

    private fun ctx(
        operation: DesignOperation = DesignOperation.SAVE,
        currency: String? = null,
        shapeBody: String = shape(),
        reader: PagesFixtures.Reader = PagesFixtures.Reader(facts),
    ) = context(
        operation,
        resolver = PagesFixtures.Resolver(shapes = mapOf("Prices@1" to (shapeBody to true)), pipelines = mapOf("shop/prices@1" to true)),
        reader = reader,
        presentation = PagesPresentations.productionDefault(currency),
    )

    @Test
    fun `absent currency leaves a portable plan with the unmet requirement in every context, with or without a demo`() {
        for (demo in listOf("""{"inputs":{},"rows":{"prices":[]}}""", null)) {
            for (operation in DesignOperation.entries) {
                val reader = PagesFixtures.Reader(facts)
                val absent = PagesApiConsumer.compile(compiler, page(demo = demo), ctx(operation, reader = reader))
                absent.status shouldBe 200
                absent.requirements shouldContainExactly listOf("$amountPath=$currencySetting")
                absent.unmet shouldContainExactly listOf(amountPath)
                absent.pins shouldContainExactly listOf("shape:Prices@1", "pipeline:shop/prices@1")
                reader.executions.get() shouldBe 0

                val configured = PagesApiConsumer.compile(compiler, page(demo = demo), ctx(operation, currency = "USD"))
                configured.digest shouldBe absent.digest
                configured.pins shouldBe absent.pins
                configured.requirements shouldBe absent.requirements
                configured.unmet.shouldBeEmpty()
            }
        }
    }

    @Test
    fun `the presentation port re-evaluates the same plan as unmet, satisfied and unmet again`() {
        val plan = (compiler.compile(page(), ctx()) as CompileResult.Compiled).plan
        requireNotNull(plan)
        val states =
            listOf(null, "AED", null).map { currency ->
                PagesPresentations.productionDefault(currency).unmetRequirements(plan).map { it.path }
            }
        states shouldContainExactly listOf(listOf(amountPath), emptyList(), listOf(amountPath))
        plan.requirements.map { it.path } shouldContainExactly listOf(amountPath)
    }

    @Test
    fun `a second displayed local amount has its own path and an unprojected one adds nothing`() {
        val two = """{"field":"item","label":"Item"},{"field":"amount","label":"Amount"},{"field":"fee","label":"Fee"}"""
        val result = compiler.compile(page(columns = two), ctx()) as CompileResult.Compiled
        result.requirements.map { it.path } shouldContainExactly listOf(amountPath, "/slots/main/0/props/columns/2/field")
        // "hidden" is local money in the editor projection only: never displayed, never a requirement.
        result.requirements.none { "hidden" in it.path } shouldBe true
    }

    @Test
    fun `fixed and row-coded amounts stay eligible with the currency absent`() {
        for (descriptor in listOf("""{"fixed":"USD"}""", """{"row":"cur"}""")) {
            val result = compiler.compile(page(), ctx(shapeBody = shape(amount = descriptor))) as CompileResult.Compiled
            result.requirements.map { it.path } shouldBe emptyList()
            result.unmet.shouldBeEmpty()
        }
    }

    @Test
    fun `with the currency absent a bad display scale or sibling is still the field's error`() {
        val cases =
            listOf(
                shape(amountScale = 1024),
                shape(amount = """{"row":"missing"}"""),
                shape(amount = """{"row":"fee"}"""),
            )
        for (body in cases) {
            val reader = PagesFixtures.Reader(facts)
            val result = PagesApiConsumer.compile(compiler, page(), ctx(shapeBody = body, reader = reader))
            result.status shouldBe 400
            result.issues shouldContainExactly listOf(amountPath to PagesErrorCodes.PAGE_INVALID_DESIGN)
            reader.executions.get() shouldBe 0
        }
    }

    @Test
    fun `a 1,024-digit local amount fits and a 1,025-digit one is the sample path's error`() {
        fun populated(digits: Int): String {
            val amount = "9".repeat(digits)
            return """{"inputs":{},"rows":{"prices":[{"item":"Sample","amount":"$amount","fee":null,"cur":null}]}}"""
        }
        compiler.compile(page(demo = populated(1024)), ctx()).status shouldBe 200
        val over = PagesApiConsumer.compile(compiler, page(demo = populated(1025)), ctx())
        over.status shouldBe 400
        over.issues shouldContainExactly listOf("/demo/rows/prices/0/amount" to PagesErrorCodes.PAGE_INVALID_DESIGN)
    }

    @Test
    fun `an empty sample array still has its displayed descriptor checked before the empty state`() {
        // Projection and array fixed; only the descriptor becomes inadmissible (an approximate DECIMAL as money).
        val tail = ",\"nullable\":true,\"display\":{\"money\":\"local\"},\"display_scale\":0},\n  {\"id\":\"fee\""
        val approximate = shape().replace("\"type\":\"BIGDECIMAL\"$tail", "\"type\":\"DECIMAL\"$tail")
        val result = PagesApiConsumer.compile(compiler, page(), ctx(shapeBody = approximate))
        result.status shouldBe 400
        result.issues.map { it.first } shouldContainExactly listOf(amountPath)
    }
}

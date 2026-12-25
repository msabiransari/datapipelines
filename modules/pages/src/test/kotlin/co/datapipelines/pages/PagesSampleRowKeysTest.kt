package co.datapipelines.pages

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test

/** Saved rows carry only the public projection. Live record lists may additionally link by published slug. */
class PagesSampleRowKeysTest {
    private val readers = mutableListOf<PagesFixtures.Reader>()
    private val note = "private-note-marker"
    private val slug = "published-slug-marker"
    private val publicRow = """"question":"Sample question","answer":"Sample answer""""
    private val extraKeys = mapOf("editor_note" to note, "\$slug" to slug)
    private val operations = listOf(DesignOperation.VALIDATE, DesignOperation.SAVE, DesignOperation.RECEIVE, DesignOperation.RELEASE)

    private fun body(row: String) =
        PagesFixtures.bytes(
            """
            {"name":"Faq","site":"community","route":"/questions","title":"Questions",
             "metadata":{"description":"Synthetic questions","index":true},"layout":"single-column@1",
             "theme":{"preset":"light"},"access_policy":"public-directory",
             "slots":{"main":[{"id":"entries","component":"list@1","binding":"faq",
               "props":{"text_field":"question","detail_path":"/questions/{entry}","slug_field":"${'$'}slug"}}]},
             "parameters":{},"bindings":{"faq":{"type":"faq","records":"FaqEntry@1/public","cardinality":"many","required":true}},
             "demo":{"inputs":{},"rows":{"faq":[{$row}]}}}
            """.trimIndent(),
        )

    private fun compile(
        operation: DesignOperation,
        origin: BodyOrigin,
        row: String,
    ): Pair<CompileResult, Long> {
        val reader = PagesFixtures.Reader()
        readers.add(reader)
        val presentation = PagesPresentations.productionDefault(null)
        val context = PagesFixtures.context(operation, origin, reader = reader, presentation = presentation)
        val result = Pages.compiler().compile(body(row), context)
        return result to presentation.core.formatCalls.get()
    }

    private fun observation(
        result: CompileResult,
        calls: Long,
    ): String {
        val paths =
            when (result) {
                is CompileResult.Invalid -> result.issues.map { it.path }
                is CompileResult.Incompatible -> result.issues.map { it.path }
                else -> emptyList()
            }
        return "${result::class.simpleName} ${result.status} ${result.code} $paths formatted=${calls > 0}"
    }

    @Test
    fun `public sample compiles in every context and renders its question`() {
        DesignOperation.entries.toSet() shouldBe operations.toSet()
        val results =
            operations.flatMap { operation ->
                BodyOrigin.entries.map { origin ->
                    val (result, calls) = compile(operation, origin, publicRow)
                    "$operation $origin public" to (observation(result, calls) to result)
                }
            }
        val expected = operations.flatMap { listOf("$it SUBMITTED public", "$it STORED public") }
        results.map { (key, pair) -> "$key ${pair.first}" } shouldBe expected.map { "$it Compiled 200 null [] formatted=true" }
        val saved = results.single { it.first == "SAVE SUBMITTED public" }.second.second as CompileResult.Compiled
        val document =
            Pages.sampleRenderer().render(
                saved.design,
                englishSite,
                null,
                1,
                RenderRequest.MAX_RESPONSE_BYTES,
            ) as SampleResult.Document
        document.status shouldBe 200
        document.text shouldContain "Sample question"
        noExecutions()
    }

    @Test
    fun `submitted samples reject editor and slug keys before formatting`() {
        refused(BodyOrigin.SUBMITTED, "Invalid 400 page.invalid_design [/demo/rows/faq/0] formatted=false")
    }

    @Test
    fun `stored samples reject editor and slug keys before formatting`() {
        refused(BodyOrigin.STORED, "Incompatible 409 page.incompatible [/demo/rows/faq/0] formatted=false")
    }

    private fun refused(
        origin: BodyOrigin,
        expected: String,
    ) {
        val diagnostics = mutableListOf<DesignIssue>()
        val actual =
            operations.flatMap { operation ->
                extraKeys.map { (key, marker) ->
                    val (result, calls) = compile(operation, origin, """$publicRow,"$key":"$marker"""")
                    if (result is CompileResult.Invalid) diagnostics.addAll(result.issues)
                    if (result is CompileResult.Incompatible) diagnostics.addAll(result.issues)
                    "$operation $origin $key ${observation(result, calls)}"
                }
            }
        actual shouldBe operations.flatMap { listOf("$it $origin editor_note $expected", "$it $origin \$slug $expected") }
        diagnostics.forEach { issue ->
            issue.message.isNotEmpty() shouldBe true
            listOf(issue.path, issue.code, issue.message, issue.instance.orEmpty()).forEach(::checkMarkers)
        }
        noExecutions()
    }

    private fun checkMarkers(value: String) {
        value shouldNotContain note
        value shouldNotContain slug
    }

    private fun noExecutions() {
        readers.forEach { it.executions.get() shouldBe 0 }
    }

    @Test
    fun `live rows allow the record slug and reject editor keys in both variants and sizes`() {
        val (compiled, _) = compile(DesignOperation.SAVE, BodyOrigin.SUBMITTED, publicRow)
        val plan = requireNotNull((compiled as CompileResult.Compiled).plan)
        val control =
            mapOf(
                "question" to PagesValue.Text("Live question"),
                "answer" to PagesValue.Text("Answer"),
                "\$slug" to PagesValue.Text(slug),
            )
        val hostile = control + ("editor_note" to PagesValue.Text(note))
        val refusals = mutableListOf<RenderResult.ValueRejected>()
        val actual = mutableListOf<String>()
        val expected = mutableListOf<String>()

        fun observe(
            variant: RenderVariant,
            instance: String?,
        ) {
            val request = request(plan, variant, instance)
            for ((key, row) in listOf("control" to control, "editor" to hostile)) {
                val values = mapOf("faq" to BindingValues.Rows(listOf(row), hasNext = false))
                val result = Pages.renderer().render(request.copy(values = values))
                if (result is RenderResult.ValueRejected) refusals.add(result)
                actual.add("$variant $instance $key ${describe(result, variant)}")
            }
            expected.add("$variant $instance control Html question and destination correct")
            expected.add("$variant $instance editor ValueRejected /values/faq/0")
        }

        for (variant in RenderVariant.entries) {
            observe(variant, null)
            observe(variant, "entries")
        }
        actual shouldBe expected
        refusals.forEach {
            it.message.isNotEmpty() shouldBe true
            it.path shouldNotContain note
            it.message shouldNotContain note
        }
        noExecutions()
    }

    private fun describe(
        result: RenderResult,
        variant: RenderVariant,
    ): String =
        when {
            result is RenderResult.ValueRejected -> "ValueRejected ${result.path}"
            result !is RenderResult.Html -> result.toString()
            "Live question" !in result.text -> "missing question"
            variant == RenderVariant.CUSTOMER && "href=\"/questions/$slug\"" !in result.text -> "missing link"
            else -> "Html question and destination correct"
        }

    private fun request(
        plan: RenderPlan,
        variant: RenderVariant,
        instance: String?,
    ): RenderRequest {
        val scope = "/preview/faq/hash"
        val preview = variant == RenderVariant.PREVIEW
        val base = if (preview) scope else "/_pages"
        val url = if (preview) runtime.previewPath(base) else runtime.path()
        val navigation = PageNavigation("faq", 1, if (preview) scope else "/questions", assetBase = base)
        return RenderRequest(plan, emptyMap(), RenderAssets(null, null, url), englishSite, navigation, variant, instance, "fp")
    }
}

package co.datapipelines.web.ui

import co.datapipelines.pipeline.PipelineErrorCodes
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.jsoup.Jsoup
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.mock.web.MockServletContext
import org.thymeleaf.context.WebContext
import org.thymeleaf.spring6.SpringTemplateEngine
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver
import org.thymeleaf.web.servlet.JakartaServletWebApplication
import java.lang.reflect.Modifier

/**
 * The promotion page's toast bin (#523 §F): every outcome of a press renders from the TAKEN entry — the `result` model
 * attribute the controller sets from [PromotionRunFlash.take] — and never from `ok`/`error`. Cases for the full refusal codes
 * the sender can refuse with before the first push, the three run states, and the two keys the query string alone may
 * render (`nothing_selected`, `session_required`).
 *
 * Thymeleaf, no Spring context — the [PromotionSetsRenderTest] harness shape. Rendering the real template is the point:
 * a fragment argument the restricted mode refuses, or a quote that ends a SpEL literal, is a render-time 500 no
 * controller test can see (#791's first browser run met one).
 */
class PromotionErrorFlashRenderTest {
    @Test
    fun `each existing promotion refusal keeps its exact danger toast`() {
        val sentences =
            mapOf(
                "pipeline.promotion.steps_unsupported" to
                    "The promotion target is an older version that does not accept promotion in steps. " +
                    "Upgrade the target to this version, then press Promote again.",
                "pipeline.promotion.plan_limit_exceeded" to
                    "Planning was not completed and nothing was sent: the plan is over one of this server’s limits. " +
                    "The result below names the limit and the ways on.",
                "pipeline.promotion.cannot_be_ordered" to
                    "Nothing was sent: the selected objects use each other in a way that cannot be put in an order. " +
                    "The result below lists them.",
                "pipeline.promotion.name_held" to
                    "Nothing was sent: the target holds one of these names under another object. The result below lists them.",
                "pipeline.promotion.pin_name_unknown" to
                    "Nothing was sent: an object uses a name the target knows under another object. The result below lists them.",
                "pipeline.promotion.target_is_authoring" to
                    "The target has authoring enabled and does not accept promoted content. Set authoring-enabled=false there.",
                "pipeline.promotion.target_unreachable" to
                    "The target did not answer. Check that it is running and that the base URL is right.",
                "auth.promotion.key_invalid" to
                    "The target refused this deployment’s promotion key. The same secret must be set on both sides.",
                "pipeline.promotion.not_newer" to
                    "The target already serves that version. Nothing changed here since the last promotion.",
                "pipeline.promotion.not_released" to
                    "One of the selected objects has no released version. Drafts are never promoted — release it first.",
                "pipeline.promotion.missing_datasources" to
                    "The target has no datasource by one of the names these objects reference. Register it there — with the " +
                    "target’s own credentials — and try again.",
                "pipeline.promotion.lake_table_unavailable" to
                    "The target cannot serve a lake table these objects read: the table is not registered there, or its name " +
                    "is written without a namespace and cannot be resolved there. Register the table on the target, or release " +
                    "a version that writes the namespace.",
                "workspace.not_found" to WORKSPACE_SENTENCE,
            )
        sentences.forEach { (code, expected) ->
            withClue(code) {
                val rendered = renderResult(refusal(code))
                toastBody(rendered) shouldBe expected
                rendered shouldContain "Nothing was promoted"
                rendered shouldContain """data-state="refused""""
            }
        }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "pipeline.execution.not_found",
            "template.not_found",
            "parameter.not_found",
            "visualization.not_found",
            "dashboard.not_found",
            "endpoint.not_found",
        ],
    )
    fun `a family absence has the object sentence`(code: String) {
        toastBody(renderResult(refusal(code))) shouldBe OBJECT_SENTENCE
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "template.version.not_released",
            "pipeline.version.not_released",
            "endpoint.version.not_released",
            "parameter.version.not_released",
            "visualization.version.not_released",
            "dashboard.version.not_released",
            "lake.definition.not_released",
            "datasource.not_found",
            "request.body_too_large",
        ],
    )
    fun `an unrelated refusal keeps its own message`(code: String) {
        toastBody(renderResult(refusal(code))) shouldBe REFUSAL_MESSAGE
    }

    @Test
    fun `the refusal sentence map contains nineteen catalogued codes`() {
        val keys = PromotionResultView.REFUSAL_SENTENCES.keys
        val catalog = cataloguedCodes()
        println("Refusal sentence keys: ${keys.size}, catalogued codes: ${catalog.size}")
        keys.size shouldBe 19
        (catalog.size > keys.size) shouldBe true
        (keys - catalog) shouldBe emptySet()
    }

    @Test
    fun `unmapped codes with a mapped suffix always show their own message`() {
        val sentences = PromotionResultView.REFUSAL_SENTENCES
        val suffixes = sentences.keys.map { it.substringAfterLast('.') }.toSet()
        val collisions = cataloguedCodes().filter { it !in sentences && it.substringAfterLast('.') in suffixes }
        val madeUp = suffixes.map { "zz.unlisted.$it" }
        println("Unmapped codes sharing a suffix: ${collisions.size} catalogued, ${madeUp.size} made up")
        (collisions.size >= 8) shouldBe true
        madeUp.size shouldBe 13
        (collisions + madeUp).forEach { code ->
            withClue(code) {
                val body = toastBody(renderResult(refusal(code)))
                body shouldBe REFUSAL_MESSAGE
                (body in sentences.values) shouldBe false
            }
        }
    }

    @Test
    fun `a refusal key without a sentence shows the refusal's own message - never silence`() {
        val rendered = renderResult(PromotionRunFlash.Content.Refusal("x.y.some_future_code", "What the code says.", emptyMap()))

        rendered shouldContain "Nothing was promoted"
        rendered shouldContain "What the code says."
    }

    @Test
    fun `the three run states each render their own toast`() {
        renderResult(run("completed")) shouldContain "Promoted"
        renderResult(run("completed")) shouldContain
            "1 pipeline(s), 0 template version(s) and 0 parameter set(s) were applied on the target"
        renderResult(run("paused")) shouldContain "Promotion paused"
        renderResult(run("stopped")) shouldContain "Promotion stopped"
    }

    /**
     * #523 r9 §C — a run stopped by a step whose body failed on the SOURCE renders in the existing stopped block: its kind,
     * the source's code, the no-request sentence, the source's message as text (escaped, never markup), the planned
     * object and release; the toast is the stopped one.
     */
    @Test
    fun `a source_failed stopped step renders the source's code, the no-request sentence and its escaped message`() {
        val tree = LinkedHashMap(run("stopped").tree)
        tree["stopped"] =
            mapOf(
                "family" to "pipeline",
                "objects" to listOf(mapOf("id" to "id-2", "name" to "acme/gone", "versions" to listOf(4))),
                "kind" to "source_failed",
                "source_error" to mapOf("code" to "pipeline.execution.not_found", "message" to "Pipeline 'acme/<b>gone</b>@4' not found."),
            )

        val view = PromotionResultView.of(PromotionRunFlash.Content.Run(tree))
        val rendered = render(view)

        view.stopped?.lines shouldBe listOf(PromotionResultView.SOURCE_FAILED, "Pipeline 'acme/<b>gone</b>@4' not found.")
        rendered shouldContain "Promotion stopped"
        rendered shouldContain """data-kind="source_failed""""
        rendered shouldContain "<code>pipeline.execution.not_found</code>"
        rendered shouldContain "No request for this step reached the target."
        rendered shouldContain "acme/&lt;b&gt;gone&lt;/b&gt;@4"
        rendered shouldNotContain "<b>gone</b>"
        rendered shouldContain "acme/gone"
    }

    @Test
    fun `only nothing_selected and session_required render from the query string alone`() {
        render(null, "error" to listOf("nothing_selected")) shouldContain "Select at least one template"
        render(null, "error" to listOf("session_required")) shouldContain "Promoting needs a signed-in session"

        val crafted = render(null, "error" to listOf("body_invalid"))
        crafted shouldContain "data-toast-flash"
        crafted shouldNotContain "Nothing was promoted"
        val ok = render(null, "ok" to listOf("promoted"), "pipelines" to listOf("1"))
        ok shouldNotContain "Promoted"
        ok shouldNotContain "data-promotion-result"
    }

    @Test
    fun `a taken result wins over the query - ok and error never choose the toast`() {
        val rendered = render(PromotionResultView.of(run("stopped")), "ok" to listOf("promoted"), "error" to listOf("nothing_selected"))

        rendered shouldContain "Promotion stopped"
        rendered shouldNotContain "Select at least one"
        COUNT_SUCCESS.findAll(rendered).count() shouldBe 0
    }

    @ParameterizedTest
    @CsvSource(
        value = [
            "endpoint.not_found|not_found|1|2",
            "workspace.not_found|not_found|1|2",
            "|session_required|1|2",
            "|not_found|0|1",
            "|nothing_selected|1|1",
        ],
        delimiter = '|',
    )
    fun `the page owns the danger toast even when the layout recognises its query key`(
        code: String?,
        query: String,
        ownedCount: Int,
        sharedCount: Int,
    ) {
        val result = code?.let { PromotionResultView.of(refusal(it)) }
        val owned = render(result, "error" to listOf(query))
        val shared = render(result, "error" to listOf(query), pageOwnsFlash = false)
        COUNT_DANGER.findAll(shared).count() shouldBe sharedCount
        COUNT_DANGER.findAll(owned).count() shouldBe ownedCount
        owned shouldNotContain "Workspace action refused"
        when (code ?: query) {
            "endpoint.not_found" -> toastBody(owned) shouldBe OBJECT_SENTENCE
            "workspace.not_found" -> toastBody(owned) shouldBe WORKSPACE_SENTENCE
            "session_required" -> toastBody(owned) shouldBe SESSION_SENTENCE
            "nothing_selected" -> toastBody(owned) shouldContain "Select at least one template"
            "not_found" -> owned shouldNotContain "data-promotion-result"
        }
    }

    @Test
    fun `a page that owns its flash also suppresses a layout success toast`() {
        val query = "ok" to listOf("created")
        COUNT_SUCCESS.findAll(render(null, query)).count() shouldBe 0
        COUNT_SUCCESS.findAll(render(null, query, pageOwnsFlash = false)).count() shouldBe 1
    }

    // ------------------------------------------------------------------ harness

    private fun cataloguedCodes(): Set<String> =
        PipelineErrorCodes::class.java.declaredClasses
            .flatMap { group ->
                group.declaredFields
                    .filter { Modifier.isStatic(it.modifiers) && it.type == String::class.java }
                    .map { field -> field.get(null) as String }
            }.toSet()

    private fun refusal(code: String): PromotionRunFlash.Content.Refusal =
        PromotionRunFlash.Content.Refusal(code, REFUSAL_MESSAGE, emptyMap())

    private fun toastBody(rendered: String): String =
        Jsoup
            .parse(rendered)
            .select(".ds-toast.ds-toast-danger .ds-toast-body")
            .single()
            .text()

    private fun run(state: String): PromotionRunFlash.Content.Run =
        PromotionRunFlash.Content.Run(
            linkedMapOf(
                "state" to state,
                "run_id" to "run-1",
                "planned_steps" to 2,
                "planned_releases" to 2,
                "applied" to
                    listOf(
                        mapOf(
                            "family" to "pipeline",
                            "objects" to
                                listOf(
                                    mapOf(
                                        "id" to "id-1",
                                        "name" to "acme/p1",
                                        "versions" to listOf(3),
                                        "object_created" to true,
                                        "serving_version" to null,
                                        "outcomes" to listOf(mapOf("version" to 3, "outcome" to "added")),
                                    ),
                                ),
                        ),
                    ),
                "stopped" to
                    if (state == "stopped") {
                        mapOf(
                            "family" to "dashboard",
                            "objects" to listOf(mapOf("id" to "id-2", "name" to "acme/d", "versions" to listOf(1))),
                            "kind" to "unknown",
                            "reason" to "no_answer",
                        )
                    } else {
                        null
                    },
                "not_attempted" to emptyList<Any>(),
                "remaining_steps" to if (state == "completed") 0 else 1,
            ),
        )

    private fun renderResult(content: PromotionRunFlash.Content): String = render(PromotionResultView.of(content))

    private fun render(
        result: PromotionResultView?,
        vararg parameters: Pair<String, List<String>>,
        pageOwnsFlash: Boolean = true,
    ): String =
        COMMENT
            .replace(
                engine().process(
                    "promotion/index",
                    context(*parameters).apply {
                        if (pageOwnsFlash) setVariable("pageOwnsFlash", true)
                        setVariable("currentPath", "/promotion")
                        setVariable("hasTarget", true)
                        setVariable("targetBaseUrl", "https://prod.example")
                        setVariable("planError", null)
                        setVariable("result", result)
                    },
                ),
                "",
            )

    private fun context(vararg parameters: Pair<String, List<String>>): WebContext {
        val request = MockHttpServletRequest()
        parameters.forEach { (name, values) -> request.addParameter(name, *values.toTypedArray()) }
        return WebContext(
            JakartaServletWebApplication
                .buildApplication(MockServletContext())
                .buildExchange(request, MockHttpServletResponse()),
        )
    }

    private fun engine(): SpringTemplateEngine =
        SpringTemplateEngine().apply {
            setTemplateResolver(
                ClassLoaderTemplateResolver().apply {
                    prefix = "templates/"
                    suffix = ".html"
                    characterEncoding = "UTF-8"
                },
            )
        }

    private companion object {
        const val REFUSAL_MESSAGE = "The refusal’s own message."
        const val WORKSPACE_SENTENCE = "The target has no workspace by this name. Create it there first."
        const val OBJECT_SENTENCE = "A selected object is not available to promote. The result below shows the refusal."
        const val SESSION_SENTENCE =
            "Promoting needs a signed-in session — an API key cannot drive a deployment-to-deployment push."

        val COUNT_DANGER = Regex("""class="ds-toast ds-toast-danger"""")
        val COMMENT = Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL)

        /** A success toast, as the toast partial marks it (`ds-toast-success`). */
        val COUNT_SUCCESS = Regex("ds-toast-success")
    }
}

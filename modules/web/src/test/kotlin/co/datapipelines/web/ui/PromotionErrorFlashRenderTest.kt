package co.datapipelines.web.ui

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.mock.web.MockServletContext
import org.thymeleaf.context.WebContext
import org.thymeleaf.spring6.SpringTemplateEngine
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver
import org.thymeleaf.web.servlet.JakartaServletWebApplication

/**
 * The promotion page's toast bin (#523 §F): every outcome of a press renders from the TAKEN entry — the `result` model
 * attribute the controller sets from [PromotionRunFlash.take] — and never from `ok`/`error`. One case per toast key
 * the sender can refuse with before the first push, the three run states, and the two keys the query string alone may
 * render (`nothing_selected`, `session_required`).
 *
 * Thymeleaf, no Spring context — the [PromotionSetsRenderTest] harness shape. Rendering the real template is the point:
 * a fragment argument the restricted mode refuses, or a quote that ends a SpEL literal, is a render-time 500 no
 * controller test can see (#791's first browser run met one).
 */
class PromotionErrorFlashRenderTest {
    @Test
    fun `each pre-push refusal key renders its danger toast from a taken entry`() {
        val keys =
            mapOf(
                "pipeline.promotion.steps_unsupported" to "does not accept promotion in steps",
                "pipeline.promotion.plan_limit_exceeded" to "Planning was not completed",
                "pipeline.promotion.cannot_be_ordered" to "cannot be put in an order",
                "pipeline.promotion.name_held" to "holds one of these names under another object",
                "pipeline.promotion.pin_name_unknown" to "uses a name the target knows under another object",
                "pipeline.promotion.target_is_authoring" to "authoring enabled",
                "pipeline.promotion.target_unreachable" to "The target did not answer",
                "auth.promotion.key_invalid" to "promotion key",
                "pipeline.version.not_newer" to "already serves that version",
                "pipeline.version.not_released" to "has no released version",
            )
        keys.forEach { (code, words) ->
            val rendered = renderResult(PromotionRunFlash.Content.Refusal(code, "the refusal's own message", emptyMap()))
            rendered shouldContain "Nothing was promoted"
            rendered shouldContain words
            rendered shouldContain """data-state="refused""""
        }
    }

    /** The planner's datasource refusal (r8 D45, base line 55): its own danger sentence, not the refusal's message. */
    @Test
    fun `the missing_datasources refusal renders its own danger sentence from a taken entry`() {
        val rendered =
            renderResult(
                PromotionRunFlash.Content.Refusal("pipeline.promotion.missing_datasources", "the refusal's own message", emptyMap()),
            )

        rendered shouldContain "Nothing was promoted"
        rendered shouldContain "The target has no datasource by one of the names these objects reference."
        rendered shouldContain """data-state="refused""""
        rendered shouldNotContain "the refusal's own message"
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

    // ------------------------------------------------------------------ harness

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
    ): String =
        COMMENT
            .replace(
                engine().process(
                    "promotion/index",
                    context(*parameters).apply {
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
        val COMMENT = Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL)

        /** A success toast, as the toast partial marks it (`ds-toast-success`). */
        val COUNT_SUCCESS = Regex("ds-toast-success")
    }
}

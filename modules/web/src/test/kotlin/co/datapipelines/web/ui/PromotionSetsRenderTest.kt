package co.datapipelines.web.ui

import co.datapipelines.web.pipelines.PromotionService
import io.kotest.assertions.assertSoftly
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
 * The promotion page's parameter-set rows (#313, ui-screens §4.17) — Thymeleaf, no Spring
 * context, the [PipelineLifecycleDialogRenderTest] harness shape.
 *
 * This arm lives beside [RoleVisibilityRenderTest] rather than in it because that class sits
 * at detekt's LargeClass ceiling (the same reason the discard dialog's schedules arm moved to
 * its dialog's render test); the role question it answers is the same one — the sets table
 * rides the SAME guard as the pipelines table, and the reader gets the rows with no control.
 */
class PromotionSetsRenderTest {
    /**
     * #313 — the page's parameter-set rows (the record's §8.3). A promoter gets
     * `name="parameter_set"` checkboxes inside the form; a reader gets the same rows
     * read-only, no input anywhere. When the plan carries no set candidates, no sets table
     * renders for either role.
     */
    @Test
    fun `the parameter-set table renders inside the same role guard as the pipelines table`() {
        val promoter = render { promotionModel() }
        promoter shouldContain "name=\"parameter_set\""
        promoter shouldContain "acme/sales/region_filters"

        // The sets table is inside the form: a reader's main never carries an input and the
        // read-only sets table carries the rows instead.
        val author =
            render {
                promotionModel()
                withRoles(canPromote = false, canAdminWorkspace = false, isSuperAdmin = false, roleLabel = "author")
            }
        val authorMain = author.substringAfter("<main").substringBefore("</main>")
        authorMain shouldNotContain "name=\"parameter_set\""
        authorMain shouldNotContain "<form"
        authorMain shouldContain "acme/sales/region_filters"

        // An empty set list renders no sets table, either arm.
        render { promotionModel(sets = emptyList()) } shouldNotContain "Parameter sets</h2>"
        render {
            promotionModel(sets = emptyList())
            withRoles(canPromote = false, canAdminWorkspace = false, isSuperAdmin = false, roleLabel = "author")
        } shouldNotContain "Parameter sets</h2>"
    }

    // ------------------------------------------------------------------ #523 §F

    @Test
    fun `five tables - the template rows render for a promoter in the form and read-only for an author`() {
        val promoter = render { promotionModel(templates = TEMPLATE_CANDIDATES) }
        promoter shouldContain "name=\"template\""
        promoter shouldContain "data-promotion-templates=\"send\""
        promoter shouldContain "acme/sql/daily_rollup"

        val author =
            render {
                promotionModel(templates = TEMPLATE_CANDIDATES)
                withRoles(canPromote = false, canAdminWorkspace = false, isSuperAdmin = false, roleLabel = "author")
            }
        val authorMain = author.substringAfter("<main").substringBefore("</main>")
        authorMain shouldNotContain "<form"
        authorMain shouldContain "data-promotion-plan-templates=\"read-only\""
        authorMain shouldContain "acme/sql/daily_rollup"
    }

    @Test
    fun `a workspace whose only candidate is a template - the form for a promoter, the table for an author, no empty state`() {
        val promoter = render { promotionModel(sets = emptyList(), pipelines = emptyList(), templates = TEMPLATE_CANDIDATES) }
        promoter shouldContain "<form"
        promoter shouldNotContain "Nothing to promote"

        val author =
            render {
                promotionModel(sets = emptyList(), pipelines = emptyList(), templates = TEMPLATE_CANDIDATES)
                withRoles(canPromote = false, canAdminWorkspace = false, isSuperAdmin = false, roleLabel = "author")
            }
        author shouldContain "data-promotion-plan-templates=\"read-only\""
        author shouldNotContain "Nothing to promote"
    }

    @Test
    fun `the steps note is word for word beside the Promote button and nowhere else, and no object is sent by itself`() {
        val promoter = render { promotionModel() }
        promoter shouldContain """data-promotion-steps-note>$STEPS_NOTE</span>"""
        promoter shouldNotContain "sent by itself"
        promoter shouldNotContain "whole batch or none"

        val author =
            render {
                promotionModel()
                withRoles(canPromote = false, canAdminWorkspace = false, isSuperAdmin = false, roleLabel = "author")
            }
        author shouldNotContain "data-promotion-steps-note"
        render { promotionModel(sets = emptyList(), pipelines = emptyList()) } shouldNotContain "data-promotion-steps-note"
    }

    @Test
    fun `the API line shows with rows and with an empty level-1 listing`() {
        render { promotionModel() } shouldContain API_NOTE
        val empty = render { promotionModel(sets = emptyList(), pipelines = emptyList()) }
        empty shouldContain API_NOTE
        empty shouldContain "Nothing in this workspace is newer than what the target stores."
    }

    @Test
    fun `a block per state with its markers - applied, stopped, not attempted, paused, refused`() {
        val stopped = render { promotionModel(result = result(STOPPED_UNKNOWN)) }
        stopped shouldContain """data-promotion-result data-state="stopped""""
        stopped shouldContain """data-promotion-step="applied""""
        stopped shouldContain """data-promotion-step="stopped""""
        stopped shouldContain """data-promotion-step="not-attempted""""
        stopped shouldContain "unknown: the target may or may not have saved it; press Promote again"
        stopped shouldContain "if this step is unknown again and still listed, it takes longer than this server waits"
        stopped shouldContain "still serves version 2; switch on the target when ready"
        stopped shouldContain "data-promotion-object"

        val paused = render { promotionModel(result = result(PAUSED)) }
        paused shouldContain """data-state="paused""""
        paused shouldContain "step(s) remain: press Promote again."

        val refused =
            render {
                promotionModel(
                    result =
                        PromotionResultView.of(
                            PromotionRunFlash.Content.Refusal(
                                "pipeline.promotion.name_held",
                                "held there",
                                mapOf(
                                    "total" to 2,
                                    "offenders" to
                                        listOf(
                                            mapOf("family" to "pipeline", "name" to "acme/a", "code" to "pipeline.promotion.name_held"),
                                            mapOf("family" to "pipeline", "name" to "acme/b", "code" to "pipeline.promotion.name_held"),
                                        ),
                                ),
                            ),
                        ),
                )
            }
        refused shouldContain """data-state="refused""""
        refused shouldContain "pipeline acme/a: pipeline.promotion.name_held"
        refused shouldContain "2</span> in all."
    }

    @Test
    fun `a completed block shows on an empty listing and on a listing that cannot be computed`() {
        render { promotionModel(sets = emptyList(), pipelines = emptyList(), result = result(COMPLETED)) } shouldContain
            """data-state="completed""""
        render {
            promotionModel(result = result(COMPLETED))
            setVariable("plan", null)
            setVariable("planError", "pipeline.promotion.target_unreachable")
        } shouldContain """data-state="completed""""
    }

    @Test
    fun `a name holding a tag, an ampersand and a quote is escaped`() {
        val rendered = render { promotionModel(result = result(COMPLETED, name = "acme/<b>&\"q")) }
        rendered shouldContain "acme/&lt;b&gt;&amp;&quot;q"
        rendered shouldNotContain "acme/<b>"
    }

    @Test
    fun `stopped and paused with lake warnings - the state's toast plus the sentence, the row under its step, no success`() {
        // Soft, both states in one block: a wrong toast is reported with the no-success clues, never hidden behind the title.
        assertSoftly {
            listOf(STOPPED_UNKNOWN to "Promotion stopped", PAUSED to "Promotion paused").forEach { (state, title) ->
                val rendered = render { promotionModel(result = result(state, lakeTotal = 1, lakeRows = 1)) }
                rendered shouldContain title
                rendered shouldContain " 1 lake table name(s) in the steps already sent resolve to a different table on the target; " +
                    "the result below lists 1 of them."
                rendered.substringAfter("""data-promotion-step="applied"""").substringBefore("data-promotion-step=") shouldContain
                    "events in acme/p1 v3"
                rendered shouldNotContain "Promoted with warnings"
                rendered shouldNotContain "ds-toast-success"
            }
        }
    }

    @Test
    fun `the cut list - total 51 with 50 rows - the sentence carries both, 50 rows under the step, never complete`() {
        listOf(STOPPED_UNKNOWN, PAUSED).forEach { state ->
            val rendered = render { promotionModel(result = result(state, lakeTotal = 51, lakeRows = 50)) }
            rendered shouldContain " 51 lake table name(s) in the steps already sent resolve to a different table on the target; " +
                "the result below lists 50 of them."
            val step = rendered.substringAfter("data-promotion-lake-warnings").substringBefore("</ul>")
            Regex("<li>").findAll(step).count() shouldBe 50
            rendered shouldContain "51 in all; 50 listed"
            rendered shouldNotContain "lists them"
        }
    }

    @Test
    fun `a completed run with the same step - #791's toast exactly, and no success toast`() {
        val rendered = render { promotionModel(result = result(COMPLETED, lakeTotal = 51, lakeRows = 50)) }
        rendered shouldContain "Promoted with warnings"
        rendered shouldContain "51 lake table name(s) resolve to a different table on the target: events in acme/p1 v3"
        rendered shouldContain "This deployment’s log lists 50 of them (pipeline.promotion.lake_warnings)."
        rendered shouldNotContain "ds-toast-success"
    }

    // ------------------------------------------------------------------ harness

    private fun render(fill: WebContext.() -> Unit): String =
        COMMENT.replace(engine().process("promotion/index", context().apply(fill)), "")

    private fun context(): WebContext =
        WebContext(
            JakartaServletWebApplication
                .buildApplication(MockServletContext())
                .buildExchange(MockHttpServletRequest(), MockHttpServletResponse()),
        ).withRoles()

    private fun WebContext.promotionModel(
        sets: List<PromotionService.Candidate> = PROMOTION_SET_CANDIDATES,
        pipelines: List<PromotionService.Candidate> = PIPELINE_CANDIDATES,
        templates: List<PromotionService.Candidate> = emptyList(),
        result: PromotionResultView? = null,
    ) {
        setVariable("currentPath", "/promotion")
        setVariable("hasTarget", true)
        setVariable("targetBaseUrl", "https://prod.example")
        setVariable("plan", promotionPlan(sets, pipelines, templates))
        setVariable("result", result)
    }

    /** A held run's block: one applied pipeline step (its object existed: serving 2), and per [state] what followed. */
    @Suppress("LongMethod") // one literal tree, the shape PromotionRun.asTree builds
    private fun result(
        state: String,
        name: String = "acme/p1",
        lakeTotal: Int = 0,
        lakeRows: Int = 0,
    ): PromotionResultView {
        val row =
            mapOf(
                "family" to "pipeline",
                "name" to "acme/p1",
                "version" to 3,
                "node_id" to "read",
                "selector" to null,
                "datasource" to "lake_main",
                "written" to mapOf("catalog" to null, "schema" to null, "table" to "events"),
                "sender" to mapOf("namespace" to listOf("north"), "table" to "events"),
                "target" to mapOf("namespace" to listOf("south"), "table" to "events"),
            )
        val applied =
            linkedMapOf<String, Any?>(
                "family" to "pipeline",
                "objects" to
                    listOf(
                        mapOf(
                            "id" to "id-1",
                            "name" to name,
                            "versions" to listOf(3),
                            "object_created" to false,
                            "serving_version" to 2,
                            "outcomes" to listOf(mapOf("version" to 3, "outcome" to "added")),
                        ),
                    ),
            )
        if (lakeTotal > 0) applied["lake_warnings"] = mapOf("compared" to true, "total" to lakeTotal, "rows" to List(lakeRows) { row })
        val dashboardStep =
            mapOf(
                "family" to "dashboard",
                "objects" to listOf(mapOf("id" to "id-2", "name" to "acme/d", "versions" to listOf(1))),
            )
        val tree =
            linkedMapOf(
                "state" to if (state == STOPPED_UNKNOWN) "stopped" else state,
                "run_id" to "run-1",
                "planned_steps" to 3,
                "planned_releases" to 3,
                "applied" to listOf(applied),
                "stopped" to if (state == STOPPED_UNKNOWN) dashboardStep + mapOf("kind" to "unknown", "reason" to "no_answer") else null,
                "not_attempted" to if (state == COMPLETED) emptyList() else listOf(dashboardStep + mapOf("family" to "dashboard")),
                "remaining_steps" to if (state == COMPLETED) 0 else 2,
            )
        return PromotionResultView.of(PromotionRunFlash.Content.Run(tree))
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

        /** The promotion plan the screen reads (055, `PromotionService.Plan`) — the real type. */
        fun promotionPlan(
            sets: List<PromotionService.Candidate>,
            pipelines: List<PromotionService.Candidate> = PIPELINE_CANDIDATES,
            templates: List<PromotionService.Candidate> = emptyList(),
        ) = PromotionService.Plan(
            targetBaseUrl = "https://prod.example",
            targetDeployment = "prod",
            targetAuthoringEnabled = false,
            workspace = "acme",
            promotable = pipelines,
            promotableParameterSets = sets,
            promotableVisualizations = emptyList(),
            promotableDashboards = emptyList(),
            examined = 4,
            promotableTemplates = templates,
        )

        val PIPELINE_CANDIDATES =
            listOf(
                PromotionService.Candidate(
                    name = "nyc/mobility/revenue_by_borough",
                    displayName = "Revenue by borough",
                    localVersion = 2,
                    targetVersion = 1,
                ),
            )

        /** #523 — one promotable template row. */
        val TEMPLATE_CANDIDATES =
            listOf(PromotionService.Candidate("acme/sql/daily_rollup", "Daily rollup", 4, 3))

        const val COMPLETED = "completed"
        const val PAUSED = "paused"
        const val STOPPED_UNKNOWN = "stopped-unknown"

        /** §F's sentence beside the Promote button (brief), word for word. */
        const val STEPS_NOTE =
            "Objects are sent one step at a time, each after the objects it uses. A step is one object; objects whose " +
                "releases need each other travel together in one step. If a step cannot be saved, nothing of that step is " +
                "stored, the steps already saved stay on the target, and the rest is not sent."

        /** R2a's words exactly. */
        const val API_NOTE = "APIs are not listed: this target does not accept API promotion yet"

        /** #313 — the page's set rows: one promotable constants-only set. */
        val PROMOTION_SET_CANDIDATES =
            listOf(
                PromotionService.Candidate(
                    name = "acme/sales/region_filters",
                    displayName = "Region filters",
                    localVersion = 4,
                    targetVersion = 3,
                ),
            )
    }
}

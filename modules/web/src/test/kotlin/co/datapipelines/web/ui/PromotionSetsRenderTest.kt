package co.datapipelines.web.ui

import co.datapipelines.application.endpoints.ApiRoute
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.pipeline.PipelineJson
import co.datapipelines.web.pipelines.PlannedObject
import co.datapipelines.web.pipelines.PlannedRelease
import co.datapipelines.web.pipelines.PlannedStep
import co.datapipelines.web.pipelines.PromotionPlan
import co.datapipelines.web.pipelines.PromotionRunner
import co.datapipelines.web.pipelines.PromotionService
import co.datapipelines.web.pipelines.PromotionTargetClient
import co.datapipelines.web.pipelines.PromotionWire
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.mock.web.MockHttpSession
import org.springframework.mock.web.MockServletContext
import org.thymeleaf.context.WebContext
import org.thymeleaf.spring6.SpringTemplateEngine
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver
import org.thymeleaf.web.servlet.JakartaServletWebApplication
import java.time.Duration
import java.util.UUID

/**
 * The promotion page's parameter-set rows (#313, ui-screens §4.17) — Thymeleaf, no Spring
 * context, the [PipelineLifecycleDialogRenderTest] harness shape.
 *
 * This arm lives beside [RoleVisibilityRenderTest] rather than in it because that class sits
 * at detekt's LargeClass ceiling (the same reason the discard dialog's schedules arm moved to
 * its dialog's render test); the role question it answers is the same one — the sets table
 * rides the SAME guard as the pipelines table, and the reader gets the rows with no control.
 */
@Suppress("LargeClass") // one page's render cases; #792's refused-block lines sit beside #523's they extend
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

    // ------------------------------------------------------------------ #792: the lake lines of a refused press

    @Test
    fun `792 - two lake offenders - two marked lines with their exact texts, in order`() {
        val offenders = listOf(lake("lake_main", "north.trips", "absent"), lake("lake_file", "orders", "unresolved"))
        val rendered = render { promotionModel(result = lakeRefusal(offenders)) }

        LAKE_LINE.findAll(rendered).map { it.groupValues[1] }.toList() shouldBe
            listOf("lake_main: north.trips (absent)", "lake_file: orders (unresolved)")
        rendered shouldContain "pipeline acme/p: pipeline.promotion.lake_table_unavailable"
    }

    @Test
    fun `792 - 51 and 501 lake offenders - every line written, the last with its own text, and the total`() {
        listOf(51, 501).forEach { n ->
            withClue("$n offenders") {
                val rendered = render { promotionModel(result = lakeRefusal((1..n).map { lake("lake_main", "lk.t$it", "absent") })) }

                val lines = LAKE_LINE.findAll(rendered).map { it.groupValues[1] }.toList()
                lines.size shouldBe n
                lines.last() shouldBe "lake_main: lk.t$n (absent)"
                rendered shouldContain "$n</span> in all."
            }
        }
    }

    @Test
    fun `792 - a table name holding markup is shown as text, and two equal lines are two`() {
        val name = "<b>north</b>.a&b"
        val twice = listOf(lake("lake_main", name, "absent"), lake("lake_main", name, "absent"))
        val rendered = render { promotionModel(result = lakeRefusal(twice)) }

        rendered shouldContain "lake_main: &lt;b&gt;north&lt;/b&gt;.a&amp;b (absent)"
        rendered shouldNotContain "<b>north</b>"
        LAKE_LINE.findAll(rendered).count() shouldBe 2
    }

    @Test
    fun `792 - a refusal of another category has no lake line, and a lake offender without a state has its base line only`() {
        val other =
            render {
                promotionModel(
                    result =
                        PromotionResultView.of(
                            PromotionRunFlash.Content.Refusal(
                                "pipeline.promotion.missing_datasources",
                                "missing",
                                mapOf(
                                    "total" to 1,
                                    "offenders" to
                                        listOf(
                                            mapOf(
                                                "category" to "missing_datasources",
                                                "family" to "pipeline",
                                                "name" to "acme/a",
                                                "code" to "pipeline.promotion.missing_datasources",
                                                "details" to mapOf("datasource" to "pg", "table" to "t", "state" to "absent"),
                                            ),
                                        ),
                                ),
                            ),
                        ),
                )
            }
        val stateless =
            lake("lake_main", "north.trips", "absent") + ("details" to mapOf("datasource" to "lake_main", "table" to "north.trips"))
        val partial = render { promotionModel(result = lakeRefusal(listOf(stateless))) }

        other shouldNotContain "data-promotion-lake-table"
        other shouldContain "<li>pipeline acme/a: pipeline.promotion.missing_datasources</li>"
        partial shouldNotContain "data-promotion-lake-table"
        partial shouldContain "<li>pipeline acme/p: pipeline.promotion.lake_table_unavailable</li>"
    }

    @Test
    fun `792 - a relayed refusal's markup is text, the lake toast is #791's sentence, a code without a sentence shows its message`() {
        val relayed =
            render {
                promotionModel(
                    result =
                        PromotionResultView.of(
                            PromotionRunFlash.Content.Refusal(
                                "workspace.not_found",
                                "The promotion target refused: Workspace '<i>w</i>' not found.",
                                mapOf("target" to "https://prod.example", "target_status" to 404),
                            ),
                        ),
                )
            }
        val lakeView = lakeRefusal(listOf(lake("lake_main", "north.trips", "absent")))
        val tooLarge = PromotionResultView.of(PromotionRunFlash.Content.Refusal("request.body_too_large", "too large for prod", emptyMap()))

        relayed shouldContain "The promotion target refused: Workspace &#39;&lt;i&gt;w&lt;/i&gt;&#39; not found."
        relayed shouldNotContain "<i>w</i>"
        lakeView.toast.message shouldBe LAKE_SENTENCE
        render { promotionModel(result = lakeView) } shouldContain LAKE_SENTENCE
        tooLarge.toast.message shouldBe "too large for prod"
    }

    /** The REAL holder: a refusal of 501 lake offenders is held and taken back whole, the last equal to the one sent. */
    @Test
    fun `792 - the holder keeps a refusal of 501 lake offenders whole`() {
        val flash = PromotionRunFlash()
        val session = MockHttpSession()
        val actor = UUID.randomUUID()
        val workspace = UUID.randomUUID()
        val offenders = (1..501).map { lake("lake_main", "lk.t$it", "absent") }
        val content = PromotionRunFlash.Content.Refusal(LAKE_CODE, "lake", mapOf("total" to 501, "listed" to 501, "offenders" to offenders))

        val token = flash.hold(session, actor, workspace, content)
        val taken = flash.take(session, token, actor, workspace)?.content as PromotionRunFlash.Content.Refusal

        @Suppress("UNCHECKED_CAST")
        val back = taken.details["offenders"] as List<Map<String, Any?>>
        back.size shouldBe 501
        back.last() shouldBe offenders.last()
    }

    /** A held lake refusal of [offenders], `total` and `listed` their count. */
    private fun lakeRefusal(offenders: List<Map<String, Any?>>): PromotionResultView =
        PromotionResultView.of(
            PromotionRunFlash.Content.Refusal(
                LAKE_CODE,
                "The plan reads ${offenders.size} lake table name(s) the target cannot serve.",
                mapOf("total" to offenders.size, "listed" to offenders.size, "offenders" to offenders),
            ),
        )

    /** One lake offender of `acme/p` v3, in #523's member order. */
    private fun lake(
        datasource: String,
        table: String,
        state: String,
    ): Map<String, Any?> =
        linkedMapOf(
            "category" to "lake_table_unavailable",
            "code" to LAKE_CODE,
            "family" to "pipeline",
            "id" to "0b9f6c1e-5a52-4d0e-9a57-3c1f2e8d7a10",
            "name" to "acme/p",
            "version" to 3,
            "details" to linkedMapOf("datasource" to datasource, "table" to table, "state" to state, "node_id" to "read"),
        )

    // ------------------------------------------------------------------ level 2: the APIs

    @Test
    fun `six tables at level 2 - the API rows for a promoter in the form, method and path apart, and read-only for an author`() {
        val promoter = render { promotionModel(endpoints = API_CANDIDATES, level = 2) }
        promoter shouldContain "data-promotion-endpoints=\"send\""
        promoter shouldContain "name=\"endpoint\" value=\"/acme/v1/orders\""
        promoter shouldContain "<code data-promotion-api-method>GET</code>"
        promoter shouldContain "data-promotion-api-path>/acme/v1/orders</span>"

        val author =
            render {
                promotionModel(endpoints = API_CANDIDATES, level = 2)
                withRoles(canPromote = false, canAdminWorkspace = false, isSuperAdmin = false, roleLabel = "author")
            }
        val authorMain = author.substringAfter("<main").substringBefore("</main>")
        authorMain shouldNotContain "<form"
        authorMain shouldContain "data-promotion-plan-endpoints=\"read-only\""
    }

    @Test
    fun `a workspace whose only candidate is an API - the form for a promoter, the table for an author, no empty state`() {
        val promoter = render { promotionModel(sets = emptyList(), pipelines = emptyList(), endpoints = API_CANDIDATES, level = 2) }
        promoter shouldContain "<form"
        promoter shouldNotContain "Nothing to promote"
        val author =
            render {
                promotionModel(sets = emptyList(), pipelines = emptyList(), endpoints = API_CANDIDATES, level = 2)
                withRoles(canPromote = false, canAdminWorkspace = false, isSuperAdmin = false, roleLabel = "author")
            }
        author shouldContain "data-promotion-plan-endpoints=\"read-only\""
        author shouldNotContain "Nothing to promote"
    }

    @Test
    fun `two plans that differ in the level alone - level 1 has the line and no APIs table, level 2 has neither`() {
        val one = render { promotionModel(sets = emptyList(), pipelines = emptyList(), level = 1) }
        val two = render { promotionModel(sets = emptyList(), pipelines = emptyList(), level = 2) }
        one shouldContain API_NOTE
        one shouldNotContain "data-promotion-endpoints"
        two shouldNotContain API_NOTE
        two shouldNotContain "data-promotion-endpoints"
        withClue("the line and the table never show together") {
            render { promotionModel(endpoints = API_CANDIDATES, level = 2) } shouldNotContain API_NOTE
            render { promotionModel(endpoints = API_CANDIDATES, level = 1) } shouldNotContain "data-promotion-endpoints"
        }
    }

    @Test
    fun `a created API shows exactly one key sentence, the whole text of its element, one per row of the table`() {
        val cases =
            listOf(
                Triple("/acme/v1/orders", 1 to 1, "callable" to "1 key there can call this API now"),
                Triple("/acme/v1/orders", 3 to 2, "callable" to "3 keys there can call this API now"),
                Triple("/acme/v1/{region}", 1 to 1, "callable" to "1 key there can call at least one of its paths now"),
                Triple("/acme/v1/{region}", 3 to 1, "callable" to "3 keys there can call at least one of its paths now"),
                Triple("/acme/v1/orders", 0 to 0, "unbound" to PromotionApiObject.UNBOUND),
                Triple("/acme/v1/orders", 0 to 2, "no-live-key" to PromotionApiObject.NO_LIVE_KEY),
            )
        assertSoftly {
            cases.forEach { (path, numbers, expected) ->
                val rendered = render { promotionModel(result = apiResult(listOf(created(path, path, numbers)))) }
                val elements = KEY_SENTENCE.findAll(rendered).map { it.groupValues[1] to it.groupValues[2] }.toList()
                withClue("$path $numbers") { elements shouldBe listOf(expected) }
                rendered shouldNotContain KEY_FIRST
            }
        }
    }

    /**
     * THE RUNNER'S OWN TREE, not typed by hand: [PromotionRunner] over a one-API plan whose push answers a created GET
     * route with 3 and 1, its `asTree()` handed to the page's builder as a press hands it.
     */
    @Test
    fun `the runner's own tree of a created GET route - GET, the path, each version added, created and the sentence in its element`() {
        val path = "/acme/v1/orders"
        val releases = listOf(1, 2).map { PlannedRelease(path, it, "h-$it", path, emptyList()) }
        val plan = PromotionPlan(listOf(PlannedStep(FamilyKey.API_ENDPOINT, listOf(PlannedObject(path, path)), releases)))
        val answer = PipelineJson.objectMapper().readValue(RUNNER_ANSWER, PromotionWire.Applied::class.java)
        val run =
            PromotionRunner().run(plan, "run-1", Deadline.after(Duration.ofSeconds(45))) { PromotionTargetClient.Pushed.Applied(answer) }
        val rendered = render { promotionModel(result = PromotionResultView.of(PromotionRunFlash.Content.Run(run.asTree()))) }
        val element = OBJECT_ELEMENT.findAll(rendered).single().groupValues[1]
        val text = SPACES.replace(TAG.replace(element, " "), " ").trim()
        assertSoftly {
            withClue("the element's text, each tag a space: $element") {
                text shouldBe "GET $path created v 1 added v 2 added 3 keys there can call this API now"
            }
            withClue("the sentence, whole, in that element") {
                KEY_SENTENCE.findAll(element).map { it.groupValues[1] to it.groupValues[2] }.toList() shouldBe
                    listOf("callable" to "3 keys there can call this API now")
            }
            ROUTE.findAll(element).map { it.groupValues[1] to it.groupValues[2] }.toList() shouldBe listOf("GET" to path)
            rendered shouldNotContain KEY_FIRST
        }
    }

    @Test
    fun `a created POST route at 0 and 0 shows the unbound sentence, an existing API shows R6 and no key element`() {
        val post = render { promotionModel(result = apiResult(listOf(created("POST /acme/v1/writes", "POST /acme/v1/writes", 0 to 0)))) }
        KEY_SENTENCE.findAll(post).map { it.groupValues[1] }.toList() shouldBe listOf("unbound")
        post shouldContain "<code data-promotion-api-method>POST</code>"
        val existing = render { promotionModel(result = apiResult(listOf(existed("/acme/v1/orders")))) }
        existing shouldNotContain "data-promotion-api-keys"
        existing shouldContain "still serves version 1; switch on the target when ready"
        post shouldNotContain KEY_FIRST
        existing shouldNotContain KEY_FIRST
    }

    @Test
    fun `the held order is kept - a created GET of b then a created POST of a, each method and path in its own element`() {
        val rendered =
            render {
                val held = listOf(created("/b/v1/x", "/b/v1/x", 0 to 0), created("POST /a/v1/x", "POST /a/v1/x", 0 to 0))
                promotionModel(result = apiResult(held))
            }
        val shown = ROUTE.findAll(rendered).map { it.groupValues[1] to it.groupValues[2] }.toList()
        shown shouldBe listOf("GET" to "/b/v1/x", "POST" to "/a/v1/x")
        rendered shouldNotContain KEY_FIRST
    }

    /**
     * #523's group as its runner holds it — ONE pipeline step of two object rows, B and then A — then a created API: three
     * object elements in that order, B's, A's, the API's; the first two exactly as the same group renders with no API step.
     */
    @Test
    fun `#523's group of B then A, then a created API - three object elements in that order, the group's two as without the API`() {
        val group =
            mapOf(
                "family" to "pipeline",
                "objects" to
                    listOf(
                        mapOf(
                            "id" to "11111111-1111-1111-1111-11111111111b",
                            "name" to "acme/b",
                            "versions" to listOf(1, 2),
                            "outcomes" to listOf(mapOf("version" to 1, "outcome" to "added"), mapOf("version" to 2, "outcome" to "added")),
                        ),
                        mapOf(
                            "id" to "11111111-1111-1111-1111-11111111111a",
                            "name" to "acme/a",
                            "versions" to listOf(1),
                            "outcomes" to listOf(mapOf("version" to 1, "outcome" to "added")),
                        ),
                    ),
            )
        val api = mapOf("family" to "api_endpoint", "objects" to listOf(created("/acme/v1/orders", "/acme/v1/orders", 1 to 1)))

        fun page(applied: List<Map<String, Any?>>) =
            render {
                val tree =
                    linkedMapOf(
                        "state" to "completed",
                        "run_id" to "run-1",
                        "planned_steps" to applied.size,
                        "planned_releases" to 4,
                        "applied" to applied,
                        "stopped" to null,
                        "not_attempted" to emptyList<Any>(),
                        "remaining_steps" to 0,
                    )
                promotionModel(result = PromotionResultView.of(PromotionRunFlash.Content.Run(tree)))
            }
        val alone = OBJECT_ELEMENT.findAll(page(listOf(group))).map { it.groupValues[1] }.toList()
        val rendered = page(listOf(group, api))
        val elements = OBJECT_ELEMENT.findAll(rendered).map { it.groupValues[1] }.toList()
        assertSoftly {
            withClue("three object elements: $elements") { elements.size shouldBe 3 }
            withClue("B's element first, A's second") {
                elements.getOrNull(0).orEmpty() shouldContain "acme/b"
                elements.getOrNull(1).orEmpty() shouldContain "acme/a"
            }
            withClue("the group's two exactly as without the API step") { elements.take(2) shouldBe alone }
            withClue("the API's element last") {
                ROUTE.findAll(elements.getOrNull(2).orEmpty()).map { it.groupValues[1] to it.groupValues[2] }.toList() shouldBe
                    listOf("GET" to "/acme/v1/orders")
            }
            rendered shouldNotContain KEY_FIRST
        }
    }

    @Test
    fun `a stopped API step and a not-attempted one - the method and the path in each object element, no key sentence`() {
        fun apiStep(
            key: String,
            version: Int,
        ) = mapOf("family" to "api_endpoint", "objects" to listOf(mapOf("id" to key, "name" to key, "versions" to listOf(version))))
        val step = apiStep("/acme/v1/s", 1)
        val waiting = apiStep("PUT /acme/v1/w", 2)
        val tree =
            linkedMapOf(
                "state" to "stopped",
                "run_id" to "run-1",
                "planned_steps" to 2,
                "planned_releases" to 2,
                "applied" to emptyList<Any>(),
                "stopped" to step + mapOf("kind" to "unknown", "reason" to "no_answer"),
                "not_attempted" to listOf(waiting),
                "remaining_steps" to 1,
            )
        val rendered = render { promotionModel(result = PromotionResultView.of(PromotionRunFlash.Content.Run(tree))) }
        ROUTE.findAll(rendered).map { it.groupValues[1] to it.groupValues[2] }.toList() shouldBe
            listOf("GET" to "/acme/v1/s", "PUT" to "/acme/v1/w")
        rendered shouldNotContain "data-promotion-api-keys"
        rendered shouldNotContain KEY_FIRST
    }

    @Test
    fun `an API path holding a tag, an ampersand and a quote is escaped`() {
        val path = "/acme/v1/<b>&\"q"
        val rendered = render { promotionModel(result = apiResult(listOf(created(path, path, 1 to 1)))) }
        rendered shouldContain "/acme/v1/&lt;b&gt;&amp;&quot;q"
        rendered shouldNotContain "/acme/v1/<b>"
        rendered shouldNotContain KEY_FIRST
    }

    /** A completed held run whose applied steps are the given API object rows, one step each, in the given order. */
    private fun apiResult(objects: List<Map<String, Any?>>): PromotionResultView =
        PromotionResultView.of(
            PromotionRunFlash.Content.Run(
                linkedMapOf(
                    "state" to "completed",
                    "run_id" to "run-1",
                    "planned_steps" to objects.size,
                    "planned_releases" to objects.size,
                    "applied" to objects.map { mapOf("family" to "api_endpoint", "objects" to listOf(it)) },
                    "stopped" to null,
                    "not_attempted" to emptyList<Any>(),
                    "remaining_steps" to 0,
                ),
            ),
        )

    /** A created API's object row, as the run tree holds it: the route key, both numbers. */
    private fun created(
        id: String,
        name: String,
        numbers: Pair<Int, Int>,
    ): Map<String, Any?> =
        mapOf(
            "id" to id,
            "name" to name,
            "versions" to listOf(1),
            "object_created" to true,
            "serving_version" to 1,
            "outcomes" to listOf(mapOf("version" to 1, "outcome" to "added")),
            "callable_keys" to numbers.first,
            "bound_nodes" to numbers.second,
        )

    /** An existing API's object row: no number. */
    private fun existed(id: String): Map<String, Any?> =
        mapOf(
            "id" to id,
            "name" to id,
            "versions" to listOf(2),
            "object_created" to false,
            "serving_version" to 1,
            "outcomes" to listOf(mapOf("version" to 2, "outcome" to "added")),
        )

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
        endpoints: List<PromotionService.Candidate> = emptyList(),
        level: Int = 1,
    ) {
        setVariable("currentPath", "/promotion")
        setVariable("hasTarget", true)
        setVariable("targetBaseUrl", "https://prod.example")
        setVariable("plan", promotionPlan(sets, pipelines, templates, endpoints, level))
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
        /** #792 — the marked line's text. */
        val LAKE_LINE = Regex("""<span data-promotion-lake-table>([^<]*)</span>""")
        const val LAKE_CODE = "pipeline.promotion.lake_table_unavailable"
        const val LAKE_SENTENCE =
            "The target cannot serve a lake table these objects read: the table is not registered there, or its name is written " +
                "without a namespace and cannot be resolved there. Register the table on the target, or release a version that " +
                "writes the namespace."

        val COMMENT = Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL)

        /** One key sentence element: its case and its WHOLE text. */
        val KEY_SENTENCE = Regex("data-promotion-api-keys\\s+data-case=\"([^\"]*)\">([^<]*)</span>")

        /** One object element of a step, its inner markup. */
        val OBJECT_ELEMENT = Regex("<li data-promotion-object>(.*?)</li>", RegexOption.DOT_MATCHES_ALL)

        val TAG = Regex("<[^>]*>")

        /** The sentence no promotion page shows: a key is never bound first, the target's own keys are counted. */
        const val KEY_FIRST = "binds a key first"
        val SPACES = Regex("\\s+")

        /** A created GET route's answer, as a receiver writes it: one row, releases 1 and 2, 3 keys at 1 node. */
        const val RUNNER_ANSWER =
            """{"workspace":"acme","source_env":"dev","templates":0,"pipelines":0,"endpoints":2,"parameter_sets":0,""" +
                """"visualizations":0,"dashboards":0,"lake_warnings":{"compared":true,"total":0,"rows":[]},""" +
                """"objects":[{"family":"api_endpoint","id":"/acme/v1/orders","object_created":true,"serving_version":2,""" +
                """"outcomes":[{"version":1,"outcome":"added"},{"version":2,"outcome":"added"}]}],""" +
                """"callable_keys":3,"bound_nodes":1}"""

        /** One shown route: the method element and the path element that follows it. */
        val ROUTE =
            Regex("<code data-promotion-api-method>([^<]*)</code>\\s*<span class=\"app-path\" data-promotion-api-path>([^<]*)</span>")

        /** The promotion plan the screen reads (055, `PromotionService.Plan`) — the real type. */
        fun promotionPlan(
            sets: List<PromotionService.Candidate>,
            pipelines: List<PromotionService.Candidate> = PIPELINE_CANDIDATES,
            templates: List<PromotionService.Candidate> = emptyList(),
            endpoints: List<PromotionService.Candidate> = emptyList(),
            level: Int = 1,
        ) = PromotionService.Plan(
            targetBaseUrl = "https://prod.example",
            targetDeployment = "prod",
            targetAuthoringEnabled = false,
            targetPromotionSteps = level,
            workspace = "acme",
            promotable = pipelines,
            promotableParameterSets = sets,
            promotableVisualizations = emptyList(),
            promotableDashboards = emptyList(),
            examined = 4,
            promotableTemplates = templates,
            promotableEndpoints = endpoints,
        )

        /** level 2 — one promotable GET API row: its route key is its name. */
        val API_CANDIDATES =
            listOf(PromotionService.Candidate("/acme/v1/orders", "/acme/v1/orders", 2, 0, ApiRoute("/acme/v1/orders", "GET")))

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

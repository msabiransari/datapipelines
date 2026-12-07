package co.datapipelines.web.pipelines

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import co.datapipelines.application.endpoints.EndpointMethod
import co.datapipelines.application.endpoints.EndpointRouteKey
import co.datapipelines.auth.PromotionProperties
import co.datapipelines.auth.PromotionServerKeyFilter
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.pipeline.PipelineJson
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.math.BigInteger
import java.net.InetSocketAddress
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.ArrayDeque

/**
 * [PromotionRunner] (#523 §C, layer U): one push per step through the REAL [PromotionTargetClient] against a canned
 * local target, so the answer rule that decides `applied` is the client's own, never re-implemented here. A10's numbers,
 * the run trees key for key, the pause and the budget of A14, the answer rule case by case, and THE TWO ORDERS: a
 * step's objects in the plan's order (object-key order), its applied rows in the answer's order, paired by id.
 */
class PromotionRunnerTest {
    private var server: HttpServer? = null
    private val answers = ArrayDeque<(JsonNode) -> Pair<Int, String>>()
    private val sent = ArrayList<JsonNode>()
    private val keys = ArrayList<String?>()
    private val clock = MutableClock(Instant.parse("2026-12-02T00:00:00Z"))

    /** #1169 — every client this class builds owns a deadline timer: the teardown closes each, after a failed assertion too. */
    private val clients = mutableListOf<PromotionTargetClient>()

    @AfterEach
    fun stop() {
        clients.forEach(PromotionTargetClient::close)
        server?.stop(0)
    }

    // ---- A10: the numbers of a stopped run, and the trees ------------------------------------------------

    @Test
    fun `A10 - a refused middle step stops the loop - one applied, the stopped step, one not attempted, no request after it`() {
        answers += ::rightAnswer
        answers += { _ -> REFUSAL }
        answers += ::rightAnswer
        val plan = PromotionPlan(listOf(templateStep, pipelineStep, dashboardStep))

        val run = runner(plan)

        sent shouldHaveSize 2
        run.state shouldBe PromotionRun.STATE_STOPPED
        run.asTree()["planned_steps"] shouldBe 3
        run.asTree()["planned_releases"] shouldBe 4
        (run.asTree()["applied"] as List<*>) shouldHaveSize 1
        (run.asTree()["not_attempted"] as List<*>) shouldHaveSize 1
        run.asTree()["remaining_steps"] shouldBe 2
    }

    @Test
    fun `the stopped tree, key for key`() {
        answers += ::rightAnswer
        answers += { _ -> REFUSAL }

        val tree = runner(PromotionPlan(listOf(templateStep, pipelineStep, dashboardStep))).asTree()

        tree shouldBe
            mapOf(
                "state" to "stopped",
                "run_id" to RUN_ID,
                "planned_steps" to 3,
                "planned_releases" to 4,
                "applied" to
                    listOf(
                        mapOf(
                            "family" to "template",
                            "objects" to
                                listOf(
                                    mapOf(
                                        "id" to "acme/lib",
                                        "name" to "acme/lib",
                                        "versions" to listOf(4),
                                        "object_created" to true,
                                        "serving_version" to 4,
                                        "outcomes" to listOf(mapOf("version" to 4, "outcome" to "added")),
                                    ),
                                ),
                            "lake_warnings" to mapOf("compared" to true, "total" to 0, "rows" to emptyList<Any>()),
                        ),
                    ),
                "stopped" to
                    mapOf(
                        "family" to "pipeline",
                        "objects" to listOf(mapOf("id" to PIPELINE_A, "name" to "acme/a", "versions" to listOf(3, 5))),
                        "kind" to "refused",
                        "refusal" to
                            mapOf(
                                "code" to "pipeline.import.version_conflict",
                                "message" to "Version 5 is stored here with another hash.",
                                "details" to mapOf("version" to 5),
                            ),
                    ),
                "not_attempted" to
                    listOf(
                        mapOf(
                            "family" to "dashboard",
                            "objects" to listOf(mapOf("id" to DASHBOARD, "name" to "acme/board", "versions" to listOf(2))),
                        ),
                    ),
                "remaining_steps" to 2,
            )
    }

    @Test
    fun `a pause before the first step - the paused tree, key for key, and no request at all`() {
        clock.advance(Duration.ofSeconds(BUDGET_SECONDS))
        val budget = Deadline.after(Duration.ZERO, clock)

        val tree = runner(PromotionPlan(listOf(templateStep, pipelineStep, dashboardStep)), budget).asTree()

        sent shouldHaveSize 0
        tree shouldBe
            mapOf(
                "state" to "paused",
                "run_id" to RUN_ID,
                "planned_steps" to 3,
                "planned_releases" to 4,
                "applied" to emptyList<Any>(),
                "stopped" to null,
                "not_attempted" to
                    listOf(
                        mapOf(
                            "family" to "template",
                            "objects" to listOf(mapOf("id" to "acme/lib", "name" to "acme/lib", "versions" to listOf(4))),
                        ),
                        mapOf(
                            "family" to "pipeline",
                            "objects" to listOf(mapOf("id" to PIPELINE_A, "name" to "acme/a", "versions" to listOf(3, 5))),
                        ),
                        mapOf(
                            "family" to "dashboard",
                            "objects" to listOf(mapOf("id" to DASHBOARD, "name" to "acme/board", "versions" to listOf(2))),
                        ),
                    ),
                "remaining_steps" to 3,
            )
    }

    @Test
    fun `a completed run - every step applied, nothing stopped, nothing left`() {
        repeat(3) { answers += ::rightAnswer }

        val tree = runner(PromotionPlan(listOf(templateStep, pipelineStep, dashboardStep))).asTree()

        tree["state"] shouldBe "completed"
        (tree["applied"] as List<*>) shouldHaveSize 3
        tree["stopped"] shouldBe null
        tree["not_attempted"] shouldBe emptyList<Any>()
        tree["remaining_steps"] shouldBe 0
        sent shouldHaveSize 3
    }

    // ---- A14: the budget ------------------------------------------------------------------------------

    @Test
    fun `A14 - a step begun just inside the budget finishes, and none starts after it`() {
        val budget = Deadline.after(Duration.ofSeconds(BUDGET_SECONDS), clock)
        clock.advance(Duration.ofSeconds(BUDGET_SECONDS - 1))
        answers += { body ->
            // The target is slow: the step runs past the budget's end, and it is not cut.
            clock.advance(Duration.ofSeconds(SLOW_STEP_SECONDS))
            rightAnswer(body)
        }
        answers += ::rightAnswer

        val run = runner(PromotionPlan(listOf(templateStep, pipelineStep)), budget)

        run.state shouldBe PromotionRun.STATE_PAUSED
        run.applied.map { it.step } shouldBe listOf(templateStep)
        run.notAttempted shouldBe listOf(pipelineStep)
        run.asTree()["remaining_steps"] shouldBe 1
        sent shouldHaveSize 1
    }

    // ---- the answer rule, through the real client -----------------------------------------------------

    @Test
    fun `the answer rule - a missing serving_version member is unknown, an explicit null is applied`() {
        answers += { body -> ok(rightData(body).also { (arr(it, "objects")[0] as ObjectNode).remove("serving_version") }) }
        stoppedKind(templateStep) shouldBe (PromotionRun.KIND_UNKNOWN to "unreadable_answer")

        answers += { body -> ok(rightData(body).also { (arr(it, "objects")[0] as ObjectNode).putNull("serving_version") }) }
        runner(PromotionPlan(listOf(templateStep))).state shouldBe PromotionRun.STATE_COMPLETED
    }

    @Test
    fun `the answer rule - the well-typed answer of ANOTHER object is unknown`() {
        answers += { body -> ok(rightData(body).also { (arr(it, "objects")[0] as ObjectNode).put("id", "acme/other") }) }

        stoppedKind(templateStep) shouldBe (PromotionRun.KIND_UNKNOWN to "unreadable_answer")
    }

    @Test
    fun `the answer rule - a two-object step answered with ONE row, or with its rows in the other order, is unknown`() {
        answers += { body -> ok(rightData(body).also { arr(it, "objects").remove(1) }) }
        stoppedKind(groupStep) shouldBe (PromotionRun.KIND_UNKNOWN to "unreadable_answer")

        answers += { body ->
            ok(
                rightData(body).also {
                    val rows = arr(it, "objects")
                    val first = rows.remove(0)
                    rows.add(first)
                },
            )
        }
        stoppedKind(groupStep) shouldBe (PromotionRun.KIND_UNKNOWN to "unreadable_answer")
    }

    @Test
    fun `the answer rule - outcomes one short, in another order, with another version, or skipped - unknown each`() {
        val edits: List<Pair<String, (ObjectNode) -> Unit>> =
            listOf(
                "one short" to { row -> arr(row, "outcomes").remove(1) },
                "another order" to { row ->
                    val outcomes = arr(row, "outcomes")
                    outcomes.add(outcomes.remove(0))
                },
                "another version" to { row -> (arr(row, "outcomes")[0] as ObjectNode).put("version", 9) },
                "skipped" to { row -> (arr(row, "outcomes")[0] as ObjectNode).put("outcome", "skipped") },
            )
        edits.forEach { (name, edit) ->
            withClue(name) {
                answers += { body -> ok(rightData(body).also { edit(arr(it, "objects")[0] as ObjectNode) }) }
                stoppedKind(pipelineStep) shouldBe (PromotionRun.KIND_UNKNOWN to "unreadable_answer")
            }
        }
    }

    @Test
    fun `the answer rule - a count that differs from the entries sent is unknown`() {
        answers += { body -> ok(rightData(body).put("pipelines", 1)) }
        stoppedKind(pipelineStep) shouldBe (PromotionRun.KIND_UNKNOWN to "unreadable_answer")

        answers += { body -> ok(rightData(body).put("templates", 1)) }
        stoppedKind(pipelineStep) shouldBe (PromotionRun.KIND_UNKNOWN to "unreadable_answer")
    }

    /**
     * The six counts are compared as exact integers: a count beyond the range of a long, which narrows to the number of
     * entries sent (2^64 + n to n, 2^64 to 0), is not this step's answer on any arm; nor is a long beyond the int range.
     * Each count is written as a BigInteger and read back from the answer's bytes by the client's own mapper, so the case
     * cannot pass because the count is not a number. Through the client the typed read of an accepted answer refuses a
     * count beyond the int range as well, so the step's outcome alone cannot show the rule's comparison: the rule's own
     * verdict on the same bytes is asserted beside it, with this step's right answer accepted as its control.
     */
    @Test
    fun `the answer rule - a count beyond the integer range is unknown on every arm, never narrowed to the entries sent`() {
        val wire = ArrayList<Pair<String, String>>()
        val sendsOversized = { arm: String, count: BigInteger ->
            answers += { body -> ok(rightData(body).put(arm, count)).also { wire += arm to it.second } }
        }
        val levelOne = pipelineStep.releases.size.toBigInteger()
        val counts =
            listOf("templates", "parameter_sets", "pipelines", "visualizations", "dashboards", "endpoints")
                .map { arm -> Triple(pipelineStep, arm, if (arm == "pipelines") TWO_TO_64 + levelOne else TWO_TO_64) } +
                Triple(apiStep, "endpoints", TWO_TO_64 + apiStep.releases.size.toBigInteger()) +
                Triple(pipelineStep, "pipelines", INT_SPAN + levelOne)
        assertSoftly {
            counts.forEach { (step, arm, count) ->
                withClue("${step.family.wire} step, the $arm count at $count") {
                    sendsOversized(arm, count)
                    stoppedKind(step) shouldBe (PromotionRun.KIND_UNKNOWN to "unreadable_answer")
                    val (answeredArm, bytes) = wire.last()
                    val data = PipelineJson.objectMapper().readTree(bytes).path("data")
                    val read = data.path(answeredArm)
                    withClue("the count reached the rule as an integral number: $read") {
                        read.isIntegralNumber shouldBe true
                        read.bigIntegerValue() shouldBe count
                    }
                    withClue("the answer rule's own verdict on the same bytes: not this step's answer") {
                        PromotionAnswerRule.accepts(batchOf(step), data) shouldBe false
                    }
                    withClue("the control: the rule accepts this step's right answer") {
                        PromotionAnswerRule.accepts(batchOf(step), rightData(sent.last())) shouldBe true
                    }
                }
            }
        }
        wire shouldHaveSize counts.size
    }

    // ---- THE TWO ORDERS ---------------------------------------------------------------------------------

    @Test
    fun `the two orders - applied rows follow the answer, paired by id, stopped and not attempted follow the plan`() {
        answers += ::rightAnswer
        val applied = runner(PromotionPlan(listOf(groupStep))).asTree()["applied"] as List<*>
        val objects = (applied.single() as Map<*, *>)["objects"] as List<*>

        objects.map { (it as Map<*, *>)["name"] } shouldBe listOf("acme/b", "acme/a")
        (objects[0] as Map<*, *>)["versions"] shouldBe listOf(1, 2)
        (objects[0] as Map<*, *>)["outcomes"] shouldBe
            listOf(mapOf("version" to 1, "outcome" to "added"), mapOf("version" to 2, "outcome" to "added"))
        (objects[1] as Map<*, *>)["versions"] shouldBe listOf(1)
        (objects[1] as Map<*, *>)["outcomes"] shouldBe listOf(mapOf("version" to 1, "outcome" to "added"))

        answers += { _ -> REFUSAL }
        val stopped = runner(PromotionPlan(listOf(groupStep, templateStep))).asTree()["stopped"] as Map<*, *>
        (stopped["objects"] as List<*>).map { (it as Map<*, *>)["name"] } shouldBe listOf("acme/a", "acme/b")

        answers += { _ -> REFUSAL }
        val notAttempted = runner(PromotionPlan(listOf(templateStep, groupStep))).asTree()["not_attempted"] as List<*>
        ((notAttempted.single() as Map<*, *>)["objects"] as List<*>).map { (it as Map<*, *>)["name"] } shouldBe
            listOf("acme/a", "acme/b")
    }

    @Test
    fun `the step's ONE log event holds the run, the family and both ids in the plan's order`() {
        answers += ::rightAnswer

        val events = captured { runner(PromotionPlan(listOf(groupStep))) }

        val steps = events.filter { it.formattedMessage.startsWith("event=pipeline.promotion.step ") }
        steps.single().formattedMessage shouldBe
            "event=pipeline.promotion.step run_id=$RUN_ID family=pipeline objects=$PIPELINE_A,$PIPELINE_B outcome=applied"
        events.last().formattedMessage shouldBe "event=pipeline.promotion.run_ended run_id=$RUN_ID state=completed"
    }

    // ---- r9 §C: a step whose body fails on the SOURCE ------------------------------------------------------------

    /**
     * #523 r9 (D2, R5–R6) — the middle step's body cannot be built on the source: the runner records it as the stopped
     * step with the additive `source_failed` shape (`kind`, `source_error` with the code and message, no remote member),
     * the first step stays applied, the third is `not_attempted`, ONE request was sent, and the events are the normal
     * ones — one step event per reached step (`outcome=source_failed` for this one) and the stopped run-end event.
     */
    @Test
    fun `r9 - a step that fails on the source stops the run - source_failed, the earlier step applied, the later not attempted`() {
        answers += ::rightAnswer
        val client = client()
        val failed = PromotionStepOutcome.SourceFailed("pipeline.execution.not_found", "Pipeline 'acme/a@3' not found.")
        var run: PromotionRun? = null

        val events =
            captured {
                run =
                    PromotionRunner().run(
                        PromotionPlan(listOf(templateStep, pipelineStep, dashboardStep)),
                        RUN_ID,
                        Deadline.after(Duration.ofSeconds(BUDGET_SECONDS), clock),
                    ) { step -> if (step === pipelineStep) failed else client.push(batchOf(step)) }
            }

        val tree = checkNotNull(run).asTree()
        assertSoftly {
            withClue("one request: the first step's") { sent shouldHaveSize 1 }
            tree["state"] shouldBe "stopped"
            (tree["applied"] as List<*>) shouldHaveSize 1
            tree["stopped"] shouldBe
                mapOf(
                    "family" to "pipeline",
                    "objects" to listOf(mapOf("id" to PIPELINE_A, "name" to "acme/a", "versions" to listOf(3, 5))),
                    "kind" to "source_failed",
                    "source_error" to mapOf("code" to "pipeline.execution.not_found", "message" to "Pipeline 'acme/a@3' not found."),
                )
            tree["not_attempted"] shouldBe
                listOf(
                    mapOf(
                        "family" to "dashboard",
                        "objects" to listOf(mapOf("id" to DASHBOARD, "name" to "acme/board", "versions" to listOf(2))),
                    ),
                )
            tree["remaining_steps"] shouldBe 2
            withClue("the normal events: one per reached step, then the stopped run-end") {
                events.map { it.formattedMessage } shouldBe
                    listOf(
                        "event=pipeline.promotion.step run_id=$RUN_ID family=template objects=acme/lib outcome=applied",
                        "event=pipeline.promotion.step run_id=$RUN_ID family=pipeline objects=$PIPELINE_A outcome=source_failed",
                        "event=pipeline.promotion.run_ended run_id=$RUN_ID state=stopped",
                    )
            }
        }
    }

    // ---- Security point 11: the server key travels in the header alone --------------------------------------

    @Test
    fun `point 11 - the server key travels in the header alone - never a log line of the runner or the client, never the run's tree`() {
        answers += ::rightAnswer
        answers += { _ -> REFUSAL }
        var run: PromotionRun? = null

        val events = capturedEverywhere { run = runner(PromotionPlan(listOf(templateStep, pipelineStep, dashboardStep))) }

        val lines = events.map { it.formattedMessage }
        assertSoftly {
            withClue("the key reached the target, in its header, on both pushes") { keys shouldBe listOf(SERVER_KEY, SERVER_KEY) }
            withClue("the capture sees the client: its refusal line and the runner's step lines are there") {
                lines.count { it.startsWith("event=pipeline.promotion.target_refused ") } shouldBe 1
                lines.count { it.startsWith("event=pipeline.promotion.step ") } shouldBe 2
            }
            withClue("no log line of the press carries the key") { lines.filter { SERVER_KEY in it } shouldBe emptyList() }
            withClue("the run's tree does not carry the key") { run?.asTree().toString().contains(SERVER_KEY) shouldBe false }
        }
    }

    // ---- level 2: an API step (the answer rule's API arm and where the two numbers stand) ---------------------

    @Test
    fun `the API answer rule - another route, a row named by path and method, a number on the wrong side - unknown each`() {
        val edits: List<Pair<String, (ObjectNode) -> Unit>> =
            listOf(
                "the answer of another route" to { data -> (arr(data, "objects")[0] as ObjectNode).put("id", "/ord/v1/y") },
                "path and method in place of id" to { data ->
                    (arr(data, "objects")[0] as ObjectNode).apply {
                        remove("id")
                        put("path", API_PATH)
                        put("method", "GET")
                    }
                },
                "object_created true without bound_nodes" to { data -> data.remove("bound_nodes") },
                "object_created false with callable_keys present" to { data ->
                    (arr(data, "objects")[0] as ObjectNode).put("object_created", false)
                    data.remove("bound_nodes")
                },
                "an endpoints count that differs" to { data -> data.put("endpoints", 1) },
            )
        edits.forEach { (name, edit) ->
            withClue(name) {
                answers += { body -> ok(rightData(body).also(edit)) }
                stoppedKind(apiStep) shouldBe (PromotionRun.KIND_UNKNOWN to "unreadable_answer")
            }
        }
    }

    @Test
    fun `the API answer of a CREATED route - applied, the held step equals the run tree literal with the two numbers`() {
        answers += ::rightAnswer

        val run = runner(PromotionPlan(listOf(apiStep)))

        run.state shouldBe PromotionRun.STATE_COMPLETED
        val held = PipelineJson.objectMapper().valueToTree<JsonNode>((run.asTree()["applied"] as List<*>).single())
        val row = held.path("objects").single()
        // Each assertion reports by itself: the literal, each row's exact member set, and the two numbers' values.
        assertSoftly {
            withClue("the held step equals the run tree literal") {
                held shouldBe PipelineJson.objectMapper().readTree(CREATED_API_STEP)
            }
            withClue("the step's row holds exactly family, objects and lake_warnings") {
                held.fieldNames().asSequence().toList() shouldBe listOf("family", "objects", "lake_warnings")
            }
            withClue("its ONE object row holds #523's six plus the two numbers") {
                row.fieldNames().asSequence().toList() shouldBe SIX_MEMBERS + listOf("callable_keys", "bound_nodes")
            }
            withClue("the two numbers in the object row") {
                (row.path("callable_keys").asInt() to row.path("bound_nodes").asInt()) shouldBe (3 to 1)
            }
        }
    }

    @Test
    fun `the API answer of a route that EXISTED - the object row has #523's six, and neither number stands anywhere in the step`() {
        answers += { body -> ok(rightData(body, created = false)) }

        val run = runner(PromotionPlan(listOf(apiStep)))

        run.state shouldBe PromotionRun.STATE_COMPLETED
        val held = PipelineJson.objectMapper().valueToTree<JsonNode>((run.asTree()["applied"] as List<*>).single())
        held
            .path("objects")
            .single()
            .fieldNames()
            .asSequence()
            .toList() shouldBe SIX_MEMBERS
        held.toString().contains("callable_keys") shouldBe false
        held.toString().contains("bound_nodes") shouldBe false
    }

    @Test
    fun `an API step refused is the stopped row of #523, and one never started the not_attempted row - id, name, versions`() {
        answers += { _ -> REFUSAL }
        val stopped = runner(PromotionPlan(listOf(apiStep))).asTree()["stopped"] as Map<*, *>
        stopped["family"] shouldBe "api_endpoint"
        stopped["objects"] shouldBe listOf(mapOf("id" to API_PATH, "name" to API_PATH, "versions" to listOf(1, 2)))

        answers += { _ -> REFUSAL }
        val notAttempted = runner(PromotionPlan(listOf(templateStep, apiStep))).asTree()["not_attempted"] as List<*>
        notAttempted.single() shouldBe
            mapOf("family" to "api_endpoint", "objects" to listOf(mapOf("id" to API_PATH, "name" to API_PATH, "versions" to listOf(1, 2))))
    }

    @Test
    fun `an API step's ONE log event holds its route key whole, once - a mutation's key with its space`() {
        answers += ::rightAnswer
        val step =
            PlannedStep(FamilyKey.API_ENDPOINT, listOf(PlannedObject(POST_KEY, POST_KEY)), listOf(release(POST_KEY, 1)))

        val events = captured { runner(PromotionPlan(listOf(step))) }

        val line = events.single { it.formattedMessage.startsWith("event=pipeline.promotion.step ") }.formattedMessage
        line shouldBe "event=pipeline.promotion.step run_id=$RUN_ID family=api_endpoint objects=$POST_KEY outcome=applied"
        line.windowed(POST_KEY.length).count { it == POST_KEY } shouldBe 1
    }

    // ---- harness ------------------------------------------------------------------------------------------

    private val templateStep =
        PlannedStep(FamilyKey.TEMPLATE, listOf(PlannedObject("acme/lib", "acme/lib")), listOf(release("acme/lib", 4)))

    private val pipelineStep =
        PlannedStep(FamilyKey.PIPELINE, listOf(PlannedObject(PIPELINE_A, "acme/a")), listOf(release(PIPELINE_A, 3), release(PIPELINE_A, 5)))

    private val dashboardStep =
        PlannedStep(FamilyKey.DASHBOARD, listOf(PlannedObject(DASHBOARD, "acme/board")), listOf(release(DASHBOARD, 2)))

    /** A created GET API's step: one object, its route key the id and the name, releases 1 and 2. */
    private val apiStep =
        PlannedStep(FamilyKey.API_ENDPOINT, listOf(PlannedObject(API_PATH, API_PATH)), listOf(release(API_PATH, 1), release(API_PATH, 2)))

    /** A group: objects A then B (object-key order), releases B1, A1, B2 (the version graph's order). */
    private val groupStep =
        PlannedStep(
            FamilyKey.PIPELINE,
            listOf(PlannedObject(PIPELINE_A, "acme/a"), PlannedObject(PIPELINE_B, "acme/b")),
            listOf(release(PIPELINE_B, 1), release(PIPELINE_A, 1), release(PIPELINE_B, 2)),
        )

    private fun release(
        id: String,
        version: Int,
    ) = PlannedRelease(id, version, "h-$id-$version", id, emptyList())

    private fun runner(
        plan: PromotionPlan,
        budget: Deadline = Deadline.after(Duration.ofSeconds(BUDGET_SECONDS), clock),
    ): PromotionRun {
        val client = client()
        return PromotionRunner().run(plan, RUN_ID, budget) { step -> client.push(batchOf(step)) }
    }

    /** The stopped step's kind and reason; a run that did not stop answers its state and null, reported by the caller. */
    private fun stoppedKind(step: PlannedStep): Pair<String?, String?> {
        val run = runner(PromotionPlan(listOf(step)))
        if (run.stopped == null) return run.state to null
        val stopped = run.asTree()["stopped"] as Map<*, *>
        return stopped["kind"] as String? to stopped["reason"] as String?
    }

    private fun batchOf(step: PlannedStep): PromotionWire.Batch {
        val entries =
            step.releases.map {
                val entry = PipelineJson.objectMapper().createObjectNode()
                if (step.family == FamilyKey.API_ENDPOINT) {
                    // An API entry names its route by path and method, never by an id (level 2).
                    val route = checkNotNull(EndpointRouteKey.parse(it.id)) { "an API release's id is its route key" }
                    entry.put("path", route.path).put("method", route.method.name)
                } else {
                    entry.put("id", it.id)
                }
                entry.put("version", it.version)
            }
        return PromotionWire.Batch(
            sourceEnv = "dev",
            keyFingerprint = "fp",
            workspace = "acme",
            templates = if (step.family == FamilyKey.TEMPLATE) entries else emptyList(),
            pipelines = if (step.family == FamilyKey.PIPELINE) entries else emptyList(),
            parameterSets = if (step.family == FamilyKey.PARAMETER_SET) entries else emptyList(),
            visualizations = if (step.family == FamilyKey.VISUALIZATION) entries else emptyList(),
            dashboards = if (step.family == FamilyKey.DASHBOARD) entries else emptyList(),
            endpoints = if (step.family == FamilyKey.API_ENDPOINT) entries else emptyList(),
            runId = RUN_ID,
        )
    }

    /**
     * The right answer to the step [body] carries: one row per object in the order of its first entry; an API entry's id
     * is its route key, and a created API's answer carries [CALLABLE_KEYS] and [BOUND_NODES] beside `objects`.
     */
    private fun rightData(
        body: JsonNode,
        created: Boolean = true,
    ): ObjectNode {
        val mapper = PipelineJson.objectMapper()
        val data = mapper.createObjectNode().put("workspace", "acme").put("source_env", "dev")
        val arms = listOf("templates", "pipelines", "endpoints", "parameter_sets", "visualizations", "dashboards")
        arms.forEach { data.put(it, body.path(it).size()) }
        val arm = arms.single { body.path(it).size() > 0 }
        val family = PromotionFamilies.ALL.single { PromotionFamilies.arm(it) == arm }
        val objects = data.putArray("objects")
        body.path(arm).groupBy { idOf(family, it) }.forEach { (id, entries) ->
            val row =
                objects
                    .addObject()
                    .put("family", family.wire)
                    .put("id", id)
                    .put("object_created", created)
            row.put("serving_version", entries.last().path("version").asInt())
            val outcomes = row.putArray("outcomes")
            entries.forEach { outcomes.addObject().put("version", it.path("version").asInt()).put("outcome", "added") }
        }
        if (family == FamilyKey.API_ENDPOINT && created) data.put("callable_keys", CALLABLE_KEYS).put("bound_nodes", BOUND_NODES)
        data
            .putObject("lake_warnings")
            .put("compared", true)
            .put("total", 0)
            .putArray("rows")
        return data
    }

    private fun idOf(
        family: FamilyKey,
        entry: JsonNode,
    ): String =
        if (family == FamilyKey.API_ENDPOINT) {
            EndpointRouteKey.of(EndpointMethod.valueOf(entry.path("method").asText()), entry.path("path").asText())
        } else {
            entry.path("id").asText()
        }

    private fun arr(
        node: JsonNode,
        name: String,
    ): ArrayNode = node.get(name) as ArrayNode

    private fun rightAnswer(body: JsonNode): Pair<Int, String> = ok(rightData(body))

    private fun ok(data: JsonNode): Pair<Int, String> = HTTP_OK to """{"schema_version":1,"correlation_id":"c","data":$data}"""

    private fun client(): PromotionTargetClient {
        val started =
            server ?: HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).also { created ->
                created.createContext("/api/v1/promotion/push") { exchange ->
                    val body = PipelineJson.objectMapper().readTree(exchange.requestBody.readAllBytes())
                    sent.add(body)
                    keys.add(exchange.requestHeaders.getFirst(PromotionServerKeyFilter.HEADER))
                    val (status, answer) = answers.removeFirst()(body)
                    val bytes = answer.toByteArray(Charsets.UTF_8)
                    exchange.responseHeaders.add("Content-Type", "application/json")
                    exchange.sendResponseHeaders(status, bytes.size.toLong())
                    exchange.responseBody.use { it.write(bytes) }
                }
                created.start()
                server = created
            }
        return PromotionTargetClient(
            PromotionProperties(
                target = PromotionProperties.Target(baseUrl = "http://127.0.0.1:${started.address.port}", serverKey = SERVER_KEY),
            ),
            meterRegistry = SimpleMeterRegistry(),
        ).also { clients += it }
    }

    private fun captured(block: () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(PromotionRunner::class.java) as Logger
        // raw-list-appender: synchronous — the runner logs on the test thread
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
        }
        return appender.list.toList()
    }

    /** Every event logged on the test thread, whatever its logger: the runner and the client log there (synchronous). */
    private fun capturedEverywhere(block: () -> Unit): List<ILoggingEvent> {
        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        // raw-list-appender: synchronous — the runner and the client log on the test thread
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        root.addAppender(appender)
        try {
            block()
        } finally {
            root.detachAppender(appender)
        }
        return appender.list.toList()
    }

    private class MutableClock(
        private var now: Instant,
    ) : Clock() {
        fun advance(by: Duration) {
            now = now.plus(by)
        }

        override fun getZone(): ZoneOffset = ZoneOffset.UTC

        override fun withZone(zone: java.time.ZoneId): Clock = this

        override fun instant(): Instant = now
    }

    private companion object {
        const val RUN_ID = "3f2b0000-0000-4000-8000-000000000001"
        const val SERVER_KEY = "sender-side-secret"
        const val PIPELINE_A = "7c1f0000-0000-4000-8000-00000000000a"
        const val PIPELINE_B = "7c1f0000-0000-4000-8000-00000000000b"
        const val DASHBOARD = "d7000000-0000-4000-8000-000000000001"
        const val BUDGET_SECONDS = 45L
        const val SLOW_STEP_SECONDS = 30L
        const val HTTP_OK = 200
        const val HTTP_CONFLICT = 409
        const val API_PATH = "/ord/v1/x"
        const val POST_KEY = "POST /ord/v1/x"
        const val CALLABLE_KEYS = 3
        const val BOUND_NODES = 1

        /** 2^64, beyond a long: an integer node of it narrows to 0 under a long read. */
        val TWO_TO_64: BigInteger = BigInteger.ONE.shiftLeft(64)

        /** 2^32, a long beyond the int range. */
        val INT_SPAN: BigInteger = BigInteger.ONE.shiftLeft(32)

        /** #523's six members of an applied object row, in the tree's order. */
        val SIX_MEMBERS = listOf("id", "name", "versions", "object_created", "serving_version", "outcomes")

        /** The run tree's literal of a created GET API's applied step (the brief's §C, "The run tree"). */
        val CREATED_API_STEP =
            """
            { "family": "api_endpoint",
              "objects": [ { "id": "/ord/v1/x", "name": "/ord/v1/x", "versions": [1, 2], "object_created": true,
                             "serving_version": 2,
                             "outcomes": [ { "version": 1, "outcome": "added" }, { "version": 2, "outcome": "added" } ],
                             "callable_keys": 3, "bound_nodes": 1 } ],
              "lake_warnings": { "compared": true, "total": 0, "rows": [] } }
            """.trimIndent()

        val REFUSAL =
            HTTP_CONFLICT to
                """{"schema_version":1,"correlation_id":"c","error":{"code":"pipeline.import.version_conflict",""" +
                """"message":"Version 5 is stored here with another hash.","details":{"version":5}}}"""
    }
}

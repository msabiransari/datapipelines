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
                "operation_id" to RUN_ID,
                "plan_sha256" to "",
                "planned_steps" to 3,
                "planned_releases" to 4,
                "applied" to
                    listOf(
                        mapOf(
                            "step_id" to 1,
                            "retained" to false,
                            "family" to "template",
                            "counts" to mapOf("objects" to 1, "added" to 1, "unchanged" to 0, "staged" to 0),
                            "objects" to
                                listOf(
                                    mapOf(
                                        "identity" to listOf("acme/lib"),
                                        "id" to "acme/lib",
                                        "name" to "acme/lib",
                                        "versions" to listOf(4),
                                        "object_created" to true,
                                        "outcomes" to
                                            listOf(
                                                mapOf(
                                                    "version" to 4,
                                                    "body_hash" to "h-acme/lib-4",
                                                    "result" to "added",
                                                    "outcome" to "added",
                                                    "visibility" to "eligible",
                                                ),
                                            ),
                                        "metadata" to emptyMap<String, Any?>(),
                                    ),
                                ),
                            "lake_warnings" to mapOf("compared" to true, "total" to 0, "rows" to emptyList<Any>()),
                        ),
                    ),
                "stopped" to
                    mapOf(
                        "step_id" to 2,
                        "family" to "pipeline",
                        "objects" to
                            listOf(
                                mapOf("identity" to listOf(PIPELINE_A), "id" to PIPELINE_A, "name" to "acme/a", "versions" to listOf(3, 5)),
                            ),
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
                            "objects" to
                                listOf(
                                    mapOf("identity" to listOf(DASHBOARD), "id" to DASHBOARD, "name" to "acme/board", "versions" to listOf(2)),
                                ),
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
                "operation_id" to RUN_ID,
                "plan_sha256" to "",
                "planned_steps" to 3,
                "planned_releases" to 4,
                "applied" to emptyList<Any>(),
                "stopped" to null,
                "not_attempted" to
                    listOf(
                        mapOf(
                            "family" to "template",
                            "objects" to
                                listOf(mapOf("identity" to listOf("acme/lib"), "id" to "acme/lib", "name" to "acme/lib", "versions" to listOf(4))),
                        ),
                        mapOf(
                            "family" to "pipeline",
                            "objects" to
                                listOf(
                                    mapOf("identity" to listOf(PIPELINE_A), "id" to PIPELINE_A, "name" to "acme/a", "versions" to listOf(3, 5)),
                                ),
                        ),
                        mapOf(
                            "family" to "dashboard",
                            "objects" to
                                listOf(
                                    mapOf("identity" to listOf(DASHBOARD), "id" to DASHBOARD, "name" to "acme/board", "versions" to listOf(2)),
                                ),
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
    fun `the answer rule - mismatched payload_sha256 or step_id is unknown`() {
        answers += { body -> ok(rightData(body).put("payload_sha256", "f".repeat(64))) }
        stoppedKind(templateStep) shouldBe (PromotionRun.KIND_UNKNOWN to "unreadable_answer")

        answers += { body -> ok(rightData(body).put("step_id", 99)) }
        stoppedKind(templateStep) shouldBe (PromotionRun.KIND_UNKNOWN to "unreadable_answer")
    }

    @Test
    fun `the answer rule - the well-typed answer of ANOTHER object is unknown`() {
        answers += { body -> ok(rightData(body).also { (arr(it, "objects")[0] as ObjectNode).putArray("identity").add("acme/other") }) }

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
                "skipped" to { row -> (arr(row, "outcomes")[0] as ObjectNode).put("result", "skipped") },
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
        answers += { body -> ok(rightData(body).also { (it["counts"] as ObjectNode).put("added", 1) }) }
        stoppedKind(pipelineStep) shouldBe (PromotionRun.KIND_UNKNOWN to "unreadable_answer")

        answers += { body -> ok(rightData(body).also { (it["counts"] as ObjectNode).put("objects", 2) }) }
        stoppedKind(pipelineStep) shouldBe (PromotionRun.KIND_UNKNOWN to "unreadable_answer")
    }

    @Test
    fun `the answer rule - a count beyond the integer range is unknown, never narrowed to the entries sent`() {
        val wire = ArrayList<Pair<String, String>>()
        val sendsOversized = { field: String, count: BigInteger ->
            answers += { body -> ok(rightData(body).also { (it["counts"] as ObjectNode).put(field, count) }).also { wire += field to it.second } }
        }
        val expected = pipelineStep.releases.size.toBigInteger()
        val counts =
            listOf(
                Triple(pipelineStep, "added", TWO_TO_64 + expected),
                Triple(pipelineStep, "unchanged", TWO_TO_64),
                Triple(pipelineStep, "objects", TWO_TO_64 + BigInteger.ONE),
                Triple(apiStep, "added", TWO_TO_64 + apiStep.releases.size.toBigInteger()),
                Triple(pipelineStep, "added", INT_SPAN + expected),
            )
        assertSoftly {
            counts.forEach { (step, field, count) ->
                withClue("${step.family.wire} step, counts.$field at $count") {
                    sendsOversized(field, count)
                    stoppedKind(step) shouldBe (PromotionRun.KIND_UNKNOWN to "unreadable_answer")
                    val (answeredField, bytes) = wire.last()
                    val data = PipelineJson.objectMapper().readTree(bytes).path("data")
                    val read = data.path("counts").path(answeredField)
                    withClue("the count reached the rule as an integral number: $read") {
                        read.isIntegralNumber shouldBe true
                        read.bigIntegerValue() shouldBe count
                    }
                    val push = pushOf(step, 1)
                    withClue("the answer rule's own verdict on the same bytes: not this step's answer") {
                        PromotionAnswerRule.acceptsReceipt(push, data) shouldBe false
                    }
                    withClue("the control: the rule accepts this step's right answer") {
                        PromotionAnswerRule.acceptsReceipt(push, rightData(sent.last())) shouldBe true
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
        ((objects[0] as Map<*, *>)["outcomes"] as List<*>).map { (it as Map<*, *>)["version"] to it["result"] } shouldBe
            listOf(1 to "added", 2 to "added")
        (objects[1] as Map<*, *>)["versions"] shouldBe listOf(1)
        ((objects[1] as Map<*, *>)["outcomes"] as List<*>).map { (it as Map<*, *>)["version"] to it["result"] } shouldBe
            listOf(1 to "added")

        answers += { _ -> REFUSAL }
        val stopped = runner(PromotionPlan(listOf(groupStep, templateStep))).asTree()["stopped"] as Map<*, *>
        (stopped["objects"] as List<*>).map { (it as Map<*, *>)["name"] } shouldBe listOf("acme/a", "acme/b")

        answers += { _ -> REFUSAL }
        val notAttempted = runner(PromotionPlan(listOf(templateStep, groupStep))).asTree()["not_attempted"] as List<*>
        ((notAttempted.single() as Map<*, *>)["objects"] as List<*>).map { (it as Map<*, *>)["name"] } shouldBe
            listOf("acme/a", "acme/b")
    }

    @Test
    fun `the step's ONE log event holds the operation, step_id, family and both ids in the plan's order`() {
        answers += ::rightAnswer

        val events = captured { runner(PromotionPlan(listOf(groupStep))) }

        val steps = events.filter { it.formattedMessage.startsWith("event=pipeline.promotion.step ") }
        steps.single().formattedMessage shouldBe
            "event=pipeline.promotion.step operation_id=$RUN_ID step_id=1 family=pipeline objects=$PIPELINE_A,$PIPELINE_B outcome=applied"
        events.last().formattedMessage shouldBe "event=pipeline.promotion.run_ended operation_id=$RUN_ID state=completed"
    }

    // ---- r9 §C: a step whose body fails on the SOURCE ------------------------------------------------------------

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
                    ) { stepId, step -> if (step === pipelineStep) failed else client.push(pushOf(step, stepId)) }
            }

        val tree = checkNotNull(run).asTree()
        assertSoftly {
            withClue("one request: the first step's") { sent shouldHaveSize 1 }
            tree["state"] shouldBe "stopped"
            (tree["applied"] as List<*>) shouldHaveSize 1
            tree["stopped"] shouldBe
                mapOf(
                    "step_id" to 2,
                    "family" to "pipeline",
                    "objects" to
                        listOf(
                            mapOf("identity" to listOf(PIPELINE_A), "id" to PIPELINE_A, "name" to "acme/a", "versions" to listOf(3, 5)),
                        ),
                    "kind" to "source_failed",
                    "source_error" to mapOf("code" to "pipeline.execution.not_found", "message" to "Pipeline 'acme/a@3' not found."),
                )
            tree["not_attempted"] shouldBe
                listOf(
                    mapOf(
                        "family" to "dashboard",
                        "objects" to
                            listOf(
                                mapOf("identity" to listOf(DASHBOARD), "id" to DASHBOARD, "name" to "acme/board", "versions" to listOf(2)),
                            ),
                    ),
                )
            tree["remaining_steps"] shouldBe 2
            withClue("the normal events: one per reached step, then the stopped run-end") {
                events.map { it.formattedMessage } shouldBe
                    listOf(
                        "event=pipeline.promotion.step operation_id=$RUN_ID step_id=1 family=template objects=acme/lib outcome=applied",
                        "event=pipeline.promotion.step operation_id=$RUN_ID step_id=2 family=pipeline objects=$PIPELINE_A outcome=source_failed",
                        "event=pipeline.promotion.run_ended operation_id=$RUN_ID state=stopped",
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

    // ---- envelope v1: API step stages with zero key counts --------------------------------------------------

    @Test
    fun `the API answer rule - another route or bad counts - unknown each`() {
        val edits: List<Pair<String, (ObjectNode) -> Unit>> =
            listOf(
                "the answer of another route" to { data ->
                    (arr(data, "objects")[0] as ObjectNode).putArray("identity").add("/ord/v1/y").add("GET")
                },
                "wrong staged count" to { data -> (data["counts"] as ObjectNode).put("staged", 99) },
                "wrong added count" to { data -> (data["counts"] as ObjectNode).put("added", 1) },
            )
        edits.forEach { (name, edit) ->
            withClue(name) {
                answers += { body -> ok(rightData(body).also(edit)) }
                stoppedKind(apiStep) shouldBe (PromotionRun.KIND_UNKNOWN to "unreadable_answer")
            }
        }
    }

    @Test
    fun `the API answer of a staged route has zero key counts anywhere in the run tree`() {
        answers += { body -> ok(rightData(body, visibility = PromotionWire.VISIBILITY_STAGED)) }

        val run = runner(PromotionPlan(listOf(apiStep)))

        run.state shouldBe PromotionRun.STATE_COMPLETED
        val held = PipelineJson.objectMapper().valueToTree<JsonNode>((run.asTree()["applied"] as List<*>).single())
        held.at("/counts/staged").asInt() shouldBe 2
        held.toString().contains("callable_keys") shouldBe false
        held.toString().contains("bound_nodes") shouldBe false
    }

    @Test
    fun `an API step refused is the stopped row, and one never started the not_attempted row`() {
        answers += { _ -> REFUSAL }
        val stopped = runner(PromotionPlan(listOf(apiStep))).asTree()["stopped"] as Map<*, *>
        stopped["family"] shouldBe "api_endpoint"
        stopped["objects"] shouldBe
            listOf(mapOf("identity" to listOf(API_PATH, "GET"), "id" to API_PATH, "name" to API_PATH, "versions" to listOf(1, 2)))

        answers += { _ -> REFUSAL }
        val notAttempted = runner(PromotionPlan(listOf(templateStep, apiStep))).asTree()["not_attempted"] as List<*>
        notAttempted.single() shouldBe
            mapOf(
                "family" to "api_endpoint",
                "objects" to
                    listOf(mapOf("identity" to listOf(API_PATH, "GET"), "id" to API_PATH, "name" to API_PATH, "versions" to listOf(1, 2))),
            )
    }

    @Test
    fun `an API step's ONE log event holds its route key whole, once - a mutation's key with its space`() {
        answers += ::rightAnswer
        val step =
            PlannedStep(
                FamilyKey.API_ENDPOINT,
                listOf(PlannedObject(POST_KEY, POST_KEY, listOf(API_PATH, "POST"))),
                listOf(release(POST_KEY, 1)),
            )

        val events = captured { runner(PromotionPlan(listOf(step))) }

        val line = events.single { it.formattedMessage.startsWith("event=pipeline.promotion.step ") }.formattedMessage
        line shouldBe "event=pipeline.promotion.step operation_id=$RUN_ID step_id=1 family=api_endpoint objects=$POST_KEY outcome=applied"
        line.windowed(POST_KEY.length).count { it == POST_KEY } shouldBe 1
    }

    // ---- harness ------------------------------------------------------------------------------------------

    private val templateStep =
        PlannedStep(FamilyKey.TEMPLATE, listOf(PlannedObject("acme/lib", "acme/lib")), listOf(release("acme/lib", 4)))

    private val pipelineStep =
        PlannedStep(FamilyKey.PIPELINE, listOf(PlannedObject(PIPELINE_A, "acme/a")), listOf(release(PIPELINE_A, 3), release(PIPELINE_A, 5)))

    private val dashboardStep =
        PlannedStep(FamilyKey.DASHBOARD, listOf(PlannedObject(DASHBOARD, "acme/board")), listOf(release(DASHBOARD, 2)))

    /** A GET API's step: one object, its route key the id and the name, releases 1 and 2. */
    private val apiStep =
        PlannedStep(
            FamilyKey.API_ENDPOINT,
            listOf(PlannedObject(API_PATH, API_PATH, listOf(API_PATH, "GET"))),
            listOf(release(API_PATH, 1), release(API_PATH, 2)),
        )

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
        return PromotionRunner().run(plan, RUN_ID, budget) { stepId, step -> client.push(pushOf(step, stepId)) }
    }

    /** The stopped step's kind and reason; a run that did not stop answers its state and null, reported by the caller. */
    private fun stoppedKind(step: PlannedStep): Pair<String?, String?> {
        val run = runner(PromotionPlan(listOf(step)))
        if (run.stopped == null) return run.state to null
        val stopped = run.asTree()["stopped"] as Map<*, *>
        return stopped["kind"] as String? to stopped["reason"] as String?
    }

    private fun pushOf(
        step: PlannedStep,
        stepId: Int,
    ): PromotionWire.PushStep {
        val entries =
            step.releases.map { rel ->
                val identity =
                    if (step.family == FamilyKey.API_ENDPOINT) {
                        val route = checkNotNull(EndpointRouteKey.parse(rel.id))
                        listOf(route.path, route.method.name)
                    } else {
                        listOf(rel.id)
                    }
                val payload = PipelineJson.objectMapper().createObjectNode().put("version", rel.version)
                PromotionWire.StepEntry(
                    identity = identity,
                    version = rel.version,
                    bodyHash = rel.bodyHash,
                    payload = payload,
                    pins = emptyList(),
                )
            }
        val draft =
            PromotionWire.PushStep(
                envelopeVersion = PromotionWire.ENVELOPE_VERSION,
                workspace = "acme",
                sourceEnv = "dev",
                operationId = RUN_ID,
                stepId = stepId,
                planSha256 = "0".repeat(64),
                family = step.family.wire,
                formatVersion = 1,
                entries = entries,
                lakeReferences = emptyList(),
                stageRequired = step.family == FamilyKey.API_ENDPOINT,
                payloadSha256 = "0".repeat(64),
            )
        val withPlan = draft.copy(planSha256 = PromotionWireParser.planSha256(listOf(draft)))
        return withPlan.copy(payloadSha256 = PromotionWireParser.payloadSha256(withPlan))
    }

    /** Builds the valid envelope v1 StepReceipt matching [body]. */
    private fun rightData(
        body: JsonNode,
        created: Boolean = true,
        visibility: String = if (body.path("stage_required").asBoolean()) PromotionWire.VISIBILITY_STAGED else PromotionWire.VISIBILITY_ELIGIBLE,
    ): ObjectNode {
        val mapper = PipelineJson.objectMapper()
        val data =
            mapper
                .createObjectNode()
                .put("envelope_version", 1)
                .put("operation_id", body.path("operation_id").asText())
                .put("step_id", body.path("step_id").asInt())
                .put("plan_sha256", body.path("plan_sha256").asText())
                .put("payload_sha256", body.path("payload_sha256").asText())
                .put("workspace", body.path("workspace").asText())
                .put("family", body.path("family").asText())
                .put("format_version", body.path("format_version").asInt())
        val objects = data.putArray("objects")
        val grouped = body.path("entries").groupBy { it.path("identity").map(JsonNode::asText) }
        var totalAdded = 0
        var totalStaged = 0
        grouped.forEach { (identity, entries) ->
            val row = objects.addObject()
            val idArr = row.putArray("identity")
            identity.forEach(idArr::add)
            row.put("object_created", created)
            val outcomes = row.putArray("outcomes")
            entries.forEach { entry ->
                outcomes
                    .addObject()
                    .put("version", entry.path("version").asInt())
                    .put("body_hash", entry.path("body_hash").asText())
                    .put("result", "added")
                    .put("visibility", visibility)
                totalAdded++
                if (visibility == PromotionWire.VISIBILITY_STAGED) totalStaged++
            }
            row.putObject("metadata")
        }
        data
            .putObject("counts")
            .put("objects", grouped.size)
            .put("added", totalAdded)
            .put("unchanged", 0)
            .put("staged", totalStaged)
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

package co.datapipelines.web.pipelines

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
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

    @AfterEach
    fun stop() {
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

    // ---- harness ------------------------------------------------------------------------------------------

    private val templateStep =
        PlannedStep(FamilyKey.TEMPLATE, listOf(PlannedObject("acme/lib", "acme/lib")), listOf(release("acme/lib", 4)))

    private val pipelineStep =
        PlannedStep(FamilyKey.PIPELINE, listOf(PlannedObject(PIPELINE_A, "acme/a")), listOf(release(PIPELINE_A, 3), release(PIPELINE_A, 5)))

    private val dashboardStep =
        PlannedStep(FamilyKey.DASHBOARD, listOf(PlannedObject(DASHBOARD, "acme/board")), listOf(release(DASHBOARD, 2)))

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
                PipelineJson
                    .objectMapper()
                    .createObjectNode()
                    .put("id", it.id)
                    .put("version", it.version)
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
            runId = RUN_ID,
        )
    }

    /** The right answer to the step [body] carries: one row per object in the order of its first entry. */
    private fun rightData(body: JsonNode): ObjectNode {
        val mapper = PipelineJson.objectMapper()
        val data = mapper.createObjectNode().put("workspace", "acme").put("source_env", "dev")
        val arms = listOf("templates", "pipelines", "endpoints", "parameter_sets", "visualizations", "dashboards")
        arms.forEach { data.put(it, body.path(it).size()) }
        val arm = arms.single { body.path(it).size() > 0 }
        val family = PromotionFamilies.RANKED.single { PromotionFamilies.arm(it) == arm }.wire
        val objects = data.putArray("objects")
        body.path(arm).groupBy { it.path("id").asText() }.forEach { (id, entries) ->
            val row =
                objects
                    .addObject()
                    .put("family", family)
                    .put("id", id)
                    .put("object_created", true)
            row.put("serving_version", entries.last().path("version").asInt())
            val outcomes = row.putArray("outcomes")
            entries.forEach { outcomes.addObject().put("version", it.path("version").asInt()).put("outcome", "added") }
        }
        data
            .putObject("lake_warnings")
            .put("compared", true)
            .put("total", 0)
            .putArray("rows")
        return data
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
        )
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

        val REFUSAL =
            HTTP_CONFLICT to
                """{"schema_version":1,"correlation_id":"c","error":{"code":"pipeline.import.version_conflict",""" +
                """"message":"Version 5 is stored here with another hash.","details":{"version":5}}}"""
    }
}

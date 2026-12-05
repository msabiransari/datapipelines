package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.integration.E2eSession.asSession
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.json.JsonMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.restassured.RestAssured
import io.restassured.config.HttpClientConfig
import io.restassured.config.RestAssuredConfig
import io.restassured.http.ContentType
import io.restassured.response.Response
import io.restassured.specification.RequestSpecification
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.sql.DriverManager
import java.util.UUID

/**
 * **What a failed execution keeps of the end user's id (#1124 r2, design record U9, D7, D9).**
 *
 * The id binds, the query runs, and the database's own error text quotes the bound value: the fixture controls that
 * failure (`CAST(:end_user_id AS INTEGER)` sent a non-numeric marker). After each failed refresh the search is
 * mechanical, never a list of names: every column of every table of the metadata database (one query per table,
 * from the catalogue), every key of the cache store (every value type read), the dashboard's own exchange whole (the
 * configuration answer, the refresh answer's status and headers, every block of its stream as received; #1124 r4), the
 * executions read as a member (the row, the events as JSON and as a stream), and the captured process output from
 * before the configuration request to after the last member read. The marker may remain only in the parameter record
 * of the executions concerned (#1124 r3, D-r3.1), the ones each case has shown to have received it: their
 * `parameters_json`, and the top-level `parameters` member of each one's own `execution_started` event, as stored, as
 * held in the replay cache and as replayed to a member. One function,
 * [markerOutsideAllowance], judges every event element of every store; the self-check case pins its six rows, and
 * the exchange case pins what the sweep hands it of the dashboard's own exchange.
 *
 * - **The floor** (non-vacuity): the same query through the pipeline's own execute route, the marker an ordinary
 *   parameter, stores the marker in its failure — so the failure really quotes the value.
 * - **The root**, **the child the id was passed to**, **a child of a run that received the id but was not passed it**.
 * - **What stays**: a source that did not receive the id keeps its driver text; an authored column projects the id.
 *
 * "Notification" on this path: the platform's only notifications are a schedule's outbox (`ScheduleNotifier`, fed by
 * scheduled runs); a dashboard refresh enqueues none. Its tables are inside the whole-database search.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
    classes = [DatapipelinesApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
@ExtendWith(OutputCaptureExtension::class)
@Suppress("LargeClass") // one walk over one fixture, as the sibling E2Es are
class DashboardEndUserDiagnosticsE2eTest {
    @LocalServerPort
    private var port: Int = 0

    private val mapper = ObjectMapper()

    /**
     * The one strict reader (#1124 r5, D-r5.5): it refuses a duplicate member at any depth and anything after the first
     * value, so a tree it returns lost nothing of the text it read. Every input the sweep judges is read here.
     */
    private val strict: ObjectMapper =
        JsonMapper
            .builder()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build()

    @Test
    @Order(1)
    fun `fixture - five pipelines saved through REST, one child pinned by two parents, five boards, one dashboard key`() {
        seedSource()
        seedPeople()
        seedKey()
        registerDatasource()
        TEMPLATES.forEach { (id, body) -> createTemplate(id, body) }
        listOf(FAIL, PLAIN_FAIL, ECHO).forEach { name -> createPipeline(name, PIPELINES.getValue(name)) }
        listOf(FAIL, PLAIN_FAIL, ECHO).forEach(::releasePipelineBySql)
        listOf(PARENT, PARENT_NO_PASS).forEach { name -> createPipeline(name, PIPELINES.getValue(name)) }
        listOf(PARENT, PARENT_NO_PASS).forEach(::releasePipelineBySql)
        seedVisualization()
        BOARDS.forEach { (id, pipeline) -> seedBoard(id, pipeline) }
        bindKey()
    }

    @Test
    @Order(2)
    fun `the floor - the pipeline's own execute route with the marker as an ordinary parameter stores it in its failure`() {
        val pipelineId = idOf(FAIL)
        val response =
            admin()
                .contentType(ContentType.JSON)
                .accept("text/event-stream")
                .body("""{"parameters": {"end_user_id": "$FLOOR_MARKER"}}""")
                .post("/api/v1/pipelines/$pipelineId/execute")
        withClue(response.asString().take(EXCERPT)) { response.asString() shouldContain "pipeline_failed" }
        val hits = databaseSweep(FLOOR_MARKER).hits
        println("C2-FLOOR hits=$hits")
        // The execution's stored failure quotes the bound value: the driver's text names it.
        withClue("hits: $hits") { hits.keys shouldContain "public.pipeline_executions.error_json" }
        // The floor run is not a dashboard's: with NO execution concerned, nothing of it is allowed — its start event
        // and its parameters_json are hits outside the allowance (#1124 r3).
        val floor = parameterHolders(FLOOR_MARKER).single()
        awaitTerminal(listOf(floor))
        awaitStartEvent(floor)
        val outside = databaseLeaks(FLOOR_MARKER, databaseSweep(FLOOR_MARKER), emptySet())
        println("C2-FLOOR-EMPTY-SET $outside")
        withClue("outside the allowance: $outside") {
            outside shouldContain "database execution_events $STARTED of $floor"
            outside shouldContain "$OUTSIDE_ELIGIBLE[$floor]"
        }
    }

    @Test
    @Order(3)
    fun `the root - a source that received the id fails after binding and keeps the id only in its input parameters`(
        output: CapturedOutput,
    ) {
        val start = output.length
        val run = refresh(FAIL_BOARD, ROOT_MARKER)
        withClue(run.raw.take(EXCERPT)) { run.raw shouldContain "source_failed" }
        val family = familyOf(run.refreshId)
        family.size shouldBe 1
        awaitTerminal(family)
        // The id really reached the execution: its own stored parameters hold it (D9), and so does its own start
        // event's parameter list, which the documents name (D-r3.1). Only what is shown here is eligible.
        val eligible = eligibleOf(ROOT_MARKER, family)
        assertKeptOnlyInParameters(ROOT_MARKER, run, family, eligible, output, start)
        // G10: a line holding the marker written after the last member read is inside the window the sweep reads.
        val late = "C2-G10 written after the last member read: $ROOT_MARKER"
        val planted = sweep(ROOT_MARKER, run, family, eligible, output, start) { println(late) }
        println("C2-G10 entries=${planted.size} ${planted.map { it.replace(ROOT_MARKER, ROOT_MARKER.take(MARKER_PREFIX)) }}")
        withClue("G10: ${planted.size} entries") { planted shouldBe listOf("process output: [$late]") }
    }

    @Test
    @Order(4)
    fun `the child - a PIPELINE node passes the id to a child that fails, and neither keeps it outside parameters`(
        output: CapturedOutput,
    ) {
        val start = output.length
        val run = refresh(PARENT_BOARD, CHILD_MARKER)
        withClue(run.raw.take(EXCERPT)) { run.raw shouldContain "source_failed" }
        val family = familyOf(run.refreshId)
        family.size shouldBe 2
        awaitTerminal(family)
        assertKeptOnlyInParameters(CHILD_MARKER, run, family, eligibleOf(CHILD_MARKER, family), output, start)
    }

    @Test
    @Order(5)
    fun `a child of a run that received the id reports bounded too, even when the parent did not pass the id on`(output: CapturedOutput) {
        val start = output.length
        val run = refresh(PARENT_NO_PASS_BOARD, NOPASS_MARKER)
        withClue(run.raw.take(EXCERPT)) { run.raw shouldContain "source_failed" }
        val family = familyOf(run.refreshId)
        family.size shouldBe 2
        val child = family.single { parentOf(it) != null }
        parametersOf(child).containsKey(END_USER_ID) shouldBe false
        // The child's own failure is the bounded form: a code, never the database's text.
        val error = errorOf(child)
        withClue(error) {
            error.length shouldBeGreaterThan 2
            error.contains(PLAIN_DRIVER_TEXT) shouldBe false
        }
        // The mixed family (#1124 r4, Q2): the root received the id, its child did not; the whole family is swept with
        // the root alone eligible.
        awaitTerminal(family)
        val root = family.single { parentOf(it) == null }
        awaitStartEvent(child)
        withClue("the child $child did not receive the id") {
            parametersTextOf(child).contains(NOPASS_MARKER) shouldBe false
            startedParametersOf(child).has(END_USER_ID) shouldBe false
        }
        val eligible = eligibleOf(NOPASS_MARKER, listOf(root))
        assertKeptOnlyInParameters(NOPASS_MARKER, run, family, eligible, output, start)
        childStoresControl(NOPASS_MARKER, run, family, eligible, output, start, child)
        val sweepAgain = { sweep(NOPASS_MARKER, run, family, eligible, output, start) }
        val named = listOf("$REPLAY_PREFIX$NOPASS_MARKER", "$REPLAY_PREFIX$root $NOPASS_MARKER")
        plantedKeysControl("C2-KEYS", NOPASS_MARKER, named, CLEAN_ELEMENT, sweepAgain)
        val failed = """{"eventId":3,"eventName":"node_failed","payload":{"error":"$NOPASS_MARKER"}}"""
        plantedKeysControl("C2-LINEBREAK", NOPASS_MARKER, listOf("$REPLAY_PREFIX$root (list)\n$REPLAY_PREFIX$root"), failed, sweepAgain)
    }

    @Test
    @Order(6)
    fun `what stays - a source that did not receive the id keeps its driver text, an authored column projects the id`() {
        val plain = refresh(PLAIN_BOARD, "plain-viewer")
        withClue(plain.raw.take(EXCERPT)) { plain.raw shouldContain "source_failed" }
        val failure = errorOf(familyOf(plain.refreshId).single())
        withClue(failure) { failure shouldContain PLAIN_DRIVER_TEXT }

        val echoed = refresh(ECHO_BOARD, ECHO_MARKER)
        withClue(echoed.raw.take(EXCERPT)) { echoed.raw shouldContain "refresh_completed" }
        echoed.whoCells() shouldBe listOf(ECHO_MARKER)
    }

    @Test
    @Order(7)
    fun `the allowance - one function judges every event element, exactly one member of one event of the runs concerned`() {
        val marker = "MARKER-SELF-71c0-END-USER"
        val mine = "e0e90000-0000-0000-0000-000000000001"
        val other = "e0e90000-0000-0000-0000-000000000002"
        val concerned = setOf(mine)

        fun element(
            type: String,
            payload: Map<String, Any>,
            beside: Map<String, Any> = emptyMap(),
        ): JsonNode = mapper.valueToTree(mapOf("eventId" to 1, "eventName" to type, "payload" to payload) + beside)
        val holds = mapOf(END_USER_ID to marker)
        val rows =
            listOf(
                Triple("S1 the start event, the marker only in parameters", element(STARTED, mapOf("parameters" to holds)) to mine, false),
                Triple(
                    "S2 the start event, the marker also in another top-level member",
                    element(STARTED, mapOf("parameters" to holds, "inputs" to holds)) to mine,
                    true,
                ),
                Triple("S3 another type with a parameters member", element("node_failed", mapOf("parameters" to holds)) to mine, true),
                Triple("S4 the start event of an execution not concerned", element(STARTED, mapOf("parameters" to holds)) to other, true),
                Triple(
                    "S5 a parameters member one level deeper in the payload",
                    element(STARTED, mapOf("parameters" to mapOf("x" to 1), "node" to mapOf("parameters" to holds))) to mine,
                    true,
                ),
                Triple(
                    "S6 a member beside the payload",
                    element(STARTED, mapOf("parameters" to holds), beside = mapOf("parameters" to holds)) to mine,
                    true,
                ),
            )
        val judged =
            rows.map { (name, event, leak) ->
                val (node, execution) = event
                val type = node.path("eventName").asText()
                "$name: leak=${markerOutsideAllowance(type, execution, node, "payload", marker, concerned)} (required leak=$leak)"
            }
        println("C2-SELF ${judged.joinToString(" | ")}")
        withClue(judged.joinToString("\n")) {
            judged.filterNot { it.endsWith("leak=true (required leak=true)") || it.endsWith("leak=false (required leak=false)") } shouldBe
                emptyList<String>()
        }
    }

    @Test
    @Order(8)
    fun `the exchange - every part of the dashboard's own exchange reaches the one rule, with nothing allowed`() {
        val marker = "MARKER-XCHG-3e5a-END-USER"
        // Every row is computed through the function the real sweeps call, then the whole table is judged at once.
        val judged =
            exchangeRows(marker).map { row ->
                val verdict = exchangeLeaks(marker, row.config, row.refresh)
                val countsHold = !row.countsEqual || verdict.blocks == verdict.frames
                val holds = verdict.places == row.required && countsHold
                "${row.name}: ${if (holds) "ok" else "WRONG"} places=${verdict.places} blocks=${verdict.blocks} " +
                    "frames=${verdict.frames} (required places=${row.required}${if (row.countsEqual) ", blocks = frames" else ""})"
            }
        println("C2-EXCHANGE ${judged.joinToString(" | ").replace(marker, marker.take(MARKER_PREFIX))}")
        withClue(judged.joinToString("\n")) { judged.filter { ": WRONG " in it } shouldBe emptyList<String>() }
    }

    @Test
    @Order(9)
    fun `the readers - each judges the whole answer of the requested execution, and a cache key's name is a place`() {
        val marker = READ_MARKER
        // Every row is computed through the judging function the real sweep calls, then the whole table is judged at once.
        val rows = streamRows(marker) + eventsRows(marker) + rowReadRows(marker) + cacheRows(marker) + storedRows(marker)
        val judged =
            rows.map { row ->
                val places = row.judge()
                val holds = places.sorted() == row.required.sorted()
                "${row.name}: ${if (holds) "ok" else "WRONG"} places=$places (required places=${row.required})"
            }
        println("C2-READERS rows=${rows.size} ${judged.joinToString(" | ").replace(marker, marker.take(MARKER_PREFIX))}")
        withClue(judged.joinToString("\n")) { judged.filter { ": WRONG " in it } shouldBe emptyList<String>() }
    }

    // ------------------------------------------------------------------------- the sweep

    /** The sweep below, required empty: every place it names is one line of the failure. */
    private fun assertKeptOnlyInParameters(
        marker: String,
        run: Run,
        family: List<String>,
        allowed: Set<String>,
        output: CapturedOutput,
        start: Int,
    ) {
        val wrong = sweep(marker, run, family, allowed, output, start)
        withClue("the marker outside the executions' input parameters:\n${wrong.joinToString("\n")}") {
            wrong shouldBe emptyList<String>()
        }
    }

    /**
     * Every place the marker is searched, every disagreement collected and RETURNED, so a regression names every place
     * it reaches and a control can compare the whole list. The [allowed] executions — the ones the case has just shown to
     * have received the id — may hold the marker in their parameter record and nowhere else: `parameters_json` and
     * §10.2's read `data.parameters`; and, judged by [markerOutsideAllowance] in every store, the top-level `parameters`
     * of each one's own `execution_started` event (rest-api §6.4.1). Any other member of any event, any other column or
     * key, any part of the dashboard's own exchange, is a leak. The process output is read from [start] (taken before
     * the configuration request) to after the last member read and after [afterReads], which does nothing by default.
     */
    private fun sweep(
        marker: String,
        run: Run,
        family: List<String>,
        allowed: Set<String>,
        output: CapturedOutput,
        start: Int,
        afterReads: () -> Unit = {},
    ): List<String> {
        awaitTerminal(family)
        val wrong = mutableListOf<String>()
        val database = databaseSweep(marker)
        wrong += databaseLeaks(marker, database, allowed)
        val cache = cacheSweep(marker)
        wrong += cacheLeaks(marker, cache, allowed)
        val exchange = exchangeLeaks(marker, run.config, run.refresh)
        wrong += exchange.places
        if (exchange.blocks != exchange.frames) wrong += "the dashboard's stream: ${exchange.blocks} blocks, ${exchange.frames} frames"
        family.forEach { id ->
            val read = readLeaks(marker, id, allowed)
            wrong += read.places
            wrong += presenceGaps(id, read)
        }
        if (database.tables == 0) wrong += "no table of the metadata database was read"
        if (cache.keys == 0) wrong += "the cache store held no key"
        afterReads()
        val log = output.substring(start)
        if (log.isEmpty()) wrong += "no process output was captured for the exchange"
        if (log.contains(marker)) wrong += "process output: ${log.lines().filter { it.contains(marker) }.map { it.take(EXCERPT) }}"
        println(
            "C2-SWEEP marker=${marker.take(MARKER_PREFIX)} tables=${database.tables} columns=${database.columns} " +
                "rows=${database.rows} cacheKeys=${cache.keys} blocks=${exchange.blocks} frames=${exchange.frames} " +
                "executions=${family.size} eligible=${allowed.size} databaseHits=${database.hits} " +
                "cacheHits=${cache.hits.map { it.replace(marker, marker.take(MARKER_PREFIX)) }}",
        )
        return wrong
    }

    /** What the sweep found in the dashboard's own exchange: the places, and the stream's blocks and frames counted. */
    private data class ExchangeVerdict(
        val places: List<String>,
        val blocks: Int,
        val frames: Int,
    )

    /**
     * The dashboard's own exchange, judged by [markerOutsideAllowance] with no execution, so nothing in it is allowed:
     * the configuration answer as one element (status, every header, the body as received), the refresh answer's
     * status and headers as one element, and every block of the stream as received, each one frame of [sseFrames]
     * (its `raw` text, `id`, `event`, `data` and `other` lines). The real sweeps and the exchange case call this one
     * function; nothing of the exchange is compared by a second, separate text search.
     */
    private fun exchangeLeaks(
        marker: String,
        config: Answer,
        refresh: Answer,
    ): ExchangeVerdict {
        val places = mutableListOf<String>()
        if (markerOutsideAllowance("", null, answerNode(config, withBody = true), "body", marker, emptySet())) {
            places += CONFIG_PLACE
        }
        if (markerOutsideAllowance("", null, answerNode(refresh, withBody = false), "body", marker, emptySet())) {
            places += "refresh answer status and headers"
        }
        val frames = sseFrames(refresh.body)
        frames.forEachIndexed { index, frame ->
            val event = frame.path("event").asText(NO_EVENT)
            if (markerOutsideAllowance(event, null, frame, "data", marker, emptySet())) places += "stream frame #$index $event"
        }
        return ExchangeVerdict(places, sseBlocks(refresh.body).size, frames.size)
    }

    /** One answer as one element: its status, every header, and its body when [withBody]. */
    private fun answerNode(
        answer: Answer,
        withBody: Boolean,
    ): ObjectNode {
        val node = mapper.createObjectNode().put("status", answer.status)
        val headers = node.putArray("headers")
        answer.headers.forEach { headers.add(it) }
        if (withBody) node.put("body", answer.body)
        return node
    }

    /**
     * Made-up exchanges for the exchange case: a clean configuration answer, a clean refresh answer whose stream has ids
     * on every frame, a heartbeat comment block and a block with no event name; each row puts the marker in one place.
     * A row's offending block comes first, so its frame is `#0` under any parser that keeps it.
     */
    private fun exchangeRows(marker: String): List<ExchangeRow> {
        val config = Answer(OK, listOf("Content-Type: application/json", "Vary: Origin"), """{"data":{"configuration_id":"cfg-1"}}""")
        val clean =
            listOf(
                "id:0\nevent:refresh_started\ndata:{\"refresh_id\":\"r-1\"}",
                ":heartbeat",
                "id:1\nevent:visualization_data\ndata:{\"bindings\":{\"cells.who\":[\"someone\"]}}",
                "data:{\"note\":\"no event name\"}",
                "id:2\nevent:refresh_completed\ndata:{}",
            )
        val headers = listOf("Content-Type: text/event-stream", "Cache-Control: no-cache")

        fun stream(first: String? = null) = (listOfNotNull(first) + clean).joinToString("\n\n", postfix = "\n\n")

        fun refresh(first: String? = null) = Answer(OK, headers, stream(first))
        val split = "id:8\nevent:source_failed\ndata:{\"error\":\"${marker.take(SPLIT_AT)}\ndata:${marker.drop(SPLIT_AT)}\"}"
        return listOf(
            ExchangeRow(
                "G1 the id line",
                config,
                refresh("id:$marker\nevent:refresh_started\ndata:{}"),
                listOf("stream frame #0 refresh_started"),
            ),
            ExchangeRow("G2 a comment-only block", config, refresh(": $marker"), listOf("stream frame #0 $NO_EVENT")),
            ExchangeRow("G3 a block with no event name", config, refresh("data:{\"x\":\"$marker\"}"), listOf("stream frame #0 $NO_EVENT")),
            ExchangeRow(
                "G4 one more field line",
                config,
                refresh("id:9\nevent:source_progress\nretry:$marker\ndata:{}"),
                listOf("stream frame #0 source_progress"),
            ),
            ExchangeRow("G5 the marker split over two data lines", config, refresh(split), listOf("stream frame #0 source_failed")),
            ExchangeRow("G6 the configuration body", config.copy(body = """{"data":{"x":"$marker"}}"""), refresh(), listOf(CONFIG_PLACE)),
            ExchangeRow(
                "G7 a configuration header",
                config.copy(headers = config.headers + "X-Trace: $marker"),
                refresh(),
                listOf(CONFIG_PLACE),
            ),
            ExchangeRow(
                "G8 a refresh header",
                config,
                refresh().copy(headers = headers + "X-Trace: $marker"),
                listOf("refresh answer status and headers"),
            ),
            ExchangeRow("G9 no marker anywhere", config, refresh(), emptyList(), countsEqual = true),
        )
    }

    /**
     * The control on the mixed family's own stores (#1124 r4, Q2): the marker written under `end_user_id` into the
     * child's `parameters_json`, the `parameters` of its stored `execution_started` row and the `payload.parameters` of
     * that element of its replay list. With the root alone eligible, ONE sweep must report exactly six places, nothing
     * of the root: the child's `parameters_json` (H1), its row read (H2), its stored start event (H3), its events read
     * as JSON (H4), its replay list (H5) and its events read as a stream (H6). The three values are put back and the
     * sweep is empty again. Both lists are judged by one assertion.
     */
    private fun childStoresControl(
        marker: String,
        run: Run,
        family: List<String>,
        eligible: Set<String>,
        output: CapturedOutput,
        start: Int,
        child: String,
    ) {
        val key = "$REPLAY_PREFIX$child"
        val savedParameters = parametersTextOf(child)
        val savedPayload = startedPayloadTextOf(child)
        val list = redisList(key)
        val index = list.indexOfFirst { mapper.readTree(it).path("eventName").asText() == STARTED }
        withClue("$key holds no $STARTED element: $list") { (index >= 0) shouldBe true }
        val savedElement = list[index]
        val planted =
            try {
                sql(
                    "UPDATE pipeline_executions SET parameters_json = jsonb_set(parameters_json, '{$END_USER_ID}', " +
                        "to_jsonb('$marker'::text)) WHERE execution_id = '$child'",
                )
                sql(
                    "UPDATE execution_events SET payload_json = jsonb_set(payload_json, '{parameters,$END_USER_ID}', " +
                        "to_jsonb('$marker'::text)) WHERE execution_id = '$child' AND event_type = '$STARTED'",
                )
                redisSet(key, index, withEndUser(savedElement, marker))
                withClue("the marker was written into the child's three values") {
                    parametersOf(child)[END_USER_ID] shouldBe marker
                    startedEndUserOf(child) shouldBe marker
                }
                sweep(marker, run, family, eligible, output, start)
            } finally {
                sql(
                    "UPDATE pipeline_executions SET parameters_json = '${savedParameters.replace("'", "''")}'::jsonb " +
                        "WHERE execution_id = '$child'",
                )
                sql(
                    "UPDATE execution_events SET payload_json = '${savedPayload.replace("'", "''")}'::jsonb " +
                        "WHERE execution_id = '$child' AND event_type = '$STARTED'",
                )
                redisSet(key, index, savedElement)
            }
        val putBack = sweep(marker, run, family, eligible, output, start)
        val expected =
            listOf(
                "$OUTSIDE_ELIGIBLE[$child]",
                "GET /executions/$child whole",
                "database execution_events $STARTED of $child",
                "GET /executions/$child/events $STARTED",
                "cache key $key (list)",
                "GET /executions/$child/events (stream) $STARTED",
            )
        val masked = { places: List<String> -> places.map { it.replace(marker, marker.take(MARKER_PREFIX)) } }
        println("C2-CONTROL planted=${masked(planted)} putBack=${masked(putBack)}")
        val verdict =
            listOfNotNull(
                "planted: ${masked(planted)}, required exactly ${masked(expected)} in any order".takeUnless {
                    planted.sorted() == expected.sorted()
                },
                "put back: ${masked(putBack)}, required empty".takeUnless { putBack.isEmpty() },
            )
        withClue(verdict.joinToString("\n")) { verdict shouldBe emptyList<String>() }
    }

    /** One replay element with [marker] under `end_user_id` in its `payload.parameters`. */
    private fun withEndUser(
        element: String,
        marker: String,
    ): String {
        val node = mapper.readTree(element)
        val payload = node.path("payload") as ObjectNode
        val parameters = payload.get("parameters") as? ObjectNode ?: payload.putObject("parameters")
        parameters.put(END_USER_ID, marker)
        return node.toString()
    }

    /**
     * The live key controls (#1124 r5, D-r5.9 and the cache reply): [keys] written into the test's own cache, each a
     * list holding [element], then ONE sweep ([sweepAgain], the root alone eligible) must report exactly those keys,
     * and after they are deleted the sweep is empty again. `C2-KEYS`: `dp:events:<marker>` and `dp:events:<root>
     * <marker>` (one key, with the space), each with one clean element: a key whose name holds the marker is a place
     * whatever it contains. `C2-LINEBREAK`: one key whose name is the root's exact hit line, a line break, and the root's
     * key again, holding the marker in a clean-looking element: the sweep's reply keeps the key whole, so it is never
     * read as the root's own line. Both lists are judged by one assertion.
     */
    private fun plantedKeysControl(
        label: String,
        marker: String,
        keys: List<String>,
        element: String,
        sweepAgain: () -> List<String>,
    ) {
        val planted =
            try {
                keys.forEach { key -> redis("RPUSH", key, element) shouldBe "1" }
                sweepAgain()
            } finally {
                keys.forEach { key -> redis("DEL", key) }
            }
        val putBack = sweepAgain()
        val expected = keys.map { "cache key $it (list)" }
        val masked = { places: List<String> -> places.map { it.replace(marker, marker.take(MARKER_PREFIX)) } }
        println("$label planted=${masked(planted)} putBack=${masked(putBack)}")
        val verdict =
            listOfNotNull(
                "planted: ${masked(planted)}, required exactly ${masked(expected)} in any order".takeUnless {
                    planted.sorted() == expected.sorted()
                },
                "put back: ${masked(putBack)}, required empty".takeUnless { putBack.isEmpty() },
            )
        withClue(verdict.joinToString("\n")) { verdict shouldBe emptyList<String>() }
    }

    /** One command to the test's own cache store; its reply, trimmed. */
    private fun redis(vararg command: String): String {
        val result = SharedE2e.redis.execInContainer("redis-cli", *command)
        withClue("${command.first()}: ${result.stdout} ${result.stderr}") { result.exitCode shouldBe 0 }
        return result.stdout.trim()
    }

    /** One row of the readers case: its name, the places it requires, and the judging call over its made-up input. */
    private class ReaderRow(
        val name: String,
        val required: List<String>,
        val judge: () -> List<String>,
    )

    /** A start payload as the product writes it (`SseEventProjection`), naming [execution]; [before] and [after] add members. */
    private fun startPayload(
        marker: String,
        execution: String? = READ_ROOT,
        before: String? = null,
        after: String? = null,
    ): String =
        listOfNotNull(
            execution?.let { "\"execution_id\":\"$it\"" },
            before,
            """"pipeline_id":"p","pipeline_version":1,"started_at":"t","parameters":{"$END_USER_ID":"$marker"},"correlation_id":"c"""",
            after,
        ).joinToString(",", prefix = "{", postfix = "}")

    /** The member's stream read: the start block of each row, then one clean `node_started` block; `ROOT` eligible. */
    private fun streamRows(marker: String): List<ReaderRow> {
        val n = startPayload(marker)
        val block = "id:1\nevent:$STARTED\ndata:"
        val at = { id: String -> "GET /executions/$id/events (stream)" }

        fun row(
            name: String,
            start: String,
            required: List<String> = listOf("${at(READ_ROOT)} $STARTED"),
            requested: String = READ_ROOT,
            headers: List<String> = SSE_HEADERS,
        ) = ReaderRow(name, required) {
            val body = listOf(start, "id:2\nevent:node_started\ndata:$NODE_DATA").joinToString("\n\n", postfix = "\n\n")
            streamJudge(marker, requested, Answer(OK, headers, body), setOf(READ_ROOT)).places
        }
        return listOf(
            row("M1 as described", block + n, emptyList()),
            row("M2 the marker is the only id value", "id:$marker\nevent:$STARTED\ndata:$n"),
            row("M3 two id lines, the first holds the marker", "id:$marker\n$block$n"),
            row("M4 two event lines, the first holds the marker", "id:1\nevent:$marker\nevent:$STARTED\ndata:$n"),
            row("M5 a duplicate sibling member", block + startPayload(marker, after = "\"sibling\":\"$marker\",\"sibling\":\"clear\"")),
            row("M6 an earlier second parameters member", block + startPayload(marker, before = "\"parameters\":{\"other\":\"$marker\"}")),
            row("M7 a duplicate one level down", block + startPayload(marker, after = "\"node\":{\"a\":\"$marker\",\"a\":\"clear\"}")),
            row("M8 text after the payload on the data line", "$block$n {\"x\":\"$marker\"}"),
            row("M9 the payload names another execution", block + startPayload(marker, READ_OTHER)),
            row("M10 the payload names no execution", block + startPayload(marker, null)),
            row("M11 a comment line", "$block$n\n: $marker"),
            row("M12 a retry line", "$block$n\nretry:$marker"),
            row(
                "M13 requested OTHER, its own payload",
                block + startPayload(marker, READ_OTHER),
                listOf("${at(READ_OTHER)} $STARTED"),
                READ_OTHER,
            ),
            row(
                "M14 a header of the answer",
                block + n,
                listOf("${at(READ_ROOT)} answer status and headers"),
                headers = SSE_HEADERS + "X-Trace: $marker",
            ),
        )
    }

    /** The member's events read as JSON: one start event and one clean `node_started` event; `ROOT` eligible. */
    private fun eventsRows(marker: String): List<ReaderRow> {
        val start = { data: String -> """{"event_id":1,"event":"$STARTED","timestamp":"t","data":$data}""" }
        val node = """{"event_id":2,"event":"node_started","timestamp":"t","data":$NODE_DATA}"""
        val n = startPayload(marker)
        val at = { id: String -> "GET /executions/$id/events" }
        val started = listOf("${at(READ_ROOT)} $STARTED")
        val refused = listOf("${at(READ_ROOT)} answer refused")

        fun page(
            events: String = "${start(n)},$node",
            execution: String? = READ_ROOT,
            before: String? = null,
            nextAfter: String = "2",
        ) = listOfNotNull(execution?.let { "\"execution_id\":\"$it\"" }, before, "\"events\":[$events]", "\"next_after\":$nextAfter")
            .joinToString(",", prefix = "{\"data\":{", postfix = ",\"has_more\":false}}")

        fun row(
            name: String,
            body: String,
            required: List<String>,
            requested: String = READ_ROOT,
            headers: List<String> = JSON_HEADERS,
        ) = ReaderRow(name, required) { eventsJudge(marker, requested, Answer(OK, headers, body), setOf(READ_ROOT)).places }
        val failed = """{"event_id":9,"event":"node_failed","timestamp":"t","data":{"error":"$marker"}}"""
        val startWith = { members: String -> """{"event_id":1,"event":"$STARTED","timestamp":"t",$members}""" }
        val trace = "X-Trace: $marker"
        val earlierEvent = """{"event_id":1,"event":"$marker","event":"$STARTED","timestamp":"t","data":$n}"""
        return listOf(
            row("J1 as described", page(), emptyList()),
            row(
                "J2 requested OTHER, the answer names ROOT",
                page(),
                listOf("${at(READ_OTHER)} answer names $READ_ROOT", "${at(READ_OTHER)} $STARTED"),
                READ_OTHER,
            ),
            row("J3 the answer names OTHER", page(execution = READ_OTHER), listOf("${at(READ_ROOT)} answer names $READ_OTHER") + started),
            row(
                "J4 the answer names no execution",
                page(execution = null),
                listOf("${at(READ_ROOT)} answer names $NO_EXECUTION") + started,
            ),
            row("J5 an earlier second events member", page(before = "\"events\":[$failed]"), refused),
            row("J6 an earlier second data member", page("${startWith("\"data\":{\"x\":\"$marker\"},\"data\":$n")},$node"), refused),
            row("J7 an earlier second event member", page("$earlierEvent,$node"), refused),
            row("J8 text after the answer", page() + " \"$marker\"", refused),
            row("J9 the start payload names OTHER", page("${start(startPayload(marker, READ_OTHER))},$node"), started),
            row("J10 a header of the answer", page(), listOf("${at(READ_ROOT)} answer status and headers"), headers = JSON_HEADERS + trace),
            row("J11 the marker in next_after", page(nextAfter = "\"$marker\""), listOf("${at(READ_ROOT)} beside its events")),
            row(
                "J12 the marker in node_started",
                page("${start(n)},${node.replace("read", marker)}"),
                listOf("${at(READ_ROOT)} node_started"),
            ),
            row("J13 the start payload names no execution", page("${start(startPayload(marker, null))},$node"), started),
        )
    }

    /** The member's row read; `ROOT` eligible. */
    private fun rowReadRows(marker: String): List<ReaderRow> {
        val holds = """{"$END_USER_ID":"$marker"}"""
        val root = "GET /executions/$READ_ROOT"
        val other = "GET /executions/$READ_OTHER"

        fun body(
            execution: String? = READ_ROOT,
            before: String? = null,
            parameters: String = holds,
            error: String = "null",
            outer: String = "",
        ) = listOfNotNull(execution?.let { "\"execution_id\":\"$it\"" }, before, "\"status\":\"FAILED\"", "\"parameters\":$parameters")
            .joinToString(",", prefix = "{$outer\"data\":{", postfix = ",\"error\":$error}}")

        fun row(
            name: String,
            answer: String,
            required: List<String>,
            requested: String = READ_ROOT,
            headers: List<String> = JSON_HEADERS,
        ) = ReaderRow(name, required) { rowReadJudge(marker, requested, Answer(OK, headers, answer), setOf(READ_ROOT)) }
        return listOf(
            row("R1 as described", body(), emptyList()),
            row("R2 the marker in the error", body(error = """{"message":"$marker"}"""), listOf("$root beside its parameters")),
            row("R3 an earlier second error member", body(before = "\"error\":\"$marker\""), listOf("$root answer refused")),
            row("R4 an earlier second data member", body(outer = "\"data\":{\"x\":\"$marker\"},"), listOf("$root answer refused")),
            row("R5 text after the answer", body() + " \"$marker\"", listOf("$root answer refused")),
            row("R6 the answer names OTHER", body(READ_OTHER), listOf("$root answer names $READ_OTHER", "$root whole")),
            row("R7 requested OTHER, the answer names OTHER", body(READ_OTHER), listOf("$other whole"), READ_OTHER),
            row(
                "R8 as R7, an earlier second parameters member",
                body(READ_OTHER, "\"parameters\":$holds", "{}"),
                listOf("$other answer refused"),
                READ_OTHER,
            ),
            row("R9 a header of the answer", body(), listOf("$root answer status and headers"), headers = JSON_HEADERS + "X: $marker"),
            row("R10 the answer names no execution", body(null), listOf("$root answer names $NO_EXECUTION", "$root whole")),
        )
    }

    /** The cache: hit lines as the sweep's script prints them; `dp:events:ROOT` is the start element and a clean one. */
    private fun cacheRows(marker: String): List<ReaderRow> {
        val s = { payload: String -> """{"eventId":1,"eventName":"$STARTED","payload":$payload}""" }
        val f = """{"eventId":2,"eventName":"node_started","payload":$NODE_DATA}"""
        val failed = """{"eventId":3,"eventName":"node_failed","payload":{"execution_id":"$READ_ROOT","error":"$marker"}}"""
        val n = startPayload(marker)
        val rootKey = "$REPLAY_PREFIX$READ_ROOT"
        val exact = "$rootKey (list)"

        fun row(
            name: String,
            hit: String,
            lists: Map<String, List<String>> = emptyMap(),
            root: List<String> = listOf(s(n), f),
            clean: Boolean = false,
            reply: String? = null,
        ) = ReaderRow(name, if (clean) emptyList() else listOf("cache key $hit")) {
            val all = mapOf(rootKey to root) + lists
            cacheJudge(marker, reply?.let { cacheSweepOf(it).hits } ?: listOf(hit), setOf(READ_ROOT)) { key -> all[key].orEmpty() }
        }
        val broken = "$exact\n$rootKey"
        val brokenReply = mapper.writeValueAsString(listOf("9", "$broken (list)", exact))
        val brokenList = repliedStrings(mapper.writeValueAsString(listOf("${s(n)}\n${s(n)}", f))).orEmpty()
        val otherKey = "$REPLAY_PREFIX$READ_OTHER"
        return listOf(
            row("C1 the exact line of the eligible execution", exact, clean = true),
            row("C2 the marker in the key's name", "$REPLAY_PREFIX$marker (list)", mapOf("$REPLAY_PREFIX$marker" to listOf(f))),
            row("C3 the eligible id, a space, the marker", "$rootKey $marker (list)", mapOf("$rootKey $marker" to listOf(f))),
            row("C4 the eligible id, a space, a word", "$rootKey extra (list)", mapOf("$rootKey extra" to listOf(f, failed))),
            row("C5 an earlier second payload member", exact, root = listOf(s("{\"x\":\"$marker\"},\"payload\":$n"), f)),
            row("C6 text after the element", exact, root = listOf("${s(n)} {\"x\":\"$marker\"}", f)),
            row("C7 the start payload names OTHER", exact, root = listOf(s(startPayload(marker, READ_OTHER)), f)),
            row("C8 the list of OTHER", "$otherKey (list)", mapOf(otherKey to listOf(s(startPayload(marker, READ_OTHER)), f))),
            row("C9 a string under the eligible key", "$rootKey (string)"),
            row("C10 the marker in a node_failed error", exact, root = listOf(s(n), failed)),
            row("C11 the start payload names no execution", exact, root = listOf(s(startPayload(marker, null)), f)),
            row("C12 a key holding a line break, then the eligible key", "$broken (list)", reply = brokenReply),
            row("C13 an element holding a line break between two start elements", exact, root = brokenList),
        )
    }

    /** The stored rows, as `to_jsonb` gives them; `ROOT` eligible. */
    private fun storedRows(marker: String): List<ReaderRow> {
        fun row(
            name: String,
            execution: String,
            payload: String,
            leak: Boolean,
        ) = ReaderRow(name, if (leak) listOf("database execution_events $STARTED of $execution") else emptyList()) {
            val text = """{"execution_id":"$execution","event_id":1,"event_type":"$STARTED","timestamp":"t","payload_json":$payload}"""
            storedRowsLeaks(marker, listOf(StoredRow(execution, STARTED, text)), setOf(READ_ROOT))
        }
        return listOf(
            row("D1 the row of ROOT", READ_ROOT, startPayload(marker), leak = false),
            row("D2 the row of ROOT, its payload names OTHER", READ_ROOT, startPayload(marker, READ_OTHER), leak = true),
            row("D3 the row of OTHER, its own payload", READ_OTHER, startPayload(marker, READ_OTHER), leak = true),
            row("D4 the row of ROOT, its payload names no execution", READ_ROOT, startPayload(marker, null), leak = true),
        )
    }

    /** One row of the exchange case: the made-up answers, the places required, and whether blocks must equal frames. */
    private data class ExchangeRow(
        val name: String,
        val config: Answer,
        val refresh: Answer,
        val required: List<String>,
        val countsEqual: Boolean = false,
    )

    /** One stored event row as the row query returns it: its own `execution_id` and `event_type` columns, the row whole. */
    private data class StoredRow(
        val execution: String,
        val type: String,
        val text: String,
    )

    /**
     * A hit outside `parameters_json` and `execution_events`, a `parameters_json` of an execution not concerned, or an
     * `execution_events` row [storedRowsLeaks] reports. The row query reads each row as ONE text (`to_jsonb` of the row,
     * every column) with ONE predicate, so every row the column count set aside under `payload_json` is among them.
     */
    private fun databaseLeaks(
        marker: String,
        database: DatabaseSweep,
        allowed: Set<String>,
    ): List<String> {
        val wrong = mutableListOf<String>()
        database.hits.forEach { (place, count) ->
            if (place != PARAMETERS_COLUMN && place != EVENTS_COLUMN) wrong += "database $place: $count row(s)"
        }
        val holders = parameterHolders(marker)
        if (!allowed.containsAll(holders)) wrong += "$OUTSIDE_ELIGIBLE${holders - allowed}"
        val stored =
            rows(
                "SELECT execution_id::text AS e, event_type AS t, to_jsonb(ev)::text AS j FROM execution_events ev " +
                    "WHERE strpos(to_jsonb(ev)::text, '$marker') > 0",
            ).map { StoredRow(it.getValue("e"), it.getValue("t"), it.getValue("j")) }
        wrong += storedRowsLeaks(marker, stored, allowed)
        return wrong
    }

    /**
     * The stored event rows that hold the marker, each read by [strictTree] and handed over whole (every column) by
     * [handOver]: its type and execution from its own `event_type` and `execution_id` columns, its payload
     * `payload_json`. A row the strict reader refuses is a place.
     */
    private fun storedRowsLeaks(
        marker: String,
        stored: List<StoredRow>,
        allowed: Set<String>,
    ): List<String> =
        stored.mapNotNull { row ->
            val place = "database execution_events ${row.type} of ${row.execution}"
            val element = strictTree(row.text)
            when {
                element == null -> "$place refused"
                handOver(row.type, row.execution, element, "payload_json", marker, allowed) -> place
                else -> null
            }
        }

    /** The cache sweep's hits judged by [cacheJudge], each list read whole from the cache store ([replayList]). */
    private fun cacheLeaks(
        marker: String,
        cache: CacheSweep,
        allowed: Set<String>,
    ): List<String> = cacheJudge(marker, cache.hits, allowed, ::replayList)

    /**
     * Every cache hit is a place (a key's name is not its content, #1124 r5 D-r5.9), but one: a hit line that is exactly
     * `dp:events:<id> (list)` for an [allowed] execution, the line built from the set, never cut out of the hit. That
     * list's elements are each read by [strictTree] and handed over with that id; an element the strict reader refuses,
     * or one the one function refuses, makes the key a place. [lists] reads one list by its key.
     */
    private fun cacheJudge(
        marker: String,
        hits: List<String>,
        allowed: Set<String>,
        lists: (String) -> List<String>,
    ): List<String> =
        hits
            .filter { hit ->
                val id = allowed.firstOrNull { hit == "$REPLAY_PREFIX$it (list)" }
                id == null ||
                    lists("$REPLAY_PREFIX$id").any { raw ->
                        val element = strictTree(raw)
                        element == null || handOver(element.path("eventName").asText(), id, element, "payload", marker, allowed)
                    }
            }.map { "cache key $it" }

    /**
     * The one hand-over (#1124 r5, D-r5.6): the four places that hold events (the stored rows, the replay elements, the
     * events read as JSON, the stream frames) and the member answers' status and headers ask [markerOutsideAllowance]
     * here and nowhere else. It hands the rule the [requested] execution, or NO execution when [element] is a start
     * element that is not [requested]'s own ([ownStart]). The grant itself stays in the rule.
     */
    private fun handOver(
        type: String,
        requested: String?,
        element: JsonNode,
        payloadMember: String,
        marker: String,
        allowed: Set<String>,
    ): Boolean {
        val execution = requested.takeIf { type != STARTED || ownStart(element, payloadMember, requested) }
        return markerOutsideAllowance(type, execution, element, payloadMember, marker, allowed)
    }

    /** A start element is [requested]'s own only when its payload's `execution_id` member names it (#1124 r5, D-r5.7). */
    private fun ownStart(
        element: JsonNode,
        payloadMember: String,
        requested: String?,
    ): Boolean = requested != null && element.path(payloadMember).path("execution_id").let { it.isTextual && it.asText() == requested }

    /** [text] decoded by the one [strict] reader, or null when it refuses it. */
    private fun strictTree(text: String): JsonNode? = runCatching { strict.readTree(text) }.getOrNull()

    /** The execution an answer names in its `data.execution_id`, or null when it names none. */
    private fun namedExecution(answer: JsonNode): String? =
        answer
            .path("data")
            .path("execution_id")
            .takeIf { it.isTextual }
            ?.asText()

    /** Whether the answer names the requested execution [id] (#1124 r5, D-r5.8). */
    private fun namesRequested(
        answer: JsonNode,
        id: String,
    ): Boolean = namedExecution(answer) == id

    /** A member answer's status and every header as one element, handed over with no execution: nothing in them is allowed. */
    private fun memberAnswerLeaks(
        marker: String,
        place: String,
        answer: Answer,
    ): List<String> {
        val head = answerNode(answer, withBody = false)
        return listOfNotNull("$place answer status and headers".takeIf { handOver("", null, head, "body", marker, emptySet()) })
    }

    /** What the member's three reads of one execution found: the places, and the event names each events read held. */
    private class MemberRead(
        val places: List<String>,
        val json: List<String>,
        val stream: List<String>,
    )

    /** What one events reader found: the places, the event names it held, and (a stream) its frames counted. */
    private class ReaderVerdict(
        val places: List<String>,
        val events: List<String>,
        val frames: Int = events.size,
    )

    /**
     * As a member, the three reads of [id] fetched, each judged by its own function: §10.2's read by [rowReadJudge],
     * §10.3A's durable events as JSON by [eventsJudge], §10.3's replay as a stream by [streamJudge].
     */
    private fun readLeaks(
        marker: String,
        id: String,
        allowed: Set<String>,
    ): MemberRead {
        val read = answerOf(admin().get("/api/v1/executions/$id"))
        val events = answerOf(admin().get("/api/v1/executions/$id/events?format=json"))
        val json = eventsJudge(marker, id, events, allowed)
        println("C2-JSON execution=$id events=${json.events}")
        val stream = streamJudge(marker, id, streamAnswer(id), allowed)
        println("C2-STREAM execution=$id frames=${stream.frames} events=${stream.events}")
        return MemberRead(rowReadJudge(marker, id, read, allowed) + json.places + stream.places, json.events, stream.events)
    }

    /**
     * V3 (#1124 r4): no reader passes because it returned nothing. Each of the four event places of [id] — its stored
     * rows, its replay list, its events read as JSON and as a stream — holds its `execution_started` record and more
     * than that one record; a place that does not is one entry, named by place and execution.
     */
    private fun presenceGaps(
        id: String,
        read: MemberRead,
    ): List<String> {
        val places =
            linkedMapOf(
                "stored" to
                    rows("SELECT event_type AS t FROM execution_events WHERE execution_id = '$id' ORDER BY event_id")
                        .map { it.getValue("t") },
                "replay" to redisList("$REPLAY_PREFIX$id").map { mapper.readTree(it).path("eventName").asText() },
                "json" to read.json,
                "stream" to read.stream,
            )
        println("C2-PRESENCE execution=$id ${places.entries.joinToString(" ") { "${it.key}=${it.value}" }}")
        return places
            .filter { (_, names) -> STARTED !in names || names.size < 2 }
            .map { (place, names) -> "presence: $place of $id holds $names" }
    }

    /**
     * §10.2's read of [id], whole: its status and headers ([memberAnswerLeaks]); its body read by [strictTree] (refused:
     * one place, nothing of it allowed); the answer must name [id] (otherwise one place naming both, nothing allowed);
     * then beside its `data.parameters` for an [allowed] execution, whole for any other.
     */
    private fun rowReadJudge(
        marker: String,
        id: String,
        answer: Answer,
        allowed: Set<String>,
    ): List<String> {
        val place = "GET /executions/$id"
        val wrong = memberAnswerLeaks(marker, place, answer).toMutableList()
        if (answer.status != OK) wrong += "execution read $id: ${answer.status}"
        val tree = strictTree(answer.body) ?: return wrong + "$place answer refused"
        val named = namesRequested(tree, id)
        if (!named) wrong += "$place answer names ${namedExecution(tree) ?: NO_EXECUTION}"
        val beside = named && id in allowed
        if (beside) (tree.path("data") as? ObjectNode)?.remove("parameters")
        if (tree.toString().contains(marker)) wrong += "$place ${if (beside) "beside its parameters" else "whole"}"
        return wrong
    }

    /**
     * §10.3A's durable events of [id] as JSON: its status and headers ([memberAnswerLeaks]); its body read by
     * [strictTree] (refused: one place, nothing of it allowed); the answer must name [id] (otherwise one place naming
     * both, and every event handed over with no execution); the envelope beside its events whole; each event by [handOver].
     */
    private fun eventsJudge(
        marker: String,
        id: String,
        answer: Answer,
        allowed: Set<String>,
    ): ReaderVerdict {
        val place = "GET /executions/$id/events"
        val wrong = memberAnswerLeaks(marker, place, answer).toMutableList()
        if (answer.status != OK) wrong += "events read $id: ${answer.status}"
        val page = strictTree(answer.body) ?: return ReaderVerdict(wrong + "$place answer refused", emptyList())
        if (page.path("data").path("has_more").asBoolean()) wrong += "events read $id: more than one page"
        val requested = id.takeIf { namesRequested(page, id) }
        if (requested == null) wrong += "$place answer names ${namedExecution(page) ?: NO_EXECUTION}"
        val events = page.path("data").path("events")
        events.forEach { event ->
            val type = event.path("event").asText()
            if (handOver(type, requested, event, "data", marker, allowed)) wrong += "$place $type"
        }
        val envelope = page.deepCopy<JsonNode>().also { (it.path("data") as? ObjectNode)?.remove("events") }
        if (envelope.toString().contains(marker)) wrong += "$place beside its events"
        return ReaderVerdict(wrong, events.map { it.path("event").asText() })
    }

    /** §10.3's replay of [id] as a stream, as a member reads it (`Accept: text/event-stream`), bounded by a socket timeout. */
    private fun streamAnswer(id: String): Answer {
        val bounded =
            RestAssuredConfig.config().httpClient(
                HttpClientConfig
                    .httpClientConfig()
                    .setParam("http.connection.timeout", STREAM_TIMEOUT_MS)
                    .setParam("http.socket.timeout", STREAM_TIMEOUT_MS),
            )
        return answerOf(admin().config(bounded).accept("text/event-stream").get("/api/v1/executions/$id/events"))
    }

    /**
     * §10.3's replay of [id] as a stream: its status and headers ([memberAnswerLeaks]); each frame one element of
     * [sseFrames] (`id`, `event`, `data` read by the strict reader, every other line and every replaced `id` or `event`
     * line under `other`, and `raw`), handed over with the execution read. The `raw` text of an [allowed] execution's own
     * `execution_started` frame ([ownStart]) repeats its `data.parameters`, which the one rule allows, so for that frame
     * alone `raw` is set aside; every line of it is still judged through `id`, `event`, `data` and `other`, which lose
     * nothing of it. Every other frame, and every frame of an execution outside [allowed], is judged with its `raw` text.
     */
    private fun streamJudge(
        marker: String,
        id: String,
        answer: Answer,
        allowed: Set<String>,
    ): ReaderVerdict {
        val place = "GET /executions/$id/events (stream)"
        val head = memberAnswerLeaks(marker, place, answer)
        if (answer.status != OK) return ReaderVerdict(head + "events stream $id: ${answer.status}", emptyList(), 0)
        val frames = sseFrames(answer.body)
        val events = frames.mapNotNull { it.get("event")?.asText() }
        if (STARTED !in events) return ReaderVerdict(head + "events stream $id: no $STARTED frame", events, frames.size)
        val places =
            frames
                .filter { frame ->
                    val event = frame.path("event").asText()
                    val own = event == STARTED && id in allowed && ownStart(frame, "data", id)
                    handOver(event, id, if (own) frame.deepCopy().apply { remove("raw") } else frame, "data", marker, allowed)
                }.map { "$place ${it.path("event").asText()}" }
        return ReaderVerdict(head + places, events, frames.size)
    }

    /** The non-blank blocks of an event stream, as received. */
    private fun sseBlocks(raw: String): List<String> = raw.split(Regex("\r?\n\r?\n")).filter { it.isNotBlank() }

    /**
     * The one parser of both streams, the dashboard's and the member's: every non-blank block is one frame, a block with
     * no event name included, each as one object: `id` and `event` (the last such line; one it replaces stays under
     * `other`), `data` (the `data` lines joined, read by the one [strict] reader when it reads it whole, else kept as
     * text), every other line under `other`, and `raw`, the block's text as received.
     */
    private fun sseFrames(raw: String): List<ObjectNode> =
        sseBlocks(raw).map { block ->
            val frame = mapper.createObjectNode().put("raw", block)
            val other = frame.putArray("other")
            val data = StringBuilder()
            block.lines().forEach { line ->
                when {
                    line.startsWith("id:") -> keepReplaced(frame, other, "id", line.removePrefix("id:").trim())
                    line.startsWith("event:") -> keepReplaced(frame, other, "event", line.removePrefix("event:").trim())
                    line.startsWith("data:") -> data.append(line.removePrefix("data:").trim())
                    else -> other.add(line)
                }
            }
            val text = data.toString()
            frame.set<JsonNode>("data", strictTree(text) ?: mapper.nodeFactory.textNode(text))
            frame
        }

    /** Sets [field] of [frame] to [value]; a value it replaces stays under [other], as its line (#1124 r5, D-r5.11). */
    private fun keepReplaced(
        frame: ObjectNode,
        other: ArrayNode,
        field: String,
        value: String,
    ) {
        frame.replace(field, mapper.nodeFactory.textNode(value))?.let { other.add("$field:${it.asText()}") }
    }

    private fun redisList(key: String): List<String> {
        val result = SharedE2e.redis.execInContainer("redis-cli", "LRANGE", key, "0", "-1")
        withClue(result.stderr) { result.exitCode shouldBe 0 }
        return result.stdout.lines().filter { it.isNotBlank() }
    }

    private fun redisSet(
        key: String,
        index: Int,
        value: String,
    ) {
        val result = SharedE2e.redis.execInContainer("redis-cli", "LSET", key, index.toString(), value)
        withClue("LSET $key $index: ${result.stdout} ${result.stderr}") {
            result.exitCode shouldBe 0
            result.stdout.trim() shouldBe "OK"
        }
    }

    private data class DatabaseSweep(
        val tables: Int,
        val columns: Int,
        val rows: Long,
        /** `schema.table.column` → rows whose column, as text, contains the marker. */
        val hits: Map<String, Long>,
    )

    /** One query per table of the catalogue: per column, the rows whose text holds the marker; and the row count. */
    private fun databaseSweep(marker: String): DatabaseSweep {
        val columns =
            rows(
                "SELECT c.table_schema AS s, c.table_name AS t, c.column_name AS c FROM information_schema.columns c " +
                    "JOIN information_schema.tables t ON t.table_schema = c.table_schema AND t.table_name = c.table_name " +
                    "WHERE t.table_type = 'BASE TABLE' AND c.table_schema NOT IN ('pg_catalog', 'information_schema') " +
                    "ORDER BY 1, 2, c.ordinal_position",
            ).groupBy({ it.getValue("s") to it.getValue("t") }, { it.getValue("c") })
        val hits = mutableMapOf<String, Long>()
        var rowsRead = 0L
        columns.forEach { (table, names) ->
            val counted = countMarker(marker, table, names)
            rowsRead += counted.first()
            names.forEachIndexed { i, name ->
                if (counted[i + 1] > 0) hits["${table.first}.${table.second}.$name"] = counted[i + 1]
            }
        }
        return DatabaseSweep(columns.size, columns.values.sumOf { it.size }, rowsRead, hits)
    }

    /** One table's row count, then, per column in [names] order, the rows whose text holds [marker]. */
    private fun countMarker(
        marker: String,
        table: Pair<String, String>,
        names: List<String>,
    ): List<Long> {
        val counts = names.joinToString(", ") { name -> "COUNT(*) FILTER (WHERE strpos(CAST(${quote(name)} AS text), '$marker') > 0)" }
        val sql = "SELECT COUNT(*), $counts FROM ${quote(table.first)}.${quote(table.second)}"
        return DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(sql).use { rs ->
                    rs.next()
                    (1..names.size + 1).map { rs.getLong(it) }
                }
            }
        }
    }

    private data class CacheSweep(
        val keys: Int,
        val hits: List<String>,
    )

    /** Every key of the cache store, every value type read in full (a stream's ids and fields too). */
    private fun cacheSweep(marker: String): CacheSweep {
        val result = SharedE2e.redis.execInContainer("redis-cli", "EVAL", CACHE_SWEEP, "0", marker)
        withClue(result.stderr) { result.exitCode shouldBe 0 }
        return cacheSweepOf(result.stdout)
    }

    /** The sweep script's reply ([repliedStrings]): the key count, then one hit per key, each key whole. */
    private fun cacheSweepOf(reply: String): CacheSweep {
        val lines = repliedStrings(reply).orEmpty()
        withClue("the cache sweep's reply is one JSON array of strings, the key count first") { lines.shouldNotBeEmpty() }
        return CacheSweep(lines.first().trim().toInt(), lines.drop(1))
    }

    /** One replay list, every element whole: `LRANGE` encoded by the Lua side ([REPLAY_LIST]), read by [repliedStrings]. */
    private fun replayList(key: String): List<String> {
        val result = SharedE2e.redis.execInContainer("redis-cli", "EVAL", REPLAY_LIST, "1", key)
        withClue(result.stderr) { result.exitCode shouldBe 0 }
        return requireNotNull(repliedStrings(result.stdout)) { "the replay list $key is not one JSON array of strings" }
    }

    /**
     * A cache reply the Lua side encoded as one JSON array of strings (`cjson.encode`), read by the one [strict] reader:
     * every string whole, a line break inside a key or a list element included (`redis-cli` prints a reply line by
     * line). Lua encodes an empty table as `{}`, read as no string; anything else is null.
     */
    private fun repliedStrings(reply: String): List<String>? {
        val tree = strictTree(reply.trim()) ?: return null
        return when {
            tree.isObject && tree.size() == 0 -> emptyList()
            tree.isArray && tree.all { it.isTextual } -> tree.map { it.asText() }
            else -> null
        }
    }

    private fun quote(identifier: String): String = "\"" + identifier.replace("\"", "\"\"") + "\""

    // ------------------------------------------------------------------------- reads

    /** One answer as received: its status, every header (`Name: value`), its body. */
    private data class Answer(
        val status: Int,
        val headers: List<String>,
        val body: String,
    )

    /**
     * One refresh as received: the configuration answer and the refresh answer whole. [frames] (event name and joined
     * data) serve [whoCells] and the clue texts only; the sweep judges [config] and [refresh] (#1124 r4, Q1).
     */
    private data class Run(
        val refreshId: String,
        val config: Answer,
        val refresh: Answer,
        val frames: List<Pair<String, String>>,
    ) {
        val raw: String get() = refresh.body

        fun whoCells(): List<String> =
            frames.filter { it.first == "visualization_data" }.flatMap { (_, raw) ->
                ObjectMapper()
                    .readTree(raw)
                    .path("bindings")
                    .path("cells.who")
                    .map(JsonNode::asText)
            }
    }

    private fun refresh(
        board: String,
        endUser: String,
    ): Run {
        // The configuration request carries the header as a relay's does: the route ignores it (EndUserHeader).
        val config = keyed().header(HEADER, endUser).get("/api/v1/dashboards/$board/runtime/config")
        withClue(config.asString().take(EXCERPT)) { config.statusCode shouldBe 200 }
        val refreshId = UUID.randomUUID().toString()
        val body =
            """{"refresh_id": "$refreshId", "instance_id": "${UUID.randomUUID()}", """ +
                """"configuration_id": "${config.jsonPath().getString("data.configuration_id")}", "scope": "all", """ +
                """"selections": {}, "parameter_revision": 1, "targets": []}"""
        val response =
            keyed()
                .header(HEADER, endUser)
                .contentType(ContentType.JSON)
                .accept("text/event-stream")
                .body(body)
                .post("/api/v1/dashboards/$board/runtime/visualizations")
        val raw = response.asString()
        withClue(raw.take(EXCERPT)) { response.statusCode shouldBe 200 }
        val frames =
            raw.split(Regex("\r?\n\r?\n")).mapNotNull { block ->
                val lines = block.lines()
                lines.firstOrNull { it.startsWith("event:") }?.removePrefix("event:")?.trim()?.let { event ->
                    event to lines.filter { it.startsWith("data:") }.joinToString("") { it.removePrefix("data:").trim() }
                }
            }
        return Run(refreshId, answerOf(config), answerOf(response), frames)
    }

    private fun answerOf(response: Response): Answer =
        Answer(response.statusCode, response.headers.asList().map { "${it.name}: ${it.value}" }, response.asString())

    /** The refresh's executions and every descendant they started. */
    private fun familyOf(refreshId: String): List<String> {
        val roots =
            rows("SELECT DISTINCT execution_id::text AS e FROM dashboard_refresh_executions WHERE refresh_id = '$refreshId'")
                .map { it.getValue("e") }
        withClue("refresh $refreshId linked no execution") { roots.shouldNotBeEmpty() }
        val list = roots.joinToString(", ") { "'$it'" }
        return rows("SELECT execution_id::text AS e FROM pipeline_executions WHERE root_execution_id IN ($list) ORDER BY started_at")
            .map { it.getValue("e") }
    }

    private fun awaitTerminal(family: List<String>) {
        val list = family.joinToString(", ") { "'$it'" }
        val deadline = System.nanoTime() + TERMINAL_WAIT_NANOS
        while (System.nanoTime() < deadline) {
            val open =
                rows("SELECT COUNT(*) AS n FROM pipeline_executions WHERE execution_id IN ($list) AND completed_at IS NULL")
                    .single()
                    .getValue("n")
            if (open == "0") return
            Thread.sleep(POLL_MILLIS)
        }
        error("executions $family did not reach a terminal state")
    }

    /**
     * The executions of [receivers], each shown here to have received [marker]: its `parameters_json` and its own stored
     * `execution_started` event's `parameters` both hold it. The eligible set is what this asserts, never assumed.
     */
    private fun eligibleOf(
        marker: String,
        receivers: List<String>,
    ): Set<String> {
        receivers.forEach { id ->
            awaitStartEvent(id)
            withClue("execution $id received the id") {
                parametersOf(id)[END_USER_ID] shouldBe marker
                startedEndUserOf(id) shouldBe marker
            }
        }
        return receivers.toSet()
    }

    private fun parameterHolders(marker: String): Set<String> =
        rows("SELECT execution_id::text AS e FROM pipeline_executions WHERE strpos(parameters_json::text, '$marker') > 0")
            .map { it.getValue("e") }
            .toSet()

    private fun parametersOf(executionId: String): Map<*, *> =
        mapper.readValue(
            rows("SELECT parameters_json::text AS p FROM pipeline_executions WHERE execution_id = '$executionId'").single().getValue("p"),
            Map::class.java,
        )

    /** The `end_user_id` of the execution's own stored `execution_started` event's `parameters`; "NULL" when absent. */
    private fun startedEndUserOf(executionId: String): String =
        rows(
            "SELECT payload_json->'parameters'->>'$END_USER_ID' AS v FROM execution_events " +
                "WHERE execution_id = '$executionId' AND event_type = '$STARTED'",
        ).single().getValue("v")

    private fun parametersTextOf(executionId: String): String =
        rows("SELECT parameters_json::text AS p FROM pipeline_executions WHERE execution_id = '$executionId'").single().getValue("p")

    private fun startedPayloadTextOf(executionId: String): String =
        rows("SELECT payload_json::text AS p FROM execution_events WHERE execution_id = '$executionId' AND event_type = '$STARTED'")
            .single()
            .getValue("p")

    /** The `parameters` of the execution's own stored `execution_started` event (a missing node when it has none). */
    private fun startedParametersOf(executionId: String): JsonNode = mapper.readTree(startedPayloadTextOf(executionId)).path("parameters")

    /** The durable start event is written by the batching writer; wait (bounded) until its row is there. */
    private fun awaitStartEvent(executionId: String) {
        val deadline = System.nanoTime() + TERMINAL_WAIT_NANOS
        while (System.nanoTime() < deadline) {
            val n =
                rows("SELECT COUNT(*) AS n FROM execution_events WHERE execution_id = '$executionId' AND event_type = '$STARTED'")
                    .single()
                    .getValue("n")
            if (n != "0") return
            Thread.sleep(POLL_MILLIS)
        }
        error("execution $executionId stored no $STARTED event")
    }

    private fun errorOf(executionId: String): String =
        rows("SELECT COALESCE(error_json::text, '') AS e FROM pipeline_executions WHERE execution_id = '$executionId'")
            .single()
            .getValue("e")

    private fun parentOf(executionId: String): String? =
        rows("SELECT parent_execution_id::text AS p FROM pipeline_executions WHERE execution_id = '$executionId'")
            .single()
            .getValue("p")
            .takeUnless { it == "NULL" }

    private fun idOf(name: String): String =
        rows("SELECT id::text AS i FROM pipelines WHERE name = '$name' AND workspace_id = '$WORKSPACE_ID'").single().getValue("i")

    private fun request(): RequestSpecification = RestAssured.given().port(port)

    private fun keyed(): RequestSpecification = request().header("DP-API-Key", DASHBOARD_KEY.plaintext)

    /** A platform admin who is also the workspace's admin: reads every execution (`execution.read_all`). */
    private fun admin(): RequestSpecification = request().asSession(E2eSession.jwt(E2E_SECRET, SETUP_ID, "setup@dpdiag.test", WORKSPACE))

    // ------------------------------------------------------------------------- seeding

    private fun seedSource() {
        DriverManager.getConnection(source.jdbcUrl, source.username, source.password).use { connection ->
            connection.createStatement().use { it.execute("CREATE TABLE IF NOT EXISTS anchor (one INTEGER)") }
        }
    }

    private fun seedPeople() {
        sql("INSERT INTO workspaces (id, name, display_name) VALUES ('$WORKSPACE_ID', '$WORKSPACE', 'End user diagnostics')")
        sql(
            "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) VALUES " +
                "('$SETUP_ID', 'setup@dpdiag.test', 'setup', 'test', 'dpdiag-setup', TRUE, TRUE)",
        )
        sql("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES ('$WORKSPACE_ID', '$SETUP_ID', 'workspace_admin')")
    }

    private fun seedKey() {
        val key = DASHBOARD_KEY
        sql(
            "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin, kind) VALUES " +
                "('${key.ownerId}', '${key.id.lowercase()}@keys.invalid', '${key.name}', 'key', '${key.id}', TRUE, FALSE, 'service')",
        )
        sql(
            "INSERT INTO api_keys (id, user_id, created_by, name, key_hash, workspace_id, kind, role) VALUES " +
                "('${key.id}', '${key.ownerId}', '$SETUP_ID', '${key.name}', '${key.hash}', '$WORKSPACE_ID', 'dashboard', " +
                "'dashboard_viewer')",
        )
    }

    private fun registerDatasource() {
        val created =
            admin()
                .contentType(ContentType.JSON)
                .body(
                    """{"name":"$DATASOURCE","display_name":"Diagnostics source","dialect":"POSTGRES",""" +
                        """"jdbc_url":"${source.jdbcUrl}","username":"${source.username}","password":"${source.password}"}""",
                ).post("/api/v1/datasources")
        withClue(created.asString().take(EXCERPT)) { created.statusCode shouldBe 201 }
    }

    private fun createTemplate(
        id: String,
        body: String,
    ) {
        val document =
            mapOf(
                "id" to id,
                "dialect" to "POSTGRES",
                "display_name" to id.substringAfterLast('/'),
                "description" to "",
                "imports" to emptyList<String>(),
                "body" to body,
            )
        val response = admin().contentType(ContentType.JSON).body(mapper.writeValueAsString(document)).post("/api/v1/templates")
        withClue(response.asString().take(EXCERPT)) { response.statusCode shouldBe 201 }
    }

    private fun createPipeline(
        name: String,
        shape: Shape,
    ) {
        val node =
            when (shape) {
                is Shape.Query -> {
                    mapOf(
                        "id" to "read",
                        "description" to "one row",
                        "type" to "DQL",
                        "source" to DATASOURCE,
                        "template" to mapOf("id" to shape.template, "version" to 1),
                        "output" to mapOf("target" to "caller"),
                        "depends_on" to emptyList<String>(),
                    )
                }

                is Shape.Parent -> {
                    mapOf(
                        "id" to "child",
                        "description" to "the child's rows",
                        "type" to "PIPELINE",
                        "pipeline" to mapOf("name" to shape.child, "version" to 1),
                        "parameters" to shape.passes,
                        "output" to mapOf("target" to "caller"),
                        "depends_on" to emptyList<String>(),
                    )
                }
            }
        val body =
            mapOf(
                "schema_version" to 1,
                "name" to name,
                "display_name" to name,
                "description" to "end user diagnostics E2E source",
                "parameters" to shape.declared,
                "nodes" to listOf(node),
            )
        val response = admin().contentType(ContentType.JSON).body(mapper.writeValueAsString(body)).post("/api/v1/pipelines")
        withClue(response.asString().take(EXCERPT)) { response.statusCode shouldBe 201 }
    }

    private fun releasePipelineBySql(name: String) {
        sql(
            "UPDATE pipeline_versions SET status = 'RELEASED', released_at = NOW(), released_by = '$SETUP_ID' WHERE version = 1 " +
                "AND pipeline_id = (SELECT id FROM pipelines WHERE name = '$name' AND workspace_id = '$WORKSPACE_ID')",
        )
        sql("UPDATE pipelines SET current_version = 1 WHERE name = '$name' AND workspace_id = '$WORKSPACE_ID'")
    }

    private fun seedVisualization() {
        val body =
            """{"display_name":"Who","renderer":{"kind":"table","version":"1"},"inputs":{"main":{"columns":[""" +
                """{"name":"who","type":"STRING","nullable":true},{"name":"region","type":"STRING","nullable":false}]}},""" +
                """"config":{},"bindings":{"cells.who":"who","cells.region":"region"}}"""
        val id = UUID.randomUUID().toString()
        sql(
            "INSERT INTO visualizations (id, workspace_id, name, display_name, description, current_version, created_by) " +
                "VALUES ('$id', '$WORKSPACE_ID', '$VIZ', '$VIZ', '', 1, '$SETUP_ID')",
        )
        sql(
            "INSERT INTO visualization_versions (visualization_id, version, body_json, status, body_hash, released_at, released_by, " +
                "created_by) VALUES ('$id', 1, '$body'::jsonb, 'RELEASED', 'seeded-$id', NOW(), '$SETUP_ID', '$SETUP_ID')",
        )
    }

    private fun seedBoard(
        id: String,
        pipeline: String,
    ) {
        val name = "$BOUND_FOLDER/${pipeline.substringAfterLast('/')}_board"
        val body =
            """{"display_name":"$name","sources":[{"name":"s1","pipeline":{"name":"$pipeline","version":1},"parameters":{}}],""" +
                """"visualizations":[{"name":"v1","type":"visualization","visualization":{"name":"$VIZ","version":1},""" +
                """"inputs":{"main":{"source":"s1"}}}],"layout":{}}"""
        sql(
            "INSERT INTO dashboards (id, workspace_id, name, display_name, description, current_version, created_by) " +
                "VALUES ('$id', '$WORKSPACE_ID', '$name', '$name', '', 1, '$SETUP_ID')",
        )
        sql(
            "INSERT INTO dashboard_versions (dashboard_id, version, body_json, status, body_hash, released_at, released_by, " +
                "created_by) VALUES ('$id', 1, '$body'::jsonb, 'RELEASED', 'seeded-$id', NOW(), '$SETUP_ID', '$SETUP_ID')",
        )
    }

    private fun bindKey() {
        val bound =
            admin()
                .contentType(ContentType.JSON)
                .body("""{"api_key_id": "${DASHBOARD_KEY.id}", "name_prefix": "$BOUND_FOLDER"}""")
                .post("/api/v1/dashboards/bindings")
        withClue(bound.asString().take(EXCERPT)) { bound.statusCode shouldBe 201 }
    }

    private fun sql(statement: String) {
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection.createStatement().use { it.execute(statement) }
        }
    }

    private fun rows(query: String): List<Map<String, String>> =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection.createStatement().executeQuery(query).use { rs ->
                val meta = rs.metaData
                val out = mutableListOf<Map<String, String>>()
                while (rs.next()) {
                    out.add((1..meta.columnCount).associate { meta.getColumnLabel(it) to (rs.getString(it) ?: "NULL") })
                }
                out
            }
        }

    private val postgres get() = SharedE2e.postgres
    private val source = SharedE2e.scratchDatabase("dpdiag_source")

    /** A pipeline of the fixture: one query, or one PIPELINE node over a child. */
    private sealed interface Shape {
        val declared: Map<String, Any>

        data class Query(
            val template: String,
            override val declared: Map<String, Any>,
        ) : Shape

        data class Parent(
            val child: String,
            val passes: Map<String, String>,
            override val declared: Map<String, Any>,
        ) : Shape
    }

    companion object {
        private const val EXCERPT = 600
        private const val MARKER_PREFIX = 12
        private const val TERMINAL_WAIT_NANOS = 30_000_000_000L
        private const val POLL_MILLIS = 100L
        private const val HEADER = "DP-End-User-Id"
        private const val END_USER_ID = "end_user_id"
        private const val PARAMETERS_COLUMN = "public.pipeline_executions.parameters_json"
        private const val EVENTS_COLUMN = "public.execution_events.payload_json"
        private const val STARTED = "execution_started"
        private const val REPLAY_PREFIX = "dp:events:"
        private const val OK = 200
        private const val STREAM_TIMEOUT_MS = 30_000
        private const val NO_EVENT = "(no event)"
        private const val CONFIG_PLACE = "configuration answer"
        private const val SPLIT_AT = 10
        private const val OUTSIDE_ELIGIBLE = "parameters_json of executions outside the eligible set: "
        private const val NO_EXECUTION = "(none)"

        // The readers case (#1124 r5): its marker, two made-up executions (ROOT eligible), a clean node_started payload.
        private const val READ_MARKER = "MARKER-READ-6b1d-END-USER"
        private const val READ_ROOT = "e0e90000-0000-0000-0000-000000000001"
        private const val READ_OTHER = "e0e90000-0000-0000-0000-000000000002"
        private const val NODE_DATA = "{\"execution_id\":\"$READ_ROOT\",\"node_id\":\"read\",\"started_at\":\"t\"}"
        private const val CLEAN_ELEMENT = "{\"eventId\":1,\"eventName\":\"node_started\",\"payload\":{}}"
        private val SSE_HEADERS = listOf("Content-Type: text/event-stream", "Cache-Control: no-cache")
        private val JSON_HEADERS = listOf("Content-Type: application/json", "Vary: Origin")

        // Non-numeric markers: the cast refuses each, and the database's error text quotes it.
        private const val FLOOR_MARKER = "MARKER-FLOOR-9c41-END-USER"
        private const val ROOT_MARKER = "MARKER-ROOT-5d27-END-USER"
        private const val CHILD_MARKER = "MARKER-CHILD-e813-END-USER"
        private const val ECHO_MARKER = "MARKER-ECHO-2b6f-END-USER"
        private const val NOPASS_MARKER = "MARKER-NOPASS-a3c9-END-USER"
        private const val PLAIN_DRIVER_TEXT = "PLAIN-DRIVER-TEXT-4a90"

        private const val WORKSPACE = "dpdiag"
        private const val WORKSPACE_ID = "e0e00000-0000-0000-0000-000000000001"
        private const val SETUP_ID = "e0e10000-0000-0000-0000-000000000009"
        private const val DATASOURCE = "dpdiag-src"
        private const val VIZ = "dpdiag/charts/who"
        private const val BOUND_FOLDER = "dpdiag/boards"

        private const val FAIL = "dpdiag/pipelines/fail"
        private const val PLAIN_FAIL = "dpdiag/pipelines/plain_fail"
        private const val ECHO = "dpdiag/pipelines/echo"
        private const val PARENT = "dpdiag/pipelines/parent"
        private const val PARENT_NO_PASS = "dpdiag/pipelines/parent_no_pass"

        private const val FAIL_BOARD = "e0e20000-0000-0000-0000-000000000001"
        private const val PARENT_BOARD = "e0e20000-0000-0000-0000-000000000002"
        private const val PARENT_NO_PASS_BOARD = "e0e20000-0000-0000-0000-000000000003"
        private const val PLAIN_BOARD = "e0e20000-0000-0000-0000-000000000004"
        private const val ECHO_BOARD = "e0e20000-0000-0000-0000-000000000005"

        private val TEMPLATES =
            mapOf(
                "dpdiag/templates/fail.sql" to "SELECT CAST(CAST(:end_user_id AS INTEGER) AS TEXT) AS who, 'any' AS region",
                "dpdiag/templates/plain_fail.sql" to "SELECT CAST(CAST('$PLAIN_DRIVER_TEXT' AS INTEGER) AS TEXT) AS who, 'any' AS region",
                "dpdiag/templates/echo.sql" to "SELECT CAST(:end_user_id AS TEXT) AS who, 'any' AS region",
            )

        private val END_USER = mapOf(END_USER_ID to mapOf("type" to "STRING", "required" to true))

        private val PIPELINES: Map<String, Shape> =
            mapOf(
                FAIL to Shape.Query("dpdiag/templates/fail.sql", END_USER),
                PLAIN_FAIL to Shape.Query("dpdiag/templates/plain_fail.sql", emptyMap()),
                ECHO to Shape.Query("dpdiag/templates/echo.sql", END_USER),
                PARENT to Shape.Parent(FAIL, mapOf(END_USER_ID to "\${end_user_id}"), END_USER),
                PARENT_NO_PASS to Shape.Parent(PLAIN_FAIL, emptyMap(), END_USER),
            )

        private val BOARDS =
            mapOf(
                FAIL_BOARD to FAIL,
                PARENT_BOARD to PARENT,
                PARENT_NO_PASS_BOARD to PARENT_NO_PASS,
                PLAIN_BOARD to PLAIN_FAIL,
                ECHO_BOARD to ECHO,
            )

        /**
         * One script over the whole cache store: the key count, then each key whose name or content holds ARGV 1. Every
         * value type is read in full; a type it cannot read is reported as a hit, so nothing is skipped silently. The reply
         * is one JSON array (#1124 r5), so a key holding a line break reaches the judge whole.
         */
        private val CACHE_SWEEP =
            """
            local keys = redis.call('KEYS', '*')
            local out = { tostring(#keys) }
            for _, k in ipairs(keys) do
              local t = redis.call('TYPE', k)['ok']
              local v = {}
              if t == 'string' then v = { redis.call('GET', k) }
              elseif t == 'hash' then v = redis.call('HGETALL', k)
              elseif t == 'list' then v = redis.call('LRANGE', k, 0, -1)
              elseif t == 'set' then v = redis.call('SMEMBERS', k)
              elseif t == 'zset' then v = redis.call('ZRANGE', k, 0, -1)
              elseif t == 'stream' then
                for _, e in ipairs(redis.call('XRANGE', k, '-', '+')) do
                  table.insert(v, e[1])
                  for _, f in ipairs(e[2]) do table.insert(v, f) end
                end
              else v = { ARGV[1] }
              end
              local hit = string.find(k, ARGV[1], 1, true) ~= nil
              for _, x in ipairs(v) do
                if string.find(x, ARGV[1], 1, true) then hit = true end
              end
              if hit then table.insert(out, k .. ' (' .. t .. ')') end
            end
            return cjson.encode(out)
            """.trimIndent()

        /** One replay list as one JSON array of its elements, each whole (#1124 r5). */
        private const val REPLAY_LIST = "return cjson.encode(redis.call('LRANGE', KEYS[1], 0, -1))"

        private val DASHBOARD_KEY = E2eAuth.generateKey("dpdiag-dashboard", ownerId = "e0e30000-0000-0000-0000-000000000001")

        private val E2E_SECRET = E2eSession.newSecret()

        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) {
            registry.add("management.server.port") { "0" }
            registry.add("spring.datasource.url") { SharedE2e.postgres.jdbcUrl }
            registry.add("spring.datasource.username") { SharedE2e.postgres.username }
            registry.add("spring.datasource.password") { SharedE2e.postgres.password }
            registry.add("datapipelines.redis.password") { "" }
            registry.add("datapipelines.redis.host") { SharedE2e.redis.host }
            registry.add("datapipelines.redis.port") { SharedE2e.redisPort }
            registry.add("datapipelines.jwt.secret") { E2E_SECRET }
            registry.add("datapipelines.db.encryption-key") { E2eSession.newSecret() }
            registry.add("datapipelines.auth.base-url") { "http://localhost:8080" }
            // Local accounts: the context refuses to start with no provider at all (auth.md §5A.2).
            registry.add("datapipelines.auth.local.enabled") { "true" }
        }
    }
}

/**
 * **The one rule (#1124 r3, D-r3.1): does this event element hold the marker where it may not?** Every store's
 * element passes here: the `execution_events` row whole, a replay-cache element, an item of the events read as JSON, a
 * frame of the events read as a stream, a frame of the dashboard's own stream. [type] and [executionId] come from the
 * fields that store really has (a column, the element's own event name, the cache key, the read's own execution),
 * never from a search inside [element]. Exactly one thing is disregarded: the top-level `parameters` member of the
 * payload ([payloadMember] of [element]) when [type] is `execution_started` and [executionId] is one of [concerned].
 * Everything else of the element, the members beside the payload included, is searched whole.
 */
internal fun markerOutsideAllowance(
    type: String,
    executionId: String?,
    element: JsonNode,
    payloadMember: String,
    marker: String,
    concerned: Set<String>,
): Boolean {
    val copy = element.deepCopy<JsonNode>()
    if (type == "execution_started" && executionId != null && executionId in concerned) {
        (copy.path(payloadMember) as? ObjectNode)?.remove("parameters")
    }
    return copy.toString().contains(marker)
}

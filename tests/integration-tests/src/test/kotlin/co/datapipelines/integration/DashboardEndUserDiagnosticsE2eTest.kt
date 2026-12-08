package co.datapipelines.integration

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import co.datapipelines.DatapipelinesApplication
import co.datapipelines.integration.E2eSession.asSession
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.json.JsonMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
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
import org.slf4j.LoggerFactory
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.sql.DriverManager
import java.util.UUID
import java.util.logging.Level as JulLevel
import java.util.logging.Logger as JulLogger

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
 * A reader gives the allowance only on what it has shown to be ALL of what it received (#1124 r6): input it cannot
 * establish is judged with no execution, or is a place by itself. The readers case pins each member reader on made-up
 * inputs; the attack case edits the normal inputs by rule, and every edited input that a second reading written apart
 * from the readers (at file level, below the class) says must be reported has to be reported by the live reader.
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

    @Test
    @Order(10)
    fun `the attack - every edited input the second reading must report is reported by the live reader`() {
        val marker = READ_MARKER
        // Thousands of inputs edited by rule from the normal ones, each judged by the function the real sweep calls and by
        // a second reading written apart from it (file level, below the class); the whole tally is judged at once.
        val tallies = streamAttack(marker) + jsonAttack(marker)
        val cut = { text: String -> text.replace(marker, marker.take(MARKER_PREFIX)) }
        println("C2-ATTACK ${tallies.joinToString(" | ") { it.line() }}")
        tallies.filter { it.misses.isNotEmpty() }.forEach { tally ->
            println("C2-ATTACK-MISSED ${tally.reader} ${tally.kind}: ${tally.misses.map { cut(it).visible() }}")
        }
        val verdict = attackVerdict(tallies, STREAM_ONE_EDIT_FLOOR, JSON_READER_FLOOR)
        withClue(verdict.joinToString("\n")) { verdict shouldBe emptyList<String>() }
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
        ) + startBlockRows(marker)
    }

    /**
     * The member's stream read, round 6 (D-r6.7): start blocks the stream standard reads otherwise than a line splitter
     * does (field values, data line breaks, a bare field, CR line ends, a block no boundary ends), and the controls that
     * must stay clean. Each row is one whole body; `ROOT` eligible, `ROOT` requested.
     */
    private fun startBlockRows(marker: String): List<ReaderRow> {
        val n = startPayload(marker)
        val start = "id:1\nevent:$STARTED\ndata:$n"
        val node = "id:2\nevent:node_started\ndata:$NODE_DATA"
        val frame = listOf("GET /executions/$READ_ROOT/events (stream) $STARTED")

        fun body(vararg blocks: String) = blocks.joinToString("\n\n", postfix = "\n\n")

        fun row(
            name: String,
            body: String,
            required: List<String> = frame,
        ) = ReaderRow(name, required) { streamJudge(marker, READ_ROOT, Answer(OK, SSE_HEADERS, body), setOf(READ_ROOT)).places }
        val comma = n.indexOf(",\"pipeline_id\"") + 1
        val para = n.indexOf("\"parameters\"") + "\"para".length
        val cut = n.indexOf(marker) + SPLIT_AT
        val escaped = n.replace(marker, ESCAPED_M + marker.drop(1))
        val twoData = { first: String, second: String -> "id:1\nevent:$STARTED\ndata:$first\ndata:$second" }
        return listOf(
            row("M15 the payload split after a comma", body(twoData(n.take(comma), n.drop(comma)), node), emptyList()),
            row("M16 the product's own order", body("event:$STARTED\nid:1\ndata:$n", node), emptyList()),
            row("M17 no id line", body("event:$STARTED\ndata:$n", node), emptyList()),
            row("M18 one space after each colon", body("id:1\nevent: $STARTED\ndata: $n", node), emptyList()),
            row("M19 a clean comment and a clean retry line", body("id:1\n: clean\nevent:$STARTED\nretry:5\ndata:$n", node), emptyList()),
            row("M20 the name parameters split over two data lines", body(twoData(n.take(para), n.drop(para)), node)),
            row("M21 a second start whose event value ends in a space", body(start, "id:3\nevent:$STARTED \ndata:$n", node)),
            row("M22 a second start, then a bare event line", body(start, "id:3\nevent:$STARTED\nevent\ndata:$n", node)),
            row("M23 a block cut by CRs alone", "$start\n\nevent:node_started\rdata:$n\r\revent:$STARTED\r\r\n\n"),
            row("M24 a third block, a start, that no boundary ends", body(start, node) + "id:3\nevent:$STARTED\ndata:$n"),
            row("M25 the node block, then the only start, that no boundary ends", body(node) + start),
            row("M26 two spaces after the event colon", body("id:1\nevent:  $STARTED\ndata:$n", node)),
            row("M27 a no-break space after the event value", body("id:1\nevent:$STARTED\u00A0\ndata:$n", node)),
            row("M28 CR LF line ends through the whole body", body(start, node).replace("\n", "\r\n")),
            row("M29 the marker split over two data lines", body(twoData(n.take(cut), n.drop(cut)), node)),
            row("M30 a third block named a start with no data line", body(start, node, "id:3\nevent:$STARTED")),
            row(
                "M31 a byte order mark before the only start block",
                "\uFEFF" + body("event:$STARTED\nid:1\ndata:$n", node),
                listOf("events stream $READ_ROOT: no $STARTED frame"),
            ),
            row("M32 a bare data line after the payload line", body("id:1\nevent:$STARTED\ndata:$n\ndata", node), emptyList()),
            row("M33 two event lines, both the start name", body("id:1\nevent:$STARTED\nevent:$STARTED\ndata:$n", node)),
            row("M34 three line feeds before the start block", "$node\n\n\n" + body(start)),
            row("M35 an event value ending in a space, the marker escaped", body("id:1\nevent:$STARTED \ndata:$escaped", node)),
            row("M36 the product's order with a comment holding the marker", body("event:$STARTED\nid:1\n: $marker\ndata:$n", node)),
            row("M37 a CR hides a bare event line", body("event:$STARTED\nid:1\revent\ndata:$n", node)),
            row("M38 a CR hides a second data line", body("event:$STARTED\nid:1\rdata:{\"x\":1}\ndata:$n", node)),
            row("M39 a byte order mark before a data line opening the only start", "\uFEFF" + body("data:x\n$start", node)),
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
        ) + eventsShapeRows(marker)
    }

    /**
     * The member's events read as JSON, round 6 (D-r6.6): an answer whose shape is not an object holding `data`, an
     * object whose `events` is an array and whose `has_more` is a boolean, is refused whole; elements that are not
     * events are each a place. `ROOT` eligible, `ROOT` requested.
     */
    private fun eventsShapeRows(marker: String): List<ReaderRow> {
        val start = """{"event_id":1,"event":"$STARTED","timestamp":"t","data":${startPayload(marker)}}"""
        val node = """{"event_id":2,"event":"node_started","timestamp":"t","data":$NODE_DATA}"""
        val at = "GET /executions/$READ_ROOT/events"
        val refused = listOf("$at answer refused")

        fun members(
            events: String? = "[$start,$node]",
            hasMore: String? = "false",
        ) = listOfNotNull(
            "\"execution_id\":\"$READ_ROOT\"",
            events?.let { "\"events\":$it" },
            "\"next_after\":2",
            hasMore?.let { "\"has_more\":$it" },
        )

        fun page(
            events: String? = "[$start,$node]",
            hasMore: String? = "false",
        ) = members(events, hasMore).joinToString(",", prefix = "{\"data\":{", postfix = "}}")

        fun row(
            name: String,
            body: String,
            required: List<String> = refused,
        ) = ReaderRow(name, required) { eventsJudge(marker, READ_ROOT, Answer(OK, JSON_HEADERS, body), setOf(READ_ROOT)).places }
        return listOf(
            row("J14 events is an object, a member named by the marker", page("{\"$marker\":$start,\"n\":$node}")),
            row("J15 events is the marker as a string", page("\"$marker\"")),
            row("J16 no events member", page(events = null)),
            row("J17 events is null", page("null")),
            row("J18 no has_more member", page(hasMore = null)),
            row("J19 has_more is the string false", page(hasMore = "\"false\"")),
            row("J20 an empty body", ""),
            row("J21 a body of white space", " \n\t "),
            row("J22 the answer is an array holding the page", "[${page()}]"),
            row("J23 data is an array holding the page's members", members().joinToString(",", "{\"data\":[", "]}") { "{$it}" }),
            row("J24 a third element of events is the marker as a string", page("[$start,$node,\"$marker\"]"), listOf("$at ")),
            row("J25 the first element of events is an array holding the start", page("[[$start],$node]"), listOf("$at ")),
            row("J26 has_more is true", page(hasMore = "true"), listOf("events read $READ_ROOT: more than one page")),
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
            row("R11 an empty body", "", listOf("$root answer refused")),
            row("R12 a body of white space", " \n\t ", listOf("$root answer refused")),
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
        val emptyReply = requireNotNull(repliedStrings("{}")) { "the reply {} read as null" }
        val quoted = mapper.writeValueAsString(s(n))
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
            row("C14 the start element, then an empty element", exact, root = listOf(s(n), "")),
            row("C15 the start element, then an element of white space", exact, root = listOf(s(n), " \n")),
            row("C16 the list read again is the empty reply", exact, root = emptyReply),
            row("C17 the list read again holds no marker", exact, root = listOf(f)),
            row("C18 the first element is a JSON string holding the start element", exact, root = listOf(quoted, f)),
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
        ) + storedTextRows(marker)
    }

    /**
     * The stored rows, round 6 (D-r6.8): the columns handed over say `ROOT` and the start name, the row text says
     * otherwise or nothing; each such row is refused.
     */
    private fun storedTextRows(marker: String): List<ReaderRow> {
        val n = startPayload(marker)
        val refused = listOf("database execution_events $STARTED of $READ_ROOT refused")
        val text = { execution: String, type: String ->
            """{"execution_id":"$execution","event_id":1,"event_type":"$type","payload_json":$n}"""
        }

        fun row(
            name: String,
            text: String,
        ) = ReaderRow(name, refused) { storedRowsLeaks(marker, listOf(StoredRow(READ_ROOT, STARTED, text)), setOf(READ_ROOT)) }
        return listOf(
            row("D5 its event_type is node_failed", text(READ_ROOT, "node_failed")),
            row("D6 its execution_id is OTHER", text(READ_OTHER, STARTED)),
            row("D7 an empty text", ""),
            row("D8 no event_type member", """{"execution_id":"$READ_ROOT","event_id":1,"timestamp":"t","payload_json":$n}"""),
        )
    }

    /**
     * The attack on the member's stream read (D-r6.14): three normal bodies (the product's order, `id` first with the
     * payload on two data lines, the node block first), each edited by rule; every edited body is judged by
     * [streamJudge] and by [sseMustReport], the stream standard's reading. `ROOT` eligible, `ROOT` requested.
     */
    private fun streamAttack(marker: String): List<AttackTally> {
        val n = startPayload(marker)
        val node = "id:2\nevent:node_started\ndata:$NODE_DATA"
        val comma = n.indexOf(",\"pipeline_id\"") + 1
        val bodies =
            listOf(
                "event:$STARTED\nid:1\ndata:$n\n\nevent:node_started\nid:2\ndata:$NODE_DATA\n\n",
                "id:1\nevent:$STARTED\ndata:${n.take(comma)}\ndata:${n.drop(comma)}\n\n$node\n\n",
                "$node\n\nid:1\nevent:$STARTED\ndata:$n\n\n",
            )
        val judge = { body: String -> streamJudge(marker, READ_ROOT, Answer(OK, SSE_HEADERS, body), setOf(READ_ROOT)).places.isNotEmpty() }
        val must = { body: String -> sseMustReport(body, marker, READ_ROOT) }
        val lineEdited = { body: String -> lineEdits(body, marker) }
        val kinds =
            linkedMapOf(
                "one edit" to bodies.asSequence().flatMap { oneEdits(it, STREAM_INSERTS, listOf("\r", "\n")) },
                "line edit" to bodies.asSequence().flatMap(lineEdited),
                "two line edits" to bodies.asSequence().flatMap(lineEdited).flatMap(lineEdited),
                "line edit then CR" to bodies.asSequence().flatMap(lineEdited).flatMap(::lineFeedsToCr),
            )
        return kinds.map { (kind, inputs) -> attackTally("stream", kind, inputs, judge, must) }
    }

    /**
     * The attack on the four JSON readers (D-r6.14): each normal text edited node by node and character by character,
     * plus four whole texts; every edited text is judged by the reader the real sweep calls and by [jsonMustReport], a
     * walk of the decoded tree that allows one path only when its conditions hold. `ROOT` eligible, `ROOT` requested.
     */
    private fun jsonAttack(marker: String): List<AttackTally> {
        val n = startPayload(marker)
        val exact = "$REPLAY_PREFIX$READ_ROOT (list)"
        val clean = """{"eventId":2,"eventName":"node_started","payload":$NODE_DATA}"""
        val node = """{"event_id":2,"event":"node_started","timestamp":"t","data":$NODE_DATA}"""
        val start = """{"event_id":1,"event":"$STARTED","timestamp":"t","data":$n}"""
        val readers =
            listOf(
                AttackReader(
                    "events",
                    """{"data":{"execution_id":"$READ_ROOT","events":[$start,$node],"next_after":2,"has_more":false}}""",
                    { eventsJudge(marker, READ_ROOT, Answer(OK, JSON_HEADERS, it), setOf(READ_ROOT)).places },
                    ::eventsAllowed,
                ),
                AttackReader(
                    "row read",
                    """{"data":{"execution_id":"$READ_ROOT","status":"FAILED","parameters":{"$END_USER_ID":"$marker"},"error":null}}""",
                    { rowReadJudge(marker, READ_ROOT, Answer(OK, JSON_HEADERS, it), setOf(READ_ROOT)) },
                    ::rowReadAllowed,
                ),
                AttackReader(
                    "replay element",
                    """{"eventId":1,"eventName":"$STARTED","payload":$n}""",
                    { element -> cacheJudge(marker, listOf(exact), setOf(READ_ROOT)) { listOf(element, clean) } },
                    ::replayAllowed,
                ),
                AttackReader(
                    "stored row",
                    """{"execution_id":"$READ_ROOT","event_id":1,"event_type":"$STARTED","timestamp":"t","payload_json":$n}""",
                    { storedRowsLeaks(marker, listOf(StoredRow(READ_ROOT, STARTED, it)), setOf(READ_ROOT)) },
                    ::storedAllowed,
                ),
            )
        return readers.flatMap { reader ->
            val judge = { text: String -> reader.judge(text).isNotEmpty() }
            val must = { text: String -> jsonMustReport(text, marker) { tree -> reader.allowed(tree, READ_ROOT) } }
            val t = reader.normal
            listOf(
                attackTally(reader.name, "tree", treeEdits(t, marker), judge, must),
                attackTally(reader.name, "text", oneEdits(t, JSON_INSERTS), judge, must),
                attackTally(reader.name, "whole", sequenceOf("", " ", t + t, "$t "), judge, must),
            )
        }
    }

    /** What one reader did with one kind of edit: inputs, must be reported, missed, clean for both, reported by the judge alone. */
    private class AttackTally(
        val reader: String,
        val kind: String,
    ) {
        var inputs = 0
        var must = 0
        var missed = 0
        var clean = 0
        var judgeAlone = 0
        val misses = mutableListOf<String>()

        fun line(): String = "$reader $kind: inputs=$inputs must=$must MISSED=$missed clean=$clean judgeAlone=$judgeAlone"
    }

    /** Every input judged by [judge] (the live reader returned a place) and by [must] (the second reading); the misses kept. */
    private fun attackTally(
        reader: String,
        kind: String,
        inputs: Sequence<String>,
        judge: (String) -> Boolean,
        must: (String) -> Boolean,
    ): AttackTally {
        val tally = AttackTally(reader, kind)
        inputs.forEach { input ->
            val required = must(input)
            val reported = judge(input)
            tally.inputs++
            if (required) tally.must++
            if (required && !reported) {
                tally.missed++
                if (tally.misses.size < ATTACK_SAMPLES) tally.misses += input
            }
            if (!required && !reported) tally.clean++
            if (!required && reported) tally.judgeAlone++
        }
        return tally
    }

    /** No miss anywhere, and floors so the case cannot pass by doing nothing. */
    private fun attackVerdict(
        tallies: List<AttackTally>,
        streamFloor: Int,
        jsonFloor: Int,
    ): List<String> {
        val byReader = tallies.groupBy { it.reader }
        val streamOneEdits = tallies.filter { it.reader == "stream" && it.kind == "one edit" }.sumOf { it.inputs }
        return tallies.filter { it.missed > 0 }.map { "MISSED: ${it.line()}" } +
            listOfNotNull("stream one-edit inputs $streamOneEdits < $streamFloor".takeIf { streamOneEdits < streamFloor }) +
            byReader.flatMap { (reader, own) ->
                val inputs = own.sumOf { it.inputs }
                listOfNotNull(
                    "$reader: $inputs inputs < $jsonFloor".takeIf { reader != "stream" && inputs < jsonFloor },
                    "$reader: no input must be reported".takeIf { own.sumOf { it.must } == 0 },
                    "$reader: no input is clean for both readings".takeIf { own.sumOf { it.clean } == 0 },
                )
            } + listOfNotNull("readers attacked ${byReader.keys}, required 5".takeUnless { byReader.size == 5 })
    }

    /** One JSON reader under attack: its name, its normal text, the live judging call, and the paths it may allow. */
    private class AttackReader(
        val name: String,
        val normal: String,
        val judge: (String) -> List<String>,
        val allowed: (JsonNode, String) -> List<JsonNode>,
    )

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
     * every column) with ONE predicate. The column count of `payload_json` and of `parameters_json` is set aside only
     * when the later read covers it (#1124 r6, D-r6.10): the row query returned at least as many rows, the holders query
     * at least as many executions; otherwise the column is a place as any other.
     */
    private fun databaseLeaks(
        marker: String,
        database: DatabaseSweep,
        allowed: Set<String>,
    ): List<String> {
        val wrong = mutableListOf<String>()
        val holders = parameterHolders(marker)
        val stored =
            rows(
                "SELECT execution_id::text AS e, event_type AS t, to_jsonb(ev)::text AS j FROM execution_events ev " +
                    "WHERE strpos(to_jsonb(ev)::text, '$marker') > 0",
            ).map { StoredRow(it.getValue("e"), it.getValue("t"), it.getValue("j")) }
        val covered = mapOf(PARAMETERS_COLUMN to holders.size.toLong(), EVENTS_COLUMN to stored.size.toLong())
        database.hits.forEach { (place, count) ->
            if (count > (covered[place] ?: 0L)) wrong += "database $place: $count row(s)"
        }
        if (!allowed.containsAll(holders)) wrong += "$OUTSIDE_ELIGIBLE${holders - allowed}"
        wrong += storedRowsLeaks(marker, stored, allowed)
        return wrong
    }

    /**
     * The stored event rows that hold the marker, each read by [strictTree] and handed over whole (every column) by
     * [handOver]: its type and execution from its own `event_type` and `execution_id` columns, its payload
     * `payload_json`. A row the strict reader refuses is a place, and so is a row whose own text does not name, as text,
     * the type and the execution of those two columns (#1124 r6, D-r6.8).
     */
    private fun storedRowsLeaks(
        marker: String,
        stored: List<StoredRow>,
        allowed: Set<String>,
    ): List<String> =
        stored.mapNotNull { row ->
            val place = "database execution_events ${row.type} of ${row.execution}"
            val element = strictTree(row.text)?.takeIf { namesItsColumns(it, row) }
            when {
                element == null -> "$place refused"
                handOver(row.type, row.execution, element, "payload_json", marker, allowed) -> place
                else -> null
            }
        }

    /** Whether the decoded row [element] names, as text, the `event_type` and `execution_id` of its own two columns. */
    private fun namesItsColumns(
        element: JsonNode,
        row: StoredRow,
    ): Boolean =
        element.path("event_type").let { it.isTextual && it.textValue() == row.type } &&
            element.path("execution_id").let { it.isTextual && it.textValue() == row.execution }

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
     * or one the one function refuses, makes the key a place. So does a list, read again, of which no element holds the
     * marker (an empty one included): the sweep reported content this judgment has not seen (#1124 r6, D-r6.9). [lists]
     * reads one list by its key.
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
                    lists("$REPLAY_PREFIX$id").let { list ->
                        list.none { it.contains(marker) } ||
                            list.any { raw ->
                                val element = strictTree(raw)
                                element == null || handOver(element.path("eventName").asText(), id, element, "payload", marker, allowed)
                            }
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

    /**
     * [text] decoded by the one [strict] reader, or null when it refuses it. A text holding no value (empty, or white space
     * only) is refused too (#1124 r6, D-r6.5): the tree reader returns a missing node for it, not a refusal.
     */
    private fun strictTree(text: String): JsonNode? = runCatching { strict.readTree(text) }.getOrNull()?.takeUnless { it.isMissingNode }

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
     * [strictTree] and asked its shape ([isEventsPage]) before anything is walked or removed (refused or another shape:
     * one place, nothing of it allowed; #1124 r6, D-r6.6); the answer must name [id] (otherwise one place naming both,
     * and every event handed over with no execution); the envelope beside its events whole; each event by [handOver].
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
        val page = strictTree(answer.body)?.takeIf(::isEventsPage) ?: return ReaderVerdict(wrong + "$place answer refused", emptyList())
        if (page.path("data").path("has_more").booleanValue()) wrong += "events read $id: more than one page"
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

    /**
     * The one shape of an events page whose `events` member can be removed after each element is handed over: an object
     * whose `data` is an object, its `events` an array and its `has_more` a boolean (the claim "this is the whole list").
     */
    private fun isEventsPage(page: JsonNode): Boolean {
        val data = page.path("data")
        return page.isObject && data.isObject && data.path("events").isArray && data.path("has_more").isBoolean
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
     * §10.3's replay of [id] as a stream: its status and headers ([memberAnswerLeaks]); then each frame of [sseFrames]
     * (named by its `event`), beside the block it came from ([establishedStarts], #1124 r6, D-r6.7), judged one of three
     * ways. A start frame whose block is an established start block, of an [allowed] [id], whose payload names [id]
     * ([ownStart]): the ESTABLISHED element (every line of the block that is not a data line, and the data object) is
     * handed over with [id]. A start frame whose block is not established: a place by itself, whatever it holds. Any
     * other frame: handed over as [sseFrames] gives it, its `raw` text included, with NO execution, so nothing in it is
     * allowed. [sseFrames] is a looser second reading that only adds text to search and names the frames; no allowance
     * rests on it.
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
        val starts = establishedStarts(answer.body)
        check(starts.size == frames.size) { "${starts.size} blocks beside ${frames.size} frames" }
        val places =
            frames
                .zip(starts)
                .filter { (frame, start) -> frameLeaks(marker, id, frame, start, allowed) }
                .map { (frame, _) -> "$place ${frame.path("event").asText()}" }
        return ReaderVerdict(head + places, events, frames.size)
    }

    /** One frame of the member's stream, judged as [streamJudge] says; [start] is its block's established element, or null. */
    private fun frameLeaks(
        marker: String,
        id: String,
        frame: ObjectNode,
        start: ObjectNode?,
        allowed: Set<String>,
    ): Boolean {
        val event = frame.path("event").asText()
        return when {
            event != STARTED -> handOver(event, null, frame, "data", marker, allowed)
            start == null -> true
            id in allowed && ownStart(start, "data", id) -> handOver(STARTED, id, start, "data", marker, allowed)
            else -> handOver(event, null, frame, "data", marker, allowed)
        }
    }

    /**
     * For each non-blank block of [raw] split at the block boundaries (the blocks of [sseBlocks], in order), its
     * established start element ([establishedStart]) when a block boundary follows it in [raw], otherwise null: the last
     * piece of the split is a block no boundary ends (Kotlin's split keeps a last empty piece after a final boundary).
     */
    private fun establishedStarts(raw: String): List<ObjectNode?> {
        val pieces = raw.split(Regex("\r?\n\r?\n"))
        return pieces
            .withIndex()
            .filter { it.value.isNotBlank() }
            .map { (index, block) -> establishedStart(block).takeIf { index < pieces.lastIndex } }
    }

    /**
     * The element of [block] when it is an established start block (#1124 r6, D-r6.7), otherwise null: it holds no CR and
     * no U+FEFF (a stream's leading one is not part of a line), none of its lines split at LF is empty, exactly one line
     * is an event line and its value is exactly the start name, and its data lines' values joined by one LF are read by
     * [strictTree] as one object. A field and its value are the stream standard's ([sseField], [sseValue]). The element
     * holds `event`, `lines` (every line that is not a data line, as received, in order) and `data` (that object), so
     * every line of the block is in it whole or inside the object; no `raw`.
     */
    private fun establishedStart(block: String): ObjectNode? {
        val lines = block.split("\n")
        val whole = '\r' !in block && '\uFEFF' !in block && lines.none { it.isEmpty() }
        val named = lines.filter { sseField(it) == "event" }.let { it.size == 1 && sseValue(it.single()) == STARTED }
        val payload = strictTree(lines.filter { sseField(it) == "data" }.joinToString("\n") { sseValue(it) })
        if (!whole || !named || payload !is ObjectNode) return null
        val element = mapper.createObjectNode().put("event", STARTED)
        val kept = element.putArray("lines")
        lines.filter { sseField(it) != "data" }.forEach { kept.add(it) }
        element.set<JsonNode>("data", payload)
        return element
    }

    /** A stream line's field: the text before its first colon, the whole line when it has none. */
    private fun sseField(line: String): String = line.substringBefore(':')

    /** A stream line's value: the text after its first colon less ONE leading space, empty when it has no colon. */
    private fun sseValue(line: String): String = line.substringAfter(':', "").removePrefix(" ")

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

    @Test
    @Order(11)
    fun `the root and a composed child can query with the identity while JDBC diagnostics are enabled`(output: CapturedOutput) {
        val rootMarker = "IDENTITY-JDBC-ROOT-8aa"
        val childMarker = "IDENTITY-JDBC-CHILD-b8d"
        val (rootBoard, childBoard) = seedJdbcQueries(rootMarker, childMarker)
        withJdbcDiagnostics {
            requireEchoWithoutJdbcDiagnostics(rootBoard, rootMarker, 1, output)
            requireEchoWithoutJdbcDiagnostics(childBoard, childMarker, 2, output)
            val beforeFailure = output.length
            val failed = refresh(PARENT_BOARD, CHILD_MARKER)
            val family = familyOf(failed.refreshId)
            awaitTerminal(family)
            family.forEach(::awaitStartEvent)
            val failureOutput = output.all.drop(beforeFailure)
            failed.raw shouldContain "source_failed"
            eligibleOf(CHILD_MARKER, family) shouldBe family.toSet()
            failureOutput shouldNotContain CHILD_MARKER

            requireOrdinaryJdbcDiagnostics(output)
        }
    }

    private fun requireOrdinaryJdbcDiagnostics(output: CapturedOutput) {
        val start = output.length
        val value = "ORDINARY-JDBC-AFTER-797"
        val response = ordinaryQuery(value)
        val started = response.lineSequence().first { it.startsWith("data:") }.removePrefix("data:")
        val executionId = mapper.readTree(started).path("execution_id").asText()
        awaitTerminal(listOf(executionId))
        awaitStartEvent(executionId)
        val lines = output.all.drop(start).lines()
        val spring = lines.filter { "Setting SQL statement parameter value" in it && value in it }
        val driver = lines.filter { "FE=> Bind" in it && value in it }
        val bindJson = """"$END_USER_ID":"$value""""

        response shouldContain "pipeline_completed"
        spring.any { "parameter value [$value]" in it } shouldBe true
        driver.any { "<('$value')>" in it } shouldBe true
        spring.any { "parameter value [{$bindJson}]" in it } shouldBe true
        spring.any { bindJson in it && """"current_timestamp":""" in it && """"parameters":""" !in it } shouldBe true
        driver.any { bindJson in it && "<('execution_started')>" in it } shouldBe true
    }

    private fun seedJdbcQueries(
        rootMarker: String,
        childMarker: String,
    ): Pair<String, String> {
        DriverManager.getConnection(source.jdbcUrl, source.username, source.password).use { connection ->
            connection.createStatement().use { it.execute("CREATE TABLE lane_viewers (viewer TEXT PRIMARY KEY)") }
            connection.prepareStatement("INSERT INTO lane_viewers(viewer) VALUES (?), (?)").use {
                it.setString(1, rootMarker)
                it.setString(2, childMarker)
                it.executeUpdate()
            }
        }
        val root = "dpdiag/pipelines/jdbc_root"
        val child = "dpdiag/pipelines/jdbc_child"
        val parent = "dpdiag/pipelines/jdbc_parent"
        val rootTemplate = "dpdiag/templates/jdbc_root.sql"
        val childTemplate = "dpdiag/templates/jdbc_child.sql"
        createTemplate(rootTemplate, "SELECT viewer AS who, 'any' AS region FROM lane_viewers WHERE viewer = :end_user_id")
        createTemplate(childTemplate, "SELECT viewer AS who, 'any' AS region FROM lane_viewers WHERE viewer = :viewer")
        createPipeline(root, Shape.Query(rootTemplate, END_USER))
        createPipeline(child, Shape.Query(childTemplate, mapOf("viewer" to END_USER.getValue(END_USER_ID))))
        listOf(root, child).forEach(::releasePipelineBySql)
        createPipeline(parent, Shape.Parent(child, mapOf("viewer" to "\${end_user_id}"), END_USER))
        releasePipelineBySql(parent)

        val rootBoard = "e0e20000-0000-0000-0000-000000000006"
        val childBoard = "e0e20000-0000-0000-0000-000000000007"
        seedBoard(rootBoard, root)
        seedBoard(childBoard, parent)
        return rootBoard to childBoard
    }

    private fun requireEchoWithoutJdbcDiagnostics(
        board: String,
        marker: String,
        receivers: Int,
        output: CapturedOutput,
    ) {
        val start = output.length
        val run = refresh(board, marker)
        val family = familyOf(run.refreshId)
        awaitTerminal(family)
        family.forEach(::awaitStartEvent)
        val captured = output.all.drop(start)

        run.raw shouldContain "refresh_completed"
        run.whoCells() shouldBe listOf(marker)
        family.size shouldBe receivers
        family.forEach { execution ->
            val key = if (parentOf(execution) == null) END_USER_ID else "viewer"
            parametersOf(execution)[key] shouldBe marker
            startedParametersOf(execution).path(key).textValue() shouldBe marker
        }
        captured shouldNotContain marker
    }

    private fun ordinaryQuery(value: String): String =
        admin()
            .contentType(ContentType.JSON)
            .accept("text/event-stream")
            .body(mapper.writeValueAsString(mapOf("parameters" to mapOf(END_USER_ID to value))))
            .post("/api/v1/pipelines/${idOf(ECHO)}/execute")
            .asString()

    private fun withJdbcDiagnostics(block: () -> Unit) {
        val pgName = "org.postgresql.core.v3.QueryExecutorImpl"
        val names = listOf(pgName, "org.springframework.jdbc.core.StatementCreatorUtils", "com.zaxxer.hikari.pool.ProxyConnection")
        val loggers = names.map { LoggerFactory.getLogger(it) as Logger }
        val levels = loggers.associateWith { it.level }
        val jul = JulLogger.getLogger(pgName)
        val julLevel = jul.level
        try {
            jul.level = JulLevel.FINEST
            loggers.forEach { it.level = Level.TRACE }
            block()
        } finally {
            levels.forEach { (logger, level) -> logger.level = level }
            jul.level = julLevel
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

        // Round 6: the marker's first letter as a JSON escape (row M35), and the attack's floors (D-r6.14).
        private const val ESCAPED_M = "\\u004D"
        private const val STREAM_ONE_EDIT_FLOOR = 10_000
        private const val JSON_READER_FLOOR = 2_000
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
            registry.add("logging.threshold.console") { "TRACE" }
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

// ----------------------------------------------------------------------------- the attack (#1124 r6, D-r6.14)
//
// Everything below is written apart from the class's judging functions and, being outside the class, cannot call
// them: the edits that make the attack's inputs, and the two second readings that say which inputs must be reported.

private const val ATTACK_STARTED = "execution_started"
private const val ATTACK_SAMPLES = 3

/** The characters the stream's one-character edits insert at every position. */
private val STREAM_INSERTS = listOf(" ", "\t", "\r", "\n", ":", "\u00A0", "\uFEFF", "x", "\"", "\\", "\r\n")

/** The characters the JSON readers' one-character edits insert at every position. */
private val JSON_INSERTS = listOf(" ", "\"", ",", ":", "[", "]", "{", "}", "x", "\\", "\n", "0")

/** The attack's own strict reader: a duplicate member, anything after the value, and no value at all are refused. */
private val ATTACK_READER: ObjectMapper =
    JsonMapper
        .builder()
        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .build()

private fun attackRead(text: String): JsonNode? = runCatching { ATTACK_READER.readTree(text) }.getOrNull()?.takeUnless { it.isMissingNode }

/** The input with its invisible characters named, for the evidence line. */
private fun String.visible(): String =
    replace("\r", "\\r")
        .replace("\n", "\\n")
        .replace("\t", "\\t")
        .replace("\uFEFF", "<BOM>")
        .replace("\u00A0", "<NBSP>")

/**
 * Every one-character edit of [text]: each of [inserts] at every position, each character deleted, and each character
 * replaced by each of [replacements].
 */
private fun oneEdits(
    text: String,
    inserts: List<String>,
    replacements: List<String> = emptyList(),
): Sequence<String> =
    sequence {
        for (at in 0..text.length) inserts.forEach { yield(text.substring(0, at) + it + text.substring(at)) }
        for (at in text.indices) {
            yield(text.removeRange(at, at + 1))
            replacements.forEach { yield(text.replaceRange(at, at + 1, it)) }
        }
    }

/**
 * Every line edit of [body] split at LF: each line doubled, removed, swapped with the next, and each of the stream's
 * field lines inserted before it.
 */
private fun lineEdits(
    body: String,
    marker: String,
): Sequence<String> =
    sequence {
        val lines = body.split("\n")
        val inserted =
            listOf(
                "event",
                "data",
                "id",
                ": c",
                "event:",
                "event:node_started",
                "event:$ATTACK_STARTED",
                "event: $ATTACK_STARTED",
                "retry:1",
                "data:{}",
                "data: ",
                "id:$marker",
                ":$marker",
            )
        val spliced = { from: Int, to: Int, with: List<String> ->
            (lines.subList(0, from) + with + lines.subList(to, lines.size)).joinToString("\n")
        }
        for (i in lines.indices) {
            yield(spliced(i, i + 1, listOf(lines[i], lines[i])))
            yield(spliced(i, i + 1, emptyList()))
            if (i < lines.lastIndex) yield(spliced(i, i + 2, listOf(lines[i + 1], lines[i])))
            inserted.forEach { yield(spliced(i, i, listOf(it))) }
        }
    }

/** [text] with one LF replaced by a CR, for every LF. */
private fun lineFeedsToCr(text: String): Sequence<String> =
    text.indices
        .asSequence()
        .filter { text[it] == '\n' }
        .map { text.replaceRange(it, it + 1, "\r") }

/**
 * Every node of [text]'s tree replaced by each of [nodeReplacements], removed, and, for a member, renamed to the marker
 * and to `x`; each tree written back as text.
 */
private fun treeEdits(
    text: String,
    marker: String,
): Sequence<String> =
    sequence {
        val tree = ATTACK_READER.readTree(text)
        nodePaths(tree, emptyList()).forEach { path ->
            nodeReplacements(nodeAt(tree, path), marker).forEach { yield(replaced(tree, path, it).toString()) }
            val last = path.lastOrNull() ?: return@forEach
            yield(removed(tree, path).toString())
            if (last is String) {
                val parent = nodeAt(tree, path.dropLast(1))
                listOf(marker, "x").forEach { name -> yield(replaced(tree, path.dropLast(1), renamed(parent, last, name)).toString()) }
            }
        }
    }

/** The path (member names and indexes) of every node of [node], [node] itself first. */
private fun nodePaths(
    node: JsonNode,
    path: List<Any>,
): List<List<Any>> =
    listOf(path) +
        when {
            node.isObject -> node.properties().flatMap { (name, child) -> nodePaths(child, path + name) }
            node.isArray -> node.flatMapIndexed { index, child -> nodePaths(child, path + index) }
            else -> emptyList()
        }

private fun nodeAt(
    root: JsonNode,
    path: List<Any>,
): JsonNode = path.fold(root) { node, step -> if (step is String) node.get(step) else node.get(step as Int) }

/** What a node is replaced by: the marker, null, empty containers, wrappers, its own text, `true`, `1`, and a re-shaped container. */
private fun nodeReplacements(
    node: JsonNode,
    marker: String,
): List<JsonNode> {
    val f = JsonNodeFactory.instance
    val reshaped =
        when {
            node.isArray -> {
                f.objectNode().also { o -> node.forEachIndexed { i, c -> o.set<JsonNode>(if (i == 0) marker else "m$i", c.deepCopy()) } }
            }

            node.isObject -> {
                f.arrayNode().also { a -> node.forEach { child -> a.add(child.deepCopy()) } }
            }

            else -> {
                null
            }
        }
    return listOfNotNull(
        f.textNode(marker),
        f.nullNode(),
        f.objectNode(),
        f.arrayNode(),
        f.objectNode().set<JsonNode>(marker, node.deepCopy()),
        f.objectNode().set<JsonNode>("k", node.deepCopy()),
        f.arrayNode().add(node.deepCopy()),
        f.textNode(node.toString()),
        f.booleanNode(true),
        f.numberNode(1),
        reshaped,
    )
}

/** A copy of [root] with the node at [path] replaced by [with]. */
private fun replaced(
    root: JsonNode,
    path: List<Any>,
    with: JsonNode,
): JsonNode {
    if (path.isEmpty()) return with
    val copy = root.deepCopy<JsonNode>()
    val parent = nodeAt(copy, path.dropLast(1))
    when (val step = path.last()) {
        is String -> (parent as ObjectNode).set<JsonNode>(step, with)
        else -> (parent as ArrayNode).set(step as Int, with)
    }
    return copy
}

/** A copy of [root] with the node at [path] removed. */
private fun removed(
    root: JsonNode,
    path: List<Any>,
): JsonNode {
    val copy = root.deepCopy<JsonNode>()
    val parent = nodeAt(copy, path.dropLast(1))
    when (val step = path.last()) {
        is String -> (parent as ObjectNode).remove(step)
        else -> (parent as ArrayNode).remove(step as Int)
    }
    return copy
}

/** A copy of the object [parent] with its member [from] renamed [to], in place. */
private fun renamed(
    parent: JsonNode,
    from: String,
    to: String,
): JsonNode =
    JsonNodeFactory.instance.objectNode().also { o ->
        parent.properties().forEach { (name, child) -> o.set<JsonNode>(if (name == from) to else name, child.deepCopy()) }
    }

/**
 * The stream standard's reading of [body] (WHATWG HTML, "Interpreting an event stream"), step by step: one leading
 * U+FEFF removed; a line ends at CR LF, LF or CR; an empty line dispatches (when the data buffer is not empty) and
 * clears both buffers; a line starting with a colon is a comment; otherwise the field is the text before the first
 * colon and the value the text after it less one leading space (no colon: the line is the field, the value empty);
 * `event` sets the type, `data` adds its value and an LF. It must be reported when any piece it collects holds
 * [marker]: every comment, every `event` value, every other field line whole, the unended last line, the buffers left
 * at the end, and each dispatched event's data and that data's strict reading, except an event whose type is exactly
 * the start name and whose data reads strictly as an object naming [root]: then the piece is that object without its
 * `parameters`.
 */
private fun sseMustReport(
    body: String,
    marker: String,
    root: String,
): Boolean {
    val lines = body.removePrefix("\uFEFF").split(Regex("\r\n|\n|\r"))
    val pieces = mutableListOf(lines.last())
    var type = ""
    val data = StringBuilder()
    lines.dropLast(1).forEach { line ->
        val field = line.substringBefore(':')
        val value = line.substringAfter(':', "").removePrefix(" ")
        when {
            line.isEmpty() -> {
                if (data.isNotEmpty()) pieces += dispatchedPieces(type, data.removeSuffix("\n").toString(), root)
                type = ""
                data.clear()
            }

            line.startsWith(":") -> {
                pieces += line
            }

            field == "event" -> {
                type = value.also { pieces += it }
            }

            field == "data" -> {
                data.append(value).append('\n')
            }

            else -> {
                pieces += line
            }
        }
    }
    return (pieces + type + data.toString()).any { it.contains(marker) }
}

/** One dispatched event's pieces: its data and that data's strict reading, or the start's own object without `parameters`. */
private fun dispatchedPieces(
    type: String,
    text: String,
    root: String,
): List<String> {
    val read = attackRead(text)
    return if (type == ATTACK_STARTED && read is ObjectNode && namesRoot(read, root)) {
        listOf(read.deepCopy().apply { remove("parameters") }.toString())
    } else {
        listOfNotNull(text, read?.toString())
    }
}

/**
 * The second reading of a JSON text: no strict reading or no value → must be reported when the text holds [marker];
 * otherwise when a member name or a text value holds it anywhere outside the nodes [allowed] returns for the tree.
 */
private fun jsonMustReport(
    text: String,
    marker: String,
    allowed: (JsonNode) -> List<JsonNode>,
): Boolean {
    val tree = attackRead(text) ?: return text.contains(marker)
    val skipped = allowed(tree)
    return holdsOutside(tree, marker) { node -> skipped.any { it === node } }
}

private fun holdsOutside(
    node: JsonNode,
    marker: String,
    skipped: (JsonNode) -> Boolean,
): Boolean =
    when {
        skipped(node) -> false
        node.isObject -> node.properties().any { (name, child) -> name.contains(marker) || holdsOutside(child, marker, skipped) }
        node.isArray -> node.any { holdsOutside(it, marker, skipped) }
        else -> node.isTextual && node.textValue().contains(marker)
    }

private fun namesRoot(
    node: JsonNode?,
    root: String,
): Boolean = node != null && node.isObject && textIs(node.get("execution_id"), root)

private fun textIs(
    node: JsonNode?,
    value: String,
): Boolean = node != null && node.isTextual && node.textValue() == value

/** Events read: `data.events[i].data.parameters`, when the answer is an object, `data` names `root`, `events` is an array. */
private fun eventsAllowed(
    tree: JsonNode,
    root: String,
): List<JsonNode> {
    val data = tree.takeIf { it.isObject }?.get("data")?.takeIf { namesRoot(it, root) }
    val events = data?.get("events")?.takeIf { it.isArray } ?: return emptyList()
    return events
        .filter { it.isObject && textIs(it.get("event"), ATTACK_STARTED) && namesRoot(it.get("data"), root) }
        .mapNotNull { it.get("data").get("parameters") }
}

/** Row read: `data.parameters`, when the answer is an object and `data` names `root`. */
private fun rowReadAllowed(
    tree: JsonNode,
    root: String,
): List<JsonNode> =
    listOfNotNull(
        tree
            .takeIf { it.isObject }
            ?.get("data")
            ?.takeIf { namesRoot(it, root) }
            ?.get("parameters"),
    )

/** Replay element: `payload.parameters`, when the element is an object, its `eventName` the start name, `payload` names `root`. */
private fun replayAllowed(
    tree: JsonNode,
    root: String,
): List<JsonNode> =
    listOfNotNull(
        tree
            .takeIf { it.isObject && textIs(it.get("eventName"), ATTACK_STARTED) }
            ?.get("payload")
            ?.takeIf { namesRoot(it, root) }
            ?.get("parameters"),
    )

/** Stored row: `payload_json.parameters`, when the row is an object of the start name and `root`, `payload_json` naming `root`. */
private fun storedAllowed(
    tree: JsonNode,
    root: String,
): List<JsonNode> =
    listOfNotNull(
        tree
            .takeIf { it.isObject && textIs(it.get("event_type"), ATTACK_STARTED) && textIs(it.get("execution_id"), root) }
            ?.get("payload_json")
            ?.takeIf { namesRoot(it, root) }
            ?.get("parameters"),
    )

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

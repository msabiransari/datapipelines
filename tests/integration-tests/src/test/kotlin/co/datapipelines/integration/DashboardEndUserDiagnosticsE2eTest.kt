package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.integration.E2eSession.asSession
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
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
                "executions=${family.size} eligible=${allowed.size} databaseHits=${database.hits} cacheHits=${cache.hits}",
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

    /** One row of the exchange case: the made-up answers, the places required, and whether blocks must equal frames. */
    private data class ExchangeRow(
        val name: String,
        val config: Answer,
        val refresh: Answer,
        val required: List<String>,
        val countsEqual: Boolean = false,
    )

    /**
     * A hit outside `parameters_json` and `execution_events`, a `parameters_json` of an execution not concerned, or an
     * `execution_events` row the one function refuses: the row whole (every column), its type and execution from its
     * own `event_type` and `execution_id` columns, its payload `payload_json`.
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
        rows(
            "SELECT execution_id::text AS e, event_type AS t, to_jsonb(ev)::text AS j FROM execution_events ev " +
                "WHERE strpos(to_jsonb(ev)::text, '$marker') > 0",
        ).forEach { row ->
            val stored = mapper.readTree(row.getValue("j"))
            if (markerOutsideAllowance(row.getValue("t"), row.getValue("e"), stored, "payload_json", marker, allowed)) {
                wrong += "database execution_events ${row.getValue("t")} of ${row.getValue("e")}"
            }
        }
        return wrong
    }

    /**
     * A cache key holding the marker, unless it is a replay log (`dp:events:<execution id>`, a list) every element of
     * which the one function allows: the element's type from its own `eventName`, its execution from the key.
     */
    private fun cacheLeaks(
        marker: String,
        cache: CacheSweep,
        allowed: Set<String>,
    ): List<String> =
        cache.hits
            .filterNot { hit ->
                val key = hit.substringBefore(" ")
                val replayLog = key.removePrefix(REPLAY_PREFIX).takeIf { key.startsWith(REPLAY_PREFIX) && hit.endsWith("(list)") }
                replayLog != null &&
                    redisList(key).none { raw ->
                        val element = mapper.readTree(raw)
                        markerOutsideAllowance(element.path("eventName").asText(), replayLog, element, "payload", marker, allowed)
                    }
            }.map { "cache key $it" }

    /** What the member's three reads of one execution found: the places, and the event names each events read held. */
    private class MemberRead(
        val places: List<String>,
        val json: List<String>,
        val stream: List<String>,
    )

    /**
     * As a member: §10.2's read, beside its `data.parameters` for an [allowed] execution (its delivered allowance) and
     * whole for any other; §10.3A's durable events as JSON, the envelope beside its events whole and each event judged
     * by the one function; §10.3's replay as a stream.
     */
    private fun readLeaks(
        marker: String,
        id: String,
        allowed: Set<String>,
    ): MemberRead {
        val wrong = mutableListOf<String>()
        val read = admin().get("/api/v1/executions/$id")
        if (read.statusCode != OK) wrong += "execution read $id: ${read.statusCode}"
        val judged = mapper.readTree(read.asString()).also { if (id in allowed) (it.path("data") as? ObjectNode)?.remove("parameters") }
        if (judged.toString().contains(marker)) wrong += "GET /executions/$id ${if (id in allowed) "beside its parameters" else "whole"}"
        val events = admin().get("/api/v1/executions/$id/events?format=json")
        if (events.statusCode != OK) wrong += "events read $id: ${events.statusCode}"
        val page = mapper.readTree(events.asString())
        if (page.path("data").path("has_more").asBoolean()) wrong += "events read $id: more than one page"
        val owner = page.path("data").path("execution_id").asText()
        val json = page.path("data").path("events").map { it.path("event").asText() }
        println("C2-JSON execution=$id events=$json")
        page.path("data").path("events").forEach { event ->
            if (markerOutsideAllowance(event.path("event").asText(), owner, event, "data", marker, allowed)) {
                wrong += "GET /executions/$id/events ${event.path("event").asText()}"
            }
        }
        val envelope = page.deepCopy<JsonNode>().also { (it.path("data") as? ObjectNode)?.remove("events") }
        if (envelope.toString().contains(marker)) wrong += "GET /executions/$id/events beside its events"
        val (streamPlaces, stream) = streamLeaks(marker, id, allowed)
        wrong += streamPlaces
        return MemberRead(wrong, json, stream)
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
     * §10.3's replay as a stream, as a member reads it (`Accept: text/event-stream`), bounded by a socket timeout: each
     * frame is one element of [sseFrames] (`id`, `event`, `data`, any other line under `other`, and `raw`), its execution
     * the one read. The `raw` text of an [allowed] execution's own `execution_started` frame repeats its `data.parameters`,
     * which the one rule allows, so for that frame alone `raw` is set aside; every line of it is still judged through
     * `id`, `event`, `data` and `other`. Every other frame, and every frame of an execution outside [allowed], is judged
     * with its `raw` text.
     */
    private fun streamLeaks(
        marker: String,
        id: String,
        allowed: Set<String>,
    ): Pair<List<String>, List<String>> {
        val bounded =
            RestAssuredConfig.config().httpClient(
                HttpClientConfig
                    .httpClientConfig()
                    .setParam("http.connection.timeout", STREAM_TIMEOUT_MS)
                    .setParam("http.socket.timeout", STREAM_TIMEOUT_MS),
            )
        val response = admin().config(bounded).accept("text/event-stream").get("/api/v1/executions/$id/events")
        if (response.statusCode != OK) return listOf("events stream $id: ${response.statusCode}") to emptyList()
        val frames = sseFrames(response.asString())
        val events = frames.mapNotNull { it.get("event")?.asText() }
        println("C2-STREAM execution=$id frames=${frames.size} events=$events")
        if (STARTED !in events) return listOf("events stream $id: no $STARTED frame") to events
        return frames
            .filter { frame ->
                val event = frame.path("event").asText()
                val judged = if (event == STARTED && id in allowed) frame.deepCopy().apply { remove("raw") } else frame
                markerOutsideAllowance(event, id, judged, "data", marker, allowed)
            }.map { "GET /executions/$id/events (stream) ${it.path("event").asText()}" } to events
    }

    /** The non-blank blocks of an event stream, as received. */
    private fun sseBlocks(raw: String): List<String> = raw.split(Regex("\r?\n\r?\n")).filter { it.isNotBlank() }

    /**
     * The one parser of both streams, the dashboard's and the member's: every non-blank block is one frame, a block with
     * no event name included, each as one object: `id`, `event`, `data` (the `data` lines joined, parsed when it is
     * JSON), every other line under `other`, and `raw`, the block's text as received.
     */
    private fun sseFrames(raw: String): List<ObjectNode> =
        sseBlocks(raw).map { block ->
            val frame = mapper.createObjectNode().put("raw", block)
            val other = frame.putArray("other")
            val data = StringBuilder()
            block.lines().forEach { line ->
                when {
                    line.startsWith("id:") -> frame.put("id", line.removePrefix("id:").trim())
                    line.startsWith("event:") -> frame.put("event", line.removePrefix("event:").trim())
                    line.startsWith("data:") -> data.append(line.removePrefix("data:").trim())
                    else -> other.add(line)
                }
            }
            val text = data.toString()
            frame.set<JsonNode>("data", runCatching { mapper.readTree(text) }.getOrElse { mapper.nodeFactory.textNode(text) })
            frame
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
        val lines = result.stdout.lines().filter { it.isNotBlank() }
        lines.shouldNotBeEmpty()
        return CacheSweep(lines.first().trim().toInt(), lines.drop(1))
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
         * One script over the whole cache store: the key count, then each key whose content holds ARGV 1. Every value
         * type is read in full; a type it cannot read is reported as a hit, so nothing is skipped silently.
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
            return out
            """.trimIndent()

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

package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.integration.E2eSession.asSession
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.fail
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeIn
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.response.Response
import org.junit.jupiter.api.MethodOrderer.OrderAnnotation
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * E7 of the dashboard-embedding record, forward direction: the served error reference
 * (`skill/dashboards-errors.md`, packaged from `modules/mcp-server`) is not prose — this walk
 * provokes every row of its two HTTP tables against a running instance and compares the answer
 * with the row: status, `error.code`, the `details` members (as a SET, both directions), the
 * Retry-After column, and both quoted texts with their `<placeholder>` parts substituted by the
 * values this walk supplied. Rows the walk cannot stage name the sibling test that proves them;
 * the failure frames inside the stream are compared against the stream table's fixed sentences;
 * and a marker-bearing board asserts D5 — no row, no selection value, no credential ever
 * surfaces in any refusal or failure frame.
 *
 * The reference is fetched over HTTP from the running instance's own `/skill/dashboards-errors.md`
 * — the exact bytes a relay's agent reads — so the walk holds the SERVED copy, not the working
 * tree's.
 *
 * Backward direction (every producible code has a row) is `DashboardErrorReferenceCoverageTest`
 * in the mcp-server module; this one only walks forward.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
    classes = [DatapipelinesApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "datapipelines.rate-limit.requests-per-second=100000",
        "datapipelines.rate-limit.requests-per-minute=1000000",
    ],
)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(OrderAnnotation::class)
@Suppress("LargeClass", "TooManyFunctions")
class DashboardErrorReferenceE2eTest {
    @LocalServerPort
    private var port: Int = 0

    private val mapper = ObjectMapper()
    private val http = HttpClient.newHttpClient()

    // ------------------------------------------------------------------ the reference, parsed

    /** One row of the reference's HTTP tables (the any-route table and the per-route table). */
    private data class Row(
        val table: String, // "any" (before the stream, any route) or "route" (the per-route table)
        val route: String?,
        val status: Int,
        val code: String,
        val detailsCell: String,
        val retry: Boolean,
        val messageCell: String,
        val userCell: String,
        val at: Int, // the doc line, so a failure names the row
    )

    private fun reference(): String {
        val response = given().port(port).get("/skill/$REFERENCE_NAME.md")
        withClue("the served reference /skill/$REFERENCE_NAME.md answers 200") { response.statusCode shouldBe 200 }
        return response.asString()
    }

    /** Markdown cells: split on unescaped pipes, then unescape the escaped ones. */
    private fun cells(line: String): List<String> =
        Regex("(?<!\\\\)\\|")
            .split(line.trim().removePrefix("|").removeSuffix("|"))
            .map { it.trim().replace("\\|", "|") }

    private fun codeOf(cell: String): String = cell.trim('`')

    private val docRows: List<Row> by lazy { parseReference() }

    @Suppress("CyclomaticComplexMethod") // the branches are the tables' own grammar — cells, variants, alternation
    private fun parseReference(): List<Row> {
        val rows = mutableListOf<Row>()
        var table: String? = null
        reference().lines().forEachIndexed { i, line ->
            if (!line.startsWith("|")) {
                table = null
                return@forEachIndexed
            }
            val c = cells(line)
            when {
                // each table's HEADER row names its columns — it switches the table and is never a data row
                c.size >= 5 && c[0] == "frame" -> {
                    table = "stream"
                    return@forEachIndexed
                }

                c.size == 7 && c[0] == "status" && c[2] == "details members" -> {
                    table = "any"
                    return@forEachIndexed
                }

                c.size == 8 && c[0] == "route" && c[1] == "status" -> {
                    table = "route"
                    return@forEachIndexed
                }

                c.size !in 7..8 || c[0] == "status" || c[0] == "route" -> {
                    return@forEachIndexed
                }

                else -> {}
            }
            if (table == null || c.all { it.matches(Regex("-+")) }) return@forEachIndexed
            if (table == "any") {
                rows += Row("any", null, c[0].toInt(), codeOf(c[1]), c[2], c[3] == "yes", c[4], c[5], i + 1)
            } else if (table == "route") {
                rows += Row("route", c[0], c[1].toInt(), codeOf(c[2]), c[3], c[4] == "yes", c[5], c[6], i + 1)
            }
        }
        withClue("the reference's two HTTP tables parsed") { rows.size shouldBeGreaterThanOrEqual 30 }
        return rows
    }

    private fun docRow(
        table: String,
        route: String?,
        status: Int,
        code: String,
        message: String? = null,
        vars: Map<String, String> = emptyMap(),
    ): Row? {
        val candidates = docRows.filter { it.table == table && it.route == route && it.status == status && it.code == code }
        // Two rows of one route can share status and code — the config 404s differ only by their
        // sentence; prefer the row whose substituted message IS the message this walk received.
        return candidates.firstOrNull { row ->
            message != null &&
                quoted(row.messageCell).any { raw ->
                    runCatching { substitute(raw, vars, "") == message }.getOrDefault(false)
                }
        } ?: candidates.firstOrNull()
    }

    private fun docRowOr(
        table: String,
        route: String,
        status: Int,
        code: String,
    ): Row = docRow(table, route, status, code) ?: fail("no $route row for $code $status — the doc's line for it")

    /** The quoted variants of a cell — `"…"` segments, in order. */
    private fun quoted(cell: String): List<String> = Regex("\"([^\"]+)\"").findAll(cell).map { it.groupValues[1] }.toList()

    /** Replace every single-word `<placeholder>` with the value this walk supplied for it. */
    private fun substitute(
        variant: String,
        vars: Map<String, String>,
        where: String,
    ): String {
        val missing = Regex("<([A-Za-z_]+)>").findAll(variant).map { it.groupValues[1] }.filter { it !in vars }
        withClue("$where: the row names a placeholder this walk does not supply a value for") {
            missing.toList() shouldBe emptyList()
        }
        return Regex("<([A-Za-z_]+)>").replace(variant) { vars[it.groupValues[1]]!! }
    }

    /**
     * A cell that refers to another row's cell — `(as config)`, `(as parameters)`, `(same as
     * above)` — resolves to that row's own cell of the same kind. The reference states these
     * once instead of repeating a sentence; the walk resolves them exactly.
     */
    private fun resolveCell(
        cell: String,
        row: Row,
        kind: String, // "message" or "user"
    ): String {
        if (!cell.startsWith("(")) return cell
        val target: Row? =
            when {
                cell.contains("as config") -> {
                    docRow("route", "config", row.status, row.code)
                }

                cell.contains("as parameters") -> {
                    docRow("route", "parameters", row.status, row.code)
                }

                cell.contains("same as above") || cell == "(same)" -> {
                    docRows
                        .filter { it.table == row.table }
                        .takeWhile { it !== row }
                        .lastOrNull()
                }

                else -> {
                    null
                }
            }
        return target?.let { resolveCell(it.cell(kind), it, kind) }
            ?: fail("line ${row.at}: unresolvable cell reference '$cell' (kind=$kind)")
    }

    private fun Row.cell(kind: String): String = if (kind == "message") messageCell else userCell

    /**
     * The details members a row claims: a map name → (null: presence, String: exact value,
     * Set<String>: one of these alternatives). `(as config)` resolves to that row's members;
     * the scope/targets annotation is the open path+reason pair.
     */
    private fun docMembers(row: Row): Map<String, Any?> {
        var cell = row.detailsCell
        if (cell.startsWith("(") && cell.contains("as config")) cell = docRowOr("route", "config", row.status, row.code).detailsCell
        if (cell == "—") return emptyMap()
        if (cell.startsWith("(") && cell.contains("path, reason")) return mapOf("path" to null, "reason" to null)
        return cell
            .split(", ")
            .map { raw ->
                var token = raw
                if (token.startsWith("+ ")) token = token.removePrefix("+ ")
                token = token.replace(Regex(" \\([^)]*\\)$"), "").trim('`')
                if (!token.contains(":")) {
                    token to null
                } else {
                    val name = token.substringBefore(":").trim()
                    val value = token.substringAfter(":").trim()
                    if (value.contains("|")) name to value.split("|").map { it.trim() }.toSet() else name to value
                }
            }.toMap()
    }

    // ------------------------------------------------------------------ the walk's bookkeeping

    /** Every refusal body the walk collected — the D5 marker scan reads them all. */
    private val answerBodies = CopyOnWriteArrayList<String>()

    /** Every failure-frame text the streams produced — the D5 scan reads these too. */
    private val failureTexts = CopyOnWriteArrayList<String>()

    private val provoked = mutableMapOf<String, String>() // rowKey -> where

    /** Rows the walk cannot stage, with the sibling test that proves them. */
    private val provedElsewhere =
        mapOf(
            "rate_limit.exceeded" to "PerUserRateLimitE2eTest (any-route row) and CrossFamilySseCapE2eTest (the stream cap row)",
            "dashboard.refresh.saturated" to "DashboardRuntimeE2eTest (saturation, both reasons)",
        )

    /**
     * THE comparison: the wire refusal against the reference's row for it. Every part is checked
     * on BOTH sides — the wire's status/code/message/user/details/Retry-After against the
     * expected texts, and the row's quoted variants, placeholder vocabulary, member set and
     * retry column against the wire — so a doc edit and a handler drift both go red here.
     * The parameter list, length and branching are the comparison itself — every member of
     * both sides asserted in one place — so splitting it would only scatter the same members.
     */
    @Suppress("LongParameterList", "LongMethod", "CyclomaticComplexMethod")
    private fun refuse(
        where: String,
        response: Response,
        table: String,
        route: String?,
        status: Int,
        code: String,
        message: String,
        user: String,
        vars: Map<String, String> = emptyMap(),
        details: Map<String, Any?> = emptyMap(),
        retryAfter: Boolean = false,
        prefixOnly: Boolean = false, // the malformed row: the parser's own text follows the prefix
        loose: Boolean = false, // the row is provoked but only its code is pinned (another kind's own sentence)
    ): JsonNode {
        answerBodies += response.asString()
        withClue("$where: status") { response.statusCode shouldBe status }
        val error = mapper.readTree(response.asString())["error"] ?: fail("$where: no error envelope")
        withClue("$where: error.code") { error["code"].asText() shouldBe code }

        val row =
            docRow(table, route, status, code, message, vars)
                ?: fail("$where: the reference has no row for code=$code status=$status route=${route ?: "(any)"}")
        val rowKey = "$table|$route|$status|$code"
        provoked[rowKey] = where

        if (prefixOnly) {
            withClue("$where: message prefix") { error["message"].asText() shouldStartWith message }
        } else if (!loose) {
            withClue("$where: message") { error["message"].asText() shouldBe message }
        }
        if (!loose) {
            withClue("$where: user_message") { error["user_message"].asText() shouldBe user }
        }

        withClue("$where: Retry-After (row at line ${row.at} says ${if (row.retry) "yes" else "no"})") {
            (response.header("Retry-After") != null) shouldBe (row.retry || retryAfter)
        }
        if (retryAfter) {
            withClue("$where: Retry-After parses as seconds") { response.header("Retry-After")!!.toLong() shouldBeGreaterThan 0L }
        }

        if (!loose) {
            val messageCell = resolveCell(row.messageCell, row, "message")
            val variants = quoted(messageCell).ifEmpty { listOf(messageCell) }
            val substituted = variants.map { substitute(it, vars, "$where (message row at line ${row.at})") }
            if (prefixOnly) {
                withClue("$where: the row's variant carries the quoted prefix (line ${row.at})") {
                    substituted.any { it.startsWith(message) } shouldBe true
                }
            } else {
                withClue("$where: the row's message variants (line ${row.at}): $substituted") {
                    substituted.any { it == message } shouldBe true
                }
            }

            val userCell =
                if (row.userCell.startsWith("(same sentence)")) messageCell else resolveCell(row.userCell, row, "user")
            val userVariants = quoted(userCell).ifEmpty { listOf(userCell) }
            if (!row.userCell.startsWith("(") || row.userCell.startsWith("(same sentence)")) {
                val subs = userVariants.map { substitute(it, vars, "$where (user_message row at line ${row.at})") }
                withClue("$where: the row's user_message (line ${row.at}): $subs") { subs.any { it == user } shouldBe true }
            }
        }

        val members = docMembers(row)
        val wire = error["details"] ?: mapper.createObjectNode()
        val wireKeys = wire.fieldNames().asSequence().toSet()
        withClue("$where: details members — the row at line ${row.at} lists ${members.keys}, the wire sent $wireKeys") {
            wireKeys shouldBe members.keys
        }
        members.forEach { (name, expected) ->
            val value = wire.get(name)
            withClue("$where: details.$name is present") { (value == null || value.isNull) shouldBe false }
            when (expected) {
                is String -> {
                    withClue("$where: details.$name == '$expected'") {
                        (value == null || value.isNull || value.asText() != expected) shouldBe false
                    }
                }

                is Set<*> -> {
                    withClue("$where: details.$name in $expected") {
                        (value == null || value.isNull || !expected.contains(value.asText())) shouldBe false
                    }
                }

                else -> {}
            }
        }
        details.forEach { (name, expected) ->
            when (expected) {
                is String -> {
                    withClue("$where: details.$name (this walk's own expectation)") {
                        wire.path(name).asText() shouldBe expected
                    }
                }

                is Int -> {
                    withClue("$where: details.$name (this walk's own expectation)") {
                        wire.path(name).asInt() shouldBe expected
                    }
                }

                else -> {}
            }
        }
        return wire
    }

    // ------------------------------------------------------------------ requests

    private fun get(
        path: String,
        session: String? = null,
        key: String? = null,
        accept: String? = null,
    ): Response =
        given()
            .port(port)
            .let { if (session != null) it.asSession(session) else it }
            .let { if (key != null) it.header("DP-API-Key", key) else it }
            .let { if (accept != null) it.header("Accept", accept) else it }
            .`when`()
            .get(path)

    private fun delete(
        path: String,
        key: String? = null,
    ): Response =
        given()
            .port(port)
            .let { if (key != null) it.header("DP-API-Key", key) else it }
            .`when`()
            .delete(path)

    private fun post(
        path: String,
        body: String,
        session: String? = null,
        key: String? = null,
    ): Response =
        given()
            .port(port)
            .let { if (session != null) it.asSession(session) else it }
            .let { if (key != null) it.header("DP-API-Key", key) else it }
            .contentType(ContentType.JSON)
            .body(body)
            .`when`()
            .post(path)

    private fun uuid(): String = UUID.randomUUID().toString()

    // ------------------------------------------------------------------ the stream

    private data class Frame(
        val event: String,
        val id: Int,
        val data: JsonNode,
    )

    private fun List<Frame>.of(event: String): List<Frame> = filter { it.event == event }

    /** A refresh stream read in the background, as the sibling runtime suite reads it. */
    private inner class LiveRefresh(
        val refreshId: String,
        private val response: HttpResponse<InputStream>,
    ) {
        private val seen = CopyOnWriteArrayList<Frame>()
        private val finished = CompletableFuture<Unit>()

        init {
            Thread {
                runCatching { parse(response.body()) { seen += it } }
                finished.complete(Unit)
            }.apply {
                isDaemon = true
                start()
            }
        }

        fun frames(): List<Frame> = seen.toList()

        fun done(seconds: Long) {
            finished.get(seconds, TimeUnit.SECONDS)
        }
    }

    private fun parse(
        input: InputStream,
        onFrame: (Frame) -> Unit,
    ) {
        var event: String? = null
        var id = 0
        BufferedReader(InputStreamReader(input)).forEachLine { line ->
            when {
                line.startsWith("event:") -> event = line.removePrefix("event:").trim()
                line.startsWith("id:") -> id = line.removePrefix("id:").trim().toInt()
                line.startsWith("data:") -> onFrame(Frame(event ?: "", id, mapper.readTree(line.removePrefix("data:").trim())))
            }
        }
    }

    private fun refreshRequest(
        dashboard: String,
        session: String,
        body: String,
    ): HttpRequest =
        HttpRequest
            .newBuilder(URI.create("http://localhost:$port/api/v1/dashboards/$dashboard/runtime/visualizations"))
            .header("Cookie", E2eSession.cookieHeader(session))
            .header(E2eSession.CSRF_HEADER, E2eSession.CSRF_TOKEN)
            .header("Content-Type", "application/json")
            .header("Accept", "text/event-stream")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()

    private fun openRefresh(
        dashboard: String,
        session: String,
        body: String,
    ): LiveRefresh {
        val refreshId = mapper.readTree(body)["refresh_id"].asText()
        val response = http.send(refreshRequest(dashboard, session, body), HttpResponse.BodyHandlers.ofInputStream())
        if (response.statusCode() != 200) error("status ${response.statusCode()}: ${response.body().readNBytes(600).decodeToString()}")
        return LiveRefresh(refreshId, response)
    }

    private fun refresh(
        dashboard: String,
        session: String,
        body: String,
        budgetSeconds: Long = STREAM_WAIT_SECONDS,
    ): List<Frame> {
        val live = openRefresh(dashboard, session, body)
        live.done(budgetSeconds)
        return live.frames().also {
            withClue("the stream must end with refresh_completed: ${it.map { f -> f.event }}") {
                it.last().event shouldBe "refresh_completed"
            }
        }
    }

    private fun configurationId(
        dashboard: String,
        session: String,
    ): String {
        val response = get("/api/v1/dashboards/$dashboard/runtime/config", session)
        withClue(response.asString().take(600)) { response.statusCode shouldBe 200 }
        return response.jsonPath().getString("data.configuration_id")
    }

    private fun refreshBody(
        configurationId: String,
        refreshId: String,
        selections: String = "{}",
        scope: String = "all",
        targets: String = "[]",
    ): String =
        """{"configuration_id":"$configurationId","instance_id":"$INSTANCE","refresh_id":"$refreshId","parameter_revision":1,""" +
            """"selections":$selections,"scope":"$scope","targets":$targets}"""

    /** Every error-bearing frame's own text, collected for the D5 scan. */
    private fun collectFailureTexts(frames: List<Frame>) {
        frames.filter { it.event == "source_failed" || it.event == "visualization_status" }.forEach {
            failureTexts += it.data.toString()
        }
    }

    // ------------------------------------------------------------------ fixture

    @Test
    @Order(1)
    fun `fixture - the workspace, the sources, the boards and the keys the walk provokes with`() {
        seedPeople()
        registerDatasource()
        createTemplates()
        createPipelines()
        releasePipelines()
        seedVisualizations()
        seedBoards()
        seedKeys()
        bindKeys()

        // The bound key reaches the runtime; the scratch source answers.
        val config = get("/api/v1/dashboards/$ERROR/runtime/config", key = KEY.plaintext)
        withClue(config.asString().take(600)) { config.statusCode shouldBe 200 }
        val sessionConfig = get("/api/v1/dashboards/$ERROR/runtime/config", session = ADMIN)
        withClue(sessionConfig.asString().take(600)) { sessionConfig.statusCode shouldBe 200 }
    }

    @Test
    @Order(2)
    @Suppress("LongMethod") // one table per test — its rows are the witness and are asserted together
    fun `the any-route table - every row before the handler`() {
        // 401 — no credentials at all
        refuse(
            "401 missing",
            get("/api/v1/dashboards/$ERROR/runtime/config"),
            "any",
            null,
            401,
            "auth.api_key.missing",
            "No credentials provided",
            "You are not signed in. Sign in and try again.",
        )
        // 401 — a key that is not one
        refuse(
            "401 invalid",
            get("/api/v1/dashboards/$ERROR/runtime/config", key = "dpk_ABCDEFGHIJKL.wrong-secret"),
            "any",
            null,
            401,
            "auth.api_key.invalid",
            "API key not recognized or revoked",
            "That key is not valid. An MCP key is created on the Keys page; an API key is created there too.",
        )
        // 401 — a real, bound key past its expiration
        refuse(
            "401 expired",
            get("/api/v1/dashboards/$ERROR/runtime/config", key = EXPIRED.plaintext),
            "any",
            null,
            401,
            "auth.api_key.expired",
            "API key past expiration",
            "That key has expired. Create a new one on the Keys page.",
        )
        // 403 — a dashboard key off the runtime routes
        val offSurface = get("/api/v1/pipelines", key = KEY.plaintext)
        val offDetails =
            refuse(
                "403 dashboard key off-surface",
                offSurface,
                "any",
                null,
                403,
                "endpoint.key_kind_refused",
                "",
                "",
                loose = true,
            )
        // 403 — an MCP key ON the runtime routes (the other arm: reason per kind)
        val mcpArm = get("/api/v1/dashboards/$ERROR/runtime/config", key = MCP_KEY.plaintext)
        val mcpDetails =
            refuse(
                "403 mcp key on the runtime routes",
                mcpArm,
                "any",
                null,
                403,
                "endpoint.key_kind_refused",
                "",
                "",
                loose = true,
            )
        withClue("the off-surface reason is per key kind") {
            offDetails["reason"].asText() shouldBe "dashboard_key_off_surface"
            mcpDetails["reason"].asText() shouldBe "mcp_key_off_surface"
        }
        // 429 — the limiter's own outage (fail-closed, 083): the marker user's minute counter is
        // seeded with a WRONGTYPE value, so the production INCR fails exactly as an outage would.
        // The current minute AND the next are seeded, so a request straddling the boundary still hits
        // a broken counter.
        val minute = Instant.now().epochSecond / 60
        listOf(minute, minute + 1).forEach { bucket ->
            val seeded = redis.execInContainer("redis-cli", "SET", "dp:rl:$LIMITER_USER:m:$bucket", "not-a-counter")
            withClue("seeding the broken minute counter $bucket") {
                seeded.exitCode shouldBe 0
                seeded.stdout.trim() shouldBe "OK"
            }
        }
        refuse(
            "429 limiter unavailable",
            get("/api/v1/dashboards/$ERROR/runtime/config", key = LIMITED.plaintext),
            "any",
            null,
            429,
            "rate_limit.unavailable",
            "The rate limiter could not evaluate this request and refused it.",
            "We couldn't check your request against our limits just now, so it wasn't run. Try again shortly.",
            details = mapOf("retry_after_seconds" to 1),
            retryAfter = true,
        )
        // 413 — over the request cap (this suite caps it at the legal minimum)
        val oversized = "x".repeat(70_000)
        refuse(
            "413 over the request cap",
            post("/api/v1/dashboards/$ERROR/runtime/parameters", oversized, key = KEY.plaintext),
            "any",
            null,
            413,
            "request.body_too_large",
            "Request body exceeded the $REQUEST_CAP-byte cap; refused before any parser read it.",
            "That request is too large. Send less data and try again.",
            vars = mapOf("bytes" to "$REQUEST_CAP"),
            details = mapOf("limit_bytes" to REQUEST_CAP),
        )
        // 400 — the body is not JSON at all
        refuse(
            "400 malformed",
            post("/api/v1/dashboards/$ERROR/runtime/visualizations", "{nope", key = KEY.plaintext),
            "any",
            null,
            400,
            "dashboard.validation.body_invalid",
            "Request body is not valid JSON: ",
            "This dashboard isn't valid yet. Every problem is listed with the field it concerns.",
            details = mapOf("reason" to "malformed_json"),
            prefixOnly = true,
        )
        // 400 — the path id is not an id
        refuse(
            "400 not a uuid",
            get("/api/v1/dashboards/not-a-uuid/runtime/config", key = KEY.plaintext),
            "any",
            null,
            400,
            "pipeline.execution.invalid_parameter_type",
            "Parameter 'id' is missing or not of the expected type.",
            "The pipeline run couldn't be completed.",
            vars = mapOf("name" to "id"),
            details = mapOf("parameter" to "id"),
        )
        // 405 — the verb
        val method = delete("/api/v1/dashboards/$ERROR/runtime/config", key = KEY.plaintext)
        val allowed =
            refuse(
                "405 method",
                method,
                "any",
                null,
                405,
                "pipeline.execution.aborted",
                "DELETE is not supported on this endpoint.",
                "That action isn't available on this address.",
                vars = mapOf("METHOD" to "DELETE"),
                details = mapOf("reason" to "method_not_allowed"),
            )
        withClue("the Allow header lists the verbs, and details.allowed mirrors it") {
            method.header("Allow") shouldContain "GET"
            allowed["allowed"].map { it.asText() } shouldContain "GET"
        }
        // 406 — the Accept header
        val accept = get("/api/v1/dashboards/$ERROR/runtime/config", key = KEY.plaintext, accept = "text/plain")
        val produces =
            refuse(
                "406 not acceptable",
                accept,
                "any",
                null,
                406,
                "endpoint.not_acceptable",
                "This route cannot produce a representation the request's Accept header admits.",
                "This address can't answer in the format the request asked for.",
            )
        withClue("details.produces carries the route's own media types") {
            produces["produces"].map { it.asText() } shouldContain "application/json"
        }
    }

    @Test
    @Order(3)
    @Suppress("LongMethod") // one table per test — its rows are the witness and are asserted together
    fun `the config rows - not_found, the version 404, the dependency reasons, the kind refusal`() {
        val unknown = uuid()
        refuse(
            "config 404 unknown board",
            get("/api/v1/dashboards/$unknown/runtime/config", key = KEY.plaintext),
            "route",
            "config",
            404,
            "dashboard.not_found",
            "Dashboard '$unknown' not found.",
            "We couldn't find that dashboard.",
            vars = mapOf("id" to unknown),
            details = mapOf("id" to unknown),
        )
        // config 404 absent version — a session may name one; the query parameter carries it
        val versioned =
            get("/api/v1/dashboards/$ERROR/runtime/config?version=99", session = ADMIN, accept = "application/json")
        refuse(
            "config 404 absent version",
            versioned,
            "route",
            "config",
            404,
            "dashboard.not_found",
            "The dashboard '$ERROR' has no version 99.",
            "We couldn't find that dashboard.",
            vars = mapOf("id" to ERROR, "version" to "99"),
            details = mapOf("id" to ERROR, "version" to 99),
        )
        // The three dependency reasons, one board each
        refuse(
            "config dependency not_read_only (a writer source)",
            get("/api/v1/dashboards/$UNSAFE/runtime/config", key = KEY.plaintext),
            "route",
            "config",
            409,
            "dashboard.runtime.dependency_missing",
            "A source this dashboard pins no longer holds.",
            "This dashboard changed while it was open. Reload it and try again.",
            vars = mapOf("kind" to "source"),
            details = mapOf("dependency" to "source", "name" to "w", "reason" to "not_read_only"),
        )
        refuse(
            "config dependency not_released (a draft visualization)",
            get("/api/v1/dashboards/$DEPEND/runtime/config", key = KEY.plaintext),
            "route",
            "config",
            409,
            "dashboard.runtime.dependency_missing",
            "A visualization this dashboard pins is not released — release it first, then try this board again.",
            "This dashboard changed while it was open. Reload it and try again.",
            vars = mapOf("kind" to "visualization"),
            details = mapOf("dependency" to "visualization", "name" to "v1", "reason" to "not_released"),
        )
        refuse(
            "config dependency not_found (a pin whose visualization no longer exists)",
            get("/api/v1/dashboards/$GONE/runtime/config", key = KEY.plaintext),
            "route",
            "config",
            409,
            "dashboard.runtime.dependency_missing",
            "A visualization this dashboard pins no longer holds.",
            "This dashboard changed while it was open. Reload it and try again.",
            vars = mapOf("kind" to "visualization"),
            details = mapOf("dependency" to "visualization", "name" to "v1", "reason" to "not_found"),
        )
        refuse(
            "config kind_refused (a key may not name a version)",
            get("/api/v1/dashboards/$ERROR/runtime/config?version=1", key = KEY.plaintext),
            "route",
            "config",
            403,
            "dashboard.key.kind_refused",
            "A dashboard key may not name a dashboard version — the version routes are the preview page's, a session's.",
            "This key can't be used here.",
            details = mapOf("reason" to "version_is_session_only"),
        )
    }

    @Test
    @Order(4)
    fun `the parameters rows - shape, dependency, stale, not_found`() {
        // The body's own shape: intent is judged first
        refuse(
            "parameters shape",
            post("/api/v1/dashboards/$ERROR/runtime/parameters", "{}", session = VIEWER),
            "route",
            "parameters",
            400,
            "dashboard.validation.body_invalid",
            "The request's 'intent' is not acceptable.",
            "This dashboard isn't valid yet. Every problem is listed with the field it concerns.",
            vars = mapOf("path" to "intent"),
            details = mapOf("path" to "intent", "reason" to "missing"),
        )
        // The resolver runs before the evaluation
        refuse(
            "parameters dependency",
            post("/api/v1/dashboards/$UNSAFE/runtime/parameters", parametersBody(), session = VIEWER),
            "route",
            "parameters",
            409,
            "dashboard.runtime.dependency_missing",
            "A source this dashboard pins no longer holds.",
            "This dashboard changed while it was open. Reload it and try again.",
            vars = mapOf("kind" to "source"),
            details = mapOf("dependency" to "source", "name" to "w", "reason" to "not_read_only"),
        )
        val cid = configurationId(ERROR, VIEWER)
        refuse(
            "parameters stale",
            post(
                "/api/v1/dashboards/$ERROR/runtime/parameters",
                parametersBody(configurationId = "0".repeat(64)),
                session = VIEWER,
            ),
            "route",
            "parameters",
            409,
            "dashboard.runtime.configuration_stale",
            "This dashboard changed while it was open. Reload it and try again.",
            "This dashboard changed while it was open. Reload it and try again.",
            details = mapOf("configuration_id" to cid),
        )
        val unknown = uuid()
        refuse(
            "parameters 404",
            post("/api/v1/dashboards/$unknown/runtime/parameters", parametersBody(), session = VIEWER),
            "route",
            "parameters",
            404,
            "dashboard.not_found",
            "Dashboard '$unknown' not found.",
            "We couldn't find that dashboard.",
            vars = mapOf("id" to unknown),
            details = mapOf("id" to unknown),
        )
    }

    @Test
    @Order(5)
    @Suppress("LongMethod") // one table per test — its rows are the witness and are asserted together
    fun `the refresh rows - kind, reused, malformed, 404, stale, selections, shape, targets, dependency`() {
        refuse(
            "refresh kind_refused",
            post("/api/v1/dashboards/$ERROR/runtime/visualizations?version=1", refreshBody("0".repeat(64), uuid()), key = KEY.plaintext),
            "route",
            "refresh",
            403,
            "dashboard.key.kind_refused",
            "A dashboard key may not name a dashboard version — the version routes are the preview page's, a session's.",
            "This key can't be used here.",
            details = mapOf("reason" to "version_is_session_only"),
        )
        // A GOOD refresh first — its id is then single-use (the good refresh and the reuse are
        // the SAME board, or the reuse would be a plain unknown-id 404)
        val cid = configurationId(ERROR, VIEWER)
        val echoCid = configurationId(ECHO, VIEWER)
        val echoRefreshId = uuid()
        refresh(ECHO, VIEWER, refreshBody(echoCid, echoRefreshId))
        refuse(
            "refresh reused id",
            post("/api/v1/dashboards/$ECHO/runtime/visualizations", refreshBody(echoCid, echoRefreshId), session = VIEWER),
            "route",
            "refresh",
            400,
            "dashboard.validation.body_invalid",
            "The request's 'refresh_id' is not acceptable.",
            "This dashboard isn't valid yet. Every problem is listed with the field it concerns.",
            vars = mapOf("path" to "refresh_id"),
            details = mapOf("path" to "refresh_id", "reason" to "reused"),
        )
        refuse(
            "refresh malformed id (a v1 UUID is not a client-minted v4)",
            post("/api/v1/dashboards/$ERROR/runtime/visualizations", refreshBody(cid, V1_UUID), session = VIEWER),
            "route",
            "refresh",
            400,
            "dashboard.validation.body_invalid",
            "The request's 'refresh_id' is not acceptable.",
            "This dashboard isn't valid yet. Every problem is listed with the field it concerns.",
            vars = mapOf("path" to "refresh_id"),
            details = mapOf("path" to "refresh_id", "reason" to "malformed"),
        )
        val unknown = uuid()
        refuse(
            "refresh 404",
            post("/api/v1/dashboards/$unknown/runtime/visualizations", refreshBody(cid, uuid()), session = VIEWER),
            "route",
            "refresh",
            404,
            "dashboard.not_found",
            "Dashboard '$unknown' not found.",
            "We couldn't find that dashboard.",
            vars = mapOf("id" to unknown),
            details = mapOf("id" to unknown),
        )
        refuse(
            "refresh stale",
            post("/api/v1/dashboards/$ERROR/runtime/visualizations", refreshBody("0".repeat(64), uuid()), session = VIEWER),
            "route",
            "refresh",
            409,
            "dashboard.runtime.configuration_stale",
            "This dashboard changed while it was open. Reload it and try again.",
            "This dashboard changed while it was open. Reload it and try again.",
            details = mapOf("configuration_id" to cid),
        )
        // The selection's VALUE is the marker — it must never surface. An unknown value would be
        // silently reset (the selector's priority), so the marker rides a WRONG-TYPED value — the
        // one shape the evaluator refuses outright.
        refuse(
            "refresh selections_invalid",
            post(
                "/api/v1/dashboards/$PARAMS/runtime/visualizations",
                refreshBody(configurationId(PARAMS, VIEWER), uuid(), selections = """{"country":{"value":"$SELECTION_MARKER"}}"""),
                session = VIEWER,
            ),
            "route",
            "refresh",
            400,
            "dashboard.validation.body_invalid",
            "The selections are not valid for this dashboard's parameters.",
            "This dashboard isn't valid yet. Every problem is listed with the field it concerns.",
            details = mapOf("path" to "selections", "reason" to "selections_invalid", "parameters" to listOf("country")),
        )
        refuse(
            "refresh scope/targets disagree (scope all names targets)",
            post(
                "/api/v1/dashboards/$ERROR/runtime/visualizations",
                refreshBody(cid, uuid(), scope = "all", targets = """["v1"]"""),
                session = VIEWER,
            ),
            "route",
            "refresh",
            400,
            "dashboard.validation.body_invalid",
            "The request's 'targets' is not acceptable.",
            "This dashboard isn't valid yet. Every problem is listed with the field it concerns.",
            vars = mapOf("path" to "targets"),
            details = mapOf("path" to "targets", "reason" to "unexpected"),
        )
        refuse(
            "refresh empty targets",
            post("/api/v1/dashboards/$ERROR/runtime/visualizations", refreshBody(cid, uuid(), scope = "targets"), session = VIEWER),
            "route",
            "refresh",
            400,
            "dashboard.validation.empty_targets",
            "A refresh with scope 'targets' must name at least one visualization.",
            "This dashboard isn't valid yet. Every problem is listed with the field it concerns.",
            details = mapOf("field" to "targets"),
        )
        refuse(
            "refresh target is not an occurrence",
            post(
                "/api/v1/dashboards/$ERROR/runtime/visualizations",
                refreshBody(cid, uuid(), scope = "targets", targets = """["nope"]"""),
                session = VIEWER,
            ),
            "route",
            "refresh",
            400,
            "dashboard.validation.target_not_visualization",
            "A refresh target must be a visualization occurrence of this dashboard.",
            "This dashboard isn't valid yet. Every problem is listed with the field it concerns.",
            details = mapOf("field" to "targets", "name" to "nope"),
        )
        refuse(
            "refresh dependency",
            post("/api/v1/dashboards/$UNSAFE/runtime/visualizations", refreshBody("0".repeat(64), uuid()), session = VIEWER),
            "route",
            "refresh",
            409,
            "dashboard.runtime.dependency_missing",
            "A source this dashboard pins no longer holds.",
            "This dashboard changed while it was open. Reload it and try again.",
            vars = mapOf("kind" to "source"),
            details = mapOf("dependency" to "source", "name" to "w", "reason" to "not_read_only"),
        )
    }

    @Test
    @Order(6)
    fun `the abort rows - shape, refresh_not_found, the version 404`() {
        refuse(
            "abort shape",
            post("/api/v1/dashboards/$ERROR/runtime/refreshes/${uuid()}/abort", "{}", session = VIEWER),
            "route",
            "abort",
            400,
            "dashboard.validation.body_invalid",
            "The request's 'instance_id' is not acceptable.",
            "This dashboard isn't valid yet. Every problem is listed with the field it concerns.",
            vars = mapOf("path" to "instance_id"),
            details = mapOf("path" to "instance_id", "reason" to "missing"),
        )
        val unknown = uuid()
        refuse(
            "abort refresh_not_found",
            post("/api/v1/dashboards/$ERROR/runtime/refreshes/$unknown/abort", """{"instance_id":"$INSTANCE"}""", session = VIEWER),
            "route",
            "abort",
            404,
            "dashboard.refresh.not_found",
            "Refresh '$unknown' not found.",
            "This dashboard couldn't be refreshed right now. Try again in a moment.",
            vars = mapOf("refresh_id" to unknown),
            details = mapOf("refresh_id" to unknown),
        )
        refuse(
            "abort 404 absent version",
            post(
                "/api/v1/dashboards/$ERROR/runtime/refreshes/${uuid()}/abort?version=99",
                """{"instance_id":"$INSTANCE"}""",
                session = VIEWER,
            ),
            "route",
            "abort",
            404,
            "dashboard.not_found",
            "The dashboard '$ERROR' has no version 99.",
            "We couldn't find that dashboard.",
            vars = mapOf("id" to ERROR, "version" to "99"),
            details = mapOf("id" to ERROR, "version" to 99),
        )
    }

    @Test
    @Order(7)
    @Suppress("LongMethod") // one table per test — its frames are the witness and are asserted together
    fun `the stream - the failure frames as the reference states them`() {
        // ECHO — the marker-bearing board: the marker travels ONLY in the data frames
        val echo = refresh(ECHO, VIEWER, refreshBody(configurationId(ECHO, VIEWER), uuid()))
        collectFailureTexts(echo)
        val echoData = echo.of("visualization_data").single()
        withClue("the authorized row cell reaches the data frames") {
            echoData.data["bindings"]["cells.c"].map { it.asText() } shouldBe listOf(ROW_MARKER)
        }
        echo
            .of("refresh_completed")
            .single()
            .data["status"]
            .asText() shouldBe "COMPLETED"

        // MIXED — a failed source errors its target, the other is served, the refresh is PARTIAL
        val mixed = refresh(MIXED, VIEWER, refreshBody(configurationId(MIXED, VIEWER), uuid()))
        collectFailureTexts(mixed)
        val failed = mixed.of("source_failed").single()
        withClue("source_failed names the source") { failed.data["source"].asText() shouldBe "bad" }
        withClue("source_failed's message is the fixed sentence, never the driver's") {
            failed.data["error"]["message"].asText() shouldBe "The source did not produce a result."
        }
        withClue("a driver's text never reaches the stream") {
            failed.data.toString() shouldNotContain "division"
        }
        withClue("the failed source's code is a handle from the open set") {
            failed.data["error"]["code"].asText() shouldStartWith "pipeline."
        }
        withClue("the healthy target is still served") {
            mixed.of("visualization_data").map { it.data["name"].asText() } shouldBe listOf("vok")
        }
        val vbad = mixed.of("visualization_status").last { it.data["name"].asText() == "vbad" }
        withClue("the errored target's state") { vbad.data["state"].asText() shouldBe "error" }
        withClue("the errored target's stage") { vbad.data["stage"].asText() shouldBe "source" }
        withClue("a failed source gives the sentence's bare form — no column is implicated") {
            vbad.data["reason"]["message"].asText() shouldBe "A source this visualization reads failed."
        }
        val vcm = mixed.of("visualization_status").last { it.data["name"].asText() == "vcm" }
        withClue("a contract-mismatched source implicates the column") {
            vcm.data["reason"]["message"].asText() shouldBe
                "A source this visualization reads failed (column 'x')."
        }
        mixed
            .of("refresh_completed")
            .single()
            .data["status"]
            .asText() shouldBe "PARTIAL"

        // BIG — the byte cap fails inside the stream, at the budget stage
        val big = refresh(BIG, VIEWER, refreshBody(configurationId(BIG, VIEWER), uuid()))
        collectFailureTexts(big)
        withClue("BIG's source_failed code") {
            big
                .of("source_failed")
                .single()
                .data["error"]["code"]
                .asText() shouldBe "dashboard.refresh.result_too_large"
        }
        val vbig = big.of("visualization_status").last()
        withClue("BIG's stage") { vbig.data["stage"].asText() shouldBe "budget" }
        withClue("the budget sentence") {
            vbig.data["reason"]["message"].asText() shouldBe "The result was larger than this dashboard may hold."
        }
        big
            .of("refresh_completed")
            .single()
            .data["status"]
            .asText() shouldBe "FAILED"

        // HUNG — the occurrence's own deadline, at the timeout stage
        val hung = refresh(HUNG, VIEWER, refreshBody(configurationId(HUNG, VIEWER), uuid()), budgetSeconds = 30)
        collectFailureTexts(hung)
        withClue("HUNG's source_failed code") {
            hung
                .of("source_failed")
                .single()
                .data["error"]["code"]
                .asText() shouldBe "pipeline.execution.timeout"
        }
        val vh = hung.of("visualization_status").last()
        withClue("HUNG's stage") { vh.data["stage"].asText() shouldBe "timeout" }
        withClue("the timeout sentence") {
            vh.data["reason"]["message"].asText() shouldBe "The visualization did not finish in time."
        }
        hung
            .of("refresh_completed")
            .single()
            .data["status"]
            .asText() shouldBe "FAILED"
    }

    @Test
    @Order(8)
    fun `D5 - no row, no selection value, no credential ever surfaces in a refusal or a failure frame`() {
        withClue("the walk refused something") { answerBodies.size shouldBeGreaterThanOrEqual 20 }
        val scanned = answerBodies + failureTexts
        withClue("the selection VALUE never surfaces") {
            scanned.forEach { it shouldNotContain SELECTION_MARKER }
        }
        withClue("the key's plaintext never surfaces") {
            scanned.forEach {
                it shouldNotContain KEY.plaintext
                it shouldNotContain EXPIRED.plaintext
                it shouldNotContain MCP_KEY.plaintext
            }
        }
        withClue("the authorized row cell never surfaces in a refusal or failure frame — only in data frames") {
            scanned.forEach { it shouldNotContain ROW_MARKER }
        }
    }

    @Test
    @Order(9)
    fun `the stream table - its frames, sentences and statuses are the ones the walk observed`() {
        val streamRow = { frame: String ->
            reference().lines().firstOrNull { it.startsWith("| `$frame`") }
                ?: fail("the reference's stream table has no '$frame' row")
        }
        val source = streamRow("source_failed")
        val status = streamRow("visualization_status")
        val completed = streamRow("refresh_completed")

        withClue("the source_failed row quotes the fixed sentence") {
            source shouldContain "\"The source did not produce a result.\""
        }
        withClue("the closed codes the walk observed are listed") {
            source shouldContain "pipeline.execution.timeout"
            source shouldContain "dashboard.refresh.result_too_large"
        }
        withClue("the stage sentences are quoted as the walk observed them") {
            status shouldContain "A source this visualization reads failed (column '<column>')."
            status shouldContain "The result was larger than this dashboard may hold."
            status shouldContain "The visualization did not finish in time."
        }
        // the payload cell: `status: COMPLETED | PARTIAL | FAILED | ABORTED | TIMED_OUT`, `targets{...}`
        val statuses =
            cells(completed)[1]
                .substringAfter("`")
                .substringBefore("`")
                .removePrefix("status: ")
                .split("|")
                .map { it.trim() }
        withClue("the statuses the walk observed are listed: $statuses") {
            listOf("COMPLETED", "PARTIAL", "FAILED", "TIMED_OUT").forEach { it shouldBeIn statuses }
        }
    }

    @Test
    @Order(10)
    fun `the floor - every row of the two HTTP tables is provoked here or named where it is proved`() {
        val unproved =
            docRows
                .filter { it.table == "any" || it.table == "route" }
                .filter { provoked["${it.table}|${it.route}|${it.status}|${it.code}"] == null }
                .filter { it.code !in provedElsewhere }
        withClue(
            "rows the walk neither provoked nor named a sibling test for (by doc line): " +
                unproved.joinToString("; ") { "line ${it.at}: ${it.route ?: "(any)"} ${it.status} ${it.code}" },
        ) { unproved shouldBe emptyList() }
    }

    // ------------------------------------------------------------------ seeding

    private fun seedPeople() {
        sql("INSERT INTO workspaces (id, name, display_name) VALUES ('$WORKSPACE_ID', '$WORKSPACE', 'Error Reference')")
        listOf(ADMIN_ID to "admin", VIEWER_ID to "viewer").forEach { (id, slug) ->
            sql(
                "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) VALUES " +
                    "('$id', '$slug@dberr.test', '$slug', 'test', 'dberr-$slug-sub', TRUE, ${slug == "admin"})",
            )
            sql(
                "INSERT INTO workspace_members (workspace_id, user_id, role) VALUES " +
                    "('$WORKSPACE_ID', '$id', ${if (slug == "admin") "'workspace_admin'" else "'viewer'"})",
            )
        }
    }

    private fun registerDatasource() {
        val created =
            given()
                .port(port)
                .asSession(ADMIN)
                .contentType(ContentType.JSON)
                .body(
                    """{"name":"dberr-src","display_name":"Error reference source","dialect":"POSTGRES","jdbc_url":"${source.jdbcUrl}",""" +
                        """"username":"${source.username}","password":"${source.password}"}""",
                ).post("/api/v1/datasources")
        withClue(created.asString().take(EXCERPT)) { created.statusCode shouldBe 201 }
    }

    private fun createTemplates() {
        TEMPLATES.forEach { (id, body) ->
            val response =
                given()
                    .port(port)
                    .asSession(ADMIN)
                    .contentType(ContentType.JSON)
                    .body(
                        """{"id": "$id", "dialect": "POSTGRES", "display_name": "walk source", "description": "", """ +
                            """"imports": [], "body": "$body"}""",
                    ).post("/api/v1/templates")
            withClue("template $id: ${response.asString().take(EXCERPT)}") { response.statusCode shouldBe 201 }
        }
    }

    private fun createPipeline(
        name: String,
        template: String,
        parameters: Map<String, Any> = emptyMap(),
        writeBack: Boolean = false,
    ) {
        val node =
            mapOf(
                "id" to "read",
                "description" to "the walk's source",
                "type" to "DQL",
                "source" to "dberr-src",
                "template" to mapOf("id" to template, "version" to 1),
                "output" to
                    if (writeBack) {
                        mapOf("target" to "datasource", "datasource" to "dberr-src", "table" to "dberr_target", "mode" to "append")
                    } else {
                        mapOf("target" to "caller")
                    },
                "depends_on" to emptyList<String>(),
            )
        val body =
            mapOf(
                "schema_version" to 1,
                "name" to name,
                "display_name" to name,
                "description" to "the error reference walk's source",
                "parameters" to parameters,
                "nodes" to listOf(node),
            )
        val response =
            given()
                .port(port)
                .asSession(ADMIN)
                .contentType(ContentType.JSON)
                .body(mapper.writeValueAsString(body))
                .post("/api/v1/pipelines")
        withClue("pipeline $name: ${response.asString().take(EXCERPT)}") { response.statusCode shouldBe 201 }
    }

    private fun createPipelines() {
        createPipeline(PIPELINE_OK, "dberr/templates/ok.sql")
        createPipeline(PIPELINE_ECHO, "dberr/templates/echo.sql")
        createPipeline(PIPELINE_BOOM, "dberr/templates/boom.sql")
        createPipeline(PIPELINE_CM, "dberr/templates/cm.sql")
        createPipeline(PIPELINE_HANG, "dberr/templates/hang.sql")
        createPipeline(PIPELINE_BIG, "dberr/templates/big.sql")
        createPipeline(PIPELINE_WRITER, "dberr/templates/writer.sql", writeBack = true)
        createPipeline(
            PIPELINE_BY_COUNTRY,
            "dberr/templates/by_country.sql",
            parameters = mapOf("country" to mapOf("type" to "STRING", "required" to true)),
        )
    }

    private fun releasePipelines() {
        listOf(PIPELINE_OK, PIPELINE_ECHO, PIPELINE_BOOM, PIPELINE_CM, PIPELINE_HANG, PIPELINE_BIG, PIPELINE_WRITER, PIPELINE_BY_COUNTRY)
            .forEach { name ->
                sql(
                    "UPDATE pipeline_versions SET status = 'RELEASED', released_at = NOW(), released_by = '$ADMIN_ID' " +
                        "WHERE version = 1 AND pipeline_id = (SELECT id FROM pipelines " +
                        "WHERE name = '$name' AND workspace_id = '$WORKSPACE_ID')",
                )
                sql("UPDATE pipelines SET current_version = 1 WHERE name = '$name' AND workspace_id = '$WORKSPACE_ID'")
            }
    }

    private fun seedVisualizations() {
        listOf(
            VIZ_X to vizBody("x", "INTEGER"),
            VIZ_C to vizBody("c", "STRING"),
            VIZ_DRAFT to vizBody("x", "INTEGER"),
            // VIZ_GONE is deliberately NOT seeded — the GONE board pins a name that no longer
            // exists anywhere, which is what makes the resolver answer "not found".
        ).forEach { (name, body) -> seedArtifact("visualizations", "visualization_versions", "visualization_id", uuid(), name, body) }
        // The DEPEND board pins a DRAFT visualization; the GONE board pins one that no longer exists
        sql(
            "UPDATE visualization_versions SET status = 'DRAFT', released_at = NULL, released_by = NULL, " +
                "discarded_at = NULL, discarded_by = NULL WHERE visualization_id = " +
                "(SELECT id FROM visualizations WHERE name = '$VIZ_DRAFT' AND workspace_id = '$WORKSPACE_ID')",
        )
    }

    private fun vizBody(
        column: String,
        type: String,
    ): String =
        """{"display_name":"$column","renderer":{"kind":"table","version":"1"},"inputs":{"main":{"columns":[{"name":"$column",""" +
            """"type":"$type","nullable":false}]}},"config":{},"bindings":{"cells.$column":"$column"}}"""

    private fun seedBoards() {
        val setId = createParameterSet()
        board(ERROR, listOf(src("s1", PIPELINE_OK)), listOf(occ("v1", VIZ_X, "s1")))
        board(ECHO, listOf(src("s1", PIPELINE_ECHO)), listOf(occ("v1", VIZ_C, "s1")))
        board(
            MIXED,
            listOf(
                src("ok", PIPELINE_OK),
                src("bad", PIPELINE_BOOM),
                src("cm", PIPELINE_CM),
            ),
            listOf(occ("vok", VIZ_X, "ok"), occ("vbad", VIZ_X, "bad"), occ("vcm", VIZ_X, "cm")),
        )
        board(UNSAFE, listOf(src("w", PIPELINE_WRITER)), listOf(occ("vw", VIZ_X, "w")))
        board(BIG, listOf(src("s1", PIPELINE_BIG)), listOf(occ("vbig", VIZ_X, "s1")))
        board(HUNG, listOf(src("s1", PIPELINE_HANG)), listOf(occ("vh", VIZ_X, "s1", timeout = 2)), refreshSeconds = 25)
        board(
            PARAMS,
            listOf(src("s1", PIPELINE_BY_COUNTRY, """{"country":{"parameter":"country"}}""")),
            listOf(occ("vc", VIZ_C, "s1")),
            set = setId,
        )
        board(DEPEND, listOf(src("s1", PIPELINE_OK)), listOf(occ("v1", VIZ_DRAFT, "s1")))
        board(GONE, listOf(src("s1", PIPELINE_OK)), listOf(occ("v1", VIZ_GONE, "s1")))
    }

    private fun board(
        id: String,
        sources: List<String>,
        occurrences: List<String>,
        set: String? = null,
        refreshSeconds: Int? = null,
    ) {
        val body =
            mapper.createObjectNode().apply {
                put("display_name", id)
                set?.let { set<JsonNode>("parameter_set", mapper.readTree("""{"name":"$PARAMETER_SET","version":1}""")) }
                set<JsonNode>("sources", mapper.readTree(sources.joinToString(",", "[", "]")))
                set<JsonNode>("visualizations", mapper.readTree(occurrences.joinToString(",", "[", "]")))
                set<JsonNode>("layout", mapper.readTree("{}"))
                refreshSeconds?.let { set<JsonNode>("timeouts", mapper.readTree("""{"refresh_seconds":$it}""")) }
            }
        seedArtifact("dashboards", "dashboard_versions", "dashboard_id", id, "dberr/boards/$id", body.toString())
    }

    private fun src(
        name: String,
        pipeline: String,
        parameters: String = "{}",
    ): String = """{"name":"$name","pipeline":{"name":"$pipeline","version":1},"parameters":$parameters}"""

    private fun occ(
        name: String,
        visualization: String,
        source: String,
        timeout: Int? = null,
    ): String =
        """{"name":"$name","type":"visualization","visualization":{"name":"$visualization","version":1},"""" +
            """inputs":{"main":{"source":"$source"}}""" + (timeout?.let { ""","timeout_seconds":$it""" } ?: "") + "}"

    private fun createParameterSet(): String {
        val body =
            mapper.writeValueAsString(
                mapOf(
                    "name" to PARAMETER_SET,
                    "display_name" to "Country",
                    "description" to "",
                    "parameters" to
                        listOf(
                            mapOf(
                                "name" to "country",
                                "label" to "Country",
                                "type" to "STRING",
                                "kind" to "SELECT",
                                "cardinality" to "SINGLE",
                                "required" to true,
                                "source" to
                                    mapOf(
                                        "constants" to
                                            listOf(
                                                mapOf("value" to "USA", "display_value" to "United States", "is_default" to true),
                                                mapOf("value" to "CAN", "display_value" to "Canada", "is_default" to false),
                                            ),
                                    ),
                                "presentation" to mapOf("control" to "dropdown"),
                            ),
                        ),
                ),
            )
        val created =
            given()
                .port(port)
                .asSession(ADMIN)
                .contentType(ContentType.JSON)
                .body(body)
                .post("/api/v1/parameter-sets")
        withClue(created.asString().take(EXCERPT)) { created.statusCode shouldBe 201 }
        sql(
            "UPDATE parameter_set_versions SET status = 'RELEASED', released_at = NOW(), released_by = '$ADMIN_ID' " +
                "WHERE version = 1 AND parameter_set_id = (SELECT id FROM parameter_sets " +
                "WHERE name = '$PARAMETER_SET' AND workspace_id = '$WORKSPACE_ID')",
        )
        return rows("SELECT id::text AS i FROM parameter_sets WHERE name = '$PARAMETER_SET' AND workspace_id = '$WORKSPACE_ID'")
            .single()["i"]!!
    }

    private fun seedKeys() {
        // The key owners: synthetic service users, exactly as the sibling key suite seeds them
        // (api_keys.user_id carries a foreign key — the rows must exist).
        listOf(KEY, EXPIRED, MCP_KEY, LIMITED).forEach { key ->
            sql(
                "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin, kind) VALUES " +
                    "('${key.ownerId}', '${key.id.lowercase()}@keys.invalid', '${key.name}', 'key', '${key.id}', TRUE, FALSE, 'service')",
            )
        }
        listOf(
            Triple(KEY, "dashboard", "dashboard_viewer"),
            Triple(EXPIRED, "dashboard", "dashboard_viewer"),
            Triple(MCP_KEY, "mcp", "author"),
            Triple(LIMITED, "dashboard", "dashboard_viewer"),
        ).forEach { (key, kind, role) ->
            sql(
                "INSERT INTO api_keys (id, user_id, created_by, name, key_hash, workspace_id, kind, role) " +
                    "VALUES ('${key.id}', '${key.ownerId}', '$ADMIN_ID', '${key.name}', '${key.hash}', " +
                    "'$WORKSPACE_ID', '$kind', '$role')",
            )
        }
        sql("UPDATE api_keys SET expires_at = NOW() - INTERVAL '1 hour' WHERE id = '${EXPIRED.id}'")
    }

    private fun bindKeys() {
        listOf(KEY, EXPIRED, LIMITED).forEach { key ->
            val bound =
                given()
                    .port(port)
                    .asSession(ADMIN)
                    .contentType(ContentType.JSON)
                    .body("""{"api_key_id": "${key.id}", "name_prefix": "dberr"}""")
                    .post("/api/v1/dashboards/bindings")
            withClue(bound.asString().take(EXCERPT)) { bound.statusCode shouldBe 201 }
        }
    }

    private fun seedArtifact(
        table: String,
        versions: String,
        fk: String,
        id: String,
        name: String,
        body: String,
    ) {
        sql(
            "INSERT INTO $table (id, workspace_id, name, display_name, description, current_version, created_by) " +
                "VALUES ('$id', '$WORKSPACE_ID', '$name', '$name', '', 1, '$ADMIN_ID')",
        )
        sql(
            "INSERT INTO $versions ($fk, version, body_json, status, body_hash, released_at, released_by, created_by) " +
                "VALUES ('$id', 1, '${body.replace("'", "''")}'::jsonb, 'RELEASED', 'seeded-$id', NOW(), '$ADMIN_ID', '$ADMIN_ID')",
        )
    }

    private fun parametersBody(configurationId: String = "0".repeat(64)): String =
        """{"configuration_id":"$configurationId","instance_id":"$INSTANCE","selections":{},"intent":"bootstrap"}"""

    // ------------------------------------------------------------------ SQL

    private fun sql(statement: String) {
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection.createStatement().use { it.execute(statement) }
        }
    }

    /** Each row keyed by its column LABEL — the walk's queries alias what they select. */
    private fun rows(query: String): List<Map<String, String>> =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection
                .createStatement()
                .executeQuery(query)
                .use { result ->
                    val columns = (1..result.metaData.columnCount).map { result.metaData.getColumnLabel(it) }
                    buildList {
                        while (result.next()) {
                            add(columns.associateWith { result.getString(it) ?: "NULL" })
                        }
                    }
                }
        }

    // ------------------------------------------------------------------ companion

    companion object {
        private const val REFERENCE_NAME = "dashboards-errors"
        private const val EXCERPT = 600
        private const val STREAM_WAIT_SECONDS = 60L
        private const val REQUEST_CAP = 65_536
        private const val INSTANCE = "11111111-1111-4111-8111-111111111111"
        private const val V1_UUID = "00000000-0000-1000-8000-000000000000"

        private const val WORKSPACE = "dberr"
        private const val PIPELINE_OK = "dberr/pipelines/ok"
        private const val PIPELINE_ECHO = "dberr/pipelines/echo"
        private const val PIPELINE_BOOM = "dberr/pipelines/boom"
        private const val PIPELINE_CM = "dberr/pipelines/cm"
        private const val PIPELINE_HANG = "dberr/pipelines/hang"
        private const val PIPELINE_BIG = "dberr/pipelines/big"
        private const val PIPELINE_WRITER = "dberr/pipelines/writer"
        private const val PIPELINE_BY_COUNTRY = "dberr/pipelines/by_country"
        private const val VIZ_X = "dberr/charts/x"
        private const val VIZ_C = "dberr/charts/c"
        private const val VIZ_DRAFT = "dberr/charts/draft"
        private const val VIZ_GONE = "dberr/charts/gone"
        private const val PARAMETER_SET = "dberr/sets/country"

        // D5 — the markers: a row cell, a selection value, and the keys' own plaintext
        private const val ROW_MARKER = "DBR-ROW-MARKER"
        private const val SELECTION_MARKER = "DBR-SELECTION-MARKER"

        private val WORKSPACE_ID = UUID.randomUUID().toString()
        private val ADMIN_ID = UUID.randomUUID().toString()
        private val VIEWER_ID = UUID.randomUUID().toString()

        private val ERROR = UUID.randomUUID().toString()
        private val ECHO = UUID.randomUUID().toString()
        private val MIXED = UUID.randomUUID().toString()
        private val UNSAFE = UUID.randomUUID().toString()
        private val BIG = UUID.randomUUID().toString()
        private val HUNG = UUID.randomUUID().toString()
        private val PARAMS = UUID.randomUUID().toString()
        private val DEPEND = UUID.randomUUID().toString()
        private val GONE = UUID.randomUUID().toString()

        private val TEMPLATES =
            linkedMapOf(
                "dberr/templates/ok.sql" to "SELECT 1 AS x",
                "dberr/templates/echo.sql" to "SELECT '$ROW_MARKER' AS c",
                "dberr/templates/boom.sql" to "SELECT 1 / 0 AS x",
                "dberr/templates/cm.sql" to "SELECT 2 AS y",
                "dberr/templates/hang.sql" to "SELECT 1 AS x FROM pg_sleep(120)",
                "dberr/templates/big.sql" to "SELECT g AS x FROM generate_series(1, 5000) g",
                "dberr/templates/writer.sql" to "SELECT 1 AS x",
                "dberr/templates/by_country.sql" to "SELECT CAST(:country AS TEXT) AS c",
            )

        private val E2E_SECRET = E2eSession.newSecret()

        /**
         * The fail-closed 429's marker user: the walk seeds this user's minute counter in Redis
         * with a WRONGTYPE value, so the production limiter's INCR fails with the same
         * DataAccessException a Redis outage raises — the real fail-closed path, not a simulated
         * decision. Every other user's counters are untouched.
         */
        private val LIMITER_USER: UUID = UUID.randomUUID()

        private val KEY = E2eAuth.generateKey("walk key", UUID.randomUUID().toString())
        private val EXPIRED = E2eAuth.generateKey("expired key", UUID.randomUUID().toString())
        private val MCP_KEY = E2eAuth.generateKey("mcp key", UUID.randomUUID().toString())
        private val LIMITED = E2eAuth.generateKey("limiter key", LIMITER_USER.toString())

        private val source = SharedE2e.scratchDatabase("dberr_source")
        private val postgres get() = SharedE2e.postgres
        private val redis get() = SharedE2e.redis

        @JvmStatic
        @DynamicPropertySource
        fun properties(registry: DynamicPropertyRegistry) {
            registry.add("management.server.port") { "0" }
            registry.add("spring.datasource.url") { postgres.jdbcUrl }
            registry.add("spring.datasource.username") { postgres.username }
            registry.add("spring.datasource.password") { postgres.password }
            registry.add("datapipelines.redis.password") { "" }
            registry.add("datapipelines.redis.host") { redis.host }
            registry.add("datapipelines.redis.port") { SharedE2e.redisPort }
            registry.add("datapipelines.jwt.secret") { E2E_SECRET }
            registry.add("datapipelines.db.encryption-key") { E2eSession.newSecret() }
            registry.add("datapipelines.auth.base-url") { "http://localhost:8080" }
            registry.add("datapipelines.auth.local.enabled") { "true" }
            // No scheduled work against the shared metadata database while the walk runs
            registry.add("datapipelines.scheduler.enabled") { "false" }
            // The request cap at its legal minimum, so the 413 row is one body away
            registry.add("datapipelines.web.max-request-bytes") { "$REQUEST_CAP" }
            // The runtime, configured small so the byte cap and the deadlines are reachable in seconds
            registry.add("datapipelines.dashboards.results.max-bytes-per-source") { "4096" }
            registry.add("datapipelines.dashboards.results.max-bytes-per-refresh") { "16384" }
            registry.add("datapipelines.sse.heartbeat-interval-seconds") { "1" }
        }

        // Sessions: a workspace admin (authors the fixture) and a viewer (walks the routes)
        private val ADMIN get() = E2eSession.jwt(E2E_SECRET, ADMIN_ID, "admin@dberr.test", WORKSPACE)
        private val VIEWER get() = E2eSession.jwt(E2E_SECRET, VIEWER_ID, "viewer@dberr.test", WORKSPACE)
    }
}

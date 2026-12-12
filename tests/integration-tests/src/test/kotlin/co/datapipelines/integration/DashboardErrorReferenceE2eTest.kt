package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.integration.E2eSession.asSession
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.fail
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldNotBeNull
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
import java.security.SecureRandom
import java.sql.DriverManager
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import co.datapipelines.integration.DashboardErrorReferenceStreamTable as StreamTable

/** The per-minute budget this suite configures — one constant for the annotation below and the throttled key. */
private const val PER_MINUTE = 1_000_000

/**
 * E7 of the dashboard-embedding record, forward direction: the served error reference
 * (`skill/dashboards-errors.md`, packaged from `modules/mcp-server`) is not prose — this walk
 * provokes every row of its two HTTP tables against a running instance and compares the answer
 * with the row: status, `error.code`, the `details` members (as a SET, both directions), the
 * Retry-After column, and both quoted texts with their `<placeholder>` parts substituted by the
 * values this walk supplied. Rows sharing a table, route, status and code never credit one another:
 * each answer must match exactly ONE row completely, and the message variant it matched is recorded
 * against that row. A row or variant the walk cannot stage carries `(not provoked: <why>)` in the
 * reference itself; the floor test fails on any row neither provoked nor declared, on any declared
 * one the walk DID provoke, and below four provoked rows in five, overall and per table — the counts
 * are computed and printed, never narrated. No row is proved by naming another test.
 * The failure frames inside the stream are compared against the stream table's fixed sentences;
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
        "datapipelines.rate-limit.requests-per-minute=$PER_MINUTE",
        // #1135 r3 F7: the inline walk's deterministic too_many_values witness (a MULTI of four over this cap).
        "datapipelines.parameters.max-multi-bind-values=3",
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
        val whoCell: String,
        val at: Int, // the doc line — the row's identity, so a failure names the row
    ) {
        /** The row says, in its last column, why the walk cannot stage it. */
        val declared: Boolean get() = NOT_PROVOKED in whoCell

        fun label(): String = "line $at: ${route ?: "(any)"} $status $code"
    }

    /** One quoted variant of a text cell; [declared] when the reference marks it `(not provoked: …)` right after it. */
    private data class Variant(
        val text: String,
        val declared: Boolean,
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
                rows += Row("any", null, c[0].toInt(), codeOf(c[1]), c[2], c[3] == "yes", c[4], c[5], c[6], i + 1)
            } else if (table == "route") {
                rows += Row("route", c[0], c[1].toInt(), codeOf(c[2]), c[3], c[4] == "yes", c[5], c[6], c[7], i + 1)
            }
        }
        withClue("the reference's two HTTP tables parsed") { rows.size shouldBeGreaterThanOrEqual 30 }
        return rows
    }

    private val httpRows: List<Row> get() = docRows.filter { it.table == "any" || it.table == "route" }

    /** The ONE row a cross-reference names — a reference that matches none or several is a doc defect. */
    private fun docRowOr(
        table: String,
        route: String,
        status: Int,
        code: String,
    ): Row {
        val candidates = docRows.filter { it.table == table && it.route == route && it.status == status && it.code == code }
        return candidates.singleOrNull()
            ?: fail("a cross-reference must name exactly one $route row for $code $status; it names ${candidates.map { it.at }}")
    }

    /**
     * The quoted variants of a cell — `"…"` segments, in order — each with whether the text right
     * after it (up to the next quote) opens with `(not provoked:`.
     */
    private fun variants(cell: String): List<Variant> =
        Regex("\"([^\"]+)\"([^\"]*)")
            .findAll(cell)
            .map { Variant(it.groupValues[1], it.groupValues[2].trimStart().startsWith(NOT_PROVOKED)) }
            .toList()

    /** The placeholders of [variant] this walk supplied no value for (empty when every one is supplied). */
    private fun unsupplied(
        variant: String,
        vars: Map<String, String>,
    ): List<String> =
        PLACEHOLDER
            .findAll(variant)
            .map { it.groupValues[1] }
            .filter { it !in vars }
            .toList()

    /** Replace every single-word `<placeholder>` with the value this walk supplied for it. */
    private fun substitute(
        variant: String,
        vars: Map<String, String>,
    ): String = PLACEHOLDER.replace(variant) { vars.getValue(it.groupValues[1]) }

    /**
     * A cell that refers to another row's cell — `(as config)`, `(as parameters)`, `(same as
     * above)`, `(same sentence)` — resolves to that row's own cell of the same kind. The reference
     * states these once instead of repeating a sentence; the walk resolves them exactly, and a
     * reference that names no single row fails.
     */
    private fun resolveCell(
        row: Row,
        kind: String, // "message" or "user"
    ): String {
        val cell = if (kind == "message") row.messageCell else row.userCell
        if (!cell.startsWith("(")) return cell
        if (kind == "user" && cell.startsWith("(same sentence)")) return resolveCell(row, "message")
        val target: Row =
            when {
                cell.contains("as config") -> {
                    docRowOr("route", "config", row.status, row.code)
                }

                cell.contains("as parameters") -> {
                    docRowOr("route", "parameters", row.status, row.code)
                }

                cell.contains("same as above") || cell == "(same)" -> {
                    docRows.filter { it.table == row.table }.takeWhile { it !== row }.lastOrNull()
                        ?: fail("${row.label()}: '(same as above)' with no row above")
                }

                else -> {
                    fail("${row.label()}: unresolvable cell reference '$cell' (kind=$kind)")
                }
            }
        return resolveCell(target, kind)
    }

    /**
     * The details members a row claims: a map name → (null: presence, String: exact value,
     * Set<String>: one of these alternatives), one per backticked segment of the cell; `(as
     * config)` resolves to that row's members.
     */
    private fun docMembers(row: Row): Map<String, Any?> {
        var cell = row.detailsCell
        if (cell.startsWith("(") && cell.contains("as config")) cell = docRowOr("route", "config", row.status, row.code).detailsCell
        if (cell == "—") return emptyMap()
        return Regex("`([^`]+)`")
            .findAll(cell)
            .map { it.groupValues[1] }
            .associate { token ->
                if (!token.contains(":")) {
                    token to null
                } else {
                    val name = token.substringBefore(":").trim()
                    val value = token.substringAfter(":").trim()
                    if (value.contains("|")) name to value.split("|").map { it.trim() }.toSet() else name to value
                }
            }
    }

    // ------------------------------------------------------------------ the walk's bookkeeping

    /** Every refusal body the walk collected, with the provocation that surfaced it — the D5 scan reads them all. */
    private val answerBodies = CopyOnWriteArrayList<Pair<String, String>>()

    /**
     * The refusals collected by [attemptRefresh] — the retry loop's door and the limits test's extra attempt —
     * the very entries of [answerBodies] it added; D5 asserts it scanned at least one of them.
     */
    private val retryPathBodies = CopyOnWriteArrayList<Pair<String, String>>()

    /** Every frame of every stream the walk opened, whole, with its provocation — the stream table and D5 read them. */
    private val streamFrames = CopyOnWriteArrayList<StreamTable.Observed>()

    /** Every 200 parameters answer the walk received, with its provocation — D5 reads them minus their typed value fields. */
    private val parameterAnswers = CopyOnWriteArrayList<Pair<String, JsonNode>>()

    /** Row identity (its doc line) → the indices of its message variants this walk observed on the wire. */
    private val observed = mutableMapOf<Int, MutableSet<Int>>()

    /** What one wire refusal carried — the side [mismatches] compares a row against. */
    private data class Wire(
        val message: String,
        val user: String,
        val retry: Boolean,
        val details: JsonNode,
    )

    /**
     * Why [row] does NOT describe [wire] (empty: it does), and the index of the message variant
     * that matched. Every part is compared: the message variants (exact after substitution, or the
     * text before the first open placeholder when [prefixOnly]), the user text, the Retry-After
     * column, the details member SET in both directions, and each member's documented value.
     */
    @Suppress("CyclomaticComplexMethod") // one branch per compared part — the comparison itself
    private fun mismatches(
        row: Row,
        wire: Wire,
        vars: Map<String, String>,
        prefixOnly: Boolean,
    ): Pair<Int?, List<String>> {
        val out = mutableListOf<String>()
        val messageVariants = variants(resolveCell(row, "message"))
        if (messageVariants.isEmpty()) out += "the message cell quotes nothing"
        val index =
            messageVariants.indexOfFirst { v ->
                if (prefixOnly) {
                    val prefix = v.text.substringBefore('<')
                    prefix.isNotBlank() && wire.message.startsWith(prefix)
                } else {
                    unsupplied(v.text, vars).isEmpty() && substitute(v.text, vars) == wire.message
                }
            }
        if (index < 0) {
            val open = messageVariants.flatMap { unsupplied(it.text, vars) }.distinct()
            out += "message '${wire.message}' is none of ${messageVariants.map { it.text }}" +
                if (open.isEmpty() || prefixOnly) "" else " (placeholders this walk did not supply: $open)"
        }
        val userVariants = variants(resolveCell(row, "user"))
        if (userVariants.none { unsupplied(it.text, vars).isEmpty() && substitute(it.text, vars) == wire.user }) {
            out += "user_message '${wire.user}' is none of ${userVariants.map { it.text }}"
        }
        if (row.retry !=
            wire.retry
        ) {
            out +=
                "Retry-After: the row says ${if (row.retry) "yes" else "no"}, the wire ${if (wire.retry) "sent one" else "sent none"}"
        }
        val members = docMembers(row)
        val wireKeys =
            wire.details
                .fieldNames()
                .asSequence()
                .toSet()
        if (wireKeys != members.keys) out += "details members: the row lists ${members.keys}, the wire sent $wireKeys"
        members.forEach { (name, expected) ->
            val value = wire.details.get(name)?.takeUnless { it.isNull }
            when {
                value == null -> {
                    out += "details.$name is absent or null"
                }

                expected is String && value.asText() != expected -> {
                    out += "details.$name is '${value.asText()}', the row says '$expected'"
                }

                expected is Set<*> && value.asText() !in expected -> {
                    out +=
                        "details.$name is '${value.asText()}', the row says one of $expected"
                }
            }
        }
        return (index.takeIf { it >= 0 }) to out
    }

    /**
     * THE comparison: the wire refusal against the reference. Among the rows that share its table,
     * route, status and code, exactly ONE must describe the answer completely — so rows that share
     * route/status/code can never credit one another, and the variant it matched is recorded
     * against that row alone. None → the failure names the closest row's every mismatch and its
     * doc line; several → the rows are indistinguishable, a doc defect. The call site's own
     * [message], [user] and [details] are this walk's independent expectation of the same wire.
     */
    @Suppress("LongParameterList", "CyclomaticComplexMethod") // the comparison's parts — every member of both sides in one place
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
        prefixOnly: Boolean = false, // the malformed row: the parser's own text follows the prefix
    ): JsonNode {
        answerBodies += where to response.asString() // a leak names the provocation that surfaced it
        withClue("$where: status") { response.statusCode shouldBe status }
        val error = mapper.readTree(response.asString())["error"] ?: fail("$where: no error envelope")
        withClue("$where: error.code") { error["code"].asText() shouldBe code }
        val wire =
            Wire(
                error["message"].asText(),
                error["user_message"].asText(),
                response.header("Retry-After") != null,
                error["details"]?.takeUnless { it.isNull } ?: mapper.createObjectNode(),
            )
        withClue("$where: message (this walk's own expectation)") {
            if (prefixOnly) wire.message shouldStartWith message else wire.message shouldBe message
        }
        withClue("$where: user_message (this walk's own expectation)") { wire.user shouldBe user }

        val candidates = docRows.filter { it.table == table && it.route == route && it.status == status && it.code == code }
        if (candidates.isEmpty()) fail("$where: the reference has no row for code=$code status=$status route=${route ?: "(any)"}")
        val verdicts = candidates.map { row -> row to mismatches(row, wire, vars, prefixOnly) }
        val matching = verdicts.filter { it.second.second.isEmpty() }
        if (matching.isEmpty()) {
            val (closest, verdict) = verdicts.minBy { it.second.second.size }
            fail("$where: no row describes the wire answer; the closest, ${closest.label()}, differs: ${verdict.second.joinToString("; ")}")
        }
        if (matching.size > 1) fail("$where: indistinguishable rows all describe one answer: ${matching.map { it.first.label() }}")
        val (row, verdict) = matching.single()
        observed.getOrPut(row.at) { mutableSetOf() } += requireNotNull(verdict.first) { "a matching row matched a variant" }

        if (wire.retry) {
            withClue("$where: Retry-After parses as whole seconds > 0") {
                response.header("Retry-After").toLong() shouldBeGreaterThan 0L
            }
        }
        details.forEach { (name, expected) ->
            withClue("$where: details.$name (this walk's own expectation)") {
                when (expected) {
                    is Int -> wire.details.path(name).asInt() shouldBe expected
                    is List<*> -> wire.details.path(name).map { it.asText() } shouldBe expected
                    else -> wire.details.path(name).asText() shouldBe expected.toString()
                }
            }
        }
        return wire.details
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
        endUser: List<String> = emptyList(),
    ): Response =
        given()
            .port(port)
            .let { if (session != null) it.asSession(session) else it }
            .let { if (key != null) it.header("DP-API-Key", key) else it }
            .let { endUser.fold(it) { request, value -> request.header("DP-End-User-Id", value) } }
            .contentType(ContentType.JSON)
            .body(body)
            .`when`()
            .post(path)

    private fun uuid(): String = UUID.randomUUID().toString()

    private fun config(dashboard: String): String = "/api/v1/dashboards/$dashboard/runtime/config"

    /**
     * A config 404 as a parsed tree: the caller's [id] is replaced only at its documented positions —
     * `error.details.id`, and the `<id>` part of `error.message` as the row's own pattern places it;
     * `correlation_id` is handled by name (a non-blank JSON string, then left out — a JSON null, a number or an
     * absent member fails, naming [where] and the kind of value). Every other field, `doc_url` and
     * `schema_version` included, stays as sent. No replacement over serialized text.
     */
    private fun answerWithoutCallerId(
        where: String,
        response: Response,
        id: String,
    ): Pair<Int, JsonNode> {
        val tree = mapper.readTree(response.asString()) as? ObjectNode ?: fail("not a JSON object: ${response.asString().take(EXCERPT)}")
        val correlation = tree.get("correlation_id")
        val wrong =
            when {
                correlation == null -> "an absent member"
                !correlation.isTextual -> "a JSON ${correlation.nodeType.name.lowercase()} ($correlation)"
                correlation.asText().isBlank() -> "a blank string"
                else -> null
            }
        withClue("$where: correlation_id must be a non-blank JSON string before it is left out; it was $wrong") { wrong shouldBe null }
        tree.remove("correlation_id")
        val error = tree.get("error") as? ObjectNode ?: fail("no error object: $tree")
        (error.get("details") as? ObjectNode)?.takeIf { it.path("id").asText() == id }?.put("id", "<id>")
        val pattern =
            httpRows
                .filter { it.route == "config" && it.status == 404 && it.code == "dashboard.not_found" }
                .flatMap { variants(it.messageCell) }
                .single { "<id>" in it.text && "<version>" !in it.text }
                .text
        if (error.path("message").asText() == substitute(pattern, mapOf("id" to id))) error.put("message", pattern)
        return response.statusCode to tree
    }

    /**
     * A session token signed by hand with this suite's secret — for the shapes the shared helper
     * never makes: another HMAC algorithm, no expiry, an expiry in the past.
     */
    private fun handMinted(
        subject: String,
        alg: String = "HS256",
        expiresAt: Long? = Instant.now().epochSecond + HOUR,
    ): String {
        val jca = mapOf("HS256" to "HmacSHA256", "HS512" to "HmacSHA512").getValue(alg)
        val header = b64("""{"alg":"$alg","typ":"JWT"}""".toByteArray())
        val expiry = expiresAt?.let { ""","exp":$it""" }.orEmpty()
        val payload =
            b64(
                (
                    """{"sub":"$subject","email":"viewer@dberr.test","name":"E2E User","iss":"datapipelines",""" +
                        """"iat":${Instant.now().epochSecond - 2 * HOUR}$expiry,"active_workspace":"$WORKSPACE"}"""
                ).toByteArray(),
            )
        val signature =
            Mac.getInstance(jca).run {
                init(SecretKeySpec(Base64.getDecoder().decode(E2E_SECRET), jca))
                b64(doFinal("$header.$payload".toByteArray()))
            }
        return "$header.$payload.$signature"
    }

    private fun b64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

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

    /**
     * Opens a refresh stream. A finished refresh's stream still counts against the per-person cap until
     * the registry's next heartbeat tick drops it (RefreshStreamRegistry keeps it for the tick to
     * decide), and this suite's cap is two — so a stream-cap 429 is waited out for a few ticks. The
     * cap is judged before the refresh id is taken, so the same body is sent again. Every refused
     * attempt's whole body reaches D5 through [attemptRefresh], under [where] and the attempt.
     */
    private fun openRefresh(
        where: String,
        dashboard: String,
        session: String,
        body: String,
    ): LiveRefresh {
        repeat(STREAM_TICK_ATTEMPTS) { i ->
            when (val attempt = attemptRefresh(where, i + 1, dashboard, session, body)) {
                is Attempt.Admitted -> return attempt.live
                is Attempt.Refused -> check(attempt.streamCap) { "status ${attempt.status}: ${attempt.body.take(CLUE_CHARS)}" }
            }
            Thread.sleep(STREAM_TICK_PAUSE_MILLIS)
        }
        val refreshId = mapper.readTree(body)["refresh_id"].asText()
        error("the stream cap never admitted refresh $refreshId after $STREAM_TICK_ATTEMPTS heartbeat ticks")
    }

    /** What one refresh attempt met: an open stream, or a refusal read to its end. */
    private sealed interface Attempt {
        class Admitted(
            val live: DashboardErrorReferenceE2eTest.LiveRefresh,
        ) : Attempt

        class Refused(
            val status: Int,
            val body: String,
        ) : Attempt {
            val streamCap: Boolean get() = status == 429 && "concurrent_streams" in body

            override fun toString(): String = "refused $status: ${body.take(CLUE_CHARS)}"
        }
    }

    /**
     * One refresh attempt — the single door of the retry loop and of the limits test's extra attempt. A refusal
     * is read WHOLE and goes to [answerBodies] (and [retryPathBodies]) labelled with [where] and [attempt]
     * before the caller pauses, so the D5 scan reads every retried refusal like any other.
     */
    private fun attemptRefresh(
        where: String,
        attempt: Int,
        dashboard: String,
        session: String,
        body: String,
    ): Attempt {
        val response = http.send(refreshRequest(dashboard, session, body), HttpResponse.BodyHandlers.ofInputStream())
        val refreshId = mapper.readTree(body)["refresh_id"].asText()
        if (response.statusCode() == 200) return Attempt.Admitted(LiveRefresh(refreshId, response))
        val refused = Attempt.Refused(response.statusCode(), response.body().use { it.readAllBytes().decodeToString() })
        val kind = if (refused.streamCap) "stream-cap refusal" else "refusal ${refused.status}"
        val entry = "$where: $kind, attempt $attempt" to refused.body
        answerBodies += entry
        retryPathBodies += entry
        return refused
    }

    /** Runs one refresh to its end; every frame is kept, under [where], for the stream table and the D5 scan. */
    private fun refresh(
        where: String,
        dashboard: String,
        session: String,
        body: String,
        budgetSeconds: Long = STREAM_WAIT_SECONDS,
    ): List<Frame> {
        val live = openRefresh(where, dashboard, session, body)
        live.done(budgetSeconds)
        return live.frames().also {
            collectFrames(where, it)
            withClue("$where: the stream must end with refresh_completed: ${it.map { f -> f.event }}") {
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

    /** Every frame of a stream, whole — every event, not only the failure frames. */
    private fun collectFrames(
        where: String,
        frames: List<Frame>,
    ) {
        frames.forEach { streamFrames += StreamTable.Observed(where, it.event, it.data) }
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
        // 403 — a key of each kind off its surface: the dashboard key off the runtime routes, and
        // the three other kinds ON them. One row per kind, each told apart by its details.reason.
        val kindUser = "This kind of API key can't be used here."
        listOf(
            Triple("dashboard key off the runtime routes", get("/api/v1/pipelines", key = KEY.plaintext), "dashboard_key_off_surface"),
            Triple("mcp key on the runtime routes", get(config(ERROR), key = MCP_KEY.plaintext), "mcp_key_off_surface"),
            Triple("endpoint key on the runtime routes", get(config(ERROR), key = ENDPOINT_KEY.plaintext), "endpoint_key_off_surface"),
            Triple("server key on the runtime routes", get(config(ERROR), key = SERVER_KEY.plaintext), "server_key_off_surface"),
        ).forEach { (where, response, reason) ->
            refuse(
                "403 $where",
                response,
                "any",
                null,
                403,
                "endpoint.key_kind_refused",
                OFF_SURFACE_MESSAGES.getValue(reason),
                kindUser,
                details = mapOf("reason" to reason),
            )
        }
        // 401 / 404 — the liveness predicate: the key is valid, its identity or its workspace is not
        refuse(
            "401 the key's identity is deactivated",
            get(config(ERROR), key = DEACTIVATED.plaintext),
            "any",
            null,
            401,
            "auth.principal_deactivated",
            "Account deactivated",
            "This account has been deactivated. Contact an administrator.",
        )
        refuse(
            "404 the key's workspace is deactivated",
            get(config(ERROR), key = INACTIVE.plaintext),
            "any",
            null,
            404,
            "auth.key_workspace_inactive",
            "The workspace '$INACTIVE_WORKSPACE' this key is pinned to is deactivated",
            "This API key's workspace has been deactivated. Contact an administrator.",
            vars = mapOf("name" to INACTIVE_WORKSPACE),
            details = mapOf("workspace" to INACTIVE_WORKSPACE),
        )
        // 503 — the native Argon2 check cannot answer: the stored hash is not an Argon2 encoding,
        // so the verifier returns a decoding fault, neither OK nor MISMATCH
        refuse(
            "503 secret verification unavailable",
            get(config(ERROR), key = BROKEN.plaintext),
            "any",
            null,
            503,
            "auth.secret_verification.unavailable",
            "Secret verification is temporarily unavailable",
            "Sign-in is temporarily unavailable on our side. Try again in a moment; if it keeps happening, contact an administrator.",
        )
        // 400 — a key request that names a workspace
        refuse(
            "400 DP-Workspace on a key request",
            given()
                .port(port)
                .header("DP-API-Key", KEY.plaintext)
                .header("DP-Workspace", WORKSPACE)
                .get(config(ERROR)),
            "any",
            null,
            400,
            "workspace.header_forbidden",
            "DP-Workspace is not accepted on API-key requests; the key's workspace is pinned at issuance",
            "API keys are pinned to one workspace. Remove the DP-Workspace header and try again.",
        )
        // 429 — the per-user budget spent: the throttled key's identity's minute counter is seeded
        // past the configured limit (current minute AND the next, so a boundary-straddling request
        // still meets a spent window); the limiter's own INCR then refuses as it would in production
        val minuteNow = Instant.now().epochSecond / 60
        listOf(minuteNow, minuteNow + 1).forEach { bucket ->
            val seeded =
                redis.execInContainer("redis-cli", "SET", "dp:rl:${THROTTLED.ownerId}:m:$bucket", "$SPENT_BUDGET", "EX", "180")
            withClue("seeding the spent minute counter $bucket") { seeded.stdout.trim() shouldBe "OK" }
        }
        refuse(
            "429 per-user rate limit",
            get(config(ERROR), key = THROTTLED.plaintext),
            "any",
            null,
            429,
            "rate_limit.exceeded",
            "Per-user rate limit of $PER_MINUTE requests per m exceeded.",
            "You're sending requests faster than we allow. Wait a moment and try again.",
            vars = mapOf("limit" to "$PER_MINUTE", "window" to "m"),
            details = mapOf("limit" to PER_MINUTE, "window" to "m"),
        )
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
        // 404 — a path none of the routes serves (the caller's own method and path are echoed)
        val nowhere = "/api/v1/dashboards/$ERROR/runtime/nowhere"
        refuse(
            "404 unknown path",
            get(nowhere, session = VIEWER),
            "any",
            null,
            404,
            "pipeline.execution.not_found",
            "No endpoint serves GET $nowhere.",
            "We couldn't find that address.",
            vars = mapOf("METHOD" to "GET", "uri" to nowhere),
            details = mapOf("reason" to "endpoint_not_found"),
        )
    }

    @Test
    @Order(3)
    @Suppress("LongMethod") // one table per test — its rows are the witness and are asserted together
    fun `the any-route table - browser mode, a session's own refusals`() {
        val invalid = "Your session is no longer valid. Please sign in again."
        listOf(
            "a cookie that is no token" to ("not-a-session-token" to "Session JWT malformed or signature invalid"),
            "a signed token with no expiry" to (handMinted(VIEWER_ID, expiresAt = null) to "Session token has no expiry"),
            "a token signed with another HMAC algorithm" to (handMinted(VIEWER_ID, alg = "HS512") to "Unexpected JWT algorithm: HS512"),
            "a token naming a key's identity" to
                (
                    E2eSession.jwt(
                        E2E_SECRET,
                        requireNotNull(KEY.ownerId),
                        "key@keys.invalid",
                        WORKSPACE,
                    ) to "Session subject is not a person"
                ),
        ).forEach { (where, case) ->
            refuse(
                "401 session: $where",
                given().port(port).cookie(E2eSession.COOKIE, case.first).get(config(ERROR)),
                "any",
                null,
                401,
                "auth.session.invalid",
                case.second,
                invalid,
                vars = mapOf("alg" to "HS512"),
            )
        }
        refuse(
            "401 session expired",
            given()
                .port(
                    port,
                ).cookie(E2eSession.COOKIE, handMinted(VIEWER_ID, expiresAt = Instant.now().epochSecond - HOUR))
                .get(config(ERROR)),
            "any",
            null,
            401,
            "auth.session.expired",
            "Session JWT past its expiry",
            "Your session has expired. Please sign in again.",
        )
        // #1237 — a session without authenticator assurance. The epoch-2 token is minted AFTER the
        // viewer's epoch-1 factor exists (reading VIEWER seeds it) and with seeding off, so it writes
        // no factor row of its own: the person's active factor is at epoch 1, the token claims 2.
        check(VIEWER.isNotEmpty()) { "minting the viewer's session seeds its epoch-1 factor" }
        listOf(
            "no assurance claims" to
                (
                    E2eSession.jwt(E2E_SECRET, VIEWER_ID, "viewer@dberr.test", WORKSPACE, includeMfaClaims = false) to
                        "Session lacks valid MFA assurance claims"
                ),
            "another epoch than the person's factor" to
                (
                    E2eSession.jwt(E2E_SECRET, VIEWER_ID, "viewer@dberr.test", WORKSPACE, mfaEpoch = 2, seedAuthenticator = false) to
                        "Session MFA assurance is no longer valid"
                ),
        ).forEach { (where, case) ->
            refuse(
                "401 mfa required: $where",
                get(config(ERROR), session = case.first),
                "any",
                null,
                401,
                "auth.mfa_required",
                case.second,
                "Authenticator verification is required. Please sign in again.",
            )
        }
        refuse(
            "401 a session whose person no longer exists",
            get(config(ERROR), session = E2eSession.jwt(E2E_SECRET, uuid(), "gone@dberr.test", WORKSPACE)),
            "any",
            null,
            401,
            "auth.principal_deactivated",
            "Account deactivated",
            "This account has been deactivated. Contact an administrator.",
        )
        // 403 — a session POST without the double-submit token, and with the wrong one
        listOf("missing" to null, "mismatch" to "not-the-page-token").forEach { (reason, header) ->
            refuse(
                "403 csrf $reason",
                given()
                    .port(port)
                    .cookie(E2eSession.COOKIE, VIEWER)
                    .cookie(E2eSession.CSRF_COOKIE, E2eSession.CSRF_TOKEN)
                    .let { if (header != null) it.header(E2eSession.CSRF_HEADER, header) else it }
                    .contentType(ContentType.JSON)
                    .body(parametersBody())
                    .post("/api/v1/dashboards/$ERROR/runtime/parameters"),
                "any",
                null,
                403,
                "auth.csrf.invalid",
                "CSRF token missing or mismatched",
                "Your page is out of date. Reload it and try again.",
                details = mapOf("reason" to reason),
            )
        }
        refuse(
            "403 password change required",
            get(config(ERROR), session = PASSWORD_PENDING),
            "any",
            null,
            403,
            "auth.password.change_required",
            "Password change is required before any other operation",
            "You must set a new password before continuing.",
        )
        refuse(
            "404 a person with no active workspace",
            get(config(ERROR), session = LONER),
            "any",
            null,
            404,
            "workspace.not_found",
            "No active workspace resolved for this principal",
            "We couldn't find that workspace.",
        )
        refuse(
            "404 a DP-Workspace switch to a workspace the person may not use",
            given()
                .port(port)
                .asSession(VIEWER)
                .header("DP-Workspace", INACTIVE_WORKSPACE)
                .get(config(ERROR)),
            "any",
            null,
            404,
            "workspace.not_found",
            "Workspace '$INACTIVE_WORKSPACE' not found.",
            "We couldn't find that workspace.",
            vars = mapOf("workspace" to INACTIVE_WORKSPACE),
            details = mapOf("workspace" to INACTIVE_WORKSPACE),
        )
    }

    @Test
    @Order(4)
    @Suppress("LongMethod") // one table per test — its rows are the witness and are asserted together
    fun `the config rows - not_found, the version 404, the dependency reasons, the kind refusal`() {
        val unknown = uuid()
        val absent = get(config(unknown), key = KEY.plaintext)
        val outside = get(config(OUTSIDE), key = KEY.plaintext)
        // Existence never leaks: compared as parsed trees, the caller's id replaced only at its documented positions
        // and the per-request correlation id handled by name, the two answers are equal field for field — checked
        // first, so a difference anywhere is named here before any row comparison
        val (outsideStatus, outsideTree) = answerWithoutCallerId("config 404 a board outside the key's folder", outside, OUTSIDE)
        val (absentStatus, absentTree) = answerWithoutCallerId("config 404 unknown board", absent, unknown)
        withClue("a board outside the key's folder answers exactly as an id that does not exist") {
            outsideStatus shouldBe absentStatus
            StreamTable.differences(outsideTree, absentTree) shouldBe emptyList()
        }
        listOf(Triple("config 404 unknown board", absent, unknown), Triple("config 404 a board outside the key's folder", outside, OUTSIDE))
            .forEach { (where, response, id) ->
                refuse(
                    where,
                    response,
                    "route",
                    "config",
                    404,
                    "dashboard.not_found",
                    "Dashboard '$id' not found.",
                    "We couldn't find that dashboard.",
                    vars = mapOf("id" to id),
                    details = mapOf("id" to id),
                )
            }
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
    @Order(5)
    @Suppress("LongMethod") // one table per test — its rows are the witness and are asserted together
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
        refuse(
            "parameters dependency not_released (a draft visualization)",
            post("/api/v1/dashboards/$DEPEND/runtime/parameters", parametersBody(), session = VIEWER),
            "route",
            "parameters",
            409,
            "dashboard.runtime.dependency_missing",
            "A visualization this dashboard pins is not released — release it first, then try this board again.",
            "This dashboard changed while it was open. Reload it and try again.",
            vars = mapOf("kind" to "visualization"),
            details = mapOf("dependency" to "visualization", "name" to "v1", "reason" to "not_released"),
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
        // 400 — a selection key that names no parameter of the set refuses the whole evaluation;
        // the key is echoed in details.unknown, the VALUE (the marker) never is
        val stray = """{"country":{"value":"USA"},"nope":{"value":"$SELECTION_MARKER"}}"""
        refuse(
            "parameters unknown selection key",
            post(
                "/api/v1/dashboards/$PARAMS/runtime/parameters",
                parametersBody(configurationId(PARAMS, VIEWER), selections = stray),
                session = VIEWER,
            ),
            "route",
            "parameters",
            400,
            "parameter.evaluate.unknown_parameter",
            "selections names 1 key(s) that are no parameter of this set — send exactly the set's parameters.",
            "These parameter values couldn't be evaluated. The details say why.",
            vars = mapOf("n" to "1"),
            details = mapOf("unknown" to listOf("nope"), "count" to 1),
        )
        // #1135 r4 F7 — the reserved key, sent with another unknown key: the reserved message, and details naming it alone
        refuse(
            "parameters reserved selection key",
            post(
                "/api/v1/dashboards/$PARAMS/runtime/parameters",
                parametersBody(configurationId(PARAMS, VIEWER), selections = RESERVED_SELECTIONS),
                session = VIEWER,
            ),
            "route",
            "parameters",
            400,
            "parameter.evaluate.unknown_parameter",
            RESERVED_MESSAGE,
            "These parameter values couldn't be evaluated. The details say why.",
            details = mapOf("unknown" to listOf("end_user_id"), "count" to 1),
        )
        // 413 — the set's selector answers more than the instance's evaluate response budget
        val oversized =
            post("/api/v1/dashboards/$BIGOPTS/runtime/parameters", parametersBody(configurationId(BIGOPTS, VIEWER)), session = VIEWER)
        val measured = measuredBytes(oversized)
        refuse(
            "parameters evaluate response too large",
            oversized,
            "route",
            "parameters",
            413,
            "parameter.evaluate.response_too_large",
            "The evaluate response would be $measured bytes; the limit is $EVALUATE_BUDGET " +
                "(datapipelines.parameters.max-evaluate-response-bytes) — lower the selectors' rows or the option caps.",
            "These parameter values couldn't be evaluated. The details say why.",
            vars = mapOf("bytes" to measured, "max_bytes" to "$EVALUATE_BUDGET"),
            details = mapOf("max_bytes" to EVALUATE_BUDGET),
        )
    }

    /** The size the evaluator measured — read off the answer, the one value the walk cannot know beforehand. */
    private fun measuredBytes(response: Response): String =
        mapper
            .readTree(response.asString())
            .path("error")
            .path("details")
            .path("bytes")
            .asText()
            .also {
                withClue("details.bytes is a size over the budget: ${response.statusCode} ${response.asString().take(CLUE_CHARS)}") {
                    it.toLongOrNull().shouldNotBeNull() shouldBeGreaterThan EVALUATE_BUDGET.toLong()
                }
            }

    @Test
    @Order(6)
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
        refresh("refresh reused (its first use)", ECHO, VIEWER, refreshBody(echoCid, echoRefreshId))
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
        refuse(
            "refresh dependency not_released (a draft visualization)",
            post("/api/v1/dashboards/$DEPEND/runtime/visualizations", refreshBody("0".repeat(64), uuid()), session = VIEWER),
            "route",
            "refresh",
            409,
            "dashboard.runtime.dependency_missing",
            "A visualization this dashboard pins is not released — release it first, then try this board again.",
            "This dashboard changed while it was open. Reload it and try again.",
            vars = mapOf("kind" to "visualization"),
            details = mapOf("dependency" to "visualization", "name" to "v1", "reason" to "not_released"),
        )
        // 400 — the same stray selection key on a refresh: its selections are evaluated first
        refuse(
            "refresh unknown selection key",
            post(
                "/api/v1/dashboards/$PARAMS/runtime/visualizations",
                refreshBody(
                    configurationId(PARAMS, VIEWER),
                    uuid(),
                    selections = """{"country":{"value":"USA"},"nope":{"value":"$SELECTION_MARKER"}}""",
                ),
                session = VIEWER,
            ),
            "route",
            "refresh",
            400,
            "parameter.evaluate.unknown_parameter",
            "selections names 1 key(s) that are no parameter of this set — send exactly the set's parameters.",
            "These parameter values couldn't be evaluated. The details say why.",
            vars = mapOf("n" to "1"),
            details = mapOf("unknown" to listOf("nope"), "count" to 1),
        )
        // #1135 r4 F7 — the reserved key on the refresh route: the same reserved refusal as the parameters route
        refuse(
            "refresh reserved selection key",
            post(
                "/api/v1/dashboards/$PARAMS/runtime/visualizations",
                refreshBody(configurationId(PARAMS, VIEWER), uuid(), selections = RESERVED_SELECTIONS),
                session = VIEWER,
            ),
            "route",
            "refresh",
            400,
            "parameter.evaluate.unknown_parameter",
            RESERVED_MESSAGE,
            "These parameter values couldn't be evaluated. The details say why.",
            details = mapOf("unknown" to listOf("end_user_id"), "count" to 1),
        )
        // 413 — a refresh of the board whose selector overruns the evaluate budget
        val oversized =
            post(
                "/api/v1/dashboards/$BIGOPTS/runtime/visualizations",
                refreshBody(configurationId(BIGOPTS, VIEWER), uuid()),
                session = VIEWER,
            )
        val measured = measuredBytes(oversized)
        refuse(
            "refresh evaluate response too large",
            oversized,
            "route",
            "refresh",
            413,
            "parameter.evaluate.response_too_large",
            "The evaluate response would be $measured bytes; the limit is $EVALUATE_BUDGET " +
                "(datapipelines.parameters.max-evaluate-response-bytes) — lower the selectors' rows or the option caps.",
            "These parameter values couldn't be evaluated. The details say why.",
            vars = mapOf("bytes" to measured, "max_bytes" to "$EVALUATE_BUDGET"),
            details = mapOf("max_bytes" to EVALUATE_BUDGET),
        )
        // 429 never_admissible — four distinct executions against a per-refresh ceiling of three
        refuse(
            "refresh never admissible",
            post("/api/v1/dashboards/$WIDE/runtime/visualizations", refreshBody(configurationId(WIDE, VIEWER), uuid()), session = VIEWER),
            "route",
            "refresh",
            429,
            "dashboard.refresh.saturated",
            "This dashboard needs 4 distinct executions per refresh, and this instance admits at most $PER_REFRESH " +
                "($PER_REFRESH_KEY). It is never admissible here until an operator raises that setting.",
            "This dashboard couldn't be refreshed right now. Try again in a moment.",
            vars = mapOf("n" to "4", "c" to "$PER_REFRESH", "key" to PER_REFRESH_KEY),
            details = mapOf("reason" to "never_admissible", "invocations" to 4, "ceiling" to PER_REFRESH, "key" to PER_REFRESH_KEY),
        )
    }

    @Test
    @Order(7)
    @Suppress("LongMethod") // one scenario: the held streams are the witness of both limits
    fun `the refresh limits - the stream cap and a full instance, both while two refreshes are held`() {
        val held =
            List(STREAM_CAP) {
                openRefresh("refresh limits, held stream ${it + 1}", HOLD, STREAMER, refreshBody(configurationId(HOLD, STREAMER), uuid()))
            }
        val abort = { live: LiveRefresh ->
            given()
                .port(port)
                .asSession(STREAMER)
                .contentType(ContentType.JSON)
                .body("""{"instance_id":"$INSTANCE"}""")
                .post("/api/v1/dashboards/$HOLD/runtime/refreshes/${live.refreshId}/abort")
        }
        try {
            // one further attempt for the streamer through the retry's own door: refused by the stream cap, its body
            // collected by the very lines a retried refusal goes through — so D5 scans that path in every run
            val extra =
                attemptRefresh(
                    "refresh limits, the stream cap met by the retry's attempt",
                    1,
                    HOLD,
                    STREAMER,
                    refreshBody(configurationId(HOLD, STREAMER), uuid()),
                )
            if (extra is Attempt.Admitted) abort(extra.live)
            withClue("a third stream for the streamer is refused by the stream cap: $extra") {
                (extra as? Attempt.Refused)?.streamCap shouldBe true
            }
            // the streamer's third stream meets the per-user stream cap before anything is looked up
            refuse(
                "refresh stream cap",
                post(
                    "/api/v1/dashboards/$ERROR/runtime/visualizations",
                    refreshBody(configurationId(ERROR, STREAMER), uuid()),
                    session = STREAMER,
                ),
                "route",
                "refresh",
                429,
                "rate_limit.exceeded",
                "Per-user limit of $STREAM_CAP concurrent execution streams reached.",
                "You're sending requests faster than we allow. Wait a moment and try again.",
                vars = mapOf("max" to "$STREAM_CAP"),
                details = mapOf("limit" to STREAM_CAP, "window" to "concurrent_streams", "scope" to "user"),
            )
            // the workspace's two refresh places are held: another person's refresh waits max-wait-seconds, then is busy
            refuse(
                "refresh busy",
                post(
                    "/api/v1/dashboards/$ERROR/runtime/visualizations",
                    refreshBody(configurationId(ERROR, VIEWER), uuid()),
                    session = VIEWER,
                ),
                "route",
                "refresh",
                429,
                "dashboard.refresh.saturated",
                "This instance has no room for another refresh right now. Try again shortly.",
                "This dashboard couldn't be refreshed right now. Try again in a moment.",
                details = mapOf("reason" to "busy", "retry_after_seconds" to 1),
            )
        } finally {
            held.forEach { abort(it) }
        }
        held.forEach { live ->
            live.done(STREAM_WAIT_SECONDS)
            withClue("an aborted held refresh still ends with refresh_completed") {
                live.frames().last().event shouldBe "refresh_completed"
            }
            collectFrames("held refresh, aborted", live.frames())
        }
    }

    @Test
    @Order(8)
    fun `the end user rows - who may send it, its form, and missing, on both routes (#1124)`() {
        val user =
            "The application showing this dashboard sent who is viewing it in a way this server refuses. " +
                "Ask that application's team to check how it sends the viewer's id."
        val missing = "This dashboard shows each person their own data. It shows data when it is opened in the application that embeds it."
        val cid = configurationId(READER, VIEWER)
        mapOf(
            "parameters" to { parametersBody(configurationId = cid) },
            "refresh" to { refreshBody(cid, uuid()) },
        ).forEach { (route, body) ->
            val path = "/api/v1/dashboards/$READER/runtime/" + if (route == "parameters") "parameters" else "visualizations"
            refuse(
                "$route end_user caller_may_not_send (a session without View as sends it)",
                post(path, body(), session = VIEWER, endUser = listOf("u-1")),
                "route",
                route,
                403,
                "dashboard.end_user.refused",
                "This caller may not send DP-End-User-Id. A bound dashboard key or a session with dashboard.view_as may name an end user.",
                user,
                details = mapOf("reason" to "caller_may_not_send"),
            )
            refuse(
                "$route end_user bad_character (the relay's key, a malformed id)",
                post(path, body(), key = KEY.plaintext, endUser = listOf("has space")),
                "route",
                route,
                400,
                "dashboard.end_user.refused",
                "The DP-End-User-Id header must be sent once, 1 to 256 visible ASCII characters (! to ~).",
                user,
                details = mapOf("reason" to "bad_character"),
            )
            refuse(
                "$route end_user missing (the relay's key sends none)",
                post(path, body(), key = KEY.plaintext),
                "route",
                route,
                400,
                "dashboard.end_user.missing",
                missing,
                missing,
            )
        }
    }

    @Test
    @Order(8)
    fun `the undecided set rows - a set whose reading is undecided is the 409 on both routes (#1135)`() {
        val cid = configurationId(UNDECIDED, VIEWER)
        mapOf(
            "parameters" to { parametersBody(configurationId = cid) },
            "refresh" to { refreshBody(cid, uuid()) },
        ).forEach { (route, body) ->
            val path = "/api/v1/dashboards/$UNDECIDED/runtime/" + if (route == "parameters") "parameters" else "visualizations"
            refuse(
                "$route end_user_required undecided (the relay's key, a stored set carrying end_user_id)",
                post(path, body(), key = KEY.plaintext, endUser = listOf("u-1")),
                "route",
                route,
                409,
                "parameter.evaluate.end_user_required",
                // #1135 r3 F5: both reasons carry D4's sentence as the message; `details.reason` tells them apart.
                "This set shows each person their own options. It is evaluated through a dashboard.",
                "This set shows each person their own options. It is evaluated through a dashboard.",
                details = mapOf("reason" to "undecided"),
            )
        }
    }

    /**
     * #1135, record §4.6 — the inline-errors table, forward: a `dashboard` key's parameters answer on INLINE, each inline
     * error compared with its row (the row naming its code, else the last row, which names every other code): exactly the
     * three members, the row's fixed sentence, a `reason` only from the row's words (or the allowlist the section names).
     * Every row is provoked here or declares `(not provoked: …)`, and a declared row the walk provoked is stale.
     */
    @Test
    @Order(8)
    fun `the inline errors table - each inline error a dashboard key reads is its row's, every row provoked or declared`() {
        val selections = """{"short":"abcdef","num":"not-a-number","many":["a","b","c","d"]}"""
        val answer =
            post(
                "/api/v1/dashboards/$INLINE/runtime/parameters",
                parametersBody(configurationId(INLINE, VIEWER), selections),
                key = KEY.plaintext,
            )
        withClue("INLINE parameters: ${answer.asString().take(EXCERPT)}") { answer.statusCode shouldBe 200 }
        answerBodies += "parameters INLINE (a dashboard key)" to answer.asString()
        val rows = inlineRows()
        val provoked = mutableSetOf<Int>()
        val errors = mapper.readTree(answer.asString()).at("/data/parameters").flatMap { it.at("/state/errors").toList() }
        withClue("the set's six parameters each fail inline: ${errors.map { it["code"].asText() }}") {
            errors.map { it["code"].asText() }.toSet().size shouldBe 6
            errors.map { it["code"].asText() } shouldContain "datasource.not_found"
        }
        errors.forEach { error ->
            val code = error["code"].asText()
            val row = rows.firstOrNull { code in it.codes } ?: rows.last()
            withClue("inline $code against line ${row.at}") {
                error.fieldNames().asSequence().toSet() shouldBe setOf("code", "message", "details")
                error["message"].asText() shouldBe row.message
                error["details"]
                    .fieldNames()
                    .asSequence()
                    .toSet()
                    .minus("reason") shouldBe emptySet()
                error["details"]["reason"]?.asText()?.let { reason -> (reason in row.reasons.ifEmpty { INLINE_REASONS }) shouldBe true }
            }
            provoked += row.at
        }
        provoked += siblingWitnessedRows(rows)
        val stale = rows.filter { it.declared && it.at in provoked }.map { it.at }
        val unaccounted = rows.filter { !it.declared && it.at !in provoked }.map { it.at }
        withClue("inline rows declared not provoked that the walk provoked: $stale") { stale shouldBe emptyList() }
        withClue("inline rows neither provoked nor declared: $unaccounted") { unaccounted shouldBe emptyList() }
        println("[dashboards-errors walk] inline: provoked ${provoked.size} / ${rows.size} rows, declared ${rows.count { it.declared }}")
    }

    /**
     * #1135 r4 F7 — the rows a sibling class observes because staging them needs an instance configured otherwise than
     * this walk's (saturation: one running selector slot, none waiting, which would refuse this walk's own concurrent
     * pickers). A row counts as observed only while its witness asserts the row's code AND its sentence, read from the
     * witness's source; the witness runs in the same suite.
     */
    private fun siblingWitnessedRows(rows: List<InlineRow>): Set<Int> =
        SIBLING_WITNESSES
            .flatMap { (code, witness) ->
                val row = rows.firstOrNull { code in it.codes } ?: return@flatMap emptyList()
                val text = java.io.File(SIBLING_SOURCES, "$witness.kt").readText()
                withClue("$witness asserts $code and its row's sentence (line ${row.at})") {
                    text shouldContain "\"$code\""
                    text shouldContain "\"${row.message}\""
                }
                listOf(row.at)
            }.toSet()

    /** One row of the inline-errors table: its codes, its `reason` words (empty: the allowlist), its sentence. */
    private data class InlineRow(
        val at: Int,
        val codes: Set<String>,
        val reasons: Set<String>,
        val message: String,
        val declared: Boolean,
    )

    private fun inlineRows(): List<InlineRow> {
        val lines = reference().lines()
        val header = lines.indexOfFirst { it.startsWith("| code | details members | message") }
        withClue("the reference has the inline-errors table") { (header >= 0) shouldBe true }
        return lines
            .drop(header + 2)
            .takeWhile { it.startsWith("|") }
            .mapIndexed { i, line ->
                val c = cells(line)
                InlineRow(
                    at = header + 3 + i,
                    codes = Regex("`([a-z_.]+)`").findAll(c[0]).map { it.groupValues[1] }.toSet(),
                    reasons =
                        if (c[1].startsWith("`reason:")) {
                            c[1]
                                .removePrefix("`reason:")
                                .trim('`', ' ')
                                .split("|")
                                .map {
                                    it.trim()
                                }.toSet()
                        } else {
                            emptySet()
                        },
                    message =
                        Regex("\"([^\"]+)\"")
                            .find(c[2])
                            ?.groupValues
                            ?.get(1)
                            .orEmpty(),
                    declared = NOT_PROVOKED in c[2],
                )
            }.also { withClue("inline rows parsed") { it.size shouldBeGreaterThanOrEqual INLINE_ROW_FLOOR } }
    }

    @Test
    @Order(8)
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
    @Order(9)
    @Suppress("LongMethod") // one table per test — its frames are the witness and are asserted together
    fun `the stream - the failure frames as the reference states them`() {
        // ECHO — the marker-bearing board: the marker travels ONLY in the data frames
        val echo = refresh("stream ECHO", ECHO, VIEWER, refreshBody(configurationId(ECHO, VIEWER), uuid()))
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
        val mixed = refresh("stream MIXED", MIXED, VIEWER, refreshBody(configurationId(MIXED, VIEWER), uuid()))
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
        val big = refresh("stream BIG", BIG, VIEWER, refreshBody(configurationId(BIG, VIEWER), uuid()))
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
        val hung = refresh("stream HUNG", HUNG, VIEWER, refreshBody(configurationId(HUNG, VIEWER), uuid()), budgetSeconds = 30)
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

        // NODATA — a source that answers no rows: the target ends no-data, the refresh COMPLETED
        val empty = refresh("stream NODATA", NODATA, VIEWER, refreshBody(configurationId(NODATA, VIEWER), uuid()))
        val emptyEnd = empty.of("refresh_completed").single().data
        withClue("NODATA's target ends no-data, and the refresh COMPLETED") {
            emptyEnd["targets"]["vn"]["outcome"].asText() shouldBe "no-data"
            emptyEnd["status"].asText() shouldBe "COMPLETED"
        }

        // PINNED — the occurrence's pinned template is refused by the evaluation: that stage, its fixed sentence
        val pinned = refresh("stream PINNED", PINNED, VIEWER, refreshBody(configurationId(PINNED, VIEWER), uuid()))
        val vt = pinned.of("visualization_status").last()
        withClue("PINNED's stage and sentence") {
            vt.data["stage"].asText() shouldBe "transform"
            vt.data["reason"]["message"].asText() shouldBe "The visualization's transform refused its input."
        }

        // LATE — the refresh's own deadline passes before the occurrence's: the refresh ends TIMED_OUT
        val late = refresh("stream LATE", LATE, VIEWER, refreshBody(configurationId(LATE, VIEWER), uuid()), budgetSeconds = 30)
        withClue("LATE ends TIMED_OUT") {
            late
                .of("refresh_completed")
                .single()
                .data["status"]
                .asText() shouldBe "TIMED_OUT"
        }
    }

    @Test
    @Order(10)
    @Suppress("LongMethod") // one board proves both halves together; the scan of everything follows it
    fun `D5 - no row, no selection value, no credential outside the typed fields that carry them`() {
        // MARKED pins a set whose options include the selection marker; the card that reads the selection (its
        // source appends the row marker) is served, the other card fails
        val cid = configurationId(MARKED, VIEWER)
        val selection = """{"country":"$SELECTION_MARKER"}"""
        val answer =
            post("/api/v1/dashboards/$MARKED/runtime/parameters", parametersBody(cid, selection, intent = "retry"), session = VIEWER)
        withClue("MARKED parameters: ${answer.asString().take(EXCERPT)}") { answer.statusCode shouldBe 200 }
        val tree = mapper.readTree(answer.asString())
        parameterAnswers += "parameters MARKED, the marker selected" to tree
        withClue("the parameters answer lists the ordinary options and the marker, and the marker as the chosen value") {
            val state = tree.at("/data/parameters/0/state")
            state["options"].map { it["value"].asText() } shouldBe listOf("USA", SELECTION_MARKER)
            state["value"].asText() shouldBe SELECTION_MARKER
            tree.at("/data/values/country").asText() shouldBe SELECTION_MARKER
        }
        val frames = refresh("stream MARKED", MARKED, VIEWER, refreshBody(cid, uuid(), selections = selection))
        withClue("the failing card fails") {
            frames
                .of("visualization_status")
                .last { it.data["name"].asText() == "vbad" }
                .data["state"]
                .asText() shouldBe "error"
        }
        withClue("the served card's bindings carry both markers") {
            val cell =
                frames
                    .of("visualization_data")
                    .single()
                    .data["bindings"]["cells.c"][0]
                    .asText()
            cell shouldBe "$SELECTION_MARKER $ROW_MARKER"
        }
        withClue("MARKED ends PARTIAL") {
            frames
                .of("refresh_completed")
                .single()
                .data["status"]
                .asText() shouldBe "PARTIAL"
        }

        // The scan: everything the walk received, whole, minus only the named typed fields
        withClue("the walk refused something") { answerBodies.size shouldBeGreaterThanOrEqual 20 }
        val retried = answerBodies.count { body -> retryPathBodies.any { it === body } }
        withClue("D5 scans at least one refusal collected on the retry's attempt path") { retried shouldBeGreaterThanOrEqual 1 }
        val byEvent = streamFrames.groupingBy { it.event }.eachCount()
        withClue("every frame type was scanned: $byEvent") { byEvent.keys shouldBe STREAM_EVENTS }
        val markers = mapOf("the selection marker" to SELECTION_MARKER, "the row marker" to ROW_MARKER)
        val credentials =
            ALL_KEYS
                .flatMapIndexed { i, key ->
                    listOf("key #$i's plaintext" to key.plaintext, "key #$i's secret half" to key.plaintext.substringAfter('.'))
                }.toMap() + ("the session secret" to E2E_SECRET)
        val leaks = mutableListOf<String>()
        answerBodies.forEach { (where, body) ->
            val node = runCatching { mapper.readTree(body) }.getOrNull() ?: mapper.nodeFactory.textNode(body)
            leaks += StreamTable.leaks(node, markers + credentials).map { "$where: $it" }
        }
        streamFrames.forEach { frame ->
            val allowed = if (frame.event == "visualization_data") DATA_FRAME_FIELDS else emptyList()
            leaks += StreamTable.leaks(StreamTable.without(frame.data, allowed), markers).map { "${frame.where}: ${frame.event} $it" }
            leaks += StreamTable.leaks(frame.data, credentials).map { "${frame.where}: ${frame.event} $it" }
        }
        parameterAnswers.forEach { (where, node) ->
            leaks += StreamTable.leaks(StreamTable.without(node, PARAMETERS_FIELDS), markers).map { "$where: $it" }
            leaks += StreamTable.leaks(node, credentials).map { "$where: $it" }
        }
        println(
            "[dashboards-errors D5] scanned ${answerBodies.size} refusal bodies ($retried collected on the retry's attempt path), " +
                "${streamFrames.size} frames $byEvent, " +
                "${parameterAnswers.size} parameters answers; markers allowed only at $DATA_FRAME_FIELDS (visualization_data) " +
                "and $PARAMETERS_FIELDS (a 200 parameters answer)",
        )
        withClue("a marker or a credential outside its named fields:\n${leaks.joinToString("\n")}") { leaks shouldBe emptyList() }
    }

    @Test
    @Order(11)
    fun `the stream table - every cell is the wire the walk observed, both ways`() {
        val rows = StreamTable.parse(reference(), ::cells)
        val report = StreamTable.compare(rows, streamFrames.toList())
        println(
            "[dashboards-errors stream table] ${rows.size} rows against ${streamFrames.size} frames; " +
                "${report.items} items: ${report.observed} observed, ${report.declared} declared, ${report.raced} raced; " +
                "terminal targets by outcome ${report.variants}; ${report.matched} error targets matched to their status frame, " +
                "${report.normalized} by the abort rule; codes observed " +
                rows.associate { row -> row.label() to StreamTable.observedCodes(row, streamFrames.toList()) },
        )
        withClue("the stream table against the wire (${report.failures.size}):\n${report.failures.joinToString("\n")}") {
            report.failures shouldBe emptyList()
        }
    }

    @Test
    @Order(12)
    fun `the floor - every row provoked here or declared not provoked, every variant observed, four of five provoked`() {
        val rows = httpRows
        val declared = rows.filter { it.declared }
        val provokedRows = rows.filter { it.at in observed }
        withClue(
            "rows declared 'not provoked' that the walk DID provoke — the declaration is stale: ${provokedRows.filter {
                it.declared
            }.map {
                it
                    .label()
            }}",
        ) {
            provokedRows.filter { it.declared } shouldBe emptyList()
        }
        val unaccounted = rows.filter { it.at !in observed && !it.declared }
        withClue("rows the walk neither provoked nor declared 'not provoked': ${unaccounted.map { it.label() }}") {
            unaccounted shouldBe emptyList()
        }
        val unobservedVariants = mutableListOf<String>()
        val staleVariants = mutableListOf<String>()
        provokedRows.forEach { row ->
            val seen = observed.getValue(row.at)
            variants(resolveCell(row, "message")).forEachIndexed { i, v ->
                if (!v.declared && i !in seen) unobservedVariants += "${row.label()}: \"${v.text}\""
                if (v.declared && i in seen) staleVariants += "${row.label()}: \"${v.text}\""
            }
        }
        withClue("message variants of provoked rows the walk never observed: $unobservedVariants") {
            unobservedVariants shouldBe emptyList()
        }
        withClue("variants declared 'not provoked' that the walk DID observe: $staleVariants") { staleVariants shouldBe emptyList() }

        val byTable = rows.groupBy { it.table }
        val summary =
            byTable.entries.joinToString("; ") { (table, members) ->
                "$table: ${members.count { it.at in observed }} provoked / ${members.size} rows, ${members.count { it.declared }} declared"
            }
        println("[dashboards-errors walk] provoked ${provokedRows.size} / ${rows.size} rows, declared ${declared.size} — $summary")
        withClue("the walk itself provokes at least four of every five rows ($summary)") {
            provokedRows.size * FLOOR_DENOMINATOR shouldBeGreaterThanOrEqual rows.size * FLOOR_NUMERATOR
        }
        byTable.forEach { (table, members) ->
            withClue("table '$table' alone: at least four of every five rows provoked ($summary)") {
                members.count { it.at in observed } * FLOOR_DENOMINATOR shouldBeGreaterThanOrEqual members.size * FLOOR_NUMERATOR
            }
        }
    }

    // ------------------------------------------------------------------ seeding

    private fun seedPeople() {
        sql("INSERT INTO workspaces (id, name, display_name) VALUES ('$WORKSPACE_ID', '$WORKSPACE', 'Error Reference')")
        // A deactivated workspace: a key pinned to it, and a session's DP-Workspace switch to it
        sql(
            "INSERT INTO workspaces (id, name, display_name, deactivated_at) VALUES " +
                "('$INACTIVE_WORKSPACE_ID', '$INACTIVE_WORKSPACE', 'Error Reference (deactivated)', NOW())",
        )
        // The loner is a person with no membership at all — the one session no workspace resolves for
        sql(
            "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) VALUES " +
                "('$LONER_ID', 'loner@dberr.test', 'loner', 'test', 'dberr-loner-sub', TRUE, FALSE)",
        )
        val members = listOf(ADMIN_ID to "admin", VIEWER_ID to "viewer", STREAMER_ID to "streamer", PASSWORD_PENDING_ID to "pending")
        members.forEach { (id, slug) ->
            sql(
                "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) VALUES " +
                    "('$id', '$slug@dberr.test', '$slug', 'test', 'dberr-$slug-sub', TRUE, ${slug == "admin"})",
            )
            sql(
                "INSERT INTO workspace_members (workspace_id, user_id, role) VALUES " +
                    "('$WORKSPACE_ID', '$id', ${if (slug == "admin") "'workspace_admin'" else "'viewer'"})",
            )
        }
        sql("UPDATE users SET must_change_password = TRUE WHERE id = '$PASSWORD_PENDING_ID'")
    }

    private fun registerDatasource() {
        register("dberr-src", "Error reference source")
        // #1135 r4 F7: a second registration of the same database, granted now and withdrawn after INLINE saves.
        register(GONE_DATASOURCE, "Withdrawn source")
    }

    private fun register(
        name: String,
        displayName: String,
    ) {
        val created =
            given()
                .port(port)
                .asSession(ADMIN)
                .contentType(ContentType.JSON)
                .body(
                    """{"name":"$name","display_name":"$displayName","dialect":"POSTGRES","jdbc_url":"${source.jdbcUrl}",""" +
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
        // the selector's template and the pinned one are read by an evaluation, which runs RELEASED templates only
        listOf(TEMPLATE_MANY_OPTIONS, TEMPLATE_OK, TEMPLATE_INLINE_PROBE).forEach { name ->
            sql(
                "UPDATE template_versions SET status = 'RELEASED', released_at = NOW(), released_by = '$ADMIN_ID' " +
                    "WHERE version = 1 AND template_id = (SELECT id FROM templates WHERE workspace_id = '$WORKSPACE_ID' " +
                    "AND name = '$name')",
            )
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
        createPipeline(PIPELINE_OK, TEMPLATE_OK)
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
        createPipeline(PIPELINE_EMPTY, "dberr/templates/empty.sql")
        // #1124: a release that declares the end user's id — the board over it reads the end user
        createPipeline(PIPELINE_READER, TEMPLATE_READER, parameters = mapOf("end_user_id" to mapOf("type" to "STRING", "required" to true)))
        createPipeline(
            PIPELINE_MARKED,
            "dberr/templates/marked.sql",
            parameters = mapOf("country" to mapOf("type" to "STRING", "required" to true)),
        )
    }

    private fun releasePipelines() {
        listOf(
            PIPELINE_OK,
            PIPELINE_ECHO,
            PIPELINE_BOOM,
            PIPELINE_CM,
            PIPELINE_HANG,
            PIPELINE_BIG,
            PIPELINE_WRITER,
            PIPELINE_BY_COUNTRY,
            PIPELINE_EMPTY,
            PIPELINE_MARKED,
            PIPELINE_READER,
        ).forEach { name ->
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
            // a released SQL template pinned by the visualization: the evaluation refuses it (no script contract)
            VIZ_T to vizBody("x", "INTEGER", pin = TEMPLATE_OK),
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
        pin: String? = null,
    ): String =
        """{"display_name":"$column","renderer":{"kind":"table","version":"1"},"inputs":{"main":{"columns":[{"name":"$column",""" +
            """"type":"$type","nullable":false}]}},"config":{},"bindings":{"cells.$column":"$column"}""" +
            (pin?.let { ""","transform":{"template":{"name":"$it","version":1},"inputs":{"rows":"main"}}""" } ?: "") + "}"

    private fun seedBoards() {
        createParameterSet(PARAMETER_SET, "Country", countryParameter())
        createParameterSet(PARAMETER_SET_MANY, "Many options", manyOptionsParameter())
        createParameterSet(PARAMETER_SET_MARKED, "Marked", markedParameter())
        seedInlineAndUndecidedSets()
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
            set = PARAMETER_SET,
        )
        board(DEPEND, listOf(src("s1", PIPELINE_OK)), listOf(occ("v1", VIZ_DRAFT, "s1")))
        // A servable board under another root: no binding of any walk key covers it
        board(OUTSIDE, listOf(src("s1", PIPELINE_OK)), listOf(occ("v1", VIZ_X, "s1")), name = "dberx/boards/outside")
        board(GONE, listOf(src("s1", PIPELINE_OK)), listOf(occ("v1", VIZ_GONE, "s1")))
        // HOLD keeps its refresh running (the source sleeps) until the walk aborts it
        board(HOLD, listOf(src("s1", PIPELINE_HANG)), listOf(occ("vh", VIZ_X, "s1", timeout = 20)), refreshSeconds = 25)
        // WIDE needs four distinct executions per refresh — one more than this instance admits
        board(
            WIDE,
            listOf(src("a", PIPELINE_OK), src("b", PIPELINE_ECHO), src("c", PIPELINE_CM), src("d", PIPELINE_BIG)),
            listOf(occ("va", VIZ_X, "a"), occ("vb", VIZ_C, "b"), occ("vc", VIZ_X, "c"), occ("vd", VIZ_X, "d")),
        )
        // BIGOPTS pins the set whose selector answers more than the evaluate response budget
        board(BIGOPTS, listOf(src("s1", PIPELINE_OK)), listOf(occ("v1", VIZ_X, "s1")), set = PARAMETER_SET_MANY)
        // NODATA's source answers no rows; LATE's refresh deadline (3 s) passes before its occurrence's (20 s)
        board(NODATA, listOf(src("s1", PIPELINE_EMPTY)), listOf(occ("vn", VIZ_X, "s1")))
        // READER's one source declares end_user_id: it is served only with the relay's DP-End-User-Id (#1124)
        board(READER, listOf(src("s1", PIPELINE_READER)), listOf(occ("v1", VIZ_X, "s1")))
        board(PINNED, listOf(src("s1", PIPELINE_OK)), listOf(occ("vt", VIZ_T, "s1")))
        // #1135 — INLINE pins a set whose parameters fail inline; UNDECIDED one whose stored body carries end_user_id
        board(INLINE, listOf(src("s1", PIPELINE_OK)), listOf(occ("v1", VIZ_X, "s1")), set = PARAMETER_SET_INLINE)
        board(UNDECIDED, listOf(src("s1", PIPELINE_OK)), listOf(occ("v1", VIZ_X, "s1")), set = PARAMETER_SET_UNDECIDED)
        board(LATE, listOf(src("s1", PIPELINE_HANG)), listOf(occ("vl", VIZ_X, "s1", timeout = 20)), refreshSeconds = 3)
        // MARKED pins the set whose options carry the selection marker: one card reads the selection, one fails
        board(
            MARKED,
            listOf(src("sel", PIPELINE_MARKED, """{"country":{"parameter":"country"}}"""), src("bad", PIPELINE_BOOM)),
            listOf(occ("vsel", VIZ_C, "sel"), occ("vbad", VIZ_X, "bad")),
            set = PARAMETER_SET_MARKED,
        )
    }

    private fun board(
        id: String,
        sources: List<String>,
        occurrences: List<String>,
        set: String? = null,
        refreshSeconds: Int? = null,
        name: String = "dberr/boards/$id",
    ) {
        val body =
            mapper.createObjectNode().apply {
                put("display_name", id)
                set?.let { set<JsonNode>("parameter_set", mapper.readTree("""{"name":"$it","version":1}""")) }
                set<JsonNode>("sources", mapper.readTree(sources.joinToString(",", "[", "]")))
                set<JsonNode>("visualizations", mapper.readTree(occurrences.joinToString(",", "[", "]")))
                set<JsonNode>("layout", mapper.readTree("{}"))
                refreshSeconds?.let { set<JsonNode>("timeouts", mapper.readTree("""{"refresh_seconds":$it}""")) }
            }
        seedArtifact("dashboards", "dashboard_versions", "dashboard_id", id, name, body.toString())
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

    private fun countryParameter(): Map<String, Any?> =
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
        )

    /** The country parameter whose second option's VALUE is the selection marker — a typed field that may carry it. */
    private fun markedParameter(): Map<String, Any?> =
        countryParameter() +
            (
                "source" to
                    mapOf(
                        "constants" to
                            listOf(
                                mapOf("value" to "USA", "display_value" to "United States", "is_default" to true),
                                mapOf("value" to SELECTION_MARKER, "display_value" to "Marked", "is_default" to false),
                            ),
                    )
            )

    /** A selector over the scratch source: 200 options of ~300 characters each, far over the evaluate budget. */
    private fun manyOptionsParameter(): Map<String, Any?> =
        mapOf(
            "name" to "option",
            "label" to "Option",
            "type" to "STRING",
            "kind" to "SELECT",
            "cardinality" to "SINGLE",
            "source" to mapOf("template" to mapOf("id" to TEMPLATE_MANY_OPTIONS, "version" to 1), "datasource" to "dberr-src"),
            "presentation" to mapOf("control" to "dropdown"),
        )

    /**
     * #1135 — two sets for the inline-errors table and the undecided 409. INLINE: a required input with no default, a
     * short text, a number, a multi-value picker sent four values over the cap of three (r3 F7), and a picker whose table
     * is dropped after the save (its dry run passed; every evaluation then fails in the driver), and (r4 F7) a picker
     * whose datasource's grant to the workspace is withdrawn after the save (its dry run passed; every evaluation then
     * finds no visible datasource). UNDECIDED: a plain set whose stored body is then given a parameter named
     * `end_user_id`, the shape of a version saved before the name was reserved (no API writes it now).
     */
    private fun seedInlineAndUndecidedSets() {
        sourceSql("CREATE TABLE dberr_inline_probe (v TEXT NOT NULL)")
        sourceSql("INSERT INTO dberr_inline_probe VALUES ('a')")
        createParameterSet(
            PARAMETER_SET_INLINE,
            "Inline errors",
            mapOf("name" to "need", "label" to "Need", "type" to "STRING", "kind" to "INPUT", "required" to true),
            mapOf(
                "name" to "short",
                "label" to "Short",
                "type" to "STRING",
                "kind" to "INPUT",
                "constraints" to mapOf("max_length" to 3),
            ),
            mapOf("name" to "num", "label" to "Num", "type" to "INTEGER", "kind" to "INPUT"),
            // #1135 r3 F7: four values over the walk's configured cap of three.
            mapOf(
                "name" to "many",
                "label" to "Many",
                "type" to "STRING",
                "kind" to "SELECT",
                "cardinality" to "MULTI",
                "source" to mapOf("constants" to listOf("a", "b", "c", "d").map { mapOf("value" to it, "display_value" to it) }),
            ),
            mapOf(
                "name" to "broken",
                "label" to "Broken",
                "type" to "STRING",
                "kind" to "SELECT",
                "cardinality" to "SINGLE",
                "source" to mapOf("template" to mapOf("id" to TEMPLATE_INLINE_PROBE, "version" to 1), "datasource" to "dberr-src"),
            ),
            mapOf(
                "name" to "gone",
                "label" to "Gone",
                "type" to "STRING",
                "kind" to "SELECT",
                "cardinality" to "SINGLE",
                "source" to mapOf("template" to mapOf("id" to TEMPLATE_INLINE_PROBE, "version" to 1), "datasource" to GONE_DATASOURCE),
            ),
        )
        sourceSql("DROP TABLE dberr_inline_probe")
        sql("DELETE FROM datasource_workspaces WHERE datasource_name = '$GONE_DATASOURCE'")
        createParameterSet(PARAMETER_SET_UNDECIDED, "Undecided", countryParameter())
        sql(
            "UPDATE parameter_set_versions SET body_json = jsonb_set(body_json, '{parameters}', body_json->'parameters' || " +
                "'[{\"name\":\"end_user_id\",\"label\":\"Old\",\"type\":\"STRING\",\"kind\":\"INPUT\"}]'::jsonb) " +
                "WHERE version = 1 AND parameter_set_id = (SELECT id FROM parameter_sets WHERE name = '$PARAMETER_SET_UNDECIDED' " +
                "AND workspace_id = '$WORKSPACE_ID')",
        )
    }

    private fun sourceSql(statement: String) {
        java.sql.DriverManager.getConnection(source.jdbcUrl, source.username, source.password).use { connection ->
            connection.createStatement().use { it.execute(statement) }
        }
    }

    /** Creates the set through the API (so the save-time validation runs) and releases its version 1. */
    private fun createParameterSet(
        name: String,
        displayName: String,
        vararg parameters: Map<String, Any?>,
    ) {
        val body =
            mapper.writeValueAsString(
                mapOf("name" to name, "display_name" to displayName, "description" to "", "parameters" to parameters.toList()),
            )
        val created =
            given()
                .port(port)
                .asSession(ADMIN)
                .contentType(ContentType.JSON)
                .body(body)
                .post("/api/v1/parameter-sets")
        withClue("set $name: ${created.asString().take(EXCERPT)}") { created.statusCode shouldBe 201 }
        sql(
            "UPDATE parameter_set_versions SET status = 'RELEASED', released_at = NOW(), released_by = '$ADMIN_ID' " +
                "WHERE version = 1 AND parameter_set_id = (SELECT id FROM parameter_sets " +
                "WHERE name = '$name' AND workspace_id = '$WORKSPACE_ID')",
        )
    }

    private fun seedKeys() {
        // The key identities: synthetic service users, exactly as the sibling key suite seeds them
        // (api_keys.user_id carries a foreign key — the rows must exist). DEACTIVATED's identity is not active.
        ALL_KEYS.forEach { key ->
            sql(
                "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin, kind) VALUES " +
                    "('${key.ownerId}', '${key.id.lowercase()}@keys.invalid', '${key.name}', 'key', '${key.id}', " +
                    "${key != DEACTIVATED}, FALSE, 'service')",
            )
        }
        listOf(
            KeySeed(KEY, "dashboard", "dashboard_viewer"),
            KeySeed(EXPIRED, "dashboard", "dashboard_viewer"),
            KeySeed(MCP_KEY, "mcp", "author"),
            KeySeed(LIMITED, "dashboard", "dashboard_viewer"),
            KeySeed(THROTTLED, "dashboard", "dashboard_viewer"),
            KeySeed(ENDPOINT_KEY, "endpoint", "api_caller"),
            KeySeed(SERVER_KEY, "server", "promotion_receiver"),
            KeySeed(DEACTIVATED, "dashboard", "dashboard_viewer"),
            KeySeed(INACTIVE, "dashboard", "dashboard_viewer", workspaceId = INACTIVE_WORKSPACE_ID),
            // the stored hash is no Argon2 encoding: the native verifier answers a decoding fault
            KeySeed(BROKEN, "dashboard", "dashboard_viewer", hash = "not-an-argon2-encoding"),
        ).forEach { seed ->
            sql(
                "INSERT INTO api_keys (id, user_id, created_by, name, key_hash, workspace_id, kind, role) " +
                    "VALUES ('${seed.key.id}', '${seed.key.ownerId}', '$ADMIN_ID', '${seed.key.name}', '${seed.hash ?: seed.key.hash}', " +
                    "'${seed.workspaceId}', '${seed.kind}', '${seed.role}')",
            )
        }
        sql("UPDATE api_keys SET expires_at = NOW() - INTERVAL '1 hour' WHERE id = '${EXPIRED.id}'")
    }

    private data class KeySeed(
        val key: E2eAuth.SeededKey,
        val kind: String,
        val role: String,
        val workspaceId: String = WORKSPACE_ID,
        val hash: String? = null,
    )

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

    private fun parametersBody(
        configurationId: String = "0".repeat(64),
        selections: String = "{}",
        intent: String = "bootstrap",
    ): String = """{"configuration_id":"$configurationId","instance_id":"$INSTANCE","selections":$selections,"intent":"$intent"}"""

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
        private const val STREAM_TICK_ATTEMPTS = 10
        private const val STREAM_TICK_PAUSE_MILLIS = 500L
        private const val REQUEST_CAP = 65_536
        private const val INSTANCE = "11111111-1111-4111-8111-111111111111"
        private const val V1_UUID = "00000000-0000-1000-8000-000000000000"
        private const val HOUR = 3600L
        private const val CLUE_CHARS = 600
        private const val NOT_PROVOKED = "(not provoked:"

        /** Inline codes observed by a sibling class with its own instance configuration (#1135 r4 F7): code to class. */
        private val SIBLING_WITNESSES = mapOf("parameter.evaluate.selectors_saturated" to "SelectorSaturationE2eTest")
        private const val SIBLING_SOURCES = "src/test/kotlin/co/datapipelines/integration"
        private val PLACEHOLDER = Regex("<([A-Za-z_]+)>")

        // The walk's own floor: four of every five HTTP rows provoked by the walk itself (brief D4)
        private const val FLOOR_NUMERATOR = 4
        private const val FLOOR_DENOMINATOR = 5

        // The limits this suite configures small, so each refusal is one request away
        private const val SPENT_BUDGET = 2 * PER_MINUTE
        private const val STREAM_CAP = 2
        private const val PER_REFRESH = 3
        private const val PER_REFRESH_KEY = "datapipelines.dashboards.admission.max-executions-per-refresh"
        private const val EVALUATE_BUDGET = 65_536

        /** ScopeInterceptor's per-kind off-surface sentences, by details.reason — this walk's own expectation. */
        private val OFF_SURFACE_MESSAGES =
            mapOf(
                "dashboard_key_off_surface" to
                    "A dashboard key may only call the runtime routes of the dashboards its folder bindings cover — " +
                    "a dashboard with no binding on any ancestor of its name is served to no one.",
                "mcp_key_off_surface" to
                    "An MCP key connects an MCP client to /mcp and nothing else; REST and the UI take a signed-in session.",
                "endpoint_key_off_surface" to
                    "An API key may only call the published endpoints it is bound to, and page the results of the " +
                    "executions it started, under those endpoints' paths.",
                "server_key_off_surface" to
                    "A server key may only be presented as DP-Promotion-Key on the promotion routes of a receiving deployment.",
            )

        private const val WORKSPACE = "dberr"
        private const val INACTIVE_WORKSPACE = "dberr-closed"
        private const val TEMPLATE_MANY_OPTIONS = "dberr/templates/many_options.sql"
        private const val PARAMETER_SET_MANY = "dberr/sets/many"
        private const val PARAMETER_SET_INLINE = "dberr/sets/inline"
        private const val GONE_DATASOURCE = "dberr-gone"
        private const val PARAMETER_SET_UNDECIDED = "dberr/sets/undecided"
        private const val TEMPLATE_INLINE_PROBE = "dberr/templates/inline_probe.sql"
        private const val PIPELINE_OK = "dberr/pipelines/ok"
        private const val PIPELINE_ECHO = "dberr/pipelines/echo"
        private const val PIPELINE_BOOM = "dberr/pipelines/boom"
        private const val PIPELINE_CM = "dberr/pipelines/cm"
        private const val PIPELINE_HANG = "dberr/pipelines/hang"
        private const val PIPELINE_BIG = "dberr/pipelines/big"
        private const val PIPELINE_WRITER = "dberr/pipelines/writer"
        private const val PIPELINE_BY_COUNTRY = "dberr/pipelines/by_country"
        private const val PIPELINE_EMPTY = "dberr/pipelines/empty"
        private const val TEMPLATE_OK = "dberr/templates/ok.sql"
        private const val PIPELINE_READER = "dberr/pipelines/reader"
        private const val TEMPLATE_READER = "dberr/templates/reader.sql"
        private const val VIZ_T = "dberr/charts/t"
        private const val PIPELINE_MARKED = "dberr/pipelines/marked"
        private const val PARAMETER_SET_MARKED = "dberr/sets/marked"
        private const val VIZ_X = "dberr/charts/x"
        private const val VIZ_C = "dberr/charts/c"
        private const val VIZ_DRAFT = "dberr/charts/draft"
        private const val VIZ_GONE = "dberr/charts/gone"
        private const val PARAMETER_SET = "dberr/sets/country"

        // D5 — the markers: a row cell, a selection value, and the keys' own plaintext
        private const val ROW_MARKER = "DBR-ROW-MARKER"
        private const val SELECTION_MARKER = "DBR-SELECTION-MARKER"

        /** #1135 r4 F7: the reserved key beside another unknown key; its value never echoes. */
        private const val RESERVED_SELECTIONS =
            """{"country":{"value":"USA"},"end_user_id":{"value":"$SELECTION_MARKER"},"nope":{"value":"x"}}"""
        private const val RESERVED_MESSAGE =
            "selections names 'end_user_id', which is never a selection: " +
                "only a dashboard's trusted header carries the end user's id."

        private val WORKSPACE_ID = UUID.randomUUID().toString()
        private val ADMIN_ID = UUID.randomUUID().toString()
        private val VIEWER_ID = UUID.randomUUID().toString()
        private val STREAMER_ID = UUID.randomUUID().toString()
        private val PASSWORD_PENDING_ID = UUID.randomUUID().toString()
        private val LONER_ID = UUID.randomUUID().toString()
        private val INACTIVE_WORKSPACE_ID = UUID.randomUUID().toString()

        private val ERROR = UUID.randomUUID().toString()
        private val ECHO = UUID.randomUUID().toString()
        private val MIXED = UUID.randomUUID().toString()
        private val UNSAFE = UUID.randomUUID().toString()
        private val BIG = UUID.randomUUID().toString()
        private val HUNG = UUID.randomUUID().toString()
        private val PARAMS = UUID.randomUUID().toString()
        private val DEPEND = UUID.randomUUID().toString()
        private val GONE = UUID.randomUUID().toString()
        private val OUTSIDE = UUID.randomUUID().toString()
        private val HOLD = UUID.randomUUID().toString()
        private val WIDE = UUID.randomUUID().toString()
        private val BIGOPTS = UUID.randomUUID().toString()
        private val READER = UUID.randomUUID().toString()
        private val NODATA = UUID.randomUUID().toString()
        private val PINNED = UUID.randomUUID().toString()
        private val LATE = UUID.randomUUID().toString()
        private val MARKED = UUID.randomUUID().toString()
        private val INLINE = UUID.randomUUID().toString()
        private const val INLINE_ROW_FLOOR = 6
        private val INLINE_REASONS =
            setOf(
                "no_options",
                "no_default",
                "no_row",
                "min",
                "max",
                "min_length",
                "max_length",
                "pattern",
                "precision",
                "scale",
                "columns",
                "timeout",
            )
        private val UNDECIDED = UUID.randomUUID().toString()

        /** Every frame a refresh stream sends (RefreshEvents) — the D5 scan must have seen each. */
        private val STREAM_EVENTS =
            setOf(
                "refresh_started",
                "source_started",
                "source_completed",
                "source_failed",
                "visualization_status",
                "visualization_data",
                "refresh_completed",
            )

        /** The one field of a `visualization_data` frame that may carry a row or a selection the source returned. */
        private val DATA_FRAME_FIELDS = listOf("bindings")

        /** The typed value fields of a 200 parameters answer that may carry a selection value. */
        private val PARAMETERS_FIELDS = listOf("data.values.*", "data.parameters.*.state.value", "data.parameters.*.state.options.*.value")

        private val TEMPLATES =
            linkedMapOf(
                TEMPLATE_OK to "SELECT 1 AS x",
                "dberr/templates/echo.sql" to "SELECT '$ROW_MARKER' AS c",
                "dberr/templates/boom.sql" to "SELECT 1 / 0 AS x",
                "dberr/templates/cm.sql" to "SELECT 2 AS y",
                "dberr/templates/hang.sql" to "SELECT 1 AS x FROM pg_sleep(120)",
                "dberr/templates/big.sql" to "SELECT g AS x FROM generate_series(1, 5000) g",
                "dberr/templates/writer.sql" to "SELECT 1 AS x",
                "dberr/templates/by_country.sql" to "SELECT CAST(:country AS TEXT) AS c",
                "dberr/templates/empty.sql" to "SELECT 1 AS x WHERE 1 = 0",
                TEMPLATE_READER to "SELECT 1 AS x WHERE CAST(:end_user_id AS TEXT) <> ''",
                "dberr/templates/marked.sql" to "SELECT CAST(:country AS TEXT) || ' $ROW_MARKER' AS c",
                TEMPLATE_MANY_OPTIONS to
                    "SELECT repeat('o', 300) || g AS value, repeat('d', 200) || g AS display_value, (g = 1) AS is_default " +
                    "FROM generate_series(1, 200) g ORDER BY g",
                TEMPLATE_INLINE_PROBE to "SELECT v AS value, v AS display_value, FALSE AS is_default FROM dberr_inline_probe ORDER BY 1",
            )

        /**
         * This suite's session-signing secret: 64 random bytes, not the shared helper's 32, so a
         * token HS512-signed with it verifies and reaches the pinned-algorithm refusal — with a
         * 32-byte key the HS512 token is refused as malformed first, and that variant would be
         * unreachable.
         */
        private val E2E_SECRET: String = Base64.getEncoder().encodeToString(ByteArray(SECRET_BYTES).also { SecureRandom().nextBytes(it) })
        private const val SECRET_BYTES = 64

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
        private val THROTTLED = E2eAuth.generateKey("throttled key", UUID.randomUUID().toString())
        private val ENDPOINT_KEY = E2eAuth.generateKey("endpoint key", UUID.randomUUID().toString())
        private val SERVER_KEY = E2eAuth.generateKey("server key", UUID.randomUUID().toString())
        private val DEACTIVATED = E2eAuth.generateKey("deactivated key", UUID.randomUUID().toString())
        private val INACTIVE = E2eAuth.generateKey("inactive workspace key", UUID.randomUUID().toString())
        private val BROKEN = E2eAuth.generateKey("broken hash key", UUID.randomUUID().toString())
        private val ALL_KEYS = listOf(KEY, EXPIRED, MCP_KEY, LIMITED, THROTTLED, ENDPOINT_KEY, SERVER_KEY, DEACTIVATED, INACTIVE, BROKEN)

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
            // The limits, small: two streams per person, two refreshes per workspace, a one-second
            // admission wait, three executions per refresh, the evaluate budget at its legal minimum
            registry.add("datapipelines.sse.max-streams-per-user") { "$STREAM_CAP" }
            registry.add("datapipelines.dashboards.admission.max-concurrent-refreshes-per-workspace") { "2" }
            registry.add("datapipelines.dashboards.admission.max-wait-seconds") { "1" }
            registry.add(PER_REFRESH_KEY) { "$PER_REFRESH" }
            registry.add("datapipelines.parameters.max-evaluate-response-bytes") { "$EVALUATE_BUDGET" }
        }

        // Sessions: a workspace admin (authors the fixture) and a viewer (walks the routes)
        private val ADMIN get() = E2eSession.jwt(E2E_SECRET, ADMIN_ID, "admin@dberr.test", WORKSPACE)
        private val VIEWER get() = E2eSession.jwt(E2E_SECRET, VIEWER_ID, "viewer@dberr.test", WORKSPACE)
        private val STREAMER get() = E2eSession.jwt(E2E_SECRET, STREAMER_ID, "streamer@dberr.test", WORKSPACE)
        private val PASSWORD_PENDING get() = E2eSession.jwt(E2E_SECRET, PASSWORD_PENDING_ID, "pending@dberr.test", WORKSPACE)
        private val LONER get() = E2eSession.jwt(E2E_SECRET, LONER_ID, "loner@dberr.test", null)
    }
}

package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.integration.E2eSession.asSession
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.restassured.RestAssured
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
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * **The end user's id over the real stack (#1124; design record U1–U10, A13).**
 *
 * A REAL Postgres (metadata + a scratch source holding a `grants` table: which region each end user may see), the
 * real HTTP layer, real sessions for the five member roles and real keys of every kind. Pipelines are saved through
 * REST (so the reserved shape of `end_user_id` is the save path's), released and the boards seeded by SQL (the L2 rule:
 * nothing releases before the evidence gate). Every case reads what the PIPELINE received from the database — the
 * execution's stored `parameters_json` — rather than inferring it from a status.
 *
 * - **Who may send it** (D2): a dashboard key and three member roles may name an end user on both runtime POSTs.
 * - **Missing** (D5), **two end users** (U10), **a browser's word** (record A13), **injection**, **no echo** (D7), the
 *   routes that ignore the header (U3, U8) and **the derived fact** REST and MCP report alike (D4).
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
    classes = [DatapipelinesApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        // The walk sends more requests than the §12 per-user limiter would answer; none of these refusals is a 429.
        "datapipelines.rate-limit.requests-per-second=100000",
        "datapipelines.rate-limit.requests-per-minute=1000000",
        "datapipelines.parameters.max-concurrent-selector-queries=1",
        "datapipelines.parameters.max-waiting-selector-queries=0",
        "datapipelines.parameters.selector-query-timeout-seconds=6",
    ],
)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
@ExtendWith(OutputCaptureExtension::class)
@Suppress("LargeClass") // one walk over one fixture, as the sibling E2Es are
class DashboardEndUserE2eTest {
    @LocalServerPort
    private var port: Int = 0

    private val mapper = ObjectMapper()

    @Test
    @Order(1)
    fun `fixture - grants, four pipelines saved through REST, four boards, the five roles and every key kind`() {
        seedSource()
        seedPeople()
        seedKeys()
        registerDatasource()
        TEMPLATES.forEach { (id, body) -> createTemplate(id, body) }
        PIPELINES.forEach { (name, declared) -> createPipeline(name, declared.first, declared.second) }
        PIPELINES.keys.forEach(::releasePipelineBySql)
        seedVisualization()
        BOARDS.forEach { (id, pipeline) -> seedBoard(id, pipeline) }
        seedLookup()
        bindKey()
    }

    // ------------------------------------------------------------------------- who may send it (D2)

    @Test
    @Order(2)
    fun `who may send it - every caller of both routes, with the header and without it`() {
        var compared = 0
        val wrong = mutableListOf<String>()
        callers().forEach { caller ->
            ROUTES.forEach { route ->
                val withHeader = answer(caller, route, listOf("alice"))
                val without = answer(caller, route, emptyList())
                if (withHeader !=
                    caller.withHeader
                ) {
                    wrong += "${caller.name} $route with the header: <${caller.withHeader}> but was <$withHeader>"
                }
                if (without !=
                    caller.withoutHeader
                ) {
                    wrong += "${caller.name} $route without the header: <${caller.withoutHeader}> but was <$without>"
                }
                compared += 2
            }
        }
        // Non-vacuity: nine callers × two routes × with and without.
        compared shouldBe 36
        // Every disagreement at once, so a regression names each caller it reaches.
        withClue(wrong.joinToString("\n")) { wrong shouldBe emptyList<String>() }
    }

    @Test
    @Order(3)
    fun `the overlap - a session's malformed header is the caller's 403, a key's is the value's 400 with its reason`() {
        ROUTES.forEach { route ->
            val session = send(route, MINE_BOARD, session("viewer")(), listOf("has space"))
            withClue("$route ${session.asString().take(EXCERPT)}") {
                session.statusCode shouldBe 403
                session.jsonPath().getString("error.details.reason") shouldBe "caller_may_not_send"
            }
            mapOf(
                listOf("") to "empty",
                listOf("x".repeat(257)) to "too_long",
                listOf("has space") to "bad_character",
                listOf("a", "b") to "repeated",
            ).forEach { (values, reason) ->
                val keyed = send(route, MINE_BOARD, keyed(), values)
                withClue("$route $reason: ${keyed.asString().take(EXCERPT)}") {
                    keyed.statusCode shouldBe 400
                    keyed.jsonPath().getString("error.code") shouldBe REFUSED
                    keyed.jsonPath().getString("error.details.reason") shouldBe reason
                }
            }
        }
    }

    // ------------------------------------------------------------------------- missing (D5), ignored (U3, U8)

    @Test
    @Order(4)
    fun `missing - a dashboard that reads the end user refuses both routes before anything is evaluated or started`() {
        val executions = count("SELECT COUNT(*) FROM pipeline_executions")
        val refreshes = count("SELECT COUNT(*) FROM dashboard_refreshes WHERE dashboard_id = '$MINE_BOARD'")
        // Both routes are judged before either is asserted, so a regression names every route it reaches.
        val expected = "400 $MISSING | $MISSING_SENTENCE | $MISSING_SENTENCE"
        val wrong =
            ROUTES.mapNotNull { route ->
                val refused = send(route, MINE_BOARD, keyed(), emptyList())
                val field = { path: String -> runCatching { refused.jsonPath().getString(path) }.getOrNull() }
                val seen = "${refused.statusCode} ${field("error.code")} | ${field("error.message")} | ${field("error.user_message")}"
                if (seen == expected) null else "$route: <$expected> but was <$seen> ${refused.asString().take(EXCERPT)}"
            }
        withClue(wrong.joinToString("\n")) { wrong shouldBe emptyList<String>() }
        count("SELECT COUNT(*) FROM pipeline_executions") shouldBe executions
        count("SELECT COUNT(*) FROM dashboard_refreshes WHERE dashboard_id = '$MINE_BOARD'") shouldBe refreshes
    }

    @Test
    @Order(5)
    fun `a dashboard that does not read the end user ignores a well-formed header, and a session runs it without one`() {
        val keyedRun = refresh(PLAIN_BOARD, keyed(), listOf("alice"))
        withClue(keyedRun.events.toString()) { keyedRun.events.last() shouldBe "refresh_completed" }
        parametersOf(keyedRun.refreshId).containsKey(END_USER_ID) shouldBe false
        keyedRun.whoCells() shouldBe listOf("everyone")
        val sessionRun = refresh(PLAIN_BOARD, session("viewer")(), emptyList())
        withClue(sessionRun.events.toString()) { sessionRun.events.last() shouldBe "refresh_completed" }
    }

    @Test
    @Order(6)
    fun `the configuration and abort routes ignore the header - from any caller`() {
        val config = session("viewer")().header(HEADER, "has space").get("/api/v1/dashboards/$MINE_BOARD/runtime/config")
        withClue(config.asString().take(EXCERPT)) { config.statusCode shouldBe 200 }
        val abort =
            session("viewer")()
                .header(HEADER, "has space")
                .contentType(ContentType.JSON)
                .body("""{"instance_id": "${UUID.randomUUID()}"}""")
                .post("/api/v1/dashboards/$MINE_BOARD/runtime/refreshes/${UUID.randomUUID()}/abort")
        // Not the end user's refusal: the abort answers for the refresh it names, which does not exist.
        withClue(abort.asString().take(EXCERPT)) { abort.jsonPath().getString("error.code") shouldBe "dashboard.refresh.not_found" }
    }

    // ------------------------------------------------------------------------- the pipeline receives it (D6, U10)

    @Test
    @Order(7)
    fun `two end users behind one key at the same time - two executions, each answer only its own rows`() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            val alice = pool.submit(Callable { refresh(MINE_BOARD, keyed(), listOf("alice")) })
            val bob = pool.submit(Callable { refresh(MINE_BOARD, keyed(), listOf("bob")) })
            val a = alice.get(STREAM_SECONDS, TimeUnit.SECONDS)
            val b = bob.get(STREAM_SECONDS, TimeUnit.SECONDS)
            a.whoCells() shouldBe listOf("alice", "alice")
            a.regionCells() shouldContainExactlyInAnyOrder listOf("east", "north")
            b.whoCells() shouldBe listOf("bob")
            b.regionCells() shouldBe listOf("south")
            val aliceRun = executionsOf(a.refreshId).single()
            val bobRun = executionsOf(b.refreshId).single()
            aliceRun shouldNotBe bobRun
            parametersOfExecution(aliceRun)[END_USER_ID] shouldBe "alice"
            parametersOfExecution(bobRun)[END_USER_ID] shouldBe "bob"
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    @Order(8)
    fun `a browser's word - an unknown refresh-body member never names the end user, the header does`() {
        // The reserved selection is refused on both routes before any work (PickerEndUserBoundaryE2eTest), so this
        // request stays valid: the top-level member is unknown to the parser, and the header alone names the viewer.
        val body =
            refreshBody(configurationId(MINE_BOARD))
                .replace(""""selections": {}""", """"selections": {}, "end_user_id": "bob"""")
        body shouldContain """"selections": {}, "end_user_id": "bob""""
        val run = refresh(MINE_BOARD, keyed(), listOf("alice"), body)
        withClue(run.events.toString()) { run.events.last() shouldBe "refresh_completed" }
        parametersOf(run.refreshId)[END_USER_ID] shouldBe "alice"
        run.whoCells() shouldBe listOf("alice", "alice")
    }

    @Test
    @Order(9)
    fun `injection - SQL-looking text arrives as one bound text parameter and returns no rows`() {
        val run = refresh(MINE_BOARD, keyed(), listOf(INJECTION))
        withClue(run.events.toString()) { run.events.last() shouldBe "refresh_completed" }
        run.whoCells() shouldBe emptyList<String>()
        parametersOf(run.refreshId)[END_USER_ID] shouldBe INJECTION
        sourceCount("SELECT COUNT(*) FROM grants") shouldBe 3
    }

    // ------------------------------------------------------------------------- no echo (D7)

    @Test
    @Order(10)
    fun `no echo - a refused header and a constraint failure never carry the value, a projected column still does`(
        output: CapturedOutput,
    ) {
        val start = output.length
        ROUTES.forEach { route ->
            val refused = send(route, MINE_BOARD, keyed(), listOf("bad $MARKER"))
            refused.statusCode shouldBe 400
            refused.asString() shouldNotContain MARKER
        }
        // The pattern ^[a-z0-9-]+$ refuses the upper-case marker: the source fails inside the stream.
        val failed = refresh(STRICT_BOARD, keyed(), listOf(MARKER))
        withClue(failed.raw.take(EXCERPT * 4)) { failed.raw shouldContain "parameter_constraint_violation" }
        failed.frames.forEach { frame -> withClue(frame.event) { frame.raw shouldNotContain MARKER } }
        refreshRowText(failed.refreshId) shouldNotContain MARKER
        // A legitimate projection: the author's own column carries the value, and only there.
        val echoed = refresh(ECHO_BOARD, keyed(), listOf(MARKER))
        echoed.whoCells() shouldBe listOf(MARKER)
        echoed.frames.filter { it.event != "visualization_data" }.forEach { frame ->
            withClue(frame.event) { frame.raw shouldNotContain MARKER }
        }
        refreshRowText(echoed.refreshId) shouldNotContain MARKER
        val logged = output.substring(start)
        withClue("the application's log for this exchange") {
            logged.length shouldNotBe 0
            logged shouldNotContain MARKER
        }
    }

    // ------------------------------------------------------------------------- the derived fact (D4)

    @Test
    @Order(11)
    fun `reads_end_user - REST validate and the MCP tool give the same answer for a reading and a plain dashboard`() {
        mapOf(MINE_BOARD to true, PLAIN_BOARD to false).forEach { (board, reads) ->
            val rest = session("author")().post("/api/v1/dashboards/$board/validate")
            withClue(rest.asString().take(EXCERPT)) { rest.statusCode shouldBe 200 }
            rest.jsonPath().getBoolean("data.reads_end_user") shouldBe reads
            val mcp = mcpTool("dashboards_validate", mapOf("id" to board))
            withClue(mcp.toString()) {
                mcp["reads_end_user"].isBoolean shouldBe true
                mcp["reads_end_user"].asBoolean() shouldBe reads
            }
        }
    }

    // ------------------------------------------------------------------------- import (preactivation)

    @Test
    @Order(12)
    fun `import - an envelope declaring end_user_id as INTEGER is refused with reason type, the clean one round-trips`() {
        val pipelineId = rows("SELECT id::text AS i FROM pipelines WHERE name = '$MINE' AND workspace_id = '$WORKSPACE_ID'").single()
        val exported = admin().get("/api/v1/pipelines/${pipelineId.getValue("i")}/export")
        withClue(exported.asString().take(EXCERPT)) { exported.statusCode shouldBe 200 }
        // The import takes the portable pipeline document — the export bundle's `pipeline` member (rest-api §5.8).
        val document = mapper.readTree(exported.asString())["data"]["pipeline"] as com.fasterxml.jackson.databind.node.ObjectNode
        val versionsBefore = count("SELECT COUNT(*) FROM pipeline_versions WHERE pipeline_id = '${pipelineId.getValue("i")}'")

        val bent = document.deepCopy()
        (bent["parameters"][END_USER_ID] as com.fasterxml.jackson.databind.node.ObjectNode).put("type", "INTEGER")
        val refused = admin().contentType(ContentType.JSON).body(mapper.writeValueAsString(bent)).post("/api/v1/pipelines/import")
        withClue(refused.asString().take(EXCERPT * 2)) {
            refused.statusCode shouldBe 400
            val failures =
                mapper
                    .readTree(refused.asString())
                    .path("error")
                    .path("details")
                    .path("failures")
            failures.map { it.path("code").asText() to it.path("details").path("reason").asText() } shouldBe
                listOf("pipeline.validation.end_user_parameter_shape" to "type")
        }
        count("SELECT COUNT(*) FROM pipeline_versions WHERE pipeline_id = '${pipelineId.getValue("i")}'") shouldBe versionsBefore

        val clean = admin().contentType(ContentType.JSON).body(mapper.writeValueAsString(document)).post("/api/v1/pipelines/import")
        withClue(clean.asString().take(EXCERPT)) { clean.statusCode shouldBe 200 }
    }

    // ------------------------------------------------------------------------- harness

    @Test
    @Order(13)
    fun `only privileged member configuration appends the resolved identity requirement`() {
        mapOf(MINE_BOARD to true, PLAIN_BOARD to false).forEach { (board, reads) ->
            val path = "/api/v1/dashboards/$board/runtime/config"
            val legacy = configData(keyed().get(path))
            legacy.fieldNames().asSequence().last() shouldBe "budgets"
            configData(session("viewer")().get(path)) shouldBe legacy
            val author = configData(session("author")().header(HEADER, "ignored value").get("$path?version=1"))
            author.fieldNames().asSequence().toList() shouldBe legacy.fieldNames().asSequence().toList() + "requires_end_user_id"
            author["requires_end_user_id"].isBoolean shouldBe true
            author["requires_end_user_id"].asBoolean() shouldBe reads
        }
    }

    @Test
    @Order(14)
    fun `search uses the pinned lookup and audiences and audits only the logical answer`() {
        val prior = auditDetails("dashboard.end_users.search", LOOKUP_BOARD).size
        val markedTerm = "Person"
        ROLES.forEach { role ->
            val answer = search(session(role)(), LOOKUP_BOARD, """{"version":1,"search":"$markedTerm"}""")
            if (role == "viewer" || role == "promoter") {
                answer.statusCode shouldBe 403
            } else {
                answer.statusCode shouldBe 200
                answer.header("Cache-Control") shouldBe "no-store"
                val body = mapper.readTree(answer.asString())
                body.path("truncated").asBoolean() shouldBe true
                body.path("end_users").map { it.path("value").asText() } shouldBe (1..20).map { "person-$it" }
                body.path("end_users").map { it.path("display_value").asText() }.toSet() shouldBe setOf("Person")
            }
        }
        val denied = search(keyed(), LOOKUP_BOARD, """{"search":"$markedTerm"}""")
        denied.statusCode shouldBe 403
        val jwt = E2eSession.jwt(E2E_SECRET, USERS.getValue("author"), "author@dpend.test", WORKSPACE)
        val missingToken = request().cookie(E2eSession.COOKIE, jwt)
        search(missingToken, LOOKUP_BOARD, """{"search":"$markedTerm"}""").statusCode shouldBe 403
        val audits = auditDetails("dashboard.end_users.search", LOOKUP_BOARD)
        audits.size shouldBe prior + 3
        audits.forEach {
            it.fieldNames().asSequence().toSet() shouldBe setOf("workspace_id", "dashboard_id", "dashboard_version", "result_count")
            it["dashboard_version"].intValue() shouldBe 1
            it["result_count"].intValue() shouldBe 20
            it.toString() shouldNotContain markedTerm
        }
    }

    @Test
    @Order(15)
    fun `privileged refresh records the admitted id even when a plain dashboard ignores it`() {
        val id = "unsearched-view-as-marker"
        val event = "dashboard.view_as"
        val prior = auditDetails(event, PLAIN_BOARD).size
        send(PARAMETERS, PLAIN_BOARD, session("author")(), listOf(id)).statusCode shouldBe 200
        send(PARAMETERS, PLAIN_BOARD, session("viewer")(), listOf(id)).statusCode shouldBe 403
        auditDetails(event, PLAIN_BOARD).size shouldBe prior
        val run = refresh(PLAIN_BOARD, session("author")(), listOf(id))
        run.whoCells() shouldBe listOf("everyone")
        run.events.last() shouldBe "refresh_completed"
        val added = auditDetails(event, PLAIN_BOARD).filter { it.path("end_user_id").asText() == id }
        added.single().path("dashboard_version").intValue() shouldBe 1
        auditDetails(event, PLAIN_BOARD).size shouldBe prior + 1
        auditDetails("dashboard.refresh", PLAIN_BOARD).count { it.path("refresh_id").asText() == run.refreshId } shouldBe 1
    }

    private fun configData(response: Response): JsonNode {
        response.statusCode shouldBe 200
        return mapper.readTree(response.asString())["data"]
    }

    private fun auditDetails(event: String, board: String): List<JsonNode> =
        rows(
            "SELECT details_json::text AS d FROM audit_log WHERE event = '$event' AND details_json ->> 'dashboard_id' = '$board'",
        ).map { mapper.readTree(it.getValue("d")) }

    private fun search(spec: RequestSpecification, board: String, body: String): Response =
        spec.contentType(ContentType.JSON).body(body).post("/api/v1/dashboards/$board/end-users/search")

    @Test
    @Order(16)
    fun `search refusal precedence and candidate 21 survive real HTTP and safe auditing`() {
        val author = session("author")
        assertSearchRefusal(
            search(author(), LOOKUP_BOARD, """{"version":null,"search":null}"""),
            400,
            "invalid_request",
            mapOf("field" to "version"),
        )
        assertSearchRefusal(
            search(author(), LOOKUP_BOARD, """{"search":"x"}"""),
            400,
            "invalid_request",
            mapOf("field" to "search"),
        )
        assertSearchRefusal(search(author(), MINE_BOARD, """{"search":"Person"}"""), 409, "absent")
        DriverManager.getConnection(source.jdbcUrl, source.username, source.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("UPDATE people SET id = 'person-1' WHERE ordinal = 21")
                try {
                    assertSearchRefusal(
                        search(author(), LOOKUP_BOARD, """{"search":"Person"}"""),
                        409,
                        "invalid_row",
                        mapOf("reason" to "duplicate"),
                    )
                } finally {
                    statement.execute("UPDATE people SET id = 'person-21' WHERE ordinal = 21")
                }
                statement.execute("ALTER TABLE people RENAME TO unavailable_people")
                try {
                    assertSearchRefusal(search(author(), LOOKUP_BOARD, """{"search":"Person"}"""), 502, "query_failed")
                } finally {
                    statement.execute("ALTER TABLE unavailable_people RENAME TO people")
                }
            }
        }
        val audits = auditDetails("dashboard.end_users.search", LOOKUP_BOARD)
        audits.count { it.path("result_count").intValue() == 0 } shouldBe 4
        audits.count { !it.has("dashboard_version") } shouldBe 1
    }

    @Test
    @Order(17)
    fun `a busy selector returns one second of backoff and its late timeout keeps the HTTP envelope`() {
        val worker = Executors.newSingleThreadExecutor()
        try {
            DriverManager.getConnection(source.jdbcUrl, source.username, source.password).use { blocker ->
                blocker.autoCommit = false
                blocker.createStatement().use { it.execute("LOCK TABLE people IN ACCESS EXCLUSIVE MODE") }
                val running = worker.submit<Response> { search(session("author")(), LOOKUP_BOARD, """{"search":"Person"}""") }
                awaitBlockedSearch()
                val saturated = search(session("workspace_admin")(), LOOKUP_BOARD, """{"search":"Person"}""")
                assertSearchRefusal(saturated, 429, "saturated", retryAfter = "1")
                assertSearchRefusal(running.get(STREAM_SECONDS, TimeUnit.SECONDS), 504, "timeout")
                blocker.rollback()
            }
        } finally {
            worker.shutdownNow()
        }
        search(session("author")(), LOOKUP_BOARD, """{"search":"Person"}""").statusCode shouldBe 200
    }

    @Test
    @Order(18)
    fun `an unavailable lookup refuses search while the released dashboard still runs`() {
        sql(
            "UPDATE template_versions SET status = 'DISCARDED', discarded_at = NOW(), discarded_by = '$SETUP_ID' " +
                "WHERE template_id = (SELECT id FROM templates WHERE workspace_id = '$WORKSPACE_ID' AND name = '$LOOKUP_TEMPLATE')",
        )
        assertSearchRefusal(search(session("author")(), LOOKUP_BOARD, """{"search":"Person"}"""), 409, "dependency_unavailable")
        refresh(LOOKUP_BOARD, session("author")(), listOf("bob")).regionCells() shouldBe listOf("south")
    }

    private fun awaitBlockedSearch() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            if (sourceCount(
                    "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() " +
                        "AND wait_event_type = 'Lock' AND query LIKE '%FROM people%'",
                ) == 1
            ) return
            Thread.sleep(20)
        }
        error("the lookup never waited on the fixture's lock")
    }

    private fun assertSearchRefusal(
        response: Response,
        status: Int,
        suffix: String,
        details: Map<String, String> = emptyMap(),
        retryAfter: String? = null,
    ) {
        withClue(response.asString().take(EXCERPT)) {
            response.statusCode shouldBe status
            response.header("Retry-After") shouldBe retryAfter
            val error = mapper.readTree(response.asString()).path("error")
            error.path("code").asText() shouldBe "dashboard.end_user_lookup.$suffix"
            error.path("details").properties().associate { it.key to it.value.asText() } shouldBe details
            error.path("correlation_id").asText().isNotBlank() shouldBe true
        }
    }

    /** One caller of the two routes and what it must meet, as `status code reason` with `-` for an absent part. */
    private data class Caller(
        val name: String,
        val spec: () -> RequestSpecification,
        /** …with `DP-End-User-Id: alice`… */
        val withHeader: String,
        /** …and with none, on a dashboard that reads the end user. */
        val withoutHeader: String,
    )

    private data class Run(
        val refreshId: String,
        val frames: List<Frame>,
        val raw: String,
    ) {
        val events: List<String> get() = frames.map { it.event }

        fun whoCells(): List<String> = cells("who")

        fun regionCells(): List<String> = cells("region")

        private fun cells(column: String): List<String> =
            frames
                .filter { it.event == "visualization_data" }
                .flatMap { frame ->
                    frame
                        .json()
                        .path("bindings")
                        .path("cells.$column")
                        .map { it.asText() }
                }
    }

    private data class Frame(
        val event: String,
        val raw: String,
    ) {
        fun json(): JsonNode = ObjectMapper().readTree(raw)
    }

    /**
     * Every caller of the two runtime POSTs, with the sender permission and the promoter's read lens.
     */
    private fun callers(): List<Caller> =
        listOf(Caller("dashboard key", ::keyed, "200 - -", "400 $MISSING -")) +
            ROLES.map { role ->
                // auth.md §7.6 `dashboard.execute`: a promoter is LENSED — served only dashboards whose every pin is newer
                // than the promotion target's; this server names no target, so the lens fails closed: the family's 404.
                if (role == "promoter") {
                    Caller("session $role", session(role), "404 dashboard.not_found -", "404 dashboard.not_found -")
                } else if (role == "viewer") {
                    Caller("session $role", session(role), "403 $REFUSED caller_may_not_send", "400 $MISSING -")
                } else {
                    Caller("session $role", session(role), "200 - -", "400 $MISSING -")
                }
            } +
            listOf(MCP_KEY to "mcp", ENDPOINT_KEY to "endpoint", SERVER_KEY to "server").map { (key, kind) ->
                val refused = "403 endpoint.key_kind_refused ${kind}_key_off_surface"
                Caller("$kind key", { request().header("DP-API-Key", key.plaintext) }, refused, refused)
            }

    /** The answer of one call, as `status code reason`. */
    private fun answer(
        caller: Caller,
        route: String,
        values: List<String>,
    ): String {
        val response = send(route, MINE_BOARD, caller.spec(), values)
        val json = runCatching { response.jsonPath() }.getOrNull()
        val code = json?.let { runCatching { it.getString("error.code") }.getOrNull() } ?: "-"
        val reason = json?.let { runCatching { it.getString("error.details.reason") }.getOrNull() } ?: "-"
        return "${response.statusCode} $code $reason"
    }

    /** The parameters or refresh route with [values] as the header's occurrences. */
    private fun send(
        route: String,
        board: String,
        spec: RequestSpecification,
        values: List<String>,
    ): Response {
        val cid = configurationId(board)
        val body =
            if (route == PARAMETERS) {
                """{"configuration_id": "$cid", "instance_id": "${UUID.randomUUID()}", "selections": {}, "intent": "bootstrap"}"""
            } else {
                refreshBody(cid)
            }
        return values
            .fold(spec) { request, value -> request.header(HEADER, value) }
            .contentType(ContentType.JSON)
            .accept("text/event-stream, application/json")
            .body(body)
            .post("/api/v1/dashboards/$board/runtime/$route")
    }

    /** One refresh read to its end; RestAssured returns once the server closes the stream. */
    private fun refresh(
        board: String,
        spec: RequestSpecification,
        values: List<String>,
        body: String = refreshBody(configurationId(board)),
    ): Run {
        val refreshId = mapper.readTree(body)["refresh_id"].asText()
        val response =
            values
                .fold(spec) { request, value -> request.header(HEADER, value) }
                .contentType(ContentType.JSON)
                .accept("text/event-stream")
                .body(body)
                .post("/api/v1/dashboards/$board/runtime/visualizations")
        val raw = response.asString()
        withClue(raw.take(EXCERPT)) { response.statusCode shouldBe 200 }
        return Run(refreshId, frames(raw), raw)
    }

    private fun frames(raw: String): List<Frame> =
        raw.split(Regex("\r?\n\r?\n")).mapNotNull { block ->
            val lines = block.lines()
            lines.firstOrNull { it.startsWith("event:") }?.removePrefix("event:")?.trim()?.let { event ->
                Frame(event, lines.filter { it.startsWith("data:") }.joinToString("") { it.removePrefix("data:").trim() })
            }
        }

    private fun configurationId(board: String): String {
        val config = keyed().get("/api/v1/dashboards/$board/runtime/config")
        withClue(config.asString().take(EXCERPT)) { config.statusCode shouldBe 200 }
        return config.jsonPath().getString("data.configuration_id")
    }

    /** A refresh of every occurrence, from a fresh browser instance (two end users are two browsers). */
    private fun refreshBody(cid: String): String =
        """{"refresh_id": "${UUID.randomUUID()}", "instance_id": "${UUID.randomUUID()}", "configuration_id": "$cid", """ +
            """"scope": "all", "selections": {}, "parameter_revision": 1, "targets": []}"""

    private fun mcpTool(
        name: String,
        arguments: Map<String, Any?>,
    ): JsonNode {
        val response =
            request()
                .header("DP-API-Key", MCP_KEY.plaintext)
                .contentType(ContentType.JSON)
                .accept("application/json, text/event-stream")
                .body(
                    mapper.writeValueAsString(
                        mapOf(
                            "jsonrpc" to "2.0",
                            "id" to 1,
                            "method" to "tools/call",
                            "params" to mapOf("name" to name, "arguments" to arguments),
                        ),
                    ),
                ).post("/mcp")
        withClue(response.asString().take(EXCERPT)) { response.statusCode shouldBe 200 }
        val body =
            mapper.readTree(
                response
                    .asString()
                    .substringAfter("data:")
                    .trim()
                    .ifEmpty { response.asString() },
            )
        withClue("JSON-RPC: $body") {
            body.has("error") shouldBe false
            body["result"].path("isError").asBoolean(false) shouldBe false
        }
        return mapper.readTree(body["result"]["content"][0]["text"].asText())
    }

    private fun executionsOf(refreshId: String): List<String> =
        rows("SELECT DISTINCT execution_id::text AS e FROM dashboard_refresh_executions WHERE refresh_id = '$refreshId'")
            .map { it.getValue("e") }

    /**
     * What the pipeline received: the stored resolved Context of the refresh's one execution (pipeline-contract §7.1
     * step 7 — the declared parameters beside the system keys such as `current_date`).
     */
    private fun parametersOf(refreshId: String): Map<*, *> = parametersOfExecution(executionsOf(refreshId).single())

    private fun parametersOfExecution(executionId: String): Map<*, *> =
        mapper.readValue(
            rows("SELECT parameters_json::text AS p FROM pipeline_executions WHERE execution_id = '$executionId'").single().getValue("p"),
            Map::class.java,
        )

    /** The refresh row and its links as text: none may carry the end user's id (D9 — the refresh row gains nothing). */
    private fun refreshRowText(refreshId: String): String =
        rows("SELECT row_to_json(r)::text AS t FROM dashboard_refreshes r WHERE id = '$refreshId'").single().getValue("t") +
            rows("SELECT row_to_json(l)::text AS t FROM dashboard_refresh_executions l WHERE refresh_id = '$refreshId'")
                .joinToString { it.getValue("t") }

    private fun request(): RequestSpecification = RestAssured.given().port(port)

    private fun keyed(): RequestSpecification = request().header("DP-API-Key", DASHBOARD_KEY.plaintext)

    private fun session(role: String): () -> RequestSpecification =
        { request().asSession(E2eSession.jwt(E2E_SECRET, USERS.getValue(role), "$role@dpend.test", WORKSPACE)) }

    /** The fixture's author: a platform admin who is also the workspace's admin, as the sibling suites seed one. */
    private fun admin(): RequestSpecification = request().asSession(E2eSession.jwt(E2E_SECRET, SETUP_ID, "setup@dpend.test", WORKSPACE))

    // ------------------------------------------------------------------------- seeding

    private fun seedSource() {
        DriverManager.getConnection(source.jdbcUrl, source.username, source.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("CREATE TABLE grants (owner TEXT NOT NULL, region TEXT NOT NULL)")
                statement.execute("INSERT INTO grants VALUES ('alice', 'north'), ('alice', 'east'), ('bob', 'south')")
                statement.execute("CREATE TABLE people (ordinal INTEGER NOT NULL, id TEXT NOT NULL, label TEXT NOT NULL)")
                statement.execute("INSERT INTO people SELECT n, 'person-' || n, 'Person' FROM generate_series(1, 21) n")
            }
        }
    }

    private fun seedPeople() {
        sql("INSERT INTO workspaces (id, name, display_name) VALUES ('$WORKSPACE_ID', '$WORKSPACE', 'End users')")
        sql(
            "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) VALUES " +
                "('$SETUP_ID', 'setup@dpend.test', 'setup', 'test', 'dpend-setup', TRUE, TRUE)",
        )
        sql("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES ('$WORKSPACE_ID', '$SETUP_ID', 'workspace_admin')")
        USERS.forEach { (role, id) ->
            sql(
                "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) VALUES " +
                    "('$id', '$role@dpend.test', '$role', 'test', 'dpend-$role', TRUE, ${role == SUPER_ADMIN})",
            )
            // The super admin holds no membership: the role is the platform's, not the workspace's.
            if (role != SUPER_ADMIN) {
                sql("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES ('$WORKSPACE_ID', '$id', '$role')")
            }
        }
    }

    /** The four key kinds, each with its own service identity — the role walk's seeding shape (keys v2 A13). */
    private fun seedKeys() {
        KEYS.forEach { (key, kind, role) ->
            sql(
                "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin, kind) VALUES " +
                    "('${key.ownerId}', '${key.id.lowercase()}@keys.invalid', '${key.name}', 'key', '${key.id}', TRUE, FALSE, 'service')",
            )
            sql(
                "INSERT INTO api_keys (id, user_id, created_by, name, key_hash, workspace_id, kind, role) VALUES " +
                    "('${key.id}', '${key.ownerId}', '${SETUP_ID}', '${key.name}', '${key.hash}', " +
                    "'$WORKSPACE_ID', '$kind', '$role')",
            )
        }
    }

    private fun registerDatasource() {
        val created =
            admin()
                .contentType(ContentType.JSON)
                .body(
                    """{"name":"dpend-src","display_name":"End user source","dialect":"POSTGRES","jdbc_url":"${source.jdbcUrl}",""" +
                        """"username":"${source.username}","password":"${source.password}"}""",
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
        template: String,
        parameters: Map<String, Any>,
    ) {
        val node =
            mapOf(
                "id" to "read",
                "description" to "the end user's rows",
                "type" to "DQL",
                "source" to "dpend-src",
                "template" to mapOf("id" to template, "version" to 1),
                "output" to mapOf("target" to "caller"),
                "depends_on" to emptyList<String>(),
            )
        val body =
            mapOf(
                "schema_version" to 1,
                "name" to name,
                "display_name" to name,
                "description" to "end user E2E source",
                "parameters" to parameters,
                "nodes" to listOf(node),
            )
        val response = admin().contentType(ContentType.JSON).body(mapper.writeValueAsString(body)).post("/api/v1/pipelines")
        withClue(response.asString().take(EXCERPT)) { response.statusCode shouldBe 201 }
    }

    private fun releasePipelineBySql(name: String) {
        val admin = SETUP_ID
        sql(
            "UPDATE pipeline_versions SET status = 'RELEASED', released_at = NOW(), released_by = '$admin' WHERE version = 1 " +
                "AND pipeline_id = (SELECT id FROM pipelines WHERE name = '$name' AND workspace_id = '$WORKSPACE_ID')",
        )
        sql("UPDATE pipelines SET current_version = 1 WHERE name = '$name' AND workspace_id = '$WORKSPACE_ID'")
    }

    private fun seedVisualization() {
        val body =
            """{"display_name":"Grants","renderer":{"kind":"table","version":"1"},"inputs":{"main":{"columns":[""" +
                """{"name":"who","type":"STRING","nullable":false},{"name":"region","type":"STRING","nullable":false}]}},""" +
                """"config":{},"bindings":{"cells.who":"who","cells.region":"region"}}"""
        val id = UUID.randomUUID().toString()
        val admin = SETUP_ID
        sql(
            "INSERT INTO visualizations (id, workspace_id, name, display_name, description, current_version, created_by) " +
                "VALUES ('$id', '$WORKSPACE_ID', '$VIZ', '$VIZ', '', 1, '$admin')",
        )
        sql(
            "INSERT INTO visualization_versions (visualization_id, version, body_json, status, body_hash, released_at, released_by, " +
                "created_by) VALUES ('$id', 1, '$body'::jsonb, 'RELEASED', 'seeded-$id', NOW(), '$admin', '$admin')",
        )
    }

    private fun seedLookup() {
        createTemplate(
            LOOKUP_TEMPLATE,
            "SELECT id AS value, label AS display_value FROM people " +
                "WHERE strpos(label, :search) > 0 OR strpos(id, :search) > 0 ORDER BY ordinal",
        )
        sql(
            "UPDATE template_versions SET status = 'RELEASED', released_at = NOW(), released_by = '$SETUP_ID' " +
                "WHERE template_id = (SELECT id FROM templates WHERE workspace_id = '$WORKSPACE_ID' AND name = '$LOOKUP_TEMPLATE')",
        )
        seedBoard(
            LOOKUP_BOARD,
            MINE,
            suffix = "people_board",
            extra = ""","end_user_lookup":{"template":{"id":"$LOOKUP_TEMPLATE","version":1},"datasource":"dpend-src"}""",
        )
    }

    private fun seedBoard(
        id: String,
        pipeline: String,
        suffix: String = "${pipeline.substringAfterLast('/')}_board",
        extra: String = "",
    ) {
        val name = "$BOUND_FOLDER/$suffix"
        val admin = SETUP_ID
        val body =
            """{"display_name":"$name","sources":[{"name":"s1","pipeline":{"name":"$pipeline","version":1},"parameters":{}}],""" +
                """"visualizations":[{"name":"v1","type":"visualization","visualization":{"name":"$VIZ","version":1},""" +
                """"inputs":{"main":{"source":"s1"}}}],"layout":{}$extra}"""
        sql(
            "INSERT INTO dashboards (id, workspace_id, name, display_name, description, current_version, created_by) " +
                "VALUES ('$id', '$WORKSPACE_ID', '$name', '$name', '', 1, '$admin')",
        )
        sql(
            "INSERT INTO dashboard_versions (dashboard_id, version, body_json, status, body_hash, released_at, released_by, " +
                "created_by) VALUES ('$id', 1, '$body'::jsonb, 'RELEASED', 'seeded-$id', NOW(), '$admin', '$admin')",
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

    private fun count(query: String): Int = rows(query.replace("COUNT(*)", "COUNT(*) AS n")).single().getValue("n").toInt()

    private fun sourceCount(query: String): Int =
        DriverManager.getConnection(source.jdbcUrl, source.username, source.password).use { connection ->
            connection.createStatement().executeQuery(query).use { rs ->
                rs.next()
                rs.getInt(1)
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
    private val source = SharedE2e.scratchDatabase("dpend_source")

    companion object {
        private const val EXCERPT = 600
        private const val STREAM_SECONDS = 90L
        private const val HEADER = "DP-End-User-Id"
        private const val END_USER_ID = "end_user_id"
        private const val PARAMETERS = "parameters"
        private val ROUTES = listOf(PARAMETERS, "visualizations")
        private const val REFUSED = "dashboard.end_user.refused"
        private const val MISSING = "dashboard.end_user.missing"
        private const val MISSING_SENTENCE =
            "This dashboard shows each person their own data. It shows data when it is opened in the application that embeds it."
        private const val MARKER = "MARKER-7f3a-END-USER"
        private const val INJECTION = "1;DROP-TABLE-grants"

        private const val WORKSPACE = "dpend"
        private const val WORKSPACE_ID = "e0d00000-0000-0000-0000-000000000001"
        private const val VIZ = "dpend/charts/grants"
        private const val BOUND_FOLDER = "dpend/boards"
        private const val SUPER_ADMIN = "super_admin"
        private const val SETUP_ID = "e0d10000-0000-0000-0000-000000000009"

        private const val MINE = "dpend/pipelines/mine"
        private const val STRICT = "dpend/pipelines/strict"
        private const val ECHO = "dpend/pipelines/echo"
        private const val PLAIN = "dpend/pipelines/plain"

        private const val MINE_BOARD = "e0d20000-0000-0000-0000-000000000001"
        private const val STRICT_BOARD = "e0d20000-0000-0000-0000-000000000002"
        private const val ECHO_BOARD = "e0d20000-0000-0000-0000-000000000003"
        private const val PLAIN_BOARD = "e0d20000-0000-0000-0000-000000000004"
        private const val LOOKUP_BOARD = "e0d20000-0000-0000-0000-000000000005"
        private const val LOOKUP_TEMPLATE = "dpend/templates/people.sql"

        private val TEMPLATES =
            mapOf(
                "dpend/templates/mine.sql" to "SELECT owner AS who, region FROM grants WHERE owner = :end_user_id ORDER BY region",
                "dpend/templates/echo.sql" to "SELECT CAST(:end_user_id AS TEXT) AS who, 'any' AS region",
                "dpend/templates/plain.sql" to "SELECT 'everyone' AS who, 'any' AS region",
            )

        private val END_USER = mapOf("type" to "STRING", "required" to true)

        private val PIPELINES: Map<String, Pair<String, Map<String, Any>>> =
            mapOf(
                MINE to ("dpend/templates/mine.sql" to mapOf("end_user_id" to END_USER)),
                STRICT to
                    (
                        "dpend/templates/mine.sql" to
                            mapOf("end_user_id" to END_USER + ("constraints" to mapOf("pattern" to "^[a-z0-9-]+$")))
                    ),
                ECHO to ("dpend/templates/echo.sql" to mapOf("end_user_id" to END_USER)),
                PLAIN to ("dpend/templates/plain.sql" to emptyMap()),
            )

        private val BOARDS = mapOf(MINE_BOARD to MINE, STRICT_BOARD to STRICT, ECHO_BOARD to ECHO, PLAIN_BOARD to PLAIN)

        private val ROLES = listOf("viewer", "author", "promoter", "workspace_admin", SUPER_ADMIN)
        private val USERS = ROLES.withIndex().associate { (i, role) -> role to "e0d10000-0000-0000-0000-00000000000${i + 1}" }

        private val DASHBOARD_KEY = E2eAuth.generateKey("dpend-dashboard", ownerId = "e0d30000-0000-0000-0000-000000000001")
        private val MCP_KEY = E2eAuth.generateKey("dpend-mcp", ownerId = "e0d30000-0000-0000-0000-000000000002")
        private val ENDPOINT_KEY = E2eAuth.generateKey("dpend-endpoint", ownerId = "e0d30000-0000-0000-0000-000000000003")
        private val SERVER_KEY = E2eAuth.generateKey("dpend-server", ownerId = "e0d30000-0000-0000-0000-000000000004")

        private val KEYS =
            listOf(
                Triple(DASHBOARD_KEY, "dashboard", "dashboard_viewer"),
                Triple(MCP_KEY, "mcp", "author"),
                Triple(ENDPOINT_KEY, "endpoint", "api_caller"),
                Triple(SERVER_KEY, "server", "promotion_receiver"),
            )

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

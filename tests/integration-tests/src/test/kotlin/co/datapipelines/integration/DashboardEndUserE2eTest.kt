package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.integration.E2eSession.asSession
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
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
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ApplicationContext
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import java.net.Socket
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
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
        "datapipelines.parameters.max-waiting-selector-queries=1",
        "datapipelines.parameters.selector-query-timeout-seconds=6",
        "datapipelines.parameters.evaluate-timeout-seconds=8",
        "datapipelines.executor.execution-timeout-seconds=10",
        "logging.level.co.datapipelines.web.dashboards.DashboardEndUserSearchController=DEBUG",
    ],
)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
@ExtendWith(OutputCaptureExtension::class)
@Suppress("LargeClass") // one walk over one fixture, as the sibling E2Es are
class DashboardEndUserE2eTest {
    @LocalServerPort
    private var port: Int = 0

    @Autowired
    @Qualifier("selectorPool")
    private lateinit var selectorPool: Any

    @MockitoSpyBean(name = "auditLogger")
    private lateinit var auditLogger: Any

    @MockitoSpyBean(name = "datasourceRegistry")
    private lateinit var datasourceRegistry: Any

    @MockitoSpyBean(name = "rateLimiter")
    private lateinit var limiter: Any

    @MockitoSpyBean(name = "dashboardTestCancellations")
    private lateinit var cancellationRegistry: Any

    @MockitoSpyBean(name = "dashboardService")
    private lateinit var dashboards: Any

    @MockitoSpyBean(name = "scriptEvaluationPool")
    private lateinit var scriptPool: Any

    @Autowired
    private lateinit var application: ApplicationContext

    private val mapper = ObjectMapper()

    @Test
    @Order(1)
    fun `fixture - grants, four pipelines saved through REST, four boards, the five roles and every key kind`() {
        seedSource()
        seedPeople()
        seedKeys()
        registerDatasource()
        TEMPLATES.forEach { (id, body) -> createTemplate(id, body) }
        TEMPLATES.keys.forEach(::releaseTemplateBySql)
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
    fun `no echo - client metadata omits the id while an authored result column can return it`() {
        ROUTES.forEach { route ->
            val refused = send(route, MINE_BOARD, keyed(), listOf("bad $MARKER"))
            refused.statusCode shouldBe 400
            refused.asString() shouldNotContain MARKER
        }
        // The pattern ^[a-z0-9-]+$ refuses the upper-case marker: the source fails inside the stream.
        val failed = refresh(STRICT_BOARD, keyed(), listOf(MARKER))
        withClue(failed.raw.take(EXCERPT * 4)) { failed.raw shouldContain "parameter_constraint_violation" }
        failed.frames.forEach { frame -> withClue(frame.event) { frame.raw shouldNotContain MARKER } }
        // A legitimate projection: the author's own column carries the value, and only there.
        val echoed = refresh(ECHO_BOARD, keyed(), listOf(MARKER))
        echoed.whoCells() shouldBe listOf(MARKER)
        echoed.frames.filter { it.event != "visualization_data" }.forEach { frame ->
            withClue(frame.event) { frame.raw shouldNotContain MARKER }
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
        val body = refreshBody(configurationId(PLAIN_BOARD))
        val run = refresh(PLAIN_BOARD, session("author")(), listOf(id), body)
        run.whoCells() shouldBe listOf("everyone")
        run.events.last() shouldBe "refresh_completed"
        val added = auditDetails(event, PLAIN_BOARD).filter { it.path("end_user_id").asText() == id }
        added.single().path("dashboard_version").intValue() shouldBe 1
        val events = viewAsAndCompletion(id, run.refreshId)
        events.map { it.getValue("event") } shouldBe listOf(event, "dashboard.refresh")
        events.first().getValue("actor") shouldBe USERS.getValue("author")

        val duplicate = refreshResponse(PLAIN_BOARD, session("author")(), listOf(id), body)
        duplicate.statusCode shouldBe 400
        duplicate.jsonPath().getString("error.details.path") shouldBe "refresh_id"
        duplicate.jsonPath().getString("error.details.reason") shouldBe "reused"
        refresh(PLAIN_BOARD, keyed(), listOf(id)).events.last() shouldBe "refresh_completed"
        auditDetails(event, PLAIN_BOARD).size shouldBe prior + 1
    }

    private fun viewAsAndCompletion(
        endUserId: String,
        refreshId: String,
    ): List<Map<String, String>> =
        rows(
            "SELECT event, user_id::text AS actor FROM audit_log WHERE details_json ->> 'dashboard_id' = '$PLAIN_BOARD' " +
                "AND ((event = 'dashboard.view_as' AND details_json ->> 'end_user_id' = '$endUserId')" +
                " OR (event = 'dashboard.refresh' AND details_json ->> 'refresh_id' = '$refreshId')) ORDER BY id",
        )

    private fun configData(response: Response): JsonNode {
        response.statusCode shouldBe 200
        return mapper.readTree(response.asString())["data"]
    }

    private fun auditDetails(
        event: String,
        board: String,
    ): List<JsonNode> =
        rows(
            "SELECT details_json::text AS d FROM audit_log WHERE event = '$event' " +
                "AND details_json ->> 'dashboard_id' = '$board' ORDER BY id",
        ).map { mapper.readTree(it.getValue("d")) }

    private fun search(
        spec: RequestSpecification,
        board: String,
        body: String,
    ): Response = spec.contentType(ContentType.JSON).body(body).post("/api/v1/dashboards/$board/end-users/search")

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
        assertMcpSearchRefusal(LOOKUP_BOARD, "x", "invalid_request", mapOf("field" to "search"))
        assertMcpSearchRefusal(MINE_BOARD, "Person", "absent")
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
                    assertMcpSearchRefusal(LOOKUP_BOARD, "Person", "invalid_row", mapOf("reason" to "duplicate"))
                } finally {
                    statement.execute("UPDATE people SET id = 'person-21' WHERE ordinal = 21")
                }
                statement.execute("ALTER TABLE people RENAME TO unavailable_people")
                try {
                    assertSearchRefusal(search(author(), LOOKUP_BOARD, """{"search":"Person"}"""), 502, "query_failed")
                    assertMcpSearchRefusal(LOOKUP_BOARD, "Person", "query_failed")
                } finally {
                    statement.execute("ALTER TABLE unavailable_people RENAME TO people")
                }
            }
        }
        val audits = auditDetails("dashboard.end_users.search", LOOKUP_BOARD)
        audits.count { it.path("result_count").intValue() == 0 } shouldBe 7
        audits.count { !it.has("dashboard_version") } shouldBe 1
    }

    @Test
    @Order(17)
    fun `a busy selector returns one second of backoff and its late timeout keeps the HTTP envelope`() {
        val worker = Executors.newFixedThreadPool(2)
        try {
            DriverManager.getConnection(source.jdbcUrl, source.username, source.password).use { blocker ->
                blocker.autoCommit = false
                blocker.createStatement().use { it.execute("LOCK TABLE people IN ACCESS EXCLUSIVE MODE") }
                val running = worker.submit<Response> { search(session("author")(), LOOKUP_BOARD, """{"search":"Person"}""") }
                awaitBlockedSearch()
                val submitted = System.nanoTime()
                val queued = worker.submit<Response> { search(session("workspace_admin")(), LOOKUP_BOARD, """{"search":"Person"}""") }
                awaitSelectorAdmissions(2)
                val saturated = search(session("workspace_admin")(), LOOKUP_BOARD, """{"search":"Person"}""")
                assertSearchRefusal(saturated, 429, "saturated", retryAfter = "1")
                assertMcpSearchRefusal(LOOKUP_BOARD, "Person", "saturated")
                assertSearchRefusal(running.get(STREAM_SECONDS, TimeUnit.SECONDS), 504, "timeout")
                assertSearchRefusal(queued.get(STREAM_SECONDS, TimeUnit.SECONDS), 504, "timeout")
                // The eight-second budget includes the first statement's wait. A fresh statement deadline would take twelve.
                (System.nanoTime() - submitted < TimeUnit.SECONDS.toNanos(11)) shouldBe true
                blocker.rollback()
            }
        } finally {
            worker.shutdownNow()
        }
        search(session("author")(), LOOKUP_BOARD, """{"search":"Person"}""").statusCode shouldBe 200
    }

    @Test
    @Order(17)
    fun `MCP search returns the lookup timeout through the normal safe tool result`() {
        val worker = Executors.newSingleThreadExecutor()
        try {
            DriverManager.getConnection(source.jdbcUrl, source.username, source.password).use { blocker ->
                blocker.autoCommit = false
                blocker.createStatement().use { it.execute("LOCK TABLE people IN ACCESS EXCLUSIVE MODE") }
                val running = worker.submit<Unit> { assertMcpSearchRefusal(LOOKUP_BOARD, "Person", "timeout") }
                awaitBlockedSearch()
                running.get(STREAM_SECONDS, TimeUnit.SECONDS)
                blocker.rollback()
            }
        } finally {
            worker.shutdownNow()
        }
    }

    private fun assertMcpSearchRefusal(
        id: String,
        term: String,
        suffix: String,
        details: Map<String, String> = emptyMap(),
    ) {
        val correlation = UUID.randomUUID().toString()
        val call = mapOf("name" to "dashboards_end_users_search", "arguments" to mapOf("id" to id, "search" to term))
        val reply = mcpPost("tools/call", UUID.randomUUID().toString(), call, correlation)
        reply.statusCode shouldBe 200
        val result = mapper.readTree(reply.asString()).path("result")
        result.path("isError").asBoolean() shouldBe true
        result.path("_meta").path("correlation_id").asText() shouldBe correlation
        val body =
            mapper.readTree(
                result
                    .path("content")
                    .single()
                    .path("text")
                    .asText(),
            )
        val error = body.path("error")
        error.fieldNames().asSequence().toSet() shouldBe setOf("code", "message", "details", "doc_url")
        error.path("code").asText() shouldBe "dashboard.end_user_lookup.$suffix"
        error.path("details") shouldBe mapper.valueToTree<JsonNode>(details)
    }

    @Test
    @Order(18)
    fun `a disconnected lookup has one logical result and the selector is usable after physical exit`(output: CapturedOutput) {
        val event = "dashboard.end_users.search"
        val prior = auditDetails(event, LOOKUP_BOARD).size
        val logStart = output.length
        DriverManager.getConnection(source.jdbcUrl, source.username, source.password).use { blocker ->
            blocker.autoCommit = false
            blocker.createStatement().use { it.execute("LOCK TABLE people IN ACCESS EXCLUSIVE MODE") }
            Socket("127.0.0.1", port).use { socket ->
                sendSocketLookup(socket)
                awaitBlockedSearch()
            }
            val audit = awaitSearchAudit(prior)
            audit.path("dashboard_version").intValue() shouldBe 1
            audit.path("result_count").intValue() shouldBe 0
            blocker.rollback()
        }
        val observation =
            Regex("event=dashboard.end_users.search.cancelled cause=(\\w+) elapsed_ns=(\\d+)")
                .find(output.substring(logStart))
        if (observation != null) {
            observation.groupValues[2].toLong().let { elapsed -> (elapsed > 0L) shouldBe true }
            println("1133 search socket observation: ${observation.value}")
        } else {
            println("1133 search socket closed after admission; no servlet signal before terminal audit")
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(LOOKUP_OBSERVATION_SECONDS)
        val author = session("author")
        var attempts = 0
        while (System.nanoTime() < deadline) {
            val response = search(author(), LOOKUP_BOARD, """{"search":"Person"}""")
            attempts++
            if (response.statusCode != 429) {
                response.statusCode shouldBe 200
                auditDetails(event, LOOKUP_BOARD).size shouldBe prior + 1 + attempts
                return
            }
            Thread.sleep(20)
        }
        error("the selector did not recover its permit")
    }

    private fun sendSocketLookup(socket: Socket) {
        val term = """{"search":"Person"}"""
        val session = E2eSession.jwt(E2E_SECRET, USERS.getValue("author"), "author@dpend.test", WORKSPACE)
        val headers =
            "POST /api/v1/dashboards/$LOOKUP_BOARD/end-users/search HTTP/1.1\r\n" +
                "Host: 127.0.0.1:$port\r\n" +
                "Content-Type: application/json\r\n" +
                "Cookie: ${E2eSession.cookieHeader(session)}\r\n" +
                "${E2eSession.CSRF_HEADER}: ${E2eSession.CSRF_TOKEN}\r\n" +
                "Content-Length: ${term.length}\r\n\r\n"
        socket.getOutputStream().apply {
            write((headers + term).toByteArray(Charsets.US_ASCII))
            flush()
        }
    }

    private fun awaitSearchAudit(prior: Int): JsonNode {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(LOOKUP_OBSERVATION_SECONDS)
        while (System.nanoTime() < deadline) {
            val audits = auditDetails("dashboard.end_users.search", LOOKUP_BOARD)
            if (audits.size > prior) {
                audits.size shouldBe prior + 1
                return audits.last()
            }
            Thread.sleep(20)
        }
        error("the disconnected lookup produced no terminal audit")
    }

    @Test
    @Order(19)
    fun `metadata names precede metadata types and row defects use the first ordered reason`() {
        val projections =
            listOf(
                "1 AS unexpected, CAST(NULL AS TEXT) AS display_value" to "columns",
                "1 AS value, CAST(NULL AS TEXT) AS display_value" to "type",
                "CAST(NULL AS TEXT) AS value, CAST('' AS TEXT) AS display_value" to "type",
                "CAST('two words' AS TEXT) AS value, CAST('' AS TEXT) AS display_value" to "value",
                "CAST('one-id' AS TEXT) AS value, CAST('' AS TEXT) AS display_value" to "label",
            )
        val original =
            rows(
                "SELECT v.body FROM template_versions v JOIN templates t ON t.id = v.template_id " +
                    "WHERE t.workspace_id = '$WORKSPACE_ID' AND t.name = '$LOOKUP_TEMPLATE' AND v.version = 1",
            ).single().getValue("body")
        try {
            for ((projection, reason) in projections) {
                changeLookupSql("SELECT $projection WHERE CAST(:search AS TEXT) <> '' ORDER BY 1")
                val refusal = search(session("author")(), LOOKUP_BOARD, """{"search":"Person"}""")
                assertSearchRefusal(refusal, 409, "invalid_row", mapOf("reason" to reason))
            }
        } finally {
            changeLookupSql(original)
        }
    }

    private fun changeLookupSql(sql: String) {
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            val update =
                "UPDATE template_versions v SET body = ? FROM templates t " +
                    "WHERE t.id = v.template_id AND t.workspace_id = ? AND t.name = ? AND v.version = 1"
            connection.prepareStatement(update).use { statement ->
                statement.setString(1, sql)
                statement.setObject(2, UUID.fromString(WORKSPACE_ID))
                statement.setString(3, LOOKUP_TEMPLATE)
                statement.executeUpdate() shouldBe 1
            }
        }
    }

    @Test
    @Order(20)
    fun `a queued lookup loses its grant before opening a statement and a later search succeeds`() {
        val worker = Executors.newFixedThreadPool(2)
        val grant = "/api/v1/datasources/dpend-src/grants/$WORKSPACE"
        val prior = auditDetails("dashboard.end_users.search", LOOKUP_BOARD).size
        try {
            DriverManager.getConnection(source.jdbcUrl, source.username, source.password).use { blocker ->
                blocker.autoCommit = false
                blocker.createStatement().use { it.execute("LOCK TABLE people IN ACCESS EXCLUSIVE MODE") }
                val running = worker.submit<Response> { search(session("author")(), LOOKUP_BOARD, """{"search":"Person"}""") }
                awaitBlockedSearch()
                val queued = worker.submit<Response> { search(session("workspace_admin")(), LOOKUP_BOARD, """{"search":"Person"}""") }
                awaitSelectorAdmissions(2)
                admin().delete(grant).statusCode shouldBe 204
                blocker.rollback()
                running.get(STREAM_SECONDS, TimeUnit.SECONDS).statusCode shouldBe 200
                assertSearchRefusal(queued.get(STREAM_SECONDS, TimeUnit.SECONDS), 409, "dependency_unavailable")
            }
        } finally {
            worker.shutdownNow()
            admin().post(grant).statusCode shouldBe 200
        }
        val pair = auditDetails("dashboard.end_users.search", LOOKUP_BOARD).drop(prior)
        pair.map { it.path("result_count").intValue() }.shouldContainExactlyInAnyOrder(20, 0)
        pair.map { it.path("dashboard_version").intValue() } shouldBe listOf(1, 1)
        search(session("author")(), LOOKUP_BOARD, """{"search":"Person"}""").statusCode shouldBe 200
    }

    private fun awaitSelectorAdmissions(expected: Int) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        val admitted = selectorPool.javaClass.getMethod("admitted")
        while (System.nanoTime() < deadline) {
            if (admitted.invoke(selectorPool) == expected) return
            Thread.sleep(20)
        }
        error("the selector did not reach $expected admitted requests")
    }

    @Test
    @Order(21)
    fun `MCP creates and updates a lookup draft that both validation surfaces accept`() {
        val lookup = mapOf("template" to mapOf("id" to LOOKUP_TEMPLATE, "version" to 1), "datasource" to "dpend-src")
        val document =
            mapOf(
                "name" to "$BOUND_FOLDER/mcp_lookup",
                "display_name" to "MCP lookup",
                "sources" to
                    listOf(
                        mapOf(
                            "name" to "s1",
                            "pipeline" to mapOf("name" to MINE, "version" to 1),
                            "parameters" to emptyMap<String, String>(),
                        ),
                    ),
                "visualizations" to
                    listOf(
                        mapOf(
                            "name" to "v1",
                            "type" to "visualization",
                            "visualization" to mapOf("name" to VIZ, "version" to 1),
                            "inputs" to mapOf("main" to mapOf("source" to "s1")),
                        ),
                    ),
                "layout" to mapOf("columns" to 12, "grid" to listOf(mapOf("name" to "v1", "x" to 0, "y" to 0, "w" to 6, "h" to 4))),
                "end_user_lookup" to lookup,
            )
        val created = mcpTool("dashboards_create", document)
        val id = created.path("id").asText()
        val hash = created.path("body_hash").asText()
        created.path("status").asText() shouldBe "DRAFT"
        val draftSearch = mcpTool("dashboards_end_users_search", mapOf("id" to id, "search" to "person-21"))
        draftSearch
            .path("end_users")
            .single()
            .path("value")
            .asText() shouldBe "person-21"
        println("1134 lookup example: $draftSearch")
        search(session("author")(), id, """{"search":"Person"}""").statusCode shouldBe 404
        val edited = document + ("description" to "Updated lookup draft")
        val updated = mcpTool("dashboards_update", edited + mapOf("id" to id, "expected_hash" to hash))
        updated.path("version").asInt() shouldBe 1
        updated.path("body_hash").asText() shouldNotBe hash
        val rest = session("author")().post("/api/v1/dashboards/$id/validate")
        rest.statusCode shouldBe 200
        rest.jsonPath().getBoolean("data.valid") shouldBe true
        mcpTool("dashboards_validate", mapOf("id" to id)).path("valid").asBoolean() shouldBe true
        assertStaleLookupWrite(id, hash, edited)
    }

    private fun assertStaleLookupWrite(
        id: String,
        hash: String,
        document: Map<String, Any>,
    ) {
        val unavailable = mapOf("template" to mapOf("id" to LOOKUP_TEMPLATE, "version" to 2), "datasource" to "dpend-src")
        val stale =
            session("author")()
                .header("If-Match", hash)
                .contentType(ContentType.JSON)
                .body(mapper.writeValueAsString(document + ("end_user_lookup" to unavailable)))
                .put("/api/v1/dashboards/$id")
        withClue(stale.asString().take(EXCERPT)) {
            stale.statusCode shouldBe 409
            stale.jsonPath().getString("error.code") shouldBe "dashboard.version.conflict"
        }
    }

    @Test
    @Order(22)
    fun `a propagating audit failure completes connected search and cleans up refresh before work starts`() {
        val searchEvent = "dashboard.end_users.search"
        val refreshEvent = "dashboard.view_as"
        val prior = auditDetails(searchEvent, LOOKUP_BOARD).size
        val author = session("author")
        val id = "synthetic-audit-failure"
        val body = refreshBody(configurationId(PLAIN_BOARD))
        val refreshId = mapper.readTree(body).path("refresh_id").asText()
        try {
            refuseAudit(searchEvent, LOOKUP_BOARD, "result_count" to 20)
            refuseAudit(refreshEvent, PLAIN_BOARD, "end_user_id" to id)
            assertAuditFailure(search(author(), LOOKUP_BOARD, """{"search":"Person"}"""))
            assertAuditFailure(refreshResponse(PLAIN_BOARD, author(), listOf(id), body))
            auditDetails(searchEvent, LOOKUP_BOARD).size shouldBe prior
            auditDetails(refreshEvent, PLAIN_BOARD).none { it.path("end_user_id").asText() == id } shouldBe true
            rows("SELECT status FROM dashboard_refreshes WHERE id = '$refreshId'").single().getValue("status") shouldBe "FAILED"
            executionsOf(refreshId).size shouldBe 0
        } finally {
            Mockito.reset(auditLogger)
        }
        search(author(), LOOKUP_BOARD, """{"search":"Person"}""").statusCode shouldBe 200
        refresh(PLAIN_BOARD, author(), listOf(id)).events.last() shouldBe "refresh_completed"
    }

    private fun refuseAudit(
        event: String,
        dashboard: String,
        result: Pair<String, Any>,
    ) {
        val log =
            auditLogger.javaClass.getMethod(
                "log",
                String::class.java,
                UUID::class.java,
                String::class.java,
                String::class.java,
                String::class.java,
                Map::class.java,
            )
        val target = Mockito.doThrow(IllegalStateException("synthetic audit failure")).`when`(auditLogger)
        val details = mapOf("workspace_id" to WORKSPACE_ID, "dashboard_id" to dashboard, "dashboard_version" to 1, result)
        log.invoke(target, event, UUID.fromString(USERS.getValue("author")), null, null, null, details)
    }

    private fun assertAuditFailure(response: Response) {
        withClue(response.asString().take(EXCERPT)) {
            response.statusCode shouldBe 500
            response.jsonPath().getString("error.details.reason") shouldBe "internal_error"
            response.asString() shouldNotContain "synthetic audit failure"
        }
    }

    @Test
    @Order(23)
    fun `MCP search returns authorized choices and a test run returns counts without values`() {
        val choices = mcpTool("dashboards_end_users_search", mapOf("id" to LOOKUP_BOARD, "search" to "Person"))
        choices.path("end_users").size() shouldBe 20
        choices.path("truncated").asBoolean() shouldBe true
        val summary = mcpTool("dashboards_test_run", mapOf("id" to LOOKUP_BOARD, "end_user_id" to "alice"))
        summary.fieldNames().asSequence().toSet() shouldBe
            setOf("id", "version", "body_hash", "valid", "refresh_id", "state", "cleanup", "parameters", "cards")
        summary.path("state").asText() shouldBe "completed"
        summary
            .path("cards")
            .single()
            .path("row_count")
            .asInt() shouldBe 2
        summary.path("cleanup").asText() shouldBe "complete"
        summary.toString() shouldNotContain "alice"
        summary.toString() shouldNotContain "north"
        println("1134 test example: ${testExample(summary)}")
        val refresh = UUID.fromString(summary.path("refresh_id").asText())
        val owners = rows("SELECT principal_key_id, principal_user_id FROM dashboard_refreshes WHERE id = '$refresh'")
        owners.single()["principal_key_id"] shouldBe MCP_KEY.id
        owners.single()["principal_user_id"] shouldBe "NULL"
        parametersOf(refresh.toString())["end_user_id"] shouldBe "alice"
        listOf(MCP_KEY, MCP_SIBLING).forEach { key ->
            mcpTool("dashboards_get", mapOf("id" to LOOKUP_BOARD), key).path("last_refresh").isNull shouldBe true
        }
    }

    private fun testExample(summary: JsonNode): ObjectNode =
        summary.deepCopy<ObjectNode>().apply {
            put("id", "<dashboard-id>")
            put("body_hash", "<body-hash>")
            put("refresh_id", "<refresh-id>")
            (path("cards").single() as ObjectNode).put("execution_id", "<execution-id>")
        }

    @Test
    @Order(24)
    fun `an authenticated cancellation stops a test in its validation lookup trial`() {
        val id = UUID.randomUUID().toString()
        val correlation = UUID.randomUUID().toString()
        val before = auditDetails("dashboard.view_as", LOOKUP_BOARD).size
        val worker = Executors.newSingleThreadExecutor()
        try {
            DriverManager.getConnection(source.jdbcUrl, source.username, source.password).use { blocker ->
                blocker.autoCommit = false
                blocker.createStatement().use { it.execute("LOCK TABLE people IN ACCESS EXCLUSIVE MODE") }
                val call = worker.submit<Response> { mcpTestPost(id, correlation) }
                awaitBlockedSearch()
                assertCancellationRateLimits(id)
                call.isDone shouldBe false
                val other = mcpPost("notifications/cancelled", null, mapOf("requestId" to id), key = MCP_SIBLING)
                other.statusCode shouldBe 202
                other.asString() shouldBe ""
                val foreign = mcpPost("notifications/cancelled", null, mapOf("requestId" to id), key = MCP_FOREIGN)
                foreign.statusCode shouldBe 202
                foreign.asString() shouldBe ""
                val duplicate = mcpTestPost(id, correlation)
                mapper
                    .readTree(duplicate.asString())
                    .path("error")
                    .path("code")
                    .asInt() shouldBe -32600
                call.isDone shouldBe false
                val acknowledgement = mcpPost("notifications/cancelled", null, mapOf("requestId" to id, "reason" to "fixture-marker"))
                acknowledgement.statusCode shouldBe 202
                acknowledgement.asString() shouldBe ""
                assertEarlyToolError(call.get(STREAM_SECONDS, TimeUnit.SECONDS), id, correlation, "pipeline.execution.aborted")
                blocker.rollback()
            }
        } finally {
            worker.shutdownNow()
        }
        auditDetails("dashboard.view_as", LOOKUP_BOARD).size shouldBe before
    }

    @Test
    @Order(23)
    fun `an invalid definition wins before queries and a valid plain board audits only a named start`() {
        val prior = auditDetails("dashboard.view_as", PLAIN_BOARD).size
        Mockito.clearInvocations(datasourceRegistry)
        val invalid = mcpTool("dashboards_test_run", mapOf("id" to PLAIN_BOARD, "end_user_id" to "alice"))
        invalid.fieldNames().asSequence().toSet() shouldBe setOf("id", "version", "body_hash", "valid", "failures")
        invalid.path("valid").asBoolean() shouldBe false
        invalid
            .path("failures")
            .single()
            .path("path")
            .asText() shouldBe "visualizations[0]"
        Mockito.mockingDetails(datasourceRegistry).invocations.none { it.method.name == "poolFor" } shouldBe true

        val layout = """{"grid":[{"name":"v1","x":0,"y":0,"w":6,"h":4}]}"""
        sql("UPDATE dashboard_versions SET body_json = jsonb_set(body_json, '{layout}', '$layout') WHERE dashboard_id = '$PLAIN_BOARD'")
        val named = mcpTool("dashboards_test_run", mapOf("id" to PLAIN_BOARD, "end_user_id" to "alice"))
        named.path("state").asText() shouldBe "completed"
        parametersOf(named.path("refresh_id").asText()).containsKey("end_user_id") shouldBe false
        val idless = mcpTool("dashboards_test_run", mapOf("id" to PLAIN_BOARD))
        idless.path("state").asText() shouldBe "completed"
        val audit = auditDetails("dashboard.view_as", PLAIN_BOARD).drop(prior).single()
        audit.path("end_user_id").asText() shouldBe "alice"
    }

    @Test
    @Order(23)
    fun `an MCP promoter cannot search or test a dashboard and reaches no datasource pool`() {
        Mockito.clearInvocations(datasourceRegistry)
        val search = mapOf("id" to LOOKUP_BOARD, "search" to "Person")
        val test = mapOf("id" to LOOKUP_BOARD, "end_user_id" to "alice")
        listOf("dashboards_end_users_search" to search, "dashboards_test_run" to test).forEach { (name, args) ->
            val reply = mcpPost("tools/call", UUID.randomUUID().toString(), mapOf("name" to name, "arguments" to args), key = MCP_PROMOTER)
            val result = mapper.readTree(reply.asString()).path("result")
            result.path("isError").asBoolean() shouldBe true
            val body =
                mapper.readTree(
                    result
                        .path("content")
                        .single()
                        .path("text")
                        .asText(),
                )
            body.path("error").path("code").asText() shouldBe "auth.role_required"
        }
        Mockito.mockingDetails(datasourceRegistry).invocations.none { it.method.name == "poolFor" } shouldBe true
    }

    @Test
    @Order(24)
    fun `a foreign workspace sees the same tool error as a missing dashboard`() {
        Mockito.clearInvocations(datasourceRegistry)
        val methods =
            mapOf(
                "dashboards_end_users_search" to mapOf("search" to "Person"),
                "dashboards_test_run" to mapOf("end_user_id" to "alice"),
            )
        methods.forEach { (tool, arguments) ->
            val missing = UUID.randomUUID().toString()
            val errors =
                listOf(LOOKUP_BOARD, missing).map { dashboard ->
                    val params = mapOf("name" to tool, "arguments" to arguments + ("id" to dashboard))
                    val response = mcpPost("tools/call", UUID.randomUUID().toString(), params, key = MCP_FOREIGN)
                    response.statusCode shouldBe 200
                    val result = mapper.readTree(response.asString()).path("result")
                    result.path("isError").asBoolean() shouldBe true
                    val error =
                        mapper
                            .readTree(
                                result
                                    .path("content")
                                    .single()
                                    .path("text")
                                    .asText(),
                            ).path("error")
                    error.path("code").asText() shouldBe "dashboard.not_found"
                    error.toString().replace(dashboard, "<requested-dashboard>")
                }
            errors[0] shouldBe errors[1]
        }
        Mockito.mockingDetails(datasourceRegistry).invocations.none { it.method.name == "poolFor" } shouldBe true
    }

    private fun assertCancellationRateLimits(liveId: String) {
        val owner = UUID.fromString(MCP_KEY.ownerId)
        val before = cancellationDispatches()
        try {
            listOf(
                null to "rate_limit.exceeded",
                "fixture" to "rate_limit.unavailable",
            ).forEach { (reason, code) ->
                stubRateLimit(owner, reason)
                listOf(liveId, UUID.randomUUID().toString()).forEach { target ->
                    val refused = mcpPost("notifications/cancelled", null, mapOf("requestId" to target))
                    refused.statusCode shouldBe 429
                    refused.jsonPath().getString("error.code") shouldBe code
                    refused.header("RateLimit-Limit") shouldBe "100"
                    refused.header("RateLimit-Remaining") shouldBe "0"
                    refused.header("RateLimit-Reset") shouldBe "12345"
                    refused.header("Retry-After") shouldBe "2"
                }
            }
            cancellationDispatches() shouldBe before
        } finally {
            Mockito.reset(limiter)
        }
    }

    private fun stubRateLimit(
        owner: UUID,
        reason: String?,
    ) {
        val decision =
            Class
                .forName("co.datapipelines.web.ratelimit.RateLimitDecision")
                .constructors
                .single { it.parameterCount == 7 }
                .newInstance(false, 100L, 0L, 12345L, 2L, "minute", reason)
        limiter.javaClass.getMethod("consume", UUID::class.java).invoke(Mockito.doReturn(decision).`when`(limiter), owner)
    }

    private fun cancellationDispatches(): Int =
        Mockito.mockingDetails(cancellationRegistry).invocations.count { it.method.name.startsWith("cancel") }

    @Test
    @Order(25)
    fun `two concurrent tests preserve ownership even when their card counts match`(output: CapturedOutput) {
        val witness = DashboardJdbcWitness { sql -> if (sql.contains("FROM grants")) "region" else null }
        witnessDatasource(witness)
        val worker = Executors.newFixedThreadPool(2)
        val marker = "fixture-cell-dpend-west"
        try {
            sourceSql("INSERT INTO grants VALUES ('bob', '$marker')")
            val inputs = listOf("alice", "bob")
            val replies =
                inputs
                    .map { person ->
                        worker.submit<JsonNode> { mcpTool("dashboards_test_run", mapOf("id" to LOOKUP_BOARD, "end_user_id" to person)) }
                    }.map { it.get(STREAM_SECONDS, TimeUnit.SECONDS) }
            replies.forEach {
                it
                    .path("cards")
                    .single()
                    .path("row_count")
                    .asInt() shouldBe 2
            }
            replies.forEach { it.toString() shouldNotContain marker }
            val actual = witness.observations()
            val expected = mapOf("alice" to setOf("east", "north"), "bob" to setOf("south", marker))
            assertOwnership(actual, expected)
            assertThrows<AssertionError> {
                assertOwnership(actual.map { it.copy(markers = it.markers + "extra") }, expected)
            }
            assertThrows<AssertionError> {
                assertOwnership(
                    actual.map {
                        it.copy(
                            markers =
                                expected
                                    .getValue(
                                        if (it.binds[1] ==
                                            "alice"
                                        ) {
                                            "bob"
                                        } else {
                                            "alice"
                                        },
                                    ).toList(),
                        )
                    },
                    expected,
                )
            }
            output.all shouldNotContain marker
        } finally {
            sourceSql("DELETE FROM grants WHERE region = '$marker'")
            worker.shutdownNow()
            Mockito.reset(datasourceRegistry)
        }
    }

    private fun witnessDatasource(witness: DashboardJdbcWitness) {
        val datasourceType = Class.forName("co.datapipelines.datasources.Datasource")
        val name = datasourceType.getMethod("getName")
        val stub =
            Mockito
                .doAnswer { invocation ->
                    val pool = invocation.callRealMethod()
                    if (name.invoke(invocation.getArgument<Any>(0)) == "dpend-src") witness.pool(pool) else pool
                }.`when`(datasourceRegistry)
        datasourceRegistry.javaClass.getMethod("poolFor", datasourceType).invoke(stub, Mockito.any(datasourceType))
    }

    private fun assertOwnership(
        actual: List<DashboardJdbcWitness.Observation>,
        expected: Map<String, Set<String>>,
    ) {
        actual.size shouldBe expected.size
        actual.associate { requireNotNull(it.binds[1]) to it.markers.toSet() } shouldBe expected
    }

    private fun mcpPost(
        method: String,
        id: String?,
        params: Map<String, Any?>,
        correlation: String = UUID.randomUUID().toString(),
        key: E2eAuth.SeededKey = MCP_KEY,
    ): Response {
        val body =
            buildMap<String, Any?> {
                put("jsonrpc", "2.0")
                put("method", method)
                put("params", params)
                id?.let { put("id", it) }
            }
        return request()
            .header("DP-API-Key", key.plaintext)
            .header("DP-Correlation-Id", correlation)
            .contentType(ContentType.JSON)
            .accept("application/json, text/event-stream")
            .body(mapper.writeValueAsString(body))
            .post("/mcp")
    }

    private fun mcpTestPost(
        id: String,
        correlation: String,
        key: E2eAuth.SeededKey = MCP_KEY,
    ): Response =
        mcpPost(
            "tools/call",
            id,
            mapOf("name" to "dashboards_test_run", "arguments" to mapOf("id" to LOOKUP_BOARD, "end_user_id" to "alice")),
            correlation,
            key,
        )

    @Test
    @Order(26)
    fun `cancellation and deadline each win before a blocked working version read`() {
        assertBlockedVersion(explicit = true)
        assertBlockedVersion(explicit = false)
    }

    private fun assertBlockedVersion(explicit: Boolean) {
        val before = count("SELECT COUNT(*) FROM dashboard_refreshes WHERE dashboard_id = '$LOOKUP_BOARD'")
        val id = UUID.randomUUID().toString()
        val correlation = UUID.randomUUID().toString()
        val worker = Executors.newSingleThreadExecutor()
        try {
            DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { blocker ->
                blocker.autoCommit = false
                blocker.createStatement().use { it.execute("LOCK TABLE dashboard_versions IN ACCESS EXCLUSIVE MODE") }
                val call = worker.submit<Response> { mcpTestPost(id, correlation) }
                awaitBlockedMetadata("dashboard_versions")
                if (explicit) mcpPost("notifications/cancelled", null, mapOf("requestId" to id)).statusCode shouldBe 202
                val code = if (explicit) "pipeline.execution.aborted" else "pipeline.execution.timeout"
                assertEarlyToolError(call.get(STREAM_SECONDS, TimeUnit.SECONDS), id, correlation, code)
                blocker.rollback()
            }
        } finally {
            worker.shutdownNow()
        }
        count("SELECT COUNT(*) FROM dashboard_refreshes WHERE dashboard_id = '$LOOKUP_BOARD'") shouldBe before
    }

    private fun awaitBlockedMetadata(fragment: String) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            if (count(
                    "SELECT COUNT(*) FROM pg_stat_activity WHERE datname = current_database() " +
                        "AND wait_event_type = 'Lock' AND query LIKE '%$fragment%'",
                ) > 0
            ) {
                return
            }
            Thread.sleep(20)
        }
        error("The metadata statement containing $fragment never waited on the fixture lock")
    }

    private fun assertEarlyToolError(
        reply: Response,
        id: String,
        correlation: String,
        code: String,
    ) {
        reply.statusCode shouldBe 200
        val json = mapper.readTree(reply.asString())
        json.path("id").asText() shouldBe id
        val result = json.path("result")
        result.path("isError").asBoolean() shouldBe true
        result.path("_meta").path("correlation_id").asText() shouldBe correlation
        val body =
            mapper.readTree(
                result
                    .path("content")
                    .single()
                    .path("text")
                    .asText(),
            )
        body.fieldNames().asSequence().toSet() shouldBe setOf("error")
        val error = body.path("error")
        error.fieldNames().asSequence().toSet() shouldBe setOf("code", "message", "details", "doc_url")
        error.path("code").asText() shouldBe code
        val message = if (code.endsWith(".timeout")) "The dashboard test timed out." else "The dashboard test was cancelled."
        error.path("message").asText() shouldBe message
        error.path("doc_url").asText() shouldBe "https://datapipelines.co/docs/pipeline-contract#133-pipeline-execution-run-time"
        error.path("details").size() shouldBe 0
        body.toString() shouldNotContain "alice"
        body.toString() shouldNotContain "fixture-marker"
    }

    @Test
    @Order(27)
    fun `the working refresh bound expires during its lookup trial before any row exists`() {
        val before = count("SELECT COUNT(*) FROM dashboard_refreshes WHERE dashboard_id = '$LOOKUP_BOARD'")
        val id = UUID.randomUUID().toString()
        val correlation = UUID.randomUUID().toString()
        val worker = Executors.newSingleThreadExecutor()
        sql(
            "UPDATE dashboard_versions SET body_json = jsonb_set(body_json, '{timeouts}', " +
                """'{"refresh_seconds":2}'::jsonb) WHERE dashboard_id = '$LOOKUP_BOARD'""",
        )
        try {
            DriverManager.getConnection(source.jdbcUrl, source.username, source.password).use { blocker ->
                blocker.autoCommit = false
                blocker.createStatement().use { it.execute("LOCK TABLE people IN ACCESS EXCLUSIVE MODE") }
                val call = worker.submit<Response> { mcpTestPost(id, correlation) }
                awaitBlockedSearch()
                assertEarlyToolError(call.get(STREAM_SECONDS, TimeUnit.SECONDS), id, correlation, "pipeline.execution.timeout")
                blocker.rollback()
            }
        } finally {
            worker.shutdownNow()
            sql("UPDATE dashboard_versions SET body_json = body_json - 'timeouts' WHERE dashboard_id = '$LOOKUP_BOARD'")
        }
        count("SELECT COUNT(*) FROM dashboard_refreshes WHERE dashboard_id = '$LOOKUP_BOARD'") shouldBe before
    }

    @Test
    @Order(28)
    fun `cancellation of an admitted test ends its row and retains the refresh id`() {
        val id = UUID.randomUUID().toString()
        val correlation = UUID.randomUUID().toString()
        val worker = Executors.newSingleThreadExecutor()
        try {
            DriverManager.getConnection(source.jdbcUrl, source.username, source.password).use { blocker ->
                blocker.autoCommit = false
                blocker.createStatement().use { it.execute("LOCK TABLE grants IN ACCESS EXCLUSIVE MODE") }
                val call = worker.submit<Response> { mcpTestPost(id, correlation) }
                awaitBlockedSource("grants")
                val ack = mcpPost("notifications/cancelled", null, mapOf("requestId" to id))
                ack.statusCode shouldBe 202
                ack.asString() shouldBe ""
                val reply = call.get(STREAM_SECONDS, TimeUnit.SECONDS)
                val result = mapper.readTree(reply.asString()).path("result")
                result.path("isError").asBoolean() shouldBe false
                val body =
                    mapper.readTree(
                        result
                            .path("content")
                            .single()
                            .path("text")
                            .asText(),
                    )
                body.path("state").asText() shouldBe "cancelled"
                body.path("cleanup").asText() shouldBe "complete"
                body
                    .path("cards")
                    .single()
                    .path("state")
                    .asText() shouldBe "cancelled"
                val refresh = UUID.fromString(body.path("refresh_id").asText())
                rows("SELECT status FROM dashboard_refreshes WHERE id = '$refresh'").single()["status"] shouldBe "ABORTED"
                blocker.rollback()
            }
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    @Order(28)
    fun `an admitted test aborts its source at the entry deadline while the source remains held`() {
        val worker = Executors.newSingleThreadExecutor()
        sql(
            "UPDATE dashboard_versions SET body_json = jsonb_set(body_json, '{timeouts}', " +
                """'{"refresh_seconds":3}'::jsonb) WHERE dashboard_id = '$LOOKUP_BOARD'""",
        )
        try {
            DriverManager.getConnection(source.jdbcUrl, source.username, source.password).use { blocker ->
                blocker.autoCommit = false
                blocker.createStatement().use { it.execute("LOCK TABLE grants IN ACCESS EXCLUSIVE MODE") }
                val call =
                    worker.submit<JsonNode> {
                        mcpTool("dashboards_test_run", mapOf("id" to LOOKUP_BOARD, "end_user_id" to "alice"))
                    }
                awaitBlockedSource("grants")
                val result = call.get(STREAM_SECONDS, TimeUnit.SECONDS)
                result.path("state").asText() shouldBe "timed_out"
                result.path("cleanup").asText() shouldBe "complete"
                result
                    .path("cards")
                    .single()
                    .path("state")
                    .asText() shouldBe "timed_out"
                val refresh = UUID.fromString(result.path("refresh_id").asText())
                rows("SELECT status FROM dashboard_refreshes WHERE id = '$refresh'").single()["status"] shouldBe "TIMED_OUT"
                sourceCount(
                    "SELECT COUNT(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND query LIKE '%FROM grants%'",
                ) shouldBe 0
                blocker.rollback()
            }
        } finally {
            worker.shutdownNow()
            sql("UPDATE dashboard_versions SET body_json = body_json - 'timeouts' WHERE dashboard_id = '$LOOKUP_BOARD'")
        }
    }

    @Test
    @Order(29)
    fun `a working version read that ignores interruption is still counted after the tool error`() {
        val entered = CountDownLatch(1)
        val leave = CountDownLatch(1)
        val id = UUID.randomUUID().toString()
        val correlation = UUID.randomUUID().toString()
        val baseline = residualWorkers()
        val routesBefore = count("SELECT COUNT(*) FROM dashboard_refreshes WHERE dashboard_id = '$LOOKUP_BOARD'")
        holdWorkingRead(entered, leave)
        val worker = Executors.newSingleThreadExecutor()
        try {
            val call = worker.submit<Response> { mcpTestPost(id, correlation) }
            entered.await(5, TimeUnit.SECONDS) shouldBe true
            val stopped = System.nanoTime()
            mcpPost("notifications/cancelled", null, mapOf("requestId" to id)).statusCode shouldBe 202
            assertEarlyToolError(call.get(7, TimeUnit.SECONDS), id, correlation, "pipeline.execution.aborted")
            (System.nanoTime() - stopped < TimeUnit.SECONDS.toNanos(7)) shouldBe true
            residualWorkers() shouldBe baseline + 1
        } finally {
            leave.countDown()
            worker.shutdownNow()
        }
        awaitResidual(baseline)
        count("SELECT COUNT(*) FROM dashboard_refreshes WHERE dashboard_id = '$LOOKUP_BOARD'") shouldBe routesBefore
    }

    @Test
    @Order(29)
    fun `cancelling after validation prevents the blocked insert from ever admitting a refresh`() {
        val id = UUID.randomUUID().toString()
        val correlation = UUID.randomUUID().toString()
        val before = count("SELECT COUNT(*) FROM dashboard_refreshes WHERE dashboard_id = '$LOOKUP_BOARD'")
        val audits = auditDetails("dashboard.view_as", LOOKUP_BOARD).size
        val baseline = residualWorkers()
        val worker = Executors.newSingleThreadExecutor()
        try {
            DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { blocker ->
                blocker.autoCommit = false
                blocker.createStatement().use { it.execute("LOCK TABLE dashboard_refreshes IN SHARE MODE") }
                val call = worker.submit<Response> { mcpTestPost(id, correlation) }
                awaitBlockedMetadata("INSERT INTO dashboard_refreshes")
                val ack = mcpPost("notifications/cancelled", null, mapOf("requestId" to id))
                ack.statusCode shouldBe 202
                ack.asString() shouldBe ""
                val body = testSummary(call.get(STREAM_SECONDS, TimeUnit.SECONDS))
                body.path("valid").asBoolean() shouldBe true
                body.path("refresh_id").isNull shouldBe true
                body.path("state").asText() shouldBe "cancelled"
                body.path("cleanup").asText() shouldBe "pending"
                body
                    .path("cards")
                    .single()
                    .path("state")
                    .asText() shouldBe "cancelled"
                residualWorkers() shouldBe baseline + 1
                blocker.rollback()
            }
        } finally {
            worker.shutdownNow()
        }
        awaitResidual(baseline)
        count("SELECT COUNT(*) FROM dashboard_refreshes WHERE dashboard_id = '$LOOKUP_BOARD'") shouldBe before
        auditDetails("dashboard.view_as", LOOKUP_BOARD).size shouldBe audits
    }

    private fun testSummary(reply: Response): JsonNode {
        reply.statusCode shouldBe 200
        val result = mapper.readTree(reply.asString()).path("result")
        result.path("isError").asBoolean() shouldBe false
        return mapper.readTree(
            result
                .path("content")
                .single()
                .path("text")
                .asText(),
        )
    }

    @Test
    @Order(29)
    fun `a normal outcome stays final when terminal bookkeeping outlasts the entry deadline`() {
        val entered = CountDownLatch(1)
        val leave = CountDownLatch(1)
        val baseline = residualWorkers()
        val worker = Executors.newSingleThreadExecutor()
        val id = UUID.randomUUID().toString()
        sql(
            "UPDATE dashboard_versions SET body_json = jsonb_set(body_json, '{timeouts}', " +
                """'{"refresh_seconds":3}'::jsonb) WHERE dashboard_id = '$LOOKUP_BOARD'""",
        )
        holdCompletionAudit(entered, leave)
        try {
            val call = worker.submit<Response> { mcpTestPost(id, UUID.randomUUID().toString()) }
            entered.await(5, TimeUnit.SECONDS) shouldBe true
            mcpPost("notifications/cancelled", null, mapOf("requestId" to id)).statusCode shouldBe 202
            val body = testSummary(call.get(8, TimeUnit.SECONDS))
            body.path("state").asText() shouldBe "completed"
            body.path("cleanup").asText() shouldBe "pending"
            body
                .path("cards")
                .single()
                .path("row_count")
                .asInt() shouldBe 2
            residualWorkers() shouldBe baseline + 1
        } finally {
            leave.countDown()
            worker.shutdownNow()
            Mockito.reset(auditLogger)
            sql("UPDATE dashboard_versions SET body_json = body_json - 'timeouts' WHERE dashboard_id = '$LOOKUP_BOARD'")
        }
        awaitResidual(baseline)
    }

    private fun holdCompletionAudit(
        entered: CountDownLatch,
        leave: CountDownLatch,
    ) {
        val log =
            auditLogger.javaClass.getMethod(
                "log",
                String::class.java,
                UUID::class.java,
                String::class.java,
                String::class.java,
                String::class.java,
                Map::class.java,
            )
        val target =
            Mockito
                .doAnswer { invocation ->
                    entered.countDown()
                    awaitRelease(leave)
                    invocation.callRealMethod()
                }.`when`(auditLogger)
        log.invoke(
            target,
            Mockito.eq("dashboard.refresh"),
            Mockito.any(UUID::class.java),
            Mockito.nullable(String::class.java),
            Mockito.nullable(String::class.java),
            Mockito.nullable(String::class.java),
            Mockito.anyMap<String, Any>(),
        )
    }

    @Test
    @Order(29)
    fun `credential siblings share a wire id but cancellation reaches only the key that posted it`() {
        val id = UUID.randomUUID().toString()
        val firstCorrelation = UUID.randomUUID().toString()
        val secondCorrelation = UUID.randomUUID().toString()
        val worker = Executors.newFixedThreadPool(2)
        val baseline = activeMcpTests()
        try {
            DriverManager.getConnection(source.jdbcUrl, source.username, source.password).use { blocker ->
                blocker.autoCommit = false
                blocker.createStatement().use { it.execute("LOCK TABLE people IN ACCESS EXCLUSIVE MODE") }
                val first = worker.submit<Response> { mcpTestPost(id, firstCorrelation) }
                awaitBlockedSearch()
                val second = worker.submit<Response> { mcpTestPost(id, secondCorrelation, MCP_SIBLING) }
                awaitSelectorAdmissions(2)
                activeMcpTests() shouldBe baseline + 2
                mcpPost("notifications/cancelled", null, mapOf("requestId" to id)).statusCode shouldBe 202
                assertEarlyToolError(first.get(STREAM_SECONDS, TimeUnit.SECONDS), id, firstCorrelation, "pipeline.execution.aborted")
                second.isDone shouldBe false
                activeMcpTests() shouldBe baseline + 1
                mcpPost("notifications/cancelled", null, mapOf("requestId" to id)).statusCode shouldBe 202
                blocker.rollback()
                testSummary(second.get(STREAM_SECONDS, TimeUnit.SECONDS)).path("state").asText() shouldBe "completed"
                activeMcpTests() shouldBe baseline
            }
        } finally {
            worker.shutdownNow()
        }
    }

    private fun activeMcpTests(): Int =
        cancellationRegistry.javaClass.methods
            .single { it.name.startsWith("getActiveHandles") }
            .invoke(cancellationRegistry) as Int

    @Test
    @Order(29)
    fun `loss of the original MCP socket ends the call through its lifecycle or independent deadline`() {
        val before = count("SELECT COUNT(*) FROM dashboard_refreshes WHERE dashboard_id = '$LOOKUP_BOARD'")
        val handles = activeMcpTests()
        val correlation = UUID.randomUUID().toString()
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { blocker ->
            blocker.autoCommit = false
            blocker.createStatement().use { it.execute("LOCK TABLE dashboard_versions IN ACCESS EXCLUSIVE MODE") }
            Socket("127.0.0.1", port).use { socket ->
                socket.setSoLinger(true, 0)
                sendSocketTest(socket, correlation)
                awaitBlockedMetadata("dashboard_versions")
                activeMcpTests() shouldBe handles + 1
            }
            val outcome = awaitSocketAudit(correlation)
            (outcome in setOf("pipeline.execution.aborted", "pipeline.execution.timeout")) shouldBe true
            println("1134 socket-loss terminal code: $outcome")
            activeMcpTests() shouldBe handles
            blocker.rollback()
        }
        count("SELECT COUNT(*) FROM dashboard_refreshes WHERE dashboard_id = '$LOOKUP_BOARD'") shouldBe before
        awaitSelectorAdmissions(0)
    }

    private fun sendSocketTest(
        socket: Socket,
        correlation: String,
    ) {
        val body = """{"jsonrpc":"2.0","id":"${UUID.randomUUID()}","method":"tools/call","params":{
                      "name":"dashboards_test_run","arguments":{"id":"$LOOKUP_BOARD","end_user_id":"alice"}}}"""
        val headers =
            "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nAccept: application/json, text/event-stream\r\n" +
                "Content-Type: application/json\r\nDP-API-Key: ${MCP_KEY.plaintext}\r\nDP-Correlation-Id: $correlation\r\n" +
                "Content-Length: ${body.length}\r\n\r\n"
        socket.getOutputStream().apply {
            write((headers + body).toByteArray(Charsets.US_ASCII))
            flush()
        }
    }

    private fun awaitSocketAudit(correlation: String): String {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(18)
        val query =
            "SELECT details_json->>'code' AS code FROM audit_log WHERE event = 'mcp.tool.called' " +
                "AND details_json->>'correlation_id' = '$correlation'"
        while (System.nanoTime() < deadline) {
            rows(query).singleOrNull()?.get("code")?.let { return it }
            Thread.sleep(20)
        }
        error("The MCP socket loss did not produce a terminal audit")
    }

    @Test
    @Order(29)
    fun `a lookup worker ignoring interruption keeps the selector permit after logical cancellation`() {
        val entered = CountDownLatch(1)
        val leave = CountDownLatch(1)
        val blocked =
            java.util.concurrent.atomic
                .AtomicBoolean()
        val witness =
            DashboardJdbcWitness(beforeExecute = {
                if (blocked.compareAndSet(false, true)) {
                    entered.countDown()
                    awaitRelease(leave)
                }
            }) { sql -> if (sql.contains("FROM people")) "value" else null }
        val baseline = residualWorkers()
        val handles = activeMcpTests()
        val id = UUID.randomUUID().toString()
        val correlation = UUID.randomUUID().toString()
        val worker = Executors.newFixedThreadPool(2)
        witnessDatasource(witness)
        try {
            val call = worker.submit<Response> { mcpTestPost(id, correlation) }
            entered.await(5, TimeUnit.SECONDS) shouldBe true
            val stoppedAt = System.nanoTime()
            mcpPost("notifications/cancelled", null, mapOf("requestId" to id)).statusCode shouldBe 202
            assertEarlyToolError(call.get(7, TimeUnit.SECONDS), id, correlation, "pipeline.execution.aborted")
            (System.nanoTime() - stoppedAt < TimeUnit.SECONDS.toNanos(7)) shouldBe true
            residualWorkers() shouldBe baseline + 1
            activeMcpTests() shouldBe handles
            cancelQueuedTest(worker)
            val queued = worker.submit<Response> { search(session("author")(), LOOKUP_BOARD, """{"search":"Person"}""") }
            awaitSelectorAdmissions(2)
            val busy = search(session("author")(), LOOKUP_BOARD, """{"search":"Person"}""")
            assertSearchRefusal(busy, 429, "saturated", retryAfter = "1")
            leave.countDown()
            queued.get(STREAM_SECONDS, TimeUnit.SECONDS).statusCode shouldBe 200
            awaitSelectorAdmissions(0)
            awaitResidual(baseline)
        } finally {
            leave.countDown()
            worker.shutdownNow()
            Mockito.reset(datasourceRegistry)
        }
    }

    private fun cancelQueuedTest(worker: java.util.concurrent.ExecutorService) {
        val id = UUID.randomUUID().toString()
        val correlation = UUID.randomUUID().toString()
        val call = worker.submit<Response> { mcpTestPost(id, correlation) }
        awaitSelectorAdmissions(2)
        mcpPost("notifications/cancelled", null, mapOf("requestId" to id)).statusCode shouldBe 202
        assertEarlyToolError(call.get(7, TimeUnit.SECONDS), id, correlation, "pipeline.execution.aborted")
        awaitSelectorAdmissions(1)
    }

    private fun holdWorkingRead(
        entered: CountDownLatch,
        leave: CountDownLatch,
    ) {
        val stub =
            Mockito
                .doAnswer { invocation ->
                    entered.countDown()
                    awaitRelease(leave)
                    invocation.callRealMethod()
                }.`when`(dashboards)
        val lens = Class.forName("co.datapipelines.pipeline.ReadLens")
        val everything = Class.forName("co.datapipelines.pipeline.ReadLens\$Everything").getField("INSTANCE").get(null)
        val find = dashboards.javaClass.getMethod("findWorking", UUID::class.java, lens, UUID::class.java)
        find.invoke(stub, UUID.fromString(WORKSPACE_ID), everything, UUID.fromString(LOOKUP_BOARD))
    }

    private fun awaitRelease(leave: CountDownLatch) {
        while (leave.count > 0) {
            try {
                leave.await()
            } catch (_: InterruptedException) {
                // This fixture releases only when the test opens the latch.
            }
        }
    }

    private fun residualWorkers(): Int {
        val type = Class.forName("io.micrometer.core.instrument.MeterRegistry")
        val search =
            type
                .getMethod("get", String::class.java)
                .invoke(application.getBean(type), "datapipelines.dashboard.test.workers.residual")
        val gauge = search.javaClass.getMethod("gauge").invoke(search)
        return (Class.forName("io.micrometer.core.instrument.Gauge").getMethod("value").invoke(gauge) as Number).toInt()
    }

    private fun awaitResidual(expected: Int) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            if (residualWorkers() == expected) return
            Thread.sleep(20)
        }
        residualWorkers() shouldBe expected
    }

    @Test
    @Order(30)
    fun `a working dashboard edit during its lookup trial is visible only to the next test`() {
        val draft = rows("SELECT id::text AS id FROM dashboards WHERE name = '$BOUND_FOLDER/mcp_lookup' AND workspace_id = '$WORKSPACE_ID'")
        val dashboard = draft.single().getValue("id")
        val old = mcpTool("dashboards_get", mapOf("id" to dashboard))
        val worker = Executors.newSingleThreadExecutor()
        try {
            DriverManager.getConnection(source.jdbcUrl, source.username, source.password).use { blocker ->
                blocker.autoCommit = false
                blocker.createStatement().use { it.execute("LOCK TABLE people IN ACCESS EXCLUSIVE MODE") }
                val call =
                    worker.submit<JsonNode> {
                        mcpTool("dashboards_test_run", mapOf("id" to dashboard, "end_user_id" to "alice"))
                    }
                awaitBlockedSearch()
                sql(
                    "UPDATE dashboard_versions SET body_json = " +
                        "jsonb_set(body_json, '{sources,0,pipeline,name}', to_jsonb('$ECHO'::text)), " +
                        "body_hash = repeat('a', 64) WHERE dashboard_id = '$dashboard' AND status = 'DRAFT'",
                )
                blocker.rollback()
                val captured = call.get(STREAM_SECONDS, TimeUnit.SECONDS)
                captured.path("body_hash").asText() shouldBe old.path("body_hash").asText()
                captured.path("version").asInt() shouldBe old.path("version").asInt()
                captured
                    .path("cards")
                    .single()
                    .path("row_count")
                    .asInt() shouldBe 2
            }
            val fresh = mcpTool("dashboards_test_run", mapOf("id" to dashboard, "end_user_id" to "alice"))
            fresh.path("body_hash").asText() shouldBe "a".repeat(64)
            fresh
                .path("cards")
                .single()
                .path("row_count")
                .asInt() shouldBe 1
            val keyedDraft =
                keyed()
                    .contentType(ContentType.JSON)
                    .body(refreshBody("check-version-before-config"))
                    .post("/api/v1/dashboards/$dashboard/runtime/visualizations?version=1")
            keyedDraft.statusCode shouldBe 403
            keyedDraft.jsonPath().getString("error.code") shouldBe "dashboard.key.kind_refused"
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    @Order(31)
    fun `an unavailable lookup refuses search while the released dashboard still runs`() {
        sql(
            "UPDATE template_versions SET status = 'DISCARDED', discarded_at = NOW(), discarded_by = '$SETUP_ID' " +
                "WHERE template_id = (SELECT id FROM templates WHERE workspace_id = '$WORKSPACE_ID' AND name = '$LOOKUP_TEMPLATE')",
        )
        assertSearchRefusal(search(session("author")(), LOOKUP_BOARD, """{"search":"Person"}"""), 409, "dependency_unavailable")
        assertMcpSearchRefusal(LOOKUP_BOARD, "Person", "dependency_unavailable")
        refresh(LOOKUP_BOARD, session("author")(), listOf("bob")).regionCells() shouldBe listOf("south")
    }

    @Test
    @Order(32)
    fun `the served authoring procedure runs a draft picker and card with independent ownership observations`() {
        val procedure = DashboardAuthoringProcedure { tool, args -> mcpTool(tool, args) }
        seedParentProgress()
        val id = procedure.author()
        val witness =
            DashboardJdbcWitness { sql ->
                when {
                    sql.contains("FROM children") -> "value"
                    sql.contains("FROM progress") -> "lesson"
                    else -> null
                }
            }
        witnessDatasource(witness)
        try {
            procedure.testAsParents(id)
            assertParentOwnership(witness.observations())
            assertPickerEdit(id, procedure, witness)
            assertLookupImportEdit(id, procedure, witness)
            val nested = procedure.nested()
            assertSourceEdit(nested, procedure, witness, listOf("addition"), procedure::editChild)
            assertSourceEdit(nested, procedure, witness, listOf("fractions"), procedure::editChildImport)
            assertSourceEdit(nested, procedure, witness, listOf("addition", "fractions"), procedure::editChildSql)
            assertScriptEdit(procedure.scriptPipeline(), procedure, "node_shape.jsonata")
            assertScriptEdit(procedure.scriptedVisualization(), procedure, "visualization_shape.jsonata")
        } finally {
            Mockito.reset(datasourceRegistry)
        }
        val missing =
            mcpPost(
                "tools/call",
                UUID.randomUUID().toString(),
                mapOf("name" to "dashboards_test_run", "arguments" to mapOf("id" to id)),
            )
        val result = mapper.readTree(missing.asString()).path("result")
        result.path("isError").asBoolean() shouldBe true
        mapper
            .readTree(
                result
                    .path("content")
                    .single()
                    .path("text")
                    .asText(),
            ).path("error")
            .path("code")
            .asText() shouldBe
            "dashboard.end_user.missing"
        mcpTool("dashboards_get", mapOf("id" to id)).path("status").asText() shouldBe "DRAFT"
    }

    private fun assertParentOwnership(actual: List<DashboardJdbcWitness.Observation>) {
        val unknown = "p-unassigned-example"
        assertOwnership(
            actual.filter { it.column == "value" },
            mapOf("p-alba" to setOf("c-ada", "c-ami"), "p-basil" to setOf("c-ben"), unknown to emptySet()),
        )
        val cards = actual.filter { it.column == "lesson" }
        cards.size shouldBe 3
        cards.associate { it.binds[2] to (it.binds[1] to it.markers.toSet()) } shouldBe
            mapOf(
                "p-alba" to ("c-ada" to setOf("addition", "fractions")),
                "p-basil" to ("c-ben" to setOf("geometry")),
                unknown to (null to emptySet()),
            )
    }

    private fun seedParentProgress() {
        sourceSql("CREATE TABLE parents (id TEXT PRIMARY KEY, display_name TEXT NOT NULL)")
        sourceSql("CREATE TABLE children (id TEXT PRIMARY KEY, display_name TEXT NOT NULL)")
        sourceSql("CREATE TABLE parent_children (parent_id TEXT REFERENCES parents, child_id TEXT REFERENCES children)")
        sourceSql("CREATE TABLE progress (child_id TEXT REFERENCES children, lesson TEXT NOT NULL, score INTEGER NOT NULL)")
        sourceSql("INSERT INTO parents VALUES ('p-alba', 'Alba Parent'), ('p-basil', 'Basil Parent')")
        sourceSql("INSERT INTO children VALUES ('c-ada', 'Ada'), ('c-ami', 'Ami'), ('c-ben', 'Ben')")
        sourceSql("INSERT INTO parent_children VALUES ('p-alba', 'c-ada'), ('p-alba', 'c-ami'), ('p-basil', 'c-ben')")
        sourceSql(
            "INSERT INTO progress VALUES ('c-ada', 'addition', 80), ('c-ada', 'fractions', 85), " +
                "('c-ami', 'divisions', 90), ('c-ben', 'geometry', 95)",
        )
    }

    private fun assertPickerEdit(
        id: String,
        procedure: DashboardAuthoringProcedure,
        witness: DashboardJdbcWitness,
    ) {
        val before = witness.observations().size
        val worker = Executors.newSingleThreadExecutor()
        try {
            DriverManager.getConnection(source.jdbcUrl, source.username, source.password).use { blocker ->
                blocker.autoCommit = false
                blocker.createStatement().use { it.execute("LOCK TABLE parents IN ACCESS EXCLUSIVE MODE") }
                val call = worker.submit<JsonNode> { procedure.testAlba(id) }
                awaitBlockedSource("parents")
                procedure.editPicker()
                blocker.rollback()
                val captured = call.get(STREAM_SECONDS, TimeUnit.SECONDS)
                captured
                    .path("parameters")
                    .single()
                    .path("error")
                    .path("code")
                    .asText() shouldBe
                    "dashboard.runtime.configuration_stale"
                witness.observations().size shouldBe before
            }
            val fresh = procedure.testAlba(id)
            fresh
                .path("parameters")
                .single()
                .path("option_count")
                .asInt() shouldBe 1
            witness
                .observations()
                .drop(before)
                .single { it.column == "value" }
                .markers shouldBe listOf("c-ada")
        } finally {
            worker.shutdownNow()
        }
    }

    private fun assertLookupImportEdit(
        id: String,
        procedure: DashboardAuthoringProcedure,
        witness: DashboardJdbcWitness,
    ) {
        val before = witness.observations().size
        val worker = Executors.newFixedThreadPool(2)
        val find = mapOf("id" to id, "search" to "Alba")
        try {
            DriverManager.getConnection(source.jdbcUrl, source.username, source.password).use { blocker ->
                blocker.autoCommit = false
                blocker.createStatement().use { it.execute("LOCK TABLE parents IN ACCESS EXCLUSIVE MODE") }
                val occupied = worker.submit<JsonNode> { mcpTool("dashboards_end_users_search", find) }
                awaitBlockedSource("parents")
                val callId = UUID.randomUUID().toString()
                val correlation = UUID.randomUUID().toString()
                val queued =
                    worker.submit<Response> {
                        val args = mapOf("id" to id, "end_user_id" to "p-alba")
                        mcpPost("tools/call", callId, mapOf("name" to "dashboards_test_run", "arguments" to args), correlation)
                    }
                awaitSelectorAdmissions(2)
                procedure.editLookupImport()
                blocker.rollback()
                occupied
                    .get(STREAM_SECONDS, TimeUnit.SECONDS)
                    .path("end_users")
                    .single()
                    .path("value")
                    .asText() shouldBe "p-alba"
                val result = mapper.readTree(queued.get(STREAM_SECONDS, TimeUnit.SECONDS).asString()).path("result")
                result.path("isError").asBoolean() shouldBe true
                val body =
                    mapper.readTree(
                        result
                            .path("content")
                            .single()
                            .path("text")
                            .asText(),
                    )
                body.path("error").path("code").asText() shouldBe "dashboard.runtime.configuration_stale"
                witness.observations().size shouldBe before
            }
            mcpTool("dashboards_end_users_search", find).path("end_users").size() shouldBe 0
        } finally {
            worker.shutdownNow()
        }
    }

    private fun assertSourceEdit(
        id: String,
        procedure: DashboardAuthoringProcedure,
        witness: DashboardJdbcWitness,
        freshMarkers: List<String>,
        edit: () -> Unit,
    ) {
        val before = witness.observations().size
        val worker = Executors.newSingleThreadExecutor()
        try {
            DriverManager.getConnection(source.jdbcUrl, source.username, source.password).use { blocker ->
                blocker.autoCommit = false
                blocker.createStatement().use { it.execute("LOCK TABLE parents IN ACCESS EXCLUSIVE MODE") }
                val call = worker.submit<JsonNode> { procedure.testAlba(id) }
                awaitBlockedSource("parents")
                edit()
                blocker.rollback()
                val captured = call.get(STREAM_SECONDS, TimeUnit.SECONDS)
                val changedEffects =
                    witness
                        .observations()
                        .drop(before)
                        .filter { it.column == "lesson" }
                        .map { it.markers }
                changedEffects shouldBe emptyList<List<String>>()
                captured
                    .path("cards")
                    .single()
                    .path("error")
                    .path("code")
                    .asText() shouldBe "dashboard.runtime.configuration_stale"
            }
            val fresh = procedure.testAlba(id)
            fresh
                .path("cards")
                .single()
                .path("row_count")
                .asInt() shouldBe freshMarkers.size
            witness
                .observations()
                .drop(before)
                .single { it.column == "lesson" }
                .markers shouldBe freshMarkers
        } finally {
            worker.shutdownNow()
        }
    }

    private fun assertScriptEdit(
        id: String,
        procedure: DashboardAuthoringProcedure,
        script: String,
    ) {
        val initial = procedure.testAlba(id)
        initial
            .path("cards")
            .single()
            .path("row_count")
            .asInt() shouldBe 2
        val worker = Executors.newSingleThreadExecutor()
        try {
            DriverManager.getConnection(source.jdbcUrl, source.username, source.password).use { blocker ->
                blocker.autoCommit = false
                blocker.createStatement().use { it.execute("LOCK TABLE parents IN ACCESS EXCLUSIVE MODE") }
                val call = worker.submit<JsonNode> { procedure.testAlba(id) }
                awaitBlockedSource("parents")
                procedure.editScript(script)
                val before = scriptRuns(script)
                blocker.rollback()
                val captured = call.get(STREAM_SECONDS, TimeUnit.SECONDS)
                captured
                    .path("cards")
                    .single()
                    .path("error")
                    .path("code")
                    .asText() shouldBe "dashboard.runtime.configuration_stale"
                scriptRuns(script) shouldBe before
                val fresh = procedure.testAlba(id)
                fresh
                    .path("cards")
                    .single()
                    .path("row_count")
                    .asInt() shouldBe 1
                scriptRuns(script) shouldBe before + 1
            }
        } finally {
            worker.shutdownNow()
        }
    }

    private fun scriptRuns(template: String): Int =
        Mockito.mockingDetails(scriptPool).invocations.count { call ->
            call.method.name == "run" && (call.arguments.getOrNull(1) as? String)?.endsWith("/$template@1") == true
        }

    private fun awaitBlockedSearch() = awaitBlockedSource("people")

    private fun awaitBlockedSource(table: String) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            if (sourceCount(
                    "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() " +
                        "AND wait_event_type = 'Lock' AND query LIKE '%FROM $table%'",
                ) == 1
            ) {
                return
            }
            Thread.sleep(20)
        }
        error("The query never waited on the fixture's $table lock")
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
            val envelope = mapper.readTree(response.asString())
            envelope.path("schema_version").intValue() shouldBe 1
            UUID.fromString(envelope.path("correlation_id").asText()).toString() shouldBe envelope.path("correlation_id").asText()
            val error = envelope.path("error")
            error.path("code").asText() shouldBe "dashboard.end_user_lookup.$suffix"
            error.path("details").properties().associate { it.key to it.value.asText() } shouldBe details
            error.path("message").asText() shouldBe LOOKUP_COPY.getValue(suffix)
            error.path("user_message").asText() shouldBe LOOKUP_COPY.getValue(suffix)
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
        val response = refreshResponse(board, spec, values, body)
        val raw = response.asString()
        withClue(raw.take(EXCERPT)) { response.statusCode shouldBe 200 }
        return Run(refreshId, frames(raw), raw)
    }

    private fun refreshResponse(
        board: String,
        spec: RequestSpecification,
        values: List<String>,
        body: String,
    ): Response =
        values
            .fold(spec) { request, value -> request.header(HEADER, value) }
            .contentType(ContentType.JSON)
            .accept("text/event-stream, application/json")
            .body(body)
            .post("/api/v1/dashboards/$board/runtime/visualizations")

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
        key: E2eAuth.SeededKey = MCP_KEY,
    ): JsonNode {
        val response =
            request()
                .header("DP-API-Key", key.plaintext)
                .contentType(ContentType.JSON)
                .accept("application/json, text/event-stream")
                .body(
                    mapper.writeValueAsString(
                        mapOf(
                            "jsonrpc" to "2.0",
                            "id" to UUID.randomUUID().toString(),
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
            SharedE2e.withHumanDirectory(
                "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) VALUES " +
                    "('$SETUP_ID', 'setup@dpend.test', 'setup', 'test', 'dpend-setup', TRUE, TRUE)",
            ),
        )
        sql("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES ('$WORKSPACE_ID', '$SETUP_ID', 'workspace_admin')")
        USERS.forEach { (role, id) ->
            sql(
                SharedE2e.withHumanDirectory(
                    "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) VALUES " +
                        "('$id', '$role@dpend.test', '$role', 'test', 'dpend-$role', TRUE, ${role == SUPER_ADMIN})",
                ),
            )
            // The super admin holds no membership: the role is the platform's, not the workspace's.
            if (role != SUPER_ADMIN) {
                sql("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES ('$WORKSPACE_ID', '$id', '$role')")
            }
        }
    }

    /** The four key kinds, each with its own service identity — the role walk's seeding shape (keys v2 A13). */
    private fun seedKeys() {
        KEYS.forEach { (key, kind, role) -> seedKey(key, kind, role, WORKSPACE_ID) }
        sql("INSERT INTO workspaces (id, name, display_name) VALUES ('$FOREIGN_WORKSPACE_ID', 'dpend-foreign', 'Foreign workspace')")
        seedKey(MCP_FOREIGN, "mcp", "author", FOREIGN_WORKSPACE_ID)
    }

    private fun seedKey(
        key: E2eAuth.SeededKey,
        kind: String,
        role: String,
        workspaceId: String,
    ) {
        sql(
            "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin, kind) VALUES " +
                "('${key.ownerId}', '${key.id.lowercase()}@keys.invalid', '${key.name}', 'key', '${key.id}', TRUE, FALSE, 'service')",
        )
        sql(
            "INSERT INTO api_keys (id, user_id, created_by, name, key_hash, workspace_id, kind, role) VALUES " +
                "('${key.id}', '${key.ownerId}', '${SETUP_ID}', '${key.name}', '${key.hash}', '$workspaceId', '$kind', '$role')",
        )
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
        releaseTemplateBySql(LOOKUP_TEMPLATE)
        seedBoard(
            LOOKUP_BOARD,
            MINE,
            suffix = "people_board",
            extra = ""","end_user_lookup":{"template":{"id":"$LOOKUP_TEMPLATE","version":1},"datasource":"dpend-src"}""",
            layout = """{"grid":[{"name":"v1","x":0,"y":0,"w":6,"h":4}]}""",
        )
    }

    private fun releaseTemplateBySql(name: String) {
        sql(
            "UPDATE template_versions SET status = 'RELEASED', released_at = NOW(), released_by = '$SETUP_ID' " +
                "WHERE template_id = (SELECT id FROM templates WHERE workspace_id = '$WORKSPACE_ID' AND name = '$name')",
        )
    }

    private fun seedBoard(
        id: String,
        pipeline: String,
        suffix: String = "${pipeline.substringAfterLast('/')}_board",
        extra: String = "",
        layout: String = "{}",
    ) {
        val name = "$BOUND_FOLDER/$suffix"
        val admin = SETUP_ID
        val body =
            """{"display_name":"$name","sources":[{"name":"s1","pipeline":{"name":"$pipeline","version":1},"parameters":{}}],""" +
                """"visualizations":[{"name":"v1","type":"visualization","visualization":{"name":"$VIZ","version":1},""" +
                """"inputs":{"main":{"source":"s1"}}}],"layout":$layout$extra}"""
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

    private fun sourceSql(statement: String) {
        DriverManager.getConnection(source.jdbcUrl, source.username, source.password).use { connection ->
            connection.createStatement().use { it.execute(statement) }
        }
    }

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
        private const val LOOKUP_OBSERVATION_SECONDS = 15L
        private val LOOKUP_COPY =
            mapOf(
                "invalid_request" to "Check the search text or dashboard version.",
                "absent" to "This dashboard version has no end-user lookup.",
                "dependency_unavailable" to "A dependency of this lookup is unavailable.",
                "invalid_row" to "The lookup returned an invalid result.",
                "timeout" to "The lookup timed out.",
                "saturated" to "The lookup is busy. Try again shortly.",
                "query_failed" to "The lookup query could not be completed.",
            )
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
        private const val FOREIGN_WORKSPACE_ID = "e0d00000-0000-0000-0000-000000000002"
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
        private val MCP_SIBLING = E2eAuth.generateKey("dpend-mcp-sibling", ownerId = "e0d30000-0000-0000-0000-000000000005")
        private val MCP_PROMOTER = E2eAuth.generateKey("dpend-mcp-promoter", ownerId = "e0d30000-0000-0000-0000-000000000006")
        private val MCP_FOREIGN = E2eAuth.generateKey("dpend-mcp-foreign", ownerId = "e0d30000-0000-0000-0000-000000000007")
        private val ENDPOINT_KEY = E2eAuth.generateKey("dpend-endpoint", ownerId = "e0d30000-0000-0000-0000-000000000003")
        private val SERVER_KEY = E2eAuth.generateKey("dpend-server", ownerId = "e0d30000-0000-0000-0000-000000000004")

        private val KEYS =
            listOf(
                Triple(DASHBOARD_KEY, "dashboard", "dashboard_viewer"),
                Triple(MCP_KEY, "mcp", "author"),
                Triple(MCP_SIBLING, "mcp", "author"),
                Triple(MCP_PROMOTER, "mcp", "promoter"),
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

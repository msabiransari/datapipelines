package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.integration.E2eSession.asSession
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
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
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.sql.DriverManager
import java.util.UUID

/**
 * **A picker that reads the end user, over the real stack (#1135; design record D16, D17, U7, U9, U11).**
 *
 * A REAL Postgres (metadata + a scratch source holding `kids`: which children each end user may pick), the real HTTP
 * layer, sessions for the five member roles and real keys. Templates and sets are saved through REST (so the save-time
 * rules are the engine's own), released by SQL (nothing releases before the evidence gate), boards seeded by SQL.
 * What ran is read from the database: every selector the engine starts writes a `parameter_evaluation_queries` row, so
 * "no selector ran" is a count of those rows, with a positive control that the same count moves when one does.
 *
 * - **The trusted header reaches the bind** (D3): two end users behind one dashboard key each get their own options.
 * - **The derived fact** (D3, U7): a dashboard whose only reader is its set demands the header (`dashboard.end_user.missing`)
 *   and REST validate reports `reads_end_user`; an undecided set is refused before any selector (409 `undecided`).
 * - **A browser's word** (D2): a selection named `end_user_id` is refused on the parameters and refresh routes before
 *   any selector.
 * - **Roles** (D4): the three surfaces that evaluate a set alone refuse a reader for every role that reaches them; the
 *   roles that do not reach them keep their own denial first.
 * - **Save time and lifecycle** (D1, D2): interpolation and the conditional are refused by the real scanner; the
 *   reserved name is refused at save, release, import and restore without a state change, and a clean set round-trips.
 * - **Inline errors** (record §4.6): a failed picker's driver text and the end user's id never reach an embedded answer.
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
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
@Suppress("LargeClass", "TooManyFunctions") // one walk over one fixture, as the sibling E2Es are
class DashboardPickerEndUserE2eTest {
    @LocalServerPort
    private var port: Int = 0

    private val mapper = ObjectMapper()

    @Test
    @Order(1)
    fun `fixture - kids, the five roles and the keys, four picker templates, four sets, four boards`() {
        seedSource()
        seedPeople()
        seedKeys()
        registerDatasource()
        TEMPLATES.forEach { (id, body) -> createTemplate(id, body) }
        TEMPLATES.keys.forEach(::releaseTemplateBySql)
        createPipelineAndViz()
        SETS.forEach { (name, template) -> createSet(name, listOf(picker("child", template))) }
        SETS.keys.forEach(::releaseSetBySql)
        // The undecided set: a stored version written before the name was reserved (no API can write it now).
        sql(
            "UPDATE parameter_set_versions SET body_json = jsonb_set(body_json, '{parameters}', body_json->'parameters' || " +
                "'[{\"name\":\"end_user_id\",\"label\":\"Old\",\"type\":\"STRING\",\"kind\":\"INPUT\"}]'::jsonb) " +
                "WHERE version = 1 AND parameter_set_id = ${setIdSql(LEGACY_SET)}",
        )
        BOARDS.forEach { (id, set) -> seedBoard(id, set) }
        bindKey()
    }

    // ------------------------------------------------------------------------- the trusted header reaches the bind

    @Test
    @Order(2)
    fun `the trusted header reaches the bind - each end user behind one key gets only their own options`() {
        val before = queriesOf(READER_SET)
        mapOf("alice" to listOf("k-a1", "k-a2"), "bob" to listOf("k-b1")).forEach { (who, own) ->
            val answer = parameters(READER_BOARD, keyed(), listOf(who))
            withClue("$who: ${answer.asString().take(EXCERPT)}") { answer.statusCode shouldBe 200 }
            optionsOf(answer) shouldBe own
        }
        // Positive control for every zero below: each evaluation started its selector.
        queriesOf(READER_SET) shouldBe before + 2
    }

    @Test
    @Order(3)
    fun `the refresh evaluates with the same id - the chosen child is the end user's own`() {
        val run = refresh(READER_BOARD, keyed(), listOf("bob"), selections = """{"child":"k-b1"}""")
        withClue(run.take(EXCERPT)) { run shouldContain "event:refresh_completed" }
        // Another end user's child is not among bob's options: the walk drops it (P26), never offers or keeps it.
        val dropped = send(PARAMETERS, READER_BOARD, keyed(), listOf("bob"), selections = """{"child":"k-a1"}""")
        withClue(dropped.asString().take(EXCERPT)) {
            dropped.statusCode shouldBe 200
            val state = mapper.readTree(dropped.asString()).at("/data/parameters/0/state")
            state["reset"].asBoolean() shouldBe true
            state["value"].asText() shouldBe "k-b1"
            dropped.asString() shouldNotContain "k-a1"
        }
    }

    // ------------------------------------------------------------------------- the derived fact

    @Test
    @Order(4)
    fun `the derived fact - a board whose only reader is its set demands the header, a plain set's board does not`() {
        val before = queriesOf(READER_SET)
        listOf(PARAMETERS, REFRESH).forEach { route ->
            val missing = send(route, READER_BOARD, keyed(), emptyList())
            withClue("$route ${missing.asString().take(EXCERPT)}") {
                missing.statusCode shouldBe 400
                missing.jsonPath().getString("error.code") shouldBe "dashboard.end_user.missing"
            }
            // A session has no end user: the board cannot show it data either.
            val session = send(route, READER_BOARD, session("viewer")(), emptyList())
            withClue("$route session ${session.asString().take(EXCERPT)}") {
                session.jsonPath().getString("error.code") shouldBe "dashboard.end_user.missing"
            }
        }
        queriesOf(READER_SET) shouldBe before
        val plain = parameters(PLAIN_BOARD, keyed(), emptyList())
        withClue(plain.asString().take(EXCERPT)) { plain.statusCode shouldBe 200 }
        mapOf(READER_BOARD to true, PLAIN_BOARD to false).forEach { (board, reads) ->
            val validated = session("author")().post("/api/v1/dashboards/$board/validate")
            withClue(validated.asString().take(EXCERPT)) { validated.statusCode shouldBe 200 }
            validated.jsonPath().getBoolean("data.reads_end_user") shouldBe reads
        }
    }

    @Test
    @Order(5)
    fun `an undecided set demands the header and is refused 409 before any selector, on both routes`() {
        val before = queriesOf(LEGACY_SET)
        listOf(PARAMETERS, REFRESH).forEach { route ->
            withClue("$route without the header") {
                send(route, LEGACY_BOARD, keyed(), emptyList()).jsonPath().getString("error.code") shouldBe "dashboard.end_user.missing"
            }
            val refused = send(route, LEGACY_BOARD, keyed(), listOf("alice"))
            withClue("$route ${refused.asString().take(EXCERPT)}") {
                refused.statusCode shouldBe 409
                refused.jsonPath().getString("error.code") shouldBe END_USER_REQUIRED
                refused.jsonPath().getString("error.details.reason") shouldBe "undecided"
                refused.asString() shouldNotContain "alice"
            }
        }
        queriesOf(LEGACY_SET) shouldBe before
    }

    // ------------------------------------------------------------------------- a browser's word

    @Test
    @Order(6)
    fun `a selection named end_user_id is refused on the parameters and refresh routes - zero selector calls`() {
        val before = queriesOf(READER_SET)
        listOf(PARAMETERS, REFRESH).forEach { route ->
            val refused = send(route, READER_BOARD, keyed(), listOf("alice"), selections = """{"end_user_id":"bob"}""")
            withClue("$route ${refused.asString().take(EXCERPT)}") {
                refused.statusCode shouldBe 400
                refused.jsonPath().getString("error.code") shouldBe "parameter.evaluate.unknown_parameter"
                refused.jsonPath().getList<String>("error.details.unknown") shouldBe listOf("end_user_id")
            }
        }
        queriesOf(READER_SET) shouldBe before
    }

    // ------------------------------------------------------------------------- roles (D4)

    @Test
    @Order(7)
    fun `roles - the three surfaces that evaluate a set alone refuse a reader for every role that reaches them`() {
        val setId = setId(READER_SET)
        val before = evaluationsOf(READER_SET) to queriesOf(READER_SET)
        val seen = mutableListOf<String>()
        val wrong = mutableListOf<String>()
        surfaceCallers().forEach { (label, call, expected) ->
            val got = call(setId)
            seen += label
            if (got != expected) wrong += "$label: expected <$expected> but was <$got>"
        }
        // Non-vacuity: REST and the stream × five roles, MCP × three key roles.
        seen.size shouldBe ROLES.size * 2 + MCP_ROLES.size
        withClue(wrong.joinToString("\n")) { wrong shouldBe emptyList<String>() }
        withClue("no evaluation started and the datasource saw no statement") {
            (evaluationsOf(READER_SET) to queriesOf(READER_SET)) shouldBe before
        }
        // A set that does not read the end user still evaluates on the same surface.
        val plain =
            session("viewer")()
                .contentType(ContentType.JSON)
                .body("""{"selections":{}}""")
                .post("/api/v1/parameter-sets/${setId(PLAIN_SET)}/evaluate")
        withClue(plain.asString().take(EXCERPT)) { plain.statusCode shouldBe 200 }
    }

    // ------------------------------------------------------------------------- save time and lifecycle

    @Test
    @Order(8)
    fun `save time - interpolating end_user_id or testing it is refused by the real scanner, the reserved name too`() {
        createTemplate(
            INTERPOLATES,
            "SELECT child AS value, child AS display_value, FALSE AS is_default FROM kids " +
                "WHERE parent = '\${end_user_id}' ORDER BY 1",
        )
        createTemplate(
            GUARDS,
            "SELECT child AS value, child AS display_value, FALSE AS is_default FROM kids " +
                "<#if end_user_id??>WHERE parent = :end_user_id</#if> ORDER BY 1",
        )
        listOf(INTERPOLATES, GUARDS).forEach { template ->
            val refused =
                postSet("dpick/sets/refused_${template.substringAfterLast('/').substringBefore('.')}", listOf(picker("c", template)))
            withClue("$template ${refused.asString().take(EXCERPT)}") {
                refused.statusCode shouldBe 400
                failureCodes(refused) shouldBe listOf("template.validation.parameter_interpolated")
                refused.asString() shouldContain "the end user's id is a VALUE"
            }
        }
        val reserved = postSet("dpick/sets/reserved", listOf(input(END_USER_ID)))
        withClue(reserved.asString().take(EXCERPT)) {
            reserved.statusCode shouldBe 400
            failureCodes(reserved) shouldBe listOf("parameter.validation.name_reserved")
        }
    }

    @Test
    @Order(9)
    fun `lifecycle - release, import and restore refuse the reserved name without a state change, a clean set round-trips`() {
        // Release: a draft written before the name was reserved.
        createSet(LIFECYCLE_SET, listOf(input("region")))
        val id = setId(LIFECYCLE_SET)
        sql(
            "UPDATE parameter_set_versions SET body_json = jsonb_set(body_json, '{parameters}', body_json->'parameters' || " +
                "'[{\"name\":\"end_user_id\",\"label\":\"Old\",\"type\":\"STRING\",\"kind\":\"INPUT\"}]'::jsonb) " +
                "WHERE version = 1 AND parameter_set_id = '$id'",
        )
        // The stored hash predates the edit; the server names the current one (the client's rebase), then judges the body.
        val stale = admin().header("If-Match", "stale").post("/api/v1/parameter-sets/$id/release")
        val current = stale.jsonPath().getString("error.details.current_body_hash")
        val released = admin().header("If-Match", current).post("/api/v1/parameter-sets/$id/release")
        withClue(released.asString().take(EXCERPT)) {
            released.statusCode shouldBe 400
            failureCodes(released) shouldBe listOf("parameter.validation.name_reserved")
        }
        status(id, 1) shouldBe "DRAFT"

        // Restore: the same stored body, DISCARDED, is not restored.
        sql(
            "UPDATE parameter_set_versions SET status = 'DISCARDED', released_at = NOW(), released_by = '$SETUP_ID', " +
                "discarded_at = NOW(), discarded_by = '$SETUP_ID' WHERE parameter_set_id = '$id'",
        )
        val restored = admin().post("/api/v1/parameter-sets/$id/versions/1/restore")
        withClue(restored.asString().take(EXCERPT)) {
            restored.statusCode shouldBe 400
            failureCodes(restored) shouldBe listOf("parameter.validation.name_reserved")
        }
        status(id, 1) shouldBe "DISCARDED"

        // Import: a clean export round-trips; the same document carrying the reserved name is refused, nothing written.
        val exported = admin().get("/api/v1/parameter-sets/${setId(PLAIN_SET)}/export")
        withClue(exported.asString().take(EXCERPT)) { exported.statusCode shouldBe 200 }
        val bundle = mapper.readTree(exported.asString())["data"] as ObjectNode
        val versionsBefore = count("SELECT COUNT(*) FROM parameter_set_versions")
        val bent = bundle.deepCopy()
        val parameters = bent.findParent("parameters")["parameters"] as com.fasterxml.jackson.databind.node.ArrayNode
        parameters.add(mapper.readTree(mapper.writeValueAsString(input(END_USER_ID))))
        val refused = admin().contentType(ContentType.JSON).body(mapper.writeValueAsString(bent)).post("/api/v1/parameter-sets/import")
        withClue(refused.asString().take(EXCERPT)) {
            refused.statusCode shouldBe 400
            failureCodes(refused) shouldContainCode "parameter.validation.name_reserved"
        }
        count("SELECT COUNT(*) FROM parameter_set_versions") shouldBe versionsBefore
        val clean = admin().contentType(ContentType.JSON).body(mapper.writeValueAsString(bundle)).post("/api/v1/parameter-sets/import")
        withClue(clean.asString().take(EXCERPT)) { clean.statusCode shouldBe 200 }
    }

    // ------------------------------------------------------------------------- inline errors (record §4.6)

    @Test
    @Order(10)
    fun `inline errors - a failed picker's driver text and the end user's id never reach an embedded answer`() {
        val answer = parameters(FAILS_BOARD, keyed(), listOf(IDENTITY_MARKER))
        withClue(answer.asString().take(EXCERPT)) { answer.statusCode shouldBe 200 }
        val errors = mapper.readTree(answer.asString()).at("/data/parameters/0/state/errors")
        withClue(errors.toString()) {
            errors.size() shouldBe 1
            errors[0].fieldNames().asSequence().toSet() shouldBe setOf("code", "message", "details")
            errors[0]["code"].asText().isNotBlank() shouldBe true
            errors[0]["message"].asText() shouldBe FALLBACK_SENTENCE
        }
        answer.asString() shouldNotContain DRIVER_MARKER
        answer.asString() shouldNotContain IDENTITY_MARKER
        // Control: the same statement with the same bound value, run on the source directly — the driver's own text
        // carries BOTH markers, so their absence above is the projection's doing, not a quiet driver.
        val driverText =
            DriverManager.getConnection(source.jdbcUrl, source.username, source.password).use { connection ->
                val statement = TEMPLATES.getValue(FAILS).replace(":end_user_id", "?")
                runCatching {
                    connection.prepareStatement(statement).use { prepared ->
                        prepared.setString(1, IDENTITY_MARKER)
                        prepared.setString(2, IDENTITY_MARKER)
                        prepared.executeQuery().use { it.next() }
                    }
                }.exceptionOrNull()?.message.orEmpty()
            }
        withClue(driverText) {
            driverText shouldContain DRIVER_MARKER
            driverText shouldContain IDENTITY_MARKER
        }
        // The same failure, seen by the set's own members on its own evaluate, keeps the engine's diagnostics: the
        // driver's text proves the selector really failed with both markers in it.
        val code = errors[0]["code"].asText()
        val history =
            rows(
                "SELECT q.error_code FROM parameter_evaluation_queries q JOIN parameter_evaluations e ON e.id = q.evaluation_id " +
                    "WHERE e.parameter_set_id = ${setIdSql(FAILS_SET)} ORDER BY q.started_at DESC LIMIT 1",
            ).single()
        history.getValue("error_code") shouldBe code
    }

    @Test
    @Order(11)
    fun `MCP separates picker execution failures from refused selections`() {
        createTemplate(
            TEST_LOOKUP,
            "SELECT DISTINCT parent AS value, parent AS display_value FROM kids " +
                "WHERE strpos(parent, :search) > 0 ORDER BY parent",
        )
        releaseTemplateBySql(TEST_LOOKUP)
        addTestLookup(READER_BOARD)
        addTestLookup(FAILS_BOARD)
        val good = dashboardTest(READER_BOARD, "alice")
        good.path("isError").asBoolean() shouldBe false
        val picker = unpack(good).path("parameters").single()
        picker.path("state").asText() shouldBe "ok"
        picker.path("option_count").asInt() shouldBe 2
        picker.path("selected_count").asInt() shouldBe 1
        picker.toString() shouldNotContain "k-a1"
        val before = queriesOf(READER_SET)
        val refused = dashboardTest(READER_BOARD, "alice", mapOf("end_user_id" to "bob"))
        refused.path("isError").asBoolean() shouldBe true
        unpack(refused).path("error").path("code").asText() shouldBe "parameter.evaluate.unknown_parameter"
        queriesOf(READER_SET) shouldBe before
        val failed = unpack(dashboardTest(FAILS_BOARD, IDENTITY_MARKER))
        failed.path("valid").asBoolean() shouldBe true
        failed.path("state").asText() shouldBe "failed"
        failed.path("refresh_id").isNull shouldBe true
        val error = failed.path("parameters").single().path("error")
        error.path("code").asText().isNotBlank() shouldBe true
        failed.path("cards").single().path("error") shouldBe error
        failed.toString() shouldNotContain DRIVER_MARKER
        failed.toString() shouldNotContain IDENTITY_MARKER
    }

    private fun dashboardTest(
        id: String,
        endUserId: String,
        selections: Map<String, String> = emptyMap(),
    ): JsonNode {
        val arguments = mapOf("id" to id, "end_user_id" to endUserId, "selections" to selections)
        val body =
            mapOf(
                "jsonrpc" to "2.0",
                "id" to UUID.randomUUID().toString(),
                "method" to "tools/call",
                "params" to mapOf("name" to "dashboards_test_run", "arguments" to arguments),
            )
        val response =
            request()
                .header("DP-API-Key", MCP_AUTHOR.plaintext)
                .accept("application/json, text/event-stream")
                .contentType(ContentType.JSON)
                .body(mapper.writeValueAsString(body))
                .post("/mcp")
        withClue(response.asString().take(EXCERPT)) { response.statusCode shouldBe 200 }
        return mapper.readTree(response.asString()).path("result")
    }

    private fun unpack(result: JsonNode): JsonNode =
        mapper.readTree(
            result
                .path("content")
                .single()
                .path("text")
                .asText(),
        )

    private fun addTestLookup(id: String) {
        val layout = """{"grid":[{"name":"v1","x":0,"y":0,"w":6,"h":4}]}"""
        val lookup = """{"template":{"id":"$TEST_LOOKUP","version":1},"datasource":"$DATASOURCE"}"""
        sql(
            "UPDATE dashboard_versions SET body_json = jsonb_set(jsonb_set(body_json, '{layout}', '$layout'::jsonb)," +
                " '{end_user_lookup}', '$lookup'::jsonb) WHERE dashboard_id = '$id'",
        )
    }

    // ------------------------------------------------------------------------- harness

    /** One surface call per reaching (and one non-reaching) role, as `status code reason`. */
    private fun surfaceCallers(): List<Triple<String, (String) -> String, String>> {
        val refused = "409 $END_USER_REQUIRED reads_end_user"
        val promoterDenied = "403 auth.role_required -"
        val rest =
            ROLES.map { role ->
                Triple<String, (String) -> String, String>("REST evaluate $role", { id ->
                    outcome(
                        session(
                            role,
                        )().contentType(ContentType.JSON).body("""{"selections":{}}""").post("/api/v1/parameter-sets/$id/evaluate"),
                    )
                }, if (role == "promoter") promoterDenied else refused)
            }
        val stream =
            ROLES.map { role ->
                Triple<String, (String) -> String, String>("stream $role", { id ->
                    val body =
                        """{"version":1,"selections":{},"evaluation_id":"${UUID.randomUUID()}","instance_id":"${UUID.randomUUID()}"}"""
                    outcome(
                        session(role)()
                            .contentType(ContentType.JSON)
                            .accept("text/event-stream, application/json")
                            .body(body)
                            .post("/api/v1/parameter-sets/$id/evaluations"),
                    )
                }, if (role == "promoter") promoterDenied else refused)
            }
        val mcp =
            MCP_ROLES.map { (key, role) ->
                Triple<String, (String) -> String, String>(
                    "MCP $role",
                    { id -> mcpOutcome(key, id) },
                    if (role ==
                        "promoter"
                    ) {
                        "error mcp"
                    } else {
                        "error $END_USER_REQUIRED"
                    },
                )
            }
        return rest + stream + mcp
    }

    private fun outcome(response: Response): String {
        val json = runCatching { response.jsonPath() }.getOrNull()
        val code = json?.let { runCatching { it.getString("error.code") }.getOrNull() } ?: "-"
        val reason = json?.let { runCatching { it.getString("error.details.reason") }.getOrNull() } ?: "-"
        return "${response.statusCode} $code $reason"
    }

    /** The MCP evaluate tool's answer: `error <code>` for a tool error naming the refusal, `error mcp` for another refusal. */
    private fun mcpOutcome(
        key: E2eAuth.SeededKey,
        id: String,
    ): String {
        val response =
            request()
                .header("DP-API-Key", key.plaintext)
                .contentType(ContentType.JSON)
                .accept("application/json, text/event-stream")
                .body(
                    mapper.writeValueAsString(
                        mapOf(
                            "jsonrpc" to "2.0",
                            "id" to 1,
                            "method" to "tools/call",
                            "params" to mapOf("name" to "parameter_sets_evaluate", "arguments" to mapOf("id" to id)),
                        ),
                    ),
                ).post("/mcp")
        val text = response.asString()
        return when {
            END_USER_REQUIRED in text -> "error $END_USER_REQUIRED"
            "\"error\"" in text || "\"isError\":true" in text -> "error mcp"
            else -> "${response.statusCode} ${text.take(EXCERPT)}"
        }
    }

    private fun parameters(
        board: String,
        spec: RequestSpecification,
        values: List<String>,
    ): Response = send(PARAMETERS, board, spec, values)

    private fun send(
        route: String,
        board: String,
        spec: RequestSpecification,
        values: List<String>,
        selections: String = "{}",
    ): Response {
        val cid = configurationId(board)
        val body =
            if (route == PARAMETERS) {
                """{"configuration_id": "$cid", "instance_id": "${UUID.randomUUID()}", "selections": $selections, "intent": "bootstrap"}"""
            } else {
                refreshBody(cid, selections)
            }
        return values
            .fold(spec) { request, value -> request.header(HEADER, value) }
            .contentType(ContentType.JSON)
            .accept("text/event-stream, application/json")
            .body(body)
            .post("/api/v1/dashboards/$board/runtime/$route")
    }

    private fun refreshResponse(
        board: String,
        spec: RequestSpecification,
        values: List<String>,
        selections: String,
    ): Response = send(REFRESH, board, spec, values, selections)

    private fun refresh(
        board: String,
        spec: RequestSpecification,
        values: List<String>,
        selections: String,
    ): String {
        val response = refreshResponse(board, spec, values, selections)
        withClue(response.asString().take(EXCERPT)) { response.statusCode shouldBe 200 }
        return response.asString()
    }

    private fun refreshBody(
        cid: String,
        selections: String,
    ): String =
        """{"refresh_id": "${UUID.randomUUID()}", "instance_id": "${UUID.randomUUID()}", "configuration_id": "$cid", """ +
            """"scope": "all", "selections": $selections, "parameter_revision": 1, "targets": []}"""

    private fun configurationId(board: String): String {
        val config = keyed().get("/api/v1/dashboards/$board/runtime/config")
        withClue(config.asString().take(EXCERPT)) { config.statusCode shouldBe 200 }
        return config.jsonPath().getString("data.configuration_id")
    }

    private fun optionsOf(answer: Response): List<String> =
        mapper.readTree(answer.asString()).at("/data/parameters/0/state/options").map { it["value"].asText() }

    private fun failureCodes(response: Response): List<String> {
        val error = mapper.readTree(response.asString()).path("error")
        val failures = error.path("details").path("failures")
        return if (failures.isArray &&
            failures.size() > 0
        ) {
            failures.map { it.path("code").asText() }
        } else {
            listOf(error.path("code").asText())
        }
    }

    private infix fun List<String>.shouldContainCode(code: String) = withClue("$this") { (code in this) shouldBe true }

    private fun picker(
        name: String,
        template: String,
    ): Map<String, Any?> =
        mapOf(
            "name" to name,
            "label" to name,
            "type" to "STRING",
            "kind" to "SELECT",
            "cardinality" to "SINGLE",
            "source" to mapOf("template" to mapOf("id" to template, "version" to 1), "datasource" to DATASOURCE),
        )

    private fun input(name: String): Map<String, Any?> = mapOf("name" to name, "label" to name, "type" to "STRING", "kind" to "INPUT")

    private fun request(): RequestSpecification = RestAssured.given().port(port)

    private fun keyed(): RequestSpecification = request().header("DP-API-Key", DASHBOARD_KEY.plaintext)

    private fun session(role: String): () -> RequestSpecification =
        { request().asSession(E2eSession.jwt(E2E_SECRET, USERS.getValue(role), "$role@dpick.test", WORKSPACE)) }

    private fun admin(): RequestSpecification = request().asSession(E2eSession.jwt(E2E_SECRET, SETUP_ID, "setup@dpick.test", WORKSPACE))

    // ------------------------------------------------------------------------- reading what ran

    private fun setIdSql(name: String) = "(SELECT id FROM parameter_sets WHERE name = '$name' AND workspace_id = '$WORKSPACE_ID')"

    private fun setId(name: String): String =
        rows("SELECT id::text AS i FROM parameter_sets WHERE name = '$name' AND workspace_id = '$WORKSPACE_ID'").single().getValue("i")

    private fun status(
        id: String,
        version: Int,
    ): String =
        rows("SELECT status FROM parameter_set_versions WHERE parameter_set_id = '$id' AND version = $version").single().getValue("status")

    /** Every selector the engine started for [set]'s evaluations — one row per query. */
    private fun queriesOf(set: String): Int =
        count(
            "SELECT COUNT(*) FROM parameter_evaluation_queries q JOIN parameter_evaluations e ON e.id = q.evaluation_id " +
                "WHERE e.parameter_set_id = ${setIdSql(set)}",
        )

    private fun evaluationsOf(set: String): Int =
        count("SELECT COUNT(*) FROM parameter_evaluations WHERE parameter_set_id = ${setIdSql(set)}")

    // ------------------------------------------------------------------------- seeding

    private fun seedSource() {
        DriverManager.getConnection(source.jdbcUrl, source.username, source.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("CREATE TABLE kids (parent TEXT NOT NULL, child TEXT NOT NULL)")
                statement.execute("INSERT INTO kids VALUES ('alice', 'k-a1'), ('alice', 'k-a2'), ('bob', 'k-b1')")
            }
        }
    }

    private fun seedPeople() {
        sql("INSERT INTO workspaces (id, name, display_name) VALUES ('$WORKSPACE_ID', '$WORKSPACE', 'Pickers')")
        sql(
            "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) VALUES " +
                "('$SETUP_ID', 'setup@dpick.test', 'setup', 'test', 'dpick-setup', TRUE, TRUE)",
        )
        sql("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES ('$WORKSPACE_ID', '$SETUP_ID', 'workspace_admin')")
        USERS.forEach { (role, id) ->
            sql(
                "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) VALUES " +
                    "('$id', '$role@dpick.test', '$role', 'test', 'dpick-$role', TRUE, ${role == SUPER_ADMIN})",
            )
            if (role != SUPER_ADMIN) {
                sql("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES ('$WORKSPACE_ID', '$id', '$role')")
            }
        }
    }

    private fun seedKeys() {
        KEYS.forEach { (key, kind, role) ->
            sql(
                "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin, kind) VALUES " +
                    "('${key.ownerId}', '${key.id.lowercase()}@keys.invalid', '${key.name}', 'key', '${key.id}', TRUE, FALSE, 'service')",
            )
            sql(
                "INSERT INTO api_keys (id, user_id, created_by, name, key_hash, workspace_id, kind, role) VALUES " +
                    "('${key.id}', '${key.ownerId}', '$SETUP_ID', '${key.name}', '${key.hash}', '$WORKSPACE_ID', '$kind', '$role')",
            )
        }
    }

    private fun registerDatasource() {
        val created =
            admin()
                .contentType(ContentType.JSON)
                .body(
                    """{"name":"$DATASOURCE","display_name":"Pickers source","dialect":"POSTGRES","jdbc_url":"${source.jdbcUrl}",""" +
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

    private fun releaseTemplateBySql(name: String) =
        sql(
            "UPDATE template_versions SET status = 'RELEASED', released_at = NOW(), released_by = '$SETUP_ID' " +
                "WHERE version = 1 AND template_id = (SELECT id FROM templates WHERE workspace_id = '$WORKSPACE_ID' AND name = '$name')",
        )

    /** One plain pipeline and one table visualization: the boards' card, which reads no end user. */
    private fun createPipelineAndViz() {
        createTemplate(PLAIN_TEMPLATE, "SELECT 'everyone' AS who")
        releaseTemplateBySql(PLAIN_TEMPLATE)
        val node =
            mapOf(
                "id" to "read",
                "description" to "a constant row",
                "type" to "DQL",
                "source" to DATASOURCE,
                "template" to mapOf("id" to PLAIN_TEMPLATE, "version" to 1),
                "output" to mapOf("target" to "caller"),
                "depends_on" to emptyList<String>(),
            )
        val body =
            mapOf(
                "schema_version" to 1,
                "name" to PIPELINE,
                "display_name" to PIPELINE,
                "description" to "picker E2E card",
                "parameters" to emptyMap<String, Any>(),
                "nodes" to listOf(node),
            )
        val response = admin().contentType(ContentType.JSON).body(mapper.writeValueAsString(body)).post("/api/v1/pipelines")
        withClue(response.asString().take(EXCERPT)) { response.statusCode shouldBe 201 }
        sql(
            "UPDATE pipeline_versions SET status = 'RELEASED', released_at = NOW(), released_by = '$SETUP_ID' WHERE version = 1 " +
                "AND pipeline_id = (SELECT id FROM pipelines WHERE name = '$PIPELINE' AND workspace_id = '$WORKSPACE_ID')",
        )
        sql("UPDATE pipelines SET current_version = 1 WHERE name = '$PIPELINE' AND workspace_id = '$WORKSPACE_ID'")
        val viz =
            """{"display_name":"Who","renderer":{"kind":"table","version":"1"},"inputs":{"main":{"columns":[""" +
                """{"name":"who","type":"STRING","nullable":false}]}},"config":{},"bindings":{"cells.who":"who"}}"""
        val id = UUID.randomUUID().toString()
        sql(
            "INSERT INTO visualizations (id, workspace_id, name, display_name, description, current_version, created_by) " +
                "VALUES ('$id', '$WORKSPACE_ID', '$VIZ', '$VIZ', '', 1, '$SETUP_ID')",
        )
        sql(
            "INSERT INTO visualization_versions (visualization_id, version, body_json, status, body_hash, released_at, released_by, " +
                "created_by) VALUES ('$id', 1, '$viz'::jsonb, 'RELEASED', 'seeded-$id', NOW(), '$SETUP_ID', '$SETUP_ID')",
        )
    }

    private fun postSet(
        name: String,
        parameters: List<Map<String, Any?>>,
    ): Response {
        val body = mapper.writeValueAsString(mapOf("name" to name, "display_name" to name, "description" to "", "parameters" to parameters))
        return admin().contentType(ContentType.JSON).body(body).post("/api/v1/parameter-sets")
    }

    private fun createSet(
        name: String,
        parameters: List<Map<String, Any?>>,
    ) {
        val created = postSet(name, parameters)
        withClue("set $name: ${created.asString().take(EXCERPT)}") { created.statusCode shouldBe 201 }
    }

    private fun releaseSetBySql(name: String) {
        sql(
            "UPDATE parameter_set_versions SET status = 'RELEASED', released_at = NOW(), released_by = '$SETUP_ID' " +
                "WHERE version = 1 AND parameter_set_id = ${setIdSql(name)}",
        )
        sql("UPDATE parameter_sets SET current_version = 1 WHERE name = '$name' AND workspace_id = '$WORKSPACE_ID'")
    }

    private fun seedBoard(
        id: String,
        set: String,
    ) {
        val name = "$BOUND_FOLDER/${set.substringAfterLast('/')}_board"
        val body =
            """{"display_name":"$name","parameter_set":{"name":"$set","version":1},""" +
                """"sources":[{"name":"s1","pipeline":{"name":"$PIPELINE","version":1},"parameters":{}}],""" +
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

    private fun count(query: String): Int = rows(query.replace("COUNT(*)", "COUNT(*) AS n")).single().getValue("n").toInt()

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
    private val source = SharedE2e.scratchDatabase("dpick_source")

    companion object {
        private const val EXCERPT = 600
        private const val HEADER = "DP-End-User-Id"
        private const val END_USER_ID = "end_user_id"
        private const val PARAMETERS = "parameters"
        private const val REFRESH = "visualizations"
        private const val END_USER_REQUIRED = "parameter.evaluate.end_user_required"
        private const val FALLBACK_SENTENCE =
            "This choice couldn't be loaded. Try again; if it keeps happening, tell the application's team."
        private const val DRIVER_MARKER = "DRIVER-MARK-5e1"
        private const val IDENTITY_MARKER = "IDENTITY-MARK-9c7"

        private const val WORKSPACE = "dpick"
        private const val WORKSPACE_ID = "e1350000-0000-0000-0000-000000000001"
        private const val DATASOURCE = "dpick-src"
        private const val VIZ = "dpick/charts/who"
        private const val PIPELINE = "dpick/pipelines/plain"
        private const val PLAIN_TEMPLATE = "dpick/templates/plain.sql"
        private const val BOUND_FOLDER = "dpick/boards"
        private const val SUPER_ADMIN = "super_admin"
        private const val SETUP_ID = "e1351000-0000-0000-0000-000000000009"

        private const val TEST_LOOKUP = "dpick/templates/test_lookup.sql"
        private const val MY_CHILDREN = "dpick/templates/my_children.sql"
        private const val FAILS = "dpick/templates/fails.sql"
        private const val REGIONS = "dpick/templates/regions.sql"
        private const val INTERPOLATES = "dpick/templates/interpolates.sql"
        private const val GUARDS = "dpick/templates/guards.sql"

        private const val READER_SET = "dpick/sets/children"
        private const val FAILS_SET = "dpick/sets/fails"
        private const val PLAIN_SET = "dpick/sets/regions"
        private const val LEGACY_SET = "dpick/sets/legacy"
        private const val LIFECYCLE_SET = "dpick/sets/lifecycle"

        private const val READER_BOARD = "e1352000-0000-0000-0000-000000000001"
        private const val FAILS_BOARD = "e1352000-0000-0000-0000-000000000002"
        private const val PLAIN_BOARD = "e1352000-0000-0000-0000-000000000003"
        private const val LEGACY_BOARD = "e1352000-0000-0000-0000-000000000004"

        private val TEMPLATES =
            mapOf(
                MY_CHILDREN to
                    "SELECT child AS value, child AS display_value, FALSE AS is_default FROM kids WHERE parent = :end_user_id ORDER BY 1",
                // The save-time trial run binds the STRING sample and passes; any real end user fails the cast, and the
                // driver's message quotes the value it could not cast: the end user's id beside the driver marker.
                FAILS to
                    "SELECT CASE WHEN CAST(:end_user_id AS TEXT) = 'sample' THEN 'ok' " +
                    "ELSE CAST(CAST(CAST(:end_user_id AS TEXT) || '-$DRIVER_MARKER' AS INTEGER) AS TEXT) END AS value, " +
                    "'x' AS display_value, FALSE AS is_default ORDER BY 1",
                REGIONS to "SELECT 'north' AS value, 'North' AS display_value, FALSE AS is_default ORDER BY 1",
            )

        private val SETS = mapOf(READER_SET to MY_CHILDREN, FAILS_SET to FAILS, PLAIN_SET to REGIONS, LEGACY_SET to REGIONS)
        private val BOARDS =
            mapOf(
                READER_BOARD to READER_SET,
                FAILS_BOARD to FAILS_SET,
                PLAIN_BOARD to PLAIN_SET,
                LEGACY_BOARD to LEGACY_SET,
            )

        private val ROLES = listOf("viewer", "author", "promoter", "workspace_admin", SUPER_ADMIN)
        private val USERS = ROLES.withIndex().associate { (i, role) -> role to "e1351000-0000-0000-0000-00000000000${i + 1}" }

        private val DASHBOARD_KEY = E2eAuth.generateKey("dpick-dashboard", ownerId = "e1353000-0000-0000-0000-000000000001")
        private val MCP_AUTHOR = E2eAuth.generateKey("dpick-mcp-author", ownerId = "e1353000-0000-0000-0000-000000000002")
        private val MCP_ADMIN = E2eAuth.generateKey("dpick-mcp-admin", ownerId = "e1353000-0000-0000-0000-000000000003")
        private val MCP_PROMOTER = E2eAuth.generateKey("dpick-mcp-promoter", ownerId = "e1353000-0000-0000-0000-000000000004")

        /** The MCP key roles of `parameter_set.evaluate`'s row: author and workspace admin reach the tool; promoter does not. */
        private val MCP_ROLES = listOf(MCP_AUTHOR to "author", MCP_ADMIN to "ws_admin", MCP_PROMOTER to "promoter")

        private val KEYS =
            listOf(
                Triple(DASHBOARD_KEY, "dashboard", "dashboard_viewer"),
                Triple(MCP_AUTHOR, "mcp", "author"),
                Triple(MCP_ADMIN, "mcp", "workspace_admin"),
                Triple(MCP_PROMOTER, "mcp", "promoter"),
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
            registry.add("datapipelines.auth.local.enabled") { "true" }
        }
    }
}

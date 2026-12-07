package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.integration.E2eSession.asSession
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.restassured.RestAssured
import io.restassured.http.ContentType
import io.restassured.response.Response
import io.restassured.specification.RequestSpecification
import org.junit.jupiter.api.AfterAll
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
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * **#1135 r5 F3 — a picker that reads the end user's id is unsupported on every H2 datasource, at every door** (owner
 * ruling 2026-12-06). One walk over one fixture: an in-memory H2 datasource (`h2e-src`, three rows), a PostgreSQL
 * datasource for contrast (`h2e-pg`), three H2 reader templates (direct, conditional, through an imported library) and
 * one ordinary H2 template.
 *
 * - **Authoring (REST and MCP):** create and update of a set whose picker is a direct, a conditional or a library
 *   reader on H2 is `400 parameter.validation.end_user_unsupported` at `parameters[0].source.datasource`, with the reason,
 *   parameter, datasource, dialect and pin; no set, version or pointer changes and the H2 database sees no statement. An
 *   ordinary H2 picker and the same reader on PostgreSQL still save (positive controls). A same-body write of a stored
 *   reader draft is refused too, not reported as a no-op.
 * - **Dashboard validate (REST and MCP):** a board pinning a stored H2 reader version reports `body_invalid` at
 *   `parameter_set` with `details.reason = end_user_unsupported`, while the `reads_end_user` fact stays true; a board
 *   pinning an ordinary set carries no such failure.
 * - **Release:** a draft whose H2 pin was written past the validator by SQL is refused on the native release route and
 *   stays a DRAFT with no pointer. The parameter-set release has no separate prepare/commit pair (the dashboard release
 *   is the one that walks its pinned sets), so this is the one release door a set has; it is not covered separately.
 * - **Restore:** a DISCARDED historical H2 reader version is refused on restore and stays DISCARDED.
 * - **REST import:** a bundle carrying an H2 reader picker and its templates is refused before any bundled template is
 *   written on a clean target (rows counted before and after); the ordinary bundle lands in the same target (control).
 * - **Runtime:** a board whose stored set has an H2 reader and an ordinary H2 sibling answers the reader's field error
 *   `pipeline.node.query_execution_failed` (the embedded route's fixed sentence, details redacted) with no options, and the sibling its
 *   options; refresh is rejected `dashboard.validation.body_invalid` / `selections_invalid`.
 *
 * **Observer limit:** H2 has no wire relay like the PostgreSQL scratch source. The evidence that the H2 database saw no
 * statement is H2's own `INFORMATION_SCHEMA.QUERY_STATISTICS` (`SET QUERY_STATISTICS TRUE` on the database), compared
 * before and after each refusal over the statements that name the fixture table. Its positive control is the runtime
 * case: the sibling's statement does appear there.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
    classes = [DatapipelinesApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "datapipelines.rate-limit.requests-per-second=100000",
        "datapipelines.rate-limit.requests-per-minute=1000000",
        "datapipelines.sse.max-streams-per-user=1",
    ],
)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
@Suppress("LargeClass", "TooManyFunctions") // one walk over one fixture, as the sibling E2Es are
class PickerEndUserH2E2eTest {
    @LocalServerPort
    private var port: Int = 0

    private val mapper = ObjectMapper()

    private lateinit var h2Keeper: Connection

    @AfterAll
    fun closeKeeper() {
        h2Keeper.close()
    }

    @Test
    @Order(1)
    fun `fixture - an H2 source with statistics, a PostgreSQL contrast source, the readers, an ordinary set and a card`() {
        seedH2()
        seedPostgres()
        seedPeople()
        seedKeys()
        registerDatasources()
        TEMPLATES.forEach { (id, body) -> createTemplate(id, body) }
        createTemplate(LIBRARY, LIBRARY_BODY, library = true)
        releaseTemplateBySql(LIBRARY)
        createTemplate(LIBRARY_READER, LIBRARY_SELECTOR, imports = listOf(LIBRARY))
        createTemplate(PG_READER, PG_READER_BODY, dialect = "POSTGRES")
        (TEMPLATES.keys + LIBRARY_READER + PG_READER).forEach(::releaseTemplateBySql)
        createTemplate(CARD_TEMPLATE, "SELECT 'card-h2' AS who")
        releaseTemplateBySql(CARD_TEMPLATE)
        createPipelineAndViz()
        createSet(UPDATE_SET, listOf(picker("child", PLAIN)))
        createSet(PLAIN_SET, listOf(picker("child", PLAIN)))
        releaseSetBySql(PLAIN_SET)
    }

    // ------------------------------------------------------------------------- authoring: create and update

    @Test
    @Order(2)
    fun `create and update on REST and MCP refuse an H2 reader - code, path, reason, no write and no H2 statement`() {
        READERS.forEach { (label, template) ->
            val setsBefore = setState()
            val h2Before = h2Statements()
            val parameters = listOf(picker("child", template))
            val rest = postSet("h2e/sets/create_rest_$label", parameters)
            assertUnsupported(rest, "REST create $label", template)
            assertMcpUnsupported(
                mcpCall(
                    MCP_AUTHOR,
                    "parameter_sets_create",
                    mapOf(
                        "name" to "h2e/sets/create_mcp_$label",
                        "display_name" to label,
                        "parameters" to parameters,
                        "confirm_new_root" to true,
                    ),
                ),
                "MCP create $label",
            )
            val id = setId(UPDATE_SET)
            val hash = draftHash(id)
            assertUnsupported(putSet(id, hash, UPDATE_SET, parameters), "REST update $label", template)
            assertMcpUnsupported(
                mcpCall(
                    MCP_AUTHOR,
                    "parameter_sets_update",
                    mapOf(
                        "id" to id,
                        "expected_hash" to hash,
                        "name" to UPDATE_SET,
                        "display_name" to UPDATE_SET,
                        "parameters" to parameters,
                    ),
                ),
                "MCP update $label",
            )
            withClue("$label: no set, version, pointer or hash changed") { setState() shouldBe setsBefore }
            withClue("$label: the H2 database ran no statement for the refused writes") { h2Statements() shouldBe h2Before }
        }
    }

    @Test
    @Order(3)
    fun `an ordinary H2 picker and the same reader on PostgreSQL still save - the rule is the H2 reader alone`() {
        val h2Before = h2Statements()
        val ordinary = postSet("h2e/sets/ordinary", listOf(picker("child", PLAIN)))
        withClue(ordinary.asString().take(EXCERPT)) { ordinary.statusCode shouldBe 201 }
        withClue("non-vacuity: the save's source run on H2 IS visible in the statistics, so the refusals' zero means something") {
            h2Statements() shouldNotBe h2Before
        }
        val pg = postSet("h2e/sets/pg_reader", listOf(picker("child", PG_READER, datasource = PG_DATASOURCE)))
        withClue(pg.asString().take(EXCERPT)) { pg.statusCode shouldBe 201 }
        val mcp =
            mcpCall(
                MCP_AUTHOR,
                "parameter_sets_create",
                mapOf(
                    "name" to "h2e/sets/ordinary_mcp",
                    "display_name" to "ordinary",
                    "parameters" to listOf(picker("child", PLAIN)),
                ),
            )
        withClue(mcp.asString().take(EXCERPT)) { mcp.asString() shouldContain "DRAFT" }
    }

    @Test
    @Order(4)
    fun `a same-body write of a stored H2 reader draft is refused, not reported as a no-op`() {
        val name = "h2e/sets/same_body"
        createSet(name, listOf(picker("child", PLAIN)))
        repointFirstPicker(name, DIRECT)
        // The stored hash now matches the stored (reader) content, so the PUT below is the identical body.
        sql(
            "UPDATE parameter_set_versions SET body_hash = encode(sha256(convert_to(body_json::text, 'UTF8')), 'hex') " +
                "WHERE version = 1 AND parameter_set_id = ${setIdSql(name)}",
        )
        val id = setId(name)
        val read = admin().get("/api/v1/parameter-sets/$id")
        withClue(read.asString().take(EXCERPT)) { read.statusCode shouldBe 200 }
        val parameters = mapper.readTree(read.asString()).at("/data/parameters")
        val before = setState()
        val put =
            admin()
                .header("If-Match", read.jsonPath().getString("data.body_hash"))
                .contentType(ContentType.JSON)
                .body(document(name, parameters))
                .put("/api/v1/parameter-sets/$id")
        assertUnsupported(put, "same-body write", DIRECT)
        setState() shouldBe before
    }

    // ------------------------------------------------------------------------- dashboard validate

    @Test
    @Order(5)
    fun `dashboard validate on REST and MCP reports the incompatible pin and keeps the reads_end_user fact`() {
        readerSet(READER_SET, DIRECT, withSibling = false)
        seedBoard(READER_BOARD, READER_SET)
        seedBoard(PLAIN_BOARD, PLAIN_SET)
        val rest = admin().post("/api/v1/dashboards/$READER_BOARD/validate")
        withClue(rest.asString().take(EXCERPT)) { rest.statusCode shouldBe 200 }
        val data = mapper.readTree(rest.asString()).path("data")
        data.path("valid").asBoolean() shouldBe false
        data.path("reads_end_user").asBoolean() shouldBe true
        assertPinFailure(data.path("failures"), "REST")
        val mcp = mcpTool(MCP_AUTHOR, "dashboards_validate", mapOf("id" to READER_BOARD))
        mcp.path("valid").asBoolean() shouldBe false
        mcp.path("reads_end_user").asBoolean() shouldBe true
        assertPinFailure(mcp.path("failures"), "MCP")
        // Control: the board pinning an ordinary H2 set carries no such failure and states the false fact.
        val plain = mapper.readTree(admin().post("/api/v1/dashboards/$PLAIN_BOARD/validate").asString()).path("data")
        withClue(plain.toString().take(EXCERPT)) {
            plain.path("failures").none { it.path("details").path("reason").asText() == END_USER_UNSUPPORTED } shouldBe true
            plain.path("reads_end_user").asBoolean() shouldBe false
        }
    }

    private fun assertPinFailure(
        failures: JsonNode,
        label: String,
    ) {
        val pin = failures.filter { it.path("path").asText() == "parameter_set" }
        withClue("$label: $failures") {
            pin.size shouldBe 1
            pin[0].path("code").asText() shouldBe BODY_INVALID
            pin[0].path("details").path("reason").asText() shouldBe END_USER_UNSUPPORTED
            pin[0].path("details").path("parameter").asText() shouldBe "mine"
            pin[0].path("details").path("datasource").asText() shouldBe H2_DATASOURCE
        }
    }

    // ------------------------------------------------------------------------- release and restore

    @Test
    @Order(6)
    fun `release refuses a draft whose H2 pin was written past the validator - it stays a DRAFT with no pointer`() {
        val name = "h2e/sets/release_draft"
        createSet(name, listOf(picker("child", PLAIN)))
        repointFirstPicker(name, DIRECT)
        val id = setId(name)
        val before = setState()
        val released = admin().header("If-Match", draftHash(id)).post("/api/v1/parameter-sets/$id/release")
        assertUnsupported(released, "release", DIRECT)
        setState() shouldBe before
        val row =
            rows(
                "SELECT v.status, s.current_version::text AS cur FROM parameter_set_versions v " +
                    "JOIN parameter_sets s ON s.id = v.parameter_set_id WHERE s.id = '$id' AND v.version = 1",
            ).single()
        row.getValue("status") shouldBe "DRAFT"
        row.getValue("cur") shouldBe "NULL"
    }

    @Test
    @Order(7)
    fun `restore refuses a discarded historical H2 reader version - it stays DISCARDED, the metadata unchanged`() {
        val name = "h2e/sets/restore_old"
        createSet(name, listOf(picker("child", PLAIN)))
        releaseSetBySql(name)
        val id = setId(name)
        val discarded = admin().post("/api/v1/parameter-sets/$id/versions/1/discard")
        withClue(discarded.asString().take(EXCERPT)) { discarded.statusCode shouldBe 200 }
        repointFirstPicker(name, DIRECT)
        val before = setState()
        val restored = admin().post("/api/v1/parameter-sets/$id/versions/1/restore")
        assertUnsupported(restored, "restore", DIRECT)
        setState() shouldBe before
        rows("SELECT status FROM parameter_set_versions WHERE parameter_set_id = '$id' AND version = 1")
            .single()
            .getValue("status") shouldBe "DISCARDED"
    }

    // ------------------------------------------------------------------------- REST import

    @Test
    @Order(8)
    fun `an import bundle with an H2 reader is refused before its templates land on a clean target`() {
        val readerId = setId(READER_SET)
        val exported = admin().get("/api/v1/parameter-sets/$readerId/export")
        withClue(exported.asString().take(EXCERPT)) { exported.statusCode shouldBe 200 }
        val bundle = mapper.readTree(exported.asString())["data"] as ObjectNode
        withClue("the bundle carries the pinned templates the target lacks") { (bundle["templates"].size() > 0) shouldBe true }
        (bundle["parameter_set"] as ObjectNode).put("id", UUID.randomUUID().toString())
        val before = targetState()
        withClue("a clean target: no template, no set") { before.values.all { it.isEmpty() } shouldBe true }
        val refused = target().contentType(ContentType.JSON).body(mapper.writeValueAsString(bundle)).post("/api/v1/parameter-sets/import")
        // What the rule targets comes first: nothing of the bundle landed.
        targetState() shouldBe before
        assertUnsupported(refused, "import", DIRECT, parameter = "mine")
        // Control: the ordinary bundle lands in the same target, templates first.
        val plain = mapper.readTree(admin().get("/api/v1/parameter-sets/${setId(PLAIN_SET)}/export").asString())["data"] as ObjectNode
        (plain["parameter_set"] as ObjectNode).put("id", UUID.randomUUID().toString())
        val clean = target().contentType(ContentType.JSON).body(mapper.writeValueAsString(plain)).post("/api/v1/parameter-sets/import")
        withClue(clean.asString().take(EXCERPT)) { clean.statusCode shouldBe 200 }
        withClue(targetState().toString()) { targetState().values.all { it.isNotEmpty() } shouldBe true }
    }

    // ------------------------------------------------------------------------- runtime

    @Test
    @Order(9)
    fun `a stored H2 reader picker answers a field error with no options and no H2 statement - the sibling runs, refresh is rejected`() {
        readerSet(RUNTIME_SET, DIRECT, withSibling = true)
        seedBoard(RUNTIME_BOARD, RUNTIME_SET)
        bindKey()
        val before = h2Statements()
        val answer = settled { send(PARAMETERS, RUNTIME_BOARD, listOf("alice")) }
        withClue(answer.asString().take(EXCERPT)) { answer.statusCode shouldBe 200 }
        val parameters = mapper.readTree(answer.asString()).path("data").path("parameters")
        val reader = parameters.single { it["name"].asText() == "mine" }
        val sibling = parameters.single { it["name"].asText() == "region" }
        withClue(reader.toString()) {
            reader.at("/state/options").size() shouldBe 0
            reader.at("/state/errors").size() shouldBe 1
            reader.at("/state/errors/0/code").asText() shouldBe "pipeline.node.query_execution_failed"
            // The embedded route redacts a field error to the fixed sentence and no details (the boundary E2E's F3 rule), so
            // `details.reason = end_user_unsupported` is the selector runner's own and is not on this wire.
            reader.at("/state/errors/0/message").asText() shouldBe FALLBACK_SENTENCE
            reader.at("/state/errors/0/details").size() shouldBe 0
        }
        sibling.at("/state/options").map { it["value"].asText() } shouldBe listOf("k-a1", "k-a2", "k-b1")
        sibling.at("/state/errors").size() shouldBe 0
        val ran = h2Statements().filter { (sql, executions) -> executions > (before[sql] ?: 0L) }
        withClue("the sibling's statement is the positive control; the reader's never reached H2: ${ran.keys}") {
            ran.keys.any { "<>" in it && "PARENT" !in it.uppercase() } shouldBe true
            ran.keys.none { "PARENT" in it.uppercase() } shouldBe true
        }
        val refreshes = count("SELECT COUNT(*) FROM dashboard_refreshes WHERE dashboard_id = '$RUNTIME_BOARD'")
        val refused = settled { send(REFRESH, RUNTIME_BOARD, listOf("alice")) }
        withClue(refused.asString().take(EXCERPT)) {
            refused.statusCode shouldBe 400
            refused.jsonPath().getString("error.code") shouldBe BODY_INVALID
            refused.jsonPath().getString("error.details.reason") shouldBe "selections_invalid"
        }
        count("SELECT COUNT(*) FROM dashboard_refreshes WHERE dashboard_id = '$RUNTIME_BOARD'") shouldBe refreshes
    }

    // ------------------------------------------------------------------------- assertions

    /** The failure list of a refused request: `error.details.failures[]`, or the error itself when it names one failure. */
    private fun failureNodes(response: Response): List<JsonNode> {
        val error = mapper.readTree(response.asString()).path("error")
        val failures = error.path("details").path("failures")
        return if (failures.isArray && failures.size() > 0) failures.toList() else listOf(error)
    }

    private fun assertUnsupported(
        response: Response,
        label: String,
        template: String,
        parameter: String = "child",
    ) {
        withClue("$label: ${response.asString().take(EXCERPT)}") {
            response.statusCode shouldBe 400
            val failures = failureNodes(response)
            failures.map { it.path("code").asText() } shouldBe listOf(UNSUPPORTED_CODE)
            val failure = failures.single()
            val details = failure.path("details")
            val path = failure.path("path").asText().ifEmpty { details.path("path").asText() }
            path shouldBe "parameters[0].source.datasource"
            details.path("reason").asText() shouldBe "reads_end_user"
            details.path("parameter").asText() shouldBe parameter
            details.path("datasource").asText() shouldBe H2_DATASOURCE
            details.path("dialect").asText() shouldBe "H2"
            details.path("template_id").asText() shouldBe template
            details.path("template_version").asInt() shouldBe 1
            failure.path("message").asText() shouldBe
                "This picker reads the end user's id. H2 does not support that. Use a supported datasource for this picker."
        }
    }

    private fun assertMcpUnsupported(
        response: Response,
        label: String,
    ) {
        val text = response.asString()
        withClue("$label: ${text.take(EXCERPT)}") {
            text shouldContain UNSUPPORTED_CODE
            text shouldContain "parameters[0].source.datasource"
            Regex("\\\\?\"reason\\\\?\"\\s*:\\s*\\\\?\"reads_end_user").containsMatchIn(text) shouldBe true
        }
    }

    // ------------------------------------------------------------------------- harness: sets and boards

    /** Every set and set version row of the workspace, as text: ids, pointers, status, hash, in a stable order. */
    private fun setState(): Map<String, List<Map<String, String>>> =
        mapOf(
            "sets" to
                rows(
                    "SELECT id::text, name, current_version::text AS cur FROM parameter_sets " +
                        "WHERE workspace_id = '$WORKSPACE_ID' ORDER BY name",
                ),
            "versions" to
                rows(
                    "SELECT s.name, v.version::text, v.status, v.body_hash FROM parameter_set_versions v " +
                        "JOIN parameter_sets s ON s.id = v.parameter_set_id WHERE s.workspace_id = '$WORKSPACE_ID' " +
                        "ORDER BY s.name, v.version",
                ),
        )

    private fun targetState(): Map<String, List<Map<String, String>>> =
        mapOf(
            "templates" to rows("SELECT name, current_version::text AS cur FROM templates WHERE workspace_id = '$TARGET_ID' ORDER BY name"),
            "parameter_sets" to
                rows("SELECT name, current_version::text AS cur FROM parameter_sets WHERE workspace_id = '$TARGET_ID' ORDER BY name"),
            "parameter_set_versions" to
                rows(
                    "SELECT s.name, v.version::text, v.status FROM parameter_set_versions v " +
                        "JOIN parameter_sets s ON s.id = v.parameter_set_id WHERE s.workspace_id = '$TARGET_ID' ORDER BY s.name, v.version",
                ),
        )

    /** A released set whose stored `mine` picker pins [template] (written past every validator), with an optional sibling. */
    private fun readerSet(
        name: String,
        template: String,
        withSibling: Boolean,
    ) {
        val parameters = mutableListOf(picker("mine", PLAIN))
        if (withSibling) parameters += picker("region", PLAIN)
        createSet(name, parameters)
        repointFirstPicker(name, template)
        releaseSetBySql(name)
    }

    /** Repoints the stored draft's first picker at [template] by SQL — what no API can write now. */
    private fun repointFirstPicker(
        name: String,
        template: String,
    ) = sql(
        "UPDATE parameter_set_versions SET body_json = jsonb_set(body_json, '{parameters,0,source,template,id}', '\"$template\"') " +
            "WHERE version = 1 AND parameter_set_id = ${setIdSql(name)}",
    )

    private fun draftHash(id: String): String {
        val read = admin().get("/api/v1/parameter-sets/$id")
        withClue(read.asString().take(EXCERPT)) { read.statusCode shouldBe 200 }
        return read.jsonPath().getString("data.body_hash")
    }

    private fun document(
        name: String,
        parameters: Any?,
    ): String = mapper.writeValueAsString(mapOf("name" to name, "display_name" to name, "description" to "", "parameters" to parameters))

    private fun putSet(
        id: String,
        hash: String,
        name: String,
        parameters: List<Map<String, Any?>>,
    ): Response =
        admin()
            .header("If-Match", hash)
            .contentType(ContentType.JSON)
            .body(document(name, parameters))
            .put("/api/v1/parameter-sets/$id")

    private fun postSet(
        name: String,
        parameters: List<Map<String, Any?>>,
    ): Response = admin().contentType(ContentType.JSON).body(document(name, parameters)).post("/api/v1/parameter-sets")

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

    private fun picker(
        name: String,
        template: String,
        datasource: String = H2_DATASOURCE,
    ): Map<String, Any?> =
        mapOf(
            "name" to name,
            "label" to name,
            "type" to "STRING",
            "kind" to "SELECT",
            "cardinality" to "SINGLE",
            "depends_on" to emptyList<String>(),
            "source" to mapOf("template" to mapOf("id" to template, "version" to 1), "datasource" to datasource),
        )

    private fun seedBoard(
        id: String,
        set: String,
    ) {
        val name = "$BOUND_FOLDER/b${id.takeLast(3)}"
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

    // ------------------------------------------------------------------------- harness: dashboard routes

    private fun send(
        route: String,
        board: String,
        values: List<String>,
    ): Response {
        val config = keyed().get("/api/v1/dashboards/$board/runtime/config")
        withClue(config.asString().take(EXCERPT)) { config.statusCode shouldBe 200 }
        val cid = config.jsonPath().getString("data.configuration_id")
        val body =
            if (route == PARAMETERS) {
                """{"configuration_id": "$cid", "instance_id": "${UUID.randomUUID()}", "selections": {}, "intent": "bootstrap"}"""
            } else {
                """{"refresh_id": "${UUID.randomUUID()}", "instance_id": "${UUID.randomUUID()}", "configuration_id": "$cid", """ +
                    """"scope": "all", "selections": {}, "parameter_revision": 1, "targets": []}"""
            }
        return values
            .fold(keyed()) { request, value -> request.header(HEADER, value) }
            .contentType(ContentType.JSON)
            .accept("text/event-stream, application/json")
            .body(body)
            .post("/api/v1/dashboards/$board/runtime/$route")
    }

    /** [call], repeated while it is refused only because the key's previous stream has not yet released its one slot. */
    private fun settled(call: () -> Response): Response {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (true) {
            val answer = call()
            val busy = answer.statusCode == 429 && "concurrent_streams" in answer.asString()
            if (!busy || System.nanoTime() > deadline) return answer
            Thread.sleep(POLL_MILLIS)
        }
    }

    // ------------------------------------------------------------------------- harness: MCP

    private fun mcpCall(
        key: E2eAuth.SeededKey,
        tool: String,
        arguments: Map<String, Any?>,
    ): Response =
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
                        "params" to mapOf("name" to tool, "arguments" to arguments),
                    ),
                ),
            ).post("/mcp")

    /** A successful tool call's structured answer (its single text content, parsed). */
    private fun mcpTool(
        key: E2eAuth.SeededKey,
        tool: String,
        arguments: Map<String, Any?>,
    ): ObjectNode {
        val response = mcpCall(key, tool, arguments)
        val body =
            response.asString().let { raw ->
                raw.lineSequence().firstOrNull { it.startsWith("data:") }?.removePrefix("data:") ?: raw
            }
        val result = mapper.readTree(body).path("result")
        withClue(body.take(EXCERPT)) { result.path("isError").asBoolean(false) shouldBe false }
        return mapper.readTree(result.path("content")[0]["text"].asText()) as ObjectNode
    }

    // ------------------------------------------------------------------------- seeding

    private fun seedH2() {
        h2Keeper = DriverManager.getConnection(H2_URL, "sa", "sa")
        h2Keeper.createStatement().use { statement ->
            statement.execute("SET QUERY_STATISTICS TRUE")
            statement.execute("CREATE TABLE h2kids (parent VARCHAR(50) NOT NULL, child VARCHAR(50) NOT NULL)")
            statement.execute("INSERT INTO h2kids VALUES ('alice', 'k-a1'), ('alice', 'k-a2'), ('bob', 'k-b1')")
        }
    }

    private fun seedPostgres() {
        DriverManager.getConnection(pgSource.jdbcUrl, pgSource.username, pgSource.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("CREATE TABLE kids (parent TEXT NOT NULL, child TEXT NOT NULL)")
                statement.execute("INSERT INTO kids VALUES ('alice', 'k-a1')")
            }
        }
    }

    /** The statements the H2 database ran that name the fixture table, by SQL text, with their execution counts. */
    private fun h2Statements(): Map<String, Long> =
        h2Keeper.createStatement().use { statement ->
            statement.executeQuery("SELECT SQL_STATEMENT, EXECUTION_COUNT FROM INFORMATION_SCHEMA.QUERY_STATISTICS").use { rs ->
                generateSequence { if (rs.next()) rs.getString(1) to rs.getLong(2) else null }
                    .toList()
                    .filter { (text, _) -> "H2KIDS" in text.uppercase() && "QUERY_STATISTICS" !in text.uppercase() }
                    .toMap()
            }
        }

    private fun seedPeople() {
        listOf(WORKSPACE_ID to WORKSPACE, TARGET_ID to TARGET).forEach { (id, name) ->
            sql("INSERT INTO workspaces (id, name, display_name) VALUES ('$id', '$name', '$name')")
        }
        sql(
            "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) VALUES " +
                "('$SETUP_ID', 'setup@h2e.test', 'setup', 'test', 'h2e-setup', TRUE, TRUE)",
        )
        listOf(WORKSPACE_ID, TARGET_ID).forEach { id ->
            sql("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES ('$id', '$SETUP_ID', 'workspace_admin')")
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

    private fun registerDatasources() {
        val h2 =
            admin()
                .contentType(ContentType.JSON)
                .body(
                    """{"name":"$H2_DATASOURCE","display_name":"H2 source","dialect":"H2","jdbc_url":"$H2_URL",""" +
                        """"username":"sa","password":"sa"}""",
                ).post("/api/v1/datasources")
        withClue(h2.asString().take(EXCERPT)) { h2.statusCode shouldBe 201 }
        val pg =
            admin()
                .contentType(ContentType.JSON)
                .body(
                    """{"name":"$PG_DATASOURCE","display_name":"PostgreSQL source","dialect":"POSTGRES",""" +
                        """"jdbc_url":"${pgSource.jdbcUrl}","username":"${pgSource.username}","password":"${pgSource.password}"}""",
                ).post("/api/v1/datasources")
        withClue(pg.asString().take(EXCERPT)) { pg.statusCode shouldBe 201 }
        // The clean import target sees the H2 datasource (the ordinary bundle's control validates against it).
        sql(
            "INSERT INTO datasource_workspaces (datasource_name, workspace_id, granted_by) " +
                "VALUES ('$H2_DATASOURCE', '$TARGET_ID', '$SETUP_ID')",
        )
    }

    private fun createTemplate(
        id: String,
        body: String,
        library: Boolean = false,
        imports: List<String> = emptyList(),
        dialect: String = "H2",
    ) {
        val document =
            mapOf(
                "id" to id,
                "dialect" to dialect,
                "display_name" to id.substringAfterLast('/'),
                "description" to "",
                "is_library" to library,
                "imports" to imports.map { mapOf("id" to it, "version" to 1, "alias" to "w") },
                "body" to body,
            )
        val response = admin().contentType(ContentType.JSON).body(mapper.writeValueAsString(document)).post("/api/v1/templates")
        withClue("template $id: ${response.asString().take(EXCERPT)}") { response.statusCode shouldBe 201 }
    }

    private fun releaseTemplateBySql(name: String) =
        sql(
            "UPDATE template_versions SET status = 'RELEASED', released_at = NOW(), released_by = '$SETUP_ID' " +
                "WHERE version = 1 AND template_id = (SELECT id FROM templates WHERE workspace_id = '$WORKSPACE_ID' AND name = '$name')",
        )

    /** One plain pipeline over the H2 source and one table visualization: the boards' card, which reads no end user. */
    private fun createPipelineAndViz() {
        val node =
            mapOf(
                "id" to "read",
                "description" to "a constant row",
                "type" to "DQL",
                "source" to H2_DATASOURCE,
                "template" to mapOf("id" to CARD_TEMPLATE, "version" to 1),
                "output" to mapOf("target" to "caller"),
                "depends_on" to emptyList<String>(),
            )
        val body =
            mapOf(
                "schema_version" to 1,
                "name" to PIPELINE,
                "display_name" to PIPELINE,
                "description" to "H2 E2E card",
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

    private fun bindKey() {
        val bound =
            admin()
                .contentType(ContentType.JSON)
                .body("""{"api_key_id": "${DASHBOARD_KEY.id}", "name_prefix": "$BOUND_FOLDER"}""")
                .post("/api/v1/dashboards/bindings")
        withClue(bound.asString().take(EXCERPT)) { bound.statusCode shouldBe 201 }
    }

    // ------------------------------------------------------------------------- harness: requests and SQL

    private fun request(): RequestSpecification = RestAssured.given().port(port)

    private fun keyed(): RequestSpecification = request().header("DP-API-Key", DASHBOARD_KEY.plaintext)

    private fun admin(): RequestSpecification = request().asSession(E2eSession.jwt(E2E_SECRET, SETUP_ID, "setup@h2e.test", WORKSPACE))

    private fun target(): RequestSpecification = request().asSession(E2eSession.jwt(E2E_SECRET, SETUP_ID, "setup@h2e.test", TARGET))

    private fun setIdSql(name: String) = "(SELECT id FROM parameter_sets WHERE name = '$name' AND workspace_id = '$WORKSPACE_ID')"

    private fun setId(name: String): String =
        rows("SELECT id::text AS i FROM parameter_sets WHERE name = '$name' AND workspace_id = '$WORKSPACE_ID'").single().getValue("i")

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
                while (rs.next()) out.add((1..meta.columnCount).associate { meta.getColumnLabel(it) to (rs.getString(it) ?: "NULL") })
                out
            }
        }

    private val postgres get() = SharedE2e.postgres
    private val pgSource = SharedE2e.scratchDatabase("h2e_pg_source")

    companion object {
        private const val EXCERPT = 700
        private const val WAIT_SECONDS = 30L
        private const val POLL_MILLIS = 50L
        private const val HEADER = "DP-End-User-Id"
        private const val PARAMETERS = "parameters"
        private const val REFRESH = "visualizations"
        private const val UNSUPPORTED_CODE = "parameter.validation.end_user_unsupported"
        private const val BODY_INVALID = "dashboard.validation.body_invalid"
        private const val END_USER_UNSUPPORTED = "end_user_unsupported"
        private const val FALLBACK_SENTENCE =
            "This choice couldn't be loaded. Try again; if it keeps happening, tell the application's team."

        private const val WORKSPACE = "h2e2e"
        private const val WORKSPACE_ID = "a1135000-0000-0000-0000-000000000001"
        private const val TARGET = "h2e2e_target"
        private const val TARGET_ID = "a1135000-0000-0000-0000-000000000002"
        private const val SETUP_ID = "a1135100-0000-0000-0000-000000000009"
        private const val H2_DATASOURCE = "h2e-src"
        private const val PG_DATASOURCE = "h2e-pg"
        private const val H2_URL = "jdbc:h2:mem:h2e2e1135;DB_CLOSE_DELAY=-1"
        private const val VIZ = "h2e/charts/who"
        private const val PIPELINE = "h2e/pipelines/plain"
        private const val CARD_TEMPLATE = "h2e/templates/card.sql"
        private const val BOUND_FOLDER = "h2e/boards"

        private const val SELECT_LIST = "SELECT child AS \"value\", child AS \"display_value\", FALSE AS \"is_default\" FROM h2kids"
        private const val PLAIN = "h2e/templates/plain.sql"
        private const val DIRECT = "h2e/templates/direct.sql"
        private const val CONDITIONAL = "h2e/templates/conditional.sql"
        private const val LIBRARY = "h2e/lib/where.sql"
        private const val LIBRARY_READER = "h2e/templates/via_library.sql"
        private const val PG_READER = "h2e/templates/pg_reader.sql"

        private const val LIBRARY_BODY = "<#macro where>parent = :end_user_id</#macro>"
        private const val LIBRARY_SELECTOR = "$SELECT_LIST WHERE <@w.where/> ORDER BY 1"
        private const val PG_READER_BODY =
            "SELECT child AS value, child AS display_value, FALSE AS is_default FROM kids WHERE parent = :end_user_id ORDER BY 1"

        private val TEMPLATES =
            mapOf(
                PLAIN to "$SELECT_LIST WHERE child <> 'zzz' ORDER BY 1",
                DIRECT to "$SELECT_LIST WHERE parent = :end_user_id ORDER BY 1",
                CONDITIONAL to "$SELECT_LIST WHERE 1 = 1<#if show_mine??> AND parent = :end_user_id</#if> ORDER BY 1",
            )

        /** The three reader forms the rule refuses on H2: label to the template pinned. */
        private val READERS = listOf("direct" to DIRECT, "conditional" to CONDITIONAL, "library" to LIBRARY_READER)

        private const val UPDATE_SET = "h2e/sets/update_target"
        private const val PLAIN_SET = "h2e/sets/plain"
        private const val READER_SET = "h2e/sets/reader"
        private const val RUNTIME_SET = "h2e/sets/runtime"
        private const val READER_BOARD = "a1135200-0000-0000-0000-000000000001"
        private const val PLAIN_BOARD = "a1135200-0000-0000-0000-000000000002"
        private const val RUNTIME_BOARD = "a1135200-0000-0000-0000-000000000003"

        private val DASHBOARD_KEY = E2eAuth.generateKey("h2e-dashboard", ownerId = "a1135300-0000-0000-0000-000000000001")
        private val MCP_AUTHOR = E2eAuth.generateKey("h2e-mcp-author", ownerId = "a1135300-0000-0000-0000-000000000002")

        private val KEYS =
            listOf(
                Triple(DASHBOARD_KEY, "dashboard", "dashboard_viewer"),
                Triple(MCP_AUTHOR, "mcp", "author"),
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

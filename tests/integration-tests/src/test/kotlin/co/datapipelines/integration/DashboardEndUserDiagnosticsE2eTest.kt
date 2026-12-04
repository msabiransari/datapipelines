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
import io.restassured.http.ContentType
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
 * from the catalogue), every key of the cache store (every value type read), every frame of the stream, every REST
 * answer of the exchange including the executions read as a member, and the whole captured process output. The only
 * place the marker may remain is the input-parameter column of the executions concerned (D9).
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
        // The id really reached the execution: its own stored parameters hold it (D9).
        parametersOf(family.single())[END_USER_ID] shouldBe ROOT_MARKER
        assertKeptOnlyInParameters(ROOT_MARKER, run, family, family.toSet(), output.substring(start))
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
        family.forEach { id -> parametersOf(id)[END_USER_ID] shouldBe CHILD_MARKER }
        assertKeptOnlyInParameters(CHILD_MARKER, run, family, family.toSet(), output.substring(start))
    }

    @Test
    @Order(5)
    fun `a child of a run that received the id reports bounded too, even when the parent did not pass the id on`() {
        val run = refresh(PARENT_NO_PASS_BOARD, "nopass-${UUID.randomUUID()}")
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

    // ------------------------------------------------------------------------- the sweep

    /**
     * Every place the marker is searched, every disagreement collected before one assertion, so a regression names
     * every place it reaches. The [allowed] executions may hold the marker in their input parameters and nowhere else:
     * `parameters_json`, and the same record as every run's own history publishes it under `execution.read` — the
     * `parameters` member of §10.2's read and of its `execution_started` event (rest-api §6.4.1), whose persisted row
     * and replay-log copy are that event. Any other member of any event, any other column or key, is a leak.
     */
    private fun assertKeptOnlyInParameters(
        marker: String,
        run: Run,
        family: List<String>,
        allowed: Set<String>,
        log: String,
    ) {
        awaitTerminal(family)
        val wrong = mutableListOf<String>()
        val database = databaseSweep(marker)
        wrong += databaseLeaks(marker, database, allowed)
        val cache = cacheSweep(marker)
        wrong += cacheLeaks(marker, cache, allowed)
        run.frames.forEach { (event, raw) -> if (raw.contains(marker)) wrong += "stream frame $event" }
        family.forEach { id -> wrong += readLeaks(marker, id) }
        if (log.isEmpty()) wrong += "no process output was captured for the exchange"
        if (log.contains(marker)) wrong += "process output: ${log.lines().filter { it.contains(marker) }.map { it.take(EXCERPT) }}"
        println(
            "C2-SWEEP marker=${marker.take(MARKER_PREFIX)} tables=${database.tables} columns=${database.columns} " +
                "rows=${database.rows} cacheKeys=${cache.keys} frames=${run.frames.size} executions=${family.size} " +
                "databaseHits=${database.hits} cacheHits=${cache.hits}",
        )
        database.tables shouldBeGreaterThan 0
        cache.keys shouldBeGreaterThan 0
        withClue("the marker outside the executions' input parameters:\n${wrong.joinToString("\n")}") {
            wrong shouldBe emptyList<String>()
        }
    }

    /** A hit outside `parameters_json` and the start events' inputs, or an input record of an execution not concerned. */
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
        if (!allowed.containsAll(holders)) wrong += "parameters_json of executions outside the family: ${holders - allowed}"
        rows(
            "SELECT execution_id::text AS e, event_type AS t, payload_json::text AS p FROM execution_events " +
                "WHERE strpos(payload_json::text, '$marker') > 0",
        ).forEach { row ->
            val event = mapper.createObjectNode().put("event", row.getValue("t"))
            event.set<JsonNode>("data", mapper.readTree(row.getValue("p")))
            if (row.getValue("e") !in allowed || withoutStartedInputs(event).toString().contains(marker)) {
                wrong += "database execution_events ${row.getValue("t")} of ${row.getValue("e")}"
            }
        }
        return wrong
    }

    /** A cache key holding the marker, unless it is an allowed execution's replay log and only its start event's inputs. */
    private fun cacheLeaks(
        marker: String,
        cache: CacheSweep,
        allowed: Set<String>,
    ): List<String> =
        cache.hits
            .filterNot { hit ->
                val key = hit.substringBefore(" ")
                val replayLog = key.removePrefix(REPLAY_PREFIX).takeIf { key.startsWith(REPLAY_PREFIX) && hit.endsWith("(list)") }
                replayLog in allowed &&
                    redisList(key).none { element -> withoutStartedInputs(mapper.readTree(element)).toString().contains(marker) }
            }.map { "cache key $it" }

    /** §10.2's read beside its `parameters`, and §10.3A's durable events beside the start event's inputs, as a member. */
    private fun readLeaks(
        marker: String,
        id: String,
    ): List<String> {
        val wrong = mutableListOf<String>()
        val read = admin().get("/api/v1/executions/$id")
        if (read.statusCode != OK) wrong += "execution read $id: ${read.statusCode}"
        val withoutInputs = mapper.readTree(read.asString()).also { (it.path("data") as? ObjectNode)?.remove("parameters") }
        if (withoutInputs.toString().contains(marker)) wrong += "GET /executions/$id beside its parameters"
        val events = admin().get("/api/v1/executions/$id/events?format=json")
        if (events.statusCode != OK) wrong += "events read $id: ${events.statusCode}"
        if (withoutStartedInputs(mapper.readTree(events.asString())).toString().contains(marker)) {
            wrong += "GET /executions/$id/events beside the start event's parameters"
        }
        return wrong
    }

    /**
     * A copy of [node] with the `parameters` member removed from every `execution_started` event in it: an object that
     * names that event in one of its own text members loses `parameters` from itself and from its direct objects (the
     * persisted `data`, the replay log's `payload`). Nothing else is removed.
     */
    private fun withoutStartedInputs(node: JsonNode): JsonNode {
        val copy = node.deepCopy<JsonNode>()

        fun strip(current: JsonNode) {
            if (current is ObjectNode && current.properties().any { it.value.isTextual && it.value.asText() == STARTED }) {
                current.remove("parameters")
                current
                    .properties()
                    .map { it.value }
                    .filterIsInstance<ObjectNode>()
                    .forEach { it.remove("parameters") }
            }
            current.forEach(::strip)
        }
        strip(copy)
        return copy
    }

    private fun redisList(key: String): List<String> {
        val result = SharedE2e.redis.execInContainer("redis-cli", "LRANGE", key, "0", "-1")
        withClue(result.stderr) { result.exitCode shouldBe 0 }
        return result.stdout.lines().filter { it.isNotBlank() }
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

    private data class Run(
        val refreshId: String,
        val frames: List<Pair<String, String>>,
        val raw: String,
    ) {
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
        val config = keyed().get("/api/v1/dashboards/$board/runtime/config")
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
        return Run(refreshId, frames, raw)
    }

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

    private fun parameterHolders(marker: String): Set<String> =
        rows("SELECT execution_id::text AS e FROM pipeline_executions WHERE strpos(parameters_json::text, '$marker') > 0")
            .map { it.getValue("e") }
            .toSet()

    private fun parametersOf(executionId: String): Map<*, *> =
        mapper.readValue(
            rows("SELECT parameters_json::text AS p FROM pipeline_executions WHERE execution_id = '$executionId'").single().getValue("p"),
            Map::class.java,
        )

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

        // Non-numeric markers: the cast refuses each, and the database's error text quotes it.
        private const val FLOOR_MARKER = "MARKER-FLOOR-9c41-END-USER"
        private const val ROOT_MARKER = "MARKER-ROOT-5d27-END-USER"
        private const val CHILD_MARKER = "MARKER-CHILD-e813-END-USER"
        private const val ECHO_MARKER = "MARKER-ECHO-2b6f-END-USER"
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

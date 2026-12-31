package co.datapipelines.integration

import co.datapipelines.integration.E2eSession.asSession
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.response.Response
import org.testcontainers.containers.GenericContainer
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.sql.Connection
import java.sql.DriverManager
import java.time.Duration
import java.util.UUID

/** The stores one [ResultReferenceScenario] runs over: the module's shared ones, or a pair its suite owns. */
internal class ScenarioStores(
    val metadata: SharedE2e.SharedPostgresRef,
    val customer: SharedE2e.SharedPostgresRef,
    val redis: GenericContainer<*>,
) {
    companion object {
        fun shared(label: String): ScenarioStores {
            E2eClean.beforeSeeding()
            val metadata = SharedE2e.postgres
            return ScenarioStores(
                SharedE2e.SharedPostgresRef(metadata.jdbcUrl, metadata.username, metadata.password),
                SharedE2e.scratchDatabase(label),
                SharedE2e.redis,
            )
        }
    }
}

/**
 * One System workspace with published reads over one customer table, for the two result-reference suites (#1288): the
 * one whose context holds the synthetic sharing policy, and the one that runs the application exactly as shipped; and
 * for the recovery suite (#1289), whose requests name one of two [servers][get].
 */
internal class ResultReferenceScenario(
    private val port: Int,
    private val label: String,
    jwtSecret: String,
    stores: ScenarioStores = ScenarioStores.shared(label),
) {
    val mapper = ObjectMapper()
    val workspaceId: UUID = UUID.randomUUID()
    val adminId: UUID = UUID.randomUUID()
    private val customer = stores.customer
    private val metadata = stores.metadata
    private val redis = stores.redis
    private val http = HttpClient.newHttpClient()
    private val api: CommitScenarioApi

    val session: String
    val mcpKey: String
    val callers = mutableMapOf<String, Caller>()

    class Caller(
        val id: UUID,
        val key: String,
        val keyId: String,
    )

    init {
        E2eSession.registerMetadataDb(metadata.jdbcUrl, metadata.username, metadata.password)
        onMetadata { connection ->
            connection.update("INSERT INTO workspaces (id, name, display_name) VALUES (?, ?, ?)", workspaceId, label, label)
            connection.update(
                SharedE2e.withHumanDirectory(
                    "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) " +
                        "VALUES (?, ?, 'Admin', 'test', ?, TRUE, TRUE)",
                ),
                adminId,
                "$label@test.local",
                label,
            )
            connection.update(
                "INSERT INTO workspace_members (workspace_id, user_id, role) VALUES (?, ?, 'workspace_admin')",
                workspaceId,
                adminId,
            )
        }
        session = E2eSession.jwt(jwtSecret, adminId.toString(), "$label@test.local", label)
        mcpKey =
            E2eAuth.generateKey("mcp-$label", adminId.toString()).let { key ->
                onMetadata { connection ->
                    connection.update(
                        "INSERT INTO api_keys (id, user_id, created_by, name, key_hash, workspace_id, kind, role) " +
                            "VALUES (?, ?, ?, ?, ?, ?, 'mcp', 'workspace_admin')",
                        key.id,
                        adminId,
                        adminId,
                        key.name,
                        key.hash,
                        workspaceId,
                    )
                }
                key.plaintext
            }
        api = CommitScenarioApi(port, session, SOURCE)
        api.registerDatasource(customer.jdbcUrl, customer.username, customer.password)
        onCustomer("CREATE TABLE orders (id INTEGER PRIMARY KEY, tag TEXT NOT NULL)")
        onCustomer("INSERT INTO orders SELECT g, 'first' FROM generate_series(1, $ROWS) g")
        api.template("r02/orders.sql", "SELECT id, tag FROM orders WHERE id <= :n ORDER BY id")
    }

    /** A published-API key with its own service identity, bound to every path under `/r02/v1`. */
    fun caller(name: String): Caller {
        val id = UUID.randomUUID()
        val key = E2eAuth.generateKey(name, id.toString())
        onMetadata { connection ->
            connection.update(
                "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin, kind) " +
                    "VALUES (?, ?, ?, 'key', ?, TRUE, FALSE, 'service')",
                id,
                "$name@key.local",
                name,
                id.toString(),
            )
            connection.update(
                "INSERT INTO api_keys (id, user_id, created_by, name, key_hash, workspace_id, kind, role) " +
                    "VALUES (?, ?, ?, ?, ?, ?, 'endpoint', 'api_caller')",
                key.id,
                id,
                adminId,
                key.name,
                key.hash,
                workspaceId,
            )
            connection.update(
                "INSERT INTO endpoint_key_bindings (path_prefix, api_key_id, workspace_id, created_by, method, endpoint_id) " +
                    "VALUES ('/r02/v1', ?, ?, ?, 'GET', NULL)",
                key.id,
                workspaceId,
                adminId,
            )
        }
        return Caller(id, key.plaintext, key.id).also { callers[name] = it }
    }

    class Member(
        val id: UUID,
        val session: String,
    )

    /** A signed-in author of the workspace. */
    fun member(
        name: String,
        jwtSecret: String,
    ): Member {
        val id = UUID.randomUUID()
        onMetadata { connection ->
            connection.update(
                SharedE2e.withHumanDirectory(
                    "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) " +
                        "VALUES (?, ?, 'Member', 'test', ?, TRUE, FALSE)",
                ),
                id,
                "$name@test.local",
                name,
            )
            connection.update("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES (?, ?, 'author')", workspaceId, id)
        }
        return Member(id, E2eSession.jwt(jwtSecret, id.toString(), "$name@test.local", label))
    }

    /** Runs the released pipeline [name] as the person of [session] and returns the execution's id. */
    fun run(
        name: String,
        parameters: Map<String, Any?>,
        session: String,
        server: Int = port,
    ): String {
        val answer =
            given()
                .port(server)
                .contentType(ContentType.JSON)
                .accept("text/event-stream")
                .asSession(session)
                .body(mapper.writeValueAsString(mapOf("parameters" to parameters, "version" to 1)))
                .`when`()
                .post("/api/v1/pipelines/${scalar("SELECT id::text FROM pipelines WHERE name = '$name'")}/execute")
        withClue(answer.asString().take(CLUE)) { answer.statusCode shouldBe 200 }
        return E2eSse
            .parseEvents(answer.asString(), mapper)
            .first()
            .second["execution_id"]
            .asText()
    }

    fun template(
        id: String,
        body: String,
    ) = api.template(id, body)

    fun query(
        template: String,
        id: String = "q",
    ): Map<String, Any?> = api.caller(id, template)

    fun child(name: String): Map<String, Any?> =
        mapOf(
            "id" to "child",
            "description" to "call",
            "type" to "PIPELINE",
            "pipeline" to mapOf("name" to name, "version" to 1),
            "parameters" to mapOf("n" to "\${n}"),
            "output" to mapOf("target" to "caller"),
            "depends_on" to emptyList<String>(),
        )

    /** Creates and releases pipeline [name] declaring reuse, and publishes it at `/r02/v1/[path]` when one is given. */
    fun publish(
        name: String,
        path: String?,
        node: Map<String, Any?>,
        parameters: Map<String, Any?> = mapOf("n" to mapOf("type" to "INTEGER", "required" to true)),
        timeoutSeconds: Int = 30,
    ): String? {
        val created = createPipeline(name, node, parameters)
        withClue(created.asString().take(CLUE)) { created.statusCode shouldBe 201 }
        release("/api/v1/pipelines/${created.jsonPath().getString("data.id")}", created.jsonPath().getString("data.body_hash"))
        if (path == null) return null
        return publishRoute(name, path, timeoutSeconds)
    }

    fun publishRoute(
        pipelineName: String,
        path: String,
        timeoutSeconds: Int = 30,
    ): String {
        val endpoint =
            json()
                .body(
                    """{"path": "/r02/v1/$path", "method": "GET", "pipeline": "$pipelineName", "pipeline_version": 1, """ +
                        """"timeout_seconds": $timeoutSeconds}""",
                ).post("/api/v1/endpoints")
        withClue(endpoint.asString().take(CLUE)) { endpoint.statusCode shouldBe 201 }
        val endpointId = endpoint.jsonPath().getString("data.id")
        val route = "/api/v1/endpoints/$endpointId"
        release(route, json().get("$route/versions/1").jsonPath().getString("data.body_hash"))
        return endpointId
    }

    fun discardEndpointVersion(
        endpointId: String,
        version: Int,
    ) {
        val resp = json().post("/api/v1/endpoints/$endpointId/versions/$version/discard")
        withClue(resp.asString().take(CLUE)) { resp.statusCode shouldBe 200 }
    }

    fun retireEndpoint(endpointId: String) {
        discardEndpointVersion(endpointId, 1)
        execute("DELETE FROM published_endpoints WHERE id = '$endpointId'")
    }

    fun releaseEndpointVersion2(
        endpointId: String,
        pipelineName: String,
        pipelineVersion: Int = 1,
    ) {
        val route = "/api/v1/endpoints/$endpointId"
        val currentHash = json().get("$route/versions/1").jsonPath().getString("data.body_hash")
        val draft =
            json()
                .header("If-Match", currentHash)
                .body("""{"pipeline": "$pipelineName", "pipeline_version": $pipelineVersion}""")
                .put("$route/draft")
        withClue(draft.asString().take(CLUE)) { draft.statusCode shouldBe 200 }
        release(route, draft.jsonPath().getString("data.body_hash"))
    }

    fun mcpRaw(
        method: String,
        params: Map<String, Any?>,
    ): JsonNode {
        val body = mapper.writeValueAsString(mapOf("jsonrpc" to "2.0", "id" to 1, "method" to method, "params" to params))
        val raw =
            given()
                .port(port)
                .header("DP-API-Key", mcpKey)
                .contentType(ContentType.JSON)
                .accept("application/json, text/event-stream")
                .body(body)
                .`when`()
                .post("/mcp")
                .thenReturn()
                .asString()
        val envelope = raw.lineSequence().map { it.removePrefix("data:").trim() }.first { it.startsWith("{\"jsonrpc\"") }
        return mapper.readTree(envelope)
    }

    fun withCustomerAdvisoryLock(
        lockId: Long,
        block: () -> Unit,
    ) {
        DriverManager.getConnection(customer.jdbcUrl, customer.username, customer.password).use { conn ->
            conn.createStatement().use { it.execute("SELECT pg_advisory_lock($lockId)") }
            try {
                block()
            } finally {
                conn.createStatement().use { it.execute("SELECT pg_advisory_unlock($lockId)") }
            }
        }
    }

    fun createPipeline(
        name: String,
        node: Map<String, Any?>,
        parameters: Map<String, Any?>,
    ): Response =
        json()
            .body(
                mapper.writeValueAsString(
                    mapOf(
                        "schema_version" to 1,
                        "name" to name,
                        "display_name" to name,
                        "description" to "result references",
                        "parameters" to parameters,
                        "settings" to mapOf("result" to mapOf("cache" to true, "retention" to "SHORT")),
                        "nodes" to listOf(node),
                    ),
                ),
            ).post("/api/v1/pipelines")

    private fun release(
        route: String,
        hash: String,
    ) {
        val released = json().header("If-Match", hash).post("$route/release")
        withClue(released.asString().take(CLUE)) { released.statusCode shouldBe 200 }
    }

    private fun json() =
        given()
            .port(port)
            .contentType(ContentType.JSON)
            .asSession(session)
            .`when`()

    /** One published GET as [caller]; [path] is everything after `/api/r02/v1/`. */
    fun get(
        caller: Caller,
        path: String,
        pageRows: Int? = null,
        server: Int = port,
    ): Response {
        val request = given().port(server).header("DP-API-Key", caller.key)
        pageRows?.let { request.header("DP-Result-Page-Rows", it) }
        return request.`when`().get("/api/r02/v1/$path")
    }

    /** A served read that must answer 200, as its JSON. */
    fun served(
        caller: Caller,
        path: String,
        pageRows: Int? = null,
        server: Int = port,
    ): JsonNode {
        val answer = get(caller, path, pageRows, server)
        withClue(answer.asString().take(CLUE)) { answer.statusCode shouldBe 200 }
        return mapper.readTree(answer.asString())
    }

    /** A signed-in person's GET of an application route. */
    fun screen(
        route: String,
        server: Int = port,
        session: String = this.session,
    ): Response =
        given()
            .port(server)
            .asSession(session)
            .`when`()
            .get(route)

    fun cancel(
        executionId: String,
        server: Int = port,
    ): Response =
        given()
            .port(server)
            .asSession(session)
            .`when`()
            .delete("/api/v1/executions/$executionId")

    /** The raw bytes of a page read, for the CSV downloads. */
    fun download(
        caller: Caller,
        path: String,
        server: Int = port,
    ): HttpResponse<String> =
        http.send(
            HttpRequest.newBuilder(URI("http://localhost:$server/api/r02/v1/$path")).header("DP-API-Key", caller.key).build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    /** The execution's recorded events, oldest first, once [last] has been written: the log is written in batches. */
    fun events(
        executionId: String,
        last: String = "data_ready",
    ): List<String> {
        val deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos()
        var found = emptyList<String>()
        while (last !in found && System.nanoTime() < deadline) {
            found =
                rows("SELECT event_type FROM execution_events WHERE execution_id = '$executionId' ORDER BY event_id").map { it.single() }
            if (last !in found) Thread.sleep(POLL_MS)
        }
        return found
    }

    /** How many source statements the runs under [pipeline] finished: one `node_completed` per node run. */
    fun computations(pipeline: String): Int =
        scalar(
            "SELECT COUNT(*) FROM pipeline_executions e JOIN pipelines p ON p.id = e.pipeline_id " +
                "WHERE p.name = '$pipeline' AND jsonb_array_length(COALESCE(e.node_stats_json, '[]'::jsonb)) > 0",
        ).toInt()

    fun awaitStatus(
        executionId: String,
        wanted: String,
    ) {
        val deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos()
        var status = ""
        while (status != wanted && System.nanoTime() < deadline) {
            Thread.sleep(POLL_MS)
            status = scalar("SELECT status FROM pipeline_executions WHERE execution_id = '$executionId'")
        }
        withClue("status of $executionId") { status shouldBe wanted }
    }

    fun locator(executionId: String): String = scalar("SELECT locator FROM execution_result_references WHERE execution_id = '$executionId'")

    fun scalar(sql: String): String = rows(sql).singleOrNull()?.single().orEmpty()

    fun rows(sql: String): List<List<String>> =
        onMetadata { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(sql).use { rs ->
                    generateSequence { if (rs.next()) (1..rs.metaData.columnCount).map { rs.getString(it).orEmpty() } else null }.toList()
                }
            }
        }

    fun execute(sql: String): Int = onMetadata { connection -> connection.createStatement().use { it.executeUpdate(sql) } }

    fun onCustomer(sql: String) {
        DriverManager.getConnection(customer.jdbcUrl, customer.username, customer.password).use { connection ->
            connection.createStatement().use { it.execute(sql) }
        }
    }

    fun redis(vararg command: String): String {
        val result = redis.execInContainer("redis-cli", *command)
        check(result.exitCode == 0) { "redis-cli ${command.first()} failed: ${result.stderr}" }
        return result.stdout.trim()
    }

    /** Every cached result and pointer gone, the restore marker kept: lost bytes, not a restored Redis (#1289 D6). */
    fun dropCachedBytes() = redisKeys("dp:cache:*").filter { it != RESTORE_MARKER }.forEach { redis("DEL", it) }

    fun redisKeys(pattern: String): List<String> = redis("--scan", "--pattern", pattern).lines().filter { it.isNotBlank() }.sorted()

    private fun <T> onMetadata(block: (Connection) -> T): T =
        DriverManager.getConnection(metadata.jdbcUrl, metadata.username, metadata.password).use(block)

    private fun Connection.update(
        sql: String,
        vararg values: Any?,
    ) {
        prepareStatement(sql).use { statement ->
            values.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeUpdate()
        }
    }

    companion object {
        const val ROWS = 240
        const val RESTORE_MARKER = "dp:cache:restore-state"
        private const val SOURCE = "r02_customer"
        private const val CLUE = 500
        private const val POLL_MS = 100L
    }
}

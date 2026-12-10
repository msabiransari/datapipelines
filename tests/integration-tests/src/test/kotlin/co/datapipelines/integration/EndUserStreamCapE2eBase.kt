package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.integration.E2eSession.asSession
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.response.Response
import io.restassured.specification.RequestSpecification
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ApplicationContext
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.net.Socket
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * **#1136 — the concurrent dashboard-stream budgets on the wire**, shared by one class per budget configuration: the
 * per-user cap is 2 in all of them, and each class sets the person's and the key's.
 *
 * It boots the real application, seeds TWO bound `dashboard` keys that one admin issued (each with its own service
 * identity, as production provisions them), and holds REAL refresh streams open on raw sockets. The boards are a
 * PLAIN one, whose data ignores the end user, and a READING one, whose source declares `end_user_id`; both sources
 * hang, so a stream stays open until its socket closes. A third board answers at once and reads the end user.
 *
 * After every test the sockets close and the instance must return to baseline: no open stream, no pending
 * reservation, no start marker.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
    classes = [DatapipelinesApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        // The walk sends many requests; none of its refusals is the request limiter's.
        "datapipelines.rate-limit.requests-per-second=100000",
        "datapipelines.rate-limit.requests-per-minute=1000000",
        // Nor the scheduler's: a workspace runs four refreshes by default, below what these budgets admit together.
        "datapipelines.dashboards.admission.max-concurrent-refreshes-per-workspace=40",
        "datapipelines.sse.max-streams-per-user=2",
        // A 1 s grace noticed by a 1 s tick, so a closed hold is dropped promptly.
        "datapipelines.sse.disconnect-grace-seconds=1",
        "datapipelines.sse.heartbeat-interval-seconds=1",
    ],
)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
@Suppress("TooManyFunctions") // one fixture, as the sibling E2Es are
abstract class EndUserStreamCapE2eBase(
    /** Names this class's workspace, people, keys and artifacts apart from its siblings': one database serves them all. */
    private val tag: String,
) {
    @LocalServerPort
    private var port: Int = 0

    @Autowired
    private lateinit var context: ApplicationContext

    /** One held stream: the socket that keeps it open, and what it has said so far. */
    protected class Held(
        val socket: Socket,
        val frames: String,
    )

    /** The streams this test holds open; closed in [drainStreams]. */
    protected val held = mutableListOf<Held>()

    private val mapper = ObjectMapper()

    private val workspaceId = id("workspace")
    private val adminId = id("admin")
    private val authorId = id("author")
    private val viewerId = id("viewer")
    protected val plainBoard = id("plain")
    protected val readingBoard = id("reading")
    private val quickBoard = id("quick")
    private val configurations = mutableMapOf<String, String>()
    private var hungPipelineId = ""

    /** Two dashboard keys of one issuer: the admin minted both, and each acts as its own service identity. */
    protected val keyOne = E2eAuth.generateKey("$tag-key-one", ownerId = id("key-one"))
    protected val keyTwo = E2eAuth.generateKey("$tag-key-two", ownerId = id("key-two"))

    private val admin get() = E2eSession.jwt(JWT_SECRET, adminId, "$tag-admin@e2e.test", tag)

    /** The "View as" member: an author, so a holder of `dashboard.view_as` and no super admin. */
    protected val author get() = E2eSession.jwt(JWT_SECRET, authorId, "$tag-author@e2e.test", tag)
    protected val viewer get() = E2eSession.jwt(JWT_SECRET, viewerId, "$tag-viewer@e2e.test", tag)

    private fun id(name: String): String = UUID.nameUUIDFromBytes("1136-$tag-$name".toByteArray()).toString()

    // ---- the instance's own counts ----------------------------------------------------------

    private fun count(
        bean: String,
        getter: String,
    ): Int = context.getBean(bean).let { it.javaClass.getMethod(getter).invoke(it) as Int }

    protected fun openStreams(): Int = count("refreshStreamRegistry", "getActiveStreams")

    /** Starts that hold a place and have not opened: an open-stream count alone cannot see one leak. */
    private fun pendingStarts(): Int = count("refreshStreamRegistry", "getPendingReservations")

    private fun startMarkers(): String {
        val keys = SharedE2e.redis.execInContainer("redis-cli", "KEYS", "dp:refresh-start*:$workspaceId:*")
        withClue(keys.stderr) { keys.exitCode shouldBe 0 }
        return keys.stdout.trim()
    }

    /** What the per-user cap counts of this user's refresh streams. */
    protected fun countedPerUser(user: String): Int =
        context.getBean("refreshStreamRegistry").let {
            it.javaClass.getMethod("activeStreamsFor", UUID::class.java).invoke(it, UUID.fromString(user)) as Int
        }

    protected fun awaitUntil(
        what: String,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "timed out waiting until $what" }
            Thread.sleep(POLL_MILLIS)
        }
    }

    protected fun awaitOpen(streams: Int) = awaitUntil("$streams refresh streams are open") { openStreams() == streams }

    @AfterEach
    fun drainStreams() {
        held.forEach { runCatching { it.socket.close() } }
        held.clear()
        awaitUntil("every stream, pending start and start marker is gone") {
            openStreams() == 0 && pendingStarts() == 0 && count("executionStreamRegistry", "getActiveStreams") == 0 && startMarkers() == ""
        }
    }

    @Test
    @Order(1)
    fun `fixture - one workspace, its people, three released boards and two bound dashboard keys`() {
        seedPeople()
        registerDatasource()
        createAndReleaseTemplate("$tag/tpl/hung.sql", "SELECT 1 AS x FROM pg_sleep(120)")
        createAndReleaseTemplate("$tag/tpl/reading.sql", "SELECT 1 AS x FROM pg_sleep(120) WHERE CAST(:end_user_id AS TEXT) <> ''")
        createAndReleaseTemplate("$tag/tpl/quick.sql", "SELECT 1 AS x WHERE CAST(:end_user_id AS TEXT) <> ''")
        hungPipelineId = createAndReleasePipeline("hung", emptyMap())
        createAndReleasePipeline("reading", END_USER)
        createAndReleasePipeline("quick", END_USER)
        val visualization = seedVisualization()
        seedBoard(plainBoard, "hung", visualization)
        seedBoard(readingBoard, "reading", visualization)
        seedBoard(quickBoard, "quick", visualization)
        bindKeys()
    }

    // ---- callers ----------------------------------------------------------------------------

    /** Who asks: the headers that authenticate a raw request, and the same on a rest-assured one. */
    protected class Caller(
        val raw: List<Pair<String, String>>,
        val on: (RequestSpecification) -> RequestSpecification,
    )

    protected fun key(key: E2eAuth.SeededKey) = Caller(listOf("DP-API-Key" to key.plaintext)) { it.header("DP-API-Key", key.plaintext) }

    protected fun session(jwt: String) =
        Caller(
            listOf("Cookie" to E2eSession.cookieHeader(jwt), E2eSession.CSRF_HEADER to E2eSession.CSRF_TOKEN),
        ) { it.asSession(jwt) }

    /** A refresh streamed to `refresh_started` on its own socket, which then stays open; no frame names the person. */
    protected fun hold(
        caller: Caller,
        person: String?,
        board: String = plainBoard,
    ): Held {
        val headers = caller.raw + listOfNotNull(person?.let { "DP-End-User-Id" to it })
        val stream = open("/api/v1/dashboards/$board/runtime/visualizations", refreshBody(board), headers, "refresh_started")
        withClue("no frame names an end user") { PEOPLE.forEach { stream.frames shouldNotContain it } }
        return stream.also(held::add)
    }

    /** An execution streamed to `execution_started`, then held: the member's stream of another family. */
    protected fun holdExecution(jwt: String) {
        held +=
            open(
                "/api/v1/pipelines/$hungPipelineId/execute",
                """{"parameters":{}}""",
                session(jwt).raw,
                "execution_started",
            )
    }

    /** One refresh answered whole: a refusal's envelope, or a finished refresh's frames. */
    protected fun refresh(
        caller: Caller,
        vararg people: String,
        board: String = plainBoard,
    ): Response =
        caller
            .on(given().port(port))
            .also { request -> people.forEach { request.header("DP-End-User-Id", it) } }
            .contentType(ContentType.JSON)
            .accept("text/event-stream")
            .body(refreshBody(board))
            .post("/api/v1/dashboards/$board/runtime/visualizations")

    /** The board that answers at once, run to its end for [person]. */
    protected fun runQuick(
        caller: Caller,
        person: String,
    ): Response = refresh(caller, person, board = quickBoard)

    private fun refreshBody(board: String): String =
        """{"refresh_id": "${UUID.randomUUID()}", "instance_id": "$INSTANCE", """ +
            """"configuration_id": "${configurations.getValue(board)}", """ +
            """"scope": "all", "selections": {}, "parameter_revision": 1, "targets": []}"""

    /** Every header and byte of [response] without any end user's id in it. */
    private fun namesNobody(response: Response) {
        val everything = response.headers.joinToString("\n") + response.asString()
        PEOPLE.forEach { everything shouldNotContain it }
    }

    /**
     * The concurrent-streams 429 of [scope], whole: its code, exactly three details, both of its texts, no
     * `Retry-After`, and no end user's id in any header or byte of it.
     */
    protected fun refused(
        response: Response,
        scope: String,
        limit: Int,
    ) = withClue(response.asString().take(EXCERPT)) {
        val (message, userMessage) = TEXTS.getValue(scope)
        // The id first, alone: a refusal that names the person fails HERE, on the value, whatever else is wrong with it.
        namesNobody(response)
        response.statusCode shouldBe 429
        response.jsonPath().getString("error.code") shouldBe "rate_limit.exceeded"
        response.jsonPath().getMap<String, Any?>("error.details") shouldBe
            mapOf("limit" to limit, "window" to "concurrent_streams", "scope" to scope)
        response.jsonPath().getString("error.message") shouldBe message.format(limit)
        response.jsonPath().getString("error.user_message") shouldBe userMessage
        response.header("Retry-After") shouldBe null
    }

    /** The persisted `dashboard.view_as` rows of [board], by the person they name. */
    protected fun viewAsAudits(board: String = plainBoard): List<String> =
        rows(
            "SELECT details_json ->> 'end_user_id' FROM audit_log WHERE event = 'dashboard.view_as' " +
                "AND details_json ->> 'dashboard_id' = '$board' ORDER BY id",
        )

    private fun open(
        path: String,
        body: String,
        headers: List<Pair<String, String>>,
        marker: String,
    ): Held {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val socket = Socket("localhost", port).apply { soTimeout = SOCKET_TIMEOUT_MS }
        val head =
            buildString {
                append("POST $path HTTP/1.1\r\n")
                append("Host: localhost:$port\r\n")
                append("Content-Type: application/json\r\n")
                append("Accept: text/event-stream\r\n")
                headers.forEach { (name, value) -> append("$name: $value\r\n") }
                append("Content-Length: ${bytes.size}\r\n\r\n")
            }
        socket.getOutputStream().apply {
            write(head.toByteArray(Charsets.US_ASCII))
            write(bytes)
            flush()
        }
        return Held(socket, readUntil(socket, marker))
    }

    private fun readUntil(
        socket: Socket,
        marker: String,
    ): String {
        val seen = StringBuilder()
        val buffer = ByteArray(BUFFER_BYTES)
        while (!seen.contains(marker)) {
            val read = socket.getInputStream().read(buffer)
            check(read >= 0) { "the stream ended before '$marker': ${seen.take(EXCERPT)}" }
            seen.append(String(buffer, 0, read, Charsets.UTF_8))
            // A refusal keeps the connection open: say so at once instead of waiting for a frame that never comes.
            withClue(seen) { seen.startsWith("HTTP/1.1 200") shouldBe true }
        }
        return seen.toString()
    }

    // ---- fixture ----------------------------------------------------------------------------

    private fun seedPeople() {
        sql("INSERT INTO workspaces (id, name, display_name) VALUES ('$workspaceId', '$tag', 'End-user stream cap E2E')")
        val people =
            listOf(
                Triple(adminId, "admin", "human"),
                Triple(authorId, "author", "human"),
                Triple(viewerId, "viewer", "human"),
                Triple(keyOne.ownerId, "key-one", "service"),
                Triple(keyTwo.ownerId, "key-two", "service"),
            ).joinToString { (id, name, kind) ->
                val provider = if (kind == "service") "key" else "test"
                "('$id', '$tag-$name@e2e.test', '$name', '$provider', '$tag-$name-sub', TRUE, ${name == "admin"}, '$kind')"
            }
        sql("INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin, kind) VALUES $people")
        sql(
            "INSERT INTO workspace_members (workspace_id, user_id, role) VALUES ('$workspaceId', '$adminId', 'workspace_admin'), " +
                "('$workspaceId', '$authorId', 'author'), ('$workspaceId', '$viewerId', 'viewer')",
        )
    }

    private fun asAdmin(): RequestSpecification = given().port(port).asSession(admin).contentType(ContentType.JSON)

    private fun created(response: Response): Response =
        withClue(response.asString().take(EXCERPT)) { response.also { it.statusCode shouldBe 201 } }

    private fun registerDatasource() {
        val source = SharedE2e.scratchDatabase("${tag}_source")
        created(
            asAdmin()
                .body(
                    """{"name":"$tag-src","display_name":"End-user stream cap source","dialect":"POSTGRES",""" +
                        """"jdbc_url":"${source.jdbcUrl}","username":"${source.username}","password":"${source.password}"}""",
                ).post("/api/v1/datasources"),
        )
    }

    private fun createAndReleaseTemplate(
        name: String,
        body: String,
    ) {
        val template =
            mapOf(
                "id" to name,
                "dialect" to "POSTGRES",
                "display_name" to name,
                "description" to "",
                "imports" to emptyList<String>(),
                "body" to body,
            )
        created(asAdmin().body(mapper.writeValueAsString(template)).post("/api/v1/templates"))
        sql(
            "UPDATE template_versions SET status = 'RELEASED', released_at = NOW(), released_by = '$adminId' " +
                "WHERE version = 1 AND template_id = (SELECT id FROM templates WHERE workspace_id = '$workspaceId' AND name = '$name')",
        )
    }

    private fun createAndReleasePipeline(
        name: String,
        parameters: Map<String, Any>,
    ): String {
        val node =
            mapOf(
                "id" to "read",
                "description" to "the end-user cap source",
                "type" to "DQL",
                "source" to "$tag-src",
                "template" to mapOf("id" to "$tag/tpl/$name.sql", "version" to 1),
                "output" to mapOf("target" to "caller"),
                "depends_on" to emptyList<String>(),
            )
        val pipeline =
            mapOf(
                "schema_version" to 1,
                "name" to "$tag/pipelines/$name",
                "display_name" to name,
                "description" to "end-user stream cap E2E",
                "parameters" to parameters,
                "nodes" to listOf(node),
            )
        val response = created(asAdmin().body(mapper.writeValueAsString(pipeline)).post("/api/v1/pipelines"))
        val pipelineId = response.jsonPath().getString("data.id")
        sql(
            "UPDATE pipeline_versions SET status = 'RELEASED', released_at = NOW(), released_by = '$adminId' " +
                "WHERE version = 1 AND pipeline_id = '$pipelineId'",
        )
        sql("UPDATE pipelines SET current_version = 1 WHERE id = '$pipelineId'")
        return pipelineId
    }

    private fun seedVisualization(): String {
        val visualizationId = id("visualization")
        val name = "$tag/charts/table"
        sql(
            "INSERT INTO visualizations (id, workspace_id, name, display_name, description, current_version, created_by) " +
                "VALUES ('$visualizationId', '$workspaceId', '$name', 'table', '', 1, '$adminId')",
        )
        sql(
            "INSERT INTO visualization_versions " +
                "(visualization_id, version, body_json, status, body_hash, released_at, released_by, created_by) " +
                "VALUES ('$visualizationId', 1, '$VISUALIZATION_BODY'::jsonb, 'RELEASED', 'seeded-$visualizationId', NOW(), " +
                "'$adminId', '$adminId')",
        )
        return name
    }

    private fun seedBoard(
        board: String,
        source: String,
        visualization: String,
    ) {
        val body =
            """{"display_name":"$source","sources":[{"name":"s1","pipeline":{"name":"$tag/pipelines/$source","version":1},""" +
                """"parameters":{}}],"visualizations":[{"name":"v","type":"visualization",""" +
                """"visualization":{"name":"$visualization","version":1},"inputs":{"main":{"source":"s1"}}}],"layout":{}}"""
        sql(
            "INSERT INTO dashboards (id, workspace_id, name, display_name, description, current_version, created_by) " +
                "VALUES ('$board', '$workspaceId', '$tag/boards/$source', '$source', '', 1, '$adminId')",
        )
        sql(
            "INSERT INTO dashboard_versions (dashboard_id, version, body_json, status, body_hash, released_at, released_by, created_by) " +
                "VALUES ('$board', 1, '$body'::jsonb, 'RELEASED', 'seeded-$board', NOW(), '$adminId', '$adminId')",
        )
    }

    private fun bindKeys() {
        listOf(keyOne, keyTwo).forEach { key ->
            sql(
                "INSERT INTO api_keys (id, user_id, created_by, name, key_hash, workspace_id, kind, role) " +
                    "VALUES ('${key.id}', '${key.ownerId}', '$adminId', '${key.name}', '${key.hash}', '$workspaceId', " +
                    "'dashboard', 'dashboard_viewer')",
            )
            created(
                asAdmin().body("""{"api_key_id": "${key.id}", "name_prefix": "$tag/boards"}""").post("/api/v1/dashboards/bindings"),
            )
        }
        listOf(plainBoard, readingBoard, quickBoard).forEach { board ->
            val config =
                given()
                    .port(port)
                    .header("DP-API-Key", keyOne.plaintext)
                    .get("/api/v1/dashboards/$board/runtime/config")
            withClue(config.asString().take(EXCERPT)) { config.statusCode shouldBe 200 }
            val body: JsonNode = mapper.readTree(config.asString())
            configurations[board] = body["data"]["configuration_id"].asText()
        }
    }

    // ---- database helpers -------------------------------------------------------------------

    private fun sql(statement: String) {
        connection().use { connection -> connection.createStatement().use { it.execute(statement) } }
    }

    private fun rows(query: String): List<String> =
        connection().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(query).use { rs -> generateSequence { if (rs.next()) rs.getString(1) else null }.toList() }
            }
        }

    private fun connection() =
        DriverManager.getConnection(SharedE2e.postgres.jdbcUrl, SharedE2e.postgres.username, SharedE2e.postgres.password)

    protected companion object {
        const val EXCERPT = 600
        private const val WAIT_SECONDS = 60L
        private const val POLL_MILLIS = 100L
        private const val SOCKET_TIMEOUT_MS = 30_000
        private const val BUFFER_BYTES = 4_096
        private const val INSTANCE = "44444444-4444-4444-8444-444444444444"

        private val END_USER = mapOf("end_user_id" to mapOf("type" to "STRING", "required" to true))

        private const val VISUALIZATION_BODY =
            """{"display_name":"V","renderer":{"kind":"table","version":"1"},""" +
                """"inputs":{"main":{"columns":[{"name":"x","type":"INTEGER","nullable":false}]}},"config":{},"bindings":{"cells.x":"x"}}"""

        /** End-user ids: visible ASCII, deliberately NOT UUIDs (the header admits any string). */
        const val ALICE = "person-alice-7a1"
        const val BOB = "person-bob-7b2"
        const val CAROL = "person-carol-7c3"
        const val DAVE = "person-dave-7d4"
        const val EVE = "person-eve-7e5"
        private val PEOPLE = listOf(ALICE, BOB, CAROL, DAVE, EVE)

        /** The technical and the person's sentence of each scope; `user` keeps the ones it always had, byte for byte. */
        private val TEXTS =
            mapOf(
                "end_user" to
                    (
                        "Per-end-user limit of %d concurrent dashboard streams reached." to
                            "Too many dashboards are loading for this person. Try again in a moment."
                    ),
                "key" to
                    (
                        "Per-key limit of %d concurrent dashboard streams reached." to
                            "Too many dashboards are loading in this application. Try again in a moment."
                    ),
                "user" to
                    (
                        "Per-user limit of %d concurrent execution streams reached." to
                            "You're sending requests faster than we allow. Wait a moment and try again."
                    ),
            )

        private val JWT_SECRET = E2eSession.newSecret()

        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) {
            registry.add("management.server.port") { "0" }
            registry.add("spring.datasource.url") { SharedE2e.postgres.jdbcUrl }
            registry.add("spring.datasource.username") { SharedE2e.postgres.username }
            registry.add("spring.datasource.password") { SharedE2e.postgres.password }
            registry.add("datapipelines.redis.password") { "" }
            registry.add("datapipelines.redis.host") { SharedE2e.redisHost }
            registry.add("datapipelines.redis.port") { SharedE2e.redisPort }
            registry.add("datapipelines.jwt.secret") { JWT_SECRET }
            registry.add("datapipelines.db.encryption-key") { E2eSession.newSecret() }
            registry.add("datapipelines.auth.local.enabled") { "true" }
            registry.add("datapipelines.scheduler.enabled") { "false" }
        }
    }
}

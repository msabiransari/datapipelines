package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.integration.E2eSession.asSession
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.response.Response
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
 * **#1136 — the three concurrent dashboard-stream budgets on the wire: per end user, per key,
 * and the legacy per-user cap an identified stream escapes.**
 *
 * The refresh route's reserve runs BEFORE any costly work and counts an identified dashboard key
 * — one presenting `DP-API-Key` with a well-formed `DP-End-User-Id` — against the person's
 * budget (`sse.max-streams-per-end-user`) and the key's aggregate
 * (`sse.max-streams-per-dashboard-key`) instead of the legacy per-user cap. A member naming an
 * end user (view-as) rides the legacy cap too, and the early legacy check keeps its place ahead
 * of the header errors.
 *
 * This walk boots the real application, mints and binds a REAL dashboard key, holds REAL
 * refresh streams open on raw sockets (the hung source never completes), and asserts the 429
 * envelope of each budget on the wire: the scope, the limit, the person sentence at the new
 * scopes, the catalog sentence kept byte for byte at the `user` scope, and — the no-echo rule —
 * that the end user's id appears NOWHERE in the refusal. Non-vacuity is the production
 * registry's own count read by name before every refusal; freeing a person's slot admits them
 * again, proving the reservation is released on disconnect and nothing leaked.
 *
 * NOT here: the atomicity of the check-then-open admission (reserve is under a lock; the suite
 * makes no concurrent-admission claim), the request-rate limiter (raised out of the way), the
 * evaluation family (its registry is untouched by #1136 — the unit suite pins the shared
 * accounting there).
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
    classes = [DatapipelinesApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        // The walk sends many requests; none of its refusals is the §12 request limiter's.
        "datapipelines.rate-limit.requests-per-second=100000",
        "datapipelines.rate-limit.requests-per-minute=1000000",
    ],
)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
@Suppress("LargeClass", "TooManyFunctions") // one walk over one fixture, as the sibling E2Es are
class DashboardEndUserStreamCapE2eTest {
    @LocalServerPort
    private var port: Int = 0

    @Autowired
    private lateinit var context: ApplicationContext

    /** The raw sockets this test holds open to keep a stream registered; closed in [drainStreams]. */
    private val held = mutableListOf<Socket>()

    private val mapper = ObjectMapper()

    // ---- the production registry's own counts, by bean name (module-structure §4.2) --------

    private fun activeTotal(bean: String): Int =
        context.getBean(bean).let { it.javaClass.getMethod("getActiveStreams").invoke(it) as Int }

    private fun activeFor(
        bean: String,
        user: String,
    ): Int =
        context.getBean(bean).let {
            it.javaClass.getMethod("activeStreamsFor", UUID::class.java).invoke(it, UUID.fromString(user)) as Int
        }

    private fun awaitUntil(
        what: String,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "timed out waiting until $what" }
            Thread.sleep(POLL_MILLIS)
        }
    }

    @AfterEach
    fun drainStreams() {
        held.forEach { runCatching { it.close() } }
        held.clear()
        awaitUntil("the refresh registry drains") { activeTotal("refreshStreamRegistry") == 0 }
    }

    // ---- the walk -------------------------------------------------------------------------

    @Test
    @Order(1)
    fun `fixture - one workspace, a hung source, a released board and a bound dashboard key`() {
        seedPeople()
        registerDatasource()
        createAndReleaseTemplate(HUNG_TEMPLATE, HUNG_SQL)
        createAndReleasePipeline(HUNG_PIPELINE, HUNG_TEMPLATE)
        seedBoard(DASHBOARD)
        bindKey()
    }

    @Test
    @Order(2)
    fun `the per-person budget saturates with scope end_user and another person on the same key is unaffected`() {
        holdKeyRefresh(ALICE)
        holdKeyRefresh(ALICE)
        awaitUntil("two identified refresh streams are registered") {
            activeTotal("refreshStreamRegistry") == TWO
        }

        val refused = refusedKeyRefresh(ALICE)
        withClue(refused.asString().take(EXCERPT)) {
            refused.statusCode shouldBe 429
            refused.jsonPath().getString("error.code") shouldBe "rate_limit.exceeded"
            refused.jsonPath().getString("error.details.window") shouldBe "concurrent_streams"
            refused.jsonPath().getString("error.details.scope") shouldBe "end_user"
            refused.jsonPath().getInt("error.details.limit") shouldBe TWO
            refused.jsonPath().getString("error.user_message") shouldBe
                "Too many dashboards are loading for this person. Try again in a moment."
            refused.jsonPath().getMap<String, Any?>("error.details").size shouldBe THREE
            // The no-echo rule (#1136 D3/G3): the id is in the request, never in the refusal.
            refused.asString() shouldNotContain ALICE
        }

        // A different person of the SAME key reserves: the refusal was the person's, not the key's.
        holdKeyRefresh(BOB)
        awaitUntil("the key carries the second person's stream") { activeTotal("refreshStreamRegistry") == THREE }
    }

    @Test
    @Order(3)
    fun `a freed person slot admits the same person again - the reservation is released on disconnect`() {
        holdKeyRefresh(ALICE)
        awaitUntil("one identified refresh stream is registered") { activeTotal("refreshStreamRegistry") == 1 }

        held.removeAt(0).close()
        awaitUntil("the freed stream drains through the disconnect grace") {
            activeTotal("refreshStreamRegistry") == 0
        }

        holdKeyRefresh(ALICE)
        awaitUntil("the same person reserves again after the slot was freed") {
            activeTotal("refreshStreamRegistry") == 1
        }
    }

    @Test
    @Order(4)
    fun `the key-wide budget saturates across distinct persons while identified streams stay out of the legacy cap`() {
        listOf(ALICE, BOB, CAROL, DAVE).forEach { person ->
            holdKeyRefresh(person)
        }
        awaitUntil("four distinct persons hold one stream each on the key") {
            activeTotal("refreshStreamRegistry") == FOUR
        }

        // The legacy cap is 2 on this instance: four IDENTIFIED streams of the same key owner
        // counted against it would have refused the third open — this count IS the exclusion floor.
        withClue("identified streams ride no legacy budget") {
            activeFor("refreshStreamRegistry", KEY_OWNER_ID) shouldBe 0
        }

        val keyRefused = refusedKeyRefresh(EVE)
        withClue(keyRefused.asString().take(EXCERPT)) {
            keyRefused.statusCode shouldBe 429
            keyRefused.jsonPath().getString("error.details.scope") shouldBe "key"
            keyRefused.jsonPath().getInt("error.details.limit") shouldBe FOUR
            keyRefused.jsonPath().getString("error.user_message") shouldBe
                "Too many dashboards are loading in this application. Try again in a moment."
            keyRefused.asString() shouldNotContain EVE
        }

        // A person below their own budget is refused by the KEY's aggregate all the same.
        val personBelow = refusedKeyRefresh(ALICE)
        withClue(personBelow.asString().take(EXCERPT)) {
            personBelow.jsonPath().getString("error.details.scope") shouldBe "key"
        }
    }

    @Test
    @Order(5)
    fun `a member naming an end user rides the legacy budget - and the early 429 keeps its place over the header errors`() {
        // Three DIFFERENT ids: each (caller, person) pair holds at most one stream, so the per-person
        // budget never binds and the LEGACY per-user cap (2 here) is the budget this scenario proves.
        holdMemberRefresh(ADMIN, ALICE)
        holdMemberRefresh(ADMIN, BOB)
        awaitUntil("two view-as streams are registered on the member") {
            activeTotal("refreshStreamRegistry") == TWO && activeFor("refreshStreamRegistry", ADMIN_ID) == TWO
        }

        val refused = refusedMemberRefresh(ADMIN, CAROL)
        withClue(refused.asString().take(EXCERPT)) {
            refused.statusCode shouldBe 429
            refused.jsonPath().getString("error.details.scope") shouldBe "user"
            refused.jsonPath().getInt("error.details.limit") shouldBe TWO
            // The `user` scope keeps the catalog's sentence byte for byte (#1136 D3).
            refused.jsonPath().getString("error.user_message") shouldBe
                "You're sending requests faster than we allow. Wait a moment and try again."
        }

        // A malformed header does NOT demote the refusal to the 400 header error: the early
        // legacy cap fires first (D6 precedence), exactly as for a headerless request.
        val malformed = refusedMemberRefresh(ADMIN, "bad value")
        withClue(malformed.asString().take(EXCERPT)) {
            malformed.statusCode shouldBe 429
            malformed.jsonPath().getString("error.code") shouldBe "rate_limit.exceeded"
            malformed.jsonPath().getString("error.details.window") shouldBe "concurrent_streams"
        }
    }

    // ---- stream holders -------------------------------------------------------------------

    /** The refresh route's body: the hung source, one selection-free scope-all start. */
    private fun refreshBody(): String =
        """{"refresh_id": "${uuid()}", "instance_id": "$INSTANCE", "configuration_id": "$configId", """ +
            """"scope": "all", "selections": {}, "parameter_revision": 1, "targets": []}"""

    /** A dashboard-key refresh streamed to `refresh_started` on its own socket; the socket is the hold. */
    private fun holdKeyRefresh(endUser: String) {
        hold(refreshBody(), listOf("DP-API-Key" to KEY.plaintext, "DP-End-User-Id" to endUser))
    }

    /** A dashboard-key refresh POSTed through rest-assured, for the refusal envelope. */
    private fun refusedKeyRefresh(endUser: String): Response =
        given()
            .port(port)
            .header("DP-API-Key", KEY.plaintext)
            .header("DP-End-User-Id", endUser)
            .contentType(ContentType.JSON)
            .accept("text/event-stream")
            .body(refreshBody())
            .post("/api/v1/dashboards/$DASHBOARD/runtime/visualizations")

    /** A member's refresh with `DP-End-User-Id` (view-as) streamed to `refresh_started`; the socket is the hold. */
    private fun holdMemberRefresh(
        session: String,
        endUser: String,
    ) {
        hold(
            refreshBody(),
            listOf(
                "Cookie" to E2eSession.cookieHeader(session),
                E2eSession.CSRF_HEADER to E2eSession.CSRF_TOKEN,
                "DP-End-User-Id" to endUser,
            ),
        )
    }

    /** A member's refresh POSTed through rest-assured, for the refusal envelope. */
    private fun refusedMemberRefresh(
        session: String,
        endUser: String,
    ): Response =
        given()
            .port(port)
            .asSession(session)
            .header("DP-End-User-Id", endUser)
            .contentType(ContentType.JSON)
            .accept("text/event-stream")
            .body(refreshBody())
            .post("/api/v1/dashboards/$DASHBOARD/runtime/visualizations")

    /**
     * The honest browser-tab model for a HELD stream: a hand-written HTTP/1.1 POST whose socket
     * the test owns, read to `refresh_started` so the stream is proven registered.
     */
    private fun hold(
        body: String,
        headers: List<Pair<String, String>>,
    ) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val socket = Socket("localhost", port).apply { soTimeout = SOCKET_TIMEOUT_MS }
        val head =
            buildString {
                append("POST /api/v1/dashboards/$DASHBOARD/runtime/visualizations HTTP/1.1\r\n")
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
        readUntil(socket, "refresh_started")
        held += socket
    }

    private fun readUntil(
        socket: Socket,
        marker: String,
    ) {
        val seen = StringBuilder()
        val buffer = ByteArray(BUFFER_BYTES)
        while (!seen.contains(marker)) {
            val read = socket.getInputStream().read(buffer)
            check(read >= 0) { "the stream ended before '$marker': ${seen.take(EXCERPT)}" }
            seen.append(String(buffer, 0, read, Charsets.UTF_8))
        }
    }

    // ---- fixture --------------------------------------------------------------------------

    private var configId: String = ""

    private fun seedPeople() {
        sql("INSERT INTO workspaces (id, name, display_name) VALUES ('$WORKSPACE_ID', '$WORKSPACE', 'End-user stream cap E2E')")
        sql(
            """
            INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin, kind) VALUES
                ('$ADMIN_ID', '$ADMIN_EMAIL', 'Eucap Admin', 'test', 'eucap-admin-sub', TRUE, TRUE, 'human'),
                ('$KEY_OWNER_ID', '$KEY_OWNER_EMAIL', 'Eucap Key', 'key', '$KEY_ID_SUBJECT', TRUE, FALSE, 'service')
            """.trimIndent(),
        )
        sql(
            """
            INSERT INTO workspace_members (workspace_id, user_id, role) VALUES
                ('$WORKSPACE_ID', '$ADMIN_ID', 'workspace_admin')
            """.trimIndent(),
        )
    }

    private fun registerDatasource() {
        val source = SharedE2e.scratchDatabase("eucap_source")
        val created =
            given()
                .port(port)
                .asSession(ADMIN)
                .contentType(ContentType.JSON)
                .body(
                    """{"name":"$DATASOURCE","display_name":"End-user stream cap source","dialect":"POSTGRES",""" +
                        """"jdbc_url":"${source.jdbcUrl}","username":"${source.username}","password":"${source.password}"}""",
                ).post("/api/v1/datasources")
        withClue(created.asString().take(EXCERPT)) { created.statusCode shouldBe 201 }
    }

    private fun createAndReleaseTemplate(
        id: String,
        body: String,
    ) {
        val response =
            given()
                .port(port)
                .asSession(ADMIN)
                .contentType(ContentType.JSON)
                .body(
                    mapper.writeValueAsString(
                        mapOf(
                            "id" to id,
                            "dialect" to "POSTGRES",
                            "display_name" to id,
                            "description" to "",
                            "imports" to emptyList<String>(),
                            "body" to body,
                        ),
                    ),
                ).post("/api/v1/templates")
        withClue("template $id: ${response.asString().take(EXCERPT)}") { response.statusCode shouldBe 201 }
        sql(
            "UPDATE template_versions SET status = 'RELEASED', released_at = NOW(), released_by = '$ADMIN_ID' " +
                "WHERE version = 1 AND template_id = (SELECT id FROM templates WHERE workspace_id = '$WORKSPACE_ID' AND name = '$id')",
        )
    }

    private fun createAndReleasePipeline(
        name: String,
        template: String,
    ): String {
        val node =
            mapOf(
                "id" to "read",
                "description" to "the end-user cap source",
                "type" to "DQL",
                "source" to DATASOURCE,
                "template" to mapOf("id" to template, "version" to 1),
                "output" to mapOf("target" to "caller"),
                "depends_on" to emptyList<String>(),
            )
        val created =
            given()
                .port(port)
                .asSession(ADMIN)
                .contentType(ContentType.JSON)
                .body(
                    mapper.writeValueAsString(
                        mapOf(
                            "schema_version" to 1,
                            "name" to name,
                            "display_name" to name,
                            "description" to "end-user stream cap E2E",
                            "parameters" to emptyMap<String, Any>(),
                            "nodes" to listOf(node),
                        ),
                    ),
                ).post("/api/v1/pipelines")
        withClue("pipeline $name: ${created.asString().take(EXCERPT)}") { created.statusCode shouldBe 201 }
        sql(
            "UPDATE pipeline_versions SET status = 'RELEASED', released_at = NOW(), released_by = '$ADMIN_ID' " +
                "WHERE version = 1 AND pipeline_id = (SELECT id FROM pipelines WHERE name = '$name' AND workspace_id = '$WORKSPACE_ID')",
        )
        sql("UPDATE pipelines SET current_version = 1 WHERE name = '$name' AND workspace_id = '$WORKSPACE_ID'")
        return created.jsonPath().getString("data.id")
    }

    /** The board the refresh route drives — one hung source, seeded by SQL (the L2 rule). */
    private fun seedBoard(id: String) {
        val visualizationId = uuid()
        sql(
            "INSERT INTO visualizations (id, workspace_id, name, display_name, description, current_version, created_by) " +
                "VALUES ('$visualizationId', '$WORKSPACE_ID', 'eucap/charts/hung', 'hung', '', 1, '$ADMIN_ID')",
        )
        val visualizationBody = VISUALIZATION_BODY.replace("'", "''")
        sql(
            "INSERT INTO visualization_versions " +
                "(visualization_id, version, body_json, status, body_hash, released_at, released_by, created_by) " +
                "VALUES ('$visualizationId', 1, '$visualizationBody'::jsonb, 'RELEASED', " +
                "'seeded-$visualizationId', NOW(), '$ADMIN_ID', '$ADMIN_ID')",
        )
        val body =
            mapper.createObjectNode().apply {
                put("display_name", "hung")
                set<com.fasterxml.jackson.databind.JsonNode>(
                    "sources",
                    mapper.readTree(
                        """[{"name":"s1","pipeline":{"name":"$HUNG_PIPELINE","version":1},"parameters":{}}]""",
                    ),
                )
                set<com.fasterxml.jackson.databind.JsonNode>(
                    "visualizations",
                    mapper.readTree(
                        """[{"name":"v","type":"visualization","visualization":{"name":"eucap/charts/hung","version":1},""" +
                            """"inputs":{"main":{"source":"s1"}}}]""",
                    ),
                )
                set<com.fasterxml.jackson.databind.JsonNode>("layout", mapper.readTree("{}"))
            }
        val dashboardBody = body.toString().replace("'", "''")
        sql(
            "INSERT INTO dashboards (id, workspace_id, name, display_name, description, current_version, created_by) " +
                "VALUES ('$id', '$WORKSPACE_ID', 'eucap/boards/hung', 'hung', '', 1, '$ADMIN_ID')",
        )
        sql(
            "INSERT INTO dashboard_versions (dashboard_id, version, body_json, status, body_hash, released_at, released_by, created_by) " +
                "VALUES ('$id', 1, '$dashboardBody'::jsonb, 'RELEASED', 'seeded-$id', NOW(), '$ADMIN_ID', '$ADMIN_ID')",
        )
    }

    private fun bindKey() {
        sql(
            "INSERT INTO api_keys (id, user_id, created_by, name, key_hash, workspace_id, kind, role) " +
                "VALUES ('${KEY.id}', '$KEY_OWNER_ID', '$ADMIN_ID', '${KEY.name}', '${KEY.hash}', " +
                "'$WORKSPACE_ID', 'dashboard', 'dashboard_viewer')",
        )
        val bound =
            given()
                .port(port)
                .asSession(ADMIN)
                .contentType(ContentType.JSON)
                .body("""{"api_key_id": "${KEY.id}", "name_prefix": "eucap/boards"}""")
                .post("/api/v1/dashboards/bindings")
        withClue(bound.asString().take(EXCERPT)) { bound.statusCode shouldBe 201 }

        val config =
            given()
                .port(port)
                .header("DP-API-Key", KEY.plaintext)
                .get("/api/v1/dashboards/$DASHBOARD/runtime/config")
        withClue(config.asString().take(EXCERPT)) { config.statusCode shouldBe 200 }
        configId = config.jsonPath().getString("data.configuration_id")
    }

    // ---- database helpers -----------------------------------------------------------------

    private fun sql(statement: String) {
        DriverManager
            .getConnection(SharedE2e.postgres.jdbcUrl, SharedE2e.postgres.username, SharedE2e.postgres.password)
            .use { connection ->
                connection.createStatement().use { it.execute(statement) }
            }
    }

    private fun uuid(): String = UUID.randomUUID().toString()

    private companion object {
        const val EXCERPT = 600
        const val WAIT_SECONDS = 60L
        const val POLL_MILLIS = 100L
        const val SOCKET_TIMEOUT_MS = 30_000
        const val BUFFER_BYTES = 4_096
        const val TWO = 2
        const val THREE = 3
        const val FOUR = 4

        const val WORKSPACE = "eucap"
        const val INSTANCE = "44444444-4444-4444-8444-444444444444"
        const val DATASOURCE = "eucap-src"
        const val HUNG_TEMPLATE = "eucap/tpl/hung.sql"
        const val HUNG_PIPELINE = "eucap/pipelines/hung"

        const val HUNG_SQL = "SELECT 1 AS x FROM pg_sleep(120)"

        const val VISUALIZATION_BODY =
            """{"display_name":"V","renderer":{"kind":"table","version":"1"},""" +
                """"inputs":{"main":{"columns":[{"name":"x","type":"INTEGER","nullable":false}]}},"config":{},"bindings":{"cells.x":"x"}}"""

        const val WORKSPACE_ID = "e1136000-0000-0000-0000-000000000001"
        const val ADMIN_ID = "e1136000-0000-0000-0000-0000000000a1"
        const val KEY_OWNER_ID = "e1136000-0000-0000-0000-0000000000b1"
        const val ADMIN_EMAIL = "eucap-admin@e2e.test"
        const val KEY_OWNER_EMAIL = "eucap-key@e2e.test"
        const val KEY_ID_SUBJECT = "eucap-key-sub"

        val DASHBOARD: String = UUID.randomUUID().toString()

        /** The minted dashboard key: plaintext for the header, hash for the seeded row. */
        val KEY = E2eAuth.generateKey("eucap-key", ownerId = KEY_OWNER_ID)

        /** End-user ids — visible ASCII, deliberately NOT UUIDs (the header admits any string). */
        const val ALICE = "person-alice-7a1"
        const val BOB = "person-bob-7b2"
        const val CAROL = "person-carol-7c3"
        const val DAVE = "person-dave-7d4"
        const val EVE = "person-eve-7e5"

        private val JWT_SECRET = E2eSession.newSecret()

        val ADMIN: String get() = E2eSession.jwt(JWT_SECRET, ADMIN_ID, ADMIN_EMAIL, WORKSPACE)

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
            // The three budgets at their smallest useful values: person 2, key 4, legacy 2.
            registry.add("datapipelines.sse.max-streams-per-user") { "2" }
            registry.add("datapipelines.sse.max-streams-per-end-user") { "2" }
            registry.add("datapipelines.sse.max-streams-per-dashboard-key") { "4" }
            // A 1 s grace noticed by a 1 s tick, so a closed hold is dropped promptly.
            registry.add("datapipelines.sse.disconnect-grace-seconds") { "1" }
            registry.add("datapipelines.sse.heartbeat-interval-seconds") { "1" }
        }
    }
}

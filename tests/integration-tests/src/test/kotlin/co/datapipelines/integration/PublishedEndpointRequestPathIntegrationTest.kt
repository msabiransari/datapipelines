package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.integration.E2eSession.asSession
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.withClue
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.io.ByteArrayOutputStream
import java.net.Socket
import java.sql.DriverManager
import java.util.Base64
import java.util.UUID

/**
 * One request has ONE path, whatever its percent-encoded spelling (auth.md §7.7 "Hierarchical bindings": the
 * ancestors of the request path are walked and the nearest node carrying a binding decides; rest-api §19.3a: the
 * replay scope and the fingerprint hold the concrete business path).
 *
 * The serve controller decodes the request URI once; the route match, the GET walk, the namespace-writes walk, the
 * paging split, the replay scope and the URLs an answer carries all read that text. So `/api/rp/v1/pl%61in` IS
 * `/api/rp/v1/plain`: each key gets the same answer on every spelling, and a key whose nearer node is bound to
 * another key stays refused on all of them.
 *
 * Requests go out on a RAW socket, written byte for byte, so no HTTP client re-encodes or rejects a path. Every case
 * compares each spelling with the canonical request sent in the same run (two observed answers), asserting status and
 * error code per key, and every group holds one served answer and one refusal. The answers a caller sees are the
 * verdict: nothing private is read.
 *
 * Fixture: workspace default publishes GET `/rp/v1/plain`, GET `/rq/v1/{region}/detail`, POST `/rm/v1/thing`,
 * POST `/rm/v1/open` and POST `/rx/v1/thing`. Every key is an `api_caller` key: `K_up` at `/rp`, `K_near` at
 * `/rp/v1/plain`, `K_up2` at `/rq`, `K_near2` at `/rq/v1`, `K_var` at `/rq/v1/{region}`, `K_ns` at `/rm` with
 * namespace writes allowed, `K_plain` at `/rm/v1/thing`, `K_x` with an exact POST grant at `/rx/v1/thing`.
 */
@SpringBootTest(
    classes = [DatapipelinesApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["datapipelines.endpoints.mutations-enabled=true"],
)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PublishedEndpointRequestPathIntegrationTest {
    @LocalServerPort
    private var port: Int = 0

    private val mapper = ObjectMapper()
    private val keys = mutableMapOf<String, Key>()
    private val contexts = mutableListOf<ConfigurableApplicationContext>()

    /** The second deployment ([limitedPosture]): started once, by the first case that needs it. */
    private val limitedPort: Int by lazy { boot(*limitedPosture().toTypedArray()) }

    @BeforeAll
    fun seed() {
        E2eClean.beforeSeeding()
        seedRows()
        seedTarget()
        registerDatasource()
        template(READ_TEMPLATE, "SELECT 1 AS marker")
        template(REGION_TEMPLATE, "SELECT CAST(:region AS text) AS region")
        template(HIT_TEMPLATE, "INSERT INTO rp_hits (tag) VALUES (CAST(:tag AS text))")
        pipeline(READ_PIPELINE, dql(READ_TEMPLATE), emptyMap())
        pipeline(REGION_PIPELINE, dql(REGION_TEMPLATE), mapOf("region" to parameter()))
        pipeline(HIT_PIPELINE, dml(HIT_TEMPLATE), mapOf("tag" to parameter()))
        publish("/rp/v1/plain", "GET", READ_PIPELINE)
        publish("/rq/v1/{region}/detail", "GET", REGION_PIPELINE)
        publish("/rm/v1/thing", "POST", HIT_PIPELINE)
        publish("/rm/v1/open", "POST", HIT_PIPELINE)
        publish("/rx/v1/thing", "POST", HIT_PIPELINE)
        mint("K_up", """["/rp"]""")
        mint("K_near", """["/rp/v1/plain"]""")
        mint("K_up2", """["/rq"]""")
        mint("K_near2", """["/rq/v1"]""")
        mint("K_var", "[]")
        bind("""{"api_key_id": "${id("K_var")}", "path_prefix": "/rq/v1/{region}"}""")
        mint("K_ns", """["/rm"]""")
        bind("""{"api_key_id": "${id("K_ns")}", "path_prefix": "/rm", "allow": true}""")
        mint("K_plain", """["/rm/v1/thing"]""")
        mint("K_x", "[]")
        bind("""{"api_key_id": "${id("K_x")}", "path_prefix": "/rx/v1/thing", "method": "POST"}""")
    }

    @AfterAll
    fun closeContexts() {
        contexts.forEach { it.close() }
    }

    // ------------------------------------------------------------------ T1 to T5: a literal route, five spellings

    @Test
    fun `T1 the canonical request - the nearer binding decides, the upper key is not bound there`() {
        val up = get("/api/rp/v1/plain", "K_up")
        val near = get("/api/rp/v1/plain", "K_near")
        assertRefused(up, 403, KEY_NOT_BOUND)
        assertServed(near)
    }

    @Test
    fun `T2 one percent-encoded letter of the last segment is the same request for both keys`() {
        assertSameAnswers("/api/rp/v1/plain", "/api/rp/v1/pl%61in", listOf("K_up", "K_near"))
    }

    @Test
    fun `T3 the first letter of the last segment percent-encoded is the same request for both keys`() {
        assertSameAnswers("/api/rp/v1/plain", "/api/rp/v1/%70lain", listOf("K_up", "K_near"))
    }

    @Test
    fun `T4 one encoded letter in the version segment and in the category is the same request`() {
        assertSameAnswers("/api/rp/v1/plain", "/api/rp/%761/plain", listOf("K_up", "K_near"))
        assertSameAnswers("/api/rp/v1/plain", "/api/r%70/v1/plain", listOf("K_up", "K_near"))
    }

    @Test
    fun `T5 every letter of every literal segment, encoded in either hex case, is the same request - generated`() {
        val spellings = mutableListOf<String>()
        val segments = listOf("rp", "v1", "plain")
        segments.forEachIndexed { index, segment ->
            segment.forEachIndexed { at, letter ->
                listOf(false, true).forEach { upper ->
                    val hex = "%02x".format(letter.code).let { if (upper) it.uppercase() else it }
                    val spelled = segment.substring(0, at) + "%" + hex + segment.substring(at + 1)
                    val parts = segments.toMutableList().also { it[index] = spelled }
                    spellings += "/api/" + parts.joinToString("/")
                }
            }
        }
        println("T5 sent ${spellings.size} spellings (${spellings.toSet().size} distinct)")
        spellings.size shouldBeGreaterThanOrEqual T5_FLOOR
        spellings.forEach { assertSameAnswers("/api/rp/v1/plain", it, listOf("K_up", "K_near")) }
    }

    // ------------------------------------------------------------------ T6: a route with a variable

    @Test
    fun `T6 a route with a variable answers alike on every spelling, and the run sees the decoded variable`() {
        val canonical = "/api/rq/v1/east/detail"
        assertRefused(get(canonical, "K_up2"), 403, KEY_NOT_BOUND)
        assertServed(get(canonical, "K_near2")).body shouldContain "\"rows\":[[\"east\"]]"
        listOf("/api/rq/%761/east/detail", "/api/rq/v1/east/d%65tail", "/api/rq/v1/e%61st/detail").forEach { spelling ->
            assertSameAnswers(canonical, spelling, listOf("K_up2", "K_near2"))
            get(spelling, "K_near2").body shouldContain "\"rows\":[[\"east\"]]"
        }
    }

    // ------------------------------------------------------------------ T7 and T8: mutations

    @Test
    fun `T7 a namespace-writes binding shadowed by a nearer node admits no write on any spelling`() {
        listOf("/api/rm/v1/thing?tag=t7-c", "/api/rm/v1/th%69ng?tag=t7-e", "/api/rm/%761/thing?tag=t7-v").forEach { target ->
            listOf("K_ns", "K_plain").forEach { key ->
                withClue("$key $target") { assertRefused(mutate(target, key, "t7-$key-$target"), 404, NOT_FOUND) }
            }
        }
        hits("t7-%") shouldBe 0
        // Non-vacuity: where no nearer node is bound the opt-in decides, on both spellings, each effect once.
        assertServed(mutate("/api/rm/v1/open?tag=t7-open-c", "K_ns", "t7-open-c"))
        assertServed(mutate("/api/rm/v1/op%65n?tag=t7-open-e", "K_ns", "t7-open-e"))
        hits("t7-open-%") shouldBe 2
    }

    @Test
    fun `T8 two spellings of one URL under one Idempotency-Key are one request - the second answer replays the first`() {
        val first = assertServed(mutate("/api/rx/v1/thing?tag=t8", "K_x", "t8-same"))
        val second = assertServed(mutate("/api/rx/v1/th%69ng?tag=t8", "K_x", "t8-same"))
        executionId(second) shouldBe executionId(first)
        hits("t8") shouldBe 1
        // Non-vacuity: a key with no grant at the route is refused on both spellings.
        assertRefused(mutate("/api/rx/v1/thing?tag=t8-no", "K_plain", "t8-no-c"), 404, NOT_FOUND)
        assertRefused(mutate("/api/rx/v1/th%69ng?tag=t8-no", "K_plain", "t8-no-e"), 404, NOT_FOUND)
    }

    // ------------------------------------------------------------------ T9: paging under the business path

    @Test
    fun `T9 paging a run under two spellings of its business path answers alike per key`() {
        val run = executionId(assertServed(get("/api/rp/v1/plain", "K_near")))
        listOf("", "/result").forEach { suffix ->
            val canonical = "/api/rp/v1/plain/executions/$run$suffix"
            assertServed(get(canonical, "K_near"))
            assertRefused(get(canonical, "K_up"), 403, KEY_NOT_BOUND)
            assertSameAnswers(canonical, "/api/rp/v1/pl%61in/executions/$run$suffix", listOf("K_up", "K_near"))
            assertSameAnswers(canonical, "/api/r%70/%761/plain/executions/$run$suffix", listOf("K_up", "K_near"))
        }
    }

    // ------------------------------------------------------------------ T10: spellings the server refuses below routing

    @Test
    fun `T10 spellings refused below routing are refused for both keys, and the upper key is never served`() {
        assertServed(get("/api/rp/v1/plain", "K_near"))
        assertRefused(get("/api/rp/v1/plain", "K_up"), 403, KEY_NOT_BOUND)
        BELOW_ROUTING.forEach { (spelling, status) ->
            listOf("K_up", "K_near").forEach { key ->
                withClue("$key $spelling") { get(spelling, key).status shouldBe status }
            }
        }
        listOf("K_up", "K_near").forEach { key -> assertRefused(get("/api/rp/v1/plain/", key), 404, NOT_FOUND) }
    }

    // ------------------------------------------------------------------ T11: a binding at a node holding a variable

    @Test
    fun `T11 a binding at a node that holds a variable decides the one request whose segment is that literal text`() {
        val literal = get("/api/rq/v1/%7Bregion%7D/detail", "K_var")
        println("T11 K_var on /api/rq/v1/%7Bregion%7D/detail: ${literal.status} ${literal.code} ${literal.body.take(LOGGED_BODY)}")
        literal.status shouldNotBe 403
        assertRefused(get("/api/rq/v1/east/detail", "K_var"), 403, KEY_NOT_BOUND)
    }

    // ------------------------------------------------------------------ T12: URLs and paths an answer carries

    @Test
    fun `T12 an answer to an encoded request carries the decoded path`() {
        val fresh = assertServed(mutate("/api/rx/v1/th%69ng?tag=t12", "K_x", "t12-fresh"))
        fresh.body shouldContain "\"status_url\":\"/api/rx/v1/thing/executions/"
        fresh.body shouldNotContain "%"
        val run = executionId(assertServed(get("/api/rp/v1/plain", "K_near")))
        val refused = assertRefused(get("/api/rp/v1/pl%61in/executions/$run/result", "K_up"), 403, KEY_NOT_BOUND)
        refused.body shouldContain "\"path\":\"/rp/v1/plain\""
    }

    // ------------------------------------------------------------------ readers before the controller (one path each)

    @Test
    fun `the key-kind rule reads the decoded path - an endpoint key stays off the product routes on every spelling`() {
        assertRefused(get("/api/v1/executions", "K_near"), 403, KEY_KIND_REFUSED)
        assertSameAnswers("/api/v1/executions", "/api/v%31/executions", listOf("K_near"))
        assertSameAnswers("/api/v1/executions", "/api/%761/executions", listOf("K_near"))
        // Non-vacuity: the same key is served on its own published route.
        assertServed(get("/api/rp/v1/plain", "K_near"))
    }

    @Test
    fun `the published-subtree exemption from the double-submit reads the decoded path - product routes keep it`() {
        val noToken = listOf("Cookie" to "${E2eSession.COOKIE}=$ADMIN_SESSION", "Content-Type" to "application/json")
        val canonical = raw("POST", "/api/v1/pipelines", noToken, "{}")
        assertRefused(canonical, 403, CSRF_INVALID)
        assertRefused(raw("POST", "/api/v%31/pipelines", noToken, "{}"), 403, CSRF_INVALID)
        // Non-vacuity: with the token the session reaches the handler; on the published subtree it is refused 401 first.
        val doubleSubmit =
            listOf(
                "Cookie" to E2eSession.cookieHeader(ADMIN_SESSION),
                "Content-Type" to "application/json",
                E2eSession.CSRF_HEADER to E2eSession.CSRF_TOKEN,
            )
        val withToken = raw("POST", "/api/v1/pipelines", doubleSubmit, "{}")
        withToken.code shouldNotBe CSRF_INVALID
        withToken.status shouldBe 400
        assertRefused(raw("POST", "/api/rp/v1/plain", noToken, "{}"), 401, SESSION_REQUIRED)
        assertRefused(raw("POST", "/api/r%70/v1/plain", noToken, "{}"), 401, SESSION_REQUIRED)
    }

    @Test
    fun `the per-key request budget counts every spelling of a published path`() {
        val limited = limitedPort
        repeat(BUDGET) { withClue("request ${it + 1}") { assertServed(get("/api/r%70/v1/plain", "K_near", limited)) } }
        assertRefused(get("/api/r%70/v1/plain", "K_near", limited), 429, RATE_LIMIT_EXCEEDED)
        assertRefused(get("/api/rp/v1/plain", "K_near", limited), 429, RATE_LIMIT_EXCEEDED)
    }

    @Test
    fun `the sign-in limiter counts every spelling of the sign-in path`() {
        val client = listOf("X-Forwarded-For" to "10.90.0.1", "Content-Type" to "application/x-www-form-urlencoded") + csrfOnly()
        val form = "email=nobody%40datapipelines.test&password=wrong"
        repeat(LOGIN_PER_MINUTE) {
            val attempt = raw("POST", "/l%6fgin", client, form, limitedPort)
            withClue("attempt ${it + 1}: ${attempt.status}") { attempt.status shouldBe 302 }
        }
        assertRefused(raw("POST", "/l%6fgin", client, form, limitedPort), 429, RATE_LIMIT_EXCEEDED)
        assertRefused(raw("POST", "/login", client, form, limitedPort), 429, RATE_LIMIT_EXCEEDED)
    }

    @Test
    fun `the per-user API limiter counts every spelling of an API path`() {
        val session = listOf("Cookie" to E2eSession.cookieHeader(LIMITED_SESSION), E2eSession.CSRF_HEADER to E2eSession.CSRF_TOKEN)
        repeat(REQUESTS_PER_MINUTE) {
            val read = raw("GET", "/api/v%31/pipelines", session, onPort = limitedPort)
            withClue("request ${it + 1}") { read.status shouldBe 200 }
        }
        assertRefused(raw("GET", "/api/v%31/pipelines", session, onPort = limitedPort), 429, RATE_LIMIT_EXCEEDED)
        assertRefused(raw("GET", "/api/v1/pipelines", session, onPort = limitedPort), 429, RATE_LIMIT_EXCEEDED)
    }

    // ------------------------------------------------------------------ assertions

    private fun assertSameAnswers(
        canonical: String,
        spelling: String,
        keyNames: List<String>,
    ) {
        keyNames.forEach { key ->
            val expected = get(canonical, key)
            val actual = get(spelling, key)
            withClue("$key: $spelling against $canonical") {
                actual.status shouldBe expected.status
                actual.code shouldBe expected.code
            }
        }
    }

    private fun assertServed(answer: Answer): Answer {
        withClue(answer.body.take(LOGGED_BODY)) {
            answer.status shouldBe 200
            answer.code shouldBe null
        }
        return answer
    }

    private fun assertRefused(
        answer: Answer,
        status: Int,
        code: String,
    ): Answer {
        withClue(answer.body.take(LOGGED_BODY)) {
            answer.status shouldBe status
            answer.code shouldBe code
        }
        return answer
    }

    private fun executionId(answer: Answer): String =
        checkNotNull(Regex("\"execution_id\"\\s*:\\s*\"([^\"]+)\"").find(answer.body)?.groupValues?.get(1)) { answer.body }

    // ------------------------------------------------------------------ the raw socket

    private class Key(
        val id: String,
        val plaintext: String,
    )

    private class Answer(
        val status: Int,
        val code: String?,
        val body: String,
    )

    private fun id(name: String) = keys.getValue(name).id

    private fun csrfOnly() =
        listOf("Cookie" to "${E2eSession.CSRF_COOKIE}=${E2eSession.CSRF_TOKEN}", E2eSession.CSRF_HEADER to E2eSession.CSRF_TOKEN)

    private fun get(
        target: String,
        key: String,
        onPort: Int = port,
    ): Answer = raw("GET", target, listOf(API_KEY_HEADER to keys.getValue(key).plaintext), onPort = onPort)

    private fun mutate(
        target: String,
        key: String,
        idempotencyKey: String,
    ): Answer = raw("POST", target, listOf(API_KEY_HEADER to keys.getValue(key).plaintext, IDEMPOTENCY_HEADER to idempotencyKey))

    /** One request written byte for byte on its own connection; the status line, the error code and the body read back. */
    private fun raw(
        method: String,
        target: String,
        headers: List<Pair<String, String>>,
        body: String? = null,
        onPort: Int = port,
    ): Answer =
        Socket("127.0.0.1", onPort).use { socket ->
            socket.soTimeout = SOCKET_TIMEOUT_MILLIS
            val bytes = body?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
            val head =
                buildString {
                    append("$method $target HTTP/1.1\r\nHost: localhost:$onPort\r\nConnection: close\r\n")
                    headers.forEach { (name, value) -> append("$name: $value\r\n") }
                    if (method != "GET") append("Content-Length: ${bytes.size}\r\n")
                    append("\r\n")
                }
            socket.getOutputStream().apply {
                write(head.toByteArray(Charsets.ISO_8859_1))
                write(bytes)
                flush()
            }
            val read = ByteArrayOutputStream().also { socket.getInputStream().copyTo(it) }.toString(Charsets.UTF_8)
            val status = read.substringBefore("\r\n").split(' ')[1].toInt()
            val rest = read.substringAfter("\r\n\r\n", "")
            Answer(status, Regex("\"code\"\\s*:\\s*\"([^\"]+)\"").find(rest)?.groupValues?.get(1), rest)
        }

    // ------------------------------------------------------------------ fixture

    private fun seedRows() {
        sql(
            "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) VALUES " +
                "('$ADMIN_USER', '$ADMIN_EMAIL', 'Request Path Admin', 'test', 'request-path-admin', TRUE, TRUE), " +
                "('$LIMITED_USER', '$LIMITED_EMAIL', 'Request Path Limited', 'test', 'request-path-limited', TRUE, TRUE)",
        )
    }

    private fun seedTarget() {
        DriverManager.getConnection(target.jdbcUrl, target.username, target.password).use { c ->
            c.createStatement().use { s ->
                s.execute("CREATE TABLE IF NOT EXISTS rp_hits (tag text NOT NULL)")
                s.execute("TRUNCATE rp_hits")
            }
        }
    }

    private fun registerDatasource() {
        given()
            .port(port)
            .contentType(ContentType.JSON)
            .asSession(ADMIN_SESSION)
            .body(
                """
                {"name": "$DATASOURCE", "display_name": "Request path", "dialect": "POSTGRES",
                 "jdbc_url": "${target.jdbcUrl}", "username": "${target.username}", "password": "${target.password}"}
                """.trimIndent(),
            ).`when`()
            .post("/api/v1/datasources")
            .then()
            .statusCode(201)
    }

    private fun template(
        id: String,
        body: String,
    ) {
        val payload =
            mapOf(
                "id" to id,
                "dialect" to "POSTGRES",
                "display_name" to id,
                "description" to "Request path fixture",
                "imports" to emptyList<Any>(),
                "body" to body,
            )
        val hash =
            given()
                .port(port)
                .contentType(ContentType.JSON)
                .asSession(ADMIN_SESSION)
                .body(mapper.writeValueAsString(payload))
                .`when`()
                .post("/api/v1/templates")
                .then()
                .statusCode(201)
                .extract()
                .jsonPath()
                .getString("data.body_hash")
        given()
            .port(port)
            .asSession(ADMIN_SESSION)
            .header("If-Match", hash)
            .contentType(ContentType.JSON)
            .body("""{"name": "$id"}""")
            .`when`()
            .post("/api/v1/templates/release")
            .then()
            .statusCode(200)
    }

    private fun parameter(): Map<String, Any?> =
        mapOf("type" to "STRING", "required" to true, "description" to "A request path fixture value.")

    private fun dql(template: String): Map<String, Any?> =
        mapOf(
            "id" to "read",
            "description" to "One row",
            "type" to "DQL",
            "source" to DATASOURCE,
            "template" to mapOf("id" to template, "version" to 1),
            "depends_on" to emptyList<String>(),
        )

    private fun dml(template: String): Map<String, Any?> =
        mapOf(
            "id" to "write",
            "description" to "One tagged row",
            "type" to "DML",
            "source" to DATASOURCE,
            "template" to mapOf("id" to template, "version" to 1),
            "operation" to "update",
            "output" to mapOf("target" to "discard"),
            "depends_on" to emptyList<String>(),
        )

    /** Creates [name] with one [node] and releases its v1 — a route pins an exact released version. */
    private fun pipeline(
        name: String,
        node: Map<String, Any?>,
        parameters: Map<String, Any?>,
    ) {
        val document =
            mapOf(
                "schema_version" to 1,
                "name" to name,
                "display_name" to name,
                "description" to "Request path fixture",
                "parameters" to parameters,
                "nodes" to listOf(node),
            )
        val created =
            given()
                .port(port)
                .contentType(ContentType.JSON)
                .asSession(ADMIN_SESSION)
                .body(mapper.writeValueAsString(document))
                .`when`()
                .post("/api/v1/pipelines")
                .thenReturn()
        withClue("create $name: ${created.asString()}") { created.statusCode() shouldBe 201 }
        given()
            .port(port)
            .asSession(ADMIN_SESSION)
            .header("If-Match", created.jsonPath().getString("data.body_hash"))
            .`when`()
            .post("/api/v1/pipelines/${created.jsonPath().getString("data.id")}/release")
            .then()
            .statusCode(200)
    }

    /** Publishes [path]/[method] pinning v1 of [pipeline] and releases it. */
    private fun publish(
        path: String,
        method: String,
        pipeline: String,
    ) {
        val created =
            given()
                .port(port)
                .contentType(ContentType.JSON)
                .asSession(ADMIN_SESSION)
                .body("""{"path": "$path", "method": "$method", "pipeline": "$pipeline", "pipeline_version": 1, "timeout_seconds": 60}""")
                .`when`()
                .post("/api/v1/endpoints")
                .thenReturn()
        withClue("publish $method $path: ${created.asString()}") { created.statusCode() shouldBe 201 }
        val id = created.jsonPath().getString("data.id")
        val hash =
            given()
                .port(port)
                .asSession(ADMIN_SESSION)
                .get("/api/v1/endpoints/$id/versions/1")
                .then()
                .statusCode(200)
                .extract()
                .jsonPath()
                .getString("data.body_hash")
        given()
            .port(port)
            .asSession(ADMIN_SESSION)
            .header("If-Match", hash)
            .post("/api/v1/endpoints/$id/release")
            .then()
            .statusCode(200)
    }

    private fun mint(
        name: String,
        bindings: String,
    ) {
        val minted =
            given()
                .port(port)
                .contentType(ContentType.JSON)
                .asSession(ADMIN_SESSION)
                .body("""{"name": "$name", "kind": "endpoint", "bindings": $bindings}""")
                .`when`()
                .post("/api/v1/auth/api-keys")
                .thenReturn()
        withClue(minted.asString()) { minted.statusCode() shouldBe 201 }
        keys[name] = Key(minted.jsonPath().getString("data.id"), minted.jsonPath().getString("data.key"))
    }

    private fun bind(body: String) {
        val bound =
            given()
                .port(port)
                .asSession(ADMIN_SESSION)
                .contentType(ContentType.JSON)
                .body(body)
                .`when`()
                .post("/api/v1/endpoints/bindings")
                .thenReturn()
        withClue(bound.asString()) { bound.statusCode() shouldBe 201 }
    }

    private fun hits(like: String): Int =
        DriverManager.getConnection(target.jdbcUrl, target.username, target.password).use { c ->
            c.prepareStatement("SELECT count(*) FROM rp_hits WHERE tag LIKE ?").use { ps ->
                ps.setString(1, like)
                ps.executeQuery().use { rs ->
                    rs.next()
                    rs.getInt(1)
                }
            }
        }

    private fun sql(statement: String) {
        DriverManager.getConnection(SharedE2e.postgres.jdbcUrl, SharedE2e.postgres.username, SharedE2e.postgres.password).use { c ->
            c.createStatement().use { it.execute(statement) }
        }
    }

    /**
     * The posture of the second deployment the limiter cases share: the same metadata database and Redis, small limits,
     * each case on its own key, client or user. A per-key budget of [BUDGET] requests in an hour; [LOGIN_PER_MINUTE]
     * sign-in attempts per client and minute; [REQUESTS_PER_MINUTE] API requests per user and minute.
     */
    private fun limitedPosture(): List<String> =
        listOf(
            "--datapipelines.endpoints.mutations-enabled=true",
            "--datapipelines.endpoints.key-request-budget.max-requests=$BUDGET",
            "--datapipelines.endpoints.key-request-budget.window-seconds=$BUDGET_WINDOW_SECONDS",
            "--datapipelines.auth.rate-limit.login-per-minute=$LOGIN_PER_MINUTE",
            // The sign-in case names its own client in X-Forwarded-For, so it owns its per-minute window.
            "--datapipelines.auth.trusted-proxies=127.0.0.1/32",
            "--datapipelines.rate-limit.requests-per-minute=$REQUESTS_PER_MINUTE",
        )

    /**
     * A second deployment on the same metadata database and Redis, with the limits a case under test needs; its port.
     * [overrides] are that case's posture.
     */
    private fun boot(vararg overrides: String): Int {
        val context =
            SpringApplicationBuilder(DatapipelinesApplication::class.java).run(
                "--server.port=0",
                "--management.server.port=0",
                "--spring.datasource.url=${SharedE2e.postgres.jdbcUrl}",
                "--spring.datasource.username=${SharedE2e.postgres.username}",
                "--spring.datasource.password=${SharedE2e.postgres.password}",
                "--datapipelines.redis.password=",
                "--datapipelines.redis.host=${SharedE2e.redisHost}",
                "--datapipelines.redis.port=${SharedE2e.redisPort}",
                "--datapipelines.jwt.secret=$JWT_SECRET",
                "--datapipelines.db.encryption-key=$ENCRYPTION_KEY",
                "--datapipelines.auth.local.enabled=true",
                *overrides,
            )
        contexts += context
        return Integer.parseInt(checkNotNull(context.environment.getProperty("local.server.port")))
    }

    companion object {
        private const val API_KEY_HEADER = "DP-API-Key"
        private const val IDEMPOTENCY_HEADER = "Idempotency-Key"
        private const val KEY_NOT_BOUND = "endpoint.key_not_bound"
        private const val NOT_FOUND = "endpoint.not_found"
        private const val KEY_KIND_REFUSED = "endpoint.key_kind_refused"
        private const val CSRF_INVALID = "auth.csrf.invalid"
        private const val SESSION_REQUIRED = "auth.session.required"
        private const val RATE_LIMIT_EXCEEDED = "rate_limit.exceeded"
        private const val BUDGET = 3
        private const val BUDGET_WINDOW_SECONDS = 3600
        private const val LOGIN_PER_MINUTE = 3
        private const val REQUESTS_PER_MINUTE = 5
        private const val DATASOURCE = "request_path"
        private const val READ_TEMPLATE = "test/request_path_read.sql"
        private const val REGION_TEMPLATE = "test/request_path_region.sql"
        private const val HIT_TEMPLATE = "test/request_path_hit.sql"
        private const val READ_PIPELINE = "test/request_path_read"
        private const val REGION_PIPELINE = "test/request_path_region"
        private const val HIT_PIPELINE = "test/request_path_hit"
        private const val T5_FLOOR = 18
        private const val SOCKET_TIMEOUT_MILLIS = 30_000
        private const val LOGGED_BODY = 300

        /**
         * Spellings the server refuses before any route is chosen, each with the status the deployment answers: the
         * container's 400 for an encoded `/`, a path parameter, a doubly encoded letter, an
         * empty or dot segment, raw braces and a malformed escape; the request firewall's 400 for an encoded `;`.
         */
        private val BELOW_ROUTING =
            listOf(
                "/api/rp/v1/pl%2Fain" to 400,
                "/api/rp/v1/pl%2fain" to 400,
                "/api/rp/v1/plain;x=1" to 400,
                "/api/rp;x=1/v1/plain" to 400,
                "/api/rp/v1/pl%2561in" to 400,
                "/api/rp//v1/plain" to 400,
                "/api/rp/./v1/plain" to 400,
                "/api/rp/v1/%2E/plain" to 400,
                "/api/rp/v1/x/%2E%2E/plain" to 400,
                "/api/rp/v1/{plain}" to 400,
                "/api/rp/v1/pl%zzin" to 400,
                "/api/rp/v1/pl%3Bin" to 400,
            )

        private val ADMIN_USER: String = UUID.randomUUID().toString()
        private const val ADMIN_EMAIL = "request-path-admin@datapipelines.test"
        private val JWT_SECRET = E2eSession.newSecret()
        private val ADMIN_SESSION get() = E2eSession.jwt(JWT_SECRET, ADMIN_USER, ADMIN_EMAIL)
        private val LIMITED_USER: String = UUID.randomUUID().toString()
        private const val LIMITED_EMAIL = "request-path-limited@datapipelines.test"

        /** The API limiter case's own user: its per-minute count is shared by every deployment on this Redis. */
        private val LIMITED_SESSION get() = E2eSession.jwt(JWT_SECRET, LIMITED_USER, LIMITED_EMAIL)
        private val target = SharedE2e.scratchDatabase("request_path_target")

        /** One key for every context: a datasource password one context encrypted must decrypt on the others. */
        private val ENCRYPTION_KEY: String =
            Base64.getEncoder().encodeToString(ByteArray(32).also { java.security.SecureRandom().nextBytes(it) })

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
            registry.add("datapipelines.db.encryption-key") { ENCRYPTION_KEY }
            registry.add("datapipelines.auth.local.enabled") { "true" }
            // The cases send many requests per key; the serve path's per-key budget would refuse them mid-class.
            registry.add("datapipelines.endpoints.key-request-budget.max-requests") { "100000" }
        }
    }
}

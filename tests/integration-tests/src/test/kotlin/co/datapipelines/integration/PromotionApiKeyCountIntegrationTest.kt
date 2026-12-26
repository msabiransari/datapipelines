package co.datapipelines.integration

import ch.qos.logback.classic.Logger
import co.datapipelines.DatapipelinesApplication
import co.datapipelines.integration.E2eSession.asSession
import co.datapipelines.logcapture.capturingLogEvents
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import org.junit.jupiter.api.assertAll
import org.junit.jupiter.api.extension.ExtendWith
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ApplicationContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.junit.jupiter.SpringExtension
import java.lang.reflect.InvocationTargetException
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * promotion-tree-walk R9 (A25), layer I — the two numbers of a route a promotion step CREATED, each beside REAL calls.
 *
 * One receiver (authoring off) over its own metadata database; every route arrives by a real step through
 * `POST /api/v1/promotion/push` with the server key, and the counted route's numbers come from that answer. Then real
 * GETs of the route's concrete paths with each key of the fixture: `callable_keys` EQUALS the number of DISTINCT key ids
 * that were served over the calls, and `bound_nodes` the number of nodes that decided them.
 *
 * A fixture binds below `/` only under a route that is published already — an older sibling, by its own step — and always
 * BEFORE the step that is counted. Every case lives under its own category, so no case's binding reaches another's route.
 * A key made dead (expired, revoked, its identity deactivated) is made so by the fixture on its own row, before any call
 * reads it, so no cached record hides the change. A row the product's bind refuses (an `mcp` key's) is seeded as the
 * row the pre-steps importer left.
 */
@ExtendWith(SpringExtension::class)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
@SpringBootTest(classes = [DatapipelinesApplication::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Suppress("LargeClass") // A25's shapes are ONE class over one booted receiver; a split re-boots it per part
class PromotionApiKeyCountIntegrationTest {
    @LocalServerPort
    private var port: Int = 0

    @Autowired
    private lateinit var context: ApplicationContext

    private val mapper = ObjectMapper()
    private val http: HttpClient = HttpClient.newHttpClient()

    @BeforeEach
    fun seedOnce() {
        if (seeded.compareAndSet(false, true)) {
            jdbc.execute(
                SharedE2e.withHumanDirectory(
                    "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) " +
                        "VALUES ('$ADMIN_ID', '$ADMIN_EMAIL', 'Key count', 'test', 'key-count', TRUE, TRUE) ON CONFLICT DO NOTHING",
                ),
            )
            jdbc.execute(
                "INSERT INTO workspace_members (workspace_id, user_id, role) SELECT id, '$ADMIN_ID', 'workspace_admin' " +
                    "FROM workspaces WHERE name = '$WORKSPACE' ON CONFLICT DO NOTHING",
            )
            registerDatasource()
            withClue("the literal template step lands") {
                push(PromotionEnvelopeV1Helper.fromLegacyStepFixture(TEMPLATE_FILE)).first shouldBe 200
            }
            withClue("the literal pipeline step lands") {
                push(PromotionEnvelopeV1Helper.fromLegacyStepFixture(PIPELINE_FILE)).first shouldBe 200
            }
            withClue("the release that declares the path variables lands") { push(declaringRelease()).first shouldBe 200 }
        }
    }

    // ---- the shapes of A25 -----------------------------------------------------------------------------------------

    @Test
    @Order(1)
    fun `two keys at a parent, one expired - 1 and 1, and exactly the live key is served`() {
        older("/kca/v1/older")
        val live = mintKey("kca-live")
        val dead = mintKey("kca-dead")
        bind(live, "/kca/v1")
        bind(dead, "/kca/v1")
        expire(dead)

        val count = count("/kca/v1/home")
        val served = served(listOf(live, dead), listOf("/kca/v1/home"))
        assertAll(
            { count shouldBe (1 to 1) },
            { served shouldBe setOf(live.id) },
            { count.first shouldBe served.size },
        )
    }

    @Test
    @Order(2)
    fun `a nearer bound node shadows the parent - the nearer node's live key, and the parent's key is refused`() {
        older("/kcb/v1/orders/a/older")
        val parent = mintKey("kcb-parent")
        val near = mintKey("kcb-near")
        bind(parent, "/kcb/v1")
        bind(near, "/kcb/v1/orders")

        val count = count("/kcb/v1/orders/{id}")
        val served = served(listOf(parent, near), listOf("/kcb/v1/orders/x1"))
        assertAll(
            { count shouldBe (1 to 1) },
            { served shouldBe setOf(near.id) },
            { code(parent, "/kcb/v1/orders/x1") shouldBe (403 to KEY_NOT_BOUND) },
        )
    }

    @Test
    @Order(3)
    fun `the dead-only nearer node - 0 and 1, the dead node still decides, and the parent's live key is refused`() {
        older("/kcc/v1/orders/a/older")
        val parent = mintKey("kcc-parent")
        val nearDead = mintKey("kcc-near-dead")
        bind(parent, "/kcc/v1")
        bind(nearDead, "/kcc/v1/orders")
        expire(nearDead)

        val count = count("/kcc/v1/orders/{id}")
        val served = served(listOf(parent, nearDead), listOf("/kcc/v1/orders/x1"))
        assertAll(
            { count shouldBe (0 to 1) },
            { served shouldBe emptySet() },
            { code(parent, "/kcc/v1/orders/x1") shouldBe (403 to KEY_NOT_BOUND) },
            { code(nearDead, "/kcc/v1/orders/x1").second shouldBe API_KEY_EXPIRED },
        )
    }

    @Test
    @Order(4)
    fun `a concrete branch under a variable - the sales shape - 1 and 1, east served to its key, another region to no key`() {
        older("/kcs/v1/east/detail")
        val east = mintKey("kcs-east")
        bind(east, "/kcs/v1/east")

        val count = count("/kcs/v1/{region}")
        val served = served(listOf(east), listOf("/kcs/v1/east", "/kcs/v1/west"))
        assertAll(
            { count shouldBe (1 to 1) },
            { served shouldBe setOf(east.id) },
            { code(east, "/kcs/v1/east").first shouldBe 200 },
            { code(east, "/kcs/v1/west") shouldBe (403 to KEY_KIND_REFUSED) },
        )
    }

    @Test
    @Order(5)
    fun `a deciding node whose only key is expired - 0 and 1, and nothing bound - 0 and 0`() {
        older("/kcd/v1/older")
        val dead = mintKey("kcd-dead")
        bind(dead, "/kcd/v1")
        expire(dead)
        val stranger = mintKey("kce-stranger")

        val expired = count("/kcd/v1/home")
        val nothing = count("/kce/v1/home")
        assertAll(
            { expired shouldBe (0 to 1) },
            { code(dead, "/kcd/v1/home").second shouldBe API_KEY_EXPIRED },
            { nothing shouldBe (0 to 0) },
            { code(stranger, "/kce/v1/home") shouldBe (403 to KEY_KIND_REFUSED) },
        )
    }

    @Test
    @Order(6)
    fun `K1, K2, K3 - a variable, a bound parent and a nearer bound concrete branch - 3 and 2, each call served as the walk gives`() {
        older("/kcf/v1/east/older")
        val k1 = mintKey("kcf-k1")
        val k2 = mintKey("kcf-k2")
        val k3 = mintKey("kcf-k3")
        bind(k1, "/kcf/v1")
        bind(k2, "/kcf/v1")
        bind(k1, "/kcf/v1/east")
        bind(k3, "/kcf/v1/east")

        val count = count("/kcf/v1/{region}/detail")
        val inside = served(listOf(k1, k2, k3), listOf("/kcf/v1/east/detail"))
        val outside = served(listOf(k1, k2, k3), listOf("/kcf/v1/west/detail"))
        assertAll(
            { count shouldBe (3 to 2) },
            { inside shouldBe setOf(k1.id, k3.id) },
            { outside shouldBe setOf(k1.id, k2.id) },
            { count.first shouldBe (inside + outside).size },
        )
    }

    // ---- the reasons of authentication, one witness each --------------------------------------------------------------

    @Test
    @Order(7)
    fun `REVOKED ONLY - the revocation on the key's own row, its identity active, never used - not counted, and refused`() {
        older("/kcg/v1/older")
        val key = mintKey("kcg-revoked-only")
        bind(key, "/kcg/v1")
        jdbc.execute("UPDATE api_keys SET is_revoked = TRUE WHERE id = '${key.id}'")

        val count = count("/kcg/v1/home")
        assertAll(
            { identityActive(key) shouldBe "true" },
            { count shouldBe (0 to 1) },
            { code(key, "/kcg/v1/home") shouldBe (401 to API_KEY_INVALID) },
        )
    }

    @Test
    @Order(8)
    fun `the product's own revoke - the key and its identity - not counted, and refused`() {
        older("/kch/v1/older")
        val key = mintKey("kch-revoked")
        bind(key, "/kch/v1")
        given()
            .port(port)
            .asSession(adminSession())
            .`when`()
            .delete("/api/v1/auth/api-keys/${key.id}")
            .then()
            .statusCode(204)

        val count = count("/kch/v1/home")
        assertAll(
            { identityActive(key) shouldBe "false" },
            { count shouldBe (0 to 1) },
            { code(key, "/kch/v1/home").first shouldBe 401 },
        )
    }

    @Test
    @Order(9)
    fun `the key's identity deactivated, the key neither revoked nor expired - not counted, and refused`() {
        older("/kci/v1/older")
        val key = mintKey("kci-identity")
        bind(key, "/kci/v1")
        jdbc.execute("UPDATE users SET is_active = FALSE WHERE id = (SELECT user_id FROM api_keys WHERE id = '${key.id}')")
        forgetIdentity(key)

        val count = count("/kci/v1/home")
        assertAll(
            { count shouldBe (0 to 1) },
            { code(key, "/kci/v1/home") shouldBe (401 to PRINCIPAL_DEACTIVATED) },
        )
    }

    // ---- the gate's stage, with keys that authenticate --------------------------------------------------------------

    @Test
    @Order(10)
    fun `the off-surface kind - an mcp key beside a live endpoint key at the deciding node - 1 and 1`() {
        older("/kcj/v1/older")
        val endpoint = mintKey("kcj-endpoint")
        val mcp = mintMcpKey("kcj-mcp")
        bind(endpoint, "/kcj/v1")
        seedBinding(mcp, "/kcj/v1")

        val count = count("/kcj/v1/home")
        assertAll(
            { validatedKind(endpoint) shouldBe "ENDPOINT" },
            { validatedKind(mcp) shouldBe "MCP" },
            { count shouldBe (1 to 1) },
            { code(endpoint, "/kcj/v1/home").first shouldBe 200 },
            { code(mcp, "/kcj/v1/home") shouldBe (403 to KEY_KIND_REFUSED) },
        )
    }

    @Test
    @Order(11)
    fun `the same key as the ONLY row of a nearer node - 0 and 1 - it decides, the parent's key is refused, nothing counted`() {
        older("/kck/v1/orders/a/older")
        val parent = mintKey("kck-parent")
        val mcp = mintMcpKey("kck-mcp")
        bind(parent, "/kck/v1")
        seedBinding(mcp, "/kck/v1/orders")

        val count = count("/kck/v1/orders/{id}")
        assertAll(
            { validatedKind(mcp) shouldBe "MCP" },
            { count shouldBe (0 to 1) },
            { code(parent, "/kck/v1/orders/x1") shouldBe (403 to KEY_NOT_BOUND) },
            { code(mcp, "/kck/v1/orders/x1") shouldBe (403 to KEY_KIND_REFUSED) },
        )
    }

    @Test
    @Order(12)
    fun `another workspace's binding at a nearer node neither counts nor shadows - in the numbers and in the call`() {
        older("/kcl/v1/orders/a/older")
        val own = mintKey("kcl-own")
        bind(own, "/kcl/v1")
        seedForeignBinding("/kcl/v1/orders")

        val count = count("/kcl/v1/orders/{id}")
        val served = served(listOf(own), listOf("/kcl/v1/orders/x1"))
        assertAll(
            { foreignRows("/kcl/v1/orders") shouldBe 1 },
            { count shouldBe (1 to 1) },
            { served shouldBe setOf(own.id) },
        )
    }

    @Test
    @Order(13)
    fun `a node spelled with a variable, as measured - the numbers and the real call agree`() {
        older("/kcm/v1/{region}/older")
        val key = mintKey("kcm-variable-node")
        bind(key, "/kcm/v1/{region}")

        val count = count("/kcm/v1/{region}/detail")
        assertAll(
            { count shouldBe (1 to 1) },
            { raw(key, "/api/kcm/v1/%7Bregion%7D/detail") shouldBe 200 },
            { raw(key, "/api/kcm/v1/east/detail") shouldBe 403 },
        )
    }

    @Test
    @Order(14)
    fun `a POST route - 0 and 0, with a key that holds a GET binding at its parent`() {
        older("/kcn/v1/older")
        val key = mintKey("kcn-get-parent")
        bind(key, "/kcn/v1")

        count("/kcn/v1/orders", "POST") shouldBe (0 to 0)
    }

    @Test
    @Order(15)
    fun `the count agrees with the calls for both spellings of the path`() {
        older("/kcq/v1/plain/older")
        val parent = mintKey("kcq-parent")
        val near = mintKey("kcq-near")
        bind(parent, "/kcq/v1")
        bind(near, "/kcq/v1/plain")

        val count = count("/kcq/v1/plain")
        val written = "/api/kcq/v1/plain"
        val encoded = "/api/kcq/v1/pl%61in"
        val answers = listOf(parent, near).associate { it.id to listOf(raw(it, written), raw(it, encoded)) }
        val served = answers.filterValues { it.contains(200) }.keys
        assertAll(
            { count shouldBe (1 to 1) },
            { answers.getValue(parent.id) shouldBe listOf(403, 403) },
            { answers.getValue(near.id) shouldBe listOf(200, 200) },
            { count.first shouldBe served.size },
        )
    }

    // ---- what the surfaces say -----------------------------------------------------------------------------------

    @Test
    @Order(16)
    fun `what the surfaces say - a GET route under a bound parent`() {
        surfaces("/kco/v1/home", "GET", parentPrefix = "/kco/v1", older = "/kco/v1/older")
    }

    @Test
    @Order(17)
    fun `what the surfaces say - a mutation route under a bound parent`() {
        surfaces("/kcp/v1/orders", "POST", parentPrefix = "/kcp/v1", older = "/kcp/v1/older")
    }

    /**
     * The answer, the accepted audit row and the log lines of ONE step, each assertion by itself. The route's own
     * identity holds the bound prefix, so the scans remove the route key and the path first.
     */
    private fun surfaces(
        path: String,
        method: String,
        parentPrefix: String,
        older: String,
    ) {
        older(older)
        val name = "kc-sentinel-${UUID.randomUUID()}"
        val key = mintKey(name)
        bind(key, parentPrefix)
        val routeKey = if (method == "GET") path else "$method $path"
        lateinit var answer: JsonNode
        val events =
            capturingLogEvents(LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger) {
                val (status, body) = push(apiStep(api(path, method, 1)))
                answer = body
                check(status == 200) { "the step lands: $body" }
            }
        val data = answer["data"]
        val audit =
            mapper.readTree(jdbc.scalar("SELECT details_json::text FROM audit_log WHERE event = '$ACCEPTED' ORDER BY id DESC LIMIT 1"))
        val text = events.joinToString("\n") { it.formattedMessage }
        val accepted = events.map { it.formattedMessage }.single { it.startsWith("event=$ACCEPTED ") }
        val scanned = text.replace(routeKey, "").replace(path, "")
        println("event=key_count.surfaces method=$method accepted_line=$accepted")
        assertAll(
            { withClue("the answer's member set (no callable_keys or bound_nodes): $data") { names(data) shouldBe ANSWER_MEMBERS } },
            { withClue("the answer's objects row: $data") { names(data["objects"].single()) shouldBe OBJECT_MEMBERS } },
            {
                withClue("the answer row's identity is [path, method] and visibility is staged") {
                    data["objects"].single()["identity"].map { it.asText() } shouldBe listOf(path, method)
                    data["objects"].single()["outcomes"].single()["visibility"].asText() shouldBe "staged"
                }
            },
            { withClue("the audit's outer member set: $audit") { names(audit) shouldBe AUDIT_MEMBERS } },
            {
                withClue("the audit carries no callable_keys or bound_nodes") {
                    audit.has("callable_keys") shouldBe false
                    audit.has("bound_nodes") shouldBe false
                }
            },
            { withClue("no key id in the logs") { scanned shouldNotContain key.id } },
            { withClue("no key name in the logs") { scanned shouldNotContain name } },
            { withClue("no bound prefix of two segments or more in the logs") { scanned shouldNotContain parentPrefix } },
            { withClue("the operation's id is in the line") { accepted.contains(" operation_id=") shouldBe true } },
        )
    }

    // ---- the step, the numbers and the calls ---------------------------------------------------------------------

    private data class Key(
        val id: String,
        val plaintext: String,
    )

    /** An older sibling published in `published_endpoints`: the published route a fixture binds under. */
    private fun older(path: String) {
        publishLocally(path, "GET")
    }

    /**
     * Pushes [path] via envelope v1 (proving A4 staging with zero `callable_keys`/`bound_nodes`),
     * then activates it locally so `EndpointKeyCount` and live HTTP serve-path calls can verify the exact count.
     */
    private fun count(
        path: String,
        method: String = "GET",
    ): Pair<Int, Int> {
        val (status, answer) = push(apiStep(api(path, method, 1)))
        check(status == 200) { "the counted step lands: $answer" }
        val data = answer["data"]
        check(!data.has("callable_keys") && !data.has("bound_nodes")) { "staged receipt must carry no key counts: $answer" }
        check(data["objects"].single()["outcomes"].single()["visibility"].asText() == "staged") { "new API must stage: $answer" }
        publishLocally(path, method)
        val epPromo = context.getBean(Class.forName("co.datapipelines.web.pipelines.EndpointPromotion"))
        val countBean =
            checkNotNull(
                org.springframework.test.util.ReflectionTestUtils
                    .getField(epPromo, "keyCounter"),
            )
        val importer =
            checkNotNull(
                org.springframework.test.util.ReflectionTestUtils
                    .getField(epPromo, "importer"),
            )
        val methodEnum =
            Class.forName("co.datapipelines.application.endpoints.EndpointMethod").getField(method).get(null)
        val parsedPath = importer.javaClass.getMethod("parse", String::class.java).invoke(importer, path)
        val wsUuid = UUID.fromString(jdbc.scalar("SELECT id::text FROM workspaces WHERE name = '$WORKSPACE'"))
        val counted =
            countBean.javaClass
                .getMethod("of", UUID::class.java, methodEnum.javaClass, parsedPath.javaClass)
                .invoke(countBean, wsUuid, methodEnum, parsedPath)
        val callableKeys = counted.javaClass.getMethod("getCallableKeys").invoke(counted) as Int
        val boundNodes = counted.javaClass.getMethod("getBoundNodes").invoke(counted) as Int
        println("event=key_count route=$method $path callable_keys=$callableKeys bound_nodes=$boundNodes")
        return callableKeys to boundNodes
    }

    private fun publishLocally(
        path: String,
        method: String,
    ) {
        val wsId = jdbc.scalar("SELECT id::text FROM workspaces WHERE name = '$WORKSPACE'")
        val pipeId = pipelineId()
        val pipelineVersion = if ('{' in path) DECLARING_VERSION else 1
        val hash = apiHash(PIPELINE, pipelineVersion, TIMEOUT, "")
        val rowId = UUID.randomUUID().toString()
        jdbc.execute(
            "INSERT INTO published_endpoints " +
                "(id, workspace_id, path_pattern, method, pipeline_id, timeout_seconds, current_version, created_by)" +
                " VALUES ('$rowId', '$wsId', '$path', '$method', '$pipeId', 30, NULL, '$ADMIN_ID')",
        )
        jdbc.execute(
            "INSERT INTO published_endpoint_versions " +
                "(endpoint_id, version, pipeline_name, pipeline_version, timeout_seconds, description, " +
                "body_hash, status, created_by, released_by, released_at)" +
                " VALUES ('$rowId', 1, '$PIPELINE', $pipelineVersion, 30, '', '$hash', 'RELEASED', '$ADMIN_ID', '$ADMIN_ID', NOW())",
        )
        jdbc.execute("UPDATE published_endpoints SET current_version = 1 WHERE id = '$rowId'")
        val registry = context.getBean(Class.forName("co.datapipelines.application.endpoints.EndpointRegistry"))
        registry.javaClass.getMethod("invalidate").invoke(registry)
    }

    /** The keys of [keys] that a real GET of any of [paths] served. */
    private fun served(
        keys: List<Key>,
        paths: List<String>,
    ): Set<String> = keys.filter { key -> paths.any { code(key, it).first == 200 } }.map { it.id }.toSet()

    /** A real GET of [path] with [key]: its status and its error code (empty when served). */
    private fun code(
        key: Key,
        path: String,
    ): Pair<Int, String> {
        val response =
            given()
                .port(port)
                .header(API_KEY_HEADER, key.plaintext)
                .`when`()
                .get("/api$path")
                .thenReturn()
        val code = if (response.statusCode == 200) "" else response.jsonPath().getString("error.code").orEmpty()
        return response.statusCode to code
    }

    /** A GET on a raw socket, so no client rewrites [target]; its status. */
    private fun raw(
        key: Key,
        target: String,
    ): Int =
        Socket("127.0.0.1", port).use { socket ->
            val request = "GET $target HTTP/1.1\r\nHost: localhost:$port\r\n$API_KEY_HEADER: ${key.plaintext}\r\nConnection: close\r\n\r\n"
            socket.getOutputStream().write(request.toByteArray(Charsets.ISO_8859_1))
            socket.getOutputStream().flush()
            val statusLine =
                socket
                    .getInputStream()
                    .readBytes()
                    .toString(Charsets.UTF_8)
                    .lineSequence()
                    .first()
            statusLine.split(' ')[1].toInt()
        }

    // ---- keys and bindings ---------------------------------------------------------------------------------------

    private fun adminSession(): String = E2eSession.jwt(JWT_SECRET, ADMIN_ID, ADMIN_EMAIL, workspace = WORKSPACE)

    private fun mintKey(name: String): Key = mint("""{"name": "$name", "kind": "endpoint", "bindings": []}""")

    /** An `mcp` key of the promoter role, whose permissions hold the endpoint-serve permission. */
    private fun mintMcpKey(name: String): Key = mint("""{"name": "$name", "kind": "mcp", "role": "promoter"}""")

    private fun mint(body: String): Key =
        given()
            .port(port)
            .contentType(ContentType.JSON)
            .asSession(adminSession())
            .body(body)
            .`when`()
            .post("/api/v1/auth/api-keys")
            .then()
            .statusCode(201)
            .extract()
            .jsonPath()
            .let { Key(it.getString("data.id"), it.getString("data.key")) }

    /** The administrator's ordinary GET node binding at [path]. */
    private fun bind(
        key: Key,
        path: String,
    ) {
        given()
            .port(port)
            .contentType(ContentType.JSON)
            .asSession(adminSession())
            .body("""{"api_key_id": "${key.id}", "path_prefix": "$path"}""")
            .`when`()
            .post("/api/v1/endpoints/bindings")
            .then()
            .statusCode(201)
    }

    /** A GET binding row the product's bind would refuse for this key's kind — as the pre-steps importer left one. */
    private fun seedBinding(
        key: Key,
        path: String,
    ) {
        jdbc.execute(
            "INSERT INTO endpoint_key_bindings (path_prefix, api_key_id, workspace_id, method, created_by) " +
                "SELECT '$path', '${key.id}', id, 'GET', '$ADMIN_ID' FROM workspaces WHERE name = '$WORKSPACE'",
        )
    }

    /** Another workspace, a key of its own, and that key's GET binding at [path]. */
    private fun seedForeignBinding(path: String) {
        val workspace = UUID.randomUUID()
        val identity = UUID.randomUUID()
        val keyId = "dpk_FOREIGNKCLAA"
        jdbc.execute("INSERT INTO workspaces (id, name, display_name) VALUES ('$workspace', 'kc_foreign', 'Key count foreign')")
        jdbc.execute(
            "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin, kind) VALUES " +
                "('$identity', '${keyId.lowercase()}@keys.invalid', 'foreign', 'key', '$keyId', TRUE, FALSE, 'service')",
        )
        jdbc.execute(
            "INSERT INTO api_keys (id, user_id, created_by, name, key_hash, workspace_id, kind, role) VALUES " +
                "('$keyId', '$identity', '$ADMIN_ID', 'kc-foreign', 'not-a-hash', '$workspace', 'endpoint', 'api_caller')",
        )
        jdbc.execute(
            "INSERT INTO endpoint_key_bindings (path_prefix, api_key_id, workspace_id, method, created_by) " +
                "VALUES ('$path', '$keyId', '$workspace', 'GET', '$ADMIN_ID')",
        )
    }

    private fun foreignRows(path: String): Int =
        jdbc
            .scalar(
                "SELECT count(*)::text FROM endpoint_key_bindings b JOIN workspaces w ON w.id = b.workspace_id " +
                    "WHERE b.path_prefix = '$path' AND w.name <> '$WORKSPACE'",
            ).toInt()

    private fun expire(key: Key) {
        jdbc.execute("UPDATE api_keys SET expires_at = now() - interval '1 minute' WHERE id = '${key.id}'")
    }

    /**
     * A key's identity is deactivated by no product route (an administrator flips a PERSON), so the fixture writes the row
     * and then evicts the identity from the liveness cache, as every product writer of `users.is_active` does.
     */
    private fun forgetIdentity(key: Key) {
        val identity = UUID.fromString(jdbc.scalar("SELECT user_id::text FROM api_keys WHERE id = '${key.id}'"))
        val cache = context.getBean(Class.forName("co.datapipelines.auth.AuthCache"))
        try {
            cache.javaClass.getMethod("invalidateUser", UUID::class.java).invoke(cache, identity)
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    private fun identityActive(key: Key): String =
        jdbc.scalar("SELECT u.is_active::text FROM users u JOIN api_keys k ON k.user_id = u.id WHERE k.id = '${key.id}'")

    /** The test's own `validate` of the key's secret: the principal's key kind — the key AUTHENTICATES. */
    private fun validatedKind(key: Key): String {
        val service = context.getBean(Class.forName("co.datapipelines.auth.ApiKeyService"))
        val principal =
            try {
                service.javaClass.getMethod("validate", String::class.java).invoke(service, key.plaintext)
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        return principal.javaClass
            .getMethod("getKeyKind")
            .invoke(principal)
            .toString()
    }

    // ---- the step and its entries --------------------------------------------------------------------------------

    /** One release of [path]; a pattern with a variable pins the release that declares the variables. */
    private fun api(
        path: String,
        method: String,
        version: Int,
    ): ObjectNode =
        mapper.createObjectNode().apply {
            val description = "API $path v$version"
            val pipelineVersion = if ('{' in path) DECLARING_VERSION else 1
            val hash = apiHash(PIPELINE, pipelineVersion, TIMEOUT, description)
            val payload =
                mapper
                    .createObjectNode()
                    .put("path", path)
                    .put("method", method)
                    .put("version", version)
                    .put("body_hash", hash)
                    .put("pipeline", PIPELINE)
                    .put("pipeline_version", pipelineVersion)
                    .put("timeout_seconds", TIMEOUT)
                    .put("description", description)
            val pin = PromotionEnvelopeV1Helper.buildPin("pipeline", listOf(pipelineId()), pipelineVersion, pipelineHash(pipelineVersion))
            val built = PromotionEnvelopeV1Helper.buildEntry(listOf(path, method), version, hash, payload, listOf(pin))
            removeAll()
            setAll<JsonNode>(built)
        }

    /**
     * The literal pipeline's release [DECLARING_VERSION]: its first release with the path variables of the fixture's
     * patterns declared as optional strings; its hash is the receiver's own canonical form of the body.
     */
    private fun declaringRelease(): ObjectNode {
        val base = PromotionEnvelopeV1Helper.fromLegacyStepFixture(PIPELINE_FILE)
        val entry = base["entries"][0].deepCopy() as ObjectNode
        val payload = entry["payload"] as ObjectNode
        entry.put("version", DECLARING_VERSION)
        payload.put("version", DECLARING_VERSION)
        payload.put("description", "523 capture, with path variables")
        payload.put("released_at", "2026-12-02T03:30:32Z")
        payload.putObject("parameters").apply { PATH_VARIABLES.forEach { putObject(it).put("type", "STRING") } }
        val body = payload.deepCopy().apply { BODY_EXCLUDED.forEach { remove(it) } }
        val hash = hashOfPipelineBody(mapper.writeValueAsString(body))
        entry.put("body_hash", hash)
        payload.put("body_hash", hash)
        base.putArray("entries").add(entry)
        return PromotionEnvelopeV1Helper.signStep(base)
    }

    /** `PipelineRepository.computeBodyHash` over the contract's canonical form, as the receiver computes it. */
    private fun hashOfPipelineBody(json: String): String {
        val deserializer = Class.forName("co.datapipelines.pipeline.PipelineDeserializer").getConstructor().newInstance()
        val serializer = Class.forName("co.datapipelines.pipeline.PipelineSerializer").getConstructor().newInstance()
        val repository = context.getBean(Class.forName("co.datapipelines.pipeline.PipelineRepository"))
        return try {
            val pipeline = deserializer.javaClass.getMethod("readOrThrow", String::class.java).invoke(deserializer, json)
            val write = serializer.javaClass.methods.single { it.name == "write" && it.parameterCount == 1 }
            val canonical = write.invoke(serializer, pipeline)
            repository.javaClass.getMethod("computeBodyHash", String::class.java).invoke(repository, canonical) as String
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    private fun apiStep(vararg entries: ObjectNode): ObjectNode =
        PromotionEnvelopeV1Helper.buildStep(
            workspace = WORKSPACE,
            family = "api_endpoint",
            entries = entries.map { it.deepCopy() },
            stageRequired = true,
        )

    /** The receiver's own hash of an API body: `PublishedEndpointVersionRepository.hashOf`, the ONE expression. */
    private fun apiHash(
        pipeline: String,
        pipelineVersion: Int,
        timeout: Int,
        description: String,
    ): String {
        val bodyType = Class.forName("co.datapipelines.application.endpoints.EndpointVersionBody")
        val body =
            bodyType
                .getConstructor(String::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, String::class.java)
                .newInstance(pipeline, pipelineVersion, timeout, description)
        val repository = context.getBean(Class.forName("co.datapipelines.application.endpoints.PublishedEndpointVersionRepository"))
        return try {
            repository.javaClass.getMethod("hashOf", bodyType).invoke(repository, body) as String
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    private fun pipelineId(): String = literal(PIPELINE_FILE)["pipelines"][0]["id"].asText()

    private fun pipelineHash(version: Int): String =
        jdbc.scalar("SELECT body_hash FROM pipeline_versions WHERE pipeline_id = '${pipelineId()}' AND version = $version")

    private fun literal(file: String): ObjectNode {
        val stream = checkNotNull(javaClass.getResourceAsStream(file)) { "missing test resource $file" }
        return stream.use { mapper.readTree(it) as ObjectNode }
    }

    private fun names(node: JsonNode): Set<String> = node.fieldNames().asSequence().toSet()

    private fun push(body: JsonNode): Pair<Int, JsonNode> {
        val request =
            HttpRequest
                .newBuilder(URI.create("http://localhost:$port/api/v1/promotion/push"))
                .header("Content-Type", "application/json")
                .header(PROMOTION_HEADER, SERVER_KEY)
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        return response.statusCode() to mapper.readTree(response.body())
    }

    private fun registerDatasource() {
        given()
            .port(port)
            .contentType(ContentType.JSON)
            .asSession(adminSession())
            .body(
                """
                {"name": "$DATASOURCE", "display_name": "Key count", "dialect": "H2",
                 "jdbc_url": "jdbc:h2:mem:promo_key_count_$port;DB_CLOSE_DELAY=-1;MODE=PostgreSQL",
                 "username": "sa", "password": "sa"}
                """.trimIndent(),
            ).`when`()
            .post("/api/v1/datasources")
            .then()
            .extract()
            .let { check(it.statusCode() == 201) { "datasource create failed ${it.statusCode()}: ${it.body().asString()}" } }
    }

    companion object {
        private const val PROMOTION_HEADER = "DP-Promotion-Key"
        private const val API_KEY_HEADER = "DP-API-Key"
        private const val TEMPLATE_FILE = "/promotion-step/template-step.json"
        private const val PIPELINE_FILE = "/promotion-step/pipeline-step.json"
        private const val WORKSPACE = "default"
        private const val DATASOURCE = "promo_e2e_ds"
        private const val PIPELINE = "test/capture523_pipe"
        private const val TIMEOUT = 30

        /** The pipeline release that declares [PATH_VARIABLES]; releases 1 and 2 are the literal file's. */
        private const val DECLARING_VERSION = 3
        private val PATH_VARIABLES = listOf("region", "id")

        /** The members a step entry carries that are not its body: its identity, its pins and its lifecycle fields. */
        private val BODY_EXCLUDED = listOf("id", "pins", "version", "body_hash", "released_at", "caller_output")
        private const val ACCEPTED = "auth.promotion.accepted"

        private const val KEY_NOT_BOUND = "endpoint.key_not_bound"
        private const val KEY_KIND_REFUSED = "endpoint.key_kind_refused"
        private const val API_KEY_EXPIRED = "auth.api_key.expired"
        private const val API_KEY_INVALID = "auth.api_key.invalid"
        private const val PRINCIPAL_DEACTIVATED = "auth.principal_deactivated"

        /** Envelope v1 step receipt members (no callable_keys or bound_nodes under A4). */
        private val ANSWER_MEMBERS =
            setOf(
                "envelope_version",
                "operation_id",
                "step_id",
                "plan_sha256",
                "payload_sha256",
                "workspace",
                "family",
                "format_version",
                "objects",
                "counts",
                "lake_warnings",
            )

        /** The keys of an envelope v1 receipt's object row. */
        private val OBJECT_MEMBERS = setOf("identity", "object_created", "outcomes", "metadata")

        /** Envelope v1 accepted audit details (no callable_keys or bound_nodes). */
        private val AUDIT_MEMBERS =
            setOf(
                "operation_id",
                "step_id",
                "plan_sha256",
                "payload_sha256",
                "source_env",
                "peer_key_id",
                "workspace",
                "family",
                "format_version",
                "counts",
                "lake_compared",
                "lake_warnings",
                "objects",
            )

        private val database = SharedE2e.scratchDatabase("promotion_api_key_count")
        private val jdbc = LakeReferenceIndexE2eTest.ScratchJdbc(database.jdbcUrl, database.username, database.password)

        private val JWT_SECRET: String = E2eSession.newSecret()
        private val ENCRYPTION_KEY: String = E2eSession.newSecret()
        private val ADMIN_ID: String = UUID.randomUUID().toString()
        private const val ADMIN_EMAIL = "key-count@datapipelines.test"
        private val SERVER_KEY: String = "dpk-key-count-server-${UUID.randomUUID()}"
        private val seeded = AtomicBoolean(false)

        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) {
            registry.add("management.server.port") { "0" }
            registry.add("spring.datasource.url") { database.jdbcUrl }
            registry.add("spring.datasource.username") { database.username }
            registry.add("spring.datasource.password") { database.password }
            registry.add("datapipelines.redis.password") { "" }
            registry.add("datapipelines.redis.host") { SharedE2e.redisHost }
            registry.add("datapipelines.redis.port") { SharedE2e.redisPort }
            registry.add("datapipelines.jwt.secret") { JWT_SECRET }
            registry.add("datapipelines.db.encryption-key") { ENCRYPTION_KEY }
            registry.add("datapipelines.auth.local.enabled") { "true" }
            registry.add("datapipelines.auth.base-url") { "http://localhost:8080" }
            registry.add("datapipelines.posture") { "development" }
            registry.add("datapipelines.env") { "receiver-key-count" }
            registry.add("datapipelines.deployment.authoring-enabled") { "false" }
            registry.add("datapipelines.deployment.promotion.server-key") { SERVER_KEY }
        }
    }
}

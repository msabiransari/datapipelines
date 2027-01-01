package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.integration.E2eSession.asSession
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.response.Response
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.junit.jupiter.SpringExtension
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.lang.reflect.InvocationTargetException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.sql.DataSource

/**
 * promotion-tree-walk R7 with R8 inside it, layer I for the API family's RECEIVER — one server with authoring OFF over its
 * own metadata database, every request through the real route `POST /api/v1/promotion/push` with the server key. Rows
 * are compared as ordered full-table reads (byte order) of the route table, the API version table, the binding table and
 * the audit table, before and after.
 *
 * A hand-made API step is valid by construction: every arm written, a canonical `run_id`, one `pins` row per entry; its
 * `body_hash` is computed by the receiver's own repository function over the same four fields (the ONE hash expression,
 * reached by reflection: integration-tests may name only `app`), and its pin's hash is READ from the pipeline version
 * row the literal pipeline step stored. No hash is typed here.
 *
 * The routes' pipeline is the literal pipeline step's (`test/capture523_pipe`, releases 1 and 2), landed once by its own
 * step with the literal template step before it. Its one node reads `SELECT 1 AS n` from the class's H2 datasource, so
 * a served GET answers `200` with one row.
 *
 * The key counts: an answer's member SET (`callable_keys` and `bound_nodes` present exactly when `object_created` is
 * true) is asserted in every case, their VALUES where a case binds a key first (the created GET, Security 3); every shape
 * of the count beside real calls is `PromotionApiKeyCountIntegrationTest`'s.
 */
@ExtendWith(SpringExtension::class)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
@SpringBootTest(classes = [DatapipelinesApplication::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Suppress("LargeClass") // the receiver's API cases are ONE class over one booted receiver; a split re-boots it per part
class PromotionApiStepReceiveIntegrationTest {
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
                        "VALUES ('$ADMIN_ID', '$ADMIN_EMAIL', 'API receiver', 'test', 'api-recv', TRUE, TRUE) ON CONFLICT DO NOTHING",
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
            withClue("the literal pipeline step lands (the routes' pipeline at 1 and 2)") {
                push(PromotionEnvelopeV1Helper.fromLegacyStepFixture(PIPELINE_FILE)).first shouldBe 200
            }
        }
    }

    // ---- created, sent again, an existing route --------------------------------------------------------------

    @Test
    @Order(1)
    fun `created GET - 200, added staged, no key counts, and WARM registry refuses new route with opaque 404`() {
        val older = "/rcv/v1/older"
        val route = "/rcv/v1/orders/east"
        // The registry is made WARM first: an older eligible route is seeded, a key is bound at the folder,
        // and a real GET of the older route is served — proving warm registry serves eligible routes while
        // staged routes remain absent from matching (opaque 404, no Allow header).
        seedEligibleRoute(older, "GET", 1)
        val (keyId, key) = mintKey("rcv-folder-key")
        bind(keyId, "/rcv/v1")
        withClue("the older route is served before the step") { call(key, "GET", older).statusCode shouldBe 200 }

        val auditBefore = acceptedRows()
        val sent = apiStep(api(route, "GET", 1), api(route, "GET", 2, pipelineVersion = 2))
        val (status, answer) = push(sent)
        assertSoftly {
            withClue("the created step: $answer") { status shouldBe 200 }
            val row = answer["data"]["objects"].single()
            answer["data"]["family"].asText() shouldBe "api_endpoint"
            row["identity"].map { it.asText() } shouldBe listOf(route, "GET")
            row["object_created"].asBoolean() shouldBe true
            outcomes(row) shouldBe listOf(1 to "added", 2 to "added")
            visibilities(row) shouldBe listOf(1 to "staged", 2 to "staged")
            withClue("the answer counts the entries added and staged") {
                answer["data"]["counts"]["added"].asInt() shouldBe 2
                answer["data"]["counts"]["staged"].asInt() shouldBe 2
            }
            withClue("no key counts or callability members in receipt (#1291 A4)") {
                answer["data"].has("callable_keys") shouldBe false
                answer["data"].has("bound_nodes") shouldBe false
                answer.toString() shouldNotContain "callable_keys"
                answer.toString() shouldNotContain "bound_nodes"
            }
            withClue("no live published_endpoints row was created for the staged route") {
                routeCount(route, "GET") shouldBe 0
            }
            withClue("rows 1 and 2 stored STAGED under the sent numbers with the sent hashes") {
                stagedVersions(route, "GET") shouldBe
                    listOf(
                        Triple(1, "STAGED", sent["entries"][0]["body_hash"].asText()),
                        Triple(2, "STAGED", sent["entries"][1]["body_hash"].asText()),
                    )
            }
            withClue("one accepted audit row") { acceptedRows() shouldBe auditBefore + 1 }
            withClue("the WARM registry still serves the older eligible route") {
                call(key, "GET", older).statusCode shouldBe 200
            }
            withClue("even after warm registry refresh, the never-active staged route answers opaque 404 with no Allow header") {
                invalidateRegistry()
                val stagedCall = call(key, "GET", route)
                stagedCall.statusCode shouldBe 404
                stagedCall.header("Allow") shouldBe null
            }
        }
    }

    @Test
    @Order(2)
    fun `created POST - stored STAGED, no key counts, grants unchanged, and not served`() {
        val older = "/rcvw/v1/older"
        val route = "/rcvw/v1/writes"
        seedEligibleRoute(older, "GET", 1)
        val (keyId, key) = mintKey("rcvw-folder-key")
        bind(keyId, "/rcvw/v1")
        withClue("the registry is warm: the older GET is served first") { call(key, "GET", older).statusCode shouldBe 200 }

        val grantsBefore = bindingRowsOf(keyId)
        val auditBefore = acceptedRows()
        val sent = apiStep(api(route, "POST", 1), api(route, "POST", 2, pipelineVersion = 2))
        val (status, answer) = push(sent)
        assertSoftly {
            withClue("the created POST step: $answer") { status shouldBe 200 }
            val row = answer["data"]["objects"].single()
            row["identity"].map { it.asText() } shouldBe listOf(route, "POST")
            row["object_created"].asBoolean() shouldBe true
            outcomes(row) shouldBe listOf(1 to "added", 2 to "added")
            visibilities(row) shouldBe listOf(1 to "staged", 2 to "staged")
            withClue("no key counts in receipt (#1291 A4)") {
                answer["data"].has("callable_keys") shouldBe false
                answer["data"].has("bound_nodes") shouldBe false
            }
            routeCount(route, "POST") shouldBe 0
            stagedVersions(route, "POST").map { it.first to it.third } shouldBe
                listOf(1 to sent["entries"][0]["body_hash"].asText(), 2 to sent["entries"][1]["body_hash"].asText())
            acceptedRows() shouldBe auditBefore + 1
            withClue("bindings unchanged") { bindingRowsOf(keyId) shouldBe grantsBefore }
            invalidateRegistry()
            val served = call(key, "POST", route, idempotency = UUID.randomUUID().toString())
            served.statusCode shouldBe 404
            served.header("Allow") shouldBe null
        }
    }

    @Test
    @Order(3)
    fun `sent again - exact replay returns stored receipt with one audit and new operation answers unchanged staged`() {
        val route = "/rcva/v1/again"
        val sent = apiStep(api(route, "GET", 1), api(route, "GET", 2, pipelineVersion = 2))
        val (firstStatus, firstAnswer) = push(sent)
        firstStatus shouldBe 200
        val before = contentTables()
        val auditAfterFirst = acceptedRows()

        // Exact retry of the same operation_id + step_id: replays durable receipt without a second audit row.
        val (replayStatus, replayAnswer) = push(sent)
        assertSoftly {
            replayStatus shouldBe 200
            replayAnswer["data"] shouldBe firstAnswer["data"]
            contentTables() shouldBe before
            acceptedRows() shouldBe auditAfterFirst
        }

        // New operation carrying identical releases: answers unchanged/staged with one new audit row.
        val secondOp = apiStep(api(route, "GET", 1), api(route, "GET", 2, pipelineVersion = 2))
        val (status, answer) = push(secondOp)
        assertSoftly {
            withClue("the second operation: $answer") { status shouldBe 200 }
            val row = answer["data"]["objects"].single()
            row["object_created"].asBoolean() shouldBe false
            outcomes(row) shouldBe listOf(1 to "unchanged", 2 to "unchanged")
            visibilities(row) shouldBe listOf(1 to "staged", 2 to "staged")
            withClue("no key numbers in receipt") {
                answer["data"].has("callable_keys") shouldBe false
                answer["data"].has("bound_nodes") shouldBe false
            }
            withClue("the content and staging tables are byte-equal") { contentTables() shouldBe before }
            acceptedRows() shouldBe auditAfterFirst + 1
        }
    }

    @Test
    @Order(4)
    fun `existing route receives changed-pin v2 in staging while keeping switch, bindings, pointer and prior service`() {
        val route = "/rcve/v1/existing"
        seedEligibleRoute(route, "GET", 1, enabled = false)
        val (first, _) = mintKey("rcve-one")
        val (second, _) = mintKey("rcve-two")
        bind(first, route)
        bind(second, "/rcve/v1")
        val routeBefore = routeRow(route, "GET")
        val bindingsBefore = tableDigest("endpoint_key_bindings")
        val (status, answer) = push(apiStep(api(route, "GET", 2, pipelineVersion = 2)))
        assertSoftly {
            withClue("release 2 to an existing route with changed pin: $answer") { status shouldBe 200 }
            val row = answer["data"]["objects"].single()
            row["object_created"].asBoolean() shouldBe false
            outcomes(row) shouldBe listOf(2 to "added")
            visibilities(row) shouldBe listOf(2 to "staged")
            withClue("the route row (its switch, its pointer) is byte-equal") { routeRow(route, "GET") shouldBe routeBefore }
            withClue("both binding rows are byte-equal") { tableDigest("endpoint_key_bindings") shouldBe bindingsBefore }
            withClue("release 2 landed in promotion_staged_version, not published_endpoint_versions") {
                storedVersions(route, "GET").map { it.first } shouldBe listOf(1)
                stagedVersions(route, "GET").map { it.first to it.second } shouldBe listOf(2 to "STAGED")
            }
        }

        // Prior service: an enabled eligible route serving v1 keeps serving v1 after v2 (changed pin) stages.
        val active = "/rcve/v1/active"
        seedEligibleRoute(active, "GET", 1, enabled = true)
        val (activeKeyId, activeKey) = mintKey("rcve-active")
        bind(activeKeyId, active)
        call(activeKey, "GET", active).statusCode shouldBe 200
        val (stagedStatus, stagedAnswer) = push(apiStep(api(active, "GET", 2, pipelineVersion = 2)))
        assertSoftly {
            withClue("active route v2 stages: $stagedAnswer") { stagedStatus shouldBe 200 }
            visibilities(stagedAnswer["data"]["objects"].single()) shouldBe listOf(2 to "staged")
            routeRow(active, "GET").getValue("current_version") shouldBe "1"
            invalidateRegistry()
            call(activeKey, "GET", active).statusCode shouldBe 200
        }
    }

    @Test
    @Order(5)
    fun `an existing route WITHOUT a pointer receives 2 - staged in promotion_staged_version, pointer stays absent`() {
        val route = "/rcvn/v1/pointerless"
        seedEligibleRoute(route, "GET", 1, setPointer = false)
        val (status, answer) = push(apiStep(api(route, "GET", 2, pipelineVersion = 2)))
        assertSoftly {
            withClue("release 2 to a pointerless route: $answer") { status shouldBe 200 }
            val row = answer["data"]["objects"].single()
            row["object_created"].asBoolean() shouldBe false
            outcomes(row) shouldBe listOf(2 to "added")
            visibilities(row) shouldBe listOf(2 to "staged")
            routeRow(route, "GET").getValue("current_version") shouldBe ""
            stagedVersions(route, "GET").map { it.first to it.second } shouldBe listOf(2 to "STAGED")
        }
    }

    @Test
    @Order(6)
    fun `a step whose sender asked for no staging - the receiver stages a new route and a changed pin, not a description`() {
        val created = "/rcvs/v1/created"
        val served = "/rcvs/v1/served"
        seedEligibleRoute(served, "GET", 1)

        fun visibilityOf(entry: ObjectNode): List<Pair<Int, String>> {
            val (status, answer) = push(apiStep(entry, stageRequired = false))
            withClue("$answer") { status shouldBe 200 }
            return visibilities(answer["data"]["objects"].single())
        }

        withClue("a new route") { visibilityOf(api(created, "GET", 1)) shouldBe listOf(1 to "staged") }
        withClue("no live route for it") { routeCount(created, "GET") shouldBe 0 }
        withClue("only the description differs from what is served") {
            visibilityOf(api(served, "GET", 2, description = "another text")) shouldBe listOf(2 to "eligible")
        }
        withClue("another pipeline version") { visibilityOf(api(served, "GET", 3, pipelineVersion = 2)) shouldBe listOf(3 to "staged") }
        withClue("what is served is the owner's to move") { routeRow(served, "GET").getValue("current_version") shouldBe "1" }
        storedVersions(served, "GET").map { it.first } shouldBe listOf(1, 2)
        stagedVersions(served, "GET").map { it.first } shouldBe listOf(3)
    }

    // ---- R7.3 / O11, R8 (a), R8 (c) ----------------------------------------------------------------------------

    @Test
    @Order(10)
    fun `R7_3 O11 - the number stored with another body, and held by a DISCARDED row - version_taken, the two ways on, never delete`() {
        val route = "/rcvc/v1/conflict"
        seedEligibleRoute(route, "GET", 1)
        seedEligibleVersion(route, "GET", 2, pipelineVersion = 2)
        assertSoftly {
            val other = assertRefused(apiStep(api(route, "GET", 2, pipelineVersion = 2, description = "other content")), CONFLICT, 409)
            assertVersionTaken(other)
            // REPOSITORY FIXTURE: release 2's row discarded, a state no receiver route makes.
            jdbc.execute(
                "UPDATE published_endpoint_versions SET status = 'DISCARDED', discarded_at = NOW() WHERE version = 2 AND endpoint_id = " +
                    "(SELECT id FROM published_endpoints WHERE path_pattern = '$route' AND method = 'GET')",
            )
            val discarded = assertRefused(apiStep(api(route, "GET", 2, pipelineVersion = 2)), CONFLICT, 409)
            assertVersionTaken(discarded)
            withClue("the conflict at the first look wins over a failing pin of another release of the step") {
                val failingPin = api(route, "GET", 3, pipelineVersion = 2).also { pinRow(it).put("body_hash", NO_SUCH_HASH) }
                assertRefused(apiStep(api(route, "GET", 2, pipelineVersion = 2, description = "other"), failingPin), CONFLICT, 409)
            }
        }
    }

    @Test
    @Order(11)
    fun `R8 a - one field changed after the hash was taken - hash_mismatch, for a release that would be added and one unchanged`() {
        val route = "/rcvh/v1/hash"
        push(apiStep(api(route, "GET", 1))).first shouldBe 200
        assertSoftly {
            val added = api(route, "GET", 2, pipelineVersion = 2).put("description", "changed after the hash")
            val answer = assertRefused(apiStep(added), HASH_MISMATCH, 400)
            answer["error"]["details"]["version"].asInt() shouldBe 2
            val unchanged = api(route, "GET", 1).put("description", "changed after the hash")
            assertRefused(apiStep(unchanged), HASH_MISMATCH, 400)
        }
    }

    @Test
    @Order(12)
    fun `R8 c - a NEW release at 301 - timeout_out_of_bounds with 301, 1 and 300, nothing stored`() {
        val route = "/rcvt/v1/timeout"
        val answer = assertRefused(apiStep(api(route, "GET", 1, timeout = 301)), TIMEOUT_OUT_OF_BOUNDS, 409)
        val details = answer["error"]["details"]
        listOf(details["timeout_seconds"].asInt(), details["minimum"].asInt(), details["maximum"].asInt()) shouldBe listOf(301, 1, 300)
        routeCount(route, "GET") shouldBe 0
        stagedCount(route, "GET") shouldBe 0
    }

    // ---- the path ------------------------------------------------------------------------------------------------

    @Test
    @Order(20)
    fun `the path, four spellings - the parser's three refusals, then one spelling - each writes nothing`() {
        assertSoftly {
            assertRefused(apiStep(api("/Acme/v1/orders", "GET", 1)), "endpoint.path_invalid", 400)
            val reserved = assertRefused(apiStep(api("/v1/orders/daily", "GET", 1)), "endpoint.path_reserved", 400)
            withClue("the reserved category names its segment: $reserved") {
                reserved["error"]["details"]["segment"]?.asText() shouldBe "v1"
            }
            val suffix = assertRefused(apiStep(api("/acme/v1/executions/{id}", "GET", 1)), "endpoint.path_reserved", 400)
            withClue("the polling suffix is named: $suffix") {
                suffix["error"]["details"]["segment"]?.asText() shouldBe "executions/{id}"
            }
            val alias = assertRefused(apiStep(api("/api/acme/v1/orders", "GET", 1)), STEP_MALFORMED, 400)
            alias["error"]["details"]["reason"].asText() shouldBe "entry_invalid"
            alias["error"]["details"]["path"].asText() shouldBe "entries[0].payload.path"
        }
    }

    @Test
    @Order(21)
    fun `one spelling - against a target that holds the canonical route, the alias changes nothing, and two spellings are untied`() {
        val canonical = "/rcvs/v1/spelling"
        val (status, answer) = push(apiStep(api(canonical, "GET", 1)))
        withClue("the floor: the canonical step stages, named by the SENT identity: $answer") {
            status shouldBe 200
            answer["data"]["objects"].single()["identity"].map { it.asText() } shouldBe listOf(canonical, "GET")
        }
        assertSoftly {
            val alias = assertRefused(apiStep(api("/api$canonical", "GET", 2, pipelineVersion = 2)), STEP_MALFORMED, 400)
            alias["error"]["details"]["reason"].asText() shouldBe "entry_invalid"
            routeCount("/api$canonical", "GET") shouldBe 0
            stagedCount("/api$canonical", "GET") shouldBe 0
            val untied = assertRefused(apiStep(api(canonical, "GET", 2), api("/api$canonical", "GET", 3)), STEP_MALFORMED, 400)
            untied["error"]["details"]["reason"].asText() shouldBe "objects_not_tied"
        }
    }

    // ---- R8 (b): the pin -----------------------------------------------------------------------------------------

    @Test
    @Order(30)
    fun `R8 b - the pinned name unknown, the pinned number absent, DRAFT and DISCARDED - pipeline_version not_found, GET and POST`() {
        assertSoftly {
            for (method in listOf("GET", "POST")) {
                val route = "/rcvp/v1/${method.lowercase()}"
                val unknown =
                    api(route, method, 1).also {
                        it.put("pipeline", "test/no_such_pipe")
                        pinRow(it).put("key", "test/no_such_pipe").put("id", newId())
                        it.put("body_hash", apiHash("test/no_such_pipe", 1, TIMEOUT, it["description"].asText()))
                    }
                assertRefused(apiStep(unknown), PIPELINE_VERSION_NOT_FOUND, 400)
                val absent = api(route, method, 1, pipelineVersion = 2).also { pinned(it, 9, NO_SUCH_HASH) }
                assertRefused(apiStep(absent), PIPELINE_VERSION_NOT_FOUND, 400)
                // The pinned pipeline of the two cases below: released at 1 and 2 by the authoring server, then its release
                // 1 discarded (the pointer stays on 2) and a third revision left as a DRAFT. Each pin names the stored hash
                // of the number it pins, so the status is the only property that fails.
                val name = "test/rcvp_status_${method.lowercase()}"
                val pipelineId = landPipeline(name, draftAfter = true)
                withClue("the discard of release 1 lands") { discard(pipelineId).code shouldBe null }
                withClue("the preconditions: 1 DISCARDED, 2 RELEASED, 3 DRAFT") {
                    pipelineStatuses(pipelineId) shouldBe listOf(1 to "DISCARDED", 2 to "RELEASED", 3 to "DRAFT")
                }
                val draft = apiOver(route, method, 1, name, pipelineId, pipelineVersion = 3)
                val draftAnswer = assertRefused(apiStep(draft), PIPELINE_VERSION_NOT_FOUND, 400)
                withClue("the DRAFT pin is named: $draftAnswer") {
                    draftAnswer["error"]["details"]["pipeline_version"].asInt() shouldBe 3
                }
                val discarded = apiOver(route, method, 1, name, pipelineId, pipelineVersion = 1)
                val discardedAnswer = assertRefused(apiStep(discarded), PIPELINE_VERSION_NOT_FOUND, 400)
                withClue("the DISCARDED pin is named: $discardedAnswer") {
                    discardedAnswer["error"]["details"]["pipeline_version"].asInt() shouldBe 1
                }
                // A receiver refuses to boot over a stored draft, and Order 60 boots one over this database: the draft is
                // purged by the authoring server's own route once its case has run.
                purgeDraft(pipelineId)
                withClue("no $method route") { routeCount(route, method) shouldBe 0 }
            }
        }
    }

    /**
     * R8 (b)'s "agree at the newest, differ at the pinned": a pipeline of the case's own, released on this target at P = 1
     * and N = 2 by the authoring server ([landPipeline]). The source's body at N is the body the target stores at N; its
     * body at P is the target's body at P with one member changed. Both source hashes are computed by the family's own
     * code ([groupHash]) over those bodies, and read back before the step: the source's hash at N EQUALS the stored one,
     * its hash at P DIFFERS from the stored one, and the pins row's id is the target's pipeline with P RELEASED, so the
     * hash is the only property that fails. The step pins P with the source's hash at P.
     */
    @Test
    @Order(31)
    fun `R8 b - the servers agree at the newest release N, differ at the pinned P below it - version_conflict naming P, GET, POST`() {
        author()
        assertSoftly {
            for (method in listOf("GET", "POST")) {
                val tag = method.lowercase()
                val name = "test/rcvd_differ_$tag"
                val pipelineId = landPipeline(name)
                val storedAtNewest = storedPipelineHash(pipelineId, NEWEST)
                val storedAtPinned = storedPipelineHash(pipelineId, PINNED)
                val sourceAtNewest = groupHash(storedPipelineBody(pipelineId, NEWEST))
                val sourceAtPinned =
                    groupHash(storedPipelineBody(pipelineId, PINNED).put("description", "held case, as the source holds it"))
                val route = "/rcvd/v1/differ_$tag"
                val entry =
                    apiOver(route, method, 1, name, pipelineId, pipelineVersion = PINNED).also { pinned(it, PINNED, sourceAtPinned) }
                withClue("$method - the preconditions, read back before the step") {
                    withClue("(a) the servers agree at the newest release") { sourceAtNewest shouldBe storedAtNewest }
                    withClue("(b) the servers differ at the pinned release") { sourceAtPinned shouldNotBe storedAtPinned }
                    withClue("(c) the pins row names the target's pipeline, its pinned release RELEASED") {
                        pinRow(entry)["id"].asText() shouldBe pipelineId
                        pipelineStatuses(pipelineId) shouldBe listOf(PINNED to "RELEASED", NEWEST to "RELEASED")
                    }
                }
                val tablesBefore = contentTables()
                val answer = assertRefused(apiStep(entry), PIPELINE_CONFLICT, 409)
                withClue("$method - the refusal names the pipeline and the pinned release by member: $answer") {
                    val details = answer["error"]?.get("details")
                    details?.get("object")?.get("name")?.asText() shouldBe name
                    details?.get("object")?.get("id")?.asText() shouldBe pipelineId
                    details?.get("version")?.asInt() shouldBe PINNED
                }
                withClue("$method - no route") { routeCount(route, method) shouldBe 0 }
                withClue("$method - the route, version and binding tables, read whole, are byte-equal") {
                    contentTables() shouldBe tablesBefore
                }
            }
        }
    }

    @Test
    @Order(32)
    fun `R8 b - the pinned name held by another pipeline id - pin_identity_mismatch naming both ids, and its control lands`() {
        val route = "/rcvi/v1/identity"
        val foreign = newId()
        val other = api(route, "GET", 1).also { pinRow(it).put("id", foreign) }
        val answer = assertRefused(apiStep(other), PIN_IDENTITY_MISMATCH, 409)
        withClue("the refusal names the expected id, the one the step sent, and the found id, the target's: $answer") {
            answer["error"]["details"]["expected_id"]?.asText() shouldBe foreign
            answer["error"]["details"]["found_id"]?.asText() shouldBe pipelineId()
        }
        withClue("the control: the same entry with the stored id lands") { push(apiStep(api(route, "GET", 1))).first shouldBe 200 }
    }

    @Test
    @Order(33)
    fun `two releases, two pipeline versions - each row names its own pin, a moved pins row is pins_mismatch, none is pins_missing`() {
        val route = "/rcv2/v1/two"
        assertSoftly {
            val first = api(route, "GET", 1)
            val second = api(route, "GET", 2, pipelineVersion = 2)
            val swapped = second.deepCopy().also { (it["pins"] as ArrayNode).removeAll().add(pinRow(first).deepCopy()) }
            assertRow(apiStep(first, swapped), STEP_MALFORMED, 400, "pins_mismatch")
            val bare = second.deepCopy().also { it.remove("pins") }
            assertRow(apiStep(first, bare), INVALID_PARAM_TYPE, 400, "missing")
            push(apiStep(first, second)).first shouldBe 200
            jdbc
                .rows(
                    "SELECT version::text AS v, convert_from(portable_bytes, 'UTF8') AS body " +
                        "FROM promotion_staged_version " +
                        "WHERE family = 'api_endpoint' AND canonical_identity = '${canonicalEndpointId(route, "GET")}' " +
                        "ORDER BY version",
                ).map { row ->
                    val payload = mapper.readTree(row.getValue("body"))
                    listOf(row.getValue("v"), payload["pipeline"].asText(), payload["pipeline_version"].asText())
                } shouldBe
                listOf(listOf("1", PIPELINE, "1"), listOf("2", PIPELINE, "2"))
        }
    }

    @Test
    @Order(34)
    fun `late failure - releases 1 and 2 absent, 2's pin not stored - the refusal is 2's, neither 1 nor the route exists`() {
        val route = "/rcvl/v1/late"
        val late = api(route, "GET", 2, pipelineVersion = 2).also { pinned(it, 9, NO_SUCH_HASH) }
        val answer = assertRefused(apiStep(api(route, "GET", 1), late), PIPELINE_VERSION_NOT_FOUND, 400)
        withClue("the refusal is release 2's: $answer") { answer["error"]["details"]["version"].asInt() shouldBe 2 }
        routeCount(route, "GET") shouldBe 0
    }

    /**
     * R8 (b)'s OTHER-OWNER fixture, built apart so that the id is the ONLY property that fails: the step pins `new` at 2
     * with the source's id I; on this target ANOTHER pipeline, J, holds the name `new` and a RELEASED 2 whose stored hash is
     * the `pins` row's. Before the step the preconditions are read back: J is not I, the stored hash equals the sent one,
     * the native pin validation admits the release for the step's method, and the timeout is inside the bounds. Then the
     * step is `pin_identity_mismatch` with `expected_id` I and `found_id` J, nothing stored; its control, the same entry
     * with the `pins` row's id set to J, lands.
     */
    @Test
    @Order(37)
    fun `R8 b - OTHER OWNER - another pipeline holds the pinned name and an equal release - pin_identity_mismatch, both ids, GET, POST`() {
        author()
        assertSoftly {
            for (method in listOf("GET", "POST")) {
                val tag = method.lowercase()
                val name = "test/rcvo_new_$tag"
                val found = landPipeline(name)
                val expected = newId()
                val route = "/rcvo/v1/owner_$tag"
                val entry = apiOver(route, method, 1, name, found, pipelineVersion = 2).also { pinRow(it).put("id", expected) }
                withClue("$method - the preconditions, read back before the step") {
                    expected shouldNotBe found
                    jdbc.scalar(
                        "SELECT v.body_hash FROM pipeline_versions v JOIN pipelines p ON p.id = v.pipeline_id " +
                            "WHERE p.name = '$name' AND p.workspace_id = '${workspaceId()}' AND v.version = 2",
                    ) shouldBe pinRow(entry)["body_hash"].asText()
                    nativePinAdmits(route, method, name, 2, entry["description"].asText()) shouldBe true
                    (TIMEOUT in timeoutBounds()) shouldBe true
                }
                val answer = assertRefused(apiStep(entry), PIN_IDENTITY_MISMATCH, 409)
                withClue("$method - the refusal names I as expected and J as found: $answer") {
                    answer["error"]["details"]["expected_id"]?.asText() shouldBe expected
                    answer["error"]["details"]["found_id"]?.asText() shouldBe found
                }
                withClue("$method - no route") { routeCount(route, method) shouldBe 0 }
                val control = entry.deepCopy().also { pinRow(it).put("id", found) }
                withClue("$method - the control: the same entry with the pins row's id set to J lands") {
                    push(apiStep(control)).first shouldBe 200
                }
            }
        }
    }

    /**
     * A26's THE PIN, hand-made at this receiver: the target holds the pipeline [landPipeline] made under the name `old`
     * ONLY, and the step pins `new` at 2 with THAT pipeline's id and its stored hash of 2. The pin resolves by name, never
     * by id, so the step is refused with the pointer on 2 and again with the pointer moved to 1 by the receiver's own
     * switch, and nothing is written either time.
     */
    @Test
    @Order(35)
    fun `R8 b - THE PIN - the target holds the pipeline only as old, the step pins new at 2 - not_found at either pointer, GET and POST`() {
        author()
        assertSoftly {
            for (method in listOf("GET", "POST")) {
                val tag = method.lowercase()
                val old = "test/rcvn_old_$tag"
                val pipelineId = landPipeline(old)
                val route = "/rcvn/v1/pin_$tag"
                val step = apiStep(apiOver(route, method, 1, "test/rcvn_new_$tag", pipelineId, pipelineVersion = 2))
                withClue("the step's pin carries the id of the pipeline the target names old") {
                    step["entries"][0]["pins"][0]["identity"][0].asText() shouldBe pipelineId
                }
                for (pointer in listOf("2", "1")) {
                    if (pointer == "1") switchPointer(pipelineId, 1)
                    withClue("$method, the precondition: the target's pointer of old is on $pointer") {
                        pipelinePointer(pipelineId) shouldBe pointer
                    }
                    val answer = assertRefused(step, PIPELINE_VERSION_NOT_FOUND, 400)
                    withClue("$method, pointer $pointer - the pinned name and number are named: $answer") {
                        answer["error"]["details"]["pipeline"].asText() shouldBe "test/rcvn_new_$tag"
                        answer["error"]["details"]["pipeline_version"].asInt() shouldBe 2
                    }
                    withClue("$method, pointer $pointer - no route") { routeCount(route, method) shouldBe 0 }
                }
            }
        }
    }

    /**
     * R8 (d) through the receiver's route: a step whose release passes (b) — the shared pipeline at release 1, its stored
     * id and hash — and (c), at a path that binds a variable the pinned pipeline does not declare. The native validation
     * the import runs under the guard answers it, as a native save would: `400 endpoint.path_variable_unknown` naming the
     * sent path and the undeclared name; no route, the content tables byte-equal, no accepted audit row. The control: the
     * same step at a path without the variable lands.
     */
    @Test
    @Order(38)
    fun `R8 d - a path variable the pinned pipeline does not declare - the native path_variable_unknown, nothing stored, GET and POST`() {
        assertSoftly {
            for (method in listOf("GET", "POST")) {
                val tag = method.lowercase()
                val route = "/rcvq/v1/$tag/{any}"
                val tablesBefore = contentTables()
                val auditBefore = acceptedRows()
                val answer = assertRefused(apiStep(api(route, method, 1)), PATH_VARIABLE_UNKNOWN, 400)
                withClue("$method - the details name the sent path and the undeclared variable: $answer") {
                    val details = answer["error"]?.get("details")
                    details?.get("path_pattern")?.asText() shouldBe route
                    details?.get("undeclared")?.map { it.asText() } shouldBe listOf("any")
                }
                withClue("$method - no route") { routeCount(route, method) shouldBe 0 }
                withClue("$method - the route, version and binding tables, read whole, are byte-equal") {
                    contentTables() shouldBe tablesBefore
                }
                withClue("$method - no accepted audit row") { acceptedRows() shouldBe auditBefore }
                val control = "/rcvq/v1/$tag/fixed"
                withClue("$method - the control: the same step at a path without the variable lands") {
                    push(apiStep(api(control, method, 1))).first shouldBe 200
                }
            }
        }
    }

    /**
     * Security 6 at the step: a route another workspace V holds on this target. Three steps of the step's own workspace,
     * each its own send — (i) the same path and method at release 2, (ii) the same path with POST, (iii) a variable path
     * that overlaps it without being equal — are each answered as a creation there is: `409 endpoint.path_conflict`, its
     * details the one member `path_pattern` equal to the sent path, and nothing of V in the answer. V's rows are read
     * whole before and after; the step's workspace gains no route. The control: (i)'s entry with only its path changed, to a
     * path nobody holds, lands with release 2 added.
     */
    @Test
    @Order(36)
    fun `Security 6 - a route another workspace holds - each step is the redacted path_conflict, V's rows unchanged, the control lands`() {
        val other = seedOtherWorkspaceRoute(OTHER_PATH)
        val cases =
            listOf(
                "(i) the same path and method, release 2" to api(OTHER_PATH, "GET", 2, pipelineVersion = 2),
                "(ii) the same path, POST, release 1" to api(OTHER_PATH, "POST", 1),
                "(iii) an overlapping variable path" to api(OTHER_OVERLAP, "GET", 1),
            )
        assertSoftly {
            for ((label, entry) in cases) {
                val method = entry["method"].asText()
                val path = entry["path"].asText()
                val otherBefore = otherWorkspaceRows(other)
                val tablesBefore = contentTables()
                val auditBefore = acceptedRows()
                val sent = apiStep(entry)
                val (status, answer) = push(sent)
                withClue("$label - the status and code: $answer") {
                    status shouldBe 409
                    answer["error"]?.get("code")?.asText() shouldBe PATH_CONFLICT
                }
                withClue("$label - the details are exactly the sent path: $answer") {
                    val details = answer["error"]?.get("details")
                    details?.fieldNames()?.asSequence()?.toList() shouldBe listOf("path_pattern")
                    details?.get("path_pattern")?.asText() shouldBe path
                }
                val text = answer.toString()
                withClue("$label - the answer names nothing of V: $text") {
                    text shouldNotContain other.name
                    text shouldNotContain other.workspaceId
                    text shouldNotContain other.routeId
                    if (path != OTHER_PATH) text shouldNotContain OTHER_PATH
                }
                withClue("$label - V's route and version rows are byte-equal") { otherWorkspaceRows(other) shouldBe otherBefore }
                withClue("$label - the step's workspace holds no route at the path") {
                    jdbc.scalar(
                        "SELECT count(*)::text FROM published_endpoints WHERE path_pattern = '$path' AND method = '$method' " +
                            "AND workspace_id = '${workspaceId()}'",
                    ) shouldBe "0"
                }
                withClue("$label - the route, version and binding tables, read whole, are byte-equal") {
                    contentTables() shouldBe tablesBefore
                }
                withClue("$label - no accepted audit row") { acceptedRows() shouldBe auditBefore }
            }
        }
        // The control: (i)'s entry with its path alone changed — the same method, release 2 and pin at pipeline release 2.
        val (controlStatus, controlAnswer) = push(apiStep(api(CONTROL_PATH, "GET", 2, pipelineVersion = 2)))
        withClue("the control: (i)'s entry at a path nobody holds lands, release 2 added: $controlAnswer") {
            controlStatus shouldBe 200
            outcomes(controlAnswer["data"]["objects"].single()) shouldBe listOf(2 to ADDED)
        }
    }

    // ---- A17 at level 2 ------------------------------------------------------------------------------------------

    @Test
    @Order(40)
    fun `A17 at level 2 - a mixed-identity step is objects_not_tied, and rows 8, 9, 10, 10a and 12 each answer their own row`() {
        assertSoftly {
            val mixed = apiStep(api("/rcvx/v1/one", "GET", 1), api("/rcvx/v1/two", "GET", 2))
            assertRow(mixed, STEP_MALFORMED, 400, "objects_not_tied")
            routeCount("/rcvx/v1/one", "GET") shouldBe 0
            stagedCount("/rcvx/v1/one", "GET") shouldBe 0
            val route = "/rcvx/v1/rows"
            assertRow(apiStep(api(route, "GET", 1).also { it.remove("method") }), STEP_MALFORMED, 400, "identity_missing")
            assertRow(apiStep(api(route, "GET", 1).also { it.remove("version") }), STEP_MALFORMED, 400, "version_missing")
            assertRow(apiStep(api(route, "GET", 1).also { it.remove("pins") }), INVALID_PARAM_TYPE, 400, "missing")
            assertRow(apiStep(api(route, "GET", 1).also { it.put("timeout_seconds", "30") }), STEP_MALFORMED, 400, "entry_invalid")
            assertRow(apiStep(api(route, "GET", 2), api(route, "GET", 1)), STEP_MALFORMED, 400, "versions_not_ascending")
        }
    }

    @Test
    @Order(41)
    fun `the old sender - an old-shape endpoints body without envelope_version answers sender_outdated, nothing written`() {
        val old =
            literal(PIPELINE_FILE).apply {
                remove("run_id")
                putArray("pipelines")
                putArray("endpoints")
                    .addObject()
                    .put("path", "/rcvo/v1/old")
                    .put("pipeline", PIPELINE)
                    .put("timeout_seconds", TIMEOUT)
            }
        assertRefused(old, SENDER_OUTDATED, 409)
        withClue("the legacy level-2 body without envelope_version also answers sender_outdated") {
            val legacyLevel2 =
                literal(PIPELINE_FILE).apply {
                    put("run_id", newId())
                    putArray("pipelines")
                    putArray("endpoints").add(api("/rcvo/v1/new_shape", "GET", 1))
                }
            assertRefused(legacyLevel2, SENDER_OUTDATED, 409)
        }
    }

    // ---- the audit store, Security 3 -----------------------------------------------------------------------------

    @Test
    @Order(50)
    fun `the audit insert fails for an API step - no route, no version row, no staged row, then the same step commits once`() {
        val route = "/rcvu/v1/audit"
        val body = apiStep(api(route, "GET", 1))
        val before = fingerprint()
        val auditBefore = acceptedRows()
        // REPOSITORY FIXTURE: the audit store made to refuse the accepted row — a trigger of the test's own, dropped in
        // the finally.
        jdbc.execute(AUDIT_REFUSAL_FUNCTION)
        jdbc.execute("CREATE TRIGGER api_audit_refusal BEFORE INSERT ON audit_log FOR EACH ROW EXECUTE FUNCTION api_refuse_accepted()")
        val (status, answer) =
            try {
                push(body)
            } finally {
                jdbc.execute("DROP TRIGGER IF EXISTS api_audit_refusal ON audit_log")
            }
        assertSoftly {
            withClue("the server's error: $answer") { status shouldBe 500 }
            withClue("no route, no version row, no staged row, no accepted row") { fingerprint() shouldBe before }
            val (again, saved) = push(body)
            withClue("the same step with the audit store back: $saved") { again shouldBe 200 }
            outcomes(saved["data"]["objects"].single()) shouldBe listOf(1 to "added")
            visibilities(saved["data"]["objects"].single()) shouldBe listOf(1 to "staged")
            acceptedRows() shouldBe auditBefore + 1
        }
    }

    @Test
    @Order(51)
    fun `Security 3 - unexpected callable_keys is refused closed-field, and a valid staged step omits key counts and is not served`() {
        val route = "/rcvk/v1/numbers"
        seedEligibleRoute("/rcvk/v1/older", "GET", 1)
        val (keyId, key) = mintKey("rcvk-folder-key")
        bind(keyId, "/rcvk/v1")
        val forged = apiStep(api(route, "GET", 1)).put("callable_keys", 99).put("bound_nodes", 99)
        assertRow(forged, INVALID_PARAM_TYPE, 400, "unknown_key")

        val (status, answer) = push(apiStep(api(route, "GET", 1)))
        assertSoftly {
            withClue("the clean step stages: $answer") { status shouldBe 200 }
            answer["data"].has("callable_keys") shouldBe false
            answer["data"].has("bound_nodes") shouldBe false
            answer.toString() shouldNotContain "callable_keys"
            answer.toString() shouldNotContain "bound_nodes"
            invalidateRegistry()
            val served = call(key, "GET", route)
            served.statusCode shouldBe 404
            served.header("Allow") shouldBe null
        }
    }

    // ---- the bounds changed between two pushes, target_changed ---------------------------------------------------

    @Test
    @Order(60)
    fun `the bounds changed between two pushes - the release at 60 is unchanged under a ceiling of 30, a new one at 31 is out of bounds`() {
        val narrowPort = narrowPort()
        val route = "/rcvb/v1/bounds"
        val firstPush = apiStep(api(route, "GET", 1, timeout = WIDE_TIMEOUT))
        val (first, landed) = push(firstPush)
        withClue("the receiver with the default bounds stages the release at 60: $landed") { first shouldBe 200 }
        outcomes(landed["data"]["objects"].single()) shouldBe listOf(1 to "added")
        val before = contentTables()
        val auditBefore = acceptedRows()
        val secondOp = apiStep(api(route, "GET", 1, timeout = WIDE_TIMEOUT))
        val (status, answer) = push(secondOp, narrowPort)
        assertSoftly {
            withClue("a new operation with the same release to the receiver whose ceiling is 30: $answer") { status shouldBe 200 }
            outcomes(answer["data"]["objects"].single()) shouldBe listOf(1 to "unchanged")
            visibilities(answer["data"]["objects"].single()) shouldBe listOf(1 to "staged")
            withClue("the route, version, binding, and staging tables byte-equal") { contentTables() shouldBe before }
            withClue("exactly one more accepted audit row") { acceptedRows() shouldBe auditBefore + 1 }
        }
        val fresh = apiStep(api(route, "GET", 2, timeout = NARROW_MAX + 1))
        val refused = assertRefused(fresh, TIMEOUT_OUT_OF_BOUNDS, 409, at = narrowPort)
        val details = refused["error"]["details"]
        listOf(details["timeout_seconds"].asInt(), details["minimum"].asInt(), details["maximum"].asInt()) shouldBe
            listOf(NARROW_MAX + 1, 1, NARROW_MAX)
        stagedVersions(route, "GET").map { it.first } shouldBe listOf(1)
    }

    @Test
    @Order(61)
    fun `target_changed - a stored release purged while the step waits at the guard - the object and the release named, nothing saved`() {
        val route = "/rcvc/v1/changed"
        val (status, landed) = push(apiStep(api(route, "GET", 1)))
        withClue("release 1 stages: $landed") { status shouldBe 200 }
        val auditBefore = acceptedRows()
        val (refused, answer) =
            withGuardHeld(apiStep(api(route, "GET", 1), api(route, "GET", 2, pipelineVersion = 2))) {
                // REPOSITORY FIXTURE: the staged row deleted while the step waits at the writer guard.
                jdbc.execute(
                    "DELETE FROM promotion_staged_version WHERE family = 'api_endpoint' " +
                        "AND canonical_identity = '${canonicalEndpointId(route, "GET")}'",
                )
            }
        assertSoftly {
            withClue("the answer is target_changed: $answer") {
                refused shouldBe 409
                answer["error"]["code"].asText() shouldBe TARGET_CHANGED
            }
            withClue("it names the object and the release that was gone: $answer") {
                answer["error"]["details"]["object"]["family"].asText() shouldBe "api_endpoint"
                answer["error"]["details"]["object"]["id"].asText() shouldBe route
                answer["error"]["details"]["version"].asInt() shouldBe 1
            }
            withClue("no row was written") {
                routeCount(route, "GET") shouldBe 0
                stagedCount(route, "GET") shouldBe 0
            }
            acceptedRows() shouldBe auditBefore
        }
    }

    // ---- the three held cases: a discard of the pinned pipeline release beside the step ----------------------------

    @Test
    @Order(62)
    fun `held 1 GET - the discard's own transaction holds the guard - the step waits, then is refused pipeline_version not_found`() {
        assertDiscardHeldFirst("GET")
    }

    @Test
    @Order(63)
    fun `held 1 POST - the discard's own transaction holds the guard - the step waits, then is refused pipeline_version not_found`() {
        assertDiscardHeldFirst("POST")
    }

    @Test
    @Order(64)
    fun `held 2 GET - the step commits first - the discard of each release's pipeline is pinned, and the route refuses it by posture`() {
        assertDiscardAfterCommit("GET")
    }

    @Test
    @Order(65)
    fun `held 2 POST - the step commits first - the discard of each release's pipeline is pinned, and the route refuses it by posture`() {
        assertDiscardAfterCommit("POST")
    }

    @Test
    @Order(66)
    fun `held 3 GET - the step held after its saves - the discard waits on the step or is busy, then is pinned, and both stay`() {
        assertDiscardDuringCommit("GET")
    }

    @Test
    @Order(67)
    fun `held 3 POST - the step held after its saves - the discard waits on the step or is busy, then is pinned, and both stay`() {
        assertDiscardDuringCommit("POST")
    }

    // ---- pair (b) at this receiver: a level-1 group, read by the base's Applied ---------------------------------

    /**
     * Pair (b) of §A at this receiver: #523's group — B release 1 (no call), A release 1 calling B at 1, B release 2
     * calling A at 1 — hand-made as #523's group case makes it, in one `pipelines` arm as a level-1 sender sends it, and
     * sent through the real route. The answer's BYTES are read with the FROZEN copy of the base's `Applied` that pair (c)
     * made in this module ([PromotionSenderIntegrationTest.FrozenBaseApplied]): it binds; `pipelines` 3 and the five other
     * counts 0; TWO `objects` rows in first-entry order, B's first with `serving_version` 2 and its outcomes for 1 and 2,
     * then A's with its one; and the bytes hold neither `callable_keys` nor `bound_nodes`.
     */
    @Test
    @Order(70)
    fun `envelope v1 tied pipeline group B1, A1, B2 at this receiver - two rows in first-entry order, B then A, and no key number`() {
        val a = newId()
        val b = newId()
        val b1 = groupEntry(b, "test/r879g_b", 1)
        val a1 = groupEntry(a, "test/r879g_a", 1, calls = listOf(b1))
        val b2 = groupEntry(b, "test/r879g_b", 2, calls = listOf(a1))
        val stepEntries =
            listOf(b1, a1, b2).map { raw ->
                val obj = raw.deepCopy()
                val rawPins = obj.remove("pins")
                val wirePins =
                    rawPins
                        ?.map { p ->
                            PromotionEnvelopeV1Helper.buildPin(
                                p["family"].asText(),
                                listOf(p["id"].asText()),
                                p["version"].asInt(),
                                p["body_hash"].asText(),
                            )
                        }.orEmpty()
                PromotionEnvelopeV1Helper.buildEntry(
                    identity = listOf(obj["id"].asText()),
                    version = obj["version"].asInt(),
                    bodyHash = obj["body_hash"].asText(),
                    payload = obj,
                    pins = wirePins,
                )
            }
        val step =
            PromotionEnvelopeV1Helper.buildStep(
                workspace = WORKSPACE,
                family = "pipeline",
                entries = stepEntries,
            )
        val (status, bytes) = pushBytes(step)
        withClue("the group lands: $bytes") { status shouldBe 200 }
        val data = mapper.readTree(bytes)["data"]
        assertSoftly {
            data["family"].asText() shouldBe "pipeline"
            data["counts"]["objects"].asInt() shouldBe 2
            data["counts"]["added"].asInt() shouldBe 3
            data["counts"]["staged"].asInt() shouldBe 0
            withClue("two rows in first-entry order, B then A") {
                data["objects"].map { it["identity"][0].asText() } shouldBe listOf(b, a)
            }
            withClue("each row's outcomes") {
                data["objects"].map { row -> outcomes(row) } shouldBe
                    listOf(listOf(1 to ADDED, 2 to ADDED), listOf(1 to ADDED))
            }
            bytes shouldNotContain "callable_keys"
            bytes shouldNotContain "bound_nodes"
        }
    }

    /** [body] pushed; the status and the answer's bytes as they arrived. */
    private fun pushBytes(body: JsonNode): Pair<Int, String> {
        val request =
            HttpRequest
                .newBuilder(URI.create("http://localhost:$port/api/v1/promotion/push"))
                .header("Content-Type", "application/json")
                .header(PROMOTION_HEADER, SERVER_KEY)
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        return response.statusCode() to response.body()
    }

    /**
     * A pipeline entry of #523's group (its `rel`): the literal file's pipeline entry with [id], [name] and [version], one
     * call node and one `pins` row per entry of [calls], and its hash recomputed by the family's own code ([groupHash]).
     */
    private fun groupEntry(
        id: String,
        name: String,
        version: Int,
        calls: List<ObjectNode> = emptyList(),
    ): ObjectNode {
        val entry = (literal(PIPELINE_FILE)["pipelines"][0] as ObjectNode).deepCopy()
        entry
            .put("id", id)
            .put("name", name)
            .put("display_name", name)
            .put("version", version)
        entry.put("description", "879 group $name v$version")
        val nodes = entry["nodes"] as ArrayNode
        val pins = entry["pins"] as ArrayNode
        calls.forEachIndexed { index, call ->
            nodes.addObject().apply {
                put("id", "call_$index")
                put("type", "PIPELINE")
                putObject("pipeline").put("name", call["name"].asText()).put("version", call["version"].asInt())
                putArray("depends_on")
            }
            pins
                .addObject()
                .put("family", "pipeline")
                .put("key", call["name"].asText())
                .put("version", call["version"].asInt())
                .put("id", call["id"].asText())
                .put("body_hash", call["body_hash"].asText())
        }
        entry.put("body_hash", groupHash(entry))
        return entry
    }

    /**
     * The hash of a hand-made pipeline entry by the family's OWN code (#523's `hashOf`): the members the step reader strips
     * removed, the body read by `PipelineDeserializer`, written by `PipelineSerializer`, hashed by
     * `PipelineRepository.computeBodyHash`, reached by reflection (this module may name only `app`).
     */
    private fun groupHash(entry: ObjectNode): String {
        val body = entry.deepCopy().apply { (listOf("id", "pins") + PIPELINE_SERVER_FIELDS).forEach { remove(it) } }
        val deserializer = Class.forName("co.datapipelines.pipeline.PipelineDeserializer").getConstructor().newInstance()
        val pipeline =
            deserializer.javaClass
                .getMethod("readOrThrow", String::class.java)
                .invoke(deserializer, mapper.writeValueAsString(body))
        val serializer = Class.forName("co.datapipelines.pipeline.PipelineSerializer").getConstructor().newInstance()
        val canonical =
            serializer.javaClass
                .getMethod("write", Class.forName("co.datapipelines.pipeline.Pipeline"))
                .invoke(serializer, pipeline) as String
        val repository =
            Class
                .forName("co.datapipelines.pipeline.PipelineRepository")
                .getConstructor(NamedParameterJdbcTemplate::class.java)
                .newInstance(NamedParameterJdbcTemplate(DriverManagerDataSource(database.jdbcUrl, database.username, database.password)))
        return repository.javaClass.getMethod("computeBodyHash", String::class.java).invoke(repository, canonical) as String
    }

    /**
     * Held case (1): HOLDER — the authoring server's `TransactionTemplate` over `metadataTransactionManager` calls
     * `PipelineService.discardVersion` (it joins: the workspace row locked, DISCARDED written, nothing committed) and reads
     * its backend pid on that transaction's own connection. BLOCKED — the step, sent from another thread, OBSERVED as a
     * backend blocked by the holder's pid while its future is not done. Then the holder commits, inside the guard's wait.
     */
    private fun assertDiscardHeldFirst(method: String) {
        author()
        val tag = method.lowercase()
        val name = "test/held_first_$tag"
        val pipelineId = landPipeline(name)
        val route = "/rcvh/v1/first_$tag"
        val body = apiStep(apiOver(route, method, 1, name, pipelineId))
        val before = contentTables()
        val auditBefore = acceptedRows()
        val release = CountDownLatch(1)
        val holderPid = CompletableFuture<Int>()
        val discarded = heldDiscard(pipelineId, release, holderPid)
        val step =
            try {
                val holder = holderPid.get(HOLD_BOUND_SECONDS, TimeUnit.SECONDS)
                val sent = CompletableFuture.supplyAsync { push(body) }
                val blocked = awaitBlockedBy(holder) { sent.isDone }
                withClue("the step waits behind the discard's transaction") { sent.isDone shouldBe false }
                println("held case (1) $method: the discard's backend $holder blocks backend $blocked; the step is not done")
                sent
            } finally {
                release.countDown()
            }
        withClue("the discard committed") { discarded.get(HOLD_BOUND_SECONDS, TimeUnit.SECONDS).code shouldBe null }
        val (status, answer) = step.get(HOLD_BOUND_SECONDS, TimeUnit.SECONDS)
        assertSoftly {
            withClue("the step after the discard committed: $answer") {
                status shouldBe 400
                answer["error"]?.get("code")?.asText() shouldBe PIPELINE_VERSION_NOT_FOUND
            }
            withClue("no route, no version row") { contentTables() shouldBe before }
            withClue("no accepted audit row") { acceptedRows() shouldBe auditBefore }
            pipelineStatus(pipelineId) shouldBe "DISCARDED"
        }
    }

    /**
     * Held case (2): the step commits first, its releases 1 and 2 pinning two DIFFERENT pipelines; then each pinned
     * pipeline release is discarded by the authoring server's lifecycle service — `pipeline.version.pinned`, naming the
     * promoted API version — and stays RELEASED. The receiver's own route answers the same discard with its posture.
     */
    private fun assertDiscardAfterCommit(method: String) {
        author()
        val tag = method.lowercase()
        val first = "test/held_after_${tag}_one"
        val second = "test/held_after_${tag}_two"
        val firstId = landPipeline(first)
        val secondId = landPipeline(second)
        val route = "/rcvh/v1/after_$tag"
        val (status, answer) = push(apiStep(apiOver(route, method, 1, first, firstId), apiOver(route, method, 2, second, secondId)))
        withClue("the step lands: $answer") { status shouldBe 200 }
        outcomes(answer["data"]["objects"].single()) shouldBe listOf(1 to "added", 2 to "added")
        withClue("two releases, two pipelines: each staged row names its own pipeline and number, and no live route was created") {
            routeCount(route, method) shouldBe 0
            jdbc
                .rows(
                    "SELECT version::text AS v, convert_from(portable_bytes, 'UTF8') AS body " +
                        "FROM promotion_staged_version " +
                        "WHERE family = 'api_endpoint' AND canonical_identity = '${canonicalEndpointId(route, method)}' " +
                        "ORDER BY version",
                ).map { row ->
                    val payload = mapper.readTree(row.getValue("body"))
                    listOf(row.getValue("v"), payload["pipeline"].asText(), payload["pipeline_version"].asText())
                } shouldBe
                listOf(listOf("1", first, "1"), listOf("2", second, "1"))
        }
        // The pinner's label: a GET route by its path, any other method before its path.
        val label = if (method == "GET") route else "$method $route"
        assertSoftly {
            for ((pipelineId, apiVersion) in listOf(firstId to 1, secondId to 2)) {
                val refusal = discard(pipelineId)
                withClue("the discard of the pipeline API version $apiVersion pins: ${refusal.code} ${refusal.details}") {
                    refusal.code shouldBe PIPELINE_PINNED
                    val named = refusal.details["referencing_api_versions"] as? List<*>
                    named?.map { (it as Map<*, *>)["path"] to it["version"] } shouldBe listOf(label to apiVersion)
                }
                pipelineStatus(pipelineId) shouldBe "RELEASED"
            }
            val posture =
                given()
                    .port(port)
                    .contentType(ContentType.JSON)
                    .asSession(adminSession())
                    .`when`()
                    .post("/api/v1/pipelines/$firstId/versions/1/discard")
                    .thenReturn()
            withClue("the receiver's own route: ${posture.body.asString()}") {
                posture.jsonPath().getString("error.code") shouldBe AUTHORING_DISABLED
            }
            pipelineStatus(firstId) shouldBe "RELEASED"
        }
    }

    /**
     * Held case (3): HOLDER A — the test's connection holds `SELECT id FROM users WHERE id = <hold user> FOR UPDATE`; the
     * step's accepted audit row is written LAST inside its transaction (`AuditLogger.log` inserts in the caller's
     * transaction), and a trigger of the test's own on `audit_log` makes that insert take `FOR SHARE` on the same row, so
     * the step waits there AFTER its saves, holding the workspace row. The step's backend is the one blocked by A. The
     * discard is then started, and before A releases it is OBSERVED waiting on the step's pid, or answered busy.
     */
    private fun assertDiscardDuringCommit(method: String) {
        author()
        val tag = method.lowercase()
        val name = "test/held_during_$tag"
        val pipelineId = landPipeline(name)
        val route = "/rcvh/v1/during_$tag"
        val body = apiStep(apiOver(route, method, 1, name, pipelineId))
        jdbc.execute(HOLD_USER_ROW)
        jdbc.execute(AUDIT_HOLD_FUNCTION)
        jdbc.execute("CREATE TRIGGER api_audit_hold BEFORE INSERT ON audit_log FOR EACH ROW EXECUTE FUNCTION api_hold_accepted()")
        val holderA = DriverManager.getConnection(database.jdbcUrl, database.username, database.password)
        val (step, discarding, seen) =
            try {
                holderA.autoCommit = false
                holderA.createStatement().use { it.execute("SELECT id FROM users WHERE id = '$HOLD_USER_ID' FOR UPDATE") }
                val pidA = backendPid(holderA)
                val sent = CompletableFuture.supplyAsync { push(body) }
                val stepPid = awaitBlockedBy(pidA) { sent.isDone }
                val started = CompletableFuture.supplyAsync { discard(pipelineId) }
                val observed = awaitDiscardAtGuard(stepPid, started)
                println("held case (3) $method: holder A $pidA blocks the step's backend $stepPid; $observed")
                Triple(sent, started, observed)
            } finally {
                holderA.rollback()
                holderA.close()
                jdbc.execute("DROP TRIGGER IF EXISTS api_audit_hold ON audit_log")
            }
        val (status, answer) = step.get(HOLD_BOUND_SECONDS, TimeUnit.SECONDS)
        val firstAnswer = discarding.get(HOLD_BOUND_SECONDS, TimeUnit.SECONDS)
        val final = if (firstAnswer.code == PIPELINE_BUSY) discard(pipelineId) else firstAnswer
        assertSoftly {
            withClue("the step stages: $answer") { status shouldBe 200 }
            withClue("the API version is stored in promotion_staged_version") {
                routeCount(route, method) shouldBe 0
                stagedVersions(route, method).map { it.first to it.second } shouldBe listOf(1 to "STAGED")
            }
            withClue("the pipeline release stays RELEASED") { pipelineStatus(pipelineId) shouldBe "RELEASED" }
            withClue("the discard (or its retry) answered pinned; observed: $seen; first answer ${firstAnswer.code}") {
                final.code shouldBe PIPELINE_PINNED
            }
        }
    }

    // ---- the step and its entries --------------------------------------------------------------------------------

    /**
     * One API release as a sender of this version writes it: §A's members in order, its `body_hash` the ONE expression's
     * value for the four fields, and its one `pins` row naming the stored pipeline release [pipelineVersion].
     */
    @Suppress("LongParameterList") // the route, its release and the four hashed fields, each a case's own edit
    private fun api(
        path: String,
        method: String,
        version: Int,
        pipelineVersion: Int = 1,
        timeout: Int = TIMEOUT,
        description: String = "API $path v$version",
    ): ObjectNode =
        mapper.createObjectNode().apply {
            put("path", path)
            put("method", method)
            put("version", version)
            put("body_hash", apiHash(PIPELINE, pipelineVersion, timeout, description))
            put("pipeline", PIPELINE)
            put("pipeline_version", pipelineVersion)
            put("timeout_seconds", timeout)
            put("description", description)
            putArray("pins")
                .addObject()
                .put("family", "pipeline")
                .put("key", PIPELINE)
                .put("version", pipelineVersion)
                .put("id", pipelineId())
                .put("body_hash", pipelineHash(pipelineVersion))
        }

    /** The entry's pin moved to [version] with [hash]; the entry's own `pipeline_version` and hash follow it. */
    private fun pinned(
        entry: ObjectNode,
        version: Int,
        hash: String,
    ) {
        pinRow(entry).put("version", version).put("body_hash", hash)
        entry.put("pipeline_version", version)
        val hash = apiHash(entry["pipeline"].asText(), version, entry["timeout_seconds"].asInt(), entry["description"].asText())
        entry.put("body_hash", hash)
    }

    private fun pinRow(entry: JsonNode): ObjectNode = entry["pins"][0] as ObjectNode

    /** An envelope v1 step of the given API entries, in order, with a fresh `operation_id` and signed digests. */
    private fun apiStep(
        vararg entries: ObjectNode,
        operationId: String = newId(),
        stageRequired: Boolean = true,
    ): ObjectNode {
        val wireEntries =
            entries.map { raw ->
                val payload = raw.deepCopy()
                val rawPins = payload.remove("pins")
                val idComponents =
                    listOfNotNull(
                        payload.get("path")?.takeIf { it.isTextual }?.asText(),
                        payload.get("method")?.takeIf { it.isTextual }?.asText(),
                    )
                val version = payload.get("version")?.takeIf { it.isInt }?.asInt() ?: 0
                val bodyHash = payload.get("body_hash")?.asText() ?: NO_SUCH_HASH
                val entryNode = mapper.createObjectNode()
                val idArr = entryNode.putArray("identity")
                idComponents.forEach { idArr.add(it) }
                entryNode.put("version", version)
                entryNode.put("body_hash", bodyHash)
                entryNode.set<JsonNode>("payload", payload)
                if (rawPins != null && rawPins.isArray) {
                    val pinsArr = entryNode.putArray("pins")
                    rawPins.forEach { p ->
                        pinsArr.add(
                            PromotionEnvelopeV1Helper.buildPin(
                                p["family"].asText(),
                                listOf(p["id"].asText()),
                                p["version"].asInt(),
                                p["body_hash"].asText(),
                            ),
                        )
                    }
                }
                entryNode
            }
        return PromotionEnvelopeV1Helper.buildStep(
            workspace = WORKSPACE,
            family = "api_endpoint",
            entries = wireEntries,
            operationId = operationId,
            stageRequired = stageRequired,
        )
    }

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

    /** The stored hash of the routes' pipeline at [version], read from its version row. */
    private fun pipelineHash(version: Int): String =
        jdbc.scalar("SELECT body_hash FROM pipeline_versions WHERE pipeline_id = '${pipelineId()}' AND version = $version")

    private fun newId(): String = UUID.randomUUID().toString()

    private fun literal(file: String): ObjectNode {
        val stream = checkNotNull(javaClass.getResourceAsStream(file)) { "missing test resource $file" }
        return stream.use { mapper.readTree(it) as ObjectNode }
    }

    // ---- the request and its answer -----------------------------------------------------------------------------

    private fun push(
        body: JsonNode,
        at: Int = port,
    ): Pair<Int, JsonNode> {
        val request =
            HttpRequest
                .newBuilder(URI.create("http://localhost:$at/api/v1/promotion/push"))
                .header("Content-Type", "application/json")
                .header(PROMOTION_HEADER, SERVER_KEY)
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        return response.statusCode() to mapper.readTree(response.body())
    }

    private fun outcomes(row: JsonNode): List<Pair<Int, String>> = row["outcomes"].map { it["version"].asInt() to it["result"].asText() }

    private fun visibilities(row: JsonNode): List<Pair<Int, String>> =
        row["outcomes"].map { it["version"].asInt() to it["visibility"].asText() }

    /**
     * Sends [body], asserts the refusal's code, its exact status and that nothing was written, no accepted audit row
     * included.
     */
    private fun assertRefused(
        body: JsonNode,
        code: String,
        status: Int,
        at: Int = port,
    ): JsonNode {
        val before = fingerprint()
        val (answered, answer) = push(body, at)
        withClue("$code: $answer") {
            answered shouldBe status
            answer["error"]?.get("code")?.asText() shouldBe code
        }
        withClue("a refused step writes nothing: $code") { fingerprint() shouldBe before }
        return answer
    }

    /** A §A row: the code, the status and the `reason`, nothing written. */
    private fun assertRow(
        body: JsonNode,
        code: String,
        status: Int,
        reason: String,
    ) {
        val answer = assertRefused(body, code, status)
        withClue("$reason: $answer") { answer["error"]["details"]["reason"].asText() shouldBe reason }
    }

    private fun assertVersionTaken(answer: JsonNode) {
        withClue("version_taken: $answer") {
            answer["error"]["details"]["reason"].asText() shouldBe "version_taken"
            val message = answer["error"]["message"].asText()
            message shouldContain "publish the API at a new path"
            message shouldContain "rebuild the target empty"
            message.lowercase() shouldNotContain "delete"
        }
    }

    // ---- keys, bindings and real calls ----------------------------------------------------------------------------

    private fun adminSession(): String = E2eSession.jwt(JWT_SECRET, ADMIN_ID, ADMIN_EMAIL, workspace = WORKSPACE)

    /** Mints an `endpoint` key named [name]; its id and its plaintext (shown once, at issuance). */
    private fun mintKey(name: String): Pair<String, String> =
        given()
            .port(port)
            .contentType(ContentType.JSON)
            .asSession(adminSession())
            .body("""{"name": "$name", "kind": "endpoint", "bindings": []}""")
            .`when`()
            .post("/api/v1/auth/api-keys")
            .then()
            .statusCode(201)
            .extract()
            .jsonPath()
            .let { it.getString("data.id") to it.getString("data.key") }

    /** The administrator's ordinary GET node binding at [path]. */
    private fun bind(
        keyId: String,
        path: String,
    ) {
        given()
            .port(port)
            .contentType(ContentType.JSON)
            .asSession(adminSession())
            .body("""{"api_key_id": "$keyId", "path_prefix": "$path"}""")
            .`when`()
            .post("/api/v1/endpoints/bindings")
            .then()
            .statusCode(201)
    }

    /** A real call to the published API at [path] with [key]. */
    private fun call(
        key: String,
        method: String,
        path: String,
        idempotency: String? = null,
    ): Response {
        val request = given().port(port).header(API_KEY_HEADER, key)
        idempotency?.let { request.header("Idempotency-Key", it) }
        return request.`when`().request(method, "/api$path").thenReturn()
    }

    // ---- what the server stores -----------------------------------------------------------------------------

    private fun storedVersions(
        path: String,
        method: String,
    ): List<Triple<Int, String, String>> =
        jdbc
            .rows(
                "SELECT v.version::text AS v, v.status AS s, v.body_hash AS h FROM published_endpoint_versions v " +
                    "JOIN published_endpoints e ON e.id = v.endpoint_id WHERE e.path_pattern = '$path' AND e.method = '$method' " +
                    "ORDER BY v.version",
            ).map { Triple(it.getValue("v").toInt(), it.getValue("s"), it.getValue("h")) }

    private fun routeRow(
        path: String,
        method: String,
    ): Map<String, String> =
        jdbc.row(
            "SELECT is_enabled::text AS is_enabled, coalesce(current_version::text, '') AS current_version, " +
                "pipeline_id::text AS pipeline_id, timeout_seconds::text AS timeout_seconds, description " +
                "FROM published_endpoints WHERE path_pattern = '$path' AND method = '$method'",
        )

    private fun routeCount(
        path: String,
        method: String,
    ): Int = jdbc.scalar("SELECT count(*)::text FROM published_endpoints WHERE path_pattern = '$path' AND method = '$method'").toInt()

    private fun canonicalEndpointId(
        path: String,
        method: String,
    ): String = "${path.length}:$path${method.length}:$method"

    private fun stagedVersions(
        path: String,
        method: String,
    ): List<Triple<Int, String, String>> =
        jdbc
            .rows(
                "SELECT version::text AS v, 'STAGED' AS s, body_hash AS h FROM promotion_staged_version " +
                    "WHERE family = 'api_endpoint' AND canonical_identity = '${canonicalEndpointId(path, method)}' " +
                    "ORDER BY version",
            ).map { Triple(it.getValue("v").toInt(), it.getValue("s"), it.getValue("h")) }

    private fun stagedCount(
        path: String,
        method: String,
    ): Int =
        jdbc
            .scalar(
                "SELECT count(*)::text FROM promotion_staged_version " +
                    "WHERE family = 'api_endpoint' AND canonical_identity = '${canonicalEndpointId(path, method)}'",
            ).toInt()

    /** REPOSITORY FIXTURE: seeds a pre-existing ELIGIBLE route (and v[version]) directly in live tables and invalidates the registry. */
    @Suppress("LongParameterList")
    private fun seedEligibleRoute(
        path: String,
        method: String,
        version: Int,
        pipelineVersion: Int = 1,
        timeout: Int = TIMEOUT,
        description: String = "API $path v$version",
        enabled: Boolean = true,
        setPointer: Boolean = true,
    ) {
        val routeId = newId()
        jdbc.execute(
            "INSERT INTO published_endpoints (id, workspace_id, path_pattern, method, pipeline_id, timeout_seconds, description, " +
                "is_enabled, created_by) VALUES ('$routeId', '${workspaceId()}', '$path', '$method', '${pipelineId()}', " +
                "$timeout, '$description', $enabled, '$ADMIN_ID')",
        )
        seedEligibleVersion(path, method, version, pipelineVersion, timeout, description)
        if (setPointer) {
            jdbc.execute("UPDATE published_endpoints SET current_version = $version WHERE id = '$routeId'")
        }
        invalidateRegistry()
    }

    @Suppress("LongParameterList")
    private fun seedEligibleVersion(
        path: String,
        method: String,
        version: Int,
        pipelineVersion: Int = 1,
        timeout: Int = TIMEOUT,
        description: String = "API $path v$version",
    ) {
        val routeId = jdbc.scalar("SELECT id::text FROM published_endpoints WHERE path_pattern = '$path' AND method = '$method'")
        val hash = apiHash(PIPELINE, pipelineVersion, timeout, description)
        jdbc.execute(
            "INSERT INTO published_endpoint_versions (endpoint_id, version, status, pipeline_name, pipeline_version, " +
                "timeout_seconds, description, body_hash, released_at, released_by, created_by) VALUES ('$routeId', $version, " +
                "'RELEASED', '$PIPELINE', $pipelineVersion, $timeout, '$description', '$hash', NOW(), '$ADMIN_ID', '$ADMIN_ID')",
        )
    }

    private fun invalidateRegistry() {
        val registryType = Class.forName("co.datapipelines.application.endpoints.EndpointRegistry")
        val registry = context.getBean(registryType)
        registryType.getMethod("invalidate").invoke(registry)
    }

    private fun bindingRowsOf(keyId: String): String =
        jdbc.scalar(
            "SELECT coalesce(string_agg(path_prefix || ' ' || coalesce(method, ''), '|' ORDER BY path_prefix), '') " +
                "FROM endpoint_key_bindings WHERE api_key_id = '$keyId'",
        )

    /** The route, version and binding tables, each read whole in byte order. */
    private fun contentTables(): Map<String, String> = CONTENT_TABLES.associateWith(::tableDigest)

    /** The content tables and the audit table. */
    private fun fingerprint(): Map<String, String> = (CONTENT_TABLES + "audit_log").associateWith(::tableDigest)

    private fun tableDigest(table: String): String =
        jdbc.scalar("SELECT count(*) || ':' || coalesce(md5(string_agg(t::text, '|' ORDER BY t::text COLLATE \"C\")), '') FROM $table t")

    private fun acceptedRows(): Int = jdbc.scalar("SELECT count(*)::text FROM audit_log WHERE event = 'auth.promotion.accepted'").toInt()

    private fun registerDatasource() {
        given()
            .port(port)
            .contentType(ContentType.JSON)
            .asSession(adminSession())
            .body(
                """
                {"name": "$DATASOURCE", "display_name": "API receiver", "dialect": "H2",
                 "jdbc_url": "jdbc:h2:mem:promo_api_recv_$port;DB_CLOSE_DELAY=-1;MODE=PostgreSQL",
                 "username": "sa", "password": "sa"}
                """.trimIndent(),
            ).`when`()
            .post("/api/v1/datasources")
            .then()
            .extract()
            .let { check(it.statusCode() == 201) { "datasource create failed ${it.statusCode()}: ${it.body().asString()}" } }
    }

    // ---- the held cases' fixtures ------------------------------------------------------------------------------

    /**
     * A pipeline [name] created and released at 1, then revised and released at 2, by the authoring server's own routes
     * (its one node reads the class's datasource through the literal template); its id is the one that server gave it.
     * The cases pin release 1: discarding it leaves the pipeline live at 2, so a release saved over the discarded pin
     * would be stored rather than stopped by the route's own lookup of the pipeline. With [draftAfter] a third revision
     * is saved and left a DRAFT at 3.
     */
    private fun landPipeline(
        name: String,
        draftAfter: Boolean = false,
    ): String {
        val authorPort = checkNotNull(author().environment.getProperty("local.server.port")).toInt()
        val node =
            mapOf(
                "id" to "read",
                "description" to "held case read",
                "type" to "DQL",
                "source" to DATASOURCE,
                "template" to mapOf("id" to TEMPLATE, "version" to 1),
                "output" to mapOf("target" to "caller"),
                "depends_on" to emptyList<String>(),
            )
        val body = { description: String ->
            mapper.writeValueAsString(
                mapOf("schema_version" to 1, "name" to name, "display_name" to name, "description" to description, "nodes" to listOf(node)),
            )
        }
        val created =
            given()
                .port(authorPort)
                .contentType(ContentType.JSON)
                .asSession(adminSession())
                .body(body("held case"))
                .`when`()
                .post("/api/v1/pipelines")
                .thenReturn()
        check(created.statusCode == 201) { "the pipeline $name was not created: ${created.body.asString()}" }
        val id = created.jsonPath().getString("data.id")
        releaseDraft(authorPort, id, created.jsonPath().getString("data.body_hash"))
        val revised =
            given()
                .port(authorPort)
                .contentType(ContentType.JSON)
                .asSession(adminSession())
                .header("If-Match", created.jsonPath().getString("data.body_hash"))
                .body(body("held case, revised"))
                .`when`()
                .put("/api/v1/pipelines/$id")
                .thenReturn()
        check(revised.statusCode == 200) { "the pipeline $name was not revised: ${revised.body.asString()}" }
        releaseDraft(authorPort, id, revised.jsonPath().getString("data.body_hash"))
        if (draftAfter) {
            val draft =
                given()
                    .port(authorPort)
                    .contentType(ContentType.JSON)
                    .asSession(adminSession())
                    .header("If-Match", revised.jsonPath().getString("data.body_hash"))
                    .body(body("held case, a draft"))
                    .`when`()
                    .put("/api/v1/pipelines/$id")
                    .thenReturn()
            check(draft.statusCode == 200) { "the pipeline $name's draft was not saved: ${draft.body.asString()}" }
        }
        return id
    }

    private fun releaseDraft(
        authorPort: Int,
        id: String,
        hash: String,
    ) {
        val released =
            given()
                .port(authorPort)
                .asSession(adminSession())
                .header("If-Match", hash)
                .`when`()
                .post("/api/v1/pipelines/$id/release")
                .thenReturn()
        check(released.statusCode == 200) { "the pipeline $id was not released: ${released.body.asString()}" }
    }

    /**
     * An API release pinning [pipeline] at [pipelineVersion] with the id [pipelineId], its `pins` row's hash the one stored
     * for [pipelineId] at that number, and its own hash recomputed.
     */
    @Suppress("LongParameterList") // the route, its release and the pin's three properties
    private fun apiOver(
        path: String,
        method: String,
        version: Int,
        pipeline: String,
        pipelineId: String,
        pipelineVersion: Int = 1,
    ): ObjectNode =
        api(path, method, version).also {
            val hash =
                jdbc.scalar("SELECT body_hash FROM pipeline_versions WHERE pipeline_id = '$pipelineId' AND version = $pipelineVersion")
            it.put("pipeline", pipeline)
            it.put("pipeline_version", pipelineVersion)
            pinRow(it)
                .put("key", pipeline)
                .put("version", pipelineVersion)
                .put("id", pipelineId)
                .put("body_hash", hash)
            it.put("body_hash", apiHash(pipeline, pipelineVersion, it["timeout_seconds"].asInt(), it["description"].asText()))
        }

    /** The hash this target stores for [pipelineId] at [version], read from its version row. */
    private fun storedPipelineHash(
        pipelineId: String,
        version: Int,
    ): String = jdbc.scalar("SELECT body_hash FROM pipeline_versions WHERE pipeline_id = '$pipelineId' AND version = $version")

    /** The body this target stores for [pipelineId] at [version], as a pipeline entry [groupHash] reads. */
    private fun storedPipelineBody(
        pipelineId: String,
        version: Int,
    ): ObjectNode =
        mapper.readTree(
            jdbc.scalar("SELECT body_json::text FROM pipeline_versions WHERE pipeline_id = '$pipelineId' AND version = $version"),
        ) as ObjectNode

    /** Every version of [pipelineId] with its status, in number order. */
    private fun pipelineStatuses(pipelineId: String): List<Pair<Int, String>> =
        jdbc
            .rows("SELECT version::text AS v, status AS s FROM pipeline_versions WHERE pipeline_id = '$pipelineId' ORDER BY version")
            .map { it.getValue("v").toInt() to it.getValue("s") }

    /** The DRAFT of [pipelineId] purged by the authoring server's own route, guarded by the draft's stored hash. */
    private fun purgeDraft(pipelineId: String) {
        val authorPort = checkNotNull(author().environment.getProperty("local.server.port")).toInt()
        val hash = jdbc.scalar("SELECT body_hash FROM pipeline_versions WHERE pipeline_id = '$pipelineId' AND status = 'DRAFT'")
        val purged =
            given()
                .port(authorPort)
                .asSession(adminSession())
                .header("If-Match", hash)
                .`when`()
                .post("/api/v1/pipelines/$pipelineId/draft/discard")
                .thenReturn()
        check(purged.statusCode == 204) { "the draft of $pipelineId was not purged: ${purged.body.asString()}" }
    }

    /**
     * The native pin validation (`EndpointPinValidator.check`, `RELEASED_ONLY`, the step's method) called directly on this
     * receiver for the release ([pipeline], [pipelineVersion]) at [path]; true when it admits it. Reached by reflection.
     */
    @Suppress("LongParameterList") // the route, its method and the three fields the validation reads
    private fun nativePinAdmits(
        path: String,
        method: String,
        pipeline: String,
        pipelineVersion: Int,
        description: String,
    ): Boolean {
        val pkg = "co.datapipelines.application.endpoints"
        val validatorType = Class.forName("$pkg.EndpointPinValidator")
        val admissionType = Class.forName("$pkg.EndpointPinValidator\$Admission")
        val methodType = Class.forName("$pkg.EndpointMethod")
        val parsedType = Class.forName("$pkg.EndpointPath\$Parsed")
        val bodyType = Class.forName("$pkg.EndpointVersionBody")
        val writes = Class.forName("$pkg.EndpointWrites").getField("Companion").get(null)
        val parsed = writes.javaClass.getMethod("parsePath", String::class.java).invoke(writes, path)
        val body =
            bodyType
                .getConstructor(String::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, String::class.java)
                .newInstance(pipeline, pipelineVersion, TIMEOUT, description)
        val check = validatorType.getMethod("check", UUID::class.java, parsedType, bodyType, admissionType, methodType)
        return try {
            check.invoke(
                context.getBean(validatorType),
                UUID.fromString(workspaceId()),
                parsed,
                body,
                admissionType.getField("RELEASED_ONLY").get(null),
                methodType.getField(method).get(null),
            ) != null
        } catch (e: InvocationTargetException) {
            println("the native pin validation refused: ${e.targetException}")
            false
        }
    }

    /** This receiver's two timeout bounds, read from its bound `datapipelines.endpoints` properties. */
    private fun timeoutBounds(): IntRange {
        val properties = context.getBean(Class.forName("co.datapipelines.web.config.EndpointsProperties"))
        val min = properties.javaClass.getMethod("getTimeoutMinSeconds").invoke(properties) as Int
        val max = properties.javaClass.getMethod("getTimeoutMaxSeconds").invoke(properties) as Int
        return min..max
    }

    /** The pointer of [pipelineId] on this server. */
    private fun pipelinePointer(pipelineId: String): String =
        jdbc.scalar("SELECT coalesce(current_version::text, '') FROM pipelines WHERE id = '$pipelineId'")

    /** The receiver's own switch of [pipelineId]'s pointer to [version] (§7, the rollout lever), as the administrator. */
    private fun switchPointer(
        pipelineId: String,
        version: Int,
    ) {
        val switched =
            given()
                .port(port)
                .contentType(ContentType.JSON)
                .asSession(adminSession())
                .body("""{"version": $version}""")
                .`when`()
                .post("/api/v1/pipelines/$pipelineId/current")
                .thenReturn()
        check(switched.statusCode == 200) { "the pointer of $pipelineId was not switched: ${switched.body.asString()}" }
    }

    /** Workspace V and the one route it holds, as Security 6's case reads them. */
    private class OtherWorkspace(
        val workspaceId: String,
        val name: String,
        val routeId: String,
    )

    /**
     * REPOSITORY FIXTURE: another workspace V on this target holding GET [path] with release 1 RELEASED and its pointer on
     * it. The route's legacy `pipeline_id` names the class's pipeline (the column's foreign key needs one); no case reads it.
     */
    private fun seedOtherWorkspaceRoute(path: String): OtherWorkspace {
        val other = OtherWorkspace(newId(), "rcv_other_ws", newId())
        jdbc.execute("INSERT INTO workspaces (id, name, display_name) VALUES ('${other.workspaceId}', '${other.name}', 'Receiver other')")
        jdbc.execute(
            "INSERT INTO published_endpoints (id, workspace_id, path_pattern, method, pipeline_id, timeout_seconds, description, " +
                "created_by) VALUES ('${other.routeId}', '${other.workspaceId}', '$path', 'GET', '${pipelineId()}', $TIMEOUT, " +
                "'held by V', '$ADMIN_ID')",
        )
        jdbc.execute(
            "INSERT INTO published_endpoint_versions (endpoint_id, version, status, pipeline_name, pipeline_version, " +
                "timeout_seconds, description, body_hash, released_at, released_by, created_by) VALUES ('${other.routeId}', 1, " +
                "'RELEASED', '$PIPELINE', 1, $TIMEOUT, 'held by V', '${apiHash(PIPELINE, 1, TIMEOUT, "held by V")}', NOW(), " +
                "'$ADMIN_ID', '$ADMIN_ID')",
        )
        jdbc.execute("UPDATE published_endpoints SET current_version = 1 WHERE id = '${other.routeId}'")
        return other
    }

    /** V's rows of the route table and of the API version table, each read whole in byte order. */
    private fun otherWorkspaceRows(other: OtherWorkspace): List<String> =
        listOf(
            jdbc.scalar(
                "SELECT count(*) || ':' || coalesce(md5(string_agg(t::text, '|' ORDER BY t::text COLLATE \"C\")), '') " +
                    "FROM published_endpoints t WHERE t.workspace_id = '${other.workspaceId}'",
            ),
            jdbc.scalar(
                "SELECT count(*) || ':' || coalesce(md5(string_agg(t::text, '|' ORDER BY t::text COLLATE \"C\")), '') " +
                    "FROM published_endpoint_versions t JOIN published_endpoints e ON e.id = t.endpoint_id " +
                    "WHERE e.workspace_id = '${other.workspaceId}'",
            ),
        )

    private fun pipelineStatus(pipelineId: String): String =
        jdbc.scalar("SELECT status FROM pipeline_versions WHERE pipeline_id = '$pipelineId' AND version = 1")

    private fun workspaceId(): String = jdbc.scalar("SELECT id::text FROM workspaces WHERE name = '$WORKSPACE'")

    /** What the authoring server's `PipelineService.discardVersion` answered: no code when it discarded. */
    private class DiscardAnswer(
        val code: String?,
        val details: Map<*, *>,
    )

    /** Release 1 of [pipelineId] discarded by the authoring server's own lifecycle service, as the administrator. */
    @Suppress("SwallowedException") // a refusal IS the answer: its code and details are what the cases read
    private fun discard(pipelineId: String): DiscardAnswer {
        val serviceType = Class.forName("co.datapipelines.pipeline.PipelineService")
        val service = author().getBean(serviceType)
        val method =
            serviceType.getMethod(
                "discardVersion",
                UUID::class.java,
                UUID::class.java,
                Int::class.javaPrimitiveType,
                UUID::class.java,
                Boolean::class.javaPrimitiveType,
            )
        return try {
            method.invoke(
                service,
                UUID.fromString(workspaceId()),
                UUID.fromString(pipelineId),
                1,
                UUID.fromString(ADMIN_ID),
                false,
            )
            DiscardAnswer(null, emptyMap<String, Any?>())
        } catch (e: InvocationTargetException) {
            val refusal = e.targetException
            val refusalType = Class.forName("co.datapipelines.typesystem.DatapipelinesException")
            if (!refusalType.isInstance(refusal)) throw refusal
            val code = refusalType.getMethod("getCode").invoke(refusal) as String
            DiscardAnswer(code, refusalType.getMethod("getDetails").invoke(refusal) as Map<*, *>)
        }
    }

    /**
     * Held case (1)'s HOLDER, on its own thread: one transaction of the authoring server's `metadataTransactionManager` in
     * which the discard runs and the connection's backend pid is read; it commits when [release] is counted down.
     */
    private fun heldDiscard(
        pipelineId: String,
        release: CountDownLatch,
        holderPid: CompletableFuture<Int>,
    ): CompletableFuture<DiscardAnswer> =
        CompletableFuture
            .supplyAsync {
                val transactions = author().getBean(METADATA_TRANSACTION_MANAGER, PlatformTransactionManager::class.java)
                val connection = JdbcTemplate(author().getBean(DataSource::class.java))
                checkNotNull(
                    TransactionTemplate(transactions).execute {
                        val answer = discard(pipelineId)
                        holderPid.complete(checkNotNull(connection.queryForObject("SELECT pg_backend_pid()", Int::class.javaObjectType)))
                        check(release.await(HOLD_BOUND_SECONDS, TimeUnit.SECONDS)) { "the held discard was never released" }
                        answer
                    },
                )
            }.whenComplete { _, failure -> failure?.let(holderPid::completeExceptionally) }

    /** The one backend blocked BY [holder] (`pg_blocking_pids`, read on a fresh connection), polled for 30 s at most. */
    private fun awaitBlockedBy(
        holder: Int,
        answered: () -> Boolean,
    ): Int {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(HOLD_BOUND_SECONDS)
        while (true) {
            val blocked = jdbc.rows("SELECT pid::text AS pid FROM pg_stat_activity WHERE $holder = ANY(pg_blocking_pids(pid))")
            if (blocked.isNotEmpty()) return blocked.single().getValue("pid").toInt()
            check(!answered()) { "the step answered without waiting on backend $holder" }
            check(System.nanoTime() < deadline) { "no backend waited on backend $holder inside $HOLD_BOUND_SECONDS s" }
            Thread.sleep(PROBE_INTERVAL_MS)
        }
    }

    /**
     * Held case (3): before holder A releases, a backend blocked BY the step's pid (the discard waiting at the guard) or
     * the discard answered busy; a run that sees neither inside the bound fails — releasing A first would be case (2).
     */
    private fun awaitDiscardAtGuard(
        stepPid: Int,
        discarding: CompletableFuture<DiscardAnswer>,
    ): String {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(HOLD_BOUND_SECONDS)
        while (true) {
            val waiting = jdbc.rows("SELECT pid::text AS pid FROM pg_stat_activity WHERE $stepPid = ANY(pg_blocking_pids(pid))")
            if (waiting.isNotEmpty()) {
                return "the discard waited: backend ${waiting.joinToString(",") { it.getValue("pid") }} blocked by the step's $stepPid"
            }
            if (discarding.isDone) {
                val answer = discarding.join()
                check(answer.code == PIPELINE_BUSY) { "the discard answered while the step was held: ${answer.code} ${answer.details}" }
                return "the discard answered ${answer.code} while the step was held"
            }
            check(System.nanoTime() < deadline) { "neither a backend waiting on the step's $stepPid nor a busy discard was seen" }
            Thread.sleep(PROBE_INTERVAL_MS)
        }
    }

    /**
     * Sends [body] on its own thread while the test's OWN connection holds the workspace's writer-guard row (the guard's
     * statement); when the step is seen waiting on the holder, [between] runs, and the hold is released in a `finally`.
     */
    private fun withGuardHeld(
        body: ObjectNode,
        between: () -> Unit,
    ): Pair<Int, JsonNode> {
        val holder = DriverManager.getConnection(database.jdbcUrl, database.username, database.password)
        val sent =
            try {
                holder.autoCommit = false
                holder.prepareStatement("SELECT id FROM workspaces WHERE id = ?::uuid FOR NO KEY UPDATE").use { ps ->
                    ps.setString(1, workspaceId())
                    ps.execute()
                }
                val pid = backendPid(holder)
                CompletableFuture.supplyAsync { push(body) }.also { future ->
                    awaitBlockedBy(pid) { future.isDone }
                    between()
                }
            } finally {
                holder.rollback()
                holder.close()
            }
        return sent.get(HOLD_BOUND_SECONDS, TimeUnit.SECONDS)
    }

    private fun backendPid(connection: Connection): Int =
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT pg_backend_pid()").use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }

    companion object {
        private const val PROMOTION_HEADER = "DP-Promotion-Key"
        private const val API_KEY_HEADER = "DP-API-Key"
        private const val TEMPLATE_FILE = "/promotion-step/template-step.json"
        private const val PIPELINE_FILE = "/promotion-step/pipeline-step.json"

        /** The literal files' workspace (migration V4), the datasource their node reads, and their pipeline. */
        private const val WORKSPACE = "default"
        private const val DATASOURCE = "promo_e2e_ds"
        private const val PIPELINE = "test/capture523_pipe"
        private const val TEMPLATE = "test/capture523_tpl.sql"
        private const val TIMEOUT = 30

        private const val SENDER_OUTDATED = "pipeline.promotion.sender_outdated"
        private const val ADDED = "added"

        /** The members #523's step reader strips from a pipeline entry before the body is read (its `PIPELINE_SERVER_FIELDS`). */
        private val PIPELINE_SERVER_FIELDS =
            listOf(
                "version",
                "owner",
                "created_at",
                "updated_at",
                "status",
                "body_hash",
                "released_at",
                "current_version",
                "draft",
                "caller_output",
            )
        private const val STEP_MALFORMED = "pipeline.promotion.step_malformed"
        private const val INVALID_PARAM_TYPE = "pipeline.execution.invalid_parameter_type"
        private const val CONFLICT = "endpoint.version.conflict"
        private const val HASH_MISMATCH = "endpoint.promotion.hash_mismatch"
        private const val TIMEOUT_OUT_OF_BOUNDS = "endpoint.promotion.timeout_out_of_bounds"
        private const val PIPELINE_VERSION_NOT_FOUND = "endpoint.pipeline_version.not_found"
        private const val PIPELINE_CONFLICT = "pipeline.import.version_conflict"
        private const val PIN_IDENTITY_MISMATCH = "pipeline.promotion.pin_identity_mismatch"
        private const val PATH_CONFLICT = "endpoint.path_conflict"
        private const val PATH_VARIABLE_UNKNOWN = "endpoint.path_variable_unknown"

        /** Security 6: the route workspace V holds, and a variable path that overlaps it without being equal. */
        private const val OTHER_PATH = "/rcvv/v1/held"
        private const val OTHER_OVERLAP = "/rcvv/v1/{any}"
        private const val CONTROL_PATH = "/rcvy/v1/free"
        private const val ACCEPTED = "auth.promotion.accepted"

        /** Order 31: the lower release P the step pins and the newest release N, as [landPipeline] releases them. */
        private const val PINNED = 1
        private const val NEWEST = 2

        /** A hash no release carries. */
        private val NO_SUCH_HASH = "0".repeat(64)

        /** The audit store that refuses: the accepted row only, so every other audit write still lands. */
        private val AUDIT_REFUSAL_FUNCTION =
            "CREATE OR REPLACE FUNCTION api_refuse_accepted() RETURNS trigger LANGUAGE plpgsql AS " +
                "\$\$ BEGIN IF NEW.event = '$ACCEPTED' THEN RAISE EXCEPTION 'the audit store refuses'; END IF; " +
                "RETURN NEW; END \$\$"

        /** The API family's content tables: the route, its versions, the key bindings, and the staging table. */
        private val CONTENT_TABLES =
            listOf("published_endpoints", "published_endpoint_versions", "endpoint_key_bindings", "promotion_staged_version")

        private val database = SharedE2e.scratchDatabase("promotion_api_step_receive")
        private val jdbc = LakeReferenceIndexE2eTest.ScratchJdbc(database.jdbcUrl, database.username, database.password)

        private val JWT_SECRET: String = E2eSession.newSecret()
        private val ENCRYPTION_KEY: String = E2eSession.newSecret()
        private val ADMIN_ID: String = UUID.randomUUID().toString()
        private const val ADMIN_EMAIL = "api-receiver@datapipelines.test"
        private val SERVER_KEY: String = "dpk-api-recv-server-${UUID.randomUUID()}"
        private val seeded = AtomicBoolean(false)

        private const val TARGET_CHANGED = "pipeline.promotion.target_changed"
        private const val PIPELINE_PINNED = "pipeline.version.pinned"
        private const val PIPELINE_BUSY = "pipeline.release.busy"
        private const val AUTHORING_DISABLED = "pipeline.authoring.disabled"
        private const val METADATA_TRANSACTION_MANAGER = "metadataTransactionManager"

        /** The bounds case: a release stored under the default ceiling, and the second receiver's ceiling. */
        private const val WIDE_TIMEOUT = 60
        private const val NARROW_MAX = 30

        /** Every hold and every wait is bounded; the probe reads `pg_stat_activity` at this interval. */
        private const val HOLD_BOUND_SECONDS = 30L
        private const val PROBE_INTERVAL_MS = 50L

        /** Held case (3): the row holder A locks and the accepted audit insert waits for (a trigger of the test's own). */
        private val HOLD_USER_ID: String = UUID.randomUUID().toString()
        private val HOLD_USER_ROW =
            SharedE2e.withHumanDirectory(
                "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) VALUES " +
                    "('$HOLD_USER_ID', 'api-hold@datapipelines.test', 'API hold', 'test', 'api-hold', TRUE, FALSE) ON CONFLICT DO NOTHING",
            )
        private val AUDIT_HOLD_FUNCTION =
            "CREATE OR REPLACE FUNCTION api_hold_accepted() RETURNS trigger LANGUAGE plpgsql AS " +
                "\$\$ BEGIN IF NEW.event = '$ACCEPTED' THEN PERFORM 1 FROM users WHERE id = '$HOLD_USER_ID' FOR SHARE; END IF; " +
                "RETURN NEW; END \$\$"

        /** The authoring server (held cases) and the receiver whose ceiling is 30 (bounds), each booted on first use. */
        private var authorServer: ConfigurableApplicationContext? = null
        private var narrowServer: ConfigurableApplicationContext? = null

        @Synchronized
        private fun author(): ConfigurableApplicationContext =
            authorServer ?: boot("--datapipelines.env=author-api", "--datapipelines.deployment.authoring-enabled=true")
                .also { authorServer = it }

        @Synchronized
        private fun narrowPort(): Int {
            val server =
                narrowServer ?: boot(
                    "--datapipelines.env=receiver-api-narrow",
                    "--datapipelines.deployment.authoring-enabled=false",
                    "--datapipelines.deployment.promotion.server-key=$SERVER_KEY",
                    "--datapipelines.endpoints.timeout-max-seconds=$NARROW_MAX",
                ).also { narrowServer = it }
            return checkNotNull(server.environment.getProperty("local.server.port")).toInt()
        }

        /** A second server over the SAME database: command-line args, so `application.yml`'s placeholders lose to them. */
        private fun boot(vararg own: String): ConfigurableApplicationContext =
            SpringApplicationBuilder(DatapipelinesApplication::class.java).run(
                "--server.port=0",
                "--management.server.port=0",
                "--spring.datasource.url=${database.jdbcUrl}",
                "--spring.datasource.username=${database.username}",
                "--spring.datasource.password=${database.password}",
                "--datapipelines.redis.password=",
                "--datapipelines.redis.host=${SharedE2e.redisHost}",
                "--datapipelines.redis.port=${SharedE2e.redisPort}",
                "--datapipelines.jwt.secret=$JWT_SECRET",
                "--datapipelines.db.encryption-key=$ENCRYPTION_KEY",
                "--datapipelines.auth.local.enabled=true",
                "--datapipelines.auth.base-url=http://localhost:8080",
                "--datapipelines.posture=development",
                "--datapipelines.endpoints.mutations-enabled=true",
                *own,
            )

        @AfterAll
        @JvmStatic
        fun closeServers() {
            authorServer?.close()
            narrowServer?.close()
        }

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
            registry.add("datapipelines.env") { "receiver-api" }
            registry.add("datapipelines.deployment.authoring-enabled") { "false" }
            registry.add("datapipelines.deployment.promotion.server-key") { SERVER_KEY }
            registry.add("datapipelines.endpoints.mutations-enabled") { "true" }
        }
    }
}

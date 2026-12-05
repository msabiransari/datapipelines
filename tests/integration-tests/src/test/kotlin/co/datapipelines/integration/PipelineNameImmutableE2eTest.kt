package co.datapipelines.integration

import co.datapipelines.integration.E2eSession.asSession
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.response.Response
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ApplicationContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID

/**
 * #1158 — a pipeline's name cannot be changed, over the real application: the draft write's refusal through the REST
 * `PUT` (case 5a), and the release's refusal of a draft that already carries another name, without a plan (4b), with a
 * plan (4c) and for a DRAFT child pipeline the plan releases as a dependency (4d).
 *
 * After #1158 no route makes a draft that names another name, so 4b to 4d seed one through the deployment's own
 * repository ([PipelineRenameSeed]): the pipeline's canonical draft body with only `name` changed — a draft written
 * before #1158 looks exactly so. Each release case reads the committed state from SQL before and after (each version's
 * status and body hash, each pointer, each registry name, the workspace's audit rows) and requires it unchanged, then
 * REPAIRS the draft through the route (the stored name saved) and releases it, the registry name still the stored one.
 *
 * 4b carries a release check that FAILS: the name is judged before the checks, so the answer is the name refusal and no
 * check run is stored — on a base that ran the checks first the answer would be `pipeline.check.failed`.
 */
@SpringBootTest(
    classes = [co.datapipelines.DatapipelinesApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class PipelineNameImmutableE2eTest {
    @LocalServerPort
    private var port: Int = 0

    @Autowired
    private lateinit var context: ApplicationContext

    private val mapper = ObjectMapper()

    // ---- the committed state, read straight from SQL -----------------------------------------------------------

    private fun connect(): Connection = DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password)

    private fun rows(
        sql: String,
        vararg args: String,
    ): List<String> =
        connect().use { connection ->
            connection.prepareStatement(sql).use { ps ->
                args.forEachIndexed { index, arg -> ps.setString(index + 1, arg) }
                ps.executeQuery().use { rs ->
                    val columns = rs.metaData.columnCount
                    buildList { while (rs.next()) add((1..columns).joinToString(" | ") { rs.getString(it) ?: "null" }) }
                }
            }
        }

    /** Every version's status and hash, every pointer and registry name, and the workspace's audit rows. */
    private fun committed(): Map<String, List<String>> =
        mapOf(
            "pipelines" to
                rows(
                    "SELECT p.id, p.name, p.current_version, v.version, v.status, v.body_hash FROM pipelines p" +
                        " JOIN pipeline_versions v ON v.pipeline_id = p.id WHERE p.workspace_id = ?::uuid ORDER BY p.id, v.version",
                    WORKSPACE_ID,
                ),
            "audit" to
                rows(
                    "SELECT id, event FROM audit_log WHERE details_json ->> 'workspace_id' = ? ORDER BY id",
                    WORKSPACE_ID,
                ),
        )

    private fun checkRuns(pipelineId: String): Int =
        rows("SELECT count(*) FROM pipeline_check_runs WHERE pipeline_id = ?::uuid", pipelineId).single().toInt()

    private fun versionStatuses(pipelineId: String): List<String> =
        rows("SELECT version || ':' || status FROM pipeline_versions WHERE pipeline_id = ?::uuid ORDER BY version", pipelineId)

    private fun registryName(pipelineId: String): String = rows("SELECT name FROM pipelines WHERE id = ?::uuid", pipelineId).single()

    // ---- the routes ---------------------------------------------------------------------------------------------

    private fun body(
        name: String,
        checks: List<Map<String, Any?>> = emptyList(),
        nodes: List<Map<String, Any?>> = listOf(CALCULATOR),
        description: String = "Lane 1158",
    ): String =
        mapper.writeValueAsString(
            buildMap {
                put("name", name)
                put("display_name", "Name immutable (1158)")
                put("description", description)
                put("nodes", nodes)
                if (checks.isNotEmpty()) put("checks", checks)
            },
        )

    /** A pipeline created through the route — a sole DRAFT at 1; its id and its draft's hash. */
    private fun create(body: String): Pair<String, String> {
        val created =
            given()
                .port(port)
                .asSession(SESSION)
                .contentType(ContentType.JSON)
                .body(body)
                .post("/api/v1/pipelines")
                .then()
                .extract()
                .response()
        withClue("create: ${created.asString()}") { created.statusCode shouldBe HTTP_CREATED }
        return created.jsonPath().getString("data.id") to created.jsonPath().getString("data.body_hash")
    }

    private fun put(
        id: String,
        hash: String,
        body: String,
    ): Response =
        given()
            .port(port)
            .asSession(SESSION)
            .contentType(ContentType.JSON)
            .header("If-Match", hash)
            .body(body)
            .put("/api/v1/pipelines/$id")
            .then()
            .extract()
            .response()

    private fun release(
        id: String,
        hash: String,
        plan: Map<String, Any?>? = null,
    ): Response {
        val request = given().port(port).asSession(SESSION).header("If-Match", hash)
        if (plan != null) request.contentType(ContentType.JSON).body(mapper.writeValueAsString(plan))
        return request
            .post("/api/v1/pipelines/$id/release")
            .then()
            .extract()
            .response()
    }

    private fun get(id: String): JsonNode =
        mapper.readTree(
            given()
                .port(port)
                .asSession(SESSION)
                .get("/api/v1/pipelines/$id")
                .then()
                .statusCode(HTTP_OK)
                .extract()
                .asString(),
        )["data"]

    // ---- the plan's tree hash, recomputed independently of the product (record §2.1, format v1) ------------------

    private data class Snap(
        val key: String,
        val entityUuid: String,
        val bodyHash: String,
    ) {
        val id: String get() = "[\"pipeline\",\"$key\",1]"
    }

    /** Every node a sole DRAFT at 1 with no pointer; every string plain ASCII, so the natural order is the byte order. */
    private fun treeHash(
        nodes: List<Snap>,
        edges: List<Pair<Snap, Snap>>,
    ): String {
        val nodeJson =
            nodes.map { n ->
                "{\"id\":${n.id},\"entity_uuid\":\"${n.entityUuid}\",\"status\":\"DRAFT\",\"body_hash\":\"${n.bodyHash}\",\"current\":null}"
            }
        val edgeJson = edges.map { (from, to) -> "{\"from\":${from.id},\"to\":${to.id},\"path\":\"nodes[0].pipeline\"}" }
        val canonical =
            "{\"format\":\"v1\",\"workspace\":\"$WORKSPACE_ID\",\"root\":${nodes.first().id}," +
                "\"nodes\":${nodeJson.sorted().joinToString(",", "[", "]")},\"edges\":${edgeJson.sorted().joinToString(",", "[", "]")}}"
        val digest =
            java.security.MessageDigest
                .getInstance("SHA-256")
                .digest(canonical.toByteArray(Charsets.UTF_8))
        return "v1:" + digest.joinToString("") { "%02x".format(it) }
    }

    // ---- the refusal's wire ------------------------------------------------------------------------------------

    /** Every line of the refusal's wire (#1158 A): one failure at `name`, `details` `value` and `reason` only. */
    private fun assertRenameRefused(
        response: Response,
        asked: String,
        message: String,
    ) {
        withClue("the refusal: ${response.asString()}") { response.statusCode shouldBe HTTP_BAD_REQUEST }
        val error = mapper.readTree(response.asString())["error"]
        val errorDetails = error.path("details")
        val failures = errorDetails.path("failures")
        val failure = failures.path(0)
        val failureDetails = failure.path("details")
        assertSoftly {
            error["code"].asText() shouldBe NAME_INVALID
            error["message"].asText() shouldBe "Pipeline validation failed with 1 error(s): $NAME_INVALID"
            failures.size() shouldBe 1
            failure.path("code").asText() shouldBe NAME_INVALID
            failure.path("path").asText() shouldBe "name"
            failure.path("message").asText() shouldBe message
            failureDetails.path("value").asText() shouldBe asked
            failureDetails.path("reason").asText() shouldBe "immutable"
            failureDetails.fieldNames().asSequence().toSet() shouldBe setOf("value", "reason")
            withClue("error.details.reason, .value and .name are ABSENT") {
                errorDetails.fieldNames().asSequence().toSet() shouldBe setOf("failures")
            }
        }
    }

    private fun draftWriteMessage(
        stored: String,
        asked: String,
    ) = "A pipeline is never renamed: this one is '$stored', the document names '$asked'."

    private fun releaseMessage(
        stored: String,
        asked: String,
    ) = "A pipeline is never renamed: this one is '$stored', its draft names '$asked'. " +
        "Save the draft under the name '$stored', then release."

    private fun seedName(
        id: String,
        name: String,
    ): String = PipelineRenameSeed.renameDraft(context, UUID.fromString(WORKSPACE_ID), UUID.fromString(id), name, UUID.fromString(ADMIN_ID))

    // ---- the cases ----------------------------------------------------------------------------------------------

    @Test
    @Order(1)
    fun `the fixture - an H2 datasource the release check reads`() {
        DriverManager.getConnection(H2_JDBC_URL, H2_USER, H2_PASSWORD).use { it.createStatement().execute("SELECT 1") }
        given()
            .port(port)
            .asSession(SESSION)
            .contentType(ContentType.JSON)
            .body(
                """
                {"name": "$DATASOURCE", "display_name": "Name immutable (1158)", "dialect": "H2",
                 "jdbc_url": "$H2_JDBC_URL", "username": "$H2_USER", "password": "$H2_PASSWORD"}
                """.trimIndent(),
            ).post("/api/v1/datasources")
            .then()
            .statusCode(HTTP_CREATED)
    }

    @Test
    @Order(2)
    fun `5a - a PUT whose body names another name is refused, and the pipeline and its draft are unchanged`() {
        val stored = "test/immutable_1158_put"
        val asked = "test/immutable_1158_put_other"
        val (id, hash) = create(body(stored))
        val before = get(id)

        assertRenameRefused(put(id, hash, body(asked, description = "A rename attempt")), asked, draftWriteMessage(stored, asked))

        val after = get(id)
        assertSoftly {
            after["name"].asText() shouldBe stored
            after["draft"]["body_hash"].asText() shouldBe hash
            withClue("the whole document, draft pointer included") { after shouldBe before }
        }
    }

    @Test
    @Order(3)
    fun `4b - a release without a plan refuses a seeded draft before its failing check, then the repaired draft releases`() {
        val stored = "test/immutable_1158_noplan"
        val asked = "test/immutable_1158_noplan_other"
        val (id, created) = create(body(stored, checks = listOf(check(expected = 2))))
        // REPOSITORY FIXTURE — no route writes a draft that names another name since #1158 (PipelineRenameSeed).
        val seeded = seedName(id, asked)
        (seeded != created) shouldBe true
        val before = committed()

        assertRenameRefused(release(id, seeded), asked, releaseMessage(stored, asked))

        assertSoftly {
            withClue("the name is judged before the checks: no check run is stored") { checkRuns(id) shouldBe 0 }
            committed() shouldBe before
        }

        // The repair: the stored name saved through the route, with a check that passes; the same release, asked again.
        val repaired = put(id, seeded, body(stored, checks = listOf(check(expected = 1))))
        withClue("repair: ${repaired.asString()}") { repaired.statusCode shouldBe HTTP_OK }
        val released = release(id, repaired.jsonPath().getString("data.body_hash"))
        withClue("release: ${released.asString()}") { released.statusCode shouldBe HTTP_OK }
        registryName(id) shouldBe stored
    }

    @Test
    @Order(4)
    fun `4c - a release with a plan refuses a seeded draft and changes nothing, then the repaired draft releases`() {
        val stored = "test/immutable_1158_plan"
        val asked = "test/immutable_1158_plan_other"
        val (id, created) = create(body(stored))
        // REPOSITORY FIXTURE — no route writes a draft that names another name since #1158 (PipelineRenameSeed).
        val seeded = seedName(id, asked)
        (seeded != created) shouldBe true
        val before = committed()

        val plan =
            mapOf(
                "tree_hash" to treeHash(listOf(Snap(stored, id, seeded)), emptyList()),
                "include_dependencies" to emptyList<String>(),
            )
        assertRenameRefused(release(id, seeded, plan), asked, releaseMessage(stored, asked))
        committed() shouldBe before

        val repaired = put(id, seeded, body(stored, description = "Repaired"))
        withClue("repair: ${repaired.asString()}") { repaired.statusCode shouldBe HTTP_OK }
        val hash = repaired.jsonPath().getString("data.body_hash")
        val newPlan =
            mapOf(
                "tree_hash" to treeHash(listOf(Snap(stored, id, hash)), emptyList()),
                "include_dependencies" to emptyList<String>(),
            )
        val released = release(id, hash, newPlan)
        withClue("release: ${released.asString()}") { released.statusCode shouldBe HTTP_OK }
        registryName(id) shouldBe stored
    }

    @Test
    @Order(5)
    fun `4d - a plan whose DRAFT child carries another name refuses with the child's names, then both release once repaired`() {
        val childName = "test/immutable_1158_child"
        val childAsked = "test/immutable_1158_child_other"
        val parentName = "test/immutable_1158_parent"
        val (childId, _) = create(body(childName))
        val childNode =
            mapOf(
                "id" to "child",
                "type" to "PIPELINE",
                "pipeline" to mapOf("name" to childName, "version" to 1),
                "depends_on" to emptyList<String>(),
            )
        val (parentId, parentHash) = create(body(parentName, nodes = listOf(childNode)))
        // REPOSITORY FIXTURE — no route writes a draft that names another name since #1158 (PipelineRenameSeed).
        val childSeeded = seedName(childId, childAsked)
        val before = committed()

        fun plan(childHash: String): Map<String, Any?> {
            val root = Snap(parentName, parentId, parentHash)
            val child = Snap(childName, childId, childHash)
            return mapOf("tree_hash" to treeHash(listOf(root, child), listOf(root to child)), "include_dependencies" to listOf("n1"))
        }
        assertRenameRefused(release(parentId, parentHash, plan(childSeeded)), childAsked, releaseMessage(childName, childAsked))
        assertSoftly {
            committed() shouldBe before
            versionStatuses(parentId) shouldBe listOf("1:DRAFT")
            versionStatuses(childId) shouldBe listOf("1:DRAFT")
        }

        val repaired = put(childId, childSeeded, body(childName, description = "Repaired child"))
        withClue("repair: ${repaired.asString()}") { repaired.statusCode shouldBe HTTP_OK }
        val released = release(parentId, parentHash, plan(repaired.jsonPath().getString("data.body_hash")))
        withClue("release: ${released.asString()}") { released.statusCode shouldBe HTTP_OK }
        assertSoftly {
            registryName(parentId) shouldBe parentName
            registryName(childId) shouldBe childName
            versionStatuses(parentId) shouldBe listOf("1:RELEASED")
            versionStatuses(childId) shouldBe listOf("1:RELEASED")
        }
    }

    private fun check(expected: Int): Map<String, Any?> =
        mapOf(
            "id" to "one_row_one",
            "name" to "The probe answers one",
            "datasource" to DATASOURCE,
            "sql" to "SELECT 1 AS n",
            "expected" to mapOf("kind" to "value", "value" to expected),
        )

    companion object {
        private const val NAME_INVALID = "pipeline.validation.name_invalid"
        private const val DATASOURCE = "h2-immutable-1158"
        private const val H2_JDBC_URL = "jdbc:h2:mem:immutable1158;DB_CLOSE_DELAY=-1"
        private const val H2_USER = "sa"
        private const val H2_PASSWORD = "sa"
        private const val WORKSPACE = "immutable-1158"
        private const val HTTP_OK = 200
        private const val HTTP_CREATED = 201
        private const val HTTP_BAD_REQUEST = 400

        /** A node that needs no datasource and no template: the pipeline is about its name only. */
        private val CALCULATOR: Map<String, Any?> =
            mapOf(
                "id" to "fq",
                "type" to "CALCULATOR",
                "kind" to "fiscal_quarter",
                "context_key" to "run_fiscal_quarter",
                "inputs" to mapOf("date" to "2026-08-14", "fiscal_start" to "09-15"),
            )

        private val WORKSPACE_ID: String = UUID.randomUUID().toString()
        private val ADMIN_ID: String = UUID.randomUUID().toString()
        private val JWT_SECRET = E2eSession.newSecret()
        private val ENCRYPTION_KEY = E2eSession.newSecret()
        private val SESSION get() = E2eSession.jwt(JWT_SECRET, ADMIN_ID, "e2e-1158@datapipelines.test", WORKSPACE)

        private val postgres get() = SharedE2e.postgres
        private val redis get() = SharedE2e.redis
        private val oidc = OidcDiscoveryStub()

        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) {
            registry.add("management.server.port") { "0" }
            registry.add("spring.datasource.url") { postgres.jdbcUrl }
            registry.add("spring.datasource.username") { postgres.username }
            registry.add("spring.datasource.password") { postgres.password }
            registry.add("datapipelines.redis.password") { "" }
            registry.add("datapipelines.redis.host") { redis.host }
            registry.add("datapipelines.redis.port") { SharedE2e.redisPort }
            registry.add("datapipelines.jwt.secret") { JWT_SECRET }
            registry.add("datapipelines.db.encryption-key") { ENCRYPTION_KEY }
            registry.add("datapipelines.auth.oidc.providers[0].name") { "google" }
            registry.add("datapipelines.auth.oidc.providers[0].client-id") { "test-google-client-id" }
            registry.add("datapipelines.auth.oidc.providers[0].client-secret") { "test-google-client-secret" }
            registry.add("datapipelines.auth.oidc.providers[0].issuer-uri") { oidc.issuer }
            registry.add("datapipelines.auth.oidc.providers[0].display-name") { "Test google" }
            registry.add("datapipelines.auth.base-url") { "http://localhost:8080" }
            // API mode: this suite only authors and releases — no dispatching context may take other suites' runs.
            registry.add("datapipelines.scheduler.enabled") { "false" }
        }

        @JvmStatic
        @BeforeAll
        fun seed() {
            DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute(
                        "INSERT INTO workspaces (id, name, display_name) VALUES ('$WORKSPACE_ID', '$WORKSPACE', 'Name immutable 1158')",
                    )
                    // A super admin (instance datasources) who is also this workspace's admin (an author there).
                    statement.execute(
                        "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) VALUES" +
                            " ('$ADMIN_ID', 'e2e-1158@datapipelines.test', 'E2E 1158', 'test', 'e2e-1158-sub', TRUE, TRUE)",
                    )
                    statement.execute(
                        "INSERT INTO workspace_members (workspace_id, user_id, role)" +
                            " VALUES ('$WORKSPACE_ID', '$ADMIN_ID', 'workspace_admin')",
                    )
                }
            }
        }
    }
}

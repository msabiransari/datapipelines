package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.integration.E2eSession.asSession
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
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
import java.net.URI
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * #1135 r4 F7 — the inline `parameter.evaluate.selectors_saturated` row, observed. The instance admits ONE running selector
 * statement and lets none wait (`max-concurrent-selector-queries=1`, `max-waiting-selector-queries=0`): a dashboard key's
 * parameters request whose picker the fixture's wire observer holds at the datasource fills the only slot, and a second,
 * allowed parameters request on the same board answers 200 with the picker's field carrying the code and its fixed
 * sentence. Releasing the hold ends the first request normally, and a third request is served again — the bulkhead freed
 * its slot.
 *
 * The served reference's inline table (`dashboards-errors.md`) names this class as the row's witness;
 * `DashboardErrorReferenceE2eTest` counts the row as observed only while this test asserts the code and the sentence.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
    classes = [DatapipelinesApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "datapipelines.rate-limit.requests-per-second=100000",
        "datapipelines.rate-limit.requests-per-minute=1000000",
        "datapipelines.parameters.max-concurrent-selector-queries=1",
        "datapipelines.parameters.max-waiting-selector-queries=0",
    ],
)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class SelectorSaturationE2eTest {
    @LocalServerPort
    private var port: Int = 0

    private val mapper = ObjectMapper()

    @AfterAll
    fun closeObserver() = observer.close()

    @Test
    @Order(1)
    fun `fixture - an observed source, a key, one picker's set and its board`() {
        sql("INSERT INTO workspaces (id, name, display_name) VALUES ('$WORKSPACE_ID', '$WORKSPACE', '$WORKSPACE')")
        sql(
            "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) VALUES " +
                "('$SETUP_ID', 'setup@dsat.test', 'setup', 'test', 'dsat-setup', TRUE, TRUE)",
        )
        sql("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES ('$WORKSPACE_ID', '$SETUP_ID', 'workspace_admin')")
        sql(
            "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin, kind) VALUES " +
                "('${KEY.ownerId}', '${KEY.id.lowercase()}@keys.invalid', '${KEY.name}', 'key', '${KEY.id}', TRUE, FALSE, 'service')",
        )
        sql(
            "INSERT INTO api_keys (id, user_id, created_by, name, key_hash, workspace_id, kind, role) VALUES " +
                "('${KEY.id}', '${KEY.ownerId}', '$SETUP_ID', '${KEY.name}', '${KEY.hash}', '$WORKSPACE_ID', " +
                "'dashboard', 'dashboard_viewer')",
        )
        val created =
            admin()
                .contentType(ContentType.JSON)
                .body(
                    """{"name":"$DATASOURCE","display_name":"Observed source","dialect":"POSTGRES",""" +
                        """"jdbc_url":"${observer.urlFor(source.jdbcUrl)}",""" +
                        """"username":"${source.username}","password":"${source.password}"}""",
                ).post("/api/v1/datasources")
        withClue(created.asString().take(EXCERPT)) { created.statusCode shouldBe 201 }
        createReleasedTemplate(HELD_TEMPLATE, "SELECT '$HOLD_MARK' AS value, 'Held' AS display_value, FALSE AS is_default ORDER BY 1")
        createReleasedTemplate(CARD_TEMPLATE, "SELECT 'card' AS who")
        createPipelineAndViz()
        createReleasedSet()
        seedBoard()
        val bound =
            admin()
                .contentType(ContentType.JSON)
                .body("""{"api_key_id": "${KEY.id}", "name_prefix": "$BOUND_FOLDER"}""")
                .post("/api/v1/dashboards/bindings")
        withClue(bound.asString().take(EXCERPT)) { bound.statusCode shouldBe 201 }
        withClue("control: the board is served before any hold") { heldField(parameters())["state"]["errors"].size() shouldBe 0 }
    }

    @Test
    @Order(2)
    fun `a second request while the only selector slot is held answers selectors_saturated with its fixed sentence`() {
        val hold = observer.hold { HOLD_MARK in it }
        val pool = Executors.newSingleThreadExecutor()
        try {
            val first = pool.submit<Response> { parameters() }
            withClue("the first request's picker is held at the datasource, in the only running slot") {
                if (!hold.awaitHeld(WAIT_SECONDS)) error("not held: ${first.get(WAIT_SECONDS, TimeUnit.SECONDS).asString().take(EXCERPT)}")
            }
            val second = parameters()
            withClue(second.asString().take(EXCERPT)) { second.statusCode shouldBe 200 }
            val errors = heldField(second)["state"]["errors"]
            withClue(errors.toString()) {
                errors.size() shouldBe 1
                errors[0]["code"].asText() shouldBe SATURATED
                errors[0]["message"].asText() shouldBe SATURATED_SENTENCE
                errors[0]["details"].size() shouldBe 0
            }
            hold.release()
            val released = first.get(WAIT_SECONDS, TimeUnit.SECONDS)
            withClue(released.asString().take(EXCERPT)) {
                released.statusCode shouldBe 200
                heldField(released)["state"]["errors"].size() shouldBe 0
            }
        } finally {
            hold.release()
            pool.shutdownNow()
        }
        withClue("normal service after the release: the slot is free again") {
            val after = heldField(parameters())
            after["state"]["errors"].size() shouldBe 0
            after.toString().contains(HOLD_MARK) shouldBe true
        }
    }

    private fun parameters(): Response {
        val config = keyed().get("/api/v1/dashboards/$BOARD/runtime/config")
        withClue(config.asString().take(EXCERPT)) { config.statusCode shouldBe 200 }
        val cid = config.jsonPath().getString("data.configuration_id")
        return keyed()
            .contentType(ContentType.JSON)
            .body("""{"configuration_id": "$cid", "instance_id": "${UUID.randomUUID()}", "selections": {}, "intent": "bootstrap"}""")
            .post("/api/v1/dashboards/$BOARD/runtime/parameters")
    }

    private fun heldField(answer: Response): JsonNode {
        withClue(answer.asString().take(EXCERPT)) { answer.statusCode shouldBe 200 }
        return mapper
            .readTree(answer.asString())
            .path("data")
            .path("parameters")
            .single { it["name"].asText() == "held" }
    }

    private fun createReleasedTemplate(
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
        sql(
            "UPDATE template_versions SET status = 'RELEASED', released_at = NOW(), released_by = '$SETUP_ID' " +
                "WHERE version = 1 AND template_id = (SELECT id FROM templates WHERE workspace_id = '$WORKSPACE_ID' AND name = '$id')",
        )
    }

    /** One plain pipeline and one table visualization: the board's card, which the parameters route never runs. */
    private fun createPipelineAndViz() {
        val node =
            mapOf(
                "id" to "read",
                "description" to "a constant row",
                "type" to "DQL",
                "source" to DATASOURCE,
                "template" to mapOf("id" to CARD_TEMPLATE, "version" to 1),
                "output" to mapOf("target" to "caller"),
                "depends_on" to emptyList<String>(),
            )
        val body =
            mapOf(
                "schema_version" to 1,
                "name" to PIPELINE,
                "display_name" to PIPELINE,
                "description" to "saturation E2E card",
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

    private fun createReleasedSet() {
        val picker =
            mapOf(
                "name" to "held",
                "label" to "held",
                "type" to "STRING",
                "kind" to "SELECT",
                "cardinality" to "SINGLE",
                "source" to mapOf("template" to mapOf("id" to HELD_TEMPLATE, "version" to 1), "datasource" to DATASOURCE),
            )
        val body =
            mapper.writeValueAsString(mapOf("name" to SET, "display_name" to SET, "description" to "", "parameters" to listOf(picker)))
        val created = admin().contentType(ContentType.JSON).body(body).post("/api/v1/parameter-sets")
        withClue(created.asString().take(EXCERPT)) { created.statusCode shouldBe 201 }
        sql(
            "UPDATE parameter_set_versions SET status = 'RELEASED', released_at = NOW(), released_by = '$SETUP_ID' WHERE version = 1 " +
                "AND parameter_set_id = (SELECT id FROM parameter_sets WHERE name = '$SET' AND workspace_id = '$WORKSPACE_ID')",
        )
        sql("UPDATE parameter_sets SET current_version = 1 WHERE name = '$SET' AND workspace_id = '$WORKSPACE_ID'")
    }

    private fun seedBoard() {
        val name = "$BOUND_FOLDER/held"
        val body =
            """{"display_name":"$name","parameter_set":{"name":"$SET","version":1},""" +
                """"sources":[{"name":"s1","pipeline":{"name":"$PIPELINE","version":1},"parameters":{}}],""" +
                """"visualizations":[{"name":"v1","type":"visualization","visualization":{"name":"$VIZ","version":1},""" +
                """"inputs":{"main":{"source":"s1"}}}],"layout":{}}"""
        sql(
            "INSERT INTO dashboards (id, workspace_id, name, display_name, description, current_version, created_by) " +
                "VALUES ('$BOARD', '$WORKSPACE_ID', '$name', '$name', '', 1, '$SETUP_ID')",
        )
        sql(
            "INSERT INTO dashboard_versions (dashboard_id, version, body_json, status, body_hash, released_at, released_by, " +
                "created_by) VALUES ('$BOARD', 1, '$body'::jsonb, 'RELEASED', 'seeded-$BOARD', NOW(), '$SETUP_ID', '$SETUP_ID')",
        )
    }

    private fun request(): RequestSpecification = RestAssured.given().port(port)

    private fun keyed(): RequestSpecification = request().header("DP-API-Key", KEY.plaintext)

    private fun admin(): RequestSpecification = request().asSession(E2eSession.jwt(E2E_SECRET, SETUP_ID, "setup@dsat.test", WORKSPACE))

    private fun sql(statement: String) {
        val postgres = SharedE2e.postgres
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection.createStatement().use { it.execute(statement) }
        }
    }

    private val source = SharedE2e.scratchDatabase("dsat_source")
    private val observer = URI(source.jdbcUrl.removePrefix("jdbc:")).let { PgWireObserver(it.host, it.port) }

    companion object {
        private const val EXCERPT = 600
        private const val WAIT_SECONDS = 30L
        private const val SATURATED = "parameter.evaluate.selectors_saturated"
        private const val SATURATED_SENTENCE = "These choices are busy right now. Try again in a moment."
        private const val HOLD_MARK = "held-at-the-only-slot-27"

        private const val WORKSPACE = "dsat"
        private const val WORKSPACE_ID = "e1357000-0000-0000-0000-000000000001"
        private const val SETUP_ID = "e1357100-0000-0000-0000-000000000009"
        private const val DATASOURCE = "dsat-src"
        private const val VIZ = "dsat/charts/who"
        private const val PIPELINE = "dsat/pipelines/plain"
        private const val CARD_TEMPLATE = "dsat/templates/card.sql"
        private const val HELD_TEMPLATE = "dsat/templates/held.sql"
        private const val SET = "dsat/sets/held"
        private const val BOUND_FOLDER = "dsat/boards"
        private const val BOARD = "e1357200-0000-0000-0000-000000000001"

        private val KEY = E2eAuth.generateKey("dsat-dashboard", ownerId = "e1357300-0000-0000-0000-000000000001")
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

package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.integration.E2eSession.asSession
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.junit.jupiter.SpringExtension
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * #523 §D, layer I for the RECEIVER — one server with authoring OFF over its own metadata database, every request
 * through the real route `POST /api/v1/promotion/push` with the server key. Rows are compared as ordered full-table
 * reads (byte order) of the family's version table, its object table and the audit table, before and after.
 *
 * - **The literal step (§A).** `template-step.json`, then `pipeline-step.json`, each sent AS IT IS → `200`, every
 *   release `added`; the stored hashes equal the files'; both pipeline releases keep the file's `released_at` and
 *   `caller_output`. The unedited pipeline file is the control of every malformed case.
 * - **A17 at level 1.** Each of §A's rows 3 to 13 with its own request, each ONE named edit of the pipeline's file
 *   (the edit is written beside the case): the exact code, the status, every member the row names and the absence
 *   of the others in {`reason`, `arm`, `arms`, `path`, `required`, `reported`}; the version, object and audit tables
 *   byte-equal; no accepted audit row. The real OLD-style batch (two pipelines, one unnumbered API with `bindings`,
 *   no `run_id`, no `pins`) and the NEW-style body without a `run_id` (both literal files' entries in two arms) each
 *   answer `sender_outdated`. Precedence is asserted on the pair (code, `reason`) for two of
 *   `PromotionReceiveStepShapeTest`'s combined fixtures; the third — an old batch on a server with authoring ON, row
 *   2 — needs a second boot and is `PromotionTwoDeploymentE2eTest` Order 5 at the real route.
 * - **The group sent AGAIN (A17 (iv), Security 3).** The literal pipeline step a second time → `200`, every release
 *   `unchanged`, `object_created` false, exactly ONE more accepted audit row, the version tables byte-equal.
 *
 * Fixture: the workspace `default` (seeded by migration V4, the files' workspace) and the datasource the files'
 * node reads (`promo_e2e_ds`), registered through the real REST route with an admin session.
 */
@ExtendWith(SpringExtension::class)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
@SpringBootTest(classes = [DatapipelinesApplication::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PromotionStepReceiveIntegrationTest {
    @LocalServerPort
    private var port: Int = 0

    private val mapper = ObjectMapper()
    private val http: HttpClient = HttpClient.newHttpClient()

    @BeforeEach
    fun seedOnce() {
        if (seeded.compareAndSet(false, true)) {
            jdbc.execute(
                "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) " +
                    "VALUES ('$ADMIN_ID', '$ADMIN_EMAIL', 'E2E 523 receiver', 'test', 'e2e-523-recv', TRUE, TRUE) ON CONFLICT DO NOTHING",
            )
            jdbc.execute(
                "INSERT INTO workspace_members (workspace_id, user_id, role) SELECT id, '$ADMIN_ID', 'workspace_admin' " +
                    "FROM workspaces WHERE name = '$WORKSPACE' ON CONFLICT DO NOTHING",
            )
            registerDatasource()
        }
    }

    @Test
    @Order(1)
    @Suppress("LongMethod") // one named edit per row of the table of answers, in the table's order; a split orphans a row
    fun `A17 rows 3 to 12 - each one named edit of the literal pipeline step answers its own row, nothing written`() {
        // Row 3 — the edit: `run_id` removed.
        assertRow(edit { it.remove("run_id") }, SENDER_OUTDATED, 409, emptyMap())
        // Row 3 — the edit: `run_id` set to JSON null.
        assertRow(edit { it.putNull("run_id") }, SENDER_OUTDATED, 409, emptyMap())
        // Row 4 — the edit: `run_id` written in upper case (a UUID, but not its canonical text).
        assertRow(edit { it.put("run_id", it["run_id"].asText().uppercase()) }, STEP_MALFORMED, 400, mapOf("reason" to "run_id_invalid"))
        // Row 5 — the edit: the `pipelines` arm emptied.
        assertRow(edit { it.putArray("pipelines") }, STEP_MALFORMED, 400, mapOf("reason" to "no_entry"))
        // Row 6 — the edit: the template file's entry added to the `templates` arm.
        assertRow(
            edit { (it["templates"] as ArrayNode).add(templateEntry()) },
            STEP_MALFORMED,
            400,
            mapOf("reason" to "two_arms", "arms" to listOf("templates", "pipelines")),
        )
        // Row 7 — the edit: the `pipelines` arm emptied and one API entry put in `endpoints`.
        assertRow(
            edit {
                it.putArray("pipelines")
                (it["endpoints"] as ArrayNode).add(apiEntry())
            },
            STEPS_UNSUPPORTED,
            409,
            mapOf("required" to 2, "reported" to 1),
        )
        // Row 8 — the edit: `pipelines[1].id` removed.
        assertRow(
            edit { entry(it, 1).remove("id") },
            STEP_MALFORMED,
            400,
            mapOf("reason" to "identity_missing", "arm" to "pipelines", "path" to "pipelines[1].id"),
        )
        // Row 9 — the edit: `pipelines[1].version` written as the string "2".
        assertRow(
            edit { entry(it, 1).put("version", "2") },
            STEP_MALFORMED,
            400,
            mapOf("reason" to "version_missing", "arm" to "pipelines", "path" to "pipelines[1].version"),
        )
        // Row 10 — the edit: `pipelines[1].pins` removed.
        assertRow(
            edit { entry(it, 1).remove("pins") },
            STEP_MALFORMED,
            400,
            mapOf("reason" to "pins_missing", "arm" to "pipelines", "path" to "pipelines[1].pins"),
        )
        // Row 10 — the edit: `pipelines[1].pins[0].version` set to 0.
        assertRow(
            edit { (entry(it, 1)["pins"][0] as ObjectNode).put("version", 0) },
            STEP_MALFORMED,
            400,
            mapOf("reason" to "pins_invalid", "arm" to "pipelines", "path" to "pipelines[1].pins[0].version"),
        )
        // Row 11 — the edit: `pipelines[1].id` replaced by another UUID (two ids that no pin of the step ties).
        assertRow(
            edit { entry(it, 1).put("id", UUID.randomUUID().toString()) },
            STEP_MALFORMED,
            400,
            mapOf("reason" to "objects_not_tied", "arm" to "pipelines"),
        )
        // Row 12 — the edit: the two entries swapped (version 2 before version 1 of the one id).
        assertRow(
            edit {
                val pipelines = it["pipelines"] as ArrayNode
                val first = pipelines.remove(0)
                pipelines.add(first)
            },
            STEP_MALFORMED,
            400,
            mapOf("reason" to "versions_not_ascending", "arm" to "pipelines"),
        )
    }

    @Test
    @Order(2)
    fun `A17 row 13 - an empty resolved namespace answers #791's own 400 with its path, nothing written`() {
        // The edit: one `lake_references` row whose `resolved.namespace` is `[]`.
        val body =
            edit {
                (it["lake_references"] as ArrayNode).add(
                    mapper.readTree(
                        """{"family": "pipeline", "name": "${pipelineName()}", "version": 1, "node_id": "read", "datasource": "$DATASOURCE",
                           "written": {"catalog": null, "schema": null, "table": "t"}, "resolved": {"namespace": [], "table": "t"}}""",
                    ),
                )
            }
        val before = fingerprint()
        val (status, answer) = push(body)
        withClue("row 13: $answer") {
            status shouldBe 400
            answer["error"]["code"].asText() shouldBe "pipeline.execution.invalid_parameter_type"
            answer["error"]["details"]["reason"].asText() shouldBe "wrong_type"
            answer["error"]["details"]["path"].asText() shouldBe "lake_references[0].resolved.namespace"
        }
        withClue("row 13 wrote nothing") { fingerprint() shouldBe before }
    }

    @Test
    @Order(3)
    fun `the old sender - a real old-style batch and a new-style body without run_id - answers sender_outdated, nothing written`() {
        // The real OLD-style batch: two pipelines and one unnumbered API, no `run_id`, entries without `pins`, and
        // (after #1153) the API's `bindings` as an unknown member.
        val old =
            literal(PIPELINE_FILE).apply {
                remove("run_id")
                val one = (entry(this, 1).deepCopy()).apply { remove("pins") }
                val two =
                    one.deepCopy().apply {
                        put("id", UUID.randomUUID().toString())
                        put("name", "${pipelineName()}_other")
                    }
                putArray("pipelines").add(one).add(two)
                putArray("endpoints").add(apiEntry().apply { putArray("bindings").add("a-key") })
            }
        assertRow(old, SENDER_OUTDATED, 409, emptyMap())
        // The NEW-style body without a `run_id`: both literal files' entries, each with its `pins`, in ONE body with
        // their two arms — valid and absent on the target.
        val newStyle =
            literal(PIPELINE_FILE).apply {
                remove("run_id")
                (this["templates"] as ArrayNode).add(templateEntry())
            }
        assertRow(newStyle, SENDER_OUTDATED, 409, emptyMap())
    }

    @Test
    @Order(4)
    fun `precedence on the pair (code, reason) - two arms without run_id is row 3, two arms naming an absent workspace is row 6`() {
        // (ii) of PromotionReceiveStepShapeTest's combined fixtures: rows 3 and 6 both broken → row 3's pair.
        val twoArmsNoRun =
            edit {
                it.remove("run_id")
                (it["templates"] as ArrayNode).add(templateEntry())
            }
        assertRow(twoArmsNoRun, SENDER_OUTDATED, 409, emptyMap())
        // (iii): two arms naming a workspace this server does not have → row 6's pair, before the workspace is read.
        val twoArmsNowhere =
            edit {
                it.put("workspace", "nowhere_523")
                (it["templates"] as ArrayNode).add(templateEntry())
            }
        assertRow(twoArmsNowhere, STEP_MALFORMED, 400, mapOf("reason" to "two_arms", "arms" to listOf("templates", "pipelines")))
        // ... and its control: the valid step naming that workspace gets the workspace's own refusal.
        val (status, answer) = push(edit { it.put("workspace", "nowhere_523") })
        withClue("the control reaches the workspace read: $answer") {
            status shouldBe 404
            answer["error"]["code"].asText() shouldBe "workspace.not_found"
        }
    }

    @Test
    @Order(10)
    fun `the literal step - the template file, then the pipeline file, each as it is - lands added with the files' hashes`() {
        val auditBefore = acceptedRows()
        val template = literal(TEMPLATE_FILE)
        val (templateStatus, templateAnswer) = push(template)
        withClue("the template step: $templateAnswer") { templateStatus shouldBe 200 }
        val templateRow = templateAnswer["data"]["objects"].single()
        templateRow["family"].asText() shouldBe "template"
        templateRow["id"].asText() shouldBe templateName()
        templateRow["object_created"].asBoolean() shouldBe true
        templateRow["serving_version"].asInt() shouldBe 1
        outcomes(templateRow) shouldBe listOf(1 to "added")
        jdbc.scalar(
            "SELECT tv.body_hash FROM template_versions tv JOIN templates t ON t.id = tv.template_id " +
                "WHERE t.name = '${templateName()}' AND tv.version = 1",
        ) shouldBe template["templates"][0]["body_hash"].asText()

        val pipeline = literal(PIPELINE_FILE)
        val (pipelineStatus, pipelineAnswer) = push(pipeline)
        withClue("the pipeline step: $pipelineAnswer") { pipelineStatus shouldBe 200 }
        val pipelineRow = pipelineAnswer["data"]["objects"].single()
        pipelineRow["family"].asText() shouldBe "pipeline"
        pipelineRow["id"].asText() shouldBe entry(pipeline, 0)["id"].asText()
        pipelineRow["object_created"].asBoolean() shouldBe true
        pipelineRow["serving_version"].asInt() shouldBe 2
        outcomes(pipelineRow) shouldBe listOf(1 to "added", 2 to "added")
        for (index in 0..1) {
            val sent = entry(pipeline, index)
            val version = sent["version"].asInt()
            val sentAt = Instant.parse(sent["released_at"].asText())
            val stored =
                jdbc.row(
                    "SELECT body_hash, (released_at = '$sentAt'::timestamptz)::text AS same_instant, " +
                        "(released_at IS NOT NULL AND caller_output_json IS NOT NULL)::text AS both_set, " +
                        "caller_output_json::text AS caller_output " +
                        "FROM pipeline_versions WHERE pipeline_id = '${sent["id"].asText()}' AND version = $version",
                )
            withClue("pipeline release $version") {
                stored.getValue("body_hash") shouldBe sent["body_hash"].asText()
                stored.getValue("both_set") shouldBe "true"
                stored.getValue("same_instant") shouldBe "true"
                mapper.readTree(stored.getValue("caller_output")) shouldBe sent["caller_output"]
            }
        }
        withClue("one accepted audit row per step") { acceptedRows() shouldBe auditBefore + 2 }
    }

    @Test
    @Order(11)
    fun `the step sent AGAIN - every release unchanged, one more accepted audit row, the version tables byte-equal`() {
        val before = versionTables()
        val auditBefore = acceptedRows()
        val (status, answer) = push(literal(PIPELINE_FILE))
        withClue("the second send: $answer") { status shouldBe 200 }
        val row = answer["data"]["objects"].single()
        row["object_created"].asBoolean() shouldBe false
        row["serving_version"].asInt() shouldBe 2
        outcomes(row) shouldBe listOf(1 to "unchanged", 2 to "unchanged")
        withClue("exactly ONE more accepted audit row") { acceptedRows() shouldBe auditBefore + 1 }
        withClue("the version and object tables are byte-equal") { versionTables() shouldBe before }
    }

    // ---- the request and its answer -------------------------------------------------------------------------

    /** Sends [body] through the real route with the server key and asserts the row's whole answer and no write. */
    private fun assertRow(
        body: JsonNode,
        code: String,
        status: Int,
        details: Map<String, Any>,
    ) {
        val before = fingerprint()
        val (answered, answer) = push(body)
        withClue("$code ${details["reason"] ?: ""}: $answer") {
            answered shouldBe status
            answer["error"]["code"].asText() shouldBe code
            val got = answer["error"]["details"] ?: mapper.createObjectNode()
            for ((member, value) in details) {
                val node = got[member]
                when (value) {
                    is List<*> -> node.map { it.asText() } shouldBe value
                    is Int -> node.asInt() shouldBe value
                    else -> node?.asText() shouldBe value
                }
            }
            (ROW_MEMBERS - details.keys).filter { got.has(it) } shouldBe emptyList()
        }
        withClue("a refused step writes nothing: $code") { fingerprint() shouldBe before }
    }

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

    private fun outcomes(row: JsonNode): List<Pair<Int, String>> = row["outcomes"].map { it["version"].asInt() to it["outcome"].asText() }

    // ---- the literal files and their named edits ------------------------------------------------------------

    private fun literal(file: String): ObjectNode {
        val stream = checkNotNull(javaClass.getResourceAsStream(file)) { "missing test resource $file" }
        return stream.use { mapper.readTree(it) as ObjectNode }
    }

    /** The pipeline's literal file with ONE edit applied. */
    private fun edit(change: (ObjectNode) -> Unit): ObjectNode = literal(PIPELINE_FILE).also(change)

    private fun entry(
        step: JsonNode,
        index: Int,
    ): ObjectNode = step["pipelines"][index] as ObjectNode

    private fun templateEntry(): ObjectNode = literal(TEMPLATE_FILE)["templates"][0].deepCopy()

    private fun templateName(): String = literal(TEMPLATE_FILE)["templates"][0]["id"].asText()

    private fun pipelineName(): String = literal(PIPELINE_FILE)["pipelines"][0]["name"].asText()

    private fun apiEntry(): ObjectNode =
        mapper.createObjectNode().apply {
            put("path", "/receive523/v1/read")
            put("pipeline", pipelineName())
            put("timeout_seconds", 30)
            put("description", "")
        }

    // ---- what the server stores -----------------------------------------------------------------------------

    /** The version, object and audit tables, each read whole in byte order. */
    private fun fingerprint(): Map<String, String> = (VERSION_TABLES + "audit_log").associateWith(::tableDigest)

    private fun versionTables(): Map<String, String> = VERSION_TABLES.associateWith(::tableDigest)

    private fun tableDigest(table: String): String =
        jdbc.scalar("SELECT count(*) || ':' || coalesce(md5(string_agg(t::text, '|' ORDER BY t::text COLLATE \"C\")), '') FROM $table t")

    private fun acceptedRows(): Int = jdbc.scalar("SELECT count(*)::text FROM audit_log WHERE event = 'auth.promotion.accepted'").toInt()

    private fun registerDatasource() {
        val session = E2eSession.jwt(JWT_SECRET, ADMIN_ID, ADMIN_EMAIL, workspace = WORKSPACE)
        given()
            .port(port)
            .contentType(ContentType.JSON)
            .asSession(session)
            .body(
                """
                {"name": "$DATASOURCE", "display_name": "Promotion 523 receiver", "dialect": "H2",
                 "jdbc_url": "jdbc:h2:mem:promo523_recv_$port;DB_CLOSE_DELAY=-1;MODE=PostgreSQL",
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
        private const val TEMPLATE_FILE = "/promotion-step/template-step.json"
        private const val PIPELINE_FILE = "/promotion-step/pipeline-step.json"

        /** The literal files' workspace (migration V4) and the datasource their node reads. */
        private const val WORKSPACE = "default"
        private const val DATASOURCE = "promo_e2e_ds"

        private const val SENDER_OUTDATED = "pipeline.promotion.sender_outdated"
        private const val STEP_MALFORMED = "pipeline.promotion.step_malformed"
        private const val STEPS_UNSUPPORTED = "pipeline.promotion.steps_unsupported"

        /** The six members a row may name (§A); a row's answer carries exactly its own. */
        private val ROW_MEMBERS = setOf("reason", "arm", "arms", "path", "required", "reported")

        private val VERSION_TABLES = listOf("templates", "template_versions", "pipelines", "pipeline_versions")

        private val database = SharedE2e.scratchDatabase("promotion_step_receive_523")
        private val jdbc = LakeReferenceIndexE2eTest.ScratchJdbc(database.jdbcUrl, database.username, database.password)

        private val JWT_SECRET: String = E2eSession.newSecret()
        private val ENCRYPTION_KEY: String = E2eSession.newSecret()
        private val ADMIN_ID: String = UUID.randomUUID().toString()
        private const val ADMIN_EMAIL = "e2e-523-receiver@datapipelines.test"
        private val SERVER_KEY: String = "dpk-523-e2e-server-${UUID.randomUUID()}"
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
            registry.add("datapipelines.env") { "receiver-523" }
            registry.add("datapipelines.deployment.authoring-enabled") { "false" }
            registry.add("datapipelines.deployment.promotion.server-key") { SERVER_KEY }
        }
    }
}

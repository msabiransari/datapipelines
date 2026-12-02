package co.datapipelines.integration

import ch.qos.logback.classic.Logger
import co.datapipelines.DatapipelinesApplication
import co.datapipelines.integration.E2eSession.asSession
import co.datapipelines.logcapture.capturingLogEvents
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import org.junit.jupiter.api.extension.ExtendWith
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ApplicationContext
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.junit.jupiter.SpringExtension
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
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
@Suppress("LargeClass") // §D's receiver list is ONE class over one booted receiver (r3 brief); a split re-boots it per part
class PromotionStepReceiveIntegrationTest {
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

    // ---- C1: A5, the pointer -------------------------------------------------------------------------------

    @Test
    @Order(20)
    fun `A5 - a new object with three releases serves the third, and a served object's pointer is byte-equal when 4 lands`() {
        ensureTemplate()
        val id = newId()
        val name = "test/r3a5_three"
        val (status, answer) = push(step(rel(id, name, 1), rel(id, name, 2), rel(id, name, 3)))
        withClue("the new object: $answer") { status shouldBe 200 }
        val row = answer["data"]["objects"].single()
        row["object_created"].asBoolean() shouldBe true
        row["serving_version"].asInt() shouldBe 3
        outcomes(row) shouldBe listOf(1 to "added", 2 to "added", 3 to "added")
        pointerOf(id) shouldBe "3"

        val registryBefore = registryRow(id)
        val (again, served) = push(step(rel(id, name, 4)))
        withClue("release 4 of a served object: $served") { again shouldBe 200 }
        val servedRow = served["data"]["objects"].single()
        servedRow["object_created"].asBoolean() shouldBe false
        servedRow["serving_version"].asInt() shouldBe 3
        outcomes(servedRow) shouldBe listOf(4 to "added")
        withClue("the pointer and the shown name are byte-equal before and after") { registryRow(id) shouldBe registryBefore }
        versionStatus(id, 4) shouldBe "RELEASED"
    }

    @Test
    @Order(21)
    fun `A5 - an object whose every release was discarded on the target ends serving the highest saved`() {
        ensureTemplate()
        val id = newId()
        val name = "test/r3a5_discarded"
        push(step(rel(id, name, 1), rel(id, name, 2))).first shouldBe 200
        // REPOSITORY FIXTURE: a receiver has no discard route with authoring off; the state is seeded — both releases
        // DISCARDED and the pointer cleared, as the lifecycle's discard of the last live version leaves it.
        jdbc.execute("UPDATE pipeline_versions SET status = 'DISCARDED', discarded_at = NOW() WHERE pipeline_id = '$id'")
        jdbc.execute("UPDATE pipelines SET current_version = NULL WHERE id = '$id'")
        // The source discarded the same numbers, so they do not travel: the step carries 3 and 4 only.
        val (status, answer) = push(step(rel(id, name, 3), rel(id, name, 4)))
        withClue("the all-discarded object: $answer") { status shouldBe 200 }
        val row = answer["data"]["objects"].single()
        row["object_created"].asBoolean() shouldBe false
        row["serving_version"].asInt() shouldBe 4
        outcomes(row) shouldBe listOf(3 to "added", 4 to "added")
        pointerOf(id) shouldBe "4"
    }

    @Test
    @Order(22)
    fun `A5 - section 6's schedule - the first step creates X, a person switches X, the second step leaves the switch`() {
        ensureTemplate()
        val id = newId()
        val name = "test/r3a5_schedule"
        // Two plans that both saw X absent: the first carries 1 and 2, the second 1, 2 and 3.
        val (firstStatus, first) = push(step(rel(id, name, 1), rel(id, name, 2)))
        withClue("the first step: $first") { firstStatus shouldBe 200 }
        first["data"]["objects"].single()["object_created"].asBoolean() shouldBe true
        pointerOf(id) shouldBe "2"
        // A person switches X to 1 through the real route (the receiver's rollout/rollback lever).
        val switched =
            given()
                .port(port)
                .contentType(ContentType.JSON)
                .asSession(adminSession())
                .body("""{"version": 1}""")
                .post("/api/v1/pipelines/$id/current")
        withClue("the switch: ${switched.body.asString()}") { switched.statusCode shouldBe 200 }
        pointerOf(id) shouldBe "1"
        val (secondStatus, second) = push(step(rel(id, name, 1), rel(id, name, 2), rel(id, name, 3)))
        withClue("the second step: $second") { secondStatus shouldBe 200 }
        val row = second["data"]["objects"].single()
        withClue("exactly one of the two answers says created") { row["object_created"].asBoolean() shouldBe false }
        row["serving_version"].asInt() shouldBe 1
        outcomes(row) shouldBe listOf(1 to "unchanged", 2 to "unchanged", 3 to "added")
        withClue("the person's switch stands") { pointerOf(id) shouldBe "1" }
    }

    @Test
    @Order(23)
    fun `A5 R10 - a pointer parked on a draft keeps its pointer and name while a newer release under another name lands`() {
        ensureTemplate()
        val id = newId()
        val oldName = "test/r3a5_parked"
        push(step(rel(id, oldName, 1))).first shouldBe 200
        // REPOSITORY FIXTURE: a receiver that holds a draft does not start (§0), so no route makes this state — a DRAFT
        // row 2 is seeded and the pointer parked on it (R10's `acme/b`).
        seedDraft(id, 2, pointerOnIt = true)
        try {
            withClue("the startup check refuses the held draft, by itself") {
                val refusal = shouldThrow<IllegalStateException> { runStartupCheck() }
                refusal.message shouldContain "pipeline: $oldName"
            }
            val registryBefore = registryRow(id)
            val inventoryBefore = inventoryRow(id)
            withClue("the inventory word for a draft pointer") { inventoryBefore["pointer"].asText() shouldBe "other" }
            val (status, answer) = push(step(rel(id, "test/r3a5_parked_new", 3)))
            withClue("a newer release under another name: $answer") { status shouldBe 200 }
            val row = answer["data"]["objects"].single()
            row["object_created"].asBoolean() shouldBe false
            withClue("a pointer parked on a draft serves no release: no draft number on the wire") {
                row["serving_version"].toString() shouldBe "null"
            }
            outcomes(row) shouldBe listOf(3 to "added")
            versionStatus(id, 3) shouldBe "RELEASED"
            withClue("the stored pointer and the shown name are byte-equal") { registryRow(id) shouldBe registryBefore }
            withClue("the inventory row keeps its pointer word and name") {
                val after = inventoryRow(id)
                after["pointer"] shouldBe inventoryBefore["pointer"]
                after["name"] shouldBe inventoryBefore["name"]
            }
        } finally {
            // The held draft is retired so the class's later startup-check case reads only its own seed.
            retireDraft(id, 2)
        }
    }

    @Test
    @Order(24)
    fun `A5 - an object stored without a pointer ends serving the new release and shows its name`() {
        ensureTemplate()
        val id = newId()
        push(step(rel(id, "test/r3a5_nopointer", 1))).first shouldBe 200
        // REPOSITORY FIXTURE: no route leaves a released object without a pointer; the pointer is cleared by SQL.
        jdbc.execute("UPDATE pipelines SET current_version = NULL WHERE id = '$id'")
        val (status, answer) = push(step(rel(id, "test/r3a5_nopointer_new", 2)))
        withClue("the pointerless object: $answer") { status shouldBe 200 }
        val row = answer["data"]["objects"].single()
        row["object_created"].asBoolean() shouldBe false
        row["serving_version"].asInt() shouldBe 2
        outcomes(row) shouldBe listOf(2 to "added")
        registryRow(id).getValue("name") shouldBe "test/r3a5_nopointer_new"
        pointerOf(id) shouldBe "2"
    }

    // ---- C1: the group (A7, A17) ----------------------------------------------------------------------------

    @Test
    @Order(25)
    fun `A7 A17 - the group B1, A1, B2 on an empty target - one step, B then A, one audit row, one log line`() {
        ensureTemplate()
        val group = Group("test/r3g_save")
        val auditBefore = acceptedRows()
        lateinit var answer: JsonNode
        val events =
            capturingLogEvents(LoggerFactory.getLogger(RECEIVE_SERVICE) as Logger) {
                val (status, body) = push(step(group.b1, group.a1, group.b2))
                answer = body
                withClue("the group: $body") { status shouldBe 200 }
            }
        val rows = answer["data"]["objects"]
        rows.map { it["id"].asText() } shouldBe listOf(group.b, group.a)
        outcomes(rows[0]) shouldBe listOf(1 to "added", 2 to "added")
        outcomes(rows[1]) shouldBe listOf(1 to "added")
        rows.map { it["object_created"].asBoolean() } shouldBe listOf(true, true)
        rows.map { it["serving_version"].asInt() } shouldBe listOf(2, 1)
        pointerOf(group.b) shouldBe "2"
        pointerOf(group.a) shouldBe "1"
        withClue("ONE accepted audit row") { acceptedRows() shouldBe auditBefore + 1 }
        val audited = jdbc.scalar("SELECT details_json::text FROM audit_log WHERE event = '$ACCEPTED' ORDER BY id DESC LIMIT 1")
        mapper.readTree(audited)["objects"].map { it["id"].asText() } shouldBe listOf(group.b, group.a)
        val lines = events.map { it.formattedMessage }.filter { it.startsWith("event=$ACCEPTED ") }
        withClue("ONE log line of the event: $lines") { lines.size shouldBe 1 }
        lines.single() shouldContain " objects=${group.b},${group.a} "
    }

    @Test
    @Order(26)
    fun `A7 - the group's last entry also pins c, stored here with another hash - the conflict, nothing written`() {
        ensureTemplate()
        val c = rel(newId(), "test/r3g_c", 1)
        push(step(c)).first shouldBe 200
        // The source's `c` at 1 differs from the target's: a release with other content, hashed by the family's code.
        val sourceC = rel(c.id, c.name, 1, salt = "the source's other content")
        val group = Group("test/r3g_conflict", extraCall = sourceC.call())
        assertRefused(step(group.b1, group.a1, group.b2), PIPELINE_CONFLICT, 409)
        withClue("neither A nor B exists") { listOf(group.a, group.b).filter(::stored) shouldBe emptyList() }
    }

    @Test
    @Order(27)
    fun `A17 - the group's orders - A1, B1, B2 is the missing dependency of A1's pin, and B2, A1, B1 is row 12`() {
        ensureTemplate()
        val group = Group("test/r3g_orders")
        val refusal = assertRefused(step(group.a1, group.b1, group.b2), DEPENDENCY_NOT_RELEASED, 409)
        refusal["error"]["details"]["pin"]["key"].asText() shouldBe group.b1.name
        refusal["error"]["details"]["pinned_by"]["id"].asText() shouldBe group.a
        assertRow(
            step(group.b2, group.a1, group.b1),
            STEP_MALFORMED,
            400,
            mapOf("reason" to "versions_not_ascending", "arm" to "pipelines"),
        )
        listOf(group.a, group.b).filter(::stored) shouldBe emptyList()
    }

    @Test
    @Order(28)
    fun `A17 - two free pipelines, the tying pin out of A1's pins alone, then out of its body too - row 11 each`() {
        ensureTemplate()
        val notTied = mapOf("reason" to "objects_not_tied", "arm" to "pipelines")
        // Two pipelines that do not pin each other, in one arm.
        assertRow(step(rel(newId(), "test/r3g_free_x", 1), rel(newId(), "test/r3g_free_y", 1)), STEP_MALFORMED, 400, notTied)
        val group = Group("test/r3g_untied")
        // The row that ties A to B taken out of A1's `pins` ALONE: row 11 reads the `pins` as sent.
        val pinsAlone = group.a1.copy().apply { removePin(group.b1.name) }
        assertRow(step(group.b1, pinsAlone, group.b2), STEP_MALFORMED, 400, notTied)
        // The call node taken out of A1's body as well, the hash recomputed: a valid release that no longer uses B.
        val noCall = rel(group.a, group.a1.name, 1)
        assertRow(step(group.b1, noCall, group.b2), STEP_MALFORMED, 400, notTied)
        listOf(group.a, group.b).filter(::stored) shouldBe emptyList()
    }

    @Test
    @Order(29)
    fun `A7 - a target that stores B1 - A1 and B2 in one arm is row 11, and as two steps, A then B, 200 twice`() {
        ensureTemplate()
        val group = Group("test/r3g_storesb1")
        push(step(group.b1)).first shouldBe 200
        // A1's pin names B1, which this step does not carry: the tie of the arm is A to nothing.
        assertRow(step(group.a1, group.b2), STEP_MALFORMED, 400, mapOf("reason" to "objects_not_tied", "arm" to "pipelines"))
        val (first, a) = push(step(group.a1))
        withClue("A alone: $a") { first shouldBe 200 }
        val (second, b) = push(step(group.b2))
        withClue("then B: $b") { second shouldBe 200 }
        outcomes(b["data"]["objects"].single()) shouldBe listOf(2 to "added")
        pointerOf(group.a) shouldBe "1"
        withClue("B served 1 before its step: its pointer is not moved (O13)") { pointerOf(group.b) shouldBe "1" }
        versionStatus(group.b, 2) shouldBe "RELEASED"
    }

    @Test
    @Order(30)
    fun `A17 iv - the group sent AGAIN - every release unchanged, one more audit row, the tables byte-equal`() {
        ensureTemplate()
        val group = Group("test/r3g_again")
        push(step(group.b1, group.a1, group.b2)).first shouldBe 200
        val before = versionTables()
        val auditBefore = acceptedRows()
        val (status, answer) = push(step(group.b1, group.a1, group.b2))
        withClue("the second send: $answer") { status shouldBe 200 }
        val rows = answer["data"]["objects"]
        rows.map { it["id"].asText() } shouldBe listOf(group.b, group.a)
        outcomes(rows[0]) shouldBe listOf(1 to "unchanged", 2 to "unchanged")
        outcomes(rows[1]) shouldBe listOf(1 to "unchanged")
        rows.map { it["object_created"].asBoolean() } shouldBe listOf(false, false)
        withClue("exactly ONE more accepted audit row") { acceptedRows() shouldBe auditBefore + 1 }
        withClue("the version and object tables are byte-equal") { versionTables() shouldBe before }
    }

    @Test
    @Order(31)
    fun `A17 iv - the tie is proven - B2's pins row names the new P - refused under the guard, nothing stored`() {
        assertTieRefused(Forgery("test/r3t_first"), pinsRowNamesP = true)
    }

    @Test
    @Order(32)
    fun `A17 - the tie is proven - B2's pins row names E as stored - refused at the shape check, nothing stored`() {
        assertTieRefused(Forgery("test/r3t_second"), pinsRowNamesP = false)
    }

    @Test
    @Order(33)
    fun `A7 R7_4 - the name inside a group on an empty target - saved, B known as new, and refused, no name stored`() {
        ensureTemplate()
        val group = RenamedGroup("test/r3n_empty")
        val (status, answer) = push(step(*group.entries()))
        withClue("the renamed group: $answer") { status shouldBe 200 }
        registryRow(group.b).getValue("name") shouldBe group.newName
        pointerOf(group.b) shouldBe "3"
        pointerOf(group.a) shouldBe "1"

        val c = rel(newId(), "test/r3n_c", 1)
        push(step(c)).first shouldBe 200
        val refusing = RenamedGroup("test/r3n_refused", extraCall = rel(c.id, c.name, 1, salt = "other content").call())
        assertRefused(step(*refusing.entries()), PIPELINE_CONFLICT, 409)
        listOf(refusing.a, refusing.b).filter(::stored) shouldBe emptyList()
        withClue("no pipeline named new or old") {
            jdbc.scalar(
                "SELECT count(*)::text FROM pipelines WHERE name IN ('${refusing.oldName}', '${refusing.newName}')",
            ) shouldBe "0"
        }
    }

    @Test
    @Order(34)
    fun `R7_4 - the name inside a group over a STORED pointerless B1 named old - saved as new, and refused, still old`() {
        ensureTemplate()
        val c = rel(newId(), "test/r3n_stored_c", 1)
        push(step(c)).first shouldBe 200
        for (refuse in listOf(false, true)) {
            val prefix = if (refuse) "test/r3n_stored_refused" else "test/r3n_stored_saved"
            val extra = if (refuse) rel(c.id, c.name, 1, salt = "other content").call() else null
            val group = RenamedGroup(prefix, extraCall = extra)
            push(step(group.b1)).first shouldBe 200
            // REPOSITORY FIXTURE: B release 1 stored under `old` with NO pointer — a state no route makes.
            jdbc.execute("UPDATE pipelines SET current_version = NULL WHERE id = '${group.b}'")
            if (!refuse) {
                val (status, answer) = push(step(*group.entries()))
                withClue("over the stored pointerless B1: $answer") { status shouldBe 200 }
                outcomes(answer["data"]["objects"][0]) shouldBe listOf(1 to "unchanged", 2 to "added", 3 to "added")
                registryRow(group.b).getValue("name") shouldBe group.newName
                pointerOf(group.b) shouldBe "3"
            } else {
                val bBefore = objectRows(group.b)
                assertRefused(step(*group.entries()), PIPELINE_CONFLICT, 409)
                registryRow(group.b).getValue("name") shouldBe group.oldName
                pointerOf(group.b) shouldBe ""
                withClue("B's rows are byte-equal") { objectRows(group.b) shouldBe bBefore }
                stored(group.a) shouldBe false
            }
        }
    }

    // ---- C1 fixtures: hand-made releases ---------------------------------------------------------------------

    /**
     * The group of §D: B release 1 (no call), A release 1 (calls B at 1), B release 2 (calls A at 1). [extraCall], when
     * given, is a second call node of B2 (the pinned `c`).
     */
    private inner class Group(
        prefix: String,
        extraCall: Call? = null,
    ) {
        val a = newId()
        val b = newId()
        val b1 = rel(b, "${prefix}_b", 1)
        val a1 = rel(a, "${prefix}_a", 1, calls = listOf(b1.call()))
        val b2 = rel(b, "${prefix}_b", 2, calls = listOfNotNull(a1.call(), extraCall))
    }

    /** The name inside a group: B1 named `old`, B2 `new` (one id), A1 calls `new` at 1, B3 calls A at 1. */
    private inner class RenamedGroup(
        prefix: String,
        extraCall: Call? = null,
    ) {
        val a = newId()
        val b = newId()
        val oldName = "${prefix}_old"
        val newName = "${prefix}_new"
        val b1 = rel(b, oldName, 1)
        val b2 = rel(b, newName, 2)
        val a1 = rel(a, "${prefix}_a", 1, calls = listOf(b1.call(asName = newName)))
        val b3 = rel(b, newName, 3, calls = listOfNotNull(a1.call(), extraCall))

        /** The order §B's rule gives: the version graph — B1, B2, then A1 (its pin names B at 1), then B3. */
        fun entries() = arrayOf(b1, b2, a1, b3)
    }

    /**
     * The tie proven (A17 (iv)): on a FRESH target of its own, E (named `<prefix>_a`) at 1, then B at 1 and 2, B2 calling
     * `<prefix>_a` at 1 — stored by steps of this class. The candidate: B1, B2 as stored, and a NEW P that calls B at 1.
     */
    private inner class Forgery(
        prefix: String,
    ) {
        val e = rel(newId(), "${prefix}_a", 1)
        val b = newId()
        val b1 = rel(b, "${prefix}_b", 1)
        val b2 = rel(b, "${prefix}_b", 2, calls = listOf(e.call()))
        val p = rel(newId(), "${prefix}_p", 1, calls = listOf(b1.call()))
    }

    private fun assertTieRefused(
        forgery: Forgery,
        pinsRowNamesP: Boolean,
    ) {
        ensureTemplate()
        push(step(forgery.e)).first shouldBe 200
        push(step(forgery.b1, forgery.b2)).first shouldBe 200
        // ONE value no hash covers: the `id` of B2's `pins` row — P's in the first send, E's (as stored) in the second.
        val b2 = forgery.b2.copy().apply { if (pinsRowNamesP) pinRow(forgery.e.name).put("id", forgery.p.id) }
        val bBefore = objectRows(forgery.b)
        val eBefore = objectRows(forgery.e.id)
        assertRow(step(forgery.b1, b2, forgery.p), STEP_MALFORMED, 400, mapOf("reason" to "objects_not_tied", "arm" to "pipelines"))
        stored(forgery.p.id) shouldBe false
        withClue("B and E are byte-equal to before THIS send") {
            objectRows(forgery.b) shouldBe bBefore
            objectRows(forgery.e.id) shouldBe eBefore
        }
    }

    /** A pin's four identifying members as a `pins` row and a call node name them. */
    private data class Call(
        val name: String,
        val version: Int,
        val id: String,
        val hash: String,
    )

    /** One hand-made pipeline release. */
    private class Rel(
        val entry: ObjectNode,
    ) {
        val id: String get() = entry["id"].asText()
        val name: String get() = entry["name"].asText()
        val version: Int get() = entry["version"].asInt()

        fun call(asName: String = name) = Call(asName, version, id, entry["body_hash"].asText())

        fun copy() = Rel(entry.deepCopy())

        fun pinRow(key: String): ObjectNode = entry["pins"].single { it["key"].asText() == key } as ObjectNode

        fun removePin(key: String) {
            val pins = entry["pins"] as ArrayNode
            pins.remove(pins.indexOfFirst { it["key"].asText() == key })
        }
    }

    /**
     * A copy of the pipeline literal file's first entry with its `id`, its name, its call nodes and its `pins` changed,
     * and its hash recomputed by the family's own code ([hashOf]). The `pins` rows are WRITTEN here from the known calls
     * (orig. :1641): the file's template row, then one row per call.
     */
    private fun rel(
        id: String,
        name: String,
        version: Int,
        calls: List<Call> = emptyList(),
        salt: String = "",
    ): Rel {
        val entry = entry(literal(PIPELINE_FILE), 0).deepCopy()
        entry
            .put("id", id)
            .put("name", name)
            .put("display_name", name)
            .put("version", version)
        entry.put("description", "523 r3 $name v$version $salt".trim())
        val nodes = entry["nodes"] as ArrayNode
        val pins = entry["pins"] as ArrayNode
        calls.forEachIndexed { index, call ->
            nodes.addObject().apply {
                put("id", "call_$index")
                put("type", "PIPELINE")
                putObject("pipeline").put("name", call.name).put("version", call.version)
                putArray("depends_on")
            }
            pins.addObject().put("family", "pipeline").put("key", call.name).put("version", call.version).put("id", call.id).put(
                "body_hash",
                call.hash,
            )
        }
        entry.put("body_hash", hashOf(entry))
        return Rel(entry)
    }

    /** A step of hand-made releases in the order given, with a fresh `run_id`. */
    private fun step(vararg releases: Rel): ObjectNode =
        literal(PIPELINE_FILE).apply {
            put("run_id", UUID.randomUUID().toString())
            putArray("pipelines").apply { releases.forEach { add(it.entry.deepCopy()) } }
        }

    /**
     * The hash of a hand-made entry, by the family's OWN code: the members `readStepEntry` strips removed, the body read by
     * `PipelineDeserializer`, written by `PipelineSerializer`, hashed by `PipelineRepository.computeBodyHash` — reached by
     * reflection, as `DependencyPlanningSnapshotIntegrationTest` reaches them (integration-tests may name only `app`).
     */
    private fun hashOf(entry: ObjectNode): String {
        val body = entry.deepCopy().apply { (listOf("id", "pins") + PIPELINE_SERVER_FIELDS).forEach { remove(it) } }
        val pipeline = hasher.read.invoke(hasher.deserializer, mapper.writeValueAsString(body))
        val canonical = hasher.write.invoke(hasher.serializer, pipeline) as String
        return hasher.hash.invoke(hasher.repository, canonical) as String
    }

    /** The family's own reader, writer and hash, built once over the class's metadata database. */
    private class PipelineHasher(
        url: String,
        user: String,
        password: String,
    ) {
        val deserializer: Any = Class.forName("co.datapipelines.pipeline.PipelineDeserializer").getConstructor().newInstance()
        val read: Method = deserializer.javaClass.getMethod("readOrThrow", String::class.java)
        val serializer: Any = Class.forName("co.datapipelines.pipeline.PipelineSerializer").getConstructor().newInstance()
        val write: Method = serializer.javaClass.getMethod("write", Class.forName("co.datapipelines.pipeline.Pipeline"))
        val repository: Any =
            Class
                .forName("co.datapipelines.pipeline.PipelineRepository")
                .getConstructor(NamedParameterJdbcTemplate::class.java)
                .newInstance(NamedParameterJdbcTemplate(DriverManagerDataSource(url, user, password)))
        val hash: Method = repository.javaClass.getMethod("computeBodyHash", String::class.java)
    }

    // ---- C1 fixtures: the target's state ----------------------------------------------------------------------

    /** The literal template step, landed once: every hand-made release reads it at 1. */
    private fun ensureTemplate() {
        val stored = jdbc.scalar("SELECT count(*)::text FROM templates WHERE name = '${templateName()}'")
        if (stored == "0") push(literal(TEMPLATE_FILE)).first shouldBe 200
    }

    private fun newId(): String = UUID.randomUUID().toString()

    private fun stored(id: String): Boolean = jdbc.scalar("SELECT count(*)::text FROM pipelines WHERE id = '$id'") != "0"

    private fun pointerOf(id: String): String = jdbc.scalar("SELECT coalesce(current_version::text, '') FROM pipelines WHERE id = '$id'")

    private fun versionStatus(
        id: String,
        version: Int,
    ): String = jdbc.scalar("SELECT status FROM pipeline_versions WHERE pipeline_id = '$id' AND version = $version")

    /** The registry row's pointer and shown name, every column but the clocks. */
    private fun registryRow(id: String): Map<String, String> =
        jdbc.row(
            "SELECT name, display_name, description, coalesce(current_version::text, '') AS current_version " +
                "FROM pipelines WHERE id = '$id'",
        )

    /** One object's registry row and version rows, whole, in byte order. */
    private fun objectRows(id: String): String =
        jdbc.scalar(
            "SELECT (SELECT p::text FROM pipelines p WHERE p.id = '$id') || '#' || coalesce((SELECT string_agg(v::text, '|' " +
                "ORDER BY v.version) FROM pipeline_versions v WHERE v.pipeline_id = '$id'), '')",
        )

    /** A DRAFT row at [version], copied from release 1's body; the pointer parked on it when [pointerOnIt]. */
    private fun seedDraft(
        id: String,
        version: Int,
        pointerOnIt: Boolean,
    ) {
        jdbc.execute(
            "INSERT INTO pipeline_versions (pipeline_id, version, body_json, body_hash, status, created_by) " +
                "SELECT pipeline_id, $version, body_json, body_hash, 'DRAFT', created_by FROM pipeline_versions " +
                "WHERE pipeline_id = '$id' AND version = 1",
        )
        if (pointerOnIt) jdbc.execute("UPDATE pipelines SET current_version = $version WHERE id = '$id'")
    }

    /** The seeded draft discarded again (the pointer back to the release it parked), so no later boot check reads it. */
    private fun retireDraft(
        id: String,
        version: Int,
    ) {
        jdbc.execute("UPDATE pipelines SET current_version = 1 WHERE id = '$id'")
        jdbc.execute(
            "UPDATE pipeline_versions SET status = 'DISCARDED', discarded_at = NOW() WHERE pipeline_id = '$id' AND version = $version",
        )
    }

    /** The REAL startup check (`AuthoringStartupCheck.check`), run again on the running context's bean. */
    private fun runStartupCheck() {
        val type = Class.forName("co.datapipelines.web.config.AuthoringStartupCheck")
        val bean = context.getBean(type)
        try {
            type.getMethod("check").invoke(bean)
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    /** The pipeline's row of the inventory's `stored_releases`, read through the real route with the server key. */
    private fun inventoryRow(id: String): JsonNode {
        val request =
            HttpRequest
                .newBuilder(URI.create("http://localhost:$port/api/v1/promotion/inventory?workspace=$WORKSPACE"))
                .header(PROMOTION_HEADER, SERVER_KEY)
                .GET()
                .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        check(response.statusCode() == 200) { "inventory ${response.statusCode()}: ${response.body()}" }
        return mapper.readTree(response.body())["data"]["stored_releases"]["pipelines"].single { it["id"].asText() == id }
    }

    private fun adminSession(): String = E2eSession.jwt(JWT_SECRET, ADMIN_ID, ADMIN_EMAIL, workspace = WORKSPACE)

    /** Sends [body], asserts the refusal's code and status and that nothing was written; answers the refusal. */
    private fun assertRefused(
        body: JsonNode,
        code: String,
        status: Int,
    ): JsonNode {
        val before = fingerprint()
        val (answered, answer) = push(body)
        withClue("$code: $answer") {
            answered shouldBe status
            answer["error"]["code"].asText() shouldBe code
        }
        withClue("a refused step writes nothing: $code") { fingerprint() shouldBe before }
        return answer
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
        private const val PIPELINE_CONFLICT = "pipeline.import.version_conflict"
        private const val DEPENDENCY_NOT_RELEASED = "pipeline.release.dependency_not_released"
        private const val ACCEPTED = "auth.promotion.accepted"
        private const val RECEIVE_SERVICE = "co.datapipelines.web.pipelines.PromotionReceiveService"

        /** The members `PipelineImportService.readStepEntry` strips before the body is read (its `SERVER_FIELDS`). */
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
        private val hasher by lazy { PipelineHasher(database.jdbcUrl, database.username, database.password) }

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

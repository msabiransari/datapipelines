package co.datapipelines.integration

import ch.qos.logback.classic.Logger
import co.datapipelines.DatapipelinesApplication
import co.datapipelines.integration.E2eSession.asSession
import co.datapipelines.logcapture.capturingLogEvents
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.assertSoftly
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
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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
 * - **Round three (orders 20 to 79), §D's list at layer I.** C1: A5's every sentence (the startup refusal of a held draft
 *   by itself), the group B1, A1, B2 with its audit row and log line, its pinned-`c` conflict, its orders, free and
 *   untied objects, a target storing B1, the group sent again, the tie proven on two fresh targets, the name inside a
 *   group. C2: A10 and A12 — the three conflicts for each of the five families with their exact codes, and the holds at
 *   the writer guard. C3: the name on show, `target_changed`, the all-`unchanged` step without a pointer, #791's
 *   comparison, A18's refused audit store, A24's inventory states. C4: A26's identity under the guard and its renames.
 * - **#1234 (orders 80 to 84).** A dashboard's end-user lookup: tried only for a release absent at the first look, its pin's
 *   native refusals, the drift between the trial and the save, one step rolled back whole, the old shapes.
 *
 * Hand-made entries are built HERE: a pipeline release is a copy of the literal file's first entry with its id, name,
 * call nodes and `pins` changed; a set, a chart and a dashboard are written whole. The `pins` rows are WRITTEN from the
 * fixture's known pins; every hash is recomputed by the family's own code, reached by reflection (integration-tests may
 * name only `app`). A state no receiver route makes is a REPOSITORY FIXTURE, said beside the seed. A hold is the test's
 * own connection holding the writer guard's row, released in a `finally`; every wait is bounded at 30 s. The class
 * boots the guard's lock wait at 20 s (default 5) so a hold for two requests cannot turn into the busy refusal.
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
    fun `A17 rows 3 to 12 - each one named edit of the literal pipeline step answers its own row, nothing written`() {
        // Soft: each row's answer and its write-nothing check report; a row that fails hides no later row.
        assertSoftly { rowsThreeToTwelve() }
    }

    @Suppress("LongMethod") // one named edit per envelope v1 structural refusal, in table order
    private fun rowsThreeToTwelve() {
        // Legacy without envelope_version -> 409 sender_outdated.
        assertRow(literal(PIPELINE_FILE), SENDER_OUTDATED, 409, emptyMap())
        // envelope_version set to JSON null -> 409 sender_outdated (or invalid).
        assertRow(editV1(resign = false) { it.remove("envelope_version") }, SENDER_OUTDATED, 409, emptyMap())
        // operation_id in uppercase (UUID, not canonical lowercase text).
        assertRow(
            editV1(resign = false) { it.put("operation_id", it["operation_id"].asText().uppercase()) },
            STEP_MALFORMED,
            400,
            mapOf("reason" to "operation_id_invalid", "path" to "operation_id"),
        )
        // entries array emptied -> no_entry.
        assertRow(
            editV1 { it.putArray("entries") },
            STEP_MALFORMED,
            400,
            mapOf("reason" to "no_entry", "family" to "pipeline"),
        )
        // Undeclared pointer field on envelope -> closed-field unknown_key.
        assertRow(
            editV1(resign = false) { it.put("current_version", 2) },
            INVALID_PARAM_TYPE,
            400,
            mapOf("reason" to "unknown_key", "path" to "current_version"),
        )
        // entries[1].identity emptied -> identity_missing.
        assertRow(
            editV1 { (it["entries"][1] as ObjectNode).putArray("identity") },
            STEP_MALFORMED,
            400,
            mapOf("reason" to "identity_missing", "family" to "pipeline", "path" to "entries[1].identity"),
        )
        // entries[1].version = 0 -> version_missing.
        assertRow(
            editV1 { (it["entries"][1] as ObjectNode).put("version", 0) },
            STEP_MALFORMED,
            400,
            mapOf("reason" to "version_missing", "family" to "pipeline", "path" to "entries[1].version"),
        )
        // entries[1].pins removed -> closed-field missing.
        assertRow(
            editV1(resign = false) { (it["entries"][1] as ObjectNode).remove("pins") },
            INVALID_PARAM_TYPE,
            400,
            mapOf("reason" to "missing", "path" to "entries[1].pins"),
        )
        // entries[1].pins[0].version = 0 -> pins_invalid.
        assertRow(
            editV1 { ((it["entries"][1] as ObjectNode)["pins"][0] as ObjectNode).put("version", 0) },
            STEP_MALFORMED,
            400,
            mapOf("reason" to "pins_invalid", "family" to "pipeline", "path" to "entries[1].pins[0].version"),
        )
        // entries[1].identity replaced by another UUID (two untied objects).
        assertRow(
            editV1 { (it["entries"][1] as ObjectNode).putArray("identity").add(UUID.randomUUID().toString()) },
            STEP_MALFORMED,
            400,
            mapOf("reason" to "objects_not_tied", "family" to "pipeline"),
        )
        // Two entries swapped (version 2 before version 1 of the same identity) -> versions_not_ascending.
        assertRow(
            editV1 {
                val entries = it["entries"] as ArrayNode
                val first = entries.remove(0)
                entries.add(first)
            },
            STEP_MALFORMED,
            400,
            mapOf("reason" to "versions_not_ascending", "family" to "pipeline"),
        )
        // Tampered payload_sha256 -> payload_sha256_mismatch.
        assertRow(
            editV1(resign = false) { it.put("payload_sha256", "f".repeat(64)) },
            STEP_MALFORMED,
            400,
            mapOf("reason" to "payload_sha256_mismatch", "path" to "payload_sha256"),
        )
    }

    @Test
    @Order(2)
    fun `A17 row 13 - an empty resolved namespace answers #791's own 400 with its path, nothing written`() {
        // The edit: one `lake_references` row whose `resolved.namespace` is `[]`.
        val body =
            editV1 {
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
    fun `the old sender - a real old-style batch and a legacy level-1 body without envelope_version - answers sender_outdated, nothing written`() {
        // Soft: each body's answer and its write-nothing check report; the first body failing hides neither the second nor the tables.
        assertSoftly {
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
            val legacyLevel1 =
                literal(PIPELINE_FILE).apply {
                    (this["templates"] as ArrayNode).add(templateEntry())
                }
            assertRow(legacyLevel1, SENDER_OUTDATED, 409, emptyMap())
        }
    }

    @Test
    @Order(4)
    fun `precedence on the pair (code, reason) - legacy body without envelope_version is sender_outdated, unknown field before workspace lookup`() {
        assertSoftly {
            val legacyNowhere =
                literal(PIPELINE_FILE).apply {
                    put("workspace", "nowhere_523")
                    (this["templates"] as ArrayNode).add(templateEntry())
                }
            assertRow(legacyNowhere, SENDER_OUTDATED, 409, emptyMap())
            val unknownFieldNowhere =
                editV1(resign = false) {
                    it.put("workspace", "nowhere_523")
                    it.put("extra_arm", "bad")
                }
            assertRow(unknownFieldNowhere, INVALID_PARAM_TYPE, 400, mapOf("reason" to "unknown_key", "path" to "extra_arm"))
            val (status, answer) = push(editV1 { it.put("workspace", "nowhere_523") })
            withClue("the control reaches the workspace read: $answer") {
                status shouldBe 404
                answer["error"]?.get("code")?.asText() shouldBe "workspace.not_found"
            }
        }
    }

    @Test
    @Order(10)
    fun `the literal step - the template file, then the pipeline file as envelope v1 - lands added with the files' hashes`() {
        val auditBefore = acceptedRows()
        val template = PromotionEnvelopeV1Helper.fromLegacyStepFixture(TEMPLATE_FILE)
        val (templateStatus, templateAnswer) = push(template)
        withClue("the template step: $templateAnswer") { templateStatus shouldBe 200 }
        val templateRow = templateAnswer["data"]["objects"].single()
        templateAnswer["data"]["family"].asText() shouldBe "template"
        templateRow["identity"][0].asText() shouldBe templateName()
        templateRow["object_created"].asBoolean() shouldBe true
        outcomes(templateRow) shouldBe listOf(1 to "added")
        jdbc.scalar(
            "SELECT tv.body_hash FROM template_versions tv JOIN templates t ON t.id = tv.template_id " +
                "WHERE t.name = '${templateName()}' AND tv.version = 1",
        ) shouldBe template["entries"][0]["body_hash"].asText()
        jdbc.scalar("SELECT current_version::text FROM templates WHERE name = '${templateName()}'") shouldBe "1"

        val pipeline = PromotionEnvelopeV1Helper.fromLegacyStepFixture(PIPELINE_FILE)
        lastLiteralPipelinePush = pipeline
        val (pipelineStatus, pipelineAnswer) = push(pipeline)
        withClue("the pipeline step: $pipelineAnswer") { pipelineStatus shouldBe 200 }
        val pipelineRow = pipelineAnswer["data"]["objects"].single()
        pipelineAnswer["data"]["family"].asText() shouldBe "pipeline"
        pipelineRow["identity"][0].asText() shouldBe pipeline["entries"][0]["identity"][0].asText()
        pipelineRow["object_created"].asBoolean() shouldBe true
        outcomes(pipelineRow) shouldBe listOf(1 to "added", 2 to "added")
        pointerOf(pipeline["entries"][0]["identity"][0].asText()) shouldBe "2"
        for (index in 0..1) {
            val sent = pipeline["entries"][index]
            val payload = sent["payload"]
            val version = sent["version"].asInt()
            val sentAt = Instant.parse(payload["released_at"].asText())
            val stored =
                jdbc.row(
                    "SELECT body_hash, (released_at = '$sentAt'::timestamptz)::text AS same_instant, " +
                        "(released_at IS NOT NULL AND caller_output_json IS NOT NULL)::text AS both_set, " +
                        "caller_output_json::text AS caller_output " +
                        "FROM pipeline_versions WHERE pipeline_id = '${sent["identity"][0].asText()}' AND version = $version",
                )
            withClue("pipeline release $version") {
                stored.getValue("body_hash") shouldBe sent["body_hash"].asText()
                stored.getValue("both_set") shouldBe "true"
                stored.getValue("same_instant") shouldBe "true"
                mapper.readTree(stored.getValue("caller_output")) shouldBe payload["caller_output"]
            }
        }
        withClue("one accepted audit row per step") { acceptedRows() shouldBe auditBefore + 2 }
    }

    @Test
    @Order(11)
    fun `the step sent AGAIN - exact replay writes no second audit row and new operation answers unchanged with one audit`() {
        val before = versionTables()
        val auditBefore = acceptedRows()
        // Exact replay (same operation_id + step_id + bytes): replays durable receipt, 0 new audit rows.
        val exactPush = checkNotNull(lastLiteralPipelinePush) { "Order 10 must run first" }
        val (exactStatus, exactAnswer) = push(exactPush)
        withClue("the exact replay: $exactAnswer") { exactStatus shouldBe 200 }
        val exactRow = exactAnswer["data"]["objects"].single()
        exactRow["object_created"].asBoolean() shouldBe true
        outcomes(exactRow) shouldBe listOf(1 to "added", 2 to "added")
        withClue("exact replay writes NO second accepted audit row") { acceptedRows() shouldBe auditBefore }
        withClue("the version and object tables are byte-equal") { versionTables() shouldBe before }

        // New operation carrying unchanged content: answers unchanged and writes 1 new accepted audit row.
        val newOp = PromotionEnvelopeV1Helper.fromLegacyStepFixture(PIPELINE_FILE)
        val (status, answer) = push(newOp)
        withClue("the new operation with unchanged content: $answer") { status shouldBe 200 }
        val row = answer["data"]["objects"].single()
        row["object_created"].asBoolean() shouldBe false
        outcomes(row) shouldBe listOf(1 to "unchanged", 2 to "unchanged")
        withClue("exactly ONE more accepted audit row for the new operation") { acceptedRows() shouldBe auditBefore + 1 }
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
        outcomes(row) shouldBe listOf(1 to "added", 2 to "added", 3 to "added")
        pointerOf(id) shouldBe "3"

        val registryBefore = registryRow(id)
        val (again, served) = push(step(rel(id, name, 4)))
        withClue("release 4 of a served object: $served") { again shouldBe 200 }
        val servedRow = served["data"]["objects"].single()
        servedRow["object_created"].asBoolean() shouldBe false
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
            withClue("the inventory word for a draft pointer") {
                inventoryBefore["pointer_state"].asText() shouldBe "draft"
                inventoryBefore["current_version"].isNull shouldBe true
            }
            val (status, answer) = push(step(rel(id, "test/r3a5_parked_new", 3)))
            withClue("a newer release under another name: $answer") { status shouldBe 200 }
            val row = answer["data"]["objects"].single()
            row["object_created"].asBoolean() shouldBe false
            outcomes(row) shouldBe listOf(3 to "added")
            versionStatus(id, 3) shouldBe "RELEASED"
            withClue("the stored pointer and the shown name are byte-equal") { registryRow(id) shouldBe registryBefore }
            withClue("the inventory row keeps its pointer word and name") {
                val after = inventoryRow(id)
                after["pointer_state"] shouldBe inventoryBefore["pointer_state"]
                after["current_version"].isNull shouldBe true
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
        outcomes(row) shouldBe listOf(2 to "added")
        registryRow(id).getValue("name") shouldBe "test/r3a5_nopointer_new"
        pointerOf(id) shouldBe "2"
    }

    /**
     * A5 / #1291 closed-field codec: an undeclared pointer field (`current_version`) on the envelope OR inside
     * the release payload is rejected before persistence, leaving the pointer row byte-equal; then the clean release
     * lands while keeping the pointer on 2.
     */
    @Test
    @Order(24)
    fun `A5 - a hand-made step carrying undeclared current_version 3 is refused closed-field, then clean 3 lands keeping pointer 2`() {
        ensureTemplate()
        val id = newId()
        val name = "test/r6a5_member"
        push(step(rel(id, name, 1), rel(id, name, 2))).first shouldBe 200
        withClue("the start: the object serves 2") { pointerOf(id) shouldBe "2" }
        val before = registryRow(id)

        val onEnvelope = step(rel(id, name, 3)).put("current_version", 3)
        assertRow(onEnvelope, INVALID_PARAM_TYPE, 400, mapOf("reason" to "unknown_key", "path" to "current_version"))

        val threeWithPointer = rel(id, name, 3).also { it.entry.put("current_version", 3) }
        assertRow(
            step(threeWithPointer),
            STEP_MALFORMED,
            400,
            mapOf("reason" to "entry_invalid", "family" to "pipeline", "path" to "entries[0].payload"),
        )
        registryRow(id) shouldBe before

        val (status, answer) = push(step(rel(id, name, 3)))
        withClue("the clean step: $answer") { status shouldBe 200 }
        withClue("the pointer row is byte-equal: no step moves an existing pointer") { registryRow(id) shouldBe before }
        val row = answer["data"]["objects"].single()
        outcomes(row) shouldBe listOf(3 to "added")
        versionStatus(id, 3) shouldBe "RELEASED"
    }

    // ---- C1: the group (A7, A17) ----------------------------------------------------------------------------

    @Test
    @Order(25)
    fun `A7 A17 - the group B1, A1, B2 on an empty target - one step, B then A, one audit row, one log line`() {
        ensureTemplate()
        val group = Group("test/r3g_save")
        val auditBefore = acceptedRows()
        lateinit var answer: JsonNode
        val groupPush = step(group.b1, group.a1, group.b2)
        val events =
            capturingLogEvents(LoggerFactory.getLogger(RECEIVE_SERVICE) as Logger) {
                val (status, body) = push(groupPush)
                answer = body
                withClue("the group: $body") { status shouldBe 200 }
            }
        val rows = answer["data"]["objects"]
        rows.map { it["identity"][0].asText() } shouldBe listOf(group.b, group.a)
        outcomes(rows[0]) shouldBe listOf(1 to "added", 2 to "added")
        outcomes(rows[1]) shouldBe listOf(1 to "added")
        rows.map { it["object_created"].asBoolean() } shouldBe listOf(true, true)
        pointerOf(group.b) shouldBe "2"
        pointerOf(group.a) shouldBe "1"
        withClue("ONE accepted audit row") { acceptedRows() shouldBe auditBefore + 1 }
        val audited = jdbc.scalar("SELECT details_json::text FROM audit_log WHERE event = '$ACCEPTED' ORDER BY id DESC LIMIT 1")
        mapper.readTree(audited)["objects"].map { it["identity"][0].asText() } shouldBe listOf(group.b, group.a)
        val lines = events.map { it.formattedMessage }.filter { it.startsWith("event=$ACCEPTED ") }
        withClue("ONE log line of the event: $lines") { lines.size shouldBe 1 }
        lines.single() shouldContain " operation_id=${groupPush["operation_id"].asText()} "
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
            mapOf("reason" to "versions_not_ascending", "family" to "pipeline"),
        )
        listOf(group.a, group.b).filter(::stored) shouldBe emptyList()
    }

    @Test
    @Order(28)
    fun `A17 - two free pipelines, the tying pin out of A1's pins alone, then out of its body too - row 11 each`() {
        ensureTemplate()
        val notTied = mapOf("reason" to "objects_not_tied", "family" to "pipeline")
        // Two pipelines that do not pin each other, in one step.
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
    fun `A7 - a target that stores B1 - A1 and B2 in one step is row 11, and as two steps, A then B, 200 twice`() {
        ensureTemplate()
        val group = Group("test/r3g_storesb1")
        push(step(group.b1)).first shouldBe 200
        // A1's pin names B1, which this step does not carry: the tie of the step is A to nothing.
        assertRow(step(group.a1, group.b2), STEP_MALFORMED, 400, mapOf("reason" to "objects_not_tied", "family" to "pipeline"))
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
        rows.map { it["identity"][0].asText() } shouldBe listOf(group.b, group.a)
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

    // ---- C2: A10 -------------------------------------------------------------------------------------------

    @Test
    @Order(40)
    fun `A10 - a step of 3, 4 and 5 where 5 refuses late - the refusal is 5's, and 3 is not stored`() {
        ensureTemplate()
        val id = newId()
        val name = "test/r3a10_late"
        push(step(rel(id, name, 1), rel(id, name, 2))).first shouldBe 200
        // 3 and 4 ABSENT and valid; 5 ABSENT and its import validation refuses: it pins a pipeline this server lacks.
        val nowhere = Call("test/r3a10_nowhere", 1, newId(), NO_SUCH_HASH)
        val before = objectRows(id)
        val auditBefore = acceptedRows()
        // Soft: the helper's whole-database check and this case's own rows are each reported, neither hides the other.
        assertSoftly {
            val late = step(rel(id, name, 3), rel(id, name, 4), rel(id, name, 5, calls = listOf(nowhere)))
            val refusal = assertRefused(late, DEPENDENCY_NOT_RELEASED, 409)
            withClue("the refusal is 5's") { refusal["error"]["details"]["pinned_by"]["version"].asInt() shouldBe 5 }
            withClue(
                "3 and 4 are NOT stored; the version rows, the index row and the pointer are byte-equal",
            ) { objectRows(id) shouldBe before }
            acceptedRows() shouldBe auditBefore
        }
    }

    @Test
    @Order(41)
    fun `A10 - a DISCARDED 4 - the conflict at the first look wins over a failing check of 3`() {
        ensureTemplate()
        // The control: release 3's check fails on this deployment when 3 is checked at all.
        val control = rel(newId(), "test/r3a10_check_control", 1, checks = listOf(failingCheck()))
        assertRefused(step(control), CHECK_FAILED, 409)
        val id = newId()
        val name = "test/r3a10_discarded4"
        push(step(rel(id, name, 1), rel(id, name, 2))).first shouldBe 200
        push(step(rel(id, name, 4))).first shouldBe 200
        // REPOSITORY FIXTURE: no discard route on a receiver with authoring off — release 4 DISCARDED by SQL.
        setStatus(Fam.PIPELINE, id, 4, "DISCARDED")
        val refusal =
            assertRefused(
                step(rel(id, name, 3, checks = listOf(failingCheck())), rel(id, name, 4), rel(id, name, 5)),
                PIPELINE_CONFLICT,
                409,
            )
        withClue("the conflict is 4's: $refusal") { refusal.toString() shouldContain "DISCARDED" }
        pointerOf(id) shouldBe "2"
    }

    // ---- C2: A12, the three conflicts per family --------------------------------------------------------------

    @Test
    @Order(42)
    fun `A12 - a release with a real check lands, the check would now fail, the identical step answers unchanged`() {
        ensureTemplate()
        checkRows(1)
        val id = newId()
        val release = rel(id, "test/r3a12_checked", 1, checks = listOf(rowsCheck()))
        val (landed, first) = push(step(release))
        withClue("the check passes while the table holds one row: $first") { landed shouldBe 200 }
        checkRows(0)
        // The control: the same check now fails on an ABSENT release.
        assertRefused(step(rel(newId(), "test/r3a12_checked_control", 1, checks = listOf(rowsCheck()))), CHECK_FAILED, 409)
        val before = versionTables()
        val auditBefore = acceptedRows()
        val (status, answer) = push(step(release))
        withClue("the identical step: $answer") { status shouldBe 200 }
        outcomes(answer["data"]["objects"].single()) shouldBe listOf(1 to "unchanged")
        withClue("no new version row") { versionTables() shouldBe before }
        acceptedRows() shouldBe auditBefore + 1
    }

    @Test
    @Order(43)
    fun `A12 - templates - a DRAFT row, a DISCARDED row and another hash each answer template_version_conflict`() {
        assertThreeConflicts(Fam.TEMPLATE)
    }

    @Test
    @Order(44)
    fun `A12 - parameter sets - a DRAFT row, a DISCARDED row and another hash each answer parameter_version_conflict`() {
        assertThreeConflicts(Fam.SET)
    }

    @Test
    @Order(45)
    fun `A12 - pipelines - the three conflicts answer pipeline_import_version_conflict, also when the release's check would fail`() {
        assertThreeConflicts(Fam.PIPELINE)
        assertThreeConflicts(Fam.PIPELINE, failingChecks = true)
    }

    @Test
    @Order(46)
    fun `A12 - visualizations - a DRAFT row, a DISCARDED row and another hash each answer visualization_version_conflict`() {
        assertThreeConflicts(Fam.CHART)
    }

    @Test
    @Order(47)
    fun `A12 - dashboards - a DRAFT row, a DISCARDED row and another hash each answer dashboard_version_conflict`() {
        assertThreeConflicts(Fam.DASHBOARD)
    }

    // ---- C2: A12, the holds ---------------------------------------------------------------------------------

    @Test
    @Order(48)
    fun `A12 - two steps for one absent release held after their checks and released together - one added, one unchanged`() {
        ensureTemplate()
        val id = newId()
        val body = step(rel(id, "test/r3a12_twice", 1))
        val auditBefore = acceptedRows()
        val answers = withGuardHeld(listOf(body, resignWithNewOp(body))) {}
        answers.forEach { (status, answer) -> withClue("both answer 200: $answer") { status shouldBe 200 } }
        val rows = answers.map { it.second["data"]["objects"].single() }
        rows.flatMap { outcomes(it) }.map { it.second }.sorted() shouldBe listOf("added", "unchanged")
        withClue("object_created true in exactly one") { rows.count { it["object_created"].asBoolean() } shouldBe 1 }
        jdbc.scalar("SELECT count(*)::text FROM pipeline_versions WHERE pipeline_id = '$id'") shouldBe "1"
        acceptedRows() shouldBe auditBefore + 2
    }

    @Test
    @Order(49)
    fun `A12 - a row for 4 planted between the looks - the native conflict, and 3 is not stored`() {
        ensureTemplate()
        val id = newId()
        val name = "test/r3a12_planted"
        push(step(rel(id, name, 1), rel(id, name, 2))).first shouldBe 200
        val before = objectRows(id)
        val other = rel(id, name, 4, salt = "the planted row's other content")
        val answers =
            withGuardHeld(listOf(step(rel(id, name, 3), rel(id, name, 4)))) {
                // The plant: a RELEASED row for 4 with another hash, written while the step waits at the writer guard.
                jdbc.execute(
                    "INSERT INTO pipeline_versions " +
                        "(pipeline_id, version, body_json, body_hash, status, created_by, released_by, released_at) " +
                        "SELECT pipeline_id, 4, body_json, '${other.entry["body_hash"].asText()}', 'RELEASED', " +
                        "created_by, created_by, NOW() FROM pipeline_versions WHERE pipeline_id = '$id' AND version = 1",
                )
            }
        val (status, answer) = answers.single()
        withClue("the native conflict at the second look: $answer") {
            status shouldBe 409
            answer["error"]["code"].asText() shouldBe PIPELINE_CONFLICT
        }
        withClue("3 is not stored") { versionNumbers(id) shouldBe listOf(1, 2, 4) }
        withClue("rows 1 and 2 as before") { objectRows(id).startsWith(before.substringBefore("#")) shouldBe true }
    }

    @Test
    @Order(50)
    fun `A12 - a release discarded between the looks is the native conflict, its object purged is target_changed - nothing saved`() {
        ensureTemplate()
        val discarded = newId()
        val name = "test/r3a12_discard_between"
        push(step(rel(discarded, name, 1))).first shouldBe 200
        val (status, answer) =
            withGuardHeld(listOf(step(rel(discarded, name, 1), rel(discarded, name, 2)))) {
                setStatus(Fam.PIPELINE, discarded, 1, "DISCARDED")
            }.single()
        withClue("discarded between the looks: $answer") {
            status shouldBe 409
            answer["error"]["code"].asText() shouldBe PIPELINE_CONFLICT
        }
        versionNumbers(discarded) shouldBe listOf(1)

        val purged = newId()
        val purgedName = "test/r3a12_purge_between"
        push(step(rel(purged, purgedName, 1))).first shouldBe 200
        val auditBefore = acceptedRows()
        val (purgeStatus, purgeAnswer) =
            withGuardHeld(listOf(step(rel(purged, purgedName, 1), rel(purged, purgedName, 2)))) {
                // REPOSITORY FIXTURE: the object purged (its rows deleted) while the step waits at the guard.
                jdbc.execute("DELETE FROM pipelines WHERE id = '$purged'")
            }.single()
        withClue("purged between the looks: $purgeAnswer") {
            purgeStatus shouldBe 409
            purgeAnswer["error"]["code"].asText() shouldBe TARGET_CHANGED
        }
        stored(purged) shouldBe false
        acceptedRows() shouldBe auditBefore
    }

    @Test
    @Order(51)
    fun `A12 - two first imports of one SET id named alpha and beta, held and released together - one saved, one refused`() {
        assertNameRace(Fam.SET)
    }

    @Test
    @Order(52)
    fun `A12 - two first imports of one CHART id named alpha and beta, held and released together - one saved, one refused`() {
        assertNameRace(Fam.CHART)
    }

    @Test
    @Order(53)
    fun `A12 - two first imports of one DASHBOARD id named alpha and beta, held and released together - one saved, one refused`() {
        assertNameRace(Fam.DASHBOARD)
    }

    // ---- C3: the name on show, target_changed, the pointerless all-unchanged step -----------------------------

    @Test
    @Order(60)
    fun `the name on show - a release named as another pipeline is duplicate_name, stored pointerless or not stored`() {
        ensureTemplate()
        val holder = rel(newId(), "test/r3c3_taken", 1)
        push(step(holder)).first shouldBe 200
        val pointerless = newId()
        push(step(rel(pointerless, "test/r3c3_pointerless", 1))).first shouldBe 200
        // REPOSITORY FIXTURE: a stored pipeline without a pointer — no route makes it.
        jdbc.execute("UPDATE pipelines SET current_version = NULL WHERE id = '$pointerless'")
        val holderBefore = objectRows(holder.id)
        val stored = assertRefused(step(rel(pointerless, holder.name, 2)), DUPLICATE_NAME, 409)
        withClue("the refusal names the name: $stored") { stored["error"].toString() shouldContain holder.name }
        val unstored = newId()
        val fresh = assertRefused(step(rel(unstored, holder.name, 1)), DUPLICATE_NAME, 409)
        withClue("the refusal names the name: $fresh") { fresh["error"].toString() shouldContain holder.name }
        stored(unstored) shouldBe false
        objectRows(holder.id) shouldBe holderBefore
        registryRow(pointerless).getValue("name") shouldBe "test/r3c3_pointerless"
    }

    @Test
    @Order(61)
    fun `the name on show - an unstored pipeline sent as old then new - saved when new is free, refused when new is held`() {
        ensureTemplate()
        val holdsOld = rel(newId(), "test/r3c3_ctl_old", 1)
        push(step(holdsOld)).first shouldBe 200
        val holderBefore = objectRows(holdsOld.id)
        val id = newId()
        val one = rel(id, holdsOld.name, 1)
        val two = rel(id, "test/r3c3_ctl_new", 2)
        val (status, answer) = push(step(one, two))
        withClue("old held elsewhere, new free: $answer") { status shouldBe 200 }
        jdbc
            .rows(
                "SELECT body_hash FROM pipeline_versions WHERE pipeline_id = '$id' ORDER BY version",
            ).map { it.getValue("body_hash") } shouldBe
            listOf(one.entry["body_hash"].asText(), two.entry["body_hash"].asText())
        registryRow(id).getValue("name") shouldBe "test/r3c3_ctl_new"
        pointerOf(id) shouldBe "2"
        withClue("the other pipeline still holds old, its rows byte-equal") { objectRows(holdsOld.id) shouldBe holderBefore }

        val holdsNew = rel(newId(), "test/r3c3_ctl_new_held", 1)
        push(step(holdsNew)).first shouldBe 200
        val refusedId = newId()
        val refusal = assertRefused(step(rel(refusedId, "test/r3c3_ctl_old2", 1), rel(refusedId, holdsNew.name, 2)), DUPLICATE_NAME, 409)
        withClue("the refusal names new: $refusal") { refusal["error"].toString() shouldContain holdsNew.name }
        stored(refusedId) shouldBe false
    }

    @Test
    @Order(62)
    fun `target_changed - a duplicate purged under the hold beside a release whose pin the target lacks - not the missing dependency`() {
        ensureTemplate()
        val id = newId()
        val name = "test/r3c3_changed"
        push(step(rel(id, name, 1))).first shouldBe 200
        val nowhere = Call("test/r3c3_nowhere", 1, newId(), NO_SUCH_HASH)
        val auditBefore = acceptedRows()
        val (status, answer) =
            withGuardHeld(listOf(step(rel(id, name, 1), rel(id, name, 2, calls = listOf(nowhere))))) {
                // REPOSITORY FIXTURE: the object purged while the step waits at the writer guard.
                jdbc.execute("DELETE FROM pipelines WHERE id = '$id'")
            }.single()
        withClue("the answer is target_changed: $answer") {
            status shouldBe 409
            answer["error"]["code"].asText() shouldBe TARGET_CHANGED
        }
        // r8 D44: the details the code's row names - the object (family, id) and the release that was gone.
        withClue("target_changed names the object and the release that was gone: $answer") {
            answer["error"]["details"]["object"]["family"].asText() shouldBe "pipeline"
            answer["error"]["details"]["object"]["id"].asText() shouldBe id
            answer["error"]["details"]["version"].asInt() shouldBe 1
        }
        withClue("no row was written") { stored(id) shouldBe false }
        acceptedRows() shouldBe auditBefore
    }

    @Test
    @Order(63)
    fun `an all-unchanged step for an object without a pointer - no pointer, serving_version null, one audit row`() {
        ensureTemplate()
        val id = newId()
        val release = rel(id, "test/r3c3_unchanged_nopointer", 1)
        push(step(release)).first shouldBe 200
        // REPOSITORY FIXTURE: the pointer cleared — a stored object without a pointer.
        jdbc.execute("UPDATE pipelines SET current_version = NULL WHERE id = '$id'")
        val auditBefore = acceptedRows()
        val (status, answer) = push(step(release))
        withClue("the all-unchanged step: $answer") { status shouldBe 200 }
        val row = answer["data"]["objects"].single()
        outcomes(row) shouldBe listOf(1 to "unchanged")
        pointerOf(id) shouldBe ""
        acceptedRows() shouldBe auditBefore + 1
    }

    // ---- C3: #791 inherited, A18, A24 -----------------------------------------------------------------------

    @Test
    @Order(64)
    fun `#791 inherited - a step with lake_references reaches the comparison, and two landing steps write two audit rows`() {
        ensureTemplate()
        val child = rel(newId(), "test/r3c3_lake_child", 1)
        val parent = rel(newId(), "test/r3c3_lake_parent", 1, calls = listOf(child.call()))
        val auditBefore = lastAuditId()
        listOf(child, parent).forEach { release ->
            val body =
                step(release).apply {
                    // One sender row for the release's read node: a position this target resolves to no lake table.
                    putArray("lake_references").addObject().apply {
                        put("family", "pipeline")
                        put("name", release.name)
                        put("version", 1)
                        put("node_id", "read")
                        put("datasource", DATASOURCE)
                        putObject("written").putNull("catalog").putNull("schema").put("table", "t")
                        putObject("resolved").put("table", "t").putArray("namespace").add("main")
                    }
                    PromotionEnvelopeV1Helper.signStep(this)
                }
            val (status, answer) = push(body)
            withClue("the step of ${release.name}: $answer") { status shouldBe 200 }
            withClue("it reached the comparison") {
                answer["data"]["lake_warnings"] shouldBe mapper.readTree("""{"compared":true,"total":0,"rows":[]}""")
            }
        }
        val audits =
            jdbc
                .rows("SELECT details_json::text AS d FROM audit_log WHERE event = '$ACCEPTED' AND id > $auditBefore ORDER BY id")
                .map { mapper.readTree(it.getValue("d")) }
        withClue("two accepted audit rows, one per landing step") { audits.size shouldBe 2 }
        audits.zip(listOf(child, parent)).forEach { (audit, release) ->
            withClue("the audit row of ${release.name}: $audit") {
                audit["objects"].single()["identity"][0].asText() shouldBe release.id
                audit["lake_compared"].asBoolean() shouldBe true
                audit["lake_warnings"].asInt() shouldBe 0
            }
        }
    }

    @Test
    @Order(65)
    fun `A18 - the audit insert fails after the import work - the server's error, rows as before, then the same step commits once`() {
        ensureTemplate()
        val id = newId()
        val name = "test/r3c3_audit"
        push(step(rel(id, name, 1))).first shouldBe 200
        val body = step(rel(id, name, 1), rel(id, name, 2), rel(id, name, 3))
        val before = fingerprint()
        val auditBefore = acceptedRows()
        // REPOSITORY FIXTURE: the audit store made to refuse the accepted row — a trigger of the test's own, dropped in
        // the finally. It fires at (7), after every import of the step.
        jdbc.execute(AUDIT_REFUSAL_FUNCTION)
        jdbc.execute("CREATE TRIGGER r3_audit_refusal BEFORE INSERT ON audit_log FOR EACH ROW EXECUTE FUNCTION r3_refuse_accepted()")
        val (status, answer) =
            try {
                push(body)
            } finally {
                jdbc.execute("DROP TRIGGER IF EXISTS r3_audit_refusal ON audit_log")
            }
        // Soft: the answer, the rows and the audit count each report; an audit written after the commit is seen as the
        // stored versions it leaves, not only as a 200 where the server's error is expected.
        assertSoftly {
            withClue("the server's error: $answer") {
                status shouldBe 500
                answer["error"]?.get("details")?.get("reason")?.asText() shouldBe "internal_error"
            }
            withClue("the pointer and the version rows are as before the step, no accepted row") { fingerprint() shouldBe before }
            acceptedRows() shouldBe auditBefore
            val (again, saved) = push(body)
            withClue("the same step with the audit store back: $saved") { again shouldBe 200 }
            withClue("the same step's outcomes: $saved") {
                saved["data"]?.get("objects")?.map(::outcomes) shouldBe listOf(listOf(1 to "unchanged", 2 to "added", 3 to "added"))
            }
            withClue("exactly ONE accepted row, with this step's operation_id") {
                acceptedRows() shouldBe auditBefore + 1
                jdbc.scalar("SELECT details_json->>'operation_id' FROM audit_log WHERE event = '$ACCEPTED' ORDER BY id DESC LIMIT 1") shouldBe
                    body["operation_id"].asText()
            }
        }
    }

    @Test
    @Order(66)
    fun `A24 - the three inventory states from real stored states, no draft number or hash in the bytes, the startup refusal by itself`() {
        ensureTemplate()
        val served = newId()
        val parked = newId()
        val pointerless = newId()
        val draftOnly = newId()
        push(step(rel(served, "test/r3a24_served", 1), rel(served, "test/r3a24_served", 2))).first shouldBe 200
        push(step(rel(parked, "test/r3a24_parked", 1))).first shouldBe 200
        push(step(rel(pointerless, "test/r3a24_pointerless", 1))).first shouldBe 200
        // REPOSITORY FIXTURES: a draft pointer (a DRAFT 2 with a hash of its own, the pointer parked on it), a stored
        // object without a pointer, and an object whose only row is a DRAFT — states a receiver's routes never make.
        val draftHash = "r3-draft-hash-${UUID.randomUUID()}"
        seedDraft(parked, 2, pointerOnIt = true, hash = draftHash)
        jdbc.execute("UPDATE pipelines SET current_version = NULL WHERE id = '$pointerless'")
        seedDraftOnly(draftOnly, "test/r3a24_draft_only", draftHash)
        try {
            val document = inventoryDocument()
            val rows = document["data"]["families"]["pipeline"]["stored_releases"]

            fun row(id: String) = rows.filter { it["identity"][0].asText() == id }.maxBy { it["version"].asInt() }
            // Soft: the envelope v1 stored-release clues each report.
            assertSoftly { inventoryStates(document, rows, ::row, served, parked, pointerless, draftOnly, draftHash) }
        } finally {
            retireDraft(parked, 2)
            jdbc.execute("DELETE FROM pipelines WHERE id = '$draftOnly'")
        }
        withClue("with the drafts retired the check passes: the refusal was theirs") { runStartupCheck() }
    }

    /** A24's clues over one envelope v1 inventory document: `families.pipeline.stored_releases`, then the startup check. */
    @Suppress("LongParameterList") // the four objects of the case and the draft's hash, each read by its own clue
    private fun inventoryStates(
        document: JsonNode,
        rows: JsonNode,
        row: (String) -> JsonNode,
        served: String,
        parked: String,
        pointerless: String,
        draftOnly: String,
        draftHash: String,
    ) {
        withClue("a served release") {
            listOf(row(served)["pointer_state"].asText(), row(served)["current_version"].asInt(), row(served)["version"].asInt()) shouldBe
                listOf("released", 2, 2)
        }
        withClue("a draft pointer: newest RELEASE is 1, pointer_state is draft, current_version is null") {
            row(parked)["pointer_state"].asText() shouldBe "draft"
            row(parked)["current_version"].isNull shouldBe true
            row(parked)["version"].asInt() shouldBe 1
        }
        withClue("a stored object without a pointer") {
            row(pointerless)["pointer_state"].asText() shouldBe "none"
            row(pointerless)["current_version"].isNull shouldBe true
        }
        withClue("an object with no release has no row") { rows.none { it["identity"][0].asText() == draftOnly } shouldBe true }
        withClue("no draft hash anywhere in the bytes") { document.toString().contains(draftHash) shouldBe false }
        withClue("the startup check refuses the held drafts, by itself") {
            val refusal = shouldThrow<IllegalStateException> { runStartupCheck() }
            refusal.message shouldContain "pipeline: test/r3a24_parked"
        }
    }

    // ---- C4: A26, identity under the guard -------------------------------------------------------------------

    @Test
    @Order(70)
    fun `A26 - a parent pins the child but another pipeline now owns its name - refused naming both, then saved with that id`() {
        ensureTemplate()
        val child = rel(newId(), "test/r3a26_child", 1)
        push(step(child)).first shouldBe 200
        val parent = rel(newId(), "test/r3a26_parent", 1, calls = listOf(child.call()))
        // REPOSITORY FIXTURE: the child's name moved to ANOTHER pipeline id holding a RELEASED version of the same
        // number — the child renamed by SQL, then the other one landed under the freed name by a step.
        jdbc.execute("UPDATE pipelines SET name = 'test/r3a26_child_moved' WHERE id = '${child.id}'")
        val owner = rel(newId(), child.name, 1, salt = "the other owner")
        push(step(owner)).first shouldBe 200
        val auditBefore = acceptedRows()
        val refusal = assertRefused(step(parent), PIN_IDENTITY_MISMATCH, 409)
        withClue("the refusal names both ids: $refusal") {
            refusal["error"]["details"]["expected_id"].asText() shouldBe child.id
            refusal["error"]["details"]["found_id"].asText() shouldBe owner.id
        }
        stored(parent.id) shouldBe false
        acceptedRows() shouldBe auditBefore
        // The same fixture with the intended id: the parent pins the pipeline that owns the name here.
        val intended = rel(parent.id, parent.name, 1, calls = listOf(owner.call()))
        val (status, answer) = push(step(intended))
        withClue("the intended id is saved: $answer") { status shouldBe 200 }
    }

    @Test
    @Order(71)
    fun `A26 - a parent with two children whose second pins row names another id - refused whole`() {
        ensureTemplate()
        val first = rel(newId(), "test/r3a26_two_first", 1)
        val second = rel(newId(), "test/r3a26_two_second", 1)
        val stranger = rel(newId(), "test/r3a26_two_stranger", 1)
        push(step(first)).first shouldBe 200
        push(step(second)).first shouldBe 200
        push(step(stranger)).first shouldBe 200
        val parent = rel(newId(), "test/r3a26_two_parent", 1, calls = listOf(first.call(), second.call()))
        parent.pinRow(second.name).put("id", stranger.id)
        assertRefused(step(parent), PIN_IDENTITY_MISMATCH, 409)
        stored(parent.id) shouldBe false
    }

    @Test
    @Order(72)
    fun `A26 - a dashboard whose pins row for its source, then for its chart, names another id - refused, nothing saved`() {
        ensureTemplate()
        val board = storedBoard("test/r3a26_board_ids")
        val stranger = storedBoard("test/r3a26_board_stranger")
        for (pinned in listOf("pipeline", "visualization")) {
            val dashboard = entryOf(Fam.DASHBOARD, newId(), "test/r3a26_board_ids_$pinned", 1, board = board)
            val row = dashboard["pins"].single { it["family"].asText() == pinned } as ObjectNode
            row.put("id", if (pinned == "pipeline") stranger.source.id else stranger.chart["id"].asText())
            assertRefused(stepOf(Fam.DASHBOARD, dashboard), PIN_IDENTITY_MISMATCH, 409)
            jdbc.scalar("SELECT count(*)::text FROM dashboards WHERE id = '${dashboard["id"].asText()}'") shouldBe "0"
        }
    }

    @Test
    @Order(73)
    fun `A26 - a child release below T whose content differs on the target - pipeline_import_version_conflict, the parent not saved`() {
        ensureTemplate()
        val childId = newId()
        val childName = "test/r3a26_below_t"
        push(step(rel(childId, childName, 1), rel(childId, childName, 2))).first shouldBe 200
        // The source's child at 1 has other content than the target's 1 (T is 2 on both sides).
        val sourceChild = rel(childId, childName, 1, salt = "the source's content")
        val parent = rel(newId(), "test/r3a26_below_t_parent", 1, calls = listOf(sourceChild.call()))
        assertRefused(step(parent), PIPELINE_CONFLICT, 409)
        stored(parent.id) shouldBe false
    }

    @Test
    @Order(74)
    fun `A26 - a dashboard pinning chart 2 while both servers store chart 5 and differ at 2 - visualization_version_conflict`() {
        ensureTemplate()
        val board = storedBoard("test/r3a26_chart5")
        val chartId = board.chart["id"].asText()
        val chartName = board.chart["name"].asText()
        val stored = (2..5).map { entryOf(Fam.CHART, chartId, chartName, it, salt = "v$it") }
        stored.forEach { push(stepOf(Fam.CHART, it)).first shouldBe 200 }
        val sourceChart2 = entryOf(Fam.CHART, chartId, chartName, 2, salt = "the source's 2")
        val dashboard = entryOf(Fam.DASHBOARD, newId(), "test/r3a26_chart5_board", 1, board = Board(board.source, sourceChart2))
        val refusal = assertRefused(stepOf(Fam.DASHBOARD, dashboard), "visualization.version.conflict", 409)
        withClue("the conflict is the chart's at 2: $refusal") { refusal["error"]["details"]["version"].asInt() shouldBe 2 }
    }

    @Test
    @Order(75)
    fun `A26 - a dashboard's pinned set release differs, and a chart's pinned template release differs - each family's own conflict`() {
        ensureTemplate()
        val set = Stored(Fam.SET, "test/r3a26_pinned_set")
        val sourceSet = entryOf(Fam.SET, set.id, set.name, 1, salt = "the source's set")
        val board = storedBoard("test/r3a26_pinned_set_board")
        val dashboard =
            entryOf(Fam.DASHBOARD, newId(), "test/r3a26_pinned_set_dashboard", 1, board = board).apply {
                putObject("parameter_set").put("name", set.name).put("version", 1)
                (this["pins"] as ArrayNode)
                    .addObject()
                    .put("family", "parameter_set")
                    .put("key", set.name)
                    .put("version", 1)
                    .put("id", set.id)
                    .put("body_hash", sourceSet["body_hash"].asText())
                put("body_hash", artifactHash(Fam.DASHBOARD, this))
            }
        assertRefused(stepOf(Fam.DASHBOARD, dashboard), "parameter.version.conflict", 409)

        // The chart pins the literal template at 1 with the hash of other content than this server stores.
        val otherTemplate = templateRelease(templateName(), 1, "the source's template")
        val chart =
            entryOf(Fam.CHART, newId(), "test/r3a26_pinned_template_chart", 1).apply {
                putObject("transform").apply {
                    putObject("template").put("name", templateName()).put("version", 1)
                    putObject("inputs").put("rows", "revenue")
                }
                (this["pins"] as ArrayNode)
                    .addObject()
                    .put("family", "template")
                    .put("key", templateName())
                    .put("version", 1)
                    .put("id", templateName())
                    .put("body_hash", otherTemplate["body_hash"].asText())
                put("body_hash", artifactHash(Fam.CHART, this))
            }
        assertRefused(stepOf(Fam.CHART, chart), "template.version.conflict", 409)
    }

    @Test
    @Order(76)
    fun `A26 - a body pin with no pins row, and a pins row with no pin - step_malformed pins_mismatch`() {
        ensureTemplate()
        val child = rel(newId(), "test/r3a26_mismatch_child", 1)
        push(step(child)).first shouldBe 200
        val noRow = rel(newId(), "test/r3a26_mismatch_norow", 1, calls = listOf(child.call())).apply { removePin(child.name) }
        val refusedNoRow = assertRefused(step(noRow), STEP_MALFORMED, 400)
        refusedNoRow["error"]["details"]["reason"].asText() shouldBe "pins_mismatch"
        val extraRow =
            rel(newId(), "test/r3a26_mismatch_extra", 1).apply {
                (entry["pins"] as ArrayNode)
                    .addObject()
                    .put("family", "pipeline")
                    .put("key", child.name)
                    .put("version", 1)
                    .put("id", child.id)
                    .put("body_hash", child.entry["body_hash"].asText())
            }
        val refusedExtra = assertRefused(step(extraRow), STEP_MALFORMED, 400)
        refusedExtra["error"]["details"]["reason"].asText() shouldBe "pins_mismatch"
    }

    @Test
    @Order(77)
    fun `A26 - a set renamed at a stored id, at a stored number and at a new one - the rename refusal, never unchanged`() {
        assertRenameRefused(Fam.SET)
    }

    @Test
    @Order(78)
    fun `A26 - a chart renamed at a stored id, at a stored number and at a new one - the rename refusal, never unchanged`() {
        assertRenameRefused(Fam.CHART)
    }

    @Test
    @Order(79)
    fun `A26 - a dashboard renamed at a stored id, at a stored number and at a new one - the rename refusal, never unchanged`() {
        assertRenameRefused(Fam.DASHBOARD)
    }

    /** A set's, a chart's or a dashboard's stored id sent under another name with a valid hash, at 1 (stored) and 3 (new). */
    private fun assertRenameRefused(fam: Fam) {
        ensureTemplate()
        val stored = Stored(fam, "test/r3a26_rename_${fam.name.lowercase()}")
        for (version in listOf(1, 3)) {
            val renamed = entryOf(fam, stored.id, "${stored.name}_renamed", version, salt = "v$version", board = stored.board)
            if (version == 1) {
                withClue("at the stored number the content is the stored one: only the name differs") {
                    renamed["body_hash"].asText() shouldBe stored.v1["body_hash"].asText()
                }
            }
            val refusal = assertRefused(stepOf(fam, renamed), RENAME_CODES.getValue(fam), 400)
            withClue("the rename refusal at $version: $refusal") { refusal["error"]["details"].toString() shouldContain "immutable" }
        }
        jdbc.scalar("SELECT name FROM ${fam.table} WHERE id = '${stored.id}'") shouldBe stored.name
    }

    // ---- C2 fixtures: the five families ---------------------------------------------------------------------

    // ---- #1234: a dashboard's end-user lookup -----------------------------------------------------------------

    @Test
    @Order(80)
    fun `1234 - an absent release's lookup is tried here, and a stored one's step is unchanged or the conflict without a trial`() {
        val reading = Reading("test/r1234_trial")
        val first = reading.release(1)
        val auditBefore = acceptedRows()
        val (landed, added) = trying { push(stepOf(Fam.DASHBOARD, first)) }
        withClue("the lookup runs here: $added") { landed shouldBe 200 }
        outcomes(added["data"]["objects"].single()) shouldBe listOf(1 to "added")
        acceptedRows() shouldBe auditBefore + 1
        withClue("the control: an absent release whose query cannot run") {
            withoutPeople {
                val refused = assertRefused(stepOf(Fam.DASHBOARD, reading.release(2)), "dashboard.validation.body_invalid", 400)
                lookupFailure(refused) shouldBe ("end_user_lookup.template" to "end_user_lookup_query")
            }
        }

        val before = versionTables()
        val (again, unchanged) = untried { push(stepOf(Fam.DASHBOARD, first)) }
        withClue("the stored release: $unchanged") { again shouldBe 200 }
        outcomes(unchanged["data"]["objects"].single()) shouldBe listOf(1 to "unchanged")
        versionTables() shouldBe before
        acceptedRows() shouldBe auditBefore + 2
        untried {
            val other = reading.release(1, salt = "other content")
            assertRefused(stepOf(Fam.DASHBOARD, other), Fam.DASHBOARD.conflict, 409)
            assertRefused(stepOf(Fam.DASHBOARD, other, reading.release(2)), Fam.DASHBOARD.conflict, 409)
        }
    }

    @Test
    @Order(81)
    fun `1234 - the lookup template's pin - a missing, a misnamed, another hash, a version not released - the native refusals`() {
        val reading = Reading("test/r1234_pin")
        val people = reading.people.getValue(1)["id"].asText()

        fun edited(change: (ObjectNode) -> Unit) = stepOf(Fam.DASHBOARD, reading.release(1).also { change(pinOf(it, people)) })

        fun refusals() {
            val noRow = reading.release(1)
            (noRow["pins"] as ArrayNode).apply { remove(indexOfFirst { it["key"].asText() == people }) }
            assertRow(stepOf(Fam.DASHBOARD, noRow), STEP_MALFORMED, 400, mapOf("reason" to "pins_mismatch", "family" to "dashboard"))
            assertRow(
                edited { it.put("key", reading.library["id"].asText()).put("id", reading.library["id"].asText()) },
                STEP_MALFORMED,
                400,
                mapOf("reason" to "pins_mismatch", "family" to "dashboard"),
            )
            assertRefused(edited { it.put("body_hash", NO_SUCH_HASH) }, "template.version.conflict", 409)
        }
        refusals()
        withClue("the same refusals when the query could not run") { withoutPeople { refusals() } }
        for (status in listOf("DRAFT", "DISCARDED")) {
            setStatus(Fam.TEMPLATE, people, 1, status)
            assertRefused(stepOf(Fam.DASHBOARD, reading.release(1)), "dashboard.release.dependency_not_released", 409)
        }
    }

    @Test
    @Order(82)
    fun `1234 - between the trial and the save - the datasource became another, and the same release landed or vanished`() {
        val reading = Reading("test/r1234_drift")
        val step = stepOf(Fam.DASHBOARD, reading.release(1))
        val before = versionTables()
        val (changed, refused) =
            withGuardHeld(listOf(step)) {
                jdbc.execute("UPDATE datasources SET generation = generation + 1 WHERE name = '$DATASOURCE'")
            }.single()
        withClue("$refused") { changed shouldBe 400 }
        lookupFailure(refused) shouldBe ("end_user_lookup.datasource" to "end_user_lookup_changed")
        versionTables() shouldBe before

        val auditBefore = acceptedRows()
        val answers = withGuardHeld(listOf(step, resignWithNewOp(step))) {}
        answers.forEach { (status, answer) -> withClue("$answer") { status shouldBe 200 } }
        answers.flatMap { outcomes(it.second["data"]["objects"].single()) }.map { it.second }.sorted() shouldBe listOf("added", "unchanged")
        acceptedRows() shouldBe auditBefore + 2

        val both = stepOf(Fam.DASHBOARD, reading.release(1), reading.release(2))
        val (vanished, answer) =
            withGuardHeld(listOf(both)) { jdbc.execute("DELETE FROM dashboards WHERE id = '${reading.id}'") }.single()
        withClue("$answer") {
            vanished shouldBe 409
            answer["error"]["code"].asText() shouldBe TARGET_CHANGED
        }
        jdbc.scalar("SELECT count(*)::text FROM dashboards WHERE id = '${reading.id}'") shouldBe "0"
    }

    @Test
    @Order(83)
    fun `1234 - two releases in one step, the second's pinned hash wrong - the first is inserted and rolled back, then both land`() {
        val reading = Reading("test/r1234_step")
        reading.landPeople(2)
        val people = reading.people.getValue(2)["id"].asText()
        val first = reading.release(1)
        val second = reading.release(2, people = 2)
        val wrong = second.deepCopy().also { pinOf(it, people).put("body_hash", NO_SUCH_HASH) }
        val audits = lastAuditId()
        countingDashboardInserts { inserts ->
            val start = inserts()

            val refused = assertRefused(stepOf(Fam.DASHBOARD, first, wrong), "template.version.conflict", 409)

            withClue("the first release was inserted before the second was refused: $refused") { inserts() - start shouldBe 1 }
            refused["error"]["details"]["version"].asInt() shouldBe 2
            withClue("what earlier steps saved is there, with its pointers and audit rows") {
                lastAuditId() shouldBe audits
                jdbc.scalar("SELECT current_version::text FROM templates WHERE name = '$people'") shouldBe "1"
            }
            val (status, answer) = push(stepOf(Fam.DASHBOARD, first, second))
            withClue("with the right hash: $answer") { status shouldBe 200 }
            outcomes(answer["data"]["objects"].single()) shouldBe listOf(1 to "added", 2 to "added")
            jdbc.scalar("SELECT current_version::text FROM dashboards WHERE id = '${reading.id}'") shouldBe "2"
            val (again, replay) = untried { push(stepOf(Fam.DASHBOARD, first, second)) }
            withClue("$replay") { again shouldBe 200 }
            outcomes(replay["data"]["objects"].single()) shouldBe listOf(1 to "unchanged", 2 to "unchanged")
            inserts() - start shouldBe 3
        }
    }

    @Test
    @Order(84)
    fun `1234 - a dashboard's lookup in an old shape - no envelope_version, or an unknown field - is refused before any of it is read`() {
        val reading = Reading("test/r1234_shape")
        val step = stepOf(Fam.DASHBOARD, reading.release(1))
        untried {
            assertRow(step.deepCopy().apply { remove("envelope_version") }, SENDER_OUTDATED, 409, emptyMap())
            assertRow(
                step.deepCopy().apply { putArray("templates").add(reading.library.deepCopy()) },
                INVALID_PARAM_TYPE,
                400,
                mapOf("reason" to "unknown_key", "path" to "templates"),
            )
        }
    }

    /** One case's dashboard that reads the person: its library, lookup template, source and chart landed by steps. */
    private inner class Reading(
        private val prefix: String,
    ) {
        val id = newId()
        val library = lookupTemplate("${prefix}_match.sql", 1, "<#macro search>:search</#macro>", emptyList(), isLibrary = true)
        val people = mutableMapOf<Int, ObjectNode>()
        private val board: Board

        init {
            ensureTemplate()
            people(true)
            push(stepOf(Fam.TEMPLATE, library)).first shouldBe 200
            landPeople(1)
            board = storedBoard(prefix, reading = true)
        }

        /** The lookup's release [version], landed. */
        fun landPeople(version: Int) {
            val body =
                "SELECT id AS \"value\", label AS \"display_value\" FROM r1234_people " +
                    "WHERE <@lib.search/> IS NOT NULL AND $version = $version ORDER BY id"
            val entry = lookupTemplate("${prefix}_people.sql", version, body, listOf(library))
            val (status, answer) = push(stepOf(Fam.TEMPLATE, entry))
            withClue("the lookup's template lands: $answer") { status shouldBe 200 }
            people[version] = entry
        }

        /** The dashboard's release [version], its lookup the template's release [people]. */
        fun release(
            version: Int,
            people: Int = 1,
            salt: String = "v$version",
        ): ObjectNode {
            val pin = this.people.getValue(people)
            val document = dashboardDocument(id, "${prefix}_board", salt, board)
            val lookup = document.putObject("end_user_lookup").put("datasource", DATASOURCE)
            lookup.putObject("template").put("id", pin["id"].asText()).put("version", people)
            (document["pins"] as ArrayNode).add(templatePin(pin))
            return artifactRelease(Fam.DASHBOARD, document, version)
        }
    }

    private fun pinOf(
        entry: ObjectNode,
        key: String,
    ): ObjectNode = entry["pins"].single { it["key"].asText() == key } as ObjectNode

    private fun templatePin(template: ObjectNode): ObjectNode =
        mapper
            .createObjectNode()
            .put("family", "template")
            .put("key", template["id"].asText())
            .put("version", template["version"].asInt())
            .put("id", template["id"].asText())
            .put("body_hash", template["body_hash"].asText())

    private fun lookupTemplate(
        name: String,
        version: Int,
        body: String,
        imports: List<ObjectNode>,
        isLibrary: Boolean = false,
    ): ObjectNode =
        templateEntry().apply {
            put("id", name)
            put("display_name", name)
            put("version", version)
            put("body", body)
            put("is_library", isLibrary)
            imports.forEach {
                val id = it["id"].asText()
                val number = it["version"].asInt()
                val imported = (this["imports"] as ArrayNode).addObject()
                imported
                    .put("id", id)
                    .put("version", number)
                    .put("alias", "lib")
                (this["pins"] as ArrayNode).add(templatePin(it))
            }
            put("body_hash", templateHash(this))
        }

    /** The path and the reason of a lookup's refusal. */
    private fun lookupFailure(refused: JsonNode): Pair<String, String> {
        val failure = refused["error"]["details"]["failures"].single()
        return failure["path"].asText() to failure["details"]["reason"].asText()
    }

    /** The customer's people — a view that counts each query of it ([tried]) — or (not [there]) none: a trial cannot run. */
    private fun people(there: Boolean) =
        DriverManager.getConnection(h2Url(), "sa", "sa").use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    "CREATE ALIAS IF NOT EXISTS r1234_tried FOR '${PromotionStepReceiveIntegrationTest::class.java.name}.tried'",
                )
                statement.execute(
                    if (there) {
                        "CREATE VIEW IF NOT EXISTS r1234_people AS SELECT 'a' AS id, 'Anna' AS label WHERE r1234_tried()"
                    } else {
                        "DROP VIEW r1234_people"
                    },
                )
            }
        }

    /** [body], during which no lookup reaches the customer's datasource. */
    private fun <T> untried(body: () -> T): T {
        val start = trials.get()
        return body().also { withClue("queries of the customer's people") { trials.get() - start shouldBe 0 } }
    }

    /** [body], during which one does. */
    private fun <T> trying(body: () -> T): T {
        val start = trials.get()
        return body().also { withClue("queries of the customer's people") { (trials.get() > start) shouldBe true } }
    }

    private fun <T> withoutPeople(body: () -> T): T {
        people(false)
        return try {
            body()
        } finally {
            people(true)
        }
    }

    /** [body] with a count of the rows ever inserted into `dashboard_versions`: a rollback does not take a sequence back. */
    private fun countingDashboardInserts(body: (() -> Int) -> Unit) {
        jdbc.execute("CREATE SEQUENCE r1234_inserts; GRANT USAGE ON SEQUENCE r1234_inserts TO PUBLIC")
        jdbc.execute(
            "CREATE FUNCTION r1234_count() RETURNS trigger LANGUAGE plpgsql AS " +
                "'BEGIN PERFORM nextval(''r1234_inserts''); RETURN NEW; END'",
        )
        jdbc.execute("CREATE TRIGGER r1234_counted AFTER INSERT ON dashboard_versions FOR EACH ROW EXECUTE FUNCTION r1234_count()")
        try {
            body { jdbc.scalar("SELECT (CASE WHEN is_called THEN last_value ELSE 0 END)::text FROM r1234_inserts").toInt() }
        } finally {
            jdbc.execute("DROP TRIGGER r1234_counted ON dashboard_versions")
            jdbc.execute("DROP FUNCTION r1234_count()")
            jdbc.execute("DROP SEQUENCE r1234_inserts")
        }
    }

    /** A level-1 family as this class reads it: its wire key, its tables and its native conflict code. */
    private enum class Fam(
        val wire: String,
        val table: String,
        val versions: String,
        val fk: String,
        val conflict: String,
    ) {
        TEMPLATE("template", "templates", "template_versions", "template_id", "template.version.conflict"),
        SET("parameter_set", "parameter_sets", "parameter_set_versions", "parameter_set_id", "parameter.version.conflict"),
        PIPELINE("pipeline", "pipelines", "pipeline_versions", "pipeline_id", PIPELINE_CONFLICT),
        CHART("visualization", "visualizations", "visualization_versions", "visualization_id", "visualization.version.conflict"),
        DASHBOARD("dashboard", "dashboards", "dashboard_versions", "dashboard_id", "dashboard.version.conflict"),
        ;

        /** The column an object's step id names: a template's id IS its name. */
        val key: String get() = if (this == TEMPLATE) "name" else "id"
    }

    /** An envelope v1 step of ONE family's entries, in the order given, with a fresh `operation_id` and signed digests. */
    private fun stepOf(
        fam: Fam,
        vararg entries: ObjectNode,
        operationId: String = newId(),
    ): ObjectNode {
        val wireEntries =
            entries.map { raw ->
                val payload = raw.deepCopy()
                val rawPins = payload.remove("pins")
                val wirePins =
                    if (rawPins != null && rawPins.isArray) {
                        rawPins.map { p ->
                            PromotionEnvelopeV1Helper.buildPin(
                                p["family"].asText(),
                                listOf(p["id"].asText()),
                                p["version"].asInt(),
                                p["body_hash"].asText(),
                            )
                        }
                    } else {
                        emptyList()
                    }
                PromotionEnvelopeV1Helper.buildEntry(
                    identity = listOf(payload["id"].asText()),
                    version = payload["version"].asInt(),
                    bodyHash = payload["body_hash"].asText(),
                    payload = payload,
                    pins = wirePins,
                )
            }
        return PromotionEnvelopeV1Helper.buildStep(
            workspace = WORKSPACE,
            family = fam.wire,
            entries = wireEntries,
            operationId = operationId,
        )
    }

    /**
     * One hand-made release of [fam], its hash recomputed by the family's own code. [id] is ignored for a template (its id
     * is its name). A dashboard reads its [board]'s source pipeline and chart, each at 1.
     */
    private fun entryOf(
        fam: Fam,
        id: String,
        name: String,
        version: Int,
        salt: String = "",
        board: Board? = null,
        checks: List<ObjectNode> = emptyList(),
    ): ObjectNode =
        when (fam) {
            Fam.PIPELINE -> rel(id, name, version, salt = salt, checks = checks).entry
            Fam.TEMPLATE -> templateRelease(name, version, salt)
            Fam.SET -> artifactRelease(fam, setDocument(id, name, salt), version)
            Fam.CHART -> artifactRelease(fam, chartDocument(id, name, salt), version)
            Fam.DASHBOARD -> artifactRelease(fam, dashboardDocument(id, name, salt, checkNotNull(board)), version)
        }

    private fun templateRelease(
        name: String,
        version: Int,
        salt: String,
    ): ObjectNode =
        templateEntry().apply {
            put("id", name)
            put("display_name", name)
            put("version", version)
            put("body", if (salt.isEmpty()) "SELECT 1 AS n" else "SELECT 1 AS n -- $salt")
            put("body_hash", templateHash(this))
        }

    private fun artifactRelease(
        fam: Fam,
        document: ObjectNode,
        version: Int,
    ): ObjectNode =
        document.apply {
            put("version", version)
            put("released_at", RELEASED_AT)
            put("body_hash", "pending")
            if (!has("pins")) putArray("pins")
            put("body_hash", artifactHash(fam, this))
        }

    private fun setDocument(
        id: String,
        name: String,
        salt: String,
    ): ObjectNode =
        mapper.readTree(
            """
            {"id": "$id", "name": "$name", "display_name": "r3 set", "description": "r3 $salt",
             "parameters": [{"name": "region", "label": "Region", "type": "STRING", "kind": "SELECT", "cardinality": "SINGLE",
                             "required": true, "source": {"constants": [{"value": "EMEA", "display_value": "EMEA", "is_default": true}]}}]}
            """.trimIndent(),
        ) as ObjectNode

    private fun chartDocument(
        id: String,
        name: String,
        salt: String,
    ): ObjectNode =
        mapper.readTree(
            """
            {"id": "$id", "name": "$name", "display_name": "r3 chart", "description": "r3 $salt",
             "renderer": {"kind": "chart", "version": "1"},
             "inputs": {"revenue": {"columns": [{"name": "month", "type": "DATE", "nullable": false},
                                                {"name": "amount", "type": "DECIMAL", "nullable": false}]}},
             "config": {"mark": {"type": "bar"},
                        "encoding": {"x": {"field": "month", "type": "temporal", "sort": "ascending"},
                                     "y": {"field": "amount", "type": "quantitative", "aggregate": "sum"}}},
             "bindings": {"amount": "amount", "month": "month"},
             "tests": {"cases": [{"name": "one month", "fixtures": {"revenue": [{"month": "2026-01-01", "amount": 10.5}]},
                                  "assertions": [{"kind": "rendered"}]}]}}
            """.trimIndent(),
        ) as ObjectNode

    /** A dashboard over [board]'s source pipeline at 1 and its chart at the chart entry's number, its `pins` WRITTEN from both. */
    private fun dashboardDocument(
        id: String,
        name: String,
        salt: String,
        board: Board,
    ): ObjectNode {
        val pipeline = board.source.entry
        val chart = board.chart
        return (
            mapper.readTree(
                """
                {"id": "$id", "name": "$name", "display_name": "r3 dashboard", "description": "r3 $salt",
                 "sources": [{"name": "rows_source", "pipeline": {"name": "${pipeline["name"].asText()}", "version": 1}}],
                 "visualizations": [{"name": "rows_chart", "type": "visualization",
                                     "visualization": {"name": "${chart["name"].asText()}", "version": ${chart["version"].asInt()}},
                                     "inputs": {"revenue": {"source": "rows_source"}}}],
                 "layout": {"grid": [{"name": "rows_chart", "x": 0, "y": 0, "w": 6, "h": 4}]}}
                """.trimIndent(),
            ) as ObjectNode
        ).apply {
            putArray("pins").apply {
                addObject()
                    .put("family", "pipeline")
                    .put("key", pipeline["name"].asText())
                    .put("version", 1)
                    .put("id", pipeline["id"].asText())
                    .put("body_hash", pipeline["body_hash"].asText())
                addObject()
                    .put("family", "visualization")
                    .put("key", chart["name"].asText())
                    .put("version", chart["version"].asInt())
                    .put("id", chart["id"].asText())
                    .put("body_hash", chart["body_hash"].asText())
            }
        }
    }

    /** A template entry's hash by `TemplateRepository.computeBodyHash`, the family's own expression. */
    private fun templateHash(entry: ObjectNode): String {
        val repository = bean("co.datapipelines.templates.TemplateRepository")
        val method = repository.javaClass.methods.single { it.name == "computeBodyHash" && it.parameterCount == TEMPLATE_HASH_ARITY }
        val importsWithKey =
            mapper.createArrayNode().apply {
                entry["imports"].forEach { imp ->
                    val obj = (imp as ObjectNode).deepCopy()
                    if (!obj.has("key")) {
                        obj.put("key", "${obj["id"].asText()}@${obj["version"].asInt()}")
                    }
                    add(obj)
                }
            }
        return method.invoke(
            repository,
            entry["engine"].asText(),
            entry["dialect"].asText(),
            entry["is_library"].asBoolean(),
            mapper.writeValueAsString(importsWithKey),
            entry["body"].asText(),
            null,
            null,
            null,
        ) as String
    }

    /**
     * A set's, a chart's or a dashboard's hash by the family's own code: the entry bound by the receiver's own binder
     * (`ParameterSetPromotion.bind`, `ArtifactTransferService.visualizationEntry`/`dashboardEntry`), its body hashed by the
     * family repository's `computeBodyHash`.
     */
    private fun artifactHash(
        fam: Fam,
        entry: ObjectNode,
    ): String {
        val (binderClass, binderMethod, repositoryClass) =
            when (fam) {
                Fam.SET -> Triple(SET_BINDER, "bind", "co.datapipelines.parameters.ParameterSetRepository")
                Fam.CHART -> Triple(ARTIFACT_BINDER, "visualizationEntry", "co.datapipelines.visualization.VisualizationRepository")
                Fam.DASHBOARD -> Triple(ARTIFACT_BINDER, "dashboardEntry", "co.datapipelines.visualization.DashboardRepository")
                else -> error("not an artifact family: $fam")
            }
        val binder = bean(binderClass)
        val bound =
            reflectInvoke(binder, binder.javaClass.methods.single { it.name == binderMethod }, entry.deepCopy().apply { remove("pins") })
        val body = bound.javaClass.getMethod("getBody").invoke(bound)
        val repository = bean(repositoryClass)
        return repository.javaClass.methods.single { it.name == "computeBodyHash" && it.parameterCount == 1 }.invoke(
            repository,
            body,
        ) as String
    }

    private fun bean(className: String): Any = context.getBean(Class.forName(className))

    private fun reflectInvoke(
        target: Any,
        method: Method,
        vararg args: Any?,
    ): Any =
        try {
            checkNotNull(method.invoke(target, *args))
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }

    /** One stored object of [fam]: release 1 landed, then release 2 (the pointer stays on 1). */
    private inner class Stored(
        val fam: Fam,
        prefix: String,
        failingChecks: Boolean = false,
    ) {
        val id = newId()
        val name = if (fam == Fam.TEMPLATE) "$prefix.sql" else prefix
        val board: Board? = if (fam == Fam.DASHBOARD) storedBoard(prefix) else null
        val checks = if (failingChecks) listOf(rowsCheck()) else emptyList()
        val v1 = entryOf(fam, id, name, 1, salt = "v1", board = board, checks = checks)
        val v2 = entryOf(fam, id, name, 2, salt = "v2", board = board, checks = checks)

        /** The step id of the object: a template's name, every other family's UUID. */
        val key: String get() = if (fam == Fam.TEMPLATE) name else id

        init {
            if (failingChecks) checkRows(1)
            listOf(v1, v2).forEach { release ->
                val (status, answer) = push(stepOf(fam, release))
                withClue("the fixture lands ${fam.name} ${release["version"]}: $answer") { status shouldBe 200 }
            }
            if (failingChecks) checkRows(0)
        }
    }

    /** What a dashboard reads: a source pipeline and a chart, each stored at 1. */
    private class Board(
        val source: Rel,
        val chart: ObjectNode,
    )

    /**
     * A dashboard's source and chart, each landed at 1 by a step. The source is a hand-made pipeline whose `caller_output`
     * supplies the chart's input (`month` DATE, `amount` DECIMAL) — the dashboard validator's input contract. A [reading]
     * source declares the end user's id (#1234).
     */
    private fun storedBoard(
        prefix: String,
        reading: Boolean = false,
    ): Board {
        val source = rel(newId(), "${prefix}_source", 1)
        source.entry.putArray("caller_output").apply {
            addObject().put("name", "month").put("type", "DATE")
            addObject().put("name", "amount").put("type", "DECIMAL")
        }
        if (reading) {
            (source.entry["parameters"] as ObjectNode).putObject("end_user_id").put("type", "STRING").put("required", true)
            source.entry.put("body_hash", hashOf(source.entry))
        }
        val (sourceStatus, sourceAnswer) = push(step(source))
        withClue("the dashboard's source lands: $sourceAnswer") { sourceStatus shouldBe 200 }
        val chart = entryOf(Fam.CHART, newId(), "${prefix}_chart", 1)
        val (status, answer) = push(stepOf(Fam.CHART, chart))
        withClue("the dashboard's chart lands: $answer") { status shouldBe 200 }
        return Board(source, chart)
    }

    /**
     * A12's three conflict cases for [fam] (each refused whole, nothing written, the EXACT code): a DRAFT row with the
     * identical hash at that number, a DISCARDED row likewise, another hash at a RELEASED number. With [failingChecks] the
     * pipeline's releases carry a real check that now fails on this deployment: the conflict is still the answer.
     */
    private fun assertThreeConflicts(
        fam: Fam,
        failingChecks: Boolean = false,
    ) {
        ensureTemplate()
        val suffix = if (failingChecks) "_checked" else ""
        val stored = Stored(fam, "test/r3a12_${fam.name.lowercase()}$suffix", failingChecks)
        // REPOSITORY FIXTURE: a receiver makes neither a DRAFT nor a DISCARDED row; release 2's row is turned into each.
        setStatus(fam, stored.key, 2, "DRAFT")
        try {
            assertRefused(stepOf(fam, stored.v2), fam.conflict, 409)
        } finally {
            setStatus(fam, stored.key, 2, "DISCARDED")
        }
        assertRefused(stepOf(fam, stored.v2), fam.conflict, 409)
        val otherHash = entryOf(fam, stored.id, stored.name, 1, salt = "other content", board = stored.board, checks = stored.checks)
        assertRefused(stepOf(fam, otherHash), fam.conflict, 409)
    }

    /**
     * Two first imports of one id of [fam], same number and hash, one named `alpha` and one `beta`, both held at the
     * writer guard and released together: exactly one is saved; the other meets the family's rename refusal and writes no
     * accepted audit row; the winner's step sent again is `unchanged`.
     */
    private fun assertNameRace(fam: Fam) {
        ensureTemplate()
        val id = newId()
        val prefix = "test/r3a12_race_${fam.name.lowercase()}"
        val board = if (fam == Fam.DASHBOARD) storedBoard(prefix) else null
        val alpha = stepOf(fam, entryOf(fam, id, "${prefix}_alpha", 1, board = board))
        val beta = stepOf(fam, entryOf(fam, id, "${prefix}_beta", 1, board = board))
        withClue("the two entries carry the same hash") {
            alpha["entries"][0]["body_hash"].asText() shouldBe beta["entries"][0]["body_hash"].asText()
        }
        val auditBefore = acceptedRows()
        val answers = withGuardHeld(listOf(alpha, beta)) {}
        val winners = answers.indices.filter { answers[it].first == 200 }
        // Soft, and read without a throwing lookup: when both answer 200 the loser's answer and the audit count are
        // still reported (the first 200 is taken as the winner, the other as the loser).
        val winner = winners.firstOrNull() ?: 0
        assertSoftly {
            withClue("exactly one is saved: ${answers.map { it.second }}") { winners.size shouldBe 1 }
            val loser = answers[1 - winner].second
            withClue("the loser's refusal: $loser") {
                loser.path("error").path("code").asText() shouldBe RENAME_CODES.getValue(fam)
                loser.path("error").path("details").toString() shouldContain "immutable"
            }
            withClue("the pair's accepted audit rows") { acceptedRows() shouldBe auditBefore + 1 }
            val winnerName = listOf("${prefix}_alpha", "${prefix}_beta")[winner]
            jdbc.scalar("SELECT name FROM ${fam.table} WHERE id = '$id'") shouldBe winnerName
            val (again, resent) = push(resignWithNewOp(listOf(alpha, beta)[winner]))
            withClue("the winner's step sent again: $resent") { again shouldBe 200 }
            outcomes(resent["data"]["objects"].single()) shouldBe listOf(1 to "unchanged")
        }
    }

    /**
     * Sends [bodies] each on its own thread while the test's OWN connection holds the workspace's writer-guard row
     * (`SELECT … FOR NO KEY UPDATE`, the guard's statement): a hold after the first look and after the customer-data
     * checks. When every request is seen waiting on the holder (`pg_blocking_pids`, a bounded read), [between] runs — the
     * test's write between the looks — and the hold is released in a `finally`. Every wait is bounded by 30 s.
     */
    private fun withGuardHeld(
        bodies: List<ObjectNode>,
        between: () -> Unit,
    ): List<Pair<Int, JsonNode>> {
        val workspaceId = jdbc.scalar("SELECT id::text FROM workspaces WHERE name = '$WORKSPACE'")
        val holder = DriverManager.getConnection(database.jdbcUrl, database.username, database.password)
        val sends = ArrayList<CompletableFuture<Pair<Int, JsonNode>>>()
        try {
            holder.autoCommit = false
            holder.prepareStatement("SELECT id FROM workspaces WHERE id = ?::uuid FOR NO KEY UPDATE").use { ps ->
                ps.setString(1, workspaceId)
                ps.execute()
            }
            val pid =
                holder.createStatement().use { statement ->
                    statement.executeQuery("SELECT pg_backend_pid()").use { rs ->
                        rs.next()
                        rs.getInt(1)
                    }
                }
            bodies.forEach { body -> sends += CompletableFuture.supplyAsync { push(body) } }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(HOLD_BOUND_SECONDS)
            // Every backend waiting on the holder, directly or behind another waiter (the tuple lock's queue), as
            // `G0NativeTransferWritersE2eTest` counts them.
            val waiters =
                "WITH RECURSIVE waiting(pid) AS (SELECT a.pid FROM pg_stat_activity a WHERE $pid = ANY(pg_blocking_pids(a.pid)) " +
                    "UNION SELECT a.pid FROM pg_stat_activity a JOIN waiting w ON w.pid = ANY(pg_blocking_pids(a.pid))) " +
                    "SELECT count(*)::text FROM waiting"
            while (jdbc.scalar(waiters).toInt() < bodies.size) {
                check(sends.none { it.isDone }) { "a step answered without waiting: ${sends.filter { it.isDone }.map { it.join() }}" }
                check(System.nanoTime() < deadline) { "the steps never all waited on the held guard row" }
                Thread.sleep(PROBE_INTERVAL_MS)
            }
            between()
        } finally {
            holder.rollback()
            holder.close()
        }
        return sends.map { it.get(HOLD_BOUND_SECONDS, TimeUnit.SECONDS) }
    }

    private fun versionNumbers(id: String): List<Int> =
        jdbc.rows("SELECT version FROM pipeline_versions WHERE pipeline_id = '$id' ORDER BY version").map { it.getValue("version").toInt() }

    /** REPOSITORY FIXTURE: one version row of [fam] put into [status] with the lifecycle's stamps. */
    private fun setStatus(
        fam: Fam,
        key: String,
        version: Int,
        status: String,
    ) {
        val stamps =
            when (status) {
                "DRAFT" -> "released_at = NULL, released_by = NULL, discarded_at = NULL, discarded_by = NULL"
                "DISCARDED" -> "released_at = coalesce(released_at, NOW()), discarded_at = NOW()"
                else -> error("not a seeded status: $status")
            }
        val inWorkspace = if (fam == Fam.TEMPLATE) " AND workspace_id = $WORKSPACE_ID_SQL" else ""
        jdbc.execute(
            "UPDATE ${fam.versions} SET status = '$status', $stamps WHERE version = $version AND ${fam.fk} = " +
                "(SELECT id FROM ${fam.table} WHERE ${fam.key} = '$key'$inWorkspace)",
        )
    }

    /** A check that always fails: one row, three expected. */
    private fun failingCheck(): ObjectNode =
        mapper.createObjectNode().apply {
            put("id", "three_rows")
            put("name", "Three rows expected")
            put("datasource", DATASOURCE)
            put("sql", "SELECT 1 AS n")
            putObject("expected").put("kind", "rows").put("rows", 3)
        }

    /** A check over a table of the datasource: it passes while the table holds exactly one row. */
    private fun rowsCheck(): ObjectNode =
        mapper.createObjectNode().apply {
            put("id", "one_row")
            put("name", "One row expected")
            put("datasource", DATASOURCE)
            put("sql", "SELECT n FROM r3_check_rows")
            putObject("expected").put("kind", "rows").put("rows", 1)
        }

    /** The customer datasource's check table holds exactly [count] rows: the change that makes the check fail. */
    private fun checkRows(count: Int) {
        DriverManager.getConnection(h2Url(), "sa", "sa").use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("CREATE TABLE IF NOT EXISTS r3_check_rows (n INTEGER)")
                statement.execute("DELETE FROM r3_check_rows")
                repeat(count) { statement.execute("INSERT INTO r3_check_rows VALUES (1)") }
            }
        }
    }

    private fun h2Url(): String = "jdbc:h2:mem:promo523_recv_$port;DB_CLOSE_DELAY=-1;MODE=PostgreSQL"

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
        assertRow(step(forgery.b1, b2, forgery.p), STEP_MALFORMED, 400, mapOf("reason" to "objects_not_tied", "family" to "pipeline"))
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
        checks: List<ObjectNode> = emptyList(),
    ): Rel {
        val entry = entry(literal(PIPELINE_FILE), 0).deepCopy()
        if (checks.isNotEmpty()) entry.putArray("checks").addAll(checks)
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

    /** An envelope v1 step of hand-made pipeline releases in the order given, with a fresh `operation_id`. */
    private fun step(vararg releases: Rel): ObjectNode = stepOf(Fam.PIPELINE, *releases.map { it.entry }.toTypedArray())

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
        if (stored == "0") push(PromotionEnvelopeV1Helper.fromLegacyStepFixture(TEMPLATE_FILE)).first shouldBe 200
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
        hash: String? = null,
    ) {
        val hashColumn = hash?.let { "'$it'" } ?: "body_hash"
        jdbc.execute(
            "INSERT INTO pipeline_versions (pipeline_id, version, body_json, body_hash, status, created_by) " +
                "SELECT pipeline_id, $version, body_json, $hashColumn, 'DRAFT', created_by FROM pipeline_versions " +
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

    /**
     * REPOSITORY FIXTURE: a pipeline whose only version is a DRAFT (an authoring state no receiver route makes), its body
     * the literal file's first entry.
     */
    private fun seedDraftOnly(
        id: String,
        name: String,
        hash: String,
    ) {
        val body =
            entry(
                literal(PIPELINE_FILE),
                0,
            ).deepCopy().apply { (listOf("id", "pins") + PIPELINE_SERVER_FIELDS).forEach { remove(it) } }
        body.put("name", name)
        jdbc.execute(
            "INSERT INTO pipelines (id, name, display_name, description, owner_id, workspace_id, current_version) " +
                "VALUES ('$id', '$name', '$name', '', '$ADMIN_ID', $WORKSPACE_ID_SQL, NULL)",
        )
        jdbc.execute(
            "INSERT INTO pipeline_versions (pipeline_id, version, body_json, body_hash, status, created_by) " +
                "VALUES ('$id', 1, '${mapper.writeValueAsString(body)}'::jsonb, '$hash', 'DRAFT', '$ADMIN_ID')",
        )
    }

    private fun lastAuditId(): Long = jdbc.scalar("SELECT coalesce(max(id), 0)::text FROM audit_log").toLong()

    /** The whole inventory document, read through the real route with the server key. */
    private fun inventoryDocument(): JsonNode {
        val request =
            HttpRequest
                .newBuilder(URI.create("http://localhost:$port/api/v1/promotion/inventory?workspace=$WORKSPACE"))
                .header(PROMOTION_HEADER, SERVER_KEY)
                .GET()
                .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        check(response.statusCode() == 200) { "inventory ${response.statusCode()}: ${response.body()}" }
        return mapper.readTree(response.body())
    }

    /** The pipeline's newest row of the envelope v1 inventory's `families.pipeline.stored_releases`. */
    private fun inventoryRow(id: String): JsonNode =
        inventoryDocument()["data"]["families"]["pipeline"]["stored_releases"]
            .filter { it["identity"][0].asText() == id }
            .maxBy { it["version"].asInt() }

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
            answer["error"]?.get("code")?.asText() shouldBe code
            val got = answer["error"]?.get("details") ?: mapper.createObjectNode()
            for ((member, value) in details) {
                val node = got[member]
                when (value) {
                    is List<*> -> node?.map { it.asText() } shouldBe value
                    is Int -> node?.asInt() shouldBe value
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

    private fun outcomes(row: JsonNode): List<Pair<Int, String>> =
        row["outcomes"].map { it["version"].asInt() to it["result"].asText() }

    /** The pipeline's literal file converted to envelope v1, with ONE edit applied (and re-signed when [resign]). */
    private fun editV1(
        resign: Boolean = true,
        change: (ObjectNode) -> Unit,
    ): ObjectNode =
        PromotionEnvelopeV1Helper.fromLegacyStepFixture(PIPELINE_FILE).also {
            change(it)
            if (resign) PromotionEnvelopeV1Helper.signStep(it)
        }

    /** Copies an envelope v1 push with a fresh `operation_id` and re-signs `plan_sha256` and `payload_sha256`. */
    private fun resignWithNewOp(body: ObjectNode): ObjectNode =
        body.deepCopy().apply {
            put("operation_id", newId())
            PromotionEnvelopeV1Helper.signStep(this)
        }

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
        private const val INVALID_PARAM_TYPE = "pipeline.execution.invalid_parameter_type"
        private const val PIPELINE_CONFLICT = "pipeline.import.version_conflict"
        private const val DEPENDENCY_NOT_RELEASED = "pipeline.release.dependency_not_released"
        private const val ACCEPTED = "auth.promotion.accepted"
        private const val RECEIVE_SERVICE = "co.datapipelines.web.pipelines.PromotionReceiveService"
        private const val CHECK_FAILED = "pipeline.check.failed"
        private const val TARGET_CHANGED = "pipeline.promotion.target_changed"
        private const val DUPLICATE_NAME = "pipeline.validation.duplicate_name"
        private const val PIN_IDENTITY_MISMATCH = "pipeline.promotion.pin_identity_mismatch"

        /** A18's audit store that refuses: the accepted row only, so every other audit write still lands. */
        private val AUDIT_REFUSAL_FUNCTION =
            "CREATE OR REPLACE FUNCTION r3_refuse_accepted() RETURNS trigger LANGUAGE plpgsql AS " +
                "\$\$ BEGIN IF NEW.event = '$ACCEPTED' THEN RAISE EXCEPTION 'r3: the audit store refuses'; END IF; " +
                "RETURN NEW; END \$\$"
        private const val SET_BINDER = "co.datapipelines.web.parameters.ParameterSetPromotion"
        private const val ARTIFACT_BINDER = "co.datapipelines.visualization.ArtifactTransferService"
        private const val RELEASED_AT = "2026-12-02T03:30:31Z"
        private const val TEMPLATE_HASH_ARITY = 8
        private const val HOLD_BOUND_SECONDS = 30L
        private const val PROBE_INTERVAL_MS = 50L

        /** A hash no release carries: the `pins` row of a pipeline this server does not store. */
        private val NO_SUCH_HASH = "0".repeat(64)

        /** The literal files' workspace id, as SQL. */
        private const val WORKSPACE_ID_SQL = "(SELECT id FROM workspaces WHERE name = '$WORKSPACE')"

        /** Each artifact family's native rename refusal (`name_invalid`, `reason` `immutable`). */
        private val RENAME_CODES =
            mapOf(
                Fam.SET to "parameter.validation.name_invalid",
                Fam.CHART to "visualization.validation.name_invalid",
                Fam.DASHBOARD to "dashboard.validation.name_invalid",
            )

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

        /** The envelope v1 row-detail members; a row's answer carries exactly its own. */
        private val ROW_MEMBERS = setOf("reason", "family", "path", "required", "reported")

        /** Stored literal pipeline push from Order 10, reused in Order 11 for exact-replay proof. */
        @Volatile
        private var lastLiteralPipelinePush: ObjectNode? = null

        /** Each level-1 family's object table and version table (A12, A26: every family's rows compared). */
        private val VERSION_TABLES =
            listOf(
                "templates",
                "template_versions",
                "parameter_sets",
                "parameter_set_versions",
                "pipelines",
                "pipeline_versions",
                "visualizations",
                "visualization_versions",
                "dashboards",
                "dashboard_versions",
            )

        private val database = SharedE2e.scratchDatabase("promotion_step_receive_523")
        private val jdbc = LakeReferenceIndexE2eTest.ScratchJdbc(database.jdbcUrl, database.username, database.password)

        private val JWT_SECRET: String = E2eSession.newSecret()
        private val ENCRYPTION_KEY: String = E2eSession.newSecret()
        private val ADMIN_ID: String = UUID.randomUUID().toString()
        private const val ADMIN_EMAIL = "e2e-523-receiver@datapipelines.test"
        private val SERVER_KEY: String = "dpk-523-e2e-server-${UUID.randomUUID()}"
        private val seeded = AtomicBoolean(false)

        /** #1234 — how often the customer's people were queried: H2 calls [tried] for each query of their view. */
        private val trials = AtomicInteger()

        @JvmStatic
        fun tried(): Boolean = trials.incrementAndGet() > 0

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
            // r3: the writer guard's wait raised from its default 5 s, so a hold that waits for two requests and writes
            // between the looks cannot turn into the busy refusal on a loaded box. The holds release well inside it.
            registry.add("datapipelines.release.dependencies.lock-wait-seconds") { "20" }
        }
    }
}

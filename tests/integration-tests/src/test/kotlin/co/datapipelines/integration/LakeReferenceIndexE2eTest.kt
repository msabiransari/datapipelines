package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.integration.E2eSession.asSession
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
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
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.junit.jupiter.SpringExtension
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * #778 — the lake reference index and the promotion-time lake check, end to end (dp-lake design record §7 (1), slice
 * D-A…D-F, versioning §10.5).
 *
 * Two deployments, each on its own scratch database: this class's own context is the AUTHORING source (it releases,
 * imports and backfills), and a hand-booted RECEIVER (authoring off, the pre-shared promotion key) takes the steps. The
 * lake datasource has the same NAME on both; `lk.events` is registered on the source only until the last case.
 *
 * - A release indexes every version it flips, in its transaction; the weakest site decides the version's status.
 * - A scanner that throws rolls the release back: the version stays DRAFT and no scan row exists. The failure is planted
 *   in the DATABASE (a trigger refusing that version's scan row): this module sees only `app`, never the scanner's types.
 * - An import indexes the version it lands; the boot backfill re-indexes what has no row, and a second pass is a no-op
 *   (the backfill bean is reached by NAME and its `backfill()` by reflection, for the same reason).
 * - **The issue's acceptance:** the step reading `lk.events` is refused by a receiver that has not registered it, with
 *   the catalogued 409 naming the pipeline and the table, and the receiver is byte-unchanged; the SAME step lands once
 *   the table is registered there.
 * - #523: a push is ONE step of one family. The templates a measured pipeline pins land first, each a valid step of its
 *   own, and only then is the receiver's fingerprint read; the measured request is a pipeline-ONLY step whose entry
 *   carries one `pins` row per pinned template. Each old batch (templates beside the pipeline, no `run_id`) is also
 *   sent once as it was: `sender_outdated`, nothing stored.
 * - #790: on a FILE-backed lake datasource, a three-part name in the file's own catalog indexes under the one-segment
 *   namespace (the datasource's default catalog is the file's name, not the parser's `memory`).
 * - #791 (the owner's ruling option C): a BARE name the receiver cannot resolve — its registry for the datasource holds
 *   no namespace, or several — is refused like an absent table (state `unresolved`); a position both sides resolve to
 *   DIFFERENT tables lands and is reported (`lake_warnings`), and the warning names the version the batch CARRIED (a
 *   pinned child at its pin, never its current version). Cases 9 to 11 promote through the SENDER'S OWN
 *   `PromotionService` bean (this context's target is the receiver; reached by name and reflection, as
 *   `PromotionTwoDeploymentE2eTest` does): the pinned templates by a press of their own first, then the measured press,
 *   read from the run's tree; 12 and 13 push a hand-built step, because their claim is the receiver's alone. Each
 *   registers its own lake datasource on both servers, so no case depends on another's registrations.
 *
 * Every assertion about what a deployment holds reads its DATABASE, not a service's report.
 */
@ExtendWith(SpringExtension::class)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
@SpringBootTest(
    classes = [DatapipelinesApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
)
@Suppress("LargeClass") // one two-deployment walk over one fixture; a split would boot both servers per piece
class LakeReferenceIndexE2eTest {
    @LocalServerPort
    private var port: Int = 0

    @Autowired
    private lateinit var context: ApplicationContext

    private val mapper = ObjectMapper()
    private val httpClient: HttpClient = HttpClient.newHttpClient()

    @Test
    @Order(1)
    fun `fixture - the lake datasource on both deployments, lk_events registered on the source only`() {
        registerLakeDatasourceOn(port)
        registerLakeDatasourceOn(receiverPort)
        registerEventsTableOn(port)
    }

    @Test
    @Order(2)
    fun `a release indexes the pipeline it flips - the resolved table, and the weakest site's status`() {
        createTemplate(EXACT_TEMPLATE, "SELECT id FROM lk.events")
        createTemplate(BRANCHING_TEMPLATE, "<#if true>SELECT id FROM lk.events<#else>SELECT id FROM lk.retired</#if>")
        val (id, hash) = createPipeline(PIPELINE, listOf("read_exact" to EXACT_TEMPLATE, "read_branch" to BRANCHING_TEMPLATE))
        releaseTemplate(EXACT_TEMPLATE)
        releaseTemplate(BRANCHING_TEMPLATE)
        release(id, hash).first shouldBe 200

        val scan =
            sourceJdbc.row(
                "SELECT status, scanner_version, reasons_json::text AS reasons, version FROM lake_reference_scans WHERE entity_id = '$id'",
            )
        withClue("an <#if> site makes the version PARTIAL: $scan") { scan["status"] shouldBe "partial" }
        scan["version"] shouldBe "1"
        scan["scanner_version"] shouldBe SCANNER_VERSION
        val reasons = mapper.readTree(scan["reasons"])
        // A finding names its site (`node:<id>` / `selector:<name>`) and the construct, never rendered SQL.
        reasons.map { it.path("kind").asText() to it.path("site").asText() } shouldContain ("if" to "node:read_branch")
        reasons.none { it.path("site").asText() == "node:read_exact" } shouldBe true

        // Non-vacuity: at least one resolved row per fixture datasource, both nodes resolving lk.events.
        val resolved =
            sourceJdbc.rows(
                "SELECT node_id, array_to_string(namespace, '.') AS ns, table_name FROM lake_table_references " +
                    "WHERE entity_id = '$id' AND resolved AND datasource_name = '$DATASOURCE' ORDER BY node_id",
            )
        resolved.size shouldBeGreaterThanOrEqual 1
        resolved.map { Triple(it["node_id"], it["ns"], it["table_name"]) } shouldBe
            listOf(Triple("read_branch", "lk", "events"), Triple("read_exact", "lk", "events"))
    }

    @Test
    @Order(2)
    fun `a configured currency selects the lake table indexed on release`() {
        createTemplate(
            REGIONAL_TEMPLATE,
            "SELECT id FROM <#if (org_currency_code!\"\") == \"AED\">lk.events<#else>lk.uncoded</#if> " +
                "WHERE CAST(:org_locale AS VARCHAR) IS NOT NULL AND CAST(:current_date AS DATE) IS NOT NULL",
        )
        val (id, hash) = createPipeline(REGIONAL_PIPELINE, listOf("read_regional" to REGIONAL_TEMPLATE))
        releaseTemplate(REGIONAL_TEMPLATE)
        val (released, body) = release(id, hash)

        withClue("the release must index and land: $body") { released shouldBe 200 }
        withClue(sourceJdbc.rows("SELECT status, reasons_json::text AS reasons FROM lake_reference_scans WHERE entity_id = '$id'")) {
            sourceJdbc.rows(
                "SELECT node_id, array_to_string(namespace, '.') AS ns, table_name FROM lake_table_references " +
                    "WHERE entity_id = '$id' AND resolved",
            ) shouldBe listOf(mapOf("node_id" to "read_regional", "ns" to "lk", "table_name" to "events"))
        }
    }

    @Test
    @Order(2)
    fun `a lake node binding a key an upstream calculator writes releases and indexes its table`() {
        val template = "lk$RUN/events_writer_bind.sql"
        val name = "lk$RUN/lake/events_read_writer_bind"
        createTemplate(template, "SELECT id FROM lk.events WHERE id = :run_fiscal_quarter")
        val (id, hash) = createPipeline(writerPipelineDocument(name, template, "run_fiscal_quarter"))
        releaseTemplate(template)

        val (status, body) = release(id, hash)

        withClue("release response: $body") { status shouldBe 200 }
        assertWriterTableIndexed(id)
    }

    @Test
    @Order(2)
    fun `a calculator shadowing org_locale releases and indexes its lake table from the writer sample`() {
        val template = "lk$RUN/events_writer_shadow_org_locale.sql"
        val name = "lk$RUN/lake/events_read_writer_shadow_org_locale"
        // Multiplying by 2 in a guarded assignment directive verifies the INTEGER writer sample (1) beat the
        // deployment's STRING org_locale ("ar-AE"), which would fail arithmetic rendering.
        createTemplate(template, "<#assign _locale = (org_locale!0) * 2>SELECT id FROM lk.events WHERE id = :org_locale")
        val (id, hash) = createPipeline(writerPipelineDocument(name, template, "org_locale"))
        releaseTemplate(template)

        val (status, body) = release(id, hash)

        withClue("writer-shadow release response: $body") { status shouldBe 200 }
        assertWriterTableIndexed(id)
    }

    @Test
    @Order(2)
    fun `a lake node reading a calculator-written key in a bare directive releases and scans partial`() {
        val template = "lk$RUN/events_writer_directive.sql"
        val name = "lk$RUN/lake/events_read_writer_directive"
        // A bare directive read inside a called macro stays legal under 078 A1 while classifying as partial;
        // without writer-key sampling it fails to render and records unscannable.
        createTemplate(template, "<#macro read_quarter><#local q = run_fiscal_quarter></#macro><@read_quarter/>SELECT id FROM lk.events")
        val (id, hash) = createPipeline(writerPipelineDocument(name, template, "run_fiscal_quarter"))
        releaseTemplate(template)

        val (status, body) = release(id, hash)

        withClue("writer-directive release response: $body") { status shouldBe 200 }
        sourceJdbc.scalar("SELECT status FROM lake_reference_scans WHERE entity_id = '$id' AND version = 1") shouldBe "partial"
        assertWriterTableIndexed(id)
    }

    @Test
    @Order(3)
    fun `a scanner that throws rolls the release back - the version stays DRAFT and no scan row exists`() {
        val (id, hash) = createPipeline(FAILING_PIPELINE, listOf("read_exact" to EXACT_TEMPLATE))
        sourceJdbc.execute(
            "CREATE FUNCTION lk778_planted_scan_failure() RETURNS trigger LANGUAGE plpgsql AS " +
                "${'$'}${'$'} BEGIN RAISE EXCEPTION 'planted scanner failure'; END ${'$'}${'$'}",
        )
        sourceJdbc.execute(
            "CREATE TRIGGER lk778_planted_scan_failure BEFORE INSERT ON lake_reference_scans FOR EACH ROW " +
                "WHEN (NEW.entity_id = '$id') EXECUTE FUNCTION lk778_planted_scan_failure()",
        )
        val (status, body) =
            try {
                release(id, hash)
            } finally {
                sourceJdbc.execute("DROP TRIGGER lk778_planted_scan_failure ON lake_reference_scans")
                sourceJdbc.execute("DROP FUNCTION lk778_planted_scan_failure()")
            }
        withClue("the planted scanner failure must refuse the release: $body") { (status >= 500) shouldBe true }
        sourceJdbc.scalar("SELECT status FROM pipeline_versions WHERE pipeline_id = '$id' AND version = 1") shouldBe "DRAFT"
        sourceJdbc.scalar("SELECT count(*) FROM pipelines WHERE id = '$id' AND current_version IS NOT NULL") shouldBe "0"
        sourceJdbc.scalar("SELECT count(*) FROM lake_reference_scans WHERE entity_id = '$id'") shouldBe "0"
    }

    @Test
    @Order(4)
    fun `an import indexes the version it lands - a same-hash re-import re-indexes it`() {
        val id = pipelineId(PIPELINE)
        sourceJdbc.execute("DELETE FROM lake_reference_scans WHERE entity_id = '$id'")
        val (status, body) = rest("POST", "/api/v1/pipelines/import", mapper.writeValueAsString(pipelinePayload()))
        withClue("the idempotent re-import must answer 200: $body") { status shouldBe 200 }
        sourceJdbc.scalar("SELECT status FROM lake_reference_scans WHERE entity_id = '$id' AND version = 1") shouldBe "partial"
    }

    @Test
    @Order(4)
    fun `importing the calculator-bind pipeline indexes its lake table`() {
        val name = "lk$RUN/lake/events_read_writer_bind"
        val id = pipelineId(name)
        sourceJdbc.execute("DELETE FROM lake_reference_scans WHERE entity_id = '$id'")
        val payload = PromotionEnvelopeV1Helper.stripExportMeta("pipeline", pipelinePayload(name))
        // GET /export uses PipelineResponses.full, which merges DerivedInputs into parameters (#1261); strip derived
        // entries so the portable body matches the stored version's body_hash on re-import.
        (payload.get("parameters") as? ObjectNode)?.remove("run_fiscal_quarter")
        val (status, body) = rest("POST", "/api/v1/pipelines/import", mapper.writeValueAsString(payload))
        withClue("the writer-bind import must answer 200: $body") { status shouldBe 200 }
        sourceJdbc.scalar("SELECT status FROM lake_reference_scans WHERE entity_id = '$id' AND version = 1") shouldBe "exact"
        assertWriterTableIndexed(id)
    }

    @Test
    @Order(5)
    fun `the boot backfill indexes a released version with no scan row once - the second pass is a no-op`() {
        val id = pipelineId(PIPELINE)
        sourceJdbc.execute("DELETE FROM lake_reference_scans WHERE entity_id = '$id'")

        val (scanned, failed) = backfillPass()
        withClue("non-vacuity: the pass must scan the version it lacks") { scanned shouldBeGreaterThanOrEqual 1 }
        failed shouldBe 0
        sourceJdbc.scalar("SELECT count(*) FROM lake_table_references WHERE entity_id = '$id' AND resolved") shouldBe "2"

        backfillPass() shouldBe (0 to 0)
    }

    @Test
    @Order(5)
    fun `the boot backfill re-scans a row an older scanner stored unscannable - the org-key reader is indexed`() {
        val id = pipelineId(REGIONAL_PIPELINE)
        // What version 2 stored for the org-key reader: its references gone, its row unscannable for a render the
        // deployment's own org values now satisfy.
        sourceJdbc.execute("DELETE FROM lake_table_references WHERE entity_id = '$id'")
        sourceJdbc.execute(
            "UPDATE lake_reference_scans SET scanner_version = 2, status = 'unscannable', " +
                "reasons_json = '[{\"site\":\"node:read_regional\",\"kind\":\"render_failed\"," +
                "\"detail\":\"$REGIONAL_TEMPLATE@1\"}]'::jsonb WHERE entity_id = '$id'",
        )
        val stored =
            sourceJdbc.rows(
                "SELECT scanner_version::text AS scanner_version, status FROM lake_reference_scans WHERE entity_id = '$id'",
            )
        withClue("the plant must be one row of what version 2 stored: $stored") {
            stored.size shouldBe 1
            stored.first()["scanner_version"] shouldBe "2"
            stored.first()["status"] shouldBe "unscannable"
        }

        val (scanned, failed) = backfillPass()
        withClue("non-vacuity: the pass must re-scan the row the older scanner stored") { scanned shouldBeGreaterThanOrEqual 1 }
        failed shouldBe 0
        sourceJdbc.scalar("SELECT scanner_version::text FROM lake_reference_scans WHERE entity_id = '$id'") shouldBe SCANNER_VERSION
        sourceJdbc.scalar("SELECT status FROM lake_reference_scans WHERE entity_id = '$id'") shouldNotBe "unscannable"
        sourceJdbc.rows(
            "SELECT node_id, array_to_string(namespace, '.') AS ns, table_name FROM lake_table_references " +
                "WHERE entity_id = '$id' AND resolved",
        ) shouldBe listOf(mapOf("node_id" to "read_regional", "ns" to "lk", "table_name" to "events"))

        backfillPass() shouldBe (0 to 0)
    }

    @Test
    @Order(6)
    fun `a step reading a lake table the receiver has not registered is refused, naming pipeline and table`() {
        landPinnedTemplates(PIPELINE)
        val before = receiverFingerprint()
        assertOutdated(batch())

        val (status, body) = pushStep(pipelineStep())

        withClue("the receiver must refuse the step: $body") { status shouldBe 409 }
        val error = body.path("error")
        error.path("code").asText() shouldBe "pipeline.promotion.lake_table_unavailable"
        val unavailable = error.path("details").path("unavailable")
        val rows = unavailable.map { it.path("node_id").asText() to it }.toMap()
        rows.keys shouldBe setOf("read_branch", "read_exact")
        rows.getValue("read_exact").let { row ->
            row.path("family").asText() shouldBe "pipeline"
            row.path("name").asText() shouldBe PIPELINE
            row.path("version").asInt() shouldBe 1
            row.path("datasource").asText() shouldBe DATASOURCE
            row.path("table").asText() shouldBe "lk.events"
            row.path("state").asText() shouldBe "absent"
            row.path("via").isArray shouldBe true
        }
        error.path("details").path("unavailable_truncated").asBoolean() shouldBe false
        withClue("a refused step leaves the receiver byte-unchanged") { receiverFingerprint() shouldBe before }
    }

    @Test
    @Order(7)
    fun `the same step lands once the receiver registers the table - and is indexed there`() {
        registerEventsTableOn(receiverPort)
        assertOutdated(batch())

        val (status, body) = pushStep(pipelineStep())

        withClue("the receiver must accept the step now: $body") { status shouldBe 200 }
        val id = pipelineId(PIPELINE)
        receiverJdbc.scalar("SELECT status FROM pipeline_versions WHERE pipeline_id = '$id' AND version = 1") shouldBe "RELEASED"
        receiverJdbc.scalar("SELECT status FROM lake_reference_scans WHERE entity_id = '$id' AND version = 1") shouldBe "partial"
    }

    @Test
    @Order(8)
    fun `a file-backed lake datasource - a three-part name in the file's own catalog indexes under the one-segment namespace`() {
        val catalog = "f790$RUN"
        val database = Files.createTempDirectory("lake-790-it").resolve("$catalog.db")
        val (registered, registration) =
            rest(
                "POST",
                "/api/v1/datasources",
                """{"name": "$FILE_DATASOURCE", "display_name": "790 file lake", "dialect": "LAKE",
                   "jdbc_url": "jdbc:duckdb:${database.toAbsolutePath()}", "credential": {"kind": "none"}}""",
            )
        withClue("the file-backed lake datasource must register: $registration") { registered shouldBe 201 }
        createTemplate(FILE_TEMPLATE, "SELECT id FROM $catalog.lk.events")
        val (id, hash) = createPipeline(FILE_PIPELINE, listOf("read_file" to FILE_TEMPLATE), source = FILE_DATASOURCE)
        releaseTemplate(FILE_TEMPLATE)
        release(id, hash).first shouldBe 200

        val row =
            sourceJdbc.row(
                "SELECT written_catalog, resolved::text AS resolved, array_to_string(namespace, '.') AS ns, table_name " +
                    "FROM lake_table_references WHERE entity_id = '$id' AND datasource_name = '$FILE_DATASOURCE'",
            )
        withClue("the file's catalog names the one-segment namespace: $row") {
            row shouldBe mapOf("written_catalog" to catalog, "resolved" to "true", "ns" to "lk", "table_name" to "events")
        }
        sourceJdbc.scalar("SELECT scanner_version::text FROM lake_reference_scans WHERE entity_id = '$id'") shouldBe SCANNER_VERSION
    }

    /**
     * #791's case 9, split by #792: between two deployments of this version the real press no longer reaches the step —
     * the sender's lake question refuses it before the first push (a); the receiver's own per-step refusal is still real
     * and still answers the step the runner WOULD have sent (b). One shared setup, each method runnable alone.
     */
    @Test
    @Order(9)
    fun `#791 case 9 (a) - a bare name the receiver's EMPTY registry cannot resolve - the real press is refused before any push`() {
        assertRefusedBeforeAnyPush(bareCase("a", receiver = emptyList()))
    }

    @Test
    @Order(9)
    fun `#791 case 9 (b) - the same step posted to the receiver - its own refusal, one unresolved row, nothing written`() {
        assertReceiverStillRefuses(bareCase("a", receiver = emptyList()))
    }

    @Test
    @Order(10)
    fun `#791 case 10 (a) - a bare name the receiver's registry of SEVERAL namespaces cannot resolve - refused before any push`() {
        assertRefusedBeforeAnyPush(bareCase("b", receiver = listOf("north" to "events", "south" to "other")))
    }

    @Test
    @Order(10)
    fun `#791 case 10 (b) - the same step posted to the receiver - its own refusal, one unresolved row, nothing written`() {
        assertReceiverStillRefuses(bareCase("b", receiver = listOf("north" to "events", "south" to "other")))
    }

    @Test
    @Order(11)
    @Suppress("LongMethod") // one two-server story: release, re-pin, promote, then the two steps, the audit and the receiver read together
    fun `#791 another namespace on the receiver lands and warns - the pinned child at its PIN, in a step of its own`() {
        val datasource = "lk791c_$RUN"
        lakeDatasourceOnBoth(
            datasource,
            source = listOf("north" to "events", "north" to "events_next"),
            receiver =
                listOf("south" to "events"),
        )
        val child = releasedBareReader(datasource, "c_child")
        // The child's version 2 reads ANOTHER bare name; the parent still pins version 1.
        val nextTemplate = "lk$RUN/791c_events_next.sql"
        createTemplate(nextTemplate, "SELECT id FROM events_next")
        releaseTemplate(nextTemplate)
        val childId = pipelineId(child)
        val (updated, updateBody) =
            rest(
                "PUT",
                "/api/v1/pipelines/$childId",
                mapper.writeValueAsString(pipelineDocument(child, listOf("read_events" to nextTemplate), datasource)),
                mapOf("If-Match" to currentHash(childId)),
            )
        withClue("the child's second draft must save: $updateBody") { updated shouldBe 200 }
        val (_, draft) = rest("GET", "/api/v1/pipelines/$childId")
        release(childId, draft.path("data").path("body_hash").asText()).first shouldBe 200
        sourceJdbc.scalar("SELECT current_version::text FROM pipelines WHERE id = '$childId'") shouldBe "2"

        val parentTemplate = "lk$RUN/791c_parent.sql"
        createTemplate(parentTemplate, "SELECT id FROM events")
        releaseTemplate(parentTemplate)
        val parent = "lk$RUN/lake/791c_parent"
        val runChild =
            mapOf(
                "id" to "run_child",
                "description" to "run the child at its pin",
                "type" to "PIPELINE",
                "pipeline" to mapOf("name" to child, "version" to 1),
                "depends_on" to emptyList<String>(),
            )
        val (parentId, parentHash) = createPipeline(parent, listOf("read_events" to parentTemplate), datasource, listOf(runChild))
        release(parentId, parentHash).first shouldBe 200
        promoteTemplatesFirst(bareTemplate("c_child"), parentTemplate)
        val baseline = acceptedAuditBaseline()

        val tree = mapper.valueToTree<JsonNode>(promoteThroughSender(pipelines = listOf(parent)))

        withClue("the press: $tree") {
            tree.path("state").asText() shouldBe "completed"
            tree.path("planned_steps").asInt() shouldBe 2
            tree.path("applied").size() shouldBe 2
        }
        // C with release 1 alone (a dependency's step ends at the number used, A3), then P with release 1.
        val steps = tree.path("applied").toList()
        steps.map { step ->
            step.path("objects").map { listOf(step.path("family").asText(), it.path("id").asText(), it.path("versions").toString()) }
        } shouldBe listOf(listOf(listOf("pipeline", childId, "[1]")), listOf(listOf("pipeline", parentId, "[1]")))
        val warned = listOf(child, parent)
        steps.forEachIndexed { index, step ->
            val warnings = step.path("lake_warnings")
            withClue("step ${index + 1}'s own warnings: $warnings") {
                warnings.path("compared").asBoolean() shouldBe true
                warnings.path("total").asInt() shouldBe 1
                warnings.path("rows").map { row ->
                    listOf(
                        row.path("name").asText(),
                        row.path("version").asText(),
                        row.path("node_id").asText(),
                        row.path("sender").path("namespace").toString(),
                        row.path("target").path("namespace").toString(),
                        row.path("written").path("table").asText(),
                    )
                } shouldBe listOf(listOf(warned[index], "1", "read_events", """["north"]""", """["south"]""", "events"))
            }
        }
        steps.sumOf { it.path("lake_warnings").path("total").asInt() } shouldBe 2
        receiverJdbc.scalar("SELECT status FROM pipeline_versions WHERE pipeline_id = '$childId' AND version = 1") shouldBe "RELEASED"
        receiverJdbc.scalar("SELECT status FROM pipeline_versions WHERE pipeline_id = '$parentId' AND version = 1") shouldBe "RELEASED"
        receiverJdbc.scalar("SELECT count(*) FROM pipeline_versions WHERE pipeline_id = '$childId' AND version = 2") shouldBe "0"
        receiverJdbc.scalar("SELECT count(*) FROM lake_table_references WHERE entity_id = '$childId' AND version = 2") shouldBe "0"
        val audits = acceptedAuditSince(baseline, expected = 2)
        audits.zip(listOf(childId, parentId)).forEach { (audit, id) ->
            withClue("the receiver's audit row: $audit") {
                audit.path("objects").size() shouldBe 1
                audit.path("family").asText() shouldBe "pipeline"
                audit
                    .path("objects")
                    .path(0)
                    .path("identity")
                    .path(0)
                    .asText() shouldBe id
                audit.path("lake_compared").asBoolean() shouldBe true
                audit.path("lake_warnings").asInt() shouldBe 1
            }
        }
    }

    @Test
    @Order(12)
    fun `#791 a sender row whose resolved namespace is EMPTY refuses the step 400, nothing written`() {
        val datasource = "lk791d_$RUN"
        lakeDatasourceOnBoth(datasource, source = listOf("north" to "events"), receiver = listOf("north" to "events"))
        val pipeline = releasedBareReader(datasource, "d")
        landPinnedTemplates(pipeline)
        val emptyNamespace =
            mapper.readTree(
                """{"family": "pipeline", "name": "$pipeline", "version": 1, "node_id": "read_events", "datasource": "$datasource",
                   "written": {"catalog": null, "schema": null, "table": "events"}, "resolved": {"namespace": [], "table": "events"}}""",
            )
        val before = receiverFingerprint()
        assertOutdated(batch(pipeline).also { it.putArray("lake_references").add(emptyNamespace.deepCopy()) })
        val step = pipelineStep(pipeline)
        step.putArray("lake_references").add(emptyNamespace)
        PromotionEnvelopeV1Helper.signStep(step)

        val (status, body) = pushStep(step)

        withClue("the empty namespace must refuse: $body") { status shouldBe 400 }
        val error = body.path("error")
        error.path("code").asText() shouldBe "pipeline.execution.invalid_parameter_type"
        error.path("details").path("reason").asText() shouldBe "wrong_type"
        error.path("details").path("path").asText() shouldBe "lake_references[0].resolved.namespace"
        error.path("details").path("expected").asText() shouldBe "a non-empty array"
        receiverFingerprint() shouldBe before
    }

    @Test
    @Order(13)
    fun `#791 the older sender - no list - is refused on a bare name the receiver cannot resolve, then lands not compared`() {
        val datasource = "lk791e_$RUN"
        lakeDatasourceOnBoth(datasource, source = listOf("north" to "events"), receiver = emptyList())
        val pipeline = releasedBareReader(datasource, "e")
        landPinnedTemplates(pipeline)
        val before = receiverFingerprint()
        assertOutdated(batch(pipeline))

        val (refused, refusal) = pushStep(pipelineStep(pipeline))

        withClue("the receiver must refuse the bare name: $refusal") { refused shouldBe 409 }
        refusal.path("error").path("code").asText() shouldBe "pipeline.promotion.lake_table_unavailable"
        assertOneUnresolvedRow(mapper.convertValue(refusal.path("error").path("details"), Map::class.java), pipeline)
        receiverFingerprint() shouldBe before

        registerEventsTableOn(receiverPort, datasource, "north", "events")
        assertOutdated(batch(pipeline))
        val (landed, applied) = pushStep(pipelineStep(pipeline, includeLakeReferences = false))

        withClue("the receiver must accept the step now: $applied") { landed shouldBe 200 }
        applied.path("data").path("lake_warnings") shouldBe mapper.readTree("""{"compared":false,"total":0,"rows":[]}""")

        // The handback's count: no fixture of this class writes an unresolved CATALOG-AND-SCHEMA name (kind (a)).
        val kindA =
            "SELECT count(*) FROM lake_table_references " +
                "WHERE NOT resolved AND written_catalog IS NOT NULL AND written_schema IS NOT NULL"
        println("#791 kind (a) rows: source=${sourceJdbc.scalar(kindA)} receiver=${receiverJdbc.scalar(kindA)}")
        sourceJdbc.scalar(kindA) shouldBe "0"
        receiverJdbc.scalar(kindA) shouldBe "0"
    }

    @Test
    @Order(20)
    fun `#1291 a STAGED pipeline reading an unregistered table is refused, and nothing of its step is stored`() {
        val datasource = "lk1291a_$RUN"
        lakeDatasourceOnBoth(datasource, source = listOf("north" to "events"), receiver = emptyList())
        val pipeline = releasedReader(datasource, "1291a", "SELECT id FROM north.events")
        val operation = UUID.randomUUID().toString()
        val (template, step) = stagedOperation(operation, pinnedTemplateEntries(pipeline), pipelineStep(pipeline))
        pushStep(template).first shouldBe 200

        assertStagedRefusal(step, operation, family = "pipeline", name = pipeline, site = "node_id" to "read_events")
    }

    @Test
    @Order(21)
    fun `#1291 a STAGED parameter set whose picker reads an unregistered table is refused the same way`() {
        val datasource = "lk1291b_$RUN"
        registerLakeDatasourceOn(port, datasource)
        registerEventsTableOn(port, datasource, "north", "events")
        // The receiver's engine can RUN the picker (the table is in its database file), so §4's probe passes: only the
        // registry can say that the table is not one this deployment serves.
        val database = Files.createTempDirectory("lake-1291-it").resolve("f1291$RUN.db")
        DriverManager.getConnection("jdbc:duckdb:${database.toAbsolutePath()}").use { connection ->
            connection.createStatement().use {
                it.execute("CREATE SCHEMA north")
                it.execute("CREATE TABLE north.events AS SELECT 1 AS id")
            }
        }
        registerLakeDatasourceOn(receiverPort, datasource, url = "jdbc:duckdb:${database.toAbsolutePath()}")
        val (set, exported) = releasedPickerSet(datasource, "1291b", PICKER_SQL)
        val templates = templateEntries(exported)
        val operation = UUID.randomUUID().toString()
        val (template, step) = stagedOperation(operation, templates, parameterSetStep(exported))
        pushStep(template).first shouldBe 200

        assertStagedRefusal(step, operation, family = "parameter_set", name = set, site = "selector" to "region")
    }

    @Test
    @Order(22)
    fun `#1291 a STAGED release resolved to another table is staged, its warning counted, and no index row exists for it`() {
        val datasource = "lk1291c_$RUN"
        lakeDatasourceOnBoth(datasource, source = listOf("north" to "events"), receiver = listOf("south" to "events"))
        val pipeline = releasedReader(datasource, "1291c", "SELECT id FROM events")
        val senderRow =
            mapper.readTree(
                """[{"family": "pipeline", "name": "$pipeline", "version": 1, "node_id": "read_events", "datasource": "$datasource",
                    "written": {"catalog": null, "schema": null, "table": "events"},
                    "resolved": {"namespace": ["north"], "table": "events"}}]""",
            ) as ArrayNode
        val operation = UUID.randomUUID().toString()
        val measured = pipelineStep(pipeline).also { it.set<JsonNode>("lake_references", senderRow) }
        val (template, step) = stagedOperation(operation, pinnedTemplateEntries(pipeline), measured)
        pushStep(template).first shouldBe 200
        val baseline = acceptedAuditBaseline()

        val (status, body) = pushStep(step)

        withClue("the staged step: $body") { status shouldBe 200 }
        val receipt = body.path("data")
        receipt.path("counts").path("staged").asInt() shouldBe 1
        receipt.path("lake_warnings").path("compared").asBoolean() shouldBe true
        receipt.path("lake_warnings").path("total").asInt() shouldBe 1
        receipt.path("lake_warnings").path("rows").map {
            it.path("sender").path("namespace").toString() to it.path("target").path("namespace").toString()
        } shouldBe listOf("""["north"]""" to """["south"]""")
        val audit = acceptedAuditSince(baseline, expected = 1).single()
        audit.path("lake_compared").asBoolean() shouldBe true
        audit.path("lake_warnings").asInt() shouldBe 1
        assertStagedOnly(pipelineId(pipeline))
    }

    @Test
    @Order(23)
    fun `#1291 lake_references absent or null - a STAGED step is judged, and reports that nothing was compared`() {
        listOf("absent", "null").forEach { form ->
            val datasource = "lk1291d${form}_$RUN"
            lakeDatasourceOnBoth(datasource, source = listOf("north" to "events"), receiver = listOf("south" to "events"))
            val pipeline = releasedReader(datasource, "1291d_$form", "SELECT id FROM events")
            val operation = UUID.randomUUID().toString()
            val measured = pipelineStep(pipeline, includeLakeReferences = false)
            val (template, step) = stagedOperation(operation, pinnedTemplateEntries(pipeline), measured)
            if (form == "null") step.putNull("lake_references") // an absent and a null member have ONE digest: the absent one's
            pushStep(template).first shouldBe 200
            val baseline = acceptedAuditBaseline()

            val (status, body) = pushStep(step)

            withClue("$form: $body") {
                status shouldBe 200
                body.path("data").path("lake_warnings") shouldBe mapper.readTree("""{"compared":false,"total":0,"rows":[]}""")
                acceptedAuditSince(baseline, expected = 1).single().path("lake_compared").asBoolean() shouldBe false
            }
            assertStagedOnly(pipelineId(pipeline))
        }
    }

    @Test
    @Order(24)
    fun `793 resident dashboard pin survives a fresh eligible pipeline replay after lake unregister`() {
        val datasource = "lk793eligible_$RUN"
        lakeDatasourceOnBoth(datasource, source = listOf("north" to "events"), receiver = listOf("north" to "events"))
        val pipeline = releasedReader(datasource, "793eligible", "SELECT id FROM north.events")
        landPinnedTemplates(pipeline)
        val step = pipelineStep(pipeline)
        assertLandingChangesContent(step, "eligible")
        assertEligibleVersion("pipeline_versions", "pipeline_id", step)
        val dashboard = dashboardPinning(pipeline, step, "resident", staged = false)
        assertLandingChangesContent(dashboard, "eligible")
        assertDashboardPin(dashboard, pipeline, step)

        unregisterReceiverEvents(datasource)

        assertUnchangedReplay(pipelineStep(pipeline), "eligible")
        assertEligibleVersion("pipeline_versions", "pipeline_id", step)
        assertDashboardPin(dashboard, pipeline, step)
    }

    @Test
    @Order(24)
    fun `793 staged pipeline replay stays staged after lake unregister`() {
        val datasource = "lk793staged_$RUN"
        lakeDatasourceOnBoth(datasource, source = listOf("north" to "events"), receiver = listOf("north" to "events"))
        val pipeline = releasedReader(datasource, "793staged", "SELECT id FROM north.events")
        landPinnedTemplates(pipeline)
        val step = stagedCopy(pipelineStep(pipeline))
        assertLandingChangesContent(step, "staged")
        assertStagedOnly(pipelineId(pipeline))

        unregisterReceiverEvents(datasource)

        assertUnchangedReplay(stagedCopy(pipelineStep(pipeline)), "staged")
        assertStagedOnly(pipelineId(pipeline))
    }

    @Test
    @Order(24)
    fun `793 absent pipeline release has no via and both dashboards need its exact pin`() {
        val datasource = "lk793missing_$RUN"
        lakeDatasourceOnBoth(datasource, source = listOf("north" to "events"), receiver = listOf("north" to "events"))
        val pipeline = releasedReader(datasource, "793missing", "SELECT id FROM north.events")
        landPinnedTemplates(pipeline)
        val first = pipelineStep(pipeline)
        assertLandingChangesContent(first, "eligible")
        val resident = dashboardPinning(pipeline, first, "older_pin", staged = false)
        assertLandingChangesContent(resident, "eligible")

        releaseSecondReader(pipeline, datasource)
        val second = pipelineStep(pipeline)
        second.entry().path("version").asInt() shouldBe 2
        val eligible = dashboardPinning(pipeline, second, "eligible", staged = false)
        val staged = dashboardPinning(pipeline, second, "staged", staged = true)
        unregisterReceiverEvents(datasource)

        assertMissingLakeVersion(second, pipeline, datasource)
        listOf(eligible, staged).forEach { dashboard ->
            assertReceiverRefusal(dashboard, "dashboard.release.dependency_not_released")
                .path("details")
                .path("pin") shouldBe mapper.readTree("""{"family":"pipeline","key":"$pipeline","version":2}""")
        }
        assertDashboardPin(resident, pipeline, first)

        registerEventsTableOn(receiverPort, datasource, "north", "events")
        assertLandingChangesContent(pipelineStep(pipeline), "eligible")
        assertEligibleVersion("pipeline_versions", "pipeline_id", second)
        assertLandingChangesContent(freshOperation(eligible), "eligible")
        assertDashboardPin(eligible, pipeline, second)
        assertLandingChangesContent(freshOperation(staged), "staged")
        assertStagedDashboardPin(staged, second)
    }

    private fun releaseSecondReader(
        pipeline: String,
        datasource: String,
    ) {
        val id = pipelineId(pipeline)
        val document = pipelineDocument(pipeline, listOf("read_events" to "lk$RUN/793missing_events.sql"), datasource)
        document.put("description", "second lake release")
        val (status, draft) = rest("PUT", "/api/v1/pipelines/$id", document.toString(), mapOf("If-Match" to currentHash(id)))
        withClue("the source must create a second draft: ${draft.path("error").path("code")}") { status shouldBe 200 }
        release(id, draft.path("data").path("body_hash").asText()).first shouldBe 200
    }

    private fun dashboardPinning(
        pipeline: String,
        step: ObjectNode,
        tag: String,
        staged: Boolean,
    ): ObjectNode {
        val pipelineEntry = step.entry()
        val version = pipelineEntry.path("version").asInt()
        val document = """{"name":"lk$RUN/lake/793_$tag","display_name":"Lake dashboard",
            "sources":[{"name":"src","pipeline":{"name":"$pipeline","version":$version},"parameters":{}}],
            "visualizations":[],"layout":{"grid":[]}}"""
        val (created, body) = rest("POST", "/api/v1/dashboards", document)
        withClue("the source dashboard must create: ${body.path("error").path("code")}") { created shouldBe 201 }
        val id = body.path("data").path("id").asText()
        val hash = body.path("data").path("body_hash").asText()
        rest("POST", "/api/v1/dashboards/$id/release", headers = mapOf("If-Match" to hash)).first shouldBe 200
        val (status, exported) = rest("GET", "/api/v1/dashboards/$id/export")
        status shouldBe 200
        val payload = PromotionEnvelopeV1Helper.stripExportMeta("dashboard", exported.path("data").path("dashboard").deepCopy())
        val entry =
            PromotionEnvelopeV1Helper.buildEntry(
                identity = listOf(id),
                version = payload.path("version").asInt(),
                bodyHash = payload.path("body_hash").asText(),
                payload = payload,
                pins = listOf(pipelineWirePin(step)),
            )
        return PromotionEnvelopeV1Helper.buildStep(WORKSPACE, "dashboard", listOf(entry), sourceEnv = "lk-src", stageRequired = staged)
    }

    private fun pipelineWirePin(step: ObjectNode): ObjectNode =
        step.entry().let { entry ->
            PromotionEnvelopeV1Helper.buildPin(
                "pipeline",
                listOf(entry.path("identity").single().asText()),
                entry.path("version").asInt(),
                entry.path("body_hash").asText(),
            )
        }

    private fun JsonNode.entry(): JsonNode = path("entries").single()

    private fun stagedCopy(step: ObjectNode): ObjectNode = PromotionEnvelopeV1Helper.signStep(step.put("stage_required", true))

    private fun freshOperation(step: ObjectNode): ObjectNode =
        PromotionEnvelopeV1Helper.signStep(step.deepCopy().put("operation_id", UUID.randomUUID().toString()))

    private fun unregisterReceiverEvents(datasource: String) {
        rest("DELETE", "/api/v1/datasources/$datasource/tables/north/events", target = receiverPort).first shouldBe 204
        receiverJdbc.scalar("SELECT count(*) FROM lake_tables WHERE datasource_id = '$datasource' AND name = 'events'") shouldBe "0"
    }

    private fun assertLandingChangesContent(
        step: ObjectNode,
        visibility: String,
    ) {
        val before = receiverFingerprint(includeStaging = true)
        val receipt = acceptedReceipt(step, visibility)
        val count = if (visibility == "staged") "staged" else "added"
        receipt.path("counts").path(count).asInt() shouldBe 1
        receiverFingerprint(includeStaging = true) shouldNotBe before
    }

    private fun assertUnchangedReplay(
        step: ObjectNode,
        visibility: String,
    ) {
        val before = receiverFingerprint(includeStaging = true)
        val receipt = acceptedReceipt(step, visibility)
        receipt.path("counts").path("unchanged").asInt() shouldBe 1
        receipt.path("counts").path("added").asInt() shouldBe 0
        receiverFingerprint(includeStaging = true) shouldBe before
    }

    private fun acceptedReceipt(
        step: ObjectNode,
        visibility: String,
    ): JsonNode {
        val (status, body) = pushStep(step)
        withClue("expected accepted ${step.path("family").asText()} step: ${body.path("error").path("code")}") { status shouldBe 200 }
        val receipt = body.path("data")
        receipt.path("operation_id") shouldBe step.path("operation_id")
        val outcome =
            receipt
                .path("objects")
                .single()
                .path("outcomes")
                .single()
        outcome.path("version") shouldBe step.entry().path("version")
        outcome.path("body_hash") shouldBe step.entry().path("body_hash")
        outcome.path("visibility").asText() shouldBe visibility
        return receipt
    }

    private fun assertEligibleVersion(
        table: String,
        idColumn: String,
        step: ObjectNode,
    ) {
        val entry = step.entry()
        val id = entry.path("identity").single().asText()
        val version = entry.path("version").asInt()
        receiverJdbc.row("SELECT status, body_hash FROM $table WHERE $idColumn = '$id' AND version = $version") shouldBe
            mapOf("status" to "RELEASED", "body_hash" to entry.path("body_hash").asText())
    }

    private fun assertDashboardPin(
        dashboard: ObjectNode,
        pipeline: String,
        step: ObjectNode,
    ) {
        assertEligibleVersion("dashboard_versions", "dashboard_id", dashboard)
        val id =
            dashboard
                .entry()
                .path("identity")
                .single()
                .asText()
        val stored =
            receiverJdbc.scalar(
                "SELECT (body_json #> '{sources,0,pipeline}')::text FROM dashboard_versions WHERE dashboard_id = '$id'",
            )
        mapper.readTree(stored) shouldBe mapper.readTree("""{"name":"$pipeline","version":${step.entry().path("version").asInt()}}""")
    }

    private fun assertStagedDashboardPin(
        dashboard: ObjectNode,
        pipeline: ObjectNode,
    ) {
        val entry = dashboard.entry()
        val id = entry.path("identity").single().asText()
        val row =
            receiverJdbc.row(
                "SELECT body_hash, pins_json::text FROM promotion_staged_version " +
                    "WHERE workspace_id = '$WORKSPACE_ID' AND family = 'dashboard' " +
                    "AND canonical_identity = '${id.length}:$id' AND version = 1",
            )
        row.getValue("body_hash") shouldBe entry.path("body_hash").asText()
        mapper.readTree(row.getValue("pins_json")).single() shouldBe pipelineWirePin(pipeline)
        receiverJdbc.scalar("SELECT count(*) FROM dashboard_versions WHERE dashboard_id = '$id'") shouldBe "0"
    }

    private fun assertMissingLakeVersion(
        step: ObjectNode,
        pipeline: String,
        datasource: String,
    ) {
        val details = assertReceiverRefusal(step, "pipeline.promotion.lake_table_unavailable").path("details")
        details.path("unavailable").single() shouldBe
            mapper.readTree(
                """{"family":"pipeline","name":"$pipeline","version":2,"node_id":"read_events",
                "datasource":"$datasource","table":"north.events","state":"absent","via":[]}""",
            )
        details.path("unavailable_truncated").asBoolean() shouldBe false
    }

    private fun assertReceiverRefusal(
        step: ObjectNode,
        code: String,
    ): JsonNode {
        val before = receiverFingerprint(includeStaging = true)
        val (status, body) = pushStep(step)
        val error = body.path("error")
        withClue("expected $code, received ${error.path("code")}") { status shouldBe 409 }
        error.path("code").asText() shouldBe code
        receiverFingerprint(includeStaging = true) shouldBe before
        val operation = step.path("operation_id").asText()
        val key = "workspace_id = '$WORKSPACE_ID' AND operation_id = '$operation'"
        receiverJdbc.scalar("SELECT count(*) FROM promotion_receipt WHERE $key") shouldBe "0"
        receiverJdbc.scalar("SELECT coalesce(max(next_expected_step), 1) FROM promotion_receive WHERE $key") shouldBe "1"
        return error
    }

    @Test
    @Order(14)
    fun `the receiver with no currency code indexes the guarded fallback table`() {
        registerEventsTableOn(receiverPort, table = "uncoded")
        landPinnedTemplates(REGIONAL_PIPELINE)

        val (status, body) = pushStep(pipelineStep(REGIONAL_PIPELINE))
        withClue(body) { status shouldBe 200 }
        val id = pipelineId(REGIONAL_PIPELINE)
        receiverJdbc.rows(
            "SELECT node_id, array_to_string(namespace, '.') AS ns, table_name FROM lake_table_references " +
                "WHERE entity_id = '$id' AND resolved",
        ) shouldBe listOf(mapOf("node_id" to "read_regional", "ns" to "lk", "table_name" to "uncoded"))
    }

    @Test
    @Order(15)
    fun `a mandatory currency bind imports on the configured deployment and is refused by promotion receive`() {
        val template = "lk$RUN/events_currency.sql"
        val name = "lk$RUN/lake/events_read_currency"
        createTemplate(template, "SELECT id FROM lk.events WHERE CAST(:org_currency_code AS VARCHAR) = 'AED'")
        val (id, hash) = createPipeline(name, listOf("read_currency" to template))
        releaseTemplate(template)
        release(id, hash).first shouldBe 200
        val (imported, importedBody) = rest("POST", "/api/v1/pipelines/import", mapper.writeValueAsString(pipelinePayload(name)))
        withClue(importedBody) { imported shouldBe 200 }

        landPinnedTemplates(name)
        val before = receiverFingerprint()
        val (refused, body) = pushStep(pipelineStep(name))
        withClue(body) { refused shouldBe 409 }
        val error = body.path("error")
        error.path("code").asText() shouldBe "pipeline.import.context_key_missing"
        error.path("details").path("missing_context_keys").map { it.asText() } shouldBe listOf("org_currency_code")
        receiverFingerprint() shouldBe before
    }

    @Test
    @Order(16)
    fun `live calculator discovery shows the locale on both servers and the code only where configured`() {
        val always =
            listOf("org_currency_name", "org_currency_symbol", "org_fiscal_start_date", "org_week_start", "org_timezone", "org_locale")

        orgKeysViaMcp(port) shouldBe always + "org_currency_code"
        orgKeysViaMcp(receiverPort) shouldBe always
    }

    private fun orgKeysViaMcp(target: Int): List<String> {
        val (status, minted) =
            rest("POST", "/api/v1/auth/api-keys", """{"name":"locale-discovery","kind":"mcp","role":"promoter"}""", target = target)
        status shouldBe 201
        val request =
            HttpRequest
                .newBuilder(URI.create("http://localhost:$target/mcp"))
                .header("DP-API-Key", minted.path("data").path("key").asText())
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(
                    HttpRequest.BodyPublishers.ofString(
                        """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"calculators_list","arguments":{}}}""",
                    ),
                ).build()
        val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())
        response.statusCode() shouldBe 200
        val envelope =
            response
                .body()
                .lineSequence()
                .map { it.removePrefix("data:").trim() }
                .first { it.startsWith("{\"jsonrpc\"") }
        val result = mapper.readTree(envelope).path("result")
        result.path("isError").asBoolean(false) shouldBe false
        val payload =
            mapper.readTree(
                result
                    .path("content")
                    .path(0)
                    .path("text")
                    .asText(),
            )
        return payload.path("context_keys").path("org").map { it.asText() }
    }

    // ---- #791 helpers ----------------------------------------------------------------------------

    /** The lake datasource [name] on both deployments, each with its own registry (namespace to table). */
    private fun lakeDatasourceOnBoth(
        name: String,
        source: List<Pair<String, String>>,
        receiver: List<Pair<String, String>>,
    ) {
        registerLakeDatasourceOn(port, name)
        registerLakeDatasourceOn(receiverPort, name)
        source.forEach { (namespace, table) -> registerEventsTableOn(port, name, namespace, table) }
        receiver.forEach { (namespace, table) -> registerEventsTableOn(receiverPort, name, namespace, table) }
    }

    /** The template [releasedBareReader] makes for [tag]. */
    private fun bareTemplate(tag: String): String = "lk$RUN/791${tag}_events.sql"

    /** A RELEASED pipeline of one node `read_events` reading the BARE name `events` from [datasource]; answers its name. */
    private fun releasedBareReader(
        datasource: String,
        tag: String,
    ): String {
        val template = bareTemplate(tag)
        createTemplate(template, "SELECT id FROM events")
        releaseTemplate(template)
        val name = "lk$RUN/lake/791${tag}_events_read"
        val (id, hash) = createPipeline(name, listOf("read_events" to template), datasource)
        release(id, hash).first shouldBe 200
        return name
    }

    /**
     * #523 §H: the templates the measured pipeline pins are promoted FIRST, by a press of their own through the real
     * sender; it must complete with one applied step per template, so the measured press plans the pipeline alone.
     */
    private fun promoteTemplatesFirst(vararg templates: String) {
        val tree = mapper.valueToTree<JsonNode>(promoteThroughSender(templates = templates.toList()))
        withClue("the templates' own press: $tree") {
            tree.path("state").asText() shouldBe "completed"
            tree.path("applied").map { it.path("family").asText() } shouldBe templates.map { "template" }
        }
    }

    /**
     * The SENDER's own `promote` (#523 §C: workspace, actor, lensed, the five families' names) on this context's bean,
     * as the administrator; answers the run's `asTree()`. A refusal before the run is rethrown as itself.
     */
    private fun promoteThroughSender(
        templates: List<String> = emptyList(),
        pipelines: List<String> = emptyList(),
    ): Map<*, *> {
        val service = context.getBean(Class.forName("co.datapipelines.web.pipelines.PromotionService"))
        val lists = List(FAMILY_LISTS) { List::class.java }
        val method =
            service.javaClass.getMethod(
                "promote",
                UUID::class.java,
                String::class.java,
                UUID::class.java,
                java.lang.Boolean.TYPE,
                *lists.toTypedArray(),
            )
        val run =
            try {
                method.invoke(
                    service,
                    WORKSPACE_ID,
                    WORKSPACE,
                    UUID.fromString(ADMIN_USER_ID),
                    false,
                    templates,
                    emptyList<String>(),
                    pipelines,
                    emptyList<String>(),
                    emptyList<String>(),
                    emptyList<String>(),
                )
            } catch (e: java.lang.reflect.InvocationTargetException) {
                throw e.targetException
            }
        return run.javaClass.getMethod("asTree").invoke(run) as Map<*, *>
    }

    /** #792 — one shared setup of #791's case 9 or 10: the pipeline, and the receiver's fingerprint and audit baseline after it. */
    private class BareCase(
        val pipeline: String,
        val fingerprint: Map<String, String>,
        val baseline: Long,
    )

    /**
     * The setup of #791's case [tag] ONCE per run, whichever of its two methods runs first: the lake datasource on both
     * servers (the source registers `north.events`, the receiver [receiver]), the released bare reader, its pinned
     * template landed by a press of its own; then the receiver's fingerprint and audit baseline.
     */
    private fun bareCase(
        tag: String,
        receiver: List<Pair<String, String>>,
    ): BareCase =
        synchronized(bareCases) {
            bareCases.getOrPut(tag) {
                val datasource = "lk791${tag}_$RUN"
                lakeDatasourceOnBoth(datasource, source = listOf("north" to "events"), receiver = receiver)
                val pipeline = releasedBareReader(datasource, tag)
                promoteTemplatesFirst(bareTemplate(tag))
                BareCase(pipeline, receiverFingerprint(), acceptedAuditBaseline())
            }
        }

    /**
     * (a) the real press: refused BEFORE any push with `pipeline.promotion.lake_table_unavailable` — `total` 1, one
     * offender, state `unresolved`, `details.table` `events`, the pipeline's id, name and version, its node — and the
     * receiver is byte-unchanged with no accepted row since the setup.
     */
    private fun assertRefusedBeforeAnyPush(case: BareCase) {
        val refusal = runCatching { promoteThroughSender(pipelines = listOf(case.pipeline)) }.exceptionOrNull()
        val thrown = withClue("the press is refused before any push") { refusal.shouldNotBeNull() }
        val code = thrown.javaClass.getMethod("getCode").invoke(thrown) as String
        val details = mapper.valueToTree<JsonNode>(thrown.javaClass.getMethod("getDetails").invoke(thrown))
        withClue("the refusal: $code $details") {
            code shouldBe "pipeline.promotion.lake_table_unavailable"
            details.path("total").asInt() shouldBe 1
            details.path("listed").asInt() shouldBe 1
            val offenders = details.path("offenders")
            offenders.size() shouldBe 1
            val offender = offenders.path(0)
            offender.path("category").asText() shouldBe "lake_table_unavailable"
            offender.path("family").asText() shouldBe "pipeline"
            offender.path("id").asText() shouldBe pipelineId(case.pipeline)
            offender.path("name").asText() shouldBe case.pipeline
            offender.path("version").asInt() shouldBe 1
            offender.path("details").path("table").asText() shouldBe "events"
            offender.path("details").path("state").asText() shouldBe "unresolved"
            offender.path("details").path("node_id").asText() shouldBe "read_events"
        }
        withClue("a press refused before any push leaves the receiver byte-unchanged") { receiverFingerprint() shouldBe case.fingerprint }
        acceptedAuditSince(case.baseline) shouldBe emptyList()
    }

    /**
     * (b) the receiver's own refusal, still real: the step the runner would have sent for the pipeline (built from the
     * source's real export, its pinned template landed by the setup) answers #791's 409 — one `unresolved` row for
     * `events`, its node, a `via`, not truncated — and the receiver is byte-unchanged with no accepted row.
     */
    private fun assertReceiverStillRefuses(case: BareCase) {
        val (status, body) = pushStep(pipelineStep(case.pipeline))

        withClue("the receiver must refuse the step: $body") {
            status shouldBe 409
            body.path("error").path("code").asText() shouldBe "pipeline.promotion.lake_table_unavailable"
        }
        assertOneUnresolvedRow(mapper.convertValue(body.path("error").path("details"), Map::class.java), case.pipeline)
        receiverFingerprint() shouldBe case.fingerprint
        acceptedAuditSince(case.baseline) shouldBe emptyList()
    }

    /** One `unresolved` row for the bare `events` of [pipeline]'s node, with its `via`; not truncated. */
    private fun assertOneUnresolvedRow(
        details: Map<*, *>,
        pipeline: String,
    ) {
        val tree = mapper.valueToTree<JsonNode>(details)
        withClue("the refusal's details: $tree") {
            val unavailable = tree.path("unavailable")
            unavailable.size() shouldBe 1
            val row = unavailable.path(0)
            row.path("name").asText() shouldBe pipeline
            row.path("table").asText() shouldBe "events"
            row.path("state").asText() shouldBe "unresolved"
            row.path("node_id").asText() shouldBe "read_events"
            row.path("via").isArray shouldBe true
            tree.path("unavailable_truncated").asBoolean() shouldBe false
        }
    }

    /** A RELEASED pipeline of one node `read_events` running [sql] on [datasource]; answers its name. */
    private fun releasedReader(
        datasource: String,
        tag: String,
        sql: String,
    ): String {
        val template = "lk$RUN/${tag}_events.sql"
        createTemplate(template, sql)
        releaseTemplate(template)
        val name = "lk$RUN/lake/${tag}_events_read"
        val (id, hash) = createPipeline(name, listOf("read_events" to template), datasource)
        release(id, hash).first shouldBe 200
        return name
    }

    /** A RELEASED set of one picker `region` running [sql] on [datasource]; its name and the source's export. */
    private fun releasedPickerSet(
        datasource: String,
        tag: String,
        sql: String,
    ): Pair<String, JsonNode> {
        val template = "lk$RUN/${tag}_picker.sql"
        createTemplate(template, sql)
        releaseTemplate(template)
        val name = "lk$RUN/lake/${tag}_filters"
        val source = mapOf("template" to mapOf("id" to template, "version" to 1), "datasource" to datasource)
        val region = mapOf("name" to "region", "label" to "Region", "type" to "STRING", "kind" to "SELECT", "required" to false)
        val document =
            mapOf(
                "name" to name,
                "display_name" to "1291 filters",
                "description" to "lake picker",
                "parameters" to listOf(region + ("cardinality" to "SINGLE") + ("source" to source)),
            )
        val (created, body) = rest("POST", "/api/v1/parameter-sets", mapper.writeValueAsString(document))
        withClue("the set must create: $body") { created shouldBe 201 }
        val id = body.path("data").path("id").asText()
        val hash = sourceJdbc.scalar("SELECT body_hash FROM parameter_set_versions WHERE parameter_set_id = '$id' AND version = 1")
        rest("POST", "/api/v1/parameter-sets/$id/release", headers = mapOf("If-Match" to hash)).first shouldBe 200
        val (exported, export) = rest("GET", "/api/v1/parameter-sets/$id/export")
        withClue("the set must export: $export") { exported shouldBe 200 }
        return name to export.path("data")
    }

    /** The set's step, built from the source's export as the sender ships it. */
    private fun parameterSetStep(exported: JsonNode): ObjectNode {
        val payload = PromotionEnvelopeV1Helper.stripExportMeta("parameter_set", exported.path("parameter_set").deepCopy<ObjectNode>())
        val entry =
            PromotionEnvelopeV1Helper.buildEntry(
                identity = listOf(payload.path("id").asText()),
                version = payload.path("version").asInt(),
                bodyHash = payload.path("body_hash").asText(),
                payload = payload,
                pins =
                    exported.path("templates").map {
                        PromotionEnvelopeV1Helper.buildPin("template", listOf(it.path("id").asText()), 1, it.path("body_hash").asText())
                    },
            )
        return PromotionEnvelopeV1Helper.buildStep(WORKSPACE, "parameter_set", listOf(entry), sourceEnv = "lk-src")
    }

    private fun pinnedTemplateEntries(pipeline: String): List<ObjectNode> = templateEntries(export(pipeline))

    private fun templateEntries(exported: JsonNode): List<ObjectNode> =
        exported.path("templates").map { template ->
            val payload = PromotionEnvelopeV1Helper.stripExportMeta("template", template.deepCopy<ObjectNode>())
            PromotionEnvelopeV1Helper.buildEntry(
                identity = listOf(payload.path("id").asText()),
                version = payload.path("version").asInt(),
                bodyHash = payload.path("body_hash").asText(),
                payload = payload,
                pins = emptyList(),
            )
        }

    /** One operation of two STAGED steps: the pinned templates, then [measured] — signed over one plan. */
    private fun stagedOperation(
        operationId: String,
        templates: List<ObjectNode>,
        measured: ObjectNode,
    ): Pair<ObjectNode, ObjectNode> {
        val first = PromotionEnvelopeV1Helper.buildStep(WORKSPACE, "template", templates, sourceEnv = "lk-src", operationId = operationId)
        first.put("stage_required", true)
        measured.put("operation_id", operationId).put("step_id", 2).put("stage_required", true)
        val (one, two) = PromotionEnvelopeV1Helper.signPlan(listOf(first, measured))
        return one to two
    }

    /** [step], the operation's second, answers the lake refusal of ONE absent table, and stores nothing. */
    private fun assertStagedRefusal(
        step: ObjectNode,
        operationId: String,
        family: String,
        name: String,
        site: Pair<String, String>,
    ) {
        val content = receiverFingerprint()
        val baseline = acceptedAuditBaseline()

        val (status, body) = pushStep(step)

        withClue("the staged step must be refused: $body") {
            status shouldBe 409
            body.path("error").path("code").asText() shouldBe "pipeline.promotion.lake_table_unavailable"
            val row =
                body
                    .path("error")
                    .path("details")
                    .path("unavailable")
                    .single()
            row.path("family").asText() shouldBe family
            row.path("name").asText() shouldBe name
            row.path("table").asText() shouldBe "north.events"
            row.path("state").asText() shouldBe "absent"
            row.path(site.first).asText() shouldBe site.second
        }
        val operation = "FROM promotion_staged_version WHERE source_operation_id = '$operationId'"
        receiverJdbc.scalar("SELECT count(*) $operation AND family = '$family'") shouldBe "0"
        receiverJdbc.scalar("SELECT string_agg(step_id::text, ',') FROM promotion_receipt WHERE operation_id = '$operationId'") shouldBe "1"
        receiverJdbc.scalar("SELECT next_expected_step FROM promotion_receive WHERE operation_id = '$operationId'") shouldBe "2"
        acceptedAuditSince(baseline) shouldBe emptyList()
        receiverFingerprint() shouldBe content
    }

    /** The release of [entityId] is one staged row on the receiver: no runtime version, and no row of the lake index. */
    private fun assertStagedOnly(entityId: String) {
        receiverJdbc.scalar("SELECT count(*) FROM promotion_staged_version WHERE canonical_identity::text LIKE '%$entityId%'") shouldBe "1"
        receiverJdbc.scalar("SELECT count(*) FROM pipeline_versions WHERE pipeline_id = '$entityId'") shouldBe "0"
        receiverJdbc.scalar("SELECT count(*) FROM lake_reference_scans WHERE entity_id = '$entityId'") shouldBe "0"
        receiverJdbc.scalar("SELECT count(*) FROM lake_table_references WHERE entity_id = '$entityId'") shouldBe "0"
    }

    /** The receiver's highest audit row id so far: the baseline [acceptedAuditSince] counts from. */
    private fun acceptedAuditBaseline(): Long = receiverJdbc.scalar("SELECT coalesce(max(id), 0)::text FROM audit_log").toLong()

    /**
     * The details of the receiver's `auth.promotion.accepted` rows written after [baseline], oldest first. Audit rows may
     * land after the reply, so [expected] rows are polled for; with 0 expected, one read after the press.
     */
    private fun acceptedAuditSince(
        baseline: Long,
        expected: Int = 0,
    ): List<JsonNode> {
        val sql =
            "SELECT details_json::text FROM audit_log WHERE event = 'auth.promotion.accepted' AND id > $baseline ORDER BY id"
        val deadline =
            System.nanoTime() +
                java.time.Duration
                    .ofSeconds(AUDIT_WAIT_SECONDS)
                    .toNanos()
        while (true) {
            val rows = receiverJdbc.rows(sql).map { mapper.readTree(it.values.first()) }
            if (rows.size >= expected || System.nanoTime() >= deadline) return rows
            Thread.sleep(AUDIT_POLL_MILLIS)
        }
    }

    private fun currentHash(id: String): String =
        sourceJdbc.scalar(
            "SELECT v.body_hash FROM pipeline_versions v JOIN pipelines p ON p.id = v.pipeline_id " +
                "WHERE p.id = '$id' AND v.version = p.current_version",
        )

    // ---- fixture helpers ----------------------------------------------------------------------

    private fun rest(
        method: String,
        path: String,
        body: String? = null,
        headers: Map<String, String> = emptyMap(),
        target: Int = port,
    ): Pair<Int, JsonNode> {
        var request = given().port(target).contentType(ContentType.JSON).asSession(SESSION)
        headers.forEach { (name, value) -> request = request.header(name, value) }
        if (body != null) request = request.body(body)
        val sent = request.`when`()
        val response =
            when (method) {
                "POST" -> sent.post(path)
                "PUT" -> sent.put(path)
                "DELETE" -> sent.delete(path)
                else -> sent.get(path)
            }.then().extract()
        val text = response.asString()
        return response.statusCode() to (if (text.isBlank()) mapper.createObjectNode() else mapper.readTree(text))
    }

    private fun registerLakeDatasourceOn(
        target: Int,
        name: String = DATASOURCE,
        url: String = "jdbc:duckdb::memory:",
    ) {
        val (status, body) =
            rest(
                "POST",
                "/api/v1/datasources",
                """{"name": "$name", "display_name": "778 lake", "dialect": "LAKE",
                   "jdbc_url": "$url", "credential": {"kind": "none"}}""",
                target = target,
            )
        withClue("the lake datasource must register: $body") { status shouldBe 201 }
    }

    private fun registerEventsTableOn(
        target: Int,
        datasource: String = DATASOURCE,
        namespace: String = "lk",
        table: String = "events",
    ) {
        val (status, body) =
            rest(
                "POST",
                "/api/v1/datasources/$datasource/tables",
                """{"namespace": ["$namespace"], "name": "$table", "format": "parquet", """ +
                    """"location": "file://${eventsParquet.toAbsolutePath()}"}""",
                target = target,
            )
        withClue("$namespace.$table must register on $datasource: $body") { status shouldBe 201 }
    }

    private fun createTemplate(
        id: String,
        body: String,
    ) {
        val (status, created) =
            rest(
                "POST",
                "/api/v1/templates",
                """{"id": "$id", "dialect": "LAKE", "display_name": "778 lake read", "description": "lake reference index E2E",
                   "imports": [], "body": ${mapper.writeValueAsString(body)}}""",
            )
        withClue("template $id must create: $created") { status shouldBe 201 }
    }

    /**
     * Creates a DRAFT pipeline of one independent DQL node per (node id, template), then [extraNodes] as given (#791: a
     * PIPELINE node); answers its id and draft body hash.
     */
    private fun createPipeline(
        name: String,
        nodes: List<Pair<String, String>>,
        source: String = DATASOURCE,
        extraNodes: List<Map<String, Any?>> = emptyList(),
    ): Pair<String, String> = createPipeline(pipelineDocument(name, nodes, source, extraNodes))

    private fun createPipeline(document: ObjectNode): Pair<String, String> {
        val (status, created) =
            rest(
                "POST",
                "/api/v1/pipelines",
                mapper.writeValueAsString(document),
            )
        withClue("pipeline ${document.path("name").asText()} must create: $created") { status shouldBe 201 }
        val data = created.path("data")
        return data.path("id").asText() to data.path("draft").path("body_hash").asText()
    }

    /** The pipeline document [createPipeline] sends; the last DQL node answers the caller, the others stage into tempdb. */
    private fun pipelineDocument(
        name: String,
        nodes: List<Pair<String, String>>,
        source: String,
        extraNodes: List<Map<String, Any?>> = emptyList(),
    ): ObjectNode {
        val document = mapper.createObjectNode().put("name", name)
        val array = document.putArray("nodes")
        nodes.forEachIndexed { index, (nodeId, template) ->
            array
                .addObject()
                .put("id", nodeId)
                .put("description", "read the lake events")
                .put("type", "DQL")
                .put("source", source)
                .also { node ->
                    node.putObject("template").put("id", template).put("version", 1)
                    // One caller node per pipeline: every node before the last stages into tempdb.
                    if (index == nodes.lastIndex) {
                        node.putObject("output").put("target", "caller")
                    } else {
                        node.putObject("output").put("target", "tempdb").put("table", "stg_$nodeId")
                    }
                    node.putArray("depends_on")
                }
        }
        extraNodes.forEach { array.add(mapper.valueToTree<JsonNode>(it)) }
        return document
    }

    private fun writerPipelineDocument(
        name: String,
        template: String,
        contextKey: String,
    ): ObjectNode {
        val calculator =
            mapOf(
                "id" to "quarter",
                "description" to "Calculate the fiscal quarter of a fixed date",
                "type" to "CALCULATOR",
                "kind" to "fiscal_quarter",
                "inputs" to mapOf("date" to "2026-12-11", "fiscal_start" to "09-15"),
                "context_key" to contextKey,
                "depends_on" to emptyList<String>(),
            )
        val document = pipelineDocument(name, listOf("read_events" to template), DATASOURCE, extraNodes = listOf(calculator))
        document
            .path("nodes")
            .first()
            .withArrayProperty("depends_on")
            .add("quarter")
        return document
    }

    private fun assertWriterTableIndexed(id: String) {
        sourceJdbc.rows(
            "SELECT node_id, array_to_string(namespace, '.') AS ns, table_name FROM lake_table_references " +
                "WHERE entity_id = '$id' AND resolved",
        ) shouldBe listOf(mapOf("node_id" to "read_events", "ns" to "lk", "table_name" to "events"))
    }

    /** Releases the DRAFT template [id] v1 through its own route, at its stored hash (the legacy cascade flag is gone, #876 r3). */
    private fun releaseTemplate(id: String) {
        val hash =
            sourceJdbc.scalar(
                "SELECT tv.body_hash FROM template_versions tv JOIN templates t ON t.id = tv.template_id " +
                    "WHERE t.name = '$id' AND tv.version = 1",
            )
        val (status, body) = rest("POST", "/api/v1/templates/release", """{"name": "$id"}""", mapOf("If-Match" to hash))
        withClue("template $id must release: $body") { status shouldBe 200 }
    }

    /** Releases the pipeline's draft alone, no flag and no plan: every template it pins must already be RELEASED. */
    private fun release(
        id: String,
        hash: String,
    ): Pair<Int, JsonNode> {
        val response =
            given()
                .port(port)
                .asSession(SESSION)
                .header("If-Match", hash)
                .`when`()
                .post("/api/v1/pipelines/$id/release")
                .then()
                .extract()
        return response.statusCode() to mapper.readTree(response.asString())
    }

    /** One `LakeReferenceBackfill.backfill()` pass on this context's bean: (scanned, failed). */
    private fun backfillPass(): Pair<Int, Int> {
        val bean = context.getBean("lakeReferenceBackfill")
        val outcome = bean.javaClass.getMethod("backfill").invoke(bean)

        fun count(getter: String) = outcome.javaClass.getMethod(getter).invoke(outcome) as Int
        return count("getScanned") to count("getFailed")
    }

    private fun pipelineId(name: String): String = sourceJdbc.scalar("SELECT id::text FROM pipelines WHERE name = '$name'")

    /** The source's export of [name], as the sender ships it: body + id, version, body_hash, server fields stripped. */
    private fun export(name: String = PIPELINE): JsonNode {
        val (status, body) = rest("GET", "/api/v1/pipelines/${pipelineId(name)}/export")
        withClue("the export must answer: $body") { status shouldBe 200 }
        return body.path("data")
    }

    private fun pipelinePayload(name: String = PIPELINE): ObjectNode {
        val payload = export(name).path("pipeline").deepCopy<ObjectNode>()
        listOf("status", "owner", "created_at", "updated_at", "current_version", "draft").forEach { payload.remove(it) }
        return payload
    }

    /** The OLD §10.4 batch, as a sender before #523 wrote it: the pipeline's pinned templates beside the pipeline, no `run_id`. */
    private fun batch(name: String = PIPELINE): ObjectNode {
        val exported = export(name)
        return envelope().also { batch ->
            batch.set<JsonNode>("templates", exported.path("templates"))
            batch.set<JsonNode>("pipelines", mapper.createArrayNode().add(pipelinePayload(name)))
        }
    }

    /** A level-1 step's envelope (#523 §A): every arm written and empty, a canonical `run_id` unless [runId] is null. */
    private fun envelope(runId: String? = null): ObjectNode =
        mapper
            .createObjectNode()
            .put("source_env", "lk-src")
            .put("key_fingerprint", "e2e-fingerprint")
            .put("workspace", WORKSPACE)
            .also { body ->
                if (runId != null) {
                    body.put("run_id", runId)
                    STEP_ARMS.forEach { body.putArray(it) }
                }
            }

    /**
     * The measured request (envelope v1): a pipeline-ONLY step carrying one `pins` row per template it pins.
     */
    private fun pipelineStep(
        name: String = PIPELINE,
        includeLakeReferences: Boolean = true,
    ): ObjectNode {
        val wirePins =
            export(name).path("templates").map { template ->
                PromotionEnvelopeV1Helper.buildPin(
                    "template",
                    listOf(template.path("id").asText()),
                    template.path("version").asInt(),
                    template.path("body_hash").asText(),
                )
            }
        val payload = PromotionEnvelopeV1Helper.stripExportMeta("pipeline", pipelinePayload(name))
        val entry =
            PromotionEnvelopeV1Helper.buildEntry(
                identity = listOf(payload.path("id").asText()),
                version = payload.path("version").asInt(),
                bodyHash = payload.path("body_hash").asText(),
                payload = payload,
                pins = wirePins,
            )
        return PromotionEnvelopeV1Helper.buildStep(
            workspace = WORKSPACE,
            family = "pipeline",
            entries = listOf(entry),
            sourceEnv = "lk-src",
            lakeReferences = if (includeLakeReferences) mapper.createArrayNode() else null,
        )
    }

    /** Each template [name] pins, landed on the receiver as a valid envelope v1 step of its OWN. */
    private fun landPinnedTemplates(name: String) {
        export(name).path("templates").forEach { template ->
            val payload = PromotionEnvelopeV1Helper.stripExportMeta("template", template.deepCopy<ObjectNode>())
            val entry =
                PromotionEnvelopeV1Helper.buildEntry(
                    identity = listOf(payload.path("id").asText()),
                    version = payload.path("version").asInt(),
                    bodyHash = payload.path("body_hash").asText(),
                    payload = payload,
                    pins = emptyList(),
                )
            val step =
                PromotionEnvelopeV1Helper.buildStep(
                    workspace = WORKSPACE,
                    family = "template",
                    entries = listOf(entry),
                    sourceEnv = "lk-src",
                )
            val (status, body) = pushStep(step)
            withClue("template ${template.path("id").asText()} must land as its own step: $body") { status shouldBe 200 }
        }
    }

    /** The old body sent once AS IT WAS: `sender_outdated`, and the receiver byte-unchanged. */
    private fun assertOutdated(old: ObjectNode) {
        val before = receiverFingerprint()
        val (status, body) = pushStep(old)
        withClue("an old batch must be refused as outdated: $body") {
            status shouldBe 409
            body.path("error").path("code").asText() shouldBe "pipeline.promotion.sender_outdated"
        }
        receiverFingerprint() shouldBe before
    }

    private fun pushStep(body: JsonNode): Pair<Int, JsonNode> {
        val request =
            HttpRequest
                .newBuilder(URI.create("http://localhost:$receiverPort/api/v1/promotion/push"))
                .header("Content-Type", "application/json")
                .header(PROMOTION_HEADER, SERVER_KEY)
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                .build()
        val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())
        return response.statusCode() to mapper.readTree(response.body())
    }

    /** Every content table a batch could write, hashed row by row (byte order, so the two reads compare exactly). */
    private fun receiverFingerprint(includeStaging: Boolean = false): Map<String, String> =
        (CONTENT_TABLES + if (includeStaging) RECEIVER_PROOF_TABLES else emptyList()).associateWith { table ->
            receiverJdbc.scalar(
                "SELECT count(*) || ':' || coalesce(md5(string_agg(t::text, '|' ORDER BY t::text COLLATE \"C\")), '') FROM $table t",
            )
        }

    companion object {
        private const val PROMOTION_HEADER = "DP-Promotion-Key"
        private val RUN: String = UUID.randomUUID().toString().substring(0, 8)
        private val WORKSPACE = "lk_$RUN"
        private val WORKSPACE_ID: UUID = UUID.nameUUIDFromBytes(WORKSPACE.toByteArray(Charsets.UTF_8))
        private const val AUDIT_WAIT_SECONDS = 10L
        private const val AUDIT_POLL_MILLIS = 100L

        /** The five name lists of `PromotionService.promote` (templates, parameter sets, pipelines, charts, dashboards). */
        private const val FAMILY_LISTS = 6

        /** #1291 — a picker over a lake table, in the three columns a SELECT source answers. */
        private const val PICKER_SQL =
            "SELECT CAST(id AS VARCHAR) AS value, CAST(id AS VARCHAR) AS display_value, FALSE AS is_default FROM north.events ORDER BY 1"

        /** Every arm a level-1 step writes, each present even when empty (#523 §A). */
        private val STEP_ARMS = listOf("templates", "parameter_sets", "pipelines", "endpoints", "visualizations", "dashboards")
        private val DATASOURCE = "lk778_$RUN"
        private val EXACT_TEMPLATE = "lk$RUN/events_exact.sql"
        private val BRANCHING_TEMPLATE = "lk$RUN/events_branching.sql"
        private val PIPELINE = "lk$RUN/lake/events_read"
        private val FAILING_PIPELINE = "lk$RUN/lake/events_read_failing"
        private val REGIONAL_TEMPLATE = "lk$RUN/events_regional.sql"
        private val REGIONAL_PIPELINE = "lk$RUN/lake/events_read_regional"
        private val FILE_DATASOURCE = "lk790_$RUN"

        /** #792 — #791's cases 9 and 10, each set up once per run (by tag). */
        private val bareCases = HashMap<String, BareCase>()

        private val FILE_TEMPLATE = "lk$RUN/events_file.sql"
        private val FILE_PIPELINE = "lk$RUN/lake/events_read_file"

        private val CONTENT_TABLES =
            listOf(
                "templates",
                "template_versions",
                "pipelines",
                "pipeline_versions",
                "lake_reference_scans",
                "lake_table_references",
                "lake_tables",
            )

        private val RECEIVER_PROOF_TABLES = listOf("dashboards", "dashboard_versions", "promotion_staged_version")

        /** `LakeReferenceScanService.SCANNER_VERSION` — spelled here, since this module cannot import it. */
        private const val SCANNER_VERSION = "3"

        private val sourceDb = SharedE2e.scratchDatabase("lake_reference_778_src")
        private val receiverDb = SharedE2e.scratchDatabase("lake_reference_778_recv")
        private val sourceJdbc = ScratchJdbc(sourceDb.jdbcUrl, sourceDb.username, sourceDb.password)
        private val receiverJdbc = ScratchJdbc(receiverDb.jdbcUrl, receiverDb.username, receiverDb.password)

        private val JWT_SECRET: String = E2eSession.newSecret()
        private val ENCRYPTION_KEY: String = E2eSession.newSecret()
        private val ADMIN_USER_ID: String = UUID.randomUUID().toString()
        private const val ADMIN_EMAIL = "e2e-778@datapipelines.test"
        private val SESSION: String get() = E2eSession.jwt(JWT_SECRET, ADMIN_USER_ID, ADMIN_EMAIL, workspace = WORKSPACE)
        private val SERVER_KEY: String = "dpk-778-e2e-server-${UUID.randomUUID()}"

        private var receiver: ConfigurableApplicationContext? = null
        private var receiverPort: Int = 0
        private lateinit var eventsParquet: Path

        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) {
            registry.add("management.server.port") { "0" }
            registry.add("spring.datasource.url") { sourceDb.jdbcUrl }
            registry.add("spring.datasource.username") { sourceDb.username }
            registry.add("spring.datasource.password") { sourceDb.password }
            registry.add("datapipelines.redis.password") { "" }
            registry.add("datapipelines.redis.host") { SharedE2e.redisHost }
            registry.add("datapipelines.redis.port") { SharedE2e.redisPort }
            registry.add("datapipelines.jwt.secret") { JWT_SECRET }
            registry.add("datapipelines.db.encryption-key") { ENCRYPTION_KEY }
            registry.add("datapipelines.auth.local.enabled") { "true" }
            registry.add("datapipelines.auth.base-url") { "http://localhost:8080" }
            registry.add("datapipelines.org.locale") { "AR-ae" }
            registry.add("datapipelines.org.timezone") { "Asia/Dubai" }
            registry.add("datapipelines.org.currency.code") { "AED" }
            // #791 — this context is the SENDER of cases 9 to 11: its target is the receiver, booted in [bootReceiver]
            // before these suppliers are read (the two keys `PromotionTwoDeploymentE2eTest` passes its dev deployment).
            registry.add("datapipelines.deployment.promotion.target.base-url") { "http://localhost:$receiverPort" }
            registry.add("datapipelines.deployment.promotion.target.server-key") { SERVER_KEY }
        }

        /**
         * The receiver, booted BEFORE the authoring context (a receiver refuses to boot beside a draft, and the source
         * makes some), on its own fresh database; both deployments' auth rows are seeded once their Flyway has run —
         * the source's in the first case's context, which is up by then.
         */
        @BeforeAll
        @JvmStatic
        fun bootReceiver() {
            eventsParquet = Files.createTempDirectory("lake-778-it").resolve("events.parquet")
            DriverManager.getConnection("jdbc:duckdb:").use { connection ->
                connection.createStatement().use {
                    it.execute("COPY (SELECT 1 AS id) TO '${eventsParquet.toAbsolutePath()}' (FORMAT PARQUET)")
                }
            }
            val context =
                SpringApplicationBuilder(DatapipelinesApplication::class.java).run(
                    "--server.port=0",
                    "--management.server.port=0",
                    "--spring.datasource.url=${receiverDb.jdbcUrl}",
                    "--spring.datasource.username=${receiverDb.username}",
                    "--spring.datasource.password=${receiverDb.password}",
                    "--datapipelines.redis.password=",
                    "--datapipelines.redis.host=${SharedE2e.redisHost}",
                    "--datapipelines.redis.port=${SharedE2e.redisPort}",
                    "--datapipelines.jwt.secret=$JWT_SECRET",
                    "--datapipelines.db.encryption-key=$ENCRYPTION_KEY",
                    "--datapipelines.auth.local.enabled=true",
                    "--datapipelines.auth.base-url=http://localhost:8080",
                    "--datapipelines.posture=development",
                    "--datapipelines.env=lk-receiver",
                    "--datapipelines.deployment.authoring-enabled=false",
                    "--datapipelines.deployment.promotion.server-key=$SERVER_KEY",
                )
            receiver = context
            receiverPort = Integer.parseInt(checkNotNull(context.environment.getProperty("local.server.port")))
            seed(receiverJdbc)
        }

        @AfterAll
        @JvmStatic
        fun closeReceiver() {
            receiver?.close()
        }

        /** The admin user and the one workspace, under the same names and ids on both deployments. */
        fun seed(jdbc: ScratchJdbc) {
            jdbc.execute(
                SharedE2e.withHumanDirectory(
                    "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) " +
                        "VALUES ('$ADMIN_USER_ID', '$ADMIN_EMAIL', 'E2E 778', 'test', 'e2e-778-sub', TRUE, TRUE) ON CONFLICT DO NOTHING",
                ),
            )
            val id = UUID.nameUUIDFromBytes(WORKSPACE.toByteArray(Charsets.UTF_8)).toString()
            jdbc.execute("INSERT INTO workspaces (id, name, display_name) VALUES ('$id', '$WORKSPACE', 'Lake 778') ON CONFLICT DO NOTHING")
            jdbc.execute(
                "INSERT INTO workspace_members (workspace_id, user_id, role) VALUES ('$id', '$ADMIN_USER_ID', 'workspace_admin') " +
                    "ON CONFLICT DO NOTHING",
            )
        }

        /** The source's auth rows go in once, after its context (and so its Flyway) is up — see [sourceSeeded]. */
        private val sourceSeeded = AtomicBoolean(false)
    }

    /** The source's auth rows, once per class, as soon as its context (and so its schema) is up. */
    @BeforeEach
    fun seedSource() {
        if (sourceSeeded.compareAndSet(false, true)) seed(sourceJdbc)
    }

    /** A tiny JDBC reader: what a deployment holds is a DATABASE fact. */
    class ScratchJdbc(
        private val url: String,
        private val user: String,
        private val password: String,
    ) {
        fun scalar(sql: String): String = row(sql).values.first()

        fun row(sql: String): Map<String, String> = rows(sql).also { check(it.isNotEmpty()) { "no row for: $sql" } }.first()

        fun rows(sql: String): List<Map<String, String>> =
            DriverManager.getConnection(url, user, password).use { connection ->
                connection.createStatement().use { statement -> statement.executeQuery(sql).use(::readAll) }
            }

        private fun readAll(rs: java.sql.ResultSet): List<Map<String, String>> {
            val out = ArrayList<Map<String, String>>()
            while (rs.next()) {
                out += (1..rs.metaData.columnCount).associate { i -> rs.metaData.getColumnLabel(i) to (rs.getString(i) ?: "") }
            }
            return out
        }

        fun execute(sql: String) {
            DriverManager.getConnection(url, user, password).use { connection -> connection.createStatement().use { it.execute(sql) } }
        }
    }
}

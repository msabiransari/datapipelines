package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.integration.E2eSession.asSession
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.withClue
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.junit.jupiter.SpringExtension
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.SecureRandom
import java.sql.DriverManager
import java.util.Base64
import java.util.UUID

/**
 * The L1c acceptance (#10 L1c, the spec's §12): a REAL visualization export envelope travels — REST export, REST
 * import (whole, idempotent, the C29 refusal with its templates staying), and a promotion batch received by a REAL
 * receiver deployment — and the two transfer families land whole inside the receive's ONE transaction, or not at
 * all. The eight cases mirror [ParameterSetTransferE2eTest]'s; the mould's order numbers are kept. The L1c-c round
 * adds Orders 10–13: the receive's refused-dashboard rollback witnessed end to end for the first time (A1 —
 * earlier members land, the dashboard refuses on landing, every preceding write is absent; a positive control
 * lands the same members without the dashboard), and the aggregate batch ceiling proven both ways (A2 — two
 * individually valid dashboards whose pins together exceed the configured ceiling refuse whole; a genuine batch
 * at exactly the ceiling lands whole).
 *
 * ## Promotion in steps (#523)
 * Orders 1 to 4 are the IMPORT route's controls and do not move. The promotion Orders push ONE step at a time —
 * one family's arm, a `run_id`, every entry with its hand-written `pins` — and every object that must land first
 * has its dependencies sent first, as steps of their own (R3's order). What landed stays: a later refusing step
 * undoes nothing, so Orders 10 and 11 are one Order. No count of entries refuses a step (O19): the batch-wide
 * ceiling of Order 12 is retired, and its per-document half is kept — one dashboard over 51 charts, authored on a
 * source configured for 60, is refused by its family on the step exactly as on the import route.
 *
 * ## Three deployments, because ids are global (P24)
 * The artifact tables' ids are PRIMARY KEYS of the whole server (C29), so a kept id can land only once per
 * database: the source (which authors and exports), the import target (authoring on — the import is not an
 * authoring write), and the promotion receiver (authoring off, the pre-shared key). One scratch database each.
 * What landed in the receiver is asserted against its DATABASE, not against its own report.
 *
 * ## Releases are seeded by SQL (the L2 precedent)
 * No visualization can be RELEASED through the REST verb until L4 (the evidence gate refuses by design), so the
 * fixtures create drafts over REST and stamp `status='RELEASED'` + `current_version` by SQL — exactly the rows a
 * real release writes (V42's columns, the CHECKs included).
 */
@ExtendWith(SpringExtension::class)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
@Suppress("LargeClass") // one ordered three-deployment scenario; splitting it would boot the three apps twice
@SpringBootTest(
    classes = [DatapipelinesApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    // #760: two aggregate batches export 105 source payloads; rate limiting is tested separately.
    properties = [
        "datapipelines.rate-limit.requests-per-second=100000",
        "datapipelines.rate-limit.requests-per-minute=1000000",
        // #523 Charts 12: the SOURCE authors a 51-chart dashboard; the receiver and the import target keep the default 50.
        "datapipelines.visualization.max-visualizations-per-dashboard=60",
    ],
)
class VisualizationTransferE2eTest {
    @LocalServerPort
    private var port: Int = 0

    private val mapper = ObjectMapper()

    private val httpClient: HttpClient = HttpClient.newHttpClient()

    /** REST on the SOURCE deployment. */
    private fun rest(
        method: String,
        path: String,
        session: String,
        body: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): Pair<Int, JsonNode> {
        var request = given().port(port).contentType(ContentType.JSON).asSession(session)
        headers.forEach { (name, value) -> request = request.header(name, value) }
        if (body != null) request = request.body(body)
        val sent = request.`when`()
        val response =
            when (method) {
                "POST" -> sent.post(path)
                else -> sent.get(path)
            }.then().extract()
        withClue("source fixture needs room for $SOURCE_EXPORT_BURST exports; declare test-only request headroom") {
            val limit =
                requireNotNull(response.header("RateLimit-Limit")) {
                    "source response must declare its request budget"
                }
            limit.toLong() shouldBeGreaterThanOrEqual SOURCE_EXPORT_BURST
        }
        return response.statusCode() to mapper.readTree(response.asString())
    }

    /** REST on one of the two hand-booted deployments. */
    private fun restOn(
        target: Int,
        method: String,
        path: String,
        session: String,
        body: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): Pair<Int, JsonNode> {
        var request = given().port(target).contentType(ContentType.JSON).asSession(session)
        headers.forEach { (name, value) -> request = request.header(name, value) }
        if (body != null) request = request.body(body)
        val sent = request.`when`()
        val response =
            when (method) {
                "POST" -> sent.post(path)
                else -> sent.get(path)
            }.then().extract()
        return response.statusCode() to mapper.readTree(response.asString())
    }

    private fun errorCode(envelope: JsonNode): String = envelope.path("error").path("code").asText()

    @Test
    @Order(1)
    fun `fixture - tables, the released templates, visualizations, dashboard, pipeline and set in the source`() {
        seedWorkspaces(sourceJdbc, WS_SOURCE)
        seedTables()
        registerDatasourceOn(port, sessionFor(WS_SOURCE))
        createReleasedTransformTemplate()
        createReleasedLeafTemplate()
        createReleasedVisualization(VIZ_NAME, VIZ_DOCUMENT)
        createReleasedVisualization(VIZ_PLAIN_NAME, VIZ_PLAIN_DOCUMENT)
        createReleasedVisualization(VIZ_GHOST_NAME, VIZ_GHOST_DOCUMENT)
        createReleasedVisualization(VIZ_PLAIN_2_NAME, VIZ_PLAIN_2_DOCUMENT)
        // The dashboard's save-time validation judges the pins' CURRENT state: the pipeline must be
        // RELEASED before the dashboard is created.
        createReleasedPipeline()
        createReleasedSet()
        createReleasedDashboard()
        // The import target and the receiver: own deployments, datasource registered, the extra workspaces granted.
        registerDatasourceOn(restTargetPort, sessionFor(WS_REST))
        grantOn(checkNotNull(restTarget), DATASOURCE, WS_C29)
        registerDatasourceOn(receiverPort, sessionFor(WS_PROMO))
        grantOn(checkNotNull(receiver), DATASOURCE, WS_PROMO2)
    }

    @Test
    @Order(2)
    fun `the export envelope imports into a second deployment whole - id kept, released, hash equal`() {
        val envelope = exportOf(VIZ_NAME)
        val payload = envelope.path("visualization")
        val exportedHash = payload.path("body_hash").asText()

        val (status, imported) =
            restOn(restTargetPort, "POST", "/api/v1/visualizations/import", sessionFor(WS_REST), envelopeText(envelope))

        withClue("import must land the envelope: $imported") { status shouldBe 200 }
        val data = imported.path("data")
        data.path("id").asText() shouldBe payload.path("id").asText()
        data.path("import_created").asBoolean() shouldBe true
        data.path("status").asText() shouldBe "RELEASED"
        data.path("version").asInt() shouldBe payload.path("version").asInt()
        data.path("body_hash").asText() shouldBe exportedHash
    }

    @Test
    @Order(3)
    fun `a second identical import is the idempotent no-op`() {
        val (status, imported) =
            restOn(restTargetPort, "POST", "/api/v1/visualizations/import", sessionFor(WS_REST), envelopeText(exportOf(VIZ_NAME)))

        withClue("the no-op re-import must answer 200: $imported") { status shouldBe 200 }
        imported.path("data").path("import_created").asBoolean() shouldBe false
        imported.path("data").path("import_unchanged").asBoolean() shouldBe true
    }

    @Test
    @Order(4)
    fun `the same envelope into another workspace refuses id_taken - and the bundled template it landed stays`() {
        val (status, refused) =
            restOn(restTargetPort, "POST", "/api/v1/visualizations/import", sessionFor(WS_C29), envelopeText(exportOf(VIZ_NAME)))

        withClue("C29: the refusal, not a re-issue: $refused") { status shouldBe 409 }
        errorCode(refused) shouldBe "visualization.import.id_taken"
        // The transform template landed BEFORE the visualization was judged (the §12 order) and the
        // refusal leaves it (the import is not atomic across templates and artifact — C35's shape).
        withClue("the bundled template must have landed in $WS_C29 before the refusal") {
            templatePresentOn(restTargetPort, WS_C29)
        }
    }

    @Test
    @Order(5)
    fun `a promotion step carrying a plain visualization is received - live in the target workspace`() {
        val entry = payloadOf(VIZ_PLAIN_NAME)
        val (status, applied) = pushBatch(batchOf(WS_PROMO, VISUALIZATIONS, withPins(entry)))

        withClue("the receiver must accept the step: $applied") { status shouldBe 200 }
        assertAddedAlone(applied, entry.path("id").asText())

        // What the TARGET holds — read from the receiver's database, not from its report.
        val exportedHash = entry.path("body_hash").asText()
        val exportedId = entry.path("id").asText()
        val receiverDb = checkNotNull(receiver).jdbc
        val row =
            receiverDb.row(
                "SELECT s.workspace_id::text AS ws, v.status AS status, v.body_hash AS hash" +
                    " FROM visualizations s JOIN visualization_versions v ON v.visualization_id = s.id AND v.version = 1" +
                    " WHERE s.id = '$exportedId'",
            )
        withClue("the visualization must be live in the promotion target") {
            row["ws"] shouldBe receiverDb.scalar("SELECT id::text FROM workspaces WHERE name = '$WS_PROMO'")
            row["status"] shouldBe "RELEASED"
            row["hash"] shouldBe exportedHash
        }
    }

    @Test
    @Order(6)
    fun `a visualization and the transform template it pins are received as two steps, the template first`() {
        // #523: the template lands as a step of its own, then the visualization, whose `pins` row names it. The
        // control first: the chart's step alone, on a workspace that does not hold the template, is the family's
        // missing-dependency refusal (§D (iii): a `pins` row is resolved before the family's import validation) and
        // stores nothing.
        val entry = payloadOf(VIZ_NAME)
        val receiverDb = checkNotNull(receiver).jdbc
        val ws2 = receiverDb.scalar("SELECT id::text FROM workspaces WHERE name = '$WS_PROMO2'")
        val (controlStatus, control) = pushBatch(batchOf(WS_PROMO2, VISUALIZATIONS, withPins(entry, pin(TEMPLATE, TRANSFORM))))
        withClue("the chart's step without its template: $control") { controlStatus shouldBe 409 }
        assertMissingDependency(control, "visualization", TEMPLATE, TRANSFORM)
        withClue("the refused step stores nothing") {
            receiverDb.scalar("SELECT count(*) FROM visualizations WHERE id = '${entry.path("id").asText()}'") shouldBe "0"
            receiverDb.scalar("SELECT count(*) FROM templates WHERE workspace_id::text = '$ws2'") shouldBe "0"
        }

        landTemplate(WS_PROMO, TRANSFORM)
        val (status, applied) = pushBatch(batchOf(WS_PROMO, VISUALIZATIONS, withPins(entry, pin(TEMPLATE, TRANSFORM))))

        withClue("the receiver must accept the template-backed step: $applied") { status shouldBe 200 }
        assertAddedAlone(applied, entry.path("id").asText())

        val exportedHash = entry.path("body_hash").asText()
        val row =
            receiverDb.row(
                "SELECT v.status AS status, v.body_hash AS hash FROM visualizations s" +
                    " JOIN visualization_versions v ON v.visualization_id = s.id AND v.version = 1 WHERE s.id = '${entry.path(
                        "id",
                    ).asText()}'",
            )
        withClue("the template-backed visualization must be live in the promotion target") {
            row["status"] shouldBe "RELEASED"
            row["hash"] shouldBe exportedHash
        }
        templatePresentOn(receiverPort, WS_PROMO)
    }

    @Test
    @Order(7)
    fun `a visualization whose landing refuses id_taken - the template's step landed before it and STAYS`() {
        // The SAME template-backed visualization id into the receiver's SECOND workspace: the id PK is global
        // (P24), so the landing refuses C29's id_taken. #523: the template it pins is sent first, as its own
        // step, and stays — no step undoes an earlier one.
        val entry = payloadOf(VIZ_NAME)
        landTemplate(WS_PROMO2, TRANSFORM)
        val (status, refused) = pushBatch(batchOf(WS_PROMO2, VISUALIZATIONS, withPins(entry, pin(TEMPLATE, TRANSFORM))))

        withClue("C29 at the landing: $refused") { status shouldBe 409 }
        errorCode(refused) shouldBe "visualization.import.id_taken"

        val receiverDb = checkNotNull(receiver).jdbc
        val ws2 = receiverDb.scalar("SELECT id::text FROM workspaces WHERE name = '$WS_PROMO2'")
        withClue("the template's step stays; the refusing visualization is not stored") {
            receiverDb.scalar("SELECT count(*) FROM templates WHERE workspace_id::text = '$ws2' AND name = '$TRANSFORM'") shouldBe "1"
            receiverDb
                .scalar(
                    "SELECT count(*) FROM visualizations WHERE workspace_id::text = '$ws2'" +
                        " AND id = '${entry.path("id").asText()}'",
                ) shouldBe "0"
        }
    }

    @Test
    @Order(8)
    fun `two visualizations are never one step - as steps, what landed stays and the refusing chart answers its own code`() {
        // The refusing fixture is REAL: a visualization released on the source pinning a real released transform
        // that is never sent to the receiver — its entry has its true hash and a true `pins` row; what is missing
        // is the dependency, on the receiver: the family's missing-dependency refusal, which §D (iii) answers
        // before the import validation that answered `visualization.import.missing_template` inside the old
        // batch. The good chart is template-backed: its template's step goes first.
        createReleasedTransformTemplateNamed(TRANSFORM_NEVER_SENT)
        createReleasedVisualization(VIZ_NEVER_SENT_NAME, VIZ_DOCUMENT.replace(TRANSFORM, TRANSFORM_NEVER_SENT))
        createReleasedVisualization(VIZ_SHAPED_2_NAME, VIZ_DOCUMENT)
        val good = withPins(payloadOf(VIZ_SHAPED_2_NAME), pin(TEMPLATE, TRANSFORM))
        val bad = withPins(payloadOf(VIZ_NEVER_SENT_NAME), pin(TEMPLATE, TRANSFORM_NEVER_SENT))
        val receiverDb = checkNotNull(receiver).jdbc
        val ws = receiverDb.scalar("SELECT id::text FROM workspaces WHERE name = '$WS_PROMO'")
        val stored = { table: String, name: String ->
            receiverDb.scalar("SELECT count(*) FROM $table WHERE workspace_id::text = '$ws' AND name = '$name'")
        }

        // (a) both in one arm: neither pins the other, so the two are not tied.
        val (malformed, refusal) = pushBatch(batchOf(WS_PROMO, VISUALIZATIONS, good, bad))
        withClue("two charts in one step: $refusal") { malformed shouldBe 400 }
        errorCode(refusal) shouldBe "pipeline.promotion.step_malformed"
        refusal
            .path("error")
            .path("details")
            .path("reason")
            .asText() shouldBe "objects_not_tied"
        withClue("neither chart is stored") {
            stored("visualizations", VIZ_SHAPED_2_NAME) shouldBe "0"
            stored("visualizations", VIZ_NEVER_SENT_NAME) shouldBe "0"
        }

        // (b) as steps: the good chart's template, the good chart, then the refusing chart.
        landTemplate(WS_PROMO, TRANSFORM)
        val (landed, applied) = pushBatch(batchOf(WS_PROMO, VISUALIZATIONS, good))
        withClue("the good chart's step lands: $applied") { landed shouldBe 200 }
        val (status, refused) = pushBatch(batchOf(WS_PROMO, VISUALIZATIONS, bad))

        withClue("the refusing chart's own code: $refused") { status shouldBe 409 }
        assertMissingDependency(refused, "visualization", TEMPLATE, TRANSFORM_NEVER_SENT)
        withClue("what was sent before stays; the refusing step stores nothing") {
            stored("templates", TRANSFORM) shouldBe "1"
            stored("visualizations", VIZ_SHAPED_2_NAME) shouldBe "1"
            stored("visualizations", VIZ_NEVER_SENT_NAME) shouldBe "0"
            stored("templates", TRANSFORM_NEVER_SENT) shouldBe "0"
        }
    }

    @Test
    @Order(9)
    fun `a dashboard and its pinned visualizations are received step by step after its dependencies`() {
        // R3's order: the dependencies' steps (the leaf template, the set, the pipeline), then each chart as a
        // step, then the dashboard whose `pins` rows name the pipeline and both charts — every step `200`.
        promoteDependencies()
        listOf(VIZ_PLAIN_NAME, VIZ_PLAIN_2_NAME).forEach { name ->
            val (chartStatus, chart) = pushBatch(batchOf(WS_PROMO, VISUALIZATIONS, withPins(payloadOf(name))))
            withClue("chart $name's step: $chart") { chartStatus shouldBe 200 }
        }
        val (status, applied) = pushBatch(batchOf(WS_PROMO, DASHBOARDS, withPins(dashboardPayload(), *dashboardPins(DASHBOARD_PINS))))

        withClue("the receiver must accept the dashboard's step: $applied") { status shouldBe 200 }

        val receiverDb = checkNotNull(receiver).jdbc
        val ws = receiverDb.scalar("SELECT id::text FROM workspaces WHERE name = '$WS_PROMO'")
        withClue("all three must be live in the promotion target") {
            receiverDb.scalar("SELECT count(*) FROM visualizations WHERE workspace_id::text = '$ws' AND name = '$VIZ_PLAIN_NAME'") shouldBe
                "1"
            receiverDb.scalar(
                "SELECT count(*) FROM visualizations WHERE workspace_id::text = '$ws' AND name = '$VIZ_PLAIN_2_NAME'",
            ) shouldBe
                "1"
            receiverDb.scalar("SELECT count(*) FROM dashboards WHERE workspace_id::text = '$ws' AND name = '$DASH_NAME'") shouldBe "1"
        }
    }

    @Test
    @Order(10)
    fun `a template and a chart land as steps and STAY - the dashboard's step then refuses and is not stored`() {
        // Charts 10 and 11 as ONE Order (#523): WS_PROMO2 holds Order 7's template. The template's step and a
        // template-backed chart's step land (VIZ_GHOST: its id has never landed on this receiver) and stay; then a
        // dashboard of Order 9's content whose id has never landed here (Order 9's own dashboard id is taken in
        // WS_PROMO, and C29's id check answers before its dependencies are looked at) — its PIPELINE pin exists on the
        // receiver only in WS_PROMO — is refused, and nothing of it is stored. The refusal is the family's
        // missing-dependency one (§D (iii) resolves `pins` before the import validation that answered
        // `dashboard.import.missing_dependency` inside the old batch).
        createReleasedDashboardNamed(DASH_PROMO2_NAME)
        landTemplate(WS_PROMO2, TRANSFORM)
        val (chartStatus, chart) =
            pushBatch(
                batchOf(WS_PROMO2, VISUALIZATIONS, withPins(payloadOf(VIZ_GHOST_NAME), pin(TEMPLATE, TRANSFORM))),
            )
        withClue("the chart's step lands: $chart") { chartStatus shouldBe 200 }
        val receiverDb = checkNotNull(receiver).jdbc
        val accepted =
            "SELECT count(*) FROM audit_log WHERE event = 'auth.promotion.accepted' AND details_json->>'workspace' = '$WS_PROMO2'"
        val acceptedBefore = receiverDb.scalar(accepted)

        val dashboard = withPins(dashboardPayloadByName(DASH_PROMO2_NAME), *dashboardPins(DASHBOARD_PINS))
        val (status, refused) = pushBatch(batchOf(WS_PROMO2, DASHBOARDS, dashboard))

        withClue("the dashboard's own refusal: $refused") { status shouldBe 409 }
        assertMissingDependency(refused, "dashboard", "pipeline", PIPELINE)
        val ws = receiverDb.scalar("SELECT id::text FROM workspaces WHERE name = '$WS_PROMO2'")
        withClue("the earlier steps stay; the dashboard is not stored and no accepted audit row was added") {
            receiverDb.scalar("SELECT count(*) FROM templates WHERE workspace_id::text = '$ws'") shouldBe "1"
            receiverDb.scalar("SELECT count(*) FROM visualizations WHERE workspace_id::text = '$ws'") shouldBe "1"
            receiverDb.scalar("SELECT count(*) FROM dashboards WHERE workspace_id::text = '$ws'") shouldBe "0"
            receiverDb.scalar(accepted) shouldBe acceptedBefore
        }
    }

    @Test
    @Order(12)
    fun `a dashboard whose own document pins more than the ceiling is refused by its family - on the step as on the import route`() {
        // Charts 12's batch-wide count is RETIRED (#523 O19: no count of entries refuses a step; its successor is
        // A23). Its second assertion is kept: ONE dashboard whose own document pins 51 visualizations, over the
        // receiver's and the import target's configured 50, is refused by the family's own validation. The source
        // authors it under a higher ceiling (this class's properties). The fixtures Order 13 reads are seeded here.
        seedAggregateFixtures()
        createReleasedAggregateDashboard(AGG_ALL, AGG_PINS)
        val envelope = exportDashboardEnvelopeOf(AGG_ALL)

        val (imported, importRefusal) =
            restOn(restTargetPort, "POST", "/api/v1/dashboards/import", sessionFor(WS_REST), envelopeText(envelope))
        val entry = withPins(envelope.path("dashboard"), *dashboardPins(listOf(PIPELINE_PIN) + AGG_PINS.map { VISUALIZATION to it }))
        val (status, refused) = pushBatch(batchOf(WS_PROMO, DASHBOARDS, entry))

        withClue("the import route's refusal: $importRefusal") { imported shouldBe 400 }
        withClue("the step's refusal, the same as the import route's: $refused") { status shouldBe imported }
        val failures = refused.path("error").path("details").path("failures")
        val importFailures = importRefusal.path("error").path("details").path("failures")
        println("#523 Charts 12 successor: the import route answers ${errorCode(importRefusal)} $importFailures")
        errorCode(refused) shouldBe errorCode(importRefusal)
        errorCode(refused) shouldBe "dashboard.validation.body_invalid"
        withClue("the step's failures are the import route's: $failures") { failures shouldBe importFailures }
        failures.size() shouldBe 1
        val details = failures.path(0).path("details")
        details.path("reason").asText() shouldBe "too_many"
        details.path("count").asInt() shouldBe AGG_PINS.size
        details.path("max").asInt() shouldBe 50
        details.path("config_key").asText() shouldBe "datapipelines.visualization.max-visualizations-per-dashboard"
        val receiverDb = checkNotNull(receiver).jdbc
        receiverDb.scalar("SELECT count(*) FROM dashboards WHERE name = '$AGG_ALL'") shouldBe "0"
    }

    @Test
    @Order(13)
    fun `fifty chart steps and two dashboard steps all land - the content of the at-ceiling batch, as steps`() {
        // Order 12's fixtures, as steps: the fifty charts, then AGG_A (30 pins), then AGG_C (20) — every step `200`.
        val charts = AGG_PINS.dropLast(1)
        charts.forEach { name ->
            val (chartStatus, chart) = pushBatch(batchOf(WS_PROMO, VISUALIZATIONS, withPins(payloadOf(name))))
            withClue("chart $name's step: $chart") { chartStatus shouldBe 200 }
        }
        mapOf(AGG_A to AGG_PINS.take(30), AGG_C to AGG_PINS.drop(30).dropLast(1)).forEach { (dashboard, pins) ->
            val entry = withPins(dashboardPayloadByName(dashboard), *dashboardPins(listOf(PIPELINE_PIN) + pins.map { VISUALIZATION to it }))
            val (status, applied) = pushBatch(batchOf(WS_PROMO, DASHBOARDS, entry))
            withClue("dashboard $dashboard's step: $applied") { status shouldBe 200 }
        }

        val receiverDb = checkNotNull(receiver).jdbc
        val ws = receiverDb.scalar("SELECT id::text FROM workspaces WHERE name = '$WS_PROMO'")
        withClue("all fifty charts and both dashboards must be live in the promotion target") {
            val atCapList = charts.joinToString(",") { "'$it'" }
            receiverDb
                .scalar(
                    "SELECT count(*) FROM visualizations WHERE workspace_id::text = '$ws' AND name IN ($atCapList)",
                ) shouldBe
                "50"
            receiverDb
                .scalar(
                    "SELECT count(*) FROM dashboards WHERE workspace_id::text = '$ws' AND name IN ('$AGG_A', '$AGG_C')",
                ) shouldBe
                "2"
        }
    }

    // ---- fixture helpers ----------------------------------------------------------------------

    /**
     * The aggregate-bound fixtures (Orders 12–13): 51 released plain visualizations plus THREE source
     * dashboards over them — [Companion.AGG_A] pinning the first 30, [Companion.AGG_B] the last 21
     * (30 + 21 = 51, over the ceiling), [Companion.AGG_C] the middle 20 (30 + 20 = 50, exactly at it).
     * Created through the real REST save path; releases are SQL-stamped (the class KDoc's rule).
     */
    private fun seedAggregateFixtures() {
        AGG_PINS.forEach { name -> createReleasedVisualization(name, VIZ_PLAIN_DOCUMENT) }
        createReleasedAggregateDashboard(AGG_A, AGG_PINS.take(30))
        createReleasedAggregateDashboard(AGG_B, AGG_PINS.takeLast(21))
        createReleasedAggregateDashboard(AGG_C, AGG_PINS.drop(30).dropLast(1))
    }

    private fun createReleasedAggregateDashboard(
        name: String,
        pins: List<String>,
    ) {
        val (status, created) = rest("POST", "/api/v1/dashboards", sessionFor(WS_SOURCE), aggDashboardDocument(name, pins))
        withClue("aggregate dashboard $name must create: $created") { status shouldBe 201 }
        releaseBySql(created, "dashboards", "dashboard_versions", "dashboard_id", name)
    }

    /** A valid dashboard document over [pins] distinct visualizations, all fed by the one promoted pipeline. */
    private fun aggDashboardDocument(
        name: String,
        pins: List<String>,
    ): String {
        val occurrences =
            pins.mapIndexed { index, pin ->
                """{"name": "occ_$index", "type": "visualization", "visualization": {"name": "$pin", "version": 1},
                   "inputs": {"revenue": {"source": "revenue_source"}}, "timeout_seconds": 120}"""
            }
        val grid =
            pins.mapIndexed { index, _ ->
                """{"name": "occ_$index", "x": ${if (index % 2 == 0) 0 else 6}, "y": ${(index / 2) * 4}, "w": 6, "h": 4}"""
            } +
                """{"name": "refresh_button", "x": 0, "y": ${(pins.size / 2 + 1) * 4}, "w": 2, "h": 1}"""
        return """
            {"name": "$name", "display_name": "Aggregate bound", "description": "the aggregate ceiling's fixtures",
             "sources": [{"name": "revenue_source", "pipeline": {"name": "$PIPELINE", "version": 1}, "parameters": {}}],
             "visualizations": [${occurrences.joinToString(",")}],
             "actions": [{"name": "refresh_overview", "type": "refresh", "scope": "targets", "targets": ["occ_0"], "initial": true}],
             "action_controls": [{"name": "refresh_button", "type": "action_control", "action": "refresh_overview", "label": "Apply"}],
             "layout": {"grid": [${grid.joinToString(",")}], "columns": 12},
             "timeouts": {"refresh_seconds": 300}}
            """.trimIndent()
    }

    /** The wire NODE of [name]'s released dashboard — the sender's exact shape, with its verified hash. */
    private fun dashboardPayloadByName(name: String): JsonNode {
        val id = sourceJdbc.scalar("SELECT id::text FROM dashboards WHERE name = '$name'")
        val (status, body) = rest("GET", "/api/v1/dashboards/$id/export", sessionFor(WS_SOURCE))
        withClue("dashboard $name export must answer: $body") { status shouldBe 200 }
        return body.path("data").path("dashboard")
    }

    /** One stored template version as a wire node — the sender payload's shape, read from the source database. */
    private fun templateNode(
        id: String,
        version: Int,
    ): com.fasterxml.jackson.databind.node.ObjectNode? {
        val row =
            sourceJdbc.rowOrNull(
                "SELECT t.name AS id, engine, type::text AS type, dialect::text AS dialect, display_name, description, body, " +
                    "is_library, v.version, body_hash, contract_json::text AS contract, invariants_json::text AS invariants, " +
                    "tests_json::text AS tests FROM template_versions v JOIN templates t ON t.id = v.template_id " +
                    "WHERE t.name = '$id' AND v.version = $version",
            ) ?: return null
        val node = mapper.createObjectNode()
        node
            .put("schema_version", 1)
            .put("id", row.getValue("id"))
            .put("engine", row.getValue("engine"))
            .put("type", row.getValue("type"))
            .put("display_name", row.getValue("display_name"))
            .put("description", row.getValue("description"))
            .put("body", row.getValue("body"))
            .put("is_library", row.getValue("is_library").toBoolean())
            .put("version", row.getValue("version").toInt())
            .put("body_hash", row.getValue("body_hash"))
        row["dialect"]?.takeIf { it.isNotEmpty() }?.let { node.put("dialect", it) }
        // The transform blocks are version content — the import's hash guard recomputes over them.
        row["contract"]?.takeIf { it.isNotEmpty() && it != "null" }?.let { node.set<JsonNode>("contract", mapper.readTree(it)) }
        row["invariants"]?.takeIf { it.isNotEmpty() && it != "null" }?.let { node.set<JsonNode>("invariants", mapper.readTree(it)) }
        row["tests"]?.takeIf { it.isNotEmpty() && it != "null" }?.let { node.set<JsonNode>("tests", mapper.readTree(it)) }
        return node
    }

    /** The dashboard's dependencies as steps, bottom-up (R3): the leaf template, the set, then the pipeline that pins the leaf. */
    private fun promoteDependencies() {
        val pipelineId = sourceJdbc.scalar("SELECT id::text FROM pipelines WHERE name = '$PIPELINE'")
        val (pipelineStatus, pipelineExport) = rest("GET", "/api/v1/pipelines/$pipelineId/export", sessionFor(WS_SOURCE))
        withClue("pipeline export must answer: $pipelineExport") { pipelineStatus shouldBe 200 }
        // The wire node is the SENDER's shape: the body + id/version/body_hash — the export's server-assigned
        // fields (owner, stamps, current_version, status) are stripped exactly as the sender never sends them.
        val pipelinePayload = pipelineExport.path("data").path("pipeline").deepCopy() as com.fasterxml.jackson.databind.node.ObjectNode
        listOf("status", "owner", "created_at", "updated_at", "current_version", "draft").forEach { pipelinePayload.remove(it) }
        landTemplate(WS_PROMO, LEAF)
        val (setStatus, set) = pushBatch(batchOf(WS_PROMO, PARAMETER_SETS, withPins(exportSet().path("parameter_set"))))
        withClue("the set's step must be received: $set") { setStatus shouldBe 200 }
        val (status, applied) = pushBatch(batchOf(WS_PROMO, PIPELINES, withPins(pipelinePayload, pin(TEMPLATE, LEAF))))
        withClue("the pipeline's step must be received: $applied") { status shouldBe 200 }
    }

    private fun seedTables() {
        DriverManager.getConnection(H2_JDBC_URL, "sa", "sa").use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    "CREATE TABLE IF NOT EXISTS dim_state (country_code VARCHAR(2), state_code VARCHAR(2), state_name VARCHAR(30))",
                )
                statement.execute("DELETE FROM dim_state")
                statement.execute("INSERT INTO dim_state VALUES ('US','NY','New York'),('US','CA','California')")
            }
        }
    }

    private fun registerDatasourceOn(
        target: Int,
        session: String,
    ) {
        val (status, body) =
            restOn(
                target,
                "POST",
                "/api/v1/datasources",
                session,
                """{"name": "$DATASOURCE", "display_name": "Transfer E2E", "dialect": "H2",
                   "jdbc_url": "$H2_JDBC_URL", "username": "sa", "password": "sa"}""",
            )
        withClue("datasource must register: $body") { status shouldBe 201 }
    }

    private fun grantOn(
        deployment: Deployment,
        datasource: String,
        workspace: String,
    ) {
        val workspaceId = deployment.jdbc.scalar("SELECT id::text FROM workspaces WHERE name = '$workspace'")
        deployment.jdbc.execute(
            "INSERT INTO datasource_workspaces (datasource_name, workspace_id, granted_by)" +
                " VALUES ('$datasource', '$workspaceId', '$ADMIN_USER_ID')" +
                " ON CONFLICT DO NOTHING",
        )
    }

    /** The row-mode transform the template-backed visualization pins (the 7c E2E's fixture shape). */
    private fun createReleasedTransformTemplate() {
        val (status, created) =
            rest(
                "POST",
                "/api/v1/templates",
                sessionFor(WS_SOURCE),
                """
                {"id": "$TRANSFORM", "type": "jsonata", "display_name": "Revenue shape",
                 "description": "the pinned transform (month to label, amount to value)",
                 "body": ${mapper.writeValueAsString(TRANSFORM_BODY)},
                 "contract": ${TRANSFORM_CONTRACT}, "invariants": [], "tests": $TRANSFORM_TESTS}
                """.trimIndent(),
            )
        withClue("transform template must create: $created") { status shouldBe 201 }
        val hash = created.path("data").path("body_hash").asText()
        val (releaseStatus, released) =
            rest("POST", "/api/v1/templates/release", sessionFor(WS_SOURCE), """{"name": "$TRANSFORM"}""", mapOf("If-Match" to hash))
        withClue("transform template must release: $released") { releaseStatus shouldBe 200 }
    }

    /** #523 Charts 8: a released transform [name] the receiver is never sent — [TRANSFORM]'s content under another name. */
    private fun createReleasedTransformTemplateNamed(name: String) {
        val (status, created) =
            rest(
                "POST",
                "/api/v1/templates",
                sessionFor(WS_SOURCE),
                """
                {"id": "$name", "type": "jsonata", "display_name": "Revenue shape (never sent)",
                 "description": "a transform the receiver never receives",
                 "body": ${mapper.writeValueAsString(TRANSFORM_BODY)},
                 "contract": ${TRANSFORM_CONTRACT}, "invariants": [], "tests": $TRANSFORM_TESTS}
                """.trimIndent(),
            )
        withClue("transform template $name must create: $created") { status shouldBe 201 }
        val hash = created.path("data").path("body_hash").asText()
        val (releaseStatus, released) =
            rest("POST", "/api/v1/templates/release", sessionFor(WS_SOURCE), """{"name": "$name"}""", mapOf("If-Match" to hash))
        withClue("transform template $name must release: $released") { releaseStatus shouldBe 200 }
    }

    private fun createReleasedVisualization(
        name: String,
        document: String,
    ) {
        val (status, created) =
            rest(
                "POST",
                "/api/v1/visualizations",
                sessionFor(WS_SOURCE),
                document.replaceFirst("NAME_PLACEHOLDER", name),
            )
        withClue("visualization $name must create: $created") { status shouldBe 201 }
        releaseBySql(created, "visualizations", "visualization_versions", "visualization_id", name)
    }

    private fun createReleasedDashboard() {
        val document = DASHBOARD_DOCUMENT.replaceFirst("NAME_PLACEHOLDER", DASH_NAME)
        val (status, created) = rest("POST", "/api/v1/dashboards", sessionFor(WS_SOURCE), document)
        withClue("dashboard must create: $created") { status shouldBe 201 }
        releaseBySql(created, "dashboards", "dashboard_versions", "dashboard_id", DASH_NAME)
    }

    /** #523 Charts 10: a second dashboard of [DASH_NAME]'s content under [name] — its own id, never landed on the receiver. */
    private fun createReleasedDashboardNamed(name: String) {
        val document = DASHBOARD_DOCUMENT.replaceFirst("NAME_PLACEHOLDER", name)
        val (status, created) = rest("POST", "/api/v1/dashboards", sessionFor(WS_SOURCE), document)
        withClue("dashboard $name must create: $created") { status shouldBe 201 }
        releaseBySql(created, "dashboards", "dashboard_versions", "dashboard_id", name)
    }

    /** The rows a real release writes (V42), stamped by SQL — the evidence gate refuses every REST release until L4. */
    private fun releaseBySql(
        created: JsonNode,
        table: String,
        versionsTable: String,
        fkColumn: String,
        name: String,
    ) {
        val id = created.path("data").path("id").asText()
        sourceJdbc.execute(
            "UPDATE $versionsTable SET status = 'RELEASED', released_at = NOW(), released_by = '$ADMIN_USER_ID'" +
                " WHERE $fkColumn = '$id' AND version = 1",
        )
        sourceJdbc.execute("UPDATE $table SET current_version = 1 WHERE id = '$id'")
        val status =
            sourceJdbc.scalar(
                "SELECT v.status FROM $table s JOIN $versionsTable v ON v.$fkColumn = s.id AND v.version = 1 WHERE s.name = '$name'",
            )
        withClue("$name must be RELEASED by the SQL stamp") { status shouldBe "RELEASED" }
    }

    /** The DQL node's template — the pipeline over the shared H2 datasource (the two-deployment E2E's shape). */
    private fun createReleasedLeafTemplate() {
        val create = mapper.createObjectNode()
        create.put("id", LEAF).put("dialect", "H2").put("display_name", "Revenue rows")
        create.put("description", "the DQL node's select (a bind, never interpolation)")
        create.put("body", LEAF_BODY)
        val (status, created) = rest("POST", "/api/v1/templates", sessionFor(WS_SOURCE), mapper.writeValueAsString(create))
        withClue("leaf template must create: $created") { status shouldBe 201 }
        val hash = created.path("data").path("body_hash").asText()
        val (releaseStatus, released) =
            rest("POST", "/api/v1/templates/release", sessionFor(WS_SOURCE), """{"name": "$LEAF"}""", mapOf("If-Match" to hash))
        withClue("leaf template must release: $released") { releaseStatus shouldBe 200 }
    }

    private fun createReleasedPipeline() {
        val (status, created) =
            rest(
                "POST",
                "/api/v1/pipelines",
                sessionFor(WS_SOURCE),
                """{"schema_version": 1, "name": "$PIPELINE", "display_name": "Revenue source", "description": "transfer round trip",
                   "nodes": [{"id": "read", "description": "read revenue", "type": "DQL", "source": "$DATASOURCE",
                              "template": {"id": "$LEAF", "version": 1},
                              "output": {"target": "caller"}, "depends_on": []}]}""",
            )
        withClue("pipeline must create: $created") { status shouldBe 201 }
        val id = created.path("data").path("id").asText()
        val hash = created.path("data").path("body_hash").asText()
        val (releaseStatus, released) =
            rest("POST", "/api/v1/pipelines/$id/release", sessionFor(WS_SOURCE), "", mapOf("If-Match" to hash))
        withClue("pipeline must release: $released") { releaseStatus shouldBe 200 }
    }

    private fun createReleasedSet() {
        val (status, created) = rest("POST", "/api/v1/parameter-sets", sessionFor(WS_SOURCE), SET_DOCUMENT)
        withClue("set must create: $created") { status shouldBe 201 }
        releaseSet(created)
    }

    private fun releaseSet(created: JsonNode) {
        val data = created.path("data")
        val hash = data.path("body_hash").asText()
        val (releaseStatus, released) =
            rest("POST", "/api/v1/parameter-sets/${data.path("id").asText()}/release", sessionFor(WS_SOURCE), "", mapOf("If-Match" to hash))
        withClue("set must release: $released") { releaseStatus shouldBe 200 }
    }

    private fun exportOf(name: String): JsonNode {
        val id = sourceJdbc.scalar("SELECT id::text FROM visualizations WHERE name = '$name'")
        val (status, body) = rest("GET", "/api/v1/visualizations/$id/export", sessionFor(WS_SOURCE))
        withClue("export must answer the envelope: $body") { status shouldBe 200 }
        val envelope = body.path("data")
        envelope.path("visualization").path("id").asText() shouldBe id
        return envelope
    }

    /** The dashboard export envelope (used to shape the dashboard's wire node from the REAL sender). */
    private fun exportDashboardEnvelope(): JsonNode {
        val id = sourceJdbc.scalar("SELECT id::text FROM dashboards WHERE name = '$DASH_NAME'")
        val (status, body) = rest("GET", "/api/v1/dashboards/$id/export", sessionFor(WS_SOURCE))
        withClue("dashboard export must answer the envelope: $body") { status shouldBe 200 }
        return body.path("data")
    }

    /** [name]'s dashboard export envelope (#523 Charts 12: the import route's input). */
    private fun exportDashboardEnvelopeOf(name: String): JsonNode {
        val id = sourceJdbc.scalar("SELECT id::text FROM dashboards WHERE name = '$name'")
        val (status, body) = rest("GET", "/api/v1/dashboards/$id/export", sessionFor(WS_SOURCE))
        withClue("dashboard $name export must answer the envelope: $body") { status shouldBe 200 }
        return body.path("data")
    }

    private fun exportSet(): JsonNode {
        val id = sourceJdbc.scalar("SELECT id::text FROM parameter_sets WHERE name = '$SET_NAME'")
        val (status, body) = rest("GET", "/api/v1/parameter-sets/$id/export", sessionFor(WS_SOURCE))
        withClue("set export must answer: $body") { status shouldBe 200 }
        return body.path("data")
    }

    /** The wire NODE of [name]'s current release — the body with its lifecycle fields, as the sender emits it. */
    private fun payloadOf(name: String): JsonNode = exportOf(name).path("visualization")

    private fun dashboardPayload(): JsonNode = exportDashboardEnvelope().path("dashboard")

    private fun envelopeText(envelope: JsonNode): String = mapper.writeValueAsString(envelope)

    /** An envelope v1 step to [workspace] carrying [entries] for [arm]. */
    private fun batchOf(
        workspace: String,
        arm: String,
        vararg entries: JsonNode,
    ): com.fasterxml.jackson.databind.node.ObjectNode {
        val family =
            when (arm) {
                TEMPLATES -> "template"
                PARAMETER_SETS -> "parameter_set"
                PIPELINES -> "pipeline"
                VISUALIZATIONS -> "visualization"
                DASHBOARDS -> "dashboard"
                else -> arm
            }
        val wireEntries =
            entries.map { raw ->
                val payload = raw.deepCopy<com.fasterxml.jackson.databind.node.ObjectNode>()
                val rawPins = payload.remove("pins")
                PromotionEnvelopeV1Helper.stripExportMeta(family, payload)
                val wirePins =
                    if (rawPins != null && rawPins.isArray) {
                        rawPins.map { p ->
                            PromotionEnvelopeV1Helper.buildPin(
                                p.path("family").asText(),
                                listOf(p.path("id").asText()),
                                p.path("version").asInt(),
                                p.path("body_hash").asText(),
                            )
                        }
                    } else {
                        emptyList()
                    }
                PromotionEnvelopeV1Helper.buildEntry(
                    identity = listOf(payload.path("id").asText()),
                    version = payload.path("version").asInt(),
                    bodyHash = payload.path("body_hash").asText(),
                    payload = payload,
                    pins = wirePins,
                )
            }
        return PromotionEnvelopeV1Helper.buildStep(
            workspace = workspace,
            family = family,
            entries = wireEntries,
            sourceEnv = "vt-src",
        )
    }

    /** [node] (an exported wire node) as a step entry whose hand-written `pins` are [pins], in the order given. */
    private fun withPins(
        node: JsonNode,
        vararg pins: JsonNode,
    ): JsonNode =
        node.deepCopy<com.fasterxml.jackson.databind.node.ObjectNode>().also { entry ->
            entry.putArray("pins").addAll(pins.toList())
        }

    /**
     * One `pins` row for release [version] of the source's [family] object [name], written from the SOURCE's stored row:
     * `key` its name, `id` its id (a template's name), the release's hash.
     */
    private fun pin(
        family: String,
        name: String,
        version: Int = 1,
    ): JsonNode {
        val (table, foreignKey) = PIN_TABLES.getValue(family)
        val versions = table.removeSuffix("s") + "_versions"
        val row =
            sourceJdbc.row(
                "SELECT o.id::text AS id, v.body_hash AS hash FROM $table o JOIN $versions v ON v.$foreignKey = o.id " +
                    "WHERE o.name = '$name' AND v.version = $version",
            )
        return mapper
            .createObjectNode()
            .put("family", family)
            .put("key", name)
            .put("version", version)
            .put("id", if (family == TEMPLATE) name else row.getValue("id"))
            .put("body_hash", row.getValue("hash"))
    }

    /** The `pins` rows of a dashboard: one per (family, name) it names, each at version 1. */
    private fun dashboardPins(pinned: List<Pair<String, String>>): Array<JsonNode> =
        pinned.map { (family, name) -> pin(family, name) }.toTypedArray()

    /** The source's template [name] version 1 landed in [workspace] as a step of its OWN (it pins nothing): `200`. */
    private fun landTemplate(
        workspace: String,
        name: String,
    ) {
        val node = checkNotNull(templateNode(name, 1)) { "template $name has no version 1 on the source" }
        val (status, body) = pushBatch(batchOf(workspace, TEMPLATES, withPins(node)))
        withClue("template $name must land as its own step: $body") { status shouldBe 200 }
    }

    /**
     * The [family]'s missing-dependency refusal (§D (iii)): `ReleaseFamily`'s `dependency_not_released` of the pinning
     * family, naming the [pinFamily] object [key] at version 1 as the pin.
     */
    private fun assertMissingDependency(
        refused: JsonNode,
        family: String,
        pinFamily: String,
        key: String,
    ) {
        withClue("the missing-dependency refusal: $refused") {
            errorCode(refused) shouldBe "$family.release.dependency_not_released"
            val pin = refused.path("error").path("details").path("pin")
            pin.path("family").asText() shouldBe pinFamily
            pin.path("key").asText() shouldBe key
            pin.path("version").asInt() shouldBe 1
            refused
                .path("error")
                .path("details")
                .path("pinned_by")
                .path("family")
                .asText() shouldBe family
        }
    }

    /** The answer of a one-object step that ADDED its one release: `outcomes` one row `added`, `object_created` true. */
    private fun assertAddedAlone(
        applied: JsonNode,
        id: String,
    ) {
        val objects = applied.path("data").path("objects")
        withClue("the step's answer: $applied") {
            objects.size() shouldBe 1
            objects
                .path(0)
                .path("identity")
                .path(0)
                .asText() shouldBe id
            objects.path(0).path("object_created").asBoolean() shouldBe true
            objects.path(0).path("outcomes").map { it.path("result").asText() } shouldBe listOf("added")
        }
    }

    /** Pushes [batch] to the receiver with the pre-shared key — the promotion channel's one route. */
    private fun pushBatch(batch: JsonNode): Pair<Int, JsonNode> {
        val request =
            HttpRequest
                .newBuilder(URI.create("http://localhost:$receiverPort/api/v1/promotion/push"))
                .header("Content-Type", "application/json")
                .header(PROMOTION_HEADER, SERVER_KEY)
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(batch)))
                .build()
        val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())
        return response.statusCode() to mapper.readTree(response.body())
    }

    private fun templatePresentOn(
        target: Int,
        workspace: String,
    ) {
        val (status, body) = restOn(target, "GET", "/api/v1/templates?name=$TRANSFORM", sessionFor(workspace))
        withClue("template must resolve in $workspace: $body") { status shouldBe 200 }
        body.path("data").path("id").asText() shouldBe TRANSFORM
    }

    companion object {
        const val H2_JDBC_URL = "jdbc:h2:mem:visualtransfer10l1c;DB_CLOSE_DELAY=-1"
        const val DATASOURCE = "visual-transfer-e2e"
        const val PROMOTION_HEADER = "DP-Promotion-Key"

        /** Names unique forever — every run takes a fresh set (versioning §3.2). */
        val RUN: String = UUID.randomUUID().toString().substring(0, 8)
        val WS_SOURCE = "vt_src_$RUN"
        val WS_REST = "vt_rest_$RUN"
        val WS_C29 = "vt_c29_$RUN"
        val WS_PROMO = "vt_promo_$RUN"
        val WS_PROMO2 = "vt_promo2_$RUN"
        val TRANSFORM = "vt$RUN/transforms/revenue_shape.jsonata"
        val LEAF = "vt$RUN/sql/revenue_rows.sql"

        /** The DQL node's select — value/display/is_default, a bind, never interpolation. */
        const val LEAF_BODY = "SELECT month, amount FROM revenue ORDER BY month"
        val VIZ_NAME = "vt$RUN/charts/revenue_shaped"
        val VIZ_PLAIN_NAME = "vt$RUN/charts/revenue_plain"
        val VIZ_PLAIN_2_NAME = "vt$RUN/charts/revenue_plain_two"
        val VIZ_GHOST_NAME = "vt$RUN/charts/revenue_ghost"
        val DASH_NAME = "vt$RUN/dashboards/revenue_overview"
        val PIPELINE = "vt$RUN/pipelines/revenue_source"
        val SET_NAME = "vt$RUN/acme/region_filters"

        /** The aggregate-bound fixtures (Orders 12–13): 51 distinct pins across three source dashboards. */
        val AGG_PINS: List<String> = (0 until 51).map { "vt$RUN/charts/agg_$it" }
        private const val AGGREGATE_DASHBOARD_EXPORTS = 4L

        /** Orders 12 and 13 export 51 + 50 visualizations and two dashboards each. */
        private val SOURCE_EXPORT_BURST = AGG_PINS.size + AGG_PINS.dropLast(1).size + AGGREGATE_DASHBOARD_EXPORTS
        val AGG_A = "vt$RUN/dashboards/agg_a"
        val AGG_B = "vt$RUN/dashboards/agg_b"
        val AGG_C = "vt$RUN/dashboards/agg_c"

        /** #523 Charts 12's successor: ONE dashboard over all 51 [AGG_PINS] — over the receiver's ceiling of 50. */
        val AGG_ALL = "vt$RUN/dashboards/agg_all"

        /** #523 Charts 10's refusing dashboard: [DASH_NAME]'s content, its own id. */
        val DASH_PROMO2_NAME = "vt$RUN/dashboards/revenue_overview_two"

        /** #523 Charts 8's REAL refusing fixture and its good sibling. */
        val TRANSFORM_NEVER_SENT = "vt$RUN/transforms/revenue_shape_never_sent.jsonata"
        val VIZ_NEVER_SENT_NAME = "vt$RUN/charts/revenue_never_sent"
        val VIZ_SHAPED_2_NAME = "vt$RUN/charts/revenue_shaped_two"

        /** The family words of `pins` rows and the arms of a level-1 step (#523 §A). */
        const val TEMPLATE = "template"
        const val VISUALIZATION = "visualization"
        const val TEMPLATES = "templates"
        const val PARAMETER_SETS = "parameter_sets"
        const val PIPELINES = "pipelines"
        const val VISUALIZATIONS = "visualizations"
        const val DASHBOARDS = "dashboards"
        val STEP_ARMS = listOf(TEMPLATES, PARAMETER_SETS, PIPELINES, "endpoints", VISUALIZATIONS, DASHBOARDS)

        /** Each pinned family's object table and the foreign key of its version table. */
        val PIN_TABLES =
            mapOf(
                TEMPLATE to ("templates" to "template_id"),
                "parameter_set" to ("parameter_sets" to "parameter_set_id"),
                "pipeline" to ("pipelines" to "pipeline_id"),
                VISUALIZATION to ("visualizations" to "visualization_id"),
            )
        val PIPELINE_PIN = "pipeline" to PIPELINE

        /** [DASH_NAME]'s pins: its source pipeline and its two charts. */
        val DASHBOARD_PINS = listOf(PIPELINE_PIN, VISUALIZATION to VIZ_PLAIN_NAME, VISUALIZATION to VIZ_PLAIN_2_NAME)

        /** The row-mode transform body: the rows array, one output row per input row. */
        const val TRANSFORM_BODY = """[ rows.{"month_labels": month, "amounts": amount} ]"""

        /** The contract the template-backed visualization's rules check the pin against. */
        val TRANSFORM_CONTRACT: String =
            """
            {"mode": "row",
             "inputs": {"rows": {"kind": "table", "columns": [
                        {"name": "month", "type": "DATE"},
                        {"name": "amount", "type": "DECIMAL", "precision": 12, "scale": 2}]}},
             "output": {"kind": "table", "columns": [
                        {"name": "month_labels", "type": "STRING"},
                        {"name": "amounts", "type": "DECIMAL", "precision": 12, "scale": 2}]}}
            """.trimIndent()

        /** One case — the mandatory empty input (a transform with no zero-row test does not save). */
        val TRANSFORM_TESTS: String =
            """
            [{"name": "empty input", "input": {"rows": [], "inputs": {}},
              "expect": {"output": []}}]
            """.trimIndent()

        /** The template-backed visualization: the transform pin, the bindings over the output columns. */
        val VIZ_DOCUMENT: String =
            """
            {"name": "NAME_PLACEHOLDER", "display_name": "Revenue (shaped)", "description": "transfer round trip",
             "renderer": {"kind": "chart", "version": "1"},
             "inputs": {"revenue": {"columns": [{"name": "month", "type": "DATE", "nullable": false},
                                                {"name": "amount", "type": "DECIMAL", "nullable": false}]}},
             "transform": {"template": {"name": "$TRANSFORM", "version": 1}, "inputs": {"rows": "revenue"}},
             "config": {"title": {"text": "Revenue"}, "mark": {"type": "bar"},
                        "encoding": {"x": {"field": "month_labels", "type": "nominal", "sort": "ascending"},
                                     "y": {"field": "amounts", "type": "quantitative", "aggregate": "sum"}}},
             "bindings": {"amounts": "amounts", "month_labels": "month_labels"},
             "tests": {"cases": [{"name": "twelve months", "fixtures": {"revenue": [{"month": "2026-01-01", "amount": 10.5}]},
                                  "assertions": [{"kind": "rendered"}]}]}}
            """.trimIndent()

        /** A visualization with no transform: the renderer binds the single input's columns directly (spec §3.1). */
        val VIZ_PLAIN_DOCUMENT: String =
            """
            {"name": "NAME_PLACEHOLDER", "display_name": "Revenue (plain)", "description": "transfer round trip",
             "renderer": {"kind": "chart", "version": "1"},
             "inputs": {"revenue": {"columns": [{"name": "month", "type": "DATE", "nullable": false},
                                                {"name": "amount", "type": "DECIMAL", "nullable": false}]}},
             "config": {"title": {"text": "Revenue"}, "mark": {"type": "bar"},
                        "encoding": {"x": {"field": "month", "type": "temporal", "sort": "ascending"},
                                     "y": {"field": "amount", "type": "quantitative", "aggregate": "sum"}}},
             "bindings": {"amount": "amount", "month": "month"},
             "tests": {"cases": [{"name": "twelve months", "fixtures": {"revenue": [{"month": "2026-01-01", "amount": 10.5}]},
                                  "assertions": [{"kind": "rendered"}]}]}}
            """.trimIndent()

        /** The second plain visualization — the dashboard's second pin. */
        val VIZ_PLAIN_2_DOCUMENT: String = VIZ_PLAIN_DOCUMENT

        /** The ghost: a transform pin the batch never brings and the receiver does not hold. */
        val VIZ_GHOST_DOCUMENT: String =
            VIZ_DOCUMENT.replace("\"inputs\": {\"rows\": \"revenue\"}", "\"inputs\": {\"rows\": \"revenue\"}")

        /** No set pin — the set facts are skipped and the dashboard's deps are the pipeline and the two pins. */
        val DASHBOARD_DOCUMENT: String =
            """
            {"name": "NAME_PLACEHOLDER", "display_name": "Revenue overview", "description": "transfer round trip",
             "sources": [
               {"name": "revenue_source", "pipeline": {"name": "$PIPELINE", "version": 1}, "parameters": {}}
             ],
             "visualizations": [
               {"name": "plain_chart", "type": "visualization",
                "visualization": {"name": "$VIZ_PLAIN_NAME", "version": 1},
                "inputs": {"revenue": {"source": "revenue_source"}}, "timeout_seconds": 120},
               {"name": "shaped_chart", "type": "visualization",
                "visualization": {"name": "$VIZ_PLAIN_2_NAME", "version": 1},
                "inputs": {"revenue": {"source": "revenue_source"}}, "timeout_seconds": 120}
             ],
             "actions": [{"name": "refresh_overview", "type": "refresh", "scope": "targets",
                          "targets": ["plain_chart"], "initial": true}],
             "action_controls": [{"name": "refresh_button", "type": "action_control",
                                  "action": "refresh_overview", "label": "Apply"}],
             "layout": {"grid": [
                        {"name": "plain_chart", "x": 0, "y": 0, "w": 6, "h": 4},
                        {"name": "shaped_chart", "x": 6, "y": 0, "w": 6, "h": 4},
                        {"name": "refresh_button", "x": 0, "y": 4, "w": 2, "h": 1}], "columns": 12},
             "timeouts": {"refresh_seconds": 300}}
            """.trimIndent()

        val SET_DOCUMENT: String =
            """
            {
              "name": "$SET_NAME",
              "display_name": "Region filters",
              "description": "transfer round trip",
              "parameters": [
                {
                  "name": "region", "label": "Region", "type": "STRING", "kind": "SELECT",
                  "cardinality": "SINGLE", "required": true,
                  "source": {"constants": [{"value": "EMEA", "display_value": "EMEA", "is_default": true}]}
                }
              ]
            }
            """.trimIndent()

        /** A fresh empty database per deployment — ids are global, so a kept id lands only once per database. */
        private val sourceDb = SharedE2e.scratchDatabase("visual_transfer_l1c_src")
        private val restDb = SharedE2e.scratchDatabase("visual_transfer_l1c_rest")
        private val promoDb = SharedE2e.scratchDatabase("visual_transfer_l1c_promo")

        private val sourceJdbc = ScratchJdbc(sourceDb.jdbcUrl, sourceDb.username, sourceDb.password)

        private val JWT_SECRET: String = E2eSession.newSecret()
        private val ADMIN_USER_ID: String = UUID.randomUUID().toString()
        private const val ADMIN_EMAIL = "e2e-l1c@datapipelines.test"

        /** The deprecated pre-shared promotion credential — the receiver acts as the System actor. */
        private val SERVER_KEY: String = "dpk-visual-transfer-e2e-server-${UUID.randomUUID()}"

        private const val SECRET_BYTES = 32
        private val random = SecureRandom()

        private var restTarget: Deployment? = null
        private var restTargetPort: Int = 0
        private var receiver: Deployment? = null
        private var receiverPort: Int = 0

        private fun sessionFor(workspace: String): String = E2eSession.jwt(JWT_SECRET, ADMIN_USER_ID, ADMIN_EMAIL, workspace = workspace)

        /** The SOURCE deployment (this class's own @SpringBootTest context) on its scratch database. */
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
            registry.add("datapipelines.db.encryption-key") {
                Base64.getEncoder().encodeToString(ByteArray(SECRET_BYTES).also { random.nextBytes(it) })
            }
            registry.add("datapipelines.auth.local.enabled") { "true" }
            registry.add("datapipelines.auth.base-url") { "http://localhost:8080" }
        }

        /**
         * The two hand-booted deployments, started BEFORE the authoring @SpringBootTest context:
         * a receiver refuses to boot beside ANY draft, and the source deployment this class
         * boots next is ABOUT to make some. Each boots its own fresh scratch database, so each
         * Flyway applies the schema itself; the auth rows are seeded right after.
         */
        @BeforeAll
        @JvmStatic
        fun bootTargetsAndSeed() {
            val encryptionKey = Base64.getEncoder().encodeToString(ByteArray(SECRET_BYTES).also { random.nextBytes(it) })
            val common =
                arrayOf(
                    "--management.server.port=0",
                    "--datapipelines.redis.password=",
                    "--datapipelines.redis.host=${SharedE2e.redisHost}",
                    "--datapipelines.redis.port=${SharedE2e.redisPort}",
                    "--datapipelines.jwt.secret=$JWT_SECRET",
                    "--datapipelines.db.encryption-key=$encryptionKey",
                    "--datapipelines.auth.local.enabled=true",
                    "--datapipelines.auth.base-url=http://localhost:8080",
                    "--datapipelines.posture=development",
                )
            val restContext =
                boot(
                    common,
                    restDb,
                    arrayOf(
                        "--datapipelines.env=vt-rest-target",
                        "--datapipelines.deployment.authoring-enabled=true",
                    ),
                )
            restTarget =
                Deployment(
                    restContext,
                    ScratchJdbc(restDb.jdbcUrl, restDb.username, restDb.password),
                )
            restTargetPort = portOf(restContext)
            val receiverContext =
                boot(
                    common,
                    promoDb,
                    arrayOf(
                        "--datapipelines.env=vt-receiver",
                        "--datapipelines.deployment.authoring-enabled=false",
                        "--datapipelines.deployment.promotion.server-key=$SERVER_KEY",
                    ),
                )
            receiver =
                Deployment(
                    receiverContext,
                    ScratchJdbc(promoDb.jdbcUrl, promoDb.username, promoDb.password),
                )
            receiverPort = portOf(receiverContext)

            seedWorkspaces(checkNotNull(restTarget).jdbc, WS_REST, WS_C29)
            seedWorkspaces(checkNotNull(receiver).jdbc, WS_PROMO, WS_PROMO2)
        }

        /** One deployment boot — command-line args, which win over the yml's `${...}` defaults. */
        private fun boot(
            common: Array<String>,
            db: SharedE2e.SharedPostgresRef,
            deploymentArgs: Array<String>,
        ): ConfigurableApplicationContext =
            SpringApplicationBuilder(DatapipelinesApplication::class.java)
                .run(
                    *(
                        common +
                            arrayOf(
                                "--server.port=0",
                                "--spring.datasource.url=${db.jdbcUrl}",
                                "--spring.datasource.username=${db.username}",
                                "--spring.datasource.password=${db.password}",
                            ) +
                            deploymentArgs
                    ),
                )

        @AfterAll
        @JvmStatic
        fun closeTargets() {
            restTarget?.context?.close()
            receiver?.context?.close()
        }

        private fun portOf(context: ConfigurableApplicationContext): Int =
            Integer.parseInt(checkNotNull(context.environment.getProperty("local.server.port")))

        private fun seedWorkspaces(
            jdbc: ScratchJdbc,
            vararg names: String,
        ) {
            jdbc.execute(
                SharedE2e.withHumanDirectory(
                    """
                    INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin)
                    VALUES ('$ADMIN_USER_ID', '$ADMIN_EMAIL', 'E2E L1c', 'test', 'e2e-l1c-sub', TRUE, TRUE)
                    """.trimIndent(),
                ),
            )
            names.forEach { name ->
                val id = UUID.nameUUIDFromBytes(name.toByteArray(Charsets.UTF_8)).toString()
                jdbc.execute(
                    "INSERT INTO workspaces (id, name, display_name) VALUES ('$id', '$name', 'Transfer $name')",
                )
                jdbc.execute(
                    "INSERT INTO workspace_members (workspace_id, user_id, role) VALUES ('$id', '$ADMIN_USER_ID', 'workspace_admin')",
                )
            }
        }

        /** One hand-booted deployment: its context (the port) and its database (the truth). */
        private class Deployment(
            val context: ConfigurableApplicationContext,
            val jdbc: ScratchJdbc,
        )
    }

    /**
     * A tiny JDBC reader — the suites in this module read rows directly rather than through
     * Spring, and what landed in a target is a DATABASE fact, not a service's own report.
     */
    private class ScratchJdbc(
        private val url: String,
        private val user: String,
        private val password: String,
    ) {
        fun scalar(sql: String): String = row(sql).values.first()

        fun rowOrNull(sql: String): Map<String, String>? =
            DriverManager.getConnection(url, user, password).use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery(sql).use(::rowAt)
                }
            }

        private fun rowAt(rs: java.sql.ResultSet): Map<String, String>? =
            if (!rs.next()) {
                null
            } else {
                (1..rs.metaData.columnCount).associate { i -> rs.metaData.getColumnLabel(i) to (rs.getString(i) ?: "") }
            }

        fun row(sql: String): Map<String, String> =
            DriverManager.getConnection(url, user, password).use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery(sql).use { rs ->
                        check(rs.next()) { "no row for: $sql" }
                        (1..rs.metaData.columnCount).associate { i ->
                            rs.metaData.getColumnLabel(i) to (rs.getString(i) ?: "")
                        }
                    }
                }
            }

        fun execute(sql: String) {
            DriverManager.getConnection(url, user, password).use { connection ->
                connection.createStatement().use { it.execute(sql) }
            }
        }
    }
}

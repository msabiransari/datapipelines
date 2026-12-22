package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.integration.E2eSession.asSession
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.restassured.RestAssured
import io.restassured.http.ContentType
import io.restassured.response.Response
import io.restassured.specification.RequestSpecification
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * **The stored history before the end user's id (#1124 r2, C3: H3.1 the inventory, H3.2 import and restore).**
 *
 * The application runs on a metadata database THIS class owns (a scratch database on the shared server, migrated and
 * seeded by the application's own start), so "the state a fresh install has" is exactly what the inventory reads first.
 *
 * - **(a) the fresh install**: [EndUserStoredVersionInventory] over the database the start left — no finding, every
 *   row read.
 * - **(b) planted history**: pipelines, sets and templates saved through REST, then history written past the
 *   validators the way an older save could have stored it — a declaration of each other shape in every position
 *   (current, an older release, discarded, draft), a set control of the name (current and older), a set whose control
 *   only pins a template that binds the name, a template a pipeline node pins, a dashboard binding and override (current,
 *   older and discarded); **(c) controls**: rows that never mention the name, a pipeline whose description alone says
 *   it, a template that binds the name at a version nothing pins, and one nothing pins at all. The inventory must report
 *   exactly the planted positions.
 * - **P1–P7** through the real routes over real stored versions: a discarded pipeline version of each other shape is
 *   refused at restore and each shape at import; a discarded dashboard version that binds and overrides the name, over
 *   a REAL stored release declaring it, is refused at restore and at import; the controls succeed. Every refusal names
 *   the field's path, is compared whole, and leaves the lifecycle as it was: the versions' statuses, the current
 *   pointer and the four version tables' row counts. The imports (P4, P6, P7) export objects of their own, which no
 *   restore case names, so a restore that is wrongly accepted cannot change what an import sends (#1124 r3).
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(classes = [DatapipelinesApplication::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
@Suppress("LargeClass") // one walk over one fixture, as the sibling E2Es are
class DashboardEndUserHistoryE2eTest {
    @LocalServerPort
    private var port: Int = 0

    private val mapper = ObjectMapper()

    private val inventory = EndUserStoredVersionInventory(OWN.jdbcUrl, OWN.username, OWN.password)

    /** The `reads` board is saved through REST, so its stored hash is the product's own (an import checks it). */
    private val boardReads by lazy { idOf("dashboards", BOARD_READS_NAME) }

    @Test
    @Order(1)
    fun `(a) the fresh install - no stored version uses the name, and every row of the four tables is read`() {
        val report = inventory.run()
        report.lines().forEach { println("C3-INVENTORY-A $it") }
        report.coverage.forEach { withClue(it) { it.rowsRead shouldBe it.rowCount } }
        withClue(report.lines().joinToString("\n")) { report.findings.shouldBeEmpty() }
    }

    @Test
    @Order(2)
    fun `fixture - templates, pipelines and sets saved through REST, the history planted past the validators`() {
        seedPeople()
        registerDatasource()
        seedLookupAccounts()
        TEMPLATES.forEach { (name, body) -> createTemplate(name, body) }
        TEMPLATES.keys.forEach(::releaseTemplateBySql)
        plantTemplateVersion(T_PLAIN, version = 2, body = BINDS_UNPINNED)
        PIPELINES.forEach { (name, pipeline) -> createPipeline(name, pipeline) }
        PIPELINES.keys.forEach(::releasePipelineBySql)
        plantPipelineHistory()
        SETS.forEach(::createSet)
        plantSetHistory()
        seedVisualization()
        seedBoards()
    }

    @Test
    @Order(3)
    fun `(b) the planted history - exactly the planted positions, read by the product's readers, the controls silent`() {
        val report = inventory.run()
        report.lines().forEach { println("C3-INVENTORY-B $it") }
        report.coverage.forEach { withClue(it) { it.rowsRead shouldBe it.rowCount } }
        withClue(report.lines().joinToString("\n")) {
            report.findings.map { it.key } shouldContainExactlyInAnyOrder EXPECTED_FINDINGS
            report.findings.map { "${it.key} ${it.current} ${it.status}" } shouldContainExactlyInAnyOrder EXPECTED_STATES
            report.reachedOnlyThroughPin shouldBe listOf("parameter_set_versions $SET_OPTIONS v1")
        }
    }

    @Test
    @Order(4)
    fun `P1 - a discarded pipeline version of another type is refused at restore, the lifecycle unchanged`() {
        refusedAtRestore(version = 2, reason = "type")
    }

    @Test
    @Order(5)
    fun `P2 - a discarded pipeline version whose declaration is not required is refused at restore, the lifecycle unchanged`() {
        refusedAtRestore(version = 3, reason = "not_required")
    }

    @Test
    @Order(6)
    fun `P3 - a discarded multi-valued pipeline version is refused at restore, the lifecycle unchanged`() {
        refusedAtRestore(version = 4, reason = "cardinality")
    }

    @Test
    @Order(7)
    fun `P4a - a pipeline import of another type is refused with the same reason and nothing lands`() {
        refusedAtImport("type") { it.put("type", "INTEGER") }
    }

    @Test
    @Order(8)
    fun `P4b - a pipeline import whose declaration is not required is refused with the same reason and nothing lands`() {
        refusedAtImport("not_required") { it.put("required", false).put("default", "nobody") }
    }

    @Test
    @Order(9)
    fun `P4c - a multi-valued pipeline import is refused with the same reason and nothing lands`() {
        refusedAtImport("cardinality") { it.put("cardinality", "MULTI") }
    }

    @Test
    @Order(10)
    fun `P5 - restoring a discarded dashboard version that binds and overrides the name is refused on both paths`() {
        val before = lifecycle("dashboard_versions", "dashboards", "dashboard_id", boardReads)
        val refused = admin().body("").post("/api/v1/dashboards/$boardReads/versions/2/restore")
        withClue(refused.asString().take(EXCERPT * 2)) {
            refused.statusCode shouldBe BAD_REQUEST
            failures(refused) shouldContainExactlyInAnyOrder
                listOf(
                    "$BODY_INVALID end_user_bound dashboard=$BOARD_READS_NAME version=2 path=sources[0].parameters.$NAME",
                    "$BODY_INVALID end_user_overridden dashboard=$BOARD_READS_NAME version=2 path=outgoing_overrides.s1.$NAME",
                )
        }
        lifecycle("dashboard_versions", "dashboards", "dashboard_id", boardReads) shouldBe before
    }

    @Test
    @Order(11)
    fun `P6 - importing the same dashboard document is refused on both paths and nothing lands`() {
        val board = idOf("dashboards", BOARD_IMPORT_NAME)
        val envelope = exportedDashboard(board)
        val bent = envelope.deepCopy()
        val dashboard = bent.path("dashboard") as ObjectNode
        (dashboard.path("sources").path(0).path("parameters") as ObjectNode).set<JsonNode>(NAME, mapper.readTree("""{"value":"x"}"""))
        dashboard.set<JsonNode>("outgoing_overrides", mapper.readTree("""{"s1":{"$NAME":{"value":"y"}}}"""))
        val before = lifecycle("dashboard_versions", "dashboards", "dashboard_id", board)
        val refused = admin().contentType(ContentType.JSON).body(mapper.writeValueAsString(bent)).post("/api/v1/dashboards/import")
        val source = "source=$BOARD_IMPORT_NAME exported-version=${currentVersion("dashboards", BOARD_IMPORT_NAME)}"
        println("C3-P6 $source failures=${failures(refused)}")
        withClue(refused.asString().take(EXCERPT * 2)) {
            refused.statusCode shouldBe BAD_REQUEST
            failures(refused) shouldContainExactlyInAnyOrder
                listOf(
                    "$BODY_INVALID end_user_bound path=sources[0].parameters.$NAME",
                    "$BODY_INVALID end_user_overridden path=outgoing_overrides.s1.$NAME",
                )
        }
        lifecycle("dashboard_versions", "dashboards", "dashboard_id", board) shouldBe before
    }

    @Test
    @Order(12)
    fun `P7 - the controls succeed - clean imports of each, a compatible pipeline and a clean dashboard restore`() {
        // The round trips first, over releases saved through REST (a planted version's stored hash is a stand-in), each
        // its own object: no restore case names them.
        val pipelineImport =
            admin()
                .contentType(ContentType.JSON)
                .body(mapper.writeValueAsString(exportedPipeline(P_CLEAN)))
                .post("/api/v1/pipelines/import")
        withClue(pipelineImport.asString().take(EXCERPT)) { pipelineImport.statusCode shouldBe OK }
        val boardImport =
            admin()
                .contentType(ContentType.JSON)
                .body(mapper.writeValueAsString(exportedDashboard(idOf("dashboards", BOARD_CLEAN_NAME))))
                .post("/api/v1/dashboards/import")
        withClue(boardImport.asString().take(EXCERPT)) { boardImport.statusCode shouldBe OK }

        val pipelineId = idOf("pipelines", P_RESTORE)
        val restoredPipeline = admin().body("").post("/api/v1/pipelines/$pipelineId/versions/5/restore")
        withClue(restoredPipeline.asString().take(EXCERPT)) { restoredPipeline.statusCode shouldBe OK }
        status("pipeline_versions", "pipeline_id", pipelineId, 5) shouldBe "RELEASED"

        val restoredBoard = admin().body("").post("/api/v1/dashboards/$boardReads/versions/3/restore")
        withClue(restoredBoard.asString().take(EXCERPT)) { restoredBoard.statusCode shouldBe OK }
        status("dashboard_versions", "dashboard_id", boardReads, 3) shouldBe "RELEASED"

        val validated = admin().post("/api/v1/dashboards/$boardReads/validate")
        withClue(validated.asString().take(EXCERPT)) {
            validated.statusCode shouldBe OK
            validated.jsonPath().getBoolean("data.reads_end_user") shouldBe true
            validated.jsonPath().getBoolean("data.valid") shouldBe true
        }
    }

    @Test
    @Order(13)
    fun `the manual's lookup matches both the relay id and the person's name with one bound term`() {
        val expected = mapper.readTree("""{"end_users":[{"value":"42","display_value":"Anna"}],"truncated":false}""")
        for (term in listOf("42", "anna", "42'\"%_")) {
            val response =
                admin()
                    .contentType(ContentType.JSON)
                    .body(mapper.writeValueAsString(mapOf("search" to term)))
                    .post("/api/v1/dashboards/$boardReads/end-users/search")
            withClue(response.asString().take(EXCERPT)) {
                response.statusCode shouldBe OK
                val want = if (term == "42" || term == "anna") expected else mapper.readTree("""{"end_users":[],"truncated":false}""")
                mapper.readTree(response.asString()) shouldBe want
            }
        }
    }

    @Test
    @Order(14)
    fun `lookup trial checks both metadata orders even when the bound sample finds zero rows`() {
        val reversed = "dphist/templates/lookup_reversed.sql"
        createTemplate(
            reversed,
            "SELECT display_name AS display_value, CAST(account_id AS TEXT) AS value FROM accounts " +
                "WHERE strpos(display_name, :search) > 0 ORDER BY account_id",
        )
        val draft = createLookupBoard("reversed", reversed)
        withClue(draft.asString().take(EXCERPT)) { draft.statusCode shouldBe CREATED }
        val id = draft.jsonPath().getString("data.id")
        val verdict = admin().post("/api/v1/dashboards/$id/validate")
        verdict.statusCode shouldBe OK
        verdict.jsonPath().getBoolean("data.valid") shouldBe true
    }

    @Test
    @Order(15)
    fun `lookup write reports the field and reason before writing any draft`() {
        val cases =
            listOf(
                LookupDiagnostic("quoted", "bind", "SELECT ':search' AS value, 'Label' AS display_value /* :search */ ORDER BY value"),
                LookupDiagnostic("identity", "bind", "SELECT CAST(:end_user_id AS TEXT) AS value, 'Label' AS display_value ORDER BY value"),
                LookupDiagnostic(
                    "interpolation",
                    "bind",
                    "SELECT CAST(:search AS TEXT) AS value, '\${search}' AS display_value ORDER BY value",
                ),
                LookupDiagnostic("unordered", "order", "SELECT CAST(:search AS TEXT) AS value, 'Label' AS display_value"),
                LookupDiagnostic(
                    "column_type",
                    "columns",
                    "SELECT account_id AS value, display_name AS display_value FROM accounts " +
                        "WHERE strpos(display_name, :search) > 0 ORDER BY account_id",
                ),
                LookupDiagnostic(
                    "query",
                    "query",
                    "SELECT id AS value, label AS display_value FROM missing_lookup_table " +
                        "WHERE strpos(label, :search) > 0 ORDER BY id",
                ),
                LookupDiagnostic(
                    "write",
                    "query",
                    "WITH changed AS (UPDATE accounts SET display_name = 'changed' WHERE length(CAST(:search AS TEXT)) > 0 " +
                        "RETURNING account_id, display_name) " +
                        "SELECT CAST(account_id AS TEXT) AS value, display_name AS display_value FROM changed ORDER BY account_id",
                ),
            )
        for ((name, reason, query) in cases) {
            val template = "dphist/templates/lookup_$name.sql"
            createTemplate(template, query)
            val refusal = createLookupBoard("refused_$name", template)
            withClue(refusal.asString().take(EXCERPT)) {
                refusal.statusCode shouldBe BAD_REQUEST
                refusal.jsonPath().getString("error.details.failures[0].path") shouldBe "end_user_lookup.template"
                refusal.jsonPath().getString("error.details.failures[0].details.reason") shouldBe "end_user_lookup_$reason"
            }
            rows(
                "SELECT id FROM dashboards WHERE name = 'dphist/boards/refused_$name' AND workspace_id = '$WORKSPACE_ID'",
            ).shouldBeEmpty()
        }
        assertLookupTrialLeavesAccountsAlone()
    }

    private fun assertLookupTrialLeavesAccountsAlone() {
        DriverManager.getConnection(source.jdbcUrl, source.username, source.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT display_name FROM accounts").use { rows ->
                    rows.next() shouldBe true
                    rows.getString(1) shouldBe "Anna"
                    rows.next() shouldBe false
                }
            }
        }
    }

    private data class LookupDiagnostic(
        val name: String,
        val reason: String,
        val query: String,
    )

    @Test
    @Order(16)
    fun `discarding the sole release clears its datasource guard and restore checks the removed lookup`() {
        val datasource = "dphist-lookup-only"
        registerDatasource(datasource)
        val draft = createLookupBoard("lookup_history", T_LOOKUP, datasource)
        withClue(draft.asString().take(EXCERPT)) { draft.statusCode shouldBe CREATED }
        val id = draft.jsonPath().getString("data.id")
        val hash = draft.jsonPath().getString("data.body_hash")
        val dashboardPath = "/api/v1/dashboards/$id"
        val datasourcePath = "/api/v1/datasources/$datasource"
        val released = admin().header("If-Match", hash).post("$dashboardPath/release")
        withClue(released.asString().take(EXCERPT)) { released.statusCode shouldBe OK }
        val pinned = admin().delete(datasourcePath)
        pinned.statusCode shouldBe 409
        pinned.jsonPath().getString("error.code") shouldBe "datasource.in_use"
        pinned.jsonPath().getString("error.details.references[0].path") shouldBe "end_user_lookup.datasource"

        val discarded = admin().post("$dashboardPath/versions/1/discard")
        withClue(discarded.asString().take(EXCERPT)) { discarded.statusCode shouldBe OK }
        val before = lifecycle("dashboard_versions", "dashboards", "dashboard_id", id)
        status("dashboard_versions", "dashboard_id", id, 1) shouldBe DISCARDED
        admin().delete(datasourcePath).statusCode shouldBe 204

        val restore = admin().post("$dashboardPath/versions/1/restore")
        withClue(restore.asString().take(EXCERPT)) {
            restore.statusCode shouldBe BAD_REQUEST
            restore.jsonPath().getString("error.details.failures[0].code") shouldBe "dashboard.validation.dependency_not_found"
            restore.jsonPath().getString("error.details.failures[0].path") shouldBe "end_user_lookup.datasource"
        }
        lifecycle("dashboard_versions", "dashboards", "dashboard_id", id) shouldBe before
    }

    @Test
    @Order(17)
    fun `a discarded lookup still guards its datasource while a lookup-free release survives`() {
        val datasource = "dphist-lookup-retained"
        registerDatasource(datasource)
        val draft = createLookupBoard("lookup_retained", T_LOOKUP, datasource)
        withClue(draft.asString().take(EXCERPT)) { draft.statusCode shouldBe CREATED }
        val dashboardPath = "/api/v1/dashboards/${draft.jsonPath().getString("data.id")}"
        val released = admin().header("If-Match", draft.jsonPath().getString("data.body_hash")).post("$dashboardPath/release")
        withClue(released.asString().take(EXCERPT)) { released.statusCode shouldBe OK }

        val lookupFree = (mapper.readTree(board()) as ObjectNode).put("name", "dphist/boards/lookup_retained")
        lookupFree.remove("end_user_lookup")
        (lookupFree.at("/sources/0/pipeline") as ObjectNode).put("name", P_QUIET)
        val newDraft =
            admin()
                .header("If-Match", released.jsonPath().getString("data.body_hash"))
                .contentType(ContentType.JSON)
                .body(lookupFree.toString())
                .put(dashboardPath)
        withClue(newDraft.asString().take(EXCERPT)) { newDraft.statusCode shouldBe OK }
        val live = admin().header("If-Match", newDraft.jsonPath().getString("data.body_hash")).post("$dashboardPath/release")
        withClue(live.asString().take(EXCERPT)) { live.statusCode shouldBe OK }
        admin().post("$dashboardPath/versions/1/discard").statusCode shouldBe OK

        val datasourcePath = "/api/v1/datasources/$datasource"
        val refused = admin().delete(datasourcePath)
        refused.statusCode shouldBe 409
        refused.jsonPath().getInt("error.details.references[0].dashboard_version") shouldBe 1
        refused.jsonPath().getString("error.details.references[0].version_status") shouldBe DISCARDED
        val dialogPath = "/partials/datasources/$datasource/delete"
        val dialog = admin().get(dialogPath)
        dialog.statusCode shouldBe OK
        dialog.asString() shouldContain "data-usage-kind=\"dashboard\""
        dialog.asString() shouldContain "dphist/boards/lookup_retained"
        dialog.asString() shouldContain "end_user_lookup.datasource"
        dialog.asString() shouldNotContain "datasource-delete-confirm\""
        currentVersion("dashboards", "dphist/boards/lookup_retained") shouldBe "2"
        admin().post("$dashboardPath/versions/2/discard").statusCode shouldBe OK
        admin().get(dialogPath).asString() shouldContain "data-verb=\"datasource-delete-confirm\""
        admin().delete(datasourcePath).statusCode shouldBe 204
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    @Order(18)
    fun `a local write rechecks the exact lookup after an edit or an equal-content release during its trial`(release: Boolean) {
        val scenario = if (release) "release" else "edit"
        val template = "dphist/templates/trial_$scenario.sql"
        val query = TEMPLATES.getValue(T_LOOKUP)
        createTemplate(template, query)
        val hash = templateHash(template, 1)
        val suffix = "trial_$scenario"
        val response =
            writeDuringLookupTrial(suffix, template, DATASOURCE) {
                val edit = admin().header("If-Match", hash).contentType(ContentType.JSON)
                val changed =
                    if (release) {
                        edit.body("""{"name":"$template"}""").post("/api/v1/templates/release")
                    } else {
                        edit.body(templateDocument(template, "$query DESC")).put("/api/v1/templates")
                    }
                withClue(changed.asString().take(EXCERPT)) { changed.statusCode shouldBe OK }
            }
        withClue(response.asString().take(EXCERPT)) {
            if (release) {
                response.statusCode shouldBe CREATED
            } else {
                response.statusCode shouldBe BAD_REQUEST
                response.jsonPath().getString("error.details.failures[0].path") shouldBe "end_user_lookup.template"
                response.jsonPath().getString("error.details.failures[0].details.reason") shouldBe "end_user_lookup_changed"
                assertNoBoard(suffix)
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["revoke", "delete", "recreate"])
    @Order(19)
    fun `a lookup write rechecks datasource visibility and incarnation while its trial is in flight`(change: String) {
        val datasource = "dphist-trial-$change"
        val suffix = "trial_$change"
        registerDatasource(datasource)
        val response =
            writeDuringLookupTrial(suffix, T_LOOKUP, datasource) {
                val path = "/api/v1/datasources/$datasource"
                if (change == "revoke") {
                    admin().delete("$path/grants/$WORKSPACE").statusCode shouldBe 204
                } else {
                    admin().delete(path).statusCode shouldBe 204
                    if (change == "recreate") {
                        val retired = datasourceIncarnation(datasource)
                        // A fixture-only physical removal lets REST registration mint an unrelated incarnation of the same name.
                        sql("DELETE FROM datasources WHERE name = '$datasource' AND is_deleted")
                        registerDatasource(datasource)
                        (datasourceIncarnation(datasource) == retired) shouldBe false
                    }
                }
            }
        withClue(response.asString().take(EXCERPT)) {
            response.statusCode shouldBe BAD_REQUEST
            response.jsonPath().getString("error.details.failures[0].path") shouldBe "end_user_lookup.datasource"
            if (change == "recreate") {
                response.jsonPath().getString("error.details.failures[0].details.reason") shouldBe "end_user_lookup_changed"
            } else {
                response.jsonPath().getString("error.details.failures[0].code") shouldBe "dashboard.validation.dependency_not_found"
            }
            assertNoBoard(suffix)
        }
    }

    private fun datasourceIncarnation(datasource: String): String =
        rows("SELECT incarnation_id FROM datasources WHERE name = '$datasource'").single().getValue("incarnation_id")

    @Test
    @Order(20)
    fun `a sole draft template cannot be taken with its entity while a working board pins it`() {
        val suffix = "sole_draft_template"
        val template = "dphist/templates/$suffix.sql"
        createTemplate(template, TEMPLATES.getValue(T_LOOKUP))
        val board = createLookupBoard(suffix, template)
        withClue(board.asString().take(EXCERPT)) { board.statusCode shouldBe CREATED }
        val id = board.jsonPath().getString("data.id")
        val hash = board.jsonPath().getString("data.body_hash")
        val entity = admin().queryParam("name", template).delete("/api/v1/templates")
        assertLookupPinRefusal(entity, suffix)
        val version = admin().queryParam("name", template).queryParam("version", 1).delete("/api/v1/templates/version")
        assertLookupPinRefusal(version, suffix)
        status("dashboard_versions", "dashboard_id", id, 1) shouldBe DRAFT
        admin().header("If-Match", hash).post("/api/v1/dashboards/$id/draft/discard").statusCode shouldBe 204
        admin().queryParam("name", template).delete("/api/v1/templates").statusCode shouldBe 204
        assertNoBoard(suffix)
        rows("SELECT id FROM templates WHERE name = '$template' AND workspace_id = '$WORKSPACE_ID'").shouldBeEmpty()
    }

    @Test
    @Order(21)
    fun `the live exact template guard follows its lookup draft then the release and ignores the discarded board`() {
        val suffix = "live_template"
        val template = "dphist/templates/$suffix.sql"
        val query = TEMPLATES.getValue(T_LOOKUP)
        createTemplate(template, query)
        releaseTemplateBySql(template)
        val updated =
            admin()
                .header("If-Match", templateHash(template, 1))
                .contentType(ContentType.JSON)
                .body(templateDocument(template, "$query DESC"))
                .put("/api/v1/templates")
        withClue(updated.asString().take(EXCERPT)) { updated.statusCode shouldBe OK }
        val board = createLookupBoard(suffix, template, version = 2)
        withClue(board.asString().take(EXCERPT)) { board.statusCode shouldBe CREATED }
        val boardId = board.jsonPath().getString("data.id")
        val live = "/api/v1/dashboards/$boardId"
        val purge = admin().queryParam("name", template).queryParam("version", 2).delete("/api/v1/templates/version")
        assertLookupPinRefusal(purge, suffix)
        releaseBoardWithLookupPlan(boardId, board.jsonPath().getString("data.body_hash"), template)
        val discard = {
            admin().contentType(ContentType.JSON).body("""{"name":"$template","version":2}""").post("/api/v1/templates/version/discard")
        }
        assertLookupPinRefusal(discard(), suffix)
        admin().post("$live/versions/1/discard").statusCode shouldBe OK
        withClue("discarded dashboards release their live exact pin") { discard().statusCode shouldBe OK }
        currentVersion("templates", template) shouldBe "1"
        status("template_versions", "template_id", idOf("templates", template), 2) shouldBe DISCARDED
        val before = lifecycle("dashboard_versions", "dashboards", "dashboard_id", boardId)
        val restore = admin().post("$live/versions/1/restore")
        withClue(restore.asString().take(EXCERPT)) {
            restore.statusCode shouldBe BAD_REQUEST
            restore.jsonPath().getString("error.details.failures[0].path") shouldBe "end_user_lookup.template"
            restore.jsonPath().getString("error.details.failures[0].details.status") shouldBe DISCARDED
        }
        lifecycle("dashboard_versions", "dashboards", "dashboard_id", boardId) shouldBe before
    }

    private fun releaseBoardWithLookupPlan(
        boardId: String,
        hash: String,
        template: String,
    ) {
        val preview = admin().get("/partials/dashboards/$boardId/lifecycle/release")
        preview.statusCode shouldBe OK
        val html = preview.asString()
        html shouldContain "data-name=\"$template\""
        val treeHash = releasePlanInput(html, "tree_hash")
        val selected = listOf(releasePlanInput(html, "include_dependencies"))
        val emptyConsent = postLookupReleasePlan(boardId, hash, treeHash, emptyList())
        emptyConsent.statusCode shouldBe 409
        emptyConsent.jsonPath().getString("error.code") shouldBe "dashboard.release.dependency_not_released"
        val staleHash = treeHash.dropLast(1) + if (treeHash.endsWith('0')) '1' else '0'
        val stalePlan = postLookupReleasePlan(boardId, hash, staleHash, selected)
        withClue(stalePlan.asString().take(EXCERPT)) {
            stalePlan.statusCode shouldBe 409
            stalePlan.jsonPath().getString("error.code") shouldBe "dashboard.release.plan_conflict"
        }
        val staleBody = postLookupReleasePlan(boardId, "0".repeat(64), treeHash, selected)
        staleBody.statusCode shouldBe 409
        staleBody.jsonPath().getString("error.code") shouldBe "dashboard.version.conflict"
        val templateId = idOf("templates", template)
        status("template_versions", "template_id", templateId, 2) shouldBe DRAFT
        status("dashboard_versions", "dashboard_id", boardId, 1) shouldBe DRAFT
        val released = postLookupReleasePlan(boardId, hash, treeHash, selected)
        withClue(released.asString().take(EXCERPT)) { released.statusCode shouldBe OK }
        status("template_versions", "template_id", templateId, 2) shouldBe RELEASED
        status("dashboard_versions", "dashboard_id", boardId, 1) shouldBe RELEASED
    }

    private fun releasePlanInput(
        html: String,
        name: String,
    ): String {
        val input = Regex("""<input\b(?=[^>]*\bname="$name")[^>]*\bvalue="([^"]+)"""")
        return checkNotNull(input.find(html)?.groupValues?.get(1)) { "the release dialog omitted $name" }
    }

    private fun postLookupReleasePlan(
        boardId: String,
        hash: String,
        treeHash: String,
        selection: List<String>,
    ): Response =
        admin()
            .header("If-Match", hash)
            .contentType(ContentType.JSON)
            .body(mapper.writeValueAsString(mapOf("tree_hash" to treeHash, "include_dependencies" to selection)))
            .post("/api/v1/dashboards/$boardId/release")

    private fun templateHash(
        template: String,
        version: Int,
    ): String =
        rows(
            "SELECT v.body_hash FROM template_versions v JOIN templates t ON t.id = v.template_id " +
                "WHERE t.workspace_id = '$WORKSPACE_ID' AND t.name = '$template' AND v.version = $version",
        ).single().getValue("body_hash")

    @Test
    @Order(22)
    fun `the sole draft purge sees a discarded lookup pin until the board has only discarded versions`() {
        val suffix = "stored_template_pin"
        val template = "dphist/templates/$suffix.sql"
        val id = UUID.randomUUID().toString()
        createTemplate(template, TEMPLATES.getValue(T_LOOKUP))
        // Current APIs cannot release a board pinned to a draft template. Plant the historical state for the entity guard.
        val historical =
            (mapper.readTree(board()) as ObjectNode).also {
                (it.at("/end_user_lookup/template") as ObjectNode).put("id", template)
            }
        val current =
            historical.deepCopy().also {
                it.remove("end_user_lookup")
                (it.at("/sources/0/pipeline") as ObjectNode).put("name", P_QUIET)
            }
        seedBoard(id, "dphist/boards/$suffix", listOf(historical.toString(), current.toString()), listOf(DISCARDED, RELEASED))
        sql("UPDATE dashboards SET current_version = 2 WHERE id = '$id'")
        val purge = {
            admin()
                .header("If-Match", templateHash(template, 1))
                .contentType(ContentType.JSON)
                .body("""{"name":"$template"}""")
                .post("/api/v1/templates/draft/discard")
        }
        assertLookupPinRefusal(purge(), suffix)
        currentVersion("dashboards", "dphist/boards/$suffix") shouldBe "2"
        admin().post("/api/v1/dashboards/$id/versions/2/discard").statusCode shouldBe OK
        purge().statusCode shouldBe 204
        status("dashboard_versions", "dashboard_id", id, 1) shouldBe DISCARDED
        status("dashboard_versions", "dashboard_id", id, 2) shouldBe DISCARDED
        currentVersion("dashboards", "dphist/boards/$suffix") shouldBe "NULL"
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    @Order(23)
    fun `the workspace guard serializes lookup write and datasource removal in each direction`(writeFirst: Boolean) {
        val side = if (writeFirst) "write" else "delete"
        val datasource = "dphist-guard-$side"
        val suffix = "guard_$side"
        registerDatasource(datasource)
        val write = { createLookupBoard(suffix, T_LOOKUP, datasource) }
        val remove = { admin().delete("/api/v1/datasources/$datasource") }
        if (writeFirst) {
            val (written, refused) = orderBehindWorkspaceGuard(write, remove)
            withClue(written.asString().take(EXCERPT)) { written.statusCode shouldBe CREATED }
            val id = written.jsonPath().getString("data.id")
            status("dashboard_versions", "dashboard_id", id, 1) shouldBe DRAFT
            refused.statusCode shouldBe 409
            refused.jsonPath().getString("error.code") shouldBe "datasource.in_use"
            refused.jsonPath().getList<String>("error.details.referencing_dashboards") shouldBe listOf("dphist/boards/$suffix")
        } else {
            val (deleted, refused) = orderBehindWorkspaceGuard(remove, write)
            deleted.statusCode shouldBe 204
            withClue(refused.asString().take(EXCERPT)) {
                refused.statusCode shouldBe BAD_REQUEST
                refused.jsonPath().getString("error.details.failures[0].path") shouldBe "end_user_lookup.datasource"
            }
            assertNoBoard(suffix)
        }
    }

    private fun orderBehindWorkspaceGuard(
        first: () -> Response,
        second: () -> Response,
    ): Pair<Response, Response> {
        val executor = Executors.newFixedThreadPool(2)
        try {
            DriverManager.getConnection(OWN.jdbcUrl, OWN.username, OWN.password).use { blocker ->
                blocker.autoCommit = false
                val pid = holdWorkspaceGuard(blocker)
                val firstReply = executor.submit<Response> { first() }
                awaitGuardWaiters(pid, 1)
                val secondReply = executor.submit<Response> { second() }
                awaitGuardWaiters(pid, 2)
                blocker.rollback()
                return firstReply.get(TRIAL_WAIT_SECONDS, TimeUnit.SECONDS) to secondReply.get(TRIAL_WAIT_SECONDS, TimeUnit.SECONDS)
            }
        } finally {
            executor.shutdownNow()
        }
    }

    private fun holdWorkspaceGuard(connection: Connection): Int =
        connection.createStatement().use { statement ->
            statement.execute("SELECT id FROM workspaces WHERE id = '$WORKSPACE_ID' FOR NO KEY UPDATE")
            statement.executeQuery("SELECT pg_backend_pid()").use { result ->
                check(result.next())
                result.getInt(1)
            }
        }

    private fun awaitGuardWaiters(
        pid: Int,
        required: Int,
    ) {
        val query =
            """
            WITH RECURSIVE waiting(pid) AS (
              SELECT pid FROM pg_stat_activity WHERE $pid = ANY(pg_blocking_pids(pid))
              UNION
              SELECT activity.pid FROM pg_stat_activity activity JOIN waiting ON waiting.pid = ANY(pg_blocking_pids(activity.pid))
            ) SELECT COUNT(*) AS n FROM waiting
            """.trimIndent()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TRIAL_WAIT_SECONDS)
        while (System.nanoTime() < deadline) {
            if (rows(query).single().getValue("n").toInt() >= required) return
            Thread.sleep(20)
        }
        error("$required lookup writers did not reach the held workspace guard")
    }

    private fun assertLookupPinRefusal(
        response: Response,
        suffix: String,
    ) {
        withClue(response.asString().take(EXCERPT)) {
            response.statusCode shouldBe 409
            response.jsonPath().getString("error.code") shouldBe "template.in_use"
            response.jsonPath().getList<String>("error.details.referencing_dashboards") shouldBe listOf("dphist/boards/$suffix")
        }
    }

    private fun assertNoBoard(suffix: String) {
        rows("SELECT id FROM dashboards WHERE name = 'dphist/boards/$suffix' AND workspace_id = '$WORKSPACE_ID'").shouldBeEmpty()
    }

    private fun writeDuringLookupTrial(
        suffix: String,
        template: String,
        datasource: String,
        change: () -> Unit,
    ): Response {
        val executor = Executors.newSingleThreadExecutor()
        try {
            DriverManager.getConnection(source.jdbcUrl, source.username, source.password).use { blocker ->
                blocker.autoCommit = false
                blocker.createStatement().use { it.execute("LOCK TABLE accounts IN ACCESS EXCLUSIVE MODE") }
                val pending = executor.submit<Response> { createLookupBoard(suffix, template, datasource) }
                awaitLookupTrial()
                change()
                pending.isDone shouldBe false
                blocker.rollback()
                return pending.get(TRIAL_WAIT_SECONDS, TimeUnit.SECONDS)
            }
        } finally {
            executor.shutdownNow()
        }
    }

    private fun awaitLookupTrial() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TRIAL_WAIT_SECONDS)
        DriverManager.getConnection(source.jdbcUrl, source.username, source.password).use { probe ->
            while (System.nanoTime() < deadline) {
                if (lookupTrialIsWaiting(probe)) return
                Thread.sleep(20)
            }
        }
        error("the lookup trial did not reach the datasource lock")
    }

    private fun lookupTrialIsWaiting(probe: Connection): Boolean {
        val query =
            "SELECT EXISTS (SELECT 1 FROM pg_stat_activity WHERE datname = current_database() " +
                "AND wait_event_type = 'Lock' AND query LIKE '%FROM accounts%')"
        return probe.createStatement().use { statement ->
            statement.executeQuery(query).use { it.next() && it.getBoolean(1) }
        }
    }

    private fun createLookupBoard(
        suffix: String,
        template: String,
        datasource: String = DATASOURCE,
        version: Int = 1,
    ): Response {
        val document = (mapper.readTree(board()) as ObjectNode).put("name", "dphist/boards/$suffix")
        (document.at("/end_user_lookup/template") as ObjectNode).put("id", template).put("version", version)
        (document.path("end_user_lookup") as ObjectNode).put("datasource", datasource)
        return admin().contentType(ContentType.JSON).body(document.toString()).post("/api/v1/dashboards")
    }

    private fun seedLookupAccounts() {
        DriverManager.getConnection(source.jdbcUrl, source.username, source.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("CREATE TABLE accounts (account_id INTEGER NOT NULL, display_name TEXT NOT NULL)")
                statement.execute("INSERT INTO accounts VALUES (42, 'Anna')")
            }
        }
    }

    // ------------------------------------------------------------------------- one shape per case (#1124 r4, Q3)

    /**
     * The restore of `restore`'s discarded [version], one declaration shape: refused with the field's path, compared
     * whole, and the lifecycle equal before and after. One case per shape, so no shape hides behind another's failure.
     */
    private fun refusedAtRestore(
        version: Int,
        reason: String,
    ) {
        val id = idOf("pipelines", P_RESTORE)
        val before = lifecycle("pipeline_versions", "pipelines", "pipeline_id", id)
        val refused = admin().body("").post("/api/v1/pipelines/$id/versions/$version/restore")
        withClue("v$version ${refused.asString().take(EXCERPT)}") {
            refused.statusCode shouldBe BAD_REQUEST
            failures(refused) shouldBe listOf("$SHAPE_CODE $reason pipeline=$P_RESTORE version=$version path=$FIELD")
        }
        lifecycle("pipeline_versions", "pipelines", "pipeline_id", id) shouldBe before
    }

    /**
     * The import of `import`'s exported document, its declaration bent to one shape by [bend]: refused with the same reason
     * and the field's path, compared whole, and nothing lands. One case per shape, as for the restores.
     */
    private fun refusedAtImport(
        reason: String,
        bend: (ObjectNode) -> Unit,
    ) {
        val id = idOf("pipelines", P_IMPORT)
        val bent = exportedPipeline(P_IMPORT)
        bend(bent.path("parameters").path(NAME) as ObjectNode)
        val before = lifecycle("pipeline_versions", "pipelines", "pipeline_id", id)
        val refused = admin().contentType(ContentType.JSON).body(mapper.writeValueAsString(bent)).post("/api/v1/pipelines/import")
        // The caller sent the document, so the refusal names no object: the evidence names where it came from.
        val source = "source=$P_IMPORT exported-version=${currentVersion("pipelines", P_IMPORT)}"
        println("C3-P4 $reason $source failures=${failures(refused)}")
        withClue("$reason ${refused.asString().take(EXCERPT)}") {
            refused.statusCode shouldBe BAD_REQUEST
            // A multi-valued declaration also meets the existing `cardinality_unsupported` rule; the end user's
            // refusal is there beside it, and nothing else is.
            failures(refused).filterNot { it.startsWith(CARDINALITY_UNSUPPORTED) } shouldBe listOf("$SHAPE_CODE $reason path=$FIELD")
        }
        lifecycle("pipeline_versions", "pipelines", "pipeline_id", id) shouldBe before
    }

    // ------------------------------------------------------------------------- reading the answers

    /** Each failure as `code reason [pipeline=…|dashboard=…] [version=…] path=…`: the field's path for every failure. */
    private fun failures(response: Response): List<String> =
        mapper.readTree(response.asString()).path("error").path("details").path("failures").map { failure ->
            val details = failure.path("details")
            val named =
                listOf("pipeline", "dashboard", "version")
                    .filter { details.has(it) }
                    .joinToString(" ") { "$it=${details.path(it).asText()}" }
            val path = " path=${failure.path("path").asText()}"
            "${failure.path("code").asText()} ${details.path("reason").asText()}${if (named.isEmpty()) "" else " $named"}$path"
        }

    /** Every version's status and the current pointer of one object, and the four version tables' row counts. */
    private fun lifecycle(
        table: String,
        parent: String,
        key: String,
        id: String,
    ): String =
        rows(
            "SELECT v.version, v.status, o.current_version FROM $table v JOIN $parent o ON o.id = v.$key " +
                "WHERE o.id = '$id' ORDER BY v.version",
        ).joinToString { "v${it["version"]} ${it["status"]} current=${it["current_version"]}" } + " | " + counts()

    private fun counts(): Map<String, Int> =
        VERSION_TABLES.associateWith { rows("SELECT COUNT(*) AS n FROM $it").single().getValue("n").toInt() } +
            mapOf(
                "pipelines" to rows("SELECT COUNT(*) AS n FROM pipelines").single().getValue("n").toInt(),
                "dashboards" to rows("SELECT COUNT(*) AS n FROM dashboards").single().getValue("n").toInt(),
            )

    private fun currentVersion(
        table: String,
        name: String,
    ): String =
        rows("SELECT current_version FROM $table WHERE name = '$name' AND workspace_id = '$WORKSPACE_ID'")
            .single()
            .getValue("current_version")

    private fun status(
        table: String,
        key: String,
        id: String,
        version: Int,
    ): String = rows("SELECT status FROM $table WHERE $key = '$id' AND version = $version").single().getValue("status")

    private fun exportedPipeline(name: String): ObjectNode {
        val exported = admin().get("/api/v1/pipelines/${idOf("pipelines", name)}/export")
        withClue(exported.asString().take(EXCERPT)) { exported.statusCode shouldBe OK }
        return mapper.readTree(exported.asString()).path("data").path("pipeline") as ObjectNode
    }

    private fun exportedDashboard(id: String): ObjectNode {
        val exported = admin().get("/api/v1/dashboards/$id/export")
        withClue(exported.asString().take(EXCERPT)) { exported.statusCode shouldBe OK }
        return mapper.readTree(exported.asString()).path("data") as ObjectNode
    }

    private fun idOf(
        table: String,
        name: String,
    ): String = rows("SELECT id::text AS i FROM $table WHERE name = '$name' AND workspace_id = '$WORKSPACE_ID'").single().getValue("i")

    // ------------------------------------------------------------------------- saving through REST

    private fun request(): RequestSpecification = RestAssured.given().port(port)

    private fun admin(): RequestSpecification = request().asSession(E2eSession.jwt(E2E_SECRET, SETUP_ID, "setup@dphist.test", WORKSPACE))

    private fun seedPeople() {
        sql("INSERT INTO workspaces (id, name, display_name) VALUES ('$WORKSPACE_ID', '$WORKSPACE', 'End user history')")
        sql(
            SharedE2e.withHumanDirectory(
                "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) VALUES " +
                    "('$SETUP_ID', 'setup@dphist.test', 'setup', 'test', 'dphist-setup', TRUE, TRUE)",
            ),
        )
        sql("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES ('$WORKSPACE_ID', '$SETUP_ID', 'workspace_admin')")
    }

    private fun registerDatasource(name: String = DATASOURCE) {
        val created =
            admin()
                .contentType(ContentType.JSON)
                .body(
                    """{"name":"$name","display_name":"History source","dialect":"POSTGRES",""" +
                        """"jdbc_url":"${source.jdbcUrl}","username":"${source.username}","password":"${source.password}"}""",
                ).post("/api/v1/datasources")
        withClue(created.asString().take(EXCERPT)) { created.statusCode shouldBe CREATED }
    }

    private fun createTemplate(
        name: String,
        body: String,
    ) {
        val response = admin().contentType(ContentType.JSON).body(templateDocument(name, body)).post("/api/v1/templates")
        withClue(response.asString().take(EXCERPT)) { response.statusCode shouldBe CREATED }
    }

    private fun templateDocument(
        name: String,
        body: String,
    ): String =
        mapper.writeValueAsString(
            mapOf(
                "id" to name,
                "dialect" to "POSTGRES",
                "display_name" to name.substringAfterLast('/'),
                "description" to "",
                "imports" to emptyList<String>(),
                "body" to body,
            ),
        )

    private fun createPipeline(
        name: String,
        pipeline: Saved,
    ) {
        val node =
            mapOf(
                "id" to "read",
                "description" to "one row",
                "type" to "DQL",
                "source" to DATASOURCE,
                "template" to mapOf("id" to pipeline.template, "version" to 1),
                "output" to mapOf("target" to "caller"),
                "depends_on" to emptyList<String>(),
            )
        val body =
            mapOf(
                "schema_version" to 1,
                "name" to name,
                "display_name" to name.substringAfterLast('/'),
                "description" to pipeline.description,
                "parameters" to pipeline.declared,
                "nodes" to listOf(node),
            )
        val response = admin().contentType(ContentType.JSON).body(mapper.writeValueAsString(body)).post("/api/v1/pipelines")
        withClue(response.asString().take(EXCERPT)) { response.statusCode shouldBe CREATED }
    }

    private fun createSet(name: String) {
        val control =
            mapOf(
                "name" to "region",
                "label" to "Region",
                "type" to "STRING",
                "kind" to "SELECT",
                "cardinality" to "SINGLE",
                "required" to true,
                "source" to mapOf("constants" to listOf(mapOf("value" to "north", "display_value" to "North", "is_default" to true))),
                "presentation" to mapOf("control" to "dropdown"),
            )
        val body =
            mapOf("name" to name, "display_name" to name.substringAfterLast('/'), "description" to "", "parameters" to listOf(control))
        val response = admin().contentType(ContentType.JSON).body(mapper.writeValueAsString(body)).post("/api/v1/parameter-sets")
        withClue(response.asString().take(EXCERPT)) { response.statusCode shouldBe CREATED }
    }

    // ------------------------------------------------------------------------- history, past the validators

    private fun releaseTemplateBySql(name: String) {
        sql("UPDATE template_versions SET status = 'RELEASED' WHERE version = 1 AND template_id = ${objectId("templates", name)}")
        sql("UPDATE templates SET current_version = 1 WHERE name = '$name' AND workspace_id = '$WORKSPACE_ID'")
    }

    private fun releasePipelineBySql(name: String) {
        sql(
            "UPDATE pipeline_versions SET status = 'RELEASED', released_at = NOW(), released_by = '$SETUP_ID' " +
                "WHERE version = 1 AND pipeline_id = ${objectId("pipelines", name)}",
        )
        sql("UPDATE pipelines SET current_version = 1 WHERE name = '$name' AND workspace_id = '$WORKSPACE_ID'")
    }

    /** `restore`: v1 compatible and current; v2–v4 discarded, one other shape each; v5 discarded and compatible (P7). */
    private fun plantPipelineHistory() {
        val restore = storedBody("pipeline_versions", "pipeline_id", objectId("pipelines", P_RESTORE), 1)
        plantVersion("pipeline_versions", "pipeline_id", objectId("pipelines", P_RESTORE), 2, bent(restore, INTEGER), DISCARDED)
        plantVersion("pipeline_versions", "pipeline_id", objectId("pipelines", P_RESTORE), 3, bent(restore, OPTIONAL), DISCARDED)
        plantVersion("pipeline_versions", "pipeline_id", objectId("pipelines", P_RESTORE), 4, bent(restore, MULTI), DISCARDED)
        plantVersion("pipeline_versions", "pipeline_id", objectId("pipelines", P_RESTORE), 5, restore.toString(), DISCARDED)
        // `history`: v1 an older release of another type, v2 the current release, optional; v3 a multi-valued draft.
        val history = storedBody("pipeline_versions", "pipeline_id", objectId("pipelines", P_HISTORY), 1)
        sql(
            "UPDATE pipeline_versions SET body_json = '${bent(history, INTEGER)}'::jsonb " +
                "WHERE version = 1 AND pipeline_id = ${objectId("pipelines", P_HISTORY)}",
        )
        plantVersion("pipeline_versions", "pipeline_id", objectId("pipelines", P_HISTORY), 2, bent(history, OPTIONAL), RELEASED)
        plantVersion("pipeline_versions", "pipeline_id", objectId("pipelines", P_HISTORY), 3, bent(history, MULTI), DRAFT)
        sql("UPDATE pipelines SET current_version = 2 WHERE name = '$P_HISTORY' AND workspace_id = '$WORKSPACE_ID'")
    }

    /** `people`: a control of the name, older and current; `options`: its control only pins a binding template. */
    private fun plantSetHistory() {
        val people = objectId("parameter_sets", SET_PEOPLE)
        val named = renamedControl(storedBody("parameter_set_versions", "parameter_set_id", people, 1))
        sql("UPDATE parameter_set_versions SET body_json = '$named'::jsonb WHERE version = 1 AND parameter_set_id = $people")
        SET_RELEASE.forEach { sql("UPDATE parameter_set_versions SET $it WHERE version = 1 AND parameter_set_id = $people") }
        plantVersion("parameter_set_versions", "parameter_set_id", people, 2, named, RELEASED)
        sql("UPDATE parameter_sets SET current_version = 2 WHERE name = '$SET_PEOPLE' AND workspace_id = '$WORKSPACE_ID'")

        val options = objectId("parameter_sets", SET_OPTIONS)
        val pinned = templateControl(storedBody("parameter_set_versions", "parameter_set_id", options, 1))
        sql("UPDATE parameter_set_versions SET body_json = '$pinned'::jsonb WHERE version = 1 AND parameter_set_id = $options")
        listOf(SET_OPTIONS, SET_PLAIN).forEach { name ->
            val set = objectId("parameter_sets", name)
            SET_RELEASE.forEach { sql("UPDATE parameter_set_versions SET $it WHERE version = 1 AND parameter_set_id = $set") }
            sql("UPDATE parameter_sets SET current_version = 1 WHERE name = '$name' AND workspace_id = '$WORKSPACE_ID'")
        }
    }

    private fun plantTemplateVersion(
        name: String,
        version: Int,
        body: String,
    ) {
        val id = objectId("templates", name)
        sql(
            "CREATE TEMP TABLE planted AS SELECT * FROM template_versions WHERE template_id = $id AND version = 1; " +
                "UPDATE planted SET version = $version, body = '$body', status = 'DRAFT'; " +
                "INSERT INTO template_versions SELECT * FROM planted; DROP TABLE planted",
        )
    }

    /** A copy of version 1's row with [body] and [status]'s stamps, written as an older save could have stored it. */
    private fun plantVersion(
        table: String,
        key: String,
        objectId: String,
        version: Int,
        body: String,
        status: String,
    ) {
        val stamps =
            when (status) {
                DRAFT -> "released_at = NULL, released_by = NULL, discarded_at = NULL, discarded_by = NULL"
                RELEASED -> "released_at = NOW(), released_by = '$SETUP_ID', discarded_at = NULL, discarded_by = NULL"
                else -> "released_at = NOW(), released_by = '$SETUP_ID', discarded_at = NOW(), discarded_by = '$SETUP_ID'"
            }
        sql(
            "CREATE TEMP TABLE planted AS SELECT * FROM $table WHERE $key = $objectId AND version = 1; " +
                "UPDATE planted SET version = $version, body_json = '$body'::jsonb, status = '$status', " +
                "body_hash = 'planted-$table-$version-' || $key::text, $stamps; " +
                "INSERT INTO $table SELECT * FROM planted; DROP TABLE planted",
        )
    }

    private fun storedBody(
        table: String,
        key: String,
        objectId: String,
        version: Int,
    ): ObjectNode =
        mapper.readTree(
            rows("SELECT body_json::text AS b FROM $table WHERE $key = $objectId AND version = $version").single().getValue("b"),
        ) as ObjectNode

    private fun bent(
        body: ObjectNode,
        shape: (ObjectNode) -> Unit,
    ): String =
        body
            .deepCopy()
            .also { shape(it.path("parameters").path(NAME) as ObjectNode) }
            .toString()
            .replace("'", "''")

    private fun renamedControl(body: ObjectNode): String =
        body.deepCopy().also { (it.path("parameters").path(0) as ObjectNode).put("name", NAME).put("label", "Person") }.toString()

    private fun templateControl(body: ObjectNode): String =
        body
            .deepCopy()
            .also {
                val source = mapper.createObjectNode()
                source.set<JsonNode>("template", mapper.createObjectNode().put("id", T_OPTIONS).put("version", 1))
                source.put("datasource", DATASOURCE)
                (it.path("parameters").path(0) as ObjectNode).set<JsonNode>("source", source)
            }.toString()

    /** Saved through REST (the import checks a bundled visualization's stored hash), released by SQL. */
    private fun seedVisualization() {
        val body =
            """{"name":"$VIZ","display_name":"Who","renderer":{"kind":"table","version":"1"},"inputs":{"main":{"columns":[""" +
                """{"name":"who","type":"STRING","nullable":true},{"name":"region","type":"STRING","nullable":false}]}},""" +
                """"config":{"columns":[{"label":"Who","values":null},{"label":"Region","values":null}]},""" +
                """"bindings":{"columns[0].values":"who","columns[1].values":"region"}}"""
        val created = admin().contentType(ContentType.JSON).body(body).post("/api/v1/visualizations")
        withClue(created.asString().take(EXCERPT)) { created.statusCode shouldBe CREATED }
        val id = objectId("visualizations", VIZ)
        sql(
            "UPDATE visualization_versions SET status = 'RELEASED', released_at = NOW(), released_by = '$SETUP_ID' " +
                "WHERE version = 1 AND visualization_id = $id",
        )
        sql("UPDATE visualizations SET current_version = 1 WHERE id = $id")
    }

    /**
     * `reads`: v1 saved through REST, clean and current; v2 discarded with a binding and an override, v3 discarded and
     * clean (both planted). `older`: an older release with a binding, the current one with an override (planted).
     */
    private fun seedBoards() {
        listOf(BOARD_READS_NAME, BOARD_IMPORT_NAME, BOARD_CLEAN_NAME).forEach(::saveBoardReleased)
        val reads = objectId("dashboards", BOARD_READS_NAME)
        plantVersion("dashboard_versions", "dashboard_id", reads, 2, board(BOUND, OVERRIDDEN), DISCARDED)
        plantVersion("dashboard_versions", "dashboard_id", reads, 3, board(), DISCARDED)
        seedBoard(BOARD_OLDER, BOARD_OLDER_NAME, listOf(board(BOUND, null), board(null, OVERRIDDEN)), listOf(RELEASED, RELEASED))
        sql("UPDATE dashboards SET current_version = 2 WHERE id = '$BOARD_OLDER'")
    }

    /** A clean board saved through REST (so its stored hash is the product's own), its version 1 released by SQL. */
    private fun saveBoardReleased(name: String) {
        val document = mapper.readTree(board()) as ObjectNode
        document.put("name", name)
        val created = admin().contentType(ContentType.JSON).body(document.toString()).post("/api/v1/dashboards")
        withClue(created.asString().take(EXCERPT)) { created.statusCode shouldBe CREATED }
        val id = objectId("dashboards", name)
        sql(
            "UPDATE dashboard_versions SET status = 'RELEASED', released_at = NOW(), released_by = '$SETUP_ID' " +
                "WHERE version = 1 AND dashboard_id = $id",
        )
        sql("UPDATE dashboards SET current_version = 1 WHERE id = $id")
    }

    private fun board(
        binding: String? = null,
        override: String? = null,
    ): String =
        """{"display_name":"board","sources":[{"name":"s1","pipeline":{"name":"$P_READS","version":1},""" +
            """"parameters":{${binding ?: ""}}}],""" +
            """"visualizations":[{"name":"v1","type":"visualization","visualization":{"name":"$VIZ","version":1},""" +
            """"inputs":{"main":{"source":"s1"}}}],""" +
            (override?.let { """"outgoing_overrides":{"s1":{$it}},""" } ?: "") +
            """"end_user_lookup":{"template":{"id":"$T_LOOKUP","version":1},"datasource":"$DATASOURCE"},""" +
            """"layout":{"grid":[{"name":"v1","x":0,"y":0,"w":6,"h":4}],"columns":12}}"""

    private fun seedBoard(
        id: String,
        name: String,
        bodies: List<String>,
        statuses: List<String>,
    ) {
        sql(
            "INSERT INTO dashboards (id, workspace_id, name, display_name, description, current_version, created_by) " +
                "VALUES ('$id', '$WORKSPACE_ID', '$name', '$name', '', NULL, '$SETUP_ID')",
        )
        bodies.zip(statuses).forEachIndexed { index, (body, status) ->
            val discarded = if (status == DISCARDED) "NOW(), '$SETUP_ID'" else "NULL, NULL"
            sql(
                "INSERT INTO dashboard_versions (dashboard_id, version, body_json, status, body_hash, released_at, released_by, " +
                    "discarded_at, discarded_by, created_by) VALUES ('$id', ${index + 1}, '$body'::jsonb, '$status', " +
                    "'seeded-$id-${index + 1}', NOW(), '$SETUP_ID', $discarded, '$SETUP_ID')",
            )
        }
    }

    private fun objectId(
        table: String,
        name: String,
    ): String = "(SELECT id FROM $table WHERE name = '$name' AND workspace_id = '$WORKSPACE_ID')"

    private fun sql(statement: String) {
        DriverManager.getConnection(OWN.jdbcUrl, OWN.username, OWN.password).use { connection ->
            connection.createStatement().use { it.execute(statement) }
        }
    }

    private fun rows(query: String): List<Map<String, String>> =
        DriverManager.getConnection(OWN.jdbcUrl, OWN.username, OWN.password).use { connection ->
            connection.createStatement().executeQuery(query).use { rs ->
                val meta = rs.metaData
                val out = mutableListOf<Map<String, String>>()
                while (rs.next()) {
                    out.add((1..meta.columnCount).associate { meta.getColumnLabel(it) to (rs.getString(it) ?: "NULL") })
                }
                out
            }
        }

    private val source = SharedE2e.scratchDatabase("dphist_source")

    /** A pipeline saved through REST: one DQL node over [template], with [declared] parameters. */
    private data class Saved(
        val template: String,
        val declared: Map<String, Any>,
        val description: String = "end user history E2E",
    )

    companion object {
        private const val EXCERPT = 600
        private const val OK = 200
        private const val CREATED = 201
        private const val BAD_REQUEST = 400
        private const val TRIAL_WAIT_SECONDS = 12L
        private const val NAME = "end_user_id"
        private const val FIELD = "parameters.$NAME"
        private const val SHAPE_CODE = "pipeline.validation.end_user_parameter_shape"
        private const val BODY_INVALID = "dashboard.validation.body_invalid"
        private const val CARDINALITY_UNSUPPORTED = "pipeline.validation.cardinality_unsupported"
        private const val DRAFT = "DRAFT"
        private const val RELEASED = "RELEASED"
        private const val DISCARDED = "DISCARDED"

        private const val WORKSPACE = "dphist"
        private const val WORKSPACE_ID = "e0f00000-0000-0000-0000-000000000001"
        private const val SETUP_ID = "e0f10000-0000-0000-0000-000000000009"
        private const val DATASOURCE = "dphist-src"
        private const val VIZ = "dphist/charts/who"

        private const val T_PLAIN = "dphist/templates/plain.sql"
        private const val T_READS = "dphist/templates/reads.sql"
        private const val T_OPTIONS = "dphist/templates/options.sql"
        private const val T_ORPHAN = "dphist/templates/orphan.sql"
        private const val T_LOOKUP = "dphist/templates/lookup.sql"
        private const val BINDS_UNPINNED = "SELECT CAST(:end_user_id AS TEXT) AS who, ''later'' AS region"

        private const val P_READS = "dphist/pipelines/reads"
        private const val P_RESTORE = "dphist/pipelines/restore"
        private const val P_HISTORY = "dphist/pipelines/history"
        private const val P_QUIET = "dphist/pipelines/quiet"
        private const val P_IMPORT = "dphist/pipelines/import"
        private const val P_CLEAN = "dphist/pipelines/clean"

        private const val SET_PEOPLE = "dphist/parameters/people"
        private const val SET_OPTIONS = "dphist/parameters/options"
        private const val SET_PLAIN = "dphist/parameters/plain"

        private const val BOARD_OLDER = "e0f20000-0000-0000-0000-000000000002"
        private const val BOARD_READS_NAME = "dphist/boards/reads"
        private const val BOARD_OLDER_NAME = "dphist/boards/older"
        private const val BOARD_IMPORT_NAME = "dphist/boards/import"
        private const val BOARD_CLEAN_NAME = "dphist/boards/clean"
        private const val BOUND = """"end_user_id":{"value":"x"}"""
        private const val OVERRIDDEN = """"end_user_id":{"value":"y"}"""

        private val VERSION_TABLES = listOf("pipeline_versions", "parameter_set_versions", "dashboard_versions", "template_versions")

        private val SET_RELEASE = listOf("status = 'RELEASED', released_at = NOW(), released_by = '$SETUP_ID'")

        private val TEMPLATES =
            mapOf(
                T_PLAIN to "SELECT 'nobody' AS who, 'any' AS region",
                T_READS to "SELECT CAST(:end_user_id AS TEXT) AS who, 'any' AS region",
                T_OPTIONS to "SELECT 'north' AS value, 'North' AS display_value WHERE CAST(:end_user_id AS TEXT) IS NOT NULL",
                T_ORPHAN to "SELECT CAST(:end_user_id AS TEXT) AS who, 'any' AS region",
                T_LOOKUP to "SELECT CAST(account_id AS TEXT) AS value, CAST(display_name AS TEXT) AS display_value " +
                    "FROM accounts WHERE strpos(CAST(account_id AS TEXT), :search) > 0 " +
                    "OR strpos(lower(display_name), lower(:search)) > 0 ORDER BY display_name, account_id",
            )

        private val END_USER = mapOf(NAME to mapOf("type" to "STRING", "required" to true))

        private val PIPELINES =
            mapOf(
                P_READS to Saved(T_READS, END_USER),
                P_RESTORE to Saved(T_PLAIN, END_USER),
                P_HISTORY to Saved(T_PLAIN, END_USER),
                P_QUIET to Saved(T_PLAIN, emptyMap(), "One row for everybody; it never reads end_user_id."),
                P_IMPORT to Saved(T_PLAIN, END_USER),
                P_CLEAN to Saved(T_PLAIN, END_USER),
            )

        private val SETS = listOf(SET_PEOPLE, SET_OPTIONS, SET_PLAIN)

        private val INTEGER: (ObjectNode) -> Unit = { it.put("type", "INTEGER") }
        private val OPTIONAL: (ObjectNode) -> Unit = { it.put("required", false).put("default", "nobody") }
        private val MULTI: (ObjectNode) -> Unit = { it.put("cardinality", "MULTI") }

        /** The planted positions, `table object vN field kind`; nothing else may be reported. */
        private val EXPECTED_FINDINGS =
            listOf(
                "pipeline_versions $P_HISTORY v1 parameters.$NAME declaration_type",
                "pipeline_versions $P_HISTORY v2 parameters.$NAME declaration_not_required",
                "pipeline_versions $P_HISTORY v3 parameters.$NAME declaration_cardinality",
                "pipeline_versions $P_RESTORE v2 parameters.$NAME declaration_type",
                "pipeline_versions $P_RESTORE v3 parameters.$NAME declaration_not_required",
                "pipeline_versions $P_RESTORE v4 parameters.$NAME declaration_cardinality",
                "parameter_set_versions $SET_PEOPLE v1 parameters[0] set_control",
                "parameter_set_versions $SET_PEOPLE v2 parameters[0] set_control",
                "template_versions $T_READS v1 body query_binds",
                "template_versions $T_OPTIONS v1 body query_binds",
                "dashboard_versions $BOARD_READS_NAME v2 sources[0].parameters.$NAME dashboard_binding",
                "dashboard_versions $BOARD_READS_NAME v2 outgoing_overrides.s1.$NAME dashboard_override",
                "dashboard_versions $BOARD_OLDER_NAME v1 sources[0].parameters.$NAME dashboard_binding",
                "dashboard_versions $BOARD_OLDER_NAME v2 outgoing_overrides.s1.$NAME dashboard_override",
            )

        /** The same positions with their state: current or not, and the lifecycle status. */
        private val EXPECTED_STATES =
            EXPECTED_FINDINGS.map { key ->
                val state =
                    when {
                        "$P_HISTORY v1 " in key -> "false RELEASED"
                        "$P_HISTORY v2 " in key -> "true RELEASED"
                        "$P_HISTORY v3 " in key -> "false DRAFT"
                        "$P_RESTORE v" in key -> "false DISCARDED"
                        "$SET_PEOPLE v1 " in key -> "false RELEASED"
                        "$BOARD_READS_NAME v2 " in key -> "false DISCARDED"
                        "$BOARD_OLDER_NAME v1 " in key -> "false RELEASED"
                        else -> "true RELEASED"
                    }
                "$key $state"
            }

        private val E2E_SECRET = E2eSession.newSecret()

        /** The metadata database this class owns: empty until the application's own start migrates and seeds it. */
        private val OWN by lazy { SharedE2e.scratchDatabase("dphist_meta") }

        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) {
            registry.add("management.server.port") { "0" }
            registry.add("spring.datasource.url") { OWN.jdbcUrl }
            registry.add("spring.datasource.username") { OWN.username }
            registry.add("spring.datasource.password") { OWN.password }
            registry.add("datapipelines.redis.password") { "" }
            registry.add("datapipelines.redis.host") { SharedE2e.redis.host }
            registry.add("datapipelines.redis.port") { SharedE2e.redisPort }
            registry.add("datapipelines.jwt.secret") { E2E_SECRET }
            registry.add("datapipelines.db.encryption-key") { E2eSession.newSecret() }
            registry.add("datapipelines.auth.base-url") { "http://localhost:8080" }
            // Local accounts: the context refuses to start with no provider at all (auth.md §5A.2).
            registry.add("datapipelines.auth.local.enabled") { "true" }
        }
    }
}

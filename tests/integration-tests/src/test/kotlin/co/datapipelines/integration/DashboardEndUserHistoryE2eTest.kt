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
import io.restassured.RestAssured
import io.restassured.http.ContentType
import io.restassured.response.Response
import io.restassured.specification.RequestSpecification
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
import java.sql.DriverManager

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
            "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) VALUES " +
                "('$SETUP_ID', 'setup@dphist.test', 'setup', 'test', 'dphist-setup', TRUE, TRUE)",
        )
        sql("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES ('$WORKSPACE_ID', '$SETUP_ID', 'workspace_admin')")
    }

    private fun registerDatasource() {
        val created =
            admin()
                .contentType(ContentType.JSON)
                .body(
                    """{"name":"$DATASOURCE","display_name":"History source","dialect":"POSTGRES",""" +
                        """"jdbc_url":"${source.jdbcUrl}","username":"${source.username}","password":"${source.password}"}""",
                ).post("/api/v1/datasources")
        withClue(created.asString().take(EXCERPT)) { created.statusCode shouldBe CREATED }
    }

    private fun createTemplate(
        name: String,
        body: String,
    ) {
        val document =
            mapOf(
                "id" to name,
                "dialect" to "POSTGRES",
                "display_name" to name.substringAfterLast('/'),
                "description" to "",
                "imports" to emptyList<String>(),
                "body" to body,
            )
        val response = admin().contentType(ContentType.JSON).body(mapper.writeValueAsString(document)).post("/api/v1/templates")
        withClue(response.asString().take(EXCERPT)) { response.statusCode shouldBe CREATED }
    }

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

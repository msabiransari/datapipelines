package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.integration.E2eSession.asSession
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.restassured.RestAssured
import io.restassured.http.ContentType
import io.restassured.response.Response
import io.restassured.specification.RequestSpecification
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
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
 * #1234 — a dashboard's end-user lookup travels with it, over the real export and import routes.
 *
 * One source workspace holds three released dashboards: `board` (a lookup over a library diamond, two visualizations over one
 * script), `wide` (a lookup one library longer) and `plain` (no lookup). They are exported once and their rows removed, so the
 * unmodified export imports elsewhere on this server (an exported id is kept and is unique per server, C29). Each case imports
 * into a workspace of its own that holds the pipelines, the datasource's grant and nothing the lookup or the script needs.
 *
 * **Zero trials** is observed by holding the customer table the lookup reads and watching the customer's database for as
 * long as the import runs: a trial would be seen waiting. **Zero writes** is the whole transfer state, row for row, and the
 * import audits, before and after.
 */
@SpringBootTest(
    classes = [DatapipelinesApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
)
@DirtiesContext
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Suppress("LargeClass") // one walk over one fixture, as the sibling E2Es are
class DashboardLookupTransferE2eTest {
    @LocalServerPort
    private var port: Int = 0

    private val mapper = ObjectMapper()
    private val customers = SharedE2e.scratchDatabase("dltx_customers")
    private lateinit var board: ObjectNode
    private lateinit var wide: ObjectNode
    private lateinit var plain: ObjectNode

    /** The workspace the current case imports into. */
    private var target = Workspace("none", SOURCE_ID)
    private var targets = 0

    private data class Workspace(
        val name: String,
        val id: String,
    )

    @BeforeAll
    fun seed() {
        sql(
            SharedE2e.withHumanDirectory(
                "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) VALUES " +
                    "('$ADMIN_ID', 'admin@dltx.test', 'admin', 'test', 'dltx-admin', TRUE, TRUE)," +
                    "('$VIEWER_ID', 'viewer@dltx.test', 'viewer', 'test', 'dltx-viewer', TRUE, FALSE)",
            ),
        )
        customer(
            "CREATE TABLE accounts (account_id INTEGER NOT NULL, display_name TEXT NOT NULL)",
            "INSERT INTO accounts VALUES (42, 'Anna')",
        )
        // Every insert of the transfer's version tables, counted where a rollback cannot take the count back.
        sql("CREATE SEQUENCE landed_versions; GRANT USAGE ON SEQUENCE landed_versions TO PUBLIC")
        sql(
            "CREATE FUNCTION count_landed() RETURNS trigger LANGUAGE plpgsql AS " +
                "'BEGIN PERFORM nextval(''landed_versions''); RETURN NEW; END'",
        )
        sql("CREATE TABLE landing_order (seq BIGSERIAL, template_id UUID, version INTEGER)")
        sql("GRANT INSERT ON landing_order TO PUBLIC; GRANT USAGE ON SEQUENCE landing_order_seq_seq TO PUBLIC")
        sql(
            "CREATE FUNCTION log_landed() RETURNS trigger LANGUAGE plpgsql AS " +
                "'BEGIN INSERT INTO landing_order (template_id, version) VALUES (NEW.template_id, NEW.version); RETURN NEW; END'",
        )
        sql("CREATE TRIGGER landed_template AFTER INSERT ON template_versions FOR EACH ROW EXECUTE FUNCTION log_landed()")
        listOf("template_versions", "visualization_versions").forEach {
            sql("CREATE TRIGGER counted_landing AFTER INSERT ON $it FOR EACH ROW EXECUTE FUNCTION count_landed()")
        }
        val source = workspace(Workspace("dltx-source", SOURCE_ID))
        registerDatasource(source)
        pipelines(source)
        lookupTemplates(source)
        VISUALIZATIONS.forEach { visualization(source, it) }
        board = exported(source, dashboard(source, "dltx/boards/people", READS, ROOT))
        wide = exported(source, dashboard(source, "dltx/boards/wide", READS, WIDE))
        plain = exported(source, dashboard(source, "dltx/boards/plain", PLAIN, null))
    }

    // ------------------------------------------------------------------ A: the export

    @Test
    fun `A - an export carries the lookup's exact closure, its pins and the datasource name, and nothing else of the datasource`() {
        val templates = board.path("templates")
        templates.map { it.path("id").asText() to it.path("version").asInt() } shouldBe
            listOf(ROOT to 1, BY_NAME to 1, BY_ID to 1, SEARCH to 1)
        val manifest = board.path("manifest")
        manifest.path("template_pins") shouldBe
            mapper.readTree(templates.joinToString(",", "[", "]") { """{"id":${it.path("id")},"version":${it.path("version")}}""" })
        manifest.path("datasource") shouldBe mapper.readTree("\"$DATASOURCE\"")
        manifest.path("visualization_pins").size() shouldBe 2
        manifest.path("pipeline_pins").map { it.path("name").asText() } shouldBe listOf(P_READS)
        manifest.has("parameter_set_pin") shouldBe true
        manifest.path("evidence").isNull shouldBe true
        withClue("each payload is the release its hash names, with its imports") {
            val root = templates.first()
            root.path("body").asText() shouldBe LOOKUP_TEMPLATES.getValue(ROOT).body
            root.path("imports").map { it.path("id").asText() to it.path("alias").asText() } shouldBe
                listOf(BY_NAME to "by_name", BY_ID to "by_id")
            templates.forEach { (it.path("body_hash").asText().length == HASH_CHARS) shouldBe true }
        }
        withClue("a datasource travels by name alone") {
            val text = board.toString()
            listOf(customers.jdbcUrl, customers.username, "jdbc:", "Anna").forEach { (it in text) shouldBe false }
        }
        withClue("the visualization envelopes are the ones their own export gives, the shared script in each") {
            board.path("visualizations").map { it.path("templates").map { t -> t.path("id").asText() } } shouldBe
                listOf(listOf(SCRIPT), listOf(SCRIPT))
        }
    }

    @Test
    fun `A - a lookup-free export carries none of the three members, and a closure over the target's bound is whole`() {
        plain.fieldNames().asSequence().toList() shouldBe listOf("dashboard", "visualizations", "manifest")
        plain
            .path("manifest")
            .fieldNames()
            .asSequence()
            .toList() shouldBe
            listOf(
                "dashboard_id",
                "dashboard_version",
                "dashboard_body_hash",
                "exported_at",
                "evidence",
                "visualization_pins",
                "pipeline_pins",
                "parameter_set_pin",
            )
        wide.path("templates").size() shouldBe BOUND + 1
    }

    @Test
    fun `A - a source that lost part of the closure refuses the export and audits none`() {
        val source = Workspace("dltx-source", SOURCE_ID)
        val id = dashboard(source, "dltx/boards/broken", READS, ROOT)
        val before = audits("dashboard.exported")
        val released = "template_id = ${objectId(source, "templates", SEARCH)} AND version = 1"
        sql("UPDATE template_versions SET status = 'DISCARDED', discarded_at = NOW(), discarded_by = '$ADMIN_ID' WHERE $released")
        try {
            val refused = admin(source).get("/api/v1/dashboards/$id/export")

            withClue(refused.asString()) {
                refused.statusCode shouldBe BAD_REQUEST
                codeOf(refused) shouldBe "dashboard.validation.dependency_not_found"
                pathOf(refused) shouldBe "end_user_lookup.template"
            }
            audits("dashboard.exported") shouldBe before
        } finally {
            sql("UPDATE template_versions SET status = 'RELEASED', discarded_at = NULL, discarded_by = NULL WHERE $released")
        }
    }

    // ------------------------------------------------------------------ C: round trip and cross-location

    @Test
    fun `C1 - the unmodified export lands on a clean target and its lookup answers there`() {
        freshTarget()
        val before = audits("dashboard.imported")

        val (imported, tried) = importWatched(board)

        withClue("the control of every refusal's zero trials: this import's trial is seen") { tried shouldBe true }
        withClue(imported.asString().take(EXCERPT)) { imported.statusCode shouldBe OK }
        imported.jsonPath().getBoolean("data.dashboard.import_created") shouldBe true
        assertBoardLanded()
        audits("dashboard.imported") shouldBe before + 1
        val replay = landed(board)
        withClue("a replay is validated again and changes nothing") {
            replay.jsonPath().getBoolean("data.dashboard.import_unchanged") shouldBe true
            replay.jsonPath().getList<Boolean>("data.visualizations.import_unchanged") shouldBe listOf(true, true)
            assertBoardLanded()
        }
    }

    @Test
    fun `C2 - a library nested in a visualization's envelope and a script at the top level serve the same import`() {
        freshTarget()

        landed(crossed())

        assertBoardLanded()
    }

    @Test
    fun `C3 - without its only payload the library or the script is missing, whatever the inventory says`() {
        freshTarget()
        val noLibrary = crossed().also { nested(it, 0).removeAll { t -> t.path("id").asText() == SEARCH } }
        val noScript = crossed().also { top(it).removeAll { t -> t.path("id").asText() == SCRIPT } }
        for (inventory in listOf<(ObjectNode) -> Unit>({}, ::advertiseEverything)) {
            refused(noLibrary.also(inventory), BAD_REQUEST, "dashboard.import.missing_dependency", "end_user_lookup.template")
            val script = refused(noScript.also(inventory), BAD_REQUEST, "visualization.import.missing_template", "transform.template")
            withClue(script.asString()) { script.asString().contains(SCRIPT) shouldBe true }
        }
    }

    @Test
    fun `C4 - one leaf of a diamond and one script of two visualizations land once each`() {
        freshTarget()
        val once = board.deepCopy()
        nested(once, 1).removeAll()
        val duplicated = board.deepCopy()
        nested(duplicated, 0).add(payload(board, SEARCH))

        landed(once)
        assertBoardLanded()
        freshTarget()
        landed(duplicated)
        assertBoardLanded()
    }

    // ------------------------------------------------------------------ C: refusals before any write

    @Test
    fun `R1 - the first unrelated top-level template is refused by its index, whatever its content`() {
        freshTarget()
        val last = BOUND - 1
        val extra = payload(wide, WIDE)
        refused(short().also { top(it).add(extra) }, "templates[$last]")
        refused(
            short().also {
                top(it).removeAll { t -> t.path("id").asText() == BY_ID }
                nested(it, 0).add(payload(board, BY_ID))
                top(it).insert(0, extra)
                top(it).add(payload(wide, NARROW))
            },
            "templates[0]",
        )
        withClue("its own hash is bad") { refused(short().also { top(it).add(damaged(extra)) }, "templates[$last]") }
        val badBody = extra.deepCopy().put("body", "SELECT \${")
        withClue("its body is bad") { refused(short().also { top(it).add(badBody) }, "templates[$last]") }
        withClue("the target already holds it") {
            createTemplate(target, WIDE, LOOKUP_TEMPLATES.getValue(ROOT).copy(imports = emptyList(), body = "SELECT 1 AS n"))
            releaseTemplate(target, WIDE)
            refused(short().also { top(it).add(extra) }, "templates[$last]")
        }
        withClue("damaged required content is refused before it") {
            val both =
                short().also {
                    top(it).insert(0, extra)
                    damage(top(it), BY_ID)
                }
            refused(both, CONFLICT, "template.version.conflict", "hash_mismatch")
        }
    }

    @Test
    fun `R2 - the native outer errors, then a top-level shape defect, then everything else`() {
        freshTarget()
        val extra = payload(wide, WIDE)
        val shapeless =
            board.deepCopy().also {
                top(it).removeAll()
                top(it).add(extra)
                top(it).addObject().put("id", SEARCH)
            }
        refused(shapeless, "templates[1]")
        refused(shapeless.deepCopy().also { it.put("visualizations", "none") }, "visualizations")
        refused(shapeless.deepCopy().also { it.put("dashboard", "none") }, "dashboard")
        refused(board.deepCopy().also { it.put("templates", "none") }, "templates")
        withClue("a nested envelope's own shape is native and first") {
            val nestedShape = shapeless.deepCopy().also { (it.path("visualizations").path(0) as ObjectNode).remove("visualization") }
            refused(nestedShape, BAD_REQUEST, "visualization.validation.body_invalid", "visualization")
        }
    }

    @Test
    fun `R3 - an absent, a null and an over-limit templates array`() {
        freshTarget()
        refused(board.deepCopy().also { it.remove("templates") }, BAD_REQUEST, MISSING, "end_user_lookup.template")
        refused(board.deepCopy().also { it.putNull("templates") }, BAD_REQUEST, MISSING, "end_user_lookup.template")
        val over = refused(wide, BAD_REQUEST, BODY_INVALID, "templates")
        over.jsonPath().getString("error.details.reason") shouldBe "too_many"
        withClue("a lookup-free body never reads its own") {
            landed(plain.deepCopy().also { it.put("templates", "not even an array") })
            count(
                "template_versions v JOIN templates t ON t.id = v.template_id",
                "t.workspace_id = '${target.id}' AND t.name = '$ROOT'",
            ) shouldBe 0
        }
    }

    @Test
    fun `R4 - what the target holds at a required version - a draft, a discarded one, other content`() {
        freshTarget()
        createTemplate(target, SEARCH, LOOKUP_TEMPLATES.getValue(SEARCH))
        val version = "template_id = ${objectId(target, "templates", SEARCH)} AND version = 1"
        refused(board, CONFLICT, NOT_RELEASED, "end_user_lookup.template")
        sql("UPDATE template_versions SET status = 'DISCARDED', discarded_at = NOW(), discarded_by = '$ADMIN_ID' WHERE $version")
        refused(board, CONFLICT, NOT_RELEASED, "end_user_lookup.template")

        freshTarget()
        createTemplate(target, SEARCH, LOOKUP_TEMPLATES.getValue(SEARCH).copy(body = "<#macro text>upper(:search)</#macro>"))
        releaseTemplate(target, SEARCH)
        refused(board, CONFLICT, "template.version.conflict", null)
        withClue("two copies of one required version with different content") {
            val other = admin(target).get("/api/v1/templates?name=$SEARCH").jsonPath()
            val copy =
                payload(board, SEARCH).put("body", other.getString("data.body")).put("body_hash", other.getString("data.body_hash"))
            freshTarget()
            refused(board.deepCopy().also { nested(it, 1).add(copy) }, CONFLICT, "template.version.conflict", null)
        }
    }

    @Test
    fun `R5 - the target's own datasource, grant and pipeline, and templates another workspace holds`() {
        freshTarget()
        withClue("the source workspace holds every template; this one holds none") {
            refused(board.deepCopy().also { top(it).removeAll() }, BAD_REQUEST, MISSING, "end_user_lookup.template")
        }
        val grant = "datasource_name = '$DATASOURCE' AND workspace_id = '${target.id}'"
        sql("DELETE FROM datasource_workspaces WHERE $grant")
        withClue("the grant is the lookup's own last static check") {
            refused(board, BAD_REQUEST, MISSING, "end_user_lookup.datasource")
        }
        freshTarget()
        sql("UPDATE pipelines SET name = 'dltx/pipelines/away' WHERE name = '$P_READS' AND workspace_id = '${target.id}'")
        refused(board, BAD_REQUEST, MISSING, "sources[0].pipeline")
    }

    @Test
    fun `R6 - a nested extra, a versionless entry and a malformed version, with and without a lookup`() {
        for (envelope in listOf(board, plain)) {
            freshTarget()
            val extra = payload(wide, NARROW)
            val versionless = payload(wide, NARROW).put("id", "dltx/lookup/more.sql")
            listOf("version", "body_hash").forEach(versionless::remove)
            landed(envelope.deepCopy().also { nested(it, 0).add(payload(board, SEARCH)).add(extra).add(versionless) })
            versions(SEARCH) shouldBe listOf(1)
            versions(NARROW) shouldBe listOf(1)
            versions("dltx/lookup/more.sql") shouldBe listOf(1)
            freshTarget()
            listOf(mapper.readTree("0"), mapper.readTree("\"1\""), mapper.nullNode()).forEach { version ->
                val malformed = envelope.deepCopy()
                nested(malformed, 0).add(payload(board, SEARCH).also { it.set<JsonNode>("version", version) })
                refused(malformed, BAD_REQUEST, "pipeline.execution.invalid_parameter_type", null)
            }
        }
        withClue("a versionless entry cannot stand for the lookup's exact library") {
            freshTarget()
            val promised = board.deepCopy()
            val library = payload(board, SEARCH).also { listOf("version", "body_hash").forEach(it::remove) }
            top(promised).removeAll { it.path("id").asText() == SEARCH }
            nested(promised, 0).add(library)
            refused(promised, BAD_REQUEST, MISSING, "end_user_lookup.template")
        }
    }

    @Test
    fun `R7 - the manifest authorizes nothing and forbids nothing`() {
        val edits =
            listOf<(ObjectNode) -> Unit>(
                { it.remove("manifest") },
                { (it.path("manifest") as ObjectNode).remove("template_pins") },
                {
                    val pins = (it.path("manifest") as ObjectNode).putArray("template_pins")
                    pins.addObject().put("id", "dltx/lookup/none.sql").put("version", 9)
                },
                { (it.path("manifest") as ObjectNode).put("datasource", "dltx-elsewhere") },
                { it.set<JsonNode>("manifest", reversed(it.path("manifest") as ObjectNode)) },
                {
                    (it.path("manifest") as ObjectNode).putArray("template_pins").also { pins ->
                        repeat(2) { pins.addObject().put("id", ROOT) }
                    }
                },
            )
        edits.forEach { edit ->
            freshTarget()
            refused(
                board.deepCopy().also { top(it).removeAll { t -> t.path("id").asText() == SEARCH } }.also(edit),
                BAD_REQUEST,
                MISSING,
                "end_user_lookup.template",
            )
            refused(
                short()
                    .also { top(it).add(payload(wide, WIDE)) }
                    .also(edit),
                "templates[${BOUND - 1}]",
            )
            landed(board.deepCopy().also(edit))
            assertBoardLanded()
        }
    }

    @Test
    fun `R8 - the bundle's other content is refused before the trial too`() {
        freshTarget()
        val badScript = board.deepCopy().also { nested(it, 0).insert(0, payload(wide, NARROW).put("body", "SELECT \${")) }
        refused(badScript, BAD_REQUEST, "template.validation.syntax_error", null)
        val badHash = board.deepCopy().also { (it.path("dashboard") as ObjectNode).put("body_hash", "0".repeat(HASH_CHARS)) }
        refused(badHash, CONFLICT, "dashboard.version.conflict", "hash_mismatch")
        val unmapped = board.deepCopy()
        (
            unmapped
                .path("dashboard")
                .path("visualizations")
                .path(0)
                .path("inputs") as ObjectNode
        ).remove("main")
        refused(unmapped, BAD_REQUEST, "dashboard.validation.input_unbound", "visualizations[0].inputs")
        withClue("a lookup whose query cannot run is the trial's refusal, with nothing written") {
            val state = state()
            customer("ALTER TABLE accounts RENAME TO accounts_away")
            try {
                val refused = import(board)
                withClue(refused.asString()) {
                    refused.statusCode shouldBe BAD_REQUEST
                    pathOf(refused) shouldBe "end_user_lookup.template"
                    refused.jsonPath().getString("error.details.failures[0].details.reason") shouldBe "end_user_lookup_query"
                }
            } finally {
                customer("ALTER TABLE accounts_away RENAME TO accounts")
            }
            state() shouldBe state
        }
    }

    // ------------------------------------------------------------------ C: the tie order

    @Test
    fun `T1 - the earlier supplied of two ready versions serves on a fresh target, and an existing pointer stays`() {
        val second = templateVersion(2)
        freshTarget()
        val tie = board.deepCopy().also { nested(it, 0).add(second) }
        val order = landingMark()

        landed(tie)

        versions(SEARCH) shouldBe listOf(1, 2)
        current(SEARCH) shouldBe "1"
        withClue("the library the top-level importers wait for lands first; the later nested entries follow every top-level one") {
            landingOrder(order) shouldBe
                listOf(SEARCH to 1, BY_NAME to 1, BY_ID to 1, ROOT to 1, SCRIPT to 1, SEARCH to 2)
        }
        withClue("in the other list first, the other version serves") {
            freshTarget()
            val reversed = crossed().also { nested(it, 0).insert(0, second) }
            landed(reversed)
            current(SEARCH) shouldBe "2"
        }
        withClue("a template that serves a version keeps serving it") {
            freshTarget()
            createTemplate(target, SEARCH, LOOKUP_TEMPLATES.getValue(SEARCH).copy(body = second.path("body").asText()))
            sql("UPDATE template_versions SET version = 3 WHERE template_id = ${objectId(target, "templates", SEARCH)}")
            sql("UPDATE template_versions SET status = 'RELEASED' WHERE template_id = ${objectId(target, "templates", SEARCH)}")
            sql("UPDATE templates SET current_version = 3 WHERE id = ${objectId(target, "templates", SEARCH)}")
            landed(tie)
            versions(SEARCH) shouldBe listOf(1, 2, 3)
            current(SEARCH) shouldBe "3"
        }
    }

    @Test
    fun `T2 - the first stored copy's metadata stays, and a replay keeps it`() {
        freshTarget()
        val copies =
            board.deepCopy().also {
                payload(it, SEARCH, live = true).put("released_at", "2026-01-01T00:00:00Z")
                nested(it, 0).add(payload(board, SEARCH).put("released_at", "2026-02-02T00:00:00Z"))
            }
        landed(copies)
        releasedAt(SEARCH) shouldBe "2026-01-01"
        landed(copies.also { payload(it, SEARCH, live = true).put("released_at", "2026-03-03T00:00:00Z") })
        releasedAt(SEARCH) shouldBe "2026-01-01"
        withClue("the facts a script cites, its two copies in two visualizations") {
            freshTarget()
            val facts = listOf(fact(), fact(), fact())
            val scripts = board.deepCopy()
            cite(scripts, 0, facts[0])
            cite(scripts, 1, facts[1])
            landed(scripts)
            cited(SCRIPT) shouldBe listOf(facts[0])
            cite(scripts, 0, facts[2])
            landed(scripts)
            cited(SCRIPT) shouldBe listOf(facts[0])
        }
    }

    /** [envelope]'s script, as its visualization [index] carries it, citing [fact]. */
    private fun cite(
        envelope: ObjectNode,
        index: Int,
        fact: String,
    ) {
        val script = nested(envelope, index).single { it.path("id").asText() == SCRIPT } as ObjectNode
        script.putArray("implements").add(fact)
    }

    /** A fact a template of [target] may cite; its id. */
    private fun fact(): String {
        val id = UUID.randomUUID().toString()
        sql(
            "INSERT INTO learned_facts (id, scope, workspace_id, datasource_name, kind, fact, refs_json, trust, " +
                "schema_fingerprint, recorded_by, recorded_via, recorded_in) VALUES ('$id', 'WORKSPACE', '${target.id}', " +
                "'$DATASOURCE', 'definition', 'an account is a person', " +
                "'[{\"schema\": null, \"table\": \"accounts\", \"column\": null}]', " +
                "'asserted', 'accounts=seed', '$ADMIN_ID', 'session', '${target.id}')",
        )
        return id
    }

    /** The facts [target]'s [template] cites. */
    private fun cited(template: String): List<String> =
        rows(
            "SELECT i.fact_id::text AS fact FROM template_implements i JOIN templates t ON t.id = i.template_id " +
                "WHERE t.name = '$template' AND t.workspace_id = '${target.id}'",
        ).map { it.getValue("fact") }

    // ------------------------------------------------------------------ C: the trial, the guard and the rollback

    @Test
    fun `W1 - a grant removed between the trial and the landing rolls every insert back`() {
        freshTarget()
        val before = state()
        val mark = landedVersions()

        val refused =
            importBehindTheGuard {
                sql("DELETE FROM datasource_workspaces WHERE datasource_name = '$DATASOURCE' AND workspace_id = '${target.id}'")
            }

        withClue(refused.asString()) {
            refused.statusCode shouldBe BAD_REQUEST
            codeOf(refused) shouldBe MISSING
            pathOf(refused) shouldBe "end_user_lookup.datasource"
        }
        withClue("four lookup templates, one script and two visualizations were inserted before the recheck refused") {
            landedVersions() - mark shouldBe LANDED_VERSIONS
        }
        state() shouldBe before
        grant(target)
        landed(board)
        assertBoardLanded()
    }

    @Test
    fun `W2 - a datasource that became another between the trial and the landing is a changed dependency`() {
        freshTarget()
        val before = state()

        val refused =
            importBehindTheGuard { sql("UPDATE datasources SET generation = generation + 1 WHERE name = '$DATASOURCE'") }

        withClue(refused.asString()) {
            refused.statusCode shouldBe BAD_REQUEST
            pathOf(refused) shouldBe "end_user_lookup.datasource"
            refused.jsonPath().getString("error.details.failures[0].details.reason") shouldBe "end_user_lookup_changed"
        }
        state() shouldBe before
    }

    @Test
    fun `W3 - another import's equal release landing meanwhile is the same release`() {
        freshTarget()

        val imported =
            importBehindTheGuard {
                // Committed while this import waits: the version its trial read from the envelope is now stored here.
                createTemplate(target, SEARCH, LOOKUP_TEMPLATES.getValue(SEARCH), guarded = false)
                releaseTemplate(target, SEARCH)
            }

        withClue(imported.asString()) { imported.statusCode shouldBe OK }
        assertBoardLanded()
    }

    // ------------------------------------------------------------------ the roles

    @Test
    fun `P1 - a viewer exports and may not import`() {
        val source = Workspace("dltx-source", SOURCE_ID)
        val id = dashboard(source, "dltx/boards/seen", READS, ROOT)
        val exported = viewer(source).get("/api/v1/dashboards/$id/export")
        exported.statusCode shouldBe OK
        exported.jsonPath().getList<Any>("data.templates").size shouldBe BOUND
        viewer(source).get("/api/v1/dashboards/${UUID.randomUUID()}/export").statusCode shouldBe NOT_FOUND
        freshTarget()
        val state = state()
        viewer(target)
            .contentType(ContentType.JSON)
            .body(board.toString())
            .post("/api/v1/dashboards/import")
            .statusCode shouldBe FORBIDDEN
        state() shouldBe state
    }

    // ------------------------------------------------------------------ asserting

    /** [envelope] refused with the indexed `malformed_envelope` (or a native shape refusal) at [path]. */
    private fun refused(
        envelope: ObjectNode,
        path: String,
    ) {
        refused(envelope, BAD_REQUEST, BODY_INVALID, path)
    }

    /** [envelope] refused with [status], [code] and [path] (or reason): no trial ran and not one row changed. */
    private fun refused(
        envelope: ObjectNode,
        status: Int,
        code: String,
        path: String?,
    ): Response {
        val before = state()
        val audits = audits("dashboard.imported") + audits("visualization.imported")
        val mark = landedVersions()
        val (refused, tried) = importWatched(envelope)
        withClue(refused.asString().take(EXCERPT)) {
            (refused.statusCode to codeOf(refused)) shouldBe (status to code)
            if (path != null) pathOf(refused) shouldBe path
        }
        withClue("no lookup statement ever reached the customer's database") { tried shouldBe false }
        withClue("nothing was inserted, even for a moment") { landedVersions() shouldBe mark }
        state() shouldBe before
        audits("dashboard.imported") + audits("visualization.imported") shouldBe audits
        return refused
    }

    private fun landed(envelope: ObjectNode): Response {
        val response = import(envelope)
        withClue(response.asString().take(EXCERPT)) { response.statusCode shouldBe OK }
        return response
    }

    /** The whole of `board` as [target] must hold it, and its lookup answering. */
    private fun assertBoardLanded() {
        for (name in listOf(ROOT, BY_NAME, BY_ID, SEARCH)) {
            val stored =
                rows(
                    "SELECT v.version, v.status, v.body_hash, t.current_version, v.imports_json::text AS imports " +
                        "FROM template_versions v JOIN templates t ON t.id = v.template_id " +
                        "WHERE t.name = '$name' AND t.workspace_id = '${target.id}' AND v.version = 1",
                ).single()
            val sent = payload(board, name)
            withClue("$name $stored") {
                stored["status"] shouldBe "RELEASED"
                stored["body_hash"] shouldBe sent.path("body_hash").asText()
                mapper.readTree(stored["imports"]).map { it.path("id") to it.path("version") } shouldBe
                    sent.path("imports").map { it.path("id") to it.path("version") }
            }
        }
        versions(SCRIPT) shouldBe listOf(1)
        for (name in VISUALIZATIONS) {
            rows(
                "SELECT v.status, v.body_hash FROM visualization_versions v JOIN visualizations o ON o.id = v.visualization_id " +
                    "WHERE o.name = '$name' AND o.workspace_id = '${target.id}'",
            ).single()["status"] shouldBe "RELEASED"
        }
        val id = board.path("dashboard").path("id").asText()
        rows("SELECT current_version, workspace_id::text AS w FROM dashboards WHERE id = '$id'").single() shouldBe
            mapOf("current_version" to "1", "w" to target.id)
        rows("SELECT body_hash FROM dashboard_versions WHERE dashboard_id = '$id'").single()["body_hash"] shouldBe
            board.path("dashboard").path("body_hash").asText()
        val found =
            admin(target)
                .contentType(ContentType.JSON)
                .body("""{"search":"anna"}""")
                .post("/api/v1/dashboards/$id/end-users/search")
        withClue(found.asString().take(EXCERPT)) {
            mapper.readTree(found.asString()) shouldBe
                mapper.readTree("""{"end_users":[{"value":"42","display_value":"Anna"}],"truncated":false}""")
        }
    }

    private fun codeOf(response: Response): String = response.jsonPath().getString("error.code")

    private fun pathOf(response: Response): String? {
        val details = mapper.readTree(response.asString()).path("error").path("details")
        val failure = details.path("failures").path(0).path("path")
        return listOf(failure, details.path("path"), details.path("reason")).firstOrNull { it.isTextual }?.asText()
    }

    /** Every stored row an import may touch, as one digest per table. */
    private fun state(): Map<String, String> =
        TRANSFER_TABLES.associateWith { table ->
            rows("SELECT COUNT(*) || ':' || coalesce(md5(string_agg(t::text, '|' ORDER BY t::text)), '') AS digest FROM $table t")
                .single()
                .getValue("digest")
        }

    private fun audits(event: String): Int = count("audit_log", "event = '$event'")

    private fun count(
        table: String,
        where: String,
    ): Int = rows("SELECT COUNT(*) AS n FROM $table WHERE $where").single().getValue("n").toInt()

    private fun landedVersions(): Long =
        rows("SELECT CASE WHEN is_called THEN last_value ELSE 0 END AS n FROM landed_versions").single().getValue("n").toLong()

    private fun landingMark(): Long = rows("SELECT coalesce(max(seq), 0) AS n FROM landing_order").single().getValue("n").toLong()

    private fun landingOrder(after: Long): List<Pair<String, Int>> =
        rows(
            "SELECT t.name, l.version FROM landing_order l JOIN templates t ON t.id = l.template_id " +
                "WHERE l.seq > $after AND t.workspace_id = '${target.id}' ORDER BY l.seq",
        ).map { it.getValue("name") to it.getValue("version").toInt() }

    private fun versions(template: String): List<Int> =
        rows(
            "SELECT v.version FROM template_versions v JOIN templates t ON t.id = v.template_id " +
                "WHERE t.name = '$template' AND t.workspace_id = '${target.id}' ORDER BY v.version",
        ).map { it.getValue("version").toInt() }

    private fun current(template: String): String =
        rows("SELECT current_version FROM templates WHERE name = '$template' AND workspace_id = '${target.id}'")
            .single()
            .getValue("current_version")

    private fun releasedAt(template: String): String =
        rows(
            "SELECT (v.released_at AT TIME ZONE 'UTC')::date::text AS d FROM template_versions v " +
                "JOIN templates t ON t.id = v.template_id WHERE t.name = '$template' AND t.workspace_id = '${target.id}'",
        ).single().getValue("d")

    // ------------------------------------------------------------------ acting

    private fun import(envelope: ObjectNode): Response =
        admin(target).contentType(ContentType.JSON).body(envelope.toString()).post("/api/v1/dashboards/import")

    /**
     * [envelope] imported while the customer table its lookup reads is held, and whether a lookup statement came to wait
     * for it: watched for as long as the import runs, since a trial ends (and its wait with it) before the answer does.
     */
    private fun importWatched(envelope: ObjectNode): Pair<Response, Boolean> {
        val executor = Executors.newSingleThreadExecutor()
        try {
            customerConnection().use { holder ->
                holder.autoCommit = false
                holder.createStatement().use { it.execute("LOCK TABLE accounts IN ACCESS EXCLUSIVE MODE") }
                val pending = executor.submit<Response> { import(envelope) }
                var tried = false
                while (!tried && !pending.isDone) {
                    tried = lookupIsWaiting(holder)
                    Thread.sleep(POLL_MS)
                }
                holder.rollback()
                return pending.get(WAIT_SECONDS, TimeUnit.SECONDS) to tried
            }
        } finally {
            executor.shutdownNow()
        }
    }

    /** `board` imported while the workspace's writer guard is held: [change] runs after its trial and before its first insert. */
    private fun importBehindTheGuard(change: () -> Unit): Response {
        val executor = Executors.newSingleThreadExecutor()
        try {
            connection().use { blocker ->
                blocker.autoCommit = false
                val pid = holdGuard(blocker)
                val mark = landedVersions()
                val pending = executor.submit<Response> { import(board) }
                awaitWaiter(pid)
                check(landedVersions() == mark) { "the import wrote before it held the workspace guard" }
                change()
                blocker.rollback()
                return pending.get(WAIT_SECONDS, TimeUnit.SECONDS)
            }
        } finally {
            executor.shutdownNow()
        }
    }

    /** The workspace's writer guard, held by [blocker]'s transaction; its backend pid. */
    private fun holdGuard(blocker: Connection): Int =
        blocker.createStatement().use { statement ->
            statement.execute("SELECT id FROM workspaces WHERE id = '${target.id}' FOR NO KEY UPDATE")
            statement.executeQuery("SELECT pg_backend_pid()").use { result ->
                check(result.next())
                result.getInt(1)
            }
        }

    private fun awaitWaiter(pid: Int) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (System.nanoTime() < deadline) {
            if (count("pg_stat_activity", "$pid = ANY(pg_blocking_pids(pid))") > 0) return
            Thread.sleep(POLL_MS)
        }
        error("the import did not reach the workspace guard")
    }

    private fun lookupIsWaiting(holder: Connection): Boolean =
        holder.createStatement().use { statement ->
            statement
                .executeQuery(
                    "SELECT EXISTS (SELECT 1 FROM pg_stat_activity WHERE datname = current_database() " +
                        "AND wait_event_type = 'Lock' AND query LIKE '%FROM accounts%')",
                ).use { it.next() && it.getBoolean(1) }
        }

    // ------------------------------------------------------------------ editing an envelope

    /** `board` with its leaf library in the first visualization's list and its script at the top level. */
    private fun crossed(): ObjectNode =
        board.deepCopy().also { envelope ->
            nested(envelope, 0).removeAll()
            nested(envelope, 1).removeAll()
            nested(envelope, 0).add(payload(board, SEARCH))
            top(envelope).removeAll { it.path("id").asText() == SEARCH }
            top(envelope).add(payload(board, SCRIPT))
        }

    /** `board` with one required library in a nested list, so one more top-level entry stays within the bound. */
    private fun short(): ObjectNode =
        board.deepCopy().also { envelope ->
            top(envelope).removeAll { it.path("id").asText() == SEARCH }
            nested(envelope, 0).add(payload(board, SEARCH))
        }

    private fun top(envelope: ObjectNode): ArrayNode = envelope.path("templates") as ArrayNode

    private fun nested(
        envelope: ObjectNode,
        index: Int,
    ): ArrayNode = envelope.path("visualizations").path(index).path("templates") as ArrayNode

    /** The payload of [id] in [envelope]: a copy, or the [live] node itself. */
    private fun payload(
        envelope: ObjectNode,
        id: String,
        live: Boolean = false,
    ): ObjectNode {
        val all = envelope.path("templates").toList() + envelope.path("visualizations").flatMap { it.path("templates").toList() }
        val found = all.first { it.path("id").asText() == id } as ObjectNode
        return if (live) found else found.deepCopy()
    }

    private fun damaged(payload: ObjectNode): ObjectNode = payload.deepCopy().put("body_hash", "0".repeat(HASH_CHARS))

    private fun damage(
        list: ArrayNode,
        id: String,
    ) {
        (list.first { it.path("id").asText() == id } as ObjectNode).put("body_hash", "0".repeat(HASH_CHARS))
    }

    private fun ArrayNode.removeAll(matching: (JsonNode) -> Boolean) {
        val kept = filterNot(matching)
        removeAll()
        kept.forEach { add(it) }
    }

    private fun advertiseEverything(envelope: ObjectNode) {
        val manifest = envelope.path("manifest") as ObjectNode
        val pins = manifest.putArray("template_pins")
        listOf(ROOT, BY_NAME, BY_ID, SEARCH, SCRIPT).forEach { pins.addObject().put("id", it).put("version", 1) }
    }

    private fun reversed(node: ObjectNode): ObjectNode =
        mapper.createObjectNode().also { out ->
            node.properties().toList().reversed().forEach { (name, value) ->
                val turned = if (value is ArrayNode) mapper.createArrayNode().addAll(value.toList().reversed()) else value
                out.set<JsonNode>(name, turned)
            }
        }

    // ------------------------------------------------------------------ the fixture

    /** A workspace of its own for the next case; every dashboard and visualization of the server is removed first (C29). */
    private fun freshTarget() {
        sql("TRUNCATE dashboards, visualizations CASCADE")
        targets++
        target = workspace(Workspace("dltx-target-$targets", "e1230000-0000-0000-0000-%012d".format(targets + 1)))
        grant(target)
        pipelines(target)
    }

    private fun workspace(workspace: Workspace): Workspace {
        sql("INSERT INTO workspaces (id, name, display_name) VALUES ('${workspace.id}', '${workspace.name}', '${workspace.name}')")
        sql(
            "INSERT INTO workspace_members (workspace_id, user_id, role) VALUES " +
                "('${workspace.id}', '$ADMIN_ID', 'workspace_admin'), ('${workspace.id}', '$VIEWER_ID', 'viewer')",
        )
        return workspace
    }

    private fun grant(workspace: Workspace) =
        sql(
            "INSERT INTO datasource_workspaces (datasource_name, workspace_id, granted_by) " +
                "VALUES ('$DATASOURCE', '${workspace.id}', '$ADMIN_ID') ON CONFLICT DO NOTHING",
        )

    private fun registerDatasource(workspace: Workspace) {
        post(
            workspace,
            "/api/v1/datasources",
            mapOf(
                "name" to DATASOURCE,
                "display_name" to "Customers",
                "dialect" to "POSTGRES",
                "jdbc_url" to customers.jdbcUrl,
                "username" to customers.username,
                "password" to customers.password,
            ),
        )
    }

    private fun pipelines(workspace: Workspace) {
        PIPELINES.forEach { (name, reads) ->
            val template = "$name.sql".replace("/pipelines/", "/sources/")
            createTemplate(
                workspace,
                template,
                Sql(if (reads) "SELECT CAST(:end_user_id AS TEXT) AS who" else "SELECT 'nobody' AS who"),
            )
            releaseTemplate(workspace, template)
            post(
                workspace,
                "/api/v1/pipelines",
                mapOf(
                    "schema_version" to 1,
                    "name" to name,
                    "display_name" to name,
                    "description" to "lookup transfer E2E",
                    "parameters" to if (reads) mapOf("end_user_id" to mapOf("type" to "STRING", "required" to true)) else emptyMap(),
                    "nodes" to
                        listOf(
                            mapOf(
                                "id" to "read",
                                "description" to "one row",
                                "type" to "DQL",
                                "source" to DATASOURCE,
                                "template" to mapOf("id" to template, "version" to 1),
                                "output" to mapOf("target" to "caller"),
                                "depends_on" to emptyList<String>(),
                            ),
                        ),
                ),
            )
            release(workspace, "pipelines", "pipeline_versions", "pipeline_id", name)
        }
    }

    private fun lookupTemplates(workspace: Workspace) {
        LOOKUP_TEMPLATES.forEach { (name, template) ->
            createTemplate(workspace, name, template)
            releaseTemplate(workspace, name)
        }
        val script =
            """
            {"id":"$SCRIPT","type":"jsonata","display_name":"Labels","description":"lookup transfer E2E",
             "body":"[ rows.{\"label\": who} ]",
             "contract":{"mode":"row","inputs":{"rows":{"kind":"table","columns":[{"name":"who","type":"STRING"}]}},
                         "output":{"kind":"table","columns":[{"name":"label","type":"STRING"}]}},
             "invariants":[],"tests":[{"name":"empty","input":{"rows":[],"inputs":{}},"expect":{"output":[]}}]}
            """.trimIndent()
        val created = admin(workspace).contentType(ContentType.JSON).body(script).post("/api/v1/templates")
        withClue(created.asString().take(EXCERPT)) { created.statusCode shouldBe CREATED }
        releaseTemplate(workspace, SCRIPT)
    }

    /** The source's release [number] of the leaf library, as an export's payload. */
    private fun templateVersion(number: Int): ObjectNode {
        val source = Workspace("dltx-source", SOURCE_ID)
        val body = "<#macro text>lower(CAST(:search AS TEXT))</#macro>"
        val probe = "dltx/lookup/probe_$number.sql"
        // The hash covers the content and not the id: a template of another name with this body has the version's hash.
        createTemplate(source, probe, LOOKUP_TEMPLATES.getValue(SEARCH).copy(body = body))
        val hash = admin(source).get("/api/v1/templates?name=$probe").jsonPath().getString("data.body_hash")
        return payload(board, SEARCH).put("version", number).put("body", body).put("body_hash", hash)
    }

    private fun createTemplate(
        workspace: Workspace,
        name: String,
        template: Sql,
        guarded: Boolean = true,
    ) {
        if (guarded) {
            post(workspace, "/api/v1/templates", document(name, template))
            return
        }
        val bytes = payload(board, name)
        sql(
            "WITH made AS (INSERT INTO templates (workspace_id, name, display_name, description, created_by) " +
                "VALUES ('${workspace.id}', '$name', '$name', '', '$ADMIN_ID') RETURNING id) " +
                "INSERT INTO template_versions (template_id, version, engine, dialect, type, is_library, imports_json, body, status, " +
                "body_hash, created_by) SELECT id, 1, 'freemarker', 'POSTGRES', 'sql', TRUE, '[]'::jsonb, " +
                "'${bytes.path("body").asText()}', 'DRAFT', '${bytes.path("body_hash").asText()}', '$ADMIN_ID' FROM made",
        )
    }

    private fun document(
        name: String,
        template: Sql,
    ): Map<String, Any> =
        mapOf(
            "id" to name,
            "dialect" to "POSTGRES",
            "display_name" to name.substringAfterLast('/'),
            "description" to "",
            "is_library" to template.library,
            "imports" to
                template.imports.map { mapOf("id" to it, "version" to 1, "alias" to it.substringAfterLast('/').removeSuffix(".sql")) },
            "body" to template.body,
        )

    private fun visualization(
        workspace: Workspace,
        name: String,
    ) {
        val body =
            """{"name":"$name","display_name":"Who","renderer":{"kind":"table","version":"1"},
                "inputs":{"main":{"columns":[{"name":"who","type":"STRING","nullable":false}]}},
                "transform":{"template":{"name":"$SCRIPT","version":1},"inputs":{"rows":"main"}},
                "config":{"columns":[{"label":"Who","values":null}]},"bindings":{"columns[0].values":"label"}}"""
        val created = admin(workspace).contentType(ContentType.JSON).body(body).post("/api/v1/visualizations")
        withClue(created.asString().take(EXCERPT)) { created.statusCode shouldBe CREATED }
        release(workspace, "visualizations", "visualization_versions", "visualization_id", name)
    }

    /** A dashboard [name] saved through REST and released; its id. */
    private fun dashboard(
        workspace: Workspace,
        name: String,
        pipeline: String,
        lookup: String?,
    ): String {
        if (count("visualizations", "workspace_id = '${workspace.id}'") == 0) VISUALIZATIONS.forEach { visualization(workspace, it) }
        val charts =
            VISUALIZATIONS.mapIndexed { i, chart ->
                """{"name":"v$i","type":"visualization","visualization":{"name":"$chart","version":1},"inputs":{"main":{"source":"s1"}}}"""
            }
        val grid = VISUALIZATIONS.indices.joinToString(",") { """{"name":"v$it","x":0,"y":${it * 4},"w":6,"h":4}""" }
        val ending = lookup?.let { """"end_user_lookup":{"template":{"id":"$it","version":1},"datasource":"$DATASOURCE"},""" }.orEmpty()
        val document =
            """{"name":"$name","display_name":"board","sources":[{"name":"s1","pipeline":{"name":"$pipeline","version":1},"parameters":{}}],
                "visualizations":[${charts.joinToString(",")}],$ending"layout":{"grid":[$grid],"columns":12}}"""
        val created = admin(workspace).contentType(ContentType.JSON).body(document).post("/api/v1/dashboards")
        withClue(created.asString().take(EXCERPT)) { created.statusCode shouldBe CREATED }
        release(workspace, "dashboards", "dashboard_versions", "dashboard_id", name)
        return created.jsonPath().getString("data.id")
    }

    private fun exported(
        workspace: Workspace,
        id: String,
    ): ObjectNode {
        val exported = admin(workspace).get("/api/v1/dashboards/$id/export")
        withClue(exported.asString().take(EXCERPT)) { exported.statusCode shouldBe OK }
        return mapper.readTree(exported.asString()).path("data") as ObjectNode
    }

    /** Version 1 stamped RELEASED and served, as a release stamps it (a visualization's own release needs a browser's evidence). */
    private fun release(
        workspace: Workspace,
        table: String,
        versions: String,
        key: String,
        name: String,
    ) {
        sql(
            "UPDATE $versions SET status = 'RELEASED', released_at = NOW(), released_by = '$ADMIN_ID' " +
                "WHERE version = 1 AND $key = ${objectId(workspace, table, name)}",
        )
        sql("UPDATE $table SET current_version = 1 WHERE id = ${objectId(workspace, table, name)}")
    }

    private fun releaseTemplate(
        workspace: Workspace,
        name: String,
    ) {
        val id = objectId(workspace, "templates", name)
        sql("UPDATE template_versions SET status = 'RELEASED' WHERE version = 1 AND template_id = $id")
        sql("UPDATE templates SET current_version = 1 WHERE id = ${objectId(workspace, "templates", name)}")
    }

    private fun objectId(
        workspace: Workspace,
        table: String,
        name: String,
    ): String = "(SELECT id FROM $table WHERE name = '$name' AND workspace_id = '${workspace.id}')"

    private fun post(
        workspace: Workspace,
        path: String,
        body: Map<String, Any>,
    ) {
        val created = admin(workspace).contentType(ContentType.JSON).body(mapper.writeValueAsString(body)).post(path)
        withClue(created.asString().take(EXCERPT)) { created.statusCode shouldBe CREATED }
    }

    private fun admin(workspace: Workspace): RequestSpecification = session(workspace, ADMIN_ID, "admin@dltx.test")

    private fun viewer(workspace: Workspace): RequestSpecification = session(workspace, VIEWER_ID, "viewer@dltx.test")

    private fun session(
        workspace: Workspace,
        user: String,
        email: String,
    ): RequestSpecification = RestAssured.given().port(port).asSession(E2eSession.jwt(SECRET, user, email, workspace.name))

    private fun connection(): Connection = DriverManager.getConnection(OWN.jdbcUrl, OWN.username, OWN.password)

    private fun customerConnection(): Connection = DriverManager.getConnection(customers.jdbcUrl, customers.username, customers.password)

    private fun customer(vararg statements: String) =
        customerConnection().use { connection -> connection.createStatement().use { statements.forEach(it::execute) } }

    private fun sql(statement: String) {
        connection().use { connection -> connection.createStatement().use { it.execute(statement) } }
    }

    private fun rows(query: String): List<Map<String, String>> =
        connection().use { connection ->
            connection.createStatement().executeQuery(query).use { rs ->
                val out = mutableListOf<Map<String, String>>()
                while (rs.next()) {
                    out.add((1..rs.metaData.columnCount).associate { rs.metaData.getColumnLabel(it) to (rs.getString(it) ?: "NULL") })
                }
                out
            }
        }

    /** One SQL template of the fixture. */
    private data class Sql(
        val body: String,
        val imports: List<String> = emptyList(),
        val library: Boolean = false,
    )

    companion object {
        private const val EXCERPT = 900
        private const val OK = 200
        private const val CREATED = 201
        private const val BAD_REQUEST = 400
        private const val FORBIDDEN = 403
        private const val NOT_FOUND = 404
        private const val CONFLICT = 409
        private const val HASH_CHARS = 64
        private const val WAIT_SECONDS = 20L
        private const val POLL_MS = 20L

        /** `max-visualizations-per-dashboard` here (50 by default): also the bound of one envelope array. */
        private const val BOUND = 4

        /** Four lookup templates, one script and two visualizations. */
        private const val LANDED_VERSIONS = 7L

        private const val BODY_INVALID = "dashboard.validation.body_invalid"
        private const val MISSING = "dashboard.import.missing_dependency"
        private const val NOT_RELEASED = "dashboard.release.dependency_not_released"

        private const val SOURCE_ID = "e1230000-0000-0000-0000-000000000001"
        private const val ADMIN_ID = "e1231000-0000-0000-0000-000000000001"
        private const val VIEWER_ID = "e1231000-0000-0000-0000-000000000002"
        private const val DATASOURCE = "dltx-customers"

        private const val P_READS = "dltx/pipelines/reads"
        private const val P_PLAIN = "dltx/pipelines/plain"
        private const val READS = P_READS
        private const val PLAIN = P_PLAIN
        private val PIPELINES = mapOf(P_READS to true, P_PLAIN to false)

        private const val ROOT = "dltx/lookup/people.sql"
        private const val BY_NAME = "dltx/lookup/by_name.sql"
        private const val BY_ID = "dltx/lookup/by_id.sql"
        private const val SEARCH = "dltx/lookup/search.sql"
        private const val WIDE = "dltx/lookup/wide.sql"
        private const val NARROW = "dltx/lookup/narrow.sql"
        private const val SCRIPT = "dltx/scripts/labels.jsonata"
        private val VISUALIZATIONS = listOf("dltx/charts/first", "dltx/charts/second")

        private const val SELECT =
            "SELECT CAST(account_id AS TEXT) AS value, display_name AS display_value FROM accounts WHERE "

        /** A diamond (`people` → `by_name`, `by_id` → `search`) and, under `wide`, one library more. Imports before importers. */
        private val LOOKUP_TEMPLATES =
            linkedMapOf(
                SEARCH to Sql("<#macro text>lower(:search)</#macro>", library = true),
                BY_NAME to Sql("<#macro match>strpos(lower(display_name), <@search.text/>) > 0</#macro>", listOf(SEARCH), library = true),
                BY_ID to
                    Sql(
                        "<#macro match>strpos(CAST(account_id AS TEXT), <@search.text/>) > 0</#macro>",
                        listOf(SEARCH),
                        library = true,
                    ),
                ROOT to Sql("$SELECT<@by_name.match/> OR <@by_id.match/> ORDER BY display_name, account_id", listOf(BY_NAME, BY_ID)),
                NARROW to Sql("<#macro adults>account_id > 0</#macro>", library = true),
                WIDE to
                    Sql(
                        "$SELECT<@narrow.adults/> AND (<@by_name.match/> OR <@by_id.match/>) ORDER BY display_name, account_id",
                        listOf(BY_NAME, BY_ID, NARROW),
                    ),
            )

        private val TRANSFER_TABLES =
            listOf(
                "templates",
                "template_versions",
                "template_implements",
                "visualizations",
                "visualization_versions",
                "dashboards",
                "dashboard_versions",
            )

        private val SECRET = E2eSession.newSecret()

        /** The metadata database this class owns: empty until the application's own start migrates and seeds it. */
        private val OWN by lazy { SharedE2e.scratchDatabase("dltx_meta") }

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
            registry.add("datapipelines.jwt.secret") { SECRET }
            registry.add("datapipelines.db.encryption-key") { E2eSession.newSecret() }
            registry.add("datapipelines.auth.base-url") { "http://localhost:8080" }
            registry.add("datapipelines.auth.local.enabled") { "true" }
            registry.add("datapipelines.visualization.max-visualizations-per-dashboard") { BOUND.toString() }
        }
    }
}

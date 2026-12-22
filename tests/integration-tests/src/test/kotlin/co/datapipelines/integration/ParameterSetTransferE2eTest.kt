package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.integration.E2eSession.asSession
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.withClue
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
 * The A.5 acceptance (the record's §8.3, #299): a REAL export envelope travels — REST export,
 * REST import, the C29 refusal, and a promotion batch received by a REAL receiver deployment —
 * and lands whole every time. Before #299 the envelope never bound: the `parameter_set` node's
 * lifecycle keys refused the strict `ParameterSetBody` mapper, so every import answered
 * `body_invalid` and every batch carrying a set rolled back whole; the bundled `templates`
 * were read off the wrong node and silently skipped.
 *
 * ## Promotion in steps (#523)
 * Orders 1 to 4 are the IMPORT route's controls and do not move. The promotion Orders push ONE
 * step at a time — one family's arm, a `run_id`, every entry with its hand-written `pins`; a
 * template-backed set's template is sent first, as a step of its own. What landed stays: a later
 * refusing step undoes nothing. Two sets are never one step (a set cannot pin a set).
 *
 * ## Three deployments, because ids are global (P24)
 * `parameter_sets.id` is the PRIMARY KEY of the whole server, so a kept id can land only on a
 * database that does not hold it: the source (which authors and exports), the import target
 * (authoring on — import is not an authoring write), and the promotion receiver (authoring off,
 * the pre-shared key). One scratch database each — a receiver refuses to boot beside ANY draft,
 * so none of them can share the shared E2E database. What landed in the promotion target is
 * asserted against its DATABASE, not against the receiver's own report.
 */
@ExtendWith(SpringExtension::class)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
@SpringBootTest(
    classes = [DatapipelinesApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
)
class ParameterSetTransferE2eTest {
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
    fun `fixture - tables, the released template and set in the source, targets provisioned`() {
        // The source context is up (its Flyway ran) — its auth rows can be seeded now.
        seedWorkspaces(sourceJdbc, WS_SOURCE)
        seedTables()
        registerDatasourceOn(port, sessionFor(WS_SOURCE))
        createReleasedTemplate(TEMPLATE)
        createReleasedSet()
        createReleasedTemplate(TEMPLATE_2)
        createReleasedSet(SET_NAME_2)
        // The import target: its own deployment, its own datasource, the grant to both workspaces.
        registerDatasourceOn(restTargetPort, sessionFor(WS_REST))
        grantOn(checkNotNull(restTarget), DATASOURCE, WS_C29)
        // The promotion receiver: authoring off, but a datasource registration is not an authoring
        // write (the two-deployment E2E registers on its receiver the same way). The second
        // receiver workspace exists for the C29-at-landing case: the id PK is global (P24).
        registerDatasourceOn(receiverPort, sessionFor(WS_PROMO))
        grantOn(checkNotNull(receiver), DATASOURCE, WS_PROMO2)
    }

    @Test
    @Order(2)
    fun `the export envelope imports into a second deployment whole - id kept, released, hash equal, template landed`() {
        val envelope = export()
        val parameterSet = envelope.path("parameter_set")
        val exportedHash = parameterSet.path("body_hash").asText()

        val (status, imported) =
            restOn(restTargetPort, "POST", "/api/v1/parameter-sets/import", sessionFor(WS_REST), envelopeText(envelope))

        withClue("import must land the envelope: $imported") { status shouldBe 200 }
        val data = imported.path("data")
        data.path("id").asText() shouldBe parameterSet.path("id").asText()
        data.path("import_created").asBoolean() shouldBe true
        data.path("status").asText() shouldBe "RELEASED"
        data.path("version").asInt() shouldBe parameterSet.path("version").asInt()
        data.path("body_hash").asText() shouldBe exportedHash
        withClue("the pinned template must exist in the target workspace") {
            templatePresentOn(restTargetPort, WS_REST)
        }
    }

    @Test
    @Order(3)
    fun `a second identical import is the idempotent no-op`() {
        val (status, imported) =
            restOn(restTargetPort, "POST", "/api/v1/parameter-sets/import", sessionFor(WS_REST), envelopeText(export()))

        withClue("the no-op re-import must answer 200: $imported") { status shouldBe 200 }
        imported.path("data").path("import_created").asBoolean() shouldBe false
        imported.path("data").path("import_unchanged").asBoolean() shouldBe true
    }

    @Test
    @Order(4)
    fun `the same envelope into another workspace refuses id_taken - and the bundled templates it landed stay`() {
        val (probeStatus, probe) = restOn(restTargetPort, "GET", "/api/v1/templates?name=$TEMPLATE", sessionFor(WS_C29))

        val (status, refused) =
            restOn(restTargetPort, "POST", "/api/v1/parameter-sets/import", sessionFor(WS_C29), envelopeText(export()))

        withClue("C29: the refusal, not a re-issue: $refused") { status shouldBe 409 }
        errorCode(refused) shouldBe "parameter.version.conflict"
        val details = refused.path("error").path("details")
        details.path("reason").asText() shouldBe "id_taken"
        // The templates landed BEFORE the set was judged (the §8.3 order) and a set refusal
        // leaves them (§18 C35 — the import is not atomic across templates and set).
        withClue("the bundled template must have landed in $WS_C29 before the refusal (probe was $probeStatus)") {
            templatePresentOn(restTargetPort, WS_C29)
        }
    }

    @Test
    @Order(5)
    fun `a promotion step carrying a set is received - the set live in the target workspace`() {
        // A CONSTANTS-only set: the receive's binding (#299) is what this case proves — with the
        // bind reverted the receiver refuses the step. Its sibling case below carries the
        // TEMPLATE-BACKED set (#302 — the C36 wall, since the receive's validation runs outside
        // the one transaction). #523: ONE step, the set alone; it pins nothing.
        createReleasedConstantsSet()
        val envelope = exportOf(CONSTANTS_SET_NAME)
        val (status, applied) = pushBatch(batchOf(WS_PROMO, PARAMETER_SETS, setEntry(envelope)))

        withClue("the receiver must accept the step: $applied") { status shouldBe 200 }
        assertAddedAlone(applied, envelope.path("parameter_set").path("id").asText())

        // What the TARGET holds — read from the receiver's database, not from its report.
        val exportedHash = envelope.path("parameter_set").path("body_hash").asText()
        val exportedId = envelope.path("parameter_set").path("id").asText()
        val receiverDb = checkNotNull(receiver).jdbc
        val row =
            receiverDb.row(
                "SELECT s.workspace_id::text AS ws, v.status AS status, v.body_hash AS hash" +
                    " FROM parameter_sets s JOIN parameter_set_versions v ON v.parameter_set_id = s.id AND v.version = 1" +
                    " WHERE s.id = '$exportedId'",
            )
        withClue("the set must be live in the promotion target") {
            row["ws"] shouldBe receiverDb.scalar("SELECT id::text FROM workspaces WHERE name = '$WS_PROMO'")
            row["status"] shouldBe "RELEASED"
            row["hash"] shouldBe exportedHash
        }
    }

    @Test
    @Order(6)
    fun `a TEMPLATE-BACKED set is received as two steps, the template then the set - the C36 wall`() {
        // #302: the receiver's §4 validation (the selector probe — a CUSTOMER connection) runs
        // BEFORE the one transaction, against the receiver's own datasource; the landing stays
        // inside the transaction. Before the fix this set answered 400 selector_query_failed with
        // details.datasource_code = datasource.lease_in_transaction. #523: the template lands as a
        // step of its own first, then the set, whose `pins` row names it.
        val envelope = exportOf(SET_NAME)
        val receiverDb = checkNotNull(receiver).jdbc
        val ws2 = receiverDb.scalar("SELECT id::text FROM workspaces WHERE name = '$WS_PROMO2'")
        val exportedId = envelope.path("parameter_set").path("id").asText()

        // Control: on a workspace without the template, the set's step alone is the family's missing-dependency refusal.
        val (controlStatus, control) = pushBatch(batchOf(WS_PROMO2, PARAMETER_SETS, setEntry(envelope)))
        withClue("the set's step without its template: $control") { controlStatus shouldBe 400 }
        errorCode(control) shouldBe "parameter.import.missing_template"
        withClue("the refused step stores nothing") {
            receiverDb.scalar("SELECT count(*) FROM parameter_sets WHERE id = '$exportedId'") shouldBe "0"
            receiverDb.scalar("SELECT count(*) FROM templates WHERE workspace_id::text = '$ws2' AND name = '$TEMPLATE'") shouldBe "0"
        }

        landTemplates(WS_PROMO, envelope)
        val (status, applied) = pushBatch(batchOf(WS_PROMO, PARAMETER_SETS, setEntry(envelope)))

        withClue("the receiver must accept the template-backed set's step: $applied") { status shouldBe 200 }
        assertAddedAlone(applied, exportedId)

        // The set, by NAME and VERSION and HASH — read from the receiver's database.
        val exportedHash = envelope.path("parameter_set").path("body_hash").asText()
        val row =
            receiverDb.row(
                "SELECT s.workspace_id::text AS ws, s.name AS name, v.status AS status, v.body_hash AS hash" +
                    " FROM parameter_sets s JOIN parameter_set_versions v ON v.parameter_set_id = s.id AND v.version = 1" +
                    " WHERE s.id = '$exportedId'",
            )
        withClue("the template-backed set must be live in the promotion target") {
            row["ws"] shouldBe receiverDb.scalar("SELECT id::text FROM workspaces WHERE name = '$WS_PROMO'")
            row["name"] shouldBe SET_NAME
            row["status"] shouldBe "RELEASED"
            row["hash"] shouldBe exportedHash
        }
        templatePresentOn(receiverPort, WS_PROMO)
    }

    @Test
    @Order(7)
    fun `a set whose landing refuses id_taken - the template's step landed before it and STAYS`() {
        // The SAME set id into the receiver's SECOND workspace: the id PK is global (P24), so the
        // landing refuses C29's id_taken. #523: the template's step lands first and stays — what
        // arrived stays (no step undoes an earlier one); the set's step refuses alone.
        val envelope = exportOf(SET_NAME)
        landTemplates(WS_PROMO2, envelope)
        val (status, refused) = pushBatch(batchOf(WS_PROMO2, PARAMETER_SETS, setEntry(envelope)))

        withClue("C29 at the landing: $refused") { status shouldBe 409 }
        errorCode(refused) shouldBe "parameter.version.conflict"
        refused
            .path("error")
            .path("details")
            .path("reason")
            .asText() shouldBe "id_taken"

        val receiverDb = checkNotNull(receiver).jdbc
        val ws2 = receiverDb.scalar("SELECT id::text FROM workspaces WHERE name = '$WS_PROMO2'")
        withClue("the template's own step landed before the set's and stays") {
            receiverDb
                .scalar(
                    "SELECT count(*) FROM templates WHERE workspace_id::text = '$ws2' AND name = '$TEMPLATE'",
                ) shouldBe "1"
        }
        withClue("the refusing set must NOT be in the target workspace") {
            receiverDb
                .scalar(
                    "SELECT count(*) FROM parameter_sets WHERE workspace_id::text = '$ws2'" +
                        " AND id = '${envelope.path("parameter_set").path("id").asText()}'",
                ) shouldBe "0"
        }
    }

    @Test
    @Order(8)
    fun `two sets are never one step - as steps, what landed stays and the refusing set answers its own code`() {
        // The refusing fixture is REAL: a set released on the source through the real routes, pinning a
        // real released template that is never sent to the receiver. Its entry has its true hash and a
        // true `pins` row; what is missing is the dependency, on the receiver — the §8.3 refusal is the
        // entry's own `parameter.import.missing_template`, raised BEFORE the transaction opens. With the
        // validation moved back inside the transaction, the first set's probe would lease-refuse first
        // (datasource.lease_in_transaction) — this case is the pin.
        createReleasedTemplate(TEMPLATE_NEVER_SENT)
        createReleasedNeverSentSet()
        val good = exportOf(SET_NAME_2)
        val bad = exportOf(SET_NAME_NEVER_SENT)
        val receiverDb = checkNotNull(receiver).jdbc
        val ws = receiverDb.scalar("SELECT id::text FROM workspaces WHERE name = '$WS_PROMO'")

        fun stored(
            table: String,
            name: String,
        ) = receiverDb.scalar("SELECT count(*) FROM $table WHERE workspace_id::text = '$ws' AND name = '$name'")

        // (a) both sets in one arm: a set cannot pin a set, so the two are not tied.
        val (malformed, refusal) = pushBatch(batchOf(WS_PROMO, PARAMETER_SETS, setEntry(good), setEntry(bad)))
        withClue("two sets in one step: $refusal") { malformed shouldBe 400 }
        errorCode(refusal) shouldBe "pipeline.promotion.step_malformed"
        refusal
            .path("error")
            .path("details")
            .path("reason")
            .asText() shouldBe "objects_not_tied"
        withClue("neither set is stored") {
            stored("parameter_sets", SET_NAME_2) shouldBe "0"
            stored("parameter_sets", SET_NAME_NEVER_SENT) shouldBe "0"
        }

        // (b) as steps: the good set's template first, then the good set; then the refusing set.
        landTemplates(WS_PROMO, good)
        val (landed, applied) = pushBatch(batchOf(WS_PROMO, PARAMETER_SETS, setEntry(good)))
        withClue("the first set's step lands: $applied") { landed shouldBe 200 }
        val (status, refused) = pushBatch(batchOf(WS_PROMO, PARAMETER_SETS, setEntry(bad)))

        withClue("the refusing set's own code: $refused") { status shouldBe 400 }
        errorCode(refused) shouldBe "parameter.import.missing_template"
        withClue("what was sent before stays; the refusing step stores nothing") {
            stored("templates", TEMPLATE_2) shouldBe "1"
            stored("parameter_sets", SET_NAME_2) shouldBe "1"
            stored("parameter_sets", SET_NAME_NEVER_SENT) shouldBe "0"
            stored("templates", TEMPLATE_NEVER_SENT) shouldBe "0"
        }
    }

    // ---- fixture helpers ----------------------------------------------------------------------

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

    private fun createReleasedTemplate(template: String = TEMPLATE) {
        val (status, created) =
            rest(
                "POST",
                "/api/v1/templates",
                sessionFor(WS_SOURCE),
                """{"id": "$template", "dialect": "H2", "display_name": "Transfer E2E states",
                   "description": "the pinned selector (a bind, never interpolation)",
                   "body": ${mapper.writeValueAsString(SELECT_BODY)}}""",
            )
        withClue("template must create: $created") { status shouldBe 201 }
        val hash = created.path("data").path("body_hash").asText()
        val (releaseStatus, released) =
            rest("POST", "/api/v1/templates/release", sessionFor(WS_SOURCE), """{"name": "$template"}""", mapOf("If-Match" to hash))
        withClue("template must release: $released") { releaseStatus shouldBe 200 }
    }

    private fun createReleasedSet(name: String = SET_NAME) {
        val document = if (name == SET_NAME) SET_DOCUMENT else SET_DOCUMENT_2
        val (status, created) = rest("POST", "/api/v1/parameter-sets", sessionFor(WS_SOURCE), document)
        withClue("set must create: $created") { status shouldBe 201 }
        releaseSet(created)
    }

    /** #523 Order 8's refusing set: [SET_DOCUMENT_2]'s shape, pinning [TEMPLATE_NEVER_SENT] (released, never sent). */
    private fun createReleasedNeverSentSet() {
        val document = SET_DOCUMENT_2.replace(SET_NAME_2, SET_NAME_NEVER_SENT).replace(TEMPLATE_2, TEMPLATE_NEVER_SENT)
        val (status, created) = rest("POST", "/api/v1/parameter-sets", sessionFor(WS_SOURCE), document)
        withClue("the never-sent set must create: $created") { status shouldBe 201 }
        releaseSet(created)
    }

    /** A second set with NO template pins and NO datasource — the promotion receive's walk. */
    private fun createReleasedConstantsSet() {
        val (status, created) = rest("POST", "/api/v1/parameter-sets", sessionFor(WS_SOURCE), CONSTANTS_SET_DOCUMENT)
        withClue("constants set must create: $created") { status shouldBe 201 }
        releaseSet(created)
    }

    private fun releaseSet(created: JsonNode) {
        val data = created.path("data")
        val hash = data.path("body_hash").asText()
        val (releaseStatus, released) =
            rest("POST", "/api/v1/parameter-sets/${data.path("id").asText()}/release", sessionFor(WS_SOURCE), "", mapOf("If-Match" to hash))
        withClue("set must release: $released") { releaseStatus shouldBe 200 }
        released.path("data").path("status").asText() shouldBe "RELEASED"
    }

    private fun export(): JsonNode = exportOf(SET_NAME)

    private fun exportOf(name: String): JsonNode {
        val id = sourceJdbc.scalar("SELECT id::text FROM parameter_sets WHERE name = '$name'")
        val (status, body) = rest("GET", "/api/v1/parameter-sets/$id/export", sessionFor(WS_SOURCE))
        withClue("export must answer the envelope: $body") { status shouldBe 200 }
        val envelope = body.path("data")
        envelope.path("parameter_set").path("id").asText() shouldBe id
        return envelope
    }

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
                "pipelines" -> "pipeline"
                "visualizations" -> "visualization"
                "dashboards" -> "dashboard"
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
            sourceEnv = "pt-src",
        )
    }

    /** [envelope]'s `parameter_set` node with one `pins` row per template it bundles: the templates the set pins. */
    private fun setEntry(envelope: JsonNode): JsonNode {
        val entry = envelope.path("parameter_set").deepCopy<com.fasterxml.jackson.databind.node.ObjectNode>()
        val pins = entry.putArray("pins")
        envelope.path("templates").forEach { template ->
            pins
                .addObject()
                .put("family", "template")
                .put("key", template.path("id").asText())
                .put("version", template.path("version").asInt())
                .put("id", template.path("id").asText())
                .put("body_hash", template.path("body_hash").asText())
        }
        return entry
    }

    /** [envelope]'s bundled templates as step entries: each pins nothing. */
    private fun templateEntries(envelope: JsonNode): List<JsonNode> =
        envelope.path("templates").map { template ->
            template.deepCopy<com.fasterxml.jackson.databind.node.ObjectNode>().also { it.putArray("pins") }
        }

    /** Each template [envelope] bundles, landed in [workspace] as a step of its OWN: `200`. */
    private fun landTemplates(
        workspace: String,
        envelope: JsonNode,
    ) {
        templateEntries(envelope).forEach { entry ->
            val (status, body) = pushBatch(batchOf(workspace, TEMPLATES, entry))
            withClue("template ${entry.path("id").asText()} must land as its own step: $body") { status shouldBe 200 }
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
        val (status, body) = restOn(target, "GET", "/api/v1/templates?name=$TEMPLATE", sessionFor(workspace))
        withClue("template must resolve in $workspace: $body") { status shouldBe 200 }
        body.path("data").path("id").asText() shouldBe TEMPLATE
    }

    companion object {
        const val H2_JDBC_URL = "jdbc:h2:mem:paramtransfer194e;DB_CLOSE_DELAY=-1"
        const val DATASOURCE = "transfer-e2e"
        const val PROMOTION_HEADER = "DP-Promotion-Key"

        /** Names unique forever — every run takes a fresh set (versioning §3.2). */
        val RUN: String = UUID.randomUUID().toString().substring(0, 8)
        val WS_SOURCE = "pt_src_$RUN"
        val WS_REST = "pt_rest_$RUN"
        val WS_C29 = "pt_c29_$RUN"
        val WS_PROMO = "pt_promo_$RUN"
        val WS_PROMO2 = "pt_promo2_$RUN"
        val TEMPLATE = "pt$RUN/states_of_country.sql"
        val TEMPLATE_2 = "pt$RUN/states_of_country_2.sql"
        val SET_NAME = "pt$RUN/acme/region_filters"
        val SET_NAME_2 = "pt$RUN/acme/region_filters_2"

        /** #523 Order 8's REAL refusing fixture: a released set pinning a released template never sent to the receiver. */
        val TEMPLATE_NEVER_SENT = "pt$RUN/states_never_sent.sql"
        val SET_NAME_NEVER_SENT = "pt$RUN/acme/region_filters_never_sent"
        const val TEMPLATES = "templates"
        const val PARAMETER_SETS = "parameter_sets"

        /** Every arm a level-1 step writes, each present even when empty (#523 §A). */
        val STEP_ARMS = listOf(TEMPLATES, PARAMETER_SETS, "pipelines", "endpoints", "visualizations", "dashboards")

        /** The pinned selector — the cascade E2E's shape: value, display_value, is_default, a bind. */
        const val SELECT_BODY =
            "SELECT state_code AS \"value\", state_name AS \"display_value\", FALSE AS \"is_default\"" +
                " FROM dim_state WHERE country_code IN (:country) ORDER BY state_name"
        val SET_DOCUMENT: String =
            """
            {
              "name": "$SET_NAME",
              "display_name": "Region filters",
              "description": "transfer round trip",
              "parameters": [
                {
                  "name": "country", "label": "Country", "type": "STRING", "kind": "SELECT",
                  "cardinality": "MULTI", "required": true,
                  "source": {"constants": [{"value": "US", "display_value": "United States"}]}
                },
                {
                  "name": "state", "label": "State", "type": "STRING", "kind": "SELECT", "required": true,
                  "source": {"template": {"id": "$TEMPLATE", "version": 1}, "datasource": "$DATASOURCE"},
                  "depends_on": ["country"]
                }
              ]
            }
            """.trimIndent()

        /** No pins, no datasource: what the promotion receive can validate inside its own transaction. */
        val CONSTANTS_SET_NAME = "pt$RUN/acme/constant_filters"
        val CONSTANTS_SET_DOCUMENT: String =
            """
            {
              "name": "$CONSTANTS_SET_NAME",
              "display_name": "Constant filters",
              "description": "promotion receive walk",
              "parameters": [
                {
                  "name": "region", "label": "Region", "type": "STRING", "kind": "SELECT",
                  "cardinality": "SINGLE", "required": true,
                  "source": {"constants": [{"value": "EMEA", "display_value": "EMEA", "is_default": true}]}
                }
              ]
            }
            """.trimIndent()

        /** A second template-backed pair — the validation-refusal case's first (valid) entry. */
        val SET_DOCUMENT_2: String =
            """
            {
              "name": "$SET_NAME_2",
              "display_name": "Region filters two",
              "description": "promotion receive walk, template-backed",
              "parameters": [
                {
                  "name": "country", "label": "Country", "type": "STRING", "kind": "SELECT",
                  "cardinality": "MULTI", "required": true,
                  "source": {"constants": [{"value": "US", "display_value": "United States"}]}
                },
                {
                  "name": "state", "label": "State", "type": "STRING", "kind": "SELECT", "required": true,
                  "source": {"template": {"id": "$TEMPLATE_2", "version": 1}, "datasource": "$DATASOURCE"},
                  "depends_on": ["country"]
                }
              ]
            }
            """.trimIndent()

        /** A fresh empty database per deployment — ids are global, so a kept id lands only once per database. */
        private val sourceDb = SharedE2e.scratchDatabase("param_transfer_194e_src")
        private val restDb = SharedE2e.scratchDatabase("param_transfer_194e_rest")
        private val promoDb = SharedE2e.scratchDatabase("param_transfer_194e_promo")

        private val sourceJdbc = ScratchJdbc(sourceDb.jdbcUrl, sourceDb.username, sourceDb.password)

        private val JWT_SECRET: String = E2eSession.newSecret()
        private val ADMIN_USER_ID: String = UUID.randomUUID().toString()
        private const val ADMIN_EMAIL = "e2e-194e@datapipelines.test"

        /** The deprecated pre-shared promotion credential — the receiver acts as the System actor. */
        private val SERVER_KEY: String = "dpk-transfer-e2e-server-${UUID.randomUUID()}"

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
                        "--datapipelines.env=pt-rest-target",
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
                        "--datapipelines.env=pt-receiver",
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
                    VALUES ('$ADMIN_USER_ID', '$ADMIN_EMAIL', 'E2E 194e', 'test', 'e2e-194e-sub', TRUE, TRUE)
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

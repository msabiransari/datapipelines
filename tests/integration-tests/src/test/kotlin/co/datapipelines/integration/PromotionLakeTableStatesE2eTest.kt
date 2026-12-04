package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.integration.E2eSession.asSession
import co.datapipelines.integration.LakeReferenceIndexE2eTest.ScratchJdbc
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.withClue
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
import java.io.ByteArrayInputStream
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * #792 — the lake question between two real deployments, each on its own scratch database, booted as
 * `LakeReferenceIndexE2eTest` boots them: this class's context is the AUTHORING source, a hand-booted RECEIVER (authoring
 * off, the configured promotion key, the byte cap at its minimum so over-cap bodies stay small) answers. The source's
 * target is a test-only [Forwarder] in front of the receiver: it passes every request and answer through unchanged,
 * counts requests by path, and has ONE switch — what it does to the inventory answer's `lake_table_states` (`pass`,
 * `absent`, `null`, `false`), put back to `pass` in a `finally`. (#523's `PromotionRecordingRelay` is shared test code
 * outside this lane's fence and has no switch that rewrites an inventory; this forwarder is built on its mould.)
 *
 * Every assertion about what a deployment holds reads its DATABASE: the fingerprint is `LakeReferenceIndexE2eTest`'s (per
 * content table, the row count and an md5 over the rows under collation `C`), the audit baseline the count of
 * `auth.promotion.accepted` rows. `api_keys` is in neither: a stored key's usage stamp moves by design and is reported
 * apart, through the projection `last_used_at, last_used_ip IS NOT NULL, last_used_user_agent IS NOT NULL` only.
 *
 * The target's registry: `lk_one_<run>` (LAKE, ONE namespace, `north.events`), `lk_two_<run>` (LAKE, TWO namespaces,
 * `north.events` and `south.other`), and the non-lake `pg_<run>` (H2) the workspace sees.
 */
@ExtendWith(SpringExtension::class)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
@SpringBootTest(
    classes = [DatapipelinesApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
)
@Suppress("LargeClass") // one two-deployment walk over one fixture; a split would boot both servers per piece
class PromotionLakeTableStatesE2eTest {
    @LocalServerPort
    private var port: Int = 0

    @Autowired
    private lateinit var context: ApplicationContext

    private val mapper = ObjectMapper()
    private val httpClient: HttpClient = HttpClient.newHttpClient()

    @Test
    @Order(1)
    fun `case 1 - the layers before the route answer in order - the nine real ordering controls`() {
        val cap = checkNotNull(receiver?.environment?.getProperty(MAX_BYTES_KEY)).toLong()
        println("event=792.e2e_byte_cap bytes=$cap")
        val overCap = overCapBody(cap)
        val notJson = "this is not json".toByteArray()
        val literal = LITERAL_REQUEST.replace("\"acme\"", "\"$WORKSPACE\"").toByteArray()

        val outcomes =
            listOf(
                Control("C1", ask(overCap, key = null), 413, "request.body_too_large"),
                Control("C2", ask(overCap, key = null, chunked = true), 401, "auth.promotion.key_invalid"),
                Control("C3", ask(overCap, chunked = true), 413, "request.body_too_large"),
                Control("C4", ask(notJson, key = "not-the-key"), 401, "auth.promotion.key_invalid"),
                Control("C5", ask(literal, type = "text/plain"), 400, "pipeline.validation.schema_version_unsupported"),
                Control("C6", ask(notJson), 400, "pipeline.validation.schema_version_unsupported"),
                Control("C7", ask(ByteArray(0)), 400, "pipeline.validation.schema_version_unsupported"),
                Control("C8", ask(literal, type = "application/vnd.dp+json"), 200, null),
                Control("C9", ask(rowsBody("zz_unknown_$RUN", listOf(row(lkOne, null, "north", "events"))).toByteArray()), 404, NOT_FOUND),
            )

        outcomes.forEach { control ->
            println("event=792.e2e_control id=${control.id} status=${control.answer.first} code=${codeOf(control.answer.second)}")
            withClue("${control.id}: ${control.answer.second}") {
                control.answer.first shouldBe control.status
                codeOf(control.answer.second) shouldBe control.code
            }
        }
        listOf("C5", "C6", "C7").forEach { id ->
            outcomes
                .single { it.id == id }
                .answer.second
                .path("error")
                .path("details")
                .path("reason")
                .asText() shouldBe "malformed_json"
        }
        outcomes
            .single { it.id == "C8" }
            .answer.second
            .path("data")
            .path("rows")
            .size() shouldBe NINE
        val pushPlain = ask(literal, type = "text/plain", path = PUSH_PATH)
        println("event=792.e2e_push_text_plain status=${pushPlain.first} body=${pushPlain.second}")
        withClue("outer 4 is what the push route answers to the same request") {
            pushPlain.first shouldBe outcomes.single { it.id == "C5" }.answer.first
            codeOf(pushPlain.second) shouldBe "pipeline.validation.schema_version_unsupported"
        }
    }

    @Test
    @Order(2)
    fun `case 2 - the four states on the real route, ten times unchanged, and the same with a stored server key`() {
        val asked =
            rowsBody(
                WORKSPACE,
                listOf(
                    row(lkOne, null, "north", "events"),
                    row(lkOne, null, "north", "missing"),
                    row(lkTwo, null, null, "events"),
                    row(pg, null, "public", "users"),
                ),
            )
        val before = receiverFingerprint()
        val baseline = acceptedCount()

        val firstStart = System.nanoTime()
        val first = ask(asked.toByteArray())
        val firstNanos = System.nanoTime() - firstStart

        withClue("the four states: ${first.second}") {
            first.first shouldBe 200
            val rows = first.second.path("data").path("rows")
            rows.map { it.path("state").asText() } shouldBe listOf("available", "absent", "unresolved", "not_checked")
            rows.path(0).path("resolved") shouldBe mapper.readTree("""{"namespace":["north"],"table":"events"}""")
            first.second
                .path("data")
                .path("rows")
                .path(2)
                .has("resolved") shouldBe false
        }
        val secondStart = System.nanoTime()
        ask(asked.toByteArray()).second shouldBe first.second
        val secondNanos = System.nanoTime() - secondStart
        // B1: the receiver's FIRST question with a lake row (the first to need the engine's facts) and the one after it.
        println("event=792.b1 first_question_nanos=$firstNanos second_question_nanos=$secondNanos rows=4")
        repeat(TEN - 1) { ask(asked.toByteArray()).second shouldBe first.second }
        receiverFingerprint() shouldBe before
        acceptedCount() shouldBe baseline

        val stored = mintServerKey("792 stored")
        val again = ask(asked.toByteArray(), key = stored.second)

        again.second shouldBe first.second
        receiverFingerprint() shouldBe before
        acceptedCount() shouldBe baseline
        val usage =
            receiverJdbc.row(
                "SELECT last_used_at::text AS last_used_at, (last_used_ip IS NOT NULL)::text AS has_ip, " +
                    "(last_used_user_agent IS NOT NULL)::text AS has_agent FROM api_keys WHERE id = '${stored.first}'",
            )
        println(
            "event=792.e2e_stored_key_usage key=792-stored last_used_at=${usage["last_used_at"]} has_ip=${usage["has_ip"]} " +
                "has_agent=${usage["has_agent"]}",
        )
    }

    @Test
    @Order(3)
    fun `case 3 - the privacy pair - the same bytes before and after another workspace holds the name, byte for byte`() {
        val shadow = "lk_shadow_$RUN"
        val bytes = rowsBody(WORKSPACE, listOf(row(shadow, null, "north", "events"))).toByteArray()

        val nowhere = askRaw(bytes)
        registerLakeDatasourceOn(receiverPort, shadow, session = OTHER_SESSION)
        registerTableOn(receiverPort, shadow, "north", "events", session = OTHER_SESSION)
        val elsewhere = askRaw(bytes)
        val control = ask(rowsBody(OTHER_WORKSPACE, listOf(row(shadow, null, "north", "events"))).toByteArray())

        println("event=792.e2e_privacy_pair body=$nowhere")
        nowhere.first shouldBe 200
        elsewhere.first shouldBe 200
        withClue("the two bodies are equal byte for byte") { elsewhere.second shouldBe nowhere.second }
        mapper.readTree(nowhere.second).path("data").path("rows").path(0).let {
            it.path("state").asText() shouldBe "absent"
            it.has("resolved") shouldBe false
        }
        withClue("the control: the other workspace really holds the table: ${control.second}") {
            control.second
                .path("data")
                .path("rows")
                .path(0)
                .path("state")
                .asText() shouldBe "available"
        }
    }

    @Test
    @Order(4)
    fun `case 4 - THE ACCEPTANCE - the press is refused before the first push, and the receiver's own check names the same table`() {
        val pipeline = releasedReader("acc", "north.missing")
        promoteTemplatesFirst(templateOf("acc"))
        val before = receiverFingerprint()
        val baseline = acceptedCount()

        val refusal = refusalOf { promoteThroughSender(pipelines = listOf(pipeline)) }

        withClue("the refusal: $refusal") {
            refusal.first shouldBe LAKE_UNAVAILABLE
            refusal.second.path("total").asInt() shouldBe 1
            val offender = refusal.second.path("offenders").path(0)
            offender.path("details").path("table").asText() shouldBe "north.missing"
            offender.path("details").path("state").asText() shouldBe "absent"
        }
        receiverFingerprint() shouldBe before
        acceptedCount() shouldBe baseline
        receiverVersions(pipeline) shouldBe 0

        val (status, body) = pushStep(pipelineStep(pipeline))

        withClue("the receiver's own refusal: $body") {
            status shouldBe 409
            body.path("error").path("code").asText() shouldBe LAKE_UNAVAILABLE
            val unavailable = body.path("error").path("details").path("unavailable")
            unavailable.size() shouldBe 1
            unavailable.path(0).path("table").asText() shouldBe "north.missing"
            unavailable.path(0).path("state").asText() shouldBe "absent"
        }
        receiverFingerprint() shouldBe before
        acceptedCount() shouldBe baseline
    }

    @Test
    @Order(5)
    fun `case 5 - the target registers the table - the same press completes and one accepted row is added`() {
        val pipeline = readerName("acc")
        registerTableOn(receiverPort, lkOne, "north", "missing")
        val baseline = acceptedCount()

        val tree = mapper.valueToTree<JsonNode>(promoteThroughSender(pipelines = listOf(pipeline)))

        withClue("the press: $tree") { tree.path("state").asText() shouldBe "completed" }
        receiverVersions(pipeline) shouldBe 1
        awaitAccepted(baseline + 1) shouldBe baseline + 1
    }

    /**
     * Case 6 — AN OLDER TARGET KEEPS WHAT LANDED (record A27; #791). Per variant of the forwarder's switch, a child `c_k`
     * that reads no lake table and a parent `p_k` that runs it and reads `north.gone_<k>` (not registered on the target);
     * the parent's template is landed first by a press of its own. The press ticks `p_k` alone: ZERO questions, the run
     * has two steps — `c_k` applied, `p_k` stopped by the receiver's own refusal naming the table `absent` — and the
     * target's DATABASE holds `c_k`'s release, one accepted row more, and no version of `p_k`. The control, a fourth pair
     * with the switch at `pass`: ONE question, refused before any push, the target holds neither pipeline.
     */
    @Test
    @Order(6)
    fun `case 6 - an older target is not asked - the receiver refuses the parent and the child it landed stays`() {
        listOf("absent", "null", "false").forEach { variant ->
            withClue("variant $variant") {
                val (child, parent) = pair(variant)
                val baseline = acceptedCount()
                val questions = forwarder.count(QUESTION_PATH)
                forwarder.mode = variant
                val tree =
                    try {
                        mapper.valueToTree<JsonNode>(promoteThroughSender(pipelines = listOf(parent)))
                    } finally {
                        forwarder.mode = "pass"
                    }

                withClue("the run: $tree") {
                    forwarder.count(QUESTION_PATH) shouldBe questions
                    tree.path("planned_steps").asInt() shouldBe 2
                    tree.path("applied").map {
                        it
                            .path("objects")
                            .path(0)
                            .path("name")
                            .asText()
                    } shouldBe listOf(child)
                    val stopped = tree.path("stopped")
                    stopped
                        .path("objects")
                        .path(0)
                        .path("name")
                        .asText() shouldBe parent
                    stopped.path("refusal").path("code").asText() shouldBe LAKE_UNAVAILABLE
                    val row =
                        stopped
                            .path("refusal")
                            .path("details")
                            .path("unavailable")
                            .path(0)
                    row.path("table").asText() shouldBe "north.gone_$variant"
                    row.path("state").asText() shouldBe "absent"
                }
                receiverVersions(child) shouldBe 1
                awaitAccepted(baseline + 1) shouldBe baseline + 1
                receiverVersions(parent) shouldBe 0
            }
        }

        val (child, parent) = pair("pass")
        val questions = forwarder.count(QUESTION_PATH)
        val pushes = forwarder.count(PUSH_PATH)
        val refusal = refusalOf { promoteThroughSender(pipelines = listOf(parent)) }
        withClue("the control: $refusal") {
            refusal.first shouldBe LAKE_UNAVAILABLE
            forwarder.count(QUESTION_PATH) shouldBe questions + 1
            forwarder.count(PUSH_PATH) shouldBe pushes
            receiverVersions(child) shouldBe 0
            receiverVersions(parent) shouldBe 0
        }
    }

    // ---- the question on the wire

    private class Control(
        val id: String,
        val answer: Pair<Int, JsonNode>,
        val status: Int,
        val code: String?,
    )

    /** POSTs [body] to the receiver's [path] with [type] and the configured key unless [key] says otherwise; chunked when asked. */
    private fun ask(
        body: ByteArray,
        key: String? = SERVER_KEY,
        type: String = "application/json",
        chunked: Boolean = false,
        path: String = QUESTION_PATH,
    ): Pair<Int, JsonNode> {
        val (status, text) = send(body, key, type, chunked, path)
        return status to (if (text.isBlank()) mapper.createObjectNode() else mapper.readTree(text))
    }

    /** As [ask], the body's bytes as text (the privacy pair compares them byte for byte). */
    private fun askRaw(body: ByteArray): Pair<Int, String> = send(body, SERVER_KEY, "application/json", false, QUESTION_PATH)

    private fun send(
        body: ByteArray,
        key: String?,
        type: String,
        chunked: Boolean,
        path: String,
    ): Pair<Int, String> {
        val publisher =
            if (chunked) {
                HttpRequest.BodyPublishers.ofInputStream { ByteArrayInputStream(body) }
            } else {
                HttpRequest.BodyPublishers.ofByteArray(body)
            }
        val builder =
            HttpRequest
                .newBuilder(URI.create("http://localhost:$receiverPort$path"))
                .header("Content-Type", type)
                .header("DP-Correlation-Id", CORRELATION_ID)
                .POST(publisher)
        if (key != null) builder.header(PROMOTION_HEADER, key)
        val response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        return response.statusCode() to response.body()
    }

    private fun codeOf(body: JsonNode): String? =
        body
            .path("error")
            .path("code")
            .takeIf { it.isTextual }
            ?.asText()

    /** A question body for [workspace] with [rows]. */
    private fun rowsBody(
        workspace: String,
        rows: List<Map<String, Any?>>,
    ): String = mapper.writeValueAsString(mapOf("workspace" to workspace, "rows" to rows))

    private fun row(
        datasource: String,
        catalog: String?,
        schema: String?,
        table: String,
    ): Map<String, Any?> = mapOf("datasource" to datasource, "written" to mapOf("catalog" to catalog, "schema" to schema, "table" to table))

    /** VALID JSON from its first byte to its last, larger than [cap]: `{"workspace":…,"rows":[` valid rows `]}`. */
    private fun overCapBody(cap: Long): ByteArray {
        val rows = StringBuilder()
        var n = 0
        while (rows.length <= cap) {
            if (n > 0) rows.append(',')
            rows.append(mapper.writeValueAsString(row(lkOne, null, "north", "t$n")))
            n++
        }
        return """{"workspace":"$WORKSPACE","rows":[$rows]}""".toByteArray()
    }

    // ---- the fixtures

    /** Mints a `server` key named [name] on the receiver; its id and plaintext (the plaintext is never printed). */
    private fun mintServerKey(name: String): Pair<String, String> =
        given()
            .port(receiverPort)
            .contentType(ContentType.JSON)
            .asSession(SESSION)
            .body("""{"name": "$name", "kind": "server"}""")
            .`when`()
            .post("/api/v1/auth/api-keys")
            .then()
            .statusCode(201)
            .extract()
            .jsonPath()
            .let { it.getString("data.id") to it.getString("data.key") }

    private fun templateOf(tag: String): String = "lk$RUN/792${tag}_read.sql"

    private fun readerName(tag: String): String = "lk$RUN/lake/792${tag}_read"

    /** A RELEASED pipeline of one node `read` reading [table] through `lk_one`; its pinned template released first. */
    private fun releasedReader(
        tag: String,
        table: String,
    ): String {
        createTemplate(templateOf(tag), "SELECT id FROM $table")
        releaseTemplate(templateOf(tag))
        val name = readerName(tag)
        val (id, hash) = createPipeline(name, listOf(dqlNode("read", templateOf(tag))))
        release(id, hash)
        return name
    }

    /**
     * Case 6's pair for [variant]: the child `c_<variant>` (a calculator, no lake table) and the parent `p_<variant>` that
     * runs it at version 1 and reads `north.gone_<variant>` through `lk_one`; the parent's template landed first.
     */
    private fun pair(variant: String): Pair<String, String> {
        val child = "lk$RUN/older/c_$variant"
        val (childId, childHash) = createPipeline(child, listOf(CALCULATOR))
        release(childId, childHash)
        val template = "lk$RUN/older/p_$variant.sql"
        createTemplate(template, "SELECT id FROM north.gone_$variant")
        releaseTemplate(template)
        promoteTemplatesFirst(template)
        val parent = "lk$RUN/older/p_$variant"
        val runChild =
            mapOf(
                "id" to "run_child",
                "description" to "run the child",
                "type" to "PIPELINE",
                "pipeline" to mapOf("name" to child, "version" to 1),
                "depends_on" to emptyList<String>(),
            )
        val (parentId, parentHash) = createPipeline(parent, listOf(dqlNode("read", template), runChild))
        release(parentId, parentHash)
        return child to parent
    }

    /** #523 §H: the [templates] are promoted first by a press of their own through the real sender, which must complete. */
    private fun promoteTemplatesFirst(vararg templates: String) {
        val tree = mapper.valueToTree<JsonNode>(promoteThroughSender(templates = templates.toList()))
        withClue("the templates' own press: $tree") { tree.path("state").asText() shouldBe "completed" }
    }

    /** The SENDER's own `promote` on this context's bean, as the administrator (`LakeReferenceIndexE2eTest`'s way). */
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

    /** The code and the `details` of the refusal [press] threw (read by reflection: this module sees only `app`). */
    private fun refusalOf(press: () -> Unit): Pair<String, JsonNode> {
        val thrown = withClue("the press is refused before any push") { runCatching(press).exceptionOrNull().shouldNotBeNull() }
        val code = thrown.javaClass.getMethod("getCode").invoke(thrown) as String
        return code to mapper.valueToTree(thrown.javaClass.getMethod("getDetails").invoke(thrown))
    }

    private fun receiverVersions(name: String): Int =
        receiverJdbc
            .scalar("SELECT count(*)::text FROM pipeline_versions v JOIN pipelines p ON p.id = v.pipeline_id WHERE p.name = '$name'")
            .toInt()

    private fun acceptedCount(): Long =
        receiverJdbc.scalar("SELECT count(*)::text FROM audit_log WHERE event = 'auth.promotion.accepted'").toLong()

    /** The accepted count once it reaches [expected] (audit rows may land after the reply), or as it is after the wait. */
    private fun awaitAccepted(expected: Long): Long {
        val deadline =
            System.nanoTime() +
                java.time.Duration
                    .ofSeconds(AUDIT_WAIT_SECONDS)
                    .toNanos()
        while (true) {
            val count = acceptedCount()
            if (count >= expected || System.nanoTime() >= deadline) return count
            Thread.sleep(AUDIT_POLL_MILLIS)
        }
    }

    /** Every content table a step could write, hashed row by row (byte order, so two reads compare exactly). */
    private fun receiverFingerprint(): Map<String, String> =
        CONTENT_TABLES.associateWith { table ->
            receiverJdbc.scalar(
                "SELECT count(*) || ':' || coalesce(md5(string_agg(t::text, '|' ORDER BY t::text COLLATE \"C\")), '') FROM $table t",
            )
        }

    private fun rest(
        method: String,
        path: String,
        body: String? = null,
        target: Int = port,
        session: String = SESSION,
    ): Pair<Int, JsonNode> {
        var request = given().port(target).contentType(ContentType.JSON).asSession(session)
        if (body != null) request = request.body(body)
        val sent = request.`when`()
        val response = (if (method == "POST") sent.post(path) else sent.get(path)).then().extract()
        val text = response.asString()
        return response.statusCode() to (if (text.isBlank()) mapper.createObjectNode() else mapper.readTree(text))
    }

    private fun registerLakeDatasourceOn(
        target: Int,
        name: String,
        session: String = SESSION,
    ) {
        val (status, body) =
            rest(
                "POST",
                "/api/v1/datasources",
                """{"name": "$name", "display_name": "792 lake", "dialect": "LAKE",
                   "jdbc_url": "jdbc:duckdb::memory:", "credential": {"kind": "none"}}""",
                target = target,
                session = session,
            )
        withClue("the lake datasource $name must register: $body") { status shouldBe 201 }
    }

    private fun registerTableOn(
        target: Int,
        datasource: String,
        namespace: String,
        table: String,
        session: String = SESSION,
    ) {
        val (status, body) =
            rest(
                "POST",
                "/api/v1/datasources/$datasource/tables",
                """{"namespace": ["$namespace"], "name": "$table", "format": "parquet", """ +
                    """"location": "file://${eventsParquet.toAbsolutePath()}"}""",
                target = target,
                session = session,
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
                """{"id": "$id", "dialect": "LAKE", "display_name": "792 lake read", "description": "lake question E2E",
                   "imports": [], "body": ${mapper.writeValueAsString(body)}}""",
            )
        withClue("template $id must create: $created") { status shouldBe 201 }
    }

    private fun releaseTemplate(id: String) {
        val (_, read) = rest("GET", "/api/v1/templates?name=$id")
        val response =
            given()
                .port(port)
                .contentType(ContentType.JSON)
                .asSession(SESSION)
                .header("If-Match", read.path("data").path("body_hash").asText())
                .body(mapper.writeValueAsString(mapOf("name" to id)))
                .`when`()
                .post("/api/v1/templates/release")
                .then()
                .extract()
        withClue("release $id: ${response.asString()}") { response.statusCode() shouldBe 200 }
    }

    /** A DRAFT pipeline of [nodes] (the last DQL node answers the caller); its id and draft body hash. */
    private fun createPipeline(
        name: String,
        nodes: List<Map<String, Any?>>,
    ): Pair<String, String> {
        val (status, created) =
            rest("POST", "/api/v1/pipelines", mapper.writeValueAsString(mapOf("schema_version" to 1, "name" to name, "nodes" to nodes)))
        withClue("pipeline $name must create: $created") { status shouldBe 201 }
        val data = created.path("data")
        return data.path("id").asText() to data.path("draft").path("body_hash").asText()
    }

    private fun dqlNode(
        id: String,
        template: String,
    ): Map<String, Any?> =
        mapOf(
            "id" to id,
            "description" to "read a lake table",
            "type" to "DQL",
            "source" to lkOne,
            "template" to mapOf("id" to template, "version" to 1),
            "output" to mapOf("target" to "caller"),
            "depends_on" to emptyList<String>(),
        )

    private fun release(
        id: String,
        hash: String,
    ) {
        val response =
            given()
                .port(port)
                .asSession(SESSION)
                .header("If-Match", hash)
                .`when`()
                .post("/api/v1/pipelines/$id/release")
                .then()
                .extract()
        withClue("release $id: ${response.asString()}") { response.statusCode() shouldBe 200 }
    }

    private fun pipelineId(name: String): String = sourceJdbc.scalar("SELECT id::text FROM pipelines WHERE name = '$name'")

    /** The step the runner would send for [name] (`LakeReferenceIndexE2eTest.pipelineStep`'s way): the export, one pin per template. */
    private fun pipelineStep(name: String): ObjectNode {
        val (status, body) = rest("GET", "/api/v1/pipelines/${pipelineId(name)}/export")
        withClue("the export must answer: $body") { status shouldBe 200 }
        val exported = body.path("data")
        val pins = mapper.createArrayNode()
        exported.path("templates").forEach { template ->
            pins
                .addObject()
                .put("family", "template")
                .put("key", template.path("id").asText())
                .put("version", template.path("version").asInt())
                .put("id", template.path("id").asText())
                .put("body_hash", template.path("body_hash").asText())
        }
        val entry = exported.path("pipeline").deepCopy<ObjectNode>()
        listOf("status", "owner", "created_at", "updated_at", "current_version", "draft").forEach { entry.remove(it) }
        entry.set<JsonNode>("pins", pins)
        val step =
            mapper
                .createObjectNode()
                .put("source_env", "lk-src")
                .put("key_fingerprint", "e2e-fingerprint")
                .put("workspace", WORKSPACE)
                .put("run_id", UUID.randomUUID().toString())
        STEP_ARMS.forEach { step.putArray(it) }
        (step.get("pipelines") as ArrayNode).add(entry)
        return step
    }

    private fun pushStep(body: JsonNode): Pair<Int, JsonNode> {
        val (status, text) = send(mapper.writeValueAsBytes(body), SERVER_KEY, "application/json", false, PUSH_PATH)
        return status to mapper.readTree(text)
    }

    /** The test-only forwarder in front of the receiver: everything through unchanged, counted by path; one switch. */
    class Forwarder(
        private val target: () -> Int,
    ) {
        private val counts = ConcurrentHashMap<String, AtomicInteger>()
        private val client: HttpClient = HttpClient.newHttpClient()
        private val json = ObjectMapper()

        /** What the inventory answer's `lake_table_states` becomes: `pass`, `absent`, `null` or `false`. */
        @Volatile var mode: String = "pass"

        val server: HttpServer =
            HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                executor = Executors.newCachedThreadPool()
                createContext("/") { exchange -> forward(exchange) }
                start()
            }

        fun count(path: String): Int = counts[path]?.get() ?: 0

        private fun forward(exchange: HttpExchange) {
            val path = exchange.requestURI.path
            counts.computeIfAbsent(path) { AtomicInteger() }.incrementAndGet()
            val body = exchange.requestBody.use { it.readAllBytes() }
            val builder = HttpRequest.newBuilder(URI.create("http://localhost:${target()}${exchange.requestURI}"))
            FORWARDED.forEach { name -> exchange.requestHeaders.getFirst(name)?.let { builder.header(name, it) } }
            builder.method(
                exchange.requestMethod,
                if (body.isEmpty()) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofByteArray(body),
            )
            val response = client.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray())
            val answer = if (path == INVENTORY_PATH && response.statusCode() == 200) rewrite(response.body()) else response.body()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(response.statusCode(), if (answer.isEmpty()) -1 else answer.size.toLong())
            exchange.responseBody.use { it.write(answer) }
        }

        private fun rewrite(bytes: ByteArray): ByteArray {
            if (mode == "pass") return bytes
            val tree = json.readTree(bytes)
            val data = tree.path("data") as ObjectNode
            when (mode) {
                "absent" -> data.remove(MEMBER)
                "null" -> data.putNull(MEMBER)
                else -> data.put(MEMBER, false)
            }
            return json.writeValueAsBytes(tree)
        }
    }

    companion object {
        private const val PROMOTION_HEADER = "DP-Promotion-Key"
        private const val QUESTION_PATH = "/api/v1/promotion/lake-table-states"
        private const val PUSH_PATH = "/api/v1/promotion/push"
        private const val INVENTORY_PATH = "/api/v1/promotion/inventory"
        private const val MEMBER = "lake_table_states"
        private const val LAKE_UNAVAILABLE = "pipeline.promotion.lake_table_unavailable"
        private const val NOT_FOUND = "workspace.not_found"
        private const val MAX_BYTES_KEY = "datapipelines.web.max-request-bytes"
        private const val MIN_BYTE_CAP = 65_536
        private const val CORRELATION_ID = "79200e2e-0000-4000-8000-000000000001"
        private const val NINE = 9
        private const val TEN = 10
        private const val FAMILY_LISTS = 6
        private const val AUDIT_WAIT_SECONDS = 10L
        private const val AUDIT_POLL_MILLIS = 100L
        private val FORWARDED = listOf(PROMOTION_HEADER, "Content-Type", "DP-Correlation-Id")
        private val STEP_ARMS = listOf("templates", "parameter_sets", "pipelines", "endpoints", "visualizations", "dashboards")

        private val RUN: String = UUID.randomUUID().toString().substring(0, 8)
        private val WORKSPACE = "lq_$RUN"
        private val OTHER_WORKSPACE = "lq_other_$RUN"
        private val WORKSPACE_ID: UUID = UUID.nameUUIDFromBytes(WORKSPACE.toByteArray(Charsets.UTF_8))
        private val lkOne = "lk_one_$RUN"
        private val lkTwo = "lk_two_$RUN"
        private val pg = "pg_$RUN"

        private val CALCULATOR: Map<String, Any?> =
            mapOf(
                "id" to "fq",
                "type" to "CALCULATOR",
                "kind" to "fiscal_quarter",
                "context_key" to "quarter",
                "inputs" to mapOf("date" to "2026-01-15", "fiscal_start" to "01-01"),
            )

        /** §A.2's literal request (its `workspace` is replaced by the fixture's in C5 and C8). */
        private val LITERAL_REQUEST =
            """
            { "workspace": "acme",
              "rows": [
                { "datasource": "lake_main", "written": { "catalog": null,      "schema": "NORTH", "table": "Events" } },
                { "datasource": "lake_main", "written": { "catalog": "lakecat", "schema": "north", "table": "trips" } },
                { "datasource": "lake_main", "written": { "catalog": null,      "schema": null,    "table": "orders" } },
                { "datasource": "lake_file", "written": { "catalog": null,      "schema": null,    "table": "trips" } },
                { "datasource": "lake_file", "written": { "catalog": "x",       "schema": "north", "table": "events" } },
                { "datasource": "lake_main", "written": { "catalog": null,      "schema": "information_schema", "table": "tables" } },
                { "datasource": "pg_ops",    "written": { "catalog": null,      "schema": "public", "table": "users" } },
                { "datasource": "lake_none", "written": { "catalog": null,      "schema": "north", "table": "events" } },
                { "datasource": "lake_file", "written": { "catalog": "x",       "schema": null,    "table": "events" } } ] }
            """.trimIndent()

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

        private val sourceDb = SharedE2e.scratchDatabase("lake_question_792_src")
        private val receiverDb = SharedE2e.scratchDatabase("lake_question_792_recv")
        private val sourceJdbc = ScratchJdbc(sourceDb.jdbcUrl, sourceDb.username, sourceDb.password)
        private val receiverJdbc = ScratchJdbc(receiverDb.jdbcUrl, receiverDb.username, receiverDb.password)

        private val JWT_SECRET: String = E2eSession.newSecret()
        private val ENCRYPTION_KEY: String = E2eSession.newSecret()
        private val ADMIN_USER_ID: String = UUID.randomUUID().toString()
        private const val ADMIN_EMAIL = "e2e-792@datapipelines.test"
        private val SESSION: String get() = E2eSession.jwt(JWT_SECRET, ADMIN_USER_ID, ADMIN_EMAIL, workspace = WORKSPACE)
        private val OTHER_SESSION: String get() = E2eSession.jwt(JWT_SECRET, ADMIN_USER_ID, ADMIN_EMAIL, workspace = OTHER_WORKSPACE)

        /** A fixture, deliberately self-describing: never a real secret, never printed. */
        private val SERVER_KEY: String = "dpk-792-e2e-server-${UUID.randomUUID()}"

        private var receiver: ConfigurableApplicationContext? = null
        private var receiverPort: Int = 0
        private lateinit var eventsParquet: Path
        private val forwarder by lazy { Forwarder { receiverPort } }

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
            registry.add("datapipelines.deployment.promotion.target.base-url") { "http://127.0.0.1:${forwarder.server.address.port}" }
            registry.add("datapipelines.deployment.promotion.target.server-key") { SERVER_KEY }
        }

        /** The receiver first (on its own database), then its registry; the source is up by the first case. */
        @BeforeAll
        @JvmStatic
        fun bootReceiver() {
            eventsParquet = Files.createTempDirectory("lake-792-it").resolve("events.parquet")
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
                    "--datapipelines.env=lq-receiver",
                    "--datapipelines.deployment.authoring-enabled=false",
                    "--datapipelines.deployment.promotion.server-key=$SERVER_KEY",
                    "--$MAX_BYTES_KEY=$MIN_BYTE_CAP",
                )
            receiver = context
            receiverPort = Integer.parseInt(checkNotNull(context.environment.getProperty("local.server.port")))
            seed(receiverJdbc, listOf(WORKSPACE, OTHER_WORKSPACE))
        }

        @AfterAll
        @JvmStatic
        fun closeAll() {
            receiver?.close()
            runCatching { forwarder.server.stop(0) }
        }

        /** The admin user and the [workspaces], under the same names and ids on both deployments. */
        fun seed(
            jdbc: ScratchJdbc,
            workspaces: List<String>,
        ) {
            jdbc.execute(
                "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) " +
                    "VALUES ('$ADMIN_USER_ID', '$ADMIN_EMAIL', 'E2E 792', 'test', 'e2e-792-sub', TRUE, TRUE) ON CONFLICT DO NOTHING",
            )
            workspaces.forEach { name ->
                val id = UUID.nameUUIDFromBytes(name.toByteArray(Charsets.UTF_8)).toString()
                jdbc.execute("INSERT INTO workspaces (id, name, display_name) VALUES ('$id', '$name', 'Lake 792') ON CONFLICT DO NOTHING")
                jdbc.execute(
                    "INSERT INTO workspace_members (workspace_id, user_id, role) VALUES ('$id', '$ADMIN_USER_ID', 'workspace_admin') " +
                        "ON CONFLICT DO NOTHING",
                )
            }
        }

        private val fixtureReady = AtomicBoolean(false)
    }

    /** Once per class, when the source is up: its auth rows, and both registries (the source's `lk_one` holds nothing). */
    @BeforeEach
    fun fixture() {
        if (!fixtureReady.compareAndSet(false, true)) return
        seed(sourceJdbc, listOf(WORKSPACE))
        registerLakeDatasourceOn(port, lkOne)
        registerLakeDatasourceOn(receiverPort, lkOne)
        registerTableOn(receiverPort, lkOne, "north", "events")
        registerLakeDatasourceOn(receiverPort, lkTwo)
        registerTableOn(receiverPort, lkTwo, "north", "events")
        registerTableOn(receiverPort, lkTwo, "south", "other")
        val (status, body) =
            rest(
                "POST",
                "/api/v1/datasources",
                """{"name": "$pg", "display_name": "792 not lake", "dialect": "H2",
                   "jdbc_url": "jdbc:h2:mem:lq_$RUN;DB_CLOSE_DELAY=-1;MODE=PostgreSQL", "username": "sa", "password": "sa"}""",
                target = receiverPort,
            )
        withClue("the non-lake datasource must register: $body") { status shouldBe 201 }
        receiverPort shouldNotBe 0
    }
}

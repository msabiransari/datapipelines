package co.datapipelines.integration

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import co.datapipelines.DatapipelinesApplication
import co.datapipelines.integration.E2eSession.asSession
import co.datapipelines.logcapture.SnapshotListAppender
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.restassured.RestAssured
import io.restassured.http.ContentType
import io.restassured.response.Response
import io.restassured.specification.RequestSpecification
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import org.slf4j.LoggerFactory
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.net.URI
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * **#1135 r3 — what the request boundaries actually did, read at the fixture datasource (F1, F3, F4, F5, F7).**
 *
 * The scratch source sits behind a [PgWireObserver]: the datasource is registered with the relay's address, so every
 * statement the application sends it is read off the wire — independently of the evaluation history the engine writes.
 * Each zero below has a positive control the same observer sees.
 *
 * - **F1 / F5, the dashboard routes:** a reader board binds the end user's id as a `varchar` parameter; a missing header
 *   is `400 dashboard.end_user.missing`; a selection named `end_user_id` is `unknown_parameter` on both routes, on a
 *   board that pins no set too, with no statement and no refresh row.
 * - **F1 / F7, the standalone surfaces:** REST evaluate, the observed stream and the MCP tool refuse a reader set and an
 *   undecided set for every role that reaches them (the promoter keeps its denial), and the datasource sees no statement
 *   — not even the set's second, independent picker that reads nobody.
 * - **F1, the validate fact** on REST and MCP: true, false, and omitted beside validation errors.
 * - **F1, the preflight boundary:** an author edits a draft pin while a request is held after its preflight; the
 *   request renders the content it classified, and the next request sees the edit.
 * - **F5, stream order:** a reused evaluation id, then the stream cap, refuse before D4.
 * - **F3:** with spring-jdbc's binder at TRACE (shown active by a non-identity value), the identity never reaches a log
 *   line, the answer, the history; the datasource still receives it as a `varchar` bind.
 * - **F4:** the reserved control in an import bundle is refused before the bundle's templates land on a clean target.
 * - **F7:** a MULTI over the configured cap answers `too_many_values` with its fixed sentence, deterministically.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
    classes = [DatapipelinesApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "datapipelines.rate-limit.requests-per-second=100000",
        "datapipelines.rate-limit.requests-per-minute=1000000",
        "datapipelines.parameters.max-multi-bind-values=3",
        "datapipelines.sse.max-streams-per-user=1",
    ],
)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
@Suppress("LargeClass", "TooManyFunctions") // one walk over one fixture, as the sibling E2Es are
class PickerEndUserBoundaryE2eTest {
    @LocalServerPort
    private var port: Int = 0

    private val mapper = ObjectMapper()

    @AfterAll
    fun closeObserver() = observer.close()

    @Test
    @Order(1)
    fun `fixture - an observed source, the five roles and the keys, pickers, sets and boards`() {
        seedSource()
        seedPeople()
        seedKeys()
        registerDatasource()
        TEMPLATES.forEach { (id, body) -> createTemplate(id, body) }
        TEMPLATES.keys.forEach(::releaseTemplateBySql)
        createTemplate(DRAFT_TEMPLATE, BEFORE_EDIT)
        createPipelineAndViz()
        createSet(READER_SET, listOf(picker("child", MY_CHILDREN), picker("region", REGIONS)))
        createSet(PLAIN_SET, listOf(picker("region", REGIONS), picker("regions", REGIONS, multi = true)))
        createSet(LEGACY_SET, listOf(picker("region", REGIONS)))
        // #1135 r4 F3: `echo` binds the region alone, so the driver's protocol line for it is the capture's positive control.
        createSet(
            TRACE_SET,
            listOf(
                input("region"),
                picker("child", TRACE_FAILS, dependsOn = listOf("region")),
                picker("echo", ECHO_REGION, dependsOn = listOf("region")),
            ),
        )
        createSet(HOLD_SET, listOf(picker("held", HOLD_TEMPLATE)))
        createSet(DRAFT_SET, listOf(picker("draft", DRAFT_TEMPLATE)))
        listOf(READER_SET, PLAIN_SET, LEGACY_SET, TRACE_SET, HOLD_SET).forEach(::releaseSetBySql)
        // The undecided set: a stored version written before the name was reserved (no API can write it now).
        sql(
            "UPDATE parameter_set_versions SET body_json = jsonb_set(body_json, '{parameters}', body_json->'parameters' || " +
                "'[{\"name\":\"end_user_id\",\"label\":\"Old\",\"type\":\"STRING\",\"kind\":\"INPUT\"}]'::jsonb) " +
                "WHERE version = 1 AND parameter_set_id = ${setIdSql(LEGACY_SET)}",
        )
        seedBoard(READER_BOARD, READER_SET, 1)
        seedBoard(PLAIN_BOARD, PLAIN_SET, 1)
        seedBoard(TRACE_BOARD, TRACE_SET, 1)
        seedBoard(NOSET_BOARD, null, 1)
        seedBoard(UNRESOLVED_BOARD, PLAIN_SET, MISSING_VERSION)
        bindKey()
    }

    // ------------------------------------------------------------------------- F1: the dashboard routes, observed

    @Test
    @Order(2)
    fun `a reader board binds the end user's id as a varchar parameter - the observer sees both pickers run`() {
        val mark = observer.mark()
        val answer = send(PARAMETERS, READER_BOARD, keyed(), listOf("alice"))
        withClue(answer.asString().take(EXCERPT)) { answer.statusCode shouldBe 200 }
        optionsOf(answer, "child") shouldBe listOf("k-a1", "k-a2")
        val seen = selectorStatements(mark)
        val reader = seen.single { "FROM kids" in it.sql }
        reader.values shouldBe listOf("alice")
        reader.parameterTypes shouldBe listOf(PgWireObserver.VARCHAR_OID)
        seen.count { REGIONS_MARK in it.sql } shouldBe 1
    }

    @Test
    @Order(3)
    fun `validate's fact on REST and MCP - true, false, and omitted beside validation errors`() {
        mapOf(READER_BOARD to true, PLAIN_BOARD to false).forEach { (board, reads) ->
            val rest = session("author")().post("/api/v1/dashboards/$board/validate")
            withClue(rest.asString().take(EXCERPT)) {
                rest.statusCode shouldBe 200
                rest.jsonPath().getBoolean("data.reads_end_user") shouldBe reads
            }
            val mcp = mcpTool(MCP_AUTHOR, "dashboards_validate", mapOf("id" to board))
            withClue(mcp.toString().take(EXCERPT)) { mcp["reads_end_user"].asBoolean() shouldBe reads }
        }
        val rest = session("author")().post("/api/v1/dashboards/$UNRESOLVED_BOARD/validate")
        withClue(rest.asString().take(EXCERPT)) {
            rest.statusCode shouldBe 200
            rest.jsonPath().getBoolean("data.valid") shouldBe false
            mapper.readTree(rest.asString()).path("data").has("reads_end_user") shouldBe false
        }
        val mcp = mcpTool(MCP_AUTHOR, "dashboards_validate", mapOf("id" to UNRESOLVED_BOARD))
        withClue(mcp.toString().take(EXCERPT)) {
            mcp["valid"].asBoolean() shouldBe false
            (mcp["failures"].size() > 0) shouldBe true
            mcp.has("reads_end_user") shouldBe false
        }
    }

    @Test
    @Order(4)
    fun `a reader board without the header is 400 dashboard end_user missing on both routes - no statement`() {
        val mark = observer.mark()
        listOf(PARAMETERS, REFRESH).forEach { route ->
            val missing = send(route, READER_BOARD, keyed(), emptyList())
            withClue("$route ${missing.asString().take(EXCERPT)}") {
                missing.statusCode shouldBe 400
                missing.jsonPath().getString("error.code") shouldBe "dashboard.end_user.missing"
            }
        }
        observer.since(mark) shouldBe emptyList()
    }

    // ------------------------------------------------------------------------- F5: the reserved selection, both routes

    @Test
    @Order(5)
    fun `a selection named end_user_id is refused on both routes - with a set and without one, no statement, no refresh row`() {
        val cases = listOf(READER_BOARD to listOf("alice"), NOSET_BOARD to emptyList())
        cases.forEach { (board, header) ->
            listOf(PARAMETERS, REFRESH).forEach { route ->
                val mark = observer.mark()
                val refreshes = count("SELECT COUNT(*) FROM dashboard_refreshes WHERE dashboard_id = '$board'")
                val refused = send(route, board, keyed(), header, selections = """{"end_user_id":"bob"}""")
                withClue("$board $route ${refused.asString().take(EXCERPT)}") {
                    refused.statusCode shouldBe 400
                    refused.jsonPath().getString("error.code") shouldBe "parameter.evaluate.unknown_parameter"
                    refused.jsonPath().getList<String>("error.details.unknown") shouldBe listOf("end_user_id")
                }
                withClue("$board $route: the datasource saw nothing") { observer.since(mark) shouldBe emptyList() }
                count("SELECT COUNT(*) FROM dashboard_refreshes WHERE dashboard_id = '$board'") shouldBe refreshes
            }
        }
        // Control: the same no-set board's refresh without the key runs its card on the observed source.
        val mark = observer.mark()
        val run = send(REFRESH, NOSET_BOARD, keyed(), emptyList())
        withClue(run.asString().take(EXCERPT)) { run.asString() shouldContain "event:refresh_completed" }
        observer.since(mark).count { CARD_MARK in it.sql } shouldBe 1
    }

    // ------------------------------------------------------------------------- F1 / F7: the standalone surfaces

    @Test
    @Order(6)
    fun `the three standalone surfaces refuse a reader set and an undecided set for every reaching role - no statement`() {
        val mark = observer.mark()
        val wrong = mutableListOf<String>()
        var seen = 0
        mapOf(READER_SET to "reads_end_user", LEGACY_SET to "undecided").forEach { (set, reason) ->
            surfaceCallers(reason).forEach { (label, call, expected) ->
                val got = call(setId(set))
                seen++
                if (got != expected) wrong += "$set $label: expected <$expected> but was <$got>"
            }
        }
        // Non-vacuity: two sets × (REST and the stream × five roles + MCP × three key roles).
        seen shouldBe 2 * (ROLES.size * 2 + MCP_ROLES.size)
        withClue(wrong.joinToString("\n")) { wrong shouldBe emptyList<String>() }
        withClue("the datasource saw no statement, the independent picker's included") { observer.since(mark) shouldBe emptyList() }
        // Control: a set that reads nobody evaluates on the same surface, and the observer sees its picker run.
        val plain =
            session(
                "viewer",
            )().contentType(ContentType.JSON).body("""{"selections":{}}""").post("/api/v1/parameter-sets/${setId(PLAIN_SET)}/evaluate")
        withClue(plain.asString().take(EXCERPT)) { plain.statusCode shouldBe 200 }
        selectorStatements(mark).count { REGIONS_MARK in it.sql } shouldBe 2
    }

    // ------------------------------------------------------------------------- F5: the stream's transport refusals first

    @Test
    @Order(7)
    fun `the stream refuses a reused evaluation id, then its cap, before D4 - and D4 before any statement`() {
        val reader = setId(READER_SET)
        // A reused id: another member's evaluation of the plain set records its id (the check is the workspace's), which
        // the viewer's reader-set request then reuses.
        val used = UUID.randomUUID().toString()
        val first = stream(session("author")(), setId(PLAIN_SET), used)
        withClue(first.asString().take(EXCERPT)) { first.statusCode shouldBe 200 }
        val mark = observer.mark()
        val reused = stream(session("viewer")(), reader, used)
        withClue(reused.asString().take(EXCERPT)) {
            reused.statusCode shouldBe 400
            reused.jsonPath().getString("error.details.reason") shouldBe "reused"
        }
        // The cap (1 here): a viewer's stream held at its selector by the observer fills it.
        val hold = observer.hold { HOLD_MARK in it }
        val pool = Executors.newSingleThreadExecutor()
        try {
            val held = pool.submit<Response> { stream(session("viewer")(), setId(HOLD_SET), UUID.randomUUID().toString()) }
            withClue("the held stream reached its selector") {
                if (!hold.awaitHeld(WAIT_SECONDS)) error("not held: ${held.get(WAIT_SECONDS, TimeUnit.SECONDS).asString().take(EXCERPT)}")
            }
            val capped = stream(session("viewer")(), reader, UUID.randomUUID().toString())
            withClue(capped.asString().take(EXCERPT)) {
                capped.statusCode shouldBe 429
                capped.jsonPath().getString("error.code") shouldBe "rate_limit.exceeded"
            }
            hold.release()
            held.get(WAIT_SECONDS, TimeUnit.SECONDS).statusCode shouldBe 200
        } finally {
            hold.release()
            pool.shutdownNow()
        }
        // With the transport clear, D4 — and the reader set's pickers never reached the datasource. The held stream's
        // slot is freed just after its answer ends; until then each attempt is the cap's refusal, which opens nothing.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        var refused = stream(session("viewer")(), reader, UUID.randomUUID().toString())
        while (refused.statusCode == 429 && System.nanoTime() < deadline) {
            Thread.sleep(POLL_MILLIS)
            refused = stream(session("viewer")(), reader, UUID.randomUUID().toString())
        }
        withClue(refused.asString().take(EXCERPT)) {
            refused.statusCode shouldBe 409
            refused.jsonPath().getString("error.code") shouldBe END_USER_REQUIRED
        }
        observer.since(mark).filter { "FROM kids" in it.sql || REGIONS_MARK in it.sql } shouldBe emptyList()
    }

    // ------------------------------------------------------------------------- F1: one request, one pinned content

    @Test
    @Order(8)
    fun `a draft pin edited at the preflight boundary - the request renders what it classified, the next one sees the edit`() {
        val set = setId(DRAFT_SET)
        val pool = Executors.newSingleThreadExecutor()
        val mark = observer.mark()
        // The evaluation's first write after its preflight is its history row: holding that table holds the request there.
        val lock = DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password)
        try {
            lock.autoCommit = false
            lock.createStatement().use { it.execute("LOCK TABLE parameter_evaluations IN EXCLUSIVE MODE") }
            val inFlight = pool.submit<Response> { evaluateRest(session("author")(), set, version = 1) }
            awaitBlockedOn("parameter_evaluations")
            editDraftTemplate(DRAFT_TEMPLATE, AFTER_EDIT)
            lock.commit()
            val answer = inFlight.get(WAIT_SECONDS, TimeUnit.SECONDS)
            withClue(answer.asString().take(EXCERPT)) {
                answer.statusCode shouldBe 200
                optionsOf(answer, "draft") shouldBe listOf("before")
            }
        } finally {
            runCatching { lock.rollback() }
            lock.close()
            pool.shutdownNow()
        }
        selectorStatements(mark).map { it.sql }.single() shouldContain "'before'"
        val later = evaluateRest(session("author")(), set, version = 1)
        withClue(later.asString().take(EXCERPT)) {
            later.statusCode shouldBe 409
            later.jsonPath().getString("error.details.reason") shouldBe "reads_end_user"
        }
        selectorStatements(mark).size shouldBe 1
    }

    // ------------------------------------------------------------------------- F3: the binder, the logs, the projections

    @Test
    @Order(9)
    fun `with the binder at TRACE the identity reaches no log line, no answer and no history - the datasource gets a varchar`() {
        val capture = LogCapture.start()
        val mark = observer.mark()
        val answer =
            try {
                send(PARAMETERS, TRACE_BOARD, keyed(), listOf(IDENTITY_MARKER), selections = """{"region":"$REGION_MARKER"}""")
            } finally {
                capture.stop()
            }
        withClue(answer.asString().take(EXCERPT)) { answer.statusCode shouldBe 200 }
        val text = capture.text()
        withClue("the capture is active: the binder's TRACE line names the non-identity value") {
            text shouldContain "Setting SQL statement parameter value"
            text shouldContain REGION_MARKER
        }
        withClue("the capture is active for the driver (#1135 r4 F3): its JUL FINEST protocol line names the region") {
            capture.driverLines().any { "FE=> Bind" in it && REGION_MARKER in it } shouldBe true
        }
        withClue("no diagnostic line carries the identity — the binder's, the driver's, the pool's or the product's") {
            text shouldNotContain IDENTITY_MARKER
        }
        // The datasource received the identity as a typed varchar bind and failed on it.
        val failing = selectorStatements(mark).single { DRIVER_MARKER in it.sql }
        failing.values.count { it == IDENTITY_MARKER } shouldBe 2
        failing.parameterTypes.toSet() shouldBe setOf(PgWireObserver.VARCHAR_OID)
        // The embedded answer: the retained code, the fixed sentence, neither marker.
        val error = mapper.readTree(answer.asString()).at("/data/parameters/1/state/errors/0")
        withClue(error.toString()) {
            error["code"].asText() shouldBe "pipeline.node.query_execution_failed"
            error["message"].asText() shouldBe FALLBACK_SENTENCE
        }
        answer.asString() shouldNotContain IDENTITY_MARKER
        answer.asString() shouldNotContain DRIVER_MARKER
        // The history keeps the failure's code and no value.
        val history =
            rows(
                "SELECT q.error_code, e.outcomes_json::text AS outcomes FROM parameter_evaluation_queries q " +
                    "JOIN parameter_evaluations e ON e.id = q.evaluation_id WHERE e.parameter_set_id = ${setIdSql(TRACE_SET)}",
            ).single { it.getValue("error_code") != "NULL" }
        history.getValue("error_code") shouldBe "pipeline.node.query_execution_failed"
        history.getValue("outcomes") shouldNotContain IDENTITY_MARKER
    }

    // ------------------------------------------------------------------------- F4: refused before the bundle writes

    @Test
    @Order(10)
    fun `an import bundle carrying the reserved control is refused before its templates land on a clean target`() {
        val exported = admin().get("/api/v1/parameter-sets/${setId(READER_SET)}/export")
        withClue(exported.asString().take(EXCERPT)) { exported.statusCode shouldBe 200 }
        val bundle = mapper.readTree(exported.asString())["data"] as ObjectNode
        withClue("the bundle carries the pinned templates the target lacks") { (bundle["templates"].size() > 0) shouldBe true }
        val bent = bundle.deepCopy()
        val parameterSet = bent["parameter_set"] as ObjectNode
        val (reserved, hash) = reservedBody()
        (parameterSet["parameters"] as ArrayNode).add(reserved)
        parameterSet.put("body_hash", hash)
        val before = targetState()
        withClue("a clean target: no template, no set") { before.values.all { it.isEmpty() } shouldBe true }
        val refused = target().contentType(ContentType.JSON).body(mapper.writeValueAsString(bent)).post("/api/v1/parameter-sets/import")
        withClue(refused.asString().take(EXCERPT)) { refused.statusCode shouldBe 400 }
        // The assertion F4 targets comes first: nothing of the bundle landed. The refusal names only the reserved name.
        targetState() shouldBe before
        withClue(refused.asString().take(EXCERPT)) { failureCodes(refused) shouldBe listOf("parameter.validation.name_reserved") }
        // Control: the clean bundle lands in the same target, templates first (under a fresh id: a set's id is the server's).
        (bundle["parameter_set"] as ObjectNode).put("id", UUID.randomUUID().toString())
        val clean = target().contentType(ContentType.JSON).body(mapper.writeValueAsString(bundle)).post("/api/v1/parameter-sets/import")
        withClue(clean.asString().take(EXCERPT)) { clean.statusCode shouldBe 200 }
        val after = targetState()
        withClue(after.toString()) { after.values.all { it.isNotEmpty() } shouldBe true }
    }

    // ------------------------------------------------------------------------- F7: a deterministic too_many_values

    @Test
    @Order(11)
    fun `a MULTI over the configured cap answers too_many_values with its fixed sentence on the embedded route`() {
        val answer = send(PARAMETERS, PLAIN_BOARD, keyed(), emptyList(), selections = """{"regions":["a","b","c","d"]}""")
        withClue(answer.asString().take(EXCERPT)) { answer.statusCode shouldBe 200 }
        val parameter =
            mapper
                .readTree(answer.asString())
                .path("data")
                .path("parameters")
                .single { it["name"].asText() == "regions" }
        val errors = parameter.at("/state/errors")
        withClue(errors.toString()) {
            errors.size() shouldBe 1
            errors[0]["code"].asText() shouldBe "parameter.evaluate.too_many_values"
            errors[0]["message"].asText() shouldBe "Too many values are selected."
            errors[0]["details"].size() shouldBe 0
        }
        // Control (#1135 r4 F7): three values, exactly the cap, are not refused for their count — the field's own errors.
        val atCap = send(PARAMETERS, PLAIN_BOARD, keyed(), emptyList(), selections = """{"regions":["a","b","c"]}""")
        withClue(atCap.asString().take(EXCERPT)) { atCap.statusCode shouldBe 200 }
        val atCapErrors =
            mapper
                .readTree(atCap.asString())
                .path("data")
                .path("parameters")
                .single { it["name"].asText() == "regions" }
                .at("/state/errors")
        withClue("the field at the cap: $atCapErrors") {
            atCapErrors.map { it["code"].asText() }.contains("parameter.evaluate.too_many_values") shouldBe false
        }
    }

    // ------------------------------------------------------------------------- F2: the closure, at every write

    /**
     * A library macro that tests `end_user_id` in a conditional, and separately one that interpolates it — each in a
     * branch the save-time sample leaves dormant (`region` is never in the trial's context) — refuses the selector that
     * imports it at save, at release's recheck of a stored draft and at import's recheck against the target's own
     * templates. On the reviewed tip each saved: the scan read the selector's own body only.
     *
     * #1135 r4 F2 — the same walk for the structural forms (a switch on the name, a condition over an alias of it, a macro
     * parameter defaulted from it, a list it drives); on a69a5e30c each saved, released and imported.
     */
    @Test
    @Order(12)
    fun `a library that tests or interpolates end_user_id refuses its selector at save, release and import`() {
        CLOSURE_LIBRARIES.forEach { (use, macro) ->
            val library = "dbound/lib/$use.sql"
            val selector = "dbound/templates/via_$use.sql"
            listOf(admin() to WORKSPACE_ID, target() to TARGET_ID).forEach { (author, workspace) ->
                createTemplate(library, macro, author = author, library = true)
                createTemplate(selector, CLOSURE_SELECTOR, author = author, imports = listOf(library))
                listOf(library, selector).forEach { releaseTemplateBySql(it, workspace) }
            }
            // Save (the validate every write runs).
            val saved = postSet("dbound/sets/save_$use", listOf(picker("c", selector)))
            withClue("save $use ${saved.asString().take(EXCERPT)}") {
                saved.statusCode shouldBe 400
                failureCodes(saved) shouldBe listOf(INTERPOLATED)
            }
            // Release: a draft stored pinning a clean selector, repointed at the closure's selector by SQL.
            val name = "dbound/sets/release_$use"
            createSet(name, listOf(picker("c", REGIONS)))
            sql(
                "UPDATE parameter_set_versions SET body_json = " +
                    "jsonb_set(body_json, '{parameters,0,source,template,id}', '\"$selector\"') " +
                    "WHERE version = 1 AND parameter_set_id = ${setIdSql(name)}",
            )
            val id = setId(name)
            val current =
                admin()
                    .header(
                        "If-Match",
                        "stale",
                    ).post("/api/v1/parameter-sets/$id/release")
                    .jsonPath()
                    .getString("error.details.current_body_hash")
            val released = admin().header("If-Match", current).post("/api/v1/parameter-sets/$id/release")
            withClue("release $use ${released.asString().take(EXCERPT)}") {
                released.statusCode shouldBe 400
                failureCodes(released) shouldBe listOf(INTERPOLATED)
            }
            // Import: the plain set's bundle, repointed at the selector the TARGET holds, its own templates stripped.
            val bundle = mapper.readTree(admin().get("/api/v1/parameter-sets/${setId(PLAIN_SET)}/export").asString())["data"] as ObjectNode
            bundle.putArray("templates")
            val parameterSet = bundle["parameter_set"] as ObjectNode
            parameterSet.put("id", UUID.randomUUID().toString())
            parameterSet.put("name", "dbound/sets/import_$use")
            // Version-less: the import allocates the number and compares no hash (the field must still be present).
            parameterSet.remove("version")
            (parameterSet.at("/parameters/0/source/template") as ObjectNode).put("id", selector)
            val imported =
                target()
                    .contentType(
                        ContentType.JSON,
                    ).body(mapper.writeValueAsString(bundle))
                    .post("/api/v1/parameter-sets/import")
            withClue("import $use ${imported.asString().take(EXCERPT)}") {
                imported.statusCode shouldBe 400
                failureCodes(imported) shouldContainCode INTERPOLATED
            }
        }
        // Control: a library that only BINDS the name is the legal indirect reader — it saves (its trial binds the sample).
        createTemplate("dbound/lib/binds.sql", "<#macro where>parent = :end_user_id</#macro>", library = true)
        createTemplate("dbound/templates/via_binds.sql", CLOSURE_SELECTOR, imports = listOf("dbound/lib/binds.sql"))
        listOf("dbound/lib/binds.sql", "dbound/templates/via_binds.sql").forEach { releaseTemplateBySql(it, WORKSPACE_ID) }
        val legal = postSet("dbound/sets/via_binds", listOf(picker("c", "dbound/templates/via_binds.sql")))
        withClue(legal.asString().take(EXCERPT)) { legal.statusCode shouldBe 201 }
    }

    private infix fun List<String>.shouldContainCode(code: String) = withClue("$this") { (code in this) shouldBe true }

    // ------------------------------------------------------------------------- F6: the served picker queries, run

    /**
     * The two picker queries the served `parameters` reference documents (read off the running server, as an agent reads
     * them), each run as written: the set saves (its trial binds the STRING sample and succeeds), an unknown well-formed
     * id and an id of another form both list no option, and a person's own id lists exactly their option. A query that
     * converts the id instead is refused at save — the author-facing failure the reference warns about.
     */
    @Test
    @Order(13)
    fun `the served numeric and UUID picker queries save, list nothing for an unknown or malformed id, and the person's own option`() {
        seedGuardians()
        val served = request().get("/skill/parameters.md")
        withClue(served.asString().take(EXCERPT)) { served.statusCode shouldBe 200 }
        val section = served.asString().substringAfter("## A picker that depends on the person").substringBefore("\n## ")
        section shouldContain STANDING_RULE
        val queries = Regex("```sql\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(section).map { it.groupValues[1].trim() }.toList()
        withClue(section.take(EXCERPT)) { queries.size shouldBe 2 }
        val cases =
            listOf(
                Triple(queries[0], "42", listOf("999", "not-a-number", "042")),
                Triple(queries[1], GUARDIAN_UUID, listOf(UUID.randomUUID().toString(), "not-a-uuid", GUARDIAN_UUID.uppercase())),
            )
        cases.forEachIndexed { index, (query, own, others) ->
            val template = "dbound/templates/served_$index.sql"
            val set = "dbound/sets/served_$index"
            val board = "e1356200-0000-0000-0000-00000000010$index"
            createTemplate(template, query)
            releaseTemplateBySql(template)
            createSet(set, listOf(picker("child", template)))
            releaseSetBySql(set)
            seedBoard(board, set, 1)
            others.forEach { id ->
                val answer = send(PARAMETERS, board, keyed(), listOf(id))
                withClue("query $index, id $id: ${answer.asString().take(EXCERPT)}") {
                    answer.statusCode shouldBe 200
                    optionsOf(answer, "child") shouldBe emptyList()
                    mapper.readTree(answer.asString()).at("/data/parameters/0/state/errors").size() shouldBe 0
                }
            }
            val mine = send(PARAMETERS, board, keyed(), listOf(own))
            withClue("query $index, own id: ${mine.asString().take(EXCERPT)}") { optionsOf(mine, "child") shouldBe listOf("c-ada") }
        }
        createTemplate(
            "dbound/templates/converts.sql",
            queries[0].replace("CAST(g.guardian_id AS VARCHAR) = :end_user_id", "g.guardian_id = CAST(:end_user_id AS BIGINT)"),
        )
        releaseTemplateBySql("dbound/templates/converts.sql")
        val refused = postSet("dbound/sets/converts", listOf(picker("child", "dbound/templates/converts.sql")))
        withClue(refused.asString().take(EXCERPT)) {
            refused.statusCode shouldBe 400
            failureCodes(refused) shouldBe listOf("parameter.validation.selector_query_failed")
        }
    }

    private fun seedGuardians() {
        DriverManager.getConnection(source.jdbcUrl, source.username, source.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("CREATE TABLE children (child_id TEXT NOT NULL, child_name TEXT NOT NULL)")
                statement.execute(
                    "CREATE TABLE guardians (child_id TEXT NOT NULL, guardian_id BIGINT NOT NULL, guardian_uuid UUID NOT NULL)",
                )
                statement.execute("INSERT INTO children VALUES ('c-ada', 'Ada'), ('c-ben', 'Ben')")
                statement.execute(
                    "INSERT INTO guardians VALUES ('c-ada', 42, '$GUARDIAN_UUID'), ('c-ben', 7, '0b1e7c2a-4d5f-4a6b-8c9d-0e1f2a3b4c5d')",
                )
            }
        }
    }

    // ------------------------------------------------------------------------- r4 F1: corrected readings, on the routes

    /**
     * #1135 r4 F1 — an author's captured fragment that spells the bind (`<#assign f>parent = :end_user_id</#assign>`
     * then `\${f}`) is a READER: the reviewed tip read the interpolation as unknown output. The trusted header binds the id
     * as a varchar on both routes, a request without it is refused before any statement, and both validate facts say true.
     */
    @Test
    @Order(14)
    fun `an assigned fragment that binds the end user is a reader on both routes - the fact says true`() {
        val board = r4Board(ASSIGNED_SET, ASSIGNED_BOARD, listOf(picker("child", ASSIGNED_READER), picker("region", REGIONS)))
        listOf(PARAMETERS, REFRESH).forEach { route ->
            val mark = observer.mark()
            val answer = settled { send(route, board, keyed(), listOf("alice")) }
            withClue("$route ${answer.asString().take(EXCERPT)}") { answer.statusCode shouldBe 200 }
            if (route == PARAMETERS) optionsOf(answer, "child") shouldBe listOf("k-a1", "k-a2")
            val reader = selectorStatements(mark).first { "FROM kids" in it.sql }
            reader.values shouldBe listOf("alice")
            reader.parameterTypes shouldBe listOf(PgWireObserver.VARCHAR_OID)
        }
        val mark = observer.mark()
        val missing = send(PARAMETERS, board, keyed(), emptyList())
        withClue(missing.asString().take(EXCERPT)) {
            missing.statusCode shouldBe 400
            missing.jsonPath().getString("error.code") shouldBe "dashboard.end_user.missing"
        }
        observer.since(mark) shouldBe emptyList()
        validateFact(board) shouldBe true
    }

    /**
     * #1135 r4 F1 — a bind only in a statically disabled arm (`<#if false>`) is a resolved NONREADER: the reviewed tip
     * counted it. Without any header the board serves its ordinary options on both routes, the three standalone
     * surfaces evaluate it, no statement binds a value, and both validate facts say false.
     */
    @Test
    @Order(15)
    fun `a bind in a disabled arm is a nonreader - ordinary options on both routes and the standalone surfaces`() {
        val board = r4Board(DISABLED_SET, DISABLED_BOARD, listOf(picker("child", DISABLED_NONREADER), picker("region", REGIONS)))
        val mark = observer.mark()
        listOf(PARAMETERS, REFRESH).forEach { route ->
            val answer = settled { send(route, board, keyed(), emptyList()) }
            withClue("$route ${answer.asString().take(EXCERPT)}") { answer.statusCode shouldBe 200 }
            if (route == PARAMETERS) optionsOf(answer, "child") shouldBe listOf("k-a1", "k-a2")
        }
        val id = setId(DISABLED_SET)
        withClue("standalone REST") { outcome(evaluateRest(session("viewer")(), id, version = null)).substringBefore(' ') shouldBe "200" }
        withClue("observed REST") { stream(session("viewer")(), id, UUID.randomUUID().toString()).statusCode shouldBe 200 }
        withClue("MCP") { mcpTool(MCP_AUTHOR, "parameter_sets_evaluate", mapOf("id" to id)).toString() shouldContain "k-a1" }
        val readers = selectorStatements(mark).filter { "FROM kids" in it.sql }
        withClue("every run of the picker bound nothing: $readers") {
            readers.isNotEmpty() shouldBe true
            readers.all { it.values.isEmpty() } shouldBe true
        }
        validateFact(board) shouldBe false
    }

    /**
     * #1135 r4 F1 — output the walk cannot name (`\${column!"child"}`, a variable no parameter declares) is UNDECIDED:
     * the reviewed tip read it as text that cannot form SQL. With an authorized header both routes answer D4's 409
     * `undecided` and the datasource sees no statement — the set's independent plain picker included; standalone
     * evaluation is refused the same way, and validate states no fact.
     */
    @Test
    @Order(16)
    fun `unconstrained output is undecided - 409 on both routes with a header, no statement, no fact`() {
        val board = r4Board(UNCONSTRAINED_SET, UNCONSTRAINED_BOARD, listOf(picker("child", UNCONSTRAINED), picker("region", REGIONS)))
        val mark = observer.mark()
        listOf(PARAMETERS, REFRESH).forEach { route ->
            val refused = settled { send(route, board, keyed(), listOf("alice")) }
            withClue("$route ${refused.asString().take(EXCERPT)}") {
                refused.statusCode shouldBe 409
                refused.jsonPath().getString("error.code") shouldBe END_USER_REQUIRED
                refused.jsonPath().getString("error.details.reason") shouldBe "undecided"
            }
        }
        outcome(evaluateRest(session("viewer")(), setId(UNCONSTRAINED_SET), version = null)) shouldBe "409 $END_USER_REQUIRED undecided"
        withClue("the datasource saw no statement, the plain picker's included") { observer.since(mark) shouldBe emptyList() }
        validateFact(board) shouldBe null
        withClue("control: the plain picker's own board still runs it") {
            send(PARAMETERS, PLAIN_BOARD, keyed(), emptyList()).statusCode shouldBe 200
            selectorStatements(mark).count { REGIONS_MARK in it.sql } shouldBe 2
        }
    }

    /**
     * #1135 r4 F1 — PostgreSQL JDBC's escaped JSON operators (`??`, `??|`, `??&`) consume no bind position: the
     * reviewed tip refused them as bare placeholders, at the save-time trial and at runtime. The set saves, and the
     * runtime statement reaches the locked driver with the three operators unescaped and the neighbouring `:region` as
     * its one bound value.
     */
    @Test
    @Order(17)
    fun `the three escaped JSON operators save and run beside a named bind`() {
        createTemplate(JSON_OPERATORS, R4_TEMPLATES.getValue(JSON_OPERATORS))
        releaseTemplateBySql(JSON_OPERATORS)
        val created = postSet(JSON_SET, listOf(input("region"), picker("json", JSON_OPERATORS, dependsOn = listOf("region"))))
        withClue("the save-time trial translates the operators: ${created.asString().take(EXCERPT)}") { created.statusCode shouldBe 201 }
        releaseSetBySql(JSON_SET)
        seedBoard(JSON_BOARD, JSON_SET, 1)
        val mark = observer.mark()
        val answer = send(PARAMETERS, JSON_BOARD, keyed(), emptyList(), selections = """{"region":"north"}""")
        withClue(answer.asString().take(EXCERPT)) { answer.statusCode shouldBe 200 }
        optionsOf(answer, "json") shouldBe listOf("json-ok")
        val statement = selectorStatements(mark).single { "jsonb" in it.sql }
        withClue(statement.sql) {
            statement.values shouldBe listOf("north")
            statement.sql shouldContain "doc ? 'k' AND doc ?| array['k'] AND doc ?& array['k']"
        }
    }

    /**
     * [call], repeated while it is refused only because the key's previous refresh stream has not yet released its one
     * slot (`datapipelines.sse.max-streams-per-user=1` here): the stream ends before its slot is returned. Polls the
     * condition, bounded by [WAIT_SECONDS]; any other answer is returned at once.
     */
    private fun settled(call: () -> Response): Response {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (true) {
            val answer = call()
            val busy = answer.statusCode == 429 && "concurrent_streams" in answer.asString()
            if (!busy || System.nanoTime() > deadline) return answer
            Thread.sleep(POLL_MILLIS)
        }
    }

    /** Creates and releases [set] over the r4 templates it names, and seeds [board] pinning it. */
    private fun r4Board(
        set: String,
        board: String,
        parameters: List<Map<String, Any?>>,
    ): String {
        parameters
            .mapNotNull { (it["source"] as? Map<*, *>)?.let { s -> (s["template"] as Map<*, *>)["id"] as String } }
            .filter { it in R4_TEMPLATES }
            .forEach { template ->
                createTemplate(template, R4_TEMPLATES.getValue(template))
                releaseTemplateBySql(template)
            }
        createSet(set, parameters)
        releaseSetBySql(set)
        seedBoard(board, set, 1)
        return board
    }

    /** The validate fact on REST, checked equal on MCP: true, false, or null when the answer states none. */
    private fun validateFact(board: String): Boolean? {
        val rest = session("author")().post("/api/v1/dashboards/$board/validate")
        withClue(rest.asString().take(EXCERPT)) { rest.statusCode shouldBe 200 }
        val data = mapper.readTree(rest.asString()).path("data")
        val fact = if (data.has("reads_end_user")) data["reads_end_user"].asBoolean() else null
        val mcp = mcpTool(MCP_AUTHOR, "dashboards_validate", mapOf("id" to board))
        withClue("MCP agrees: $mcp") { (if (mcp.has("reads_end_user")) mcp["reads_end_user"].asBoolean() else null) shouldBe fact }
        return fact
    }

    // ------------------------------------------------------------------------- harness: surfaces

    /** One surface call per reaching (and one non-reaching) role, as `status code reason`. */
    private fun surfaceCallers(reason: String): List<Triple<String, (String) -> String, String>> {
        val refused = "409 $END_USER_REQUIRED $reason"
        val promoterDenied = "403 auth.role_required -"
        val rest =
            ROLES.map { role ->
                Triple<String, (String) -> String, String>(
                    "REST evaluate $role",
                    { id -> outcome(evaluateRest(session(role)(), id, version = null)) },
                    if (role == "promoter") promoterDenied else refused,
                )
            }
        val stream =
            ROLES.map { role ->
                Triple<String, (String) -> String, String>(
                    "stream $role",
                    { id -> outcome(stream(session(role)(), id, UUID.randomUUID().toString())) },
                    if (role == "promoter") promoterDenied else refused,
                )
            }
        val mcp =
            MCP_ROLES.map { (key, role) ->
                Triple<String, (String) -> String, String>(
                    "MCP $role",
                    { id -> mcpOutcome(key, id) },
                    if (role == "promoter") "error mcp" else "error $END_USER_REQUIRED $reason",
                )
            }
        return rest + stream + mcp
    }

    private fun evaluateRest(
        spec: RequestSpecification,
        id: String,
        version: Int?,
    ): Response {
        val body = if (version == null) """{"selections":{}}""" else """{"version":$version,"selections":{}}"""
        return spec.contentType(ContentType.JSON).body(body).post("/api/v1/parameter-sets/$id/evaluate")
    }

    private fun stream(
        spec: RequestSpecification,
        id: String,
        evaluationId: String,
    ): Response =
        spec
            .contentType(ContentType.JSON)
            .accept("text/event-stream, application/json")
            .body("""{"version":1,"selections":{},"evaluation_id":"$evaluationId","instance_id":"${UUID.randomUUID()}"}""")
            .post("/api/v1/parameter-sets/$id/evaluations")

    private fun outcome(response: Response): String {
        val json = runCatching { response.jsonPath() }.getOrNull()
        val code = json?.let { runCatching { it.getString("error.code") }.getOrNull() } ?: "-"
        val reason = json?.let { runCatching { it.getString("error.details.reason") }.getOrNull() } ?: "-"
        return "${response.statusCode} $code $reason"
    }

    /** The MCP evaluate tool's answer: `error <code> <reason>` for the D4 refusal, `error mcp` for another refusal. */
    private fun mcpOutcome(
        key: E2eAuth.SeededKey,
        id: String,
    ): String {
        val text = mcpCall(key, "parameter_sets_evaluate", mapOf("id" to id)).asString()
        val reason =
            Regex(
                "\\\\?\"reason\\\\?\"\\s*:\\s*\\\\?\"([a-z_]+)",
            ).find(text.substringAfter(END_USER_REQUIRED, ""))?.groupValues?.get(1)
        return when {
            END_USER_REQUIRED in text -> "error $END_USER_REQUIRED $reason"
            "\"error\"" in text || "\"isError\":true" in text -> "error mcp"
            else -> text.take(EXCERPT)
        }
    }

    private fun mcpCall(
        key: E2eAuth.SeededKey,
        tool: String,
        arguments: Map<String, Any?>,
    ): Response =
        request()
            .header("DP-API-Key", key.plaintext)
            .contentType(ContentType.JSON)
            .accept("application/json, text/event-stream")
            .body(
                mapper.writeValueAsString(
                    mapOf(
                        "jsonrpc" to "2.0",
                        "id" to 1,
                        "method" to "tools/call",
                        "params" to mapOf("name" to tool, "arguments" to arguments),
                    ),
                ),
            ).post("/mcp")

    /** A successful tool call's structured answer (its single text content, parsed). */
    private fun mcpTool(
        key: E2eAuth.SeededKey,
        tool: String,
        arguments: Map<String, Any?>,
    ): ObjectNode {
        val response = mcpCall(key, tool, arguments)
        val body =
            response.asString().let { raw ->
                raw.lineSequence().firstOrNull { it.startsWith("data:") }?.removePrefix("data:") ?: raw
            }
        val result = mapper.readTree(body).path("result")
        withClue(body.take(EXCERPT)) { result.path("isError").asBoolean(false) shouldBe false }
        return mapper.readTree(result.path("content")[0]["text"].asText()) as ObjectNode
    }

    // ------------------------------------------------------------------------- harness: dashboard routes

    private fun send(
        route: String,
        board: String,
        spec: RequestSpecification,
        values: List<String>,
        selections: String = "{}",
    ): Response {
        val cid = configurationId(board)
        val body =
            if (route == PARAMETERS) {
                """{"configuration_id": "$cid", "instance_id": "${UUID.randomUUID()}", "selections": $selections, "intent": "bootstrap"}"""
            } else {
                """{"refresh_id": "${UUID.randomUUID()}", "instance_id": "${UUID.randomUUID()}", "configuration_id": "$cid", """ +
                    """"scope": "all", "selections": $selections, "parameter_revision": 1, "targets": []}"""
            }
        return values
            .fold(spec) { request, value -> request.header(HEADER, value) }
            .contentType(ContentType.JSON)
            .accept("text/event-stream, application/json")
            .body(body)
            .post("/api/v1/dashboards/$board/runtime/$route")
    }

    private fun configurationId(board: String): String {
        val config = keyed().get("/api/v1/dashboards/$board/runtime/config")
        withClue(config.asString().take(EXCERPT)) { config.statusCode shouldBe 200 }
        return config.jsonPath().getString("data.configuration_id")
    }

    private fun optionsOf(
        answer: Response,
        parameter: String,
    ): List<String> =
        mapper
            .readTree(answer.asString())
            .path("data")
            .path("parameters")
            .single { it["name"].asText() == parameter }
            .at("/state/options")
            .map { it["value"].asText() }

    private fun failureCodes(response: Response): List<String> {
        val error = mapper.readTree(response.asString()).path("error")
        val failures = error.path("details").path("failures")
        return if (failures.isArray &&
            failures.size() > 0
        ) {
            failures.map { it.path("code").asText() }
        } else {
            listOf(error.path("code").asText())
        }
    }

    // ------------------------------------------------------------------------- harness: what ran

    /** The picker statements the observer saw since [mark]: every picker query projects `display_value`. */
    private fun selectorStatements(mark: Int): List<PgWireObserver.Execution> = observer.since(mark).filter { "display_value" in it.sql }

    /** Polls, on its own connection, until a backend waits for a lock while writing [table]. */
    private fun awaitBlockedOn(table: String) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (System.nanoTime() < deadline) {
            val waiting =
                count(
                    "SELECT COUNT(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND query ILIKE '%insert into $table%'",
                )
            if (waiting > 0) return
            Thread.sleep(POLL_MILLIS)
        }
        error("no request blocked on $table within $WAIT_SECONDS s")
    }

    /** The clean target workspace's template and set rows: objects, versions and pointers, as text. */
    private fun targetState(): Map<String, List<Map<String, String>>> =
        mapOf(
            "templates" to
                rows(
                    "SELECT id::text, name, current_version::text AS current FROM templates " +
                        "WHERE workspace_id = '$TARGET_ID' ORDER BY name",
                ),
            "template_versions" to
                rows(
                    "SELECT t.name, v.version::text, v.status, v.body_hash " +
                        "FROM template_versions v JOIN templates t ON t.id = v.template_id " +
                        "WHERE t.workspace_id = '$TARGET_ID' ORDER BY t.name, v.version",
                ),
            "parameter_sets" to
                rows(
                    "SELECT id::text, name, current_version::text AS current FROM parameter_sets " +
                        "WHERE workspace_id = '$TARGET_ID' ORDER BY name",
                ),
            "parameter_set_versions" to
                rows(
                    "SELECT s.name, v.version::text, v.status, v.body_hash FROM parameter_set_versions v " +
                        "JOIN parameter_sets s ON s.id = v.parameter_set_id WHERE s.workspace_id = '$TARGET_ID' ORDER BY s.name, v.version",
                ),
        )

    /**
     * The reserved control in its stored canonical form (the trace set's stored `region` INPUT, renamed), and the hash
     * the import will recompute for the reader set's stored body with it appended: the service's own expression over
     * the same canonical JSON, so the bundle's hash is consistent and the refusal is the name's, never the hash's.
     */
    private fun reservedBody(): Pair<ObjectNode, String> {
        val reserved = "jsonb_set(t.body_json->'parameters'->0, '{name}', '\"$END_USER_ID\"')"
        val row =
            rows(
                "SELECT ($reserved)::text AS reserved, encode(sha256(convert_to(jsonb_set(r.body_json, '{parameters}', " +
                    "(r.body_json->'parameters') || jsonb_build_array($reserved))::text, 'UTF8')), 'hex') AS hash " +
                    "FROM parameter_set_versions r, parameter_set_versions t WHERE r.version = 1 AND t.version = 1 " +
                    "AND r.parameter_set_id = ${setIdSql(READER_SET)} AND t.parameter_set_id = ${setIdSql(TRACE_SET)}",
            ).single()
        return (mapper.readTree(row.getValue("reserved")) as ObjectNode) to row.getValue("hash")
    }

    // ------------------------------------------------------------------------- harness: logs

    /**
     * Every line logged while open: spring-jdbc's binder, the application's own loggers and the pool at TRACE, and the
     * PostgreSQL driver at JUL FINEST (its protocol trace, bridged into the application's Logback).
     */
    private class LogCapture private constructor(
        private val appender: SnapshotListAppender,
        private val previous: Map<Logger, Level?>,
        private val julPrevious: java.util.logging.Level?,
    ) {
        fun stop() {
            root.detachAppender(appender)
            appender.stop()
            previous.forEach { (logger, level) -> logger.level = level }
            JUL_DRIVER.level = julPrevious
        }

        /** The PostgreSQL driver's own lines, bridged from JUL (#1135 r4 F3). */
        fun driverLines(): List<String> =
            appender.events().filter { it.loggerName.startsWith("org.postgresql") }.map { it.formattedMessage }

        fun text(): String =
            appender.events().joinToString("\n") { event ->
                event.formattedMessage + (event.throwableProxy?.let { "\n" + ThrowableProxyUtil.asString(it) } ?: "")
            }

        companion object {
            private val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger

            // #1135 r4 F3: the driver (through the JUL bridge) and the pool join the binder and the product.
            private val TRACED = listOf("org.springframework.jdbc", "co.datapipelines", "org.postgresql", "com.zaxxer.hikari")

            /** Held strongly: JUL keeps loggers weakly, and a collected logger forgets the level set on it. */
            private val JUL_DRIVER =
                java.util.logging.Logger
                    .getLogger("org.postgresql")

            fun start(): LogCapture {
                val previous = TRACED.associate { name -> (LoggerFactory.getLogger(name) as Logger).let { it to it.level } }
                previous.keys.forEach { it.level = Level.TRACE }
                val julPrevious = JUL_DRIVER.level
                JUL_DRIVER.level = java.util.logging.Level.FINEST
                val appender = SnapshotListAppender()
                root.addAppender(appender)
                return LogCapture(appender, previous, julPrevious)
            }
        }
    }

    // ------------------------------------------------------------------------- seeding

    private fun seedSource() {
        DriverManager.getConnection(source.jdbcUrl, source.username, source.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("CREATE TABLE kids (parent TEXT NOT NULL, child TEXT NOT NULL)")
                statement.execute("INSERT INTO kids VALUES ('alice', 'k-a1'), ('alice', 'k-a2'), ('bob', 'k-b1')")
            }
        }
    }

    private fun seedPeople() {
        listOf(WORKSPACE_ID to WORKSPACE, TARGET_ID to TARGET).forEach { (id, name) ->
            sql("INSERT INTO workspaces (id, name, display_name) VALUES ('$id', '$name', '$name')")
        }
        sql(
            "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) VALUES " +
                "('$SETUP_ID', 'setup@dbound.test', 'setup', 'test', 'dbound-setup', TRUE, TRUE)",
        )
        listOf(WORKSPACE_ID, TARGET_ID).forEach { id ->
            sql("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES ('$id', '$SETUP_ID', 'workspace_admin')")
        }
        USERS.forEach { (role, id) ->
            sql(
                "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) VALUES " +
                    "('$id', '$role@dbound.test', '$role', 'test', 'dbound-$role', TRUE, ${role == SUPER_ADMIN})",
            )
            if (role !=
                SUPER_ADMIN
            ) {
                sql("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES ('$WORKSPACE_ID', '$id', '$role')")
            }
        }
    }

    private fun seedKeys() {
        KEYS.forEach { (key, kind, role) ->
            sql(
                "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin, kind) VALUES " +
                    "('${key.ownerId}', '${key.id.lowercase()}@keys.invalid', '${key.name}', 'key', '${key.id}', TRUE, FALSE, 'service')",
            )
            sql(
                "INSERT INTO api_keys (id, user_id, created_by, name, key_hash, workspace_id, kind, role) VALUES " +
                    "('${key.id}', '${key.ownerId}', '$SETUP_ID', '${key.name}', '${key.hash}', '$WORKSPACE_ID', '$kind', '$role')",
            )
        }
    }

    private fun registerDatasource() {
        val created =
            admin()
                .contentType(ContentType.JSON)
                .body(
                    """{"name":"$DATASOURCE","display_name":"Observed source","dialect":"POSTGRES",""" +
                        """"jdbc_url":"${observer.urlFor(
                            source.jdbcUrl,
                        )}","username":"${source.username}","password":"${source.password}"}""",
                ).post("/api/v1/datasources")
        withClue(created.asString().take(EXCERPT)) { created.statusCode shouldBe 201 }
        // The clean import target sees the same datasource (F4's round-trip control validates against it).
        sql(
            "INSERT INTO datasource_workspaces (datasource_name, workspace_id, granted_by) " +
                "VALUES ('$DATASOURCE', '$TARGET_ID', '$SETUP_ID')",
        )
    }

    private fun createTemplate(
        id: String,
        body: String,
        author: RequestSpecification = admin(),
        library: Boolean = false,
        imports: List<String> = emptyList(),
    ) {
        val document =
            mapOf(
                "id" to id,
                "dialect" to "POSTGRES",
                "display_name" to id.substringAfterLast('/'),
                "description" to "",
                "is_library" to library,
                "imports" to imports.map { mapOf("id" to it, "version" to 1, "alias" to "w") },
                "body" to body,
            )
        val response = author.contentType(ContentType.JSON).body(mapper.writeValueAsString(document)).post("/api/v1/templates")
        withClue(response.asString().take(EXCERPT)) { response.statusCode shouldBe 201 }
    }

    /** An author's edit of [id]'s draft through the API, at the hash it read. */
    private fun editDraftTemplate(
        id: String,
        body: String,
    ) {
        val read = admin().queryParam("name", id).get("/api/v1/templates")
        withClue(read.asString().take(EXCERPT)) { read.statusCode shouldBe 200 }
        val hash = read.jsonPath().getString("data.body_hash")
        val document =
            mapOf(
                "id" to id,
                "dialect" to "POSTGRES",
                "display_name" to id.substringAfterLast('/'),
                "description" to "",
                "imports" to emptyList<String>(),
                "body" to body,
            )
        val written =
            admin()
                .header(
                    "If-Match",
                    hash,
                ).contentType(ContentType.JSON)
                .body(mapper.writeValueAsString(document))
                .put("/api/v1/templates")
        withClue(written.asString().take(EXCERPT)) { written.statusCode shouldBe 200 }
    }

    private fun releaseTemplateBySql(
        name: String,
        workspace: String = WORKSPACE_ID,
    ) = sql(
        "UPDATE template_versions SET status = 'RELEASED', released_at = NOW(), released_by = '$SETUP_ID' " +
            "WHERE version = 1 AND template_id = (SELECT id FROM templates WHERE workspace_id = '$workspace' AND name = '$name')",
    )

    /** One plain pipeline and one table visualization: the boards' card, which reads no end user. */
    private fun createPipelineAndViz() {
        createTemplate(PLAIN_TEMPLATE, "SELECT '$CARD_MARK' AS who")
        releaseTemplateBySql(PLAIN_TEMPLATE)
        val node =
            mapOf(
                "id" to "read",
                "description" to "a constant row",
                "type" to "DQL",
                "source" to DATASOURCE,
                "template" to mapOf("id" to PLAIN_TEMPLATE, "version" to 1),
                "output" to mapOf("target" to "caller"),
                "depends_on" to emptyList<String>(),
            )
        val body =
            mapOf(
                "schema_version" to 1,
                "name" to PIPELINE,
                "display_name" to PIPELINE,
                "description" to "boundary E2E card",
                "parameters" to emptyMap<String, Any>(),
                "nodes" to listOf(node),
            )
        val response = admin().contentType(ContentType.JSON).body(mapper.writeValueAsString(body)).post("/api/v1/pipelines")
        withClue(response.asString().take(EXCERPT)) { response.statusCode shouldBe 201 }
        sql(
            "UPDATE pipeline_versions SET status = 'RELEASED', released_at = NOW(), released_by = '$SETUP_ID' WHERE version = 1 " +
                "AND pipeline_id = (SELECT id FROM pipelines WHERE name = '$PIPELINE' AND workspace_id = '$WORKSPACE_ID')",
        )
        sql("UPDATE pipelines SET current_version = 1 WHERE name = '$PIPELINE' AND workspace_id = '$WORKSPACE_ID'")
        val viz =
            """{"display_name":"Who","renderer":{"kind":"table","version":"1"},"inputs":{"main":{"columns":[""" +
                """{"name":"who","type":"STRING","nullable":false}]}},"config":{},"bindings":{"cells.who":"who"}}"""
        val id = UUID.randomUUID().toString()
        sql(
            "INSERT INTO visualizations (id, workspace_id, name, display_name, description, current_version, created_by) " +
                "VALUES ('$id', '$WORKSPACE_ID', '$VIZ', '$VIZ', '', 1, '$SETUP_ID')",
        )
        sql(
            "INSERT INTO visualization_versions (visualization_id, version, body_json, status, body_hash, released_at, released_by, " +
                "created_by) VALUES ('$id', 1, '$viz'::jsonb, 'RELEASED', 'seeded-$id', NOW(), '$SETUP_ID', '$SETUP_ID')",
        )
    }

    private fun postSet(
        name: String,
        parameters: List<Map<String, Any?>>,
    ): Response {
        val body = mapper.writeValueAsString(mapOf("name" to name, "display_name" to name, "description" to "", "parameters" to parameters))
        return admin().contentType(ContentType.JSON).body(body).post("/api/v1/parameter-sets")
    }

    private fun createSet(
        name: String,
        parameters: List<Map<String, Any?>>,
    ) {
        val created = postSet(name, parameters)
        withClue("set $name: ${created.asString().take(EXCERPT)}") { created.statusCode shouldBe 201 }
    }

    private fun releaseSetBySql(name: String) {
        sql(
            "UPDATE parameter_set_versions SET status = 'RELEASED', released_at = NOW(), released_by = '$SETUP_ID' " +
                "WHERE version = 1 AND parameter_set_id = ${setIdSql(name)}",
        )
        sql("UPDATE parameter_sets SET current_version = 1 WHERE name = '$name' AND workspace_id = '$WORKSPACE_ID'")
    }

    private fun seedBoard(
        id: String,
        set: String?,
        version: Int,
    ) {
        val name = "$BOUND_FOLDER/b${id.takeLast(3)}"
        val pinned = set?.let { """"parameter_set":{"name":"$it","version":$version},""" }.orEmpty()
        val body =
            """{"display_name":"$name",$pinned""" +
                """"sources":[{"name":"s1","pipeline":{"name":"$PIPELINE","version":1},"parameters":{}}],""" +
                """"visualizations":[{"name":"v1","type":"visualization","visualization":{"name":"$VIZ","version":1},""" +
                """"inputs":{"main":{"source":"s1"}}}],"layout":{}}"""
        sql(
            "INSERT INTO dashboards (id, workspace_id, name, display_name, description, current_version, created_by) " +
                "VALUES ('$id', '$WORKSPACE_ID', '$name', '$name', '', 1, '$SETUP_ID')",
        )
        sql(
            "INSERT INTO dashboard_versions (dashboard_id, version, body_json, status, body_hash, released_at, released_by, " +
                "created_by) VALUES ('$id', 1, '$body'::jsonb, 'RELEASED', 'seeded-$id', NOW(), '$SETUP_ID', '$SETUP_ID')",
        )
    }

    private fun bindKey() {
        val bound =
            admin()
                .contentType(ContentType.JSON)
                .body("""{"api_key_id": "${DASHBOARD_KEY.id}", "name_prefix": "$BOUND_FOLDER"}""")
                .post("/api/v1/dashboards/bindings")
        withClue(bound.asString().take(EXCERPT)) { bound.statusCode shouldBe 201 }
    }

    private fun picker(
        name: String,
        template: String,
        multi: Boolean = false,
        dependsOn: List<String> = emptyList(),
    ): Map<String, Any?> =
        mapOf(
            "name" to name,
            "label" to name,
            "type" to "STRING",
            "kind" to "SELECT",
            "cardinality" to if (multi) "MULTI" else "SINGLE",
            "depends_on" to dependsOn,
            "source" to mapOf("template" to mapOf("id" to template, "version" to 1), "datasource" to DATASOURCE),
        )

    private fun input(name: String): Map<String, Any?> = mapOf("name" to name, "label" to name, "type" to "STRING", "kind" to "INPUT")

    // ------------------------------------------------------------------------- harness: requests and SQL

    private fun request(): RequestSpecification = RestAssured.given().port(port)

    private fun keyed(): RequestSpecification = request().header("DP-API-Key", DASHBOARD_KEY.plaintext)

    private fun session(role: String): () -> RequestSpecification =
        { request().asSession(E2eSession.jwt(E2E_SECRET, USERS.getValue(role), "$role@dbound.test", WORKSPACE)) }

    private fun admin(): RequestSpecification = request().asSession(E2eSession.jwt(E2E_SECRET, SETUP_ID, "setup@dbound.test", WORKSPACE))

    private fun target(): RequestSpecification = request().asSession(E2eSession.jwt(E2E_SECRET, SETUP_ID, "setup@dbound.test", TARGET))

    private fun setIdSql(name: String) = "(SELECT id FROM parameter_sets WHERE name = '$name' AND workspace_id = '$WORKSPACE_ID')"

    private fun setId(name: String): String =
        rows("SELECT id::text AS i FROM parameter_sets WHERE name = '$name' AND workspace_id = '$WORKSPACE_ID'").single().getValue("i")

    private fun sql(statement: String) {
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection.createStatement().use { it.execute(statement) }
        }
    }

    private fun count(query: String): Int = rows(query.replace("COUNT(*)", "COUNT(*) AS n")).single().getValue("n").toInt()

    private fun rows(query: String): List<Map<String, String>> =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection.createStatement().executeQuery(query).use { rs ->
                val meta = rs.metaData
                val out = mutableListOf<Map<String, String>>()
                while (rs.next()) out.add((1..meta.columnCount).associate { meta.getColumnLabel(it) to (rs.getString(it) ?: "NULL") })
                out
            }
        }

    private val postgres get() = SharedE2e.postgres
    private val source = SharedE2e.scratchDatabase("dbound_source")
    private val observer = URI(source.jdbcUrl.removePrefix("jdbc:")).let { PgWireObserver(it.host, it.port) }

    companion object {
        private const val EXCERPT = 600
        private const val WAIT_SECONDS = 30L
        private const val POLL_MILLIS = 50L
        private const val HEADER = "DP-End-User-Id"
        private const val END_USER_ID = "end_user_id"
        private const val PARAMETERS = "parameters"
        private const val REFRESH = "visualizations"
        private const val END_USER_REQUIRED = "parameter.evaluate.end_user_required"
        private const val FALLBACK_SENTENCE =
            "This choice couldn't be loaded. Try again; if it keeps happening, tell the application's team."
        private const val DRIVER_MARKER = "DRIVER-MARK-5e1"
        private const val IDENTITY_MARKER = "IDENTITY-MARK-9c7"
        private const val REGION_MARKER = "REGION-TRACE-4d2"
        private const val REGIONS_MARK = "'north'"
        private const val CARD_MARK = "card-everyone-61"
        private const val HOLD_MARK = "held-at-selector-83"
        private const val BEFORE_EDIT = "SELECT 'before' AS value, 'before' AS display_value, FALSE AS is_default ORDER BY 1"
        private const val AFTER_EDIT =
            "SELECT child AS value, child AS display_value, FALSE AS is_default FROM kids WHERE parent = :end_user_id ORDER BY 1"

        private const val WORKSPACE = "dbound"
        private const val WORKSPACE_ID = "e1356000-0000-0000-0000-000000000001"
        private const val TARGET = "dbound_target"
        private const val TARGET_ID = "e1356000-0000-0000-0000-000000000002"
        private const val DATASOURCE = "dbound-src"
        private const val VIZ = "dbound/charts/who"
        private const val PIPELINE = "dbound/pipelines/plain"
        private const val PLAIN_TEMPLATE = "dbound/templates/plain.sql"
        private const val BOUND_FOLDER = "dbound/boards"
        private const val SUPER_ADMIN = "super_admin"
        private const val SETUP_ID = "e1356100-0000-0000-0000-000000000009"
        private const val MISSING_VERSION = 9

        private const val MY_CHILDREN = "dbound/templates/my_children.sql"
        private const val REGIONS = "dbound/templates/regions.sql"
        private const val TRACE_FAILS = "dbound/templates/trace_fails.sql"
        private const val HOLD_TEMPLATE = "dbound/templates/held.sql"
        private const val ECHO_REGION = "dbound/templates/echo_region.sql"

        // #1135 r4 F1: the corrected readings, each a template the route, the trial and the translator all agree on.
        private const val ASSIGNED_READER = "dbound/templates/assigned_reader.sql"
        private const val DISABLED_NONREADER = "dbound/templates/disabled_nonreader.sql"
        private const val UNCONSTRAINED = "dbound/templates/unconstrained.sql"
        private const val JSON_OPERATORS = "dbound/templates/json_operators.sql"
        private val R4_TEMPLATES =
            mapOf(
                // A captured fragment: the save-time rule refuses `<#assign f = "...end_user_id...">` then `\${f}` (a
                // literal assignment naming the guarded key taints its target), and admits the captured block.
                ASSIGNED_READER to
                    "<#assign f>parent = :end_user_id</#assign>" +
                    "SELECT child AS value, child AS display_value, FALSE AS is_default FROM kids WHERE \${f} ORDER BY 1",
                DISABLED_NONREADER to
                    "SELECT child AS value, child AS display_value, FALSE AS is_default FROM kids WHERE parent = 'alice'" +
                    "<#if false> AND parent = :end_user_id</#if> ORDER BY 1",
                UNCONSTRAINED to "SELECT \${column!\"child\"} AS value, child AS display_value, FALSE AS is_default FROM kids ORDER BY 1",
                JSON_OPERATORS to
                    "SELECT 'json-ok' AS value, 'ok' AS display_value, FALSE AS is_default " +
                    "FROM (SELECT CAST('{\"k\":1}' AS jsonb) AS doc) d " +
                    "WHERE doc ?? 'k' AND doc ??| array['k'] AND doc ??& array['k'] AND CAST(:region AS TEXT) IS NOT NULL ORDER BY 1",
            )
        private const val ASSIGNED_SET = "dbound/sets/assigned"
        private const val DISABLED_SET = "dbound/sets/disabled"
        private const val UNCONSTRAINED_SET = "dbound/sets/unconstrained"
        private const val JSON_SET = "dbound/sets/json"
        private const val ASSIGNED_BOARD = "e1356200-0000-0000-0000-000000000006"
        private const val DISABLED_BOARD = "e1356200-0000-0000-0000-000000000007"
        private const val UNCONSTRAINED_BOARD = "e1356200-0000-0000-0000-000000000008"
        private const val JSON_BOARD = "e1356200-0000-0000-0000-000000000009"
        private const val DRAFT_TEMPLATE = "dbound/templates/draft.sql"

        private const val READER_SET = "dbound/sets/children"
        private const val PLAIN_SET = "dbound/sets/regions"
        private const val LEGACY_SET = "dbound/sets/legacy"
        private const val TRACE_SET = "dbound/sets/trace"
        private const val HOLD_SET = "dbound/sets/held"
        private const val DRAFT_SET = "dbound/sets/draft"

        private const val READER_BOARD = "e1356200-0000-0000-0000-000000000001"
        private const val PLAIN_BOARD = "e1356200-0000-0000-0000-000000000002"
        private const val TRACE_BOARD = "e1356200-0000-0000-0000-000000000003"
        private const val NOSET_BOARD = "e1356200-0000-0000-0000-000000000004"
        private const val UNRESOLVED_BOARD = "e1356200-0000-0000-0000-000000000005"

        private val TEMPLATES =
            mapOf(
                MY_CHILDREN to
                    "SELECT child AS value, child AS display_value, FALSE AS is_default FROM kids WHERE parent = :end_user_id ORDER BY 1",
                REGIONS to "SELECT $REGIONS_MARK AS value, 'North' AS display_value, FALSE AS is_default ORDER BY 1",
                // The save-time trial binds the STRING samples and passes; a real end user fails the cast, and the driver's
                // message quotes the value it could not cast. `:region` is the non-identity bind the binder's TRACE line names.
                TRACE_FAILS to
                    "SELECT CASE WHEN CAST(:end_user_id AS TEXT) = 'sample' THEN 'ok' " +
                    "ELSE CAST(CAST(CAST(:end_user_id AS TEXT) || '-$DRIVER_MARKER' AS INTEGER) AS TEXT) END AS value, " +
                    "CAST(:region AS TEXT) AS display_value, FALSE AS is_default ORDER BY 1",
                HOLD_TEMPLATE to "SELECT '$HOLD_MARK' AS value, 'Held' AS display_value, FALSE AS is_default ORDER BY 1",
                ECHO_REGION to "SELECT CAST(:region AS TEXT) AS value, 'echo' AS display_value, FALSE AS is_default ORDER BY 1",
            )

        private const val INTERPOLATED = "template.validation.parameter_interpolated"
        private const val GUARDIAN_UUID = "6f1c2d3e-4a5b-4c6d-8e7f-9a0b1c2d3e4f"
        private const val STANDING_RULE =
            "A value chosen in a browser is a request, never proof. When rows depend on the person, the query checks the request " +
                "against a value the host's backend sets and returns no rows otherwise."

        /** The selector every closure case shares (its import, aliased `w`, is declared): its own body never names the end user. */
        private const val CLOSURE_SELECTOR =
            "SELECT child AS value, child AS display_value, FALSE AS is_default FROM kids WHERE <@w.where/> ORDER BY 1"

        /** Each use sits in a branch the trial never takes: `region` is absent from the save-time sample context. */
        private val CLOSURE_LIBRARIES =
            mapOf(
                "conditional" to "<#macro where><#if region?? && end_user_id??>parent = :end_user_id<#else>1 = 1</#if></#macro>",
                "interpolation" to "<#macro where><#if region??>parent = '\${end_user_id}'<#else>1 = 1</#if></#macro>",
                // #1135 r4 F2 — the structural forms the r3 scanner missed, each dormant behind `region??` as above.
                "switch" to
                    "<#macro where><#if region??><#switch end_user_id!\"\"><#case \"x\">parent = :end_user_id<#break>" +
                    "<#default>1 = 1</#switch><#else>1 = 1</#if></#macro>",
                "alias" to
                    "<#macro where><#assign who = end_user_id!\"\"><#if region?? && who?has_content>parent = :end_user_id" +
                    "<#else>1 = 1</#if></#macro>",
                "macro_default" to
                    "<#macro where who=end_user_id!\"\"><#if region?? && who?has_content>parent = :end_user_id" +
                    "<#else>1 = 1</#if></#macro>",
                "list_driver" to
                    "<#macro where><#if region??><#list (end_user_id!\"\")?split(\",\") as p>parent = :end_user_id" +
                    "<#sep> OR </#list><#else>1 = 1</#if></#macro>",
            )

        private val ROLES = listOf("viewer", "author", "promoter", "workspace_admin", SUPER_ADMIN)
        private val USERS = ROLES.withIndex().associate { (i, role) -> role to "e1356100-0000-0000-0000-00000000000${i + 1}" }

        private val DASHBOARD_KEY = E2eAuth.generateKey("dbound-dashboard", ownerId = "e1356300-0000-0000-0000-000000000001")
        private val MCP_AUTHOR = E2eAuth.generateKey("dbound-mcp-author", ownerId = "e1356300-0000-0000-0000-000000000002")
        private val MCP_ADMIN = E2eAuth.generateKey("dbound-mcp-admin", ownerId = "e1356300-0000-0000-0000-000000000003")
        private val MCP_PROMOTER = E2eAuth.generateKey("dbound-mcp-promoter", ownerId = "e1356300-0000-0000-0000-000000000004")

        /** The MCP key roles of `parameter_set.evaluate`'s row: author and workspace admin reach the tool; promoter does not. */
        private val MCP_ROLES = listOf(MCP_AUTHOR to "author", MCP_ADMIN to "ws_admin", MCP_PROMOTER to "promoter")

        private val KEYS =
            listOf(
                Triple(DASHBOARD_KEY, "dashboard", "dashboard_viewer"),
                Triple(MCP_AUTHOR, "mcp", "author"),
                Triple(MCP_ADMIN, "mcp", "workspace_admin"),
                Triple(MCP_PROMOTER, "mcp", "promoter"),
            )

        private val E2E_SECRET = E2eSession.newSecret()

        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) {
            registry.add("management.server.port") { "0" }
            registry.add("spring.datasource.url") { SharedE2e.postgres.jdbcUrl }
            registry.add("spring.datasource.username") { SharedE2e.postgres.username }
            registry.add("spring.datasource.password") { SharedE2e.postgres.password }
            registry.add("datapipelines.redis.password") { "" }
            registry.add("datapipelines.redis.host") { SharedE2e.redis.host }
            registry.add("datapipelines.redis.port") { SharedE2e.redisPort }
            registry.add("datapipelines.jwt.secret") { E2E_SECRET }
            registry.add("datapipelines.db.encryption-key") { E2eSession.newSecret() }
            registry.add("datapipelines.auth.base-url") { "http://localhost:8080" }
            registry.add("datapipelines.auth.local.enabled") { "true" }
        }
    }
}

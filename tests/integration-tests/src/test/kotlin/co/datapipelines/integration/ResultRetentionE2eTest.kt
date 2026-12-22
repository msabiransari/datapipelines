package co.datapipelines.integration

import co.datapipelines.integration.E2eSession.asSession
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.comparables.shouldBeBetween
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.response.Response
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalManagementPort
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.core.env.Environment
import org.springframework.test.context.TestPropertySource
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

private const val BINDINGS = "datapipelines.result.retention-bindings.[aaaaaaaa-1287-4000-8000-000000000001]"

/**
 * Full-application black-box E2E verification for #1287 (R01 — Configure result reuse separately
 * from retention) against real PostgreSQL + real Redis (System-only; zero Business tables).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
@TestPropertySource(
    properties = [
        "management.endpoints.web.exposure.include=health,metrics",
        "datapipelines.endpoints.mutations-enabled=true",
        "datapipelines.result.extended-enabled=true",
        // 2 MiB instead of the stock 100 MB: one context then proves both the 100,000-row page clamp (about 0.7 MB)
        // and the byte cap (2.5 MB) without streaming 100 MB. The stock value is pinned by ResultPropertiesBindingTest.
        "datapipelines.result.max-size-bytes=2097152",
        // #1287 local retention bindings for the startup-bound workspace
        "$BINDINGS.[test/b_long].data-class=approved",
        "$BINDINGS.[test/b_long].allowed-profiles[0]=LONG",
        "$BINDINGS.[test/b_ext].data-class=approved",
        "$BINDINGS.[test/b_ext].allowed-profiles[0]=EXTENDED",
        "$BINDINGS.[test/b_rollback].data-class=approved",
        "$BINDINGS.[test/b_rollback].allowed-profiles[0]=LONG",
        "$BINDINGS.[test/b_long_slow].data-class=approved",
        "$BINDINGS.[test/b_long_slow].allowed-profiles[0]=LONG",
        "$BINDINGS.[test/b_long_write].data-class=approved",
        "$BINDINGS.[test/b_long_write].allowed-profiles[0]=LONG",
        "$BINDINGS.[test/b_withdrawn].data-class=approved",
        "$BINDINGS.[test/b_withdrawn].allowed-profiles[0]=LONG",
    ],
)
@Suppress("TooManyFunctions", "LargeClass")
class ResultRetentionE2eTest : SharedOneProviderOidcE2eBase() {
    @LocalServerPort
    private var port: Int = 0

    @LocalManagementPort
    private var managementPort: Int = 0

    @Autowired
    private lateinit var environment: Environment

    private val mapper = ObjectMapper()
    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
    private val rpcIds = AtomicInteger(1)

    private lateinit var boundWorkspaceId: UUID
    private lateinit var unboundWorkspaceId: UUID
    private lateinit var adminUserId: UUID
    private lateinit var boundSession: String
    private lateinit var unboundSession: String
    private lateinit var boundMcpKey: E2eAuth.SeededKey
    private lateinit var boundEndpointKey: E2eAuth.SeededKey
    private lateinit var longPipelineId: String
    private lateinit var longPipelineHash: String
    private lateinit var cachePipelineId: String

    @Test
    @Order(1)
    fun `seed System-only workspaces, identities, keys, and SQL templates`() {
        E2eClean.beforeSeeding()
        boundWorkspaceId = BOUND_WORKSPACE_ID
        seedBoundWorkspaceAndUsers()
        createRuntimeUnboundWorkspace()
        createAndReleaseTemplate(boundSession, "test/row.sql", "SELECT 1 AS n, 'ok' AS label")
        createAndReleaseTemplate(unboundSession, "test/row.sql", "SELECT 1 AS n, 'ok' AS label")
    }

    @Test
    @Order(2)
    fun `runtime workspace without bindings verifies canonical hashes, normal runs, and LONG or EXTENDED refusals`() {
        val omitted = createPipeline(unboundSession, "test/u_omitted", resultJson = null)
        val cacheFalse = createPipeline(unboundSession, "test/u_cache_false", resultJson = """{"cache": false}""")
        val cacheTrue = createPipeline(unboundSession, "test/u_cache_true", resultJson = """{"cache": true}""")
        val explicitShort = createPipeline(unboundSession, "test/u_short", resultJson = """{"retention": "SHORT"}""")
        val cacheShort = createPipeline(unboundSession, "test/u_cache_short", resultJson = """{"cache": true, "retention": "SHORT"}""")
        val standard = createPipeline(unboundSession, "test/u_standard", resultJson = """{"retention": "STANDARD"}""")
        val longDraft = createPipeline(unboundSession, "test/u_long", resultJson = """{"retention": "LONG"}""")
        val extDraft = createPipeline(unboundSession, "test/u_ext", resultJson = """{"retention": "EXTENDED"}""")

        // Canonical JSONB storage & hash neutrality: omitted == {"cache": false}, distinct from {"cache": true} and explicit SHORT.
        val omittedBody = loadStoredBody(omitted.id)
        val cacheFalseBody = loadStoredBody(cacheFalse.id)
        val cacheTrueBody = loadStoredBody(cacheTrue.id)
        val explicitShortBody = loadStoredBody(explicitShort.id)
        omittedBody.path("settings").has("result") shouldBe false
        cacheFalseBody.path("settings").has("result") shouldBe false
        cacheTrueBody.path("settings").path("result").toString() shouldBe """{"cache":true}"""
        explicitShortBody.path("settings").path("result").toString() shouldBe """{"retention":"SHORT"}"""
        val sameNameOmittedHash = updateDraft(unboundSession, omitted.id, "test/u_omitted", omitted.hash, """{"cache": false}""")
        sameNameOmittedHash shouldBe omitted.hash

        // Normal class SHORT & STANDARD run immediately in runtime workspace without prior bindings.
        executeSse(unboundSession, explicitShort.id, ttlHeader = listOf("1800")).ttlSeconds shouldBe 300L
        executeSse(unboundSession, cacheShort.id, ttlHeader = listOf("1800")).ttlSeconds shouldBe 300L
        executeSse(unboundSession, standard.id, ttlHeader = listOf("120")).ttlSeconds shouldBe 3600L

        // Unapproved LONG & EXTENDED drafts refuse release (400), execute (503), and import (409 before persistence).
        releaseRaw(unboundSession, longDraft.id, longDraft.hash).let { res ->
            res.statusCode shouldBe 400
            res.jsonPath().getString("error.code") shouldBe "pipeline.validation.result_policy_invalid"
        }
        executeRawStatus(unboundSession, longDraft.id).let { (status, code) ->
            status shouldBe 503
            code shouldBe "result.policy_unavailable"
        }
        executeRawStatus(unboundSession, extDraft.id).let { (status, code) ->
            status shouldBe 503
            code shouldBe "result.policy_unavailable"
        }

        val importRefusal =
            given()
                .port(port)
                .contentType(ContentType.JSON)
                .asSession(unboundSession)
                .body(pipelineBody("test/u_imported_long", """{"retention": "LONG"}"""))
                .`when`()
                .post("/api/v1/pipelines/import")
        importRefusal.statusCode shouldBe 409
        importRefusal.jsonPath().getString("error.code") shouldBe "pipeline.import.result_policy_conflict"
        countPipelinesByName(unboundWorkspaceId, "test/u_imported_long") shouldBe 0
    }

    @Test
    @Order(3)
    fun `header clamping, malformed and conflicting fallback, and header 1800 across all six A1 rows plus EXTENDED`() {
        val omitted = createPipeline(boundSession, "test/b_omitted", resultJson = null)
        val cacheFalse = createPipeline(boundSession, "test/b_cache_false", resultJson = """{"cache": false}""")
        val cacheTrue = createPipeline(boundSession, "test/b_cache_true", resultJson = """{"cache": true}""")
        val explicitShort = createPipeline(boundSession, "test/b_short", resultJson = """{"retention": "SHORT"}""")
        val cacheShort = createPipeline(boundSession, "test/b_cache_short", resultJson = """{"cache": true, "retention": "SHORT"}""")
        val boundLong = createPipeline(boundSession, "test/b_long", resultJson = """{"retention": "LONG"}""")
        val boundExt = createPipeline(boundSession, "test/b_ext", resultJson = """{"retention": "EXTENDED"}""")
        cachePipelineId = cacheTrue.id
        longPipelineId = boundLong.id
        longPipelineHash = boundLong.hash

        // Omitted result: default 300, low clamp 60, high clamp 3600, malformed -> 300, conflicting -> 300.
        executeSse(boundSession, omitted.id).ttlSeconds shouldBe 300L
        executeSse(boundSession, omitted.id, ttlHeader = listOf("1")).ttlSeconds shouldBe 60L
        executeSse(boundSession, omitted.id, ttlHeader = listOf("999999")).ttlSeconds shouldBe 3600L
        executeSse(boundSession, omitted.id, ttlHeader = listOf("not-a-number")).ttlSeconds shouldBe 300L
        executeSse(boundSession, omitted.id, ttlHeader = listOf("1800", "60")).ttlSeconds shouldBe 300L

        // Header 1800 across all 6 A.1 rows + EXTENDED.
        executeSse(boundSession, omitted.id, ttlHeader = listOf("1800")).ttlSeconds shouldBe 1800L
        executeSse(boundSession, cacheFalse.id, ttlHeader = listOf("1800")).ttlSeconds shouldBe 1800L
        executeSse(boundSession, cacheTrue.id, ttlHeader = listOf("1800")).ttlSeconds shouldBe 300L
        executeSse(boundSession, explicitShort.id, ttlHeader = listOf("1800")).ttlSeconds shouldBe 300L
        executeSse(boundSession, cacheShort.id, ttlHeader = listOf("1800")).ttlSeconds shouldBe 300L
        executeSse(boundSession, boundLong.id, ttlHeader = listOf("1800")).ttlSeconds shouldBe 86_400L
        executeSse(boundSession, boundExt.id, ttlHeader = listOf("1800")).ttlSeconds shouldBe 604_800L

        // Independent row & byte limits stay untouched.
        environment.getProperty("datapipelines.result.page-size-rows") shouldBe "1000"
        environment.getProperty("datapipelines.result.page-max-rows") shouldBe "100000"
        environment.getProperty("datapipelines.result.max-size-bytes") shouldBe "2097152"
    }

    @Test
    @Order(4)
    fun `R01 cache true computes twice independently and child retention never overrides root`() {
        val run1 = executeSse(boundSession, cachePipelineId)
        val run2 = executeSse(boundSession, cachePipelineId)
        run1.executionId shouldNotBe run2.executionId
        // Both pages readable via cursor endpoint (each computed independently under its own execution id).
        given()
            .port(port)
            .asSession(boundSession)
            .`when`()
            .get("/api/v1/executions/${run1.executionId}/result")
            .then()
            .statusCode(200)
        given()
            .port(port)
            .asSession(boundSession)
            .`when`()
            .get("/api/v1/executions/${run2.executionId}/result")
            .then()
            .statusCode(200)

        // Release boundLong (LONG = 86400s) and compose it as a child of a SHORT parent!
        releaseRaw(boundSession, longPipelineId, longPipelineHash).statusCode shouldBe 200
        val parent = createParentPipeline(boundSession, "test/b_parent", "test/b_long", """{"retention": "SHORT"}""")
        val parentRun = executeSse(boundSession, parent.id, ttlHeader = listOf("1800"))
        // Parent's SHORT (300s) wins over child's LONG (86400s); child did NOT write a second result!
        parentRun.ttlSeconds shouldBe 300L
        val childExecId = findChildExecutionId(UUID.fromString(parentRun.executionId))
        val childExec =
            given()
                .port(port)
                .asSession(boundSession)
                .`when`()
                .get("/api/v1/executions/$childExecId")
                .then()
                .statusCode(200)
                .extract()
                .jsonPath()
        childExec.get<Any?>("data.result_row_count") shouldBe null
        childExec.get<Any?>("data.result_size_bytes") shouldBe null

        // Running child as its OWN root honors its own LONG (86400s)!
        executeSse(boundSession, longPipelineId, ttlHeader = listOf("1800")).ttlSeconds shouldBe 86_400L
    }

    @Test
    @Order(5)
    fun `published GET endpoint, published POST mutation, and MCP initial plus replay honor stored policy TTL`() {
        // Publish GET endpoint pinning test/b_long v1 (LONG = 86400s)
        publishAndReleaseEndpoint(boundSession, "/r01/v1/long-get", "GET", "test/b_long", 1)
        val getResp =
            given()
                .port(port)
                .header("DP-API-Key", boundEndpointKey.plaintext)
                .header("DP-Result-TTL-Seconds", "1800")
                .`when`()
                .get("/api/r01/v1/long-get")
        withClue(getResp.asString().take(400)) { getResp.statusCode shouldBe 200 }
        getResp.jsonPath().getLong("ttl_seconds") shouldBe 86_400L

        // Publish POST mutation pinning test/b_long v1 and verify admission + idempotent replay!
        val postEndpointId = publishAndReleaseEndpoint(boundSession, "/r01/v1/long-post", "POST", "test/b_long", 1)
        grantEndpointKey("/r01/v1/long-post", "POST", UUID.fromString(postEndpointId))
        val idemKey = "mut-${UUID.randomUUID()}"
        val firstMut =
            given()
                .port(port)
                .header("DP-API-Key", boundEndpointKey.plaintext)
                .header("Idempotency-Key", idemKey)
                .header("DP-Result-TTL-Seconds", "1800")
                .`when`()
                .post("/api/r01/v1/long-post")
        withClue(firstMut.asString().take(400)) { firstMut.statusCode shouldBe 200 }
        val mutExecId = firstMut.jsonPath().getString("execution_id")
        val replayMut =
            given()
                .port(port)
                .header("DP-API-Key", boundEndpointKey.plaintext)
                .header("Idempotency-Key", idemKey)
                .`when`()
                .post("/api/r01/v1/long-post")
        replayMut.statusCode shouldBe 200
        replayMut.jsonPath().getString("execution_id") shouldBe mutExecId
        replayMut.jsonPath().getString("expires_at") shouldBe firstMut.jsonPath().getString("expires_at")

        // MCP pipelines_execute: initial + idempotent replay both report stored ttl_seconds = 86400 (NOT 300)!
        val mcpIdem = "mcp-${UUID.randomUUID()}"
        val mcpFirst = mcpExecute(longPipelineId, mcpIdem)
        mcpFirst.path("ttl_seconds").asLong() shouldBe 86_400L
        val mcpReplay = mcpExecute(longPipelineId, mcpIdem)
        mcpReplay.path("execution_id").asText() shouldBe mcpFirst.path("execution_id").asText()
        mcpReplay.path("ttl_seconds").asLong() shouldBe 86_400L
        mcpReplay.path("expires_at").asText() shouldBe mcpFirst.path("expires_at").asText()
    }

    @Test
    @Order(6)
    fun `rollback drill and timing plus metrics verification`() {
        // Synthetic rollback drill: create v1 (omitted) -> release -> edit draft v2 (LONG) ->
        // discard draft back to v1 -> verify v1 honors caller header.
        val rb = createPipeline(boundSession, "test/b_rollback", resultJson = null)
        releaseRaw(boundSession, rb.id, rb.hash).statusCode shouldBe 200
        val rbDraftHash = updateDraft(boundSession, rb.id, "test/b_rollback", rb.hash, """{"retention": "LONG"}""")
        given()
            .port(port)
            .asSession(boundSession)
            .header("If-Match", rbDraftHash)
            .`when`()
            .post("/api/v1/pipelines/${rb.id}/draft/discard")
            .then()
            .statusCode(204)
        executeSse(boundSession, rb.id, ttlHeader = listOf("1800")).ttlSeconds shouldBe 1800L

        // Measured workload: 6 sequential + 2 concurrent (within default max-concurrent-fills=2) runs; capture p50/p95 + meters.
        val durationsMs = mutableListOf<Long>()
        repeat(6) {
            val t0 = System.nanoTime()
            executeSse(boundSession, cachePipelineId).ttlSeconds shouldBe 300L
            durationsMs += (System.nanoTime() - t0) / 1_000_000L
        }
        val pool = Executors.newFixedThreadPool(2)
        val concurrentTimes =
            (1..2)
                .map {
                    pool.submit(
                        Callable {
                            val t0 = System.nanoTime()
                            executeSse(boundSession, cachePipelineId).ttlSeconds shouldBe 300L
                            (System.nanoTime() - t0) / 1_000_000L
                        },
                    )
                }.map { it.get() }
        pool.shutdown()
        val sorted = (durationsMs + concurrentTimes).sorted()
        val p50 = sorted[sorted.size / 2]
        val p95 = sorted[(sorted.size * 95) / 100]
        sorted.shouldNotBeEmpty()
        val storedCount = readMetricCount("datapipelines.result.writes", "outcome:stored")
        val refusedCount = readMetricCount("datapipelines.result.policy_refusals", null)
        withClue("stored_writes=$storedCount policy_refusals=$refusedCount") {
            (storedCount >= 10.0).shouldBeTrue()
            (refusedCount >= 2.0).shouldBeTrue()
        }
        println(
            "RESULT_RETENTION_TIMING_METRICS: count=${sorted.size} p50_ms=$p50 p95_ms=$p95 " +
                "max_ms=${sorted.last()} stored_writes=$storedCount policy_refusals=$refusedCount",
        )
    }

    @Test
    @Order(7)
    fun `a published GET answered 202 keeps the stored LONG expiry through status and result`() {
        registerCustomerDatabase()
        customerApi().template("test/slow.sql", "SELECT pg_sleep(1.5)::text AS waited, 42 AS n")
        createReleased("test/b_long_slow", LONG, listOf(customerApi().caller("q", "test/slow.sql")))
        publishAndReleaseEndpoint(boundSession, "/r01/v1/long-get-slow", "GET", "test/b_long_slow", 1, timeoutSeconds = 1)

        val accepted = endpointGet("/api/r01/v1/long-get-slow", ttlSeconds = 1_800)

        withClue(accepted.asString().take(400)) { accepted.statusCode shouldBe 202 }
        val executionId = accepted.jsonPath().getString("execution_id")
        secondsUntil(accepted.jsonPath().getString("expires_at")).shouldBeBetween(86_300L, 86_400L)

        val run = "/api/r01/v1/long-get-slow/executions/$executionId"
        awaitSuccess(run)
        val result = endpointGet("$run/result")
        withClue(result.asString().take(400)) { result.statusCode shouldBe 200 }
        val data = mapper.readTree(result.asString()).path("data")
        data.path("rows").toString() shouldBe """[["",42]]"""
        secondsUntil(data.path("expires_at").asText()).shouldBeBetween(86_300L, 86_400L)
        redisCli("TTL", "dp:result:$executionId:meta").toLong().shouldBeBetween(86_300L, 86_400L)
    }

    @Test
    @Order(8)
    fun `a published mutation that writes and returns rows honors its explicit LONG and replays without a second write`() {
        onCustomerDb { it.execute("CREATE TABLE r01_mut_log (id SERIAL PRIMARY KEY, note TEXT NOT NULL)") }
        val api = customerApi()
        api.template("test/write.sql", "INSERT INTO r01_mut_log(note) VALUES ('written')")
        api.template("test/count.sql", "SELECT COUNT(*) AS cnt FROM r01_mut_log")
        val nodes =
            listOf(api.deferredWrite("write", "test/write.sql", emptyList()), api.caller("count", "test/count.sql", listOf("write")))
        createReleased("test/b_long_write", LONG, nodes)
        val endpointId = publishAndReleaseEndpoint(boundSession, "/r01/v1/long-write", "POST", "test/b_long_write", 1)
        grantEndpointKey("/r01/v1/long-write", "POST", UUID.fromString(endpointId))
        val key = "write-${UUID.randomUUID()}"

        val first = endpointPost("/api/r01/v1/long-write", key, ttlSeconds = 1_800)
        val replay = endpointPost("/api/r01/v1/long-write", key)

        withClue(first.asString().take(400)) { first.statusCode shouldBe 200 }
        mapper.readTree(first.asString()).path("rows")[0][0].asText() shouldBe "1"
        val executionId = first.jsonPath().getString("execution_id")
        secondsUntil(first.jsonPath().getString("expires_at")).shouldBeBetween(86_300L, 86_400L)
        redisCli("TTL", "dp:result:$executionId:meta").toLong().shouldBeBetween(86_300L, 86_400L)
        withClue(replay.asString().take(400)) { replay.statusCode shouldBe 200 }
        replay.jsonPath().getString("execution_id") shouldBe executionId
        replay.jsonPath().getString("expires_at") shouldBe first.jsonPath().getString("expires_at")
        writtenRows() shouldBe 1
    }

    @Test
    @Order(9)
    fun `a policy-controlled result keeps the default page, the page clamp and the byte cap`() {
        val api = customerApi()
        api.template("test/rows_1200.sql", "SELECT g FROM generate_series(1, 1200) g")
        api.template("test/rows_100005.sql", "SELECT g FROM generate_series(1, 100005) g")
        api.template("test/too_big.sql", "SELECT repeat('x', 1024) AS filler FROM generate_series(1, 2500)")

        val default = runSse(boundSession, createPipelineOf("test/b_rows_default", SHORT, listOf(api.caller("q", "test/rows_1200.sql"))).id)
        val ready = default["data_ready"].shouldNotBeNull()
        assertPage(ready, rowCount = 1_000, totalRows = 1_200, hasMore = true)
        val id = ready.path("execution_id").asText()
        assertPage(resultPage(id, ""), rowCount = 1_000, totalRows = 1_200, hasMore = true)
        assertPage(resultPage(id, "?offset=1000"), rowCount = 200, totalRows = 1_200, hasMore = false)

        val large =
            executeSse(boundSession, createPipelineOf("test/b_rows_clamp", SHORT, listOf(api.caller("q", "test/rows_100005.sql"))).id)
        val clamped = resultPage(large.executionId, "?limit=250000")
        clamped.path("limit").asInt() shouldBe 100_000
        assertPage(clamped, rowCount = 100_000, totalRows = 100_005, hasMore = true)
        assertPage(resultPage(large.executionId, "?offset=100000"), rowCount = 5, totalRows = 100_005, hasMore = false)

        val tooBig = runSse(boundSession, createPipelineOf("test/b_too_big", SHORT, listOf(api.caller("q", "test/too_big.sql"))).id)
        val failed = tooBig["pipeline_failed"].shouldNotBeNull()
        failed.path("error").path("code").asText() shouldBe "result.too_large"
        val failedId = failed.path("execution_id").asText()
        redisCli("KEYS", "dp:result:$failedId*") shouldBe ""
        listOf("inflight", "retained").forEach { redisCli("ZSCORE", budgetKey(it), failedId) shouldBe "" }
        redisCli("ZCARD", budgetKey("inflight")) shouldBe "0"
        // Non-vacuous: the same index does hold the run that stored its rows.
        withClue("the stored run is charged") { (redisCli("ZSCORE", budgetKey("retained"), large.executionId) == "") shouldBe false }
    }

    @Test
    @Order(10)
    fun `an MCP replay after the policy was withdrawn returns the first run and a refused fresh start frees its key`() {
        val draft = createPipeline(boundSession, "test/b_withdrawn", resultJson = LONG)
        val (replayed, fresh) = List(2) { "mcp-${UUID.randomUUID()}" }
        val first = mcpExecute(draft.id, replayed)
        first.path("ttl_seconds").asLong() shouldBe 86_400L

        // The binding approves LONG only, so EXTENDED on the same working version is unapproved here.
        val withdrawn = updateDraft(boundSession, draft.id, "test/b_withdrawn", draft.hash, """{"retention": "EXTENDED"}""")
        val replay = mcpExecute(draft.id, replayed)
        replay.path("execution_id").asText() shouldBe first.path("execution_id").asText()
        replay.path("status").asText() shouldBe "SUCCESS"
        replay.path("ttl_seconds").asLong() shouldBe 86_400L
        mcpErrorCode(mcpExecute(draft.id, fresh)) shouldBe "result.policy_unavailable"

        updateDraft(boundSession, draft.id, "test/b_withdrawn", withdrawn, LONG)
        val restored = mcpExecute(draft.id, fresh)
        withClue(restored.toString().take(400)) { restored.path("status").asText() shouldBe "SUCCESS" }
        restored.path("execution_id").asText() shouldNotBe first.path("execution_id").asText()
    }

    @Test
    @Order(11)
    fun `a budget store that fails refuses every caller with 503 before any run and frees each key`() {
        val before = executionRows()
        val written = writtenRows()
        val (rest, mutation, mcp) = List(3) { "outage-${UUID.randomUUID()}" }
        val inflight = budgetKey("inflight")
        // A key of the wrong type makes the reservation script fail inside Redis, the way a broken store answers.
        redisCli("DEL", inflight)
        redisCli("SET", inflight, "not-a-sorted-set")
        try {
            listOf(
                restExecute(longPipelineId, rest),
                endpointGet("/api/r01/v1/long-get"),
                endpointPost("/api/r01/v1/long-write", mutation),
            ).forEach { refused ->
                withClue(refused.asString().take(400)) { refused.statusCode shouldBe 503 }
                refused.jsonPath().getString("error.code") shouldBe "result.storage_unavailable"
                refused.asString().contains("WRONGTYPE") shouldBe false
            }
            mcpErrorCode(mcpExecute(longPipelineId, mcp)) shouldBe "result.storage_unavailable"
            executionRows() shouldBe before
            writtenRows() shouldBe written
        } finally {
            redisCli("DEL", inflight)
        }

        // Each key was released: the same one now starts its run.
        withClue("REST") { sseEvents(restExecute(longPipelineId, rest).asString()).keys.contains("data_ready").shouldBeTrue() }
        endpointPost("/api/r01/v1/long-write", mutation).statusCode shouldBe 200
        mcpExecute(longPipelineId, mcp).path("status").asText() shouldBe "SUCCESS"
        executionRows() shouldBe before + 3
        writtenRows() shouldBe written + 1
    }

    private fun readMetricCount(
        name: String,
        tag: String?,
    ): Double {
        val query = if (tag == null) "" else "?tag=$tag"
        val req =
            HttpRequest
                .newBuilder(URI.create("http://localhost:$managementPort/actuator/metrics/$name$query"))
                .header("Cookie", "${E2eSession.COOKIE}=$boundSession")
                .GET()
                .build()
        val resp = http.send(req, HttpResponse.BodyHandlers.ofString())
        withClue("metric=$name status=${resp.statusCode()} body=${resp.body().take(300)}") {
            resp.statusCode() shouldBe 200
        }
        val tree = mapper.readTree(resp.body())
        return tree["measurements"].first { it["statistic"].asText() == "COUNT" }["value"].asDouble()
    }

    // -----------------------------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------------------------

    private fun customerApi() = CommitScenarioApi(port, boundSession, CUSTOMER_SOURCE)

    private fun registerCustomerDatabase() = customerApi().registerDatasource(customerDb.jdbcUrl, customerDb.username, customerDb.password)

    private fun <T> onCustomerDb(block: (java.sql.Statement) -> T): T =
        DriverManager.getConnection(customerDb.jdbcUrl, customerDb.username, customerDb.password).use { conn ->
            conn.createStatement().use(block)
        }

    private fun writtenRows(): Int =
        onCustomerDb { statement ->
            statement.executeQuery("SELECT COUNT(*) FROM r01_mut_log").use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }

    private fun executionRows(): Int =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { conn ->
            conn.createStatement().use { statement ->
                statement.executeQuery("SELECT COUNT(*) FROM pipeline_executions").use { rs ->
                    rs.next()
                    rs.getInt(1)
                }
            }
        }

    /** A draft pipeline over [nodes] declaring [resultJson]. */
    private fun createPipelineOf(
        name: String,
        resultJson: String,
        nodes: List<Map<String, Any?>>,
    ): CreatedPipeline {
        val body =
            mapOf(
                "schema_version" to 1,
                "name" to name,
                "display_name" to name,
                "description" to "test pipeline",
                "parameters" to emptyMap<String, Any?>(),
                "settings" to mapOf("tempdb" to mapOf("engine" to "H2"), "result" to mapper.readTree(resultJson)),
                "nodes" to nodes,
            )
        val resp =
            given()
                .port(port)
                .contentType(ContentType.JSON)
                .asSession(boundSession)
                .body(mapper.writeValueAsString(body))
                .`when`()
                .post("/api/v1/pipelines")
        withClue(resp.asString().take(400)) { resp.statusCode shouldBe 201 }
        return CreatedPipeline(resp.jsonPath().getString("data.id"), resp.jsonPath().getString("data.body_hash"))
    }

    private fun createReleased(
        name: String,
        resultJson: String,
        nodes: List<Map<String, Any?>>,
    ) {
        val created = createPipelineOf(name, resultJson, nodes)
        val released = releaseRaw(boundSession, created.id, created.hash)
        withClue(released.asString().take(400)) { released.statusCode shouldBe 200 }
    }

    private fun endpointGet(
        path: String,
        ttlSeconds: Int? = null,
    ): Response {
        val request = given().port(port).header("DP-API-Key", boundEndpointKey.plaintext)
        ttlSeconds?.let { request.header("DP-Result-TTL-Seconds", it) }
        return request.`when`().get(path)
    }

    private fun endpointPost(
        path: String,
        idempotencyKey: String,
        ttlSeconds: Int? = null,
    ): Response {
        val request =
            given()
                .port(port)
                .header("DP-API-Key", boundEndpointKey.plaintext)
                .header("Idempotency-Key", idempotencyKey)
        ttlSeconds?.let { request.header("DP-Result-TTL-Seconds", it) }
        return request.`when`().post(path)
    }

    private fun restExecute(
        pipelineId: String,
        idempotencyKey: String,
    ): Response =
        given()
            .port(port)
            .contentType(ContentType.JSON)
            .asSession(boundSession)
            .header("Idempotency-Key", idempotencyKey)
            .body("""{"parameters": {}}""")
            .`when`()
            .post("/api/v1/pipelines/$pipelineId/execute")

    private fun awaitSuccess(statusPath: String) {
        val deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos()
        var status = ""
        while (status != "SUCCESS" && System.nanoTime() < deadline) {
            Thread.sleep(200)
            status = endpointGet(statusPath).jsonPath().getString("data.status").orEmpty()
        }
        withClue("status of $statusPath") { status shouldBe "SUCCESS" }
    }

    /** One page of a stored result over the cursor route, as its `data` object. */
    private fun resultPage(
        executionId: String,
        query: String,
    ): JsonNode {
        val resp =
            given()
                .port(port)
                .asSession(boundSession)
                .`when`()
                .get("/api/v1/executions/$executionId/result$query")
        withClue(resp.asString().take(300)) { resp.statusCode shouldBe 200 }
        return mapper.readTree(resp.asString()).path("data")
    }

    private fun assertPage(
        page: JsonNode,
        rowCount: Int,
        totalRows: Int,
        hasMore: Boolean,
    ) {
        page.path("rows").size() shouldBe rowCount
        page.path("row_count").asInt() shouldBe rowCount
        page.path("total_rows").asInt() shouldBe totalRows
        page.path("has_more").asBoolean() shouldBe hasMore
    }

    private fun secondsUntil(instant: String): Long = Duration.between(Instant.now(), Instant.parse(instant)).seconds

    private fun budgetKey(part: String): String = "dp:result:budget:{$boundWorkspaceId}:$part"

    private fun redisCli(vararg command: String): String {
        val result = SharedE2e.redis.execInContainer("redis-cli", *command)
        check(result.exitCode == 0) { "redis-cli ${command.first()} failed: ${result.stderr}" }
        return result.stdout.trim()
    }

    /** The catalogued code of a refused tool call; null for a run that answered. */
    private fun mcpErrorCode(payload: JsonNode): String? =
        (payload.path("error").takeIf { it.isObject } ?: payload).path("code").textValue()

    private data class CreatedPipeline(
        val id: String,
        val hash: String,
    )

    private data class SseOutcome(
        val executionId: String,
        val ttlSeconds: Long,
        val expiresAt: Instant,
    )

    private fun seedBoundWorkspaceAndUsers() {
        E2eSession.registerMetadataDb(postgres.jdbcUrl, postgres.username, postgres.password)
        adminUserId = UUID.randomUUID()
        val mcpKeyIdentity = UUID.randomUUID()
        val epKeyIdentity = UUID.randomUUID()
        boundMcpKey = E2eAuth.generateKey("r01-mcp", mcpKeyIdentity.toString())
        boundEndpointKey = E2eAuth.generateKey("r01-ep", epKeyIdentity.toString())
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { conn ->
            conn
                .prepareStatement(
                    "INSERT INTO workspaces (id, name, display_name) VALUES (?, 'r01-bound', 'R01 Bound') ON CONFLICT (id) DO NOTHING",
                ).use { ps ->
                    ps.setObject(1, boundWorkspaceId)
                    ps.executeUpdate()
                }
            conn
                .prepareStatement(
                    SharedE2e.withHumanDirectory(
                        "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) " +
                            "VALUES (?, 'r01-admin@test.local', 'R01 Admin', 'test', 'r01-admin-sub', TRUE, TRUE)",
                    ),
                ).use { ps ->
                    ps.setObject(1, adminUserId)
                    ps.executeUpdate()
                }
            conn
                .prepareStatement(
                    "INSERT INTO workspace_members (workspace_id, user_id, role) VALUES (?, ?, 'workspace_admin')",
                ).use { ps ->
                    ps.setObject(1, boundWorkspaceId)
                    ps.setObject(2, adminUserId)
                    ps.executeUpdate()
                }
            seedServiceApiKey(conn, mcpKeyIdentity, "r01-mcp-key", boundMcpKey, "mcp", "workspace_admin")
            seedServiceApiKey(conn, epKeyIdentity, "r01-ep-key", boundEndpointKey, "endpoint", "api_caller")
        }
        grantEndpointKey("/r01/v1", "GET", null)
        boundSession = E2eSession.jwt(JWT_SECRET, adminUserId.toString(), "r01-admin@test.local", "r01-bound")
    }

    private fun seedServiceApiKey(
        conn: java.sql.Connection,
        identity: UUID,
        label: String,
        key: E2eAuth.SeededKey,
        kind: String,
        role: String,
    ) {
        conn
            .prepareStatement(
                "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin, kind) " +
                    "VALUES (?, ?, ?, 'key', ?, TRUE, FALSE, 'service')",
            ).use { ps ->
                ps.setObject(1, identity)
                ps.setString(2, "$label@key.local")
                ps.setString(3, label)
                ps.setString(4, identity.toString())
                ps.executeUpdate()
            }
        conn
            .prepareStatement(
                "INSERT INTO api_keys (id, user_id, created_by, name, key_hash, workspace_id, kind, role) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            ).use { ps ->
                ps.setString(1, key.id)
                ps.setObject(2, identity)
                ps.setObject(3, adminUserId)
                ps.setString(4, key.name)
                ps.setString(5, key.hash)
                ps.setObject(6, boundWorkspaceId)
                ps.setString(7, kind)
                ps.setString(8, role)
                ps.executeUpdate()
            }
    }

    private fun grantEndpointKey(
        pathPrefix: String,
        method: String,
        endpointId: UUID?,
    ) {
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { conn ->
            conn
                .prepareStatement(
                    "INSERT INTO endpoint_key_bindings (path_prefix, api_key_id, workspace_id, created_by, method, endpoint_id) " +
                        "VALUES (?, ?, ?, ?, ?, ?)",
                ).use { ps ->
                    ps.setString(1, pathPrefix)
                    ps.setString(2, boundEndpointKey.id)
                    ps.setObject(3, boundWorkspaceId)
                    ps.setObject(4, adminUserId)
                    ps.setString(5, method)
                    ps.setObject(6, endpointId)
                    ps.executeUpdate()
                }
        }
    }

    private fun createRuntimeUnboundWorkspace() {
        val slug = "r01-runtime-${UUID.randomUUID().toString().take(8)}"
        val resp =
            given()
                .port(port)
                .contentType(ContentType.JSON)
                .asSession(boundSession)
                .body("""{"name": "$slug", "display_name": "R01 Runtime"}""")
                .`when`()
                .post("/api/v1/workspaces")
        withClue(resp.asString().take(300)) { resp.statusCode shouldBe 201 }
        val wsIdStr =
            resp.jsonPath().getString("data.id")
                ?: resp.jsonPath().getString("data.workspace_id")
                ?: resp.jsonPath().getString("id")
        unboundWorkspaceId =
            wsIdStr?.let(UUID::fromString)
                ?: DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { conn ->
                    conn.prepareStatement("SELECT id FROM workspaces WHERE name = ?").use { ps ->
                        ps.setString(1, slug)
                        ps.executeQuery().use { rs ->
                            rs.next()
                            rs.getObject(1, UUID::class.java)
                        }
                    }
                }
        unboundSession = E2eSession.jwt(JWT_SECRET, adminUserId.toString(), "r01-admin@test.local", slug)
    }

    private fun createAndReleaseTemplate(
        session: String,
        id: String,
        body: String,
    ) {
        val created =
            given()
                .port(port)
                .contentType(ContentType.JSON)
                .asSession(session)
                .body(
                    mapper.writeValueAsString(
                        mapOf(
                            "id" to id,
                            "type" to "sql",
                            "dialect" to "H2",
                            "display_name" to id,
                            "description" to "test template",
                            "body" to body,
                        ),
                    ),
                ).`when`()
                .post("/api/v1/templates")
        withClue(created.asString().take(300)) { created.statusCode shouldBe 201 }
        val hash = created.jsonPath().getString("data.body_hash")
        given()
            .port(port)
            .asSession(session)
            .header("If-Match", hash)
            .contentType(ContentType.JSON)
            .body("""{"name": "$id"}""")
            .`when`()
            .post("/api/v1/templates/release")
            .then()
            .statusCode(200)
    }

    private fun pipelineBody(
        name: String,
        resultJson: String?,
    ): String {
        val resultPart = if (resultJson == null) "" else ""","result": $resultJson"""
        return """
            {
              "schema_version": 1,
              "name": "$name",
              "display_name": "$name",
              "description": "test pipeline",
              "parameters": {},
              "settings": {"tempdb": {"engine": "H2"}$resultPart},
              "nodes": [
                {
                  "id": "q",
                  "description": "query",
                  "type": "DQL",
                  "source": "tempdb",
                  "template": {"id": "test/row.sql", "version": 1},
                  "depends_on": []
                }
              ]
            }
            """.trimIndent()
    }

    private fun createPipeline(
        session: String,
        name: String,
        resultJson: String?,
    ): CreatedPipeline {
        val resp =
            given()
                .port(port)
                .contentType(ContentType.JSON)
                .asSession(session)
                .body(pipelineBody(name, resultJson))
                .`when`()
                .post("/api/v1/pipelines")
        withClue(resp.asString().take(400)) { resp.statusCode shouldBe 201 }
        return CreatedPipeline(resp.jsonPath().getString("data.id"), resp.jsonPath().getString("data.body_hash"))
    }

    private fun createParentPipeline(
        session: String,
        name: String,
        childName: String,
        resultJson: String,
    ): CreatedPipeline {
        val body =
            """
            {
              "schema_version": 1,
              "name": "$name",
              "display_name": "$name",
              "description": "parent",
              "parameters": {},
              "settings": {"tempdb": {"engine": "H2"}, "result": $resultJson},
              "nodes": [
                {
                  "id": "call_child",
                  "description": "invoke child",
                  "type": "PIPELINE",
                  "pipeline": {"name": "$childName", "version": 1},
                  "output": {"target": "caller"},
                  "depends_on": []
                }
              ]
            }
            """.trimIndent()
        val resp =
            given()
                .port(port)
                .contentType(ContentType.JSON)
                .asSession(session)
                .body(body)
                .`when`()
                .post("/api/v1/pipelines")
        withClue(resp.asString().take(400)) { resp.statusCode shouldBe 201 }
        return CreatedPipeline(resp.jsonPath().getString("data.id"), resp.jsonPath().getString("data.body_hash"))
    }

    private fun updateDraft(
        session: String,
        id: String,
        name: String,
        ifMatch: String,
        resultJson: String?,
    ): String {
        val resp =
            given()
                .port(port)
                .contentType(ContentType.JSON)
                .asSession(session)
                .header("If-Match", ifMatch)
                .body(pipelineBody(name, resultJson))
                .`when`()
                .put("/api/v1/pipelines/$id")
        withClue(resp.asString().take(400)) { resp.statusCode shouldBe 200 }
        return resp.jsonPath().getString("data.body_hash")
    }

    private fun releaseRaw(
        session: String,
        id: String,
        ifMatch: String,
    ) = given()
        .port(port)
        .asSession(session)
        .header("If-Match", ifMatch)
        .`when`()
        .post("/api/v1/pipelines/$id/release")

    private fun executeRawStatus(
        session: String,
        pipelineId: String,
    ): Pair<Int, String> {
        val resp =
            given()
                .port(port)
                .contentType(ContentType.JSON)
                .asSession(session)
                .body("""{"parameters": {}}""")
                .`when`()
                .post("/api/v1/pipelines/$pipelineId/execute")
        return resp.statusCode to resp.jsonPath().getString("error.code")
    }

    /** Runs [pipelineId] to the end of its stream and returns its events by name. */
    private fun runSse(
        session: String,
        pipelineId: String,
        ttlHeader: List<String> = emptyList(),
    ): Map<String, JsonNode> {
        val builder =
            HttpRequest
                .newBuilder(URI.create("http://localhost:$port/api/v1/pipelines/$pipelineId/execute"))
                .header("Cookie", "${E2eSession.COOKIE}=$session; ${E2eSession.CSRF_COOKIE}=${E2eSession.CSRF_TOKEN}")
                .header(E2eSession.CSRF_HEADER, E2eSession.CSRF_TOKEN)
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString("""{"parameters": {}}"""))
        ttlHeader.forEach { builder.header("DP-Result-TTL-Seconds", it) }
        val response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        withClue("status=${response.statusCode()} body=${response.body().take(400)}") {
            response.statusCode() shouldBe 200
        }
        return sseEvents(response.body())
    }

    /** The last payload of each event name in an SSE [body]. */
    private fun sseEvents(body: String): Map<String, JsonNode> {
        val events = mutableMapOf<String, JsonNode>()
        var current: String? = null
        body.lineSequence().forEach { line ->
            when {
                line.startsWith("event:") -> current = line.removePrefix("event:").trim()
                line.startsWith("data:") -> current?.let { events[it] = mapper.readTree(line.removePrefix("data:").trim()) }
            }
        }
        return events
    }

    private fun executeSse(
        session: String,
        pipelineId: String,
        ttlHeader: List<String> = emptyList(),
    ): SseOutcome {
        val ready = runSse(session, pipelineId, ttlHeader)["data_ready"].shouldNotBeNull()
        return SseOutcome(
            executionId = ready.path("execution_id").asText(),
            ttlSeconds = ready.path("ttl_seconds").asLong(),
            expiresAt = Instant.parse(ready.path("expires_at").asText()),
        )
    }

    private fun publishAndReleaseEndpoint(
        session: String,
        path: String,
        method: String,
        pipelineName: String,
        version: Int,
        timeoutSeconds: Int = 30,
    ): String {
        val created =
            given()
                .port(port)
                .contentType(ContentType.JSON)
                .asSession(session)
                .body(
                    """{"path": "$path", "method": "$method", "pipeline": "$pipelineName", """ +
                        """"pipeline_version": $version, "timeout_seconds": $timeoutSeconds}""",
                ).`when`()
                .post("/api/v1/endpoints")
        withClue(created.asString().take(400)) { created.statusCode shouldBe 201 }
        val endpointId = created.jsonPath().getString("data.id")
        val hash =
            given()
                .port(port)
                .asSession(session)
                .`when`()
                .get("/api/v1/endpoints/$endpointId/versions/1")
                .then()
                .statusCode(200)
                .extract()
                .jsonPath()
                .getString("data.body_hash")
        given()
            .port(port)
            .asSession(session)
            .header("If-Match", hash)
            .`when`()
            .post("/api/v1/endpoints/$endpointId/release")
            .then()
            .statusCode(200)
        return endpointId
    }

    private fun mcpExecute(
        pipelineId: String,
        idempotencyKey: String,
    ): JsonNode {
        val msg =
            """{"jsonrpc":"2.0","id":${rpcIds.getAndIncrement()},"method":"tools/call",""" +
                """"params":{"name":"pipelines_execute","arguments":{"id":"$pipelineId","parameters":{}}}}"""
        val req =
            HttpRequest
                .newBuilder(URI.create("http://localhost:$port/mcp"))
                .header("DP-API-Key", boundMcpKey.plaintext)
                .header("Idempotency-Key", idempotencyKey)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(msg))
                .build()
        val resp = http.send(req, HttpResponse.BodyHandlers.ofString())
        withClue(resp.body().take(400)) { resp.statusCode() shouldBe 200 }
        val raw =
            resp
                .body()
                .lineSequence()
                .firstOrNull { it.startsWith("data:") }
                ?.removePrefix("data:")
                ?.trim() ?: resp.body()
        val root = mapper.readTree(raw)
        return mapper.readTree(
            root
                .path("result")
                .path("content")[0]
                .path("text")
                .asText(),
        )
    }

    private fun loadStoredBody(pipelineId: String): JsonNode =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { conn ->
            conn
                .prepareStatement(
                    "SELECT body_json::text FROM pipeline_versions WHERE pipeline_id = ? ORDER BY version DESC LIMIT 1",
                ).use { ps ->
                    ps.setObject(1, UUID.fromString(pipelineId))
                    ps.executeQuery().use { rs ->
                        rs.next()
                        mapper.readTree(rs.getString(1))
                    }
                }
        }

    private fun countPipelinesByName(
        workspaceId: UUID,
        name: String,
    ): Int =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { conn ->
            conn.prepareStatement("SELECT COUNT(*) FROM pipelines WHERE workspace_id = ? AND name = ?").use { ps ->
                ps.setObject(1, workspaceId)
                ps.setString(2, name)
                ps.executeQuery().use { rs ->
                    rs.next()
                    rs.getInt(1)
                }
            }
        }

    private fun findChildExecutionId(parentExecutionId: UUID): UUID =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { conn ->
            conn.prepareStatement("SELECT execution_id FROM pipeline_executions WHERE parent_execution_id = ? LIMIT 1").use { ps ->
                ps.setObject(1, parentExecutionId)
                ps.executeQuery().use { rs ->
                    rs.next()
                    rs.getObject(1, UUID::class.java)
                }
            }
        }

    companion object {
        private const val CUSTOMER_SOURCE = "r01_customer"
        private const val LONG = """{"retention": "LONG"}"""
        private const val SHORT = """{"retention": "SHORT"}"""
        private val BOUND_WORKSPACE_ID: UUID = UUID.fromString("aaaaaaaa-1287-4000-8000-000000000001")
        private val postgres get() = SharedE2e.postgres
        private val redis get() = SharedE2e.redis
        private val JWT_SECRET get() = SharedApp.jwtSecret

        /** The one customer database of this class: the slow read, the write target and the row and byte fixtures. */
        private val customerDb = SharedE2e.scratchDatabase("r01_result_settings")
    }
}

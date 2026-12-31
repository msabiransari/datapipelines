package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.application.pages.ClosedDesignReader
import co.datapipelines.application.pages.DesignCommands
import co.datapipelines.application.pages.DesignCompilation
import co.datapipelines.application.promotion.DesignPromotableFamily
import co.datapipelines.application.promotion.PromotionStagedVersionRepository
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.WorkspaceContentCheck
import co.datapipelines.auth.WorkspaceDeletionGuard
import co.datapipelines.auth.WorkspaceInUseException
import co.datapipelines.auth.WorkspaceService
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.PromotableStoragePort
import co.datapipelines.dependencies.ScopedObjectKey
import co.datapipelines.integration.E2eSession.asSession
import co.datapipelines.pages.CallerKind
import co.datapipelines.pages.ColumnFact
import co.datapipelines.pages.DescribeOutcome
import co.datapipelines.pages.DescribeRequest
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesType
import co.datapipelines.pages.PipelineParameter
import co.datapipelines.pages.PortableDesign
import co.datapipelines.pages.SourceReader
import co.datapipelines.pipeline.CreateLifecycle
import co.datapipelines.pipeline.NewPipeline
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.WriteSurface
import co.datapipelines.typesystem.guard.WriterBusy
import co.datapipelines.web.api.ApiErrorCatalog
import co.datapipelines.web.pipelines.PromotionInventoryService
import co.datapipelines.web.pipelines.PromotionStepOutcome
import co.datapipelines.web.pipelines.RetainedExposure
import co.datapipelines.web.pipelines.RetainedPageInventory
import co.datapipelines.web.pipelines.RetainedPageRoots
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.response.Response
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import org.junit.jupiter.api.assertAll
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import org.testcontainers.containers.GenericContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.SecureRandom
import java.sql.DriverManager
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/**
 * Promotion, end to end, across TWO real deployments (versioning §10; round 055 gates 3–5).
 *
 * ## Why two whole application contexts and two databases
 * Every interesting property of promotion is a property of the PAIR: the delta is computed
 * from the target's inventory, the actor is a row in the TARGET's `users` table, the version
 * numbers are preserved across two independent `pipeline_versions` sequences, and the
 * fail-closed credential is the receiver's to enforce. A single-context test with a mocked
 * client could not observe any of them — it would assert that the sender sends, which is the
 * half that was never in doubt.
 *
 * So: `dev` (authoring enabled, holds the target's URL and key) and `uat` (authoring
 * DISABLED, holds the same key as its `server-key`), each on its own Postgres and its own
 * Redis, both in this JVM. Assertions about what landed are made against **uat's database**,
 * not against the sender's response: a service's own report that it pushed three things is
 * not evidence that three things exist.
 *
 * ## What is proven, in order
 * 1. **Fail closed** (§10.6, gate 3) — no key, wrong key, and a receiver with promotion
 *    unconfigured all refuse; the server key on any OTHER route is a 401; promotion into an
 *    authoring-enabled deployment is refused.
 * 2. **The batch** (§10.4, gate 4) — a released pipeline with a template import AND a child
 *    pipeline promotes as one closure; uat holds all three at the SAME versions and hashes,
 *    stamped with the system service account, with `source_env = dev` recorded.
 *
 *    **The child-before-parent assertion is the receiver's own validator, not a comparison in
 *    this file**, and it is real: reversing `pipelineOrder` in `PromotionService` turns this
 *    test RED with `pipeline.validation.pipeline_not_found` on `nodes[0].pipeline` — the
 *    parent cannot resolve a child that has not landed yet — and takes four more tests with
 *    it (falsified 2026-09-02: 5 of 12 red on the reversal, 12/12 green restored).
 * 3. **Idempotency** — promoting again pushes nothing.
 * 4. **The delta** — bump and release ONE pipeline on dev; only that one moves.
 * 5. **Datasource pre-validation** (§10.5, gate 5) — a batch naming a datasource uat does not
 *    have fails WHOLE, with the consolidated code, and uat is byte-unchanged (row counts
 *    before and after).
 *
 * ## Reflection, deliberately
 * `tests/integration-tests` may depend only on `:modules:app` (module-structure §4.2,
 * enforced by `verifyModuleDependencies`), so `PromotionService` is on the RUNTIME classpath
 * but not the compile one. It is invoked reflectively, the same way
 * `SampleDataBootstrapE2eTest` drives `afterSingletonsInstantiated`. The alternative — driving
 * the UI form — would need a minted session cookie and would test the screen, not the rule.
 */
@Suppress("LargeClass") // one ordered two-deployment scenario; splitting it would boot the pair twice
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class PromotionTwoDeploymentE2eTest {
    private val mapper = ObjectMapper()

    /**
     * JUnit-shaped names over kotest's matchers: this module asserts with kotest, and every
     * assertion below reads better as `expected, actual, why` than as an infix chain buried in
     * a `withClue`. One place, so the two vocabularies meet exactly here.
     */
    private fun assertEquals(
        expected: Any?,
        actual: Any?,
        clue: String = "",
    ) = withClue(clue) { actual shouldBe expected }

    private fun assertTrue(
        condition: Boolean,
        clue: String = "",
    ) = withClue(clue) { condition shouldBe true }

    // ------------------------------------------------------------------ 1. fail closed (gate 3)

    @Test
    @Order(1)
    fun `the receiver refuses a promotion request with no key, a wrong key, and a near-miss key`() {
        assertAll(
            { assertEquals(401, inventoryOn(portUat, key = null).statusCode(), "no key") },
            { assertEquals(401, inventoryOn(portUat, key = "not-the-key").statusCode(), "wrong key") },
            // A shared prefix buys nothing — the compare is over the whole value.
            { assertEquals(401, inventoryOn(portUat, key = SERVER_KEY.dropLast(1)).statusCode(), "near miss") },
        )
        assertEquals(
            "auth.promotion.key_invalid",
            errorCodeOf(inventoryOn(portUat, key = "not-the-key")),
        )
    }

    @Test
    @Order(2)
    fun `a deployment with NO server-key configured refuses promotion entirely - fail closed`() {
        // dev holds a TARGET key (it sends) but no `server-key` of its own (it does not
        // receive). §10.6: absent ⇒ the endpoint refuses everything. Presenting the very key
        // dev uses to authenticate ITSELF elsewhere changes nothing.
        assertAll(
            { assertEquals(401, inventoryOn(portDev, key = SERVER_KEY).statusCode()) },
            { assertEquals("auth.promotion.key_invalid", errorCodeOf(inventoryOn(portDev, key = SERVER_KEY))) },
            { assertEquals(401, inventoryOn(portDev, key = null).statusCode()) },
        )
    }

    @Test
    @Order(3)
    fun `the server key grants NO access on any other route`() {
        // §10.6: "no other route consults it, and it grants no read access". Asserted on the
        // route a leaked promotion key would be most valuable on.
        listOf("/api/v1/pipelines", "/api/v1/templates", "/api/v1/datasources").forEach { path ->
            val response =
                httpClient.send(
                    HttpRequest
                        .newBuilder(URI.create("http://localhost:$portUat$path"))
                        .header(PROMOTION_HEADER, SERVER_KEY)
                        .GET()
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
            assertEquals(401, response.statusCode(), "$path must not accept the promotion server key")
        }
    }

    @Test
    @Order(4)
    fun `the valid key opens the inventory, and only the inventory`() {
        val response = inventoryOn(portUat, key = SERVER_KEY)

        assertEquals(200, response.statusCode())
        val data = mapper.readTree(response.body()).path("data")
        assertEquals("uat", data.path("deployment").asText())
        assertEquals(false, data.path("authoring_enabled").asBoolean())
        assertEquals(WORKSPACE, data.path("workspace").asText())
    }

    @Test
    @Order(5)
    fun `promotion INTO an authoring-enabled deployment is refused`() {
        // dev has authoring on, so it is not a legal receiver whatever key it holds. Proven
        // against a deployment that DOES accept the credential, so the refusal is the
        // authoring guard and not the credential gate: uat's key is presented to a dev
        // configured, for this one probe, to accept it.
        val opId = UUID.randomUUID().toString()
        val zeroHash = "0".repeat(64)
        val probeBody =
            """{"envelope_version":1,"reconcile_only":true,"workspace":"$WORKSPACE","source_env":"uat",""" +
                """"operation_id":"$opId","step_id":1,"plan_sha256":"$zeroHash","payload_sha256":"$zeroHash"}"""
        val response = pushTo(portDevReceiver, key = SERVER_KEY, body = probeBody)

        assertEquals(409, response.statusCode())
        assertEquals("pipeline.promotion.target_is_authoring", errorCodeOf(response))
    }

    // ------------------------------------------------------------------ 2. the batch (gate 4)

    @Test
    @Order(10)
    fun `a released pipeline promotes with its template import and its child pipeline, at the same versions and hashes`() {
        seedContent()

        val applied = promoteOrExplain(PARENT)

        // The closure: parent + child, and both templates (the leaf and the library it imports) — #523: four steps,
        // one object each, bottom-up in R3's order: the library its leaf imports, the leaf, the child, the parent.
        assertEquals(2, applied["pipelines"], "parent and child")
        assertEquals(2, applied["templates"], "the pinned template and its imported library")
        assertEquals(
            listOf(
                "template" to listOf(LIB_TEMPLATE),
                "template" to listOf(LEAF_TEMPLATE),
                "pipeline" to listOf(CHILD),
                "pipeline" to listOf(PARENT),
            ),
            appliedSteps(applied),
        )

        // --- What UAT actually holds. Read from uat's own database, not from the response. ---
        assertAll(
            { assertEquals(devPipelineVersion(PARENT), uatPipelineVersion(PARENT), "parent version") },
            { assertEquals(devPipelineVersion(CHILD), uatPipelineVersion(CHILD), "child version") },
            { assertEquals(devPipelineHash(PARENT), uatPipelineHash(PARENT), "parent body hash") },
            { assertEquals(devPipelineHash(CHILD), uatPipelineHash(CHILD), "child body hash") },
            { assertEquals(devTemplateVersion(LEAF_TEMPLATE), uatTemplateVersion(LEAF_TEMPLATE), "template version") },
            { assertEquals(devTemplateHash(LEAF_TEMPLATE), uatTemplateHash(LEAF_TEMPLATE), "template body hash") },
            { assertEquals(devTemplateVersion(LIB_TEMPLATE), uatTemplateVersion(LIB_TEMPLATE), "library version") },
        )
    }

    @Test
    @Order(11)
    fun `every promoted row is stamped with the system service account, never a human`() {
        // R7: the FKs are NOT NULL and the source's user ids mean nothing here.
        assertAll(
            { assertEquals("system", uatCreatedByProvider(PARENT)) },
            { assertEquals("system", uatCreatedByProvider(CHILD)) },
            { assertEquals("system@system.invalid", uatCreatedByEmail(PARENT)) },
            // Falsification: the actor is not simply "whatever user exists" — uat's own
            // seeded admin is a different row, and nothing promoted points at it.
            { assertTrue(uatCreatedByEmail(PARENT) != "e2e-promotion@datapipelines.test") },
        )
    }

    @Test
    @Order(12)
    fun `the receiver records where each step came from, one accepted row per applied step with the press's run id, and never the key`() {
        // #523: Order 10's press applied FOUR steps — one accepted audit row each, all carrying the press's one run_id.
        val row =
            uatQuery(
                "SELECT COUNT(*) AS rows, COUNT(DISTINCT details_json->>'operation_id') AS runs," +
                    " MIN(details_json->>'operation_id') AS run," +
                    " BOOL_AND(details_json->>'source_env' = 'dev') AS dev," +
                    " BOOL_AND(coalesce(details_json->>'peer_key_id', '') <> '') AS peer_bound," +
                    " BOOL_OR(details_json::text LIKE '%' || '$SERVER_KEY' || '%') AS leaked" +
                    " FROM (SELECT details_json FROM audit_log WHERE event = 'auth.promotion.accepted'" +
                    " ORDER BY timestamp DESC LIMIT 4) latest",
            )
        assertEquals("4", row["rows"], "one accepted row per applied step")
        assertEquals("1", row["runs"], "the four steps of one press share its run id")
        assertTrue(
            row["run"]!!.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")),
            "a canonical run id: ${row["run"]}",
        )
        assertEquals("t", row["dev"])
        assertEquals("t", row["peer_bound"], "authenticated peer binding, never a sender key")
        assertEquals("f", row["leaked"], "the audit row carried the credential")
    }

    // ------------------------------------------------------------------ 3. idempotency

    @Test
    @Order(20)
    fun `promoting the same release again pushes nothing`() {
        // §10.2: same hash ⇒ nothing to push. The plan is the observable — a second promote()
        // of an unchanged pipeline is refused by §10.3's not_newer guard, which is the
        // correct answer: "same-version pushes are a bug, not a no-op to swallow".
        val plan = plan()
        assertEquals(emptyList<String>(), promotableNames(plan), "nothing should be promotable")

        val refusal = runCatching { promote(PARENT) }.exceptionOrNull()
        assertTrue(refusal != null, "a same-version push must be refused, not silently accepted")
        assertEquals("pipeline.promotion.not_newer", codeOf(refusal!!), "refusal was: $refusal")
    }

    // ------------------------------------------------------------------ 4. the delta

    @Test
    @Order(30)
    fun `bump and release ONE pipeline on dev - only that one moves`() {
        val childVersionBefore = uatPipelineVersion(CHILD)
        val parentVersionBefore = uatPipelineVersion(PARENT)

        bumpAndRelease(CHILD)

        // §10.2's listing: exactly the changed pipeline, and it is offered at its new version.
        val names = promotableNames(plan())
        assertEquals(listOf(CHILD), names)

        val applied = promoteOrExplain(CHILD)
        assertEquals(1, applied["pipelines"], "only the changed pipeline moves")
        // Its templates are already there at the same version and hash, so they are skipped.
        assertEquals(0, applied["templates"])
        // #523: the landing, read from the step's answer — the release was added to an object uat already had.
        val row = ((applied["applied"] as List<*>).single() as Map<*, *>)["objects"].let { (it as List<*>).single() as Map<*, *> }
        assertEquals(false, row["object_created"])
        val outcome = (row["outcomes"] as List<*>).single() as Map<*, *>
        assertEquals(childVersionBefore + 1, outcome["version"])
        assertEquals("added", outcome["outcome"])
        assertEquals("eligible", outcome["visibility"])

        assertAll(
            // 101/D60: the import LANDS the new version but never moves an existing pointer —
            // the receiver's human switches. So the landed version moves…
            { assertEquals(childVersionBefore + 1, uatLandedVersion(CHILD)) },
            // …the pointer does not…
            { assertEquals(childVersionBefore, uatPipelineVersion(CHILD), "D60: import never moves the pointer") },
            // …the landed row IS the pushed content (same hash as dev's release)…
            { assertEquals(devPipelineHash(CHILD), uatLandedHash(CHILD)) },
            { assertEquals(parentVersionBefore, uatPipelineVersion(PARENT), "the untouched pipeline did not move") },
        )
        // R2a (#523): T is uat's highest stored RELEASE, not what it serves — so with uat still serving the old
        // version, the next plan is EMPTY. (The SQL switch of uat's pointer this Order used to end with is removed:
        // under O13 uat serves the old version until a person switches.)
        assertEquals(emptyList<String>(), promotableNames(plan()), "the child is not newer than uat's stored release")
    }

    /**
     * #523 (§F): the page POST's redirect is `/promotion?ok=promoted&result=<token>`. The SAME URL read in a NEW session
     * (no servlet session cookie) shows no result block; then read in the press's own session it shows the block, which
     * is returned (its markup, from `data-promotion-result` to its section's end).
     */
    private fun heldResultBlock(response: io.restassured.response.ExtractableResponse<Response>): String {
        val location = response.header("Location").orEmpty()
        assertTrue(location.startsWith("/promotion?ok=promoted&result="), "the redirect carries the held result's token, was: $location")
        val servletCookies = response.cookies().filterKeys { it != "dp_session" }
        assertTrue(servletCookies.isNotEmpty(), "the press's session cookie: ${response.cookies().keys}")
        val fresh =
            given()
                .port(portDev)
                .asSession(adminSession())
                .`when`()
                .get(location)
                .then()
                .statusCode(200)
                .extract()
                .body()
                .asString()
        assertTrue(!fresh.contains("data-promotion-result"), "a new session must not read another session's result")
        val same =
            given()
                .port(portDev)
                .asSession(adminSession())
                .cookies(servletCookies)
                .`when`()
                .get(location)
                .then()
                .statusCode(200)
                .extract()
                .body()
                .asString()
        val start = same.indexOf("data-promotion-result")
        assertTrue(start >= 0, "the press's own session reads the result block")
        return same.substring(start, same.indexOf("</section>", start).takeIf { it > 0 } ?: same.length)
    }

    /** The MAX landed version row — what an import writes regardless of the pointer (D60). */
    private fun uatLandedVersion(name: String): Int =
        uatJdbc
            .scalar(
                "SELECT MAX(version) FROM pipeline_versions WHERE pipeline_id = (SELECT id FROM pipelines WHERE name = '$name')",
            ).toInt()

    private fun uatLandedHash(name: String): String {
        val version = uatLandedVersion(name)
        val pipelineId = uatJdbc.scalar("SELECT id FROM pipelines WHERE name = '$name'")
        return uatJdbc.scalar("SELECT body_hash FROM pipeline_versions WHERE pipeline_id = '$pipelineId' AND version = $version")
    }

    // ------------------------------------------------------------------ 5. §10.5 (gate 5)

    @Test
    @Order(40)
    fun `a batch naming a datasource uat does not have fails WHOLE, and uat is byte-unchanged`() {
        val before = uatRowCounts()

        // Registered on dev ONLY: a pipeline that would not save on the sender proves nothing
        // about the receiver's inventory. The asymmetry IS the case §10.5 exists for.
        registerDatasourceOn(portDev, ABSENT_DATASOURCE)
        createTemplateOn(portDev, ORPHAN_TEMPLATE, "SELECT 1 AS n")
        createPipelineOn(portDev, ORPHAN, dqlNode("read", ABSENT_DATASOURCE, ORPHAN_TEMPLATE))

        val refusal = runCatching { promote(ORPHAN) }.exceptionOrNull()

        assertTrue(refusal != null, "a batch referencing an absent datasource must be refused")
        assertEquals("pipeline.promotion.missing_datasources", codeOf(refusal!!), "refusal was: $refusal")
        assertTrue(refusal.message.orEmpty().contains(ABSENT_DATASOURCE), "the refusal must name what is missing")
        // The whole point of PRE-validation: nothing was pushed, so nothing changed.
        assertEquals(before, uatRowCounts(), "uat changed despite a refused batch")
    }

    // ------------------------------------------------------------------ 6. one transaction (§10.4)

    @Test
    @Order(45)
    @Suppress("LongMethod") // two hand-built steps and the target's database read after each; splitting re-seeds both servers
    fun `a step is one transaction - two untied pipelines in one arm are malformed, and a refused step stores none of its releases`() {
        // #523 (R7, O17): the transaction is the STEP. The sender's planner would never write these steps, so they are
        // hand-built and pushed RAW — the receiver's own rules are what is under test.
        createTemplateOn(portDev, TX_TEMPLATE, "SELECT 2 AS n")
        createPipelineOn(portDev, TX_OK, dqlNode("read", DATASOURCE, LEAF_TEMPLATE))
        // TX_BAD pins a template that exists on dev and is NOT on uat. Neither of the two calls the other.
        createPipelineOn(portDev, TX_BAD, dqlNode("read", DATASOURCE, TX_TEMPLATE))
        val before = uatRowCounts()

        // (a) the two pipelines in ONE arm: two ids whose pins do not tie them — malformed, neither stored.
        val untied =
            stepBody(
                "pipelines",
                listOf(
                    devPipelinePayload(TX_OK, pins = "[${templatePin(LEAF_TEMPLATE)}]"),
                    devPipelinePayload(TX_BAD, pins = "[${templatePin(TX_TEMPLATE)}]"),
                ),
            )
        val malformed = pushTo(portUat, key = SERVER_KEY, body = untied)
        assertEquals(400, malformed.statusCode(), "two untied objects in one step: ${malformed.body()}")
        assertEquals("pipeline.promotion.step_malformed", errorCodeOf(malformed))
        assertEquals(
            "objects_not_tied",
            mapper
                .readTree(malformed.body())
                .path("error")
                .path("details")
                .path("reason")
                .asText(),
        )
        assertEquals(0, uatPipelineCount(TX_OK))
        assertEquals(0, uatPipelineCount(TX_BAD))
        assertEquals(before, uatRowCounts(), "uat changed despite a malformed step")

        // (b) two VALID steps. The first lands, and STAYS.
        val first =
            pushTo(
                portUat,
                key = SERVER_KEY,
                body = stepBody("pipelines", listOf(devPipelinePayload(TX_OK, pins = "[${templatePin(LEAF_TEMPLATE)}]"))),
            )
        assertEquals(200, first.statusCode(), "the first step: ${first.body()}")
        assertEquals(1, uatPipelineCount(TX_OK), "the first step is its own transaction: it stays")

        // The second: ONE object with two releases whose second fails its import (its template is not on uat).
        createPipelineOn(portDev, TX_TWO, dqlNode("read", DATASOURCE, LEAF_TEMPLATE))
        bumpAndRelease(
            TX_TWO,
        ) { tree ->
            tree.set<com.fasterxml.jackson.databind.JsonNode>(
                "nodes",
                mapper.valueToTree(listOf(dqlNode("read", DATASOURCE, TX_TEMPLATE))),
            )
        }
        val afterFirst = uatRowCounts()
        val second =
            pushTo(
                portUat,
                key = SERVER_KEY,
                body =
                    stepBody(
                        "pipelines",
                        listOf(
                            devPipelinePayload(TX_TWO, pins = "[${templatePin(LEAF_TEMPLATE)}]", version = 1),
                            devPipelinePayload(TX_TWO, pins = "[${templatePin(TX_TEMPLATE)}]", version = 2),
                        ),
                    ),
            )
        assertTrue(second.statusCode() in 400..499, "the second step must be refused: ${second.statusCode()} ${second.body()}")
        assertEquals(0, uatPipelineCount(TX_TWO), "release 1 of a refused step was stored — the step is not one transaction")
        assertEquals(afterFirst, uatRowCounts(), "uat changed despite a refused step")
    }

    /**
     * #841 (G0) R3 — the receive is a pin-affecting writer that takes uat's workspace writer guard FIRST in the batch's
     * transaction. A raw connection on uat's database holds the workspace row (`FOR NO KEY UPDATE`, as a release in
     * flight holds it); the push is observed WAITING on it from a fresh connection (`pg_blocking_pids`), exhausts the
     * production bound (5 s) and answers `pipeline.release.busy` with nothing landed. Once the row is free the same
     * batch lands (the successful control) — a pipeline of its own, so Order 50's unlanded `TX_OK` stays unlanded.
     */
    @Test
    @Order(46)
    fun `a receive while uat's workspace row is held answers pipeline release busy and lands nothing - then lands`() {
        createPipelineOn(portDev, TX_GUARDED, dqlNode("read", DATASOURCE, LEAF_TEMPLATE))
        // #523: a valid one-object step (both pushes carry the same body: the held one is refused whole).
        val batch = stepBody("pipelines", listOf(devPipelinePayload(TX_GUARDED, pins = "[${templatePin(LEAF_TEMPLATE)}]")))
        val before = uatRowCounts()

        val refused =
            DriverManager.getConnection(postgresUat.jdbcUrl, postgresUat.username, postgresUat.password).use { holder ->
                holder.autoCommit = false
                holder.prepareStatement("SELECT id FROM workspaces WHERE id = ?::uuid FOR NO KEY UPDATE").use { ps ->
                    ps.setString(1, WORKSPACE_ID_TEXT)
                    ps.execute()
                }
                val holderPid =
                    holder.createStatement().use { s ->
                        s.executeQuery("SELECT pg_backend_pid()").use {
                            it.next()
                            it.getInt(1)
                        }
                    }
                val push =
                    java.util.concurrent.CompletableFuture
                        .supplyAsync { pushTo(portUat, key = SERVER_KEY, body = batch) }
                val deadline =
                    System.nanoTime() +
                        java.util.concurrent.TimeUnit.SECONDS
                            .toNanos(GUARD_PROBE_SECONDS)
                val waiters = "SELECT count(*) FROM pg_stat_activity WHERE $holderPid = ANY(pg_blocking_pids(pid))"
                while (uatJdbc.scalar(waiters).toInt() < 1) {
                    assertTrue(!push.isDone, "the receive answered without waiting: ${if (push.isDone) push.join().body() else ""}")
                    assertTrue(System.nanoTime() < deadline, "the receive never waited on the held workspace row")
                    Thread.sleep(GUARD_PROBE_INTERVAL_MS)
                }
                push.get(GUARD_WRITER_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS).also { holder.rollback() }
            }

        assertEquals(409, refused.statusCode(), "the held receive must be busy: ${refused.body()}")
        val error = mapper.readTree(refused.body()).path("error")
        assertEquals("pipeline.release.busy", error.path("code").asText())
        assertEquals(mapper.readTree("""{"lock_wait_seconds": 5}"""), error.path("details"))
        assertEquals(before, uatRowCounts(), "uat changed despite a busy receive")

        val landed = pushTo(portUat, key = SERVER_KEY, body = batch)
        assertEquals(200, landed.statusCode(), "the successful control: ${landed.body()}")
        assertEquals(1, uatPipelineCount(TX_GUARDED), "the control batch did not land on uat")
    }

    // ------------------------------------------------------------------ 6. the MINTED server key (091)

    @Test
    @Order(50)
    fun `a MINTED server key promotes end to end, and its usage is stamped`() {
        // 091: the receiver's credential is an `api_keys` row now, not a config value. This is
        // the whole path — Argon2id verify, kind check, owner liveness — driven by a real HTTP
        // request against a real deployment, with the CONFIGURED value still in place beside it
        // (both work for one release).
        val minted = seedServerKeyOnUat("uat receiver")

        assertEquals(200, inventoryOn(portUat, key = minted.plaintext).statusCode(), "the minted key must open the inventory")

        // #523: TX_OK is stored on uat now (Order 45's first valid step), so it can no longer be the new object.
        // A pipeline of this Order's own, never sent before, is: absent on uat first, then pushed RAW as a valid
        // one-object step with the minted credential.
        createPipelineOn(portDev, TX_MINTED, dqlNode("read", DATASOURCE, LEAF_TEMPLATE))
        assertEquals(0, uatPipelineCount(TX_MINTED), "the Order's own pipeline must be new on uat")
        val runId = UUID.randomUUID().toString()
        val batch = stepBody("pipelines", listOf(devPipelinePayload(TX_MINTED, pins = "[${templatePin(LEAF_TEMPLATE)}]")), runId = runId)

        val response = pushTo(portUat, key = minted.plaintext, body = batch)

        assertEquals(200, response.statusCode(), "the push was refused: ${response.body()}")
        val row = mapper.readTree(response.body()).path("data").path("objects")[0]
        assertEquals("added", row.path("outcomes")[0].path("result").asText())
        assertEquals(true, row.path("object_created").asBoolean())
        assertEquals(1, uatPipelineCount(TX_MINTED), "the pipeline did not land on uat")
        // The stamp the config value could never have: "is this promotion key still in use?"
        assertTrue(
            uatJdbc.scalar("SELECT (last_used_at IS NOT NULL)::text FROM api_keys WHERE id = '${minted.id}'").toBoolean(),
            "last_used_at was not stamped on the promotion key",
        )
        // #215 C4: a STORED server key acts as its own identity — the received version and the
        // accepted-audit row name the key's identity, not the System actor (the config value's
        // shape, order 11) and not the admin who created the key.
        assertAll(
            { assertEquals("key", uatCreatedByProvider(TX_MINTED)) },
            { assertEquals("${minted.id}@keys.invalid", uatCreatedByEmail(TX_MINTED)) },
            {
                assertEquals(
                    runId,
                    uatJdbc.scalar(
                        "SELECT details_json->>'operation_id' FROM audit_log WHERE event = 'auth.promotion.accepted'" +
                            " ORDER BY timestamp DESC LIMIT 1",
                    ),
                    "the accepted row carries the step's operation id",
                )
            },
            {
                assertEquals(
                    uatJdbc.scalar("SELECT user_id::text FROM api_keys WHERE id = '${minted.id}'"),
                    uatJdbc.scalar(
                        "SELECT user_id::text FROM audit_log WHERE event = 'auth.promotion.accepted' ORDER BY timestamp DESC LIMIT 1",
                    ),
                    "the accepted batch is attributed to the key's identity",
                )
            },
        )
    }

    @Test
    @Order(53)
    fun `a stored server key takes a batch for ANY workspace - intake is instance-wide`() {
        // #215 B6 (owner ruling 2026-09-24, record A11): a server key's workspace_id is where it
        // is ADMINISTERED, not a confinement. The key below is pinned to `default`; the batch
        // names another workspace of uat, and is accepted — the inventory for it too.
        uatJdbc.execute(
            "INSERT INTO workspaces (id, name, display_name) VALUES ('$OTHER_WORKSPACE_ID', '$OTHER_WORKSPACE', 'Promotion other')" +
                " ON CONFLICT (id) DO NOTHING",
        )
        val key = seedServerKeyOnUat("instance-wide receiver")

        val inventory =
            httpClient.send(
                HttpRequest
                    .newBuilder(URI.create("http://localhost:$portUat/api/v1/promotion/inventory?workspace=$OTHER_WORKSPACE"))
                    .header(PROMOTION_HEADER, key.plaintext)
                    .GET()
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
        assertEquals(200, inventory.statusCode(), "the inventory of another workspace was refused: ${inventory.body()}")

        // #523: an empty step is `no_entry` now; the property — a server key reaches the workspace its request names
        // and no other — is proven with a valid one-object step naming the other workspace.
        createTemplateOn(portDev, TPL_OTHER, "SELECT 3 AS n")
        val defaultBefore = uatWorkspaceTables(WORKSPACE_ID_TEXT)
        val response =
            pushTo(
                portUat,
                key = key.plaintext,
                body = stepBody("templates", listOf(devTemplateEntry(TPL_OTHER)), workspace = OTHER_WORKSPACE),
            )
        assertEquals(200, response.statusCode(), "a step for another workspace was refused: ${response.body()}")
        assertEquals(
            "1",
            uatJdbc.scalar("SELECT COUNT(*)::text FROM templates WHERE name = '$TPL_OTHER' AND workspace_id = '$OTHER_WORKSPACE_ID'"),
            "the template landed in the workspace the step names",
        )
        assertEquals(defaultBefore, uatWorkspaceTables(WORKSPACE_ID_TEXT), "the first workspace's tables moved")
    }

    /** Every pipeline and template row of one workspace of uat, with its versions, as one ordered digest. */
    private fun uatWorkspaceTables(workspaceId: String): String =
        uatJdbc.scalar(
            "SELECT md5(COALESCE((SELECT string_agg(t::text, '|' ORDER BY t.id) FROM pipelines t" +
                " WHERE workspace_id = '$workspaceId'), '')" +
                " || COALESCE((SELECT string_agg(v::text, '|' ORDER BY v.pipeline_id, v.version) FROM pipeline_versions v" +
                " JOIN pipelines p ON p.id = v.pipeline_id WHERE p.workspace_id = '$workspaceId'), '')" +
                " || COALESCE((SELECT string_agg(t::text, '|' ORDER BY t.id) FROM templates t WHERE workspace_id = '$workspaceId'), '')" +
                " || COALESCE((SELECT string_agg(v::text, '|' ORDER BY v.template_id, v.version) FROM template_versions v" +
                " JOIN templates t ON t.id = v.template_id WHERE t.workspace_id = '$workspaceId'), ''))",
        )

    /**
     * A level-1 template entry read from dev's REST detail (`GET /api/v1/templates?name=`), cut to the members of the
     * literal template step's entry (`promotion-step/template-step.json`) plus `pins` `[]` — the sender's own entry shape.
     */
    private fun devTemplateEntry(name: String): String {
        val data =
            mapper
                .readTree(
                    given()
                        .port(portDev)
                        .asSession(adminSession())
                        .queryParam("name", name)
                        .`when`()
                        .get("/api/v1/templates")
                        .then()
                        .statusCode(200)
                        .extract()
                        .body()
                        .asString(),
                ).path("data")
        val payload = mapper.createObjectNode()
        TEMPLATE_ENTRY_MEMBERS.forEach { member ->
            data.get(member)?.let { payload.set<com.fasterxml.jackson.databind.JsonNode>(member, it) }
        }
        if (!payload.has("schema_version")) payload.put("schema_version", 1)
        val entry =
            PromotionEnvelopeV1Helper.buildEntry(
                identity = listOf(name),
                version = payload.path("version").asInt(),
                bodyHash = payload.path("body_hash").asText(),
                payload = payload,
            )
        return mapper.writeValueAsString(entry)
    }

    @Test
    @Order(51)
    fun `an mcp key, a revoked server key and an expired one are all the SAME refusal`() {
        // Every one of these is a live row in uat's own `api_keys`, so each proves a different
        // branch of the store's check — and all three answer identically, because a caller must
        // not be able to classify a credential by presenting it here. Each key is presented for
        // the FIRST time in this test: a key validated once is cached for the TTL (auth §7.3),
        // so revoking a key mid-test would prove the cache, not the check.
        // The wrong-kind probe is an mcp key of its own identity (keys v2 A13/A19: the `user`
        // kind is renamed `mcp`; a kind that is not `server` is the promotion peer's wrong kind).
        uatJdbc.execute(
            SharedE2e.withHumanDirectory(
                "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin)" +
                    " VALUES ('$WRONG_KIND_USER_ID', 'e2e-wrong-kind@datapipelines.test', 'E2E WrongKind'," +
                    " 'test', 'e2e-wrong-sub', TRUE, FALSE)",
            ),
        )
        val wrongKind = seedServerKeyOnUat("an ordinary agent key", kind = "mcp", ownerId = WRONG_KIND_USER_ID)
        val revoked = seedServerKeyOnUat("revoked receiver", revoked = true)
        val expired = seedServerKeyOnUat("expired receiver", expiresAt = "2020-01-01T00:00:00Z")

        assertAll(
            { assertEquals(401, inventoryOn(portUat, key = wrongKind.plaintext).statusCode(), "a user key opened the promotion route") },
            { assertEquals(401, inventoryOn(portUat, key = revoked.plaintext).statusCode(), "a revoked server key still works") },
            { assertEquals(401, inventoryOn(portUat, key = expired.plaintext).statusCode(), "an expired server key still works") },
            { assertEquals("auth.promotion.key_invalid", errorCodeOf(inventoryOn(portUat, key = revoked.plaintext))) },
            { assertEquals("auth.promotion.key_invalid", errorCodeOf(inventoryOn(portUat, key = wrongKind.plaintext))) },
        )
    }

    @Test
    @Order(52)
    fun `a server key authenticates NOTHING on the ordinary API surface`() {
        // §7.7's confinement, from the outside: presented as an ordinary DP-API-Key, a server
        // key reaches no route at all. `/mcp` is asserted separately because it is a SERVLET —
        // the scope interceptor never sees it (P32).
        val minted = seedServerKeyOnUat("confinement probe")

        listOf("/api/v1/pipelines", "/api/v1/templates", "/api/v1/auth/me", "/api-console", "/mcp").forEach { path ->
            val response =
                httpClient.send(
                    HttpRequest
                        .newBuilder(URI.create("http://localhost:$portUat$path"))
                        .header(API_KEY_HEADER, minted.plaintext)
                        .GET()
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
            assertTrue(
                response.statusCode() == 401 || response.statusCode() == 403,
                "$path answered ${response.statusCode()} to a server key: ${response.body().take(200)}",
            )
        }
    }

    /**
     * A `server`-kind key row in uat's own `api_keys` — the credential an admin would mint on
     * the receiver's API screen, seeded here for the same reason every other key in this module
     * is: the alternative is driving a browser session to reach a form.
     */
    private fun seedServerKeyOnUat(
        name: String,
        kind: String = "server",
        revoked: Boolean = false,
        expiresAt: String? = null,
        ownerId: String = ADMIN_USER_ID,
    ): E2eAuth.SeededKey {
        val key = E2eAuth.generateKey(name)
        val expiry = expiresAt?.let { "'$it'::timestamptz" } ?: "NULL"
        // Keys v2 (A13): EVERY key acts as its own `service` identity, created with it —
        // inactive when the key is revoked — and created BY the admin. The role is the key's
        // own: the transport role for a `server` key, an offerable member role for `mcp`.
        val identity = UUID.randomUUID().toString()
        uatJdbc.execute(
            "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin, kind)" +
                " VALUES ('$identity', '${key.id}@keys.invalid', '$name', 'key', '${key.id}', ${!revoked}, FALSE, 'service')",
        )
        val role = if (kind == "server") "'promotion_receiver'" else "'workspace_admin'"
        uatJdbc.execute(
            "INSERT INTO api_keys (id, user_id, created_by, name, key_hash, workspace_id, kind, role, is_revoked, expires_at)" +
                " VALUES ('${key.id}', '$identity', '$ownerId', '$name', '${key.hash}', '$WORKSPACE_ID_TEXT'," +
                " '$kind', $role, $revoked, $expiry)",
        )
        return key
    }

    /**
     * #792 (Roles) — the lake question's route admits exactly the inventory's credentials. Each credential goes to BOTH
     * receiver routes with one fixed `DP-Correlation-Id`: the status and `error.code` are equal, and for a refusal the two
     * bodies are equal byte for byte. Only the promotion key (the configured secret, or a stored `server` key) answers
     * 200 — with no cookie and no CSRF token: the prefix is CSRF-exempt because its credential is a header. Every key is
     * presented for the FIRST time here (Order 51's note on the key cache). The endpoint and dashboard keys carry their
     * kinds' own roles (`api_caller`, `dashboard_viewer`), seeded as `WorkspaceIsolationIntegrationTest` and
     * `DashboardKeyE2eTest` seed them; the promoter and the viewer are members of the suite's workspace.
     */
    @Test
    @Order(56)
    fun `the lake question admits exactly the inventory's credentials - every other credential is the same refusal`() {
        val stored = seedServerKeyOnUat("lake question receiver")
        val storedOrdinary = seedServerKeyOnUat("lake question receiver, ordinary header")
        val mcp = seedKindKeyOnUat("lake question mcp", kind = "mcp", role = "workspace_admin")
        val endpoint = seedKindKeyOnUat("lake question endpoint", kind = "endpoint", role = "api_caller")
        val dashboard = seedKindKeyOnUat("lake question dashboard", kind = "dashboard", role = "dashboard_viewer")
        val revoked = seedServerKeyOnUat("lake question revoked", revoked = true)
        val expired = seedServerKeyOnUat("lake question expired", expiresAt = "2020-01-01T00:00:00Z")
        val promoter = seedMemberOnUat(LAKE_PROMOTER_ID, "promoter")
        val viewer = seedMemberOnUat(LAKE_VIEWER_ID, "viewer")
        val refusals =
            listOf(
                "none" to emptyMap(),
                "a wrong value" to mapOf(PROMOTION_HEADER to "not-the-key"),
                "an mcp key" to mapOf(PROMOTION_HEADER to mcp.plaintext),
                "an endpoint key" to mapOf(PROMOTION_HEADER to endpoint.plaintext),
                "a dashboard key" to mapOf(PROMOTION_HEADER to dashboard.plaintext),
                "a revoked server key" to mapOf(PROMOTION_HEADER to revoked.plaintext),
                "an expired server key" to mapOf(PROMOTION_HEADER to expired.plaintext),
                "a super admin's session" to mapOf("Cookie" to "${E2eSession.COOKIE}=${adminSession()}"),
                "a promoter's session" to mapOf("Cookie" to "${E2eSession.COOKIE}=$promoter"),
                "a viewer's session" to mapOf("Cookie" to "${E2eSession.COOKIE}=$viewer"),
            )

        val admitted =
            listOf("the configured secret" to SERVER_KEY, "a stored server key" to stored.plaintext).map { (label, key) ->
                Triple(label, inventoryAs(mapOf(PROMOTION_HEADER to key)), lakeQuestionAs(mapOf(PROMOTION_HEADER to key)))
            }
        val refused = refusals.map { (label, headers) -> Triple(label, inventoryAs(headers), lakeQuestionAs(headers)) }
        val ordinary = mapOf(API_KEY_HEADER to storedOrdinary.plaintext)
        val ordinaryInventory = inventoryAs(ordinary)
        val ordinaryQuestion = lakeQuestionAs(ordinary)
        println(
            "event=792.credential_case ordinary_header inventory=${ordinaryInventory.statusCode()} ${ordinaryInventory.body()} " +
                "question=${ordinaryQuestion.statusCode()} ${ordinaryQuestion.body()}",
        )

        val checks = mutableListOf<() -> Unit>()
        admitted.forEach { (label, inventory, question) ->
            checks += { assertEquals(200, inventory.statusCode(), "$label: the inventory ${inventory.body().take(300)}") }
            checks += { assertEquals(200, question.statusCode(), "$label: the question ${question.body().take(300)}") }
            checks += {
                val rows = mapper.readTree(question.body()).at("/data/rows")
                assertTrue(rows.size() == 1 && rows[0].path("state").isTextual, "$label: one answered row, $rows")
            }
        }
        val ordinaryCase = Triple("the stored key in the ordinary header", ordinaryInventory, ordinaryQuestion)
        (refused + ordinaryCase).forEach { (label, inventory, question) ->
            if (label in refusals.map { it.first }) {
                checks += { assertEquals(401, inventory.statusCode(), "$label: the inventory") }
                checks += { assertEquals("auth.promotion.key_invalid", errorCodeOf(inventory), "$label: the inventory's code") }
            } else {
                checks += { assertTrue(inventory.statusCode() != 200, "$label opened the inventory") }
                checks += { assertTrue(question.statusCode() != 200, "$label opened the question") }
            }
            checks += { assertEquals(inventory.statusCode(), question.statusCode(), "$label: the two statuses") }
            checks += { assertEquals(errorCodeOf(inventory), errorCodeOf(question), "$label: the two codes") }
            checks += { assertEquals(inventory.body(), question.body(), "$label: the two bodies, byte for byte") }
        }
        assertAll(*checks.toTypedArray())
    }

    /** #792 — the inventory with exactly [headers] and the fixed correlation id; nothing else (no cookie jar). */
    private fun inventoryAs(headers: Map<String, String>): HttpResponse<String> =
        sendAs(
            HttpRequest
                .newBuilder(URI.create("http://localhost:$portUat/api/v1/promotion/inventory?workspace=$WORKSPACE"))
                .GET(),
            headers,
        )

    /** #792 — the lake question, one valid row, with exactly [headers] and the fixed correlation id. */
    private fun lakeQuestionAs(headers: Map<String, String>): HttpResponse<String> =
        sendAs(
            HttpRequest
                .newBuilder(URI.create("http://localhost:$portUat/api/v1/promotion/lake-table-states"))
                .header("Content-Type", "application/json")
                .POST(
                    HttpRequest.BodyPublishers.ofString(
                        """{"workspace":"$WORKSPACE","rows":[{"datasource":"$DATASOURCE","written":{"table":"events"}}]}""",
                    ),
                ),
            headers,
        )

    private fun sendAs(
        builder: HttpRequest.Builder,
        headers: Map<String, String>,
    ): HttpResponse<String> {
        builder.header("DP-Correlation-Id", LAKE_CORRELATION_ID)
        headers.forEach { (name, value) -> builder.header(name, value) }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    /** #792 — a key of [kind] with its own [role] in uat's `api_keys`, its `service` identity first (keys v2 A13). */
    private fun seedKindKeyOnUat(
        name: String,
        kind: String,
        role: String,
    ): E2eAuth.SeededKey {
        val key = E2eAuth.generateKey(name)
        val identity = UUID.randomUUID().toString()
        uatJdbc.execute(
            "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin, kind)" +
                " VALUES ('$identity', '${key.id}@keys.invalid', '$name', 'key', '${key.id}', TRUE, FALSE, 'service')",
        )
        uatJdbc.execute(
            "INSERT INTO api_keys (id, user_id, created_by, name, key_hash, workspace_id, kind, role)" +
                " VALUES ('${key.id}', '$identity', '$ADMIN_USER_ID', '$name', '${key.hash}', '$WORKSPACE_ID_TEXT', '$kind', '$role')",
        )
        return key
    }

    /** #792 — a person who is a [role] member of the suite's workspace on uat; their session JWT. */
    private fun seedMemberOnUat(
        id: String,
        role: String,
    ): String {
        uatJdbc.execute(
            SharedE2e.withHumanDirectory(
                "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin)" +
                    " VALUES ('$id', 'e2e-$role-792@datapipelines.test', 'E2E $role', 'test', 'e2e-$role-792', TRUE, FALSE)",
            ),
        )
        uatJdbc.execute("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES ('$WORKSPACE_ID_TEXT', '$id', '$role')")
        return E2eSession.jwt(SECRET, id, "e2e-$role-792@datapipelines.test", WORKSPACE)
    }

    /**
     * #300 — the sender's parameter-set slot, end to end. Since 194d the promotion beans were
     * built WITHOUT the set collaborators (a `= null` default nobody wired), so `promote()`
     * silently sent no sets and the promoter lens's set arm admitted nothing; no test drove a set
     * through the SENDER (the transfer E2E posts straight to the receiver's push). This case does:
     * a released constants-only set on dev, promoted by name through the four-argument
     * `promote`, must be live on uat at dev's version. Red when the sender drops set roots.
     */
    @Test
    @Order(54)
    fun `a released parameter set promotes through the SENDER and is live on uat at dev's version`() {
        createReleasedSetOn(portDev, PROMO_SET)

        val applied = promoteSetsOrExplain(PROMO_SET)

        assertEquals(listOf("parameter_set" to listOf(PROMO_SET)), appliedSteps(applied))
        assertEquals(1, applied["parameter_sets"], "one set root")
        assertEquals(0, applied["templates"], "a constants-only set pins no template")
        assertAll(
            { assertEquals(1, devParameterSetVersion(PROMO_SET), "dev's current version") },
            { assertEquals(devParameterSetVersion(PROMO_SET), uatParameterSetVersion(PROMO_SET), "uat's current version") },
            { assertEquals(devParameterSetHash(PROMO_SET), uatParameterSetHash(PROMO_SET), "body hash") },
        )
    }

    /**
     * #313 — the PAGE promotes a set. The promotion page's form post (`POST
     * /promotion/promote`, session-only, CSRF double-submit) carries the new
     * `parameter_set` field; the flash must name the applied set count, and uat must hold the
     * set at dev's version — the same sender path the case above proves at the service level,
     * now through the one production surface that reaches it. Red when the page sends no set
     * names (the three-argument overload's `emptyList()`).
     */
    @Test
    @Order(55)
    fun `a parameter set promotes from the PAGE - the form post reaches the sender's set slot`() {
        createReleasedSetOn(portDev, PAGE_SET)

        val response =
            given()
                .port(portDev)
                .asSession(adminSession())
                .contentType(ContentType.URLENC)
                .formParam("selection", "parameter_set|$PAGE_SET")
                .`when`()
                .post("/promotion/promote")
                .then()
                .extract()

        assertEquals(302, response.statusCode(), "the action answers a redirect flash")
        // #523 (§F): the redirect carries the held result's token; the SAME session reads the block, a new one does not.
        val block = heldResultBlock(response)
        assertTrue(block.contains("data-state=\"completed\""), "the result block of a completed run, was: $block")
        assertTrue(block.contains(PAGE_SET), "the applied step names the set: $block")

        assertAll(
            { assertEquals(1, devParameterSetVersion(PAGE_SET), "dev's current version") },
            { assertEquals(devParameterSetVersion(PAGE_SET), uatParameterSetVersion(PAGE_SET), "uat's current version") },
            { assertEquals(devParameterSetHash(PAGE_SET), uatParameterSetHash(PAGE_SET), "body hash") },
        )
    }

    /**
     * The sender's dashboard arm re-derived (the orchestrator's pass, O1): a dashboard root whose pins uat
     * lacks contributes its pins' dependency entries to the batch's VISUALIZATION arm and its own payload
     * alone to the DASHBOARD arm, so the receiver binds each entry with the right reader and lands the
     * visualizations before the dashboard that pins them (D61). One of the two pins is ALSO an explicit
     * visualization root — the arms' deduplication by name + version + hash is what keeps it one entry.
     *
     * The §12 walk is real: a dashboard is promotable only when its SOURCE pipeline is (the view admits a
     * dashboard whose every source is newer), so the case bumps CHILD, sends it as a PIPELINE root, and the
     * dashboard's by-reference pin @3 resolves against the version the SAME batch just landed. Red at
     * 3f50873c: the pins travelled inside the DASHBOARD arm and uat's reader refused the first one
     * `dashboard.validation.body_invalid`, rolling the whole batch back.
     */
    @Test
    @Order(60)
    fun `a released visualization and a dashboard bundling its pins promote through the SENDER (#10 L1c)`() {
        createReleasedVisualizationOn(portDev, VIZ_A)
        createReleasedVisualizationOn(portDev, VIZ_B)
        bumpAndRelease(CHILD)
        createReleasedDashboardOn(portDev, PAGE_DASH, listOf(VIZ_A to VIZ_B))

        val applied = promoteTransferOrExplain(listOf(VIZ_A), listOf(PAGE_DASH), pipelines = listOf(CHILD))

        assertEquals(1, applied["pipelines"], "the dashboard's source, at the version the dashboard pins")
        assertEquals(2, applied["visualizations"], "the root and the dashboard's second pin")
        assertEquals(1, applied["dashboards"], "the dashboard alone")
        // #523: one step per object, bottom-up — the dashboard's source, the two charts, then the dashboard.
        assertEquals(listOf("pipeline", "visualization", "visualization", "dashboard"), appliedSteps(applied).map { it.first })
        assertAll(
            {
                assertEquals(
                    1,
                    artifactVersion(devJdbc, "visualizations", VIZ_A),
                    "dev's viz",
                )
            },
            {
                assertEquals(
                    1,
                    artifactVersion(uatJdbc, "visualizations", VIZ_A),
                    "uat's viz",
                )
            },
            {
                assertEquals(
                    artifactHash(devJdbc, "visualizations", "visualization_versions", "visualization_id", VIZ_A),
                    artifactHash(uatJdbc, "visualizations", "visualization_versions", "visualization_id", VIZ_A),
                    "the visualization's body hash",
                )
            },
            {
                assertEquals(
                    1,
                    artifactVersion(uatJdbc, "visualizations", VIZ_B),
                    "uat's second pin — the dashboard's dependency entry",
                )
            },
            { assertEquals(1, artifactVersion(devJdbc, "dashboards", PAGE_DASH), "dev's dash") },
            { assertEquals(1, artifactVersion(uatJdbc, "dashboards", PAGE_DASH), "uat's dash") },
            {
                assertEquals(
                    artifactHash(devJdbc, "dashboards", "dashboard_versions", "dashboard_id", PAGE_DASH),
                    artifactHash(uatJdbc, "dashboards", "dashboard_versions", "dashboard_id", PAGE_DASH),
                    "the dashboard's body hash",
                )
            },
        )
    }

    /**
     * The PAGE posts both families — the form's family slots reach the six-argument promote. Its dashboard
     * root is a NEW one pinning the same new visualization (Order 60 already moved PAGE_DASH to uat, and a
     * same-version-same-hash root is REFUSED, not silently re-sent — Order 20's rule), so the flash must
     * carry one of each and uat must hold both.
     */
    @Test
    @Order(61)
    fun `the PAGE posts both families - the form's family slots reach the six-argument promote`() {
        createReleasedVisualizationOn(portDev, VIZ_PAGE)
        createReleasedDashboardOn(portDev, PAGE_DASH_2, listOf(VIZ_PAGE to VIZ_PAGE))

        val response =
            given()
                .port(portDev)
                .asSession(adminSession())
                .contentType(ContentType.URLENC)
                .formParam("selection", "visualization|$VIZ_PAGE")
                .formParam("selection", "dashboard|$PAGE_DASH_2")
                .`when`()
                .post("/promotion/promote")
                .then()
                .extract()

        assertEquals(302, response.statusCode(), "the action answers a redirect flash")
        val block = heldResultBlock(response)
        assertTrue(block.contains("data-state=\"completed\""), "the result block of a completed run, was: $block")
        assertTrue(block.contains(VIZ_PAGE) && block.contains(PAGE_DASH_2), "the applied steps name both objects: $block")
        assertAll(
            { assertEquals(1, artifactVersion(uatJdbc, "visualizations", VIZ_PAGE), "uat's viz") },
            { assertEquals(1, artifactVersion(uatJdbc, "dashboards", PAGE_DASH_2), "uat's new dashboard") },
        )
    }

    // ------------------------------------------------------------------ #1040 method routes: an API is its own promotion row (#879)

    /**
     * #1040's GET and POST at one path, at level 2 (#879). The PIPELINE's press keeps the omission (O10: an API never
     * travels with its pipeline). Then each route is pressed by itself: ONE step of family `api_endpoint`, the route
     * created on uat with dev's RELEASED numbers and hashes, serving the highest; its two numbers equal what uat's binding
     * rows read before the press give (none: 0 and 0). Only AFTER both arrive does uat bind and grant its own key, and
     * then the GET and the POST are served. #1153: uat's key of the same NAME as dev's granted key holds no row from any
     * press.
     */
    @Test
    @Order(70)
    fun `a GET and a POST at one path promote - each lands staged with dev's numbers and hashes, no key counts, no grant travels`() {
        createPipelineOn(portDev, API_PIPELINE, dqlNode("read", DATASOURCE, LEAF_TEMPLATE))
        publishOn(portDev, API_PATH, "GET", API_PIPELINE, 1)
        val devPost = publishOn(portDev, API_PATH, "POST", API_PIPELINE, 1)
        // Keys are environment-local (#1153): uat holds a key of the same NAME, and a promotion binds it nowhere.
        val devWriter = mintOn(portDev, API_WRITER)
        val uatWriter = mintKeyOn(portUat, API_WRITER)
        grantOn(portDev, devWriter, API_PATH, "POST")
        assertEquals(devPost, devJdbc.scalar("SELECT endpoint_id::text FROM endpoint_key_bindings WHERE api_key_id = '$devWriter'"))

        pressOmittingApi(API_PIPELINE, listOf("GET" to API_PATH, "POST" to API_PATH))
        val routesBefore = uatJdbc.scalar("SELECT count(*)::text FROM published_endpoints WHERE workspace_id = '$WORKSPACE_ID_TEXT'")
        val bindingsBefore = uatBindingRows()

        val get = pressApi(API_PATH)
        val getStaged = stagedCreated(get, API_PATH, "GET")
        val post = pressApi("POST $API_PATH")
        val postStaged = stagedCreated(post, API_PATH, "POST")

        assertAll(
            { assertEquals("0", routesBefore, "BEFORE: uat holds no route of the workspace") },
            { assertEquals("", bindingsBefore, "BEFORE: uat holds no binding row of the workspace") },
            getStaged,
            postStaged,
            { assertEquals("0", uatRouteCount(API_PATH, "GET"), "A4: staged GET is absent from published_endpoints") },
            { assertEquals("0", uatRouteCount(API_PATH, "POST"), "A4: staged POST is absent from published_endpoints") },
            { assertEquals("0", uatBindingCountOfKeyNamed(API_WRITER), "no press made a row for uat's key of the same name") },
        )
        // Staged routes refuse with opaque 404 endpoint.not_found and no Allow header.
        val stagedGetCall = call(uatWriter.second, "GET", API_PATH)
        val stagedPostCall = call(uatWriter.second, "POST", API_PATH, "e2e-70-${UUID.randomUUID()}")
        assertAll(
            { assertEquals(404, stagedGetCall.statusCode(), "staged GET refuses 404: ${stagedGetCall.asString()}") },
            { assertEquals("endpoint.not_found", errorCodeOf(stagedGetCall)) },
            { assertEquals(null, stagedGetCall.header("Allow"), "no Allow header on never-active staged GET") },
            { assertEquals(404, stagedPostCall.statusCode(), "staged POST refuses 404: ${stagedPostCall.asString()}") },
            { assertEquals("endpoint.not_found", errorCodeOf(stagedPostCall)) },
            { assertEquals(null, stagedPostCall.header("Allow"), "no Allow header on never-active staged POST") },
        )
        // Activate v1 locally on uat (simulating operator activation) so Order 71 can prove continued service of a
        // previously eligible target version while a newer moved-pin v2 arrives staged.
        activateLocallyOnUat(API_PATH, "GET", API_PIPELINE, 1)
        activateLocallyOnUat(API_PATH, "POST", API_PIPELINE, 1)
        bindOn(portUat, uatWriter.first, API_PATH)
        grantOn(portUat, uatWriter.first, API_PATH, "POST")
        val served = call(uatWriter.second, "GET", API_PATH)
        val written = call(uatWriter.second, "POST", API_PATH, "e2e-70-active-${UUID.randomUUID()}")
        assertAll(
            { assertEquals(200, served.statusCode(), "AFTER local activation + bind: GET served ${served.asString()}") },
            { assertEquals(200, written.statusCode(), "AFTER local activation + grant: POST served ${written.asString()}") },
        )
    }

    /**
     * #1040 / #1291 A4 — moved POST pin against a previously eligible target version: PRESS A (pipeline alone) leaves
     * the route untouched; PRESS B (POST route alone) stages release 2 in `promotion_staged_version` with zero key
     * counts while uat STILL serves its previously eligible release 1 (`API_PIPELINE@1`).
     */
    @Test
    @Order(71)
    fun `a POST route whose pin moved on dev - the pipeline press leaves it, its own press stages v2 while eligible v1 keeps serving`() {
        val pointerBefore = uatPointer(API_PATH, "POST")
        val pinBefore = uatServedPin(API_PATH, "POST")
        bumpAndRelease(API_PIPELINE)
        val devPost = devJdbc.scalar("SELECT id::text FROM published_endpoints WHERE path_pattern = '$API_PATH' AND method = 'POST'")
        movePinOn(portDev, devPost, API_PIPELINE, 2)
        val getRows = uatVersionRows(API_PATH, "GET")
        val before = uatRouteState(API_PATH, "POST")
        val bindingsBefore = uatBindingRows()

        val relay = PromotionRecordingRelay(devTargetBaseUrl())
        val pressA =
            try {
                withDevTargetAt(relay.url) { promoteOrExplain(API_PIPELINE) }
            } finally {
                relay.close()
            }
        val afterA = uatRouteState(API_PATH, "POST")
        val pinAfterA = uatServedPin(API_PATH, "POST")
        val pressB = pressApi("POST $API_PATH")

        val row = apiObject(pressB)
        assertAll(
            { assertEquals("1", pointerBefore, "BEFORE: uat serves release 1 of the POST route") },
            { assertEquals("$API_PIPELINE@1", pinBefore, "BEFORE: the served release pins the pipeline's release 1") },
            { assertTrue(appliedSteps(pressA).none { it.first == "api_endpoint" }, "PRESS A sends no API step: ${appliedSteps(pressA)}") },
            {
                assertTrue(
                    relay.pushes().isNotEmpty() &&
                        relay.pushes().all {
                            mapper
                                .readTree(
                                    it.body,
                                ).path("family")
                                .asText() != "api_endpoint"
                        },
                    "PRESS A's pushes carry no api_endpoint step: ${relay.pushes().map { it.path }}",
                )
            },
            { assertEquals(before, afterA, "PRESS A: uat's route row, version rows and pointer byte-equal") },
            { assertEquals("$API_PIPELINE@1", pinAfterA, "PRESS A: the served release still pins the OLD pipeline release") },
            { assertEquals(listOf(listOf(2, "added", "staged")), stagedOutcomesOf(row), "PRESS B: v2 added staged") },
            { assertEquals(false, row["object_created"], "PRESS B: the route existed") },
            { assertTrue("callable_keys" !in row && "bound_nodes" !in row, "PRESS B: no key numbers: $row") },
            { assertTrue(devVersionRows(API_PATH, "POST").last() in uatStagedApiVersions(API_PATH, "POST"), "uat stages dev's v2 hash") },
            { assertEquals("1", uatPointer(API_PATH, "POST"), "uat still SERVES previously eligible release 1") },
            { assertEquals(getRows, uatVersionRows(API_PATH, "GET"), "the GET sibling is untouched") },
            { assertEquals(bindingsBefore, uatBindingRows(), "neither press touches uat's binding table") },
        )
    }

    /** The number of uat's binding rows held by uat's key named [name]. */
    private fun uatBindingCountOfKeyNamed(name: String): String =
        uatJdbc.scalar(
            "SELECT count(*)::text FROM endpoint_key_bindings b JOIN api_keys k ON k.id = b.api_key_id WHERE k.name = '$name'",
        )

    /**
     * #1291 A1 — a target whose inventory lacks `envelope_version: 1` is refused `steps_unsupported` after reading that
     * inventory ONCE with 0 pushes; an envelope v1 target omitting `api_endpoint` refuses an API press with
     * `steps_unsupported` naming `family = api_endpoint` and 0 pushes.
     */
    @Test
    @Order(72)
    fun `sender refuses target without envelope v1 and API toward target omitting api_endpoint - one read, no push`() {
        bumpAndRelease(API_PIPELINE)
        val pre523 = standInRefusal(null) { promote(API_PIPELINE) }
        val noApi = standInRefusal(1) { press(endpoints = listOf(API_PATH)) }
        assertAll(
            { assertEquals("pipeline.promotion.steps_unsupported", pre523.code, "code; details=${pre523.details}") },
            { assertEquals(mapOf("required" to 1, "reported" to null), pre523.details, "envelope v1 required, none reported") },
            { assertEquals(1, pre523.inventories, "the press read the target's inventory exactly once") },
            { assertEquals(0, pre523.pushes, "nothing was sent") },
            { assertEquals("pipeline.promotion.steps_unsupported", noApi.code, "omitted api_endpoint: code; details=${noApi.details}") },
            { assertEquals(mapOf("family" to "api_endpoint"), noApi.details, "omitted api_endpoint details") },
            { assertEquals(1, noApi.inventories, "omitted api_endpoint: inventory GETs +1") },
            { assertEquals(0, noApi.pushes, "omitted api_endpoint: pushes +0") },
        )
    }

    /** What a stand-in target counted for one refused press. */
    private class StandInRefusal(
        val code: String,
        val details: Any?,
        val inventories: Int,
        val pushes: Int,
    )

    /** Presses [block] against a stand-in whose inventory advertises [level] (`null`: no `promotion_steps` member). */
    private fun standInRefusal(
        level: Int?,
        block: () -> Any?,
    ): StandInRefusal {
        val inventories =
            java.util.concurrent.atomic
                .AtomicInteger()
        val pushes =
            java.util.concurrent.atomic
                .AtomicInteger()
        val stub =
            com.sun.net.httpserver.HttpServer
                .create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        // No level: an older target's answer. A level: the stub inventory every test that plays a target answers, its
        // stored releases empty, so nothing but the level can refuse the press.
        val document =
            level?.let {
                PromotionStubInventory.document(
                    workspace = WORKSPACE,
                    olderLists = """"datasources":["$DATASOURCE"]""",
                    rows = emptyList(),
                    deployment = "stand-in",
                    promotionSteps = it,
                )
            }
                ?: """{"data":{"deployment":"stand-in","authoring_enabled":false,"workspace":"$WORKSPACE","datasources":["$DATASOURCE"]}}"""
        stub.createContext("/api/v1/promotion/inventory") { exchange ->
            inventories.incrementAndGet()
            val body = document.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        stub.createContext("/api/v1/promotion/push") { exchange ->
            pushes.incrementAndGet()
            exchange.sendResponseHeaders(500, -1)
            exchange.close()
        }
        stub.start()
        try {
            val refused = withDevTargetAt("http://127.0.0.1:${stub.address.port}") { runCatching { block() }.exceptionOrNull() }
            val error = checkNotNull(refused) { "the promotion must be refused" }
            return StandInRefusal(codeOf(error), detailsOf(error), inventories.get(), pushes.get())
        } finally {
            stub.stop(0)
        }
    }

    /**
     * #1111 (auth.md §7.7) and #1153 (record D5) — the namespace-writes opt-in is a development credential's, never
     * promotion content, and no binding travels at all. At level 2 (#879) the API under `NS_PATH` arrives by its OWN
     * step; only then does uat's administrator bind its own key AT `NS_PATH`, as #1153 had it (nothing is bound at `/`:
     * Order 77 asserts that), and mark it by SQL. Every later press of this Order and the next leaves the binding table
     * byte-equal. Every read is taken into a local and asserted at the end, so a red read never skips the setup later
     * Orders need.
     */
    @Test
    @Order(73)
    fun `a marked binding does not travel, and a re-promotion keeps the receiver's own marked row`() {
        createPipelineOn(portDev, NS_PIPELINE, dqlNode("read", DATASOURCE, LEAF_TEMPLATE))
        val devGet = publishOn(portDev, NS_PATH, "GET", NS_PIPELINE, 1)
        val devKey = mintOn(portDev, NS_KEY)
        val uatKey = mintOn(portUat, NS_KEY)
        val uatLocal = mintOn(portUat, NS_LOCAL_KEY)
        given()
            .port(portDev)
            .contentType(ContentType.JSON)
            .asSession(adminSession())
            .body("""{"api_key_id": "$devKey", "path_prefix": "$NS_PATH", "allow": true}""")
            .`when`()
            .post("/api/v1/endpoints/bindings")
            .then()
            .statusCode(201)
        assertEquals("GET:true", marks(devJdbc, devKey, NS_PATH), "setup: dev holds the opt-in")

        pressOmittingApi(NS_PIPELINE, listOf("GET" to NS_PATH))
        val arrived = stagedCreated(pressApi(NS_PATH), NS_PATH, "GET")
        val readA = marks(uatJdbc, uatKey, NS_PATH)
        activateLocallyOnUat(NS_PATH, "GET", NS_PIPELINE, 1)
        bindOn(portUat, uatLocal, NS_PATH)
        val readB = marks(uatJdbc, uatLocal, NS_PATH)
        // A marker uat holds (a dormant grant kept from an earlier posture): only SQL can set one with authoring off.
        uatJdbc.execute(
            "UPDATE endpoint_key_bindings SET allow_namespace_writes = TRUE WHERE api_key_id = '$uatLocal' AND path_prefix = '$NS_PATH'",
        )
        val readC = marks(uatJdbc, uatLocal, NS_PATH)
        // …and one dev withdrew never travels either.
        given()
            .port(portDev)
            .contentType(ContentType.JSON)
            .asSession(adminSession())
            .body("""{"api_key_id": "$devKey", "path_prefix": "$NS_PATH", "allow": false}""")
            .`when`()
            .post("/api/v1/endpoints/bindings")
            .then()
            .statusCode(201)
        bumpAndRelease(NS_PIPELINE)
        movePinOn(portDev, devGet, NS_PIPELINE, 2)
        val bindingsBefore = uatBindingRows()
        promoteOrExplain(NS_PIPELINE)
        pressApi(NS_PATH)
        val bindingsAfter = uatBindingRows()
        val readD = marks(uatJdbc, uatLocal, NS_PATH)
        val readE = marks(uatJdbc, uatKey, NS_PATH)
        val readF = marks(devJdbc, devKey, NS_PATH)
        assertAll(
            arrived,
            { assertEquals("", readA, "A: uat's key of the same name holds no row: the binding did not travel") },
            { assertEquals("GET:false", readB, "B: uat's administrator binds its own key at $NS_PATH, unmarked") },
            { assertEquals("GET:true", readC, "C: the receiver's own row, marked") },
            { assertEquals(bindingsBefore, bindingsAfter, "the re-presses leave uat's binding table byte-equal") },
            { assertEquals("GET:true", readD, "D: the re-promotion leaves the receiver's marked row as it was") },
            { assertEquals("", readE, "E: the re-promotion binds the same-named key nowhere either") },
            { assertEquals("GET:false", readF, "F: dev's withdrawal stands on dev") },
        )
    }

    private fun marks(
        jdbc: Jdbc,
        key: String,
        prefix: String,
    ): String =
        jdbc.scalar(
            "SELECT coalesce(string_agg(method || ':' || allow_namespace_writes::text, ','), '') FROM endpoint_key_bindings " +
                "WHERE api_key_id = '$key' AND path_prefix = '$prefix'",
        )

    /**
     * #523 (§H, R2a) — the root Order 73 delivered is NOT newer: uat stores dev's newest release (2) although it still
     * serves 1, so a press of it is refused before any run exists, `pipeline.promotion.not_newer`, counted at a relay:
     * one inventory GET, no push. #879: the Order's NEW write route is first DELIVERED by its own step (created; 0 and 0);
     * only then is its replay pressed — `not_newer`, family `api_endpoint`, `target_version` read from uat's rows, one
     * inventory GET and no push at a relay scoped to that press. uat's binding table is byte-equal across the Order.
     */
    @Test
    @Order(74)
    fun `a root uat already stores, and an API it already stores, are refused not_newer before any push - counted at a relay`() {
        val devWriter = mintOn(portDev, NS_WRITER)
        given()
            .port(portDev)
            .contentType(ContentType.JSON)
            .asSession(adminSession())
            .body("""{"api_key_id": "$devWriter", "path_prefix": "$NS_PATH", "allow": true}""")
            .`when`()
            .post("/api/v1/endpoints/bindings")
            .then()
            .statusCode(201)
        publishOn(portDev, "$NS_PATH/write", "POST", NS_PIPELINE, 2)
        val stored = uatLandedVersion(NS_PIPELINE)
        assertAll(
            { assertEquals(2, stored, "setup: uat stores version 2") },
            { assertEquals(1, uatPipelineVersion(NS_PIPELINE), "setup: uat still serves version 1") },
            { assertEquals(stored, devPipelineVersion(NS_PIPELINE), "setup: dev's newest release is the one uat stores") },
        )
        val bindings = uatBindingRows()
        val accepted = uatAcceptedCount()
        val tables = uatWorkspaceTables(WORKSPACE_ID_TEXT) + "\n" + uatEndpointTables()
        val root = relayedRefusal { promote(NS_PIPELINE) }
        val rootTables = uatWorkspaceTables(WORKSPACE_ID_TEXT) + "\n" + uatEndpointTables()
        val rootAccepted = uatAcceptedCount()

        val delivered = stagedCreated(pressApi("POST $NS_PATH/write"), "$NS_PATH/write", "POST")
        val api = relayedRefusal { press(endpoints = listOf("POST $NS_PATH/write")) }

        val rootOffender = (root.details["offenders"] as List<*>).single() as Map<*, *>
        val apiOffenders = api.details["offenders"] as List<*>
        assertAll(
            { assertEquals("pipeline.promotion.not_newer", root.code, "root: code; details=${root.details}") },
            { assertEquals(NS_PIPELINE, rootOffender["name"], "root: the submitted root") },
            { assertEquals(stored, rootOffender["target_version"], "root: T, read from uat's rows") },
            { assertEquals(1 to 0, root.inventories to root.pushes, "root: one inventory read, no push") },
            { assertEquals(accepted, rootAccepted, "root: no accepted audit row") },
            { assertEquals(tables, rootTables, "root: uat's tables as they were") },
            delivered,
            { assertEquals("pipeline.promotion.not_newer", api.code, "API: code; details=${api.details}") },
            { assertEquals(1, apiOffenders.size, "API: one offender: $apiOffenders") },
            { assertEquals("api_endpoint", (apiOffenders.single() as Map<*, *>)["family"], "API: the family") },
            {
                assertEquals(
                    1,
                    (apiOffenders.single() as Map<*, *>)["target_version"],
                    "API: T, read from uat's staged row",
                )
            },
            { assertEquals(1 to 0, api.inventories to api.pushes, "API: one inventory read, no push") },
            { assertEquals(bindings, uatBindingRows(), "uat's binding table byte-equal across the Order") },
        )
    }

    /** What a relay scoped to one refused press counted, and the refusal. */
    private class RelayedRefusal(
        val code: String,
        val details: Map<*, *>,
        val inventories: Int,
        val pushes: Int,
    )

    private fun relayedRefusal(block: () -> Any?): RelayedRefusal {
        val relay = PromotionRecordingRelay(devTargetBaseUrl())
        val refused =
            try {
                withDevTargetAt(relay.url) { runCatching { block() }.exceptionOrNull() }
            } finally {
                relay.close()
            }
        // A press that was NOT refused is reported by the caller's code assertion, beside every other assertion of its case.
        val error = refused ?: return RelayedRefusal(NOT_REFUSED, emptyMap<String, Any?>(), relay.inventoryReads(), relay.pushes().size)
        return RelayedRefusal(codeOf(error), detailsOf(error) as Map<*, *>, relay.inventoryReads(), relay.pushes().size)
    }

    // ------------------------------------------------------------------ #1153 who can call a promoted API is decided on uat

    /**
     * #1153 (record D5, A20) at level 2 (#879) — a new GET API under a node uat bound is callable on arrival by that
     * node's keys only. The Order's first API arrives by its own step (the folder is published on uat now); uat's
     * administrator binds K1 at the folder; the second API of that folder, pressed alone, is created, and its two numbers
     * are read from the ANSWER at creation, before any later grant on uat, beside the distinct keys a real call serves.
     */
    @Test
    @Order(75)
    fun `a new GET API under a node uat bound lands staged and refuses even the bound key until activated`() {
        createPipelineOn(portDev, KSEED, dqlNode("read", DATASOURCE, LEAF_TEMPLATE))
        publishOn(portDev, "$KPARENT/first", "GET", KSEED, 1)
        pressOmittingApi(KSEED, listOf("GET" to "$KPARENT/first"))
        pressApi("$KPARENT/first")
        activateLocallyOnUat("$KPARENT/first", "GET", KSEED, 1)
        k1 = mintKeyOn(portUat, K1_NAME)
        k2 = mintKeyOn(portUat, K2_NAME)
        bindOn(portUat, k1.first, KPARENT)
        createPipelineOn(portDev, KNEW, dqlNode("read", DATASOURCE, LEAF_TEMPLATE))
        publishOn(portDev, "$KPARENT/second", "GET", KNEW, 1)
        pressOmittingApi(KNEW, listOf("GET" to "$KPARENT/second"))

        val second = stagedCreated(pressApi("$KPARENT/second"), "$KPARENT/second", "GET")
        val eligibleFirst = call(k1.second, "GET", "$KPARENT/first")
        val byK1 = call(k1.second, "GET", "$KPARENT/second")
        val byK2 = call(k2.second, "GET", "$KPARENT/second")
        assertAll(
            second,
            { assertEquals(200, eligibleFirst.statusCode(), "previously eligible sibling keeps serving: ${eligibleFirst.asString()}") },
            { assertEquals(404, byK1.statusCode(), "A4: staged route refuses even bound K1 with opaque 404: ${byK1.asString()}") },
            { assertEquals("endpoint.not_found", errorCodeOf(byK1)) },
            { assertEquals(null, byK1.header("Allow"), "no Allow header on staged route") },
            { assertEquals(404, byK2.statusCode(), "A4: staged route refuses K2 with opaque 404: ${byK2.asString()}") },
            { assertEquals("endpoint.not_found", errorCodeOf(byK2)) },
            { assertEquals("GET@$KPARENT", uatRowsOf(k1.first), "K1's one row, as uat's administrator made it") },
        )
    }

    @Test
    @Order(76)
    fun `a new POST route lands staged and refuses before local activation and exact grant`() {
        createPipelineOn(portDev, KWRITE, dqlNode("read", DATASOURCE, LEAF_TEMPLATE))
        publishOn(portDev, KWRITES_PATH, "POST", KWRITE, 1)
        pressOmittingApi(KWRITE, listOf("POST" to KWRITES_PATH))
        val grantsBefore = uatGrantRows()

        val stagedCheck = stagedCreated(pressApi("POST $KWRITES_PATH"), KWRITES_PATH, "POST")
        val grantsAfterPress = uatGrantRows()
        val whileStaged = call(k1.second, "POST", KWRITES_PATH, "e2e-76-w1-${UUID.randomUUID()}")
        activateLocallyOnUat(KWRITES_PATH, "POST", KWRITE, 1)
        grantOn(portUat, k1.first, KWRITES_PATH, "POST")
        val window2 = uatRowsOf(k1.first)
        val window3 = call(k1.second, "POST", KWRITES_PATH, "e2e-76-w3-${UUID.randomUUID()}")
        assertAll(
            stagedCheck,
            { assertEquals(grantsBefore, grantsAfterPress, "WINDOW 1: the grant table as before the press") },
            { assertEquals(404, whileStaged.statusCode(), "WINDOW 1: staged POST refuses 404: ${whileStaged.asString()}") },
            { assertEquals(null, whileStaged.header("Allow"), "no Allow header on staged POST") },
            { assertEquals("GET@$KPARENT,POST@$KWRITES_PATH", window2, "WINDOW 2: the exact grant, read back") },
            { assertEquals(200, window3.statusCode(), "WINDOW 3: K1's POST after activation + grant: ${window3.asString()}") },
            { assertEquals("SUCCESS", window3.jsonPath().getString("status"), "WINDOW 3: the execution's status") },
        )
    }

    @Test
    @Order(77)
    fun `a new GET API with nothing bound above it lands staged with opaque 404 and zero bindings`() {
        val nodes = listOf("/", "/promo", "/promo/v1", "/promo/v1/kfree", KFREE_PATH).associateWith { uatRowsAt(it) }
        assertEquals(nodes.keys.associateWith { "0" }, nodes, "BEFORE: no binding row at any node of the route")
        createPipelineOn(portDev, KFREE, dqlNode("read", DATASOURCE, LEAF_TEMPLATE))
        publishOn(portDev, KFREE_PATH, "GET", KFREE, 1)
        pressOmittingApi(KFREE, listOf("GET" to KFREE_PATH))

        val stagedCheck = stagedCreated(pressApi(KFREE_PATH), KFREE_PATH, "GET")
        val window1 = listOf(k1, k2).map { call(it.second, "GET", KFREE_PATH) }
        assertAll(
            stagedCheck,
            { assertEquals(listOf(404, 404), window1.map { it.statusCode() }, "A4: staged route refuses both keys with 404") },
            { assertEquals(listOf("endpoint.not_found", "endpoint.not_found"), window1.map(::errorCodeOf)) },
            { assertEquals(listOf<String?>(null, null), window1.map { it.header("Allow") }) },
        )
    }

    @Test
    @Order(78)
    fun `a key uat bound at the root still cannot call a staged GET API on arrival`() {
        k3 = mintKeyOn(portUat, K3_NAME)
        bindOn(portUat, k3.first, "/")
        listOf("/promo", "/promo/v1", "/promo/v1/kroot", KROOT_PATH).forEach { node ->
            assertEquals("0", uatRowsAt(node), "setup: no row at $node")
        }
        createPipelineOn(portDev, KROOT, dqlNode("read", DATASOURCE, LEAF_TEMPLATE))
        publishOn(portDev, KROOT_PATH, "GET", KROOT, 1)
        pressOmittingApi(KROOT, listOf("GET" to KROOT_PATH))

        val stagedCheck = stagedCreated(pressApi(KROOT_PATH), KROOT_PATH, "GET")
        val refused = call(k3.second, "GET", KROOT_PATH)
        assertAll(
            stagedCheck,
            { assertEquals(404, refused.statusCode(), "A4: root-bound K3 still gets 404 on staged route: ${refused.asString()}") },
            { assertEquals("endpoint.not_found", errorCodeOf(refused)) },
            { assertEquals(null, refused.header("Allow")) },
            { assertEquals("GET@/", uatRowsOf(k3.first), "K3's root row as uat's administrator made it") },
        )
    }

    @Test
    @Order(79)
    fun `the sender writes one envelope v1 API step per route with stage_required and no key member`() {
        val devKey = mintOn(portDev, DK_NAME)
        createPipelineOn(portDev, KBYTES, dqlNode("read", DATASOURCE, LEAF_TEMPLATE))
        publishOn(portDev, KBYTES_READ, "GET", KBYTES, 1)
        publishOn(portDev, KBYTES_WRITE, "POST", KBYTES, 1)
        bindOn(portDev, devKey, KBYTES_READ)
        grantOn(portDev, devKey, KBYTES_WRITE, "POST")
        assertEquals(
            "GET@$KBYTES_READ,POST@$KBYTES_WRITE",
            devJdbc.scalar(
                "SELECT string_agg(method || '@' || path_prefix, ',' ORDER BY method) FROM endpoint_key_bindings " +
                    "WHERE api_key_id = '$devKey'",
            ),
            "setup: dev's key holds the GET binding and the POST grant",
        )
        pressOmittingApi(KBYTES, listOf("GET" to KBYTES_READ, "POST" to KBYTES_WRITE))

        val runs =
            listOf(KBYTES_READ to KBYTES_READ, "POST $KBYTES_WRITE" to KBYTES_WRITE).map { (routeKey, path) ->
                Triple(routeKey, path, promoteThroughStandIn(listOf(routeKey)))
            }
        assertAll(
            runs.flatMap { (routeKey, path, run) ->
                val bytes = run.bodies.singleOrNull().orEmpty()
                val step = if (bytes.isEmpty()) mapper.createObjectNode() else mapper.readTree(bytes)
                listOf(
                    { assertTrue(run.error == null, "$routeKey: no exception; code=${run.error?.let { codeOf(it) }}") },
                    { assertEquals(1, run.bodies.size, "$routeKey: exactly one push") },
                    { assertEquals("api_endpoint", step.path("family").asText(), "$routeKey: envelope v1 api_endpoint step") },
                    { assertEquals(true, step.path("stage_required").asBoolean(), "$routeKey: stage_required is true") },
                    { assertTrue(!bytes.contains("\"bindings\""), "$routeKey: no member named bindings") },
                    { assertTrue(!bytes.contains("\"grants\""), "$routeKey: no member named grants") },
                    { assertTrue(!bytes.contains(devKey), "$routeKey: no key id of dev") },
                    { assertTrue(bytes.contains("\"operation_id\""), "$routeKey: floor: the bytes carry operation_id") },
                    { assertTrue(bytes.contains(path), "$routeKey: floor: the bytes carry the path") },
                )
            },
        )
    }

    @Test
    @Order(81)
    fun `a GET entry naming a key the receiver holds - legacy refused sender_outdated, extra bindings rejected by strict codec`() {
        assertAll(
            { assertEquals("GET@/", uatRowsOf(k3.first), "setup: K3 at the root") },
            { assertEquals("GET@$KPARENT,POST@$KWRITES_PATH", uatRowsOf(k1.first), "setup: K1 at its node") },
            {
                assertEquals(
                    "GET:true",
                    uatJdbc.scalar(
                        "SELECT b.method || ':' || b.allow_namespace_writes::text FROM endpoint_key_bindings b JOIN api_keys k " +
                            "ON k.id = b.api_key_id WHERE k.name = '$NS_LOCAL_KEY' AND b.path_prefix = '$NS_PATH'",
                    ),
                    "setup: Order 73's marked row",
                )
            },
        )
        val kn = mintOn(portUat, KN_NAME)

        assertLegacyEndpointsRefused(
            listOf("GET" to "$KHAND/get"),
            """{"path":"$KHAND/get","pipeline":"$KFREE","bindings":["$KN_NAME"]}""",
        )

        publishOn(portDev, "$KHAND/get", "GET", KFREE, 1)
        val bindings = uatBindingRows()
        val withExtras =
            validEnvelopeApiStep("$KHAND/get", "GET") { payload ->
                payload.putArray("bindings").add(KN_NAME).add(kn)
                payload.putArray("grants").add(KN_NAME).add(kn)
            }
        val rejected = pushTo(portUat, key = SERVER_KEY, body = mapper.writeValueAsString(withExtras))
        assertAll(
            {
                assertEquals(
                    400,
                    rejected.statusCode(),
                    "strict allowlist rejects undeclared bindings/grants: ${rejected.body().take(BODY_CLUE_CHARS)}",
                )
            },
            { assertEquals(STEP_MALFORMED, errorCodeOf(rejected)) },
            { assertEquals("0", uatRouteCount("$KHAND/get", "GET"), "no route created") },
            { assertEquals(bindings, uatBindingRows(), "the binding table byte-equal") },
        )
    }

    @Test
    @Order(82)
    fun `a legacy POST entry granting a key the receiver holds is refused sender_outdated and creates nothing`() {
        assertLegacyEndpointsRefused(
            listOf("POST" to "$KHAND/post"),
            exactPostEntry("$KHAND/post", """"grants":["$KN_NAME"]"""),
        )
    }

    @Test
    @Order(83)
    fun `a legacy GET entry naming a key the receiver does not hold is refused sender_outdated and creates nothing`() {
        assertLegacyEndpointsRefused(
            listOf("GET" to "$KHAND/absent"),
            """{"path":"$KHAND/absent","pipeline":"$KFREE","bindings":["promo-e2e-no-such-key"]}""",
        )
    }

    @Test
    @Order(84)
    fun `a legacy method entry carrying both retired members is refused sender_outdated and creates nothing`() {
        assertLegacyEndpointsRefused(
            listOf("POST" to "$KHAND/both"),
            exactPostEntry("$KHAND/both", """"bindings":["$KN_NAME"],"grants":["$KN_NAME"]"""),
        )
    }

    @Test
    @Order(85)
    fun `a thousand key names in legacy entries are refused sender_outdated - nothing created`() {
        val names = (1..THOUSAND).map { "n%04d".format(it) }
        val quoted = names.joinToString(",") { "'$it'" }
        assertEquals(
            "0",
            uatJdbc.scalar("SELECT count(*)::text FROM api_keys WHERE name IN ($quoted)"),
            "setup: uat holds none of the names",
        )
        val list = names.joinToString(",") { "\"$it\"" }

        assertLegacyEndpointsRefused(
            listOf("GET" to "$KHAND/big-get", "POST" to "$KHAND/big-post"),
            """{"path":"$KHAND/big-get","pipeline":"$KFREE","bindings":[$list]}""",
            exactPostEntry("$KHAND/big-post", """"grants":[$list]"""),
        )
        assertLegacyEndpointsRefused(
            listOf("GET" to "$KHAND/plain-get", "POST" to "$KHAND/plain-post"),
            """{"path":"$KHAND/plain-get","pipeline":"$KFREE"}""",
            exactPostEntry("$KHAND/plain-post", null),
        )
    }

    @Test
    @Order(86)
    fun `A17 - two routes in one envelope v1 step are objects_not_tied, and an old-style batch is sender_outdated - nothing stored`() {
        publishOn(portDev, "$KHAND/a17-one", "GET", KFREE, 1)
        publishOn(portDev, "$KHAND/a17-two", "GET", KFREE, 1)
        val accepted = uatAcceptedCount()
        val endpoints = uatEndpointTables()
        val workspace = uatWorkspaceTables(WORKSPACE_ID_TEXT)
        val twoStep =
            PromotionEnvelopeV1Helper.buildStep(
                workspace = WORKSPACE,
                family = "api_endpoint",
                entries = listOf(validApiStepEntry("$KHAND/a17-one", "GET"), validApiStepEntry("$KHAND/a17-two", "GET")),
                stageRequired = true,
            )
        val two = pushTo(portUat, key = SERVER_KEY, body = mapper.writeValueAsString(twoStep))
        val oldStyle =
            pushTo(
                portUat,
                key = SERVER_KEY,
                body =
                    """{"source_env":"dev","key_fingerprint":"none","workspace":"$WORKSPACE","templates":[],""" +
                        """"pipelines":[${oldStylePipelineEntry(KFREE)},${oldStylePipelineEntry(KWRITE)}],""" +
                        """"endpoints":[{"path":"$KHAND/a17-old","pipeline":"$KFREE","bindings":["$KN_NAME"]}]}""",
            )
        assertAll(
            { assertEquals(400, two.statusCode(), "(1) status: ${two.body().take(BODY_CLUE_CHARS)}") },
            { assertEquals(STEP_MALFORMED, errorCodeOf(two), "(1) code") },
            { assertEquals(REASON_OBJECTS_NOT_TIED, reasonOf(two), "(1) reason") },
            { assertEquals("0", uatRouteCount("$KHAND/a17-one", "GET"), "(1) no route") },
            { assertEquals("0", uatRouteCount("$KHAND/a17-two", "GET"), "(1) no route") },
            { assertEquals(409, oldStyle.statusCode(), "(2) status: ${oldStyle.body()}") },
            { assertEquals("pipeline.promotion.sender_outdated", errorCodeOf(oldStyle), "(2) code") },
            { assertEquals("0", uatRouteCount("$KHAND/a17-old", "GET"), "(2) no route") },
            { assertEquals(endpoints, uatEndpointTables(), "uat's endpoint and binding tables as they were") },
            { assertEquals(workspace, uatWorkspaceTables(WORKSPACE_ID_TEXT), "uat's pipeline and template tables as they were") },
            { assertEquals(accepted, uatAcceptedCount(), "no accepted audit row") },
        )
    }

    @Test
    @Order(90)
    fun `A4 for an API the target does not have - one push of three releases lands staged, then not listed and not_newer at 3`() {
        createPipelineOn(portDev, A4_PIPELINE, dqlNode("read", DATASOURCE, LEAF_TEMPLATE))
        val setup = relayed { promoteOrExplain(A4_PIPELINE) }
        val inventory = uatInventoryData()
        val api = publishOn(portDev, A4_PATH, "GET", A4_PIPELINE, 1, description = "r1")
        movePinOn(portDev, api, A4_PIPELINE, 1, description = "r2")
        movePinOn(portDev, api, A4_PIPELINE, 1, description = "r3")

        val pressed = relayed { pressApi(A4_PATH) }
        val after = uatInventoryData()
        val listed = listedApis()
        val forced = relayedRefusal { press(endpoints = listOf(A4_PATH)) }
        assertAll(
            { assertEquals(listOf(mapOf("pipeline" to listOf(1))), setup.arms, "SETUP: one press, one step, one entry") },
            { assertEquals(1, storedPipeline(inventory, A4_PIPELINE)?.path("version")?.asInt(), "SETUP: uat holds 1") },
            {
                assertEquals(
                    devPipelineHash(A4_PIPELINE),
                    storedPipeline(inventory, A4_PIPELINE)?.path("body_hash")?.asText(),
                    "SETUP: with dev's hash of release 1",
                )
            },
            { assertEquals(null, storedApi(inventory, A4_PATH), "SETUP: uat has no row for the API") },
            { assertEquals(listOf(mapOf("api_endpoint" to listOf(1, 2, 3))), pressed.arms, "(i) ONE push, the API step, 1 to 3") },
            { assertEquals(devVersionRows(A4_PATH, "GET"), uatStagedApiVersions(A4_PATH, "GET"), "(i) uat stages dev's 1 to 3") },
            { assertEquals("0", uatRouteCount(A4_PATH, "GET"), "(i) absent from published_endpoints") },
            { assertEquals(listOf(3, null), newestAndCurrent(after, A4_PATH), "(i) staged inventory reports 3 and null current") },
            { assertEquals(false, A4_PATH in listed, "(i) dev's fresh listing has no row for the API: $listed") },
            { assertEquals("pipeline.promotion.not_newer", forced.code, "(i) forced: ${forced.details}") },
            { assertEquals(3, targetVersionOf(forced), "(i) forced: target_version 3") },
            { assertEquals(listOf(1, 0), listOf(forced.inventories, forced.pushes), "(i) forced: one inventory GET, no push") },
        )
    }

    @Test
    @Order(91)
    fun `A4 for an API the target holds older staged - one push of 4 and 5 stages them, then not_newer at 5`() {
        val api = devJdbc.scalar("SELECT id::text FROM published_endpoints WHERE path_pattern = '$A4_PATH' AND method = 'GET'")
        movePinOn(portDev, api, A4_PIPELINE, 1, description = "r4")
        movePinOn(portDev, api, A4_PIPELINE, 1, description = "r5")

        val pressed = relayed { pressApi(A4_PATH) }
        val after = uatInventoryData()
        val listed = listedApis()
        val forced = relayedRefusal { press(endpoints = listOf(A4_PATH)) }
        assertAll(
            { assertEquals(listOf(mapOf("api_endpoint" to listOf(4, 5))), pressed.arms, "(ii) ONE push, entries 4 then 5") },
            { assertEquals(false, apiObject(pressed.tree)["object_created"], "(ii) staged object already existed") },
            { assertEquals(devVersionRows(A4_PATH, "GET"), uatStagedApiVersions(A4_PATH, "GET"), "(ii) uat stages dev's 1 to 5") },
            { assertEquals(5, uatStagedApiVersions(A4_PATH, "GET").size, "(ii) five staged releases") },
            { assertEquals("0", uatRouteCount(A4_PATH, "GET"), "(ii) still absent from published_endpoints") },
            { assertEquals(listOf(5, null), newestAndCurrent(after, A4_PATH), "(ii) inventory reports 5 and null current") },
            { assertEquals(false, A4_PATH in listed, "(ii) dev's fresh listing omits the API again: $listed") },
            { assertEquals("pipeline.promotion.not_newer", forced.code, "(ii) forced: ${forced.details}") },
            { assertEquals(5, targetVersionOf(forced), "(ii) forced: target_version 5") },
            { assertEquals(listOf(1, 0), listOf(forced.inventories, forced.pushes), "(ii) forced: one inventory GET, no push") },
        )
    }

    @Test
    @Order(92)
    fun `A26 - a history renamed back - P's step then the staged API pinning old at 3`() {
        ensureValueTemplate()
        val root = "test/promo_a26b"
        val path = "/promo/v1/a26b"
        val p = releasedValuePipeline("$root/old", 1)
        promoteOrExplain("$root/old")
        releaseValueAs(p, "$root/new", 2)
        val api = publishOn(portDev, path, "GET", "$root/new", 2)
        releaseValueAs(p, "$root/old", 3)
        movePinOn(portDev, api, "$root/old", 3)
        discardApiVersionOn(portDev, api, 1)

        val pressed = relayed { pressApi(path) }
        val stagedPin = stagedApiPin(path, 2)
        assertAll(
            { assertEquals(listOf("pipeline", "api_endpoint"), pressed.tree.families(), "P's step, then the API's") },
            { assertEquals(listOf(mapOf("pipeline" to listOf(2, 3)), mapOf("api_endpoint" to listOf(2))), pressed.arms, "as counted") },
            { assertEquals("$root/old@1", uatNameAndPointer(p), "P on uat: still old, still serving 1") },
            { assertEquals("$root/old@3:$p", stagedPin, "the staged API version pins old at 3, P's id") },
            { assertEquals("0", uatRouteCount(path, "GET"), "staged API is not in published_endpoints") },
        )
    }

    @Test
    @Order(93)
    fun `A26 - the option the message names - Q's step then the staged API, P2 untouched`() {
        ensureValueTemplate()
        val root = "test/promo_a26o"
        val path = "/promo/v1/a26o"
        val p2 = releasedValuePipeline("$root/old", 1)
        promoteOrExplain("$root/old")
        releaseValueAs(p2, "$root/new", 2)
        val api = publishOn(portDev, path, "GET", "$root/new", 2)
        val q = releasedValuePipeline("$root/another", 2)
        movePinOn(portDev, api, "$root/another", 1)
        discardApiVersionOn(portDev, api, 1)
        val p2Before = uatPipelineRows(p2)

        val pressed = relayed { pressApi(path) }
        val stagedPin = stagedApiPin(path, 2)
        assertAll(
            { assertEquals(listOf("pipeline", "api_endpoint"), pressed.tree.families(), "Q's step, then the API's") },
            { assertEquals(listOf(mapOf("pipeline" to listOf(1)), mapOf("api_endpoint" to listOf(2))), pressed.arms, "as counted") },
            { assertEquals(listOf(q), pressedPipelineIds(pressed), "the pipeline step is Q's, never P2's") },
            { assertEquals("$root/another@1:$q", stagedPin, "the staged API version pins Q at 1, Q's id") },
            { assertTrue(q != p2, "Q is not P2") },
            { assertEquals(p2Before, uatPipelineRows(p2), "P2's rows on uat byte-equal around the press") },
            { assertEquals("$root/old@1", uatNameAndPointer(p2), "P2 still old, still serving 1") },
            { assertEquals("0", uatRouteCount(path, "GET"), "staged API is not in published_endpoints") },
        )
    }

    @Test
    @Order(94)
    fun `A26 - not yet named - the pipeline's one step then the staged API pinning new at 1`() {
        ensureValueTemplate()
        val root = "test/promo_a26n"
        val path = "/promo/v1/a26n"
        val p = releasedValuePipeline("$root/old", 1)
        releaseValueAs(p, "$root/new", 2)
        publishOn(portDev, path, "GET", "$root/new", 1)

        val pressed = relayed { press(pipelines = listOf("$root/new"), endpoints = listOf(path)) }
        val stagedPin = stagedApiPin(path, 1)
        assertAll(
            { assertEquals(listOf("pipeline", "api_endpoint"), pressed.tree.families(), "the pipeline's step, then the API's") },
            { assertEquals(listOf(mapOf("pipeline" to listOf(1, 2)), mapOf("api_endpoint" to listOf(1))), pressed.arms, "as counted") },
            {
                val stagedPipelines =
                    uatJdbc.scalar(
                        "SELECT coalesce(string_agg(logical_name || '@' || version, ',' ORDER BY version), '') " +
                            "FROM promotion_staged_version WHERE family = 'pipeline' AND canonical_identity = '${p.length}:$p'",
                    )
                assertEquals("$root/old@1,$root/new@2", stagedPipelines, "pipeline staged with its new route (A4 rule 3)")
            },
            { assertEquals("", uatNameAndPointer(p), "staged pipeline has no live serving pointer") },
            { assertEquals("$root/new@1:$p", stagedPin, "the staged API version pins new at 1") },
            { assertEquals("0", uatRouteCount(path, "GET"), "staged API is not in published_endpoints") },
        )
    }

    @Test
    @Order(95)
    fun `A26 - the hidden pipeline - one pipeline step before both staged routes`() {
        ensureValueTemplate()
        val root = "test/promo_a26x"
        val pathA = "/promo/v1/a26x/a"
        val pathB = "/promo/v1/a26x/b"
        val p = releasedValuePipeline("$root/old", 1)
        releaseValueAs(p, "$root/new", 2)
        publishOn(portDev, pathA, "GET", "$root/new", 1)
        publishOn(portDev, pathB, "GET", "$root/new", 2)
        releaseValueAs(p, "$root/new", 3, release = false)
        devJdbc.execute("UPDATE pipelines SET current_version = 3 WHERE id = '$p'")
        val hidden = "$root/new" !in promotableNames(plan())

        val pressed = relayed { explained("API promotion of A and B") { press(endpoints = listOf(pathA, pathB)) } }
        val pinA = stagedApiPin(pathA, 1)
        val pinB = stagedApiPin(pathB, 1)
        assertAll(
            { assertEquals(true, hidden, "the pipeline's row is not listed") },
            { assertEquals(listOf("pipeline", "api_endpoint", "api_endpoint"), pressed.tree.families(), "ONE pipeline step first") },
            {
                assertEquals(
                    listOf(mapOf("pipeline" to listOf(1, 2)), mapOf("api_endpoint" to listOf(1)), mapOf("api_endpoint" to listOf(1))),
                    pressed.arms,
                    "as counted",
                )
            },
            { assertEquals("$root/new@1:$p", pinA, "A's staged version pins new at 1") },
            { assertEquals("$root/new@2:$p", pinB, "B's staged version pins new at 2") },
            { assertEquals("0", uatRouteCount(pathA, "GET"), "A staged, not in published_endpoints") },
            { assertEquals("0", uatRouteCount(pathB, "GET"), "B staged, not in published_endpoints") },
        )
    }

    @Test
    @Order(100)
    fun `a format one page peer refuses the signed sample and the sender stops before pushing it`() {
        val source = PagesPromotionProbe(requireNotNull(dev), WORKSPACE_ID, UUID.fromString(ADMIN_USER_ID))
        val page = source.releaseSample("OneOnly")
        // Forward the dependency. Capture the signed page before the receiver can give it a durable receipt.
        val captured =
            PromotionRecordingRelay(devTargetBaseUrl()).use { relay ->
                relay.refusePush(2)
                val run = withDevTargetAt(relay.url) { source.promote(page.name, WORKSPACE) }
                run.applied.map { it.step.family.wire } shouldBe listOf("shape")
                val request = relay.pushes().last()
                request.forwarded shouldBe false
                request.body
            }
        val peer = requireNotNull(uat).getBean("pagePromotableFamily", DesignPromotableFamily::class.java)
        val current = peer.descriptor
        current.supportedFormatVersions shouldBe setOf(1, 2)
        val envelope = mapper.readTree(captured)
        envelope.path("family").asText() shouldBe "page"
        envelope.path("format_version").asInt() shouldBe 2
        val before = receiverDesignSnapshot()
        // Narrow just the isolated target's wire declaration. Leave its real codec and repository in place.
        val legacy = current.copy(supportedFormatVersions = setOf(1))
        try {
            org.springframework.test.util.ReflectionTestUtils
                .setField(peer, "descriptor", legacy)
            PromotionRecordingRelay(devTargetBaseUrl()).use { relay ->
                val refused = withDevTargetAt(relay.url) { source.promote(page.name, WORKSPACE) }
                (requireNotNull(refused.stopped).outcome as PromotionStepOutcome.SourceFailed).code shouldBe "page.incompatible"
                relay.inventoryReads() shouldBe 1
                relay.pushes().size shouldBe 0
            }
            val response = pushTo(portUat, key = SERVER_KEY, body = captured)
            response.statusCode() shouldBe 409
            errorCodeOf(response) shouldBe "pipeline.promotion.steps_unsupported"
            val details = mapper.readTree(response.body()).path("error").path("details")
            details.path("family").asText() shouldBe "page"
            details.path("format_version").asInt() shouldBe 2
            // Re-sign an intact envelope around a page the codec cannot read. Decode-first would refuse the body.
            val undecodable = (mapper.readTree(captured) as ObjectNode).deepCopy()
            // A second plan under the shape receipt's operation would stop at receipt_conflict, before this check.
            undecodable.put("operation_id", UUID.randomUUID().toString())
            undecodable.put("step_id", 1)
            val entry = undecodable.path("entries").single() as ObjectNode
            entry.putObject("payload").put("fixture", true)
            val red = PromotionEnvelopeV1Helper.signStep(undecodable).toString()
            val earlier = pushTo(portUat, key = SERVER_KEY, body = red)
            earlier.statusCode() shouldBe 409
            errorCodeOf(earlier) shouldBe "pipeline.promotion.steps_unsupported"
            receiverDesignSnapshot() shouldBe before
        } finally {
            org.springframework.test.util.ReflectionTestUtils
                .setField(peer, "descriptor", current)
        }
        val accepted = pushTo(portUat, key = SERVER_KEY, body = captured)
        assertEquals(200, accepted.statusCode(), accepted.body().take(BODY_CLUE_CHARS))
        val after = receiverDesignSnapshot()
        (after.first() != before.first()) shouldBe true
        (after.last() != before.last()) shouldBe true
    }

    @Test
    @Order(99)
    fun `signed staged first writes serialize with workspace removal for pages and shapes`() {
        val sender = PagesPromotionProbe(checkNotNull(dev), WORKSPACE_ID, UUID.fromString(ADMIN_USER_ID))
        sender.seedPrior("RaceArticle")
        val sample = sender.releaseSample("Race")
        val admin =
            AuthenticatedPrincipal(
                UUID.fromString(ADMIN_USER_ID),
                "e2e-promotion@datapipelines.test",
                "Race",
                AuthMethod.OIDC,
                superAdmin = true,
            )
        for ((family, name) in listOf("page" to "RaceArticle", "shape" to sample.name)) {
            val raw =
                PromotionRecordingRelay(devTargetBaseUrl()).use { relay ->
                    relay.refusePush(1)
                    withDevTargetAt(relay.url) { sender.promote(name, WORKSPACE) }
                    mapper.readTree(relay.pushes().single().body) as ObjectNode
                }
            raw.path("family").asText() shouldBe family
            raw.path("stage_required").asBoolean() shouldBe false
            raw.put("stage_required", true)
            raw.put("step_id", 1)
            StagedArrival(raw, admin).deletionFirst()
            StagedArrival(raw, admin).arrivalFirst()
            StagedArrival(raw, admin).deactivationFirst()
            StagedArrival(raw, admin).busyThenRetry()
        }
    }

    private inner class StagedArrival(
        private val step: ObjectNode,
        private val principal: AuthenticatedPrincipal,
    ) {
        private val target = checkNotNull(uat)
        private val workspace = UUID.randomUUID()
        private val slug = "stage-$workspace"
        private val family = step.path("family").asText()
        private val service = target.getBean(WorkspaceService::class.java)
        private val operation = UUID.randomUUID().toString()
        private val sql = JdbcTemplate(target.getBean("dataSource", DataSource::class.java))
        private val request: String

        init {
            uatJdbc.execute("INSERT INTO workspaces (id,name,display_name) VALUES ('$workspace','$slug','Staging')")
            val facts =
                target
                    .getBean(PromotionInventoryService::class.java)
                    .inventoryOf(slug)
                    .families
                    .getValue("page")
                    .capabilities
            val stamp = (facts[RetainedExposure.CAPABILITY] as Map<*, *>)["stamp"] as String
            val push =
                step
                    .deepCopy()
                    .put("workspace", slug)
                    .put("operation_id", operation)
                    .put("exposure_stamp", stamp)
            request = PromotionEnvelopeV1Helper.signStep(push).toString()
        }

        private fun send() = pushTo(portUat, key = SERVER_KEY, body = request)

        private fun snapshot() =
            listOf(
                "workspaces",
                "pages",
                "shapes",
                "page_versions",
                "shape_versions",
                "promotion_staged_version",
                "promotion_receive",
                "promotion_receipt",
            ).map { table ->
                val column = if (table == "workspaces") "id" else "workspace_id"
                uatJdbc.scalar("SELECT coalesce(jsonb_agg(to_jsonb(t)),'[]')::text FROM $table t WHERE $column='$workspace'")
            }

        private fun absent(response: HttpResponse<String>) {
            assertEquals(404, response.statusCode(), response.body())
            errorCodeOf(response) shouldBe "workspace.not_found"
            snapshot().drop(1) shouldBe List(7) { "[]" }
        }

        private fun staged(response: HttpResponse<String>) {
            assertEquals(200, response.statusCode(), response.body())
            service.isActive(workspace) shouldBe true
            val rows = snapshot()
            rows.slice(1..4) shouldBe List(4) { "[]" }
            val stored = mapper.readTree(rows[5]).single()
            stored.path("source_operation_id").asText() shouldBe operation
            stored.path("family").asText() shouldBe family
            stored.path("version").asInt() shouldBe 1
            val entry = step.path("entries").single()
            stored.path("body_hash") shouldBe entry.path("body_hash")
            stored.path("logical_name") shouldBe entry.path("identity").single()
            mapper
                .readTree(rows.last())
                .single()
                .path("operation_id")
                .asText() shouldBe operation
        }

        private fun awaitBlocker(query: String): Int {
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(GUARD_PROBE_SECONDS)
            while (System.nanoTime() < end) {
                val pid = uatJdbc.scalar("SELECT coalesce(($query LIMIT 1),0)")
                if (pid != "0") return pid.toInt()
                Thread.sleep(GUARD_PROBE_INTERVAL_MS)
            }
            error("The staged $family receive never reached its commit barrier")
        }

        fun deletionFirst() {
            lateinit var reply: CompletableFuture<HttpResponse<String>>
            target.getBean(WorkspaceDeletionGuard::class.java).locked(workspace) {
                service.delete(principal, slug)
                val pid = checkNotNull(sql.queryForObject("SELECT pg_backend_pid()", Int::class.java))
                reply = CompletableFuture.supplyAsync { send() }
                awaitBlocker("SELECT pid FROM pg_stat_activity WHERE $pid = ANY(pg_blocking_pids(pid))")
                emptyList()
            }
            absent(reply.get(GUARD_WRITER_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            service.isActive(workspace) shouldBe false
        }

        fun arrivalFirst() {
            holder { db ->
                val pid =
                    db.createStatement().use { statement ->
                        statement.execute("LOCK TABLE promotion_receipt IN SHARE MODE")
                        statement.executeQuery("SELECT pg_backend_pid()").use {
                            check(it.next())
                            it.getInt(1)
                        }
                    }
                val pending = CompletableFuture.supplyAsync { send() }
                val writer = awaitBlocker("SELECT pid FROM pg_stat_activity WHERE $pid = ANY(pg_blocking_pids(pid))")
                val deletion =
                    CompletableFuture.supplyAsync {
                        shouldThrow<WorkspaceInUseException> { service.delete(principal, slug) }
                    }
                awaitBlocker("SELECT pid FROM pg_stat_activity WHERE $writer = ANY(pg_blocking_pids(pid))")
                db.commit()
                staged(pending.get(GUARD_WRITER_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                val refused = deletion.get(GUARD_WRITER_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                refused.status shouldBe 409
                refused.code shouldBe "workspace.in_use"
                refused.details["counts"] shouldBe mapOf("${family}s" to 1)
            }
        }

        fun deactivationFirst() {
            service.isActive(workspace) shouldBe true
            service.deactivate(principal, slug)
            val original = snapshot()
            absent(send())
            snapshot() shouldBe original
        }

        private fun holder(action: (java.sql.Connection) -> Unit) {
            DriverManager.getConnection(postgresUat.jdbcUrl, postgresUat.username, postgresUat.password).use { db ->
                db.autoCommit = false
                try {
                    action(db)
                } finally {
                    db.rollback()
                }
            }
        }

        fun busyThenRetry() {
            val before = snapshot()
            holder { db ->
                db.prepareStatement("SELECT id FROM workspaces WHERE id = ? FOR NO KEY UPDATE").use {
                    it.setObject(1, workspace)
                    it.executeQuery().use { row -> row.next() shouldBe true }
                }
                val refusal = send()
                assertEquals(409, refusal.statusCode(), refusal.body())
                val error = mapper.readTree(refusal.body()).path("error")
                error.path("code").asText() shouldBe "$family.release.busy"
                error.path("message").asText() shouldBe WriterBusy.MESSAGE
                error.path("details") shouldBe mapper.readTree("""{"lock_wait_seconds": 5}""")
                snapshot() shouldBe before
            }
            staged(send())
        }
    }

    @Test
    @Order(94)
    fun `signed design controls and closed field mutations exercise ordinary and staged peer ingress`() {
        val cases = DesignOffers()
        for (staging in listOf(false, true)) {
            for (kind in DesignKind.entries) {
                val workspace = UUID.randomUUID()
                val slug = "offer-$workspace"
                uatJdbc.execute("INSERT INTO workspaces (id,name,display_name) VALUES ('$workspace','$slug','Incoming')")
                val fixture = DirectOffer(workspace, slug, kind, staging)
                val valid = cases.control(kind)
                fixture.submit(valid, 1, null)
                fixture.verify(valid)
                for ((invalid, code) in cases.refusals(kind)) {
                    val before = fixture.snapshot()
                    fixture.submit(invalid, 2, code)
                    fixture.snapshot() shouldBe before
                }
            }
        }
        for (hint in listOf(false, true)) cases.selectorOffer(hint)
    }

    private data class OfferPin(
        val family: String,
        val name: String,
        val hash: String,
        val identity: String,
    )

    private inner class DirectOffer(
        private val workspace: UUID,
        private val slug: String,
        private val kind: DesignKind,
        private val staging: Boolean,
    ) {
        private val family = kind.name.lowercase()
        private val heads = "${family}s"
        private val versions = "${family}_versions"

        fun snapshot(): List<String> =
            listOf(heads, versions, "promotion_staged_version", "promotion_receive", "promotion_receipt").map { table ->
                val query =
                    "SELECT coalesce(jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t)::text),'[]')::text FROM $table t " +
                        "WHERE workspace_id='$workspace'"
                uatJdbc.scalar(query)
            }

        fun submit(
            definition: String,
            version: Int,
            code: String?,
            pins: List<OfferPin> = emptyList(),
        ) {
            val portable =
                pins.map { pin ->
                    mapper
                        .createObjectNode()
                        .put("family", pin.family)
                        .put("name", pin.name)
                        .put("version", 1)
                        .put("body_hash", pin.hash)
                }
            val requirements = pins.map { PromotionEnvelopeV1Helper.buildPin(it.family, listOf(it.identity), 1, it.hash) }
            val bytes = """{"definition":$definition,"version":$version,"pins":$portable}""".toByteArray()
            val offer = PortableDesign.decode(kind, bytes, 1, bytes.size, 64)
            val entry =
                PromotionEnvelopeV1Helper.buildEntry(
                    listOf(offer.name),
                    version,
                    offer.digest,
                    mapper.readTree(bytes) as ObjectNode,
                    requirements,
                )
            val step = PromotionEnvelopeV1Helper.buildStep(slug, family, listOf(entry), stageRequired = staging)
            val api = checkNotNull(uat).getBean(PromotionInventoryService::class.java)
            val facts =
                api
                    .inventoryOf(slug)
                    .families
                    .getValue("page")
                    .capabilities
            val stamp = (facts[RetainedExposure.CAPABILITY] as Map<*, *>)["stamp"] as String
            val signed = PromotionEnvelopeV1Helper.signStep(step.put("exposure_stamp", stamp))
            val response = pushTo(portUat, key = SERVER_KEY, body = signed.toString())
            val status = code?.let { ApiErrorCatalog.statusFor(it).value() } ?: 200
            assertEquals(status, response.statusCode(), response.body().take(BODY_CLUE_CHARS))
            if (code != null) errorCodeOf(response) shouldBe code
        }

        fun verify(body: String) {
            val rows = snapshot()
            val accepted =
                if (staging) {
                    rows.take(2) shouldBe listOf("[]", "[]")
                    val stage = mapper.readTree(rows[2]).single()
                    stage.path("family").asText() shouldBe family
                    val bytes =
                        stage
                            .path("portable_bytes")
                            .asText()
                            .removePrefix("\\x")
                            .chunked(2)
                            .map { it.toInt(16).toByte() }
                    mapper.readTree(bytes.toByteArray()).path("definition")
                } else {
                    rows[2] shouldBe "[]"
                    mapper
                        .readTree(rows[0])
                        .single()
                        .path("current_version")
                        .asInt() shouldBe 1
                    mapper.readTree(rows[1]).single().path("body_json")
                }
            accepted shouldBe mapper.readTree(body)
            mapper.readTree(rows.last()).size() shouldBe 1
        }
    }

    private inner class DesignOffers {
        fun control(kind: DesignKind): String = if (kind == DesignKind.SHAPE) staffShape.decodeToString() else content

        fun refusals(kind: DesignKind): List<Pair<String, String>> {
            if (kind == DesignKind.SHAPE) {
                val extra = staffShape.decodeToString().replace(""""label":"Name"""", """"label":"Name","extra":true""")
                return listOf(extra to PagesErrorCodes.SHAPE_INVALID_DESIGN)
            }
            // PagesValidationCasesTest: unknown property, active HTML, authored style and system selector.
            return listOf(
                content.replace(""""text":"Welcome"""", """"text":"Welcome","color":"red"""") to PagesErrorCodes.PAGE_INVALID_DESIGN,
                content.replace(html, "<p>Hi</p><script>alert(1)</script>") to PagesErrorCodes.PAGE_UNSAFE_HTML,
                content.replace(html, """<p style=\"color:red\">Hi</p>""") to PagesErrorCodes.PAGE_UNSAFE_HTML,
            )
        }

        fun selectorOffer(hint: Boolean) {
            val workspace = UUID.randomUUID()
            val slug = "selector-$workspace"
            uatJdbc.execute("INSERT INTO workspaces (id,name,display_name) VALUES ('$workspace','$slug','Diagnostic')")
            val service = checkNotNull(uat)
            val setup = PagesPromotionProbe(service, workspace, UUID.fromString(ADMIN_USER_ID))
            val shape = setup.seedShape(staffShape)
            val repository = service.getBean(PipelineRepository::class.java)
            val pipeline = seedPipeline(workspace, "people/staff-directory")
            val row = requireNotNull(repository.findVersionDetail(workspace, pipeline, 1))
            val refs =
                listOf(
                    OfferPin("shape", shape.name, shape.digest, shape.name),
                    OfferPin("pipeline", "people/staff-directory", row.bodyHash, pipeline.toString()),
                )
            // As in the command fixture, supply metadata only. The production compiler, canonical
            // codec, peer parser, authenticated receive, writer and both admission paths stay live.
            val compilation = service.getBean(DesignCompilation::class.java)
            val provider = DesignCompilation::class.java.getDeclaredField("reader").apply { isAccessible = true }
            val original = provider.get(compilation)
            try {
                provider.set(compilation, selectorMetadata())
                val ingress = DirectOffer(workspace, slug, DesignKind.PAGE, hint)
                ingress.submit(listing, 1, null, refs)
                ingress.verify(listing)
                val expected = ingress.snapshot()
                val reserved = listing.replace(""""inputs":{"job":""", """"inputs":{"workspace_id":""")
                ingress.submit(reserved, 2, PagesErrorCodes.PAGE_RESERVED_SELECTOR, refs)
                ingress.snapshot() shouldBe expected
            } finally {
                provider.set(compilation, original)
            }
        }

        private val actor = UUID.fromString(ADMIN_USER_ID)
        private val jdbc get() = JdbcTemplate(checkNotNull(uat).getBean("dataSource", DataSource::class.java))
        private val context get() = checkNotNull(uat)

        private fun seedPipeline(
            workspace: UUID,
            name: String,
            initial: CreateLifecycle = CreateLifecycle.RELEASED,
        ): UUID {
            val template = "$name.sql"
            val id = UUID.randomUUID()
            jdbc.update(
                """
                INSERT INTO templates (id, name, display_name, description, current_version, workspace_id, created_by)
                VALUES (?, ?, 'Restore', '', 1, ?, ?)
                """.trimIndent(),
                id,
                template,
                workspace,
                actor,
            ) shouldBe 1
            jdbc.update(
                """
                INSERT INTO template_versions (template_id, version, engine, dialect, is_library, imports_json,
                    body, body_hash, status, created_by, released_by, released_at)
                VALUES (?, 1, 'freemarker', 'POSTGRES', FALSE, '[]'::jsonb, 'SELECT 1', 'restore-hash', 'RELEASED', ?, ?, NOW())
                """.trimIndent(),
                id,
                actor,
                actor,
            ) shouldBe 1
            val pipeline = NewPipeline(UUID.randomUUID(), name, "Read", "", actor)
            val body =
                """
                {"schema_version":1,"name":"$name","display_name":"Read","description":"",
                 "nodes":[{"id":"n1","type":"DQL","source":"tempdb","template":{"id":"$template","version":1}}]}
                """.trimIndent()
            context
                .getBean(
                    PipelineRepository::class.java,
                ).create(workspace, pipeline, body, actor, initial, WriteSurface.SESSION)
            return pipeline.id
        }

        private fun selectorMetadata() =
            object : SourceReader by ClosedDesignReader() {
                override fun describe(request: DescribeRequest) =
                    DescribeOutcome.Described(
                        CallerKind.SQL,
                        listOf(PipelineParameter("job", PagesType.STRING, true)),
                        setOf("job"),
                        listOf(ColumnFact("display_name", PagesType.STRING, false), ColumnFact("job_title", PagesType.STRING, false)),
                    )
            }

        private val html = """<p>Read <a href=\"/faq\">the FAQ</a></p>"""
        private val content =
            """
            {"name":"About","site":"community","route":"/about","title":"About us",
             "metadata":{"description":"Who we are","index":true},"layout":"single-column@1",
             "theme":{"preset":"light"},"access_policy":"public-directory",
             "slots":{"main":[
               {"id":"intro","component":"heading@1","props":{"text":"Welcome"}},
               {"id":"body","component":"text@1","props":{"text":"Use {{ x }} and <b>literal</b>"}},
               {"id":"block","component":"passive-html@1","props":{"html":"$html"}},
               {"id":"nav","component":"navigation@1","props":{"links":[{"label":"Home","path":"/"}]}}]},
             "parameters":{},"bindings":{}}
            """.trimIndent()

        private val listing =
            """
            {"name":"Directory","site":"community","route":"/directory","title":"Directory",
             "metadata":{"description":"People","index":true},"layout":"single-column@1",
             "theme":{"preset":"light"},"access_policy":"public-directory",
             "slots":{"main":[{"id":"staff","component":"table@1","binding":"people",
               "props":{"caption":"Staff","columns":[{"field":"name","label":"Name"},{"field":"title","label":"Title"}]}}]},
             "parameters":{"title_filter":{"from":"query","type":"STRING","label":"Title","nullable":true}},
             "bindings":{"people":{"pipeline":"people/staff-directory@1","shape":"StaffSummary@1/public",
               "cardinality":"many","required":true,"inputs":{"job":{"parameter":"title_filter"}},
               "fields":{"name":"display_name","title":"job_title"}}}}
            """.trimIndent()

        private val staffShape =
            """
            {"name":"StaffSummary","fields":[
              {"id":"name","label":"Name","type":"STRING","nullable":false},
              {"id":"title","label":"Title","type":"STRING","nullable":false}],
             "projections":{"public":["name","title"],"editor":["name","title"]}}
            """.trimIndent().toByteArray()
    }

    private fun viewerSession(): String {
        val reader = UUID.randomUUID()
        val email = "$reader@private.test"
        uatJdbc.execute(
            SharedE2e.withHumanDirectory(
                "INSERT INTO users(id,email,display_name,provider,provider_subject,is_active) " +
                    "VALUES ('$reader','$email','Reader','test','$reader',true)",
            ),
        )
        uatJdbc.execute("INSERT INTO workspace_members(workspace_id,user_id,role) VALUES ('$WORKSPACE_ID','$reader','viewer')")
        E2eSession.seedAuthenticator(postgresUat.jdbcUrl, postgresUat.username, postgresUat.password, reader.toString())
        return E2eSession.jwt(SECRET, reader.toString(), email, WORKSPACE, seedAuthenticator = false)
    }

    private fun hiddenSample(
        release: PortableDesign,
        id: UUID,
    ) {
        val token = viewerSession()
        val base = "/pages-admin/$WORKSPACE_ID/pages"
        val selected = "$base/$id?version=${release.version}"

        fun read(path: String) =
            given()
                .port(portUat)
                .cookie(E2eSession.COOKIE, token)
                .redirects()
                .follow(false)
                .accept("text/html")
                .get(path)
        val tree = read(base)
        tree.statusCode() shouldBe 200
        tree.asString().contains(release.name) shouldBe false
        read(selected).statusCode() shouldBe 404
        read("$base/$id/sample?version=${release.version}&hash=${release.digest}").statusCode() shouldBe 404
    }

    private fun receiverDesignSnapshot(): List<String> =
        listOf("pages", "page_versions", "shapes", "shape_versions", "promotion_staged_version", "promotion_receive", "promotion_receipt")
            .map { table ->
                uatJdbc.scalar(
                    """
                    SELECT coalesce(jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t)::text), '[]')::text
                    FROM $table t WHERE workspace_id = '$WORKSPACE_ID'
                    """.trimIndent(),
                )
            }

    @Test
    @Order(96)
    fun `a stock receiver selects the first saved page and serves its exact sample across restart`() {
        val sample = PagesPromotionProbe(checkNotNull(dev), WORKSPACE_ID, UUID.fromString(ADMIN_USER_ID))
        val page = sample.releaseSample()
        val run = sample.promote(page.name, WORKSPACE)
        assertEquals(null, run.stopped, "each signed step committed")
        assertEquals(listOf("shape", "page"), run.applied.map { it.step.family.wire }, "the exact child travels first")
        val release =
            run.applied
                .last()
                .step.releases
                .single()
        assertEquals(page.digest, release.bodyHash, "the sender planned the stored sample digest")
        assertEquals(page.version, release.version, "the sender planned the exact release")
        val reader = UUID.randomUUID()
        val email = "$reader@saved.test"
        uatJdbc.execute(
            SharedE2e.withHumanDirectory(
                """
                INSERT INTO users (id, email, display_name, provider, provider_subject, is_active)
                VALUES ('$reader', '$email', 'Reader', 'test', '$reader', TRUE)
                """.trimIndent(),
            ),
        )
        uatJdbc.execute("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES ('$WORKSPACE_ID', '$reader', 'viewer')")
        E2eSession.seedAuthenticator(postgresUat.jdbcUrl, postgresUat.username, postgresUat.password, reader.toString())
        val token = E2eSession.jwt(SECRET, reader.toString(), email, WORKSPACE, seedAuthenticator = false)
        val stored = sample.verifyReceiver(checkNotNull(uat), page, token)
        restartDesignTarget()
        assertEquals(stored, sample.verifyReceiver(checkNotNull(uat), page, token), "the same local page survives restart")
    }

    private fun restartDesignTarget(retainedName: String? = null) {
        checkNotNull(uat).close()
        uat =
            boot(
                postgres = postgresUat,
                redis = redisUat,
                name = "uat",
                authoring = false,
                retainedName = retainedName,
                extra =
                    arrayOf(
                        "--datapipelines.deployment.promotion.server-key=$SERVER_KEY",
                        "--datapipelines.endpoints.mutations-enabled=true",
                    ),
            )
        portUat = portOf(uat)
        // A restarted embedded server binds a fresh port. The sender and its recording relay live across boots.
        org.springframework.test.util.ReflectionTestUtils
            .setField(devPromotionTarget(), "baseUrl", "http://localhost:$portUat")
    }

    @Test
    @Order(97)
    fun `a staged shape survives restart and forces its otherwise ordinary page into the same private overlay`() {
        val sample = PagesPromotionProbe(checkNotNull(dev), WORKSPACE_ID, UUID.fromString(ADMIN_USER_ID))
        val page = sample.releaseSample("Held")
        val captured =
            PromotionRecordingRelay(devTargetBaseUrl()).use { relay ->
                relay.refusePush(1)
                val run = withDevTargetAt(relay.url) { sample.promote(page.name, WORKSPACE) }
                assertEquals(true, run.stopped != null, "the first recorded step never reached the receiver")
                relay.pushes().single().forwarded shouldBe false
                run.plan.steps.map { it.family.wire } shouldBe listOf("shape", "page")
                relay.pushes().single().body
            }
        val child = mapper.readTree(captured) as ObjectNode
        child.path("family").asText() shouldBe "shape"
        child.path("stage_required").asBoolean() shouldBe false
        val stamp = child.path("exposure_stamp").asText()
        stamp.length shouldBe 64
        refuseUnsupportedShape(child)
        val stale = child.deepCopy().put("exposure_stamp", if (stamp.startsWith('0')) "1".repeat(64) else "0".repeat(64))
        val refused = pushTo(portUat, key = SERVER_KEY, body = PromotionEnvelopeV1Helper.signStep(stale).toString())
        refused.statusCode() shouldBe 409
        errorCodeOf(refused) shouldBe "pipeline.promotion.target_changed"
        reasonOf(refused) shouldBe "exposure_changed"
        assertHeldRows(0)
        child.put("stage_required", true)
        val request = PromotionEnvelopeV1Helper.signStep(child).toString()
        val accepted = pushTo(portUat, key = SERVER_KEY, body = request)
        assertEquals(200, accepted.statusCode(), accepted.body().take(BODY_CLUE_CHARS))
        assertHeldRows(1)
        restartDesignTarget()
        val replay = pushTo(portUat, key = SERVER_KEY, body = request)
        replay.statusCode() shouldBe 200
        mapper.readTree(replay.body()).path("data") shouldBe mapper.readTree(accepted.body()).path("data")
        assertHeldRows(1)
        // A fresh planner sees the staged child and correctly requests staging. Exercise
        // the independent receiver by signing the otherwise identical offer with the hint clear.
        val direct =
            PromotionRecordingRelay(devTargetBaseUrl()).use { relay ->
                relay.refusePush(1)
                val retry = withDevTargetAt(relay.url) { sample.promote(page.name, WORKSPACE) }
                (retry.stopped != null) shouldBe true
                val wire = mapper.readTree(relay.pushes().single().body) as ObjectNode
                wire.path("family").asText() shouldBe "page"
                wire.path("stage_required").booleanValue() shouldBe true
                PromotionEnvelopeV1Helper.signStep(wire.put("stage_required", false)).toString()
            }
        mapper.readTree(direct).path("stage_required").booleanValue() shouldBe false
        val landed = pushTo(portUat, key = SERVER_KEY, body = direct)
        assertEquals(200, landed.statusCode(), landed.body().take(BODY_CLUE_CHARS))
        assertHeldRows(2)
        restartDesignTarget()
        assertHeldRows(2)
        checkStagedSample(page)
    }

    private fun refuseUnsupportedShape(child: ObjectNode) {
        val unsupported = child.deepCopy().put("format_version", 2)
        val rejected = pushTo(portUat, key = SERVER_KEY, body = PromotionEnvelopeV1Helper.signStep(unsupported).toString())
        rejected.statusCode() shouldBe 409
        errorCodeOf(rejected) shouldBe "pipeline.promotion.steps_unsupported"
        mapper
            .readTree(rejected.body())
            .path("error")
            .path("details")
            .path("family")
            .asText() shouldBe "shape"
        assertHeldRows(0)
    }

    private fun checkStagedSample(page: PortableDesign) {
        val version = "SELECT body_hash FROM promotion_staged_version WHERE workspace_id='$WORKSPACE_ID' AND logical_name='FaqHeld'"
        uatJdbc.scalar(version) shouldBe page.digest
        val target = requireNotNull(uat)
        val staged = target.getBean(PromotionStagedVersionRepository::class.java)
        val entry = staged.listByWorkspace(WORKSPACE_ID).single { it.logicalName == page.name }
        val bytes = entry.portableBytes
        val offered = PortableDesign.decode(DesignKind.PAGE, bytes, entry.formatVersion, bytes.size, 64)
        offered.digest shouldBe page.digest
        offered.definition.contentEquals(page.definition) shouldBe true
        offered.pins shouldBe page.pins
        val installed = target.getBean("pagePromotableFamily", DesignPromotableFamily::class.java)
        val owner = OwnerScope.Workspace(WORKSPACE_ID)
        installed.storage.resolvePinTarget(owner, page.name) shouldBe null
        installed.storage.listReleasedVersions(owner, installed.identity(owner, page)) shouldBe emptyList()
        installed.storage.readReleased(owner, installed.identity(owner, page), 1) shouldBe null
        val privateId = UUID.nameUUIDFromBytes(page.name.toByteArray())
        hiddenSample(page, privateId)
    }

    private fun assertHeldRows(expected: Int) {
        val condition = "workspace_id='$WORKSPACE_ID' AND logical_name IN ('FaqHeld','FaqEntryHeld')"
        uatJdbc.scalar("SELECT count(*) FROM promotion_staged_version WHERE $condition") shouldBe expected.toString()
        for (family in listOf("pages", "shapes")) {
            val sql = "SELECT count(*) FROM $family WHERE workspace_id='$WORKSPACE_ID' AND name IN ('FaqHeld','FaqEntryHeld')"
            uatJdbc.scalar(sql) shouldBe "0"
        }
    }

    @Test
    @Order(98)
    fun `the real sender propagates retained staging through a shared record schema and resumes after the first receipt`() {
        transferPair("Ordinary", exposed = false)
        transferPair("Retained", exposed = true)
        transferPair("Interrupted", exposed = true, interrupt = true)
        transferPair("Dormant", exposed = true, resumable = true)
    }

    private fun transferPair(
        suffix: String,
        exposed: Boolean,
        interrupt: Boolean = false,
        resumable: Boolean = false,
    ) {
        val sender = PagesPromotionProbe(checkNotNull(dev), WORKSPACE_ID, UUID.fromString(ADMIN_USER_ID))
        val receiver = PagesPromotionProbe(checkNotNull(uat), WORKSPACE_ID, UUID.fromString(ADMIN_USER_ID))
        val names = listOf("Faq$suffix", "Peer$suffix")
        for (name in names) {
            sender.seedPrior(name)
            receiver.seedPrior(name)
        }
        val releases = sender.releasePair(suffix)
        releases.map { it.name } shouldBe names
        val pin = releases.first().pins.single()
        releases.last().pins.single() shouldBe pin
        val retained = names.first().takeIf { exposed }
        restartDesignTarget(retained)
        val siteSelections = retainedLookups.get()
        val prior = exposureFact()
        prior.path("available").asBoolean() shouldBe true
        checkPairRoots(releases, prior, retained, exposed)
        releaseCount(pin.name, "shape", 1, exposed) shouldBe 0
        if (resumable) retainedRootsState = "disabled-resumable"
        val bodies =
            PromotionRecordingRelay(devTargetBaseUrl()).use { relay ->
                if (interrupt) relay.refusePush(2)
                val run = withDevTargetAt(relay.url) { sender.promotePages(names, WORKSPACE) }
                (run.stopped != null) shouldBe interrupt
                val first = relay.pushes().filter { it.forwarded }.map { mapper.readTree(it.body) }
                if (interrupt) {
                    first.map { it.path("family").asText() } shouldBe listOf("shape")
                    restartDesignTarget(retained)
                    val row = receiverVisibility(pin.name, "shape", 1)
                    row shouldBe listOf("staged", pin.digest)
                    relay.upstream = devTargetBaseUrl()
                    val mark = relay.mark()
                    val retry = withDevTargetAt(relay.url) { sender.promotePages(names, WORKSPACE) }
                    retry.stopped shouldBe null
                    first + relay.pushes(mark).map { mapper.readTree(it.body) }
                } else {
                    first
                }
            }
        bodies.map { it.path("family").asText() } shouldBe listOf("shape", "page", "page")
        bodies.map { it.path("stage_required").asBoolean() } shouldBe List(3) { exposed }
        bodies.map { it.path("format_version").asInt() } shouldBe listOf(1, 2, 2)
        bodies.all { it.path("exposure_stamp").asText().matches(Regex("[0-9a-f]{64}")) } shouldBe true
        val expected = if (exposed) "staged" else "eligible"
        val childPointer = "SELECT count(*) FROM shapes WHERE workspace_id='$WORKSPACE_ID' AND name='${pin.name}' AND current_version=1"
        uatJdbc.scalar(childPointer) shouldBe if (exposed) "0" else "1"
        receiverVisibility(pin.name, "shape", 1) shouldBe listOf(expected, pin.digest)
        verifyReceiverHistory(releases, expected, exposed)
        releaseCount(pin.name, "shape", 1, exposed) shouldBe 1
        releaseCount(pin.name, "shape", 1, !exposed) shouldBe 0
        val final = exposureFact()
        final.path("members") shouldBe prior.path("members")
        retainedLookups.get() shouldBe siteSelections
        if (resumable) retainedRootsState = "active"
    }

    private fun checkPairRoots(
        releases: List<PortableDesign>,
        prior: com.fasterxml.jackson.databind.JsonNode,
        retained: String?,
        exposed: Boolean,
    ) {
        for (release in releases) {
            val root = prior.path("members").singleOrNull { it.path("identity").first().asText() == release.name }
            (root != null) shouldBe (release.name == retained)
            designPointer(release.name) shouldBe 1
            eligibleRelease(release.name, 1).isNotBlank() shouldBe true
            releaseCount(release.name, "page", 2, exposed) shouldBe 0
        }
    }

    private fun verifyReceiverHistory(
        releases: List<PortableDesign>,
        expected: String,
        exposed: Boolean,
    ) {
        for (release in releases) {
            receiverVisibility(release.name, "page", release.version) shouldBe listOf(expected, release.digest)
            val current = "SELECT current_version FROM pages WHERE workspace_id='$WORKSPACE_ID' AND name='${release.name}'"
            uatJdbc.scalar(current) shouldBe "1"
            releaseCount(release.name, "page", 2, exposed) shouldBe 1
            releaseCount(release.name, "page", 2, !exposed) shouldBe 0
            val web = checkNotNull(uat)
            val storage = web.getBean("pagePromotableFamily", DesignPromotableFamily::class.java).storage
            val scope = OwnerScope.Workspace(WORKSPACE_ID)
            val key = checkNotNull(storage.resolvePinTarget(scope, release.name))
            storage.readReleased(scope, key, 1)?.digest shouldBe eligibleRelease(release.name, 1)
            storage.readReleased(scope, key, 2)?.digest shouldBe if (exposed) null else release.digest
        }
    }

    private fun designPointer(name: String): Int =
        uatJdbc.scalar("SELECT current_version FROM pages WHERE workspace_id='$WORKSPACE_ID' AND name='$name'").toInt()

    private fun eligibleRelease(
        name: String,
        version: Int,
    ): String =
        uatJdbc.scalar(
            "SELECT v.body_hash FROM pages p JOIN page_versions v ON p.id=v.object_id AND p.workspace_id=v.workspace_id " +
                "WHERE p.workspace_id='$WORKSPACE_ID' AND p.name='$name' AND v.version=$version AND v.status='RELEASED'",
        )

    private fun releaseCount(
        name: String,
        family: String,
        version: Int,
        held: Boolean,
    ): Int {
        val query =
            if (held) {
                "SELECT count(*) FROM promotion_staged_version WHERE workspace_id='$WORKSPACE_ID' " +
                    "AND family='$family' AND logical_name='$name' AND version=$version"
            } else {
                "SELECT count(*) FROM ${family}s h JOIN ${family}_versions v ON h.workspace_id=v.workspace_id AND h.id=v.object_id " +
                    "WHERE h.workspace_id='$WORKSPACE_ID' AND h.name='$name' AND v.version=$version"
            }
        return uatJdbc.scalar(query).toInt()
    }

    private fun exposureFact() =
        uatInventoryData()
            .path("families")
            .path("page")
            .path("capabilities")
            .path(RetainedExposure.CAPABILITY)

    @Test
    @Order(101)
    fun `receiver compares private wording to admitted current and takes that pointer again under its guard`() {
        try {
            val session = viewerSession()
            for (scenario in listOf("Route", "Label", "Hint", "Incomplete", "Wait")) {
                comparePage(scenario, session)
            }
        } finally {
            retainedRootsState = "active"
            restartDesignTarget()
        }
    }

    private fun verifyIncompleteImpact(
        name: String,
        signed: String,
    ) {
        // The roots and member digest remain complete. Only the impact comparison
        // cannot load its admitted version, without spending the inventory deadline.
        val provider = checkNotNull(uat).getBean("pagePromotableFamily", DesignPromotableFamily::class.java)
        val active = provider.storage
        val lost = AtomicInteger()
        val uncertain =
            object : PromotableStoragePort<PortableDesign> by active {
                override fun readReleased(
                    scope: OwnerScope,
                    key: ScopedObjectKey,
                    version: Int,
                ): PortableDesign? {
                    if (version == 2 && key.key.components == listOf(name)) {
                        lost.incrementAndGet()
                        return null
                    }
                    return active.readReleased(scope, key, version)
                }
            }
        val field = DesignPromotableFamily::class.java.getDeclaredField("storage").apply { isAccessible = true }
        try {
            field.set(provider, uncertain)
            val push = pushTo(portUat, key = SERVER_KEY, body = signed)
            assertEquals(200, push.statusCode(), push.body().take(BODY_CLUE_CHARS))
            lost.get() shouldBe 1
        } finally {
            field.set(provider, active)
        }
    }

    private fun comparePage(
        scenario: String,
        session: String,
    ) {
        val name = "Compare$scenario"
        val sender = PagesPromotionProbe(checkNotNull(dev), WORKSPACE_ID, UUID.fromString(ADMIN_USER_ID))
        val receiver = PagesPromotionProbe(checkNotNull(uat), WORKSPACE_ID, UUID.fromString(ADMIN_USER_ID))
        val route = "/compare-${scenario.lowercase()}"
        sender.seedPrior(name)
        receiver.seedPrior(name)
        val prior = receiver.releaseNotice(name, 2, route, "before")
        sender.releaseNotice(name, 2, route, "before").digest shouldBe prior.digest
        val next = sender.releaseNotice(name, 3, if (scenario == "Route") "$route-next" else route, "after")
        val head = "SELECT id FROM pages WHERE workspace_id='$WORKSPACE_ID' AND name='$name'"
        val id = UUID.fromString(uatJdbc.scalar(head))
        uatJdbc.execute("UPDATE pages SET current_version=2 WHERE id='$id'")
        restartDesignTarget(name)
        val opening = exposureFact()
        currentOf(opening, name) shouldBe 2
        val origin =
            """{"definition":${next.definition.decodeToString()},"version":3,"pins":[]}"""
        val item = PromotionEnvelopeV1Helper.buildEntry(listOf(name), 3, next.digest, mapper.readTree(origin) as ObjectNode)
        val step = PromotionEnvelopeV1Helper.buildStep(WORKSPACE, "page", listOf(item), stageRequired = scenario == "Hint")
        step.put("exposure_stamp", opening.path("stamp").asText())
        // Deliberately omit the optional stamp only in the under-lock classification case.
        if (scenario == "Wait") step.remove("exposure_stamp")
        val signed = PromotionEnvelopeV1Helper.signStep(step).toString()
        when (scenario) {
            "Label" -> {
                ordinaryWording(sender, name)
            }

            "Wait" -> {
                afterPointerChange(id, signed)
            }

            "Incomplete" -> {
                verifyIncompleteImpact(name, signed)
            }

            else -> {
                val accepted = pushTo(portUat, key = SERVER_KEY, body = signed)
                assertEquals(200, accepted.statusCode(), accepted.body().take(BODY_CLUE_CHARS))
            }
        }
        val pointer = if (scenario == "Wait") 1 else 2
        val held = scenario != "Label"
        designPointer(name) shouldBe pointer
        currentOf(exposureFact(), name) shouldBe pointer
        releaseCount(name, "page", 3, held) shouldBe 1
        releaseCount(name, "page", 3, !held) shouldBe 0
        receiverVisibility(name, "page", 3).last() shouldBe next.digest
        val current = checkNotNull(uat).getBean(DesignCommands::class.java)
        current.portable(DesignAddress(WORKSPACE_ID, DesignKind.PAGE, id), pointer).digest shouldBe eligibleRelease(name, pointer)
        val old = current.portable(DesignAddress(WORKSPACE_ID, DesignKind.PAGE, id), 1)
        old.digest shouldBe eligibleRelease(name, 1)
        val response = compareSample(id, next.digest, session)
        response.statusCode() shouldBe if (held) 404 else 200
    }

    private fun compareSample(
        id: UUID,
        digest: String,
        session: String,
    ): io.restassured.response.Response {
        val uri = "/pages-admin/$WORKSPACE_ID/pages/$id/sample?version=3&hash=$digest"
        return given()
            .port(portUat)
            .cookie(E2eSession.COOKIE, session)
            .redirects()
            .follow(false)
            .accept("text/html")
            .get(uri)
    }

    private fun currentOf(
        fact: com.fasterxml.jackson.databind.JsonNode,
        name: String,
    ): Int =
        fact
            .path("members")
            .single { it.path("identity").single().asText() == name }
            .path("current")
            .path("version")
            .intValue()

    private fun ordinaryWording(
        sender: PagesPromotionProbe,
        name: String,
    ) {
        PromotionRecordingRelay(devTargetBaseUrl()).use { relay ->
            val run = withDevTargetAt(relay.url) { sender.promote(name, WORKSPACE) }
            run.stopped shouldBe null
            val request = mapper.readTree(relay.pushes().single().body)
            request.path("stage_required").booleanValue() shouldBe false
            request
                .path("entries")
                .single()
                .path("version")
                .asInt() shouldBe 3
        }
    }

    private fun lockReceiver(owner: java.sql.Connection): Int =
        owner.createStatement().use { query ->
            query.executeQuery("SELECT pg_backend_pid() FROM workspaces WHERE id='$WORKSPACE_ID' FOR NO KEY UPDATE").use {
                check(it.next())
                it.getInt(1)
            }
        }

    private fun awaitReceiverLock(
        pid: Int,
        waiting: CompletableFuture<*>,
    ) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(GUARD_PROBE_SECONDS)
        val test = "SELECT count(*) FROM pg_stat_activity WHERE $pid = ANY(pg_blocking_pids(pid))"
        while (uatJdbc.scalar(test) == "0") {
            check(!waiting.isDone && System.nanoTime() < end)
            Thread.sleep(GUARD_PROBE_INTERVAL_MS)
        }
    }

    private fun afterPointerChange(
        id: UUID,
        request: String,
    ) {
        DriverManager.getConnection(postgresUat.jdbcUrl, postgresUat.username, postgresUat.password).use { owner ->
            owner.autoCommit = false
            try {
                val pid = lockReceiver(owner)
                val waiting = CompletableFuture.supplyAsync { pushTo(portUat, key = SERVER_KEY, body = request) }
                awaitReceiverLock(pid, waiting)
                owner.createStatement().use {
                    it.executeUpdate("UPDATE pages SET current_version=1, revision=revision+1 WHERE id='$id'") shouldBe
                        1
                }
                owner.commit()
                val response = waiting.get(GUARD_WRITER_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                response.statusCode() shouldBe 200
            } finally {
                owner.rollback()
            }
        }
    }

    @Test
    @Order(103)
    fun `two scope inventories classify invalid incomplete and over-budget walks before any affected write`() {
        val sender = PagesPromotionProbe(checkNotNull(dev), WORKSPACE_ID, UUID.fromString(ADMIN_USER_ID))
        val receiver = PagesPromotionProbe(checkNotNull(uat), WORKSPACE_ID, UUID.fromString(ADMIN_USER_ID))
        val name = "AuditRoots"
        receiver.seedPrior(name)
        sender.seedPrior(name)
        receiver.releaseNotice(name, 2, "/root-read", "second")
        sender.releaseNotice(name, 2, "/root-read", "second")
        sender.releaseNotice(name, 3, "/root-read", "third")
        val isolated = "root/isolation"
        registerDatasourceOn(portDev)
        registerDatasourceOn(portUat)
        createTemplateOn(portDev, "root/isolation-query", "SELECT 41 AS n")
        createPipelineOn(portDev, isolated, dqlNode("read", DATASOURCE, "root/isolation-query"))
        restartDesignTarget(name)
        try {
            val pageOnly = { sender.promote(name, WORKSPACE) }
            val pipelinesOnly = { promote(isolated) }
            exposureFact().path("members").size() shouldBe 1
            refusedInventory("missing", pageOnly)
            refusedInventory("duplicate", pageOnly)
            refusedInventory("invalid", pageOnly)
            refusedInventory("oversize", pageOnly)
            checkScopeBoundary(name)
            retainedRootsState = "expired"
            exposureFact() shouldBe mapper.readTree("""{"available":false}""")
            refusedInventory("unavailable", pageOnly)
            refusedInventory("unavailable", pipelinesOnly)
            retainedRootsState = "active"
            exposureFact().path("available").asBoolean() shouldBe true
            testLostReceipt(sender, name)
            retainedRootsState = "active"
            checkRootBudget(name)
            PromotionRecordingRelay(devTargetBaseUrl()).use { bridge ->
                bridge.mapInventory = { bytes -> amendInventory(bytes, "legacy") }
                withDevTargetAt(bridge.url) { promote(isolated) }
                bridge.pushes().map { it.status } shouldBe listOf(200, 200)
                val steps = bridge.pushes().map { mapper.readTree(it.body) }
                steps.last().path("family").asText() shouldBe "pipeline"
                steps.none { it.has("exposure_stamp") } shouldBe true
            }
        } finally {
            retainedRootsState = "active"
            restartDesignTarget()
        }
    }

    private fun checkScopeBoundary(name: String) {
        val other = "scope-${UUID.randomUUID()}"
        val id = UUID.randomUUID()
        uatJdbc.execute("INSERT INTO workspaces(id,name,display_name) VALUES ('$id','$other','Other')")
        val root = "http://localhost:$portUat/api/v1/promotion/inventory"
        val session = viewerSession()
        val user = seedServerKeyOnUat("scope inventory", kind = "mcp")

        fun lookup(
            query: String,
            credentials: Map<String, String>,
        ) = sendAs(HttpRequest.newBuilder(URI.create("$root?workspace=$query")).GET(), credentials)
        val response = lookup(other, mapOf(PROMOTION_HEADER to SERVER_KEY))
        response.statusCode() shouldBe 200
        val fact =
            mapper
                .readTree(response.body())
                .path("data")
                .path("families")
                .path("page")
                .path("capabilities")
                .path(RetainedExposure.CAPABILITY)
        fact.path("available").asBoolean() shouldBe true
        fact.path("members").size() shouldBe 0
        (fact.path("stamp").asText() != exposureFact().path("stamp").asText()) shouldBe true
        exposureFact()
            .path("members")
            .single()
            .path("identity")
            .single()
            .asText() shouldBe name
        for (headers in listOf(mapOf("Cookie" to "${E2eSession.COOKIE}=$session"), mapOf(API_KEY_HEADER to user.plaintext))) {
            val blocked = lookup(WORKSPACE, headers)
            blocked.statusCode() shouldBe 401
            blocked.body().contains(RetainedExposure.CAPABILITY) shouldBe false
        }
    }

    private fun amendInventory(
        response: String,
        mutation: String,
    ): String {
        val answer = mapper.readTree(response) as ObjectNode
        val families = answer.path("data").path("families") as ObjectNode
        val enabled = families.path("page").path("capabilities") as ObjectNode
        val field = enabled.path(RetainedExposure.CAPABILITY) as ObjectNode
        when (mutation) {
            "missing" -> {
                enabled.remove(RetainedExposure.CAPABILITY)
            }

            "invalid" -> {
                field.put("stamp", "broken")
            }

            "duplicate" -> {
                val members = field.path("members") as com.fasterxml.jackson.databind.node.ArrayNode
                members.add(members.single().deepCopy<ObjectNode>())
            }

            "legacy" -> {
                families.remove(listOf("page", "shape"))
            }

            "oversize" -> {
                return answer.toString() + " ".repeat(16_777_217)
            }

            else -> {
                error(mutation)
            }
        }
        return answer.toString()
    }

    private fun refusedInventory(
        mode: String,
        plan: () -> Any?,
    ) {
        val before = receiverDesignSnapshot()
        PromotionRecordingRelay(devTargetBaseUrl()).use { relay ->
            if (mode != "unavailable") relay.mapInventory = { raw -> amendInventory(raw, mode) }
            val refusal = withDevTargetAt(relay.url) { shouldThrow<Throwable> { plan() } }
            val problem = generateSequence(refusal) { it.cause }.first { it.javaClass.simpleName == "ApiException" }
            val details = detailsOf(problem) as Map<*, *>
            val status = ApiErrorCatalog.statusFor(codeOf(problem)).value()
            when (mode) {
                "missing" -> {
                    codeOf(problem) shouldBe "pipeline.promotion.steps_unsupported"
                    status shouldBe 409
                    details["family"] shouldBe "page"
                }

                "unavailable" -> {
                    codeOf(problem) shouldBe "page.release.metadata_unavailable"
                    status shouldBe 503
                    details shouldBe emptyMap<String, Any>()
                }

                else -> {
                    codeOf(problem) shouldBe "pipeline.promotion.target_unreachable"
                    status shouldBe 502
                    details["target_status"] shouldBe 200
                    details["reason"] shouldBe if (mode == "oversize") "answer_too_large" else "malformed_response"
                    details["target"] shouldBe relay.url
                }
            }
            relay.inventoryReads() shouldBe 1
            relay.pushes().size shouldBe 0
        }
        receiverDesignSnapshot() shouldBe before
    }

    private fun checkRootBudget(name: String) {
        val reader = requireNotNull(uat).getBean(RetainedPageInventory::class.java)
        val setting = reader.javaClass.getDeclaredField("maxVersions").apply { isAccessible = true }
        val normal = setting.getInt(reader)
        try {
            setting.setInt(reader, 1)
            currentOf(exposureFact(), name) shouldBe 1
            retainedRootsState = "extra"
            exposureFact() shouldBe mapper.readTree("""{"available":false}""")
            checkSavedReceipt()
        } finally {
            setting.setInt(reader, normal)
            retainedRootsState = "active"
        }
    }

    private lateinit var savedStep: ObjectNode
    private lateinit var receipt: com.fasterxml.jackson.databind.JsonNode

    private fun checkSavedReceipt() {
        val base = "http://localhost:$portUat/api/v1/promotion/inventory?workspace=$WORKSPACE"
        val uri = "$base&operation_id=${savedStep.path("operation_id").asText()}&step_id=${savedStep.path("step_id").asInt()}"
        val response = sendAs(HttpRequest.newBuilder(URI.create(uri)).GET(), mapOf(PROMOTION_HEADER to SERVER_KEY))
        response.statusCode() shouldBe 200
        val model = mapper.readTree(response.body()).path("data")
        model.path("receipt") shouldBe receipt
        val fact =
            model
                .path("families")
                .path("page")
                .path("capabilities")
                .path(RetainedExposure.CAPABILITY)
        fact shouldBe mapper.readTree("""{"available":false}""")
    }

    private fun testLostReceipt(
        sender: PagesPromotionProbe,
        name: String,
    ) {
        PromotionRecordingRelay(devTargetBaseUrl()).use { relay ->
            relay.dropNextPushAnswer = true
            withDevTargetAt(relay.url) { sender.promote(name, WORKSPACE) }
            val sent = relay.pushes().single()
            sent.status shouldBe 200
            savedStep = mapper.readTree(sent.body) as ObjectNode
            receipt = mapper.readTree(checkNotNull(sent.answer)).path("data")
            retainedRootsState = "expired"
            checkSavedReceipt()
            retainedRootsState = "unbound"
            (exposureFact().path("stamp").asText() != savedStep.path("exposure_stamp").asText()) shouldBe true
            val before = receiverDesignSnapshot()
            val replay = pushTo(portUat, key = SERVER_KEY, body = sent.body)
            replay.statusCode() shouldBe 200
            mapper.readTree(replay.body()).path("data") shouldBe receipt
            receiverDesignSnapshot() shouldBe before
        }
    }

    @Test
    @Order(104)
    fun `exposure committed after planning rejects the first shape inside the real writer and the replan stages all arrivals`() {
        val sender = PagesPromotionProbe(checkNotNull(dev), WORKSPACE_ID, UUID.fromString(ADMIN_USER_ID))
        val target = PagesPromotionProbe(checkNotNull(uat), WORKSPACE_ID, UUID.fromString(ADMIN_USER_ID))
        val names = listOf("FaqLate", "PeerLate")
        names.forEach {
            sender.seedPrior(it)
            target.seedPrior(it)
        }
        val releases = sender.releasePair("Late")
        val before = receiverDesignSnapshot()
        restartDesignTarget(names.first())
        try {
            retainedRootsState = "unbound"
            val open = exposureFact()
            open.path("members").size() shouldBe 0
            PromotionRecordingRelay(devTargetBaseUrl()).use { relay ->
                relay.mapInventory = { body ->
                    retainedRootsState = "active"
                    body
                }
                val stopped = withDevTargetAt(relay.url) { sender.promotePages(names, WORKSPACE) }
                (stopped.stopped != null) shouldBe true
                val first = relay.pushes().single()
                first.status shouldBe 409
                val error = mapper.readTree(checkNotNull(first.answer)).path("error")
                error.path("code").asText() shouldBe "pipeline.promotion.target_changed"
                error.path("details") shouldBe mapper.readTree("""{"reason":"exposure_changed","family":"shape"}""")
                receiverDesignSnapshot() shouldBe before
                val mark = relay.mark()
                relay.mapInventory = null
                withDevTargetAt(relay.url) { sender.promotePages(names, WORKSPACE) }.stopped shouldBe null
                val pushes = relay.pushes(mark).map { mapper.readTree(it.body) }
                pushes.map { it.path("stage_required").booleanValue() } shouldBe listOf(true, true, true)
                val shape = releases.first().pins.single()
                releaseCount(shape.name, "shape", 1, true) shouldBe 1
                for (name in names) {
                    releaseCount(name, "page", 2, true) shouldBe 1
                    designPointer(name) shouldBe 1
                }
            }
        } finally {
            retainedRootsState = "active"
            restartDesignTarget()
        }
    }

    @Test
    @Order(110)
    fun `receiver only binding stages both new sources while an unrelated release remains eligible`() {
        val first = "late/first"
        val second = "late/second"
        val other = "late/unrelated"
        val chart = "late/chart"
        val dashboard = "bound/sales"
        val route = "/promo/v1/late"
        registerDatasourceOn(portDev)
        registerDatasourceOn(portUat)
        createTemplateOn(portDev, "late/query", "SELECT 1 AS n")
        press(templates = listOf("late/query"))
        for (name in listOf(first, second, other)) createPipelineOn(portDev, name, dqlNode("read", DATASOURCE, "late/query"))
        createReleasedVisualizationOn(portDev, chart)
        press(visualizations = listOf(chart))
        createReleasedDashboardOn(portDev, dashboard, List(2) { chart to chart }, listOf(first, second))
        publishOn(portDev, route, "GET", first, 1)
        val key = seedKindKeyOnUat("late consumer", "dashboard", "dashboard_viewer")
        uatJdbc.execute(
            "INSERT INTO dashboard_key_bindings(name_prefix,api_key_id,workspace_id,created_by) " +
                "VALUES ('bound','${key.id}','$WORKSPACE_ID','$ADMIN_USER_ID')",
        )
        PromotionRecordingRelay(devTargetBaseUrl()).use { relay ->
            withDevTargetAt(relay.url) {
                press(pipelines = listOf(other, first, second), dashboards = listOf(dashboard), endpoints = listOf(route))
            }
            val flags =
                relay.pushes().associate { record ->
                    val wire = mapper.readTree(record.body)
                    wire
                        .path("entries")
                        .single()
                        .path("identity")
                        .first()
                        .asText() to wire.path("stage_required").booleanValue()
                }

            fun key(
                table: String,
                name: String,
            ) = devJdbc.scalar("SELECT id::text FROM $table WHERE name='$name'")
            flags[key("pipelines", first)] shouldBe true
            flags[key("pipelines", second)] shouldBe true
            flags[key("dashboards", dashboard)] shouldBe true
            flags[route] shouldBe true
            flags[key("pipelines", other)] shouldBe false
        }
        for (name in listOf(first, second, dashboard, other)) {
            val count = uatJdbc.scalar("SELECT count(*) FROM promotion_staged_version WHERE logical_name='$name'")
            count shouldBe if (name == other) "0" else "1"
        }
        uatStagedApiVersions(route, "GET").size shouldBe 1
        uatPipelineVersion(other) shouldBe 1
    }

    private fun receiverVisibility(
        name: String,
        family: String,
        version: Int,
    ): List<String> {
        val row =
            uatInventoryData()
                .path("families")
                .path(family)
                .path("stored_releases")
                .single { it.path("name").asText() == name && it.path("version").asInt() == version }
        return listOf(row.path("visibility").asText(), row.path("body_hash").asText())
    }

    /** One press through a relay scoped to it: the run tree, and per recorded push the family and entry versions. */
    private class Relayed(
        val tree: Map<String, Any?>,
        val arms: List<Map<String, List<Int>>>,
        val pipelineIds: List<List<String>>,
    )

    private fun relayed(block: () -> Map<String, Any?>): Relayed {
        val relay = PromotionRecordingRelay(devTargetBaseUrl())
        try {
            val tree = withDevTargetAt(relay.url) { block() }
            val bodies = relay.pushes().map { mapper.readTree(it.body) }
            val arms =
                bodies.map { body ->
                    val fam = body.path("family").asText()
                    mapOf(fam to body.path("entries").map { it.path("version").asInt() })
                }
            val pipeIds =
                bodies.map { body ->
                    if (body.path("family").asText() == "pipeline") {
                        body.path("entries").map { it.path("identity")[0].asText() }
                    } else {
                        emptyList()
                    }
                }
            return Relayed(tree, arms, pipeIds)
        } finally {
            relay.close()
        }
    }

    private fun pressedPipelineIds(pressed: Relayed): List<String> = pressed.pipelineIds.flatten().distinct()

    private fun Map<String, Any?>.families(): List<String> = appliedSteps(this).map { it.first }

    /** uat's inventory `data`, read with the server key. */
    private fun uatInventoryData(): com.fasterxml.jackson.databind.JsonNode =
        mapper.readTree(inventoryOn(portUat, SERVER_KEY).body()).path("data")

    private fun storedPipeline(
        inventory: com.fasterxml.jackson.databind.JsonNode,
        name: String,
    ) = inventory
        .path("families")
        .path("pipeline")
        .path("stored_releases")
        .filter { it.path("name").asText() == name }
        .maxByOrNull { it.path("version").asInt() }

    private fun storedApi(
        inventory: com.fasterxml.jackson.databind.JsonNode,
        path: String,
    ) = inventory
        .path("families")
        .path("api_endpoint")
        .path("stored_releases")
        .filter { it.path("identity").size() >= 1 && it.path("identity")[0].asText() == path }
        .maxByOrNull { it.path("version").asInt() }

    private fun newestAndCurrent(
        inventory: com.fasterxml.jackson.databind.JsonNode,
        path: String,
    ): List<Int?> =
        storedApi(inventory, path).let {
            listOf(
                it?.path("version")?.asInt(),
                it?.path("current_version")?.takeUnless { n -> n.isNull || n.isMissingNode }?.asInt(),
            )
        }

    /** dev's listing of APIs, read fresh: each row's route key. */
    @Suppress("UNCHECKED_CAST")
    private fun listedApis(): List<String> {
        val plan = plan()
        val rows = plan.javaClass.getMethod("getPromotableEndpoints").invoke(plan) as List<Any>
        return rows.map { it.javaClass.getMethod("getName").invoke(it) as String }
    }

    /** The one offender's `target_version` of a refusal. */
    private fun targetVersionOf(refusal: RelayedRefusal): Any? {
        val offender = (refusal.details["offenders"] as List<*>).single() as Map<*, *>
        return offender["target_version"]
    }

    /** uat's pipeline row of [id] as `name@pointer`. */
    private fun uatNameAndPointer(id: String): String =
        uatJdbc.scalar("SELECT coalesce((SELECT name || '@' || coalesce(current_version::text, '') FROM pipelines WHERE id = '$id'), '')")

    /** uat's pipeline and version rows of [id], as text. */
    private fun uatPipelineRows(id: String): String =
        uatJdbc.scalar(
            "SELECT coalesce((SELECT p::text FROM pipelines p WHERE p.id = '$id'), '') || '/' ||" +
                " coalesce((SELECT string_agg(v::text, '|' ORDER BY v.version) FROM pipeline_versions v WHERE v.pipeline_id = '$id'), '')",
        )

    /**
     * A26's value template, made once: releases 1, 2 and 3 answer `SELECT k AS n` for k = 1, 2, 3, and travel to uat by
     * their own press — so a pipeline step of a case below carries no template step, and each pipeline release that
     * reads release k of the template answers the constant k.
     */
    private fun ensureValueTemplate() {
        if (valueTemplateReady) return
        createTemplateOn(portDev, VALUE_TEMPLATE, "SELECT 1 AS n")
        nextTemplateOn(portDev, VALUE_TEMPLATE, "SELECT 2 AS n")
        nextTemplateOn(portDev, VALUE_TEMPLATE, "SELECT 3 AS n")
        explained("the value template's press") { press(templates = listOf(VALUE_TEMPLATE)) }
        valueTemplateReady = true
    }

    /** The node of a pipeline release that answers the constant [value]: release [value] of [VALUE_TEMPLATE]. */
    private fun valueNode(value: Int): Map<String, Any?> =
        dqlNode("read", DATASOURCE, VALUE_TEMPLATE) + ("template" to mapOf("id" to VALUE_TEMPLATE, "version" to value))

    /** A pipeline [name] released at 1 answering [value]; its id. */
    private fun releasedValuePipeline(
        name: String,
        value: Int,
    ): String {
        createPipelineOn(portDev, name, valueNode(value))
        return devJdbc.scalar("SELECT id::text FROM pipelines WHERE name = '$name'")
    }

    /**
     * The next release of the pipeline [id] on dev under the name [asName], answering [value]; a draft only unless
     * [release]. The draft's content goes through the route under the pipeline's stored name; when [asName] is another
     * name — the rename at release a history made before #1158 — the draft's name is rewritten and released as a
     * REPOSITORY FIXTURE through dev's own repository ([PipelineRenameSeed]), since no route renames a pipeline any more.
     */
    private fun releaseValueAs(
        id: String,
        asName: String,
        value: Int,
        release: Boolean = true,
    ) {
        val pipelineId = UUID.fromString(id)
        val stored = PipelineRenameSeed.registryName(checkNotNull(dev), UUID.fromString(WORKSPACE_ID_TEXT), pipelineId)
        val hash =
            given()
                .port(portDev)
                .asSession(adminSession())
                .get("/api/v1/pipelines/$id")
                .jsonPath()
                .getString("data.body_hash")
        val body =
            mapper.writeValueAsString(
                mapOf(
                    "schema_version" to 1,
                    "name" to stored,
                    "display_name" to asName,
                    "description" to "Promotion E2E, A26, ${UUID.randomUUID()}",
                    "nodes" to listOf(valueNode(value)),
                ),
            )
        given()
            .port(portDev)
            .contentType(ContentType.JSON)
            .asSession(adminSession())
            .header("If-Match", hash)
            .body(body)
            .put("/api/v1/pipelines/$id")
            .then()
            .statusCode(200)
        val actor = UUID.fromString(ADMIN_USER_ID)
        if (asName != stored && !release) {
            PipelineRenameSeed.renameDraft(checkNotNull(dev), UUID.fromString(WORKSPACE_ID_TEXT), pipelineId, asName, actor)
            return
        }
        if (asName != stored) {
            PipelineRenameSeed.renameAndRelease(checkNotNull(dev), UUID.fromString(WORKSPACE_ID_TEXT), pipelineId, asName, actor)
            return
        }
        if (!release) return
        val draftHash =
            given()
                .port(portDev)
                .asSession(adminSession())
                .get("/api/v1/pipelines/$id")
                .jsonPath()
                .getString("data.body_hash")
        releasePipelineOn(portDev, asName, id, draftHash)
    }

    /** The next release of the template [id] on [port]: a draft of [body] through the route, released. */
    private fun nextTemplateOn(
        port: Int,
        id: String,
        body: String,
    ) {
        val hash =
            given()
                .port(port)
                .asSession(adminSession())
                .get("/api/v1/templates?name=$id")
                .jsonPath()
                .getString("data.body_hash")
        val document =
            mapOf(
                "id" to id,
                "dialect" to "H2",
                "display_name" to "Promotion E2E $id",
                "description" to "Promotion E2E template",
                "is_library" to false,
                "imports" to emptyList<Any>(),
                "body" to body,
            )
        val draft =
            given()
                .port(port)
                .contentType(ContentType.JSON)
                .asSession(adminSession())
                .header("If-Match", hash)
                .body(mapper.writeValueAsString(document))
                .put("/api/v1/templates")
                .then()
                .statusCode(200)
                .extract()
                .jsonPath()
                .getString("data.body_hash")
        releaseTemplateOn(port, id, draft)
    }

    /** Discards the API [entityId]'s version [version] on [port]. */
    private fun discardApiVersionOn(
        port: Int,
        entityId: String,
        version: Int,
    ) {
        given()
            .port(port)
            .asSession(adminSession())
            .post("/api/v1/endpoints/$entityId/versions/$version/discard")
            .then()
            .statusCode(200)
    }

    /**
     * #1153's hand-made endpoints-only body at level 2 (#879), sent TWICE: as it is (no `run_id`) →
     * `409 pipeline.promotion.sender_outdated`; with a canonical `run_id` added → `400 pipeline.promotion.step_malformed`
     * with the §A row its first missing member names ([malformed]: the reason and `details.path`). Both times the routes
     * [routes] are not created, uat's endpoint and binding tables are byte-equal and no accepted audit row is added.
     */
    private fun assertLegacyEndpointsRefused(
        routes: List<Pair<String, String>>,
        vararg entries: String,
    ) {
        val accepted = uatAcceptedCount()
        val before = uatEndpointTables()
        val outdated = handPush(*entries)
        val afterOutdated = uatEndpointTables()
        val withRunId = handPush(*entries, runId = UUID.randomUUID().toString())
        val afterRunId = uatEndpointTables()
        assertAll(
            { assertEquals(409, outdated.statusCode(), "as it is: ${outdated.body().take(BODY_CLUE_CHARS)}") },
            { assertEquals("pipeline.promotion.sender_outdated", errorCodeOf(outdated), "as it is: the code") },
            { assertEquals(409, withRunId.statusCode(), "with run_id (no envelope_version): ${withRunId.body().take(BODY_CLUE_CHARS)}") },
            { assertEquals("pipeline.promotion.sender_outdated", errorCodeOf(withRunId), "with run_id: sender_outdated") },
            { assertEquals(before, afterOutdated, "as it is: uat's endpoint and binding tables as they were") },
            { assertEquals(before, afterRunId, "with run_id: uat's endpoint and binding tables as they were") },
            {
                assertEquals(
                    listOf("0"),
                    routes.map { (method, path) -> uatRouteCount(path, method) }.distinct(),
                    "no route created: $routes",
                )
            },
            { assertEquals(accepted, uatAcceptedCount(), "no accepted audit row") },
        )
    }

    private fun reasonOf(response: HttpResponse<String>): String =
        mapper
            .readTree(response.body())
            .path("error")
            .path("details")
            .path("reason")
            .asText()

    private fun validApiStepEntry(
        path: String,
        method: String,
        mutatePayload: (com.fasterxml.jackson.databind.node.ObjectNode) -> Unit = {},
    ): com.fasterxml.jackson.databind.node.ObjectNode {
        val row =
            devJdbc.row(
                "SELECT v.version::text AS version, v.body_hash, v.pipeline_name, v.pipeline_version::text AS pipeline_version, " +
                    "v.timeout_seconds::text AS timeout_seconds, v.description FROM published_endpoint_versions v " +
                    "JOIN published_endpoints e ON e.id = v.endpoint_id " +
                    "WHERE e.path_pattern = '$path' AND e.method = '$method' AND v.version = 1",
            )
        val pipeline = row.getValue("pipeline_name")
        val pin =
            devJdbc.row(
                "SELECT p.id::text AS id, v.body_hash FROM pipeline_versions v JOIN pipelines p ON p.id = v.pipeline_id " +
                    "WHERE p.name = '$pipeline' AND v.version = ${row.getValue("pipeline_version")}",
            )
        val payload =
            mapper.createObjectNode().apply {
                put("path", path)
                put("method", method)
                put("version", row.getValue("version").toInt())
                put("body_hash", row.getValue("body_hash"))
                put("pipeline", pipeline)
                put("pipeline_version", row.getValue("pipeline_version").toInt())
                put("timeout_seconds", row.getValue("timeout_seconds").toInt())
                put("description", row.getValue("description"))
                mutatePayload(this)
            }
        val wirePin =
            PromotionEnvelopeV1Helper.buildPin(
                "pipeline",
                listOf(pin.getValue("id")),
                row.getValue("pipeline_version").toInt(),
                pin.getValue("body_hash"),
            )
        return PromotionEnvelopeV1Helper.buildEntry(
            identity = listOf(path, method),
            version = row.getValue("version").toInt(),
            bodyHash = row.getValue("body_hash"),
            payload = payload,
            pins = listOf(wirePin),
        )
    }

    private fun validEnvelopeApiStep(
        path: String,
        method: String,
        mutatePayload: (com.fasterxml.jackson.databind.node.ObjectNode) -> Unit = {},
    ): com.fasterxml.jackson.databind.node.ObjectNode =
        PromotionEnvelopeV1Helper.buildStep(
            workspace = WORKSPACE,
            family = "api_endpoint",
            entries = listOf(validApiStepEntry(path, method, mutatePayload)),
            stageRequired = true,
        )

    private fun stagedOutcomesOf(row: Map<*, *>): List<List<Any?>> =
        (row["outcomes"] as List<*>).map { it as Map<*, *> }.map { listOf(it["version"], it["result"], it["visibility"]) }

    private fun stagedCreated(
        tree: Map<String, Any?>,
        path: String,
        method: String,
    ): () -> Unit {
        val read =
            runCatching {
                Triple(appliedSteps(tree), apiObject(tree), devVersionRows(path, method) to uatStagedApiVersions(path, method))
            }
        return {
            val (steps, row, hashes) = read.getOrThrow()
            assertAll(
                { assertEquals(listOf("api_endpoint"), steps.map { it.first }, "ONE step, the API's: $steps") },
                { assertEquals(true, row["object_created"], "the staged API is created: $row") },
                { assertTrue("callable_keys" !in row && "bound_nodes" !in row, "$method $path: no key counts: $row") },
                {
                    assertTrue(
                        (row["outcomes"] as List<*>).all { (it as Map<*, *>)["visibility"] == "staged" },
                        "$method $path: every outcome staged: $row",
                    )
                },
                { assertEquals(hashes.first, hashes.second, "uat stages dev's RELEASED numbers and hashes") },
            )
        }
    }

    private fun uatStagedApiVersions(
        path: String,
        method: String,
    ): List<String> {
        val idKey = "${path.length}:$path${method.length}:$method"
        return uatJdbc
            .scalar(
                "SELECT coalesce(string_agg(version || ':' || body_hash, ',' ORDER BY version), '') " +
                    "FROM promotion_staged_version WHERE family = 'api_endpoint' AND canonical_identity = '$idKey'",
            ).split(',')
            .filter { it.isNotEmpty() }
    }

    private fun stagedApiPin(
        path: String,
        version: Int,
        method: String = "GET",
    ): String {
        val idKey = "${path.length}:$path${method.length}:$method"
        val json =
            mapper.readTree(
                uatJdbc.scalar(
                    "SELECT convert_from(portable_bytes, 'UTF8') FROM promotion_staged_version " +
                        "WHERE family = 'api_endpoint' AND canonical_identity = '$idKey' AND version = $version",
                ),
            )
        val pipeName = json.path("pipeline").asText()
        val pipeVer = json.path("pipeline_version").asInt()
        val pipeId =
            uatJdbc.scalar(
                "SELECT COALESCE(" +
                    "(SELECT id::text FROM pipelines WHERE name = '$pipeName' AND workspace_id = '$WORKSPACE_ID_TEXT'), " +
                    "(SELECT substring(canonical_identity FROM '^[0-9]+:(.*)$') FROM promotion_staged_version " +
                    "WHERE family = 'pipeline' AND logical_name = '$pipeName' AND workspace_id = '$WORKSPACE_ID_TEXT' " +
                    "ORDER BY version DESC LIMIT 1))",
            )
        return "$pipeName@$pipeVer:$pipeId"
    }

    private fun activateLocallyOnUat(
        path: String,
        method: String,
        pipelineName: String,
        pipelineVersion: Int,
    ) {
        val pipeId =
            uatJdbc.scalar("SELECT id::text FROM pipelines WHERE name = '$pipelineName' AND workspace_id = '$WORKSPACE_ID_TEXT'")
        val devRow =
            devJdbc.row(
                "SELECT v.body_hash, v.description, v.timeout_seconds::text AS timeout_seconds FROM published_endpoint_versions v " +
                    "JOIN published_endpoints e ON e.id = v.endpoint_id " +
                    "WHERE e.path_pattern = '$path' AND e.method = '$method' AND v.version = 1",
            )
        val rowId = UUID.randomUUID().toString()
        val timeout = devRow["timeout_seconds"]
        val desc = devRow["description"]
        val hash = devRow["body_hash"]
        uatJdbc.execute(
            "INSERT INTO published_endpoints " +
                "(id, workspace_id, path_pattern, method, pipeline_id, timeout_seconds, current_version, created_by)" +
                " VALUES ('$rowId', '$WORKSPACE_ID_TEXT', '$path', '$method', '$pipeId', $timeout, NULL, '$ADMIN_USER_ID')",
        )
        uatJdbc.execute(
            "INSERT INTO published_endpoint_versions " +
                "(endpoint_id, version, pipeline_name, pipeline_version, timeout_seconds, description, " +
                "body_hash, status, created_by, released_by, released_at)" +
                " VALUES ('$rowId', 1, '$pipelineName', $pipelineVersion, $timeout, '$desc', " +
                "'$hash', 'RELEASED', '$ADMIN_USER_ID', '$ADMIN_USER_ID', NOW())",
        )
        uatJdbc.execute("UPDATE published_endpoints SET current_version = 1 WHERE id = '$rowId'")
        val reg = checkNotNull(uat).getBean(Class.forName("co.datapipelines.application.endpoints.EndpointRegistry"))
        reg.javaClass.getMethod("invalidate").invoke(reg)
    }

    // ------------------------------------------------------------------ the API press and what uat stores (#879)

    /** Presses the API [routeKey] alone from dev (a GET's key is its path; a mutation's is `METHOD path`); the run tree. */
    private fun pressApi(routeKey: String): Map<String, Any?> =
        explained("API promotion of $routeKey") { press(endpoints = listOf(routeKey)) }

    /** The ONE object row of the run's ONE `api_endpoint` step. */
    private fun apiObject(tree: Map<String, Any?>): Map<*, *> {
        val steps = (tree["applied"] as List<*>).map { it as Map<*, *> }.filter { it["family"] == "api_endpoint" }
        return (steps.single()["objects"] as List<*>).single() as Map<*, *>
    }

    /**
     * A created route: ONE step, of family `api_endpoint`; its object `object_created`, its two numbers [callable] and
     * [bound]; uat stores dev's RELEASED numbers and hashes and serves the highest. Both servers are read NOW — called
     * right after the press, before the Order moves anything — and the returned assertion runs where the Order asserts.
     */
    private fun created(
        tree: Map<String, Any?>,
        path: String,
        method: String,
        callable: Int,
        bound: Int,
    ): () -> Unit {
        val read =
            runCatching {
                CreatedRead(
                    steps = appliedSteps(tree),
                    row = apiObject(tree),
                    devRows = devVersionRows(path, method),
                    uatRows = uatVersionRows(path, method),
                    uatPointer = uatPointer(path, method),
                )
            }
        return {
            val now = read.getOrThrow()
            assertAll(
                { assertEquals(listOf("api_endpoint"), now.steps.map { it.first }, "ONE step, the API's: ${now.steps}") },
                { assertEquals(true, now.row["object_created"], "the route is created: ${now.row}") },
                { assertEquals(callable, now.row["callable_keys"], "$method $path: callable_keys") },
                { assertEquals(bound, now.row["bound_nodes"], "$method $path: bound_nodes") },
                { assertEquals(now.devRows, now.uatRows, "uat stores dev's RELEASED numbers and hashes") },
                { assertEquals(now.devRows.last().substringBefore(':'), now.uatPointer, "uat serves the highest") },
            )
        }
    }

    /** What [created] read right after a press. */
    private class CreatedRead(
        val steps: List<Pair<String, List<String>>>,
        val row: Map<*, *>,
        val devRows: List<String>,
        val uatRows: List<String>,
        val uatPointer: String,
    )

    /** A route's RELEASED version rows on [jdbc] as `version:hash`, by version. */
    private fun versionRows(
        jdbc: Jdbc,
        path: String,
        method: String,
    ): List<String> =
        jdbc
            .scalar(
                "SELECT coalesce(string_agg(v.version || ':' || v.body_hash, ',' ORDER BY v.version), '') " +
                    "FROM published_endpoint_versions v JOIN published_endpoints e ON e.id = v.endpoint_id " +
                    "WHERE e.path_pattern = '$path' AND e.method = '$method' AND v.status = 'RELEASED'",
            ).split(',')
            .filter { it.isNotEmpty() }

    private fun devVersionRows(
        path: String,
        method: String,
    ): List<String> = versionRows(devJdbc, path, method)

    private fun uatVersionRows(
        path: String,
        method: String,
    ): List<String> = versionRows(uatJdbc, path, method)

    /** uat's serving pointer of the route, as text (empty when none). */
    private fun uatPointer(
        path: String,
        method: String,
    ): String =
        uatJdbc.scalar(
            "SELECT coalesce(current_version::text, '') FROM published_endpoints WHERE path_pattern = '$path' AND method = '$method'",
        )

    /** The pin of the version uat serves for the route, as `pipeline@version`. */
    private fun uatServedPin(
        path: String,
        method: String,
    ): String =
        uatJdbc.scalar(
            "SELECT v.pipeline_name || '@' || v.pipeline_version FROM published_endpoint_versions v " +
                "JOIN published_endpoints e ON e.id = v.endpoint_id AND v.version = e.current_version " +
                "WHERE e.path_pattern = '$path' AND e.method = '$method'",
        )

    /** uat's route row and every version row of the route, as text in byte order. */
    private fun uatRouteState(
        path: String,
        method: String,
    ): String =
        uatJdbc.scalar(
            "SELECT (SELECT e::text FROM published_endpoints e WHERE e.path_pattern = '$path' AND e.method = '$method') || '|' || " +
                "coalesce((SELECT string_agg(v::text, '|' ORDER BY v.version) FROM published_endpoint_versions v " +
                "JOIN published_endpoints e ON e.id = v.endpoint_id WHERE e.path_pattern = '$path' AND e.method = '$method'), '')",
        )

    /** uat's GET binding rows of the workspace, `key@prefix:mark`, in byte order. */
    private fun uatBindingRows(): String =
        uatJdbc.scalar(
            "SELECT coalesce(string_agg(api_key_id || '@' || path_prefix || ':' || method || ':' || allow_namespace_writes::text, " +
                "',' ORDER BY api_key_id || '@' || path_prefix || ':' || method COLLATE \"C\"), '') FROM endpoint_key_bindings " +
                "WHERE workspace_id = '$WORKSPACE_ID_TEXT'",
        )

    /** uat's mutation grants (the rows that are not GET), in byte order. */
    private fun uatGrantRows(): String =
        uatJdbc.scalar(
            "SELECT coalesce(string_agg(api_key_id || '@' || path_prefix || ':' || method, ',' ORDER BY api_key_id || path_prefix " +
                "COLLATE \"C\"), '') FROM endpoint_key_bindings WHERE method <> 'GET'",
        )

    /** An old sender's pipeline entry: dev's stored body with its number and hash, no `id` and no `pins`. */
    private fun oldStylePipelineEntry(name: String): String {
        val node = mapper.readTree(devPipelinePayload(name)) as com.fasterxml.jackson.databind.node.ObjectNode
        node.remove(listOf("id", "pins"))
        return mapper.writeValueAsString(node)
    }

    /**
     * §H's OMISSION over one press of [root], a pipeline that serves an API on dev: the pipeline's step is applied; the
     * answer tree has no step of family `api_endpoint`; every accepted audit row of the press (by its `run_id`) shows
     * `endpoints` 0; uat's endpoint, endpoint-version and binding tables are byte-equal around the press; and each of
     * [routes] does not answer on uat (the opaque unknown-path 404, to a key of uat's own).
     */
    private fun pressOmittingApi(
        root: String,
        routes: List<Pair<String, String>>,
    ): Map<String, Any?> {
        val before = uatEndpointTables()
        val tree = promoteOrExplain(root)
        val after = uatEndpointTables()
        val steps = appliedSteps(tree)
        val counts = uatAcceptedEndpointCounts(tree["run_id"] as String)
        val answers =
            routes.map { (method, path) ->
                call(
                    probeKey(),
                    method,
                    path,
                    if (method ==
                        "GET"
                    ) {
                        null
                    } else {
                        "omit-${UUID.randomUUID()}"
                    },
                )
            }
        assertAll(
            {
                assertTrue(
                    steps.any { (family, names) ->
                        family == "pipeline" && root in names
                    },
                    "the pipeline's step is applied: $steps",
                )
            },
            { assertTrue(steps.none { it.first == "api_endpoint" }, "no api_endpoint step: $steps") },
            { assertTrue(counts.isNotEmpty() && counts.all { it == "0" }, "every accepted row of the press shows endpoints 0: $counts") },
            { assertEquals(before, after, "uat's endpoint, endpoint-version and binding tables are byte-equal around the press") },
            {
                assertEquals(
                    routes.map { 404 },
                    answers.map { it.statusCode() },
                    "the routes do not answer on uat: ${answers.map { it.asString() }}",
                )
            },
        )
        return tree
    }

    /**
     * uat's `published_endpoints`, `published_endpoint_versions` and `endpoint_key_bindings`, every row as text in byte
     * order, one line per table: compared before and after a press whose API does not travel (O10).
     */
    private fun uatEndpointTables(): String =
        listOf("published_endpoints", "published_endpoint_versions", "endpoint_key_bindings").joinToString("\n") { table ->
            "$table: " + uatJdbc.scalar("SELECT coalesce(string_agg(t::text, '|' ORDER BY t::text COLLATE \"C\"), '') FROM $table t")
        }

    /** The `endpoints` count of every accepted audit row uat wrote for the press [runId], in time order. */
    private fun uatAcceptedEndpointCounts(runId: String): List<String> =
        uatJdbc
            .scalar(
                "SELECT coalesce(string_agg(" +
                    "CASE WHEN details_json->>'family' = 'api_endpoint' " +
                    "THEN coalesce(details_json->'counts'->>'objects', '0') ELSE '0' END, " +
                    "',' ORDER BY timestamp), '') " +
                    "FROM audit_log WHERE event = 'auth.promotion.accepted' AND details_json->>'operation_id' = '$runId'",
            ).split(',')
            .filter { it.isNotEmpty() }

    /** The number of accepted audit rows on uat. */
    private fun uatAcceptedCount(): String = uatJdbc.scalar("SELECT count(*)::text FROM audit_log WHERE event = 'auth.promotion.accepted'")

    /** An endpoint key of uat's own, minted once, bound nowhere: the caller that proves a path does not answer. */
    private fun probeKey(): String = probe ?: mintKeyOn(portUat, PROBE_KEY_NAME).second.also { probe = it }

    /** dev's configured promotion target URL. */
    private fun devTargetBaseUrl(): String =
        org.springframework.test.util.ReflectionTestUtils
            .getField(devPromotionTarget(), "baseUrl") as String

    /**
     * Runs [block] with dev's promotion target pointed at [url], the way Order 72 always did: `baseUrl` read, set inside
     * a `try`, put back in the `finally`, so a refusal skips neither the restore nor the counts after it.
     */
    private fun <T> withDevTargetAt(
        url: String,
        block: () -> T,
    ): T {
        val target = devPromotionTarget()
        val original =
            org.springframework.test.util.ReflectionTestUtils
                .getField(target, "baseUrl")
        try {
            org.springframework.test.util.ReflectionTestUtils
                .setField(target, "baseUrl", url)
            return block()
        } finally {
            org.springframework.test.util.ReflectionTestUtils
                .setField(target, "baseUrl", original)
        }
    }

    /** uat's rows of the key [keyId], as `METHOD@path`, comma-separated in byte order. */
    private fun uatRowsOf(keyId: String): String =
        uatJdbc.scalar(
            "SELECT coalesce(string_agg(method || '@' || path_prefix, ',' ORDER BY method || '@' || path_prefix COLLATE \"C\"), '') " +
                "FROM endpoint_key_bindings WHERE api_key_id = '$keyId'",
        )

    /** The number of uat's binding rows at the node [path], any key. */
    private fun uatRowsAt(path: String): String =
        uatJdbc.scalar("SELECT count(*)::text FROM endpoint_key_bindings WHERE path_prefix = '$path'")

    private fun uatRouteCount(
        path: String,
        method: String,
    ): String = uatJdbc.scalar("SELECT count(*)::text FROM published_endpoints WHERE path_pattern = '$path' AND method = '$method'")

    /** The administrator's ordinary bind on [port]: no `allow`, no `method` (a GET node binding), `201`. */
    private fun bindOn(
        port: Int,
        keyId: String,
        path: String,
    ) {
        given()
            .port(port)
            .contentType(ContentType.JSON)
            .asSession(adminSession())
            .body("""{"api_key_id": "$keyId", "path_prefix": "$path"}""")
            .`when`()
            .post("/api/v1/endpoints/bindings")
            .then()
            .statusCode(201)
    }

    /** A call to uat's published API at [path] with [key] in `DP-API-Key`. */
    private fun call(
        key: String,
        method: String,
        path: String,
        idempotency: String? = null,
    ): Response {
        val request = given().port(portUat).header(API_KEY_HEADER, key)
        idempotency?.let { request.header("Idempotency-Key", it) }
        return request.`when`().request(method, "/api$path").thenReturn()
    }

    /** An endpoints-only body to uat's receive route with uat's server key (§H rows 81 to 86); [runId] added when given. */
    private fun handPush(
        vararg entries: String,
        runId: String? = null,
    ): HttpResponse<String> =
        pushTo(
            portUat,
            key = SERVER_KEY,
            body =
                """{"source_env":"dev","key_fingerprint":"none","workspace":"$WORKSPACE",""" +
                    (runId?.let { """"run_id":"$it",""" } ?: "") +
                    """"templates":[],"pipelines":[],"endpoints":[${entries.joinToString(",")}]}""",
        )

    /** A complete exact POST entry over `kwrite` version 1 at [path], with [extra] members appended when given. */
    private fun exactPostEntry(
        path: String,
        extra: String?,
    ): String =
        """{"path":"$path","method":"POST","pipeline":"$KWRITE","pipeline_version":1,""" +
            """"pipeline_body_hash":"${devPipelineHash(KWRITE)}","request_body":"none"""" +
            (extra?.let { ",$it" } ?: "") + "}"

    /** What one promotion through the stand-in did: its refusal (if any) and the push bodies it saw, in order. */
    private class StandInRun(
        val error: Throwable?,
        val bodies: List<String>,
    )

    /**
     * Presses the APIs [endpoints] from dev to a stand-in target (built like Order 72's) whose inventory is uat's own
     * level-2 inventory, unchanged; the push context records each body and answers the one reply the sender's answer rule
     * accepts for that step (every object `added` and created; a created API with 0 and 0). dev's target is restored in a
     * `finally`.
     */
    private fun promoteThroughStandIn(endpoints: List<String>): StandInRun {
        val inventoryBytes = inventoryOn(portUat, SERVER_KEY).body().toByteArray()
        val bodies =
            java.util.concurrent
                .CopyOnWriteArrayList<String>()
        val stub =
            com.sun.net.httpserver.HttpServer
                .create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        stub.createContext("/api/v1/promotion/inventory") { exchange ->
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, inventoryBytes.size.toLong())
            exchange.responseBody.use { it.write(inventoryBytes) }
        }
        stub.createContext("/api/v1/promotion/push") { exchange ->
            val body = exchange.requestBody.use { String(it.readAllBytes(), Charsets.UTF_8) }
            bodies.add(body)
            val reply = standInReply(mapper.readTree(body)).toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, reply.size.toLong())
            exchange.responseBody.use { it.write(reply) }
        }
        stub.start()
        try {
            val error =
                withDevTargetAt("http://127.0.0.1:${stub.address.port}") { runCatching { press(endpoints = endpoints) }.exceptionOrNull() }
            return StandInRun(error, bodies.toList())
        } finally {
            stub.stop(0)
        }
    }

    /** Envelope v1 stand-in receipt matching [sent]. */
    private fun standInReply(sent: com.fasterxml.jackson.databind.JsonNode): String {
        val data = mapper.createObjectNode()
        data.put("envelope_version", 1)
        data.put("operation_id", sent.path("operation_id").asText())
        data.put("step_id", sent.path("step_id").asInt())
        data.put("plan_sha256", sent.path("plan_sha256").asText())
        data.put("payload_sha256", sent.path("payload_sha256").asText())
        data.put("workspace", sent.path("workspace").asText())
        data.put("family", sent.path("family").asText())
        data.put("format_version", sent.path("format_version").asInt(1))
        val stageRequired = sent.path("stage_required").asBoolean(false)
        val vis = if (stageRequired) "staged" else "eligible"
        val objects = data.putArray("objects")
        var added = 0
        var staged = 0
        sent.path("entries").groupBy { it.path("identity").map { c -> c.asText() } }.forEach { (idComps, entries) ->
            val row = objects.addObject()
            val idArr = row.putArray("identity")
            idComps.forEach { idArr.add(it) }
            row.put("object_created", true)
            val outcomes = row.putArray("outcomes")
            entries.forEach { entry ->
                added++
                if (stageRequired) staged++
                outcomes
                    .addObject()
                    .put("version", entry.path("version").asInt())
                    .put("body_hash", entry.path("body_hash").asText())
                    .put("result", "added")
                    .put("visibility", vis)
            }
            row.putObject("metadata")
        }
        data
            .putObject("counts")
            .put("objects", objects.size())
            .put("added", added)
            .put("unchanged", 0)
            .put("staged", staged)
        data
            .putObject("lake_warnings")
            .put("compared", false)
            .put("total", 0)
            .putArray("rows")
        return """{"schema_version":1,"correlation_id":"stand-in","data":${mapper.writeValueAsString(data)}}"""
    }

    /** dev's configured promotion target (the shared properties' nested Target) — swapped only through [withDevTargetAt]. */
    private fun devPromotionTarget(): Any {
        val properties = checkNotNull(dev).getBean(Class.forName("co.datapipelines.auth.PromotionProperties"))
        return checkNotNull(
            org.springframework.test.util.ReflectionTestUtils
                .getField(properties, "target"),
        )
    }

    /** Publishes [path]/[method] on [port] pinning [pipeline]@[version] and releases it; the entity id. */
    private fun publishOn(
        port: Int,
        path: String,
        method: String,
        pipeline: String,
        version: Int,
        description: String? = null,
    ): String {
        val described = description?.let { """, "description": "$it"""" }.orEmpty()
        val id =
            given()
                .port(port)
                .contentType(ContentType.JSON)
                .asSession(adminSession())
                .body("""{"path": "$path", "method": "$method", "pipeline": "$pipeline", "pipeline_version": $version$described}""")
                .`when`()
                .post("/api/v1/endpoints")
                .then()
                .statusCode(201)
                .extract()
                .jsonPath()
                .getString("data.id")
        val hash =
            given()
                .port(
                    port,
                ).asSession(adminSession())
                .get("/api/v1/endpoints/$id/versions/1")
                .jsonPath()
                .getString("data.body_hash")
        given()
            .port(port)
            .asSession(adminSession())
            .header("If-Match", hash)
            .post("/api/v1/endpoints/$id/release")
            .then()
            .statusCode(200)
        return id
    }

    /** Saves a draft on [entityId] pinning [pipeline]@[version] (and [description], when given) and releases it (it becomes current). */
    private fun movePinOn(
        port: Int,
        entityId: String,
        pipeline: String,
        version: Int,
        description: String? = null,
    ) {
        val described = description?.let { """, "description": "$it"""" }.orEmpty()
        val current =
            given()
                .port(port)
                .asSession(adminSession())
                .get("/api/v1/endpoints/$entityId/versions")
                .jsonPath()
                .getString("data.find { it.is_current }.body_hash")
        val saved =
            given()
                .port(port)
                .contentType(ContentType.JSON)
                .asSession(adminSession())
                .header("If-Match", current)
                .body("""{"pipeline": "$pipeline", "pipeline_version": $version$described}""")
                .put("/api/v1/endpoints/$entityId/draft")
                .then()
                .statusCode(200)
                .extract()
                .jsonPath()
                .getString("data.body_hash")
        given()
            .port(
                port,
            ).asSession(adminSession())
            .header("If-Match", saved)
            .post("/api/v1/endpoints/$entityId/release")
            .then()
            .statusCode(200)
    }

    /** Mints an `endpoint` key named [name] with no GET node binding on [port]; its id. */
    private fun mintOn(
        port: Int,
        name: String,
    ): String = mintKeyOn(port, name).first

    /** Mints an endpoint key named [name] on [port]; its id and its plaintext (shown once, at issuance). */
    private fun mintKeyOn(
        port: Int,
        name: String,
    ): Pair<String, String> =
        given()
            .port(port)
            .contentType(ContentType.JSON)
            .asSession(adminSession())
            .body("""{"name": "$name", "kind": "endpoint", "bindings": []}""")
            .`when`()
            .post("/api/v1/auth/api-keys")
            .then()
            .statusCode(201)
            .extract()
            .jsonPath()
            .let { it.getString("data.id") to it.getString("data.key") }

    private fun grantOn(
        port: Int,
        keyId: String,
        path: String,
        method: String,
    ) {
        given()
            .port(port)
            .contentType(ContentType.JSON)
            .asSession(adminSession())
            .body("""{"api_key_id": "$keyId", "path_prefix": "$path", "method": "$method"}""")
            .`when`()
            .post("/api/v1/endpoints/bindings")
            .then()
            .statusCode(201)
    }

    // ------------------------------------------------------------------ content on dev

    /** A parent that runs a child through a PIPELINE node and pins a template that imports a library. */
    private fun seedContent() {
        registerDatasourceOn(portDev)
        registerDatasourceOn(portUat)
        createTemplateOn(portDev, LIB_TEMPLATE, "<#macro one>1</#macro>", isLibrary = true)
        // templates.md §6.3: the engine SYNTHESIZES `<#import ... as lib>` from the array — a
        // literal `<#import>` in a body is a forbidden construct, so the body only uses the alias.
        createTemplateOn(portDev, LEAF_TEMPLATE, "SELECT <@lib.one/> AS n", imports = listOf(LIB_TEMPLATE))
        createPipelineOn(portDev, CHILD, dqlNode("read", DATASOURCE, LEAF_TEMPLATE))
        createPipelineOn(portDev, PARENT, pipelineNode("run_child", CHILD))
    }

    private fun dqlNode(
        id: String,
        datasource: String,
        template: String,
    ): Map<String, Any?> =
        mapOf(
            "id" to id,
            "description" to "promotion e2e read",
            "type" to "DQL",
            "source" to datasource,
            "template" to mapOf("id" to template, "version" to 1),
            "output" to mapOf("target" to "caller"),
            "depends_on" to emptyList<String>(),
        )

    private fun pipelineNode(
        id: String,
        child: String,
    ): Map<String, Any?> =
        mapOf(
            "id" to id,
            "description" to "promotion e2e child run",
            "type" to "PIPELINE",
            "pipeline" to mapOf("name" to child, "version" to 1),
            "output" to mapOf("target" to "caller"),
            "depends_on" to emptyList<String>(),
        )

    // ------------------------------------------------------------------ driving promotion

    /** `PromotionService.plan(workspaceId, workspaceName)` — see the class KDoc on reflection. */
    private fun plan(): Any {
        val service = devPromotionService()
        val method = service.javaClass.getMethod("plan", UUID::class.java, String::class.java)
        return method.invoke(service, WORKSPACE_ID, WORKSPACE)
    }

    @Suppress("UNCHECKED_CAST")
    private fun promotableNames(plan: Any): List<String> {
        val candidates = plan.javaClass.getMethod("getPromotable").invoke(plan) as List<Any>
        return candidates.map { it.javaClass.getMethod("getName").invoke(it) as String }
    }

    /**
     * `PromotionService.promote` (#523 §C): the ONE mutation entry, by reflection, with JDK types only — the seeded admin as
     * the actor, not lensed — unwrapping the reflective invocation exception. The run's `asTree()` is returned with the
     * old helpers' count members derived from it: per family, the number of RELEASES its applied steps carried (what
     * the batch's counts were), so an Order that read a count reads the same fact.
     */
    @Suppress("LongParameterList")
    private fun press(
        templates: List<String> = emptyList(),
        parameterSets: List<String> = emptyList(),
        pipelines: List<String> = emptyList(),
        visualizations: List<String> = emptyList(),
        dashboards: List<String> = emptyList(),
        endpoints: List<String> = emptyList(),
    ): Map<String, Any?> {
        val service = devPromotionService()
        val method =
            service.javaClass.getMethod(
                "promote",
                UUID::class.java,
                String::class.java,
                UUID::class.java,
                java.lang.Boolean.TYPE,
                List::class.java,
                List::class.java,
                List::class.java,
                List::class.java,
                List::class.java,
                List::class.java,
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
                    parameterSets,
                    pipelines,
                    visualizations,
                    dashboards,
                    endpoints,
                )
            } catch (e: java.lang.reflect.InvocationTargetException) {
                throw e.targetException
            }

        @Suppress("UNCHECKED_CAST")
        val tree = run.javaClass.getMethod("asTree").invoke(run) as Map<String, Any?>
        return tree + FAMILY_WORDS.associate { (key, wire) -> key to releasesOf(tree, wire) }
    }

    /** The releases the run's applied steps of [family] carried, summed over their objects. */
    private fun releasesOf(
        tree: Map<String, Any?>,
        family: String,
    ): Int =
        (tree["applied"] as List<*>)
            .map { it as Map<*, *> }
            .filter { it["family"] == family }
            .sumOf { step -> (step["objects"] as List<*>).sumOf { ((it as Map<*, *>)["versions"] as List<*>).size } }

    /** The applied steps as (family, the object names), in the order they were sent (R3). */
    private fun appliedSteps(tree: Map<String, Any?>): List<Pair<String, List<String>>> =
        (tree["applied"] as List<*>).map { step ->
            val map = step as Map<*, *>
            map["family"] as String to (map["objects"] as List<*>).map { (it as Map<*, *>)["name"] as String }
        }

    private fun promote(vararg names: String): Map<String, Any?> = press(pipelines = names.toList())

    /**
     * `promote`, but a refusal fails the test with the CODE and the DETAILS rather than with a
     * message like "has unmet dependencies", which names nothing; a run that did not complete fails with its tree.
     */
    private fun promoteOrExplain(vararg names: String): Map<String, Any?> = explained("promotion") { promote(*names) }

    /** `promote` with set roots (#194 lane D's slot) — now the same one entry. */
    private fun promoteSets(vararg setNames: String): Map<String, Any?> = press(parameterSets = setNames.toList())

    /** `promote` with the two transfer families' roots (#10 L1c) — now the same one entry. */
    private fun promoteTransfer(
        visualizations: List<String>,
        dashboards: List<String>,
        pipelines: List<String> = emptyList(),
    ): Map<String, Any?> = press(pipelines = pipelines, visualizations = visualizations, dashboards = dashboards)

    private fun promoteTransferOrExplain(
        visualizations: List<String>,
        dashboards: List<String>,
        pipelines: List<String> = emptyList(),
    ): Map<String, Any?> = explained("transfer promotion") { promoteTransfer(visualizations, dashboards, pipelines) }

    private fun promoteSetsOrExplain(vararg setNames: String): Map<String, Any?> = explained("set promotion") { promoteSets(*setNames) }

    private fun explained(
        what: String,
        block: () -> Map<String, Any?>,
    ): Map<String, Any?> {
        val tree =
            try {
                block()
            } catch (e: Throwable) {
                throw AssertionError("$what refused: code=${codeOf(e)} details=${detailsOf(e)} message=${e.message}", e)
            }
        if (tree["state"] != "completed") throw AssertionError("$what did not complete: $tree")
        return tree
    }

    /**
     * A released visualization (#10 L1c): created as a DRAFT over REST, then stamped RELEASED by SQL — the
     * evidence gate refuses every REST release until L4, and these rows are exactly the rows a real release
     * writes (V42's columns, the CHECKs included). The L2 fixtures' precedent.
     */
    private fun createReleasedVisualizationOn(
        port: Int,
        name: String,
    ) {
        val body =
            """
            {"name": "$name", "display_name": "Promotion viz", "description": "promotion round trip",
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
        val created =
            given()
                .port(port)
                .contentType(ContentType.JSON)
                .asSession(adminSession())
                .body(body)
                .`when`()
                .post("/api/v1/visualizations")
                .then()
                .extract()
        require(created.statusCode() == 201) { "visualization '$name' create failed ${created.statusCode()}: ${created.body().asString()}" }
        stampReleased("visualizations", "visualization_versions", "visualization_id", created.jsonPath().getString("data.id"))
    }

    /**
     * A released dashboard pinning the given visualization pair (no set pin — the set facts are optional)
     * and one ALREADY-PROMOTED pipeline as its source, so the receiver's validation sees the pin RELEASED.
     */
    private fun createReleasedDashboardOn(
        port: Int,
        name: String,
        pins: List<Pair<String, String>>,
        pipelines: List<String> = listOf(CHILD),
    ) {
        val sources =
            pipelines.mapIndexed { index, pipeline ->
                val version = artifactVersion(devJdbc, "pipelines", pipeline)
                """{"name": "src$index", "pipeline": {"name": "$pipeline", "version": $version}, "parameters": {}}"""
            }
        val names = pins.flatMapIndexed { index, _ -> listOf("chart_${index}a", "chart_${index}b") }
        val gridRows = names + "refresh_button"
        val occurrences =
            pins.flatMapIndexed { index, (first, second) ->
                listOf(
                    """{"name": "chart_${index}a", "type": "visualization",
                       "visualization": {"name": "$first", "version": 1},
                       "inputs": {"revenue": {"source": "src$index"}}, "timeout_seconds": 120}""",
                    """{"name": "chart_${index}b", "type": "visualization",
                       "visualization": {"name": "$second", "version": 1},
                       "inputs": {"revenue": {"source": "src$index"}}, "timeout_seconds": 120}""",
                )
            }
        val gridItems =
            (names + "refresh_button").joinToString(",") { occurrenceName ->
                """{"name": "$occurrenceName", "x": 0, "y": ${gridRows.indexOf(occurrenceName)}, "w": 6, "h": 4}"""
            }
        // The generated occurrence names are chart_<index>a/chart_<index>b — the action must target
        // one of THOSE (the first draft targeted the literal `chart_a0`, which names nothing), and the
        // grid places each name exactly once (refresh_button is already in gridRows).
        val body =
            """
            {"name": "$name", "display_name": "Promotion dash", "description": "promotion round trip",
             "sources": [${sources.joinToString(",")}],
             "visualizations": [${occurrences.joinToString(",")}],
             "actions": [{"name": "refresh_overview", "type": "refresh", "scope": "targets",
                          "targets": ["${names.first()}"], "initial": true}],
             "action_controls": [{"name": "refresh_button", "type": "action_control",
                                  "action": "refresh_overview", "label": "Apply"}],
             "layout": {"grid": [$gridItems], "columns": 12},
             "timeouts": {"refresh_seconds": 300}}
            """.trimIndent()
        val created =
            given()
                .port(port)
                .contentType(ContentType.JSON)
                .asSession(adminSession())
                .body(body)
                .`when`()
                .post("/api/v1/dashboards")
                .then()
                .extract()
        require(created.statusCode() == 201) { "dashboard '$name' create failed ${created.statusCode()}: ${created.body().asString()}" }
        stampReleased("dashboards", "dashboard_versions", "dashboard_id", created.jsonPath().getString("data.id"))
    }

    /** The rows a real release writes (V42), stamped by SQL — the L2 fixtures' precedent. */
    private fun stampReleased(
        table: String,
        versionsTable: String,
        fkColumn: String,
        id: String,
    ) {
        // The fixtures run on dev only; released_by is the SEEDED admin's row (the transfer E2E's
        // releaseBySql shape). The first (never-run) draft read the id off /api/v1/auth/me — whose
        // envelope answers `user_id`, so the stamp wrote the literal "null" and Postgres refused it.
        devJdbc.execute(
            "UPDATE $versionsTable SET status = 'RELEASED', released_at = NOW(), released_by = '$ADMIN_USER_ID'" +
                " WHERE $fkColumn = '$id' AND version = 1",
        )
        devJdbc.execute("UPDATE $table SET current_version = 1 WHERE id = '$id'")
    }

    private fun artifactVersion(
        jdbc: Jdbc,
        table: String,
        name: String,
    ): Int = jdbc.scalar("SELECT current_version FROM $table WHERE name = '$name'").toInt()

    private fun artifactHash(
        jdbc: Jdbc,
        table: String,
        versionsTable: String,
        fkColumn: String,
        name: String,
    ): String =
        jdbc.scalar(
            "SELECT v.body_hash FROM $versionsTable v JOIN $table s ON s.id = v.$fkColumn " +
                "WHERE s.name = '$name' AND v.version = s.current_version",
        )

    /** A released constants-only parameter set (no template pin, no datasource) — the smallest promotable set. */
    private fun createReleasedSetOn(
        port: Int,
        name: String,
    ) {
        val created =
            given()
                .port(port)
                .contentType(ContentType.JSON)
                .asSession(adminSession())
                .body(
                    """
                    {"name": "$name", "display_name": "Promotion E2E filters", "description": "the sender's set slot (#300)",
                     "parameters": [
                       {"name": "region", "label": "Region", "type": "STRING", "kind": "SELECT",
                        "cardinality": "SINGLE", "required": true,
                        "source": {"constants": [{"value": "EMEA", "display_value": "EMEA", "is_default": true}]}}
                     ]}
                    """.trimIndent(),
                ).`when`()
                .post("/api/v1/parameter-sets")
                .then()
                .extract()
        require(created.statusCode() == 201) { "set '$name' create failed ${created.statusCode()}: ${created.body().asString()}" }
        val id = created.jsonPath().getString("data.id")
        val hash = created.jsonPath().getString("data.body_hash")
        given()
            .port(port)
            .contentType(ContentType.JSON)
            .asSession(adminSession())
            .header("If-Match", hash)
            .`when`()
            .post("/api/v1/parameter-sets/$id/release")
            .then()
            .extract()
            .let { require(it.statusCode() == 200) { "set '$name' release failed ${it.statusCode()}: ${it.body().asString()}" } }
    }

    private fun devParameterSetVersion(name: String): Int = parameterSetVersion(devJdbc, name)

    private fun uatParameterSetVersion(name: String): Int = parameterSetVersion(uatJdbc, name)

    private fun devParameterSetHash(name: String): String = parameterSetHash(devJdbc, name)

    private fun uatParameterSetHash(name: String): String = parameterSetHash(uatJdbc, name)

    private fun parameterSetVersion(
        jdbc: Jdbc,
        name: String,
    ): Int = jdbc.scalar("SELECT current_version FROM parameter_sets WHERE name = '$name'").toInt()

    private fun parameterSetHash(
        jdbc: Jdbc,
        name: String,
    ): String =
        jdbc.scalar(
            "SELECT v.body_hash FROM parameter_set_versions v JOIN parameter_sets s ON s.id = v.parameter_set_id " +
                "WHERE s.name = '$name' AND v.version = s.current_version",
        )

    private fun detailsOf(error: Throwable): Any? = error.javaClass.getMethod("getDetails").invoke(error)

    /**
     * A thrown `ApiException`'s catalogued CODE. `ApiException` is on the runtime classpath
     * only (see the class KDoc), and asserting on a message's text would pass for the wrong
     * reason the day a message is reworded — the code is the contract.
     */
    private fun codeOf(error: Throwable): String = error.javaClass.getMethod("getCode").invoke(error) as String

    private fun devPromotionService(): Any = checkNotNull(dev).getBean(Class.forName("co.datapipelines.web.pipelines.PromotionService"))

    // ------------------------------------------------------------------ REST helpers (dev)

    private fun registerDatasourceOn(
        port: Int,
        name: String = DATASOURCE,
    ) {
        val existing =
            given()
                .port(port)
                .asSession(adminSession())
                .`when`()
                .get("/api/v1/datasources/$name")
        if (existing.statusCode == 200) return
        given()
            .port(port)
            .contentType(ContentType.JSON)
            .asSession(adminSession())
            .body(
                """
                {"name": "$name", "display_name": "Promotion E2E", "dialect": "H2",
                 "jdbc_url": "jdbc:h2:mem:promo_${port}_$name;DB_CLOSE_DELAY=-1;MODE=PostgreSQL",
                 "username": "sa", "password": "sa"}
                """.trimIndent(),
            ).`when`()
            .post("/api/v1/datasources")
            .then()
            .extract()
            .let { require(it.statusCode() == 201) { "datasource '$name' create failed ${it.statusCode()}: ${it.body().asString()}" } }
    }

    private fun createTemplateOn(
        port: Int,
        id: String,
        body: String,
        isLibrary: Boolean = false,
        imports: List<String> = emptyList(),
    ) {
        val importsJson = imports.joinToString(",") { """{"id": "$it", "version": 1, "alias": "lib"}""" }
        given()
            .port(port)
            .contentType(ContentType.JSON)
            .asSession(adminSession())
            .body(
                """
                {"id": "$id", "dialect": "H2", "display_name": "Promotion E2E $id",
                 "description": "Promotion E2E template", "is_library": $isLibrary,
                 "imports": [$importsJson], "body": ${mapper.writeValueAsString(body)}}
                """.trimIndent(),
            ).`when`()
            .post("/api/v1/templates")
            .then()
            .extract()
            .let {
                require(it.statusCode() == 201) { "template '$id' create failed ${it.statusCode()}: ${it.body().asString()}" }
                // D55: a create lands a DRAFT, and promotion pushes RELEASED versions only (D6).
                // The fixture therefore does what a human does — release it — and templates lock
                // before the pipelines that pin them (§6).
                releaseTemplateOn(port, id, it.jsonPath().getString("data.body_hash"))
            }
    }

    private fun releaseTemplateOn(
        port: Int,
        id: String,
        hash: String,
    ) {
        given()
            .port(port)
            .contentType(ContentType.JSON)
            .asSession(adminSession())
            .header("If-Match", hash)
            .body("""{"name": "$id"}""")
            .`when`()
            .post("/api/v1/templates/release")
            .then()
            .extract()
            .let { require(it.statusCode() == 200) { "template '$id' release failed ${it.statusCode()}: ${it.body().asString()}" } }
    }

    private fun createPipelineOn(
        port: Int,
        name: String,
        vararg nodes: Map<String, Any?>,
    ) {
        val body =
            mapper.writeValueAsString(
                mapOf(
                    "schema_version" to 1,
                    "name" to name,
                    "display_name" to name,
                    "description" to "Promotion E2E",
                    "nodes" to nodes.toList(),
                ),
            )
        given()
            .port(port)
            .contentType(ContentType.JSON)
            .asSession(adminSession())
            .body(body)
            .`when`()
            .post("/api/v1/pipelines")
            .then()
            .extract()
            .let {
                require(it.statusCode() == 201) { "pipeline '$name' create failed ${it.statusCode()}: ${it.body().asString()}" }
                // D55: released, because that is what this suite is ABOUT — a draft is never
                // promoted, and `PromotionService` refuses one by name (§10.3).
                releasePipelineOn(port, name, it.jsonPath().getString("data.id"), it.jsonPath().getString("data.body_hash"))
            }
    }

    private fun releasePipelineOn(
        port: Int,
        name: String,
        id: String,
        hash: String,
    ) {
        given()
            .port(port)
            .asSession(adminSession())
            .header("If-Match", hash)
            .`when`()
            .post("/api/v1/pipelines/$id/release")
            .then()
            .extract()
            .let { require(it.statusCode() == 200) { "pipeline '$name' release failed ${it.statusCode()}: ${it.body().asString()}" } }
    }

    /** Write a draft (description change — content, not identity) and release it: version + 1. */
    private fun bumpAndRelease(
        name: String,
        edit: (com.fasterxml.jackson.databind.node.ObjectNode) -> Unit = {},
    ) {
        // The id comes from dev's own row, not from a listing: the paged listing's wire shape
        // is not what this test is about, and a fixture that depends on it breaks for reasons
        // that say nothing about promotion.
        val id = devJdbc.scalar("SELECT id::text FROM pipelines WHERE name = '$name'")

        val full =
            given()
                .port(portDev)
                .asSession(adminSession())
                .`when`()
                .get("/api/v1/pipelines/$id")
                .then()
                .extract()
        val tree = mapper.readTree(full.body().asString()).path("data") as com.fasterxml.jackson.databind.node.ObjectNode
        val hash = tree.path("body_hash").asText()
        tree.put("description", "Promotion E2E, revised ${UUID.randomUUID()}")
        edit(tree)
        listOf("id", "version", "owner", "created_at", "updated_at", "status", "body_hash", "released_at", "current_version", "draft")
            .forEach(tree::remove)

        given()
            .port(portDev)
            .contentType(ContentType.JSON)
            .asSession(adminSession())
            .header("If-Match", hash)
            .body(mapper.writeValueAsString(tree))
            .`when`()
            .put("/api/v1/pipelines/$id")
            .then()
            .statusCode(200)

        val draftHash =
            given()
                .port(portDev)
                .asSession(adminSession())
                .`when`()
                .get("/api/v1/pipelines/$id")
                .then()
                .extract()
                .jsonPath()
                .getString("data.body_hash")

        given()
            .port(portDev)
            .asSession(adminSession())
            .header("If-Match", draftHash)
            .`when`()
            .post("/api/v1/pipelines/$id/release")
            .then()
            .statusCode(200)
    }

    // ------------------------------------------------------------------ raw HTTP (the credential proofs)

    private fun inventoryOn(
        port: Int,
        key: String?,
    ): HttpResponse<String> {
        val builder =
            HttpRequest
                .newBuilder(URI.create("http://localhost:$port/api/v1/promotion/inventory?workspace=$WORKSPACE"))
                .GET()
        key?.let { builder.header(PROMOTION_HEADER, it) }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun pushTo(
        port: Int,
        key: String?,
        body: String,
    ): HttpResponse<String> {
        val builder =
            HttpRequest
                .newBuilder(URI.create("http://localhost:$port/api/v1/promotion/push"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
        key?.let { builder.header(PROMOTION_HEADER, it) }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun errorCodeOf(response: HttpResponse<String>): String =
        mapper
            .readTree(response.body())
            .path("error")
            .path("code")
            .asText()

    private fun errorCodeOf(response: Response): String = response.jsonPath().getString("error.code")

    /**
     * One level-1 pipeline entry read from dev's stored row (#523 §A): the body plus `id`, `version`, `body_hash` and
     * `pins` — the pins WRITTEN by the caller from the fixture's known pins, never computed by product code. [version]
     * null reads the current one.
     */
    private fun devPipelinePayload(
        name: String,
        pins: String = "[]",
        version: Int? = null,
    ): String {
        val which = version?.toString() ?: "p.current_version"
        val row =
            devJdbc.row(
                "SELECT p.id::text AS id, v.version::text AS version, v.body_hash AS hash, v.body_json::text AS body" +
                    " FROM pipeline_versions v JOIN pipelines p ON p.id = v.pipeline_id" +
                    " WHERE p.name = '$name' AND v.version = $which",
            )
        val payload = mapper.readTree(row["body"]) as com.fasterxml.jackson.databind.node.ObjectNode
        val id = checkNotNull(row["id"])
        val ver = checkNotNull(row["version"]).toInt()
        val hash = checkNotNull(row["hash"])
        payload.put("id", id)
        payload.put("version", ver)
        payload.put("body_hash", hash)
        val pinNodes = mapper.readTree(pins).map { it as com.fasterxml.jackson.databind.node.ObjectNode }
        val entry = PromotionEnvelopeV1Helper.buildEntry(listOf(id), ver, hash, payload, pinNodes)
        return mapper.writeValueAsString(entry)
    }

    /** The envelope v1 `WirePin` of a template release, written from dev's stored row. */
    private fun templatePin(
        name: String,
        version: Int = 1,
    ): String {
        val hash =
            devJdbc.scalar(
                "SELECT v.body_hash FROM template_versions v JOIN templates t ON t.id = v.template_id" +
                    " WHERE t.name = '$name' AND v.version = $version",
            )
        return mapper.writeValueAsString(PromotionEnvelopeV1Helper.buildPin("template", listOf(name), version, hash))
    }

    /** A signed envelope v1 `PushStep` written by hand for [arm] (`templates`, `pipelines`, etc.). */
    private fun stepBody(
        arm: String,
        entries: List<String>,
        workspace: String = WORKSPACE,
        runId: String = UUID.randomUUID().toString(),
    ): String {
        val family =
            when (arm) {
                "templates" -> "template"
                "parameter_sets" -> "parameter_set"
                "pipelines" -> "pipeline"
                "endpoints" -> "api_endpoint"
                "visualizations" -> "visualization"
                "dashboards" -> "dashboard"
                else -> arm
            }
        val entryNodes = entries.map { mapper.readTree(it) as com.fasterxml.jackson.databind.node.ObjectNode }
        val step =
            PromotionEnvelopeV1Helper.buildStep(
                workspace = workspace,
                family = family,
                entries = entryNodes,
                sourceEnv = "dev",
                operationId = runId,
                stepId = 1,
            )
        return mapper.writeValueAsString(step)
    }

    private fun uatPipelineCount(name: String): Int = uatJdbc.scalar("SELECT COUNT(*) FROM pipelines WHERE name = '$name'").toInt()

    // ------------------------------------------------------------------ database assertions

    private fun devPipelineVersion(name: String): Int = pipelineVersion(devJdbc, name)

    private fun uatPipelineVersion(name: String): Int = pipelineVersion(uatJdbc, name)

    private fun devPipelineHash(name: String): String = pipelineHash(devJdbc, name)

    private fun uatPipelineHash(name: String): String = pipelineHash(uatJdbc, name)

    private fun devTemplateVersion(id: String): Int = templateVersion(devJdbc, id)

    private fun uatTemplateVersion(id: String): Int = templateVersion(uatJdbc, id)

    private fun devTemplateHash(id: String): String = templateHash(devJdbc, id)

    private fun uatTemplateHash(id: String): String = templateHash(uatJdbc, id)

    private fun pipelineVersion(
        jdbc: Jdbc,
        name: String,
    ): Int = jdbc.scalar("SELECT current_version FROM pipelines WHERE name = '$name'").toInt()

    private fun pipelineHash(
        jdbc: Jdbc,
        name: String,
    ): String =
        jdbc.scalar(
            "SELECT v.body_hash FROM pipeline_versions v JOIN pipelines p ON p.id = v.pipeline_id" +
                " WHERE p.name = '$name' AND v.version = p.current_version",
        )

    private fun templateVersion(
        jdbc: Jdbc,
        id: String,
    ): Int = jdbc.scalar("SELECT current_version FROM templates WHERE name = '$id'").toInt()

    private fun templateHash(
        jdbc: Jdbc,
        id: String,
    ): String =
        jdbc.scalar(
            "SELECT v.body_hash FROM template_versions v JOIN templates t ON t.id = v.template_id" +
                " WHERE t.name = '$id' AND v.version = t.current_version",
        )

    private fun uatCreatedByProvider(name: String): String =
        uatJdbc.scalar(
            "SELECT u.provider FROM pipeline_versions v JOIN pipelines p ON p.id = v.pipeline_id" +
                " JOIN users u ON u.id = v.created_by WHERE p.name = '$name' AND v.version = p.current_version",
        )

    private fun uatCreatedByEmail(name: String): String =
        uatJdbc.scalar(
            "SELECT u.email FROM pipeline_versions v JOIN pipelines p ON p.id = v.pipeline_id" +
                " JOIN users u ON u.id = v.created_by WHERE p.name = '$name' AND v.version = p.current_version",
        )

    private fun uatQuery(sql: String): Map<String, String> = uatJdbc.row(sql)

    /** The byte-unchanged assertion of gate 5: every table a promotion could have touched. */
    private fun uatRowCounts(): Map<String, String> =
        uatJdbc.row(
            "SELECT (SELECT COUNT(*) FROM pipelines)::text AS pipelines," +
                " (SELECT COUNT(*) FROM pipeline_versions)::text AS pipeline_versions," +
                " (SELECT COUNT(*) FROM templates)::text AS templates," +
                " (SELECT COUNT(*) FROM template_versions)::text AS template_versions",
        )

    /** A tiny JDBC reader — the suites in this module read rows directly rather than through Spring. */
    class Jdbc(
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

        /** The deployment's admin — a super admin, signed in as a session for every REST step (#215 B2). */
        fun seedAdmin() {
            execute(
                SharedE2e.withHumanDirectory(
                    """
                    INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin)
                    VALUES ('$ADMIN_USER_ID', 'e2e-promotion@datapipelines.test', 'E2E Promotion', 'test', 'e2e-promo-sub', TRUE, TRUE)
                    ON CONFLICT (id) DO NOTHING
                    """.trimIndent(),
                ),
            )
        }
    }

    /**
     * The admin's SESSION on either deployment — the fixture's authoring and reads go over REST,
     * which is a session's surface since #215 B2. Both contexts share [SECRET] as their JWT
     * secret and seed the same admin id, so one signer serves both.
     */
    private fun adminSession(): String = E2eSession.jwt(SECRET, ADMIN_USER_ID, "e2e-promotion@datapipelines.test", WORKSPACE)

    companion object {
        private const val REDIS_PORT = 6379
        private const val API_KEY_HEADER = "DP-API-Key"
        private const val PROMOTION_HEADER = "DP-Promotion-Key"

        /**
         * The shared secret both deployments hold. A FIXTURE, deliberately low-entropy and
         * self-describing: a realistic `openssl rand -base64 32` string in a test file is a
         * secret scanner's true positive by construction, and the compare is over bytes.
         */
        private const val SERVER_KEY = "promotion-e2e-shared-key-not-a-real-secret"

        private const val WORKSPACE = "default"

        /** The old count members of a batch's answer, and the family word of the run tree's steps they derive from. */
        private val FAMILY_WORDS =
            listOf(
                "templates" to "template",
                "parameter_sets" to "parameter_set",
                "pipelines" to "pipeline",
                "visualizations" to "visualization",
                "dashboards" to "dashboard",
            )
        private const val WORKSPACE_ID_TEXT = "defa0000-0000-0000-0000-000000000001"
        private val WORKSPACE_ID: UUID = UUID.fromString(WORKSPACE_ID_TEXT)
        private const val ADMIN_USER_ID = "aaaa0000-0000-0000-0000-0000000000e2"
        private const val WRONG_KIND_USER_ID = "aaaa0000-0000-0000-0000-0000000000e3"

        /** #792's credential case: one fixed correlation id for every request, and its two members. */
        private const val LAKE_CORRELATION_ID = "7920a1b2-c3d4-4e5f-8a6b-7c8d9e0f1a2b"
        private const val LAKE_PROMOTER_ID = "aaaa0000-0000-0000-0000-0000000007a1"
        private const val LAKE_VIEWER_ID = "aaaa0000-0000-0000-0000-0000000007a2"

        /** A second workspace on uat — B6's cross-workspace batch target. */
        private const val OTHER_WORKSPACE = "promo-other"
        private const val OTHER_WORKSPACE_ID = "aaaa0000-0000-0000-0000-0000000000e4"

        private const val DATASOURCE = "promo_e2e_ds"
        private const val ABSENT_DATASOURCE = "promo_e2e_missing_on_uat"
        private const val LIB_TEMPLATE = "test/promo_e2e_lib.sql"

        /** #523 Order 50: the Order's own pipeline, new on uat. */
        private const val TX_MINTED = "test/promo_e2e_minted"

        /** #523 Order 53: a template pushed into the other workspace. */
        private const val TPL_OTHER = "test/promo_e2e_other.sql"

        /** The members of the literal template step's entry, `pins` aside. */
        private val TEMPLATE_ENTRY_MEMBERS =
            listOf(
                "schema_version",
                "id",
                "engine",
                "type",
                "dialect",
                "display_name",
                "description",
                "body",
                "is_library",
                "version",
                "body_hash",
                "imports",
            )

        /** #523 Order 45 (b): one object with two releases, the second refused by the receiver. */
        private const val TX_TWO = "test/promo_e2e_tx_two"
        private const val LEAF_TEMPLATE = "test/promo_e2e_leaf.sql"
        private const val ORPHAN_TEMPLATE = "test/promo_e2e_orphan.sql"
        private const val CHILD = "test/promo_e2e_child"
        private const val PARENT = "test/promo_e2e_parent"
        private const val PROMO_SET = "test/promo_e2e_filters"

        /** #313 — the set the PAGE's form post promotes (Order 55), distinct from Order 54's. */
        private const val PAGE_SET = "test/page_e2e_filters"

        /** #10 L1c — the transfer families' fixtures (Orders 60–61): two pins, the page's viz, the dashboards. */
        private const val VIZ_A = "test/page_e2e_viz_a"
        private const val VIZ_B = "test/page_e2e_viz_b"
        private const val VIZ_PAGE = "test/page_e2e_viz_page"
        private const val PAGE_DASH = "test/page_e2e_dash"
        private const val PAGE_DASH_2 = "test/page_e2e_dash_two"
        private const val ORPHAN = "test/promo_e2e_orphan"
        private const val TX_TEMPLATE = "test/promo_e2e_tx.sql"
        private const val TX_OK = "test/promo_e2e_tx_ok"
        private const val TX_BAD = "test/promo_e2e_tx_bad"

        /** #841 R3 — the busy-receive case's own pipeline (Order 46), and its named allowances. */
        private const val TX_GUARDED = "test/promo_e2e_tx_guarded"

        /** #1040 — the method routes' fixtures (Orders 70–72): one pipeline, one path, one write-only key name. */
        private const val API_PIPELINE = "test/promo_e2e_api"

        /** #879 A4 for an API: the Order pair's ONE pipeline (one release) and its GET route. */
        private const val A4_PIPELINE = "test/promo_e2e_a4"
        private const val A4_PATH = "/promo/v1/a4"

        /** The code a [RelayedRefusal] carries when the press was not refused. */
        private const val NOT_REFUSED = "(not refused)"

        /** #879 A26's real calls: the template whose release k answers the constant k, made once. */
        private const val VALUE_TEMPLATE = "test/promo_e2e_a26_value.sql"
        private var valueTemplateReady = false
        private const val API_PATH = "/promo/v1/applications"
        private const val API_WRITER = "promo-e2e-writer"
        private const val NS_PIPELINE = "test/promo_e2e_ns"
        private const val NS_PATH = "/promo/v1/namespace"
        private const val NS_KEY = "promo-e2e-dev-namespace"
        private const val NS_WRITER = "promo-e2e-namespace-writer"

        // #1153 — Orders 73 to 85: who can call a promoted API is decided on uat.
        private const val NS_LOCAL_KEY = "promo-e2e-ns-local"
        private const val KSEED = "test/promo_e2e_kseed"
        private const val KNEW = "test/promo_e2e_knew"
        private const val KWRITE = "test/promo_e2e_kwrite"
        private const val KFREE = "test/promo_e2e_kfree"
        private const val KROOT = "test/promo_e2e_kroot"
        private const val KBYTES = "test/promo_e2e_kbytes"
        private const val KPARENT = "/promo/v1/kparent"
        private const val KWRITES_PATH = "/promo/v1/kparent/writes"
        private const val KFREE_PATH = "/promo/v1/kfree/only"
        private const val KROOT_PATH = "/promo/v1/kroot/only"
        private const val KBYTES_READ = "/promo/v1/kbytes/read"
        private const val KBYTES_WRITE = "/promo/v1/kbytes/write"
        private const val KHAND = "/promo/v1/khand"
        private const val K1_NAME = "promo-e2e-k1"
        private const val K2_NAME = "promo-e2e-k2"
        private const val K3_NAME = "promo-e2e-k3"
        private const val KN_NAME = "promo-e2e-kn"
        private const val DK_NAME = "promo-e2e-dk"
        private const val THOUSAND = 1000
        private const val STEP_MALFORMED = "pipeline.promotion.step_malformed"
        private const val REASON_OBJECTS_NOT_TIED = "objects_not_tied"
        private const val BODY_CLUE_CHARS = 600

        /** uat's key that proves a path does not answer (§H's omission): minted once, bound nowhere. */
        private const val PROBE_KEY_NAME = "promo-e2e-probe"
        private var probe: String? = null

        /** uat's keys minted by Orders 75 and 78 (id, plaintext): later Orders call and read with them. */
        private lateinit var k1: Pair<String, String>
        private lateinit var k2: Pair<String, String>
        private lateinit var k3: Pair<String, String>
        private const val GUARD_PROBE_SECONDS = 4L
        private const val GUARD_PROBE_INTERVAL_MS = 20L
        private const val GUARD_WRITER_TIMEOUT_SECONDS = 30L

        private val httpClient: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()

        @Container
        @JvmStatic
        val postgresDev: PostgreSQLContainer =
            PostgreSQLContainer("postgres:16-alpine").withDatabaseName("dp_dev").withUsername("dp").withPassword("dp")

        @Container
        @JvmStatic
        val postgresUat: PostgreSQLContainer =
            PostgreSQLContainer("postgres:16-alpine").withDatabaseName("dp_uat").withUsername("dp").withPassword("dp")

        @Container
        @JvmStatic
        val redisDev: GenericContainer<*> = GenericContainer("redis:7-alpine").withExposedPorts(REDIS_PORT)

        @Container
        @JvmStatic
        val redisUat: GenericContainer<*> = GenericContainer("redis:7-alpine").withExposedPorts(REDIS_PORT)

        private var dev: ConfigurableApplicationContext? = null
        private var uat: ConfigurableApplicationContext? = null

        /**
         * A THIRD context: a deployment that both authors AND holds a promotion server-key —
         * the misconfiguration §10.1 D7 forbids. It exists only so the `target_is_authoring`
         * refusal can be proven against a receiver that ACCEPTS the credential, isolating the
         * authoring guard from the credential gate.
         */
        private var devReceiver: ConfigurableApplicationContext? = null

        private var portDev: Int = 0
        private var portUat: Int = 0
        private var portDevReceiver: Int = 0

        private lateinit var devJdbc: Jdbc
        private lateinit var uatJdbc: Jdbc

        @BeforeAll
        @JvmStatic
        fun bootBothDeployments() {
            // UAT first: dev needs its port to configure the promotion target.
            uat =
                boot(
                    postgres = postgresUat,
                    redis = redisUat,
                    name = "uat",
                    authoring = false,
                    // #1111 — fresh writes on uat's published POST routes are admitted (Order 74 calls one).
                    extra =
                        arrayOf(
                            "--datapipelines.deployment.promotion.server-key=$SERVER_KEY",
                            "--datapipelines.endpoints.mutations-enabled=true",
                        ),
                )
            portUat = portOf(uat)

            dev =
                boot(
                    postgres = postgresDev,
                    redis = redisDev,
                    name = "dev",
                    authoring = true,
                    extra =
                        arrayOf(
                            "--datapipelines.deployment.promotion.target.base-url=http://localhost:$portUat",
                            "--datapipelines.deployment.promotion.target.server-key=$SERVER_KEY",
                        ),
                )
            portDev = portOf(dev)

            // The probe context (see its field's KDoc): authoring ON *and* a server-key.
            devReceiver =
                boot(
                    postgres = postgresDev,
                    redis = redisDev,
                    name = "dev-receiver-probe",
                    authoring = true,
                    extra = arrayOf("--datapipelines.deployment.promotion.server-key=$SERVER_KEY"),
                )
            portDevReceiver = portOf(devReceiver)

            devJdbc = Jdbc(postgresDev.jdbcUrl, postgresDev.username, postgresDev.password)
            uatJdbc = Jdbc(postgresUat.jdbcUrl, postgresUat.username, postgresUat.password)
            devJdbc.seedAdmin()
            uatJdbc.seedAdmin()
        }

        @AfterAll
        @JvmStatic
        fun closeBothDeployments() {
            devReceiver?.close()
            dev?.close()
            uat?.close()
        }

        /** Supply only the future site reader. The receiver still derives the closure, comparisons and visibility. */
        private val retainedLookups = AtomicInteger()
        private var retainedRootsState = "active"

        private fun installReader(
            context: ConfigurableApplicationContext,
            retainedName: String,
        ) {
            context.addBeanFactoryPostProcessor { beans ->
                val roots =
                    RetainedPageRoots { workspace, accept ->
                        if (workspace != WORKSPACE_ID) return@RetainedPageRoots true
                        when (retainedRootsState) {
                            "expired" -> {
                                false
                            }

                            "extra" -> {
                                accept(LogicalObjectKey.of(retainedName), 1)
                                accept(LogicalObjectKey.of(retainedName), 2)
                                true
                            }

                            "unbound" -> {
                                true
                            }

                            "active", "disabled-resumable" -> {
                                accept(LogicalObjectKey.of(retainedName), 1)
                                true
                            }

                            else -> {
                                retainedLookups.incrementAndGet()
                                error("Private admission cannot select the site")
                            }
                        }
                    }
                val definition = beans.getBeanDefinition("retainedPageRoots")
                definition.isAutowireCandidate = false
                beans.registerSingleton("retainedTestRoots", roots)
            }
        }

        private fun boot(
            postgres: PostgreSQLContainer,
            redis: GenericContainer<*>,
            name: String,
            authoring: Boolean,
            extra: Array<String>,
            retainedName: String? = null,
        ): ConfigurableApplicationContext =
            SpringApplicationBuilder(DatapipelinesApplication::class.java)
                .initializers(
                    ApplicationContextInitializer<ConfigurableApplicationContext> { ctx ->
                        if (retainedName != null) installReader(ctx, retainedName)
                    },
                ).run(
                    // Command-line args, not builder `.properties(...)`: those are DEFAULT
                    // properties and application.yml's `${...}` placeholders would override
                    // them. Args win (the gotcha DatasourcePoolInvalidationE2eTest records).
                    *
                        arrayOf(
                            "--server.port=0",
                            "--management.server.port=0",
                            "--spring.datasource.url=${postgres.jdbcUrl}",
                            "--spring.datasource.username=${postgres.username}",
                            "--spring.datasource.password=${postgres.password}",
                            "--datapipelines.redis.password=",
                            "--datapipelines.redis.host=${redis.host}",
                            "--datapipelines.redis.port=${redis.getMappedPort(REDIS_PORT)}",
                            "--datapipelines.jwt.secret=$SECRET",
                            "--datapipelines.db.encryption-key=$SECRET",
                            // Local accounts satisfy §7's "at least one authentication method"
                            // without an OIDC stub; nothing here logs in interactively.
                            "--datapipelines.auth.local.enabled=true",
                            "--datapipelines.auth.base-url=http://localhost:8080",
                            // 075: the deployment LABEL is `datapipelines.env` now (the org names
                            // its environments; the product carries the name as data). The posture
                            // stays `development` here — these two in-process deployments run on
                            // loopback Testcontainers, which `hardened` refuses by design.
                            "--datapipelines.env=$name",
                            "--datapipelines.posture=development",
                            "--datapipelines.deployment.authoring-enabled=$authoring",
                        ) + extra,
                )

        private fun portOf(context: ConfigurableApplicationContext?): Int =
            Integer.parseInt(checkNotNull(context?.environment?.getProperty("local.server.port")))

        private val SECRET: String =
            Base64.getEncoder().encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) })
    }
}

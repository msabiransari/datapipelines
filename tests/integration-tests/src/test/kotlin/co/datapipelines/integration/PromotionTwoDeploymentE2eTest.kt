package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.integration.E2eSession.asSession
import com.fasterxml.jackson.databind.ObjectMapper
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
import org.springframework.context.ConfigurableApplicationContext
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.SecureRandom
import java.sql.DriverManager
import java.util.Base64
import java.util.UUID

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
        val response =
            pushTo(portDevReceiver, key = SERVER_KEY, body = """{"source_env":"uat","key_fingerprint":"none","workspace":"$WORKSPACE"}""")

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
                "SELECT COUNT(*) AS rows, COUNT(DISTINCT details_json->>'run_id') AS runs, MIN(details_json->>'run_id') AS run," +
                    " BOOL_AND(details_json->>'source_env' = 'dev') AS dev," +
                    " BOOL_AND(details_json->>'key_fingerprint' LIKE 'sha256:%') AS fingerprinted," +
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
        assertEquals("t", row["fingerprinted"], "a fingerprint, not a key")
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
        assertEquals(listOf(mapOf("version" to childVersionBefore + 1, "outcome" to "added")), row["outcomes"])
        assertEquals(childVersionBefore, row["serving_version"], "O13: uat still serves what it served")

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
        assertEquals("added", row.path("outcomes")[0].path("outcome").asText())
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
                        "SELECT details_json->>'run_id' FROM audit_log WHERE event = 'auth.promotion.accepted'" +
                            " ORDER BY timestamp DESC LIMIT 1",
                    ),
                    "the accepted row carries the step's run id",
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
        val entry = mapper.createObjectNode()
        TEMPLATE_ENTRY_MEMBERS.forEach { member ->
            data.get(member)?.let { entry.set<com.fasterxml.jackson.databind.JsonNode>(member, it) }
        }
        if (!entry.has("schema_version")) entry.put("schema_version", 1)
        entry.putArray("pins")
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
            "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin)" +
                " VALUES ('$WRONG_KIND_USER_ID', 'e2e-wrong-kind@datapipelines.test', 'E2E WrongKind'," +
                " 'test', 'e2e-wrong-sub', TRUE, FALSE)",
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
            "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin)" +
                " VALUES ('$id', 'e2e-$role-792@datapipelines.test', 'E2E $role', 'test', 'e2e-$role-792', TRUE, FALSE)",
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
                .formParam("parameter_set", PAGE_SET)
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
                .formParam("visualization", VIZ_PAGE)
                .formParam("dashboard", PAGE_DASH_2)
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
    fun `a GET and a POST at one path promote - each by its own step, on dev's numbers, and no grant travels by key name`() {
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
        val getCreated = created(get, API_PATH, "GET", callable = 0, bound = 0)
        val post = pressApi("POST $API_PATH")
        val postCreated = created(post, API_PATH, "POST", callable = 0, bound = 0)

        assertAll(
            { assertEquals("0", routesBefore, "BEFORE: uat holds no route of the workspace") },
            { assertEquals("", bindingsBefore, "BEFORE: uat holds no binding row of the workspace") },
            getCreated,
            postCreated,
            { assertEquals("0", uatBindingCountOfKeyNamed(API_WRITER), "no press made a row for uat's key of the same name") },
        )
        bindOn(portUat, uatWriter.first, API_PATH)
        grantOn(portUat, uatWriter.first, API_PATH, "POST")
        val served = call(uatWriter.second, "GET", API_PATH)
        val written = call(uatWriter.second, "POST", API_PATH, "e2e-70-${UUID.randomUUID()}")
        assertAll(
            { assertEquals(200, served.statusCode(), "AFTER, uat bound its key at the GET route: served ${served.asString()}") },
            { assertEquals(200, written.statusCode(), "AFTER, uat granted the POST route exactly: served ${written.asString()}") },
        )
    }

    /**
     * #1040's moved POST pin at level 2 (#879, O10, O13). PRESS A, the pipeline alone: the omission is observable on a
     * route that EXISTS — the relay scoped to the press sees the pipeline's step and no API step, and uat's route row,
     * version rows and pointer are byte-equal around it; the served release still pins the OLD pipeline release. PRESS B,
     * the POST route alone: the moved pin is a NEW release above T → one entry, `added`, `object_created` false, no key
     * numbers, `serving_version` unchanged. uat STORES the release with dev's number and hash and still SERVES the older
     * one — the switch is the target operator's (O13). The GET sibling is untouched.
     */
    @Test
    @Order(71)
    fun `a POST route whose pin moved on dev - the pipeline press leaves it, its own press stores the new release and serving stays`() {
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
                    relay.pushes().isNotEmpty() && relay.pushes().all { mapper.readTree(it.body).path("endpoints").isEmpty },
                    "PRESS A's pushes carry no API entry: ${relay.pushes().map { it.path }}",
                )
            },
            { assertEquals(before, afterA, "PRESS A: uat's route row, version rows and pointer byte-equal") },
            { assertEquals("$API_PIPELINE@1", pinAfterA, "PRESS A: the served release still pins the OLD pipeline release") },
            { assertEquals(listOf(listOf(2, "added")), outcomesOf(row), "PRESS B: one entry, added") },
            { assertEquals(false, row["object_created"], "PRESS B: the route existed") },
            { assertTrue("callable_keys" !in row && "bound_nodes" !in row, "PRESS B: no key numbers: $row") },
            { assertEquals(1, row["serving_version"], "PRESS B: serving unchanged") },
            { assertEquals(devVersionRows(API_PATH, "POST"), uatVersionRows(API_PATH, "POST"), "uat stores dev's numbers and hashes") },
            { assertEquals("1", uatPointer(API_PATH, "POST"), "uat still SERVES release 1 (O13)") },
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
     * #523 (A17's first sentence at E2) — a target whose inventory does not advertise `promotion_steps` is older than
     * the step protocol: the sender refuses `steps_unsupported` after reading that inventory ONCE, and pushes nothing.
     * #879 R2a: a stand-in at LEVEL 1 with an API ticked is refused the same way, `required` 2 and `reported` 1.
     */
    @Test
    @Order(72)
    fun `the sender refuses a target that does not advertise promotion steps, and an API toward level 1 - one inventory read, no push`() {
        bumpAndRelease(API_PIPELINE)
        val pre523 = standInRefusal(null) { promote(API_PIPELINE) }
        val level1 = standInRefusal(1) { press(endpoints = listOf(API_PATH)) }
        assertAll(
            { assertEquals("pipeline.promotion.steps_unsupported", pre523.code, "code; details=${pre523.details}") },
            { assertEquals(mapOf("required" to 1, "reported" to null), pre523.details, "the level required and the one reported") },
            { assertEquals(1, pre523.inventories, "the press read the target's inventory exactly once") },
            { assertEquals(0, pre523.pushes, "nothing was sent") },
            { assertEquals("pipeline.promotion.steps_unsupported", level1.code, "level 1, an API: code; details=${level1.details}") },
            { assertEquals(mapOf("required" to 2, "reported" to 1), level1.details, "level 1, an API: required 2, reported 1") },
            { assertEquals(1, level1.inventories, "level 1, an API: inventory GETs +1") },
            { assertEquals(0, level1.pushes, "level 1, an API: pushes +0") },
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
        val arrived = created(pressApi(NS_PATH), NS_PATH, "GET", callable = 0, bound = 0)
        val readA = marks(uatJdbc, uatKey, NS_PATH)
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

        val delivered = created(pressApi("POST $NS_PATH/write"), "$NS_PATH/write", "POST", callable = 0, bound = 0)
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
                    uatPointer("$NS_PATH/write", "POST").toInt(),
                    (apiOffenders.single() as Map<*, *>)["target_version"],
                    "API: T, read from uat's rows",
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
    fun `a new GET API under a node uat bound is callable on arrival by that node's keys only - the count beside the calls`() {
        createPipelineOn(portDev, KSEED, dqlNode("read", DATASOURCE, LEAF_TEMPLATE))
        publishOn(portDev, "$KPARENT/first", "GET", KSEED, 1)
        pressOmittingApi(KSEED, listOf("GET" to "$KPARENT/first"))
        pressApi("$KPARENT/first")
        k1 = mintKeyOn(portUat, K1_NAME)
        k2 = mintKeyOn(portUat, K2_NAME)
        bindOn(portUat, k1.first, KPARENT)
        createPipelineOn(portDev, KNEW, dqlNode("read", DATASOURCE, LEAF_TEMPLATE))
        publishOn(portDev, "$KPARENT/second", "GET", KNEW, 1)
        pressOmittingApi(KNEW, listOf("GET" to "$KPARENT/second"))

        val second = created(pressApi("$KPARENT/second"), "$KPARENT/second", "GET", callable = 1, bound = 1)
        val byK1 = call(k1.second, "GET", "$KPARENT/second")
        val byK2 = call(k2.second, "GET", "$KPARENT/second")
        val served = listOf(byK1, byK2).count { it.statusCode() == 200 }
        assertAll(
            second,
            { assertEquals(200, byK1.statusCode(), "K1, bound at the folder: ${byK1.asString()}") },
            { assertEquals(403, byK2.statusCode(), "K2, bound nowhere: ${byK2.asString()}") },
            { assertEquals("endpoint.key_not_bound", errorCodeOf(byK2), "K2 is refused at the folder") },
            { assertEquals(1, served, "the count equals the distinct keys served") },
            { assertEquals("GET@$KPARENT", uatRowsOf(k1.first), "K1's one row, as uat's administrator made it") },
        )
    }

    /**
     * #1153 at level 2 (#879) — a new POST route is callable by nobody until uat grants it exactly. The route, pressed
     * alone, is created with 0 and 0 (read from the answer). Then #1153's three windows, in its order. WINDOW 1, before
     * any grant, the grant table equal to its state before the press: K1's POST → `404`. WINDOW 2: the exact grant, read
     * back. WINDOW 3: K1's POST with a NEW `Idempotency-Key` → `200`, `SUCCESS`.
     */
    @Test
    @Order(76)
    fun `a new POST route is callable by nobody until uat grants it exactly - three windows`() {
        createPipelineOn(portDev, KWRITE, dqlNode("read", DATASOURCE, LEAF_TEMPLATE))
        publishOn(portDev, KWRITES_PATH, "POST", KWRITE, 1)
        pressOmittingApi(KWRITE, listOf("POST" to KWRITES_PATH))
        val grantsBefore = uatGrantRows()

        val createdCheck = created(pressApi("POST $KWRITES_PATH"), KWRITES_PATH, "POST", callable = 0, bound = 0)
        val grantsAfterPress = uatGrantRows()
        val window1 = call(k1.second, "POST", KWRITES_PATH, "e2e-76-w1-${UUID.randomUUID()}")
        grantOn(portUat, k1.first, KWRITES_PATH, "POST")
        val window2 = uatRowsOf(k1.first)
        val window3 = call(k1.second, "POST", KWRITES_PATH, "e2e-76-w3-${UUID.randomUUID()}")
        assertAll(
            createdCheck,
            { assertEquals(grantsBefore, grantsAfterPress, "WINDOW 1: the grant table as before the press") },
            { assertEquals(404, window1.statusCode(), "WINDOW 1: K1's POST before any grant: ${window1.asString()}") },
            { assertEquals("GET@$KPARENT,POST@$KWRITES_PATH", window2, "WINDOW 2: the exact grant, read back") },
            { assertEquals(200, window3.statusCode(), "WINDOW 3: K1's POST after the grant: ${window3.asString()}") },
            { assertEquals("SUCCESS", window3.jsonPath().getString("status"), "WINDOW 3: the execution's status") },
        )
    }

    /**
     * #1153 at level 2 (#879) — a new GET API with nothing bound above it is callable by nobody until uat binds a key.
     * BEFORE, asserted FIRST as #1153 wrote it: no binding row at `/`, `/promo`, `/promo/v1`, `/promo/v1/kfree` or the
     * route. The route, pressed alone, is created with 0 and 0. WINDOW 1, before any bind: K1 and K2 → each
     * `403 endpoint.key_kind_refused`. WINDOW 2: uat binds K2 at the route, read back. WINDOW 3: K2 → `200`, one row of
     * `1`; K1 → `403 endpoint.key_not_bound`. The answer's count (0 and 0) is compared with window 1 (none served).
     */
    @Test
    @Order(77)
    fun `a new GET API with nothing bound above it is callable by nobody until uat binds a key - three windows`() {
        val nodes = listOf("/", "/promo", "/promo/v1", "/promo/v1/kfree", KFREE_PATH).associateWith { uatRowsAt(it) }
        assertEquals(nodes.keys.associateWith { "0" }, nodes, "BEFORE: no binding row at any node of the route")
        createPipelineOn(portDev, KFREE, dqlNode("read", DATASOURCE, LEAF_TEMPLATE))
        publishOn(portDev, KFREE_PATH, "GET", KFREE, 1)
        pressOmittingApi(KFREE, listOf("GET" to KFREE_PATH))

        val createdCheck = created(pressApi(KFREE_PATH), KFREE_PATH, "GET", callable = 0, bound = 0)
        val window1 = listOf(k1, k2).map { call(it.second, "GET", KFREE_PATH) }
        bindOn(portUat, k2.first, KFREE_PATH)
        val window2 = uatRowsOf(k2.first)
        val k2Served = call(k2.second, "GET", KFREE_PATH)
        val k1Refused = call(k1.second, "GET", KFREE_PATH)
        assertAll(
            createdCheck,
            { assertEquals(listOf(403, 403), window1.map { it.statusCode() }, "WINDOW 1: K1 and K2 before any bind") },
            { assertEquals(listOf("endpoint.key_kind_refused", "endpoint.key_kind_refused"), window1.map(::errorCodeOf), "WINDOW 1") },
            { assertEquals(0, window1.count { it.statusCode() == 200 }, "the count (0) equals window 1's served keys") },
            { assertEquals("GET@$KFREE_PATH", window2, "WINDOW 2: K2's row at the route, read back") },
            { assertEquals(200, k2Served.statusCode(), "WINDOW 3: K2: ${k2Served.asString()}") },
            { assertEquals(1, k2Served.jsonPath().getInt("rows[0][0]"), "WINDOW 3: K2's one row") },
            { assertEquals(403, k1Refused.statusCode(), "WINDOW 3: K1: ${k1Refused.asString()}") },
            { assertEquals("endpoint.key_not_bound", errorCodeOf(k1Refused), "WINDOW 3: K1 is refused at K2's node") },
        )
    }

    /**
     * #1153 at level 2 (#879) — a key uat bound at the ROOT calls a new GET API on arrival: K3 is bound at `/` (the root
     * needs no published path); the route, pressed alone, is created with 1 and 1, and K3 is served. K3's row is as
     * uat's administrator made it.
     */
    @Test
    @Order(78)
    fun `a key uat bound at the root calls a new GET API on arrival - 1 and 1`() {
        k3 = mintKeyOn(portUat, K3_NAME)
        bindOn(portUat, k3.first, "/")
        listOf("/promo", "/promo/v1", "/promo/v1/kroot", KROOT_PATH).forEach { node ->
            assertEquals("0", uatRowsAt(node), "setup: no row at $node")
        }
        createPipelineOn(portDev, KROOT, dqlNode("read", DATASOURCE, LEAF_TEMPLATE))
        publishOn(portDev, KROOT_PATH, "GET", KROOT, 1)
        pressOmittingApi(KROOT, listOf("GET" to KROOT_PATH))

        val createdCheck = created(pressApi(KROOT_PATH), KROOT_PATH, "GET", callable = 1, bound = 1)
        val served = call(k3.second, "GET", KROOT_PATH)
        assertAll(
            createdCheck,
            { assertEquals(200, served.statusCode(), "K3, bound at the root, on arrival: ${served.asString()}") },
            { assertEquals("GET@/", uatRowsOf(k3.first), "K3's root row as uat's administrator made it") },
        )
    }

    /**
     * #1153 (R9) at level 2 (#879) — what the real sender WRITES for an API, seen by a stand-in target whose inventory is
     * uat's own level-2 inventory and STORES `kbytes`' pipeline release, so an API ticked alone sends no prerequisite.
     * dev's key is bound at the GET route and granted the POST route. ONE press per route (the GET, then the write):
     * exactly ONE push each, the API step, whose bytes contain neither `"bindings"` nor `"grants"` nor a key id of dev
     * (floor: they contain `"run_id"` and the path).
     */
    @Test
    @Order(79)
    fun `the sender writes one API step per route with no key member - neither bindings nor grants nor a key id`() {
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
                    {
                        val filled = (ARMS + "endpoints").filter { step.path(it).size() > 0 }
                        assertEquals(listOf("endpoints"), filled, "$routeKey: the API arm alone is filled")
                    },
                    { assertTrue(!bytes.contains("\"bindings\""), "$routeKey: no member named bindings") },
                    { assertTrue(!bytes.contains("\"grants\""), "$routeKey: no member named grants") },
                    { assertTrue(!bytes.contains(devKey), "$routeKey: no key id of dev") },
                    { assertTrue(bytes.contains("\"run_id\""), "$routeKey: floor: the bytes carry run_id") },
                    { assertTrue(bytes.contains(path), "$routeKey: floor: the bytes carry the path") },
                )
            },
        )
    }

    /**
     * #1153's hand-made endpoints-only pushes at level 2 (#879): as it is → `sender_outdated`; with a `run_id` → the row
     * of §A its first missing member names. Order 81's setup holds the non-vacuity floor of "byte-equal": #1153's three
     * local rows, each made after its route arrived — K3 at `/`, K1 at its node, Order 73's marked row at `NS_PATH`. And
     * ONCE, a VALID level-2 step for the same route whose entry also carries a `bindings` and a `grants` list naming uat's
     * real keys → `200`, the route created, and the binding table byte-equal: a member the receiver does not read binds
     * nothing.
     */
    @Test
    @Order(81)
    fun `a GET entry naming a key the receiver holds - malformed twice as hand-made, and a valid step binds nothing`() {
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

        assertEndpointsBodyMalformed(
            listOf("GET" to "$KHAND/get"),
            REASON_IDENTITY_MISSING to "endpoints[0].method",
            """{"path":"$KHAND/get","pipeline":"$KFREE","bindings":["$KN_NAME"]}""",
        )

        publishOn(portDev, "$KHAND/get", "GET", KFREE, 1)
        val entry = validEntry("$KHAND/get", "GET") + ""","bindings":["$KN_NAME","$kn"],"grants":["$KN_NAME","$kn"]}"""
        val bindings = uatBindingRows()
        val accepted = handPush(entry, runId = UUID.randomUUID().toString())
        assertAll(
            { assertEquals(200, accepted.statusCode(), "the valid step: ${accepted.body().take(BODY_CLUE_CHARS)}") },
            { assertEquals("1", uatRouteCount("$KHAND/get", "GET"), "the route is created") },
            { assertEquals(bindings, uatBindingRows(), "the binding table byte-equal: the members bind nothing") },
        )
    }

    /** #1153's exact POST entry with `grants`, at level 2: `sender_outdated`, then `version_missing`; nothing created. */
    @Test
    @Order(82)
    fun `a POST entry granting a key the receiver holds is malformed twice and creates nothing`() {
        assertEndpointsBodyMalformed(
            listOf("POST" to "$KHAND/post"),
            REASON_VERSION_MISSING to "endpoints[0].version",
            exactPostEntry("$KHAND/post", """"grants":["$KN_NAME"]"""),
        )
    }

    /** #1153's entry naming a key uat does not hold, at level 2: `sender_outdated`, then `identity_missing`. */
    @Test
    @Order(83)
    fun `a GET entry naming a key the receiver does not hold is malformed twice and creates nothing`() {
        assertEndpointsBodyMalformed(
            listOf("GET" to "$KHAND/absent"),
            REASON_IDENTITY_MISSING to "endpoints[0].method",
            """{"path":"$KHAND/absent","pipeline":"$KFREE","bindings":["promo-e2e-no-such-key"]}""",
        )
    }

    /** #1153's method entry carrying both retired members, at level 2: `sender_outdated`, then `version_missing`. */
    @Test
    @Order(84)
    fun `a method entry carrying both retired members is malformed twice and creates nothing`() {
        assertEndpointsBodyMalformed(
            listOf("POST" to "$KHAND/both"),
            REASON_VERSION_MISSING to "endpoints[0].version",
            exactPostEntry("$KHAND/both", """"bindings":["$KN_NAME"],"grants":["$KN_NAME"]"""),
        )
    }

    /** #1153 (Security 4)'s thousand key names, at level 2: both bodies answer as the entries without them; nothing created. */
    @Test
    @Order(85)
    fun `a thousand key names answer like the entries without them - nothing created`() {
        val names = (1..THOUSAND).map { "n%04d".format(it) }
        val quoted = names.joinToString(",") { "'$it'" }
        assertEquals(
            "0",
            uatJdbc.scalar("SELECT count(*)::text FROM api_keys WHERE name IN ($quoted)"),
            "setup: uat holds none of the names",
        )
        val list = names.joinToString(",") { "\"$it\"" }

        assertEndpointsBodyMalformed(
            listOf("GET" to "$KHAND/big-get", "POST" to "$KHAND/big-post"),
            REASON_IDENTITY_MISSING to "endpoints[0].method",
            """{"path":"$KHAND/big-get","pipeline":"$KFREE","bindings":[$list]}""",
            exactPostEntry("$KHAND/big-post", """"grants":[$list]"""),
        )
        assertEndpointsBodyMalformed(
            listOf("GET" to "$KHAND/plain-get", "POST" to "$KHAND/plain-post"),
            REASON_IDENTITY_MISSING to "endpoints[0].method",
            """{"path":"$KHAND/plain-get","pipeline":"$KFREE"}""",
            exactPostEntry("$KHAND/plain-post", null),
        )
    }

    /**
     * #523 A17 at level 2 (#879), at the real receive route. (1) ONE endpoints arm with two VALID GET routes of different
     * paths and a canonical `run_id` → `step_malformed` / `objects_not_tied`, no route created, no accepted audit row.
     * (2) The real old-style batch — two pipelines, one unnumbered API with `bindings`, no `run_id` → `sender_outdated`;
     * every arm's tables byte-equal and no accepted audit row.
     */
    @Test
    @Order(86)
    fun `A17 - two routes in one arm are objects_not_tied, and an old-style batch is sender_outdated - nothing stored`() {
        publishOn(portDev, "$KHAND/a17-one", "GET", KFREE, 1)
        publishOn(portDev, "$KHAND/a17-two", "GET", KFREE, 1)
        val accepted = uatAcceptedCount()
        val endpoints = uatEndpointTables()
        val workspace = uatWorkspaceTables(WORKSPACE_ID_TEXT)
        val two =
            handPush(
                validEntry("$KHAND/a17-one", "GET") + "}",
                validEntry("$KHAND/a17-two", "GET") + "}",
                runId = UUID.randomUUID().toString(),
            )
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

    // ------------------------------------------------------------------ A4 for an API, in both target states (#879)

    /**
     * #879 (§H, A4 for an API) — SETUP: the Order's ONE pipeline, released at 1 only, is promoted to uat by ONE press
     * (one step, one entry); uat's real inventory then holds that pipeline at 1 with dev's hash of 1 and no row for the
     * API, so every API press below plans the API step and nothing else. (i) THE TARGET DOES NOT HAVE THE API: dev
     * holds RELEASED 1, 2 and 3 (`r1` to `r3`, the description alone differs; each pins the pipeline at 1), never
     * pressed → ONE push, the API step with three entries; uat stores 1 to 3 and serves 3; its inventory reports 3 and
     * 3; dev's fresh listing has no row for the API; ticked by force → `not_newer` with `target_version` 3, one
     * inventory GET, no push.
     */
    @Test
    @Order(90)
    fun `A4 for an API the target does not have - one push of three releases, then not listed and not_newer at 3`() {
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
            { assertEquals(listOf(mapOf("pipelines" to listOf(1))), setup.arms, "SETUP: one press, one step, one entry") },
            { assertEquals(1, storedPipeline(inventory, A4_PIPELINE)?.path("newest_version")?.asInt(), "SETUP: uat holds 1") },
            {
                assertEquals(
                    devPipelineHash(A4_PIPELINE),
                    storedPipeline(inventory, A4_PIPELINE)?.path("newest_hash")?.asText(),
                    "SETUP: with dev's hash of release 1, the one release every API release pins",
                )
            },
            { assertEquals(null, storedApi(inventory, A4_PATH), "SETUP: uat has no row for the API") },
            { assertEquals(listOf(mapOf("endpoints" to listOf(1, 2, 3))), pressed.arms, "(i) ONE push, the API step, 1 to 3") },
            { assertEquals(devVersionRows(A4_PATH, "GET"), uatVersionRows(A4_PATH, "GET"), "(i) uat stores dev's 1 to 3") },
            { assertEquals("3", uatPointer(A4_PATH, "GET"), "(i) uat serves 3") },
            { assertEquals(listOf(3, 3), newestAndCurrent(after, A4_PATH), "(i) the inventory reports 3 and 3") },
            { assertEquals(false, A4_PATH in listed, "(i) dev's fresh listing has no row for the API: $listed") },
            { assertEquals("pipeline.promotion.not_newer", forced.code, "(i) forced: ${forced.details}") },
            { assertEquals(3, targetVersionOf(forced), "(i) forced: target_version 3") },
            { assertEquals(listOf(1, 0), listOf(forced.inventories, forced.pushes), "(i) forced: one inventory GET, no push") },
        )
    }

    /**
     * #879 (§H, A4 for an API) — (ii) THE TARGET SERVES AN OLDER ONE: dev releases 4 and 5 → ONE push, entries 4 then 5,
     * `object_created` false; uat stores 1 to 5 and STILL serves 3, its route row byte-equal; the inventory reports 5 and
     * 3; the fresh listing omits the API again, and the forced press answers `not_newer` with `target_version` 5 and no
     * push.
     */
    @Test
    @Order(91)
    fun `A4 for an API the target serves older - one push of 4 and 5, serving stays 3, then not_newer at 5`() {
        val api = devJdbc.scalar("SELECT id::text FROM published_endpoints WHERE path_pattern = '$A4_PATH' AND method = 'GET'")
        val routeBefore = uatRouteRow(A4_PATH)
        movePinOn(portDev, api, A4_PIPELINE, 1, description = "r4")
        movePinOn(portDev, api, A4_PIPELINE, 1, description = "r5")

        val pressed = relayed { pressApi(A4_PATH) }
        val routeAfter = uatRouteRow(A4_PATH)
        val after = uatInventoryData()
        val listed = listedApis()
        val forced = relayedRefusal { press(endpoints = listOf(A4_PATH)) }
        assertAll(
            { assertEquals(listOf(mapOf("endpoints" to listOf(4, 5))), pressed.arms, "(ii) ONE push, entries 4 then 5") },
            { assertEquals(false, apiObject(pressed.tree)["object_created"], "(ii) the route existed") },
            { assertEquals(devVersionRows(A4_PATH, "GET"), uatVersionRows(A4_PATH, "GET"), "(ii) uat stores dev's 1 to 5") },
            { assertEquals(5, uatVersionRows(A4_PATH, "GET").size, "(ii) five releases") },
            { assertEquals("3", uatPointer(A4_PATH, "GET"), "(ii) uat STILL serves 3") },
            { assertEquals(routeBefore, routeAfter, "(ii) uat's route row byte-equal around the press") },
            { assertEquals(listOf(5, 3), newestAndCurrent(after, A4_PATH), "(ii) the inventory reports 5 and 3") },
            { assertEquals(false, A4_PATH in listed, "(ii) dev's fresh listing omits the API again: $listed") },
            { assertEquals("pipeline.promotion.not_newer", forced.code, "(ii) forced: ${forced.details}") },
            { assertEquals(5, targetVersionOf(forced), "(ii) forced: target_version 5") },
            { assertEquals(listOf(1, 0), listOf(forced.inventories, forced.pushes), "(ii) forced: one inventory GET, no push") },
        )
    }

    // ------------------------------------------------------------------ A26's real calls (#879)

    /**
     * #879 (§H, A26's real calls) A HISTORY RENAMED BACK. Pipeline P is released as `old` at 1 and promoted (uat knows it as
     * `old`, serving 1); renamed `new` at 2; the API's first release pins `new` at 2 (the state the pin refuses, not
     * pressed). P is released at 3 as `old`, the API's release that pins `new` is discarded and a new one pins `old` at 3.
     * ONE press, the API alone → P's step (2 and 3 added; its pointer and name on uat unchanged), then the API's,
     * created. READ: the served API version pins `old` at 3, and `old` is P's id on uat. The call, with a key uat's own
     * service bound at the route after it arrived → `200` with release 3's value; uat's pointer for P is still 1.
     */
    @Test
    @Order(92)
    fun `A26's real call - a history renamed back - P's step then the API's, the call runs release 3`() {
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
        val read = servedRead(path)
        val value = calledValue(path, "a26b-caller")
        assertAll(
            { assertEquals(listOf("pipeline", "api_endpoint"), pressed.tree.families(), "P's step, then the API's") },
            { assertEquals(listOf(mapOf("pipelines" to listOf(2, 3)), mapOf("endpoints" to listOf(2))), pressed.arms, "as counted") },
            { assertEquals("$root/old@1", uatNameAndPointer(p), "P on uat: still old, still serving 1") },
            { assertEquals(ServedRead("2", "2", "$root/old@3", p), read, "the served API version pins old at 3, P's id") },
            { assertEquals(listOf(HTTP_OK, 3), value, "the call runs release 3") },
        )
    }

    /**
     * #879 (§H, A26's real calls) THE OPTION THE MESSAGE NAMES. Its own pipeline P2 is brought to the same refused state
     * by the same moves, with its own route; then ANOTHER pipeline Q (a new id, under a name uat does not hold) is
     * released at 1 with P2's release-2 content; the API's release that pins `new` is discarded and a new one pins Q at
     * 1. ONE press, the API alone → Q's step (created) and the API's (created), NO step for P2. READ: the served API
     * version pins Q's name at 1; uat knows that name as dev's id for Q, not P2's; P2's rows on uat are byte-equal around
     * the press. The call → `200` (Q has one release: the pin read and the id are the witness).
     */
    @Test
    @Order(93)
    fun `A26's real call - the option the message names - Q's step then the API's, P2 untouched, the call is served`() {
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
        val read = servedRead(path)
        val value = calledValue(path, "a26o-caller")
        assertAll(
            { assertEquals(listOf("pipeline", "api_endpoint"), pressed.tree.families(), "Q's step, then the API's") },
            { assertEquals(listOf(mapOf("pipelines" to listOf(1)), mapOf("endpoints" to listOf(2))), pressed.arms, "as counted") },
            { assertEquals(listOf(q), pressedPipelineIds(pressed), "the pipeline step is Q's, never P2's") },
            { assertEquals(ServedRead("2", "2", "$root/another@1", q), read, "the served API version pins Q at 1, Q's id") },
            { assertTrue(q != p2, "Q is not P2") },
            { assertEquals(p2Before, uatPipelineRows(p2), "P2's rows on uat byte-equal around the press") },
            { assertEquals("$root/old@1", uatNameAndPointer(p2), "P2 still old, still serving 1") },
            { assertEquals(listOf(HTTP_OK, 2), value, "the call is served (Q's one release)") },
        )
    }

    /**
     * #879 (§H, A26's real calls) NOT YET NAMED, the pair ticked together, uat holding neither: a pipeline released as
     * `old` at 1 and renamed `new` at 2, and a GET API released AFTER the rename pinning `new` at 1 → the pipeline's ONE
     * step with 1 and 2, known as `new` on uat and serving 2; then the API's step. READ: the served API version pins
     * `new` at 1. The call → `200` with release 1's value, never release 2's.
     */
    @Test
    @Order(94)
    fun `A26's real call - not yet named - the pipeline's one step then the API's, the call runs release 1`() {
        ensureValueTemplate()
        val root = "test/promo_a26n"
        val path = "/promo/v1/a26n"
        val p = releasedValuePipeline("$root/old", 1)
        releaseValueAs(p, "$root/new", 2)
        publishOn(portDev, path, "GET", "$root/new", 1)

        val pressed = relayed { press(pipelines = listOf("$root/new"), endpoints = listOf(path)) }
        val read = servedRead(path)
        val value = calledValue(path, "a26n-caller")
        assertAll(
            { assertEquals(listOf("pipeline", "api_endpoint"), pressed.tree.families(), "the pipeline's step, then the API's") },
            { assertEquals(listOf(mapOf("pipelines" to listOf(1, 2)), mapOf("endpoints" to listOf(1))), pressed.arms, "as counted") },
            { assertEquals("$root/new@2", uatNameAndPointer(p), "known as new on uat, serving 2") },
            { assertEquals(ServedRead("1", "1", "$root/new@1", p), read, "the served API version pins new at 1") },
            { assertEquals(listOf(HTTP_OK, 1), value, "the call runs release 1, never 2") },
        )
    }

    /**
     * #879 (§H, A26's real calls) HIDDEN PIPELINE, A and B ticked together: two GET routes of their own, A pinning `new`
     * at 1 and B pinning `new` at 2; the pipeline's source pointer is then parked on a draft (REPOSITORY FIXTURE: no route
     * parks a pointer — the route writes draft 3, SQL moves the pointer to it) → ONE step for the pipeline with 1 and 2,
     * before both routes. READ: A's served version pins `new` at 1 and B's `new` at 2. TWO calls: A's → `200` with release
     * 1's value; B's → `200` with release 2's.
     */
    @Test
    @Order(95)
    fun `A26's real calls - the hidden pipeline - one pipeline step before both routes, A runs 1 and B runs 2`() {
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
        val readA = servedRead(pathA)
        val readB = servedRead(pathB)
        val valueA = calledValue(pathA, "a26x-caller-a")
        val valueB = calledValue(pathB, "a26x-caller-b")
        assertAll(
            { assertEquals(true, hidden, "the pipeline's row is not listed") },
            { assertEquals(listOf("pipeline", "api_endpoint", "api_endpoint"), pressed.tree.families(), "ONE pipeline step first") },
            {
                assertEquals(
                    listOf(mapOf("pipelines" to listOf(1, 2)), mapOf("endpoints" to listOf(1)), mapOf("endpoints" to listOf(1))),
                    pressed.arms,
                    "as counted",
                )
            },
            { assertEquals(ServedRead("1", "1", "$root/new@1", p), readA, "A's served version pins new at 1") },
            { assertEquals(ServedRead("1", "1", "$root/new@2", p), readB, "B's served version pins new at 2") },
            { assertEquals(listOf(HTTP_OK, 1), valueA, "A's call runs release 1") },
            { assertEquals(listOf(HTTP_OK, 2), valueB, "B's call runs release 2") },
        )
    }

    /** One press through a relay scoped to it: the run tree, and per recorded push the arms that carried entries. */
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
                    STEP_ARMS
                        .filter { body.path(it).size() > 0 }
                        .associateWith { arm -> body.path(arm).map { it.path("version").asInt() } }
                }
            return Relayed(tree, arms, bodies.map { body -> body.path("pipelines").map { it.path("id").asText() } })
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
    ) = inventory.path("stored_releases").path("pipelines").firstOrNull { it.path("name").asText() == name }

    private fun storedApi(
        inventory: com.fasterxml.jackson.databind.JsonNode,
        path: String,
    ) = inventory.path("stored_releases").path("endpoints").firstOrNull { it.path("path").asText() == path }

    private fun newestAndCurrent(
        inventory: com.fasterxml.jackson.databind.JsonNode,
        path: String,
    ): List<Int?> = storedApi(inventory, path).let { listOf(it?.path("newest_version")?.asInt(), it?.path("current_version")?.asInt()) }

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

    /** uat's route row of the GET [path], as text. */
    private fun uatRouteRow(path: String): String =
        uatJdbc.scalar("SELECT e::text FROM published_endpoints e WHERE e.path_pattern = '$path' AND e.method = 'GET'")

    /** What should run, read from uat's rows: the pointer, the version it points at, that row's pin, the id of the pin's name. */
    private data class ServedRead(
        val pointer: String,
        val version: String,
        val pin: String,
        val pinnedId: String,
    )

    private fun servedRead(path: String): ServedRead {
        val row =
            uatJdbc.row(
                "SELECT e.current_version::text AS pointer, v.version::text AS version," +
                    " v.pipeline_name || '@' || v.pipeline_version AS pin," +
                    " (SELECT p.id::text FROM pipelines p WHERE p.name = v.pipeline_name AND p.workspace_id = e.workspace_id) AS id" +
                    " FROM published_endpoints e" +
                    " JOIN published_endpoint_versions v ON v.endpoint_id = e.id AND v.version = e.current_version" +
                    " WHERE e.path_pattern = '$path' AND e.method = 'GET'",
            )
        return ServedRead(row["pointer"].orEmpty(), row["version"].orEmpty(), row["pin"].orEmpty(), row["id"].orEmpty())
    }

    /** A key uat's own service mints and binds AT [path] (the route arrived), then a real GET: its status and `rows[0][0]`. */
    private fun calledValue(
        path: String,
        keyName: String,
    ): List<Int> {
        val (keyId, key) = mintKeyOn(portUat, keyName)
        bindOn(portUat, keyId, path)
        val answer = call(key, "GET", path)
        return listOf(answer.statusCode, if (answer.statusCode == HTTP_OK) answer.jsonPath().getInt("rows[0][0]") else -1)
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
    private fun assertEndpointsBodyMalformed(
        routes: List<Pair<String, String>>,
        malformed: Pair<String, String>,
        vararg entries: String,
    ) {
        val accepted = uatAcceptedCount()
        val before = uatEndpointTables()
        val outdated = handPush(*entries)
        val afterOutdated = uatEndpointTables()
        val withRunId = handPush(*entries, runId = UUID.randomUUID().toString())
        val afterRunId = uatEndpointTables()
        val details = mapper.readTree(withRunId.body()).path("error").path("details")
        assertAll(
            { assertEquals(409, outdated.statusCode(), "as it is: ${outdated.body().take(BODY_CLUE_CHARS)}") },
            { assertEquals("pipeline.promotion.sender_outdated", errorCodeOf(outdated), "as it is: the code") },
            { assertEquals(400, withRunId.statusCode(), "with run_id: ${withRunId.body().take(BODY_CLUE_CHARS)}") },
            { assertEquals(STEP_MALFORMED, errorCodeOf(withRunId), "with run_id: the code") },
            { assertEquals(malformed.first, details.path("reason").asText(), "with run_id: the reason") },
            { assertEquals(malformed.second, details.path("path").asText(), "with run_id: the member it names") },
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

    /**
     * A valid level-2 API entry for dev's route [path]/[method] at release 1, OPEN (no closing brace, so a case may append
     * members): every value READ from dev's stored version row and its pipeline's stored release — no hash is computed.
     */
    private fun validEntry(
        path: String,
        method: String,
    ): String {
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
        val entry =
            mapper.createObjectNode().apply {
                put("path", path)
                put("method", method)
                put("version", row.getValue("version").toInt())
                put("body_hash", row.getValue("body_hash"))
                put("pipeline", pipeline)
                put("pipeline_version", row.getValue("pipeline_version").toInt())
                put("timeout_seconds", row.getValue("timeout_seconds").toInt())
                put("description", row.getValue("description"))
                putArray("pins")
                    .addObject()
                    .put("family", "pipeline")
                    .put("key", pipeline)
                    .put("version", row.getValue("pipeline_version").toInt())
                    .put("id", pin.getValue("id"))
                    .put("body_hash", pin.getValue("body_hash"))
            }
        return mapper.writeValueAsString(entry).removeSuffix("}")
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

    private fun outcomesOf(row: Map<*, *>): List<List<Any?>> =
        (row["outcomes"] as List<*>).map { it as Map<*, *> }.map { listOf(it["version"], it["outcome"]) }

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
                "SELECT coalesce(string_agg(coalesce(details_json->>'endpoints', '<absent>'), ',' ORDER BY timestamp), '') " +
                    "FROM audit_log WHERE event = 'auth.promotion.accepted' AND details_json->>'run_id' = '$runId'",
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

    /** The answer to the step [sent] that the sender's answer rule accepts: its counts, one `added` row per entry. */
    private fun standInReply(sent: com.fasterxml.jackson.databind.JsonNode): String {
        val data = mapper.createObjectNode()
        data.put("workspace", WORKSPACE)
        data.put("source_env", "dev")
        ARMS.forEach { arm -> data.put(arm, sent.path(arm).size()) }
        data.put("endpoints", sent.path("endpoints").size())
        val objects = data.putArray("objects")
        sent.path("endpoints").groupBy { routeKeyOf(it) }.forEach { (id, entries) ->
            val row = objects.addObject()
            row.put("family", "api_endpoint")
            row.put("id", id)
            row.put("object_created", true)
            row.put("serving_version", entries.maxOf { it.path("version").asInt() })
            val outcomes = row.putArray("outcomes")
            entries.forEach { outcomes.addObject().put("version", it.path("version").asInt()).put("outcome", "added") }
            data.put("callable_keys", 0)
            data.put("bound_nodes", 0)
        }
        FAMILY_WORDS.forEach { (arm, family) ->
            sent.path(arm).groupBy { it.path("id").asText() }.forEach { (id, entries) ->
                val row = objects.addObject()
                row.put("family", family)
                row.put("id", id)
                row.put("object_created", true)
                row.putNull("serving_version")
                val outcomes = row.putArray("outcomes")
                entries.forEach { outcomes.addObject().put("version", it.path("version").asInt()).put("outcome", "added") }
            }
        }
        return """{"schema_version":1,"correlation_id":"stand-in","data":${mapper.writeValueAsString(data)}}"""
    }

    /** An API entry's route key: its path for a GET, `METHOD path` otherwise. */
    private fun routeKeyOf(entry: com.fasterxml.jackson.databind.JsonNode): String {
        val method = entry.path("method").asText()
        val path = entry.path("path").asText()
        return if (method == "GET") path else "$method $path"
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
    ) {
        val childVersion = artifactVersion(devJdbc, "pipelines", CHILD)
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
             "sources": [
               {"name": "src0", "pipeline": {"name": "$CHILD", "version": $childVersion}, "parameters": {}}
             ],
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
        val node = mapper.readTree(row["body"]) as com.fasterxml.jackson.databind.node.ObjectNode
        node.put("id", row["id"])
        node.put("version", checkNotNull(row["version"]).toInt())
        node.put("body_hash", row["hash"])
        node.set<com.fasterxml.jackson.databind.JsonNode>("pins", mapper.readTree(pins))
        return mapper.writeValueAsString(node)
    }

    /** The `pins` row of a template release, written from dev's stored row: key and id are the template's name. */
    private fun templatePin(
        name: String,
        version: Int = 1,
    ): String {
        val hash =
            devJdbc.scalar(
                "SELECT v.body_hash FROM template_versions v JOIN templates t ON t.id = v.template_id" +
                    " WHERE t.name = '$name' AND v.version = $version",
            )
        return """{"family":"template","key":"$name","version":$version,"id":"$name","body_hash":"$hash"}"""
    }

    /**
     * A valid level-1 step written by hand (#523 §H): every arm written, a canonical `run_id`, the entries in [arm]
     * only; [workspace] the one it names.
     */
    private fun stepBody(
        arm: String,
        entries: List<String>,
        workspace: String = WORKSPACE,
        runId: String = UUID.randomUUID().toString(),
    ): String {
        val arms = listOf("templates", "parameter_sets", "pipelines", "endpoints", "visualizations", "dashboards")
        require(arm in arms) { "not an arm: $arm" }
        val written = arms.joinToString(",") { a -> "\"$a\":[" + (if (a == arm) entries.joinToString(",") else "") + "]" }
        return """{"source_env":"dev","key_fingerprint":"none","workspace":"$workspace","run_id":"$runId",$written,"lake_references":[]}"""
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
                """
                INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin)
                VALUES ('$ADMIN_USER_ID', 'e2e-promotion@datapipelines.test', 'E2E Promotion', 'test', 'e2e-promo-sub', TRUE, TRUE)
                ON CONFLICT (id) DO NOTHING
                """.trimIndent(),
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
        private const val HTTP_OK = 200

        /** The arms of a step body, in the wire's order. */
        private val STEP_ARMS = listOf("templates", "parameter_sets", "pipelines", "visualizations", "dashboards", "endpoints")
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
        private const val REASON_IDENTITY_MISSING = "identity_missing"
        private const val REASON_VERSION_MISSING = "version_missing"
        private const val REASON_OBJECTS_NOT_TIED = "objects_not_tied"
        private const val BODY_CLUE_CHARS = 600

        /** A step's five level-1 arms, in the wire's order (`endpoints` is level 2's sixth, named where a case reads it). */
        private val ARMS = listOf("templates", "parameter_sets", "pipelines", "visualizations", "dashboards")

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
        val postgresDev: PostgreSQLContainer<*> =
            PostgreSQLContainer("postgres:16-alpine").withDatabaseName("dp_dev").withUsername("dp").withPassword("dp")

        @Container
        @JvmStatic
        val postgresUat: PostgreSQLContainer<*> =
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

        private fun boot(
            postgres: PostgreSQLContainer<*>,
            redis: GenericContainer<*>,
            name: String,
            authoring: Boolean,
            extra: Array<String>,
        ): ConfigurableApplicationContext =
            SpringApplicationBuilder(DatapipelinesApplication::class.java)
                .run(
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

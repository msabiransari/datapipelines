package co.datapipelines.integration

import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.integration.E2eSession.asSession
import co.datapipelines.integration.PromotionChainFixtures.Companion.WORKSPACE
import co.datapipelines.integration.PromotionChainFixtures.Companion.portOf
import co.datapipelines.integration.PromotionChainFixtures.Family
import co.datapipelines.integration.PromotionChainFixtures.Jdbc
import co.datapipelines.integration.PromotionChainFixtures.Plan
import co.datapipelines.integration.PromotionChainFixtures.Refused
import co.datapipelines.integration.PromotionChainFixtures.Row
import co.datapipelines.integration.PromotionChainFixtures.Sender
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
import org.junit.jupiter.api.assertAll
import org.junit.jupiter.api.io.TempDir
import org.springframework.context.ConfigurableApplicationContext
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.security.SecureRandom
import java.sql.DriverManager
import java.util.Base64
import java.util.UUID

/**
 * The promotion CHAIN, end to end (#1152): `dev` → `uat` → `prod`, where the middle server is a
 * receiver with authoring OFF that sends onward to its own one configured target.
 *
 * ## The rule this proves
 * The sender is never required to author (owner, 2026-11-28; the promotion-tree-walk record's D6):
 * only the RECEIVER's authoring is restricted (`docs/versioning.md` §10.1, "Receivers never
 * author"). A chain is each server configured with the next as its one target (D7). Every test
 * before this one sent from a server with authoring ON; here `uat` receives from `dev` and sends to
 * `prod` with `datapipelines.deployment.authoring-enabled=false`.
 *
 * ## Three deployments, three databases
 * `prod` (authoring off, its own server key), `uat` (authoring off, its own server key AND a target
 * = prod with prod's key), `dev` (authoring on, target = uat with uat's key), each on its own
 * Postgres and Redis, all in this JVM. The two server keys are DIFFERENT values generated at run
 * time and never written anywhere. What landed is asserted against the RECEIVER's database, never
 * the sender's report.
 *
 * ## Promotion as it is at #1152's base
 * One batch per press, the closure walk, API entries over the pushed pipelines, key names on the
 * wire. The later promotion lanes (#523, #879, #1153 and their siblings) change that, and each
 * assertion they must tighten says so where it is made.
 *
 * Helpers are COPIED from `PromotionTwoDeploymentE2eTest` into [PromotionChainFixtures] (see its KDoc).
 */
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
@Suppress("LargeClass") // one chain of three booted deployments, its Orders in sequence; a split re-boots all three per part
class PromotionChainE2eTest {
    private val mapper = ObjectMapper()

    @TempDir
    private lateinit var lakeFiles: Path

    private fun assertEquals(
        expected: Any?,
        actual: Any?,
        clue: String = "",
    ) = withClue(clue) { actual shouldBe expected }

    // ------------------------------------------------------------------ the chain is wired

    @Test
    @Order(1)
    fun `uat and prod answer their inventories as receivers - authoring off, each behind its own key`() {
        val uatInventory = inventoryOn(portUat, UAT_KEY)
        val prodInventory = inventoryOn(portProd, PROD_KEY)
        assertAll(
            { assertEquals(200, uatInventory.statusCode(), "uat's inventory with uat's key") },
            { assertEquals("uat", field(uatInventory, "deployment"), "uat's deployment label") },
            { assertEquals("false", field(uatInventory, "authoring_enabled"), "uat does not author") },
            { assertEquals(200, prodInventory.statusCode(), "prod's inventory with prod's key") },
            { assertEquals("false", field(prodInventory, "authoring_enabled"), "prod does not author") },
            // Two keys, not one shared secret: uat's key opens nothing on prod.
            { assertEquals(401, inventoryOn(portProd, UAT_KEY).statusCode(), "uat's key on prod") },
        )
    }

    // ------------------------------------------------------------------ A.1: dev → uat

    @Test
    @Order(10)
    fun `dev promotes the whole tree to uat - every listed row selected, one step at a time`() {
        seedDev()

        val plan = dev().plan()
        assertEquals(listOf(LEAF_TEMPLATE, LIB_TEMPLATE), plan.templates.map { it.name }, "dev lists both templates")
        assertEquals(listOf(CHILD, PARENT), plan.pipelines.map { it.name }, "dev lists both pipelines")
        assertEquals(listOf(SET), plan.parameterSets.map { it.name }, "dev lists the set")
        assertEquals(listOf(VIZ), plan.visualizations.map { it.name }, "dev lists the visualization")
        assertEquals(listOf(DASH), plan.dashboards.map { it.name }, "dev lists the dashboard")
        assertEquals(listOf(Row(API_PATH, 1, 0)), plan.endpoints, "dev lists the API, absent on uat (level 2)")

        // The pipeline hop selects every row but the API: an API never travels with its pipeline (O10); it is pressed by
        // itself once every pipeline hop of this class is done (Orders 60 and 61).
        val (tree, pushes) = pressRecorded(relayToUat, uatJdbc) { promoteOrExplain(dev(), plan.copy(endpoints = emptyList())) }

        assertAll(
            { assertEquals(WHOLE_TREE, releasesByFamily(tree), "dev → uat: every release of the tree, in its steps") },
            { assertEquals(appliedSteps(tree).size, pushes.size, "one recorded push per applied step") },
        )
        assertSameAsDev(uatJdbc, "uat")
    }

    // ------------------------------------------------------------------ B + A.2: the middle server's page

    @Test
    @Order(20)
    fun `the middle server's page lists what uat received and prod lacks - every row absent on prod`() {
        val plan = uat().plan()

        assertAll(
            { assertEquals("prod", plan.targetDeployment, "uat's one configured target") },
            { assertEquals(false, plan.targetAuthoringEnabled, "the target is a receiver") },
            { assertEquals(listOf(row(LEAF_TEMPLATE), row(LIB_TEMPLATE)), plan.templates, "templates, absent on prod") },
            { assertEquals(listOf(row(CHILD), row(PARENT)), plan.pipelines, "pipelines, absent on prod") },
            { assertEquals(listOf(row(SET)), plan.parameterSets, "the set, absent on prod") },
            { assertEquals(listOf(row(VIZ)), plan.visualizations, "the visualization, absent on prod") },
            { assertEquals(listOf(row(DASH)), plan.dashboards, "the dashboard, absent on prod") },
        )
    }

    // ------------------------------------------------------------------ A.2 + A.3: uat → prod

    @Test
    @Order(21)
    fun `uat, authoring off, promotes onward to prod - prod holds dev's versions and hashes`() {
        val (tree, pushes) = pressRecorded(relayToProd, prodJdbc) { promoteOrExplain(uat(), uat().plan()) }

        assertEquals(WHOLE_TREE, releasesByFamily(tree), "uat → prod: every release of the tree, in its steps")
        // A.3 — prod's own database, not the sender's report.
        assertSameAsDev(prodJdbc, "prod")
        val operationId = tree["operation_id"] as String
        val audit =
            prodJdbc.row(
                "SELECT count(*)::text AS rows, count(*) FILTER (WHERE details_json->>'source_env' = 'uat')::text AS from_uat," +
                    " coalesce(bool_or(details_json::text LIKE '%' || '$PROD_KEY' || '%'), false)::text AS leaked FROM audit_log" +
                    " WHERE event = 'auth.promotion.accepted' AND details_json->>'operation_id' = '$operationId'",
            )
        assertAll(
            { assertEquals(pushes.size.toString(), audit["rows"], "prod's accepted audit rows: one per step the relay recorded") },
            { assertEquals(audit["rows"], audit["from_uat"], "every one names uat as source_env") },
            { assertEquals("false", audit["leaked"], "no audit row carries the credential") },
            {
                assertEquals(
                    "system",
                    createdByProvider(prodJdbc, PARENT),
                    "a row received through the configured key is the System actor's",
                )
            },
        )
    }

    @Test
    @Order(22)
    fun `once prod holds everything, the middle server's page is empty`() {
        val plan = uat().plan()
        assertEquals(true, plan.isEmpty, "uat's plan toward prod after the second hop: $plan")
    }

    // ------------------------------------------------------------------ A.4: the second hop is not repeated

    @Test
    @Order(30)
    fun `promoting uat to prod again pushes nothing - the plan is empty and a forced root is not newer`() {
        assertEquals(true, uat().plan().isEmpty, "nothing should be promotable from uat")
        val mark = relayToProd.mark()
        assertEquals("pipeline.promotion.not_newer", refusalOf { uat().promote(pipelines = listOf(PARENT)) }, "a forced root")
        assertAll(
            { assertEquals(1, relayToProd.inventoryReads(mark), "the forced press read prod's inventory once (the floor)") },
            { assertEquals(0, relayToProd.pushes(mark).size, "and pushed nothing") },
        )
    }

    // ------------------------------------------------------------------ A.5 under R2a: one child moves, two hops, no switch

    @Test
    @Order(40)
    fun `a second CHILD version travels both hops alone - no receiver switches, both still serve 1`() {
        val childV1Hash = fixtures.hashOf(devJdbc, Family.PIPELINE, CHILD, 1)
        fixtures.bumpAndReleaseOn(portDev, devJdbc, CHILD, listOf(calculatorNode()))
        val devV2Hash = fixtures.hashOf(devJdbc, Family.PIPELINE, CHILD, 2)
        assertEquals(true, devV2Hash != childV1Hash, "version 2 of the CHILD has a changed body")
        assertEquals(1, pinnedChildVersion(devJdbc), "the PARENT still runs CHILD version 1")

        // dev → uat, root CHILD: version 2 lands on uat, uat's pointer still names 1 (D60).
        val uatBefore = snapshot(uatJdbc)
        val (_, first) = pressRecorded(relayToUat, uatJdbc) { promoteOrExplain(dev(), pipelines = listOf(CHILD)) }
        assertOnlyTheChildMoved(first, "dev → uat")
        assertOnlyTheChildLanded(uatJdbc, uatBefore, devV2Hash, "uat")

        // A6 (R2a): T is what the target STORES. uat serves 1 and stores 2; prod stores 1: uat lists exactly the CHILD.
        val listed = uat().plan()
        assertAll(
            { assertEquals(1, fixtures.currentVersion(uatJdbc, Family.PIPELINE, CHILD), "uat serves 1") },
            { assertEquals(2, fixtures.landedVersion(uatJdbc, Family.PIPELINE, CHILD), "uat stores 2") },
            { assertEquals(listOf(Row(CHILD, 2, 1)), listed.pipelines, "uat lists exactly the CHILD") },
            { assertEquals(true, listed.copy(pipelines = emptyList()).isEmpty, "and nothing else: $listed") },
        )

        // uat → prod, root CHILD, NO switch anywhere: ONE step whose one entry is version 2 with dev's hash.
        val prodBefore = snapshot(prodJdbc)
        val (_, second) = pressRecorded(relayToProd, prodJdbc) { promoteOrExplain(uat(), pipelines = listOf(CHILD)) }
        assertOnlyTheChildMoved(second, "uat → prod")
        val entries = mapper.readTree(second.single().body).path("entries").toList()
        assertAll(
            { assertEquals(listOf(2), entries.map { it.path("version").asInt() }, "uat → prod: one entry, version 2") },
            { assertEquals(listOf(devV2Hash), entries.map { it.path("body_hash").asText() }, "with dev's hash") },
        )
        assertOnlyTheChildLanded(prodJdbc, prodBefore, devV2Hash, "prod")
        assertEquals(1, fixtures.currentVersion(uatJdbc, Family.PIPELINE, CHILD), "uat's pointer still names 1 after both hops")
    }

    // ------------------------------------------------------------------ A6: the record's row, sentence by sentence

    /**
     * A6's first sentence, literally: `SKIP` moves two releases together past a server that serves an older one. After
     * the first two hops uat and prod store 1 and 2 and SERVE 2 (a new object ends serving the highest release of its
     * step). dev then holds RELEASED 3 and 5 and a DISCARDED 4 (A2's fixture, by the supported verbs). Each hop sends ONE
     * step whose entries are 3 then 5, and nothing switches anywhere.
     */
    @Test
    @Order(50)
    fun `A6 - releases 3 and 5 travel as one step past servers that serve 2, and nobody switches`() {
        fixtures.createReleasedPipelineOn(portDev, SKIP, listOf(calculatorNode()))
        fixtures.bumpAndReleaseOn(portDev, devJdbc, SKIP, listOf(calculatorNode()))
        pressRecorded(relayToUat, uatJdbc) { promoteOrExplain(dev(), pipelines = listOf(SKIP)) }
        pressRecorded(relayToProd, prodJdbc) { promoteOrExplain(uat(), pipelines = listOf(SKIP)) }
        listOf(uatJdbc to "uat", prodJdbc to "prod").forEach { (jdbc, label) ->
            assertAll(
                { assertEquals(listOf(1, 2), storedVersions(jdbc, SKIP), "$label stores 1 and 2") },
                { assertEquals(2, fixtures.currentVersion(jdbc, Family.PIPELINE, SKIP), "$label serves 2") },
            )
        }

        // A2's fixture: RELEASED 3, 4 and 5, then 4 discarded (no release pins it, so the discard is allowed).
        repeat(3) { fixtures.bumpAndReleaseOn(portDev, devJdbc, SKIP, listOf(calculatorNode())) }
        fixtures.discardOn(portDev, devJdbc, SKIP, 4)
        assertEquals("1:RELEASED,2:RELEASED,3:RELEASED,4:DISCARDED,5:RELEASED", statuses(devJdbc, SKIP), "dev's fixture")

        val uatPointer = pointerRow(uatJdbc, SKIP)
        val (_, toUat) = pressRecorded(relayToUat, uatJdbc) { promoteOrExplain(dev(), pipelines = listOf(SKIP)) }
        assertAll(
            { assertEquals(1, toUat.size, "dev → uat: ONE step") },
            { assertEquals(listOf(3, 5), entryVersions(toUat.single()), "its entries are 3 then 5") },
            { assertEquals(listOf(1, 2, 3, 5), storedVersions(uatJdbc, SKIP), "uat stores 1, 2, 3 and 5") },
            { assertEquals(uatPointer, pointerRow(uatJdbc, SKIP), "uat still serves 2: its pointer row byte-equal") },
        )

        val listed = uat().plan()
        assertEquals(listOf(Row(SKIP, 5, 2)), listed.pipelines.filter { it.name == SKIP }, "uat lists SKIP: N 5 above prod's T 2")
        val (_, toProd) = pressRecorded(relayToProd, prodJdbc) { promoteOrExplain(uat(), pipelines = listOf(SKIP)) }
        val entries = mapper.readTree(toProd.single().body).path("entries").toList()
        assertAll(
            { assertEquals(1, toProd.size, "uat → prod: ONE step") },
            { assertEquals(listOf(3, 5), entries.map { it.path("version").asInt() }, "its entries are 3 then 5") },
            {
                assertEquals(
                    listOf(fixtures.hashOf(devJdbc, Family.PIPELINE, SKIP, 3), fixtures.hashOf(devJdbc, Family.PIPELINE, SKIP, 5)),
                    entries.map { it.path("body_hash").asText() },
                    "with dev's hashes",
                )
            },
            { assertEquals(listOf(1, 2, 3, 5), storedVersions(prodJdbc, SKIP), "prod stores 1, 2, 3 and 5") },
            { assertEquals(2, fixtures.currentVersion(prodJdbc, Family.PIPELINE, SKIP), "prod serves 2") },
            { assertEquals(uatPointer, pointerRow(uatJdbc, SKIP), "uat's pointer still names 2") },
        )
    }

    /**
     * A6 (i): equal content at a higher number is listed. The product does not release an unchanged body (a draft
     * write of the served body is a no-op, `PipelineService.update`), so CHILD 3 with version 2's content is seeded on
     * dev by a REPOSITORY FIXTURE — one row copied from version 2, RELEASED, and dev's pointer moved to it. dev lists the
     * CHILD (N 3, T 2); it travels to uat; uat lists it; it travels to prod: the same hash at 2 and 3 on prod.
     */
    @Test
    @Order(51)
    fun `A6 (i) - a release with the content of the one before is listed and travels both hops`() {
        devJdbc.execute(
            "INSERT INTO pipeline_versions (pipeline_id, version, body_json, body_hash, status, created_by, released_by, released_at)" +
                " SELECT pipeline_id, 3, body_json, body_hash, 'RELEASED', created_by, created_by, NOW() FROM pipeline_versions" +
                " WHERE pipeline_id = (SELECT id FROM pipelines WHERE name = '$CHILD') AND version = 2",
        )
        devJdbc.execute("UPDATE pipelines SET current_version = 3 WHERE name = '$CHILD'")
        val hash = fixtures.hashOf(devJdbc, Family.PIPELINE, CHILD, 2)
        assertEquals(hash, fixtures.hashOf(devJdbc, Family.PIPELINE, CHILD, 3), "setup: dev's 3 has 2's content")

        assertEquals(listOf(Row(CHILD, 3, 2)), dev().plan().pipelines.filter { it.name == CHILD }, "dev lists the CHILD")
        pressRecorded(relayToUat, uatJdbc) { promoteOrExplain(dev(), pipelines = listOf(CHILD)) }
        assertEquals(listOf(Row(CHILD, 3, 2)), uat().plan().pipelines.filter { it.name == CHILD }, "uat lists the CHILD")
        pressRecorded(relayToProd, prodJdbc) { promoteOrExplain(uat(), pipelines = listOf(CHILD)) }
        assertAll(
            { assertEquals(hash, fixtures.hashOf(prodJdbc, Family.PIPELINE, CHILD, 2), "prod's 2") },
            { assertEquals(hash, fixtures.hashOf(prodJdbc, Family.PIPELINE, CHILD, 3), "prod's 3: the same hash") },
        )
    }

    /**
     * A6 (ii): on dev a pipeline whose pointer is parked on a DRAFT (by the supported verbs: released 1, a draft 2,
     * then 1 discarded — the pointer falls to the draft) is not a row of dev's listing, and an administrator ticking it
     * gets `not_released` with zero pushes (the floor: exactly one inventory read).
     */
    @Test
    @Order(52)
    fun `A6 (ii) - a pipeline whose pointer is parked on a draft is not listed and ticking it is not_released`() {
        fixtures.createReleasedPipelineOn(portDev, PARKED, listOf(calculatorNode()))
        fixtures.draftOn(portDev, devJdbc, PARKED, listOf(calculatorNode()))
        fixtures.discardOn(portDev, devJdbc, PARKED, 1)
        val pointer =
            devJdbc.scalar(
                "SELECT v.status FROM pipeline_versions v JOIN pipelines p ON p.id = v.pipeline_id" +
                    " WHERE p.name = '$PARKED' AND v.version = p.current_version",
            )
        assertEquals("DRAFT", pointer, "setup: dev's pointer names the draft")

        val listed = dev().plan().pipelines.map { it.name }
        val mark = relayToUat.mark()
        val code = refusalOf { dev().promote(pipelines = listOf(PARKED)) }
        println(
            "event=promotion.chain.a6_ii listed=${PARKED in listed} code=$code reads=${relayToUat.inventoryReads(
                mark,
            )} pushes=${relayToUat.pushes(mark).size}",
        )
        assertAll(
            { assertEquals(false, PARKED in listed, "not a row of dev's listing: $listed") },
            { assertEquals("pipeline.promotion.not_released", code, "ticked as an administrator") },
            { assertEquals(1, relayToUat.inventoryReads(mark), "the press reached uat: one inventory read") },
            { assertEquals(0, relayToUat.pushes(mark).size, "zero pushes") },
        )
    }

    /**
     * A6 (iii), R2a as the owner ruled on 2026-11-29: a source object without a pointer is not listed. `SEEDED` is
     * released twice on dev and never pressed (uat stores nothing of it, T = 0). The control first: it IS a row. Then
     * the fixture clears its pointer with ONE statement — no route leaves that state — inside a `try` whose `finally`
     * puts the pointer back to 2 and reads it back. The preconditions are read back, the listing no longer holds it, and
     * an administrator's press is `not_released` with exactly one inventory read and no push.
     */
    @Test
    @Order(53)
    fun `A6 (iii) - an object without a pointer on the source is not listed and ticking it is not_released`() {
        fixtures.createReleasedPipelineOn(portDev, SEEDED, listOf(calculatorNode()))
        fixtures.bumpAndReleaseOn(portDev, devJdbc, SEEDED, listOf(calculatorNode()))
        val id = devJdbc.scalar("SELECT id::text FROM pipelines WHERE name = '$SEEDED'")

        val control = dev().plan().pipelines.filter { it.name == SEEDED }
        assertEquals(listOf(Row(SEEDED, 2, 0)), control, "the control: a row of dev's real listing, N 2 above T 0")

        val uatBefore = uatRowsOf(id)
        try {
            devJdbc.execute("UPDATE pipelines SET current_version = NULL WHERE id = '$id'")
            val readBack =
                devJdbc.row(
                    "SELECT (SELECT count(*) FROM pipeline_versions WHERE pipeline_id = '$id' AND status = 'RELEASED')::text AS released," +
                        " (SELECT (current_version IS NULL)::text FROM pipelines WHERE id = '$id') AS cleared",
                )
            val onUat =
                mapper
                    .readTree(inventoryOn(portUat, UAT_KEY).body())
                    .path("data")
                    .path("families")
                    .path("pipeline")
                    .path("stored_releases")
                    .count { it.path("identity").firstOrNull()?.asText() == id }
            val listed = dev().plan().pipelines.map { it.name }
            val mark = relayToUat.mark()
            val code = outcomeOf { dev().promote(pipelines = listOf(SEEDED)) }
            val reads = relayToUat.inventoryReads(mark)
            val pushes = relayToUat.pushes(mark).size
            println(
                "event=promotion.chain.a6_iii control=$control released=${readBack["released"]} cleared=${readBack["cleared"]} " +
                    "on_uat=$onUat listed=${SEEDED in listed} code=$code reads=$reads pushes=$pushes",
            )
            assertAll(
                { assertEquals("2", readBack["released"], "dev still holds both RELEASED rows") },
                { assertEquals("true", readBack["cleared"], "its pointer is cleared") },
                { assertEquals(0, onUat, "uat's inventory has no row of its id: T is 0") },
                { assertEquals(false, SEEDED in listed, "dev's real listing no longer holds it") },
                { assertEquals("pipeline.promotion.not_released", code, "ticked as an administrator") },
                { assertEquals(1, reads, "exactly one inventory read: the press reached uat") },
                { assertEquals(0, pushes, "zero pushes") },
                { assertEquals(uatBefore, uatRowsOf(id), "uat's tables for its id: empty before and after") },
            )
        } finally {
            devJdbc.execute("UPDATE pipelines SET current_version = 2 WHERE id = '$id'")
            assertEquals(2, fixtures.currentVersion(devJdbc, Family.PIPELINE, SEEDED), "the pointer is back on 2")
        }
    }

    // ------------------------------------------------------------------ the API, by its own presses (level 2)

    /**
     * #1291 A4 — after every internal pipeline hop kept the omission, dev lists the API and promotes it to uat by
     * itself: ONE step, of family `api_endpoint` with `stage_required = true`, at the dev → uat relay. uat stores dev's
     * version and hash ONLY in `promotion_staged_version` (not in `published_endpoints`) and reports it staged in its inventory.
     */
    @Test
    @Order(60)
    fun `the API travels to uat by its own step - lands staged with dev's numbers, hashes and pins, not in published_endpoints`() {
        val listed = dev().plan().endpoints
        val mark = relayToUat.mark()
        val tree = explained { dev().promote(endpoints = listOf(API_PATH)) }
        val pushes = relayToUat.pushes(mark)
        val uatInv = mapper.readTree(inventoryOn(portUat, UAT_KEY).body()).path("data")
        val uatStagedInv =
            uatInv
                .path("families")
                .path("api_endpoint")
                .path("stored_releases")
                .filter { it.path("identity").map { c -> c.asText() } == listOf(API_PATH, "GET") }
        assertAll(
            { assertEquals(listOf(Row(API_PATH, 1, 0)), listed, "dev lists the API, absent on uat") },
            { assertEquals("completed", tree["state"], "the run completed: $tree") },
            { assertEquals(listOf("api_endpoint"), familiesOf(tree), "ONE step, the API's") },
            { assertEquals(1, pushes.size, "ONE push at the dev → uat relay") },
            { assertEquals("api_endpoint", mapper.readTree(pushes.single().body).path("family").asText(), "family on wire") },
            { assertEquals(1, mapper.readTree(pushes.single().body).path("entries").size(), "the push carries the API") },
            { assertEquals(true, mapper.readTree(pushes.single().body).path("stage_required").asBoolean(), "exposed family stages") },
            { assertEquals("", apiVersionRows(uatJdbc), "uat does not install the staged route into published_endpoints") },
            { assertEquals(apiVersionRows(devJdbc), stagedApiVersionRows(uatJdbc), "uat stages dev's numbers and hashes") },
            { assertEquals(devPinOf(1), stagedApiPin(uatJdbc, 1), "uat's staged row pins what dev's row pins") },
            { assertEquals(listOf("staged"), uatStagedInv.map { it.path("visibility").asText() }, "uat inventory reports staged") },
        )
    }

    /**
     * #1291 A4 — uat (with authoring off and zero activation) lists the staged API (N above prod's T) and promotes it
     * onward by itself: ONE step at the uat → prod relay. prod stores dev's numbers, hashes and pins in
     * `promotion_staged_version` alone, and prod's accepted audit row names `uat`, `api_endpoint`, and `staged = 1`.
     */
    @Test
    @Order(61)
    fun `uat promotes the staged API onward without activating - prod stages dev's numbers and hashes, its audit names uat`() {
        val listed = uat().plan().endpoints
        val mark = relayToProd.mark()
        val tree = explained { uat().promote(endpoints = listOf(API_PATH)) }
        val pushes = relayToProd.pushes(mark)
        val audit =
            prodJdbc.row(
                "SELECT count(*)::text AS rows, string_agg(details_json->>'source_env', ',') AS source," +
                    " string_agg(details_json->>'family', ',') AS family," +
                    " string_agg(details_json->'counts'->>'staged', ',') AS staged FROM audit_log" +
                    " WHERE event = 'auth.promotion.accepted' AND details_json->>'operation_id' = '${tree["operation_id"]}'",
            )
        assertAll(
            { assertEquals(listOf(Row(API_PATH, 1, 0)), listed, "uat lists the staged API, absent on prod") },
            { assertEquals("completed", tree["state"], "the run completed: $tree") },
            { assertEquals(listOf("api_endpoint"), familiesOf(tree), "ONE step, the API's") },
            { assertEquals(1, pushes.size, "ONE push at the uat → prod relay") },
            { assertEquals("", apiVersionRows(prodJdbc), "prod does not install the staged route into published_endpoints") },
            { assertEquals(apiVersionRows(devJdbc), stagedApiVersionRows(prodJdbc), "prod stages dev's numbers and hashes") },
            { assertEquals(devPinOf(1), stagedApiPin(prodJdbc, 1), "prod's staged row pins what dev's row pins") },
            { assertEquals("", apiVersionRows(uatJdbc), "uat still never activated the staged route") },
            { assertEquals("1", audit["rows"], "one accepted audit row on prod for the step") },
            { assertEquals("uat", audit["source"], "it names uat") },
            { assertEquals("api_endpoint", audit["family"], "and the family api_endpoint") },
            { assertEquals("1", audit["staged"], "and records 1 staged version") },
        )
    }

    /**
     * #1291 A4 — even with a local key bound ON PROD to the staged route, calling it is refused with opaque 404
     * `endpoint.not_found` and no `Allow` header. Separately, a route that already has a previously eligible version on
     * prod continues serving that eligible version after a newer version arrives staged.
     */
    @Test
    @Order(62)
    fun `a staged route is refused even with a local binding while a previously eligible route continues serving`() {
        val eligiblePath = "/promo/v1/eligible"
        val (devEligibleId, devV1Hash) = seedPreviouslyEligibleProdRoute(eligiblePath)
        val prefixKey = fixtures.mintEndpointKeyOn(portProd, "promo-chain-prod-prefix-caller", bindings = listOf("/promo/v1"))

        assertStagedRouteRefusedOpaque(prefixKey)
        assertEligibleRouteServes(prefixKey, eligiblePath, "previously eligible v1 serves on prod")

        val devV2Hash = bumpAndReleaseDevRoute(devEligibleId, devV1Hash)
        explained { dev().promote(endpoints = listOf(eligiblePath)) }
        explained { uat().promote(endpoints = listOf(eligiblePath)) }

        assertEligibleRouteServes(prefixKey, eligiblePath, "previously eligible v1 continues serving after v2 stages")
        assertAll(
            { assertEquals(1, fixtures.currentVersion(prodJdbc, Family.API, eligiblePath), "prod pointer still serves v1") },
            {
                assertEquals(
                    "2:$devV2Hash",
                    stagedApiVersionRows(prodJdbc, eligiblePath),
                    "v2 landed staged in promotion_staged_version on prod",
                )
            },
        )
    }

    @Test
    @Order(70)
    fun `A1i a staged pipeline sent onward without lake positions lands staged and reports no comparison`() {
        val pipeline = "test/staged_lake_present"
        val route = "/promo/v1/staged-lake-present"
        stageLakeOnMiddle(pipeline, route, "staged_lake_present", registerOnProd = true)
        val mark = relayToProd.mark()

        pressLakeRoute(portUat, route, "ok=promoted")

        val push = lakePipelinePush(mark)
        val request = mapper.readTree(push.body)
        request.path("lake_references") shouldBe mapper.createArrayNode()
        val warnings = mapper.readTree(push.answer).path("data").path("lake_warnings")
        warnings.path("compared").asText() shouldBe "false"
        warnings.path("total").asInt(-1) shouldBe 0
        warnings.path("rows") shouldBe mapper.createArrayNode()
        val audit = mapper.readTree(prodJdbc.scalar("SELECT details_json ${lakeStepAudit(request)}"))
        audit.path("lake_compared").asText() shouldBe "false"
        audit.path("lake_warnings").asInt(-1) shouldBe 0
        assertStagedLakeOnly(prodJdbc, pipeline)
    }

    @Test
    @Order(71)
    fun `A1j a staged pipeline sent onward still needs the destination lake table`() {
        val pipeline = "test/staged_lake_missing"
        val route = "/promo/v1/staged-lake-missing"
        stageLakeOnMiddle(pipeline, route, "staged_lake_missing", registerOnProd = false)
        val mark = relayToProd.mark()

        pressLakeRoute(portUat, route, "error=stopped")

        val push = lakePipelinePush(mark)
        val request = mapper.readTree(push.body)
        val error = mapper.readTree(push.answer).path("error")
        push.status shouldBe 409
        error.path("code").asText() shouldBe "pipeline.promotion.lake_table_unavailable"
        error
            .path("details")
            .path("unavailable")
            .single()
            .path("table")
            .asText() shouldBe "events"
        val operation = UUID.fromString(request.path("operation_id").asText())
        val step = request.path("step_id").asInt()
        val committedDependency = relayToProd.pushes(mark).first()
        mapper
            .readTree(committedDependency.answer)
            .path("data")
            .path("step_id")
            .asInt() shouldBe step - 1
        prodJdbc.scalar("SELECT next_expected_step FROM promotion_receive WHERE operation_id = '$operation'") shouldBe step.toString()
        prodJdbc.scalar("SELECT count(*) FROM promotion_receipt WHERE operation_id = '$operation' AND step_id = $step") shouldBe "0"
        prodJdbc.scalar("SELECT count(*) ${lakeStepAudit(request)}") shouldBe "0"
        prodJdbc.scalar("SELECT count(*) FROM promotion_staged_version WHERE logical_name = '$pipeline'") shouldBe "0"
        fixtures.versionRows(prodJdbc, Family.PIPELINE, pipeline) shouldBe 0
    }

    private fun stageLakeOnMiddle(
        pipeline: String,
        route: String,
        datasource: String,
        registerOnProd: Boolean,
    ) {
        val events = lakeFiles.resolve("events.parquet")
        DriverManager.getConnection("jdbc:duckdb:").use { connection ->
            connection.createStatement().use { it.execute("COPY (SELECT 1 AS id) TO '$events' (FORMAT PARQUET)") }
        }
        listOf(portDev, portUat, portProd).forEach { port ->
            postLakeFixture(
                port,
                "/api/v1/datasources",
                """{"name":"$datasource","display_name":"Chain lake","dialect":"LAKE",""" +
                    """"jdbc_url":"jdbc:duckdb::memory:","credential":{"kind":"none"}}""",
            )
            if (port != portProd || registerOnProd) {
                val namespace = if (port == portProd) "south" else "north"
                postLakeFixture(
                    port,
                    "/api/v1/datasources/$datasource/tables",
                    """{"namespace":["$namespace"],"name":"events","format":"parquet","location":"${events.toUri()}"}""",
                )
            }
        }
        val template = "$pipeline.sql"
        fixtures.createReleasedTemplateOn(portDev, template, "SELECT id FROM events", dialect = "LAKE")
        val node = readNode() + mapOf("source" to datasource, "template" to mapOf("id" to template, "version" to 1))
        fixtures.createReleasedPipelineOn(portDev, pipeline, listOf(node))
        fixtures.publishGetOn(portDev, route, pipeline, 1)
        pressLakeRoute(portDev, route, "ok=promoted")
        assertStagedLakeOnly(uatJdbc, pipeline)
    }

    private fun postLakeFixture(
        port: Int,
        path: String,
        json: String,
    ) {
        given()
            .port(port)
            .asSession(fixtures.session())
            .contentType(ContentType.JSON)
            .body(json)
            .post(path)
            .then()
            .statusCode(201)
    }

    private fun pressLakeRoute(
        port: Int,
        route: String,
        outcome: String,
    ) {
        val identity = LogicalObjectKey.of(route, "GET").encode()
        val response =
            given()
                .port(port)
                .asSession(fixtures.session())
                .redirects()
                .follow(false)
                .contentType(ContentType.URLENC)
                .formParam("selection", "api_endpoint|$identity")
                .formParam("submission_id", UUID.randomUUID().toString())
                .post("/promotion/promote")
        response.statusCode() shouldBe 302
        response.header("Location").substringAfter('?').substringBefore('&') shouldBe outcome
    }

    private fun lakePipelinePush(mark: Int): PromotionRecordingRelay.Exchange =
        relayToProd.pushes(mark).single { mapper.readTree(it.body).path("family").asText() == "pipeline" }

    private fun lakeStepAudit(request: JsonNode): String {
        val operation = UUID.fromString(request.path("operation_id").asText())
        val step = request.path("step_id").asInt()
        return "FROM audit_log WHERE event = 'auth.promotion.accepted' AND details_json->>'operation_id' = '$operation'" +
            " AND details_json->>'step_id' = '$step'"
    }

    private fun assertStagedLakeOnly(
        jdbc: Jdbc,
        pipeline: String,
    ) {
        val id = devJdbc.scalar("SELECT id::text FROM pipelines WHERE name = '$pipeline'")
        jdbc.scalar("SELECT count(*) FROM promotion_staged_version WHERE logical_name = '$pipeline' AND version = 1") shouldBe "1"
        jdbc.scalar("SELECT count(*) FROM pipeline_versions WHERE pipeline_id = '$id' AND version = 1") shouldBe "0"
        jdbc.scalar("SELECT count(*) FROM lake_reference_scans WHERE entity_id = '$id' AND version = 1") shouldBe "0"
        jdbc.scalar("SELECT count(*) FROM lake_table_references WHERE entity_id = '$id' AND version = 1") shouldBe "0"
    }

    private fun seedPreviouslyEligibleProdRoute(eligiblePath: String): Pair<String, String> {
        fixtures.publishGetOn(portDev, eligiblePath, PARENT, 1)
        val devEligibleId = devJdbc.scalar("SELECT id::text FROM published_endpoints WHERE path_pattern = '$eligiblePath'")
        val devV1Hash =
            devJdbc.scalar(
                "SELECT body_hash FROM published_endpoint_versions WHERE endpoint_id = '$devEligibleId' AND version = 1",
            )
        val prodParentId = prodJdbc.scalar("SELECT id::text FROM pipelines WHERE name = '$PARENT'")
        val prodWsId = prodJdbc.scalar("SELECT id::text FROM workspaces WHERE name = '$WORKSPACE'")
        val eligibleRowId =
            java.util.UUID
                .randomUUID()
                .toString()
        val adminId = PromotionChainFixtures.ADMIN_USER_ID
        prodJdbc.execute(
            "INSERT INTO published_endpoints " +
                "(id, workspace_id, path_pattern, method, pipeline_id, timeout_seconds, current_version, created_by)" +
                " VALUES ('$eligibleRowId', '$prodWsId', '$eligiblePath', 'GET', '$prodParentId', 30, NULL, '$adminId')",
        )
        prodJdbc.execute(
            "INSERT INTO published_endpoint_versions " +
                "(endpoint_id, version, pipeline_name, pipeline_version, timeout_seconds, description, " +
                "body_hash, status, created_by, released_by, released_at)" +
                " VALUES ('$eligibleRowId', 1, '$PARENT', 1, 30, '', '$devV1Hash', 'RELEASED', '$adminId', '$adminId', NOW())",
        )
        prodJdbc.execute("UPDATE published_endpoints SET current_version = 1 WHERE id = '$eligibleRowId'")
        prod!!
            .getBean(Class.forName("co.datapipelines.application.endpoints.EndpointRegistry"))
            .let { reg -> reg.javaClass.getMethod("invalidate").invoke(reg) }
        return devEligibleId to devV1Hash
    }

    private fun assertStagedRouteRefusedOpaque(prefixKey: String) {
        val stagedAnswer =
            httpClient.send(
                HttpRequest
                    .newBuilder(URI.create("http://localhost:$portProd/api$API_PATH"))
                    .header(API_KEY_HEADER, prefixKey)
                    .GET()
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
        assertAll(
            {
                assertEquals(
                    HTTP_NOT_FOUND,
                    stagedAnswer.statusCode(),
                    "staged API refuses with 404 even under local prefix binding: ${stagedAnswer.body()}",
                )
            },
            {
                assertEquals(
                    "endpoint.not_found",
                    mapper
                        .readTree(stagedAnswer.body())
                        .path("error")
                        .path("code")
                        .asText(),
                    "opaque endpoint.not_found",
                )
            },
            { assertEquals(true, stagedAnswer.headers().firstValue("Allow").isEmpty, "no Allow header on never-active staged route") },
        )
    }

    private fun assertEligibleRouteServes(
        prefixKey: String,
        eligiblePath: String,
        clue: String,
    ) {
        val call =
            httpClient.send(
                HttpRequest
                    .newBuilder(URI.create("http://localhost:$portProd/api$eligiblePath"))
                    .header(API_KEY_HEADER, prefixKey)
                    .GET()
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
        assertEquals(HTTP_OK, call.statusCode(), "$clue: ${call.body()}")
    }

    private fun bumpAndReleaseDevRoute(
        devEligibleId: String,
        devV1Hash: String,
    ): String {
        io.restassured.RestAssured
            .given()
            .port(portDev)
            .contentType(io.restassured.http.ContentType.JSON)
            .asSession(fixtures.session())
            .header("If-Match", devV1Hash)
            .body("""{"pipeline": "$CHILD", "pipeline_version": 1, "description": "v2 change"}""")
            .`when`()
            .put("/api/v1/endpoints/$devEligibleId/draft")
            .then()
            .statusCode(HTTP_OK)
        val devV2Hash =
            devJdbc.scalar(
                "SELECT body_hash FROM published_endpoint_versions WHERE endpoint_id = '$devEligibleId' AND version = 2",
            )
        io.restassured.RestAssured
            .given()
            .port(portDev)
            .asSession(fixtures.session())
            .header("If-Match", devV2Hash)
            .`when`()
            .post("/api/v1/endpoints/$devEligibleId/release")
            .then()
            .statusCode(HTTP_OK)
        return devV2Hash
    }

    /** The families of a run's applied steps, in order. */
    private fun familiesOf(tree: Map<String, Any?>): List<Any?> = (tree["applied"] as List<*>).map { (it as Map<*, *>)["family"] }

    /** The API's RELEASED version rows on [jdbc] as `version:hash`, by version. */
    private fun apiVersionRows(
        jdbc: Jdbc,
        path: String = API_PATH,
    ): String =
        jdbc.scalar(
            "SELECT coalesce(string_agg(v.version || ':' || v.body_hash, ',' ORDER BY v.version), '') " +
                "FROM published_endpoint_versions v JOIN published_endpoints e ON e.id = v.endpoint_id " +
                "WHERE e.path_pattern = '$path' AND e.method = 'GET' AND v.status = 'RELEASED'",
        )

    /** The API's STAGED version rows in `promotion_staged_version` on [jdbc] as `version:hash`, by version. */
    private fun stagedApiVersionRows(
        jdbc: Jdbc,
        path: String = API_PATH,
    ): String =
        jdbc.scalar(
            "SELECT coalesce(string_agg(version || ':' || body_hash, ',' ORDER BY version), '') " +
                "FROM promotion_staged_version WHERE family = 'api_endpoint' AND logical_name = '$path'",
        )

    /** The pipeline pin recorded on `promotion_staged_version` on [jdbc] for [version], as `name@number`. */
    private fun stagedApiPin(
        jdbc: Jdbc,
        version: Int,
    ): String {
        val pinsJson =
            jdbc.scalar(
                "SELECT pins_json::text FROM promotion_staged_version " +
                    "WHERE family = 'api_endpoint' AND logical_name = '$API_PATH' AND version = $version",
            )
        val pin = mapper.readTree(pinsJson).single()
        val pipelineId = pin.path("identity").single().asText()
        val pipelineName = jdbc.scalar("SELECT name FROM pipelines WHERE id = '$pipelineId'")
        return "$pipelineName@${pin.path("version").asInt()}"
    }

    /** The pin of dev's row [version] of the API, as `name@number`. */
    private fun devPinOf(version: Int): String =
        devJdbc.scalar(
            "SELECT v.pipeline_name || '@' || v.pipeline_version FROM published_endpoint_versions v " +
                "JOIN published_endpoints e ON e.id = v.endpoint_id " +
                "WHERE e.path_pattern = '$API_PATH' AND e.method = 'GET' AND v.version = $version",
        )

    // ------------------------------------------------------------------ assertions

    /**
     * One press through [relay] with the API omission asserted around it (O10, §H): no recorded push has an entry in
     * `endpoints`, the receiver's endpoint and binding tables are byte-equal to before, and [API_PATH] does not answer
     * on uat or prod (an unpublished path's answer: 404 `endpoint.not_found`). Answers the run tree and the pushes.
     * Every pipeline hop of this class runs before the API's own presses (Orders 60 and 61), so the path is unpublished
     * on both receivers in every window this reads.
     */
    private fun pressRecorded(
        relay: PromotionRecordingRelay,
        receiver: Jdbc,
        press: () -> Map<String, Any?>,
    ): Pair<Map<String, Any?>, List<PromotionRecordingRelay.Exchange>> {
        val before = endpointTables(receiver)
        val mark = relay.mark()
        val tree = press()
        val pushes = relay.pushes(mark)
        assertAll(
            { assertEquals("completed", tree["state"], "the run completed: $tree") },
            {
                assertEquals(
                    true,
                    pushes.all { it.status == HTTP_OK },
                    "every recorded step was answered 200: ${pushes.map { it.status }}",
                )
            },
            {
                assertEquals(
                    emptyList<String>(),
                    pushes.map { mapper.readTree(it.body).path("family").asText() }.filter { it == "api_endpoint" },
                    "no recorded step has family api_endpoint",
                )
            },
            { assertEquals(before, endpointTables(receiver), "the receiver's endpoint and binding tables are byte-equal to before") },
            { assertUnpublished(portUat, "uat") },
            { assertUnpublished(portProd, "prod") },
        )
        return tree to pushes
    }

    /** The API's path answers on [port] as a path nothing publishes: 404 `endpoint.not_found` (resolve first). */
    private fun assertUnpublished(
        port: Int,
        label: String,
    ) {
        val key = probeKeys.getOrPut(port) { fixtures.mintEndpointKeyOn(port, "promo-chain-probe") }
        val answer =
            httpClient.send(
                HttpRequest
                    .newBuilder(URI.create("http://localhost:$port/api$API_PATH"))
                    .header(API_KEY_HEADER, key)
                    .GET()
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
        assertEquals(HTTP_NOT_FOUND, answer.statusCode(), "the API's path on $label: ${answer.body()}")
        assertEquals(
            "endpoint.not_found",
            mapper
                .readTree(answer.body())
                .path("error")
                .path("code")
                .asText(),
            "its code on $label",
        )
    }

    /** A.3 — every family on [jdbc] at dev's version numbers and body hashes (the API does not travel: O10). */
    private fun assertSameAsDev(
        jdbc: Jdbc,
        label: String,
    ) {
        val objects =
            listOf(
                Family.TEMPLATE to LIB_TEMPLATE,
                Family.TEMPLATE to LEAF_TEMPLATE,
                Family.PARAMETER_SET to SET,
                Family.PIPELINE to CHILD,
                Family.PIPELINE to PARENT,
                Family.VISUALIZATION to VIZ,
                Family.DASHBOARD to DASH,
            )
        val sameVersionAndHash: List<() -> Unit> =
            objects.flatMap { (family, name) ->
                listOf<() -> Unit>(
                    {
                        assertEquals(
                            fixtures.currentVersion(devJdbc, family, name),
                            fixtures.currentVersion(jdbc, family, name),
                            "$family $name: version on $label",
                        )
                    },
                    {
                        assertEquals(
                            fixtures.currentHash(devJdbc, family, name),
                            fixtures.currentHash(jdbc, family, name),
                            "$family $name: body hash on $label",
                        )
                    },
                )
            }
        assertAll(*sameVersionAndHash.toTypedArray())
    }

    /** A.5 — read from the step's recorded ANSWER: the envelope v1 receipt counts when only the CHILD moves, its one `added` outcome. */
    private fun assertOnlyTheChildMoved(
        pushes: List<PromotionRecordingRelay.Exchange>,
        hop: String,
    ) {
        assertEquals(1, pushes.size, "$hop: one step")
        val data = mapper.readTree(pushes.single().answer).path("data")
        val counts = data.path("counts")
        val objects = data.path("objects").toList()
        assertAll(
            { assertEquals("pipeline", data.path("family").asText(), "$hop: family is pipeline") },
            { assertEquals(1, counts.path("objects").asInt(-1), "$hop: one object") },
            { assertEquals(1, counts.path("added").asInt(-1), "$hop: one added") },
            { assertEquals(0, counts.path("unchanged").asInt(-1), "$hop: zero unchanged") },
            { assertEquals(0, counts.path("staged").asInt(-1), "$hop: zero staged") },
            { assertEquals(1, objects.size, "$hop: one object row") },
            { assertEquals(false, objects.single().path("object_created").asBoolean(true), "$hop: the CHILD existed") },
            {
                assertEquals(
                    listOf(2 to "added"),
                    objects.single().path("outcomes").map { it.path("version").asInt() to it.path("result").asText() },
                    "$hop: one outcome, version 2 added",
                )
            },
        )
    }

    /** A.5 — on the receiver exactly ONE version row is new (the CHILD's 2, dev's hash) and no pointer moved. */
    private fun assertOnlyTheChildLanded(
        jdbc: Jdbc,
        before: Map<String, Int>,
        devHash: String,
        label: String,
    ) {
        val after = snapshot(jdbc)
        val expected = before + ("versions ${Family.PIPELINE} $CHILD" to before.getValue("versions ${Family.PIPELINE} $CHILD") + 1)
        assertAll(
            { assertEquals(2, fixtures.landedVersion(jdbc, Family.PIPELINE, CHILD), "CHILD version 2 landed on $label") },
            { assertEquals(devHash, fixtures.hashOf(jdbc, Family.PIPELINE, CHILD, 2), "with dev's hash on $label") },
            { assertEquals(1, fixtures.currentVersion(jdbc, Family.PIPELINE, CHILD), "$label's pointer still names 1 (D60)") },
            { assertEquals(expected, after, "$label: exactly one new version row, every other count unchanged") },
        )
    }

    /** Every object's version-row count — what A.5 compares around a push. */
    private fun snapshot(jdbc: Jdbc): Map<String, Int> =
        listOf(
            Family.TEMPLATE to LIB_TEMPLATE,
            Family.TEMPLATE to LEAF_TEMPLATE,
            Family.PARAMETER_SET to SET,
            Family.PIPELINE to CHILD,
            Family.PIPELINE to PARENT,
            Family.VISUALIZATION to VIZ,
            Family.DASHBOARD to DASH,
        ).associate { (family, name) -> "versions $family $name" to fixtures.versionRows(jdbc, family, name) }

    /** The receiver's `published_endpoints`, `published_endpoint_versions` and `endpoint_key_bindings`, every row as text. */
    private fun endpointTables(jdbc: Jdbc): String =
        listOf("published_endpoints", "published_endpoint_versions", "endpoint_key_bindings").joinToString("\n") { table ->
            "$table: " + jdbc.scalar("SELECT coalesce(string_agg(t::text, '|' ORDER BY t::text COLLATE \"C\"), '') FROM $table t")
        }

    /** The releases the run's applied steps carried, summed per family word. */
    private fun releasesByFamily(tree: Map<String, Any?>): Map<String, Int> =
        (tree["applied"] as List<*>)
            .map { it as Map<*, *> }
            .groupBy { it["family"] as String }
            .mapValues { (_, steps) ->
                steps.sumOf { step ->
                    (step["objects"] as List<*>).sumOf { ((it as Map<*, *>)["versions"] as List<*>).size }
                }
            }

    private fun appliedSteps(tree: Map<String, Any?>): List<*> = tree["applied"] as List<*>

    /** The `version` of each entry of a recorded pipeline step, in the step's order. */
    private fun entryVersions(push: PromotionRecordingRelay.Exchange): List<Int> =
        mapper.readTree(push.body).path("entries").map { it.path("version").asInt() }

    /** The RELEASED version numbers [name] holds on [jdbc], ascending. */
    private fun storedVersions(
        jdbc: Jdbc,
        name: String,
    ): List<Int> =
        jdbc
            .scalar(
                "SELECT coalesce(string_agg(v.version::text, ',' ORDER BY v.version), '') FROM pipeline_versions v" +
                    " JOIN pipelines p ON p.id = v.pipeline_id WHERE p.name = '$name' AND v.status = 'RELEASED'",
            ).split(',')
            .filter { it.isNotEmpty() }
            .map { it.toInt() }

    /** Every version of [name] on [jdbc] as `number:STATUS`, ascending. */
    private fun statuses(
        jdbc: Jdbc,
        name: String,
    ): String =
        jdbc.scalar(
            "SELECT string_agg(v.version || ':' || v.status, ',' ORDER BY v.version) FROM pipeline_versions v" +
                " JOIN pipelines p ON p.id = v.pipeline_id WHERE p.name = '$name'",
        )

    /** The pipeline's registry row as text: compared byte for byte around a press that must not switch it. */
    private fun pointerRow(
        jdbc: Jdbc,
        name: String,
    ): String = jdbc.scalar("SELECT p::text FROM pipelines p WHERE p.name = '$name'")

    /** uat's pipeline and version rows of the source id [id], as text (empty when uat stores nothing of it). */
    private fun uatRowsOf(id: String): String =
        uatJdbc.scalar(
            "SELECT coalesce((SELECT string_agg(p::text, '|') FROM pipelines p WHERE p.id = '$id'), '') || '/' ||" +
                " coalesce((SELECT string_agg(v::text, '|' ORDER BY v.version) FROM pipeline_versions v WHERE v.pipeline_id = '$id'), '')",
        )

    // ------------------------------------------------------------------ content

    /**
     * A.1's tree on dev: a CHILD that pins no template; a PARENT that pins a template (which
     * imports a library) and runs the CHILD at version 1; a constants-only set; a visualization and
     * a dashboard over the PARENT; ONE GET API over the PARENT with no key bound (a key name prod
     * lacks would refuse the batch today, `endpoint.promotion.key_missing` — #1153 removes that path).
     */
    private fun seedDev() {
        listOf(portDev, portUat, portProd).forEach { fixtures.registerDatasourceOn(it, DATASOURCE) }
        fixtures.createReleasedTemplateOn(portDev, LIB_TEMPLATE, "<#macro one>1</#macro>", isLibrary = true)
        fixtures.createReleasedTemplateOn(portDev, LEAF_TEMPLATE, "SELECT <@lib.one/> AS n", imports = listOf(LIB_TEMPLATE))
        fixtures.createReleasedPipelineOn(portDev, CHILD, listOf(calculatorNode()))
        fixtures.createReleasedPipelineOn(portDev, PARENT, listOf(readNode(), runChildNode()))
        fixtures.createReleasedSetOn(portDev, SET)
        fixtures.createReleasedVisualizationOn(portDev, devJdbc, VIZ)
        fixtures.createReleasedDashboardOn(portDev, devJdbc, DASH, VIZ, sourcePipeline = PARENT, sourceVersion = 1)
        fixtures.publishGetOn(portDev, API_PATH, PARENT, 1)
    }

    /** The CHILD's one node: a calculator, so the CHILD pins no template. */
    private fun calculatorNode(): Map<String, Any?> =
        mapOf(
            "id" to "fq",
            "description" to "Fiscal quarter of a fixed date",
            "type" to "CALCULATOR",
            "kind" to "fiscal_quarter",
            "inputs" to mapOf("date" to "2026-08-14", "fiscal_start" to "09-15"),
            "context_key" to "run_fiscal_quarter",
            "depends_on" to emptyList<String>(),
        )

    private fun readNode(): Map<String, Any?> =
        mapOf(
            "id" to "read",
            "description" to "promotion chain read",
            "type" to "DQL",
            "source" to DATASOURCE,
            "template" to mapOf("id" to LEAF_TEMPLATE, "version" to 1),
            "output" to mapOf("target" to "caller"),
            "depends_on" to emptyList<String>(),
        )

    /** The PARENT runs the CHILD at version 1; no `output` block, because the CHILD answers no caller (§12.9). */
    private fun runChildNode(): Map<String, Any?> =
        mapOf(
            "id" to "run_child",
            "description" to "promotion chain child run",
            "type" to "PIPELINE",
            "pipeline" to mapOf("name" to CHILD, "version" to 1),
            "depends_on" to emptyList<String>(),
        )

    // ------------------------------------------------------------------ small reads

    private fun dev() = Sender(checkNotNull(dev))

    private fun uat() = Sender(checkNotNull(uat))

    /** A plan row absent on the target: local version 1, target version 0. */
    private fun row(name: String) = Row(name, 1, 0)

    private fun promoteOrExplain(
        sender: Sender,
        plan: Plan,
    ): Map<String, Any?> = explained { sender.promote(plan) }

    private fun promoteOrExplain(
        sender: Sender,
        pipelines: List<String>,
    ): Map<String, Any?> = explained { sender.promote(pipelines = pipelines) }

    /** A refusal fails the test naming its CODE and DETAILS, not a message that names nothing. */
    private fun explained(push: () -> Map<String, Any?>): Map<String, Any?> =
        try {
            push()
        } catch (e: Refused) {
            throw AssertionError(e.message, e)
        }

    /** The code of the refusal [push] must answer; a push that succeeds is a failure. */
    private fun refusalOf(push: () -> Unit): String =
        try {
            push()
            throw AssertionError("the push was accepted; a refusal was expected")
        } catch (e: Refused) {
            e.code
        }

    /**
     * The press's outcome as a value: the refusal's code, or [ACCEPTED] — so a case whose press is ACCEPTED still reaches
     * its listing and floor assertions under `assertAll` (A6 (iii): a plant that lists the pointerless object is caught by
     * the listing assertion, not first by this read).
     */
    private fun outcomeOf(push: () -> Unit): String =
        try {
            push()
            ACCEPTED
        } catch (e: Refused) {
            e.code
        }

    /** The CHILD version the PARENT's current release runs. */
    private fun pinnedChildVersion(jdbc: Jdbc): Int =
        jdbc
            .scalar(
                "SELECT n->'pipeline'->>'version' FROM pipeline_versions v JOIN pipelines p ON p.id = v.pipeline_id," +
                    " jsonb_array_elements(v.body_json->'nodes') n WHERE p.name = '$PARENT' AND v.version = p.current_version" +
                    " AND n->>'type' = 'PIPELINE'",
            ).toInt()

    private fun createdByProvider(
        jdbc: Jdbc,
        name: String,
    ): String =
        jdbc.scalar(
            "SELECT u.provider FROM pipeline_versions v JOIN pipelines p ON p.id = v.pipeline_id" +
                " JOIN users u ON u.id = v.created_by WHERE p.name = '$name' AND v.version = p.current_version",
        )

    private fun inventoryOn(
        port: Int,
        key: String,
    ): HttpResponse<String> =
        httpClient.send(
            HttpRequest
                .newBuilder(URI.create("http://localhost:$port/api/v1/promotion/inventory?workspace=$WORKSPACE"))
                .header(PROMOTION_HEADER, key)
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    private fun field(
        response: HttpResponse<String>,
        name: String,
    ): String =
        mapper
            .readTree(response.body())
            .path("data")
            .path(name)
            .asText()

    companion object {
        private const val PROMOTION_HEADER = "DP-Promotion-Key"

        /** [outcomeOf]'s word for a press that was not refused. */
        private const val ACCEPTED = "accepted"
        private const val DATASOURCE = "promo_chain_ds"
        private const val LIB_TEMPLATE = "test/promo_chain_lib.sql"
        private const val LEAF_TEMPLATE = "test/promo_chain_leaf.sql"
        private const val CHILD = "test/promo_chain_child"
        private const val PARENT = "test/promo_chain_parent"
        private const val SET = "test/promo_chain_filters"
        private const val VIZ = "test/promo_chain_viz"
        private const val DASH = "test/promo_chain_dash"
        private const val API_PATH = "/promo/v1/chain"

        /** #523 A6's own pipelines: two releases moved together, a pointer parked on a draft, an object without a pointer. */
        private const val SKIP = "test/promo_chain_skip"
        private const val PARKED = "test/promo_chain_parked"
        private const val SEEDED = "test/promo_chain_seeded"
        private const val API_KEY_HEADER = "DP-API-Key"
        private const val HTTP_OK = 200
        private const val HTTP_NOT_FOUND = 404

        /** What the whole tree of A.1 carries, per family: every release, in its steps. */
        private val WHOLE_TREE = mapOf("template" to 2, "parameter_set" to 1, "pipeline" to 2, "visualization" to 1, "dashboard" to 1)

        /** One endpoint key per server, minted on first use: the caller that proves the API's path does not answer. */
        private val probeKeys = HashMap<Int, String>()

        private val httpClient: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()

        private fun randomSecret(): String = Base64.getEncoder().encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) })

        /** The JWT and encryption secret every deployment shares; random per run. */
        private val SECRET: String = randomSecret()

        /** uat's and prod's server keys: two DIFFERENT values, generated per run, never written to a file or a log. */
        private val UAT_KEY: String = randomSecret()
        private val PROD_KEY: String = randomSecret()

        private val fixtures = PromotionChainFixtures(SECRET)

        @Container
        @JvmStatic
        val postgresProd: PostgreSQLContainer<*> =
            PostgreSQLContainer("postgres:16-alpine").withDatabaseName("dp_prod").withUsername("dp").withPassword("dp")

        @Container
        @JvmStatic
        val postgresUat: PostgreSQLContainer<*> =
            PostgreSQLContainer("postgres:16-alpine").withDatabaseName("dp_uat").withUsername("dp").withPassword("dp")

        @Container
        @JvmStatic
        val postgresDev: PostgreSQLContainer<*> =
            PostgreSQLContainer("postgres:16-alpine").withDatabaseName("dp_dev").withUsername("dp").withPassword("dp")

        @Container
        @JvmStatic
        val redisProd: GenericContainer<*> = GenericContainer("redis:7-alpine").withExposedPorts(PromotionChainFixtures.REDIS_PORT)

        @Container
        @JvmStatic
        val redisUat: GenericContainer<*> = GenericContainer("redis:7-alpine").withExposedPorts(PromotionChainFixtures.REDIS_PORT)

        @Container
        @JvmStatic
        val redisDev: GenericContainer<*> = GenericContainer("redis:7-alpine").withExposedPorts(PromotionChainFixtures.REDIS_PORT)

        private var prod: ConfigurableApplicationContext? = null
        private var uat: ConfigurableApplicationContext? = null
        private var dev: ConfigurableApplicationContext? = null

        private var portProd: Int = 0
        private var portUat: Int = 0
        private var portDev: Int = 0

        /** §H's two relays: dev's target is the first (to uat), uat's target is the second (to prod). */
        private lateinit var relayToProd: PromotionRecordingRelay
        private lateinit var relayToUat: PromotionRecordingRelay

        private lateinit var prodJdbc: Jdbc
        private lateinit var uatJdbc: Jdbc
        private lateinit var devJdbc: Jdbc

        /** The end of the chain first: each server needs the next one's port for its target. */
        @BeforeAll
        @JvmStatic
        fun bootTheChain() {
            val booted =
                fixtures.boot(
                    postgresProd,
                    redisProd,
                    name = "prod",
                    authoring = false,
                    extra = listOf("--datapipelines.deployment.promotion.server-key=$PROD_KEY"),
                )
            prod = booted
            portProd = portOf(booted)
            relayToProd = PromotionRecordingRelay("http://localhost:$portProd")

            val middle =
                fixtures.boot(
                    postgresUat,
                    redisUat,
                    name = "uat",
                    authoring = false,
                    extra =
                        listOf(
                            "--datapipelines.deployment.promotion.server-key=$UAT_KEY",
                            "--datapipelines.deployment.promotion.target.base-url=${relayToProd.url}",
                            "--datapipelines.deployment.promotion.target.server-key=$PROD_KEY",
                        ),
                )
            uat = middle
            portUat = portOf(middle)
            relayToUat = PromotionRecordingRelay("http://localhost:$portUat")

            val authoring =
                fixtures.boot(
                    postgresDev,
                    redisDev,
                    name = "dev",
                    authoring = true,
                    extra =
                        listOf(
                            "--datapipelines.deployment.promotion.target.base-url=${relayToUat.url}",
                            "--datapipelines.deployment.promotion.target.server-key=$UAT_KEY",
                        ),
                )
            dev = authoring
            portDev = portOf(authoring)

            prodJdbc = Jdbc(postgresProd)
            uatJdbc = Jdbc(postgresUat)
            devJdbc = Jdbc(postgresDev)
            listOf(prodJdbc, uatJdbc, devJdbc).forEach(Jdbc::seedAdmin)
        }

        @AfterAll
        @JvmStatic
        fun closeTheChain() {
            dev?.close()
            uat?.close()
            prod?.close()
            if (::relayToUat.isInitialized) relayToUat.close()
            if (::relayToProd.isInitialized) relayToProd.close()
        }
    }
}

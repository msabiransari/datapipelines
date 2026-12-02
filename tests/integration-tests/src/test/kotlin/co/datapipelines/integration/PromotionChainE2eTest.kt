package co.datapipelines.integration

import co.datapipelines.integration.PromotionChainFixtures.Companion.WORKSPACE
import co.datapipelines.integration.PromotionChainFixtures.Companion.portOf
import co.datapipelines.integration.PromotionChainFixtures.Family
import co.datapipelines.integration.PromotionChainFixtures.Jdbc
import co.datapipelines.integration.PromotionChainFixtures.Plan
import co.datapipelines.integration.PromotionChainFixtures.Refused
import co.datapipelines.integration.PromotionChainFixtures.Row
import co.datapipelines.integration.PromotionChainFixtures.Sender
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import org.junit.jupiter.api.assertAll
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
import java.util.Base64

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
class PromotionChainE2eTest {
    private val mapper = ObjectMapper()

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
    fun `dev promotes the whole tree to uat - every listed row selected`() {
        seedDev()

        val plan = dev().plan()
        assertEquals(listOf(CHILD, PARENT), plan.pipelines.map { it.name }, "dev lists both pipelines")
        assertEquals(listOf(SET), plan.parameterSets.map { it.name }, "dev lists the set")
        assertEquals(listOf(VIZ), plan.visualizations.map { it.name }, "dev lists the visualization")
        assertEquals(listOf(DASH), plan.dashboards.map { it.name }, "dev lists the dashboard")

        val applied = promoteOrExplain(dev(), plan)

        assertEquals(
            mapOf(
                "workspace" to WORKSPACE,
                "source_env" to "dev",
                "templates" to 2,
                "pipelines" to 2,
                "endpoints" to 1,
                "parameter_sets" to 1,
                "visualizations" to 1,
                "dashboards" to 1,
            ),
            applied,
            "dev → uat: the whole tree in one batch",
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
        val applied = promoteOrExplain(uat(), uat().plan())

        assertEquals(
            mapOf(
                "workspace" to WORKSPACE,
                "source_env" to "uat",
                "templates" to 2,
                "pipelines" to 2,
                "endpoints" to 1,
                "parameter_sets" to 1,
                "visualizations" to 1,
                "dashboards" to 1,
            ),
            applied,
            "uat → prod: the whole tree in one batch",
        )
        // A.3 — prod's own database, not the sender's report.
        assertSameAsDev(prodJdbc, "prod")
        val audit =
            prodJdbc.row(
                "SELECT details_json->>'source_env' AS env, details_json::text AS whole FROM audit_log" +
                    " WHERE event = 'auth.promotion.accepted' ORDER BY timestamp DESC LIMIT 1",
            )
        assertAll(
            { assertEquals("uat", audit["env"], "prod's accepted audit row names uat as source_env") },
            { assertEquals(false, audit.getValue("whole").contains(PROD_KEY), "the audit row carried the credential") },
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
        assertEquals("pipeline.promotion.not_newer", refusalOf { uat().promote(pipelines = listOf(PARENT)) }, "a forced root")
    }

    // ------------------------------------------------------------------ A.5: one child moves, two hops

    @Test
    @Order(40)
    fun `a second CHILD version travels both hops alone - each receiver's operator switches`() {
        val childV1Hash = fixtures.hashOf(devJdbc, Family.PIPELINE, CHILD, 1)
        fixtures.bumpAndReleaseOn(portDev, devJdbc, CHILD, listOf(calculatorNode()))
        val devV2Hash = fixtures.hashOf(devJdbc, Family.PIPELINE, CHILD, 2)
        assertEquals(true, devV2Hash != childV1Hash, "version 2 of the CHILD has a changed body")
        assertEquals(1, pinnedChildVersion(devJdbc), "the PARENT still runs CHILD version 1")

        // dev → uat, root CHILD: version 2 lands on uat, uat's pointer still names 1 (D60).
        val uatBefore = snapshot(uatJdbc)
        assertOnlyTheChildMoved(promoteOrExplain(dev(), pipelines = listOf(CHILD)), "dev → uat")
        assertOnlyTheChildLanded(uatJdbc, uatBefore, devV2Hash, "uat")

        // uat's plan toward prod is EMPTY: uat still serves 1, prod has 1 (#523 changes this line).
        assertEquals(true, uat().plan().isEmpty, "uat serves CHILD 1 until its operator switches")
        assertEquals("pipeline.promotion.not_newer", refusalOf { uat().promote(pipelines = listOf(CHILD)) }, "a forced CHILD")

        // The operator's switch on uat — the exemplar's technique (its Order 30): the REST switch is
        // session-only and this harness drives server keys; the metadata row is the same fact.
        uatJdbc.execute("UPDATE pipelines SET current_version = 2 WHERE name = '$CHILD'")
        val afterSwitch = uat().plan()
        assertEquals(listOf(Row(CHILD, 2, 1)), afterSwitch.pipelines, "uat now lists exactly the CHILD")
        assertEquals(true, afterSwitch.copy(pipelines = emptyList()).isEmpty, "and nothing else: $afterSwitch")

        // uat → prod, root CHILD: version 2 lands on prod with dev's hash, prod's pointer still names 1.
        val prodBefore = snapshot(prodJdbc)
        assertOnlyTheChildMoved(promoteOrExplain(uat(), pipelines = listOf(CHILD)), "uat → prod")
        assertOnlyTheChildLanded(prodJdbc, prodBefore, devV2Hash, "prod")
    }

    // ------------------------------------------------------------------ assertions

    /** A.3 — every family on [jdbc] at dev's version numbers and body hashes; the API pinned to dev's pipeline version. */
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
        // The API's OWN version number is the receiver's at this base (#879 makes it equal): not asserted.
        val api =
            jdbc.row(
                "SELECT e.method, v.status, v.pipeline_name, v.pipeline_version FROM published_endpoints e" +
                    " JOIN published_endpoint_versions v ON v.endpoint_id = e.id AND v.version = e.current_version" +
                    " WHERE e.path_pattern = '$API_PATH'",
            )
        assertAll(
            *sameVersionAndHash.toTypedArray(),
            { assertEquals("GET", api["method"], "the API's method on $label") },
            { assertEquals("RELEASED", api["status"], "the API's current version on $label is released") },
            { assertEquals(PARENT, api["pipeline_name"], "the API's pinned pipeline on $label") },
            { assertEquals("1", api["pipeline_version"], "the API's pinned pipeline version on $label") },
        )
    }

    /** A.5 — the answer's counts when only the CHILD moves. */
    private fun assertOnlyTheChildMoved(
        applied: Map<String, Any?>,
        hop: String,
    ) {
        assertEquals(
            mapOf(
                "pipelines" to 1,
                "templates" to 0,
                // The sender builds API entries only over the pipelines of the push; none is over the CHILD.
                "endpoints" to 0,
                "parameter_sets" to 0,
                "visualizations" to 0,
                "dashboards" to 0,
            ),
            applied.filterKeys { it != "workspace" && it != "source_env" },
            "$hop: only the CHILD moves",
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
            { assertEquals(expected, after, "$label: exactly one new version row, every other count and the API's version unchanged") },
        )
    }

    /** Every object's version-row count, and the API's current version — what A.5 compares around a push. */
    private fun snapshot(jdbc: Jdbc): Map<String, Int> =
        listOf(
            Family.TEMPLATE to LIB_TEMPLATE,
            Family.TEMPLATE to LEAF_TEMPLATE,
            Family.PARAMETER_SET to SET,
            Family.PIPELINE to CHILD,
            Family.PIPELINE to PARENT,
            Family.VISUALIZATION to VIZ,
            Family.DASHBOARD to DASH,
            Family.API to API_PATH,
        ).associate { (family, name) -> "versions $family $name" to fixtures.versionRows(jdbc, family, name) } +
            ("current ${Family.API} $API_PATH" to fixtures.currentVersion(jdbc, Family.API, API_PATH))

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
        private const val DATASOURCE = "promo_chain_ds"
        private const val LIB_TEMPLATE = "test/promo_chain_lib.sql"
        private const val LEAF_TEMPLATE = "test/promo_chain_leaf.sql"
        private const val CHILD = "test/promo_chain_child"
        private const val PARENT = "test/promo_chain_parent"
        private const val SET = "test/promo_chain_filters"
        private const val VIZ = "test/promo_chain_viz"
        private const val DASH = "test/promo_chain_dash"
        private const val API_PATH = "/promo/v1/chain"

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

            val middle =
                fixtures.boot(
                    postgresUat,
                    redisUat,
                    name = "uat",
                    authoring = false,
                    extra =
                        listOf(
                            "--datapipelines.deployment.promotion.server-key=$UAT_KEY",
                            "--datapipelines.deployment.promotion.target.base-url=http://localhost:$portProd",
                            "--datapipelines.deployment.promotion.target.server-key=$PROD_KEY",
                        ),
                )
            uat = middle
            portUat = portOf(middle)

            val authoring =
                fixtures.boot(
                    postgresDev,
                    redisDev,
                    name = "dev",
                    authoring = true,
                    extra =
                        listOf(
                            "--datapipelines.deployment.promotion.target.base-url=http://localhost:$portUat",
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
        }
    }
}

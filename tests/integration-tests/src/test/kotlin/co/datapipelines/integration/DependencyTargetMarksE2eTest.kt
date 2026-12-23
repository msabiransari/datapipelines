package co.datapipelines.integration

import co.datapipelines.integration.E2eSession.asSession
import co.datapipelines.integration.PromotionChainFixtures.Companion.portOf
import co.datapipelines.integration.PromotionChainFixtures.Jdbc
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.withClue
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.springframework.context.ConfigurableApplicationContext
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.security.SecureRandom
import java.util.Base64

/**
 * #888 (E2) — the REAL inventory decides real marks: two deployments on their own databases, booted as
 * `PromotionChainE2eTest` boots its chain ([PromotionChainFixtures]). The source (`dev`, authoring) holds the target's
 * URL and key; the target (`uat`, authoring off) holds the same key as its server key, given at boot.
 *
 * What SQL seeds, and nothing else: each deployment's admin user row (a SUPER ADMIN — it proves nothing about an
 * ordinary member; `PromotionTargetMarksTest` case 2 proves the workspace roles and the browser class the ordinary
 * author) and, on the source, ONE viewer: a user row with `is_admin` false and its VIEWER membership. Everything else
 * goes through the product's routes with the admin's session: one datasource of the same name on both servers; on the
 * source a template and a pipeline that reads the datasource and pins it, both released; the press — the signed-in
 * FORM `POST /promotion/promote` with its CSRF double-submit; then a second release of the pipeline on the source;
 * then a second pipeline, released and never promoted. The marks are read off the source's tree answers.
 */
@Testcontainers
class DependencyTargetMarksE2eTest {
    private val mapper = ObjectMapper()

    @Test
    fun `the source's trees carry the marks the real target's inventory decides, and a viewer's carry none`() {
        withClue("what SQL seeded on the source: the viewer is no deployment admin and holds VIEWER in the workspace") {
            devJdbc.scalar("SELECT is_admin::text FROM users WHERE id = '$VIEWER_ID'") shouldBe "false"
            devJdbc.scalar(
                "SELECT role FROM workspace_members WHERE user_id = '$VIEWER_ID'" +
                    " AND workspace_id = '${PromotionChainFixtures.WORKSPACE_ID}'",
            ) shouldBe "viewer"
        }

        val atRelease1 = tree(adminSession, "pipeline", PIPELINE, version = 1)
        withClue("the promoted pipeline at release 1") { atRelease1.mark(PIPELINE) shouldBe "same v1" }
        withClue("its template") { atRelease1.mark(TEMPLATE) shouldBe "same v1" }
        withClue("the datasource both servers hold") { atRelease1.mark(DATASOURCE) shouldBe "present" }
        withClue("the promoted pipeline at release 2: the target holds 1") {
            tree(adminSession, "pipeline", PIPELINE, version = 2).mark(PIPELINE) shouldBe "behind v1"
        }
        withClue("a released pipeline never promoted") {
            tree(adminSession, "pipeline", NEVER_PROMOTED, version = 1).mark(NEVER_PROMOTED) shouldBe "absent"
        }

        val viewed = tree(viewerSession, "pipeline", PIPELINE, version = 1)
        val nodes = viewed.path("nodes").toList()
        withClue("non-vacuity: the viewer's tree has nodes") { nodes.size shouldBeGreaterThan 0 }
        withClue("a viewer does not hold promotion.read: every target null") { nodes.count { !it.path("target").isNull } shouldBe 0 }
    }

    /** The `data` of the source's tree route for [name] at [version], read with [session]; a 200 is required first. */
    private fun tree(
        session: String,
        family: String,
        name: String,
        version: Int,
    ): JsonNode {
        val response =
            given()
                .port(portDev)
                .asSession(session)
                .queryParam("name", name)
                .queryParam("version", version)
                .`when`()
                .get("/api/v1/dependencies/$family")
                .then()
                .extract()
        withClue("tree of $name v$version: ${response.body().asString()}") { response.statusCode() shouldBe HTTP_OK }
        return mapper.readTree(response.body().asString()).path("data")
    }

    /** The node named [name]'s `target` as `state` or `state vN`, or `null`. */
    private fun JsonNode.mark(name: String): String? {
        val node = path("nodes").single { it.path("name").asText() == name }
        val target = node.path("target")
        if (target.isNull) return null
        val version = target.path("version")
        return target.path("state").asText() + if (version.isNull) "" else " v${version.asInt()}"
    }

    companion object {
        private const val HTTP_OK = 200
        private const val HTTP_FOUND = 302
        private const val DATASOURCE = "marks888_src"
        private const val TEMPLATE = "test/marks888/query.sql"
        private const val PIPELINE = "test/marks888/report"
        private const val NEVER_PROMOTED = "test/marks888/unpromoted"
        private const val VIEWER_ID = "aaaa0000-0000-0000-0000-0000000008a3"
        private const val VIEWER_EMAIL = "e2e-viewer-888@datapipelines.test"

        private fun randomSecret(): String = Base64.getEncoder().encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) })

        /** The JWT and encryption secret both deployments share; random per run. */
        private val SECRET: String = randomSecret()

        /** uat's server key, generated per run, never written to a file or a log. */
        private val UAT_KEY: String = randomSecret()

        private val fixtures = PromotionChainFixtures(SECRET)
        private val adminSession: String get() = fixtures.session()
        private val viewerSession: String get() =
            E2eSession.jwt(SECRET, VIEWER_ID, VIEWER_EMAIL, PromotionChainFixtures.WORKSPACE)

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
        val redisUat: GenericContainer<*> = GenericContainer("redis:7-alpine").withExposedPorts(PromotionChainFixtures.REDIS_PORT)

        @Container
        @JvmStatic
        val redisDev: GenericContainer<*> = GenericContainer("redis:7-alpine").withExposedPorts(PromotionChainFixtures.REDIS_PORT)

        private var uat: ConfigurableApplicationContext? = null
        private var dev: ConfigurableApplicationContext? = null
        private var portUat: Int = 0
        private var portDev: Int = 0
        private lateinit var uatJdbc: Jdbc
        private lateinit var devJdbc: Jdbc

        /** The target first (the source needs its port), the seeds, then the world through the routes. */
        @BeforeAll
        @JvmStatic
        fun bootAndAuthor() {
            val target =
                fixtures.boot(
                    postgresUat,
                    redisUat,
                    name = "uat",
                    authoring = false,
                    extra = listOf("--datapipelines.deployment.promotion.server-key=$UAT_KEY"),
                )
            uat = target
            portUat = portOf(target)
            val source =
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
            dev = source
            portDev = portOf(source)
            uatJdbc = Jdbc(postgresUat)
            devJdbc = Jdbc(postgresDev)
            listOf(uatJdbc, devJdbc).forEach(Jdbc::seedAdmin)
            seedViewerOnSource()
            authorAndPress()
        }

        /** The one person beside the admin: a VIEWER of the source's workspace, no deployment admin. */
        private fun seedViewerOnSource() {
            devJdbc.execute(
                SharedE2e.withHumanDirectory(
                    "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin)" +
                        " VALUES ('$VIEWER_ID', '$VIEWER_EMAIL', 'E2E Viewer', 'test', 'e2e-viewer-888', TRUE, FALSE)",
                ),
            )
            devJdbc.execute(
                "INSERT INTO workspace_members (workspace_id, user_id, role)" +
                    " VALUES ('${PromotionChainFixtures.WORKSPACE_ID}', '$VIEWER_ID', 'viewer')",
            )
        }

        private fun authorAndPress() {
            listOf(portDev, portUat).forEach { fixtures.registerDatasourceOn(it, DATASOURCE) }
            fixtures.createReleasedTemplateOn(portDev, TEMPLATE, "SELECT 1 AS n")
            fixtures.createReleasedPipelineOn(portDev, PIPELINE, listOf(readNode()))
            press(PIPELINE)
            fixtures.bumpAndReleaseOn(portDev, devJdbc, PIPELINE, listOf(readNode()))
            fixtures.createReleasedPipelineOn(portDev, NEVER_PROMOTED, listOf(readNode()))
        }

        /** The signed-in FORM press of the promotion page, with its CSRF double-submit: a redirect, and the pipeline landed. */
        private fun press(name: String) {
            val response =
                given()
                    .port(portDev)
                    .asSession(adminSession)
                    .contentType(ContentType.URLENC)
                    .formParam("selection", "pipeline|$name")
                    .`when`()
                    .post("/promotion/promote")
                    .then()
                    .extract()
            check(response.statusCode() == HTTP_FOUND) { "the press answered ${response.statusCode()}: ${response.body().asString()}" }
            check(fixtures.landedVersion(uatJdbc, PromotionChainFixtures.Family.PIPELINE, name) == 1) { "the press landed no release 1" }
        }

        private fun readNode(): Map<String, Any?> =
            mapOf(
                "id" to "read",
                "description" to "marks read",
                "type" to "DQL",
                "source" to DATASOURCE,
                "template" to mapOf("id" to TEMPLATE, "version" to 1),
                "output" to mapOf("target" to "caller"),
                "depends_on" to emptyList<String>(),
            )

        @AfterAll
        @JvmStatic
        fun closeBoth() {
            dev?.close()
            uat?.close()
        }
    }
}

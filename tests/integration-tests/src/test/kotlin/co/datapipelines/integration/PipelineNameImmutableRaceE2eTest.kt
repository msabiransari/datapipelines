package co.datapipelines.integration

import co.datapipelines.integration.E2eSession.asSession
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.response.Response
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.mockito.ArgumentMatchers
import org.mockito.Mockito
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * #1158 case 4f — an import lands between a release's preparation and its writer guard.
 *
 * `PipelineReleaseService.prepare` runs outside the release's transaction and before its guard; an import for the same
 * id takes the same guard and, while the pipeline's pointer is empty (`current_version IS NULL`), gives the registry row
 * the imported name. So the release compares the name a second time in `flip`, under the guard: this case forces the
 * import into exactly that gap through the REAL routes and the REAL statements, and requires the release to refuse.
 *
 * How the gap is forced: the application's own `pipelineReleaseService` bean is wrapped (`@MockitoSpyBean` by NAME on a
 * member of type `Any`, as `IdempotentAttachRowOrderE2eTest` wraps its bean — this module cannot name the bean's type).
 * Its `prepare` is answered through Mockito without the type: the answer calls the real `prepare`, then sends the import
 * through `POST /api/v1/pipelines/import` and waits for its `200`, then returns what the real method returned. The
 * coordinator takes its guard only after `prepare` returns, so the import is committed after the preparation and before
 * the guard; the real `flip` runs. The class has an application context of its own because the wrapped bean makes one.
 */
@SpringBootTest(
    classes = [co.datapipelines.DatapipelinesApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PipelineNameImmutableRaceE2eTest {
    @LocalServerPort
    private var port: Int = 0

    @MockitoSpyBean(name = "pipelineReleaseService")
    private lateinit var releases: Any

    private val mapper = ObjectMapper()

    private fun rows(
        sql: String,
        vararg args: String,
    ): List<String> =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection.prepareStatement(sql).use { ps ->
                args.forEachIndexed { index, arg -> ps.setString(index + 1, arg) }
                ps.executeQuery().use { rs ->
                    val columns = rs.metaData.columnCount
                    buildList { while (rs.next()) add((1..columns).joinToString(" | ") { rs.getString(it) ?: "null" }) }
                }
            }
        }

    private fun pipelineBody(
        name: String,
        description: String,
        id: String? = null,
    ): String =
        mapper.writeValueAsString(
            buildMap {
                if (id != null) put("id", id)
                put("schema_version", 1)
                put("name", name)
                put("display_name", "Name immutable race (1158)")
                put("description", description)
                put("nodes", listOf(CALCULATOR))
            },
        )

    private fun post(
        path: String,
        body: String,
        hash: String? = null,
    ): Response {
        val request =
            given()
                .port(port)
                .asSession(SESSION)
                .contentType(ContentType.JSON)
                .body(body)
        if (hash != null) request.header("If-Match", hash)
        return request
            .post(path)
            .then()
            .extract()
            .response()
    }

    /**
     * The wrapped bean's `prepare` answered by: the real `prepare`, then [afterPrepare], then the real result. Stubbed
     * through Mockito without the bean's type (five parameters: workspace, pipeline, actor, override reason, the
     * draft-children allowance), so only this call of the class is changed.
     */
    private fun afterRealPrepare(afterPrepare: () -> Unit) {
        val prepare = releases.javaClass.methods.single { it.name == "prepare" && it.parameterCount == PREPARE_PARAMETERS }
        val stubbed =
            Mockito
                .doAnswer { invocation ->
                    val prepared = invocation.callRealMethod()
                    afterPrepare()
                    prepared
                }.`when`(releases)
        prepare.invoke(
            stubbed,
            ArgumentMatchers.any(),
            ArgumentMatchers.any(),
            ArgumentMatchers.any(),
            ArgumentMatchers.any(),
            ArgumentMatchers.anyBoolean(),
        )
    }

    /** Every line of the release's refusal on the wire: the stored name is [imported], the draft names [stored]. */
    private fun assertRefusalWire(
        release: Response,
        stored: String,
        imported: String,
    ) {
        val error = mapper.readTree(release.asString())["error"]
        val errorDetails = error.path("details")
        val failures = errorDetails.path("failures")
        val failure = failures.path(0)
        val failureDetails = failure.path("details")
        error["code"].asText() shouldBe NAME_INVALID
        error["message"].asText() shouldBe "Pipeline validation failed with 1 error(s): $NAME_INVALID"
        failures.size() shouldBe 1
        failure.path("code").asText() shouldBe NAME_INVALID
        failure.path("path").asText() shouldBe "name"
        failure.path("message").asText() shouldBe
            "A pipeline is never renamed: this one is '$imported', its draft names '$stored'. " +
            "Save the draft under the name '$imported', then release."
        failureDetails.fieldNames().asSequence().toSet() shouldBe setOf("value", "reason")
        failureDetails.path("value").asText() shouldBe stored
        failureDetails.path("reason").asText() shouldBe "immutable"
        errorDetails.fieldNames().asSequence().toSet() shouldBe setOf("failures")
    }

    @Test
    fun `4f - an import that renames the pipeline after the preparation and before the guard refuses the release`() {
        val stored = "test/immutable_1158_race"
        val imported = "test/immutable_1158_race_imported"
        val created = post("/api/v1/pipelines", pipelineBody(stored, "Created under S, never released"))
        withClue("create: ${created.asString()}") { created.statusCode shouldBe HTTP_CREATED }
        val id = created.jsonPath().getString("data.id")
        val draftHash = created.jsonPath().getString("data.body_hash")
        withClue("the pointer is empty: the condition under which an import names the row") {
            rows("SELECT name, current_version FROM pipelines WHERE id = ?::uuid", id) shouldBe listOf("$stored | null")
        }

        val importAnswer = AtomicReference<Response>()
        afterRealPrepare {
            val answer = post("/api/v1/pipelines/import", pipelineBody(imported, "Imported between prepare and the guard", id))
            importAnswer.set(answer)
            check(answer.statusCode == HTTP_OK) {
                "STATUS QUESTION per the brief: the import was refused in that state: ${answer.statusCode} ${answer.asString()}"
            }
        }

        val release =
            given()
                .port(port)
                .asSession(SESSION)
                .header("If-Match", draftHash)
                .post("/api/v1/pipelines/$id/release")
        withClue("the import ran inside the gap: ${importAnswer.get()?.asString()}") { importAnswer.get()?.statusCode shouldBe HTTP_OK }
        val observed =
            rows(
                "SELECT p.name, p.current_version, v.version, v.status FROM pipelines p" +
                    " JOIN pipeline_versions v ON v.pipeline_id = p.id WHERE p.id = ?::uuid ORDER BY v.version",
                id,
            )
        withClue("the release: ${release.asString()}; stored after it: $observed") { release.statusCode shouldBe HTTP_BAD_REQUEST }
        assertSoftly {
            assertRefusalWire(release, stored = stored, imported = imported)

            // What the import committed stays; what the release would have flipped did not move.
            rows("SELECT name, current_version FROM pipelines WHERE id = ?::uuid", id) shouldBe listOf("$imported | 2")
            rows(
                "SELECT version, status, body_hash = ? FROM pipeline_versions WHERE pipeline_id = ?::uuid ORDER BY version",
                draftHash,
                id,
            ) shouldBe
                listOf("1 | DRAFT | t", "2 | RELEASED | f")
            rows(
                "SELECT count(*) FROM audit_log WHERE event = 'pipeline.version.released' AND details_json::text LIKE ?",
                "%$id%",
            ) shouldBe listOf("0")
        }
    }

    companion object {
        private const val NAME_INVALID = "pipeline.validation.name_invalid"
        private const val WORKSPACE = "immutable-1158-race"
        private const val PREPARE_PARAMETERS = 5
        private const val HTTP_OK = 200
        private const val HTTP_CREATED = 201
        private const val HTTP_BAD_REQUEST = 400

        private val CALCULATOR: Map<String, Any?> =
            mapOf(
                "id" to "fq",
                "type" to "CALCULATOR",
                "kind" to "fiscal_quarter",
                "context_key" to "run_fiscal_quarter",
                "inputs" to mapOf("date" to "2026-08-14", "fiscal_start" to "09-15"),
            )

        private val WORKSPACE_ID: String = UUID.randomUUID().toString()
        private val ADMIN_ID: String = UUID.randomUUID().toString()
        private val JWT_SECRET = E2eSession.newSecret()
        private val ENCRYPTION_KEY = E2eSession.newSecret()
        private val SESSION get() = E2eSession.jwt(JWT_SECRET, ADMIN_ID, "e2e-1158-race@datapipelines.test", WORKSPACE)

        private val postgres get() = SharedE2e.postgres
        private val redis get() = SharedE2e.redis
        private val oidc = OidcDiscoveryStub()

        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) {
            registry.add("management.server.port") { "0" }
            registry.add("spring.datasource.url") { postgres.jdbcUrl }
            registry.add("spring.datasource.username") { postgres.username }
            registry.add("spring.datasource.password") { postgres.password }
            registry.add("datapipelines.redis.password") { "" }
            registry.add("datapipelines.redis.host") { redis.host }
            registry.add("datapipelines.redis.port") { SharedE2e.redisPort }
            registry.add("datapipelines.jwt.secret") { JWT_SECRET }
            registry.add("datapipelines.db.encryption-key") { ENCRYPTION_KEY }
            registry.add("datapipelines.auth.oidc.providers[0].name") { "google" }
            registry.add("datapipelines.auth.oidc.providers[0].client-id") { "test-google-client-id" }
            registry.add("datapipelines.auth.oidc.providers[0].client-secret") { "test-google-client-secret" }
            registry.add("datapipelines.auth.oidc.providers[0].issuer-uri") { oidc.issuer }
            registry.add("datapipelines.auth.oidc.providers[0].display-name") { "Test google" }
            registry.add("datapipelines.auth.base-url") { "http://localhost:8080" }
            registry.add("datapipelines.scheduler.enabled") { "false" }
        }

        @JvmStatic
        @BeforeAll
        fun seed() {
            DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute(
                        "INSERT INTO workspaces (id, name, display_name)" +
                            " VALUES ('$WORKSPACE_ID', '$WORKSPACE', 'Name immutable race 1158')",
                    )
                    statement.execute(
                        SharedE2e.withHumanDirectory(
                            "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) VALUES" +
                                " ('$ADMIN_ID', 'e2e-1158-race@datapipelines.test', 'E2E 1158 race', 'test'," +
                                " 'e2e-1158-race-sub', TRUE, TRUE)",
                        ),
                    )
                    statement.execute(
                        "INSERT INTO workspace_members (workspace_id, user_id, role)" +
                            " VALUES ('$WORKSPACE_ID', '$ADMIN_ID', 'workspace_admin')",
                    )
                }
            }
        }
    }
}

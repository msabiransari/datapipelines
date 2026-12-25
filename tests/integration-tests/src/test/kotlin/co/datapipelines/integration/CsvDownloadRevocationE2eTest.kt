package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.integration.E2eSession.asSession
import co.datapipelines.web.executions.CsvDownload
import co.datapipelines.web.executions.CsvDownloadConverter
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.core.Ordered
import org.springframework.http.HttpOutputMessage
import org.springframework.http.MediaType
import org.springframework.http.converter.HttpMessageConverter
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * #1338 r7 V1 (C2T-2): an open CSV download of a provider session breaks at its next page once a super admin resets the
 * subscriber's identity, as a mid-download expiry does. The real directory, the real request filter, the real cursor and
 * the real identity reset; the result is five rows in pages of two, so the download reads three pages.
 *
 * No sleep decides the order: [HoldingCsvConverter] holds the server's writer inside its first flush (the header and page
 * one have been flushed to the response) until the test has committed the reset and released it, so the reset is known to
 * precede the judgement before page two. It delegates every byte and the broken-download handling to the real
 * [CsvDownloadConverter]; it only wraps the stream that converter hands the download. The controls hold the same way: the
 * same provider download with no reset is complete, and a password session is not cut by a reset of another person.
 *
 * A dedicated context (`IntegrationContextSharingGuardTest`'s allowlist): the hold is a bean of its own, and the result
 * pages are two rows. It shares the per-JVM containers and secrets with the shared contexts and is closed after the class.
 *
 * The provider person stays seeded with its directory row after the class (the reset's audit row references it, as in
 * [ExecutionStreamRevocationE2eTest]); [StreamProviderSession.cleanup] removes the provider and its binding.
 */
@SpringBootTest(
    classes = [DatapipelinesApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "management.server.port=0",
        "datapipelines.auth.base-url=http://localhost:8080",
        "datapipelines.result.page-size-rows=2",
        "datapipelines.result.page-max-rows=2",
    ],
)
@Import(CsvDownloadRevocationE2eTest.HoldConfiguration::class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class CsvDownloadRevocationE2eTest {
    @LocalServerPort
    private var port: Int = 0

    @Autowired
    private lateinit var context: ApplicationContext

    private val mapper = ObjectMapper()

    private val adminSession get() = E2eSession.jwt(SECRET, ADMIN, ADMIN_EMAIL, WS_NAME, loginMethod = "pwd")

    @Test
    fun `a provider session's CSV download breaks at the next page after an identity reset and carries no later row`() {
        ensureSeeded()
        val executionId = fiveRowResult()
        val subscriber = providerReader()
        try {
            val session = subscriber.session(SECRET, WS_NAME)

            val download = heldDownload(executionId, session) { subscriber.reset(context, ADMIN) }

            withClue("the download after the reset: $download") {
                download.status shouldBe OK
                download.body shouldBe "n\n1\n2\n"
                download.broken shouldBe true
            }
            subscriber.assertRefusedAtTheFilter(port, session)
        } finally {
            subscriber.cleanup()
        }
    }

    @Test
    fun `the same provider download with no reset is complete, and a password download survives a reset of another person`() {
        ensureSeeded()
        val executionId = fiveRowResult()
        val subscriber = providerReader()
        try {
            val untouched = heldDownload(executionId, subscriber.session(SECRET, WS_NAME)) { }
            withClue("the provider download with no reset: $untouched") {
                untouched.status shouldBe OK
                untouched.body shouldBe COMPLETE
                untouched.broken shouldBe false
            }

            val password = heldDownload(executionId, adminSession) { subscriber.reset(context, ADMIN) }
            withClue("the password download while another person was reset: $password") {
                password.status shouldBe OK
                password.body shouldBe COMPLETE
                password.broken shouldBe false
            }
        } finally {
            subscriber.cleanup()
        }
    }

    /** What the client received: the status, every byte that arrived, and the exception a transfer that broke before its end raised. */
    private data class Download(
        val status: Int,
        val body: String,
        val brokenBy: String?,
    ) {
        val broken: Boolean get() = brokenBy != null
    }

    /**
     * Downloads [executionId]'s result as CSV with [session], holding the server's writer at its first flush while
     * [whileHeld] runs; then releases it and reads the rest. A transfer that ends without its last chunk is [Download.broken].
     */
    private fun heldDownload(
        executionId: String,
        session: String,
        whileHeld: () -> Unit,
    ): Download {
        val hold = Hold()
        check(ARMED.compareAndSet(null, hold)) { "a held download is already armed" }
        val reader = Executors.newSingleThreadExecutor { r -> Thread(r, "csv1338-reader").apply { isDaemon = true } }
        try {
            val request =
                HttpRequest
                    .newBuilder(URI.create("http://localhost:$port/api/v1/executions/$executionId/result?format=csv"))
                    .header("Cookie", E2eSession.cookieHeader(session))
                    .GET()
                    .build()
            val received =
                reader.submit<Download> {
                    val response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofInputStream())
                    val bytes = ByteArrayOutputStream()
                    val brokenBy =
                        try {
                            response.body().use { it.transferTo(bytes) }
                            null
                        } catch (e: IOException) {
                            e.javaClass.name
                        }
                    Download(response.statusCode(), bytes.toString(Charsets.UTF_8), brokenBy)
                }
            withClue("the server never flushed the download's first page") {
                hold.firstFlush.await(HOLD_TIMEOUT_SECONDS, TimeUnit.SECONDS) shouldBe true
            }
            whileHeld()
            hold.release.countDown()
            return received.get(HOLD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } finally {
            hold.release.countDown()
            ARMED.compareAndSet(hold, null)
            reader.shutdownNow()
        }
    }

    /** A fresh workspace admin of the download workspace signed in through a provider; it reads the admin's run. */
    private fun providerReader(): StreamProviderSession {
        val id = UUID.randomUUID().toString()
        val email = "csv1338-provider-${id.take(8)}@datapipelines.test"
        exec(
            SharedE2e.withHumanDirectory(
                """
                INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) VALUES
                    ('$id', '$email', 'CSV1338 Provider Reader', 'google', 'sub-$id', TRUE, FALSE)
                """.trimIndent(),
            ),
        )
        exec("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES ('$WS', '$id', 'workspace_admin')")
        return StreamProviderSession.create(id, email)
    }

    /** Runs the five-row pipeline as the admin and returns the execution id once its result is stored. */
    private fun fiveRowResult(): String {
        val pipelineId = fixtures()
        val request =
            HttpRequest
                .newBuilder(URI.create("http://localhost:$port/api/v1/pipelines/$pipelineId/execute"))
                .header("Cookie", E2eSession.cookieHeader(adminSession))
                .header(E2eSession.CSRF_HEADER, E2eSession.CSRF_TOKEN)
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString("""{"parameters": {}}"""))
                .build()
        val response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())
        check(response.statusCode() == OK) { "execute answered ${response.statusCode()}: ${response.body().take(300)}" }
        val events = E2eSse.parseEvents(response.body(), mapper)
        val ready = events.lastOrNull { it.first == "data_ready" }
        check(ready != null) { "the run stored no result: ${response.body().take(400)}" }
        ready.second["total_rows"].asLong() shouldBe ROWS
        return ready.second["execution_id"].asText()
    }

    // ------------------------------------------------------------------ fixtures (namespaced, idempotent)

    private fun ensureSeeded() {
        exec("INSERT INTO workspaces (id, name, display_name) VALUES ('$WS', '$WS_NAME', 'CSV1338') ON CONFLICT (id) DO NOTHING")
        exec(
            SharedE2e.withHumanDirectory(
                """
                INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) VALUES
                    ('$ADMIN', '$ADMIN_EMAIL', 'CSV1338 Admin', 'test', 'sub-csv1338-admin', TRUE, TRUE)
                ON CONFLICT (id) DO NOTHING
                """.trimIndent(),
            ),
        )
        exec(
            "INSERT INTO workspace_members (workspace_id, user_id, role) VALUES ('$WS', '$ADMIN', 'workspace_admin') " +
                "ON CONFLICT DO NOTHING",
        )
    }

    private fun fixtures(): String {
        ensureDatasource()
        ensureTemplate()
        return ensurePipeline()
    }

    private fun ensureDatasource() {
        val existing =
            given()
                .port(port)
                .asSession(adminSession)
                .`when`()
                .get("/api/v1/datasources/$DATASOURCE")
                .then()
                .extract()
        if (existing.statusCode() == OK) return
        given()
            .port(port)
            .contentType(ContentType.JSON)
            .asSession(adminSession)
            .body(
                """
                {"name": "$DATASOURCE", "display_name": "CSV1338 source", "dialect": "POSTGRES",
                 "jdbc_url": "${MetadataLogins.businessDatabase(SharedE2e.postgres)}",
                 "username": "${SharedE2e.postgres.username}", "password": "${SharedE2e.postgres.password}",
                 "workspace": "$WS_NAME"}
                """.trimIndent(),
            ).`when`()
            .post("/api/v1/datasources")
            .then()
            .statusCode(CREATED)
    }

    private fun ensureTemplate() {
        val template =
            given()
                .port(port)
                .contentType(ContentType.JSON)
                .asSession(adminSession)
                .body(
                    """
                    {"id": "$TEMPLATE", "dialect": "POSTGRES", "display_name": "$TEMPLATE",
                     "description": "csv1338 harness fixture", "imports": [],
                     "body": ${mapper.writeValueAsString("SELECT n FROM generate_series(1, $ROWS) AS g(n) ORDER BY n")}}
                    """.trimIndent(),
                ).`when`()
                .post("/api/v1/templates")
                .thenReturn()
        // 409 is fine: a re-run finds its own fixture already there.
        if (template.statusCode() !in setOf(CREATED, CONFLICT)) {
            throw AssertionError("Template $TEMPLATE failed (${template.statusCode()}): ${template.body().asString()}")
        }
    }

    /** Creates the pipeline (409 → already there, so fetch its id) and returns its UUID. */
    private fun ensurePipeline(): String {
        val nodes =
            """[
              { "id": "rows", "type": "DQL", "source": "$DATASOURCE", "template": { "id": "$TEMPLATE", "version": 1 },
                "output": { "target": "caller" }, "depends_on": [] }
            ]"""
        val first =
            given()
                .port(port)
                .contentType(ContentType.JSON)
                .asSession(adminSession)
                .body("""{"name": "$PIPELINE", "nodes": $nodes}""")
                .`when`()
                .post("/api/v1/pipelines")
                .thenReturn()
        if (first.statusCode() == CREATED) return first.jsonPath().getString("data.id")
        if (first.statusCode() != CONFLICT) {
            throw AssertionError("Pipeline $PIPELINE failed (${first.statusCode()}): ${first.body().asString()}")
        }

        @Suppress("UNCHECKED_CAST")
        val items =
            given()
                .port(port)
                .asSession(adminSession)
                .queryParam("limit", PIPELINE_PAGE)
                .`when`()
                .get("/api/v1/pipelines")
                .then()
                .statusCode(OK)
                .extract()
                .jsonPath()
                .getList("data.items", Map::class.java)
        return items
            .firstOrNull { it["name"] == PIPELINE }
            ?.let { it["id"].toString() }
            ?: error("pipeline $PIPELINE neither created nor listed — fixture state lost")
    }

    private fun exec(sql: String) {
        val pg = SharedE2e.postgres
        DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { c -> c.createStatement().use { it.execute(sql) } }
    }

    // ------------------------------------------------------------------ the writer hold

    /** One held download: [firstFlush] opens when the server's first flush has reached the wire; [release] lets it go on. */
    internal class Hold {
        val firstFlush = CountDownLatch(1)
        val release = CountDownLatch(1)
        val flushes = AtomicInteger(0)
    }

    /**
     * The real [CsvDownloadConverter] with one difference: the next download after a hold is armed writes through a stream
     * that flushes to the response and then waits for [Hold.release] at its first flush. Ordered first, so it is the
     * converter the CSV routes pick; every other write is the real converter's.
     */
    internal class HoldingCsvConverter(
        private val real: CsvDownloadConverter,
    ) : HttpMessageConverter<CsvDownload> by real,
        Ordered {
        override fun getOrder(): Int = Ordered.HIGHEST_PRECEDENCE

        override fun write(
            download: CsvDownload,
            contentType: MediaType?,
            outputMessage: HttpOutputMessage,
        ) {
            val hold = ARMED.getAndSet(null)
            if (hold == null) {
                real.write(download, contentType, outputMessage)
                return
            }
            real.write(CsvDownload { stream -> download.writeTo(HoldingStream(stream, hold)) }, contentType, outputMessage)
        }
    }

    private class HoldingStream(
        private val delegate: OutputStream,
        private val hold: Hold,
    ) : OutputStream() {
        override fun write(b: Int) = delegate.write(b)

        override fun write(
            b: ByteArray,
            off: Int,
            len: Int,
        ) = delegate.write(b, off, len)

        override fun flush() {
            delegate.flush()
            if (hold.flushes.incrementAndGet() == 1) {
                hold.firstFlush.countDown()
                hold.release.await(HOLD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            }
        }

        override fun close() = delegate.close()
    }

    @TestConfiguration(proxyBeanMethods = false)
    internal class HoldConfiguration {
        @Bean
        fun csv1338HoldingCsvConverter(): HoldingCsvConverter = HoldingCsvConverter(CsvDownloadConverter())
    }

    companion object {
        private const val WS = "c1338000-0000-0000-0000-000000000001"
        private const val WS_NAME = "csv1338-ws"
        private const val ADMIN = "c1338000-0000-0000-0000-0000000000a1"
        private const val ADMIN_EMAIL = "csv1338-admin@datapipelines.test"
        private const val DATASOURCE = "csv1338-pg"
        private const val TEMPLATE = "test/csv1338_rows.sql"
        private const val PIPELINE = "test/csv1338_rowspipe"

        private const val ROWS = 5L
        private const val COMPLETE = "n\n1\n2\n3\n4\n5\n"
        private const val HOLD_TIMEOUT_SECONDS = 30L
        private const val PIPELINE_PAGE = 200
        private const val OK = 200
        private const val CREATED = 201
        private const val CONFLICT = 409

        /** The hold the next CSV download takes; this class's own context serves no other CSV download. */
        private val ARMED = AtomicReference<Hold?>(null)

        private val SECRET: String get() = SharedApp.jwtSecret

        /** The shared contexts' containers, per-JVM secrets and one `google` provider, as the one-provider root registers them. */
        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) {
            registry.add("spring.datasource.url") { SharedE2e.postgres.jdbcUrl }
            registry.add("spring.datasource.username") { SharedE2e.postgres.username }
            registry.add("spring.datasource.password") { SharedE2e.postgres.password }
            registry.add("datapipelines.redis.password") { "" }
            registry.add("datapipelines.redis.host") { SharedE2e.redisHost }
            registry.add("datapipelines.redis.port") { SharedE2e.redisPort }
            registry.add("datapipelines.jwt.secret") { SharedApp.jwtSecret }
            registry.add("datapipelines.db.encryption-key") { SharedApp.encryptionKey }
            registry.add("datapipelines.auth.oidc.providers[0].name") { "google" }
            registry.add("datapipelines.auth.oidc.providers[0].client-id") { "test-google-client-id" }
            registry.add("datapipelines.auth.oidc.providers[0].client-secret") { "test-google-client-secret" }
            registry.add("datapipelines.auth.oidc.providers[0].issuer-uri") { SharedApp.oidc.issuerFor("google") }
            registry.add("datapipelines.auth.oidc.providers[0].display-name") { "Test google" }
        }
    }
}

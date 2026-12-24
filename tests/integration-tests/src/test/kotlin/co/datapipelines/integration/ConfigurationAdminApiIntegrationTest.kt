package co.datapipelines.integration

import co.datapipelines.application.configuration.ConfigurationTag
import co.datapipelines.web.configuration.ActivitySetting
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.util.UUID

/** Requests to the packaged server on a private copy of the metadata database. */
class ConfigurationAdminApiIntegrationTest {
    @TempDir
    lateinit var directory: Path

    private val client = HttpClient.newHttpClient()

    @Test
    fun restrictedPreviewAudit() {
        val database =
            FleetInstallation.revised
                .copy("preview_audit")
                .database.database
        val runtime = DriverManagerDataSource(database.jdbcUrl, MetadataLogins.RUNTIME, database.password)
        ConfigurationSchemaFixture(JdbcTemplate(runtime)).checkPreviewAudit()
    }

    @Test
    fun degradedRecovery() {
        Fleet(directory).use { fleet ->
            val site = FleetInstallation.revised.copy("api_recovery")
            val server = fleet.start(site)
            val original = site.head()
            server.change(site, "preview", 7).statusCode() shouldBe 200
            site.head() shouldBe original
            server.change(site, "save", 7).statusCode() shouldBe 200
            val saved = site.head()
            saved.revision shouldBe original.revision + 1
            site.whileSingletonIsLocked { server.ask("tick") }
            server.state()["admission"].textValue() shouldBe "degraded"
            for (action in listOf("preview", "save")) {
                val correlation = UUID.randomUUID()
                val response = server.change(site, action, 8, correlation)
                response.statusCode() shouldBe 503
                parsedJson(response.body())["error"]["code"].textValue() shouldBe "configuration.unavailable"
                val sql = "SELECT action FROM public.system_config_audit WHERE correlation_id = ? AND outcome = 'failure'"
                site.migrator.queryForList(sql, String::class.java, correlation) shouldBe listOf(action)
                site.head() shouldBe saved
            }
            server.ask("tick")
            server.awaitState("normal", saved.revision)
            server.change(site, "preview", 8).statusCode() shouldBe 200
        }
    }

    private fun FleetServer.change(
        site: FleetInstallation,
        action: String,
        value: Int,
        correlation: UUID = UUID.randomUUID(),
    ): HttpResponse<String> {
        val body = """{"changes":[{"key":"${ActivitySetting.KEY}","action":"set","value":$value}]}"""
        val proposal = HttpRequest.BodyPublishers.ofString(body)
        val request =
            HttpRequest
                .newBuilder()
                .header("Cookie", FleetServer.session)
                .header(E2eSession.CSRF_HEADER, E2eSession.CSRF_TOKEN)
                .header("Origin", origin.toString())
                .header("Content-Type", "application/json")
                .header("DP-Correlation-Id", correlation.toString())
                .header("If-Match", ConfigurationTag.format(site.head()))
        if (action == "preview") {
            request.uri(origin.resolve("/api/system/v1/admin/configuration/preview")).POST(proposal)
        } else {
            request
                .uri(origin.resolve("/api/system/v1/admin/configuration/values"))
                .PUT(proposal)
                .header("Idempotency-Key", UUID.randomUUID().toString())
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }
}

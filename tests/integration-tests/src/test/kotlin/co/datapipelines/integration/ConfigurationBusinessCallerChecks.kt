package co.datapipelines.integration

import co.datapipelines.auth.BusinessRequestAuthorizer
import co.datapipelines.integration.ConfigurationApiClient.Companion.BASE
import co.datapipelines.integration.ConfigurationApiClient.Companion.ROUTES
import co.datapipelines.integration.ConfigurationApiClient.Companion.window
import co.datapipelines.web.configuration.ActivitySetting
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.restassured.response.Response
import io.restassured.specification.RequestSpecification
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.util.UUID

/**
 * #1366: a verified Business administrator is no caller of the configuration page or its routes, on the one posture where
 * such a person exists: Business on, with a caller port. [mutation] builds the fixture's own valid write, so the system
 * administrator's edit and the refused one differ only in the session cookie and the bearer.
 */
internal class ConfigurationBusinessCallerChecks(
    database: SharedE2e.SharedPostgresRef,
    private val systemSession: String,
    private val pageContext: String,
    private val mutation: () -> RequestSpecification,
) {
    private val migrator = JdbcTemplate(DriverManagerDataSource(database.jdbcUrl, MetadataLogins.MIGRATOR, database.password))

    fun run() {
        val before = stored()
        val (first, tag) = window()
        val edited = if (first == EDITED) EDITED + 1 else EDITED
        val saved = observed("system administrator", "PUT", "values", system().save(edited, tag))
        saved.statusCode() shouldBe 200
        val after = stored()
        after.counts shouldBe before.counts.map { it + 1 }
        after.head shouldNotBe before.head
        val (target, current) = window()
        target shouldBe edited

        refused("PUT", "values", business().save(edited + REFUSED, current))
        window().first shouldBe edited
        refused("POST", "preview", business().header("If-Match", current).body(window(edited + REFUSED)).post("$BASE/preview"))
        for ((method, route) in ROUTES) if (method == "GET") refused(method, route, business().get("$BASE/$route"))
        refused("GET", PAGE, business().get(PAGE))
        val reader = observed(CALLER, "GET", "$PAGE as text/html", business().accept("text/html").get(PAGE))
        reader.statusCode() shouldBe 302
        reader.header("Location") shouldBe "/login"
        discloses(reader)
        withClue("the state after the Business administrator's requests") { stored() shouldBe after }
        window().first shouldBe edited
    }

    private fun system() = mutation().cookie(E2eSession.COOKIE, systemSession)

    /** The fixture's bearer write to a Business route: the CSRF pair, the page context and no session cookie. */
    private fun business() =
        mutation()
            .redirects()
            .follow(false)
            .header("Authorization", "Bearer admin")
            .header(BusinessRequestAuthorizer.PAGE_CONTEXT_HEADER, pageContext)

    private fun RequestSpecification.save(
        value: Int,
        tag: String,
    ): Response =
        header("If-Match", tag)
            .header("Idempotency-Key", UUID.randomUUID().toString())
            .body(window(value))
            .put("$BASE/values")

    /** The saved window and its tag, as the system administrator reads them. */
    private fun window(): Pair<Int, String> {
        val answer = system().get("$BASE/values")
        answer.statusCode() shouldBe 200
        val value = parsedJson(answer.asString())["data"]["values"][ActivitySetting.KEY]
        return value.intValue() to answer.header("ETag").also { it.startsWith("\"") shouldBe true }
    }

    /** A 403 or a CSRF code here would mean that the request was stopped before anything looked at the caller. */
    private fun refused(
        method: String,
        route: String,
        answer: Response,
    ) {
        withClue("$CALLER $method $route") {
            observed(CALLER, method, route, answer)
            answer.statusCode() shouldBe 401
            val body = parsedJson(answer.asString())
            body["error"]["code"].textValue() shouldBe "auth.api_key.missing"
            body.has("data") shouldBe false
            for (field in listOf("operation_id", "generation", "revision", "changed_keys")) body.findValues(field).size shouldBe 0
            discloses(answer)
        }
    }

    private fun discloses(answer: Response) {
        answer.header("Cache-Control") shouldContain "no-store"
        answer.asString() shouldNotContain "configuration-editor"
        answer.asString() shouldNotContain ActivitySetting.KEY
    }

    /** One line of the caller table's evidence: what was sent by name, and what came back. */
    private fun observed(
        who: String,
        method: String,
        route: String,
        answer: Response,
    ): Response {
        val carrier = if (who == CALLER) "Authorization" else E2eSession.COOKIE
        val code = answer.asString().takeIf { it.startsWith("{") }?.let { parsedJson(it)["error"]?.get("code")?.textValue() }
        val fields = listOf(who, method, route, carrier, "pair", answer.statusCode(), answer.header("Location") ?: "-", code ?: "-")
        println("1366-caller|business-port|" + fields.joinToString("|"))
        return answer
    }

    /** What the configuration tables hold: the counts of revisions, receipts and successes, then the head and the values. */
    private data class Stored(
        val counts: List<Int>,
        val head: List<Map<String, Any?>>,
        val values: List<Map<String, Any?>>,
    )

    private fun stored(): Stored {
        val tables = listOf("system_config_revisions", "system_config_commands", "system_config_audit WHERE outcome = 'success'")
        return Stored(
            counts = tables.map { requireNotNull(migrator.queryForObject("SELECT count(*) FROM public.$it", Int::class.java)) },
            head = migrator.queryForList("SELECT * FROM public.system_config_state"),
            values = migrator.queryForList("SELECT * FROM public.system_config_settings ORDER BY 1, 2, 3"),
        )
    }

    private companion object {
        const val CALLER = "Business administrator"
        const val PAGE = "/admin/configuration"
        const val EDITED = 9
        const val REFUSED = 5
    }
}

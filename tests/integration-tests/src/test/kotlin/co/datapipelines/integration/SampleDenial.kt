package co.datapipelines.integration

import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PagesTextKey
import io.kotest.matchers.shouldBe
import io.restassured.response.Response
import org.springframework.context.ApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import java.util.UUID
import javax.sql.DataSource

/** Sample HTML never echoes a machine code. Score its refusal from the denying boundary's own receipt. */
internal class SampleDenial(
    context: ApplicationContext,
) {
    private val sql = JdbcTemplate(context.getBean("dataSource", DataSource::class.java))

    fun snapshot(): Long = requireNotNull(sql.queryForObject("SELECT COALESCE(max(id), 0) FROM audit_log", Long::class.java))

    fun reason(
        response: Response,
        after: Long,
        key: String,
        path: String,
    ): String {
        standalone(response)
        val query =
            """
            SELECT details_json->>'reason' FROM audit_log
             WHERE id > ? AND event = 'auth.scope.denied' AND key_id = ? AND details_json->>'path' = ?
            """.trimIndent()
        return requireNotNull(sql.queryForList(query, String::class.java, after, key, path).single())
    }

    fun refusal(
        response: Response,
        after: Long,
        actor: String,
    ): String {
        standalone(response)
        val query =
            """
            SELECT details_json->>'code' FROM audit_log
             WHERE id > ? AND event = 'auth.scope.denied' AND user_id = ? AND details_json->>'operation' = 'page.read'
            """.trimIndent()
        return requireNotNull(sql.queryForList(query, String::class.java, after, UUID.fromString(actor)).single())
    }

    private fun standalone(response: Response) {
        val label = PagesTextKey.STATUS_FORBIDDEN
        val expected = Pages.statusDocuments().render(403, label, label, null, PagesPresentations.productionDefault(null))
        response.statusCode() shouldBe 403
        response.contentType().substringBefore(';') shouldBe "text/html"
        response.getHeader("Location") shouldBe null
        response.getHeader("HX-Redirect") shouldBe null
        response.getHeader("Content-Security-Policy") shouldBe expected.contentSecurityPolicy
        response.getHeader("X-Frame-Options") shouldBe "SAMEORIGIN"
        response.getHeader("Referrer-Policy") shouldBe "no-referrer"
        response.getHeader("Cache-Control") shouldBe "private, no-store"
        response.getHeader("X-Content-Type-Options") shouldBe "nosniff"
        response.getHeader("X-Robots-Tag") shouldBe "noindex"
        response.asByteArray().contentEquals(expected.body) shouldBe true
    }
}

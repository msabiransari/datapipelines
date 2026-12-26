package co.datapipelines.pages

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/** The normalized overlap matcher of behavior record S1, on hand-written entries. */
class PageRouteReservationsTest {
    private fun overlaps(
        entry: String,
        route: String,
    ) = PageRouteReservations.overlaps(entry, route.split('/').filter { it.isNotEmpty() })

    @Test
    fun `templates normalize to literals, one-segment parameters and a final subtree`() {
        PageRouteReservations.normalize("/api/v1/pipelines/{id}/runs") shouldBe "/api/v1/pipelines/{}/runs"
        PageRouteReservations.normalize("/mcp-server/*") shouldBe "/mcp-server/{}"
        PageRouteReservations.normalize("/site/**") shouldBe "/site/**"
        PageRouteReservations.normalize("/visualizations/*/preview") shouldBe "/visualizations/{}/preview"
        PageRouteReservations.normalize("/assets/{name:[a-z]+}.png") shouldBe "/assets/{}"
        PageRouteReservations.normalize("/") shouldBe "/"
        PageRouteReservations.namespace("/internal/business/") shouldBe "/internal/business/**"
    }

    @Test
    fun `literals match exactly, parameters within one segment and subtrees at segment boundaries`() {
        overlaps("/login/**", "/login") shouldBe true
        overlaps("/login/**", "/login/x/y") shouldBe true
        overlaps("/login/**", "/logins") shouldBe false
        overlaps("/compare/{}", "/compare/tools") shouldBe true
        overlaps("/compare/{}", "/compare") shouldBe false
        overlaps("/compare/{}", "/compare/a/b") shouldBe false
        overlaps("/docs", "/docs") shouldBe true
        overlaps("/docs", "/docs/{slug}") shouldBe false
        overlaps("/docs/{}", "/docs/{slug}") shouldBe true
        overlaps("/application/session/**", "/application/sessions") shouldBe false
        overlaps("/application/session/**", "/application/session/x") shouldBe true
    }

    @Test
    fun `a page placeholder meets a literal only when that literal is a slug`() {
        overlaps("/robots.txt", "/{page}") shouldBe false
        overlaps("/health", "/{page}") shouldBe true
        overlaps("/", "/") shouldBe true
        overlaps("/", "/{page}") shouldBe false
    }

    @Test
    fun `the packaged inventory holds the eleven roots and the two site files`() {
        val entries = PageRouteReservations.entries.toSet()
        PageRouteReservations.SEGMENT_ROOTS.forEach { root -> (entries.contains("$root/**")) shouldBe true }
        PageRouteReservations.SITE_FILES.forEach { file -> entries.contains(file) shouldBe true }
    }
}

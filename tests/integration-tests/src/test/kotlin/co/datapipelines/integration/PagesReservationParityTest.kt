package co.datapipelines.integration

import co.datapipelines.auth.PublicPaths
import co.datapipelines.authorization.ReservedRouteSnapshot
import co.datapipelines.pages.PageRouteReservations
import co.datapipelines.web.ui.site.SitePages
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test
import java.io.File

/**
 * **The packaged DP Pages reservation inventory equals the routes the platform holds** (#1347, behavior record S1).
 *
 * [PagesReservationInventory] rebuilds the set from the tracked controllers (class and method mappings, inherited
 * methods and the abstract conditional Business controllers included), PublicPaths.ENTRIES, the authorization
 * snapshot of reserved HTTP templates and restricted namespaces (which carries the dormant OAuth route contracts),
 * the eleven seeded roots and the two site files, minus only the B S1 marketing contributions. The sets are compared
 * for equality before any overlap check, so a broad root cannot hide a missing template. On a difference the
 * expected inventory is written to `build/pages-reservations/v1.txt`.
 */
class PagesReservationParityTest {
    private val expected = PagesReservationInventory.expected
    private val production = PageRouteReservations.entries

    @Test
    fun `the packaged inventory equals the independently enumerated set`() {
        val actual = production.toSet()
        if (actual != expected) writeExpected()
        withClue("entries the platform reserves that the packaged inventory lacks") {
            (expected - actual).joinToString("\n") shouldBe ""
        }
        withClue("packaged entries no tracked source contributes") {
            (actual - expected).joinToString("\n") shouldBe ""
        }
        withClue("the packaged inventory repeats an entry") { production.size shouldBe actual.size }
        println("event=pages.reservations.parity entries=${production.size} " + sourceCounts())
    }

    @Test
    fun `the seeds, files and namespaces are held independently of production`() {
        PageRouteReservations.SEGMENT_ROOTS shouldBe PagesReservationInventory.ROOTS
        PageRouteReservations.SITE_FILES shouldBe PagesReservationInventory.FILES
        ReservedRouteSnapshot.restrictedNamespaces shouldBe PagesReservationInventory.NAMESPACES
        PagesReservationInventory.NAMESPACES.forEach { PageRouteReservations.namespace("$it/") shouldBe "$it/**" }
        production.shouldContainAll(PagesReservationInventory.ROOTS.map { "$it/**" } + PagesReservationInventory.FILES)
        production.shouldContainAll(PagesReservationInventory.NAMESPACES.map { "$it/**" })
        // The dormant OAuth contracts arrive through the authorization snapshot whether or not their beans exist.
        production.shouldContainAll(listOf("/oauth2/authorize", "/oauth2/token", "/oauth2/revoke", "/oauth2/business/callback/{}"))
    }

    @Test
    fun `dropping a namespace, a root or a conditional template breaks parity`() {
        val conditional =
            PagesReservationInventory.templates.filter { it.conditional }.map { PagesReservationInventory.normalize(it.template) }
        withClue("no conditional controller template was found; the scan cannot prove the Business routes") {
            conditional.size shouldBeGreaterThan 0
        }
        val drops = listOf("/internal/business/**", "/oauth2/business/**", "/preview/**", "/admin/auth/business")
        conditional shouldContainAll listOf("/admin/auth/business")
        for (drop in drops) {
            val reduced = production.toSet() - drop
            withClue("dropping $drop leaves parity green") { reduced shouldNotBe expected }
            (expected - reduced).joinToString("\n") shouldBe drop
        }
        // The drop of /oauth2/business fails even though /oauth2 stays reserved as a root.
        production shouldContainAll listOf("/oauth2/**")
    }

    @Test
    fun `marketing pages are subtracted and reconcile with the site registry`() {
        val marketing = PagesReservationInventory.marketing
        val pages = sitePagePaths()
        withClue("site pages with no marketing controller template") {
            pages.filterNot { path -> marketing.any { matches(it, path) } }.joinToString("\n") shouldBe ""
        }
        withClue("marketing templates that no site page serves") {
            marketing.filterNot { template -> pages.any { matches(template, it) } }.joinToString("\n") shouldBe ""
        }
        PagesReservationInventory.MARKETING_WILDCARDS.forEach { pattern ->
            PublicPaths.ENTRIES.map { it.pattern } shouldContainAll listOf(pattern)
        }
        for (page in listOf("/", "/pricing", "/for/agencies", "/compare/dbt", "/mcp-server/postgres", "/faq")) {
            withClue("$page is reserved although it is only a marketing page") { PageRouteReservations.reservedBy(page) shouldBe null }
        }
        listOf("/health", "/site/**").forEach { production shouldContainAll listOf(it) }
    }

    @Test
    fun `descendants of the Pages roots are reserved and a segment neighbor is not`() {
        for (route in listOf("/pages-admin", "/pages-admin/sites/one", "/_pages/fragment", "/preview", "/preview/{slug}")) {
            withClue(route) { PageRouteReservations.intersects(route) shouldBe true }
        }
        for (route in listOf("/pages-administration", "/previews", "/application/sessions")) {
            withClue(route) { PageRouteReservations.intersects(route) shouldBe false }
        }
        PageRouteReservations.reservedBy("/oauth2/business/{provider}") shouldBe "/oauth2/**"
        PageRouteReservations.reservedBy("/templates/a/b") shouldBe "/templates/**"
    }

    private fun sitePagePaths(): List<String> = SitePages.ALL.map { it.path }

    private fun matches(
        template: String,
        path: String,
    ): Boolean {
        val parts = template.split('/').filter { it.isNotEmpty() }
        val segments = path.split('/').filter { it.isNotEmpty() }
        return parts.size == segments.size && parts.zip(segments).all { (part, segment) -> part == "{}" || part == segment }
    }

    private fun sourceCounts(): String = PagesReservationInventory.contributions.entries.joinToString(" ") { "${it.key}=${it.value.size}" }

    private fun writeExpected() {
        val out = File("build/pages-reservations/v1.txt")
        out.parentFile.mkdirs()
        out.writeText(expected.joinToString("\n", postfix = "\n"))
        println("event=pages.reservations.expected path=${out.absolutePath}")
    }
}

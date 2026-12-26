package co.datapipelines.integration

import co.datapipelines.application.pages.DesignCommands
import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.DesignCompilation
import co.datapipelines.application.pages.DesignEdit
import co.datapipelines.application.pages.DesignWriter
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignTransition
import co.datapipelines.pages.ExpectedDesign
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PagesTextKey
import co.datapipelines.pages.PostgresDesignRepository
import co.datapipelines.pages.ProtectedSelectionPort
import co.datapipelines.pages.SelectionDecision
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.restassured.RestAssured.given
import io.restassured.response.Response
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.JdbcTemplate
import java.util.UUID
import javax.sql.DataSource

/** Read over HTTP through the browser session, servlet filters, policy and persisted design store. */
class SavedPageReadsE2eTest : SharedOneProviderOidcE2eBase() {
    @LocalServerPort
    private var port: Int = 0

    @Autowired
    private lateinit var dataSource: DataSource

    @Autowired
    private lateinit var writer: DesignWriter

    @Autowired
    private lateinit var compilation: DesignCompilation

    @Autowired
    private lateinit var compatibility: DesignCompatibility

    @Test
    fun `the real private sample refuses authentication before parsing and isolates its error document`() {
        val route = "/pages-admin/${UUID.randomUUID()}/pages/${UUID.randomUUID()}/sample"
        val response =
            given()
                .port(port)
                .redirects()
                .follow(false)
                .accept("text/html")
                .get(route)
        standalone(response, 401)
        response.asString() shouldNotContain "auth."
        val neighbor =
            given()
                .port(port)
                .redirects()
                .follow(false)
                .accept("text/html")
                .get(route.removeSuffix("/sample"))
        neighbor.statusCode() shouldBe 302
    }

    @Test
    fun `the saved version pins the private document and the next read observes a revoked membership`() {
        val sql = JdbcTemplate(dataSource)
        val actor = UUID.randomUUID()
        val workspace = UUID.randomUUID()
        val email = "$actor@private.test"
        sql.update("INSERT INTO workspaces (id, name, display_name) VALUES (?, ?, 'Private')", workspace, "w-$workspace")
        sql.update(
            "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active) VALUES (?, ?, 'Reader', 'test', ?, TRUE)",
            actor,
            email,
            actor.toString(),
        )
        sql.update("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES (?, ?, 'viewer')", workspace, actor)
        val session = E2eSession.jwt(SharedApp.jwtSecret, actor.toString(), email, workspace = "w-$workspace")
        val address = DesignAddress(workspace, DesignKind.PAGE, UUID.randomUUID())
        val digest = release(address, actor)
        val route = "/pages-admin/$workspace/pages/${address.id}"
        val query = "?version=1&hash=$digest"

        fun read(url: String) =
            given()
                .port(port)
                .cookie(E2eSession.COOKIE, session)
                .redirects()
                .follow(false)
                .accept("text/html")
                .get(url)
        val detail = read(route)
        detail.statusCode() shouldBe 200
        detail.asString() shouldContain digest
        val sample = read("$route/sample$query")
        standalone(sample, 200)
        sample.asString() shouldContain "Welcome"
        standalone(read("$route/sample$query&version=1"), 400)
        standalone(read("$route/sample$query&extra=1"), 400)
        standalone(read("$route/sample?version=1&hash=${"0".repeat(digest.length)}"), 409)
        standalone(read(route.replace(workspace.toString(), UUID.randomUUID().toString()) + "/sample$query"), 404)
        sql.update("DELETE FROM workspace_members WHERE workspace_id = ? AND user_id = ?", workspace, actor) shouldBe 1
        val lost = read("$route/sample$query")
        standalone(lost, 404)
        lost.asString() shouldNotContain "Welcome"
    }

    /** P2 release is a fixture boundary. Everything from the HTTP read on uses the stock beans. */
    private fun release(
        address: DesignAddress,
        actor: UUID,
    ): String {
        val commands = DesignCommands(writer, compilation, compatibility, true, ProtectedSelectionPort { SelectionDecision.Allowed })
        val first = commands.save(DesignEdit(address, actor, null), PagesAuthorityFixtures.staticPage("/welcome"))
        val digest =
            dataSource.connection.use {
                requireNotNull(PostgresDesignRepository(it, compatibility, false).find(address, 1)).digest
            }
        commands.change(address, ExpectedDesign(1, digest, first.revision), DesignTransition.RELEASE, actor)
        return digest
    }

    private fun standalone(
        response: Response,
        status: Int,
    ) {
        response.statusCode() shouldBe status
        response.contentType().substringBefore(';') shouldBe "text/html"
        response.getHeader("Location") shouldBe null
        response.getHeader("HX-Redirect") shouldBe null
        response.getHeader("Content-Length") shouldBe response.asByteArray().size.toString()
        val label = PagesTextKey.STATUS_UNAUTHORIZED
        val document = Pages.statusDocuments().render(401, label, label, null, PagesPresentations.productionDefault(null))
        response.getHeader("Content-Security-Policy") shouldBe document.contentSecurityPolicy
        response.getHeader("Referrer-Policy") shouldBe "no-referrer"
        response.getHeader("X-Frame-Options") shouldBe "SAMEORIGIN"
        response.getHeader("X-Content-Type-Options") shouldBe "nosniff"
        response.getHeader("X-Robots-Tag") shouldBe "noindex"
        response.getHeader("Cache-Control") shouldBe "private, no-store"
        response.asString() shouldNotContain "<script"
    }
}

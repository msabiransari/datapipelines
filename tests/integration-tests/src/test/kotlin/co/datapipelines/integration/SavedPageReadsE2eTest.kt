package co.datapipelines.integration

import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PagesTextKey
import co.datapipelines.pipeline.AuthoringGuard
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
    private lateinit var context: org.springframework.context.ApplicationContext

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
    fun `a viewer browses only the selected workspace and malformed version pins never disclose the saved design`() {
        val (session, seed) = savedReader(dataSource, context)
        val detail = readAs(session, seed.detail)
        detail.statusCode() shouldBe 200
        detail.asString() shouldContain seed.digest
        readAs(session, seed.root).asString() shouldContain seed.name
        for (uri in listOf(seed.tree, "${seed.tree}/search?q=${seed.name}")) {
            val result = readAs(session, uri, "application/json")
            result.statusCode() shouldBe 200
            result.getHeader("Cache-Control") shouldContain "no-store"
            result.jsonPath().getList<String>("data.nodes.href") shouldBe listOf(seed.detail)
            result.asString() shouldNotContain seed.digest
            result.asString() shouldNotContain "Welcome"
            val sibling = uri.replace(seed.address.workspaceId.toString(), UUID.randomUUID().toString())
            val concealed = readAs(session, sibling, "application/json")
            concealed.statusCode() shouldBe 404
            concealed.jsonPath().getString("error.code") shouldBe "workspace.not_found"
            concealed.asString() shouldNotContain seed.name
        }
        standalone(readAs(session, seed.sample), 200)
        for (value in listOf("0", "-1", "01", "2147483648", "1.0", "1e0", "")) {
            standalone(readAs(session, "${seed.detail}/sample?version=$value&hash=${seed.digest}"), 400)
        }
        for (value in listOf("", "g".repeat(64), "A".repeat(64), seed.digest.drop(1), "${seed.digest}0")) {
            standalone(readAs(session, "${seed.detail}/sample?version=1&hash=$value"), 400)
        }
        standalone(readAs(session, "${seed.sample}&hash=${seed.digest}"), 400)
        standalone(readAs(session, "${seed.detail}/sample?hash=${seed.digest}"), 400)
        standalone(readAs(session, "${seed.detail}/sample?version=1"), 400)
        standalone(readAs(session, "${seed.detail}/sample?version=2&hash=${seed.digest}"), 404)
        standalone(readAs(session, seed.absent().sample), 404)
        standalone(readAs(session, seed.sample), 200)
    }

    private fun readAs(
        session: String,
        url: String,
        accept: String = "text/html",
    ) = given()
        .port(port)
        .cookie(E2eSession.COOKIE, session)
        .redirects()
        .follow(false)
        .accept(accept)
        .get(url)

    @Test
    fun `unrestricted viewers on an authoring deployment can read drafts`() {
        context.getBean(AuthoringGuard::class.java).developmentPosture shouldBe true
        val (session, seed, actor) = savedReader(dataSource, context)
        val fixture = SavedPageFixture(context)
        val draft = fixture.draft(seed.address.workspaceId, actor)
        val next = fixture.draft(seed.address.workspaceId, actor, seed)
        readAs(session, draft.root).asString() shouldContain draft.name
        readAs(session, draft.detail).statusCode() shouldBe 200
        readAs(session, "${draft.detail}?version=1").statusCode() shouldBe 200
        standalone(readAs(session, draft.sample), 200)
        readAs(session, "${next.detail}?version=2").statusCode() shouldBe 200
        standalone(readAs(session, next.sample), 200)
    }

    @Test
    fun `the saved version pins the private document and the next read observes a revoked membership`() {
        val (session, seed, actor) = savedReader(dataSource, context)
        val sql = JdbcTemplate(dataSource)
        val workspace = seed.address.workspaceId
        val route = seed.detail
        val query = seed.query
        val digest = seed.digest

        fun read(url: String) = readAs(session, url)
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
        if (status != 200) {
            val title =
                when (status) {
                    400 -> PagesTextKey.STATUS_BAD_REQUEST
                    401 -> PagesTextKey.STATUS_UNAUTHORIZED
                    403 -> PagesTextKey.STATUS_FORBIDDEN
                    404 -> PagesTextKey.STATUS_NOT_FOUND
                    409 -> PagesTextKey.STATUS_CHANGED
                    else -> error("Unspecified sample refusal $status")
                }
            val expected = Pages.statusDocuments().render(status, title, title, null, PagesPresentations.productionDefault(null))
            response.asByteArray().contentEquals(expected.body) shouldBe true
            (response.asByteArray().size <= 4096) shouldBe true
            response.asString() shouldNotContain "Welcome"
        }
        for (header in listOf("Content-Security-Policy", "Referrer-Policy", "X-Frame-Options", "X-Content-Type-Options", "X-Robots-Tag")) {
            response.headers().getValues(header).size shouldBe 1
        }
        response.getHeader("Content-Security-Policy") shouldBe document.contentSecurityPolicy
        response.getHeader("Referrer-Policy") shouldBe "no-referrer"
        response.getHeader("X-Frame-Options") shouldBe "SAMEORIGIN"
        response.getHeader("X-Content-Type-Options") shouldBe "nosniff"
        response.getHeader("X-Robots-Tag") shouldBe "noindex"
        response.getHeader("Cache-Control") shouldBe "private, no-store"
        response.asString() shouldNotContain "<script"
    }
}

internal data class SavedReader(
    val session: String,
    val seed: SavedRoutes,
    val actor: UUID,
)

internal fun savedReader(
    dataSource: DataSource,
    context: org.springframework.context.ApplicationContext,
): SavedReader {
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
    val seed = SavedPageFixture(context).seed(workspace.toString(), actor.toString())
    return SavedReader(session, seed, actor)
}

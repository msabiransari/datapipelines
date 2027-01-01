package co.datapipelines.integration

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import co.datapipelines.logcapture.capturingLogEvents
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PagesTextKey
import co.datapipelines.pipeline.AuthoringGuard
import co.datapipelines.web.api.CorrelationId
import co.datapipelines.web.ui.pages.PagesSampleController
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.restassured.RestAssured.given
import io.restassured.response.Response
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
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

    @Test
    fun `only an unexpected sample failure produces a single correlated and private diagnostic`() {
        val (session, seed) = savedReader(dataSource, context)
        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        val wrong = "0".repeat(64)
        val mismatched = "${seed.detail}/sample?version=1&hash=$wrong"
        val controller = PagesSampleController::class.java.name
        standalone(readAs(session, seed.sample), 200)
        val refusals =
            capturingLogEvents(root) {
                standalone(readAs(session, seed.absent().sample), 404)
                standalone(readAs(session, mismatched), 409)
            }
        refusals.filter { it.loggerName == controller && it.level == Level.ERROR }.size shouldBe 0
        val sql = JdbcTemplate(dataSource)
        val update = "UPDATE page_versions SET body_hash = ? WHERE object_id = ? AND body_hash = ?"
        lateinit var response: Response
        val events =
            try {
                sql.update(update, wrong, seed.address.id, seed.digest) shouldBe 1
                capturingLogEvents(root) { response = readAs(session, mismatched) }
            } finally {
                sql.update(update, seed.digest, seed.address.id, wrong) shouldBe 1
            }
        standalone(readAs(session, seed.sample), 200)
        standalone(response, 500)
        val errors = events.filter { it.loggerName == controller && it.level == Level.ERROR }
        errors.size shouldBe 1
        val event = errors.single()
        event.throwableProxy shouldBe null
        val id = event.mdcPropertyMap[CorrelationId.MDC_KEY]
        id.isNullOrBlank() shouldBe false
        id shouldBe response.getHeader(CorrelationId.HEADER)
        val message = event.formattedMessage
        for (part in listOf(
            "GET",
            "500",
            seed.address.workspaceId.toString(),
            seed.address.id.toString(),
            "java.lang.IllegalStateException",
        )) {
            message shouldContain part
        }
        for (secret in listOf("Welcome", "hash=", wrong, seed.digest, "page_versions", "SELECT")) {
            message shouldNotContain secret
        }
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
                    500 -> PagesTextKey.STATUS_FAULT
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
    SharedE2e.insertHumanUser(
        jdbc = sql,
        id = actor,
        email = email,
        displayName = "Reader",
        provider = "test",
        providerSubject = actor.toString(),
        isActive = true,
        isAdmin = false,
    )
    sql.update("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES (?, ?, 'viewer')", workspace, actor)
    val session = E2eSession.jwt(SharedApp.jwtSecret, actor.toString(), email, workspace = "w-$workspace")
    val seed = SavedPageFixture(context).seed(workspace.toString(), actor.toString())
    return SavedReader(session, seed, actor)
}

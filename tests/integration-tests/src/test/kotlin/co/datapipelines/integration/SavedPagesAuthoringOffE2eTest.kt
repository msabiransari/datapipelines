package co.datapipelines.integration

import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PagesTextKey
import co.datapipelines.pipeline.AuthoringGuard
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.restassured.RestAssured.given
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.context.TestPropertySource
import javax.sql.DataSource

@TestPropertySource(properties = ["datapipelines.deployment.authoring-enabled=false"])
class SavedPagesAuthoringOffE2eTest : SharedOneProviderOidcE2eBase() {
    @LocalServerPort
    private var port: Int = 0

    @Autowired
    private lateinit var dataSource: DataSource

    @Autowired
    private lateinit var context: org.springframework.context.ApplicationContext

    @Test
    fun `a draft created after startup is absent on every private read`() {
        context.getBean(AuthoringGuard::class.java).developmentPosture shouldBe false
        val (session, seed, actor) = savedReader(dataSource, context)
        val draft = SavedPageFixture(context).draft(seed.address.workspaceId, actor)
        val list = readAs(session, seed.root)
        list.statusCode() shouldBe 200
        list.asString() shouldContain seed.name
        readAs(session, seed.detail).statusCode() shouldBe 200
        readAs(session, seed.sample).statusCode() shouldBe 200
        val tree = readAs(session, seed.tree, "application/json")
        tree.statusCode() shouldBe 200
        tree.asString() shouldContain seed.name
        tree.asString() shouldNotContain draft.name
        val sample = readAs(session, draft.sample)
        val title = PagesTextKey.STATUS_NOT_FOUND
        val expected = Pages.statusDocuments().render(404, title, title, null, PagesPresentations.productionDefault(null))
        assertSoftly {
            list.asString() shouldNotContain draft.name
            readAs(session, draft.detail).statusCode() shouldBe 404
            readAs(session, "${draft.detail}?version=1").statusCode() shouldBe 404
            sample.statusCode() shouldBe 404
            sample.contentType().substringBefore(';') shouldBe "text/html"
            sample.asByteArray().contentEquals(expected.body) shouldBe true
        }
    }

    @Test
    fun `a released page stays readable while its newer draft stays hidden`() {
        context.getBean(AuthoringGuard::class.java).developmentPosture shouldBe false
        val (session, seed, actor) = savedReader(dataSource, context)
        val next = SavedPageFixture(context).draft(seed.address.workspaceId, actor, seed)
        readAs(session, seed.root).asString() shouldContain seed.name
        val detail = readAs(session, seed.detail)
        detail.statusCode() shouldBe 200
        detail.asString() shouldContain seed.digest
        readAs(session, "${seed.detail}?version=1").statusCode() shouldBe 200
        readAs(session, seed.sample).statusCode() shouldBe 200
        assertSoftly {
            detail.asString() shouldNotContain next.digest
            readAs(session, "${seed.detail}?version=2").statusCode() shouldBe 404
            readAs(session, next.sample).statusCode() shouldBe 404
        }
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

    companion object {
        @BeforeAll
        @JvmStatic
        fun clearDraftsBeforeBoot() = E2eClean.beforeContext()
    }
}

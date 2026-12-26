package co.datapipelines.integration

import co.datapipelines.application.pages.DesignCommands
import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.DesignWriter
import co.datapipelines.application.promotion.DesignTransferStorage
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.SaveContext
import co.datapipelines.dependencies.SaveOutcome
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.PortableDesign
import co.datapipelines.web.pipelines.PromotionService
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.restassured.RestAssured.given
import org.springframework.context.ApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import java.util.UUID
import javax.sql.DataSource

/** Materialize only on the source. The receiver's first write must come from the signed HTTP steps. */
internal class PagesPromotionProbe(
    private val author: ApplicationContext,
    private val workspace: UUID,
    private val actor: UUID,
) {
    private val scope = OwnerScope.Workspace(workspace)

    fun releaseSample(): PortableDesign {
        val shapeBody =
            """
            {"name":"FaqEntry","fields":[
              {"id":"question","label":"Question","type":"STRING","nullable":false},
              {"id":"answer","label":"Answer","type":"STRING","nullable":false}],
             "projections":{"public":["question","answer"],"editor":["question","answer"]}}
            """.trimIndent()
        val shape = install(DesignKind.SHAPE, shapeBody, "[]", 1)
        val pin = """{"family":"shape","name":"FaqEntry","version":1,"body_hash":"${shape.digest}"}"""
        return install(DesignKind.PAGE, PagesAuthorityFixtures.FAQ_PAGE.decodeToString(), "[$pin]", 2)
    }

    private fun install(
        kind: DesignKind,
        body: String,
        pins: String,
        format: Int,
    ): PortableDesign {
        val bytes = """{"definition":$body,"version":1,"pins":$pins}""".toByteArray()
        val candidate = PortableDesign.decode(kind, bytes, format, bytes.size, 64)
        val port =
            DesignTransferStorage(
                kind,
                JdbcTemplate(author.getBean("dataSource", DataSource::class.java)),
                author.getBean(DesignCommands::class.java),
                author.getBean(DesignWriter::class.java),
                author.getBean(DesignCompatibility::class.java),
            ).port
        (port.saveRelease(SaveContext(scope, actor), candidate, candidate.digest) is SaveOutcome.Added) shouldBe true
        val key = requireNotNull(port.resolvePinTarget(scope, candidate.name))
        port.setPointerIfNone(scope, key, candidate.version) shouldBe true
        return candidate
    }

    fun promote(
        name: String,
        workspaceName: String,
    ) = author.getBean(PromotionService::class.java).promoteSelection(
        workspace,
        workspaceName,
        actor,
        false,
        mapOf(FamilyKey("page") to listOf(name)),
    )

    fun verifyReceiver(
        receiver: ApplicationContext,
        page: PortableDesign,
        session: String,
    ): UUID {
        val sql = JdbcTemplate(receiver.getBean("dataSource", DataSource::class.java))
        val stored =
            sql.queryForMap(
                """
                SELECT p.id, p.current_version, v.body_hash, v.schema_format, v.status
                FROM pages p JOIN page_versions v ON p.id = v.object_id AND p.workspace_id = v.workspace_id
                WHERE p.workspace_id = ? AND p.name = ?
                """.trimIndent(),
                workspace,
                page.name,
            )
        stored["current_version"] shouldBe page.version
        stored["body_hash"] shouldBe page.digest
        stored["schema_format"] shouldBe 2
        stored["status"] shouldBe "RELEASED"
        val staged = "SELECT count(*) FROM promotion_staged_version WHERE workspace_id = ? AND family IN ('page', 'shape')"
        sql.queryForObject(staged, Long::class.java, workspace) shouldBe 0L
        val id = UUID.fromString(stored.getValue("id").toString())
        val sample =
            given()
                .port(requireNotNull(receiver.environment.getProperty("local.server.port")).toInt())
                .cookie(E2eSession.COOKIE, session)
                .redirects()
                .follow(false)
                .accept("text/html")
                .get("/pages-admin/$workspace/pages/$id/sample?version=${page.version}&hash=${page.digest}")
        sample.statusCode() shouldBe 200
        sample.asString() shouldContain "Synthetic question 1347"
        return id
    }
}

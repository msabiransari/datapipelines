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

    fun releaseSample(suffix: String = ""): PortableDesign = withShape(suffix, 1)

    fun seedPrior(name: String) {
        val body = PagesAuthorityFixtures.staticPage("/before-${name.lowercase()}").decodeToString().replace("About", name)
        install(DesignKind.PAGE, body, "[]", 1)
    }

    fun releaseNotice(
        name: String,
        version: Int,
        path: String,
        wording: String,
    ): PortableDesign {
        val body =
            PagesAuthorityFixtures
                .staticPage(path)
                .decodeToString()
                .replace("About", name)
                .replace("Who we are", wording)
        return install(DesignKind.PAGE, body, "[]", 1, version)
    }

    fun releasePair(suffix: String): List<PortableDesign> {
        val exposed = withShape(suffix, 2)
        val other =
            exposed.definition
                .decodeToString()
                .replace(exposed.name, "Peer$suffix")
                .replace("/questions", "/other")
        val pin = exposed.pins.single()
        val pins = """[{"family":"shape","name":"${pin.name}","version":1,"body_hash":"${pin.digest}"}]"""
        return listOf(exposed, install(DesignKind.PAGE, other, pins, 2, 2))
    }

    private fun withShape(
        suffix: String,
        version: Int,
    ): PortableDesign {
        val shapeName = "FaqEntry$suffix"
        val shapeBody =
            """
            {"name":"$shapeName","fields":[
              {"id":"question","label":"Question","type":"STRING","nullable":false},
              {"id":"answer","label":"Answer","type":"STRING","nullable":false}],
             "projections":{"public":["question","answer"],"editor":["question","answer"]}}
            """.trimIndent()
        val shape = install(DesignKind.SHAPE, shapeBody, "[]", 1)
        val pin = """{"family":"shape","name":"$shapeName","version":1,"body_hash":"${shape.digest}"}"""
        val pageBody =
            PagesAuthorityFixtures.FAQ_PAGE
                .decodeToString()
                .replace("FaqEntry@1", "$shapeName@1")
                .replace(""""name":"Faq"""", """"name":"Faq$suffix"""")
                .replace("/questions", "/questions${suffix.lowercase()}")
        return install(DesignKind.PAGE, pageBody, "[$pin]", 2, version)
    }

    fun seedShape(body: ByteArray): PortableDesign = install(DesignKind.SHAPE, body.decodeToString(), "[]", 1)

    private fun install(
        kind: DesignKind,
        body: String,
        pins: String,
        format: Int,
        version: Int = 1,
    ): PortableDesign {
        val bytes = """{"definition":$body,"version":$version,"pins":$pins}""".toByteArray()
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
        port.setPointerIfNone(scope, key, candidate.version) shouldBe (version == 1)
        return candidate
    }

    fun promote(
        name: String,
        workspaceName: String,
    ) = promotePages(listOf(name), workspaceName)

    fun promotePages(
        names: List<String>,
        workspaceName: String,
    ) = author.getBean(PromotionService::class.java).promoteSelection(
        workspace,
        workspaceName,
        actor,
        false,
        mapOf(FamilyKey("page") to names),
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
        val before = liveCalls(receiver)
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
        liveCalls(receiver) shouldBe before
        return id
    }

    // Each boot has its own registry. Earlier promotion tests may already have run pipelines.
    private fun liveCalls(receiver: ApplicationContext): List<Double> {
        val registry = receiver.getBean(Class.forName("io.micrometer.core.instrument.MeterRegistry"))
        val count = Class.forName("io.micrometer.core.instrument.Counter").getMethod("count")
        val names = listOf("datapipelines.executions.total", "datapipelines.executions.aborted", "datapipelines.result.source_reads")
        return names.map { name ->
            val search = registry.javaClass.getMethod("find", String::class.java).invoke(registry, name)
            val counters = search.javaClass.getMethod("counters").invoke(search) as Collection<*>
            counters.sumOf { count.invoke(it) as Double }
        }
    }
}

package co.datapipelines.integration

import co.datapipelines.application.pages.ClosedDesignReader
import co.datapipelines.application.pages.DesignCommands
import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.DesignCompilation
import co.datapipelines.application.pages.DesignEdit
import co.datapipelines.application.pages.DesignWriter
import co.datapipelines.application.pages.PageReleaseService
import co.datapipelines.application.pages.ShapeReleaseService
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignLimits
import co.datapipelines.pages.DesignStatus
import co.datapipelines.pages.DesignTransition
import co.datapipelines.pages.ExpectedDesign
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PostgresDesignRepository
import co.datapipelines.pages.ProtectedSelectionPort
import co.datapipelines.pages.SelectionDecision
import co.datapipelines.pages.SourceReader
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.ApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import java.util.UUID
import javax.sql.DataSource

/** Every verification reads committed versions on a separate connection from the command. */
class PagesDesignRestoreE2eTest : SharedOneProviderOidcE2eBase() {
    @Autowired
    private lateinit var context: ApplicationContext
    private val actor by lazy {
        val id = UUID.randomUUID()
        val email = "$id@example.invalid"
        jdbc.update(
            "INSERT INTO users(id, email, display_name, provider, provider_subject, is_active, is_admin) " +
                "VALUES (?, ?, 'Restore', 'test', ?, true, true)",
            id,
            email,
            id.toString(),
        ) shouldBe 1
        id
    }
    private val source get() = context.getBean("dataSource", DataSource::class.java)
    private val jdbc get() = JdbcTemplate(source)
    private val admission get() = context.getBean(DesignCompatibility::class.java)

    private fun workspace(): UUID {
        val id = UUID.randomUUID()
        jdbc.update("INSERT INTO workspaces (id, name, display_name) VALUES (?, ?, 'Restore')", id, "restore-$id") shouldBe 1
        return id
    }

    private fun commands(
        reader: SourceReader = ClosedDesignReader(),
        limits: DesignLimits = DesignLimits(),
    ): DesignCommands {
        val compilation =
            DesignCompilation(
                Pages.compiler(),
                context.getBean(PipelineRepository::class.java),
                reader,
                limits,
                PagesPresentations.productionDefault(null),
            )
        return DesignCommands(
            context.getBean(DesignWriter::class.java),
            compilation,
            admission,
            true,
            ProtectedSelectionPort { SelectionDecision.Allowed },
        )
    }

    private fun release(
        commands: DesignCommands,
        workspace: UUID,
        kind: DesignKind,
        body: ByteArray,
    ): DesignAddress {
        val address = DesignAddress(workspace, kind, UUID.randomUUID())
        commands.save(DesignEdit(address, actor, null), body)
        val expected = expected(address)
        when (kind) {
            DesignKind.PAGE -> PageReleaseService(commands).release(workspace, address.id, expected, actor)
            DesignKind.SHAPE -> ShapeReleaseService(commands).release(workspace, address.id, expected, actor)
        }
        read(address).status shouldBe DesignStatus.RELEASED
        return address
    }

    private fun read(address: DesignAddress) =
        source.connection.use {
            requireNotNull(PostgresDesignRepository(it, admission, true).find(address, 1))
        }

    private fun expected(address: DesignAddress) = read(address).let { ExpectedDesign(1, it.digest, it.head.revision) }

    private fun snapshot(address: DesignAddress): String {
        val table = if (address.kind == DesignKind.PAGE) "page" else "shape"
        return requireNotNull(
            jdbc.queryForObject(
                """
                SELECT jsonb_build_array(to_jsonb(h), (SELECT jsonb_agg(to_jsonb(v) ORDER BY v.version)
                    FROM ${table}_versions v WHERE v.workspace_id=h.workspace_id AND v.object_id=h.id))::text
                FROM ${table}s h
                WHERE h.workspace_id=? AND h.id=?
                """.trimIndent(),
                String::class.java,
                address.workspaceId,
                address.id,
            ),
        )
    }

    private fun refuse(
        commands: DesignCommands,
        address: DesignAddress,
        request: ExpectedDesign,
        code: String,
        status: Int,
    ) {
        val before = snapshot(address)
        val failure =
            shouldThrow<DatapipelinesException> {
                commands.change(address, request, DesignTransition.RESTORE, actor)
            }
        failure.code shouldBe code
        PagesErrorCodes.status(failure.code) shouldBe status
        snapshot(address) shouldBe before
    }

    private fun discard(
        commands: DesignCommands,
        address: DesignAddress,
    ) {
        commands.change(address, expected(address), DesignTransition.DISCARD, actor)
        read(address).status shouldBe DesignStatus.DISCARDED
    }

    private fun restore(
        commands: DesignCommands,
        address: DesignAddress,
        request: ExpectedDesign = expected(address),
    ) {
        commands.change(address, request, DesignTransition.RESTORE, actor)
        read(address).status shouldBe DesignStatus.RELEASED
    }

    @Test
    fun `restore of a discarded page requires its exact shape to be restored first`() {
        val commands = commands()
        val workspace = workspace()
        val shape = release(commands, workspace, DesignKind.SHAPE, shapeBody)
        val page = release(commands, workspace, DesignKind.PAGE, PagesAuthorityFixtures.FAQ_PAGE)
        discard(commands, page)
        discard(commands, shape)
        val request = expected(page)
        refuse(commands, page, request, "page.incompatible", 409)
        read(page).status shouldBe DesignStatus.DISCARDED
        restore(commands, shape)
        restore(commands, page, request)
    }

    @Test
    fun `idempotent restore of an already released page still checks the shape`() {
        val commands = commands()
        val workspace = workspace()
        val shape = release(commands, workspace, DesignKind.SHAPE, shapeBody)
        val page = release(commands, workspace, DesignKind.PAGE, PagesAuthorityFixtures.FAQ_PAGE)
        val before = snapshot(page)
        restore(commands, page)
        snapshot(page) shouldBe before
        discard(commands, shape)
        refuse(commands, page, expected(page), "page.incompatible", 409)
        read(page).status shouldBe DesignStatus.RELEASED
    }

    @Test
    fun `restore checks the stored byte ceiling for each kind and status`() {
        val ordinary = commands()
        val narrow = commands(limits = DesignLimits(maxDesignBytes = 64))
        for (kind in listOf(DesignKind.SHAPE, DesignKind.PAGE)) {
            for (discarded in listOf(true, false)) {
                withClue("$kind " + if (discarded) "discarded" else "already released") {
                    val bytes = if (kind == DesignKind.PAGE) PagesAuthorityFixtures.staticPage("/test") else shapeBody
                    val address = release(ordinary, workspace(), kind, bytes)
                    if (discarded) discard(ordinary, address)
                    val request = expected(address)
                    refuse(narrow, address, request, "page.limit_exceeded", 413)
                    read(address).status shouldBe if (discarded) DesignStatus.DISCARDED else DesignStatus.RELEASED
                    restore(ordinary, address, request)
                }
            }
        }
    }

    private val shapeBody =
        """
        {"name":"FaqEntry","fields":[
          {"id":"question","label":"Question","type":"STRING","nullable":false},
          {"id":"answer","label":"Answer","type":"STRING","nullable":false}],
         "projections":{"public":["question","answer"],"editor":["question","answer"]}}
        """.trimIndent().toByteArray()
}

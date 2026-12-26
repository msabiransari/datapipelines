package co.datapipelines.integration

import co.datapipelines.application.pages.DesignCommands
import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.DesignCompilation
import co.datapipelines.application.pages.DesignEdit
import co.datapipelines.application.pages.DesignWriter
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignStatus
import co.datapipelines.pages.DesignVersion
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PostgresDesignRepository
import co.datapipelines.pages.ProtectedSelectionPort
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.ApplicationContext
import java.util.UUID
import javax.sql.DataSource

class PagesDesignImportE2eTest : SharedOneProviderOidcE2eBase() {
    @Autowired
    private lateinit var context: ApplicationContext
    private val workspace = UUID.fromString("defa0000-0000-0000-0000-000000000001")
    private val actor = UUID.randomUUID()
    private val address = DesignAddress(workspace, DesignKind.PAGE, UUID.randomUUID())
    private val source get() = context.getBean("dataSource", DataSource::class.java)

    @Test
    fun `ordinary receive preserves sparse version numbers and cannot overwrite a release or select on replay`() {
        val target = address
        val writer = context.getBean(DesignWriter::class.java)
        val compatibility = context.getBean(DesignCompatibility::class.java)
        val selection = ProtectedSelectionPort { error("Private import requested direct selection") }
        val commands =
            DesignCommands(
                writer,
                context.getBean(DesignCompilation::class.java),
                context.getBean(DesignCompatibility::class.java),
                false,
                selection,
            )

        fun receive(
            number: Int,
            path: String,
        ) = commands.receive(target, PagesAuthorityFixtures.staticPage(path)) { db, candidate ->
            PostgresDesignRepository(db, compatibility, false).importRelease(target, number, candidate, actor)
        }

        fun select(number: Int) =
            writer.locked(target) { db ->
                PostgresDesignRepository(db, compatibility, false).selectIfAbsent(target, number)
            }

        receive(7, "/original").currentVersion shouldBe null
        val original = requireNotNull(readSelected(target, 7))
        original.status shouldBe DesignStatus.RELEASED
        original.digest shouldBe
            commands.validate(target, PagesAuthorityFixtures.staticPage("/original")).let {
                (it as CompileResult.Compiled).design.digest
            }
        receive(12, "/later").currentVersion shouldBe null
        select(12) shouldBe true
        select(7) shouldBe false
        val later = requireNotNull(readSelected(target, 12)).head
        later.currentVersion shouldBe 12
        receive(7, "/original") shouldBe later
        shouldThrow<DatapipelinesException> { receive(7, "/different") }.code shouldBe PagesErrorCodes.PAGE_CONFLICT
        readSelected(target, 7)?.digest shouldBe original.digest
        readSelected(target, 7)?.head shouldBe later
        val author = DesignCommands(writer, context.getBean(DesignCompilation::class.java), compatibility, true, selection)
        author.save(DesignEdit(target, actor, null), PagesAuthorityFixtures.staticPage("/first"))
        readSelected(target, 13)?.status shouldBe DesignStatus.DRAFT
        shouldThrow<DatapipelinesException> { receive(13, "/first") }.code shouldBe PagesErrorCodes.PAGE_CONFLICT
        readSelected(target, 13)?.status shouldBe DesignStatus.DRAFT
    }

    private fun readSelected(
        address: DesignAddress,
        number: Int,
    ): DesignVersion? =
        source.connection.use { PostgresDesignRepository(it, context.getBean(DesignCompatibility::class.java), true).find(address, number) }
}

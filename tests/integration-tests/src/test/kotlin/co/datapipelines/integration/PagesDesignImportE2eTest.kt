package co.datapipelines.integration

import co.datapipelines.application.pages.DesignCommands
import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.DesignCompilation
import co.datapipelines.application.pages.DesignEdit
import co.datapipelines.application.pages.DesignWriter
import co.datapipelines.application.promotion.DesignTransferStorage
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.SaveContext
import co.datapipelines.dependencies.SaveOutcome
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignStatus
import co.datapipelines.pages.DesignVersion
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PortableDesign
import co.datapipelines.pages.PostgresDesignRepository
import co.datapipelines.pages.ProtectedSelectionPort
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.ApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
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

    @Test
    fun `transfer port uses the permanent name across databases and checks the stored body under the real writer`() {
        val writer = context.getBean(DesignWriter::class.java)
        val compatibility = context.getBean(DesignCompatibility::class.java)
        val port =
            DesignTransferStorage(
                DesignKind.PAGE,
                JdbcTemplate(source),
                context.getBean(DesignCommands::class.java),
                writer,
                compatibility,
            ).port
        val scope = OwnerScope.Workspace(workspace)
        val name = "imports/p${address.id}"
        val body = PagesAuthorityFixtures.staticPage("/private").decodeToString().replaceFirst("About", name)
        val bytes = """{"definition":$body,"version":24,"pins":[]}""".toByteArray()
        val item = PortableDesign.decode(DesignKind.PAGE, bytes, 1, bytes.size, 64)
        val save = SaveContext(scope, actor)
        port.resolvePinTarget(scope, name) shouldBe null
        (port.saveRelease(save, item, item.digest) is SaveOutcome.Added) shouldBe true
        val key = requireNotNull(port.resolvePinTarget(scope, name))
        key.key.singleComponent() shouldBe name
        port.setPointerIfNone(scope, key, 24) shouldBe true
        port.findPointer(scope, key)?.currentVersion shouldBe 24
        port.listReleasedVersions(scope, key).single().bodyHash shouldBe item.digest
        port.listStoredObjects(scope).single { it.name == name }.newestVersion shouldBe 24
        val stored = requireNotNull(port.readReleased(scope, key, 24))
        stored.encode(2).contentEquals(item.encode(1)) shouldBe true
        (port.saveRelease(save, item, item.digest) is SaveOutcome.Unchanged) shouldBe true
        port.resolvePinTarget(OwnerScope.Workspace(UUID.randomUUID()), name) shouldBe null
    }

    private fun readSelected(
        address: DesignAddress,
        number: Int,
    ): DesignVersion? =
        source.connection.use { PostgresDesignRepository(it, context.getBean(DesignCompatibility::class.java), true).find(address, number) }
}

package co.datapipelines.integration

import co.datapipelines.application.pages.DesignCommands
import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.DesignCompilation
import co.datapipelines.application.pages.DesignEdit
import co.datapipelines.application.pages.DesignWriter
import co.datapipelines.application.promotion.DesignTransferStorage
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey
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
import co.datapipelines.web.pipelines.PromotionStagingValidation
import co.datapipelines.web.pipelines.PromotionStepFamilies
import co.datapipelines.web.pipelines.PromotionStepShape
import co.datapipelines.web.pipelines.StepItem
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.mockk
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

    @Test
    fun `the locked stage port checks the exact inactive shape without exposing either object`() {
        val shapeName = "Entry" + UUID.randomUUID().toString().take(8)
        val pageName = "Guide" + UUID.randomUUID().toString().take(8)
        val body =
            """
            {"name":"$shapeName","fields":[
              {"id":"question","label":"Question","type":"STRING","nullable":false},
              {"id":"answer","label":"Answer","type":"STRING","nullable":false}],
             "projections":{"public":["question","answer"],"editor":["question","answer"]}}
            """.trimIndent()
        val raw = """{"definition":$body,"version":1,"pins":[]}""".toByteArray()
        val shape = PortableDesign.decode(DesignKind.SHAPE, raw, 1, raw.size, 64)
        val page =
            PagesAuthorityFixtures.FAQ_PAGE
                .decodeToString()
                .replace("FaqEntry", shapeName)
                .replaceFirst("Faq", pageName)

        fun offer(digest: String): PortableDesign {
            val pin = """{"family":"shape","name":"$shapeName","version":1,"body_hash":"$digest"}"""
            val wire = """{"definition":$page,"version":3,"pins":[$pin]}""".toByteArray()
            return PortableDesign.decode(DesignKind.PAGE, wire, 2, wire.size, 64)
        }
        val candidate = offer(shape.digest)
        val family = context.getBean(PromotionStepFamilies::class.java).of(FamilyKey("page"))
        val staging = context.getBean(PromotionStagingValidation::class.java)

        fun check(design: PortableDesign) {
            val item = StepItem(mockk<PromotionStepShape.Entry>(), design.digest, design.name, emptySet(), design)
            family.validateForStaging(workspace, item, stagingValidation = staging)
        }
        shouldThrow<DatapipelinesException> { check(candidate) }
        stageShape(shape)
        check(candidate)
        shouldThrow<DatapipelinesException> { check(offer("f".repeat(64))) }.code shouldBe PagesErrorCodes.PAGE_CONFLICT
        val db = JdbcTemplate(source)
        db.queryForObject("SELECT count(*) FROM pages WHERE workspace_id=? AND name=?", Int::class.java, workspace, pageName) shouldBe 0
        db.queryForObject("SELECT count(*) FROM shapes WHERE workspace_id=? AND name=?", Int::class.java, workspace, shapeName) shouldBe 0
    }

    private fun stageShape(design: PortableDesign) {
        val operation = UUID.randomUUID()
        val db = JdbcTemplate(source)
        SharedE2e.insertHumanUser(
            jdbc = db,
            id = actor,
            email = "$actor@example.invalid",
            displayName = "Transfer",
            provider = "test",
            providerSubject = actor.toString(),
            isActive = true,
            isAdmin = false,
        )
        db.update(
            """
            INSERT INTO promotion_receive(workspace_id, operation_id, peer_actor_id, peer_key_id, target_deployment, plan_sha256)
            VALUES (?, ?, ?, 'synthetic-peer', 'local-test', ?)
            """.trimIndent(),
            workspace,
            operation,
            actor,
            design.digest,
        )
        db.update(
            """
            INSERT INTO promotion_receipt(workspace_id, operation_id, step_id, family, format_version, payload_sha256, receipt_bytes)
            VALUES (?, ?, 1, 'shape', 1, ?, ?)
            """.trimIndent(),
            workspace,
            operation,
            design.digest,
            byteArrayOf(1),
        )
        db.update(
            """
            INSERT INTO promotion_staged_version(
                workspace_id, family, canonical_identity, logical_name, display_name, version, portable_bytes, body_hash,
                format_version, pins_json, local_requirements_json, impact_facts_json, source_operation_id, source_step_id)
            VALUES (?, 'shape', ?, ?, ?, 1, ?, ?, 1, '[]', '[]', '{}', ?, 1)
            """.trimIndent(),
            workspace,
            LogicalObjectKey.of(design.name).encode(),
            design.name,
            design.name,
            design.encode(1),
            design.digest,
            operation,
        )
    }

    private fun readSelected(
        address: DesignAddress,
        number: Int,
    ): DesignVersion? =
        source.connection.use { PostgresDesignRepository(it, context.getBean(DesignCompatibility::class.java), true).find(address, number) }
}

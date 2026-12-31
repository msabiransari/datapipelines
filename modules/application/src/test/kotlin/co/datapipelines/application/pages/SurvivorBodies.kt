package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.promotion.BuiltInPromotableFamilies
import co.datapipelines.application.promotion.DesignPromotableFamily
import co.datapipelines.application.promotion.DesignTransferStorage
import co.datapipelines.application.promotion.PromotionReceiveRepository
import co.datapipelines.application.promotion.PromotionStagedVersionRepository
import co.datapipelines.application.promotion.StagedVersionRecord
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignLimits
import co.datapipelines.pages.ExpectedDesign
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PortableDesign
import co.datapipelines.pages.PostgresDesignRepository
import co.datapipelines.pages.RefusingProtectedSelectionPort
import co.datapipelines.pages.witness.RegisteredMigrationPin
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessHead
import io.mockk.mockk
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.time.Instant
import java.util.UUID

/** Bodies whose only difference is the one capability a narrow fleet lacks. */
internal object SurvivorBodies {
    val SHAPE =
        """
        {"name":"FaqEntry","fields":[
          {"id":"question","label":"Question","type":"STRING","nullable":false},
          {"id":"answer","label":"Answer","type":"STRING","nullable":false}],
         "projections":{"public":["question","answer"],"editor":["question","answer"]}}
        """.trimIndent().toByteArray()

    /** Page format 1 over the oldest components. */
    val PLAIN = page("About", "/about", "heading@1", """"text":"Welcome"""")

    /** Page format 1 as well, over one newer component. */
    val NEWER_COMPONENT = page("Notes", "/notes", "text@1", """"text":"Newer component"""")

    /** Page format 2: it carries sample rows. */
    val SAMPLE =
        """
        {"name":"Faq","site":"community","route":"/questions","title":"Questions",
         "metadata":{"description":"Synthetic questions","index":true},"layout":"single-column@1",
         "theme":{"preset":"light"},"access_policy":"public-directory",
         "slots":{"main":[{"id":"entries","component":"table@1","binding":"faq",
           "props":{"caption":"Questions","columns":[{"field":"question","label":"Question"}]}}]},
         "parameters":{},"bindings":{"faq":{"type":"faq","records":"FaqEntry@1/public","cardinality":"many","required":true}},
         "demo":{"inputs":{},"rows":{"faq":[{"question":"Synthetic question 1350","answer":"Synthetic answer"}]}}}
        """.trimIndent().toByteArray()

    private fun page(
        name: String,
        route: String,
        component: String,
        props: String,
    ) = """
        {"name":"$name","site":"community","route":"$route","title":"$name",
         "metadata":{"description":"Synthetic page","index":true},"layout":"single-column@1",
         "theme":{"preset":"light"},"access_policy":"public-directory",
         "slots":{"main":[{"id":"intro","component":"$component","props":{$props}}]},
         "parameters":{},"bindings":{}}
        """.trimIndent().toByteArray()
}

/** A fleet that reads and writes page format 1 only, over the current journal. */
internal val PagesCapabilities.pageNarrow: PagesCapabilities
    get() = narrowed(schemas = schemas + ("page" to 1..1), writers = writers + ("page" to 1..1))

/** A fleet whose journal reader knows the first frame format only. */
internal val PagesCapabilities.journalOne: PagesCapabilities get() = narrowed(schemas = schemas + ("witness-journal" to 1..1))

/** A fleet that lacks one component. */
internal fun PagesCapabilities.without(component: String): PagesCapabilities {
    check(component in catalogIds)
    return narrowed(catalogIds = catalogIds - component)
}

private fun PagesCapabilities.narrowed(
    catalogIds: Set<String> = this.catalogIds,
    schemas: Map<String, IntRange> = this.schemas,
    writers: Map<String, IntRange> = this.writers,
): PagesCapabilities {
    fun ranges(of: Map<String, IntRange>) = of.mapValues { (_, range) -> listOf(range.first.toLong(), range.last.toLong()) }
    return PagesCapabilities.decode(
        WitnessCoordinates.encode(
            mapOf("catalogIds" to catalogIds.sorted(), "schemas" to ranges(schemas), "writers" to ranges(writers)),
        ),
    )
}

/** The design commands exactly as this peer serves them. */
internal fun EnrolledPeerRig.Peer.commands(): DesignCommands =
    DesignCommands(
        writer(),
        DesignCompilation(
            Pages.compiler(),
            mockk(),
            ClosedDesignReader(),
            DesignLimits(),
            PagesPresentations.productionDefault(null),
        ),
        rules(),
        true,
        RefusingProtectedSelectionPort(),
    )

/** Saves a new page and answers its address. */
internal fun EnrolledPeerRig.Peer.page(
    workspace: UUID,
    body: ByteArray,
    actor: UUID,
): DesignAddress = DesignAddress(workspace, DesignKind.PAGE, UUID.randomUUID()).also { commands().save(DesignEdit(it, actor, null), body) }

internal fun EnrolledPeerRig.designer(): UUID =
    UUID.randomUUID().also {
        SharedPostgres.insertHumanUser(
            jdbc = owner,
            id = it,
            email = "$it@example.invalid",
            displayName = "Designer",
            provider = "test",
            providerSubject = it.toString(),
            isActive = true,
            isAdmin = true,
        )
    }

/** The released shape that a sample-bearing page pins. */
internal fun EnrolledPeerRig.releasedShape(
    peer: EnrolledPeerRig.Peer,
    workspace: UUID,
    actor: UUID,
) {
    val shape = DesignAddress(workspace, DesignKind.SHAPE, UUID.randomUUID())
    val commands = peer.commands()
    commands.save(DesignEdit(shape, actor, null), SurvivorBodies.SHAPE)
    ShapeReleaseService(commands).release(workspace, shape.id, expectedDesign(shape), actor)
}

private fun EnrolledPeerRig.expectedDesign(address: DesignAddress): ExpectedDesign =
    checkNotNull(
        jdbc.execute(
            ConnectionCallback { db ->
                val row = requireNotNull(PostgresDesignRepository(db, DesignCompatibility(fleet), true).find(address, 1))
                ExpectedDesign(row.version, row.digest, row.head.revision)
            },
        ),
    )

/** The witness pin that a registered settlement migration of [workspace] leaves: one frame of the second format. */
internal fun EnrolledPeerRig.registerSettlement(workspace: UUID): WitnessHead =
    witness.writer.appendRegisteredMigrationPin(
        head(),
        RegisteredMigrationPin(
            installationId = identity.installation,
            workspaceId = workspace,
            bindingId = UUID.randomUUID(),
            bindingGeneration = 1L,
            operationId = UUID.randomUUID(),
            installedAt = "2026-12-29T00:00:00Z",
            writerContractVersion = 1,
            dedicatedLogin = "dp_settlement_runtime_b",
        ),
    )

/** One received page version that waits outside the retained history, in a transfer envelope of [format]. */
internal fun EnrolledPeerRig.stageEnvelope(
    peer: EnrolledPeerRig.Peer,
    workspace: UUID,
    actor: UUID,
    body: ByteArray,
    format: Int,
) {
    val envelope = """{"version":1,"definition":""".toByteArray() + body + ""","pins":[]}""".toByteArray()
    val design = PortableDesign.decode(DesignKind.PAGE, envelope, format, envelope.size, Int.MAX_VALUE)
    val named = NamedParameterJdbcTemplate(jdbc)
    val storage = DesignTransferStorage(DesignKind.PAGE, jdbc, peer.commands(), peer.writer(), peer.rules())
    val family = DesignPromotableFamily(BuiltInPromotableFamilies.PAGE, storage, mockk())
    val operation = UUID.randomUUID()
    val receipts = PromotionReceiveRepository(named)
    receipts.insertReceive(workspace, operation, actor, "fixture", "prod", design.digest)
    receipts.insertReceipt(workspace, operation, 1, "page", format, design.digest, """{"step":1}""".toByteArray())
    PromotionStagedVersionRepository(named).insertStaged(
        StagedVersionRecord(
            workspaceId = workspace,
            family = BuiltInPromotableFamilies.PAGE.key,
            canonicalIdentity = family.identity(OwnerScope.Workspace(workspace), design).key,
            logicalName = design.name,
            displayName = design.name,
            version = design.version,
            portableBytes = design.encode(format),
            bodyHash = design.digest,
            formatVersion = format,
            pinsJson = "[]",
            localRequirementsJson = "[]",
            impactFactsJson = "{}",
            sourceOperationId = operation,
            sourceStepId = 1,
            stagedAt = Instant.EPOCH,
        ),
    )
}

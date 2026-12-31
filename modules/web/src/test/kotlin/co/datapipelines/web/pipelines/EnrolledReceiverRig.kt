package co.datapipelines.web.pipelines

import co.datapipelines.application.dependencies.PostgresStatementCeiling
import co.datapipelines.application.endpoints.PublishedEndpointVersionRepository
import co.datapipelines.application.pages.ClosedDesignReader
import co.datapipelines.application.pages.DesignCommands
import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.DesignCompilation
import co.datapipelines.application.pages.DesignFleetFence
import co.datapipelines.application.pages.DesignWriter
import co.datapipelines.application.promotion.BuiltInPromotableFamilies
import co.datapipelines.application.promotion.DesignPromotableFamily
import co.datapipelines.application.promotion.DesignReceiveFence
import co.datapipelines.application.promotion.DesignTransferStorage
import co.datapipelines.application.promotion.PipelinePromotableFamily
import co.datapipelines.application.promotion.PipelineReleasedDef
import co.datapipelines.application.promotion.PromotionPayloadJson
import co.datapipelines.application.promotion.PromotionReceiveRepository
import co.datapipelines.application.promotion.PromotionStagedVersionRepository
import co.datapipelines.auth.ApiKeyKind
import co.datapipelines.auth.AuditLogger
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.KeyRole
import co.datapipelines.auth.WorkspaceRepository
import co.datapipelines.datasources.DatasourceRepository
import co.datapipelines.datasources.DefaultDatasourceRegistry
import co.datapipelines.dependencies.CodecLimits
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.PromotableFamily
import co.datapipelines.dependencies.PromotableFamilyDescriptor
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignLimits
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PortableDesign
import co.datapipelines.pages.RefusingProtectedSelectionPort
import co.datapipelines.parameters.ParameterSetRepository
import co.datapipelines.pipeline.PipelineDeserializer
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineSerializer
import co.datapipelines.pipeline.PipelineValidator
import co.datapipelines.pipeline.ValidationResult
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.visualization.DashboardRepository
import co.datapipelines.visualization.VisualizationRepository
import co.datapipelines.web.SharedPostgres
import co.datapipelines.web.pages.EnrolledWriterRig
import co.datapipelines.web.release.JdbcReleaseMutationGuard
import com.fasterxml.jackson.databind.ObjectMapper
import io.mockk.every
import io.mockk.mockk
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

/**
 * The production receiver over the shared PostgreSQL with both design families: the real receive, staged and audit
 * repositories, the real writer guard, the real route reader through [RetainedPageInventory] into
 * [PromotionInventoryService], and [DesignReceiveFence]. [enrolled] null is the stock server. Only the pipeline validator is a
 * double: it judges pipeline content no case here is about.
 */
internal class EnrolledReceiverRig(
    source: DataSource,
    private val enrolled: EnrolledWriterRig?,
    /** An existing workspace is the same receiver before and after its server was enrolled. */
    val workspace: UUID = UUID.randomUUID(),
) {
    val jdbc = JdbcTemplate(source)
    private val named = NamedParameterJdbcTemplate(jdbc)
    private val manager = DataSourceTransactionManager(source)
    private val guard = enrolled?.guard ?: JdbcReleaseMutationGuard(jdbc, LOCK_SECONDS)
    val pipelines = PipelineRepository(named)
    val writer = enrolled?.writer ?: DesignWriter(guard, TransactionTemplate(manager), jdbc, DesignFleetFence(jdbc, LOCK_SECONDS))
    private val rules = enrolled?.rules ?: DesignCompatibility(PagesCapabilities.verifyBuild(BUILD))
    val commands =
        DesignCommands(
            writer,
            DesignCompilation(
                Pages.compiler(),
                pipelines,
                ClosedDesignReader(),
                DesignLimits(),
                PagesPresentations.productionDefault(null),
            ),
            rules,
            true,
            RefusingProtectedSelectionPort(),
        )
    val shapes = design(BuiltInPromotableFamilies.SHAPE, DesignKind.SHAPE)
    val pages = design(BuiltInPromotableFamilies.PAGE, DesignKind.PAGE)
    val stagedVersions = PromotionStagedVersionRepository(named)
    val registry = registry()
    private val receipts = PromotionReceiveRepository(named)
    private val ceiling = PostgresStatementCeiling(source)

    val inventory =
        PromotionInventoryService(
            workspaces = WorkspaceRepository(named),
            datasources = DefaultDatasourceRegistry(DatasourceRepository(named), mockk()),
            deploymentName = DEPLOYMENT,
            authoringEnabled = false,
            storedReleases = PromotionStoredReleases(registry, stagedVersions),
            receiveRepository = receipts,
            continuity = enrolled?.continuity,
            retained = RetainedPageInventory(roots(), PromotionExposureWalk.Bound(Duration.ofSeconds(BUDGET), ceiling), MAX_VERSIONS),
            snapshot =
                TransactionTemplate(manager).apply {
                    isReadOnly = true
                    isolationLevel = TransactionTemplate.ISOLATION_REPEATABLE_READ
                },
        )

    val receiver =
        PromotionReceiveService(
            inventory,
            PromotionStepFamilies(registry.portable.map { PromotionStepFamilies.portFor(it) }, registry.portableKeys.toSet(), registry),
            AuditLogger(named, ObjectMapper()),
            TransactionTemplate(manager),
            authoringEnabled = false,
            guard = guard,
            deploymentName = DEPLOYMENT,
            receiveRepository = receipts,
            stagedVersionRepository = stagedVersions,
            exposureClassifier = receiverExposure(),
            designFence = DesignReceiveFence(writer),
        )

    val actor: UUID = UUID.randomUUID()
    val workspaceName = "er-${workspace.toString().take(TAG)}"
    val peer =
        AuthenticatedPrincipal(
            userId = actor,
            email = "peer@keys.invalid",
            displayName = "peer",
            authMethod = AuthMethod.PROMOTION,
            keyId = "PEER00000001",
            keyKind = ApiKeyKind.SERVER,
            keyRole = KeyRole.PROMOTION_RECEIVER,
        )

    init {
        SharedPostgres.insertHumanUser(
            jdbc = jdbc,
            id = actor,
            email = "$actor@example.invalid",
            displayName = "Peer",
            provider = "test",
            providerSubject = actor.toString(),
            isActive = true,
            isAdmin = true,
        )
        jdbc.update(
            "INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Receiver') ON CONFLICT DO NOTHING",
            workspace,
            workspaceName,
        )
    }

    /** One step carrying [design] alone, exactly as a sender would serialize it. */
    fun designStep(
        design: PortableDesign,
        stamp: String? = null,
        operation: UUID = UUID.randomUUID(),
        step: Int = 1,
    ): PromotionWire.PushStep {
        val family = if (design.kind == DesignKind.PAGE) pages else shapes
        val format = checkNotNull(family.descriptor.highestFormatVersion())
        val pins = design.pins.map { PromotionWire.StepPin(it.family, listOf(it.name), it.version, it.digest) }
        val payload = PromotionPayloadJson.read(family.encode(design, format))
        val entry = PromotionWire.StepEntry(listOf(design.name), design.version, design.digest, payload, pins)
        return sealed(family.descriptor.key, format, entry, stamp, operation, step)
    }

    /** One step carrying version 1 of an empty pipeline named [name]: a step of a family Pages continuity does not cover. */
    fun pipelineStep(name: String): PromotionWire.PushStep {
        val id = UUID.randomUUID()
        val body = """{"schema_version":1,"name":"$name","display_name":"Orders","description":"v1","nodes":[]}"""
        val canonical = PipelineSerializer().write(PipelineDeserializer().readOrThrow(body))
        val hash = pipelines.computeBodyHash(canonical)
        val release = PipelineReleasedDef(id, name, "Orders", 1, hash, Instant.now(), canonical, null)
        val family = registry.requirePortable(FamilyKey.PIPELINE)
        val payload = PromotionPayloadJson.read(encoded(family, release))
        val entry = PromotionWire.StepEntry(listOf(id.toString()), 1, hash, payload, emptyList())
        return sealed(FamilyKey.PIPELINE, 1, entry, null, UUID.randomUUID(), 1)
    }

    @Suppress("UNCHECKED_CAST")
    private fun encoded(
        family: PromotableFamily<*>,
        release: PipelineReleasedDef,
    ): ByteArray = (family as PromotableFamily<PipelineReleasedDef>).encode(release, 1)

    @Suppress("LongParameterList")
    private fun sealed(
        family: FamilyKey,
        format: Int,
        entry: PromotionWire.StepEntry,
        stamp: String?,
        operation: UUID,
        step: Int,
    ): PromotionWire.PushStep {
        val draft =
            PromotionWire.PushStep(
                workspace = workspaceName,
                sourceEnv = "dev",
                operationId = operation.toString(),
                stepId = step,
                planSha256 = ZERO,
                family = family.wire,
                formatVersion = format,
                entries = listOf(entry),
                payloadSha256 = ZERO,
                exposureStamp = stamp,
            )
        val planned = draft.copy(planSha256 = PromotionWireParser.planSha256(listOf(draft)))
        return planned.copy(payloadSha256 = PromotionWireParser.payloadSha256(planned))
    }

    /** The stamp the inventory answers now; null when the answer carries no complete comparison. */
    fun stamp(): String? = RetainedExposure.project(inventory.inventoryOf(workspaceName).families)?.stamp

    fun count(
        table: String,
        id: UUID = workspace,
    ): Long = checkNotNull(jdbc.queryForObject("SELECT count(*) FROM $table WHERE workspace_id = ?", Long::class.java, id))

    private fun design(
        descriptor: PromotableFamilyDescriptor,
        kind: DesignKind,
    ) = DesignPromotableFamily(descriptor, DesignTransferStorage(kind, jdbc, commands, writer, rules), pipelines)

    private fun roots(): RetainedPageRoots = if (enrolled == null) RetainedPageRoots { _, _ -> true } else SiteRouteRoots(named)

    private fun registry(): PromotableFamilyRegistry {
        val templates = TemplateRepository(named)
        val validator =
            mockk<PipelineValidator> {
                every { validate(any(), any()) } returns ValidationResult.VALID
                every { writesManagedLake(any(), any()) } returns false
            }
        val port = PipelineStepPort(PipelineImportService(pipelines, validator), pipelines, mockk())
        val base =
            BuiltInPromotableFamilies.readOnlyRegistry(
                pipelines,
                templates,
                ParameterSetRepository(named),
                VisualizationRepository(named),
                DashboardRepository(named),
                PublishedEndpointVersionRepository(named),
            )
        val providers =
            base.all.map { family ->
                if (family.descriptor.key == FamilyKey.PIPELINE) {
                    StepPortSaveHooks.family<PipelineReleasedDef>({ port }) { PipelinePromotableFamily(pipelines, templates, it) }
                } else {
                    family
                }
            }
        return PromotableFamilyRegistry.assemble(BuiltInPromotableFamilies.ALL, providers + shapes + pages)
    }

    companion object {
        const val DEPLOYMENT = "uat"
        private const val LOCK_SECONDS = 4
        private const val BUDGET = 5L
        private const val MAX_VERSIONS = 100
        private const val TAG = 8
        private val ZERO = "0".repeat(64)
        private val BUILD = requireNotNull(Pages::class.java.getResourceAsStream(PagesCapabilities.RESOURCE)).use { it.readBytes() }
        private val SHAPE =
            """
            {"name":"FaqEntry","fields":[
              {"id":"question","label":"Question","type":"STRING","nullable":false},
              {"id":"answer","label":"Answer","type":"STRING","nullable":false}],
             "projections":{"public":["question","answer"],"editor":["question","answer"]}}
            """.trimIndent()

        val shape: PortableDesign get() = portable(DesignKind.SHAPE, SHAPE, "[]")

        /** A static page; [title] changes its content and so its digest. */
        fun page(title: String = "About us"): PortableDesign =
            portable(
                DesignKind.PAGE,
                """
                {"name":"About","site":"community","route":"/about","title":"$title",
                 "metadata":{"description":"Who we are","index":true},"layout":"single-column@1",
                 "theme":{"preset":"light"},"access_policy":"public-directory",
                 "slots":{"main":[{"id":"intro","component":"heading@1","props":{"text":"Welcome"}}]},
                 "parameters":{},"bindings":{}}
                """.trimIndent(),
                "[]",
            )

        /** A page whose one binding names [pinned], which the receiver may or may not store. */
        fun recordPage(pinned: PortableDesign = shape): PortableDesign =
            portable(
                DesignKind.PAGE,
                """
                {"name":"Faq","site":"community","route":"/questions","title":"Questions",
                 "metadata":{"description":"Synthetic questions","index":true},"layout":"single-column@1",
                 "theme":{"preset":"light"},"access_policy":"public-directory",
                 "slots":{"main":[{"id":"entries","component":"table@1","binding":"faq",
                   "props":{"caption":"Questions","columns":[{"field":"question","label":"Question"}]}}]},
                 "parameters":{},"bindings":{"faq":{"type":"faq","records":"FaqEntry@1/public","cardinality":"many","required":true}}}
                """.trimIndent(),
                """[{"family":"shape","name":"${pinned.name}","version":1,"body_hash":"${pinned.digest}"}]""",
            )

        private fun portable(
            kind: DesignKind,
            body: String,
            pins: String,
        ): PortableDesign {
            val bytes = """{"definition":$body,"version":1,"pins":$pins}""".toByteArray()
            return PortableDesign.decode(kind, bytes, 1, bytes.size, CodecLimits().maxDepth)
        }
    }
}

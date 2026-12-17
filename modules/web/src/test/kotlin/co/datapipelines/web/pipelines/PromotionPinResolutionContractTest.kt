package co.datapipelines.web.pipelines

import co.datapipelines.application.endpoints.EndpointMethod
import co.datapipelines.application.endpoints.EndpointVersionBody
import co.datapipelines.application.endpoints.PublishedEndpointVersionRepository
import co.datapipelines.application.promotion.BuiltInPromotableFamilies
import co.datapipelines.application.promotion.DashboardPromotableFamily
import co.datapipelines.application.promotion.DashboardReleasedDef
import co.datapipelines.application.promotion.EndpointPromotableFamily
import co.datapipelines.application.promotion.EndpointReleasedDef
import co.datapipelines.application.promotion.FamilySaveHooks
import co.datapipelines.application.promotion.ParameterSetPromotableFamily
import co.datapipelines.application.promotion.ParameterSetReleasedDef
import co.datapipelines.application.promotion.PipelinePromotableFamily
import co.datapipelines.application.promotion.PipelineReleasedDef
import co.datapipelines.application.promotion.RegistryPromotionPinView
import co.datapipelines.application.promotion.StandardVersionedAdapter
import co.datapipelines.application.promotion.TemplatePromotableFamily
import co.datapipelines.application.promotion.TemplateReleasedDef
import co.datapipelines.application.promotion.VisualizationPromotableFamily
import co.datapipelines.application.promotion.VisualizationReleasedDef
import co.datapipelines.dependencies.DeclaredPin
import co.datapipelines.dependencies.ExtensionReleaseWrite
import co.datapipelines.dependencies.ExtensionStorageBridge
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LayeredPromotionPinView
import co.datapipelines.dependencies.LockedPinResult
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.OverlayPinEntry
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.PinSendResolution
import co.datapipelines.dependencies.PromotableExtensionTestSpi
import co.datapipelines.dependencies.PromotableFamily
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.dependencies.PromotionPinResolver
import co.datapipelines.dependencies.ReleaseVisibility
import co.datapipelines.dependencies.ScopedObjectKey
import co.datapipelines.dependencies.StoredObjectSummary
import co.datapipelines.dependencies.StoredPointerState
import co.datapipelines.dependencies.StoredReleaseSummary
import co.datapipelines.dependencies.StoredVersionState
import co.datapipelines.dependencies.StructuralPinResult
import co.datapipelines.dependencies.WirePin
import co.datapipelines.parameters.ParameterDefinition
import co.datapipelines.parameters.ParameterKind
import co.datapipelines.parameters.ParameterSetBody
import co.datapipelines.parameters.ParameterSetRepository
import co.datapipelines.parameters.SelectorSource
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.pipeline.TemplateType
import co.datapipelines.templates.Template
import co.datapipelines.templates.TemplateImport
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.typesystem.Dialect
import co.datapipelines.typesystem.LogicalType
import co.datapipelines.visualization.ArtifactRef
import co.datapipelines.visualization.DashboardBody
import co.datapipelines.visualization.DashboardLayout
import co.datapipelines.visualization.DashboardObjectType
import co.datapipelines.visualization.DashboardRepository
import co.datapipelines.visualization.DashboardSource
import co.datapipelines.visualization.EndUserLookup
import co.datapipelines.visualization.RendererKind
import co.datapipelines.visualization.RendererSpec
import co.datapipelines.visualization.VisualizationBody
import co.datapipelines.visualization.VisualizationOccurrence
import co.datapipelines.visualization.VisualizationRepository
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.ServiceLoader
import java.util.UUID

/**
 * #1291 D1 Commit-1 contract proof across all six built-in families and the `ServiceLoader` rank-7 extension family:
 * - Pure body-derived `declaredPins` with zero repository queries
 * - Unified promotion-only [RegistryPromotionPinView] + [LayeredPromotionPinView] over eligible, staged-only, and
 *   same-step tied `[B1, A1, B2]` entries (rejecting `DRAFT`/`DISCARDED`)
 * - Structural `400 pins_missing` / `pins_mismatch`, locked missing dependency, `409 pin_identity_mismatch`,
 *   `409 <family>.version_conflict`, and A4 rule 3 staged-only propagation.
 */
class PromotionPinResolutionContractTest {
    private val wsId = UUID.fromString("00000000-0000-0000-0000-000000000777")
    private val ws = OwnerScope.Workspace(wsId)
    private val pipeIdA = UUID.fromString("11111111-1111-1111-1111-111111111111")
    private val pipeIdB = UUID.fromString("22222222-2222-2222-2222-222222222222")
    private val pipeIdOther = UUID.fromString("33333333-3333-3333-3333-333333333333")
    private val paramSetId = UUID.fromString("44444444-4444-4444-4444-444444444444")
    private val vizId = UUID.fromString("55555555-5555-5555-5555-555555555555")
    private val dashId = UUID.fromString("66666666-6666-6666-6666-666666666666")
    private val hashTpl = "1".repeat(64)
    private val hashPs = "2".repeat(64)
    private val hashPipeA = "3".repeat(64)
    private val hashPipeB = "4".repeat(64)
    private val hashViz = "5".repeat(64)
    private val hashDrift = "f".repeat(64)

    @Test
    fun `all six built-ins and ServiceLoader rank-7 extension extract declaredPins purely with zero repository calls`() {
        val templates = mockk<TemplateRepository>(relaxed = false)
        val parameterSets = mockk<ParameterSetRepository>(relaxed = false)
        val pipelines = mockk<PipelineRepository>(relaxed = false)
        val visualizations = mockk<VisualizationRepository>(relaxed = false)
        val dashboards = mockk<DashboardRepository>(relaxed = false)
        val endpoints = mockk<PublishedEndpointVersionRepository>(relaxed = false)

        assertBuiltInDeclaredPins(templates, parameterSets, pipelines, visualizations, dashboards, endpoints)
        assertExtensionDeclaredPins()

        verify(exactly = 0) { templates.findVersionDetail(any(), any(), any()) }
        verify(exactly = 0) { pipelines.findByNameAnyStatus(any(), any()) }
        verify(exactly = 0) { parameterSets.findRecordByName(any(), any()) }
        verify(exactly = 0) { visualizations.findRecordByName(any(), any()) }
        verify(exactly = 0) { dashboards.findRecordByName(any(), any()) }
        verify(exactly = 0) { endpoints.findByPath(any(), any(), any(), any()) }
    }

    @Suppress("LongParameterList")
    private fun assertBuiltInDeclaredPins(
        templates: TemplateRepository,
        parameterSets: ParameterSetRepository,
        pipelines: PipelineRepository,
        visualizations: VisualizationRepository,
        dashboards: DashboardRepository,
        endpoints: PublishedEndpointVersionRepository,
    ) {
        TemplatePromotableFamily(templates, FamilySaveHooks.readOnlyForUnitTest())
            .declaredPins(ws, sampleTemplateDef()) shouldContainExactly
            listOf(DeclaredPin(FamilyKey.TEMPLATE, "acme/lib", 2, directKey = LogicalObjectKey.of("acme/lib")))
        ParameterSetPromotableFamily(parameterSets, templates, FamilySaveHooks.readOnlyForUnitTest())
            .declaredPins(ws, sampleParamSetDef()) shouldContainExactly
            listOf(DeclaredPin(FamilyKey.TEMPLATE, "acme/sel", 1, directKey = LogicalObjectKey.of("acme/sel")))
        PipelinePromotableFamily(pipelines, templates, FamilySaveHooks.readOnlyForUnitTest())
            .declaredPins(ws, samplePipelineDef()) shouldContainExactly
            listOf(
                DeclaredPin(FamilyKey.TEMPLATE, "acme/lib", 2, directKey = LogicalObjectKey.of("acme/lib")),
                DeclaredPin(FamilyKey.PIPELINE, "child_pipe", 1, directKey = null),
            )
        VisualizationPromotableFamily(visualizations, templates, hooks = FamilySaveHooks.readOnlyForUnitTest())
            .declaredPins(ws, sampleVizDef()) shouldBe emptyList()
        DashboardPromotableFamily(
            dashboards,
            templates,
            parameterSets,
            pipelines,
            visualizations,
            hooks = FamilySaveHooks.readOnlyForUnitTest(),
        ).declaredPins(ws, sampleDashboardDef()) shouldContainExactly
            listOf(
                DeclaredPin(FamilyKey.PARAMETER_SET, "regions", 1, directKey = null),
                DeclaredPin(FamilyKey.PIPELINE, "child_pipe", 1, directKey = null),
                DeclaredPin(FamilyKey.VISUALIZATION, "chart_one", 1, directKey = null),
                DeclaredPin(FamilyKey.TEMPLATE, "acme/lookup", 1, directKey = LogicalObjectKey.of("acme/lookup")),
            )
        val epDef = EndpointReleasedDef("/sales/v1/orders", EndpointMethod.GET, 1, hashDrift, EndpointVersionBody("child_pipe", 1, 30, ""))
        EndpointPromotableFamily(endpoints, pipelines, FamilySaveHooks.readOnlyForUnitTest()).declaredPins(ws, epDef) shouldContainExactly
            listOf(DeclaredPin(FamilyKey.PIPELINE, "child_pipe", 1, directKey = null))
    }

    private fun assertExtensionDeclaredPins() {
        val extensions = ServiceLoader.load(PromotableExtensionTestSpi::class.java).toList()
        extensions.shouldNotBeEmpty()
        val spi = extensions.single()

        @Suppress("UNCHECKED_CAST")
        val extFamily = spi.createFamily(StandardVersionedAdapter.factoryForBridge(noopBridge())) as PromotableFamily<Any>
        val sample = spi.fixtureSpec().sampleRecords.first()
        val extDef = extFamily.decode(sample.payloadBytes, sample.formatVersion)
        extFamily.declaredPins(ws, extDef) shouldContainExactly
            listOf(
                DeclaredPin(
                    family = FamilyKey.PIPELINE,
                    lookupKey = sample.pinnedPipelineName,
                    version = sample.pinnedPipelineVersion,
                    directKey = null,
                    assertedBodyHash = extFamily.pins(ws, extDef).single().bodyHash,
                ),
            )
    }

    private fun sampleTemplateDef(): TemplateReleasedDef =
        TemplateReleasedDef(
            Template(
                id = "acme/parent",
                engine = "freemarker",
                type = TemplateType.SQL,
                dialect = Dialect.POSTGRES,
                displayName = "Parent",
                description = "",
                body = "SELECT 1",
                imports = listOf(TemplateImport("acme/lib", 2, "lib")),
                version = 1,
                status = PipelineVersionStatus.RELEASED,
                bodyHash = hashTpl,
                createdAt = Instant.EPOCH,
                createdBy = wsId,
            ),
        )

    private fun sampleParamSetDef(): ParameterSetReleasedDef =
        ParameterSetReleasedDef(
            id = paramSetId,
            name = "regions",
            displayName = "Regions",
            version = 1,
            bodyHash = hashPs,
            releasedAt = Instant.EPOCH,
            body =
                ParameterSetBody(
                    displayName = "Regions",
                    parameters =
                        listOf(
                            ParameterDefinition(
                                name = "region",
                                label = "Region",
                                type = LogicalType.STRING,
                                kind = ParameterKind.SELECT,
                                source = SelectorSource(datasource = "pg", template = TemplateRef("acme/sel", 1)),
                            ),
                        ),
                ),
        )

    private fun samplePipelineDef(): PipelineReleasedDef {
        val pipeJson =
            """
            {
              "schema_version": 1,
              "name": "parent_pipe",
              "display_name": "Parent",
              "nodes": [
                {"id": "n1", "type": "DQL", "template": {"id": "acme/lib", "version": 2}, "datasource": "pg"},
                {"id": "n2", "type": "PIPELINE", "pipeline": {"name": "child_pipe", "version": 1}}
              ]
            }
            """.trimIndent()
        return PipelineReleasedDef(pipeIdA, "parent_pipe", "Parent", 1, hashPipeA, Instant.EPOCH, pipeJson, null)
    }

    private fun sampleVizDef(): VisualizationReleasedDef =
        VisualizationReleasedDef(
            id = vizId,
            name = "chart_one",
            displayName = "Chart One",
            version = 1,
            bodyHash = hashViz,
            releasedAt = Instant.EPOCH,
            body =
                VisualizationBody(
                    displayName = "Chart One",
                    renderer = RendererSpec(RendererKind.TABLE, "1"),
                    inputs = emptyMap(),
                    config = JsonNodeFactory.instance.objectNode(),
                ),
        )

    private fun sampleDashboardDef(): DashboardReleasedDef =
        DashboardReleasedDef(
            id = dashId,
            name = "exec_dash",
            displayName = "Exec",
            version = 1,
            bodyHash = hashDrift,
            releasedAt = Instant.EPOCH,
            body =
                DashboardBody(
                    displayName = "Exec",
                    parameterSet = ArtifactRef("regions", 1),
                    sources = listOf(DashboardSource("s1", ArtifactRef("child_pipe", 1))),
                    visualizations =
                        listOf(
                            VisualizationOccurrence("v1", DashboardObjectType.VISUALIZATION, ArtifactRef("chart_one", 1), emptyMap()),
                        ),
                    layout = DashboardLayout(),
                    endUserLookup = EndUserLookup(TemplateRef("acme/lookup", 1), "pg"),
                ),
        )

    @Test
    fun `promotion pin view resolves eligible, staged-only, same-step tied B1-A1-B2 and rejects draft, drift, mismatch and malformed`() {
        val spi = ServiceLoader.load(PromotableExtensionTestSpi::class.java).single()
        val extFamily = spi.createFamily(StandardVersionedAdapter.factoryForBridge(noopBridge()))
        val registry = assemblePinViewRegistry(spi, extFamily)
        val stagedKeyB = ScopedObjectKey(ws, LogicalObjectKey.of(pipeIdB.toString()))
        val view =
            RegistryPromotionPinView.layered(
                registry = registry,
                scope = ws,
                staged = listOf(OverlayPinEntry(FamilyKey.PIPELINE, stagedKeyB, "pipe_b", 1, hashPipeB, ReleaseVisibility.STAGED)),
            )

        assertBuiltInPinViewCases(registry, view)
        assertExtensionPinView(spi, extFamily, registry)
    }

    private fun assemblePinViewRegistry(
        spi: PromotableExtensionTestSpi,
        extFamily: PromotableFamily<*>,
    ): PromotableFamilyRegistry {
        val templates = mockk<TemplateRepository>(relaxed = true)
        val parameterSets = mockk<ParameterSetRepository>(relaxed = true)
        val pipelines = mockk<PipelineRepository>(relaxed = true)
        val visualizations = mockk<VisualizationRepository>(relaxed = true)
        val dashboards = mockk<DashboardRepository>(relaxed = true)
        val endpoints = mockk<PublishedEndpointVersionRepository>(relaxed = true)
        every { templates.existsId(wsId, any()) } returns false
        every { templates.findVersionDetail(wsId, any(), any()) } returns null
        every { pipelines.findByNameAnyStatus(wsId, any()) } returns null
        every { pipelines.findVersionDetail(wsId, any(), any()) } returns null
        every { templates.existsId(wsId, "acme/lib") } returns true
        every { templates.findVersionDetail(wsId, "acme/lib", 1) } returns
            mockk(relaxed = true) {
                every { status } returns PipelineVersionStatus.RELEASED
                every { bodyHash } returns hashTpl
            }
        every { templates.findVersionDetail(wsId, "acme/lib", 2) } returns
            mockk(relaxed = true) {
                every { status } returns PipelineVersionStatus.DRAFT
                every { bodyHash } returns hashDrift
            }
        every { pipelines.findByNameAnyStatus(wsId, "pipe_a") } returns mockk(relaxed = true) { every { id } returns pipeIdA }
        every { pipelines.findVersionDetail(wsId, pipeIdA, 1) } returns
            mockk(relaxed = true) {
                every { status } returns PipelineVersionStatus.RELEASED
                every { bodyHash } returns hashPipeA
            }
        return PromotableFamilyRegistry.assemble(
            declarations = BuiltInPromotableFamilies.ALL + spi.declaration(),
            providers =
                listOf(
                    TemplatePromotableFamily(templates, FamilySaveHooks.readOnlyForUnitTest()),
                    ParameterSetPromotableFamily(parameterSets, templates, FamilySaveHooks.readOnlyForUnitTest()),
                    PipelinePromotableFamily(pipelines, templates, FamilySaveHooks.readOnlyForUnitTest()),
                    VisualizationPromotableFamily(visualizations, templates, hooks = FamilySaveHooks.readOnlyForUnitTest()),
                    DashboardPromotableFamily(
                        dashboards,
                        templates,
                        parameterSets,
                        pipelines,
                        visualizations,
                        hooks = FamilySaveHooks.readOnlyForUnitTest(),
                    ),
                    EndpointPromotableFamily(endpoints, pipelines, FamilySaveHooks.readOnlyForUnitTest()),
                    extFamily,
                ) + BuiltInPromotableFamilies.localOnlyProviders(),
            requireBuiltIns = true,
            requireUsableStorage = false,
        )
    }

    private fun assertBuiltInPinViewCases(
        registry: PromotableFamilyRegistry,
        view: LayeredPromotionPinView,
    ) {
        val epDeclared = listOf(DeclaredPin(FamilyKey.PIPELINE, "pipe_b", 1))
        val sendRes = PromotionPinResolver.resolveForSend(view, epDeclared).shouldBeInstanceOf<PinSendResolution.Resolved>()
        sendRes.anyStagedOnly shouldBe true
        sendRes.pins.single().wirePin shouldBe WirePin(FamilyKey.PIPELINE, LogicalObjectKey.of(pipeIdB.toString()), 1, hashPipeB)

        val b2Declared = listOf(DeclaredPin(FamilyKey.PIPELINE, "pipe_a", 1))
        val b2Wire = listOf(WirePin(FamilyKey.PIPELINE, LogicalObjectKey.of(pipeIdA.toString()), 1, hashPipeA))
        PromotionPinResolver.verifyStructural(FamilyKey.PIPELINE, registry, b2Declared, b2Wire) shouldBe StructuralPinResult.Valid
        PromotionPinResolver
            .verifyLocked(view, b2Declared, b2Wire)
            .shouldBeInstanceOf<LockedPinResult.Verified>()
            .anyStagedOnly shouldBe false

        val draftDeclared = listOf(DeclaredPin(FamilyKey.TEMPLATE, "acme/lib", 2, directKey = LogicalObjectKey.of("acme/lib")))
        val draftWire = listOf(WirePin(FamilyKey.TEMPLATE, LogicalObjectKey.of("acme/lib"), 2, hashDrift))
        PromotionPinResolver.verifyLocked(view, draftDeclared, draftWire).shouldBeInstanceOf<LockedPinResult.MissingDependency>()

        val wrongOwnerWire = listOf(WirePin(FamilyKey.PIPELINE, LogicalObjectKey.of(pipeIdOther.toString()), 1, hashPipeA))
        val idMismatch =
            PromotionPinResolver.verifyLocked(view, b2Declared, wrongOwnerWire).shouldBeInstanceOf<LockedPinResult.IdentityMismatch>()
        idMismatch.expectedId shouldBe LogicalObjectKey.of(pipeIdOther.toString())
        idMismatch.foundId shouldBe LogicalObjectKey.of(pipeIdA.toString())

        val driftWire = listOf(WirePin(FamilyKey.PIPELINE, LogicalObjectKey.of(pipeIdB.toString()), 1, hashDrift))
        val conflict = PromotionPinResolver.verifyLocked(view, epDeclared, driftWire).shouldBeInstanceOf<LockedPinResult.VersionConflict>()
        conflict.expectedHash shouldBe hashDrift
        conflict.actualHash shouldBe hashPipeB
    }

    private fun assertExtensionPinView(
        spi: PromotableExtensionTestSpi,
        extFamily: PromotableFamily<*>,
        registry: PromotableFamilyRegistry,
    ) {
        @Suppress("UNCHECKED_CAST")
        val typedExt = extFamily as PromotableFamily<Any>
        val sample = spi.fixtureSpec().sampleRecords.first()
        val rawDef = typedExt.decode(sample.payloadBytes, sample.formatVersion)
        val placeholder = typedExt.declaredPins(ws, rawDef).single().assertedBodyHash!!
        val extBytes =
            sample.payloadBytes
                .decodeToString()
                .replace(placeholder, hashPipeB)
                .encodeToByteArray()
        val extDef = typedExt.decode(extBytes, sample.formatVersion)
        val extDeclared = typedExt.declaredPins(ws, extDef)
        val extPipeKey = ScopedObjectKey(ws, LogicalObjectKey.of(pipeIdB.toString()))
        val extView =
            LayeredPromotionPinView(
                RegistryPromotionPinView(registry, ws),
                listOf(
                    OverlayPinEntry(
                        FamilyKey.PIPELINE,
                        extPipeKey,
                        sample.pinnedPipelineName,
                        sample.pinnedPipelineVersion,
                        hashPipeB,
                        ReleaseVisibility.STAGED,
                    ),
                ),
            )
        val extSend = PromotionPinResolver.resolveForSend(extView, extDeclared).shouldBeInstanceOf<PinSendResolution.Resolved>()
        extSend.anyStagedOnly shouldBe true
        val extWire = extSend.pins.map { it.wirePin }
        PromotionPinResolver.verifyStructural(extFamily.descriptor.key, registry, extDeclared, extWire) shouldBe StructuralPinResult.Valid
        val extLocked = PromotionPinResolver.verifyLocked(extView, extDeclared, extWire).shouldBeInstanceOf<LockedPinResult.Verified>()
        extLocked.anyStagedOnly shouldBe true

        // 7. Rank-7 asserted bodyHash mismatch caught before writes as 400 pins_mismatch
        val badHashExtWire = listOf(extWire.single().copy(bodyHash = hashDrift))
        PromotionPinResolver
            .verifyStructural(extFamily.descriptor.key, registry, extDeclared, badHashExtWire)
            .shouldBeInstanceOf<StructuralPinResult.Mismatch>()
    }

    private fun noopBridge(): ExtensionStorageBridge =
        object : ExtensionStorageBridge {
            override fun listObjects(scope: OwnerScope): List<StoredObjectSummary> = emptyList()

            override fun listReleasedVersions(
                scope: OwnerScope,
                key: ScopedObjectKey,
            ): List<StoredReleaseSummary> = emptyList()

            override fun readReleasedBytes(
                scope: OwnerScope,
                key: ScopedObjectKey,
                version: Int,
            ): ByteArray? = null

            override fun existsByName(
                scope: OwnerScope,
                name: String,
            ): Boolean = false

            override fun findStoredVersion(
                scope: OwnerScope,
                key: ScopedObjectKey,
                version: Int,
            ): StoredVersionState? = null

            override fun findPointer(
                scope: OwnerScope,
                key: ScopedObjectKey,
            ): StoredPointerState? = null

            override fun resolvePinTarget(
                scope: OwnerScope,
                lookupKey: String,
            ): ScopedObjectKey? = null

            override fun insertReleased(write: ExtensionReleaseWrite): Boolean = false

            override fun setPointerIfNone(
                scope: OwnerScope,
                key: ScopedObjectKey,
                version: Int,
            ): Boolean = false
        }
}

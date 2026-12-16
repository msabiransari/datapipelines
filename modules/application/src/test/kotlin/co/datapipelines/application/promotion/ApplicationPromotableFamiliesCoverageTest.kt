package co.datapipelines.application.promotion

import co.datapipelines.application.endpoints.EndpointMethod
import co.datapipelines.application.endpoints.EndpointVersionBody
import co.datapipelines.application.endpoints.PublishedEndpointVersionRepository
import co.datapipelines.application.endpoints.StoredEndpointReleaseRow
import co.datapipelines.dependencies.CodecLimits
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.SaveContext
import co.datapipelines.dependencies.ScopedObjectKey
import co.datapipelines.parameters.ParameterSetBody
import co.datapipelines.parameters.ParameterSetRepository
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.TemplateType
import co.datapipelines.pipeline.release.StoredReleaseRow
import co.datapipelines.pipeline.release.StoredReleaseVersion
import co.datapipelines.templates.Template
import co.datapipelines.templates.TemplateImport
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.typesystem.Dialect
import co.datapipelines.visualization.ArtifactRef
import co.datapipelines.visualization.DashboardBody
import co.datapipelines.visualization.DashboardLayout
import co.datapipelines.visualization.DashboardObjectType
import co.datapipelines.visualization.DashboardRepository
import co.datapipelines.visualization.DashboardSource
import co.datapipelines.visualization.RendererKind
import co.datapipelines.visualization.RendererSpec
import co.datapipelines.visualization.VisualizationBody
import co.datapipelines.visualization.VisualizationOccurrence
import co.datapipelines.visualization.VisualizationRepository
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/** Exercises all six built-in PromotableFamily storage callbacks, codecs, digests, pins, requirements, and codec guards. */
class ApplicationPromotableFamiliesCoverageTest {
    private val wsId = UUID.fromString("00000000-0000-0000-0000-000000000301")
    private val ws = OwnerScope.Workspace(wsId)
    private val actorId = UUID.fromString("00000000-0000-0000-0000-000000000302")
    private val objId = UUID.fromString("00000000-0000-0000-0000-000000000303")
    private val hash = "a".repeat(64)

    @Test
    fun `template family exercises storage port, codec, pins, requirements, impact and activation`() {
        val templates = mockk<TemplateRepository>(relaxed = true)
        val row = StoredReleaseRow("acme/t", "acme/t", "T", 2, hash, StoredReleaseRow.POINTER_RELEASE, 2)
        val tmpl =
            Template(
                id = "acme/t",
                engine = "freemarker",
                type = TemplateType.SQL,
                dialect = Dialect.POSTGRES,
                displayName = "T",
                description = "d",
                body = "SELECT 1",
                isLibrary = false,
                imports = listOf(TemplateImport("acme/lib", 1, "lib")),
                version = 2,
                status = PipelineVersionStatus.RELEASED,
                bodyHash = hash,
                createdAt = Instant.EPOCH,
                createdBy = actorId,
                implements = listOf("iface"),
            )
        every { templates.findStoredReleases(wsId) } returns listOf(row)
        every { templates.findReleasedVersions(wsId, "acme/t") } returns listOf(StoredReleaseVersion(2, hash, "acme/t"))
        every { templates.findVersion(wsId, "acme/t", 2) } returns tmpl
        every { templates.existsId(wsId, "acme/t") } returns true
        every { templates.findVersionDetail(wsId, "acme/t", 2) } returns
            mockk(relaxed = true) {
                every { status } returns PipelineVersionStatus.RELEASED
                every { bodyHash } returns hash
            }
        every { templates.findVersionDetail(wsId, "acme/lib", 1) } returns
            mockk(relaxed = true) {
                every { bodyHash } returns hash
            }
        every { templates.findStepObject(wsId, "acme/t") } returns
            mockk(relaxed = true) {
                every { currentVersion } returns 2
            }
        every { templates.computeBodyHash(any(), any(), any(), any(), any(), any(), any(), any()) } returns hash

        val family = TemplatePromotableFamily(templates, FamilySaveHooks.readOnlyForUnitTest())
        val key = ScopedObjectKey(ws, LogicalObjectKey.of("acme/t"))
        family.storage.listStoredObjects(ws) shouldHaveSize 1
        family.storage.listReleasedVersions(ws, key) shouldHaveSize 1
        val read = family.storage.readReleased(ws, key, 2)!!
        family.identity(ws, read) shouldBe key
        family.version(read) shouldBe 2
        family.name(read) shouldBe "acme/t"
        family.displayName(read) shouldBe "T"
        family.storage.existsByName(ws, "acme/t") shouldBe true
        family.storage.findStoredVersion(ws, key, 2)?.released shouldBe true
        family.storage.findPointer(ws, key)?.currentVersion shouldBe 2
        family.storage.resolvePinTarget(ws, "acme/t") shouldBe key
        family.pins(ws, read) shouldHaveSize 1
        family.requirements(ws, read) shouldBe emptyList()
        family.impact(ws, read).uncertain shouldBe true
        family.activation(ws, read).requiresApproval shouldBe true
    }

    @Test
    fun `parameter set family exercises storage port, encode, decode, digest, pins and requirements`() {
        val parameterSets = mockk<ParameterSetRepository>(relaxed = true)
        val templates = mockk<TemplateRepository>(relaxed = true)
        val body = ParameterSetBody(displayName = "PS One", description = "desc", parameters = emptyList())
        val def = ParameterSetReleasedDef(objId, "ps_one", "PS One", 1, hash, Instant.EPOCH, body)
        val row = StoredReleaseRow(objId.toString(), "ps_one", "PS One", 1, hash, StoredReleaseRow.POINTER_RELEASE, 1)

        every { parameterSets.findStoredReleases(wsId) } returns listOf(row)
        every { parameterSets.findReleasedVersions(wsId, objId) } returns listOf(StoredReleaseVersion(1, hash, "ps_one"))
        every { parameterSets.findRecord(wsId, objId) } returns
            mockk(relaxed = true) {
                every { id } returns objId
                every { name } returns "ps_one"
                every { displayName } returns "PS One"
                every { currentVersion } returns 1
            }
        every { parameterSets.findRecordByName(wsId, "ps_one") } returns
            mockk(relaxed = true) {
                every { id } returns objId
            }
        every { parameterSets.findVersionDetail(wsId, objId, 1) } returns
            mockk(relaxed = true) {
                every { status } returns PipelineVersionStatus.RELEASED
                every { bodyHash } returns hash
                every { releasedAt } returns Instant.EPOCH
            }
        every { parameterSets.findVersion(wsId, objId, 1) } returns
            mockk(relaxed = true) {
                every { this@mockk.body } returns body
            }

        val family = ParameterSetPromotableFamily(parameterSets, templates, FamilySaveHooks.readOnlyForUnitTest())
        val key = ScopedObjectKey(ws, LogicalObjectKey.of(objId.toString()))
        family.storage.listStoredObjects(ws) shouldHaveSize 1
        family.storage.listReleasedVersions(ws, key) shouldHaveSize 1
        family.storage.readReleased(ws, key, 1)?.name shouldBe "ps_one"
        family.storage.existsByName(ws, "ps_one") shouldBe true
        family.storage.findStoredVersion(ws, key, 1)?.released shouldBe true
        family.storage.findPointer(ws, key)?.currentVersion shouldBe 1
        family.storage.resolvePinTarget(ws, "ps_one") shouldBe key
        family.identity(ws, def) shouldBe key
        family.version(def) shouldBe 1
        family.name(def) shouldBe "ps_one"
        family.displayName(def) shouldBe "PS One"
        every { parameterSets.computeBodyHash(any()) } returns hash
        val encodedPs = family.encode(def, 1)
        family.decode(encodedPs, 1).name shouldBe "ps_one"
        family.digest(def, 1).length shouldBe 64
        family.pins(ws, def) shouldBe emptyList()
        family.requirements(ws, def) shouldBe emptyList()
        family.impact(ws, def).uncertain shouldBe true
        family.activation(ws, def).requiresApproval shouldBe true
    }

    @Test
    fun `pipeline family exercises storage port, codec, digest, pins, requirements, impact and activation`() {
        val pipelines = mockk<PipelineRepository>(relaxed = true)
        val templates = mockk<TemplateRepository>(relaxed = true)
        val bodyJson = """{"name":"orders","nodes":[]}"""
        val def =
            PipelineReleasedDef(
                objId,
                "orders",
                "Orders",
                2,
                hash,
                Instant.EPOCH,
                bodyJson,
                """[{"name":"month","type":"DATE","nullable":false}]""",
            )
        val row = StoredReleaseRow(objId.toString(), "orders", "Orders", 2, hash, StoredReleaseRow.POINTER_RELEASE, 2)

        every { pipelines.findStoredReleases(wsId) } returns listOf(row)
        every { pipelines.findReleasedVersions(wsId, objId) } returns listOf(StoredReleaseVersion(2, hash, "orders"))
        every { pipelines.findByIdAnyStatus(wsId, objId) } returns
            mockk(relaxed = true) {
                every { id } returns objId
                every { name } returns "orders"
                every { displayName } returns "Orders"
                every { currentVersion } returns 2
            }
        every { pipelines.findByNameAnyStatus(wsId, "orders") } returns
            mockk(relaxed = true) {
                every { id } returns objId
            }
        every { pipelines.findVersionDetail(wsId, objId, 2) } returns
            mockk(relaxed = true) {
                every { status } returns PipelineVersionStatus.RELEASED
                every { bodyHash } returns hash
                every { callerOutputJson } returns """[{"name":"month","type":"DATE","nullable":false}]"""
            }
        every { pipelines.findVersionBody(wsId, objId, 2) } returns bodyJson
        every { pipelines.releasedAtFor(wsId, listOf(objId to 2)) } returns mapOf((objId to 2) to Instant.EPOCH)
        every { pipelines.computeBodyHash(any()) } returns hash

        val family = PipelinePromotableFamily(pipelines, templates, FamilySaveHooks.readOnlyForUnitTest())
        val key = ScopedObjectKey(ws, LogicalObjectKey.of(objId.toString()))
        family.storage.listStoredObjects(ws) shouldHaveSize 1
        family.storage.listReleasedVersions(ws, key) shouldHaveSize 1
        family.storage.readReleased(ws, key, 2)?.name shouldBe "orders"
        family.storage.existsByName(ws, "orders") shouldBe true
        family.storage.findStoredVersion(ws, key, 2)?.released shouldBe true
        family.storage.findPointer(ws, key)?.currentVersion shouldBe 2
        family.storage.resolvePinTarget(ws, "orders") shouldBe key
        val decoded = family.decode(family.encode(def, 1), 1)
        decoded.callerOutputJson shouldBe def.callerOutputJson
        family.identity(ws, def) shouldBe key
        family.version(def) shouldBe 2
        family.name(def) shouldBe "orders"
        family.displayName(def) shouldBe "Orders"
        family.digest(decoded, 1) shouldBe hash
        family.pins(ws, decoded) shouldBe emptyList()
        family.requirements(ws, decoded) shouldBe emptyList()
        family.impact(ws, decoded).uncertain shouldBe true
        family.activation(ws, decoded).requiresApproval shouldBe true
    }

    @Test
    fun `visualization family exercises storage port, codec, metadata, impact and activation`() {
        val visualizations = mockk<VisualizationRepository>(relaxed = true)
        val templates = mockk<TemplateRepository>(relaxed = true)
        val vizBody =
            VisualizationBody(
                displayName = "Viz One",
                renderer = RendererSpec(RendererKind.TABLE, "1"),
                inputs = emptyMap(),
                config =
                    com.fasterxml.jackson.databind.node.JsonNodeFactory.instance
                        .objectNode(),
            )
        val vizDef = VisualizationReleasedDef(objId, "viz_one", "Viz One", 1, hash, Instant.EPOCH, vizBody)
        val row = StoredReleaseRow(objId.toString(), "viz_one", "Viz One", 1, hash, StoredReleaseRow.POINTER_RELEASE, 1)

        every { visualizations.findStoredReleases(wsId) } returns listOf(row)
        every { visualizations.findReleasedVersions(wsId, objId) } returns listOf(StoredReleaseVersion(1, hash, "viz_one"))
        every { visualizations.findRecord(wsId, objId) } returns mockk(relaxed = true) { every { currentVersion } returns 1 }
        every { visualizations.findRecordByName(wsId, "viz_one") } returns mockk(relaxed = true) { every { id } returns objId }
        every { visualizations.findVersionDetail(wsId, objId, 1) } returns
            mockk(relaxed = true) {
                every { status } returns PipelineVersionStatus.RELEASED
                every { bodyHash } returns hash
            }
        every { visualizations.computeBodyHash(any()) } returns hash

        val vizFamily = VisualizationPromotableFamily(visualizations, templates, hooks = FamilySaveHooks.readOnlyForUnitTest())
        val key = ScopedObjectKey(ws, LogicalObjectKey.of(objId.toString()))
        vizFamily.storage.listStoredObjects(ws) shouldHaveSize 1
        vizFamily.storage.listReleasedVersions(ws, key) shouldHaveSize 1
        vizFamily.storage.existsByName(ws, "viz_one") shouldBe true
        vizFamily.storage.findStoredVersion(ws, key, 1)?.released shouldBe true
        vizFamily.storage.findPointer(ws, key)?.currentVersion shouldBe 1
        vizFamily.storage.resolvePinTarget(ws, "viz_one") shouldBe key
        vizFamily.identity(ws, vizDef) shouldBe key
        vizFamily.version(vizDef) shouldBe 1
        vizFamily.name(vizDef) shouldBe "viz_one"
        vizFamily.displayName(vizDef) shouldBe "Viz One"
        vizFamily.pins(ws, vizDef) shouldBe emptyList()
        vizFamily.requirements(ws, vizDef) shouldBe emptyList()
        vizFamily.impact(ws, vizDef).uncertain shouldBe true
        vizFamily.activation(ws, vizDef).requiresApproval shouldBe true
        vizFamily.decode(vizFamily.encode(vizDef, 1), 1).name shouldBe "viz_one"
        vizFamily.digest(vizDef, 1).length shouldBe 64
    }

    @Test
    fun `dashboard family exercises storage port, codec, pins, impact and activation`() {
        val visualizations = mockk<VisualizationRepository>(relaxed = true)
        val dashboards = mockk<DashboardRepository>(relaxed = true)
        val templates = mockk<TemplateRepository>(relaxed = true)
        val parameterSets = mockk<ParameterSetRepository>(relaxed = true)
        val pipelines = mockk<PipelineRepository>(relaxed = true)
        val dashBody =
            DashboardBody(
                displayName = "Dash One",
                parameterSet = ArtifactRef("ps_one", 1),
                sources = listOf(DashboardSource("s1", ArtifactRef("orders", 1))),
                visualizations =
                    listOf(
                        VisualizationOccurrence("v1", DashboardObjectType.VISUALIZATION, ArtifactRef("viz_one", 1), emptyMap()),
                    ),
                layout = DashboardLayout(),
            )
        val dashDef = DashboardReleasedDef(objId, "dash_one", "Dash One", 1, hash, Instant.EPOCH, dashBody)
        val row = StoredReleaseRow(objId.toString(), "dash_one", "Dash One", 1, hash, StoredReleaseRow.POINTER_RELEASE, 1)
        val key = ScopedObjectKey(ws, LogicalObjectKey.of(objId.toString()))

        every { dashboards.findStoredReleases(wsId) } returns listOf(row)
        every { dashboards.findReleasedVersions(wsId, objId) } returns listOf(StoredReleaseVersion(1, hash, "dash_one"))
        every { dashboards.findRecord(wsId, objId) } returns mockk(relaxed = true) { every { currentVersion } returns 1 }
        every { dashboards.findRecordByName(wsId, "dash_one") } returns mockk(relaxed = true) { every { id } returns objId }
        every { dashboards.findVersionDetail(wsId, objId, 1) } returns
            mockk(relaxed = true) {
                every { status } returns PipelineVersionStatus.RELEASED
                every { bodyHash } returns hash
            }
        every { dashboards.computeBodyHash(any()) } returns hash

        val dashFamily =
            DashboardPromotableFamily(
                dashboards,
                templates,
                parameterSets,
                pipelines,
                visualizations,
                hooks = FamilySaveHooks.readOnlyForUnitTest(),
            )
        dashFamily.storage.listStoredObjects(ws) shouldHaveSize 1
        dashFamily.storage.listReleasedVersions(ws, key) shouldHaveSize 1
        dashFamily.storage.existsByName(ws, "dash_one") shouldBe true
        dashFamily.storage.findStoredVersion(ws, key, 1)?.released shouldBe true
        dashFamily.storage.findPointer(ws, key)?.currentVersion shouldBe 1
        dashFamily.storage.resolvePinTarget(ws, "dash_one") shouldBe key
        dashFamily.identity(ws, dashDef) shouldBe key
        dashFamily.version(dashDef) shouldBe 1
        dashFamily.name(dashDef) shouldBe "dash_one"
        dashFamily.displayName(dashDef) shouldBe "Dash One"
        dashFamily.pins(ws, dashDef) shouldHaveSize 3
        dashFamily.requirements(ws, dashDef) shouldBe emptyList()
        dashFamily.impact(ws, dashDef).uncertain shouldBe true
        dashFamily.activation(ws, dashDef).requiresApproval shouldBe true
        dashFamily.decode(dashFamily.encode(dashDef, 1), 1).name shouldBe "dash_one"
        dashFamily.digest(dashDef, 1).length shouldBe 64
    }

    @Test
    fun `endpoint family storage port and read-only hooks work`() {
        val endpoints = mockk<PublishedEndpointVersionRepository>(relaxed = true)
        val pipelines = mockk<PipelineRepository>(relaxed = true)
        val epPath = "/sales/v1/orders"
        val epRow = StoredEndpointReleaseRow(epPath, "GET", false, 1, hash, StoredReleaseRow.POINTER_RELEASE, 1)
        val epBody = EndpointVersionBody("orders", 1, 30, "")
        every { endpoints.findStoredReleases(wsId) } returns listOf(epRow)
        every { endpoints.findReleasedNumbers(wsId, EndpointMethod.GET, epPath) } returns
            listOf(StoredReleaseVersion(1, hash, epPath))
        val epVer =
            mockk<co.datapipelines.application.endpoints.PublishedEndpointVersion>(relaxed = true) {
                every { version } returns 1
                every { status } returns PipelineVersionStatus.RELEASED
                every { bodyHash } returns hash
                every { body } returns epBody
            }
        val epEntity = mockk<PublishedEndpointVersionRepository.EntityRead>(relaxed = true)
        every { endpoints.findByPath(wsId, epPath, 1, EndpointMethod.GET) } returns (epEntity to epVer)
        every { endpoints.findEntity(wsId, EndpointMethod.GET, epPath) } returns
            mockk(relaxed = true) {
                every { currentVersion } returns 1
            }

        val epFamily = EndpointPromotableFamily(endpoints, pipelines, FamilySaveHooks.readOnlyForUnitTest())
        val epKey = ScopedObjectKey(ws, LogicalObjectKey.of(epPath, "GET"))
        epFamily.storage.listStoredObjects(ws) shouldHaveSize 1
        epFamily.storage.listReleasedVersions(ws, epKey) shouldHaveSize 1
        epFamily.storage.readReleased(ws, epKey, 1)?.version shouldBe 1
        epFamily.storage.findStoredVersion(ws, epKey, 1)?.released shouldBe true
        epFamily.storage.findPointer(ws, epKey)?.currentVersion shouldBe 1
        epFamily.storage.existsByName(ws, epPath) shouldBe true
        epFamily.storage.resolvePinTarget(ws, epPath) shouldBe null
        val epDef = EndpointReleasedDef(epPath, EndpointMethod.GET, 1, hash, epBody)
        epFamily.version(epDef) shouldBe 1
        epFamily.name(epDef) shouldBe epPath
        epFamily.requirements(ws, epDef) shouldBe emptyList()

        val hooks = FamilySaveHooks.readOnlyForUnitTest<String>()
        hooks.usableForSave shouldBe false
        listOf<() -> Any?>(
            { hooks.validate(ws, "x") },
            { hooks.precheckAbsent(ws, listOf("x"), actorId) },
            { hooks.lockForSave(ws, listOf(epKey)) },
            { hooks.setPointerIfNone(ws, epKey, 1) },
            { hooks.insertImmutable(SaveContext(ws, actorId), "x", hash) },
        ).forEach { shouldThrow<UnsupportedOperationException> { it() } }
        epFamily.storage.isSaveCapable shouldBe false
    }

    @Test
    fun `PromotionCodecSupport error guards work`() {
        shouldThrow<IllegalArgumentException> { PromotionCodecSupport.requireWorkspace(OwnerScope.Deployment) }
        shouldThrow<IllegalArgumentException> { PromotionCodecSupport.decodeBoundedObject(ByteArray(0), CodecLimits.DEFAULT, setOf("a")) }
        shouldThrow<IllegalArgumentException> {
            PromotionCodecSupport.decodeBoundedObject(
                "{bad".toByteArray(),
                CodecLimits.DEFAULT,
                setOf("a"),
            )
        }
        shouldThrow<IllegalArgumentException> {
            PromotionCodecSupport.decodeBoundedObject(
                "[1,2]".toByteArray(),
                CodecLimits.DEFAULT,
                setOf("a"),
            )
        }
        val deep = """{"a":{"b":{"c":1}}}""".toByteArray()
        shouldThrow<IllegalArgumentException> { PromotionCodecSupport.decodeBoundedObject(deep, CodecLimits(maxDepth = 2), setOf("a")) }
        PromotionCodecSupport.uuidOrNull(ScopedObjectKey(ws, LogicalObjectKey.of("not-a-uuid"))) shouldBe null
        PromotionCodecSupport
            .toSummary(
                FamilyKey.TEMPLATE,
                ws,
                StoredReleaseRow("t", "t", null, 1, hash, "none", null),
            ).displayName shouldBe
            "t"
    }
}

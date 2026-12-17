package co.datapipelines.application.promotion

import co.datapipelines.application.endpoints.EndpointMethod
import co.datapipelines.application.endpoints.EndpointVersionBody
import co.datapipelines.application.endpoints.PublishedEndpointVersionRepository
import co.datapipelines.dependencies.DeclaredPin
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.PromotionPinResolver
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
import co.datapipelines.visualization.TransformBinding
import co.datapipelines.visualization.VisualizationBody
import co.datapipelines.visualization.VisualizationOccurrence
import co.datapipelines.visualization.VisualizationRepository
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/** Unit tests for built-in family presentation-only checks, declaredPins and pins resolution (#1291 A6). */
class ApplicationPromotableFamiliesDetailsTest {
    private val wsId = UUID.fromString("00000000-0000-0000-0000-000000008001")
    private val ws = OwnerScope.Workspace(wsId)
    private val actorId = UUID.fromString("00000000-0000-0000-0000-000000008002")
    private val objId = UUID.fromString("00000000-0000-0000-0000-000000008003")
    private val otherId = UUID.fromString("00000000-0000-0000-0000-000000008004")
    private val hashA = "a".repeat(64)
    private val hashB = "b".repeat(64)

    @Test
    fun `isPresentationOnlyChange on template, parameter_set and pipeline distinguishes presentation vs semantic edits`() {
        val templates = mockk<TemplateRepository>(relaxed = true)
        val tplBase =
            Template(
                id = "acme/q.sql",
                engine = "freemarker",
                type = TemplateType.SQL,
                dialect = Dialect.POSTGRES,
                displayName = "Old",
                description = "old desc",
                body = "SELECT 1",
                isLibrary = false,
                imports = emptyList(),
                version = 1,
                status = PipelineVersionStatus.RELEASED,
                bodyHash = hashA,
                createdAt = Instant.EPOCH,
                createdBy = actorId,
                implements = emptyList(),
            )
        every { templates.computeBodyHash(any(), any(), any(), any(), eq("SELECT 1"), any(), any(), any()) } returns hashA
        every { templates.computeBodyHash(any(), any(), any(), any(), eq("SELECT 2"), any(), any(), any()) } returns hashB
        val tplFamily = TemplatePromotableFamily(templates, FamilySaveHooks.readOnlyForUnitTest())
        val tplDef = TemplateReleasedDef(tplBase)
        val tplPres = TemplateReleasedDef(tplBase.copy(displayName = "New", description = "new desc"))
        val tplBodyChanged = TemplateReleasedDef(tplBase.copy(body = "SELECT 2"))
        val tplIdChanged = TemplateReleasedDef(tplBase.copy(id = "acme/other.sql"))
        tplFamily.isPresentationOnlyChange(tplDef, tplPres).shouldBeTrue()
        tplFamily.isPresentationOnlyChange(tplDef, tplBodyChanged).shouldBeFalse()
        tplFamily.isPresentationOnlyChange(tplDef, tplIdChanged).shouldBeFalse()

        val psFamily = ParameterSetPromotableFamily(mockk(relaxed = true), templates, FamilySaveHooks.readOnlyForUnitTest())
        val psBody = ParameterSetBody(displayName = "Old", description = "d1", parameters = emptyList())
        val psDef = ParameterSetReleasedDef(objId, "ps1", "Old", 1, hashA, Instant.EPOCH, psBody)
        psFamily.isPresentationOnlyChange(psDef, psDef.copy(body = psBody.copy(displayName = "New", description = "d2"))).shouldBeTrue()
        psFamily.isPresentationOnlyChange(psDef, psDef.copy(name = "ps2")).shouldBeFalse()
        psFamily.isPresentationOnlyChange(psDef, psDef.copy(id = otherId)).shouldBeFalse()

        val pipeFamily = PipelinePromotableFamily(mockk(relaxed = true), templates, FamilySaveHooks.readOnlyForUnitTest())
        val pipeBody1 = """{"name":"orders","display_name":"Old","description":"d1","nodes":[]}"""
        val pipeBody2 = """{"name":"orders","display_name":"New","description":"d2","nodes":[]}"""
        val pipeDef = PipelineReleasedDef(objId, "orders", "Old", 1, hashA, Instant.EPOCH, pipeBody1, null)
        pipeFamily.isPresentationOnlyChange(pipeDef, pipeDef.copy(displayName = "New", bodyJson = pipeBody2)).shouldBeTrue()
        pipeFamily.isPresentationOnlyChange(pipeDef, pipeDef.copy(name = "other")).shouldBeFalse()
        pipeFamily.isPresentationOnlyChange(pipeDef, pipeDef.copy(callerOutputJson = "[]")).shouldBeFalse()
    }

    @Test
    fun `isPresentationOnlyChange on visualization, dashboard and endpoint distinguishes presentation vs semantic edits`() {
        val vizBody =
            VisualizationBody(
                displayName = "Old",
                description = "d1",
                renderer = RendererSpec(RendererKind.TABLE, "1"),
                inputs = emptyMap(),
                config = JsonNodeFactory.instance.objectNode(),
            )
        val vizFamily =
            VisualizationPromotableFamily(
                mockk(relaxed = true),
                mockk(relaxed = true),
                hooks = FamilySaveHooks.readOnlyForUnitTest(),
            )
        val vizDef = VisualizationReleasedDef(objId, "v1", "Old", 1, hashA, Instant.EPOCH, vizBody)
        vizFamily.isPresentationOnlyChange(vizDef, vizDef.copy(body = vizBody.copy(displayName = "New", description = "d2"))).shouldBeTrue()
        val vizRendererChanged = vizDef.copy(body = vizBody.copy(renderer = RendererSpec(RendererKind.KPI, "1")))
        vizFamily.isPresentationOnlyChange(vizDef, vizRendererChanged).shouldBeFalse()
        vizFamily.isPresentationOnlyChange(vizDef, vizDef.copy(name = "v2")).shouldBeFalse()

        val dashBody = DashboardBody(displayName = "Old", description = "d1", visualizations = emptyList(), layout = DashboardLayout())
        val dashFamily =
            DashboardPromotableFamily(
                mockk(relaxed = true),
                mockk(relaxed = true),
                mockk(relaxed = true),
                mockk(relaxed = true),
                mockk(relaxed = true),
                hooks = FamilySaveHooks.readOnlyForUnitTest(),
            )
        val dashDef = DashboardReleasedDef(objId, "d1", "Old", 1, hashA, Instant.EPOCH, dashBody)
        val dashPres = dashDef.copy(body = dashBody.copy(displayName = "New", description = "d2"))
        dashFamily.isPresentationOnlyChange(dashDef, dashPres).shouldBeTrue()
        dashFamily.isPresentationOnlyChange(dashDef, dashDef.copy(id = otherId)).shouldBeFalse()
        val dashPinChanged = dashDef.copy(body = dashBody.copy(parameterSet = ArtifactRef("ps", 1)))
        dashFamily.isPresentationOnlyChange(dashDef, dashPinChanged).shouldBeFalse()

        val epFamily = EndpointPromotableFamily(mockk(relaxed = true), mockk(relaxed = true), FamilySaveHooks.readOnlyForUnitTest())
        val epBody = EndpointVersionBody("orders", 1, 30, "old desc")
        val epDef = EndpointReleasedDef("/v1/orders", EndpointMethod.GET, 1, hashA, epBody)
        epFamily.isPresentationOnlyChange(epDef, epDef.copy(body = epBody.copy(description = "new desc"))).shouldBeTrue()
        epFamily.isPresentationOnlyChange(epDef, epDef.copy(body = epBody.copy(timeoutSeconds = 60))).shouldBeFalse()
        epFamily.isPresentationOnlyChange(epDef, epDef.copy(method = EndpointMethod.POST)).shouldBeFalse()
    }

    @Test
    fun `parameter_set and visualization declaredPins and pins resolve template hashes and fall back on missing`() {
        val templates = mockk<TemplateRepository>(relaxed = true)
        every { templates.findVersionDetail(wsId, "acme/opts.sql", 2) } returns
            mockk(relaxed = true) { every { bodyHash } returns hashA }
        every { templates.findVersionDetail(wsId, "acme/missing.py", 3) } returns null

        val param =
            ParameterDefinition(
                name = "region",
                label = "Region",
                type = LogicalType.STRING,
                kind = ParameterKind.SELECT,
                source = SelectorSource(template = TemplateRef("acme/opts.sql", 2), datasource = "pg"),
            )
        val psFamily =
            ParameterSetPromotableFamily(
                mockk<ParameterSetRepository>(relaxed = true),
                templates,
                FamilySaveHooks.readOnlyForUnitTest(),
            )
        val psBody = ParameterSetBody("PS", parameters = listOf(param))
        val psDef = ParameterSetReleasedDef(objId, "ps1", "PS", 1, hashA, Instant.EPOCH, psBody)
        psFamily.declaredPins(ws, psDef) shouldContainExactly
            listOf(DeclaredPin(FamilyKey.TEMPLATE, "acme/opts.sql", 2, LogicalObjectKey.of("acme/opts.sql")))
        psFamily.pins(ws, psDef).single().bodyHash shouldBe hashA

        val vizBody =
            VisualizationBody(
                displayName = "V",
                renderer = RendererSpec(RendererKind.TABLE, "1"),
                inputs = emptyMap(),
                transform = TransformBinding(ArtifactRef("acme/missing.py", 3), emptyMap()),
                config = JsonNodeFactory.instance.objectNode(),
            )
        val vizFamily =
            VisualizationPromotableFamily(
                mockk<VisualizationRepository>(relaxed = true),
                templates,
                hooks = FamilySaveHooks.readOnlyForUnitTest(),
            )
        val vizDef = VisualizationReleasedDef(objId, "viz1", "V", 1, hashA, Instant.EPOCH, vizBody)
        vizFamily.declaredPins(ws, vizDef) shouldContainExactly
            listOf(DeclaredPin(FamilyKey.TEMPLATE, "acme/missing.py", 3, LogicalObjectKey.of("acme/missing.py")))
        vizFamily.pins(ws, vizDef).single().bodyHash shouldBe PromotionPinResolver.UNRESOLVED_HASH
    }

    @Test
    fun `pipeline declaredPins and pins resolve template and child pipeline targets`() {
        val pipelines = mockk<PipelineRepository>(relaxed = true)
        val templates = mockk<TemplateRepository>(relaxed = true)
        val childPipeId = UUID.fromString("00000000-0000-0000-0000-000000008011")

        every { templates.findVersionDetail(wsId, "acme/read.sql", 1) } returns mockk(relaxed = true) { every { bodyHash } returns hashA }
        every { pipelines.findByNameAnyStatus(wsId, "child_pipe") } returns mockk(relaxed = true) { every { id } returns childPipeId }
        every { pipelines.findVersionDetail(wsId, childPipeId, 2) } returns mockk(relaxed = true) { every { bodyHash } returns hashB }

        val pipeJson =
            """
            {
              "schema_version": 1,
              "name": "parent_pipe",
              "nodes": [
                {"id": "n1", "type": "DQL", "source": "pg", "template": {"id": "acme/read.sql", "version": 1}},
                {"id": "n2", "type": "PIPELINE", "pipeline": {"name": "child_pipe", "version": 2}}
              ]
            }
            """.trimIndent()
        val pipeFamily = PipelinePromotableFamily(pipelines, templates, FamilySaveHooks.readOnlyForUnitTest())
        val pipeDef = PipelineReleasedDef(objId, "parent_pipe", "Parent", 1, hashA, Instant.EPOCH, pipeJson, null)
        pipeFamily.declaredPins(ws, pipeDef) shouldContainExactlyInAnyOrder
            listOf(
                DeclaredPin(FamilyKey.TEMPLATE, "acme/read.sql", 1, LogicalObjectKey.of("acme/read.sql")),
                DeclaredPin(FamilyKey.PIPELINE, "child_pipe", 2, null),
            )
        val pipePins = pipeFamily.pins(ws, pipeDef).associateBy { it.family }
        pipePins.getValue(FamilyKey.TEMPLATE).bodyHash shouldBe hashA
        pipePins.getValue(FamilyKey.PIPELINE).bodyHash shouldBe hashB
    }

    @Test
    fun `dashboard declaredPins and pins resolve all target families and fall back when missing`() {
        val pipelines = mockk<PipelineRepository>(relaxed = true)
        val templates = mockk<TemplateRepository>(relaxed = true)
        val parameterSets = mockk<ParameterSetRepository>(relaxed = true)
        val visualizations = mockk<VisualizationRepository>(relaxed = true)
        val dashboards = mockk<DashboardRepository>(relaxed = true)

        val childPipeId = UUID.fromString("00000000-0000-0000-0000-000000008011")
        val psId = UUID.fromString("00000000-0000-0000-0000-000000008012")
        val vizId = UUID.fromString("00000000-0000-0000-0000-000000008013")

        every { templates.findVersionDetail(wsId, "acme/lookup.sql", 1) } returns mockk(relaxed = true) { every { bodyHash } returns hashB }
        every { pipelines.findByNameAnyStatus(wsId, "child_pipe") } returns mockk(relaxed = true) { every { id } returns childPipeId }
        every { pipelines.findVersionDetail(wsId, childPipeId, 2) } returns mockk(relaxed = true) { every { bodyHash } returns hashB }
        every { pipelines.findByNameAnyStatus(wsId, "missing_pipe") } returns null
        every { parameterSets.findRecordByName(wsId, "ps_one") } returns mockk(relaxed = true) { every { id } returns psId }
        every { parameterSets.findVersionDetail(wsId, psId, 1) } returns mockk(relaxed = true) { every { bodyHash } returns hashA }
        every { visualizations.findRecordByName(wsId, "viz_one") } returns mockk(relaxed = true) { every { id } returns vizId }
        every { visualizations.findVersionDetail(wsId, vizId, 1) } returns null

        val vizOcc = VisualizationOccurrence("v1", DashboardObjectType.VISUALIZATION, ArtifactRef("viz_one", 1), emptyMap())
        val dashBody =
            DashboardBody(
                displayName = "Dash",
                parameterSet = ArtifactRef("ps_one", 1),
                sources =
                    listOf(
                        DashboardSource("s1", ArtifactRef("child_pipe", 2)),
                        DashboardSource("s2", ArtifactRef("missing_pipe", 1)),
                    ),
                visualizations = listOf(vizOcc),
                layout = DashboardLayout(),
                endUserLookup = EndUserLookup(TemplateRef("acme/lookup.sql", 1), "pg"),
            )
        val dashFamily =
            DashboardPromotableFamily(
                dashboards,
                templates,
                parameterSets,
                pipelines,
                visualizations,
                hooks = FamilySaveHooks.readOnlyForUnitTest(),
            )
        val dashDef = DashboardReleasedDef(objId, "dash_one", "Dash", 1, hashA, Instant.EPOCH, dashBody)
        val dashPins = dashFamily.pins(ws, dashDef).associateBy { it.family to it.lookupKey }
        dashPins.getValue(FamilyKey.TEMPLATE to "acme/lookup.sql").bodyHash shouldBe hashB
        dashPins.getValue(FamilyKey.PARAMETER_SET to "ps_one").bodyHash shouldBe hashA
        dashPins.getValue(FamilyKey.PIPELINE to "child_pipe").bodyHash shouldBe hashB
        dashPins.getValue(FamilyKey.PIPELINE to "missing_pipe").bodyHash shouldBe PromotionPinResolver.UNRESOLVED_HASH
        dashPins.getValue(FamilyKey.VISUALIZATION to "viz_one").bodyHash shouldBe PromotionPinResolver.UNRESOLVED_HASH
    }
}

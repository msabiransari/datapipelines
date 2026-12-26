package co.datapipelines.application.promotion

import co.datapipelines.application.endpoints.EndpointMethod
import co.datapipelines.application.endpoints.EndpointVersionBody
import co.datapipelines.application.endpoints.PublishedEndpointVersionRepository
import co.datapipelines.dependencies.CodecLimits
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.parameters.ParameterSetRepository
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.TemplateType
import co.datapipelines.templates.Template
import co.datapipelines.templates.TemplateImport
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.typesystem.Dialect
import co.datapipelines.visualization.DashboardRepository
import co.datapipelines.visualization.VisualizationRepository
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.util.UUID

/** Verifies the eight built-in System family declarations, registry validation, codec bounds, sidecars and composite identity. */
class ApplicationPromotableFamiliesTest {
    private val workspace = OwnerScope.Workspace(UUID.fromString("00000000-0000-0000-0000-000000000020"))
    private val templates = mockk<TemplateRepository>(relaxed = true)
    private val parameterSets = mockk<ParameterSetRepository>(relaxed = true)
    private val pipelines = mockk<PipelineRepository>(relaxed = true)
    private val visualizations = mockk<VisualizationRepository>(relaxed = true)
    private val dashboards = mockk<DashboardRepository>(relaxed = true)
    private val endpoints = mockk<PublishedEndpointVersionRepository>(relaxed = true)

    @Test
    fun `all eight built-in families assemble into one validated registry with six portable and two local-only`() {
        val providers =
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
            ) + BuiltInPromotableFamilies.localOnlyProviders()

        val registry = PromotableFamilyRegistry.assemble(BuiltInPromotableFamilies.BEFORE_PAGES, providers, requireBuiltIns = true)
        registry.portableKeys shouldContainExactly
            listOf(
                FamilyKey.TEMPLATE,
                FamilyKey.PARAMETER_SET,
                FamilyKey.PIPELINE,
                FamilyKey.VISUALIZATION,
                FamilyKey.DASHBOARD,
                FamilyKey.API_ENDPOINT,
            )
        registry.localOnlyKeys shouldBe setOf(FamilyKey.SCHEDULE, FamilyKey.DATASOURCE)
    }

    @Test
    fun `template family omits and rejects implements on promotion codec while preserving legacy hash and rejecting unknown fields`() {
        val family = TemplatePromotableFamily(templates, FamilySaveHooks.readOnlyForUnitTest())
        val hash = "a".repeat(64)
        every {
            templates.computeBodyHash(any(), any(), any(), any(), any(), any(), any(), any())
        } returns hash

        val def =
            TemplateReleasedDef(
                Template(
                    id = "acme/report",
                    engine = "freemarker",
                    type = TemplateType.SQL,
                    dialect = Dialect.POSTGRES,
                    displayName = "Report",
                    description = "desc",
                    body = "SELECT 1",
                    isLibrary = false,
                    imports = listOf(TemplateImport("acme/lib", 2, "lib")),
                    version = 3,
                    status = PipelineVersionStatus.RELEASED,
                    bodyHash = hash,
                    createdAt = java.time.Instant.EPOCH,
                    createdBy = UUID(0L, 0L),
                    implements = listOf("fact-1"),
                ),
            )

        val encoded = family.encode(def, 1)
        String(encoded, Charsets.UTF_8).contains("implements") shouldBe false
        val decoded = family.decode(encoded, 1)
        decoded.template.id shouldBe "acme/report"
        decoded.template.implements shouldBe null
        family.digest(decoded, 1) shouldBe hash

        // Unsupported format version fails
        shouldThrow<IllegalArgumentException> { family.encode(def, 2) }.message shouldContain "unsupported format version 2"
        // Oversized bytes fail before parse
        shouldThrow<IllegalArgumentException> {
            family.decode(encoded, 1, CodecLimits(maxBytes = 8))
        }.message shouldContain "exceeds codec limit"
        // Template implements is rejected on the promotion codec (#1291 A4 / §8)
        val withImplements =
            """{"id":"x","engine":"freemarker","type":"sql","body":"select 1","version":1,"body_hash":"$hash","implements":["fact-1"]}"""
        shouldThrow<IllegalArgumentException> {
            family.decode(withImplements.toByteArray(), 1)
        }.message shouldContain "undeclared payload fields"
        // Undeclared field fails
        val rogue = """{"id":"x","engine":"freemarker","type":"sql","body":"select 1","version":1,"body_hash":"$hash","rogue":true}"""
        shouldThrow<IllegalArgumentException> {
            family.decode(rogue.toByteArray(), 1)
        }.message shouldContain "undeclared payload fields"
    }

    @Test
    fun `endpoint family uses composite path-then-method identity and keeps impact and activation conservative`() {
        val family = EndpointPromotableFamily(endpoints, pipelines, FamilySaveHooks.readOnlyForUnitTest())
        val hash = "b".repeat(64)
        every { endpoints.hashOf(any()) } returns hash

        val getDef = EndpointReleasedDef("/v1/orders", EndpointMethod.GET, 1, hash, EndpointVersionBody("acme/p", 1, 30, ""))
        val postDef = EndpointReleasedDef("/v1/orders", EndpointMethod.POST, 1, hash, EndpointVersionBody("acme/p", 1, 30, ""))

        val getKey = family.identity(workspace, getDef)
        val postKey = family.identity(workspace, postDef)
        getKey.key shouldBe LogicalObjectKey.of("/v1/orders", "GET")
        postKey.key shouldBe LogicalObjectKey.of("/v1/orders", "POST")
        (getKey < postKey) shouldBe true

        val encoded = family.encode(postDef, 1)
        val decoded = family.decode(encoded, 1)
        decoded shouldBe postDef
        family.digest(decoded, 1) shouldBe hash
        family.impact(workspace, postDef).uncertain shouldBe true
        family.activation(workspace, postDef).requiresApproval shouldBe true
    }
}

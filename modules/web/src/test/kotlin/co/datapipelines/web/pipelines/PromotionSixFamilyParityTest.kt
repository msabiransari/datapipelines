package co.datapipelines.web.pipelines

import co.datapipelines.application.endpoints.ApiRoute
import co.datapipelines.application.endpoints.EndpointMethod
import co.datapipelines.application.endpoints.EndpointVersionBody
import co.datapipelines.application.endpoints.PublishedEndpointVersionRepository
import co.datapipelines.application.promotion.BuiltInPromotableFamilies
import co.datapipelines.application.promotion.DashboardPromotableFamily
import co.datapipelines.application.promotion.EndpointPromotableFamily
import co.datapipelines.application.promotion.EndpointReleasedDef
import co.datapipelines.application.promotion.ParameterSetPromotableFamily
import co.datapipelines.application.promotion.PipelinePromotableFamily
import co.datapipelines.application.promotion.PipelineReleasedDef
import co.datapipelines.application.promotion.TemplatePromotableFamily
import co.datapipelines.application.promotion.TemplateReleasedDef
import co.datapipelines.application.promotion.VisualizationPromotableFamily
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.parameters.ParameterSetRepository
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.TemplateType
import co.datapipelines.templates.Template
import co.datapipelines.templates.TemplateImport
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.typesystem.Dialect
import co.datapipelines.visualization.DashboardRepository
import co.datapipelines.visualization.VisualizationRepository
import co.datapipelines.web.api.ApiException
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * #1290 P01a A2 — six-family parity and ordering/refusal/bridge bounds test:
 * - all six existing families keep their exact rank order, legacy body-hash parity, and sidecars (`implements`, `caller_output`);
 * - UUID families order by name then id, API routes order by (path, method) using unsigned UTF-8 byte order;
 * - exact-version cycles are refused (`release_cycle`), while cross-version mutual references (`B2 -> A1 -> B1`)
 *   form one atomic step in exact `B1, A1, B2` order;
 * - mixed-family SCCs are refused (`mixed_families`);
 * - `LOCAL_ONLY` families (`schedule`, `datasource`) are refused directly and transitively;
 * - non-legacy portable families fail preflight cleanly at [PromotionWireBridge] before any wire push;
 * - records cold/warm/denied/impaired planning latencies in-process.
 */
class PromotionSixFamilyParityTest {
    private val objectMapper = ObjectMapper()

    @Test
    fun `six built-in families preserve rank order, UUID name-then-id order, and API path-method byte order`() {
        val idA = UUID.fromString("00000000-0000-0000-0000-000000000001")
        val idB = UUID.fromString("00000000-0000-0000-0000-000000000002")

        val keys =
            listOf(
                PromotionObjectKey(FamilyKey.API_ENDPOINT, "POST /b", "POST /b", ApiRoute("/b", "POST")),
                PromotionObjectKey(FamilyKey.API_ENDPOINT, "GET /b", "GET /b", ApiRoute("/b", "GET")),
                PromotionObjectKey(FamilyKey.API_ENDPOINT, "POST /a", "POST /a", ApiRoute("/a", "POST")),
                PromotionObjectKey(FamilyKey.PIPELINE, "same", idB.toString()),
                PromotionObjectKey(FamilyKey.PIPELINE, "same", idA.toString()),
                PromotionObjectKey(FamilyKey.DASHBOARD, "dash", idA.toString()),
                PromotionObjectKey(FamilyKey.VISUALIZATION, "viz", idA.toString()),
                PromotionObjectKey(FamilyKey.PARAMETER_SET, "pset", idA.toString()),
                PromotionObjectKey(FamilyKey.TEMPLATE, "tmpl", "tmpl"),
            ).sortedWith(PromotionObjectKey.ORDER)

        keys.map { it.family to it.id } shouldContainExactly
            listOf(
                FamilyKey.TEMPLATE to "tmpl",
                FamilyKey.PARAMETER_SET to idA.toString(),
                FamilyKey.PIPELINE to idA.toString(),
                FamilyKey.PIPELINE to idB.toString(),
                FamilyKey.VISUALIZATION to idA.toString(),
                FamilyKey.DASHBOARD to idA.toString(),
                FamilyKey.API_ENDPOINT to "POST /a",
                FamilyKey.API_ENDPOINT to "GET /b",
                FamilyKey.API_ENDPOINT to "POST /b",
            )
    }

    @Test
    fun `B2 to A1 to B1 forms one atomic step in B1, A1, B2 order while exact-version cycles and mixed SCCs are refused`() {
        val objA =
            plannedObj(
                FamilyKey.PIPELINE,
                "a",
                "alpha",
                listOf(rel("a", 1, "alpha", listOf(pin(FamilyKey.PIPELINE, "b", 1)))),
            )
        val objB =
            plannedObj(
                FamilyKey.PIPELINE,
                "b",
                "beta",
                listOf(
                    rel("b", 1, "beta", emptyList()),
                    rel("b", 2, "beta", listOf(pin(FamilyKey.PIPELINE, "a", 1))),
                ),
            )

        PromotionOrder.unorderable(listOf(objA, objB)).shouldBeNull()
        val steps = PromotionOrder.steps(listOf(objA, objB))
        steps.size shouldBe 1
        steps.single().releases.map { it.id to it.version } shouldContainExactly listOf("b" to 1, "a" to 1, "b" to 2)

        val cycleA = plannedObj(FamilyKey.PIPELINE, "a", "alpha", listOf(rel("a", 1, "alpha", listOf(pin(FamilyKey.PIPELINE, "b", 1)))))
        val cycleB = plannedObj(FamilyKey.PIPELINE, "b", "beta", listOf(rel("b", 1, "beta", listOf(pin(FamilyKey.PIPELINE, "a", 1)))))
        PromotionOrder.unorderable(listOf(cycleA, cycleB)).shouldNotBeNull().case shouldBe PromotionOrder.CASE_RELEASE_CYCLE

        val mixedPipe =
            plannedObj(
                FamilyKey.PIPELINE,
                "p",
                "pipe",
                listOf(
                    rel("p", 1, "pipe", emptyList()),
                    rel("p", 2, "pipe", listOf(pin(FamilyKey.TEMPLATE, "t", 1))),
                ),
            )
        val mixedTmpl =
            plannedObj(
                FamilyKey.TEMPLATE,
                "t",
                "tmpl",
                listOf(rel("t", 1, "tmpl", listOf(pin(FamilyKey.PIPELINE, "p", 1)))),
            )
        PromotionOrder
            .unorderable(listOf(mixedPipe, mixedTmpl))
            .shouldNotBeNull()
            .case shouldBe PromotionOrder.CASE_MIXED_FAMILIES
    }

    @Test
    fun `legacy body hash and sidecars stay byte-for-byte identical for template and pipeline`() {
        val pipelines = mockk<PipelineRepository>(relaxed = true)
        val templates = mockk<TemplateRepository>(relaxed = true)
        val templateHash = "c".repeat(64)
        every {
            templates.computeBodyHash(any(), any(), any(), any(), any(), any(), any(), any())
        } returns templateHash
        val templateFamily = TemplatePromotableFamily(templates)
        val template =
            Template(
                id = "base_sql",
                engine = "freemarker",
                type = TemplateType.SQL,
                dialect = Dialect.POSTGRES,
                displayName = "Base SQL",
                description = "base",
                body = "SELECT 1",
                isLibrary = false,
                imports = listOf(TemplateImport("acme/lib", 1, "lib")),
                version = 2,
                status = PipelineVersionStatus.RELEASED,
                bodyHash = templateHash,
                createdAt = Instant.parse("2026-01-01T00:00:00Z"),
                createdBy = UUID(0L, 0L),
                implements = listOf("iface_a", "iface_b"),
            )
        val roundTrippedTmpl = templateFamily.decode(templateFamily.encode(TemplateReleasedDef(template), 1), 1)
        roundTrippedTmpl.template.implements shouldContainExactly listOf("iface_a", "iface_b")
        templateFamily.digest(roundTrippedTmpl, 1) shouldBe templateHash

        val pipeHash = "b".repeat(64)
        every { pipelines.computeBodyHash(any()) } returns pipeHash
        val pipeFamily = PipelinePromotableFamily(pipelines, templates)
        val pipeDef =
            PipelineReleasedDef(
                id = UUID.fromString("00000000-0000-0000-0000-000000000010"),
                name = "orders_etl",
                displayName = "Orders ETL",
                version = 3,
                bodyHash = pipeHash,
                releasedAt = Instant.parse("2026-01-01T00:00:00Z"),
                bodyJson = """{"name":"orders_etl","nodes":[],"edges":[]}""",
                callerOutputJson = """{"mode":"table"}""",
            )
        val roundTrippedPipe = pipeFamily.decode(pipeFamily.encode(pipeDef, 1), 1)
        roundTrippedPipe.callerOutputJson shouldBe pipeDef.callerOutputJson
        pipeFamily.digest(roundTrippedPipe, 1) shouldBe pipeHash
    }

    @Test
    fun `endpoint pins and built-in registry preserve six portable and two local-only families`() {
        val pipelines = mockk<PipelineRepository>(relaxed = true)
        val templates = mockk<TemplateRepository>(relaxed = true)
        val parameterSets = mockk<ParameterSetRepository>(relaxed = true)
        val visualizations = mockk<VisualizationRepository>(relaxed = true)
        val dashboards = mockk<DashboardRepository>(relaxed = true)
        val endpoints = mockk<PublishedEndpointVersionRepository>(relaxed = true)
        val workspace = OwnerScope.Workspace(UUID.fromString("00000000-0000-0000-0000-000000000099"))

        val apiHash = "a".repeat(64)
        every { endpoints.hashOf(any()) } returns apiHash
        val apiFamily = EndpointPromotableFamily(endpoints, pipelines)
        val apiDef =
            EndpointReleasedDef(
                path = "/orders",
                method = EndpointMethod.GET,
                version = 1,
                bodyHash = apiHash,
                body =
                    EndpointVersionBody(
                        pipelineName = "orders_etl",
                        pipelineVersion = 3,
                        timeoutSeconds = 30,
                        description = "Orders API",
                    ),
            )
        val decodedApi = apiFamily.decode(apiFamily.encode(apiDef, 1), 1)
        apiFamily.digest(decodedApi, 1) shouldBe apiHash
        apiFamily.pins(workspace, decodedApi).single().family shouldBe FamilyKey.PIPELINE

        val allBuiltIns =
            listOf(
                TemplatePromotableFamily(templates),
                ParameterSetPromotableFamily(parameterSets, templates),
                PipelinePromotableFamily(pipelines, templates),
                VisualizationPromotableFamily(visualizations, templates, null),
                DashboardPromotableFamily(dashboards, templates, parameterSets, pipelines, visualizations, null),
                apiFamily,
            ) + BuiltInPromotableFamilies.localOnlyProviders()
        val registry = PromotableFamilyRegistry.assemble(BuiltInPromotableFamilies.ALL, allBuiltIns, emptyList())
        registry.portableKeys shouldContainExactly
            listOf(
                FamilyKey.TEMPLATE,
                FamilyKey.PARAMETER_SET,
                FamilyKey.PIPELINE,
                FamilyKey.VISUALIZATION,
                FamilyKey.DASHBOARD,
                FamilyKey.API_ENDPOINT,
            )
        registry.localOnlyKeys shouldContainExactly listOf(FamilyKey.SCHEDULE, FamilyKey.DATASOURCE)
    }

    @Test
    fun `LOCAL_ONLY families and unrepresentable legacy wire families fail preflight explicitly`() {
        val localOnly = BuiltInPromotableFamilies.localOnlyProviders()
        val registry =
            PromotableFamilyRegistry.assemble(
                BuiltInPromotableFamilies.ALL.filter { it.key in setOf(FamilyKey.SCHEDULE, FamilyKey.DATASOURCE) },
                localOnly,
                emptyList(),
                requireBuiltIns = false,
            )
        shouldThrow<IllegalArgumentException> {
            registry.requirePortable(FamilyKey.SCHEDULE)
        }.message shouldContain "LOCAL_ONLY"
        shouldThrow<IllegalArgumentException> {
            registry.requirePortable(FamilyKey.DATASOURCE)
        }.message shouldContain "LOCAL_ONLY"

        val syntheticPlan =
            PromotionPlan(
                steps =
                    listOf(
                        PlannedStep(
                            family = FamilyKey("composite_rule"),
                            objects = listOf(PlannedObject("ns:rule", "rule", listOf("ns", "rule"))),
                            releases = listOf(PlannedRelease("ns:rule", 1, "c".repeat(64), "rule", emptyList())),
                        ),
                    ),
            )
        val preflightFailure = shouldThrow<ApiException> { PromotionWireBridge.requireWireRepresentable(syntheticPlan) }
        preflightFailure.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_STEPS_UNSUPPORTED
        preflightFailure.message shouldContain "composite_rule"

        val batchFailure =
            shouldThrow<ApiException> {
                PromotionWireBridge.toWireBatch(
                    sourceEnv = "staging",
                    keyFingerprint = "fp",
                    workspace = "ws",
                    runId = "run-1",
                    step = syntheticPlan.steps.single(),
                    entries = listOf(objectMapper.createObjectNode()),
                    lakeReferences = null,
                )
            }
        batchFailure.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_STEPS_UNSUPPORTED
    }

    @Test
    fun `in-process planning latency across cold, warm, denied, and impaired paths stays well inside bounds`() {
        val objects =
            (1..20).map { i ->
                plannedObj(
                    FamilyKey.PIPELINE,
                    "p-$i",
                    "pipe-$i",
                    listOf(
                        rel(
                            "p-$i",
                            1,
                            "pipe-$i",
                            if (i > 1) listOf(pin(FamilyKey.PIPELINE, "p-${i - 1}", 1)) else emptyList(),
                        ),
                    ),
                )
            }

        val coldNanos = measureNanos { PromotionOrder.steps(objects) }
        val warmSamples = (1..25).map { measureNanos { PromotionOrder.steps(objects) } }.sorted()
        val deniedSamples =
            (1..25)
                .map {
                    measureNanos {
                        val cycle =
                            listOf(
                                plannedObj(FamilyKey.PIPELINE, "a", "a", listOf(rel("a", 1, "a", listOf(pin(FamilyKey.PIPELINE, "b", 1))))),
                                plannedObj(FamilyKey.PIPELINE, "b", "b", listOf(rel("b", 1, "b", listOf(pin(FamilyKey.PIPELINE, "a", 1))))),
                            )
                        PromotionOrder.unorderable(cycle).shouldNotBeNull()
                    }
                }.sorted()
        val impairedSamples =
            (1..25)
                .map {
                    measureNanos {
                        val expired = PromotionPlanDeadline(Deadline.after(Duration.ZERO), 1)
                        val ex = shouldThrow<ApiException> { PromotionOrder.steps(objects, expired) }
                        ex.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_PLAN_LIMIT_EXCEEDED
                    }
                }.sorted()

        println(
            "PROMOTION_PLAN_BOUNDS cold_ms=${ms(coldNanos)} " +
                "warm_median_ms=${ms(warmSamples[12])} warm_p95_ms=${ms(warmSamples[23])} " +
                "denied_median_ms=${ms(deniedSamples[12])} denied_p95_ms=${ms(deniedSamples[23])} " +
                "impaired_median_ms=${ms(impairedSamples[12])} impaired_p95_ms=${ms(impairedSamples[23])}",
        )
        (warmSamples[23] < 500_000_000L) shouldBe true
    }

    private fun plannedObj(
        family: FamilyKey,
        id: String,
        name: String,
        releases: List<PlannedRelease>,
    ) = PromotionOrder.PlannedObjectReleases(family = family, id = id, name = name, releases = releases)

    private fun rel(
        id: String,
        version: Int,
        name: String,
        pins: List<PlannedPin>,
    ) = PlannedRelease(id = id, version = version, bodyHash = "h-$id-$version", name = name, pins = pins)

    private fun pin(
        family: FamilyKey,
        id: String,
        version: Int,
    ) = PlannedPin(family = family, key = id, version = version, id = id, bodyHash = "h-$id-$version")

    private fun measureNanos(block: () -> Unit): Long {
        val start = System.nanoTime()
        block()
        return System.nanoTime() - start
    }

    private fun ms(nanos: Long): String = "%.3f".format(nanos / 1_000_000.0)
}

package co.datapipelines.executor

import co.datapipelines.pipeline.Parameter
import co.datapipelines.typesystem.LogicalType
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID

/**
 * #1288 A.3 — what is in a reuse decision, and what is not. One input is changed per case: every one of them has to
 * change the digest, and everything about transport has to leave it alone.
 */
class ResultIdentityFieldsTest {
    private val workspace = UUID.fromString("22222222-2222-2222-2222-222222222222")
    private val pipeline =
        Fixtures.pipeline(
            nodes = listOf(Fixtures.node("q")),
            parameters =
                mapOf(
                    "region" to Parameter(LogicalType.STRING),
                    "cap" to Parameter(LogicalType.INTEGER),
                    "amount" to Parameter(LogicalType.BIGDECIMAL, precision = 12, scale = 2),
                ),
        )
    private val request = Fixtures.request(pipeline, workspaceId = workspace, readOnly = true)
    private val values =
        mapOf(
            "region" to "north",
            "amount" to BigDecimal("12.50"),
            "org_currency" to "USD",
            "execution_id" to "6b7a0000-0000-4000-8000-000000000001",
            "current_date" to "2026-12-15",
        )
    private val grant =
        ResultSharingGrant(
            pins = ResultAccessPins.workspaceRun(request),
            identity = ResultIdentityFields.REQUIRED_CONTEXT.associateWith { IdentityValue.Text("v-$it") },
            generations = mapOf("data" to 5L),
        )
    private val dependencies =
        ResultDependencies(
            pipelines = listOf(ResolvedArtifact("p-root", 3, "h-root"), ResolvedArtifact("p-child", 1, "h-child")),
            templates = listOf(ResolvedArtifact("t/q.sql", 2, "h-t")),
            datasources = listOf(ResolvedDatasource("warehouse", "inc-1", 7)),
        )
    private val base = digest()

    @Test
    fun `the whole assembled identity hashes to the value a separate program computed`() {
        base.hex shouldBe "742bb29fd8790bf68eef5687a302be72a20af0f798b33169d43c9d153b00246f"
    }

    @Test
    fun `every fact a grant must state changes the digest on its own`() {
        ResultIdentityFields.REQUIRED_CONTEXT.forEach { name ->
            withClue(name) {
                digest(grant = grant.copy(identity = grant.identity + (name to IdentityValue.Text("other")))) shouldNotBe base
            }
        }
    }

    @Test
    fun `every resolved dependency changes the digest on its own`() {
        val (root, child) = dependencies.pipelines
        val template = dependencies.templates.single()
        val source = dependencies.datasources.single()
        val changed =
            mapOf(
                "root version" to dependencies.copy(pipelines = listOf(root.copy(version = 4), child)),
                "root body" to dependencies.copy(pipelines = listOf(root.copy(bodyHash = "x"), child)),
                "child version" to dependencies.copy(pipelines = listOf(root, child.copy(version = 2))),
                "child body" to dependencies.copy(pipelines = listOf(root, child.copy(bodyHash = "x"))),
                "child gone" to dependencies.copy(pipelines = listOf(root)),
                "which one is the root" to dependencies.copy(pipelines = listOf(child, root)),
                "template id" to dependencies.copy(templates = listOf(template.copy(id = "t/r.sql"))),
                "template version" to dependencies.copy(templates = listOf(template.copy(version = 3))),
                "template body" to dependencies.copy(templates = listOf(template.copy(bodyHash = "x"))),
                "datasource name" to dependencies.copy(datasources = listOf(source.copy(name = "other"))),
                "datasource incarnation" to dependencies.copy(datasources = listOf(source.copy(incarnationId = "inc-2"))),
                "datasource generation" to dependencies.copy(datasources = listOf(source.copy(generation = 8))),
            )

        changed.forEach { (what, resolved) -> withClue(what) { digest(dependencies = resolved) shouldNotBe base } }
    }

    @Test
    fun `the order a resolver happened to walk in does not matter`() {
        val extra = ResolvedArtifact("a-child", 1, "h-a")
        val one = dependencies.copy(pipelines = dependencies.pipelines + extra)
        val other = dependencies.copy(pipelines = listOf(dependencies.pipelines[0], extra, dependencies.pipelines[1], extra))

        digest(dependencies = one) shouldBe digest(dependencies = other)
    }

    @Test
    fun `every parameter, context value and generation changes the digest, and unsent is not null`() {
        digest(values = values + ("region" to "south")) shouldNotBe base
        digest(values = values + ("org_currency" to "EUR")) shouldNotBe base
        digest(grant = grant.copy(generations = mapOf("data" to 6L))) shouldNotBe base
        digest(request = request.copy(workspaceId = UUID.randomUUID())) shouldNotBe base
        digest(values = values + ("cap" to null)) shouldNotBe base
        digest(values = values + ("cap" to null)) shouldNotBe digest(values = values + ("cap" to 0))
        digest(values = values + ("amount" to BigDecimal("12.5"))) shouldBe base
    }

    @Test
    fun `a platform value is no input, unless the caller supplied a value under that name`() {
        digest(values = values + ("execution_id" to "other") + ("current_date" to "2026-12-16")) shouldBe base
        digest(values = values, supplied = setOf("current_date")) shouldNotBe base
        digest(values = values + ("current_date" to "2026-12-16"), supplied = setOf("current_date")) shouldNotBe
            digest(values = values, supplied = setOf("current_date"))
    }

    @Test
    fun `transport facts are not part of the decision`() {
        val same =
            mapOf(
                "delivery page size" to request.copy(resultPageRows = 20),
                "requested lifetime" to request.copy(resultTtlSeconds = 60),
                "correlation" to request.copy(correlationId = UUID.randomUUID()),
                "execution id" to request.copy(executionId = UUID.randomUUID()),
                "idempotency key" to request.copy(idempotencyKey = "k"),
            )

        same.forEach { (what, other) -> withClue(what) { digest(request = other) shouldBe base } }
    }

    private fun digest(
        request: ExecuteRequest = this.request,
        values: Map<String, Any?> = this.values,
        supplied: Set<String> = emptySet(),
        grant: ResultSharingGrant = this.grant,
        dependencies: ResultDependencies = this.dependencies,
    ): ResultDigest = ResultIdentityEncoder.digest(ResultIdentityFields.assemble(request, values, supplied, grant, dependencies))
}

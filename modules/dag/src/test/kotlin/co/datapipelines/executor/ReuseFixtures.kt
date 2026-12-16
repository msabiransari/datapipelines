package co.datapipelines.executor

import co.datapipelines.pipeline.NodeOutput
import co.datapipelines.pipeline.Pipeline
import co.datapipelines.pipeline.PipelineSettings
import co.datapipelines.pipeline.ResultSettings
import co.datapipelines.pipeline.TemplateRef
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** A shareable pipeline and the facts a resolver states about it, for suites of the reuse mechanism (#1288). */
object ReuseFixtures {
    const val TEMPLATE = "t/rows.sql"

    /** A released-looking pipeline that declares reuse and reads [TEMPLATE] in its own scratch database. */
    fun cachedPipeline(cache: Boolean = true): Pipeline =
        Fixtures
            .pipeline(
                nodes = listOf(Fixtures.node("q", output = NodeOutput.Caller, template = TemplateRef(TEMPLATE, 1))),
                settings = PipelineSettings(result = ResultSettings(cache = cache)),
            ).copy(name = "reports/shared_rows")

    /** What a resolver would say of [cachedPipeline] with no datasource. */
    val DEPENDENCIES =
        ResultDependencies(
            pipelines = listOf(ResolvedArtifact("p", 1, "h-p")),
            templates = listOf(ResolvedArtifact(TEMPLATE, 1, "h-t")),
            datasources = emptyList(),
        )
}

/** A policy that grants every run it is asked about, with facts a test can change between runs. */
class GrantingPolicy : ResultSharingProvider {
    @Volatile
    var principal = "principal-1"

    @Volatile
    var tenant = "tenant-1"

    @Volatile
    var contextRevision = "1"

    @Volatile
    var granting = true

    @Volatile
    var decision = ResultAccessDecision.ALLOWED

    /** Read on every look; a test may count the looks or change the answer between them. */
    @Volatile
    var generation: () -> Long = { 1L }

    val decisions = AtomicInteger()

    /** Executions whose caller lost access; every other one is judged by [decision]. */
    @Volatile
    var denied: Set<UUID> = emptySet()

    @Volatile
    var reconciled = true

    override fun reconcileAfterRestore(state: ResultRestoreState): Boolean = reconciled

    override fun grant(
        request: ExecuteRequest,
        values: Map<String, Any?>,
    ): ResultSharingGrant? {
        if (!granting) return null
        val identity = ResultIdentityFields.REQUIRED_CONTEXT.associateWith { IdentityValue.of("v-$it") }
        return ResultSharingGrant(
            pins =
                ResultAccessPins.workspaceRun(request).copy(
                    scope = mapOf("tenant" to tenant),
                    revisions = mapOf("context" to contextRevision),
                ),
            identity =
                identity +
                    mapOf(
                        "principal" to IdentityValue.of(principal),
                        "scope" to IdentityValue.of("tenant:$tenant"),
                        "context_revision" to IdentityValue.of(contextRevision),
                    ),
            generations = mapOf("data" to generation()),
        )
    }

    override fun currentGenerations(grant: ResultSharingGrant): Map<String, Long> = mapOf("data" to generation())

    override fun authorize(
        binding: ExecutionResultBinding,
        reader: ResultReader,
    ): ResultAccessDecision {
        decisions.incrementAndGet()
        return if (binding.executionId in denied) ResultAccessDecision.DENIED else decision
    }
}

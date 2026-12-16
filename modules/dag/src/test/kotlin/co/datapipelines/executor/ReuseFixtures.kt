package co.datapipelines.executor

import co.datapipelines.pipeline.NodeOutput
import co.datapipelines.pipeline.Pipeline
import co.datapipelines.pipeline.PipelineSettings
import co.datapipelines.pipeline.ResultSettings
import co.datapipelines.pipeline.TemplateRef
import org.springframework.dao.DataAccessResourceFailureException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Stand-ins for the metadata database and the server's sharing policy, for suites of the reuse mechanism (#1288). */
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

/** Keeps bindings in memory under the repository's contract: one per execution, only while [accepts] says so. */
class RecordingBindings : ResultBindings {
    val bound = ConcurrentHashMap<UUID, ExecutionResultBinding>()
    val successes = ConcurrentHashMap<UUID, BoundSuccess>()

    @Volatile
    var accepts: () -> Boolean = { true }

    override fun bindSuccess(
        binding: ExecutionResultBinding,
        success: BoundSuccess,
    ): Boolean {
        if (!accepts()) return false
        successes[binding.executionId] = success
        return bound.putIfAbsent(binding.executionId, binding) == null
    }

    override fun settleBinding(
        executionId: UUID,
        success: BoundSuccess,
        commitConfirmed: Boolean,
    ): BindingSettlement =
        when {
            bound.containsKey(executionId) -> BindingSettlement.Bound
            commitConfirmed -> BindingSettlement.FencedUnavailable
            else -> BindingSettlement.FencedFailed
        }

    override fun locate(executionId: UUID): ResultLocation = bound[executionId]?.let { ResultLocation.Bound(it) } ?: ResultLocation.Unbound

    override fun deleteExpiredBefore(
        cutoff: Instant,
        limit: Int,
    ): Int = 0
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
        return decision
    }
}

/** An index whose lookups or publications fail on demand, over a working one. */
class FailingIndex(
    private val delegate: ReusableResultIndex,
) : ReusableResultIndex {
    @Volatile
    var failLookup = false

    @Volatile
    var failStage = false

    @Volatile
    var failPublish = false

    @Volatile
    var failPublishAfterApply = false

    override fun current(
        digest: ResultDigest,
        generations: Map<String, Long>,
    ): SlotSnapshot {
        if (failLookup) throw DataAccessResourceFailureException("lookup down")
        return delegate.current(digest, generations)
    }

    override fun stage(
        fill: ResultReference.Reusable,
        generations: Map<String, Long>,
        totalRows: Long,
    ): Boolean {
        if (failStage) throw DataAccessResourceFailureException("stage down")
        return delegate.stage(fill, generations, totalRows)
    }

    override fun publish(
        fill: ResultReference.Reusable,
        expected: SlotSnapshot,
        generations: Map<String, Long>,
        totalRows: Long,
    ): PublishOutcome {
        if (failPublish) throw DataAccessResourceFailureException("publish down")
        val outcome = delegate.publish(fill, expected, generations, totalRows)
        if (failPublishAfterApply) throw DataAccessResourceFailureException("lost publish ack")
        return outcome
    }
}

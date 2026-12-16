package co.datapipelines.executor

import co.datapipelines.pipeline.NodeSource
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Tag
import io.micrometer.core.instrument.Tags
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import java.time.Duration
import java.util.UUID

/**
 * The executor's Micrometer instruments (dag-executor.md §15.3).
 *
 * Names and tag sets are normative in [Observability §4](../../../../../../../docs/observability.md);
 * nothing new is invented here. `pipeline_id` and `node_id` are deliberately bounded-cardinality
 * dimensions (a deployment has tens of pipelines, not millions), which is why the observability
 * spec allows them where it forbids per-execution tags.
 */
class ExecutorMetrics(
    private val registry: MeterRegistry,
) {
    private var concurrencySlots: ExecutionSlots? = null

    /** `datapipelines.executions.total{status,pipeline_id}` + the duration timer. */
    fun executionFinished(
        pipelineId: UUID,
        status: ExecutionStatus,
        duration: Duration,
    ) {
        registry
            .counter(EXECUTIONS_TOTAL, "status", status.name.lowercase(), "pipeline_id", pipelineId.toString())
            .increment()
        registry.timer(EXECUTIONS_DURATION, "pipeline_id", pipelineId.toString()).record(duration)
    }

    /** `datapipelines.executions.aborted{reason}` — one per cancellation, by trigger. */
    fun executionAborted(reason: AbortReason) {
        registry.counter(EXECUTIONS_ABORTED, "reason", reason.wire).increment()
    }

    /**
     * `datapipelines.nodes.duration{pipeline_id,node_id,source}` + `datapipelines.nodes.rows_out`.
     *
     * The `source` tag is observability §4.1's, which the orchestrator adjudicated as winning over
     * dag-executor §15.3's shorter set (F10). It is bounded-cardinality by construction — the
     * literal `tempdb` or a registered datasource name, of which a deployment has tens.
     */
    fun nodeFinished(
        pipelineId: UUID,
        nodeId: String,
        source: NodeSource,
        duration: Duration,
        rowsOut: Long,
    ) {
        val node = Tags.of(Tag.of("pipeline_id", pipelineId.toString()), Tag.of("node_id", nodeId))
        // The two instruments carry DIFFERENT tag sets, and that is the catalogue's choice, not an
        // oversight: observability §4.1 gives `nodes.duration` a `source` tag and `nodes.rows_out`
        // only `pipeline_id`/`node_id`. Reusing one tag set for both would silently add an
        // uncatalogued dimension to the counter — the same drift class as an uncatalogued value.
        registry.timer(NODES_DURATION, node.and(Tag.of("source", source.wire))).record(duration)
        // Only real counts are published: `-1` is the §7.1 "not measured" sentinel, and adding it
        // to a counter would quietly walk `nodes.rows_out` backwards.
        if (rowsOut > 0) registry.counter(NODES_ROWS_OUT, node).increment(rowsOut.toDouble())
    }

    /**
     * The result-store instruments D9 asks for: bytes written and one outcome-tagged write counter.
     *
     * `outcome` is `success` | `too_large` | `storage_unavailable` — the three ways
     * `ResultStore.materialize` can end, so a dashboard can tell "results are being rejected for
     * size" from "Redis is down" without reading logs.
     */
    fun resultWritten(
        outcome: String,
        bytes: Long,
    ) {
        registry.counter(RESULT_WRITES, "outcome", outcome).increment()
        if (bytes > 0) registry.counter(RESULT_BYTES_WRITTEN).increment(bytes.toDouble())
    }

    /** `datapipelines.result.policy_refusals{reason}` — policy or workspace budget refusals (#1287). */
    fun resultPolicyRefused(reason: String) {
        registry.counter(RESULT_POLICY_REFUSALS, "reason", reason).increment()
    }

    /** `datapipelines.result.computations{scope}` (#1288) — caller results computed, for one execution or as a reusable fill. */
    fun resultComputed(scope: String) {
        registry.counter(RESULT_COMPUTATIONS, "scope", scope).increment()
    }

    /** `datapipelines.result.reuse{outcome}` (#1288) — what each reuse decision ended as; one of the `REUSE_*` values. */
    fun resultReuse(outcome: String) {
        registry.counter(RESULT_REUSE, "outcome", outcome).increment()
    }

    /** `datapipelines.result.reused_bytes` (#1288) — stored bytes served to an execution that did not compute them. */
    fun resultBytesReused(bytes: Long) {
        if (bytes > 0) registry.counter(RESULT_REUSED_BYTES).increment(bytes.toDouble())
    }

    /** `datapipelines.result.page_reads` (#1288) — stored headers and pages read back for a reader. */
    fun resultPageRead() {
        registry.counter(RESULT_PAGE_READS).increment()
    }

    /** `datapipelines.result.coordination{event}` (#1289) — one step in the life of a shared result, from a closed list. */
    fun resultCoordination(event: String) {
        registry.counter(RESULT_COORDINATION, "event", event).increment()
    }

    /** `datapipelines.result.expired_reads` (#1288) — authorized reads of content that had expired. */
    fun resultExpiredRead() {
        registry.counter(RESULT_EXPIRED_READS).increment()
    }

    /** `datapipelines.result.source_reads` (#1288) — datasource statements finished by nodes; a hit adds none. */
    fun resultSourceRead() {
        registry.counter(RESULT_SOURCE_READS).increment()
    }

    /** `datapipelines.staging.rows` — total rows staged across all executions. */
    fun rowsStaged(rows: Long) {
        registry.counter(STAGING_ROWS).increment(rows.toDouble())
    }

    /**
     * `datapipelines.executions.local_write_transactions{outcome,dialect}` (write-transactions
     * §7) — one tick per recorded boundary of a local write transaction: `started` at enlist,
     * `committed`/`rolled_back` on confirmation, `unknown` when a commit or rollback could not
     * be confirmed (alert on each unknown). Counted by dialect and outcome, and carrying
     * nothing else — no SQL, no business ids, no credentials (§6).
     */
    fun localWriteTransaction(
        outcome: String,
        dialect: String,
    ) {
        registry.counter(LOCAL_WRITE_TRANSACTIONS, "outcome", outcome, "dialect", dialect).increment()
    }

    /**
     * `datapipelines.executions.lifecycle_write_failed` (#311) — the terminal UPDATE of
     * `pipeline_executions` failed or outlived its bound, so the row is left RUNNING for the
     * stale sweep and this counter is how an operator tells that apart from silence. No tags:
     * the write carries no dimension worth a card (observability §4.3), and the WARN names the
     * execution id.
     */
    fun lifecycleWriteFailed() {
        registry.counter(EXECUTIONS_LIFECYCLE_WRITE_FAILED).increment()
    }

    /**
     * `datapipelines.executions.progress_write_failed` (#336) — a live heartbeat or progress
     * write to `pipeline_executions` failed, so the row's `heartbeat_at` and `node_stats_json`
     * lag the live work while another instance's stale sweep reads the stale heartbeat as
     * instance loss. This counter is how an operator tells that state apart from silence — the
     * companion WARN is once per execution per outage (observability §3.2's rule), so between
     * the transition lines the counter is the only evidence. No tags: it is one closed
     * condition, like [lifecycleWriteFailed]'s.
     */
    fun progressWriteFailed() {
        registry.counter(EXECUTIONS_PROGRESS_WRITE_FAILED).increment()
    }

    /**
     * Binds `datapipelines.executions.concurrent` once, by the execution-slot owner's wiring.
     * Rebinding the same pool is a no-op; a different pool is a wiring error.
     *
     * @throws IllegalStateException if another slot pool is already bound.
     */
    @Synchronized
    fun bindConcurrency(slots: ExecutionSlots) {
        check(concurrencySlots == null || concurrencySlots === slots) {
            "The concurrency gauge is already bound to a different execution-slot pool"
        }
        if (concurrencySlots === slots) return
        Gauge
            .builder(EXECUTIONS_CONCURRENT, slots) { it.inFlight.toDouble() }
            .description("Executions currently holding an execution slot")
            .register(registry)
        concurrencySlots = slots
    }

    companion object {
        const val EXECUTIONS_TOTAL = "datapipelines.executions.total"
        const val EXECUTIONS_DURATION = "datapipelines.executions.duration"
        const val EXECUTIONS_CONCURRENT = "datapipelines.executions.concurrent"
        const val EXECUTIONS_ABORTED = "datapipelines.executions.aborted"
        const val EXECUTIONS_LIFECYCLE_WRITE_FAILED = "datapipelines.executions.lifecycle_write_failed"
        const val EXECUTIONS_PROGRESS_WRITE_FAILED = "datapipelines.executions.progress_write_failed"
        const val LOCAL_WRITE_TRANSACTIONS = "datapipelines.executions.local_write_transactions"
        const val NODES_DURATION = "datapipelines.nodes.duration"
        const val NODES_ROWS_OUT = "datapipelines.nodes.rows_out"
        const val STAGING_ROWS = "datapipelines.staging.rows"
        const val RESULT_BYTES_WRITTEN = "datapipelines.result.bytes_written"
        const val RESULT_WRITES = "datapipelines.result.writes"
        const val RESULT_POLICY_REFUSALS = "datapipelines.result.policy_refusals"
        const val RESULT_COMPUTATIONS = "datapipelines.result.computations"
        const val RESULT_REUSE = "datapipelines.result.reuse"
        const val RESULT_REUSED_BYTES = "datapipelines.result.reused_bytes"
        const val RESULT_PAGE_READS = "datapipelines.result.page_reads"
        const val RESULT_EXPIRED_READS = "datapipelines.result.expired_reads"
        const val RESULT_COORDINATION = "datapipelines.result.coordination"
        const val RESULT_SOURCE_READS = "datapipelines.result.source_reads"
        const val COMPUTED_ISOLATED = "isolated"
        const val COMPUTED_FILL = "fill"
        const val REUSE_HIT = "hit"
        const val REUSE_MISS = "miss"
        const val REUSE_JOINED = "joined"
        const val REUSE_DENIED = "denied"
        const val REUSE_GENERATION_CONFLICT = "generation_conflict"
        const val REUSE_LOOKUP_FAILED = "lookup_failed"

        /** `event` tag values of [resultCoordination]; observability.md §4.1 lists the same ones. */
        const val FILL_PUBLISHED = "published"
        const val FILL_REFUSED = "publication_refused"
        const val FILL_RECONCILED = "reconciled"
        const val FILL_CONTINUED = "continued"
        const val FILL_ABANDONED = "abandoned"
        const val FILL_INVALIDATED = "invalidated"
        const val FILL_PURGED = "purged"
        const val FILL_WITHHELD = "withheld"
        const val FILL_ORPHANED = "orphan_cleaned"
        const val FILL_INITIALIZED = "initialized"
        const val FILL_QUARANTINED = "quarantined"
        const val FILL_ROTATED = "rotated"

        /**
         * `outcome` tag values for [resultWritten].
         *
         * `stored`, not `success`: observability.md §4.1 is the single authority for metric tag
         * values and catalogues `result.writes{outcome}` as `stored`/`too_large`/
         * `storage_unavailable`. A dashboard or alert written against the doc would have matched
         * nothing.
         */
        const val OUTCOME_STORED = "stored"
        const val OUTCOME_TOO_LARGE = "too_large"
        const val OUTCOME_STORAGE_UNAVAILABLE = "storage_unavailable"
        const val OUTCOME_EXPIRED = "expired"
        const val OUTCOME_POLICY_UNAVAILABLE = "policy_unavailable"

        /**
         * A registry that records into memory and exports nothing — the default when `app` has
         * not wired a real one, and what unit tests assert against.
         */
        fun inMemory(): ExecutorMetrics = ExecutorMetrics(SimpleMeterRegistry())
    }
}

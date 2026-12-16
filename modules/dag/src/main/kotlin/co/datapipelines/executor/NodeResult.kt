package co.datapipelines.executor

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** A node's outcome (dag-executor.md §7.2). `ABORTED` means the node never started. */
enum class NodeStatus {
    SUCCESS,
    FAILED,
    ABORTED,

    /**
     * The node is executing right now (108 §D, enums.md §9).
     *
     * It appears **only** in the live progress snapshot a RUNNING execution's row carries — the
     * one a `GET /api/v1/executions/{id}` reads while the run is still going. A TERMINAL snapshot
     * never contains it: a node that had started and never reported is `ABORTED` there, which is
     * §7.2's row and stays exactly as it was. That split is why this is additive rather than a
     * change of meaning — `NodeStatsCollector.snapshot` (terminal) and `liveSnapshot` (in-flight)
     * are two functions for two questions, not one function with a flag.
     */
    RUNNING,
}

/**
 * The executor's in-flight per-node value (dag-executor.md §7.1) — **internal**: it never crosses
 * the wire; [NodeStats] is its wire-facing projection.
 *
 * [callerResultRef] is a **reference, not data**: the stored result's address, produced by
 * `ResultStore.materialize` (§6.4.2). By the time a `NodeResult` exists the node's source
 * connection and `ResultSet` are already closed — nothing downstream may hold a JDBC cursor.
 */
data class NodeResult(
    val nodeId: String,
    val status: NodeStatus,
    /** Rows staged / written back / materialized; 0 for DDL. */
    val rowsOut: Long,
    /** Estimated encoded size; -1 when not measurable. */
    val bytesOutEstimate: Long,
    val startedAt: Instant,
    val completedAt: Instant,
    val durationMs: Long,
    val callerResultRef: ResultReference?,
    /**
     * PIPELINE nodes only: the execution the node spawned (design §5 — UI and API link parent
     * node → child execution directly). Null on every other node type.
     */
    val childExecutionId: UUID? = null,
    /**
     * CALCULATOR nodes only (§4.10): the Context key the node wrote, and the value it wrote
     * RENDERED AS TEXT.
     *
     * Text, not the typed object, because this travels in `node_stats_json` and in every
     * `executions_get` response: a `LocalDate` and a `BigDecimal` have one unambiguous rendering
     * each, and inventing a per-type JSON encoding for a field whose only job is to let a human
     * or an agent see what the calculator produced would be a second wire contract to keep. The
     * TYPED value is in the execution's Context snapshot, which is where a machine reads it.
     */
    val contextKey: String? = null,
    val contextValue: String? = null,
    /**
     * CALCULATOR nodes on a multi-output kind only (121 D5): every Context key the node wrote
     * and the value it wrote, RENDERED AS TEXT for the same reason [contextValue] is text.
     * Null on a single-output node — whose pair above stays the whole story, byte-identical to
     * what it always was — and on every other node type.
     */
    val contextValues: Map<String, String?>? = null,
    /**
     * CALCULATOR nodes only (078 A5): `"caller"` when the caller supplied the `context_key` at
     * execute time and the node was SKIPPED — the value travelled in the request, not from the
     * kind's evaluation. Null on a calculator that ran and on every other node type.
     */
    val providedBy: String? = null,
    /**
     * SCRIPT nodes only (§4.12, transform-nodes design §5.5): rows read from the table
     * input(s). Null on every other node type — no node reported an input count before.
     */
    val rowsIn: Long? = null,
    /** SCRIPT nodes only (§4.12): rows the function rejected, written to the rejects table. */
    val rowsRejected: Long? = null,
    /** SCRIPT nodes only (§4.12): how many invariants were evaluated after the last batch (§5.4). */
    val invariantsChecked: Int? = null,
) {
    /**
     * #1043: this result with the node-computed values removed (`context_value`, `context_values`) — what a run whose
     * node values are private (`ExecuteRequest.privateNodeValues`) records and emits. The declared [contextKey] stays.
     */
    fun withoutValues(): NodeResult =
        if (contextValue == null &&
            contextValues == null
        ) {
            this
        } else {
            copy(contextValue = null, contextValues = null)
        }

    companion object {
        /** A successful node's result; the duration is computed from [startedAt] to now. */
        fun of(
            nodeId: String,
            rowsOut: Long,
            startedAt: Instant,
            callerResultRef: ResultReference? = null,
            bytesOutEstimate: Long = NOT_MEASURED,
            completedAt: Instant = Instant.now(),
            childExecutionId: UUID? = null,
            contextKey: String? = null,
            contextValue: String? = null,
            contextValues: Map<String, String?>? = null,
            providedBy: String? = null,
            rowsIn: Long? = null,
            rowsRejected: Long? = null,
            invariantsChecked: Int? = null,
        ): NodeResult =
            NodeResult(
                nodeId = nodeId,
                status = NodeStatus.SUCCESS,
                rowsOut = rowsOut,
                bytesOutEstimate = bytesOutEstimate,
                startedAt = startedAt,
                completedAt = completedAt,
                durationMs = Duration.between(startedAt, completedAt).toMillis(),
                callerResultRef = callerResultRef,
                childExecutionId = childExecutionId,
                contextKey = contextKey,
                contextValue = contextValue,
                contextValues = contextValues,
                providedBy = providedBy,
                rowsIn = rowsIn,
                rowsRejected = rowsRejected,
                invariantsChecked = invariantsChecked,
            )

        /** The sentinel for a quantity that was not measured — §7.1's `-1`. */
        const val NOT_MEASURED = -1L

        /** The only [providedBy] value v1 writes: the caller supplied the calculator key. */
        const val PROVIDED_BY_CALLER = "caller"
    }
}

/**
 * The wire-facing per-node projection (dag-executor.md §7.2), reported in `pipeline_completed` /
 * `pipeline_failed` / `execution_aborted` payloads and persisted to `pipeline_executions
 * .node_stats_json`.
 *
 * There is **one row per node in the DAG**, including nodes that never produced a [NodeResult]:
 * a failed node is synthesized from its `NodeExecutionException`, and a node that never started
 * (its dependency failed, or the execution was cancelled first) is synthesized as `ABORTED`.
 *
 * `callerResultRef` is deliberately not projected — the result cursor travels in `data_ready`,
 * not in stats.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
data class NodeStats(
    @field:JsonProperty("node_id") @get:JsonProperty("node_id") @param:JsonProperty("node_id")
    val nodeId: String,
    @field:JsonProperty("status") @get:JsonProperty("status") @param:JsonProperty("status")
    val status: NodeStatus,
    @field:JsonProperty("started_at") @get:JsonProperty("started_at") @param:JsonProperty("started_at")
    val startedAt: Instant?,
    @field:JsonProperty("completed_at") @get:JsonProperty("completed_at") @param:JsonProperty("completed_at")
    val completedAt: Instant?,
    @field:JsonProperty("duration_ms") @get:JsonProperty("duration_ms") @param:JsonProperty("duration_ms")
    val durationMs: Long,
    @field:JsonProperty("rows_out") @get:JsonProperty("rows_out") @param:JsonProperty("rows_out")
    val rowsOut: Long,
    @field:JsonProperty("bytes_out") @get:JsonProperty("bytes_out") @param:JsonProperty("bytes_out")
    val bytesOut: Long,
    @field:JsonProperty("error_code") @get:JsonProperty("error_code") @param:JsonProperty("error_code")
    val errorCode: String? = null,
    @field:JsonProperty("error_message") @get:JsonProperty("error_message") @param:JsonProperty("error_message")
    val errorMessage: String? = null,
    /**
     * PIPELINE nodes only: the child execution the node spawned (design §5). Absent from the JSON
     * for every other node type (NON_NULL inclusion), so existing consumers see no shape change.
     */
    @field:JsonProperty("child_execution_id") @get:JsonProperty("child_execution_id") @param:JsonProperty("child_execution_id")
    val childExecutionId: UUID? = null,
    /**
     * CALCULATOR nodes only (§4.10): the Context key the node wrote and the value it wrote,
     * rendered as text. Absent from the JSON for every other node type (NON_NULL inclusion), so
     * existing consumers see no shape change.
     *
     * This pair is what makes a calculator VISIBLE: without it a CALCULATOR node reports
     * `rows_out: 0` on every surface and an author debugging a wrong quarter has nothing to look
     * at. `executions_get` and the run detail page both read it from here.
     */
    @field:JsonProperty("context_key") @get:JsonProperty("context_key") @param:JsonProperty("context_key")
    val contextKey: String? = null,
    @field:JsonProperty("context_value") @get:JsonProperty("context_value") @param:JsonProperty("context_value")
    val contextValue: String? = null,
    /**
     * CALCULATOR nodes on a multi-output kind only (121 D5): every Context key the node wrote
     * and its value as text. Absent from the JSON otherwise (NON_NULL inclusion), the same
     * additive discipline as the pair above — a single-output node's row is byte-identical to
     * what it has always been.
     */
    @field:JsonProperty("context_values") @get:JsonProperty("context_values") @param:JsonProperty("context_values")
    val contextValues: Map<String, String?>? = null,
    /**
     * CALCULATOR nodes only (078 A5): `"caller"` when the caller supplied the `context_key` at
     * execute time and the node was skipped. Absent from the JSON otherwise (NON_NULL
     * inclusion), so existing consumers see no shape change.
     */
    @field:JsonProperty("provided_by") @get:JsonProperty("provided_by") @param:JsonProperty("provided_by")
    val providedBy: String? = null,
    /**
     * SCRIPT nodes only (§4.12, transform-nodes design §5.5): rows read from the table
     * input(s). Absent from the JSON for every other node type (NON_NULL inclusion), the same
     * additive discipline as the fields above.
     */
    @field:JsonProperty("rows_in") @get:JsonProperty("rows_in") @param:JsonProperty("rows_in")
    val rowsIn: Long? = null,
    /** SCRIPT nodes only (§4.12): rows the function rejected. Same additive discipline. */
    @field:JsonProperty("rows_rejected") @get:JsonProperty("rows_rejected") @param:JsonProperty("rows_rejected")
    val rowsRejected: Long? = null,
    /** SCRIPT nodes only (§4.12): how many invariants ran after the last batch. Same additive discipline. */
    @field:JsonProperty("invariants_checked") @get:JsonProperty("invariants_checked") @param:JsonProperty("invariants_checked")
    val invariantsChecked: Int? = null,
) {
    companion object {
        /** Projects a succeeded node (§7.2 row 1). */
        fun of(result: NodeResult): NodeStats =
            NodeStats(
                nodeId = result.nodeId,
                status = result.status,
                startedAt = result.startedAt,
                completedAt = result.completedAt,
                durationMs = result.durationMs,
                rowsOut = result.rowsOut,
                bytesOut = result.bytesOutEstimate,
                childExecutionId = result.childExecutionId,
                contextKey = result.contextKey,
                contextValue = result.contextValue,
                contextValues = result.contextValues,
                providedBy = result.providedBy,
                rowsIn = result.rowsIn,
                rowsRejected = result.rowsRejected,
                invariantsChecked = result.invariantsChecked,
            )

        /** Synthesizes a failed node (§7.2 row 2). */
        fun failed(
            nodeId: String,
            error: MappedError,
            startedAt: Instant?,
            failedAt: Instant,
        ): NodeStats =
            NodeStats(
                nodeId = nodeId,
                status = NodeStatus.FAILED,
                startedAt = startedAt,
                completedAt = failedAt,
                durationMs = startedAt?.let { Duration.between(it, failedAt).toMillis() } ?: 0,
                rowsOut = NodeResult.NOT_MEASURED,
                bytesOut = NodeResult.NOT_MEASURED,
                errorCode = error.code,
                errorMessage = error.message,
            )

        /**
         * Synthesizes a node stopped by the execution's own end, carrying **why** (§7.2 row 3 + F8).
         *
         * The status stays `ABORTED`, deliberately. A node whose statement the executor cancelled —
         * to serve a `DELETE`, a disconnect, or the timeout unwind — did not fail on its own merits,
         * and reporting `FAILED` with `pipeline.node.query_execution_failed` would be the same
         * mislabel at stats level that §8.3 forbids at event level. But the driver's own reason is
         * worth keeping: without it a terminal snapshot shows a bare `ABORTED` and an operator
         * cannot tell a clean interrupt from one that hit something else on the way out.
         */
        fun abortedWithCause(
            nodeId: String,
            error: MappedError,
            startedAt: Instant?,
        ): NodeStats =
            NodeStats(
                nodeId = nodeId,
                status = NodeStatus.ABORTED,
                startedAt = startedAt,
                completedAt = null,
                durationMs = 0,
                rowsOut = NodeResult.NOT_MEASURED,
                bytesOut = NodeResult.NOT_MEASURED,
                errorCode = error.code,
                errorMessage = error.message,
            )

        /**
         * A node that is executing right now (108 §D) — the live snapshot's row.
         *
         * @param rowsSoFar rows staged so far when the node is mid-drain, else
         *   [NodeResult.NOT_MEASURED]. It is an honest partial count, not an estimate: it is what
         *   the staging drain has actually inserted, reported per batch.
         */
        fun running(
            nodeId: String,
            startedAt: Instant?,
            rowsSoFar: Long = NodeResult.NOT_MEASURED,
        ): NodeStats =
            NodeStats(
                nodeId = nodeId,
                status = NodeStatus.RUNNING,
                startedAt = startedAt,
                completedAt = null,
                durationMs = 0,
                rowsOut = rowsSoFar,
                bytesOut = NodeResult.NOT_MEASURED,
            )

        /**
         * Synthesizes a node that never started (§7.2 row 3) — a dependency failed, or the
         * execution was cancelled before this node ran. No timings, because there are none.
         */
        fun aborted(
            nodeId: String,
            startedAt: Instant? = null,
        ): NodeStats =
            NodeStats(
                nodeId = nodeId,
                status = NodeStatus.ABORTED,
                startedAt = startedAt,
                completedAt = null,
                durationMs = 0,
                rowsOut = NodeResult.NOT_MEASURED,
                bytesOut = NodeResult.NOT_MEASURED,
            )
    }
}

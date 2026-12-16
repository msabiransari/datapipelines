package co.datapipelines.executor

import co.datapipelines.typesystem.ColumnSchema
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.Dialect
import co.datapipelines.typesystem.TypeMappingWarning
import org.springframework.dao.DataAccessException
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

/**
 * The Redis-backed store for the caller node's result (dag-executor.md §6.4.2, D9).
 *
 * There is **one** delivery model for surface callers: every caller result is fully materialized
 * here before the source connection closes, and every read — the `data_ready` inline first page,
 * the REST cursor, the MCP tool — pages the stored result. No inline-vs-claim-check split, no
 * live `ResultSet` outliving a node ([REST API §7](../../../../../../../docs/rest-api.md)).
 *
 * The single, deliberate exception is internal: a child execution spawned by a PIPELINE node can
 * carry a [DirectResultSink] (design §4.2's `direct` mode), in which case its caller result
 * streams to the parent executor and never passes through this store at all.
 *
 * ## Addressed by reference, never by execution (#1288)
 *
 * Everything already stored is read, rechecked and discarded by a [ResultReference]. The write methods that take an
 * execution id can only mean that execution's own content; a fill other executions may read is written by
 * [materializeFill] and found again only through the execution's binding ([ResultBindings]).
 */
interface ResultStore : StoredResultReader {
    /**
     * Drains [resultSet] into the store, checking the size cap **as it goes**, and returns the
     * reference the executor carries onward (§6.4.2).
     *
     * @param sourceDialect the dialect of the database the cursor came from. Column metadata is
     *   mapped through **that** dialect's mapper, never H2's — the same rule staging §3.2 states
     *   for ingress, and for the same reason: a source dialect's JDBC codes and type names do not
     *   mean what another's mean, so mapping them through the wrong table mislabels the wire
     *   schema. (§6.4.2 step 1 says "convert to canonical column descriptors" without naming the
     *   mapper; this parameter is how that is done correctly — reported as a spec clarification.)
     * @param ttlSeconds the already-clamped effective TTL (§6.4.2 step 4, REST API §7.4).
     * @throws co.datapipelines.typesystem.DatapipelinesException `result.too_large` when the cap
     *   is crossed (the partial result is discarded first), or `result.storage_unavailable` when
     *   Redis rejects a write.
     */
    suspend fun materialize(
        executionId: UUID,
        resultSet: ResultSet,
        sourceDialect: Dialect,
        ttlSeconds: Long,
        /**
         * Told the store's measured boundaries (149): each page write, the meta finalization,
         * and the commit. Cursor advancement is the CALLER's to observe — it wraps the cursor —
         * so an implementation reports only what it does with the rows. [OperationObserver.NONE]
         * by default.
         */
        observer: OperationObserver = OperationObserver.NONE,
    ): StoredResult

    /** #1287 — [materialize] with trusted policy-controlled [retention]. */
    suspend fun materialize(
        executionId: UUID,
        resultSet: ResultSet,
        sourceDialect: Dialect,
        ttlSeconds: Long,
        observer: OperationObserver,
        retention: ResolvedResultRetention?,
    ): StoredResult = materialize(executionId, resultSet, sourceDialect, retention?.ttlSeconds ?: ttlSeconds, observer)

    /**
     * Stores an **already-decoded** result — canonical [schema] plus [rows] — under exactly the
     * contract [materialize] fulfils: same key layout, same during-drain size cap, same expiry,
     * same `describe`/`page` readability.
     *
     * This is the re-publication half of composition (design §4.2): a parent PIPELINE node whose
     * own `output.target` is `"caller"` lands the child's `direct`-streamed rows here so the
     * parent's caller gets an ordinary cursor result. The rows carry no ResultSet and no dialect
     * — decoding and dialect mapping happened upstream, in the child's executor.
     *
     * @param ttlSeconds the already-clamped effective TTL, as for [materialize].
     * @throws co.datapipelines.typesystem.DatapipelinesException `result.too_large` /
     *   `result.storage_unavailable`, under the same rules as [materialize].
     */
    suspend fun materializeRows(
        executionId: UUID,
        schema: List<ColumnSchema>,
        rows: Sequence<List<Any?>>,
        ttlSeconds: Long,
        /** As [materialize]; here the pull from [rows] is reported as the fetch. */
        observer: OperationObserver = OperationObserver.NONE,
    ): StoredResult

    /** #1287 — [materializeRows] with trusted policy-controlled [retention]. */
    suspend fun materializeRows(
        executionId: UUID,
        schema: List<ColumnSchema>,
        rows: Sequence<List<Any?>>,
        ttlSeconds: Long,
        observer: OperationObserver,
        retention: ResolvedResultRetention?,
    ): StoredResult = materializeRows(executionId, schema, rows, retention?.ttlSeconds ?: ttlSeconds, observer)

    /**
     * Writes one unpublished reusable fill (#1288) through the same ordered writer, size cap, reservation commit and
     * fixed first-write expiry as [materialize]. Its stored header names no execution, caller or URL. Nothing can find
     * the fill until its attempt is published and recorded as succeeded, so a partial write is never visible.
     */
    suspend fun materializeFill(
        fill: ReusableFillWrite,
        resultSet: ResultSet,
        sourceDialect: Dialect,
        observer: OperationObserver = OperationObserver.NONE,
    ): StoredResult = throw UnsupportedOperationException("this result store holds no reusable fills")

    /** [materializeFill] for rows that are already decoded, as [materializeRows] is to [materialize]. */
    suspend fun materializeFillRows(
        fill: ReusableFillWrite,
        schema: List<ColumnSchema>,
        rows: Sequence<List<Any?>>,
        observer: OperationObserver = OperationObserver.NONE,
    ): StoredResult = throw UnsupportedOperationException("this result store holds no reusable fills")

    /** Drops a stored result — used to discard a partial result after an aborted drain. */
    fun discard(reference: ResultReference)

    /**
     * Rechecks a stored result against current local retention policy (#1287).
     * Tightens expiry in place when limits narrowed; deletes and returns false when ineligible or absent.
     */
    fun recheckPolicy(reference: ResultReference): Boolean = true
}

/** Reads stored result content by its exact reference. */
interface StoredResultReader {
    /** Verifies complete stored content and returns its initial view at the requested inline page size. */
    fun verifyComplete(
        reference: ResultReference,
        firstPageRows: Int? = null,
    ): StoredResultView? = describe(reference, firstPageRows)

    /**
     * Everything `data_ready` needs, read back **from the stored result** rather than from the
     * ResultSet (§6.4.2): schema, the inline first page, totals, and the expiry.
     *
     * [firstPageRows] sizes the inline page. Null means the configured
     * `datapipelines.result.page-size-rows`, which is every caller's behaviour up to 074; the
     * `DP-Result-Page-Rows` request header (ruling R-EP4) is what supplies a value, clamped by
     * the surface before it gets here.
     *
     * @return null when the content is unknown or its TTL has elapsed, or when the header survives but
     *   the rows it counts are gone — including rows that disappear during this read, so the first
     *   page actually read must hold every row the header counts for it (a result with lost rows is
     *   not a readable result).
     */
    fun describe(
        reference: ResultReference,
        firstPageRows: Int? = null,
    ): StoredResultView?

    /**
     * One page of the stored result, or null when the content is unknown or expired, or when its rows are
     * gone while the header survives — judged by the rows this read returned, so a range the header
     * counts rows in never comes back empty or short (REST §7.2). A page at or beyond the end is a
     * valid empty page.
     */
    fun page(
        reference: ResultReference,
        offset: Long,
        limit: Int,
    ): ResultPage?
}

/**
 * What [ResultStore.materialize] returns (§6.4.2 step 5).
 *
 * Only [reference] travels onward, in `NodeResult.callerResultRef`; the rest is stats and the
 * `data_ready` payload's raw material.
 */
data class StoredResult(
    val reference: ResultReference,
    val totalRows: Long,
    val bytes: Long,
    val expiresAt: Instant,
    /** Type-mapping warnings raised for the result's columns; never fatal (type-system §8.2). */
    val warnings: List<TypeMappingWarning> = emptyList(),
    /** Effective lifetime in seconds stored with the result (#1287). */
    val ttlSeconds: Long? = null,
)

/**
 * The stored result's header plus its inline first page — the source of `data_ready`.
 *
 * It names no execution (#1288): the content may serve several, so the id, the URL and the correlation on the wire are
 * always the REQUESTING execution's, supplied by the caller.
 */
data class StoredResultView(
    val reference: ResultReference,
    val schema: List<ColumnSchema>,
    val firstPage: List<List<Any?>>,
    val totalRows: Long,
    val bytes: Long,
    val expiresAt: Instant,
    val warnings: List<TypeMappingWarning> = emptyList(),
    /**
     * Stored lifetime in seconds (#1287), or null for legacy/mocked views. For a reusable fill, the whole seconds it
     * still has: each execution bound to it is told its own remainder of the one fixed expiry.
     */
    val ttlSeconds: Long? = null,
    /** When the first row was written, the instant the lifetime is counted from; null for legacy/mocked views. */
    val writtenAt: Instant? = null,
    internal val fillId: UUID? = null,
    internal val generations: Map<String, Long>? = null,
    /** The attempt a fill was written by, and whether it was ever published (#1289). */
    internal val manifest: FillManifest? = null,
    internal val published: Boolean = false,
    /** The stored retention facts, for a binding made by an instance that did not run the execution. */
    internal val retained: ResultAttribution? = null,
) {
    /** True when the stored result holds more rows than the inline first page carries. */
    val hasMore: Boolean get() = totalRows > firstPage.size
}

/**
 * One cursor page (REST API §7.3). Row order is stable because the result is fully materialized. Like
 * [StoredResultView] it names no execution; the surface stamps the one it was asked for.
 */
data class ResultPage(
    val schema: List<ColumnSchema>,
    val rows: List<List<Any?>>,
    val offset: Long,
    val limit: Int,
    val totalRows: Long,
    val expiresAt: Instant,
) {
    val hasMore: Boolean get() = offset + rows.size < totalRows
}

/** Where and how one reusable fill is written: its own reference, its retention, and the generations it is valid for. */
data class ReusableFillWrite(
    val reference: ResultReference.Reusable,
    val retention: ResolvedResultRetention,
    val generations: Map<String, Long>,
    /** The attempt the fill belongs to; stored in its header and compared before it is published or served. */
    val manifest: FillManifest,
)

/**
 * Writes a caller node's cursor to wherever its run's result belongs: [fill] when the run computes a reusable one,
 * otherwise [executionId]'s own content.
 */
@Suppress("LongParameterList") // the two writes' own parameters, chosen between in one place
suspend fun ResultStore.materializeCaller(
    executionId: UUID,
    fill: ReusableFillWrite?,
    resultSet: ResultSet,
    sourceDialect: Dialect,
    ttlSeconds: Long,
    observer: OperationObserver,
    retention: ResolvedResultRetention?,
): StoredResult =
    try {
        if (fill != null) {
            materializeFill(fill, resultSet, sourceDialect, observer)
        } else {
            materialize(executionId, resultSet, sourceDialect, ttlSeconds, observer, retention)
        }
    } catch (e: DataAccessException) {
        throw ResultFailureSanitizer.sanitizeWrite(executionId, e)
    } catch (e: DatapipelinesException) {
        throw ResultFailureSanitizer.sanitizeWrite(executionId, e)
    }

/** [materializeCaller] for rows that are already decoded (a composed child's, a script's). */
@Suppress("LongParameterList")
suspend fun ResultStore.materializeCallerRows(
    executionId: UUID,
    fill: ReusableFillWrite?,
    schema: List<ColumnSchema>,
    rows: Sequence<List<Any?>>,
    ttlSeconds: Long,
    observer: OperationObserver,
    retention: ResolvedResultRetention?,
): StoredResult =
    try {
        if (fill != null) {
            materializeFillRows(fill, schema, rows, observer)
        } else {
            materializeRows(executionId, schema, rows, ttlSeconds, observer, retention)
        }
    } catch (e: DataAccessException) {
        throw ResultFailureSanitizer.sanitizeWrite(executionId, e)
    } catch (e: DatapipelinesException) {
        throw ResultFailureSanitizer.sanitizeWrite(executionId, e)
    }

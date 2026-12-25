package co.datapipelines.web.executions

import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.executor.ExecutionRecord
import co.datapipelines.executor.ExecutionRepository
import co.datapipelines.executor.ExecutionResults
import co.datapipelines.executor.ExecutionStatus
import co.datapipelines.executor.ExecutionTrigger
import co.datapipelines.executor.ResultConfig
import co.datapipelines.executor.ResultPage
import co.datapipelines.executor.ResultReader
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.ColumnSchema
import co.datapipelines.typesystem.LogicalType
import co.datapipelines.web.api.ApiErrors
import co.datapipelines.web.api.ApiException
import co.datapipelines.web.api.visibleTo
import co.datapipelines.web.metrics.WebMetrics
import co.datapipelines.web.sse.ExecutionStreamAuthority
import co.datapipelines.web.sse.StreamVerdict
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * A run whose result may be read, with the reader that was judged for it: the pages are read for that same reader.
 *
 * [session] is the session the request filter admitted, set by the session route's CSV download only (#1338 r7 V1): the
 * download judges it again before every page after the first, so a session that stops being valid mid-download (an
 * identity reset, an expiry, a deactivation, a removed membership) is cut there. The published route (API key) and the
 * screen partial carry none.
 */
data class ReadableResult(
    val record: ExecutionRecord,
    val reader: ResultReader,
    val session: AuthenticatedPrincipal? = null,
)

/**
 * The uniform result cursor (rest-api.md §7) — `GET /executions/{id}/result`.
 *
 * One storage model, one retrieval path: every caller result was fully materialized in Redis
 * before `data_ready` existed, so paging here is a read through [ExecutionResults] by execution id —
 * never a live query, never a key built from the id (#1288: the run's binding names its content).
 *
 * ## Rule order (§7.6)
 * Unknown **or non-owned** execution → `404 result.execution_not_found` (ownership failures are
 * indistinguishable from absence — carry-forward #2). Still running → `409
 * result.execution_incomplete`. Failed, aborted or `OUTCOME_UNKNOWN` → `410 result.execution_failed`; a confirmed
 * SUCCESS whose result was never delivered → `503 result.storage_unavailable` (#1035). TTL elapsed →
 * `410 result.expired`; a result that should still be alive and cannot be read whole → `503
 * result.storage_unavailable` (#1288). Unknown format → `400 result.format_unsupported`.
 *
 * ## Formats (§7.5)
 * `json` pages (`offset`/`limit`, clamped by [ResultConfig]). `csv` is the full result with a
 * header row, written page by page to the response stream — never buffered whole. **`arrow` is
 * recognized but not served by this build**: no Arrow artifact exists in the version catalog and
 * hand-rolling the IPC format without one is not verifiable; the request is answered with
 * `result.format_unsupported` naming `json`/`csv`, and the missing dependency is reported to the
 * orchestrator rather than silently added. This is the one deliberate §7.5 deviation.
 */
class ResultCursor(
    private val executions: ExecutionRepository,
    private val results: ExecutionResults,
    private val resultConfig: ResultConfig,
    private val metrics: WebMetrics,
    /** §7.2/§7.7 visibility — shared with the metadata read so the two cannot disagree. */
    private val visibility: ExecutionVisibility = ExecutionVisibility(),
    /**
     * #1338 r7 V1: the judgement an open execution stream makes of its subscriber, asked of a CSV download's
     * [ReadableResult.session] before every page after the first. Null only in tests that carry no session; a session
     * with no authority to ask is refused (fail closed).
     */
    private val sessionAuthority: ExecutionStreamAuthority? = null,
) {
    /**
     * The visibility + status gate every format passes through first (§7.6's row order). [reader] is who the result is
     * read for: the run's own access pins are judged here, before its status says anything and before the store is
     * asked, and again on every page read through the returned [ReadableResult].
     */
    @Suppress("ThrowsCount") // each §7.6 row is its own throw; collapsing them would obscure the table
    fun readable(
        executionId: UUID,
        principal: AuthenticatedPrincipal,
        reader: ResultReader = ResultReaders.rest(principal),
    ): ReadableResult {
        val record = executions.findById(principal.requireWorkspace().id, executionId)
        // #10 L2: a DASHBOARD run streams its rows into the refresh's collector and stores NO result — its cursor would
        // answer an empty page that reads as a successful zero-row result. It is the family's not-found instead.
        if (record == null || record.triggeredVia == ExecutionTrigger.DASHBOARD || !visibility.visible(record, principal, executionId)) {
            metrics.cursorRead(FORMAT_NONE, WebMetrics.OUTCOME_NOT_FOUND)
            throw ApiErrors.executionNotFound(executionId.toString())
        }
        results.requireAuthorized(executionId, reader)
        when (record.status) {
            ExecutionStatus.RUNNING -> throw ApiErrors.executionIncomplete(executionId.toString())
            ExecutionStatus.FAILED, ExecutionStatus.ABORTED -> throw ApiErrors.executionFailed(executionId.toString())
            ExecutionStatus.OUTCOME_UNKNOWN -> throw ApiErrors.executionOutcomeUnknown(executionId.toString())
            ExecutionStatus.SUCCESS -> if (record.resultUnavailable) throw ApiErrors.resultDeliveryFailed(executionId.toString())
        }
        return ReadableResult(record, reader)
    }

    /** Parses the `format` parameter (§7.5/§7.6). See the class KDoc for `arrow`. */
    fun formatOf(raw: String?): String {
        val format = raw?.trim()?.lowercase() ?: FORMAT_JSON
        if (format !in FORMATS) throw ApiErrors.formatUnsupported(format, SUPPORTED_NOW)
        if (format == FORMAT_ARROW) {
            throw ApiException(
                PipelineErrorCodes.Result.FORMAT_UNSUPPORTED,
                "Result format 'arrow' is not available in this build (no Arrow encoder dependency).",
                mapOf("format" to format, "supported" to SUPPORTED_NOW, ApiErrors.REASON to "arrow_encoder_absent"),
            )
        }
        return format
    }

    /**
     * The JSON page (§7.3), or the zero-caller empty page (the same "no caller node is success,
     * not an error" reading `mcp-server` documented for §6.2.15 — rest-api §7 has no row for it).
     */
    fun jsonPage(
        readable: ReadableResult,
        offset: Long,
        limit: Int?,
    ): Map<String, Any?> {
        val executionId = readable.record.executionId
        if (readable.record.resultRowCount == null) return emptyPage(executionId, offset, limit)
        val effectiveOffset = offset.coerceAtLeast(0)
        val page =
            results.page(executionId, readable.reader, effectiveOffset, resultConfig.effectiveLimit(limit))
                ?: run {
                    metrics.cursorRead(FORMAT_JSON, WebMetrics.OUTCOME_EXPIRED)
                    throw ApiErrors.resultExpired(executionId.toString())
                }
        metrics.cursorRead(FORMAT_JSON, WebMetrics.OUTCOME_HIT)
        return pagePayload(executionId, page)
    }

    /**
     * Opens the full result as a CSV download (§7.5) as the response body that writes it: a header row of column names, then one
     * line per row, big integers and decimals in their wire-string form. Values arrive from the store already
     * wire-encoded, so rendering is quoting, not conversion.
     *
     * Every stored row is verified before committing the response, so earlier damage receives the corresponding HTTP error.
     *
     * From then on the response streams chunk by chunk and its status is committed: a result whose TTL elapses
     * **mid-download** (fixed expiry, §7.4 — reads never extend it) surfaces as a broken stream, not a retroactive 410.
     * Every chunk is authorized again and has to be whole, so a short file never ends like a complete one. A download that
     * carries its [ReadableResult.session] also judges that session again before every page after the first (#1338 r7 V1):
     * a refusal stops it before that page is read, as the same broken stream.
     */
    fun openCsv(readable: ReadableResult): CsvDownload {
        // Zero-caller: an empty 200 body.
        if (readable.record.resultRowCount == null) return CsvDownload { }
        if (results.verifyComplete(readable.record.executionId, readable.reader) == null) {
            throw ApiErrors.resultExpired(readable.record.executionId.toString())
        }
        val first = csvPage(readable, 0L, resultConfig.pageMaxRows)
        return CsvDownload { out -> writeCsv(readable, first, out) }
    }

    private fun writeCsv(
        readable: ReadableResult,
        first: ResultPage,
        out: OutputStream,
    ) {
        val writer = OutputStreamWriter(out, StandardCharsets.UTF_8)
        // Column names are server-generated identifiers, not cell data — quote only.
        writer.write(first.schema.joinToString(",") { if (needsQuoting(it.name)) "\"${it.name}\"" else it.name } + "\n")
        var page = first
        var writtenRows = 0L
        while (true) {
            val sameDataset = page.totalRows == first.totalRows && page.schema == first.schema
            val expectedRows = (first.totalRows - writtenRows).coerceIn(0L, resultConfig.pageMaxRows.toLong())
            if (!sameDataset || page.offset != writtenRows || page.rows.size.toLong() != expectedRows) {
                throw ApiErrors.resultUnreadable(readable.record.executionId.toString())
            }
            page.rows.forEach { row ->
                writer.write(row.mapIndexed { i, value -> csvField(value, page.schema[i]) }.joinToString(",") + "\n")
            }
            writtenRows += page.rows.size
            writer.flush()
            if (!page.hasMore) break
            requireSessionStillAdmitted(readable)
            page = csvPage(readable, writtenRows, resultConfig.pageMaxRows)
        }
        if (writtenRows != first.totalRows) throw ApiErrors.resultUnreadable(readable.record.executionId.toString())
        metrics.cursorRead(FORMAT_CSV, WebMetrics.OUTCOME_HIT)
    }

    /**
     * #1338 r7 V1: the download's session must still be admitted, by the same verdict a new request with its cookie would
     * meet, before the next page is read. Anything but [StreamVerdict.ALLOWED] stops the download here; the response is
     * committed, so the converter turns it into a broken transfer that says nothing about why.
     */
    private fun requireSessionStillAdmitted(readable: ReadableResult) {
        val session = readable.session ?: return
        val verdict = sessionAuthority?.verdict(session, readable.record.executionId) ?: StreamVerdict.REVOKED
        if (verdict != StreamVerdict.ALLOWED) throw DownloadSessionRefusedException()
    }

    private fun csvPage(
        readable: ReadableResult,
        offset: Long,
        limit: Int,
    ): ResultPage =
        results.page(readable.record.executionId, readable.reader, offset, limit)
            ?: run {
                metrics.cursorRead(FORMAT_CSV, WebMetrics.OUTCOME_EXPIRED)
                throw ApiErrors.resultExpired(readable.record.executionId.toString())
            }

    private fun pagePayload(
        executionId: UUID,
        page: ResultPage,
    ): Map<String, Any?> =
        mapOf(
            "execution_id" to executionId.toString(),
            "schema" to page.schema,
            "rows" to page.rows,
            "row_count" to page.rows.size,
            "offset" to page.offset,
            "limit" to page.limit,
            "total_rows" to page.totalRows,
            "has_more" to page.hasMore,
            "expires_at" to page.expiresAt.toString(),
        )

    private fun emptyPage(
        executionId: UUID,
        offset: Long,
        limit: Int?,
    ): Map<String, Any?> =
        mapOf(
            "execution_id" to executionId.toString(),
            "schema" to emptyList<Any?>(),
            "rows" to emptyList<Any?>(),
            "row_count" to 0,
            "offset" to offset.coerceAtLeast(0),
            "limit" to resultConfig.effectiveLimit(limit),
            "total_rows" to 0L,
            "has_more" to false,
            "expires_at" to null,
        )

    /**
     * RFC 4180 quoting; null renders empty. Wire-encoded values need no further conversion.
     *
     * Formula-injection guard (gate C, F1): a cell of a **STRING** column whose first character is
     * `=`, `+`, `-`, `@` or a tab is prefixed with a single quote, so a CSV opened in a
     * spreadsheet renders it as text instead of evaluating it. The guard is scoped to
     * [LogicalType.STRING] on purpose: a `BIGINTEGER`/`BIGDECIMAL` wire-string is a number and
     * cannot legally contain formula text, so prefixing it would corrupt the §7.5 wire-string
     * form for nothing. The JSON cursor is not a spreadsheet import path and stays untouched.
     */
    private fun csvField(
        value: Any?,
        column: ColumnSchema,
    ): String {
        var text = value?.toString() ?: return ""
        if (isFormulaRisk(value, column, text)) text = "'$text"
        return if (needsQuoting(text)) "\"${text.replace("\"", "\"\"")}\"" else text
    }

    /** Only STRING columns can carry formula text; BIG* wire-strings are numbers (gate C, F1). */
    private fun isFormulaRisk(
        value: Any?,
        column: ColumnSchema,
        text: String,
    ): Boolean = column.type == LogicalType.STRING && value is String && text.isNotEmpty() && text.first() in FORMULA_PREFIXES

    private fun needsQuoting(text: String): Boolean = text.any { it in NEEDS_QUOTING }

    companion object {
        const val FORMAT_JSON = "json"
        const val FORMAT_CSV = "csv"
        const val FORMAT_ARROW = "arrow"

        /** Metrics tag for a read that never got as far as a format. */
        const val FORMAT_NONE = "none"

        /** Every token §7.5 names — recognition and rejection are separate questions. */
        val FORMATS = setOf(FORMAT_JSON, FORMAT_ARROW, FORMAT_CSV)

        /** The formats this build actually serves — see the class KDoc. */
        val SUPPORTED_NOW = listOf(FORMAT_JSON, FORMAT_CSV)

        /** The characters that force RFC 4180 quoting. */
        private val NEEDS_QUOTING = setOf(',', '"', '\n', '\r')

        /** First characters that make a spreadsheet evaluate a cell as a formula (gate C, F1). */
        private val FORMULA_PREFIXES = setOf('=', '+', '-', '@', '\t')
    }
}

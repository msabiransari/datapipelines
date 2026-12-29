package co.datapipelines.pages

import co.datapipelines.typesystem.DatapipelinesException
import java.sql.Connection
import java.util.UUID

/**
 * Bounded working-preview, restricted-public and published-sitemap readers over P4's content schema
 * (B 178, B 354–360, P5 A3).
 */
class EditorialBindingReader(
    private val db: Connection,
    private val schema: String,
) {
    private val recordsTable = ContentStoreContract.qualified(schema, "content_records")
    private val revisionsTable = ContentStoreContract.qualified(schema, "content_record_revisions")
    private val publishedView = ContentStoreContract.qualified(schema, ContentStoreContract.PUBLISHED_VIEW)

    private data class RawBindingRow(
        val recordId: UUID,
        val slug: String,
        val payloadJson: String,
    )

    /** Reads non-archived working revisions for preview on the writer pool, projecting only public fields. */
    fun readWorkingBindingRows(
        query: RecordBindingQuery,
        presentation: PagesPresentation,
    ): RecordBindingResult {
        EditorialValidation.validateBindingDescriptors(query.shape, query.fields, presentation)
        val rawRows = fetchWorkingRawRows(query)
        return materializeBindingRows(query, rawRows, presentation)
    }

    /** Reads published records strictly through P4's restricted `published_content_view` on the reader pool. */
    fun readPublishedBindingRows(
        query: RecordBindingQuery,
        presentation: PagesPresentation,
    ): RecordBindingResult {
        EditorialValidation.validateBindingDescriptors(query.shape, query.fields, presentation)
        val rawRows = fetchPublishedRawRows(query)
        return materializeBindingRows(query, rawRows, presentation)
    }

    /**
     * Enumerates published detail slugs strictly through `published_content_view`, omitting [literalPaths]
     * and respecting URL, byte and deadline budgets (B 178, P5 A3).
     */
    @Suppress("LongParameterList")
    fun readPublishedSitemap(
        siteId: UUID,
        recordType: String,
        pathPrefix: String,
        literalPaths: Set<String>,
        maxUrls: Int,
        maxBytes: Long,
        deadlineNanos: Long,
    ): SitemapReadResult {
        val sql =
            "SELECT record_id, published_slug FROM $publishedView " +
                "WHERE site_id = ? AND record_type = ? ORDER BY published_slug ASC, record_id ASC"
        return db.prepareStatement(sql).use { st ->
            var i = 1
            st.setObject(i++, siteId)
            st.setString(i, recordType)
            st.executeQuery().use { rs ->
                drainSitemapRows(rs, pathPrefix, literalPaths, maxUrls, maxBytes, deadlineNanos)
            }
        }
    }

    @Suppress("LongParameterList")
    private fun drainSitemapRows(
        rs: java.sql.ResultSet,
        pathPrefix: String,
        literalPaths: Set<String>,
        maxUrls: Int,
        maxBytes: Long,
        deadlineNanos: Long,
    ): SitemapReadResult {
        val entries = mutableListOf<SitemapCandidate>()
        var bytes = 0L
        var complete = true
        while (rs.next() && complete) {
            val outcome =
                collectSitemapRow(
                    rs.getObject("record_id", UUID::class.java),
                    rs.getString("published_slug"),
                    pathPrefix,
                    literalPaths,
                    entries.size,
                    bytes,
                    maxUrls,
                    maxBytes,
                    deadlineNanos,
                )
            when (outcome) {
                is SitemapStep.Admit -> {
                    entries += outcome.candidate
                    bytes = outcome.totalBytes
                }

                SitemapStep.Skip -> {}

                SitemapStep.Stop -> {
                    complete = false
                }
            }
        }
        return SitemapReadResult(entries, bytes, complete)
    }

    private sealed interface SitemapStep {
        data class Admit(
            val candidate: SitemapCandidate,
            val totalBytes: Long,
        ) : SitemapStep

        data object Skip : SitemapStep

        data object Stop : SitemapStep
    }

    @Suppress("LongParameterList")
    private fun collectSitemapRow(
        recordId: UUID,
        slug: String,
        pathPrefix: String,
        literalPaths: Set<String>,
        currentCount: Int,
        currentBytes: Long,
        maxUrls: Int,
        maxBytes: Long,
        deadlineNanos: Long,
    ): SitemapStep {
        if (System.nanoTime() > deadlineNanos) return SitemapStep.Stop
        val path = if (pathPrefix == "/") "/$slug" else "${pathPrefix.trimEnd('/')}/$slug"
        if (path in literalPaths) return SitemapStep.Skip
        val nextBytes = currentBytes + path.toByteArray(Charsets.UTF_8).size.toLong()
        if (currentCount >= maxUrls || nextBytes > maxBytes) return SitemapStep.Stop
        return SitemapStep.Admit(SitemapCandidate(recordId, slug, path), nextBytes)
    }

    private fun fetchWorkingRawRows(query: RecordBindingQuery): List<RawBindingRow> {
        val limit = fetchLimit(query)
        val offset = if (query.many && query.pageSize != null) (query.page - 1L) * query.pageSize else 0L
        val slugFilter = if (!query.many) " AND rev.working_slug = ?" else ""
        val sql =
            "SELECT r.id AS record_id, rev.working_slug AS slug, rev.payload_json::text AS payload " +
                "FROM $recordsTable r " +
                "JOIN $revisionsTable rev ON rev.record_id = r.id AND rev.revision = r.working_revision " +
                "WHERE r.site_id = ? AND r.record_type = ? AND NOT r.archived$slugFilter " +
                "ORDER BY rev.working_slug ASC, r.id ASC LIMIT ? OFFSET ?"
        return executeBindingSelect(sql, query, limit, offset)
    }

    private fun fetchPublishedRawRows(query: RecordBindingQuery): List<RawBindingRow> {
        val limit = fetchLimit(query)
        val offset = if (query.many && query.pageSize != null) (query.page - 1L) * query.pageSize else 0L
        val slugFilter = if (!query.many) " AND published_slug = ?" else ""
        val sql =
            "SELECT record_id, published_slug AS slug, public_payload_json::text AS payload " +
                "FROM $publishedView " +
                "WHERE site_id = ? AND record_type = ?$slugFilter " +
                "ORDER BY published_slug ASC, record_id ASC LIMIT ? OFFSET ?"
        return executeBindingSelect(sql, query, limit, offset)
    }

    private fun executeBindingSelect(
        sql: String,
        query: RecordBindingQuery,
        limit: Int,
        offset: Long,
    ): List<RawBindingRow> =
        db.prepareStatement(sql).use { st ->
            var i = 1
            st.setObject(i++, query.siteId)
            st.setString(i++, query.recordType)
            if (!query.many) st.setString(i++, requireNotNull(query.slug) { "Detail read requires slug" })
            st.setInt(i++, limit)
            st.setLong(i, offset)
            st.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        add(
                            RawBindingRow(
                                recordId = rs.getObject("record_id", UUID::class.java),
                                slug = rs.getString("slug"),
                                payloadJson = rs.getString("payload"),
                            ),
                        )
                    }
                }
            }
        }

    private fun fetchLimit(query: RecordBindingQuery): Int =
        when {
            !query.many -> 2
            query.pageSize != null -> query.pageSize + 1
            else -> query.maxRows + 1
        }

    private fun materializeBindingRows(
        query: RecordBindingQuery,
        rawRows: List<RawBindingRow>,
        presentation: PagesPresentation,
    ): RecordBindingResult {
        checkCardinalityBounds(query, rawRows.size)
        val validated = mutableListOf<RecordBindingRow>()
        var sourceBytes = 0L
        var projectedBytes = 0L
        for (raw in rawRows) {
            sourceBytes += EditorialValidation.rawJsonBytes(raw.payloadJson)
            if (sourceBytes > query.maxSourceBytes) {
                bindingInvalid("Exceeded max-source-bytes (${query.maxSourceBytes})")
            }
            val projected = decodeAndProject(raw, query, presentation)
            projectedBytes += EditorialValidation.canonicalRowBytes(projected)
            if (projectedBytes > query.maxProjectedBytes) {
                projectedLimitExceeded(query.maxProjectedBytes)
            }
            validated += RecordBindingRow(raw.recordId, raw.slug, projected)
        }
        val pageSize = query.pageSize
        val hasNext = query.many && pageSize != null && validated.size > pageSize
        val emitted = if (hasNext) validated.take(checkNotNull(pageSize)) else validated
        return RecordBindingResult(emitted, hasNext, sourceBytes, projectedBytes)
    }

    private fun checkCardinalityBounds(
        query: RecordBindingQuery,
        count: Int,
    ) {
        if (!query.many && count == 0) {
            throw DatapipelinesException(PagesErrorCodes.CONTENT_NOT_FOUND, "Record not found")
        }
        if (!query.many && count > 1) {
            bindingInvalid("Multiple detail matches")
        }
        if (query.many && query.pageSize == null && count > query.maxRows) {
            bindingInvalid("Unpaged binding exceeded max-rows (${query.maxRows})")
        }
    }

    private fun decodeAndProject(
        raw: RawBindingRow,
        query: RecordBindingQuery,
        presentation: PagesPresentation,
    ): Map<String, PagesValue?> {
        val decoded =
            EditorialValidation.decodePayloadMap(raw.payloadJson)
                ?: bindingInvalid("Malformed stored row JSON")
        return EditorialValidation.projectAndValidateRow(decoded, query.shape, query.fields, presentation)
    }

    private fun bindingInvalid(message: String): Nothing = throw DatapipelinesException(PagesErrorCodes.PAGE_BINDING_INVALID, message)

    private fun projectedLimitExceeded(limit: Long): Nothing =
        throw DatapipelinesException(
            PagesErrorCodes.PAGE_LIMIT_EXCEEDED,
            "Exceeded max-projected-bytes ($limit)",
            mapOf("setting" to LimitSetting.MAX_PROJECTED_BYTES.key, "limit" to limit),
        )
}

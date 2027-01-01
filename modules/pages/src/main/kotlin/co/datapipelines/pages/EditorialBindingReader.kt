package co.datapipelines.pages

import co.datapipelines.typesystem.DatapipelinesException
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.sql.Connection
import java.sql.ResultSet
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Bounded streaming working-preview, restricted-public and published-sitemap readers over P4's content schema
 * (B 126, 178, 184, 199–200, 255, 354–360, 439; P5 A3).
 */
class EditorialBindingReader(
    private val db: Connection,
    private val schema: String,
    private val nanoClock: () -> Long = System::nanoTime,
) {
    private val recordsTable = ContentStoreContract.qualified(schema, "content_records")
    private val revisionsTable = ContentStoreContract.qualified(schema, "content_record_revisions")
    private val publishedView = ContentStoreContract.qualified(schema, ContentStoreContract.PUBLISHED_VIEW)

    // JDBC buffers a whole tuple even when the client asks for a stream. Bound the projection in PostgreSQL.
    private val workingProjection = boundedProjection("rev.payload_json")
    private val publishedProjection = boundedProjection("public_payload_json")

    private fun boundedProjection(column: String): String =
        "CASE WHEN octet_length($column::text) <= ? THEN $column::text END AS payload, " +
            "(octet_length($column::text) > ?) AS payload_over_cap"

    /** Reads non-archived working revisions for preview on the writer pool, projecting only trusted public fields. */
    fun readWorkingBindingRows(
        query: RecordBindingQuery,
        presentation: PagesPresentation,
        activeShape: EditorialShape,
        shapeLoader: (UUID, Int) -> EditorialShape,
        deadlineNanos: Long = Long.MAX_VALUE,
    ): RecordBindingResult {
        val pin = query.shape.pin
        val target = shapeLoader(pin.shapeId, pin.shapeVersion)
        if (target.pin != pin || target.publicIds != query.shape.publicIds) bindingInvalid("Untrusted working projection")
        val trusted = query.copy(shape = target)
        EditorialValidation.validateBindingDescriptors(target, trusted.fields, presentation)
        if (!EditorialValidation.isWorkingPreviewCompatible(activeShape, target, trusted.fields)) {
            bindingInvalid("Working preview fields are not approved by active editor mapping")
        }
        val limit = fetchLimit(query)
        val offset = if (query.many && query.pageSize != null) (query.page - 1L) * query.pageSize else 0L
        val sql =
            "SELECT r.id AS record_id, rev.working_slug AS slug, rev.shape_id, rev.shape_version, $workingProjection " +
                workingSource(query)
        val ctx = StreamContext(trusted, presentation, activeShape, shapeLoader, deadlineNanos, includeShapePin = true)
        return streamBindingRows(sql, ctx, limit, offset)
    }

    private fun workingSource(query: RecordBindingQuery): String {
        val slugFilter = if (!query.many) " AND rev.working_slug = ?" else ""
        return "FROM $recordsTable r " +
            "JOIN $revisionsTable rev ON rev.record_id = r.id AND rev.revision = r.working_revision " +
            "WHERE r.site_id = ? AND r.record_type = ? AND NOT r.archived$slugFilter " +
            "ORDER BY rev.working_slug ASC, r.id ASC LIMIT ? OFFSET ?"
    }

    /** Fetch pins for exactly the page and lookahead that the preview will validate. */
    fun workingPins(
        query: RecordBindingQuery,
        deadlineNanos: Long,
    ): Set<Pair<UUID, Int>> {
        val sql = "SELECT rev.shape_id, rev.shape_version " + workingSource(query)
        return db.prepareStatement(sql).use { st ->
            var index = 1
            st.setObject(index++, query.siteId)
            st.setString(index++, query.recordType)
            if (!query.many) st.setString(index++, requireNotNull(query.slug))
            st.setInt(index++, fetchLimit(query))
            st.setLong(index, (query.page - 1L) * (query.pageSize ?: 0))
            configureStatementTimeout(deadlineNanos)
            st.executeQuery().use { rs ->
                buildSet {
                    while (rs.next()) add(rs.getObject(1, UUID::class.java) to rs.getInt(2))
                }
            }
        }
    }

    /** Reads published records strictly through P4's restricted `published_content_view` on the reader pool. */
    fun readPublishedBindingRows(
        query: RecordBindingQuery,
        presentation: PagesPresentation,
        deadlineNanos: Long = Long.MAX_VALUE,
    ): RecordBindingResult {
        EditorialValidation.validateBindingDescriptors(query.shape, query.fields, presentation)
        val limit = fetchLimit(query)
        val offset = if (query.many && query.pageSize != null) (query.page - 1L) * query.pageSize else 0L
        val slugFilter = if (!query.many) " AND published_slug = ?" else ""
        val sql =
            "SELECT record_id, published_slug AS slug, $publishedProjection " +
                "FROM $publishedView " +
                "WHERE site_id = ? AND record_type = ?$slugFilter " +
                "ORDER BY published_slug ASC, record_id ASC LIMIT ? OFFSET ?"
        val ctx = StreamContext(query, presentation, activeShape = null, shapeLoader = null, deadlineNanos, includeShapePin = false)
        return streamBindingRows(sql, ctx, limit, offset)
    }

    /**
     * Enumerates published detail slugs strictly through `published_content_view`, pushing SQL `LIMIT`,
     * omitting [literalPaths], returning complete-group zero-partial output on URL/byte overflow, and
     * throwing 503 `page.unavailable` on deadline expiry (B 178, P5 A3).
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
        require(maxUrls >= 0 && maxBytes >= 0L)
        checkReadDeadline(deadlineNanos)
        val sqlLimit = minOf(Int.MAX_VALUE.toLong(), maxUrls.toLong() + literalPaths.size.toLong() + 1L).toInt()
        val sql =
            "SELECT record_id, published_slug FROM $publishedView " +
                "WHERE site_id = ? AND record_type = ? ORDER BY published_slug ASC, record_id ASC LIMIT ?"
        return try {
            db.prepareStatement(sql).use { st ->
                st.fetchSize = minOf(sqlLimit, STREAM_FETCH_SIZE)
                var i = 1
                st.setObject(i++, siteId)
                st.setString(i++, recordType)
                st.setInt(i, sqlLimit)
                configureStatementTimeout(deadlineNanos)
                st.executeQuery().use { rs ->
                    drainSitemapRows(rs, pathPrefix, literalPaths, maxUrls, maxBytes, deadlineNanos)
                }
            }
        } catch (failure: java.sql.SQLException) {
            if (EditorialSqlDeadlines.isPgTimeout(failure)) readUnavailable()
            throw failure
        }
    }

    @Suppress("LongParameterList")
    private fun drainSitemapRows(
        rs: ResultSet,
        pathPrefix: String,
        literalPaths: Set<String>,
        maxUrls: Int,
        maxBytes: Long,
        deadlineNanos: Long,
    ): SitemapReadResult {
        val entries = mutableListOf<SitemapCandidate>()
        var bytes = 0L
        while (rs.next()) {
            checkReadDeadline(deadlineNanos)
            val slug = rs.getString("published_slug")
            val path = EditorialValidation.detailLinkOrNull(slug, pathPrefix, literalPaths) ?: continue
            val nextBytes = bytes + path.toByteArray(Charsets.UTF_8).size.toLong()
            if (entries.size >= maxUrls || nextBytes > maxBytes) {
                return SitemapReadResult(emptyList(), 0L, complete = false)
            }
            entries += SitemapCandidate(rs.getObject("record_id", UUID::class.java), slug, path)
            bytes = nextBytes
        }
        checkReadDeadline(deadlineNanos)
        return SitemapReadResult(entries, bytes, complete = true)
    }

    private data class StreamContext(
        val query: RecordBindingQuery,
        val presentation: PagesPresentation,
        val activeShape: EditorialShape?,
        val shapeLoader: ((UUID, Int) -> EditorialShape)?,
        val deadlineNanos: Long,
        val includeShapePin: Boolean,
    )

    private fun streamBindingRows(
        sql: String,
        ctx: StreamContext,
        limit: Int,
        offset: Long,
    ): RecordBindingResult {
        checkReadDeadline(ctx.deadlineNanos)
        return try {
            db.prepareStatement(sql).use { st ->
                val rawCap = 2L * ctx.query.maxSourceBytes.coerceAtMost(Int.MAX_VALUE / 2L)
                val batch = maxOf(1L, FETCH_BYTES / maxOf(1L, rawCap)).toInt()
                st.fetchSize = minOf(limit, STREAM_FETCH_SIZE, batch)
                var i = 1
                st.setLong(i++, rawCap)
                st.setLong(i++, rawCap)
                st.setObject(i++, ctx.query.siteId)
                st.setString(i++, ctx.query.recordType)
                if (!ctx.query.many) st.setString(i++, requireNotNull(ctx.query.slug) { "Detail read requires slug" })
                st.setInt(i++, limit)
                st.setLong(i, offset)
                configureStatementTimeout(ctx.deadlineNanos)
                st.executeQuery().use { rs -> drainBindingRows(rs, ctx) }
            }
        } catch (failure: java.sql.SQLException) {
            if (EditorialSqlDeadlines.isPgTimeout(failure)) readUnavailable()
            throw failure
        }
    }

    private fun drainBindingRows(
        rs: ResultSet,
        ctx: StreamContext,
    ): RecordBindingResult {
        val query = ctx.query
        val validated = mutableListOf<RecordBindingRow>()
        var count = 0
        var sourceBytes = 0L
        var projectedBytes = 0L
        while (rs.next()) {
            checkReadDeadline(ctx.deadlineNanos)
            count++
            val projected =
                try {
                    checkRowCardinality(query, count)
                    verifyWorkingRowShapePin(rs, ctx)
                    val remainingSource = query.maxSourceBytes - sourceBytes
                    if (rs.getBoolean("payload_over_cap")) {
                        return handleSourceBudgetExceeded(query, query.maxSourceBytes + 1L, projectedBytes)
                    }
                    val streamed = readCompactJsonWithinBudget(rs.getBinaryStream("payload"), remainingSource)
                    if (streamed == null) {
                        return handleSourceBudgetExceeded(query, sourceBytes + remainingSource + 1L, projectedBytes)
                    }
                    sourceBytes += streamed.compactBytes
                    decodeAndProjectCompact(streamed.compactJson, query, ctx.presentation)
                } catch (failure: DatapipelinesException) {
                    throw withProjectedPrefix(failure, projectedBytes)
                }
            projectedBytes += EditorialValidation.canonicalRowBytes(projected)
            if (projectedBytes > query.maxProjectedBytes) {
                projectedLimitExceeded(query.maxProjectedBytes)
            }
            val pageSize = query.pageSize
            if (pageSize == null || validated.size < pageSize) {
                validated += RecordBindingRow(rs.getObject("record_id", UUID::class.java), rs.getString("slug"), projected)
            }
        }
        checkReadDeadline(ctx.deadlineNanos)
        if (!query.many && count == 0) {
            throw DatapipelinesException(PagesErrorCodes.CONTENT_NOT_FOUND, "Record not found")
        }
        val pageSize = query.pageSize
        val hasNext = query.many && pageSize != null && count > pageSize
        return RecordBindingResult(validated, hasNext, sourceBytes, projectedBytes)
    }

    private fun withProjectedPrefix(
        failure: DatapipelinesException,
        projectedBytes: Long,
    ): DatapipelinesException {
        if (failure.code != PagesErrorCodes.PAGE_BINDING_INVALID || projectedBytes == 0L) return failure
        val details = failure.details + ("projected_bytes" to projectedBytes)
        return DatapipelinesException(failure.code, "Invalid record binding", details, failure)
    }

    private fun verifyWorkingRowShapePin(
        rs: ResultSet,
        ctx: StreamContext,
    ) {
        if (!ctx.includeShapePin) return
        val active = checkNotNull(ctx.activeShape)
        val loader = checkNotNull(ctx.shapeLoader)
        val revShapeId = rs.getObject("shape_id", UUID::class.java)
        val revShapeVersion = rs.getInt("shape_version")
        val revShape = loader(revShapeId, revShapeVersion)
        val ok = EditorialValidation.isWorkingPreviewCompatible(active, ctx.query.shape, ctx.query.fields, revShape)
        if (!ok) {
            bindingInvalid("Working revision original shape is incompatible with requested preview projection")
        }
    }

    private fun checkRowCardinality(
        query: RecordBindingQuery,
        count: Int,
    ) {
        if (!query.many && count > 1) {
            bindingInvalid("Multiple detail matches")
        }
        if (query.many && query.pageSize == null && count > query.maxRows) {
            bindingInvalid("Unpaged binding exceeded max-rows (${query.maxRows})")
        }
    }

    private fun handleSourceBudgetExceeded(
        query: RecordBindingQuery,
        observedSourceBytes: Long,
        projectedBytes: Long,
    ): RecordBindingResult {
        if (!query.required) {
            return RecordBindingResult(
                rows = emptyList(),
                hasNext = false,
                sourceBytes = observedSourceBytes,
                projectedBytes = projectedBytes,
                optionalBindingFailed = true,
                optionalFailureCode = PagesErrorCodes.PAGE_BINDING_INVALID,
            )
        }
        bindingInvalid("Exceeded max-source-bytes (${query.maxSourceBytes})")
    }

    private data class CompactJsonRow(
        val compactJson: String,
        val compactBytes: Long,
    )

    /**
     * Streams raw JSON bytes from PostgreSQL incrementally, stripping JSON separator whitespace outside
     * string literals and aborting immediately once compact bytes exceed [remainingBudget] — never
     * materializing an oversized row in memory.
     */
    private fun readCompactJsonWithinBudget(
        stream: InputStream?,
        remainingBudget: Long,
    ): CompactJsonRow? {
        if (stream == null || remainingBudget < 0L) return null
        val acc = CompactJsonAccumulator(remainingBudget)
        val buf = ByteArray(STREAM_BUFFER_SIZE)
        stream.use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (!acc.append(buf, n)) return null
            }
        }
        return acc.finish()
    }

    private class CompactJsonAccumulator(
        private val remainingBudget: Long,
    ) {
        private val out = ByteArrayOutputStream(minOf(remainingBudget.toInt().coerceAtLeast(16), STREAM_BUFFER_SIZE))
        private var compact = 0L
        private var inString = false
        private var escaped = false

        fun append(
            buf: ByteArray,
            count: Int,
        ): Boolean {
            for (idx in 0 until count) {
                if (!acceptByte(buf[idx])) return false
            }
            return true
        }

        private fun acceptByte(b: Byte): Boolean {
            val keep = inString || !EditorialValidation.isJsonWhitespace(b)
            updateStringState(b)
            if (!keep) return true
            compact++
            if (compact > remainingBudget) return false
            out.write(b.toInt())
            return true
        }

        private fun updateStringState(b: Byte) {
            when {
                !inString && b == '"'.code.toByte() -> inString = true
                !inString -> Unit
                escaped -> escaped = false
                b == '\\'.code.toByte() -> escaped = true
                b == '"'.code.toByte() -> inString = false
            }
        }

        fun finish(): CompactJsonRow = CompactJsonRow(out.toString(Charsets.UTF_8), compact)
    }

    private fun decodeAndProjectCompact(
        compactJson: String,
        query: RecordBindingQuery,
        presentation: PagesPresentation,
    ): Map<String, PagesValue?> {
        val decoded =
            EditorialValidation.decodePayloadMap(compactJson)
                ?: bindingInvalid("Malformed stored row JSON")
        return EditorialValidation.projectAndValidateRow(decoded, query.shape, query.fields, presentation)
    }

    private fun fetchLimit(query: RecordBindingQuery): Int =
        when {
            !query.many -> 2
            query.pageSize != null -> query.pageSize + 1
            else -> query.maxRows + 1
        }

    private fun configureStatementTimeout(deadlineNanos: Long) {
        if (deadlineNanos == Long.MAX_VALUE) return
        val leftNanos = deadlineNanos - nanoClock()
        if (leftNanos <= 0L) readUnavailable()
        if (!db.autoCommit) {
            EditorialSqlDeadlines.tighten(db, (leftNanos - 1L) / NANOS_PER_MILLI + 1L)
            checkReadDeadline(deadlineNanos)
        }
    }

    private fun checkReadDeadline(deadlineNanos: Long) {
        if (deadlineNanos != Long.MAX_VALUE && nanoClock() >= deadlineNanos) {
            readUnavailable()
        }
    }

    private fun bindingInvalid(message: String): Nothing = throw DatapipelinesException(PagesErrorCodes.PAGE_BINDING_INVALID, message)

    private fun readUnavailable(): Nothing =
        throw DatapipelinesException(PagesErrorCodes.PAGE_UNAVAILABLE, "Editorial read deadline exceeded")

    private fun projectedLimitExceeded(limit: Long): Nothing =
        throw DatapipelinesException(
            PagesErrorCodes.PAGE_LIMIT_EXCEEDED,
            "Exceeded max-projected-bytes ($limit)",
            mapOf("setting" to LimitSetting.MAX_PROJECTED_BYTES.key, "limit" to limit),
        )

    private companion object {
        const val FETCH_BYTES = 65_536L
        const val STREAM_FETCH_SIZE = 32
        const val STREAM_BUFFER_SIZE = 4_096
        const val NANOS_PER_MILLI = 1_000_000L
    }
}

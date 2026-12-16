package co.datapipelines.executor

import co.datapipelines.datasources.ResultRowReader
import co.datapipelines.datasources.ResultSchema
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.ResultRetentionProfile
import co.datapipelines.typesystem.ColumnSchema
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.Dialect
import co.datapipelines.typesystem.TypeMappingWarning
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.core.JacksonException
import com.fasterxml.jackson.module.kotlin.readValue
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.data.redis.core.StringRedisTemplate
import java.sql.ResultSet
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.UUID

/**
 * The Redis implementation of [ResultStore] (dag-executor.md §6.4.2, D9, #1287).
 *
 * ## Layout
 *
 * Two keys per stored result, both carrying the same first-write absolute expiry, under the base its
 * [ResultReference.locator] names — `dp:result:<execution id>` for an execution's own content, or
 * `dp:cache:{<digest>}:<fill id>` for a reusable fill, whose braces are the Redis hash tag (#1288):
 *  - `<base>:rows` — a Redis LIST, one JSON array per row, appended in batches
 *    as the cursor is drained. Paging is `LRANGE offset..offset+limit-1`, which is why row order
 *    is stable across pages (REST §7.1).
 *  - `<base>:meta` — the schema, totals, warnings, expiry, and (for policy-controlled
 *    results) retention metadata (`writtenAt`, `originalExpiresAt`, `profile`, `workspaceId`,
 *    `pipelineName`, `bodyHash`). A reusable fill's header also carries its `attemptId`, `fence`, `restoreEpoch`,
 *    `namespaceId`, `fillId`, `generations`, `formatVersion` and `published`, and never an execution id, caller or URL.
 *
 * ## First-write absolute expiry (R3, #1287)
 *
 * Expiry is anchored ONCE at first write (`writtenAt`), clamped by any policy binding deadline, and
 * applied identically to both `:rows` and `:meta` using `expireAt`. Slow writes consume lifetime,
 * finalization never extends expiry, and reads or retries never extend expiry.
 */
@Suppress("TooManyFunctions")
class RedisResultStore(
    private val redis: StringRedisTemplate,
    private val config: ResultConfig,
    /** D9's result-store instruments (F10); defaults to an in-memory registry for tests. */
    private val metrics: ExecutorMetrics = ExecutorMetrics.inMemory(),
    /** #1287 — injectable clock for deterministic first-write expiry and deadline checks. */
    private val clock: Clock = Clock.systemUTC(),
    /** #1287 — local retention policy for write-completion, read, and cleanup rechecks. */
    private val policy: ResultRetentionPolicy = ResultRetentionPolicy(config, clock),
    /** #1287 — atomic per-workspace Redis accounting and expiry index. */
    private val budgetTracker: ResultBudgetTracker = ResultBudgetTracker.NONE,
) : ResultStore {
    override suspend fun materialize(
        executionId: UUID,
        resultSet: ResultSet,
        sourceDialect: Dialect,
        ttlSeconds: Long,
        observer: OperationObserver,
    ): StoredResult = materialize(executionId, resultSet, sourceDialect, ttlSeconds, observer, retention = null)

    override suspend fun materialize(
        executionId: UUID,
        resultSet: ResultSet,
        sourceDialect: Dialect,
        ttlSeconds: Long,
        observer: OperationObserver,
        retention: ResolvedResultRetention?,
    ): StoredResult {
        val schema = ResultRowReader.schemaOf(resultSet.metaData, sourceDialect)
        val effectiveTtl = retention?.ttlSeconds ?: ttlSeconds
        return storeRows(
            WriteTarget.own(executionId, effectiveTtl, retention),
            schema,
            resultSetRows(resultSet, schema.columns),
            observer,
        )
    }

    override suspend fun materializeRows(
        executionId: UUID,
        schema: List<ColumnSchema>,
        rows: Sequence<List<Any?>>,
        ttlSeconds: Long,
        observer: OperationObserver,
    ): StoredResult = materializeRows(executionId, schema, rows, ttlSeconds, observer, retention = null)

    override suspend fun materializeRows(
        executionId: UUID,
        schema: List<ColumnSchema>,
        rows: Sequence<List<Any?>>,
        ttlSeconds: Long,
        observer: OperationObserver,
        retention: ResolvedResultRetention?,
    ): StoredResult {
        val effectiveTtl = retention?.ttlSeconds ?: ttlSeconds
        return storeRows(
            WriteTarget.own(executionId, effectiveTtl, retention),
            ResultSchema(schema, warnings = emptyList()),
            observedRows(rows, observer),
            observer,
        )
    }

    override suspend fun materializeFill(
        fill: ReusableFillWrite,
        resultSet: ResultSet,
        sourceDialect: Dialect,
        observer: OperationObserver,
    ): StoredResult {
        val schema = ResultRowReader.schemaOf(resultSet.metaData, sourceDialect)
        return storeRows(WriteTarget.fill(fill), schema, resultSetRows(resultSet, schema.columns), observer)
    }

    override suspend fun materializeFillRows(
        fill: ReusableFillWrite,
        schema: List<ColumnSchema>,
        rows: Sequence<List<Any?>>,
        observer: OperationObserver,
    ): StoredResult =
        storeRows(WriteTarget.fill(fill), ResultSchema(schema, warnings = emptyList()), observedRows(rows, observer), observer)

    private fun observedRows(
        rows: Sequence<List<Any?>>,
        observer: OperationObserver,
    ): Iterator<List<Any?>> {
        val pulled = rows.iterator()
        return iterator {
            while (true) {
                observer.phase(OperationPhase.FETCHING)
                if (!pulled.hasNext()) break
                val row = pulled.next()
                observer.fetched(1)
                yield(row)
            }
        }
    }

    /** One write: what it is, how long it lives, and — for a fill — the generations its header records. */
    private data class WriteTarget(
        val reference: ResultReference,
        val ttl: Duration,
        val retention: ResolvedResultRetention?,
        val generations: Map<String, Long>? = null,
        val manifest: FillManifest? = null,
    ) {
        val key: String get() = reference.locator

        companion object {
            fun own(
                executionId: UUID,
                ttlSeconds: Long,
                retention: ResolvedResultRetention?,
            ) = WriteTarget(ResultReference.ExecutionSpecific(executionId), Duration.ofSeconds(ttlSeconds), retention)

            fun fill(write: ReusableFillWrite) =
                WriteTarget(
                    write.reference,
                    Duration.ofSeconds(write.retention.ttlSeconds),
                    write.retention,
                    write.generations,
                    write.manifest,
                )
        }
    }

    private fun storeRows(
        target: WriteTarget,
        schema: ResultSchema,
        rows: Iterator<List<Any?>>,
        observer: OperationObserver,
    ): StoredResult {
        val key = target.key
        deleteRedisKeys(key)
        return try {
            val written = writePages(target, schema, rows, observer)
            observer.phase(OperationPhase.FINALIZING)
            val committed = finalizeMeta(target, schema, written)
            observer.committed()
            metrics.resultWritten(ExecutorMetrics.OUTCOME_STORED, committed.bytes)
            committed
        } catch (e: DataAccessException) {
            discardPartial(key)
            metrics.resultWritten(ExecutorMetrics.OUTCOME_STORAGE_UNAVAILABLE, 0)
            throw storageUnavailable(target, e)
        } catch (e: DatapipelinesException) {
            discardPartial(key)
            val outcome =
                when (e.code) {
                    PipelineErrorCodes.Result.TOO_LARGE -> ExecutorMetrics.OUTCOME_TOO_LARGE
                    PipelineErrorCodes.Result.POLICY_UNAVAILABLE -> ExecutorMetrics.OUTCOME_POLICY_UNAVAILABLE
                    PipelineErrorCodes.Result.EXPIRED -> ExecutorMetrics.OUTCOME_EXPIRED
                    else -> ExecutorMetrics.OUTCOME_STORAGE_UNAVAILABLE
                }
            metrics.resultWritten(outcome, 0)
            throw e
        }
    }

    override fun describe(
        reference: ResultReference,
        firstPageRows: Int?,
    ): StoredResultView? {
        val meta = readAndRecheckMeta(reference) ?: return null
        if (!hasExpectedLength(reference.locator, meta)) return null
        val inlineRows = firstPageRows?.let { config.effectiveLimit(it) } ?: config.pageSizeRows
        val rows = readRows(reference.locator, meta, 0, inlineRows.toLong()) ?: return null
        return viewOf(reference, meta, rows)
    }

    override fun verifyComplete(
        reference: ResultReference,
        firstPageRows: Int?,
    ): StoredResultView? {
        val key = reference.locator
        val meta = readAndRecheckMeta(reference) ?: return null
        if (!hasExpectedLength(key, meta)) return null
        val inlineRows = firstPageRows?.let { config.effectiveLimit(it) } ?: config.pageSizeRows
        val firstPage = ArrayList<List<Any?>>(minOf(inlineRows.toLong(), meta.totalRows).toInt())
        var offset = 0L
        while (offset < meta.totalRows) {
            val rows = readRows(key, meta, offset, PUSH_BATCH_ROWS.toLong()) ?: return null
            firstPage.addAll(rows.take(inlineRows - firstPage.size))
            offset += rows.size
        }
        return if (hasExpectedLength(key, meta)) viewOf(reference, meta, firstPage) else null
    }

    private fun viewOf(
        reference: ResultReference,
        meta: ResultMeta,
        firstPage: List<List<Any?>>,
    ): StoredResultView =
        StoredResultView(
            reference = reference,
            schema = meta.schema,
            firstPage = firstPage,
            totalRows = meta.totalRows,
            bytes = meta.bytes,
            expiresAt = meta.expiresAt,
            warnings = meta.warnings,
            ttlSeconds = reportedTtlSeconds(reference, meta),
            writtenAt = meta.writtenAt,
            fillId = meta.fillId,
            generations = meta.generations,
            manifest = meta.manifest(),
            published = meta.published == true,
            retained =
                ResultAttribution(
                    triggeredVia = "",
                    profile = meta.profile,
                    pipelineName = meta.pipelineName,
                    bodyHash = meta.bodyHash,
                    writtenAt = meta.writtenAt,
                ),
        )

    override fun page(
        reference: ResultReference,
        offset: Long,
        limit: Int,
    ): ResultPage? {
        val key = reference.locator
        val meta = readAndRecheckMeta(reference) ?: return null
        if (!hasExpectedLength(key, meta)) return null
        val effectiveLimit = config.effectiveLimit(limit)
        val effectiveOffset = offset.coerceAtLeast(0)
        val rows = readRows(key, meta, effectiveOffset, effectiveLimit.toLong()) ?: return null
        return ResultPage(
            schema = meta.schema,
            rows = rows,
            offset = effectiveOffset,
            limit = effectiveLimit,
            totalRows = meta.totalRows,
            expiresAt = meta.expiresAt,
        )
    }

    override fun discard(reference: ResultReference) {
        val key = reference.locator
        val existingMeta = runCatching { readMeta(key) }.getOrNull()
        deleteRedisKeys(key)
        if (existingMeta?.workspaceId != null) {
            runCatching { budgetTracker.release(existingMeta.workspaceId, reference.contentId) }
        }
    }

    override fun recheckPolicy(reference: ResultReference): Boolean = readAndRecheckMeta(reference) != null

    private fun deleteRedisKeys(key: String) {
        redis.delete(listOf(rowsKey(key), metaKey(key)))
    }

    /** Best-effort removal of partial keys. No release: the executor owns the reservation and its writer's lifetime. */
    private fun discardPartial(key: String) {
        runCatching { deleteRedisKeys(key) }
    }

    /** Deletes a result that must not be served, then releases its charge; only once the delete succeeded. */
    private fun removeStored(
        reference: ResultReference,
        workspaceId: UUID,
    ): ResultMeta? {
        deleteRedisKeys(reference.locator)
        runCatching { budgetTracker.release(workspaceId, reference.contentId) }
        return null
    }

    private data class WrittenPages(
        val key: String,
        val totalRows: Long,
        val bytes: Long,
        val writtenAt: Instant,
        val expiresAt: Instant,
        val warnings: List<TypeMappingWarning>,
    )

    private fun writePages(
        target: WriteTarget,
        schema: ResultSchema,
        rows: Iterator<List<Any?>>,
        observer: OperationObserver,
    ): WrittenPages {
        val key = target.key
        val batch = ArrayList<String>(PUSH_BATCH_ROWS)
        var rowCount = 0L
        var bytes = 0L
        var writtenAt: Instant? = null
        var expiresAt: Instant? = null
        var ttlApplied = false

        while (rows.hasNext()) {
            val encoded = ResultBytes.encodeRow(rows.next(), schema.columns)
            if (writtenAt == null) {
                writtenAt = clock.instant()
                expiresAt = computeExpiry(writtenAt, target)
                ensureBeforeDeadline(target, expiresAt)
            }
            if (bytes + encoded.length > config.maxSizeBytes) {
                throw tooLarge(bytes + encoded.length)
            }
            bytes += ResultBytes.utf8Length(encoded)
            if (bytes > config.maxSizeBytes) {
                throw tooLarge(bytes)
            }
            batch += encoded
            rowCount++
            if (batch.size >= PUSH_BATCH_ROWS) {
                val fixedExpiry = requireNotNull(expiresAt)
                ensureBeforeDeadline(target, fixedExpiry)
                observer.phase(OperationPhase.WRITING)
                redis.opsForList().rightPushAll(rowsKey(key), batch)
                if (!ttlApplied) {
                    val remaining = remainingDuration(fixedExpiry)
                    ttlApplied = redis.expire(rowsKey(key), remaining) == true
                }
                observer.written(batch.size.toLong())
                batch.clear()
            }
        }
        val finalWrittenAt = writtenAt ?: clock.instant()
        val finalExpiry = expiresAt ?: computeExpiry(finalWrittenAt, target)
        ensureBeforeDeadline(target, finalExpiry)
        if (batch.isNotEmpty()) {
            observer.phase(OperationPhase.WRITING)
            redis.opsForList().rightPushAll(rowsKey(key), batch)
            if (!ttlApplied) redis.expire(rowsKey(key), remainingDuration(finalExpiry))
            observer.written(batch.size.toLong())
        }
        return WrittenPages(key, rowCount, bytes, finalWrittenAt, finalExpiry, schema.warnings)
    }

    private fun finalizeMeta(
        target: WriteTarget,
        schema: ResultSchema,
        written: WrittenPages,
    ): StoredResult {
        val key = target.key
        val retention = target.retention
        val effectiveExpiry = resolveEffectiveExpiry(target, written)
        val remaining = Duration.between(clock.instant(), effectiveExpiry)
        if (remaining.isZero || remaining.isNegative) {
            throw deadlineCrossed(target)
        }
        val storedLifetimeSeconds = Duration.between(written.writtenAt, effectiveExpiry).seconds.coerceAtLeast(1L)
        val meta = buildResultMeta(target, schema, written, effectiveExpiry, storedLifetimeSeconds)
        redis.opsForValue().set(metaKey(key), ExecutorJson.write(meta), remaining)
        if (written.totalRows > 0) {
            redis.expire(rowsKey(key), remaining)
        }
        if (retention?.isPolicyControlled == true && retention.workspaceId != null) {
            budgetTracker.commit(retention.workspaceId, target.reference.contentId, written.bytes, effectiveExpiry)
        }
        return StoredResult(
            reference = target.reference,
            totalRows = written.totalRows,
            bytes = written.bytes,
            expiresAt = effectiveExpiry,
            warnings = schema.warnings,
            ttlSeconds = storedLifetimeSeconds,
        )
    }

    private fun resolveEffectiveExpiry(
        target: WriteTarget,
        written: WrittenPages,
    ): Instant {
        val retention = target.retention
        if (retention == null || !retention.isPolicyControlled) {
            ensureBeforeDeadline(target, written.expiresAt)
            return written.expiresAt
        }
        val profile = requireNotNull(retention.profile)
        val workspaceId = requireNotNull(retention.workspaceId)
        val pipelineName = requireNotNull(retention.pipelineName)
        return when (
            val recheck =
                policy.recheckStored(
                    profile = profile,
                    workspaceId = workspaceId,
                    pipelineName = pipelineName,
                    bodyHash = retention.bodyHash,
                    writtenAt = written.writtenAt,
                    storedExpiresAt = written.expiresAt,
                )
        ) {
            is StoredRetentionRecheck.Keep -> {
                recheck.expiresAt
            }

            is StoredRetentionRecheck.Tighten -> {
                if (written.totalRows > 0) redis.expire(rowsKey(target.key), remainingDuration(recheck.newExpiresAt))
                recheck.newExpiresAt
            }

            is StoredRetentionRecheck.Remove -> {
                metrics.resultPolicyRefused(recheck.reason)
                throw policy.policyUnavailable(
                    profile,
                    recheck.reason,
                    "Result retention policy became ineligible during materialization.",
                )
            }
        }
    }

    private fun buildResultMeta(
        target: WriteTarget,
        schema: ResultSchema,
        written: WrittenPages,
        effectiveExpiry: Instant,
        storedLifetimeSeconds: Long,
    ): ResultMeta {
        val retention = target.retention
        val fill = target.reference as? ResultReference.Reusable
        return ResultMeta(
            // Null on a fill: several executions may read it, and none of them may learn which one wrote it.
            executionId = (target.reference as? ResultReference.ExecutionSpecific)?.executionId,
            schema = schema.columns,
            totalRows = written.totalRows,
            bytes = written.bytes,
            expiresAt = effectiveExpiry,
            warnings = schema.warnings,
            writtenAt = written.writtenAt,
            originalExpiresAt = written.expiresAt,
            ttlSeconds = storedLifetimeSeconds,
            profile = retention?.profile,
            workspaceId = retention?.workspaceId,
            pipelineName = retention?.pipelineName,
            bodyHash = retention?.bodyHash,
            formatVersion = fill?.let { FILL_FORMAT_VERSION },
            attemptId = target.manifest?.attemptId,
            fillId = fill?.fillId,
            generations = target.generations,
            fence = target.manifest?.fence,
            restoreEpoch = target.manifest?.epoch,
            namespaceId = target.manifest?.namespaceId,
            published = fill?.let { false },
        )
    }

    private fun computeExpiry(
        writtenAt: Instant,
        target: WriteTarget,
    ): Instant {
        val candidate = writtenAt.plus(target.ttl)
        val deadline = target.retention?.deadline
        return if (deadline != null && deadline.isBefore(candidate)) deadline else candidate
    }

    private fun ensureBeforeDeadline(
        target: WriteTarget,
        expiresAt: Instant,
    ) {
        if (!expiresAt.isAfter(clock.instant())) {
            throw deadlineCrossed(target)
        }
    }

    private fun remainingDuration(expiresAt: Instant): Duration =
        Duration.between(clock.instant(), expiresAt).takeIf { !it.isZero && !it.isNegative } ?: Duration.ofMillis(1)

    private fun deadlineCrossed(target: WriteTarget): DatapipelinesException {
        val retention = target.retention
        val bindingDeadline = retention?.deadline
        return if (bindingDeadline != null && !bindingDeadline.isAfter(clock.instant())) {
            metrics.resultPolicyRefused(ResultPolicyReasons.DEADLINE)
            policy.policyUnavailable(
                retention.profile,
                ResultPolicyReasons.DEADLINE,
                "The local retention binding deadline elapsed during materialization.",
            )
        } else {
            DatapipelinesException(
                code = PipelineErrorCodes.Result.EXPIRED,
                message = "The result expiry deadline elapsed during materialization${target.forExecution()}.",
                details = target.executionDetails() + ("reason" to "deadline"),
            )
        }
    }

    @Suppress("ReturnCount")
    private fun readAndRecheckMeta(reference: ResultReference): ResultMeta? {
        val key = reference.locator
        val meta = readMeta(key) ?: return null
        val now = clock.instant()
        if (!meta.expiresAt.isAfter(now) || isPendingDiscard(reference, meta)) {
            discard(reference)
            return null
        }
        val profile = meta.profile ?: return meta
        val workspaceId = meta.workspaceId ?: return meta
        val pipelineName = meta.pipelineName ?: return meta
        val writtenAt = meta.writtenAt ?: meta.expiresAt
        return when (
            val recheck =
                policy.recheckStored(
                    profile = profile,
                    workspaceId = workspaceId,
                    pipelineName = pipelineName,
                    bodyHash = meta.bodyHash,
                    writtenAt = writtenAt,
                    storedExpiresAt = meta.expiresAt,
                    now = now,
                )
        ) {
            is StoredRetentionRecheck.Keep -> {
                meta
            }

            is StoredRetentionRecheck.Tighten -> {
                val narrowedLifetime = Duration.between(writtenAt, recheck.newExpiresAt).seconds.coerceAtLeast(1L)
                val updated = meta.copy(expiresAt = recheck.newExpiresAt, ttlSeconds = narrowedLifetime)
                val remaining = Duration.between(now, recheck.newExpiresAt)
                if (remaining.isZero || remaining.isNegative) {
                    return removeStored(reference, workspaceId)
                }
                redis.opsForValue().set(metaKey(key), ExecutorJson.write(updated), remaining)
                if (meta.totalRows > 0) {
                    redis.expire(rowsKey(key), remaining)
                }
                budgetTracker.updateExpiry(workspaceId, reference.contentId, recheck.newExpiresAt)
                updated
            }

            is StoredRetentionRecheck.Remove -> {
                removeStored(reference, workspaceId)
            }
        }
    }

    /** An undelivered result whose delete failed earlier: never served, and deleted once the store answers. */
    private fun isPendingDiscard(
        reference: ResultReference,
        meta: ResultMeta,
    ): Boolean = meta.workspaceId != null && budgetTracker.isPendingDiscard(meta.workspaceId, reference.contentId)

    private fun reportedTtlSeconds(
        reference: ResultReference,
        meta: ResultMeta,
    ): Long =
        when (reference) {
            is ResultReference.ExecutionSpecific -> storedTtlSeconds(meta)
            is ResultReference.Reusable -> meta.expiresAt.wholeSecondsFrom(clock.instant())
        }

    private fun storedTtlSeconds(meta: ResultMeta): Long {
        meta.ttlSeconds?.let { return it }
        meta.writtenAt?.let { return Duration.between(it, meta.expiresAt).seconds.coerceAtLeast(1L) }
        return Duration.between(clock.instant(), meta.expiresAt).seconds.coerceAtLeast(1L)
    }

    private fun resultSetRows(
        resultSet: ResultSet,
        columns: List<ColumnSchema>,
    ): Iterator<List<Any?>> =
        iterator {
            while (resultSet.next()) {
                yield(columns.mapIndexed { index, column -> ResultRowReader.readValue(resultSet, index + 1, column) })
            }
        }

    private fun readMeta(key: String): ResultMeta? {
        val raw = redis.opsForValue().get(metaKey(key)) ?: return null
        return try {
            ExecutorJson.mapper.readValue<ResultMeta>(raw)
        } catch (e: JacksonException) {
            throw corruptMeta(e)
        } catch (e: DateTimeParseException) {
            throw corruptMeta(e)
        }
    }

    private fun hasExpectedLength(
        key: String,
        meta: ResultMeta,
    ): Boolean {
        if (meta.totalRows > 0 && redis.hasKey(rowsKey(key)) != true) return false
        val actualTotal = redis.opsForList().size(rowsKey(key)) ?: 0L
        if (meta.totalRows > 0 && actualTotal == 0L) return false
        if (actualTotal != meta.totalRows) throw StoredRowIntegrity.incomplete()
        return true
    }

    private fun corruptMeta(cause: Throwable): DatapipelinesException {
        LOG.debug("Stored result header could not be read ({})", cause.javaClass.simpleName)
        return DatapipelinesException(
            code = PipelineErrorCodes.Result.STORAGE_UNAVAILABLE,
            message = "The stored result header could not be read; treat the result as unavailable.",
            details = mapOf("reason" to "content_unreadable"),
        )
    }

    private fun readRows(
        key: String,
        meta: ResultMeta,
        offset: Long,
        limit: Long,
    ): List<List<Any?>>? {
        val end = offset + (limit - 1).coerceAtMost(Long.MAX_VALUE - offset)
        val encoded = redis.opsForList().range(rowsKey(key), offset, end).orEmpty()
        val expected = (meta.totalRows - offset).coerceIn(0L, limit)
        if (expected > 0L && encoded.isEmpty()) return null
        if (encoded.size.toLong() != expected) throw StoredRowIntegrity.incomplete()
        return encoded.map { StoredRowIntegrity.decode(it, meta.schema) }
    }

    private fun tooLarge(bytes: Long) =
        DatapipelinesException(
            code = PipelineErrorCodes.Result.TOO_LARGE,
            message =
                "The caller result exceeded the ${config.maxSizeBytes}-byte cap (reached $bytes bytes) " +
                    "and was discarded. Write large datasets back with output.target 'datasource'.",
            details = mapOf("max_size_bytes" to config.maxSizeBytes, "bytes" to bytes),
        )

    private fun storageUnavailable(
        target: WriteTarget,
        cause: DataAccessException,
    ): DatapipelinesException {
        LOG.debug("Result storage did not confirm the write ({})", cause.javaClass.simpleName)
        return DatapipelinesException(
            code = PipelineErrorCodes.Result.STORAGE_UNAVAILABLE,
            message = "Result storage is unavailable; the caller result could not be stored.",
            details = target.executionDetails() + ("reason" to "storage_unavailable"),
        )
    }

    private fun WriteTarget.forExecution(): String =
        (reference as? ResultReference.ExecutionSpecific)?.let { " for execution ${it.executionId}" }.orEmpty()

    private fun WriteTarget.executionDetails(): Map<String, Any?> =
        (reference as? ResultReference.ExecutionSpecific)?.let { mapOf("execution_id" to it.executionId.toString()) }.orEmpty()

    private fun rowsKey(key: String) = "$key:rows"

    private fun metaKey(key: String) = "$key:meta"

    /**
     * The stored header. Deserialized by the Kotlin module — no `@JsonCreator` needed.
     * Policy metadata fields default to null so legacy stored results deserialize unchanged.
     *
     * The last eight are a fill's own and are left out where they are null: an earlier binary refuses a header with a
     * name it does not know and deletes its content as unreadable, so an execution's own header never carries one.
     */
    internal data class ResultMeta(
        /** The owning execution of execution-specific content; null on a reusable fill. */
        val executionId: UUID?,
        val schema: List<ColumnSchema>,
        val totalRows: Long,
        val bytes: Long,
        val expiresAt: Instant,
        val warnings: List<TypeMappingWarning> = emptyList(),
        val writtenAt: Instant? = null,
        val originalExpiresAt: Instant? = null,
        val ttlSeconds: Long? = null,
        val profile: ResultRetentionProfile? = null,
        val workspaceId: UUID? = null,
        val pipelineName: String? = null,
        val bodyHash: String? = null,
        @get:JsonInclude(JsonInclude.Include.NON_NULL)
        val formatVersion: Int? = null,
        @get:JsonInclude(JsonInclude.Include.NON_NULL)
        val attemptId: UUID? = null,
        @get:JsonInclude(JsonInclude.Include.NON_NULL)
        val fillId: UUID? = null,
        @get:JsonInclude(JsonInclude.Include.NON_NULL)
        val generations: Map<String, Long>? = null,
        @get:JsonInclude(JsonInclude.Include.NON_NULL)
        val fence: Long? = null,
        @get:JsonInclude(JsonInclude.Include.NON_NULL)
        val restoreEpoch: Long? = null,
        @get:JsonInclude(JsonInclude.Include.NON_NULL)
        val namespaceId: UUID? = null,
        /** False from the write until the one publication script changes it; the rest of a manifest never changes. */
        @get:JsonInclude(JsonInclude.Include.NON_NULL)
        val published: Boolean? = null,
    ) {
        /** The attempt this header names, or null unless it names one completely. */
        fun manifest(): FillManifest? {
            val attempt = attemptId ?: return null
            val namespace = namespaceId ?: return null
            return if (fence == null || restoreEpoch == null) null else FillManifest(attempt, fence, restoreEpoch, namespace)
        }
    }

    internal companion object {
        private val LOG = LoggerFactory.getLogger(RedisResultStore::class.java)

        /** The stored representation of a fill; part of its identity, so a reader never meets bytes it cannot read. */
        const val FILL_FORMAT_VERSION = 1
        internal const val PUSH_BATCH_ROWS = 500
    }
}

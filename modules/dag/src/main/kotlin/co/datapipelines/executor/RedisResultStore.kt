package co.datapipelines.executor

import co.datapipelines.datasources.ResultRowReader
import co.datapipelines.datasources.ResultSchema
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.ResultRetentionProfile
import co.datapipelines.typesystem.ColumnSchema
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.Dialect
import co.datapipelines.typesystem.TypeMappingWarning
import com.fasterxml.jackson.core.JacksonException
import com.fasterxml.jackson.module.kotlin.readValue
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
 * Two keys per execution, both carrying the same first-write absolute expiry:
 *  - `dp:result:{execution_id}:rows` — a Redis LIST, one JSON array per row, appended in batches
 *    as the cursor is drained. Paging is `LRANGE offset..offset+limit-1`, which is why row order
 *    is stable across pages (REST §7.1).
 *  - `dp:result:{execution_id}:meta` — the schema, totals, warnings, expiry, and (for policy-controlled
 *    results) retention metadata (`writtenAt`, `originalExpiresAt`, `profile`, `workspaceId`,
 *    `pipelineName`, `bodyHash`).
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
            executionId,
            schema,
            resultSetRows(resultSet, schema.columns),
            Duration.ofSeconds(effectiveTtl),
            observer,
            retention,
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
        val pulled = rows.iterator()
        val counted =
            iterator {
                while (true) {
                    observer.phase(OperationPhase.FETCHING)
                    if (!pulled.hasNext()) break
                    val row = pulled.next()
                    observer.fetched(1)
                    yield(row)
                }
            }
        val effectiveTtl = retention?.ttlSeconds ?: ttlSeconds
        return storeRows(
            executionId,
            ResultSchema(schema, warnings = emptyList()),
            counted,
            Duration.ofSeconds(effectiveTtl),
            observer,
            retention,
        )
    }

    private fun storeRows(
        executionId: UUID,
        schema: ResultSchema,
        rows: Iterator<List<Any?>>,
        ttl: Duration,
        observer: OperationObserver,
        retention: ResolvedResultRetention?,
    ): StoredResult {
        val key = baseKey(executionId)
        deleteRedisKeys(key)
        return try {
            val written = writePages(key, executionId, schema, rows, ttl, observer, retention)
            observer.phase(OperationPhase.FINALIZING)
            val committed = finalizeMeta(key, executionId, schema, written, retention)
            observer.committed()
            metrics.resultWritten(ExecutorMetrics.OUTCOME_STORED, committed.bytes)
            committed
        } catch (e: DataAccessException) {
            discardPartial(key)
            metrics.resultWritten(ExecutorMetrics.OUTCOME_STORAGE_UNAVAILABLE, 0)
            throw storageUnavailable(executionId, e)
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

    override fun keyFor(executionId: UUID): String = baseKey(executionId)

    @Suppress("ReturnCount")
    override fun describe(
        key: String,
        firstPageRows: Int?,
    ): StoredResultView? {
        requireResultKey(key)
        val meta = readAndRecheckMeta(key) ?: return null
        if (rowsLost(key, meta)) return null
        val inlineRows = firstPageRows?.let { config.effectiveLimit(it) } ?: config.pageSizeRows
        val firstPage = readRows(key, 0, inlineRows.toLong())
        if (rowsShort(meta, 0, inlineRows.toLong(), firstPage)) return null
        return StoredResultView(
            key = key,
            executionId = meta.executionId,
            schema = meta.schema,
            firstPage = firstPage,
            totalRows = meta.totalRows,
            bytes = meta.bytes,
            expiresAt = meta.expiresAt,
            warnings = meta.warnings,
            ttlSeconds = storedTtlSeconds(meta),
        )
    }

    @Suppress("ReturnCount")
    override fun page(
        key: String,
        offset: Long,
        limit: Int,
    ): ResultPage? {
        requireResultKey(key)
        val meta = readAndRecheckMeta(key) ?: return null
        if (rowsLost(key, meta)) return null
        val effectiveLimit = config.effectiveLimit(limit)
        val effectiveOffset = offset.coerceAtLeast(0)
        val rows = readRows(key, effectiveOffset, effectiveLimit.toLong())
        if (rowsShort(meta, effectiveOffset, effectiveLimit.toLong(), rows)) return null
        return ResultPage(
            executionId = meta.executionId,
            schema = meta.schema,
            rows = rows,
            offset = effectiveOffset,
            limit = effectiveLimit,
            totalRows = meta.totalRows,
            expiresAt = meta.expiresAt,
        )
    }

    override fun discard(key: String) {
        requireResultKey(key)
        val existingMeta = runCatching { readMeta(key) }.getOrNull()
        deleteRedisKeys(key)
        if (existingMeta?.workspaceId != null) {
            runCatching { budgetTracker.release(existingMeta.workspaceId, existingMeta.executionId) }
        }
    }

    override fun recheckPolicy(key: String): Boolean {
        requireResultKey(key)
        return readAndRecheckMeta(key) != null
    }

    private fun deleteRedisKeys(key: String) {
        redis.delete(listOf(rowsKey(key), metaKey(key)))
    }

    /** Best-effort removal of partial keys. No release: the executor owns the reservation and its writer's lifetime. */
    private fun discardPartial(key: String) {
        runCatching { deleteRedisKeys(key) }
    }

    /** Deletes a result that must not be served, then releases its charge; only once the delete succeeded. */
    private fun removeStored(
        key: String,
        workspaceId: UUID,
        executionId: UUID,
    ): ResultMeta? {
        deleteRedisKeys(key)
        runCatching { budgetTracker.release(workspaceId, executionId) }
        return null
    }

    private fun requireResultKey(key: String) {
        val suffix = key.removePrefix(KEY_PREFIX)
        require(suffix.length != key.length && runCatching { UUID.fromString(suffix) }.isSuccess) {
            "not a result key: expected '$KEY_PREFIX{uuid}'"
        }
    }

    private data class WrittenPages(
        val key: String,
        val totalRows: Long,
        val bytes: Long,
        val writtenAt: Instant,
        val expiresAt: Instant,
        val warnings: List<TypeMappingWarning>,
    )

    @Suppress("LongParameterList")
    private fun writePages(
        key: String,
        executionId: UUID,
        schema: ResultSchema,
        rows: Iterator<List<Any?>>,
        ttl: Duration,
        observer: OperationObserver,
        retention: ResolvedResultRetention?,
    ): WrittenPages {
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
                expiresAt = computeExpiry(writtenAt, ttl, retention)
                ensureBeforeDeadline(executionId, expiresAt, retention)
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
                ensureBeforeDeadline(executionId, fixedExpiry, retention)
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
        val finalExpiry = expiresAt ?: computeExpiry(finalWrittenAt, ttl, retention)
        ensureBeforeDeadline(executionId, finalExpiry, retention)
        if (batch.isNotEmpty()) {
            observer.phase(OperationPhase.WRITING)
            redis.opsForList().rightPushAll(rowsKey(key), batch)
            if (!ttlApplied) redis.expire(rowsKey(key), remainingDuration(finalExpiry))
            observer.written(batch.size.toLong())
        }
        return WrittenPages(key, rowCount, bytes, finalWrittenAt, finalExpiry, schema.warnings)
    }

    private fun finalizeMeta(
        key: String,
        executionId: UUID,
        schema: ResultSchema,
        written: WrittenPages,
        retention: ResolvedResultRetention?,
    ): StoredResult {
        val effectiveExpiry = resolveEffectiveExpiry(key, executionId, written, retention)
        val remaining = Duration.between(clock.instant(), effectiveExpiry)
        if (remaining.isZero || remaining.isNegative) {
            throw deadlineCrossed(executionId, retention)
        }
        val storedLifetimeSeconds = Duration.between(written.writtenAt, effectiveExpiry).seconds.coerceAtLeast(1L)
        val meta = buildResultMeta(executionId, schema, written, effectiveExpiry, storedLifetimeSeconds, retention)
        redis.opsForValue().set(metaKey(key), ExecutorJson.write(meta), remaining)
        if (written.totalRows > 0) {
            redis.expire(rowsKey(key), remaining)
        }
        if (retention?.isPolicyControlled == true && retention.workspaceId != null) {
            budgetTracker.commit(retention.workspaceId, executionId, written.bytes, effectiveExpiry)
        }
        return StoredResult(
            key = key,
            totalRows = written.totalRows,
            bytes = written.bytes,
            expiresAt = effectiveExpiry,
            warnings = schema.warnings,
            ttlSeconds = storedLifetimeSeconds,
        )
    }

    private fun resolveEffectiveExpiry(
        key: String,
        executionId: UUID,
        written: WrittenPages,
        retention: ResolvedResultRetention?,
    ): Instant {
        if (retention == null || !retention.isPolicyControlled) {
            ensureBeforeDeadline(executionId, written.expiresAt, retention)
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
                if (written.totalRows > 0) redis.expire(rowsKey(key), remainingDuration(recheck.newExpiresAt))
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
        executionId: UUID,
        schema: ResultSchema,
        written: WrittenPages,
        effectiveExpiry: Instant,
        storedLifetimeSeconds: Long,
        retention: ResolvedResultRetention?,
    ): ResultMeta =
        ResultMeta(
            executionId = executionId,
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
        )

    private fun computeExpiry(
        writtenAt: Instant,
        ttl: Duration,
        retention: ResolvedResultRetention?,
    ): Instant {
        val candidate = writtenAt.plus(ttl)
        val deadline = retention?.deadline
        return if (deadline != null && deadline.isBefore(candidate)) deadline else candidate
    }

    private fun ensureBeforeDeadline(
        executionId: UUID,
        expiresAt: Instant,
        retention: ResolvedResultRetention?,
    ) {
        if (!expiresAt.isAfter(clock.instant())) {
            throw deadlineCrossed(executionId, retention)
        }
    }

    private fun remainingDuration(expiresAt: Instant): Duration =
        Duration.between(clock.instant(), expiresAt).takeIf { !it.isZero && !it.isNegative } ?: Duration.ofMillis(1)

    private fun deadlineCrossed(
        executionId: UUID,
        retention: ResolvedResultRetention?,
    ): DatapipelinesException {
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
                message = "The result expiry deadline elapsed during materialization for execution $executionId.",
                details = mapOf("execution_id" to executionId.toString(), "reason" to "deadline"),
            )
        }
    }

    @Suppress("ReturnCount")
    private fun readAndRecheckMeta(key: String): ResultMeta? {
        val meta = readMeta(key) ?: return null
        val now = clock.instant()
        if (!meta.expiresAt.isAfter(now)) {
            discard(key)
            return null
        }
        // An undelivered result whose delete failed earlier: never served, and deleted now that the store answers.
        if (meta.workspaceId != null && budgetTracker.isPendingDiscard(meta.workspaceId, meta.executionId)) {
            return removeStored(key, meta.workspaceId, meta.executionId)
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
                    return removeStored(key, workspaceId, meta.executionId)
                }
                redis.opsForValue().set(metaKey(key), ExecutorJson.write(updated), remaining)
                if (meta.totalRows > 0) {
                    redis.expire(rowsKey(key), remaining)
                }
                budgetTracker.updateExpiry(workspaceId, meta.executionId, recheck.newExpiresAt)
                updated
            }

            is StoredRetentionRecheck.Remove -> {
                removeStored(key, workspaceId, meta.executionId)
            }
        }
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
            throw corruptMeta(key, e)
        } catch (e: DateTimeParseException) {
            throw corruptMeta(key, e)
        }
    }

    private fun rowsLost(
        key: String,
        meta: ResultMeta,
    ): Boolean = meta.totalRows > 0 && redis.hasKey(rowsKey(key)) != true

    private fun rowsShort(
        meta: ResultMeta,
        offset: Long,
        limit: Long,
        read: List<List<Any?>>,
    ): Boolean = read.size.toLong() < (meta.totalRows - offset).coerceIn(0, limit)

    private fun corruptMeta(
        key: String,
        cause: Throwable,
    ) = DatapipelinesException(
        code = PipelineErrorCodes.Result.STORAGE_UNAVAILABLE,
        message = "The stored result header for '$key' could not be read; treat the result as unavailable.",
        details = mapOf("key" to key),
        cause = cause,
    )

    private fun readRows(
        key: String,
        offset: Long,
        limit: Long,
    ): List<List<Any?>> =
        redis
            .opsForList()
            .range(rowsKey(key), offset, offset + limit - 1)
            .orEmpty()
            .map { ExecutorJson.mapper.readValue<List<Any?>>(it) }

    private fun tooLarge(bytes: Long) =
        DatapipelinesException(
            code = PipelineErrorCodes.Result.TOO_LARGE,
            message =
                "The caller result exceeded the ${config.maxSizeBytes}-byte cap (reached $bytes bytes) " +
                    "and was discarded. Write large datasets back with output.target 'datasource'.",
            details = mapOf("max_size_bytes" to config.maxSizeBytes, "bytes" to bytes),
        )

    private fun storageUnavailable(
        executionId: UUID,
        cause: DataAccessException,
    ) = DatapipelinesException(
        code = PipelineErrorCodes.Result.STORAGE_UNAVAILABLE,
        message = "The result store rejected the caller result for execution $executionId: ${cause.message}",
        details = mapOf("execution_id" to executionId.toString()),
        cause = cause,
    )

    private fun baseKey(executionId: UUID) = "$KEY_PREFIX$executionId"

    private fun rowsKey(key: String) = "$key:rows"

    private fun metaKey(key: String) = "$key:meta"

    /**
     * The stored header. Deserialized by the Kotlin module — no `@JsonCreator` needed.
     * Policy metadata fields default to null so legacy stored results deserialize unchanged.
     */
    internal data class ResultMeta(
        val executionId: UUID,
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
    )

    internal companion object {
        const val KEY_PREFIX = "dp:result:"
        internal const val PUSH_BATCH_ROWS = 500
    }
}

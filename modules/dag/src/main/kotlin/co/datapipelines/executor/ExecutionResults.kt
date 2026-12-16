package co.datapipelines.executor

import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import org.springframework.dao.DataAccessException
import org.springframework.transaction.TransactionException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Reads one execution's caller result (#1288): the single door every surface goes through — cursor, export, metadata,
 * screen, MCP tool and published path.
 *
 * ## The order, on every read
 * 1. **Locate** ([ResultBindings]). Only an execution admitted before references existed is read by its own UUID.
 * 2. **Authorize** against the pins the run was started under, before the store is asked anything. A denial is the
 *    family's not-found answer, so it says nothing about whether the content is still there.
 * 3. **Expiry**, from the binding: an authorized read of expired content returns null (`410 result.expired`).
 * 4. **Proof** (#1289), for a reusable fill, immediately before the bytes are read and again before they are handed
 *    over: the metadata primary must still name this exact fill a success of the current restore epoch and no removal.
 *    Removed or of an earlier epoch reads as expired; a primary that cannot say is `503`, reason `authority_unavailable`.
 * 5. **Read.** Content that should still be alive and is missing, short or unreadable is `503
 *    result.storage_unavailable`, never an expiry and never a shorter result.
 */
class ExecutionResults(
    private val store: ResultStore,
    private val bindings: ResultBindings,
    private val policy: ResultRetentionPolicy,
    private val sharing: ResultSharingProvider = ResultSharingProvider.NONE,
    private val metrics: ExecutorMetrics = ExecutorMetrics.inMemory(),
    private val clock: Clock = Clock.systemUTC(),
    private val originAuthorizer: ResultOriginAuthorizer = ResultOriginAuthorizer.ALLOW_ALL,
    /** #1289 — the primary's word on reusable content, asked before and after every read of it. */
    private val fills: ReusableFillAuthority = ReusableFillAuthority.NONE,
) {
    /** The stored result's header and first page, or null when it expired (or the run stored none). */
    fun describe(
        executionId: UUID,
        reader: ResultReader,
        firstPageRows: Int? = null,
    ): StoredResultView? = read(executionId, reader) { store.describe(it, firstPageRows) }

    /** One page of the stored result, or null when it expired. */
    fun page(
        executionId: UUID,
        reader: ResultReader,
        offset: Long,
        limit: Int,
    ): ResultPage? = read(executionId, reader) { store.page(it, offset, limit) }

    /** Authorizes the reader and verifies the entire stored dataset in bounded chunks. */
    fun verifyComplete(
        executionId: UUID,
        reader: ResultReader,
    ): StoredResultView? = read(executionId, reader) { store.verifyComplete(it) }

    /** Throws the not-found refusal unless [reader] may have [executionId]'s result; probes no storage. */
    fun requireAuthorized(
        executionId: UUID,
        reader: ResultReader,
    ) {
        if (!isAllowed(locate(executionId), reader)) refuse(executionId)
    }

    /** Applies the current result policy to metadata even when content is unavailable. */
    fun isAuthorized(
        record: ExecutionRecord,
        reader: ResultReader,
    ): Boolean {
        val pins = record.resultAccess
        return when {
            pins != null -> decide(record.executionId, pins, reader)
            record.resultReferenceRequired -> isAllowed(locate(record.executionId), reader)
            else -> true
        }
    }

    /**
     * Reads visible records after [offset] up to [limit], using a single query at any offset when no sharing policy is
     * active (the shipped application) and a fixed-batch bounded scan when policy-governed rows may be refused.
     * The fetcher applies the surface's existing SQL visibility predicate.
     */
    fun authorizedPage(
        reader: ResultReader,
        offset: Int,
        limit: Int,
        fetch: (limit: Int, offset: Int) -> List<ExecutionRecord>,
    ): List<ExecutionRecord> {
        if (sharing === ResultSharingProvider.NONE && reader.channel != ResultReader.ENDPOINT) {
            val direct = fetch(limit, offset)
            if (direct.all { isAuthorized(it, reader) }) return direct
            if (offset == 0 && direct.size < limit) return direct.filter { isAuthorized(it, reader) }
        }
        return scanAuthorizedPage(reader, offset, limit, fetch)
    }

    private fun scanAuthorizedPage(
        reader: ResultReader,
        offset: Int,
        limit: Int,
        fetch: (limit: Int, offset: Int) -> List<ExecutionRecord>,
    ): List<ExecutionRecord> {
        val batchSize = maxOf(AUTHORIZED_SCAN_BATCH, limit)
        var scanned = 0
        var remainingOffset = offset
        var batches = 0
        val page = ArrayList<ExecutionRecord>(limit)
        while (page.size < limit && batches < MAX_AUTHORIZED_SCAN_BATCHES) {
            batches++
            val batch = fetch(batchSize, scanned)
            val visible = batch.filter { isAuthorized(it, reader) }
            val skipped = minOf(remainingOffset, visible.size)
            page.addAll(visible.drop(skipped).take(limit - page.size))
            remainingOffset -= skipped
            if (batch.size < batchSize) break
            scanned += batch.size
        }
        return page
    }

    private fun <T : Any> read(
        executionId: UUID,
        reader: ResultReader,
        probe: (ResultReference) -> T?,
    ): T? =
        when (val location = locate(executionId)) {
            is ResultLocation.Legacy -> {
                probeStore(executionId) { probe(location.reference) }
            }

            ResultLocation.Unbound -> {
                expired()
            }

            is ResultLocation.Admitted -> {
                if (!isAllowed(location, reader)) refuse(executionId)
                expired()
            }

            is ResultLocation.Bound -> {
                if (!isAllowed(location, reader)) refuse(executionId)
                readBound(location.binding, probe)
            }
        }?.also { metrics.resultPageRead() }

    /** A primary that does not answer proves nothing about the reader or the content: nothing is released. */
    private fun locate(executionId: UUID): ResultLocation =
        try {
            bindings.locate(executionId)
        } catch (_: DataAccessException) {
            throw unproven(executionId)
        }

    private fun <T : Any> readBound(
        binding: ExecutionResultBinding,
        probe: (ResultReference) -> T?,
    ): T? {
        if (endedEarly(binding) || withdrawn(binding)) return expired()
        val content = probeStore(binding.executionId) { probe(binding.reference) }
        // Asked again after the read: a removal committed meanwhile must not be answered with the bytes it removed.
        if (withdrawn(binding)) return expired()
        return content ?: if (endedEarly(binding)) expired() else throw unreadable(binding.executionId)
    }

    private fun withdrawn(binding: ExecutionResultBinding): Boolean {
        val fill = binding.reference as? ResultReference.Reusable ?: return false
        val authority =
            try {
                fills.of(fill)
            } catch (_: DataAccessException) {
                FillAuthority.UNPROVEN
            } catch (_: TransactionException) {
                FillAuthority.UNPROVEN
            }
        if (authority == FillAuthority.UNPROVEN) throw unproven(binding.executionId)
        return authority == FillAuthority.GONE
    }

    private fun <T : Any> probeStore(
        executionId: UUID,
        probe: () -> T?,
    ): T? =
        try {
            probe()
        } catch (_: DataAccessException) {
            throw unreadable(executionId)
        } catch (e: DatapipelinesException) {
            throw if (e.code == PipelineErrorCodes.Result.STORAGE_UNAVAILABLE) unreadable(executionId) else e
        }

    /** Gone for a reason the server chose: the last moment of its life, or a retention policy narrowed since. */
    private fun endedEarly(binding: ExecutionResultBinding): Boolean {
        val now = clock.instant()
        if (!binding.expiresAt.isAfter(now)) return true
        val kept = binding.attribution
        val profile = kept.profile ?: return false
        val retention =
            policy.recheckStored(
                profile = profile,
                workspaceId = binding.pins.workspaceId,
                pipelineName = kept.pipelineName.orEmpty(),
                bodyHash = kept.bodyHash,
                writtenAt = kept.writtenAt ?: binding.expiresAt,
                storedExpiresAt = binding.expiresAt,
                now = now,
            )
        return when (retention) {
            is StoredRetentionRecheck.Remove -> true
            is StoredRetentionRecheck.Tighten -> !retention.newExpiresAt.isAfter(now)
            is StoredRetentionRecheck.Keep -> false
        }
    }

    private fun isAllowed(
        location: ResultLocation,
        reader: ResultReader,
    ): Boolean =
        when (location) {
            is ResultLocation.Legacy -> true
            ResultLocation.Unbound -> false
            is ResultLocation.Admitted -> decide(location.executionId, location.pins, reader)
            is ResultLocation.Bound -> decide(location.binding.executionId, location.binding.pins, reader, location.binding)
        }

    private fun decide(
        executionId: UUID,
        pins: ResultAccessPins,
        reader: ResultReader,
        binding: ExecutionResultBinding? = null,
    ): Boolean = ResultAccess.decide(executionId, pins, reader, sharing, originAuthorizer, binding) == ResultAccessDecision.ALLOWED

    private fun refuse(executionId: UUID): Nothing {
        metrics.resultReuse(ExecutorMetrics.REUSE_DENIED)
        throw DatapipelinesException(
            code = PipelineErrorCodes.Result.EXECUTION_NOT_FOUND,
            message = "Execution '$executionId' not found.",
            details = mapOf("execution_id" to executionId.toString()),
        )
    }

    private fun <T> expired(): T? {
        metrics.resultExpiredRead()
        return null
    }

    private fun unreadable(executionId: UUID) = ResultFailureSanitizer.unavailable(executionId, "content_unreadable")

    private fun unproven(executionId: UUID) = ResultFailureSanitizer.unavailable(executionId, "authority_unavailable")

    internal companion object {
        internal const val AUTHORIZED_SCAN_BATCH = 250
        internal const val MAX_AUTHORIZED_SCAN_BATCHES = 20
    }
}

/** The one access rule for a bound result, shared by the executor (before it binds) and [ExecutionResults]. */
internal object ResultAccess {
    fun decide(
        executionId: UUID,
        pins: ResultAccessPins,
        reader: ResultReader,
        sharing: ResultSharingProvider,
        originAuthorizer: ResultOriginAuthorizer,
        binding: ExecutionResultBinding? = null,
    ): ResultAccessDecision {
        val ownRoute = reader.channel != ResultReader.ENDPOINT || reader.route?.matches(pins) == true
        return when {
            pins.workspaceId != reader.workspaceId || !ownRoute -> ResultAccessDecision.DENIED
            originAuthorizer.authorize(pins, reader) != ResultAccessDecision.ALLOWED -> ResultAccessDecision.DENIED
            binding?.reference is ResultReference.Reusable -> sharing.authorize(binding, reader)
            pins.policyGranted -> sharing.authorize(executionId, pins, reader)
            else -> ResultAccessDecision.ALLOWED
        }
    }

    /** The reader a run itself is when its result is bound: its caller, on the channel it was started by. */
    fun binderOf(
        pins: ResultAccessPins,
        request: ExecuteRequest,
    ) = binderOf(pins, request.triggeredVia.name.lowercase(), request.workspaceId)

    /** [binderOf] from the recorded pins alone, for an instance that does not run the execution (#1289). */
    fun binderOf(pins: ResultAccessPins): ResultReader {
        val channel = if (pins.audience == ResultAudience.ENDPOINT) ResultReader.ENDPOINT else pins.method.lowercase()
        return binderOf(pins, channel, pins.workspaceId)
    }

    private fun binderOf(
        pins: ResultAccessPins,
        channel: String,
        workspaceId: UUID,
    ) = ResultReader(
        principalId = pins.callerId,
        workspaceId = workspaceId,
        channel = channel,
        route =
            if (channel == ResultReader.ENDPOINT) ResultRouteClaim(pins.normalizedRoute, pins.method, pins.operationId) else null,
    )
}

/** The whole seconds left before [this], never negative: what a reader is told on a hit or a retry. */
internal fun Instant.wholeSecondsFrom(now: Instant): Long = Duration.between(now, this).seconds.coerceAtLeast(0L)

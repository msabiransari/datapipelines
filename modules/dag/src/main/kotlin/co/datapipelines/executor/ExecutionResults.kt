package co.datapipelines.executor

import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import org.springframework.dao.DataAccessException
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
 * 4. **Read.** Content that should still be alive and is missing, short or unreadable is `503
 *    result.storage_unavailable`, never an expiry and never a shorter result.
 */
class ExecutionResults(
    private val store: ResultStore,
    private val bindings: ResultBindings,
    private val policy: ResultRetentionPolicy,
    private val sharing: ResultSharingProvider = ResultSharingProvider.NONE,
    private val metrics: ExecutorMetrics = ExecutorMetrics.inMemory(),
    private val clock: Clock = Clock.systemUTC(),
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

    /** Throws the not-found refusal unless [reader] may have [executionId]'s result; probes no storage. */
    fun requireAuthorized(
        executionId: UUID,
        reader: ResultReader,
    ) {
        val location = bindings.locate(executionId)
        if (location is ResultLocation.Bound) requireAllowed(location.binding, reader)
    }

    private fun <T : Any> read(
        executionId: UUID,
        reader: ResultReader,
        probe: (ResultReference) -> T?,
    ): T? =
        when (val location = bindings.locate(executionId)) {
            is ResultLocation.Legacy -> {
                probe(location.reference)
            }

            ResultLocation.Unbound -> {
                expired()
            }

            is ResultLocation.Bound -> {
                requireAllowed(location.binding, reader)
                readBound(location.binding, probe)
            }
        }?.also { metrics.resultPageRead() }

    private fun <T : Any> readBound(
        binding: ExecutionResultBinding,
        probe: (ResultReference) -> T?,
    ): T? {
        if (!binding.expiresAt.isAfter(clock.instant())) return expired()
        val found = probeStore(binding, probe)
        if (found == null && !endedEarly(binding)) throw unreadable(binding, cause = null)
        return found ?: expired()
    }

    /** What the store holds for [binding]. The store names the key it could not read; a shared locator never reaches a client. */
    private fun <T : Any> probeStore(
        binding: ExecutionResultBinding,
        probe: (ResultReference) -> T?,
    ): T? =
        try {
            probe(binding.reference)
        } catch (e: DataAccessException) {
            throw unreadable(binding, e)
        } catch (e: DatapipelinesException) {
            throw if (e.code == PipelineErrorCodes.Result.STORAGE_UNAVAILABLE) unreadable(binding, e) else e
        }

    /** Gone for a reason the server chose: the last moment of its life, or a retention policy narrowed since. */
    private fun endedEarly(binding: ExecutionResultBinding): Boolean {
        val now = clock.instant()
        if (Duration.between(now, binding.expiresAt) < EXPIRY_GRACE) return true
        val kept = binding.attribution
        val profile = kept.profile ?: return false
        return policy.recheckStored(
            profile = profile,
            workspaceId = binding.pins.workspaceId,
            pipelineName = kept.pipelineName.orEmpty(),
            bodyHash = kept.bodyHash,
            writtenAt = kept.writtenAt ?: binding.expiresAt,
            storedExpiresAt = binding.expiresAt,
            now = now,
        ) is StoredRetentionRecheck.Remove
    }

    private fun requireAllowed(
        binding: ExecutionResultBinding,
        reader: ResultReader,
    ) {
        if (ResultAccess.decide(binding, reader, sharing) == ResultAccessDecision.ALLOWED) return
        metrics.resultReuse(ExecutorMetrics.REUSE_DENIED)
        throw DatapipelinesException(
            code = PipelineErrorCodes.Result.EXECUTION_NOT_FOUND,
            message = "Execution '${binding.executionId}' not found.",
            details = mapOf("execution_id" to binding.executionId.toString()),
        )
    }

    private fun <T> expired(): T? {
        metrics.resultExpiredRead()
        return null
    }

    private fun unreadable(
        binding: ExecutionResultBinding,
        cause: Throwable?,
    ) = DatapipelinesException(
        code = PipelineErrorCodes.Result.STORAGE_UNAVAILABLE,
        message = "The stored result of execution ${binding.executionId} could not be read completely.",
        details = mapOf("execution_id" to binding.executionId.toString(), "reason" to "content_unreadable"),
        cause = cause,
    )

    private companion object {
        /** Redis drops a key at its own clock: content missing this close to its expiry is expired, not lost. */
        val EXPIRY_GRACE: Duration = Duration.ofSeconds(1)
    }
}

/** The one access rule for a bound result, shared by the executor (before it binds) and [ExecutionResults]. */
internal object ResultAccess {
    fun decide(
        binding: ExecutionResultBinding,
        reader: ResultReader,
        sharing: ResultSharingProvider,
    ): ResultAccessDecision {
        val pins = binding.pins
        val ownRoute = reader.route?.let { pins.audience == ResultAudience.ENDPOINT && it.covers(pins.normalizedRoute) } ?: true
        return when {
            pins.workspaceId != reader.workspaceId || !ownRoute -> ResultAccessDecision.DENIED
            binding.reference is ResultReference.Reusable -> sharing.authorize(binding, reader)
            else -> ResultAccessDecision.ALLOWED
        }
    }

    /** The reader a run itself is when its result is bound: its caller, on the channel it was started by. */
    fun binderOf(
        pins: ResultAccessPins,
        request: ExecuteRequest,
    ) = ResultReader(
        principalId = pins.callerId,
        workspaceId = request.workspaceId,
        channel = request.triggeredVia.name.lowercase(),
    )
}

/** The whole seconds left before [this], never negative: what a reader is told on a hit or a retry. */
internal fun Instant.wholeSecondsFrom(now: Instant): Long = Duration.between(now, this).seconds.coerceAtLeast(0L)

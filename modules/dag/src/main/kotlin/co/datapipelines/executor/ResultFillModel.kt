package co.datapipelines.executor

import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import kotlinx.coroutines.TimeoutCancellationException
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

/** Whether reusable content may be served under the recorded restore epoch (#1289). */
enum class RestoreMode { READY, QUARANTINED }

/**
 * Which installation, restore epoch and cache namespace the metadata primary speaks for (`result_restore_state`).
 *
 * [installationId] and [epoch] are part of every result's identity; [namespaceId] is not, and is compared on its own
 * with the Redis marker, the attempt and the stored manifest.
 */
data class ResultRestoreState(
    val installationId: UUID,
    val epoch: Long,
    val namespaceId: UUID,
    val mode: RestoreMode,
) {
    /** The value of the Redis marker that belongs to this state. */
    val marker: String get() = "$installationId|$epoch|$namespaceId"

    companion object {
        /** The epoch a [marker] names, or null when it is not one this build wrote. */
        fun epochOf(marker: String?): Long? =
            marker
                ?.split('|')
                ?.takeIf { it.size == MARKER_PARTS }
                ?.get(1)
                ?.toLongOrNull()

        private const val MARKER_PARTS = 3
    }
}

/** The life of one computation. The last three never change again. */
enum class FillAttemptState {
    PRODUCING,

    /** Its exact fill and expiry are committed; whether Redis shows it is settled by that fill's own manifest. */
    PUBLISHING,
    SUCCEEDED,
    FAILED,
    SUPERSEDED,
    ;

    val active: Boolean get() = this == PRODUCING || this == PUBLISHING
}

enum class ResultWaiterState { WAITING, BOUND, FAILED, CANCELLED }

/**
 * Why a computation ended without a usable result: a catalogued code and, for `result.storage_unavailable`, its
 * reason. It is everything another execution is ever told about the run that failed.
 */
data class ResultFailure(
    val code: String,
    val reason: String? = null,
) {
    /** The database form, `code` or `code:reason`. */
    val stored: String get() = if (reason == null) code else "$code:$reason"

    fun exception(executionId: UUID): DatapipelinesException =
        if (code == PipelineErrorCodes.Result.STORAGE_UNAVAILABLE) {
            ResultFailureSanitizer.unavailable(executionId, reason ?: "storage_unavailable")
        } else {
            DatapipelinesException(
                code = code,
                message = "The computation this execution was waiting for failed ($code).",
                details = mapOf("execution_id" to executionId.toString()),
            )
        }

    companion object {
        private val CODE = Regex("[a-z][a-z0-9_.]{0,119}")

        fun storage(reason: String) = ResultFailure(PipelineErrorCodes.Result.STORAGE_UNAVAILABLE, reason)

        val UNCONFIRMED = storage("attempt_unconfirmed")
        val CHURN = storage("generation_churn")
        val AUTHORITY = storage("authority_unavailable")
        val ABANDONED = storage("abandoned")
        val EXPIRED = ResultFailure(PipelineErrorCodes.Result.EXPIRED)

        fun parse(stored: String): ResultFailure =
            ResultFailure(stored.substringBefore(':'), stored.substringAfter(':', "").ifEmpty { null })

        /** The safe form of [failure]: its catalogued code, never its message. */
        fun of(failure: Throwable): ResultFailure =
            when (failure) {
                is NodeExecutionException -> catalogued(failure.errorCode, failure.errorDetails)
                is TimeoutCancellationException -> ResultFailure(PipelineErrorCodes.Execution.TIMEOUT)
                is ExecutionAbortedException -> ResultFailure(PipelineErrorCodes.Execution.ABORTED)
                is DatapipelinesException -> catalogued(failure.code, failure.details)
                else -> storage("storage_unavailable")
            }

        private fun catalogued(
            code: String,
            details: Map<String, Any?>,
        ): ResultFailure =
            when {
                code == PipelineErrorCodes.Result.STORAGE_UNAVAILABLE -> {
                    storage(ResultFailureSanitizer.safeReason(details["reason"] as? String))
                }

                CODE.matches(code) -> {
                    ResultFailure(code)
                }

                else -> {
                    storage("storage_unavailable")
                }
            }
    }
}

/** One row of `result_fill_attempts`, with the times that matter expressed as what is left on the primary's clock. */
data class FillAttempt(
    val attemptId: UUID,
    val epoch: Long,
    val namespaceId: UUID,
    val digest: ResultDigest,
    val workspaceId: UUID,
    val fillId: UUID,
    val fence: Long,
    val evictionGeneration: Long,
    val ownerId: UUID,
    val retryCount: Int,
    val state: FillAttemptState,
    val expiresAt: Instant?,
    val failure: ResultFailure?,
    val leaseLeftMs: Long,
    val deadlineLeftMs: Long,
    /** 0 until the attempt has an expiry. */
    val expiresLeftMs: Long = 0,
) {
    val reference: ResultReference.Reusable get() = ResultReference.Reusable(digest, fillId)

    val leased: Boolean get() = leaseLeftMs > 0

    /** What the Redis lease holds. The fence comes first: the scripts order two holders by it. */
    val leaseToken: String get() = "$fence|$attemptId|$evictionGeneration|$namespaceId"
}

/** What a fill's stored header records of the attempt that wrote it (#1289); compared before anything is served. */
data class FillManifest(
    val attemptId: UUID,
    val fence: Long,
    val epoch: Long,
    val namespaceId: UUID,
) {
    companion object {
        fun of(attempt: FillAttempt) = FillManifest(attempt.attemptId, attempt.fence, attempt.epoch, attempt.namespaceId)
    }
}

/**
 * One thing a result was computed from or for, named by the server and never by a caller: the only way to say what
 * [ResultFillCoordinator.purge] removes. Only its SHA-256 is stored.
 */
sealed interface ResultTarget {
    /** The execution identity whose authority the content was computed under. */
    data class Subject(
        val id: UUID,
    ) : ResultTarget

    data class Pipeline(
        val id: String,
    ) : ResultTarget

    data class Datasource(
        val name: String,
    ) : ResultTarget

    /** A whole tenant or business scope, as its access pins name it. */
    data class Scope(
        val scope: Map<String, String>,
    ) : ResultTarget

    data class Workspace(
        val id: UUID,
    ) : ResultTarget

    /** Length-prefixed parts, so no two targets of any kind can share their bytes. */
    fun hash(): TrustedHash =
        when (this) {
            is Subject -> TrustedHash.of("subject", id.toString())
            is Pipeline -> TrustedHash.of("pipeline", id)
            is Datasource -> TrustedHash.of("datasource", name)
            is Scope -> TrustedHash.of(listOf("scope") + scope.toSortedMap().flatMap { listOf(it.key, it.value) })
            is Workspace -> TrustedHash.of("workspace", id.toString())
        }
}

/** 32 bytes the server derived itself, with the one order every lock over them is taken in. */
class TrustedHash private constructor(
    private val digest: ByteArray,
) : Comparable<TrustedHash> {
    val bytes: ByteArray get() = digest.copyOf()

    /** The advisory-lock key: the first eight bytes. A shared prefix only makes two targets wait for each other. */
    val lockKey: Long get() = digest.take(Long.SIZE_BYTES).fold(0L) { key, byte -> (key shl Byte.SIZE_BITS) or (byte.toLong() and BYTE) }

    override fun compareTo(other: TrustedHash): Int = compareValuesBy(this, other, TrustedHash::lockKey, TrustedHash::hex)

    override fun equals(other: Any?): Boolean = other is TrustedHash && digest.contentEquals(other.digest)

    override fun hashCode(): Int = digest.contentHashCode()

    /** Says nothing: a target's hash belongs in restricted storage only, never in a log line. */
    override fun toString(): String = "TrustedHash"

    private fun hex(): String = digest.joinToString("") { "%02x".format(it) }

    companion object {
        private const val BYTE = 0xFFL

        /** A hash read back from the server's own rows. */
        internal fun stored(bytes: ByteArray) = TrustedHash(bytes.copyOf())

        fun of(vararg parts: String): TrustedHash = of(parts.asList())

        fun of(parts: List<String>): TrustedHash {
            val sha = MessageDigest.getInstance("SHA-256")
            parts.forEach { part ->
                val bytes = part.toByteArray()
                sha.update(
                    java.nio.ByteBuffer
                        .allocate(Int.SIZE_BYTES)
                        .putInt(bytes.size)
                        .array(),
                )
                sha.update(bytes)
            }
            return TrustedHash(sha.digest())
        }
    }
}

/** The results that are invalidated together: one workspace and the scope their access was decided under. */
data class ResultCacheScope(
    val workspaceId: UUID,
    val scope: Map<String, String>,
) {
    fun hash(): TrustedHash = ResultTarget.Scope(scope).hash()
}

/** What a removal is about: one target within the workspace whose results were computed from or for it. */
data class ResultPurgeTarget(
    val workspaceId: UUID,
    val target: ResultTarget,
)

/** Why content is removed for good; the closed list of `result_purge_markers.reason`. */
enum class PurgeReason { PRIVACY, RETENTION }

/** What the metadata primary says about serving one reusable fill now. */
enum class FillAuthority {
    SERVABLE,

    /** Removed, or of an earlier restore epoch: the reader learns that the result expired and nothing else. */
    GONE,

    /** The primary has no proof that this content may be served. It is withheld. */
    UNPROVEN,
}

/** Asked before and after every read of reusable content (#1289). */
fun interface ReusableFillAuthority {
    /** @throws org.springframework.dao.DataAccessException when the primary or the restore marker cannot be read. */
    fun of(reference: ResultReference.Reusable): FillAuthority

    companion object {
        /** An installation that records no attempts has no reusable content it could vouch for. */
        val NONE = ReusableFillAuthority { FillAuthority.UNPROVEN }
    }
}

/** Runs inside the transaction that inserts an execution's row (#1289): what it writes commits with that row or not at all. */
fun interface ExecutionAdmission {
    fun admit(executionId: UUID)
}

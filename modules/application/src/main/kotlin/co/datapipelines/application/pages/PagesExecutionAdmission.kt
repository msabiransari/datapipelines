package co.datapipelines.application.pages

import co.datapipelines.datasources.AuthorityLossReason
import co.datapipelines.pages.DesignPin
import co.datapipelines.pages.ReadPurpose
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Why P6 requests a source-execution admission lifetime from P7. */
enum class PagesAdmissionPurpose {
    SITE_READ,
    PREVIEW,
    PROBE,
}

/** Coordinates for acquiring one renewable site-and-installation concurrency admission lifetime (#1352 A2/A3). */
data class PagesAdmissionScope(
    val workspaceId: UUID,
    val site: String,
    val purpose: PagesAdmissionPurpose,
    val deadlineNanos: Long,
)

/**
 * One renewable site-and-installation admission lifetime owned by P7 and passed into P6 root/child reads and
 * A2 selection probes (#1352 A2/A3). Closing releases the shared lease.
 */
interface PagesExecutionAdmissionHandle : AutoCloseable {
    /** Opaque identity of this admission lifetime (used to verify single-command reuse across slices/bindings). */
    val admissionId: String

    /** Original monotonic request deadline (`System.nanoTime()` basis, at most 3000 ms from request start). */
    val deadlineNanos: Long

    /** True while the shared admission lease is still held and valid for this request. */
    fun isCurrent(): Boolean

    override fun close()
}

/** Result of requesting a P6 source-execution admission lifetime from P7. */
sealed interface PagesAdmissionAcquireResult {
    data class Admitted(
        val handle: PagesExecutionAdmissionHandle,
    ) : PagesAdmissionAcquireResult

    /** Confirmed site or installation saturation before dispatch: maps to 429 `page.busy` with `Retry-After: 1`. */
    data object ConfirmedFull : PagesAdmissionAcquireResult

    /** Withheld, uncertain, or unavailable admission: maps to 503 `page.unavailable` (never infers saturation). */
    data object Refused : PagesAdmissionAcquireResult
}

/**
 * Source-execution admission seam implemented by P7's shared Redis lease (#1352 A2/A3).
 *
 * Until P7 supplies its shared Redis implementation, `PagesAdmissionConfiguration` wires
 * [RefusingPagesExecutionAdmission] on stock boot so no live read or probe executes without authority.
 */
fun interface PagesExecutionAdmission {
    fun acquire(scope: PagesAdmissionScope): PagesAdmissionAcquireResult
}

/** Stock production admission binding until P7 wires the shared Redis lease: refuses every execution request. */
object RefusingPagesExecutionAdmission : PagesExecutionAdmission {
    override fun acquire(scope: PagesAdmissionScope): PagesAdmissionAcquireResult = PagesAdmissionAcquireResult.Refused
}

/**
 * Whole-read failure outcomes owned by the Application coordinator outside P1's frozen binding [co.datapipelines.pages.ReadOutcome]
 * (#1352 A3, B 116, 434–435, I 195, 197, 294, 298).
 */
sealed interface PagesWholeReadFailure {
    /**
     * Confirmed post-admission SCRIPT evaluation pool exhaustion with request time remaining.
     * Maps to HTTP 429 `page.busy` with `Retry-After: 1` on live reads and probes, even for an optional binding.
     */
    data object SourceCapacityExhausted : PagesWholeReadFailure

    /** Withheld, uncertain, or lost admission lifetime: maps to HTTP 503 `page.unavailable` (distinct from [AuthorityUnavailable]). */
    data object AdmissionRefused : PagesWholeReadFailure

    /** Monotonic request deadline expired (including pending customer acquisition or request-bounded script wait): maps to 503. */
    data object DeadlineExpired : PagesWholeReadFailure

    /** Confirmed datasource authority loss (stale incarnation or missing/withdrawn certification). */
    data class AuthorityLost(
        val bindingId: String,
        val reason: AuthorityLossReason,
    ) : PagesWholeReadFailure

    /** Certification register absent or unreadable (distinct from [AdmissionRefused]): maps to 503 `page.unavailable`. */
    data class AuthorityUnavailable(
        val bindingId: String,
    ) : PagesWholeReadFailure

    /** Combined mapped public projections crossed `max-projected-bytes`: maps to 413 `page.limit_exceeded`. */
    data class ProjectedBytesExceeded(
        val bindingId: String,
    ) : PagesWholeReadFailure

    /** Unexpected presentation call error: private generic 500 with [correlationId] (I 305). */
    data class PresentationFault(
        val bindingId: String,
        val correlationId: UUID,
    ) : PagesWholeReadFailure
}

/**
 * Shared per-request coordination context for multi-binding reads and A2 selection probes.
 * Records the first whole-read failure atomically BEFORE cancelling sibling work so cancellation or
 * binding-local errors cannot erase [PagesWholeReadFailure.SourceCapacityExhausted] or other whole-read causes.
 */
@Suppress("LongParameterList")
class PagesReadContext(
    val workspaceId: UUID,
    val site: String,
    val purpose: ReadPurpose,
    val admission: PagesExecutionAdmissionHandle,
    val deadlineNanos: Long = admission.deadlineNanos,
    maxProjectedBytes: Long,
    val approvedSources: Map<String, UUID> = emptyMap(),
    val expectedPins: List<DesignPin> = emptyList(),
    val nanoClock: () -> Long = System::nanoTime,
    private val externalCancelled: () -> Boolean = { false },
    val remainingProjectedBytes: AtomicLong = AtomicLong(maxProjectedBytes),
) {
    private val cancelled = AtomicBoolean(false)
    private val wholeFailure = AtomicReference<PagesWholeReadFailure?>(null)

    fun isCancelled(): Boolean = cancelled.get() || externalCancelled()

    fun isExpired(): Boolean = deadlineNanos - nanoClock() <= 0L

    fun isAdmitted(): Boolean = !isCancelled() && !isExpired() && admission.isCurrent()

    fun currentWholeFailure(): PagesWholeReadFailure? = wholeFailure.get()

    /** Records [failure] if none is already recorded, then cancels all sibling work on this request. */
    fun recordWholeFailureAndCancel(failure: PagesWholeReadFailure): PagesWholeReadFailure {
        wholeFailure.compareAndSet(null, failure)
        cancelled.set(true)
        return checkNotNull(wholeFailure.get())
    }

    /** Atomically charges [bytes] of public projected output; cancels the whole request on the first excess byte. */
    fun chargeProjectedBytes(
        bytes: Long,
        bindingId: String,
    ): Boolean {
        val remaining = remainingProjectedBytes.addAndGet(-bytes)
        if (remaining < 0L) {
            recordWholeFailureAndCancel(PagesWholeReadFailure.ProjectedBytesExceeded(bindingId))
            return false
        }
        return true
    }

    fun cancel() {
        cancelled.set(true)
    }

    override fun toString(): String = "PagesReadContext(site=$site, purpose=$purpose)"
}

/** Thread-scoped bridge connecting [PagesReadCoordinator] and P1's frozen [co.datapipelines.pages.SourceReader.read]. */
object PagesActiveReadContext {
    private val current = ThreadLocal<Pair<PagesReadContext, String>?>()

    fun currentContext(): PagesReadContext? = current.get()?.first

    fun currentBindingId(): String? = current.get()?.second

    fun setBindingId(bindingId: String) {
        val existing = current.get() ?: return
        current.set(existing.first to bindingId)
    }

    fun <T> withContext(
        context: PagesReadContext,
        bindingId: String,
        block: () -> T,
    ): T {
        val previous = current.get()
        current.set(context to bindingId)
        return try {
            block()
        } finally {
            if (previous == null) current.remove() else current.set(previous)
        }
    }
}

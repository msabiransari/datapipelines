package co.datapipelines.executor

import co.datapipelines.typesystem.DatapipelinesException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.transaction.TransactionException
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.FutureTask

/** Whose execution a shared result is resolved for (#1289). */
sealed interface ResultCallerMode {
    /** An execution of its own: admitted with its row, and bound by its executor once the result is ready. */
    data class Execution(
        val ticket: FillTicket,
    ) : ResultCallerMode

    /**
     * A decision one execution needs before it goes on. It uses the first page once and is audited against that
     * [executionId][ResultFillRequest.executionId]; a result that is already there leaves no row of any kind.
     */
    data object ParentDecision : ResultCallerMode
}

/** What one caller asks [ResultFillCoordinator.resolve] for. All of it is the server's own; no locator is accepted. */
class ResultFillRequest(
    val executionId: UUID,
    val correlationId: UUID?,
    val plan: ReusePlan,
    val mode: ResultCallerMode,
    /** How long this caller waits; past it the answer is [ResultResolution.Pending]. Also the deadline of what it starts. */
    val remaining: Duration,
    /** The same request decided again, or null when its authority is no longer what was admitted. */
    val replan: suspend () -> ReusePlan?,
    /** The live decision for this caller, asked again right before the result is handed over. */
    val recheck: suspend () -> Boolean,
    /** Computes one attempt's fill and calls [FillWork.publish] with the stored result. */
    val compute: suspend (FillWork) -> Unit,
) {
    /** The computation this instance started last for this request; its own error is this request's to report. */
    @Volatile
    internal var producer: Deferred<Unit>? = null
}

/** One computation, as the executor sees it. */
class FillWork internal constructor(
    val attempt: FillAttempt,
    val plan: ReusePlan,
    val handle: CancellationHandle,
    private val publication: suspend (FillWork, StoredResultView) -> FillPublication,
) {
    /** The fill may be visible, whatever happened since: its bytes stay until the manifest settled the attempt. */
    @Volatile
    var mayBeVisible: Boolean = false
        internal set

    val write: ReusableFillWrite
        get() = ReusableFillWrite(attempt.reference, plan.retention, plan.grant.generations, FillManifest.of(attempt))

    suspend fun publish(view: StoredResultView): FillPublication = publication(this, view)
}

/** What became of a computed fill. */
enum class FillPublication {
    PUBLISHED,

    /** Nobody will ever be served this fill. */
    REFUSED,
}

sealed interface ResultResolution {
    data class Ready(
        val reference: ResultReference.Reusable,
        val firstPage: StoredResultView,
        val expiresAt: java.time.Instant,
        /** The decision the content was resolved under: the admitted one, or the one made after its generations moved. */
        val plan: ReusePlan,
    ) : ResultResolution

    /** Still being computed when the caller's time was up; the execution goes on waiting under its own id. */
    data class Pending(
        val executionId: UUID,
    ) : ResultResolution

    data class Failed(
        val failure: ResultFailure,
        /** The computation's own error, only for the execution this instance computed it for. */
        val cause: Throwable? = null,
    ) : ResultResolution {
        val code: String get() = failure.code
    }
}

/**
 * Runs one computation per shared result and gives its outcome to everyone who asked (#1289, dp-auth-phase-2 §9).
 *
 * - **Who computes** is decided in PostgreSQL ([ResultFillRepository]): an execution's row, its waiter and the claim of
 *   a new attempt are one transaction.
 * - **The computation belongs to this service**, not to the request that started it. It runs in [scope] under its own
 *   cancellation handle and stops when its last waiter left, when its lease is lost, or at its own deadline.
 * - **The outcome is the attempt's row.** A waiter follows the attempt it is assigned to and never the slot's pointer.
 *   Publication commits the exact fill and expiry first, then makes it visible in one Redis script, then records the
 *   success; a process that dies in between is settled from that fill's manifest, by whoever waits for it.
 * - **Nothing is served on Redis's word.** [of] asks the primary and compares the restore marker for every chunk.
 */
@Suppress("TooManyFunctions", "LongParameterList") // the coordinator is the one place the stores, the policy and the clock meet
class ResultFillCoordinator(
    private val repository: ResultFillRepository,
    private val maintenance: ResultFillMaintenance,
    private val guard: ResultRestoreGuard,
    private val index: ReusableResultIndex,
    private val store: ResultStore,
    private val provider: ResultSharingProvider,
    private val originAuthorizer: ResultOriginAuthorizer,
    private val config: ExecutorConfig,
    private val dispatcher: ExecutorDispatcher,
    private val cancellations: CancellationRegistry,
    private val metrics: ExecutorMetrics = ExecutorMetrics.inMemory(),
    private val budget: ResultBudgetTracker = ResultBudgetTracker.NONE,
) : ReusableFillAuthority,
    AutoCloseable {
    private val ownerId: UUID = UUID.randomUUID()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher.context)

    /** The computations this instance runs, by attempt; a local waiter wakes up on them instead of on its next poll. */
    private val producers = ConcurrentHashMap<UUID, Deferred<Unit>>()
    private val owedReleases = FillReleaseQueue(scope, ::releaseFill)

    fun requireReady(): ResultRestoreState = guard.requireReady()

    /** Assigns an execution to its shared result inside the transaction that inserts the execution's row. */
    fun admit(
        executionId: UUID,
        plan: ReusePlan,
        remaining: Duration,
    ): FillTicket = repository.admit(admissionOf(executionId, plan, remaining)).also { owedReleases.afterCommit(it.replaced) }

    // Standalone transactions return here after commit, before a cancellable IO handoff can drop the ticket.
    private fun cleanTicket(ticket: FillTicket?): FillTicket? =
        ticket?.let {
            it.replaced.forEach(::releaseFill)
            it.copy(replaced = emptyList())
        }

    private fun admissionOf(
        executionId: UUID,
        plan: ReusePlan,
        remaining: Duration,
        recordHit: Boolean = true,
    ) = FillAdmission(
        executionId = executionId,
        pins = plan.grant.pins,
        restore = plan.restore ?: throw JdbcResultRestoreGuard.unavailable(),
        digest = plan.digest,
        workspaceId = plan.grant.pins.workspaceId,
        scope = plan.scope.hash(),
        targets = plan.targets,
        ownerId = ownerId,
        remaining = remaining,
        contentLifetime = Duration.ofSeconds(plan.retention.ttlSeconds),
        recordHit = recordHit,
    )

    /** One resolution in progress: where it stands, and whether its one second chance was used. */
    private class Pursuit(
        val request: ResultFillRequest,
        val firstPageRows: Int?,
        var plan: ReusePlan,
        var ticket: FillTicket,
    ) {
        var retried = false

        /** Whether the caller has a waiter row. A decision for a parent has none until it waits for something. */
        var recorded = request.mode != ResultCallerMode.ParentDecision || ticket.role != FillRole.HIT
        val startedAt: Long = System.nanoTime()

        val left: Duration get() = request.remaining.minusNanos(System.nanoTime() - startedAt)
    }

    /** Waits for, or computes, the result [request] was admitted to; the caller binds what it gets. */
    suspend fun resolve(
        request: ResultFillRequest,
        firstPageRows: Int?,
    ): ResultResolution =
        when (val mode = request.mode) {
            is ResultCallerMode.Execution -> pursue(Pursuit(request, firstPageRows, request.plan, mode.ticket))
            ResultCallerMode.ParentDecision -> decideFor(request, firstPageRows)
        }

    private suspend fun decideFor(
        request: ResultFillRequest,
        firstPageRows: Int?,
    ): ResultResolution {
        val admission = admissionOf(request.executionId, request.plan, request.remaining, recordHit = false)
        val ticket = requireNotNull(io { cleanTicket(repository.admitNow(admission)) })
        return try {
            pursue(Pursuit(request, firstPageRows, request.plan, ticket)).also {
                LOG.info(
                    "event=result.parent_decision parent_execution_id={} attempt_id={} source={} outcome={}",
                    request.executionId,
                    ticket.attempt.attemptId,
                    ticket.role,
                    it.javaClass.simpleName,
                )
            }
        } finally {
            withContext(NonCancellable + dispatcher.context) {
                // Last one out ends the computation; then the row goes, so the parent can ask for another decision.
                leave(request.executionId, ResultWaiterState.CANCELLED, null)
                repository.releaseParent(request.executionId)
            }
        }
    }

    private suspend fun pursue(pursuit: Pursuit): ResultResolution {
        enter(pursuit, pursuit.ticket)
        var pause = FIRST_POLL_MS
        while (!pursuit.left.isNegative) {
            step(pursuit)?.let { return it }
            val local = producers[pursuit.ticket.attempt.attemptId]
            if (local == null) delay(pause) else withTimeoutOrNull(pause) { local.join() }
            pause = (pause * 2).coerceAtMost(LAST_POLL_MS)
        }
        return ResultResolution.Pending(pursuit.request.executionId)
    }

    /**
     * Takes the place [ticket] gives this caller. What its assignment ended is released first, so a computation that
     * starts here finds the capacity free. A parked caller has no place yet: it is counted when it gets one.
     */
    private suspend fun enter(
        pursuit: Pursuit,
        ticket: FillTicket,
    ) {
        pursuit.ticket = ticket
        if (ticket.replaced.isNotEmpty()) io { ticket.replaced.forEach { owedReleases.releaseObserved(it.attemptId) } }
        if (ticket.parked) return
        count(ticket.role)
        if (ticket.role == FillRole.CLAIMED) start(ticket.attempt, pursuit.plan, pursuit.request)
    }

    /** One look at the assignment. Null while there is nothing to answer yet. */
    private suspend fun step(pursuit: Pursuit): ResultResolution? {
        val assignment =
            try {
                assignmentOf(pursuit) ?: return ResultResolution.Failed(ResultFailure.UNCONFIRMED)
            } catch (e: DataAccessException) {
                // A primary that does not answer for a moment is no outcome; the next look or the deadline is.
                LOG.debug("Assignment of execution {} not read ({})", pursuit.request.executionId, e.javaClass.simpleName)
                return null
            }
        val attempt = assignment.attempt
        val moved = attempt.attemptId != pursuit.ticket.attempt.attemptId
        return (if (moved) follow(pursuit, assignment) else null)
            ?: assignment.ended()
            ?: outcomeOf(pursuit, assignment)
    }

    private suspend fun assignmentOf(pursuit: Pursuit): FillAssignment? {
        if (!pursuit.recorded) {
            return FillAssignment(ResultWaiterState.WAITING, null, pursuit.ticket.minEvictionGeneration, pursuit.ticket.attempt)
        }
        return io { repository.assignment(pursuit.request.executionId) }
    }

    /** Something else settled this waiter: the sweep, a purge, or a cancel. */
    private fun FillAssignment.ended(): ResultResolution? =
        if (state == ResultWaiterState.WAITING || state == ResultWaiterState.BOUND) {
            null
        } else {
            ResultResolution.Failed(failure ?: ResultFailure.ABANDONED)
        }

    private suspend fun outcomeOf(
        pursuit: Pursuit,
        assignment: FillAssignment,
    ): ResultResolution? {
        val attempt = assignment.attempt
        if ((pursuit.ticket.parked || assignment.parked) && attempt.state != FillAttemptState.PUBLISHING) {
            return takeTurn(pursuit, attempt)
        }
        when (attempt.state) {
            FillAttemptState.SUCCEEDED -> {
                return deliver(pursuit, attempt)
            }

            FillAttemptState.FAILED -> {
                val failure = attempt.failure ?: ResultFailure.UNCONFIRMED
                return ResultResolution.Failed(failure, pursuit.request.ownError(attempt.failure))
            }

            FillAttemptState.SUPERSEDED -> {
                // The reassignment is committed with it; the next look finds the new attempt.
            }

            FillAttemptState.PUBLISHING -> {
                if (!attempt.leased) orLater(attempt) { io { settlePublication(attempt) } }
            }

            FillAttemptState.PRODUCING -> {
                if (!attempt.leased) orLater(attempt) { continueFor(pursuit, attempt) }
            }
        }
        return null
    }

    /**
     * The publication from before the invalidation is settled, for its own waiters and whatever it came to. This caller
     * asked later: it gets a result of the slot's generation now, with its second chance still unused.
     */
    private suspend fun takeTurn(
        pursuit: Pursuit,
        settled: FillAttempt,
    ): ResultResolution? {
        val admission = admissionOf(pursuit.request.executionId, pursuit.plan, pursuit.left)
        val ticket =
            io { cleanTicket(repository.rejoin(settled, admission, retry = 0)) }
                ?: return ResultResolution.Failed(ResultFailure.UNCONFIRMED)
        enter(pursuit, ticket)
        return null
    }

    /** A store that does not answer while an abandoned attempt is settled is asked again at the next look. */
    private suspend fun orLater(
        attempt: FillAttempt,
        settle: suspend () -> Unit,
    ) {
        try {
            settle()
        } catch (e: DataAccessException) {
            LOG.warn("event=result.attempt_not_settled attempt_id={} error={}", attempt.attemptId, e.javaClass.simpleName)
        }
    }

    /**
     * The full error of the computation this request started, when it is the one [failure] records. The record is
     * written before the computation's own coroutine ends, so its end is waited for, briefly.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun ResultFillRequest.ownError(failure: ResultFailure?): Throwable? {
        val own = producer ?: return null
        withTimeoutOrNull(LAST_POLL_MS) { own.join() } ?: return null
        return own.getCompletionExceptionOrNull()?.takeIf { it !is CancellationException && ResultFailure.of(it) == failure }
    }

    /** The waiter was assigned to another attempt: the same result again, or the one its run resolves to now. */
    private suspend fun follow(
        pursuit: Pursuit,
        assignment: FillAssignment,
    ): ResultResolution? {
        val attempt = assignment.attempt
        pursuit.retried = true
        pursuit.ticket = FillTicket(attempt, FillRole.JOINED, minEvictionGeneration = assignment.minEvictionGeneration)
        if (attempt.digest == pursuit.plan.digest) return null
        val plan = pursuit.request.replan() ?: return ResultResolution.Failed(GRANT_WITHDRAWN)
        if (plan.digest != attempt.digest) return ResultResolution.Failed(ResultFailure.CHURN)
        pursuit.plan = plan
        return null
    }

    private suspend fun deliver(
        pursuit: Pursuit,
        attempt: FillAttempt,
    ): ResultResolution? {
        if (pursuit.ticket.parked) return takeTurn(pursuit, attempt)
        if (!io { provider.currentGenerations(pursuit.plan.grant) == pursuit.plan.grant.generations }) return afterChurn(pursuit, attempt)
        withheld(pursuit, attempt)?.let { return it }
        // Content that was there before this execution came and is not whole now is a miss. One it waited for is a failure.
        val found = pursuit.ticket.role == FillRole.HIT && !pursuit.retried
        val view =
            try {
                io { readable(attempt, pursuit.firstPageRows) }
            } catch (incomplete: IncompleteResultException) {
                if (found) null else throw incomplete
            }
        return when {
            view != null && view.generations == pursuit.plan.grant.generations -> ready(pursuit, attempt, view)
            found -> joinAgain(pursuit, attempt, pursuit.plan)
            else -> ResultResolution.Failed(CONTENT_UNREADABLE)
        }
    }

    private fun ready(
        pursuit: Pursuit,
        attempt: FillAttempt,
        view: StoredResultView,
    ) = ResultResolution.Ready(attempt.reference, view, minOf(view.expiresAt, attempt.expiresAt ?: view.expiresAt), pursuit.plan)

    /** Why this caller may not have a finished result, or null: its own authority first, the content's after it. */
    private suspend fun withheld(
        pursuit: Pursuit,
        attempt: FillAttempt,
    ): ResultResolution? {
        if (!pursuit.request.recheck()) return ResultResolution.Failed(GRANT_WITHDRAWN)
        return when (io { of(attempt.reference) }) {
            FillAuthority.SERVABLE -> null
            FillAuthority.GONE -> ResultResolution.Failed(ResultFailure.EXPIRED)
            FillAuthority.UNPROVEN -> ResultResolution.Failed(ResultFailure.AUTHORITY)
        }
    }

    private suspend fun afterChurn(
        pursuit: Pursuit,
        attempt: FillAttempt,
    ): ResultResolution? {
        metrics.resultReuse(ExecutorMetrics.REUSE_GENERATION_CONFLICT)
        if (pursuit.retried || attempt.retryCount > 0) return ResultResolution.Failed(ResultFailure.CHURN)
        val plan = pursuit.request.replan() ?: return ResultResolution.Failed(GRANT_WITHDRAWN)
        return joinAgain(pursuit, attempt, plan)
    }

    private suspend fun joinAgain(
        pursuit: Pursuit,
        from: FillAttempt,
        plan: ReusePlan,
    ): ResultResolution? {
        val admission = admissionOf(pursuit.request.executionId, plan, pursuit.left)
        val ticket =
            io {
                val assigned = if (pursuit.recorded) repository.rejoin(from, admission) else repository.admitAgain(from, admission)
                cleanTicket(assigned)
            } ?: return ResultResolution.Failed(ResultFailure.UNCONFIRMED)
        pursuit.recorded = pursuit.recorded || ticket.role != FillRole.HIT
        pursuit.retried = true
        pursuit.plan = plan
        enter(pursuit, ticket)
        return null
    }

    private suspend fun continueFor(
        pursuit: Pursuit,
        expired: FillAttempt,
    ) {
        val takeover = io { repository.takeOver(expired, ownerId)?.also { releaseFill(expired) } } ?: return
        val next = takeover.next ?: return
        metrics.resultCoordination(ExecutorMetrics.FILL_CONTINUED)
        LOG.warn(
            "event=result.fill_continued attempt_id={} previous_attempt_id={} execution_id={}",
            next.attemptId,
            expired.attemptId,
            pursuit.request.executionId,
        )
        pursuit.retried = true
        pursuit.ticket = FillTicket(next, FillRole.CLAIMED)
        start(next, pursuit.plan, pursuit.request)
    }

    /**
     * Gives back what an attempt the primary has ended still holds in Redis: its lease and pointer, its bytes, and then
     * its workspace charge. Bytes that cannot be deleted stay charged and are marked for the retention cleanup. Its own
     * producer may do the same later, or be gone; both are safe. Never throws, and never runs under a head's lock.
     */
    private fun releaseFill(attempt: FillAttempt) {
        runCatching { index.withdraw(attempt) }
            .onFailure { LOG.warn("event=result.lease_not_withdrawn attempt_id={} error={}", attempt.attemptId, it.javaClass.simpleName) }
        val deleted = runCatching { store.discard(attempt.reference) }
        if (deleted.isFailure) runCatching { budget.markPendingDiscard(attempt.workspaceId, attempt.fillId) }
        deleted
            .mapCatching { forgetCharge(attempt) }
            .onFailure { LOG.warn("event=result.replaced_fill_left attempt_id={} error={}", attempt.attemptId, it.javaClass.simpleName) }
    }

    /** Only once the bytes are gone. */
    private fun forgetCharge(attempt: FillAttempt) {
        budget.release(attempt.workspaceId, attempt.fillId)
        budget.forgetFill(attempt.workspaceId, attempt.fillId)
    }

    /** The complete, published content of exactly [attempt], or null. */
    internal fun readable(
        attempt: FillAttempt,
        firstPageRows: Int?,
    ): StoredResultView? =
        store.verifyComplete(attempt.reference, firstPageRows)?.takeIf {
            it.published && it.manifest == FillManifest.of(attempt) && it.fillId == attempt.fillId
        }

    // ------------------------------------------------------------ producing

    private fun start(
        attempt: FillAttempt,
        plan: ReusePlan,
        request: ResultFillRequest,
    ) {
        val handle = cancellations.register(attempt.attemptId)
        val producer =
            scope.async(LogContext(request.correlationId, request.executionId), start = CoroutineStart.LAZY) {
                try {
                    withTimeout(attempt.deadlineLeftMs.coerceAtLeast(1)) {
                        handle.bind(coroutineContext.job)
                        whileLeased(
                            attempt,
                            handle,
                        ) { request.compute(FillWork(attempt, plan, handle) { work, view -> publish(work, request, view) }) }
                    }
                } catch (
                    @Suppress("TooGenericExceptionCaught") failure: Throwable,
                ) {
                    withContext(NonCancellable) { end(attempt, failure) }
                    throw failure
                } finally {
                    cancellations.deregister(attempt.attemptId)
                }
            }
        producers[attempt.attemptId] = producer
        producer.invokeOnCompletion { producers.remove(attempt.attemptId, producer) }
        request.producer = producer
        producer.start()
    }

    private fun end(
        attempt: FillAttempt,
        failure: Throwable,
    ) {
        runCatching {
            // Stopped from outside: whoever stopped it recorded why, or nobody did and another instance continues it.
            val stopped =
                failure is FillLeaseLostException || (failure is CancellationException && failure !is TimeoutCancellationException)
            LOG.info(
                "event=result.fill_ended attempt_id={} stopped={} code={}",
                attempt.attemptId,
                stopped,
                ResultFailure.of(failure).stored,
            )
            if (stopped) {
                repository.release(attempt)
            } else if (repository.failProducing(attempt, ResultFailure.of(failure))) {
                index.withdraw(attempt)
            }
        }.onFailure {
            LOG.warn("event=result.fill_end_unrecorded attempt_id={} error={}", attempt.attemptId, it.javaClass.simpleName)
        }
    }

    /** Runs [work] while the primary goes on confirming the lease; the moment it does not, the work is stopped. */
    private suspend fun whileLeased(
        attempt: FillAttempt,
        handle: CancellationHandle,
        work: suspend () -> Unit,
    ) = coroutineScope {
        // Before the work, not beside it: the publication script refuses a fill whose lease it cannot see.
        io { index(attempt) }
        val renewal =
            launch {
                keepLease(attempt)
                handle.cancelStatements()
                throw FillLeaseLostException()
            }
        try {
            work()
        } finally {
            renewal.cancel()
        }
    }

    /** Returns when the lease is gone: refused by the primary, or not confirmed for as long as it lasts. */
    private suspend fun keepLease(attempt: FillAttempt) {
        val beat = Duration.ofSeconds(config.heartbeatSeconds).toMillis()
        var confirmedAt = System.nanoTime()
        while (true) {
            delay(beat)
            val renewed =
                try {
                    repository.renew(attempt) ?: return
                } catch (e: DataAccessException) {
                    LOG.warn("event=result.lease_unconfirmed attempt_id={} error={}", attempt.attemptId, e.javaClass.simpleName)
                    null
                }
            if (renewed != null) {
                confirmedAt = System.nanoTime()
                index(renewed)
            } else if (Duration.ofNanos(System.nanoTime() - confirmedAt) >= config.fillLease()) {
                return
            }
        }
    }

    /** The mirror is a fence for the publication script only; a Redis that does not answer fails that script instead. */
    private fun index(attempt: FillAttempt) {
        try {
            index.lease(attempt)
        } catch (e: DataAccessException) {
            LOG.warn("event=result.lease_not_mirrored attempt_id={} error={}", attempt.attemptId, e.javaClass.simpleName)
        }
    }

    private suspend fun publish(
        work: FillWork,
        request: ResultFillRequest,
        view: StoredResultView,
    ): FillPublication {
        val attempt = work.attempt
        val plan = work.plan
        if (!io { someoneMayRead(attempt) }) throw GRANT_WITHDRAWN.exception(request.executionId)
        if (!io { provider.currentGenerations(plan.grant) == plan.grant.generations }) return churned(attempt, request)
        return when (io { repository.beginPublication(attempt, view.expiresAt) }) {
            PublicationVerdict.GRANTED -> makeVisible(work, view, request)
            PublicationVerdict.CHURNED -> churned(attempt, request)
            PublicationVerdict.LOST, PublicationVerdict.ABANDONED -> refused(attempt)
        }
    }

    private fun refused(attempt: FillAttempt): FillPublication {
        metrics.resultCoordination(ExecutorMetrics.FILL_REFUSED)
        LOG.info("event=result.publication_refused attempt_id={}", attempt.attemptId)
        repository.fail(attempt, ResultFailure.UNCONFIRMED)
        return FillPublication.REFUSED
    }

    private suspend fun makeVisible(
        work: FillWork,
        view: StoredResultView,
        request: ResultFillRequest,
    ): FillPublication {
        val attempt = work.attempt
        work.mayBeVisible = true
        val outcome =
            try {
                io { index.publish(attempt, work.plan.grant.generations, view.totalRows) }
            } catch (e: DataAccessException) {
                // It may have taken effect. The fill's own manifest says so, as soon as it can be read.
                LOG.warn("event=result.publication_unconfirmed attempt_id={} error={}", attempt.attemptId, e.javaClass.simpleName)
                return afterUnconfirmed(attempt).also { work.mayBeVisible = it == FillPublication.PUBLISHED }
            }
        if (outcome != PublishOutcome.PUBLISHED) {
            work.mayBeVisible = false
            metrics.resultCoordination(ExecutorMetrics.FILL_REFUSED)
            io { repository.fail(attempt, CONTENT_UNREADABLE) }
            throw CONTENT_UNREADABLE.exception(request.executionId)
        }
        return recordSuccess(attempt).also { work.mayBeVisible = it == FillPublication.PUBLISHED }
    }

    /** The bytes are visible; the success counts once the primary has it. Retried for as long as the work may take. */
    private suspend fun recordSuccess(attempt: FillAttempt): FillPublication {
        while (true) {
            try {
                if (io { repository.confirm(attempt) }) {
                    metrics.resultComputed(ExecutorMetrics.COMPUTED_FILL)
                    metrics.resultCoordination(ExecutorMetrics.FILL_PUBLISHED)
                    io { if (repository.outdated(attempt)) index.withdraw(attempt) }
                    return FillPublication.PUBLISHED
                }
                io { index.withdraw(attempt) }
                return refused(attempt)
            } catch (e: DataAccessException) {
                LOG.warn("event=result.success_unrecorded attempt_id={} error={}", attempt.attemptId, e.javaClass.simpleName)
            } catch (e: TransactionException) {
                LOG.warn("event=result.success_unrecorded attempt_id={} error={}", attempt.attemptId, e.javaClass.simpleName)
            }
            delay(LAST_POLL_MS)
        }
    }

    private suspend fun afterUnconfirmed(attempt: FillAttempt): FillPublication {
        while (true) {
            try {
                return if (io { settlePublication(attempt) }) FillPublication.PUBLISHED else FillPublication.REFUSED
            } catch (e: DataAccessException) {
                LOG.debug("Publication of attempt {} still unconfirmed ({})", attempt.attemptId, e.javaClass.simpleName)
            }
            delay(LAST_POLL_MS)
        }
    }

    /**
     * Settles a publication nobody confirmed from the exact fill's own manifest: published and whole is a success,
     * whatever the pointer names by now; anything else ends it without a winner. False when it was not a success.
     */
    fun settlePublication(attempt: FillAttempt): Boolean {
        metrics.resultCoordination(ExecutorMetrics.FILL_RECONCILED)
        val proven =
            try {
                readable(attempt, firstPageRows = 1) != null
            } catch (e: DatapipelinesException) {
                LOG.warn("event=result.publication_unreadable attempt_id={} code={}", attempt.attemptId, e.code)
                false
            }
        if (proven && repository.confirm(attempt)) {
            if (repository.outdated(attempt)) runCatching { index.withdraw(attempt) }
            return true
        }
        if (repository.fail(attempt, ResultFailure.UNCONFIRMED)) releaseFill(attempt) else index.withdraw(attempt)
        return false
    }

    /** The data or the slot moved on during the computation: once, everything starts again under the new generations. */
    private suspend fun churned(
        attempt: FillAttempt,
        request: ResultFillRequest,
    ): FillPublication {
        metrics.resultReuse(ExecutorMetrics.REUSE_GENERATION_CONFLICT)
        val plan = request.replan()
        if (plan == null) throw GRANT_WITHDRAWN.exception(request.executionId)
        val admission = admissionOf(request.executionId, plan, Duration.ofMillis(1))
        val ticket =
            io {
                val assigned = repository.replaceChurned(attempt, admission)
                releaseFill(attempt)
                cleanTicket(assigned)
            }
        if (ticket?.role == FillRole.CLAIMED) start(ticket.attempt, plan, request)
        return FillPublication.REFUSED
    }

    /** At least one execution that waits must still be allowed to read what is about to become visible. */
    private fun someoneMayRead(attempt: FillAttempt): Boolean {
        val waiting = repository.waitingPins(attempt.attemptId)
        // Nobody waits: the publication itself finds that out, under the lock a new waiter would need.
        return waiting.isEmpty() || waiting.any { (executionId, pins) -> mayRead(executionId, pins) }
    }

    internal fun mayRead(
        executionId: UUID,
        pins: ResultAccessPins,
    ): Boolean =
        ResultAccess.decide(executionId, pins, ResultAccess.binderOf(pins), provider, originAuthorizer) == ResultAccessDecision.ALLOWED

    // ------------------------------------------------------------ waiters

    /** Binds an execution to the outcome it was assigned to; see [ResultFillRepository.bind]. */
    fun bind(
        binding: ExecutionResultBinding,
        success: BoundSuccess,
    ): Boolean = repository.bind(binding, success) == WaiterBinding.BOUND

    /** Settles one waiter that will not be bound. Ends the computation when it was the last, and only then. */
    fun leave(
        executionId: UUID,
        state: ResultWaiterState,
        failure: ResultFailure?,
    ) {
        val abandoned = repository.leave(executionId, state, failure) ?: return
        metrics.resultCoordination(ExecutorMetrics.FILL_ABANDONED)
        // Elsewhere the producer learns it from its next renewal.
        cancellations.cancel(abandoned.attemptId, AbortReason.CANCELLED)
        // Its producer was lost before its last waiter left, so nobody else gives back what it held.
        if (!abandoned.leased) return releaseFill(abandoned)
        runCatching { index.withdraw(abandoned) }
            .onFailure { LOG.warn("event=result.lease_not_withdrawn attempt_id={} error={}", abandoned.attemptId, it.javaClass.simpleName) }
    }

    fun beat(executionId: UUID) = repository.beat(executionId)

    /** Ends an attempt whose producer and waiters are all gone. */
    internal fun end(attempt: FillAttempt) {
        repository.fail(attempt, ResultFailure.ABANDONED)
        index.withdraw(attempt)
    }

    // ------------------------------------------------------------ serving, invalidating, removing

    override fun of(reference: ResultReference.Reusable): FillAuthority {
        val restore =
            try {
                guard.requireReady()
            } catch (_: DatapipelinesException) {
                metrics.resultCoordination(ExecutorMetrics.FILL_WITHHELD)
                return FillAuthority.UNPROVEN
            }
        return maintenance.authorityOf(reference, restore).also {
            if (it == FillAuthority.UNPROVEN) metrics.resultCoordination(ExecutorMetrics.FILL_WITHHELD)
        }
    }

    /**
     * Makes every result of [scope] a miss for whoever asks next, and returns the generation that is in force now.
     * Executions already bound keep their pages; a computation in progress starts over once.
     */
    fun invalidate(
        scope: ResultCacheScope,
        expectedGeneration: Long,
    ): Long {
        val invalidation = maintenance.invalidate(scope, guard.requireReady(), expectedGeneration)
        metrics.resultCoordination(ExecutorMetrics.FILL_INVALIDATED)
        // One still in progress keeps its lease: a publication it was granted is its own waiters' result, and it takes
        // its pointer back itself once that is recorded.
        invalidation.outdated.filterNot { it.state.active }.forEach { fill ->
            // The pointer decides nothing: one that could not be removed is stale, not served.
            runCatching { index.withdraw(fill) }
                .onFailure {
                    LOG.warn(
                        "event=result.pointer_not_withdrawn attempt_id={} error={}",
                        fill.attemptId,
                        it.javaClass.simpleName,
                    )
                }
        }
        return invalidation.generation
    }

    /**
     * Removes everything that was computed from or for [target], finished or not, and returns how many
     * fills it marked. Committed markers alone stop every read; the bytes follow, and what could not be deleted now is
     * retried by [removeOwed].
     */
    fun purge(
        target: ResultPurgeTarget,
        reason: PurgeReason,
    ): Int {
        var total = 0
        do {
            val marked = maintenance.mark(target.workspaceId, target.target.hash(), reason, PURGE_BATCH)
            marked.forEach { fill ->
                metrics.resultCoordination(ExecutorMetrics.FILL_PURGED)
                cancellations.cancel(fill.attemptId, AbortReason.CANCELLED)
                remove(fill)
            }
            total += marked.size
        } while (marked.size == PURGE_BATCH)
        return total
    }

    /** Retries the deletion of bytes whose removal is already committed, at most [limit] fills. */
    fun removeOwed(limit: Int = PURGE_BATCH): Int = maintenance.owedRemovals(limit).count(::remove)

    private fun remove(fill: FillAttempt): Boolean =
        try {
            index.withdraw(fill)
            store.discard(fill.reference)
            forgetCharge(fill)
            maintenance.removed(fill)
            true
        } catch (e: DataAccessException) {
            LOG.warn("event=result.removal_owed attempt_id={} error={}", fill.attemptId, e.javaClass.simpleName)
            false
        }

    private fun count(role: FillRole) =
        metrics.resultReuse(
            when (role) {
                FillRole.CLAIMED -> ExecutorMetrics.REUSE_MISS
                FillRole.JOINED -> ExecutorMetrics.REUSE_JOINED
                FillRole.HIT -> ExecutorMetrics.REUSE_HIT
            },
        )

    private suspend fun <T> io(call: () -> T): T = withContext(dispatcher.context) { call() }

    /** Stops this instance's computations. Their leases run out, and an instance that still has waiters continues them. */
    override fun close() = scope.cancel(CancellationException("the instance is shutting down"))

    private companion object {
        val LOG = LoggerFactory.getLogger(ResultFillCoordinator::class.java)
        val GRANT_WITHDRAWN = ResultFailure.storage("grant_withdrawn")
        val CONTENT_UNREADABLE = ResultFailure.storage("content_unreadable")

        const val FIRST_POLL_MS = 25L
        const val LAST_POLL_MS = 500L
        const val PURGE_BATCH = 100
    }
}

/** Releases fills fenced by execution admission, even when the admitted caller never enters. */
private class FillReleaseQueue(
    private val scope: CoroutineScope,
    private val release: (FillAttempt) -> Unit,
) {
    private val pending = ConcurrentHashMap<UUID, FutureTask<Unit>>()

    fun afterCommit(replaced: List<FillAttempt>) {
        if (replaced.isEmpty()) return
        TransactionSynchronizationManager.registerSynchronization(
            object : TransactionSynchronization {
                override fun afterCommit() {
                    replaced.forEach { attempt -> pending[attempt.attemptId] = FutureTask { release(attempt) } }
                    scope.launch { pending.keys.forEach(::releaseObserved) }
                }
            },
        )
    }

    // Enter waits for the same cleanup if the service's drain reached this attempt first.
    fun releaseObserved(attemptId: UUID) {
        val task = pending[attemptId] ?: return
        task.run()
        task.get()
        pending.remove(attemptId, task)
    }
}

/** The primary no longer confirms this producer's lease. */
internal class FillLeaseLostException : RuntimeException("the computation's lease is gone")

/** Three missed heartbeats, the same patience the stale sweep has with an execution. */
fun ExecutorConfig.fillLease(): Duration = Duration.ofSeconds(heartbeatSeconds * MISSED_FILL_BEATS)

private const val MISSED_FILL_BEATS = 3L

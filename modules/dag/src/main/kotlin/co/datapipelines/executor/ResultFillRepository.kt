package co.datapipelines.executor

import co.datapipelines.pipeline.PipelineErrorCodes
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** What one execution asks of a shared result: who waits, for which result, and until when. */
data class FillAdmission(
    /** The execution that waits: the admitted run's own, or the parent a decision is made for. */
    val executionId: UUID,
    val pins: ResultAccessPins,
    val restore: ResultRestoreState,
    val digest: ResultDigest,
    val workspaceId: UUID,
    val scope: TrustedHash,
    val targets: Set<TrustedHash>,
    val ownerId: UUID,
    val remaining: Duration,
    /** The content's longest possible life, so its records outlive it. */
    val contentLifetime: Duration,
    /** False only for a decision made for a parent execution, which leaves no row behind when nothing is computed. */
    val recordHit: Boolean = true,
)

enum class FillRole {
    /** This execution's instance computes the attempt. */
    CLAIMED,

    /** Someone else computes it. */
    JOINED,

    /** It was already there. */
    HIT,
}

/** The attempt an execution was assigned to at admission, or again after that attempt was replaced. */
data class FillTicket(
    val attempt: FillAttempt,
    val role: FillRole,
    /** Computations the assignment ended; what they hold outside the database is released before anything starts. */
    val replaced: List<FillAttempt> = emptyList(),
    /** The slot's generation at the assignment. An [attempt] of an older one is waited for, never served. */
    val minEvictionGeneration: Long = attempt.evictionGeneration,
) {
    /** The slot is still held by a publication from before an invalidation: this execution's turn comes after it. */
    val parked: Boolean get() = attempt.evictionGeneration < minEvictionGeneration
}

/** What became of an attempt whose producer was lost: it ended, and [next] continues it unless it could not go on. */
data class FillTakeover(
    val next: FillAttempt?,
)

/** A waiter's own record and the attempt it is assigned to NOW. */
data class FillAssignment(
    val state: ResultWaiterState,
    val failure: ResultFailure?,
    val minEvictionGeneration: Long,
    val attempt: FillAttempt,
) {
    val parked: Boolean get() = attempt.evictionGeneration < minEvictionGeneration
}

enum class PublicationVerdict {
    GRANTED,

    /** The attempt is no longer this producer's. */
    LOST,

    /** Its generation was invalidated while it was computed. */
    CHURNED,

    /** Nobody waits for it any more. */
    ABANDONED,
}

enum class WaiterBinding {
    BOUND,

    /** The waiter, the attempt or the restore epoch is no longer what the binding was made for. */
    REFUSED,
}

/**
 * The transitions of a shared result in the metadata primary (#1289, metadata-db §4.75–§4.79).
 *
 * Every one of them locks the result's head row first ([ResultFillRows] states the order) and changes an attempt or a
 * waiter only from the state it expects, so a recorded outcome is final and a late worker changes nothing. Leases and
 * deadlines are compared with the primary's own clock.
 */
@Suppress("TooManyFunctions") // one method per transition of one state machine
class ResultFillRepository(
    jdbc: NamedParameterJdbcTemplate,
    private val bindings: ResultBindings,
    private val lease: Duration,
    timeoutSeconds: Int = 0,
) {
    private val rows = ResultFillRows(BoundedJdbc.bounded(jdbc, timeoutSeconds, "timeoutSeconds"))
    private val db get() = rows.jdbc
    private val transaction = requireNotNull(BoundedJdbc.readCommitted(jdbc, timeoutSeconds)) { "shared fills need a DataSource" }

    private fun <T : Any> transition(block: () -> T?): T? = transaction.execute { block() }

    /**
     * Assigns [admission]'s execution to the live attempt of its result, to the finished one, or to a new one it has to
     * compute. Runs in the caller's transaction, the one that inserts the execution's row.
     */
    fun admit(admission: FillAdmission): FillTicket {
        rows.lockTargets(admission.targets)
        rows.requireEpoch(admission.restore.epoch, admission.restore.namespaceId)
        val head = rows.lockHead(admission.restore.epoch, admission.digest)
        val ticket = assign(admission, head, retry = 0)
        if (ticket.role != FillRole.HIT || admission.recordHit) insertWaiter(admission, ticket)
        return ticket
    }

    /** [admit] in a transaction of its own, for an execution whose row already exists. */
    fun admitNow(admission: FillAdmission): FillTicket = requireNotNull(transition { admit(admission) })

    /** [admitNow] for a decision that met a finished result it cannot use: [from] is not offered again. */
    fun admitAgain(
        from: FillAttempt,
        admission: FillAdmission,
    ): FillTicket? =
        transition {
            rows.lockTargets(admission.targets)
            rows.requireEpoch(admission.restore.epoch, admission.restore.namespaceId)
            val head = rows.lockHead(admission.restore.epoch, admission.digest)
            assign(admission, head, retry = 1, except = from.attemptId).also {
                if (it.role != FillRole.HIT) insertWaiter(admission, it)
            }
        }

    private fun assign(
        admission: FillAdmission,
        head: FillHead,
        retry: Int,
        except: UUID? = null,
    ): FillTicket {
        val current = head.currentAttemptId?.takeIf { it != except }?.let(rows::attempt)
        val generation = head.evictionGeneration
        return when {
            current == null -> {
                FillTicket(claim(admission, head, retry), FillRole.CLAIMED, minEvictionGeneration = generation)
            }

            // Its fill may be visible already: whatever its lease, deadline or generation, only its manifest settles it.
            current.state == FillAttemptState.PUBLISHING -> {
                FillTicket(current, FillRole.JOINED, minEvictionGeneration = generation)
            }

            current.joinableProducingAt(head) -> {
                if (retry > 0) countRetry(current)
                FillTicket(current, FillRole.JOINED, minEvictionGeneration = generation)
            }

            current.servableAt(head) && !rows.purged(current.fillId) -> {
                FillTicket(current, FillRole.HIT, minEvictionGeneration = generation)
            }

            else -> {
                val next = replaceStale(admission, head, current, retry)
                FillTicket(next, FillRole.CLAIMED, listOf(current).filter { it.state.active }, generation)
            }
        }
    }

    private fun FillAttempt.joinableProducingAt(head: FillHead) =
        state == FillAttemptState.PRODUCING && evictionGeneration == head.evictionGeneration &&
            deadlineLeftMs > 0 && (leased || retryCount == 0)

    private fun FillAttempt.servableAt(head: FillHead) =
        state == FillAttemptState.SUCCEEDED && evictionGeneration == head.evictionGeneration &&
            expiresLeftMs >= MIN_LIFETIME_MS

    /**
     * A new attempt where [stale] can serve nobody new. Its own waiters go along when it was computing and had not been
     * retried. A possible publication is never replaced: its manifest settles it first.
     */
    private fun replaceStale(
        admission: FillAdmission,
        head: FillHead,
        stale: FillAttempt,
        retry: Int,
    ): FillAttempt {
        check(stale.state != FillAttemptState.PUBLISHING) { "a possible publication is settled by its manifest, never replaced" }
        if (!stale.state.active) return claim(admission, head, retry)
        val resumable = stale.state == FillAttemptState.PRODUCING && stale.retryCount == 0 && stale.deadlineLeftMs > 0
        val failure = if (stale.evictionGeneration == head.evictionGeneration) stale.lossReason() else ResultFailure.CHURN
        rows.end(stale, if (resumable) FillAttemptState.SUPERSEDED else FillAttemptState.FAILED, failure)
        val next = claim(admission, head, if (resumable) 1 else retry)
        if (resumable) reassign(stale, next, next.evictionGeneration)
        return next
    }

    private fun claim(
        admission: FillAdmission,
        head: FillHead,
        retry: Int,
    ): FillAttempt {
        val attemptId = UUID.randomUUID()
        insertAttempt(
            mapOf(
                "attempt" to attemptId,
                "epoch" to head.epoch,
                "namespace" to admission.restore.namespaceId,
                "digest" to head.digest.toBytes(),
                "workspace" to admission.workspaceId,
                "scope" to admission.scope.bytes,
                "fill" to UUID.randomUUID(),
                "owner" to admission.ownerId,
                "retry" to retry,
                "remainingMs" to admission.remaining.toMillis().coerceAtLeast(1),
                "lifetimeMs" to admission.contentLifetime.plus(KEPT_AFTER_EXPIRY).toMillis(),
            ),
        )
        val attempt = requireNotNull(rows.attempt(attemptId))
        admission.targets.forEach { target ->
            db.update(
                """
                INSERT INTO result_purge_targets (workspace_id, target_hash, fill_id, attempt_id, retain_until)
                SELECT workspace_id, :target, fill_id, attempt_id, retain_until FROM result_fill_attempts WHERE attempt_id = :attempt
                """.trimIndent(),
                mapOf("target" to target.bytes, "attempt" to attemptId),
            )
        }
        return attempt
    }

    /** Takes the head's next fence with the row: a fence is used once, whatever becomes of the attempt. */
    private fun insertAttempt(parameters: Map<String, Any?>) {
        db.update(
            """
            WITH head AS (
                UPDATE result_fill_heads SET fence = fence + 1, current_attempt_id = :attempt
                 WHERE restore_epoch = :epoch AND digest = :digest
                RETURNING fence, eviction_generation, clock_timestamp() + :remainingMs * INTERVAL '1 millisecond' AS deadline
            )
            INSERT INTO result_fill_attempts (
                attempt_id, restore_epoch, namespace_id, digest, workspace_id, scope_hash, fill_id, fence,
                eviction_generation, owner_id, lease_until, deadline, retry_count, state, retain_until)
            SELECT :attempt, :epoch, :namespace, :digest, :workspace, :scope, :fill, fence, eviction_generation, :owner,
                   LEAST(deadline, clock_timestamp() + :leaseMs * INTERVAL '1 millisecond'), deadline, :retry, 'PRODUCING',
                   deadline + :lifetimeMs * INTERVAL '1 millisecond'
              FROM head
            """.trimIndent(),
            parameters + ("leaseMs" to lease.toMillis()),
        )
    }

    private fun insertWaiter(
        admission: FillAdmission,
        ticket: FillTicket,
    ) {
        db.update(
            """
            INSERT INTO result_waiters
                (execution_id, attempt_id, min_eviction_generation, original_context_json, deadline, heartbeat_at, state, retain_until)
            SELECT :execution, attempt_id, :minGeneration, CAST(:context AS jsonb),
                   clock_timestamp() + :remainingMs * INTERVAL '1 millisecond', clock_timestamp(), 'WAITING', retain_until
              FROM result_fill_attempts WHERE attempt_id = :attempt
            """.trimIndent(),
            mapOf(
                "execution" to admission.executionId,
                "attempt" to ticket.attempt.attemptId,
                "minGeneration" to ticket.minEvictionGeneration,
                "context" to ExecutorJson.write(admission.pins),
                "remainingMs" to admission.remaining.toMillis().coerceAtLeast(1),
            ),
        )
    }

    private fun countRetry(attempt: FillAttempt) {
        db.update("UPDATE result_fill_attempts SET retry_count = 1 WHERE attempt_id = :attempt", mapOf("attempt" to attempt.attemptId))
    }

    private fun reassign(
        from: FillAttempt,
        to: FillAttempt,
        minEvictionGeneration: Long,
        onlyExecution: UUID? = null,
    ): Int =
        db.update(
            """
            UPDATE result_waiters w SET attempt_id = :to, min_eviction_generation = :minGeneration,
                                        retain_until = GREATEST(w.retain_until, a.retain_until)
              FROM result_fill_attempts a
             WHERE a.attempt_id = :to AND w.attempt_id = :from AND w.state = 'WAITING'
               AND w.execution_id = COALESCE(CAST(:execution AS uuid), w.execution_id)
            """.trimIndent(),
            mapOf("to" to to.attemptId, "from" to from.attemptId, "minGeneration" to minEvictionGeneration, "execution" to onlyExecution),
        )

    /** What [executionId] waits for now: always its own assignment, never the head's current attempt. */
    fun assignment(executionId: UUID): FillAssignment? =
        db
            .query(
                """
                SELECT w.state AS waiter_state, w.failure_code AS waiter_failure, w.min_eviction_generation,
                       ${ResultFillRows.ATTEMPT_COLUMNS}
                  FROM result_waiters w JOIN result_fill_attempts a ON a.attempt_id = w.attempt_id
                 WHERE w.execution_id = :execution
                """.trimIndent(),
                mapOf("execution" to executionId),
            ) { row, index ->
                FillAssignment(
                    ResultWaiterState.valueOf(row.getString("waiter_state")),
                    row.getString("waiter_failure")?.let(ResultFailure::parse),
                    row.getLong("min_eviction_generation"),
                    requireNotNull(ResultFillRows.ATTEMPT.mapRow(row, index)),
                )
            }.singleOrNull()

    fun attempt(attemptId: UUID): FillAttempt? = rows.attempt(attemptId)

    fun beat(executionId: UUID) {
        db.update(
            "UPDATE result_waiters SET heartbeat_at = clock_timestamp() WHERE execution_id = :execution AND state = 'WAITING'",
            mapOf("execution" to executionId),
        )
    }

    /** Extends the lease of an attempt that is still its producer's; the attempt with its new lease, or null when it is not. */
    fun renew(attempt: FillAttempt): FillAttempt? =
        db
            .query(
                """
                UPDATE result_fill_attempts a
                   SET lease_until = LEAST(a.deadline, clock_timestamp() + :leaseMs * INTERVAL '1 millisecond')
                  FROM result_fill_heads h, result_restore_state s
                 WHERE a.attempt_id = :attempt AND a.owner_id = :owner AND a.fence = :fence
                   AND a.state IN ('PRODUCING', 'PUBLISHING') AND a.lease_until > clock_timestamp()
                   AND h.restore_epoch = a.restore_epoch AND h.digest = a.digest AND h.current_attempt_id = a.attempt_id
                   AND s.restore_epoch = a.restore_epoch AND s.namespace_id = a.namespace_id AND s.mode = 'READY'
                RETURNING ${ResultFillRows.ATTEMPT_COLUMNS}
                """.trimIndent(),
                mapOf(
                    "attempt" to attempt.attemptId,
                    "owner" to attempt.ownerId,
                    "fence" to attempt.fence,
                    "leaseMs" to lease.toMillis(),
                ),
                ResultFillRows.ATTEMPT,
            ).singleOrNull()

    /**
     * Continues an attempt whose producer stopped renewing it: one new attempt under the next fence, for every execution
     * still waiting, with the original deadline. One that had been continued once already, or is past its deadline, ends
     * without a next one. Null when there was nothing to take over and nothing changed.
     */
    fun takeOver(
        expired: FillAttempt,
        ownerId: UUID,
    ): FillTakeover? =
        transition {
            rows.lockTargets(targetsOf(expired))
            rows.requireEpoch(expired.epoch, expired.namespaceId)
            val (head, attempt) = rows.lockAttempt(expired) ?: return@transition null
            when {
                attempt.state != FillAttemptState.PRODUCING || attempt.leased -> {
                    null
                }

                attempt.retryCount > 0 || attempt.deadlineLeftMs <= 0 -> {
                    rows.end(attempt, FillAttemptState.FAILED, attempt.lossReason())
                    if (head.currentAttemptId == attempt.attemptId) rows.point(head, null)
                    FillTakeover(next = null)
                }

                else -> {
                    FillTakeover(continueAttempt(attempt, ownerId))
                }
            }
        }

    /** Why an attempt nobody continues has no result: its time was up, or its producer was lost before that. */
    private fun FillAttempt.lossReason() = if (deadlineLeftMs <= 0) TIMED_OUT else ResultFailure.UNCONFIRMED

    private fun continueAttempt(
        expired: FillAttempt,
        ownerId: UUID,
    ): FillAttempt {
        rows.end(expired, FillAttemptState.SUPERSEDED, ResultFailure.UNCONFIRMED)
        val attemptId = UUID.randomUUID()
        val parameters =
            mapOf(
                "attempt" to attemptId,
                "from" to expired.attemptId,
                "fill" to UUID.randomUUID(),
                "owner" to ownerId,
                "leaseMs" to lease.toMillis(),
            )
        db.update(CONTINUE_SQL, parameters)
        db.update(
            """
            INSERT INTO result_purge_targets (workspace_id, target_hash, fill_id, attempt_id, retain_until)
            SELECT t.workspace_id, t.target_hash, a.fill_id, a.attempt_id, a.retain_until
              FROM result_purge_targets t JOIN result_fill_attempts a ON a.attempt_id = :attempt
             WHERE t.attempt_id = :from
            """.trimIndent(),
            parameters,
        )
        val next = requireNotNull(rows.attempt(attemptId))
        reassign(expired, next, next.evictionGeneration)
        return next
    }

    private fun targetsOf(attempt: FillAttempt): List<TrustedHash> =
        db.query(
            "SELECT target_hash FROM result_purge_targets WHERE attempt_id = :attempt",
            mapOf("attempt" to attempt.attemptId),
        ) { row, _ -> TrustedHash.stored(row.getBytes("target_hash")) }

    /**
     * Moves a producer's whole attempt to the result its run resolves to after its data generations changed. Null when
     * the attempt had been replaced before: it ends, and its waiters are told so.
     */
    fun replaceChurned(
        churned: FillAttempt,
        next: FillAdmission,
    ): FillTicket? =
        transition {
            rows.lockTargets(next.targets)
            rows.requireEpoch(churned.epoch, churned.namespaceId)
            val heads = rows.lockHeads(churned.epoch, listOf(churned.digest, next.digest))
            val attempt = rows.attempt(churned.attemptId)
            if (attempt == null || attempt.state != FillAttemptState.PRODUCING || attempt.ownerId != churned.ownerId) {
                return@transition null
            }
            val head = heads.getValue(churned.digest)
            if (head.currentAttemptId == attempt.attemptId) rows.point(head, null)
            if (attempt.retryCount > 0) {
                rows.end(attempt, FillAttemptState.FAILED, ResultFailure.CHURN)
                return@transition null
            }
            rows.end(attempt, FillAttemptState.SUPERSEDED, ResultFailure.CHURN)
            val remaining = next.copy(remaining = Duration.ofMillis(attempt.deadlineLeftMs))
            assign(remaining, heads.getValue(next.digest), retry = 1, except = attempt.attemptId)
                .also { reassign(attempt, it.attempt, it.minEvictionGeneration) }
        }

    /**
     * Assigns one waiter again after the outcome it was given could not serve it: the content it met was gone, or its
     * data generations moved. The finished attempt itself is never changed. [retry] is 0 for a waiter that only waited
     * for [from] to leave the slot and had no outcome of its own yet.
     */
    fun rejoin(
        from: FillAttempt,
        next: FillAdmission,
        retry: Int = 1,
    ): FillTicket? =
        transition {
            rows.lockTargets(next.targets)
            rows.requireEpoch(next.restore.epoch, next.restore.namespaceId)
            val head = rows.lockHeads(next.restore.epoch, listOf(from.digest, next.digest)).getValue(next.digest)
            if (!lockWaiting(from, next.executionId)) return@transition null
            val ticket = assign(next, head, retry = retry, except = from.attemptId)
            check(reassign(from, ticket.attempt, ticket.minEvictionGeneration, next.executionId) == 1)
            ticket
        }

    private fun lockWaiting(
        from: FillAttempt,
        executionId: UUID,
    ): Boolean =
        db
            .query(
                """
                SELECT 1 FROM result_waiters
                 WHERE execution_id = :execution AND attempt_id = :attempt AND state = 'WAITING'
                   FOR UPDATE
                """.trimIndent(),
                mapOf("execution" to executionId, "attempt" to from.attemptId),
            ) { row, _ -> row.getInt(1) }
            .isNotEmpty()

    /** Commits the exact fill and its one expiry, the point after which this attempt is never computed again. */
    fun beginPublication(
        producing: FillAttempt,
        expiresAt: Instant,
    ): PublicationVerdict =
        transition {
            if (!rows.epochOpen(producing.epoch, producing.namespaceId)) return@transition PublicationVerdict.LOST
            val (head, attempt) = rows.lockAttempt(producing) ?: return@transition PublicationVerdict.LOST
            val verdict = publicationVerdict(producing, attempt, head)
            if (verdict == PublicationVerdict.GRANTED) commitPublishing(attempt, expiresAt)
            verdict
        } ?: PublicationVerdict.LOST

    private fun publicationVerdict(
        producing: FillAttempt,
        attempt: FillAttempt,
        head: FillHead,
    ): PublicationVerdict =
        when {
            attempt.state != FillAttemptState.PRODUCING || !holdsLease(producing, attempt, head) -> PublicationVerdict.LOST
            rows.purged(attempt.fillId) -> PublicationVerdict.LOST
            attempt.evictionGeneration != head.evictionGeneration -> PublicationVerdict.CHURNED
            rows.waiting(attempt.attemptId) == 0L -> PublicationVerdict.ABANDONED
            else -> PublicationVerdict.GRANTED
        }

    private fun holdsLease(
        producing: FillAttempt,
        attempt: FillAttempt,
        head: FillHead,
    ): Boolean =
        attempt.leased && attempt.ownerId == producing.ownerId && attempt.fence == producing.fence &&
            head.currentAttemptId == producing.attemptId

    private fun commitPublishing(
        attempt: FillAttempt,
        expiresAt: Instant,
    ) {
        db.update(
            """
            UPDATE result_fill_attempts
               SET state = 'PUBLISHING', expires_at = :expires,
                   retain_until = GREATEST(retain_until, CAST(:expires AS timestamptz) + :keptMs * INTERVAL '1 millisecond')
             WHERE attempt_id = :attempt AND state = 'PRODUCING'
            """.trimIndent(),
            mapOf(
                "expires" to Timestamp.from(expiresAt),
                "keptMs" to KEPT_AFTER_EXPIRY.toMillis(),
                "attempt" to attempt.attemptId,
            ),
        )
    }

    /** Records a proven publication as the attempt's outcome. False when it was purged or ended meanwhile. */
    fun confirm(published: FillAttempt): Boolean =
        transition {
            rows.requireEpoch(published.epoch, published.namespaceId)
            val (head, attempt) = rows.lockAttempt(published) ?: return@transition false
            if (attempt.state == FillAttemptState.SUCCEEDED) return@transition true
            val confirmed =
                !rows.purged(attempt.fillId) && attempt.fence == published.fence &&
                    db.update(
                        "UPDATE result_fill_attempts SET state = 'SUCCEEDED' WHERE attempt_id = :attempt AND state = 'PUBLISHING'",
                        mapOf("attempt" to attempt.attemptId),
                    ) == 1
            val outdated = attempt.evictionGeneration != head.evictionGeneration
            if (outdated && head.currentAttemptId == attempt.attemptId) rows.point(head, null)
            confirmed
        } == true

    /** Whether the slot moved on from [attempt], so its pointer may not name it any more. */
    fun outdated(attempt: FillAttempt): Boolean =
        db
            .query(
                "SELECT current_attempt_id FROM result_fill_heads WHERE restore_epoch = :epoch AND digest = :digest",
                mapOf("epoch" to attempt.epoch, "digest" to attempt.digest.toBytes()),
            ) { row, _ -> row.getObject("current_attempt_id", UUID::class.java) == attempt.attemptId }
            .singleOrNull() != true

    /** Gives the lease of a computation this instance stops back at once, so another one can continue it. */
    fun release(attempt: FillAttempt) {
        db.update(
            """
            UPDATE result_fill_attempts SET lease_until = LEAST(lease_until, clock_timestamp())
             WHERE attempt_id = :attempt AND owner_id = :owner AND fence = :fence AND state = 'PRODUCING'
            """.trimIndent(),
            mapOf("attempt" to attempt.attemptId, "owner" to attempt.ownerId, "fence" to attempt.fence),
        )
    }

    /** [fail] for a computation that never reached its publication; one that did is settled by its manifest. */
    fun failProducing(
        attempt: FillAttempt,
        failure: ResultFailure,
    ): Boolean = endActive(attempt, failure) { it == FillAttemptState.PRODUCING }

    /** Ends an active attempt with [failure]; the waiters assigned to it are told the same code. */
    fun fail(
        attempt: FillAttempt,
        failure: ResultFailure,
    ): Boolean = endActive(attempt, failure) { it.active }

    private fun endActive(
        attempt: FillAttempt,
        failure: ResultFailure,
        endable: (FillAttemptState) -> Boolean,
    ): Boolean =
        transition {
            val (head, current) = rows.lockAttempt(attempt) ?: return@transition false
            if (!endable(current.state) || current.fence != attempt.fence) return@transition false
            if (head.currentAttemptId == current.attemptId) rows.point(head, null)
            rows.end(current, FillAttemptState.FAILED, failure)
        } == true

    /**
     * Settles one waiter that stops waiting, and only it. When it was the last one, the computation is ended under the
     * same lock, so nobody can join it any more.
     *
     * @return the attempt that was ended because of it.
     */
    fun leave(
        executionId: UUID,
        state: ResultWaiterState,
        failure: ResultFailure? = null,
    ): FillAttempt? =
        transition {
            val assigned = assignment(executionId)?.takeIf { it.state == ResultWaiterState.WAITING } ?: return@transition null
            val (head, attempt) = rows.lockAttempt(assigned.attempt) ?: return@transition null
            val left = settleWaiter(executionId, attempt.attemptId, state, failure)
            // Reassigned between the read and the lock: the waiter is settled wherever it is now.
            if (!left) return@transition leaveReassigned(executionId, state, failure)
            endIfAbandoned(head, attempt)
        }

    private fun leaveReassigned(
        executionId: UUID,
        state: ResultWaiterState,
        failure: ResultFailure?,
    ): FillAttempt? {
        val assigned = assignment(executionId)?.takeIf { it.state == ResultWaiterState.WAITING } ?: return null
        settleWaiter(executionId, assigned.attempt.attemptId, state, failure)
        return null
    }

    private fun endIfAbandoned(
        head: FillHead,
        attempt: FillAttempt,
    ): FillAttempt? {
        if (attempt.state != FillAttemptState.PRODUCING || rows.waiting(attempt.attemptId) > 0) return null
        rows.end(attempt, FillAttemptState.FAILED, ResultFailure.ABANDONED)
        if (head.currentAttemptId == attempt.attemptId) rows.point(head, null)
        return attempt
    }

    private fun settleWaiter(
        executionId: UUID,
        attemptId: UUID,
        state: ResultWaiterState,
        failure: ResultFailure?,
    ): Boolean =
        db.update(
            """
            UPDATE result_waiters SET state = :state, failure_code = :failure
             WHERE execution_id = :execution AND attempt_id = :attempt AND state = 'WAITING'
            """.trimIndent(),
            mapOf("state" to state.name, "failure" to failure?.stored, "execution" to executionId, "attempt" to attemptId),
        ) == 1

    /** Removes the waiter of a decision made for a parent execution: the parent may make another one. */
    fun releaseParent(executionId: UUID) {
        db.update("DELETE FROM result_waiters WHERE execution_id = :execution AND state <> 'BOUND'", mapOf("execution" to executionId))
    }

    /**
     * Binds a waiter to the outcome it was assigned: its terminal status, its reference (V74) and its `BOUND` state in
     * one transaction, once.
     */
    fun bind(
        binding: ExecutionResultBinding,
        success: BoundSuccess,
    ): WaiterBinding =
        try {
            transition { bindLocked(binding, success) } ?: WaiterBinding.REFUSED
        } catch (_: WaiterBindingRefusedException) {
            WaiterBinding.REFUSED
        }

    private fun bindLocked(
        binding: ExecutionResultBinding,
        success: BoundSuccess,
    ): WaiterBinding {
        val reference = binding.reference as ResultReference.Reusable
        val assigned =
            assignment(binding.executionId)?.takeIf { rows.epochOpen(it.attempt.epoch, it.attempt.namespaceId) }
                ?: return WaiterBinding.REFUSED
        val (_, attempt) = rows.lockAttempt(assigned.attempt) ?: return WaiterBinding.REFUSED
        val usable =
            attempt.state == FillAttemptState.SUCCEEDED && attempt.reference == reference &&
                attempt.evictionGeneration >= assigned.minEvictionGeneration && !rows.purged(attempt.fillId)
        if (!usable || !bindWaiter(binding.executionId, attempt)) {
            return WaiterBinding.REFUSED
        }
        val expiresAt = minOf(binding.expiresAt, requireNotNull(attempt.expiresAt))
        // The row ended some other way first: the waiter must not read as bound, so the whole transaction goes.
        if (!bindings.bindSuccess(binding.copy(expiresAt = expiresAt), success)) throw WaiterBindingRefusedException()
        return WaiterBinding.BOUND
    }

    private fun bindWaiter(
        executionId: UUID,
        attempt: FillAttempt,
    ): Boolean =
        db.update(
            """
            UPDATE result_waiters SET state = 'BOUND'
             WHERE execution_id = :execution AND attempt_id = :attempt AND state = 'WAITING'
               AND min_eviction_generation <= :attemptGeneration
            """.trimIndent(),
            mapOf("execution" to executionId, "attempt" to attempt.attemptId, "attemptGeneration" to attempt.evictionGeneration),
        ) == 1

    /** The pins of the executions waiting for [attemptId], the first [MAX_WAITERS_ASKED] by age. */
    fun waitingPins(attemptId: UUID): Map<UUID, ResultAccessPins> =
        db
            .query(
                """
                SELECT execution_id, original_context_json::TEXT AS context FROM result_waiters
                 WHERE attempt_id = :attempt AND state = 'WAITING' ORDER BY deadline, execution_id LIMIT $MAX_WAITERS_ASKED
                """.trimIndent(),
                mapOf("attempt" to attemptId),
            ) { row, _ ->
                row.getObject("execution_id", UUID::class.java) to
                    ExecutorJson.mapper.readValue(row.getString("context"), ResultAccessPins::class.java)
            }.toMap()

    internal companion object {
        /** Attempts, targets and markers stay one day past the content's own expiry. */
        val KEPT_AFTER_EXPIRY: Duration = Duration.ofDays(1)

        const val MAX_WAITERS_ASKED = 100

        private val TIMED_OUT = ResultFailure(PipelineErrorCodes.Execution.TIMEOUT)

        /** Content with less left than this is a miss. */
        const val MIN_LIFETIME_MS = 1_000L

        private val CONTINUE_SQL =
            """
            WITH old AS (
                SELECT * FROM result_fill_attempts WHERE attempt_id = :from
            ), head AS (
                UPDATE result_fill_heads h SET fence = h.fence + 1, current_attempt_id = :attempt
                  FROM old WHERE h.restore_epoch = old.restore_epoch AND h.digest = old.digest
                RETURNING h.fence, h.eviction_generation
            )
            INSERT INTO result_fill_attempts (
                attempt_id, restore_epoch, namespace_id, digest, workspace_id, scope_hash, fill_id, fence,
                eviction_generation, owner_id, lease_until, deadline, retry_count, state, retain_until)
            SELECT :attempt, old.restore_epoch, old.namespace_id, old.digest, old.workspace_id, old.scope_hash, :fill, head.fence,
                   head.eviction_generation, :owner,
                   LEAST(old.deadline, clock_timestamp() + :leaseMs * INTERVAL '1 millisecond'), old.deadline, 1, 'PRODUCING',
                   old.retain_until
              FROM old, head
            """.trimIndent()
    }
}

/** The execution's row ended before its waiter could be bound; rolls the binding transaction back. */
internal class WaiterBindingRefusedException : RuntimeException("the execution ended before its result was bound")

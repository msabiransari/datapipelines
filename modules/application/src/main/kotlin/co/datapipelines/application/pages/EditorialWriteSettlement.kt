package co.datapipelines.application.pages

import co.datapipelines.pages.ContentOperationReceipt
import co.datapipelines.pages.ContentStoreBinding
import co.datapipelines.pages.ContentStoreJournal
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.EditorialRecordRepository
import co.datapipelines.pages.EditorialSqlDeadlines
import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.ParticipantMarkers
import co.datapipelines.pages.RecordCommand
import co.datapipelines.pages.RecordMutationReceipt
import co.datapipelines.pages.StoreRole
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.WorkspaceJournal
import co.datapipelines.pages.WorkspaceReceipt
import co.datapipelines.pages.WorkspaceReservation
import co.datapipelines.pages.cancelledMarker
import co.datapipelines.pages.witness.WitnessHeadChangedException
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.typesystem.DatapipelinesException
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import org.springframework.transaction.support.TransactionOperations
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Handles post-deadline witness/metadata/content settlement proof, cancellation settlement,
 * metadata/witness completion, and bounded content/metadata transactions for [EditorialRecordService].
 */
@Suppress("LongParameterList")
internal class EditorialWriteSettlement(
    private val continuity: WorkspaceContinuity,
    private val authority: WorkspaceAuthority,
    private val transaction: TransactionOperations,
    private val jdbc: JdbcOperations,
    private val contentStores: SiteContentStoreService,
) {
    fun readBackAppliedReceipt(
        binding: ContentStoreBinding,
        contentReceipt: ContentOperationReceipt,
        command: RecordCommand,
        deadlineNanos: Long,
    ): RecordMutationReceipt {
        val recId = contentReceipt.recordId ?: unavailable()
        val pubRev =
            contentStores.storePools().withConnection(binding.bindingId, StoreRole.WRITER, remainingMs(deadlineNanos)) { db ->
                resolvePublishedPointer(db, binding, command, contentReceipt)
            }
        return RecordMutationReceipt(recId, contentReceipt.resultRevision ?: unavailable(), pubRev)
    }

    @Suppress("TooGenericExceptionCaught")
    fun checkPreSettledAfterDeadline(
        reservation: WorkspaceReservation,
        binding: ContentStoreBinding,
        deadlineNanos: Long,
        originalDeadlineMs: Long,
        command: RecordCommand,
        beforeDisclosure: () -> Unit,
    ): RecordMutationReceipt? {
        if (TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()) > 0L) return null
        val scope = reservation.target.metadata.scope
        val observed = observeStable(scope)
        if (observed.state == WorkspacePrefix.State.HELD) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_RECOVERY_HOLD, "Workspace admission held")
        }
        if (observed.state == WorkspacePrefix.State.PENDING && observed.pending == reservation) {
            unavailable()
        }
        val witnessed = observed.settledOutcome(reservation) ?: unavailable()
        val probeBudgetMs = minOf(POST_DEADLINE_PROBE_MS, originalDeadlineMs.coerceAtLeast(1L))
        val probeDeadline = deadlineNanos(probeBudgetMs)
        val metaReceipt =
            try {
                localBounded(probeDeadline) { db ->
                    listOfNotNull(WorkspaceJournal(db).readback(scope, reservation.operationId))
                }.singleOrNull()
            } catch (_: Exception) {
                null
            } ?: unavailable()
        val (contentReceipt, publishedRev) =
            try {
                probeContentSettlement(binding, reservation.operationId, command, probeDeadline)
            } catch (_: Exception) {
                null
            } ?: unavailable()
        beforeDisclosure()
        return evaluateSettledProof(reservation, witnessed, metaReceipt, contentReceipt, publishedRev)
    }

    private fun probeContentSettlement(
        binding: ContentStoreBinding,
        operationId: UUID,
        command: RecordCommand,
        probeDeadline: Long,
    ): Pair<ContentOperationReceipt, Long?>? =
        contentStores.storePools().withConnection(binding.bindingId, StoreRole.WRITER, remainingMs(probeDeadline)) { db ->
            val prevAuto = db.autoCommit
            val prevReadOnly = db.isReadOnly
            db.autoCommit = false
            db.isReadOnly = true
            try {
                EditorialSqlDeadlines.applyStatementTimeout(db, remainingMs(probeDeadline))
                val op = ContentStoreJournal(db, binding.schemaName).readOperation(operationId)
                val pubRev =
                    op?.takeIf { it.outcome == OperationOutcome.COMMITTED }?.let {
                        resolvePublishedPointer(
                            db,
                            binding,
                            command,
                            it,
                        )
                    }
                db.rollback()
                op?.let { it to pubRev }
            } finally {
                runCatching { db.rollback() }
                runCatching { db.isReadOnly = prevReadOnly }
                runCatching { db.autoCommit = prevAuto }
            }
        }

    private fun resolvePublishedPointer(
        db: Connection,
        binding: ContentStoreBinding,
        command: RecordCommand,
        receipt: ContentOperationReceipt,
    ): Long? {
        if (command !is RecordCommand.Publish && command !is RecordCommand.Replace) return null
        val recordId = receipt.recordId ?: unavailable()
        val pointers = EditorialRecordRepository(db, binding.schemaName).readRevisionPointers(recordId) ?: unavailable()
        if (pointers.edit == receipt.resultRevision) {
            return if (command is RecordCommand.Publish) pointers.published ?: unavailable() else pointers.published
        }
        val result = receipt.resultRevision ?: unavailable()
        if (command is RecordCommand.Publish && pointers.working == 1L && pointers.edit > result) {
            return 1L
        }
        unavailable()
    }

    private fun provesCancellation(
        reservation: WorkspaceReservation,
        metaReceipt: WorkspaceReceipt,
        contentReceipt: ContentOperationReceipt,
    ): Boolean {
        val priorContent = checkNotNull(reservation.predecessor.markers.content)
        val noEffect = contentReceipt.recordId == null && contentReceipt.resultRevision == null && contentReceipt.refusalCode == null
        val cancelledMarkers = metaReceipt.metadata == reservation.cancelledMarker() && contentReceipt.committedEpoch == priorContent.epoch
        return noEffect && cancelledMarkers
    }

    private fun verifyProofIdentity(
        reservation: WorkspaceReservation,
        metaReceipt: WorkspaceReceipt,
        contentReceipt: ContentOperationReceipt,
    ) {
        val targetSeq = reservation.target.metadata.committedSequence
        val idsMatch =
            metaReceipt.operationId == reservation.operationId &&
                contentReceipt.operationId == reservation.operationId &&
                metaReceipt.metadata.committedSequence == targetSeq &&
                contentReceipt.reservedSequence == targetSeq
        if (!idsMatch) unavailable()
    }

    private fun evaluateSettledProof(
        reservation: WorkspaceReservation,
        witnessed: OperationOutcome,
        metaReceipt: WorkspaceReceipt,
        contentReceipt: ContentOperationReceipt,
        publishedRev: Long?,
    ): RecordMutationReceipt {
        verifyProofIdentity(reservation, metaReceipt, contentReceipt)
        val targetContent = checkNotNull(reservation.target.content)
        val allCancelled =
            witnessed == OperationOutcome.CANCELLED &&
                metaReceipt.outcome == OperationOutcome.CANCELLED &&
                contentReceipt.outcome == OperationOutcome.CANCELLED
        if (allCancelled && provesCancellation(reservation, metaReceipt, contentReceipt)) {
            contentConflict("Record write reservation was cancelled")
        }
        val allCommitted =
            witnessed == OperationOutcome.COMMITTED &&
                metaReceipt.outcome == OperationOutcome.COMMITTED &&
                contentReceipt.outcome == OperationOutcome.COMMITTED
        val markersCommitted =
            metaReceipt.metadata == reservation.target.metadata &&
                contentReceipt.committedEpoch == targetContent.epoch
        if (!allCommitted || !markersCommitted) unavailable()
        if (contentReceipt.refusalCode != null) unavailable()
        return RecordMutationReceipt(
            id = contentReceipt.recordId ?: unavailable(),
            editRevision = contentReceipt.resultRevision ?: unavailable(),
            publishedRevision = publishedRev,
        )
    }

    fun observeStable(scope: ContinuityScope): WorkspacePrefix {
        repeat(WITNESS_RETRY_ATTEMPTS) {
            try {
                return continuity.observe(scope)
            } catch (_: WitnessHeadChangedException) {
                Thread.sleep(POLL_MS)
            }
        }
        return continuity.observe(scope)
    }

    fun settleCancellation(
        reservation: WorkspaceReservation,
        binding: ContentStoreBinding,
        deadlineNanos: Long,
        hooks: EditorialHooks,
    ) {
        val scope = reservation.target.metadata.scope
        val control = observeStable(scope)
        if (control.state != WorkspacePrefix.State.PENDING || control.pending != reservation) return
        val contentReceipt =
            withContentTx(binding.bindingId, deadlineNanos) { db ->
                ContentStoreJournal(db, binding.schemaName).recover(reservation)
            }
        hooks.afterOwningCancelCommit(reservation)
        finishMetadataAndWitness(reservation, contentReceipt.outcome, deadlineNanos, hooks, isCancel = true)
    }

    fun finishMetadataAndWitness(
        reservation: WorkspaceReservation,
        outcome: OperationOutcome,
        deadlineNanos: Long,
        hooks: EditorialHooks,
        isCancel: Boolean,
    ) {
        val scope = reservation.target.metadata.scope
        val control = observeStable(scope)
        if (control.state != WorkspacePrefix.State.PENDING || control.pending != reservation) return
        val metaReceipt =
            localBounded(deadlineNanos) { db ->
                if (outcome == OperationOutcome.CANCELLED) {
                    WorkspaceJournal(db).recover(reservation, control.deployment.fence)
                } else {
                    WorkspaceJournal(db).write(reservation, control.deployment.fence) { null }
                }
            }
        if (isCancel) hooks.afterPeerCancelCommit(reservation) else hooks.afterMetadataCommit(reservation)
        val settledContent =
            if (metaReceipt.outcome == OperationOutcome.CANCELLED) {
                checkNotNull(reservation.predecessor.markers.content)
                    .copy(committedSequence = reservation.target.metadata.committedSequence)
            } else {
                checkNotNull(reservation.target.content)
            }
        settleIfPending(reservation, metaReceipt, settledContent)
        hooks.afterWitnessReady(reservation)
    }

    @Suppress("TooGenericExceptionCaught")
    private fun settleIfPending(
        reservation: WorkspaceReservation,
        metaReceipt: WorkspaceReceipt,
        settledContent: co.datapipelines.pages.ContentMarker,
    ) {
        val scope = reservation.target.metadata.scope
        val latest = observeStable(scope)
        if (latest.state != WorkspacePrefix.State.PENDING || latest.pending != reservation) return
        try {
            authority.settle(latest, metaReceipt, ParticipantMarkers(metaReceipt.metadata, settledContent))
        } catch (_: Exception) {
            val after = observeStable(scope)
            if (after.state == WorkspacePrefix.State.PENDING && after.pending == reservation) unavailable()
        }
    }

    @Suppress("TooGenericExceptionCaught")
    fun tryReserveContentWrite(
        before: WorkspacePrefix,
        operationId: UUID,
        deadlineNanos: Long,
        hooks: EditorialHooks,
    ): WorkspaceReservation? {
        val beforeMarkers = checkNotNull(before.markers)
        val beforeMeta = beforeMarkers.metadata
        val beforeContent = checkNotNull(beforeMarkers.content)
        val nextSeq = Math.incrementExact(beforeMeta.committedSequence)
        val nextMeta = beforeMeta.copy(committedSequence = nextSeq, epoch = Math.incrementExact(beforeMeta.epoch))
        val nextContent = beforeContent.copy(committedSequence = nextSeq, epoch = Math.incrementExact(beforeContent.epoch))
        return try {
            authority.reserve(before, operationId, ParticipantMarkers(nextMeta, nextContent))
        } catch (_: Exception) {
            hooks.onPendingWait()
            if (System.nanoTime() >= deadlineNanos) unavailable()
            Thread.sleep(POLL_MS)
            null
        }
    }

    @Suppress("TooGenericExceptionCaught")
    fun <T> withContentTx(
        bindingId: UUID,
        deadlineNanos: Long,
        work: (Connection) -> T,
    ): T {
        val checkoutMs = remainingMs(deadlineNanos)
        return try {
            contentStores.storePools().withConnection(bindingId, StoreRole.WRITER, checkoutMs) { db ->
                db.autoCommit = false
                var committed = false
                try {
                    EditorialSqlDeadlines.applyTransactionDeadlines(db, remainingMs(deadlineNanos))
                    val result = work(db)
                    db.commit()
                    committed = true
                    result
                } finally {
                    if (!committed) runCatching { db.rollback() }
                    db.autoCommit = true
                }
            }
        } catch (failure: Exception) {
            if (EditorialSqlDeadlines.isPgTimeout(failure)) unavailable()
            throw failure
        }
    }

    @Suppress("TooGenericExceptionCaught")
    fun <T : Any> localBounded(
        deadlineNanos: Long,
        work: (Connection) -> T,
    ): T =
        try {
            local { db ->
                EditorialSqlDeadlines.applyTransactionDeadlines(db, remainingMs(deadlineNanos))
                work(db).also { remainingMs(deadlineNanos) }
            }
        } catch (failure: Exception) {
            if (EditorialSqlDeadlines.isPgTimeout(failure)) unavailable()
            throw failure
        }

    fun deadlineNanos(deadlineMs: Long): Long = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(deadlineMs.coerceAtLeast(1L))

    fun remainingMs(deadlineNanos: Long): Long {
        val left = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
        if (left <= 0L) unavailable()
        return left
    }

    fun sleepOrUnavailable(deadlineNanos: Long) {
        if (System.nanoTime() >= deadlineNanos) unavailable()
        Thread.sleep(POLL_MS)
    }

    fun unavailable(): Nothing = throw DatapipelinesException(PagesErrorCodes.PAGE_UNAVAILABLE, "Workspace admission unavailable")

    fun contentConflict(message: String): Nothing = throw DatapipelinesException(PagesErrorCodes.CONTENT_CONFLICT, message)

    private fun <T : Any> local(work: (Connection) -> T): T =
        checkNotNull(transaction.execute { checkNotNull(jdbc.execute(ConnectionCallback(work))) })

    private companion object {
        const val POST_DEADLINE_PROBE_MS = 250L
        const val POLL_MS = 10L
        const val WITNESS_RETRY_ATTEMPTS = 5
    }
}

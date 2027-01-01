package co.datapipelines.application.oauth

import co.datapipelines.application.transition.OauthClosureCommand
import co.datapipelines.application.transition.OauthClosureDigests
import co.datapipelines.application.transition.OauthClosureIdentity
import co.datapipelines.application.transition.OauthClosureWorker
import co.datapipelines.auth.AuditEventSink
import co.datapipelines.auth.oauth.IssuerKeyAction
import co.datapipelines.auth.oauth.IssuerKeyCommandRow
import co.datapipelines.auth.oauth.IssuerKeyCommandState
import co.datapipelines.auth.oauth.IssuerKeyProgress
import co.datapipelines.auth.oauth.IssuerKeyRow
import co.datapipelines.auth.oauth.IssuerKeyState
import co.datapipelines.auth.oauth.NewOauthReceipt
import co.datapipelines.auth.oauth.OauthOrigin
import co.datapipelines.auth.oauth.OauthRevocationRepository
import co.datapipelines.auth.oauth.OauthTrigger
import co.datapipelines.auth.oauth.PreparedIssuerKey
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionException
import org.springframework.transaction.support.TransactionTemplate
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

/** One side of the applier: its stores and the worker that settles the writes a revoked key had admitted. */
internal class IssuerKeyApplierSide(
    val stores: IssuerKeySide,
    val receipts: OauthRevocationRepository,
    val worker: OauthClosureWorker,
)

/**
 * Applies accepted issuer-key commands (#1239 §A.4). One metadata transaction takes the command, the issuer row and the key,
 * in that order, and commits the whole change; the fences of a revoked key are advanced right after it, through the same
 * receipt, because they are locked before any issuer row. A crash between the two leaves a durable receipt the next tick
 * finishes, and the key is refused in the meantime because every use reads its state.
 */
internal class IssuerKeyCommandApplier(
    private val deploymentId: UUID,
    private val sides: List<IssuerKeyApplierSide>,
    private val digests: OauthClosureDigests,
    transactionManager: PlatformTransactionManager,
    private val audit: AuditEventSink,
    private val limits: IssuerKeyLimits = IssuerKeyLimits(),
) {
    private val tx = TransactionTemplate(transactionManager).apply { timeout = BOUND_SECONDS }

    fun runOnce(): IssuerKeyReport {
        val deadline = System.nanoTime() + limits.budget.toNanos()
        return sides.fold(IssuerKeyReport()) { report, side -> report + runSide(side, deadline) }
    }

    private fun runSide(
        side: IssuerKeyApplierSide,
        deadline: Long,
    ): IssuerKeyReport {
        val due = guarded { inTransaction { side.stores.commands.pending(limits.commandsPerRun) } } ?: return IssuerKeyReport(failed = 1)
        return due
            .takeWhile { System.nanoTime() < deadline }
            .fold(IssuerKeyReport()) { report, id -> report + (guarded { advance(side, id) } ?: IssuerKeyReport(failed = 1)) }
    }

    private fun advance(
        side: IssuerKeyApplierSide,
        commandId: UUID,
    ): IssuerKeyReport {
        val before = side.stores.commands.find(commandId) ?: return IssuerKeyReport()
        val replacement = if (before.progress == IssuerKeyProgress.KEY_APPLIED) null else prepare(side)
        inTransaction {
            side.stores.commands
                .takePending(commandId)
                ?.let { change(side, it, replacement) }
        }
        settle(side, commandId)
        return reportOf(side.stores.commands.find(commandId))
    }

    /** A failed preparation is not an outage of the denial: a revoke goes ahead and owes its replacement. */
    @Suppress("TooGenericExceptionCaught")
    private fun prepare(side: IssuerKeyApplierSide): PreparedIssuerKey? =
        try {
            side.stores.factory.prepare()
        } catch (e: RuntimeException) {
            LOG.warn("event=auth.issuer_key_preparation_failed side={} cause={}", side.stores.side.namespace, e.javaClass.simpleName)
            null
        }

    private fun change(
        side: IssuerKeyApplierSide,
        command: IssuerKeyCommandRow,
        replacement: PreparedIssuerKey?,
    ) {
        side.stores.keys.lockIssuer(exclusive = true)
        val key = side.stores.keys.find(command.targetKid, forUpdate = true)
        val refusal = refusalOf(command, key)
        when {
            command.progress == IssuerKeyProgress.KEY_APPLIED -> Unit
            refusal != null || key == null -> conflict(side, command, refusal ?: REASON_KEY_CHANGED)
            command.progress == IssuerKeyProgress.REPLACEMENT_DUE -> replacement?.let { replace(side, command, key, it) }
            command.action == IssuerKeyAction.ROTATE -> replacement?.let { rotate(side, command, key, it) }
            else -> revoke(side, command, key, replacement)
        }
    }

    /** The stored acceptance must still be this deployment's own, and its key exactly where the command expects it. */
    private fun refusalOf(
        command: IssuerKeyCommandRow,
        key: IssuerKeyRow?,
    ): String? =
        when {
            command.deploymentId != deploymentId || !authentic(command) -> REASON_ACCEPTANCE
            key == null || !key.currentRestore -> REASON_KEY_CHANGED
            command.progress == IssuerKeyProgress.REPLACEMENT_DUE -> replacementRefusal(command, key)
            key.revision != command.expectedKeyRevision -> REASON_KEY_CHANGED
            key.state == IssuerKeyState.SIGNING -> null
            key.state == IssuerKeyState.VERIFYING && command.action == IssuerKeyAction.REVOKE -> null
            else -> REASON_KEY_CHANGED
        }

    private fun replacementRefusal(
        command: IssuerKeyCommandRow,
        key: IssuerKeyRow,
    ): String? = if (key.state == IssuerKeyState.RETIRED && key.revision == command.resultKeyRevision) null else REASON_SUPERSEDED

    private fun authentic(command: IssuerKeyCommandRow): Boolean {
        val side = sides.firstOrNull { it.stores.side.jwtType == command.jwtType }?.stores?.side ?: return false
        val expected =
            when (command.action) {
                IssuerKeyAction.ROTATE -> {
                    IssuerKeyCommand.Rotate(
                        command.commandId,
                        command.deploymentId,
                        side,
                        command.targetKid,
                        command.expectedKeyRevision,
                        command.reasonCode,
                    )
                }

                IssuerKeyAction.REVOKE -> {
                    IssuerKeyCommand.Revoke(
                        command.commandId,
                        command.deploymentId,
                        side,
                        command.targetKid,
                        command.expectedKeyRevision,
                        command.reasonCode,
                    )
                }
            }
        return MessageDigest.isEqual(expected.digest(), command.commandDigest)
    }

    private fun rotate(
        side: IssuerKeyApplierSide,
        command: IssuerKeyCommandRow,
        key: IssuerKeyRow,
        replacement: PreparedIssuerKey,
    ) {
        changed(side.stores.keys.rotateOut(key.kid))
        side.stores.keys.insertSigner(replacement)
        changed(
            side.stores.commands.keyApplied(command.commandId, IssuerKeyProgress.KEY_APPLIED, key.revision + 1, replacement.kid, null),
        )
        changed(side.stores.commands.finish(command.commandId, IssuerKeyCommandState.APPLIED, reason = null))
        audited(IssuerKeyAudit.ROTATED, side, command, replacement.kid)
    }

    private fun revoke(
        side: IssuerKeyApplierSide,
        command: IssuerKeyCommandRow,
        key: IssuerKeyRow,
        replacement: PreparedIssuerKey?,
    ) {
        changed(side.stores.keys.revoke(key.kid))
        val receipt = side.receipts.openOrLock(receiptOf(side, command)).id
        val needsSigner = key.state == IssuerKeyState.SIGNING
        val next = replacement?.takeIf { needsSigner }
        next?.let(side.stores.keys::insertSigner)
        val progress = if (needsSigner && next == null) IssuerKeyProgress.REPLACEMENT_DUE else IssuerKeyProgress.KEY_APPLIED
        changed(side.stores.commands.keyApplied(command.commandId, progress, key.revision + 1, next?.kid, receipt))
        audited(IssuerKeyAudit.REVOKED, side, command, next?.kid)
    }

    /** Installs the one replacement a revoke still owes, unless another signer took its place meanwhile. */
    private fun replace(
        side: IssuerKeyApplierSide,
        command: IssuerKeyCommandRow,
        key: IssuerKeyRow,
        replacement: PreparedIssuerKey,
    ) {
        if (side.stores.keys.currentSigner() != null) return conflict(side, command, REASON_SUPERSEDED)
        side.stores.keys.insertSigner(replacement)
        changed(
            side.stores.commands.keyApplied(
                command.commandId,
                IssuerKeyProgress.KEY_APPLIED,
                key.revision,
                replacement.kid,
                command.revocationId,
            ),
        )
        audited(IssuerKeyAudit.REPLACED, side, command, replacement.kid)
    }

    private fun receiptOf(
        side: IssuerKeyApplierSide,
        command: IssuerKeyCommandRow,
    ): NewOauthReceipt {
        val key = digests.receiptKey(side.stores.side, OauthTrigger.SIGNING_KEY_RETIREMENT, listOf(command.commandId.toString()))
        val origin = listOf("host", command.operatorRef, HexFormat.of().formatHex(command.commandDigest))
        return NewOauthReceipt(
            id = OauthClosureCommand.receiptId(key),
            trigger = OauthTrigger.SIGNING_KEY_RETIREMENT,
            commandKey = key.bytes(),
            commandDigest = digests.originDigest(origin).bytes(),
            origin = OauthOrigin("host", operatorRef = command.operatorRef),
            correlationId = command.correlationId,
        )
    }

    /** Advances the revoked key's fences and finishes the command once every write it had admitted is settled. */
    private fun settle(
        side: IssuerKeyApplierSide,
        commandId: UUID,
    ) {
        val row = side.stores.commands.find(commandId) ?: return
        val receiptId = row.revocationId
        if (row.state != IssuerKeyCommandState.PENDING || receiptId == null) return
        side.worker.runReceipt(receiptId)
        val settled = side.receipts.find(receiptId)?.state == OauthRevocationRepository.STATE_SETTLED
        if (settled && row.progress == IssuerKeyProgress.KEY_APPLIED) {
            inTransaction { side.stores.commands.finish(commandId, IssuerKeyCommandState.APPLIED, reason = null) }
        }
    }

    private fun conflict(
        side: IssuerKeyApplierSide,
        command: IssuerKeyCommandRow,
        reason: String,
    ) {
        changed(side.stores.commands.finish(command.commandId, IssuerKeyCommandState.CONFLICT, reason))
        audited(IssuerKeyAudit.CONFLICT, side, command, replacementKid = null, reason)
    }

    private fun audited(
        event: String,
        side: IssuerKeyApplierSide,
        command: IssuerKeyCommandRow,
        replacementKid: String?,
        reason: String = command.reasonCode,
    ) = audit.log(
        event = event,
        details =
            mapOf(
                "command_id" to command.commandId.toString(),
                "side" to side.stores.side.namespace,
                "kid" to command.targetKid,
                "replacement_kid" to replacementKid,
                "reason_code" to reason,
                "host_operator" to command.operatorRef,
                "executor" to OauthClosureIdentity.executor(side.stores.side),
                "correlation_id" to command.correlationId,
            ),
    )

    private fun reportOf(row: IssuerKeyCommandRow?): IssuerKeyReport =
        when (row?.state) {
            IssuerKeyCommandState.APPLIED -> IssuerKeyReport(applied = 1)
            IssuerKeyCommandState.CONFLICT -> IssuerKeyReport(conflicts = 1)
            IssuerKeyCommandState.PENDING -> IssuerKeyReport(waiting = 1)
            null -> IssuerKeyReport()
        }

    private fun changed(rows: Int) = check(rows == 1) { "a locked issuer key change writes its one row" }

    private fun <T> inTransaction(block: () -> T): T? = tx.execute { block() }

    /** A metadata failure leaves the command pending for the next tick. */
    private fun <T : Any> guarded(block: () -> T?): T? =
        try {
            block()
        } catch (e: DataAccessException) {
            deferred(e)
        } catch (e: TransactionException) {
            deferred(e)
        }

    private fun <T : Any> deferred(cause: RuntimeException): T? {
        LOG.warn("event=auth.issuer_key_command_deferred cause={}", cause.javaClass.simpleName)
        return null
    }

    companion object {
        const val REASON_ACCEPTANCE = "acceptance_mismatch"
        const val REASON_KEY_CHANGED = "key_changed"
        const val REASON_SUPERSEDED = "superseded"
        private const val BOUND_SECONDS = 2
        private val LOG = LoggerFactory.getLogger(IssuerKeyCommandApplier::class.java)
    }
}

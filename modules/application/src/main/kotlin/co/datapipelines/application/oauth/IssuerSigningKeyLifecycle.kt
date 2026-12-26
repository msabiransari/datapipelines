package co.datapipelines.application.oauth

import co.datapipelines.auth.AuditEventSink
import co.datapipelines.auth.oauth.IssuerKeyCommandRepository
import co.datapipelines.auth.oauth.IssuerKeyCommandRow
import co.datapipelines.auth.oauth.IssuerKeyCommandState
import co.datapipelines.auth.oauth.IssuerKeyFactory
import co.datapipelines.auth.oauth.IssuerKeyProgress
import co.datapipelines.auth.oauth.IssuerSigningKeyRepository
import co.datapipelines.auth.oauth.NewIssuerKeyCommand
import co.datapipelines.auth.oauth.OauthSide
import org.springframework.dao.DataAccessException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionException
import org.springframework.transaction.support.TransactionTemplate
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

/** The issuer-key stores of one installed side. Without Business there is none for it, and its commands are refused. */
class IssuerKeySide(
    val keys: IssuerSigningKeyRepository,
    val commands: IssuerKeyCommandRepository,
    val factory: IssuerKeyFactory,
) {
    val side: OauthSide get() = keys.side

    init {
        require(keys.side == commands.side) { "an issuer key and its commands are stored on one side" }
    }
}

/**
 * The host-only lifecycle of the issuer signing keys (#1239 §A.4, owner ruling R5-1). #1328 exposes it as a host command;
 * no route, screen, tool or member permission reaches it.
 *
 * [submit] and [status] need the primary only and run in the host's own process. [applyPending] works through the accepted
 * commands in a running application and is inactive without its write-recovery runtime. Acceptance is the authority
 * decision for that one request: evidence that expires afterwards neither cancels nor changes it.
 */
class IssuerSigningKeyLifecycle internal constructor(
    private val deploymentId: UUID,
    sides: List<IssuerKeySide>,
    private val verifier: IssuerKeyAuthorityVerifier,
    transactionManager: PlatformTransactionManager,
    private val audit: AuditEventSink,
    private val applier: IssuerKeyCommandApplier?,
) {
    /** The host process's lifecycle: it accepts and reports commands and applies none. */
    constructor(
        deploymentId: UUID,
        sides: List<IssuerKeySide>,
        verifier: IssuerKeyAuthorityVerifier,
        transactionManager: PlatformTransactionManager,
        audit: AuditEventSink,
    ) : this(deploymentId, sides, verifier, transactionManager, audit, applier = null)

    private val stores = sides.associateBy { it.side }
    private val tx = TransactionTemplate(transactionManager).apply { timeout = BOUND_SECONDS }

    val isActive: Boolean get() = applier != null

    /** Accepts [command] once, under evidence judged by the primary's clock in the accepting transaction. */
    fun submit(
        command: IssuerKeyCommand,
        authority: IssuerKeyAuthority,
        correlationId: String,
    ): IssuerKeyOutcome =
        authorized(command, authority) { side, operator, now ->
            when {
                side.commands.find(command.commandId) == null && side.keys.find(command.targetKid) == null -> {
                    IssuerKeyOutcome.Denied(REASON_KEY_UNKNOWN)
                }

                else -> {
                    if (side.commands.accept(
                            accepted(command, operator, now, correlationId),
                        )
                    ) {
                        auditAccepted(command, operator, correlationId)
                    }
                    stored(side, command, operator)
                }
            }
        }

    /** Reports the stored outcome of [command] to the operator who owns it; it never accepts anything. */
    fun status(
        command: IssuerKeyCommand,
        authority: IssuerKeyAuthority,
    ): IssuerKeyOutcome = authorized(command, authority) { side, operator, _ -> stored(side, command, operator) }

    /** One bounded batch of accepted commands; a no-op without a write-recovery runtime. */
    fun applyPending(): IssuerKeyReport = applier?.runOnce() ?: IssuerKeyReport()

    private fun authorized(
        command: IssuerKeyCommand,
        authority: IssuerKeyAuthority,
        block: (IssuerKeySide, VerifiedHostOperator, Instant) -> IssuerKeyOutcome,
    ): IssuerKeyOutcome {
        val side = stores[command.side] ?: return IssuerKeyOutcome.Denied(REASON_SIDE_DISABLED)
        return try {
            requireNotNull(
                tx.execute {
                    val now = side.commands.primaryNow()
                    val operator = verifier.verify(authority, command, now)
                    if (operator == null || !covers(operator, command, now)) {
                        IssuerKeyOutcome.Denied(REASON_EVIDENCE)
                    } else {
                        block(side, operator, now)
                    }
                },
            ) { "a key command has an outcome" }
        } catch (_: DataAccessException) {
            IssuerKeyOutcome.Unavailable(REASON_METADATA)
        } catch (_: TransactionException) {
            IssuerKeyOutcome.Unavailable(REASON_METADATA)
        }
    }

    /** Every field the evidence states is compared here again, so a verifier that checks less cannot widen a command. */
    private fun covers(
        operator: VerifiedHostOperator,
        command: IssuerKeyCommand,
        now: Instant,
    ): Boolean {
        val place = operator.deploymentId == deploymentId && command.deploymentId == deploymentId && operator.side == command.side
        val target =
            operator.action == command.action && operator.targetKid == command.targetKid &&
                operator.expectedKeyRevision == command.expectedKeyRevision
        val current = !now.isBefore(operator.validFrom) && now.isBefore(operator.validUntil)
        return place && target && current && operator.operatorRef.isNotBlank() &&
            MessageDigest.isEqual(operator.commandDigest, command.digest())
    }

    /** One id means one request of one operator: other content or another operator learns nothing about the stored one. */
    private fun stored(
        side: IssuerKeySide,
        command: IssuerKeyCommand,
        operator: VerifiedHostOperator,
    ): IssuerKeyOutcome {
        val row = side.commands.find(command.commandId)
        return when {
            row == null -> IssuerKeyOutcome.Denied(REASON_COMMAND_UNKNOWN)
            row.operatorRef != operator.operatorRef -> IssuerKeyOutcome.Denied(REASON_OPERATOR)
            !MessageDigest.isEqual(row.commandDigest, command.digest()) -> conflict(command)
            else -> outcomeOf(row)
        }
    }

    private fun conflict(command: IssuerKeyCommand) = IssuerKeyOutcome.Conflict(command.commandId, REASON_COMMAND_CHANGED)

    private fun accepted(
        command: IssuerKeyCommand,
        operator: VerifiedHostOperator,
        now: Instant,
        correlationId: String,
    ) = NewIssuerKeyCommand(
        commandId = command.commandId,
        commandDigest = command.digest(),
        action = command.action,
        deploymentId = command.deploymentId,
        targetKid = command.targetKid,
        expectedKeyRevision = command.expectedKeyRevision,
        reasonCode = command.reasonCode,
        operatorRef = operator.operatorRef,
        evidenceDigest = operator.evidenceDigest,
        evidenceValidFrom = operator.validFrom,
        evidenceValidUntil = operator.validUntil,
        acceptedAt = now,
        correlationId = correlationId,
    )

    private fun auditAccepted(
        command: IssuerKeyCommand,
        operator: VerifiedHostOperator,
        correlationId: String,
    ) = audit.log(
        event = IssuerKeyAudit.ACCEPTED,
        details =
            mapOf(
                "command_id" to command.commandId.toString(),
                "action" to command.action.wire,
                "side" to command.side.namespace,
                "kid" to command.targetKid,
                "reason_code" to command.reasonCode,
                "host_operator" to operator.operatorRef,
                "correlation_id" to correlationId,
            ),
    )

    companion object {
        const val REASON_EVIDENCE = "evidence_refused"
        const val REASON_SIDE_DISABLED = "side_disabled"
        const val REASON_KEY_UNKNOWN = "key_unknown"
        const val REASON_COMMAND_UNKNOWN = "command_unknown"
        const val REASON_OPERATOR = "operator_mismatch"
        const val REASON_COMMAND_CHANGED = "command_changed"
        const val REASON_METADATA = "metadata_unavailable"
        private const val BOUND_SECONDS = 2

        internal fun outcomeOf(row: IssuerKeyCommandRow): IssuerKeyOutcome =
            when (row.state) {
                IssuerKeyCommandState.PENDING -> {
                    IssuerKeyOutcome.Pending(
                        commandId = row.commandId,
                        targetKid = row.targetKid,
                        keyDenied = row.progress != IssuerKeyProgress.ACCEPTED,
                        replacementKid = row.replacementKid,
                        receiptId = row.revocationId,
                    )
                }

                IssuerKeyCommandState.APPLIED -> {
                    IssuerKeyOutcome.Applied(
                        commandId = row.commandId,
                        targetKid = row.targetKid,
                        keyRevision = requireNotNull(row.resultKeyRevision) { "an applied command records its key revision" },
                        replacementKid = row.replacementKid,
                        receiptId = row.revocationId,
                    )
                }

                IssuerKeyCommandState.CONFLICT -> {
                    IssuerKeyOutcome.Conflict(row.commandId, row.outcomeReason ?: REASON_COMMAND_CHANGED, row.revocationId)
                }
            }
    }
}

/** The audit events of the lifecycle. The operator asked; the component that applies the command is named separately. */
internal object IssuerKeyAudit {
    const val ACCEPTED = "auth.oauth_issuer_key.command_accepted"
    const val ROTATED = "auth.oauth_issuer_key.rotated"
    const val REVOKED = "auth.oauth_issuer_key.revoked"
    const val REPLACED = "auth.oauth_issuer_key.replaced"
    const val CONFLICT = "auth.oauth_issuer_key.command_conflict"

    val ALL = setOf(ACCEPTED, ROTATED, REVOKED, REPLACED, CONFLICT)
}

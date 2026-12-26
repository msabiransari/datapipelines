package co.datapipelines.application.business

import co.datapipelines.auth.DirectoryReservationCommand
import co.datapipelines.auth.DirectoryReservationOutcome
import co.datapipelines.auth.LoginSide
import co.datapipelines.auth.ReservationIntentKind
import co.datapipelines.auth.SharedLoginDirectoryPort
import co.datapipelines.auth.business.BusinessIdentityLinkAttemptRow
import co.datapipelines.auth.business.BusinessIdentityLinkRow
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessPrincipalStatus
import co.datapipelines.authorization.SharedLoginDirectoryReasons
import java.util.UUID

/** The shared login directory refused a change already being written; its transaction ends and [failure] is the answer (#1337). */
internal class BusinessDirectoryRefusal(
    val failure: OpResult.Fail,
) : RuntimeException("Shared login directory refusal: ${failure.reason}")

/**
 * The directory half of a Business administration command (#1337 §A.2). Each call runs `write` next to the directory
 * change in the command's own transaction, so a login key and the Business row it belongs to never disagree.
 */
internal class BusinessDirectoryCommands(
    private val directory: SharedLoginDirectoryPort?,
) {
    fun setPrincipalStatus(
        facts: CommandFacts,
        principalId: UUID,
        status: BusinessPrincipalStatus,
        write: () -> Unit,
    ) {
        val closing = status == BusinessPrincipalStatus.REVOKED
        val kind =
            if (closing) ReservationIntentKind.BUSINESS_PRINCIPAL_CLOSE else ReservationIntentKind.BUSINESS_PRINCIPAL_STATE_CHANGE
        execute(command(facts, kind, principalId, write).copy(desiredActive = status == BusinessPrincipalStatus.ACTIVE))
    }

    fun activateLink(
        facts: CommandFacts,
        attempt: BusinessIdentityLinkAttemptRow,
        write: () -> Unit,
    ) = execute(
        command(facts, ReservationIntentKind.BUSINESS_ENROLLMENT_ACTIVATE, attempt.principalId, write).copy(
            intentId = attempt.attemptId,
            targetBindingId = attempt.authBindingId,
            targetIdentityId = attempt.authIdentityId,
            expectedGeneration = attempt.generation,
        ),
    )

    fun revokeLink(
        facts: CommandFacts,
        link: BusinessIdentityLinkRow,
        write: () -> Unit,
    ) = execute(
        command(facts, ReservationIntentKind.BUSINESS_LINK_REVOKE, link.principalId, write).copy(targetBindingId = link.authBindingId),
    )

    private fun command(
        facts: CommandFacts,
        kind: ReservationIntentKind,
        principalId: UUID,
        write: () -> Unit,
    ) = DirectoryReservationCommand(
        intentKind = kind,
        correlationId = facts.attempt.proof.correlationId,
        actorSide = LoginSide.BUSINESS.wire,
        actorId =
            facts.attempt.proof.callerPrincipalId
                .toString(),
        side = LoginSide.BUSINESS,
        localAccountId = principalId,
    ) { write() }

    private fun execute(command: DirectoryReservationCommand<Unit>) {
        val port = directory ?: refuse(BusinessError.IMPAIRED, SharedLoginDirectoryReasons.DIRECTORY_UNAVAILABLE)
        when (val outcome = port.execute(command)) {
            is DirectoryReservationOutcome.Owned -> Unit
            is DirectoryReservationOutcome.Pending -> error("A Business administration command never leaves a pending reservation")
            is DirectoryReservationOutcome.Conflict -> refuse(BusinessError.CONFLICT, outcome.reasonCode)
            is DirectoryReservationOutcome.Denied -> refuse(BusinessError.CONFLICT, outcome.reasonCode)
            is DirectoryReservationOutcome.Impaired -> refuse(BusinessError.IMPAIRED, outcome.reasonCode)
        }
    }

    private fun refuse(
        error: BusinessError,
        reason: String,
    ): Nothing = throw BusinessDirectoryRefusal(OpResult.Fail(error, reason))
}

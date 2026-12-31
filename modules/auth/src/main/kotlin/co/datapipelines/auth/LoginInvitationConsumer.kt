package co.datapipelines.auth

import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.util.UUID

/**
 * Turns the pending workspace invitations of a signed-in person into memberships (auth.md §4.6, #1337 A.2).
 *
 * The one caller is [MfaLoginCompletion], inside the transaction that has just verified the live System human, its
 * canonical email and its credential under lock. Nothing else consumes an invitation: not a disabled account, not a
 * Business session, not a changed contact address, and not the workspace resolution that follows.
 */
class LoginInvitationConsumer(
    private val invitationRepository: WorkspaceInvitationRepository,
    private val authCache: AuthCache,
    private val auditLogger: AuditLogger,
) {
    fun consume(live: User) {
        // #215 A.6: only a person joins a workspace, so the System row and a key's identity stop here.
        if (!live.isHuman || !live.isActive) return
        val email = LoginEmailNormalizer.normalizeOrNull(live.email) ?: return
        val materialised = invitationRepository.materialiseFor(email, live.id)
        if (materialised.isEmpty()) return
        invalidateMemberships(live.id)
        // The audit carries the INVITER (auth.md §10): the decision executed here is theirs, not the new member's.
        materialised.forEach { row ->
            auditLogger.log(
                event = "workspace.invitation_materialised",
                userId = live.id,
                details =
                    mapOf(
                        "workspace" to row.workspaceName,
                        "email" to email,
                        "role" to row.role.wire,
                        "inviter" to row.invitedBy.toString(),
                    ),
            )
        }
    }

    /** Drops the cached memberships now, and again when the transaction ends: a read in between sees the old rows. */
    private fun invalidateMemberships(userId: UUID) {
        authCache.invalidateMemberships(userId)
        if (!TransactionSynchronizationManager.isSynchronizationActive()) return
        TransactionSynchronizationManager.registerSynchronization(
            object : TransactionSynchronization {
                override fun afterCompletion(status: Int) = authCache.invalidateMemberships(userId)
            },
        )
    }
}

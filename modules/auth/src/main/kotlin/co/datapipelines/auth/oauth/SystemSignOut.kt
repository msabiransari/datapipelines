package co.datapipelines.auth.oauth

import co.datapipelines.auth.AuditLogger
import org.slf4j.LoggerFactory
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/** The sign-in a validly signed session cookie names, read before anything decides whether that session is still live. */
data class SignOutEvidence(
    val ceremonyId: UUID,
    val memberId: UUID,
)

/** Asks the closure worker to run a receipt now instead of at its next turn. A refusal or failure changes nothing. */
fun interface SignInClosureNudge {
    fun due(receiptId: UUID)

    companion object {
        val NONE = SignInClosureNudge { }
    }
}

/**
 * Ends one System sign-in on `POST /logout` (#1239 §A.1): the sign-in, its receipt and the one `auth.logout` row commit
 * together, so every copy of the cookie is refused on every replica from that commit on. A repeated logout of the same
 * cookie joins the receipt and writes nothing.
 */
class SystemSignOut(
    private val ceremonies: SystemCeremonyRepository,
    private val closing: SystemSignInClosing,
    private val auditLogger: AuditLogger,
    transactionManager: PlatformTransactionManager,
    private val nudge: () -> SignInClosureNudge = { SignInClosureNudge.NONE },
) {
    private val tx = TransactionTemplate(transactionManager)

    sealed interface Outcome {
        val receiptId: UUID?

        /** This call ended the sign-in. */
        data class Ended(
            override val receiptId: UUID,
        ) : Outcome

        /** The sign-in had already ended; [receiptId] is the receipt it ended under. */
        data class Joined(
            override val receiptId: UUID?,
        ) : Outcome

        /** No such sign-in of this member is stored: an ordinary logout. */
        data object Unknown : Outcome {
            override val receiptId: UUID? get() = null
        }
    }

    fun end(
        evidence: SignOutEvidence,
        sourceIp: String?,
        userAgent: String?,
    ): Outcome {
        val outcome = requireNotNull(tx.execute { endInTransaction(evidence, sourceIp, userAgent) }) { "a sign-out has an outcome" }
        if (outcome is Outcome.Ended) runNudge(outcome.receiptId)
        return outcome
    }

    private fun endInTransaction(
        evidence: SignOutEvidence,
        sourceIp: String?,
        userAgent: String?,
    ): Outcome {
        val ceremony = ceremonies.findForUpdate(evidence.ceremonyId)
        if (ceremony == null || ceremony.memberId != evidence.memberId) return Outcome.Unknown
        if (!ceremony.live) return Outcome.Joined(ceremony.receiptId)
        val receipt = closing.signOut(ceremony)
        auditLogger.log(event = "auth.logout", userId = ceremony.memberId, sourceIp = sourceIp, userAgent = userAgent)
        return Outcome.Ended(receipt)
    }

    @Suppress("TooGenericExceptionCaught") // the committed receipt is due again on its own; no failure here undoes a logout
    private fun runNudge(receiptId: UUID) {
        try {
            nudge().due(receiptId)
        } catch (e: RuntimeException) {
            LOG.warn("event=auth.sign_out_closure_deferred receipt_id={} cause={}", receiptId, e.javaClass.simpleName)
        }
    }

    private companion object {
        val LOG = LoggerFactory.getLogger(SystemSignOut::class.java)
    }
}

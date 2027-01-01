package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.BusinessAttempt
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.authorization.BusinessSessionState
import co.datapipelines.authorization.LinkIntent
import co.datapipelines.authorization.LinkIntentReading
import co.datapipelines.authorization.LinkProofSubject
import co.datapipelines.authorization.VerifiedBusinessSession
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.util.UUID

/** Everything one link sign-in is bound to. [providerId] is null only before the sign-in has its provider. */
internal class LinkPins(
    val subject: LinkProofSubject,
    val clientId: UUID,
    val origin: String?,
    val providerId: UUID?,
) {
    companion object {
        /** Null for an ordinary sign-in. */
        fun of(attempt: BusinessAttempt): LinkPins? =
            attempt.link?.let {
                LinkPins(
                    subject = LinkProofSubject(it.principalId, it.intentId, it.sessionId, it.sessionRevision),
                    clientId = attempt.request.clientId,
                    origin = attempt.request.origin,
                    providerId = attempt.request.entry.providerId,
                )
            }
    }
}

/**
 * The checks of a link sign-in (#1239 §A.2). They are the same when it begins, when the provider answers, when its proof is
 * issued and when that is spent, and each time they read the intent and the session again on primary.
 */
internal class LinkSignIns(
    private val parts: BusinessOauthParts,
    private val reader: BusinessSessionReader,
) {
    /** The session a caller presented itself with: a person's own active one. */
    fun requirePresented(session: VerifiedBusinessSession): UUID {
        if (session.state != BusinessSessionState.ACTIVE || session.actorPrincipalId != null) refuse(DENIED, NOT_LINKABLE)
        return requireNotNull(session.subjectPrincipalId) { "an active session has a person" }
    }

    /** The live intent behind [pins], for the session it was written for, which is still the person's own active one. */
    fun require(
        operation: BusinessOperation,
        pins: LinkPins,
    ): LinkIntent {
        val intent = requireIntent(operation, pins)
        requireSession(operation, pins)
        return intent
    }

    private fun requireIntent(
        operation: BusinessOperation,
        pins: LinkPins,
    ): LinkIntent {
        // The reader belongs to another component and reads on the connection of the transaction it is asked in.
        check(TransactionSynchronizationManager.isActualTransactionActive()) { "A link intent is read inside a transaction" }
        val intent =
            when (val reading = operation.active.linkIntents.current(pins.subject.intentId)) {
                is LinkIntentReading.Live -> reading.intent
                is LinkIntentReading.Denied -> refuse(DENIED, INTENT_DENIED)
                is LinkIntentReading.Unavailable -> unavailable("link_intent_unavailable")
            }
        val live = intent.intentId == pins.subject.intentId && parts.grants.primaryNow().isBefore(intent.expiresAt)
        if (!live) refuse(DENIED, INTENT_DENIED)
        val named = LinkProofSubject(intent.principalId, intent.intentId, intent.sessionId, intent.sessionRevision)
        val sameClient = intent.clientId == pins.clientId && intent.origin == pins.origin
        val sameProvider = pins.providerId == null || intent.providerId == pins.providerId
        if (named != pins.subject || !sameClient || !sameProvider) refuse(DENIED, "link_intent_mismatch")
        return intent
    }

    private fun requireSession(
        operation: BusinessOperation,
        pins: LinkPins,
    ) {
        val stored = parts.signIn.sessions.findForShare(pins.subject.sessionId)
        val row = stored?.takeIf { it.live }?.row ?: refuse(DENIED, MISMATCH)
        val same = row.subjectPrincipalId == pins.subject.principalId && row.sessionRevision == pins.subject.sessionRevision
        if (!same || row.clientId != pins.clientId || row.origin != pins.origin) refuse(DENIED, MISMATCH)
        if (row.state != BusinessSessionState.ACTIVE.wire || row.actorPrincipalId != null) refuse(DENIED, NOT_LINKABLE)
        reader.requireLive(operation, stored, DENIED)
    }

    private companion object {
        val DENIED = OauthError.ACCESS_DENIED
        const val INTENT_DENIED = "link_intent_denied"
        const val MISMATCH = "session_mismatch"
        const val NOT_LINKABLE = "session_not_linkable"
    }
}

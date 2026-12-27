package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.OpaqueSecrets
import co.datapipelines.auth.oauth.StoredProtocolSession
import co.datapipelines.authorization.BrowserProofProfile
import co.datapipelines.authorization.BrowserSessionProofs
import co.datapipelines.authorization.BrowserSessionVerdict
import co.datapipelines.authorization.BrowserSessionVerifier
import java.security.MessageDigest
import java.util.UUID

/** The proofs a browser holds for its session, each compared with what is stored for the current context. */
internal class BrowserProofs(
    private val parts: BusinessOauthParts,
) {
    /** The session behind a cookie's locator. It still has to be read as live. */
    fun byLocator(locator: String?): StoredProtocolSession? =
        locator?.let { parts.signIn.sessions.findByLocator(OpaqueSecrets.sessionLocatorDigest(it)) }

    /** The bearer belongs to exactly this session at its current context; one of an earlier context is a conflict. */
    fun requireBearer(
        session: StoredProtocolSession,
        bearer: String?,
    ) {
        val found = bearer?.let { parts.signIn.sessions.findBearer(OpaqueSecrets.sessionBearerDigest(it)) }
        if (found == null || found.sid != session.row.sid) refuse(DENIED, "session_bearer_unknown")
        val current = found.sessionRevision == session.row.sessionRevision && found.contextRevision == session.row.contextRevision
        if (!current || found.restoreEpoch != session.row.restoreEpoch) refuse(DENIED, EARLIER_CONTEXT)
    }

    /** The client a live bearer was issued to; it proves nothing about the session yet. */
    fun clientOf(bearer: String): UUID? =
        parts.signIn.sessions
            .findBearer(OpaqueSecrets.sessionBearerDigest(bearer))
            ?.clientId

    fun requirePage(
        session: StoredProtocolSession,
        presented: String?,
    ) {
        val current = currentPage(session)
        val same = presented != null && MessageDigest.isEqual(presented.toByteArray(Charsets.UTF_8), current.toByteArray(Charsets.UTF_8))
        if (!same) refuse(DENIED, EARLIER_CONTEXT)
    }

    /** The hex of the page proof of the session's current context. */
    fun currentPage(session: StoredProtocolSession): String {
        val stored = parts.signIn.sessions.livePageProof(session.row.sid) ?: refuse(DENIED, "page_proof_missing")
        if (stored.contextRevision != session.row.contextRevision) refuse(DENIED, EARLIER_CONTEXT)
        return parts.signIn.sealer.open(stored.sealed, OAuthBrowserSessionWriter.proofContext(stored.id))
    }

    companion object {
        val DENIED = OauthError.ACCESS_DENIED

        /** The page or bearer was issued for a context the live session has left. */
        const val EARLIER_CONTEXT = "earlier_context"
    }
}

/** The [BrowserSessionVerifier] over the stored sessions (#1239 §A.2, step 4). It writes nothing, also no activity. */
internal class BusinessSessionVerification(
    private val parts: BusinessOauthParts,
    private val reader: BusinessSessionReader,
    private val browser: BrowserProofs,
) : BrowserSessionVerifier {
    override fun verify(
        proofs: BrowserSessionProofs,
        profile: BrowserProofProfile,
    ): BrowserSessionVerdict {
        val step =
            parts.gated { operation ->
                val stored = browser.byLocator(proofs.locator) ?: refuse(BrowserProofs.DENIED, "session_unknown")
                if (stored.row.clientId != proofs.clientId) refuse(BrowserProofs.DENIED, "session_of_another_client")
                val origin = stored.row.origin?.takeIf { it == proofs.origin } ?: refuse(BrowserProofs.DENIED, "origin_mismatch")
                if (!parts.endpoints.sameSite(origin)) refuse(BrowserProofs.DENIED, BusinessInteractiveClients.DIFFERENT_SITE)
                val live = reader.requireLive(operation, stored, BrowserProofs.DENIED)
                if (profile == BrowserProofProfile.FULL) {
                    browser.requireBearer(stored, proofs.sessionBearer)
                    browser.requirePage(stored, proofs.pageProof)
                }
                reader.describe(live)
            }
        return when (step) {
            is Step.Done -> {
                if (step.value.selection != null) BrowserSessionVerdict.Active(step.value) else BrowserSessionVerdict.Restricted(step.value)
            }

            is Step.Unavailable -> {
                BrowserSessionVerdict.Impaired(step.reason)
            }

            is Step.Refused -> {
                SystemOauthParts.noteRefusal("business_session", step.error, step.reason)
                if (step.reason == BrowserProofs.EARLIER_CONTEXT) {
                    BrowserSessionVerdict.Conflict(step.reason)
                } else {
                    BrowserSessionVerdict.Denied(step.reason)
                }
            }
        }
    }
}

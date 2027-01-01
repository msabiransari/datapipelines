package co.datapipelines.application.oauth

import co.datapipelines.auth.SecretSealer
import co.datapipelines.auth.oauth.BusinessAttempt
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.OpaqueSecrets
import co.datapipelines.auth.oauth.SealedCallback
import co.datapipelines.auth.oauth.SignInProofRow
import co.datapipelines.auth.oauth.SignInProofSecrets
import co.datapipelines.auth.oauth.StoredSignInProof
import co.datapipelines.auth.oauth.UpstreamVerdict
import co.datapipelines.authorization.LinkProofSubject
import co.datapipelines.authorization.SignInProofPurpose
import co.datapipelines.authorization.VerifiedUpstreamIdentity
import com.fasterxml.jackson.databind.ObjectMapper
import java.time.Instant
import java.util.UUID

/** What one proof is for, with the references only that purpose has. The sign-in it comes from decides everything else. */
internal sealed interface SignInProofTarget {
    val purpose: SignInProofPurpose

    data object ManagedOnboarding : SignInProofTarget {
        override val purpose get() = SignInProofPurpose.MANAGED_ONBOARDING
    }

    data class IdentityLink(
        val subject: LinkProofSubject,
        val intentExpiresAt: Instant,
    ) : SignInProofTarget {
        override val purpose get() = SignInProofPurpose.IDENTITY_LINK
    }

    data class TransitionStatus(
        val transitionId: UUID,
        val principalId: UUID,
        val identityLinkId: UUID,
    ) : SignInProofTarget {
        override val purpose get() = SignInProofPurpose.TRANSITION_STATUS
    }
}

/** An evidence row that exists; whoever asked for it decides whether its opaque value is released. */
internal class StoredEvidence(
    val id: UUID,
    val expiresAt: Instant,
)

/** What one callback verified, and at which provider. [toString] shows none of it. */
internal class VerifiedCallback(
    val identity: VerifiedUpstreamIdentity,
    val providerId: UUID,
    val providerRevision: Long,
) {
    override fun toString(): String = "VerifiedCallback(providerId=$providerId)"
}

/**
 * The sealed form of a verified callback. It exists in one place at a time, bound to that place: on its attempt until a proof
 * is made of it, then on the proof while that is unspent.
 */
internal object SealedIdentity {
    private const val VERSION = 2
    private val mapper = ObjectMapper()

    fun attemptContext(attemptId: UUID): String = "business-callback-record:$attemptId"

    fun proofContext(proofId: UUID): String = "business-sign-in-evidence:$proofId"

    fun encode(callback: VerifiedCallback): String =
        mapper
            .createObjectNode()
            .put("v", VERSION)
            .put("issuer", callback.identity.issuer)
            .put("subject", callback.identity.subject)
            .put("authenticated_at", callback.identity.authenticatedAt.toString())
            .put("verified_email", callback.identity.verifiedEmail)
            .put("assertion_expires_at", callback.identity.assertionExpiresAt.toString())
            .put("provider_id", callback.providerId.toString())
            .put("provider_revision", callback.providerRevision)
            .toString()

    fun decode(opened: String): VerifiedCallback {
        val root = mapper.readTree(opened)
        require(root.path("v").asInt() == VERSION) { "Unsupported evidence version" }
        return VerifiedCallback(
            identity =
                VerifiedUpstreamIdentity(
                    issuer = root.text("issuer"),
                    subject = root.text("subject"),
                    authenticatedAt = Instant.parse(root.text("authenticated_at")),
                    verifiedEmail = root.get("verified_email")?.textValue(),
                    assertionExpiresAt = Instant.parse(root.text("assertion_expires_at")),
                ),
            providerId = root.uuid("provider_id"),
            providerRevision =
                requireNotNull(
                    root.get("provider_revision")?.takeIf { it.isIntegralNumber },
                ) { "Pins lack a revision" }.asLong(),
        )
    }
}

/**
 * The one place that seals what a callback verified and moves it into a proof (#1239 §A.2, sealed proof contract). No caller
 * hands it an identity: every proof is made of the record that the callback of its own attempt left.
 */
internal class BusinessEvidence(
    private val parts: BusinessOauthParts,
) {
    private val sealer: SecretSealer get() = parts.signIn.sealer

    /** The record a callback leaves on its attempt when it completes it. */
    fun seal(
        attempt: BusinessAttempt,
        verdict: UpstreamVerdict.Verified,
    ): SealedCallback {
        val identity =
            VerifiedUpstreamIdentity(
                issuer = verdict.issuer,
                subject = verdict.subject,
                authenticatedAt = verdict.authenticatedAt,
                verifiedEmail = verdict.verifiedEmail,
                assertionExpiresAt = verdict.assertionExpiresAt,
            )
        val callback = VerifiedCallback(identity, attempt.request.entry.providerId, attempt.request.entry.providerRevision)
        return SealedCallback(
            sealed = sealer.seal(SealedIdentity.encode(callback), SealedIdentity.attemptContext(attempt.id)),
            encryptionKeyVersion = sealer.currentKeyVersion(),
        )
    }

    /** The record of [attempt]. It is not opened once the attempt has ended, and there is none after a proof took it. */
    fun recordOf(attempt: BusinessAttempt): Step<VerifiedCallback> {
        val sealed = attempt.verifiedSealed ?: return denied("callback_record_missing")
        if (!parts.grants.primaryNow().isBefore(attempt.expiresAt)) return denied(EXPIRED)
        return Step.Done(SealedIdentity.decode(sealer.open(sealed, SealedIdentity.attemptContext(attempt.id))))
    }

    /** Evidence only a session of this very sign-in can reach. The proof value that would name it is thrown away. */
    fun storeForOnboarding(attempt: BusinessAttempt): Step<StoredEvidence> =
        store(attempt, SignInProofTarget.ManagedOnboarding, OpaqueSecrets.generate())

    /**
     * Makes the one proof row of [attempt] for [target] inside the caller's transaction and takes the record off the attempt.
     * It answers instead of throwing, because a caller may go on without a proof; once the row exists it never refuses.
     */
    fun store(
        attempt: BusinessAttempt,
        target: SignInProofTarget,
        value: String,
    ): Step<StoredEvidence> {
        if ((attempt.link != null) != (target is SignInProofTarget.IdentityLink)) return denied("attempt_purpose_mismatch")
        val origin = attempt.request.origin ?: return denied("proof_needs_a_browser")
        return recordOf(attempt).then { callback ->
            val now = parts.grants.primaryNow()
            val deadline = EvidenceDeadline(callback.identity, now.plus(EvidenceDeadline.LIFE), target.end(attempt))
            val row = row(attempt, origin, callback, target, now, deadline.end)
            when {
                !deadline.usableAt(now) -> denied(EXPIRED)
                !parts.signIn.proofs.insert(row, secrets(row, attempt, callback, value)) -> denied("proof_already_issued")
                else -> moved(attempt, row)
            }
        }
    }

    /** The copy on the attempt goes as the row's copy appears. A cleanup may have taken it first, which is the same end. */
    private fun moved(
        attempt: BusinessAttempt,
        row: SignInProofRow,
    ): Step<StoredEvidence> {
        parts.signIn.attempts.eraseVerified(attempt.id)
        return Step.Done(StoredEvidence(row.id, row.expiresAt))
    }

    /** What the purpose itself ends with, beside the provider's authentication, its token and the five minutes. */
    private fun SignInProofTarget.end(attempt: BusinessAttempt): Instant? =
        when (this) {
            is SignInProofTarget.ManagedOnboarding -> attempt.expiresAt
            is SignInProofTarget.IdentityLink -> intentExpiresAt
            is SignInProofTarget.TransitionStatus -> null
        }

    private fun secrets(
        row: SignInProofRow,
        attempt: BusinessAttempt,
        callback: VerifiedCallback,
        value: String,
    ) = SignInProofSecrets(
        proofDigest = OpaqueSecrets.signInProofDigest(value),
        browserDigest = attempt.browserDigest,
        evidenceSealed = sealer.seal(SealedIdentity.encode(callback), SealedIdentity.proofContext(row.id)),
        encryptionKeyVersion = sealer.currentKeyVersion(),
    )

    @Suppress("LongParameterList") // one row from the attempt, its record and its purpose
    private fun row(
        attempt: BusinessAttempt,
        origin: String,
        callback: VerifiedCallback,
        target: SignInProofTarget,
        now: Instant,
        expiresAt: Instant,
    ): SignInProofRow {
        val link = (target as? SignInProofTarget.IdentityLink)?.subject
        val status = target as? SignInProofTarget.TransitionStatus
        return SignInProofRow(
            id = UUID.randomUUID(),
            purpose = target.purpose.wire,
            clientId = attempt.request.clientId,
            origin = origin,
            providerId = callback.providerId,
            providerRevision = callback.providerRevision,
            attemptId = attempt.id,
            principalId = link?.principalId ?: status?.principalId,
            identityLinkId = status?.identityLinkId,
            intentId = link?.intentId,
            sessionId = link?.sessionId,
            sessionRevision = link?.sessionRevision,
            transitionId = status?.transitionId,
            epochs = attempt.epochs,
            createdAt = now,
            expiresAt = expiresAt,
        )
    }

    private fun denied(reason: String): Step.Refused = Step.Refused(OauthError.ACCESS_DENIED, reason)

    private companion object {
        const val EXPIRED = "evidence_expired"
    }
}

/**
 * Opens the evidence of an unspent proof of [purpose] while none of its ends has come: not the stored one, and none of those
 * sealed in the evidence itself. Whatever makes it unusable, the refusal carries the caller's one [reason].
 */
internal fun BusinessOauthParts.requireUsableEvidence(
    stored: StoredSignInProof?,
    purpose: SignInProofPurpose,
    denied: OauthError,
    reason: String,
): VerifiedCallback {
    val held = stored?.takeIf { it.usable && it.row.purpose == purpose.wire } ?: refuse(denied, reason)
    val sealed = requireNotNull(held.evidenceSealed) { "an unspent proof holds its evidence" }
    val callback = SealedIdentity.decode(signIn.sealer.open(sealed, SealedIdentity.proofContext(held.row.id)))
    if (!EvidenceDeadline(callback.identity, held.row.expiresAt).usableAt(grants.primaryNow())) refuse(denied, reason)
    return callback
}

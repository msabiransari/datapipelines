package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.BusinessAttempt
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.OpaqueSecrets
import co.datapipelines.auth.oauth.SignInProofRow
import co.datapipelines.auth.oauth.SignInProofSecrets
import co.datapipelines.authorization.SignInProofPurpose
import co.datapipelines.authorization.SignInProofTarget
import co.datapipelines.authorization.VerifiedUpstreamIdentity
import com.fasterxml.jackson.databind.ObjectMapper
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** A sealed evidence row that exists; its opaque value was never released. */
internal class StoredEvidence(
    val id: UUID,
    val expiresAt: Instant,
)

/** The sealed form of a verified identity: only a proof row holds it, bound to that row. */
internal object SealedIdentity {
    private val mapper = ObjectMapper()

    fun context(proofId: UUID): String = "business-sign-in-evidence:$proofId"

    fun encode(identity: VerifiedUpstreamIdentity): String =
        mapper
            .createObjectNode()
            .put("v", 1)
            .put("issuer", identity.issuer)
            .put("subject", identity.subject)
            .put("authenticated_at", identity.authenticatedAt.toString())
            .toString()

    fun decode(opened: String): VerifiedUpstreamIdentity {
        val root = mapper.readTree(opened)
        require(root.path("v").asInt() == 1) { "Unsupported evidence version" }
        return VerifiedUpstreamIdentity(root.text("issuer"), root.text("subject"), Instant.parse(root.text("authenticated_at")))
    }
}

/** Writes sealed sign-in evidence inside the caller's transaction (#1239 §A.2, sealed proof contract). */
internal class BusinessEvidence(
    private val parts: BusinessOauthParts,
) {
    /** Evidence only a session of this very sign-in can reach. The proof value that would name it is thrown away. */
    fun storeForOnboarding(
        attempt: BusinessAttempt,
        identity: VerifiedUpstreamIdentity,
    ): StoredEvidence = store(attempt, identity, SignInProofTarget.ManagedOnboarding, OpaqueSecrets.generate())

    /** One proof row for [target]. The evidence cannot be older than a proof may live, and the proof ends by the same bound. */
    fun store(
        attempt: BusinessAttempt,
        identity: VerifiedUpstreamIdentity,
        target: SignInProofTarget,
        value: String,
        notAfter: Instant? = null,
    ): StoredEvidence {
        val id = UUID.randomUUID()
        val now = parts.grants.primaryNow()
        val expiresAt = earliestEnd(now.plus(LIFE), notAfter)
        if (!expiresAt.isAfter(now)) refuse(OauthError.ACCESS_DENIED, "evidence_expired")
        parts.signIn.proofs.insert(
            row(id, attempt, target, now, expiresAt),
            SignInProofSecrets(
                proofDigest = OpaqueSecrets.signInProofDigest(value),
                browserDigest = attempt.browserDigest,
                evidenceSealed = parts.signIn.sealer.seal(SealedIdentity.encode(identity), SealedIdentity.context(id)),
                encryptionKeyVersion = parts.signIn.sealer.currentKeyVersion(),
            ),
        )
        return StoredEvidence(id, expiresAt)
    }

    private fun row(
        id: UUID,
        attempt: BusinessAttempt,
        target: SignInProofTarget,
        now: Instant,
        expiresAt: Instant,
    ): SignInProofRow {
        val link = (target as? SignInProofTarget.IdentityLink)?.subject
        val status = target as? SignInProofTarget.TransitionStatus
        return SignInProofRow(
            id = id,
            purpose = target.purpose.wire,
            clientId = attempt.request.clientId,
            origin = attempt.request.origin ?: refuse(OauthError.ACCESS_DENIED, "proof_needs_a_browser"),
            providerId = attempt.request.entry.providerId,
            providerRevision = attempt.request.entry.providerRevision,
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

    companion object {
        /** No proof outlives five minutes. */
        val LIFE: Duration = Duration.ofMinutes(5)
        val ONBOARDING = SignInProofPurpose.MANAGED_ONBOARDING.wire
    }
}

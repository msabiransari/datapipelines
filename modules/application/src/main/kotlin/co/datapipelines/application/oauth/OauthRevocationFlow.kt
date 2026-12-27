package co.datapipelines.application.oauth

import co.datapipelines.auth.AuthAdmissionLimiter.Decision
import co.datapipelines.auth.oauth.ClientCharge
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.OauthTrigger
import co.datapipelines.auth.oauth.RevokeOutcome
import co.datapipelines.auth.oauth.RevokeRequest
import co.datapipelines.auth.oauth.VerifiedClientAssertion
import java.util.UUID

/**
 * RFC 7009 for the tokens of one side (#1239 §A.4). The client is authenticated first. An unknown, foreign, expired or already ended
 * token then answers exactly like a revoked one and costs its client nothing; only a closure of the client's own token that
 * cannot finish yet, or that the client's allowance does not cover now, is told apart, so the client knows to repeat it.
 */
internal class OauthRevocationFlow(
    private val transactions: OauthTransactions,
    private val side: RevocableSide,
    private val ending: OauthFamilyEnd,
) {
    fun revoke(
        request: RevokeRequest,
        charge: ClientCharge,
        correlationId: String,
    ): RevokeOutcome =
        when (val owned = transactions.run { Owned(ownedGrant(request, authenticate(request))) }) {
            is Step.Refused -> refused(owned)
            is Step.Unavailable -> LATER
            is Step.Done -> owned.value.grant?.let { end(it, charge, correlationId) } ?: RevokeOutcome.Done
        }

    /** Only a grant with something left to end costs its client: a retry of a settled revocation always gets its answer. */
    private fun end(
        grant: OwnedGrantRef,
        charge: ClientCharge,
        correlationId: String,
    ): RevokeOutcome {
        if (grant.delegated) return RevokeOutcome.Refused(OauthError.UNSUPPORTED_TOKEN_TYPE)
        return when (val over = ending.over(grant.familyId)) {
            is Step.Refused -> refused(over)
            is Step.Unavailable -> LATER
            is Step.Done -> if (over.value) RevokeOutcome.Done else endPaid(grant, charge, correlationId)
        }
    }

    private fun endPaid(
        grant: OwnedGrantRef,
        charge: ClientCharge,
        correlationId: String,
    ): RevokeOutcome =
        when (val paid = charge.charge(grant.clientId)) {
            is Decision.Exhausted -> RevokeOutcome.Refused(OauthError.RATE_LIMITED, paid.retryAfterSeconds)
            is Decision.Unavailable -> LATER
            Decision.Allowed -> answer(ending.end(OauthTrigger.TOKEN_REVOKE, grant.id, grant.familyId, correlationId))
        }

    private fun answer(step: Step<Unit>): RevokeOutcome =
        when (step) {
            is Step.Done -> RevokeOutcome.Done
            is Step.Unavailable -> LATER
            is Step.Refused -> refused(step)
        }

    private fun refused(step: Step.Refused): RevokeOutcome {
        SystemOauthParts.noteRefusal("revoke", step.error, step.reason)
        return RevokeOutcome.Refused(step.error)
    }

    private class Owned(
        val grant: OwnedGrantRef?,
    )

    /** A public client by its registration, a confidential one by an assertion for this endpoint, spent here. */
    private fun authenticate(request: RevokeRequest): UUID {
        val assertion = request.assertion ?: return publicClient(request.clientId)
        val proved = side.prove(assertion) ?: refuse(OauthError.INVALID_CLIENT, "client_not_authenticated")
        if (request.clientId != null && request.clientId != proved.clientId) refuse(OauthError.INVALID_CLIENT, "client_id_mismatch")
        if (!side.spend(proved)) refuse(OauthError.INVALID_CLIENT, "assertion_replayed")
        return proved.clientId
    }

    private fun publicClient(clientId: UUID?): UUID {
        if (clientId == null || side.kindOf(clientId) !in PUBLIC_KINDS) refuse(OauthError.INVALID_CLIENT, "client_not_public")
        return clientId
    }

    private fun ownedGrant(
        request: RevokeRequest,
        clientId: UUID,
    ): OwnedGrantRef? = side.grantOf(request.token)?.takeIf { it.clientId == clientId }

    private companion object {
        val LATER = RevokeOutcome.Refused(OauthError.TEMPORARILY_UNAVAILABLE)
        val PUBLIC_KINDS = setOf("browser", "native")
    }
}

/** A minted grant as its owner's revocation needs it. */
internal class OwnedGrantRef(
    val id: UUID,
    val familyId: UUID,
    val clientId: UUID,
    /** A token of a member's confirmation. The confirmation is the member's to withdraw, never a client's. */
    val delegated: Boolean = false,
)

/** What a revocation asks its own side; nothing here reads the other one. */
internal interface RevocableSide {
    /** The client that signed [assertion] for the revocation endpoint. */
    fun prove(assertion: String): VerifiedClientAssertion?

    /** False when the assertion was used before. */
    fun spend(assertion: VerifiedClientAssertion): Boolean

    /** The registered kind, or null for a client this side does not know. */
    fun kindOf(clientId: UUID): String?

    /** The grant of a token this side signed and that has not expired. */
    fun grantOf(token: String): OwnedGrantRef?
}

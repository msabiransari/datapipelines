package co.datapipelines.application.oauth

import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.SecretSealer
import co.datapipelines.auth.business.BusinessIdentityRepository
import co.datapipelines.auth.business.BusinessInstallationRepository
import co.datapipelines.auth.oauth.BusinessAttemptRepository
import co.datapipelines.auth.oauth.BusinessCodeRepository
import co.datapipelines.auth.oauth.BusinessConsentFamilyRepository
import co.datapipelines.auth.oauth.BusinessCredentialRepository
import co.datapipelines.auth.oauth.BusinessDelegationRepository
import co.datapipelines.auth.oauth.BusinessOauthGrantRepository
import co.datapipelines.auth.oauth.BusinessOpeningRepository
import co.datapipelines.auth.oauth.BusinessProtocolSessionRepository
import co.datapipelines.auth.oauth.BusinessResourceTokens
import co.datapipelines.auth.oauth.BusinessSignInProofRepository
import co.datapipelines.auth.oauth.BusinessUpstream
import co.datapipelines.auth.oauth.ClientAssertions
import co.datapipelines.auth.oauth.IssuerEndpoints
import co.datapipelines.auth.oauth.IssuerSigningKeys
import co.datapipelines.auth.oauth.OauthAssertionRepository
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.OauthFamilyRepository
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.auth.oauth.PreparedIssuerKey
import co.datapipelines.auth.oauth.VerifiedClientAssertion
import co.datapipelines.authorization.BusinessTenantAssignmentReader
import co.datapipelines.authorization.EntryRegistry
import co.datapipelines.authorization.SideClearance
import java.util.UUID

/** The two epochs everything Business is issued under; either one advancing ends it. */
internal data class BusinessEpochs(
    val authorization: Long,
    val restore: Long,
) {
    fun requireSame(
        authorizationEpoch: Long,
        restoreEpoch: Long,
        denied: OauthError,
    ) {
        if (authorization != authorizationEpoch) refuse(denied, "authorization_epoch_advanced")
        if (restore != restoreEpoch) refuse(denied, "restore_epoch_advanced")
    }
}

/** One operation of the open Business side, inside its transaction. */
internal class BusinessOperation(
    val active: BusinessOauthActivation,
    val epochs: BusinessEpochs,
)

/** What only a person's sign-in reads and writes, beside the parts every Business flow shares. */
@Suppress("LongParameterList") // the assembled parts of one sign-in
internal class BusinessSignInParts(
    val clients: BusinessInteractiveClients,
    val entries: EntryRegistry,
    val providers: AuthProviderRepository,
    val tenantAssignments: BusinessTenantAssignmentReader,
    val attempts: BusinessAttemptRepository,
    val codes: BusinessCodeRepository,
    val openings: BusinessOpeningRepository,
    val sessions: BusinessProtocolSessionRepository,
    val proofs: BusinessSignInProofRepository,
    val sealer: SecretSealer,
    val upstream: BusinessUpstream,
    val limits: OauthFlowLimits,
)

/** The stores and rules every Business protocol flow works with, and the one gate all of them pass. */
@Suppress("LongParameterList") // the assembled parts of one issuer
internal class BusinessOauthParts(
    val endpoints: IssuerEndpoints,
    val installation: BusinessInstallationRepository,
    val identity: BusinessIdentityRepository,
    val credentials: BusinessCredentialRepository,
    val authorities: BusinessAuthorityReader,
    val grants: BusinessOauthGrantRepository,
    val families: OauthFamilyRepository,
    val spentAssertions: OauthAssertionRepository,
    val keys: IssuerSigningKeys,
    val tokens: BusinessResourceTokens,
    val transactions: OauthTransactions,
    val signIn: BusinessSignInParts,
    val delegations: BusinessDelegationRepository,
    val confirmations: BusinessConsentFamilyRepository,
    val activation: BusinessOauthActivation?,
) {
    val assertions = ClientAssertions(OauthSide.BUSINESS, credentials::findServiceKey)

    /** A delegation backend proves its own keys, which no service client has and which open no other grant. */
    val backendAssertions = ClientAssertions(OauthSide.BUSINESS, delegations::findKey)

    val stored = BusinessStoredGrants(tokens, grants)

    /** The service or backend that signed [assertion] for [audience]. */
    fun confidentialClient(
        assertion: String,
        audience: String,
    ): VerifiedClientAssertion? {
        val now = grants.primaryNow()
        return assertions.verify(assertion, audience, now) ?: backendAssertions.verify(assertion, audience, now)
    }

    val revocable =
        object : RevocableSide {
            override fun prove(assertion: String) = confidentialClient(assertion, endpoints.revoke)

            override fun spend(assertion: VerifiedClientAssertion) =
                spentAssertions.consumeAssertion(assertion.clientId, assertion.jtiDigest, assertion.expiresAt)

            override fun kindOf(clientId: UUID) = credentials.findClient(clientId)?.kind

            override fun grantOf(token: String): OwnedGrantRef? {
                val claims = tokens.prove(token, grants.primaryNow())?.claims ?: return null
                return grants.find(claims.grantId)?.row?.let { OwnedGrantRef(it.id, it.familyId, it.issuedTo, it.type.delegated) }
            }
        }

    /**
     * One transaction that may create or disclose a credential. Without an activation, with the side not proven open or with
     * Business disabled it writes nothing; the clearance is asked again as the last step.
     */
    fun <T : Any> gated(block: (BusinessOperation) -> T): Step<T> = transactions.run { open(block) }

    /** The same gate inside a transaction the caller already has. */
    fun <T> open(block: (BusinessOperation) -> T): T {
        val active = activation ?: unavailable(INACTIVE)
        val clearance = active.requireOpen()
        val value = block(BusinessOperation(active, epochs(clearance)))
        if (active.requireOpen() != clearance) unavailable("side_clearance_moved")
        return value
    }

    /** What closes a family of an open side; stops the step otherwise. */
    fun closer(): OauthGrantClosures {
        val active = activation ?: unavailable(INACTIVE)
        active.requireOpen()
        return active.closures
    }

    /**
     * Opens the issuer for a mint. It holds the installation row until the transaction ends, so no Business command can
     * change what the mint is about to read.
     */
    fun requireSigner(first: PreparedIssuerKey?) {
        if (!keys.openForMint(first)) unavailable("issuer_key_unavailable")
    }

    /** Holds the installation row to the end of the transaction, for a step that relies on the registry but signs nothing. */
    fun holdInstallation() {
        installation.lockInstallationForShare() ?: unavailable("business_not_installed")
    }

    private fun epochs(clearance: SideClearance): BusinessEpochs {
        val row = installation.findInstallation() ?: unavailable("business_not_installed")
        if (row.serviceState != ENABLED) unavailable("business_disabled")
        return BusinessEpochs(clearance.epoch, row.restoreEpoch)
    }

    companion object {
        const val INACTIVE = "business_issuance_inactive"
        const val ENABLED = "ENABLED"
    }
}

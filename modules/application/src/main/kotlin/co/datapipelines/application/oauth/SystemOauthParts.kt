package co.datapipelines.application.oauth

import co.datapipelines.auth.AuditEventSink
import co.datapipelines.auth.AuthEntryRepository
import co.datapipelines.auth.OauthSystemClientRepository
import co.datapipelines.auth.SecretSealer
import co.datapipelines.auth.oauth.ClientAssertions
import co.datapipelines.auth.oauth.IssuerEndpoints
import co.datapipelines.auth.oauth.IssuerSigningKeys
import co.datapipelines.auth.oauth.OauthAssertionRepository
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.OauthFamilyRepository
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.auth.oauth.SystemAttemptRepository
import co.datapipelines.auth.oauth.SystemCodeRepository
import co.datapipelines.auth.oauth.SystemCredentialRepository
import co.datapipelines.auth.oauth.SystemGrantRepository
import co.datapipelines.auth.oauth.SystemResourceTokens
import co.datapipelines.auth.oauth.VerifiedClientAssertion
import co.datapipelines.authorization.EntryRegistry
import co.datapipelines.authorization.SideClearance
import co.datapipelines.authorization.SystemActionPin
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** The two configurable lifetimes; a token's own 15 minutes are fixed. */
internal data class SystemOauthLimits(
    val attemptTtl: Duration,
    val codeTtl: Duration,
)

/** The stores and rules every System protocol flow works with, and the one gate all of them pass. */
@Suppress("LongParameterList") // the assembled parts of one issuer
internal class SystemOauthParts(
    val endpoints: IssuerEndpoints,
    val clients: OauthSystemClientRepository,
    val approvals: AuthEntryRepository,
    val entries: EntryRegistry,
    val checks: SystemMintChecks,
    val attempts: SystemAttemptRepository,
    val codes: SystemCodeRepository,
    val credentials: SystemCredentialRepository,
    val grants: SystemGrantRepository,
    val families: OauthFamilyRepository,
    val spentAssertions: OauthAssertionRepository,
    val keys: IssuerSigningKeys,
    val tokens: SystemResourceTokens,
    val sealer: SecretSealer,
    val audit: AuditEventSink,
    val transactions: OauthTransactions,
    val activation: SystemOauthActivation?,
    val limits: SystemOauthLimits,
) {
    val assertions = ClientAssertions(OauthSide.SYSTEM, credentials::findServiceKey)

    val revocable =
        object : RevocableSide {
            override fun prove(assertion: String) = assertions.verify(assertion, endpoints.revoke, attempts.primaryNow())

            override fun spend(assertion: VerifiedClientAssertion) =
                spentAssertions.consumeAssertion(assertion.clientId, assertion.jtiDigest, assertion.expiresAt)

            override fun kindOf(clientId: UUID) = clients.find(clientId)?.kind

            override fun grantOf(token: String): OwnedGrantRef? {
                val claims = tokens.prove(token, attempts.primaryNow())?.claims ?: return null
                return grants.find(claims.grantId)?.row?.let { OwnedGrantRef(it.id, it.familyId, it.clientId) }
            }
        }

    /**
     * One transaction that may create or disclose a credential. Without an activation, or with the side not proven open, it
     * writes nothing; the clearance is asked again as the last step, so one that moved meanwhile commits nothing either.
     */
    fun <T : Any> gated(block: (SystemOauthActivation, SideClearance) -> T): Step<T> =
        transactions.run {
            val active = activation ?: unavailable(INACTIVE)
            val clearance = active.requireOpen()
            val value = block(active, clearance)
            if (active.requireOpen() != clearance) unavailable("side_clearance_moved")
            value
        }

    /** What closes a family of an open side; stops the step otherwise. */
    fun closer(): OauthGrantClosures {
        val active = activation ?: unavailable(INACTIVE)
        active.requireOpen()
        return active.closures
    }

    companion object {
        const val INACTIVE = "system_issuance_inactive"
        private val LOG = LoggerFactory.getLogger(SystemOauthParts::class.java)

        /** Why a request was turned away; ids and secrets of the request are never part of it. */
        fun noteRefusal(
            operation: String,
            error: OauthError,
            reason: String,
        ) {
            LOG.info("event=oauth.refused operation={} error={} reason={}", operation, error.code, reason)
        }

        /** Everything issued under an earlier authorization epoch ended with it. */
        fun requireEpoch(
            clearance: SideClearance,
            issuedUnder: Long,
            denied: OauthError,
        ) {
            if (clearance.epoch != issuedUnder) refuse(denied, "authorization_epoch_advanced")
        }
    }
}

/** The end of a credential that carries [actions]: the earliest limit that applies, action deadlines being exclusive. */
internal fun earliestEnd(
    first: Instant,
    vararg others: Instant?,
): Instant = others.filterNotNull().fold(first) { end, next -> minOf(end, next) }

/** When the last of [actions] stops being usable, or null while one of them has no deadline. */
internal fun lastDeadline(actions: List<SystemActionPin>): Instant? =
    if (actions.any { it.expiresAt == null }) null else actions.mapNotNull { it.expiresAt }.maxOrNull()

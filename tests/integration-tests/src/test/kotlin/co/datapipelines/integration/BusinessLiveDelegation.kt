package co.datapipelines.integration

import co.datapipelines.auth.oauth.BusinessConsentFamilyRepository
import co.datapipelines.auth.oauth.BusinessConsentPins
import co.datapipelines.authorization.DelegatedOperation
import co.datapipelines.authorization.DelegationPickup
import co.datapipelines.authorization.DelegationPreparation
import co.datapipelines.authorization.DelegationSubjectOutcome
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.LockedDelegationConsent
import co.datapipelines.authorization.VerifiedBusinessSession
import io.kotest.matchers.types.shouldBeInstanceOf
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * One Business delegation backend, and the one operation the person of [session] confirmed it may do (#1239 §A.2). It stands
 * for #1296, which will keep the confirmation and own the transaction of the pickup; the issuer it asks is the shipped one.
 */
internal class BusinessLiveDelegation(
    private val business: BusinessLiveInstallation,
    private val script: OauthLiveScript,
    private val at: LivePeer,
    private val session: VerifiedBusinessSession,
) {
    val backend = OauthLiveService(resource = AUDIENCE)
    private val key = UUID.randomUUID()
    private val operation = UUID.randomUUID()

    init {
        register()
    }

    /** The subject token of a first pickup, which only [backend] can exchange. */
    fun subject(): String {
        val consent = confirmed()
        val subjects = BusinessLiveSignIns.issuer(at).delegationSubjects
        val prepared = subjects.prepare(session).shouldBeInstanceOf<DelegationPreparation.Ready>().prepared
        val request = DelegationPickup(UUID.randomUUID(), Digest32.of(ByteArray(Digest32.BYTE_LENGTH) { 1 }), session, consent, prepared)
        val transactions = at.context.getBean("metadataTransactionManager", PlatformTransactionManager::class.java)
        script.businessConsents.live[consent.authorizationId] = consent
        val outcome = TransactionTemplate(transactions).execute { subjects.issueOrReplace(request) }
        return outcome.shouldBeInstanceOf<DelegationSubjectOutcome.Issued>().subject.subjectToken
    }

    private fun register() {
        val rows = business.owner
        rows.update(
            "INSERT INTO business_auth.oauth_delegation_clients (id, label, audience, owner_principal_id, owner_epoch) " +
                "VALUES (?, 'Live backend', ?, ?, 1)",
            backend.id,
            AUDIENCE,
            business.admin,
        )
        rows.update(
            "INSERT INTO business_auth.oauth_delegation_keys (id, client_id, kid, public_jwk_json, valid_from, valid_until) " +
                "VALUES (?, ?, ?, CAST(? AS jsonb), now() - INTERVAL '1 hour', now() + INTERVAL '1 day')",
            key,
            backend.id,
            OauthLiveService.KID,
            backend.publicJwk(),
        )
        rows.update(
            "INSERT INTO business_auth.oauth_delegation_operations (id, client_id, audience, operation_id, operation_version, channel, " +
                "action, resource_id, policy_id, policy_digest, scope, valid_from) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'policy', decode(repeat('ab', 32), 'hex'), 'business', now() - INTERVAL '1 hour')",
            operation,
            backend.id,
            AUDIENCE,
            OPERATION.operationId,
            OPERATION.version,
            OPERATION.channel,
            OPERATION.action,
            OPERATION.resourceId,
        )
    }

    /** What the person confirmed, with the family #1296 opens beside it. */
    private fun confirmed(): LockedDelegationConsent {
        val selection = requireNotNull(session.selection) { "a confirmation needs a selected assignment" }
        val consent =
            LockedDelegationConsent(
                authorizationId = UUID.randomUUID(),
                authorizationRevision = 1,
                principalId = requireNotNull(session.subjectPrincipalId) { "a confirmation needs a person" },
                sid = session.sid,
                sessionRevision = session.sessionRevision,
                contextRevision = session.contextRevision,
                clientId = session.clientId,
                assignmentId = selection.assignmentId,
                assignmentRevision = selection.assignmentRevision,
                delegationClientId = backend.id,
                ownerEpoch = 1,
                enableEpoch = 1,
                delegationKeyId = key,
                operationGrantId = operation,
                operationGrantRevision = 1,
                targetAudience = AUDIENCE,
                operation = OPERATION,
                generation = 1,
                expiresAt = Instant.now().plusSeconds(CONSENT_SECONDS).truncatedTo(ChronoUnit.MICROS),
            )
        val pins =
            BusinessConsentPins(
                authorizationId = consent.authorizationId,
                authorizationRevision = consent.authorizationRevision,
                principalId = consent.principalId,
                sid = consent.sid,
                clientId = consent.clientId,
                delegationClientId = consent.delegationClientId,
                delegationKeyId = consent.delegationKeyId,
                operationGrantId = consent.operationGrantId,
            )
        val families = BusinessConsentFamilyRepository(NamedParameterJdbcTemplate(business.owner))
        check(families.open(UUID.randomUUID(), pins, consent.expiresAt)) { "the family opens" }
        return consent
    }

    private companion object {
        const val AUDIENCE = "https://backend.example.test/api"
        const val CONSENT_SECONDS = 3600L
        val OPERATION = DelegatedOperation("cards.void", 3, "rest", "cards.void", "card-1")
    }
}

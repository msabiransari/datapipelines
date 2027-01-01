package co.datapipelines.application.oauth

import co.datapipelines.application.registry.RegistryRig
import co.datapipelines.auth.oauth.BusinessConsentFamilyRepository
import co.datapipelines.auth.oauth.BusinessOpenOutcome
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.auth.oauth.TokenRequest
import co.datapipelines.authorization.BrowserSessionVerdict
import co.datapipelines.authorization.BusinessBearerMode
import co.datapipelines.authorization.BusinessDelegationConsents
import co.datapipelines.authorization.BusinessGrantVerdict
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.DelegatedOperation
import co.datapipelines.authorization.DelegationConsentState
import co.datapipelines.authorization.DelegationPickup
import co.datapipelines.authorization.DelegationPreparation
import co.datapipelines.authorization.DelegationSubjectOutcome
import co.datapipelines.authorization.DelegationWithdrawal
import co.datapipelines.authorization.DelegationWithdrawalOutcome
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.IssuedDelegationSubject
import co.datapipelines.authorization.LockedDelegationConsent
import co.datapipelines.authorization.OwnerEpochReader
import co.datapipelines.authorization.PreparedDelegation
import co.datapipelines.authorization.VerifiedBusinessSession
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import io.kotest.matchers.types.shouldBeInstanceOf
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** The confirmations #1296 will keep, scripted: the current state of each, with its generation. */
internal class ScriptedDelegations : BusinessDelegationConsents {
    val live = ConcurrentHashMap<UUID, LockedDelegationConsent>()

    @Volatile var unavailable = false

    override fun current(authorizationId: UUID): DelegationConsentState {
        if (unavailable) return DelegationConsentState.Unavailable("consents_unavailable")
        return live[authorizationId]?.let(DelegationConsentState::Live) ?: DelegationConsentState.Ended("confirmation_withdrawn")
    }
}

/**
 * A [BusinessPeopleWorld] with one delegation backend and one person who confirmed, in their open session, that the backend
 * may do one operation on one resource. The world stands in for #1296: it keeps the confirmations and the owners' epochs,
 * and wraps each pickup in the transaction #1296 will own.
 */
internal class BusinessDelegationWorld(
    val rig: RegistryRig,
) {
    val consents = ScriptedDelegations()

    @Volatile var ownerEpoch: Long? = 1
    val people =
        BusinessPeopleWorld(
            rig,
            delegation = BusinessDelegationPolicies(OwnerEpochReader { _, _ -> ownerEpoch }, consents),
        )
    val person: LinkedPerson = people.member()
    val owner: UUID = people.biz.human(people.entries.admin)
    val backend: Backend = backend()
    val opened: BusinessOpenOutcome.Opened = people.session(person)
    val session: VerifiedBusinessSession = verified(opened)
    val consent: LockedDelegationConsent = confirm()
    private val inCaller = TransactionTemplate(rig.bed.transactionManager)

    internal data class Backend(
        val id: UUID,
        val keyId: UUID,
        val operationId: UUID,
    )

    fun verified(of: BusinessOpenOutcome.Opened): VerifiedBusinessSession =
        people.verify(of).shouldBeInstanceOf<BrowserSessionVerdict.Active>().session

    fun backend(
        key: RSAKey = BACKEND_KEY,
        scope: BusinessScope = BusinessScope.BUSINESS,
    ): Backend {
        val backend = Backend(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID())
        sql(
            "INSERT INTO business_auth.oauth_delegation_clients (id, label, audience, owner_principal_id, owner_epoch) " +
                "VALUES (?, 'B', ?, ?, 1)",
            backend.id,
            AUDIENCE,
            owner,
        )
        sql(
            "INSERT INTO business_auth.oauth_delegation_keys (id, client_id, kid, public_jwk_json, valid_from, valid_until) " +
                "VALUES (?, ?, ?, CAST(? AS jsonb), now() - INTERVAL '1 hour', now() + INTERVAL '1 day')",
            backend.keyId,
            backend.id,
            KID,
            key.toPublicJWK().toJSONString(),
        )
        sql(
            "INSERT INTO business_auth.oauth_delegation_operations (id, client_id, audience, operation_id, operation_version, channel, " +
                "action, resource_id, policy_id, policy_digest, scope, tenant_id, valid_from) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'policy', decode(repeat('ab', 32), 'hex'), ?, ?, now() - INTERVAL '1 hour')",
            backend.operationId,
            backend.id,
            AUDIENCE,
            OPERATION.operationId,
            OPERATION.version,
            OPERATION.channel,
            OPERATION.action,
            OPERATION.resourceId,
            if (scope.tenantId == null) "business" else "tenant",
            scope.tenantId,
        )
        return backend
    }

    /** Records what [of] confirmed for [at], as #1296 will, and opens the family of the confirmation. */
    fun confirm(
        at: Backend = backend,
        of: VerifiedBusinessSession = session,
        seconds: Long = CONSENT_SECONDS,
    ): LockedDelegationConsent {
        val selection = requireNotNull(of.selection)
        val consent =
            LockedDelegationConsent(
                authorizationId = UUID.randomUUID(),
                authorizationRevision = 1,
                principalId = requireNotNull(of.subjectPrincipalId),
                sid = of.sid,
                sessionRevision = of.sessionRevision,
                contextRevision = of.contextRevision,
                clientId = of.clientId,
                assignmentId = selection.assignmentId,
                assignmentRevision = selection.assignmentRevision,
                delegationClientId = at.id,
                ownerEpoch = 1,
                enableEpoch = 1,
                delegationKeyId = at.keyId,
                operationGrantId = at.operationId,
                operationGrantRevision = 1,
                targetAudience = AUDIENCE,
                operation = OPERATION,
                generation = 1,
                expiresAt = Instant.now().plusSeconds(seconds).truncatedTo(ChronoUnit.MICROS),
            )
        val families = BusinessConsentFamilyRepository(NamedParameterJdbcTemplate(rig.bed.dataSource))
        check(families.open(UUID.randomUUID(), consent.pins(), consent.expiresAt)) { "the family opens" }
        return consent
    }

    fun prepare(
        of: VerifiedBusinessSession = session,
        replica: BusinessIssuerReplica = people.replicaA,
    ): DelegationPreparation = replica.issuer.delegationSubjects.prepare(of)

    fun prepared(of: VerifiedBusinessSession = session): PreparedDelegation =
        prepare(of).shouldBeInstanceOf<DelegationPreparation.Ready>().prepared

    /**
     * One pickup inside the transaction #1296 will own: the generation advances with the token or not at all. [inside] runs
     * after the issuer answered and before that transaction ends.
     */
    fun pickup(
        generation: Long = nextGeneration(),
        of: VerifiedBusinessSession = session,
        named: LockedDelegationConsent = consent,
        prepared: PreparedDelegation = prepared(of),
        inside: () -> Unit = {},
    ): DelegationSubjectOutcome {
        val before = consents.live[named.authorizationId]
        val advanced = named.copy(generation = generation)
        val request = DelegationPickup(UUID.randomUUID(), Digest32.of(ByteArray(Digest32.BYTE_LENGTH) { 1 }), of, advanced, prepared)
        val outcome =
            inCaller.execute { status ->
                consents.live[named.authorizationId] = advanced
                people.replicaB.issuer.delegationSubjects
                    .issueOrReplace(request)
                    .also { answer ->
                        inside()
                        if (answer !is DelegationSubjectOutcome.Issued) {
                            check(status.isRollbackOnly) { "a refusal takes the request back" }
                            status.setRollbackOnly()
                        }
                    }
            }
        if (outcome !is DelegationSubjectOutcome.Issued) {
            if (before == null) consents.live.remove(named.authorizationId) else consents.live[named.authorizationId] = before
        }
        return requireNotNull(outcome)
    }

    fun nextGeneration(): Long = (consents.live[consent.authorizationId]?.generation ?: 0) + 1

    fun subject(): IssuedDelegationSubject = pickup().shouldBeInstanceOf<DelegationSubjectOutcome.Issued>().subject

    fun assertion(
        clientId: UUID = backend.id,
        key: RSAKey = BACKEND_KEY,
        audience: String = SystemOauthWorld.ENDPOINTS.token,
    ): String = ClientAssertionFixture.signed(clientId, audience, key, KID)

    fun exchange(
        subjectToken: String,
        assertion: String = assertion(),
        resource: String = AUDIENCE,
        scope: String? = null,
        workspaceId: UUID? = null,
        clientId: UUID? = null,
    ): TokenOutcome = people.exchange(TokenRequest.Exchange(clientId, assertion, subjectToken, resource, scope, workspaceId))

    fun exchanged(subjectToken: String): String = exchange(subjectToken).shouldBeInstanceOf<TokenOutcome.Issued>().accessToken

    fun verify(
        bearer: String,
        audience: String = AUDIENCE,
        mode: BusinessBearerMode = BusinessBearerMode.DELEGATED,
    ): BusinessGrantVerdict =
        people.replicaB.issuer.grantVerifier
            .verify(bearer, audience, mode)

    fun withdraw(change: (DelegationWithdrawal) -> DelegationWithdrawal = { it }): DelegationWithdrawalOutcome {
        val own = DelegationWithdrawal(consent.authorizationId, 1, person.principalId, UUID.randomUUID().toString())
        return people.replicaB.issuer.delegationWithdrawals
            .withdraw(change(own))
    }

    fun claims(token: String): JWTClaimsSet = requireNotNull(SignedJWT.parse(token).jwtClaimsSet)

    /** A change of stored state that must reach a row. */
    fun sql(
        statement: String,
        vararg values: Any?,
    ) {
        check(rig.bed.migrator.update(statement, *values) >= 1) { "the change reached a row" }
    }

    companion object {
        const val AUDIENCE = "https://backend.example.test/api"
        const val KID = "backend-key-1"
        val OPERATION = DelegatedOperation("cards.void", 3, "rest", "cards.void", "card-1")
        val BACKEND_KEY: RSAKey = RSAKeyGenerator(2048).keyID(KID).generate()
        val REFUSED = TokenOutcome.Refused(OauthError.INVALID_GRANT)
        private const val CONSENT_SECONDS = 3600L
    }
}

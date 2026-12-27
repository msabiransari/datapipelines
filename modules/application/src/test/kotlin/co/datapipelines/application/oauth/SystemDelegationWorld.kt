package co.datapipelines.application.oauth

import co.datapipelines.auth.LoginMethod
import co.datapipelines.auth.ManagementMfaMode
import co.datapipelines.auth.MemberAuthenticator
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.SystemSignInOpener
import co.datapipelines.auth.oauth.AuthorizeOutcome
import co.datapipelines.auth.oauth.AuthorizeRequest
import co.datapipelines.auth.oauth.DelegationSelectors
import co.datapipelines.auth.oauth.NewSystemConsentFamily
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.PresentedSignIn
import co.datapipelines.auth.oauth.SignInPin
import co.datapipelines.auth.oauth.SystemCeremonyRepository
import co.datapipelines.auth.oauth.SystemConsentFamilyRepository
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.auth.oauth.TokenRequest
import co.datapipelines.authorization.DelegationWithdrawal
import co.datapipelines.authorization.DelegationWithdrawalOutcome
import co.datapipelines.authorization.LockedSystemConsent
import co.datapipelines.authorization.SystemActionPin
import co.datapipelines.authorization.SystemConsentDecision
import co.datapipelines.authorization.SystemConsentRequest
import co.datapipelines.authorization.SystemDelegationConsents
import co.datapipelines.authorization.SystemDelegationParty
import co.datapipelines.authorization.SystemDelegationSelectors
import co.datapipelines.authorization.SystemGrantVerdict
import co.datapipelines.authorization.SystemUseTarget
import co.datapipelines.authorization.WriteChannel
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.SignedJWT
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** The registry of confirmations that #1333 will deliver, scripted. It answers like a real one: exactly one match or none. */
internal class ScriptedConsents : SystemDelegationConsents {
    val live = ConcurrentHashMap<UUID, LockedSystemConsent>()

    @Volatile var unavailable = false

    override fun forPickup(request: SystemConsentRequest): SystemConsentDecision {
        if (unavailable) return SystemConsentDecision.Unavailable("consents_unavailable")
        val matching =
            live.values.filter {
                it.member == request.member && it.origin.clientId == request.originClientId &&
                    it.audience == request.audience && it.selectors == request.selectors
            }
        return matching.singleOrNull()?.let(SystemConsentDecision::Live) ?: SystemConsentDecision.Denied("no_single_confirmation")
    }

    override fun current(authorizationId: UUID): SystemConsentDecision {
        if (unavailable) return SystemConsentDecision.Unavailable("consents_unavailable")
        return live[authorizationId]?.let(SystemConsentDecision::Live) ?: SystemConsentDecision.Denied("confirmation_withdrawn")
    }
}

/**
 * A [SystemOauthWorld] with one delegation backend and one member who is signed in through the browser application and
 * confirmed that the backend may run one operation on one resource for them.
 */
internal class SystemDelegationWorld(
    /**
     * #1239 round 3: the member signed in without a code at a local installation, where an authenticator is not required. Its
     * record holds the revocation epoch the sign-in read (1: the member's active authenticator, never challenged), and
     * replicas A and B do not require an authenticator; [requiring] is the same installation's application that does.
     */
    withoutCode: Boolean = false,
) : AutoCloseable {
    val base = SystemOauthWorld(mode = if (withoutCode) ManagementMfaMode.NOT_REQUIRED else ManagementMfaMode.REQUIRED)
    val requiring by lazy { base.Replica(true, ManagementMfaMode.REQUIRED) }
    val signIn: PresentedSignIn = if (withoutCode) signInWithoutCode() else base.signIn()
    val resourceId: UUID = UUID.randomUUID()
    val backend: UUID = backend()

    /** The member's own bearer; minting it created the originating authorities the confirmation rests on. */
    val memberBearer: String = base.memberBearer(signIn)
    val consent: LockedSystemConsent = confirm(backend)

    /** A sign-in that verified no code, recorded by the shipped opener with the account it proved. */
    private fun signInWithoutCode(): PresentedSignIn {
        val epoch = MemberAuthenticator.revocationEpoch(MfaRepository(base.fixture.jdbc).findAuthenticator(base.member))
        val opener = SystemSignInOpener(SystemCeremonyRepository(base.fixture.jdbc), SystemOauthWorld.ORIGIN, Duration.ofHours(8))
        val record = opener.openWithoutFactor(base.member, LoginMethod.PWD, null, epoch, Instant.now())
        return PresentedSignIn(SignInPin(base.member, record.id, null, epoch), LoginMethod.PWD, null, null)
    }

    /** What [requiring] answers for the same request: it reads the session as absent, as its request filter does. */
    fun authorizeAtRequiring(request: AuthorizeRequest = pickupRequest()): AuthorizeOutcome = requiring.backend.authorize(request, null)

    /** Another delegation backend that the member also admitted, with a key of its own under the same name. */
    fun backend(key: RSAKey = BACKEND_KEY): UUID {
        val id = base.client("serving_delegation", "delegation", null, emptyList())
        base.admit(id, base.member, base.workspace, listOf(SystemOauthWorld.action(ACTION)))
        base.owner.update(
            "INSERT INTO public.oauth_system_delegation_keys (id, client_id, kid, public_jwk_json, valid_from, valid_until) " +
                "VALUES (gen_random_uuid(), ?, ?, CAST(? AS jsonb), now() - INTERVAL '1 hour', now() + INTERVAL '1 day')",
            id,
            KID,
            key.toPublicJWK().toJSONString(),
        )
        return id
    }

    /** Records the member's confirmation for [backendId], as the owning registry will, and opens its family. */
    fun confirm(
        backendId: UUID,
        seconds: Long = CONSENT_SECONDS,
    ): LockedSystemConsent {
        val origin = base.admissionOf(base.browser)
        val target = base.admissionOf(backendId)
        val authority =
            base.owner.queryForMap(
                "SELECT id, revision, expires_at FROM public.oauth_system_origin_authorities WHERE ceremony_id = ? AND action = ?",
                signIn.pin.ceremonyId,
                ACTION,
            )
        val consent =
            LockedSystemConsent(
                authorizationId = UUID.randomUUID(),
                authorizationRevision = 1,
                familyId = UUID.randomUUID(),
                member = signIn.pin.member(),
                selectors = SystemDelegationSelectors(base.workspace, backendId, KID, resourceId, OPERATION, 3, WriteChannel.REST, ACTION),
                audience = SystemOauthWorld.RESOURCE,
                originAuthorityId = authority["id"] as UUID,
                originAuthorityRevision = authority["revision"] as Long,
                origin = party(origin),
                backend = party(target),
                backendKeyRevision = 1,
                expiresAt = Instant.now().plusSeconds(seconds).truncatedTo(ChronoUnit.MICROS),
            )
        check(SystemConsentFamilyRepository(base.fixture.jdbc).open(familyOf(consent))) { "the family opens" }
        base.consents.live[consent.authorizationId] = consent
        return consent
    }

    private fun party(admission: ProjectedAdmission) =
        SystemDelegationParty(
            clientId = admission.clientId,
            incarnation = 1,
            admissionId = admission.id,
            admissionRevision = admission.revision,
            action = admission.actions.single { it.action == ACTION },
        )

    private fun familyOf(consent: LockedSystemConsent) =
        NewSystemConsentFamily(
            id = consent.familyId,
            authorizationId = consent.authorizationId,
            authorizationRevision = consent.authorizationRevision,
            authorityId = consent.originAuthorityId,
            authorityRevision = consent.originAuthorityRevision,
            originClientId = consent.origin.clientId,
            backendClientId = consent.backend.clientId,
            signIn = consent.member.pin(),
            expiresAt = consent.expiresAt,
        )

    fun pickupRequest(change: (DelegationSelectors) -> DelegationSelectors = { it }): AuthorizeRequest {
        val named = consent.selectors
        val selectors =
            DelegationSelectors(
                workspaceId = named.workspaceId,
                backendId = named.backendId,
                kid = named.kid,
                resourceId = named.resourceId,
                operationId = named.operationId,
                version = named.version,
                channel = named.channel.wire,
                action = named.action,
            )
        return base.authorizeRequest().copy(pickup = change(selectors))
    }

    fun authorize(
        request: AuthorizeRequest = pickupRequest(),
        by: PresentedSignIn? = signIn,
    ): AuthorizeOutcome = base.replicaA.backend.authorize(request, by)

    fun pickupCode(): String {
        val outcome = authorize()
        check(outcome is AuthorizeOutcome.Code) { "expected a code, got $outcome" }
        return outcome.code
    }

    fun redemption(
        code: String,
        clientId: UUID = base.browser,
        verifier: String = SystemOauthWorld.VERIFIER,
    ) = TokenRequest.Pickup(
        code = code,
        clientId = clientId,
        redirectUri = SystemOauthWorld.REDIRECT,
        resource = SystemOauthWorld.RESOURCE,
        codeVerifier = verifier,
        origin = SystemOauthWorld.ORIGIN,
    )

    /** Replica B redeems what replica A issued. */
    fun token(request: TokenRequest): TokenOutcome = base.replicaB.backend.token(request, "corr-1239")

    fun subject(): TokenOutcome.Subject {
        val outcome = token(redemption(pickupCode()))
        check(outcome is TokenOutcome.Subject) { "expected a subject token, got $outcome" }
        return outcome
    }

    fun assertion(
        clientId: UUID = backend,
        key: RSAKey = BACKEND_KEY,
        audience: String = SystemOauthWorld.ENDPOINTS.token,
    ): String = ClientAssertionFixture.signed(clientId, audience, key, KID)

    fun exchange(
        subjectToken: String,
        assertion: String = assertion(),
        resource: String = SystemOauthWorld.RESOURCE,
        scope: String? = null,
        workspaceId: UUID? = null,
        clientId: UUID? = null,
    ): TokenOutcome = token(TokenRequest.Exchange(clientId, assertion, subjectToken, resource, scope, workspaceId))

    fun delegated(): String {
        val outcome = exchange(subject().subjectToken)
        check(outcome is TokenOutcome.Issued) { "expected a token, got $outcome" }
        return outcome.accessToken
    }

    fun target(change: (SystemUseTarget) -> SystemUseTarget = { it }): SystemUseTarget {
        val named = consent.selectors
        val id = named.resourceId.toString()
        return change(SystemUseTarget(named.workspaceId, id, named.version, named.channel, named.operationId))
    }

    fun verify(
        bearer: String,
        target: SystemUseTarget = target(),
        action: String = ACTION,
    ): SystemGrantVerdict = SystemGrantVerification(base.replicaA.parts).verify(bearer, SystemOauthWorld.RESOURCE, target, action)

    /** The member's own withdrawal of the confirmation, at replica A. */
    fun withdraw(): DelegationWithdrawalOutcome =
        SystemOauthFacade.withdrawals(base.replicaA.spec).withdraw(
            DelegationWithdrawal(consent.authorizationId, 1, signIn.pin.memberId, UUID.randomUUID().toString()),
        )

    fun claims(token: String) = requireNotNull(SignedJWT.parse(token).jwtClaimsSet)

    /** The browser application's own approval, replaced as an administrator would. */
    fun changeActions(
        clientId: UUID,
        change: (List<SystemActionPin>) -> List<SystemActionPin>,
    ) = base.change(clientId) { it.copy(actions = change(it.actions)) }

    override fun close() = base.close()

    companion object {
        const val ACTION = SystemOauthWorld.WRITE
        const val OPERATION = "dashboard.op"
        const val KID = "backend-key-1"
        private const val CONSENT_SECONDS = 3600L
        val BACKEND_KEY: RSAKey = RSAKeyGenerator(2048).keyID(KID).generate()
        val REFUSED = TokenOutcome.Refused(OauthError.INVALID_GRANT)
    }
}

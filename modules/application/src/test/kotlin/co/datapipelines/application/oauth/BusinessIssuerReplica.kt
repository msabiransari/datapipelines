package co.datapipelines.application.oauth

import co.datapipelines.application.registry.RegistryRig
import co.datapipelines.application.transition.BusinessOauthActivationSpec
import co.datapipelines.application.transition.ConditionalTransitions
import co.datapipelines.auth.oauth.AuthorizeOutcome
import co.datapipelines.auth.oauth.AuthorizeRequest
import co.datapipelines.auth.oauth.BusinessUpstream
import co.datapipelines.auth.oauth.ClientBudget
import co.datapipelines.auth.oauth.ClientCharge
import co.datapipelines.auth.oauth.ClientEndpoint
import co.datapipelines.auth.oauth.IssuerEndpoints
import co.datapipelines.auth.oauth.ManagementSessionReader
import co.datapipelines.auth.oauth.OauthBackend
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.auth.oauth.RevokeOutcome
import co.datapipelines.auth.oauth.RevokeRequest
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.auth.oauth.TokenRequest
import co.datapipelines.auth.oauth.UpstreamAnswer
import co.datapipelines.auth.oauth.UpstreamSecrets
import co.datapipelines.auth.oauth.UpstreamStart
import co.datapipelines.auth.oauth.UpstreamVerdict
import co.datapipelines.authorization.TenantAccessState
import co.datapipelines.authorization.TenantAccessVerdict
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** One replica of the Business issuer on [rig]'s database, assembled the way a host will. */
internal class BusinessIssuerReplica(
    rig: RegistryRig,
    side: ScriptedSide,
    tenantAccess: (UUID, UUID) -> TenantAccessVerdict,
    people: BusinessHumanPolicies = BusinessHumanPolicies(),
    upstream: BusinessUpstream = ScriptedUpstream(),
    active: Boolean = true,
    delegation: BusinessDelegationPolicies = BusinessDelegationPolicies(),
    transitions: (ConditionalTransitions) -> ConditionalTransitions = { it },
    registration: RegistrationSwitch = RegistrationSwitch(),
    endpoints: IssuerEndpoints = SystemOauthWorld.ENDPOINTS,
) {
    private val bed = rig.bed
    private val jdbc = NamedParameterJdbcTemplate(registration.over(bed.dataSource))
    private val keys = IssuerKeyReplica(jdbc, bed.transactionManager, OauthSide.BUSINESS)

    /** The assembly's own activation, with only the transition port behind [transitions]. */
    private val activation: BusinessOauthActivation by lazy {
        val access = TenantAccessState(tenantAccess)
        val real = bed.recovery.businessOauthActivation(BusinessOauthActivationSpec(side, side, access, people, delegation))
        BusinessOauthActivation(side, side, access, people, delegation, real.closures, transitions(real.transitions))
    }
    val sealer = ContextSealer()
    val spec =
        BusinessOauthSpec(
            endpoints = endpoints,
            jdbc = jdbc,
            transactionManager = bed.transactionManager,
            signingKeys = keys.keys,
            metadata = bed.runtime,
            sealer = sealer,
            upstream = upstream,
            attemptTtl = Duration.ofMinutes(ATTEMPT_MINUTES),
            codeTtl = Duration.ofMinutes(CODE_MINUTES),
            activation = if (active) activation else null,
        )
    val issuer = BusinessOauthFacade.create(NoSystemIssuer, spec)

    companion object {
        private const val ATTEMPT_MINUTES = 10L
        private const val CODE_MINUTES = 5L

        /** Everything the issuer stored; the registry has its own reset. */
        fun clear(rig: RegistryRig) {
            listOf(
                "oauth_write_provenance",
                "oauth_grants",
                "page_proofs",
                "session_bearers",
                "opening_grants",
                "oauth_codes",
                "oauth_attempts",
                "oauth_sign_in_proofs",
                "oauth_families",
                "oauth_revocations",
                "oauth_assertion_ids",
                "oauth_issuer_key_commands",
                "oauth_signing_keys",
                "oauth_delegation_operations",
                "oauth_delegation_keys",
                "oauth_delegation_clients",
            ).forEach { rig.bed.migrator.execute("TRUNCATE business_auth.$it CASCADE") }
        }
    }
}

/** Business flows never reach the System issuer, which only ever says that it does not know their clients. */
internal object NoSystemIssuer : OauthBackend {
    override fun clientBudget(
        clientId: UUID?,
        assertion: String?,
        endpoint: ClientEndpoint,
    ): ClientBudget = ClientBudget.Unknown

    override fun authorize(
        request: AuthorizeRequest,
        session: ManagementSessionReader,
    ): AuthorizeOutcome = error("the System issuer was asked")

    override fun resume(
        locator: String?,
        session: ManagementSessionReader,
    ): AuthorizeOutcome = error("the System issuer was asked")

    override fun token(
        request: TokenRequest,
        correlationId: String,
    ): TokenOutcome = error("the System issuer was asked")

    override fun revoke(
        request: RevokeRequest,
        charge: ClientCharge,
        correlationId: String,
    ): RevokeOutcome = error("the System issuer was asked")
}

/** A provider that signs in whoever the test says. Each answer code names one verdict, and the secrets sent out are kept. */
internal class ScriptedUpstream : BusinessUpstream {
    @Volatile var start: (UpstreamSecrets) -> UpstreamStart = { UpstreamStart.Ready("https://idp.example/authorize?state=${it.state}", it) }

    private val verdicts = ConcurrentHashMap<String, UpstreamVerdict>()
    private val begun = ConcurrentHashMap<String, UpstreamSecrets>()

    /** How often the provider was contacted, to start a sign-in and to exchange its code. */
    val starts = AtomicInteger()
    val exchanges = AtomicInteger()

    /** Runs while the provider answers, between the two halves of a callback. */
    @Volatile var onVerify: () -> Unit = {}

    /** A real provider accepts each of its codes once. */
    @Volatile var onceOnly = false

    /** [at] is when the provider authenticated the person and [end] the end of its token, in whole seconds as a token has them. */
    fun signsIn(
        issuer: String,
        subject: String,
        at: Instant = Instant.now(),
        end: Instant = Instant.now().plusSeconds(TOKEN_SECONDS),
        email: String? = null,
    ): String =
        answers(
            UpstreamVerdict.Verified(
                issuer = issuer,
                subject = subject,
                authenticatedAt = at.truncatedTo(ChronoUnit.SECONDS),
                verifiedEmail = email,
                assertionExpiresAt = end.truncatedTo(ChronoUnit.SECONDS),
            ),
        )

    fun answers(verdict: UpstreamVerdict): String = "code-${UUID.randomUUID()}".also { verdicts[it] = verdict }

    override fun begin(providerId: UUID): UpstreamStart {
        val secrets = UpstreamSecrets("state-${UUID.randomUUID()}", "nonce-${UUID.randomUUID()}", "verifier-${UUID.randomUUID()}")
        begun[secrets.state] = secrets
        starts.incrementAndGet()
        return start(secrets)
    }

    /** It answers only for the very secrets this state was begun with, as a real provider's nonce and verifier would. */
    override fun verify(
        providerId: UUID,
        secrets: UpstreamSecrets,
        answer: UpstreamAnswer,
    ): UpstreamVerdict {
        exchanges.incrementAndGet()
        onVerify()
        val sent = begun[secrets.state]
        val same = sent != null && sent.nonce == secrets.nonce && sent.codeVerifier == secrets.codeVerifier
        val verdict = if (onceOnly) verdicts.remove(answer.code) else verdicts[answer.code]
        return if (same) verdict ?: UpstreamVerdict.Refused("code_unknown") else UpstreamVerdict.Refused("nonce_mismatch")
    }

    private companion object {
        const val TOKEN_SECONDS = 3600L
    }
}

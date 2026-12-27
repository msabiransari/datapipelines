package co.datapipelines.application.oauth

import co.datapipelines.application.business.BusinessScenario
import co.datapipelines.application.registry.AdmissionCreateCmd
import co.datapipelines.application.registry.BusinessTrustedOrigins
import co.datapipelines.application.registry.ClientCreateCmd
import co.datapipelines.application.registry.ClientProfileView
import co.datapipelines.application.registry.ClientUpdateCmd
import co.datapipelines.application.registry.EntryFixture
import co.datapipelines.application.registry.EntryPair
import co.datapipelines.application.registry.EntryWorld
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.application.registry.RegistryRig
import co.datapipelines.application.registry.TenantBindingCreateCmd
import co.datapipelines.application.transition.ConditionalTransitions
import co.datapipelines.application.transition.RecordingCondition
import co.datapipelines.auth.business.BusinessClientAdmissionRow
import co.datapipelines.auth.oauth.AuthorizeOutcome
import co.datapipelines.auth.oauth.AuthorizeRequest
import co.datapipelines.auth.oauth.BusinessCallback
import co.datapipelines.auth.oauth.BusinessOpenOutcome
import co.datapipelines.auth.oauth.BusinessOpenRequest
import co.datapipelines.auth.oauth.IssuerEndpoints
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.auth.oauth.TokenRequest
import co.datapipelines.authorization.BrowserProofProfile
import co.datapipelines.authorization.BrowserSessionProofs
import co.datapipelines.authorization.BrowserSessionVerdict
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.EligibilityAnswerV1
import co.datapipelines.authorization.EligibilityHook
import co.datapipelines.authorization.EligibilityRequestV1
import co.datapipelines.authorization.EligibleCandidate
import co.datapipelines.authorization.LinkIntentReader
import co.datapipelines.authorization.ManagedOnboardingRegistration
import co.datapipelines.authorization.TenantAccessVerdict
import co.datapipelines.authorization.TransitionCommand
import co.datapipelines.authorization.TransitionOutcome
import co.datapipelines.authorization.VerifiedTransitionContext
import io.kotest.matchers.types.shouldBeInstanceOf
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/** One linked person with the identity their provider signs them in as. */
internal data class LinkedPerson(
    val principalId: UUID,
    val linkId: UUID,
    val subject: String,
)

/** One application a person signs in at. */
internal data class SignInApp(
    val clientId: UUID,
    val origin: String?,
    val redirect: String,
)

/** What a browser holds between the steps of one sign-in. */
internal class Browser(
    val attempt: String,
    val upstreamState: String,
)

/** The real transition port, with a moment before a logout is asked for and one before its caller goes on with the answer. */
internal class HookedTransitions(
    private val real: ConditionalTransitions,
    private val before: (ConditionalTransitions, TransitionCommand, VerifiedTransitionContext) -> Unit,
    private val after: () -> Unit,
) : ConditionalTransitions by real {
    override fun beginIf(
        command: TransitionCommand,
        verifiedContext: VerifiedTransitionContext,
        condition: RecordingCondition,
    ): TransitionOutcome {
        before(real, command, verifiedContext)
        return real.beginIf(command, verifiedContext, condition).also { after() }
    }
}

/**
 * One Business installation whose people sign in at a scripted provider (#1239 §A.2), on real PostgreSQL behind the shipped
 * registry, directory and administration, with two replicas of the issuer. Every step may run on another replica.
 */
internal class BusinessPeopleWorld(
    val rig: RegistryRig,
    onboarding: Boolean = false,
    active: Boolean = true,
    delegation: BusinessDelegationPolicies = BusinessDelegationPolicies(),
    linkIntents: LinkIntentReader? = null,
) {
    val biz: BusinessScenario = rig.biz
    val side = ScriptedSide()
    val upstream = ScriptedUpstream()

    /** The link intents #1254 will own, unless the world was given another reader. */
    val intents = ScriptedIntents()

    /** Runs after a real logout transition was recorded and before the sign-in that asked for it goes on. */
    @Volatile var afterLogout: () -> Unit = {}

    /** Runs before that transition is asked for, with the real port and the very command. */
    @Volatile var beforeLogout: (ConditionalTransitions, TransitionCommand, VerifiedTransitionContext) -> Unit = { _, _, _ -> }

    /** What the replicas read as the origin of a registered application, beside its stored row. */
    val registration = RegistrationSwitch()

    @Volatile var tenantAccess: (UUID, UUID) -> TenantAccessVerdict = { _, _ -> TenantAccessVerdict.Allowed(1) }

    @Volatile var eligibility: (EligibilityRequestV1) -> EligibilityAnswerV1 = ::everyone
    val asked = CopyOnWriteArrayList<EligibilityRequestV1>()

    val entries: EntryWorld

    /** The issuer of the registered provider, whose verified namespace every link is made in. */
    val issuer: String = "${rig.issuerBase}/corp"
    val role: UUID
    val pair: EntryPair
    val app: SignInApp
    val replicaA: BusinessIssuerReplica
    val replicaB: BusinessIssuerReplica
    private val replicas: (IssuerEndpoints) -> BusinessIssuerReplica

    init {
        rig.reset()
        BusinessIssuerReplica.clear(rig)
        entries = EntryWorld(rig)
        biz.definer(entries.admin)
        role = biz.standardRole(entries.admin, biz.ordinaryPermission(entries.admin))
        pair = entries.pair("school")
        app = SignInApp(pair.client.id, pair.origin, pair.redirect)
        val policies =
            BusinessHumanPolicies(
                eligibility = EligibilityHook { request -> eligibility(request.also(asked::add)) },
                onboarding = if (onboarding) ManagedOnboardingRegistration { _, _ -> true } else ManagedOnboardingRegistration.NONE,
                linkIntents = linkIntents ?: intents,
            )
        replicas = { endpoints ->
            BusinessIssuerReplica(
                rig,
                side,
                { principal, tenant -> tenantAccess(principal, tenant) },
                policies,
                upstream,
                active,
                delegation,
                { real -> HookedTransitions(real, { port, command, caller -> beforeLogout(port, command, caller) }) { afterLogout() } },
                registration,
                endpoints,
            )
        }
        replicaA = replicas(SystemOauthWorld.ENDPOINTS)
        replicaB = replicas(SystemOauthWorld.ENDPOINTS)
    }

    /** The same issuer on another address, over the same database: for it other origins are its own site. */
    fun replicaAt(issuer: String): BusinessIssuerReplica = replicas(IssuerEndpoints(issuer))

    private fun everyone(request: EligibilityRequestV1): EligibilityAnswerV1 =
        EligibilityAnswerV1.Answered(
            request.candidates.map {
                EligibleCandidate(it.assignmentId, it.scope, request.primaryTime.minusSeconds(MINUTE), request.primaryTime.plusSeconds(DAY))
            },
        )

    // ---- people ------------------------------------------------------------------------------------------------------

    /** A person linked at the real provider and admitted to [apps] at Business scope, holding no assignment yet. */
    fun linked(vararg apps: SignInApp = arrayOf(app)): LinkedPerson {
        val person = biz.human(entries.admin)
        val subject = "sub-$person"
        val link = link(person, subject)
        apps.forEach { bind(admit(it, person), null) }
        return LinkedPerson(person, link, subject)
    }

    fun link(
        principalId: UUID,
        subject: String,
    ): UUID {
        val link =
            biz.stageVerifiedPendingLink(
                principalId,
                email = "$subject@example.test",
                subject = subject,
                providerId = entries.provider.id,
                issuer = issuer,
            )
        biz.applied(BusinessAdminCommand.ActivateIdentityLink(link, 1L), entries.admin)
        return link
    }

    /** A linked person with one Business-wide assignment: the ordinary case that opens straight into it. */
    fun member(): LinkedPerson = linked().also { assign(it.principalId, BusinessScope.BUSINESS) }

    fun assign(
        principalId: UUID,
        scope: BusinessScope,
    ): UUID = biz.granted(entries.admin, biz.grant(principalId, role, scope), approved = false)

    fun admit(
        at: SignInApp,
        principalId: UUID,
    ): UUID =
        rig.business
            .createAdmission(entries.operator, AdmissionCreateCmd(at.clientId, principalId, EntryWorld.AUDIENCE))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessClientAdmissionRow>>()
            .value.id

    fun bind(
        admission: UUID,
        tenant: UUID?,
    ) {
        rig.business
            .createTenantBinding(
                entries.operator,
                TenantBindingCreateCmd(admission, if (tenant == null) "business" else "tenant", tenant),
            ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
    }

    /** A tenant [person] belongs to and is admitted at, with an assignment there. */
    fun tenantOf(
        person: LinkedPerson,
        admission: UUID,
    ): UUID {
        val tenant = biz.tenant(entries.admin)
        biz.member(entries.admin, tenant, person.principalId)
        bind(admission, tenant)
        assign(person.principalId, BusinessScope.tenant(tenant))
        return tenant
    }

    /** An installed application with an app-claimed HTTPS return and no browser of its own. */
    fun nativeApp(): SignInApp {
        val redirect = "$NATIVE_ORIGIN/claimed"
        val listed = rig.businessOver(rig.bed.authority, BusinessTrustedOrigins(nativeRedirect = setOf(NATIVE_ORIGIN)))
        val native = EntryFixture(rig.system, listed)
        val client =
            listed
                .createClient(
                    entries.operator,
                    ClientCreateCmd(
                        code = "entry-native",
                        displayName = "Native",
                        kind = "native",
                        redirects = listOf(redirect),
                        audiences = listOf(EntryWorld.AUDIENCE),
                    ),
                ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
                .value.client.id
        val binding = entries.binding(client, "native")
        val approval = native.approve(entries.superAdmin, entries.provider.id, null, redirect, kind = "native")
        native.bind(entries.operator, client, approval, binding.id, EntryWorld.AUDIENCE, null)
        return SignInApp(client, null, redirect)
    }

    /** Ends the application's entry, the first half of a move: a client with a live entry keeps its origin. */
    fun endEntry() {
        rig.entries.end(entries.operator, pair.entry).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
    }

    /** Moves the registered origin and return of the application whose entry ended. */
    fun moveRegistration(origin: String) {
        entries.updateClient(app.clientId) {
            ClientUpdateCmd(expectedRevision = it, browserOrigin = origin, redirects = listOf("$origin/cb"))
        }
    }

    /** Moves the application to [origin] with the real commands and binds a fresh entry there. */
    fun moveApp(origin: String): SignInApp {
        endEntry()
        moveRegistration(origin)
        val approval = rig.entries.approve(entries.superAdmin, entries.provider.id, origin, "$origin/cb")
        rig.entries.bind(entries.operator, app.clientId, approval, pair.binding.id, EntryWorld.AUDIENCE)
        return SignInApp(app.clientId, origin, "$origin/cb")
    }

    // ---- the steps of a sign-in --------------------------------------------------------------------------------------

    fun authorizeRequest(
        at: SignInApp = app,
        resource: String = EntryWorld.AUDIENCE,
        redirect: String = at.redirect,
        scope: String? = null,
        providerId: UUID? = null,
        workspaceId: UUID? = null,
    ) = AuthorizeRequest(at.clientId, redirect, STATE, SystemOauthWorld.CHALLENGE, resource, scope, workspaceId, providerId)

    /** A management session of this server means nothing here, so every request arrives without one. */
    fun authorize(
        request: AuthorizeRequest = authorizeRequest(),
        replica: BusinessIssuerReplica = replicaA,
    ): AuthorizeOutcome = replica.issuer.oauth.authorize(request, null)

    fun begin(
        at: SignInApp = app,
        replica: BusinessIssuerReplica = replicaA,
    ): Browser {
        val started =
            authorize(authorizeRequest(at), replica)
                .shouldBeInstanceOf<AuthorizeOutcome.UpstreamRequired>()
        return Browser(started.locator, started.location.substringAfter("state="))
    }

    fun callback(
        browser: Browser,
        code: String?,
        locator: String? = browser.attempt,
        registrationId: String = entries.provider.registrationId,
        replica: BusinessIssuerReplica = replicaB,
    ): AuthorizeOutcome =
        replica.issuer.signIn.callback(
            BusinessCallback(
                registrationId = registrationId,
                state = browser.upstreamState,
                code = code,
                issuer = null,
                locator = locator,
            ),
        )

    fun signedIn(person: LinkedPerson): String = upstream.signsIn(issuer, person.subject)

    /** Signs [person] in up to the code their application gets. */
    fun code(
        person: LinkedPerson,
        at: SignInApp = app,
        browser: Browser = begin(at),
    ): String = callback(browser, signedIn(person)).shouldBeInstanceOf<AuthorizeOutcome.Code>().code

    fun codeRequest(
        code: String,
        at: SignInApp = app,
        verifier: String = SystemOauthWorld.VERIFIER,
        redirect: String = at.redirect,
        resource: String = EntryWorld.AUDIENCE,
        origin: String? = at.origin,
    ) = TokenRequest.Code(code, at.clientId, redirect, resource, verifier, origin)

    fun exchange(
        request: TokenRequest,
        replica: BusinessIssuerReplica = replicaA,
    ): TokenOutcome = replica.issuer.oauth.token(request, UUID.randomUUID().toString())

    fun opening(
        person: LinkedPerson,
        browser: Browser = begin(),
    ): String = exchange(codeRequest(code(person, browser = browser))).shouldBeInstanceOf<TokenOutcome.Issued>().accessToken

    fun open(
        opening: String,
        origin: String = requireNotNull(app.origin),
        held: Map<UUID, String> = emptyMap(),
        attempt: String? = null,
        replica: BusinessIssuerReplica = replicaB,
    ): BusinessOpenOutcome = replica.issuer.signIn.open(BusinessOpenRequest(opening, origin, held, attempt))

    fun session(person: LinkedPerson): BusinessOpenOutcome.Opened = open(opening(person)).shouldBeInstanceOf<BusinessOpenOutcome.Opened>()

    fun verify(
        opened: BusinessOpenOutcome.Opened,
        profile: BrowserProofProfile = BrowserProofProfile.FULL,
        origin: String? = app.origin,
        bearer: String? = opened.sessionBearer,
        page: String? = opened.pageProof,
        clientId: UUID = opened.clientId,
        replica: BusinessIssuerReplica = replicaA,
    ): BrowserSessionVerdict =
        replica.issuer.sessionVerifier.verify(BrowserSessionProofs(clientId, opened.locator, bearer, page, origin), profile)

    /** Lets the recovery worker settle the waiting writes and finish the transitions behind them. */
    fun settleWrites() {
        rig.bed.migrator.update("UPDATE public.write_recovery_work SET next_attempt_at = clock_timestamp() - INTERVAL '1 second'")
        rig.bed.recovery.runtime
            .tick()
    }

    /** The sessions a sign-in opened; the administrators' own come from another writer and name no entry. */
    fun signInSessions(where: String = "TRUE"): Long = count("sessions", "entry_id IS NOT NULL AND $where")

    fun count(
        table: String,
        where: String = "TRUE",
    ): Long = rig.count("business_auth.$table", where)

    companion object {
        const val STATE = "client-state"
        private const val NATIVE_ORIGIN = "https://native.example.test"
        private const val MINUTE = 60L
        private const val DAY = 86_400L
    }
}

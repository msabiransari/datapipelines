package co.datapipelines.application.oauth

import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.business.RecordingDataSource
import co.datapipelines.application.registry.EntryRegistryRuntime
import co.datapipelines.application.transition.SystemOauthActivationSpec
import co.datapipelines.application.transition.TransitionFixture
import co.datapipelines.auth.AuditLogger
import co.datapipelines.auth.AuthEntryRepository
import co.datapipelines.auth.LoginMethod
import co.datapipelines.auth.ManagementMfaMode
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.OauthSystemClientRepository
import co.datapipelines.auth.oauth.AuthorizeOutcome
import co.datapipelines.auth.oauth.AuthorizeRequest
import co.datapipelines.auth.oauth.IssuerEndpoints
import co.datapipelines.auth.oauth.OauthRevocationRepository
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.auth.oauth.OpaqueSecrets
import co.datapipelines.auth.oauth.PresentedSignIn
import co.datapipelines.auth.oauth.SignInPin
import co.datapipelines.auth.oauth.SystemCeremonyRepository
import co.datapipelines.auth.oauth.SystemSignInClosing
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.auth.oauth.TokenRequest
import co.datapipelines.authorization.ClientSideAccess
import co.datapipelines.authorization.ClientSideVerdict
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.OwnerEpochReader
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.SideClearance
import co.datapipelines.authorization.SideClearanceSource
import co.datapipelines.authorization.SystemActionPin
import co.datapipelines.authorization.SystemClientAccess
import co.datapipelines.authorization.SystemClientPins
import co.datapipelines.authorization.SystemGrantLineage
import co.datapipelines.authorization.SystemGrantScope
import co.datapipelines.authorization.SystemMintAuthority
import co.datapipelines.authorization.SystemMintDecision
import co.datapipelines.authorization.SystemSubject
import co.datapipelines.authorization.SystemUseDecision
import co.datapipelines.authorization.SystemUseTarget
import co.datapipelines.authorization.WriteFenceTargets
import com.fasterxml.jackson.databind.ObjectMapper
import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.security.MessageDigest
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.Date
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** One admission the scripted projection knows, with the actions it approves now. */
internal data class ProjectedAdmission(
    val id: UUID,
    val clientId: UUID,
    val userId: UUID,
    val scope: SystemGrantScope,
    val workspaceId: UUID?,
    val role: String?,
    val actions: List<SystemActionPin>,
    val revision: Long = 1,
    val expiresAt: Instant? = null,
)

/** The projection #1333 will deliver, scripted: exactly one admission per request, or a refusal when it is ambiguous. */
internal class ScriptedSystemAccess : SystemClientAccess {
    val admissions = ConcurrentHashMap<UUID, ProjectedAdmission>()

    @Volatile var unavailable = false

    /** Runs before each mint decision, inside the caller's transaction. */
    @Volatile var onMint: () -> Unit = {}

    /** Runs before each use decision. */
    @Volatile var onUse: () -> Unit = {}

    override fun resolveForMint(
        client: SystemClientPins,
        verifiedSubject: SystemSubject,
        resource: String,
        requestedWorkspace: UUID?,
    ): SystemMintDecision {
        onMint()
        if (unavailable) return SystemMintDecision.Unavailable("projection_unavailable")
        val matching =
            admissions.values.filter {
                it.clientId == client.clientId && it.userId == verifiedSubject.userId &&
                    (requestedWorkspace == null || it.workspaceId == requestedWorkspace)
            }
        val one = matching.singleOrNull() ?: return SystemMintDecision.Denied("no_single_admission")
        return SystemMintDecision.Allowed(
            SystemMintAuthority(
                client = client,
                subject = verifiedSubject,
                scope = one.scope,
                workspaceId = one.workspaceId,
                role = one.role,
                admissionId = one.id,
                admissionRevision = one.revision,
                actions = one.actions,
                expiresAt = one.expiresAt,
                fenceTargets = fences(client),
            ),
        )
    }

    override fun authorizeUse(
        lineage: SystemGrantLineage,
        exactTarget: SystemUseTarget,
        action: String,
    ): SystemUseDecision {
        onUse()
        if (unavailable) return SystemUseDecision.Unavailable("projection_unavailable")
        val pinned = lineage.actions.filter { it.action == action }
        val approved = admissions[lineage.admissionId]?.actions.orEmpty()
        val live = pinned.firstOrNull { it in approved } ?: return SystemUseDecision.Denied("action_not_approved")
        return SystemUseDecision.Allowed(live, fences(lineage.client))
    }

    private fun fences(client: SystemClientPins): Set<FenceTarget> = setOf(WriteFenceTargets.client("system", client.clientId.toString()))
}

/** Recovery's side access and its clearance, scripted. It opens nothing by itself. */
internal class ScriptedSide :
    ClientSideAccess,
    SideClearanceSource {
    private val installation = UUID.randomUUID()

    @Volatile var verdict: ClientSideVerdict = ClientSideVerdict.Open

    @Volatile var epoch: Long? = 1

    override fun requireOpen(
        installation: UUID,
        side: RegistrySide,
        scope: String,
        epoch: Long,
    ): ClientSideVerdict = verdict

    override fun current(side: RegistrySide): SideClearance? = epoch?.let { SideClearance(installation, "business", it) }
}

/**
 * One System installation on real PostgreSQL with one approved browser client, one service client, an enrolled member and two
 * replicas of the issuer. The projection, Recovery's clearance and the owner generations are scripted; everything else is
 * the shipped code over the shipped schema.
 */
internal class SystemOauthWorld(
    active: Boolean = true,
    /** Whether replicas A and B require an authenticator at sign-in (#1417); the default is the shipped "required". */
    mode: ManagementMfaMode = ManagementMfaMode.REQUIRED,
) : AutoCloseable {
    val owner = SharedPostgres.ownerJdbc

    /** Every connection of both replicas and of the closures behind them; an observer can name the requests on it. */
    val wire = RecordingDataSource(SharedPostgres.dataSource())
    val fixture = TransitionFixture(connections = wire)
    val access = ScriptedSystemAccess()
    val side = ScriptedSide()
    val consents = ScriptedConsents()

    @Volatile var ownerEpoch: Long? = 1
    val member: UUID
    val workspace: UUID
    val otherWorkspace: UUID
    val provider: UUID = UUID.randomUUID()
    val browser: UUID
    val service: UUID
    val serviceUser: UUID = UUID.randomUUID()
    val serviceKey: RSAKey = KEY
    val replicaA: Replica
    val replicaB: Replica

    init {
        clear()
        member = SharedPostgres.insertHumanUser(owner, email = "oauth-${UUID.randomUUID()}@example.test")
        enroll(member)
        workspace = workspace()
        otherWorkspace = workspace()
        listOf(workspace, otherWorkspace).forEach { join(it) }
        browser = client("serving_browser", "browser", ORIGIN, listOf(REDIRECT))
        service = client("serving_service", "confidential", null, emptyList())
        approve(browser)
        seedService()
        admit(browser, member, workspace, listOf(action(READ), action(WRITE)))
        admit(service, serviceUser, workspace, listOf(action(READ)))
        replicaA = Replica(active, mode)
        replicaB = Replica(active, mode)
    }

    /**
     * One server: its own connections, transactions and signing-key cache-free reads over the shared primary. [mode] is whether
     * it requires an authenticator at sign-in (#1417), fixed for its life; every existing caller keeps the required default.
     */
    inner class Replica(
        active: Boolean,
        mode: ManagementMfaMode = ManagementMfaMode.REQUIRED,
    ) {
        val spec = specOver(NamedParameterJdbcTemplate(wire), DataSourceTransactionManager(wire), active, mode)
        val parts = SystemOauthFacade.parts(spec)
        val backend = SystemOauthRuntime(parts)
    }

    /** What an application assembles the issuer from, over exactly the given connection. */
    fun specOver(
        jdbc: NamedParameterJdbcTemplate,
        transactions: PlatformTransactionManager,
        active: Boolean = true,
        mode: ManagementMfaMode = ManagementMfaMode.REQUIRED,
    ): SystemOauthSpec {
        val clients = OauthSystemClientRepository(jdbc.jdbcTemplate)
        val issuer = IssuerKeyReplica(jdbc, transactions, OauthSide.SYSTEM)
        return SystemOauthSpec(
            endpoints = ENDPOINTS,
            jdbc = jdbc,
            transactionManager = transactions,
            signingKeys = issuer.keys,
            sealer = issuer.sealer,
            audit = AuditLogger(jdbc, ObjectMapper()),
            mfa = MfaRepository(jdbc, mode),
            directory = null,
            entries = EntryRegistryRuntime.create(AuthEntryRepository(jdbc.jdbcTemplate), null, clients),
            attemptTtl = Duration.ofMinutes(10),
            codeTtl = Duration.ofMinutes(5),
            activation = if (active) activation() else null,
        )
    }

    private fun activation() =
        fixture.assembly.systemOauthActivation(
            SystemOauthActivationSpec(
                access = access,
                sideAccess = side,
                clearance = side,
                ownerEpochs = OwnerEpochReader { _, _ -> ownerEpoch },
                consents = consents,
            ),
        )

    /** The newest sign-in this world opened. */
    lateinit var last: PresentedSignIn
        private set

    fun signIn(): PresentedSignIn =
        PresentedSignIn(SignInPin(member, SharedPostgres.openSignIn(owner, member), 1), LoginMethod.PWD, null, null).also { last = it }

    /** The shipped sign-out of [signIn], in one transaction. */
    fun signOut(signIn: PresentedSignIn) {
        val ceremonies = SystemCeremonyRepository(fixture.jdbc)
        val closing = SystemSignInClosing(ceremonies, OauthRevocationRepository(fixture.jdbc, OauthSide.SYSTEM))
        val transactions = TransactionTemplate(DataSourceTransactionManager(requireNotNull(fixture.jdbc.jdbcTemplate.dataSource)))
        transactions.executeWithoutResult { closing.signOut(requireNotNull(ceremonies.findForUpdate(signIn.pin.ceremonyId))) }
    }

    fun authorizeRequest(
        clientId: UUID = browser,
        redirect: String = REDIRECT,
        resource: String = RESOURCE,
        scope: String? = null,
        workspaceId: UUID? = null,
        providerId: UUID? = null,
    ) = AuthorizeRequest(clientId, redirect, STATE, CHALLENGE, resource, scope, workspaceId, providerId)

    /** A code issued to [signIn] by replica A. */
    fun code(
        signIn: PresentedSignIn = signIn(),
        workspaceId: UUID? = null,
    ): String {
        val outcome = replicaA.backend.authorize(authorizeRequest(workspaceId = workspaceId), signIn)
        check(outcome is AuthorizeOutcome.Code) { "expected a code, got $outcome" }
        return outcome.code
    }

    fun codeRequest(
        code: String,
        clientId: UUID = browser,
        redirect: String = REDIRECT,
        resource: String = RESOURCE,
        verifier: String = VERIFIER,
        origin: String? = ORIGIN,
    ) = TokenRequest.Code(code, clientId, redirect, resource, verifier, origin)

    /** The bearer of [outcome], which must have issued one. */
    fun bearer(outcome: TokenOutcome): String {
        check(outcome is TokenOutcome.Issued) { "expected a token, got $outcome" }
        return outcome.accessToken
    }

    /** A member's bearer minted by replica A. */
    fun memberBearer(signIn: PresentedSignIn = signIn()): String = bearer(replicaA.backend.token(codeRequest(code(signIn)), "test"))

    /** The service's bearer minted by replica A. */
    fun serviceBearer(): String = bearer(replicaA.backend.token(serviceRequest(), "test"))

    fun serviceRequest(
        assertion: String = assertion(),
        resource: String = RESOURCE,
        scope: String? = null,
        workspaceId: UUID? = null,
        clientId: UUID? = null,
    ) = TokenRequest.ClientCredentials(clientId, assertion, resource, scope, workspaceId)

    fun assertion(
        audience: String = ENDPOINTS.token,
        clientId: UUID = service,
        kid: String = KEY.keyID,
        jti: String = UUID.randomUUID().toString(),
        seconds: Long = 120,
        key: RSAKey = serviceKey,
        header: (JWSHeader.Builder) -> JWSHeader.Builder = { it },
    ): String = ClientAssertionFixture.signed(clientId, audience, key, kid, jti, seconds, header)

    fun admit(
        clientId: UUID,
        userId: UUID,
        workspaceId: UUID?,
        actions: List<SystemActionPin>,
        role: String? = if (workspaceId == null) null else "author",
        expiresAt: Instant? = null,
    ): ProjectedAdmission {
        val id = UUID.randomUUID()
        val scope = if (workspaceId == null) SystemGrantScope.SYSTEM else SystemGrantScope.WORKSPACE
        owner.update(
            "INSERT INTO public.oauth_system_admissions (id, client_id, subject_user_id, scope, workspace_id, role_ceiling) " +
                "VALUES (?, ?, ?, ?, ?, ?)",
            id,
            clientId,
            userId,
            scope.wire,
            workspaceId,
            role,
        )
        val admission = ProjectedAdmission(id, clientId, userId, scope, workspaceId, role, actions, expiresAt = expiresAt)
        access.admissions[id] = admission
        return admission
    }

    fun admissionOf(clientId: UUID): ProjectedAdmission = access.admissions.values.single { it.clientId == clientId }

    fun change(
        clientId: UUID,
        change: (ProjectedAdmission) -> ProjectedAdmission,
    ) {
        val current = admissionOf(clientId)
        access.admissions[current.id] = change(current)
    }

    fun count(
        table: String,
        where: String = "TRUE",
    ): Int = requireNotNull(owner.queryForObject("SELECT count(*) FROM public.$table WHERE $where", Int::class.java))

    /** Whether another connection would have to wait to change the System registry, and so an entry or its approval, now. */
    fun registryHeld(): Boolean =
        try {
            owner.queryForList("SELECT singleton_key FROM public.auth_registry_state FOR UPDATE NOWAIT")
            false
        } catch (e: DataAccessException) {
            if ((e.rootCause as? SQLException)?.sqlState != LOCK_NOT_AVAILABLE) throw e
            true
        }

    fun audits(event: String): Int = count("audit_log", "event = '$event' AND details_json ->> 'client_id' IN ('$browser', '$service')")

    private fun enroll(user: UUID) {
        owner.update(
            "INSERT INTO public.member_authenticators " +
                "(member_id, status, epoch, secret_sealed, encryption_key_version, last_accepted_step, enrolled_at) " +
                "VALUES (?, 'ACTIVE', 1, '\\x01'::bytea, 1, 1, now())",
            user,
        )
    }

    private fun workspace(): UUID =
        UUID.randomUUID().also {
            owner.update(
                "INSERT INTO public.workspaces (id, name, display_name, created_by) VALUES (?, ?, 'OAuth', ?)",
                it,
                "oauth-${it.toString().take(SLUG_CHARS)}",
                member,
            )
        }

    /** The member belongs to [workspaceId]. */
    private fun join(workspaceId: UUID) {
        owner.update("INSERT INTO public.workspace_members (workspace_id, user_id, role) VALUES (?, ?, 'author')", workspaceId, member)
    }

    fun client(
        profile: String,
        kind: String,
        origin: String?,
        redirects: List<String>,
    ): UUID =
        UUID.randomUUID().also {
            owner.update(
                "INSERT INTO public.oauth_system_clients (id, profile, kind, label, resource, origin, redirects_json, owner_user_id, " +
                    "owner_epoch) VALUES (?, ?, ?, 'Synthetic', ?, ?, CAST(? AS jsonb), ?, 1)",
                it,
                profile,
                kind,
                RESOURCE,
                origin,
                redirects.joinToString(",", "[", "]") { redirect -> "\"$redirect\"" },
                member,
            )
        }

    private fun approve(clientId: UUID) {
        owner.update(
            "INSERT INTO public.auth_providers (id, registration_id, protocol, state, system_enabled, display_name, issuer_uri, " +
                "discovery_uri, jwks_uri, client_id, credential_ref, owner_id, callback_uri) VALUES (?, ?, 'oidc', 'ACTIVE', TRUE, " +
                "'OAuth', ?, 'https://idp.example.test/d', 'https://idp.example.test/k', 'client', 'ref', 'owner', ?)",
            provider,
            "oauth-${provider.toString().take(SLUG_CHARS)}",
            "https://idp.example.test/$provider",
            "https://dp.example.test/login/oauth2/code/oauth",
        )
        val approval = UUID.randomUUID()
        owner.update(
            "INSERT INTO public.auth_entry_approvals (approval_id, side, provider_id, provider_revision, kind, origin, redirect, " +
                "actor_user_id) VALUES (?, 'system', ?, 1, 'browser', ?, ?, ?)",
            approval,
            provider,
            ORIGIN,
            REDIRECT,
            member,
        )
        owner.update(
            "INSERT INTO public.auth_system_entries (entry_id, client_id, client_revision, approval_id, approval_kind, " +
                "approval_revision, provider_id, provider_revision, audience) VALUES (?, ?, 1, ?, 'browser', 1, ?, 1, ?)",
            UUID.randomUUID(),
            clientId,
            approval,
            provider,
            RESOURCE,
        )
    }

    private fun seedService() {
        owner.update(
            "INSERT INTO public.users (id, email, display_name, provider, provider_subject, is_active, is_admin, kind) " +
                "VALUES (?, ?, 'Synthetic service', 'service', ?, TRUE, FALSE, 'service')",
            serviceUser,
            "oauth-service-$serviceUser@example.test",
            "oauth-service-$serviceUser",
        )
        owner.update(
            "INSERT INTO public.oauth_system_services (id, client_id, user_id) VALUES (gen_random_uuid(), ?, ?)",
            service,
            serviceUser,
        )
        owner.update(
            "INSERT INTO public.oauth_system_service_keys (id, client_id, kid, public_jwk_json, valid_from, valid_until) " +
                "VALUES (gen_random_uuid(), ?, ?, CAST(? AS jsonb), now() - INTERVAL '1 hour', now() + INTERVAL '1 day')",
            service,
            KEY.keyID,
            KEY.toPublicJWK().toJSONString(),
        )
    }

    /** Removes what an issuer leaves behind, so classes that clear only grants and keys still can. */
    private fun clear() {
        owner.update("DELETE FROM public.oauth_write_provenance")
        owner.update("DELETE FROM public.oauth_grants")
        owner.update("DELETE FROM public.oauth_codes")
        owner.update("DELETE FROM public.oauth_attempts")
        owner.update("DELETE FROM public.oauth_issuer_key_commands")
        owner.update("DELETE FROM public.oauth_signing_keys")
    }

    override fun close() {
        clear()
        fixture.close()
    }

    companion object {
        const val ORIGIN = "https://app.example.test"
        const val REDIRECT = "https://app.example.test/cb"
        const val STATE = "caller-state"
        const val READ = "dashboard.read"
        const val WRITE = "dashboard.execute"
        val ENDPOINTS = IssuerEndpoints("https://dp.example.test")
        val RESOURCE = ENDPOINTS.systemResource
        val VERIFIER = OpaqueSecrets.generate()
        val CHALLENGE: String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(VERIFIER.toByteArray(Charsets.US_ASCII)),
            )
        val KEY: RSAKey = RSAKeyGenerator(2048).keyID("service-key-1").generate()
        val STRANGER_KEY: RSAKey = RSAKeyGenerator(2048).keyID("service-key-1").generate()
        private const val SLUG_CHARS = 8
        private const val LOCK_NOT_AVAILABLE = "55P03"

        fun action(
            name: String,
            expiresAt: Instant? = null,
        ) = SystemActionPin(name, UUID.randomUUID(), 1, expiresAt, "policy:1")
    }
}

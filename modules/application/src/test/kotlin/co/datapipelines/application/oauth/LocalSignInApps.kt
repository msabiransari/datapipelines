package co.datapipelines.application.oauth

import co.datapipelines.application.SharedPostgres
import co.datapipelines.auth.AuditLogger
import co.datapipelines.auth.AuthAdmissionLimiter
import co.datapipelines.auth.AuthAttributes
import co.datapipelines.auth.AuthCache
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.ClientAddressResolver
import co.datapipelines.auth.JwtAuthenticationFilter
import co.datapipelines.auth.JwtProperties
import co.datapipelines.auth.JwtService
import co.datapipelines.auth.LocalPasswordService
import co.datapipelines.auth.LoginMethod
import co.datapipelines.auth.ManagementMfaMode
import co.datapipelines.auth.MfaFactorResetHooksConfiguration
import co.datapipelines.auth.MfaLoginCompletion
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.MfaSealer
import co.datapipelines.auth.MfaService
import co.datapipelines.auth.OidcSuccessHandler
import co.datapipelines.auth.ProviderSignInGate
import co.datapipelines.auth.SecretHasher
import co.datapipelines.auth.SecretSealer
import co.datapipelines.auth.SystemSignInOpener
import co.datapipelines.auth.SystemSignOutFilter
import co.datapipelines.auth.TotpEngine
import co.datapipelines.auth.User
import co.datapipelines.auth.UserRepository
import co.datapipelines.auth.UserService
import co.datapipelines.auth.WorkspaceService
import co.datapipelines.auth.oauth.ManagementSession
import co.datapipelines.auth.oauth.OauthRevocationRepository
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.auth.oauth.PresentedSignIn
import co.datapipelines.auth.oauth.SignOutEvidence
import co.datapipelines.auth.oauth.SystemAttemptRepository
import co.datapipelines.auth.oauth.SystemCeremonyRepository
import co.datapipelines.auth.oauth.SystemSignInClosing
import co.datapipelines.auth.oauth.SystemSignInResumption
import co.datapipelines.auth.oauth.SystemSignOut
import com.fasterxml.jackson.databind.ObjectMapper
import io.mockk.every
import io.mockk.mockk
import jakarta.servlet.http.Cookie
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import java.security.SecureRandom
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID

/**
 * #1239 round 3: two management applications of one installation, on one database and one signing key, each with a fixed
 * authenticator mode, as `LocalMfaApps` runs them whole. [local] does not require an authenticator (#1417), [requiring] does.
 * Each is the shipped sign-in stack ([MfaService], [MfaLoginCompletion] with the waiting-request resumption, the request filter
 * and sign-out) beside an issuer replica of [world] in the same mode. Members sign in by password, without a code where the
 * mode allows it.
 */
internal class LocalSignInApps(
    val world: SystemOauthWorld = SystemOauthWorld(),
) : AutoCloseable {
    val named = NamedParameterJdbcTemplate(world.wire)
    private val transactions = DataSourceTransactionManager(world.wire)
    private val props = AuthProperties()
    private val audit = AuditLogger(named, ObjectMapper())
    val sealer = MfaSealer(PlainSeedSealer)

    /** A forced change that succeeds and clears the flag, as the shipped one does: what follows it is under test, not it. */
    private val passwords =
        mockk<LocalPasswordService> {
            every { changeOwn(any(), any(), any()) } answers {
                world.owner.update("UPDATE public.users SET must_change_password = FALSE WHERE id = ?", firstArg<UUID>())
                LocalPasswordService.ChangeResult.Success
            }
        }
    private val hasher =
        mockk<SecretHasher> {
            every { verify(any(), any()) } answers
                { firstArg<String>() == PASSWORD_HASH && secondArg<String>() == PASSWORD }
        }
    val jwt = JwtService(JwtProperties(Base64.getEncoder().encodeToString(ByteArray(SECRET_BYTES).also(SecureRandom()::nextBytes))), props)
    val users = UserRepository(named)
    val ceremonies = SystemCeremonyRepository(named)
    private val closing = SystemSignInClosing(ceremonies, OauthRevocationRepository(named, OauthSide.SYSTEM))
    val signOut = SystemSignOut(ceremonies, closing, audit, transactions)
    val local = App(ManagementMfaMode.NOT_REQUIRED)
    val requiring = App(ManagementMfaMode.REQUIRED)
    val both = listOf(local, requiring)

    /** One application: its sign-in stack and its issuer replica, in [mode]. */
    inner class App(
        val mode: ManagementMfaMode,
    ) {
        val repository = MfaRepository(named, mode)
        val replica = world.Replica(true, mode)
        private val cache = AuthCache(props)
        private val userService = UserService(users, cache, props, audit, mfaRepository = repository)
        private val resumption = SystemSignInResumption(SystemAttemptRepository(named))
        private val completion =
            MfaLoginCompletion(
                repository = repository,
                workspaceService = mockk<WorkspaceService> { every { workspaceForLogin(any(), any(), any()) } returns null },
                userService = userService,
                jwtService = jwt,
                auditLogger = audit,
                transactionManager = transactions,
                signIns = SystemSignInOpener(ceremonies, SystemOauthWorld.ORIGIN, Duration.ofHours(props.jwt.ttlHours)),
                signInGate = ProviderSignInGate(AuthProviderRepository(named.jdbcTemplate, ObjectMapper()), transactions),
                userRepository = users,
                resumption = resumption,
            )
        val mfa =
            MfaService(
                repository = repository,
                userRepository = users,
                authCache = cache,
                localPasswordService = passwords,
                secretHasher = hasher,
                sealer = sealer,
                loginCompletion = completion,
                admissionLimiter = { _, _, _ -> AuthAdmissionLimiter.Decision.Allowed },
                auditLogger = audit,
                authProperties = props,
                transactionManager = transactions,
                resetHooks = MfaFactorResetHooksConfiguration().let { listOf(it.oauthFactorResetHook(it.systemSignInClosing(named))) },
                resumption = resumption,
            )
        private val filter = JwtAuthenticationFilter(jwt, repository, props, ClientAddressResolver(emptyList()))

        /** A password sign-in that verifies no code; null where this application requires one. [locator] is a waiting request. */
        fun signInWithoutCode(
            member: UUID,
            locator: String? = null,
        ): MfaLoginCompletion.CompletedSession? {
            val user = user(member)
            val primary = mfa.primaryOnlyLogin(user, LoginMethod.PWD, "local", attemptLocator = locator) ?: return null
            return mfa.completePrimaryOnly(primary, null, null)
        }

        /** What this application's request filter makes of [cookie] on an ordinary request, and the answer it wrote. */
        fun judge(cookie: String): Judged {
            val request = MockHttpServletRequest("GET", "/oauth2/authorize").apply { setCookies(Cookie(SESSION, cookie)) }
            val response = MockHttpServletResponse()
            clearSecurityContext()
            try {
                val session = filter.judge(request, response)
                return Judged(session, request.getAttribute(AuthAttributes.AUTH_ERROR), response, principal())
            } finally {
                clearSecurityContext()
            }
        }

        /** The sign-in [cookie] presents here, or null when this application refuses it. */
        fun presented(cookie: String): PresentedSignIn? = (judge(cookie).session as? ManagementSession.Present)?.signIn

        /** `POST /logout` with [cookie]: the evidence this application's filter keeps, then the shipped sign-out acting on it. */
        fun logout(cookie: String): SystemSignOut.Outcome {
            val request = MockHttpServletRequest("POST", "/logout").apply { setCookies(Cookie(SESSION, cookie)) }
            clearSecurityContext()
            try {
                filter.doFilter(request, MockHttpServletResponse(), MockFilterChain())
            } finally {
                clearSecurityContext()
            }
            val evidence = request.getAttribute(SystemSignOutFilter.EVIDENCE_ATTR) as SignOutEvidence
            return signOut.end(evidence, null, null)
        }
    }

    /** The request filter's answer: the session, the error it recorded, and the response it wrote. */
    class Judged(
        val session: ManagementSession,
        val error: Any?,
        val response: MockHttpServletResponse,
        val principal: AuthenticatedPrincipal?,
    ) {
        /** Whether the answer cleared the session cookie. */
        val cleared: Boolean get() = response.cookies.any { it.name == SESSION && it.maxAge == 0 }
    }

    /**
     * The request filter keeps its principal in Spring Security's thread-bound context, which each judgement starts and ends
     * without. That library is on this module's test runtime only (through `:modules:auth`), so it is reached by name rather
     * than by a compile dependency the module does not otherwise need.
     */
    private fun clearSecurityContext() {
        Class.forName("$SECURITY.context.SecurityContextHolder").getMethod("clearContext").invoke(null)
    }

    /** The principal the request filter left in the thread-bound context, read by name as [clearSecurityContext] is. */
    private fun principal(): AuthenticatedPrincipal? {
        val context = Class.forName("$SECURITY.context.SecurityContextHolder").getMethod("getContext").invoke(null)
        val authentication =
            Class.forName("$SECURITY.context.SecurityContext").getMethod("getAuthentication").invoke(context) ?: return null
        return Class.forName("$SECURITY.Authentication").getMethod("getPrincipal").invoke(authentication) as? AuthenticatedPrincipal
    }

    fun user(id: UUID): User = requireNotNull(users.findById(id)) { "no user $id" }

    /** A local password member who belongs to the world's workspace and is admitted to its browser client. */
    fun member(): UUID {
        val id = SharedPostgres.insertHumanUser(world.owner, email = "local-${UUID.randomUUID()}@example.test", provider = "local")
        world.owner.update(
            "INSERT INTO public.workspace_members (workspace_id, user_id, role) VALUES (?, ?, 'author')",
            world.workspace,
            id,
        )
        world.admit(world.browser, id, world.workspace, listOf(SystemOauthWorld.action(SystemOauthWorld.READ)))
        return id
    }

    /** Gives [member] an active authenticator at [epoch]; [reset] marks an earlier recovery on the row. */
    fun factor(
        member: UUID,
        epoch: Int,
        reset: Boolean = false,
        active: Boolean = true,
    ) {
        world.owner.update(
            "INSERT INTO public.member_authenticators (member_id, status, epoch, secret_sealed, encryption_key_version, " +
                "last_accepted_step, enrolled_at, reset_at) VALUES (?, ?, ?, ?, ?, 1, now(), ?) ON CONFLICT (member_id) DO UPDATE " +
                "SET status = EXCLUDED.status, epoch = EXCLUDED.epoch, secret_sealed = EXCLUDED.secret_sealed, " +
                "encryption_key_version = EXCLUDED.encryption_key_version, reset_at = EXCLUDED.reset_at",
            member,
            if (active) "ACTIVE" else "INACTIVE",
            epoch,
            if (active) byteArrayOf(1) else null,
            if (active) 1 else null,
            if (reset) Timestamp.from(Instant.now()) else null,
        )
    }

    /**
     * Enrols [member] as the shipped activation does (the enrolment write itself, without the administrator's enrolment
     * authorization that precedes it), then moves the factor to [epoch]. Returns the seed, for current codes.
     */
    fun enrol(
        member: UUID,
        epoch: Int = 1,
    ): String {
        val seed = TotpEngine.generateBase32Seed()
        val sealed = sealer.seal(member, seed)
        val now = Instant.now()
        local.repository.activateNewAuthenticator(member, sealed.ciphertext, sealed.keyVersion, TotpEngine.stepFor(now) - 2, now)
        world.owner.update("UPDATE public.member_authenticators SET epoch = ? WHERE member_id = ?", epoch, member)
        return seed
    }

    /** The code [seed] shows now. */
    fun currentCode(seed: String): String = TotpEngine.codeAt(seed, TotpEngine.stepFor(Instant.now()))

    /** Makes [member] owe a forced password change at the next password sign-in. */
    fun owesPasswordChange(member: UUID) {
        world.owner.update("UPDATE public.users SET must_change_password = TRUE WHERE id = ?", member)
    }

    /** Gives [member] the local password [PASSWORD], so a replacement can ask for fresh primary proof. */
    fun password(member: UUID) {
        world.owner.update("UPDATE public.users SET password_hash = ? WHERE id = ?", PASSWORD_HASH, member)
    }

    /** A session cookie with MFA at [epoch] under a fresh record of that kind, as a challenge completed at [epoch] issues. */
    fun mfaCookie(
        member: UUID,
        epoch: Int,
    ): String {
        val now = Instant.now()
        return jwt.issue(
            user = user(member),
            mfaAtEpochSeconds = now.epochSecond,
            mfaEpoch = epoch,
            primaryAtEpochSeconds = now.epochSecond,
            expiresAtMillis = now.plus(Duration.ofHours(1)).toEpochMilli(),
            ceremonyId = SharedPostgres.openSignIn(world.owner, member, epoch),
        )
    }

    /** The stored sign-in record: its member, its two account columns and its state. */
    fun record(id: UUID): Map<String, Any?> =
        world.owner.queryForMap(
            "SELECT member_id, factor_epoch, revocation_epoch, state, close_cause, receipt_id, expires_at " +
                "FROM public.oauth_system_ceremonies WHERE id = ?",
            id,
        )

    override fun close() = world.close()

    companion object {
        const val SESSION = OidcSuccessHandler.SESSION_COOKIE
        private const val SECRET_BYTES = 32
        private const val SECURITY = "org.springframework.security.core"
        const val PASSWORD = "local-sign-in-password"
        private const val PASSWORD_HASH = "local-sign-in-hash"
    }

    /** Seals a seed as its version byte followed by its text: the replacement path opens what it sealed, nothing more. */
    private object PlainSeedSealer : SecretSealer {
        override fun seal(
            plaintext: String,
            aad: String,
        ): ByteArray = byteArrayOf(1) + plaintext.toByteArray()

        override fun open(
            sealed: ByteArray,
            aad: String,
        ): String = String(sealed.copyOfRange(1, sealed.size))
    }
}

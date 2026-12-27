package co.datapipelines.auth

import co.datapipelines.auth.oauth.OauthRevocationRepository
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.auth.oauth.SystemCeremonyRepository
import co.datapipelines.auth.oauth.SystemSignInClosing
import co.datapipelines.auth.oauth.SystemSignOut
import com.fasterxml.jackson.databind.ObjectMapper
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import jakarta.servlet.http.Cookie
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken
import org.springframework.security.oauth2.core.oidc.OidcIdToken
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser
import org.springframework.transaction.support.TransactionTemplate
import java.security.SecureRandom
import java.sql.Connection
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The real sign-in stack of a System provider sign-in (#1293 round 5, section P) on its own migrated scratch database:
 * [OidcSuccessHandler], [MfaService] with [MfaLoginCompletion], and [JwtAuthenticationFilter], all sharing one
 * [ProviderSignInGate] and one [AuthProviderRepository], with the real [AuditLogger] writing `public.audit_log`.
 */
internal class ProviderPinFixture(
    name: String,
    poolSize: Int = 1,
    spyRepositories: Boolean = false,
    private val clock: () -> Instant = Instant::now,
    mode: ManagementMfaMode = ManagementMfaMode.REQUIRED,
) : AutoCloseable {
    private val ref = SharedPostgres.scratchDatabase(name)
    val owner: JdbcTemplate
    val pool: HikariDataSource
    val transactionManager: DataSourceTransactionManager
    val transactions: TransactionTemplate
    val providers: AuthProviderRepository
    val mfaRepository: MfaRepository
    val users: UserRepository
    val userService: UserService
    val authCache = AuthCache(AuthProperties())
    val workspaces = mockk<WorkspaceService> { every { workspaceForLogin(any(), any(), any()) } returns null }
    val jwt: JwtService
    val ceremonies: SystemCeremonyRepository
    val signIns: SystemSignInOpener
    val signOut: SystemSignOut
    val mfa: MfaService
    val handler: OidcSuccessHandler
    val filter: JwtAuthenticationFilter
    private val sealer = MfaSealer(TestMfaSupport.sealer)

    init {
        MetadataLogins.provision(ref.jdbcUrl, ref.username, ref.password)
        val migrator = JdbcTemplate(DriverManagerDataSource(ref.jdbcUrl, MetadataLogins.MIGRATOR, ref.password))
        RepoFiles.MIGRATION_PATHS.forEach { path -> migrator.execute(MetadataLogins.migration(RepoFiles.read(path))) }
        migrator.execute(RepoFiles.read("modules/app/src/main/resources/db/reconciliation/V78__shared_login_directory_reconcile.sql"))
        owner = JdbcTemplate(DriverManagerDataSource(ref.jdbcUrl, ref.username, ref.password))
        pool =
            HikariDataSource(
                HikariConfig().apply {
                    jdbcUrl = ref.jdbcUrl
                    username = MetadataLogins.RUNTIME
                    password = ref.password
                    maximumPoolSize = poolSize
                    connectionTimeout = CONNECTION_TIMEOUT_MS
                },
            )
        val jdbc = NamedParameterJdbcTemplate(pool)
        val txManager = DataSourceTransactionManager(pool)
        transactionManager = txManager
        transactions = TransactionTemplate(txManager)
        val props = AuthProperties()
        val audit = AuditLogger(jdbc, ObjectMapper())
        ceremonies = SystemCeremonyRepository(jdbc)
        signIns = SystemSignInOpener(ceremonies, "https://dp.example", Duration.ofHours(props.jwt.ttlHours))
        val closing = SystemSignInClosing(ceremonies, OauthRevocationRepository(jdbc, OauthSide.SYSTEM))
        signOut = SystemSignOut(ceremonies, closing, audit, txManager)
        providers = AuthProviderRepository(JdbcTemplate(pool), ObjectMapper()).let { if (spyRepositories) spyk(it) else it }
        mfaRepository = MfaRepository(jdbc, mode).let { if (spyRepositories) spyk(it) else it }
        users = UserRepository(jdbc).let { if (spyRepositories) spyk(it) else it }
        jwt = JwtService(JwtProperties(Base64.getEncoder().encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))), props)
        val gate = ProviderSignInGate(providers, txManager, clock = clock)
        val directoryPort = SharedPostgres.testDirectoryPort(pool)
        userService = UserService(users, authCache, props, audit, sharedLoginDirectory = directoryPort, mfaRepository = mfaRepository)
        val completion =
            MfaLoginCompletion(
                repository = mfaRepository,
                workspaceService = workspaces,
                userService = userService,
                jwtService = jwt,
                auditLogger = audit,
                transactionManager = txManager,
                signInGate = gate,
                sharedLoginDirectory = directoryPort,
                userRepository = users,
                signIns = signIns,
            )
        mfa =
            MfaService(
                repository = mfaRepository,
                userRepository = users,
                authCache = authCache,
                localPasswordService = mockk<LocalPasswordService>(),
                secretHasher = mockk<SecretHasher> { every { verify(any(), any()) } returns true },
                sealer = sealer,
                loginCompletion = completion,
                admissionLimiter = TestMfaSupport.permissiveLimiter,
                auditLogger = audit,
                authProperties = props,
                transactionManager = txManager,
                resetHooks = listOf(OauthFactorResetHook(closing)),
            )
        val addresses = ClientAddressResolver(emptyList())
        handler = OidcSuccessHandler(userService, audit, props, addresses, mfa, providers, gate, sharedLoginDirectory = directoryPort)
        filter =
            JwtAuthenticationFilter(
                jwt,
                mfaRepository,
                props,
                addresses,
                clock = clock,
                providerRepository = providers,
                sharedLoginDirectory = directoryPort,
            )
    }

    override fun close() = pool.close()

    /** An active, System-enabled OIDC provider at revision 1 with metadata valid for an hour; a unique registration id. */
    fun provider(): AuthProviderRow {
        val id = UUID.randomUUID()
        val reg = "pin-${id.toString().take(8)}"
        val now = Instant.now()
        val inserted =
            providers.insertProvider(
                AuthProviderRow(
                    id = id,
                    registrationId = reg,
                    protocol = AuthProviderRow.PROTOCOL_OIDC,
                    state = AuthProviderRow.STATE_ACTIVE,
                    systemEnabled = true,
                    displayName = "Pin $reg",
                    issuerUri = "https://idp.example/$reg",
                    discoveryUri = "https://idp.example/$reg/.well-known/openid-configuration",
                    jwksUri = "https://idp.example/$reg/jwks",
                    authorizationUri = "https://idp.example/$reg/auth",
                    tokenUri = "https://idp.example/$reg/token",
                    userInfoUri = "https://idp.example/$reg/userinfo",
                    userNameAttribute = "sub",
                    emailsUri = null,
                    scopes = listOf("openid"),
                    pictureHosts = emptyList(),
                    trustEmailWithoutVerifiedClaim = false,
                    approvedRedirects = listOf("https://dp.example/login/oauth2/code/$reg"),
                    approvedOrigins = listOf("https://idp.example"),
                    callbackUri = "https://dp.example/login/oauth2/code/$reg",
                    clientId = "dp-client",
                    credentialRef = "sealed:provider:$id:v1",
                    credentialVersion = 1,
                    clientSecretSealed = null,
                    encryptionKeyVersion = null,
                    ownerId = "pin-test",
                    currentVersion = 1L,
                    revision = 1L,
                    metadataExpiresAt = now.plusSeconds(HOUR_SECONDS),
                    revokedAt = null,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
        providers.upsertProviderNamespace(
            AuthProviderNamespaceRow(
                providerId = id,
                providerRevision = 1L,
                namespaceKind = NamespaceKind.OIDC_ISSUER,
                namespaceValue = "https://idp.example/$reg",
                subjectRuleId = ProviderNamespaceAdapterEvidence.DEFAULT_OIDC_RULE,
                evidenceRevision = "oidc:${ProviderNamespaceAdapterEvidence.DEFAULT_OIDC_RULE}:rev:1",
                state = AuthProviderNamespaceRow.STATE_VERIFIED,
                createdAt = now,
                updatedAt = now,
            ),
        )
        return inserted
    }

    /** A new connection as the database owner, for a test that holds a row lock or observes `pg_stat_activity`. */
    fun connection(): Connection = DriverManager.getConnection(ref.jdbcUrl, ref.username, ref.password)

    /** The next revision of [provider] with the same trust, so its verified namespace carries over (#1337 A.1). */
    fun advance(provider: AuthProviderRow): Int {
        val advanced = owner.update("UPDATE public.auth_providers SET revision = revision + 1 WHERE id = ?", provider.id)
        owner.update(
            """
            INSERT INTO public.auth_provider_namespaces
                (provider_id, provider_revision, namespace_kind, namespace_value, subject_rule_id, evidence_revision, state)
            SELECT n.provider_id, p.revision, n.namespace_kind, n.namespace_value, n.subject_rule_id, n.evidence_revision, n.state
              FROM public.auth_provider_namespaces n JOIN public.auth_providers p ON p.id = n.provider_id
             WHERE n.provider_id = ? AND n.provider_revision = p.revision - 1
            """.trimIndent(),
            provider.id,
        )
        return advanced
    }

    fun disable(provider: AuthProviderRow) = owner.update("UPDATE public.auth_providers SET state = 'DISABLED' WHERE id = ?", provider.id)

    fun expire(provider: AuthProviderRow) =
        owner.update("UPDATE public.auth_providers SET metadata_expires_at = now() - interval '1 minute' WHERE id = ?", provider.id)

    /** The first claim [handler] makes for a verified [email] and [subject] of [provider]. */
    fun claim(
        provider: AuthProviderRow,
        email: String,
        subject: String,
        displayName: String,
        namespaceKind: NamespaceKind = NamespaceKind.OIDC_ISSUER,
        namespaceValue: String = checkNotNull(provider.issuerUri),
    ): UserService.Provisioned =
        userService.claimFederatedLogin(
            email = email,
            displayName = displayName,
            pictureUrl = null,
            provider = provider.registrationId,
            providerSubject = subject,
            credential =
                VerifiedCredentialInput(
                    providerId = provider.id,
                    providerRevision = provider.revision,
                    namespaceKind = namespaceKind,
                    namespaceValue = namespaceValue,
                    subject = subject,
                ),
        )

    /** A member of [provider] with an active factor, so a callback opens a `LOGIN_CHALLENGE`. */
    fun member(provider: AuthProviderRow): User {
        val sub = UUID.randomUUID().toString()
        val user = claim(provider, "$sub@pin.example", sub, "Pin Member").user
        TestMfaSupport.seedActiveAuthenticator(mfaRepository, sealer, user.id)
        return user
    }

    /** A local password member with an active factor. */
    fun localMember(): User {
        val sub = UUID.randomUUID().toString()
        val user = userService.createLocalAccount("$sub@local.example", "Local Member")
        users.setPassword(user.id, "hash-not-read", mustChange = false)
        TestMfaSupport.seedActiveAuthenticator(mfaRepository, sealer, user.id)
        return user
    }

    /** A session minted directly for [user] at its live factor epoch under a sign-in of its own, with any provider claims. */
    fun session(
        user: User,
        method: LoginMethod,
        providerId: UUID? = null,
        providerRevision: Long? = null,
    ): String {
        val instant = Instant.now()
        val now = instant.epochSecond
        val epoch = checkNotNull(mfaRepository.findAuthenticator(user.id)).epoch
        val signIn = signIns.open(user.id, method, null, epoch, instant)
        return jwt.issue(
            user,
            null,
            method,
            now,
            epoch,
            now,
            expiresAtMillis = signIn.expiresAtMillis,
            providerId = providerId,
            providerRevision = providerRevision,
            ceremonyId = signIn.id,
        )
    }

    /** The provider callback for [email] carrying the cookie repository's request attributes [pinId] and [pinRevision]. */
    fun callback(
        registrationId: String,
        email: String,
        pinId: String?,
        pinRevision: String?,
        subject: String = UUID.randomUUID().toString(),
        displayName: String = "Pin Member",
        emailVerified: Any? = true,
    ): MockHttpServletResponse {
        val request = MockHttpServletRequest("GET", "/login/oauth2/code/$registrationId")
        pinId?.let { request.setAttribute(CookieOAuth2AuthorizationRequestRepository.REQUEST_ATTR_PROVIDER_ID, it) }
        pinRevision?.let { request.setAttribute(CookieOAuth2AuthorizationRequestRepository.REQUEST_ATTR_PROVIDER_REVISION, it) }
        val claims =
            mapOf("sub" to subject, "email" to email, "name" to displayName) +
                (emailVerified?.let { mapOf("email_verified" to it) } ?: emptyMap())
        val idToken = OidcIdToken("id-token", Instant.now(), Instant.now().plusSeconds(HOUR_SECONDS), claims)
        val authorities = listOf(SimpleGrantedAuthority("ROLE_USER"))
        val token = OAuth2AuthenticationToken(DefaultOidcUser(authorities, idToken), authorities, registrationId)
        val response = MockHttpServletResponse()
        handler.onAuthenticationSuccess(request, response, token)
        return response
    }

    fun callbackFor(
        provider: AuthProviderRow,
        user: User,
        revision: Long = provider.revision,
    ) = callback(provider.registrationId, user.email, provider.id.toString(), revision.toString(), user.providerSubject)

    fun rawTx(response: MockHttpServletResponse): String = checkNotNull(response.getCookie(MfaTokens.TRANSACTION_COOKIE)).value

    fun challenge(rawTx: String): MfaChallenge = checkNotNull(mfaRepository.findChallengeByDigest(MfaTokens.sha256Hex(rawTx)))

    /**
     * The next TOTP code the member's active factor accepts. It stays valid for at least [TotpStepChoice.GUARD] from now
     * on: when the oldest valid step is due and about to expire, this waits for the clock to pass it (#1394).
     */
    fun nextCode(userId: UUID): String {
        val factor = checkNotNull(mfaRepository.findAuthenticator(userId))
        val seed = sealer.open(userId, checkNotNull(factor.secretSealed), checkNotNull(factor.encryptionKeyVersion))
        var choice = TotpStepChoice.of(Instant.now(), factor.lastAcceptedStep)
        while (choice.wait > Duration.ZERO) {
            Thread.sleep(choice.wait)
            choice = TotpStepChoice.of(Instant.now(), factor.lastAcceptedStep)
        }
        return TotpEngine.codeAt(seed, choice.step)
    }

    fun completeChallenge(
        rawTx: String,
        userId: UUID,
        principal: AuthenticatedPrincipal? = null,
    ): MfaService.VerifyResult = mfa.verifyChallenge(rawTx, nextCode(userId), principal, "127.0.0.1", "127.0.0.1", "test")

    fun claims(session: String): SessionClaims = jwt.validate(session)

    /** What the filter did with a presented session: the principal it set (null when refused), the response and the error. */
    data class Presented(
        val principal: AuthenticatedPrincipal?,
        val response: MockHttpServletResponse,
        val error: AuthException?,
    )

    /** Runs the filter over [session]. */
    fun present(session: String): Presented {
        SecurityContextHolder.clearContext()
        val request =
            MockHttpServletRequest("GET", "/api/v1/whoami").apply { setCookies(Cookie(OidcSuccessHandler.SESSION_COOKIE, session)) }
        val response = MockHttpServletResponse()
        val chain = MockFilterChain()
        filter.doFilter(request, response, chain)
        val principal = SecurityContextHolder.getContext().authentication?.principal as? AuthenticatedPrincipal
        SecurityContextHolder.clearContext()
        return Presented(principal, response, request.getAttribute(AuthAttributes.AUTH_ERROR) as? AuthException)
    }

    fun usersWithEmail(email: String): Int = count("SELECT count(*) FROM public.users WHERE email = ?", email)

    fun challengesOf(email: String): Int =
        count("SELECT count(*) FROM public.member_mfa_challenges c JOIN public.users u ON u.id = c.member_id WHERE u.email = ?", email)

    fun pinnedChallenges(provider: AuthProviderRow): Int =
        count(
            "SELECT count(*) FROM public.member_mfa_challenges WHERE provider_id = ? AND provider_revision = ?",
            provider.id,
            provider.revision,
        )

    fun completionFields(id: UUID): Map<String, Any?> =
        owner.queryForMap("SELECT last_login_at, new_user_notice_pending FROM public.users WHERE id = ?", id)

    fun oidcErrors(
        registrationId: String,
        reason: String,
    ): Int =
        count(
            """
            SELECT count(*) FROM public.audit_log
             WHERE event = 'auth.login.oidc_error' AND details_json->>'provider' = ? AND details_json->>'reason' = ?
            """.trimIndent(),
            registrationId,
            reason,
        )

    fun loginSuccesses(userId: UUID): Int =
        count("SELECT count(*) FROM public.audit_log WHERE event = 'auth.login.success' AND user_id = ?", userId)

    private fun count(
        sql: String,
        vararg args: Any,
    ): Int = requireNotNull(owner.queryForObject(sql, Int::class.java, *args))

    companion object {
        private const val CONNECTION_TIMEOUT_MS = 2000L
        const val HOUR_SECONDS = 3600L
        const val REFUSED = "/login?error=oidc_error"
    }
}

internal fun raceProviderCallbacks(
    callbacks: Int,
    boundSeconds: Long,
    callback: (Int) -> MockHttpServletResponse,
): List<MockHttpServletResponse> =
    Executors.newFixedThreadPool(callbacks).use { executor ->
        val ready = CountDownLatch(callbacks)
        val start = CountDownLatch(1)
        val responses =
            List(callbacks) { index ->
                CompletableFuture.supplyAsync({
                    ready.countDown()
                    check(start.await(boundSeconds, TimeUnit.SECONDS))
                    callback(index)
                }, executor)
            }
        check(ready.await(boundSeconds, TimeUnit.SECONDS))
        start.countDown()
        CompletableFuture.allOf(*responses.toTypedArray()).get(boundSeconds, TimeUnit.SECONDS)
        responses.map { it.join() }
    }

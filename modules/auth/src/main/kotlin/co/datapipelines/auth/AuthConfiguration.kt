package co.datapipelines.auth

import co.datapipelines.auth.oauth.SignInClosureNudge
import co.datapipelines.auth.oauth.SystemCeremonyRepository
import co.datapipelines.auth.oauth.SystemSignInClosing
import co.datapipelines.auth.oauth.SystemSignOut
import co.datapipelines.persistence.BatchingWriter
import com.fasterxml.jackson.databind.ObjectMapper
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.transaction.PlatformTransactionManager

/**
 * Explicit bean wiring for the auth module (015, module-structure.md §8.4): every
 * collaborator below used to enter the context by component scan; now each is a
 * declared `@Bean`. Method names match the old scanned bean names
 * (`userService`, `apiKeyRepository`, ...) so any by-name reference keeps resolving.
 *
 * ## The three auth filters are NOT beans (spec D4)
 * [AuthFilters] groups three PLAIN objects constructed inline in [authFilters].
 * A `Filter` that is never a top-level bean is never auto-registered with the
 * servlet container, so the AU-API-10 double-execution hazard (two Argon2
 * verifications per API key, two rate-limit increments per login, container-level
 * copies running on `permitAll` paths) is structurally impossible — that is why
 * `AuthFilterRegistrationConfig` and its three disabled `FilterRegistrationBean`
 * workarounds were deleted rather than ported. [SecurityConfig] keeps taking
 * [AuthFilters] and its `addFilterBefore` calls are untouched; the exact-once
 * behavior is proven at the wire by `AuthHttpBoundaryTest`.
 */
@Configuration
@EnableConfigurationProperties(
    WorkspacesProperties::class,
    PromotionProperties::class,
    PersistenceProperties::class,
    AuditProperties::class,
)
@Suppress("TooManyFunctions") // the wiring class: one function per bean, which is the point
class AuthConfiguration {
    /**
     * The ONE production [PermissionResolver] (security-assurance record §7.1, B4): the role table.
     * No profile, no property, no condition — `PackagedResolverTest` fails the build on any, and on a
     * second implementation packaged in the application jar.
     */
    @Bean
    fun permissionResolver(): PermissionResolver = RolePermissionsResolver

    /** Makes every decision point ask the context's resolver; restores the production one on close. */
    @Bean
    fun permissionResolverInstallation(resolver: PermissionResolver): PermissionResolverInstallation =
        PermissionResolverInstallation(resolver)

    @Bean
    fun userRepository(jdbc: NamedParameterJdbcTemplate): UserRepository = UserRepository(jdbc)

    @Bean
    fun apiKeyRepository(jdbc: NamedParameterJdbcTemplate): ApiKeyRepository = ApiKeyRepository(jdbc)

    @Bean
    fun workspaceRepository(jdbc: NamedParameterJdbcTemplate): WorkspaceRepository = WorkspaceRepository(jdbc)

    @Bean
    fun workspaceInvitationRepository(jdbc: NamedParameterJdbcTemplate): WorkspaceInvitationRepository = WorkspaceInvitationRepository(jdbc)

    @Bean
    fun authCache(authProperties: AuthProperties): AuthCache = AuthCache(authProperties)

    /**
     * #266 — the audit log's batching writer (auth.md §10): an ordered group commit shared by
     * concurrent callers, partitioned by key. Closed at context shutdown after a bounded drain;
     * `web`'s `PersistenceDrainLifecycle` stops it earlier, after the web server's graceful drain.
     *
     * Built whether or not [auditLogger] uses it (#266b: `datapipelines.persistence.audit.enabled`
     * ships false) — idle, as under `enabled: false`: its `writers` threads park, its meters stay
     * bound and read zero (an absent meter would look like a missing one), and the drain stops it
     * with nothing to do. No conditional bean, so the drain and the metrics wiring stay one shape.
     */
    @Bean(destroyMethod = "close")
    fun auditWriter(
        jdbc: NamedParameterJdbcTemplate,
        persistence: PersistenceProperties,
    ): BatchingWriter<AuditRow> = BatchingWriter(AUDIT_STORE, persistence.toConfig(), AuditRowSink(jdbc))

    /**
     * The writer is handed over only when BOTH `datapipelines.persistence.enabled` and
     * `datapipelines.persistence.audit.enabled` are true (#266b; configuration §3.32). By default the
     * second is false and every audit row is the direct INSERT — on the caller's transaction when it
     * holds one, on its own otherwise (auth.md §10.1A). Switched on: batched outside a transaction,
     * still direct inside one.
     */
    @Bean
    fun auditLogger(
        jdbc: NamedParameterJdbcTemplate,
        objectMapper: ObjectMapper,
        persistence: PersistenceProperties,
        auditWriter: BatchingWriter<AuditRow>,
    ): AuditLogger = AuditLogger(jdbc, objectMapper, auditWriter.takeIf { persistence.enabled && persistence.audit.enabled })

    @Bean
    fun jwtService(
        jwtProperties: JwtProperties,
        authProperties: AuthProperties,
    ): JwtService = JwtService(jwtProperties, authProperties)

    @Bean
    fun userService(
        userRepository: UserRepository,
        authCache: AuthCache,
        authProperties: AuthProperties,
        auditLogger: AuditLogger,
        sharedLoginDirectory: ObjectProvider<SharedLoginDirectoryPort>,
        mfaRepository: ObjectProvider<MfaRepository>,
    ): UserService =
        UserService(
            userRepository = userRepository,
            authCache = authCache,
            authProperties = authProperties,
            auditLogger = auditLogger,
            sharedLoginDirectory = sharedLoginDirectory.getIfAvailable(),
            mfaRepository = mfaRepository.getIfAvailable(),
        )

    /**
     * [lastUsedWorkspaceStore] is an `ObjectProvider`: the Redis implementation lives in
     * `web` (module-structure §3.1 rule 3), so auth-only contexts (the module's own test
     * slices) legitimately have none — last-used then degrades to first-membership, by
     * design (see the port's KDoc).
     *
     * [contentCheck] (the `workspace.in_use` port) is optional the same way: `web` wires the
     * real one over the pipeline/template/datasource repositories; auth-only test slices
     * default to "no content", which is true of every workspace they create.
     */
    @Suppress("LongParameterList") // the wiring bean — every parameter is an @Bean reference (019 precedent)
    @Bean
    fun workspaceService(
        workspaceRepository: WorkspaceRepository,
        apiKeyRepository: ApiKeyRepository,
        userRepository: UserRepository,
        authCache: AuthCache,
        lastUsedWorkspaceStore: ObjectProvider<LastUsedWorkspaceStore>,
        auditLogger: AuditLogger,
        workspaceInvitationRepository: WorkspaceInvitationRepository,
        authProperties: AuthProperties,
        contentCheck: ObjectProvider<WorkspaceContentCheck>,
        demoWorkspaceSeeder: ObjectProvider<DemoWorkspaceSeeder>,
        userService: UserService,
        managedDatasourceGrants: ObjectProvider<ManagedDatasourceGrants>,
        deletionGuard: ObjectProvider<WorkspaceDeletionGuard>,
        lifecycleFence: ObjectProvider<WorkspaceLifecycleFence>,
    ): WorkspaceService =
        WorkspaceService(
            workspaceRepository,
            apiKeyRepository,
            userRepository,
            authCache,
            lastUsedWorkspaceStore.getIfAvailable(),
            auditLogger,
            workspaceInvitationRepository,
            authProperties,
            contentCheck.getIfAvailable() ?: WorkspaceContentCheck.NONE,
            // An ObjectProvider so auth-only test slices — which have no user service and no
            // examples file — construct a WorkspaceService without one. In the application it
            // is always present; the D-R11 demo join is not optional there.
            demoWorkspaceSeeder.getIfAvailable(),
            // Keys v2 (A17/B6) — member removal deactivates a revoked key's identity; the user
            // service has no dependency on this one, so the reference is direct.
            userService,
            // #823 — the managed lake's grant in the creation transaction. An ObjectProvider for the same reason as the
            // seeder above: an auth-only slice has no datasource layer, and creates exactly what it always did.
            managedDatasourceGrants.getIfAvailable() ?: ManagedDatasourceGrants.NONE,
            deletionGuard.getIfAvailable() ?: WorkspaceDeletionGuard.AUTH_ONLY,
            lifecycleFence.getIfAvailable() ?: WorkspaceLifecycleFence.NONE,
        )

    /**
     * D-R11's `demo` seeder. A plain bean rather than an `ObjectProvider` dance: the workspace
     * the product ships is not optional, and the seeder's own O-3 check is what makes running
     * it on every boot safe.
     */
    @Bean
    fun demoWorkspaceSeeder(
        workspaceRepository: WorkspaceRepository,
        auditLogger: AuditLogger,
        userService: UserService,
        contentSeeder: ObjectProvider<WorkspaceContentSeeder>,
        instanceDatasourceGrants: ObjectProvider<InstanceDatasourceGrants>,
        lifecycleFence: ObjectProvider<WorkspaceLifecycleFence>,
    ): DemoWorkspaceSeeder =
        DemoWorkspaceSeeder(
            workspaceRepository,
            auditLogger,
            userService,
            contentSeeder.getIfAvailable(),
            lifecycleFence.getIfAvailable() ?: WorkspaceLifecycleFence.NONE,
            instanceDatasourceGrants.getIfAvailable() ?: InstanceDatasourceGrants.NONE,
        )

    /**
     * 180 (D15) — the ONE liveness predicate, a bean so the session filter and the key
     * service judge through the SAME object rather than two constructions of the same rule.
     */
    @Bean
    fun principalLiveness(
        userService: UserService,
        workspaceService: WorkspaceService,
    ): PrincipalLiveness = PrincipalLiveness(userService, workspaceService)

    @Suppress("LongParameterList") // the wiring bean — every parameter is an @Bean reference (019 precedent)
    @Bean
    fun apiKeyService(
        apiKeyRepository: ApiKeyRepository,
        userService: UserService,
        authCache: AuthCache,
        auditLogger: AuditLogger,
        secretHasher: SecretHasher,
        workspaceService: WorkspaceService,
        principalLiveness: PrincipalLiveness,
        secretSealer: ObjectProvider<SecretSealer>,
    ): ApiKeyService =
        ApiKeyService(
            apiKeyRepository,
            userService,
            authCache,
            auditLogger,
            secretHasher,
            workspaceService,
            principalLiveness,
            // D16 — bound in `web` (`DomainConfiguration`) to the datasources module's
            // CredentialEncryptor, which auth cannot see (module-structure §4.2). Optional
            // so this module's own test slices construct the service without one.
            secretSealer.getIfAvailable(),
        )

    @Bean
    fun authErrorWriter(objectMapper: ObjectMapper): AuthErrorWriter = AuthErrorWriter(objectMapper)

    /**
     * The single client-address resolver (R8/T46): constructed here so an invalid
     * `datapipelines.auth.trusted-proxies` entry — anything that does not parse as a CIDR —
     * refuses STARTUP at bean construction, whatever binding form carried it. Empty default:
     * the resolver then returns `remoteAddr` and `X-Forwarded-For` is ignored everywhere.
     */
    @Bean
    fun clientAddressResolver(authProperties: AuthProperties): ClientAddressResolver = ClientAddressResolver(authProperties.trustedProxies)

    @Bean
    fun authEntryPoint(authErrorWriter: AuthErrorWriter): AuthEntryPoint = AuthEntryPoint(authErrorWriter)

    @Bean
    fun authAccessDeniedHandler(
        authErrorWriter: AuthErrorWriter,
        clientAddressResolver: ClientAddressResolver,
    ): AuthAccessDeniedHandler = AuthAccessDeniedHandler(authErrorWriter, clientAddressResolver)

    @Bean
    fun auditLogoutHandler(
        auditLogger: AuditLogger,
        clientAddressResolver: ClientAddressResolver,
    ): AuditLogoutHandler = AuditLogoutHandler(auditLogger, clientAddressResolver)

    /** #1239 — the sign-out transaction; the closure worker, when the application has one, is told to run at once. */
    @Bean
    fun systemSignOut(
        jdbc: NamedParameterJdbcTemplate,
        systemSignInClosing: SystemSignInClosing,
        auditLogger: AuditLogger,
        @Qualifier("metadataTransactionManager") transactionManager: PlatformTransactionManager,
        nudge: ObjectProvider<SignInClosureNudge>,
    ): SystemSignOut =
        SystemSignOut(SystemCeremonyRepository(jdbc), systemSignInClosing, auditLogger, transactionManager) {
            nudge.getIfAvailable { SignInClosureNudge.NONE }
        }

    @Bean
    fun authProviderRepository(
        jdbcTemplate: JdbcTemplate,
        objectMapper: ObjectMapper,
    ): AuthProviderRepository = AuthProviderRepository(jdbcTemplate, objectMapper)

    /** The public entry-approval store (#1338), wired in both deployment modes; it never reads the Business schema. */
    @Bean
    fun authEntryRepository(jdbcTemplate: JdbcTemplate): AuthEntryRepository = AuthEntryRepository(jdbcTemplate)

    /** The System OAuth client registrations (#1239), readable in both deployment modes and with the issuer off. */
    @Bean
    fun oauthSystemClientRepository(jdbcTemplate: JdbcTemplate): OauthSystemClientRepository = OauthSystemClientRepository(jdbcTemplate)

    @Bean
    fun sharedLoginDirectoryRepository(
        jdbcTemplate: JdbcTemplate,
        objectMapper: ObjectMapper,
    ): SharedLoginDirectoryRepository = SharedLoginDirectoryRepository(jdbcTemplate, objectMapper)

    @Bean
    fun providerMetadataHttpClient(
        objectMapper: ObjectMapper,
        authProperties: AuthProperties,
        environment: Environment,
    ): ProviderMetadataHttpClient {
        val posture = environment.getProperty("datapipelines.posture").orEmpty()
        val hardened =
            posture.equals("hardened", ignoreCase = true) ||
                environment.activeProfiles.any { it.equals("hardened", ignoreCase = true) }
        return ProviderMetadataHttpClient(
            objectMapper = objectMapper,
            timeoutSeconds = authProperties.oidc.providerReadTimeoutSeconds,
            allowLoopbackHttp = !hardened,
        )
    }

    @Bean
    @Suppress("LongParameterList")
    fun authProviderConfigImporter(
        authProviderRepository: AuthProviderRepository,
        authProperties: AuthProperties,
        providerMetadataHttpClient: ProviderMetadataHttpClient,
        secretSealer: ObjectProvider<SecretSealer>,
        objectMapper: ObjectMapper,
        @Qualifier("metadataTransactionManager") transactionManager: PlatformTransactionManager,
        namespaceAdapter: ObjectProvider<ProviderNamespaceAdapter>,
    ): AuthProviderConfigImporter =
        AuthProviderConfigImporter(
            repository = authProviderRepository,
            authProperties = authProperties,
            metadataHttpClient = providerMetadataHttpClient,
            secretSealer = secretSealer.getIfAvailable(),
            objectMapper = objectMapper,
            transactionManager = transactionManager,
            namespaceAdapter = namespaceAdapter.getIfAvailable() ?: ProviderNamespaceAdapter.DEFAULT,
        )

    @Bean
    @Suppress("LongParameterList")
    fun oidcSuccessHandler(
        userService: UserService,
        auditLogger: AuditLogger,
        authProperties: AuthProperties,
        clientAddressResolver: ClientAddressResolver,
        mfaService: MfaService,
        providerRepository: ObjectProvider<AuthProviderRepository>,
        @Qualifier("metadataTransactionManager") transactionManager: PlatformTransactionManager,
        sharedLoginDirectory: ObjectProvider<SharedLoginDirectoryPort>,
    ): OidcSuccessHandler {
        val registry = providerRepository.getIfAvailable()
        return OidcSuccessHandler(
            userService = userService,
            auditLogger = auditLogger,
            authProperties = authProperties,
            clientAddressResolver = clientAddressResolver,
            mfaService = mfaService,
            providerRepository = registry,
            signInGate = registry?.let { ProviderSignInGate(it, transactionManager) },
            sharedLoginDirectory = sharedLoginDirectory.getIfAvailable(),
        )
    }

    /** The provider-login failure path (auth.md §5.5): WARN, audit, opaque redirect. */
    @Bean
    fun oauth2LoginFailureHandler(
        auditLogger: AuditLogger,
        clientAddressResolver: ClientAddressResolver,
        authProperties: AuthProperties,
    ): OAuth2LoginFailureHandler = OAuth2LoginFailureHandler(auditLogger, clientAddressResolver, authProperties)

    @Bean
    fun scopeInterceptor(
        authErrorWriter: AuthErrorWriter,
        auditLogger: AuditLogger,
        businessRequestAuthorizer: ObjectProvider<BusinessRequestAuthorizer>,
    ): ScopeInterceptor =
        ScopeInterceptor(
            errorWriter = authErrorWriter,
            auditLogger = auditLogger,
            businessAuthorizer = businessRequestAuthorizer.getIfAvailable() ?: BusinessRequestAuthorizer.NONE,
        )

    @Bean
    fun forcedPasswordChangeInterceptor(
        userService: UserService,
        authErrorWriter: AuthErrorWriter,
    ): ForcedPasswordChangeInterceptor = ForcedPasswordChangeInterceptor(userService, authErrorWriter)

    @Bean
    fun cookieOAuth2AuthorizationRequestRepository(
        jwtService: JwtService,
        objectMapper: ObjectMapper,
        authProperties: AuthProperties,
        providerRepository: ObjectProvider<AuthProviderRepository>,
    ): CookieOAuth2AuthorizationRequestRepository =
        CookieOAuth2AuthorizationRequestRepository(
            jwtService = jwtService,
            objectMapper = objectMapper,
            secureCookies = authProperties.secureCookies(),
            providerRepository = providerRepository.getIfAvailable(),
        )

    /**
     * The servlet filters the auth chain installs (auth.md §8.2), built as plain
     * objects — deliberately NOT exposed as individual beans (see class KDoc).
     */
    @Suppress("LongParameterList")
    @Bean
    fun authFilters(
        apiKeyService: ApiKeyService,
        apiKeyRepository: ApiKeyRepository,
        auditLogger: AuditLogger,
        jwtService: JwtService,
        userService: UserService,
        mfaRepository: MfaRepository,
        authProperties: AuthProperties,
        authErrorWriter: AuthErrorWriter,
        workspaceService: WorkspaceService,
        lastUsedWorkspaceStore: ObjectProvider<LastUsedWorkspaceStore>,
        clientAddressResolver: ClientAddressResolver,
        promotionProperties: PromotionProperties,
        meterRegistry: ObjectProvider<MeterRegistry>,
        providerRepository: ObjectProvider<AuthProviderRepository>,
        businessRequestAuthorizer: ObjectProvider<BusinessRequestAuthorizer>,
        sharedLoginDirectory: ObjectProvider<SharedLoginDirectoryPort>,
        systemSignOut: SystemSignOut,
        authEntryPoint: AuthEntryPoint,
    ): AuthFilters =
        AuthFilters(
            apiKey = ApiKeyFilter(apiKeyService, apiKeyRepository, auditLogger, clientAddressResolver, authErrorWriter),
            jwt =
                JwtAuthenticationFilter(
                    jwtService = jwtService,
                    mfaRepository = mfaRepository,
                    authProperties = authProperties,
                    clientAddressResolver = clientAddressResolver,
                    providerRepository = providerRepository.getIfAvailable(),
                    businessAuthorizer = businessRequestAuthorizer.getIfAvailable() ?: BusinessRequestAuthorizer.NONE,
                    sharedLoginDirectory = sharedLoginDirectory.getIfAvailable(),
                    auditLogger = auditLogger,
                ),
            oidcSignedInBounce =
                OidcSignedInBounceFilter(
                    jwtService = jwtService,
                    mfaRepository = mfaRepository,
                    authProperties = authProperties,
                    sharedLoginDirectory = sharedLoginDirectory.getIfAvailable(),
                ),
            signOut = SystemSignOutFilter(systemSignOut, clientAddressResolver, authEntryPoint),
            loginRateLimit =
                LoginRateLimitFilter(
                    clientAddressResolver,
                    authProperties,
                    authErrorWriter,
                    // ObjectProvider, not a required bean: this module is used by test contexts
                    // that carry no actuator autoconfiguration and therefore no MeterRegistry.
                    // The fallback is a real in-memory registry, never a no-op double — the
                    // filter always has somewhere to count, and the deployment (which does have
                    // actuator) always exports it.
                    meterRegistry.getIfAvailable { SimpleMeterRegistry() },
                ),
            promotionServerKey =
                PromotionServerKeyFilter(
                    promotionProperties,
                    userService,
                    authErrorWriter,
                    auditLogger,
                    clientAddressResolver,
                    apiKeyService,
                    apiKeyRepository,
                ),
            workspaceResolution =
                WorkspaceResolutionFilter(
                    workspaceService,
                    lastUsedWorkspaceStore.getIfAvailable(),
                    authErrorWriter,
                    auditLogger,
                    clientAddressResolver,
                ),
        )

    companion object {
        /** The audit writer's `store` tag and thread-name stem (observability §4). */
        const val AUDIT_STORE = "audit"
    }
}

package co.datapipelines.auth

import co.datapipelines.auth.oauth.SignInResumption
import co.datapipelines.auth.oauth.SystemAttemptRepository
import co.datapipelines.auth.oauth.SystemCeremonyRepository
import co.datapipelines.auth.oauth.SystemSignInResumption
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import java.time.Duration

/**
 * Bean wiring for management member MFA (#1237, dp-auth-spec §§3–8) — a sibling of
 * [AuthConfiguration] and [LocalAuthConfiguration].
 *
 * Production (`web`/`app`) wires a real AES-256-GCM [SecretSealer] and a Redis-backed
 * [AuthAdmissionLimiter]. Both optional providers fail closed if absent so an incomplete test
 * context can never store unencrypted seeds or skip rate limiting silently. A context without a [ManagementMfaMode] bean
 * requires MFA (#1417).
 */
@Configuration
@Import(MfaFactorResetHooksConfiguration::class)
class MfaConfiguration {
    @Bean
    fun mfaRepository(
        jdbc: NamedParameterJdbcTemplate,
        mode: ObjectProvider<ManagementMfaMode>,
    ): MfaRepository = MfaRepository(jdbc, mode.getIfAvailable() ?: ManagementMfaMode.REQUIRED)

    @Bean
    fun mfaSealer(secretSealer: ObjectProvider<SecretSealer>): MfaSealer = MfaSealer(secretSealer.getIfAvailable() ?: FAIL_CLOSED_SEALER)

    @Bean
    fun sameOriginGuard(
        authProperties: AuthProperties,
        clientAddressResolver: ClientAddressResolver,
    ): SameOriginGuard = SameOriginGuard(authProperties, clientAddressResolver)

    @Suppress("LongParameterList")
    @Bean
    fun mfaLoginCompletion(
        mfaRepository: MfaRepository,
        workspaceService: WorkspaceService,
        userService: UserService,
        userRepository: UserRepository,
        jwtService: JwtService,
        auditLogger: AuditLogger,
        mailNotices: MailNotices,
        @Qualifier("metadataTransactionManager") transactionManager: PlatformTransactionManager,
        providerRepository: ObjectProvider<AuthProviderRepository>,
        sharedLoginDirectory: ObjectProvider<SharedLoginDirectoryPort>,
        invitationRepository: WorkspaceInvitationRepository,
        authCache: AuthCache,
        jdbc: NamedParameterJdbcTemplate,
        authProperties: AuthProperties,
        resumption: SignInResumption,
    ): MfaLoginCompletion =
        MfaLoginCompletion(
            repository = mfaRepository,
            workspaceService = workspaceService,
            userService = userService,
            jwtService = jwtService,
            auditLogger = auditLogger,
            mailNotices = mailNotices,
            transactionManager = transactionManager,
            signInGate = providerRepository.getIfAvailable()?.let { ProviderSignInGate(it, transactionManager) },
            sharedLoginDirectory = sharedLoginDirectory.getIfAvailable(),
            userRepository = userRepository,
            invitations = LoginInvitationConsumer(invitationRepository, authCache, auditLogger),
            resumption = resumption,
            signIns =
                SystemSignInOpener(
                    SystemCeremonyRepository(jdbc),
                    authProperties.baseUrl?.takeIf { it.isNotBlank() } ?: SystemSignInOpener.NO_ORIGIN,
                    Duration.ofHours(authProperties.jwt.ttlHours),
                ),
        )

    @Suppress("LongParameterList") // wiring bean: every parameter is a declared @Bean reference
    @Bean
    fun mfaService(
        mfaRepository: MfaRepository,
        userRepository: UserRepository,
        authCache: AuthCache,
        localPasswordService: LocalPasswordService,
        secretHasher: SecretHasher,
        mfaSealer: MfaSealer,
        mfaLoginCompletion: MfaLoginCompletion,
        admissionLimiter: ObjectProvider<AuthAdmissionLimiter>,
        auditLogger: AuditLogger,
        authProperties: AuthProperties,
        @Qualifier("metadataTransactionManager") transactionManager: PlatformTransactionManager,
        resetHooks: ObjectProvider<MfaFactorResetHook>,
        resumption: SignInResumption,
    ): MfaService =
        MfaService(
            repository = mfaRepository,
            userRepository = userRepository,
            authCache = authCache,
            localPasswordService = localPasswordService,
            secretHasher = secretHasher,
            sealer = mfaSealer,
            loginCompletion = mfaLoginCompletion,
            admissionLimiter = admissionLimiter.getIfAvailable() ?: AuthAdmissionLimiter.UNAVAILABLE,
            auditLogger = auditLogger,
            authProperties = authProperties,
            transactionManager = transactionManager,
            resetHooks = resetHooks.orderedStream().toList(),
            resumption = resumption,
        )

    /** Only an enabled issuer has attempts a login could continue (#1239 §A.1). */
    @Bean
    fun signInResumption(
        jdbc: NamedParameterJdbcTemplate,
        authProperties: AuthProperties,
    ): SignInResumption = if (authProperties.oauth.enabled) SystemSignInResumption(SystemAttemptRepository(jdbc)) else SignInResumption.None

    private companion object {
        private val FAIL_CLOSED_SEALER =
            object : SecretSealer {
                override fun seal(
                    plaintext: String,
                    aad: String,
                ): ByteArray = error("SecretSealer bean is required to seal MFA seeds")

                override fun open(
                    sealed: ByteArray,
                    aad: String,
                ): String = error("SecretSealer bean is required to open MFA seeds")
            }
    }
}

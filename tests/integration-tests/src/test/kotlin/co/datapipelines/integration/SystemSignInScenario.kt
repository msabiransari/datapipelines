package co.datapipelines.integration

import co.datapipelines.auth.ApiKeyRepository
import co.datapipelines.auth.AuditLogger
import co.datapipelines.auth.AuthCache
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.JwtService
import co.datapipelines.auth.LoginBindingPin
import co.datapipelines.auth.LoginInvitationConsumer
import co.datapipelines.auth.LoginMethod
import co.datapipelines.auth.MfaChallenge
import co.datapipelines.auth.MfaChallengePurpose
import co.datapipelines.auth.MfaLoginCompletion
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.ProviderPin
import co.datapipelines.auth.ProviderSignInGate
import co.datapipelines.auth.SharedLoginDirectoryPort
import co.datapipelines.auth.SystemSignInOpener
import co.datapipelines.auth.User
import co.datapipelines.auth.UserRepository
import co.datapipelines.auth.UserService
import co.datapipelines.auth.WorkspaceInvitationRepository
import co.datapipelines.auth.WorkspaceRepository
import co.datapipelines.auth.WorkspaceService
import co.datapipelines.auth.oauth.SystemCeremonyRepository
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

/** What one replica's System sign-in reads and writes with: its pool, repositories and the shared directory (#1337). */
internal class SignInStore(
    val dataSource: DataSource,
    val userRepository: UserRepository,
    val auditLogger: AuditLogger,
    val mfaRepository: MfaRepository,
    val transactionManager: PlatformTransactionManager,
    val authProviders: AuthProviderRepository,
    val sharedDirectory: SharedLoginDirectoryPort,
)

/** The verified end of a System sign-in on one replica: the workspace service and the completion that follows TOTP (#1337). */
internal class SystemSignInScenario(
    store: SignInStore,
    users: UserService,
    jwt: JwtService,
    props: AuthProperties,
) {
    constructor(
        replica: BusinessContractReplica,
        users: UserService,
        jwt: JwtService,
        props: AuthProperties,
    ) : this(
        SignInStore(
            replica.dataSource,
            replica.userRepository,
            replica.auditLogger,
            replica.mfaRepository,
            replica.transactionManager,
            replica.authProviders,
            replica.sharedDirectory,
        ),
        users,
        jwt,
        props,
    )

    private val named = NamedParameterJdbcTemplate(store.dataSource)
    private val cache = AuthCache(props)
    private val invitations = WorkspaceInvitationRepository(named)

    val workspaces =
        WorkspaceService(
            workspaceRepository = WorkspaceRepository(named),
            apiKeyRepository = ApiKeyRepository(named),
            userRepository = store.userRepository,
            authCache = cache,
            lastUsedWorkspaceStore = null,
            auditLogger = store.auditLogger,
            invitationRepository = invitations,
            authProperties = props,
            userService = users,
        )

    private val completion =
        MfaLoginCompletion(
            repository = store.mfaRepository,
            workspaceService = workspaces,
            userService = users,
            jwtService = jwt,
            auditLogger = store.auditLogger,
            transactionManager = store.transactionManager,
            signIns = SystemSignInOpener(SystemCeremonyRepository(named), "https://dp.example", Duration.ofHours(props.jwt.ttlHours)),
            signInGate = ProviderSignInGate(store.authProviders, store.transactionManager),
            sharedLoginDirectory = store.sharedDirectory,
            userRepository = store.userRepository,
            invitations = LoginInvitationConsumer(invitations, cache, store.auditLogger),
        )

    /** Gives [user] the active factor a completed sign-in is recorded against (#1239); a race enrolls before it starts. */
    fun enroll(user: User) {
        named.jdbcTemplate.update(ENROLL_FACTOR, user.id)
    }

    /** Completes [user]'s sign-in after a verified TOTP: by password without [binding], through the provider with it. */
    fun complete(
        user: User,
        binding: LoginBindingPin? = null,
        providerPin: ProviderPin? = null,
    ): MfaLoginCompletion.CompletedSession {
        enroll(user)
        val now = Instant.now()
        val challenge =
            MfaChallenge(
                id = UUID.randomUUID(),
                memberId = user.id,
                purpose = MfaChallengePurpose.LOGIN_CHALLENGE,
                loginMethod = if (binding == null) LoginMethod.PWD else LoginMethod.OIDC,
                provider = user.provider,
                primaryAuthenticatedAt = now,
                returnTo = "/dashboard",
                handoffId = null,
                enrollmentAuthId = null,
                pendingSecretSealed = null,
                pendingEncryptionKeyVersion = null,
                authorizedFactorEpoch = 1,
                failedAttempts = 0,
                maxAttempts = MAX_ATTEMPTS,
                expiresAt = now.plus(CHALLENGE_LIFETIME),
                consumedAt = null,
                createdAt = now,
                providerPin = providerPin,
                bindingPin = binding,
            )
        return completion.completeLogin(user, challenge, factorEpoch = 1, now = now, sourceIp = null, userAgent = null)
    }

    private companion object {
        const val MAX_ATTEMPTS = 5
        const val ENROLL_FACTOR =
            "INSERT INTO public.member_authenticators (member_id, status, epoch, secret_sealed, encryption_key_version, " +
                "last_accepted_step, enrolled_at) VALUES (?, 'ACTIVE', 1, decode(repeat('01', 40), 'hex'), 1, 1, NOW()) " +
                "ON CONFLICT DO NOTHING"
        val CHALLENGE_LIFETIME: Duration = Duration.ofMinutes(5)
    }
}

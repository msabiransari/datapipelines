package co.datapipelines.integration

import co.datapipelines.auth.ApiKeyRepository
import co.datapipelines.auth.AuthCache
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.JwtService
import co.datapipelines.auth.LoginBindingPin
import co.datapipelines.auth.LoginInvitationConsumer
import co.datapipelines.auth.LoginMethod
import co.datapipelines.auth.MfaChallenge
import co.datapipelines.auth.MfaChallengePurpose
import co.datapipelines.auth.MfaLoginCompletion
import co.datapipelines.auth.ProviderPin
import co.datapipelines.auth.ProviderSignInGate
import co.datapipelines.auth.User
import co.datapipelines.auth.UserService
import co.datapipelines.auth.WorkspaceInvitationRepository
import co.datapipelines.auth.WorkspaceRepository
import co.datapipelines.auth.WorkspaceService
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** The verified end of a System sign-in on one replica: the workspace service and the completion that follows TOTP (#1337). */
internal class SystemSignInScenario(
    replica: BusinessContractReplica,
    users: UserService,
    jwt: JwtService,
    props: AuthProperties,
) {
    private val named = NamedParameterJdbcTemplate(replica.dataSource)
    private val cache = AuthCache(props)
    private val invitations = WorkspaceInvitationRepository(named)

    val workspaces =
        WorkspaceService(
            workspaceRepository = WorkspaceRepository(named),
            apiKeyRepository = ApiKeyRepository(named),
            userRepository = replica.userRepository,
            authCache = cache,
            lastUsedWorkspaceStore = null,
            auditLogger = replica.auditLogger,
            invitationRepository = invitations,
            authProperties = props,
            userService = users,
        )

    private val completion =
        MfaLoginCompletion(
            repository = replica.mfaRepository,
            workspaceService = workspaces,
            userService = users,
            jwtService = jwt,
            auditLogger = replica.auditLogger,
            transactionManager = replica.transactionManager,
            signInGate = ProviderSignInGate(replica.authProviders, replica.transactionManager),
            sharedLoginDirectory = replica.sharedDirectory,
            userRepository = replica.userRepository,
            invitations = LoginInvitationConsumer(invitations, cache, replica.auditLogger),
        )

    /** Completes [user]'s sign-in after a verified TOTP: by password without [binding], through the provider with it. */
    fun complete(
        user: User,
        binding: LoginBindingPin? = null,
        providerPin: ProviderPin? = null,
    ): MfaLoginCompletion.CompletedSession {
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
        val CHALLENGE_LIFETIME: Duration = Duration.ofMinutes(5)
    }
}

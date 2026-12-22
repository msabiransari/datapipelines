package co.datapipelines.auth

import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant

/**
 * Deferred post-MFA login completion and server-owned return destination resolution
 * (#1237, dp-auth-spec §4).
 *
 * Workspace resolution (`workspaceForLogin`, invitation materialization, demo join), new-user
 * notices, `last_login_at`, `auth.login.success`, and `dp_session` minting are ALL deferred
 * here until TOTP verification succeeds.
 */
@Suppress("LongParameterList")
class MfaLoginCompletion(
    private val repository: MfaRepository,
    private val workspaceService: WorkspaceService,
    private val userService: UserService,
    private val jwtService: JwtService,
    private val auditLogger: AuditLogger,
    transactionManager: PlatformTransactionManager,
    private val mailNotices: MailNotices = MailNotices.NONE,
    private val consentReturnEnabled: Boolean = false,
    private val signInGate: ProviderSignInGate? = null,
    private val sharedLoginDirectory: SharedLoginDirectoryPort? = null,
    private val userRepository: UserRepository? = null,
) {
    private val tx = TransactionTemplate(transactionManager)

    data class CompletedSession(
        val jwt: String,
        val activeWorkspace: String?,
        val returnTo: String,
    ) {
        override fun toString(): String = "CompletedSession(activeWorkspace=$activeWorkspace, returnTo=$returnTo, jwt=[REDACTED])"
    }

    /**
     * Resolves [requested] against the server-owned allowlist. Staged `/auth/oauth/consent`
     * remains unreachable until #1241 enables consent.
     */
    fun allowlistedReturnTo(requested: String?): String =
        when (requested) {
            CONSENT_PATH -> if (consentReturnEnabled) CONSENT_PATH else DASHBOARD_PATH
            else -> DASHBOARD_PATH
        }

    /**
     * Checks a provider challenge before resolving its workspace, then rechecks under the provider row's share lock.
     * The notice claim, last login, success audit and session are issued only after that second check.
     */
    fun completeLogin(
        user: User,
        challenge: MfaChallenge,
        factorEpoch: Int,
        now: Instant,
        sourceIp: String?,
        userAgent: String?,
    ): CompletedSession {
        val gate = signInGate
        if (challenge.loginMethod != LoginMethod.OIDC || gate == null) {
            return tx.execute {
                val live = verifyLiveLoginIdentity(user, challenge)
                val workspace = workspaceService.workspaceForLogin(live, live.email, challenge.loginMethod)?.name
                issueLogin(live, challenge, factorEpoch, now, sourceIp, userAgent, workspace)
            }!!
        }
        return requireHeld(
            challenge,
            gate.underPin(challenge.providerPin, registrationId = null) {
                val live = verifyLiveLoginIdentity(user, challenge)
                val workspace = workspaceService.workspaceForLogin(live, live.email, challenge.loginMethod)?.name
                issueLogin(live, challenge, factorEpoch, now, sourceIp, userAgent, workspace)
            },
        )
    }

    /**
     * #1337 §A.2: under the completing transaction lock, verify the System human is still active,
     * its directory identity is ACTIVE at the canonical email, and (for provider logins carrying a
     * binding pin) the binding is still ACTIVE at the exact pinned revision — before consuming any
     * pending workspace invitation or issuing a session JWT.
     */
    private fun verifyLiveLoginIdentity(
        user: User,
        challenge: MfaChallenge,
    ): User {
        val live = userRepository?.findByIdForUpdate(user.id) ?: user
        if (!live.isHuman || !live.isActive) {
            throw SessionInvalidException("Account is no longer active for sign-in")
        }
        val dir = sharedLoginDirectory ?: return live
        val identity = dir.findSystemIdentityByAccount(live.id)
        if (identity == null || identity.state != DirectoryReservationState.ACTIVE || identity.normalizedEmail != live.email) {
            throw SessionInvalidException("System login directory reservation is no longer active")
        }
        val bindingId = challenge.authBindingId
        if (bindingId != null) {
            val binding = dir.findBindingForSide(bindingId, LoginSide.SYSTEM)
            val bindingValid =
                binding != null &&
                    binding.state == DirectoryReservationState.ACTIVE &&
                    binding.localAccountId == live.id &&
                    (challenge.authBindingRevision == null || binding.revision == challenge.authBindingRevision)
            if (!bindingValid) {
                throw SessionInvalidException("Identity binding for this sign-in is no longer active")
            }
        }
        return live
    }

    private fun <T> requireHeld(
        challenge: MfaChallenge,
        decision: ProviderSignInGate.Decision<T>,
    ): T =
        when (decision) {
            is ProviderSignInGate.Decision.Held -> decision.value

            ProviderSignInGate.Decision.Refused -> throw SessionInvalidException(
                "Identity provider '${challenge.provider}' is no longer enabled for sign-in",
            )
        }

    private fun issueLogin(
        user: User,
        challenge: MfaChallenge,
        factorEpoch: Int,
        now: Instant,
        sourceIp: String?,
        userAgent: String?,
        activeWorkspace: String? = workspaceService.workspaceForLogin(user, user.email, challenge.loginMethod)?.name,
    ): CompletedSession {
        sendPendingNotice(user, activeWorkspace)
        userService.updateLastLogin(user.id)
        auditLogger.log(
            event = "auth.login.success",
            userId = user.id,
            sourceIp = sourceIp,
            userAgent = userAgent,
            details =
                mapOf(
                    "email" to user.email,
                    "provider" to challenge.provider,
                    "active_workspace" to activeWorkspace,
                ),
        )
        val jwt =
            jwtService.issue(
                user = user,
                activeWorkspace = activeWorkspace,
                loginMethod = challenge.loginMethod,
                mfaAtEpochSeconds = now.epochSecond,
                mfaEpoch = factorEpoch,
                primaryAtEpochSeconds = challenge.primaryAuthenticatedAt.epochSecond,
                providerId = challenge.providerPin?.id,
                providerRevision = challenge.providerPin?.revision,
                bindingId = challenge.authBindingId,
                bindingRevision = challenge.authBindingRevision,
            )
        return CompletedSession(
            jwt = jwt,
            activeWorkspace = activeWorkspace,
            returnTo = allowlistedReturnTo(challenge.returnTo),
        )
    }

    private fun sendPendingNotice(
        user: User,
        workspace: String?,
    ) {
        // Take the duty and persist the mail claim together. MailNotifier dispatches after commit.
        tx.executeWithoutResult {
            if (repository.takeNewUserNotice(user.id)) {
                mailNotices.newUser(user, createdBy = "self-service via ${user.provider}", workspace = workspace)
            }
        }
    }

    @Suppress("LongParameterList")
    fun rotateAssuredSession(
        user: User,
        activeWorkspace: String?,
        loginMethod: LoginMethod,
        factorEpoch: Int,
        primaryAuthenticatedAt: Instant,
        now: Instant,
        returnTo: String,
        providerPin: ProviderPin? = null,
    ): CompletedSession {
        val jwt =
            jwtService.issue(
                user = user,
                activeWorkspace = activeWorkspace,
                loginMethod = loginMethod,
                mfaAtEpochSeconds = now.epochSecond,
                mfaEpoch = factorEpoch,
                primaryAtEpochSeconds = primaryAuthenticatedAt.epochSecond,
                providerId = providerPin?.id,
                providerRevision = providerPin?.revision,
            )
        return CompletedSession(
            jwt = jwt,
            activeWorkspace = activeWorkspace,
            returnTo = allowlistedReturnTo(returnTo),
        )
    }

    companion object {
        const val DASHBOARD_PATH = "/dashboard"
        const val CONSENT_PATH = "/auth/oauth/consent"
    }
}

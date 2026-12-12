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
class MfaLoginCompletion(
    private val repository: MfaRepository,
    private val workspaceService: WorkspaceService,
    private val userService: UserService,
    private val jwtService: JwtService,
    private val auditLogger: AuditLogger,
    transactionManager: PlatformTransactionManager,
    private val mailNotices: MailNotices = MailNotices.NONE,
    private val consentReturnEnabled: Boolean = false,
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

    fun completeLogin(
        user: User,
        challenge: MfaChallenge,
        factorEpoch: Int,
        now: Instant,
        sourceIp: String?,
        userAgent: String?,
    ): CompletedSession {
        val activeWorkspace = workspaceService.workspaceForLogin(user, user.email, challenge.loginMethod)
        sendPendingNotice(user, activeWorkspace?.name)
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
                    "active_workspace" to activeWorkspace?.name,
                ),
        )
        val jwt =
            jwtService.issue(
                user = user,
                activeWorkspace = activeWorkspace?.name,
                loginMethod = challenge.loginMethod,
                mfaAtEpochSeconds = now.epochSecond,
                mfaEpoch = factorEpoch,
                primaryAtEpochSeconds = challenge.primaryAuthenticatedAt.epochSecond,
            )
        return CompletedSession(
            jwt = jwt,
            activeWorkspace = activeWorkspace?.name,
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

    fun rotateAssuredSession(
        user: User,
        activeWorkspace: String?,
        loginMethod: LoginMethod,
        factorEpoch: Int,
        primaryAuthenticatedAt: Instant,
        now: Instant,
        returnTo: String,
    ): CompletedSession {
        val jwt =
            jwtService.issue(
                user = user,
                activeWorkspace = activeWorkspace,
                loginMethod = loginMethod,
                mfaAtEpochSeconds = now.epochSecond,
                mfaEpoch = factorEpoch,
                primaryAtEpochSeconds = primaryAuthenticatedAt.epochSecond,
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

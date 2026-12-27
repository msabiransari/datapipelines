package co.datapipelines.auth

import co.datapipelines.auth.oauth.OauthPaths
import co.datapipelines.auth.oauth.SignInPin
import co.datapipelines.auth.oauth.SignInResumption
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant

/**
 * Deferred post-MFA login completion and server-owned return destination resolution
 * (#1237, dp-auth-spec §4).
 *
 * Workspace resolution (`workspaceForLogin`, invitation materialization, demo join), new-user
 * notices, `last_login_at`, `auth.login.success`, and `dp_session` minting are ALL deferred
 * here until TOTP verification succeeds. Where MFA is not required (#1417) they run after the primary step instead, and
 * the session records that no authenticator was verified.
 */
@Suppress("LongParameterList")
class MfaLoginCompletion(
    private val repository: MfaRepository,
    private val workspaceService: WorkspaceService,
    private val userService: UserService,
    private val jwtService: JwtService,
    private val auditLogger: AuditLogger,
    transactionManager: PlatformTransactionManager,
    private val signIns: SystemSignInOpener,
    private val mailNotices: MailNotices = MailNotices.NONE,
    private val consentReturnEnabled: Boolean = false,
    private val signInGate: ProviderSignInGate? = null,
    private val sharedLoginDirectory: SharedLoginDirectoryPort? = null,
    private val userRepository: UserRepository? = null,
    private val invitations: LoginInvitationConsumer? = null,
    private val resumption: SignInResumption = SignInResumption.None,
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
     * Completes a verified sign-in in three steps, so no lock is held while the workspace is resolved:
     *
     * 1. one short transaction verifies the live login identity (under the provider pin for a provider sign-in) and
     *    consumes the pending invitations of exactly that person (#1337);
     * 2. the workspace is resolved with no transaction and no pooled connection held (#1293);
     * 3. a second transaction verifies the identity again. The notice claim, last login, success audit and session are
     *    issued only there, so a change during step 2 refuses the completion before those writes.
     *
     * [factorEpoch] is the epoch of the factor whose code was verified. It may be null only where MFA is not required, and
     * then [revocationEpoch] ([MemberAuthenticator.revocationEpoch] read at the primary step) must be given (#1417).
     */
    fun completeLogin(
        user: User,
        challenge: MfaChallenge,
        factorEpoch: Int?,
        now: Instant,
        sourceIp: String?,
        userAgent: String?,
        revocationEpoch: Int? = null,
    ): CompletedSession {
        val assurance = issuableAssurance(factorEpoch, revocationEpoch, now)
        val proved = underLiveIdentity(user, challenge) { live -> live.also { invitations?.consume(it) } }
        val workspace = workspaceService.workspaceForLogin(proved, proved.email, challenge.loginMethod)?.name
        return underLiveIdentity(proved, challenge) { live ->
            issueLogin(live, challenge, assurance, now, sourceIp, userAgent, workspace)
        }
    }

    /** The claims the session will carry: MFA proof for a verified factor, otherwise its absence, only where that is allowed. */
    private fun issuableAssurance(
        factorEpoch: Int?,
        revocationEpoch: Int?,
        now: Instant,
    ): SessionAssuranceClaims =
        when {
            factorEpoch != null && factorEpoch >= 1 -> {
                SessionAssuranceClaims(now.epochSecond, factorEpoch, revocationEpoch = null)
            }

            factorEpoch == null && revocationEpoch != null && repository.mode == ManagementMfaMode.NOT_REQUIRED -> {
                SessionAssuranceClaims(mfaAt = null, mfaEpoch = null, revocationEpoch = revocationEpoch)
            }

            else -> {
                throw MfaRequiredException("A sign-in without a verified authenticator is not issued a session")
            }
        }

    /** Runs [work] in one transaction that holds the user row, and for a provider sign-in the provider row, unchanged. */
    private fun <T> underLiveIdentity(
        user: User,
        challenge: MfaChallenge,
        work: (User) -> T,
    ): T {
        val gate = signInGate
        if (challenge.loginMethod != LoginMethod.OIDC || gate == null) {
            return requireNotNull(tx.execute { Completed(work(verifyLiveLoginIdentity(user, challenge))) }).value
        }
        return requireHeld(
            challenge,
            gate.underPin(challenge.providerPin, registrationId = null) { work(verifyLiveLoginIdentity(user, challenge)) },
        )
    }

    private class Completed<T>(
        val value: T,
    )

    /**
     * #1337 A.2: under the completing transaction, the System human is still active, its directory identity is ACTIVE at
     * the canonical email, and for a provider sign-in the binding is ACTIVE at the exact pinned revision.
     */
    private fun verifyLiveLoginIdentity(
        user: User,
        challenge: MfaChallenge,
    ): User {
        val live = if (userRepository == null) user else userRepository.findByIdForUpdate(user.id)
        if (live == null || !live.isHuman || !live.isActive) {
            throw SessionInvalidException("Account is no longer active for sign-in")
        }
        val dir = sharedLoginDirectory ?: return live
        if (!holdsLiveCredential(dir, live, challenge)) {
            throw SessionInvalidException("The login identity of this sign-in is no longer active")
        }
        return live
    }

    private fun holdsLiveCredential(
        dir: SharedLoginDirectoryPort,
        live: User,
        challenge: MfaChallenge,
    ): Boolean {
        val identity = dir.findSystemIdentityByAccount(live.id)
        val pin = challenge.bindingPin
        return when {
            identity?.state != DirectoryReservationState.ACTIVE || identity.normalizedEmail != live.email -> false
            challenge.loginMethod != LoginMethod.OIDC -> true
            else -> pin != null && pin.matches(dir.findBindingForSide(pin.id, LoginSide.SYSTEM), live.id)
        }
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
        assurance: SessionAssuranceClaims,
        now: Instant,
        sourceIp: String?,
        userAgent: String?,
        activeWorkspace: String?,
    ): CompletedSession {
        // First, so a sign-in that can no longer be recorded writes nothing: no notice, last login or success audit.
        val signIn = openSignIn(user, challenge, assurance, now)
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
                    AUTHENTICATOR_VERIFIED_DETAIL to (assurance.mfaEpoch != null),
                ),
        )
        val jwt =
            jwtService.issue(
                user = user,
                activeWorkspace = activeWorkspace,
                loginMethod = challenge.loginMethod,
                mfaAtEpochSeconds = assurance.mfaAt,
                mfaEpoch = assurance.mfaEpoch,
                primaryAtEpochSeconds = challenge.primaryAuthenticatedAt.epochSecond,
                providerId = challenge.providerPin?.id,
                providerRevision = challenge.providerPin?.revision,
                bindingId = challenge.bindingPin?.id,
                bindingRevision = challenge.bindingPin?.revision,
                expiresAtMillis = signIn.expiresAtMillis,
                ceremonyId = signIn.id,
                revocationEpoch = assurance.revocationEpoch,
            )
        // The waiting request continues under exactly the account the record and the cookie carry.
        val resumes = resumption.complete(challenge.id, SignInPin(user.id, signIn.id, assurance.mfaEpoch, assurance.revocationEpoch))
        return CompletedSession(
            jwt = jwt,
            activeWorkspace = activeWorkspace,
            returnTo = if (resumes) OauthPaths.AUTHORIZE else allowlistedReturnTo(challenge.returnTo),
        )
    }

    /**
     * Records the sign-in with what it proved (#1239). A sign-in that verified no authenticator holds the member's factor row,
     * so a reset or replacement in flight waits for it and then ends it, and is refused when one has committed since its
     * primary step read [SessionAssuranceClaims.revocationEpoch] (#1417 D7a): no record, no session.
     */
    private fun openSignIn(
        user: User,
        challenge: MfaChallenge,
        assurance: SessionAssuranceClaims,
        now: Instant,
    ): SessionSignIn {
        assurance.mfaEpoch?.let { return signIns.open(user.id, challenge.loginMethod, challenge.providerPin, it, now) }
        val revocationEpoch = requireNotNull(assurance.revocationEpoch) { "a session without MFA carries its revocation epoch" }
        val stored = repository.findAuthenticatorForShare(user.id)
        if (!MemberAuthenticator.unrevokedSince(stored?.epoch, stored?.resetAt != null, revocationEpoch)) {
            throw SessionInvalidException("The authenticator of this account was reset or replaced during the sign-in")
        }
        return signIns.openWithoutFactor(user.id, challenge.loginMethod, challenge.providerPin, revocationEpoch, now)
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

    /**
     * The sign-in of a session whose member just replaced their factor: the replaced factor's sign-ins are closed, so the
     * session continues under a new one at [factorEpoch] (#1239 §A.4).
     */
    fun signInAfterReplacement(
        user: User,
        loginMethod: LoginMethod,
        providerPin: ProviderPin?,
        factorEpoch: Int,
        now: Instant,
    ): SessionSignIn =
        requireNotNull(tx.execute { signIns.open(user.id, loginMethod, providerPin, factorEpoch, now) }) { "an opened sign-in is returned" }

    /**
     * Reissues the session after a verified code. [signIn] is the sign-in it stays under: a same-factor step-up passes the
     * one it already has, so neither the sign-in nor its absolute expiry changes (#1239).
     */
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
        bindingPin: LoginBindingPin? = null,
        signIn: SessionSignIn? = null,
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
                bindingId = bindingPin?.id,
                bindingRevision = bindingPin?.revision,
                expiresAtMillis = signIn?.expiresAtMillis,
                ceremonyId = signIn?.id,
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

        /** `auth.login.success` detail: whether an authenticator code was verified for the session (auth.md §10.1, #1417). */
        const val AUTHENTICATOR_VERIFIED_DETAIL = "authenticator_verified"
    }
}

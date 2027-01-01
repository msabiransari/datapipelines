package co.datapipelines.auth

import co.datapipelines.auth.oauth.FactorChangeOrigin
import co.datapipelines.auth.oauth.SignInResumption
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionStatus
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.util.UUID

/**
 * Core orchestration for management member MFA: pre-session primary transactions, forced password
 * change before MFA, single-use authorized enrollment, cross-replica TOTP verification, bound
 * step-up refresh, voluntary factor replacement, and super-admin / host assisted recovery
 * (#1237, dp-auth-spec §§3–8).
 *
 * All replay, attempt-count, epoch, and activation decisions execute transactionally against
 * primary PostgreSQL. Per-account / per-IP rate limiting runs through [AuthAdmissionLimiter]
 * (atomic Redis in production, fail closed with 503 on outage, 429 on exhaustion).
 */
@Suppress("LongParameterList", "TooManyFunctions", "LargeClass", "ReturnCount")
class MfaService(
    private val repository: MfaRepository,
    private val userRepository: UserRepository,
    private val authCache: AuthCache,
    private val localPasswordService: LocalPasswordService,
    private val secretHasher: SecretHasher,
    private val sealer: MfaSealer,
    private val loginCompletion: MfaLoginCompletion,
    private val admissionLimiter: AuthAdmissionLimiter,
    private val auditLogger: AuditLogger,
    private val authProperties: AuthProperties,
    transactionManager: PlatformTransactionManager,
    private val resetHooks: List<MfaFactorResetHook> = emptyList(),
    private val resumption: SignInResumption = SignInResumption.None,
    private val clock: () -> Instant = Instant::now,
) {
    private val tx = TransactionTemplate(transactionManager)

    data class PreSessionStarted(
        val rawToken: String,
        val purpose: MfaChallengePurpose,
        val redirectPath: String,
    ) {
        override fun toString(): String = "PreSessionStarted(purpose=$purpose, redirectPath=$redirectPath, token=[REDACTED])"
    }

    data class EnrollmentDisplay(
        val manualSecret: String,
        val otpauthUri: String,
        val qrDataUri: String?,
        val accountLabel: String,
    ) {
        override fun toString(): String = "EnrollmentDisplay(accountLabel=$accountLabel, secret=[REDACTED])"
    }

    data class RecoveryIssued(
        val memberId: UUID,
        val epoch: Int,
        val enrollmentToken: String,
        val expiresAt: Instant,
    ) {
        override fun toString(): String = "RecoveryIssued(memberId=$memberId, epoch=$epoch, token=[REDACTED])"
    }

    sealed interface PreSessionState {
        data class Active(
            val challenge: MfaChallenge,
            val user: User,
        ) : PreSessionState

        data object MissingOrExpired : PreSessionState

        data object UserInactive : PreSessionState

        data object PasswordChangeRequired : PreSessionState

        data object AlreadyEnrolled : PreSessionState

        data object NoActiveFactor : PreSessionState
    }

    /**
     * A primary sign-in that owes no further step because MFA is not required (#1417). Captured where the primary proof is
     * verified, so a factor reset that commits before [completePrimaryOnly] still ends the session it issues.
     */
    class PrimaryOnlyLogin internal constructor(
        internal val user: User,
        internal val challenge: MfaChallenge,
        internal val revocationEpoch: Int,
    )

    sealed interface PasswordStepResult {
        data class Rotated(
            val next: PreSessionStarted,
        ) : PasswordStepResult

        /** The password is changed and no authenticator step follows: finish with [completePrimaryOnly]. */
        data class PrimaryOnly(
            val login: PrimaryOnlyLogin,
        ) : PasswordStepResult

        data object MissingOrExpired : PasswordStepResult

        data object UserInactive : PasswordStepResult

        data class Error(
            val message: String,
            val accountLocked: Boolean = false,
        ) : PasswordStepResult
    }

    sealed interface EnrollStartResult {
        data class DisplayOnce(
            val display: EnrollmentDisplay,
        ) : EnrollStartResult

        data object MissingOrExpired : EnrollStartResult

        data object PasswordChangeRequired : EnrollStartResult

        data object AlreadyEnrolled : EnrollStartResult

        data class Rejected(
            val exhausted: Boolean,
        ) : EnrollStartResult
    }

    sealed interface VerifyResult {
        data class Verified(
            val session: MfaLoginCompletion.CompletedSession,
        ) : VerifyResult

        data object MissingOrExpired : VerifyResult

        data object UserInactive : VerifyResult

        data object PasswordChangeRequired : VerifyResult

        data class Rejected(
            val exhausted: Boolean,
        ) : VerifyResult
    }

    sealed interface ReplaceStartResult {
        data class DisplayOnce(
            val rawTxToken: String,
            val display: EnrollmentDisplay,
        ) : ReplaceStartResult {
            override fun toString(): String = "DisplayOnce(display=$display, txToken=[REDACTED])"
        }

        data object FreshPrimaryRequired : ReplaceStartResult

        data object NoActiveFactor : ReplaceStartResult

        data object AccountLocked : ReplaceStartResult

        data object InvalidCredentials : ReplaceStartResult
    }

    /**
     * Starts a bound pre-session after primary password or OIDC authentication succeeds.
     * Checks live `must_change_password` (for local password logins) before enrollment or challenge. [attemptLocator] is the
     * one this browser presented, if any: the application request it names waits for exactly this login (#1239 §A.1).
     */
    @Suppress("LongParameterList") // the verified primary login and what it continues
    fun beginPrimaryLogin(
        user: User,
        loginMethod: LoginMethod,
        provider: String,
        providerPin: ProviderPin? = null,
        bindingPin: LoginBindingPin? = null,
        attemptLocator: String? = null,
    ): PreSessionStarted {
        val now = clock()
        val liveUser = userRepository.findById(user.id) ?: error("User ${user.id} vanished after primary login")
        val purpose = nextLoginPurpose(liveUser, loginMethod)
        val challengeId = UUID.randomUUID()
        val started =
            createTransaction(
                id = challengeId,
                memberId = liveUser.id,
                purpose = purpose,
                loginMethod = loginMethod,
                provider = provider,
                primaryAuthenticatedAt = now,
                returnTo = MfaLoginCompletion.DASHBOARD_PATH,
                handoffId = null,
                now = now,
                providerPin = providerPin,
                bindingPin = bindingPin,
            )
        attemptLocator?.let { resumption.bind(it, challengeId) }
        return started
    }

    /**
     * The sign-in to finish without an authenticator step, or null when a step is still owed and [beginPrimaryLogin] must
     * start it: MFA is required, or this local password login owes a forced password change (#1417). [attemptLocator] is the
     * one this browser presented, as for [beginPrimaryLogin]: the application request it names waits for exactly this
     * sign-in, and resumes when [completePrimaryOnly] records it (#1239). It has no default, so no caller can drop it.
     */
    @Suppress("LongParameterList") // the verified primary login and what it continues
    fun primaryOnlyLogin(
        user: User,
        loginMethod: LoginMethod,
        provider: String,
        providerPin: ProviderPin? = null,
        bindingPin: LoginBindingPin? = null,
        attemptLocator: String?,
    ): PrimaryOnlyLogin? {
        if (repository.mode == ManagementMfaMode.REQUIRED) return null
        val liveUser = userRepository.findById(user.id) ?: error("User ${user.id} vanished after primary login")
        if (loginMethod == LoginMethod.PWD && liveUser.mustChangePassword) return null
        val now = clock()
        // Never stored and never presented: it only carries what the completion reads from a verified challenge.
        val primary =
            MfaChallenge(
                id = UUID.randomUUID(),
                memberId = liveUser.id,
                purpose = MfaChallengePurpose.LOGIN_CHALLENGE,
                loginMethod = loginMethod,
                provider = provider,
                primaryAuthenticatedAt = now,
                returnTo = MfaLoginCompletion.DASHBOARD_PATH,
                handoffId = null,
                enrollmentAuthId = null,
                pendingSecretSealed = null,
                pendingEncryptionKeyVersion = null,
                authorizedFactorEpoch = null,
                failedAttempts = 0,
                maxAttempts = MfaTokens.MAX_CHALLENGE_ATTEMPTS,
                expiresAt = now,
                consumedAt = now,
                createdAt = now,
                providerPin = providerPin,
                bindingPin = bindingPin,
            )
        attemptLocator?.let { resumption.bind(it, primary.id) }
        return primaryOnly(liveUser, primary)
    }

    /**
     * Completes [login] through the one sign-in completion, with no authenticator verified. Call it with no transaction
     * open: the completion resolves the workspace while holding no lock and no connection (#1293).
     */
    fun completePrimaryOnly(
        login: PrimaryOnlyLogin,
        sourceIp: String?,
        userAgent: String?,
    ): MfaLoginCompletion.CompletedSession =
        loginCompletion.completeLogin(
            user = login.user,
            challenge = login.challenge,
            factorEpoch = null,
            now = clock(),
            sourceIp = sourceIp,
            userAgent = userAgent,
            revocationEpoch = login.revocationEpoch,
        )

    /**
     * Starts a bound `STEP_UP` challenge for an already-authenticated session (staged for #1241
     * consent handoff or explicit assurance refresh).
     */
    fun beginStepUpChallenge(
        principal: AuthenticatedPrincipal,
        requestedReturnTo: String?,
        handoffId: UUID? = null,
    ): PreSessionStarted {
        val now = clock()
        val returnTo = loginCompletion.allowlistedReturnTo(requestedReturnTo)
        val primaryAt = principal.primaryAtEpochSeconds?.let(Instant::ofEpochSecond) ?: now
        return createTransaction(
            id = UUID.randomUUID(),
            memberId = principal.userId,
            purpose = MfaChallengePurpose.STEP_UP,
            loginMethod = principal.loginMethod ?: LoginMethod.PWD,
            provider = "step_up",
            primaryAuthenticatedAt = primaryAt,
            returnTo = returnTo,
            handoffId = handoffId,
            now = now,
            providerPin = principal.providerPin,
            bindingPin = principal.bindingPin,
            ceremonyId = principal.ceremonyId,
        )
    }

    /** Loads and validates an open pre-session transaction for GET rendering (read-only; writes nothing, #1237 r9 D6a). */
    fun inspectPreSession(
        rawTxToken: String?,
        expectedPurpose: MfaChallengePurpose,
        authenticatedUserId: UUID? = null,
        ceremonyId: UUID? = null,
    ): PreSessionState {
        val challenge = loadOpenChallenge(rawTxToken) ?: return PreSessionState.MissingOrExpired
        if (!purposeMatches(challenge, expectedPurpose, Verifier(authenticatedUserId, ceremonyId))) return PreSessionState.MissingOrExpired
        val user = userRepository.findById(challenge.memberId) ?: return PreSessionState.MissingOrExpired
        if (!user.isHuman || !user.isActive) return PreSessionState.UserInactive
        if (requiresPasswordFirst(challenge, user) && expectedPurpose != MfaChallengePurpose.LOGIN_PASSWORD) {
            return PreSessionState.PasswordChangeRequired
        }
        return checkFactorAlignment(challenge, user, expectedPurpose)
    }

    /**
     * Handles `POST /auth/mfa/password`: locks the open `LOGIN_PASSWORD` transaction, runs
     * `LocalPasswordService.changeOwn`, consumes the challenge, and inserts the successor in ONE
     * PostgreSQL transaction (#1237 r9 D4). Never issues `dp_session`; where MFA is not required the successor is
     * [PasswordStepResult.PrimaryOnly] instead of a pre-session (#1417). Failure outcomes (wrong
     * current password, policy, locked) commit so the failure counter and audit row persist.
     * Expiry is evaluated using the clock after acquiring the challenge row lock.
     */
    fun changePasswordPreSession(
        rawTxToken: String?,
        currentPassword: String,
        newPassword: String,
        confirmPassword: String,
    ): PasswordStepResult {
        if (rawTxToken.isNullOrBlank()) return PasswordStepResult.MissingOrExpired
        val txDigest = MfaTokens.sha256Hex(rawTxToken)
        var memberIdToInvalidate: UUID? = null
        val outcome =
            tx.execute { status ->
                val challenge = repository.findChallengeForUpdate(txDigest) ?: return@execute PasswordStepResult.MissingOrExpired
                val now = clock()
                if (!isOpen(challenge, now) || challenge.purpose != MfaChallengePurpose.LOGIN_PASSWORD) {
                    return@execute PasswordStepResult.MissingOrExpired
                }
                val user = userRepository.findById(challenge.memberId) ?: return@execute PasswordStepResult.MissingOrExpired
                if (!user.isHuman || !user.isActive) return@execute PasswordStepResult.UserInactive
                if (newPassword != confirmPassword) return@execute PasswordStepResult.Error("The new passwords do not match.")
                memberIdToInvalidate = user.id
                executePasswordChangeTx(challenge, user, currentPassword, newPassword, now, status)
            }
        val invalidateId = memberIdToInvalidate
        val attempted =
            outcome is PasswordStepResult.Rotated || outcome is PasswordStepResult.PrimaryOnly || outcome is PasswordStepResult.Error
        if (invalidateId != null && attempted) {
            authCache.invalidateUser(invalidateId)
        }
        return outcome
    }

    @Suppress("LongParameterList")
    private fun executePasswordChangeTx(
        challenge: MfaChallenge,
        user: User,
        currentPassword: String,
        newPassword: String,
        now: Instant,
        status: TransactionStatus,
    ): PasswordStepResult =
        when (val change = localPasswordService.changeOwn(user.id, currentPassword, newPassword)) {
            is LocalPasswordService.ChangeResult.Success -> {
                val consumed = repository.consumeChallenge(challenge.id, now)
                val freshUser = if (consumed) userRepository.findById(challenge.memberId) else null
                if (freshUser == null) {
                    status.setRollbackOnly()
                    PasswordStepResult.MissingOrExpired
                } else {
                    stepAfterPasswordChange(freshUser, challenge, now)
                }
            }

            is LocalPasswordService.ChangeResult.WrongCurrentPassword -> {
                PasswordStepResult.Error("The current password is incorrect.")
            }

            is LocalPasswordService.ChangeResult.PolicyViolation -> {
                PasswordStepResult.Error(change.reason)
            }

            is LocalPasswordService.ChangeResult.NoLocalAccount -> {
                PasswordStepResult.Error("This account has no local password.")
            }

            is LocalPasswordService.ChangeResult.AccountLocked -> {
                PasswordStepResult.Error(
                    "Too many failed attempts — this account is temporarily locked. Try again later.",
                    accountLocked = true,
                )
            }
        }

    /** Asked of this application's own mode at this moment, never of the pre-session, which another instance may have opened. */
    private fun stepAfterPasswordChange(
        user: User,
        challenge: MfaChallenge,
        now: Instant,
    ): PasswordStepResult {
        val nextPurpose = nextLoginPurpose(user, challenge.loginMethod)
        if (nextPurpose != MfaChallengePurpose.LOGIN_PASSWORD && repository.mode == ManagementMfaMode.NOT_REQUIRED) {
            return PasswordStepResult.PrimaryOnly(primaryOnly(user, challenge))
        }
        val nextId = UUID.randomUUID()
        val next =
            createTransaction(
                id = nextId,
                memberId = user.id,
                purpose = nextPurpose,
                loginMethod = challenge.loginMethod,
                provider = challenge.provider,
                primaryAuthenticatedAt = challenge.primaryAuthenticatedAt,
                returnTo = challenge.returnTo,
                handoffId = challenge.handoffId,
                now = now,
                providerPin = challenge.providerPin,
                bindingPin = challenge.bindingPin,
            )
        resumption.move(challenge.id, nextId)
        return PasswordStepResult.Rotated(next)
    }

    private fun primaryOnly(
        user: User,
        challenge: MfaChallenge,
    ) = PrimaryOnlyLogin(user, challenge, MemberAuthenticator.revocationEpoch(repository.findAuthenticator(user.id)))

    /**
     * `POST /auth/mfa/enroll` (`stage=start`): consumes a single-use 15-minute enrollment
     * authorization, generates and seals a fresh 160-bit seed bound to the pre-session, and
     * returns the one-time QR/URI/manual display bundle.
     */
    fun startEnrollment(
        rawTxToken: String?,
        rawAuthToken: String,
        clientIp: String?,
    ): EnrollStartResult {
        val peek = loadOpenChallenge(rawTxToken)
        enforceRateLimit(peek?.memberId, clientIp)
        if (peek == null || peek.purpose != MfaChallengePurpose.LOGIN_ENROLL) return EnrollStartResult.MissingOrExpired
        val txDigest = MfaTokens.sha256Hex(rawTxToken!!)
        val authDigest = MfaTokens.sha256Hex(rawAuthToken.trim())
        val now = clock()
        return tx.execute {
            startEnrollmentTx(txDigest, authDigest, now)
        }
    }

    /**
     * `POST /auth/mfa/enroll` (`stage=verify`): verifies the first TOTP code against the sealed
     * pending seed, atomically consumes the challenge, activates the factor with `last_accepted_step`,
     * and runs deferred login completion.
     */
    fun verifyEnrollment(
        rawTxToken: String?,
        submittedCode: String,
        clientIp: String?,
        sourceIp: String?,
        userAgent: String?,
    ): VerifyResult {
        val peek = loadOpenChallenge(rawTxToken)
        enforceRateLimit(peek?.memberId, clientIp)
        if (peek == null || peek.purpose != MfaChallengePurpose.LOGIN_ENROLL) return VerifyResult.MissingOrExpired
        val txDigest = MfaTokens.sha256Hex(rawTxToken!!)
        val now = clock()
        val activation =
            tx.execute {
                verifyEnrollmentTx(txDigest, submittedCode, now)
            }
        return finishActivation(activation, now, sourceIp, userAgent)
    }

    /**
     * `POST /auth/mfa/challenge`: verifies TOTP for `LOGIN_CHALLENGE` or bound `STEP_UP`,
     * atomically advancing `last_accepted_step` and consuming the challenge across replicas.
     */
    fun verifyChallenge(
        rawTxToken: String?,
        submittedCode: String,
        authenticatedPrincipal: AuthenticatedPrincipal?,
        clientIp: String?,
        sourceIp: String?,
        userAgent: String?,
    ): VerifyResult {
        val peek = loadOpenChallenge(rawTxToken)
        enforceRateLimit(peek?.memberId ?: authenticatedPrincipal?.userId, clientIp)
        if (peek == null) return VerifyResult.MissingOrExpired
        if (!isChallengeVerifiableBy(peek, Verifier.of(authenticatedPrincipal))) return VerifyResult.MissingOrExpired
        val txDigest = MfaTokens.sha256Hex(rawTxToken!!)
        val now = clock()
        val outcome =
            tx.execute {
                verifyChallengeTx(txDigest, submittedCode, Verifier.of(authenticatedPrincipal), now)
            }
        return finishChallenge(outcome, authenticatedPrincipal, now, sourceIp, userAgent)
    }

    /**
     * Whether the replacement form asks for the current password (#1237 r9 D9a): strictly follows
     * how the session authenticated (`LoginMethod.PWD`), agreeing with
     * [verifyFreshPrimaryForReplace].
     */
    fun replacementRequiresPassword(principal: AuthenticatedPrincipal): Boolean = principal.loginMethod == LoginMethod.PWD

    /**
     * `POST /auth/mfa/replace` (`stage=start`): verifies fresh primary proof plus a valid TOTP
     * code from the current active factor (advancing its monotonic step!), then creates a bound
     * `REPLACE` transaction carrying a fresh sealed pending seed.
     */
    fun startReplacement(
        principal: AuthenticatedPrincipal,
        currentCode: String,
        currentPassword: String?,
        clientIp: String?,
    ): ReplaceStartResult {
        enforceRateLimit(principal.userId, clientIp)
        val now = clock()
        val user = userRepository.findById(principal.userId) ?: return ReplaceStartResult.InvalidCredentials
        val primaryCheck = verifyFreshPrimaryForReplace(principal, user, currentPassword, now)
        if (primaryCheck != null) return primaryCheck

        val newSeed = TotpEngine.generateBase32Seed()
        val sealedNew = sealer.seal(user.id, newSeed)
        val rawTxToken = MfaTokens.generateOpaqueToken()
        val txDigest = MfaTokens.sha256Hex(rawTxToken)
        val failure =
            tx.execute {
                startReplacementTx(principal, user, currentCode, sealedNew, txDigest, now)
            }
        if (failure != null) return failure
        val uri = TotpEngine.otpauthUri(user.email, newSeed)
        val label = BidiSanitizer.sanitize("${user.displayName} (${user.email})")
        return ReplaceStartResult.DisplayOnce(
            rawTxToken = rawTxToken,
            display = EnrollmentDisplay(newSeed, uri, MfaQrCode.toSvgDataUri(uri), label),
        )
    }

    /**
     * `POST /auth/mfa/replace` (`stage=verify`): verifies the first code of the replacement
     * authenticator, atomically updates the active factor (recording `last_accepted_step` and
     * incrementing `epoch`), consumes the `REPLACE` transaction, and rotates `dp_session`.
     */
    fun verifyReplacement(
        principal: AuthenticatedPrincipal,
        rawTxToken: String?,
        submittedCode: String,
        clientIp: String?,
    ): VerifyResult {
        enforceRateLimit(principal.userId, clientIp)
        if (rawTxToken.isNullOrBlank()) return VerifyResult.MissingOrExpired
        val txDigest = MfaTokens.sha256Hex(rawTxToken)
        val now = clock()
        val outcome =
            tx.execute {
                verifyReplacementTx(principal, txDigest, submittedCode, now)
            }
        return when (outcome) {
            is ReplaceVerifyTxOutcome.Replaced -> {
                val primaryAt = principal.primaryAtEpochSeconds?.let(Instant::ofEpochSecond) ?: now
                val loginMethod = principal.loginMethod ?: LoginMethod.PWD
                val session =
                    loginCompletion.rotateAssuredSession(
                        user = outcome.user,
                        activeWorkspace = principal.workspace?.name ?: principal.workspaceName,
                        loginMethod = loginMethod,
                        factorEpoch = outcome.newEpoch,
                        primaryAuthenticatedAt = primaryAt,
                        now = now,
                        returnTo = MfaLoginCompletion.DASHBOARD_PATH,
                        providerPin = principal.providerPin,
                        bindingPin = principal.bindingPin,
                        signIn = outcome.signIn,
                    )
                VerifyResult.Verified(session)
            }

            ReplaceVerifyTxOutcome.MissingOrExpired -> {
                VerifyResult.MissingOrExpired
            }

            ReplaceVerifyTxOutcome.UserInactive -> {
                VerifyResult.UserInactive
            }

            is ReplaceVerifyTxOutcome.Rejected -> {
                VerifyResult.Rejected(outcome.exhausted)
            }
        }
    }

    /**
     * Assisted recovery (`POST /api/v1/auth/mfa/members/{id}/recovery` or host CLI
     * `dp-admin mfa-bootstrap`): atomically deactivates the factor, increments `epoch`,
     * invalidates open challenges and prior enrollment authorizations, runs [resetHooks],
     * issues one 15-minute single-use enrollment authorization, and audits `auth.factor.reset`.
     *
     * Returns `null` if [targetMemberId] does not exist or is not a `human` row.
     */
    fun recoverMember(
        targetMemberId: UUID,
        actorUserId: UUID?,
        issuedVia: String,
    ): RecoveryIssued? {
        val now = clock()
        val rawToken = MfaTokens.generateOpaqueToken()
        val digest = MfaTokens.sha256Hex(rawToken)
        val expiresAt = now.plusSeconds(MfaTokens.ENROLLMENT_AUTH_TTL_SECONDS)
        val epoch =
            tx.execute {
                val target = userRepository.findById(targetMemberId)
                if (target == null || !target.isHuman) return@execute null
                MfaFactorReset.executeInTransaction(
                    repository = repository,
                    auditLogger = auditLogger,
                    resetHooks = resetHooks,
                    targetMemberId = targetMemberId,
                    actorUserId = actorUserId,
                    issuedVia = issuedVia,
                    tokenDigest = digest,
                    now = now,
                    expiresAt = expiresAt,
                )
            } ?: return null
        authCache.invalidateUser(targetMemberId)
        return RecoveryIssued(
            memberId = targetMemberId,
            epoch = epoch,
            enrollmentToken = rawToken,
            expiresAt = expiresAt,
        )
    }

    /** Consumes the current pre-session transaction (if open) and clears any pending seed. */
    fun cancelPreSession(rawTxToken: String?) {
        if (rawTxToken.isNullOrBlank()) return
        val digest = MfaTokens.sha256Hex(rawTxToken)
        val now = clock()
        tx.execute {
            val existing = repository.findChallengeForUpdate(digest) ?: return@execute
            if (existing.consumedAt == null) {
                repository.consumeChallenge(existing.id, now)
            }
        }
    }

    /**
     * Consumes the session member's open `REPLACE` transaction (if present), wiping its pending
     * seed while leaving the active authenticator, its epoch, and the session untouched (#1237 r9 D6b).
     */
    fun cancelReplacement(
        memberId: UUID,
        rawTxToken: String?,
    ) {
        if (rawTxToken.isNullOrBlank()) return
        val digest = MfaTokens.sha256Hex(rawTxToken)
        val now = clock()
        tx.execute {
            val existing = repository.findChallengeForUpdate(digest) ?: return@execute
            val ownedOpenReplace =
                existing.consumedAt == null &&
                    existing.purpose == MfaChallengePurpose.REPLACE &&
                    existing.memberId == memberId
            if (ownedOpenReplace) {
                repository.consumeChallenge(existing.id, now)
            }
        }
    }

    /** Bounded operator maintenance rewrap of active sealed seeds under the current key version. */
    fun rewrapActiveFactors(batchLimit: Int = MfaSealer.DEFAULT_REWRAP_BATCH): MfaSealer.RewrapSummary =
        sealer.rewrapBatch(repository, tx, batchLimit, clock)

    // ------------------------------------------------------------------ private helpers

    private fun nextLoginPurpose(
        user: User,
        loginMethod: LoginMethod,
    ): MfaChallengePurpose {
        if (loginMethod == LoginMethod.PWD && user.mustChangePassword) {
            return MfaChallengePurpose.LOGIN_PASSWORD
        }
        val factor = repository.findAuthenticator(user.id)
        return if (factor?.status == MfaFactorStatus.ACTIVE) {
            MfaChallengePurpose.LOGIN_CHALLENGE
        } else {
            MfaChallengePurpose.LOGIN_ENROLL
        }
    }

    @Suppress("LongParameterList")
    private fun createTransaction(
        id: UUID,
        memberId: UUID,
        purpose: MfaChallengePurpose,
        loginMethod: LoginMethod,
        provider: String,
        primaryAuthenticatedAt: Instant,
        returnTo: String,
        handoffId: UUID?,
        now: Instant,
        providerPin: ProviderPin? = null,
        bindingPin: LoginBindingPin? = null,
        ceremonyId: UUID? = null,
    ): PreSessionStarted {
        val rawToken = MfaTokens.generateOpaqueToken()
        val digest = MfaTokens.sha256Hex(rawToken)
        repository.insertChallenge(
            id = id,
            tokenDigest = digest,
            memberId = memberId,
            purpose = purpose,
            loginMethod = loginMethod,
            provider = provider,
            primaryAuthenticatedAt = primaryAuthenticatedAt,
            returnTo = returnTo,
            handoffId = handoffId,
            pendingSecretSealed = null,
            pendingEncryptionKeyVersion = null,
            authorizedFactorEpoch = null,
            maxAttempts = MfaTokens.MAX_CHALLENGE_ATTEMPTS,
            createdAt = now,
            expiresAt = now.plusSeconds(MfaTokens.CHALLENGE_TTL_SECONDS),
            providerPin = providerPin,
            bindingPin = bindingPin,
            ceremonyId = ceremonyId,
        )
        return PreSessionStarted(rawToken, purpose, pathFor(purpose))
    }

    private fun pathFor(purpose: MfaChallengePurpose): String =
        when (purpose) {
            MfaChallengePurpose.LOGIN_PASSWORD -> PASSWORD_PATH
            MfaChallengePurpose.LOGIN_CHALLENGE, MfaChallengePurpose.STEP_UP -> CHALLENGE_PATH
            MfaChallengePurpose.LOGIN_ENROLL -> ENROLL_PATH
            MfaChallengePurpose.REPLACE -> REPLACE_PATH
        }

    private fun loadOpenChallenge(rawTxToken: String?): MfaChallenge? {
        if (rawTxToken.isNullOrBlank()) return null
        val challenge = repository.findChallengeByDigest(MfaTokens.sha256Hex(rawTxToken)) ?: return null
        return if (isOpen(challenge, clock())) challenge else null
    }

    private fun isOpen(
        challenge: MfaChallenge,
        now: Instant,
    ): Boolean =
        challenge.consumedAt == null &&
            challenge.expiresAt.isAfter(now) &&
            challenge.failedAttempts < challenge.maxAttempts

    /** Who answers a challenge: the signed-in member and the sign-in their cookie names, both null before sign-in. */
    private data class Verifier(
        val userId: UUID?,
        val ceremonyId: UUID?,
    ) {
        companion object {
            fun of(principal: AuthenticatedPrincipal?) = Verifier(principal?.userId, principal?.ceremonyId)
        }
    }

    private fun purposeMatches(
        challenge: MfaChallenge,
        expected: MfaChallengePurpose,
        verifier: Verifier,
    ): Boolean =
        when (expected) {
            MfaChallengePurpose.LOGIN_CHALLENGE -> isChallengeVerifiableBy(challenge, verifier)
            else -> challenge.purpose == expected
        }

    /** A step-up belongs to the one sign-in that started it (#1239): another sign-in of the same member cannot answer it. */
    private fun isChallengeVerifiableBy(
        challenge: MfaChallenge,
        verifier: Verifier,
    ): Boolean =
        when (challenge.purpose) {
            MfaChallengePurpose.LOGIN_CHALLENGE -> true
            MfaChallengePurpose.STEP_UP -> verifier.userId == challenge.memberId && verifier.ceremonyId == challenge.ceremonyId
            else -> false
        }

    private fun requiresPasswordFirst(
        challenge: MfaChallenge,
        user: User,
    ): Boolean = challenge.loginMethod == LoginMethod.PWD && user.mustChangePassword

    private fun checkFactorAlignment(
        challenge: MfaChallenge,
        user: User,
        expectedPurpose: MfaChallengePurpose,
    ): PreSessionState {
        val factor = repository.findAuthenticator(user.id)
        val hasActive = factor?.status == MfaFactorStatus.ACTIVE
        return when (expectedPurpose) {
            MfaChallengePurpose.LOGIN_ENROLL -> {
                if (hasActive) PreSessionState.AlreadyEnrolled else PreSessionState.Active(challenge, user)
            }

            MfaChallengePurpose.LOGIN_CHALLENGE -> {
                if (hasActive) PreSessionState.Active(challenge, user) else PreSessionState.NoActiveFactor
            }

            else -> {
                PreSessionState.Active(challenge, user)
            }
        }
    }

    private fun startEnrollmentTx(
        txDigest: String,
        authDigest: String,
        now: Instant,
    ): EnrollStartResult {
        // Lock order (C6): challenge row, then the authenticator row, then the enrollment authorization.
        val challenge = repository.findChallengeForUpdate(txDigest) ?: return EnrollStartResult.MissingOrExpired
        if (!isOpen(challenge, now) || challenge.purpose != MfaChallengePurpose.LOGIN_ENROLL) {
            return EnrollStartResult.MissingOrExpired
        }
        val user = userRepository.findById(challenge.memberId) ?: return EnrollStartResult.MissingOrExpired
        if (!user.isHuman || !user.isActive) return EnrollStartResult.MissingOrExpired
        if (requiresPasswordFirst(challenge, user)) {
            repository.consumeChallenge(challenge.id, now)
            return EnrollStartResult.PasswordChangeRequired
        }
        if (repository.findAuthenticatorForUpdate(user.id)?.status == MfaFactorStatus.ACTIVE) {
            repository.consumeChallenge(challenge.id, now)
            return EnrollStartResult.AlreadyEnrolled
        }
        val consumedAuth = repository.consumeEnrollmentAuthorization(user.id, authDigest, now)
        if (consumedAuth == null) {
            val attempts = repository.incrementChallengeFailures(challenge.id)
            return EnrollStartResult.Rejected(exhausted = attempts >= challenge.maxAttempts)
        }
        val rawSeed = TotpEngine.generateBase32Seed()
        val sealed = sealer.seal(user.id, rawSeed)
        val bound =
            repository.bindPendingEnrollmentSeed(
                challengeId = challenge.id,
                enrollmentAuthId = consumedAuth.id,
                pendingSecretSealed = sealed.ciphertext,
                pendingEncryptionKeyVersion = sealed.keyVersion,
                newExpiresAt = now.plusSeconds(MfaTokens.CHALLENGE_TTL_SECONDS),
            )
        if (!bound) return EnrollStartResult.MissingOrExpired
        // Audit the consume of the enrollment authorization in the same transaction as the consume
        // and the bind (#1237 r8 D10): `stage` and `via` only — never a token, digest, seed or URI.
        auditLogger.log(
            event = MfaAuditEvents.FACTOR_ENROLLED,
            userId = user.id,
            details = mapOf("stage" to "start", "via" to consumedAuth.issuedVia),
        )
        val uri = TotpEngine.otpauthUri(user.email, rawSeed)
        val label = BidiSanitizer.sanitize("${user.displayName} (${user.email})")
        return EnrollStartResult.DisplayOnce(
            EnrollmentDisplay(rawSeed, uri, MfaQrCode.toSvgDataUri(uri), label),
        )
    }

    private sealed interface EnrollmentTxOutcome {
        data class Activated(
            val user: User,
            val challenge: MfaChallenge,
            val epoch: Int,
        ) : EnrollmentTxOutcome

        data object MissingOrExpired : EnrollmentTxOutcome

        data object UserInactive : EnrollmentTxOutcome

        data object PasswordChangeRequired : EnrollmentTxOutcome

        data class Rejected(
            val exhausted: Boolean,
        ) : EnrollmentTxOutcome
    }

    private fun verifyEnrollmentTx(
        txDigest: String,
        submittedCode: String,
        now: Instant,
    ): EnrollmentTxOutcome {
        // Lock order (C6): challenge row, then the authenticator row (the activating upsert).
        val challenge = repository.findChallengeForUpdate(txDigest) ?: return EnrollmentTxOutcome.MissingOrExpired
        if (!isOpen(challenge, now) || challenge.purpose != MfaChallengePurpose.LOGIN_ENROLL) {
            return EnrollmentTxOutcome.MissingOrExpired
        }
        val user = userRepository.findById(challenge.memberId) ?: return EnrollmentTxOutcome.MissingOrExpired
        if (!user.isHuman || !user.isActive) return EnrollmentTxOutcome.UserInactive
        if (requiresPasswordFirst(challenge, user)) {
            repository.consumeChallenge(challenge.id, now)
            return EnrollmentTxOutcome.PasswordChangeRequired
        }
        val pendingSealed = challenge.pendingSecretSealed ?: return EnrollmentTxOutcome.MissingOrExpired
        val pendingVersion = challenge.pendingEncryptionKeyVersion ?: return EnrollmentTxOutcome.MissingOrExpired
        val seed = sealer.open(user.id, pendingSealed, pendingVersion)
        val step = TotpEngine.verify(seed, submittedCode, now, lastAcceptedStep = null)
        if (step == null) {
            val attempts = repository.incrementChallengeFailures(challenge.id)
            return EnrollmentTxOutcome.Rejected(exhausted = attempts >= challenge.maxAttempts)
        }
        val epoch =
            repository.activateNewAuthenticator(user.id, pendingSealed, pendingVersion, step, now)
                ?: return EnrollmentTxOutcome.MissingOrExpired
        if (!repository.consumeChallenge(challenge.id, now)) return EnrollmentTxOutcome.MissingOrExpired
        auditLogger.log(
            event = MfaAuditEvents.FACTOR_ENROLLED,
            userId = user.id,
            details = mapOf("stage" to "verified", "reason" to "initial", "epoch" to epoch),
        )
        return EnrollmentTxOutcome.Activated(user, challenge, epoch)
    }

    private fun finishActivation(
        outcome: EnrollmentTxOutcome,
        now: Instant,
        sourceIp: String?,
        userAgent: String?,
    ): VerifyResult =
        when (outcome) {
            is EnrollmentTxOutcome.Activated -> {
                val session = loginCompletion.completeLogin(outcome.user, outcome.challenge, outcome.epoch, now, sourceIp, userAgent)
                VerifyResult.Verified(session)
            }

            EnrollmentTxOutcome.MissingOrExpired -> {
                VerifyResult.MissingOrExpired
            }

            EnrollmentTxOutcome.UserInactive -> {
                VerifyResult.UserInactive
            }

            EnrollmentTxOutcome.PasswordChangeRequired -> {
                VerifyResult.PasswordChangeRequired
            }

            is EnrollmentTxOutcome.Rejected -> {
                VerifyResult.Rejected(outcome.exhausted)
            }
        }

    private sealed interface ChallengeTxOutcome {
        data class Accepted(
            val user: User,
            val challenge: MfaChallenge,
            val epoch: Int,
        ) : ChallengeTxOutcome

        data object MissingOrExpired : ChallengeTxOutcome

        data object UserInactive : ChallengeTxOutcome

        data object PasswordChangeRequired : ChallengeTxOutcome

        data class Rejected(
            val exhausted: Boolean,
        ) : ChallengeTxOutcome
    }

    private fun verifyChallengeTx(
        txDigest: String,
        submittedCode: String,
        verifier: Verifier,
        now: Instant,
    ): ChallengeTxOutcome {
        // Lock order (C6): challenge row, then the authenticator row (activeFactorOrNull's FOR UPDATE).
        val challenge = repository.findChallengeForUpdate(txDigest) ?: return ChallengeTxOutcome.MissingOrExpired
        if (!isOpen(challenge, now) || !isChallengeVerifiableBy(challenge, verifier)) {
            return ChallengeTxOutcome.MissingOrExpired
        }
        val user = userRepository.findById(challenge.memberId) ?: return ChallengeTxOutcome.MissingOrExpired
        if (!user.isHuman || !user.isActive) return ChallengeTxOutcome.UserInactive
        if (requiresPasswordFirst(challenge, user)) {
            repository.consumeChallenge(challenge.id, now)
            return ChallengeTxOutcome.PasswordChangeRequired
        }
        val factor = activeFactorOrNull(user.id) ?: return ChallengeTxOutcome.MissingOrExpired
        if (!holdsLiveSignIn(challenge, factor.epoch)) return ChallengeTxOutcome.MissingOrExpired
        val seed = sealer.open(user.id, factor.secretSealed!!, factor.encryptionKeyVersion!!)
        val step = TotpEngine.verify(seed, submittedCode, now, lastAcceptedStep = factor.lastAcceptedStep)
        if (step == null || !repository.advanceAcceptedStep(user.id, step, now)) {
            val attempts = repository.incrementChallengeFailures(challenge.id)
            return ChallengeTxOutcome.Rejected(exhausted = attempts >= challenge.maxAttempts)
        }
        if (!repository.consumeChallenge(challenge.id, now)) return ChallengeTxOutcome.MissingOrExpired
        auditLogger.log(
            event = MfaAuditEvents.FACTOR_VERIFIED,
            userId = user.id,
            details = mapOf("purpose" to challenge.purpose.wire),
        )
        return ChallengeTxOutcome.Accepted(user, challenge, factor.epoch)
    }

    /**
     * A bound step-up needs its sign-in live under the locked authenticator, recorded at that factor's epoch; an unbound or
     * login challenge names none. A sign-in that verified no authenticator is not one this step-up continues (#1241's).
     */
    private fun holdsLiveSignIn(
        challenge: MfaChallenge,
        factorEpoch: Int,
    ): Boolean {
        val ceremonyId = challenge.ceremonyId ?: return true
        return repository.readLiveSessionAuthority(challenge.memberId, ceremonyId, factorEpoch, revocationEpoch = null)?.holdsSignIn == true
    }

    private fun activeFactorOrNull(userId: UUID): MemberAuthenticator? {
        val factor = repository.findAuthenticatorForUpdate(userId) ?: return null
        val active = factor.status == MfaFactorStatus.ACTIVE && factor.secretSealed != null && factor.encryptionKeyVersion != null
        return if (active) factor else null
    }

    private fun finishChallenge(
        outcome: ChallengeTxOutcome,
        authenticatedPrincipal: AuthenticatedPrincipal?,
        now: Instant,
        sourceIp: String?,
        userAgent: String?,
    ): VerifyResult =
        when (outcome) {
            is ChallengeTxOutcome.Accepted -> {
                val session =
                    if (outcome.challenge.purpose == MfaChallengePurpose.STEP_UP) {
                        loginCompletion.rotateAssuredSession(
                            user = outcome.user,
                            activeWorkspace = authenticatedPrincipal?.workspace?.name ?: authenticatedPrincipal?.workspaceName,
                            loginMethod = authenticatedPrincipal?.loginMethod ?: outcome.challenge.loginMethod,
                            factorEpoch = outcome.epoch,
                            primaryAuthenticatedAt = outcome.challenge.primaryAuthenticatedAt,
                            now = now,
                            returnTo = outcome.challenge.returnTo,
                            providerPin = authenticatedPrincipal?.providerPin ?: outcome.challenge.providerPin,
                            bindingPin = authenticatedPrincipal?.bindingPin ?: outcome.challenge.bindingPin,
                            signIn = SessionSignIn.of(authenticatedPrincipal),
                        )
                    } else {
                        loginCompletion.completeLogin(outcome.user, outcome.challenge, outcome.epoch, now, sourceIp, userAgent)
                    }
                VerifyResult.Verified(session)
            }

            ChallengeTxOutcome.MissingOrExpired -> {
                VerifyResult.MissingOrExpired
            }

            ChallengeTxOutcome.UserInactive -> {
                VerifyResult.UserInactive
            }

            ChallengeTxOutcome.PasswordChangeRequired -> {
                VerifyResult.PasswordChangeRequired
            }

            is ChallengeTxOutcome.Rejected -> {
                VerifyResult.Rejected(outcome.exhausted)
            }
        }

    private fun verifyFreshPrimaryForReplace(
        principal: AuthenticatedPrincipal,
        user: User,
        currentPassword: String?,
        now: Instant,
    ): ReplaceStartResult? =
        when (principal.loginMethod) {
            LoginMethod.PWD -> verifyLocalPasswordForReplace(user, currentPassword, now)
            LoginMethod.OIDC -> verifyProviderFreshnessForReplace(principal, now)
            null -> ReplaceStartResult.FreshPrimaryRequired
        }

    private fun verifyLocalPasswordForReplace(
        user: User,
        currentPassword: String?,
        now: Instant,
    ): ReplaceStartResult? {
        val credential = if (user.hasLocalPassword) userRepository.findLocalCredential(user.email) else null
        if (credential == null || currentPassword.isNullOrEmpty()) return ReplaceStartResult.FreshPrimaryRequired
        val lockedUntil = credential.lockedUntil
        if (lockedUntil != null && lockedUntil.isAfter(now)) return ReplaceStartResult.AccountLocked
        if (!secretHasher.verify(credential.passwordHash, currentPassword)) {
            userRepository.recordLocalLoginFailure(
                user.id,
                authProperties.local.lockout.maxFailures,
                authProperties.local.lockout.durationMinutes,
            )
            authCache.invalidateUser(user.id)
            return ReplaceStartResult.InvalidCredentials
        }
        return null
    }

    private fun verifyProviderFreshnessForReplace(
        principal: AuthenticatedPrincipal,
        now: Instant,
    ): ReplaceStartResult? {
        val primaryAt = principal.primaryAtEpochSeconds ?: return ReplaceStartResult.FreshPrimaryRequired
        val ageSeconds = now.epochSecond - primaryAt
        return if (ageSeconds in 0..MfaTokens.FRESH_PRIMARY_WINDOW_SECONDS) {
            null
        } else {
            ReplaceStartResult.FreshPrimaryRequired
        }
    }

    private fun startReplacementTx(
        principal: AuthenticatedPrincipal,
        user: User,
        currentCode: String,
        sealedNew: MfaSealer.SealedSeed,
        txDigest: String,
        now: Instant,
    ): ReplaceStartResult? {
        // Lock order (C6): the authenticator row only; the REPLACE challenge is a new row no other
        // transaction can hold, so the challenge-then-authenticator order is not inverted here.
        val factor = repository.findAuthenticatorForUpdate(user.id) ?: return ReplaceStartResult.NoActiveFactor
        if (factor.status != MfaFactorStatus.ACTIVE || factor.secretSealed == null || factor.encryptionKeyVersion == null) {
            return ReplaceStartResult.NoActiveFactor
        }
        val oldSeed = sealer.open(user.id, factor.secretSealed, factor.encryptionKeyVersion)
        val step = TotpEngine.verify(oldSeed, currentCode, now, lastAcceptedStep = factor.lastAcceptedStep)
        if (step == null || !repository.advanceAcceptedStep(user.id, step, now)) {
            return ReplaceStartResult.InvalidCredentials
        }
        repository.insertChallenge(
            id = UUID.randomUUID(),
            tokenDigest = txDigest,
            memberId = user.id,
            purpose = MfaChallengePurpose.REPLACE,
            loginMethod = principal.loginMethod ?: LoginMethod.PWD,
            provider = "replace",
            primaryAuthenticatedAt = principal.primaryAtEpochSeconds?.let(Instant::ofEpochSecond) ?: now,
            returnTo = MfaLoginCompletion.DASHBOARD_PATH,
            handoffId = null,
            pendingSecretSealed = sealedNew.ciphertext,
            pendingEncryptionKeyVersion = sealedNew.keyVersion,
            authorizedFactorEpoch = factor.epoch,
            maxAttempts = MfaTokens.MAX_CHALLENGE_ATTEMPTS,
            createdAt = now,
            expiresAt = now.plusSeconds(MfaTokens.CHALLENGE_TTL_SECONDS),
        )
        auditLogger.log(
            event = MfaAuditEvents.FACTOR_VERIFIED,
            userId = user.id,
            details = mapOf("purpose" to "replace_start"),
        )
        return null
    }

    private sealed interface ReplaceVerifyTxOutcome {
        data class Replaced(
            val user: User,
            val newEpoch: Int,
            val signIn: SessionSignIn?,
        ) : ReplaceVerifyTxOutcome

        data object MissingOrExpired : ReplaceVerifyTxOutcome

        data object UserInactive : ReplaceVerifyTxOutcome

        data class Rejected(
            val exhausted: Boolean,
        ) : ReplaceVerifyTxOutcome
    }

    private fun verifyReplacementTx(
        principal: AuthenticatedPrincipal,
        txDigest: String,
        submittedCode: String,
        now: Instant,
    ): ReplaceVerifyTxOutcome {
        val memberId = principal.userId
        // Lock order (C6): challenge row, then the authenticator row (the replacing update).
        val challenge = repository.findChallengeForUpdate(txDigest) ?: return ReplaceVerifyTxOutcome.MissingOrExpired
        if (!isOpen(challenge, now) || challenge.purpose != MfaChallengePurpose.REPLACE || challenge.memberId != memberId) {
            return ReplaceVerifyTxOutcome.MissingOrExpired
        }
        val user = userRepository.findById(memberId) ?: return ReplaceVerifyTxOutcome.MissingOrExpired
        if (!user.isHuman || !user.isActive) return ReplaceVerifyTxOutcome.UserInactive
        val pendingSealed = challenge.pendingSecretSealed ?: return ReplaceVerifyTxOutcome.MissingOrExpired
        val pendingVersion = challenge.pendingEncryptionKeyVersion ?: return ReplaceVerifyTxOutcome.MissingOrExpired
        val newSeed = sealer.open(memberId, pendingSealed, pendingVersion)
        val step = TotpEngine.verify(newSeed, submittedCode, now, lastAcceptedStep = null)
        if (step == null) {
            val attempts = repository.incrementChallengeFailures(challenge.id)
            return ReplaceVerifyTxOutcome.Rejected(exhausted = attempts >= challenge.maxAttempts)
        }
        val newEpoch =
            challenge.authorizedFactorEpoch?.let {
                repository.replaceActiveAuthenticator(memberId, it, pendingSealed, pendingVersion, step, now)
            }
        if (newEpoch == null) {
            repository.consumeChallenge(challenge.id, now)
            return ReplaceVerifyTxOutcome.MissingOrExpired
        }
        if (!repository.consumeChallenge(challenge.id, now)) return ReplaceVerifyTxOutcome.MissingOrExpired
        return replaced(principal, user, newEpoch, now)
    }

    private fun replaced(
        principal: AuthenticatedPrincipal,
        user: User,
        newEpoch: Int,
        now: Instant,
    ): ReplaceVerifyTxOutcome {
        auditLogger.log(
            event = MfaAuditEvents.FACTOR_ENROLLED,
            userId = user.id,
            details = mapOf("stage" to "verified", "reason" to "replacement", "epoch" to newEpoch),
        )
        // #1239: the replaced epoch's sign-ins end with the epoch change itself, and this session gets a new one under it.
        resetHooks.forEach { it.onFactorReset(user.id, newEpoch, FactorChangeOrigin.MEMBER) }
        val method = principal.loginMethod ?: LoginMethod.PWD
        val signIn = loginCompletion.signInAfterReplacement(user, method, principal.providerPin, newEpoch, now)
        return ReplaceVerifyTxOutcome.Replaced(user, newEpoch, signIn)
    }

    private fun enforceRateLimit(
        memberId: UUID?,
        clientIp: String?,
    ) {
        val key =
            if (memberId != null) {
                "account:$memberId"
            } else {
                "ip:${clientIp?.takeIf { it.isNotBlank() } ?: "unknown"}"
            }
        val limit = authProperties.oauth.mfaPerAccount
        when (val decision = admissionLimiter.tryAcquire(AuthAdmissionLimiter.MFA_BUCKET, key, limit)) {
            is AuthAdmissionLimiter.Decision.Allowed -> Unit
            is AuthAdmissionLimiter.Decision.Exhausted -> throw AuthRateLimitedException(decision.retryAfterSeconds, limit)
            is AuthAdmissionLimiter.Decision.Unavailable -> throw AuthorizationUnavailableException()
        }
    }

    companion object {
        const val PASSWORD_PATH = "/auth/mfa/password"
        const val CHALLENGE_PATH = "/auth/mfa/challenge"
        const val ENROLL_PATH = "/auth/mfa/enroll"
        const val CANCEL_PATH = "/auth/mfa/cancel"
        const val REPLACE_PATH = "/auth/mfa/replace"
        const val ISSUED_VIA_ADMIN_RECOVERY = "admin_recovery"
        const val ISSUED_VIA_HOST_BOOTSTRAP = "host_bootstrap"
    }
}

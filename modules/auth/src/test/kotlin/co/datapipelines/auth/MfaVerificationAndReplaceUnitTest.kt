package co.datapipelines.auth

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.SimpleTransactionStatus
import java.time.Instant
import java.util.UUID

/**
 * Unit tests for [MfaService] replacement password proof, challenge completion/refusal,
 * enrollment refusal, and admission-limit enforcement (#1237 r11 D2 groups D, E, F).
 */
class MfaVerificationAndReplaceUnitTest {
    private val now = Instant.parse("2026-12-12T12:00:00Z")
    private val userId = UUID.randomUUID()
    private val seed = TotpEngine.generateBase32Seed()
    private val sealer = MfaSealer(TestMfaSupport.sealer)

    @Test
    fun `startReplacement password proof rejects missing credential, empty password and locked account without verifying hash`() {
        val h = harness()
        val member = user(hasLocalPassword = true)
        val pwdSession = principal(LoginMethod.PWD)
        val validCode = TotpEngine.codeAt(seed, TotpEngine.stepFor(now))
        every { h.userRepo.findById(userId) } returns member

        every { h.userRepo.findLocalCredential(member.email) } returns null
        h.service.startReplacement(pwdSession, validCode, "secret-pw", null) shouldBe
            MfaService.ReplaceStartResult.FreshPrimaryRequired

        val unlocked = LocalCredential(userId, "hash-placeholder", failedLoginCount = 0, lockedUntil = null)
        every { h.userRepo.findLocalCredential(member.email) } returns unlocked
        h.service.startReplacement(pwdSession, validCode, "", null) shouldBe
            MfaService.ReplaceStartResult.FreshPrimaryRequired
        h.service.startReplacement(pwdSession, validCode, null, null) shouldBe
            MfaService.ReplaceStartResult.FreshPrimaryRequired

        val locked = LocalCredential(userId, "hash-placeholder", failedLoginCount = 5, lockedUntil = now.plusSeconds(120))
        every { h.userRepo.findLocalCredential(member.email) } returns locked
        h.service.startReplacement(pwdSession, validCode, "secret-pw", null) shouldBe
            MfaService.ReplaceStartResult.AccountLocked

        verify(exactly = 0) { h.secretHasher.verify(any(), any()) }
        verify(exactly = 0) { h.userRepo.recordLocalLoginFailure(any(), any(), any()) }
    }

    @Test
    fun `startReplacement password proof records configured lockout failure and invalidates cache on wrong password`() {
        val props =
            AuthProperties(
                local = AuthProperties.Local(lockout = AuthProperties.Lockout(maxFailures = 7, durationMinutes = 20L)),
            )
        val h = harness(authProperties = props)
        val member = user(hasLocalPassword = true)
        val reloaded = member.copy(displayName = "Reloaded")
        val pwdSession = principal(LoginMethod.PWD)
        val credential = LocalCredential(userId, "hash-placeholder", failedLoginCount = 1, lockedUntil = null)
        val validCode = TotpEngine.codeAt(seed, TotpEngine.stepFor(now))

        h.authCache.user(userId) { member } shouldBe member
        every { h.userRepo.findById(userId) } returns member
        every { h.userRepo.findLocalCredential(member.email) } returns credential
        every { h.secretHasher.verify(credential.passwordHash, "wrong-pw") } returns false

        h.service.startReplacement(pwdSession, validCode, "wrong-pw", null) shouldBe
            MfaService.ReplaceStartResult.InvalidCredentials

        verify(exactly = 1) { h.userRepo.recordLocalLoginFailure(userId, 7, 20L) }
        h.authCache.user(userId) { reloaded } shouldBe reloaded
    }

    @Test
    fun `startReplacement password proof proceeds to DisplayOnce without recording failure on right password`() {
        val h = harness()
        val member = user(hasLocalPassword = true)
        val pwdSession = principal(LoginMethod.PWD)
        val credential = LocalCredential(userId, "hash-placeholder", failedLoginCount = 0, lockedUntil = null)
        val validCode = TotpEngine.codeAt(seed, TotpEngine.stepFor(now))
        stubActiveFactor(h.repo, epoch = 2)
        every { h.userRepo.findById(userId) } returns member
        every { h.userRepo.findLocalCredential(member.email) } returns credential
        every { h.secretHasher.verify(credential.passwordHash, "right-pw") } returns true

        h.service
            .startReplacement(pwdSession, validCode, "right-pw", null)
            .shouldBeInstanceOf<MfaService.ReplaceStartResult.DisplayOnce>()

        verify(exactly = 0) { h.userRepo.recordLocalLoginFailure(any(), any(), any()) }
        verify(exactly = 1) {
            h.repo.insertChallenge(
                id = any(),
                tokenDigest = any(),
                memberId = userId,
                purpose = MfaChallengePurpose.REPLACE,
                loginMethod = any(),
                provider = any(),
                primaryAuthenticatedAt = any(),
                returnTo = any(),
                handoffId = any(),
                pendingSecretSealed = any(),
                pendingEncryptionKeyVersion = any(),
                authorizedFactorEpoch = any(),
                maxAttempts = any(),
                createdAt = any(),
                expiresAt = any(),
            )
        }
    }

    @Test
    fun `verifyChallenge rotates assured session for accepted STEP_UP without calling completeLogin`() {
        val h = harness()
        val member = user()
        val primaryAt = now.minusSeconds(90)
        val stepUpChallenge =
            challenge(
                purpose = MfaChallengePurpose.STEP_UP,
                loginMethod = LoginMethod.OIDC,
                primaryAuthenticatedAt = primaryAt,
                returnTo = "/auth/oauth/consent",
            )
        val principal = principal(LoginMethod.OIDC, workspaceName = "ws-alpha")
        val rotated = MfaLoginCompletion.CompletedSession("jwt-stepup", "ws-alpha", "/auth/oauth/consent")
        val validCode = TotpEngine.codeAt(seed, TotpEngine.stepFor(now))

        stubActiveFactor(h.repo, epoch = 4)
        every { h.repo.findChallengeByDigest(any()) } returns stepUpChallenge
        every { h.repo.findChallengeForUpdate(any()) } returns stepUpChallenge
        every { h.repo.consumeChallenge(stepUpChallenge.id, now) } returns true
        every { h.userRepo.findById(userId) } returns member
        every {
            h.loginCompletion.rotateAssuredSession(
                user = member,
                activeWorkspace = "ws-alpha",
                loginMethod = LoginMethod.OIDC,
                factorEpoch = 4,
                primaryAuthenticatedAt = primaryAt,
                now = now,
                returnTo = "/auth/oauth/consent",
            )
        } returns rotated

        val result = h.service.verifyChallenge("tx-stepup", validCode, principal, "127.0.0.1", "127.0.0.1", "ua")
        result shouldBe MfaService.VerifyResult.Verified(rotated)

        verify(exactly = 1) {
            h.loginCompletion.rotateAssuredSession(member, "ws-alpha", LoginMethod.OIDC, 4, primaryAt, now, "/auth/oauth/consent")
        }
        verify(exactly = 0) { h.loginCompletion.completeLogin(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `verifyChallenge calls completeLogin for accepted LOGIN_CHALLENGE without rotating session`() {
        val h = harness()
        val member = user()
        val loginChallenge = challenge(purpose = MfaChallengePurpose.LOGIN_CHALLENGE)
        val completed = MfaLoginCompletion.CompletedSession("jwt-login", "demo", MfaLoginCompletion.DASHBOARD_PATH)
        val validCode = TotpEngine.codeAt(seed, TotpEngine.stepFor(now))

        stubActiveFactor(h.repo, epoch = 3)
        every { h.repo.findChallengeByDigest(any()) } returns loginChallenge
        every { h.repo.findChallengeForUpdate(any()) } returns loginChallenge
        every { h.repo.consumeChallenge(loginChallenge.id, now) } returns true
        every { h.userRepo.findById(userId) } returns member
        every { h.loginCompletion.completeLogin(member, loginChallenge, 3, now, "203.0.113.5", "ua-1") } returns completed

        val result = h.service.verifyChallenge("tx-login", validCode, null, "203.0.113.5", "203.0.113.5", "ua-1")
        result shouldBe MfaService.VerifyResult.Verified(completed)

        verify(exactly = 1) { h.loginCompletion.completeLogin(member, loginChallenge, 3, now, "203.0.113.5", "ua-1") }
        verify(exactly = 0) { h.loginCompletion.rotateAssuredSession(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `verifyChallenge maps MissingOrExpired, UserInactive, PasswordChangeRequired and Rejected refusals`() {
        val h = harness()
        val openChallenge = challenge(purpose = MfaChallengePurpose.LOGIN_CHALLENGE)
        val validCode = TotpEngine.codeAt(seed, TotpEngine.stepFor(now))
        val wrongCode = wrongCodeFor(validCode)

        every { h.repo.findChallengeByDigest(any()) } returns openChallenge
        every { h.repo.findChallengeForUpdate(any()) } returns openChallenge.copy(consumedAt = now.minusSeconds(1))
        h.service.verifyChallenge("tx", validCode, null, null, null, null) shouldBe MfaService.VerifyResult.MissingOrExpired

        every { h.repo.findChallengeForUpdate(any()) } returns openChallenge
        every { h.userRepo.findById(userId) } returns user(isActive = false)
        h.service.verifyChallenge("tx", validCode, null, null, null, null) shouldBe MfaService.VerifyResult.UserInactive

        every { h.userRepo.findById(userId) } returns user(mustChangePassword = true)
        h.service.verifyChallenge("tx", validCode, null, null, null, null) shouldBe MfaService.VerifyResult.PasswordChangeRequired
        verify(exactly = 1) { h.repo.consumeChallenge(openChallenge.id, now) }

        stubActiveFactor(h.repo, epoch = 1)
        every { h.userRepo.findById(userId) } returns user()
        every { h.repo.incrementChallengeFailures(openChallenge.id) } returnsMany listOf(1, MfaTokens.MAX_CHALLENGE_ATTEMPTS)
        h.service.verifyChallenge("tx", wrongCode, null, null, null, null) shouldBe MfaService.VerifyResult.Rejected(exhausted = false)
        h.service.verifyChallenge("tx", wrongCode, null, null, null, null) shouldBe MfaService.VerifyResult.Rejected(exhausted = true)

        verify(exactly = 0) { h.loginCompletion.completeLogin(any(), any(), any(), any(), any(), any()) }
        verify(exactly = 0) { h.loginCompletion.rotateAssuredSession(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `verifyEnrollment maps MissingOrExpired, UserInactive, PasswordChangeRequired and Rejected without completing login`() {
        val h = harness()
        val sealedPending = sealer.seal(userId, seed)
        val enrollChallenge =
            challenge(
                purpose = MfaChallengePurpose.LOGIN_ENROLL,
                pendingSecretSealed = sealedPending.ciphertext,
                pendingEncryptionKeyVersion = sealedPending.keyVersion,
            )
        val validCode = TotpEngine.codeAt(seed, TotpEngine.stepFor(now))
        val wrongCode = wrongCodeFor(validCode)

        every { h.repo.findChallengeByDigest(any()) } returns enrollChallenge
        every { h.repo.findChallengeForUpdate(any()) } returns enrollChallenge.copy(consumedAt = now.minusSeconds(1))
        h.service.verifyEnrollment("tx", validCode, null, null, null) shouldBe MfaService.VerifyResult.MissingOrExpired

        every { h.repo.findChallengeForUpdate(any()) } returns enrollChallenge
        every { h.userRepo.findById(userId) } returns user(isActive = false)
        h.service.verifyEnrollment("tx", validCode, null, null, null) shouldBe MfaService.VerifyResult.UserInactive

        every { h.userRepo.findById(userId) } returns user(mustChangePassword = true)
        h.service.verifyEnrollment("tx", validCode, null, null, null) shouldBe MfaService.VerifyResult.PasswordChangeRequired
        verify(exactly = 1) { h.repo.consumeChallenge(enrollChallenge.id, now) }

        every { h.userRepo.findById(userId) } returns user()
        every { h.repo.incrementChallengeFailures(enrollChallenge.id) } returnsMany listOf(2, MfaTokens.MAX_CHALLENGE_ATTEMPTS)
        h.service.verifyEnrollment("tx", wrongCode, null, null, null) shouldBe MfaService.VerifyResult.Rejected(exhausted = false)
        h.service.verifyEnrollment("tx", wrongCode, null, null, null) shouldBe MfaService.VerifyResult.Rejected(exhausted = true)

        verify(exactly = 0) { h.loginCompletion.completeLogin(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `admission limiter Exhausted and Unavailable decisions throw rate-limit and unavailable exceptions`() {
        val exhaustedHarness =
            harness(admissionLimiter = AuthAdmissionLimiter { _, _, _ -> AuthAdmissionLimiter.Decision.Exhausted(42L) })
        val rateLimited =
            shouldThrow<AuthRateLimitedException> {
                exhaustedHarness.service.verifyChallenge(null, "000000", null, "198.51.100.7", null, null)
            }
        rateLimited.retryAfterSeconds shouldBe 42L

        val unavailableHarness = harness(admissionLimiter = AuthAdmissionLimiter.UNAVAILABLE)
        shouldThrow<AuthorizationUnavailableException> {
            unavailableHarness.service.verifyEnrollment(null, "000000", "198.51.100.7", null, null)
        }
    }

    private data class Harness(
        val repo: MfaRepository,
        val userRepo: UserRepository,
        val authCache: AuthCache,
        val secretHasher: SecretHasher,
        val loginCompletion: MfaLoginCompletion,
        val service: MfaService,
    )

    private fun harness(
        authProperties: AuthProperties = AuthProperties(),
        admissionLimiter: AuthAdmissionLimiter = TestMfaSupport.permissiveLimiter,
    ): Harness {
        val repo = mockk<MfaRepository>(relaxed = true)
        val userRepo = mockk<UserRepository>(relaxed = true)
        val authCache = AuthCache(authProperties)
        val secretHasher = mockk<SecretHasher>(relaxed = true)
        val loginCompletion = mockk<MfaLoginCompletion>(relaxed = true)
        val txManager = mockk<PlatformTransactionManager>(relaxed = true)
        every { txManager.getTransaction(any()) } returns SimpleTransactionStatus()
        val service =
            MfaService(
                repository = repo,
                userRepository = userRepo,
                authCache = authCache,
                localPasswordService = mockk(relaxed = true),
                secretHasher = secretHasher,
                sealer = sealer,
                loginCompletion = loginCompletion,
                admissionLimiter = admissionLimiter,
                auditLogger = mockk(relaxed = true),
                authProperties = authProperties,
                transactionManager = txManager,
                clock = { now },
            )
        return Harness(repo, userRepo, authCache, secretHasher, loginCompletion, service)
    }

    private fun stubActiveFactor(
        repo: MfaRepository,
        epoch: Int,
    ) {
        val sealed = sealer.seal(userId, seed)
        val factor =
            MemberAuthenticator(
                memberId = userId,
                status = MfaFactorStatus.ACTIVE,
                epoch = epoch,
                secretSealed = sealed.ciphertext,
                encryptionKeyVersion = sealed.keyVersion,
                lastAcceptedStep = TotpEngine.stepFor(now) - 2L,
                enrolledAt = now.minusSeconds(3600),
                resetAt = null,
                createdAt = now.minusSeconds(3600),
                updatedAt = now.minusSeconds(3600),
            )
        every { repo.findAuthenticatorForUpdate(userId) } returns factor
        every { repo.advanceAcceptedStep(userId, any(), any()) } returns true
    }

    private fun user(
        isActive: Boolean = true,
        hasLocalPassword: Boolean = true,
        mustChangePassword: Boolean = false,
    ): User =
        User(
            id = userId,
            email = "member@example.test",
            displayName = "Member",
            provider = "local",
            providerSubject = "sub-1",
            isActive = isActive,
            isAdmin = false,
            createdAt = now.minusSeconds(3600),
            updatedAt = now.minusSeconds(3600),
            hasLocalPassword = hasLocalPassword,
            mustChangePassword = mustChangePassword,
        )

    private fun principal(
        loginMethod: LoginMethod?,
        workspaceName: String? = null,
    ): AuthenticatedPrincipal =
        AuthenticatedPrincipal(
            userId = userId,
            email = "member@example.test",
            displayName = "Member",
            authMethod = AuthMethod.OIDC,
            workspaceName = workspaceName,
            loginMethod = loginMethod,
            primaryAtEpochSeconds = now.epochSecond,
        )

    @Suppress("LongParameterList")
    private fun challenge(
        purpose: MfaChallengePurpose,
        loginMethod: LoginMethod = LoginMethod.PWD,
        primaryAuthenticatedAt: Instant = now.minusSeconds(30),
        returnTo: String = MfaLoginCompletion.DASHBOARD_PATH,
        pendingSecretSealed: ByteArray? = null,
        pendingEncryptionKeyVersion: Int? = null,
    ): MfaChallenge =
        MfaChallenge(
            id = UUID.randomUUID(),
            memberId = userId,
            purpose = purpose,
            loginMethod = loginMethod,
            provider = if (purpose == MfaChallengePurpose.STEP_UP) "step_up" else "local",
            primaryAuthenticatedAt = primaryAuthenticatedAt,
            returnTo = returnTo,
            handoffId = null,
            enrollmentAuthId = null,
            pendingSecretSealed = pendingSecretSealed,
            pendingEncryptionKeyVersion = pendingEncryptionKeyVersion,
            authorizedFactorEpoch = null,
            failedAttempts = 0,
            maxAttempts = MfaTokens.MAX_CHALLENGE_ATTEMPTS,
            expiresAt = now.plusSeconds(300),
            consumedAt = null,
            createdAt = now.minusSeconds(30),
        )

    private fun wrongCodeFor(validCode: String): String = if (validCode == "000000") "999999" else "000000"
}

package co.datapipelines.auth

import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.SimpleTransactionStatus
import java.time.Instant
import java.util.UUID

/**
 * Unit tests for [MfaService.inspectPreSession], [MfaService.beginStepUpChallenge],
 * [MfaService.cancelReplacement], [MfaTokens.clearedTransactionCookie], and
 * [AuthAdmissionLimiter.UNAVAILABLE] (#1237 r11 D2 groups A, B, C, G, H).
 */
class MfaPreSessionAndStepUpUnitTest {
    private val now = Instant.parse("2026-12-12T12:00:00Z")
    private val userId = UUID.randomUUID()
    private val otherUserId = UUID.randomUUID()

    @Test
    fun `inspectPreSession returns MissingOrExpired for missing, closed, mismatched or unbound transactions without writing`() {
        val h = harness()
        every { h.repo.findChallengeByDigest(any()) } returns null

        h.service.inspectPreSession(null, MfaChallengePurpose.LOGIN_CHALLENGE) shouldBe MfaService.PreSessionState.MissingOrExpired
        h.service.inspectPreSession("   ", MfaChallengePurpose.LOGIN_CHALLENGE) shouldBe MfaService.PreSessionState.MissingOrExpired
        h.service.inspectPreSession("unknown-tok", MfaChallengePurpose.LOGIN_CHALLENGE) shouldBe
            MfaService.PreSessionState.MissingOrExpired

        val expired = challenge(MfaChallengePurpose.LOGIN_CHALLENGE, expiresAt = now)
        val consumed = challenge(MfaChallengePurpose.LOGIN_CHALLENGE, consumedAt = now.minusSeconds(1))
        val exhausted = challenge(MfaChallengePurpose.LOGIN_CHALLENGE, failedAttempts = MfaTokens.MAX_CHALLENGE_ATTEMPTS)
        val enroll = challenge(MfaChallengePurpose.LOGIN_ENROLL)
        val stepUp = challenge(MfaChallengePurpose.STEP_UP)

        listOf(expired, consumed, exhausted, enroll).forEach { row ->
            every { h.repo.findChallengeByDigest(any()) } returns row
            h.service.inspectPreSession("tok", MfaChallengePurpose.LOGIN_CHALLENGE) shouldBe
                MfaService.PreSessionState.MissingOrExpired
        }

        every { h.repo.findChallengeByDigest(any()) } returns stepUp
        h.service.inspectPreSession("tok", MfaChallengePurpose.LOGIN_CHALLENGE, authenticatedUserId = null) shouldBe
            MfaService.PreSessionState.MissingOrExpired
        h.service.inspectPreSession("tok", MfaChallengePurpose.LOGIN_CHALLENGE, authenticatedUserId = otherUserId) shouldBe
            MfaService.PreSessionState.MissingOrExpired

        every { h.repo.findChallengeByDigest(any()) } returns challenge(MfaChallengePurpose.LOGIN_CHALLENGE)
        every { h.userRepo.findById(userId) } returns null
        h.service.inspectPreSession("tok", MfaChallengePurpose.LOGIN_CHALLENGE) shouldBe MfaService.PreSessionState.MissingOrExpired

        verifyReadOnly(h.repo)
    }

    @Test
    fun `inspectPreSession enforces user status and password-change requirement without writing`() {
        val h = harness()
        val enrollChallenge = challenge(MfaChallengePurpose.LOGIN_ENROLL)
        val passwordChallenge = challenge(MfaChallengePurpose.LOGIN_PASSWORD)

        every { h.repo.findChallengeByDigest(any()) } returns enrollChallenge
        every { h.userRepo.findById(userId) } returns user(isActive = false)
        h.service.inspectPreSession("tok", MfaChallengePurpose.LOGIN_ENROLL) shouldBe MfaService.PreSessionState.UserInactive

        every { h.userRepo.findById(userId) } returns user(kind = UserKind.SERVICE)
        h.service.inspectPreSession("tok", MfaChallengePurpose.LOGIN_ENROLL) shouldBe MfaService.PreSessionState.UserInactive

        val mustChangeUser = user(mustChangePassword = true)
        every { h.userRepo.findById(userId) } returns mustChangeUser
        h.service.inspectPreSession("tok", MfaChallengePurpose.LOGIN_ENROLL) shouldBe
            MfaService.PreSessionState.PasswordChangeRequired

        every { h.repo.findChallengeByDigest(any()) } returns passwordChallenge
        val activePassword =
            h.service
                .inspectPreSession("tok", MfaChallengePurpose.LOGIN_PASSWORD)
                .shouldBeInstanceOf<MfaService.PreSessionState.Active>()
        activePassword.challenge shouldBe passwordChallenge
        activePassword.user shouldBe mustChangeUser

        verifyReadOnly(h.repo)
    }

    @Test
    fun `inspectPreSession aligns active factor state for enroll, challenge and bound step-up without writing`() {
        val h = harness()
        val member = user()
        val activeFactor = activeFactor()
        val enrollChallenge = challenge(MfaChallengePurpose.LOGIN_ENROLL)
        val loginChallenge = challenge(MfaChallengePurpose.LOGIN_CHALLENGE)
        val stepUpChallenge = challenge(MfaChallengePurpose.STEP_UP)
        every { h.userRepo.findById(userId) } returns member

        every { h.repo.findChallengeByDigest(any()) } returns enrollChallenge
        every { h.repo.findAuthenticator(userId) } returns activeFactor
        h.service.inspectPreSession("tok", MfaChallengePurpose.LOGIN_ENROLL) shouldBe MfaService.PreSessionState.AlreadyEnrolled

        every { h.repo.findAuthenticator(userId) } returns null
        h.service
            .inspectPreSession("tok", MfaChallengePurpose.LOGIN_ENROLL)
            .shouldBeInstanceOf<MfaService.PreSessionState.Active>()
            .challenge shouldBe enrollChallenge

        every { h.repo.findChallengeByDigest(any()) } returns loginChallenge
        h.service.inspectPreSession("tok", MfaChallengePurpose.LOGIN_CHALLENGE) shouldBe MfaService.PreSessionState.NoActiveFactor

        every { h.repo.findAuthenticator(userId) } returns activeFactor
        h.service
            .inspectPreSession("tok", MfaChallengePurpose.LOGIN_CHALLENGE)
            .shouldBeInstanceOf<MfaService.PreSessionState.Active>()
            .challenge shouldBe loginChallenge

        every { h.repo.findChallengeByDigest(any()) } returns stepUpChallenge
        val activeStepUp =
            h.service
                .inspectPreSession("tok", MfaChallengePurpose.LOGIN_CHALLENGE, authenticatedUserId = userId)
                .shouldBeInstanceOf<MfaService.PreSessionState.Active>()
        activeStepUp.challenge shouldBe stepUpChallenge
        activeStepUp.user shouldBe member

        verifyReadOnly(h.repo)
    }

    @Test
    fun `beginStepUpChallenge stores allowlisted return path, primary_at, login method, handoff and token digest`() {
        val h = harness()
        val handoffId = UUID.randomUUID()
        val primaryAt = now.minusSeconds(120)
        val digestSlot = slot<String>()
        val returnToSlot = slot<String>()
        val primaryAtSlot = slot<Instant>()
        val loginMethodSlot = slot<LoginMethod>()
        val expiresAtSlot = slot<Instant>()
        every { h.loginCompletion.allowlistedReturnTo("https://evil.example/steal") } returns MfaLoginCompletion.DASHBOARD_PATH
        every {
            h.repo.insertChallenge(
                id = any(),
                tokenDigest = capture(digestSlot),
                memberId = userId,
                purpose = MfaChallengePurpose.STEP_UP,
                loginMethod = capture(loginMethodSlot),
                provider = "step_up",
                primaryAuthenticatedAt = capture(primaryAtSlot),
                returnTo = capture(returnToSlot),
                handoffId = handoffId,
                pendingSecretSealed = null,
                pendingEncryptionKeyVersion = null,
                authorizedFactorEpoch = null,
                maxAttempts = MfaTokens.MAX_CHALLENGE_ATTEMPTS,
                createdAt = now,
                expiresAt = capture(expiresAtSlot),
            )
        } returns Unit

        val principal =
            AuthenticatedPrincipal(
                userId = userId,
                email = "member@example.test",
                displayName = "Member",
                authMethod = AuthMethod.OIDC,
                loginMethod = LoginMethod.OIDC,
                primaryAtEpochSeconds = primaryAt.epochSecond,
            )
        val started = h.service.beginStepUpChallenge(principal, "https://evil.example/steal", handoffId)

        started.purpose shouldBe MfaChallengePurpose.STEP_UP
        started.redirectPath shouldBe MfaService.CHALLENGE_PATH
        returnToSlot.captured shouldBe MfaLoginCompletion.DASHBOARD_PATH
        primaryAtSlot.captured shouldBe primaryAt
        loginMethodSlot.captured shouldBe LoginMethod.OIDC
        expiresAtSlot.captured shouldBe now.plusSeconds(MfaTokens.CHALLENGE_TTL_SECONDS)
        (digestSlot.captured == MfaTokens.sha256Hex(started.rawToken)) shouldBe true
        (digestSlot.captured != started.rawToken) shouldBe true
    }

    @Test
    fun `beginStepUpChallenge defaults missing primary_at to now and missing loginMethod to PWD`() {
        val h = harness()
        val primaryAtSlot = slot<Instant>()
        val loginMethodSlot = slot<LoginMethod>()
        every { h.loginCompletion.allowlistedReturnTo(null) } returns MfaLoginCompletion.DASHBOARD_PATH
        every {
            h.repo.insertChallenge(
                id = any(),
                tokenDigest = any(),
                memberId = userId,
                purpose = MfaChallengePurpose.STEP_UP,
                loginMethod = capture(loginMethodSlot),
                provider = "step_up",
                primaryAuthenticatedAt = capture(primaryAtSlot),
                returnTo = MfaLoginCompletion.DASHBOARD_PATH,
                handoffId = null,
                pendingSecretSealed = null,
                pendingEncryptionKeyVersion = null,
                authorizedFactorEpoch = null,
                maxAttempts = MfaTokens.MAX_CHALLENGE_ATTEMPTS,
                createdAt = now,
                expiresAt = now.plusSeconds(MfaTokens.CHALLENGE_TTL_SECONDS),
            )
        } returns Unit

        val minimalPrincipal =
            AuthenticatedPrincipal(
                userId = userId,
                email = "member@example.test",
                displayName = "Member",
                authMethod = AuthMethod.OIDC,
                loginMethod = null,
                primaryAtEpochSeconds = null,
            )
        val started = h.service.beginStepUpChallenge(minimalPrincipal, null)

        started.redirectPath shouldBe MfaService.CHALLENGE_PATH
        primaryAtSlot.captured shouldBe now
        loginMethodSlot.captured shouldBe LoginMethod.PWD
    }

    @Test
    fun `cancelReplacement skips transaction on blank token and only consumes the member's open REPLACE row`() {
        val h = harness()
        h.service.cancelReplacement(userId, null)
        h.service.cancelReplacement(userId, "   ")
        verify(exactly = 0) { h.txManager.getTransaction(any()) }
        verify(exactly = 0) { h.repo.findChallengeForUpdate(any()) }
        verify(exactly = 0) { h.repo.consumeChallenge(any(), any()) }

        val ownOpenReplace = challenge(MfaChallengePurpose.REPLACE, memberId = userId)
        every { h.repo.findChallengeForUpdate(MfaTokens.sha256Hex("own-replace")) } returns ownOpenReplace
        h.service.cancelReplacement(userId, "own-replace")
        verify(exactly = 1) { h.repo.consumeChallenge(ownOpenReplace.id, now) }
    }

    @Test
    fun `cancelReplacement ignores other members, already consumed, other purposes and unknown tokens`() {
        val h = harness()
        val otherMembersReplace = challenge(MfaChallengePurpose.REPLACE, memberId = otherUserId)
        val alreadyConsumedReplace = challenge(MfaChallengePurpose.REPLACE, memberId = userId, consumedAt = now.minusSeconds(5))
        val loginChallenge = challenge(MfaChallengePurpose.LOGIN_CHALLENGE, memberId = userId)

        every { h.repo.findChallengeForUpdate(MfaTokens.sha256Hex("other")) } returns otherMembersReplace
        every { h.repo.findChallengeForUpdate(MfaTokens.sha256Hex("consumed")) } returns alreadyConsumedReplace
        every { h.repo.findChallengeForUpdate(MfaTokens.sha256Hex("login")) } returns loginChallenge
        every { h.repo.findChallengeForUpdate(MfaTokens.sha256Hex("missing")) } returns null

        listOf("other", "consumed", "login", "missing").forEach { token ->
            h.service.cancelReplacement(userId, token)
        }
        verify(exactly = 0) { h.repo.consumeChallenge(any(), any()) }
    }

    @Test
    fun `clearedTransactionCookie sets empty value, Max-Age 0, HttpOnly, SameSite=Lax, path and Secure from properties`() {
        val secureCookie = MfaTokens.clearedTransactionCookie(AuthProperties(cookieSecure = "true"))
        secureCookie.name shouldBe MfaTokens.TRANSACTION_COOKIE
        secureCookie.value shouldBe ""
        secureCookie.isHttpOnly shouldBe true
        secureCookie.secure shouldBe true
        secureCookie.path shouldBe MfaTokens.TRANSACTION_COOKIE_PATH
        secureCookie.maxAge shouldBe 0
        secureCookie.getAttribute("SameSite") shouldBe "Lax"

        val insecureCookie = MfaTokens.clearedTransactionCookie(AuthProperties(cookieSecure = "false"))
        insecureCookie.name shouldBe MfaTokens.TRANSACTION_COOKIE
        insecureCookie.value shouldBe ""
        insecureCookie.isHttpOnly shouldBe true
        insecureCookie.secure shouldBe false
        insecureCookie.path shouldBe MfaTokens.TRANSACTION_COOKIE_PATH
        insecureCookie.maxAge shouldBe 0
        insecureCookie.getAttribute("SameSite") shouldBe "Lax"
    }

    @Test
    fun `AuthAdmissionLimiter UNAVAILABLE fails closed for every bucket and key`() {
        val d1 = AuthAdmissionLimiter.UNAVAILABLE.tryAcquire(AuthAdmissionLimiter.MFA_BUCKET, "account:$userId", 5)
        val d2 = AuthAdmissionLimiter.UNAVAILABLE.tryAcquire("oauth", "ip:198.51.100.1", 100)

        d1 shouldBe AuthAdmissionLimiter.Decision.Unavailable("no_limiter_configured")
        d2 shouldBe AuthAdmissionLimiter.Decision.Unavailable("no_limiter_configured")
        (d1 is AuthAdmissionLimiter.Decision.Allowed) shouldBe false
        (d2 is AuthAdmissionLimiter.Decision.Allowed) shouldBe false
    }

    private data class Harness(
        val repo: MfaRepository,
        val userRepo: UserRepository,
        val loginCompletion: MfaLoginCompletion,
        val txManager: PlatformTransactionManager,
        val service: MfaService,
    )

    private fun harness(): Harness {
        val repo = mockk<MfaRepository>(relaxed = true)
        val userRepo = mockk<UserRepository>(relaxed = true)
        val loginCompletion = mockk<MfaLoginCompletion>(relaxed = true)
        val txManager = mockk<PlatformTransactionManager>(relaxed = true)
        every { txManager.getTransaction(any()) } returns SimpleTransactionStatus()
        val service =
            MfaService(
                repository = repo,
                userRepository = userRepo,
                authCache = AuthCache(AuthProperties()),
                localPasswordService = mockk(relaxed = true),
                secretHasher = mockk(relaxed = true),
                sealer = MfaSealer(TestMfaSupport.sealer),
                loginCompletion = loginCompletion,
                admissionLimiter = TestMfaSupport.permissiveLimiter,
                auditLogger = mockk(relaxed = true),
                authProperties = AuthProperties(),
                transactionManager = txManager,
                clock = { now },
            )
        return Harness(repo, userRepo, loginCompletion, txManager, service)
    }

    private fun verifyReadOnly(repo: MfaRepository) {
        verify(exactly = 0) {
            repo.consumeChallenge(any(), any())
            repo.insertChallenge(
                id = any(),
                tokenDigest = any(),
                memberId = any(),
                purpose = any(),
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
            repo.incrementChallengeFailures(any())
            repo.bindPendingEnrollmentSeed(any(), any(), any(), any(), any())
            repo.activateNewAuthenticator(any(), any(), any(), any(), any())
            repo.advanceAcceptedStep(any(), any(), any())
            repo.replaceActiveAuthenticator(any(), any(), any(), any(), any(), any())
        }
    }

    private fun user(
        isActive: Boolean = true,
        kind: UserKind = UserKind.HUMAN,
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
            kind = kind,
            hasLocalPassword = true,
            mustChangePassword = mustChangePassword,
        )

    private fun challenge(
        purpose: MfaChallengePurpose,
        memberId: UUID = userId,
        expiresAt: Instant = now.plusSeconds(300),
        consumedAt: Instant? = null,
        failedAttempts: Int = 0,
    ): MfaChallenge =
        MfaChallenge(
            id = UUID.randomUUID(),
            memberId = memberId,
            purpose = purpose,
            loginMethod = LoginMethod.PWD,
            provider = "local",
            primaryAuthenticatedAt = now.minusSeconds(30),
            returnTo = MfaLoginCompletion.DASHBOARD_PATH,
            handoffId = null,
            enrollmentAuthId = null,
            pendingSecretSealed = null,
            pendingEncryptionKeyVersion = null,
            authorizedFactorEpoch = null,
            failedAttempts = failedAttempts,
            maxAttempts = MfaTokens.MAX_CHALLENGE_ATTEMPTS,
            expiresAt = expiresAt,
            consumedAt = consumedAt,
            createdAt = now.minusSeconds(30),
        )

    private fun activeFactor(): MemberAuthenticator =
        MemberAuthenticator(
            memberId = userId,
            status = MfaFactorStatus.ACTIVE,
            epoch = 1,
            secretSealed = byteArrayOf(1, 2, 3),
            encryptionKeyVersion = 1,
            lastAcceptedStep = 10L,
            enrolledAt = now.minusSeconds(3600),
            resetAt = null,
            createdAt = now.minusSeconds(3600),
            updatedAt = now.minusSeconds(3600),
        )
}

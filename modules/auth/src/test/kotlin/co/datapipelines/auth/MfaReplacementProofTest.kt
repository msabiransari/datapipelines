package co.datapipelines.auth

import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.SimpleTransactionStatus
import java.time.Instant
import java.util.UUID

/**
 * Unit tests for voluntary replacement primary-proof selection and the exact 300 s freshness
 * boundary (#1237 r9 C9).
 */
class MfaReplacementProofTest {
    private val now = Instant.parse("2026-12-12T12:00:00Z")
    private val userId = UUID.randomUUID()
    private val seed = TotpEngine.generateBase32Seed()
    private val sealer = MfaSealer(TestMfaSupport.sealer)

    @Test
    fun `OIDC session replacement accepts primary_at 300 s old and refuses 301 s old on fixed clock`() {
        val user = user(hasLocalPassword = false)
        val service = serviceFor(user)
        val step = TotpEngine.stepFor(now)

        val at300 = principal(LoginMethod.OIDC, primaryAt = now.epochSecond - 300L)
        service.replacementRequiresPassword(at300) shouldBe false
        service
            .startReplacement(at300, TotpEngine.codeAt(seed, step), currentPassword = null, clientIp = null)
            .shouldBeInstanceOf<MfaService.ReplaceStartResult.DisplayOnce>()

        val at301 = principal(LoginMethod.OIDC, primaryAt = now.epochSecond - 301L)
        service.startReplacement(at301, TotpEngine.codeAt(seed, step), currentPassword = null, clientIp = null) shouldBe
            MfaService.ReplaceStartResult.FreshPrimaryRequired
    }

    @Test
    fun `password session whose local credential was removed is refused even with fresh primary_at`() {
        val user = user(hasLocalPassword = false)
        val service = serviceFor(user)
        val pwdSession = principal(LoginMethod.PWD, primaryAt = now.epochSecond)

        service.replacementRequiresPassword(pwdSession) shouldBe true
        service.startReplacement(
            pwdSession,
            TotpEngine.codeAt(seed, TotpEngine.stepFor(now)),
            currentPassword = "any",
            clientIp = null,
        ) shouldBe
            MfaService.ReplaceStartResult.FreshPrimaryRequired
    }

    @Test
    fun `session with no login method is refused even with fresh primary_at`() {
        val user = user(hasLocalPassword = false)
        val service = serviceFor(user)
        val noMethod = principal(loginMethod = null, primaryAt = now.epochSecond)

        service.replacementRequiresPassword(noMethod) shouldBe false
        service.startReplacement(
            noMethod,
            TotpEngine.codeAt(seed, TotpEngine.stepFor(now)),
            currentPassword = null,
            clientIp = null,
        ) shouldBe
            MfaService.ReplaceStartResult.FreshPrimaryRequired
    }

    private fun user(hasLocalPassword: Boolean): User =
        User(
            id = userId,
            email = "member@example.test",
            displayName = "Member",
            provider = if (hasLocalPassword) "local" else "google",
            providerSubject = "sub-1",
            isActive = true,
            isAdmin = false,
            createdAt = now.minusSeconds(3600),
            updatedAt = now.minusSeconds(3600),
            hasLocalPassword = hasLocalPassword,
        )

    private fun principal(
        loginMethod: LoginMethod?,
        primaryAt: Long?,
    ): AuthenticatedPrincipal =
        AuthenticatedPrincipal(
            userId = userId,
            email = "member@example.test",
            displayName = "Member",
            authMethod = AuthMethod.OIDC,
            loginMethod = loginMethod,
            primaryAtEpochSeconds = primaryAt,
        )

    private fun serviceFor(user: User): MfaService {
        val sealed = sealer.seal(userId, seed)
        val factor =
            MemberAuthenticator(
                memberId = userId,
                status = MfaFactorStatus.ACTIVE,
                epoch = 1,
                secretSealed = sealed.ciphertext,
                encryptionKeyVersion = sealed.keyVersion,
                lastAcceptedStep = TotpEngine.stepFor(now) - 2L,
                enrolledAt = now.minusSeconds(3600),
                resetAt = null,
                createdAt = now.minusSeconds(3600),
                updatedAt = now.minusSeconds(3600),
            )
        val repo = mockk<MfaRepository>(relaxed = true)
        every { repo.findAuthenticatorForUpdate(userId) } returns factor
        every { repo.advanceAcceptedStep(userId, any(), any()) } returns true
        val userRepo = mockk<UserRepository>(relaxed = true)
        every { userRepo.findById(userId) } returns user
        every { userRepo.findLocalCredential(user.email) } returns null
        val txManager = mockk<PlatformTransactionManager>(relaxed = true)
        every { txManager.getTransaction(any()) } returns SimpleTransactionStatus()
        return MfaService(
            repository = repo,
            userRepository = userRepo,
            authCache = AuthCache(AuthProperties()),
            localPasswordService = mockk(relaxed = true),
            secretHasher = mockk(relaxed = true),
            sealer = sealer,
            loginCompletion = mockk(relaxed = true),
            admissionLimiter = TestMfaSupport.permissiveLimiter,
            auditLogger = mockk(relaxed = true),
            authProperties = AuthProperties(),
            transactionManager = txManager,
            clock = { now },
        )
    }
}

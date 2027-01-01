package co.datapipelines.auth

import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.UUID

/**
 * Verifies that voluntary MFA replacement binds its transaction to the authorizing authenticator's
 * epoch so a second overlapping replacement cannot overwrite the winner (#1237 r7 Part B).
 */
class MfaReplacementConcurrencyIntegrationTest {
    @Test
    fun `second overlapping replacement against the same authenticator epoch is closed without overwriting the winner`() {
        val dataSource = SharedPostgres.dataSource()
        val jdbc = NamedParameterJdbcTemplate(dataSource)
        val users = UserRepository(jdbc)
        val repository = MfaRepository(jdbc)
        val sealer = MfaSealer(TestMfaSupport.sealer)
        val audit = mockk<AuditLogger>(relaxUnitFun = true)
        var currentTime = START
        val service = createService(users, repository, sealer, audit, DataSourceTransactionManager(dataSource)) { currentTime }

        val id = UUID.randomUUID().toString()
        val user = users.insertHumanFixture("replace-$id@example.test", "Replace Member", null, "test", id, isAdmin = false)
        try {
            val initialSeed = seedFactor(repository, sealer, user.id, currentTime)
            val initialEpoch = repository.findAuthenticator(user.id).shouldNotBeNull().epoch
            val principal = oidcPrincipal(user, currentTime)

            val stepA = TotpEngine.stepFor(currentTime)
            val txA = startReplacement(service, principal, initialSeed, stepA)
            currentTime = currentTime.plusSeconds(TotpEngine.PERIOD_SECONDS)
            val stepB = TotpEngine.stepFor(currentTime)
            val txB = startReplacement(service, principal, initialSeed, stepB)

            repository.findChallengeByDigest(MfaTokens.sha256Hex(txA.rawTxToken)).shouldNotBeNull().authorizedFactorEpoch shouldBe
                initialEpoch
            repository.findChallengeByDigest(MfaTokens.sha256Hex(txB.rawTxToken)).shouldNotBeNull().authorizedFactorEpoch shouldBe
                initialEpoch

            val keyA = txA.display.manualSecret
            val keyB = txB.display.manualSecret
            val verifyStep = TotpEngine.stepFor(currentTime)
            service
                .verifyReplacement(principal, txA.rawTxToken, TotpEngine.codeAt(keyA, verifyStep), clientIp = null)
                .shouldBeInstanceOf<MfaService.VerifyResult.Verified>()

            // A wrong code on the stale transaction stays a rejected attempt; the right code closes it.
            val wrongForB = TestMfaSupport.codeRejectedByAll(verifyStep, keyB)
            service.verifyReplacement(principal, txB.rawTxToken, wrongForB, clientIp = null) shouldBe
                MfaService.VerifyResult.Rejected(exhausted = false)
            service.verifyReplacement(principal, txB.rawTxToken, TotpEngine.codeAt(keyB, verifyStep), clientIp = null) shouldBe
                MfaService.VerifyResult.MissingOrExpired

            assertWinnerPreservedAndLoserClosed(repository, sealer, audit, user.id, initialEpoch, keyA, keyB, txB.rawTxToken)
            // The loser's code must be outside the winner's window, or the refusal below could be luck (r8 D13).
            currentTime = TestMfaSupport.firstInstantRejecting(currentTime.plusSeconds(TotpEngine.PERIOD_SECONDS), keyB, keyA)
            assertLaterSignInAcceptsWinnerOnly(service, user, keyA, keyB, currentTime)
        } finally {
            cleanupMember(jdbc, user.id)
        }
    }

    private fun startReplacement(
        service: MfaService,
        principal: AuthenticatedPrincipal,
        currentSeed: String,
        step: Long,
    ): MfaService.ReplaceStartResult.DisplayOnce =
        service
            .startReplacement(principal, TotpEngine.codeAt(currentSeed, step), currentPassword = null, clientIp = null)
            .shouldBeInstanceOf<MfaService.ReplaceStartResult.DisplayOnce>()

    @Suppress("LongParameterList")
    private fun assertWinnerPreservedAndLoserClosed(
        repository: MfaRepository,
        sealer: MfaSealer,
        audit: AuditLogger,
        memberId: UUID,
        initialEpoch: Int,
        keyA: String,
        keyB: String,
        loserTxToken: String,
    ) {
        val active = repository.findAuthenticator(memberId).shouldNotBeNull()
        active.epoch shouldBe initialEpoch + 1
        val storedSeed = sealer.open(memberId, active.secretSealed.shouldNotBeNull(), active.encryptionKeyVersion.shouldNotBeNull())
        (storedSeed == keyA) shouldBe true
        (storedSeed == keyB) shouldBe false

        val loserRow = repository.findChallengeByDigest(MfaTokens.sha256Hex(loserTxToken)).shouldNotBeNull()
        loserRow.consumedAt.shouldNotBeNull()
        loserRow.pendingSecretSealed.shouldBeNull()
        loserRow.pendingEncryptionKeyVersion.shouldBeNull()

        verify(exactly = 1) {
            audit.log(
                event = MfaAuditEvents.FACTOR_ENROLLED,
                userId = memberId,
                keyId = any(),
                details = match { it["reason"] == "replacement" },
            )
        }
    }

    private fun assertLaterSignInAcceptsWinnerOnly(
        service: MfaService,
        user: User,
        keyA: String,
        keyB: String,
        now: Instant,
    ) {
        val step = TotpEngine.stepFor(now)
        val loginForLoser = service.beginPrimaryLogin(user, LoginMethod.OIDC, user.provider)
        service
            .verifyChallenge(loginForLoser.rawToken, TotpEngine.codeAt(keyB, step), null, null, null, null)
            .shouldBeInstanceOf<MfaService.VerifyResult.Rejected>()

        val loginForWinner = service.beginPrimaryLogin(user, LoginMethod.OIDC, user.provider)
        service
            .verifyChallenge(loginForWinner.rawToken, TotpEngine.codeAt(keyA, step), null, null, null, null)
            .shouldBeInstanceOf<MfaService.VerifyResult.Verified>()
    }

    private fun seedFactor(
        repository: MfaRepository,
        sealer: MfaSealer,
        memberId: UUID,
        now: Instant,
    ): String {
        val seed = TotpEngine.generateBase32Seed()
        val sealed = sealer.seal(memberId, seed)
        val pastStep = (TotpEngine.stepFor(now) - 2L).coerceAtLeast(0L)
        repository.activateNewAuthenticator(memberId, sealed.ciphertext, sealed.keyVersion, pastStep, now).shouldNotBeNull()
        return seed
    }

    private fun oidcPrincipal(
        user: User,
        now: Instant,
    ): AuthenticatedPrincipal =
        AuthenticatedPrincipal(
            userId = user.id,
            email = user.email,
            displayName = user.displayName,
            authMethod = AuthMethod.OIDC,
            loginMethod = LoginMethod.OIDC,
            primaryAtEpochSeconds = now.epochSecond,
        )

    private fun createService(
        users: UserRepository,
        repository: MfaRepository,
        sealer: MfaSealer,
        audit: AuditLogger,
        transactionManager: DataSourceTransactionManager,
        clock: () -> Instant,
    ): MfaService {
        val properties = AuthProperties()
        val cache = AuthCache(properties)
        val workspaces = mockk<WorkspaceService>()
        every { workspaces.workspaceForLogin(any(), any(), any()) } returns null
        val jwtKey = ByteArray(32).also(SecureRandom()::nextBytes)
        val jwt = JwtService(JwtProperties(Base64.getEncoder().encodeToString(jwtKey)), properties)
        val userService = UserService(users, cache, properties, audit)
        val signIns = TestMfaSupport.signIns(NamedParameterJdbcTemplate(checkNotNull(transactionManager.dataSource)))
        val completion = MfaLoginCompletion(repository, workspaces, userService, jwt, audit, transactionManager, signIns)
        return MfaService(
            repository = repository,
            userRepository = users,
            authCache = cache,
            localPasswordService = mockk<LocalPasswordService>(),
            secretHasher = mockk<SecretHasher>(),
            sealer = sealer,
            loginCompletion = completion,
            admissionLimiter = TestMfaSupport.permissiveLimiter,
            auditLogger = audit,
            authProperties = properties,
            transactionManager = transactionManager,
            clock = clock,
        )
    }

    private fun cleanupMember(
        jdbc: NamedParameterJdbcTemplate,
        memberId: UUID,
    ) {
        val tables = TestMfaSupport.MEMBER_TABLES
        for (table in tables) {
            jdbc.jdbcTemplate.update("DELETE FROM public.$table WHERE member_id = ?", memberId)
        }
        jdbc.jdbcTemplate.update("DELETE FROM public.users WHERE id = ?", memberId)
    }

    private companion object {
        val START: Instant = Instant.parse("2026-12-12T12:00:00Z")
    }
}

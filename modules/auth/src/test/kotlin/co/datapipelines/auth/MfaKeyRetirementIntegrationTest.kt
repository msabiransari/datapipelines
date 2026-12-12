package co.datapipelines.auth

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.UUID

/**
 * Service-level key-retirement walk across OLD (v1), BOTH (v1+v2, current 2), and NEW (v2 only)
 * for both initial enrollment and voluntary replacement (#1237 r7 Part A).
 */
class MfaKeyRetirementIntegrationTest {
    @Test
    fun `initial enrollment started under old key stays usable after retiring old key once rewrap reaches zero pending`() {
        val env = TestEnv()
        val trackedMember = env.insertUser("retire-enroll")
        val controlMember = env.insertUser("retire-enroll-control")
        try {
            val oldService = env.serviceFor(env.oldSealer)
            val bothService = env.serviceFor(env.bothSealer)
            val newService = env.serviceFor(env.newSealer)

            val trackedPending = startEnrollment(oldService, trackedMember)
            val trackedSeed = trackedPending.display.manualSecret

            val beforeComplete = bothService.rewrapActiveFactors()
            beforeComplete.remaining shouldBe 0
            beforeComplete.pendingSetups shouldBe 1

            verifyEnrollment(bothService, trackedPending.rawTxToken, trackedSeed, env.now)
            assertFinalRewrapClean(bothService)
            env.advanceOneStep()
            assertSignInVerified(newService, trackedMember, trackedSeed, env.now)

            // Control: a setup started under OLD and completed under BOTH without rewrap fails under NEW.
            val controlPending = startEnrollment(oldService, controlMember)
            val controlSeed = controlPending.display.manualSecret
            verifyEnrollment(bothService, controlPending.rawTxToken, controlSeed, env.now)
            env.advanceOneStep()
            assertSignInFailsOnMissingKey(newService, controlMember, controlSeed, env.now)
        } finally {
            env.cleanup(trackedMember.id, controlMember.id)
        }
    }

    @Test
    fun `voluntary replacement started under old key stays usable after retiring old key once rewrap reaches zero pending`() {
        val env = TestEnv()
        val trackedMember = env.insertUser("retire-replace")
        val controlMember = env.insertUser("retire-replace-control")
        try {
            val oldService = env.serviceFor(env.oldSealer)
            val bothService = env.serviceFor(env.bothSealer)
            val newService = env.serviceFor(env.newSealer)

            val trackedOldSeed = env.seedActiveFactor(trackedMember.id, env.oldSealer)
            val trackedPrincipal = env.oidcPrincipal(trackedMember)
            val trackedReplace = startReplacement(oldService, trackedPrincipal, trackedOldSeed, env.now)
            val trackedNewSeed = trackedReplace.display.manualSecret

            val beforeComplete = bothService.rewrapActiveFactors()
            beforeComplete.rewrapped shouldBe 1
            beforeComplete.remaining shouldBe 0
            beforeComplete.pendingSetups shouldBe 1

            verifyReplacement(bothService, trackedPrincipal, trackedReplace.rawTxToken, trackedNewSeed, env.now)
            assertFinalRewrapClean(bothService)
            env.advanceOneStep()
            assertSignInVerified(newService, trackedMember, trackedNewSeed, env.now)

            // Control: replacement started under OLD and completed under BOTH without rewrap fails under NEW.
            val controlOldSeed = env.seedActiveFactor(controlMember.id, env.oldSealer)
            val controlPrincipal = env.oidcPrincipal(controlMember)
            val controlReplace = startReplacement(oldService, controlPrincipal, controlOldSeed, env.now)
            val controlNewSeed = controlReplace.display.manualSecret
            verifyReplacement(bothService, controlPrincipal, controlReplace.rawTxToken, controlNewSeed, env.now)
            env.advanceOneStep()
            assertSignInFailsOnMissingKey(newService, controlMember, controlNewSeed, env.now)
        } finally {
            env.cleanup(trackedMember.id, controlMember.id)
        }
    }

    private data class StartedEnrollment(
        val rawTxToken: String,
        val display: MfaService.EnrollmentDisplay,
    )

    private fun startEnrollment(
        service: MfaService,
        user: User,
    ): StartedEnrollment {
        val recovery =
            checkNotNull(service.recoverMember(user.id, actorUserId = null, issuedVia = MfaService.ISSUED_VIA_HOST_BOOTSTRAP))
        val login = service.beginPrimaryLogin(user, LoginMethod.OIDC, user.provider)
        val display =
            service
                .startEnrollment(login.rawToken, recovery.enrollmentToken, clientIp = null)
                .shouldBeInstanceOf<MfaService.EnrollStartResult.DisplayOnce>()
                .display
        return StartedEnrollment(login.rawToken, display)
    }

    private fun verifyEnrollment(
        service: MfaService,
        rawTxToken: String,
        seed: String,
        now: Instant,
    ) {
        service
            .verifyEnrollment(rawTxToken, TotpEngine.codeAt(seed, TotpEngine.stepFor(now)), null, null, null)
            .shouldBeInstanceOf<MfaService.VerifyResult.Verified>()
    }

    private fun startReplacement(
        service: MfaService,
        principal: AuthenticatedPrincipal,
        currentSeed: String,
        now: Instant,
    ): MfaService.ReplaceStartResult.DisplayOnce =
        service
            .startReplacement(
                principal,
                TotpEngine.codeAt(currentSeed, TotpEngine.stepFor(now)),
                currentPassword = null,
                clientIp = null,
            ).shouldBeInstanceOf<MfaService.ReplaceStartResult.DisplayOnce>()

    private fun verifyReplacement(
        service: MfaService,
        principal: AuthenticatedPrincipal,
        rawTxToken: String,
        newSeed: String,
        now: Instant,
    ) {
        service
            .verifyReplacement(principal, rawTxToken, TotpEngine.codeAt(newSeed, TotpEngine.stepFor(now)), clientIp = null)
            .shouldBeInstanceOf<MfaService.VerifyResult.Verified>()
    }

    private fun assertFinalRewrapClean(service: MfaService) {
        val afterComplete = service.rewrapActiveFactors()
        afterComplete.rewrapped shouldBe 1
        afterComplete.remaining shouldBe 0
        afterComplete.pendingSetups shouldBe 0
    }

    private fun assertSignInVerified(
        service: MfaService,
        user: User,
        seed: String,
        now: Instant,
    ) {
        val login = service.beginPrimaryLogin(user, LoginMethod.OIDC, user.provider)
        service
            .verifyChallenge(login.rawToken, TotpEngine.codeAt(seed, TotpEngine.stepFor(now)), null, null, null, null)
            .shouldBeInstanceOf<MfaService.VerifyResult.Verified>()
    }

    private fun assertSignInFailsOnMissingKey(
        service: MfaService,
        user: User,
        seed: String,
        now: Instant,
    ) {
        val login = service.beginPrimaryLogin(user, LoginMethod.OIDC, user.provider)
        shouldThrow<IllegalStateException> {
            service.verifyChallenge(login.rawToken, TotpEngine.codeAt(seed, TotpEngine.stepFor(now)), null, null, null, null)
        }
    }

    private class TestEnv {
        private val dataSource = SharedPostgres.dataSource()
        private val jdbc = NamedParameterJdbcTemplate(dataSource)
        private val txManager = DataSourceTransactionManager(dataSource)
        private val users = UserRepository(jdbc)
        private val repository = MfaRepository(jdbc)
        private val keyV1 = ByteArray(32).also { SecureRandom().nextBytes(it) }
        private val keyV2 = ByteArray(32).also { SecureRandom().nextBytes(it) }

        val oldSealer = MfaSealer(TestMfaSupport.versionedSealer(mapOf(1 to keyV1), currentVersion = 1))
        val bothSealer = MfaSealer(TestMfaSupport.versionedSealer(mapOf(1 to keyV1, 2 to keyV2), currentVersion = 2))
        val newSealer = MfaSealer(TestMfaSupport.versionedSealer(mapOf(2 to keyV2), currentVersion = 2))
        var now: Instant = Instant.parse("2026-12-12T12:00:00Z")

        init {
            jdbc.jdbcTemplate.execute("DELETE FROM public.member_mfa_challenges")
            jdbc.jdbcTemplate.execute("DELETE FROM public.member_mfa_enrollment_authorizations")
            jdbc.jdbcTemplate.execute("DELETE FROM public.member_authenticators")
        }

        fun advanceOneStep() {
            now = now.plusSeconds(TotpEngine.PERIOD_SECONDS)
        }

        fun insertUser(prefix: String): User {
            val id = UUID.randomUUID().toString()
            return users.insert("$prefix-$id@example.test", "Member $prefix", null, "test", "$prefix-$id", isAdmin = false)
        }

        fun seedActiveFactor(
            memberId: UUID,
            sealer: MfaSealer,
        ): String {
            val seed = TotpEngine.generateBase32Seed()
            val sealed = sealer.seal(memberId, seed)
            val pastStep = (TotpEngine.stepFor(now) - 2L).coerceAtLeast(0L)
            repository.activateNewAuthenticator(memberId, sealed.ciphertext, sealed.keyVersion, pastStep, now).shouldNotBeNull()
            return seed
        }

        fun oidcPrincipal(user: User): AuthenticatedPrincipal =
            AuthenticatedPrincipal(
                userId = user.id,
                email = user.email,
                displayName = user.displayName,
                authMethod = AuthMethod.OIDC,
                loginMethod = LoginMethod.OIDC,
                primaryAtEpochSeconds = now.epochSecond,
            )

        fun serviceFor(sealer: MfaSealer): MfaService {
            val properties = AuthProperties()
            val cache = AuthCache(properties)
            val audit = mockk<AuditLogger>(relaxUnitFun = true)
            val workspaces = mockk<WorkspaceService>()
            every { workspaces.workspaceForLogin(any(), any(), any()) } returns null
            val jwtKey = ByteArray(32).also(SecureRandom()::nextBytes)
            val jwt = JwtService(JwtProperties(Base64.getEncoder().encodeToString(jwtKey)), properties)
            val userService = UserService(users, cache, properties, audit)
            val completion = MfaLoginCompletion(repository, workspaces, userService, jwt, audit, txManager)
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
                transactionManager = txManager,
                clock = { now },
            )
        }

        fun cleanup(vararg memberIds: UUID) {
            val tables = listOf("member_mfa_challenges", "member_mfa_enrollment_authorizations", "member_authenticators")
            for (memberId in memberIds) {
                for (table in tables) {
                    jdbc.jdbcTemplate.update("DELETE FROM public.$table WHERE member_id = ?", memberId)
                }
                jdbc.jdbcTemplate.update("DELETE FROM public.users WHERE id = ?", memberId)
            }
        }
    }
}

package co.datapipelines.auth

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Service-level key-retirement walk for both initial enrollment and voluntary replacement
 * (#1237 r7 Part A, r8 Part A). Key sets the shipped `env` provider can hold, so version 1 is in
 * all three (r8 D8): OLD = v1+v2 (current 2), BOTH = v1+v2+v3 (current 3), NEW = v1+v3 (current 3).
 *
 * The r8 cases pin that a zero count cannot be read while a setup on the retiring key is still
 * completing: the run closes expired older-key setups under their row lock before it counts
 * (r8 D2/D3), proved once in sequence (a completion that read its clock in time and reached the
 * database after the run) and once with the overlap forced and observed in PostgreSQL.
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

    @Test
    fun `a late enrollment completion after the run closed its expired setup is refused and writes no authenticator`() {
        val env = TestEnv()
        val member = env.insertUser("late-enroll")
        try {
            val started = startEnrollment(env.serviceFor(env.oldSealer), member)
            val run = env.serviceFor(env.bothSealer, env.at(RUN_OFFSET)).rewrapActiveFactors()
            val late =
                env
                    .serviceFor(env.bothSealer, env.at(LATE_COMPLETION_OFFSET))
                    .verifyEnrollment(
                        started.rawTxToken,
                        env.codeAt(started.display.manualSecret, LATE_COMPLETION_OFFSET),
                        null,
                        null,
                        null,
                    )

            // The completion's answer first: it is what the close step exists for.
            late shouldBe MfaService.VerifyResult.MissingOrExpired
            run.closedSetups shouldBe 1
            run.remaining shouldBe 0
            run.pendingSetups shouldBe 0
            env.challengeIsClosed(started.rawTxToken) shouldBe true
            env.activeAuthenticator(member.id) shouldBe null
        } finally {
            env.cleanup(member.id)
        }
    }

    @Test
    fun `a late replacement completion after the run closed its expired setup is refused and leaves the old factor`() {
        val env = TestEnv()
        val member = env.insertUser("late-replace")
        try {
            val oldSeed = env.seedActiveFactor(member.id, env.oldSealer)
            val principal = env.oidcPrincipal(member)
            val replace = startReplacement(env.serviceFor(env.oldSealer), principal, oldSeed, env.now)
            val epochBefore = env.activeAuthenticator(member.id).shouldNotBeNull().epoch
            val run = env.serviceFor(env.bothSealer, env.at(RUN_OFFSET)).rewrapActiveFactors()
            val newCode = env.codeAt(replace.display.manualSecret, LATE_COMPLETION_OFFSET)
            val late =
                env
                    .serviceFor(env.bothSealer, env.at(LATE_COMPLETION_OFFSET))
                    .verifyReplacement(principal, replace.rawTxToken, newCode, clientIp = null)

            late shouldBe MfaService.VerifyResult.MissingOrExpired
            run.closedSetups shouldBe 1
            run.rewrapped shouldBe 1
            run.remaining shouldBe 0
            run.pendingSetups shouldBe 0
            env.challengeIsClosed(replace.rawTxToken) shouldBe true
            val stored = env.activeAuthenticator(member.id).shouldNotBeNull()
            stored.epoch shouldBe epochBefore
            val storedSeed =
                env.bothSealer.open(
                    member.id,
                    stored.secretSealed.shouldNotBeNull(),
                    stored.encryptionKeyVersion.shouldNotBeNull(),
                )
            (storedSeed == oldSeed) shouldBe true
            (storedSeed == replace.display.manualSecret) shouldBe false
        } finally {
            env.cleanup(member.id)
        }
    }

    @Test
    fun `a run that overlaps an enrollment completion waits for it, then rewraps the factor it committed`() {
        val env = TestEnv()
        val member = env.insertUser("overlap-enroll")
        try {
            val started = startEnrollment(env.serviceFor(env.oldSealer), member)
            val seed = started.display.manualSecret
            assertOverlapWaitsThenSignInUnderNew(env, member, seed) { completion ->
                completion.verifyEnrollment(started.rawTxToken, env.codeAt(seed, LATE_COMPLETION_OFFSET), null, null, null)
            }
        } finally {
            env.cleanup(member.id)
        }
    }

    @Test
    fun `a run that overlaps a replacement completion waits for it, then rewraps the factor it committed`() {
        val env = TestEnv()
        val member = env.insertUser("overlap-replace")
        try {
            val oldSeed = env.seedActiveFactor(member.id, env.oldSealer)
            val principal = env.oidcPrincipal(member)
            val replace = startReplacement(env.serviceFor(env.oldSealer), principal, oldSeed, env.now)
            val newSeed = replace.display.manualSecret
            assertOverlapWaitsThenSignInUnderNew(env, member, newSeed) { completion ->
                completion.verifyReplacement(principal, replace.rawTxToken, env.codeAt(newSeed, LATE_COMPLETION_OFFSET), clientIp = null)
            }
        } finally {
            env.cleanup(member.id)
        }
    }

    /**
     * Holds the completion open AFTER it has locked its transaction row: its sealer blocks inside
     * `open` (called in the completing transaction, after `findChallengeForUpdate`) until released,
     * and records the backend pid of that transaction. The run (clock past the close line) must
     * then be seen waiting on a lock held by exactly that backend. A run that returns instead must
     * not report zero, so a reverted close step is red on that line, never on a timeout.
     */
    private fun assertOverlapWaitsThenSignInUnderNew(
        env: TestEnv,
        member: User,
        seed: String,
        complete: (MfaService) -> MfaService.VerifyResult,
    ) {
        val hold = HoldingSealer(env.bothSecret, env.jdbc)
        val completionService = env.serviceFor(MfaSealer(hold), env.at(LATE_COMPLETION_OFFSET))
        val runService = env.serviceFor(env.bothSealer, env.at(RUN_OFFSET))
        val executor = Executors.newFixedThreadPool(2)
        try {
            val completion = executor.submit<MfaService.VerifyResult> { complete(completionService) }
            withClue("the completion never reached its sealer inside its transaction") {
                hold.entered.await(WAIT_SECONDS, TimeUnit.SECONDS) shouldBe true
            }
            val completionPid = hold.pid.get()
            val run = executor.submit<MfaSealer.RewrapSummary> { runService.rewrapActiveFactors() }
            awaitRunBlockedBy(completionPid, run)
            hold.release.countDown()

            completion.get(WAIT_SECONDS, TimeUnit.SECONDS).shouldBeInstanceOf<MfaService.VerifyResult.Verified>()
            val summary = run.get(WAIT_SECONDS, TimeUnit.SECONDS)
            summary.rewrapped shouldBe 1
            summary.remaining shouldBe 0
            summary.pendingSetups shouldBe 0
            summary.closedSetups shouldBe 0
            env.activeAuthenticator(member.id).shouldNotBeNull().encryptionKeyVersion shouldBe NEW_VERSION
            assertSignInVerified(env.serviceFor(env.newSealer, env.at(SIGN_IN_OFFSET)), member, seed, env.at(SIGN_IN_OFFSET)())
        } finally {
            hold.release.countDown()
            executor.shutdownNow()
        }
    }

    private fun awaitRunBlockedBy(
        completionPid: Int,
        run: Future<MfaSealer.RewrapSummary>,
    ) {
        val sql =
            """
            SELECT EXISTS (
                SELECT 1 FROM pg_stat_activity
                 WHERE wait_event_type = 'Lock'
                   AND ? = ANY(pg_blocking_pids(pid))
                   AND query LIKE '%ORDER BY id%FOR UPDATE%'
            )
            """.trimIndent()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (System.nanoTime() < deadline) {
            if (run.isDone) {
                val early = run.get()
                withClue("the run returned while the completion was still open: $early") {
                    (early.remaining == 0 && early.pendingSetups == 0) shouldBe false
                }
                error("The run returned while the completion was still open, without waiting for it: $early")
            }
            if (SharedPostgres.ownerJdbc.queryForObject(sql, Boolean::class.javaObjectType, completionPid) == true) return
            Thread.sleep(POLL_MILLIS)
        }
        error("The run's close step was never seen waiting on the completing transaction (pid $completionPid)")
    }

    /** Delegates to [delegate]; the first `open` records its transaction's backend pid and blocks until [release]. */
    private class HoldingSealer(
        private val delegate: SecretSealer,
        private val jdbc: NamedParameterJdbcTemplate,
    ) : SecretSealer by delegate {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pid = AtomicInteger()

        override fun open(
            sealed: ByteArray,
            aad: String,
        ): String {
            if (entered.count > 0) {
                // Same thread, same bound connection: the pid of the completing transaction.
                pid.set(checkNotNull(jdbc.jdbcTemplate.queryForObject("SELECT pg_backend_pid()", Int::class.javaObjectType)))
                entered.countDown()
                check(release.await(WAIT_SECONDS, TimeUnit.SECONDS)) { "The holder was never released" }
            }
            return delegate.open(sealed, aad)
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
        val jdbc = NamedParameterJdbcTemplate(dataSource)
        private val txManager = DataSourceTransactionManager(dataSource)
        private val users = UserRepository(jdbc)
        private val repository = MfaRepository(jdbc)
        private val keyV1 = ByteArray(32).also { SecureRandom().nextBytes(it) }
        private val keyV2 = ByteArray(32).also { SecureRandom().nextBytes(it) }
        private val keyV3 = ByteArray(32).also { SecureRandom().nextBytes(it) }

        val bothSecret = TestMfaSupport.versionedSealer(mapOf(1 to keyV1, 2 to keyV2, 3 to keyV3), currentVersion = NEW_VERSION)
        val oldSealer = MfaSealer(TestMfaSupport.versionedSealer(mapOf(1 to keyV1, 2 to keyV2), currentVersion = OLD_VERSION))
        val bothSealer = MfaSealer(bothSecret)
        val newSealer = MfaSealer(TestMfaSupport.versionedSealer(mapOf(1 to keyV1, 3 to keyV3), currentVersion = NEW_VERSION))
        val t0: Instant = Instant.parse("2026-12-12T12:00:00Z")
        var now: Instant = t0

        /** A fixed clock at T0 + [offsetSeconds]; the setup started at T0 ends at T0 + 300 s. */
        fun at(offsetSeconds: Long): () -> Instant = { t0.plusSeconds(offsetSeconds) }

        fun codeAt(
            seed: String,
            offsetSeconds: Long,
        ): String = TotpEngine.codeAt(seed, TotpEngine.stepFor(t0.plusSeconds(offsetSeconds)))

        fun challengeIsClosed(rawTxToken: String): Boolean {
            val row = repository.findChallengeByDigest(MfaTokens.sha256Hex(rawTxToken)).shouldNotBeNull()
            return row.consumedAt != null && row.pendingSecretSealed == null && row.pendingEncryptionKeyVersion == null
        }

        fun activeAuthenticator(memberId: UUID): MemberAuthenticator? =
            repository.findAuthenticator(memberId)?.takeIf { it.status == MfaFactorStatus.ACTIVE }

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
            return users.insertHumanFixture("$prefix-$id@example.test", "Member $prefix", null, "test", "$prefix-$id", isAdmin = false)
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

        fun serviceFor(
            sealer: MfaSealer,
            clock: () -> Instant = { now },
        ): MfaService {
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
                clock = clock,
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

    private companion object {
        const val OLD_VERSION = 2
        const val NEW_VERSION = 3

        /** The run's clock: 61 s past the setup's deadline (T0 + 300 s), past the close line. */
        const val RUN_OFFSET = 361L

        /** A completion that read its clock one second before the deadline and reached the database late. */
        const val LATE_COMPLETION_OFFSET = 299L

        /** One step after the run: the sign-in under NEW. */
        const val SIGN_IN_OFFSET = RUN_OFFSET + TotpEngine.PERIOD_SECONDS
        const val WAIT_SECONDS = 15L
        const val POLL_MILLIS = 25L
    }
}

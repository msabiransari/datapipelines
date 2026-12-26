package co.datapipelines.auth

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import org.junit.jupiter.api.Test
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Proves that forced password change (`changePasswordPreSession`) commits the password update,
 * audit row, challenge consumption and successor creation in one PostgreSQL transaction (#1237 r9 C4).
 */
class MfaPasswordChangeAtomicityIntegrationTest {
    private val dataSource = SharedPostgres.dataSource()
    private val jdbc = NamedParameterJdbcTemplate(dataSource)
    private val txManager = DataSourceTransactionManager(dataSource)
    private val users = UserRepository(jdbc)
    private val hasher = Argon2SecretHasher()

    @Test
    fun `cancelled transaction refuses password change without altering hash, flag, or audit`() {
        val user = insertForcedUser("pw-cancel")
        try {
            val repo = MfaRepository(jdbc)
            val service = newService(repo)
            val initialHash = users.findLocalCredential(user.email).shouldNotBeNull().passwordHash
            val started = service.beginPrimaryLogin(user, LoginMethod.PWD, "local")
            started.purpose shouldBe MfaChallengePurpose.LOGIN_PASSWORD

            service.cancelPreSession(started.rawToken)

            service.changePasswordPreSession(started.rawToken, OLD_PASSWORD, NEW_PASSWORD_A, NEW_PASSWORD_A) shouldBe
                MfaService.PasswordStepResult.MissingOrExpired
            val afterCred = users.findLocalCredential(user.email).shouldNotBeNull()
            (afterCred.passwordHash == initialHash) shouldBe true
            users.findById(user.id).shouldNotBeNull().mustChangePassword shouldBe true
            passwordChangedAuditCount(user.id) shouldBe 0
        } finally {
            cleanupMember(user.id)
        }
    }

    @Test
    fun `password change is refused when the transaction expires while waiting for its lock`() {
        val user = insertForcedUser("pw-expiry")
        val pool = Executors.newSingleThreadExecutor()
        try {
            val repo = MfaRepository(jdbc)
            val now = AtomicReference(Instant.now())
            val service = newService(repo, clock = now::get)
            val started = service.beginPrimaryLogin(user, LoginMethod.PWD, "local")
            val digest = MfaTokens.sha256Hex(started.rawToken)
            jdbc.jdbcTemplate.update("UPDATE public.users SET failed_login_count = 1 WHERE id = ?", user.id)
            val before = users.findLocalCredential(user.email).shouldNotBeNull()

            val submission =
                checkNotNull(
                    TransactionTemplate(txManager).execute {
                        val locked = repo.findChallengeForUpdate(digest).shouldNotBeNull()
                        val holderPid = checkNotNull(jdbc.jdbcTemplate.queryForObject("SELECT pg_backend_pid()", Int::class.javaObjectType))
                        val pending =
                            pool.submit(
                                Callable {
                                    service.changePasswordPreSession(started.rawToken, OLD_PASSWORD, NEW_PASSWORD_A, NEW_PASSWORD_A)
                                },
                            )
                        awaitBlockedBy(holderPid, "%member_mfa_challenges%")
                        now.set(locked.expiresAt.plusSeconds(1))
                        pending
                    },
                )

            val result = submission.get(15, TimeUnit.SECONDS)
            withClue("Expected MissingOrExpired after the password transaction expired under the row lock") {
                (result == MfaService.PasswordStepResult.MissingOrExpired) shouldBe true
            }
            val after = users.findLocalCredential(user.email).shouldNotBeNull()
            (after.passwordHash == before.passwordHash) shouldBe true
            after.failedLoginCount shouldBe before.failedLoginCount
            users.findById(user.id).shouldNotBeNull().mustChangePassword shouldBe true
            passwordChangedAuditCount(user.id) shouldBe 0
            challengeCount(user.id) shouldBe 1
            repo
                .findChallengeByDigest(digest)
                .shouldNotBeNull()
                .consumedAt
                .shouldBeNull()
        } finally {
            pool.shutdownNow()
            cleanupMember(user.id)
        }
    }

    @Test
    fun `failed successor insert rolls back password hash, must_change_password, and leaves old transaction open`() {
        val user = insertForcedUser("pw-rollback")
        try {
            val realRepo = MfaRepository(jdbc)
            val started = newService(realRepo).beginPrimaryLogin(user, LoginMethod.PWD, "local")
            val initialHash = users.findLocalCredential(user.email).shouldNotBeNull().passwordHash
            val failingRepo = spyk(MfaRepository(jdbc))
            every {
                failingRepo.insertChallenge(
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                )
            } throws DataAccessResourceFailureException("synthetic successor insert failure")
            val service = newService(failingRepo)

            shouldThrow<DataAccessResourceFailureException> {
                service.changePasswordPreSession(started.rawToken, OLD_PASSWORD, NEW_PASSWORD_A, NEW_PASSWORD_A)
            }

            val afterCred = users.findLocalCredential(user.email).shouldNotBeNull()
            (afterCred.passwordHash == initialHash) shouldBe true
            users.findById(user.id).shouldNotBeNull().mustChangePassword shouldBe true
            realRepo
                .findChallengeByDigest(MfaTokens.sha256Hex(started.rawToken))
                .shouldNotBeNull()
                .consumedAt
                .shouldBeNull()
            passwordChangedAuditCount(user.id) shouldBe 0
        } finally {
            cleanupMember(user.id)
        }
    }

    @Test
    fun `two overlapping submissions on one transaction yield one winner, one successor, and one audit row`() {
        val user = insertForcedUser("pw-overlap")
        val pool = Executors.newFixedThreadPool(2)
        val releaseFirst = CountDownLatch(1)
        try {
            val realRepo = MfaRepository(jdbc)
            val started = newService(realRepo).beginPrimaryLogin(user, LoginMethod.PWD, "local")
            val holdingStarted = CountDownLatch(1)
            val holderPid = arrayOfNulls<Int>(1)
            val service = newService(latchingLockRepo(holdingStarted, releaseFirst, holderPid))
            val txDigest = MfaTokens.sha256Hex(started.rawToken)

            val futureA =
                pool.submit(
                    Callable { service.changePasswordPreSession(started.rawToken, OLD_PASSWORD, NEW_PASSWORD_A, NEW_PASSWORD_A) },
                )
            check(holdingStarted.await(10, TimeUnit.SECONDS)) { "The first submission never took the lock" }
            val firstPid = checkNotNull(holderPid[0]) { "The first submission did not report its lock holder PID" }
            val futureB =
                pool.submit(
                    Callable { service.changePasswordPreSession(started.rawToken, OLD_PASSWORD, NEW_PASSWORD_B, NEW_PASSWORD_B) },
                )
            awaitBlockedBy(firstPid, "%member_mfa_challenges%")
            releaseFirst.countDown()

            val results = listOf(futureA.get(15, TimeUnit.SECONDS) to NEW_PASSWORD_A, futureB.get(15, TimeUnit.SECONDS) to NEW_PASSWORD_B)
            val winners = results.filter { it.first is MfaService.PasswordStepResult.Rotated }
            val losers = results.filter { it.first is MfaService.PasswordStepResult.MissingOrExpired }
            winners.size shouldBe 1
            losers.size shouldBe 1

            val cred = users.findLocalCredential(user.email).shouldNotBeNull()
            users.findById(user.id).shouldNotBeNull().mustChangePassword shouldBe false
            hasher.verify(cred.passwordHash, winners.single().second) shouldBe true
            hasher.verify(cred.passwordHash, losers.single().second) shouldBe false
            passwordChangedAuditCount(user.id) shouldBe 1
            openChallengeCount(user.id) shouldBe 1
            realRepo
                .findChallengeByDigest(txDigest)
                .shouldNotBeNull()
                .consumedAt
                .shouldNotBeNull()
        } finally {
            releaseFirst.countDown()
            pool.shutdownNow()
            cleanupMember(user.id)
        }
    }

    private fun latchingLockRepo(
        holdingStarted: CountDownLatch,
        releaseFirst: CountDownLatch,
        holderPid: Array<Int?>,
    ): MfaRepository {
        val first =
            java.util.concurrent.atomic
                .AtomicBoolean(true)
        val latchingRepo = spyk(MfaRepository(jdbc))
        every { latchingRepo.findChallengeForUpdate(any()) } answers {
            val row = callOriginal()
            if (row != null && first.compareAndSet(true, false)) {
                holderPid[0] = jdbc.jdbcTemplate.queryForObject("SELECT pg_backend_pid()", Int::class.javaObjectType)
                holdingStarted.countDown()
                check(releaseFirst.await(10, TimeUnit.SECONDS)) { "first submission was never released" }
            }
            row
        }
        return latchingRepo
    }

    @Test
    fun `wrong current password commits failure counter while keeping transaction open, and locks at limit`() {
        val user = insertForcedUser("pw-wrong")
        try {
            val repo = MfaRepository(jdbc)
            val service = newService(repo, maxFailures = 2)
            val started = service.beginPrimaryLogin(user, LoginMethod.PWD, "local")

            val firstWrong = service.changePasswordPreSession(started.rawToken, "wrong-current-pass", NEW_PASSWORD_A, NEW_PASSWORD_A)
            firstWrong.shouldBeInstanceOf<MfaService.PasswordStepResult.Error>().accountLocked shouldBe false
            users.findLocalCredential(user.email).shouldNotBeNull().failedLoginCount shouldBe 1
            repo
                .findChallengeByDigest(MfaTokens.sha256Hex(started.rawToken))
                .shouldNotBeNull()
                .consumedAt
                .shouldBeNull()

            val secondWrong = service.changePasswordPreSession(started.rawToken, "wrong-current-pass", NEW_PASSWORD_A, NEW_PASSWORD_A)
            secondWrong.shouldBeInstanceOf<MfaService.PasswordStepResult.Error>()
            val lockedCred = users.findLocalCredential(user.email).shouldNotBeNull()
            lockedCred.lockedUntil.shouldNotBeNull()

            val whileLocked = service.changePasswordPreSession(started.rawToken, OLD_PASSWORD, NEW_PASSWORD_A, NEW_PASSWORD_A)
            whileLocked.shouldBeInstanceOf<MfaService.PasswordStepResult.Error>().accountLocked shouldBe true
        } finally {
            cleanupMember(user.id)
        }
    }

    private fun insertForcedUser(prefix: String): User {
        val id = UUID.randomUUID().toString().take(8)
        val email = "$prefix-$id@example.test"
        val user = users.insertHumanFixture(email, "Forced Member", null, "local", email, isAdmin = false)
        users.setPassword(user.id, hasher.hash(OLD_PASSWORD), mustChange = true)
        return users.findById(user.id).shouldNotBeNull()
    }

    private fun newService(
        repository: MfaRepository,
        maxFailures: Int = 5,
        clock: () -> Instant = Instant::now,
    ): MfaService {
        val props =
            AuthProperties(local = AuthProperties.Local(enabled = true, lockout = AuthProperties.Lockout(maxFailures = maxFailures)))
        val cache = AuthCache(props)
        val audit =
            AuditLogger(
                jdbc,
                com.fasterxml.jackson.databind
                    .ObjectMapper(),
            )
        val userService = UserService(users, cache, props, audit)
        val localPasswordService = LocalPasswordService(users, userService, hasher, cache, audit, props)
        val workspaces = mockk<WorkspaceService>()
        every { workspaces.workspaceForLogin(any(), any(), any()) } returns null
        val jwtKey = ByteArray(32).also(SecureRandom()::nextBytes)
        val jwt = JwtService(JwtProperties(Base64.getEncoder().encodeToString(jwtKey)), props)
        val completion = MfaLoginCompletion(repository, workspaces, userService, jwt, audit, txManager)
        return MfaService(
            repository = repository,
            userRepository = users,
            authCache = cache,
            localPasswordService = localPasswordService,
            secretHasher = hasher,
            sealer = MfaSealer(TestMfaSupport.sealer),
            loginCompletion = completion,
            admissionLimiter = TestMfaSupport.permissiveLimiter,
            auditLogger = audit,
            authProperties = props,
            transactionManager = txManager,
            clock = clock,
        )
    }

    private fun passwordChangedAuditCount(userId: UUID): Int =
        checkNotNull(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM public.audit_log WHERE user_id = :id AND event = 'auth.password.changed'",
                mapOf("id" to userId),
                Int::class.javaObjectType,
            ),
        )

    private fun openChallengeCount(userId: UUID): Int =
        checkNotNull(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM public.member_mfa_challenges WHERE member_id = :id AND consumed_at IS NULL",
                mapOf("id" to userId),
                Int::class.javaObjectType,
            ),
        )

    private fun challengeCount(userId: UUID): Int =
        checkNotNull(
            jdbc.jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM public.member_mfa_challenges WHERE member_id = ?",
                Int::class.javaObjectType,
                userId,
            ),
        )

    private fun awaitBlockedBy(
        holderPid: Int,
        queryPattern: String,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        val sql =
            """
            SELECT EXISTS (
                SELECT 1 FROM pg_stat_activity
                WHERE wait_event_type = 'Lock' AND ? = ANY(pg_blocking_pids(pid))
                  AND query LIKE ?
            )
            """.trimIndent()
        while (System.nanoTime() < deadline) {
            if (SharedPostgres.ownerJdbc.queryForObject(sql, Boolean::class.javaObjectType, holderPid, queryPattern) == true) return
            Thread.sleep(25)
        }
        error("Waiting transaction never blocked on holder pid $holderPid")
    }

    private fun cleanupMember(memberId: UUID) {
        TransactionTemplate(txManager).executeWithoutResult {
            listOf("member_mfa_challenges", "member_mfa_enrollment_authorizations", "member_authenticators").forEach {
                jdbc.jdbcTemplate.update("DELETE FROM public.$it WHERE member_id = ?", memberId)
            }
            jdbc.jdbcTemplate.update("DELETE FROM public.audit_log WHERE user_id = ?", memberId)
            jdbc.jdbcTemplate.update("DELETE FROM public.users WHERE id = ?", memberId)
        }
    }

    private companion object {
        const val OLD_PASSWORD = "Initial-Forced-Password-1237!"
        const val NEW_PASSWORD_A = "Chosen-Password-Alpha-1237!"
        const val NEW_PASSWORD_B = "Chosen-Password-Bravo-1237!"
    }
}

package co.datapipelines.auth

import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.security.SecureRandom
import java.sql.DriverManager
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Real PostgreSQL proofs for C8 (#1237 r9):
 * 1. `purgeExpiredChallengesBatch` skips held rows (`FOR UPDATE SKIP LOCKED`) without waiting,
 *    preserving an uncommitted renewal while deleting unheld expired rows, and deletes the row
 *    once released and expired.
 * 2. `invalidateOpenChallenges` locks multi-row challenges in ascending `id` order: while blocked
 *    on row `a`, a third connection takes row `b` (`a < b`) with `FOR UPDATE NOWAIT`.
 */
class MfaPurgeAndLockOrderIntegrationTest {
    private val dataSource = SharedPostgres.dataSource()
    private val jdbc = NamedParameterJdbcTemplate(dataSource)
    private val txManager = DataSourceTransactionManager(dataSource)
    private val users = UserRepository(jdbc)
    private val repository = MfaRepository(jdbc)
    private val sealer = MfaSealer(TestMfaSupport.sealer)

    @Test
    fun `purge skips a held renewing setup without waiting, deletes unheld expired rows, and purges once released`() {
        // The purge counts rows across the whole table, which other suites also use on SharedPostgres.
        jdbc.jdbcTemplate.update("DELETE FROM public.member_mfa_challenges")
        val member = insertMember("purge-skip")
        val pool = Executors.newSingleThreadExecutor()
        try {
            val now = Instant.parse("2026-12-12T12:00:00Z")
            val (rawTxToken, renewedId, authId) = seedExpiringEnrollAndAuth(member.id, now)
            val seed = TotpEngine.generateBase32Seed()
            holdRenewalAndVerifyPurgeSkips(pool, member.id, renewedId, authId, MfaTokens.sha256Hex(rawTxToken), seed, now)

            challengeExists(renewedId) shouldBe true
            val service = createService { now.plusSeconds(10) }
            val step = TotpEngine.stepFor(now.plusSeconds(10))
            service
                .verifyEnrollment(rawTxToken, TotpEngine.codeAt(seed, step), null, null, null)
                .shouldBeInstanceOf<MfaService.VerifyResult.Verified>()

            assertSkippedRowDeletedAfterRelease(pool, member.id, now)
        } finally {
            pool.shutdownNow()
            cleanupMember(member.id)
        }
    }

    private fun seedExpiringEnrollAndAuth(
        memberId: UUID,
        now: Instant,
    ): Triple<String, UUID, UUID> {
        val rawTxToken = MfaTokens.generateOpaqueToken()
        val renewedId = UUID.randomUUID()
        repository.insertChallenge(
            id = renewedId,
            tokenDigest = MfaTokens.sha256Hex(rawTxToken),
            memberId = memberId,
            purpose = MfaChallengePurpose.LOGIN_ENROLL,
            loginMethod = LoginMethod.OIDC,
            provider = "test",
            primaryAuthenticatedAt = now.minusSeconds(305),
            returnTo = MfaLoginCompletion.DASHBOARD_PATH,
            handoffId = null,
            pendingSecretSealed = null,
            pendingEncryptionKeyVersion = null,
            authorizedFactorEpoch = null,
            maxAttempts = MfaTokens.MAX_CHALLENGE_ATTEMPTS,
            createdAt = now.minusSeconds(305),
            expiresAt = now.minusSeconds(5),
        )
        val authId = UUID.randomUUID()
        repository.insertEnrollmentAuthorization(
            id = authId,
            tokenDigest = MfaTokens.sha256Hex("auth-$authId"),
            memberId = memberId,
            issuedBy = null,
            issuedVia = MfaService.ISSUED_VIA_HOST_BOOTSTRAP,
            createdAt = now.minusSeconds(60),
            expiresAt = now.plusSeconds(840),
        )
        return Triple(rawTxToken, renewedId, authId)
    }

    @Suppress("LongParameterList")
    private fun holdRenewalAndVerifyPurgeSkips(
        pool: java.util.concurrent.ExecutorService,
        memberId: UUID,
        renewedId: UUID,
        authId: UUID,
        txDigest: String,
        seed: String,
        now: Instant,
    ) {
        val sealed = sealer.seal(memberId, seed)
        TransactionTemplate(txManager).executeWithoutResult {
            repository.findChallengeForUpdate(txDigest).shouldNotBeNull()
            repository.bindPendingEnrollmentSeed(
                challengeId = renewedId,
                enrollmentAuthId = authId,
                pendingSecretSealed = sealed.ciphertext,
                pendingEncryptionKeyVersion = sealed.keyVersion,
                newExpiresAt = now.plusSeconds(300),
            ) shouldBe true

            // Only the held renewing row exists: purge returns 0 without waiting.
            pool.submit(Callable { repository.purgeExpiredChallengesBatch(now, 100) }).get(3, TimeUnit.SECONDS) shouldBe 0

            // Insert a committed unheld expired row on a separate connection; purge deletes it while still skipping renewedId.
            val unheldId =
                pool
                    .submit(
                        Callable {
                            TestMfaSupport.insertSeededChallenge(
                                repository,
                                memberId,
                                MfaChallengePurpose.LOGIN_ENROLL,
                                null,
                                null,
                                now.minusSeconds(400),
                                now.minusSeconds(10),
                            )
                        },
                    ).get(3, TimeUnit.SECONDS)
            pool.submit(Callable { repository.purgeExpiredChallengesBatch(now, 100) }).get(3, TimeUnit.SECONDS) shouldBe 1
            pool.submit(Callable { challengeExists(unheldId) }).get(3, TimeUnit.SECONDS) shouldBe false
        }
    }

    private fun assertSkippedRowDeletedAfterRelease(
        pool: java.util.concurrent.ExecutorService,
        memberId: UUID,
        now: Instant,
    ) {
        val skippedId =
            TestMfaSupport.insertSeededChallenge(
                repository,
                memberId,
                MfaChallengePurpose.LOGIN_CHALLENGE,
                null,
                null,
                now.minusSeconds(400),
                now.minusSeconds(20),
            )
        TransactionTemplate(txManager).executeWithoutResult {
            jdbc.jdbcTemplate.queryForObject(
                "SELECT id FROM public.member_mfa_challenges WHERE id = ? FOR UPDATE",
                UUID::class.java,
                skippedId,
            )
            pool.submit(Callable { repository.purgeExpiredChallengesBatch(now, 100) }).get(3, TimeUnit.SECONDS) shouldBe 0
        }
        repository.purgeExpiredChallengesBatch(now, 100) shouldBe 1
        challengeExists(skippedId) shouldBe false
    }

    @Test
    fun `invalidateOpenChallenges locks rows in ascending id order so b stays free while waiting on a`() {
        val member = insertMember("lock-order")
        val pool = Executors.newSingleThreadExecutor()
        try {
            val now = Instant.parse("2026-12-12T12:00:00Z")
            val idA = UUID.fromString("00000000-0000-4000-8000-000000000001")
            val idB = UUID.fromString("ffffffff-ffff-4fff-8fff-ffffffffffff")
            insertChallengeWithId(idA, member.id, now)
            insertChallengeWithId(idB, member.id, now)

            DriverManager
                .getConnection(
                    SharedPostgres.postgres.jdbcUrl,
                    SharedPostgres.postgres.username,
                    SharedPostgres.postgres.password,
                ).use { connA ->
                    connA.autoCommit = false
                    val holderPid = backendPid(connA)
                    lockChallengeForUpdate(connA, idA, nowait = false)

                    val invalidator = pool.submit(Callable { repository.invalidateOpenChallenges(member.id, now) })
                    awaitBlockedBy(holderPid, "%member_mfa_challenges%")
                    assertRowFreeWithNowait(idB)

                    connA.commit()
                    invalidator.get(10, TimeUnit.SECONDS) shouldBe 2
                }

            consumedCount(idA, idB) shouldBe 2
        } finally {
            pool.shutdownNow()
            cleanupMember(member.id)
        }
    }

    private fun backendPid(conn: java.sql.Connection): Int =
        conn.createStatement().use { st ->
            st.executeQuery("SELECT pg_backend_pid()").use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }

    private fun lockChallengeForUpdate(
        conn: java.sql.Connection,
        id: UUID,
        nowait: Boolean,
    ) {
        val suffix = if (nowait) "FOR UPDATE NOWAIT" else "FOR UPDATE"
        conn.prepareStatement("SELECT id FROM public.member_mfa_challenges WHERE id = ? $suffix").use { ps ->
            ps.setObject(1, id)
            ps.executeQuery().use { rs -> rs.next() shouldBe true }
        }
    }

    private fun assertRowFreeWithNowait(id: UUID) {
        DriverManager
            .getConnection(SharedPostgres.postgres.jdbcUrl, SharedPostgres.postgres.username, SharedPostgres.postgres.password)
            .use { connB ->
                connB.autoCommit = false
                lockChallengeForUpdate(connB, id, nowait = true)
                connB.commit()
            }
    }

    private fun insertChallengeWithId(
        id: UUID,
        memberId: UUID,
        now: Instant,
    ) {
        repository.insertChallenge(
            id = id,
            tokenDigest = MfaTokens.sha256Hex("ordered-$id-${UUID.randomUUID()}"),
            memberId = memberId,
            purpose = MfaChallengePurpose.LOGIN_ENROLL,
            loginMethod = LoginMethod.OIDC,
            provider = "test",
            primaryAuthenticatedAt = now,
            returnTo = MfaLoginCompletion.DASHBOARD_PATH,
            handoffId = null,
            pendingSecretSealed = null,
            pendingEncryptionKeyVersion = null,
            authorizedFactorEpoch = null,
            maxAttempts = MfaTokens.MAX_CHALLENGE_ATTEMPTS,
            createdAt = now,
            expiresAt = now.plusSeconds(300),
        )
    }

    private fun insertMember(prefix: String): User {
        val suffix = UUID.randomUUID().toString().take(8)
        return users.insertHumanFixture("$prefix-$suffix@example.test", "Member", null, "test", "$prefix-$suffix", isAdmin = false)
    }

    private fun challengeExists(id: UUID): Boolean =
        jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM public.member_mfa_challenges WHERE id = :id)",
            mapOf("id" to id),
            Boolean::class.javaObjectType,
        ) == true

    private fun consumedCount(
        idA: UUID,
        idB: UUID,
    ): Int =
        checkNotNull(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM public.member_mfa_challenges WHERE id IN (:a, :b) AND consumed_at IS NOT NULL",
                mapOf("a" to idA, "b" to idB),
                Int::class.javaObjectType,
            ),
        )

    private fun createService(clock: () -> Instant): MfaService {
        val props = AuthProperties()
        val cache = AuthCache(props)
        val audit = mockk<AuditLogger>(relaxUnitFun = true)
        val workspaces = mockk<WorkspaceService>()
        every { workspaces.workspaceForLogin(any(), any(), any()) } returns null
        val jwtKey = ByteArray(32).also(SecureRandom()::nextBytes)
        val jwt = JwtService(JwtProperties(Base64.getEncoder().encodeToString(jwtKey)), props)
        val userService = UserService(users, cache, props, audit)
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
            authProperties = props,
            transactionManager = txManager,
            clock = clock,
        )
    }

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
            jdbc.jdbcTemplate.update("DELETE FROM public.users WHERE id = ?", memberId)
        }
    }
}

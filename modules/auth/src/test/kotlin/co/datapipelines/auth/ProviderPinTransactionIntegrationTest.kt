package co.datapipelines.auth

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.verify
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ProviderPinTransactionIntegrationTest {
    private val fixture = lazy { ProviderPinFixture("provider_pin_tx_1293", spyRepositories = true) }
    private val fx by fixture

    @AfterAll
    fun close() {
        if (fixture.isInitialized()) fx.close()
    }

    @Test
    fun `P11 - MFA resolves the workspace with no lock transaction or pool checkout`() {
        val provider = fx.provider()
        val member = fx.member(provider)
        val raw = fx.rawTx(fx.callbackFor(provider, member))
        every { fx.workspaces.workspaceForLogin(memberWithId(member.id), any(), LoginMethod.OIDC) } answers {
            TransactionSynchronizationManager.isActualTransactionActive() shouldBe false
            fx.pool.hikariPoolMXBean.activeConnections shouldBe 0
            null
        }

        val completed = fx.completeChallenge(raw, member.id).shouldBeInstanceOf<MfaService.VerifyResult.Verified>()

        verify(exactly = 1) { fx.workspaces.workspaceForLogin(memberWithId(member.id), member.email, LoginMethod.OIDC) }
        fx
            .present(completed.session.jwt)
            .principal
            .shouldNotBeNull()
            .providerPin shouldBe ProviderPin(provider.id, provider.revision)
        fx.loginSuccesses(member.id) shouldBe 1
    }

    @Test
    fun `P12 - eight provider callbacks complete on a two-connection pool`() {
        ProviderPinFixture("provider_pin_fanout_1293", poolSize = 2, spyRepositories = true).use { pooled ->
            val provider = pooled.provider()
            val members = List(CALLBACKS) { pooled.member(provider) }
            val reads = AtomicInteger()
            val firstTwo = CountDownLatch(2)
            every { pooled.providers.findProviderByIdForShare(provider.id) } answers {
                val row = callOriginal()
                if (reads.incrementAndGet() <= 2) {
                    firstTwo.countDown()
                    check(firstTwo.await(BOUND_SECONDS, TimeUnit.SECONDS))
                }
                row
            }
            val responses = raceCallbacks { index -> pooled.callbackFor(provider, members[index]) }
            responses.size shouldBe CALLBACKS
            responses.forEach { response ->
                response.redirectedUrl shouldBe "/auth/mfa/challenge"
                pooled.challenge(pooled.rawTx(response)).providerPin shouldBe ProviderPin(provider.id, provider.revision)
            }
            pinnedChallenges(pooled, provider) shouldBe CALLBACKS
        }
    }

    @Test
    fun `P13 - a lost first-login insert leaves its caller transaction usable`() {
        val provider = fx.provider()
        val email = "${UUID.randomUUID()}@pin.example"
        val subject = UUID.randomUUID().toString()
        val winner = UUID.randomUUID()
        val lookups = AtomicInteger()
        every { fx.users.findByEmail(email) } answers {
            if (lookups.incrementAndGet() == 1) {
                fx.owner.update(
                    "INSERT INTO public.users (id, email, display_name, provider, provider_subject) VALUES (?, ?, ?, ?, ?)",
                    winner,
                    email,
                    "Concurrent winner",
                    provider.registrationId,
                    subject,
                ) shouldBe 1
                null
            } else {
                callOriginal()
            }
        }

        fx.transactions.executeWithoutResult {
            val provisioned = fx.userService.findOrCreateByEmail(email, "Refreshed", null, provider.registrationId, subject)
            provisioned.user.id shouldBe winner
            provisioned.created shouldBe false
            fx.users
                .findById(winner)
                .shouldNotBeNull()
                .displayName shouldBe "Refreshed"
        }

        lookups.get() shouldBe 2
        fx.usersWithEmail(email) shouldBe 1
        fx.users
            .findById(winner)
            .shouldNotBeNull()
            .displayName shouldBe "Refreshed"
    }

    @Test
    fun `P13 - eight first callbacks for one address create one user and eight MFA challenges`() {
        ProviderPinFixture("provider_pin_first_login_1293", poolSize = 4).use { pooled ->
            val provider = pooled.provider()
            val email = "${UUID.randomUUID()}@pin.example"
            val subject = UUID.randomUUID().toString()
            val responses =
                raceCallbacks {
                    pooled.callback(provider.registrationId, email, provider.id.toString(), provider.revision.toString(), subject)
                }
            responses.size shouldBe CALLBACKS
            responses.forEach { response ->
                response.redirectedUrl shouldBe "/auth/mfa/enroll"
                pooled.challenge(pooled.rawTx(response)).providerPin shouldBe ProviderPin(provider.id, provider.revision)
            }
            pooled.usersWithEmail(email) shouldBe 1
            pooled.challengesOf(email) shouldBe CALLBACKS
        }
    }

    @Test
    fun `P13 - a provider subject already linked to another email still fails the insert`() {
        val provider = fx.provider()
        val member = fx.member(provider)
        val email = "${UUID.randomUUID()}@pin.example"

        val refused =
            shouldThrow<DuplicateKeyException> {
                fx.transactions.executeWithoutResult {
                    fx.userService.findOrCreateByEmail(email, "Second email", null, provider.registrationId, member.providerSubject)
                }
            }

        refused.mostSpecificCause.shouldBeInstanceOf<SQLException>().sqlState shouldBe "23505"
        fx.usersWithEmail(email) shouldBe 0
        fx.usersWithEmail(member.email) shouldBe 1
    }

    @Test
    fun `P14 - a provider revision change during workspace resolution refuses completion before protected writes`() {
        val provider = fx.provider()
        val member = fx.member(provider)
        val raw = fx.rawTx(fx.callbackFor(provider, member))
        fx.owner.update("UPDATE public.users SET new_user_notice_pending = TRUE WHERE id = ?", member.id) shouldBe 1
        val before = completionFields(member.id)
        every { fx.workspaces.workspaceForLogin(memberWithId(member.id), any(), LoginMethod.OIDC) } answers {
            fx.advance(provider) shouldBe 1
            null
        }

        val refused = shouldThrow<SessionInvalidException> { fx.completeChallenge(raw, member.id) }

        refused.code shouldBe AuthErrorCodes.SESSION_INVALID
        verify(exactly = 1) { fx.workspaces.workspaceForLogin(memberWithId(member.id), member.email, LoginMethod.OIDC) }
        fx.loginSuccesses(member.id) shouldBe 0
        completionFields(member.id) shouldBe before
    }

    @Test
    fun `P15 a - a failed challenge insert rolls back first-login provisioning`() {
        val provider = fx.provider()
        val email = "${UUID.randomUUID()}@pin.example"
        every {
            fx.mfaRepository.insertChallenge(
                any(),
                any(),
                any(),
                any(),
                any(),
                eq(provider.registrationId),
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
        } throws IllegalStateException("challenge insert refused by test")

        val failure =
            shouldThrow<IllegalStateException> {
                fx.callback(provider.registrationId, email, provider.id.toString(), provider.revision.toString())
            }

        failure.message shouldBe "challenge insert refused by test"
        fx.usersWithEmail(email) shouldBe 0
        fx.challengesOf(email) shouldBe 0
    }

    @Test
    fun `P15 b - an identity mismatch commits only its denial audit`() {
        val provider = fx.provider()
        val member = fx.member(provider)
        val before = fx.users.findById(member.id)
        val response = fx.callback(provider.registrationId, member.email, provider.id.toString(), provider.revision.toString())

        response.redirectedUrl shouldBe "/login?error=identity_mismatch"
        val audits =
            fx.owner.queryForObject(
                "SELECT count(*) FROM public.audit_log WHERE event = 'auth.login.identity_mismatch' AND user_id = ?",
                Int::class.java,
                member.id,
            )
        audits shouldBe 1
        fx.users.findById(member.id) shouldBe before
        fx.challengesOf(member.email) shouldBe 0
    }

    @Test
    fun `P16 - read-through cache revalidates a user cached between the identity update and commit`() {
        val provider = fx.provider()
        val member = fx.member(provider)
        val ownerUsers = UserRepository(NamedParameterJdbcTemplate(requireNotNull(fx.owner.dataSource)))
        val reads = AtomicInteger()
        val load: (UUID) -> User? = { id ->
            reads.incrementAndGet()
            ownerUsers.findById(id)
        }
        val observed = AtomicBoolean()
        every { fx.users.findById(member.id) } answers {
            if (observed.compareAndSet(false, true)) {
                TransactionSynchronizationManager.isActualTransactionActive() shouldBe true
                fx.authCache
                    .user(member.id, load)
                    .shouldNotBeNull()
                    .displayName shouldBe member.displayName
            }
            callOriginal()
        }

        val response =
            fx.callback(
                provider.registrationId,
                member.email,
                provider.id.toString(),
                provider.revision.toString(),
                member.providerSubject,
                "Renamed",
            )

        response.redirectedUrl shouldBe "/auth/mfa/challenge"
        reads.get() shouldBe 1
        fx.authCache
            .user(member.id, load)
            .shouldNotBeNull()
            .displayName shouldBe "Renamed"
        reads.get() shouldBe 2
    }

    private fun io.mockk.MockKMatcherScope.memberWithId(id: UUID): User = match { it.id == id }

    private fun completionFields(id: UUID) =
        fx.owner.queryForMap("SELECT last_login_at, new_user_notice_pending FROM public.users WHERE id = ?", id)

    private fun pinnedChallenges(
        fixture: ProviderPinFixture,
        provider: AuthProviderRow,
    ): Int? =
        fixture.owner.queryForObject(
            "SELECT count(*) FROM public.member_mfa_challenges WHERE provider_id = ? AND provider_revision = ?",
            Int::class.java,
            provider.id,
            provider.revision,
        )

    private fun <T> raceCallbacks(callback: (Int) -> T): List<T> =
        Executors.newFixedThreadPool(CALLBACKS).use { executor ->
            val ready = CountDownLatch(CALLBACKS)
            val start = CountDownLatch(1)
            val responses =
                List(CALLBACKS) { index ->
                    CompletableFuture.supplyAsync({
                        ready.countDown()
                        check(start.await(BOUND_SECONDS, TimeUnit.SECONDS))
                        callback(index)
                    }, executor)
                }
            check(ready.await(BOUND_SECONDS, TimeUnit.SECONDS))
            start.countDown()
            CompletableFuture.allOf(*responses.toTypedArray()).get(BOUND_SECONDS, TimeUnit.SECONDS)
            responses.map { it.join() }
        }

    private companion object {
        const val CALLBACKS = 8
        const val BOUND_SECONDS = 10L
    }
}

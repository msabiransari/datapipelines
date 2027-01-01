package co.datapipelines.application.transition

import co.datapipelines.application.SharedPostgres
import co.datapipelines.auth.oauth.OauthRevocationRepository
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.authorization.WriteAdmissionOutcome
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/**
 * The receipts a logout or a factor change leaves are completed by the maintenance tick over real PostgreSQL (#1239 §A.4):
 * derived credentials close through the fences, admitted writes finish first, and nothing outside the sign-in is touched.
 */
class OauthClosureWorkerIntegrationTest {
    private fun maintenance(
        f: TransitionFixture,
        seed: SignInLineageSeed,
        limits: OauthClosureLimits = OauthClosureLimits(),
    ) = f.assembly.oauthMaintenance(listOf(seed.revocations), limits)

    @Test
    fun `a logout closes everything its sign-in produced and leaves the person's other sign-in and services alone`() {
        onCleanFixture { f ->
            val seed = SignInLineageSeed(f.jdbc)
            val ended = seed.signIn()
            val other = seed.signIn()
            val child = seed.codeChild(ended)
            val authority = seed.authority(ended)
            val consent = seed.consent(ended, authority)
            val kept = seed.codeChild(other)
            val service = OauthClosureSeed()
            val receipt = seed.signOut(ended)
            seed.receipt(receipt)["state"] shouldBe "PENDING"
            seed.familyState(child) shouldBe "OPEN:-"

            maintenance(f, seed).runOnce() shouldBe OauthClosureReport(settled = 1)

            seed.familyState(child) shouldBe "CLOSED:sign_in_closed"
            seed.familyState(consent) shouldBe "CLOSED:sign_in_closed"
            seed.authorityState(authority) shouldBe "ENDED:sign_in_closed"
            seed.receipt(receipt) shouldBe mapOf("state" to "SETTLED", "attempts" to 1, "lease_id" to null)
            seed.familyState(kept) shouldBe "OPEN:-"
            service.family()["state"] shouldBe "OPEN"
            service.grantState() shouldBe "ACTIVE"
            f.count("oauth_revocation_targets", "revocation_id = '$receipt' AND settled_at IS NOT NULL") shouldBe 3
            mapOf("code_child" to child, "consent" to consent, "origin_authority" to authority).forEach { (kind, id) ->
                StoredOauthClosures.systemFamily(SharedPostgres.ownerJdbc, kind, id.toString())
            }
            maintenance(f, seed).runOnce() shouldBe OauthClosureReport()
        }
    }

    @Test
    fun `a write admitted before the logout finishes first and the receipt settles on a later tick`() {
        onCleanFixture { f ->
            val seed = SignInLineageSeed(f.jdbc)
            val signIn = seed.signIn()
            val child = seed.codeChild(signIn)
            val fence = OauthFences.codeChild("system", child).fenceTargets("system").single()
            val write = f.admit("held", extraFences = setOf(fence)).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>().record
            val receipt = seed.signOut(signIn)

            maintenance(f, seed).runOnce() shouldBe OauthClosureReport(deferred = 1)
            seed.familyState(child) shouldBe "CLOSED:sign_in_closed"
            f.admit("late", extraFences = setOf(fence)) shouldBe WriteAdmissionOutcome.Denied(reason = "fence_closed")
            seed.receipt(receipt).let {
                it["state"] shouldBe "PENDING"
                it["lease_id"] shouldBe null
            }
            maintenance(f, seed).runOnce() shouldBe OauthClosureReport()

            f.writer.commit(write.decisionId)
            f.expediteAll()
            f.runtime.tick()
            seed.expedite()
            maintenance(f, seed).runOnce() shouldBe OauthClosureReport(settled = 1)
            seed.receipt(receipt)["state"] shouldBe "SETTLED"
        }
    }

    @Test
    fun `a factor change closes what older epochs produced and keeps the new epoch`() {
        onCleanFixture { f ->
            val seed = SignInLineageSeed(f.jdbc)
            val old = seed.signIn(epoch = 1)
            val oldChild = seed.codeChild(old, epoch = 1)
            val oldAuthority = seed.authority(old)
            val receipt = seed.factorChanged(newEpoch = 2)
            val current = seed.signIn(epoch = 2)
            val currentChild = seed.codeChild(current, epoch = 2)
            val currentAuthority = seed.authority(current)

            maintenance(f, seed).runOnce() shouldBe OauthClosureReport(settled = 1)

            seed.familyState(oldChild) shouldBe "CLOSED:factor_changed"
            seed.authorityState(oldAuthority) shouldBe "ENDED:factor_changed"
            seed.familyState(currentChild) shouldBe "OPEN:-"
            seed.authorityState(currentAuthority) shouldBe "LIVE:-"
            seed.receipt(receipt)["state"] shouldBe "SETTLED"
        }
    }

    @Test
    fun `more credentials than one batch holds are closed across batches and turns under one receipt`() {
        onCleanFixture { f ->
            val seed = SignInLineageSeed(f.jdbc)
            val signIn = seed.signIn()
            val children = List(OauthClosureCommand.MAX_TARGETS * 2 + 1) { seed.codeChild(signIn) }
            val receipt = seed.signOut(signIn)
            val oneBatch = OauthClosureLimits(batchesPerReceipt = 1)

            maintenance(f, seed, oneBatch).runOnce() shouldBe OauthClosureReport(deferred = 1)
            children.count { seed.familyState(it) == "CLOSED:sign_in_closed" } shouldBe OauthClosureCommand.MAX_TARGETS
            seed.receipt(receipt)["state"] shouldBe "PENDING"

            seed.expedite()
            maintenance(f, seed).runOnce() shouldBe OauthClosureReport(settled = 1)
            children.count { seed.familyState(it) == "CLOSED:sign_in_closed" } shouldBe children.size
            f.count("oauth_revocation_targets", "revocation_id = '$receipt'") shouldBe children.size
            f.count("oauth_revocations", "state = 'SETTLED'") shouldBe 1
        }
    }

    @Test
    fun `a receipt waits for a credential that another unfinished receipt already closed`() {
        onCleanFixture { f ->
            val seed = SignInLineageSeed(f.jdbc)
            val signIn = seed.signIn()
            val child = seed.codeChild(signIn)
            val fence = OauthFences.codeChild("system", child).fenceTargets("system").single()
            f.admit("held", extraFences = setOf(fence)).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            val logout = seed.signOut(signIn)
            maintenance(f, seed).runOnce() shouldBe OauthClosureReport(deferred = 1)
            val change = seed.factorChanged(newEpoch = 2)
            change shouldNotBe logout

            maintenance(f, seed).due(change)

            seed.receipt(change)["state"] shouldBe "PENDING"
            f.count("oauth_revocation_targets", "revocation_id = '$change' AND target_id = '$child'") shouldBe 1
            seed.familyState(child) shouldBe "CLOSED:sign_in_closed"
        }
    }

    @Test
    fun `a finished logout is completed at once and only its own receipt is worked`() {
        onCleanFixture { f ->
            val seed = SignInLineageSeed(f.jdbc)
            val first = seed.signIn()
            val second = seed.signIn()
            val firstChild = seed.codeChild(first)
            val secondChild = seed.codeChild(second)
            seed.signOut(first)
            val receipt = seed.signOut(second)

            maintenance(f, seed).due(receipt)
            seed.familyState(secondChild) shouldBe "CLOSED:sign_in_closed"
            seed.receipt(receipt)["state"] shouldBe "SETTLED"
            seed.familyState(firstChild) shouldBe "OPEN:-"
            maintenance(f, seed).due(UUID.randomUUID())
            seed.familyState(firstChild) shouldBe "OPEN:-"
        }
    }

    @Test
    fun `an instance that died holding a receipt loses it when its lease ends`() {
        onCleanFixture { f ->
            val seed = SignInLineageSeed(f.jdbc)
            val signIn = seed.signIn()
            seed.codeChild(signIn)
            val receipt = seed.signOut(signIn)
            seed.revocations
                .lease(1, Duration.ofMinutes(1))
                .single()
                .receiptId shouldBe receipt
            maintenance(f, seed).runOnce() shouldBe OauthClosureReport()
            SharedPostgres.ownerJdbc.update(
                "UPDATE public.oauth_revocations SET lease_until = clock_timestamp() - INTERVAL '1 second', " +
                    "next_attempt_at = clock_timestamp() - INTERVAL '1 second' WHERE id = ?",
                receipt,
            ) shouldBe 1
            maintenance(f, seed).runOnce() shouldBe OauthClosureReport(settled = 1)
        }
    }

    @Test
    fun `what an instance closed before it died is settled by another one after its lease`() {
        onCleanFixture { f ->
            val seed = SignInLineageSeed(f.jdbc)
            val signIn = seed.signIn()
            val child = seed.codeChild(signIn)
            val fence = OauthFences.codeChild("system", child).fenceTargets("system").single()
            val receipt = seed.signOut(signIn)
            val dying = OauthRevocationRepository(FailingSettlement(f.dataSource), OauthSide.SYSTEM)
            val first = f.assembly.oauthMaintenance(listOf(dying), OauthClosureLimits(lease = SHORT_LEASE))
            shouldThrow<InstanceDied> { first.runOnce() }

            seed.familyState(child) shouldBe "CLOSED:sign_in_closed"
            f.fence(fence)["closed"] shouldBe true
            val held = lease(receipt)
            held.owner.shouldNotBeNull()
            (requireNotNull(held.until) > TransitionFixture.databaseNow()) shouldBe true
            val second = maintenance(f, seed)
            second.runOnce() shouldBe OauthClosureReport()
            lease(receipt) shouldBe held

            TransitionFixture.awaitDatabasePast(held.until)
            val taken = duringSettlement(receipt, held) { second.runOnce() shouldBe OauthClosureReport(settled = 1) }

            taken.owner shouldNotBe held.owner
            (requireNotNull(taken.until) > held.until) shouldBe true
            seed.receipt(receipt) shouldBe mapOf("state" to "SETTLED", "attempts" to 2, "lease_id" to null)
            f.count("write_transitions", "target_ref LIKE '%$child'") shouldBe 1
        }
    }

    /** Holds the receipt's targets, so the instance that runs [work] stops while it owns the receipt; returns that lease. */
    private fun duringSettlement(
        receipt: UUID,
        before: Lease,
        work: () -> Unit,
    ): Lease =
        requireNotNull(SharedPostgres.ownerJdbc.dataSource).connection.use { holder ->
            holder.autoCommit = false
            holder.createStatement().use { it.execute("LOCK TABLE public.oauth_revocation_targets IN ACCESS EXCLUSIVE MODE") }
            val running = CompletableFuture.runAsync(work)
            val taken = generateSequence { lease(receipt).also { Thread.sleep(POLL_MILLIS) } }.first { it != before || running.isDone }
            holder.commit()
            running.get(WAIT_SECONDS, TimeUnit.SECONDS)
            taken
        }

    private data class Lease(
        val owner: UUID?,
        val until: Instant?,
    )

    private fun lease(receipt: UUID): Lease =
        requireNotNull(
            SharedPostgres.ownerJdbc.queryForObject(
                "SELECT lease_id, lease_until FROM public.oauth_revocations WHERE id = ?",
                { rs, _ ->
                    Lease(rs.getObject("lease_id", UUID::class.java), rs.getObject("lease_until", OffsetDateTime::class.java)?.toInstant())
                },
                receipt,
            ),
        )

    private class InstanceDied : Error("the instance died before it could settle or release")

    /** Its instance dies when it is about to settle what it closed. */
    private class FailingSettlement(
        source: DataSource,
    ) : NamedParameterJdbcTemplate(source) {
        override fun update(
            sql: String,
            paramMap: MutableMap<String, *>,
        ): Int = if ("SET settled_at" in sql) throw InstanceDied() else super.update(sql, paramMap)
    }

    @Test
    fun `without an active runtime nothing is touched and the receipt waits`() {
        onCleanFixture { f ->
            val seed = SignInLineageSeed(f.jdbc)
            val signIn = seed.signIn()
            val child = seed.codeChild(signIn)
            val receipt = seed.signOut(signIn)
            val inactive = OauthClosureMaintenance.inactive()
            inactive.isActive shouldBe false
            inactive.runOnce() shouldBe OauthClosureReport()
            inactive.due(receipt)
            seed.familyState(child) shouldBe "OPEN:-"
            seed.receipt(receipt)["attempts"] shouldBe 0
        }
    }

    private companion object {
        val SHORT_LEASE: Duration = Duration.ofSeconds(2)
        const val POLL_MILLIS = 20L
        const val WAIT_SECONDS = 15L
    }
}

package co.datapipelines.application.transition

import co.datapipelines.application.SharedPostgres
import co.datapipelines.auth.oauth.OauthRevocationRepository
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.auth.oauth.OauthTargetKind
import co.datapipelines.auth.oauth.OauthTrigger
import co.datapipelines.authorization.TransitionError
import co.datapipelines.authorization.TransitionOutcome
import co.datapipelines.authorization.TransitionProof
import co.datapipelines.authorization.TransitionProofKind
import co.datapipelines.authorization.WriteAdmissionOutcome
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The private OAuth closure over real PostgreSQL (#1239 §A.4): fences, tombstones, receipts and #1286's own recovery.
 * Everything asserted is read back from the tables.
 */
class OauthClosureIntegrationTest {
    private fun closures(f: TransitionFixture) = f.assembly.oauthClosures(OauthRevocationRepository(f.jdbc, OauthSide.SYSTEM))

    private fun familyFence(seed: OauthClosureSeed) = OauthFences.service("system", seed.familyId).fenceTargets("system").single()

    @Test
    fun `a revocation closes the fence and its rows at once and settles after the admitted write did`() {
        onCleanFixture { f ->
            val seed = OauthClosureSeed()
            val fence = familyFence(seed)
            val write = f.admit("before", extraFences = setOf(fence)).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>().record
            val closed = closures(f).begin(seed.revoke("one")).shouldBeInstanceOf<OauthClosureOutcome.Closed>()

            closed.settled shouldBe false
            f.fence(fence)["closed"] shouldBe true
            seed.family() shouldBe mapOf("state" to "CLOSED", "close_cause" to "token_revoked", "revision" to 2L)
            seed.grantState() shouldBe "REVOKED"
            seed.receiptState(closed.receiptId) shouldBe "PENDING"
            val transition = closed.transitionIds.single()
            f.count("write_transition_decisions", "transition_id = '$transition' AND decision_id = '${write.decisionId}'") shouldBe 1
            f.admit("after", extraFences = setOf(fence)) shouldBe WriteAdmissionOutcome.Denied(reason = "fence_closed")

            f.writer.commit(write.decisionId)
            f.expediteAll()
            f.runtime.tick().transitionsCompleted shouldBe 1
            val retried = closures(f).begin(seed.revoke("one")).shouldBeInstanceOf<OauthClosureOutcome.Closed>()
            retried shouldBe closed.copy(settled = true)
            seed.receiptState(closed.receiptId) shouldBe "SETTLED"
            f.fence(fence)["closed"] shouldBe true
        }
    }

    @Test
    fun `a revocation with no write in flight settles in the call`() {
        onCleanFixture { f ->
            val seed = OauthClosureSeed()
            val closed = closures(f).begin(seed.revoke("idle")).shouldBeInstanceOf<OauthClosureOutcome.Closed>()
            closed.settled shouldBe true
            seed.receiptState(closed.receiptId) shouldBe "SETTLED"
            f.count("write_transitions", "transition_id = '${closed.transitionIds.single()}' AND state = 'completed'") shouldBe 1
            StoredOauthClosures.systemFamily(SharedPostgres.ownerJdbc, "service", seed.familyId.toString())

            closures(f).begin(seed.retireKey("idle-key")).shouldBeInstanceOf<OauthClosureOutcome.Closed>().settled shouldBe true
            StoredOauthClosures.systemKey(SharedPostgres.ownerJdbc, seed.kid)
        }
    }

    @Test
    fun `the stored transition names the executor, carries no proof and answers no public status or completion`() {
        onCleanFixture { f ->
            val seed = OauthClosureSeed()
            val closed = closures(f).begin(seed.revoke("hidden")).shouldBeInstanceOf<OauthClosureOutcome.Closed>()
            val id = closed.transitionIds.single()
            f.count(
                "write_transitions",
                "transition_id = '$id' AND proof_kind = 'oauth_internal' AND proof_digest IS NULL AND proof_expires_at IS NULL " +
                    "AND caller_kind = 'maintenance' AND caller_id = 'oauth-closure-system'",
            ) shouldBe 1
            TransitionProofKind.entries.forEach { kind ->
                val proof = TransitionProof(kind, "A".repeat(43), f.presenter(f.systemAdmin()))
                f.transitions
                    .status(id, proof)
                    .shouldBeInstanceOf<TransitionOutcome.Rejected>()
                    .error shouldBe TransitionError.NOT_FOUND
                f.transitions
                    .complete(id, proof)
                    .shouldBeInstanceOf<TransitionOutcome.Rejected>()
                    .error shouldBe TransitionError.NOT_FOUND
            }
            f.issuance.grants.shouldBeEmpty()
        }
    }

    @Test
    fun `a second cause joins the closed fence and both receipts settle with the first cause kept`() {
        onCleanFixture { f ->
            val seed = OauthClosureSeed()
            val fence = familyFence(seed)
            val write = f.admit("held", extraFences = setOf(fence)).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>().record
            val first = closures(f).begin(seed.revoke("first")).shouldBeInstanceOf<OauthClosureOutcome.Closed>()
            val replay = seed.revoke("replay", trigger = OauthTrigger.CODE_REPLAY, revision = 2)
            val second = closures(f).begin(replay).shouldBeInstanceOf<OauthClosureOutcome.Closed>()
            second.receiptId shouldNotBe first.receiptId
            second.settled shouldBe false
            f.count("write_transition_decisions", "decision_id = '${write.decisionId}'") shouldBe 2

            f.writer.commit(write.decisionId)
            f.expediteAll()
            f.runtime.tick()
            listOf(seed.revoke("first"), replay).forEach { command ->
                closures(f).begin(command).shouldBeInstanceOf<OauthClosureOutcome.Closed>().settled shouldBe true
            }
            seed.family()["close_cause"] shouldBe "token_revoked"
            f.fence(fence)["closed"] shouldBe true
        }
    }

    @Test
    fun `a receipt closed in batches stays pending until its last batch and then accepts no other target`() {
        onCleanFixture { f ->
            val seed = OauthClosureSeed()
            val second = seed.anotherFamily()
            val first = closures(f).begin(seed.revoke("batched", finalBatch = false)).shouldBeInstanceOf<OauthClosureOutcome.Closed>()
            first.settled shouldBe false
            seed.receiptState(first.receiptId) shouldBe "PENDING"
            f.count("oauth_revocation_targets", "revocation_id = '${first.receiptId}' AND settled_at IS NOT NULL") shouldBe 1

            val last = closures(f).begin(seed.revoke("batched", familyId = second)).shouldBeInstanceOf<OauthClosureOutcome.Closed>()
            last.receiptId shouldBe first.receiptId
            last.settled shouldBe true
            f.count("oauth_families", "id = '$second' AND state = 'CLOSED'") shouldBe 1
            closures(f).begin(seed.revoke("batched", familyId = seed.anotherFamily())) shouldBe
                OauthClosureOutcome.Refused(JdbcOauthClosureLedger.REASON_RECEIPT_FINISHED)
            closures(f).begin(seed.revoke("batched", finalBatch = false)).shouldBeInstanceOf<OauthClosureOutcome.Closed>()
        }
    }

    @Test
    fun `the same command key from another origin is refused and changes nothing`() {
        onCleanFixture { f ->
            val seed = OauthClosureSeed()
            closures(f).begin(seed.revoke("once")).shouldBeInstanceOf<OauthClosureOutcome.Closed>()
            closures(f).begin(seed.revoke("once", origin = "other")) shouldBe
                OauthClosureOutcome.Refused(TransitionCoordinator.REASON_DIGEST_MISMATCH)
            f.count("write_transitions") shouldBe 1
            f.count("oauth_revocation_targets") shouldBe 1
        }
    }

    @Test
    fun `a foreign client, a missing family and a moved revision are refused with nothing written`() {
        onCleanFixture { f ->
            val seed = OauthClosureSeed()
            val refusals =
                mapOf(
                    seed.revoke("foreign", clientId = UUID.randomUUID()) to JdbcOauthClosureLedger.REASON_TARGET_FOREIGN,
                    seed.revoke("missing", familyId = UUID.randomUUID()) to JdbcOauthClosureLedger.REASON_TARGET_MISSING,
                    seed.revoke("moved", revision = 7) to JdbcOauthClosureLedger.REASON_TARGET_MOVED,
                )
            refusals.forEach { (command, reason) ->
                closures(f).begin(command) shouldBe OauthClosureOutcome.Refused(reason)
                f.count("oauth_revocations", "id = '${command.receiptId}'") shouldBe 0
            }
            f.count("write_transitions") shouldBe 0
            f.count("write_fences") shouldBe 0
            seed.family()["state"] shouldBe "OPEN"
            seed.grantState() shouldBe "ACTIVE"
        }
    }

    @Test
    fun `retiring an issuer key closes the fence that every write of its grants names`() {
        onCleanFixture { f ->
            val seed = OauthClosureSeed()
            val fence = OauthFences.signingKey("system", OauthSide.SYSTEM.jwtType, seed.kid).fenceTargets("system").single()
            f.admit("signed", extraFences = setOf(fence)).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            val closed = closures(f).begin(seed.retireKey("retire")).shouldBeInstanceOf<OauthClosureOutcome.Closed>()
            closed.settled shouldBe false
            f.admit("late", extraFences = setOf(fence)) shouldBe WriteAdmissionOutcome.Denied(reason = "fence_closed")
            f.count("write_transitions", "action = 'authority.invalidate' AND authority_kind = 'binding'") shouldBe 1
            OauthRevocationRepository(f.jdbc, OauthSide.SYSTEM).targetsOf(closed.receiptId).single().kind shouldBe
                OauthTargetKind.SIGNING_KEY
        }
    }

    @Test
    fun `simultaneous retries of one command share one receipt and one transition`() {
        onCleanFixture { f ->
            val seed = OauthClosureSeed()
            val gate = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(RETRIES)
            try {
                val calls =
                    List(RETRIES) {
                        pool.submit(
                            Callable {
                                gate.await(WAIT_SECONDS, TimeUnit.SECONDS)
                                closures(f).begin(seed.revoke("race"))
                            },
                        )
                    }
                gate.countDown()
                val done = calls.map { it.get(WAIT_SECONDS, TimeUnit.SECONDS).shouldBeInstanceOf<OauthClosureOutcome.Closed>() }
                done.map { it.transitionIds.single() }.distinct() shouldHaveSize 1
                done.map { it.receiptId }.distinct() shouldHaveSize 1
            } finally {
                pool.shutdownNow()
            }
            f.count("write_transitions") shouldBe 1
            seed.family()["revision"] shouldBe 2L
        }
    }

    @Test
    fun `a leased receipt is not handed out twice and comes back after its release`() {
        onCleanFixture { f ->
            val seed = OauthClosureSeed()
            val fence = familyFence(seed)
            f.admit("waiting", extraFences = setOf(fence)).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            val closed = closures(f).begin(seed.revoke("leased")).shouldBeInstanceOf<OauthClosureOutcome.Closed>()
            SharedPostgres.ownerJdbc.update("DELETE FROM public.oauth_revocations WHERE id <> ? AND state = 'PENDING'", closed.receiptId)
            val repository = OauthRevocationRepository(f.jdbc, OauthSide.SYSTEM)
            val minute = Duration.ofMinutes(1)
            val leases = repository.lease(5, minute)
            leases.map { it.receiptId } shouldContainExactly listOf(closed.receiptId)
            repository.lease(5, minute).shouldBeEmpty()
            repository.release(leases.single(), Duration.ZERO, minute) shouldBe 1
            repository.release(leases.single(), Duration.ZERO, minute) shouldBe 0
            repository.lease(5, minute) shouldHaveSize 1
            repository.find(UUID.randomUUID()).shouldBeNull()
        }
    }

    private companion object {
        const val RETRIES = 4
        const val WAIT_SECONDS = 30L
    }
}

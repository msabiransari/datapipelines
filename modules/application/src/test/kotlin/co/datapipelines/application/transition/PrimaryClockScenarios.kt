package co.datapipelines.application.transition

import co.datapipelines.authorization.TransitionError
import co.datapipelines.authorization.TransitionOutcome
import co.datapipelines.authorization.TransitionProof
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.time.Duration
import java.util.UUID

/** #1286 D6: every time limit is judged by the metadata primary's clock; the tests wait on that clock and on no other. */
internal object PrimaryClockScenarios {
    private const val SOON_MS = 400L
    private val shortProof = WriteRecoveryLimits(proofTtl = Duration.ofMillis(SOON_MS * 2))

    fun expiredPinFails() {
        onCleanFixture { f ->
            val sid = UUID.randomUUID()
            val acting = TransitionFixture.sessionFence(UUID.randomUUID())
            f.applier.provision.set(setOf(acting))
            f.admit("w-1", sid = sid, subjectId = "operator-1")
            val approvedUntil = TransitionFixture.databaseNow().plusMillis(SOON_MS)
            f.transitions
                .begin(f.actingStart("act", sid, approvedUntil), f.browser(sid = sid, subjectId = "operator-1"))
                .shouldBeInstanceOf<TransitionOutcome.Pending>()
            f.writer.commit(f.lastDecision("w-1"))
            f.expediteAll()
            TransitionFixture.awaitDatabasePast(approvedUntil)
            f.runtime.tick().transitionsFailed shouldBe 1
            f.count("write_transitions", "state = 'failed' AND active_revision = 1 AND provisioned_fence_key IS NULL") shouldBe 1
            f.fence(TransitionFixture.sessionFence(sid))["closed"] shouldBe true
            f.applier.applied shouldHaveSize 0
        }
    }

    fun staleEvidenceDefers() {
        onCleanFixture { f ->
            f.eligibility.observedAge = TransitionFinalizer.EVIDENCE_BOUND.plusSeconds(1)
            val context = f.browser()
            val pending = f.transitions.begin(f.switchCommand(), context).shouldBeInstanceOf<TransitionOutcome.Pending>()
            val proof = f.proof(pending.proof.shouldNotBeNull(), context)
            f.runtime.tick().transitionsWaiting shouldBe 1
            f.transitions.complete(pending.transitionId, proof) shouldBe
                TransitionOutcome.Rejected(TransitionError.UNAVAILABLE, TransitionTimeRules.REASON_EVIDENCE_STALE)
            // An observation from the primary's future is no better.
            f.eligibility.observedAge = Duration.ofMinutes(-1)
            f.runtime.tick().transitionsWaiting shouldBe 1
            f.count("write_transitions", "state = 'pending'") shouldBe 1
            f.eligibility.observedAge = Duration.ZERO
            f.runtime.tick().transitionsCompleted shouldBe 1
        }
    }

    /** The proof passes the first check, then expires before the exchange locks, and then between its check and its write. */
    fun proofExpiresBeforeTheExchange() {
        val barriers: Map<String, (TransitionFixture, () -> Unit) -> Unit> =
            mapOf(
                "before the exchange transaction" to { f, wait -> f.eligibility.onGather = wait },
                "inside the exchange transaction" to { f, wait -> f.eligibility.onRecheck = wait },
            )
        barriers.forEach { (case, hold) ->
            onCleanFixture({ TransitionFixture(limits = shortProof) }) { f ->
                val (id, proof, expiresAt) = completedSwitch(f)
                val gathered = f.eligibility.gathers.get()
                hold(f) { TransitionFixture.awaitDatabasePast(expiresAt) }
                withClue(case) {
                    refuses(f, id, proof, TransitionError.INVALID_TOKEN, TransitionCoordinator.REASON_PROOF_EXPIRED)
                    // The first check let it through: the exchange itself refused.
                    f.eligibility.gathers.get() shouldBe gathered + 1
                }
            }
        }
    }

    fun exchangeRechecksPinsAndEvidence() {
        onCleanFixture { f ->
            val (id, proof) = completedSwitch(f)
            f.eligibility.observedAge = Duration.ofMinutes(1)
            refuses(f, id, proof, TransitionError.UNAVAILABLE, TransitionTimeRules.REASON_EVIDENCE_STALE)
            f.eligibility.observedAge = Duration.ZERO
            f.eligibility.validUntil = TransitionFixture.databaseNow()
            refuses(f, id, proof, TransitionError.CONTEXT_CHANGED, TransitionTimeRules.REASON_ELIGIBILITY_EXPIRED)
            f.eligibility.validUntil = null
            f.transitions.complete(id, proof).shouldBeInstanceOf<TransitionOutcome.Completed>()
        }
        onCleanFixture { f ->
            val sid = UUID.randomUUID()
            f.applier.provision.set(setOf(TransitionFixture.sessionFence(UUID.randomUUID())))
            val operator = f.browser(sid = sid, subjectId = "operator-1")
            val approvedUntil = TransitionFixture.databaseNow().plusSeconds(1)
            val started =
                f.transitions.begin(f.actingStart("act", sid, approvedUntil), operator).shouldBeInstanceOf<TransitionOutcome.Completed>()
            TransitionFixture.awaitDatabasePast(approvedUntil)
            val proof = f.proof(started.proof.shouldNotBeNull(), operator)
            refuses(f, started.transitionId, proof, TransitionError.CONTEXT_CHANGED, TransitionTimeRules.REASON_PIN_EXPIRED)
        }
    }

    private fun completedSwitch(f: TransitionFixture): Triple<UUID, TransitionProof, java.time.Instant> {
        val context = f.browser()
        val done = f.transitions.begin(f.switchCommand(), context).shouldBeInstanceOf<TransitionOutcome.Completed>()
        val issued = done.proof.shouldNotBeNull()
        return Triple(done.transitionId, f.proof(issued, context), issued.expiresAt)
    }

    private fun refuses(
        f: TransitionFixture,
        id: UUID,
        proof: TransitionProof,
        error: TransitionError,
        reason: String,
    ) {
        f.transitions.complete(id, proof) shouldBe TransitionOutcome.Rejected(error, reason)
        f.issuance.grants shouldHaveSize 0
        f.count("write_transitions", "exchanged_at IS NOT NULL") shouldBe 0
    }
}

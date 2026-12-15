package co.datapipelines.application.transition

import co.datapipelines.authorization.TransitionError
import co.datapipelines.authorization.TransitionOutcome
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf

/** #1286 D8: a domain adapter that throws is uncertainty; the caller's one proof and one exchange survive it. */
internal object AdapterFailureScenarios {
    private val finalizing: Map<String, (TransitionFixture, Boolean) -> Unit> =
        mapOf(
            "recheck" to { f, broken -> f.eligibility.recheckThrows = broken },
            "apply" to { f, broken -> f.applier.mode = if (broken) "throws" else "applied" },
        )

    fun beginKeepsTheProof() {
        for ((adapter, breakIt) in finalizing) {
            for (throughWorker in listOf(false, true)) {
                onCleanFixture { f ->
                    withClue("$adapter, recovered by ${if (throughWorker) "the worker" else "complete"}") {
                        breakIt(f, true)
                        val context = f.browser()
                        val pending = f.transitions.begin(f.switchCommand(), context).shouldBeInstanceOf<TransitionOutcome.Pending>()
                        val proof = f.proof(pending.proof.shouldNotBeNull(), context)
                        f.count("write_transitions", "state = 'pending'") shouldBe 1
                        breakIt(f, false)
                        if (throughWorker) f.runtime.tick().transitionsCompleted shouldBe 1
                        exchangesOnce(f, pending, proof)
                    }
                }
            }
        }
    }

    fun completeConsumesNothing() {
        // A pending transition whose finalization throws, then a completed one whose exchange throws.
        for ((adapter, breakIt) in finalizing) {
            onCleanFixture { f ->
                withClue("finalizing $adapter") {
                    f.eligibility.gatherUnavailable = true
                    val context = f.browser()
                    val pending = f.transitions.begin(f.switchCommand(), context).shouldBeInstanceOf<TransitionOutcome.Pending>()
                    val proof = f.proof(pending.proof.shouldNotBeNull(), context)
                    f.eligibility.gatherUnavailable = false
                    breakIt(f, true)
                    refusedAsUnavailable(f, pending, proof)
                    f.count("write_transitions", "state = 'pending'") shouldBe 1
                    breakIt(f, false)
                    exchangesOnce(f, pending, proof)
                }
            }
        }
        val exchanging: Map<String, (TransitionFixture, Boolean) -> Unit> =
            mapOf(
                "recheck" to { f, broken -> f.eligibility.recheckThrows = broken },
                "authorize" to { f, broken -> f.issuance.throws = broken },
            )
        for ((adapter, breakIt) in exchanging) {
            onCleanFixture { f ->
                withClue("exchanging $adapter") {
                    f.admit("w-1")
                    val context = f.browser()
                    val pending = f.transitions.begin(f.switchCommand(), context).shouldBeInstanceOf<TransitionOutcome.Pending>()
                    val proof = f.proof(pending.proof.shouldNotBeNull(), context)
                    f.writer.commit(f.lastDecision("w-1"))
                    f.expediteAll()
                    f.runtime.tick().transitionsCompleted shouldBe 1
                    breakIt(f, true)
                    refusedAsUnavailable(f, pending, proof)
                    breakIt(f, false)
                    exchangesOnce(f, pending, proof)
                }
            }
        }
    }

    private fun refusedAsUnavailable(
        f: TransitionFixture,
        pending: TransitionOutcome.Pending,
        proof: co.datapipelines.authorization.TransitionProof,
    ) {
        f.transitions.complete(pending.transitionId, proof) shouldBe
            TransitionOutcome.Rejected(TransitionError.UNAVAILABLE, TransitionRevalidator.REASON_ADAPTER_FAILED)
        f.issuance.grants shouldHaveSize 0
        f.count("write_transitions", "exchanged_at IS NOT NULL") shouldBe 0
    }

    private fun exchangesOnce(
        f: TransitionFixture,
        pending: TransitionOutcome.Pending,
        proof: co.datapipelines.authorization.TransitionProof,
    ) {
        f.transitions
            .complete(pending.transitionId, proof)
            .shouldBeInstanceOf<TransitionOutcome.Completed>()
            .credentialExchange shouldBe true
        f.transitions.complete(pending.transitionId, proof) shouldBe
            TransitionOutcome.Rejected(TransitionError.CONFLICT, TransitionCoordinator.REASON_ALREADY_EXCHANGED)
        f.issuance.grants shouldHaveSize 1
    }
}

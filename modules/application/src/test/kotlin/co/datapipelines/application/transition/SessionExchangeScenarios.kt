package co.datapipelines.application.transition

import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.TransitionAction
import co.datapipelines.authorization.TransitionError
import co.datapipelines.authorization.TransitionOutcome
import co.datapipelines.authorization.TransitionProof
import co.datapipelines.authorization.WriteFenceTargets
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.util.UUID

/** #1286 D1: a credential is exchanged only for a session that is still open at the epoch its transition gave it. */
internal object SessionExchangeScenarios {
    fun afterLogout() {
        onCleanFixture { f ->
            val context = f.browser()
            val done = f.transitions.begin(f.switchCommand(), context).shouldBeInstanceOf<TransitionOutcome.Completed>()
            f.transitions
                .begin(f.sessionCommand(TransitionAction.LOGOUT, "bye", expected = 2), f.browser(revision = 2, active = "tenant-2"))
                .shouldBeInstanceOf<TransitionOutcome.Terminated>()
            refusesExchange(f, done.transitionId, f.proof(done.proof!!, context))
        }
    }

    fun afterSecondSwitch() {
        onCleanFixture { f ->
            val context = f.browser()
            val first = f.transitions.begin(f.switchCommand(), context).shouldBeInstanceOf<TransitionOutcome.Completed>()
            val moved = f.browser(revision = 2, active = "tenant-2")
            val second =
                f.transitions
                    .begin(f.switchCommand("switch-2", expected = 2, target = "tenant-3"), moved)
                    .shouldBeInstanceOf<TransitionOutcome.Completed>()
            // The session is open, but at the second switch's epoch.
            f.fence(TransitionFixture.sessionFence()).let {
                it["closed"] shouldBe false
                it["epoch"] shouldBe 3L
            }
            refusesExchange(f, first.transitionId, f.proof(first.proof!!, context))
            f.transitions
                .complete(second.transitionId, f.proof(second.proof!!, moved))
                .shouldBeInstanceOf<TransitionOutcome.Completed>()
                .issuance!!
                .activeRevision shouldBe 3
        }
    }

    fun afterActingEnd() {
        onCleanFixture { f ->
            val operatorSid = UUID.randomUUID()
            val actingSid = UUID.randomUUID()
            f.applier.provision.set(setOf(TransitionFixture.sessionFence(actingSid)))
            val operator = f.browser(sid = operatorSid, subjectId = "operator-1")
            val started = f.transitions.begin(f.actingStart("act", operatorSid), operator).shouldBeInstanceOf<TransitionOutcome.Completed>()
            f.count(
                "write_transitions t JOIN write_fences f ON f.fence_key = t.provisioned_fence_key",
                "t.transition_id = '${started.transitionId}' AND f.epoch = 1 AND NOT f.closed",
            ) shouldBe 1
            f.applier.provision.set(emptySet())
            f.transitions
                .begin(
                    f.sessionCommand(TransitionAction.ACTING_END, "end", sid = actingSid),
                    f.browser(sid = actingSid, subjectId = "user-9", actorId = "operator-1"),
                ).shouldBeInstanceOf<TransitionOutcome.Terminated>()
            refusesExchange(f, started.transitionId, f.proof(started.proof!!, operator))
        }
    }

    /** None, two, a foreign namespace, the initiating session itself and an existing session are all refused. */
    fun actingStartNeedsOneNewSession() {
        val operatorSid = UUID.randomUUID()
        val taken = UUID.randomUUID()
        val provisions: Map<String, Set<FenceTarget>> =
            mapOf(
                "none" to emptySet(),
                "two" to setOf(TransitionFixture.sessionFence(UUID.randomUUID()), TransitionFixture.sessionFence(UUID.randomUUID())),
                "foreign namespace" to setOf(WriteFenceTargets.session("business:other", UUID.randomUUID())),
                "initiating session" to setOf(TransitionFixture.sessionFence(operatorSid)),
                "existing session" to setOf(TransitionFixture.sessionFence(taken)),
            )
        provisions.forEach { (case, provision) ->
            onCleanFixture { f ->
                f.store.provisionFences(listOf(f.digests.fenceKey(TransitionFixture.sessionFence(taken))))
                f.applier.provision.set(provision)
                withClue(case) {
                    f.transitions
                        .begin(f.actingStart("act", operatorSid), f.browser(sid = operatorSid, subjectId = "operator-1"))
                        .shouldBeInstanceOf<TransitionOutcome.Rejected>()
                        .error shouldBe TransitionError.CONTEXT_CHANGED
                    f.count("write_transitions", "state = 'failed' AND provisioned_fence_key IS NULL AND active_revision = 1") shouldBe 1
                    f.count("write_fences") shouldBe 2
                    f.fence(TransitionFixture.sessionFence(operatorSid))["closed"] shouldBe true
                }
            }
        }
    }

    private fun refusesExchange(
        f: TransitionFixture,
        transitionId: UUID,
        proof: TransitionProof,
    ) {
        f.transitions.complete(transitionId, proof) shouldBe
            TransitionOutcome.Rejected(TransitionError.CONTEXT_CHANGED, TransitionExchange.REASON_SESSION_CLOSED)
        f.issuance.grants shouldHaveSize 0
        f.count("write_transitions", "transition_id = '$transitionId' AND exchanged_at IS NULL") shouldBe 1
    }
}

/** Runs [block] on a fresh fixture over emptied tables, so that one test may hold several scenarios. */
internal fun onCleanFixture(
    fixture: () -> TransitionFixture = { TransitionFixture() },
    block: (TransitionFixture) -> Unit,
) {
    TransitionFixture.truncateAll()
    fixture().use(block)
}

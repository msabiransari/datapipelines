package co.datapipelines.application.transition

import co.datapipelines.authorization.AuthorityKind
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.TransitionAction
import co.datapipelines.authorization.TransitionError
import co.datapipelines.authorization.TransitionOutcome
import co.datapipelines.authorization.WriteAdmissionOutcome
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.util.UUID

/** #1286 D3: what a fresh reduction may do with a binding an earlier transition left closed. */
internal object ReductionTakeoverScenarios {
    private val binding = TransitionFixture.binding()
    private val fence = binding.fenceTarget(TransitionFixture.NAMESPACE)

    fun freshReductionTakesOver() {
        onCleanFixture { f ->
            f.applier.reopenByAction[TransitionAction.ACCESS_REDUCTION] = setOf(fence)
            val decision = f.admit("w-1").shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>().record
            val first = f.transitions.begin(f.reduction("first", binding), f.admin()).shouldBeInstanceOf<TransitionOutcome.Pending>()
            f.writer.commit(decision.decisionId)
            f.expediteAll()
            f.applier.mode = "changed"
            f.runtime.tick().transitionsFailed shouldBe 1
            closedAt(f, epoch = 2, holder = first.transitionId)

            f.applier.mode = "applied"
            f.transitions.begin(f.reduction("fresh", binding), f.admin()).shouldBeInstanceOf<TransitionOutcome.Completed>()
            f.fence(fence).let {
                it["closed"] shouldBe false
                it["epoch"] shouldBe 3L
                it["transition_id"].shouldBeNull()
            }
            f
                .admit("w-after")
                .shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
                .record
                .fenceEpochs[f.digests.fenceKey(fence)] shouldBe 3L
        }
    }

    fun completedRevocationIsNeverTakenOver() {
        onCleanFixture { f ->
            f.applier.reopenByAction[TransitionAction.ACCESS_REDUCTION] = setOf(fence)
            val revoked = f.transitions.begin(revocation(f), f.admin()).shouldBeInstanceOf<TransitionOutcome.Completed>()
            f.transitions
                .begin(f.reduction("fresh", binding), f.admin())
                .shouldBeInstanceOf<TransitionOutcome.Rejected>()
                .error shouldBe TransitionError.CONTEXT_CHANGED
            f.count("write_transitions", "state = 'failed' AND action = 'access.reduce'") shouldBe 1
            closedAt(f, epoch = 2, holder = revoked.transitionId)
        }
    }

    /** The holder is the failed reduction, but a completed revocation joined it: nobody may reopen the binding. */
    fun joinedRevocationKeepsTheFenceClosed() {
        onCleanFixture { f ->
            f.applier.reopenByAction[TransitionAction.ACCESS_REDUCTION] = setOf(fence)
            val decision = f.admit("w-1").shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>().record
            val reduction = f.transitions.begin(f.reduction("first", binding), f.admin()).shouldBeInstanceOf<TransitionOutcome.Pending>()
            f.transitions.begin(revocation(f), f.admin()).shouldBeInstanceOf<TransitionOutcome.Pending>()
            f.writer.commit(decision.decisionId)
            f.expediteAll()
            f.runtime.tick().let {
                it.transitionsFailed shouldBe 1
                it.transitionsCompleted shouldBe 1
            }
            f.transitions
                .begin(f.reduction("fresh", binding), f.admin())
                .shouldBeInstanceOf<TransitionOutcome.Rejected>()
                .error shouldBe TransitionError.CONTEXT_CHANGED
            closedAt(f, epoch = 2, holder = reduction.transitionId)
            f.admit("w-after") shouldBe WriteAdmissionOutcome.Denied(reason = "fence_closed")
        }
    }

    fun pendingReductionIsCompeting() {
        onCleanFixture { f ->
            f.admit("w-1")
            val first = f.transitions.begin(f.reduction("first", binding), f.admin()).shouldBeInstanceOf<TransitionOutcome.Pending>()
            f.transitions.begin(f.reduction("fresh", binding), f.admin()) shouldBe
                TransitionOutcome.Rejected(TransitionError.CONFLICT, TransitionCoordinator.REASON_COMPETING_CLOSE)
            f.count("write_transitions") shouldBe 1
            closedAt(f, epoch = 2, holder = first.transitionId)
        }
    }

    private fun revocation(f: TransitionFixture) =
        f.invalidation("revoke", ClosureScope.Authority(TransitionFixture.NAMESPACE, AuthorityKind.BINDING, fence.stableIds))

    private fun closedAt(
        f: TransitionFixture,
        epoch: Long,
        holder: UUID,
    ) {
        f.fence(fence).let {
            it["closed"] shouldBe true
            it["epoch"] shouldBe epoch
            it["transition_id"] shouldBe holder
        }
    }
}

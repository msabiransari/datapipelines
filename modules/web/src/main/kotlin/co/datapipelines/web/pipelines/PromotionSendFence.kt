package co.datapipelines.web.pipelines

import co.datapipelines.application.promotion.BuiltInPromotableFamilies
import co.datapipelines.auth.AuthErrorCodes
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.WorkspaceReadPin
import co.datapipelines.typesystem.DatapipelinesException
import java.util.UUID

/** Whether the user who pressed Promote may still promote in the workspace; refuses with 403 auth.role_required. */
fun interface PromotionSendAuthority {
    fun require(
        workspaceId: UUID,
        actor: UUID,
    )
}

/**
 * #1349 A2 (original line 241) — Pages continuity around the SENDER on an enrolled installation. A page or shape release is
 * read for a listing or a send only under a pin, and a page or shape step reaches the peer client only after the actor's
 * authority and that pin were checked again. A confirmed hold refuses with 409 page.recovery_hold; pending or unverifiable
 * continuity with 503 page.unavailable. A step of another family is never checked and makes no witness read. Absent on a
 * stock server.
 *
 * It wraps the press, not the storage read: the receiver calls the same storage reads inside its metadata transaction,
 * where no witness may be read.
 */
class PromotionSendFence(
    private val continuity: WorkspaceContinuity,
    private val authority: PromotionSendAuthority,
) {
    /** The admission of one press or resume by [actor]; nothing is read until its first [PromotionSendAdmission.admit]. */
    fun open(
        workspaceId: UUID,
        actor: UUID,
    ): PromotionSendAdmission = PromotionSendAdmission({ pin(workspaceId) }, { authority.require(workspaceId, actor) })

    /** [read] under a pin that still holds when it ends; a workspace that changed meanwhile is read again, [ATTEMPTS] times. */
    fun <T : Any> listing(
        workspaceId: UUID,
        read: () -> T,
    ): T {
        var pin = pin(workspaceId)
        repeat(ATTEMPTS) {
            val answer = read()
            val now = pin(workspaceId)
            if (now == pin) return answer
            pin = now
        }
        throw unavailable()
    }

    private fun pin(workspaceId: UUID): WorkspaceReadPin =
        try {
            continuity.pin(workspaceId)
        } catch (refusal: DatapipelinesException) {
            throw if (refusal.code == PagesErrorCodes.PAGE_RECOVERY_HOLD) held(refusal) else unavailable(refusal)
        }

    companion object {
        internal const val ATTEMPTS = 3

        /** The detail naming the step an operation is paused before. */
        const val PAUSED_STEP = "paused_step"

        /** The families whose releases Pages continuity covers. */
        internal val FAMILIES = setOf(BuiltInPromotableFamilies.PAGE.key, BuiltInPromotableFamilies.SHAPE.key)
        private val WITHHELD =
            setOf(PagesErrorCodes.PAGE_RECOVERY_HOLD, PagesErrorCodes.PAGE_UNAVAILABLE, AuthErrorCodes.ROLE_REQUIRED)

        fun covers(family: FamilyKey): Boolean = family in FAMILIES

        internal fun covers(saved: PromotionSendState.StoredPush): Boolean = covers(FamilyKey(saved.step.family))

        /** A refusal that ends when the workspace or the actor is admitted again: the step was not sent and stays resumable. */
        fun withholds(refusal: DatapipelinesException): Boolean = refusal.code in WITHHELD

        /** [refusal] as the press answers it for an operation that stays resumable at [stepId]. */
        fun paused(
            refusal: DatapipelinesException,
            operationId: UUID?,
            stepId: Int,
        ): DatapipelinesException =
            DatapipelinesException(
                refusal.code,
                "${refusal.message} Step $stepId was not handed to the target. Steps already saved there stay; resume the operation later.",
                refusal.details + mapOf("operation_id" to operationId?.toString(), PAUSED_STEP to stepId),
                refusal,
            )

        private fun held(cause: DatapipelinesException) =
            DatapipelinesException(
                PagesErrorCodes.PAGE_RECOVERY_HOLD,
                "The pages of this workspace are on a recovery hold, so no page or shape can be promoted from it.",
                cause = cause,
            )

        internal fun unavailable(cause: DatapipelinesException? = null) =
            DatapipelinesException(
                PagesErrorCodes.PAGE_UNAVAILABLE,
                "The state of this workspace's pages cannot be verified now, so no page or shape can be promoted from it.",
                cause = cause,
            )
    }
}

/** One press's pin: taken before its first page or shape read, verified again before each page or shape step is handed over. */
class PromotionSendAdmission internal constructor(
    private val read: () -> WorkspaceReadPin,
    private val authorize: () -> Unit,
) {
    private var pin: WorkspaceReadPin? = null

    /** Pins the workspace before the first page or shape release this press reads. */
    fun admit() {
        if (pin == null) pin = read()
    }

    /**
     * Called immediately before a page or shape step is handed to the peer client, with no metadata transaction open. Answers
     * null when the bytes may go. A pin that no longer matches discards what was prepared under it: the workspace is pinned
     * again and [recheck] compares the saved digests with what is stored now, whose finding is answered instead.
     */
    fun <R : Any> handOver(recheck: () -> R?): R? {
        repeat(PromotionSendFence.ATTEMPTS) {
            authorize()
            val now = read()
            if (now == pin) return null
            pin = now
            recheck()?.let { return it }
        }
        throw PromotionSendFence.unavailable()
    }
}

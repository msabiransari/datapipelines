package co.datapipelines.application.business

import co.datapipelines.auth.business.BusinessCommandReceiptRow
import co.datapipelines.authorization.BusinessAdminOutcome
import co.datapipelines.authorization.BusinessAdminReceipt
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.TransitionAudience
import java.util.UUID

/** Turns a stored command receipt into the answer the caller gets, the first time and on every repeat. */
internal object BusinessReceipts {
    const val APPLIED = "APPLIED"
    const val PENDING = "PENDING"
    const val REJECTED = "REJECTED"

    fun answer(
        row: BusinessCommandReceiptRow,
        replayed: Boolean,
        correlationId: UUID,
    ): BusinessAdminOutcome {
        val receipt =
            BusinessAdminReceipt(
                receiptId = row.id,
                commandKind = row.commandKind,
                resultRef = row.resultRef.orEmpty(),
                resultingRevision = row.resultRevision ?: 1L,
                correlationId = row.correlationId,
                replayed = replayed,
                transitionId = row.transitionId,
            )
        val transitionId = row.transitionId
        return when {
            row.state == REJECTED -> {
                rejection(row.resultRef).let { BusinessAdminOutcome.Rejected(it.error, it.reason, correlationId) }
            }

            row.state == PENDING && transitionId != null -> {
                BusinessAdminOutcome.Pending(receipt, transitionId, TransitionAudience.BUSINESS.statusUrl(transitionId))
            }

            else -> {
                BusinessAdminOutcome.Applied(receipt)
            }
        }
    }

    /** A rejected receipt stores its error beside its reason, so every repeat is refused in the same words. */
    fun rejectionRef(failure: OpResult.Fail): String = "${failure.error.name}:${failure.reason}"

    private fun rejection(resultRef: String?): OpResult.Fail {
        val stored = resultRef.orEmpty()
        val error = BusinessError.entries.firstOrNull { stored.startsWith("${it.name}:") }
        return if (error == null) {
            OpResult.Fail(BusinessError.CONTEXT_CHANGED, stored)
        } else {
            OpResult.Fail(error, stored.removePrefix("${error.name}:"))
        }
    }
}

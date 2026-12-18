package co.datapipelines.application.registry

import java.util.UUID

/** What a registry read or command answers (#1293). */
sealed interface RegistryCommandOutcome<out T> {
    /** The command ran now, or was a no-op; [status] is the success status of its route (200, or 201 for a create). */
    data class Applied<T>(
        val value: T,
        val status: Int = HTTP_OK,
    ) : RegistryCommandOutcome<T>

    /**
     * The authority is closed and the command waits for admitted writes to settle (#1293 round 2, R2-D5). [proof] is the
     * admin launch receipt, present on the first answer only; it goes into a response header and nowhere else.
     */
    class Pending(
        val transitionId: UUID,
        val expectedRevision: Long,
        val retryAfterSeconds: Int,
        val statusUrl: String,
        val proof: String?,
    ) : RegistryCommandOutcome<Nothing> {
        override fun toString(): String = "Pending(transitionId=$transitionId, proof=[redacted])"
    }

    /**
     * A repeat answered from its stored receipt alone (#1293 round 2, R2-D9): the receipt's [state], its transition and
     * the row it pinned. [status] keeps the class of the first answer; [pending] is set while the transition waits.
     */
    data class Replayed(
        val state: String,
        val status: Int,
        val transitionId: UUID?,
        val result: ReceiptResult?,
        val reason: String? = null,
        val pending: Pending? = null,
    ) : RegistryCommandOutcome<Nothing>

    data class Rejected(
        val status: Int,
        val code: String,
        val reason: String,
        val message: String,
        val transitionId: UUID? = null,
    ) : RegistryCommandOutcome<Nothing>

    companion object {
        const val HTTP_OK = 200
        const val HTTP_CREATED = 201
        const val HTTP_ACCEPTED = 202
    }
}

/** The `{id, state, revision}` a receipt's `result_ref` pins. */
data class ReceiptResult(
    val id: UUID,
    val state: String,
    val revision: Long,
)

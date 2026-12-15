package co.datapipelines.authorization

/** Terminal outcome of a writer's unique decision claim. */
enum class SettlementOutcome {
    COMMITTED,
    REFUSED,
    CANCELLED,
}

/** The immutable terminal claim used to reconcile a lost write response. */
data class SettlementReceipt(
    val decisionId: String,
    val commandDigest: String,
    val outcome: SettlementOutcome,
    val receiptRef: String?,
) {
    init {
        require((receiptRef == null) == (outcome == SettlementOutcome.CANCELLED)) {
            "Only a cancelled settlement omits its receipt reference."
        }
    }

    /** An identical retry may observe the stored outcome. */
    fun agreesWithRetry(retry: SettlementReceipt): Boolean = this == retry
}

/** Recorded transition stages observable through a restricted status proof. */
enum class TransitionStage {
    PENDING,
    COMPLETED,
    TERMINATED,
}

/** What the restricted transition proof allows the browser to observe or exchange. */
data class TransitionState(
    val id: String,
    val expectedRevision: Long,
    val stage: TransitionStage,
    val exchangeConsumed: Boolean = false,
) {
    /** Initial and repeated transition requests report progress or refuse a conflicting change. */
    fun request(
        revision: Long,
        sameCommand: Boolean,
    ): Int =
        when {
            revision != expectedRevision || !sameCommand -> CONFLICT
            stage == TransitionStage.PENDING -> ACCEPTED
            stage == TransitionStage.TERMINATED -> NO_CONTENT
            else -> OK
        }

    /** Completion is separate from status and permits at most one exchange. */
    fun exchange(revision: Long): TransitionState? =
        if (stage == TransitionStage.COMPLETED && expectedRevision == revision && !exchangeConsumed) {
            copy(exchangeConsumed = true)
        } else {
            null
        }

    private companion object {
        const val OK = 200
        const val ACCEPTED = 202
        const val NO_CONTENT = 204
        const val CONFLICT = 409
    }
}

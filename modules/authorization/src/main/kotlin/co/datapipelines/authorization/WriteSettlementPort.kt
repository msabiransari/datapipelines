package co.datapipelines.authorization

import java.time.Instant
import java.util.UUID

/** Proven durable terminal outcome (or safe refusal/unavailability) from a registered writer database. */
sealed interface WriterSettlementOutcome {
    data class Committed(
        val receiptRef: UUID,
    ) : WriterSettlementOutcome

    data class Refused(
        val receiptRef: UUID,
    ) : WriterSettlementOutcome

    data object Cancelled : WriterSettlementOutcome

    data class Quarantined(
        val reason: String,
    ) : WriterSettlementOutcome

    data class WriterUnavailable(
        val reason: String,
    ) : WriterSettlementOutcome
}

/** Authoritative read-only lookup outcome on a registered writer database. */
sealed interface WriterLookupOutcome {
    data class Found(
        val outcome: WriterSettlementOutcome,
    ) : WriterLookupOutcome

    data object NotFound : WriterLookupOutcome

    data class Quarantined(
        val reason: String,
    ) : WriterLookupOutcome

    data class WriterUnavailable(
        val reason: String,
    ) : WriterLookupOutcome
}

/** Compatibility verification state of a registered writer database's settlement contract. */
enum class WriterCompatibilityStatus {
    OK,
    INCOMPATIBLE,
    UNAVAILABLE,
}

/** Result of checking a writer database against the packaged v1 settlement contract. */
data class WriterCompatibilityResult(
    val status: WriterCompatibilityStatus,
    val writerContractVersion: Int? = null,
    val reason: String? = null,
) {
    val isCompatible: Boolean get() = status == WriterCompatibilityStatus.OK && writerContractVersion == EXPECTED_VERSION

    companion object {
        const val EXPECTED_VERSION = 1
    }
}

/**
 * Port for settling and looking up admitted write decisions against a registered writer database.
 * Only a proven matching durable terminal outcome may settle metadata.
 */
interface WriterSettlement {
    /**
     * Attempts a direct terminal cancelled insert under [decisionId] in its own writer transaction,
     * waiting on any live claim, or reads and verifies an existing terminal winner.
     */
    fun settle(
        decisionId: UUID,
        commandDigest: Digest32,
        datasourceId: String,
        deadline: Instant = Instant.now().plusSeconds(DEFAULT_SETTLE_DEADLINE_SECONDS),
    ): WriterSettlementOutcome

    /** Authoritative read-only lookup of a terminal receipt without cancelling an absent decision. */
    fun lookup(
        decisionId: UUID,
        commandDigest: Digest32,
        datasourceId: String,
        deadline: Instant = Instant.now().plusSeconds(DEFAULT_SETTLE_DEADLINE_SECONDS),
    ): WriterLookupOutcome

    companion object {
        const val DEFAULT_SETTLE_DEADLINE_SECONDS = 5L
    }
}

package co.datapipelines.pages.witness

import co.datapipelines.pages.ParticipantMarkers
import java.util.UUID

/** Layer L4 state/argument refusal from the witness extension (mapped to 409 page.recovery_hold). */
class WitnessRefusedException(
    message: String = "Witness custody refusal",
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/** Layer L1/L2/L3/L5 admission, verifier, identity or reachability outage (mapped to 503 page.unavailable). */
class WitnessUnavailableException(
    message: String = "Witness custody unavailable",
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/** One participant recorded inside R1 over the recovery interval [manifest_start .. P]. */
data class ReportParticipant(
    val role: String,
    val bindingId: UUID?,
    val generation: Long,
    val activeAtHold: Boolean,
    val startLsn: String? = null,
    val endLsn: String? = null,
) {
    init {
        require(role == "metadata" || role == "content")
        require((role == "metadata") == (bindingId == null))
        require(generation >= 0)
    }

    fun toMap(): Map<String, Any?> =
        mapOf(
            "role" to role,
            "binding_id" to bindingId?.toString(),
            "generation" to generation,
            "active_at_hold" to activeAtHold,
            "start_lsn" to startLsn,
            "end_lsn" to endLsn,
        )

    companion object {
        fun fromMap(map: Map<*, *>): ReportParticipant =
            ReportParticipant(
                role = requireNotNull(map["role"] as? String),
                bindingId = (map["binding_id"] as? String)?.let(UUID::fromString),
                generation = requireNotNull(map["generation"] as? Long),
                activeAtHold = requireNotNull(map["active_at_hold"] as? Boolean),
                startLsn = map["start_lsn"] as? String,
                endLsn = map["end_lsn"] as? String,
            )
    }
}

/** Active-at-hold projection of R1's full interval participant list (E.0 / R1-3). */
fun List<ReportParticipant>.activeParticipants(): List<ReportParticipant> = filter { it.activeAtHold }

/** Immutable attribution cutover boundary for an installation (E.0 / R4-1). */
data class CutoverPin(
    val sequence: Long,
    val digest: String?,
) {
    init {
        require(sequence >= -1)
        require((sequence == -1L) == (digest == null))
        if (digest != null) require(digest.matches(DIGEST))
    }
}

/** Custody-verified recovery report stored in R1 with optional R4 consumer. */
data class WitnessReportRecord(
    val evidenceId: UUID,
    val installation: UUID,
    val workspaceId: UUID,
    val holdGeneration: UUID,
    val holdPosition: UUID,
    val markers: ParticipantMarkers,
    val canonicalReleasePayload: ByteArray,
    val participants: List<ReportParticipant>,
    val manifestDigest: String,
    val consumedBy: UUID? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WitnessReportRecord) return false
        return evidenceId == other.evidenceId &&
            installation == other.installation &&
            workspaceId == other.workspaceId &&
            holdGeneration == other.holdGeneration &&
            holdPosition == other.holdPosition &&
            markers == other.markers &&
            canonicalReleasePayload.contentEquals(other.canonicalReleasePayload) &&
            participants == other.participants &&
            manifestDigest == other.manifestDigest &&
            consumedBy == other.consumedBy
    }

    override fun hashCode(): Int {
        var result = evidenceId.hashCode()
        result = 31 * result + installation.hashCode()
        result = 31 * result + workspaceId.hashCode()
        result = 31 * result + holdGeneration.hashCode()
        result = 31 * result + holdPosition.hashCode()
        result = 31 * result + markers.hashCode()
        result = 31 * result + canonicalReleasePayload.contentHashCode()
        result = 31 * result + participants.hashCode()
        result = 31 * result + manifestDigest.hashCode()
        result = 31 * result + (consumedBy?.hashCode() ?: 0)
        return result
    }
}

/** Internal E-9(a) reconciliation operation view (never exposed directly to HTTP/UI/MCP clients). */
data class WitnessOperationView(
    val evidenceId: UUID,
    val operationId: UUID?,
    val workspaceId: UUID,
    val siteId: UUID?,
    val expectedRevision: Long?,
    val holdGeneration: UUID,
    val manifestDigest: String,
    val participants: List<ReportParticipant>,
    val steps: Map<String, ByteArray>,
    val consumed: Boolean,
    val current: Boolean,
    val releasedAtSequence: Long?,
)

/** Live R2 operation bound to a workspace's current settled hold (E-9(b)). */
data class LiveWorkspaceOperation(
    val evidenceId: UUID,
    val operationId: UUID,
    val siteId: UUID,
    val expectedRevision: Long,
)

/**
 * Internal second witness port beside RecoveryEvidence (E-9).
 * Runtime peers wrap every call with L1 ServingAdmission verification.
 */
interface WitnessReconciliationPort {
    fun findReport(evidenceId: UUID): WitnessReportRecord?

    fun pendingOperation(evidenceId: UUID): UUID?

    fun beginReconciliation(
        report: WitnessReportRecord,
        siteId: UUID,
        expectedRevision: Long,
        operationId: UUID,
    ): UUID

    fun recordStep(
        operationId: UUID,
        key: String,
        value: ByteArray,
    )

    fun consumeReport(
        evidenceId: UUID,
        operationId: UUID,
    )

    fun reconciledRelease(
        evidenceId: UUID,
        operationId: UUID,
        proposedPayload: ByteArray,
    ): WitnessHead

    fun operationView(
        evidenceId: UUID? = null,
        operationId: UUID? = null,
    ): WitnessOperationView?

    fun liveOperation(workspaceId: UUID): LiveWorkspaceOperation?

    fun lookupRegisteredMigrationPin(
        workspaceId: UUID,
        bindingId: UUID,
        bindingGeneration: Long,
    ): RegisteredMigrationPin?

    fun readCutover(): CutoverPin
}

/** Input payload for recording an immutable custody-verified R1 report. */
data class RecordReportRequest(
    val expectedHead: WitnessHead,
    val evidenceId: UUID,
    val workspaceId: UUID,
    val holdGeneration: UUID,
    val holdPosition: UUID,
    val markers: ParticipantMarkers,
    val participants: List<ReportParticipant>,
    val manifestDigest: String,
)

/** Custody-only witness extension operations (installed CLI under host custody). */
interface WitnessCustodyWriter {
    fun recordReport(request: RecordReportRequest): UUID

    fun appendRegisteredMigrationPin(
        expectedHead: WitnessHead,
        pin: RegisteredMigrationPin,
    ): WitnessHead
}

/** Step key and value bounds (E.0 row R3). */
object ReconciliationStepBounds {
    const val MAX_KEY_LENGTH = 128
    const val MAX_VALUE_BYTES = 512
    const val MAX_STEPS_PER_OPERATION = 64
    val KEY_PATTERN = Regex("[a-z0-9._:-]{1,128}")
}

package co.datapipelines.application.registry

import java.util.UUID

/**
 * The exact values one entry bind names (#1338). [siblingEntryId] and [expectedSiblingRevision] are both null for a
 * founding application, and both set to join the sibling's application or to replace it.
 */
data class EntryBindValues(
    val clientId: UUID,
    val expectedClientRevision: Long,
    val approvalId: UUID,
    val expectedApprovalRevision: Long,
    val providerBindingId: UUID,
    val audience: String,
    val fixedTenantId: UUID?,
    val siblingEntryId: UUID?,
    val expectedSiblingRevision: Long?,
)

/**
 * Who verified a bind (#1338). A management bind comes only from the Business registry's live administrator path. The
 * two R5 intents come only from #1298's first-browser and recover-browser host adapter, and each carries that host's
 * attestation, which [R5HostVerifier] must accept. First use and repair stay separate types: a repair can never become a
 * first use, and a first use can never preempt an installation that already has entries.
 */
sealed interface VerifiedEntryIntent {
    val values: EntryBindValues

    /** A live Business administrator with clients.manage, verified by the registry command that carries it. */
    class Management internal constructor(
        override val values: EntryBindValues,
        val callerPrincipalId: UUID,
    ) : VerifiedEntryIntent

    /** R5 first use on a pristine installation: original operator, independent reviewer, loginless beneficiary. */
    data class FirstUse(
        override val values: EntryBindValues,
        val attestation: R5HostAttestation,
    ) : VerifiedEntryIntent

    /**
     * R5 repair with proven zero usable administrative paths. It binds only a newly registered client: one with any entry,
     * live or ended, any principal admission, or an application under its key is refused (`repair_client_not_fresh`), so the
     * host binds the entry before it writes that client's admission. With no [retainAppKey] it founds a fresh application;
     * an explicitly reviewed replacement names the application it keeps there, and one that does not exist is
     * `entry_parent_missing`.
     */
    data class Repair(
        override val values: EntryBindValues,
        val attestation: R5HostAttestation,
        val retainAppKey: UUID? = null,
    ) : VerifiedEntryIntent
}

/** The opaque evidence #1298's host adapter supplies with an R5 intent; this lane only passes it to [R5HostVerifier]. */
data class R5HostAttestation(
    val operatorId: UUID,
    val reviewerId: UUID,
    val beneficiaryId: UUID,
    val graphDigest: String,
    val writerProbe: String,
) {
    init {
        require(operatorId != reviewerId) { "The reviewer is independent of the operator" }
        require(graphDigest.isNotBlank() && writerProbe.isNotBlank()) { "An attestation names its reviewed graph and writer" }
    }
}

/** #1298's verification of an R5 attestation against live evidence; production installs [FAIL_CLOSED] until then. */
fun interface R5HostVerifier {
    fun verify(intent: VerifiedEntryIntent): Boolean

    companion object {
        val FAIL_CLOSED: R5HostVerifier = R5HostVerifier { false }
    }
}

/** The immutable ids and revisions of a committed bind, for an authorized lost-reply readback (#1338). */
data class EntryReceipt(
    val entryId: UUID,
    val entryRevision: Long,
    val installationId: UUID,
    val appKey: UUID,
    val clientId: UUID,
    val clientRevision: Long,
    val approvalId: UUID,
    val approvalRevision: Long,
    val providerBindingId: UUID,
    val providerBindingRevision: Long,
    val fixedTenantId: UUID?,
)

/** The outcome of [EntryWriter.bind]: a receipt, or the refusal reason; nothing is written on a refusal. */
sealed interface EntryBindOutcome {
    data class Bound(
        val receipt: EntryReceipt,
    ) : EntryBindOutcome

    data class Refused(
        val status: Int,
        val reason: String,
    ) : EntryBindOutcome
}

/**
 * The private Business entry writer (#1338 for #1298). It runs inside the caller's metadata transaction, after the
 * caller locked the installation, and never commits on its own: the caller commits the entry, its application, the
 * registration, the admission and the receipt together, and checks `ClientSideAccess.requireOpen` around it (#1239).
 */
interface EntryWriter {
    fun bind(intent: VerifiedEntryIntent): EntryBindOutcome
}

/** What a recorded entry end closed, as #1298 reads it under lock at repair (#1338). */
sealed interface ClosureEvidence {
    /** The entry has not ended at [endedRevision]; nothing to inspect. */
    data class NotEnded(
        val reason: String,
    ) : ClosureEvidence

    /**
     * The end's receipt, transition and own closed fence are all recorded and agree. [settled] once the receipt is applied
     * and the transition completed, so every admitted write it closed has a terminal outcome; until then the end is pending.
     */
    data class Recorded(
        val entryId: UUID,
        val endedRevision: Long,
        val transitionId: UUID,
        val settled: Boolean,
        val closedFenceEpochs: Map<String, Long>,
        val affectedDecisionIds: List<UUID>,
    ) : ClosureEvidence

    /**
     * Nothing is proven: a part of the record is missing, duplicate or contradicts another (`closure_unproven`), or the
     * primary cannot be read (`primary_unavailable`).
     */
    data class Unavailable(
        val reason: String,
    ) : ClosureEvidence
}

/** Reads the recorded closure of one ended entry (#1338 for #1298); a missing reader or record proves nothing. */
fun interface EntryClosure {
    fun inspect(
        entryId: UUID,
        endedRevision: Long,
    ): ClosureEvidence
}

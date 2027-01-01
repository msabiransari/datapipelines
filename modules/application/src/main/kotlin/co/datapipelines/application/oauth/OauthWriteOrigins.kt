package co.datapipelines.application.oauth

import co.datapipelines.application.admission.WriteAdmissionRuntimeFactory
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.auth.oauth.OauthWriteProvenance
import co.datapipelines.auth.oauth.OauthWriteProvenanceRepository
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.LiveAuthorityVerdict
import co.datapipelines.authorization.WriteAdmissionRecord
import co.datapipelines.authorization.WriteAuthorityContext
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.security.MessageDigest
import java.util.UUID

/** An admitted write with the grant that admitted it. */
internal class OriginalWrite(
    val admitted: WriteAdmissionRecord,
    val grantId: UUID,
    val pinsDigest: ByteArray,
)

/**
 * Which grant admitted each write of one side (#1239 §A.4), and what must still agree with it before the write's result is
 * told. It uses the metadata connection of the admission store.
 */
internal class OauthWriteOrigins(
    side: OauthSide,
    factory: WriteAdmissionRuntimeFactory,
) {
    private val admissions = factory.repository
    private val digests = factory.digests
    private val provenance = OauthWriteProvenanceRepository(factory.jdbc, side)

    fun has(decisionId: UUID): Boolean = provenance.find(decisionId) != null

    /** The write of [decisionId], when it was admitted for exactly this [authority] and nothing it linked was closed since. */
    fun requireOriginal(
        authority: WriteAuthorityContext,
        decisionId: UUID,
        denied: OauthError,
    ): OriginalWrite {
        val origin = provenance.find(decisionId) ?: refuse(denied, "oauth_provenance_missing")
        val admitted = admissions.findByDecisionId(decisionId) ?: refuse(denied, "admission_missing")
        if (admitted.authority != authority.copy(oauthGrant = null)) refuse(denied, "original_context_mismatch")
        if (admissions.hasAnyClosedFence(decisionId)) refuse(denied, "admission_fence_closed")
        return OriginalWrite(admitted, origin.grantId, origin.pinsDigest)
    }

    /** The original grant, read again, still has the pins and the fences the write was admitted under. */
    fun requireUnchanged(
        original: OriginalWrite,
        pinsDigest: ByteArray,
        fences: Set<FenceTarget>,
        denied: OauthError,
    ) {
        if (!MessageDigest.isEqual(original.pinsDigest, pinsDigest)) refuse(denied, "original_pins_changed")
        if (fences.map(digests::fenceKey).toSet() != original.admitted.fenceEpochs.keys) refuse(denied, "original_fences_changed")
    }

    fun record(
        decisionId: UUID,
        grantId: UUID,
        pinsDigest: ByteArray,
    ) = provenance.insert(OauthWriteProvenance(decisionId, grantId, pinsDigest))

    companion object {
        /** What the grant was pinned to, as one digest; a stored grant whose pins were altered no longer matches it. */
        fun pinsDigest(
            grantId: UUID,
            revision: Long,
            pinsJson: String,
        ): ByteArray = MessageDigest.getInstance("SHA-256").digest("$grantId\u0000$revision\u0000$pinsJson".toByteArray(Charsets.UTF_8))
    }
}

/**
 * An admission already runs in the store's transaction, whose budget and rollback are the store's own: a refusal here
 * must not mark it, and a metadata failure is the store's to report. A disclosure outside one gets its own.
 */
internal fun OauthTransactions.verdict(block: () -> LiveAuthorityVerdict): LiveAuthorityVerdict {
    val step =
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            try {
                Step.Done(block())
            } catch (e: StepStopped) {
                e.step
            }
        } else {
            run(block)
        }
    return when (step) {
        is Step.Done -> step.value
        is Step.Refused -> LiveAuthorityVerdict.Denied(step.reason)
        is Step.Unavailable -> LiveAuthorityVerdict.Unavailable(step.reason)
    }
}

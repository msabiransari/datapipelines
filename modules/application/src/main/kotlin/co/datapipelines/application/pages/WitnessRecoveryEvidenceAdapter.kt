package co.datapipelines.application.pages

import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.witness.CutoverPin
import co.datapipelines.pages.witness.LiveWorkspaceOperation
import co.datapipelines.pages.witness.RegisteredMigrationPin
import co.datapipelines.pages.witness.ServingAdmission
import co.datapipelines.pages.witness.WitnessHead
import co.datapipelines.pages.witness.WitnessOperationView
import co.datapipelines.pages.witness.WitnessReconciliationPort
import co.datapipelines.pages.witness.WitnessReportRecord
import co.datapipelines.pages.witness.WitnessUnavailableException
import java.util.UUID

/**
 * L1 admission wrapper around [WitnessReconciliationPort] (E.0, E-13, Plant 7).
 * Every call verifies the read-only registry receipt and witness prefix against [fleet] before delegating.
 */
internal class AdmittedReconciliationPort(
    private val fleet: PagesCapabilities,
    private val admission: () -> ServingAdmission,
    private val delegate: WitnessReconciliationPort,
) : WitnessReconciliationPort {
    @Suppress("TooGenericExceptionCaught") // L1 admission verifies registry/witness and may throw IO/SQL/state errors.
    private fun requireAdmitted() {
        try {
            admission().verify(fleet) { _, _ -> }
        } catch (failure: Exception) {
            throw WitnessUnavailableException("L1 admission check failed", failure)
        }
    }

    override fun findReport(evidenceId: UUID): WitnessReportRecord? {
        requireAdmitted()
        return delegate.findReport(evidenceId)
    }

    override fun pendingOperation(evidenceId: UUID): UUID? {
        requireAdmitted()
        return delegate.pendingOperation(evidenceId)
    }

    override fun beginReconciliation(
        report: WitnessReportRecord,
        siteId: UUID,
        expectedRevision: Long,
        operationId: UUID,
    ): UUID {
        requireAdmitted()
        return delegate.beginReconciliation(report, siteId, expectedRevision, operationId)
    }

    override fun recordStep(
        operationId: UUID,
        key: String,
        value: ByteArray,
    ) {
        requireAdmitted()
        delegate.recordStep(operationId, key, value)
    }

    override fun consumeReport(
        evidenceId: UUID,
        operationId: UUID,
    ) {
        requireAdmitted()
        delegate.consumeReport(evidenceId, operationId)
    }

    override fun reconciledRelease(
        evidenceId: UUID,
        operationId: UUID,
        proposedPayload: ByteArray,
    ): WitnessHead {
        requireAdmitted()
        return delegate.reconciledRelease(evidenceId, operationId, proposedPayload)
    }

    override fun operationView(
        evidenceId: UUID?,
        operationId: UUID?,
    ): WitnessOperationView? {
        requireAdmitted()
        return delegate.operationView(evidenceId, operationId)
    }

    override fun liveOperation(workspaceId: UUID): LiveWorkspaceOperation? {
        requireAdmitted()
        return delegate.liveOperation(workspaceId)
    }

    override fun lookupRegisteredMigrationPin(
        workspaceId: UUID,
        bindingId: UUID,
        bindingGeneration: Long,
    ): RegisteredMigrationPin? {
        requireAdmitted()
        return delegate.lookupRegisteredMigrationPin(workspaceId, bindingId, bindingGeneration)
    }

    override fun readCutover(): CutoverPin {
        requireAdmitted()
        return delegate.readCutover()
    }
}

/** Adapts [WitnessReconciliationPort] to the frozen [RecoveryEvidence] interface (E-13). */
class WitnessRecoveryEvidenceAdapter(
    private val port: WitnessReconciliationPort,
) : RecoveryEvidence {
    override fun find(evidenceId: UUID): RecoveryReport? =
        port.findReport(evidenceId)?.let { rec ->
            RecoveryReport(
                evidenceId = rec.evidenceId,
                installation = rec.installation,
                workspaceId = rec.workspaceId,
                holdGeneration = rec.holdGeneration,
                manifestDigest = rec.manifestDigest,
                consumedBy = rec.consumedBy,
                participants = rec.participants,
                witnessRecord = rec,
            )
        }

    override fun pending(evidenceId: UUID): UUID? = port.pendingOperation(evidenceId)

    override fun begin(
        report: RecoveryReport,
        siteId: UUID,
        expectedRevision: Long,
        operation: UUID,
    ): UUID {
        val record =
            report.witnessRecord
                ?: port.findReport(report.evidenceId)
                ?: throw co.datapipelines.pages.witness
                    .WitnessRefusedException("Report unavailable for begin")
        return port.beginReconciliation(
            record.copy(
                installation = report.installation,
                workspaceId = report.workspaceId,
                holdGeneration = report.holdGeneration,
                manifestDigest = report.manifestDigest,
            ),
            siteId,
            expectedRevision,
            operation,
        )
    }

    override fun consume(
        evidenceId: UUID,
        operation: UUID,
    ) {
        port.consumeReport(evidenceId, operation)
    }
}

package co.datapipelines.application.admission

import co.datapipelines.authorization.WriterCompatibilityStatus
import co.datapipelines.authorization.WriterSettlementOutcome
import co.datapipelines.datasources.Datasource
import co.datapipelines.datasources.DatasourceRegistry
import java.sql.Connection

/**
 * Shared registration lookup, pin validation, connection leasing, and refusal classification for
 * [PostgresWriterSettlement] (#1285 §A.3, #1286 D1).
 */
internal class WriterSettlementSupport(
    private val registry: DatasourceRegistry,
    private val bindings: WriterBindingResolver,
    private val verifier: WriterSettlementVerifier,
    private val activations: WriterActivations,
) {
    sealed interface RegistrationLookup {
        data class Found(
            val binding: RegisteredWriterBinding,
            val datasource: Datasource,
            val registration: WriterRegistrationPin,
        ) : RegistrationLookup

        data class Missing(
            val reason: String,
        ) : RegistrationLookup
    }

    sealed interface PinnedWriter {
        data class Resolved(
            val binding: RegisteredWriterBinding,
            val datasource: Datasource,
            val pin: VerifiedWriterPin,
        ) : PinnedWriter

        data class Refused(
            val reason: String,
        ) : PinnedWriter
    }

    fun resolveRegistration(datasourceId: String): RegistrationLookup {
        val binding = bindings.resolve(datasourceId) ?: return RegistrationLookup.Missing(REASON_NO_BINDING)
        if (binding.datasourceId != datasourceId) return RegistrationLookup.Missing("writer_binding_mismatch")
        val ds =
            registry.getVisible(binding.registrationName, binding.workspaceId)
                ?: return RegistrationLookup.Missing("writer_registration_not_visible")
        return RegistrationLookup.Found(binding, ds, WriterRegistrationPin.capture(binding.workspaceId, ds))
    }

    fun resolvePinned(
        datasourceId: String,
        allowHeld: Boolean = false,
    ): PinnedWriter {
        val candidate =
            when (val resolved = resolveRegistration(datasourceId)) {
                is RegistrationLookup.Missing -> return PinnedWriter.Refused(resolved.reason)
                is RegistrationLookup.Found -> resolved
            }
        val established = activations.establishedPin(datasourceId)
        val identity = candidate.binding.expectedIdentity ?: established?.identity
        val problem =
            when {
                activations.isClosed(datasourceId) -> "writer_activation_closed"
                !allowHeld && activations.isHeld(datasourceId) -> WriterHoldGate.REASON_RESTORE_HOLD
                identity == null -> "writer_pin_missing"
                else -> candidate.registration.shapeProblem() ?: pinProblem(candidate, established)
            }
        return if (problem != null || identity == null) {
            PinnedWriter.Refused(problem ?: "writer_pin_missing")
        } else {
            PinnedWriter.Resolved(candidate.binding, candidate.datasource, VerifiedWriterPin(candidate.registration, identity))
        }
    }

    fun pinProblem(
        candidate: RegistrationLookup.Found,
        established: VerifiedWriterPin?,
    ): String? {
        val registrationPins = listOfNotNull(candidate.binding.expectedRegistration, established?.registration)
        val identityPins = listOfNotNull(candidate.binding.expectedIdentity, established?.identity)
        return when {
            registrationPins.any { it != candidate.registration } -> PostgresWriterSettlement.REASON_REGISTRATION_CHANGED
            identityPins.distinct().size > 1 -> "writer_identity_pin_conflict"
            else -> null
        }
    }

    /** Reads the registration live, past any registry cache: a repoint must be seen before the next statement. */
    fun isCurrent(
        binding: RegisteredWriterBinding,
        registration: WriterRegistrationPin,
        allowHeld: Boolean = false,
    ): Boolean {
        val blocked = activations.isClosed(binding.datasourceId) || (!allowHeld && activations.isHeld(binding.datasourceId))
        if (blocked || bindings.resolve(binding.datasourceId) != binding) return false
        val live = registry.getVisibleLive(binding.registrationName, binding.workspaceId) ?: return false
        return WriterRegistrationPin.capture(binding.workspaceId, live) == registration
    }

    fun verifyAndRelease(
        operation: WriterOperation,
        datasource: Datasource,
        expectedIdentity: WriterDatabaseIdentity?,
    ): WriterVerificationReport {
        WriterHoldGate.requireNoActiveMetadataTransaction()
        val conn = operation.lease(registry.poolFor(datasource))
        var healthy = false
        try {
            return verifier.verifyReadOnly(operation, conn, expectedIdentity).also { healthy = it.connectionAnswered }
        } finally {
            operation.release(conn, healthy)
        }
    }

    /** Leases the operation's one connection for [block]; a connection whose work failed never returns to the pool. */
    fun <T> onLease(
        operation: WriterOperation,
        writer: PinnedWriter.Resolved,
        block: (Connection) -> T,
    ): T {
        WriterHoldGate.requireNoActiveMetadataTransaction()
        val conn = operation.lease(registry.poolFor(writer.datasource))
        var healthy = false
        try {
            return block(conn).also { healthy = true }
        } finally {
            operation.release(conn, healthy)
        }
    }

    fun leaseVerified(
        operation: WriterOperation,
        writer: PinnedWriter.Resolved,
        capturedHoldEpoch: Long,
        barrier: WriterHandoffBarrier,
    ): VerifiedLeaseOutcome {
        WriterHoldGate.requireNoActiveMetadataTransaction()
        val pool = registry.poolFor(writer.datasource)
        val conn = operation.lease(pool)
        var healthy = false
        try {
            val report = verifier.verifyReadOnly(operation, conn, writer.pin.identity)
            healthy = report.connectionAnswered
            if (!report.isCompatible) return VerifiedLeaseOutcome.Refused(report.compatibility.reason ?: "writer_incompatible")
            barrier.afterVerification(writer.binding.datasourceId)
            operation.detach(conn)
            return VerifiedLeaseOutcome.Leased(
                VerifiedWriterLease(writer.binding, writer.datasource, writer.pin, conn, pool, capturedHoldEpoch),
            )
        } finally {
            operation.release(conn, healthy)
        }
    }

    /** A pinned writer that answers as another database or version needs an operator; other drift may be repaired. */
    fun settlementRefusal(report: WriterVerificationReport): WriterSettlementOutcome {
        val reason = report.compatibility.reason ?: "writer_incompatible"
        val quarantine = report.compatibility.status == WriterCompatibilityStatus.INCOMPATIBLE && reason in QUARANTINE_REASONS
        return if (quarantine) WriterSettlementOutcome.Quarantined(reason) else WriterSettlementOutcome.WriterUnavailable(reason)
    }

    companion object {
        const val REASON_NO_BINDING = "unknown_writer_binding"
        private val QUARANTINE_REASONS =
            setOf(WriterSettlementVerifier.REASON_VERSION_MISMATCH, WriterSettlementVerifier.REASON_IDENTITY_CHANGED)
    }
}

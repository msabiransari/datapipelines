package co.datapipelines.application.admission

import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.WriterCompatibilityStatus
import co.datapipelines.authorization.WriterLookupOutcome
import co.datapipelines.authorization.WriterSettlement
import co.datapipelines.authorization.WriterSettlementOutcome
import co.datapipelines.datasources.Datasource
import co.datapipelines.datasources.DatasourceRegistry
import java.sql.Connection
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** Result of acquiring one verified connection for a settled write. */
internal sealed interface VerifiedLeaseOutcome {
    data class Leased(
        val lease: VerifiedWriterLease,
    ) : VerifiedLeaseOutcome

    data class Refused(
        val reason: String,
    ) : VerifiedLeaseOutcome
}

/**
 * PostgreSQL implementation of [WriterSettlement] (#1285 §A.3).
 *
 * Enforces:
 * - An established or explicit registration + database-identity pin before any protected use; a missing,
 *   closed or drifted pin fails closed and never adopts the writer it finds.
 * - One leased physical connection per operation: the connection that was verified is the one that settles,
 *   looks up or is handed to the settled local write.
 * - One remaining deadline over resolution, pool wait, verification, statements and commit.
 * - No cancellation inferred from a timeout, a lost acknowledgement or an unavailable writer; a pinned writer
 *   that answers with another identity, version or digest is quarantined.
 */
class PostgresWriterSettlement(
    private val registry: DatasourceRegistry,
    private val bindings: WriterBindingResolver,
    private val verifier: WriterSettlementVerifier = WriterSettlementVerifier(),
    private val clock: Clock = Clock.systemUTC(),
    private val barrier: WriterHandoffBarrier = WriterHandoffBarrier.NOOP,
) : WriterSettlement {
    private val activations = WriterActivations()

    /**
     * Verifies a writer registration and opens its activation, establishing the pin on first success. Any other
     * result closes the activation and keeps an earlier pin, so a repeated call cannot adopt a swapped database.
     */
    fun verifyForActivation(
        datasourceId: String,
        timeout: Duration = ACTIVATION_TIMEOUT,
    ): WriterVerificationReport {
        val report =
            WriterOperationSupervisor.run(
                budget = OperationBudget.ofDuration(clock, timeout),
                onExpired = { WriterVerificationReport.unavailable("deadline_exceeded") },
                onFailure = { WriterVerificationReport.unavailable("writer_pool_unavailable") },
            ) { operation -> activate(operation, datasourceId) }
        if (!report.isCompatible) activations.close(datasourceId, report.compatibility.reason ?: "writer_incompatible")
        return report
    }

    /**
     * Forgets the established pin for explicit operator recovery, for example after a reinstall. Protected use
     * stays refused until [verifyForActivation] establishes the new one.
     */
    fun clearVerifiedCache(datasourceId: String) {
        activations.forget(datasourceId)
    }

    /**
     * Closes the activation for a restore hold (#1286 §A.2.4) and keeps the pin, so settled writes, settles and lookups
     * are refused until [verifyForActivation] succeeds again against the same database.
     */
    fun closeActivation(
        datasourceId: String,
        reason: String,
    ) {
        activations.close(datasourceId, reason)
    }

    override fun settle(
        decisionId: UUID,
        commandDigest: Digest32,
        datasourceId: String,
        deadline: Instant,
    ): WriterSettlementOutcome =
        WriterOperationSupervisor.run(
            budget = OperationBudget.until(clock, deadline),
            onExpired = { committing ->
                WriterSettlementOutcome.WriterUnavailable(if (committing) "commit_timeout_outcome_unknown" else "deadline_exceeded")
            },
            onFailure = { committing ->
                WriterSettlementOutcome.WriterUnavailable(if (committing) "commit_outcome_unknown" else "writer_unavailable")
            },
        ) { operation ->
            when (val resolved = resolvePinned(datasourceId)) {
                is PinnedWriter.Refused -> {
                    WriterSettlementOutcome.WriterUnavailable(resolved.reason)
                }

                is PinnedWriter.Resolved -> {
                    onLease(operation, resolved) { conn -> settleOn(operation, conn, resolved, decisionId, commandDigest) }
                }
            }
        }

    override fun lookup(
        decisionId: UUID,
        commandDigest: Digest32,
        datasourceId: String,
        deadline: Instant,
    ): WriterLookupOutcome =
        WriterOperationSupervisor.run(
            budget = OperationBudget.until(clock, deadline),
            onExpired = { WriterLookupOutcome.WriterUnavailable("deadline_exceeded") },
            onFailure = { WriterLookupOutcome.WriterUnavailable("writer_unavailable") },
        ) { operation ->
            when (val resolved = resolvePinned(datasourceId)) {
                is PinnedWriter.Refused -> {
                    WriterLookupOutcome.WriterUnavailable(resolved.reason)
                }

                is PinnedWriter.Resolved -> {
                    onLease(operation, resolved) { conn -> lookupOn(operation, conn, resolved, decisionId, commandDigest) }
                }
            }
        }

    /** Leases and verifies the one connection a settled write will run on, inside the remaining [deadline]. */
    internal fun acquireVerifiedLease(
        datasourceId: String,
        resourceWorkspaceId: String,
        deadline: Instant,
    ): VerifiedLeaseOutcome =
        WriterOperationSupervisor.run(
            budget = OperationBudget.until(clock, deadline),
            onExpired = { VerifiedLeaseOutcome.Refused("deadline_exceeded") },
            onFailure = { VerifiedLeaseOutcome.Refused("writer_unavailable") },
        ) { operation ->
            when (val resolved = resolvePinned(datasourceId)) {
                is PinnedWriter.Refused -> {
                    VerifiedLeaseOutcome.Refused(resolved.reason)
                }

                is PinnedWriter.Resolved -> {
                    if (resolved.binding.workspaceId.toString() != resourceWorkspaceId) {
                        VerifiedLeaseOutcome.Refused("writer_workspace_mismatch")
                    } else {
                        leaseVerified(operation, resolved)
                    }
                }
            }
        }

    /** True while the live binding and registration still match what [lease] was verified under. */
    internal fun isRegistrationCurrent(lease: VerifiedWriterLease): Boolean = isCurrent(lease.binding, lease.pin.registration)

    /** Re-reads the version and identity on the verified connection right before it is used. */
    internal fun identityProblem(
        operation: WriterOperation,
        conn: Connection,
        pin: VerifiedWriterPin,
    ): String? {
        val observed = verifier.readVersionAndIdentity(operation, conn)
        return when {
            observed == null -> WriterSettlementVerifier.REASON_VERSION_MISMATCH
            observed.first != WriterSettlementPackage.EXPECTED_WRITER_CONTRACT_VERSION -> WriterSettlementVerifier.REASON_VERSION_MISMATCH
            observed.second != pin.identity -> WriterSettlementVerifier.REASON_IDENTITY_CHANGED
            else -> null
        }
    }

    private fun activate(
        operation: WriterOperation,
        datasourceId: String,
    ): WriterVerificationReport {
        val candidate =
            when (val resolved = resolveRegistration(datasourceId)) {
                is RegistrationLookup.Missing -> return WriterVerificationReport.unavailable(resolved.reason)
                is RegistrationLookup.Found -> resolved
            }
        val established = activations.establishedPin(datasourceId)
        val problem = candidate.registration.shapeProblem() ?: pinProblem(candidate, established)
        if (problem != null) return WriterVerificationReport.incompatible(problem)

        val report =
            verifyAndRelease(operation, candidate.datasource, candidate.binding.expectedIdentity ?: established?.identity)
        val identity = report.identity
        return when {
            !report.isCompatible || identity == null -> {
                report
            }

            !activations.open(datasourceId, VerifiedWriterPin(candidate.registration, identity)) -> {
                WriterVerificationReport.incompatible("writer_identity_pin_conflict")
            }

            else -> {
                report
            }
        }
    }

    private fun verifyAndRelease(
        operation: WriterOperation,
        datasource: Datasource,
        expectedIdentity: WriterDatabaseIdentity?,
    ): WriterVerificationReport {
        val conn = operation.lease(registry.poolFor(datasource))
        var healthy = false
        try {
            return verifier.verifyReadOnly(operation, conn, expectedIdentity).also { healthy = it.connectionAnswered }
        } finally {
            operation.release(conn, healthy)
        }
    }

    private fun resolvePinned(datasourceId: String): PinnedWriter {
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
                identity == null -> "writer_pin_missing"
                else -> candidate.registration.shapeProblem() ?: pinProblem(candidate, established)
            }
        return if (problem != null || identity == null) {
            PinnedWriter.Refused(problem ?: "writer_pin_missing")
        } else {
            PinnedWriter.Resolved(candidate.binding, candidate.datasource, VerifiedWriterPin(candidate.registration, identity))
        }
    }

    private fun resolveRegistration(datasourceId: String): RegistrationLookup {
        val binding = bindings.resolve(datasourceId) ?: return RegistrationLookup.Missing("unknown_writer_binding")
        if (binding.datasourceId != datasourceId) return RegistrationLookup.Missing("writer_binding_mismatch")
        val ds =
            registry.getVisible(binding.registrationName, binding.workspaceId)
                ?: return RegistrationLookup.Missing("writer_registration_not_visible")
        return RegistrationLookup.Found(binding, ds, WriterRegistrationPin.capture(binding.workspaceId, ds))
    }

    private fun pinProblem(
        candidate: RegistrationLookup.Found,
        established: VerifiedWriterPin?,
    ): String? {
        val registrationPins = listOfNotNull(candidate.binding.expectedRegistration, established?.registration)
        val identityPins = listOfNotNull(candidate.binding.expectedIdentity, established?.identity)
        return when {
            registrationPins.any { it != candidate.registration } -> REASON_REGISTRATION_CHANGED
            identityPins.distinct().size > 1 -> "writer_identity_pin_conflict"
            else -> null
        }
    }

    /** Reads the registration live, past any registry cache: a repoint must be seen before the next statement. */
    private fun isCurrent(
        binding: RegisteredWriterBinding,
        registration: WriterRegistrationPin,
    ): Boolean {
        if (activations.isClosed(binding.datasourceId) || bindings.resolve(binding.datasourceId) != binding) return false
        val live = registry.getVisibleLive(binding.registrationName, binding.workspaceId) ?: return false
        return WriterRegistrationPin.capture(binding.workspaceId, live) == registration
    }

    /** Leases the operation's one connection for [block]; a connection whose work failed never returns to the pool. */
    private fun <T> onLease(
        operation: WriterOperation,
        writer: PinnedWriter.Resolved,
        block: (Connection) -> T,
    ): T {
        val conn = operation.lease(registry.poolFor(writer.datasource))
        var healthy = false
        try {
            return block(conn).also { healthy = true }
        } finally {
            operation.release(conn, healthy)
        }
    }

    private fun leaseVerified(
        operation: WriterOperation,
        writer: PinnedWriter.Resolved,
    ): VerifiedLeaseOutcome {
        val pool = registry.poolFor(writer.datasource)
        val conn = operation.lease(pool)
        var healthy = false
        try {
            val report = verifier.verifyReadOnly(operation, conn, writer.pin.identity)
            healthy = report.connectionAnswered
            if (!report.isCompatible) return VerifiedLeaseOutcome.Refused(report.compatibility.reason ?: "writer_incompatible")
            barrier.afterVerification(writer.binding.datasourceId)
            operation.detach(conn)
            return VerifiedLeaseOutcome.Leased(VerifiedWriterLease(writer.binding, writer.datasource, writer.pin, conn, pool))
        } finally {
            // A detached connection is no longer the operation's, so this releases only what was not handed over.
            operation.release(conn, healthy)
        }
    }

    private fun settleOn(
        operation: WriterOperation,
        conn: Connection,
        writer: PinnedWriter.Resolved,
        decisionId: UUID,
        commandDigest: Digest32,
    ): WriterSettlementOutcome {
        val report = verifier.verifyReadOnly(operation, conn, writer.pin.identity)
        if (!report.isCompatible) return settlementRefusal(report)
        barrier.afterVerification(writer.binding.datasourceId)

        val priorAutoCommit = conn.autoCommit
        conn.autoCommit = false
        operation.applyLocalTimeouts(conn)
        val outcome =
            if (!isCurrent(writer.binding, writer.pin.registration)) {
                WriterSettlementOutcome.WriterUnavailable(REASON_REGISTRATION_CHANGED)
            } else {
                identityProblem(operation, conn, writer.pin)?.let(WriterSettlementOutcome::Quarantined)
                    ?: WriterStatements.cancel(operation, conn, decisionId, commandDigest)
            }
        if (outcome is WriterSettlementOutcome.WriterUnavailable || outcome is WriterSettlementOutcome.Quarantined) {
            conn.rollback()
        } else {
            operation.enterCommit()
            conn.commit()
        }
        conn.autoCommit = priorAutoCommit
        return outcome
    }

    private fun lookupOn(
        operation: WriterOperation,
        conn: Connection,
        writer: PinnedWriter.Resolved,
        decisionId: UUID,
        commandDigest: Digest32,
    ): WriterLookupOutcome {
        val priorAutoCommit = conn.autoCommit
        conn.autoCommit = false
        WriterStatements.beginReadOnly(operation, conn)
        val report = verifier.verifyInTransaction(operation, conn, writer.pin.identity)
        val outcome =
            if (report.isCompatible) {
                barrier.afterVerification(writer.binding.datasourceId)
                if (isCurrent(writer.binding, writer.pin.registration)) {
                    WriterStatements.lookup(operation, conn, decisionId, commandDigest)
                } else {
                    WriterLookupOutcome.WriterUnavailable(REASON_REGISTRATION_CHANGED)
                }
            } else {
                when (val refusal = settlementRefusal(report)) {
                    is WriterSettlementOutcome.Quarantined -> WriterLookupOutcome.Quarantined(refusal.reason)
                    else -> WriterLookupOutcome.WriterUnavailable(report.compatibility.reason ?: "writer_incompatible")
                }
            }
        conn.rollback()
        conn.autoCommit = priorAutoCommit
        return outcome
    }

    /** A pinned writer that answers as another database or version needs an operator; other drift may be repaired. */
    private fun settlementRefusal(report: WriterVerificationReport): WriterSettlementOutcome {
        val reason = report.compatibility.reason ?: "writer_incompatible"
        val quarantine = report.compatibility.status == WriterCompatibilityStatus.INCOMPATIBLE && reason in QUARANTINE_REASONS
        return if (quarantine) WriterSettlementOutcome.Quarantined(reason) else WriterSettlementOutcome.WriterUnavailable(reason)
    }

    private sealed interface RegistrationLookup {
        data class Found(
            val binding: RegisteredWriterBinding,
            val datasource: Datasource,
            val registration: WriterRegistrationPin,
        ) : RegistrationLookup

        data class Missing(
            val reason: String,
        ) : RegistrationLookup
    }

    private sealed interface PinnedWriter {
        data class Resolved(
            val binding: RegisteredWriterBinding,
            val datasource: Datasource,
            val pin: VerifiedWriterPin,
        ) : PinnedWriter

        data class Refused(
            val reason: String,
        ) : PinnedWriter
    }

    companion object {
        const val MAX_LOCK_TIMEOUT_MS = OperationBudget.MAX_LOCK_TIMEOUT_MS
        const val MAX_STATEMENT_TIMEOUT_MS = OperationBudget.MAX_STATEMENT_TIMEOUT_MS
        val ACTIVATION_TIMEOUT: Duration = Duration.ofSeconds(WriterSettlement.DEFAULT_SETTLE_DEADLINE_SECONDS)
        internal const val REASON_REGISTRATION_CHANGED = "writer_registration_changed"
        private val QUARANTINE_REASONS =
            setOf(WriterSettlementVerifier.REASON_VERSION_MISMATCH, WriterSettlementVerifier.REASON_IDENTITY_CHANGED)
    }
}

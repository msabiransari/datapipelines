package co.datapipelines.application.admission

import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.WriterLookupOutcome
import co.datapipelines.authorization.WriterSettlement
import co.datapipelines.authorization.WriterSettlementOutcome
import co.datapipelines.datasources.Datasource
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.typesystem.Dialect
import java.sql.Connection
import java.sql.SQLException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/** Resolved registration binding pinning datasource revision and verified database identity. */
data class RegisteredWriterBinding(
    val datasourceId: String,
    val workspaceId: UUID,
    val registrationName: String,
    val expectedIdentity: WriterDatabaseIdentity? = null,
)

/** Resolver from immutable `datasource_id` (registration revision binding) to its live writer binding. */
fun interface WriterBindingResolver {
    fun resolve(datasourceId: String): RegisteredWriterBinding?
}

/**
 * PostgreSQL implementation of [WriterSettlement] (#1285 §A.3).
 *
 * Enforces:
 * - Verified writer contract v1 installation and database identity before any settle or lookup.
 * - Transaction-local `lock_timeout` <= 2 s and `statement_timeout` <= 5 s, each bounded by remaining deadline.
 * - Overall operation deadline spanning connection acquisition, statement execution, and commit.
 * - Never infers cancellation from timeout, lost acknowledgement, or unavailable writer; quarantines digest mismatches.
 */
class PostgresWriterSettlement(
    private val registry: DatasourceRegistry,
    private val bindings: WriterBindingResolver,
    private val verifier: WriterSettlementVerifier = WriterSettlementVerifier(),
    private val clock: Clock = Clock.systemUTC(),
) : WriterSettlement {
    private val verifiedIdentities = ConcurrentHashMap<String, WriterDatabaseIdentity>()

    /** Explicitly verifies and pins a writer registration before activation. */
    fun verifyForActivation(datasourceId: String): WriterVerificationReport {
        val binding =
            bindings.resolve(datasourceId)
                ?: return WriterVerificationReport(
                    co.datapipelines.authorization.WriterCompatibilityResult(
                        co.datapipelines.authorization.WriterCompatibilityStatus.UNAVAILABLE,
                        reason = "unknown_writer_binding",
                    ),
                )
        val ds =
            registry.getVisible(binding.registrationName, binding.workspaceId)
                ?: return WriterVerificationReport(
                    co.datapipelines.authorization.WriterCompatibilityResult(
                        co.datapipelines.authorization.WriterCompatibilityStatus.UNAVAILABLE,
                        reason = "writer_registration_not_visible",
                    ),
                )
        if (ds.dialect != Dialect.POSTGRES) {
            return WriterVerificationReport(
                co.datapipelines.authorization.WriterCompatibilityResult(
                    co.datapipelines.authorization.WriterCompatibilityStatus.INCOMPATIBLE,
                    reason = "non_postgresql_dialect",
                ),
            )
        }
        return verifyWithPool(datasourceId, ds, binding.expectedIdentity)
    }

    /** Clears a cached verified identity (for example after explicit operator restoration). */
    fun clearVerifiedCache(datasourceId: String) {
        verifiedIdentities.remove(datasourceId)
    }

    override fun settle(
        decisionId: UUID,
        commandDigest: Digest32,
        datasourceId: String,
        deadline: Instant,
    ): WriterSettlementOutcome {
        val remainingMs = remainingMillis(deadline)
        if (remainingMs <= 0L) return WriterSettlementOutcome.WriterUnavailable("deadline_exceeded")
        val ds =
            resolveVerifiedDatasource(datasourceId)
                ?: return WriterSettlementOutcome.WriterUnavailable("writer_incompatible_or_unavailable")
        return executeBounded(remainingMs, WriterSettlementOutcome.WriterUnavailable("deadline_exceeded")) {
            settleOnPool(ds, decisionId, commandDigest, deadline)
        }
    }

    override fun lookup(
        decisionId: UUID,
        commandDigest: Digest32,
        datasourceId: String,
        deadline: Instant,
    ): WriterLookupOutcome {
        val remainingMs = remainingMillis(deadline)
        if (remainingMs <= 0L) return WriterLookupOutcome.WriterUnavailable("deadline_exceeded")
        val ds =
            resolveVerifiedDatasource(datasourceId)
                ?: return WriterLookupOutcome.WriterUnavailable("writer_incompatible_or_unavailable")
        return executeBounded(remainingMs, WriterLookupOutcome.WriterUnavailable("deadline_exceeded")) {
            lookupOnPool(ds, decisionId, commandDigest, deadline)
        }
    }

    private fun resolveVerifiedDatasource(datasourceId: String): Datasource? {
        val binding = bindings.resolve(datasourceId) ?: return null
        val ds = registry.getVisible(binding.registrationName, binding.workspaceId) ?: return null
        if (ds.dialect != Dialect.POSTGRES) return null
        val expected = binding.expectedIdentity ?: verifiedIdentities[datasourceId]
        val report = verifyWithPool(datasourceId, ds, expected)
        return if (report.isCompatible) ds else null
    }

    private fun verifyWithPool(
        datasourceId: String,
        ds: Datasource,
        expected: WriterDatabaseIdentity?,
    ): WriterVerificationReport =
        try {
            registry.poolFor(ds).leaseConnection().use { conn ->
                val report = verifier.verifyConnection(conn, expected)
                if (report.isCompatible && report.identity != null) {
                    verifiedIdentities.putIfAbsent(datasourceId, report.identity)
                }
                report
            }
        } catch (_: SQLException) {
            WriterVerificationReport(
                co.datapipelines.authorization.WriterCompatibilityResult(
                    co.datapipelines.authorization.WriterCompatibilityStatus.UNAVAILABLE,
                    reason = "writer_pool_unavailable",
                ),
            )
        } catch (_: RuntimeException) {
            WriterVerificationReport(
                co.datapipelines.authorization.WriterCompatibilityResult(
                    co.datapipelines.authorization.WriterCompatibilityStatus.UNAVAILABLE,
                    reason = "writer_pool_unavailable",
                ),
            )
        }

    private fun settleOnPool(
        ds: Datasource,
        decisionId: UUID,
        commandDigest: Digest32,
        deadline: Instant,
    ): WriterSettlementOutcome =
        try {
            registry.poolFor(ds).leaseConnection().use { conn ->
                runSettleTransaction(conn, decisionId, commandDigest, deadline)
            }
        } catch (_: SQLException) {
            WriterSettlementOutcome.WriterUnavailable("writer_sql_error")
        } catch (_: RuntimeException) {
            WriterSettlementOutcome.WriterUnavailable("writer_unavailable")
        }

    private fun runSettleTransaction(
        conn: Connection,
        decisionId: UUID,
        commandDigest: Digest32,
        deadline: Instant,
    ): WriterSettlementOutcome {
        val initialRemaining = remainingMillis(deadline)
        if (initialRemaining <= 0L) return WriterSettlementOutcome.WriterUnavailable("deadline_exceeded")
        val previousAutoCommit = conn.autoCommit
        conn.autoCommit = false
        try {
            applyLocalTimeouts(conn, initialRemaining)
            val result = callCancel(conn, decisionId, commandDigest)
            if (remainingMillis(deadline) <= 0L) {
                rollbackQuietly(conn)
                return WriterSettlementOutcome.WriterUnavailable("deadline_exceeded_before_commit")
            }
            conn.commit()
            return result
        } catch (_: SQLException) {
            rollbackQuietly(conn)
            return WriterSettlementOutcome.WriterUnavailable("cancel_failed_or_timed_out")
        } finally {
            runCatching { conn.autoCommit = previousAutoCommit }
        }
    }

    private fun callCancel(
        conn: Connection,
        decisionId: UUID,
        commandDigest: Digest32,
    ): WriterSettlementOutcome =
        conn.prepareStatement("SELECT status, outcome, receipt_ref FROM dp_settlement.cancel(?, ?)").use { stmt ->
            stmt.setObject(1, decisionId)
            stmt.setBytes(2, commandDigest.bytes())
            stmt.executeQuery().use { rs ->
                if (!rs.next()) return WriterSettlementOutcome.Quarantined("empty_cancel_response")
                mapSettlementRow(
                    status = rs.getString("status"),
                    outcome = rs.getString("outcome"),
                    receiptRef = rs.getObject("receipt_ref", UUID::class.java),
                )
            }
        }

    private fun lookupOnPool(
        ds: Datasource,
        decisionId: UUID,
        commandDigest: Digest32,
        deadline: Instant,
    ): WriterLookupOutcome =
        try {
            registry.poolFor(ds).leaseConnection().use { conn ->
                val remaining = remainingMillis(deadline)
                if (remaining <= 0L) return WriterLookupOutcome.WriterUnavailable("deadline_exceeded")
                val prevAuto = conn.autoCommit
                conn.autoCommit = false
                try {
                    applyLocalTimeouts(conn, remaining)
                    val found = callLookup(conn, decisionId, commandDigest)
                    conn.rollback()
                    found
                } finally {
                    runCatching { conn.autoCommit = prevAuto }
                }
            }
        } catch (_: SQLException) {
            WriterLookupOutcome.WriterUnavailable("lookup_failed")
        } catch (_: RuntimeException) {
            WriterLookupOutcome.WriterUnavailable("writer_unavailable")
        }

    private fun callLookup(
        conn: Connection,
        decisionId: UUID,
        commandDigest: Digest32,
    ): WriterLookupOutcome =
        conn.prepareStatement("SELECT status, outcome, receipt_ref FROM dp_settlement.lookup(?, ?)").use { stmt ->
            stmt.setObject(1, decisionId)
            stmt.setBytes(2, commandDigest.bytes())
            stmt.executeQuery().use(::mapLookupResult)
        }

    private fun mapLookupResult(rs: java.sql.ResultSet): WriterLookupOutcome {
        if (!rs.next()) return WriterLookupOutcome.Quarantined("empty_lookup_response")
        return when (rs.getString("status")) {
            "not_found" -> WriterLookupOutcome.NotFound
            "digest_mismatch" -> WriterLookupOutcome.Quarantined("command_digest_mismatch")
            "found" -> mapFoundLookup(rs.getString("outcome"), rs.getObject("receipt_ref", UUID::class.java))
            else -> WriterLookupOutcome.Quarantined("unexpected_lookup_status")
        }
    }

    private fun mapFoundLookup(
        outcome: String?,
        receiptRef: UUID?,
    ): WriterLookupOutcome {
        val mapped = mapSettlementRow(status = "existing", outcome = outcome, receiptRef = receiptRef)
        return if (mapped is WriterSettlementOutcome.Quarantined) {
            WriterLookupOutcome.Quarantined(mapped.reason)
        } else {
            WriterLookupOutcome.Found(mapped)
        }
    }

    private fun mapSettlementRow(
        status: String?,
        outcome: String?,
        receiptRef: UUID?,
    ): WriterSettlementOutcome {
        if (status == "digest_mismatch") return WriterSettlementOutcome.Quarantined("command_digest_mismatch")
        return when (outcome) {
            "committed" -> {
                receiptRef?.let(WriterSettlementOutcome::Committed)
                    ?: WriterSettlementOutcome.Quarantined("missing_committed_receipt_ref")
            }

            "refused" -> {
                receiptRef?.let(WriterSettlementOutcome::Refused)
                    ?: WriterSettlementOutcome.Quarantined("missing_refused_receipt_ref")
            }

            "cancelled" -> {
                if (receiptRef == null) {
                    WriterSettlementOutcome.Cancelled
                } else {
                    WriterSettlementOutcome.Quarantined("unexpected_cancelled_receipt_ref")
                }
            }

            else -> {
                WriterSettlementOutcome.Quarantined("unexpected_settlement_outcome")
            }
        }
    }

    private fun applyLocalTimeouts(
        conn: Connection,
        remainingMs: Long,
    ) {
        val lockMs = minOf(MAX_LOCK_TIMEOUT_MS, remainingMs).coerceAtLeast(1L)
        val stmtMs = minOf(MAX_STATEMENT_TIMEOUT_MS, remainingMs).coerceAtLeast(1L)
        conn
            .prepareStatement("SELECT pg_catalog.set_config('lock_timeout', ?, true), pg_catalog.set_config('statement_timeout', ?, true)")
            .use { stmt ->
                stmt.setString(1, "${lockMs}ms")
                stmt.setString(2, "${stmtMs}ms")
                stmt.executeQuery().close()
            }
    }

    private fun <T> executeBounded(
        timeoutMs: Long,
        onTimeout: T,
        block: () -> T,
    ): T {
        val future = SETTLE_THREADS.submit<T> { block() }
        return try {
            future.get(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            onTimeout
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            future.cancel(true)
            onTimeout
        } catch (_: Exception) {
            onTimeout
        }
    }

    private fun remainingMillis(deadline: Instant): Long = Duration.between(clock.instant(), deadline).toMillis()

    private fun rollbackQuietly(conn: Connection) {
        runCatching { conn.rollback() }
    }

    companion object {
        const val MAX_LOCK_TIMEOUT_MS = 2_000L
        const val MAX_STATEMENT_TIMEOUT_MS = 5_000L

        private val SETTLE_THREADS =
            Executors.newCachedThreadPool { runnable ->
                Thread(runnable, "write-settlement-${THREAD_SEQ.incrementAndGet()}").apply { isDaemon = true }
            }
        private val THREAD_SEQ = AtomicInteger()
    }
}

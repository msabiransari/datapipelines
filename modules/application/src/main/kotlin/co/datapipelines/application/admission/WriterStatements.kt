package co.datapipelines.application.admission

import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.WriterLookupOutcome
import co.datapipelines.authorization.WriterSettlementOutcome
import java.sql.Connection
import java.sql.ResultSet
import java.util.UUID

/** The packaged v1 routine calls and the one mapping of their rows to typed outcomes. */
internal object WriterStatements {
    const val SET_LOCAL_TIMEOUTS_SQL =
        "SELECT pg_catalog.set_config('lock_timeout', ?, true), pg_catalog.set_config('statement_timeout', ?, true)"
    private const val SET_READ_ONLY_SQL = "SELECT pg_catalog.set_config('transaction_read_only', 'on', true)"
    private const val CLAIM_SQL = "SELECT status, outcome, receipt_ref FROM dp_settlement.claim(?, ?)"
    private const val FINISH_SQL = "SELECT outcome, receipt_ref FROM dp_settlement.finish(?, ?, ?, ?)"
    private const val CANCEL_SQL = "SELECT status, outcome, receipt_ref FROM dp_settlement.cancel(?, ?)"
    private const val LOOKUP_SQL = "SELECT status, outcome, receipt_ref FROM dp_settlement.lookup(?, ?)"
    private const val PARAM_DECISION_ID = 1
    private const val PARAM_COMMAND_DIGEST = 2
    private const val PARAM_OUTCOME = 3
    private const val PARAM_RECEIPT_REF = 4

    sealed interface ClaimResult {
        data object Claimed : ClaimResult

        data class Existing(
            val outcome: WriterSettlementOutcome,
        ) : ClaimResult

        data class Rejected(
            val reason: String,
        ) : ClaimResult
    }

    sealed interface CancelResult {
        data class Cancelled(
            val outcome: WriterSettlementOutcome,
        ) : CancelResult

        data class Existing(
            val outcome: WriterSettlementOutcome,
        ) : CancelResult

        data class Rejected(
            val outcome: WriterSettlementOutcome.Quarantined,
        ) : CancelResult
    }

    /** Makes the transaction already open on [conn] read only; a rollback ends it. */
    fun beginReadOnly(
        operation: WriterOperation,
        conn: Connection,
    ) {
        operation.query(conn, SET_READ_ONLY_SQL) { }
        operation.applyLocalTimeouts(conn)
    }

    fun claim(
        operation: WriterOperation,
        conn: Connection,
        decisionId: UUID,
        commandDigest: Digest32,
    ): ClaimResult =
        callRoutine(operation, conn, CLAIM_SQL, decisionId, commandDigest) { rs ->
            check(rs.next()) { "dp_settlement.claim returned zero rows" }
            when (rs.getString("status")) {
                "claimed" -> ClaimResult.Claimed
                "digest_mismatch" -> ClaimResult.Rejected("command_digest_mismatch")
                "existing" -> ClaimResult.Existing(mapTerminal(rs))
                else -> ClaimResult.Rejected("unexpected_claim_status")
            }
        }

    fun finish(
        operation: WriterOperation,
        conn: Connection,
        decisionId: UUID,
        commandDigest: Digest32,
        outcomeWire: String,
        receiptRef: UUID,
    ) {
        operation.query(conn, FINISH_SQL, {
            setObject(PARAM_DECISION_ID, decisionId)
            setBytes(PARAM_COMMAND_DIGEST, commandDigest.bytes())
            setString(PARAM_OUTCOME, outcomeWire)
            setObject(PARAM_RECEIPT_REF, receiptRef)
        }) { rs -> check(rs.next()) { "dp_settlement.finish returned zero rows" } }
    }

    fun cancel(
        operation: WriterOperation,
        conn: Connection,
        decisionId: UUID,
        commandDigest: Digest32,
    ): CancelResult =
        callRoutine(operation, conn, CANCEL_SQL, decisionId, commandDigest) { rs ->
            if (!rs.next()) {
                CancelResult.Rejected(WriterSettlementOutcome.Quarantined("empty_cancel_response"))
            } else {
                when (rs.getString("status")) {
                    "cancelled" -> {
                        when (val outcome = mapTerminal(rs)) {
                            is WriterSettlementOutcome.Quarantined -> CancelResult.Rejected(outcome)
                            else -> CancelResult.Cancelled(outcome)
                        }
                    }

                    "existing" -> {
                        when (val outcome = mapTerminal(rs)) {
                            is WriterSettlementOutcome.Quarantined -> CancelResult.Rejected(outcome)
                            else -> CancelResult.Existing(outcome)
                        }
                    }

                    "digest_mismatch" -> {
                        CancelResult.Rejected(WriterSettlementOutcome.Quarantined("command_digest_mismatch"))
                    }

                    else -> {
                        CancelResult.Rejected(WriterSettlementOutcome.Quarantined("unexpected_cancel_status"))
                    }
                }
            }
        }

    fun lookup(
        operation: WriterOperation,
        conn: Connection,
        decisionId: UUID,
        commandDigest: Digest32,
    ): WriterLookupOutcome =
        callRoutine(operation, conn, LOOKUP_SQL, decisionId, commandDigest) { rs ->
            if (!rs.next()) {
                WriterLookupOutcome.Quarantined("empty_lookup_response")
            } else {
                when (rs.getString("status")) {
                    "not_found" -> WriterLookupOutcome.NotFound
                    "digest_mismatch" -> WriterLookupOutcome.Quarantined("command_digest_mismatch")
                    "found" -> mapFound(mapTerminal(rs))
                    else -> WriterLookupOutcome.Quarantined("unexpected_lookup_status")
                }
            }
        }

    private fun <T> callRoutine(
        operation: WriterOperation,
        conn: Connection,
        sql: String,
        decisionId: UUID,
        commandDigest: Digest32,
        read: (ResultSet) -> T,
    ): T =
        operation.query(conn, sql, {
            setObject(PARAM_DECISION_ID, decisionId)
            setBytes(PARAM_COMMAND_DIGEST, commandDigest.bytes())
        }, read)

    private fun mapFound(outcome: WriterSettlementOutcome): WriterLookupOutcome =
        if (outcome is WriterSettlementOutcome.Quarantined) {
            WriterLookupOutcome.Quarantined(outcome.reason)
        } else {
            WriterLookupOutcome.Found(outcome)
        }

    private fun mapTerminal(rs: ResultSet): WriterSettlementOutcome {
        val receiptRef = rs.getObject("receipt_ref", UUID::class.java)
        return when (rs.getString("outcome")) {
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
}

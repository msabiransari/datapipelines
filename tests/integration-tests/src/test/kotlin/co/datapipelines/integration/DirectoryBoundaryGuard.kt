package co.datapipelines.integration

import java.sql.Connection
import java.sql.DriverManager

/**
 * Snapshot of the singleton row in `public.auth_directory_readiness` at a class boundary (#1398).
 *
 * Readiness matches `AuthDirectoryReadinessRow.isReady` (`phase == "READY"`, no `hold_reason`,
 * zero `outstanding_conflicts`).
 */
internal sealed interface DirectoryReadinessSnapshot {
    val isReady: Boolean
    val wireText: String

    data object Missing : DirectoryReadinessSnapshot {
        override val isReady: Boolean = false
        override val wireText: String = "MISSING"
    }

    data class Present(
        val phase: String,
        val holdReason: String?,
        val outstandingConflicts: Long,
    ) : DirectoryReadinessSnapshot {
        override val isReady: Boolean
            get() = phase == PHASE_READY && holdReason == null && outstandingConflicts == 0L

        override val wireText: String
            get() =
                when {
                    isReady -> PHASE_READY
                    holdReason != null -> "$phase:$holdReason"
                    outstandingConflicts != 0L -> "$phase:conflicts=$outstandingConflicts"
                    else -> phase
                }
    }

    companion object {
        const val PHASE_READY = "READY"
    }
}

/** Observed shared-database login-directory consistency state at one top-level class boundary (#1398). */
internal sealed interface DirectoryBoundaryState {
    data object NotApplicable : DirectoryBoundaryState

    data class Observed(
        val orphanIdentities: Long,
        val unmatchedPeople: Long,
        val readiness: DirectoryReadinessSnapshot,
    ) : DirectoryBoundaryState {
        val isHealthy: Boolean
            get() = orphanIdentities == 0L && unmatchedPeople == 0L && readiness.isReady

        fun describe(): String {
            val readinessText =
                when (readiness) {
                    DirectoryReadinessSnapshot.Missing -> {
                        "MISSING"
                    }

                    is DirectoryReadinessSnapshot.Present -> {
                        "${readiness.wireText}(phase=${readiness.phase}, " +
                            "holdReason=${readiness.holdReason ?: "none"}, " +
                            "outstandingConflicts=${readiness.outstandingConflicts})"
                    }
                }
            return "orphanIdentities=$orphanIdentities unmatchedPeople=$unmatchedPeople readiness=$readinessText"
        }
    }
}

/** Pure outcome of evaluating one class boundary against the previous observed state in the JVM. */
internal data class DirectoryBoundaryDecision(
    val nextRemembered: DirectoryBoundaryState.Observed?,
    val failureMessage: String?,
)

/**
 * Read-only class-boundary guard for the shared test database's login directory (#1398).
 *
 * Mirrors step 5 of `db/reconciliation/V78__shared_login_directory_reconcile.sql` on the shared
 * `datapipelines_e2e` database without writing to readiness or running reconciliation.
 */
internal object DirectoryBoundaryGuard {
    private const val TABLES_EXIST_SQL =
        "SELECT to_regclass('public.users') IS NOT NULL " +
            "AND to_regclass('public.auth_identities') IS NOT NULL " +
            "AND to_regclass('public.auth_directory_readiness') IS NOT NULL"

    private const val ORPHAN_IDENTITIES_SQL =
        "SELECT COUNT(*) FROM public.auth_identities ai " +
            "WHERE ai.side = 'system' " +
            "AND NOT EXISTS (" +
            "SELECT 1 FROM public.users u WHERE u.auth_identity_id = ai.id AND u.id = ai.local_account_id" +
            ")"

    private const val UNMATCHED_PEOPLE_SQL =
        "SELECT COUNT(*) FROM public.users u " +
            "LEFT JOIN public.auth_identities ai " +
            "ON ai.id = u.auth_identity_id " +
            "AND ai.side = 'system' " +
            "AND ai.local_account_id = u.id " +
            "AND ai.normalized_email = u.email " +
            "WHERE u.kind = 'human' AND ai.id IS NULL"

    private const val READINESS_SQL =
        "SELECT phase, hold_reason, outstanding_conflicts " +
            "FROM public.auth_directory_readiness WHERE singleton_key = 1"

    internal fun evaluate(
        previous: DirectoryBoundaryState.Observed?,
        current: DirectoryBoundaryState,
        className: String,
        pid: Long,
        seq: Int,
    ): DirectoryBoundaryDecision =
        when (current) {
            DirectoryBoundaryState.NotApplicable -> {
                DirectoryBoundaryDecision(nextRemembered = previous, failureMessage = null)
            }

            is DirectoryBoundaryState.Observed -> {
                evaluateObserved(previous, current, className, pid, seq)
            }
        }

    private fun evaluateObserved(
        previous: DirectoryBoundaryState.Observed?,
        current: DirectoryBoundaryState.Observed,
        className: String,
        pid: Long,
        seq: Int,
    ): DirectoryBoundaryDecision {
        if (current.isHealthy || current == previous) {
            return DirectoryBoundaryDecision(nextRemembered = current, failureMessage = null)
        }
        val previousText = previous?.describe() ?: "none"
        val message =
            "Class-boundary login directory check failed after $className (pid=$pid seq=$seq): " +
                "current=[${current.describe()}], previous=[$previousText]. " +
                "Delete the directory row with the person, see DEVELOPMENT.md §9.1."
        return DirectoryBoundaryDecision(nextRemembered = current, failureMessage = message)
    }

    internal fun formatTraceLine(
        pid: Long,
        seq: Int,
        className: String,
        state: DirectoryBoundaryState,
    ): String =
        when (state) {
            DirectoryBoundaryState.NotApplicable -> {
                "[DIRECTORY-BOUNDARY] pid=$pid seq=$seq class=$className " +
                    "orphanIdentities=NA unmatchedPeople=NA readiness=NA"
            }

            is DirectoryBoundaryState.Observed -> {
                "[DIRECTORY-BOUNDARY] pid=$pid seq=$seq class=$className " +
                    "orphanIdentities=${state.orphanIdentities} " +
                    "unmatchedPeople=${state.unmatchedPeople} " +
                    "readiness=${state.readiness.wireText}"
            }
        }

    internal fun readIfApplicable(): DirectoryBoundaryState {
        if (!SharedE2e.isPostgresStarted) return DirectoryBoundaryState.NotApplicable
        val pg = SharedE2e.postgres
        return DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { conn ->
            conn.isReadOnly = true
            readFromConnection(conn)
        }
    }

    private fun readFromConnection(conn: Connection): DirectoryBoundaryState {
        if (!hasDirectoryTables(conn)) return DirectoryBoundaryState.NotApplicable
        return DirectoryBoundaryState.Observed(
            orphanIdentities = queryLong(conn, ORPHAN_IDENTITIES_SQL),
            unmatchedPeople = queryLong(conn, UNMATCHED_PEOPLE_SQL),
            readiness = queryReadiness(conn),
        )
    }

    private fun hasDirectoryTables(conn: Connection): Boolean =
        conn.createStatement().use { st ->
            st.executeQuery(TABLES_EXIST_SQL).use { rs ->
                rs.next() && rs.getBoolean(1)
            }
        }

    private fun queryLong(
        conn: Connection,
        sql: String,
    ): Long =
        conn.createStatement().use { st ->
            st.executeQuery(sql).use { rs ->
                check(rs.next()) { "Expected single count row for directory boundary query" }
                rs.getLong(1)
            }
        }

    private fun queryReadiness(conn: Connection): DirectoryReadinessSnapshot =
        conn.createStatement().use { st ->
            st.executeQuery(READINESS_SQL).use { rs ->
                if (!rs.next()) {
                    DirectoryReadinessSnapshot.Missing
                } else {
                    DirectoryReadinessSnapshot.Present(
                        phase = rs.getString(1),
                        holdReason = rs.getString(2),
                        outstandingConflicts = rs.getLong(3),
                    )
                }
            }
        }
}

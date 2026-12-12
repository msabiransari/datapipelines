package co.datapipelines.auth

import java.util.UUID

/**
 * Transaction-boundary hook invoked inside the same PostgreSQL transaction as an assisted
 * factor reset (#1237, dp-auth-spec §4). Future OAuth/MCP lanes (#1239/#1241) register hooks
 * to invalidate delegated tokens and consents atomically without #1237 reading future tables.
 */
fun interface MfaFactorResetHook {
    fun onFactorReset(
        memberId: UUID,
        newEpoch: Int,
    )
}

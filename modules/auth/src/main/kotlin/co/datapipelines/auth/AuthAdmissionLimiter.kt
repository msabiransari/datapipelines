package co.datapipelines.auth

/**
 * Shared distributed admission limiter port for MFA, OAuth protocol, visitor and delegated MCP
 * rate budgets (#1237, dp-auth-spec §4).
 *
 * Declared in `auth` so `auth` and `mcp-server` stay free of Redis dependencies; `web` supplies
 * the atomic Redis implementation (`RedisAuthAdmissionLimiter`). Fails closed with [Decision.Unavailable]
 * whenever the shared store cannot answer.
 */
fun interface AuthAdmissionLimiter {
    /**
     * Attempts to consume one unit from the per-minute [bucket] for [key] under [limitPerMinute].
     */
    fun tryAcquire(
        bucket: String,
        key: String,
        limitPerMinute: Int,
    ): Decision

    sealed interface Decision {
        data object Allowed : Decision

        data class Exhausted(
            val retryAfterSeconds: Long,
        ) : Decision

        data class Unavailable(
            val reason: String,
        ) : Decision
    }

    companion object {
        const val MFA_BUCKET = "mfa"

        /** Fail-closed fallback when no Redis adapter is wired. */
        val UNAVAILABLE: AuthAdmissionLimiter = AuthAdmissionLimiter { _, _, _ -> Decision.Unavailable("no_limiter_configured") }
    }
}

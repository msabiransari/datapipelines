package co.datapipelines.auth.oauth.web

import co.datapipelines.auth.AuthAdmissionLimiter
import co.datapipelines.auth.AuthAdmissionLimiter.Decision
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.oauth.OauthError
import jakarta.servlet.http.HttpServletRequest
import java.util.UUID

/**
 * The two shared minute budgets of the protocol (#1239 §A.1): one per trusted client address and one per registered client.
 * A request pays each at most once. Only a registration the store knows names a client budget, so an invented id never
 * creates one. Without the limiter's answer nothing protected runs.
 */
class OauthBudgets(
    private val limiter: AuthAdmissionLimiter,
    private val limits: AuthProperties.OAuth,
    private val addressOf: (HttpServletRequest) -> String,
) {
    fun chargeAddress(request: HttpServletRequest) =
        require(once(request, ADDRESS_BUCKET) { limiter.tryAcquire(ADDRESS_BUCKET, addressOf(request), limits.authorizePerIp) })

    fun chargeClient(
        request: HttpServletRequest,
        clientId: UUID,
    ) = require(askClient(request, clientId))

    /** The client's charge as an answer, for a step that decides itself when it is due. */
    fun askClient(
        request: HttpServletRequest,
        clientId: UUID,
    ): Decision = once(request, CLIENT_BUCKET) { limiter.tryAcquire(CLIENT_BUCKET, clientId.toString(), limits.tokenPerClient) }

    /** A request refused before anyone was named still costs its sender. */
    fun chargeUnnamed(request: HttpServletRequest) {
        if (request.getAttribute(PAID + CLIENT_BUCKET) == null) chargeAddress(request)
    }

    private fun once(
        request: HttpServletRequest,
        bucket: String,
        acquire: () -> Decision,
    ): Decision {
        if (request.getAttribute(PAID + bucket) != null) return Decision.Allowed
        request.setAttribute(PAID + bucket, true)
        return acquire()
    }

    private fun require(decision: Decision) {
        when (decision) {
            Decision.Allowed -> Unit
            is Decision.Exhausted -> throw OauthRefusal(OauthError.RATE_LIMITED, decision.retryAfterSeconds)
            is Decision.Unavailable -> throw OauthRefusal(OauthError.TEMPORARILY_UNAVAILABLE)
        }
    }

    companion object {
        const val ADDRESS_BUCKET = "oauth-ip"
        const val CLIENT_BUCKET = "oauth-client"
        private const val PAID = "co.datapipelines.auth.oauth.paid."
    }
}

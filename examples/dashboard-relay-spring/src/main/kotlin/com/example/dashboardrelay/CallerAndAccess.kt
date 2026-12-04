package com.example.dashboardrelay

import org.springframework.web.server.ServerWebExchange

/**
 * WHO IS CALLING (R3). The first of the two places a host replaces with its own rules. Return the signed-in person's
 * id, or null when nobody is signed in. It is resolved once, when the request arrives (R22). A real application reads
 * the person its own sign-in established on [exchange] (with Spring Security, the exchange's principal, which its
 * security filter sets when it runs before the relay: README, "Your sign-in and forged requests"). It is a suspending
 * function, so awaiting that sign-in never blocks an event loop. The example's header check below is not security.
 */
interface CallerResolver {
    suspend fun caller(exchange: ServerWebExchange): String?
}

/**
 * MAY THIS PERSON OPEN THIS DASHBOARD (R4). The second place a host replaces: answer whether [caller] may open the
 * dashboard [dashboardId]. A refusal is the same 404 as an unknown id. A suspending function, so a host's own lookup is
 * awaited, never blocking.
 */
interface DashboardAccess {
    suspend fun mayOpen(
        caller: String,
        dashboardId: String,
    ): Boolean
}

/** The example's sign-in, as the Node example has it: `none` admits everyone, `header` reads `X-Example-User`. */
class ExampleHeaderCallerResolver(
    private val mode: SignIn,
) : CallerResolver {
    override suspend fun caller(exchange: ServerWebExchange): String? =
        when (mode) {
            SignIn.NONE -> "anonymous"
            SignIn.HEADER -> exchange.request.headers.getFirst(HEADER)?.takeIf { it.isNotEmpty() }
        }

    companion object {
        const val HEADER = "X-Example-User"
    }
}

/** The example's rule: the `RELAY_ALLOWED_DASHBOARDS` list, or every dashboard the key covers for `*` (null). */
class AllowListDashboardAccess(
    private val allowed: Set<String>?,
) : DashboardAccess {
    override suspend fun mayOpen(
        caller: String,
        dashboardId: String,
    ): Boolean = allowed == null || dashboardId in allowed
}

package com.example.dashboardrelay

import org.springframework.http.server.reactive.ServerHttpRequest

/**
 * WHO IS CALLING (R3). The first of the two places a host replaces with its own rules. Return the signed-in person's
 * id, or null when nobody is signed in. A real application reads its own session here, normally through its security
 * filter chain (a session cookie, a token); the example's header check below is not security.
 */
fun interface CallerResolver {
    fun caller(request: ServerHttpRequest): String?
}

/**
 * MAY THIS PERSON OPEN THIS DASHBOARD (R4). The second place a host replaces: answer whether [caller] may open the
 * dashboard [dashboardId]. A refusal is the same 404 as an unknown id.
 */
fun interface DashboardAccess {
    fun mayOpen(
        caller: String,
        dashboardId: String,
    ): Boolean
}

/** The example's sign-in, as the Node example has it: `none` admits everyone, `header` reads `X-Example-User`. */
class ExampleHeaderCallerResolver(
    private val mode: SignIn,
) : CallerResolver {
    override fun caller(request: ServerHttpRequest): String? =
        when (mode) {
            SignIn.NONE -> "anonymous"
            SignIn.HEADER -> request.headers.getFirst(HEADER)?.takeIf { it.isNotEmpty() }
        }

    companion object {
        const val HEADER = "X-Example-User"
    }
}

/** The example's rule: the `RELAY_ALLOWED_DASHBOARDS` list, or every dashboard the key covers for `*` (null). */
class AllowListDashboardAccess(
    private val allowed: Set<String>?,
) : DashboardAccess {
    override fun mayOpen(
        caller: String,
        dashboardId: String,
    ): Boolean = allowed == null || dashboardId in allowed
}

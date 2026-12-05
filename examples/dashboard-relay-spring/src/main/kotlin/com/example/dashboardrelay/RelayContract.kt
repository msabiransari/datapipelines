package com.example.dashboardrelay

/**
 * The facts of the relay contract (docs/dashboard-relay.md) that this relay is built from, written once: the four
 * routes, the relay's eight codes, the three header lists and the client's file paths. The repository's parity test
 * reads this file and compares it with the document, so a code, a header or a status changed here and not there is red.
 */
object RelayContract {
    /** The relay's own codes (section 3.5) and their statuses, the only codes the relay answers with (R21). */
    enum class Code(
        val status: Int,
        val code: String,
    ) {
        NOT_FOUND(404, "proxy.not_found"),
        UNAUTHENTICATED(401, "proxy.unauthenticated"),
        BODY_TOO_LARGE(413, "proxy.body_too_large"),
        BUSY(503, "proxy.busy"),
        UPSTREAM_UNREACHABLE(502, "proxy.upstream_unreachable"),
        UPSTREAM_INVALID(502, "proxy.upstream_invalid"),
        UPSTREAM_TIMEOUT(504, "proxy.upstream_timeout"),
        FAILED(500, "proxy.failed"),
    }

    /**
     * R7: the headers sent upstream on the four routes, and nothing else. A null value is copied from the browser
     * (`accept`, and `content-type` on a POST only) or made by the relay (the key, a fresh correlation id, and the end
     * user's id from [CallerResolver.endUserIdFor] whenever a person is signed in, #1124).
     */
    val SENT_UPSTREAM_HEADERS: Map<String, String?> =
        linkedMapOf(
            "dp-api-key" to null,
            "accept" to null,
            "content-type" to null,
            "accept-encoding" to "identity",
            "dp-correlation-id" to null,
            "dp-end-user-id" to null,
        )

    /** R12: the headers passed back from the upstream answer when present. Nothing else passes. */
    val PASS_RESPONSE_HEADERS: List<String> = listOf("content-type", "retry-after", "dp-correlation-id")

    /** R12: the headers the relay sets on every answer of the four routes, its own envelopes included. */
    val SET_RUNTIME_HEADERS: Map<String, String> =
        linkedMapOf(
            "cache-control" to "no-store, no-transform",
            "x-accel-buffering" to "no",
            "x-content-type-options" to "nosniff",
        )

    /** S3: the headers sent upstream for a client file, copied when the browser sent them; never the key. */
    val SENT_FILE_HEADERS: List<String> = listOf("accept", "if-none-match")

    /** S4: the headers passed back on a client file; the relay sets `x-content-type-options: nosniff` too. */
    val PASS_FILE_HEADERS: List<String> = listOf("content-type", "content-length", "etag", "cache-control")

    /** R25: the request headers the page may send, named in the preflight; the sign-in header is this example's. */
    const val PREFLIGHT_ALLOW_HEADERS = "Accept, Content-Type, X-Example-User"
    const val EXPOSE_HEADERS = "Retry-After, DP-Correlation-Id"

    /** R8: the largest POST body the contract allows. */
    const val MAX_BODY_BYTES = 262_144

    /** The four routes of R1. `{id}` and `{refresh}` are lower-case UUID text. */
    enum class Route(
        val method: String,
        val stream: Boolean,
        private val shape: String,
    ) {
        CONFIG("GET", false, "/api/v1/dashboards/{id}/runtime/config"),
        PARAMETERS("POST", false, "/api/v1/dashboards/{id}/runtime/parameters"),
        VISUALIZATIONS("POST", true, "/api/v1/dashboards/{id}/runtime/visualizations"),
        ABORT("POST", false, "/api/v1/dashboards/{id}/runtime/refreshes/{refresh}/abort"),
        ;

        /** The name the log line and the observation records use. */
        val logName: String = name.lowercase()

        internal val exact = Regex("^" + shape.replace("{id}", "($UUID)").replace("{refresh}", "($UUID)") + "$")
        internal val loose = Regex("^" + shape.replace("{id}", "([^/]+)").replace("{refresh}", "([^/]+)") + "$")
    }

    /** A matched route and its dashboard id. */
    data class Match(
        val route: Route,
        val dashboardId: String,
    )

    /** R1, R2: the route for this method and path (the base path already removed), or null. */
    fun match(
        method: String,
        relPath: String,
    ): Match? {
        val route = Route.entries.firstOrNull { it.method == method && it.loose.matches(relPath) } ?: return null
        val ids = route.exact.matchEntire(relPath) ?: return null
        return Match(route, ids.groupValues[1])
    }

    /** R25: whether the path has the shape of one of the four routes, whatever its ids (the preflight's test). */
    fun hasRouteShape(relPath: String): Boolean = Route.entries.any { it.loose.matches(relPath) }

    /** S2: the client's file paths, exactly. */
    fun isClientFile(relPath: String): Boolean {
        if (relPath == "/js/datapipelines.js" || relPath == "/css/datapipelines.css") return true
        if (THEME.matches(relPath)) return true
        val font = FONT.matchEntire(relPath) ?: return false
        return font.groupValues.drop(1).all { SEGMENT.matches(it) && it != "." && it != ".." }
    }

    /** UUID text in lower case, as Datapipelines writes it (R1). */
    const val UUID = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"

    private val THEME = Regex("^/css/datapipelines-theme-[a-z]{1,40}\\.css$")
    private val FONT = Regex("^/vendor/fonts/([^/]+)/([^/]+)$")
    private val SEGMENT = Regex("^[A-Za-z0-9._-]{1,100}$")
}

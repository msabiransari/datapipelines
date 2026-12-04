package com.example.dashboardrelay

import com.example.dashboardrelay.RelayRequest.Ending
import kotlinx.coroutines.reactor.awaitSingleOrNull
import kotlinx.coroutines.withContext
import org.springframework.core.Ordered
import org.springframework.core.io.buffer.DataBufferLimitException
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.http.HttpMethod
import org.springframework.web.server.CoWebFilter
import org.springframework.web.server.CoWebFilterChain
import org.springframework.web.server.ServerWebExchange
import java.util.UUID
import kotlin.coroutines.EmptyCoroutineContext

/**
 * The relay: the steps of docs/dashboard-relay.md section 5, in its order, for every request under the base path `B`.
 * Requests outside `B` go on to the host's own handlers. Each request under `B` is one coroutine ([RelayRequest]) on the
 * event loop of the browser's connection, and never ends with an error signal: every failure is answered here, with an
 * envelope before the headers and a cut after them.
 *
 * Its order among the host's filters is the setting `relay.filter-order`, first of all by default, so nothing of the
 * host's wraps or holds the relay's answers (R15). A host whose own sign-in or forged-request check must run first
 * orders the relay after its security filter (README, "Your sign-in and forged requests").
 */
class RelayFilter(
    private val settings: RelaySettings,
    private val callers: CallerResolver,
    private val access: DashboardAccess,
    private val upstream: UpstreamCalls,
    private val log: RequestLog,
    private val taps: RelayTaps,
) : CoWebFilter(),
    Ordered {
    /** R19: the open streams. */
    val places = StreamPlaces(settings.maxStreams)

    override fun getOrder(): Int = settings.filterOrder

    override suspend fun filter(
        exchange: ServerWebExchange,
        chain: CoWebFilterChain,
    ) {
        // R1, R2: the request target exactly as the browser sent it, before any decoding or normalization.
        val target = Answers.rawTarget(exchange.request)
        val queryAt = target.indexOf('?')
        val rawPath = if (queryAt < 0) target else target.substring(0, queryAt)
        val base = settings.basePath
        val rel =
            when {
                base.isEmpty() -> rawPath
                rawPath == base -> "/"
                rawPath.startsWith("$base/") -> rawPath.substring(base.length)
                else -> return chain.filter(exchange)
            }
        val request = RelayRequest(exchange.response, LogEntry(UUID.randomUUID().toString()), log)
        withContext(loopDispatcher(exchange.response) ?: EmptyCoroutineContext) {
            request.run { handle(exchange, rel, queryAt >= 0, request) }
        }
    }

    private suspend fun handle(
        exchange: ServerWebExchange,
        rel: String,
        hasQuery: Boolean,
        request: RelayRequest,
    ) {
        val method = exchange.request.method.name()
        if (hasQuery) return refuse(request, RelayContract.Code.NOT_FOUND)
        if (method == "OPTIONS") {
            // R25: the preflight, before any method check: no sign-in, nothing upstream.
            val origin = settings.allowedOrigin
            if (origin != null && exchange.request.headers.getFirst("origin") == origin && RelayContract.hasRouteShape(rel)) {
                request.end(Ending.Preflight(origin))
                return
            }
            return refuse(request, RelayContract.Code.NOT_FOUND)
        }
        if (settings.clientFiles && (method == "GET" || method == "HEAD") && RelayContract.isClientFile(rel)) {
            return relayFile(exchange, rel, request)
        }
        val match = RelayContract.match(method, rel) ?: return refuse(request, RelayContract.Code.NOT_FOUND)
        val entry = request.entry
        entry.route = match.route.logName
        entry.dashboard = match.dashboardId
        request.cors = Answers.cors(exchange.request, settings.allowedOrigin)
        // R3: who is calling, once, at arrival (R22).
        val caller = callers.caller(exchange) ?: return refuse(request, RelayContract.Code.UNAUTHENTICATED)
        // R4: the same 404 as an unknown id.
        if (!access.mayOpen(caller, match.dashboardId)) return refuse(request, RelayContract.Code.NOT_FOUND)
        if (match.route.stream) {
            // R19: the stream place is checked and taken in one step, before the body is read; from here the request's
            // ending owns it and gives it back on every ending.
            if (!places.take()) return refuse(request, RelayContract.Code.BUSY, RETRY_AFTER)
            request.hold(places)
        }
        val body =
            try {
                readBody(exchange, method)
            } catch (tooLarge: DataBufferLimitException) {
                // R8: above the limit, refused before any upstream call.
                return refuse(request, RelayContract.Code.BODY_TOO_LARGE)
            }
        val plan =
            CallPlan(
                method = HttpMethod.valueOf(method),
                relPath = rel,
                // #1124: the end user's id from the relay's own sign-in result only, never the browser's word.
                upstreamHeaders = runtimeHeaders(exchange, method, entry.correlation, callers.endUserIdFor(caller)),
                body = body.takeIf { method == "POST" },
                stream = match.route.stream,
                file = false,
                passHeaders = RelayContract.PASS_RESPONSE_HEADERS,
                setHeaders = RelayContract.SET_RUNTIME_HEADERS,
                cors = request.cors,
            )
        request.tap = taps.open(tapped(exchange, plan, match.route.logName, match.dashboardId, entry.correlation))
        RelayCall(request, plan, settings, upstream, NettyBrowserWire(exchange.response), exchange.response).run()
    }

    /** S2 to S5: a client file, no sign-in (S6), no key (S3), none of R25's headers (S4). */
    private suspend fun relayFile(
        exchange: ServerWebExchange,
        rel: String,
        request: RelayRequest,
    ) {
        request.entry.route = FILE_ROUTE
        val headers = linkedMapOf("accept-encoding" to "identity")
        for (name in RelayContract.SENT_FILE_HEADERS) {
            exchange.request.headers.getFirst(name)?.let { headers[name] = it }
        }
        val plan =
            CallPlan(
                method = exchange.request.method,
                relPath = rel,
                upstreamHeaders = headers,
                body = null,
                stream = false,
                file = true,
                passHeaders = RelayContract.PASS_FILE_HEADERS,
                setHeaders = mapOf("x-content-type-options" to "nosniff"),
                cors = emptyMap(),
            )
        request.tap = taps.open(tapped(exchange, plan, FILE_ROUTE, null, request.entry.correlation))
        RelayCall(request, plan, settings, upstream, NettyBrowserWire(exchange.response), exchange.response).run()
    }

    /** R7: exactly these headers travel upstream; everything else the browser sent stays here. */
    private fun runtimeHeaders(
        exchange: ServerWebExchange,
        method: String,
        correlation: String,
        endUser: String?,
    ): Map<String, String> {
        val browser = exchange.request.headers
        val out = linkedMapOf<String, String>()
        for ((name, fixed) in RelayContract.SENT_UPSTREAM_HEADERS) {
            val value =
                when (name) {
                    "dp-api-key" -> settings.key.value
                    "dp-correlation-id" -> correlation
                    "dp-end-user-id" -> endUser
                    "content-type" -> if (method == "POST") browser.getFirst(name) else null
                    "accept" -> browser.getFirst(name)
                    else -> fixed
                }
            if (value != null) out[name] = value
        }
        return out
    }

    /**
     * R8: the body byte for byte, at most the limit; above it, the read stops with [DataBufferLimitException]. The
     * joined buffer is copied and released inside the publisher chain, before the value reaches this coroutine, so a
     * request cancelled between the buffer's delivery and the coroutine's resumption holds no counted buffer (L7).
     */
    private suspend fun readBody(
        exchange: ServerWebExchange,
        method: String,
    ): ByteArray {
        if (method != "POST") return ByteArray(0)
        return DataBufferUtils
            .join(exchange.request.body, settings.maxBodyBytes)
            .map { joined ->
                try {
                    ByteArray(joined.readableByteCount()).also { bytes -> joined.read(bytes) }
                } finally {
                    DataBufferUtils.release(joined)
                }
            }.awaitSingleOrNull() ?: ByteArray(0)
    }

    /** R21: the relay's own answer; R25's headers ride on it once a route matched (the request's [RelayRequest.cors]). */
    private fun refuse(
        request: RelayRequest,
        code: RelayContract.Code,
        extra: Map<String, String> = emptyMap(),
    ) {
        request.end(Ending.Refuse(code, request.cors + extra))
    }

    private fun tapped(
        exchange: ServerWebExchange,
        plan: CallPlan,
        route: String,
        dashboard: String?,
        correlation: String,
    ): TappedAnswer {
        val request = exchange.request
        val host = request.headers.getFirst("host") ?: "unknown"
        return TappedAnswer(
            method = plan.method.name(),
            relPath = plan.relPath,
            route = route,
            dashboard = dashboard,
            stream = plan.stream,
            correlation = correlation,
            ifNoneMatch = request.headers.getFirst("if-none-match"),
            body = plan.body,
            relayBase = "${if (request.sslInfo != null) "https" else "http"}://$host",
            relayPort = request.localAddress?.port ?: 0,
        )
    }

    private companion object {
        const val FILE_ROUTE = "file"
        val RETRY_AFTER = mapOf("retry-after" to "1")
    }
}

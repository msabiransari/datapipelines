package com.example.dashboardrelay

import org.springframework.core.Ordered
import org.springframework.core.io.buffer.DataBufferLimitException
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.http.HttpMethod
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebFilter
import org.springframework.web.server.WebFilterChain
import reactor.core.publisher.Mono
import java.util.UUID

/**
 * The relay: the steps of docs/dashboard-relay.md section 5, in its order, for every request under the base path `B`.
 * Requests outside `B` go on to the host's own handlers. The filter runs first among the host's filters, so nothing
 * of the host's wraps or holds the relay's answers (R15), and it never ends with an error signal: every failure is
 * answered here, with an envelope before the headers and a cut after them.
 */
class RelayFilter(
    private val settings: RelaySettings,
    private val callers: CallerResolver,
    private val access: DashboardAccess,
    private val upstream: UpstreamClient,
    private val log: RequestLog,
    private val taps: RelayTaps,
) : WebFilter,
    Ordered {
    private val places = StreamPlaces(settings.maxStreams)

    override fun getOrder(): Int = Ordered.HIGHEST_PRECEDENCE

    override fun filter(
        exchange: ServerWebExchange,
        chain: WebFilterChain,
    ): Mono<Void> {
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
        val entry = LogEntry(UUID.randomUUID().toString())
        return Mono
            .defer { handle(exchange, rel, queryAt >= 0, entry) }
            .onErrorResume {
                // An unexpected failure: proxy.failed before the headers, a cut after them (R17, R21).
                if (exchange.response.isCommitted) {
                    Answers.nativeOf(exchange.response).withConnection { connection -> connection.dispose() }
                    Mono.empty()
                } else {
                    refuse(exchange, entry, RelayContract.Code.FAILED, emptyMap())
                }
            }
    }

    private fun handle(
        exchange: ServerWebExchange,
        rel: String,
        hasQuery: Boolean,
        entry: LogEntry,
    ): Mono<Void> {
        val request = exchange.request
        val method = request.method.name()
        if (hasQuery) return refuse(exchange, entry, RelayContract.Code.NOT_FOUND, emptyMap())
        if (method == "OPTIONS") {
            // R25: the preflight, before any method check: no sign-in, nothing upstream.
            val origin = settings.allowedOrigin
            if (origin != null && request.headers.getFirst("origin") == origin && RelayContract.hasRouteShape(rel)) {
                entry.status = NO_CONTENT
                return Answers.preflight(exchange.response, origin).doFinally { log.write(entry) }
            }
            return refuse(exchange, entry, RelayContract.Code.NOT_FOUND, emptyMap())
        }
        if (settings.clientFiles && (method == "GET" || method == "HEAD") && RelayContract.isClientFile(rel)) {
            return relayFile(exchange, rel, entry)
        }
        val match = RelayContract.match(method, rel) ?: return refuse(exchange, entry, RelayContract.Code.NOT_FOUND, emptyMap())
        entry.route = match.route.logName
        entry.dashboard = match.dashboardId
        val cors = Answers.cors(request, settings.allowedOrigin)
        // R3: who is calling, once, at arrival (R22).
        val caller = callers.caller(request) ?: return refuse(exchange, entry, RelayContract.Code.UNAUTHENTICATED, cors)
        // R4: the same 404 as an unknown id.
        if (!access.mayOpen(caller, match.dashboardId)) return refuse(exchange, entry, RelayContract.Code.NOT_FOUND, cors)
        // R19: the stream place is checked and taken in one step, before the body is read.
        val place = if (match.route.stream) places else null
        if (place != null && !place.take()) return refuse(exchange, entry, RelayContract.Code.BUSY, cors + RETRY_AFTER)
        return readBody(exchange, method)
            .flatMap { body ->
                val headers = runtimeHeaders(exchange, method, entry.correlation)
                val plan =
                    CallPlan(
                        method = HttpMethod.valueOf(method),
                        relPath = rel,
                        upstreamHeaders = headers,
                        body = body.takeIf { method == "POST" },
                        stream = match.route.stream,
                        file = false,
                        passHeaders = RelayContract.PASS_RESPONSE_HEADERS,
                        setHeaders = RelayContract.SET_RUNTIME_HEADERS,
                        cors = cors,
                    )
                val tap = taps.open(tapped(exchange, plan, match.route.logName, match.dashboardId, entry))
                RelayCall(exchange, plan, settings, upstream, log, entry, tap, place).run()
            }.onErrorResume(DataBufferLimitException::class.java) {
                // R8: above the limit, refused before any upstream call.
                place?.giveBack()
                refuse(exchange, entry, RelayContract.Code.BODY_TOO_LARGE, cors)
            }
    }

    /** S2 to S5: a client file, no sign-in (S6), no key (S3), none of R25's headers (S4). */
    private fun relayFile(
        exchange: ServerWebExchange,
        rel: String,
        entry: LogEntry,
    ): Mono<Void> {
        entry.route = FILE_ROUTE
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
        val tap = taps.open(tapped(exchange, plan, FILE_ROUTE, null, entry))
        return RelayCall(exchange, plan, settings, upstream, log, entry, tap, null).run()
    }

    /** R7: exactly these headers travel upstream; everything else the browser sent stays here. */
    private fun runtimeHeaders(
        exchange: ServerWebExchange,
        method: String,
        correlation: String,
    ): Map<String, String> {
        val browser = exchange.request.headers
        val out = linkedMapOf<String, String>()
        for ((name, fixed) in RelayContract.SENT_UPSTREAM_HEADERS) {
            val value =
                when (name) {
                    "dp-api-key" -> settings.key.value
                    "dp-correlation-id" -> correlation
                    "content-type" -> if (method == "POST") browser.getFirst(name) else null
                    "accept" -> browser.getFirst(name)
                    else -> fixed
                }
            if (value != null) out[name] = value
        }
        return out
    }

    /** R8: the body byte for byte, at most the limit; above it, the read stops with [DataBufferLimitException]. */
    private fun readBody(
        exchange: ServerWebExchange,
        method: String,
    ): Mono<ByteArray> {
        if (method != "POST") return Mono.just(ByteArray(0))
        return DataBufferUtils
            .join(exchange.request.body, settings.maxBodyBytes)
            .map { joined ->
                val bytes = ByteArray(joined.readableByteCount())
                joined.read(bytes)
                DataBufferUtils.release(joined)
                bytes
            }.defaultIfEmpty(ByteArray(0))
    }

    private fun refuse(
        exchange: ServerWebExchange,
        entry: LogEntry,
        code: RelayContract.Code,
        extra: Map<String, String>,
    ): Mono<Void> {
        entry.status = code.status
        return Answers.envelope(exchange.response, code, extra).doFinally { log.write(entry) }
    }

    private fun tapped(
        exchange: ServerWebExchange,
        plan: CallPlan,
        route: String,
        dashboard: String?,
        entry: LogEntry,
    ): TappedAnswer {
        val request = exchange.request
        val host = request.headers.getFirst("host") ?: "unknown"
        return TappedAnswer(
            method = plan.method.name(),
            relPath = plan.relPath,
            route = route,
            dashboard = dashboard,
            stream = plan.stream,
            correlation = entry.correlation,
            ifNoneMatch = request.headers.getFirst("if-none-match"),
            body = plan.body,
            relayBase = "${if (request.sslInfo != null) "https" else "http"}://$host",
            relayPort = request.localAddress?.port ?: 0,
        )
    }

    private companion object {
        const val NO_CONTENT = 204
        const val FILE_ROUTE = "file"
        val RETRY_AFTER = mapOf("retry-after" to "1")
    }
}

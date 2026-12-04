package com.example.dashboardrelay

import org.springframework.http.HttpStatusCode
import org.springframework.http.server.reactive.ServerHttpRequest
import org.springframework.http.server.reactive.ServerHttpRequestDecorator
import org.springframework.http.server.reactive.ServerHttpResponse
import org.springframework.http.server.reactive.ServerHttpResponseDecorator
import reactor.core.publisher.Mono
import reactor.netty.http.server.HttpServerRequest
import reactor.netty.http.server.HttpServerResponse
import java.util.concurrent.atomic.AtomicInteger

/** The answers the relay makes itself (R21, R12, R25), and the cross-origin headers. */
object Answers {
    /**
     * The relay's own envelope in its smallest form (R21), with `Content-Type: application/json` and the three headers
     * of R12; [extra] carries `Retry-After` on `proxy.busy` and R25's headers after a route matched.
     */
    fun envelope(
        response: ServerHttpResponse,
        code: RelayContract.Code,
        extra: Map<String, String> = emptyMap(),
    ): Mono<Void> {
        noCompression(response)
        response.statusCode = HttpStatusCode.valueOf(code.status)
        val headers = response.headers
        headers.set("content-type", "application/json")
        RelayContract.SET_RUNTIME_HEADERS.forEach { (name, value) -> headers.set(name, value) }
        extra.forEach { (name, value) -> headers.set(name, value) }
        val body = "{\"error\":{\"code\":\"${code.code}\",\"message\":\"${MESSAGES.getValue(code)}\",\"details\":{}}}"
        return response.writeWith(Mono.just(response.bufferFactory().wrap(body.toByteArray(Charsets.UTF_8))))
    }

    /** R25: the preflight, 204 with no body, for the exact allowed origin only. */
    fun preflight(
        response: ServerHttpResponse,
        origin: String,
    ): Mono<Void> {
        noCompression(response)
        response.statusCode = HttpStatusCode.valueOf(NO_CONTENT)
        val headers = response.headers
        headers.set("access-control-allow-origin", origin)
        headers.set("access-control-allow-methods", "GET, POST")
        headers.set("access-control-allow-headers", RelayContract.PREFLIGHT_ALLOW_HEADERS)
        headers.set("access-control-expose-headers", RelayContract.EXPOSE_HEADERS)
        headers.set("vary", "Origin")
        return response.setComplete()
    }

    /**
     * R25's headers on a runtime route's answers, for the exact allowed origin only, never `*`. The example signs in
     * by a header, so it sends no `Access-Control-Allow-Credentials`; a relay whose sign-in rides a cookie adds it.
     */
    fun cors(
        request: ServerHttpRequest,
        allowedOrigin: String?,
    ): Map<String, String> {
        if (allowedOrigin == null || request.headers.getFirst("origin") != allowedOrigin) return emptyMap()
        return mapOf(
            "access-control-allow-origin" to allowedOrigin,
            "access-control-expose-headers" to RelayContract.EXPOSE_HEADERS,
            "vary" to "Origin",
        )
    }

    /**
     * R15: Reactor Netty's own switch for this one answer. A server-wide `server.compression.enabled=true` would
     * otherwise compress the JSON answers (its default types include `application/json`), and the stream too if
     * someone adds `text/event-stream` to its types. A response with no Reactor Netty response under it (a unit test's
     * mock exchange) has no compression to turn off.
     */
    fun noCompression(response: ServerHttpResponse) {
        runCatching { nativeOf(response) }.getOrNull()?.compression(false)
    }

    /** R1, R2: the request target exactly as the browser sent it (path and query), before any decoding. */
    fun rawTarget(request: ServerHttpRequest): String = ServerHttpRequestDecorator.getNativeRequest<HttpServerRequest>(request).uri()

    /** The Reactor Netty response under Spring's, through any decorator (a `HEAD` request's answer is one). */
    fun nativeOf(response: ServerHttpResponse): HttpServerResponse = ServerHttpResponseDecorator.getNativeResponse(response)

    private const val NO_CONTENT = 204

    /** Short texts for a developer: never the key, a body or the upstream's text (R21, R24). */
    private val MESSAGES =
        mapOf(
            RelayContract.Code.NOT_FOUND to "The dashboard relay serves the four runtime routes only.",
            RelayContract.Code.UNAUTHENTICATED to "The caller is not signed in.",
            RelayContract.Code.BODY_TOO_LARGE to "The request body is too large.",
            RelayContract.Code.BUSY to "The relay is at its stream limit.",
            RelayContract.Code.UPSTREAM_UNREACHABLE to "The dashboard service could not be reached.",
            RelayContract.Code.UPSTREAM_INVALID to "The dashboard service answered with a redirect the relay does not follow.",
            RelayContract.Code.UPSTREAM_TIMEOUT to "The dashboard service did not answer in time.",
            RelayContract.Code.FAILED to "The dashboard relay failed.",
        )
}

/**
 * R19: the open streams, counted. [take] compares and adds in one step, so two refreshes that arrive together at the
 * last free place get one place and one 503; every ending gives the place back.
 */
class StreamPlaces(
    private val limit: Int,
) {
    private val open = AtomicInteger()

    fun take(): Boolean {
        while (true) {
            val now = open.get()
            if (now >= limit) return false
            if (open.compareAndSet(now, now + 1)) return true
        }
    }

    fun giveBack() {
        open.decrementAndGet()
    }

    fun inUse(): Int = open.get()
}

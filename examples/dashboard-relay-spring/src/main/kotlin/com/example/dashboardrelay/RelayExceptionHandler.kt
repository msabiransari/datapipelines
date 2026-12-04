package com.example.dashboardrelay

import org.springframework.core.Ordered
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebExceptionHandler
import reactor.core.publisher.Mono

/**
 * The backstop for an error the relay did not answer itself, on the relay's paths only (D5). Before the headers it
 * answers `proxy.failed`; after them it cuts the connection (R17). It runs before Spring Boot's own error handler, so
 * no error page, no stack trace and no exception message reaches a browser from under the base path. Errors on the
 * host's other paths go on to the host's handlers unchanged.
 */
class RelayExceptionHandler(
    private val settings: RelaySettings,
) : WebExceptionHandler,
    Ordered {
    override fun getOrder(): Int = ORDER

    override fun handle(
        exchange: ServerWebExchange,
        ex: Throwable,
    ): Mono<Void> {
        if (!underBase(exchange)) return Mono.error(ex)
        val response = exchange.response
        if (response.isCommitted) {
            Answers.nativeOf(response).withConnection { it.dispose() }
            return Mono.empty()
        }
        return Answers.envelope(response, RelayContract.Code.FAILED)
    }

    private fun underBase(exchange: ServerWebExchange): Boolean {
        val base = settings.basePath
        if (base.isEmpty()) return true
        val path = exchange.request.uri.rawPath
        return path == base || path.startsWith("$base/")
    }

    private companion object {
        /** Before Spring Boot's `ErrorWebExceptionHandler`, which is ordered at -1. */
        const val ORDER = -2
    }
}

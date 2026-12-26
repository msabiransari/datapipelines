package co.datapipelines.web.configuration

import co.datapipelines.auth.AuthErrorWriter
import co.datapipelines.auth.SessionEndedRedirect
import co.datapipelines.auth.appPath
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.web.CorrelationIdFilter
import co.datapipelines.web.api.ApiErrorCatalog
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.web.filter.OncePerRequestFilter

/**
 * The configuration latch at the door (#1365 L6). Once this process has proved that the primary holds a configuration history
 * it must not go on with, every new request is refused here, from local state, before CORS, before the security chain and
 * before anything reads the foreign primary. Only `GET /health` and `GET /ready` pass, to their existing answers. The refusal
 * is 503 with no-store and the correlation header: the JSON envelope of `configuration.unavailable` on the API and MCP paths
 * for any Accept, a fixed page when a browser asks for HTML elsewhere, and a short text otherwise. It lasts until a restart of
 * a compatible build, because the latch it reads never opens.
 */
class ConfigurationAdmissionFilter(
    private val latched: () -> Boolean,
    private val errorWriter: AuthErrorWriter,
) : OncePerRequestFilter() {
    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        chain: FilterChain,
    ) {
        if (!latched() || isProbe(request)) {
            chain.doFilter(request, response)
            return
        }
        response.setHeader(HttpHeaders.CACHE_CONTROL, NO_STORE)
        when {
            SessionEndedRedirect.isApiOrMcp(request) -> refuseJson(request, response)
            acceptsHtml(request.getHeaders(HttpHeaders.ACCEPT).toList()) -> refuseText(response, MediaType.TEXT_HTML_VALUE, PAGE)
            else -> refuseText(response, MediaType.TEXT_PLAIN_VALUE, TEXT)
        }
    }

    /** An async re-dispatch belongs to a request this filter already admitted. */
    override fun shouldNotFilterAsyncDispatch(): Boolean = true

    private fun refuseJson(
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        val code = PipelineErrorCodes.Configuration.UNAVAILABLE
        errorWriter.write(
            request = request,
            response = response,
            status = HttpServletResponse.SC_SERVICE_UNAVAILABLE,
            code = code,
            message = UNAVAILABLE_MESSAGE,
            userMessage = ApiErrorCatalog.userMessageFor(code),
            details = emptyMap(),
        )
    }

    private fun refuseText(
        response: HttpServletResponse,
        type: String,
        body: String,
    ) {
        response.status = HttpServletResponse.SC_SERVICE_UNAVAILABLE
        response.contentType = "$type;charset=UTF-8"
        response.writer.write(body)
    }

    companion object {
        /** Just after [CorrelationIdFilter], so the refusal carries the id, and before CORS, so it carries no CORS header. */
        const val ORDER: Int = CorrelationIdFilter.ORDER + 1

        /** The one sentence of `configuration.unavailable`, here and in every configuration route's 503. */
        const val UNAVAILABLE_MESSAGE = "Managed configuration is unavailable on this server"

        private const val NO_STORE = "no-store"
        private const val TEXT = "Settings are unavailable on this server. It must be restarted before it can serve again.\n"
        private const val PAGE =
            "<!DOCTYPE html><html lang=\"en\"><head><meta charset=\"utf-8\"><title>Unavailable</title></head><body>" +
                "<h1>Unavailable</h1><p>Settings are unavailable on this server. It must be restarted before it can serve again.</p>" +
                "</body></html>\n"
        private val PROBES = setOf("/health", "/ready")

        /** The two readiness probes, and nothing else, reach their own answers. */
        fun isProbe(request: HttpServletRequest): Boolean = request.method == "GET" && request.appPath() in PROBES

        /** True only when an Accept value names text/html with a positive quality; a wildcard or no Accept is not a browser. */
        fun acceptsHtml(accept: List<String>): Boolean =
            accept
                .flatMap { it.split(',') }
                .map { it.trim().split(';').map(String::trim) }
                .any { parts -> parts.first().equals(MediaType.TEXT_HTML_VALUE, ignoreCase = true) && quality(parts.drop(1)) > 0.0 }

        private fun quality(parameters: List<String>): Double {
            val q = parameters.firstOrNull { it.startsWith("q=", ignoreCase = true) } ?: return 1.0
            return q.substring(2).trim().toDoubleOrNull() ?: 0.0
        }
    }
}

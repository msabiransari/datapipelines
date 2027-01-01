package co.datapipelines.auth.oauth.web

import co.datapipelines.auth.oauth.BusinessAttemptCookie
import co.datapipelines.auth.oauth.BusinessCallback
import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import java.util.UUID

/** The query of the provider list. */
internal class ProvidersQuery(
    val clientId: UUID,
    val resource: String,
)

/** Reads what the Business rows take (#1239 §A.2). It checks form only; whether anything named exists is the backend's. */
internal object BusinessForms {
    private val OPENING = Regex("dpa_open_[A-Za-z0-9_-]{43}")
    private const val BEARER = "Bearer "

    /** The catalog's `max_bytes` of the open operation. */
    private const val MAX_BYTES = 16_384L

    fun providers(request: HttpServletRequest): ProvidersQuery {
        val form = OauthForm.of(request, setOf("client_id", "resource"))
        return ProvidersQuery(form.uuid("client_id") ?: refuseRequest(), form.required("resource", OauthForm.MAX_URI))
    }

    /**
     * A provider may add parameters of its own, and those are not read. What this issuer does read is named once: the state
     * it sent, and either a code or an error.
     */
    fun callback(request: HttpServletRequest): BusinessCallback {
        val code = single(request, "code", OauthForm.MAX_TOKEN)
        val error = single(request, "error", OauthForm.MAX_TOKEN)
        if ((code == null) == (error == null)) refuseRequest()
        return BusinessCallback(
            registrationId = BusinessRoute.registrationId(request) ?: refuseRequest(),
            state = single(request, "state", OauthForm.MAX_STATE) ?: refuseRequest(),
            code = code,
            issuer = single(request, "iss", OauthForm.MAX_URI),
            locator = BusinessAttemptCookie.read(request),
        )
    }

    private fun single(
        request: HttpServletRequest,
        name: String,
        maxChars: Int,
    ): String? {
        val sent = request.getParameterValues(name) ?: return null
        val value = sent.singleOrNull() ?: refuseRequest()
        if (value.length > maxChars) refuseRequest()
        return value.ifEmpty { null }
    }

    fun isTooLarge(request: HttpServletRequest): Boolean = request.contentLengthLong > MAX_BYTES

    /** An opening says everything in its credential, so its body is the empty object and nothing else. */
    fun requireEmptyObject(
        request: HttpServletRequest,
        mapper: ObjectMapper,
    ) {
        val type = request.contentType?.let { runCatching { MediaType.parseMediaType(it) }.getOrNull() }
        val json = type != null && MediaType.APPLICATION_JSON.isCompatibleWith(type)
        if (!json || request.contentLengthLong !in 1..MAX_BYTES || request.queryString != null) refuseRequest()
        val body =
            try {
                mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(request.inputStream)
            } catch (_: JsonProcessingException) {
                refuseRequest()
            }
        if (!body.isObject || !body.isEmpty) refuseRequest()
    }

    /** The opening grant, or null when the header is missing, repeated or holds anything else. */
    fun openingGrant(request: HttpServletRequest): String? =
        request
            .getHeaders(HttpHeaders.AUTHORIZATION)
            .toList()
            .singleOrNull()
            ?.takeIf { it.startsWith(BEARER) }
            ?.removePrefix(BEARER)
            ?.takeIf(OPENING::matches)

    /** All `Cookie` headers as one, as a client may split them (RFC 9113 §8.2.3). */
    fun cookies(request: HttpServletRequest): String = request.getHeaders(HttpHeaders.COOKIE).toList().joinToString("; ")
}

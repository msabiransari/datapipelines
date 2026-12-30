package co.datapipelines.web.ui.pages

import co.datapipelines.pages.NormalizedOrigin
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesPresentation
import co.datapipelines.pages.PagesTextKey
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.io.ByteArrayOutputStream
import java.net.URLDecoder

internal sealed interface ExchangeParseResult {
    data class Valid(
        val handoff: String,
    ) : ExchangeParseResult

    data class Invalid(
        val reason: String,
    ) : ExchangeParseResult
}

internal object PagesPreviewExchangeSupport {
    private const val BODY_CHUNK_SIZE = 1_024

    fun previewCsp(platformOrigin: NormalizedOrigin): String =
        "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self'; connect-src 'self'; " +
            "frame-ancestors ${platformOrigin.url}; base-uri 'self'; form-action 'self'; object-src 'none'"

    fun applyCustomerBaseHeaders(response: HttpServletResponse) {
        response.setHeader("Cache-Control", "no-store")
        response.setHeader("X-Content-Type-Options", "nosniff")
        response.setHeader("Referrer-Policy", "strict-origin-when-cross-origin")
        response.setHeader("X-Frame-Options", "DENY")
    }

    fun applyPreviewBaseHeaders(
        response: HttpServletResponse,
        platformOrigin: NormalizedOrigin,
    ) {
        response.setHeader("Cache-Control", "private, no-store")
        response.setHeader("X-Content-Type-Options", "nosniff")
        response.setHeader("Referrer-Policy", "no-referrer")
        response.setHeader("X-Robots-Tag", "noindex, nofollow")
        response.setHeader("Content-Security-Policy", previewCsp(platformOrigin))
    }

    fun writeHtmlBytes(
        response: HttpServletResponse,
        status: Int,
        bytes: ByteArray,
    ) {
        if (response.isCommitted) return
        response.status = status
        response.contentType = "text/html; charset=utf-8"
        response.setContentLength(bytes.size)
        response.outputStream.write(bytes)
        response.flushBuffer()
    }

    fun writeText(
        response: HttpServletResponse,
        contentType: String,
        text: String,
    ) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        response.status = HttpServletResponse.SC_OK
        response.setHeader("Cache-Control", "no-store")
        response.setHeader("X-Content-Type-Options", "nosniff")
        response.contentType = contentType
        response.setContentLength(bytes.size)
        response.outputStream.write(bytes)
        response.flushBuffer()
    }

    @Suppress("LongParameterList")
    fun writeStatus(
        response: HttpServletResponse,
        status: Int,
        key: PagesTextKey,
        isPreview: Boolean,
        platformOrigin: NormalizedOrigin,
        presentation: PagesPresentation,
        setting: String? = null,
    ) {
        if (isPreview) applyPreviewBaseHeaders(response, platformOrigin) else applyCustomerBaseHeaders(response)
        val doc = Pages.statusDocuments().render(status, key, key, setting, presentation)
        response.setHeader("Content-Security-Policy", if (isPreview) previewCsp(platformOrigin) else doc.contentSecurityPolicy)
        writeHtmlBytes(response, status, doc.body)
    }

    @Suppress("LongParameterList")
    fun writeExchangeRefusal(
        response: HttpServletResponse,
        status: Int,
        code: String,
        reason: String?,
        isJson: Boolean,
        mapper: ObjectMapper,
        platformOrigin: NormalizedOrigin,
        presentation: PagesPresentation,
        tooManyRequestsCode: Int,
    ) {
        applyPreviewBaseHeaders(response, platformOrigin)
        if (isJson) {
            val payload =
                buildMap<String, Any> {
                    put("code", code)
                    if (reason != null) put("reason", reason)
                }
            val bytes = mapper.writeValueAsBytes(payload)
            response.status = status
            response.contentType = "application/json; charset=utf-8"
            response.setContentLength(bytes.size)
            response.outputStream.write(bytes)
            response.flushBuffer()
        } else {
            writeStatus(
                response = response,
                status = status,
                key = statusKeyFor(status, tooManyRequestsCode),
                isPreview = true,
                platformOrigin = platformOrigin,
                presentation = presentation,
            )
        }
    }

    fun buildPreviewCookieHeader(
        previewOrigin: NormalizedOrigin,
        cookieName: String,
        cookieToken: String,
        maxAgeSeconds: Long,
    ): String =
        if (previewOrigin.scheme == "https") {
            "$cookieName=$cookieToken; Path=/preview; Max-Age=$maxAgeSeconds; " +
                "HttpOnly; Secure; SameSite=None; Partitioned"
        } else {
            "$cookieName=$cookieToken; Path=/preview; Max-Age=$maxAgeSeconds; HttpOnly; SameSite=Lax"
        }

    fun extractPreviewCookie(
        request: HttpServletRequest,
        cookieName: String,
    ): String? =
        request.cookies
            ?.firstOrNull { it.name == cookieName }
            ?.value
            ?.takeIf { it.isNotBlank() }

    fun readBoundedBody(
        request: HttpServletRequest,
        maxBytes: Int,
    ): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(BODY_CHUNK_SIZE)
        var total = 0
        request.inputStream.use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) return null
                out.write(buf, 0, n)
            }
        }
        return out.toByteArray()
    }

    fun parseExchangeToken(
        mapper: ObjectMapper,
        handoffField: String,
        contentType: String,
        body: ByteArray,
    ): ExchangeParseResult =
        when (contentType.substringBefore(';').trim().lowercase()) {
            "application/json" -> parseJsonToken(mapper, handoffField, body)
            "application/x-www-form-urlencoded" -> parseFormToken(handoffField, body)
            else -> ExchangeParseResult.Invalid("unsupported_media_type")
        }

    @Suppress("TooGenericExceptionCaught", "ReturnCount")
    private fun parseJsonToken(
        mapper: ObjectMapper,
        handoffField: String,
        body: ByteArray,
    ): ExchangeParseResult {
        val tree =
            try {
                mapper.readTree(body)
            } catch (_: Exception) {
                return ExchangeParseResult.Invalid("malformed_json")
            }
        if (tree == null || !tree.isObject || tree.size() != 1) {
            return ExchangeParseResult.Invalid("invalid_schema")
        }
        val node = tree.get(handoffField)
        val token = node?.takeIf { it.isTextual }?.asText()?.takeIf { it.isNotBlank() }
        return if (token != null) {
            ExchangeParseResult.Valid(token)
        } else {
            ExchangeParseResult.Invalid("invalid_schema")
        }
    }

    @Suppress("ReturnCount")
    private fun parseFormToken(
        handoffField: String,
        body: ByteArray,
    ): ExchangeParseResult {
        val pairs = body.toString(Charsets.UTF_8).split('&')
        if (pairs.size != 1 || pairs[0].isEmpty()) return ExchangeParseResult.Invalid("invalid_form")
        val kv = pairs[0].split('=', limit = 2)
        if (kv.size != 2 || kv[0] != handoffField || kv[1].isEmpty()) {
            return ExchangeParseResult.Invalid("invalid_form")
        }
        val decoded = runCatching { URLDecoder.decode(kv[1], Charsets.UTF_8) }.getOrNull()
        return if (decoded.isNullOrBlank()) {
            ExchangeParseResult.Invalid("invalid_form")
        } else {
            ExchangeParseResult.Valid(decoded)
        }
    }

    fun statusKeyFor(
        status: Int,
        tooManyRequestsCode: Int,
    ): PagesTextKey =
        when (status) {
            HttpServletResponse.SC_BAD_REQUEST -> PagesTextKey.STATUS_BAD_REQUEST
            HttpServletResponse.SC_UNAUTHORIZED -> PagesTextKey.STATUS_UNAUTHORIZED
            HttpServletResponse.SC_FORBIDDEN -> PagesTextKey.STATUS_FORBIDDEN
            HttpServletResponse.SC_NOT_FOUND -> PagesTextKey.STATUS_NOT_FOUND
            HttpServletResponse.SC_CONFLICT -> PagesTextKey.STATUS_CHANGED
            HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE -> PagesTextKey.STATUS_LIMIT_EXCEEDED
            tooManyRequestsCode -> PagesTextKey.STATUS_BUSY
            HttpServletResponse.SC_SERVICE_UNAVAILABLE -> PagesTextKey.STATUS_UNAVAILABLE
            else -> PagesTextKey.STATUS_FAULT
        }
}

package co.datapipelines.web.ui.pages

import co.datapipelines.application.pages.PagesDeliveryOutcome
import co.datapipelines.application.pages.PagesDeliveryService
import co.datapipelines.application.pages.SitemapLimits
import co.datapipelines.pages.CustomerOriginEntry
import co.datapipelines.pages.LivePreviewAuthResult
import co.datapipelines.pages.LivePreviewAuthorizationPort
import co.datapipelines.pages.NormalizedOrigin
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesPresentation
import co.datapipelines.pages.PagesTextKey
import co.datapipelines.pages.PreviewConsumeResult
import co.datapipelines.pages.PreviewCookieResult
import co.datapipelines.pages.PreviewHandoffPort
import co.datapipelines.pages.PreviewSnapshot
import co.datapipelines.pages.RuntimeAsset
import co.datapipelines.pipeline.RequestLimits
import co.datapipelines.web.config.PagesRateLimitOutcome
import co.datapipelines.web.config.RedisPagesExecutionAdmission
import com.fasterxml.jackson.core.StreamReadConstraints
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

/**
 * Terminal HTTP handlers for Customer and Preview host classes in mixed-routing mode (#1353 A1/A2/A3).
 *
 * Neither host class ever reaches Spring MVC controllers or platform session authentication.
 */
@Suppress("LongParameterList", "TooManyFunctions")
class PagesMixedHandlers(
    private val delivery: PagesDeliveryService,
    private val presentation: PagesPresentation,
    private val runtimeAsset: RuntimeAsset,
    private val previewOrigin: NormalizedOrigin,
    private val platformOrigin: NormalizedOrigin = previewOrigin,
    private val sitemapLimits: SitemapLimits,
    private val handoffPort: PreviewHandoffPort?,
    private val previewAuth: LivePreviewAuthorizationPort,
    private val admission: RedisPagesExecutionAdmission?,
    private val nowEpochSeconds: () -> Long = { System.currentTimeMillis() / MILLIS_PER_SECOND },
) {
    private val boundedJsonMapper: ObjectMapper =
        ObjectMapper().apply {
            enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            factory.setStreamReadConstraints(
                StreamReadConstraints
                    .builder()
                    .maxNestingDepth(RequestLimits.MAX_NESTING_DEPTH)
                    .maxDocumentLength(EXCHANGE_MAX_BYTES.toLong())
                    .build(),
            )
        }

    /** Handles every request classified to a customer site host. Never delegates to Spring MVC. */
    @Suppress("ReturnCount")
    fun handleCustomer(
        entry: CustomerOriginEntry,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        val method = request.method.uppercase()
        if (method != "GET" && method != "HEAD") {
            response.setHeader("Allow", "GET, HEAD")
            writeCustomerStatus(response, HttpServletResponse.SC_METHOD_NOT_ALLOWED, PagesTextKey.STATUS_BAD_REQUEST)
            return
        }
        val path = request.requestURI.orEmpty()
        if (path == "/robots.txt") {
            writeText(response, "text/plain; charset=utf-8", "User-agent: *\nAllow: /\nSitemap: ${entry.origin.url}/sitemap.xml\n")
            return
        }
        if (path == "/sitemap.xml") {
            handleSitemap(entry, response)
            return
        }
        if (path.startsWith("/_pages/")) {
            handleCustomerInternal(entry, path, request, response)
            return
        }
        if (!checkCustomerRateLimit(entry, request, response)) return
        val outcome =
            delivery.renderCustomer(
                workspaceId = entry.workspaceId,
                siteId = entry.siteId,
                origin = entry.origin,
                requestPath = path,
                rawQuery = queryMap(request),
            )
        writeDeliveryOutcome(response, outcome, isPreview = false)
    }

    /** Handles every request classified to the dedicated preview host. Never delegates to Spring MVC. */
    @Suppress("ReturnCount")
    fun handlePreview(
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        val path = request.requestURI.orEmpty()
        val method = request.method.uppercase()
        if (path == "/robots.txt" && (method == "GET" || method == "HEAD")) {
            applyPreviewBaseHeaders(response)
            writeText(response, "text/plain; charset=utf-8", "User-agent: *\nDisallow: /\n")
            return
        }
        if (path == "/preview/exchange") {
            if (method != "POST") {
                applyPreviewBaseHeaders(response)
                response.setHeader("Allow", "POST")
                writePreviewStatus(response, HttpServletResponse.SC_METHOD_NOT_ALLOWED, PagesTextKey.STATUS_BAD_REQUEST)
                return
            }
            handlePreviewExchange(request, response)
            return
        }
        if (method != "GET" && method != "HEAD") {
            applyPreviewBaseHeaders(response)
            response.setHeader("Allow", "GET, HEAD")
            writePreviewStatus(response, HttpServletResponse.SC_METHOD_NOT_ALLOWED, PagesTextKey.STATUS_BAD_REQUEST)
            return
        }
        handlePreviewGet(path, request, response)
    }

    /** Writes a packaged localized fault document on internal `ERROR` dispatch with a correlation ID. */
    fun writeInternalFault(
        response: HttpServletResponse,
        isPreview: Boolean,
        correlationId: UUID,
    ) {
        log.error("event=pages.delivery.fault correlation_id={} preview={}", correlationId, isPreview)
        if (isPreview) applyPreviewBaseHeaders(response) else applyCustomerBaseHeaders(response)
        response.setHeader("X-Correlation-Id", correlationId.toString())
        val doc =
            Pages.statusDocuments().render(
                HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
                PagesTextKey.STATUS_FAULT,
                PagesTextKey.STATUS_FAULT,
                null,
                presentation,
            )
        writeHtmlBytes(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, doc.body)
    }

    private fun handleSitemap(
        entry: CustomerOriginEntry,
        response: HttpServletResponse,
    ) {
        val doc = delivery.buildSitemap(entry.workspaceId, entry.siteId, entry.origin, sitemapLimits)
        if (doc == null) {
            writeCustomerStatus(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, PagesTextKey.STATUS_UNAVAILABLE)
            return
        }
        response.status = HttpServletResponse.SC_OK
        response.setHeader("Cache-Control", "no-store")
        response.setHeader("X-Content-Type-Options", "nosniff")
        response.contentType = "application/xml; charset=utf-8"
        response.setContentLength(doc.xml.size)
        response.outputStream.write(doc.xml)
        response.flushBuffer()
    }

    @Suppress("ReturnCount")
    private fun handleCustomerInternal(
        entry: CustomerOriginEntry,
        path: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        val runtimeMatch = RUNTIME_ASSET_PATTERN.matchEntire(path)
        if (runtimeMatch != null) {
            serveRuntimeAsset(runtimeMatch.groupValues[1], response, isPreview = false)
            return
        }
        val cssMatch = CSS_ASSET_PATTERN.matchEntire(path)
        if (cssMatch != null) {
            serveStylesheetAsset(cssMatch.groupValues[1], response, isPreview = false)
            return
        }
        val logoMatch = LOGO_ASSET_PATTERN.matchEntire(path)
        if (logoMatch != null) {
            serveSiteLogoAsset(entry.siteId, logoMatch.groupValues[1], response, isPreview = false)
            return
        }
        val fragMatch = CUSTOMER_FRAGMENT_PATTERN.matchEntire(path)
        if (fragMatch != null) {
            if (!checkCustomerRateLimit(entry, request, response)) return
            val pageId = runCatching { UUID.fromString(fragMatch.groupValues[1]) }.getOrNull()
            val version = fragMatch.groupValues[2].toIntOrNull()
            if (pageId == null || version == null || version <= 0) {
                writeCustomerStatus(response, HttpServletResponse.SC_NOT_FOUND, PagesTextKey.STATUS_NOT_FOUND)
                return
            }
            val outcome =
                delivery.renderCustomer(
                    workspaceId = entry.workspaceId,
                    siteId = entry.siteId,
                    origin = entry.origin,
                    requestPath = request.getHeader("HX-Current-URL")?.let(::extractPath) ?: "/",
                    rawQuery = queryMap(request),
                    fragmentInstance = fragMatch.groupValues[3],
                    fragmentFingerprint = fragMatch.groupValues[4],
                    fragmentPageId = pageId,
                    fragmentVersion = version,
                )
            writeDeliveryOutcome(response, outcome, isPreview = false)
            return
        }
        writeCustomerStatus(response, HttpServletResponse.SC_NOT_FOUND, PagesTextKey.STATUS_NOT_FOUND)
    }

    @Suppress("ReturnCount")
    private fun handlePreviewExchange(
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        applyPreviewBaseHeaders(response)
        val isJson = request.contentType.orEmpty().substringBefore(';').trim().equals("application/json", ignoreCase = true)
        val declaredLen = request.contentLengthLong
        if (declaredLen > EXCHANGE_MAX_BYTES) {
            log.warn("event=pages.preview.exchange_refused reason=content_length_exceeded")
            writeExchangeRefusal(response, HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE, "page.limit_exceeded", null, isJson)
            return
        }
        val body = readBoundedBody(request, EXCHANGE_MAX_BYTES)
        if (body == null) {
            log.warn("event=pages.preview.exchange_refused reason=wire_limit_exceeded")
            writeExchangeRefusal(response, HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE, "page.limit_exceeded", null, isJson)
            return
        }
        val token =
            when (val parsed = parseExchangeToken(request.contentType.orEmpty(), body)) {
                is ExchangeParseResult.Valid -> {
                    parsed.handoff
                }

                is ExchangeParseResult.Invalid -> {
                    log.warn("event=pages.preview.exchange_refused reason=malformed_body")
                    writeExchangeRefusal(response, HttpServletResponse.SC_BAD_REQUEST, "page.invalid_request", parsed.reason, isJson)
                    return
                }
            }
        val store = handoffPort
        if (store == null) {
            writeExchangeRefusal(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "page.unavailable", null, isJson)
            return
        }
        val now = nowEpochSeconds()
        when (val consumed = store.consume(token, now, PREVIEW_COOKIE_TTL_SECONDS)) {
            is PreviewConsumeResult.Consumed -> {
                finishExchange(consumed.snapshot, consumed.cookieToken, now, request, response, isJson)
            }

            PreviewConsumeResult.InvalidOrExpired -> {
                log.warn("event=pages.preview.exchange_refused reason=invalid_or_replayed")
                writeExchangeRefusal(response, HttpServletResponse.SC_NOT_FOUND, "page.not_found", null, isJson)
            }

            PreviewConsumeResult.Unavailable -> {
                writeExchangeRefusal(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "page.unavailable", null, isJson)
            }
        }
    }

    private fun finishExchange(
        snapshot: PreviewSnapshot,
        cookieToken: String,
        issuedAtEpochSeconds: Long,
        request: HttpServletRequest,
        response: HttpServletResponse,
        isJson: Boolean,
    ) {
        val authCheck =
            previewAuth.authorize(
                snapshot.workspaceId,
                snapshot.siteId,
                snapshot.pageId,
                snapshot.sessionId,
                snapshot.actorId,
            )
        if (authCheck !is LivePreviewAuthResult.Admitted) {
            log.warn("event=pages.preview.exchange_refused reason=post_exchange_revoked")
            writeExchangeRefusal(response, HttpServletResponse.SC_NOT_FOUND, "page.not_found", null, isJson)
            return
        }
        val remaining = (snapshot.expiresAtEpochSeconds - issuedAtEpochSeconds).coerceIn(0L, PREVIEW_COOKIE_TTL_SECONDS)
        val cookieHeader = buildPreviewCookieHeader(cookieToken, remaining)
        response.addHeader("Set-Cookie", cookieHeader)
        val location = snapshot.scopePath
        val isCrossSiteLoopback =
            !isJson && previewOrigin.scheme == "http" && previewOrigin.isLoopback && request.getHeader("Origin") != null
        if (isCrossSiteLoopback) {
            val fallbackText = presentation.text(PagesTextKey.EXCHANGE_FALLBACK)
            val html =
                """<!DOCTYPE html><html lang="en-US"><head><meta charset="utf-8">""" +
                    """<meta http-equiv="refresh" content="0;url=$location"></head>""" +
                    """<body><p><a href="$location">$fallbackText</a></p></body></html>"""
            writeHtmlBytes(response, HttpServletResponse.SC_OK, html.toByteArray(Charsets.UTF_8))
        } else {
            response.status = HttpServletResponse.SC_SEE_OTHER
            response.setHeader("Location", location)
            response.flushBuffer()
        }
    }

    @Suppress("ReturnCount")
    private fun handlePreviewGet(
        path: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        applyPreviewBaseHeaders(response)
        val store = handoffPort
        if (store == null) {
            writePreviewStatus(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, PagesTextKey.STATUS_UNAVAILABLE)
            return
        }
        val cookie = extractPreviewCookie(request)
        if (cookie == null) {
            writePreviewStatus(response, HttpServletResponse.SC_NOT_FOUND, PagesTextKey.STATUS_NOT_FOUND)
            return
        }
        val snapshot =
            when (val res = store.lookupCookie(cookie, nowEpochSeconds())) {
                is PreviewCookieResult.Valid -> {
                    res.snapshot
                }

                PreviewCookieResult.InvalidOrExpired -> {
                    writePreviewStatus(response, HttpServletResponse.SC_NOT_FOUND, PagesTextKey.STATUS_NOT_FOUND)
                    return
                }

                PreviewCookieResult.Unavailable -> {
                    writePreviewStatus(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, PagesTextKey.STATUS_UNAVAILABLE)
                    return
                }
            }
        val scope = snapshot.scopePath
        if (!path.startsWith(scope)) {
            writePreviewStatus(response, HttpServletResponse.SC_NOT_FOUND, PagesTextKey.STATUS_NOT_FOUND)
            return
        }
        val auth = previewAuth.authorize(snapshot.workspaceId, snapshot.siteId, snapshot.pageId, snapshot.sessionId, snapshot.actorId)
        if (auth !is LivePreviewAuthResult.Admitted) {
            writePreviewStatus(response, HttpServletResponse.SC_NOT_FOUND, PagesTextKey.STATUS_NOT_FOUND)
            return
        }
        dispatchPreviewScope(snapshot, path.removePrefix(scope), request, response)
    }

    @Suppress("ReturnCount")
    private fun dispatchPreviewScope(
        snapshot: PreviewSnapshot,
        suffix: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        if (suffix.isEmpty()) {
            val outcome = delivery.renderPreview(snapshot, queryMap(request))
            val recheck =
                previewAuth.authorize(snapshot.workspaceId, snapshot.siteId, snapshot.pageId, snapshot.sessionId, snapshot.actorId)
            if (recheck !is LivePreviewAuthResult.Admitted) {
                writePreviewStatus(response, HttpServletResponse.SC_NOT_FOUND, PagesTextKey.STATUS_NOT_FOUND)
                return
            }
            writeDeliveryOutcome(response, outcome, isPreview = true)
            return
        }
        val frag = PREVIEW_FRAGMENT_PATTERN.matchEntire(suffix)
        if (frag != null) {
            val outcome = delivery.renderPreview(snapshot, queryMap(request), frag.groupValues[1], frag.groupValues[2])
            writeDeliveryOutcome(response, outcome, isPreview = true)
            return
        }
        val asset = PREVIEW_ASSET_PATTERN.matchEntire(suffix)
        if (asset != null) {
            when (asset.groupValues[2]) {
                "js" -> serveRuntimeAsset(asset.groupValues[1], response, isPreview = true)
                "css" -> serveStylesheetAsset(asset.groupValues[1], response, isPreview = true)
                "png" -> serveSiteLogoAsset(snapshot.siteId, asset.groupValues[1], response, isPreview = true)
            }
            return
        }
        writePreviewStatus(response, HttpServletResponse.SC_NOT_FOUND, PagesTextKey.STATUS_NOT_FOUND)
    }

    private fun checkCustomerRateLimit(
        entry: CustomerOriginEntry,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): Boolean {
        val gate = admission ?: return true
        val clientId = request.remoteAddr.orEmpty()
        val clientHash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(clientId.toByteArray(Charsets.UTF_8)))
        return when (gate.checkRateLimit(clientHash, entry.siteId.toString())) {
            PagesRateLimitOutcome.ADMITTED -> {
                true
            }

            PagesRateLimitOutcome.RATE_LIMITED -> {
                log.warn("event=pages.delivery.refused status=429 code=page.busy site_id={}", entry.siteId)
                response.setHeader("Retry-After", "1")
                writeCustomerStatus(response, HTTP_TOO_MANY_REQUESTS, PagesTextKey.STATUS_BUSY)
                false
            }

            PagesRateLimitOutcome.UNAVAILABLE -> {
                log.warn("event=pages.delivery.refused status=503 code=page.unavailable site_id={}", entry.siteId)
                writeCustomerStatus(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, PagesTextKey.STATUS_UNAVAILABLE)
                false
            }
        }
    }

    private fun serveRuntimeAsset(
        sha: String,
        response: HttpServletResponse,
        isPreview: Boolean,
    ) {
        if (sha != runtimeAsset.sha256Hex) {
            writeStatus(response, HttpServletResponse.SC_NOT_FOUND, PagesTextKey.STATUS_NOT_FOUND, isPreview)
            return
        }
        writeImmutableAsset(response, "application/javascript; charset=utf-8", runtimeAsset.bytes, isPreview)
    }

    private fun serveStylesheetAsset(
        sha: String,
        response: HttpServletResponse,
        isPreview: Boolean,
    ) {
        val bytes = Pages.packagedStylesheet(sha)
        if (bytes == null) {
            writeStatus(response, HttpServletResponse.SC_NOT_FOUND, PagesTextKey.STATUS_NOT_FOUND, isPreview)
            return
        }
        writeImmutableAsset(response, "text/css; charset=utf-8", bytes, isPreview)
    }

    private fun serveSiteLogoAsset(
        siteId: UUID,
        sha: String,
        response: HttpServletResponse,
        isPreview: Boolean,
    ) {
        val asset = delivery.loadSiteAsset(siteId, sha)
        if (asset == null) {
            writeStatus(response, HttpServletResponse.SC_NOT_FOUND, PagesTextKey.STATUS_NOT_FOUND, isPreview)
            return
        }
        writeImmutableAsset(response, asset.mediaType, asset.bytes, isPreview)
    }

    private fun writeImmutableAsset(
        response: HttpServletResponse,
        contentType: String,
        bytes: ByteArray,
        isPreview: Boolean,
    ) {
        response.status = HttpServletResponse.SC_OK
        response.setHeader("X-Content-Type-Options", "nosniff")
        response.setHeader("Cache-Control", if (isPreview) "private, no-store" else "public, max-age=31536000, immutable")
        if (isPreview) response.setHeader("X-Robots-Tag", "noindex, nofollow")
        response.contentType = contentType
        response.setContentLength(bytes.size)
        response.outputStream.write(bytes)
        response.flushBuffer()
    }

    private fun writeDeliveryOutcome(
        response: HttpServletResponse,
        outcome: PagesDeliveryOutcome,
        isPreview: Boolean,
    ) {
        when (outcome) {
            is PagesDeliveryOutcome.Html -> {
                if (isPreview) applyPreviewBaseHeaders(response) else applyCustomerBaseHeaders(response)
                response.setHeader("Cache-Control", if (isPreview) "private, no-store" else outcome.cacheControl)
                response.setHeader("Content-Security-Policy", if (isPreview) previewCsp() else CUSTOMER_CSP)
                writeHtmlBytes(response, outcome.status, outcome.body)
            }

            is PagesDeliveryOutcome.StaleFragmentRedirect -> {
                if (isPreview) applyPreviewBaseHeaders(response) else applyCustomerBaseHeaders(response)
                response.status = HttpServletResponse.SC_OK
                response.setHeader("HX-Redirect", outcome.location)
                response.setContentLength(0)
                response.flushBuffer()
            }

            is PagesDeliveryOutcome.Refused -> {
                log.warn("event=pages.delivery.refused status={} code={}", outcome.status, outcome.code)
                outcome.retryAfterSeconds?.let { response.setHeader("Retry-After", it.toString()) }
                val key = statusKeyFor(outcome.status)
                writeStatus(response, outcome.status, key, isPreview, outcome.setting)
            }
        }
    }

    private fun writeStatus(
        response: HttpServletResponse,
        status: Int,
        key: PagesTextKey,
        isPreview: Boolean,
        setting: String? = null,
    ) {
        if (isPreview) applyPreviewBaseHeaders(response) else applyCustomerBaseHeaders(response)
        val doc = Pages.statusDocuments().render(status, key, key, setting, presentation)
        response.setHeader("Content-Security-Policy", if (isPreview) previewCsp() else doc.contentSecurityPolicy)
        writeHtmlBytes(response, status, doc.body)
    }

    private fun writeExchangeRefusal(
        response: HttpServletResponse,
        status: Int,
        code: String,
        reason: String?,
        isJson: Boolean,
    ) {
        applyPreviewBaseHeaders(response)
        if (isJson) {
            val payload =
                buildMap<String, Any> {
                    put("code", code)
                    if (reason != null) put("reason", reason)
                }
            val bytes = boundedJsonMapper.writeValueAsBytes(payload)
            response.status = status
            response.contentType = "application/json; charset=utf-8"
            response.setContentLength(bytes.size)
            response.outputStream.write(bytes)
            response.flushBuffer()
        } else {
            writePreviewStatus(response, status, statusKeyFor(status))
        }
    }

    private fun previewCsp(): String =
        "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self'; connect-src 'self'; " +
            "frame-ancestors ${platformOrigin.url}; base-uri 'self'; form-action 'self'; object-src 'none'"

    private fun writeCustomerStatus(
        response: HttpServletResponse,
        status: Int,
        key: PagesTextKey,
    ) = writeStatus(response, status, key, isPreview = false)

    private fun writePreviewStatus(
        response: HttpServletResponse,
        status: Int,
        key: PagesTextKey,
    ) = writeStatus(response, status, key, isPreview = true)

    private fun applyCustomerBaseHeaders(response: HttpServletResponse) {
        response.setHeader("Cache-Control", "no-store")
        response.setHeader("X-Content-Type-Options", "nosniff")
        response.setHeader("Referrer-Policy", "strict-origin-when-cross-origin")
        response.setHeader("X-Frame-Options", "DENY")
    }

    private fun applyPreviewBaseHeaders(response: HttpServletResponse) {
        response.setHeader("Cache-Control", "private, no-store")
        response.setHeader("X-Content-Type-Options", "nosniff")
        response.setHeader("Referrer-Policy", "no-referrer")
        response.setHeader("X-Robots-Tag", "noindex, nofollow")
        response.setHeader("Content-Security-Policy", previewCsp())
    }

    private fun writeHtmlBytes(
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

    private fun writeText(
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

    private fun buildPreviewCookieHeader(
        cookieToken: String,
        maxAgeSeconds: Long,
    ): String =
        if (previewOrigin.scheme == "https") {
            "$PREVIEW_COOKIE_NAME=$cookieToken; Path=/preview; Max-Age=$maxAgeSeconds; " +
                "HttpOnly; Secure; SameSite=None; Partitioned"
        } else {
            "$PREVIEW_COOKIE_NAME=$cookieToken; Path=/preview; Max-Age=$maxAgeSeconds; HttpOnly; SameSite=Lax"
        }

    private fun extractPreviewCookie(request: HttpServletRequest): String? =
        request.cookies
            ?.firstOrNull { it.name == PREVIEW_COOKIE_NAME }
            ?.value
            ?.takeIf { it.isNotBlank() }

    private fun readBoundedBody(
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

    private sealed interface ExchangeParseResult {
        data class Valid(
            val handoff: String,
        ) : ExchangeParseResult

        data class Invalid(
            val reason: String,
        ) : ExchangeParseResult
    }

    @Suppress("TooGenericExceptionCaught", "ReturnCount")
    private fun parseExchangeToken(
        contentType: String,
        body: ByteArray,
    ): ExchangeParseResult {
        val lower = contentType.substringBefore(';').trim().lowercase()
        return when (lower) {
            "application/json" -> {
                val tree =
                    try {
                        boundedJsonMapper.readTree(body)
                    } catch (_: Exception) {
                        return ExchangeParseResult.Invalid("malformed_json")
                    }
                if (tree == null || !tree.isObject || tree.size() != 1) {
                    return ExchangeParseResult.Invalid("invalid_schema")
                }
                val node = tree.get(HANDOFF_FIELD)
                if (node == null || !node.isTextual || node.asText().isBlank()) {
                    return ExchangeParseResult.Invalid("invalid_schema")
                }
                ExchangeParseResult.Valid(node.asText())
            }

            "application/x-www-form-urlencoded" -> {
                val text = body.toString(Charsets.UTF_8)
                val pairs = text.split('&')
                if (pairs.size != 1 || pairs[0].isEmpty()) return ExchangeParseResult.Invalid("invalid_form")
                val kv = pairs[0].split('=', limit = 2)
                if (kv.size != 2 || kv[0] != HANDOFF_FIELD || kv[1].isEmpty()) return ExchangeParseResult.Invalid("invalid_form")
                val decoded = runCatching { URLDecoder.decode(kv[1], Charsets.UTF_8) }.getOrNull()
                if (decoded.isNullOrBlank()) return ExchangeParseResult.Invalid("invalid_form")
                ExchangeParseResult.Valid(decoded)
            }

            else -> {
                ExchangeParseResult.Invalid("unsupported_media_type")
            }
        }
    }

    private fun queryMap(request: HttpServletRequest): Map<String, List<String>> =
        request.parameterMap.entries.associate { (k, v) -> k to v.toList() }

    private fun extractPath(url: String): String =
        runCatching {
            java.net.URI
                .create(url)
                .rawPath
        }.getOrNull()?.takeIf { it.startsWith("/") } ?: "/"

    private fun statusKeyFor(status: Int): PagesTextKey =
        when (status) {
            HttpServletResponse.SC_BAD_REQUEST -> PagesTextKey.STATUS_BAD_REQUEST
            HttpServletResponse.SC_UNAUTHORIZED -> PagesTextKey.STATUS_UNAUTHORIZED
            HttpServletResponse.SC_FORBIDDEN -> PagesTextKey.STATUS_FORBIDDEN
            HttpServletResponse.SC_NOT_FOUND -> PagesTextKey.STATUS_NOT_FOUND
            HttpServletResponse.SC_CONFLICT -> PagesTextKey.STATUS_CHANGED
            HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE -> PagesTextKey.STATUS_LIMIT_EXCEEDED
            HTTP_TOO_MANY_REQUESTS -> PagesTextKey.STATUS_BUSY
            HttpServletResponse.SC_SERVICE_UNAVAILABLE -> PagesTextKey.STATUS_UNAVAILABLE
            else -> PagesTextKey.STATUS_FAULT
        }

    companion object {
        const val EXCHANGE_MAX_BYTES = 4_096
        const val HANDOFF_FIELD = "handoff"
        const val PREVIEW_COOKIE_NAME = "dp_pages_preview"
        const val PREVIEW_COOKIE_TTL_SECONDS = 300L
        const val HTTP_TOO_MANY_REQUESTS = 429
        private const val MILLIS_PER_SECOND = 1_000L
        private const val BODY_CHUNK_SIZE = 1_024
        const val CUSTOMER_CSP =
            "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self'; connect-src 'self'; " +
                "frame-ancestors 'none'; base-uri 'self'; form-action 'self'; object-src 'none'"
        const val PREVIEW_CSP =
            "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self'; connect-src 'self'; " +
                "frame-ancestors 'self'; base-uri 'self'; form-action 'self'; object-src 'none'"

        private val RUNTIME_ASSET_PATTERN = Regex("/_pages/runtime/([0-9a-f]{64})\\.js")
        private val CSS_ASSET_PATTERN = Regex("/_pages/css/([0-9a-f]{64})\\.css")
        private val LOGO_ASSET_PATTERN = Regex("/_pages/logo/([0-9a-f]{64})\\.png")
        private val CUSTOMER_FRAGMENT_PATTERN =
            Regex("/_pages/fragment/([0-9a-fA-F-]{36})/([1-9][0-9]*)/([A-Za-z0-9_-]{1,64})/([A-Za-z0-9_-]{1,128})")
        private val PREVIEW_FRAGMENT_PATTERN = Regex("/fragment/([A-Za-z0-9_-]{1,64})/([A-Za-z0-9_-]{1,128})")
        private val PREVIEW_ASSET_PATTERN = Regex("/assets/([0-9a-f]{64})\\.(js|css|png)")
        private val log = LoggerFactory.getLogger(PagesMixedHandlers::class.java)
    }
}

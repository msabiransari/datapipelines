package co.datapipelines.web.requestlimits

import co.datapipelines.auth.appPath
import co.datapipelines.pages.PagesHostClass
import co.datapipelines.web.config.PagesHostDispatchConfiguration
import jakarta.servlet.ReadListener
import jakarta.servlet.ServletInputStream
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletRequestWrapper
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.Enumeration

/**
 * Host-conditioned platform Pages POST/PUT route matching and bounded pre-security form parsing (#1354 A1, I 177-181).
 *
 * Keeps non-platform hosts (customer, preview, probe, unknown) untouched in mixed deployments, and parses URL-encoded
 * platform Pages forms through the counting stream before CSRF or authentication so chunked over-limit forms refuse
 * with `413 page.limit_exceeded` at `cap + 1` bytes with an unread tail.
 */
internal object PagesRequestBodyCap {
    private val SYSTEM_PAGES_MUTATION =
        Regex("^/api/system/v1/workspaces/[^/]+/(?:pages|shapes|sites)(?:/.*)?$")
    private val UI_PAGES_MUTATION =
        Regex("^/pages-admin/[^/]+/(?:pages|shapes|sites)(?:/.*)?$")
    private val MUTATION_METHODS = setOf("POST", "PUT")
    private const val FORM_CHUNK_BYTES = 4096

    fun isPagesMapping(path: String): Boolean = path.startsWith("/api/system/v1/workspaces/") || path.startsWith("/pages-admin/")

    fun isPlatformHost(request: HttpServletRequest): Boolean {
        val hostClass = request.getAttribute(PagesHostDispatchConfiguration.ATTR_HOST_CLASS)
        return hostClass == null || hostClass == PagesHostClass.PLATFORM
    }

    fun isPagesPlatformMutation(request: HttpServletRequest): Boolean {
        if (request.method !in MUTATION_METHODS) return false
        if (!isPlatformHost(request)) return false
        val path = request.appPath()
        return SYSTEM_PAGES_MUTATION.matches(path) || UI_PAGES_MUTATION.matches(path)
    }

    fun isPagesFormPost(request: HttpServletRequest): Boolean = request.method == "POST" && UI_PAGES_MUTATION.matches(request.appPath())

    fun readBoundedForm(
        request: HttpServletRequest,
        cap: Long,
    ): HttpServletRequest {
        if (request.contentLengthLong == 0L) return request
        val raw = readCappedBytes(request, cap)
        if (raw.isEmpty()) return request
        val merged = linkedMapOf<String, MutableList<String>>()
        parseUrlEncoded(request.queryString.orEmpty(), merged)
        val contentType =
            request.contentType
                .orEmpty()
                .substringBefore(';')
                .trim()
        val isForm = contentType.isEmpty() || contentType.equals("application/x-www-form-urlencoded", ignoreCase = true)
        if (isForm) {
            parseUrlEncoded(String(raw, StandardCharsets.UTF_8), merged)
        }
        val params = merged.mapValues { (_, values) -> values.toTypedArray() }
        return BoundedFormRequestWrapper(request, params, raw)
    }

    private fun readCappedBytes(
        request: HttpServletRequest,
        cap: Long,
    ): ByteArray {
        val stream = RequestBodyCapFilter.CountingServletInputStream(request.inputStream, cap, pagesRoute = true)
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(FORM_CHUNK_BYTES)
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            if (read > 0) out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun parseUrlEncoded(
        encoded: String,
        target: MutableMap<String, MutableList<String>>,
    ) {
        if (encoded.isEmpty()) return
        for (pair in encoded.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val rawKey = if (eq >= 0) pair.substring(0, eq) else pair
            val rawVal = if (eq >= 0) pair.substring(eq + 1) else ""
            val key = decodeComponent(rawKey)
            val value = decodeComponent(rawVal)
            target.getOrPut(key) { mutableListOf() }.add(value)
        }
    }

    private fun decodeComponent(raw: String): String = runCatching { URLDecoder.decode(raw, StandardCharsets.UTF_8) }.getOrElse { raw }

    private class BoundedFormRequestWrapper(
        request: HttpServletRequest,
        private val params: Map<String, Array<String>>,
        private val bodyBytes: ByteArray,
    ) : HttpServletRequestWrapper(request) {
        override fun getParameter(name: String): String? = params[name]?.firstOrNull()

        override fun getParameterValues(name: String): Array<String>? = params[name]?.copyOf()

        override fun getParameterMap(): Map<String, Array<String>> =
            Collections.unmodifiableMap(params.mapValues { (_, values) -> values.copyOf() })

        override fun getParameterNames(): Enumeration<String> = Collections.enumeration(params.keys)

        override fun getInputStream(): ServletInputStream = BufferedServletInputStream(bodyBytes)

        override fun getReader(): BufferedReader =
            BufferedReader(InputStreamReader(ByteArrayInputStream(bodyBytes), StandardCharsets.UTF_8))
    }

    private class BufferedServletInputStream(
        bytes: ByteArray,
    ) : ServletInputStream() {
        private val delegate = ByteArrayInputStream(bytes)

        override fun read(): Int = delegate.read()

        override fun read(
            b: ByteArray,
            off: Int,
            len: Int,
        ): Int = delegate.read(b, off, len)

        override fun isFinished(): Boolean = delegate.available() == 0

        override fun isReady(): Boolean = true

        override fun setReadListener(listener: ReadListener?) = Unit
    }
}

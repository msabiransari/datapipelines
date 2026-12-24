package co.datapipelines.integration

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/** Loopback reverse proxy for configuration rollout tests, with independent origin counts and a manually advanced clock. */
class ConfigurationCachingProxy(
    private val origin: URI,
) : AutoCloseable {
    private data class Variant(
        val origin: URI,
        val path: String,
        val accept: List<String>,
    )

    private data class Answer(
        val status: Int,
        val headers: Map<String, List<String>>,
        val body: ByteArray,
    ) {
        val lifetime: Long?
            get() {
                val control =
                    headers.entries
                        .filter { it.key.equals("Cache-Control", ignoreCase = true) }
                        .flatMap { it.value }
                        .flatMap { it.split(',') }
                        .map { it.trim().lowercase() }
                if (status !in 200..299 || "public" !in control || control.any { it.substringBefore('=') in UNCACHEABLE }) return null
                if (headers.keys.any { it.equals("Set-Cookie", ignoreCase = true) }) return null
                if (header("Vary")?.split(',')?.any { it.trim() == "*" } == true) return null
                val age = header("Age")?.toLongOrNull()?.coerceAtLeast(0) ?: 0L
                return control
                    .singleOrNull { it.startsWith("max-age=") }
                    ?.substringAfter('=')
                    ?.toLongOrNull()
                    ?.let { it - age }
                    ?.takeIf { it > 0 }
            }

        private fun header(name: String): String? =
            headers.entries
                .firstOrNull { it.key.equals(name, ignoreCase = true) }
                ?.value
                ?.firstOrNull()
    }

    private data class Entry(
        val answer: Answer,
        val expiresAt: Long,
    )

    private val clock = AtomicLong()
    private val counts = ConcurrentHashMap<Variant, AtomicLong>()
    private val cache = ConcurrentHashMap<Variant, Entry>()
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(CONNECT_SECONDS)).build()
    private val threads =
        Executors.newCachedThreadPool { work ->
            Thread(work, "configuration-caching-proxy").apply { isDaemon = true }
        }
    private val listener =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            executor = threads
            createContext("/") { exchange -> exchange.use(::handle) }
            start()
        }

    /** Use this as the browser origin, with relative request paths. */
    val uri: URI = URI("http", null, listener.address.address.hostAddress, listener.address.port, null, null, null)

    /** Count requests reaching the application, including requests that bypass the cache. */
    fun originRequests(
        path: String,
        accept: String? = null,
    ): Long = counts[variant(path, accept)]?.get() ?: 0L

    /** Evict every Accept variant of the given path, keeping its independent origin count. */
    fun purge(path: String) {
        cache.keys.removeIf { it.origin == origin && it.path == path }
    }

    /** Simulate a response cached before deployment, using the same storage rule as a live response. */
    fun seed(
        path: String,
        accept: String?,
        cacheControl: String,
        body: String,
    ) {
        val response = Answer(200, mapOf("Cache-Control" to listOf(cacheControl)), body.encodeToByteArray())
        check(store(variant(path, accept), response)) { "The seeded response is not cacheable." }
    }

    /** Advance freshness independently of wall clock and container timers. */
    fun advance(seconds: Long) {
        require(seconds >= 0)
        clock.addAndGet(seconds)
    }

    private fun variant(
        path: String,
        accept: String?,
    ): Variant = Variant(origin, path, listOfNotNull(accept))

    private fun handle(exchange: HttpExchange) {
        val key = Variant(origin, exchange.requestURI.toASCIIString(), exchange.requestHeaders["Accept"].orEmpty())
        val shared = exchange.requestMethod == "GET" && CREDENTIALS.none(exchange.requestHeaders::containsKey)
        val cached = if (shared) cache[key]?.takeIf { clock.get() < it.expiresAt } else null
        val response = cached?.answer ?: forward(exchange, key).also { if (shared) store(key, it) }

        val excluded = excludedHeaders(response.headers)
        response.headers.filterKeys { it.lowercase() !in excluded }.forEach { (name, values) ->
            exchange.responseHeaders[name] = values
        }
        val sendsBody = exchange.requestMethod != "HEAD" && response.body.isNotEmpty()
        exchange.sendResponseHeaders(response.status, if (sendsBody) response.body.size.toLong() else -1L)
        if (sendsBody) exchange.responseBody.write(response.body)
    }

    private fun forward(
        exchange: HttpExchange,
        key: Variant,
    ): Answer {
        require(key.path.startsWith('/'))
        val target = URI.create(origin.toASCIIString().trimEnd('/') + key.path)
        val body = exchange.requestBody.readAllBytes()
        val publisher = if (body.isEmpty()) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofByteArray(body)
        val request =
            HttpRequest
                .newBuilder(target)
                .timeout(Duration.ofSeconds(REQUEST_SECONDS))
                .method(exchange.requestMethod, publisher)
        val excluded = excludedHeaders(exchange.requestHeaders) + "expect"
        exchange.requestHeaders.filterKeys { it.lowercase() !in excluded }.forEach { (name, values) ->
            values.forEach { request.header(name, it) }
        }
        counts.computeIfAbsent(key) { AtomicLong() }.incrementAndGet()
        val response = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray())
        return Answer(response.statusCode(), response.headers().map(), response.body())
    }

    private fun store(
        key: Variant,
        answer: Answer,
    ): Boolean {
        val lifetime = answer.lifetime ?: return false
        cache[key] = Entry(answer, clock.get() + lifetime)
        return true
    }

    private fun excludedHeaders(headers: Map<String, List<String>>): Set<String> =
        HOP_HEADERS +
            headers.entries
                .filter { it.key.equals("Connection", ignoreCase = true) }
                .flatMap { it.value }
                .flatMap { it.split(',') }
                .map { it.trim().lowercase() }

    override fun close() {
        listener.stop(0)
        threads.shutdownNow()
    }

    private companion object {
        const val CONNECT_SECONDS = 5L
        const val REQUEST_SECONDS = 150L
        val CREDENTIALS = setOf("Cookie", "Authorization", "DP-API-Key", "DP-Promotion-Key")
        val UNCACHEABLE = setOf("no-store", "no-cache", "private")
        val HOP_HEADERS =
            setOf(
                "connection",
                "keep-alive",
                "proxy-authenticate",
                "proxy-authorization",
                "te",
                "trailer",
                "transfer-encoding",
                "upgrade",
                "host",
                "content-length",
            )
    }
}

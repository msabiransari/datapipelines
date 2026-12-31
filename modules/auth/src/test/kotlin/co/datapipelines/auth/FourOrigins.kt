package co.datapipelines.auth

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Local four-origin OIDC stub shared by #1410 and #1411 integration tests:
 * server 0 = issuer/discovery/authorization, server 1 = token, server 2 = jwks, server 3 = userinfo.
 * Supports per-server request counts, mutable discovery/JWKS responses, and request hooks (holds/delays).
 */
internal class FourOrigins : AutoCloseable {
    private val servers = List(4) { HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0) }
    private val executors = List(4) { Executors.newCachedThreadPool() }
    private val addresses = servers.map { "http://127.0.0.1:${it.address.port}" }

    val issuer = addresses.first()
    val extras = addresses.drop(1)
    val authorization = "$issuer/auth"
    val token = "${extras[0]}/token"
    val keys = "${extras[1]}/keys"
    val info = "${extras[2]}/info"

    val discoveryReads = AtomicInteger()
    val tokenServerReads = AtomicInteger()
    val keyReads = AtomicInteger()
    val keyServerOtherReads = AtomicInteger()
    val infoServerReads = AtomicInteger()

    @Volatile
    var discoveryStatus: Int = 200

    @Volatile
    var discoveryBody: String = defaultDiscoveryBody()

    @Volatile
    var jwksStatus: Int = 200

    @Volatile
    var jwksBody: String = DEFAULT_JWKS_BODY

    @Volatile
    var onDiscoveryRequest: (() -> Unit)? = null

    @Volatile
    var onJwksRequest: (() -> Unit)? = null

    init {
        servers[0].createContext("/.well-known/openid-configuration") { exchange ->
            discoveryReads.incrementAndGet()
            onDiscoveryRequest?.invoke()
            exchange.reply(discoveryStatus, discoveryBody)
        }
        servers[1].createContext("/") { exchange ->
            tokenServerReads.incrementAndGet()
            exchange.reply(200, "{}")
        }
        servers[2].createContext("/") { exchange ->
            if (exchange.requestURI.path == "/keys") {
                keyReads.incrementAndGet()
                onJwksRequest?.invoke()
                exchange.reply(jwksStatus, jwksBody)
            } else {
                keyServerOtherReads.incrementAndGet()
                exchange.reply(200, jwksBody)
            }
        }
        servers[3].createContext("/") { exchange ->
            infoServerReads.incrementAndGet()
            exchange.reply(200, jwksBody)
        }
        servers.forEachIndexed { idx, server ->
            server.executor = executors[idx]
            server.start()
        }
    }

    fun defaultDiscoveryBody(
        issuerUri: String = issuer,
        authorizationUri: String = authorization,
        tokenUri: String = token,
        jwksUri: String = keys,
        userInfoUri: String? = info,
    ): String {
        val userInfoField = userInfoUri?.let { ""","userinfo_endpoint":"$it"""" } ?: ""
        return """{"issuer":"$issuerUri","authorization_endpoint":"$authorizationUri",""" +
            """"token_endpoint":"$tokenUri","jwks_uri":"$jwksUri"$userInfoField}"""
    }

    fun resetCounts() {
        discoveryReads.set(0)
        tokenServerReads.set(0)
        keyReads.set(0)
        keyServerOtherReads.set(0)
        infoServerReads.set(0)
    }

    fun resetHealthy() {
        discoveryStatus = 200
        discoveryBody = defaultDiscoveryBody()
        jwksStatus = 200
        jwksBody = DEFAULT_JWKS_BODY
        onDiscoveryRequest = null
        onJwksRequest = null
    }

    private fun HttpExchange.reply(
        status: Int,
        body: String,
    ) {
        val bytes = body.toByteArray()
        responseHeaders.add("Content-Type", "application/json")
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }

    override fun close() {
        servers.forEach { it.stop(0) }
        executors.forEach { it.shutdownNow() }
    }

    companion object {
        const val DEFAULT_JWKS_BODY =
            """{"keys":[{"kty":"RSA","kid":"stub","use":"sig","alg":"RS256","n":"AQAB","e":"AQAB"}]}"""
        const val ROTATED_JWKS_BODY =
            """{"keys":[{"kty":"RSA","kid":"stub-rotated","use":"sig","alg":"RS256","n":"AQAB","e":"AQAB"}]}"""
    }
}

package co.datapipelines.integration

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * A minimal, in-process OpenID Provider **discovery** endpoint for app-level tests.
 *
 * `OidcConfig` (auth.md §5.2) performs a real HTTP fetch of each provider's
 * `.well-known/openid-configuration` at startup, and every test in this module boots
 * the FULL application — auth's chain included — so *something* must answer that
 * fetch. Standing up the JDK's own `HttpServer` on an ephemeral loopback port costs
 * milliseconds and no container; the production bean and its discovery behavior are
 * exercised exactly as shipped, only the issuer is a stub. (Same pattern as `auth`'s
 * own `OidcDiscoveryStub`, duplicated because test sources do not cross module bounds.)
 *
 * Only the discovery document is served; nothing here authenticates anybody.
 */
class OidcDiscoveryStub : AutoCloseable {
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    /**
     * One worker per open request. Without an executor `HttpServer` reads each request on its one dispatcher thread, so a
     * single peer that connects and never finishes its request line (another process still dialling a port this one was
     * just given) leaves every later discovery fetch unanswered.
     */
    private val workers: ExecutorService = stubWorkers()

    /** The issuer URI to configure as `datapipelines.auth.oidc.providers[n].issuer-uri`. */
    val issuer: String get() = "http://127.0.0.1:${server.address.port}"

    /** Distinct per-provider issuer URI on the same stub server (#1293 unique issuer_uri). */
    fun issuerFor(name: String): String = "$issuer/$name"

    init {
        server.executor = workers
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            val body =
                when {
                    path == "/.well-known/openid-configuration" -> {
                        metadata(issuer)
                    }

                    path.endsWith("/.well-known/openid-configuration") -> {
                        val prefix = path.removeSuffix("/.well-known/openid-configuration")
                        metadata("$issuer$prefix")
                    }

                    path.endsWith("/protocol/openid-connect/certs") -> {
                        """{"keys":[{"kty":"RSA","kid":"stub-1","use":"sig","alg":"RS256","n":"AQAB","e":"AQAB"}]}"""
                    }

                    else -> {
                        null
                    }
                }
            if (body == null) {
                exchange.sendResponseHeaders(404, -1)
                exchange.close()
            } else {
                val bytes = body.toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
        }
        server.start()
    }

    override fun close() {
        server.stop(0)
        workers.shutdownNow()
    }

    /** The mandatory subset `ClientRegistrations` requires, with `issuer` self-consistent. */
    private fun metadata(iss: String): String =
        """
        {
          "issuer": "$iss",
          "authorization_endpoint": "$iss/protocol/openid-connect/auth",
          "token_endpoint": "$iss/protocol/openid-connect/token",
          "userinfo_endpoint": "$iss/protocol/openid-connect/userinfo",
          "jwks_uri": "$iss/protocol/openid-connect/certs",
          "response_types_supported": ["code"],
          "grant_types_supported": ["authorization_code"],
          "subject_types_supported": ["public"],
          "id_token_signing_alg_values_supported": ["RS256"],
          "scopes_supported": ["openid", "profile", "email"]
        }
        """.trimIndent()
}

/** The daemon worker pool of a loopback identity-provider stub ([OidcDiscoveryStub] says why it needs one). */
internal fun stubWorkers(): ExecutorService =
    Executors.newCachedThreadPool { work -> Thread(work, "oidc-stub-worker").apply { isDaemon = true } }

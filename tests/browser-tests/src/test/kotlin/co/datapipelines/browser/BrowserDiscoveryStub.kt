package co.datapipelines.browser

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets

/**
 * A loopback OpenID discovery document and key set for any issuer path (#1293 r5 W3): what registering an OIDC provider
 * through the System form fetches. No sign-in is completed against it.
 */
internal class BrowserDiscoveryStub : AutoCloseable {
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    fun issuer(slug: String): String = "http://127.0.0.1:${server.address.port}/$slug"

    init {
        server.createContext("/") { ex ->
            try {
                val path = ex.requestURI.path
                val iss = issuer(path.trimStart('/').substringBefore('/'))
                val body =
                    when {
                        path.endsWith("/.well-known/openid-configuration") -> discovery(iss)
                        path.endsWith("/jwks") -> JWKS
                        else -> null
                    }
                if (body == null) {
                    ex.sendResponseHeaders(HTTP_NOT_FOUND, -1)
                } else {
                    val bytes = body.toByteArray(StandardCharsets.UTF_8)
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(HTTP_OK, bytes.size.toLong())
                    ex.responseBody.use { it.write(bytes) }
                }
            } finally {
                ex.close()
            }
        }
        server.start()
    }

    private fun discovery(iss: String): String =
        """
        {"issuer":"$iss","authorization_endpoint":"$iss/auth","token_endpoint":"$iss/token",
         "userinfo_endpoint":"$iss/userinfo","jwks_uri":"$iss/jwks","response_types_supported":["code"],
         "subject_types_supported":["public"],"id_token_signing_alg_values_supported":["RS256"]}
        """.trimIndent()

    override fun close() = server.stop(0)

    private companion object {
        const val HTTP_OK = 200
        const val HTTP_NOT_FOUND = 404
        const val JWKS = """{"keys":[{"kty":"RSA","kid":"k1","use":"sig","alg":"RS256","n":"AQAB","e":"AQAB"}]}"""
    }
}

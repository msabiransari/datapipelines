package co.datapipelines.browser

import com.google.gson.Gson
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * A loopback OpenID provider for any issuer path: the discovery document and key set that registering an OIDC provider
 * through the System form fetches (#1293 r5 W3), and a sign-in page that signs one person in without asking (#1239 §A.2),
 * sending the browser straight back with a code the token endpoint redeems once.
 */
internal class BrowserDiscoveryStub : AutoCloseable {
    private class SignIn(
        val nonce: String,
        val clientId: String,
    )

    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val keys by lazy { KeyPairGenerator.getInstance("RSA").apply { initialize(KEY_BITS) }.generateKeyPair() }
    private val signIns = ConcurrentHashMap<String, SignIn>()
    private val visits = AtomicInteger()

    /** How often a browser reached the sign-in page. */
    val visited: Int get() = visits.get()

    fun issuer(slug: String): String = "http://127.0.0.1:${server.address.port}/$slug"

    init {
        server.createContext("/") { ex ->
            try {
                answer(ex)
            } finally {
                ex.close()
            }
        }
        server.start()
    }

    private fun answer(ex: HttpExchange) {
        val path = ex.requestURI.path
        val iss = issuer(path.trimStart('/').substringBefore('/'))
        if (path.endsWith("/auth")) return signIn(ex)
        val body =
            when {
                path.endsWith("/.well-known/openid-configuration") -> discovery(iss)
                path.endsWith("/jwks") -> jwks()
                path.endsWith("/token") -> token(ex, iss)
                else -> null
            }
        if (body == null) {
            ex.sendResponseHeaders(HTTP_NOT_FOUND, -1)
            return
        }
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        ex.responseHeaders.add("Content-Type", "application/json")
        ex.sendResponseHeaders(HTTP_OK, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    /** The provider's page, whose person is always signed in: it returns the browser at once. */
    private fun signIn(ex: HttpExchange) {
        visits.incrementAndGet()
        val asked = form(ex.requestURI.rawQuery)
        val code = UUID.randomUUID().toString()
        signIns[code] = SignIn(asked.getValue("nonce"), asked.getValue("client_id"))
        val state = URLEncoder.encode(asked.getValue("state"), StandardCharsets.UTF_8)
        ex.responseHeaders.add("Location", "${asked.getValue("redirect_uri")}?code=$code&state=$state")
        ex.sendResponseHeaders(HTTP_FOUND, -1)
    }

    private fun token(
        ex: HttpExchange,
        iss: String,
    ): String? {
        val signIn = signIns.remove(form(ex.requestBody.readBytes().toString(StandardCharsets.UTF_8))["code"].orEmpty()) ?: return null
        val now = Instant.now().epochSecond
        val claims =
            mapOf(
                "iss" to iss,
                "aud" to signIn.clientId,
                "sub" to PERSON,
                "email" to "$PERSON@example.test",
                "email_verified" to true,
                "nonce" to signIn.nonce,
                "iat" to now,
                "exp" to now + TOKEN_SECONDS,
            )
        return Gson().toJson(
            mapOf(
                "access_token" to UUID.randomUUID().toString(),
                "token_type" to "Bearer",
                "expires_in" to TOKEN_SECONDS,
                "scope" to "openid email profile",
                "id_token" to signed(claims),
            ),
        )
    }

    private fun signed(claims: Map<String, Any>): String {
        val head = encoded(Gson().toJson(mapOf("alg" to "RS256", "kid" to KID, "typ" to "JWT")).toByteArray())
        val text = "$head.${encoded(Gson().toJson(claims).toByteArray())}"
        val signature =
            Signature.getInstance("SHA256withRSA").run {
                initSign(keys.private)
                update(text.toByteArray(StandardCharsets.US_ASCII))
                sign()
            }
        return "$text.${encoded(signature)}"
    }

    private fun jwks(): String {
        val public = keys.public as RSAPublicKey
        val key =
            mapOf(
                "kty" to "RSA",
                "kid" to KID,
                "use" to "sig",
                "alg" to "RS256",
                "n" to
                    encoded(
                        public.modulus
                            .toByteArray()
                            .dropWhile { it == 0.toByte() }
                            .toByteArray(),
                    ),
                "e" to encoded(public.publicExponent.toByteArray()),
            )
        return Gson().toJson(mapOf("keys" to listOf(key)))
    }

    private fun encoded(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun form(text: String?): Map<String, String> =
        text.orEmpty().split('&').filter { it.contains('=') }.associate {
            it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), StandardCharsets.UTF_8)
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
        const val HTTP_FOUND = 302
        const val HTTP_NOT_FOUND = 404
        const val KEY_BITS = 2048
        const val KID = "k1"
        const val TOKEN_SECONDS = 300L
        const val PERSON = "browser-person"
    }
}

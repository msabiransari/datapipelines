package co.datapipelines.integration

import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.restassured.RestAssured.given
import io.restassured.response.Response
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * A loopback OpenID provider that completes a real authorization-code sign-in (#1293 r5 W5): discovery, a JWKS with a
 * real RSA key, a token endpoint that records every request and answers an RS256 ID token for the identity the test
 * named, and a userinfo endpoint. One server serves any number of issuers, one per path slug.
 */
internal class OidcSignInStubIdp : AutoCloseable {
    /** The person the next token request of an issuer signs in. */
    data class Identity(
        val subject: String,
        val email: String,
        val clientId: String,
        /** When the person last proved themselves to the provider; null leaves the token without `auth_time`. */
        val authenticatedAt: Instant? = null,
    )

    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val workers = stubWorkers()
    private val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(RSA_BITS) }.genKeyPair()
    private val mapper = ObjectMapper()
    private val tokenRequests = ConcurrentHashMap<String, AtomicInteger>()
    private val identities = ConcurrentHashMap<String, Identity>()
    private val nonces = ConcurrentHashMap<String, String>()

    val baseUrl: String get() = "http://127.0.0.1:${server.address.port}"

    fun issuer(slug: String): String = "$baseUrl/$slug"

    /** Token requests the issuer [slug] has received. */
    fun tokenRequests(slug: String): Int = tokenRequests[slug]?.get() ?: 0

    init {
        server.executor = workers
        server.createContext("/") { ex ->
            try {
                answer(ex)
            } finally {
                ex.close()
            }
        }
        server.start()
    }

    /** A sign-in that the application has started and redirected to this issuer, before its callback. */
    class Started(
        val port: Int,
        val registrationId: String,
        val cookies: Map<String, String>,
        val state: String,
    )

    /**
     * Starts a sign-in at [port] for [registrationId] and completes its callback as [identity] at the issuer [slug]; the
     * answer is the callback's, redirects not followed.
     */
    fun signIn(
        port: Int,
        registrationId: String,
        slug: String,
        identity: Identity,
    ): Response = callback(start(port, registrationId, slug, identity))

    /** Starts a sign-in: the application stores its authorization request and redirects here with state and nonce. */
    fun start(
        port: Int,
        registrationId: String,
        slug: String,
        identity: Identity,
    ): Started {
        val start =
            given()
                .port(port)
                .redirects()
                .follow(false)
                .get("/oauth2/authorization/$registrationId")
        check(start.statusCode() == HTTP_FOUND) { "the sign-in did not start: ${start.statusCode()}" }
        val query = query(requireNotNull(start.header("Location")))
        identities[slug] = identity
        query["nonce"]?.let { nonces[slug] = it }
        return Started(port, registrationId, start.cookies(), requireNotNull(query["state"]))
    }

    /**
     * The next token request of [slug] signs in [identity], answering the request an application sent the browser here with:
     * [location] is that redirect. Another [nonce] makes it the answer to somebody else's request.
     */
    fun answers(
        location: String,
        slug: String,
        identity: Identity,
        nonce: String? = query(location)["nonce"],
    ) {
        identities[slug] = identity
        if (nonce == null) nonces.remove(slug) else nonces[slug] = nonce
    }

    /** The browser's return to the application's callback with a code for the identity [start] was begun for. */
    fun callback(started: Started): Response =
        given()
            .port(started.port)
            .redirects()
            .follow(false)
            .cookies(started.cookies)
            .queryParam("code", "code-stub")
            .queryParam("state", started.state)
            .get("/login/oauth2/code/${started.registrationId}")

    private fun answer(ex: HttpExchange) {
        val path = ex.requestURI.path
        val slug = path.trimStart('/').substringBefore('/')
        val body =
            when {
                path.endsWith("/.well-known/openid-configuration") -> discovery(issuer(slug))
                path.endsWith("/jwks") -> jwks()
                path.endsWith("/token") -> token(slug)
                path.endsWith("/userinfo") -> identities[slug]?.let(::claims)?.let(mapper::writeValueAsString)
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

    private fun discovery(iss: String): String =
        mapper.writeValueAsString(
            mapOf(
                "issuer" to iss,
                "authorization_endpoint" to "$iss/auth",
                "token_endpoint" to "$iss/token",
                "userinfo_endpoint" to "$iss/userinfo",
                "jwks_uri" to "$iss/jwks",
                "response_types_supported" to listOf("code"),
                "subject_types_supported" to listOf("public"),
                "id_token_signing_alg_values_supported" to listOf("RS256"),
            ),
        )

    private fun jwks(): String {
        val public = keys.public as RSAPublicKey
        val key =
            mapOf(
                "kty" to "RSA",
                "kid" to KID,
                "use" to "sig",
                "alg" to "RS256",
                "n" to b64(public.modulus),
                "e" to b64(public.publicExponent),
            )
        return mapper.writeValueAsString(mapOf("keys" to listOf(key)))
    }

    private fun token(slug: String): String? {
        tokenRequests.computeIfAbsent(slug) { AtomicInteger() }.incrementAndGet()
        val identity = identities[slug] ?: return null
        val now = Instant.now().epochSecond
        val idClaims =
            claims(identity) +
                mapOf("iss" to issuer(slug), "aud" to identity.clientId, "iat" to now, "exp" to now + TOKEN_SECONDS) +
                listOfNotNull(nonces[slug]?.let { "nonce" to it }).toMap()
        return mapper.writeValueAsString(
            mapOf(
                "access_token" to "access-${identity.subject}",
                "token_type" to "Bearer",
                "expires_in" to TOKEN_SECONDS,
                "scope" to "openid email profile",
                "id_token" to signed(idClaims),
            ),
        )
    }

    private fun claims(identity: Identity): Map<String, Any> =
        mapOf("sub" to identity.subject, "email" to identity.email, "email_verified" to true, "name" to "Stub ${identity.subject}") +
            listOfNotNull(identity.authenticatedAt?.let { "auth_time" to it.epochSecond })

    private fun signed(claims: Map<String, Any>): String {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val header = encoder.encodeToString(mapper.writeValueAsBytes(mapOf("alg" to "RS256", "kid" to KID, "typ" to "JWT")))
        val payload = encoder.encodeToString(mapper.writeValueAsBytes(claims))
        val signer = Signature.getInstance("SHA256withRSA").apply { initSign(keys.private) }
        signer.update("$header.$payload".toByteArray(StandardCharsets.US_ASCII))
        return "$header.$payload.${encoder.encodeToString(signer.sign())}"
    }

    private fun b64(value: BigInteger): String {
        val bytes = value.toByteArray().let { if (it.size > 1 && it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun query(location: String): Map<String, String> =
        URI(location).rawQuery.orEmpty().split('&').filter { it.contains('=') }.associate {
            decode(it.substringBefore('=')) to decode(it.substringAfter('='))
        }

    private fun decode(part: String): String = URLDecoder.decode(part, StandardCharsets.UTF_8)

    override fun close() {
        server.stop(0)
        workers.shutdownNow()
    }

    private companion object {
        const val RSA_BITS = 2048
        const val KID = "stub-1"
        const val TOKEN_SECONDS = 300L
        const val HTTP_OK = 200
        const val HTTP_FOUND = 302
        const val HTTP_NOT_FOUND = 404
    }
}

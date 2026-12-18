package co.datapipelines.auth

import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.time.Instant

class ProviderMetadataHttpClientTest {
    private val mapper = ObjectMapper()
    private lateinit var server: HttpServer
    private lateinit var baseUrl: String

    @BeforeEach
    fun startServer() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        baseUrl = "http://127.0.0.1:${server.address.port}"
        server.createContext("/ok/.well-known/openid-configuration") { ex ->
            val body =
                """
                {
                  "issuer": "$baseUrl/ok",
                  "authorization_endpoint": "$baseUrl/ok/authorize",
                  "token_endpoint": "$baseUrl/ok/token",
                  "jwks_uri": "$baseUrl/ok/jwks",
                  "userinfo_endpoint": "$baseUrl/ok/userinfo"
                }
                """.trimIndent().toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/ok/jwks") { ex ->
            val body = """{"keys":[{"kty":"RSA","kid":"k1","n":"abc","e":"AQAB"}]}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/redirect/.well-known/openid-configuration") { ex ->
            ex.responseHeaders.add("Location", "$baseUrl/ok/.well-known/openid-configuration")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        server.createContext("/huge/.well-known/openid-configuration") { ex ->
            val body = ByteArray(4096) { 'a'.code.toByte() }
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/wrong-issuer/.well-known/openid-configuration") { ex ->
            val body =
                """
                {
                  "issuer": "https://other.example/issuer",
                  "authorization_endpoint": "$baseUrl/ok/authorize",
                  "token_endpoint": "$baseUrl/ok/token",
                  "jwks_uri": "$baseUrl/ok/jwks"
                }
                """.trimIndent().toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/empty-jwks") { ex ->
            val body = """{"keys":[]}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
    }

    @AfterEach
    fun stopServer() {
        server.stop(0)
    }

    @Test
    fun `fetches valid OIDC discovery and JWKS inside allowlist and rejects redirects, caps, and non-allowlisted origins`() {
        val now = Instant.parse("2026-10-01T12:00:00Z")
        val client = ProviderMetadataHttpClient(mapper, timeoutSeconds = 5L, allowLoopbackHttp = true, maxMetadataBytes = 1024) { now }
        val pinned =
            client.fetchOidcMetadata(
                expectedIssuerUri = "$baseUrl/ok",
                discoveryUri = "$baseUrl/ok/.well-known/openid-configuration",
                approvedOrigins = setOf(baseUrl),
            )
        pinned.issuerUri shouldBe "$baseUrl/ok"
        pinned.jwksUri shouldBe "$baseUrl/ok/jwks"
        pinned.metadataDigest.length shouldBe 64
        pinned.jwksDigest.length shouldBe 64
        pinned.refreshedAt shouldBe now

        val redirectError =
            assertThrows(ProviderMetadataException::class.java) {
                client.fetchOidcMetadata("$baseUrl/redirect", "$baseUrl/redirect/.well-known/openid-configuration", setOf(baseUrl))
            }
        redirectError.reasonCode shouldBe "redirect_refused"

        val capError =
            assertThrows(ProviderMetadataException::class.java) {
                client.fetchOidcMetadata("$baseUrl/huge", "$baseUrl/huge/.well-known/openid-configuration", setOf(baseUrl))
            }
        capError.reasonCode shouldBe "response_too_large"

        val issuerError =
            assertThrows(ProviderMetadataException::class.java) {
                client.fetchOidcMetadata("$baseUrl/wrong-issuer", "$baseUrl/wrong-issuer/.well-known/openid-configuration", setOf(baseUrl))
            }
        issuerError.reasonCode shouldBe "issuer_mismatch"

        val originError =
            assertThrows(ProviderMetadataException::class.java) {
                client.fetchOidcMetadata("$baseUrl/ok", "$baseUrl/ok/.well-known/openid-configuration", setOf("https://other.example"))
            }
        originError.reasonCode shouldBe "origin_not_allowlisted"

        val emptyJwks =
            assertThrows(ProviderMetadataException::class.java) {
                client.fetchManagedJwksDigest("$baseUrl/empty-jwks", setOf(baseUrl))
            }
        emptyJwks.reasonCode shouldBe "empty_jwks"
        client.fetchManagedJwksDigest("$baseUrl/ok/jwks", setOf(baseUrl)).length shouldBe 64

        val hardenedClient = ProviderMetadataHttpClient(mapper, allowLoopbackHttp = false)
        val schemeError =
            assertThrows(ProviderMetadataException::class.java) {
                hardenedClient.canonicalizeOrigin(baseUrl)
            }
        schemeError.reasonCode shouldBe "scheme_not_allowed"

        client.validateCallbackUri("https://dp.example/login/oauth2/code/google", "https://dp.example", "google") shouldBe
            "https://dp.example/login/oauth2/code/google"
        assertThrows(ProviderMetadataException::class.java) {
            client.validateCallbackUri("https://evil.example/login/oauth2/code/google", "https://dp.example", "google")
        }.reasonCode shouldBe "callback_uri_mismatch"
    }
}

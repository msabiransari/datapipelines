package co.datapipelines.auth.oauth

import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.AuthProviderRow
import co.datapipelines.auth.OAuth2ProviderStub
import co.datapipelines.auth.OidcConfig
import co.datapipelines.auth.SecretSealer
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.KeyUse
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.net.InetSocketAddress
import java.net.URI
import java.time.Instant
import java.util.Date
import java.util.UUID

/** One trip to a Business provider and back (#1239 §A.2), over the real token client and ID-token decoder. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BusinessUpstreamSignInTest {
    private val key = signingKey("first")
    private val served = mutableListOf<String>()

    @Volatile private var published: RSAKey = key

    @Volatile private var tokenStatus = 200

    @Volatile private var tokenBody = "{}"

    @Volatile private var keysStatus = 200
    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                exchange.use {
                    val token = it.requestURI.path == "/token"
                    if (token) served += it.requestBody.readAllBytes().decodeToString()
                    val body = (if (token) tokenBody else JWKSet(published.toPublicJWK()).toString()).toByteArray()
                    it.responseHeaders.add("Content-Type", "application/json")
                    it.sendResponseHeaders(if (token) tokenStatus else keysStatus, body.size.toLong())
                    it.responseBody.write(body)
                }
            }
            start()
        }
    private val issuer = "http://127.0.0.1:${server.address.port}"
    private val providers = mockk<AuthProviderRepository>()
    private val sealer = mockk<SecretSealer> { every { open(any(), any()) } returns "upstream-secret" }
    private val config = OidcConfig()
    private val upstream =
        OidcBusinessUpstream(
            providers,
            sealer,
            config.providerTokenResponseClient(AuthProperties()),
            config.providerIdTokenDecoderFactory(AuthProperties()),
            IssuerEndpoints("https://dp.example.test"),
        )
    private val base = provider()

    @AfterAll
    fun stop() = server.stop(0)

    @BeforeEach
    fun healthy() {
        served.clear()
        published = key
        tokenStatus = 200
        keysStatus = 200
        answerWith(base)
    }

    @Test
    fun `a sign-in leaves with its own random state nonce and challenge for the provider's own callback`() {
        val first = ready()
        val sent = OAuth2ProviderStub.query(URI(first.location))
        sent["redirect_uri"] shouldBe "https://dp.example.test/oauth2/business/callback/corp"
        sent["state"] shouldBe first.secrets.state
        sent["nonce"] shouldBe first.secrets.nonce
        sent["code_challenge_method"] shouldBe "S256"
        Pkce.matches(first.secrets.codeVerifier, sent.getValue("code_challenge")) shouldBe true
        sent["scope"] shouldBe "openid"
        val second = ready()
        listOf(second.secrets.state, second.secrets.nonce, second.secrets.codeVerifier).zip(
            listOf(first.secrets.state, first.secrets.nonce, first.secrets.codeVerifier),
        ) { a, b -> a shouldNotBe b }
        first.toString() shouldNotContain first.secrets.state
        first.secrets.toString() shouldNotContain first.secrets.nonce
        first.location shouldNotContain first.secrets.codeVerifier
    }

    @Test
    fun `the provider's token for this trip names the person`() {
        val secrets = ready().secrets
        val signedInAt = Instant.now().minusSeconds(40).epochSecond
        token(secrets) { claim("auth_time", signedInAt) }
        val verdict = verify(secrets).shouldBeInstanceOf<UpstreamVerdict.Verified>()
        listOf(verdict.issuer, verdict.subject, verdict.authenticatedAt.epochSecond) shouldBe listOf(issuer, SUBJECT, signedInAt)
        verdict.toString() shouldNotContain SUBJECT
        val sent = OAuth2ProviderStub.query(URI("http://x/?${served.single()}"))
        listOf(sent["code"], sent["code_verifier"], sent["redirect_uri"]) shouldBe
            listOf("up-code", secrets.codeVerifier, "https://dp.example.test/oauth2/business/callback/corp")
        verify(secrets, "up-code", issuer).shouldBeInstanceOf<UpstreamVerdict.Verified>()
    }

    @Test
    fun `the time and the end of a sign-in are the provider's own and never the moment it came back`() {
        val secrets = ready().secrets
        val issued = Instant.now().epochSecond
        val end = issued + 120
        token(secrets) { claim("auth_time", issued - 7200).expirationTime(Date.from(Instant.ofEpochSecond(end))) }
        val old = verify(secrets).shouldBeInstanceOf<UpstreamVerdict.Verified>()
        listOf(old.authenticatedAt.epochSecond, old.assertionExpiresAt.epochSecond) shouldBe listOf(issued - 7200, end)
        token(secrets) { issueTime(Date.from(Instant.ofEpochSecond(issued - 30))) }
        verify(secrets)
            .shouldBeInstanceOf<UpstreamVerdict.Verified>()
            .authenticatedAt.epochSecond shouldBe issued - 30
    }

    @Test
    fun `an address counts only when the token says true and not a word like it`() {
        val secrets = ready().secrets
        val address = "newcomer@example.test"
        val told = mapOf<Any?, String?>(true to address, false to null, null to null, "true" to null, 1 to null)
        told.forEach { (claim, expected) ->
            token(secrets) { claim("email", address).claim("email_verified", claim) }
            val verdict = verify(secrets).shouldBeInstanceOf<UpstreamVerdict.Verified>()
            withClue("email_verified = $claim") { listOf(verdict.subject, verdict.verifiedEmail) shouldBe listOf(SUBJECT, expected) }
            verdict.toString() shouldNotContain address
        }
        listOf<Any?>(null, " ", 7, "a".repeat(321)).forEach { odd ->
            token(secrets) { claim("email", odd).claim("email_verified", true) }
            verify(secrets).shouldBeInstanceOf<UpstreamVerdict.Verified>().verifiedEmail shouldBe null
        }
    }

    @Test
    fun `an answer that is not this provider's token for this trip is refused`() {
        val secrets = ready().secrets
        refusal(secrets) { claim("nonce", "another-trip") } shouldBe "nonce_mismatch"
        refusal(secrets) { claim("nonce", null) } shouldBe "nonce_mismatch"
        refusal(secrets) { audience("another-client") } shouldBe "id_token_invalid"
        refusal(secrets) { issuer("https://elsewhere.example") } shouldBe "id_token_invalid"
        refusal(secrets) { expirationTime(Date.from(Instant.now().minusSeconds(600))) } shouldBe "id_token_invalid"
        refusal(secrets) { subject("s".repeat(513)) } shouldBe "subject_invalid"
        token(secrets, signer = signingKey("first"))
        verify(secrets) shouldBe UpstreamVerdict.Refused("id_token_invalid")
        tokenBody = """{"access_token":"a","token_type":"bearer"}"""
        verify(secrets) shouldBe UpstreamVerdict.Refused("id_token_missing")
        token(secrets)
        verify(secrets, "up-code", "https://elsewhere.example") shouldBe UpstreamVerdict.Refused("issuer_mismatch")
        tokenStatus = 400
        tokenBody = """{"error":"invalid_grant"}"""
        verify(secrets) shouldBe UpstreamVerdict.Refused("code_refused")
    }

    @Test
    fun `a provider that cannot answer is an outage and never a refusal`() {
        val secrets = ready().secrets
        tokenStatus = 500
        tokenBody = "broken"
        verify(secrets) shouldBe UpstreamVerdict.Unavailable("token_endpoint")
        tokenStatus = 200
        token(secrets)
        answerWith(base.copy(revision = 2))
        keysStatus = 500
        verify(secrets) shouldBe UpstreamVerdict.Unavailable("provider_keys")
        every { sealer.open(any(), any()) } throws IllegalStateException("wrong key")
        verify(secrets) shouldBe UpstreamVerdict.Unavailable("provider_secret")
        every { sealer.open(any(), any()) } returns "upstream-secret"
    }

    @Test
    fun `a provider changed since the last sign-in is read with its new keys`() {
        val secrets = ready().secrets
        token(secrets)
        verify(secrets).shouldBeInstanceOf<UpstreamVerdict.Verified>()
        val rotated = signingKey("first")
        published = rotated
        answerWith(base.copy(revision = 3))
        token(secrets, signer = rotated)
        verify(secrets).shouldBeInstanceOf<UpstreamVerdict.Verified>()
    }

    @Test
    fun `no secret leaves for a provider that may not serve a Business sign-in`() {
        val secrets = ready().secrets
        val rows =
            mapOf(
                base.copy(state = "DISABLED") to "provider_ineligible",
                base.copy(revokedAt = Instant.now()) to "provider_ineligible",
                base.copy(protocol = AuthProviderRow.PROTOCOL_OAUTH2) to "provider_ineligible",
                base.copy(issuerUri = null) to "provider_ineligible",
                base.copy(metadataExpiresAt = Instant.now().minusSeconds(1)) to "provider_ineligible",
            )
        rows.forEach { (row, reason) ->
            answerWith(row)
            upstream.begin(row.id) shouldBe UpstreamStart.Refused(reason)
            verify(secrets) shouldBe UpstreamVerdict.Refused(reason)
        }
        answerWith(base, namespace = false)
        upstream.begin(base.id) shouldBe UpstreamStart.Refused("namespace_unverified")
        answerWith(base.copy(jwksUri = null))
        upstream.begin(base.id) shouldBe UpstreamStart.Unavailable("provider_incomplete")
        every { providers.findProviderById(base.id) } returns null
        upstream.begin(base.id) shouldBe UpstreamStart.Refused("provider_unknown")
        served shouldBe emptyList()
    }

    private fun ready() = upstream.begin(base.id).shouldBeInstanceOf<UpstreamStart.Ready>()

    private fun verify(
        secrets: UpstreamSecrets,
        code: String = "up-code",
        answeredBy: String? = null,
    ) = upstream.verify(base.id, secrets, UpstreamAnswer(code, answeredBy))

    private fun refusal(
        secrets: UpstreamSecrets,
        change: JWTClaimsSet.Builder.() -> Unit,
    ): String {
        token(secrets, change = change)
        return verify(secrets).shouldBeInstanceOf<UpstreamVerdict.Refused>().reason
    }

    private fun answerWith(
        row: AuthProviderRow,
        namespace: Boolean = true,
    ) {
        every { providers.findProviderById(base.id) } returns row
        every { providers.findProviderNamespace(any(), any()) } returns null
        every { providers.findProviderNamespace(row.id, row.revision) } returns mockk { every { isVerified } returns namespace }
        every { providers.currentDbTime() } answers { Instant.now() }
    }

    private fun token(
        secrets: UpstreamSecrets,
        signer: RSAKey = key,
        change: JWTClaimsSet.Builder.() -> Unit = {},
    ) {
        val now = Instant.now()
        val claims =
            JWTClaimsSet
                .Builder()
                .issuer(issuer)
                .subject(SUBJECT)
                .audience(CLIENT)
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plusSeconds(300)))
                .claim("nonce", secrets.nonce)
                .apply(change)
                .build()
        val jwt = SignedJWT(JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signer.keyID).build(), claims)
        jwt.sign(RSASSASigner(signer))
        tokenBody = """{"access_token":"a","token_type":"bearer","id_token":"${jwt.serialize()}"}"""
    }

    private fun provider(): AuthProviderRow {
        val now = Instant.now()
        return AuthProviderRow(
            id = UUID.randomUUID(),
            registrationId = "corp",
            protocol = AuthProviderRow.PROTOCOL_OIDC,
            state = AuthProviderRow.STATE_ACTIVE,
            systemEnabled = false,
            displayName = "Corp",
            issuerUri = issuer,
            discoveryUri = null,
            jwksUri = "$issuer/certs",
            authorizationUri = "$issuer/authorize",
            tokenUri = "$issuer/token",
            userInfoUri = null,
            userNameAttribute = null,
            emailsUri = null,
            scopes = listOf("openid"),
            pictureHosts = emptyList(),
            trustEmailWithoutVerifiedClaim = false,
            approvedRedirects = emptyList(),
            approvedOrigins = emptyList(),
            callbackUri = "https://dp.example.test/login/oauth2/code/corp",
            clientId = CLIENT,
            credentialRef = "corp",
            credentialVersion = 1,
            clientSecretSealed = byteArrayOf(1),
            encryptionKeyVersion = 1,
            ownerId = "owner",
            currentVersion = 1,
            revision = 1,
            metadataExpiresAt = null,
            revokedAt = null,
            createdAt = now,
            updatedAt = now,
        )
    }

    private companion object {
        const val SUBJECT = "person-0001"
        const val CLIENT = "dp-at-corp"

        fun signingKey(kid: String): RSAKey = RSAKeyGenerator(2048).keyUse(KeyUse.SIGNATURE).keyID(kid).generate()
    }
}

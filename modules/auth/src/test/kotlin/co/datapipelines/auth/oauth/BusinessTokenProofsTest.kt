package co.datapipelines.auth.oauth

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.JWSSigner
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.jwk.JWK
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Date
import java.util.UUID

/** What counts as a Business resource token, and which keys prove a Business service (#1239 §A.2/§A.3). */
class BusinessTokenProofsTest {
    private val now = Instant.now().truncatedTo(ChronoUnit.SECONDS)
    private val signer =
        IssuerKeyRow(UUID.randomUUID(), KEY.keyID, IssuerKeyState.SIGNING, 1, KEY.toPublicJWK().toJSONString(), null, true, true)
    private val rows =
        mockk<IssuerSigningKeyRepository> {
            every { side } returns OauthSide.BUSINESS
            every { find(any()) } returns null
            every { find(KEY.keyID) } returns signer
            every { currentSigner(forUpdate = true) } returns
                IssuerSignerRow(signer, BoundSealer.seal(KEY.toJSONString(), "oauth-issuer-key:business:${KEY.keyID}"))
            every { noteIssued(KEY.keyID, any()) } returns 1
        }
    private val tokens = BusinessResourceTokens(ISSUER, IssuerSigningKeys(rows, IssuerKeyFactory(BoundSealer, OauthSide.BUSINESS)))

    private fun claims(
        tenantId: UUID? = UUID.randomUUID(),
        session: BusinessSessionClaims? = BusinessSessionClaims(UUID.randomUUID(), 2, 3, null),
    ) = BusinessTokenClaims(
        grantId = UUID.randomUUID(),
        clientId = UUID.randomUUID(),
        subjectId = UUID.randomUUID(),
        audience = AUDIENCE,
        role = "reader",
        tenantId = tenantId,
        session = session,
        issuedAt = now,
        expiresAt = now.plusSeconds(900),
    )

    private fun signedSet(claims: BusinessTokenClaims): JWTClaimsSet =
        SignedJWT.parse(tokens.sign(claims).shouldNotBeNull().value).jwtClaimsSet

    private fun signed(
        set: JWTClaimsSet,
        type: String = "dp-business+jwt",
    ): String {
        val header =
            JWSHeader
                .Builder(JWSAlgorithm.RS256)
                .keyID(KEY.keyID)
                .type(JOSEObjectType(type))
                .build()
        return SignedJWT(header, set).apply { sign(RSASSASigner(KEY)) }.serialize()
    }

    @Test
    fun `a person's, an actor's and a service's token prove exactly the claims they were given`() {
        val session = BusinessSessionClaims(UUID.randomUUID(), 2, 3, UUID.randomUUID())
        listOf(claims(), claims(tenantId = null), claims(session = session), claims(session = null)).forEach { given ->
            val token = tokens.sign(given).shouldNotBeNull()
            val proven = tokens.prove(token.value, now).shouldNotBeNull()
            proven.claims shouldBe given
            (proven.signingKeyId to proven.kid) shouldBe (signer.id to KEY.keyID)
            tokens.prove(token.value, now.plusSeconds(900)).shouldBeNull()
        }
    }

    @Test
    fun `the claim names are the documented ones and nothing more`() {
        val common = setOf("iss", "aud", "client_id", "principal_type", "sub", "role", "scope", "iat", "exp", "jti")
        val person = common + setOf("sid", "session_revision", "context_revision")
        signedSet(claims()).claims.keys shouldBe person + "tenant_id"
        signedSet(claims(tenantId = null)).claims.keys shouldBe person
        signedSet(claims(tenantId = null, session = null)).claims.keys shouldBe common
        signedSet(claims(session = BusinessSessionClaims(UUID.randomUUID(), 1, 1, UUID.randomUUID()))).claims.keys shouldBe
            person + setOf("tenant_id", "actor")
    }

    @Test
    fun `a token whose claims disagree with each other is no Business token`() {
        val person = signedSet(claims())
        val service = signedSet(claims(session = null))

        fun changed(
            from: JWTClaimsSet,
            change: (JWTClaimsSet.Builder) -> JWTClaimsSet.Builder,
        ) = signed(change(JWTClaimsSet.Builder(from)).build())
        tokens.prove(signed(person), now).shouldNotBeNull()
        val refused =
            mapOf(
                "System type" to signed(person, "dp-system+jwt"),
                "a tenant under Business scope" to changed(person) { it.claim("scope", "business") },
                "tenant scope without a tenant" to changed(person) { it.claim("tenant_id", null) },
                "a service with a session" to changed(person) { it.claim("principal_type", "service") },
                "a person without a session" to changed(service) { it.claim("principal_type", "human") },
                "half a session" to changed(person) { it.claim("context_revision", null) },
                "a service that acts" to changed(service) { it.claim("actor", "${UUID.randomUUID()}") },
                "permissions" to changed(person) { it.claim("permissions", listOf("all")) },
                "an application id" to changed(person) { it.claim("app_key", "app") },
                "a tenant that is no id" to changed(person) { it.claim("tenant_id", "first") },
                "a revision that is text" to changed(person) { it.claim("session_revision", "two") },
                "another issuer" to changed(person) { it.issuer("https://idp.example") },
            )
        refused.forEach { (name, token) -> withClue(name) { tokens.prove(token, now).shouldBeNull() } }
    }

    @Test
    fun `System keys cannot sign Business tokens`() {
        val system = mockk<IssuerSigningKeyRepository> { every { side } returns OauthSide.SYSTEM }
        val keys = IssuerSigningKeys(system, IssuerKeyFactory(BoundSealer, OauthSide.SYSTEM))
        shouldThrow<IllegalArgumentException> { BusinessResourceTokens(ISSUER, keys) }
    }

    private val client = UUID.randomUUID()

    private fun assertion(
        key: JWK,
        algorithm: JWSAlgorithm,
    ): String {
        val set =
            JWTClaimsSet
                .Builder()
                .issuer("$client")
                .subject("$client")
                .audience(ENDPOINT)
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plusSeconds(120)))
                .jwtID("jti")
                .build()
        val signer: JWSSigner = if (key is ECKey) ECDSASigner(key) else RSASSASigner(key as RSAKey)
        return SignedJWT(JWSHeader.Builder(algorithm).keyID(key.keyID).build(), set).apply { sign(signer) }.serialize()
    }

    private fun assertionsFor(
        side: OauthSide,
        stored: JWK,
    ) = ClientAssertions(side) { _, kid -> ClientKeyRow(kid, stored.toPublicJWK().toJSONString(), 1, true) }

    @Test
    fun `each registered curve proves a Business service under its own algorithm and never a System one`() {
        val curves = mapOf(Curve.P_256 to JWSAlgorithm.ES256, Curve.P_384 to JWSAlgorithm.ES384, Curve.P_521 to JWSAlgorithm.ES512)
        curves.forEach { (curve, algorithm) ->
            val key = ECKeyGenerator(curve).keyID("ec").generate()
            val token = assertion(key, algorithm)
            withClue(curve.name) {
                assertionsFor(OauthSide.BUSINESS, key).verify(token, ENDPOINT, now).shouldNotBeNull().clientId shouldBe client
                assertionsFor(OauthSide.SYSTEM, key).verify(token, ENDPOINT, now).shouldBeNull()
                val stranger = ECKeyGenerator(curve).keyID("ec").generate()
                assertionsFor(OauthSide.BUSINESS, stranger).verify(token, ENDPOINT, now).shouldBeNull()
                assertionsFor(OauthSide.BUSINESS, KEY).verify(token, ENDPOINT, now).shouldBeNull()
            }
        }
    }

    @Test
    fun `an RSA key proves both sides under RS256 only`() {
        listOf(OauthSide.SYSTEM, OauthSide.BUSINESS).forEach { side ->
            assertionsFor(side, KEY).verify(assertion(KEY, JWSAlgorithm.RS256), ENDPOINT, now).shouldNotBeNull()
            assertionsFor(side, KEY).verify(assertion(KEY, JWSAlgorithm.PS256), ENDPOINT, now).shouldBeNull()
        }
        ClientAssertions.algorithmNames(setOf(OauthSide.SYSTEM)) shouldBe listOf("RS256")
        ClientAssertions.algorithmNames(setOf(OauthSide.SYSTEM, OauthSide.BUSINESS)).toSet() shouldBe
            setOf("RS256", "ES256", "ES384", "ES512")
    }

    private companion object {
        const val ISSUER = "https://dp.example"
        const val AUDIENCE = "https://dp.example/resources/business"
        const val ENDPOINT = "https://dp.example/oauth2/token"
        val KEY: RSAKey = RSAKeyGenerator(2048).keyID("business-key").generate()
    }
}

package co.datapipelines.auth.oauth

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.net.URI
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Date
import java.util.UUID

/** What counts as a System resource token and as a client assertion (#1239 §A.2). Every near miss is refused alike. */
class OauthTokenProofsTest {
    private val now = Instant.now().truncatedTo(ChronoUnit.SECONDS)
    private val issuerKey: RSAKey = KEY
    private val signer =
        IssuerKeyRow(UUID.randomUUID(), KEY.keyID, IssuerKeyState.SIGNING, 1, KEY.toPublicJWK().toJSONString(), null, true, true)
    private val rows =
        mockk<IssuerSigningKeyRepository> {
            every { side } returns OauthSide.SYSTEM
            every { find(any()) } returns null
            every { find(KEY.keyID) } returns signer
            every { currentSigner(forUpdate = true) } returns
                IssuerSignerRow(signer, BoundSealer.seal(KEY.toJSONString(), "oauth-issuer-key:system:${KEY.keyID}"))
            every { noteIssued(KEY.keyID, any()) } returns 1
        }
    private val tokens = SystemResourceTokens(ISSUER, IssuerSigningKeys(rows, IssuerKeyFactory(BoundSealer, OauthSide.SYSTEM)))

    private fun claims(
        workspace: WorkspaceClaim? = WorkspaceClaim(UUID.randomUUID(), "author"),
        service: Boolean = false,
    ) = SystemTokenClaims(
        grantId = UUID.randomUUID(),
        clientId = UUID.randomUUID(),
        subjectId = UUID.randomUUID(),
        service = service,
        audience = AUDIENCE,
        scope = if (workspace == null) "system" else "workspace",
        workspace = workspace,
        issuedAt = now,
        expiresAt = now.plusSeconds(900),
    )

    private fun signed(
        set: JWTClaimsSet,
        type: String? = "dp-system+jwt",
        kid: String = KEY.keyID,
        key: RSAKey = issuerKey,
        algorithm: JWSAlgorithm = JWSAlgorithm.RS256,
        header: (JWSHeader.Builder) -> JWSHeader.Builder = { it },
    ): String {
        val builder = JWSHeader.Builder(algorithm).keyID(kid)
        type?.let { builder.type(JOSEObjectType(it)) }
        return SignedJWT(header(builder).build(), set).apply { sign(RSASSASigner(key)) }.serialize()
    }

    private fun setOf(claims: SystemTokenClaims): JWTClaimsSet = SignedJWT.parse(tokens.sign(claims).shouldNotBeNull().value).jwtClaimsSet

    private fun changed(change: (JWTClaimsSet.Builder) -> JWTClaimsSet.Builder): JWTClaimsSet =
        change(JWTClaimsSet.Builder(setOf(claims()))).build()

    @Test
    fun `a signed token proves exactly the claims it was given`() {
        listOf(claims(), claims(workspace = null, service = true)).forEach { given ->
            val token = tokens.sign(given).shouldNotBeNull()
            val proven = tokens.prove(token.value, now).shouldNotBeNull()
            proven.claims shouldBe given
            proven.signingKeyId shouldBe signer.id
            tokens.prove(token.value, now.plusSeconds(900)).shouldBeNull()
        }
    }

    @Test
    fun `a token with another header, claim, issuer or audience is no System token`() {
        val whole = setOf(claims())
        tokens.prove(signed(whole), now).shouldNotBeNull()
        val refused =
            mapOf(
                "Business type" to signed(whole, type = "dp-business+jwt"),
                "no type" to signed(whole, type = null),
                "another algorithm" to signed(whole, algorithm = JWSAlgorithm.RS512),
                "unknown key" to signed(whole, kid = "system-other"),
                "a stranger's signature" to signed(whole, key = STRANGER),
                "an extra header" to signed(whole) { it.customParam("extra", "1") },
                "one claim more" to signed(changed { it.claim("sid", "x") }),
                "one claim fewer" to signed(changed { it.claim("role", null) }),
                "another issuer" to signed(changed { it.issuer("https://other.example") }),
                "two audiences" to signed(changed { it.audience(listOf(AUDIENCE, "https://other.example")) }),
                "an unknown principal" to signed(changed { it.claim("principal_type", "delegated") }),
                "an unknown scope" to signed(changed { it.claim("scope", "system") }),
                "a subject that is no id" to signed(changed { it.subject("someone") }),
                "no token at all" to "not-a-token",
                "an endless one" to "a".repeat(8_193),
            )
        refused.forEach { (name, token) -> withClue(name) { tokens.prove(token, now).shouldBeNull() } }
    }

    @Test
    fun `Business keys cannot sign System tokens`() {
        val business = mockk<IssuerSigningKeyRepository> { every { side } returns OauthSide.BUSINESS }
        val keys = IssuerSigningKeys(business, IssuerKeyFactory(BoundSealer, OauthSide.BUSINESS))
        shouldThrow<IllegalArgumentException> { SystemResourceTokens(ISSUER, keys) }
    }

    private val client = UUID.randomUUID()
    private var usable = true
    private val assertions =
        ClientAssertions(OauthSide.SYSTEM) { id, kid ->
            ClientKeyRow(kid, KEY.toPublicJWK().toJSONString(), 3, usable).takeIf { id == client && kid == KEY.keyID }
        }

    private fun assertion(change: (JWTClaimsSet.Builder) -> JWTClaimsSet.Builder = { it }): JWTClaimsSet =
        change(
            JWTClaimsSet
                .Builder()
                .issuer("$client")
                .subject("$client")
                .audience(ENDPOINT)
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plusSeconds(120)))
                .jwtID("jti"),
        ).build()

    @Test
    fun `an assertion of the exact key for this endpoint authenticates its client`() {
        val verified = assertions.verify(signed(assertion(), type = "JWT"), ENDPOINT, now).shouldNotBeNull()
        verified.clientId shouldBe client
        verified.keyRevision shouldBe 3
        verified.expiresAt shouldBe now.plusSeconds(120)
        verified.toString() shouldNotContain "jti"
        assertions.verify(signed(assertion(), type = null), ENDPOINT, now).shouldNotBeNull()
        usable = false
        assertions.verify(signed(assertion(), type = "JWT"), ENDPOINT, now).shouldBeNull()
    }

    @Test
    fun `every other assertion is refused`() {
        fun at(seconds: Long): Date = Date.from(now.plusSeconds(seconds))
        val refused =
            mapOf(
                "another endpoint" to signed(assertion { it.audience("https://dp.example/oauth2/revoke") }, "JWT"),
                "two audiences" to signed(assertion { it.audience(listOf(ENDPOINT, "x")) }, "JWT"),
                "another subject" to signed(assertion { it.subject("${UUID.randomUUID()}") }, "JWT"),
                "an unknown client" to signed(UUID.randomUUID().let { id -> assertion { it.issuer("$id").subject("$id") } }, "JWT"),
                "a client id in capitals" to
                    signed(assertion { it.issuer("$client".uppercase()).subject("$client".uppercase()) }, "JWT"),
                "expired" to signed(assertion { it.issueTime(at(-120)).expirationTime(at(-1)) }, "JWT"),
                "from the future" to signed(assertion { it.issueTime(at(60)) }, "JWT"),
                "not valid yet" to signed(assertion { it.notBeforeTime(at(60)) }, "JWT"),
                "too long a life" to signed(assertion { it.expirationTime(at(301)) }, "JWT"),
                "no id" to signed(assertion { it.jwtID(null) }, "JWT"),
                "an endless id" to signed(assertion { it.jwtID("j".repeat(129)) }, "JWT"),
                "no issue time" to signed(assertion { it.issueTime(null) }, "JWT"),
                "no end" to signed(assertion { it.expirationTime(null) }, "JWT"),
                "a stranger's signature" to signed(assertion(), "JWT", key = STRANGER),
                "another key id" to signed(assertion(), "JWT", kid = "other"),
                "a resource token's type" to signed(assertion()),
                "a key it brings along" to signed(assertion(), "JWT") { it.jwk(KEY.toPublicJWK()) },
                "a key it points to" to signed(assertion(), "JWT") { it.jwkURL(URI("https://attacker.example/keys")) },
                "no assertion" to "x.y",
                "an endless one" to "a".repeat(8_193),
            )
        refused.forEach { (name, token) -> withClue(name) { assertions.verify(token, ENDPOINT, now).shouldBeNull() } }
    }

    private companion object {
        const val ISSUER = "https://dp.example"
        const val AUDIENCE = "https://dp.example/api/system/v1/"
        const val ENDPOINT = "https://dp.example/oauth2/token"
        val KEY: RSAKey = RSAKeyGenerator(2048).keyID("system-key").generate()
        val STRANGER: RSAKey = RSAKeyGenerator(2048).keyID("system-key").generate()
    }
}

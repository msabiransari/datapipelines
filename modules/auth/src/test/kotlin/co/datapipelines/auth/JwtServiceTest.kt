package co.datapipelines.auth

import com.fasterxml.jackson.databind.ObjectMapper
import com.nimbusds.jwt.SignedJWT
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.Date
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Internal session JWT (auth.md §6): issue/validate, HS256 pinning, tamper + expiry, and the #834 provider move. */
class JwtServiceTest {
    private val secretBytes = ByteArray(32) { (it + 1).toByte() }
    private val secret = Base64.getEncoder().encodeToString(secretBytes)
    private val service = JwtService(JwtProperties(secret), AuthProperties())
    private val mapper = ObjectMapper()

    private fun user(isAdmin: Boolean = false) =
        User(
            id = UUID.randomUUID(),
            email = "alice@company.com",
            displayName = "Alice",
            profilePictureUrl = null,
            provider = "keycloak",
            providerSubject = "sub-1",
            isActive = true,
            isAdmin = isAdmin,
            createdAt = Instant.now(),
            updatedAt = Instant.now(),
            lastLoginAt = null,
        )

    private fun serviceAt(
        key: ByteArray,
        millis: Long,
    ) = JwtService(
        JwtProperties(Base64.getEncoder().encodeToString(key)),
        AuthProperties(),
        Clock.fixed(Instant.ofEpochMilli(millis), ZoneOffset.UTC),
    )

    @Test
    fun `issue then validate round-trips subject and email - and carries NO scopes (D-R1)`() {
        val u = user(isAdmin = false)
        val claims = service.validate(service.issue(u))

        claims.subject shouldBe u.id.toString()
        claims["email"] shouldBe u.email
        // RBAC round 1 removed the claim: a session's capability is its MEMBERSHIP in the
        // active workspace, and the old value — a global `author` for every non-admin — is
        // exactly the global capability the round removes.
        claims["scopes"].shouldBeNull()
    }

    @Test
    fun `the amr claim says which credential opened the session, and defaults to pwd`() {
        service.validate(service.issue(user(), loginMethod = LoginMethod.OIDC))[JwtService.AMR_CLAIM] shouldBe "oidc"
        service.validate(service.issue(user(), loginMethod = LoginMethod.PWD))[JwtService.AMR_CLAIM] shouldBe "pwd"
        service.validate(service.issue(user()))[JwtService.AMR_CLAIM] shouldBe "pwd"
        LoginMethod.fromAmr("oidc") shouldBe LoginMethod.OIDC
        LoginMethod.fromAmr(null) shouldBe null
    }

    @Test
    fun `an admin user gets no scope claim either - is_admin is read from the live row (D-R1)`() {
        val claims = service.validate(service.issue(user(isAdmin = true)))

        // The super-admin answer moved OFF the token deliberately: `JwtAuthenticationFilter`
        // reads `users.is_admin` from the liveness cache on every request, so a revoked super
        // admin loses it within one TTL instead of at the token's 8h expiry.
        claims["scopes"].shouldBeNull()
    }

    @Test
    fun `alg none tokens are rejected (algorithm confusion guard)`() {
        val enc = Base64.getUrlEncoder().withoutPadding()
        val header = enc.encodeToString("""{"alg":"none"}""".toByteArray())
        val payload = enc.encodeToString("""{"sub":"${UUID.randomUUID()}","iss":"datapipelines"}""".toByteArray())
        val unsecured = "$header.$payload."

        shouldThrow<SessionInvalidException> { service.validate(unsecured) }
    }

    @Test
    fun `a tampered payload fails signature validation`() {
        val token = service.issue(user())
        val parts = token.split(".")
        // Flip a character in the payload segment — signature no longer matches.
        val mangledPayload = parts[1].dropLast(1) + if (parts[1].last() == 'A') 'B' else 'A'
        val tampered = "${parts[0]}.$mangledPayload.${parts[2]}"

        shouldThrow<SessionInvalidException> { service.validate(tampered) }
    }

    @Test
    fun `an expired token maps to session_expired, not session_invalid`() {
        val past = Instant.now().minusSeconds(3600).epochSecond
        val expired =
            SessionTokenCrafter.hs256(
                secretBytes,
                "sub" to UUID.randomUUID().toString(),
                "email" to "a@b.com",
                "name" to "A",
                "scopes" to listOf("read"),
                "iss" to "datapipelines",
                "iat" to past - 60,
                "exp" to past,
            )

        shouldThrow<SessionExpiredException> { service.validate(expired) }
    }

    @Test
    fun `a signed token with no exp is refused as invalid - expiry is never optional (the 262 security pass)`() {
        // The earlier issuer's parser did not require `exp`; `issue` always sets it, so a token without
        // it is not ours. Without this check an open SSE stream would never be expiry-judged for it.
        val noExp =
            SessionTokenCrafter.hs256(
                secretBytes,
                "sub" to UUID.randomUUID().toString(),
                "email" to "a@b.com",
                "name" to "A",
                "iss" to "datapipelines",
                "iat" to Instant.now().minusSeconds(60).epochSecond,
            )

        shouldThrow<SessionInvalidException> { service.validate(noExp) }.message shouldBe "Session token has no expiry"
    }

    @Test
    fun `a secret shorter than 32 bytes fails fast at construction`() {
        val shortSecret = Base64.getEncoder().encodeToString(ByteArray(16))
        shouldThrow<IllegalArgumentException> { JwtService(JwtProperties(shortSecret), AuthProperties()) }
    }

    @Test
    fun `a secret that is not valid base64 fails fast - never a silent raw-UTF8 fallback`() {
        // 40 ASCII characters: long enough to pass a naive byte-count check, and exactly
        // the passphrase an operator would paste in. AUTH-SEC-12 requires this to fail.
        val passphrase = "this-is-a-long-passphrase-not-base64!!!!"

        val failure = shouldThrow<IllegalArgumentException> { JwtService(JwtProperties(passphrase), AuthProperties()) }

        failure.message.orEmpty() shouldContain "base64"
    }

    @Test
    fun `a derived subkey is deterministic, label-bound and not the signing secret`() {
        val forCookie = service.deriveSubkey("dp_oauth2_authz")
        val forCookieAgain = service.deriveSubkey("dp_oauth2_authz")
        val forSomethingElse = service.deriveSubkey("other-purpose")

        forCookie.toList() shouldBe forCookieAgain.toList()
        (forCookie.contentEquals(forSomethingElse)) shouldBe false
        (forCookie.contentEquals(secretBytes)) shouldBe false
        forCookie.size shouldBe 32
    }

    // ------------------------------------------------- #834: sessions across the provider move

    @Test
    fun `the crafter rebuilds every pre-upgrade session byte for byte - it is a faithful stand-in for the old issuer`() {
        PreUpgradeSessions.all.forEach { fixture ->
            withClue(fixture.name) {
                SessionTokenCrafter.hs256(fixture.key, *fixture.members.toTypedArray()) shouldBe fixture.token
            }
        }
    }

    @Test
    fun `sessions the pre-upgrade issuer signed validate after the move, every claim with its JSON type`() {
        PreUpgradeSessions.all.forEach { fixture ->
            withClue(fixture.name) {
                val claims = serviceAt(fixture.key, fixture.issuedAtMillis + 60_000).validate(fixture.token)
                fixture.members.forEach { (name, value) -> claims[name] shouldBe value }
                claims.subject shouldBe PreUpgradeSessions.USER_ID
                claims.expiration shouldBe Date(fixture.expiresAtSeconds * 1000)
                claims["scopes"].shouldBeNull()
            }
        }
    }

    @Test
    fun `a pre-upgrade session is valid at its exp to the millisecond and expired one millisecond later`() {
        PreUpgradeSessions.all.forEach { fixture ->
            withClue(fixture.name) {
                val exp = fixture.expiresAtSeconds * 1000
                serviceAt(fixture.key, exp).validate(fixture.token)[JwtService.AMR_CLAIM] shouldBe fixture.member("amr")
                shouldThrow<SessionExpiredException> { serviceAt(fixture.key, exp + 1).validate(fixture.token) }
            }
        }
    }

    @Test
    fun `a pre-upgrade session is refused under any other key - 32 and 64 byte keys are never interchangeable`() {
        val k32 = PreUpgradeSessions.all.first { it.key === PreUpgradeSessions.KEY_32 }
        val k64 = PreUpgradeSessions.all.first { it.key === PreUpgradeSessions.KEY_64 }

        shouldThrow<SessionInvalidException> { serviceAt(PreUpgradeSessions.KEY_64, k32.issuedAtMillis).validate(k32.token) }
        shouldThrow<SessionInvalidException> { serviceAt(PreUpgradeSessions.KEY_32, k64.issuedAtMillis).validate(k64.token) }
    }

    @Test
    fun `the new issuer writes the pre-upgrade wire contract - header alg HS256 alone, the same members and JSON types`() {
        PreUpgradeSessions.all.forEach { fixture ->
            withClue(fixture.name) {
                // Same inputs and the same instant (milliseconds inside the second the old issuer read).
                val issued = serviceAt(fixture.key, fixture.issuedAtMillis + 500).reissue(fixture)
                val (header, payload) = issued.split(".").let { decode(it[0]) to decode(it[1]) }

                header shouldBe mapOf("alg" to "HS256")
                payload shouldBe decode(fixture.token.split(".")[1])
                // Independent HMAC over the issued signing input under the same key: HS256, never key-length chosen.
                issued.substringAfterLast('.') shouldBe SessionTokenCrafter.mac(fixture.key, issued.substringBeforeLast('.'))
            }
        }
    }

    @Test
    fun `the time claims keep second precision - a millisecond clock is truncated, never rounded`() {
        val fixture = PreUpgradeSessions.all.first()
        val issued = serviceAt(fixture.key, fixture.issuedAtMillis + 999).reissue(fixture)

        val payload = decode(issued.split(".")[1])
        payload["iat"] shouldBe fixture.issuedAtSeconds.toInt()
        payload["exp"] shouldBe (fixture.issuedAtSeconds + 8 * 3600).toInt()
    }

    /**
     * The verdict of the pre-upgrade verifier on each crafted token, measured 2026-12-24 by the isolated
     * harness described at [PreUpgradeSessions] (the matrix's old column, private evidence of #834), kept
     * here as the outcome the new verifier must give. Two rows are deliberate tightenings, each named.
     */
    @Test
    fun `crafted tokens get the pre-upgrade verdict, and the two tightenings refuse what was never ours`() {
        val now = Instant.now().epochSecond
        val k = secretBytes
        val good =
            arrayOf<Pair<String, Any>>(
                "sub" to PreUpgradeSessions.USER_ID,
                "email" to "a@b.example",
                "name" to "A",
                "amr" to "pwd",
                "iss" to "datapipelines",
                "iat" to now - 60,
            )
        val live = arrayOf<Pair<String, Any>>(*good, "exp" to now + 3600)

        fun replacing(vararg replace: Pair<String, Any?>): Array<Pair<String, Any>> {
            val names = replace.map { it.first }.toSet()
            return (live.filter { it.first !in names } + replace.mapNotNull { (n, v) -> v?.let { n to it } }).toTypedArray()
        }
        val cases =
            listOf(
                Verdict("control", SessionTokenCrafter.hs256(k, *live), VALID),
                Verdict("typ JWT", SessionTokenCrafter.signed(k, """{"alg":"HS256","typ":"JWT"}""", *live), VALID),
                Verdict("typ jwt", SessionTokenCrafter.signed(k, """{"alg":"HS256","typ":"jwt"}""", *live), VALID),
                // Tightening: the old verifier ignored `typ`; a session token is never another type.
                Verdict("typ other", SessionTokenCrafter.signed(k, """{"alg":"HS256","typ":"at+jwt"}""", *live), INVALID),
                Verdict("expired", SessionTokenCrafter.hs256(k, *replacing("exp" to now - 3600)), EXPIRED),
                Verdict("expired 1s", SessionTokenCrafter.hs256(k, *replacing("exp" to now - 1)), EXPIRED),
                Verdict("expired, wrong iss", SessionTokenCrafter.hs256(k, *replacing("exp" to now - 3600, "iss" to "other")), EXPIRED),
                Verdict("no exp", SessionTokenCrafter.hs256(k, *good), INVALID),
                Verdict("wrong iss", SessionTokenCrafter.hs256(k, *replacing("iss" to "other")), INVALID),
                Verdict("no iss", SessionTokenCrafter.hs256(k, *replacing("iss" to null)), INVALID),
                Verdict("wrong key", SessionTokenCrafter.hs256(ByteArray(32) { (it + 99).toByte() }, *live), INVALID),
                Verdict("HS384", SessionTokenCrafter.signed(k, """{"alg":"HS384"}""", *live, mac = "HmacSHA384"), INVALID),
                Verdict("HS512", SessionTokenCrafter.signed(k, """{"alg":"HS512"}""", *live, mac = "HmacSHA512"), INVALID),
                Verdict("nbf future", SessionTokenCrafter.hs256(k, *replacing("nbf" to now + 600)), INVALID),
                Verdict("nbf past", SessionTokenCrafter.hs256(k, *replacing("nbf" to now - 600)), VALID),
                Verdict("iat future", SessionTokenCrafter.hs256(k, *replacing("iat" to now + 600)), VALID),
                // Tightening: the old verifier read a numeric string as `exp`; NumericDate is a JSON number.
                Verdict("exp string", SessionTokenCrafter.hs256(k, *replacing("exp" to (now + 3600).toString())), INVALID),
                Verdict("sub number", SessionTokenCrafter.hs256(k, *replacing("sub" to 42)), INVALID),
                Verdict("iss number", SessionTokenCrafter.hs256(k, *replacing("iss" to 7)), INVALID),
                Verdict("payload array", SessionTokenCrafter.raw(k, """{"alg":"HS256"}""", "[1,2]"), INVALID),
                Verdict("payload text", SessionTokenCrafter.raw(k, """{"alg":"HS256"}""", "not json"), INVALID),
                Verdict("header text", SessionTokenCrafter.signed(k, "nope", *live), INVALID),
                Verdict("zip", SessionTokenCrafter.signed(k, """{"alg":"HS256","zip":"DEF"}""", *live), INVALID),
                Verdict("crit", SessionTokenCrafter.signed(k, """{"alg":"HS256","crit":["x-dp"],"x-dp":1}""", *live), INVALID),
                Verdict("b64 false", SessionTokenCrafter.signed(k, """{"alg":"HS256","b64":false,"crit":["b64"]}""", *live), INVALID),
                Verdict("alg none", SessionTokenCrafter.unsigned("""{"alg":"none"}""", *live), INVALID),
                Verdict("empty signature", SessionTokenCrafter.unsigned("""{"alg":"HS256"}""", *live), INVALID),
                Verdict("JWE shape", SessionTokenCrafter.encode("""{"alg":"dir","enc":"A256GCM"}""") + "..AAAA.BBBB.CCCC", INVALID),
                Verdict("two parts", SessionTokenCrafter.unsigned("""{"alg":"HS256"}""", *live).removeSuffix("."), INVALID),
                Verdict("blank", " ", INVALID),
                Verdict("no sub", SessionTokenCrafter.hs256(k, *replacing("sub" to null)), VALID),
                Verdict("mfa claim text", SessionTokenCrafter.hs256(k, *replacing("mfa_at" to now.toString(), "mfa_epoch" to 1)), VALID),
                Verdict("aud present", SessionTokenCrafter.hs256(k, *replacing("aud" to "someone")), VALID),
                Verdict("legacy scopes", SessionTokenCrafter.hs256(k, *replacing("scopes" to listOf("author"))), VALID),
            )
        cases.forEach { case -> withClue(case.name) { outcome(service, case.token) shouldBe case.expected } }
        val long = JwtService(JwtProperties(Base64.getEncoder().encodeToString(PreUpgradeSessions.KEY_64)), AuthProperties())
        val k64 = PreUpgradeSessions.KEY_64
        outcome(long, SessionTokenCrafter.hs256(k64, *live)) shouldBe VALID
        outcome(long, SessionTokenCrafter.signed(k64, """{"alg":"HS512"}""", *live, mac = "HmacSHA512")) shouldBe INVALID
        shouldThrow<SessionInvalidException> {
            long.validate(SessionTokenCrafter.signed(k64, """{"alg":"HS512"}""", *live, mac = "HmacSHA512"))
        }.message shouldBe "Unexpected JWT algorithm: HS512"
    }

    /**
     * #834 r4: exactly HS512 keeps its named refusal (the 64-byte key case above). Every other algorithm, the matrix's
     * HS384 row and RS256 included, is refused with the fixed reason, never with the header's own text.
     */
    @Test
    fun `an algorithm other than HS256 and HS512 is refused with the fixed reason`() {
        val live = UntrustedSessionHeaders.liveMembers()
        assertSoftly {
            shouldThrow<SessionInvalidException> {
                service.validate(SessionTokenCrafter.signed(secretBytes, """{"alg":"HS384"}""", *live, mac = "HmacSHA384"))
            }.message shouldBe UntrustedSessionHeaders.SESSION_INVALID
            shouldThrow<SessionInvalidException> {
                service.validate(SessionTokenCrafter.signed(secretBytes, """{"alg":"RS256"}""", *live))
            }.message shouldBe UntrustedSessionHeaders.SESSION_INVALID
        }
    }

    /**
     * #834 r4 (834-r3.2): a header value the caller wrote never reaches the refusal reason, which `AuthErrorWriter` returns
     * as `error.message` on the 401. Each input is its own case, so one leak cannot hide another; the parser control
     * proves Nimbus hands the supplied value to the header check, so a parse failure cannot pass for the fix.
     */
    @Test
    fun `a token-supplied algorithm in markup never reaches the refusal reason`() {
        refusedWithoutEcho(UntrustedSessionHeaders.algHeader(UntrustedSessionHeaders.ALG_MARKUP), UntrustedSessionHeaders.ALG_MARKUP)
    }

    @Test
    fun `a token-supplied algorithm sentinel never reaches the refusal reason`() {
        refusedWithoutEcho(UntrustedSessionHeaders.algHeader(UntrustedSessionHeaders.ALG_SENTINEL), UntrustedSessionHeaders.ALG_SENTINEL)
    }

    @Test
    fun `a token-supplied type in text never reaches the refusal reason`() {
        refusedWithoutEcho(UntrustedSessionHeaders.typHeader(UntrustedSessionHeaders.TYP_TEXT), UntrustedSessionHeaders.TYP_TEXT)
    }

    @Test
    fun `a token-supplied type sentinel never reaches the refusal reason`() {
        refusedWithoutEcho(UntrustedSessionHeaders.typHeader(UntrustedSessionHeaders.TYP_SENTINEL), UntrustedSessionHeaders.TYP_SENTINEL)
    }

    private fun refusedWithoutEcho(
        header: String,
        marker: String,
    ) {
        val members = UntrustedSessionHeaders.liveMembers()
        withClue("positive control: the same claims under the plain HS256 header validate") {
            service.validate(SessionTokenCrafter.hs256(secretBytes, *members)).subject shouldBe PreUpgradeSessions.USER_ID
        }
        val token = SessionTokenCrafter.signed(secretBytes, header, *members)
        val parsed = SignedJWT.parse(token).header
        withClue("parser control: Nimbus passes the supplied value to the header check") {
            listOfNotNull(parsed.algorithm.name, parsed.type?.type) shouldContain marker
        }
        val message = shouldThrow<SessionInvalidException> { service.validate(token) }.message
        assertSoftly {
            message shouldBe UntrustedSessionHeaders.SESSION_INVALID
            message.orEmpty() shouldNotContain marker
        }
    }

    private data class Verdict(
        val name: String,
        val token: String,
        val expected: String,
    )

    private fun outcome(
        verifier: JwtService,
        token: String,
    ): String =
        when (val failure = runCatching { verifier.validate(token) }.exceptionOrNull()) {
            null -> VALID
            is SessionExpiredException -> EXPIRED
            is SessionInvalidException -> INVALID
            else -> throw failure
        }

    private fun JwtService.reissue(fixture: PreUpgradeSessions.Fixture): String {
        val t = Instant.ofEpochSecond(0)
        val user =
            User(
                UUID.fromString(PreUpgradeSessions.USER_ID),
                "alice@company.example",
                "Alice Example",
                null,
                "keycloak",
                "sub-1",
                isActive = true,
                isAdmin = false,
                createdAt = t,
                updatedAt = t,
            )
        val oidc = fixture.member("amr") == "oidc"
        return issue(
            user = user,
            activeWorkspace = fixture.member("active_workspace") as String?,
            loginMethod = if (oidc) LoginMethod.OIDC else LoginMethod.PWD,
            mfaAtEpochSeconds = fixture.member("mfa_at") as Long?,
            mfaEpoch = (fixture.member("mfa_epoch") as Long?)?.toInt(),
            primaryAtEpochSeconds = fixture.member("primary_at") as Long?,
            providerId = (fixture.member("provider_id") as String?)?.let(UUID::fromString),
            providerRevision = fixture.member("provider_rev") as Long?,
        )
    }

    private fun decode(segment: String): Map<*, *> = mapper.readValue(Base64.getUrlDecoder().decode(segment), Map::class.java)

    private companion object {
        const val VALID = "valid"
        const val EXPIRED = "expired"
        const val INVALID = "invalid"
    }
}

/**
 * #834 r4 (834-r3.2): session headers carrying caller-written text, each paired with the marker that must never reach a
 * refusal message. Two are the reviewer's own examples; two are plain alphanumeric sentinels, so a message that only
 * escaped the markup could not pass. `JwtServiceTest` and `AuthHttpBoundaryTest` send these identical headers, signed
 * under their own live key with HS256, so only the header differs from a valid session.
 */
internal object UntrustedSessionHeaders {
    const val ALG_MARKUP = "<img src=x>"
    const val ALG_SENTINEL = "zq834algSentinel7"
    const val TYP_TEXT = "attacker text"
    const val TYP_SENTINEL = "zq834typSentinel7"

    /** The fixed reason every refusal of these headers carries. */
    const val SESSION_INVALID = "Session JWT malformed or signature invalid"

    private val mapper = ObjectMapper()

    fun algHeader(alg: String): String = """{"alg":${mapper.writeValueAsString(alg)}}"""

    fun typHeader(typ: String): String = """{"alg":"HS256","typ":${mapper.writeValueAsString(typ)}}"""

    /** Each header with its marker, in the order the four `JwtServiceTest` cases send them. */
    val cases: List<Pair<String, String>> =
        listOf(
            algHeader(ALG_MARKUP) to ALG_MARKUP,
            algHeader(ALG_SENTINEL) to ALG_SENTINEL,
            typHeader(TYP_TEXT) to TYP_TEXT,
            typHeader(TYP_SENTINEL) to TYP_SENTINEL,
        )

    /** A live session's claims, valid for the next ten minutes, followed by [extra] (the MFA claims a wire test needs). */
    fun liveMembers(
        subject: String = PreUpgradeSessions.USER_ID,
        email: String = "a@b.example",
        name: String = "A",
        vararg extra: Pair<String, Any>,
    ): Array<Pair<String, Any>> {
        val now = Instant.now().epochSecond
        return arrayOf(
            "sub" to subject,
            "email" to email,
            "name" to name,
            *extra,
            "amr" to "pwd",
            "iss" to "datapipelines",
            "iat" to now - 60,
            "exp" to now + 600,
        )
    }
}

/**
 * Compact HS256-family tokens built from literal JSON with the JDK's own HMAC (#834): an issuer that shares no
 * code with [JwtService] or its JOSE library. [hs256] writes the members in the order given, with the old issuer's
 * header `{"alg":"HS256"}` and no whitespace, which is the exact byte layout the pre-upgrade issuer produced
 * (`JwtServiceTest` proves it against every [PreUpgradeSessions] fixture), so a test can mint a pre-upgrade session
 * at any instant without the old library on the classpath.
 */
internal object SessionTokenCrafter {
    private val mapper = ObjectMapper()
    private val encoder = Base64.getUrlEncoder().withoutPadding()

    fun encode(text: String): String = encoder.encodeToString(text.toByteArray(Charsets.UTF_8))

    fun json(vararg members: Pair<String, Any>): String =
        members.joinToString(",", "{", "}") { (name, value) -> mapper.writeValueAsString(name) + ":" + mapper.writeValueAsString(value) }

    fun mac(
        key: ByteArray,
        signingInput: String,
        algorithm: String = "HmacSHA256",
    ): String =
        Mac.getInstance(algorithm).run {
            init(SecretKeySpec(key, algorithm))
            encoder.encodeToString(doFinal(signingInput.toByteArray(Charsets.US_ASCII)))
        }

    fun raw(
        key: ByteArray,
        header: String,
        payload: String,
        mac: String = "HmacSHA256",
    ): String {
        val signingInput = encode(header) + "." + encode(payload)
        return signingInput + "." + mac(key, signingInput, mac)
    }

    fun signed(
        key: ByteArray,
        header: String,
        vararg members: Pair<String, Any>,
        mac: String = "HmacSHA256",
    ): String = raw(key, header, json(*members), mac)

    fun hs256(
        key: ByteArray,
        vararg members: Pair<String, Any>,
    ): String = signed(key, """{"alg":"HS256"}""", *members)

    fun unsigned(
        header: String,
        vararg members: Pair<String, Any>,
    ): String = encode(header) + "." + encode(json(*members)) + "."

    /** A session in the pre-upgrade issuer's layout (`JwtService.issue`'s member order before #834), signed now. */
    @Suppress("LongParameterList")
    fun preUpgradeSession(
        key: ByteArray,
        user: User,
        mfaEpoch: Int,
        nowEpochSeconds: Long = Instant.now().epochSecond,
        ttlSeconds: Long = 8 * 3600L,
        activeWorkspace: String? = null,
        amr: String = LoginMethod.PWD.amr,
    ): String =
        hs256(
            key,
            *listOfNotNull(
                "sub" to user.id.toString(),
                "email" to user.email,
                "name" to user.displayName,
                activeWorkspace?.let { "active_workspace" to it },
                "mfa_at" to nowEpochSeconds,
                "mfa_epoch" to mfaEpoch,
                "primary_at" to nowEpochSeconds,
                "amr" to amr,
                "iss" to "datapipelines",
                "iat" to nowEpochSeconds,
                "exp" to nowEpochSeconds + ttlSeconds,
            ).toTypedArray(),
        )
}

/**
 * Sessions the PRE-UPGRADE issuer signed (#834), the old side of the provider move's compatibility proof.
 *
 * Provenance: minted at 2026-12-24T02:11:27Z (wall clock 1798078287625 ms) by the dispatch pin's own
 * `co.datapipelines.auth.JwtService` on its previous JOSE library, loaded from the packaged `datapipelines-app.jar` the gate built at
 * 0f467771871a24882f31198b15a84d5b1f643794, through an isolated harness outside this build (#834's private evidence holds
 * the harness, the jar's SHA-256 and the raw output). That library is on no classpath of this build. Keys are synthetic: 32
 * bytes 1..32 and 64 bytes 41..104, never a deployment secret. Each is stored as its payload members and signature,
 * so the tree holds no literal token; [Fixture.token] re-encodes the members exactly as the old issuer wrote them.
 *
 * Time boundaries: each session is valid from its `iat` to its `exp` (`iat` + 8 h, the default TTL); tests read them
 * under a pinned clock.
 */
internal object PreUpgradeSessions {
    const val USER_ID = "11111111-2222-4333-8444-555555555555"
    val KEY_32 = ByteArray(32) { (it + 1).toByte() }
    val KEY_64 = ByteArray(64) { (it + 41).toByte() }

    class Fixture(
        val name: String,
        val key: ByteArray,
        val members: List<Pair<String, Any>>,
        signature: String,
    ) {
        val token: String =
            SessionTokenCrafter.encode("""{"alg":"HS256"}""") + "." +
                SessionTokenCrafter.encode(SessionTokenCrafter.json(*members.toTypedArray())) + "." + signature

        fun member(name: String): Any? = members.firstOrNull { it.first == name }?.second

        val issuedAtSeconds: Long get() = member("iat") as Long
        val issuedAtMillis: Long get() = issuedAtSeconds * 1000
        val expiresAtSeconds: Long get() = member("exp") as Long
    }

    val all: List<Fixture> =
        listOf(
            Fixture(
                name = "k32.pwd",
                key = KEY_32,
                members =
                    listOf(
                        "sub" to "11111111-2222-4333-8444-555555555555",
                        "email" to "alice@company.example",
                        "name" to "Alice Example",
                        "active_workspace" to "acme",
                        "mfa_at" to 1798078287L,
                        "mfa_epoch" to 3L,
                        "primary_at" to 1798078287L,
                        "amr" to "pwd",
                        "iss" to "datapipelines",
                        "iat" to 1798078287L,
                        "exp" to 1798107087L,
                    ),
                signature = "gF6lFDnn9XVJWSB6ZfLHbF8RSrAC_AYqQb7e4tlQJmQ",
            ),
            Fixture(
                name = "k32.oidc",
                key = KEY_32,
                members =
                    listOf(
                        "sub" to "11111111-2222-4333-8444-555555555555",
                        "email" to "alice@company.example",
                        "name" to "Alice Example",
                        "active_workspace" to "acme",
                        "mfa_at" to 1798078287L,
                        "mfa_epoch" to 3L,
                        "primary_at" to 1798078287L,
                        "provider_id" to "99999999-8888-4777-8666-555555555555",
                        "provider_rev" to 7L,
                        "amr" to "oidc",
                        "iss" to "datapipelines",
                        "iat" to 1798078288L,
                        "exp" to 1798107088L,
                    ),
                signature = "WTIPd1OwLK5_6Za--yi73Zqds9IxnfgdHfmi6iVVeZs",
            ),
            Fixture(
                name = "k32.bare",
                key = KEY_32,
                members =
                    listOf(
                        "sub" to "11111111-2222-4333-8444-555555555555",
                        "email" to "alice@company.example",
                        "name" to "Alice Example",
                        "amr" to "pwd",
                        "iss" to "datapipelines",
                        "iat" to 1798078288L,
                        "exp" to 1798107088L,
                    ),
                signature = "hsLXQNS4WStFeAG6pdcNsegllGO06uKaOwptARbskuA",
            ),
            Fixture(
                name = "k64.pwd",
                key = KEY_64,
                members =
                    listOf(
                        "sub" to "11111111-2222-4333-8444-555555555555",
                        "email" to "alice@company.example",
                        "name" to "Alice Example",
                        "active_workspace" to "acme",
                        "mfa_at" to 1798078287L,
                        "mfa_epoch" to 3L,
                        "primary_at" to 1798078287L,
                        "amr" to "pwd",
                        "iss" to "datapipelines",
                        "iat" to 1798078288L,
                        "exp" to 1798107088L,
                    ),
                signature = "mCs1S2zY1rHNaur_nSABSW6_DacaoJPA3YBczAylws4",
            ),
            Fixture(
                name = "k64.oidc",
                key = KEY_64,
                members =
                    listOf(
                        "sub" to "11111111-2222-4333-8444-555555555555",
                        "email" to "alice@company.example",
                        "name" to "Alice Example",
                        "active_workspace" to "acme",
                        "mfa_at" to 1798078287L,
                        "mfa_epoch" to 3L,
                        "primary_at" to 1798078287L,
                        "provider_id" to "99999999-8888-4777-8666-555555555555",
                        "provider_rev" to 7L,
                        "amr" to "oidc",
                        "iss" to "datapipelines",
                        "iat" to 1798078288L,
                        "exp" to 1798107088L,
                    ),
                signature = "Li5fOX-CB_MWHegHu01v-jCBZXV0SUO9IHXV9abv7Yw",
            ),
            Fixture(
                name = "k64.bare",
                key = KEY_64,
                members =
                    listOf(
                        "sub" to "11111111-2222-4333-8444-555555555555",
                        "email" to "alice@company.example",
                        "name" to "Alice Example",
                        "amr" to "pwd",
                        "iss" to "datapipelines",
                        "iat" to 1798078288L,
                        "exp" to 1798107088L,
                    ),
                signature = "570Y6c3iUjK4DZtftfbPQr2ThhyGYSzdSt9NotqFjsI",
            ),
        )
}

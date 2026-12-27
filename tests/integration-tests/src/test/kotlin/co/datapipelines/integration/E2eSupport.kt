package co.datapipelines.integration

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import de.mkammerer.argon2.Argon2Factory
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.specification.RequestSpecification
import org.springframework.jdbc.core.JdbcTemplate
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.sql.DriverManager
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The E2E suites' shared auth-seeding vocabulary (020 F8, extracted at the fourth near-verbatim
 * copy): the `dpk_<id>.<secret>` API-key shape, its Argon2id hash with auth's exact parameters,
 * and the SSE event parser.
 *
 * ## What is deliberately NOT here (the NOT-list)
 *
 * - **The SQL seeding blocks stay per-suite.** Their variation is fixture identity, not
 *   boilerplate: fixed user vs per-key owner, fixed workspace vs per-key workspace, and
 *   `ON CONFLICT DO NOTHING` present in some suites only. Forcing them through one
 *   parameterized INSERT would trade seven readable blocks for one four-knob helper.
 * - **The containers are NOT here either — they live in [SharedE2e].** Since round 060 the
 *   Postgres and Redis every suite boots against are one per test JVM (data isolation via
 *   suite-unique seeds and [E2eClean]), and since round 141 so is the lake suites' MinIO
 *   (one bucket per suite); only suites whose SUBJECT is a separate instance — a private
 *   Redis whose pub/sub is killed or counted, Keycloak and GreenMail, the two-deployment
 *   promotion pair, the fresh-deployment walkthrough, the compose stack's exact engines —
 *   still declare a per-class `@Container`.
 */
object E2eAuth {
    private const val BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    private val random = SecureRandom()

    // Argon2id with auth's exact parameters (SecretHasher.kt: 2 / 19 456 / 1) — one shared
    // copy instead of one per suite. The char[] wipe mirrors auth's AUTH-SEC-13 handling.
    private val argon2 = Argon2Factory.create(Argon2Factory.Argon2Types.ARGON2id)

    /** A generated `dpk_<id>.<secret>` key and its stored Argon2id hash (auth.md §7.1/§7.2). */
    class SeededKey(
        val name: String,
        val id: String,
        val plaintext: String,
        val hash: String,
        /** The owning user for per-user key suites; null where the suite inserts a single fixed user. */
        val ownerId: String? = null,
    )

    /**
     * Generates a key pair in the exact wire shape auth issues: `dpk_` + 12 BASE32 chars,
     * secret `.` + 48 BASE32 chars. Suites seeding per-user keys pass [ownerId]; the key row
     * itself is inserted by each suite's own SQL (see the class NOT-list).
     */
    fun generateKey(
        name: String,
        ownerId: String? = null,
    ): SeededKey {
        val id = "dpk_" + (1..12).map { BASE32[random.nextInt(BASE32.length)] }.joinToString("")
        val plaintext = id + "." + (1..48).map { BASE32[random.nextInt(BASE32.length)] }.joinToString("")
        return SeededKey(name = name, id = id, plaintext = plaintext, hash = argon2Hash(plaintext), ownerId = ownerId)
    }

    /** Argon2id, auth's parameters (2 / 19 456 / 1), char[] wiped after hashing. */
    fun argon2Hash(raw: String): String {
        val chars = raw.toCharArray()
        return try {
            argon2.hash(2, 19_456, 1, chars)
        } finally {
            argon2.wipeArray(chars)
        }
    }
}

/**
 * A signed SESSION for a seeded person — how an E2E suite drives REST and the UI since #215 B2
 * (owner ruling 2026-09-24, "MCP key should be only MCP"): the MCP (`user`) key reaches `/mcp` and
 * nothing else, so a suite that walks the `/api/v1` routes or a page walks it the way a person does — a
 * `dp_session` JWT signed with the suite's own per-run secret, plus the CSRF double-submit every
 * cookie-authenticated state change needs (auth.md §8.4). An agent's path stays `/mcp` with a key.
 *
 * Extracted here, like [E2eAuth], because it is the same vocabulary in every suite: the claim
 * shape [co.datapipelines.auth.JwtService] validates (HS256, issuer `datapipelines`, the Base64
 * secret decoded to the HMAC key) and the three cookie/header names. A suite registers
 * [newSecret]'s value as `datapipelines.jwt.secret` and signs with the same value.
 */
object E2eSession {
    const val COOKIE = "dp_session"
    const val CSRF_COOKIE = "dp_csrf"
    const val CSRF_HEADER = "DP-CSRF-Token"

    /** The double-submit value: any token works as long as the cookie and the header carry the same one. */
    const val CSRF_TOKEN = "e2e-session-csrf"

    private const val SECRET_BYTES = 32
    private const val TOKEN_TTL_SECONDS = 3600L
    private const val OPEN_SIGN_IN =
        "INSERT INTO public.oauth_system_ceremonies " +
            "(id, member_id, origin, login_method, factor_epoch, revocation_epoch, created_at, expires_at) " +
            "SELECT ?, u.id, 'https://e2e.example', ?, ?, ?, ?, ? FROM public.users u WHERE u.id = ?"
    private val random = SecureRandom()
    private val defaultSealedPlaceholder = ByteArray(32).also { it[0] = 1 }

    private data class MetadataTarget(
        val jdbcUrl: String,
        val username: String,
        val password: String,
    )

    private val metadataTargets = CopyOnWriteArraySet<MetadataTarget>()

    /** Every database a suite enrolled a person in: the ones a session it signs can be presented to. */
    private val signInTargets = CopyOnWriteArraySet<MetadataTarget>()

    /**
     * Records a database whose application the suite presents sessions to, so [jwt] records their sign-ins there too, without
     * seeding any authenticator in it (#1239 round 3: a session without MFA names a record of its own kind).
     */
    fun registerSignInDb(
        jdbcUrl: String,
        username: String,
        password: String,
    ) {
        signInTargets += MetadataTarget(jdbcUrl, username, password)
    }

    /** Records a metadata DB booted by a test context so [jwt] can ensure an active MFA row for seeded humans. */
    fun registerMetadataDb(
        jdbcUrl: String,
        username: String,
        password: String,
    ) {
        metadataTargets += MetadataTarget(jdbcUrl, username, password)
    }

    /** Ensures an ACTIVE `public.member_authenticators` row exists for human [userId] without overwriting existing state. */
    fun seedAuthenticator(
        jdbcUrl: String,
        username: String,
        password: String,
        userId: String,
        epoch: Int = 1,
        secretSealed: ByteArray = defaultSealedPlaceholder,
        keyVersion: Int = 1,
        lastAcceptedStep: Long = 0L,
    ) {
        val memberId = runCatching { UUID.fromString(userId) }.getOrNull() ?: return
        signInTargets += MetadataTarget(jdbcUrl, username, password)
        runCatching {
            DriverManager.getConnection(jdbcUrl, username, password).use { connection ->
                connection
                    .prepareStatement(
                        """
                        INSERT INTO public.member_authenticators (
                            member_id, status, secret_sealed, encryption_key_version, epoch, last_accepted_step, enrolled_at
                        )
                        SELECT ?, 'ACTIVE', ?, ?, ?, ?, NOW()
                        FROM public.users
                        WHERE id = ? AND kind = 'human'
                        ON CONFLICT (member_id) DO NOTHING
                        """.trimIndent(),
                    ).use { ps ->
                        ps.setObject(1, memberId)
                        ps.setBytes(2, secretSealed)
                        ps.setInt(3, keyVersion)
                        ps.setInt(4, epoch)
                        ps.setLong(5, lastAcceptedStep)
                        ps.setObject(6, memberId)
                        ps.executeUpdate()
                    }
            }
        }
    }

    /** A per-run JWT signing secret, Base64 of 32 random bytes — no literal secret in any fixture (HIGH-2). */
    fun newSecret(): String = Base64.getEncoder().encodeToString(ByteArray(SECRET_BYTES).also { random.nextBytes(it) })

    /**
     * A session JWT for [userId] with [workspace] as its active workspace, signed with [secret].
     * Stamps MFA assurance claims (`mfa_at`, `mfa_epoch`, `primary_at`) and ensures an active
     * `member_authenticators` row exists for seeded human users when [seedAuthenticator] is true.
     * A provider session ([loginMethod] `oidc`) needs [providerPin], the provider's row id and revision (#1293), and
     * [bindingPin], the row id and revision of the sign-in credential it was made with (#1337).
     * The session names a live server-side sign-in recorded in every known metadata DB (#1239); [recordSignIn] false mints the
     * cookie of a release that recorded none, which every protected route refuses. [signIn] names one the caller recorded itself.
     * [revocationEpoch] with [includeMfaClaims] false is a session that verified no authenticator (#1417); its record holds that
     * revocation epoch and no factor epoch, as a sign-in without an authenticator step leaves it (#1239 round 3). With neither,
     * the cookie names no record unless [recordSignIn] asks for one.
     */
    fun jwt(
        secret: String,
        userId: String,
        email: String,
        workspace: String? = "default",
        mfaAt: Long? = null,
        mfaEpoch: Int = 1,
        primaryAt: Long? = null,
        includeMfaClaims: Boolean = true,
        seedAuthenticator: Boolean = true,
        loginMethod: String? = null,
        providerPin: Pair<String, Long>? = null,
        bindingPin: Pair<String, Long>? = null,
        recordSignIn: Boolean? = null,
        signIn: UUID? = null,
        revocationEpoch: Int? = null,
        expiresAt: Instant = Instant.now().plusSeconds(TOKEN_TTL_SECONDS),
    ): String {
        val now = Instant.now()
        val effectiveMfaAt = mfaAt ?: now.epochSecond
        val effectivePrimaryAt = primaryAt ?: effectiveMfaAt
        if (seedAuthenticator && includeMfaClaims) {
            seedInKnownMetadataDbs(userId, mfaEpoch)
        }
        val recorded =
            signIn ?: accountToRecord(includeMfaClaims, mfaEpoch, revocationEpoch, recordSignIn)?.let {
                openSignIn(userId, it, loginMethod, expiresAt)
            }
        val signInClaim = recorded?.let { ""","sign_in":"$it"""" }.orEmpty()
        val header = b64("""{"alg":"HS256","typ":"JWT"}""")
        val active = workspace?.let { ""","active_workspace":"$it"""" }.orEmpty()
        val amr = loginMethod?.let { ""","amr":"$it"""" }.orEmpty()
        val pin = providerPin?.let { (id, revision) -> ""","provider_id":"$id","provider_rev":$revision""" }.orEmpty()
        val binding = bindingPin?.let { (id, revision) -> ""","binding_id":"$id","binding_rev":$revision""" }.orEmpty()
        val mfaClaims = assuranceClaims(includeMfaClaims, effectiveMfaAt, mfaEpoch, effectivePrimaryAt, revocationEpoch)
        val payload =
            b64(
                """{"sub":"$userId","email":"$email","name":"E2E User","iss":"datapipelines",""" +
                    """"iat":${expiresAt.epochSecond - TOKEN_TTL_SECONDS},"exp":${expiresAt.epochSecond}""" +
                    """$active$amr$pin$binding$mfaClaims$signInClaim}""",
            )
        val signature =
            Mac.getInstance("HmacSHA256").run {
                init(SecretKeySpec(Base64.getDecoder().decode(secret), "HmacSHA256"))
                b64(doFinal("$header.$payload".toByteArray(Charsets.UTF_8)))
            }
        return "$header.$payload.$signature"
    }

    /**
     * The account [jwt] records its sign-in with, or null when it records none: a factor epoch with MFA claims, a revocation
     * epoch without them, and nothing for a cookie with neither unless [recordSignIn] asks for one.
     */
    private fun accountToRecord(
        includeMfaClaims: Boolean,
        mfaEpoch: Int,
        revocationEpoch: Int?,
        recordSignIn: Boolean?,
    ): SignInAccount? {
        val unverified = revocationEpoch?.takeUnless { includeMfaClaims }
        val records = recordSignIn ?: (includeMfaClaims || unverified != null)
        return if (records) SignInAccount(mfaEpoch, unverified) else null
    }

    /** The assurance claims of [jwt]: MFA at [mfaEpoch], or the [revocationEpoch] of a sign-in without a code, or none. */
    private fun assuranceClaims(
        includeMfaClaims: Boolean,
        mfaAt: Long,
        mfaEpoch: Int,
        primaryAt: Long,
        revocationEpoch: Int?,
    ): String =
        if (includeMfaClaims) {
            ""","mfa_at":$mfaAt,"mfa_epoch":$mfaEpoch,"primary_at":$primaryAt"""
        } else {
            revocationEpoch?.let { ""","revocation_epoch":$it,"primary_at":$primaryAt""" }.orEmpty()
        }

    private fun seedInKnownMetadataDbs(
        userId: String,
        epoch: Int,
    ) {
        if (SharedE2e.isPostgresStarted) {
            seedAuthenticator(
                SharedE2e.postgres.jdbcUrl,
                SharedE2e.postgres.username,
                SharedE2e.postgres.password,
                userId,
                epoch = epoch,
            )
        }
        metadataTargets.forEach { target ->
            seedAuthenticator(target.jdbcUrl, target.username, target.password, userId, epoch = epoch)
        }
    }

    /** Records a live sign-in of [member] at factor epoch [epoch] and returns its id, as a completed sign-in leaves it (#1239). */
    fun openSignIn(
        jdbc: JdbcTemplate,
        member: UUID,
        epoch: Int = 1,
    ): UUID {
        val id = UUID.randomUUID()
        jdbc.update(
            "INSERT INTO public.oauth_system_ceremonies " +
                "(id, member_id, origin, login_method, factor_epoch, created_at, expires_at) " +
                "VALUES (?, ?, 'https://e2e.example', 'pwd', ?, NOW(), NOW() + INTERVAL '8 hours')",
            id,
            member,
            epoch,
        )
        return id
    }

    /**
     * Records one live sign-in of [userId] wherever that person exists and returns its id. A database that is gone or has no
     * such person is skipped, as [seedAuthenticator] does: the session is then refused there, which the caller's test shows.
     */
    private fun openSignIn(
        userId: String,
        account: SignInAccount,
        loginMethod: String?,
        expiresAt: Instant,
    ): UUID {
        val id = UUID.randomUUID()
        val memberId = runCatching { UUID.fromString(userId) }.getOrNull() ?: return id
        val shared =
            if (SharedE2e.isPostgresStarted) {
                setOf(MetadataTarget(SharedE2e.postgres.jdbcUrl, SharedE2e.postgres.username, SharedE2e.postgres.password))
            } else {
                emptySet()
            }
        (shared + metadataTargets + signInTargets).forEach { target ->
            runCatching {
                DriverManager.getConnection(target.jdbcUrl, target.username, target.password).use { connection ->
                    connection.prepareStatement(OPEN_SIGN_IN).use { ps ->
                        ps.setObject(1, id)
                        ps.setString(2, if (loginMethod == "oidc") "oidc" else "pwd")
                        ps.setObject(3, account.factorEpoch, Types.INTEGER)
                        ps.setObject(4, account.revocationEpoch, Types.INTEGER)
                        ps.setTimestamp(5, Timestamp.from(expiresAt.minusSeconds(TOKEN_TTL_SECONDS)))
                        ps.setTimestamp(6, Timestamp.from(expiresAt))
                        ps.setObject(7, memberId)
                        ps.executeUpdate()
                    }
                }
            }
        }
        return id
    }

    /** What a recorded sign-in proved: [revocationEpoch] when set (no authenticator was verified), else [mfaEpoch]. */
    private class SignInAccount(
        mfaEpoch: Int,
        val revocationEpoch: Int?,
    ) {
        val factorEpoch: Int? = mfaEpoch.takeIf { revocationEpoch == null }
    }

    /** The session cookie and the CSRF double-submit on a RestAssured request. */
    fun RequestSpecification.asSession(jwt: String): RequestSpecification =
        cookie(COOKIE, jwt).cookie(CSRF_COOKIE, CSRF_TOKEN).header(CSRF_HEADER, CSRF_TOKEN)

    /** The `Cookie` header value for a hand-built (java.net.http) request; pair it with [CSRF_HEADER] = [CSRF_TOKEN]. */
    fun cookieHeader(jwt: String): String = "$COOKIE=$jwt; $CSRF_COOKIE=$CSRF_TOKEN"

    private fun b64(value: String): String = b64(value.toByteArray(Charsets.UTF_8))

    private fun b64(value: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(value)
}

/**
 * Shared RFC 6238 TOTP and AES-256-GCM seed helpers for integration tests that drive the real
 * `/login` -> `/auth/mfa/{password,enroll,challenge}` ceremony (#1237).
 */
object E2eMfa {
    private const val BASE32_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
    private const val TOTP_PERIOD_SECONDS = 30L
    private const val TOTP_MODULO = 1_000_000
    private const val GCM_NONCE_BYTES = 12
    private const val GCM_TAG_BITS = 128
    private val random = SecureRandom()
    private val lastStepByMember = ConcurrentHashMap<String, Long>()
    private val secretsByEmail = ConcurrentHashMap<String, String>()

    data class MfaOutcome(
        val statusCode: Int,
        val location: String?,
        val cookies: Map<String, String>,
    )

    fun rememberSecret(
        email: String,
        base32Secret: String,
    ) {
        secretsByEmail[email.lowercase()] = base32Secret
    }

    fun secretFor(email: String): String? = secretsByEmail[email.lowercase()]

    fun grantEnrollmentAuthorization(
        jdbcUrl: String,
        username: String,
        password: String,
        email: String,
        minutesValid: Long = 15L,
    ): String {
        val rawBytes = ByteArray(32).also { random.nextBytes(it) }
        val rawToken = Base64.getUrlEncoder().withoutPadding().encodeToString(rawBytes)
        val digest =
            MessageDigest
                .getInstance("SHA-256")
                .digest(rawToken.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        val createdOffsetMinutes = if (minutesValid <= 0L) minutesValid - 15L else 0L
        DriverManager.getConnection(jdbcUrl, username, password).use { connection ->
            connection
                .prepareStatement(
                    """
                    INSERT INTO public.member_mfa_enrollment_authorizations (
                        id, token_digest, member_id, issued_by, issued_via, created_at, expires_at
                    )
                    SELECT ?, ?, id, NULL, 'host_bootstrap',
                           NOW() + (? || ' minutes')::INTERVAL,
                           NOW() + (? || ' minutes')::INTERVAL
                    FROM public.users
                    WHERE email = ?
                    """.trimIndent(),
                ).use { ps ->
                    ps.setObject(1, UUID.randomUUID())
                    ps.setString(2, digest)
                    ps.setLong(3, createdOffsetMinutes)
                    ps.setLong(4, minutesValid)
                    ps.setString(5, email.lowercase())
                    ps.executeUpdate()
                }
        }
        return rawToken
    }

    /**
     * Completes the real pre-session MFA ceremony (`/auth/mfa/password`, `/auth/mfa/enroll`,
     * `/auth/mfa/challenge`) for non-MFA integration fixtures that start via `POST /login` or OIDC.
     */
    @Suppress("LongParameterList")
    fun completePreSessionMfa(
        port: Int,
        email: String,
        statusCode: Int,
        location: String?,
        cookies: Map<String, String>,
        jdbcUrl: String,
        dbUsername: String,
        dbPassword: String,
        forcedCurrentPassword: String? = null,
        forcedNewPassword: String? = null,
    ): MfaOutcome {
        val mergedCookies = cookies.toMutableMap()
        if (statusCode != 302 || location == null) {
            return MfaOutcome(statusCode, location, mergedCookies)
        }
        var current = MfaOutcome(statusCode, location, mergedCookies)
        if (current.location == "/auth/mfa/password" && forcedCurrentPassword != null && forcedNewPassword != null) {
            current = submitForcedPassword(port, mergedCookies, forcedCurrentPassword, forcedNewPassword)
        }
        return when {
            current.statusCode == 302 && current.location == "/auth/mfa/enroll" -> {
                submitEnroll(port, email, mergedCookies, jdbcUrl, dbUsername, dbPassword)
            }

            current.statusCode == 302 && current.location == "/auth/mfa/challenge" -> {
                submitChallenge(port, email, mergedCookies, jdbcUrl, dbUsername, dbPassword)
            }

            else -> {
                current
            }
        }
    }

    private fun submitForcedPassword(
        port: Int,
        cookies: MutableMap<String, String>,
        currentPassword: String,
        newPassword: String,
    ): MfaOutcome {
        val csrf = ensureCsrfCookie(port, "/auth/mfa/password", cookies)
        val resp =
            given()
                .port(port)
                .cookies(cookies)
                .header("Origin", "http://localhost:$port")
                .contentType(ContentType.URLENC)
                .formParam("_csrf", csrf)
                .formParam("currentPassword", currentPassword)
                .formParam("newPassword", newPassword)
                .formParam("confirmPassword", newPassword)
                .redirects()
                .follow(false)
                .`when`()
                .post("/auth/mfa/password")
        cookies.putAll(resp.detailedCookies().asList().associate { it.name to it.value })
        return MfaOutcome(resp.statusCode, resp.header("Location"), cookies)
    }

    private fun submitEnroll(
        port: Int,
        email: String,
        cookies: MutableMap<String, String>,
        jdbcUrl: String,
        dbUsername: String,
        dbPassword: String,
    ): MfaOutcome {
        val rawToken = grantEnrollmentAuthorization(jdbcUrl, dbUsername, dbPassword, email)
        val origin = "http://localhost:$port"
        val csrf = ensureCsrfCookie(port, "/auth/mfa/enroll", cookies)
        val start =
            given()
                .port(port)
                .cookies(cookies)
                .header("Origin", origin)
                .contentType(ContentType.URLENC)
                .formParam("_csrf", csrf)
                .formParam("stage", "start")
                .formParam("enrollmentToken", rawToken)
                .redirects()
                .follow(false)
                .`when`()
                .post("/auth/mfa/enroll")
        check(start.statusCode == 200) { "MFA enroll start failed: ${start.statusCode} ${start.asString().take(200)}" }
        cookies.putAll(start.detailedCookies().asList().associate { it.name to it.value })
        val secret = extractManualSecret(start.asString())
        rememberSecret(email, secret)
        val code = totpCode(secret, nextFixtureStep(email, jdbcUrl, dbUsername, dbPassword))
        val verify =
            given()
                .port(port)
                .cookies(cookies)
                .header("Origin", origin)
                .contentType(ContentType.URLENC)
                .formParam("_csrf", csrf)
                .formParam("stage", "verify")
                .formParam("code", code)
                .redirects()
                .follow(false)
                .`when`()
                .post("/auth/mfa/enroll")
        cookies.putAll(verify.detailedCookies().asList().associate { it.name to it.value })
        return MfaOutcome(verify.statusCode, verify.header("Location"), cookies)
    }

    private fun submitChallenge(
        port: Int,
        email: String,
        cookies: MutableMap<String, String>,
        jdbcUrl: String,
        dbUsername: String,
        dbPassword: String,
    ): MfaOutcome {
        val secret = checkNotNull(secretFor(email)) { "No remembered MFA secret for $email; enroll first or rememberSecret()" }
        val csrf = ensureCsrfCookie(port, "/auth/mfa/challenge", cookies)
        val code = totpCode(secret, nextFixtureStep(email, jdbcUrl, dbUsername, dbPassword))
        val resp =
            given()
                .port(port)
                .cookies(cookies)
                .header("Origin", "http://localhost:$port")
                .contentType(ContentType.URLENC)
                .formParam("_csrf", csrf)
                .formParam("code", code)
                .redirects()
                .follow(false)
                .`when`()
                .post("/auth/mfa/challenge")
        cookies.putAll(resp.detailedCookies().asList().associate { it.name to it.value })
        return MfaOutcome(resp.statusCode, resp.header("Location"), cookies)
    }

    private fun ensureCsrfCookie(
        port: Int,
        path: String,
        cookies: MutableMap<String, String>,
    ): String {
        cookies["dp_csrf"]?.takeIf { it.isNotBlank() }?.let { return it }
        val page =
            given()
                .port(port)
                .cookies(cookies)
                .redirects()
                .follow(false)
                .`when`()
                .get(path)
        cookies.putAll(page.detailedCookies().asList().associate { it.name to it.value })
        return cookies["dp_csrf"]
            ?: Regex("""name="_csrf"\s+value="([^"]+)"""").find(page.asString())?.groupValues?.get(1)
            ?: E2eSession.CSRF_TOKEN.also { cookies["dp_csrf"] = it }
    }

    private fun nextFixtureStep(
        email: String,
        jdbcUrl: String,
        dbUsername: String,
        dbPassword: String,
    ): Long {
        val key = email.lowercase()
        val center = currentStep()
        val prev = lastStepByMember[key]
        if (prev != null && prev >= center + 1) {
            DriverManager.getConnection(jdbcUrl, dbUsername, dbPassword).use { connection ->
                connection
                    .prepareStatement(
                        """
                        UPDATE public.member_authenticators
                        SET last_accepted_step = 0
                        WHERE member_id = (SELECT id FROM public.users WHERE email = ?)
                        """.trimIndent(),
                    ).use { ps ->
                        ps.setString(1, key)
                        ps.executeUpdate()
                    }
            }
            lastStepByMember[key] = center
            return center
        }
        return nextStep(key)
    }

    fun generateBase32Secret(): String {
        val raw = ByteArray(20).also { random.nextBytes(it) }
        return encodeBase32(raw)
    }

    fun currentStep(now: Instant = Instant.now()): Long = now.epochSecond / TOTP_PERIOD_SECONDS

    /** Allocates a monotonically increasing valid TOTP step in `[nowStep, nowStep + 1]` for [memberKey]. */
    fun nextStep(
        memberKey: String,
        now: Instant = Instant.now(),
    ): Long {
        val center = currentStep(now)
        return lastStepByMember.compute(memberKey) { _, previous ->
            val candidate = if (previous == null) center else maxOf(center, previous + 1)
            minOf(candidate, center + 1)
        }!!
    }

    fun totpCode(
        base32Secret: String,
        step: Long,
    ): String {
        val key = decodeBase32(base32Secret)
        val counter = ByteBuffer.allocate(8).putLong(step).array()
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(key, "HmacSHA1"))
        val digest = mac.doFinal(counter)
        val offset = digest[digest.lastIndex].toInt() and 0x0F
        val binary =
            ((digest[offset].toInt() and 0x7F) shl 24) or
                ((digest[offset + 1].toInt() and 0xFF) shl 16) or
                ((digest[offset + 2].toInt() and 0xFF) shl 8) or
                (digest[offset + 3].toInt() and 0xFF)
        return (binary % TOTP_MODULO).toString().padStart(6, '0')
    }

    /**
     * A six-digit code that none of [secrets] accepts around [step] (#1237 r8 D13): outside the
     * server's window of one step either side, widened by one more step each way because the
     * test's clock and the application's are read at different moments. A negative case is
     * derived, never a literal that a random seed could make valid by chance.
     */
    fun codeRejectedAt(
        step: Long,
        vararg secrets: String,
    ): String {
        require(secrets.isNotEmpty()) { "At least one secret is required" }
        val accepted =
            secrets.flatMap { secret -> (step - REJECT_RADIUS..step + REJECT_RADIUS).map { totpCode(secret, it) } }.toSet()
        return (0 until TOTP_MODULO).asSequence().map { it.toString().padStart(6, '0') }.first { it !in accepted }
    }

    /**
     * Picks a valid code of [oldSecret] from `{step, step - 1, step + 1}` that [newSecret] does not
     * accept anywhere in its verification window around [step] (#1237 r9 C14). Fails loudly if all
     * three steps collide so an old-factor rejection assertion can never pass or fail by luck.
     */
    fun oldFactorCodeRejectedByNew(
        step: Long,
        oldSecret: String,
        newSecret: String,
    ): String {
        val newAccepted = (step - REJECT_RADIUS..step + REJECT_RADIUS).map { totpCode(newSecret, it) }.toSet()
        return listOf(step, step - 1L, step + 1L)
            .map { totpCode(oldSecret, it) }
            .firstOrNull { it !in newAccepted }
            ?: error("All three old-factor TOTP steps collided with the new factor's window")
    }

    /** Asserts [value] is null without ever rendering [value] in the failure message (#1237 r9 C12). */
    fun assertRedactedAbsent(
        value: Any?,
        what: String,
    ) {
        if (value != null) {
            throw AssertionError("Expected $what to be absent, but a value was present (redacted)")
        }
    }

    /** Asserts [haystack] does not contain [secret] without rendering either string on failure (#1237 r9 C12). */
    fun assertRedactedDoesNotContain(
        haystack: String,
        secret: String,
        what: String,
    ) {
        if (secret.isNotEmpty() && haystack.contains(secret)) {
            throw AssertionError("Expected $what not to contain sensitive material (value redacted)")
        }
    }

    /** Asserts a body contains a public marker without printing the body on failure. */
    fun assertRedactedContains(
        body: String,
        marker: String,
        what: String,
    ) {
        if (!body.contains(marker)) throw AssertionError("Expected $what to contain its required marker (value redacted)")
    }

    /** Compares guarded strings without printing either value on failure. */
    fun assertRedactedEquals(
        actual: String,
        expected: String,
        what: String,
    ) {
        if (actual != expected) throw AssertionError("Expected $what to equal its expected value (values redacted)")
    }

    /** Asserts output is empty without printing any unexpected output. */
    fun assertRedactedEmpty(
        output: String,
        what: String,
    ) {
        if (output.isNotEmpty()) throw AssertionError("Expected $what to be empty (value redacted)")
    }

    /** Checks a guarded value against a pattern without printing either on failure. */
    fun assertRedactedMatches(
        value: String,
        pattern: Regex,
        what: String,
    ) {
        if (!pattern.matches(value)) throw AssertionError("Expected $what to match its pattern (value redacted)")
    }

    /** Checks a guarded value contains non-whitespace without printing it on failure. */
    fun assertRedactedNotBlank(
        value: String,
        what: String,
    ) {
        if (value.isBlank()) throw AssertionError("Expected $what to be non-blank (value redacted)")
    }

    private const val REJECT_RADIUS = 2L

    /** Seals [base32Secret] using CredentialEncryptor's exact `version || nonce || ciphertext || tag` format with AAD = memberId. */
    fun sealSeed(
        encryptionKeyBase64: String,
        memberId: UUID,
        base32Secret: String,
        keyVersion: Int = 1,
    ): ByteArray {
        val keyBytes = Base64.getDecoder().decode(encryptionKeyBase64)
        val nonce = ByteArray(GCM_NONCE_BYTES).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(GCM_TAG_BITS, nonce))
        cipher.updateAAD(memberId.toString().toByteArray(Charsets.UTF_8))
        val encrypted = cipher.doFinal(base32Secret.toByteArray(Charsets.UTF_8))
        return ByteArray(1 + nonce.size + encrypted.size).apply {
            this[0] = keyVersion.toByte()
            System.arraycopy(nonce, 0, this, 1, nonce.size)
            System.arraycopy(encrypted, 0, this, 1 + nonce.size, encrypted.size)
        }
    }

    /** Seeds a real AES-256-GCM encrypted ACTIVE authenticator row for [email] (returning its Base32 secret). */
    fun seedActiveFactorForEmail(
        jdbcUrl: String,
        username: String,
        password: String,
        email: String,
        encryptionKeyBase64: String,
        epoch: Int = 1,
    ): String {
        val secret = generateBase32Secret()
        DriverManager.getConnection(jdbcUrl, username, password).use { connection ->
            val memberId =
                connection.prepareStatement("SELECT id FROM public.users WHERE email = ?").use { ps ->
                    ps.setString(1, email.lowercase())
                    ps.executeQuery().use { rs ->
                        check(rs.next()) { "No user row found for email $email" }
                        rs.getObject(1, UUID::class.java)
                    }
                }
            val sealed = sealSeed(encryptionKeyBase64, memberId, secret)
            connection
                .prepareStatement(
                    """
                    INSERT INTO public.member_authenticators (
                        member_id, status, secret_sealed, encryption_key_version, epoch, last_accepted_step, enrolled_at
                    ) VALUES (?, 'ACTIVE', ?, 1, ?, 0, NOW())
                    ON CONFLICT (member_id) DO UPDATE SET
                        status = 'ACTIVE',
                        secret_sealed = EXCLUDED.secret_sealed,
                        encryption_key_version = EXCLUDED.encryption_key_version,
                        epoch = EXCLUDED.epoch,
                        last_accepted_step = 0,
                        enrolled_at = NOW(),
                        updated_at = NOW()
                    """.trimIndent(),
                ).use { ps ->
                    ps.setObject(1, memberId)
                    ps.setBytes(2, sealed)
                    ps.setInt(3, epoch)
                    ps.executeUpdate()
                }
        }
        return secret
    }

    fun extractManualSecret(html: String): String {
        val match =
            Regex("""id="mfa-manual-secret"[^>]*>([A-Z2-7\s]+)<""")
                .find(html)
                ?: error("No #mfa-manual-secret found in MFA enrollment HTML")
        return match.groupValues[1].replace(Regex("\\s+"), "")
    }

    private fun encodeBase32(bytes: ByteArray): String {
        val out = StringBuilder()
        var buffer = 0
        var bits = 0
        for (b in bytes) {
            buffer = (buffer shl 8) or (b.toInt() and 0xFF)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                out.append(BASE32_ALPHABET[(buffer ushr bits) and 0x1F])
            }
        }
        if (bits > 0) out.append(BASE32_ALPHABET[(buffer shl (5 - bits)) and 0x1F])
        return out.toString()
    }

    private fun decodeBase32(encoded: String): ByteArray {
        val cleaned = encoded.uppercase().replace(Regex("[\\s=-]"), "")
        val out = ByteArray((cleaned.length * 5) / 8)
        var buffer = 0
        var bits = 0
        var index = 0
        for (ch in cleaned) {
            val value = BASE32_ALPHABET.indexOf(ch)
            require(value >= 0) { "Invalid Base32 char: $ch" }
            buffer = (buffer shl 5) or value
            bits += 5
            if (bits >= 8) {
                bits -= 8
                out[index++] = ((buffer ushr bits) and 0xFF).toByte()
            }
        }
        return out.copyOf(index)
    }
}

object E2eSse {
    /**
     * Reads an SSE response body to its end, returning (event name, payload) pairs.
     *
     * Deliberately a line reader, not a general SSE parser: `ExecutionStream` writes one
     * single-line JSON `data:` per `event:` (rest-api §6.3), heartbeats arrive as
     * `: heartbeat` comments this skips, and `id:` lines are gap-detection metadata the
     * ordering assertions do not need.
     *
     * The stream is consumed to EOF, not to `data_ready`: the emitter sends an event before
     * its bookkeeping lands, and the launcher closes the stream only after the execution row
     * is fully recorded (`result_row_count` included) — so end-of-stream, not any single
     * event, is the point where every assertion the suites make about a finished execution
     * holds.
     */
    fun parseEvents(
        body: String,
        mapper: ObjectMapper,
    ): List<Pair<String, JsonNode>> {
        val events = mutableListOf<Pair<String, JsonNode>>()
        var currentEvent: String? = null
        for (line in body.lines()) {
            if (line.startsWith("event:")) {
                currentEvent = line.removePrefix("event:").trim()
            } else if (line.startsWith("data:")) {
                events += (currentEvent ?: "unknown") to mapper.readTree(line.removePrefix("data:").trim())
            }
        }
        return events
    }
}

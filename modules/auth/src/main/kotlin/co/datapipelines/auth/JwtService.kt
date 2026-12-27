package co.datapipelines.auth

import com.nimbusds.jose.JOSEException
import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jose.crypto.MACVerifier
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import java.text.ParseException
import java.time.Clock
import java.util.Base64
import java.util.Date
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Issues and validates the internal session JWT (auth.md §6). HS256, 8h default TTL,
 * `iss: datapipelines`.
 *
 * RBAC round 1 removed the `scopes` claim (D-R1): a session's capability is its MEMBERSHIP in
 * the active workspace, resolved per request, and the claim's old value — a global `author` for
 * everyone who was not an admin — is exactly the global capability the round removes. Tokens
 * minted before this still carry the claim; `JwtAuthenticationFilter` ignores it.
 *
 * ## Security posture
 * - **Secret fail-fast:** the signing secret must be **valid base64** decoding to
 *   ≥ 32 bytes; the app refuses to construct this bean otherwise (Configuration §7,
 *   auth.md §6.1 "≥ 32 bytes random, base64"). There is deliberately no raw-UTF-8
 *   fallback (AUTH-SEC-12): a 32-character ASCII passphrase silently accepted as key
 *   material carries far less than 32 bytes of entropy while passing a byte-count check.
 * - **Algorithm pinned to HS256 in code, not in config:** validation is done with a
 *   MAC verification key, so an `RS256`/`ES256` token cannot be re-interpreted as
 *   HMAC (algorithm confusion), and an unsecured `alg: none` token has no signature
 *   to verify and is rejected. The parsed header `alg` is additionally asserted to
 *   equal HS256 — the token header is never *trusted* to select the algorithm.
 *   (There is no `datapipelines.auth.jwt.algorithm` key: Configuration §3.4 does not
 *   define one, and a configurable signing algorithm is a downgrade lever, AU-API-7.)
 * - **Signed compact tokens only (#834):** the token is a JWS in compact form. An unsecured
 *   (`alg: none`) or encrypted (JWE) token, a compressed payload (`zip`), a critical header
 *   (`crit`, including an unencoded `b64` payload) and a `typ` other than `JWT` are refused
 *   before the signature is checked; registered claims of the wrong JSON type are refused too.
 *   The JOSE library is Nimbus JOSE + JWT (the one Spring Security's OIDC decoder already uses);
 *   the wire format, claims, key bytes and the expired/invalid split are those of the earlier
 *   issuer, so a session issued before the move stays valid after it, and back.
 */
class JwtService(
    jwtProperties: JwtProperties,
    authProperties: AuthProperties,
    /** The time source for `iat`/`exp` on issue and the expiry checks on validate; tests pin it. */
    private val clock: Clock = Clock.systemUTC(),
) {
    private val secretBytes: ByteArray
    private val signer: MACSigner
    private val verifier: MACVerifier
    private val ttlMillis: Long = authProperties.jwt.ttlHours * 3_600_000L

    init {
        secretBytes = decodeSecret(jwtProperties.secret)
        require(secretBytes.size >= MIN_SECRET_BYTES) {
            "datapipelines.jwt.secret must decode to >= $MIN_SECRET_BYTES bytes (was ${secretBytes.size})"
        }
        signer = MACSigner(secretBytes)
        verifier = MACVerifier(secretBytes)
    }

    /**
     * A purpose-bound subkey derived from the JWT secret: `HMAC-SHA256(secret, label)`.
     *
     * This is the HKDF-expand step with a one-block output — domain separation without
     * a second configured secret. Callers that need to authenticate something other
     * than a session JWT (e.g. the `dp_oauth2_authz` cookie, AUTH-SEC-2) take a
     * subkey under their own label so a compromise of one MAC key never yields the
     * signing key of another, and neither yields the master secret.
     */
    fun deriveSubkey(label: String): ByteArray =
        Mac.getInstance(HMAC_SHA256).run {
            init(SecretKeySpec(secretBytes, HMAC_SHA256))
            doFinal(label.toByteArray(Charsets.UTF_8))
        }

    /**
     * Issues the session JWT (auth.md §6.1). [activeWorkspace], when non-null, is stamped
     * as the `active_workspace` claim (design §5.1) — the workspace *name*, matching what
     * `DP-Workspace` carries. Null = principal with zero memberships; resolution then
     * falls back per-request.
     */
    @Suppress("LongParameterList")
    fun issue(
        user: User,
        activeWorkspace: String? = null,
        // Defaults to the GATED side: a caller that forgets to say how the session was
        // opened gets a password session, never an ungated one.
        loginMethod: LoginMethod = LoginMethod.PWD,
        mfaAtEpochSeconds: Long? = null,
        mfaEpoch: Int? = null,
        primaryAtEpochSeconds: Long? = null,
        expiresAtMillis: Long? = null,
        providerId: UUID? = null,
        providerRevision: Long? = null,
        bindingId: UUID? = null,
        bindingRevision: Long? = null,
        ceremonyId: UUID? = null,
        revocationEpoch: Int? = null,
    ): String {
        val now = clock.millis()
        val exp = expiresAtMillis ?: (now + ttlMillis)
        val claims =
            JWTClaimsSet
                .Builder()
                .subject(user.id.toString())
                .claim("email", user.email)
                .claim("name", user.displayName)
                .apply {
                    if (activeWorkspace != null) claim(ACTIVE_WORKSPACE_CLAIM, activeWorkspace)
                    if (mfaAtEpochSeconds != null) claim(MFA_AT_CLAIM, mfaAtEpochSeconds)
                    if (mfaEpoch != null) claim(MFA_EPOCH_CLAIM, mfaEpoch)
                    if (revocationEpoch != null) claim(REVOCATION_EPOCH_CLAIM, revocationEpoch)
                    if (primaryAtEpochSeconds != null) claim(PRIMARY_AT_CLAIM, primaryAtEpochSeconds)
                    if (providerId != null) claim(PROVIDER_ID_CLAIM, providerId.toString())
                    if (providerRevision != null) claim(PROVIDER_REV_CLAIM, providerRevision)
                    if (bindingId != null) claim(BINDING_ID_CLAIM, bindingId.toString())
                    if (bindingRevision != null) claim(BINDING_REV_CLAIM, bindingRevision)
                    if (ceremonyId != null) claim(SIGN_IN_CLAIM, ceremonyId.toString())
                }
                // RFC 8176 `amr`: which credential opened this session. The forced password
                // change gate (§5A.4) reads it — a session Google opened owes no password change.
                .claim(AMR_CLAIM, loginMethod.amr)
                .issuer(ISSUER)
                .issueTime(Date(now))
                .expirationTime(Date(exp))
                .build()
        return SignedJWT(JWSHeader(JWSAlgorithm.HS256), claims).apply { sign(signer) }.serialize()
    }

    /**
     * Validates signature, issuer and expiry, pinning HS256. Throws
     * [SessionExpiredException] for a past-expiry token and [SessionInvalidException]
     * for anything else (bad signature, malformed, `alg: none`, wrong algorithm, a `nbf`
     * still in the future, a missing `exp`).
     *
     * The checks run in the earlier issuer's order: signature, then `exp` (a token past its
     * expiry is expired whatever else is wrong with its claims), then `nbf` and the issuer.
     * `exp` and `nbf` compare at millisecond precision with no clock skew: expired once the
     * clock is past `exp`, premature while it is before `nbf`.
     */
    fun validate(token: String): SessionClaims {
        val jws = parseSigned(token)
        val payload = payloadOf(jws)
        val claims = claimsOf(jws)
        val now = clock.millis()
        val expiry = claims.expirationTime
        if (expiry != null && now > expiry.time) throw SessionExpiredException()
        // `issue` always sets `exp`, and the earlier issuer's parser did not require it: a signed token
        // without one is not ours, and an open SSE stream would never be expiry-judged for it (the 262 pass).
        val problem =
            when {
                claims.notBeforeTime?.let { now < it.time } == true -> "Session token is not valid yet"
                claims.issuer != ISSUER -> "Session token issuer is not $ISSUER"
                expiry == null -> "Session token has no expiry"
                else -> null
            }
        if (problem != null) throw SessionInvalidException(problem)
        return SessionClaims(payload)
    }

    /**
     * Parses the compact JWS and verifies its HMAC with the session key. The header is judged
     * before the signature, so the token never selects the algorithm, a compression or a
     * critical extension: only `alg: HS256` with an optional `typ: JWT` is verified at all.
     * Parsing refuses an unsecured (`alg: none`) token and a five-part JWE outright.
     */
    private fun parseSigned(token: String): SignedJWT {
        val jws = parseCompact(token)
        val problem = headerProblem(jws.header) ?: signatureProblem(jws)
        if (problem != null) throw SessionInvalidException(problem)
        return jws
    }

    private fun parseCompact(token: String): SignedJWT {
        if (token.isBlank()) throw SessionInvalidException("Empty session token")
        return try {
            SignedJWT.parse(token)
        } catch (e: ParseException) {
            throw SessionInvalidException(cause = e)
        }
    }

    /**
     * Judges the header before the signature, so every reason here is server-owned text: the caller wrote `alg`
     * and `typ`, and the reason becomes the 401's `error.message` (834-r3.2). Exactly `HS512` keeps its documented
     * refusal (the dashboard error reference names it), written here as a literal; every other algorithm and every
     * refused type gets the default reason.
     */
    private fun headerProblem(header: JWSHeader): String? =
        when {
            header.algorithm == JWSAlgorithm.HS512 -> HS512_REFUSED
            header.algorithm != JWSAlgorithm.HS256 -> DEFAULT_INVALID
            header.type != null && header.type != JOSEObjectType.JWT -> DEFAULT_INVALID
            header.getCustomParam(COMPRESSION_HEADER) != null -> "Compressed session tokens are not accepted"
            !header.criticalParams.isNullOrEmpty() || !header.isBase64URLEncodePayload -> "Unsupported critical session token header"
            else -> null
        }

    private fun signatureProblem(jws: SignedJWT): String? =
        try {
            if (jws.verify(verifier)) null else DEFAULT_INVALID
        } catch (e: JOSEException) {
            "$DEFAULT_INVALID (${e.javaClass.simpleName})"
        }

    /** The payload as its JSON members; a payload that is not a JSON object is malformed. */
    private fun payloadOf(jws: SignedJWT): Map<String, Any?> {
        val payload: Map<String, Any?>? = jws.payload.toJSONObject()
        // `sub` must be a JSON string: Nimbus would read a number as its decimal text.
        if (payload == null || (payload[SUBJECT_CLAIM] != null && payload[SUBJECT_CLAIM] !is String)) {
            throw SessionInvalidException()
        }
        return payload
    }

    /** The registered claims, typed; a registered claim of the wrong JSON type is malformed. */
    private fun claimsOf(jws: SignedJWT): JWTClaimsSet =
        try {
            jws.jwtClaimsSet
        } catch (e: ParseException) {
            throw SessionInvalidException(cause = e)
        }

    /**
     * Decodes the configured secret as base64. Invalid base64 is a **startup failure**
     * (AUTH-SEC-12) — never a silent fallback to the raw string as key material.
     */
    private fun decodeSecret(secret: String): ByteArray =
        try {
            Base64.getDecoder().decode(secret.trim())
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException(
                "datapipelines.jwt.secret must be valid base64 of >= $MIN_SECRET_BYTES random bytes " +
                    "(auth.md §6.1). It was not decodable as base64; a raw passphrase is not accepted.",
                e,
            )
        }

    companion object {
        private const val ISSUER = "datapipelines"
        private const val MIN_SECRET_BYTES = 32
        private const val HMAC_SHA256 = "HmacSHA256"
        private const val SUBJECT_CLAIM = "sub"
        private const val COMPRESSION_HEADER = "zip"
        private const val DEFAULT_INVALID = "Session JWT malformed or signature invalid"
        private const val HS512_REFUSED = "Unexpected JWT algorithm: HS512"

        /** The `active_workspace` claim (design §5.1, auth.md §6.1) — a workspace *name*. */
        private const val ACTIVE_WORKSPACE_CLAIM = "active_workspace"

        /** RFC 8176 `amr` — which credential opened the session (see [LoginMethod]). Read by the filter. */
        const val AMR_CLAIM = "amr"

        /** #1237: epoch seconds when TOTP MFA was verified for this session. */
        const val MFA_AT_CLAIM = "mfa_at"

        /** #1237: active authenticator epoch bound into the session JWT. */
        const val MFA_EPOCH_CLAIM = "mfa_epoch"

        /**
         * On a session that verified NO authenticator (#1417): the member's factor epoch at sign-in, 0 without a factor row.
         * It lets a recovery, host bootstrap or replacement end the session and is never proof of MFA.
         */
        const val REVOCATION_EPOCH_CLAIM = "revocation_epoch"

        /** #1237: epoch seconds when primary authentication (password or OIDC) succeeded. */
        const val PRIMARY_AT_CLAIM = "primary_at"

        /** #1293: shared identity provider UUID bound into an OIDC/OAuth2 management session. */
        const val PROVIDER_ID_CLAIM = "provider_id"

        /** #1293: shared identity provider revision bound into an OIDC/OAuth2 management session. */
        const val PROVIDER_REV_CLAIM = "provider_rev"

        /** #1337: shared directory binding UUID bound into an OIDC/OAuth2 management session. */
        const val BINDING_ID_CLAIM = "binding_id"

        /** #1337: shared directory binding revision bound into an OIDC/OAuth2 management session. */
        const val BINDING_REV_CLAIM = "binding_rev"

        /** #1239: the server-side sign-in this session belongs to; every reissue of the cookie keeps it. */
        const val SIGN_IN_CLAIM = "sign_in"

        /** The sign-in [claims] name, null for a session issued before sign-ins were recorded; a malformed id is refused. */
        fun signInOf(claims: SessionClaims): UUID? {
            val raw = claims[SIGN_IN_CLAIM] ?: return null
            return (raw as? String)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                ?: throw SessionInvalidException("Session token names no valid sign-in")
        }
    }
}

/**
 * The claims of a session token that [JwtService.validate] accepted, independent of the JOSE
 * library that checked them. [get] answers a claim as the token's JSON carried it: a string, a
 * `Long` or `Double` number, a boolean, a list or a map, and `null` for an absent claim. The time
 * claims (`iat`, `exp`, `nbf`) are their NumericDate seconds, as they were before #834.
 */
class SessionClaims internal constructor(
    private val values: Map<String, Any?>,
) {
    /** `sub`, the user id as text; null when the token carries none (the filter then refuses it). */
    val subject: String? get() = values[SUBJECT] as String?

    /** `exp` at second precision; never null for validated claims. */
    val expiration: Date? get() = (values[EXPIRATION] as Number?)?.let { Date(it.toLong() * MILLIS_PER_SECOND) }

    operator fun get(name: String): Any? = values[name]

    private companion object {
        const val SUBJECT = "sub"
        const val EXPIRATION = "exp"
        const val MILLIS_PER_SECOND = 1000L
    }
}

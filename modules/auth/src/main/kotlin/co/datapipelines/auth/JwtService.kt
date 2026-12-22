package co.datapipelines.auth

import io.jsonwebtoken.Claims
import io.jsonwebtoken.ExpiredJwtException
import io.jsonwebtoken.JwtException
import io.jsonwebtoken.Jwts
import io.jsonwebtoken.security.Keys
import java.util.Base64
import java.util.Date
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.SecretKey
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
 */
class JwtService(
    jwtProperties: JwtProperties,
    authProperties: AuthProperties,
) {
    private val secretBytes: ByteArray
    private val key: SecretKey
    private val ttlMillis: Long = authProperties.jwt.ttlHours * 3_600_000L

    init {
        secretBytes = decodeSecret(jwtProperties.secret)
        require(secretBytes.size >= MIN_SECRET_BYTES) {
            "datapipelines.jwt.secret must decode to >= $MIN_SECRET_BYTES bytes (was ${secretBytes.size})"
        }
        key = Keys.hmacShaKeyFor(secretBytes)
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
    ): String {
        val now = System.currentTimeMillis()
        val exp = expiresAtMillis ?: (now + ttlMillis)
        return Jwts
            .builder()
            .subject(user.id.toString())
            .claim("email", user.email)
            .claim("name", user.displayName)
            .apply {
                if (activeWorkspace != null) claim(ACTIVE_WORKSPACE_CLAIM, activeWorkspace)
                if (mfaAtEpochSeconds != null) claim(MFA_AT_CLAIM, mfaAtEpochSeconds)
                if (mfaEpoch != null) claim(MFA_EPOCH_CLAIM, mfaEpoch)
                if (primaryAtEpochSeconds != null) claim(PRIMARY_AT_CLAIM, primaryAtEpochSeconds)
                if (providerId != null) claim(PROVIDER_ID_CLAIM, providerId.toString())
                if (providerRevision != null) claim(PROVIDER_REV_CLAIM, providerRevision)
                if (bindingId != null) claim(BINDING_ID_CLAIM, bindingId.toString())
                if (bindingRevision != null) claim(BINDING_REV_CLAIM, bindingRevision)
            }
            // RFC 8176 `amr`: which credential opened this session. The forced password
            // change gate (§5A.4) reads it — a session Google opened owes no password change.
            .claim(AMR_CLAIM, loginMethod.amr)
            .issuer(ISSUER)
            .issuedAt(Date(now))
            .expiration(Date(exp))
            .signWith(key, Jwts.SIG.HS256)
            .compact()
    }

    /**
     * Validates signature, issuer and expiry, pinning HS256. Throws
     * [SessionExpiredException] for a past-expiry token and [SessionInvalidException]
     * for anything else (bad signature, malformed, `alg: none`, wrong algorithm).
     */
    fun validate(token: String): Claims {
        if (token.isBlank()) throw SessionInvalidException("Empty session token")
        val jws = parseSigned(token)
        val alg = jws.header.algorithm
        // `issue` always sets `exp` and JJWT's parser does not require it: a signed token without one
        // is not ours, and an open SSE stream would never be expiry-judged for it (the 262 security pass).
        val problem =
            when {
                alg != PINNED_ALG -> "Unexpected JWT algorithm: $alg"
                jws.payload.expiration == null -> "Session token has no expiry"
                else -> null
            }
        if (problem != null) throw SessionInvalidException(problem)
        return jws.payload
    }

    /**
     * Verifies signature, issuer and expiry with the HMAC key. Because verification uses
     * a MAC key, an `RS256`/`ES256` token cannot be re-read as HMAC (confusion) and an
     * unsecured `alg: none` token has no signature to verify — both surface as a
     * [JwtException] and are reported invalid; expiry is distinguished as expired.
     */
    private fun parseSigned(token: String): io.jsonwebtoken.Jws<Claims> =
        try {
            Jwts
                .parser()
                .verifyWith(key)
                .requireIssuer(ISSUER)
                .build()
                .parseSignedClaims(token)
        } catch (e: ExpiredJwtException) {
            throw SessionExpiredException(e)
        } catch (e: JwtException) {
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
        private const val PINNED_ALG = "HS256"
        private const val MIN_SECRET_BYTES = 32
        private const val HMAC_SHA256 = "HmacSHA256"

        /** The `active_workspace` claim (design §5.1, auth.md §6.1) — a workspace *name*. */
        private const val ACTIVE_WORKSPACE_CLAIM = "active_workspace"

        /** RFC 8176 `amr` — which credential opened the session (see [LoginMethod]). Read by the filter. */
        const val AMR_CLAIM = "amr"

        /** #1237: epoch seconds when TOTP MFA was verified for this session. */
        const val MFA_AT_CLAIM = "mfa_at"

        /** #1237: active authenticator epoch bound into the session JWT. */
        const val MFA_EPOCH_CLAIM = "mfa_epoch"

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
    }
}

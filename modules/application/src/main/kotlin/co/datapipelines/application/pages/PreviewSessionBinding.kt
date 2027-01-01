package co.datapipelines.application.pages

import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.JwtService
import co.datapipelines.auth.LoginMethod
import co.datapipelines.auth.ProviderPin
import co.datapipelines.auth.SessionClaims
import co.datapipelines.pages.PagesChannel
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.Clock
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Compact MAC-authenticated live-preview session binding (`<= 256` chars, zero raw JWT bytes stored in Redis)
 * encoding the original validated `dp_session` claims needed for live revalidation across mint, exchange,
 * and every preview disclosure (#1354-r2.1, B 464, 476–484, 533).
 */
data class PreviewSessionClaims(
    val actorId: UUID,
    val workspaceId: UUID,
    val channel: PagesChannel,
    val loginMethod: LoginMethod,
    val mfaEpoch: Int,
    val mfaAtSec: Long,
    val jwtIatSec: Long,
    val sessionAuthAtSec: Long,
    val sessionExpiresAtMillis: Long,
    val providerPin: ProviderPin?,
    /** The server-side sign-in of the original session (#1239): a preview ends with it. */
    val ceremonyId: UUID,
)

object PreviewSessionBinding {
    const val SUBKEY_LABEL = "dp-pages-preview-session-v1"
    private const val VERSION = "v2"
    private const val HMAC_SHA256 = "HmacSHA256"
    private const val SECONDS_PER_HOUR = 3_600L
    private const val UUID_BYTES = 16
    private const val PART_COUNT = 14
    private val B64 = Base64.getUrlEncoder().withoutPadding()
    private val B64_DEC = Base64.getUrlDecoder()

    fun subkey(jwtService: JwtService): ByteArray = jwtService.deriveSubkey(SUBKEY_LABEL)

    /**
     * Validates the raw `dp_session` JWT against [jwtService] and the authenticated [principal] / [workspaceId],
     * computes `sessionAuthAtSec = minOf(jwtIatSec, mfaAtSec)` (preventing workspace-switch `iat` laundering
     * while preserving exact login/step-up time), and encodes a MAC-authenticated session binding string.
     *
     * Returns `null` when the cookie is absent, invalid, expired, mismatched, or lacks valid MFA assurance claims.
     */
    @Suppress("LongParameterList", "ReturnCount")
    fun bindFromSessionCookie(
        rawJwt: String?,
        principal: AuthenticatedPrincipal,
        workspaceId: UUID,
        channel: PagesChannel,
        jwtService: JwtService,
        authProperties: AuthProperties? = null,
        clock: Clock = Clock.systemUTC(),
    ): String? {
        if (rawJwt.isNullOrBlank()) return null
        if (principal.workspace?.id != workspaceId) return null
        val claims = runCatching { jwtService.validate(rawJwt) }.getOrNull() ?: return null
        val parsed = extractClaims(claims, principal, workspaceId, channel, authProperties, clock) ?: return null
        return encode(parsed, subkey(jwtService))
    }

    @Suppress("LongParameterList", "ReturnCount")
    private fun extractClaims(
        claims: SessionClaims,
        principal: AuthenticatedPrincipal,
        workspaceId: UUID,
        channel: PagesChannel,
        authProperties: AuthProperties?,
        clock: Clock,
    ): PreviewSessionClaims? {
        val subjectId = claims.subject?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: return null
        if (subjectId != principal.userId) return null
        val mfaAtSec = (claims[JwtService.MFA_AT_CLAIM] as? Number)?.toLong() ?: return null
        val mfaEpoch = (claims[JwtService.MFA_EPOCH_CLAIM] as? Number)?.toInt() ?: return null
        val jwtIatSec = (claims["iat"] as? Number)?.toLong() ?: return null
        val expMillis = claims.expiration?.time ?: return null
        val nowMillis = clock.millis()
        val nowSec = nowMillis / MILLIS_PER_SECOND
        val maxAgeSec = (authProperties?.jwt?.ttlHours ?: DEFAULT_TTL_HOURS) * SECONDS_PER_HOUR
        val validTiming =
            mfaEpoch >= 1 &&
                expMillis > nowMillis &&
                mfaAtSec <= nowSec &&
                (nowSec - mfaAtSec) <= maxAgeSec
        if (!validTiming) return null
        val providerPin = parseProviderPin(claims)
        val ceremonyId = runCatching { JwtService.signInOf(claims) }.getOrNull() ?: return null
        val sessionAuthAtSec = minOf(jwtIatSec, mfaAtSec)
        return PreviewSessionClaims(
            actorId = subjectId,
            workspaceId = workspaceId,
            channel = channel,
            loginMethod = loginMethodOf(claims),
            mfaEpoch = mfaEpoch,
            mfaAtSec = mfaAtSec,
            jwtIatSec = jwtIatSec,
            sessionAuthAtSec = sessionAuthAtSec,
            sessionExpiresAtMillis = expMillis,
            providerPin = providerPin,
            ceremonyId = ceremonyId,
        )
    }

    private fun loginMethodOf(claims: SessionClaims): LoginMethod =
        LoginMethod.fromAmr(claims[JwtService.AMR_CLAIM] as? String) ?: LoginMethod.PWD

    private fun parseProviderPin(claims: SessionClaims): ProviderPin? {
        val rawId = claims[JwtService.PROVIDER_ID_CLAIM] as? String ?: return null
        val id = runCatching { UUID.fromString(rawId) }.getOrNull() ?: return null
        val rev = claims[JwtService.PROVIDER_REV_CLAIM] as? Number ?: return null
        return ProviderPin.of(id, rev)
    }

    fun encode(
        claims: PreviewSessionClaims,
        subkey: ByteArray,
    ): String {
        val ch = if (claims.channel == PagesChannel.REST) "R" else "U"
        val lm = if (claims.loginMethod == LoginMethod.OIDC) "O" else "P"
        val pId =
            claims.providerPin
                ?.id
                ?.let(::encodeUuid)
                .orEmpty()
        val pRev =
            claims.providerPin
                ?.revision
                ?.toString()
                .orEmpty()
        val payload =
            listOf(
                VERSION,
                encodeUuid(claims.actorId),
                encodeUuid(claims.workspaceId),
                ch,
                lm,
                claims.mfaEpoch.toString(),
                claims.mfaAtSec.toString(),
                claims.jwtIatSec.toString(),
                claims.sessionAuthAtSec.toString(),
                claims.sessionExpiresAtMillis.toString(),
                pId,
                pRev,
                encodeUuid(claims.ceremonyId),
            ).joinToString("|")
        val mac = B64.encodeToString(computeMac(payload, subkey))
        return "$payload|$mac"
    }

    @Suppress("ReturnCount")
    fun verify(
        raw: String?,
        subkey: ByteArray,
    ): PreviewSessionClaims? {
        if (raw.isNullOrBlank() || raw.length > MAX_LENGTH) return null
        val parts = raw.split('|')
        if (parts.size != PART_COUNT || parts[0] != VERSION) return null
        val payload = parts.subList(0, PART_COUNT - 1).joinToString("|")
        val providedMac = runCatching { B64_DEC.decode(parts[PART_COUNT - 1]) }.getOrNull() ?: return null
        val expectedMac = computeMac(payload, subkey)
        if (!MessageDigest.isEqual(providedMac, expectedMac)) return null
        return decodeParts(parts)
    }

    @Suppress("ReturnCount", "MagicNumber")
    private fun decodeParts(parts: List<String>): PreviewSessionClaims? {
        val actorId = decodeUuid(parts[1]) ?: return null
        val workspaceId = decodeUuid(parts[2]) ?: return null
        val channel = decodeChannel(parts[3]) ?: return null
        val loginMethod = decodeLoginMethod(parts[4]) ?: return null
        val mfaEpoch = parts[5].toIntOrNull()?.takeIf { it >= 1 } ?: return null
        val timestamps = decodeTimestamps(parts) ?: return null
        val providerPin = decodeOptionalProviderPin(parts[10], parts[11])
        if (providerPin == INVALID_PIN_SENTINEL) return null
        val ceremonyId = decodeUuid(parts[12]) ?: return null
        return PreviewSessionClaims(
            actorId = actorId,
            workspaceId = workspaceId,
            channel = channel,
            loginMethod = loginMethod,
            mfaEpoch = mfaEpoch,
            mfaAtSec = timestamps[0],
            jwtIatSec = timestamps[1],
            sessionAuthAtSec = timestamps[2],
            sessionExpiresAtMillis = timestamps[3],
            providerPin = providerPin as ProviderPin?,
            ceremonyId = ceremonyId,
        )
    }

    private fun decodeChannel(raw: String): PagesChannel? =
        when (raw) {
            "U" -> PagesChannel.UI
            "R" -> PagesChannel.REST
            else -> null
        }

    private fun decodeLoginMethod(raw: String): LoginMethod? =
        when (raw) {
            "P" -> LoginMethod.PWD
            "O" -> LoginMethod.OIDC
            else -> null
        }

    @Suppress("MagicNumber")
    private fun decodeTimestamps(parts: List<String>): LongArray? {
        val parsed = (6..9).mapNotNull { parts[it].toLongOrNull() }
        return if (parsed.size == 4) parsed.toLongArray() else null
    }

    private fun decodeOptionalProviderPin(
        rawId: String,
        rawRev: String,
    ): Any? =
        if (rawId.isEmpty() && rawRev.isEmpty()) {
            null
        } else {
            decodeProviderPin(rawId, rawRev) ?: INVALID_PIN_SENTINEL
        }

    private fun decodeProviderPin(
        rawId: String,
        rawRev: String,
    ): ProviderPin? {
        if (rawId.isEmpty() || rawRev.isEmpty()) return null
        val id = decodeUuid(rawId) ?: return null
        val rev = rawRev.toLongOrNull() ?: return null
        return ProviderPin.of(id, rev)
    }

    private fun encodeUuid(id: UUID): String {
        val buf = ByteBuffer.allocate(UUID_BYTES)
        buf.putLong(id.mostSignificantBits)
        buf.putLong(id.leastSignificantBits)
        return B64.encodeToString(buf.array())
    }

    private fun decodeUuid(encoded: String): UUID? {
        val bytes = runCatching { B64_DEC.decode(encoded) }.getOrNull() ?: return null
        if (bytes.size != UUID_BYTES) return null
        val buf = ByteBuffer.wrap(bytes)
        return UUID(buf.long, buf.long)
    }

    private fun computeMac(
        payload: String,
        subkey: ByteArray,
    ): ByteArray =
        Mac.getInstance(HMAC_SHA256).run {
            init(SecretKeySpec(subkey, HMAC_SHA256))
            doFinal(payload.toByteArray(Charsets.UTF_8))
        }

    private const val MAX_LENGTH = 256
    private const val DEFAULT_TTL_HOURS = 8L
    private const val MILLIS_PER_SECOND = 1_000L
    private val INVALID_PIN_SENTINEL = Any()
}

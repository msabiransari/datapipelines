package co.datapipelines.auth

import java.net.URLEncoder
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * RFC 6238 TOTP implementation (#1237, dp-auth-spec §4):
 * - 160-bit (20-byte) random seed, RFC 4648 unpadded uppercase Base32;
 * - HMAC-SHA-1, 6 decimal digits, 30-second steps;
 * - accepts current step or one either side (`step - 1 .. step + 1`), enforcing strictly
 *   monotonic `step > lastAcceptedStep` when verifying against an existing factor.
 *
 * Uses only the JDK's SunJCE `HmacSHA1` and `SecureRandom` — no external dependency.
 */
@Suppress("MagicNumber")
object TotpEngine {
    const val SEED_BYTES = 20
    const val PERIOD_SECONDS = 30L
    const val DIGITS = 6
    const val WINDOW_RADIUS = 1L
    const val ISSUER = "Datapipelines"

    private const val HMAC_SHA1 = "HmacSHA1"
    private const val BASE32_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
    private const val MODULUS = 1_000_000
    private val RANDOM = SecureRandom()

    /** Generates a fresh 160-bit random seed encoded as 32-character unpadded Base32. */
    fun generateBase32Seed(): String {
        val raw = ByteArray(SEED_BYTES).also { RANDOM.nextBytes(it) }
        return encodeBase32(raw)
    }

    /** Current RFC 6238 time step for [instant]. */
    fun stepFor(instant: Instant): Long = Math.floorDiv(instant.epochSecond, PERIOD_SECONDS)

    /** Computes the 6-digit TOTP code for [base32Seed] at time step [step]. */
    fun codeAt(
        base32Seed: String,
        step: Long,
    ): String {
        val key = decodeBase32(base32Seed)
        val counter = ByteBuffer.allocate(Long.SIZE_BYTES).putLong(step).array()
        val mac =
            Mac.getInstance(HMAC_SHA1).run {
                init(SecretKeySpec(key, HMAC_SHA1))
                doFinal(counter)
            }
        val offset = mac[mac.size - 1].toInt() and 0x0F
        val binary =
            ((mac[offset].toInt() and 0x7F) shl 24) or
                ((mac[offset + 1].toInt() and 0xFF) shl 16) or
                ((mac[offset + 2].toInt() and 0xFF) shl 8) or
                (mac[offset + 3].toInt() and 0xFF)
        val otp = binary % MODULUS
        return otp.toString().padStart(DIGITS, '0')
    }

    /**
     * Verifies [submittedCode] against [base32Seed] at [now] across `[step - 1, step + 1]`.
     * Returns the matched step when valid and strictly greater than [lastAcceptedStep] (if given),
     * or `null` otherwise. Evaluates every candidate step in the window using constant-time byte
     * equality to avoid leaking which step matched.
     */
    fun verify(
        base32Seed: String,
        submittedCode: String,
        now: Instant,
        lastAcceptedStep: Long? = null,
    ): Long? {
        val cleaned = submittedCode.trim().replace(" ", "")
        if (cleaned.length != DIGITS || !cleaned.all { it in '0'..'9' }) return null
        val submittedBytes = cleaned.toByteArray(Charsets.US_ASCII)
        val currentStep = stepFor(now)
        var matched: Long? = null
        for (delta in -WINDOW_RADIUS..WINDOW_RADIUS) {
            val candidateStep = currentStep + delta
            if (candidateStep < 0) continue
            val expectedBytes = codeAt(base32Seed, candidateStep).toByteArray(Charsets.US_ASCII)
            if (MessageDigest.isEqual(expectedBytes, submittedBytes) && (lastAcceptedStep == null || candidateStep > lastAcceptedStep)) {
                matched = candidateStep
            }
        }
        return matched
    }

    /** Builds the standard `otpauth://totp/...` provisioning URI for authenticator apps. */
    fun otpauthUri(
        accountEmail: String,
        base32Seed: String,
        issuer: String = ISSUER,
    ): String {
        val label = "${urlEncode(issuer)}:${urlEncode(accountEmail)}"
        val encodedIssuer = urlEncode(issuer)
        return "otpauth://totp/$label?secret=$base32Seed&issuer=$encodedIssuer&algorithm=SHA1&digits=$DIGITS&period=$PERIOD_SECONDS"
    }

    internal fun encodeBase32(bytes: ByteArray): String {
        val out = StringBuilder((bytes.size * 8 + 4) / 5)
        var buffer = 0
        var bitsLeft = 0
        for (b in bytes) {
            buffer = (buffer shl 8) or (b.toInt() and 0xFF)
            bitsLeft += 8
            while (bitsLeft >= 5) {
                bitsLeft -= 5
                out.append(BASE32_ALPHABET[(buffer ushr bitsLeft) and 0x1F])
            }
        }
        if (bitsLeft > 0) {
            out.append(BASE32_ALPHABET[(buffer shl (5 - bitsLeft)) and 0x1F])
        }
        return out.toString()
    }

    internal fun decodeBase32(encoded: String): ByteArray {
        val cleaned =
            encoded
                .trim()
                .uppercase()
                .replace("=", "")
                .replace(" ", "")
        val out = ByteArray((cleaned.length * 5) / 8)
        var buffer = 0
        var bitsLeft = 0
        var outIndex = 0
        for (ch in cleaned) {
            val value = BASE32_ALPHABET.indexOf(ch)
            require(value >= 0) { "Invalid Base32 character in TOTP seed" }
            buffer = (buffer shl 5) or value
            bitsLeft += 5
            if (bitsLeft >= 8) {
                bitsLeft -= 8
                out[outIndex++] = ((buffer ushr bitsLeft) and 0xFF).toByte()
            }
        }
        return if (outIndex == out.size) out else out.copyOf(outIndex)
    }

    private fun urlEncode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8).replace("+", "%20")
}

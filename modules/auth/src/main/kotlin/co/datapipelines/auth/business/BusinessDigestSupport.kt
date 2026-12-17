package co.datapipelines.auth.business

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** Cryptographic digest and 256-bit proof helpers for Business metadata (#1292). */
object BusinessDigestSupport {
    private const val PROOF_BYTES = 32
    private const val BYTE_MASK = 0xff
    private const val HIGH_NIBBLE_SHIFT = 4
    private const val LOW_NIBBLE_MASK = 0x0f
    private const val HEX = "0123456789abcdef"
    private val secureRandom = SecureRandom()

    fun sha256Hex(value: String): String = sha256Hex(value.toByteArray(StandardCharsets.UTF_8))

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val out = StringBuilder(digest.size * 2)
        for (byte in digest) {
            val unsigned = byte.toInt() and BYTE_MASK
            out.append(HEX[unsigned ushr HIGH_NIBBLE_SHIFT])
            out.append(HEX[unsigned and LOW_NIBBLE_MASK])
        }
        return out.toString()
    }

    /** Generates 256 bits of CSPRNG entropy encoded as unpadded base64url. */
    fun generateProofToken(): String {
        val bytes = ByteArray(PROOF_BYTES)
        secureRandom.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    fun constantTimeEquals(
        left: String,
        right: String,
    ): Boolean = MessageDigest.isEqual(left.toByteArray(StandardCharsets.UTF_8), right.toByteArray(StandardCharsets.UTF_8))
}

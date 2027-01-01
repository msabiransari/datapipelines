package co.datapipelines.pages

import co.datapipelines.components.PngImages
import co.datapipelines.components.PngRefusal
import co.datapipelines.components.PngResult
import co.datapipelines.components.VerifiedPng
import co.datapipelines.typesystem.DatapipelinesException
import java.util.Base64

/** Validated, metadata-stripped PNG logo branding value (#1354 A1, B §4). */
class VerifiedBranding(
    val alt: String,
    private val content: ByteArray,
    val width: Int,
    val height: Int,
    val sha256Hex: String,
) {
    val bytes: ByteArray get() = content.copyOf()
    val size: Int get() = content.size
}

/**
 * Validates branding `{alt, png_base64}` before decoding (B §4, §8, A1):
 * - Encoded ceiling: exact 349,528 base64 characters (`413 page.limit_exceeded` before decode).
 * - Strict canonical standard Base64 alphabet and padding (`400 page.invalid_asset` on malformed padding/chars).
 * - Decoded ceiling: exact 262,144 bytes (`413 page.limit_exceeded`).
 * - PNG signature, <= 1024x1024 dimensions, and ImageIO pixel re-encode via [PngImages.verify].
 */
object PagesBrandingValidator {
    const val MAX_ENCODED_CHARS: Int = 349_528
    const val MAX_DECODED_BYTES: Int = PngImages.MAX_BYTES
    const val MAX_ALT_LENGTH: Int = 200
    const val SETTING_NAME: String = "max-branding-bytes"

    private const val BASE64_QUANTUM: Int = 4
    private val STRICT_BASE64 = Regex("^[A-Za-z0-9+/]+={0,2}$")

    @Suppress("ReturnCount")
    fun validate(
        alt: String,
        pngBase64: String,
    ): VerifiedBranding {
        val trimmedAlt = requireValidAlt(alt)
        if (pngBase64.length > MAX_ENCODED_CHARS) {
            throw limitExceeded("Encoded branding PNG exceeds $MAX_ENCODED_CHARS characters")
        }
        val decoded = decodeStrictBase64(pngBase64)
        if (decoded.size > MAX_DECODED_BYTES) {
            throw limitExceeded("Decoded branding PNG exceeds $MAX_DECODED_BYTES bytes")
        }
        return when (val result = PngImages.verify(decoded)) {
            is PngResult.Verified -> {
                VerifiedBranding(
                    alt = trimmedAlt,
                    content = result.png.bytes,
                    width = result.png.width,
                    height = result.png.height,
                    sha256Hex = result.png.sha256Hex,
                )
            }

            is PngResult.Refused -> {
                mapRefusal(result.reason)
            }
        }
    }

    private fun requireValidAlt(alt: String): String {
        val trimmedAlt = alt.trim()
        if (trimmedAlt.isEmpty() || trimmedAlt.length > MAX_ALT_LENGTH) {
            throw DatapipelinesException(
                PagesErrorCodes.PAGE_INVALID_REQUEST,
                "Branding alt text must be 1 to $MAX_ALT_LENGTH characters",
                mapOf("field" to "alt"),
            )
        }
        return trimmedAlt
    }

    private fun decodeStrictBase64(encoded: String): ByteArray {
        val validSyntax = encoded.isNotEmpty() && encoded.length % BASE64_QUANTUM == 0 && STRICT_BASE64.matches(encoded)
        val decoded = if (validSyntax) runCatching { Base64.getDecoder().decode(encoded) }.getOrNull() else null
        // Canonical re-encode rejects non-zero trailing padding bits or misplaced '=' characters.
        if (decoded == null || Base64.getEncoder().encodeToString(decoded) != encoded) {
            throw invalidAsset("Invalid base64 encoding for branding PNG")
        }
        return decoded
    }

    private fun mapRefusal(reason: PngRefusal): Nothing =
        when (reason) {
            PngRefusal.TOO_LARGE -> throw limitExceeded("Branding PNG exceeds $MAX_DECODED_BYTES bytes")
            PngRefusal.NOT_PNG, PngRefusal.TOO_MANY_PIXELS, PngRefusal.UNREADABLE -> throw invalidAsset("Invalid branding PNG: $reason")
        }

    private fun limitExceeded(message: String): DatapipelinesException =
        DatapipelinesException(
            PagesErrorCodes.PAGE_LIMIT_EXCEEDED,
            message,
            mapOf("setting" to SETTING_NAME),
        )

    private fun invalidAsset(message: String): DatapipelinesException =
        DatapipelinesException(
            PagesErrorCodes.PAGE_INVALID_ASSET,
            message,
            mapOf("field" to "png_base64"),
        )
}

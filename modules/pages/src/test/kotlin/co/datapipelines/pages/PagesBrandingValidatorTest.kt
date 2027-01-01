package co.datapipelines.pages

import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.Base64
import java.util.zip.CRC32
import javax.imageio.ImageIO

/**
 * Unit tests for [PagesBrandingValidator] (#1354 A2, B 236): exact base64 char cap (349,528),
 * canonical Base64 padding, 262,144 decoded byte cap, PNG magic/dimension checks, and ImageIO metadata stripping.
 */
class PagesBrandingValidatorTest {
    @Test
    fun `valid PNG with tEXt metadata chunk is re-encoded and metadata is stripped`() {
        val pngWithMeta = injectTextChunk(makePng(16, 16), "Comment", "secret-exif-marker-1354")
        String(pngWithMeta, Charsets.ISO_8859_1) shouldBe
            String(pngWithMeta, Charsets.ISO_8859_1).also {
                require(it.contains("secret-exif-marker-1354"))
            }

        val b64 = Base64.getEncoder().encodeToString(pngWithMeta)
        val verified = PagesBrandingValidator.validate("Site logo", b64)

        verified.alt shouldBe "Site logo"
        verified.width shouldBe 16
        verified.height shouldBe 16
        verified.size shouldBeLessThanOrEqual PagesBrandingValidator.MAX_DECODED_BYTES
        String(verified.bytes, Charsets.ISO_8859_1) shouldNotContain "secret-exif-marker-1354"
    }

    @Test
    fun `base64 length one char over 349528 refuses 413 page limit_exceeded before decode`() {
        val overCap = "A".repeat(PagesBrandingValidator.MAX_ENCODED_CHARS + 1)
        val ex = shouldThrow<DatapipelinesException> { PagesBrandingValidator.validate("Logo", overCap) }
        ex.code shouldBe PagesErrorCodes.PAGE_LIMIT_EXCEEDED
    }

    @Test
    fun `base64 length exactly 349528 passes char check and reaches decode validation`() {
        val exactCap = "A".repeat(PagesBrandingValidator.MAX_ENCODED_CHARS)
        val ex = shouldThrow<DatapipelinesException> { PagesBrandingValidator.validate("Logo", exactCap) }
        // 349,528 valid base64 chars decodes to 262,146 bytes (> 262,144) or non-PNG, never char-cap failure
        // Verify a 262,144-byte payload (349,528 chars with '==' padding) passes decoded byte cap and fails only on PNG magic.
        val exactBytes = ByteArray(PagesBrandingValidator.MAX_DECODED_BYTES)
        val exactB64 = Base64.getEncoder().encodeToString(exactBytes)
        exactB64.length shouldBe PagesBrandingValidator.MAX_ENCODED_CHARS
        val pngEx = shouldThrow<DatapipelinesException> { PagesBrandingValidator.validate("Logo", exactB64) }
        pngEx.code shouldBe PagesErrorCodes.PAGE_INVALID_ASSET
        ex.code shouldBe PagesErrorCodes.PAGE_LIMIT_EXCEEDED
    }

    @Test
    fun `non-canonical or malformed base64 padding refuses 400 page invalid_asset`() {
        val valid = Base64.getEncoder().encodeToString(makePng(4, 4))
        val unpadded = valid.trimEnd('=')
        if (unpadded != valid) {
            shouldThrow<DatapipelinesException> { PagesBrandingValidator.validate("Logo", unpadded) }
                .code shouldBe PagesErrorCodes.PAGE_INVALID_ASSET
        }
        // Non-canonical trailing bits before '=' padding: "AB==" has non-zero low bits.
        shouldThrow<DatapipelinesException> { PagesBrandingValidator.validate("Logo", "AB==") }
            .code shouldBe PagesErrorCodes.PAGE_INVALID_ASSET
        shouldThrow<DatapipelinesException> { PagesBrandingValidator.validate("Logo", "not*valid!base64") }
            .code shouldBe PagesErrorCodes.PAGE_INVALID_ASSET
    }

    @Test
    fun `over-dimension PNG refuses 400 page invalid_asset and blank alt refuses 400 page invalid_request`() {
        val tooWide = Base64.getEncoder().encodeToString(makePng(1025, 1))
        shouldThrow<DatapipelinesException> { PagesBrandingValidator.validate("Logo", tooWide) }
            .code shouldBe PagesErrorCodes.PAGE_INVALID_ASSET

        val ok = Base64.getEncoder().encodeToString(makePng(4, 4))
        shouldThrow<DatapipelinesException> { PagesBrandingValidator.validate("   ", ok) }
            .code shouldBe PagesErrorCodes.PAGE_INVALID_REQUEST
    }

    private fun makePng(
        width: Int,
        height: Int,
    ): ByteArray {
        val img = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        val out = ByteArrayOutputStream()
        ImageIO.write(img, "png", out)
        return out.toByteArray()
    }

    private fun injectTextChunk(
        png: ByteArray,
        keyword: String,
        value: String,
    ): ByteArray {
        // Insert a tEXt chunk immediately before IEND (last 12 bytes).
        val data = keyword.toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0) + value.toByteArray(Charsets.ISO_8859_1)
        val type = "tEXt".toByteArray(Charsets.US_ASCII)
        val crc =
            CRC32().apply {
                update(type)
                update(data)
            }
        val chunk =
            ByteBuffer
                .allocate(12 + data.size)
                .putInt(data.size)
                .put(type)
                .put(data)
                .putInt(crc.value.toInt())
                .array()
        return png.copyOfRange(0, png.size - 12) + chunk + png.copyOfRange(png.size - 12, png.size)
    }
}

package co.datapipelines.auth

import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.security.MessageDigest
import java.util.Base64
import java.util.HexFormat

/** Verifies the SVG the ceremony serves through an independent QR detector and decoder. */
class MfaQrCodeTest {
    @Test
    fun `renders otpauth URI as base64 SVG data URI with no scripts or external links`() {
        val uri = TotpEngine.otpauthUri("member@example.test", TotpEngine.generateBase32Seed())
        val svg = renderSvg(uri)

        svg.startsWith("<svg xmlns=\"http://www.w3.org/2000/svg\"") shouldBe true
        svg.contains("<path d=\"") shouldBe true
        svg.endsWith("</svg>") shouldBe true
        svg.contains("<script", ignoreCase = true) shouldBe false
        val svgWithoutXmlns = svg.replace("xmlns=\"http://www.w3.org/2000/svg\"", "")
        svgWithoutXmlns.contains("http://", ignoreCase = true) shouldBe false
        svgWithoutXmlns.contains("https://", ignoreCase = true) shouldBe false
        svg.contains("<style", ignoreCase = true) shouldBe false
        assertDecoded(uri, svg)
    }

    @Test
    fun `decodes the 177-character account's provisioning URI`() {
        val email = "a".repeat(60) + "@" + "b".repeat(55) + "." + "c".repeat(55) + ".test"
        email.length shouldBe 177
        val uri = TotpEngine.otpauthUri(email, TotpEngine.generateBase32Seed())
        uri.length shouldBe 303

        assertDecoded(uri, renderSvg(uri))
    }

    @Test
    fun `decodes a URI with all 254 account octets percent-encoded`() {
        val email = "é".repeat(127)
        email.toByteArray().size shouldBe 254
        val uri = TotpEngine.otpauthUri(email, TotpEngine.generateBase32Seed())
        uri.length shouldBe 886

        assertDecoded(uri, renderSvg(uri))
    }

    @Test
    fun `decodes both byte capacity boundaries of every supported version`() {
        val seen = mutableSetOf<Int>()
        CAPACITIES.forEachIndexed { index, maximum ->
            val minimum = if (index == 0) 0 else CAPACITIES[index - 1] + 1
            val expectedDimension = 29 + index * 4
            for (length in listOf(minimum, maximum)) {
                val text = "a".repeat(length)
                val svg = renderSvg(text)
                val dimension = dimension(svg)
                dimension shouldBe expectedDimension
                svg.contains("width=\"${dimension * 3}\" height=\"${dimension * 3}\"") shouldBe true
                seen += dimension
                assertDecoded(text, svg)
            }
        }
        seen shouldBe (29..109 step 4).toSet()
    }

    @Test
    fun `one byte past the largest symbol has no image`() {
        (MfaQrCode.toSvgDataUri("a".repeat(CAPACITIES.last() + 1)) == null) shouldBe true
        // Also exercises UTF-8 overflow with a UTF-16 length that passes the early bound.
        (MfaQrCode.toSvgDataUri("é".repeat((CAPACITIES.last() + 1) / 2)) == null) shouldBe true
    }

    private fun renderSvg(text: String): String {
        val uri = checkNotNull(MfaQrCode.toSvgDataUri(text)) { "No image for ${fingerprint(text)}" }
        uri.startsWith(DATA_PREFIX) shouldBe true
        return Base64.getDecoder().decode(uri.removePrefix(DATA_PREFIX)).toString(Charsets.UTF_8)
    }

    private fun dimension(svg: String): Int =
        checkNotNull(VIEW_BOX.find(svg)) { "QR SVG is missing its square viewBox" }.groupValues[1].toInt()

    private fun assertDecoded(
        expected: String,
        svg: String,
    ) {
        val decoded = decode(svg)
        if (expected != decoded) {
            throw AssertionError("QR payload mismatch: expected ${fingerprint(expected)}, decoded ${fingerprint(decoded)}")
        }
    }

    private fun decode(svg: String): String? {
        val dimension = dimension(svg)
        val width = dimension * PIXELS_PER_MODULE
        val pixels = IntArray(width * width) { WHITE }
        for (square in MODULE.findAll(svg)) {
            val x = square.groupValues[1].toInt()
            val y = square.groupValues[2].toInt()
            (x in 4 until dimension - 4 && y in 4 until dimension - 4) shouldBe true
            for (row in y * PIXELS_PER_MODULE until (y + 1) * PIXELS_PER_MODULE) {
                val start = row * width + x * PIXELS_PER_MODULE
                pixels.fill(BLACK, start, start + PIXELS_PER_MODULE)
            }
        }
        val bitmap = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(width, width, pixels)))
        return try {
            QRCodeReader().decode(bitmap).text
        } catch (_: ReaderException) {
            null
        }
    }

    private fun fingerprint(text: String?): String {
        if (text == null) return "no symbol"
        val bytes = text.toByteArray(Charsets.UTF_8)
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        return "${bytes.size} bytes, SHA-256 $digest"
    }

    companion object {
        private const val DATA_PREFIX = "data:image/svg+xml;base64,"
        private const val PIXELS_PER_MODULE = 5
        private const val WHITE = 0xFFFFFF
        private const val BLACK = 0x000000
        private val VIEW_BOX = Regex("""viewBox="0 0 (\d+) \1"""")
        private val MODULE = Regex("""M(\d+),(\d+)h1v1h-1z""")

        // ISO/IEC 18004:2006 Annex N, byte mode level L, versions 1 to 21.
        private val CAPACITIES =
            listOf(17, 32, 53, 78, 106, 134, 154, 192, 230, 271, 321, 367, 425, 458, 520, 586, 644, 718, 792, 858, 929)
    }
}

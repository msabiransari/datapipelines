package co.datapipelines.auth

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import org.junit.jupiter.api.Test
import java.util.Base64

/**
 * Unit tests for [MfaQrCode] (#1237): data URI framing, pure SVG output, and absence of scripts
 * or external resource links.
 */
class MfaQrCodeTest {
    @Test
    fun `renders otpauth URI as base64 SVG data URI with no scripts or external links`() {
        val seed = TotpEngine.generateBase32Seed()
        val uri = TotpEngine.otpauthUri("member@example.com", seed)

        val dataUri = MfaQrCode.toSvgDataUri(uri)

        dataUri shouldStartWith "data:image/svg+xml;base64,"
        val svg = String(Base64.getDecoder().decode(dataUri.removePrefix("data:image/svg+xml;base64,")), Charsets.UTF_8)
        svg shouldStartWith "<svg xmlns=\"http://www.w3.org/2000/svg\""
        svg shouldContain "<path d=\""
        svg.endsWith("</svg>") shouldBe true
        svg.lowercase() shouldNotContain "<script"
        val svgWithoutXmlns = svg.replace("xmlns=\"http://www.w3.org/2000/svg\"", "")
        svgWithoutXmlns.lowercase() shouldNotContain "http://"
        svgWithoutXmlns.lowercase() shouldNotContain "https://"
    }
}

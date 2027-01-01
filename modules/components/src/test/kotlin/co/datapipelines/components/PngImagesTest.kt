package co.datapipelines.components

import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import javax.imageio.ImageIO

/** Branding PNGs (B lines 91, 500): signature, size and dimension bounds, decode and re-encode, hash of the served bytes. */
class PngImagesTest {
    private fun png(
        width: Int,
        height: Int,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        ImageIO.write(BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB), "png", out)
        return out.toByteArray()
    }

    @Test
    fun `the bundled logo is the verified re-encoding of the web brand mark`() {
        val bundled = BundledLogo.png
        bundled.width shouldBe 192
        bundled.height shouldBe 192
        val source = Files.readAllBytes(Path.of("../web/src/main/resources/static/site/brand/android-chrome-192.png"))
        val reencoded = PngImages.verify(source).shouldBeInstanceOf<PngResult.Verified>().png
        reencoded.bytes.contentEquals(bundled.bytes) shouldBe true
        bundled.sha256Hex shouldBe MessageDigest.getInstance("SHA-256").digest(bundled.bytes).joinToString("") { "%02x".format(it) }
        PngImages
            .verify(bundled.bytes)
            .shouldBeInstanceOf<PngResult.Verified>()
            .png.bytes
            .contentEquals(bundled.bytes) shouldBe true
    }

    @Test
    fun `a PNG at the side limit is accepted and one pixel more is refused`() {
        PngImages.verify(png(PngImages.MAX_SIDE, 1)).shouldBeInstanceOf<PngResult.Verified>()
        PngImages.verify(png(PngImages.MAX_SIDE + 1, 1)) shouldBe PngResult.Refused(PngRefusal.TOO_MANY_PIXELS)
    }

    @Test
    fun `non-PNG, oversized and truncated bytes are refused`() {
        PngImages.verify("GIF89a".toByteArray()) shouldBe PngResult.Refused(PngRefusal.NOT_PNG)
        PngImages.verify(ByteArray(PngImages.MAX_BYTES + 1)) shouldBe PngResult.Refused(PngRefusal.TOO_LARGE)
        val truncated = png(4, 4).copyOf(40)
        (PngImages.verify(truncated) is PngResult.Refused) shouldBe true
    }

    @Test
    fun `the data URL encodes exactly the verified bytes`() {
        val verified = PngImages.verify(png(2, 2)).shouldBeInstanceOf<PngResult.Verified>().png
        val encoded = verified.dataUrl.removePrefix("data:image/png;base64,")
        java.util.Base64
            .getDecoder()
            .decode(encoded)
            .contentEquals(verified.bytes) shouldBe true
    }
}

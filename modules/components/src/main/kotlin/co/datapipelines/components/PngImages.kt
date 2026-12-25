package co.datapipelines.components

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import javax.imageio.ImageIO

/** A logo that passed [PngImages.verify]: re-encoded bytes with no metadata, their size and their SHA-256. */
class VerifiedPng internal constructor(
    private val content: ByteArray,
    val width: Int,
    val height: Int,
) {
    /** A copy of the served bytes. */
    val bytes: ByteArray get() = content.copyOf()

    /** The number of served bytes. */
    val size: Int get() = content.size

    /** Lower-case hexadecimal SHA-256 of the served bytes. */
    val sha256Hex: String = MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it) }

    /** `data:image/png;base64,...` of the served bytes, for the isolated sample document. */
    val dataUrl: String get() = "data:image/png;base64," + Base64.getEncoder().encodeToString(content)
}

/** Why an uploaded logo was refused (behavior record §8: `page.invalid_asset`). */
enum class PngRefusal {
    NOT_PNG,
    TOO_LARGE,
    TOO_MANY_PIXELS,
    UNREADABLE,
}

/** The outcome of [PngImages.verify]. */
sealed interface PngResult {
    data class Verified(
        val png: VerifiedPng,
    ) : PngResult

    data class Refused(
        val reason: PngRefusal,
    ) : PngResult
}

/**
 * Logo bytes as behavior record §4 and §8 admit them: PNG only, at most [MAX_BYTES] and [MAX_SIDE] pixels a side,
 * decoded and re-encoded so that no chunk but the pixels survives. The served bytes are the re-encoded ones.
 */
object PngImages {
    const val MAX_BYTES: Int = 256 * 1024
    const val MAX_SIDE: Int = 1024

    private val SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)

    /** Verifies and re-encodes [bytes]. */
    fun verify(bytes: ByteArray): PngResult {
        if (bytes.size > MAX_BYTES) return PngResult.Refused(PngRefusal.TOO_LARGE)
        if (bytes.size < SIGNATURE.size || !bytes.copyOf(SIGNATURE.size).contentEquals(SIGNATURE)) {
            return PngResult.Refused(PngRefusal.NOT_PNG)
        }
        return try {
            decode(bytes)
        } catch (_: IOException) {
            PngResult.Refused(PngRefusal.UNREADABLE)
        } catch (_: IllegalArgumentException) {
            PngResult.Refused(PngRefusal.UNREADABLE)
        }
    }

    private fun decode(bytes: ByteArray): PngResult {
        val reader = ImageIO.getImageReadersByFormatName("png").next()
        try {
            ImageIO.createImageInputStream(ByteArrayInputStream(bytes)).use { input ->
                reader.setInput(input, true, true)
                // The header's dimensions, before any pixel is decoded.
                if (reader.getWidth(0) > MAX_SIDE || reader.getHeight(0) > MAX_SIDE) {
                    return PngResult.Refused(PngRefusal.TOO_MANY_PIXELS)
                }
                val image = reader.read(0) ?: return PngResult.Refused(PngRefusal.UNREADABLE)
                val out = ByteArrayOutputStream()
                if (!ImageIO.write(image, "png", out)) return PngResult.Refused(PngRefusal.UNREADABLE)
                return PngResult.Verified(VerifiedPng(out.toByteArray(), image.width, image.height))
            }
        } finally {
            reader.dispose()
        }
    }
}

/**
 * The bundled DP logo a page shows when its site has no verified branding. Its packaged bytes are the re-encoding of
 * the product's 192 by 192 brand mark, so rendering needs no other module.
 */
object BundledLogo {
    /** The archive path of the bundled bytes. */
    const val RESOURCE: String = PagesTemplates.ROOT + "brand/logo.png"

    /** The verified bundled logo. */
    val png: VerifiedPng by lazy {
        val raw =
            BundledLogo::class.java.getResourceAsStream(RESOURCE)?.use { it.readBytes() }
                ?: error("The bundled logo is missing from the components archive")
        when (val result = PngImages.verify(raw)) {
            is PngResult.Verified -> result.png
            is PngResult.Refused -> error("The bundled logo fails its own verification: ${result.reason}")
        }
    }
}

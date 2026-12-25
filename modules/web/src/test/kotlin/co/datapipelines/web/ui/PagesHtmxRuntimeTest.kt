package co.datapipelines.web.ui

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.URL
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/**
 * The Pages runtime asset is Web's one shipped htmx file (#1347, I line 75): compared byte for byte with an
 * independent read of the tracked resource, and its digest recomputed here rather than trusted.
 */
class PagesHtmxRuntimeTest {
    private val shipped: Path = Path.of("src/main/resources").resolve(PagesHtmxRuntime.RESOURCE)

    @Test
    fun `the provider returns the shipped htmx bytes and their SHA-256`() {
        val expected = Files.readAllBytes(shipped)
        val asset = PagesHtmxRuntime().runtime()

        asset.bytes.contentEquals(expected) shouldBe true
        asset.sha256Hex shouldBe MessageDigest.getInstance("SHA-256").digest(expected).joinToString("") { "%02x".format(it) }
        asset.path() shouldBe "/_pages/runtime/${asset.sha256Hex}.js"
    }

    @Test
    fun `a classpath without the runtime file refuses instead of serving nothing`() {
        val empty = URLClassLoader(arrayOf<URL>(), null)

        assertThrows<IllegalStateException> { PagesHtmxRuntime(empty).runtime() }
    }
}

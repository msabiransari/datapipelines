package co.datapipelines.locale.packaged

import co.datapipelines.locale.MessageCatalog
import co.datapipelines.locale.MessageCatalogs
import co.datapipelines.locale.PresentationCallError
import co.datapipelines.locale.TextDirection
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.net.JarURLConnection
import java.net.URI
import java.nio.file.Path
import java.util.Locale
import java.util.jar.JarFile
import kotlin.io.path.toPath

/**
 * A consumer of the built JAR. Its classpath holds that archive and the libraries the module resolves; the module's
 * own class and resource directories are off it, so what passes here is what a consuming module gets.
 */
class PackagedCatalogTest {
    private val archive: Path = Path.of(checkNotNull(System.getProperty("locale.archive")) { "locale.archive is unset" }).toRealPath()

    @Test
    fun `the loader and the three resources come out of the built archive`() {
        withClue("where the loader's class came from") {
            real(
                MessageCatalogs::class.java.protectionDomain.codeSource.location
                    .toURI(),
            ) shouldBe archive
        }
        for (name in FILES) {
            val copies =
                MessageCatalogs::class.java.classLoader
                    .getResources("$DIRECTORY/$name")
                    .toList()
            withClue("where $name came from: $copies") {
                val connection = copies.single().openConnection().shouldBeInstanceOf<JarURLConnection>()
                real(connection.jarFileURL.toURI()) shouldBe archive
            }
        }
    }

    @Test
    fun `the archive's message directory holds exactly the manifest and the two packs`() {
        val files =
            JarFile(archive.toFile()).use { jar ->
                jar
                    .entries()
                    .toList()
                    .filter { !it.isDirectory && it.name.startsWith("$DIRECTORY/") }
                    .map { it.name.removePrefix("$DIRECTORY/") }
            }
        files shouldContainExactlyInAnyOrder FILES
    }

    @Test
    fun `the packaged packs load in both languages and leave the JVM's default locale alone`() {
        val before = Locale.getDefault()
        before.toLanguageTag() shouldBe "ar-EG"

        val english = MessageCatalogs.forLocale(Locale.forLanguageTag("en-US"))
        english.direction shouldBe TextDirection.LTR
        english.texts() shouldBe listOf("Yes", "No", "No value")
        val arabic = MessageCatalogs.forLocale(Locale.forLanguageTag("ar-AE"))
        arabic.direction shouldBe TextDirection.RTL
        arabic.texts() shouldBe
            listOf("\u0646\u0639\u0645", "\u0644\u0627", "\u0644\u0627 \u062A\u0648\u062C\u062F \u0642\u064A\u0645\u0629")
        shouldThrow<PresentationCallError> { MessageCatalogs.forLocale(before) }

        Locale.getDefault() shouldBe before
    }

    private fun MessageCatalog.texts(): List<String> = listOf("value.true", "value.false", "value.empty").map { message(key(it)) }

    private fun real(uri: URI): Path = uri.toPath().toRealPath()

    private companion object {
        const val DIRECTORY = "co/datapipelines/locale/messages"
        val FILES = listOf("manifest.json", "en-US.json", "ar-AE.json")
    }
}

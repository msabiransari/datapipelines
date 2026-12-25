package co.datapipelines.styles

import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import org.junit.jupiter.api.Test
import java.security.MessageDigest
import java.util.Base64

/** The five packaged sheets: their bytes, their hash sources and the tokens they declare. */
class PagesStylesheetsTest {
    @Test
    fun `there are exactly four theme sheets and the status sheet, each with a distinct hash`() {
        PagesStylesheets.all shouldHaveSize 5
        PagesStylesheets.all.map { it.name } shouldBe
            listOf(
                "theme-light-ocean.css",
                "theme-light-neutral.css",
                "theme-dark-ocean.css",
                "theme-dark-neutral.css",
                "status.css",
            )
        PagesStylesheets.hashSources.toSet() shouldHaveSize 5
    }

    @Test
    fun `each hash source is the SHA-256 of the exact packaged bytes, computed independently`() {
        for (sheet in PagesStylesheets.all) {
            val stream = requireNotNull(javaClass.getResourceAsStream(PagesStylesheets.ROOT + sheet.name)) { sheet.name }
            val raw = stream.use { it.readBytes() }
            val expected = "'sha256-" + Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(raw)) + "'"
            withClue(sheet.name) {
                sheet.hashSource shouldBe expected
                sheet.bytes.contentEquals(raw) shouldBe true
            }
        }
    }

    @Test
    fun `a sheet can be inlined unmodified in a style element`() {
        for (sheet in PagesStylesheets.all) {
            withClue(sheet.name) {
                sheet.text shouldNotContain "<"
                sheet.text shouldNotContain "\r"
                sheet.text.all { it.code in 0x20..0x7e || it == '\n' } shouldBe true
            }
        }
    }

    @Test
    fun `every sheet declares exactly its theme's tokens on root`() {
        val pairs =
            ThemePreset.entries.flatMap { preset -> ThemeAccent.entries.map { Theme(preset, it) } }.map {
                PagesStylesheets.theme(it) to ThemeTokens.of(it)
            } + (PagesStylesheets.status to ThemeTokens.status)
        for ((sheet, tokens) in pairs) {
            withClue(sheet.name) { declaredTokens(sheet.text) shouldBe tokens }
        }
    }

    @Test
    fun `a sheet sets no colour outside its token block`() {
        for (sheet in PagesStylesheets.all) {
            val rules = sheet.text.substringAfter("}\n")
            withClue(sheet.name) {
                Regex("#[0-9a-fA-F]{3,8}\\b").find(rules) shouldBe null
                sheet.text.lines().first() shouldStartWith "/* DP Pages"
            }
        }
    }

    @Test
    fun `the wire names round-trip and the default accent is neutral`() {
        ThemePreset.entries.forEach { ThemePreset.fromWire(it.wire) shouldBe it }
        ThemeAccent.entries.forEach { ThemeAccent.fromWire(it.wire) shouldBe it }
        ThemePreset.fromWire("sepia") shouldBe null
        ThemeAccent.fromWire("Ocean") shouldBe null
        Theme(ThemePreset.DARK).accent shouldBe ThemeAccent.NEUTRAL
        PagesStylesheets.theme(Theme(ThemePreset.DARK, ThemeAccent.OCEAN)).sha256Hex.length shouldBe 64
    }

    private fun declaredTokens(css: String): Map<String, String> {
        val block = css.substringAfter(":root{").substringBefore("}")
        return block.split(';').filter { it.isNotBlank() }.associate { it.substringBefore(':') to it.substringAfter(':') }
    }
}

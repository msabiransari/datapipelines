package co.datapipelines.locale

import co.datapipelines.locale.PackFixtures.ARABIC
import co.datapipelines.locale.PackFixtures.ENGLISH
import co.datapipelines.locale.PackFixtures.MANIFEST
import co.datapipelines.locale.PackFixtures.problems
import co.datapipelines.typesystem.SupportedPresentationLocales
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createDirectory
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeText

class LocalePacksTest {
    @Test
    fun `the shipped and the synthetic packs are valid, one catalog for each supported tag`() {
        for (files in listOf(PackFixtures.shipped, PackFixtures.synthetic)) {
            LocalePacks.load { files[it]?.toByteArray() }.keys.toList() shouldContainExactly SupportedPresentationLocales.tags
        }
    }

    @Test
    fun `every problem is reported together, each with its file and key`() {
        val found =
            problems(
                PackFixtures.synthetic +
                    mapOf(
                        ENGLISH to PackFixtures.synthetic.getValue(ENGLISH).replace("fixture.ready", "fixture.unknown"),
                        ARABIC to PackFixtures.synthetic.getValue(ARABIC).replace("{place}", "{somewhere}"),
                    ),
            )
        found shouldContainExactly
            listOf(
                "en-US.json: key 'fixture.ready' is missing",
                "en-US.json: key 'fixture.unknown' is not declared in the manifest",
                "ar-AE.json: key 'fixture.moved' uses the undeclared placeholder {somewhere}",
                "ar-AE.json: key 'fixture.moved' does not use the declared argument {place}",
            )
        val error = shouldThrow<LocalePackException> { LocalePacks.load { null } }
        error.problems shouldContainExactly listOf("$MANIFEST: is missing", "$ENGLISH: is missing", "$ARABIC: is missing")
        error.message shouldContain "  - $ARABIC: is missing"
    }

    @Test
    fun `a supported tag without a direction and a plural rule is refused`() {
        val files = PackFixtures.synthetic
        shouldThrow<LocalePackException> {
            LocalePacks.load(tags = SupportedPresentationLocales.tags + "fr-FR") { files[it]?.toByteArray() }
        }.problems shouldContainExactly listOf("fr-FR: is a supported tag without a direction and a plural rule")
    }

    @Test
    fun `an already-parsed catalog meets the same contract`() {
        val manifest = listOf(ManifestEntry("fixture.rows", MessageKind.PLURAL, emptySet(), "fixture"))
        val messages = mapOf("fixture.rows" to ParsedMessage.Branches(mapOf("one" to "{count}")))
        shouldThrow<LocalePackException> { LocalePacks.catalog(ParsedCatalog(PresentationPack.EN_US, manifest, messages)) }
            .problems shouldContainExactly listOf("en-US.json: key 'fixture.rows' is missing the plural category 'other'")
    }

    @Nested
    inner class Json {
        @Test
        fun `a duplicate member is refused by name, in a pack, in a plural message and in the manifest`() {
            english(""""fixture.ready": "Ready"""", """"fixture.ready": "Ready", "fixture.ready": "Set"""").single() shouldContain
                "Duplicate field 'fixture.ready'"
            english(""""one": "one row"""", """"one": "one row", "one": "1 row"""").single() shouldContain "Duplicate field 'one'"
            problems(MANIFEST, """[{"key":"a","key":"b","kind":"plain","arguments":[],"family":"f"}]""").single() shouldContain
                "Duplicate field 'key'"
        }

        @Test
        fun `a file that is not one UTF-8 JSON document is refused`() {
            for (text in listOf("{", "{} {}", "{} x", "\uFEFF{}", "{'fixture.ready': 'Ready'}")) {
                withClue(text) { problems(ENGLISH, text).single() shouldStartWith "en-US.json: is not valid JSON" }
            }
            val latin1 = "\"\u00E9\"".toByteArray(Charsets.ISO_8859_1)
            shouldThrow<LocalePackException> {
                LocalePacks.load { if (it == ENGLISH) latin1 else PackFixtures.synthetic[it]?.toByteArray() }
            }.problems.single() shouldStartWith "en-US.json: is not valid UTF-8"
        }

        @Test
        fun `a pack that is not an object, and a manifest that is not an array, are refused`() {
            for (text in listOf("[]", "\"text\"", "null", "1", "")) {
                withClue(text) { problems(ENGLISH, text) shouldContainExactly listOf("en-US.json: must be a JSON object of messages") }
            }
            problems(MANIFEST, "{}") shouldContainExactly listOf("manifest.json: must be a JSON array of message entries")
        }

        @Test
        fun `a message that is neither a string nor an object of strings is refused`() {
            for (value in listOf("null", "true", "7", "[]", """["Ready"]""", """{"other": 1}""", """{"other": {"other": "x"}}""")) {
                withClue(value) {
                    english("\"Ready\"", value) shouldContainExactly
                        listOf("en-US.json: key 'fixture.ready' must be a string, or an object of strings by plural category")
                }
            }
        }
    }

    @Nested
    inner class Manifest {
        @Test
        fun `an entry holds exactly the four members`() {
            val members = "must be an object with exactly the members [key, kind, arguments, family]"
            for (entry in listOf(
                "\"value.true\"",
                "{}",
                """{"key":"a","kind":"plain","arguments":[]}""",
                """{"key":"a","kind":"plain","arguments":[],"family":"f","note":"x"}""",
            )) {
                withClue(entry) { problems(MANIFEST, "[$entry]") shouldContainExactly listOf("manifest.json: entry 0 $members") }
            }
        }

        @Test
        fun `a key and a family are non-blank strings`() {
            for (bad in listOf("\"\"", "\" \"", "null", "7")) {
                withClue(bad) {
                    problems(MANIFEST, """[{"key":$bad,"kind":"plain","arguments":[],"family":"f"}]""").single() shouldContain
                        "entry 0 needs a 'key' that is a non-blank string"
                    problems(MANIFEST, """[{"key":"a","kind":"plain","arguments":[],"family":$bad}]""").single() shouldContain
                        "entry 0 ('a') needs a 'family' that is a non-blank string"
                }
            }
        }

        @Test
        fun `a kind is plain or plural`() {
            for (bad in listOf("\"PLAIN\"", "\"select\"", "null", "[]")) {
                withClue(bad) {
                    problems(MANIFEST, """[{"key":"a","kind":$bad,"arguments":[],"family":"f"}]""").single() shouldContain
                        "entry 0 ('a') needs a 'kind' that is one of [plain, plural]"
                }
            }
        }

        @Test
        fun `arguments are distinct placeholder names, and count is reserved`() {
            val names = listOf("", "1a", "a-b", "\u00E9", "{a}", "count").map { "[\"$it\"]" }
            for (bad in names + listOf("null", "\"a\"", "{}", "[1]", """["a","a"]""")) {
                withClue(bad) {
                    problems(MANIFEST, """[{"key":"a","kind":"plural","arguments":$bad,"family":"f"}]""").single() shouldContain
                        "entry 0 ('a') needs 'arguments' that are distinct placeholder names other than 'count'"
                }
            }
        }

        @Test
        fun `a key is declared once`() {
            val entry = """{"key":"fixture.ready","kind":"plain","arguments":[],"family":"f"}"""
            problems(MANIFEST, "[$entry,$entry]") shouldContainExactly
                listOf("manifest.json: key 'fixture.ready' is declared more than once")
        }
    }

    @Nested
    inner class Messages {
        @Test
        fun `a plain key takes text and a plural key takes branches`() {
            english("\"Ready\"", """{"one":"a","other":"b"}""") shouldContainExactly
                listOf("en-US.json: key 'fixture.ready' must be a plain message, as the manifest declares")
            english("""{ "one": "one row", "other": "other {count}" }""", "\"rows\"") shouldContainExactly
                listOf("en-US.json: key 'fixture.rows' must be a plural message, as the manifest declares")
        }

        @Test
        fun `a plural message has every category its language uses, and no other`() {
            val branches = listOf("zero", "one", "two", "few", "many", "other")
            for (category in branches) {
                val rest = (branches - category).joinToString(",") { "\"$it\":\"{count}\"" }
                withClue(category) {
                    arabicRows("{$rest}") shouldContainExactly
                        listOf("ar-AE.json: key 'fixture.rows' is missing the plural category '$category'")
                }
            }
            english(""""one": "one row"""", """"one": "one row", "few": "few"""") shouldContainExactly
                listOf("en-US.json: key 'fixture.rows' has the plural category 'few', which en-US does not use")
        }

        @Test
        fun `a text uses its declared arguments and no other, in every branch`() {
            english("One row in {table}", "One row") shouldContainExactly
                listOf("en-US.json: key 'fixture.rows-in' does not use the declared argument {table} in the plural category 'one'")
            english("other {count}", "other {total}") shouldContainExactly
                listOf("en-US.json: key 'fixture.rows' uses the undeclared placeholder {total} in the plural category 'other'")
            english("{name} moved", "{Name} moved") shouldContainExactlyInAnyOrder
                listOf(
                    "en-US.json: key 'fixture.moved' uses the undeclared placeholder {Name}",
                    "en-US.json: key 'fixture.moved' does not use the declared argument {name}",
                )
        }

        @Test
        fun `a plain text has no count to fill`() {
            english("\"Ready\"", "\"Ready {count}\"") shouldContainExactly
                listOf("en-US.json: key 'fixture.ready' uses the undeclared placeholder {count}")
        }

        @Test
        fun `every brace belongs to a placeholder`() {
            for (text in listOf("{", "}", "{}", "{ a }", "{1a}", "{a-b}", "{a.b}", "{\u00E9}", "{{a}}", "{a", "a}", "}{", "{a, plural}")) {
                withClue(text) {
                    english("\"Ready\"", "\"$text\"") shouldContainExactly
                        listOf("en-US.json: key 'fixture.ready' has a brace that is not part of a {name} placeholder")
                }
            }
            english("one row", "one { row") shouldContainExactly
                listOf("en-US.json: key 'fixture.rows' has a brace that is not part of a {name} placeholder in the plural category 'one'")
        }

        @Test
        fun `a message has a text`() {
            english("\"Ready\"", "\" \"") shouldContainExactly listOf("en-US.json: key 'fixture.ready' has no text")
            english("\"one row\"", "\"\"") shouldContainExactly
                listOf("en-US.json: key 'fixture.rows' has no text in the plural category 'one'")
        }

        private fun arabicRows(branches: String): List<String> {
            val manifest = """[{"key":"fixture.rows","kind":"plural","arguments":[],"family":"fixture"}]"""
            val english = """{"fixture.rows":{"one":"{count}","other":"{count}"}}"""
            return problems(mapOf(MANIFEST to manifest, ENGLISH to english, ARABIC to """{"fixture.rows":$branches}"""))
        }
    }

    @Nested
    inner class BuildCheck {
        @TempDir
        lateinit var root: Path

        @Test
        fun `a directory with the manifest and the two packs passes`() {
            write(PackFixtures.shipped)
            ValidateLocalePacks.validate(root).keys.toList() shouldContainExactly SupportedPresentationLocales.tags
            ValidateLocalePacks.main(arrayOf(root.toString()))
        }

        @Test
        fun `a file or directory beside them is refused`() {
            val directory = write(PackFixtures.shipped)
            directory.resolve("fr-FR.json").writeText("{}")
            directory.resolve("README.md").writeText("x")
            directory.resolve("extra").createDirectory()
            refusals() shouldContainExactly
                listOf("README.md", "extra", "fr-FR.json").map { "$it: is neither the manifest nor the pack of a supported tag" }
        }

        @Test
        fun `a missing pack, manifest or directory is refused`() {
            val directory = write(PackFixtures.shipped)
            directory.resolve(ARABIC).deleteExisting()
            refusals() shouldContainExactly listOf("ar-AE.json: is missing")
            directory.resolve(ARABIC).createDirectory()
            refusals() shouldContainExactly listOf("ar-AE.json: is missing")
            directory.resolve(MANIFEST).deleteExisting()
            refusals() shouldContainExactly listOf("manifest.json: is missing", "ar-AE.json: is missing")
            directory.toFile().deleteRecursively() shouldBe true
            refusals() shouldContainExactly listOf("manifest.json: is missing", "en-US.json: is missing", "ar-AE.json: is missing")
        }

        private fun write(files: Map<String, String>): Path {
            val directory = root.resolve(LocalePacks.DIRECTORY).createDirectories()
            files.forEach { (name, text) -> directory.resolve(name).writeText(text) }
            Files.list(directory).use { it.count() } shouldBe files.size.toLong()
            return directory
        }

        private fun refusals(): List<String> =
            shouldThrow<LocalePackException> { ValidateLocalePacks.main(arrayOf(root.toString())) }.problems
    }

    /** What the synthetic set reports once [old], which the English pack holds exactly once, reads [new]. */
    private fun english(
        old: String,
        new: String,
    ): List<String> {
        val text = PackFixtures.synthetic.getValue(ENGLISH)
        withClue(old) { text.split(old) shouldHaveSize 2 }
        return problems(ENGLISH, text.replace(old, new))
    }
}

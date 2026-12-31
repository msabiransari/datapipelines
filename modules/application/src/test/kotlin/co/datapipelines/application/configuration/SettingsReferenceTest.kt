package co.datapipelines.application.configuration

import co.datapipelines.application.configuration.CatalogFixture.EDITABLE
import co.datapipelines.application.configuration.CatalogFixture.SECRET
import co.datapipelines.application.configuration.CatalogFixture.once
import co.datapipelines.application.configuration.CatalogProblem.Code
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/** The manual's generated sections, the public projection and the build tool that writes and checks the manual. */
class SettingsReferenceTest {
    private val begin = SettingsReferenceRenderer.beginMarker("fixture")
    private val end = SettingsReferenceRenderer.endMarker("fixture")
    private val manual = "# Manual\n\nBefore.\n\n$begin\n\nold text\n\n$end\n\nAfter `| a | b |`.\n"

    private fun rendered(text: String = CatalogFixture.text): List<String> =
        SettingsReferenceRenderer.render(CatalogFixture.load(text), manual).split("\n")

    @Test
    fun `a table keeps its columns and every default kind has its own cell`() {
        val lines = rendered()
        lines.first { it.startsWith("| YAML") } shouldBe "| YAML path | Env var | Default | Description |"
        val rows = lines.filter { it.startsWith("| `") }.associate { row -> row.split(" | ").let { it[0].drop(2) to it[2] } }
        rows shouldBe
            mapOf(
                "`spring.datasource.url`" to "(required)",
                "`datapipelines.fixture.window-days`" to "`14`",
                "`datapipelines.fixture.access-token`" to "(none)",
                "`datapipelines.fixture.wait-seconds`" to "`0`",
                "`datapipelines.fixture.enabled`" to "`false`",
                "`datapipelines.fixture.stance`" to "`relaxed` (`default`); `strict` (`hardened`); (none) (`local`)",
                "`datapipelines.fixture.note`" to "(empty)",
                "`datapipelines.fixture.share`" to "`0.10`",
                "`datapipelines.fixture.members[].name`" to "The order of the list.",
                "`datapipelines.fixture.limits.<name>`" to "`small: 2`, `large: 8`",
            )
        lines shouldContain
            "| `datapipelines.fixture.enabled` | `FIXTURE_ENABLED` or `FIXTURE_ON` | `false` | " +
            "Turns the fixture on. Shown as `on\\|off` in a table cell. |"
    }

    @Test
    fun `each setting has one list item with its example help risk and instructions`() {
        val items = rendered().filter { it.startsWith("- `") }
        items.size shouldBe CatalogFixture.load().settings.size
        items shouldContain
            "- `$EDITABLE`: for example `7` days. A draft edited 10 days ago drops out. To change it: Edit it under Configuration."
        items shouldContain
            "- `$SECRET`: for example `<fixture-token>`. Replace the placeholder. Risk: Whoever holds it can act as the fixture. " +
            "To change it: Issue a new token, then revoke the old one."
        items shouldContain
            "- `datapipelines.fixture.limits.<name>`: for example `{small: 1}`. Small gets 1. To change it: Edit the map and restart."
        items shouldContain
            "- `datapipelines.fixture.members[].name`: for example `[first, second]`. Two members. To change it: Edit the list and restart."
    }

    @Test
    fun `only the marked section changes and a second rendering changes nothing`() {
        val once = SettingsReferenceRenderer.render(CatalogFixture.load(), manual)
        once.substringBefore(begin) shouldBe manual.substringBefore(begin)
        once.substringAfter(end) shouldBe manual.substringAfter(end)
        once shouldNotContain "old text"
        SettingsReferenceRenderer.render(CatalogFixture.load(), once) shouldBe once
    }

    @Test
    fun `markers that do not match the tables one to one are refused`() {
        listOf(
            manual.once("$end\n", ""),
            manual.once("$begin\n", ""),
            "$manual$begin\n$end\n",
            manual.replace("settings fixture", "settings other"),
            "no markers",
        ).forEach { document ->
            val refused = shouldThrow<SettingsCatalogException> { SettingsReferenceRenderer.render(CatalogFixture.load(), document) }
            refused.problems.map { it.code } shouldContainExactly listOf(Code.INVALID_LAYOUT)
        }
    }

    @Test
    fun `the layout places every setting once and a reworded cell states the typed default`() {
        val text = CatalogFixture.text
        val limits = "datapipelines.fixture.limits.<name>: {default: \"`small: 2`, `large: 8`\"}"
        listOf(
            text.once("      - $EDITABLE\n", "") to Code.INVALID_LAYOUT,
            text.once("      - $EDITABLE\n", "      - $EDITABLE\n      - datapipelines.fixture.gone\n") to Code.UNRESOLVED_REFERENCE,
            text.once("      - $EDITABLE\n", "      - $EDITABLE\n      - $EDITABLE\n") to Code.INVALID_FIELD,
            text.once(limits, "datapipelines.fixture.limits.<name>: {default: \"`small: 2`, `large: 80`\"}") to Code.INVALID_LAYOUT,
            text.once(limits, "$EDITABLE: {default: \"`140`\"}") to Code.INVALID_LAYOUT,
            text.once(limits, "$SECRET: {default: \"`x`\"}") to Code.INVALID_LAYOUT,
            text.once(limits, "datapipelines.fixture.gone: {default: \"`x`\"}") to Code.INVALID_LAYOUT,
            text.once(limits, "$EDITABLE: {description: Other.}") to Code.UNKNOWN_FIELD,
            text.once("[key, environment, default, description]", "[environment, key, default, description]") to Code.INVALID_LAYOUT,
            text.once("[key, environment, default, description]", "[key, environment, default]") to Code.INVALID_LAYOUT,
            text.once("[key, environment, default, description]", "[key, environment, default, color]") to Code.INVALID_FIELD,
            text.once("headers: [YAML path,", "headers: [YAML|path,") to Code.INVALID_LAYOUT,
        ).forEach { (plant, code) ->
            val problems = CatalogFixture.refusal(plant)
            withClue(problems) { (code in problems.map { it.code }) shouldBe true }
        }
    }

    @Test
    fun `the projection is ordered and shows only the documented fields`() {
        val projected = SettingsProjection.of(CatalogFixture.load())
        projected.map { it.getValue("key") } shouldContainExactly
            listOf("spring.datasource.url", SECRET, EDITABLE)
                .let { (url, secret, editable) ->
                    listOf("enabled", "limits.<name>", "members[].name", "note", "share", "stance", "wait-seconds")
                        .map { "datapipelines.fixture.$it" } + url + secret + editable
                }
        projected.filter { it["ui_editable"] == true }.map { it["key"] } shouldContainExactly listOf(EDITABLE)
        projected.single { it["key"] == EDITABLE }.keys shouldBe
            setOf(
                "key",
                "version",
                "policy",
                "minimum_reader_version",
                "category",
                "label",
                "description",
                "example",
                "example_help",
                "help_anchor",
                "aliases",
                "type",
                "unit",
                "constraints",
                "default",
                "scope",
                "owner",
                "change_via",
                "ui_editable",
                "apply_mode",
            )
        val json = ObjectMapper().valueToTree<JsonNode>(projected)
        val byKey = json.associateBy { it["key"].textValue() }
        byKey.getValue(EDITABLE)["default"].toString() shouldBe """{"kind":"literal","value":14}"""
        byKey.getValue("spring.datasource.url")["default"].toString() shouldBe """{"kind":"required"}"""
        byKey.getValue(SECRET)["default"].toString() shouldBe """{"kind":"absent"}"""
        byKey.getValue(SECRET)["constraints"].toString() shouldBe """{"min_length":1,"max_length":200}"""
        byKey.getValue("datapipelines.fixture.stance")["default"]["profiles"]["hardened"].toString() shouldBe
            """{"kind":"literal","value":"strict"}"""
        byKey.getValue("datapipelines.fixture.stance")["constraints"].toString() shouldBe """{"choices":["relaxed","strict"]}"""
        byKey.getValue("datapipelines.fixture.members[].name")["default"].toString() shouldBe
            """{"kind":"derived","rule":"The order of the list."}"""
        byKey.getValue("datapipelines.fixture.enabled")["dependencies"].toString() shouldBe """["datapipelines.fixture.wait-seconds"]"""
    }

    @Test
    fun `the packaged catalog loads with one editable setting and the packaged tables hold every key`() {
        val catalog = SettingsCatalogLoader(CatalogFixture.packagedAdapters).loadPackaged()
        catalog.settings.filter { it.definition.uiEditable }.map { it.definition.key } shouldContainExactly
            listOf("datapipelines.ui.actively-developed-days")
        catalog.settings.filter { it.definition.change.via == ChangeVia.FIXED }.map { it.definition.key } shouldContainExactly
            listOf(CatalogRules.METADATA_TARGET)
        catalog.reference.flatMap { it.keys }.sorted() shouldContainExactly catalog.settings.map { it.definition.key }.sorted()
        SettingsProjection.of(catalog).map { it["category"] as String to it["key"] as String } shouldContainExactly
            catalog.settings.map { it.definition.help.category to it.definition.key }.sortedWith(compareBy({ it.first }, { it.second }))
    }

    @Test
    fun `the tool writes the same bytes twice and check names the first line that differs`(
        @TempDir directory: Path,
    ) {
        val settings = directory.resolve("settings.yml")
        Files.write(settings, checkNotNull(javaClass.getResourceAsStream(SettingsCatalogLoader.RESOURCE)).use { it.readBytes() })
        val catalog = SettingsCatalogLoader(CatalogFixture.packagedAdapters).loadPackaged()
        val blank =
            catalog.reference.joinToString("\n") {
                "${SettingsReferenceRenderer.beginMarker(it.id)}\n${SettingsReferenceRenderer.endMarker(it.id)}"
            }
        val manual = Files.writeString(directory.resolve("manual.md"), blank)
        val first = directory.resolve("one/first.md")
        val second = directory.resolve("two/second.md")

        fun run(
            mode: String,
            document: Path,
            output: Path,
        ) = SettingsReferenceTool.run(listOf(mode, "$settings", "$document", "$output"))
        run("generate", manual, first) shouldBe null
        run("generate", manual, second) shouldBe null
        Files.mismatch(first, second) shouldBe -1L
        Files.readString(manual) shouldBe blank
        run("check", first, directory.resolve("fresh.md")) shouldBe null

        val key = "datapipelines.redis.port"
        Files.writeString(second, Files.readString(first).replace("| `$key` | `6379` |", "| `$key` | `6380` |"))
        val committed = Files.readString(second)
        run("check", second, directory.resolve("fresh.md")).orEmpty() shouldContain "(`$key`)"
        Files.readString(second) shouldBe committed
        run("check", manual, directory.resolve("fresh.md")).orEmpty() shouldContain "generateSettingsReference"
    }

    @Test
    fun `the tool reports a refused catalog and a wrong command line`(
        @TempDir directory: Path,
    ) {
        val settings = Files.writeString(directory.resolve("settings.yml"), "settings: []\n")
        val manual = Files.writeString(directory.resolve("manual.md"), "")
        val output = directory.resolve("out.md")
        SettingsReferenceTool.run(listOf("generate", "$settings", "$manual", "$output")).orEmpty() shouldContain "INVALID_FIELD"
        Files.exists(output) shouldBe false
        SettingsReferenceTool.run(listOf("publish", "$settings", "$manual", "$output")).orEmpty() shouldContain "usage"
        SettingsReferenceTool.run(emptyList()).orEmpty() shouldContain "usage"
    }
}

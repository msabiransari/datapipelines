package co.datapipelines.application.configuration

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test

class InstalledSettingsReferenceTest {
    private val release = SettingsCatalogLoader.loadPackagedReference()
    private val template =
        release.reference.joinToString("\n", prefix = "# Manual\n\n") { table ->
            "## ${table.id}\n\n${SettingsReferenceRenderer.beginMarker(table.id)}\n\n${SettingsReferenceRenderer.endMarker(table.id)}\n"
        }

    @Test
    fun `the offline reference validates the release without initializing an editable consumer`() {
        val fixture = CatalogFixture.text.encodeToByteArray()
        val refused = shouldThrow<SettingsCatalogException> { SettingsCatalogLoader().load(fixture) }
        refused.message.orEmpty() shouldContain "MISSING_ADAPTER ${CatalogFixture.EDITABLE}"
        val reference = SettingsCatalogLoader.loadReference(fixture)
        reference.find(CatalogFixture.EDITABLE)?.definition?.uiEditable shouldBe true
        reference.reference.single().id shouldBe "fixture"
    }

    @Test
    fun `layout-free definitions update the placed example and keep unchanged qualified cells`() {
        val installed =
            changed(LOG_FORMAT) { setting ->
                val help =
                    setting.help.copy(
                        example = CatalogYaml.read("json".encodeToByteArray()),
                        exampleHelp = "Installed example help.",
                    )
                setting.copy(help = help)
            }
        shouldThrow<SettingsCatalogException> {
            SettingsReferenceRenderer.render(installed, template)
        }.message.orEmpty() shouldContain "INVALID_LAYOUT"
        val rendered = render(installed)
        rendered shouldContain "- `$LOG_FORMAT`: for example `json`. Installed example help."
        column(rendered, LOG_FORMAT, ReferenceColumn.DEFAULT) shouldBe "`json` (prod), `console` (dev)"
        rendered shouldNotContain "## Additional installed settings"
    }

    @Test
    fun `changed derived rule replaces the complete packaged default cell`() {
        val key = "datapipelines.datasources.retire-ceiling-seconds"
        val rule = "The node query timeout plus 31 seconds."
        columnWithDefault(key, SettingDefault.Derived(rule)) shouldBe rule
    }

    @Test
    fun `changing one profile renders both installed profile values and names`() {
        val key = "datapipelines.deployment.authoring-enabled"
        val enabled = SettingDefault.Literal(CatalogYaml.read("true".encodeToByteArray()))
        val defaults = SettingDefault.Profile(linkedMapOf("default" to enabled, "hardened" to enabled))
        columnWithDefault(key, defaults) shouldBe "`true` (`default`); `true` (`hardened`)"
    }

    @Test
    fun `literal change removes the outdated qualified default`() {
        val default = SettingDefault.Literal(CatalogYaml.read("console".encodeToByteArray()))
        columnWithDefault(LOG_FORMAT, default) shouldBe "`console`"
    }

    @Test
    fun `new aliases replace that cell alone and retain the qualified default`() {
        val key = "datapipelines.db.encryption-keys"
        val installed = changed(key) { it.copy(aliases = listOf("DP_FIXTURE_PUBLIC_ALIAS", "DP_FIXTURE_SECOND_ALIAS")) }
        val rendered = render(installed)
        column(rendered, key, ReferenceColumn.ENVIRONMENT) shouldBe "`DP_FIXTURE_PUBLIC_ALIAS` or `DP_FIXTURE_SECOND_ALIAS`"
        column(rendered, key, ReferenceColumn.DEFAULT) shouldBe "(unset)"
    }

    @Test
    fun `missing placed keys leave markers and omit rows while a new key receives the appended reference`() {
        val key = "datapipelines.fixture.additional"
        val additional =
            CatalogFixture.load().releases.first().let { step ->
                step.copy(key = key, definition = requireNotNull(step.definition).copy(key = key))
            }
        val rendered = render(SettingsCatalog(listOf(additional), emptyList()))
        release.reference.forEach { table ->
            rendered shouldContain SettingsReferenceRenderer.beginMarker(table.id)
            rendered shouldContain SettingsReferenceRenderer.endMarker(table.id)
        }
        rendered shouldNotContain "| `$LOG_FORMAT`"
        rendered.substringAfter("## Additional installed settings") shouldContain "### `$key`"
        rendered.substringAfter("## Additional installed settings") shouldContain "for example"
    }

    @Test
    fun `JSONB object order keeps the authored retention sequence while the installed leaf wins`() {
        val key = "datapipelines.result.retention.<profile>"
        val reordered = CatalogYaml.read("{LONG: 90000, SHORT: 300, EXTENDED: 604800, STANDARD: 3600}".encodeToByteArray())
        val installed = changed(key) { setting -> setting.copy(help = setting.help.copy(example = reordered)) }
        val fields = SettingsProjection.forInstalledHelp(installed, release)
        val rendered = SettingsReferenceRenderer.render(release, fields, template)
        rendered shouldContain "for example `{SHORT: 300, STANDARD: 3600, LONG: 90000, EXTENDED: 604800}`"
        val raw = render(installed)
        raw shouldContain "for example `{LONG: 90000, SHORT: 300, EXTENDED: 604800, STANDARD: 3600}`"
    }

    private fun columnWithDefault(
        key: String,
        default: SettingDefault,
    ): String {
        val installed = changed(key) { it.copy(shape = it.shape.copy(default = default)) }
        return column(render(installed), key, ReferenceColumn.DEFAULT)
    }

    private fun changed(
        key: String,
        update: (SettingDefinition) -> SettingDefinition,
    ): SettingsCatalog {
        val steps =
            release.releases.map { step ->
                val definition = step.definition
                if (step.key == key && definition != null) step.copy(definition = update(definition)) else step
            }
        return SettingsCatalog(steps, emptyList())
    }

    private fun render(installed: SettingsCatalog): String =
        SettingsReferenceRenderer.render(release, SettingsProjection.of(installed), template)

    private fun column(
        document: String,
        key: String,
        column: ReferenceColumn,
    ): String {
        val table = release.reference.single { key in it.keys }
        val marked =
            document
                .substringAfter(SettingsReferenceRenderer.beginMarker(table.id))
                .substringBefore(SettingsReferenceRenderer.endMarker(table.id))
        val row =
            marked
                .lineSequence()
                .single { it.startsWith("| `$key` |") }
                .removePrefix("| ")
                .removeSuffix(" |")
        return row.split(Regex(" (?<!\\\\)\\| "))[table.columns.indexOf(column)]
    }

    private companion object {
        const val LOG_FORMAT = "datapipelines.observability.logging.format"
    }
}

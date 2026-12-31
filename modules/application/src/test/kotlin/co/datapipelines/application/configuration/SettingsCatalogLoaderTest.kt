package co.datapipelines.application.configuration

import co.datapipelines.application.configuration.CatalogFixture.EDITABLE
import co.datapipelines.application.configuration.CatalogFixture.SECRET
import co.datapipelines.application.configuration.CatalogFixture.once
import co.datapipelines.application.configuration.CatalogProblem.Code
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.IntNode
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.math.BigDecimal

class SettingsCatalogLoaderTest {
    private fun definition(name: String) = checkNotNull(CatalogFixture.load().find("datapipelines.fixture.$name")).definition

    private fun literal(name: String) =
        definition(name)
            .shape.default
            .shouldBeInstanceOf<SettingDefault.Literal>()
            .value

    /** Each plant changes one thing in the fixture and must be refused for exactly its own reason. */
    private fun assertRefused(vararg plants: Pair<String, Code>) {
        plants.forEach { (text, code) ->
            val problems = CatalogFixture.refusal(text)
            withClue(problems) { problems.map { it.code }.toSet() shouldBe setOf(code) }
        }
    }

    /** The code and position of every problem with which the loader refuses [text]. */
    private fun refusal(text: String): List<Pair<Code, String>> = CatalogFixture.refusal(text).map { it.code to it.where }

    @Test
    fun roundTripsEveryDefaultTagAndType() {
        val definitions = CatalogFixture.load().settings.map { it.definition }
        definitions.map { it.shape.type }.toSet() shouldContainExactlyInAnyOrder SettingType.entries
        definitions.map { it.shape.default::class }.toSet() shouldBe
            setOf(
                SettingDefault.Required::class,
                SettingDefault.Absent::class,
                SettingDefault.Literal::class,
                SettingDefault.Derived::class,
                SettingDefault.Profile::class,
            )
        checkNotNull(CatalogFixture.load().find("spring.datasource.url")).definition.shape.default shouldBe SettingDefault.Required
        definition("access-token").shape.default shouldBe SettingDefault.Absent
        literal("window-days").let { it.isInt to it.intValue() } shouldBe (true to 14)
        literal("wait-seconds").let { it.isInt to it.intValue() } shouldBe (true to 0)
        literal("enabled").let { it.isBoolean to it.booleanValue() } shouldBe (true to false)
        literal("note").let { it.isTextual to it.textValue() } shouldBe (true to "")
        literal("share").decimalValue() shouldBe BigDecimal("0.10")
        literal("limits.<name>").fieldNames().asSequence().toList() shouldContainExactly listOf("small", "large")
        definition("members[].name").shape.default shouldBe SettingDefault.Derived("The order of the list.")
        val profiles =
            definition("stance")
                .shape.default
                .shouldBeInstanceOf<SettingDefault.Profile>()
                .profiles
        profiles.keys.toList() shouldContainExactly listOf(SettingDefault.FALLBACK, "hardened", "local")
        profiles.getValue("local") shouldBe SettingDefault.Absent
        profiles
            .getValue(SettingDefault.FALLBACK)
            .shouldBeInstanceOf<SettingDefault.Literal>()
            .value
            .textValue() shouldBe "relaxed"
    }

    @Test
    fun `metadata units limits and vocabularies are read as written`() {
        val window = definition("window-days")
        window.shape.unit shouldBe "days"
        window.shape.constraints shouldBe SettingConstraints(min = BigDecimal(1), max = BigDecimal(36_500))
        window.aliases shouldContainExactly listOf("FIXTURE_WINDOW_DAYS")
        window.uiEditable shouldBe true
        window.change.instructions shouldBe null
        window.help.anchor shouldBe EDITABLE
        definition("stance").help.anchor shouldBe "fixture-stance"
        definition("stance").shape.constraints.choices shouldContainExactly listOf("relaxed", "strict")
        definition("enabled").aliases shouldContainExactly listOf("FIXTURE_ENABLED", "FIXTURE_ON")
        definition("enabled").help.dependencies shouldContainExactly listOf("datapipelines.fixture.wait-seconds")
        definition("note").shape.constraints shouldBe SettingConstraints(minLength = 0, maxLength = 5)
        definition("access-token").let { it.secret to it.uiEditable } shouldBe (true to false)
        val changes = CatalogFixture.load().settings.map { it.definition.change }
        changes.map { it.scope }.toSet() shouldBe SettingScope.entries.toSet()
        changes.map { it.owner }.toSet() shouldBe SettingOwner.entries.toSet()
        changes.map { it.via }.toSet() shouldBe ChangeVia.entries.toSet()
    }

    @Test
    fun rejectsSecondFixedTarget() {
        val key = "datapipelines.fixture.wait-seconds"
        val problems = CatalogFixture.refusal(CatalogFixture.edit(key, "change_via: deployment", "change_via: fixed"))
        problems.map { it.code to it.where } shouldContainExactly listOf(Code.SECOND_FIXED_TARGET to key)
        assertRefused(
            CatalogFixture.edit("spring.datasource.url", "change_via: fixed", "change_via: deployment") to Code.CONTRADICTORY_CHANGE_PATH,
        )
    }

    @Test
    fun rejectsEditableSecret() {
        val problems = CatalogFixture.refusal(CatalogFixture.edit(SECRET, "change_via: rotation", "change_via: configuration"))
        problems.map { it.code to it.where } shouldContainExactly listOf(Code.EDITABLE_SECRET to SECRET)
    }

    @Test
    fun requiresExactIdAdapter() {
        CatalogFixture
            .load()
            .find(EDITABLE)
            ?.definition
            ?.uiEditable shouldBe true
        CatalogFixture.refusal(CatalogFixture.text, SettingsAdapterRegistry.PRODUCTION).map { it.code to it.where } shouldContainExactly
            listOf(Code.MISSING_ADAPTER to EDITABLE)
        val near = SettingsAdapterRegistry(listOf(CatalogFixture.WindowAdapter("$EDITABLE-2")))
        CatalogFixture.refusal(CatalogFixture.text, near).map { it.code to it.where } shouldContainExactly
            listOf(Code.MISSING_ADAPTER to EDITABLE, Code.UNKNOWN_ADAPTER to "$EDITABLE-2")
    }

    @Test
    fun rejectsDuplicateAdapter() {
        val twice = listOf(CatalogFixture.WindowAdapter(), CatalogFixture.WindowAdapter())
        val refused = shouldThrow<SettingsCatalogException> { SettingsAdapterRegistry(twice) }
        refused.problems.map { it.code to it.where } shouldContainExactly listOf(Code.DUPLICATE_ADAPTER to EDITABLE)
        CatalogFixture
            .load(adapters = SettingsAdapterRegistry(twice.take(1)))
            .find(EDITABLE)
            ?.definition
            ?.uiEditable shouldBe true
    }

    @Test
    fun `an adapter validates snapshots activates and reads back through its consumer`() {
        val adapter = CatalogFixture.WindowAdapter()
        val registry = SettingsAdapterRegistry(listOf(adapter))
        registry.settingIds shouldBe setOf(EDITABLE)
        registry.find(EDITABLE) shouldBe adapter
        registry.find("$EDITABLE-2") shouldBe null
        adapter.validate(IntNode(30)).shouldBeEmpty()
        adapter.readBack() shouldBe null
        adapter.activate(adapter.snapshot(IntNode(30)))
        adapter.readBack() shouldBe 30
    }

    @Test
    fun `an editable entry that breaks any eligibility rule fails instead of turning read-only`() {
        assertRefused(
            CatalogFixture.edit(EDITABLE, "scope: installation", "scope: instance") to Code.INELIGIBLE_SETTING,
            CatalogFixture.edit(EDITABLE, "apply_mode: next_request", "apply_mode: restart") to Code.INELIGIBLE_SETTING,
            CatalogFixture.edit(EDITABLE, "{min: 1, max: 36500}", "{min: 1}") to Code.INELIGIBLE_SETTING,
            CatalogFixture.edit(EDITABLE, "{min: 1, max: 36500}", "{max: 36500}") to Code.INELIGIBLE_SETTING,
            CatalogFixture.edit(EDITABLE, "type: integer", "type: number") to Code.INELIGIBLE_SETTING,
            CatalogFixture
                .edit(EDITABLE, "owner: database", "owner: deployment")
                .replace("policy: BOTH\n    category: Fixture editing\n    label: Fixture window", WINDOW_DEFINITION_ONLY) to
                Code.INELIGIBLE_SETTING,
        )
        val live = CatalogFixture.load(CatalogFixture.edit(EDITABLE, "apply_mode: next_request", "apply_mode: next_run"))
        live.find(EDITABLE)?.definition?.uiEditable shouldBe true
    }

    @Test
    fun `contradictory change paths are refused`() {
        val wait = "datapipelines.fixture.wait-seconds"
        assertRefused(
            CatalogFixture.edit(wait, "apply_mode: restart", "apply_mode: fixed") to Code.CONTRADICTORY_CHANGE_PATH,
            CatalogFixture.edit(wait, "apply_mode: restart", "apply_mode: next_run") to Code.CONTRADICTORY_CHANGE_PATH,
            CatalogFixture.edit(wait, "change_via: deployment", "change_via: dedicated_admin") to Code.CONTRADICTORY_CHANGE_PATH,
            CatalogFixture.edit(SECRET, "change_via: rotation", "change_via: deployment") to Code.CONTRADICTORY_CHANGE_PATH,
            CatalogFixture.edit(wait, "\n    instructions: Set it and restart.", "") to Code.MISSING_FIELD,
        )
    }

    @Test
    fun `text that is not one plain YAML document is refused without quoting it`() {
        val note = "datapipelines.fixture.note"
        val plants =
            listOf(
                CatalogFixture.edit(note, "label: Fixture note", "label: Fixture note\n    label: $CANARY"),
                CatalogFixture.edit(note, "example: hello", "example: !!java.net.URL [\"https://$CANARY.example\"]"),
                CatalogFixture.edit(note, "example: hello", "example: !local $CANARY"),
                CatalogFixture.edit(note, "example: hello", "example: &$CANARY hello"),
                CatalogFixture.edit(note, "example: hello", "example: [$CANARY"),
                CatalogFixture.text + "---\n$CANARY: 1\n",
                CatalogFixture.text + "# " + "x".repeat(4 * 1024 * 1024),
            )
        plants.forEach { plant ->
            val refused = shouldThrow<SettingsCatalogException> { CatalogFixture.load(plant) }
            withClue(refused.message) { refused.problems.map { it.code } shouldContainExactly listOf(Code.INVALID_YAML) }
            refused.message.orEmpty() shouldNotContain CANARY
        }
    }

    @Test
    fun `an anchor reused through an alias is refused`() {
        val note = "datapipelines.fixture.note"
        val anchored = CatalogFixture.edit(note, "label: Fixture note", "label: &a Fixture note")
        assertRefused(anchored.once("description: May be empty.", "description: *a") to Code.INVALID_YAML)
    }

    @Test
    fun `unknown missing and mistyped fields are refused without quoting them`() {
        val wait = "datapipelines.fixture.wait-seconds"
        val plants =
            listOf(
                CatalogFixture.edit(wait, "scope: instance", "scope: instance\n    $CANARY: 1") to Code.UNKNOWN_FIELD,
                CatalogFixture.edit(wait, "scope: instance", "scope: instance\n    ui_editable: true") to Code.UNKNOWN_FIELD,
                CatalogFixture.edit(wait, "{min: 0, max: 60}", "{min: 0, max: 60, $CANARY: 1}") to Code.UNKNOWN_FIELD,
                CatalogFixture.edit(wait, "{kind: literal, value: 0}", "{kind: required, value: 0}") to Code.UNKNOWN_FIELD,
                CatalogFixture.edit(wait, "\n    example_help: Waits 5 seconds.", "") to Code.MISSING_FIELD,
                CatalogFixture.edit(wait, "\n    example: 5", "") to Code.MISSING_FIELD,
                CatalogFixture.edit(wait, "{kind: literal, value: 0}", "{kind: literal}") to Code.MISSING_FIELD,
                CatalogFixture.edit(wait, "{kind: literal, value: 0}", "{kind: ${CANARY.lowercase()}}") to Code.INVALID_DEFAULT,
                CatalogFixture.edit(wait, "scope: instance", "scope: $CANARY") to Code.INVALID_FIELD,
                CatalogFixture.edit(wait, "aliases: []", "aliases: [\"$CANARY-1\"]") to Code.INVALID_FIELD,
                CatalogFixture.edit(wait, "aliases: []", "aliases: [FIXTURE_A, FIXTURE_A]") to Code.INVALID_FIELD,
                CatalogFixture.edit(wait, "aliases: []", "aliases: FIXTURE_A") to Code.INVALID_FIELD,
                CatalogFixture.edit(wait, "{min: 0, max: 60}", "{min: 60, max: 0}") to Code.INVALID_FIELD,
                CatalogFixture.edit(wait, "{min: 0, max: 60}", "{min: 0, max: 60.5}") to Code.INVALID_FIELD,
                CatalogFixture.edit(wait, "{min: 0, max: 60}", "{min: zero, max: 60}") to Code.INVALID_FIELD,
                CatalogFixture.edit(wait, "minimum_reader_version: 1", "minimum_reader_version: 0") to Code.INVALID_FIELD,
                CatalogFixture.edit("datapipelines.fixture.note", "min_length: 0", "min_length: -1") to Code.INVALID_FIELD,
                CatalogFixture.edit("datapipelines.fixture.note", "label: Fixture note", "label: 7") to Code.INVALID_FIELD,
                "settings: []\n" to Code.INVALID_FIELD,
                "settings: [$CANARY]\n" to null,
                CatalogFixture.text.once("\nreference:\n", "\n$CANARY: 1\nreference:\n") to Code.UNKNOWN_FIELD,
            )
        plants.forEach { (plant, code) ->
            val refused = shouldThrow<SettingsCatalogException> { CatalogFixture.load(plant) }
            if (code != null) withClue(refused.message) { refused.problems.map { it.code }.toSet() shouldBe setOf(code) }
            refused.message.orEmpty().lowercase() shouldNotContain CANARY.lowercase()
        }
    }

    @Test
    fun `a key can never be a path a traversal or a pattern without a pattern type`() {
        val key = "datapipelines.fixture.wait-seconds"
        val plants = listOf("../../etc/passwd", "/etc/passwd", "datapipelines..wait", "datapipelines.a/b", "file:x", "datapipelines", "")
        plants.forEach { bad ->
            val problems = CatalogFixture.refusal(CatalogFixture.text.once("  - key: $key\n", "  - key: \"$bad\"\n"))
            withClue(bad) { (Code.INVALID_FIELD in problems.map { it.code }) shouldBe true }
        }
        val member = CatalogFixture.edit("datapipelines.fixture.members[].name", "type: list_pattern", "type: string")
        assertRefused(member.once("[first, second]", "one") to Code.INVALID_FIELD)
    }

    @Test
    fun `defaults and examples must fit the type and its limits`() {
        val window = "{kind: literal, value: 14}"
        assertRefused(
            CatalogFixture.edit(EDITABLE, window, "{kind: literal, value: 0}") to Code.INVALID_DEFAULT,
            CatalogFixture.edit(EDITABLE, window, "{kind: literal, value: 36501}") to Code.INVALID_DEFAULT,
            CatalogFixture.edit(EDITABLE, window, "{kind: literal, value: 1.5}") to Code.INVALID_DEFAULT,
            CatalogFixture.edit(EDITABLE, window, "{kind: literal, value: \"14\"}") to Code.INVALID_DEFAULT,
            CatalogFixture.edit(EDITABLE, "example: 7", "example: 0") to Code.INVALID_EXAMPLE,
            CatalogFixture.edit("datapipelines.fixture.enabled", "value: false", "value: \"false\"") to Code.INVALID_DEFAULT,
            CatalogFixture.edit("datapipelines.fixture.stance", "value: strict", "value: loose") to Code.INVALID_DEFAULT,
            CatalogFixture.edit("datapipelines.fixture.stance", "example: strict", "example: loose") to Code.INVALID_EXAMPLE,
            CatalogFixture.edit("datapipelines.fixture.stance", "        default: {kind", "        other: {kind") to Code.INVALID_DEFAULT,
            CatalogFixture.edit("datapipelines.fixture.stance", "{kind: absent}", "{kind: profile}") to Code.INVALID_DEFAULT,
            CatalogFixture.edit("datapipelines.fixture.share", "value: 0.10", "value: 1") to Code.INVALID_DEFAULT,
            CatalogFixture.edit("datapipelines.fixture.note", "example: hello", "example: \" \"") to Code.INVALID_EXAMPLE,
        )
        // Five emoji are ten UTF-16 units and five characters, which is the limit.
        val emoji = "\uD83D\uDE00".repeat(5)
        CatalogFixture.load(CatalogFixture.edit("datapipelines.fixture.note", "example: hello", "example: \"$emoji\""))
        assertRefused(CatalogFixture.edit("datapipelines.fixture.note", "example: hello", "example: sixsix") to Code.INVALID_EXAMPLE)
    }

    @Test
    fun `a credential shows a placeholder and never a usable value`() {
        val plants =
            listOf(
                CatalogFixture.edit(SECRET, "example: <fixture-token>", "example: $CANARY"),
                CatalogFixture.edit(SECRET, "default: {kind: absent}", "default: {kind: literal, value: $CANARY}"),
                CatalogFixture.append("{key: $SECRET, version: 2, policy: VALUE_ONLY, minimum_reader_version: 1, value: $CANARY}"),
                CatalogFixture.edit(SECRET, "minimum_reader_version: 1", "minimum_reader_version: 1\n    value: $CANARY"),
            )
        plants.forEach { plant ->
            val refused = shouldThrow<SettingsCatalogException> { CatalogFixture.load(plant) }
            withClue(refused.message) { refused.problems.map { it.code } shouldContainExactly listOf(Code.USABLE_SECRET) }
            refused.message.orEmpty() shouldNotContain CANARY
        }
    }

    @Test
    fun `rejectsDurationWithoutUnit`() {
        val wait = "datapipelines.fixture.wait-seconds"
        val step2 =
            """
            {key: $wait, version: 2, policy: DEFINITION_ONLY, minimum_reader_version: 1, category: Fixture deployment,
            label: Fixture wait, description: Zero means no wait., example: 5, example_help: Waits 5 seconds.,
            default: {kind: literal, value: 0}, aliases: [], type: duration, unit: seconds, constraints: {min: 0, max: 60},
            scope: instance, owner: deployment, change_via: deployment, apply_mode: restart, instructions: Set it and restart.}
            """
        val noUnit = CatalogFixture.edit(wait, "\n    unit: seconds", "")
        val missing = listOf(Code.MISSING_FIELD to wait)

        refusal(noUnit) shouldContainExactly missing
        val twoSteps = CatalogFixture.load(CatalogFixture.append(step2))
        twoSteps.releases
            .filter { it.key == wait }
            .mapNotNull { it.definition }
            .map { it.shape.unit } shouldContainExactly
            listOf("seconds", "seconds")
        refusal(CatalogFixture.append(step2, noUnit)) shouldContainExactly missing
        refusal(CatalogFixture.append(step2.once("unit: seconds, ", ""))) shouldContainExactly missing
        refusal(CatalogFixture.edit(wait, "unit: seconds", "unit: \"\"")) shouldContainExactly listOf(Code.UNSAFE_TEXT to wait)

        checkNotNull(CatalogFixture.load().find(wait)).definition.shape.unit shouldBe "seconds"
        val descriptor = SettingsProjection.of(CatalogFixture.load()).single { it["key"] == wait }
        descriptor["type"] shouldBe "duration"
        descriptor["unit"] shouldBe "seconds"
        val json = ObjectMapper().valueToTree<JsonNode>(descriptor)
        json["example"].let { it.isInt to it.intValue() } shouldBe (true to 5)
        json["default"].toString() shouldBe """{"kind":"literal","value":0}"""
        json["default"]["value"].let { it.isInt to it.intValue() } shouldBe (true to 0)

        val integer = CatalogFixture.load(CatalogFixture.edit(EDITABLE, "\n    unit: days", ""))
        checkNotNull(integer.find(EDITABLE)).definition.shape.unit shouldBe null
        val projected = ObjectMapper().valueToTree<JsonNode>(SettingsProjection.of(integer))
        projected.associateBy { it["key"].textValue() }.getValue(EDITABLE).has("unit") shouldBe false
    }

    @Test
    fun `text that could act in a page is refused`() {
        val label = "label: Fixture window"
        assertRefused(
            CatalogFixture.edit(EDITABLE, label, "label: \"<img src=x onerror=alert(1)>\"") to Code.UNSAFE_TEXT,
            CatalogFixture.edit(EDITABLE, label, "label: \"</script>\"") to Code.UNSAFE_TEXT,
            CatalogFixture.edit(EDITABLE, label, "label: \"[go](javascript:alert)\"") to Code.UNSAFE_TEXT,
            CatalogFixture.edit(EDITABLE, label, "label: \"[go](../../secret)\"") to Code.UNSAFE_TEXT,
            CatalogFixture.edit(EDITABLE, label, "label: \"[go](javascript:alert(1))\"") to Code.UNSAFE_TEXT,
            CatalogFixture.edit(EDITABLE, label, "label: \"![x](https://example.com/x.png)\"") to Code.UNSAFE_TEXT,
            CatalogFixture.edit(EDITABLE, label, "label: \"an `open span\"") to Code.UNSAFE_TEXT,
            CatalogFixture.edit(EDITABLE, label, "label: \"two\\nlines\"") to Code.UNSAFE_TEXT,
            CatalogFixture.edit(EDITABLE, label, "label: \"right\\u202Eleft\"") to Code.UNSAFE_TEXT,
            CatalogFixture.edit(EDITABLE, label, "label: \"two\\u2028lines\"") to Code.UNSAFE_TEXT,
            CatalogFixture.edit(EDITABLE, label, "label: \" \"") to Code.UNSAFE_TEXT,
            CatalogFixture.edit(EDITABLE, label, "label: \"${"x".repeat(8_001)}\"") to Code.UNSAFE_TEXT,
            CatalogFixture.edit("datapipelines.fixture.note", "example: hello", "example: \"a`b\"") to Code.UNSAFE_TEXT,
        )
        val safe = "label: \"See [the manual](deployment.md#4-start), [above](#top), [web](https://example.com/a) and `<name>`\""
        CatalogFixture
            .load(CatalogFixture.edit(EDITABLE, label, safe))
            .find(EDITABLE)
            ?.latest
            ?.version shouldBe 1
    }

    @Test
    fun `aliases references and dependencies resolve to exactly one setting`() {
        val (enabled, wait) = "datapipelines.fixture.enabled" to "datapipelines.fixture.wait-seconds"
        assertRefused(
            CatalogFixture.edit(wait, "aliases: []", "aliases: [FIXTURE_ON]") to Code.DUPLICATE_ALIAS,
            CatalogFixture.edit(enabled, "[$wait]", "[datapipelines.fixture.gone]") to Code.UNRESOLVED_REFERENCE,
            CatalogFixture.edit(enabled, "[$wait]", "[$enabled]") to Code.UNRESOLVED_REFERENCE,
        )
    }

    private companion object {
        const val CANARY = "CANARYVALUE"
        const val WINDOW_DEFINITION_ONLY =
            "policy: DEFINITION_ONLY\n    category: Fixture editing\n    label: Fixture window"
    }
}

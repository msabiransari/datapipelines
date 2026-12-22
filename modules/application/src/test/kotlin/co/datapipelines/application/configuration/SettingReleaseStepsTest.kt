package co.datapipelines.application.configuration

import co.datapipelines.application.configuration.CatalogFixture.EDITABLE
import co.datapipelines.application.configuration.CatalogProblem.Code
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test

/** The release steps of one key: versions, policies and what each policy may carry. */
class SettingReleaseStepsTest {
    private val wait = "datapipelines.fixture.wait-seconds"

    private fun valueStep(
        version: Int,
        key: String = EDITABLE,
        rest: String = "value: 30",
    ) = "{key: $key, version: $version, policy: VALUE_ONLY, minimum_reader_version: 1, $rest}"

    /** A whole later step of the editable setting under [policy], with [rest] as its last field. */
    private fun definitionStep(
        policy: String,
        owner: String = "database",
        via: String = "configuration",
        rest: String = "",
    ) = """
        {key: $EDITABLE, version: 2, policy: $policy, minimum_reader_version: 2, category: Fixture editing, label: Fixture window,
         description: Reworded., example: 9, example_help: Nine days., default: {kind: literal, value: 21}, aliases: [FIXTURE_WINDOW_DAYS],
         type: integer, unit: days, constraints: {min: 1, max: 90}, scope: installation, owner: $owner, change_via: $via,
         apply_mode: ${if (owner == "database") "next_request" else "restart"}, instructions: Set it. $rest}
        """

    private fun assertRefused(
        entry: String,
        code: Code,
        where: String = EDITABLE,
    ) {
        val problems = CatalogFixture.refusal(CatalogFixture.append(entry))
        withClue(problems) { problems.map { it.code to it.where }.toSet() shouldBe setOf(code to where) }
    }

    /** The fixture with [value] as the seed on the version 1 step of [key]. */
    private fun withSeed(
        key: String,
        value: String,
    ): String = CatalogFixture.edit(key, "minimum_reader_version: 1", "minimum_reader_version: 1\n    value: $value")

    /** Whether the literal default of [setting] is an integer, and which one. */
    private fun literalDefault(setting: InstalledSetting): Pair<Boolean, Int> =
        (setting.definition.shape.default as SettingDefault.Literal).value.let { it.isInt to it.intValue() }

    @Test
    fun `a value step keeps the definition and a definition step replaces it`() {
        val valued = CatalogFixture.load(CatalogFixture.append(valueStep(2)))
        valued.releases.filter { it.key == EDITABLE }.map { it.version to it.policy } shouldContainExactly
            listOf(1 to SettingPolicy.BOTH, 2 to SettingPolicy.VALUE_ONLY)
        val after = checkNotNull(valued.find(EDITABLE))
        after.latest.version shouldBe 2
        after.latest.value?.intValue() shouldBe 30
        after.latest.definition shouldBe null
        after.definition.help.description shouldBe "Counts drafts edited within this many days."

        val redefined = checkNotNull(CatalogFixture.load(CatalogFixture.append(definitionStep("DEFINITION_ONLY"))).find(EDITABLE))
        redefined.definition.help.description shouldBe "Reworded."
        redefined.latest.minimumReaderVersion shouldBe 2
        redefined.latest.value shouldBe null
        val both = CatalogFixture.load(CatalogFixture.append(definitionStep("BOTH", rest = ", value: 21"))).find(EDITABLE)
        both?.latest?.value?.intValue() shouldBe 21
    }

    @Test
    fun `versions count up from one without a gap a repeat or a lower reader version`() {
        assertRefused(valueStep(3), Code.VERSION_SEQUENCE)
        assertRefused(valueStep(1), Code.VERSION_SEQUENCE)
        val lowered = CatalogFixture.edit(EDITABLE, "minimum_reader_version: 1", "minimum_reader_version: 2")
        val problems = CatalogFixture.refusal(CatalogFixture.append(valueStep(2), lowered))
        problems.map { it.code } shouldContainExactly listOf(Code.VERSION_SEQUENCE)
        val late = CatalogFixture.edit(EDITABLE, "version: 1\n    policy", "version: 2\n    policy")
        CatalogFixture.refusal(late).map { it.code } shouldContainExactly listOf(Code.VERSION_SEQUENCE)
    }

    @Test
    fun `each policy carries exactly its own payload`() {
        assertRefused(valueStep(2, rest = "value: 0"), Code.INVALID_VALUE)
        assertRefused(valueStep(2, rest = "value: 30, label: Extra"), Code.UNKNOWN_FIELD)
        assertRefused("{key: $EDITABLE, version: 2, policy: VALUE_ONLY, minimum_reader_version: 1}", Code.INVALID_POLICY)
        assertRefused(definitionStep("BOTH"), Code.INVALID_POLICY)
        assertRefused(definitionStep("DEFINITION_ONLY", rest = ", value: 21"), Code.INVALID_POLICY)
        assertRefused(valueStep(2, wait), Code.INVALID_POLICY, wait)
    }

    @Test
    fun `a setting enters the database under BOTH and never leaves it`() {
        val unmanaged = CatalogFixture.edit(EDITABLE, "policy: BOTH", "policy: DEFINITION_ONLY")
        CatalogFixture.refusal(unmanaged).map { it.code } shouldContainExactly listOf(Code.INVALID_POLICY)
        // The setting stops being editable too, so its adapter is reported as well.
        val returned = CatalogFixture.append(definitionStep("DEFINITION_ONLY", owner = "deployment", via = "deployment"))
        CatalogFixture.refusal(returned).map { it.code } shouldContainExactly listOf(Code.INVALID_POLICY, Code.UNKNOWN_ADAPTER)
        CatalogFixture.refusal(CatalogFixture.edit(wait, "policy: DEFINITION_ONLY", "policy: BOTH")).map { it.code } shouldContainExactly
            listOf(Code.INVALID_POLICY)
    }

    @Test
    fun firstManagedStepLoadsWithAndWithoutSeed() {
        val unseeded = CatalogFixture.load()
        val plain = checkNotNull(unseeded.find(EDITABLE))
        plain.latest.version shouldBe 1
        plain.latest.policy shouldBe SettingPolicy.BOTH
        plain.latest.value shouldBe null
        literalDefault(plain) shouldBe (true to 14)

        val seeded = CatalogFixture.load(withSeed(EDITABLE, "21"))
        val carrying = checkNotNull(seeded.find(EDITABLE))
        carrying.latest.version shouldBe 1
        carrying.latest.policy shouldBe SettingPolicy.BOTH
        carrying.latest.value?.let { it.isInt to it.intValue() } shouldBe (true to 21)
        carrying.definition shouldBe plain.definition
        literalDefault(carrying) shouldBe (true to 14)
        SettingsProjection.of(seeded) shouldBe SettingsProjection.of(unseeded)

        val manual = "${SettingsReferenceRenderer.beginMarker("fixture")}\n\n${SettingsReferenceRenderer.endMarker("fixture")}\n"
        val shown = SettingsReferenceRenderer.render(seeded, manual)
        shown shouldBe SettingsReferenceRenderer.render(unseeded, manual)
        shown shouldContain "| `$EDITABLE` | `FIXTURE_WINDOW_DAYS` | `14` | Counts drafts edited within this many days. |"

        listOf(1, 36500).forEach { bound ->
            val atBound = checkNotNull(CatalogFixture.load(withSeed(EDITABLE, "$bound")).find(EDITABLE))
            atBound.latest.value?.let { it.isInt to it.intValue() } shouldBe (true to bound)
        }
    }

    @Test
    fun rejectsUnfitOrMisplacedFirstStepSeed() {
        listOf("0", "36501", "\"21\"", "1.5").forEach { unfit ->
            val problems = CatalogFixture.refusal(withSeed(EDITABLE, unfit))
            withClue(problems) { problems.map { it.code to it.where } shouldContainExactly listOf(Code.INVALID_VALUE to EDITABLE) }
        }
        listOf(
            withSeed(wait, "5"),
            CatalogFixture.edit(wait, "policy: DEFINITION_ONLY", "policy: BOTH\n    value: 5"),
        ).forEach { misplaced ->
            val problems = CatalogFixture.refusal(misplaced)
            withClue(problems) { problems.map { it.code to it.where } shouldContainExactly listOf(Code.INVALID_POLICY to wait) }
        }
    }
}

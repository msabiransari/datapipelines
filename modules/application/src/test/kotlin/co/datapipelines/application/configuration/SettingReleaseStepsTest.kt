package co.datapipelines.application.configuration

import co.datapipelines.application.configuration.CatalogFixture.EDITABLE
import co.datapipelines.application.configuration.CatalogProblem.Code
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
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
    fun `a setting enters the database under BOTH without a value and never leaves it`() {
        val first = CatalogFixture.edit(EDITABLE, "minimum_reader_version: 1", "minimum_reader_version: 1\n    value: 14")
        CatalogFixture.refusal(first).map { it.code } shouldContainExactly listOf(Code.INVALID_POLICY)
        val unmanaged = CatalogFixture.edit(EDITABLE, "policy: BOTH", "policy: DEFINITION_ONLY")
        CatalogFixture.refusal(unmanaged).map { it.code } shouldContainExactly listOf(Code.INVALID_POLICY)
        // The setting stops being editable too, so its adapter is reported as well.
        val returned = CatalogFixture.append(definitionStep("DEFINITION_ONLY", owner = "deployment", via = "deployment"))
        CatalogFixture.refusal(returned).map { it.code } shouldContainExactly listOf(Code.INVALID_POLICY, Code.UNKNOWN_ADAPTER)
        CatalogFixture.refusal(CatalogFixture.edit(wait, "policy: DEFINITION_ONLY", "policy: BOTH")).map { it.code } shouldContainExactly
            listOf(Code.INVALID_POLICY)
    }
}

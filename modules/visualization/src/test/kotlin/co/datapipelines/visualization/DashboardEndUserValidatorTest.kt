package co.datapipelines.visualization

import co.datapipelines.pipeline.EndUserParameter
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.ValidationFailure
import co.datapipelines.visualization.DocumentFixtures.obj
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test

/**
 * #1124 D4 (record U6, U7) — the dashboard validator and the end user's id: a source binding of `end_user_id`, in
 * either form, is refused (`end_user_bound`); an outgoing override of it is refused (`end_user_overridden`); a required
 * `end_user_id` is never `parameter_unbound`; and "reads the end user" is derived from the pinned releases.
 */
class DashboardEndUserValidatorTest {
    @Test
    fun `a binding of end_user_id to a set parameter is refused as end_user_bound, at the binding's path`() {
        failures(declaring = true) { it.obj("sources[0].parameters").putObject(END_USER).put("parameter", "year") }
            .reasons() shouldBe listOf(Triple(DashboardErrorCodes.BODY_INVALID, "sources[0].parameters.$END_USER", "end_user_bound"))
    }

    @Test
    fun `a literal binding of end_user_id is refused the same way, whether or not the release declares it`() {
        val expected = listOf(Triple(DashboardErrorCodes.BODY_INVALID, "sources[0].parameters.$END_USER", "end_user_bound"))
        failures(declaring = true) { it.obj("sources[0].parameters").putObject(END_USER).put("value", "someone-else") }
            .reasons() shouldBe expected
        // Not also unknown_object: the one refusal names the real reason.
        failures(declaring = false) { it.obj("sources[0].parameters").putObject(END_USER).put("value", "someone-else") }
            .reasons() shouldBe expected
    }

    @Test
    fun `an outgoing override of end_user_id is refused as end_user_overridden`() {
        failures(declaring = true) { it.obj("outgoing_overrides.revenue_source").putObject(END_USER).put("value", "x") }
            .reasons() shouldBe
            listOf(Triple(DashboardErrorCodes.BODY_INVALID, "outgoing_overrides.revenue_source.$END_USER", "end_user_overridden"))
    }

    @Test
    fun `a required end_user_id the document does not bind is not parameter_unbound`() {
        failures(declaring = true) {}.reasons() shouldBe emptyList()
    }

    @Test
    fun `a document that would be valid without the binding is valid without it`() {
        fakes(declaring = true)
            .dashboardValidator()
            .validate(
                ValidatorFakes.WORKSPACE,
                ValidatorFakes.dashboardDocument(DocumentFixtures.dashboard()),
                requireReleasedSources = true,
            ).shouldBeInstanceOf<ArtifactValidation.Valid<DashboardDocument>>()
    }

    @Test
    fun `reads the end user - a dashboard pinning two pipelines of which one declares the name`() {
        val fakes = fakes(declaring = false)
        fakes.pipelines[SECOND_REF] = declaringRelease()
        val tree = withSecondSource(DocumentFixtures.dashboard())
        fakes.dashboardValidator().readsEndUser(ValidatorFakes.WORKSPACE, body(tree)) shouldBe true
        fakes.pipelines[SECOND_REF] = fakes.pipelines.getValue(ValidatorFakes.PIPELINE_REF)
        fakes.dashboardValidator().readsEndUser(ValidatorFakes.WORKSPACE, body(tree)) shouldBe false
    }

    @Test
    fun `reads the end user - known true beside an unresolved pin, unknown when nothing resolved declares it`() {
        val fakes = fakes(declaring = true)
        val tree = withSecondSource(DocumentFixtures.dashboard()) // SECOND_REF is absent from the fakes
        fakes.dashboardValidator().readsEndUser(ValidatorFakes.WORKSPACE, body(tree)) shouldBe true
        val plain = fakes(declaring = false)
        plain.dashboardValidator().readsEndUser(ValidatorFakes.WORKSPACE, body(tree)) shouldBe null
        // A DISCARDED pin is not resolved either.
        plain.pipelines[SECOND_REF] = declaringRelease().copy(status = PipelineVersionStatus.DISCARDED)
        plain.dashboardValidator().readsEndUser(ValidatorFakes.WORKSPACE, body(tree)) shouldBe null
    }

    @Test
    fun `the pure answer - true wins, false needs every pin, otherwise unknown`() {
        DashboardValidator.readsEndUser(listOf(setOf("year"), setOf(END_USER))) shouldBe true
        DashboardValidator.readsEndUser(listOf(null, setOf(END_USER))) shouldBe true
        DashboardValidator.readsEndUser(listOf(setOf("year"), setOf("currency"))) shouldBe false
        DashboardValidator.readsEndUser(emptyList()) shouldBe false
        DashboardValidator.readsEndUser(listOf(setOf("year"), null)) shouldBe null
    }

    private fun fakes(declaring: Boolean): ValidatorFakes.Fakes =
        ValidatorFakes.Fakes().also { fakes ->
            if (declaring) fakes.pipelines[ValidatorFakes.PIPELINE_REF] = declaringRelease()
        }

    private fun declaringRelease(): PipelineReleaseFact {
        val base = ValidatorFakes.Fakes().pipelines.getValue(ValidatorFakes.PIPELINE_REF)
        return base.copy(parameters = base.parameters + PipelineParameterFact(END_USER, required = true))
    }

    private fun failures(
        declaring: Boolean,
        mutate: (ObjectNode) -> Unit,
    ): List<ValidationFailure> =
        fakes(declaring)
            .dashboardValidator()
            .validate(
                ValidatorFakes.WORKSPACE,
                ValidatorFakes.dashboardDocument(DocumentFixtures.dashboard().also(mutate)),
                requireReleasedSources = true,
            ).let { it as? ArtifactValidation.Invalid }
            ?.result
            ?.failures
            .orEmpty()

    private fun List<ValidationFailure>.reasons() = map { Triple(it.code, it.path, it.details["reason"]) }

    private fun body(tree: ObjectNode): DashboardBody = ValidatorFakes.dashboardDocument(tree).body

    /** The worked document plus a second source pinning [SECOND_REF] (read by nothing: the fact concerns pins). */
    private fun withSecondSource(tree: ObjectNode): ObjectNode {
        val copy = tree.obj("sources[0]").deepCopy().put("name", "people_source")
        copy.putObject("pipeline").put("name", SECOND_REF.name).put("version", SECOND_REF.version)
        (tree.get("sources") as ArrayNode).add(copy)
        return tree
    }

    private companion object {
        const val END_USER = EndUserParameter.NAME
        val SECOND_REF = ArtifactRef("finance/pipelines/people", 2)
    }
}

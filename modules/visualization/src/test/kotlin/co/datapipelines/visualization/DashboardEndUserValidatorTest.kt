package co.datapipelines.visualization

import co.datapipelines.parameters.EndUserReading
import co.datapipelines.pipeline.EndUserParameter
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.TemplateRef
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
    fun `a version that reads the end user must provide a lookup`() {
        validate(fakes(declaring = true), body(DocumentFixtures.dashboard()))
            .shouldBeInstanceOf<ArtifactValidation.Invalid>()
            .result.failures
            .reasons() shouldBe
            listOf(Triple(DashboardErrorCodes.BODY_INVALID, "end_user_lookup", "end_user_lookup_missing"))
    }

    @Test
    fun `a required end_user_id is supplied at runtime when the reading version has a lookup`() {
        validate(fakes(declaring = true), body(DocumentFixtures.dashboard()).copy(endUserLookup = LOOKUP))
            .shouldBeInstanceOf<ArtifactValidation.Valid<DashboardDocument>>()
    }

    @Test
    fun `a lookup on a known nonreader is refused as unused`() {
        validate(fakes(declaring = false), body(DocumentFixtures.dashboard()).copy(endUserLookup = LOOKUP))
            .shouldBeInstanceOf<ArtifactValidation.Invalid>()
            .result.failures
            .reasons() shouldBe
            listOf(Triple(DashboardErrorCodes.BODY_INVALID, "end_user_lookup", "end_user_lookup_unused"))
    }

    @Test
    fun `a lookup on an unresolved source retains only the dependency failure`() {
        val draft = body(withSecondSource(DocumentFixtures.dashboard())).copy(endUserLookup = LOOKUP)
        validate(fakes(declaring = false), draft)
            .shouldBeInstanceOf<ArtifactValidation.Invalid>()
            .result.failures
            .reasons() shouldBe listOf(Triple(DashboardErrorCodes.DEPENDENCY_NOT_FOUND, "sources[1].pipeline", null))
    }

    @Test
    fun `a resolved reader still requires a lookup beside a missing source`() {
        val draft = body(withSecondSource(DocumentFixtures.dashboard()))
        validate(fakes(declaring = true), draft)
            .shouldBeInstanceOf<ArtifactValidation.Invalid>()
            .result.failures
            .reasons() shouldBe
            listOf(
                Triple(DashboardErrorCodes.DEPENDENCY_NOT_FOUND, "sources[1].pipeline", null),
                Triple(DashboardErrorCodes.BODY_INVALID, "end_user_lookup", "end_user_lookup_missing"),
            )
    }

    @Test
    fun `a resolved set whose reading is undecidable gives a definition dependency failure`() {
        val undecided = fakes(declaring = false)
        val set = undecided.sets.getValue(ValidatorFakes.SET_REF)
        undecided.sets[ValidatorFakes.SET_REF] = set.copy(readsEndUser = null)
        validate(undecided, body(DocumentFixtures.dashboard()).copy(endUserLookup = LOOKUP))
            .shouldBeInstanceOf<ArtifactValidation.Invalid>()
            .result.failures
            .single()
            .let { failure ->
                failure.code shouldBe DashboardErrorCodes.DEPENDENCY_NOT_FOUND
                failure.path shouldBe "parameter_set"
                failure.details shouldBe mapOf("kind" to "parameter_set", "reason" to "undecided")
            }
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
    fun `#1135 reads the end user - a set whose pickers read it makes a dashboard of non-declaring releases a reader`() {
        val fakes = fakes(declaring = false)
        val tree = DocumentFixtures.dashboard()
        fakes.dashboardValidator().readsEndUser(ValidatorFakes.WORKSPACE, body(tree)) shouldBe false
        fakes.sets[ValidatorFakes.SET_REF] = fakes.sets.getValue(ValidatorFakes.SET_REF).copy(readsEndUser = true)
        fakes.dashboardValidator().readsEndUser(ValidatorFakes.WORKSPACE, body(tree)) shouldBe true
    }

    @Test
    fun `#1135 reads the end user - an undecided, missing or DISCARDED set makes the answer unknown unless a release declares it`() {
        val tree = DocumentFixtures.dashboard()
        val undecided = fakes(declaring = false)
        undecided.sets[ValidatorFakes.SET_REF] = undecided.sets.getValue(ValidatorFakes.SET_REF).copy(readsEndUser = null)
        undecided.dashboardValidator().readsEndUser(ValidatorFakes.WORKSPACE, body(tree)) shouldBe null
        val missing = fakes(declaring = false).also { it.sets.clear() }
        missing.dashboardValidator().readsEndUser(ValidatorFakes.WORKSPACE, body(tree)) shouldBe null
        val discarded = fakes(declaring = false)
        discarded.sets[ValidatorFakes.SET_REF] =
            discarded.sets.getValue(ValidatorFakes.SET_REF).copy(status = PipelineVersionStatus.DISCARDED, readsEndUser = false)
        discarded.dashboardValidator().readsEndUser(ValidatorFakes.WORKSPACE, body(tree)) shouldBe null
        // A declaring release still decides it.
        val declaring = fakes(declaring = true)
        declaring.sets[ValidatorFakes.SET_REF] = declaring.sets.getValue(ValidatorFakes.SET_REF).copy(readsEndUser = null)
        declaring.dashboardValidator().readsEndUser(ValidatorFakes.WORKSPACE, body(tree)) shouldBe true
    }

    @Test
    fun `#1135 the set as a pin, and the production adapter's projection of the engine's reading`() {
        DashboardValidator.setPinOf(true) shouldBe setOf(END_USER)
        DashboardValidator.setPinOf(false) shouldBe emptySet()
        DashboardValidator.setPinOf(null) shouldBe null
        ParameterSetFacts.readsEndUser(EndUserReading.READS) shouldBe true
        ParameterSetFacts.readsEndUser(EndUserReading.DOES_NOT_READ) shouldBe false
        ParameterSetFacts.readsEndUser(EndUserReading.UNDECIDED) shouldBe null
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
        validate(fakes(declaring), body(DocumentFixtures.dashboard().also(mutate)).copy(endUserLookup = LOOKUP.takeIf { declaring }))
            .let { it as? ArtifactValidation.Invalid }
            ?.result
            ?.failures
            .orEmpty()

    private fun validate(
        fakes: ValidatorFakes.Fakes,
        body: DashboardBody,
    ): ArtifactValidation<DashboardDocument> =
        fakes.dashboardValidator().validate(
            ValidatorFakes.WORKSPACE,
            DashboardDocument("finance/monthly_revenue", body),
            requireReleasedSources = true,
        )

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
        val LOOKUP = EndUserLookup(TemplateRef("people/search.sql", 2), "school")
    }
}

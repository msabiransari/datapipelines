package co.datapipelines.pipeline

import co.datapipelines.pipeline.PipelineErrorCodes.Validation
import co.datapipelines.typesystem.LogicalType
import co.datapipelines.typesystem.ParameterCardinality
import co.datapipelines.typesystem.ParameterConstraints
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/**
 * #1124 D3 (record U5) — a pipeline parameter named `end_user_id` receives the end user's id from a dashboard's relay,
 * so its declaration has exactly one shape: `type: STRING`, `required: true`, single. Every other shape is refused at
 * save with `pipeline.validation.end_user_parameter_shape`, one failure per reason.
 */
class EndUserParameterRuleTest {
    private val validator = Fixtures.validator()
    private val workspaceId = java.util.UUID.randomUUID()

    @Test
    fun `the reserved name is end_user_id`() {
        EndUserParameter.NAME shouldBe "end_user_id"
    }

    @Test
    fun `a required single STRING is the accepted shape, constraints allowed`() {
        failuresFor(Parameter(LogicalType.STRING, required = true)).shouldBeEmpty()
        failuresFor(
            Parameter(
                LogicalType.STRING,
                required = true,
                cardinality = ParameterCardinality.SINGLE,
                constraints = ParameterConstraints(maxLength = 64, pattern = "^[A-Za-z0-9-]+$"),
            ),
        ).shouldBeEmpty()
    }

    @Test
    fun `another type is refused with reason type`() {
        reasonsFor(Parameter(LogicalType.INTEGER, required = true)) shouldContainExactly listOf("type")
    }

    @Test
    fun `an optional declaration is refused with reason not_required`() {
        reasonsFor(Parameter(LogicalType.STRING, required = false)) shouldContainExactly listOf("not_required")
    }

    @Test
    fun `a MULTI declaration is refused with reason cardinality`() {
        // MULTI is also cardinality_unsupported today; the reserved-name refusal says why THIS name cannot be a list.
        reasonsFor(Parameter(LogicalType.STRING, required = true, cardinality = ParameterCardinality.MULTI)) shouldContainExactly
            listOf("cardinality")
    }

    @Test
    fun `every wrong part is reported at once, at the parameter's path`() {
        val failures =
            failuresFor(Parameter(LogicalType.DATE, required = false, cardinality = ParameterCardinality.MULTI))
                .filter { it.code == Validation.END_USER_PARAMETER_SHAPE }
        failures.map { it.details["reason"] } shouldContainExactlyInAnyOrder listOf("type", "not_required", "cardinality")
        failures.map { it.path }.toSet() shouldBe setOf("parameters.end_user_id")
        failures.forEach { it.details["parameter"] shouldBe "end_user_id" }
    }

    @Test
    fun `the same shape under another name is an ordinary parameter`() {
        validator
            .validate(Fixtures.pipeline(parameters = mapOf("end_user" to Parameter(LogicalType.INTEGER))), workspaceId)
            .codes
            .shouldBeEmpty()
    }

    private fun failuresFor(parameter: Parameter) =
        validator.validate(Fixtures.pipeline(parameters = mapOf(EndUserParameter.NAME to parameter)), workspaceId).failures

    private fun reasonsFor(parameter: Parameter) =
        failuresFor(parameter).filter { it.code == Validation.END_USER_PARAMETER_SHAPE }.map { it.details["reason"] }
}

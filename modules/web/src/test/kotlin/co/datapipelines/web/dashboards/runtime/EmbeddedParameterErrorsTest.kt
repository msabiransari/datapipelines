package co.datapipelines.web.dashboards.runtime

import co.datapipelines.parameters.EvaluateResponse
import co.datapipelines.parameters.EvaluatedParameter
import co.datapipelines.parameters.OrgEcho
import co.datapipelines.parameters.ParameterDefinition
import co.datapipelines.parameters.ParameterError
import co.datapipelines.parameters.ParameterKind
import co.datapipelines.parameters.ParameterState
import co.datapipelines.parameters.ValueOrigin
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.LogicalType
import co.datapipelines.visualization.DashboardBody
import co.datapipelines.visualization.DashboardLayout
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * #1135 Security — a parameter's inline error as an embedded (`dashboard` key) caller reads it: the code, a fixed
 * sentence chosen by the code, and `details.reason` only when its word is on the allowlist. A failed selector whose
 * driver text and datasource name carry distinct markers leaves neither in the answer; a member's answer is unchanged.
 */
class EmbeddedParameterErrorsTest {
    private val body = DashboardBody(displayName = "board", visualizations = emptyList(), layout = DashboardLayout())

    private val failed =
        ParameterError(
            code = PipelineErrorCodes.Execution.DATASOURCE_UNREACHABLE,
            message = "ERROR: relation kids does not exist DRIVER-MARK-7f3 (end user alice-42)",
            details = mapOf("datasource" to "warehouse-IDENTITY-MARK-9c1", "reason" to "IDENTITY-MARK-9c1", "sql_state" to "42P01"),
        )

    private val constrained =
        ParameterError(
            code = "parameter.evaluate.constraint_violation",
            message = "value DRIVER-MARK-7f3 is longer than 4",
            details = mapOf("reason" to "max_length", "limit" to 4),
        )

    private fun response(vararg errors: ParameterError) =
        EvaluateResponse(
            id = UUID.fromString("defa0000-0000-0000-0000-000000001135"),
            name = "acme/school/children",
            version = 1,
            org = OrgEcho(null, null),
            parameters =
                listOf(
                    EvaluatedParameter(
                        ParameterDefinition("child", "Child", type = LogicalType.STRING, kind = ParameterKind.SELECT),
                        emptyList(),
                        ParameterState(null, ValueOrigin.NONE, null, false, false, false, emptyList(), errors.toList()),
                    ),
                ),
        )

    @Test
    fun `embedded - code, fixed sentence, allowlisted reason only - neither marker reaches the answer`() {
        val answer = RuntimeViews.parameters(response(failed, constrained), body, revision = 1, projectErrors = true)
        val errors =
            answer
                .path("parameters")
                .path(0)
                .path("state")
                .path("errors")
        errors.size() shouldBe 2
        errors.forEach { error -> error.fieldNames().asSequence().toSet() shouldBe setOf("code", "message", "details") }
        errors[0].path("code").asText() shouldBe PipelineErrorCodes.Execution.DATASOURCE_UNREACHABLE
        errors[0].path("message").asText() shouldBe EmbeddedParameterErrors.FALLBACK_SENTENCE
        errors[0].path("details").size() shouldBe 0
        errors[1].path("message").asText() shouldBe "This value isn't accepted here."
        errors[1].path("details").toString() shouldBe """{"reason":"max_length"}"""
        val wire = answer.toString()
        wire shouldNotContain "DRIVER-MARK-7f3"
        wire shouldNotContain "IDENTITY-MARK-9c1"
        wire shouldNotContain "alice-42"
    }

    @Test
    fun `a member's answer keeps the engine's own error - the projection is the embedded caller's only`() {
        val answer = RuntimeViews.parameters(response(failed), body, revision = 1)
        answer.toString() shouldContain "DRIVER-MARK-7f3"
    }

    @Test
    fun `every code has a sentence - its own or the fallback, never the engine's text`() {
        EmbeddedParameterErrors.sentenceFor("parameter.evaluate.required_missing") shouldBe "Choose a value to continue."
        EmbeddedParameterErrors.sentenceFor("parameter.evaluate.selectors_saturated") shouldContain "busy"
        EmbeddedParameterErrors.sentenceFor("parameter.evaluate.something_new") shouldBe EmbeddedParameterErrors.FALLBACK_SENTENCE
    }

    /**
     * #1135 r3 F7 — each closed code the served inline-errors table lists, the codes that share the fallback included,
     * is projected to its own row's sentence: the table is the projection, read from the served `dashboards-errors`.
     * The last row (codes no row names) is the fallback by its own words.
     */
    @Test
    fun `every code of the served inline-errors table is projected to its own row's sentence`() {
        val reference =
            requireNotNull(javaClass.getResourceAsStream("/skill/dashboards-errors.md")) { "the served reference on the classpath" }
                .bufferedReader()
                .use { it.readText() }
                .lines()
        val header = reference.indexOfFirst { it.startsWith("| code | details members | message") }
        val rows = reference.drop(header + 2).takeWhile { it.startsWith("|") }
        val checked =
            rows.flatMap { row ->
                val cells = Regex("(?<!\\\\)\\|").split(row.trim().removePrefix("|").removeSuffix("|")).map { it.trim() }
                val sentence =
                    Regex("\"([^\"]+)\"")
                        .find(cells[2])
                        ?.groupValues
                        ?.get(1)
                        .orEmpty()
                Regex("`([a-z_.]+)`")
                    .findAll(cells[0])
                    .map { it.groupValues[1] }
                    .map { code ->
                        code to (EmbeddedParameterErrors.sentenceFor(code) to sentence)
                    }.toList()
            }
        checked.filter { (_, pair) -> pair.first != pair.second } shouldBe emptyList()
        // Non-vacuity: the person-facing five and the closed codes that share the fallback.
        (checked.size >= CLOSED_INLINE_FLOOR) shouldBe true
        Regex("\"([^\"]+)\"").find(rows.last())?.groupValues?.get(1) shouldBe EmbeddedParameterErrors.FALLBACK_SENTENCE
    }

    @Test
    fun `the dashboard script's fallback words are the projection's - one sentence in two places, held equal`() {
        val script =
            requireNotNull(javaClass.getResourceAsStream("/static/js/datapipelines-dashboard.js")) { "dashboard script on the classpath" }
                .bufferedReader()
                .use { it.readText() }
        script shouldContain "\"${EmbeddedParameterErrors.FALLBACK_SENTENCE}\""
    }

    private companion object {
        const val CLOSED_INLINE_FLOOR = 15
    }
}

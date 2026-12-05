package co.datapipelines.application.dashboards

import co.datapipelines.application.dashboards.RefreshFixtures.bindLiteral
import co.datapipelines.application.dashboards.RefreshFixtures.bindParameter
import co.datapipelines.application.dashboards.RefreshFixtures.dashboard
import co.datapipelines.application.dashboards.RefreshFixtures.number
import co.datapipelines.application.dashboards.RefreshFixtures.occurrence
import co.datapipelines.application.dashboards.RefreshFixtures.source
import co.datapipelines.application.dashboards.RefreshFixtures.text
import co.datapipelines.pipeline.EndUserParameter
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.visualization.ActionScope
import co.datapipelines.visualization.DashboardErrorCodes
import co.datapipelines.visualization.DashboardValidator
import co.datapipelines.visualization.LiteralValue
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test

/**
 * #1124 D6 — the planner gives the end user's id to every needed source whose pinned release declares `end_user_id`,
 * AFTER the bindings and the overrides, and to no other source; the id is part of the invocation identity, and the
 * distinct-invocation count is unchanged (one end user per refresh).
 */
class RefreshPlannerEndUserTest {
    private val year = mapOf("year" to bindParameter("year"))

    private val body =
        dashboard(
            sources = listOf(source("people", "p/people", year), source("totals", "p/totals", year)),
            visualizations =
                listOf(
                    occurrence("v1", inputs = mapOf("main" to "people")),
                    occurrence("v2", inputs = mapOf("main" to "totals")),
                ),
        )

    private fun plan(
        tree: co.datapipelines.visualization.DashboardBody = body,
        endUser: EndUserArgument,
        values: Map<String, com.fasterxml.jackson.databind.JsonNode?> = mapOf("year" to number(2026)),
    ) = RefreshPlanner().plan(tree, ActionScope.ALL, emptyList(), values, endUser)

    @Test
    fun `a source whose release declares end_user_id receives the id as that parameter`() {
        val plan = plan(endUser = EndUserArgument("u-123", readers = setOf("people")))

        plan.invocationFor("people").parameters shouldBe mapOf("year" to number(2026), END_USER to text("u-123"))
    }

    @Test
    fun `a source whose release does not declare it is not passed it`() {
        val plan = plan(endUser = EndUserArgument("u-123", readers = setOf("people")))

        plan.invocationFor("totals").parameters shouldBe mapOf("year" to number(2026))
    }

    @Test
    fun `the id wins over anything the document or a selection put under that name`() {
        // A document saved before #1124 could carry such a binding (the validator refuses it now): a set parameter
        // named end_user_id — a browser selection — bound to the pipeline parameter, and an override of it.
        val tree =
            dashboard(
                sources =
                    listOf(
                        source("people", "p/people", mapOf(END_USER to bindParameter(END_USER))),
                        source("totals", "p/totals", mapOf(END_USER to bindLiteral(text("someone-else")))),
                    ),
                visualizations =
                    listOf(
                        occurrence("v1", inputs = mapOf("main" to "people")),
                        occurrence("v2", inputs = mapOf("main" to "totals")),
                    ),
                overrides = mapOf("people" to mapOf(END_USER to LiteralValue(text("override")))),
            )
        val plan = plan(tree, EndUserArgument("u-123", readers = setOf("people")), mapOf(END_USER to text("browser-says")))

        plan.invocationFor("people").parameters[END_USER] shouldBe text("u-123")
        // Not a reader: the name is dropped rather than passed from the document.
        plan.invocationFor("totals").parameters.containsKey(END_USER) shouldBe false
    }

    @Test
    fun `two end users never share an invocation identity, one end user per refresh keeps the count`() {
        val first = plan(endUser = EndUserArgument("u-1", readers = setOf("people", "totals")))
        val second = plan(endUser = EndUserArgument("u-2", readers = setOf("people", "totals")))

        first.invocationFor("people").id shouldNotBe second.invocationFor("people").id
        first.invocations.size shouldBe second.invocations.size
        // The static bound the validator enforces is unchanged by the id: still one per distinct document identity.
        first.invocations.size shouldBe DashboardValidator.distinctInvocations(body)
    }

    @Test
    fun `a reader without an id is refused, never run with an empty value`() {
        val error = shouldThrow<DatapipelinesException> { plan(endUser = EndUserArgument(null, readers = setOf("people"))) }
        error.code shouldBe DashboardErrorCodes.END_USER_MISSING
    }

    @Test
    fun `the argument prints no id`() {
        EndUserArgument("u-secret-marker", readers = setOf("people")).toString() shouldNotContain "u-secret-marker"
    }

    private companion object {
        const val END_USER = EndUserParameter.NAME
    }
}

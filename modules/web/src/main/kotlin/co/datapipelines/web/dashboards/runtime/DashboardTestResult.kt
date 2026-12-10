package co.datapipelines.web.dashboards.runtime

import co.datapipelines.application.dashboards.RefreshEvent
import co.datapipelines.parameters.EvaluateResponse
import co.datapipelines.parameters.ParameterErrorCodes
import co.datapipelines.parameters.ParameterState
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.ValidationFailure
import co.datapipelines.visualization.ArtifactVersion
import co.datapipelines.visualization.DashboardBody
import co.datapipelines.visualization.RefreshStatus
import java.util.UUID

/** Only schema-defined fields are copied out of validation, evaluation and refresh events. */
internal class DashboardTestResult(
    private val served: ArtifactVersion<DashboardBody>,
    private val parameterNames: List<String>,
    private val correlation: UUID,
) {
    private val cards = mutableMapOf<String, Card>()
    private val sources = mutableMapOf<String, UUID>()
    private val parameters = mutableMapOf<String, Parameter>()

    private data class Parameter(
        val state: String,
        val optionCount: Int?,
        val selectedCount: Int?,
        val code: String?,
    )

    private data class Card(
        val state: String,
        val rows: Int?,
        val code: String?,
    )

    fun evaluated(response: EvaluateResponse) {
        response.parameters.forEach { parameter(it.definition.name, it.state) }
    }

    fun parameter(
        name: String,
        state: ParameterState,
    ) {
        val error = state.errors.firstOrNull()?.code
        val selected =
            when (val value = state.value) {
                is List<*> -> value.size
                null -> if (error == null || error == ParameterErrorCodes.EVALUATE_REQUIRED_MISSING) 0 else null
                else -> 1
            }
        val options = state.options?.size?.takeIf { error == null || error == ParameterErrorCodes.EVALUATE_REQUIRED_MISSING }
        parameters[name] = Parameter(if (error == null) "ok" else "failed", options, selected, error)
    }

    fun record(event: RefreshEvent) {
        when (event) {
            is RefreshEvent.SourceStarted -> sources[event.source] = event.executionId
            is RefreshEvent.VisualizationData -> cards[event.name] = Card("ok", event.rows, null)
            is RefreshEvent.VisualizationStatus -> status(event)
            else -> Unit
        }
    }

    private fun status(event: RefreshEvent.VisualizationStatus) {
        when (event.state) {
            "no-data" -> {
                cards[event.name] = Card("empty", 0, null)
            }

            "error" -> {
                val timedOut = event.reasonCode in TIMEOUT_CODES
                cards[event.name] = Card(if (timedOut) "timed_out" else "failed", null, event.reasonCode.takeUnless { timedOut })
            }

            "abort" -> {
                cards[event.name] = Card("cancelled", null, null)
            }
        }
    }

    fun invalid(failures: List<ValidationFailure>): Any =
        metadata() +
            mapOf(
                "valid" to false,
                "failures" to failures.map { mapOf("path" to schemaPath(it.path), "code" to it.code) },
            )

    fun summary(
        refreshId: UUID?,
        state: String,
        cleanup: String,
        code: String? = null,
    ): Any =
        metadata() +
            mapOf(
                "valid" to true,
                "refresh_id" to refreshId?.toString(),
                "state" to state,
                "cleanup" to cleanup,
                "parameters" to parameterNames.map { parameter(it, state) },
                "cards" to served.body.visualizations.map { card(it.name, it.inputs.values.map { input -> input.source }, state, code) },
            )

    private fun metadata(): Map<String, Any> =
        mapOf("id" to served.record.id.toString(), "version" to served.detail.version, "body_hash" to served.detail.bodyHash)

    private fun parameter(
        name: String,
        terminal: String,
    ): Any {
        val outcome = parameters[name] ?: Parameter(terminal, null, null, null)
        return mapOf(
            "name" to name,
            "state" to outcome.state,
            "option_count" to outcome.optionCount,
            "selected_count" to outcome.selectedCount,
            "error" to error(outcome.code),
        )
    }

    private fun card(
        name: String,
        dependencies: List<String>,
        terminal: String,
        code: String?,
    ): Any {
        val outcome = cards[name] ?: Card(terminal, null, code)
        val ids = dependencies.map { sources[it] }.distinct()
        return mapOf(
            "id" to name,
            "state" to outcome.state,
            "row_count" to outcome.rows,
            "execution_id" to ids.singleOrNull()?.toString(),
            "error" to error(outcome.code),
        )
    }

    private fun error(code: String?): Any? = code?.let { mapOf("code" to it, "correlation_id" to correlation.toString()) }

    private fun schemaPath(path: String): String {
        val result = StringBuilder()
        var dynamic = false
        for (part in PATH_PART.findAll(path)) {
            val field = part.value
            if (dynamic || (field !in FIELDS && !field.matches(INDEX))) break
            if (result.isNotEmpty() && !field.startsWith("[")) result.append('.')
            result.append(field)
            dynamic = field in OPEN_OBJECTS
        }
        return result.toString().ifEmpty { "$" }
    }

    companion object {
        fun state(status: RefreshStatus): String =
            when (status) {
                RefreshStatus.COMPLETED -> "completed"
                RefreshStatus.ABORTED -> "cancelled"
                RefreshStatus.TIMED_OUT -> "timed_out"
                else -> "failed"
            }

        private val TIMEOUT_CODES =
            setOf(PipelineErrorCodes.Execution.TIMEOUT, PipelineErrorCodes.Node.TIMEOUT, PipelineErrorCodes.Node.QUERY_TIMEOUT)
        private val PATH_PART = Regex("[A-Za-z_][A-Za-z_0-9]*|\\[\\d+]")
        private val INDEX = Regex("\\[\\d+]")
        private val OPEN_OBJECTS =
            setOf("inputs", "parameters", "outgoing_overrides", "parameter_scopes", "parameter_placements", "bindings")
        private val FIELDS =
            setOf(
                "name",
                "display_name",
                "description",
                "sources",
                "pipeline",
                "version",
                "visualizations",
                "visualization",
                "type",
                "timeout_seconds",
                "groups",
                "members",
                "actions",
                "scope",
                "targets",
                "initial",
                "action_controls",
                "action",
                "label",
                "parameter",
                "parameter_set",
                "parameter_state",
                "dashboard",
                "visible",
                "enabled",
                "layout",
                "grid",
                "columns",
                "breakpoint_px",
                "position",
                "x",
                "y",
                "w",
                "h",
                "timeouts",
                "refresh_seconds",
                "end_user_lookup",
                "template",
                "datasource",
            ) + OPEN_OBJECTS
    }
}

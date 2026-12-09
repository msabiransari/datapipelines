package co.datapipelines.web.dashboards

import co.datapipelines.datasources.DatasourceErrorCodes
import co.datapipelines.parameters.EndUserLookupSql
import co.datapipelines.parameters.SelectorAdmission
import co.datapipelines.parameters.SelectorRun
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.visualization.DashboardErrorCodes
import co.datapipelines.web.api.ApiException
import co.datapipelines.web.dashboards.runtime.EndUserHeader
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode

internal object EndUserLookupResults {
    private const val RESULT_LIMIT = 20
    const val CANDIDATE_LIMIT = RESULT_LIMIT + 1
    private const val MAX_LABEL_CODE_POINTS = 200
    private const val MAX_LABEL_BYTES = 800

    data class Answer(
        val body: ObjectNode,
        val count: Int,
    )

    fun answer(admission: SelectorAdmission?): Answer =
        when (admission) {
            null -> throw lookupError(DashboardErrorCodes.LOOKUP_TIMEOUT)
            SelectorAdmission.Saturated -> throw lookupError(DashboardErrorCodes.LOOKUP_SATURATED)
            is SelectorAdmission.Completed -> decode(admission.run)
        }

    private fun decode(run: SelectorRun): Answer =
        when (run) {
            is SelectorRun.Rows -> rows(run)
            is SelectorRun.Unreachable -> throw lookupError(DashboardErrorCodes.LOOKUP_QUERY_FAILED)
            is SelectorRun.Failed -> throw lookupError(failureCode(run))
        }

    private fun failureCode(run: SelectorRun.Failed): String =
        when {
            run.code == PipelineErrorCodes.Node.QUERY_TIMEOUT -> {
                DashboardErrorCodes.LOOKUP_TIMEOUT
            }

            run.code == DatasourceErrorCodes.NOT_FOUND || run.details["reason"] == "read_only_gate" -> {
                DashboardErrorCodes.LOOKUP_DEPENDENCY_UNAVAILABLE
            }

            else -> {
                DashboardErrorCodes.LOOKUP_QUERY_FAILED
            }
        }

    private fun rows(run: SelectorRun.Rows): Answer {
        val columns =
            when (val metadata = EndUserLookupSql.metadata(run.columns)) {
                is EndUserLookupSql.Metadata.Valid -> metadata.columns
                is EndUserLookupSql.Metadata.Invalid -> invalidRow(metadata.problem.reason)
            }
        val ids = mutableSetOf<String>()
        val candidates = run.rows.take(CANDIDATE_LIMIT).map { choice(it, columns, ids) }
        val answer = JsonNodeFactory.instance.objectNode()
        val choices = candidates.take(RESULT_LIMIT)
        answer.putArray("end_users").also { array -> choices.forEach(array::add) }
        answer.put("truncated", candidates.size > RESULT_LIMIT)
        return Answer(answer, choices.size)
    }

    private fun choice(
        row: List<Any?>,
        columns: EndUserLookupSql.Columns,
        ids: MutableSet<String>,
    ): ObjectNode {
        val id = row.getOrNull(columns.value) as? String
        val label = row.getOrNull(columns.displayValue) as? String
        when {
            id == null || label == null -> invalidRow("type")
            EndUserHeader.parse(listOf(id)) !is EndUserHeader.Parsed.Present -> invalidRow("value")
            !validLabel(label) -> invalidRow("label")
            !ids.add(id) -> invalidRow("duplicate")
        }
        return JsonNodeFactory.instance
            .objectNode()
            .put("value", id)
            .put("display_value", label)
    }

    private fun validLabel(label: String): Boolean =
        label.codePointCount(0, label.length) in 1..MAX_LABEL_CODE_POINTS &&
            label.toByteArray(Charsets.UTF_8).size <= MAX_LABEL_BYTES &&
            Charsets.UTF_8.newEncoder().canEncode(label)

    private fun invalidRow(reason: String): Nothing = throw lookupError(DashboardErrorCodes.LOOKUP_INVALID_ROW, mapOf("reason" to reason))
}

internal fun lookupError(
    code: String,
    details: Map<String, String> = emptyMap(),
): ApiException = ApiException(code, requireNotNull(END_USER_LOOKUP_MESSAGES[code]), details)

private val END_USER_LOOKUP_MESSAGES =
    mapOf(
        DashboardErrorCodes.LOOKUP_INVALID_REQUEST to "Check the search text or dashboard version.",
        DashboardErrorCodes.LOOKUP_ABSENT to "This dashboard version has no end-user lookup.",
        DashboardErrorCodes.LOOKUP_DEPENDENCY_UNAVAILABLE to "A dependency of this lookup is unavailable.",
        DashboardErrorCodes.LOOKUP_INVALID_ROW to "The lookup returned an invalid result.",
        DashboardErrorCodes.LOOKUP_TIMEOUT to "The lookup timed out.",
        DashboardErrorCodes.LOOKUP_SATURATED to "The lookup is busy. Try again shortly.",
        DashboardErrorCodes.LOOKUP_QUERY_FAILED to "The lookup query could not be completed.",
    )

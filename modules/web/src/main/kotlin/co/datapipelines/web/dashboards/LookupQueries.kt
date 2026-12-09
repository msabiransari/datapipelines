package co.datapipelines.web.dashboards

import co.datapipelines.datasources.Datasource
import co.datapipelines.datasources.DatasourceRepository
import co.datapipelines.parameters.EndUserLookupSql
import co.datapipelines.parameters.ParametersConfig
import co.datapipelines.parameters.SelectorAdmission
import co.datapipelines.parameters.SelectorLabel
import co.datapipelines.parameters.SelectorPool
import co.datapipelines.parameters.SelectorRun
import co.datapipelines.parameters.SelectorRunner
import co.datapipelines.pipeline.TemplateType
import co.datapipelines.pipeline.ValidationFailure
import co.datapipelines.templates.TemplateRenderException
import co.datapipelines.templates.WorkspaceTemplateEngines
import co.datapipelines.visualization.DashboardErrorCodes
import co.datapipelines.visualization.DashboardLookupPreparation
import co.datapipelines.visualization.EndUserLookup
import co.datapipelines.visualization.LookupPreparation
import com.fasterxml.jackson.databind.JsonNode
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

/** The same inspected SQL and the same selector pool serve trial runs and authorized searches. */
internal class LookupQueries(
    private val templates: LookupTemplates,
    private val engines: WorkspaceTemplateEngines,
    private val datasources: DatasourceRepository,
    private val runner: SelectorRunner,
    private val pool: SelectorPool,
    private val config: ParametersConfig,
) : DashboardLookupPreparation {
    data class Query(
        val sql: EndUserLookupSql,
        val datasource: Datasource,
        val datasourceMark: Pair<Instant, Instant>,
        val templates: LookupTemplateClosure,
    )

    enum class Problem(val path: String, val reason: String, val message: String) {
        TEMPLATE("template", "end_user_lookup_template", "The lookup template or an imported library is unavailable."),
        DATASOURCE("datasource", "end_user_lookup_datasource", "The lookup datasource must be visible and match the template dialect."),
        BINDS("template", "end_user_lookup_bind", "The lookup query must bind :search as its only parameter."),
        ORDER("template", "end_user_lookup_order", "The lookup query must include ORDER BY."),
        COLUMNS("template", "end_user_lookup_columns", "The lookup query must return exactly the text columns value and display_value."),
        QUERY("template", "end_user_lookup_query", "The read-only lookup query could not be verified on the datasource."),
        ;

        fun failure(): ValidationFailure {
            val code =
                if (this == TEMPLATE || this == DATASOURCE) DashboardErrorCodes.DEPENDENCY_NOT_FOUND else DashboardErrorCodes.BODY_INVALID
            return ValidationFailure(code, "end_user_lookup.$path", message, mapOf("reason" to reason))
        }
    }

    class CannotPrepare(val problem: Problem) : RuntimeException(problem.message)

    @Suppress("ReturnCount") // each unsuccessful trial has its own validation outcome
    override fun prepare(
        workspaceId: UUID,
        lookup: EndUserLookup,
        requireReleased: Boolean,
        incomingTemplates: List<JsonNode>,
    ): LookupPreparation {
        val query =
            try {
                inspect(workspaceId, lookup, requireReleased, incomingTemplates)
            } catch (e: CannotPrepare) {
                return LookupPreparation.Refused(e.problem.failure())
            }
        val trial = runBlocking { withTimeoutOrNull(config.evaluateTimeoutSeconds.seconds) { run(query, TRIAL_SEARCH, TRIAL_ROWS) } }
        val transcribed = (trial as? SelectorAdmission.Completed)?.run as? SelectorRun.Rows
            ?: return LookupPreparation.Refused(Problem.QUERY.failure())
        if (EndUserLookupSql.columns(transcribed.columns) == null) return LookupPreparation.Refused(Problem.COLUMNS.failure())
        return LookupPreparation.Ready { released -> recheck(workspaceId, query, released) }
    }

    fun inspect(
        workspaceId: UUID,
        lookup: EndUserLookup,
        requireReleased: Boolean,
        incoming: List<JsonNode> = emptyList(),
    ): Query {
        val datasource = datasources.findVisibleByName(lookup.datasource, workspaceId) ?: refuse(Problem.DATASOURCE)
        val closure = templates.capture(workspaceId, incoming, requireReleased)
        val ref = lookup.template
        val root = closure.lookup(ref.id, ref.version) ?: refuse(Problem.TEMPLATE)
        if (root.type != TemplateType.SQL || root.isLibrary || !closure.importsResolve(root)) refuse(Problem.TEMPLATE)
        if (root.dialect != datasource.dialect) refuse(Problem.DATASOURCE)
        if (!closure.usesOnly(ref, EndUserLookupSql.SEARCH_BIND)) refuse(Problem.BINDS)
        val rendered =
            try {
                engines.engineOver(closure).use { engine -> engine.render(ref, emptyMap()) }
            } catch (_: TemplateRenderException) {
                refuse(Problem.QUERY)
            }
        val sql =
            when (val verdict = EndUserLookupSql.inspect(rendered, datasource.dialect)) {
                EndUserLookupSql.Inspection.Refused.BINDS -> refuse(Problem.BINDS)
                EndUserLookupSql.Inspection.Refused.ORDER -> refuse(Problem.ORDER)
                is EndUserLookupSql.Inspection.Accepted -> verdict.query
            }
        return Query(sql, datasource.toDatasource(), datasource.createdAt to datasource.updatedAt, closure)
    }

    suspend fun search(query: Query, text: String, maxRows: Int): SelectorAdmission =
        withTimeout(config.evaluateTimeoutSeconds.seconds) { run(query, text, maxRows) }

    private suspend fun run(query: Query, text: String, maxRows: Int): SelectorAdmission =
        pool.run(
            SelectorLabel("dashboard", "end_user_lookup", query.datasource.name),
            query.sql.task(runner, query.datasource, text, maxRows),
        )

    private fun recheck(workspaceId: UUID, query: Query, requireReleased: Boolean): ValidationFailure? {
        val current = datasources.findVisibleByName(query.datasource.name, workspaceId)
        return when {
            current == null || (current.createdAt to current.updatedAt) != query.datasourceMark -> Problem.DATASOURCE.failure()
            !query.templates.stillMatches(requireReleased) -> Problem.TEMPLATE.failure()
            else -> null
        }
    }

    private fun refuse(problem: Problem): Nothing = throw CannotPrepare(problem)

    private companion object {
        const val TRIAL_SEARCH = "sample"
        const val TRIAL_ROWS = 2
    }
}

package co.datapipelines.web.dashboards

import co.datapipelines.datasources.DatasourceGraphFacts
import co.datapipelines.datasources.DatasourceRepository
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.TemplateRef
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
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.templates.TemplateVersion
import co.datapipelines.templates.WorkspaceTemplateEngines
import co.datapipelines.visualization.DashboardErrorCodes
import co.datapipelines.visualization.DashboardLookupPreparation
import co.datapipelines.visualization.EndUserLookup
import co.datapipelines.visualization.LookupPreparation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

/** The same inspected SQL and the same selector pool serve trial runs and authorized searches. */
internal class LookupQueries(
    private val templates: TemplateRepository,
    private val engines: WorkspaceTemplateEngines,
    private val datasources: DatasourceRepository,
    private val runner: SelectorRunner,
    private val pool: SelectorPool,
    private val config: ParametersConfig,
) : DashboardLookupPreparation {
    data class Query(
        val sql: EndUserLookupSql,
        val datasource: DatasourceGraphFacts,
        val templates: LookupTemplateClosure,
        val workspaceId: UUID,
    )

    enum class Problem(val path: String, val reason: String, val message: String) {
        TEMPLATE("template", "end_user_lookup_template", "The lookup template or an imported library is unavailable."),
        DATASOURCE("datasource", "end_user_lookup_datasource", "The lookup datasource must match the template dialect."),
        BINDS("template", "end_user_lookup_bind", "The lookup query must bind :search as its only parameter."),
        ORDER("template", "end_user_lookup_order", "The lookup query must include ORDER BY."),
        COLUMNS("template", "end_user_lookup_columns", "The lookup query must return exactly the text columns value and display_value."),
        QUERY("template", "end_user_lookup_query", "The read-only lookup query could not be verified on the datasource."),
        ;

        fun failure(): ValidationFailure = invalid(path, reason, message)
    }

    class CannotPrepare(val failure: ValidationFailure) : RuntimeException(failure.message)

    @Suppress("ReturnCount") // each unsuccessful trial has its own validation outcome
    override fun prepare(
        workspaceId: UUID,
        lookup: EndUserLookup,
        requireReleased: Boolean,
    ): LookupPreparation {
        val query =
            try {
                inspect(workspaceId, lookup, requireReleased)
            } catch (e: CannotPrepare) {
                return LookupPreparation.Refused(e.failure)
            }
        val trial = runBlocking { withTimeoutOrNull(config.evaluateTimeoutSeconds.seconds) { run(query, TRIAL_SEARCH, TRIAL_ROWS) } }
        val transcribed = (trial as? SelectorAdmission.Completed)?.run as? SelectorRun.Rows
            ?: return LookupPreparation.Refused(Problem.QUERY.failure())
        if (EndUserLookupSql.metadata(transcribed.columns) is EndUserLookupSql.Metadata.Invalid) {
            return LookupPreparation.Refused(Problem.COLUMNS.failure())
        }
        return LookupPreparation.Ready { released -> recheck(query, released) }
    }

    fun inspect(
        workspaceId: UUID,
        lookup: EndUserLookup,
        requireReleased: Boolean,
    ): Query {
        val datasource = visibleDatasource(lookup.datasource, workspaceId)
            ?: throw CannotPrepare(missingDatasource(lookup.datasource))
        val closure = LookupTemplateClosure(templates, workspaceId, requireReleased)
        val ref = lookup.template
        val root = closure.lookup(ref.id, ref.version) ?: refuseUnavailable(closure, requireReleased)
        if (root.type != TemplateType.SQL || root.isLibrary) refuse(Problem.TEMPLATE)
        if (!closure.importsResolve(root)) refuseUnavailable(closure, requireReleased)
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
        return Query(sql, datasource, closure, workspaceId)
    }

    suspend fun search(query: Query, text: String, maxRows: Int): SelectorAdmission? =
        withTimeoutOrNull(config.evaluateTimeoutSeconds.seconds) { run(query, text, maxRows) }

    private suspend fun run(query: Query, text: String, maxRows: Int): SelectorAdmission {
        val resolver = runner.resolver(query.workspaceId)
        return pool.run(
            SelectorLabel("dashboard", "end_user_lookup", query.datasource.name),
            query.sql.task(runner, query.datasource.name, text, maxRows) { name ->
                val datasource = resolver.resolve(name)
                val facts = visibleDatasource(name, query.workspaceId)
                datasource?.takeIf { facts != null && facts.matches(query.datasource) && it.dialect == facts.dialect }
            },
        )
    }

    private fun recheck(query: Query, requireReleased: Boolean): ValidationFailure? {
        val name = query.datasource.name
        val current = visibleDatasource(name, query.workspaceId)
        return when {
            current == null -> missingDatasource(name)
            current.dialect != query.datasource.dialect -> Problem.DATASOURCE.failure()
            !current.matches(query.datasource) -> changed("datasource")
            else -> query.templates.recheck(requireReleased, ::missingTemplate) { changed("template") }
        }
    }

    private fun visibleDatasource(name: String, workspaceId: UUID): DatasourceGraphFacts? =
        datasources.findVisibleGraphFacts(listOf(name), workspaceId).singleOrNull()

    private fun DatasourceGraphFacts.matches(captured: DatasourceGraphFacts): Boolean =
        incarnationId == captured.incarnationId && generation == captured.generation

    private fun refuse(problem: Problem): Nothing = throw CannotPrepare(problem.failure())

    private fun refuseUnavailable(closure: LookupTemplateClosure, released: Boolean): Nothing {
        val missing = closure.firstUnavailable() ?: refuse(Problem.TEMPLATE)
        throw CannotPrepare(missingTemplate(missing.key, missing.value, released))
    }

    private fun missingTemplate(ref: TemplateRef, status: PipelineVersionStatus?, released: Boolean): ValidationFailure =
        ValidationFailure(
            if (released && status != null) DashboardErrorCodes.RELEASE_DEPENDENCY_NOT_RELEASED
            else DashboardErrorCodes.DEPENDENCY_NOT_FOUND,
            "end_user_lookup.template",
            "An exact template version required by the lookup is unavailable.",
            mapOf("kind" to "template", "name" to safeLookupName(ref.id), "version" to ref.version, "status" to (status?.name ?: "MISSING")),
        )

    private companion object {
        const val TRIAL_SEARCH = "sample"
        const val TRIAL_ROWS = 2

        fun missingDatasource(name: String): ValidationFailure =
            ValidationFailure(
                DashboardErrorCodes.DEPENDENCY_NOT_FOUND,
                "end_user_lookup.datasource",
                "The lookup datasource is unavailable in this workspace.",
                mapOf("kind" to "datasource", "name" to safeLookupName(name)),
            )

        fun changed(path: String) = invalid(path, "end_user_lookup_changed", "A lookup dependency changed. Submit the operation again.")

        fun invalid(path: String, reason: String, message: String) =
            ValidationFailure(DashboardErrorCodes.BODY_INVALID, "end_user_lookup.$path", message, mapOf("reason" to reason))
    }
}

private fun safeLookupName(value: String): String = value.take(200).map { if (it.isISOControl()) '\uFFFD' else it }.joinToString("")

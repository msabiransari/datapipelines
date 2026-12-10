package co.datapipelines.web.dashboards

import co.datapipelines.auth.AuditEventSink
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.visualization.ArtifactVersion
import co.datapipelines.visualization.DashboardBody
import co.datapipelines.visualization.DashboardErrorCodes
import co.datapipelines.web.api.ApiException
import co.datapipelines.web.dashboards.runtime.DashboardAuditEvents
import co.datapipelines.web.dashboards.runtime.DashboardRuntimeResolver
import java.util.UUID

/** Runs the authorized lookup on a dashboard version already selected by the caller's surface. */
internal class DashboardEndUserSearch(
    private val resolver: DashboardRuntimeResolver,
    private val lookups: LookupQueries,
    private val audit: AuditEventSink,
) {
    suspend fun execute(
        workspaceId: UUID,
        served: ArtifactVersion<DashboardBody>,
        search: String?,
    ): EndUserLookupResults.Answer {
        resolveDependencies(workspaceId, served)
        val term = search?.takeIf { it.codePointCount(0, it.length) in MIN_SEARCH..MAX_SEARCH } ?: throw invalidLookupArgument("search")
        val lookup = served.body.endUserLookup ?: throw lookupError(DashboardErrorCodes.LOOKUP_ABSENT)
        val query = prepareQuery(workspaceId, served, lookup)
        return EndUserLookupResults.answer(lookups.search(query, term, EndUserLookupResults.CANDIDATE_LIMIT))
    }

    private fun prepareQuery(
        workspaceId: UUID,
        served: ArtifactVersion<DashboardBody>,
        lookup: co.datapipelines.visualization.EndUserLookup,
    ): LookupQueries.Query =
        try {
            lookups.inspect(workspaceId, lookup, served.detail.status == PipelineVersionStatus.RELEASED)
        } catch (failure: LookupQueries.CannotPrepare) {
            throw lookupError(
                if (failure.failure.details["reason"] == LookupQueries.Problem.QUERY.reason) {
                    DashboardErrorCodes.LOOKUP_QUERY_FAILED
                } else {
                    DashboardErrorCodes.LOOKUP_DEPENDENCY_UNAVAILABLE
                },
            )
        }

    private fun resolveDependencies(
        workspaceId: UUID,
        served: ArtifactVersion<DashboardBody>,
    ) {
        try {
            resolver.resolveDependencies(workspaceId, served)
        } catch (failure: ApiException) {
            if (failure.code != DashboardErrorCodes.RUNTIME_DEPENDENCY_MISSING ||
                failure.details["dependency"] != "end_user_lookup.template"
            ) {
                throw failure
            }
            throw lookupError(DashboardErrorCodes.LOOKUP_DEPENDENCY_UNAVAILABLE)
        }
    }

    fun tracking(
        workspaceId: UUID,
        dashboardId: UUID,
        userId: UUID,
        keyId: String? = null,
    ): SearchAudit = SearchAudit { version, count -> record(workspaceId, dashboardId, userId, version, count, keyId) }

    private fun record(
        workspaceId: UUID,
        dashboardId: UUID,
        userId: UUID,
        version: Int?,
        count: Int,
        keyId: String?,
    ) {
        audit.log(
            event = DashboardAuditEvents.END_USER_SEARCH,
            userId = userId,
            keyId = keyId,
            details =
                buildMap {
                    put("workspace_id", workspaceId.toString())
                    put("dashboard_id", dashboardId.toString())
                    version?.let { put("dashboard_version", it) }
                    put("result_count", count)
                },
        )
    }

    private companion object {
        const val MIN_SEARCH = 2
        const val MAX_SEARCH = 100
    }
}

internal fun invalidLookupArgument(field: String): ApiException =
    lookupError(
        DashboardErrorCodes.LOOKUP_INVALID_REQUEST,
        mapOf("field" to field),
    )

/** Captures resolution metadata together with the first terminal count, before the audit sink can block. */
internal class SearchAudit(
    private val record: (Int?, Int) -> Unit,
) {
    private var version: Int? = null
    private var finished = false

    @Synchronized
    fun resolved(version: Int) {
        if (!finished) this.version = version
    }

    @Synchronized
    fun claim(count: Int): (() -> Unit)? {
        if (finished) return null
        finished = true
        val resolvedVersion = version
        return { record(resolvedVersion, count) }
    }
}

package co.datapipelines.web.dashboards

import co.datapipelines.application.lens.PromoterLens
import co.datapipelines.auth.AuditEventSink
import co.datapipelines.auth.Permission
import co.datapipelines.auth.RequiredScope
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.visualization.ArtifactVersion
import co.datapipelines.visualization.DashboardBody
import co.datapipelines.visualization.DashboardErrorCodes
import co.datapipelines.visualization.DashboardService
import co.datapipelines.web.api.ApiException
import co.datapipelines.web.api.currentPrincipal
import co.datapipelines.web.config.WebSurfaceConfiguration
import co.datapipelines.web.dashboards.runtime.DashboardAuditEvents
import co.datapipelines.web.dashboards.runtime.DashboardRuntimeResolver
import co.datapipelines.web.dashboards.runtime.EndUserHeader
import co.datapipelines.web.dashboards.runtime.RuntimeRequests
import co.datapipelines.web.visualizations.ArtifactFamily
import com.fasterxml.jackson.databind.node.ObjectNode
import jakarta.servlet.http.HttpServletRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import org.springframework.http.CacheControl
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.context.request.NativeWebRequest
import org.springframework.web.context.request.async.DeferredResult
import org.springframework.web.context.request.async.DeferredResultProcessingInterceptor
import org.springframework.web.context.request.async.WebAsyncUtils
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** First-party member search against the lookup on the same exact dashboard version as the runtime. */
@RestController
@RequestMapping("/api/v1/dashboards")
internal class DashboardEndUserSearchController(
    private val dashboards: DashboardService,
    private val lens: PromoterLens,
    private val resolver: DashboardRuntimeResolver,
    private val lookups: LookupQueries,
    private val audit: AuditEventSink,
    private val scope: WebSurfaceConfiguration.ExecutionCoroutineScope,
) {
    @Suppress("TooGenericExceptionCaught") // Send work failures through MVC's error handling after recording the outcome.
    @PostMapping("/{id}/end-users/search", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @RequiredScope(Permission.DASHBOARD_VIEW_AS)
    fun search(
        @PathVariable id: UUID,
        @RequestBody body: String,
        request: HttpServletRequest,
    ): DeferredResult<ResponseEntity<ObjectNode>> {
        val principal = currentPrincipal()
        if (!EndUserHeader.mayViewAs(principal)) {
            throw ApiException(PipelineErrorCodes.Auth.SESSION_REQUIRED, "An interactive session is required to search for an end user.")
        }
        val workspaceId = principal.requireWorkspace().id
        val result = DeferredResult<ResponseEntity<ObjectNode>>(0L)
        val search = SearchCompletion(workspaceId, id, principal.userId, result)
        val work =
            scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                try {
                    val searchBody = RuntimeRequests.tree(body)
                    val view = lens.viewFor(principal).dashboards
                    val served = served(workspaceId, view, id, searchBody)
                    search.version.set(served.detail.version)
                    val answer = execute(workspaceId, served, searchBody)
                    search.finish(answer.count) {
                        result.setResult(ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(answer.body))
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    search.finish(0) { result.setErrorResult(failure) }
                }
            }
        result.onError { error ->
            search.cancel(error.javaClass.simpleName, { work.cancel() }, error)
        }
        result.onCompletion {
            search.cancel("request_completed", { work.cancel() })
        }
        work.invokeOnCompletion { error ->
            if (error != null) search.cancel("work_cancelled", {}, error)
        }
        WebAsyncUtils.getAsyncManager(request).registerDeferredResultInterceptor(
            result,
            object : DeferredResultProcessingInterceptor {
                // MVC starts the servlet async lifecycle and installs its callbacks before entering this hook.
                override fun <T> preProcess(
                    request: NativeWebRequest,
                    deferredResult: DeferredResult<T>,
                ) {
                    work.start()
                }
            },
        )
        return result
    }

    private fun served(
        workspaceId: UUID,
        view: ReadLens,
        id: UUID,
        body: ObjectNode,
    ): ArtifactVersion<DashboardBody> {
        val requested = body.get("version")
        val version = requested?.takeIf { it.isIntegralNumber && it.canConvertToInt() && it.asInt() > 0 }?.asInt()
        if (requested != null && version == null) {
            rejectMalformedVersion(workspaceId, view, id)
        }
        val served =
            if (version == null) {
                dashboards.findServed(workspaceId, view, id)
            } else {
                dashboards.findServedVersion(workspaceId, view, id, version)
            }
        return served ?: throw ArtifactFamily.DASHBOARD.notFound(id.toString(), version)
    }

    private fun rejectMalformedVersion(
        workspaceId: UUID,
        view: ReadLens,
        id: UUID,
    ): Nothing {
        dashboards.auditIdentity(workspaceId, view, id) ?: throw ArtifactFamily.DASHBOARD.notFound(id.toString())
        throw invalid("version")
    }

    private suspend fun execute(
        workspaceId: UUID,
        served: ArtifactVersion<DashboardBody>,
        request: ObjectNode,
    ): EndUserLookupResults.Answer {
        resolveDependencies(workspaceId, served)
        val term = searchTerm(request)
        val lookup = served.body.endUserLookup ?: throw lookupError(DashboardErrorCodes.LOOKUP_ABSENT)
        val query =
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
        return EndUserLookupResults.answer(lookups.search(query, term, EndUserLookupResults.CANDIDATE_LIMIT))
    }

    private fun searchTerm(request: ObjectNode): String =
        request
            .get("search")
            ?.takeIf { it.isTextual }
            ?.asText()
            ?.takeIf { it.codePointCount(0, it.length) in MIN_SEARCH..MAX_SEARCH }
            ?: throw invalid("search")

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

    private inner class SearchCompletion(
        private val workspaceId: UUID,
        private val dashboardId: UUID,
        private val userId: UUID,
        private val response: DeferredResult<ResponseEntity<ObjectNode>>,
    ) {
        val version = AtomicReference<Int>()
        private val terminal = AtomicBoolean()
        private val started = System.nanoTime()

        fun finish(
            count: Int,
            send: () -> Unit,
        ) {
            if (!terminal.compareAndSet(false, true)) return
            respond(count, send)
        }

        fun cancel(
            cause: String,
            stop: () -> Unit,
            error: Throwable? = null,
        ) {
            val won = terminal.compareAndSet(false, true)
            if (won) stop()
            if (won || (error != null && cause != "work_cancelled")) {
                log.debug("event=dashboard.end_users.search.cancelled cause={} elapsed_ns={}", cause, System.nanoTime() - started)
            }
            if (!won) return
            respond(0) { if (error != null) response.setErrorResult(error) }
        }

        @Suppress("TooGenericExceptionCaught") // An audit failure must become the single terminal HTTP error.
        private fun respond(
            count: Int,
            send: () -> Unit,
        ) {
            try {
                record(count)
            } catch (failure: Throwable) {
                response.setErrorResult(failure)
                return
            }
            send()
        }

        private fun record(count: Int) {
            audit.log(
                event = DashboardAuditEvents.END_USER_SEARCH,
                userId = userId,
                details =
                    buildMap {
                        put("workspace_id", workspaceId.toString())
                        put("dashboard_id", dashboardId.toString())
                        version.get()?.let { put("dashboard_version", it) }
                        put("result_count", count)
                    },
            )
        }
    }

    private companion object {
        const val MIN_SEARCH = 2
        const val MAX_SEARCH = 100
        val log = LoggerFactory.getLogger(DashboardEndUserSearchController::class.java)

        fun invalid(field: String): ApiException = lookupError(DashboardErrorCodes.LOOKUP_INVALID_REQUEST, mapOf("field" to field))
    }
}

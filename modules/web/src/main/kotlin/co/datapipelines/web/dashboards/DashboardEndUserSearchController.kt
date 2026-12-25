package co.datapipelines.web.dashboards

import co.datapipelines.application.lens.PromoterLens
import co.datapipelines.auth.Permission
import co.datapipelines.auth.RequiredScope
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.visualization.ArtifactVersion
import co.datapipelines.visualization.DashboardBody
import co.datapipelines.visualization.DashboardService
import co.datapipelines.web.api.ApiException
import co.datapipelines.web.api.currentPrincipal
import co.datapipelines.web.config.WebSurfaceConfiguration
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

/** First-party member search against the lookup on the same exact dashboard version as the runtime. */
@RestController
@RequestMapping("/api/v1/dashboards")
internal class DashboardEndUserSearchController(
    private val dashboards: DashboardService,
    private val lens: PromoterLens,
    private val searchOperation: DashboardEndUserSearch,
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
        val search = SearchCompletion(searchOperation.tracking(workspaceId, id, principal.userId), result)
        val work =
            scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                try {
                    val searchBody = RuntimeRequests.tree(body)
                    val view = lens.viewFor(principal).dashboards
                    val served = served(workspaceId, view, id, searchBody)
                    search.tracking.resolved(served.detail.version)
                    val term = searchBody.get("search")?.takeIf { it.isTextual }?.asText()
                    val answer = searchOperation.execute(workspaceId, served, term)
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
                override fun <T : Any> preProcess(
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
        throw invalidLookupArgument("version")
    }

    private inner class SearchCompletion(
        val tracking: SearchAudit,
        private val response: DeferredResult<ResponseEntity<ObjectNode>>,
    ) {
        private val started = System.nanoTime()

        fun finish(
            count: Int,
            send: () -> Unit,
        ) {
            val record = tracking.claim(count) ?: return
            respond(record, send)
        }

        fun cancel(
            cause: String,
            stop: () -> Unit,
            error: Throwable? = null,
        ) {
            val record = tracking.claim(0)
            if (record != null) stop()
            if (record != null || (error != null && cause != "work_cancelled")) {
                log.debug("event=dashboard.end_users.search.cancelled cause={} elapsed_ns={}", cause, System.nanoTime() - started)
            }
            if (record == null) return
            respond(record) { if (error != null) response.setErrorResult(error) }
        }

        @Suppress("TooGenericExceptionCaught") // An audit failure must become the single terminal HTTP error.
        private fun respond(
            record: () -> Unit,
            send: () -> Unit,
        ) {
            try {
                record()
            } catch (failure: Throwable) {
                response.setErrorResult(failure)
                return
            }
            send()
        }
    }

    private companion object {
        val log = LoggerFactory.getLogger(DashboardEndUserSearchController::class.java)
    }
}

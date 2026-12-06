package co.datapipelines.web.dashboards.runtime

import co.datapipelines.auth.Permission
import co.datapipelines.auth.RequiredScope
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.visualization.DashboardErrorCodes
import co.datapipelines.web.api.ApiException
import co.datapipelines.web.api.ApiResponse
import co.datapipelines.web.api.PagedData
import co.datapipelines.web.api.currentPrincipal
import co.datapipelines.web.sse.StreamAnswerHeaders
import com.fasterxml.jackson.databind.node.ObjectNode
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import java.util.UUID

/**
 * The dashboard RUNTIME and refresh routes (rest-api.md §23; the implementation spec's §6.2, §8) — six handlers, every
 * one `dashboard.execute` (D50: that one row authorizes the delegated act; abort adds OWN or `execution.cancel_all`,
 * and reading others' refreshes `execution.read_all`, judged in [DashboardRuntime]). Nothing here is public.
 *
 * ## Thin
 * Each handler reads its body whole (a malformed body is the family's 400 before any lookup), passes the principal and
 * the ids to [DashboardRuntime], and shapes the answer. The controller names no repository: every read goes through
 * the runtime, which reads through the caller's lens (a hidden dashboard is the family's 404).
 *
 * ## The preview's `version` (#369 R2)
 * The four runtime routes take an optional `version` query parameter naming a DRAFT or RELEASED version of the
 * dashboard; absent = the current RELEASED version, exactly the behaviour the refreshes routes and every other line
 * here keep. A value must be a positive integer (the execute route's 400), names a version that must resolve for the
 * caller (the family's 404 otherwise), and is refused to a `dashboard` key — the version routes are the
 * session-authenticated preview page's, and a key never names one.
 *
 * ## The stream
 * `POST …/runtime/visualizations` produces the execution stream's framing (`event:`, `id:`, `data:`, heartbeats).
 * `produces` lists `application/json` beside `text/event-stream` (gate C, B6) so every pre-stream refusal renders the
 * §4.2 envelope for a client that sent only `Accept: text/event-stream`. [DashboardRuntime] decides them in this order
 * (#1135 r4 F5): the body's 400 here, then the per-user stream cap's 429 with its `Retry-After`, a reused `refresh_id`'s
 * 400, the dashboard's 404, the end user's header decision (`dashboard.end_user.*`), a reserved `end_user_id` selection's
 * 400, a stale configuration's 409, then the parameters' evaluation (D4's 409 for a set that reads the end user or is
 * undecided) and the refresh's admission (its 429) — all before the stream opens.
 *
 * ## The end user's id (#1124)
 * The parameters and refresh handlers pass every occurrence of `DP-End-User-Id` to the runtime unread
 * ([EndUserHeader]); the configuration and abort handlers ignore it, so a relay sends the same header on all four.
 *
 * ## Roles (roles design §4.9)
 * viewer ✓ · author ✓ · promoter ✓ through the LENS · workspace admin ✓ · super admin ✓ · `api_caller` and
 * `promotion_receiver` ✗; no MCP placement — no tool executes a dashboard until the `dashboard` key kind (L5).
 */
@RestController
@RequestMapping("/api/v1/dashboards")
class DashboardRuntimeController(
    private val runtime: DashboardRuntime,
) {
    /** §8.1 — the runtime configuration the client boots from, pinned by its `configuration_id`. */
    @GetMapping("/{id}/runtime/config")
    @RequiredScope(Permission.DASHBOARD_EXECUTE)
    fun config(
        @PathVariable id: UUID,
        @RequestParam(required = false) version: Int?,
    ): ApiResponse<ObjectNode> = ApiResponse.of(runtime.config(currentPrincipal(), id, positiveVersion(version)))

    /** §8.2 — evaluate the pinned set against the submitted selections (every parameter, hidden and disabled included). */
    @PostMapping("/{id}/runtime/parameters")
    @RequiredScope(Permission.DASHBOARD_EXECUTE)
    fun parameters(
        @PathVariable id: UUID,
        @RequestParam(required = false) version: Int?,
        @RequestBody body: String,
        http: HttpServletRequest,
    ): ApiResponse<ObjectNode> {
        val request = RuntimeRequests.parameters(body)
        return ApiResponse.of(runtime.parameters(currentPrincipal(), id, request, positiveVersion(version), endUserHeader(http)))
    }

    /** §8.3 — one refresh, streamed. Admission is decided BEFORE the stream opens: a full instance is a plain 429 with `Retry-After`. */
    @PostMapping(
        "/{id}/runtime/visualizations",
        produces = [MediaType.TEXT_EVENT_STREAM_VALUE, MediaType.APPLICATION_JSON_VALUE],
    )
    @RequiredScope(Permission.DASHBOARD_EXECUTE)
    fun refresh(
        @PathVariable id: UUID,
        @RequestParam(required = false) version: Int?,
        @RequestBody body: String,
        http: HttpServletRequest,
        response: HttpServletResponse,
    ): SseEmitter {
        val request = RuntimeRequests.refresh(body)
        val emitter =
            try {
                runtime.startRefresh(currentPrincipal(), id, request, positiveVersion(version), endUserHeader(http))
            } catch (e: DatapipelinesException) {
                if (e.code ==
                    DashboardErrorCodes.REFRESH_SATURATED
                ) {
                    response.setHeader(HttpHeaders.RETRY_AFTER, runtime.retryAfterSeconds().toString())
                }
                throw e
            }
        StreamAnswerHeaders.applyTo(response)
        return emitter
    }

    /** §8.4 — abort a RUNNING refresh; answers 202 without waiting. */
    @PostMapping("/{id}/runtime/refreshes/{refresh_id}/abort")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @RequiredScope(Permission.DASHBOARD_EXECUTE)
    fun abort(
        @PathVariable id: UUID,
        @PathVariable("refresh_id") refreshId: UUID,
        @RequestParam(required = false) version: Int?,
        @RequestBody body: String,
    ): ApiResponse<Map<String, Any?>> {
        val request = RuntimeRequests.abort(body)
        runtime.abort(currentPrincipal(), id, refreshId, request, positiveVersion(version))
        return ApiResponse.of(mapOf("refresh_id" to refreshId.toString(), "status" to "abort_requested"))
    }

    /** The caller's own refreshes of the dashboard, newest first — every refresh with `execution.read_all`. */
    @GetMapping("/{id}/refreshes")
    @RequiredScope(Permission.DASHBOARD_EXECUTE)
    fun list(
        @PathVariable id: UUID,
        @RequestParam(required = false) offset: Int?,
        @RequestParam(required = false) limit: Int?,
    ): ApiResponse<PagedData<ObjectNode>> = ApiResponse.of(runtime.listRefreshes(currentPrincipal(), id, offset, limit))

    @GetMapping("/{id}/refreshes/{refresh_id}")
    @RequiredScope(Permission.DASHBOARD_EXECUTE)
    fun get(
        @PathVariable id: UUID,
        @PathVariable("refresh_id") refreshId: UUID,
    ): ApiResponse<ObjectNode> = ApiResponse.of(runtime.getRefresh(currentPrincipal(), id, refreshId))

    /** Every occurrence of `DP-End-User-Id`, in order, unread: the runtime judges sender, form and need (#1124). */
    private fun endUserHeader(http: HttpServletRequest): List<String> = http.getHeaders(EndUserHeader.NAME)?.toList().orEmpty()

    /**
     * The preview's optional `version` query parameter (#369 R2): absent = the current RELEASED version, exactly
     * today's behaviour; present, a bounded positive integer — the execute route's rule (`'version' must be a
     * positive integer`, the same catalogued 400), judged BEFORE anything is looked up.
     */
    private fun positiveVersion(version: Int?): Int? {
        if (version != null && version < 1) {
            throw ApiException(
                PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE,
                "'version' must be a positive integer.",
                mapOf("version" to version),
            )
        }
        return version
    }
}

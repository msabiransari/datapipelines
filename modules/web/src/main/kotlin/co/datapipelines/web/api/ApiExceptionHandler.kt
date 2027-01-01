package co.datapipelines.web.api

import co.datapipelines.auth.AuthException
import co.datapipelines.auth.AuthRateLimitedException
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.templates.BindFailure
import co.datapipelines.typesystem.CauseChain
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.executions.BrokenDownloadException
import com.fasterxml.jackson.core.exc.StreamConstraintsException
import com.fasterxml.jackson.databind.JsonMappingException
import com.fasterxml.jackson.databind.exc.MismatchedInputException
import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException
import jakarta.servlet.http.HttpServletRequest
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.web.HttpMediaTypeNotAcceptableException
import org.springframework.web.HttpMediaTypeNotSupportedException
import org.springframework.web.HttpRequestMethodNotSupportedException
import org.springframework.web.bind.MissingServletRequestParameterException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.context.request.async.AsyncRequestNotUsableException
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.servlet.resource.NoResourceFoundException

/**
 * The one place a thrown failure becomes an HTTP response (rest-api.md §4.2).
 *
 * Every handler returns the same envelope `auth`'s filter-chain writer emits, so a client cannot
 * tell from the shape whether it was rejected at the filter, the interceptor or the controller.
 * The status always comes from [ApiErrorCatalog] (or, for [AuthException], from the exception's
 * own `status`) — never from the throw site, so one code cannot mean 400 here and 500 there.
 *
 * ## Logging discipline (rules/02, observability §3.2)
 * 5xx logs at ERROR with the stack trace; 4xx logs at DEBUG without one — a caller's malformed
 * request is not an operator's incident, and logging it at WARN with a trace makes the real
 * incidents unfindable. The only 5xx demoted to WARN-without-stack are the codes in
 * [ApiErrorCatalog.CALLER_DOWNSTREAM_DOWN] — `pipeline.execution.datasource_unreachable` and
 * `pipeline.node.datasource_connection_failed`, both meaning the downstream the CALLER pointed
 * us at (their own database) is down. The demotion keys on the **code, not the status**:
 * `pipeline.node.query_execution_failed` is also HTTP 502, but it can be OUR bug — the SQL we
 * rendered — and it logs at ERROR with the stack like every other 5xx. The set lives beside
 * [ApiErrorCatalog.GATEWAY_CODES] with a coupling test, so a future gateway code cannot
 * silently log ERROR+stack. Nothing is swallowed in any branch.
 *
 * #464 adds the second demotion, [ApiErrorCatalog.EXPECTED_UNAVAILABLE] — `navigation.view.unavailable`,
 * the tree's refusal when the caller's promotion view cannot be computed. It is thrown deliberately
 * with no cause, so its WARN line is the request and the message alone; its response also carries
 * the catalog's constant `Retry-After` ([ApiErrorCatalog.retryAfterSeconds]).
 *
 * ## Spec gaps this handler stands in for
 * §13 catalogues no transport-level code ("body is not JSON", "method not allowed") and no
 * generic internal-error code. Both are reported to the orchestrator. Until they exist the status
 * is always correct and the code is the nearest catalogued one, with `details.reason` naming what
 * actually happened, so nothing is silently mislabelled.
 *
 * ## Errors are always `application/json` (gate C, B6)
 * Every response below pins `Content-Type: application/json` explicitly. That bypasses content
 * negotiation — deliberately: an SSE client sends `Accept: text/event-stream`, and a pre-stream
 * failure must still render the §4.2 envelope rather than dying as a 406.
 */
@RestControllerAdvice
class ApiExceptionHandler {
    private val log = LoggerFactory.getLogger(ApiExceptionHandler::class.java)

    /** `auth` exceptions carry their own status and user message (auth.md §9). */
    @ExceptionHandler(AuthException::class)
    fun onAuth(
        error: AuthException,
        request: HttpServletRequest,
    ): ResponseEntity<ApiErrorResponse> {
        val status = HttpStatus.resolve(error.status) ?: HttpStatus.INTERNAL_SERVER_ERROR
        logAt(status, error.code, request, error)
        val builder = ResponseEntity.status(status).contentType(JSON)
        if (error is AuthRateLimitedException) {
            builder.header(HttpHeaders.RETRY_AFTER, error.retryAfterSeconds.toString())
        }
        return builder.body(
            ApiErrorResponse.of(
                code = error.code,
                message = error.message ?: error.code,
                details = error.details,
                userMessage = error.userMessage,
            ),
        )
    }

    /**
     * Everything raised by a domain module or by this one: validation failures, staging failures,
     * executor failures, [ApiException]. All carry a §13 code; the catalog supplies the status — per `details.reason`
     * for the one code whose §13 row documents two (`dashboard.end_user.refused`, #1124), from the safe reason the
     * exception already holds.
     */
    @ExceptionHandler(DatapipelinesException::class)
    fun onDomain(
        error: DatapipelinesException,
        request: HttpServletRequest,
    ): ResponseEntity<ApiErrorResponse> {
        val status = ApiErrorCatalog.statusFor(error.code, error.details)
        logAt(status, error.code, request, error)
        val response = ResponseEntity.status(status).contentType(JSON)
        // #464: a retryable refusal names its wait — a catalog constant, never derived from the request.
        ApiErrorCatalog.retryAfterSeconds(error.code)?.let { response.header(HttpHeaders.RETRY_AFTER, it.toString()) }
        return response.body(
            ApiErrorResponse.of(
                code = error.code,
                message = error.message ?: error.code,
                details = error.details,
            ),
        )
    }

    /**
     * A body Jackson could not read, or the wrong content type (rest-api §3.3).
     *
     * ## Why [MismatchedInputException] is listed beside the Spring exception (098 §C)
     * The message converter wraps Jackson's failures in [HttpMessageNotReadableException] — but
     * only the failures IT causes. `PipelineService.validate` re-reads the already-bound tree
     * through `PipelineDeserializer.readOrThrow`, so a body whose `source` is an object instead
     * of a string throws a RAW `MismatchedInputException` from inside the service, past this
     * handler and into the `Throwable` backstop. Measured on the demo stack, 2026-09-08:
     * `POST /api/v1/pipelines` with `"source": {"name": "sample-trips"}` answered **500**
     * `pipeline.execution.aborted` / "Unexpected server error." — the envelope that tells a
     * caller their own malformed body was OUR fault, plus an ERROR line and a stack trace in
     * the operator's log for a request that never should have left the caller's machine.
     *
     * The subclass, not `JsonProcessingException` or `DatabindException`: "the JSON's shape does
     * not match the target type" is exactly the caller-error family. A serialization failure on
     * the way OUT is our bug and must keep its 500.
     */
    @ExceptionHandler(
        HttpMessageNotReadableException::class,
        MismatchedInputException::class,
        HttpMediaTypeNotSupportedException::class,
    )
    fun onUnreadableBody(
        error: Exception,
        request: HttpServletRequest,
    ): ResponseEntity<ApiErrorResponse> {
        log.debug("400 {} {}: unreadable body", request.method, request.requestURI, error)
        val code = malformedBodyCodeFor(request.requestURI)
        val causes =
            generateSequence<Throwable>(error) { it.cause }
                .take(MAX_BODY_CAUSE_DEPTH)
                .toList()
        val mapping = causes.filterIsInstance<JsonMappingException>().firstOrNull()
        val failure = mapping?.let(BindFailure::of)
        val lead = "Request body could not be read"
        val message =
            when {
                failure?.rule == BindFailure.RULE_WRONG_TYPE -> failure.messageFor(lead)

                mapping is UnrecognizedPropertyException -> "$lead: '${failure?.field}' is not a recognized field."

                causes.any {
                    it is StreamConstraintsException
                } -> "$lead: JSON exceeds a nesting depth, string length or number length limit."

                else -> "$lead. Use valid JSON with the declared field types."
            }
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).contentType(JSON).body(
            ApiErrorResponse.of(
                code = code,
                message = message,
                details = mapOf(ApiErrors.REASON to ApiErrors.MALFORMED_JSON),
            ),
        )
    }

    /**
     * A `Transfer-Encoding: chunked` body refused by the platform's counting wrapper at the
     * byte past `datapipelines.web.max-request-bytes` (#279, pipeline-contract §13.21). The
     * marker is thrown by the request-cap filter's stream delegate, so no parser ever reads a
     * byte beyond the cap; this handler gives it the same envelope the filter writes for a
     * declared `Content-Length` over the cap — one code, one status, one `details` shape.
     */
    @ExceptionHandler(co.datapipelines.web.requestlimits.RequestBodyCapFilter.RequestBodyTooLargeException::class)
    fun onBodyTooLarge(
        error: co.datapipelines.web.requestlimits.RequestBodyCapFilter.RequestBodyTooLargeException,
        request: HttpServletRequest,
    ): ResponseEntity<ApiErrorResponse> {
        log.debug("413 {} {}: request body over the cap", request.method, request.requestURI)
        val code = if (error.pagesRoute) PipelineErrorCodes.Page.LIMIT_EXCEEDED else PipelineErrorCodes.Request.BODY_TOO_LARGE
        val details =
            if (error.pagesRoute) {
                mapOf("limit_bytes" to error.limitBytes, "setting" to "datapipelines.web.max-request-bytes")
            } else {
                mapOf("limit_bytes" to error.limitBytes)
            }
        return ResponseEntity
            .status(ApiErrorCatalog.statusFor(code))
            .contentType(JSON)
            .body(
                ApiErrorResponse.of(
                    code = code,
                    message = "Request body exceeded the ${error.limitBytes}-byte cap; refused before any parser read it.",
                    details = details,
                    userMessage = ApiErrorCatalog.userMessageFor(code),
                ),
            )
    }

    /** A query/path parameter that is missing or the wrong type — 400 in the §4.2 error envelope (rest-api.md). */
    @ExceptionHandler(MethodArgumentTypeMismatchException::class, MissingServletRequestParameterException::class)
    fun onBadParameter(
        error: Exception,
        request: HttpServletRequest,
    ): ResponseEntity<ApiErrorResponse> {
        log.debug("400 {} {}: bad parameter", request.method, request.requestURI, error)
        val name =
            when (error) {
                is MethodArgumentTypeMismatchException -> error.name
                is MissingServletRequestParameterException -> error.parameterName
                else -> null
            }
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).contentType(JSON).body(
            ApiErrorResponse.of(
                code = PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE,
                message = "Parameter '${name ?: "?"}' is missing or not of the expected type.",
                details = mapOf("parameter" to name),
            ),
        )
    }

    /** Wrong verb on a real path — 405 with the same envelope rather than the container's page. */
    @ExceptionHandler(HttpRequestMethodNotSupportedException::class)
    fun onMethodNotAllowed(
        error: HttpRequestMethodNotSupportedException,
        request: HttpServletRequest,
    ): ResponseEntity<ApiErrorResponse> {
        log.debug("405 {} {}", request.method, request.requestURI)
        return ResponseEntity
            .status(HttpStatus.METHOD_NOT_ALLOWED)
            .contentType(JSON)
            .header("Allow", error.supportedMethods?.joinToString(", ").orEmpty())
            .body(
                ApiErrorResponse.of(
                    code = INTERNAL_STAND_IN_CODE,
                    message = "${error.method} is not supported on this endpoint.",
                    details =
                        mapOf(
                            ApiErrors.REASON to "method_not_allowed",
                            "allowed" to error.supportedMethods?.toList().orEmpty(),
                        ),
                    userMessage = "That action isn't available on this address.",
                ),
            )
    }

    /**
     * #222 — an `Accept` the route cannot satisfy is the caller's mismatch, not our 500.
     *
     * Spring refuses a request whose `Accept` admits none of a mapping's `produces` types while it
     * MAPS the request (`RequestMappingInfoHandlerMapping.handleNoMatch`), before any interceptor
     * or handler runs. Measured on the lane instance, 2026-09-24: `GET /partials/mcp-key/secret`
     * (`produces = text/plain`) with `Accept: application/json` answered `500
     * pipeline.execution.aborted` from the `Throwable` backstop below, the trace naming
     * `HttpMediaTypeNotAcceptableException` thrown from `handleNoMatch`. No handler matched, so
     * `UiExceptionHandler` (scoped to the `web.ui` package) never sees it and this global advice
     * does. §13 already carries the code: `endpoint.not_acceptable`, 406.
     */
    @ExceptionHandler(HttpMediaTypeNotAcceptableException::class)
    fun onNotAcceptable(
        error: HttpMediaTypeNotAcceptableException,
        request: HttpServletRequest,
    ): ResponseEntity<ApiErrorResponse> {
        log.debug("406 {} {}: no acceptable representation", request.method, request.requestURI)
        return notAcceptableResponse(error)
    }

    /**
     * No handler for the path — 404, not the 500 backstop. §13 catalogues no "no such endpoint"
     * code (reported); the catalogued not-found code plus `details.reason` keeps it unambiguous.
     */
    @ExceptionHandler(NoResourceFoundException::class)
    fun onNoResource(
        @Suppress("UNUSED_PARAMETER") error: NoResourceFoundException,
        request: HttpServletRequest,
    ): ResponseEntity<ApiErrorResponse> {
        log.debug("404 {} {}", request.method, request.requestURI)
        return ResponseEntity.status(HttpStatus.NOT_FOUND).contentType(JSON).body(
            ApiErrorResponse.of(
                code = PipelineErrorCodes.Execution.NOT_FOUND,
                message = "No endpoint serves ${request.method} ${request.requestURI}.",
                details = mapOf(ApiErrors.REASON to "endpoint_not_found"),
                userMessage = "We couldn't find that address.",
            ),
        )
    }

    /**
     * A controller's deliberate refusal carrying its own status — e.g. the 404 a
     * disabled local login answers (auth.md §5A). The backstop's 500 would blame
     * the server for a deliberate 4xx; the status comes from the exception and
     * the envelope stays §4.2.
     */
    @ExceptionHandler(ResponseStatusException::class)
    fun onResponseStatus(
        error: ResponseStatusException,
        request: HttpServletRequest,
    ): ResponseEntity<ApiErrorResponse> {
        val status = HttpStatus.resolve(error.statusCode.value()) ?: HttpStatus.INTERNAL_SERVER_ERROR
        val notFound = status == HttpStatus.NOT_FOUND
        if (status.is5xxServerError) {
            log.error("{} {} {}: {}", status.value(), request.method, request.requestURI, error.reason, error)
        } else {
            log.debug("{} {} {}: {}", status.value(), request.method, request.requestURI, error.reason)
        }
        return ResponseEntity.status(status).contentType(JSON).body(
            ApiErrorResponse.of(
                code = if (notFound) PipelineErrorCodes.Execution.NOT_FOUND else INTERNAL_STAND_IN_CODE,
                message = error.reason ?: fallbackReasonPhrase(status),
                details = mapOf(ApiErrors.REASON to if (notFound) "endpoint_not_found" else "response_status"),
                userMessage =
                    if (notFound) {
                        "We couldn't find that address."
                    } else {
                        GENERIC_STATUS_MESSAGE
                    },
            ),
        )
    }

    /**
     * Part of the body is already out (#1288), so no envelope can be sent: one appended to the rows would end a short
     * file as a complete `200`. Rethrowing leaves it unresolved, and the container drops the connection.
     */
    @ExceptionHandler(BrokenDownloadException::class)
    fun onBrokenDownload(error: BrokenDownloadException): ResponseEntity<ApiErrorResponse> = throw error

    /**
     * The backstop. Nothing reaches a client as a container error page.
     *
     * `Throwable` rather than `Exception`: an `Error` escaping a handler would otherwise bypass
     * the envelope entirely, and a stack-trace HTML page is exactly the topology disclosure
     * observability §6.4 exists to prevent.
     *
     * A client that has gone away is not a failure of ours (#562): [clientDisconnected] logs it at
     * DEBUG and the `null` return writes nothing, because nobody is left to read a 500.
     */
    @ExceptionHandler(Throwable::class)
    fun onUnexpected(
        error: Throwable,
        request: HttpServletRequest,
    ): ResponseEntity<ApiErrorResponse>? {
        if (clientDisconnected(error, request, log)) return null
        log.error("500 {} {}: unhandled {}", request.method, request.requestURI, error::class.java.name, error)
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).contentType(JSON).body(
            ApiErrorResponse.of(
                code = INTERNAL_STAND_IN_CODE,
                message = "Unexpected server error.",
                details = mapOf(ApiErrors.REASON to "internal_error"),
                userMessage = "Something went wrong on our side. Quote the correlation id when reporting this.",
            ),
        )
    }

    private fun logAt(
        status: HttpStatus,
        code: String,
        request: HttpServletRequest,
        error: Throwable,
    ) {
        when {
            // The caller's own downstream (their database) is down — not this server breaking.
            // Keyed on the code: other 502s (query_execution_failed) can be our bug and stay
            // at ERROR with the stack.
            code in ApiErrorCatalog.CALLER_DOWNSTREAM_DOWN -> {
                // Messages only, never the stack — but the CHAIN: the static message alone left
                // an operator reproducing a lake connect by hand to learn it was an S3 403.
                log.warn(
                    "{} {} {}: {}{}",
                    status.value(),
                    request.method,
                    request.requestURI,
                    error.message,
                    CauseChain.summarize(error),
                )
            }

            // #464: an expected, retryable unavailability (the tree's promotion view) — thrown
            // deliberately with no cause, so the line is the request and the static message only.
            code in ApiErrorCatalog.EXPECTED_UNAVAILABLE -> {
                log.warn("{} {} {}: {}", status.value(), request.method, request.requestURI, error.message)
            }

            status.is5xxServerError -> {
                log.error("{} {} {}", status.value(), request.method, request.requestURI, error)
            }

            else -> {
                log.debug("{} {} {}: {}", status.value(), request.method, request.requestURI, error.message)
            }
        }
    }

    private fun malformedBodyCodeFor(uri: String): String =
        when {
            uri.startsWith("$API_PREFIX/templates") -> PipelineErrorCodes.Template.SCHEMA_VERSION_UNSUPPORTED

            uri.startsWith("$API_PREFIX/datasources") -> PipelineErrorCodes.Datasource.PROPERTIES_INVALID

            // 098 §C: without this row an unreadable endpoint body fell through to the pipeline
            // family and answered `pipeline.validation.schema_version_unsupported` with "This
            // pipeline isn't valid yet" — measured on `POST /api/v1/endpoints` with `path`
            // omitted, which is a defect in an ENDPOINT payload and names no pipeline at all.
            // `endpoint.path_invalid` is the endpoint family's own 400 for a malformed create,
            // exactly as `template.schema_version_unsupported` and `datasource.properties_invalid`
            // stand in for their families; `details.reason: malformed_json` and the message carry
            // what the code cannot.
            uri.startsWith("$API_PREFIX/endpoints") -> PipelineErrorCodes.Endpoint.PATH_INVALID

            // #10 L1b: the two artifact families answer an unreadable body with their OWN `body_invalid` 400
            // (pipeline-contract §13.22/§13.23) — never the pipeline family's code, which names no visualization.
            uri.startsWith("$API_PREFIX/visualizations") -> PipelineErrorCodes.Visualization.BODY_INVALID

            uri.startsWith("$API_PREFIX/dashboards") -> PipelineErrorCodes.Dashboard.BODY_INVALID

            // #323: the parameter-set family answers an unreadable body with its OWN `body_invalid` 400
            // (pipeline-contract §13.20) — the routes read their body the #291 way since 321.
            uri.startsWith("$API_PREFIX/parameter-sets") -> PipelineErrorCodes.Parameters.BODY_INVALID

            // #1354 (DP Pages P8): input-specific 400 codes for malformed/depth-101 System JSON bodies.
            uri.startsWith(SYSTEM_WORKSPACE_PREFIX) -> pagesMalformedBodyCode(uri)

            else -> PipelineErrorCodes.Validation.SCHEMA_VERSION_UNSUPPORTED
        }

    private fun pagesMalformedBodyCode(uri: String): String {
        val rest = uri.removePrefix(SYSTEM_WORKSPACE_PREFIX).substringAfter('/', "")
        return when {
            rest == "pages" || rest == "pages/validate" || PAGE_ITEM_SUFFIX.matches(rest) -> {
                PipelineErrorCodes.Page.INVALID_DESIGN
            }

            rest == "shapes" || rest == "shapes/validate" || SHAPE_ITEM_SUFFIX.matches(rest) -> {
                PipelineErrorCodes.Shape.INVALID_DESIGN
            }

            RECORD_BODY_SUFFIX.matches(rest) -> {
                PipelineErrorCodes.Content.INVALID_RECORD
            }

            else -> {
                PipelineErrorCodes.Page.INVALID_REQUEST
            }
        }
    }

    private companion object {
        val JSON: MediaType = MediaType.APPLICATION_JSON

        const val API_PREFIX = "/api/v1"
        const val SYSTEM_WORKSPACE_PREFIX = "/api/system/v1/workspaces/"
        val PAGE_ITEM_SUFFIX = Regex("^pages/[^/]+$")
        val SHAPE_ITEM_SUFFIX = Regex("^shapes/[^/]+$")
        val RECORD_BODY_SUFFIX = Regex("^sites/[^/]+/types/[^/]+/records(?:/[^/]+)?$")
        const val MAX_BODY_CAUSE_DEPTH = 8

        /**
         * The stand-in for failures §13 catalogues no code for (405, unexpected internal errors).
         *
         * `pipeline.execution.aborted` is §13.4's "aborted unexpectedly (executor error)" at HTTP
         * 500 — the catalog's only "we broke, not you" entry. Using it keeps this module at zero
         * codes of its own; `details.reason` states what really happened. Reported as a spec gap.
         */
        const val INTERNAL_STAND_IN_CODE = PipelineErrorCodes.Execution.ABORTED

        /** The non-technical message for a non-404 [ResponseStatusException]. */
        const val GENERIC_STATUS_MESSAGE = "That action isn't available right now."
    }
}

/**
 * #562 — the client is gone mid-response: a closed tab or a navigation during a streamed answer
 * (`AsyncRequestNotUsableException`) or an aborted static fetch (Tomcat's `ClientAbortException`).
 * One recognition for both `Throwable` backstops ([ApiExceptionHandler] and `UiExceptionHandler`),
 * so the two cannot drift apart.
 *
 * Only those two count, anywhere in the first [MAX_DISCONNECT_CAUSE_DEPTH] links of the cause chain
 * (the bound also ends a cyclic chain). Spring's `DisconnectedClientHelper` is deliberately NOT used
 * (amendment 1): it also matches `EOFException` by name and "broken pipe" / "connection reset by
 * peer" in any message, which a reset on one of OUR outbound connections (the pool, a datasource,
 * S3, an HTTP client) raises too — that would turn our failure into a silent empty 200 — and it walks
 * the chain unbounded, spinning forever on a cyclic one. A broken pipe counts only inside one of the
 * two; everything else keeps the ERROR line and the 500.
 *
 * When it matches, [log] gets ONE DEBUG line — method, URI and the exception's class name, never
 * the throwable: a stack trace for a request nobody is waiting on is the noise #562 removes, and an
 * error-rate reading from the log would count it as our failure. The caller then writes no response.
 */
internal fun clientDisconnected(
    error: Throwable,
    request: HttpServletRequest,
    log: Logger,
): Boolean {
    val gone =
        generateSequence(error) { it.cause }
            .take(MAX_DISCONNECT_CAUSE_DEPTH)
            .any { it is AsyncRequestNotUsableException || it.javaClass.simpleName == CLIENT_ABORT_SIMPLE_NAME }
    if (!gone) return false
    log.debug("disconnected {} {}: {}", request.method, request.requestURI, error::class.java.name)
    return true
}

/**
 * The message a deliberate refusal with no reason of its own answers with, for both advices ([ApiExceptionHandler] and
 * `UiExceptionHandler`). Framework 7 renamed two reason phrases (413 to "Content Too Large", 422 to "Unprocessable
 * Content"); these fallbacks keep the wording they answered with before the Boot 4 move (#834).
 */
internal fun fallbackReasonPhrase(status: HttpStatus): String =
    when (status.value()) {
        HttpStatus.CONTENT_TOO_LARGE.value() -> LEGACY_413_REASON
        HttpStatus.UNPROCESSABLE_CONTENT.value() -> LEGACY_422_REASON
        else -> status.reasonPhrase
    }

/** The 413 and 422 reason phrases the no-reason fallbacks answered with on Framework 6 (#834). */
internal const val LEGACY_413_REASON = "Payload Too Large"
internal const val LEGACY_422_REASON = "Unprocessable Entity"

/** Tomcat's client-write failure, named by simple class name so `modules/web` never imports the servlet container. */
private const val CLIENT_ABORT_SIMPLE_NAME = "ClientAbortException"

/** How deep [clientDisconnected] looks for a client-write failure; finite, so a cyclic cause chain ends. */
private const val MAX_DISCONNECT_CAUSE_DEPTH = 8

/**
 * The #222 406, one body for both advices: [ApiExceptionHandler] (the mapping-time refusal, where
 * no handler matched) and `UiExceptionHandler` (a `web.ui` handler's return value that no
 * converter can write in an acceptable type).
 *
 * `details.produces` names what the route CAN produce: the mapping's own declaration, or the
 * converters' types. The request's `Accept` value is attacker-controlled and is never echoed, in
 * the details or in the message. The status comes from [ApiErrorCatalog] like every other code,
 * and the body is pinned to `application/json` like every other error (gate C, B6).
 */
internal fun notAcceptableResponse(error: HttpMediaTypeNotAcceptableException): ResponseEntity<ApiErrorResponse> =
    ResponseEntity
        .status(ApiErrorCatalog.statusFor(PipelineErrorCodes.Endpoint.NOT_ACCEPTABLE))
        .contentType(MediaType.APPLICATION_JSON)
        .body(
            ApiErrorResponse.of(
                code = PipelineErrorCodes.Endpoint.NOT_ACCEPTABLE,
                message = "This route cannot produce a representation the request's Accept header admits.",
                details = mapOf("produces" to error.supportedMediaTypes.map { it.toString() }),
                // The catalog's user message for this code speaks of a PUBLISHED endpoint, which serves its
                // own 406; every caller of this builder is some other route, so the sentence is route-neutral.
                userMessage = "This address can't answer in the format the request asked for.",
            ),
        )

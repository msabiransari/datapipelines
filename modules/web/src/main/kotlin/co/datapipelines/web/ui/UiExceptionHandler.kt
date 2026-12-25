package co.datapipelines.web.ui

import co.datapipelines.auth.AuthErrorCodes
import co.datapipelines.auth.AuthException
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.api.ApiErrorCatalog
import co.datapipelines.web.api.ApiErrorResponse
import co.datapipelines.web.api.CorrelationId
import co.datapipelines.web.api.clientDisconnected
import co.datapipelines.web.api.fallbackReasonPhrase
import co.datapipelines.web.api.notAcceptableResponse
import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.validation.BindException
import org.springframework.web.HttpMediaTypeNotAcceptableException
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.MissingServletRequestParameterException
import org.springframework.web.bind.annotation.ControllerAdvice
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.servlet.ModelAndView

/**
 * UI error rendering (ui-screens.md §5.1). Two delivery shapes for the same failure:
 *
 * - an ordinary request gets the whole error PAGE (`error/403`, `error/500`);
 * - an htmx request gets the refusal as a TOAST: htmx never swaps a 4xx/5xx body, so a
 *   whole document would reach the user as nothing at all. The response keeps its real
 *   status, carries the toast markup retargeted at the #toast stack
 *   (`HX-Retarget: #toast` + `HX-Reswap: beforeend`), and `toast.js`'s `bridgeErrors`
 *   is what lets htmx swap it. The branch keys on the `HX-Request` header, not the path:
 *   partial routes are not the only htmx callers.
 *
 * The toast follows §5.1's error rendering: the user message as the headline, the error
 * `code` and the `correlation_id` in the small text — a 500 the user cannot quote is
 * barely better than silence. The exception message never leaves the log.
 *
 * ## Why the `@Order` is load-bearing — and why the status-carrying handlers exist
 * Spring evaluates `@ControllerAdvice` beans in `@Order` then registration order, and the
 * FIRST matching handler wins. `ApiExceptionHandler` is global and unordered and sorts
 * ahead of this advice by package name (`...web.api` before `...web.ui`), so without an
 * explicit order EVERY exception from a UI controller was answered with the REST JSON
 * envelope — this advice was dead code and the `error/403` / `error/500` pages never
 * rendered (verified against the running demo stack, 034). The scope restriction
 * (`basePackageClasses`) keeps the REST surface on `ApiExceptionHandler` exactly as before.
 * It is by PACKAGE, not by controller kind: the one `@RestController` in `web.ui`,
 * [AvatarController] (`GET /avatar`, image bytes), is covered by this advice too.
 *
 * Winning first means the `Throwable` backstop would also steal exceptions that carry
 * their OWN status — `ResponseStatusException` (the disabled-local-login 404 the
 * OIDC-only regression suite pins), `AuthException`, and `DatapipelinesException`'s
 * catalog codes. Those three are handled explicitly here with the SAME status rules the
 * REST advice applies; only a genuinely unexpected failure reaches `onUnexpected`.
 */
@ControllerAdvice(basePackageClasses = [UiController::class])
@Order(Ordered.HIGHEST_PRECEDENCE)
class UiExceptionHandler(
    private val uiProperties: UiProperties = UiProperties(),
) {
    private val log = LoggerFactory.getLogger(UiExceptionHandler::class.java)

    @ExceptionHandler(org.springframework.security.access.AccessDeniedException::class)
    fun onAccessDenied(
        @Suppress("UNUSED_PARAMETER") error: org.springframework.security.access.AccessDeniedException,
        request: HttpServletRequest,
    ): Any {
        log.info("403 {} {}: access denied", request.method, request.requestURI)
        if (isHtmx(request)) {
            return toast(
                HttpStatus.FORBIDDEN,
                "You do not have permission to perform this action.",
                AuthErrorCodes.PERMISSION_UNDECLARED,
            )
        }
        return errorModel("error/403", HttpStatus.FORBIDDEN)
    }

    /**
     * `auth` exceptions carry their own status and a user-safe message (auth.md §9) —
     * declared before [onDomain] because [AuthException] IS a [DatapipelinesException]
     * and within one advice the most specific handler wins.
     */
    @ExceptionHandler(AuthException::class)
    fun onAuth(
        error: AuthException,
        request: HttpServletRequest,
    ): Any {
        val status = HttpStatus.resolve(error.status) ?: HttpStatus.INTERNAL_SERVER_ERROR
        logAt(status, request, error)
        return refusal(status, error.userMessage, error.code, request)
    }

    /** Domain exceptions carry a §13 code; the catalog supplies the status — the REST advice's rule. */
    @ExceptionHandler(DatapipelinesException::class)
    fun onDomain(
        error: DatapipelinesException,
        request: HttpServletRequest,
    ): Any {
        val status = ApiErrorCatalog.statusFor(error.code)
        logAt(status, request, error)
        // The headline is deliberately generic: a domain exception's `message` is written
        // for the log and the REST envelope, not proven safe for a toast (B3).
        return refusal(status, "That action couldn't be completed.", error.code, request)
    }

    /** A controller's deliberate refusal carrying its own status (e.g. the 404 a disabled local login answers). */
    @ExceptionHandler(ResponseStatusException::class)
    fun onResponseStatus(
        error: ResponseStatusException,
        request: HttpServletRequest,
    ): Any {
        val status = HttpStatus.resolve(error.statusCode.value()) ?: HttpStatus.INTERNAL_SERVER_ERROR
        logAt(status, request, error)
        // `reason` is controller-authored refusal text, never a stack frame.
        return refusal(status, error.reason ?: fallbackReasonPhrase(status), INTERNAL_STAND_IN_CODE, request)
    }

    /**
     * 098 §C — a request whose FORM could not be bound: a missing `@RequestParam`, a failed
     * `@Valid` bind. The caller sent something wrong; nothing here broke.
     *
     * Without this case the three exception types fell to [onUnexpected], which answers 500,
     * renders "Something went wrong on our side" and writes an ERROR line WITH A STACK TRACE.
     * Measured on the demo stack, 2026-09-08: `POST /login` with `username=` instead of
     * `email=` answered **500** and logged `500 POST /login: unhandled …` with a trace (093 §5,
     * 095 §5.3). `ApiExceptionHandler` has had the same case at 400 since it was written; this
     * advice wins for the `web.ui` package (see the `@Order` note above) and did not.
     *
     * 400 and a DEBUG line, no trace — rules/02 and the logging discipline
     * `ApiExceptionHandler`'s own KDoc states: a caller's malformed request is not an
     * operator's incident, and logging it at ERROR with a trace makes the real ones unfindable.
     *
     * [LocalLoginController] carries its OWN handler for these types, because the login
     * ceremony's answer to a bad form is the ceremony's generic failure — the same
     * `302 /login?error=credentials` a wrong password gets, never an error page. A handler
     * method on the controller itself is matched before any advice, which is what keeps that
     * screen's answer out of this general rule.
     */
    @ExceptionHandler(
        MissingServletRequestParameterException::class,
        MethodArgumentNotValidException::class,
        BindException::class,
    )
    fun onUnbindableRequest(
        error: Exception,
        request: HttpServletRequest,
    ): Any {
        log.debug("400 {} {}: {}", request.method, request.requestURI, error.message)
        return refusal(
            HttpStatus.BAD_REQUEST,
            "That request couldn't be read. Check the form and try again.",
            INTERNAL_STAND_IN_CODE,
            request,
        )
    }

    /**
     * #408 — a typed `@PathVariable` or `@RequestParam` whose value does not convert (`UUID`, `Int`,
     * `Long`, `Boolean`): `GET /dashboards/not-a-uuid`, `?version=abc`. Spring raises this before
     * the handler runs, after [co.datapipelines.auth.ScopeInterceptor] admitted the caller. It used
     * to reach [onUnexpected]: 500, "Something went wrong on our side" and an ERROR line with a
     * stack, for a typo in the address bar.
     *
     * - A malformed PATH value names nothing, exactly like a well-formed absent id, so it answers
     *   as one: the 404 page, or the 404 toast with the stand-in code [onResponseStatus] gives an
     *   absent id. A caller cannot tell the two apart — no "this id is well-formed" oracle.
     * - A malformed QUERY or FORM value is a 400, the REST advice's answer to the same value
     *   (`ApiExceptionHandler.onBadParameter`): its code and its message, which names the
     *   parameter and never echoes the value. A GET's page says the ADDRESS is unreadable; any
     *   other method keeps `error/400`'s form sentence, since its value came from a form.
     *
     * The split keys on the parameter's annotation, never on the value's shape. A DEBUG line with
     * the throwable (the REST advice's shape): a caller's typo is not an operator's incident.
     * `MethodArgumentConversionNotSupportedException` is deliberately NOT here — Spring raises it
     * when no converter exists for the declared type, which is our defect whatever was sent, so
     * it keeps the backstop's 500 and its stack.
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException::class)
    fun onTypeMismatch(
        error: MethodArgumentTypeMismatchException,
        request: HttpServletRequest,
    ): Any {
        if (error.parameter.hasParameterAnnotation(PathVariable::class.java)) {
            log.debug("404 {} {}: malformed path variable '{}'", request.method, request.requestURI, error.name, error)
            return refusal(HttpStatus.NOT_FOUND, HttpStatus.NOT_FOUND.reasonPhrase, INTERNAL_STAND_IN_CODE, request)
        }
        log.debug("400 {} {}: malformed parameter '{}'", request.method, request.requestURI, error.name, error)
        if (isHtmx(request)) {
            return toast(
                HttpStatus.BAD_REQUEST,
                "Parameter '${error.name}' is missing or not of the expected type.",
                PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE,
            )
        }
        val page = errorModel("error/400", HttpStatus.BAD_REQUEST)
        if (request.method == "GET" || request.method == "HEAD") page.addObject("detail", ADDRESS_DETAIL)
        return page
    }

    /**
     * #222 — an `Accept` a `web.ui` handler's return value cannot satisfy: no converter writes it
     * in any type the request admits. The caller's mismatch, so 406 with the unified JSON body
     * (`notAcceptableResponse`, shared with `ApiExceptionHandler`), never the 500 backstop below.
     * The mapping-time variant (a `produces` mismatch, where no handler matched) never reaches this
     * advice; `ApiExceptionHandler` answers it with the same body. No toast and no page: the
     * request said which representations it accepts, and the §4.2 envelope is the one error body
     * every surface shares.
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
     * The backstop: an htmx toast or the `error/500` page, with the correlation id. A client that
     * has gone away (#562) gets neither — `null` writes nothing, and [clientDisconnected] logs one
     * DEBUG line instead of this ERROR.
     */
    @ExceptionHandler(Throwable::class)
    fun onUnexpected(
        error: Throwable,
        request: HttpServletRequest,
    ): Any? {
        if (clientDisconnected(error, request, log)) return null
        log.error("500 {} {}: unhandled {}", request.method, request.requestURI, error::class.java.name, error)
        if (isHtmx(request)) {
            return toast(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "Something went wrong on our side. Quote the correlation id when reporting this.",
                INTERNAL_STAND_IN_CODE,
            )
        }
        val model = ModelAndView("error/500", HttpStatus.INTERNAL_SERVER_ERROR)
        model.addObject("correlationId", CorrelationId.current())
        return model
    }

    /** One refusal, both delivery shapes: toast for htmx, the matching error page otherwise. */
    private fun refusal(
        status: HttpStatus,
        userMessage: String,
        code: String,
        request: HttpServletRequest,
    ): Any {
        if (isHtmx(request)) return toast(status, userMessage, code)
        return when (status) {
            HttpStatus.NOT_FOUND -> {
                errorModel("error/404", status)
            }

            HttpStatus.FORBIDDEN -> {
                errorModel("error/403", status)
            }

            // 098 §C: a caller's malformed request has its own page. Without this branch a 400
            // rendered `error/500` — the right STATUS with the wrong story on it.
            HttpStatus.BAD_REQUEST -> {
                errorModel("error/400", status)
            }

            else -> {
                ModelAndView("error/500", status).apply {
                    addObject("correlationId", CorrelationId.current())
                }
            }
        }
    }

    private fun logAt(
        status: HttpStatus,
        request: HttpServletRequest,
        error: Throwable?,
    ) {
        if (status.is5xxServerError) {
            log.error("{} {} {}: {}", status.value(), request.method, request.requestURI, error?.message, error)
        } else {
            log.debug("{} {} {}: {}", status.value(), request.method, request.requestURI, error?.message)
        }
    }

    private fun isHtmx(request: HttpServletRequest): Boolean = request.getHeader(HX_REQUEST_HEADER) != null

    /** Shape C (§5.1), same delivery as the partial controllers' refusal toasts. */
    private fun toast(
        status: HttpStatus,
        userMessage: String,
        code: String,
    ): ResponseEntity<String> {
        val correlationId = CorrelationId.current()
        return ResponseEntity
            .status(status)
            .header("HX-Retarget", "#toast")
            .header("HX-Reswap", "beforeend")
            .body(
                ToastHtml.oob(
                    "danger",
                    ToastHtml.esc(userMessage),
                    ToastHtml.esc("$code · correlation $correlationId"),
                ),
            )
    }

    private fun errorModel(
        viewName: String,
        status: HttpStatus,
    ): ModelAndView {
        val model = ModelAndView(viewName, status)
        // The DEPLOYMENT default, not a literal: an error page painted in the wrong theme is
        // a flash of the wrong product (the owner's dark deployment answered a 404 in light).
        model.addObject("activeTheme", uiProperties.theme)
        return model
    }

    private companion object {
        const val HX_REQUEST_HEADER = "HX-Request"

        /**
         * Mirrors `ApiExceptionHandler.INTERNAL_STAND_IN_CODE` (private there): §13 catalogues
         * no generic internal-error code, and `pipeline.execution.aborted` is the catalog's
         * only "we broke, not you" entry. Keep the two in sync until the catalog grows one.
         */
        val INTERNAL_STAND_IN_CODE = PipelineErrorCodes.Execution.ABORTED

        /** `error/400`'s `detail` when the unreadable value came in the address — it names no value (#408). */
        const val ADDRESS_DETAIL = "The address names a value this page cannot read. Check the link and try again."
    }
}

package co.datapipelines.web.ui

import co.datapipelines.auth.AuthErrorWriter
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthRateLimitedException
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.AuthorizationUnavailableException
import co.datapipelines.auth.BidiSanitizer
import co.datapipelines.auth.ClientAddressResolver
import co.datapipelines.auth.CsrfInvalidException
import co.datapipelines.auth.MfaChallengePurpose
import co.datapipelines.auth.MfaSeedVersionMismatchException
import co.datapipelines.auth.MfaService
import co.datapipelines.auth.MfaTokens
import co.datapipelines.auth.Permission
import co.datapipelines.auth.RequiredScope
import co.datapipelines.auth.SameOriginGuard
import co.datapipelines.auth.SessionRequiredException
import co.datapipelines.auth.sessionCookie
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Controller
import org.springframework.transaction.TransactionException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.servlet.ModelAndView

/**
 * Management MFA ceremony endpoints (#1237, dp-auth-spec §§4, 8):
 * - Pre-session (public, exact HTTP methods in `PublicPaths.PROTOCOL_PATH_METHODS`):
 *   - `GET`/`POST /auth/mfa/password` — forced password change before MFA (rotates `dp_mfa_tx`; signs in where MFA is
 *     not required, #1417)
 *   - `GET`/`POST /auth/mfa/enroll` — blank GET + two-stage POST (`stage=start`, `stage=verify`)
 *   - `GET`/`POST /auth/mfa/challenge` — pre-session login TOTP and bound step-up TOTP
 *   - `POST /auth/mfa/cancel` — consumes bound pre-session transaction and returns to `/login`
 * - Authenticated session-only (`@RequiredScope(Permission.AUTH_FACTOR_OWN)`):
 *   - `GET`/`POST /auth/mfa/replace` — voluntary authenticator replacement (works with zero workspaces)
 *
 * Every MFA response sets `Cache-Control: no-store`. Every POST enforces `SameOriginGuard` on top
 * of Spring Security's `dp_csrf` double-submit.
 */
@Suppress("TooManyFunctions") // one controller owning the MFA ceremony routes and shared error mapping
@Controller
class MfaUiController(
    private val mfaService: MfaService,
    private val sameOriginGuard: SameOriginGuard,
    private val authProperties: AuthProperties,
    private val clientAddressResolver: ClientAddressResolver,
    private val themeResolver: ThemeResolver,
    private val uiProperties: UiProperties,
    private val authErrorWriter: AuthErrorWriter,
) : ShellPage {
    @GetMapping("/auth/mfa/password")
    fun passwordForm(
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): ModelAndView {
        noStore(response)
        val state = mfaService.inspectPreSession(txToken(request), MfaChallengePurpose.LOGIN_PASSWORD)
        return when (state) {
            is MfaService.PreSessionState.Active -> {
                view("mfa/password", request, mapOf("accountLabel" to accountLabel(state.user.displayName, state.user.email)))
            }

            MfaService.PreSessionState.UserInactive -> {
                clearTxAndRedirect(response, "/login?error=inactive")
            }

            else -> {
                clearTxAndRedirect(response, "/login?error=mfa_required")
            }
        }
    }

    @PostMapping("/auth/mfa/password")
    fun submitPasswordChange(
        @RequestParam currentPassword: String,
        @RequestParam newPassword: String,
        @RequestParam confirmPassword: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): ModelAndView {
        noStore(response)
        sameOriginGuard.requireSameOrigin(request)
        return when (val result = mfaService.changePasswordPreSession(txToken(request), currentPassword, newPassword, confirmPassword)) {
            is MfaService.PasswordStepResult.Rotated -> {
                response.addCookie(MfaTokens.transactionCookie(result.next.rawToken, authProperties))
                ModelAndView("redirect:${result.next.redirectPath}")
            }

            is MfaService.PasswordStepResult.PrimaryOnly -> {
                val sourceIp = clientAddressResolver.clientAddressOf(request)
                val session = mfaService.completePrimaryOnly(result.login, sourceIp, request.getHeader(HttpHeaders.USER_AGENT))
                response.addCookie(MfaTokens.clearedTransactionCookie(authProperties))
                response.addCookie(sessionCookie(session.jwt, authProperties))
                ModelAndView("redirect:${session.returnTo}")
            }

            is MfaService.PasswordStepResult.Error -> {
                val status = if (result.accountLocked) HttpStatus.FORBIDDEN else HttpStatus.BAD_REQUEST
                view("mfa/password", request, mapOf("errorMessage" to result.message), status)
            }

            MfaService.PasswordStepResult.UserInactive -> {
                clearTxAndRedirect(response, "/login?error=inactive")
            }

            MfaService.PasswordStepResult.MissingOrExpired -> {
                clearTxAndRedirect(response, "/login?error=mfa_required")
            }
        }
    }

    @GetMapping("/auth/mfa/enroll")
    fun enrollForm(
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): ModelAndView {
        noStore(response)
        val state = mfaService.inspectPreSession(txToken(request), MfaChallengePurpose.LOGIN_ENROLL)
        return when (state) {
            is MfaService.PreSessionState.Active -> {
                view("mfa/enroll", request, mapOf("accountLabel" to accountLabel(state.user.displayName, state.user.email)))
            }

            MfaService.PreSessionState.PasswordChangeRequired,
            MfaService.PreSessionState.AlreadyEnrolled,
            -> {
                restartSignIn(request, response)
            }

            MfaService.PreSessionState.UserInactive -> {
                clearTxAndRedirect(response, "/login?error=inactive")
            }

            else -> {
                clearTxAndRedirect(response, "/login?error=mfa_required")
            }
        }
    }

    @PostMapping("/auth/mfa/enroll")
    fun submitEnroll(
        @RequestParam stage: String,
        @RequestParam(required = false, defaultValue = "") enrollmentToken: String,
        @RequestParam(required = false, defaultValue = "") code: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): ModelAndView {
        noStore(response)
        sameOriginGuard.requireSameOrigin(request)
        return when (stage) {
            STAGE_START -> handleEnrollStart(enrollmentToken, request, response)
            STAGE_VERIFY -> handleEnrollVerify(code, request, response)
            else -> view("mfa/enroll", request, mapOf("errorMessage" to "Invalid enrollment stage."), HttpStatus.BAD_REQUEST)
        }
    }

    @GetMapping("/auth/mfa/challenge")
    fun challengeForm(
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): ModelAndView {
        noStore(response)
        val principal = currentPrincipalOrNull()
        val purpose = MfaChallengePurpose.LOGIN_CHALLENGE
        val state = mfaService.inspectPreSession(txToken(request), purpose, principal?.userId, principal?.ceremonyId)
        return when (state) {
            is MfaService.PreSessionState.Active -> {
                view("mfa/challenge", request, mapOf("accountLabel" to accountLabel(state.user.displayName, state.user.email)))
            }

            MfaService.PreSessionState.PasswordChangeRequired,
            MfaService.PreSessionState.NoActiveFactor,
            -> {
                restartSignIn(request, response)
            }

            MfaService.PreSessionState.UserInactive -> {
                clearTxAndRedirect(response, "/login?error=inactive")
            }

            else -> {
                clearTxAndRedirect(response, "/login?error=mfa_required")
            }
        }
    }

    @PostMapping("/auth/mfa/challenge")
    fun submitChallenge(
        @RequestParam code: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): ModelAndView {
        noStore(response)
        sameOriginGuard.requireSameOrigin(request)
        val clientIp = clientAddressResolver.clientAddressOf(request)
        val result =
            mfaService.verifyChallenge(
                rawTxToken = txToken(request),
                submittedCode = code,
                authenticatedPrincipal = currentPrincipalOrNull(),
                clientIp = clientIp,
                sourceIp = clientIp,
                userAgent = request.getHeader("User-Agent"),
            )
        return when (result) {
            is MfaService.VerifyResult.Verified -> {
                response.addCookie(MfaTokens.clearedTransactionCookie(authProperties))
                response.addCookie(sessionCookie(result.session.jwt, authProperties))
                ModelAndView("redirect:${result.session.returnTo}")
            }

            MfaService.VerifyResult.PasswordChangeRequired -> {
                clearTxAndRedirect(response, "/login?error=mfa_required")
            }

            MfaService.VerifyResult.UserInactive -> {
                clearTxAndRedirect(response, "/login?error=inactive")
            }

            is MfaService.VerifyResult.Rejected -> {
                if (result.exhausted) {
                    clearTxAndRedirect(response, "/login?error=mfa_failed")
                } else {
                    view("mfa/challenge", request, mapOf("errorMessage" to INVALID_CODE_MESSAGE), HttpStatus.BAD_REQUEST)
                }
            }

            MfaService.VerifyResult.MissingOrExpired -> {
                clearTxAndRedirect(response, "/login?error=mfa_required")
            }
        }
    }

    @PostMapping("/auth/mfa/cancel")
    fun cancel(
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): String {
        noStore(response)
        sameOriginGuard.requireSameOrigin(request)
        mfaService.cancelPreSession(txToken(request))
        response.addCookie(MfaTokens.clearedTransactionCookie(authProperties))
        return "redirect:/login"
    }

    @GetMapping("/auth/mfa/replace")
    @RequiredScope(Permission.AUTH_FACTOR_OWN)
    fun replaceForm(
        @RequestParam(required = false) error: String?,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): ModelAndView {
        noStore(response)
        val principal = requireSessionPrincipal()
        val requiresPassword = mfaService.replacementRequiresPassword(principal)
        val model =
            buildMap<String, Any> {
                put("accountLabel", accountLabel(principal.displayName, principal.email))
                put("requiresPassword", requiresPassword)
                if (error == "expired") {
                    put("errorMessage", "Your replacement session expired. Start again.")
                }
            }
        return view("mfa/replace", request, model)
    }

    @PostMapping("/auth/mfa/replace")
    @RequiredScope(Permission.AUTH_FACTOR_OWN)
    fun submitReplace(
        @RequestParam stage: String,
        @RequestParam(required = false, defaultValue = "") currentCode: String,
        @RequestParam(required = false) currentPassword: String?,
        @RequestParam(required = false, defaultValue = "") code: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): ModelAndView {
        noStore(response)
        sameOriginGuard.requireSameOrigin(request)
        val principal = requireSessionPrincipal()
        return when (stage) {
            STAGE_START -> {
                handleReplaceStart(principal, currentCode, currentPassword, request, response)
            }

            STAGE_VERIFY -> {
                handleReplaceVerify(principal, code, request, response)
            }

            STAGE_CANCEL -> {
                handleReplaceCancel(principal, request, response)
            }

            else -> {
                view(
                    "mfa/replace",
                    request,
                    replaceFormModel(principal, "Invalid replacement stage."),
                    HttpStatus.BAD_REQUEST,
                )
            }
        }
    }

    // ------------------------------------------------------------------ stage helpers

    private fun handleEnrollStart(
        enrollmentToken: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): ModelAndView {
        val clientIp = clientAddressResolver.clientAddressOf(request)
        val rawTxToken = txToken(request)
        return when (val result = mfaService.startEnrollment(rawTxToken, enrollmentToken, clientIp)) {
            is MfaService.EnrollStartResult.DisplayOnce -> {
                // The start just granted the setup CHALLENGE_TTL_SECONDS from now; the browser's
                // cookie gets the same five minutes, with the same token through the same builder
                // (#1237 r8 D12). Only a consumed authorization and a bound seed reach this branch.
                rawTxToken?.let { response.addCookie(MfaTokens.transactionCookie(it, authProperties)) }
                view("mfa/enroll-verify", request, displayModel(result.display))
            }

            MfaService.EnrollStartResult.PasswordChangeRequired,
            MfaService.EnrollStartResult.AlreadyEnrolled,
            -> {
                clearTxAndRedirect(response, "/login?error=mfa_required")
            }

            is MfaService.EnrollStartResult.Rejected -> {
                if (result.exhausted) {
                    clearTxAndRedirect(response, "/login?error=mfa_failed")
                } else {
                    view("mfa/enroll", request, mapOf("errorMessage" to INVALID_AUTH_TOKEN_MESSAGE), HttpStatus.BAD_REQUEST)
                }
            }

            MfaService.EnrollStartResult.MissingOrExpired -> {
                clearTxAndRedirect(response, "/login?error=mfa_required")
            }
        }
    }

    private fun handleEnrollVerify(
        code: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): ModelAndView {
        val clientIp = clientAddressResolver.clientAddressOf(request)
        val result =
            mfaService.verifyEnrollment(
                rawTxToken = txToken(request),
                submittedCode = code,
                clientIp = clientIp,
                sourceIp = clientIp,
                userAgent = request.getHeader("User-Agent"),
            )
        return when (result) {
            is MfaService.VerifyResult.Verified -> {
                response.addCookie(MfaTokens.clearedTransactionCookie(authProperties))
                response.addCookie(sessionCookie(result.session.jwt, authProperties))
                ModelAndView("redirect:${result.session.returnTo}")
            }

            MfaService.VerifyResult.PasswordChangeRequired -> {
                clearTxAndRedirect(response, "/login?error=mfa_required")
            }

            MfaService.VerifyResult.UserInactive -> {
                clearTxAndRedirect(response, "/login?error=inactive")
            }

            is MfaService.VerifyResult.Rejected -> {
                if (result.exhausted) {
                    clearTxAndRedirect(response, "/login?error=mfa_failed")
                } else {
                    // Never re-display the secret or QR code on retry; ask only for a fresh 6-digit code.
                    view("mfa/enroll-verify-retry", request, mapOf("errorMessage" to INVALID_CODE_MESSAGE), HttpStatus.BAD_REQUEST)
                }
            }

            MfaService.VerifyResult.MissingOrExpired -> {
                clearTxAndRedirect(response, "/login?error=mfa_required")
            }
        }
    }

    private fun handleReplaceStart(
        principal: AuthenticatedPrincipal,
        currentCode: String,
        currentPassword: String?,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): ModelAndView {
        val clientIp = clientAddressResolver.clientAddressOf(request)
        return when (val result = mfaService.startReplacement(principal, currentCode, currentPassword, clientIp)) {
            is MfaService.ReplaceStartResult.DisplayOnce -> {
                response.addCookie(MfaTokens.transactionCookie(result.rawTxToken, authProperties))
                view("mfa/replace-verify", request, displayModel(result.display))
            }

            MfaService.ReplaceStartResult.FreshPrimaryRequired -> {
                view(
                    "mfa/replace",
                    request,
                    replaceFormModel(principal, "Please re-authenticate before replacing your authenticator."),
                    HttpStatus.BAD_REQUEST,
                )
            }

            MfaService.ReplaceStartResult.AccountLocked -> {
                view(
                    "mfa/replace",
                    request,
                    replaceFormModel(principal, "Too many failed attempts — this account is temporarily locked."),
                    HttpStatus.FORBIDDEN,
                )
            }

            MfaService.ReplaceStartResult.NoActiveFactor -> {
                clearTxAndRedirect(response, "/login?error=mfa_required")
            }

            MfaService.ReplaceStartResult.InvalidCredentials -> {
                view(
                    "mfa/replace",
                    request,
                    replaceFormModel(principal, "Verification failed. Check your credentials and current authenticator code."),
                    HttpStatus.BAD_REQUEST,
                )
            }
        }
    }

    private fun handleReplaceVerify(
        principal: AuthenticatedPrincipal,
        code: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): ModelAndView {
        val clientIp = clientAddressResolver.clientAddressOf(request)
        val result = mfaService.verifyReplacement(principal, txToken(request), code, clientIp)
        return when (result) {
            is MfaService.VerifyResult.Verified -> {
                response.addCookie(MfaTokens.clearedTransactionCookie(authProperties))
                response.addCookie(sessionCookie(result.session.jwt, authProperties))
                val target = if (principal.workspace != null) "/settings?ok=mfa_replaced" else "/workspaces?ok=mfa_replaced"
                ModelAndView("redirect:$target")
            }

            MfaService.VerifyResult.UserInactive -> {
                response.addCookie(MfaTokens.clearedTransactionCookie(authProperties))
                response.addCookie(MfaTokens.clearedSessionCookie(authProperties))
                ModelAndView("redirect:/login?error=inactive")
            }

            is MfaService.VerifyResult.Rejected -> {
                if (result.exhausted) {
                    response.addCookie(MfaTokens.clearedTransactionCookie(authProperties))
                    view(
                        "mfa/replace",
                        request,
                        replaceFormModel(principal, "Too many failed attempts. Start authenticator replacement again."),
                        HttpStatus.BAD_REQUEST,
                    )
                } else {
                    view("mfa/replace-verify-retry", request, mapOf("errorMessage" to INVALID_CODE_MESSAGE), HttpStatus.BAD_REQUEST)
                }
            }

            else -> {
                clearTxAndRedirect(response, "${MfaService.REPLACE_PATH}?error=expired")
            }
        }
    }

    private fun handleReplaceCancel(
        principal: AuthenticatedPrincipal,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): ModelAndView {
        mfaService.cancelReplacement(principal.userId, txToken(request))
        val target = if (principal.workspace != null) "/settings" else "/workspaces"
        return clearTxAndRedirect(response, target)
    }

    // ------------------------------------------------------------------ error boundaries

    @ExceptionHandler(AuthRateLimitedException::class)
    fun onRateLimited(
        error: AuthRateLimitedException,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): ModelAndView? {
        noStore(response)
        response.setHeader(HttpHeaders.RETRY_AFTER, error.retryAfterSeconds.toString())
        if (!wantsHtml(request)) {
            authErrorWriter.write(request, response, error)
            return null
        }
        return view(
            "mfa/status-error",
            request,
            mapOf(
                "statusTitle" to "Too many attempts",
                "errorMessage" to error.userMessage,
                "retryAfterSeconds" to error.retryAfterSeconds,
            ),
            HttpStatus.TOO_MANY_REQUESTS,
        )
    }

    @ExceptionHandler(AuthorizationUnavailableException::class)
    fun onAuthorizationUnavailable(
        error: AuthorizationUnavailableException,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): ModelAndView? = writeUnavailable(error, request, response)

    @ExceptionHandler(DataAccessException::class, TransactionException::class)
    fun onStorageUnavailable(
        error: RuntimeException,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): ModelAndView? {
        log.warn("MFA database operation unavailable path={} cause={}", request.requestURI, error.javaClass.simpleName)
        return writeUnavailable(AuthorizationUnavailableException(cause = error), request, response)
    }

    @ExceptionHandler(MfaSeedVersionMismatchException::class)
    fun onVersionMismatch(
        error: MfaSeedVersionMismatchException,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): ModelAndView? {
        log.warn("MFA sealed seed key version mismatch path={} reason={}", request.requestURI, error.message)
        return writeUnavailable(AuthorizationUnavailableException(cause = error), request, response)
    }

    @ExceptionHandler(CsrfInvalidException::class)
    fun onSameOriginRejected(
        error: CsrfInvalidException,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        noStore(response)
        authErrorWriter.write(request, response, error)
    }

    // ------------------------------------------------------------------ utilities

    private fun writeUnavailable(
        error: AuthorizationUnavailableException,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): ModelAndView? {
        noStore(response)
        if (!wantsHtml(request)) {
            authErrorWriter.write(request, response, error)
            return null
        }
        return view(
            "mfa/status-error",
            request,
            mapOf("statusTitle" to "Temporarily unavailable", "errorMessage" to error.userMessage),
            HttpStatus.SERVICE_UNAVAILABLE,
        )
    }

    private fun wantsHtml(request: HttpServletRequest): Boolean =
        request.getHeader(HX_REQUEST_HEADER) == null &&
            request.getHeader(HttpHeaders.ACCEPT)?.contains("text/html", ignoreCase = true) == true

    private fun replaceFormModel(
        principal: AuthenticatedPrincipal,
        errorMessage: String,
    ): Map<String, Any> {
        val requiresPassword = mfaService.replacementRequiresPassword(principal)
        return mapOf(
            "accountLabel" to accountLabel(principal.displayName, principal.email),
            "requiresPassword" to requiresPassword,
            "errorMessage" to errorMessage,
        )
    }

    private fun displayModel(display: MfaService.EnrollmentDisplay): Map<String, Any> =
        buildMap {
            put("manualSecret", display.manualSecret)
            put("otpauthUri", display.otpauthUri)
            put("accountLabel", display.accountLabel)
            display.qrDataUri?.let { put("qrDataUri", it) }
        }

    private fun view(
        template: String,
        request: HttpServletRequest,
        extra: Map<String, Any> = emptyMap(),
        status: HttpStatus = HttpStatus.OK,
    ): ModelAndView =
        ModelAndView(
            template,
            buildMap {
                // The error page must render even when the user store is unavailable.
                put("activeTheme", if (template == "mfa/status-error") uiProperties.theme else themeResolver.resolve(request))
                putAll(extra)
            },
            status,
        )

    private fun restartSignIn(
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): ModelAndView {
        mfaService.cancelPreSession(txToken(request))
        return clearTxAndRedirect(response, "/login?error=mfa_required")
    }

    private fun clearTxAndRedirect(
        response: HttpServletResponse,
        target: String,
    ): ModelAndView {
        response.addCookie(MfaTokens.clearedTransactionCookie(authProperties))
        return ModelAndView("redirect:$target")
    }

    private fun txToken(request: HttpServletRequest): String? =
        request.cookies?.firstOrNull { it.name == MfaTokens.TRANSACTION_COOKIE }?.value

    private fun currentPrincipalOrNull(): AuthenticatedPrincipal? =
        SecurityContextHolder.getContext().authentication?.principal as? AuthenticatedPrincipal

    private fun requireSessionPrincipal(): AuthenticatedPrincipal {
        val principal = currentPrincipalOrNull() ?: throw SessionRequiredException("mfa.replace")
        if (principal.authMethod != AuthMethod.OIDC || principal.keyRole != null) {
            throw SessionRequiredException("mfa.replace")
        }
        return principal
    }

    private fun accountLabel(
        displayName: String,
        email: String,
    ): String = BidiSanitizer.sanitize("$displayName ($email)")

    private fun noStore(response: HttpServletResponse) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, NO_STORE)
    }

    private companion object {
        const val STAGE_START = "start"
        const val STAGE_VERIFY = "verify"
        const val STAGE_CANCEL = "cancel"
        const val NO_STORE = "no-store"
        const val HX_REQUEST_HEADER = "HX-Request"
        const val INVALID_CODE_MESSAGE = "Invalid verification code. Please try again."
        const val INVALID_AUTH_TOKEN_MESSAGE = "Invalid or expired enrollment authorization token."
        private val log = LoggerFactory.getLogger(MfaUiController::class.java)
    }
}

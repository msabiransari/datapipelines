package co.datapipelines.web.ui

import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.ClientAddressResolver
import co.datapipelines.auth.LocalAuthService
import co.datapipelines.auth.LoginMethod
import co.datapipelines.auth.MfaService
import co.datapipelines.auth.MfaTokens
import co.datapipelines.auth.SessionInvalidException
import co.datapipelines.auth.User
import co.datapipelines.auth.UserService
import co.datapipelines.auth.oauth.AttemptCookie
import co.datapipelines.auth.sessionCookie
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Controller
import org.springframework.validation.BindException
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.MissingServletRequestParameterException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.server.ResponseStatusException

/**
 * Local username/password login (auth.md §5A, dp-auth-spec §4) — the form half of the login screen.
 *
 * #1237: verified primary password login never mints `dp_session`, never resolves workspaces or
 * materializes invitations, and never writes `auth.login.success` or `last_login_at`. Instead it
 * clears any stale `dp_session`, starts a bound server-side pre-session transaction (`dp_mfa_tx`),
 * and redirects into `/auth/mfa/password`, `/auth/mfa/enroll`, or `/auth/mfa/challenge`. Where MFA is not required
 * (#1417) and no password change is owed, the same deferred completion runs at once and issues the session.
 */
@Controller
class LocalLoginController(
    private val localAuthService: LocalAuthService,
    private val authProperties: AuthProperties,
    private val clientAddressResolver: ClientAddressResolver,
    private val mfaService: MfaService,
) : ShellPage {
    @PostMapping("/login")
    fun login(
        @RequestParam email: String,
        @RequestParam password: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): String {
        if (!authProperties.local.enabled) {
            // The method does not exist in this deployment — a 404, not a login error.
            throw ResponseStatusException(HttpStatus.NOT_FOUND, "Local password login is not enabled")
        }
        return when (
            val result =
                localAuthService.authenticate(
                    email = email,
                    password = password,
                    sourceIp = clientAddressResolver.clientAddressOf(request),
                    userAgent = request.getHeader("User-Agent"),
                )
        ) {
            is LocalAuthService.LocalLoginResult.Success -> {
                val primaryOnly =
                    mfaService.primaryOnlyLogin(
                        result.user,
                        LoginMethod.PWD,
                        UserService.LOCAL_PROVIDER,
                        attemptLocator = AttemptCookie.read(request),
                    )
                if (primaryOnly != null) signIn(primaryOnly, request, response) else startNextStep(result.user, request, response)
            }

            // Unknown email, OIDC-only account and wrong password all land here — the
            // banner must not tell them apart (§5A.5).
            is LocalAuthService.LocalLoginResult.BadCredentials -> {
                "redirect:/login?error=credentials"
            }

            is LocalAuthService.LocalLoginResult.Locked -> {
                "redirect:/login?error=locked"
            }

            is LocalAuthService.LocalLoginResult.Inactive -> {
                "redirect:/login?error=inactive"
            }
        }
    }

    /** The authenticator or forced password change step, with no session until it is done. */
    private fun startNextStep(
        user: User,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): String {
        response.addCookie(MfaTokens.clearedSessionCookie(authProperties))
        val started =
            mfaService.beginPrimaryLogin(
                user = user,
                loginMethod = LoginMethod.PWD,
                provider = UserService.LOCAL_PROVIDER,
                attemptLocator = AttemptCookie.read(request),
            )
        response.addCookie(MfaTokens.transactionCookie(started.rawToken, authProperties))
        return "redirect:${started.redirectPath}"
    }

    /** #1417: a local development app that does not require MFA signs in here, through the same completion. */
    private fun signIn(
        login: MfaService.PrimaryOnlyLogin,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): String {
        val session =
            try {
                mfaService.completePrimaryOnly(login, clientAddressResolver.clientAddressOf(request), request.getHeader("User-Agent"))
            } catch (e: SessionInvalidException) {
                response.addCookie(MfaTokens.clearedSessionCookie(authProperties))
                throw e
            }
        response.addCookie(sessionCookie(session.jwt, authProperties))
        return "redirect:${session.returnTo}"
    }

    @ExceptionHandler(
        MissingServletRequestParameterException::class,
        MethodArgumentNotValidException::class,
        BindException::class,
    )
    fun onUnbindableLoginForm(error: Exception): String {
        log.debug("400 POST /login: the form did not bind: {}", error.message)
        return "redirect:/login?error=credentials"
    }

    private companion object {
        private val log = LoggerFactory.getLogger(LocalLoginController::class.java)
    }
}

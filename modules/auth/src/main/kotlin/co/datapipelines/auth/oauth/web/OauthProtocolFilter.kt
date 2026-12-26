package co.datapipelines.auth.oauth.web

import co.datapipelines.auth.oauth.OauthError
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.security.oauth2.server.authorization.context.AuthorizationServerContext
import org.springframework.security.oauth2.server.authorization.context.AuthorizationServerContextHolder
import org.springframework.transaction.TransactionException
import org.springframework.web.filter.OncePerRequestFilter

/**
 * The door of the protocol chains (#1239 §A.1 to §A.4): bounds a form before anything reads it, charges the address budget of
 * the routes that owe it whoever asks, and answers an outage below it in the protocol's own terms. It authenticates nobody.
 */
class OauthProtocolFilter(
    private val context: AuthorizationServerContext,
    private val budgets: OauthBudgets,
    private val answers: OauthAnswers,
) : OncePerRequestFilter() {
    private val log = LoggerFactory.getLogger(OauthProtocolFilter::class.java)

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
    ) {
        val route = requireNotNull(OauthRoute.of(request)) { "the protocol chains match only their own routes" }
        AuthorizationServerContextHolder.setContext(context)
        try {
            if (route.isForm) requireForm(request)
            if (route == OauthRoute.AUTHORIZE || route == OauthRoute.REVOKE) budgets.chargeAddress(request)
            if (route.isDocument) OauthBrowserOrigin.anyone(response)
            filterChain.doFilter(request, response)
        } catch (e: OauthRefusal) {
            refuse(request, response, e)
        } catch (e: DataAccessException) {
            outage(route, request, response, e)
        } catch (e: TransactionException) {
            outage(route, request, response, e)
        } catch (e: IllegalStateException) {
            // The key-set filter wraps its source's failure in this type.
            if (e.cause !is DataAccessException) throw e
            outage(route, request, response, e)
        } finally {
            AuthorizationServerContextHolder.resetContext()
        }
    }

    /**
     * One form of known, bounded length in the body and nothing in the address. A client proves itself in that form, so an
     * `Authorization` header is a second proof and is refused rather than ignored.
     */
    private fun requireForm(request: HttpServletRequest) {
        val type = request.contentType?.let { runCatching { MediaType.parseMediaType(it) }.getOrNull() }
        val form = type != null && MediaType.APPLICATION_FORM_URLENCODED.isCompatibleWith(type)
        val bounded = request.contentLengthLong in 1..MAX_FORM_BYTES
        val elsewhere = request.getHeader(HttpHeaders.AUTHORIZATION) != null || request.queryString != null
        if (form && bounded && !elsewhere) return
        budgets.chargeUnnamed(request)
        refuseRequest()
    }

    private fun refuse(
        request: HttpServletRequest,
        response: HttpServletResponse,
        refusal: OauthRefusal,
    ) {
        OauthBrowserOrigin.write(request, response)
        answers.error(response, refusal.error, refusal.retryAfterSeconds)
    }

    private fun outage(
        route: OauthRoute,
        request: HttpServletRequest,
        response: HttpServletResponse,
        cause: RuntimeException,
    ) {
        log.warn("event=oauth.route_unavailable route={} cause={}", route, cause.javaClass.simpleName)
        refuse(request, response, OauthRefusal(OauthError.TEMPORARILY_UNAVAILABLE))
    }

    private companion object {
        /** The catalog's `max_bytes` of every protocol operation. */
        const val MAX_FORM_BYTES = 16_384L
    }
}

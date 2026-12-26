package co.datapipelines.auth.oauth.web

import co.datapipelines.auth.oauth.OauthError
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.security.oauth2.server.authorization.context.AuthorizationServerContext
import org.springframework.security.oauth2.server.authorization.context.AuthorizationServerContextHolder
import org.springframework.transaction.TransactionException
import org.springframework.web.filter.OncePerRequestFilter

/**
 * The door of the Business chain (#1239 §A.1 to §A.4): charges the address of the two rows that owe it, says who may read an
 * answer from another origin, and gives an outage below it the application's error form. It authenticates nobody.
 */
class BusinessProtocolFilter(
    private val context: AuthorizationServerContext,
    private val budgets: OauthBudgets,
    private val answers: BusinessRouteAnswers,
) : OncePerRequestFilter() {
    private val log = LoggerFactory.getLogger(BusinessProtocolFilter::class.java)

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
    ) {
        val route = requireNotNull(BusinessRoute.of(request)) { "the Business chain matches only its own routes" }
        if (route.isDocument) OauthBrowserOrigin.anyone(response) else BusinessCors.vary(response)
        AuthorizationServerContextHolder.setContext(context)
        try {
            if (route == BusinessRoute.PROVIDERS || route == BusinessRoute.CALLBACK) budgets.chargeAddress(request)
            filterChain.doFilter(request, response)
        } catch (e: OauthRefusal) {
            answers.error(request, response, e.error, e.retryAfterSeconds)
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

    private fun outage(
        route: BusinessRoute,
        request: HttpServletRequest,
        response: HttpServletResponse,
        cause: RuntimeException,
    ) {
        log.warn("event=oauth.route_unavailable route={} cause={}", route, cause.javaClass.simpleName)
        answers.error(request, response, OauthError.TEMPORARILY_UNAVAILABLE)
    }
}

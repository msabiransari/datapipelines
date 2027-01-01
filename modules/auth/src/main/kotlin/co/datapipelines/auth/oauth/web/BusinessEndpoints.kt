package co.datapipelines.auth.oauth.web

import co.datapipelines.auth.oauth.AuthorizeOutcome
import co.datapipelines.auth.oauth.BusinessAttemptCookie
import co.datapipelines.auth.oauth.BusinessOpenRequest
import co.datapipelines.auth.oauth.BusinessSessionCookie
import co.datapipelines.auth.oauth.BusinessSignInBackend
import co.datapipelines.auth.oauth.ClientBudget
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.OriginStanding
import co.datapipelines.auth.oauth.ProvidersOutcome
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.web.filter.OncePerRequestFilter

/**
 * The Business sign-in rows over [backend] (#1239 §A.2): the provider list, the provider's return, and the opening of a
 * session with its preflight. The two public documents pass through to the library's own filters.
 */
class BusinessEndpoints(
    private val backend: BusinessSignInBackend,
    private val budgets: OauthBudgets,
    private val answers: BusinessRouteAnswers,
    private val returns: OauthAnswers,
    private val mapper: ObjectMapper,
) : OncePerRequestFilter() {
    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
    ) {
        when (BusinessRoute.of(request)) {
            BusinessRoute.PROVIDERS -> answering(request, response) { providers(request, response) }
            BusinessRoute.CALLBACK -> answering(request, response) { callback(request, response) }
            BusinessRoute.OPEN -> answering(request, response) { open(request, response) }
            BusinessRoute.OPEN_PREFLIGHT -> answering(request, response) { preflight(request, response) }
            BusinessRoute.RESOURCE_METADATA, BusinessRoute.KEYS, null -> filterChain.doFilter(request, response)
        }
    }

    /** A refusal is answered here: the chain's own exception filter would take it for a missing login. */
    private fun answering(
        request: HttpServletRequest,
        response: HttpServletResponse,
        serve: () -> Unit,
    ) {
        try {
            serve()
        } catch (e: OauthRefusal) {
            answers.error(request, response, e.error, e.retryAfterSeconds)
        }
    }

    private fun providers(
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        val query = BusinessForms.providers(request)
        val origin = OauthForms.originOf(request)
        when (val outcome = backend.providers(query.clientId, query.resource)) {
            is ProvidersOutcome.Listed -> {
                if (origin != null && origin != outcome.origin) refuseRequest(OauthError.ACCESS_DENIED)
                origin?.let { BusinessCors.allow(response, it, credentials = false) }
                answers.providers(response, outcome)
            }

            ProvidersOutcome.Refused -> {
                refuseRequest(OauthError.ACCESS_DENIED)
            }

            ProvidersOutcome.Unavailable -> {
                refuseRequest(OauthError.TEMPORARILY_UNAVAILABLE)
            }
        }
    }

    /** The attempt cookie stays: opening the session reads it once more, and it ends with its attempt. */
    private fun callback(
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        when (val outcome = backend.callback(BusinessForms.callback(request))) {
            is AuthorizeOutcome.Local -> answers.error(request, response, outcome.error)
            else -> returns.authorize(request, response, outcome, resumed = false)
        }
    }

    private fun open(
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        val tooLarge = BusinessForms.isTooLarge(request)
        val grant = BusinessForms.openingGrant(request)
        val origin = OauthForms.origins(request).singleOrNull()
        if (tooLarge || grant == null || origin == null) {
            // Refused before anyone was named, it still costs its sender.
            budgets.chargeUnnamed(request)
            return when {
                tooLarge -> answers.tooLarge(request, response)
                grant == null -> answers.noCredential(request, response)
                else -> refuseRequest()
            }
        }
        charge(request, response, backend.openingClient(grant), origin)
        BusinessForms.requireEmptyObject(request, mapper)
        val sessions = BusinessSessionCookie.locators(BusinessForms.cookies(request))
        val opening = BusinessOpenRequest(grant, origin, sessions, BusinessAttemptCookie.read(request))
        answers.open(request, response, backend.open(opening))
    }

    /** The page of the client the grant is bound to may read whatever follows, the refusals included; no other page may. */
    private fun charge(
        request: HttpServletRequest,
        response: HttpServletResponse,
        payer: ClientBudget,
        origin: String,
    ) {
        when (payer) {
            is ClientBudget.Registered -> {
                if (payer.origin == origin) BusinessCors.allow(response, origin, credentials = true)
                budgets.chargeClient(request, payer.clientId)
            }

            ClientBudget.Unknown -> {
                budgets.chargeAddress(request)
            }

            ClientBudget.Unavailable -> {
                refuseRequest(OauthError.TEMPORARILY_UNAVAILABLE)
            }
        }
    }

    private fun preflight(
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        val origin = OauthForms.originOf(request)?.takeIf { BusinessCors.asksToOpen(request) } ?: refuseRequest(OauthError.ACCESS_DENIED)
        when (backend.origin(origin)) {
            OriginStanding.REGISTERED -> BusinessCors.preflight(response, origin)
            OriginStanding.UNKNOWN -> refuseRequest(OauthError.ACCESS_DENIED)
            OriginStanding.UNAVAILABLE -> refuseRequest(OauthError.TEMPORARILY_UNAVAILABLE)
        }
    }
}

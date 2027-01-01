package co.datapipelines.auth.oauth.web

import co.datapipelines.auth.AuthErrorWriter
import co.datapipelines.auth.BusinessRequestAuthorizer
import co.datapipelines.auth.oauth.BusinessOpenOutcome
import co.datapipelines.auth.oauth.BusinessSessionCookie
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.ProvidersOutcome
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import java.time.Instant

/**
 * Writes the answers of the Business rows: the closed models of the operation catalog and its `application.*` envelope
 * (#1239 §A.1, §A.2). A refusal says what kind it is and never which check failed.
 */
class BusinessRouteAnswers(
    private val errors: AuthErrorWriter,
    private val mapper: ObjectMapper,
    private val now: () -> Instant = Instant::now,
) {
    private enum class Refusal(
        val status: Int,
        val code: String,
        val message: String,
        val userMessage: String,
    ) {
        INVALID(
            HttpServletResponse.SC_BAD_REQUEST,
            BusinessRequestAuthorizer.CODE_INVALID_INPUT,
            "The request does not have the documented form.",
            "This request could not be read. Start again from the application.",
        ),
        CREDENTIAL(
            HttpServletResponse.SC_UNAUTHORIZED,
            BusinessRequestAuthorizer.CODE_INVALID_TOKEN,
            "The credential does not open a session. A fresh sign-in is needed.",
            "Sign in again to continue.",
        ),
        DENIED(
            HttpServletResponse.SC_FORBIDDEN,
            BusinessRequestAuthorizer.CODE_NOT_ALLOWED,
            "The request is not allowed.",
            "This is not available to this application.",
        ),
        TOO_LARGE(
            HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE,
            "application.too_large",
            "The request is larger than this route takes.",
            "This request is too large.",
        ),
        CONFLICT(
            HttpServletResponse.SC_CONFLICT,
            BusinessRequestAuthorizer.CODE_CONFLICT,
            "An earlier session is still ending.",
            "An earlier session is still ending. Sign in again in a moment.",
        ),
        LIMITED(
            TOO_MANY,
            "application.rate_limited",
            "Too many requests.",
            "Too many attempts. Wait a moment and try again.",
        ),
        UNAVAILABLE(
            HttpServletResponse.SC_SERVICE_UNAVAILABLE,
            BusinessRequestAuthorizer.CODE_UNAVAILABLE,
            "The service cannot answer now.",
            "Sign-in is temporarily unavailable. Try again later.",
        ),
    }

    fun error(
        request: HttpServletRequest,
        response: HttpServletResponse,
        error: OauthError,
        retryAfterSeconds: Long? = null,
    ) {
        retryAfterSeconds?.let { response.setHeader(HttpHeaders.RETRY_AFTER, it.toString()) }
        val refusal =
            when (error) {
                OauthError.INVALID_REQUEST -> Refusal.INVALID
                OauthError.RATE_LIMITED -> Refusal.LIMITED
                OauthError.TEMPORARILY_UNAVAILABLE -> Refusal.UNAVAILABLE
                else -> Refusal.DENIED
            }
        refuse(request, response, refusal)
    }

    /** The credential itself is missing, malformed or decided against; a fresh sign-in is the way on in every case. */
    fun noCredential(
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer error=\"invalid_token\"")
        refuse(request, response, Refusal.CREDENTIAL)
    }

    fun tooLarge(
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) = refuse(request, response, Refusal.TOO_LARGE)

    private fun refuse(
        request: HttpServletRequest,
        response: HttpServletResponse,
        refusal: Refusal,
    ) = errors.write(request, response, refusal.status, refusal.code, refusal.message, refusal.userMessage)

    fun providers(
        response: HttpServletResponse,
        listed: ProvidersOutcome.Listed,
    ) = json(response, mapOf("providers" to listed.providers.map { mapOf("provider_id" to it.providerId, "label" to it.label) }))

    fun open(
        request: HttpServletRequest,
        response: HttpServletResponse,
        outcome: BusinessOpenOutcome,
    ) {
        when (outcome) {
            is BusinessOpenOutcome.Opened -> {
                opened(response, outcome)
            }

            is BusinessOpenOutcome.Conflict -> {
                conflict(request, response, outcome)
            }

            BusinessOpenOutcome.Refused -> {
                noCredential(request, response)
            }

            BusinessOpenOutcome.Unavailable -> {
                refuse(request, response, Refusal.UNAVAILABLE)
            }
        }
    }

    private fun opened(
        response: HttpServletResponse,
        opened: BusinessOpenOutcome.Opened,
    ) {
        response.addCookie(BusinessSessionCookie.of(opened.clientId, opened.locator, opened.sessionExpiresAt, now()))
        val body =
            linkedMapOf<String, Any>(
                "state" to opened.state,
                "context_revision" to opened.contextRevision,
                "page_proof" to opened.pageProof,
                "session_bearer" to opened.sessionBearer,
                "expires_at" to opened.bearerExpiresAt.epochSecond,
            )
        opened.selected?.let { chosen ->
            body["selected"] =
                listOfNotNull(
                    "principal_id" to chosen.principalId,
                    "assignment_id" to chosen.assignmentId,
                    "role" to chosen.role,
                    "scope" to chosen.scope,
                    chosen.tenantId?.let { "tenant_id" to it },
                ).toMap()
        }
        json(response, body)
    }

    /** The two headers travel together, only to the browser whose own earlier session this is, and never in the body. */
    private fun conflict(
        request: HttpServletRequest,
        response: HttpServletResponse,
        conflict: BusinessOpenOutcome.Conflict,
    ) {
        val status = conflict.statusUrl
        val proof = conflict.statusProof
        if (status != null && proof != null) {
            response.setHeader(HttpHeaders.LOCATION, status)
            response.setHeader(TRANSITION_PROOF, proof)
            BusinessCors.expose(response, listOf(HttpHeaders.LOCATION, TRANSITION_PROOF))
        }
        refuse(request, response, Refusal.CONFLICT)
    }

    private fun json(
        response: HttpServletResponse,
        body: Any,
    ) {
        response.status = HttpServletResponse.SC_OK
        response.contentType = MediaType.APPLICATION_JSON_VALUE
        response.characterEncoding = Charsets.UTF_8.name()
        response.writer.write(mapper.writeValueAsString(body))
    }

    companion object {
        /** Carries the status-only proof of one pending transition (#1294). */
        const val TRANSITION_PROOF = "X-Transition-Proof"
        private const val TOO_MANY = 429
    }
}

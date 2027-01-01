package co.datapipelines.auth.oauth.web

import co.datapipelines.auth.oauth.AttemptCookie
import co.datapipelines.auth.oauth.AuthorizeOutcome
import co.datapipelines.auth.oauth.BusinessAttemptCookie
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.TokenOutcome
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.web.util.HtmlUtils
import org.springframework.web.util.UriUtils

/** Writes the protocol's answers. The chain already states the no-store and no-referrer headers for every one of them. */
class OauthAnswers(
    private val issuer: String,
) {
    fun error(
        response: HttpServletResponse,
        error: OauthError,
        retryAfterSeconds: Long? = null,
    ) {
        if (response.isCommitted) return
        retryAfterSeconds?.let { response.setHeader(HttpHeaders.RETRY_AFTER, it.toString()) }
        json(response, error.status, "{\"error\":\"${error.code}\"}")
    }

    /** The redemption of a pickup. It is not an OAuth access token answer: nothing but an exchange takes this token. */
    fun subject(
        response: HttpServletResponse,
        outcome: TokenOutcome.Subject,
    ) {
        val end = outcome.expiresAt.epochSecond
        val body = "{\"subject_token\":\"${outcome.subjectToken}\",\"expires_at\":$end,\"generation\":${outcome.generation}}"
        json(response, HttpServletResponse.SC_OK, body)
    }

    fun empty(response: HttpServletResponse) = json(response, HttpServletResponse.SC_OK, "{}")

    private fun json(
        response: HttpServletResponse,
        status: Int,
        body: String,
    ) {
        response.status = status
        response.contentType = MediaType.APPLICATION_JSON_VALUE
        response.characterEncoding = Charsets.UTF_8.name()
        response.writer.write(body)
    }

    /**
     * [resumed] is the return from a login. The sign-in page's `form-action 'self'` also governs where its form post is
     * redirected, so a redirect from here to the application would be blocked by the browser. The resumed answer is therefore
     * a page of this origin that moves on by itself, and carries a link for a browser that does not.
     */
    fun authorize(
        request: HttpServletRequest,
        response: HttpServletResponse,
        outcome: AuthorizeOutcome,
        resumed: Boolean,
    ) {
        if (resumed) response.addCookie(AttemptCookie.cleared())
        when (outcome) {
            is AuthorizeOutcome.Code -> {
                leave(response, returnTo(outcome.redirectUri, outcome.state, "code" to outcome.code), resumed)
            }

            // The attempt cookie stays: the protected completion finds the finished sign-in by it.
            is AuthorizeOutcome.LinkCompleted -> {
                leave(response, returnTo(outcome.redirectUri, outcome.state), resumed)
            }

            is AuthorizeOutcome.Return -> {
                leave(response, returnTo(outcome.redirectUri, outcome.state, "error" to outcome.error.code), resumed)
            }

            is AuthorizeOutcome.LoginRequired -> {
                response.addCookie(AttemptCookie.of(outcome.locator, outcome.ttlSeconds))
                response.sendRedirect(request.contextPath + LOGIN)
            }

            is AuthorizeOutcome.UpstreamRequired -> {
                response.addCookie(BusinessAttemptCookie.of(outcome.locator, outcome.ttlSeconds))
                response.sendRedirect(outcome.location)
            }

            is AuthorizeOutcome.Local -> {
                error(response, outcome.error)
            }

            AuthorizeOutcome.NothingToResume -> {
                response.sendRedirect(request.contextPath + DASHBOARD)
            }
        }
    }

    /** The registered return is kept as it is; only the answer is appended, with the issuer that gives it (RFC 9207). */
    private fun returnTo(
        redirectUri: String,
        state: String,
        answer: Pair<String, String>? = null,
    ): String {
        val start = if ('?' in redirectUri) "&" else "?"
        return redirectUri + start +
            listOfNotNull(answer, "state" to state, "iss" to issuer).joinToString("&") { (key, text) ->
                "$key=${UriUtils.encode(text, Charsets.UTF_8)}"
            }
    }

    private fun leave(
        response: HttpServletResponse,
        target: String,
        resumed: Boolean,
    ) {
        if (!resumed) return response.sendRedirect(target)
        val address = HtmlUtils.htmlEscape(target)
        response.status = HttpServletResponse.SC_OK
        response.contentType = MediaType.TEXT_HTML_VALUE
        response.characterEncoding = Charsets.UTF_8.name()
        response.writer.write(
            "<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\"><title>Signed in</title>" +
                "<meta http-equiv=\"refresh\" content=\"0;url=$address\"></head>" +
                "<body><main><p>You are signed in. <a href=\"$address\">Continue to the application</a></p></main></body></html>",
        )
    }

    private companion object {
        const val LOGIN = "/login"
        const val DASHBOARD = "/dashboard"
    }
}

package co.datapipelines.auth.oauth.web

import co.datapipelines.auth.appPath
import co.datapipelines.auth.oauth.OauthPaths
import jakarta.servlet.http.HttpServletRequest
import org.springframework.security.web.util.matcher.RequestMatcher

/**
 * The protocol rows of the System issuer (#1239 Roles, auth.md §8.6.1). A request is a row only with its exact method and its
 * exact undecoded path; anything else belongs to the management chain, which has no handler for it.
 */
enum class OauthRoute(
    val method: String,
    val path: String,
) : RequestMatcher {
    AUTHORIZE("GET", OauthPaths.AUTHORIZE),
    TOKEN("POST", OauthPaths.TOKEN),
    REVOKE("POST", OauthPaths.REVOKE),
    ISSUER_METADATA("GET", OauthPaths.ISSUER_METADATA),
    SYSTEM_METADATA("GET", OauthPaths.SYSTEM_RESOURCE_METADATA),
    SYSTEM_KEYS("GET", OauthPaths.SYSTEM_KEYS),
    ;

    /** The client proves itself with the form it posts; no cookie or header authenticates there. */
    val isForm: Boolean get() = method == "POST"

    /** A public document that names nobody. */
    val isDocument: Boolean get() = this == ISSUER_METADATA || this == SYSTEM_METADATA || this == SYSTEM_KEYS

    override fun matches(request: HttpServletRequest): Boolean = request.method == method && request.appPath() == path

    companion object {
        fun of(request: HttpServletRequest): OauthRoute? = entries.firstOrNull { it.matches(request) }
    }
}

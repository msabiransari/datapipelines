package co.datapipelines.auth.oauth.web

import co.datapipelines.auth.appPath
import co.datapipelines.auth.oauth.OauthPaths
import jakarta.servlet.http.HttpServletRequest
import org.springframework.security.web.util.matcher.RequestMatcher

/**
 * The Business rows of the issuer (#1239 Roles, auth.md §8.6.1), mounted only where Business is enabled as well. As with
 * [OauthRoute], a request is a row only with its exact method and its exact undecoded path.
 */
enum class BusinessRoute(
    val method: String,
    private val path: String,
) : RequestMatcher {
    PROVIDERS("GET", OauthPaths.BUSINESS_PROVIDERS),
    CALLBACK("GET", OauthPaths.BUSINESS_CALLBACK),
    OPEN("POST", OauthPaths.BUSINESS_OPEN),

    /** The browser's own question before [OPEN]; it carries no credential and starts nothing. */
    OPEN_PREFLIGHT("OPTIONS", OauthPaths.BUSINESS_OPEN),
    RESOURCE_METADATA("GET", OauthPaths.BUSINESS_RESOURCE_METADATA),
    KEYS("GET", OauthPaths.BUSINESS_KEYS),
    ;

    /** A public document that names nobody. */
    val isDocument: Boolean get() = this == RESOURCE_METADATA || this == KEYS

    override fun matches(request: HttpServletRequest): Boolean {
        if (request.method != method) return false
        return if (this == CALLBACK) registrationId(request) != null else request.appPath() == path
    }

    companion object {
        /** The registry's own rule for a registration id, so no other segment is a callback. */
        private val REGISTRATION = Regex("[a-z0-9][a-z0-9._-]{0,63}")

        fun of(request: HttpServletRequest): BusinessRoute? = entries.firstOrNull { it.matches(request) }

        /** The provider's registration id in a callback path, or null when the path is not one. */
        fun registrationId(request: HttpServletRequest): String? =
            request
                .appPath()
                .takeIf { it.startsWith(OauthPaths.BUSINESS_CALLBACK + "/") }
                ?.removePrefix(OauthPaths.BUSINESS_CALLBACK + "/")
                ?.takeIf(REGISTRATION::matches)
    }
}

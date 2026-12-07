package co.datapipelines.auth

import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.server.PathContainer

/**
 * The request's path **within this application** — `requestURI` with the servlet context
 * path removed (096 §F, review finding F10).
 *
 * `HttpServletRequest.getRequestURI()` includes the context path. Deployed at the root
 * context — which is how this application ships, and the only way it has ever been run —
 * the context path is `""` and the two are identical, which is exactly what makes this a
 * LATENT bug rather than a live one: every path decision in the auth layer was written
 * against `requestURI`, and every one of them would answer differently under
 * `server.servlet.context-path=/dp`. `/mcp` would stop being recognised as `/mcp`, so the
 * MCP endpoint would start accepting session cookies and demanding CSRF tokens; the
 * promotion prefix would stop matching, so its fail-closed gate would go inert; the login
 * limiter would meter nothing. Each of those fails OPEN, and none of them fails loudly.
 *
 * Two sites already stripped it by hand ([AuthEntryPoint] and `PublishedEndpointController`),
 * which is the tell that the omission elsewhere was an oversight rather than a decision.
 * One spelling for all of them; `ServletPathsTest` pins it with a request that actually
 * carries a context path.
 */
fun HttpServletRequest.appPath(): String = requestURI.removePrefix(contextPath)

/**
 * The request's path within this application, read ONCE: [appPath] parsed with the parse the published-endpoint matcher
 * has always applied (`PathContainer.parsePath`), then written back as text. A separator stays a `/`, and a segment
 * becomes its decoded value with its path parameters (`;name=value`) dropped, so separators, a trailing slash and an
 * empty segment stay where they were. Null when the text cannot be read as one path ([decodedPathOf]).
 *
 * Every reader that DECIDES something on a path reads this text, so that one request has one path whatever its
 * percent-encoded spelling: `/api/rp/v1/pl%61in` is `/api/rp/v1/plain` here. A reader handed this text decodes nothing
 * again — a second decoding would turn `pl%2561in` (decoded once: `pl%61in`) into a third spelling of the request.
 */
fun HttpServletRequest.decodedAppPath(): String? = decodedPathOf(appPath())

/**
 * The pure core of [decodedAppPath], callable without a servlet request: [rawPath] decoded once, segment by segment.
 *
 * Null when the text cannot be read as ONE path: a decoded segment that holds `/` (decoding `%2F` would otherwise turn
 * one segment into two), or a malformed escape (`%zz`, a trailing `%`), which the parse refuses.
 */
fun decodedPathOf(rawPath: String): String? {
    val parsed =
        try {
            PathContainer.parsePath(rawPath)
        } catch (_: IllegalArgumentException) {
            return null
        }
    val text = StringBuilder(rawPath.length)
    for (element in parsed.elements()) {
        if (element is PathContainer.PathSegment) {
            val decoded = element.valueToMatch()
            if (decoded.contains(SEPARATOR)) return null
            text.append(decoded)
        } else {
            text.append(element.value())
        }
    }
    return text.toString()
}

private const val SEPARATOR = '/'

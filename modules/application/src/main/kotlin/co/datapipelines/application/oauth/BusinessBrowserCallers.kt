package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.StoredProtocolSession
import co.datapipelines.authorization.BusinessBrowserCallerOutcome
import co.datapipelines.authorization.BusinessBrowserCallerPort
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.VerifiedBusinessBrowserCaller
import java.util.HexFormat
import java.util.UUID

/** The session cookie of a Business browser client. Each client has its own, so two applications never share a session. */
internal object SessionCookies {
    const val PREFIX = "__Host-dpa-"

    /** The locators in a `Cookie` header, by client. A cookie sent twice proves nothing and is left out. */
    fun locators(cookieHeader: String?): Map<UUID, String> =
        cookieHeader
            .orEmpty()
            .split(';')
            .map(String::trim)
            .filter { it.startsWith(PREFIX) }
            .mapNotNull(::parsed)
            .groupBy({ it.first }, { it.second })
            .filterValues { it.size == 1 }
            .mapValues { it.value.single() }

    private fun parsed(cookie: String): Pair<UUID, String>? {
        val client = cookie.removePrefix(PREFIX).substringBefore('=', "")
        val locator = cookie.substringAfter('=', "")
        return if (CLIENT.matches(client) && LOCATOR.matches(locator)) UUID.fromString(client) to locator else null
    }

    private val CLIENT = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    private val LOCATOR = Regex("[A-Za-z0-9_-]{43}")
}

/**
 * Resolves the browser caller of a protected Business route from its session (#1239 §A.2, for #1295, which registers it).
 *
 * A safe request needs only the session cookie, so a shared page can be opened by its address. A bearer that is presented
 * must match, and every other method needs one. Whether the page context is current is decided by the authorizer, which gets
 * the current one here, also when the request carries none.
 */
internal class BusinessBrowserCallers(
    private val parts: BusinessOauthParts,
    private val reader: BusinessSessionReader,
    private val browser: BrowserProofs,
) : BusinessBrowserCallerPort {
    override fun resolve(
        authorizationHeader: String?,
        cookieHeader: String?,
        pageContextHeader: String?,
        requestPath: String,
        requestMethod: String,
    ): BusinessBrowserCallerOutcome {
        val locators = SessionCookies.locators(cookieHeader)
        val bearer = authorizationHeader?.let(::sessionBearer)
        // Another kind of bearer is another caller's credential; a browser session never stands in for it.
        if (authorizationHeader != null && bearer == null) return BusinessBrowserCallerOutcome.Absent
        if (locators.isEmpty() && bearer == null) return BusinessBrowserCallerOutcome.Absent
        val step =
            parts.gated { operation ->
                if (bearer == null && requestMethod !in SAFE) refuse(BrowserProofs.DENIED, "session_bearer_required")
                val stored = held(locators, bearer)
                if (stored.row.origin == null) refuse(BrowserProofs.DENIED, "session_without_browser")
                val live = reader.requireLive(operation, stored, BrowserProofs.DENIED)
                if (bearer != null) browser.requireBearer(stored, bearer)
                caller(live)
            }
        return when (step) {
            is Step.Done -> BusinessBrowserCallerOutcome.Verified(step.value)
            is Step.Unavailable -> BusinessBrowserCallerOutcome.Rejected(BusinessError.IMPAIRED, step.reason)
            is Step.Refused -> BusinessBrowserCallerOutcome.Rejected(errorOf(step.reason), step.reason)
        }
    }

    private fun sessionBearer(header: String): String? =
        header.removePrefix(SCHEME).takeIf { header.startsWith(SCHEME) && it.startsWith(OAuthBrowserSessionWriter.BEARER_PREFIX) }

    /** The session the bearer names, whose own cookie must be there too; without a bearer exactly one cookie decides. */
    private fun held(
        locators: Map<UUID, String>,
        bearer: String?,
    ): StoredProtocolSession {
        val clientId =
            if (bearer == null) {
                locators.keys.singleOrNull() ?: refuse(BrowserProofs.DENIED, "session_cookie_ambiguous")
            } else {
                browser.clientOf(bearer) ?: refuse(BrowserProofs.DENIED, "session_bearer_unknown")
            }
        val stored = browser.byLocator(locators[clientId]) ?: refuse(BrowserProofs.DENIED, "session_unknown")
        if (stored.row.clientId != clientId) refuse(BrowserProofs.DENIED, "session_of_another_client")
        return stored
    }

    private fun caller(live: LiveSession): VerifiedBusinessBrowserCaller {
        val row = live.stored.row
        val authority = live.authority ?: refuse(BrowserProofs.DENIED, NOTHING_SELECTED)
        return VerifiedBusinessBrowserCaller(
            subjectPrincipalId = authority.grant.principal.id,
            clientId = row.clientId,
            audience = live.entry.audience,
            sessionId = row.sid,
            actorPrincipalId = row.actorPrincipalId,
            scope = authority.scope,
            contextRevision = row.contextRevision,
            sessionRevision = row.sessionRevision,
            pageContextDigest = Digest32.of(HexFormat.of().parseHex(browser.currentPage(live.stored))),
            correlationId = UUID.randomUUID(),
        )
    }

    private fun errorOf(reason: String): BusinessError =
        when (reason) {
            BrowserProofs.EARLIER_CONTEXT -> BusinessError.CONTEXT_CHANGED
            NOTHING_SELECTED -> BusinessError.DENIED
            else -> BusinessError.UNAUTHENTICATED
        }

    private companion object {
        const val SCHEME = "Bearer "
        const val NOTHING_SELECTED = "nothing_selected"
        val SAFE = setOf("GET", "HEAD")
    }
}

package co.datapipelines.application.endpoints

import org.springframework.http.server.PathContainer
import org.springframework.web.util.pattern.PathPattern
import org.springframework.web.util.pattern.PathPatternParser
import org.springframework.web.util.pattern.PatternParseException

/**
 * Matches a request path against the published-endpoint registry (design §4.1).
 *
 * ## Spring's parser as a LIBRARY, never as request mapping
 *
 * The paths users publish never reach Spring's `RequestMappingHandlerMapping`: the whole
 * published subtree is served by ONE catch-all handler whose mapping constrains the category
 * segment itself (ruling R-EP5 — `/api/{category}/…` with the product's `v[0-9]+` and `api`
 * excluded in the pattern), and this class parses and matches the patterns itself with
 * [PathPatternParser]. That is what keeps publishing a database write instead of a mutation of
 * the servlet container's routing table — no re-registration, no restart, no per-instance
 * divergence, and no way for a published path to shadow a product route.
 *
 * ## Longest-literal precedence is NOT implemented, on purpose
 *
 * `PathPattern` implements `Comparable` and Spring's own mapping uses it to prefer `/a/b` over
 * `/a/{x}`. This matcher does not sort, does not rank and has no tie-break — because §4.1
 * refuses to publish an ambiguous pattern in the first place ([EndpointPath.overlaps], enforced
 * by the repository with `endpoint.path_conflict`). At request time **at most one** pattern of a
 * given METHOD (#1037: a route is a method+path pair, and the conflict refusal is per method)
 * can therefore match.
 *
 * That invariant is load-bearing enough to be asserted rather than asserted-in-prose:
 * `EndpointMatcherTest` publishes a conflict-free set and fuzzes request paths against it,
 * failing if any path ever matches two patterns of one method. If the ambiguity check were ever
 * weakened, this matcher would start silently picking one of two meanings for a URL — the fuzz
 * is what makes that go red instead.
 */
class EndpointMatcher(
    endpoints: Collection<PublishedEndpoint>,
) {
    /**
     * The compiled patterns, paired with their rows.
     *
     * Two kinds of row are dropped rather than thrown on, because refusing the whole registry
     * would take every OTHER endpoint down with the bad one:
     *
     * - a pattern Spring's parser rejects — the grammar (§4.1) is strictly narrower than what
     *   `PathPatternParser` accepts, so a parse failure here means the row was written by
     *   something that bypassed [EndpointPath];
     * - a row whose CATEGORY is reserved (R-EP5) — the publish-time `endpoint.path_reserved`
     *   refusal re-checked at serve time, the same posture as the read-only rule: a row that
     *   somehow bypassed the publish check is never served.
     *
     * Either drop is logged by the caller that built this matcher.
     */
    private val compiled: List<Pair<PathPattern, PublishedEndpoint>> =
        endpoints
            .filter { EndpointPath.reservedCategory(it.parsed) == null }
            .mapNotNull { endpoint ->
                runCatching { PARSER.parse(endpoint.pathPattern) }
                    .getOrElse { if (it is PatternParseException) null else throw it }
                    ?.let { it to endpoint }
            }

    /** How many patterns this matcher holds — the non-vacuity handle a fuzz test needs. */
    val size: Int get() = compiled.size

    /**
     * The endpoint this request path resolves to ON [method], with its extracted path variables — or null when
     * nothing matches (§5.6's `404`).
     *
     * [path] is the part AFTER `/api`, with its leading `/` (`/nyc/v1/revenue/Manhattan`), already decoded once by its
     * producer (the serve controller reads `decodedAppPath()`). It is compared AS IT IS: each segment between two `/` is
     * the segment the pattern sees, byte for byte, and no `%XX` sequence in it is decoded again — so the segments matched
     * here are exactly the segments `EndpointPath.ancestors` walks for the same text. The method filter is what makes
     * same-path routes coexist (#1037): `GET /nyc/v1/revenue` and `POST /nyc/v1/revenue` are two entities, and a
     * request for one never resolves to the other — a GET request at a POST-only path is the opaque `404`, not a hit.
     */
    fun match(
        path: String,
        method: EndpointMethod,
    ): Match? {
        val parsed = literal(path)
        val hit =
            compiled.firstOrNull { (pattern, endpoint) ->
                endpoint.method == method && pattern.matches(parsed)
            } ?: return null
        val variables =
            hit.first
                .matchAndExtract(parsed)
                ?.uriVariables
                .orEmpty()
        return Match(hit.second, variables)
    }

    /**
     * Every endpoint of [method] whose pattern matches [path]. Only ever more than one if the §4.1 ambiguity
     * refusal has been bypassed — which is exactly what the fuzz test uses this for. Per method on purpose
     * (#1037): several methods matching one path is the LEGAL cross-method shape, not an ambiguity. [path] is read as
     * it is, as in [match]: nothing in it is decoded.
     */
    fun matchAll(
        path: String,
        method: EndpointMethod,
    ): List<PublishedEndpoint> {
        val parsed = literal(path)
        return compiled.filter { (pattern, endpoint) -> endpoint.method == method && pattern.matches(parsed) }.map { it.second }
    }

    /** A resolved request: the row, and the path variables the pattern bound. */
    data class Match(
        val endpoint: PublishedEndpoint,
        val pathVariables: Map<String, String>,
    )

    private companion object {
        /**
         * [path] as a container whose segments are its own text, byte for byte.
         *
         * Spring's matching parse decodes each segment and drops what follows a `;`; its non-decoding form still turns an
         * encoded separator (`%2F`) inside a segment into `/`. So the two characters that parse treats specially are
         * escaped first — `%` as `%25`, `;` as `%3B` — and the one decoding the parse then applies restores exactly the
         * text handed in.
         */
        fun literal(path: String): PathContainer =
            PathContainer.parsePath(path.replace(PERCENT, ESCAPED_PERCENT).replace(SEMICOLON, ESCAPED_SEMICOLON))

        const val PERCENT = "%"
        const val ESCAPED_PERCENT = "%25"
        const val SEMICOLON = ";"
        const val ESCAPED_SEMICOLON = "%3B"

        /**
         * One parser for every pattern. `PathPatternParser` is thread-safe and its instances are
         * meant to be shared; the parsed [PathPattern]s are immutable.
         */
        val PARSER = PathPatternParser()
    }
}

package co.datapipelines.web.ui

import co.datapipelines.application.endpoints.EndpointRouteKey
import co.datapipelines.dependencies.FamilyKey

/**
 * level 2 (promotion-tree-walk R9, §F) — what the result block shows of an API object: the route decoded from the held
 * object id (the route key) into its method and path — a GET, whose key is the bare path, shows `GET` — and, for a route
 * the step CREATED, exactly ONE sentence read from the object row's `callable_keys` and `bound_nodes`. The page never
 * shows a key's name or id or a node's path.
 */
object PromotionApiObject {
    /** One key sentence: the element's `data-case` (`callable`, `unbound` or `no-live-key`) and its whole text. */
    data class KeySentence(
        val case: String,
        val text: String,
    )

    /** The decoded route of an API object. */
    data class Route(
        val method: String,
        val path: String,
    )

    /** The route [id] names when [family] is the API family; null for every other family or an id that names no route. */
    fun route(
        family: String,
        id: String?,
    ): Route? {
        if (family != FamilyKey.API_ENDPOINT.wire || id == null) return null
        val parsed = EndpointRouteKey.parse(id) ?: return null
        return Route(parsed.method.name, parsed.path)
    }

    /** R9's sentence for a created route at [path], from the two numbers; null when either is absent. */
    fun keySentence(
        path: String,
        callableKeys: Int?,
        boundNodes: Int?,
    ): KeySentence? {
        if (callableKeys == null || boundNodes == null) return null
        return when {
            callableKeys > 0 -> {
                val keys = if (callableKeys == 1) "1 key there can" else "$callableKeys keys there can"
                val what = if (path.contains('{')) "call at least one of its paths now" else "call this API now"
                KeySentence(CASE_CALLABLE, "$keys $what")
            }

            boundNodes == 0 -> {
                KeySentence(CASE_UNBOUND, UNBOUND)
            }

            else -> {
                KeySentence(CASE_NO_LIVE_KEY, NO_LIVE_KEY)
            }
        }
    }

    const val CASE_CALLABLE = "callable"
    const val CASE_UNBOUND = "unbound"
    const val CASE_NO_LIVE_KEY = "no-live-key"

    /** The record's words: nothing is bound at or above the route. */
    const val UNBOUND = "No key can call it yet: nothing is bound at or above it. An administrator there binds a key."

    /** The record's words: the deciding folder is bound, and none of its keys is live. */
    const val NO_LIVE_KEY =
        "No key can call it yet: the folder that decides is bound, but none of its keys is live. An administrator there " +
            "binds a live key."
}

package co.datapipelines.application.endpoints

import java.time.Clock
import java.time.Instant
import java.util.UUID

/**
 * The two numbers of a route a promotion step CREATED (promotion-tree-walk R9): how many keys can call it now, and at how
 * many deciding nodes they are bound. The receiver answers them; nothing about a key travels on the wire.
 *
 * - A method other than GET: 0 and 0, and nothing is read — an exact grant names the route's own id, which did not exist
 *   before the step.
 * - A GET: every GET row of the workspace ([EndpointKeyBindingRepository.findGetBindings]), the rows of dead keys and of
 *   every key kind included, goes to [EndpointDecidingNodes]: the authorizer picks a node before anyone looks at a key, so
 *   a node whose keys are all dead still decides and still shadows a live parent, and a key's kind never chooses a node.
 *   `boundNodes` is the number of deciding nodes; `callableKeys` the number of DISTINCT key ids bound at those nodes that
 *   [served] answers true for, with ONE instant read once for the whole count and the app path of a GET of the route
 *   (`/api` + the first representative).
 *
 * [served] is the key service's question "would this stored key be served at this path, at this moment", handed in as a
 * function so this module gains no dependency; the wiring binds it with the endpoint-serve permission.
 */
class EndpointKeyCount(
    private val bindings: EndpointKeyBindingRepository,
    private val served: (keyId: String, uri: String, at: Instant) -> Boolean,
    private val clock: Clock = Clock.systemUTC(),
) {
    /** The two numbers. */
    data class Count(
        val callableKeys: Int,
        val boundNodes: Int,
    )

    /** The count of the route [method] [pattern] in [workspaceId], read inside the step's transaction after its saves. */
    fun of(
        workspaceId: UUID,
        method: EndpointMethod,
        pattern: EndpointPath.Parsed,
    ): Count {
        if (method != EndpointMethod.GET) return Count(callableKeys = 0, boundNodes = 0)
        val rows = bindings.findGetBindings(workspaceId)
        val decided = EndpointDecidingNodes.of(pattern, workspaceId, rows)
        val at = clock.instant()
        val uri = EndpointPath.API_ROOT + decided.representatives.first()
        val keys =
            rows
                .asSequence()
                .filter { it.workspaceId == workspaceId && it.pathPrefix in decided.nodes }
                .map { it.apiKeyId }
                .distinct()
        return Count(callableKeys = keys.count { served(it, uri, at) }, boundNodes = decided.nodes.size)
    }
}

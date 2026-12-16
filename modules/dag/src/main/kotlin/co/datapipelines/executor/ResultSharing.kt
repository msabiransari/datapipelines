package co.datapipelines.executor

import java.time.Instant
import java.util.UUID

/** The concrete path, method and currently resolved operation used to reach a published result. */
data class ResultRouteClaim(
    val normalizedRoute: String,
    val method: String,
    val operationId: String?,
) {
    internal fun matches(pins: ResultAccessPins): Boolean =
        pins.audience == ResultAudience.ENDPOINT && normalizedRoute == pins.normalizedRoute &&
            method == pins.method && operationId == pins.operationId
}

/** Who is reading a result, and through which door. Built by the surface from what it authenticated, never from input. */
data class ResultReader(
    val principalId: UUID,
    val workspaceId: UUID,
    val channel: String,
    /** Set only where the caller arrived through a published business path; null on the workspace's own routes. */
    val route: ResultRouteClaim? = null,
) {
    companion object {
        const val REST = "rest"
        const val MCP = "mcp"
        const val SCREEN = "screen"
        const val ENDPOINT = "endpoint"
    }
}

/** A live answer to "may this reader have this bound result now?". Anything but [ALLOWED] delivers nothing. */
enum class ResultAccessDecision { ALLOWED, DENIED }

/** Checks live authority for the surface on which an execution was admitted. */
fun interface ResultOriginAuthorizer {
    fun authorize(
        pins: ResultAccessPins,
        reader: ResultReader,
    ): ResultAccessDecision

    companion object {
        val ALLOW_ALL = ResultOriginAuthorizer { _, _ -> ResultAccessDecision.ALLOWED }
    }
}

/**
 * What the server's own sharing policy grants one run (#1288 A.1).
 *
 * @property pins replace the surface's pins on the binding: the decision's caller, actor, scope and revisions.
 * @property identity every input of the reuse decision the executor cannot see for itself — policy, principal, actual
 *   actor, tenant or business scope, role, context revision, client, channel, audience, visibility, filters, cursors.
 *   The executor adds the resolved graph and the typed parameters, so a provider cannot forget those.
 * @property generations the data, visibility and eviction generations the content is valid for.
 */
data class ResultSharingGrant(
    val pins: ResultAccessPins,
    val identity: Map<String, IdentityValue>,
    val generations: Map<String, Long>,
)

/**
 * The server-owned eligibility and context provider (#1288 A.1): the only thing that can allow one execution's result
 * to be served to another. No route, client input, header or configuration key reaches it.
 *
 * The application wires [NONE]. A positive implementation exists only in the integration tests.
 */
interface ResultSharingProvider {
    /** A grant for this exact run, or null: unknown is not eligible. [values] are the validated parameters after defaults. */
    fun grant(
        request: ExecuteRequest,
        values: Map<String, Any?>,
    ): ResultSharingGrant?

    /** The generations as they are now, read again before a result computed or found under [grant] is bound. */
    fun currentGenerations(grant: ResultSharingGrant): Map<String, Long>

    /** The live decision for a reusable binding, asked before every binding and every read, hit or not. */
    fun authorize(
        binding: ExecutionResultBinding,
        reader: ResultReader,
    ): ResultAccessDecision

    /** Live decision for an admitted execution whose content reference may not exist. */
    fun authorize(
        executionId: UUID,
        pins: ResultAccessPins,
        reader: ResultReader,
    ): ResultAccessDecision =
        authorize(
            ExecutionResultBinding(
                executionId,
                ResultReference.ExecutionSpecific(executionId),
                pins,
                PinnedResource(executionId, pins.operationVersion),
                ResultAttribution(pins.method),
                Instant.EPOCH,
            ),
            reader,
        )

    /**
     * Whether this policy's own state holds for a restore epoch that was just opened (#1289): asked inside the rotation,
     * before anything is shared again. Unknown keeps sharing closed.
     */
    fun reconcileAfterRestore(state: ResultRestoreState): Boolean = false

    companion object {
        val NONE: ResultSharingProvider =
            object : ResultSharingProvider {
                /** It grants nothing, so nothing of it can be out of date. */
                override fun reconcileAfterRestore(state: ResultRestoreState): Boolean = true

                override fun grant(
                    request: ExecuteRequest,
                    values: Map<String, Any?>,
                ): ResultSharingGrant? = null

                override fun currentGenerations(grant: ResultSharingGrant): Map<String, Long> = emptyMap()

                override fun authorize(
                    binding: ExecutionResultBinding,
                    reader: ResultReader,
                ): ResultAccessDecision = ResultAccessDecision.DENIED
            }
    }
}

/** One exact version a result was computed from: a pipeline or template of the resolved graph. */
data class ResolvedArtifact(
    val id: String,
    val version: Int,
    val bodyHash: String,
)

/** One datasource of the resolved graph, at the incarnation and generation it has now (V59). */
data class ResolvedDatasource(
    val name: String,
    val incarnationId: String,
    val generation: Long,
)

/** The resolved, transitive inputs of one run. The root pipeline is the first of [pipelines]. */
data class ResultDependencies(
    val pipelines: List<ResolvedArtifact>,
    val templates: List<ResolvedArtifact>,
    val datasources: List<ResolvedDatasource>,
)

/** Resolves a run's whole graph for the reuse decision. */
fun interface ResultDependencyResolver {
    /** The resolved graph, or null when any part is unresolved, not released, or not eligible for reuse (R6). */
    fun resolve(request: ExecuteRequest): ResultDependencies?

    companion object {
        /** Resolves nothing, so nothing is ever reusable: what an executor built without a graph gets. */
        val NONE = ResultDependencyResolver { null }
    }
}

/**
 * Everything the executor needs to consider reuse. The default grants nothing. [fills] is the one way a granted run
 * reaches a shared result (#1289): an executor with a provider and without it does not start.
 */
data class ResultSharing(
    val provider: ResultSharingProvider = ResultSharingProvider.NONE,
    val dependencies: ResultDependencyResolver = ResultDependencyResolver.NONE,
    val fills: ResultFillCoordinator? = null,
    val originAuthorizer: ResultOriginAuthorizer = ResultOriginAuthorizer.ALLOW_ALL,
) {
    companion object {
        val NONE = ResultSharing()
    }
}

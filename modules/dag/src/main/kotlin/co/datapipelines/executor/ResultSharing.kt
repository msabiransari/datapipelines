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

    companion object {
        val NONE: ResultSharingProvider =
            object : ResultSharingProvider {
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

/** A complete fill found in a slot: readable, unexpired and computed under the expected generations. */
data class ReusableFill(
    val reference: ResultReference.Reusable,
    val expiresAt: Instant,
)

/** What a slot's pointer says at one moment: the raw value is the compare side of [ReusableResultIndex.publish]. */
data class SlotSnapshot(
    val pointer: String?,
    val fill: ReusableFill?,
)

/** The outcome of a conditional publication. */
enum class PublishOutcome {
    PUBLISHED,

    /** Another fill became current first. This one stays valid for the execution bound to it, and is never shared. */
    POINTER_MOVED,

    /** The content is not complete, not of the expected generations, or about to expire: nothing was published. */
    NOT_PUBLISHABLE,
}

/** The per-digest pointer to the current fill. Fills themselves are written and read through [ResultStore]. */
interface ReusableResultIndex {
    /** The slot as it stands; [SlotSnapshot.fill] is null for a stale, expiring, incomplete or superseded fill. */
    fun current(
        digest: ResultDigest,
        generations: Map<String, Long>,
    ): SlotSnapshot

    /**
     * Read-only validation that [fill] is complete, matches [generations] and [totalRows], and has enough remaining TTL
     * to be bound and later activated, without reading or writing `:current` (#1288).
     */
    fun stage(
        fill: ResultReference.Reusable,
        generations: Map<String, Long>,
        totalRows: Long,
    ): Boolean = true

    /** Makes [fill] current only if the slot still reads [expected] and the stored content is complete (one script). */
    fun publish(
        fill: ResultReference.Reusable,
        expected: SlotSnapshot,
        generations: Map<String, Long>,
        totalRows: Long,
    ): PublishOutcome

    companion object {
        val NONE: ReusableResultIndex =
            object : ReusableResultIndex {
                override fun current(
                    digest: ResultDigest,
                    generations: Map<String, Long>,
                ) = SlotSnapshot(pointer = null, fill = null)

                override fun stage(
                    fill: ResultReference.Reusable,
                    generations: Map<String, Long>,
                    totalRows: Long,
                ) = false

                override fun publish(
                    fill: ResultReference.Reusable,
                    expected: SlotSnapshot,
                    generations: Map<String, Long>,
                    totalRows: Long,
                ) = PublishOutcome.NOT_PUBLISHABLE
            }
    }
}

/** Everything the executor needs to consider reuse. The default grants nothing, finds nothing and publishes nothing. */
data class ResultSharing(
    val provider: ResultSharingProvider = ResultSharingProvider.NONE,
    val dependencies: ResultDependencyResolver = ResultDependencyResolver.NONE,
    val index: ReusableResultIndex = ReusableResultIndex.NONE,
    val originAuthorizer: ResultOriginAuthorizer = ResultOriginAuthorizer.ALLOW_ALL,
) {
    companion object {
        val NONE = ResultSharing()
    }
}

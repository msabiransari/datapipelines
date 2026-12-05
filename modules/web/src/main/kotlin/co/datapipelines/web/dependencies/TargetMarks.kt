package co.datapipelines.web.dependencies

import co.datapipelines.application.endpoints.EndpointRouteKey
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.Lifecycle
import co.datapipelines.dependencies.Node
import co.datapipelines.dependencies.Resolution
import co.datapipelines.dependencies.VersionInfo
import co.datapipelines.dependencies.wire.TargetState

/**
 * #888 — where a tree read gets its target marks: the seam [DependencyTreeService] holds, as it holds the promoter lens.
 * The production source is `PromotionTargetMarks`; a principal without `promotion.read` is answered [TargetMarks.NONE].
 */
fun interface TargetMarkSource {
    fun marksFor(principal: AuthenticatedPrincipal): TargetMarks

    companion object {
        /** A source that never marks: a deployment wired without promotion, and the default of unit fixtures. */
        val NONE = TargetMarkSource { TargetMarks.NONE }
    }
}

/** One node's mark (record erratum (13)): the word and, for the four versioned words, the target's newest released number. */
data class TargetMark(
    val state: TargetState,
    val version: Int?,
) {
    init {
        require((version != null) == state.versioned) {
            "the word ${state.wire} ${if (state.versioned) "carries" else "carries no"} number"
        }
    }
}

/**
 * What ONE tree read knows about the target, built once and asked once per node — no I/O. [NONE] marks nothing. Otherwise
 * it holds, per promoted family and for datasources, either "nothing can be said" ([FamilyFacts.Unknown]) or the facts the
 * target sent, keyed by what a node IS on every server ([TargetKey]); and, inside a family, the keys about which nothing
 * can be said (a duplicated identity, an invalid release).
 *
 * [markOf] is the ONE function from a snapshot node to its mark: the eligibility rule, the node's key and the comparison.
 */
class TargetMarks private constructor(
    private val facts: Map<FamilyKey, FamilyFacts>?,
) {
    /**
     * The mark of [node], or null when the node cannot carry one (§A's eligibility rule) or this is [NONE]. A family this
     * value holds no facts for is [FamilyFacts.Unknown].
     */
    fun markOf(node: Node): TargetMark? {
        if (facts == null || !eligible(node)) return null
        val family = facts[node.family] ?: FamilyFacts.Unknown
        if (node.family == FamilyKey.DATASOURCE) return datasourceMark(node, family)
        return releaseMark(node, family)
    }

    private fun datasourceMark(
        node: Node,
        family: FamilyFacts,
    ): TargetMark =
        when (family) {
            is FamilyFacts.Names -> if (node.name != null && node.name in family.names) PRESENT else ABSENT
            else -> UNKNOWN
        }

    @Suppress("ReturnCount") // each way a node's comparison cannot be made answers unknown on its own line
    private fun releaseMark(
        node: Node,
        family: FamilyFacts,
    ): TargetMark {
        val rows = family as? FamilyFacts.Rows ?: return UNKNOWN
        val key = keyOf(node) ?: return UNKNOWN
        if (key in rows.unusable) return UNKNOWN
        val row = rows.rows[key] ?: return ABSENT
        val own = (node.versionInfo as? VersionInfo.Artifact)?.number ?: return UNKNOWN
        val state =
            when {
                row.version < own -> TargetState.BEHIND
                row.version > own -> TargetState.AHEAD
                row.hash == node.bodyHash -> TargetState.SAME
                else -> TargetState.DIFFERS
            }
        return TargetMark(state, row.version)
    }

    /** The facts of one family as the target sent them. */
    sealed interface FamilyFacts {
        /** Nothing can be said about any object of this family: every eligible node is `unknown`. */
        data object Unknown : FamilyFacts

        /**
         * A release list the target SENT: [rows] by node key (T and its hash); a key in [unusable] is `unknown`, a key in
         * neither is `absent`.
         */
        data class Rows(
            val rows: Map<TargetKey, Release>,
            val unusable: Set<TargetKey> = emptySet(),
        ) : FamilyFacts

        /** The datasource list the target SENT, every element a name: a listed name is `present`, any other `absent`. */
        data class Names(
            val names: Set<String>,
        ) : FamilyFacts
    }

    /** T (the target's highest stored RELEASED number) and its stored hash. */
    data class Release(
        val version: Int,
        val hash: String,
    )

    /** How a node is matched to the target's row — by what it is on every server, never by a convenient field. */
    sealed interface TargetKey {
        /** A pipeline, parameter set, visualization or dashboard by its id; a template by its name, which IS its identity. */
        data class Id(
            val value: String,
        ) : TargetKey

        /** An API by its stored path and method, compared as the two strings; never a key built from a row. */
        data class Route(
            val method: String,
            val path: String,
        ) : TargetKey
    }

    companion object {
        /** Marks nothing: every node's `target` is null. */
        val NONE = TargetMarks(null)

        /** The six families a release mark applies to (§A); a datasource carries `present`, `absent` or `unknown`. */
        val PROMOTED: Set<FamilyKey> =
            setOf(
                FamilyKey.PIPELINE,
                FamilyKey.TEMPLATE,
                FamilyKey.PARAMETER_SET,
                FamilyKey.VISUALIZATION,
                FamilyKey.DASHBOARD,
                FamilyKey.API_ENDPOINT,
            )

        private val UNKNOWN = TargetMark(TargetState.UNKNOWN, null)
        private val ABSENT = TargetMark(TargetState.ABSENT, null)
        private val PRESENT = TargetMark(TargetState.PRESENT, null)

        /** Facts for each family; a family not named is [FamilyFacts.Unknown]. Built by `targetMarksOf` (and a unit table). */
        fun of(facts: Map<FamilyKey, FamilyFacts>): TargetMarks = TargetMarks(facts.toMap())

        /**
         * §A's ONE eligibility rule: a RESOLVED datasource, or a RESOLVED node of a promoted family whose lifecycle is
         * RELEASED. A draft or discarded version, a node with no lifecycle, a schedule, a missing or unsupported node never
         * carry a mark.
         */
        fun eligible(node: Node): Boolean =
            node.resolution == Resolution.RESOLVED &&
                (node.family == FamilyKey.DATASOURCE || (node.family in PROMOTED && node.lifecycle == Lifecycle.RELEASED))

        /**
         * The node's key (§B's table): the id of a pipeline, parameter set, visualization or dashboard; a template's name; an
         * API's name read back into its method and path (a RESOLVED API node's name is a route key the walk resolved); a
         * datasource's name. Null when the node has none.
         */
        fun keyOf(node: Node): TargetKey? =
            when (node.family) {
                FamilyKey.PIPELINE -> {
                    node.identity?.stableEntityId?.let(TargetKey::Id)
                }

                FamilyKey.PARAMETER_SET, FamilyKey.VISUALIZATION, FamilyKey.DASHBOARD -> {
                    node.identity?.stableEntityId?.let(TargetKey::Id)
                }

                FamilyKey.TEMPLATE -> {
                    node.name?.let(TargetKey::Id)
                }

                FamilyKey.API_ENDPOINT -> {
                    node.name?.let(EndpointRouteKey::parse)?.let { TargetKey.Route(it.method.name, it.path) }
                }

                FamilyKey.DATASOURCE -> {
                    node.name?.let(TargetKey::Id)
                }

                else -> {
                    null
                }
            }
    }
}

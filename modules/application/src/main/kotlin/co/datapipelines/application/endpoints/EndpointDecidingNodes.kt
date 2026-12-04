package co.datapipelines.application.endpoints

import java.util.UUID

/**
 * The deciding nodes of a published pattern (promotion-tree-walk R9; the key count of a route a promotion step created):
 * every node of the binding tree that [EndpointAuthorizer.decidingNode] answers for SOME concrete path the pattern matches.
 *
 * A pattern with a variable matches infinitely many concrete paths; a finite set of them — the REPRESENTATIVES — has every
 * deciding node among its answers:
 * - a CANDIDATE is a bound prefix that does not contradict the pattern: no more segments than the pattern, the pattern's
 *   text at each of its literal positions, any text at a variable position. The root `/` is one when it is bound;
 * - each candidate gives ONE representative: its own segments, then, for every further position, the pattern's literal or —
 *   at a variable — a FRESH text, one that no bound prefix holds in any position. One more representative has a fresh
 *   text at every variable position, and it comes FIRST, so the first representative never depends on the rows;
 * - the deciding nodes are the distinct non-null answers of `decidingNode` over the representatives.
 *
 * Every deciding node is found: a node that decides some concrete path is a candidate, and on its own representative
 * nothing nearer is bound — a fresh text is in no bound prefix, and a nearer node through literal positions only would
 * have decided the original path too. Nothing else is found: each answer IS the authorizer's answer for a path the pattern
 * matches. A pattern without a variable has one representative, the path itself, and at most one node.
 *
 * The premise: the string the authorizer is handed for a call of the route holds the pattern's own text at every literal
 * position (the serve path hands over the decoded, matched path). A bound prefix whose segment is itself spelled
 * `{name}` is compared as TEXT, like any other: at a variable position it is a candidate — a call whose segment carries
 * that text is decided by it — and at a literal position it contradicts the literal.
 *
 * Pure: the rows are passed in, the authorizer is the oracle and the only judge of a node.
 */
object EndpointDecidingNodes {
    /** The deciding nodes, in the order their representatives first found them, and the representatives themselves. */
    data class Answer(
        val nodes: List<String>,
        val representatives: List<String>,
    )

    /** The prefix of every generated fresh text; a counter follows it until no bound prefix holds the text. */
    private const val FRESH_STEM = "fresh-"

    /**
     * The deciding nodes of [pattern] among [bindings] of [workspaceId]. Rows of another workspace are passed to the
     * authorizer as they are, which skips them ([EndpointAuthorizer.decidingNode]).
     */
    fun of(
        pattern: EndpointPath.Parsed,
        workspaceId: UUID,
        bindings: Collection<EndpointKeyBinding>,
        authorizer: EndpointAuthorizer = EndpointAuthorizer(),
    ): Answer {
        val prefixes =
            bindings
                .asSequence()
                .filter { it.workspaceId == workspaceId }
                .map { it.pathPrefix }
                .toSortedSet()
        val fresh = freshText(prefixes)
        val candidates = prefixes.map(::segmentsOf).filter { fits(it, pattern.segments) }
        val representatives =
            (listOf(representative(emptyList(), pattern.segments, fresh)) + candidates.map { representative(it, pattern.segments, fresh) })
                .distinct()
        val nodes = representatives.mapNotNull { authorizer.decidingNode(it, workspaceId, bindings) }.distinct()
        return Answer(nodes, representatives)
    }

    private fun segmentsOf(prefix: String): List<String> = prefix.trim('/').takeIf { it.isNotEmpty() }?.split('/') ?: emptyList()

    /** No more segments than the pattern; the literal's own text at each literal position; any text at a variable. */
    private fun fits(
        prefix: List<String>,
        pattern: List<EndpointPath.Segment>,
    ): Boolean =
        prefix.size <= pattern.size &&
            prefix.indices.all { index ->
                when (val segment = pattern[index]) {
                    is EndpointPath.Segment.Literal -> segment.value == prefix[index]
                    is EndpointPath.Segment.Variable -> true
                }
            }

    private fun representative(
        prefix: List<String>,
        pattern: List<EndpointPath.Segment>,
        fresh: String,
    ): String {
        val rest =
            pattern.drop(prefix.size).map { segment ->
                when (segment) {
                    is EndpointPath.Segment.Literal -> segment.value
                    is EndpointPath.Segment.Variable -> fresh
                }
            }
        return "/" + (prefix + rest).joinToString("/")
    }

    /** A legal literal segment no bound prefix holds in any position. */
    private fun freshText(prefixes: Collection<String>): String {
        val held = prefixes.flatMap(::segmentsOf).toSet()
        return generateSequence(0) { it + 1 }.map { "$FRESH_STEM$it" }.first { it !in held }
    }
}

package co.datapipelines.application.lake

import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import com.fasterxml.jackson.databind.JsonNode

/**
 * The receiver's promotion-time lake check (#778, slice D-E; dp-lake design record §7 (1), versioning §10.5): after a
 * batch's pipelines and parameter sets LANDED — inside the batch's one transaction, so the import-time scan
 * ([LakeReferenceScanService], through the release seam) has just indexed each of them against THIS deployment's
 * registry — every reference of every landed version is judged; one this deployment cannot serve refuses the WHOLE
 * batch with `pipeline.promotion.lake_table_unavailable` (409), reported once, and the transaction rolls back: the
 * receiver is left byte-unchanged.
 *
 * Two kinds of position cannot be served (#791, the owner's ruling option C, 2026-11-12, slice §7 erratum): a RESOLVED
 * reference whose table [LakeTableAvailability] does not answer available (state `absent`), and an UNRESOLVED BARE
 * name — written with neither catalog nor schema — that this deployment's registry for its datasource cannot resolve
 * because it holds no namespace or several (state [STATE_UNRESOLVED]). What it cannot see it still admits: an unresolved
 * name that WRITES a catalog and a schema (a datasource whose default catalog is not derivable, #790: recorded
 * unresolved "with no error"), a PARTIAL version's unrendered branches and an UNSCANNABLE site write no row the check
 * can judge, and the runtime gate (`datasource.lake.table_unavailable`) stays the defence for them.
 *
 * After the refusal has passed, [compareResolutions] reports — never refuses — the positions both sides resolved to
 * different tables (#791 §B). It starts from the receiver's own index rows of the versions THIS push landed in the
 * workspace the push names; the sender's list is a lookup table read for equality only, never stored, never logged,
 * never part of SQL. A sender row for another workspace's content, or for a version this push did not land, matches
 * nothing and discloses nothing.
 *
 * A release the step only STAGED is judged the same way (#1291 R3-D3) from [Landed.references], the same scanner's
 * in-memory answer over the promotion overlay: it has no index row, and it gets none here.
 *
 * The refusal and the warnings name only what the promoter already sees: their own content's names, versions and node
 * or selector ids, the datasource NAME and table names — never SQL text, never a parser message. `target` is not set
 * here — the sender's relay supplies it (`PromotionTargetClient` overlays the receiver's details on its own `target`).
 */
class LakePromotionCheck(
    private val index: LakeReferenceIndexRepository,
    private val availability: LakeTableAvailability,
    private val maxReported: Int = DEFAULT_MAX_REPORTED,
) {
    /**
     * One version the batch added, with its display name. [references] are the rows of an in-memory scan for a release the
     * index holds nothing for (#1291 R3-D3: a STAGED one); null reads the index, which the import just wrote.
     */
    data class Landed(
        val version: ScannedVersion,
        val name: String,
        val references: List<LakeTableReference>? = null,
    )

    private fun referencesOf(entry: Landed): List<LakeTableReference> = entry.references ?: index.references(entry.version)

    /**
     * One position the SENDER resolved — a row of the request's `lake_references`, as plain values. [resolved] is built
     * only after the receiver's structural check has refused an empty namespace, so it is always a valid identity.
     */
    data class SenderResolution(
        val family: String,
        val name: String,
        val version: Int,
        val nodeId: String?,
        val selector: String?,
        val datasource: String,
        val writtenCatalog: String?,
        val writtenSchema: String?,
        val writtenTable: String,
        val resolved: LakeTableIdentity,
    )

    /** One position both sides resolved to different tables: the receiver's row, the sender's identity, the receiver's. */
    data class ResolutionWarning(
        val family: String,
        val name: String,
        val version: Int,
        val nodeId: String?,
        val selector: String?,
        val datasource: String,
        val writtenCatalog: String?,
        val writtenSchema: String?,
        val writtenTable: String,
        val sender: LakeTableIdentity,
        val target: LakeTableIdentity,
    )

    /**
     * [positions] counts distinct resolved receiver positions and [matchedPositions] counts those covered by the sender.
     * [total] counts all differences and [rows] holds the first `maxReported`, in landed-version order, then `ordinal`.
     */
    data class ResolutionComparison(
        val positions: Int,
        val matchedPositions: Int,
        val total: Int,
        val rows: List<ResolutionWarning>,
    ) {
        val fullyCompared: Boolean get() = positions > 0 && matchedPositions == positions
    }

    /** Throws the catalogued refusal when any [landed] version reads a lake table name this deployment cannot serve. */
    fun refuseUnavailable(
        landed: List<Landed>,
        routes: PromotionRoutes,
    ) {
        val unavailable =
            landed.flatMap { entry ->
                val seen = HashSet<Pair<String, Any>>()
                val kept = HashMap<Pair<String, String>, MutableList<LakeTableIdentity>>()
                // One pass in the index's order, so absent and unresolved rows share that one order.
                referencesOf(entry).mapNotNull { reference ->
                    val resolved = reference.resolved
                    // #1163's duplicate rule comes first, as before: a later row of an identity already kept is not asked.
                    if (resolved != null && !firstOfItsTable(kept, reference, resolved)) return@mapNotNull null
                    // #792: the decision is the one the lake question makes too (lakePositionVerdict).
                    val verdict =
                        lakePositionVerdict(resolved, reference.writtenCatalog, reference.writtenSchema) {
                            availability.stateOf(reference.datasourceName, it)
                        }
                    when {
                        !verdict.refused -> {
                            null
                        }

                        resolved != null -> {
                            row(entry, reference, resolved.dotted, verdict.wire, routes)
                        }

                        else -> {
                            val key =
                                reference.site to Triple(reference.datasourceName, STATE_UNRESOLVED, reference.writtenTable.lowercase())
                            if (seen.add(key)) row(entry, reference, reference.writtenTable, verdict.wire, routes) else null
                        }
                    }
                }
            }
        if (unavailable.isEmpty()) return
        val tables = unavailable.map { it["table"] }.distinct()
        throw DatapipelinesException(
            PipelineErrorCodes.Versioning.PROMOTION_LAKE_TABLE_UNAVAILABLE,
            "The batch reads ${tables.size} lake table name(s) this deployment cannot serve " +
                "(${tables.take(MAX_NAMED_IN_MESSAGE).joinToString(", ")}${if (tables.size > MAX_NAMED_IN_MESSAGE) ", …" else ""}). " +
                "State absent: the table is not registered here; register it. " +
                "State unresolved: the name is written without a namespace and this deployment's registry for that " +
                "datasource does not hold exactly one; register the table if that registry is empty, otherwise release a " +
                "version that writes the namespace. Nothing was applied.",
            mapOf(
                "unavailable" to unavailable.take(maxReported),
                "unavailable_truncated" to (unavailable.size > maxReported),
            ),
        )
    }

    /**
     * #791 §B — the positions of the [landed] versions that the sender resolved to a different table than this
     * deployment did. Built FROM THE RECEIVER'S ROWS: each landed version's resolved references, distinct by position
     * key (family, name, version, site, datasource, the written catalog, schema and table — strings exact, `null`
     * equal to `null`), the first by `ordinal` winning. A key is a warning when [sender] holds at least one row with
     * that key and none of its identities is [LakeTableIdentity.sameAs] the receiver's; the warning carries the FIRST
     * sender identity for the key, in request order. A sender row whose key matches no receiver row has no effect, and
     * so has one of a family this receiver does not scan or with both or neither site member (a later sender may add
     * either). Call it only after [refuseUnavailable] has passed: local unavailability wins.
     */
    fun compareResolutions(
        landed: List<Landed>,
        sender: List<SenderResolution>,
    ): ResolutionComparison {
        val senderByKey = LinkedHashMap<PositionKey, MutableList<LakeTableIdentity>>()
        sender
            .filter { it.family in COMPARED_FAMILIES && (it.nodeId == null) != (it.selector == null) }
            .forEach { row ->
                val key =
                    PositionKey(
                        row.family,
                        row.name,
                        row.version,
                        row.nodeId,
                        row.selector,
                        row.datasource,
                        row.writtenCatalog,
                        row.writtenSchema,
                        row.writtenTable,
                    )
                senderByKey.getOrPut(key) { ArrayList() } += row.resolved
            }
        val positions = HashSet<PositionKey>()
        var matchedPositions = 0
        val warnings =
            landed.flatMap { entry ->
                referencesOf(entry)
                    .sortedBy { it.ordinal }
                    .mapNotNull { reference -> reference.resolved?.let { reference to it } }
                    .mapNotNull { (reference, target) ->
                        val key = keyOf(entry, reference)
                        if (!positions.add(key)) return@mapNotNull null
                        val senders = senderByKey[key] ?: return@mapNotNull null
                        matchedPositions++
                        if (senders.any { it.sameAs(target) }) {
                            null
                        } else {
                            ResolutionWarning(
                                family = entry.version.family.wire,
                                name = entry.name,
                                version = entry.version.version,
                                nodeId = reference.nodeId,
                                selector = reference.selector,
                                datasource = reference.datasourceName,
                                writtenCatalog = reference.writtenCatalog,
                                writtenSchema = reference.writtenSchema,
                                writtenTable = reference.writtenTable,
                                sender = senders.first(),
                                target = target,
                            )
                        }
                    }
            }
        return ResolutionComparison(
            positions = positions.size,
            matchedPositions = matchedPositions,
            total = warnings.size,
            rows = warnings.take(maxReported),
        )
    }

    /** The position key of §B: the members two deployments name a position by, compared exactly. */
    private data class PositionKey(
        val family: String,
        val name: String,
        val version: Int,
        val nodeId: String?,
        val selector: String?,
        val datasource: String,
        val writtenCatalog: String?,
        val writtenSchema: String?,
        val writtenTable: String,
    )

    private fun keyOf(
        entry: Landed,
        reference: LakeTableReference,
    ) = PositionKey(
        entry.version.family.wire,
        entry.name,
        entry.version.version,
        reference.nodeId,
        reference.selector,
        reference.datasourceName,
        reference.writtenCatalog,
        reference.writtenSchema,
        reference.writtenTable,
    )

    /**
     * Whether [resolved] is the first of its table among one landed version's resolved rows (#1163): false when an earlier
     * kept row of the same site and datasource holds an identity that [LakeTableIdentity.sameAs] answers true for;
     * otherwise the identity joins [kept] and the answer is true.
     */
    private fun firstOfItsTable(
        kept: MutableMap<Pair<String, String>, MutableList<LakeTableIdentity>>,
        reference: LakeTableReference,
        resolved: LakeTableIdentity,
    ): Boolean {
        val group = kept.getOrPut(reference.site to reference.datasourceName) { ArrayList() }
        if (group.any { it.sameAs(resolved) }) return false
        group += resolved
        return true
    }

    private fun row(
        entry: Landed,
        reference: LakeTableReference,
        table: String,
        state: String,
        routes: PromotionRoutes,
    ): Map<String, Any?> =
        buildMap {
            put("family", entry.version.family.wire)
            put("name", entry.name)
            put("version", entry.version.version)
            reference.nodeId?.let { put("node_id", it) }
            reference.selector?.let { put("selector", it) }
            put("datasource", reference.datasourceName)
            put("table", table)
            put("state", state)
            put("via", routes.pathsTo(entry.version.family.wire, entry.name, entry.version.version))
        }

    companion object {
        /** `details.unavailable` is bounded; `unavailable_truncated` says when it was cut. */
        const val DEFAULT_MAX_REPORTED = 50

        /**
         * #791 — the `state` of a bare name this deployment's registry cannot resolve (none or several namespaces). The
         * check's own word: [LakeTableAvailability] is asked about resolved tables only and never answers it.
         */
        const val STATE_UNRESOLVED = "unresolved"
        private const val MAX_NAMED_IN_MESSAGE = 5

        /** The families the index scans, by wire word; a sender row of another family is a position this receiver does not know. */
        private val COMPARED_FAMILIES = SCANNED_FAMILIES.map { it.wire }.toSet()
    }
}

/**
 * Who in a promotion batch pins whom — the `via` of a refusal (slice D-E: "the paths name the dashboard → pipeline
 * chain the way the blockers shape does"). Built from the batch's own JSON: every member (a pipeline, a parameter set,
 * a visualization, a dashboard) is identified by its top-level `name` and `version`, and every object field named
 * `pipeline`, `parameter_set` or `visualization` inside it that carries a string `name` and an integral `version` is a
 * pin (a parent pipeline's PIPELINE node, a dashboard's source or layout, a visualization's source). Templates are not
 * members: a template is never the thing that reads a table.
 */
class PromotionRoutes private constructor(
    private val incoming: Map<Ref, List<Ref>>,
) {
    /** A batch member's identity, spelled `family:name@version` in a path. */
    private data class Ref(
        val family: String,
        val name: String,
        val version: Int,
    ) {
        override fun toString() = "$family:$name@$version"
    }

    /**
     * The chains of batch members that pin the member ([family], [name], [version]), each outermost-first and joined
     * with ` > `, ending at its immediate pinner; at most [MAX_PATHS]. Empty when nothing in the batch pins it (it is
     * a root the promoter selected).
     */
    fun pathsTo(
        family: String,
        name: String,
        version: Int,
    ): List<String> {
        val paths = ArrayList<String>()

        fun climb(
            at: Ref,
            below: List<Ref>,
        ) {
            if (paths.size >= MAX_PATHS) return
            val parents = incoming[at].orEmpty().filter { it !in below && it != at }
            if (parents.isEmpty()) {
                if (below.isNotEmpty()) paths += below.joinToString(" > ")
                return
            }
            parents.forEach { parent -> climb(parent, listOf(parent) + below) }
        }
        climb(Ref(family, name, version), emptyList())
        return paths
    }

    companion object {
        /** A refusal row names at most this many routes (the blockers' `MAX_PATHS_PER_NODE`). */
        const val MAX_PATHS = 8

        private val PIN_FIELDS = setOf("pipeline", "parameter_set", "visualization")

        /** The routes of a batch, from its member lists keyed by family wire word. */
        fun of(members: Map<String, List<JsonNode>>): PromotionRoutes {
            val incoming = HashMap<Ref, MutableList<Ref>>()
            members.forEach { (family, entries) ->
                entries.forEach { entry ->
                    val self = refOf(family, entry) ?: return@forEach
                    pinsOf(entry)
                        .filter { it != self }
                        .distinct()
                        .forEach { pinned -> incoming.getOrPut(pinned) { ArrayList() }.add(self) }
                }
            }
            return PromotionRoutes(incoming)
        }

        private fun refOf(
            family: String,
            node: JsonNode,
        ): Ref? {
            val name = node.path("name").takeIf { it.isTextual }?.asText() ?: return null
            val version = node.path("version").takeIf { it.isIntegralNumber }?.asInt() ?: return null
            return Ref(family, name, version)
        }

        private fun pinsOf(root: JsonNode): List<Ref> {
            val pins = ArrayList<Ref>()

            fun walk(node: JsonNode) {
                when {
                    node.isArray -> {
                        node.forEach(::walk)
                    }

                    node.isObject -> {
                        node.properties().forEach { (field, child) ->
                            if (field in PIN_FIELDS && child.isObject) refOf(field, child)?.let(pins::add)
                            walk(child)
                        }
                    }
                }
            }
            walk(root)
            return pins
        }
    }
}

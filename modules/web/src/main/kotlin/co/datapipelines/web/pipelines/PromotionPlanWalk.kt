package co.datapipelines.web.pipelines

import co.datapipelines.application.endpoints.ApiRoute
import co.datapipelines.dependencies.DeadlineExceeded
import co.datapipelines.dependencies.DiagnosticKind
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.GraphSnapshot
import co.datapipelines.dependencies.Lifecycle
import co.datapipelines.dependencies.Node
import co.datapipelines.dependencies.Resolution
import co.datapipelines.dependencies.Selector
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.release.ReleaseRefusal
import co.datapipelines.pipeline.release.StoredReleaseRow
import co.datapipelines.web.pipelines.PromotionPlanDeadline.Phase

/**
 * One press's planning (R2, R4.3, R4.4, R4a; #523 §B): from the ticked rows down every planned release's tree, then
 * every offender gathered. Package-private machinery of [PromotionPlanner]; it holds the press's mutable state.
 *
 * #523 r10 (R11): every in-memory pass counts its work on the press's [clock] — release admission, snapshot processing
 * and the planned releases handed to R3 as [Phase.WALK], the offenders as [Phase.OFFENDERS], R3's check as its own two
 * phases — so an expired deadline ends a pass in progress with the standalone refusal, never a partial offender list.
 */
internal class PromotionPlanWalk(
    private val input: PromotionPlanner.Input,
    private val maxPlanVersions: Int,
    private val clock: PromotionPlanDeadline,
) {
    private data class ObjRef(
        val family: FamilyKey,
        val id: String,
    )

    private data class RelRef(
        val obj: ObjRef,
        val version: Int,
    )

    /** One object the plan touches: its name on the source, its RELEASED versions, how far it must travel. */
    private class ObjState(
        val ref: ObjRef,
        val name: String,
        val releases: List<SourceRelease>,
        /** An API root's typed route (its row's); null for the five families. */
        val route: ApiRoute? = null,
    ) {
        var bound: Int = 0
        val planned = sortedSetOf<Int>()
        val key: PromotionObjectKey get() = PromotionObjectKey(ref.family, name, ref.id, route)
    }

    /** What a planned release's walk found: its pins and the datasource names it uses directly. */
    private class RelState(
        val release: SourceRelease,
        val pins: List<PlannedPin>,
        val datasources: List<String>,
    )

    private val objects = LinkedHashMap<ObjRef, ObjState>()
    private val walked = LinkedHashMap<RelRef, RelState>()
    private val queue = ArrayDeque<RelRef>()
    private val found = ArrayList<PromotionOffender>()
    private var count = 0

    /** Plans every ticked row, then every release its trees reach (R2); stops at R11's first limit. */
    fun plan(roots: List<PromotionRow>) {
        clock
            .whole {
                roots.sortedWith(
                    clock.ticking(
                        Phase.WALK,
                        compareBy(PromotionObjectKey.ORDER) { PromotionObjectKey(it.family, it.name, it.id, it.route) },
                    ),
                )
            }.forEach {
                clock.tick(Phase.WALK)
                require(ObjRef(it.family, it.id), it.name, Int.MAX_VALUE, it.route)
            }
        while (queue.isNotEmpty()) walk(queue.removeFirst())
    }

    /** R2: the object's RELEASED numbers above T, up to [upTo]. Discarded numbers do not travel; no hole is repaired. */
    private fun require(
        ref: ObjRef,
        name: String,
        upTo: Int,
        route: ApiRoute? = null,
    ) {
        val state =
            objects.getOrPut(ref) {
                ObjState(
                    ref,
                    sourceName(ref) ?: name,
                    read { input.source.releases(ref.family, ref.id, input.deadline, clock.progress(Phase.SOURCE_RELEASES)) },
                    route,
                )
            }
        if (upTo <= state.bound) return
        state.bound = upTo
        val target = PromotionPlanner.targetVersion(input.inventory, ref.family, ref.id, clock, Phase.WALK, state.route)
        state.releases
            .filter {
                clock.tick(Phase.WALK)
                it.version > target && it.version <= upTo && it.version !in state.planned
            }.forEach { release ->
                clock.tick(Phase.WALK)
                state.planned += release.version
                count++
                if (count > maxPlanVersions) {
                    throw PromotionRefusals.planLimitExceeded(PromotionRefusals.LIMIT_VERSIONS, maxPlanVersions)
                }
                queue.addLast(RelRef(ref, release.version))
            }
    }

    /** R1: the tree of one planned release, read through the builder; its pins, datasources and ranks 1 to 5. */
    private fun walk(rel: RelRef) {
        val state = objects.getValue(rel.obj)
        val release =
            state.releases.first {
                clock.tick(Phase.WALK)
                it.version == rel.version
            }
        val snapshot = read { input.source.snapshot(rel.obj.family, state.name, rel.version, input.deadline) }
        val reach = Reach(state.key, rel.version, release.name)
        val nodeOf = nodeIndex(snapshot)
        val root = nodeOf(snapshot.roots.single())
        if (root.resolution != Resolution.RESOLVED) {
            add(PromotionOffender.unresolved(CATEGORY_MISSING, root, reach))
            walked[rel] = RelState(release, emptyList(), emptyList())
            return
        }
        scan(snapshot, root, reach, nodeOf)
        // The root's direct nodes, each once, in the order of the snapshot's edges.
        val reached = HashSet<String>()
        val direct = ArrayList<Node>()
        snapshot.edges.forEach {
            clock.tick(Phase.WALK)
            if (it.fromNodeId == root.nodeId && reached.add(it.toNodeId)) direct += nodeOf(it.toNodeId)
        }
        val named = LinkedHashSet<String>()
        val pinned = ArrayList<PlannedPin>()
        direct.forEach {
            clock.tick(Phase.WALK)
            if (it.family == FamilyKey.DATASOURCE) named += it.requestedAddress.lookupKey
            if (it.family in PromotionFamilies.RANKED && it.resolution == Resolution.RESOLVED) pinned += pinOf(it)
        }
        val pins =
            clock.whole {
                pinned.sortedWith(
                    clock.ticking(
                        Phase.WALK,
                        compareBy<PlannedPin> { it.family.wire }.thenComparing({ it.key }, PromotionFamilies.BYTES).thenBy { it.version },
                    ),
                )
            }
        walked[rel] = RelState(release, pins, clock.whole { named.toList() })
        direct
            .filter {
                clock.tick(Phase.WALK)
                it.family in PromotionFamilies.RANKED && it.resolution == Resolution.RESOLVED && it.lifecycle == Lifecycle.RELEASED
            }.forEach { node ->
                clock.tick(Phase.WALK)
                val pin = pinOf(node)
                require(ObjRef(pin.family, pin.id), node.name ?: pin.key, pin.version)
            }
    }

    /**
     * #523 r11 — the snapshot's nodes by id, built here with one unit of [Phase.WALK] per node, and the one lookup this
     * walk uses for the root, its direct nodes and a cycle's trail. [GraphSnapshot.node] would index every node in one
     * uncounted pass on its first call.
     */
    private fun nodeIndex(snapshot: GraphSnapshot): (String) -> Node {
        val byId = clock.whole { HashMap<String, Node>((snapshot.nodes.size / LOAD_FACTOR).toInt() + 1) }
        snapshot.nodes.forEach {
            clock.tick(Phase.WALK)
            byId[it.nodeId] = it
        }
        return byId::getValue
    }

    /** Ranks 1 to 5 of one snapshot: every node not RELEASED, unresolved or unsupported; the builder's LIMIT and CYCLE. */
    private fun scan(
        snapshot: GraphSnapshot,
        root: Node,
        reach: Reach,
        nodeOf: (String) -> Node,
    ) {
        snapshot.nodes
            .filter {
                clock.tick(Phase.WALK)
                it.family != FamilyKey.DATASOURCE
            }.forEach { node ->
                clock.tick(Phase.WALK)
                when {
                    node.resolution == Resolution.MISSING -> {
                        add(PromotionOffender.unresolved(CATEGORY_MISSING, node, reach))
                    }

                    node.resolution == Resolution.UNSUPPORTED -> {
                        add(PromotionOffender.unresolved(CATEGORY_UNSUPPORTED, node, reach))
                    }

                    node.lifecycle != null && node.lifecycle != Lifecycle.RELEASED -> {
                        add(PromotionOffender.notReleased(node, idOf(node), reach))
                    }
                }
            }
        snapshot.diagnostics.forEach { diagnostic ->
            clock.tick(Phase.WALK)
            when (diagnostic.kind) {
                DiagnosticKind.LIMIT -> add(PromotionOffender.incomplete(diagnostic, root, idOf(root), reach))
                DiagnosticKind.CYCLE -> add(PromotionOffender.cycle(diagnostic, nodeOf, root, idOf(root), reach, clock))
                else -> Unit
            }
        }
    }

    /**
     * Every offender planning found, de-duplicated and ordered (R4.4); empty when the plan stands. #523 r9 (R11): the
     * press's deadline is read between the gathering phases; #523 r10: and inside each of them, R3's graph check
     * included, so a computation that runs past it ends where it stands.
     */
    fun offenders(): List<PromotionOffender> {
        val planned = planned()
        clock.check()
        PromotionOrder.unorderable(planned, clock)?.let { add(PromotionOffender.unorderable(it, clock)) }
        clock.check()
        missingDatasources()
        contentDiffers()
        clock.check()
        namesHeld(planned)
        pinNames()
        clock.check()
        return PromotionOffender.ordered(found, clock)
    }

    /** The planned objects with their planned releases and pins, the input of R3. */
    fun planned(): List<PromotionOrder.PlannedObjectReleases> =
        objects.values
            .filter {
                clock.tick(Phase.WALK)
                it.planned.isNotEmpty()
            }.map { state ->
                PromotionOrder.PlannedObjectReleases(
                    family = state.ref.family,
                    id = state.ref.id,
                    name = state.name,
                    route = state.route,
                    releases =
                        state.planned.map { version ->
                            clock.tick(Phase.WALK)
                            val rel = walked.getValue(RelRef(state.ref, version))
                            PlannedRelease(state.ref.id, version, rel.release.bodyHash, rel.release.name, rel.pins)
                        },
                )
            }

    /** Rank 7: one offender per datasource name the target does not report (§10.5). */
    private fun missingDatasources() {
        val known = HashSet<String>()
        input.inventory.datasources.forEach {
            clock.tick(Phase.OFFENDERS)
            known += it
        }
        walked.forEach { (rel, state) ->
            clock.tick(Phase.OFFENDERS)
            state.datasources.forEach { name ->
                clock.tick(Phase.OFFENDERS)
                if (name !in known) add(PromotionOffender.missingDatasource(name, reachOf(rel)))
            }
        }
    }

    /** Rank 8: T(X) stored with another hash than the source's release of that number, when the source holds it as a release. */
    private fun contentDiffers() {
        objects.values.forEach { state ->
            clock.tick(Phase.OFFENDERS)
            if (state.planned.isEmpty()) return@forEach
            val row = targetRow(state) ?: return@forEach
            val source =
                state.releases.firstOrNull {
                    clock.tick(Phase.OFFENDERS)
                    it.version == row.newestVersion
                } ?: return@forEach
            if (source.bodyHash != row.newestHash) add(PromotionOffender.contentDiffers(state.key, row.newestVersion))
        }
    }

    /**
     * Rank 9: a step would put a name ON SHOW that the target holds for another identity (R4.4). Never an API: its path
     * is its identity.
     */
    private fun namesHeld(planned: List<PromotionOrder.PlannedObjectReleases>) {
        planned.forEach { obj ->
            clock.tick(Phase.OFFENDERS)
            if (obj.family == FamilyKey.API_ENDPOINT) return@forEach
            val row = targetRow(ObjRef(obj.family, obj.id))
            if (row != null && row.pointer != StoredReleaseRow.POINTER_NONE) return@forEach
            val highest = obj.releases.last()
            val holder =
                PromotionStoredReleases.targetRows(input.inventory, obj.family).orEmpty().firstOrNull {
                    clock.tick(Phase.OFFENDERS)
                    it.name == highest.name &&
                        it.id != obj.id
                }
                    ?: return@forEach
            add(PromotionOffender.nameHeld(obj.key, highest.version, highest.name, holder.id))
        }
    }

    /** Rank 10 (R4a): a pin to a pipeline by a name the target will not know it by after this plan. */
    private fun pinNames() {
        walked.forEach { (rel, state) ->
            clock.tick(Phase.OFFENDERS)
            state.pins.forEach { pin ->
                clock.tick(Phase.OFFENDERS)
                if (pin.family == FamilyKey.PIPELINE) pinName(rel, pin)
            }
        }
    }

    /** Rank 10 for ONE pin of [rel] to a pipeline. */
    private fun pinName(
        rel: RelRef,
        pin: PlannedPin,
    ) {
        val pinned = ObjRef(FamilyKey.PIPELINE, pin.id)
        val pinnedState = objects[pinned]
        val travels = pinnedState?.planned?.lastOrNull()
        val row = targetRow(pinned)
        if (row != null && (row.pointer != StoredReleaseRow.POINTER_NONE || travels == null)) {
            if (row.name != pin.key) add(PromotionOffender.establishedName(reachOf(rel), pin, row.name))
            return
        }
        if (pinnedState == null || travels == null) return
        val predicted =
            pinnedState.releases
                .first {
                    clock.tick(Phase.OFFENDERS)
                    it.version == travels
                }.name
        if (predicted == pin.key) return
        val listed =
            input.rows[FamilyKey.PIPELINE].orEmpty().any {
                clock.tick(Phase.OFFENDERS)
                it.id == pin.id
            }
        val canTick = listed && pinnedState.releases.lastOrNull()?.name == pin.key
        add(PromotionOffender.notYetNamed(reachOf(rel), pin, travels, predicted, canTick))
    }

    private fun reachOf(rel: RelRef): Reach {
        val state = objects.getValue(rel.obj)
        return Reach(state.key, rel.version, walked.getValue(rel).release.name)
    }

    private fun targetRow(ref: ObjRef): PromotionWire.StoredRelease? =
        PromotionStoredReleases.targetRows(input.inventory, ref.family).orEmpty().firstOrNull {
            clock.tick(Phase.OFFENDERS)
            it.id == ref.id
        }

    /** Rank 8's target row of [state]: T and its hash; an API's matched by its path and method (R10). */
    private fun targetRow(state: ObjState): TargetT? {
        if (state.ref.family == FamilyKey.API_ENDPOINT) {
            val route = requireNotNull(state.route) { "an API root holds its route" }
            return PromotionPlanner
                .targetEndpoint(input.inventory, route, clock, Phase.OFFENDERS)
                ?.let { TargetT(it.newestVersion, it.newestHash) }
        }
        return targetRow(state.ref)?.let { TargetT(it.newestVersion, it.newestHash) }
    }

    /** T and its stored hash, of any family. */
    private data class TargetT(
        val newestVersion: Int,
        val newestHash: String,
    )

    private fun sourceName(ref: ObjRef): String? =
        input.projection[ref.family]
            .orEmpty()
            .firstOrNull {
                clock.tick(Phase.WALK)
                it.id == ref.id
            }?.name

    private fun add(offender: PromotionOffender) {
        found += offender
    }

    /** One source read under R11's deadline: the clock is read before it starts AND after it returns. */
    private fun <T> read(block: () -> T): T {
        clock.check()
        val result =
            try {
                block()
            } catch (expired: DeadlineExceeded) {
                throw clock.refusal(expired)
            }
        clock.check()
        return result
    }

    companion object {
        private const val LOAD_FACTOR = 0.75f

        const val CATEGORY_NOT_RELEASED = "not_released"
        const val CATEGORY_MISSING = "missing"
        const val CATEGORY_UNSUPPORTED = "unsupported"

        /** §B's pin rule: the pinned node's requested key, number and hash; a template's id is its NAME. */
        fun pinOf(node: Node): PlannedPin =
            PlannedPin(
                family = node.family,
                key = node.requestedAddress.lookupKey,
                version =
                    requireNotNull((node.requestedSelector as? Selector.ExactVersion)?.number ?: node.versionInfo?.number) {
                        "a pin is an exact version"
                    },
                id = idOf(node),
                bodyHash = requireNotNull(node.bodyHash) { "a resolved release node carries its hash" },
            )

        /**
         * The PROMOTION identity of a resolved node: a template's name (its id); an API's route key (its pin key: no
         * server's internal id of an API leaves that server); every other family's entity id.
         */
        fun idOf(node: Node): String =
            when (node.family) {
                FamilyKey.TEMPLATE -> requireNotNull(node.name) { "a resolved template node carries its name" }
                FamilyKey.API_ENDPOINT -> node.requestedAddress.lookupKey
                else -> requireNotNull(node.identity) { "a resolved node carries its identity" }.stableEntityId
            }
    }
}

/** The planned release that REACHED a finding: its object key, number and the name that release bears. */
internal data class Reach(
    val key: PromotionObjectKey,
    val version: Int,
    val releaseName: String,
) : Comparable<Reach> {
    override fun compareTo(other: Reach): Int =
        compareBy<Reach, PromotionObjectKey>(PromotionObjectKey.ORDER) { it.key }.thenBy { it.version }.compare(this, other)
}

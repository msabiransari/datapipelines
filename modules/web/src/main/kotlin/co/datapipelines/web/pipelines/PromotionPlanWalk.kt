package co.datapipelines.web.pipelines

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

/**
 * One press's planning (R2, R4.3, R4.4, R4a; #523 §B): from the ticked rows down every planned release's tree, then
 * every offender gathered. Package-private machinery of [PromotionPlanner]; it holds the press's mutable state.
 */
internal class PromotionPlanWalk(
    private val input: PromotionPlanner.Input,
    private val maxPlanVersions: Int,
    private val planDeadlineSeconds: Int,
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
    ) {
        var bound: Int = 0
        val planned = sortedSetOf<Int>()
        val key: PromotionObjectKey get() = PromotionObjectKey(ref.family, name, ref.id)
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
        roots
            .sortedWith(compareBy(PromotionObjectKey.ORDER) { PromotionObjectKey(it.family, it.name, it.id) })
            .forEach { require(ObjRef(it.family, it.id), it.name, Int.MAX_VALUE) }
        while (queue.isNotEmpty()) walk(queue.removeFirst())
    }

    /** R2: the object's RELEASED numbers above T, up to [upTo]. Discarded numbers do not travel; no hole is repaired. */
    private fun require(
        ref: ObjRef,
        name: String,
        upTo: Int,
    ) {
        val state =
            objects.getOrPut(ref) {
                ObjState(ref, sourceName(ref) ?: name, read { input.source.releases(ref.family, ref.id, input.deadline) })
            }
        if (upTo <= state.bound) return
        state.bound = upTo
        val target = PromotionPlanner.targetVersion(input.inventory, ref.family, ref.id)
        state.releases
            .filter { it.version > target && it.version <= upTo && it.version !in state.planned }
            .forEach { release ->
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
        val release = state.releases.first { it.version == rel.version }
        val snapshot = read { input.source.snapshot(rel.obj.family, state.name, rel.version, input.deadline) }
        val reach = Reach(state.key, rel.version, release.name)
        val root = snapshot.node(snapshot.roots.single())
        if (root.resolution != Resolution.RESOLVED) {
            add(PromotionOffender.unresolved(CATEGORY_MISSING, root, reach))
            walked[rel] = RelState(release, emptyList(), emptyList())
            return
        }
        scan(snapshot, root, reach)
        val direct =
            snapshot.edges
                .filter { it.fromNodeId == root.nodeId }
                .map { it.toNodeId }
                .distinct()
                .map(snapshot::node)
        val datasources = direct.filter { it.family == FamilyKey.DATASOURCE }.map { it.requestedAddress.lookupKey }.distinct()
        val pins =
            direct
                .filter { it.family in PromotionFamilies.RANKED && it.resolution == Resolution.RESOLVED }
                .map(::pinOf)
                .sortedWith(
                    compareBy<PlannedPin> { it.family.wire }.thenComparing({ it.key }, PromotionFamilies.BYTES).thenBy { it.version },
                )
        walked[rel] = RelState(release, pins, datasources)
        direct
            .filter { it.family in PromotionFamilies.RANKED && it.resolution == Resolution.RESOLVED && it.lifecycle == Lifecycle.RELEASED }
            .forEach { node ->
                val pin = pinOf(node)
                require(ObjRef(pin.family, pin.id), node.name ?: pin.key, pin.version)
            }
    }

    /** Ranks 1 to 5 of one snapshot: every node not RELEASED, unresolved or unsupported; the builder's LIMIT and CYCLE. */
    private fun scan(
        snapshot: GraphSnapshot,
        root: Node,
        reach: Reach,
    ) {
        snapshot.nodes
            .filter { it.family != FamilyKey.DATASOURCE }
            .forEach { node ->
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
            when (diagnostic.kind) {
                DiagnosticKind.LIMIT -> add(PromotionOffender.incomplete(diagnostic, root, idOf(root), reach))
                DiagnosticKind.CYCLE -> add(PromotionOffender.cycle(diagnostic, snapshot, root, idOf(root), reach))
                else -> Unit
            }
        }
    }

    /**
     * Every offender planning found, de-duplicated and ordered (R4.4); empty when the plan stands. #523 r9 (R11): the
     * press's deadline is read between the gathering phases, so a computation that runs past it ends at the next boundary.
     */
    fun offenders(): List<PromotionOffender> {
        val planned = planned()
        checkDeadline()
        PromotionOrder.unorderable(planned)?.let { add(PromotionOffender.unorderable(it)) }
        checkDeadline()
        missingDatasources()
        contentDiffers()
        checkDeadline()
        namesHeld(planned)
        pinNames()
        checkDeadline()
        return PromotionOffender.ordered(found)
    }

    /** The planned objects with their planned releases and pins, the input of R3. */
    fun planned(): List<PromotionOrder.PlannedObjectReleases> =
        objects.values
            .filter { it.planned.isNotEmpty() }
            .map { state ->
                PromotionOrder.PlannedObjectReleases(
                    family = state.ref.family,
                    id = state.ref.id,
                    name = state.name,
                    releases =
                        state.planned.map { version ->
                            val rel = walked.getValue(RelRef(state.ref, version))
                            PlannedRelease(state.ref.id, version, rel.release.bodyHash, rel.release.name, rel.pins)
                        },
                )
            }

    /** Rank 7: one offender per datasource name the target does not report (§10.5). */
    private fun missingDatasources() {
        val known = input.inventory.datasources.toSet()
        walked.forEach { (rel, state) ->
            state.datasources.filter { it !in known }.forEach { name ->
                add(PromotionOffender.missingDatasource(name, reachOf(rel)))
            }
        }
    }

    /** Rank 8: T(X) stored with another hash than the source's release of that number, when the source holds it as a release. */
    private fun contentDiffers() {
        objects.values.filter { it.planned.isNotEmpty() }.forEach { state ->
            val row = targetRow(state.ref) ?: return@forEach
            val source = state.releases.firstOrNull { it.version == row.newestVersion } ?: return@forEach
            if (source.bodyHash != row.newestHash) add(PromotionOffender.contentDiffers(state.key, row.newestVersion))
        }
    }

    /** Rank 9: a step would put a name ON SHOW that the target holds for another identity (R4.4). */
    private fun namesHeld(planned: List<PromotionOrder.PlannedObjectReleases>) {
        planned.forEach { obj ->
            val row = targetRow(ObjRef(obj.family, obj.id))
            if (row != null && row.pointer != StoredReleaseRow.POINTER_NONE) return@forEach
            val highest = obj.releases.last()
            val holder =
                PromotionStoredReleases.targetRows(input.inventory, obj.family).orEmpty().firstOrNull {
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
            state.pins.filter { it.family == FamilyKey.PIPELINE }.forEach { pin -> pinName(rel, pin) }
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
        val predicted = pinnedState.releases.first { it.version == travels }.name
        if (predicted == pin.key) return
        val listed = input.rows[FamilyKey.PIPELINE].orEmpty().any { it.id == pin.id }
        val canTick = listed && pinnedState.releases.lastOrNull()?.name == pin.key
        add(PromotionOffender.notYetNamed(reachOf(rel), pin, travels, predicted, canTick))
    }

    private fun reachOf(rel: RelRef): Reach {
        val state = objects.getValue(rel.obj)
        return Reach(state.key, rel.version, walked.getValue(rel).release.name)
    }

    private fun targetRow(ref: ObjRef): PromotionWire.StoredRelease? =
        PromotionStoredReleases.targetRows(input.inventory, ref.family).orEmpty().firstOrNull { it.id == ref.id }

    private fun sourceName(ref: ObjRef): String? =
        input.projection[ref.family]
            .orEmpty()
            .firstOrNull { it.id == ref.id }
            ?.name

    private fun add(offender: PromotionOffender) {
        found += offender
    }

    /** One source read under R11's deadline: the clock is read before it starts AND after it returns. */
    private fun <T> read(block: () -> T): T {
        checkDeadline()
        val result =
            try {
                block()
            } catch (expired: DeadlineExceeded) {
                throw deadlineRefusal(expired)
            }
        checkDeadline()
        return result
    }

    private fun checkDeadline() {
        if (input.deadline.expired()) throw deadlineRefusal()
    }

    private fun deadlineRefusal(cause: Throwable? = null) =
        PromotionRefusals.planLimitExceeded(PromotionRefusals.LIMIT_DEADLINE, planDeadlineSeconds, cause)

    companion object {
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

        /** The PROMOTION identity of a resolved node: a template's name (its id); every other family's entity id. */
        fun idOf(node: Node): String =
            if (node.family == FamilyKey.TEMPLATE) {
                requireNotNull(node.name) { "a resolved template node carries its name" }
            } else {
                requireNotNull(node.identity) { "a resolved node carries its identity" }.stableEntityId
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

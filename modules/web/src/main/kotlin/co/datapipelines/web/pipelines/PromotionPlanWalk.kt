package co.datapipelines.web.pipelines

import co.datapipelines.application.endpoints.ApiRoute
import co.datapipelines.dependencies.DeadlineExceeded
import co.datapipelines.dependencies.DiagnosticKind
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.GraphSnapshot
import co.datapipelines.dependencies.Lifecycle
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.Node
import co.datapipelines.dependencies.PromotableFamilyDescriptor
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.dependencies.Resolution
import co.datapipelines.dependencies.Selector
import co.datapipelines.dependencies.TransferClassification
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.pipeline.release.StoredReleaseRow
import co.datapipelines.web.pipelines.PromotionPlanDeadline.Phase

/**
 * One press's planning (R2, R4.3, R4.4, R4a; #523 §B; #1290 P01a A3): walks selected rows and transitive dependencies
 * using registered family capabilities rather than closed lists. Refuses `LOCAL_ONLY` families as portable pins even
 * transitively while resolving local datasource requirements against target inventory without exporting them.
 */
internal class PromotionPlanWalk(
    private val input: PromotionPlanner.Input,
    private val maxPlanVersions: Int,
    private val clock: PromotionPlanDeadline,
    private val registry: PromotableFamilyRegistry? = null,
) {
    private data class ObjRef(
        val family: FamilyKey,
        val id: String,
    )

    private data class RelRef(
        val obj: ObjRef,
        val version: Int,
    )

    private class ObjState(
        val ref: ObjRef,
        val name: String,
        val releases: List<SourceRelease>,
        val route: ApiRoute? = null,
        val rank: Int,
        val keyComponents: List<String>,
    ) {
        var bound: Int = 0
        val planned = sortedSetOf<Int>()
        val key: PromotionObjectKey get() = PromotionObjectKey(ref.family, name, ref.id, route, rank, keyComponents)
    }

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

    fun plan(roots: List<PromotionRow>) {
        clock
            .whole {
                roots.sortedWith(
                    clock.ticking(
                        Phase.WALK,
                        compareBy(PromotionObjectKey.ORDER) { row ->
                            PromotionObjectKey(
                                row.family,
                                row.name,
                                row.id,
                                row.route,
                                PromotionFamilies.rank(row.family, registry),
                                row.keyComponents,
                            )
                        },
                    ),
                )
            }.forEach {
                clock.tick(Phase.WALK)
                require(ObjRef(it.family, it.id), it.name, Int.MAX_VALUE, it.route, it.keyComponents)
            }
        while (queue.isNotEmpty()) walk(queue.removeFirst())
    }

    private fun require(
        ref: ObjRef,
        name: String,
        upTo: Int,
        route: ApiRoute? = null,
        keyComponents: List<String> = route?.let { listOf(it.path, it.method) } ?: listOf(ref.id),
    ) {
        val state =
            objects.getOrPut(ref) {
                val sourceRow = sourceRow(ref)
                val resolvedComponents = sourceRow?.keyComponents ?: keyComponents
                val resolvedRoute = route ?: PromotionIdentities.routeFromComponents(ref.family, resolvedComponents)
                ObjState(
                    ref = ref,
                    name = sourceRow?.name ?: name,
                    releases = read { input.source.releases(ref.family, ref.id, input.deadline, clock.progress(Phase.SOURCE_RELEASES)) },
                    route = resolvedRoute,
                    rank = PromotionFamilies.rank(ref.family, registry),
                    keyComponents = resolvedComponents,
                )
            }
        if (upTo <= state.bound) return
        state.bound = upTo
        val target =
            PromotionPlanner.targetVersion(
                input.target,
                ref.family,
                LogicalObjectKey(state.keyComponents),
                ref.id,
                clock,
                Phase.WALK,
            )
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

    private fun walk(rel: RelRef) {
        val state = objects.getValue(rel.obj)
        val release =
            state.releases.first {
                clock.tick(Phase.WALK)
                it.version == rel.version
            }
        // A System family's graph address is its name; any other registered family's is its encoded logical key.
        val address = if (ReleaseFamily.fromWireOrNull(rel.obj.family.wire) != null) state.name else state.ref.id
        val snapshot = read { input.source.snapshot(rel.obj.family, address, rel.version, input.deadline) }
        val reach = Reach(state.key, rel.version, release.name)
        val nodeOf = nodeIndex(snapshot)
        val root = nodeOf(snapshot.roots.single())
        if (root.resolution != Resolution.RESOLVED) {
            add(PromotionOffender.unresolved(CATEGORY_MISSING, root, reach, registry))
            walked[rel] = RelState(release, emptyList(), emptyList())
            return
        }
        scan(snapshot, root, reach, nodeOf)
        val direct = directTargets(snapshot, root, nodeOf)
        val rootDesc = PromotionFamilies.descriptorOf(rel.obj.family, registry)
        val (named, pinned) = classifyDirectNodes(direct, rootDesc, reach)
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
        enqueuePortableDependencies(direct, rootDesc)
    }

    private fun directTargets(
        snapshot: GraphSnapshot,
        root: Node,
        nodeOf: (String) -> Node,
    ): List<Node> {
        val reached = HashSet<String>()
        val direct = ArrayList<Node>()
        snapshot.edges.forEach {
            clock.tick(Phase.WALK)
            if (it.fromNodeId == root.nodeId && reached.add(it.toNodeId)) direct += nodeOf(it.toNodeId)
        }
        return direct
    }

    private fun classifyDirectNodes(
        direct: List<Node>,
        rootDesc: PromotableFamilyDescriptor?,
        reach: Reach,
    ): Pair<Set<String>, List<PlannedPin>> {
        val named = LinkedHashSet<String>()
        val pinned = ArrayList<PlannedPin>()
        direct.forEach { node ->
            clock.tick(Phase.WALK)
            when {
                node.family == FamilyKey.DATASOURCE -> named += node.requestedAddress.lookupKey
                node.resolution != Resolution.RESOLVED -> Unit
                isAllowedPortableTarget(node.family, rootDesc) -> pinned += pinOf(node)
                else -> add(PromotionOffender.unresolved(CATEGORY_UNSUPPORTED, node, reach, registry))
            }
        }
        return named to pinned
    }

    private fun enqueuePortableDependencies(
        direct: List<Node>,
        rootDesc: PromotableFamilyDescriptor?,
    ) {
        direct.forEach { node ->
            clock.tick(Phase.WALK)
            if (isAllowedPortableTarget(node.family, rootDesc) &&
                node.resolution == Resolution.RESOLVED &&
                node.lifecycle == Lifecycle.RELEASED
            ) {
                val pin = pinOf(node)
                val components = LogicalObjectKey.decodeOrNull(pin.id)?.components ?: listOf(pin.id)
                require(ObjRef(pin.family, pin.id), node.name ?: pin.key, pin.version, keyComponents = components)
            }
        }
    }

    private fun isAllowedPortableTarget(
        targetFamily: FamilyKey,
        rootDesc: PromotableFamilyDescriptor?,
    ): Boolean {
        val targetDesc = PromotionFamilies.descriptorOf(targetFamily, registry)
        return targetDesc != null &&
            targetDesc.classification == TransferClassification.PORTABLE &&
            (rootDesc == null || targetFamily in rootDesc.supportedPinTargets)
    }

    private fun nodeIndex(snapshot: GraphSnapshot): (String) -> Node {
        val byId = clock.whole { HashMap<String, Node>((snapshot.nodes.size / LOAD_FACTOR).toInt() + 1) }
        snapshot.nodes.forEach {
            clock.tick(Phase.WALK)
            byId[it.nodeId] = it
        }
        return byId::getValue
    }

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
                val desc = PromotionFamilies.descriptorOf(node.family, registry)
                when {
                    node.resolution == Resolution.MISSING -> {
                        add(PromotionOffender.unresolved(CATEGORY_MISSING, node, reach, registry))
                    }

                    node.resolution == Resolution.UNSUPPORTED -> {
                        add(PromotionOffender.unresolved(CATEGORY_UNSUPPORTED, node, reach, registry))
                    }

                    desc != null && desc.classification == TransferClassification.LOCAL_ONLY -> {
                        add(PromotionOffender.unresolved(CATEGORY_UNSUPPORTED, node, reach, registry))
                    }

                    node.lifecycle != null && node.lifecycle != Lifecycle.RELEASED -> {
                        add(PromotionOffender.notReleased(node, idOf(node), reach, registry))
                    }
                }
            }
        snapshot.diagnostics.forEach { diagnostic ->
            clock.tick(Phase.WALK)
            when (diagnostic.kind) {
                DiagnosticKind.LIMIT -> add(PromotionOffender.incomplete(diagnostic, root, idOf(root), reach, registry))
                DiagnosticKind.CYCLE -> add(PromotionOffender.cycle(diagnostic, nodeOf, root, idOf(root), reach, clock, registry))
                else -> Unit
            }
        }
    }

    fun offenders(): List<PromotionOffender> {
        val planned = planned()
        clock.check()
        PromotionOrder.unorderable(planned, clock, registry)?.let { add(PromotionOffender.unorderable(it, clock)) }
        clock.check()
        missingDatasources()
        contentDiffers()
        clock.check()
        namesHeld(planned)
        pinNames()
        clock.check()
        return PromotionOffender.ordered(found, clock)
    }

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
                    rank = state.rank,
                    keyComponents = state.keyComponents,
                    releases =
                        state.planned.map { version ->
                            clock.tick(Phase.WALK)
                            val rel = walked.getValue(RelRef(state.ref, version))
                            PlannedRelease(state.ref.id, version, rel.release.bodyHash, rel.release.name, rel.pins)
                        },
                )
            }

    private fun missingDatasources() {
        val known = HashSet<String>()
        input.target.datasources.forEach {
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

    private fun contentDiffers() {
        objects.values.forEach { state ->
            clock.tick(Phase.OFFENDERS)
            if (state.planned.isEmpty()) return@forEach
            val key = LogicalObjectKey(state.keyComponents)
            val targetVersions =
                input.target
                    .versionsFor(state.ref.family)
                    .filter {
                        clock.tick(Phase.OFFENDERS)
                        it.key == key
                    }
            if (targetVersions.isNotEmpty()) {
                targetVersions.forEach { tv ->
                    val source =
                        state.releases.firstOrNull {
                            clock.tick(Phase.OFFENDERS)
                            it.version == tv.version
                        } ?: return@forEach
                    if (source.bodyHash != tv.bodyHash) {
                        add(PromotionOffender.contentDiffers(state.key, tv.version, registry))
                    }
                }
            } else {
                val row = targetRow(state) ?: return@forEach
                val source =
                    state.releases.firstOrNull {
                        clock.tick(Phase.OFFENDERS)
                        it.version == row.newestVersion
                    } ?: return@forEach
                if (source.bodyHash != row.newestHash) add(PromotionOffender.contentDiffers(state.key, row.newestVersion, registry))
            }
        }
    }

    private fun namesHeld(planned: List<PromotionOrder.PlannedObjectReleases>) {
        planned.forEach { obj ->
            clock.tick(Phase.OFFENDERS)
            val desc = PromotionFamilies.descriptorOf(obj.family, registry)
            if (desc?.checksNameHeld != true) return@forEach
            val row = targetRow(ObjRef(obj.family, obj.id))
            if (row != null && row.pointer != StoredReleaseRow.POINTER_NONE) return@forEach
            val highest = obj.releases.last()
            val holder =
                input.target.rowsFor(obj.family).orEmpty().firstOrNull {
                    clock.tick(Phase.OFFENDERS)
                    it.name == highest.name && it.legacyId != obj.id
                } ?: return@forEach
            add(PromotionOffender.nameHeld(obj.key, highest.version, highest.name, holder.legacyId))
        }
    }

    private fun pinNames() {
        walked.forEach { (rel, state) ->
            clock.tick(Phase.OFFENDERS)
            state.pins.forEach { pin ->
                clock.tick(Phase.OFFENDERS)
                if (PromotionFamilies.descriptorOf(pin.family, registry)?.checksPinNames == true) pinName(rel, pin)
            }
        }
    }

    private fun pinName(
        rel: RelRef,
        pin: PlannedPin,
    ) {
        val pinned = ObjRef(pin.family, pin.id)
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
            input.rows[pin.family].orEmpty().any {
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

    private fun targetRow(ref: ObjRef): TargetStoredRelease? = input.target.findByLegacyId(ref.family, ref.id, clock, Phase.OFFENDERS)

    private fun targetRow(state: ObjState): TargetStoredRelease? =
        input.target.findByKey(state.ref.family, LogicalObjectKey(state.keyComponents), clock, Phase.OFFENDERS)
            ?: targetRow(state.ref)

    private fun sourceRow(ref: ObjRef): StoredReleaseRow? =
        input.projection[ref.family].orEmpty().firstOrNull {
            clock.tick(Phase.WALK)
            it.id == ref.id
        }

    private fun add(offender: PromotionOffender) {
        found += offender
    }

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

        fun idOf(node: Node): String =
            when (node.family) {
                FamilyKey.TEMPLATE -> requireNotNull(node.name) { "a resolved template node carries its name" }
                FamilyKey.API_ENDPOINT -> node.requestedAddress.lookupKey
                else -> requireNotNull(node.identity) { "a resolved node carries its identity" }.stableEntityId
            }
    }
}

internal data class Reach(
    val key: PromotionObjectKey,
    val version: Int,
    val releaseName: String,
) : Comparable<Reach> {
    override fun compareTo(other: Reach): Int =
        compareBy<Reach, PromotionObjectKey>(PromotionObjectKey.ORDER) { it.key }.thenBy { it.version }.compare(this, other)
}

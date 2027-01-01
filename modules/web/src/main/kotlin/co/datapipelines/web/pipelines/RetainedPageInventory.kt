package co.datapipelines.web.pipelines

import co.datapipelines.application.promotion.PromotionCanonicalJson
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.PromotableFamily
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.dependencies.ScopedObjectKey
import java.util.UUID

/** A reader must visit every retained root, including disabled resumable routes, or signal an incomplete read. */
fun interface RetainedPageRoots {
    fun visit(
        workspace: UUID,
        accept: (LogicalObjectKey, Int) -> Unit,
    ): Boolean
}

class RetainedPageInventory(
    private val roots: RetainedPageRoots,
    private val bound: PromotionExposureWalk.Bound,
    private val maxVersions: Int,
) {
    private data class Pin(
        val family: FamilyKey,
        val identity: LogicalObjectKey,
        val version: Int,
    )

    fun fact(
        workspace: UUID,
        deployment: String,
        families: Map<String, PromotionWire.FamilyInventory>,
        registry: PromotableFamilyRegistry,
    ): Map<String, Any> {
        val deadline = bound.start()
        return bound.ceiling.within(deadline::statementBound) {
            fun checkTime() = require(!deadline.expired())
            val scope = OwnerScope.Workspace(workspace)
            val reached = linkedSetOf<Pin>()
            val queue = ArrayDeque<Pin>()

            fun enqueue(pin: Pin) {
                checkTime()
                if (reached.add(pin)) {
                    require(reached.size <= maxVersions)
                    queue.addLast(pin)
                }
            }
            bound.ceiling.reapply()
            require(roots.visit(workspace) { key, version -> enqueue(Pin(RetainedExposure.PAGE, key, version)) })
            while (queue.isNotEmpty()) {
                val pin = queue.removeFirst()
                visitChildren(scope, registry, pin, ::checkTime, ::enqueue)
            }
            val result = comparison(workspace, deployment, families, reached)
            checkTime()
            result
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun visitChildren(
        scope: OwnerScope,
        registry: PromotableFamilyRegistry,
        pin: Pin,
        checkTime: () -> Unit,
        enqueue: (Pin) -> Unit,
    ) {
        checkTime()
        bound.ceiling.reapply()
        val provider = registry.requirePortable(pin.family) as PromotableFamily<Any>
        val store = requireNotNull(provider.storage)
        val release = requireNotNull(store.readReleased(scope, ScopedObjectKey(scope, pin.identity), pin.version))
        checkTime()
        provider.declaredPins(scope, release).forEach { edge ->
            checkTime()
            bound.ceiling.reapply()
            val target = requireNotNull(registry.requirePortable(edge.family).storage)
            val identity = edge.directKey ?: requireNotNull(target.resolvePinTarget(scope, edge.lookupKey)).key
            enqueue(Pin(edge.family, identity, edge.version))
        }
    }

    private fun comparison(
        workspace: UUID,
        deployment: String,
        families: Map<String, PromotionWire.FamilyInventory>,
        reached: Set<Pin>,
    ): Map<String, Any> {
        val byIdentity = families.mapValues { (_, value) -> value.storedReleases.groupBy { it.identity } }
        val ordered = reached.sortedWith(compareBy({ it.family.wire }, { it.identity.encode() }, { it.version }))
        val members = linkedMapOf<Pair<FamilyKey, LogicalObjectKey>, Map<String, Any?>>()
        val closure =
            ordered.map { pin ->
                val releases = requireNotNull(byIdentity[pin.family.wire]?.get(pin.identity.components))
                val admitted = releases.filter { it.visibility == PromotionWire.VISIBILITY_ELIGIBLE }
                val exact = requireNotNull(admitted.singleOrNull { it.version == pin.version })
                members.getOrPut(pin.family to pin.identity) {
                    val selected = admitted.singleOrNull { it.version == it.currentVersion }
                    val current = selected?.let { mapOf("version" to it.version, "body_hash" to it.bodyHash) }
                    mapOf("family" to pin.family.wire, "identity" to pin.identity.components, "current" to current)
                }
                listOf(pin.family.wire, pin.identity.components, pin.version, exact.bodyHash)
            }
        val rows = members.values.toList()
        val basis = listOf(RetainedExposure.CAPABILITY, deployment, workspace.toString(), closure, rows)
        val stamp = PromotionCanonicalJson.sha256Hex(PromotionWireParser.EXACT_STRICT_MAPPER.valueToTree(basis))
        return mapOf("available" to true, "stamp" to stamp, "members" to rows)
    }
}

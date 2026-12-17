package co.datapipelines.web.pipelines

import co.datapipelines.application.dashboards.DashboardKeyAuthorizer
import co.datapipelines.application.dashboards.DashboardKeyBindingRepository
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.PromotableFamily
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.dependencies.PromotionPinView
import co.datapipelines.dependencies.ReleaseVisibility
import co.datapipelines.dependencies.ScopedObjectKey
import co.datapipelines.dependencies.WorkMeter
import co.datapipelines.pipeline.ScheduleConsumers
import java.util.UUID

/**
 * A4 exposure classification (rules 1–3, #1291 A4): decides whether each step requires staging (`stage_required`)
 * on the sender across the whole intended transfer graph, and independently re-evaluates local reachability
 * under lock on the receiver (which may upgrade staging, never downgrade it).
 */
class PromotionExposureClassifier(
    private val dashboardKeyBindings: DashboardKeyBindingRepository? = null,
    private val scheduleConsumers: ScheduleConsumers? = null,
) {
    /** Decoded incoming release pair for receiver under-lock classification. */
    data class IncomingRelease(
        val key: LogicalObjectKey,
        val name: String,
        val version: Int,
        val definition: Any,
        val absent: Boolean,
    )

    /**
     * Sender-side classification over the whole intended [plan] against [target] inventory: returns one boolean
     * per step index (`true` => `stage_required = true`).
     */
    fun classifyPlan(
        workspaceId: UUID,
        plan: PromotionPlan,
        target: TargetInventoryProjection,
        registry: PromotableFamilyRegistry?,
        readSourceDef: (FamilyKey, LogicalObjectKey, Int) -> Any? = { _, _, _ -> null },
    ): List<Boolean> {
        val stepCount = plan.steps.size
        if (stepCount == 0) return emptyList()
        val staged = BooleanArray(stepCount)
        val stepByRelease = HashMap<Triple<FamilyKey, LogicalObjectKey, Int>, Int>()
        val stepByObject = HashMap<Pair<FamilyKey, LogicalObjectKey>, MutableList<Int>>()
        plan.steps.forEachIndexed { idx, step ->
            step.releases.forEach { rel ->
                val key = PromotionIdentities.logicalKeyOf(step.family, rel.id)
                stepByRelease[Triple(step.family, key, rel.version)] = idx
                stepByObject.getOrPut(step.family to key) { ArrayList() } += idx
            }
        }
        markDirectPlanStaged(workspaceId, plan, target, registry, readSourceDef, staged)
        propagatePlanStaging(plan, stepByRelease, stepByObject, staged)
        return staged.toList()
    }

    /**
     * Receiver-side independent classification under lock: checks staged-only pins, new/changed API routes,
     * and local protected reachability (existing published endpoints + dashboard key bindings).
     */
    @Suppress("LongParameterList")
    fun requiresStagingUnderLock(
        workspaceId: UUID,
        family: FamilyKey,
        incoming: List<IncomingRelease>,
        pinsOf: (IncomingRelease) -> List<co.datapipelines.dependencies.DeclaredPin>,
        lockedPinView: PromotionPinView,
        registry: PromotableFamilyRegistry,
        senderStageRequired: Boolean,
    ): Boolean {
        val absent = incoming.filter { it.absent }
        return when {
            senderStageRequired -> true
            absent.isEmpty() -> false
            pinsAnyStagedRelease(absent, pinsOf, lockedPinView) -> true
            else -> requiresStagingForExposure(workspaceId, family, absent, registry)
        }
    }

    private fun requiresStagingForExposure(
        workspaceId: UUID,
        family: FamilyKey,
        absent: List<IncomingRelease>,
        registry: PromotableFamilyRegistry,
    ): Boolean {
        val promotable = registry.requirePortable(family)
        val scope = OwnerScope.Workspace(workspaceId)
        if (family == FamilyKey.API_ENDPOINT) {
            return absent.any { !isPresentationOnlyAgainstLive(scope, promotable, it) }
        }
        val exposed = locallyExposedObjects(workspaceId, registry)
        return absent.any { release ->
            val directlyExposed =
                (family to release.key) in exposed ||
                    (family == FamilyKey.DASHBOARD && isDashboardBound(workspaceId, release.name))
            directlyExposed && !isPresentationOnlyAgainstLive(scope, promotable, release)
        }
    }

    private fun markDirectPlanStaged(
        workspaceId: UUID,
        plan: PromotionPlan,
        target: TargetInventoryProjection,
        registry: PromotableFamilyRegistry?,
        readSourceDef: (FamilyKey, LogicalObjectKey, Int) -> Any?,
        staged: BooleanArray,
    ) {
        val scope = OwnerScope.Workspace(workspaceId)
        plan.steps.forEachIndexed { idx, step ->
            val family = step.family
            val pinsStagedOnTarget =
                step.releases.any { rel ->
                    rel.pins.any { pin ->
                        val pinKey = PromotionIdentities.logicalKeyOf(pin.family, pin.id)
                        target.findExactVersion(pin.family, pinKey, pin.version)?.visibility == ReleaseVisibility.STAGED
                    }
                }
            if (pinsStagedOnTarget) {
                staged[idx] = true
            } else if (family == FamilyKey.API_ENDPOINT) {
                val allPresentationOnly =
                    step.releases.all { rel ->
                        val key = PromotionIdentities.logicalKeyOf(family, rel.id)
                        val existing = target.findByKey(family, key)
                        existing != null &&
                            existing.newestVisibility == ReleaseVisibility.ELIGIBLE &&
                            existing.currentVersion != null &&
                            isPresentationOnlyOnSource(registry, family, key, existing.currentVersion, rel.version, readSourceDef)
                    }
                if (!allPresentationOnly) staged[idx] = true
            } else if (family == FamilyKey.DASHBOARD) {
                val anyBound =
                    step.objects.any { obj ->
                        isDashboardBound(workspaceId, obj.name)
                    }
                if (anyBound && !allStepPresentationOnly(registry, step, target, readSourceDef)) {
                    staged[idx] = true
                }
            }
        }
    }

    private fun propagatePlanStaging(
        plan: PromotionPlan,
        stepByRelease: Map<Triple<FamilyKey, LogicalObjectKey, Int>, Int>,
        stepByObject: Map<Pair<FamilyKey, LogicalObjectKey>, List<Int>>,
        staged: BooleanArray,
    ) {
        val exposedDownstream = BooleanArray(plan.steps.size) { idx -> staged[idx] && isExposedConsumer(plan.steps[idx].family) }
        var changed = true
        while (changed) {
            changed = false
            plan.steps.forEachIndexed { idx, step ->
                step.releases.forEach { rel ->
                    rel.pins.forEach { pin ->
                        val pinKey = PromotionIdentities.logicalKeyOf(pin.family, pin.id)
                        val depIdx =
                            stepByRelease[Triple(pin.family, pinKey, pin.version)]
                                ?: stepByObject[pin.family to pinKey]?.firstOrNull()
                        if (depIdx != null) {
                            // Rule 3: reverse dependent of a staged dependency must stage.
                            if (staged[depIdx] && !staged[idx]) {
                                staged[idx] = true
                                changed = true
                            }
                            // Rule 3: transitive dependencies of a staged exposed consumer must stage.
                            if (exposedDownstream[idx] && !exposedDownstream[depIdx]) {
                                exposedDownstream[depIdx] = true
                                if (!staged[depIdx]) staged[depIdx] = true
                                changed = true
                            }
                        }
                    }
                }
            }
        }
    }

    private fun isExposedConsumer(family: FamilyKey): Boolean = family == FamilyKey.API_ENDPOINT || family == FamilyKey.DASHBOARD

    private fun pinsAnyStagedRelease(
        absent: List<IncomingRelease>,
        pinsOf: (IncomingRelease) -> List<co.datapipelines.dependencies.DeclaredPin>,
        lockedPinView: PromotionPinView,
    ): Boolean =
        absent.any { release ->
            pinsOf(release).any { pin ->
                val resolvedKey = lockedPinView.resolveIdentity(pin.family, pin.lookupKey, pin.directKey) ?: return@any false
                lockedPinView.findVerifiedRelease(pin.family, resolvedKey, pin.version)?.visibility == ReleaseVisibility.STAGED
            }
        }

    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> isPresentationOnlyAgainstLive(
        scope: OwnerScope,
        promotable: PromotableFamily<T>,
        incoming: IncomingRelease,
    ): Boolean {
        val storage = promotable.storage ?: return false
        val scopedKey = ScopedObjectKey(scope, incoming.key)
        val currentVersion = storage.findPointer(scope, scopedKey)?.currentVersion ?: return false
        val previous = storage.readReleased(scope, scopedKey, currentVersion) ?: return false
        return promotable.isPresentationOnlyChange(previous, incoming.definition as T)
    }

    @Suppress("UNCHECKED_CAST")
    private fun isPresentationOnlyOnSource(
        registry: PromotableFamilyRegistry?,
        family: FamilyKey,
        key: LogicalObjectKey,
        previousVersion: Int,
        incomingVersion: Int,
        readSourceDef: (FamilyKey, LogicalObjectKey, Int) -> Any?,
    ): Boolean {
        val promotable = registry?.takeIf { it.isPortable(family) }?.requirePortable(family) as? PromotableFamily<Any> ?: return false
        val prev = readSourceDef(family, key, previousVersion) ?: return false
        val next = readSourceDef(family, key, incomingVersion) ?: return false
        return promotable.isPresentationOnlyChange(prev, next)
    }

    private fun allStepPresentationOnly(
        registry: PromotableFamilyRegistry?,
        step: PlannedStep,
        target: TargetInventoryProjection,
        readSourceDef: (FamilyKey, LogicalObjectKey, Int) -> Any?,
    ): Boolean {
        if (registry == null) return false
        return step.releases.all { rel ->
            val key = PromotionIdentities.logicalKeyOf(step.family, rel.id)
            val existing = target.findByKey(step.family, key)
            existing != null &&
                existing.newestVisibility == ReleaseVisibility.ELIGIBLE &&
                existing.currentVersion != null &&
                isPresentationOnlyOnSource(registry, step.family, key, existing.currentVersion, rel.version, readSourceDef)
        }
    }

    private fun isDashboardBound(
        workspaceId: UUID,
        dashboardName: String,
    ): Boolean {
        val bindings = dashboardKeyBindings?.findByWorkspace(workspaceId).orEmpty()
        if (bindings.isEmpty()) return false
        val prefixes = bindings.mapTo(HashSet()) { it.namePrefix }
        return DashboardKeyAuthorizer.ancestors(dashboardName).any { it in prefixes }
    }

    /** Walks existing live exposed roots (all published endpoints + key-bound dashboards) to all transitively pinned objects. */
    private fun locallyExposedObjects(
        workspaceId: UUID,
        registry: PromotableFamilyRegistry,
    ): Set<Pair<FamilyKey, LogicalObjectKey>> {
        val scope = OwnerScope.Workspace(workspaceId)
        val exposed = LinkedHashSet<Pair<FamilyKey, LogicalObjectKey>>()
        val queue = ArrayDeque<Triple<FamilyKey, LogicalObjectKey, Int>>()
        enqueueExposedEndpoints(scope, registry, exposed, queue)
        enqueueBoundDashboards(workspaceId, scope, registry, exposed, queue)
        enqueueScheduledPipelines(workspaceId, scope, registry, exposed, queue)
        while (queue.isNotEmpty()) {
            val (fam, key, ver) = queue.removeFirst()
            expandPins(scope, registry, fam, key, ver, exposed, queue)
        }
        return exposed
    }

    private fun enqueueExposedEndpoints(
        scope: OwnerScope,
        registry: PromotableFamilyRegistry,
        exposed: MutableSet<Pair<FamilyKey, LogicalObjectKey>>,
        queue: ArrayDeque<Triple<FamilyKey, LogicalObjectKey, Int>>,
    ) {
        if (!registry.isPortable(FamilyKey.API_ENDPOINT)) return
        val storage = registry.requirePortable(FamilyKey.API_ENDPOINT).storage ?: return
        storage.listStoredObjects(scope, WorkMeter.NONE).filterNot { it.legacy }.forEach { summary ->
            exposed += FamilyKey.API_ENDPOINT to summary.key.key
            val ver = summary.currentVersion ?: summary.newestVersion
            queue.addLast(Triple(FamilyKey.API_ENDPOINT, summary.key.key, ver))
        }
    }

    private fun enqueueBoundDashboards(
        workspaceId: UUID,
        scope: OwnerScope,
        registry: PromotableFamilyRegistry,
        exposed: MutableSet<Pair<FamilyKey, LogicalObjectKey>>,
        queue: ArrayDeque<Triple<FamilyKey, LogicalObjectKey, Int>>,
    ) {
        if (dashboardKeyBindings == null || !registry.isPortable(FamilyKey.DASHBOARD)) return
        val bindings = dashboardKeyBindings.findByWorkspace(workspaceId)
        if (bindings.isEmpty()) return
        val prefixes = bindings.mapTo(HashSet()) { it.namePrefix }
        val storage = registry.requirePortable(FamilyKey.DASHBOARD).storage ?: return
        storage.listStoredObjects(scope, WorkMeter.NONE).filterNot { it.legacy }.forEach { summary ->
            if (DashboardKeyAuthorizer.ancestors(summary.name).any { it in prefixes }) {
                exposed += FamilyKey.DASHBOARD to summary.key.key
                val ver = summary.currentVersion ?: summary.newestVersion
                queue.addLast(Triple(FamilyKey.DASHBOARD, summary.key.key, ver))
            }
        }
    }

    private fun enqueueScheduledPipelines(
        workspaceId: UUID,
        scope: OwnerScope,
        registry: PromotableFamilyRegistry,
        exposed: MutableSet<Pair<FamilyKey, LogicalObjectKey>>,
        queue: ArrayDeque<Triple<FamilyKey, LogicalObjectKey, Int>>,
    ) {
        val consumers = scheduleConsumers ?: return
        if (!registry.isPortable(FamilyKey.PIPELINE)) return
        val storage = registry.requirePortable(FamilyKey.PIPELINE).storage ?: return
        storage.listStoredObjects(scope, WorkMeter.NONE).filterNot { it.legacy }.forEach { summary ->
            val pins = consumers.anyVersionPins(workspaceId, summary.name)
            if (pins.isNotEmpty()) {
                exposed += FamilyKey.PIPELINE to summary.key.key
                pins.map { it.pipelineVersion ?: summary.currentVersion ?: summary.newestVersion }.distinct().forEach { ver ->
                    queue.addLast(Triple(FamilyKey.PIPELINE, summary.key.key, ver))
                }
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun expandPins(
        scope: OwnerScope,
        registry: PromotableFamilyRegistry,
        family: FamilyKey,
        key: LogicalObjectKey,
        version: Int,
        exposed: MutableSet<Pair<FamilyKey, LogicalObjectKey>>,
        queue: ArrayDeque<Triple<FamilyKey, LogicalObjectKey, Int>>,
    ) {
        if (!registry.isPortable(family)) return
        val promotable = registry.requirePortable(family) as PromotableFamily<Any>
        val def = promotable.storage?.readReleased(scope, ScopedObjectKey(scope, key), version) ?: return
        promotable.declaredPins(scope, def).forEach { pin ->
            if (!registry.isPortable(pin.family)) return@forEach
            val targetStorage = registry.requirePortable(pin.family).storage ?: return@forEach
            val targetKey =
                pin.directKey
                    ?: targetStorage.resolvePinTarget(scope, pin.lookupKey)?.key
                    ?: return@forEach
            if (exposed.add(pin.family to targetKey)) {
                queue.addLast(Triple(pin.family, targetKey, pin.version))
            }
        }
    }
}

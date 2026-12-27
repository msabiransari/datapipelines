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
import java.util.UUID

/**
 * A4 exposure classification (rules 1–3, #1291 A4): decides whether each step requires staging (`stage_required`)
 * on the sender across the whole intended transfer graph, and independently re-evaluates local reachability
 * under lock on the receiver (which may upgrade staging, never downgrade it). Only a receiver walks, so a sender's has no
 * [exposureWalk]; a receiver requires a bounded walk.
 */
class PromotionExposureClassifier(
    private val dashboardKeyBindings: DashboardKeyBindingRepository? = null,
    private val exposureWalk: PromotionExposureWalk? = null,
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
        propagatePlanStaging(plan, stepByRelease, stepByObject, staged, target)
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
        retained: Set<Pair<FamilyKey, LogicalObjectKey>> = emptySet(),
    ): Boolean {
        val absent = incoming.filter { it.absent }
        return when {
            senderStageRequired -> {
                true
            }

            absent.isEmpty() -> {
                false
            }

            pinsAnyStagedRelease(absent, pinsOf, lockedPinView) -> {
                true
            }

            absent.any { family to it.key in retained } -> {
                requiresStagingForExposure(workspaceId, family, absent, registry, retained)
            }

            else -> {
                requiresStagingForExposure(workspaceId, family, absent, registry)
            }
        }
    }

    private fun requiresStagingForExposure(
        workspaceId: UUID,
        family: FamilyKey,
        absent: List<IncomingRelease>,
        registry: PromotableFamilyRegistry,
        retained: Set<Pair<FamilyKey, LogicalObjectKey>> = emptySet(),
    ): Boolean {
        val promotable = registry.requirePortable(family)
        val scope = OwnerScope.Workspace(workspaceId)
        if (family == FamilyKey.API_ENDPOINT) {
            return absent.any { !isPresentationOnlyAgainstLive(scope, promotable, it) }
        }
        val exposed =
            requireNotNull(exposureWalk) { "a receiver requires an exposure walk with a deadline" }
                .exposedObjects(workspaceId, registry, family)
        return absent.any { release ->
            val directlyExposed =
                (family to release.key) in exposed || (family to release.key) in retained ||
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
            if (pinsStagedOnTarget || changesRetainedObject(step, target, registry, readSourceDef)) {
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

    @Suppress("UNCHECKED_CAST")
    private fun changesRetainedObject(
        step: PlannedStep,
        target: TargetInventoryProjection,
        registry: PromotableFamilyRegistry?,
        readSourceDef: (FamilyKey, LogicalObjectKey, Int) -> Any?,
    ): Boolean {
        val members = target.exposure?.members ?: return false
        val family = step.family
        return step.releases.any { release ->
            val key = PromotionIdentities.logicalKeyOf(family, release.id)
            if (family to key !in members) return@any false
            val current = members[family to key] ?: return@any true
            val source = readSourceDef(family, key, current.version) ?: return@any true
            val candidate = readSourceDef(family, key, release.version) ?: return@any true
            val provider = registry?.requirePortable(family) as? PromotableFamily<Any> ?: return@any true
            val format = target.findExactVersion(family, key, current.version)?.formatVersion ?: return@any true
            provider.digest(source, format) != current.hash || !provider.isPresentationOnlyChange(source, candidate)
        }
    }

    private fun exposedConsumers(
        plan: PromotionPlan,
        target: TargetInventoryProjection,
    ): List<Boolean> =
        plan.steps.map { step ->
            isExposedConsumer(step.family) ||
                step.objects.any {
                    step.family to LogicalObjectKey(it.keyComponents) in target.exposure?.members.orEmpty()
                }
        }

    private fun propagatePlanStaging(
        plan: PromotionPlan,
        stepByRelease: Map<Triple<FamilyKey, LogicalObjectKey, Int>, Int>,
        stepByObject: Map<Pair<FamilyKey, LogicalObjectKey>, List<Int>>,
        staged: BooleanArray,
        target: TargetInventoryProjection,
    ) {
        val consumers = exposedConsumers(plan, target)
        // Legacy transfers seed only the initially exposed steps. Negotiated plans also
        // follow consumers that acquire a staged dependency during the walk.
        val negotiatedConsumers = consumers.map { it && target.exposure != null }
        val exposedDownstream = BooleanArray(plan.steps.size) { idx -> staged[idx] && consumers[idx] }
        var changed = true
        while (changed) {
            changed = false
            plan.steps.forEachIndexed { idx, step ->
                step.releases.forEach { rel ->
                    rel.pins.forEach { pin ->
                        val pinKey = PromotionIdentities.logicalKeyOf(pin.family, pin.id)
                        val depIdx =
                            stepByRelease[Triple(pin.family, pinKey, pin.version)]
                                ?: stepByObject[pin.family to pinKey]?.firstOrNull()?.takeUnless { step.family == RetainedExposure.PAGE }
                        if (depIdx != null) {
                            // Rule 3: reverse dependent of a staged dependency must stage.
                            if (staged[depIdx] && !staged[idx]) {
                                staged[idx] = true
                                if (negotiatedConsumers[idx]) exposedDownstream[idx] = true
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
}

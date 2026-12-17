package co.datapipelines.web.pipelines

import co.datapipelines.application.dashboards.DashboardKeyAuthorizer
import co.datapipelines.application.dashboards.DashboardKeyBindingRepository
import co.datapipelines.application.dependencies.StatementBoundReached
import co.datapipelines.application.dependencies.StatementCeiling
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.DeadlineExceeded
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.PromotableFamily
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.dependencies.ScopedObjectKey
import co.datapipelines.dependencies.StoredObjectSummary
import co.datapipelines.dependencies.WorkMeter
import co.datapipelines.pipeline.ScheduleConsumers
import co.datapipelines.pipeline.release.ReleaseRefusal
import co.datapipelines.typesystem.DatapipelinesException
import java.time.Clock
import java.time.Duration
import java.util.UUID

/**
 * The receiver's walk from what this server already exposes - published APIs, key-bound dashboards, scheduled pipelines -
 * to every object those reach (#1291 A4 rule 2). It runs under the workspace lock, so it is bounded (R3-D5): one read per
 * root kind whatever the number of objects, one per release reached, and one [Deadline] over all of it. Each listed row, each
 * release read and each pin followed is a unit of that deadline's meter. The ceiling applies the remaining budget before
 * each built-in statement and before each reader call, including extensions. A walk that runs out refuses the step.
 */
class PromotionExposureWalk(
    private val dashboardKeyBindings: DashboardKeyBindingRepository?,
    private val scheduleConsumers: ScheduleConsumers?,
    private val bound: Bound,
    private val builtInReaders: PromotableFamilyRegistry? = null,
) {
    /**
     * The walk's one budget, `datapipelines.release.dependencies.metadata-timeout-seconds`, and the ceiling its statements
     * obey. Neither has a default: a walk under the workspace lock is never unbounded by omission.
     */
    class Bound(
        val budget: Duration,
        val ceiling: StatementCeiling,
        val clock: Clock = Clock.systemUTC(),
    ) {
        fun start(): Deadline = Deadline.after(budget, clock)
    }

    private data class Release(
        val family: FamilyKey,
        val key: LogicalObjectKey,
        val version: Int,
    )

    /**
     * Every (family, object) a live consumer here reaches. [stepFamily] is the pushed step's, whose
     * `release.metadata_unavailable` a spent budget answers with.
     */
    fun exposedObjects(
        workspaceId: UUID,
        registry: PromotableFamilyRegistry,
        stepFamily: FamilyKey,
    ): Set<Pair<FamilyKey, LogicalObjectKey>> {
        val deadline = bound.start()
        return try {
            bound.ceiling.within(deadline::statementBound) {
                Run(workspaceId, registry, WorkMeter.reading(deadline, stepFamily)).exposed()
            }
        } catch (expired: DeadlineExceeded) {
            throw unavailable(stepFamily, registry, expired)
        } catch (reached: StatementBoundReached) {
            throw unavailable(stepFamily, registry, reached)
        }
    }

    private fun unavailable(
        family: FamilyKey,
        registry: PromotableFamilyRegistry,
        cause: RuntimeException,
    ) = DatapipelinesException(
        code = PromotionFamilies.releaseCode(family, ReleaseRefusal.METADATA_UNAVAILABLE, registry),
        message = "What this server already exposes couldn't be read in time. Nothing was saved; push the step again in a moment.",
        details = emptyMap(),
        cause = cause,
    )

    /** One walk: its roots, then the releases they pin, each read once. */
    private inner class Run(
        private val workspaceId: UUID,
        private val registry: PromotableFamilyRegistry,
        private val meter: WorkMeter,
    ) {
        private val scope = OwnerScope.Workspace(workspaceId)
        private val exposed = LinkedHashSet<Pair<FamilyKey, LogicalObjectKey>>()
        private val reached = LinkedHashSet<Release>()
        private val queue = ArrayDeque<Release>()

        fun exposed(): Set<Pair<FamilyKey, LogicalObjectKey>> {
            listed(FamilyKey.API_ENDPOINT).forEach { reach(FamilyKey.API_ENDPOINT, it.key.key, it.servedVersion()) }
            reachBoundDashboards()
            reachScheduledPipelines()
            while (queue.isNotEmpty()) expandPins(queue.removeFirst())
            return exposed
        }

        private fun reachBoundDashboards() {
            val prefixes = read { dashboardKeyBindings?.findByWorkspace(workspaceId).orEmpty() }.mapTo(HashSet()) { it.namePrefix }
            if (prefixes.isEmpty()) return
            listed(FamilyKey.DASHBOARD)
                .filter { summary -> DashboardKeyAuthorizer.ancestors(summary.name).any { it in prefixes } }
                .forEach { reach(FamilyKey.DASHBOARD, it.key.key, it.servedVersion()) }
        }

        private fun reachScheduledPipelines() {
            val pinsByName = read { scheduleConsumers?.workspaceVersionPins(workspaceId).orEmpty() }
            if (pinsByName.isEmpty()) return
            listed(FamilyKey.PIPELINE).forEach { summary ->
                pinsByName[summary.name].orEmpty().forEach { pin ->
                    meter.unit()
                    reach(FamilyKey.PIPELINE, summary.key.key, pin.pipelineVersion ?: summary.servedVersion())
                }
            }
        }

        private fun listed(family: FamilyKey): List<StoredObjectSummary> {
            if (!registry.isPortable(family)) return emptyList()
            val storage = reader(family).storage ?: return emptyList()
            return read { storage.listStoredObjects(scope, meter) }.filterNot { it.legacy }
        }

        private fun StoredObjectSummary.servedVersion(): Int = currentVersion ?: newestVersion

        /** The object is exposed; each of its releases is expanded once, since two consumers may pin two of them. */
        private fun reach(
            family: FamilyKey,
            key: LogicalObjectKey,
            version: Int,
        ) {
            exposed += family to key
            val release = Release(family, key, version)
            if (reached.add(release)) queue.addLast(release)
        }

        @Suppress("UNCHECKED_CAST")
        private fun expandPins(release: Release) {
            if (!registry.isPortable(release.family)) return
            val promotable = reader(release.family) as PromotableFamily<Any>
            val storage = promotable.storage ?: return
            val definition = read { storage.readReleased(scope, ScopedObjectKey(scope, release.key), release.version) } ?: return
            read { promotable.declaredPins(scope, definition) }.forEach { pin ->
                meter.unit()
                if (!registry.isPortable(pin.family)) return@forEach
                val target = reader(pin.family).storage ?: return@forEach
                val key = pin.directKey ?: read { target.resolvePinTarget(scope, pin.lookupKey)?.key } ?: return@forEach
                reach(pin.family, key, pin.version)
            }
        }

        private fun reader(family: FamilyKey): PromotableFamily<*> = builtInReaders?.get(family) ?: registry.requirePortable(family)

        /** Refreshes the transaction's timeout for readers that use a plain template and checks the deadline after the call. */
        private fun <T> read(block: () -> T): T {
            meter.unit()
            meter.check()
            bound.ceiling.reapply()
            return block().also { meter.check() }
        }
    }
}

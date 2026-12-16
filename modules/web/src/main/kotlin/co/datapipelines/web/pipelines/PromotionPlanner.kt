package co.datapipelines.web.pipelines

import co.datapipelines.application.endpoints.ApiRoute
import co.datapipelines.application.endpoints.EndpointRouteKey
import co.datapipelines.application.promotion.BuiltInPromotableFamilies
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.DeadlineExceeded
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.GraphSnapshot
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.PromotableFamilyDescriptor
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.dependencies.TransferClassification
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.release.ReadProgress
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.pipeline.release.StoredReleaseRow
import co.datapipelines.pipeline.release.Utf8Bytes
import co.datapipelines.web.api.ApiErrors
import co.datapipelines.web.api.ApiException
import co.datapipelines.web.pipelines.PromotionPlanDeadline.Phase
import java.util.UUID

/** The plan of one press (promotion-tree-walk R3, frozen by #523 §B): steps in send order. */
data class PromotionPlan(
    val steps: List<PlannedStep>,
) {
    /** The number of (object, release) pairs the plan sends. */
    val plannedReleases: Int get() = steps.sumOf { it.releases.size }
}

/** One step: ONE object, or the objects of one permitted same-family group (R3, O17). */
data class PlannedStep(
    val family: FamilyKey,
    val objects: List<PlannedObject>,
    val releases: List<PlannedRelease>,
)

/** An object of a step: its promotion identity, logical name, and ordered logical key components. */
data class PlannedObject(
    val id: String,
    val name: String,
    val keyComponents: List<String> = listOf(id),
)

/** One planned release of the object [id]: its number, its stored hash, the name it bears, and what it pins. */
data class PlannedRelease(
    val id: String,
    val version: Int,
    val bodyHash: String,
    val name: String,
    val pins: List<PlannedPin>,
)

/** One pin of a release: [key] is the body's lookup key, [id] its promotion identity, [version] and [bodyHash] on source. */
data class PlannedPin(
    val family: FamilyKey,
    val key: String,
    val version: Int,
    val id: String,
    val bodyHash: String,
)

/**
 * Legacy compatibility projection for the six built-in System promotion families plus registry-backed helpers for
 * dynamic registered families (P01a #1290 A1/A3). No extension family needs an entry in [ALL] or [ReleaseFamily].
 */
object PromotionFamilies {
    val RANKED: List<FamilyKey> =
        listOf(FamilyKey.TEMPLATE, FamilyKey.PARAMETER_SET, FamilyKey.PIPELINE, FamilyKey.VISUALIZATION, FamilyKey.DASHBOARD)

    /** Compatibility list of the six built-in portable System families in rank order. */
    val ALL: List<FamilyKey> = RANKED + FamilyKey.API_ENDPOINT

    private val BUILT_IN_BY_KEY: Map<FamilyKey, PromotableFamilyDescriptor> =
        BuiltInPromotableFamilies.ALL.associateBy { it.key }

    fun descriptorOf(
        family: FamilyKey,
        registry: PromotableFamilyRegistry? = null,
    ): PromotableFamilyDescriptor? = registry?.descriptor(family) ?: BUILT_IN_BY_KEY[family]

    fun rank(
        family: FamilyKey,
        registry: PromotableFamilyRegistry? = null,
    ): Int {
        val desc = descriptorOf(family, registry)
        if (desc != null) return desc.rank
        throw IllegalArgumentException("not a promotion family: $family")
    }

    fun rankOrDefault(
        family: FamilyKey,
        registry: PromotableFamilyRegistry? = null,
    ): Int = descriptorOf(family, registry)?.rank ?: UNKNOWN_FAMILY_RANK

    fun errorPrefix(
        family: FamilyKey,
        registry: PromotableFamilyRegistry? = null,
    ): String = descriptorOf(family, registry)?.errorPrefix ?: family.wire

    fun releaseFamily(family: FamilyKey): ReleaseFamily = ReleaseFamily.entries.single { it.wire == family.wire }

    fun releaseCode(
        family: FamilyKey,
        refusal: co.datapipelines.pipeline.release.ReleaseRefusal,
        registry: PromotableFamilyRegistry? = null,
    ): String = "${errorPrefix(family, registry)}.release.${refusal.wire}"

    /** Legacy six-field wire arm name for built-in families; confined to the compatibility wire bridge. */
    fun arm(family: FamilyKey): String =
        when (family) {
            FamilyKey.TEMPLATE -> "templates"
            FamilyKey.PARAMETER_SET -> "parameter_sets"
            FamilyKey.PIPELINE -> "pipelines"
            FamilyKey.VISUALIZATION -> "visualizations"
            FamilyKey.DASHBOARD -> "dashboards"
            FamilyKey.API_ENDPOINT -> "endpoints"
            else -> throw IllegalArgumentException("not a legacy wire promotion family: $family")
        }

    /** The family's refusal of a stored number holding other content, from its declaration. */
    fun conflictCode(
        family: FamilyKey,
        registry: PromotableFamilyRegistry? = null,
    ): String = requireNotNull(descriptorOf(family, registry)) { "not a promotion family: $family" }.conflictCode()

    fun notFound(
        family: FamilyKey,
        name: String,
        registry: PromotableFamilyRegistry? = null,
    ): ApiException =
        when (family) {
            FamilyKey.TEMPLATE -> {
                ApiErrors.templateNotFound(name)
            }

            FamilyKey.PARAMETER_SET -> {
                ApiErrors.parameterNotFound(name)
            }

            FamilyKey.PIPELINE -> {
                ApiErrors.pipelineNotFound(name)
            }

            FamilyKey.VISUALIZATION -> {
                ApiErrors.visualizationNotFound(name)
            }

            FamilyKey.DASHBOARD -> {
                ApiErrors.dashboardNotFound(name)
            }

            FamilyKey.API_ENDPOINT -> {
                ApiErrors.endpointNotFound(name)
            }

            else -> {
                val desc = descriptorOf(family, registry)
                val code = desc?.notFoundErrorCode ?: "${errorPrefix(family, registry)}.not_found"
                val label = desc?.label ?: family.wire
                ApiException(code, "$label '$name' not found.", mapOf("id" to name))
            }
        }

    /** Text as UTF-8 bytes, unsigned, byte by byte: the one string order of promotion (§A), never a collator. */
    val BYTES: Comparator<String> = Utf8Bytes

    private const val UNKNOWN_FAMILY_RANK = Int.MAX_VALUE
}

/**
 * Total deterministic object ordering key (§A, P01a #1290 A2):
 * family [rank], then composite unsigned UTF-8 key components (for `api_endpoint` `(path, method)` and composite-key
 * extensions) or `(name, id)` in unsigned UTF-8 byte order (preserving UUID family ordering).
 */
data class PromotionObjectKey(
    val family: FamilyKey,
    val name: String,
    val id: String,
    val route: ApiRoute? = null,
    val rank: Int = PromotionFamilies.rankOrDefault(family),
    val keyComponents: List<String> = route?.let { listOf(it.path, it.method) } ?: listOf(id),
) : Comparable<PromotionObjectKey> {
    override fun compareTo(other: PromotionObjectKey): Int = ORDER.compare(this, other)

    companion object {
        val ORDER: Comparator<PromotionObjectKey> =
            compareBy<PromotionObjectKey> { it.rank }
                .then { a, b ->
                    when {
                        a.route != null && b.route != null -> {
                            ApiRoute.ORDER.compare(a.route, b.route)
                        }

                        a.keyComponents.size > 1 || b.keyComponents.size > 1 -> {
                            LogicalObjectKey(a.keyComponents).compareTo(LogicalObjectKey(b.keyComponents))
                        }

                        else -> {
                            0
                        }
                    }
                }.thenComparing({ it.name }, PromotionFamilies.BYTES)
                .thenComparing({ it.id }, PromotionFamilies.BYTES)
    }
}

/** A listed row of §E (R2a): an object whose N is above T and whose source pointer names a release. */
data class PromotionRow(
    val family: FamilyKey,
    val id: String,
    val name: String,
    val displayName: String,
    val newest: Int,
    val target: Int,
    val route: ApiRoute? = null,
    val keyComponents: List<String> = route?.let { listOf(it.path, it.method) } ?: listOf(id),
)

/** One RELEASED version of a source object: its number, its stored hash and the name that release bears. */
data class SourceRelease(
    val version: Int,
    val bodyHash: String,
    val name: String,
)

/** What the planner reads of the SOURCE (§B). */
interface PromotionSource {
    fun exists(
        family: FamilyKey,
        name: String,
        deadline: Deadline,
    ): Boolean

    fun releases(
        family: FamilyKey,
        id: String,
        deadline: Deadline,
        progress: ReadProgress = ReadProgress.NONE,
    ): List<SourceRelease>

    fun snapshot(
        family: FamilyKey,
        key: String,
        version: Int,
        deadline: Deadline,
    ): GraphSnapshot
}

/**
 * The PURE planner of one press (promotion-tree-walk R2–R4, R4a, R11; #523 §B; #1290 P01a A3):
 * resolves families, ordering ranks, grouping policies and target comparisons from [registry] and family-keyed
 * [TargetInventoryProjection] rather than hardcoded six-family lists or wire fields.
 */
class PromotionPlanner(
    private val maxPlanVersions: Int,
    private val planDeadlineSeconds: Int,
    private val observer: PromotionPlanDeadline.Observer = PromotionPlanDeadline.Observer.NONE,
    private val registry: PromotableFamilyRegistry? = null,
) {
    /** Family-keyed planning input (§B, P01a A3). */
    data class Input(
        val workspaceId: UUID,
        val lensed: Boolean,
        val selection: Map<FamilyKey, List<String>>,
        val rows: Map<FamilyKey, List<PromotionRow>>,
        val projection: Map<FamilyKey, List<StoredReleaseRow>>,
        val target: TargetInventoryProjection,
        val source: PromotionSource,
        val deadline: Deadline,
    ) {
        /** Compatibility constructor accepting legacy [PromotionWire.Inventory] through [PromotionWireBridge]. */
        constructor(
            workspaceId: UUID,
            lensed: Boolean,
            selection: Map<FamilyKey, List<String>>,
            rows: Map<FamilyKey, List<PromotionRow>>,
            projection: Map<FamilyKey, List<StoredReleaseRow>>,
            inventory: PromotionWire.Inventory,
            source: PromotionSource,
            deadline: Deadline,
        ) : this(
            workspaceId = workspaceId,
            lensed = lensed,
            selection = selection,
            rows = rows,
            projection = projection,
            target = PromotionWireBridge.fromWire(inventory),
            source = source,
            deadline = deadline,
        )
    }

    /** R4.1 — the target's posture, from target projection alone. */
    fun checkPosture(
        target: TargetInventoryProjection,
        selection: Map<FamilyKey, List<String>> = emptyMap(),
    ) = checkPosture(target.authoringEnabled, target.promotionSteps, selection)

    /** The same refusals from the target's two posture values alone: no inventory row is read or converted for them. */
    @Suppress("ThrowsCount") // one refusal per posture rule, in R4.1's order
    fun checkPosture(
        authoringEnabled: Boolean,
        steps: Int?,
        selection: Map<FamilyKey, List<String>>,
    ) {
        if (authoringEnabled) throw PromotionRefusals.targetIsAuthoring()
        if (steps == null || steps < 1) throw PromotionRefusals.stepsUnsupported(required = 1, reported = steps)
        if (selection[FamilyKey.API_ENDPOINT].orEmpty().isNotEmpty() && steps < PromotionWire.API_PROMOTION_STEPS) {
            throw PromotionRefusals.stepsUnsupported(required = PromotionWire.API_PROMOTION_STEPS, reported = steps)
        }
    }

    /** Compatibility overload checking legacy [PromotionWire.Inventory]. */
    fun checkPosture(
        inventory: PromotionWire.Inventory,
        selection: Map<FamilyKey, List<String>> = emptyMap(),
    ) = checkPosture(inventory.authoringEnabled, inventory.promotionSteps, selection)

    fun deadlineOf(deadline: Deadline): PromotionPlanDeadline = PromotionPlanDeadline(deadline, planDeadlineSeconds, observer)

    fun plan(input: Input): PromotionPlan {
        val clock = deadlineOf(input.deadline)
        return withinDeadline(clock) {
            val roots = selected(input, clock)
            clock.check()
            val walk = PromotionPlanWalk(input, maxPlanVersions, clock, registry)
            walk.plan(roots)
            clock.check()
            val offenders = walk.offenders()
            clock.check()
            if (offenders.isNotEmpty()) throw clock.completed(PromotionRefusals.offenders(offenders, clock))
            val steps = PromotionOrder.steps(walk.planned(), clock, registry)
            clock.check()
            PromotionPlan(steps)
        }
    }

    fun <T> withinDeadline(
        clock: PromotionPlanDeadline,
        phase: () -> T,
    ): T {
        clock.check()
        val value =
            try {
                phase()
            } catch (expired: DeadlineExceeded) {
                throw clock.refusal(expired)
            }
        clock.check()
        return value
    }

    /** R4.2 — each ticked name, refusing unregistered or LOCAL_ONLY families explicitly before reading source rows. */
    private fun selected(
        input: Input,
        clock: PromotionPlanDeadline,
    ): List<PromotionRow> {
        val roots = ArrayList<PromotionRow>()
        val failures = ArrayList<NameOffender>()
        input.selection.forEach { (family, names) ->
            if (names.isEmpty()) return@forEach
            val desc = PromotionFamilies.descriptorOf(family, registry)
            if (desc == null || desc.classification != TransferClassification.PORTABLE) {
                throw ApiException(
                    PipelineErrorCodes.Versioning.PROMOTION_STEPS_UNSUPPORTED,
                    "Family '${family.wire}' is not portable and cannot be selected for promotion.",
                    linkedMapOf("family" to family.wire),
                )
            }
            // By name and by id: two composite keys may read alike as a name, never as their encoded key. A name wins.
            val byName = HashMap<String, PromotionRow>()
            input.rows[family].orEmpty().forEach { row ->
                clock.tick(Phase.SELECTION)
                byName.putIfAbsent(row.id, row)
            }
            input.rows[family].orEmpty().forEach { row ->
                clock.tick(Phase.SELECTION)
                byName[row.name] = row
            }
            val seen = HashSet<String>()
            names.forEach { name ->
                clock.tick(Phase.SELECTION)
                if (!seen.add(name)) return@forEach
                val row = byName[name]
                when {
                    row != null -> roots += row
                    input.lensed -> failures += NameOffender.absent(family, name, registry)
                    else -> failures += classify(input, family, name, clock)
                }
            }
        }
        if (failures.isNotEmpty()) {
            clock.check()
            throw clock.completed(PromotionRefusals.names(failures, clock, registry))
        }
        return roots
    }

    private fun classify(
        input: Input,
        family: FamilyKey,
        name: String,
        clock: PromotionPlanDeadline,
    ): NameOffender {
        val stored =
            input.projection[family].orEmpty().firstOrNull {
                clock.tick(Phase.SELECTION)
                it.name == name
            }
        if (stored == null) {
            val exists = input.source.exists(family, name, input.deadline)
            return if (exists) NameOffender.notReleased(family, name) else NameOffender.absent(family, name, registry)
        }
        if (stored.pointer != StoredReleaseRow.POINTER_RELEASE) return NameOffender.notReleased(family, name)
        val key = LogicalObjectKey(stored.keyComponents)
        val target =
            targetVersion(input.target, family, key, stored.id, clock, Phase.SELECTION)
        return NameOffender.notNewer(family, name, target)
    }

    companion object {
        /** T(X) by logical key against a neutral [TargetInventoryProjection]. */
        fun targetVersion(
            target: TargetInventoryProjection,
            family: FamilyKey,
            key: LogicalObjectKey,
            legacyId: String,
            clock: PromotionPlanDeadline = PromotionPlanDeadline.UNBOUNDED,
            phase: Phase = Phase.ROWS,
        ): Int =
            (target.findByKey(family, key, clock, phase) ?: target.findByLegacyId(family, legacyId, clock, phase))
                ?.newestVersion ?: 0

        /** Compatibility overload over legacy [PromotionWire.Inventory]. */
        fun targetVersion(
            inventory: PromotionWire.Inventory,
            family: FamilyKey,
            id: String,
            clock: PromotionPlanDeadline = PromotionPlanDeadline.UNBOUNDED,
            phase: Phase = Phase.ROWS,
            route: ApiRoute? = null,
        ): Int {
            if (family == FamilyKey.API_ENDPOINT) {
                val apiRoute = requireNotNull(route) { "an API's T is found by its route" }
                return targetEndpoint(inventory, apiRoute, clock, phase)?.newestVersion ?: 0
            }
            return PromotionStoredReleases
                .targetRows(inventory, family)
                .orEmpty()
                .firstOrNull {
                    clock.tick(phase)
                    it.id == id
                }?.newestVersion ?: 0
        }

        fun targetEndpoint(
            inventory: PromotionWire.Inventory,
            route: ApiRoute,
            clock: PromotionPlanDeadline = PromotionPlanDeadline.UNBOUNDED,
            phase: Phase = Phase.ROWS,
        ): PromotionWire.StoredEndpointRelease? =
            PromotionStoredReleases.targetEndpointRows(inventory).orEmpty().firstOrNull {
                clock.tick(phase)
                it.path == route.path && it.method == route.method
            }

        internal fun submittedRoute(
            family: FamilyKey,
            name: String,
        ): ApiRoute? =
            if (family == FamilyKey.API_ENDPOINT) {
                EndpointRouteKey.parse(name)?.let { ApiRoute(it.path, it.method.name) }
            } else {
                null
            }
    }
}

/** One R4.2 failure: the category and the submitted name; `target_version` only on a `not_newer` row. */
data class NameOffender(
    val category: String,
    val family: FamilyKey,
    val name: String,
    val code: String,
    val message: String,
    val targetVersion: Int? = null,
) {
    companion object {
        fun absent(
            family: FamilyKey,
            name: String,
            registry: PromotableFamilyRegistry? = null,
        ): NameOffender {
            val refusal = PromotionFamilies.notFound(family, name, registry)
            return NameOffender("absent", family, name, refusal.code, refusal.message.orEmpty())
        }

        fun notReleased(
            family: FamilyKey,
            name: String,
        ) = NameOffender(
            "not_released",
            family,
            name,
            PipelineErrorCodes.Versioning.PROMOTION_NOT_RELEASED,
            "'$name' has no released version this server serves; only a released current version can be promoted.",
        )

        fun notNewer(
            family: FamilyKey,
            name: String,
            target: Int,
        ) = NameOffender(
            "not_newer",
            family,
            name,
            PipelineErrorCodes.Versioning.PROMOTION_NOT_NEWER,
            "'$name' has no released version above version $target, the newest one the promotion target stores.",
            target,
        )
    }
}

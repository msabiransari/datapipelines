package co.datapipelines.web.pipelines

import co.datapipelines.application.checks.PipelineCheckRunner
import co.datapipelines.application.dependencies.dashboard.DashboardReleaseProvider
import co.datapipelines.application.dependencies.parameterset.ParameterSetReleaseProvider
import co.datapipelines.application.dependencies.template.TemplateReleaseProvider
import co.datapipelines.application.dependencies.visualization.VisualizationReleaseProvider
import co.datapipelines.application.lake.LakePromotionCheck
import co.datapipelines.application.lake.ScannedVersion
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.PromotableFamily
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.parameters.ParameterSetExport
import co.datapipelines.parameters.ParameterSetRepository
import co.datapipelines.parameters.ParameterSetService
import co.datapipelines.pipeline.CheckRunVerdict
import co.datapipelines.pipeline.CheckRunVia
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineResolver
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.release.PipelineDependencySource
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.pipeline.release.ReleaseNodeIdentity
import co.datapipelines.pipeline.release.StepObject
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.visualization.ArtifactExport
import co.datapipelines.visualization.ArtifactImportReleaseRules
import co.datapipelines.visualization.ArtifactStepImport
import co.datapipelines.visualization.ArtifactTransferService
import co.datapipelines.visualization.DashboardBody
import co.datapipelines.visualization.DashboardDocument
import co.datapipelines.visualization.DashboardRepository
import co.datapipelines.visualization.DashboardService
import co.datapipelines.visualization.LookupPreparation
import co.datapipelines.visualization.VisualizationBody
import co.datapipelines.visualization.VisualizationDocument
import co.datapipelines.visualization.VisualizationRepository
import co.datapipelines.visualization.VisualizationService
import co.datapipelines.web.api.ApiException
import co.datapipelines.web.parameters.ParameterSetPromotion
import co.datapipelines.web.templates.TemplateImportService
import com.fasterxml.jackson.databind.JsonNode
import java.util.UUID

/** One pin as a body names it and as a `pins` row's three ordering members name it (§A, R7.2). */
data class StepPinKey(
    val family: FamilyKey,
    val key: String,
    val version: Int,
)

/**
 * One release of a step as its family read it (R7.2): the entry, the hash THIS deployment recomputed, the name the
 * release bears, the pins its body names (§M.1's code), the family's own read, and what the family's customer-data
 * check prepared for it outside the transaction (an ABSENT release only).
 */
data class StepItem(
    val entry: PromotionStepShape.Entry,
    val bodyHash: String,
    val name: String,
    val bodyPins: Set<StepPinKey>,
    val read: Any,
    val prepared: Any? = null,
) {
    val id: String get() = entry.id
    val version: Int get() = entry.version
}

/** A stored version row at an exact number, any status: what the classification reads. */
data class StepStoredVersion(
    val released: Boolean,
    val bodyHash: String,
)

/**
 * #523 (promotion-tree-walk R7) — what the receiver asks of ONE family to save a step. Every validation is the family's
 * own code, reached through its import service; the receiver orchestrates the order (§D) and owns no copy of a rule.
 */
@Suppress("TooManyFunctions") // one family's whole part in saving a step (§D's order); a split would scatter one family
interface PromotionStepPort {
    val family: FamilyKey

    /** R7.2 — the family's read of one entry (`pins` removed): its hash recomputed here, its name, its body's pins. */
    fun read(
        workspaceId: UUID,
        entry: PromotionStepShape.Entry,
    ): StepItem

    /** R7.4 — checks names across live rows; immutable-name families refuse rename. */
    fun checkNames(
        workspaceId: UUID,
        id: String,
        items: List<StepItem>,
    ) = Unit

    /** A4 — checks immutable-name rename against an already-staged logical name for the same identity. */
    fun checkStagedRename(
        workspaceId: UUID,
        id: String,
        existingStagedName: String,
        incomingName: String,
    ) = Unit

    /** The version row of [id] at [version], any status; null when no row holds that number. */
    fun storedVersion(
        workspaceId: UUID,
        id: String,
        version: Int,
    ): StepStoredVersion?

    /** The registry row of [id], null when the target does not store the object. */
    fun storedObject(
        workspaceId: UUID,
        id: String,
    ): StepObject?

    /** The promotion identity a pin's [key] resolves to here, the way the family's validator resolves it; null: none. */
    fun identityOf(
        workspaceId: UUID,
        key: String,
    ): String?

    /** The family's customer-data checks, OUTSIDE any transaction, for the ABSENT releases only (§D point 3). */
    fun precheck(
        workspaceId: UUID,
        absent: List<StepItem>,
        actor: UUID,
    ): List<StepItem> = absent

    /** A4 precheck variant receiving staged template payloads for promotion-only overlay validation. */
    fun precheckWithStaged(
        workspaceId: UUID,
        absent: List<StepItem>,
        actor: UUID,
        stagedTemplates: List<JsonNode>,
    ): List<StepItem> = precheck(workspaceId, absent, actor)

    /** R7.4 (ii-a) — the object's registry row before the third pass, under [highest]'s name. True when created. */
    fun prepareRow(
        workspaceId: UUID,
        highest: StepItem,
        stored: Boolean,
        actor: UUID,
    ): Boolean

    /** R7.4 (iii) — the family's own import validation and ONE version row, in the caller's transaction. */
    fun land(
        workspaceId: UUID,
        item: StepItem,
        actor: UUID,
    )

    /** A4 staging validation before inserting into `promotion_staged_version`; no runtime table writes or cache invalidation. */
    fun validateForStaging(
        workspaceId: UUID,
        item: StepItem,
        stagedPipelines: PipelineResolver? = null,
        stagingValidation: PromotionStagingValidation? = null,
        registry: PromotableFamilyRegistry? = null,
    ) = Unit

    /** The family's own conflict answer for [item] against the row stored at its number. */
    fun conflict(
        workspaceId: UUID,
        item: StepItem,
    ): RuntimeException

    /** O13 — the pointer to [highest], only when the object has none. True when it was set. */
    fun setPointer(
        workspaceId: UUID,
        highest: StepItem,
    ): Boolean

    /** #778/#791 — an ADDED release as the lake check reads it; null for a family that writes no lake table. */
    fun landed(
        workspaceId: UUID,
        item: StepItem,
    ): LakePromotionCheck.Landed? = null

    /**
     * level 2 — the rows the family locks under the guard BEFORE the second classification (R7.4 (ii)), so an insert never
     * meets a stored number. Nothing for a family whose import locks its own rows.
     */
    fun lockForSave(
        workspaceId: UUID,
        ids: Collection<String>,
    ) = Unit

    /**
     * level 2 — the family's OWN missing-dependency refusal for [item]'s [pin] (R7.4 (iii) (b)); null: the receiver's shared
     * one, the pinning family's `dependency_not_released`.
     */
    fun missingDependency(
        item: StepItem,
        pin: PlannedPin,
    ): RuntimeException? = null

    /** level 2 (R9) — the two numbers of an object this step CREATED; null for a family that answers none. */
    fun keyCount(
        workspaceId: UUID,
        item: StepItem,
    ): KeyCount? = null
}

/** level 2 (R9) — how many keys can call a created API now, and at how many deciding folders they are bound. */
data class KeyCount(
    val callableKeys: Int,
    val boundNodes: Int,
)

/** Step ports keyed by registered portable family; admits built-in and explicitly declared extension ports alike. */
class PromotionStepFamilies(
    ports: List<PromotionStepPort>,
    expectedFamilies: Set<FamilyKey> = PromotionFamilies.ALL.toSet(),
    /** The families these ports were validated against; null only in a directly built test over the six built-in ports. */
    val registry: PromotableFamilyRegistry? = null,
) {
    private val byFamily: Map<FamilyKey, PromotionStepPort>

    init {
        val duplicates = ports.groupBy { it.family }.filterValues { it.size > 1 }.keys
        require(duplicates.isEmpty()) { "duplicate promotion step port: ${duplicates.joinToString { it.wire }}" }
        byFamily = ports.associateBy { it.family }
        require(byFamily.keys == expectedFamilies) {
            "one port per portable promotion family: expected $expectedFamilies, got ${byFamily.keys}"
        }
    }

    val families: Set<FamilyKey> get() = byFamily.keys

    fun of(family: FamilyKey): PromotionStepPort = byFamily.getValue(family)

    companion object {
        /**
         * The receiver's ports for exactly [registry]'s portable families: each of [adapters] is one family's own, a family
         * without one is served by its storage port ([PromotableFamilyStepPort]). An adapter for a family the registry does
         * not hold, and a legacy-wire family without its adapter, refuse startup.
         */
        fun assemble(
            adapters: List<PromotionWebFamilyAdapter>,
            registry: PromotableFamilyRegistry,
        ): PromotionStepFamilies {
            val adapted = adapters.mapTo(LinkedHashSet()) { it.family }
            val stray = adapted.filterNot(registry::isPortable)
            require(stray.isEmpty()) { "web adapter for an unregistered portable family: ${stray.joinToString { it.wire }}" }
            val generic = registry.portable.filter { it.descriptor.key !in adapted }.map { portFor(it) }
            return PromotionStepFamilies(adapters.map { it.port } + generic, registry.portableKeys.toSet(), registry)
        }

        /** Builds a generic [PromotionStepPort] over any [PromotableFamily] backed by `StandardVersionedAdapter`. */
        fun <T : Any> portFor(promotable: PromotableFamily<T>): PromotableFamilyStepPort<T> = PromotableFamilyStepPort(promotable)

        /** The level-1 family of a [ReleaseFamily] a body pins. */
        fun familyOf(family: ReleaseFamily): FamilyKey = PromotionFamilies.ALL.single { it.wire == family.wire }

        /** §M.1's identities as the receiver compares them with a step's `pins` rows. */
        fun keysOf(identities: List<ReleaseNodeIdentity>): Set<StepPinKey> =
            identities.map { StepPinKey(familyOf(it.family), it.entityId, it.version) }.toSet()

        /** A canonical UUID, or null: an id no UUID family minted is stored nowhere here. */
        fun uuidOf(id: String): UUID? = id.takeIf(PromotionStepShape::canonicalUuid)?.let(UUID::fromString)
    }
}

/**
 * One built-in family's contribution to the web layer (#1290 P01a A3): its receiver [port], and the members its LEGACY wire
 * entry carries beside the codec document ([legacyEntry]; null where the document is the whole entry).
 */
class PromotionWebFamilyAdapter(
    val port: PromotionStepPort,
    val legacyEntry: (workspaceId: UUID, release: PlannedRelease) -> JsonNode? = { _, _ -> null },
) {
    val family: FamilyKey get() = port.family
}

/** The template family's step: id = the template's NAME. */
class TemplateStepPort(
    private val imports: TemplateImportService,
    private val templates: TemplateRepository,
) : PromotionStepPort {
    override val family = FamilyKey.TEMPLATE

    private fun StepItem.release() = read as TemplateImportService.StepRelease

    override fun read(
        workspaceId: UUID,
        entry: PromotionStepShape.Entry,
    ): StepItem {
        val release = imports.readStepEntry(entry.body)
        val pins = TemplateReleaseProvider.importsOf(workspaceId, release.draft.imports).map { it.first }
        return StepItem(entry, release.bodyHash, release.id, PromotionStepFamilies.keysOf(pins), release)
    }

    override fun storedVersion(
        workspaceId: UUID,
        id: String,
        version: Int,
    ) = templates.findVersionDetail(workspaceId, id, version)?.let {
        StepStoredVersion(it.status == PipelineVersionStatus.RELEASED, it.bodyHash)
    }

    override fun storedObject(
        workspaceId: UUID,
        id: String,
    ) = templates.findStepObject(workspaceId, id)

    override fun identityOf(
        workspaceId: UUID,
        key: String,
    ) = key.takeIf { templates.existsId(workspaceId, it) }

    override fun prepareRow(
        workspaceId: UUID,
        highest: StepItem,
        stored: Boolean,
        actor: UUID,
    ): Boolean {
        if (stored) return false
        imports.prepareStepRow(workspaceId, highest.release(), actor)
        return true
    }

    override fun land(
        workspaceId: UUID,
        item: StepItem,
        actor: UUID,
    ) = imports.landStepRelease(workspaceId, item.release(), actor)

    override fun validateForStaging(
        workspaceId: UUID,
        item: StepItem,
        stagedPipelines: PipelineResolver?,
        stagingValidation: PromotionStagingValidation?,
        registry: PromotableFamilyRegistry?,
    ) {
        if (stagingValidation != null && registry != null) {
            stagingValidation.validateTemplate(workspaceId, registry, imports, item.release())
        }
    }

    override fun conflict(
        workspaceId: UUID,
        item: StepItem,
    ) = imports.stepConflict(workspaceId, item.release())

    override fun setPointer(
        workspaceId: UUID,
        highest: StepItem,
    ) = imports.setStepPointer(workspaceId, highest.release())
}

/** The pipeline family's step: its release checks run outside the transaction (140 §10.5), unpersisted. */
class PipelineStepPort(
    private val imports: PipelineImportService,
    private val pipelines: PipelineRepository,
    private val checkRunner: PipelineCheckRunner,
) : PromotionStepPort {
    override val family = FamilyKey.PIPELINE

    private fun StepItem.release() = read as PipelineImportService.StepRelease

    override fun read(
        workspaceId: UUID,
        entry: PromotionStepShape.Entry,
    ): StepItem {
        val release = imports.readStepEntry(entry.body)
        val pins = PipelineDependencySource.pinsOf(workspaceId, release.pipeline).map { it.target }
        return StepItem(entry, release.bodyHash, release.pipeline.name, PromotionStepFamilies.keysOf(pins), release)
    }

    override fun storedVersion(
        workspaceId: UUID,
        id: String,
        version: Int,
    ) = PromotionStepFamilies.uuidOf(id)?.let { uuid ->
        pipelines.findVersionDetail(workspaceId, uuid, version)?.let {
            StepStoredVersion(it.status == PipelineVersionStatus.RELEASED, it.bodyHash)
        }
    }

    override fun storedObject(
        workspaceId: UUID,
        id: String,
    ) = PromotionStepFamilies.uuidOf(id)?.let { pipelines.findByIdAnyStatus(workspaceId, it) }?.let { StepObject(it.currentVersion) }

    override fun identityOf(
        workspaceId: UUID,
        key: String,
    ) = pipelines.findByNameAnyStatus(workspaceId, key)?.id?.toString()

    /**
     * The 140 gate, for each ABSENT release whose body declares `checks[]`: a fresh, unpersisted run on THIS deployment's
     * datasources, outside the transaction (a probe opens a customer connection, which `ConnectionLease` refuses inside
     * a metadata transaction). Any verdict other than pass refuses the step with `pipeline.check.failed`.
     */
    override fun precheck(
        workspaceId: UUID,
        absent: List<StepItem>,
        actor: UUID,
    ): List<StepItem> {
        absent.forEach { item ->
            val release = item.release()
            imports.requireStepResultPolicy(workspaceId, release)
            val pipeline = release.pipeline
            if (pipeline.checks.isEmpty()) return@forEach
            val outcomes =
                checkRunner.run(
                    workspaceId = workspaceId,
                    // Inert for an unpersisted run — no row is written to key on it.
                    pipelineId = UUID(0L, 0L),
                    version = item.version,
                    pipeline = pipeline,
                    parameters = emptyMap(),
                    via = CheckRunVia.RELEASE,
                    actor = actor,
                    persist = false,
                )
            val failing = outcomes.filter { it.verdict != CheckRunVerdict.PASS }
            if (failing.isNotEmpty()) {
                throw ApiException(
                    PipelineErrorCodes.Check.FAILED,
                    "Promotion refused: pipeline '${pipeline.name}' carries release checks and " +
                        "${failing.size} of ${outcomes.size} did not pass on this deployment's datasources.",
                    mapOf(
                        "pipeline" to pipeline.name,
                        "checks" to
                            failing.map { outcome ->
                                mapOf(
                                    "check_id" to outcome.checkId,
                                    "name" to outcome.name,
                                    "observed" to outcome.observed,
                                    "verdict" to outcome.verdict.wire,
                                    "message" to outcome.message,
                                )
                            },
                    ),
                )
            }
        }
        return absent
    }

    override fun prepareRow(
        workspaceId: UUID,
        highest: StepItem,
        stored: Boolean,
        actor: UUID,
    ) = imports.prepareStepRow(workspaceId, highest.release(), stored, actor)

    override fun land(
        workspaceId: UUID,
        item: StepItem,
        actor: UUID,
    ) = imports.landStepRelease(workspaceId, item.release(), actor)

    override fun validateForStaging(
        workspaceId: UUID,
        item: StepItem,
        stagedPipelines: PipelineResolver?,
        stagingValidation: PromotionStagingValidation?,
        registry: PromotableFamilyRegistry?,
    ) {
        if (stagingValidation != null && registry != null) {
            stagingValidation.validatePipeline(workspaceId, registry, imports, item.release())
        }
    }

    override fun conflict(
        workspaceId: UUID,
        item: StepItem,
    ) = imports.stepConflict(workspaceId, item.release())

    override fun setPointer(
        workspaceId: UUID,
        highest: StepItem,
    ): Boolean {
        val release = highest.release()
        return pipelines.setStepPointer(
            workspaceId,
            release.id,
            release.version,
            release.pipeline.displayName,
            release.pipeline.description,
        )
    }

    override fun landed(
        workspaceId: UUID,
        item: StepItem,
    ) = LakePromotionCheck.Landed(ScannedVersion(workspaceId, ReleaseFamily.PIPELINE, item.release().id, item.version), item.name)
}

/** The parameter-set family's step: its §4 validation, probes included, runs OUTSIDE the transaction (#302, C36). */
class ParameterSetStepPort(
    private val promotion: ParameterSetPromotion,
    private val sets: ParameterSetService,
    private val repository: ParameterSetRepository,
) : PromotionStepPort {
    override val family = FamilyKey.PARAMETER_SET

    private fun StepItem.bound() = read as ParameterSetPromotion.Bound

    private fun StepItem.canonical() = (prepared as? ParameterSetPromotion.Validated)?.canonical ?: bound().body

    override fun read(
        workspaceId: UUID,
        entry: PromotionStepShape.Entry,
    ): StepItem {
        val bound = promotion.bind(entry.body)
        val hash = sets.stepHash(bound.body, bound.bodyHash)
        val pins = ParameterSetReleaseProvider.templatePins(workspaceId, bound.body).map { it.first }
        return StepItem(entry, hash, bound.name, PromotionStepFamilies.keysOf(pins), bound)
    }

    override fun checkNames(
        workspaceId: UUID,
        id: String,
        items: List<StepItem>,
    ) = sets.checkStepName(workspaceId, items.first().bound().id, items.map { it.name })

    override fun checkStagedRename(
        workspaceId: UUID,
        id: String,
        existingStagedName: String,
        incomingName: String,
    ) {
        if (existingStagedName != incomingName) {
            PromotionStepFamilies.uuidOf(id)?.let { uuid ->
                sets.checkStepName(workspaceId, uuid, listOf(existingStagedName, incomingName))
            }
        }
    }

    override fun storedVersion(
        workspaceId: UUID,
        id: String,
        version: Int,
    ) = PromotionStepFamilies.uuidOf(id)?.let { uuid ->
        repository.findVersionDetail(workspaceId, uuid, version)?.let {
            StepStoredVersion(it.status == PipelineVersionStatus.RELEASED, it.bodyHash)
        }
    }

    override fun storedObject(
        workspaceId: UUID,
        id: String,
    ) = PromotionStepFamilies.uuidOf(id)?.let { repository.findRecord(workspaceId, it) }?.let { StepObject(it.currentVersion) }

    override fun identityOf(
        workspaceId: UUID,
        key: String,
    ) = repository.findRecordByName(workspaceId, key)?.id?.toString()

    override fun precheck(
        workspaceId: UUID,
        absent: List<StepItem>,
        actor: UUID,
    ): List<StepItem> = precheckWithStaged(workspaceId, absent, actor, emptyList())

    override fun precheckWithStaged(
        workspaceId: UUID,
        absent: List<StepItem>,
        actor: UUID,
        stagedTemplates: List<JsonNode>,
    ): List<StepItem> {
        if (absent.isEmpty()) return absent
        val validated = promotion.validateBound(absent.map { it.bound() }, workspaceId, stagedTemplates)
        return absent.zip(validated) { item, done -> item.copy(prepared = done) }
    }

    private fun exportOf(item: StepItem): ParameterSetExport {
        val bound = item.bound()
        return ParameterSetExport(bound.id, bound.name, item.version, item.bodyHash, bound.releasedAt, item.canonical())
    }

    override fun prepareRow(
        workspaceId: UUID,
        highest: StepItem,
        stored: Boolean,
        actor: UUID,
    ): Boolean {
        if (stored) return false
        sets.prepareStepRow(workspaceId, exportOf(highest), actor)
        return true
    }

    override fun land(
        workspaceId: UUID,
        item: StepItem,
        actor: UUID,
    ) {
        sets.stepHash(item.canonical(), item.bodyHash)
        sets.landStepValidated(workspaceId, exportOf(item), actor)
    }

    override fun validateForStaging(
        workspaceId: UUID,
        item: StepItem,
        stagedPipelines: PipelineResolver?,
        stagingValidation: PromotionStagingValidation?,
        registry: PromotableFamilyRegistry?,
    ) {
        sets.stepHash(item.canonical(), item.bodyHash)
    }

    override fun conflict(
        workspaceId: UUID,
        item: StepItem,
    ) = sets.stepConflict(workspaceId, item.bound().id, item.version)

    override fun setPointer(
        workspaceId: UUID,
        highest: StepItem,
    ) = sets.setStepPointer(workspaceId, highest.bound().id, highest.version)

    override fun landed(
        workspaceId: UUID,
        item: StepItem,
    ) = LakePromotionCheck.Landed(ScannedVersion(workspaceId, ReleaseFamily.PARAMETER_SET, item.bound().id, item.version), item.name)
}

/**
 * A chart's or a dashboard's step over [ArtifactStepImport]: the family's bind (the reader), the release rules' judge
 * and the family service's `validateForImport`, all inside the transaction. No customer datasource is opened there: a
 * dashboard's lookup is tried before it ([DashboardStepPort.precheck], #1234).
 */
abstract class ArtifactStepPort<B : Any>(
    private val step: ArtifactStepImport<B>,
) : PromotionStepPort {
    @Suppress("UNCHECKED_CAST")
    protected fun StepItem.export() = read as ArtifactExport<B>

    /** The family's one entry bind (the reader). */
    protected abstract fun bind(entry: PromotionStepShape.Entry): ArtifactExport<B>

    /** The ids a body pins, by §M.1's code. */
    protected abstract fun pinsOf(
        workspaceId: UUID,
        body: B,
    ): List<ReleaseNodeIdentity>

    /** The release rules' judge, then the family's import validation of [item]; answers the validated body. */
    protected abstract fun validated(
        workspaceId: UUID,
        item: StepItem,
    ): B

    protected abstract fun findVersionDetail(
        workspaceId: UUID,
        id: UUID,
        version: Int,
    ): StepStoredVersion?

    protected abstract fun findRecord(
        workspaceId: UUID,
        id: UUID,
    ): StepObject?

    protected abstract fun findIdByName(
        workspaceId: UUID,
        name: String,
    ): UUID?

    override fun read(
        workspaceId: UUID,
        entry: PromotionStepShape.Entry,
    ): StepItem {
        val export = bind(entry)
        val hash = step.stepHash(export.body, export.bodyHash)
        return StepItem(entry, hash, export.name, PromotionStepFamilies.keysOf(pinsOf(workspaceId, export.body)), export)
    }

    override fun checkNames(
        workspaceId: UUID,
        id: String,
        items: List<StepItem>,
    ) = step.checkStepName(workspaceId, items.first().export().id, items.map { it.name })

    override fun checkStagedRename(
        workspaceId: UUID,
        id: String,
        existingStagedName: String,
        incomingName: String,
    ) {
        if (existingStagedName != incomingName) {
            PromotionStepFamilies.uuidOf(id)?.let { uuid ->
                step.checkStepName(workspaceId, uuid, listOf(existingStagedName, incomingName))
            }
        }
    }

    override fun storedVersion(
        workspaceId: UUID,
        id: String,
        version: Int,
    ) = PromotionStepFamilies.uuidOf(id)?.let { findVersionDetail(workspaceId, it, version) }

    override fun storedObject(
        workspaceId: UUID,
        id: String,
    ) = PromotionStepFamilies.uuidOf(id)?.let { findRecord(workspaceId, it) }

    override fun identityOf(
        workspaceId: UUID,
        key: String,
    ) = findIdByName(workspaceId, key)?.toString()

    override fun prepareRow(
        workspaceId: UUID,
        highest: StepItem,
        stored: Boolean,
        actor: UUID,
    ): Boolean {
        if (stored) return false
        val export = highest.export()
        step.prepareStepRow(workspaceId, export.id, export.name, export.body, actor)
        return true
    }

    override fun land(
        workspaceId: UUID,
        item: StepItem,
        actor: UUID,
    ) {
        val export = item.export()
        val body = validated(workspaceId, item)
        step.stepHash(body, item.bodyHash)
        step.landStep(workspaceId, export.id, item.version, body, export.releasedAt, actor)
    }

    override fun conflict(
        workspaceId: UUID,
        item: StepItem,
    ) = step.stepConflict(workspaceId, item.export().id, item.version)

    override fun setPointer(
        workspaceId: UUID,
        highest: StepItem,
    ) = step.setStepPointer(workspaceId, highest.export().id, highest.version)
}

/** The visualization family's step. */
class VisualizationStepPort(
    private val repository: VisualizationRepository,
    private val service: VisualizationService,
    private val transfer: ArtifactTransferService,
    private val releaseRules: ArtifactImportReleaseRules,
) : ArtifactStepPort<VisualizationBody>(ArtifactStepImport(repository)) {
    override val family = FamilyKey.VISUALIZATION

    override fun bind(entry: PromotionStepShape.Entry) = transfer.visualizationEntry(entry.body)

    override fun pinsOf(
        workspaceId: UUID,
        body: VisualizationBody,
    ) = listOfNotNull(VisualizationReleaseProvider.transformPin(workspaceId, body)?.first)

    override fun validated(
        workspaceId: UUID,
        item: StepItem,
    ): VisualizationBody {
        val export = item.export()
        releaseRules.judgeVisualization(workspaceId, export.body)
        return service.validateForImport(workspaceId, VisualizationDocument(export.name, export.body)).body
    }

    override fun validateForStaging(
        workspaceId: UUID,
        item: StepItem,
        stagedPipelines: PipelineResolver?,
        stagingValidation: PromotionStagingValidation?,
        registry: PromotableFamilyRegistry?,
    ) {
        if (stagingValidation != null && registry != null) {
            stagingValidation.validateVisualization(workspaceId, registry, service, item.export())
        }
    }

    override fun findVersionDetail(
        workspaceId: UUID,
        id: UUID,
        version: Int,
    ) = repository.findVersionDetail(workspaceId, id, version)?.let {
        StepStoredVersion(it.status == PipelineVersionStatus.RELEASED, it.bodyHash)
    }

    override fun findRecord(
        workspaceId: UUID,
        id: UUID,
    ) = repository.findRecord(workspaceId, id)?.let { StepObject(it.currentVersion) }

    override fun findIdByName(
        workspaceId: UUID,
        name: String,
    ) = repository.findRecordByName(workspaceId, name)?.id
}

/** The dashboard family's step. */
class DashboardStepPort(
    private val repository: DashboardRepository,
    private val service: DashboardService,
    private val transfer: ArtifactTransferService,
    private val releaseRules: ArtifactImportReleaseRules,
) : ArtifactStepPort<DashboardBody>(ArtifactStepImport(repository)) {
    override val family = FamilyKey.DASHBOARD

    override fun bind(entry: PromotionStepShape.Entry) = transfer.dashboardEntry(entry.body)

    override fun pinsOf(
        workspaceId: UUID,
        body: DashboardBody,
    ) = DashboardReleaseProvider.pinsOf(workspaceId, body).map { it.first }

    /** #1234 — each absent release's lookup, tried against this deployment's datasource before the step's transaction. */
    override fun precheck(
        workspaceId: UUID,
        absent: List<StepItem>,
        actor: UUID,
    ): List<StepItem> = absent.map { it.copy(prepared = service.prepareImportLookup(workspaceId, it.document())) }

    /** #1291 A4 — prepares absent dashboard lookups over promotion-only staged dependency overlays. */
    fun precheckWithStaging(
        workspaceId: UUID,
        absent: List<StepItem>,
        stagingValidation: PromotionStagingValidation,
        registry: PromotableFamilyRegistry,
    ): List<StepItem> =
        absent.map {
            it.copy(prepared = stagingValidation.prepareDashboardLookup(workspaceId, registry, service, it.export()))
        }

    override fun validated(
        workspaceId: UUID,
        item: StepItem,
    ): DashboardBody {
        val document = item.document()
        releaseRules.judgeDashboard(workspaceId, document.body)
        return service.validateForImport(workspaceId, document, item.prepared as? LookupPreparation).body
    }

    override fun validateForStaging(
        workspaceId: UUID,
        item: StepItem,
        stagedPipelines: PipelineResolver?,
        stagingValidation: PromotionStagingValidation?,
        registry: PromotableFamilyRegistry?,
    ) {
        if (stagingValidation != null && registry != null) {
            stagingValidation.validateDashboard(workspaceId, registry, service, item.export(), item.prepared as? LookupPreparation)
        }
    }

    private fun StepItem.document() = DashboardDocument(export().name, export().body)

    override fun findVersionDetail(
        workspaceId: UUID,
        id: UUID,
        version: Int,
    ) = repository.findVersionDetail(workspaceId, id, version)?.let {
        StepStoredVersion(it.status == PipelineVersionStatus.RELEASED, it.bodyHash)
    }

    override fun findRecord(
        workspaceId: UUID,
        id: UUID,
    ) = repository.findRecord(workspaceId, id)?.let { StepObject(it.currentVersion) }

    override fun findIdByName(
        workspaceId: UUID,
        name: String,
    ) = repository.findRecordByName(workspaceId, name)?.id
}

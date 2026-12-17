package co.datapipelines.visualization

import co.datapipelines.pipeline.AuthoringGuard
import co.datapipelines.pipeline.LifecycleBucket
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.pipeline.ValidationFailure
import co.datapipelines.pipeline.ValidationResult
import co.datapipelines.pipeline.WriteSurface
import co.datapipelines.pipeline.release.GuardedTransaction
import co.datapipelines.pipeline.release.ReleaseBounds
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.pipeline.release.ReleaseMutationGuard
import co.datapipelines.pipeline.release.ReleaseNodeIdentity
import co.datapipelines.pipeline.release.ReleasePlanRequest
import co.datapipelines.pipeline.release.RestoreDependencyGuard
import co.datapipelines.pipeline.release.RestoreRechecks
import co.datapipelines.pipeline.release.StagedVersionReservation
import co.datapipelines.typesystem.DatapipelinesException
import org.springframework.transaction.support.TransactionOperations
import java.util.UUID

/** What a dashboard release produced — the released version, and the visualization pins the cascade released with it. */
data class DashboardReleased(
    val version: ArtifactVersion<DashboardBody>,
    val visualizationsReleased: List<ArtifactRef>,
)

data class PreparedDashboardRelease(
    val draft: ArtifactVersion<DashboardBody>,
    val lookup: PreparedDashboardLookup?,
)

/**
 * The port [DashboardService.release] delegates to when the assembling layer wires one (#873 §C.1; the
 * `PipelineReleaseCoordination` mold): every dashboard release then runs through the shared release planner.
 */
fun interface DashboardReleaseCoordination {
    fun release(request: ArtifactReleaseRequest): DashboardReleased
}

/**
 * The dashboard aggregate's use cases (the spec's §3.2, §11.4, §12; D61) — [VisualizationService]'s twin. What is
 * the family's own:
 *
 * - **Release** (D61): the §3.2 rules re-run against the pinned dependencies' CURRENT state (a source no longer
 *   RELEASED or read-only is its validation code); the pinned set release RELEASED; every pinned visualization
 *   RELEASED — or, with `releasePinnedVisualizations`, a DRAFT pin released through [VisualizationService.release]
 *   (which runs ITS gate: until L4 installs the evidence gate, that refuses, so a dashboard pinning a draft
 *   visualization cannot be released yet). Anything else is `release.dependency_not_released` naming every
 *   dependency. Then ONE transaction: the visualization cascade, the dashboard's flip LAST — a stale hash rolls
 *   the cascade back. The visualizations' own template drafts are NOT cascaded by this consent (they need the
 *   visualization's own `releasePinnedTemplates`, the conservative reading of D61's "same consent flag").
 * - **Import** (§12): the rules against THIS deployment; a pin it lacks (`dependency_not_found`) is
 *   `import.missing_dependency` (the promotion order: pipelines, sets and visualizations first).
 * - **The writer guard** (#517, release-dependencies record §4.3): every write runs in one metadata transaction that
 *   acquires the workspace writer [guard] first; the validator's pin reads (metadata only, no egress) run under it, so
 *   a dependency cannot be discarded or purged between the pin check and the save.
 */
@Suppress("TooManyFunctions", "LongParameterList") // one façade over the aggregate's verb table; its ports are the constructor
class DashboardService(
    /** Module-internal (O3): the surfaces read through the lensed reads below, never through this. */
    internal val repository: DashboardRepository,
    private val validator: DashboardValidator,
    private val visualizations: VisualizationService,
    private val sets: ParameterSetFacts,
    authoring: AuthoringGuard,
    transactions: TransactionOperations = ArtifactLifecycle.DIRECT,
    newId: () -> UUID = UUID::randomUUID,
    /** #517 — the workspace writer guard; [ReleaseMutationGuard.NONE] in a directly constructed test. */
    private val guard: ReleaseMutationGuard = ReleaseMutationGuard.NONE,
    /**
     * #873 §C.1 — the shared release planner; when set, [release] delegates every request to it and the planner's
     * participant calls [releaseTarget], [prepareRelease] and [commitRelease]. Null in a directly constructed test.
     */
    private val coordination: DashboardReleaseCoordination? = null,
    /**
     * #873 §D.1 — the transitive restore recheck ([RestoreDependencyGuard.DIRECT_ONLY] in a directly constructed test)
     * and the blockers one restore refusal lists (`datapipelines.release.dependencies.max-blockers`, record §14).
     */
    private val restoreGuard: RestoreDependencyGuard = RestoreDependencyGuard.DIRECT_ONLY,
    private val maxBlockers: Int = ReleaseBounds.DEFAULT_MAX_BLOCKERS,
    internal val lookupPreparation: DashboardLookupPreparation = DashboardLookupPreparation.UNAVAILABLE,
    stagedReservation: StagedVersionReservation = StagedVersionReservation.NONE,
) {
    /** Repository-owned, lens-filtered navigation metadata only. */
    fun navigation(request: co.datapipelines.pipeline.NavigationRequest): List<co.datapipelines.pipeline.NavigationRow> =
        repository.navigation(request)

    private val lifecycle = ArtifactLifecycle(repository, authoring, transactions, newId, stagedReservation)

    /** [block] in one metadata transaction, the workspace writer guard acquired first (#517); the lifecycle's transactions join it. */
    private fun <T> guarded(
        workspaceId: UUID,
        block: () -> T,
    ): T = GuardedTransaction.run(lifecycle.transactions, guard, workspaceId, ReleaseFamily.DASHBOARD, block)

    // ---- writes ---------------------------------------------------------------------------------------

    fun create(
        workspaceId: UUID,
        document: DashboardDocument,
        actor: UUID,
        via: WriteSurface,
    ): ArtifactVersion<DashboardBody> {
        lifecycle.requireAuthoring()
        val lookup = prepareWriteLookup(workspaceId, document)
        return guarded(workspaceId) {
            val valid = validated(workspaceId, document)
            recheckWriteLookup(lookup)
            lifecycle.create(workspaceId, valid.name, valid.body, actor, via)
        }
    }

    fun write(
        workspaceId: UUID,
        id: UUID,
        document: DashboardDocument,
        expectedHash: String,
        actor: UUID,
        via: WriteSurface,
    ): ArtifactVersion<DashboardBody> {
        lifecycle.requireAuthoring()
        val lookup =
            prepareWriteLookup(workspaceId, document) {
                lifecycle.requireWriteBase(workspaceId, id, document.name, expectedHash)
            }
        return guarded(workspaceId) {
            val valid = validated(workspaceId, document)
            if (lookup != null) lifecycle.requireWriteBase(workspaceId, id, valid.name, expectedHash)
            recheckWriteLookup(lookup)
            lifecycle.write(workspaceId, id, valid.name, valid.body, expectedHash, actor, via)
        }
    }

    /** The §3.2 rules against the dependencies' current state, no write — `POST /{id}/validate`, `dashboards_validate`. */
    fun validate(
        workspaceId: UUID,
        document: DashboardDocument,
    ): ArtifactValidation<DashboardDocument> {
        val shape = validateDefinition(workspaceId, document)
        val lookup = document.body.endUserLookup ?: return shape
        if (shape is ArtifactValidation.Invalid) {
            if (shape.result.failures.size > ArtifactFailures.MAX_FAILURES) return shape
            return boundedLookupFailures(
                shape.result.failures + lookupPreparation.diagnostics(workspaceId, lookup, requireReleased = false),
            )
        }
        return when (val prepared = lookupPreparation.prepare(workspaceId, lookup, requireReleased = false)) {
            is LookupPreparation.Ready -> shape
            is LookupPreparation.Refused -> boundedLookupFailures(prepared.failures)
        }
    }

    /** Validates the definition's metadata without performing the lookup trial. */
    fun validateDefinition(
        workspaceId: UUID,
        document: DashboardDocument,
    ): ArtifactValidation<DashboardDocument> = validator.validate(workspaceId, document, requireReleasedSources = false)

    /** Adds diagnostics from the same lookup read to an existing validation verdict. */
    fun withLookupFailures(
        shape: ArtifactValidation<DashboardDocument>,
        failures: List<ValidationFailure>,
    ): ArtifactValidation<DashboardDocument> {
        if (failures.isEmpty()) return shape
        val existing = (shape as? ArtifactValidation.Invalid)?.result?.failures.orEmpty()
        if (existing.size > ArtifactFailures.MAX_FAILURES) return shape
        return boundedLookupFailures(existing + failures)
    }

    private fun boundedLookupFailures(failures: List<ValidationFailure>): ArtifactValidation.Invalid {
        val bounded = ArtifactFailures(DashboardErrorCodes.BODY_INVALID)
        failures.forEach { bounded.add(it.code, it.path, it.message, it.details) }
        return ArtifactValidation.Invalid(bounded.toResult())
    }

    private fun prepareWriteLookup(
        workspaceId: UUID,
        document: DashboardDocument,
        checkBase: () -> Unit = {},
    ): LookupPreparation? =
        document.body.endUserLookup?.let { lookup ->
            val shape = validator.validate(workspaceId, document, requireReleasedSources = false)
            if (shape is ArtifactValidation.Invalid) {
                val failures = shape.result.failures
                val result =
                    if (failures.size > ArtifactFailures.MAX_FAILURES) {
                        shape
                    } else {
                        boundedLookupFailures(failures + lookupPreparation.diagnostics(workspaceId, lookup, requireReleased = false))
                    }
                result.orThrow(DashboardErrorCodes.BODY_INVALID)
            }
            checkBase()
            lookupPreparation.prepare(workspaceId, lookup, requireReleased = false)
        }

    private fun recheckWriteLookup(lookup: LookupPreparation?) {
        when (lookup) {
            null -> Unit
            is LookupPreparation.Ready -> recheckLookup(lookup.prepared, requireReleased = false)
            is LookupPreparation.Refused -> refuseLookup(lookup.failures, importing = false)
        }
    }

    /**
     * #1124 D4(d) — whether [document] reads the end user (any pinned pipeline release declares `end_user_id`), judged
     * from the same pin reads as [validate]: true, false, or null when a pin did not resolve and nothing resolved
     * declares it. The REST and MCP validate answers project it as `reads_end_user`, omitted when null.
     */
    fun readsEndUser(
        workspaceId: UUID,
        document: DashboardDocument,
    ): Boolean? = validator.readsEndUser(workspaceId, document.body)

    /**
     * Release the DRAFT at [expectedHash] (see the class KDoc for the order of the checks). Since #873 a wired
     * [coordination] owns the release after the authoring check: the alias consents to exactly the DRAFT pinned
     * visualizations; a DRAFT source pipeline is a plan-selectable dependency (`dependency_not_released`, kind
     * `pipeline`, when unselected — never the validator's 400 any more); the native body is the unwired service's.
     */
    @Suppress("LongParameterList") // the request's fields
    fun release(
        workspaceId: UUID,
        id: UUID,
        expectedHash: String,
        actor: UUID,
        releasePinnedVisualizations: Boolean = false,
        plan: ReleasePlanRequest? = null,
    ): DashboardReleased {
        lifecycle.requireAuthoring()
        coordination?.let {
            return it.release(ArtifactReleaseRequest(workspaceId, id, expectedHash, actor, releasePinnedVisualizations, plan))
        }
        check(plan?.present != true) { "a release plan needs the release coordinator, and none is wired" }
        val record = repository.findRecord(workspaceId, id) ?: throw lifecycle.notFound(id)
        val draft = repository.findDraft(workspaceId, id) ?: throw lifecycle.notDraft(id)
        val body = checkNotNull(repository.findVersion(workspaceId, id, draft.version)).body
        validator
            .validate(workspaceId, DashboardDocument(record.name, body), requireReleasedSources = true)
            .orThrow(DashboardErrorCodes.BODY_INVALID)
        val lookup = preparedLookup(workspaceId, body.endUserLookup, requireReleased = true)
        val toCascade = dependenciesToRelease(workspaceId, body, releasePinnedVisualizations)
        val released =
            checkNotNull(
                lifecycle.transactions.execute {
                    guard.acquire(workspaceId, ReleaseFamily.DASHBOARD)
                    recheckLookup(lookup, requireReleased = true)
                    val cascaded = toCascade.map { (visualizationId, ref) -> cascade(workspaceId, visualizationId, ref, actor) }
                    lifecycle.flipDraft(workspaceId, id, expectedHash, actor) to cascaded
                },
            )
        return DashboardReleased(checkNotNull(repository.findVersion(workspaceId, id, released.first.version)), released.second)
    }

    // ---- the release planner's seams (#873 §B.3) -------------------------------------------------------

    /** The dashboard's working DRAFT as a release names it — the record and the draft — or the native refusal. */
    fun releaseTarget(
        workspaceId: UUID,
        id: UUID,
    ): Pair<ArtifactRecord, ArtifactVersionDetail> {
        val record = repository.findRecord(workspaceId, id) ?: throw lifecycle.notFound(id)
        val draft = repository.findDraft(workspaceId, id) ?: throw lifecycle.notDraft(id)
        return record to draft
    }

    /**
     * The planner's PREPARE, outside every transaction (record §4.1 step 4; brief §C.4): the DRAFT that is [version] at
     * [expectedHash] judged by every §3.2 rule EXCEPT the source-status one — a DRAFT source pipeline is a dependency the
     * plan may select, and the commit re-judges it strictly. Null when that DRAFT is no longer the planned one.
     */
    fun prepareRelease(
        workspaceId: UUID,
        id: UUID,
        version: Int,
        expectedHash: String,
    ): PreparedDashboardRelease? {
        val record = repository.findRecord(workspaceId, id) ?: return null
        val draft = repository.findDraft(workspaceId, id)?.takeIf { it.version == version && it.bodyHash == expectedHash } ?: return null
        val stored = repository.findVersion(workspaceId, id, draft.version) ?: return null
        validator
            .validate(workspaceId, DashboardDocument(record.name, stored.body), requireReleasedSources = false)
            .orThrow(DashboardErrorCodes.BODY_INVALID)
        return PreparedDashboardRelease(stored, preparedLookup(workspaceId, stored.body.endUserLookup, requireReleased = false))
    }

    /**
     * The planner's COMMIT, inside its guarded transaction after every selected dependency flipped (dependency-first is
     * the planner's order; record §4.1 step 6, the S5 row "strict validation after deps commit"): the §3.2 rules again
     * WITH the source-status rule (R5 — a dashboard never commits over a non-RELEASED source; the validator's pin reads are
     * metadata only), then the one exact-hash flip. Null when no DRAFT matched [expectedHash] (the caller's refusal).
     */
    fun commitRelease(
        workspaceId: UUID,
        prepared: PreparedDashboardRelease,
        expectedHash: String,
        actor: UUID,
    ): ArtifactVersion<DashboardBody>? {
        val draft = prepared.draft
        validator
            .validate(workspaceId, DashboardDocument(draft.record.name, draft.body), requireReleasedSources = true)
            .orThrow(DashboardErrorCodes.BODY_INVALID)
        recheckLookup(prepared.lookup, requireReleased = true)
        val id = draft.record.id
        val flipped = repository.releaseDraft(workspaceId, id, expectedHash, actor) ?: return null
        return checkNotNull(repository.findVersion(workspaceId, id, flipped.version))
    }

    /** The native stale-hash refusal for [id] — the planner's answer when the root's `If-Match` no longer matches. */
    fun staleRelease(
        workspaceId: UUID,
        id: UUID,
    ): DatapipelinesException = lifecycle.staleBase(workspaceId, id)

    fun purgeDraft(
        workspaceId: UUID,
        id: UUID,
        expectedHash: String,
    ): Purged = guarded(workspaceId) { lifecycle.purgeDraft(workspaceId, id, expectedHash) }

    fun purgeVersion(
        workspaceId: UUID,
        id: UUID,
        version: Int,
        expectedHash: String? = null,
    ): Purged = guarded(workspaceId) { lifecycle.purgeVersion(workspaceId, id, version, expectedHash) }

    fun purgeEntity(
        workspaceId: UUID,
        id: UUID,
    ): Purged = guarded(workspaceId) { lifecycle.purgeEntity(workspaceId, id) }

    fun discardVersion(
        workspaceId: UUID,
        id: UUID,
        version: Int,
        actor: UUID,
    ): VersionMoved = guarded(workspaceId) { lifecycle.discardVersion(workspaceId, id, version, actor) }

    /**
     * Restore DISCARDED version [version] — after its DEPENDENCIES are judged against today's state (#320, D7). While a
     * version is DISCARDED it protects nothing (the pin guards count LIVE versions), so the pipeline release, the set
     * version or the visualization version it pins may have been discarded from under it; restoring it blind would
     * bring back a RELEASED version the validator refuses on its own (`dependency_not_found`) and the runtime refuses to
     * serve. Only the dependency failures block a restore — a rule that tightened since (a bound, a name) is not a
     * dangling pin. A wrong-state version falls through to the lifecycle's own refusals, unchanged.
     */
    fun restoreVersion(
        workspaceId: UUID,
        id: UUID,
        version: Int,
    ): VersionMoved {
        lifecycle.requireAuthoring()
        val candidate = repository.findVersion(workspaceId, id, version)
        val lookup =
            candidate?.takeIf { it.detail.status == PipelineVersionStatus.DISCARDED }?.let { stored ->
                stored.body.endUserLookup?.let { definition ->
                    val invalid = restoreDefinitionFailures(workspaceId, stored, version)
                    if (invalid.isEmpty()) lookupPreparation.prepare(workspaceId, definition, requireReleased = true) else null
                }
            }
        return guarded(workspaceId) {
            val stored = repository.findVersion(workspaceId, id, version)
            if (stored != null && stored.detail.status == PipelineVersionStatus.DISCARDED) {
                refuseDanglingPins(workspaceId, id, version, stored.body)
                refuseUnreleasedClosure(workspaceId, id, version)
                restoreLookup(workspaceId, stored, candidate, lookup)
            }
            lifecycle.restoreVersion(workspaceId, id, version)
        }
    }

    private fun restoreLookup(
        workspaceId: UUID,
        stored: ArtifactVersion<DashboardBody>,
        candidate: ArtifactVersion<DashboardBody>?,
        lookup: LookupPreparation?,
    ) {
        val version = stored.detail.version
        val failures = restoreDefinitionFailures(workspaceId, stored, version)
        if (failures.isNotEmpty()) throw ArtifactValidationException(ValidationResult(failures), DashboardErrorCodes.BODY_INVALID)
        if (stored.body.endUserLookup == null) return
        checkRestoreLookup(workspaceId, stored, candidate, lookup)
    }

    private fun checkRestoreLookup(
        workspaceId: UUID,
        stored: ArtifactVersion<DashboardBody>,
        candidate: ArtifactVersion<DashboardBody>?,
        lookup: LookupPreparation?,
    ) {
        if (lookup == null || candidate?.detail?.bodyHash != stored.detail.bodyHash) {
            throw lifecycle.staleBase(workspaceId, stored.record.id)
        }
        val failure =
            when (lookup) {
                is LookupPreparation.Refused -> lookup.failure
                is LookupPreparation.Ready -> lookup.prepared.recheck(requireReleased = true)
            }
        failure?.let { refuseLookup(withRestoreDetails(it, stored.record.name, stored.detail.version), importing = false) }
    }

    private fun restoreDefinitionFailures(
        workspaceId: UUID,
        stored: ArtifactVersion<DashboardBody>,
        version: Int,
    ): List<ValidationFailure> {
        val validation = validator.validate(workspaceId, DashboardDocument(stored.record.name, stored.body), requireReleasedSources = false)
        return (validation as? ArtifactValidation.Invalid)
            ?.result
            ?.failures
            .orEmpty()
            .filter { it.details["reason"] in RESTORE_LOOKUP_REASONS }
            .map { withRestoreDetails(it, stored.record.name, version) }
    }

    /**
     * #873 §D.1 — the stored body's closure through the shared restore walk (record §25.2 row G2, §25.4 D15): a missing
     * or DISCARDED node anywhere below a pin is the native 400 `dependency_not_found` at that pin (its `kind`, `name` and
     * `version`, plus the full `path` and the intermediate nodes as `via`); a present DRAFT — a pin itself (a DRAFT source
     * pipeline, set or visualization) or a node beneath a RELEASED one — is `dashboard.release.dependency_not_released`
     * (409, `reason: not_released`).
     */
    private fun refuseUnreleasedClosure(
        workspaceId: UUID,
        id: UUID,
        version: Int,
    ) {
        val record = repository.findRecord(workspaceId, id) ?: return
        val root = ReleaseNodeIdentity(workspaceId, ReleaseFamily.DASHBOARD, record.name, version)
        val reaches = restoreGuard.recheck(root)
        val dangling =
            reaches.filter { it.dangling }.map { reach ->
                ValidationFailure(
                    DashboardErrorCodes.DEPENDENCY_NOT_FOUND,
                    reach.directPath,
                    "The ${reach.identity.family.wire} ${reach.identity.entityId.safeEcho()} version ${reach.identity.version}, " +
                        "reached through '${reach.path}', is not live here; a restore lands RELEASED.",
                    mapOf(
                        "kind" to reach.identity.family.wire,
                        "name" to reach.identity.entityId.safeEcho(),
                        "version" to reach.identity.version,
                        "status" to reach.status.name,
                    ) + if (reach.transitive) mapOf("path" to reach.path, "via" to reach.viaDetails()) else emptyMap(),
                )
            }
        if (dangling.isNotEmpty()) throw ArtifactValidationException(ValidationResult(dangling), DashboardErrorCodes.BODY_INVALID)
        RestoreRechecks.notReleased(root, record.name, reaches, maxBlockers)?.let { throw it }
    }

    /**
     * The restore's own refusals from the §3.2 rules: a dangling pin (`dependency_not_found`), and — #1124 — a binding
     * or an override of `end_user_id` a version saved before the name was reserved may carry (`body_invalid`,
     * `end_user_bound` / `end_user_overridden`, naming the dashboard and the version). Every other rule that tightened
     * since is not a restore blocker.
     */
    private fun refuseDanglingPins(
        workspaceId: UUID,
        id: UUID,
        version: Int,
        body: DashboardBody,
    ) {
        val record = repository.findRecord(workspaceId, id) ?: return
        val validation = validator.validate(workspaceId, DashboardDocument(record.name, body), requireReleasedSources = false)
        val invalid = validation as? ArtifactValidation.Invalid ?: return
        val dangling = invalid.result.failures.filter { it.code == DashboardErrorCodes.DEPENDENCY_NOT_FOUND }
        val endUser =
            invalid.result.failures
                .filter { it.details["reason"] in END_USER_REASONS }
                .map { withRestoreDetails(it, record.name, version) }
        val blocking = dangling + endUser
        if (blocking.isNotEmpty()) throw ArtifactValidationException(ValidationResult(blocking), DashboardErrorCodes.BODY_INVALID)
    }

    fun switchCurrent(
        workspaceId: UUID,
        id: UUID,
        version: Int,
    ): Switched = guarded(workspaceId) { lifecycle.switchCurrent(workspaceId, id, version) }

    /** Import (§12): [validateForImport] then the lifecycle's landing. Not an authoring write. */
    fun import(
        workspaceId: UUID,
        export: ArtifactExport<DashboardBody>,
        actor: UUID,
    ): ArtifactImported = importPrepared(workspaceId, export, actor, lookup = null)

    internal fun importPrepared(
        workspaceId: UUID,
        export: ArtifactExport<DashboardBody>,
        actor: UUID,
        lookup: LookupPreparation?,
    ): ArtifactImported =
        guarded(workspaceId) {
            val document = validateForImport(workspaceId, DashboardDocument(export.name, export.body), lookup)
            val validated = export.copy(body = document.body)
            lifecycle.importValidated(workspaceId, validated, actor)
        }

    /**
     * #1234 — the native import's static rules, before its lookup's trial: the bundled [visualizations] are not stored yet,
     * so [rules] reads them from the envelope.
     */
    internal fun requireImportable(
        workspaceId: UUID,
        export: ArtifactExport<DashboardBody>,
        visualizations: List<ArtifactExport<VisualizationBody>>,
        rules: DashboardValidator?,
    ) {
        val document = DashboardDocument(export.name, export.body)
        val failures = (rules ?: validator).importFailures(workspaceId, document, visualizations)
        if (failures.isNotEmpty()) {
            throw ArtifactValidationException(importLens(ValidationResult(failures)), DashboardErrorCodes.BODY_INVALID)
        }
    }

    /** #1234 — an import refused for its lookup, with the import lens every other dependency of a dashboard gets. */
    internal fun refuseImportLookup(failure: ValidationFailure): Nothing = refuseLookup(failure, importing = true)

    /**
     * #1234 — the lookup of a dashboard a promotion step is about to save, tried over the releases stored here and outside
     * the step's transaction; null without a lookup. A refusal is answered, not thrown: [validateForImport] raises it under
     * the guard, after the step's own refusals.
     */
    fun prepareImportLookup(
        workspaceId: UUID,
        document: DashboardDocument,
    ): LookupPreparation? {
        val lookup = document.body.endUserLookup ?: return null
        val failure = validator.importFailures(workspaceId, document, emptyList()).firstOrNull()
        return if (failure == null) {
            lookupPreparation.prepare(workspaceId, lookup, requireReleased = true)
        } else {
            LookupPreparation.Refused(failure)
        }
    }

    /** The rules against THIS deployment with the import lens: a pin it lacks is `import.missing_dependency`. */
    fun validateForImport(
        workspaceId: UUID,
        document: DashboardDocument,
        lookup: LookupPreparation? = null,
    ): DashboardDocument = validateWith(workspaceId, document, validator, lookup)

    internal fun validatorWith(
        pipelinesOverlay: PipelineReleaseFacts,
        setsOverlay: ParameterSetFacts,
        visualizationsOverlay: VisualizationPins,
    ): DashboardValidator = validator.over(pipelinesOverlay, setsOverlay, visualizationsOverlay)

    internal fun validateWith(
        workspaceId: UUID,
        document: DashboardDocument,
        activeValidator: DashboardValidator,
        lookup: LookupPreparation?,
    ): DashboardDocument {
        val validation = activeValidator.validate(workspaceId, document, requireReleasedSources = true)
        if (validation is ArtifactValidation.Invalid) {
            throw ArtifactValidationException(
                importLens(validation.result),
                DashboardErrorCodes.BODY_INVALID,
            )
        }
        if (document.body.endUserLookup != null) {
            when (lookup) {
                is LookupPreparation.Ready -> recheckLookup(lookup.prepared, requireReleased = true, importing = true)
                is LookupPreparation.Refused -> refuseLookup(lookup.failure, importing = true)
                null -> refuseLookup(DashboardLookupPreparation.UNAVAILABLE_FAILURE, importing = true)
            }
        }
        return document
    }

    private fun preparedLookup(
        workspaceId: UUID,
        lookup: EndUserLookup?,
        requireReleased: Boolean,
    ): PreparedDashboardLookup? =
        lookup?.let {
            when (val result = lookupPreparation.prepare(workspaceId, it, requireReleased)) {
                is LookupPreparation.Ready -> result.prepared
                is LookupPreparation.Refused -> refuseLookup(result.failures, importing = false)
            }
        }

    private fun refuseLookup(
        failure: ValidationFailure,
        importing: Boolean,
    ): Nothing {
        refuseLookup(listOf(failure), importing)
    }

    private fun refuseLookup(
        failures: List<ValidationFailure>,
        importing: Boolean,
    ): Nothing {
        val validation = boundedLookupFailures(failures).result
        throw ArtifactValidationException(if (importing) importLens(validation) else validation, DashboardErrorCodes.BODY_INVALID)
    }

    private fun recheckLookup(
        lookup: PreparedDashboardLookup?,
        requireReleased: Boolean,
        importing: Boolean = false,
    ) {
        lookup?.recheck(requireReleased)?.let { refuseLookup(it, importing) }
    }

    // ---- reads ----------------------------------------------------------------------------------------

    /** The lifecycle audit rows' pre-read — BODY-FREE, [ArtifactLifecycle.auditIdentity]'s lens rule (#372's B2). */
    fun auditIdentity(
        workspaceId: UUID,
        lens: ReadLens,
        id: UUID,
    ): Pair<String, Int>? = lifecycle.auditIdentity(workspaceId, lens, id)

    /** A named version's audit pre-read — BODY-FREE, [ArtifactLifecycle.auditVersionIdentity]'s lens rule. */
    fun auditVersionIdentity(
        workspaceId: UUID,
        lens: ReadLens,
        id: UUID,
        version: Int,
    ): Pair<String, Int>? = lifecycle.auditVersionIdentity(workspaceId, lens, id, version)

    fun findWorking(
        workspaceId: UUID,
        lens: ReadLens,
        id: UUID,
    ): ArtifactVersion<DashboardBody>? = lifecycle.findWorking(workspaceId, lens, id)

    fun findVersion(
        workspaceId: UUID,
        lens: ReadLens,
        id: UUID,
        version: Int,
    ): ArtifactVersion<DashboardBody>? = lifecycle.findVersion(workspaceId, lens, id, version)

    /**
     * The version the RUNTIME serves (#10 L2, spec §18 premise 12): the CURRENT RELEASED version of dashboard [id],
     * through [lens] — nothing else. A draft is never served here (the draft preview names its version through
     * [findServedVersion], §6.3), a dashboard whose pointer names no live release (never released, or every release
     * discarded) is absent, and a hidden one (the promoter lens) is the same absence. `ArtifactLifecycle.findWorking`
     * cannot answer this: under the whole view it prefers the draft.
     */
    fun findServed(
        workspaceId: UUID,
        lens: ReadLens,
        id: UUID,
    ): ArtifactVersion<DashboardBody>? =
        repository
            .findCurrent(
                workspaceId,
                id,
            )?.takeIf { it.detail.status == PipelineVersionStatus.RELEASED && lens.admits(it.record.name) }

    /**
     * One NAMED version the RUNTIME serves (#369, the draft preview's R2): the version [version] of dashboard [id]
     * through [lens] — DRAFT or RELEASED. Absent = [findServed]'s answer, exactly today's behaviour; a value names a
     * version. The lens holds the record's line: under the whole view a DRAFT or RELEASED version is served (the
     * engineer perfects the board before releasing it, R1; since #459 a served DRAFT version previews over its DRAFT or
     * RELEASED dependencies, while a RELEASED version's pins stay RELEASED-only in the resolver), while a narrowing
     * lens never learns of a draft — RELEASED only, the same answer [findVersion] gives, so a
     * hidden or draft version is the family's 404, never a served row. DISCARDED is served to no one under any lens.
     */
    fun findServedVersion(
        workspaceId: UUID,
        lens: ReadLens,
        id: UUID,
        version: Int,
    ): ArtifactVersion<DashboardBody>? =
        repository.findVersion(workspaceId, id, version)?.takeIf {
            lens.admits(it.record.name) &&
                (
                    it.detail.status == PipelineVersionStatus.RELEASED ||
                        (it.detail.status == PipelineVersionStatus.DRAFT && lens.isEverything)
                )
        }

    /** A version by name, through [lens] — `ArtifactLifecycle.findVersionByName`. */
    fun findVersionByName(
        workspaceId: UUID,
        lens: ReadLens,
        name: String,
        version: Int,
    ): ArtifactVersion<DashboardBody>? = lifecycle.findVersionByName(workspaceId, lens, name, version)

    /**
     * The dashboards that pin visualization [visualizationName] at any version, as `name@version` (D30's `used_by`),
     * through [lens]: under the whole view every LIVE (DRAFT or RELEASED) version — the pin guard's own probe; under a
     * narrowing lens only the admitted dashboards' current RELEASED versions, so a promoter never learns of a draft
     * or a hidden dashboard. Under the whole view ONE containment probe — [DashboardRepository.livePinsOf], the
     * statement the V46 GIN index serves (the pin guards and `visualizations_get` read it per probe); under a
     * narrowing lens the current-RELEASED pins read whole and filtered in memory, as [pinnedByAll] does.
     */
    fun pinnedBy(
        workspaceId: UUID,
        lens: ReadLens,
        visualizationName: String,
    ): List<String> =
        if (lens.isEverything) {
            repository.livePinsOf(workspaceId, visualizationName, null)
        } else {
            pinnedByAll(workspaceId, lens, listOf(visualizationName))[visualizationName] ?: emptyList()
        }

    /**
     * [pinnedBy] for a PAGE of names in ONE answer (#331): each queried visualization -> the dashboards pinning it
     * (`name@version`), the same per-name semantics and the same [lens]. Under the whole view the answer is ONE
     * statement; under a narrowing lens also ONE (the current-RELEASED pins read whole, the lens filters the
     * dashboard names in memory — the house shape, never in a template). The `visualizations_list` tool calls
     * this ONCE per page, never per row.
     */
    fun pinnedByAll(
        workspaceId: UUID,
        lens: ReadLens,
        names: Collection<String>,
    ): Map<String, List<String>> {
        if (names.isEmpty()) return emptyMap()
        val found =
            if (lens.isEverything) {
                repository.livePinsOfAll(workspaceId, names)
            } else {
                repository
                    .currentPinsOfAll(workspaceId, names)
                    .filter { lens.admits(it.dashboardName) }
                    .groupBy({ it.pinnedName }, { "${it.dashboardName}@${it.dashboardVersion}" })
                    .mapValues { (_, refs) -> refs.sorted() }
            }
        // Every queried name is answered — an unpinned or wholly hidden visualization is an EMPTY
        // list, the same answer the per-row read gave (never an absent key).
        return names.associateWith { found[it] ?: emptyList() }
    }

    /**
     * The current RELEASED dashboards' pins-and-sources projection (#330), ONE statement: per dashboard the
     * identity the promotion page's rows name plus the pinned-visualization and source-pipeline NAME lists —
     * the only parts of the body the dashboard-arm derivation reads. Never the bodies themselves.
     */
    fun findCurrentPinsAndSources(workspaceId: UUID): List<DashboardCurrentPins> = repository.findCurrentPinsAndSources(workspaceId)

    fun listVersions(
        workspaceId: UUID,
        lens: ReadLens,
        id: UUID,
    ): List<ArtifactVersionDetail> = lifecycle.listVersions(workspaceId, lens, id)

    fun listChildFolders(
        workspaceId: UUID,
        lens: ReadLens,
        prefix: String?,
    ): List<ArtifactFolder> = lifecycle.listChildFolders(workspaceId, lens, prefix)

    fun listChildren(
        workspaceId: UUID,
        lens: ReadLens,
        prefix: String?,
        offset: Int = 0,
        limit: Int = ArtifactRepository.DEFAULT_PAGE_LIMIT,
    ): List<ArtifactVersion<DashboardBody>> = lifecycle.listChildren(workspaceId, lens, prefix, offset, limit)

    fun countChildren(
        workspaceId: UUID,
        lens: ReadLens,
        prefix: String?,
    ): Int = lifecycle.countChildren(workspaceId, lens, prefix)

    fun listAll(
        workspaceId: UUID,
        lens: ReadLens,
        offset: Int = 0,
        limit: Int = ArtifactRepository.DEFAULT_PAGE_LIMIT,
    ): List<ArtifactVersion<DashboardBody>> = lifecycle.listAll(workspaceId, lens, offset, limit)

    fun countAll(
        workspaceId: UUID,
        lens: ReadLens,
    ): Int = lifecycle.countAll(workspaceId, lens)

    /**
     * The lensed search (#512, the catalog's and the sidebar branch's `q`): name, display name or description contains
     * [query] literally and case-insensitively — [ArtifactLifecycle.search]'s two paths.
     */
    fun search(
        workspaceId: UUID,
        lens: ReadLens,
        query: String,
        offset: Int = 0,
        limit: Int = ArtifactRepository.DEFAULT_PAGE_LIMIT,
    ): ArtifactPage<DashboardBody> = lifecycle.search(workspaceId, lens, query, offset, limit)

    /**
     * The catalog `lifecycle` filter, `q` composed — [ArtifactLifecycle.listIn], ONE filtered read for both kinds
     * (#597): the inventory's rule under every lens, the selected-version search under a narrowed one.
     */
    fun listIn(
        workspaceId: UUID,
        lens: ReadLens,
        bucket: LifecycleBucket,
        query: String?,
        offset: Int = 0,
        limit: Int = ArtifactRepository.DEFAULT_PAGE_LIMIT,
    ): ArtifactPage<DashboardBody> = lifecycle.listIn(workspaceId, lens, bucket, query, offset, limit)

    fun currentVersions(workspaceId: UUID): List<CurrentArtifactVersion> = lifecycle.currentVersions(workspaceId)

    // ---- rules ----------------------------------------------------------------------------------------

    private fun validated(
        workspaceId: UUID,
        document: DashboardDocument,
    ): DashboardDocument =
        validator
            .validate(workspaceId, document, requireReleasedSources = false)
            .orThrow(DashboardErrorCodes.BODY_INVALID)

    /**
     * D61's release preconditions beyond the §3.2 rules, and the cascade's worklist: the set RELEASED; every pinned
     * visualization RELEASED or a consented DRAFT. Every blocking dependency is named under
     * `details.dependencies_not_released`, the first at the top level.
     */
    private fun dependenciesToRelease(
        workspaceId: UUID,
        body: DashboardBody,
        consent: Boolean,
    ): List<Pair<UUID, ArtifactRef>> {
        val blocking = mutableListOf<Map<String, Any?>>()
        body.parameterSet?.let { ref ->
            val status = sets.setOf(workspaceId, ref)?.status
            if (status != PipelineVersionStatus.RELEASED) blocking += dependency("parameter_set", ref, status)
        }
        val cascade = mutableListOf<Pair<UUID, ArtifactRef>>()
        body.visualizations.map { it.visualization }.distinct().forEach { ref ->
            val record = visualizations.repository.findRecordByName(workspaceId, ref.name)
            val status = record?.let { visualizations.repository.findVersionDetail(workspaceId, it.id, ref.version)?.status }
            when {
                status == PipelineVersionStatus.RELEASED -> Unit
                consent && status == PipelineVersionStatus.DRAFT -> cascade += checkNotNull(record).id to ref
                else -> blocking += dependency("visualization", ref, status)
            }
        }
        if (blocking.isNotEmpty()) {
            throw DatapipelinesException(
                DashboardErrorCodes.RELEASE_DEPENDENCY_NOT_RELEASED,
                "The dashboard pins ${blocking.size} dependency(ies) that are not released; release them first" +
                    (if (consent) "." else ", or release with the pinned visualizations."),
                blocking.first() + ("dependencies_not_released" to blocking),
            )
        }
        return cascade
    }

    /** One cascaded release — the visualization's OWN release path, gate and all, inside this transaction. */
    private fun cascade(
        workspaceId: UUID,
        visualizationId: UUID,
        ref: ArtifactRef,
        actor: UUID,
    ): ArtifactRef {
        val draft =
            checkNotNull(
                visualizations.repository.findDraft(workspaceId, visualizationId),
            ) { "the pinned DRAFT ${ref.name}@${ref.version} vanished" }
        visualizations.release(workspaceId, visualizationId, draft.bodyHash, actor)
        return ref
    }

    private companion object {
        /** Definition rules for naming an end user also apply when restoring stored versions. */
        val END_USER_REASONS = setOf(DashboardValidator.REASON_END_USER_BOUND, DashboardValidator.REASON_END_USER_OVERRIDDEN)
        val RESTORE_LOOKUP_REASONS = setOf(DashboardValidator.END_USER_LOOKUP_MISSING, DashboardValidator.END_USER_LOOKUP_UNUSED)

        fun withRestoreDetails(
            failure: ValidationFailure,
            name: String,
            version: Int,
        ): ValidationFailure = failure.copy(details = failure.details + mapOf("dashboard" to name, "version" to version))

        fun dependency(
            kind: String,
            ref: ArtifactRef,
            status: PipelineVersionStatus?,
        ): Map<String, Any?> =
            mapOf(
                "kind" to kind,
                "name" to ref.name.safeEcho(),
                "version" to ref.version,
                "status" to (status?.name ?: "MISSING"),
            )

        /** The import lens (§12): a pin this deployment lacks is `import.missing_dependency`. */
        fun importLens(result: ValidationResult): ValidationResult =
            ValidationResult(
                result.failures.map {
                    if (it.code ==
                        DashboardErrorCodes.DEPENDENCY_NOT_FOUND
                    ) {
                        it.copy(code = DashboardErrorCodes.IMPORT_MISSING_DEPENDENCY)
                    } else {
                        it
                    }
                },
            )
    }
}

/** #1291 A4 — validates a staged dashboard over promotion-only dependency overlays without runtime writes. */
fun DashboardService.validateForStaging(
    workspaceId: UUID,
    document: DashboardDocument,
    pipelinesOverlay: PipelineReleaseFacts,
    setsOverlay: ParameterSetFacts,
    visualizationsOverlay: VisualizationPins,
    lookup: LookupPreparation? = null,
): DashboardDocument =
    validateWith(
        workspaceId,
        document,
        validatorWith(pipelinesOverlay, setsOverlay, visualizationsOverlay),
        lookup,
    )

/** #1291 A4 — prepares an import lookup over promotion-only dependency overlays before the transaction opens. */
fun DashboardService.prepareImportLookupForStaging(
    workspaceId: UUID,
    document: DashboardDocument,
    pipelinesOverlay: PipelineReleaseFacts,
    setsOverlay: ParameterSetFacts,
    visualizationsOverlay: VisualizationPins,
): LookupPreparation? {
    val lookup = document.body.endUserLookup ?: return null
    val active = validatorWith(pipelinesOverlay, setsOverlay, visualizationsOverlay)
    val failure = active.importFailures(workspaceId, document, emptyList()).firstOrNull()
    return if (failure == null) {
        lookupPreparation.prepare(workspaceId, lookup, requireReleased = true)
    } else {
        LookupPreparation.Refused(failure)
    }
}

package co.datapipelines.web.pipelines

import co.datapipelines.application.endpoints.ApiRoute
import co.datapipelines.application.promotion.PromotionSendRecord
import co.datapipelines.application.promotion.PromotionSendRepository
import co.datapipelines.auth.PromotionProperties
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.release.StoredReleaseRow
import co.datapipelines.web.api.ApiException
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.util.UUID

/**
 * The SENDER (versioning §10, #1291 A1–A4): envelope v1 planning, capability/format negotiation,
 * A4 exposure classification, durable `promotion_send` persistence, revision-guarded human retry,
 * and locked A3 `reconcile_only` settlement.
 */
@Suppress("LongParameterList", "TooManyFunctions")
class PromotionService(
    private val client: PromotionTargetClient,
    private val promotionProperties: PromotionProperties,
    private val deploymentName: String,
    private val views: PromotableViews,
    private val sourceReads: PromotionSourceReads,
    private val payloads: PromotionStepPayloads,
    private val lakeReferences: PromotionLakeReferences? = null,
    private val lakeTablesQuestion: PromotionLakeTablesQuestion? = null,
    private val clock: Clock = Clock.systemUTC(),
    private val runner: PromotionRunner = PromotionRunner(),
    planningObserver: PromotionPlanDeadline.Observer = PromotionPlanDeadline.Observer.NONE,
    private val registry: PromotableFamilyRegistry? = null,
    private val sendRepository: PromotionSendRepository? = null,
    private val exposureClassifier: PromotionExposureClassifier = PromotionExposureClassifier(),
    private val wireLimits: PromotionWireLimits = PromotionWireLimits(),
    /** Present on an enrolled source only (#1349 A2): page and shape releases are read and sent under a Pages pin. */
    private val sendFence: PromotionSendFence? = null,
    private val runIds: () -> String = { UUID.randomUUID().toString() },
) {
    private val log = LoggerFactory.getLogger(PromotionService::class.java)

    private val planner =
        PromotionPlanner(promotionProperties.maxPlanVersions, promotionProperties.planDeadlineSeconds, planningObserver, registry)

    private val executor =
        PromotionSendExecutor(
            client = client,
            promotionProperties = promotionProperties,
            deploymentName = deploymentName,
            payloads = payloads,
            lakeReferences = lakeReferences,
            lakeTablesQuestion = lakeTablesQuestion,
            clock = clock,
            runSteps = { plan, opId, budget, planSha, already, startIdx, sendStep ->
                runner.run(plan, opId, budget, planSha, already, startIdx, sendStep)
            },
            pushStep = { step, raw -> client.push(step, raw) },
            registry = registry,
            sendRepository = sendRepository,
            targetIdentity = ::targetIdentity,
            wireLimits = wireLimits,
        )

    /** One listed row: object name, display label, N, T, optional API route, and stable UI selection token. */
    data class Candidate(
        val name: String,
        val displayName: String,
        val localVersion: Int,
        val targetVersion: Int,
        val route: ApiRoute? = null,
        val keyComponents: List<String> = listOf(name),
        val selectionToken: String = name,
    )

    /** One descriptor-driven family section rendered on `/promotion` without hardcoded family branches. */
    data class FamilySection(
        val familyKey: String,
        val label: String,
        val pluralLabel: String,
        val candidates: List<Candidate>,
    )

    /** What the promotion screen renders (§10.1, §4.17). */
    data class Plan(
        val targetBaseUrl: String,
        val targetDeployment: String,
        val targetAuthoringEnabled: Boolean,
        val targetEnvelopeVersion: Int,
        val workspace: String,
        val promotable: List<Candidate>,
        val promotableParameterSets: List<Candidate>,
        val promotableVisualizations: List<Candidate>,
        val promotableDashboards: List<Candidate>,
        val examined: Int,
        val promotableTemplates: List<Candidate> = emptyList(),
        val promotableEndpoints: List<Candidate> = emptyList(),
        val promotableByFamily: Map<FamilyKey, List<Candidate>> = emptyMap(),
        val familyLabels: Map<FamilyKey, String> = emptyMap(),
        val familySections: List<FamilySection> = emptyList(),
    ) {
        val hasAnyPromotable: Boolean get() = familySections.any { it.candidates.isNotEmpty() }
    }

    /** Lists incomplete durable operations for [actor] in [workspaceId] against the configured target. */
    fun incompleteOperations(
        workspaceId: UUID,
        actor: UUID,
    ): List<PromotionSendState.IncompleteOperation> =
        sendRepository
            ?.findIncompleteForActor(workspaceId, actor, targetIdentity())
            .orEmpty()
            .map(PromotionSendState::toIncompleteSummary)

    /** Computes the cached promotion listing for `/promotion`. */
    fun plan(
        workspaceId: UUID,
        workspaceName: String,
    ): Plan {
        val (view, inventory) =
            when (val computed = listing(workspaceId) { views.compute(workspaceId, workspaceName) }) {
                is PromotableViews.Computed.Ready -> {
                    computed.view to computed.inventory
                }

                is PromotableViews.Computed.Unavailable -> {
                    if (computed.code == PipelineErrorCodes.Versioning.PROMOTION_STEPS_UNSUPPORTED) {
                        throw PromotionRefusals.stepsUnsupported(required = PromotionWire.ENVELOPE_VERSION, reported = null)
                    }
                    throw ApiException(
                        computed.code,
                        "The promotion target at ${client.targetBaseUrl} could not be read: ${computed.reason}.",
                        mapOf("target" to client.targetBaseUrl, "reason" to computed.reason),
                    )
                }
            }

        fun listed(
            family: FamilyKey,
            items: List<PromotableView.Candidate>,
        ) = items.map {
            Candidate(
                name = it.name,
                displayName = it.displayName,
                localVersion = it.localVersion,
                targetVersion = it.targetVersion,
                route = it.route,
                keyComponents = it.keyComponents,
                selectionToken = PromotionSendState.encodeUiSelection(family, it.keyComponents),
            )
        }
        val byFamily = view.byFamily.mapValues { (family, items) -> listed(family, items) }
        val sections =
            byFamily.map { (family, candidates) ->
                FamilySection(
                    familyKey = family.wire,
                    label = view.familyLabels[family] ?: family.wire,
                    pluralLabel = view.familyPluralLabels[family] ?: family.wire,
                    candidates = candidates,
                )
            }
        return Plan(
            targetBaseUrl = client.targetBaseUrl,
            targetDeployment = inventory.deployment,
            targetAuthoringEnabled = inventory.authoringEnabled,
            targetEnvelopeVersion = inventory.envelopeVersion,
            workspace = workspaceName,
            promotable = byFamily[FamilyKey.PIPELINE].orEmpty(),
            promotableParameterSets = byFamily[FamilyKey.PARAMETER_SET].orEmpty(),
            promotableVisualizations = byFamily[FamilyKey.VISUALIZATION].orEmpty(),
            promotableDashboards = byFamily[FamilyKey.DASHBOARD].orEmpty(),
            examined = view.examinedPipelines,
            promotableTemplates = byFamily[FamilyKey.TEMPLATE].orEmpty(),
            promotableEndpoints = byFamily[FamilyKey.API_ENDPOINT].orEmpty(),
            promotableByFamily = byFamily,
            familyLabels = view.familyLabels,
            familySections = sections,
        )
    }

    private fun <T : Any> listing(
        workspaceId: UUID,
        read: () -> T,
    ): T = sendFence?.listing(workspaceId, read) ?: read()

    /** Legacy six-list convenience entry point delegating to [promoteSelection]. */
    fun promote(
        workspaceId: UUID,
        workspaceName: String,
        actor: UUID,
        lensed: Boolean,
        templates: List<String>,
        parameterSets: List<String>,
        pipelines: List<String>,
        visualizations: List<String>,
        dashboards: List<String>,
        endpoints: List<String>,
    ): PromotionRun {
        val selection =
            mapOf(
                FamilyKey.TEMPLATE to templates,
                FamilyKey.PARAMETER_SET to parameterSets,
                FamilyKey.PIPELINE to pipelines,
                FamilyKey.VISUALIZATION to visualizations,
                FamilyKey.DASHBOARD to dashboards,
                FamilyKey.API_ENDPOINT to endpoints,
            ).filterValues { it.isNotEmpty() }
        return promoteSelection(workspaceId, workspaceName, actor, lensed, selection)
    }

    /** Family-keyed promotion entry point with optional single-use [submissionId] idempotency token (#1291 A1–A3). */
    fun promoteSelection(
        workspaceId: UUID,
        workspaceName: String,
        actor: UUID,
        lensed: Boolean,
        selection: Map<FamilyKey, List<String>>,
        submissionId: UUID? = null,
    ): PromotionRun {
        require(selection.values.any { it.isNotEmpty() }) { "promote() needs at least one ticked name" }
        val normalizedSelectionJson = wireLimits.orRefusePress { PromotionSendState.encodeSelectionJson(selection) }
        if (submissionId != null && sendRepository != null) {
            val existing = sendRepository.findBySubmission(workspaceId, submissionId)
            if (existing != null) {
                return handleExistingSubmission(existing, workspaceId, workspaceName, actor, normalizedSelectionJson)
            }
        }
        try {
            return planAndExecute(workspaceId, workspaceName, actor, lensed, selection, submissionId, normalizedSelectionJson)
        } finally {
            client.invalidate(workspaceName)
        }
    }

    /** Nothing but a selected page or shape brings one into a plan, so every other press leaves Pages unread. */
    private fun admissionOf(
        workspaceId: UUID,
        actor: UUID,
        selection: Map<FamilyKey, List<String>>,
    ): PromotionSendAdmission? = sendFence?.open(workspaceId, actor)?.also { if (selectsDesign(selection)) it.admit() }

    private fun stageFlagsOf(
        workspaceId: UUID,
        plan: PromotionPlan,
        target: TargetInventoryProjection,
    ): List<Boolean> =
        exposureClassifier.classifyPlan(workspaceId, plan, target, registry) { fam, key, ver ->
            payloads.readDefinition(workspaceId, fam, key, ver)
        }

    private fun planAndExecute(
        workspaceId: UUID,
        workspaceName: String,
        actor: UUID,
        lensed: Boolean,
        selection: Map<FamilyKey, List<String>>,
        submissionId: UUID?,
        normalizedSelectionJson: String,
    ): PromotionRun {
        val admission = admissionOf(workspaceId, actor, selection)
        val inventory = fetchVerifiedInventory(workspaceName)
        val deadline = Deadline.after(Duration.ofSeconds(promotionProperties.planDeadlineSeconds.toLong()), clock)
        val planning = planner.deadlineOf(deadline)
        val target = planner.withinDeadline(planning) { PromotionIdentities.fromWire(inventory, planning) }
        planner.checkPosture(target, selection)
        val plan = buildPlan(workspaceId, actor, lensed, selection, target, deadline, planning)
        val formats = negotiateFormatsAndCapabilities(plan, target)
        val exposureStamp = RetainedExposure.negotiatedStamp(target, plan)
        lakeTablesQuestion?.refuseUnavailable(workspaceId, workspaceName, inventory, plan)

        val operationId = runIds()
        log.info(
            "event=pipeline.promotion.plan_ready operation_id={} target={} workspace={} steps={} releases={}",
            operationId,
            client.targetBaseUrl,
            workspaceName,
            plan.steps.size,
            plan.plannedReleases,
        )
        val stageFlags = stageFlagsOf(workspaceId, plan, target)
        val built = executor.serializePlanSteps(workspaceId, workspaceName, operationId, plan, formats, stageFlags, exposureStamp)
        val builtPushes =
            when (built) {
                is PromotionSendExecutor.BuiltSteps.Ready -> built.pushes
                is PromotionSendExecutor.BuiltSteps.SourceFailure -> return built.run
            }
        val planSha256 = builtPushes.first().step.planSha256
        val persisted =
            sendRepository?.let {
                executor.persistInitialSend(
                    workspaceId = workspaceId,
                    operationId = UUID.fromString(operationId),
                    submissionId = submissionId ?: UUID.randomUUID(),
                    actor = actor,
                    selectionJson = normalizedSelectionJson,
                    planSha256 = planSha256,
                    plan = plan,
                    pushes = builtPushes,
                )
            }
        if (persisted != null && persisted.operationId.toString() != operationId) {
            return handleExistingSubmission(persisted, workspaceId, workspaceName, actor, normalizedSelectionJson)
        }
        return executor.executeFrom(
            workspaceId = workspaceId,
            workspaceName = workspaceName,
            operationId = operationId,
            planSha256 = planSha256,
            plan = plan,
            pushes = builtPushes,
            initialRecord = persisted,
            retainedReceipts = LinkedHashMap(),
            startStepIndex = 0,
            admission = admission,
        )
    }

    private fun selectsDesign(selection: Map<FamilyKey, List<String>>): Boolean =
        selection.any { (family, names) -> names.isNotEmpty() && PromotionSendFence.covers(family) }

    private fun fetchVerifiedInventory(workspaceName: String): PromotionWire.Inventory {
        val inventory = client.inventory(workspaceName)
        if (inventory.authoringEnabled) throw PromotionRefusals.targetIsAuthoring()
        if (inventory.envelopeVersion != PromotionWire.ENVELOPE_VERSION) {
            throw PromotionRefusals.stepsUnsupported(
                required = PromotionWire.ENVELOPE_VERSION,
                reported = inventory.envelopeVersion.takeIf { it > 0 },
            )
        }
        return inventory
    }

    /** Resumes an incomplete durable promotion operation for its initiating [actor] against the same configured target. */
    fun resumeOperation(
        workspaceId: UUID,
        workspaceName: String,
        actor: UUID,
        operationId: UUID,
    ): PromotionRun {
        val repo =
            requireNotNull(sendRepository) { "PromotionSendRepository is required to resume a durable operation" }
        val record =
            repo.findByOperation(workspaceId, operationId)
                ?: throw ApiException(
                    PipelineErrorCodes.Versioning.PROMOTION_TARGET_CHANGED,
                    "Promotion operation $operationId was not found in this workspace.",
                    linkedMapOf("operation_id" to operationId.toString()),
                )
        verifyOperationOwner(record, actor)
        try {
            val plan = PromotionSendState.decodePlanSummary(record.planSummaryJson)
            val receipts = PromotionSendState.decodeReceipts(record.receiptsJson)
            if (record.status == PromotionSendRecord.STATUS_COMPLETE || record.status == PromotionSendRecord.STATUS_STOPPED) {
                return executor.reconstructTerminalRun(record, plan, receipts)
            }
            val pushes = PromotionSendState.decodeStepPushes(record.stepPushesJson)
            val admission = sendFence?.open(workspaceId, actor)
            return executor.reconcileAndContinue(workspaceId, workspaceName, record, plan, pushes, receipts, admission)
        } finally {
            client.invalidate(workspaceName)
        }
    }

    private fun handleExistingSubmission(
        existing: PromotionSendRecord,
        workspaceId: UUID,
        workspaceName: String,
        actor: UUID,
        submittedSelectionJson: String,
    ): PromotionRun {
        verifyOperationOwner(existing, actor)
        if (PromotionWireParser.EXACT_STRICT_MAPPER.readTree(existing.selectedRootsJson) !=
            PromotionWireParser.EXACT_STRICT_MAPPER.readTree(submittedSelectionJson)
        ) {
            throw ApiException(
                PipelineErrorCodes.Versioning.PROMOTION_TARGET_CHANGED,
                "A different selection cannot reuse an existing promotion submission token. Reload the promotion page.",
                linkedMapOf("submission_id" to existing.submissionId.toString()),
            )
        }
        return resumeOperation(workspaceId, workspaceName, actor, existing.operationId)
    }

    private fun verifyOperationOwner(
        record: PromotionSendRecord,
        actor: UUID,
    ) {
        if (record.actorId != actor) {
            throw ApiException(
                PipelineErrorCodes.Auth.PROMOTION_KEY_INVALID,
                "Only the user who started operation ${record.operationId} may resume it.",
                linkedMapOf("operation_id" to record.operationId.toString()),
            )
        }
        if (record.targetIdentity != targetIdentity()) {
            throw ApiException(
                PipelineErrorCodes.Versioning.PROMOTION_TARGET_CHANGED,
                "The configured promotion target changed since operation ${record.operationId} started.",
                linkedMapOf("operation_id" to record.operationId.toString()),
            )
        }
    }

    @Suppress("LongParameterList")
    private fun buildPlan(
        workspaceId: UUID,
        actor: UUID,
        lensed: Boolean,
        selection: Map<FamilyKey, List<String>>,
        target: TargetInventoryProjection,
        deadline: Deadline,
        planning: PromotionPlanDeadline,
    ): PromotionPlan {
        val portableKeys = registry?.portableKeys ?: PromotionFamilies.ALL
        val (sourceRows, rows) =
            planner.withinDeadline(planning) {
                val projection =
                    sourceReads.projection(
                        workspaceId,
                        deadline,
                        planning.progress(PromotionPlanDeadline.Phase.SOURCE_ROWS),
                        unread = if (sendFence == null || selectsDesign(selection)) emptySet() else PromotionSendFence.FAMILIES,
                    )
                val view = PromotableView.of(projection, target, registry, planning)
                plannerProjection(projection, planning) to portableKeys.associateWith { view.rows(it, planning) }
            }
        val planned =
            planner.plan(
                PromotionPlanner.Input(
                    workspaceId = workspaceId,
                    lensed = lensed,
                    selection = selection,
                    rows = rows,
                    projection = sourceRows,
                    target = target,
                    source = sourceReads.forPress(workspaceId, actor),
                    deadline = deadline,
                ),
            )
        return PromotionPlan(
            planned.steps.map { step ->
                val servingById =
                    target
                        .familyInfo(step.family)
                        ?.newestByObject
                        ?.associate { it.legacyId to it.currentVersion }
                        .orEmpty()
                step.copy(objects = step.objects.map { obj -> obj.copy(targetServing = servingById[obj.id]) })
            },
        )
    }

    private fun negotiateFormatsAndCapabilities(
        plan: PromotionPlan,
        target: TargetInventoryProjection,
    ): Map<FamilyKey, Int> {
        val negotiated = LinkedHashMap<FamilyKey, Int>()
        plan.steps.forEach { step ->
            val family = step.family
            val senderFormats = registry?.descriptor(family)?.supportedFormatVersions ?: setOf(1)
            val common =
                target.highestCommonFormat(family, senderFormats)
                    ?: throw PromotionRefusals.familyUnsupported(family.wire)
            negotiated[family] = common
            if (family == FamilyKey.API_ENDPOINT) {
                PromotionEndpointCapabilities.refusal(target, step.objects.map { it.keyComponents })?.let { throw it }
            }
        }
        return negotiated
    }

    private fun plannerProjection(
        projection: PromotionStoredReleases.Projection,
        planning: PromotionPlanDeadline,
    ): Map<FamilyKey, List<StoredReleaseRow>> {
        val result = LinkedHashMap<FamilyKey, List<StoredReleaseRow>>()
        projection.byFamily.forEach { (family, rows) ->
            if (family == FamilyKey.API_ENDPOINT) {
                result[family] =
                    projection.endpoints.mapNotNull {
                        planning.tick(PromotionPlanDeadline.Phase.ROWS)
                        it.takeUnless { row -> row.legacy }?.asReleaseRow()
                    }
            } else {
                result[family] = rows
            }
        }
        return result
    }

    private fun targetIdentity(): String = client.targetBaseUrl.trimEnd('/')
}

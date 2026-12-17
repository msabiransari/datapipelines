package co.datapipelines.web.pipelines

import co.datapipelines.application.endpoints.ApiRoute
import co.datapipelines.application.promotion.PromotionSendRecord
import co.datapipelines.application.promotion.PromotionSendRepository
import co.datapipelines.auth.PromotionProperties
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.release.StoredReleaseRow
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.api.ApiException
import org.slf4j.LoggerFactory
import org.springframework.dao.DataIntegrityViolationException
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
    private val runIds: () -> String = { UUID.randomUUID().toString() },
) {
    private val log = LoggerFactory.getLogger(PromotionService::class.java)

    private val planner =
        PromotionPlanner(promotionProperties.maxPlanVersions, promotionProperties.planDeadlineSeconds, planningObserver, registry)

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
            when (val computed = views.compute(workspaceId, workspaceName)) {
                is PromotableViews.Computed.Ready -> computed.view to computed.inventory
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
        val normalizedSelectionJson = PromotionSendState.encodeSelectionJson(selection)
        if (submissionId != null && sendRepository != null) {
            val existing = sendRepository.findBySubmission(workspaceId, submissionId)
            if (existing != null) {
                return handleExistingSubmission(existing, workspaceId, workspaceName, actor, normalizedSelectionJson)
            }
        }
        try {
            val inventory = client.inventory(workspaceName)
            if (inventory.authoringEnabled) {
                throw PromotionRefusals.targetIsAuthoring()
            }
            if (inventory.envelopeVersion != PromotionWire.ENVELOPE_VERSION) {
                throw PromotionRefusals.stepsUnsupported(
                    required = PromotionWire.ENVELOPE_VERSION,
                    reported = inventory.envelopeVersion.takeIf { it > 0 },
                )
            }
            val deadline = Deadline.after(Duration.ofSeconds(promotionProperties.planDeadlineSeconds.toLong()), clock)
            val planning = planner.deadlineOf(deadline)
            val target = planner.withinDeadline(planning) { PromotionIdentities.fromWire(inventory, planning) }
            planner.checkPosture(target, selection)
            val plan = buildPlan(workspaceId, actor, lensed, selection, target, deadline, planning)
            val formats = negotiateFormatsAndCapabilities(plan, target)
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
            val stageFlags =
                exposureClassifier.classifyPlan(workspaceId, plan, target, registry) { fam, key, ver ->
                    payloads.readDefinition(workspaceId, fam, key, ver)
                }
            val builtPushes =
                when (val built = serializePlanSteps(workspaceId, workspaceName, operationId, plan, formats, stageFlags)) {
                    is BuiltSteps.Ready -> built.pushes
                    is BuiltSteps.SourceFailure -> return built.run
                }
            val planSha256 = builtPushes.first().step.planSha256

            val persisted =
                sendRepository?.let {
                    persistInitialSend(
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
            return executeFrom(
                workspaceId = workspaceId,
                workspaceName = workspaceName,
                operationId = operationId,
                planSha256 = planSha256,
                plan = plan,
                pushes = builtPushes,
                initialRecord = persisted,
                retainedReceipts = LinkedHashMap(),
                startStepIndex = 0,
            )
        } finally {
            client.invalidate(workspaceName)
        }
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
                return reconstructTerminalRun(record, plan, receipts)
            }
            val pushes = PromotionSendState.decodeStepPushes(record.stepPushesJson)
            return reconcileAndContinue(workspaceId, workspaceName, record, plan, pushes, receipts)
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
    private fun reconcileAndContinue(
        workspaceId: UUID,
        workspaceName: String,
        initial: PromotionSendRecord,
        plan: PromotionPlan,
        pushes: List<PromotionSendState.StoredPush>,
        retainedReceipts: LinkedHashMap<Int, PromotionWire.StepReceipt>,
    ): PromotionRun {
        var current = initial
        val applied =
            retainedReceipts.entries.sortedBy { it.key }.map { (stepId, receipt) ->
                PromotionRun.AppliedStep(stepId, plan.steps[stepId - 1], receipt, retained = true)
            }.toMutableList()
        val allReceipts = LinkedHashMap(retainedReceipts)

        val pendingStep = current.pendingStep
        if (pendingStep != null) {
            val savedPush = pushes[pendingStep - 1]
            val plannedStep = plan.steps[pendingStep - 1]
            if (current.pendingIntent == PromotionSendRecord.INTENT_SETTLE) {
                when (val outcome = settleStep(workspaceId, current, savedPush, allReceipts, plan.steps.size)) {
                    is PendingResult.Applied -> {
                        current = outcome.record
                        applied += PromotionRun.AppliedStep(pendingStep, plannedStep, outcome.receipt, retained = false)
                    }

                    is PendingResult.Halted -> {
                        return PromotionRun(
                            outcome.state,
                            current.operationId.toString(),
                            plan,
                            applied,
                            PromotionRun.StoppedStep(pendingStep, plannedStep, outcome.outcome),
                            plan.steps.drop(pendingStep),
                            current.planSha256,
                        )
                    }
                }
            } else {
                when (
                    val outcome =
                        reconcileUncertainSend(workspaceId, workspaceName, current, savedPush, allReceipts, plan.steps.size)
                ) {
                    is PendingResult.Applied -> {
                        current = outcome.record
                        applied += PromotionRun.AppliedStep(pendingStep, plannedStep, outcome.receipt, retained = false)
                    }

                    is PendingResult.Halted -> {
                        return PromotionRun(
                            outcome.state,
                            current.operationId.toString(),
                            plan,
                            applied,
                            PromotionRun.StoppedStep(pendingStep, plannedStep, outcome.outcome),
                            plan.steps.drop(pendingStep),
                            current.planSha256,
                        )
                    }
                }
            }
        }

        if (current.nextStep > plan.steps.size) {
            return PromotionRun(PromotionRun.STATE_COMPLETED, current.operationId.toString(), plan, applied, null, emptyList(), current.planSha256)
        }

        // Recheck fresh inventory & source validity before sending any remaining new steps.
        val freshInventory = client.inventory(workspaceName)
        val remainingOk = recheckStepPrerequisites(workspaceId, workspaceName, freshInventory, pushes.drop(current.nextStep - 1))
        if (remainingOk != null) {
            val failedStepId = current.nextStep
            val failedStep = plan.steps[failedStepId - 1]
            updateSend(
                workspaceId = workspaceId,
                record = current,
                nextStep = current.nextStep,
                pendingStep = null,
                pendingIntent = null,
                status = PromotionSendRecord.STATUS_STOPPED,
                receipts = allReceipts,
            )
            return PromotionRun(
                PromotionRun.STATE_STOPPED,
                current.operationId.toString(),
                plan,
                applied,
                PromotionRun.StoppedStep(failedStepId, failedStep, remainingOk),
                plan.steps.drop(failedStepId),
                current.planSha256,
            )
        }

        return executeFrom(
            workspaceId = workspaceId,
            workspaceName = workspaceName,
            operationId = current.operationId.toString(),
            planSha256 = current.planSha256,
            plan = plan,
            pushes = pushes,
            initialRecord = current,
            retainedReceipts = allReceipts,
            startStepIndex = current.nextStep - 1,
            alreadyApplied = applied,
        )
    }

    private sealed interface PendingResult {
        data class Applied(
            val record: PromotionSendRecord,
            val receipt: PromotionWire.StepReceipt,
        ) : PendingResult

        data class Halted(
            val state: String,
            val outcome: PromotionStepOutcome,
        ) : PendingResult
    }

    @Suppress("LongParameterList", "ReturnCount")
    private fun reconcileUncertainSend(
        workspaceId: UUID,
        workspaceName: String,
        record: PromotionSendRecord,
        savedPush: PromotionSendState.StoredPush,
        allReceipts: LinkedHashMap<Int, PromotionWire.StepReceipt>,
        totalSteps: Int,
    ): PendingResult {
        val lookup =
            try {
                client.inventoryLookup(workspaceName, record.operationId.toString(), savedPush.stepId)
            } catch (
                @Suppress("SwallowedException") e: DatapipelinesException,
            ) {
                return PendingResult.Halted(
                    PromotionRun.STATE_UNKNOWN,
                    PromotionTargetClient.Pushed.Unknown(PromotionTargetClient.Pushed.NO_ANSWER),
                )
            }
        val foundReceipt = lookup.receipt
        if (foundReceipt != null && !foundReceipt.isNull) {
            if (!PromotionAnswerRule.acceptsReceipt(savedPush.step, foundReceipt)) {
                return PendingResult.Halted(
                    PromotionRun.STATE_UNKNOWN,
                    PromotionTargetClient.Pushed.Unknown(PromotionTargetClient.Pushed.UNREADABLE_ANSWER),
                )
            }
            val receipt = PromotionWireParser.EXACT_STRICT_MAPPER.treeToValue(foundReceipt, PromotionWire.StepReceipt::class.java)
            logLakeWarnings(receipt.lakeWarnings, workspaceName)
            val updated = recordCommittedStep(workspaceId, record, savedPush.stepId, receipt, allReceipts, totalSteps)
            return PendingResult.Applied(updated, receipt)
        }

        // Null receipt: recheck prerequisites before deciding between exact resubmit vs locked reconcile_only settlement.
        val drift = recheckStepPrerequisites(workspaceId, workspaceName, lookup.toInventory(), listOf(savedPush))
        if (drift == null) {
            return when (val pushed = client.push(savedPush.step, savedPush.rawBytes)) {
                is PromotionTargetClient.Pushed.Applied -> {
                    logLakeWarnings(pushed.receipt.lakeWarnings, workspaceName)
                    val updated = recordCommittedStep(workspaceId, record, savedPush.stepId, pushed.receipt, allReceipts, totalSteps)
                    PendingResult.Applied(updated, pushed.receipt)
                }

                is PromotionTargetClient.Pushed.Unknown -> {
                    PendingResult.Halted(PromotionRun.STATE_UNKNOWN, pushed)
                }

                else -> {
                    updateSend(
                        workspaceId = workspaceId,
                        record = record,
                        nextStep = record.nextStep,
                        pendingStep = null,
                        pendingIntent = null,
                        status = PromotionSendRecord.STATUS_STOPPED,
                        receipts = allReceipts,
                    )
                    PendingResult.Halted(PromotionRun.STATE_STOPPED, pushed)
                }
            }
        }

        // Null receipt + failed rechecks -> persist pending_intent = settle BEFORE network I/O, then reconcile_only!
        val markedSettle =
            updateSend(
                workspaceId = workspaceId,
                record = record,
                nextStep = record.nextStep,
                pendingStep = savedPush.stepId,
                pendingIntent = PromotionSendRecord.INTENT_SETTLE,
                status = PromotionSendRecord.STATUS_UNKNOWN,
                receipts = allReceipts,
            )
        return settleStep(workspaceId, markedSettle, savedPush, allReceipts, totalSteps)
    }

    private fun settleStep(
        workspaceId: UUID,
        record: PromotionSendRecord,
        savedPush: PromotionSendState.StoredPush,
        allReceipts: LinkedHashMap<Int, PromotionWire.StepReceipt>,
        totalSteps: Int,
    ): PendingResult {
        val req = PromotionSendState.reconcileRequestOf(savedPush.step)
        return when (val outcome = client.reconcile(req, savedPush.step)) {
            is PromotionTargetClient.Reconciled.WinningReceipt -> {
                val updated = recordCommittedStep(workspaceId, record, savedPush.stepId, outcome.receipt, allReceipts, totalSteps)
                PendingResult.Applied(updated, outcome.receipt)
            }

            is PromotionTargetClient.Reconciled.Stopped -> {
                updateSend(
                    workspaceId = workspaceId,
                    record = record,
                    nextStep = record.nextStep,
                    pendingStep = null,
                    pendingIntent = null,
                    status = PromotionSendRecord.STATUS_STOPPED,
                    receipts = allReceipts,
                )
                PendingResult.Halted(
                    PromotionRun.STATE_STOPPED,
                    PromotionStepOutcome.SettledStopped("Settled as stopped on target at step ${savedPush.stepId}."),
                )
            }

            is PromotionTargetClient.Reconciled.Refused -> {
                PendingResult.Halted(
                    PromotionRun.STATE_UNKNOWN,
                    PromotionTargetClient.Pushed.Refused(outcome.code, outcome.message, outcome.details, outcome.status, 0),
                )
            }

            is PromotionTargetClient.Reconciled.Unreachable -> {
                PendingResult.Halted(PromotionRun.STATE_UNKNOWN, PromotionTargetClient.Pushed.Unreachable(outcome.reason))
            }

            is PromotionTargetClient.Reconciled.Unknown -> {
                PendingResult.Halted(PromotionRun.STATE_UNKNOWN, PromotionTargetClient.Pushed.Unknown(outcome.reason))
            }
        }
    }

    @Suppress("LongParameterList")
    private fun executeFrom(
        workspaceId: UUID,
        workspaceName: String,
        operationId: String,
        planSha256: String,
        plan: PromotionPlan,
        pushes: List<PromotionSendState.StoredPush>,
        initialRecord: PromotionSendRecord?,
        retainedReceipts: LinkedHashMap<Int, PromotionWire.StepReceipt>,
        startStepIndex: Int,
        alreadyApplied: List<PromotionRun.AppliedStep> = emptyList(),
    ): PromotionRun {
        var currentRecord = initialRecord
        val allReceipts = LinkedHashMap(retainedReceipts)
        val budget = Deadline.after(Duration.ofSeconds(promotionProperties.runBudgetSeconds.toLong()), clock)
        val run =
            runner.run(plan, operationId, budget, planSha256, alreadyApplied, startStepIndex) { stepId, step ->
                val savedPush = pushes[stepId - 1]
                if (stepId > 1) {
                    recheckStepSource(workspaceId, step, savedPush)?.let { sourceFailure ->
                        if (currentRecord != null) {
                            currentRecord =
                                updateSend(
                                    workspaceId = workspaceId,
                                    record = currentRecord!!,
                                    nextStep = stepId,
                                    pendingStep = null,
                                    pendingIntent = null,
                                    status = PromotionSendRecord.STATUS_STOPPED,
                                    receipts = allReceipts,
                                )
                        }
                        return@run sourceFailure
                    }
                }
                if (currentRecord != null) {
                    currentRecord =
                        updateSend(
                            workspaceId = workspaceId,
                            record = currentRecord!!,
                            nextStep = stepId,
                            pendingStep = stepId,
                            pendingIntent = PromotionSendRecord.INTENT_SEND,
                            status = PromotionSendRecord.STATUS_RUNNING,
                            receipts = allReceipts,
                        )
                }
                val pushed = client.push(savedPush.step, savedPush.rawBytes)
                when (pushed) {
                    is PromotionTargetClient.Pushed.Applied -> {
                        logLakeWarnings(pushed.receipt.lakeWarnings, workspaceName)
                        if (currentRecord != null) {
                            currentRecord =
                                recordCommittedStep(workspaceId, currentRecord!!, stepId, pushed.receipt, allReceipts, plan.steps.size)
                        }
                    }

                    is PromotionTargetClient.Pushed.Unknown -> {
                        if (currentRecord != null) {
                            currentRecord =
                                updateSend(
                                    workspaceId = workspaceId,
                                    record = currentRecord!!,
                                    nextStep = stepId,
                                    pendingStep = stepId,
                                    pendingIntent = PromotionSendRecord.INTENT_SEND,
                                    status = PromotionSendRecord.STATUS_UNKNOWN,
                                    receipts = allReceipts,
                                )
                        }
                    }

                    is PromotionTargetClient.Pushed.Unreachable -> {
                        if (currentRecord != null) {
                            currentRecord =
                                updateSend(
                                    workspaceId = workspaceId,
                                    record = currentRecord!!,
                                    nextStep = stepId,
                                    pendingStep = null,
                                    pendingIntent = null,
                                    status = PromotionSendRecord.STATUS_PAUSED,
                                    receipts = allReceipts,
                                )
                        }
                    }

                    is PromotionTargetClient.Pushed.Refused -> {
                        if (currentRecord != null) {
                            currentRecord =
                                updateSend(
                                    workspaceId = workspaceId,
                                    record = currentRecord!!,
                                    nextStep = stepId,
                                    pendingStep = null,
                                    pendingIntent = null,
                                    status = PromotionSendRecord.STATUS_STOPPED,
                                    receipts = allReceipts,
                                )
                        }
                    }
                }
                pushed
            }
        if (run.state == PromotionRun.STATE_PAUSED && currentRecord != null) {
            updateSend(
                workspaceId = workspaceId,
                record = currentRecord!!,
                nextStep = run.applied.size + 1,
                pendingStep = null,
                pendingIntent = null,
                status = PromotionSendRecord.STATUS_PAUSED,
                receipts = allReceipts,
            )
        }
        return run
    }

    private fun recordCommittedStep(
        workspaceId: UUID,
        record: PromotionSendRecord,
        stepId: Int,
        receipt: PromotionWire.StepReceipt,
        allReceipts: LinkedHashMap<Int, PromotionWire.StepReceipt>,
        totalSteps: Int,
    ): PromotionSendRecord {
        allReceipts[stepId] = receipt
        val complete = stepId >= totalSteps
        return updateSend(
            workspaceId = workspaceId,
            record = record,
            nextStep = stepId + 1,
            pendingStep = null,
            pendingIntent = null,
            status = if (complete) PromotionSendRecord.STATUS_COMPLETE else PromotionSendRecord.STATUS_RUNNING,
            receipts = allReceipts,
            compactPushes = complete,
        )
    }

    @Suppress("LongParameterList")
    private fun updateSend(
        workspaceId: UUID,
        record: PromotionSendRecord,
        nextStep: Int,
        pendingStep: Int?,
        pendingIntent: String?,
        status: String,
        receipts: Map<Int, PromotionWire.StepReceipt>,
        compactPushes: Boolean = false,
    ): PromotionSendRecord {
        val repo = sendRepository ?: return record
        val receiptsJson = PromotionSendState.encodeReceiptsJson(receipts)
        val pushesJson = if (compactPushes) "[]" else null
        val ok =
            repo.updateProgress(
                workspaceId = workspaceId,
                operationId = record.operationId,
                expectedRevision = record.revision,
                nextStep = nextStep,
                pendingStep = pendingStep,
                pendingIntent = pendingIntent,
                status = status,
                receiptsJson = receiptsJson,
                stepPushesJson = pushesJson,
            )
        if (!ok) {
            throw ApiException(
                PipelineErrorCodes.Versioning.PROMOTION_TARGET_CHANGED,
                "Operation ${record.operationId} was updated concurrently by another press. Reload the promotion page.",
                linkedMapOf("operation_id" to record.operationId.toString()),
            )
        }
        return record.copy(
            nextStep = nextStep,
            pendingStep = pendingStep,
            pendingIntent = pendingIntent,
            status = status,
            receiptsJson = receiptsJson,
            stepPushesJson = pushesJson ?: record.stepPushesJson,
            revision = record.revision + 1,
        )
    }

    @Suppress("LongParameterList")
    private fun persistInitialSend(
        workspaceId: UUID,
        operationId: UUID,
        submissionId: UUID,
        actor: UUID,
        selectionJson: String,
        planSha256: String,
        plan: PromotionPlan,
        pushes: List<PromotionSendState.StoredPush>,
    ): PromotionSendRecord? {
        val repo = sendRepository ?: return null
        val initial =
            PromotionSendRecord(
                workspaceId = workspaceId,
                operationId = operationId,
                submissionId = submissionId,
                actorId = actor,
                targetIdentity = targetIdentity(),
                selectedRootsJson = selectionJson,
                planSha256 = planSha256,
                stepPushesJson = PromotionSendState.encodeStepPushesJson(pushes.map { it.rawBytes }),
                receiptsJson = "{}",
                planSummaryJson = PromotionSendState.encodePlanSummaryJson(plan),
                nextStep = 1,
                pendingStep = null,
                pendingIntent = null,
                status = PromotionSendRecord.STATUS_RUNNING,
                revision = 1L,
                updatedAt = clock.instant(),
            )
        return try {
            repo.insertInitial(initial)
            initial
        } catch (
            @Suppress("SwallowedException") dup: DataIntegrityViolationException,
        ) {
            repo.findBySubmission(workspaceId, submissionId) ?: throw dup
        }
    }

    private fun reconstructTerminalRun(
        record: PromotionSendRecord,
        plan: PromotionPlan,
        receipts: Map<Int, PromotionWire.StepReceipt>,
    ): PromotionRun {
        val applied =
            receipts.entries.sortedBy { it.key }.map { (stepId, receipt) ->
                PromotionRun.AppliedStep(stepId, plan.steps[stepId - 1], receipt, retained = true)
            }
        val state =
            if (record.status == PromotionSendRecord.STATUS_COMPLETE) {
                PromotionRun.STATE_COMPLETED
            } else {
                PromotionRun.STATE_STOPPED
            }
        val stopped =
            if (state == PromotionRun.STATE_STOPPED && applied.size < plan.steps.size) {
                val idx = applied.size
                PromotionRun.StoppedStep(
                    idx + 1,
                    plan.steps[idx],
                    PromotionStepOutcome.SettledStopped("Operation ${record.operationId} is stopped."),
                )
            } else {
                null
            }
        val remaining = if (stopped != null) plan.steps.drop(applied.size + 1) else emptyList()
        return PromotionRun(state, record.operationId.toString(), plan, applied, stopped, remaining, record.planSha256)
    }

    @Suppress("UNCHECKED_CAST", "ReturnCount")
    private fun recheckStepPrerequisites(
        workspaceId: UUID,
        workspaceName: String,
        inventory: PromotionWire.Inventory,
        stepsToCheck: List<PromotionSendState.StoredPush>,
    ): PromotionStepOutcome.SourceFailed? {
        if (inventory.authoringEnabled) {
            return PromotionStepOutcome.SourceFailed(
                PipelineErrorCodes.Versioning.PROMOTION_TARGET_IS_AUTHORING,
                "The promotion target now has authoring enabled.",
            )
        }
        val target = PromotionIdentities.fromWire(inventory)
        val targetDatasources = inventory.datasources.toSet()
        val scope = co.datapipelines.dependencies.OwnerScope.Workspace(workspaceId)
        for (saved in stepsToCheck) {
            val family = FamilyKey(saved.step.family)
            val info = target.familyInfo(family)
            if (info == null || saved.step.formatVersion !in info.formatVersions) {
                return PromotionStepOutcome.SourceFailed(
                    PipelineErrorCodes.Versioning.PROMOTION_STEPS_UNSUPPORTED,
                    "The promotion target no longer supports family '${family.wire}' format ${saved.step.formatVersion}.",
                )
            }
            val promotable = registry?.takeIf { it.isPortable(family) }?.requirePortable(family)
                as? co.datapipelines.dependencies.PromotableFamily<Any>
            for (entry in saved.step.entries) {
                val key = LogicalObjectKey(entry.identity)
                val def = payloads.readDefinition(workspaceId, family, key, entry.version)
                    ?: return PromotionStepOutcome.SourceFailed(
                        PromotionFamilies.notFound(family, "${key.encode()}@${entry.version}", registry).code,
                        "Source release ${entry.version} of ${family.wire} is no longer stored.",
                    )
                if (promotable != null) {
                    if (promotable.digest(def, saved.step.formatVersion) != entry.bodyHash) {
                        return PromotionStepOutcome.SourceFailed(
                            PipelineErrorCodes.Versioning.PROMOTION_TARGET_CHANGED,
                            "Source release ${entry.version} of ${family.wire} changed hash since planning.",
                        )
                    }
                    val missingDs =
                        promotable
                            .requirements(scope, def)
                            .filter { it.kind == co.datapipelines.dependencies.LocalRequirement.KIND_DATASOURCE }
                            .map { it.name }
                            .filter { it !in targetDatasources }
                    if (missingDs.isNotEmpty()) {
                        return PromotionStepOutcome.SourceFailed(
                            PipelineErrorCodes.Versioning.PROMOTION_MISSING_DATASOURCES,
                            "The promotion target no longer has datasource(s): ${missingDs.joinToString()}.",
                        )
                    }
                }
            }
        }
        if (lakeTablesQuestion != null && inventory.canAnswerLakeTableStates()) {
            val remainingPlan =
                PromotionPlan(
                    stepsToCheck.map { saved ->
                        val fam = FamilyKey(saved.step.family)
                        val objs =
                            saved.step.entries.map { it.identity }.distinct().map { comps ->
                                val id = PromotionIdentities.legacyIdOf(fam, LogicalObjectKey(comps))
                                PlannedObject(id, id, comps)
                            }
                        val rels =
                            saved.step.entries.map { e ->
                                val id = PromotionIdentities.legacyIdOf(fam, LogicalObjectKey(e.identity))
                                PlannedRelease(id, e.version, e.bodyHash, id, emptyList())
                            }
                        PlannedStep(fam, objs, rels)
                    },
                )
            try {
                lakeTablesQuestion.refuseUnavailable(workspaceId, workspaceName, inventory, remainingPlan)
            } catch (e: DatapipelinesException) {
                return PromotionStepOutcome.SourceFailed(e.code, e.message ?: e.code)
            }
        }
        return null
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
                val servingById = target.familyInfo(step.family)?.newestByObject?.associate { it.legacyId to it.currentVersion }.orEmpty()
                step.copy(objects = step.objects.map { obj -> obj.copy(targetServing = servingById[obj.id]) })
            },
        )
    }

    private fun recheckStepSource(
        workspaceId: UUID,
        step: PlannedStep,
        savedPush: PromotionSendState.StoredPush,
    ): PromotionStepOutcome.SourceFailed? {
        for (release in step.releases) {
            try {
                payloads.stepEntryOf(workspaceId, step.family, release, savedPush.step.formatVersion)
            } catch (e: DatapipelinesException) {
                return PromotionStepOutcome.SourceFailed(e.code, e.message ?: e.code)
            }
        }
        return null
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
                verifyEndpointCapabilities(step, target.familyInfo(family)?.capabilities.orEmpty())
            }
        }
        return negotiated
    }

    private fun verifyEndpointCapabilities(
        step: PlannedStep,
        caps: Map<String, Any?>,
    ) {
        val methods = (caps["methods"] as? List<*>).orEmpty().mapNotNull { it as? String }.toSet()
        val exactPin = caps["exact_pin"] == true
        val bodyModes = (caps["request_body_modes"] as? List<*>).orEmpty().mapNotNull { it as? String }.toSet()
        if (!exactPin || bodyModes.isEmpty()) {
            throw PromotionRefusals.familyUnsupported(
                FamilyKey.API_ENDPOINT.wire,
                "The promotion target does not declare required API endpoint exact_pin and request_body_modes capabilities.",
            )
        }
        step.objects.forEach { obj ->
            val method = obj.keyComponents.getOrNull(1)
            if (method != null && method !in methods) {
                throw PromotionRefusals.familyUnsupported(
                    FamilyKey.API_ENDPOINT.wire,
                    "The promotion target does not support API endpoint method '$method'.",
                )
            }
        }
    }

    private sealed interface BuiltSteps {
        data class Ready(
            val pushes: List<PromotionSendState.StoredPush>,
        ) : BuiltSteps

        data class SourceFailure(
            val run: PromotionRun,
        ) : BuiltSteps
    }

    @Suppress("LongParameterList")
    private fun serializePlanSteps(
        workspaceId: UUID,
        workspaceName: String,
        operationId: String,
        plan: PromotionPlan,
        formats: Map<FamilyKey, Int>,
        stageFlags: List<Boolean>,
    ): BuiltSteps {
        val placeholder = "0".repeat(64)
        val drafts = ArrayList<PromotionWire.PushStep>(plan.steps.size)
        plan.steps.forEachIndexed { idx, step ->
            val formatVersion = formats.getValue(step.family)
            val entries =
                try {
                    step.releases.map { payloads.stepEntryOf(workspaceId, step.family, it, formatVersion) }
                } catch (e: DatapipelinesException) {
                    val stopped =
                        PromotionRun.StoppedStep(
                            idx + 1,
                            step,
                            PromotionStepOutcome.SourceFailed(e.code, e.message ?: e.code),
                        )
                    return BuiltSteps.SourceFailure(
                        PromotionRun(
                            state = PromotionRun.STATE_STOPPED,
                            runId = operationId,
                            plan = plan,
                            applied = emptyList(),
                            stopped = stopped,
                            notAttempted = plan.steps.drop(idx + 1),
                        ),
                    )
                }
            val payloadNodes = entries.map { it.payload }
            val lakeRefs =
                lakeReferences?.rowsFor(
                    workspaceId,
                    if (step.family == FamilyKey.PIPELINE) payloadNodes else emptyList(),
                    if (step.family == FamilyKey.PARAMETER_SET) payloadNodes else emptyList(),
                )
            drafts +=
                PromotionWire.PushStep(
                    envelopeVersion = PromotionWire.ENVELOPE_VERSION,
                    workspace = workspaceName,
                    sourceEnv = deploymentName,
                    operationId = operationId,
                    stepId = idx + 1,
                    planSha256 = placeholder,
                    family = step.family.wire,
                    formatVersion = formatVersion,
                    entries = entries,
                    lakeReferences = lakeRefs,
                    stageRequired = stageFlags.getOrElse(idx) { false },
                    payloadSha256 = placeholder,
                )
        }
        val planSha = PromotionWireParser.planSha256(drafts)
        val pushes =
            drafts.mapIndexed { idx, draft ->
                val withPlan = draft.copy(planSha256 = planSha)
                val payloadSha = PromotionWireParser.payloadSha256(withPlan)
                val finalized = withPlan.copy(payloadSha256 = payloadSha)
                val bytes = PromotionWireParser.writePushBytes(finalized)
                PromotionSendState.StoredPush(idx + 1, bytes, finalized)
            }
        return BuiltSteps.Ready(pushes)
    }

    private fun logLakeWarnings(
        warnings: PromotionWire.LakeWarnings?,
        workspaceName: String,
    ) {
        if (warnings == null || warnings.total <= 0) return
        log.warn(
            "event=pipeline.promotion.lake_warnings target={} workspace={} total={} listed={} rows={}",
            client.targetBaseUrl,
            workspaceName,
            warnings.total,
            warnings.rows.size,
            MAPPER.writeValueAsString(warnings.rows),
        )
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

    private companion object {
        val MAPPER =
            co.datapipelines.pipeline.PipelineJson
                .objectMapper()
    }
}

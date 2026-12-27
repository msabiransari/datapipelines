package co.datapipelines.web.pipelines

import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LocalRequirement
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.PromotableFamily
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import java.util.UUID

/**
 * Step serialization and pre-resume prerequisite/source rechecks for [PromotionSendExecutor].
 */
internal class PromotionSendRechecks(
    private val deploymentName: String,
    private val payloads: PromotionStepPayloads,
    private val lakeReferences: PromotionLakeReferences?,
    private val lakeTablesQuestion: PromotionLakeTablesQuestion?,
    private val registry: PromotableFamilyRegistry?,
    private val wireLimits: PromotionWireLimits,
) {
    private sealed interface DraftOutcome {
        data class Ready(
            val draft: PromotionWire.PushStep,
        ) : DraftOutcome

        data class Failed(
            val run: PromotionRun,
        ) : DraftOutcome
    }

    @Suppress("LongParameterList")
    fun serializePlanSteps(
        workspaceId: UUID,
        workspaceName: String,
        operationId: String,
        plan: PromotionPlan,
        formats: Map<FamilyKey, Int>,
        stageFlags: List<Boolean>,
        exposureStamp: String? = null,
    ): PromotionSendExecutor.BuiltSteps {
        val drafts = ArrayList<PromotionWire.PushStep>(plan.steps.size)
        plan.steps.forEachIndexed { idx, step ->
            val built =
                buildStepDraft(
                    workspaceId = workspaceId,
                    workspaceName = workspaceName,
                    operationId = operationId,
                    plan = plan,
                    idx = idx,
                    step = step,
                    formatVersion = formats.getValue(step.family),
                    stageFlags = stageFlags,
                    exposureStamp = exposureStamp,
                )
            if (built is DraftOutcome.Failed) return PromotionSendExecutor.BuiltSteps.SourceFailure(built.run)
            drafts += (built as DraftOutcome.Ready).draft
        }
        return PromotionSendExecutor.BuiltSteps.Ready(signed(drafts))
    }

    /**
     * The plan's steps with both digests and their exact bytes. A step over this deployment's request cap, and any step the
     * canonical form cannot hold, refuses the whole press here: no row is written yet and nothing was sent (R3-D4).
     */
    fun signed(drafts: List<PromotionWire.PushStep>): List<PromotionSendState.StoredPush> {
        val planSha = wireLimits.orRefusePress { PromotionWireParser.planSha256(drafts, wireLimits.canonical) }
        return drafts.mapIndexed { idx, draft ->
            val withPlan = draft.copy(planSha256 = planSha)
            val payloadSha = wireLimits.orRefusePress { PromotionWireParser.payloadSha256(withPlan, wireLimits.canonical) }
            val finalized = withPlan.copy(payloadSha256 = payloadSha)
            val bytes = PromotionWireParser.writePushBytes(finalized)
            wireLimits.requireStepFits(bytes.size)
            PromotionSendState.StoredPush(idx + 1, bytes, finalized)
        }
    }

    @Suppress("LongParameterList")
    private fun buildStepDraft(
        workspaceId: UUID,
        workspaceName: String,
        operationId: String,
        plan: PromotionPlan,
        idx: Int,
        step: PlannedStep,
        formatVersion: Int,
        stageFlags: List<Boolean>,
        exposureStamp: String?,
    ): DraftOutcome {
        val entries =
            try {
                step.releases.map { payloads.stepEntryOf(workspaceId, step.family, it, formatVersion) }
            } catch (e: DatapipelinesException) {
                if (PromotionSendFence.withholds(e)) throw e
                val stopped =
                    PromotionRun.StoppedStep(idx + 1, step, PromotionStepOutcome.SourceFailed(e.code, e.message ?: e.code))
                return DraftOutcome.Failed(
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
        return DraftOutcome.Ready(
            PromotionWire.PushStep(
                envelopeVersion = PromotionWire.ENVELOPE_VERSION,
                workspace = workspaceName,
                sourceEnv = deploymentName,
                operationId = operationId,
                stepId = idx + 1,
                planSha256 = ZERO_SHA256,
                family = step.family.wire,
                formatVersion = formatVersion,
                entries = entries,
                lakeReferences = lakeRefs,
                stageRequired = stageFlags.getOrElse(idx) { false },
                exposureStamp = exposureStamp,
                payloadSha256 = ZERO_SHA256,
            ),
        )
    }

    fun recheckStepPrerequisites(
        workspaceId: UUID,
        workspaceName: String,
        inventory: PromotionWire.Inventory,
        stepsToCheck: List<PromotionSendState.StoredPush>,
        acknowledged: Collection<PromotionWire.StepReceipt>,
    ): PromotionStepOutcome.SourceFailed? {
        if (inventory.authoringEnabled) {
            return PromotionStepOutcome.SourceFailed(
                PipelineErrorCodes.Versioning.PROMOTION_TARGET_IS_AUTHORING,
                "The promotion target now has authoring enabled.",
            )
        }
        val target = PromotionIdentities.fromWire(inventory)
        if (stepsToCheck.any { it.step.exposureStamp != null && it.step.exposureStamp != target.exposure?.stamp }) {
            return PromotionStepOutcome.SourceFailed(
                PipelineErrorCodes.Versioning.PROMOTION_TARGET_CHANGED,
                "Retained exposure changed. Start a fresh promotion plan.",
            )
        }
        val targetDatasources = inventory.datasources.toSet()
        val scope = OwnerScope.Workspace(workspaceId)
        val pins = PromotionPinRecheck(target, acknowledged)
        for (saved in stepsToCheck) {
            val drift =
                recheckSingleStep(workspaceId, scope, target, targetDatasources, saved)
                    ?: pins.missingFrom(saved.step)
            if (drift != null) return drift
        }
        return recheckLakePrerequisites(workspaceId, workspaceName, inventory, stepsToCheck)
    }

    @Suppress("UNCHECKED_CAST")
    private fun recheckSingleStep(
        workspaceId: UUID,
        scope: OwnerScope,
        target: TargetInventoryProjection,
        targetDatasources: Set<String>,
        saved: PromotionSendState.StoredPush,
    ): PromotionStepOutcome.SourceFailed? {
        val family = FamilyKey(saved.step.family)
        val info = target.familyInfo(family)
        if (info == null || saved.step.formatVersion !in info.formatVersions) {
            return PromotionStepOutcome.SourceFailed(
                PipelineErrorCodes.Versioning.PROMOTION_STEPS_UNSUPPORTED,
                "The promotion target no longer supports family '${family.wire}' format ${saved.step.formatVersion}.",
            )
        }
        if (family == FamilyKey.API_ENDPOINT) {
            PromotionEndpointCapabilities.refusal(target, saved.step.entries.map { it.identity })?.let { refusal ->
                return PromotionStepOutcome.SourceFailed(refusal.code, refusal.message.orEmpty())
            }
        }
        val promotable = registry?.takeIf { it.isPortable(family) }?.requirePortable(family) as? PromotableFamily<Any>
        return saved.step.entries.firstNotNullOfOrNull { entry ->
            recheckEntry(workspaceId, scope, family, saved.step.formatVersion, promotable, targetDatasources, entry)
        }
    }

    @Suppress("LongParameterList")
    private fun recheckEntry(
        workspaceId: UUID,
        scope: OwnerScope,
        family: FamilyKey,
        formatVersion: Int,
        promotable: PromotableFamily<Any>?,
        targetDatasources: Set<String>,
        entry: PromotionWire.StepEntry,
    ): PromotionStepOutcome.SourceFailed? {
        val key = LogicalObjectKey(entry.identity)
        val def =
            payloads.readDefinition(workspaceId, family, key, entry.version)
                ?: return PromotionStepOutcome.SourceFailed(
                    PromotionFamilies.notFound(family, "${key.encode()}@${entry.version}", registry).code,
                    "Source release ${entry.version} of ${family.wire} is no longer stored.",
                )
        if (promotable == null) return null
        sourceDrift(workspaceId, family, formatVersion, key, entry)?.let { return it }
        val missingDs =
            promotable
                .requirements(scope, def)
                .filter { it.kind == LocalRequirement.KIND_DATASOURCE }
                .map { it.name }
                .filter { it !in targetDatasources }
        return if (missingDs.isNotEmpty()) {
            PromotionStepOutcome.SourceFailed(
                PipelineErrorCodes.Versioning.PROMOTION_MISSING_DATASOURCES,
                "The promotion target no longer has datasource(s): ${missingDs.joinToString()}.",
            )
        } else {
            null
        }
    }

    /** The saved [entry] against the entry this source would build NOW: the same content hash and the same ordered pins. */
    private fun sourceDrift(
        workspaceId: UUID,
        family: FamilyKey,
        formatVersion: Int,
        key: LogicalObjectKey,
        entry: PromotionWire.StepEntry,
    ): PromotionStepOutcome.SourceFailed? {
        val id = PromotionIdentities.legacyIdOf(family, key)
        // A blank planned hash asks the builder for the digest of what is stored, not for the hash the plan recorded.
        val unplanned = PlannedRelease(id, entry.version, "", id, emptyList())
        val rebuilt =
            try {
                payloads.stepEntryOf(workspaceId, family, unplanned, formatVersion)
            } catch (e: DatapipelinesException) {
                if (PromotionSendFence.withholds(e)) throw e
                return PromotionStepOutcome.SourceFailed(e.code, e.message ?: e.code)
            }
        val what =
            when {
                rebuilt.bodyHash != entry.bodyHash -> "changed hash"
                rebuilt.pins != entry.pins -> "resolves other pins"
                else -> return null
            }
        return PromotionStepOutcome.SourceFailed(
            PipelineErrorCodes.Versioning.PROMOTION_TARGET_CHANGED,
            "Source release ${entry.version} of ${family.wire} '$id' $what since planning.",
        )
    }

    private fun recheckLakePrerequisites(
        workspaceId: UUID,
        workspaceName: String,
        inventory: PromotionWire.Inventory,
        stepsToCheck: List<PromotionSendState.StoredPush>,
    ): PromotionStepOutcome.SourceFailed? {
        if (lakeTablesQuestion == null || !inventory.canAnswerLakeTableStates()) return null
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
        return try {
            lakeTablesQuestion.refuseUnavailable(workspaceId, workspaceName, inventory, remainingPlan)
            null
        } catch (e: DatapipelinesException) {
            PromotionStepOutcome.SourceFailed(e.code, e.message ?: e.code)
        }
    }

    fun recheckStepSource(
        workspaceId: UUID,
        step: PlannedStep,
        savedPush: PromotionSendState.StoredPush,
    ): PromotionStepOutcome.SourceFailed? {
        for (release in step.releases) {
            try {
                payloads.stepEntryOf(workspaceId, step.family, release, savedPush.step.formatVersion)
            } catch (e: DatapipelinesException) {
                if (PromotionSendFence.withholds(e)) throw e
                return PromotionStepOutcome.SourceFailed(e.code, e.message ?: e.code)
            }
        }
        return null
    }

    /** The saved digests and pins of [savedPush] against what this source stores now (#1349: its pin changed since planning). */
    fun savedDrift(
        workspaceId: UUID,
        savedPush: PromotionSendState.StoredPush,
    ): PromotionStepOutcome.SourceFailed? {
        val family = FamilyKey(savedPush.step.family)
        return savedPush.step.entries.firstNotNullOfOrNull { entry ->
            sourceDrift(workspaceId, family, savedPush.step.formatVersion, LogicalObjectKey(entry.identity), entry)
        }
    }

    private companion object {
        const val SHA256_HEX_LEN = 64
        val ZERO_SHA256 = "0".repeat(SHA256_HEX_LEN)
    }
}

package co.datapipelines.web.pipelines

import co.datapipelines.application.lake.LakePromotionCheck
import co.datapipelines.application.lake.LakeTableReference
import co.datapipelines.application.lake.PromotionRoutes
import co.datapipelines.application.promotion.DesignReceiveFence
import co.datapipelines.application.promotion.PipelineReleasedDef
import co.datapipelines.application.promotion.PromotionPayloadJson
import co.datapipelines.application.promotion.PromotionReceiveRecord
import co.datapipelines.application.promotion.PromotionReceiveRepository
import co.datapipelines.application.promotion.PromotionStagedVersionRepository
import co.datapipelines.application.promotion.RegistryPromotionPinView
import co.datapipelines.auth.AuditLogger
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LayeredPromotionPinView
import co.datapipelines.dependencies.LocalRequirement
import co.datapipelines.dependencies.LockedPinResult
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.OverlayPinEntry
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.PromotableFamily
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.dependencies.PromotionPinResolver
import co.datapipelines.dependencies.ReleaseVisibility
import co.datapipelines.dependencies.ScopedObjectKey
import co.datapipelines.dependencies.StructuralPinResult
import co.datapipelines.dependencies.WirePin
import co.datapipelines.pipeline.PipelineDeserializer
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineResolver
import co.datapipelines.pipeline.ResolvedPipeline
import co.datapipelines.pipeline.release.ReleaseMutationGuard
import co.datapipelines.pipeline.release.ReleaseRefusal
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.api.ApiException
import co.datapipelines.web.pipelines.PromotionReceiveHelpers.DecodedEntry
import co.datapipelines.web.pipelines.PromotionReceiveHelpers.Look
import com.fasterxml.jackson.databind.JsonNode
import org.slf4j.LoggerFactory
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/**
 * The RECEIVER saving one envelope v1 promotion step or settling an A3 `reconcile_only` request (#1291 A1–A4).
 *
 * Guarantees durable idempotent receipts (`promotion_receive` + `promotion_receipt`), peer binding, exact
 * replay with zero re-validation or second audit, inert staging (`promotion_staged_version`), workspace-guarded
 * atomic transactions, and post-commit cache invalidation.
 */
@Suppress("LongParameterList")
class PromotionReceiveService(
    private val inventory: PromotionInventoryService,
    private val families: PromotionStepFamilies,
    private val auditLogger: AuditLogger,
    private val transactionTemplate: TransactionTemplate,
    private val authoringEnabled: Boolean,
    private val guard: ReleaseMutationGuard = ReleaseMutationGuard.NONE,
    private val lakeCheck: LakePromotionCheck? = null,
    private val deploymentName: String = DEFAULT_DEPLOYMENT_NAME,
    private val receiveRepository: PromotionReceiveRepository? = null,
    private val stagedVersionRepository: PromotionStagedVersionRepository? = null,
    private val exposureClassifier: PromotionExposureClassifier = PromotionExposureClassifier(),
    private val afterCommitInvalidator: (UUID, FamilyKey) -> Unit = { _, _ -> },
    private val stagingValidation: PromotionStagingValidation? = null,
    private val stagedLakeScan: PromotionStagedLakeScan? = null,
    private val wireLimits: PromotionWireLimits = PromotionWireLimits(),
    private val designFence: DesignReceiveFence? = null,
) {
    private val log = LoggerFactory.getLogger(PromotionReceiveService::class.java)

    /**
     * Saves one envelope v1 data step [push] as the authenticated [peer], or replays its committed durable receipt
     * verbatim on exact retry.
     */
    fun applyPush(
        push: PromotionWire.PushStep,
        peer: AuthenticatedPrincipal,
    ): JsonNode {
        refuseIfAuthoring()
        requireCanonicalOperationId(push.operationId)
        // The digest first (R3-D4): it is what refuses a body past a canonical bound, before any of it reaches a read.
        val recomputedSha = wireLimits.payloadSha256OrMalformed(push)
        val workspace = inventory.contextFor(push.workspace)
        val peerKeyId = PromotionInventoryService.peerKeyIdOf(peer)
        val operationId = UUID.fromString(push.operationId)

        // A2 step 1: unlocked receipt / stopped check BEFORE customer checks or digest mismatch.
        unlockedReplayOrRefuse(workspace.id, operationId, push, recomputedSha, peer.userId, peerKeyId)?.let { return it }

        requireMatchingPayloadSha(recomputedSha, push.payloadSha256)
        PromotionReceiveHelpers.refuseEmptyNamespace(push.lakeReferences.orEmpty())
        val familyKey = FamilyKey(push.family)
        val registry = requireNotNull(families.registry) { "PromotableFamilyRegistry is required for envelope v1 receive" }
        val promotable = portableFamily(registry, familyKey, push.formatVersion)
        val step = PromotionStepShape.check(push, promotable.descriptor)
        // #1349 A2: an enrolled receiver admits a fresh page or shape step before its first ordinary or staged lookup.
        designFence?.admit(workspace.id, familyKey)
        val port = families.of(familyKey)
        val decoded = decodeAndVerifyEntries(workspace.id, registry, promotable, port, step)
        val firstLook = decoded.map { classify(workspace.id, familyKey, port, it) }
        val preparedDecoded = precheckOutsideLock(workspace.id, promotable, port, decoded, firstLook, peer.userId)

        val run =
            PushRun(
                push = push,
                payloadSha256 = recomputedSha,
                operationId = operationId,
                workspaceId = workspace.id,
                peerActorId = peer.userId,
                peerKeyId = peerKeyId,
                registry = registry,
                promotable = promotable,
                port = port,
                step = step,
                decoded = preparedDecoded,
                firstLook = firstLook,
            )
        val save = {
            checkNotNull(
                transactionTemplate.execute {
                    guard.acquireWorkspace(workspace.id, PromotionFamilies.releaseCode(familyKey, ReleaseRefusal.BUSY, registry))
                    StepSave(run).save()
                },
            )
        }
        // A2: a page or shape step on an enrolled receiver runs whole inside one workspace reservation.
        return designFence?.around(workspace.id, familyKey, save) ?: save()
    }

    /**
     * A3 locked `reconcile_only` settlement: competes with the data push under the exact same workspace + operation
     * lock order. Returns the winning receipt verbatim if present, otherwise records `stopped_step` atomically and
     * returns `ReconcileStopped` with no accepted-step audit.
     */
    fun reconcileOnly(
        req: PromotionWire.ReconcileRequest,
        peer: AuthenticatedPrincipal,
    ): JsonNode {
        refuseIfAuthoring()
        val workspace = inventory.contextFor(req.workspace)
        val peerKeyId = PromotionInventoryService.peerKeyIdOf(peer)
        val operationId = UUID.fromString(req.operationId)
        val repo = requireNotNull(receiveRepository) { "PromotionReceiveRepository is required for reconcile_only" }

        return checkNotNull(
            transactionTemplate.execute {
                guard.acquireWorkspace(workspace.id, PipelineErrorCodes.Versioning.PROMOTION_TARGET_CHANGED)
                settleUnderLock(repo, workspace.id, operationId, req, peer.userId, peerKeyId)
            },
        )
    }

    /** In-process family-keyed step save helper (for unit/extension harnesses) routed through envelope v1 [applyPush]. */
    fun applyGenericStep(
        step: GenericPromotionStep,
        peer: AuthenticatedPrincipal,
    ): PromotionWire.StepReceipt {
        val entries =
            step.entries.map { entry ->
                PromotionWire.StepEntry(
                    identity = entry.key.components,
                    version = entry.version,
                    bodyHash = entry.bodyHash,
                    payload = PromotionPayloadJson.read(entry.payloadBytes),
                    pins =
                        entry.pins.map { pin ->
                            PromotionWire.StepPin(
                                family = pin.family.wire,
                                identity = PromotionIdentities.logicalKeyOf(pin.family, pin.id).components,
                                version = pin.version,
                                bodyHash = pin.bodyHash,
                            )
                        },
                )
            }
        val draft =
            PromotionWire.PushStep(
                envelopeVersion = PromotionWire.ENVELOPE_VERSION,
                workspace = step.workspace,
                sourceEnv = step.sourceEnv,
                operationId = step.runId,
                stepId = 1,
                planSha256 = ZERO_SHA256,
                family = step.family.wire,
                formatVersion = step.formatVersion,
                entries = entries,
                lakeReferences = step.lakeReferences.orEmpty(),
                stageRequired = false,
                payloadSha256 = ZERO_SHA256,
            )
        val planSha = PromotionWireParser.planSha256(listOf(draft), wireLimits.canonical)
        val withPlan = draft.copy(planSha256 = planSha)
        val payloadSha = PromotionWireParser.payloadSha256(withPlan, wireLimits.canonical)
        val finalPush = withPlan.copy(payloadSha256 = payloadSha)
        val receiptNode = applyPush(finalPush, peer)
        return PromotionWireParser.EXACT_STRICT_MAPPER.treeToValue(receiptNode, PromotionWire.StepReceipt::class.java)
    }

    private fun unlockedReplayOrRefuse(
        workspaceId: UUID,
        operationId: UUID,
        push: PromotionWire.PushStep,
        recomputedSha: String,
        peerActorId: UUID,
        peerKeyId: String,
    ): JsonNode? {
        val repo = receiveRepository ?: return null
        val existing = repo.findReceive(workspaceId, operationId) ?: return null
        checkPeerBinding(existing, peerActorId, peerKeyId, push.operationId)
        val receipt = repo.findReceipt(workspaceId, operationId, push.stepId)
        if (receipt != null) {
            if (existing.planSha256 != push.planSha256 ||
                receipt.payloadSha256 != recomputedSha ||
                receipt.payloadSha256 != push.payloadSha256
            ) {
                throw PromotionReceiveHelpers.receiptConflict(push.operationId, push.stepId, "digest_or_plan_mismatch")
            }
            return PromotionPayloadJson.tree(receipt.receiptBytes)
        }
        checkStoppedOrPlanConflict(existing, push.operationId, push.stepId, push.planSha256, recomputedSha, push.payloadSha256)
        return null
    }

    private fun checkPeerBinding(
        receive: PromotionReceiveRecord,
        peerActorId: UUID,
        peerKeyId: String,
        operationId: String,
    ) {
        if (receive.peerActorId != peerActorId ||
            receive.peerKeyId != peerKeyId ||
            receive.targetDeployment != deploymentName
        ) {
            throw PromotionReceiveHelpers.peerForbidden(operationId)
        }
    }

    private fun requireCanonicalOperationId(operationId: String) {
        if (!PromotionStepShape.canonicalUuid(operationId)) {
            throw PromotionStepShape.malformed(PromotionStepShape.REASON_OPERATION_ID_INVALID, "path" to "operation_id")
        }
    }

    private fun requireMatchingPayloadSha(
        recomputedSha: String,
        declaredSha: String,
    ) {
        if (recomputedSha != declaredSha) {
            throw PromotionStepShape.malformed(PromotionStepShape.REASON_PAYLOAD_SHA_MISMATCH, "path" to "payload_sha256")
        }
    }

    private fun checkStoppedOrPlanConflict(
        receive: PromotionReceiveRecord,
        operationId: String,
        stepId: Int,
        planSha256: String,
        recomputedSha: String,
        declaredSha: String,
    ) {
        val stopped = receive.stoppedStep
        val failure =
            when {
                receive.planSha256 != planSha256 -> {
                    PromotionReceiveHelpers.receiptConflict(operationId, stepId, "plan_sha256_mismatch")
                }

                stopped == null -> {
                    null
                }

                stepId == stopped && (receive.stoppedPayloadSha256 != recomputedSha || declaredSha != recomputedSha) -> {
                    PromotionReceiveHelpers.receiptConflict(operationId, stepId, "stopped_payload_mismatch")
                }

                else -> {
                    PromotionReceiveHelpers.targetChanged(
                        "Operation $operationId was settled as stopped at step $stopped; step $stepId cannot be saved.",
                        linkedMapOf("operation_id" to operationId, "step_id" to stepId, "stopped_step" to stopped),
                    )
                }
            }
        if (failure != null) throw failure
    }

    private fun settleUnderLock(
        repo: PromotionReceiveRepository,
        workspaceId: UUID,
        operationId: UUID,
        req: PromotionWire.ReconcileRequest,
        peerActorId: UUID,
        peerKeyId: String,
    ): JsonNode {
        val existing =
            repo.findReceiveForUpdate(workspaceId, operationId)
                ?: return settleNewOperation(repo, workspaceId, operationId, req, peerActorId, peerKeyId)
        checkPeerBinding(existing, peerActorId, peerKeyId, req.operationId)
        repo.findReceipt(workspaceId, operationId, req.stepId)?.let { winning ->
            if (existing.planSha256 != req.planSha256 || winning.payloadSha256 != req.payloadSha256) {
                throw PromotionReceiveHelpers.receiptConflict(req.operationId, req.stepId, "reconcile_receipt_mismatch")
            }
            return PromotionPayloadJson.tree(winning.receiptBytes)
        }
        return settleExistingWithoutReceipt(repo, workspaceId, operationId, existing, req)
    }

    private fun settleNewOperation(
        repo: PromotionReceiveRepository,
        workspaceId: UUID,
        operationId: UUID,
        req: PromotionWire.ReconcileRequest,
        peerActorId: UUID,
        peerKeyId: String,
    ): JsonNode {
        if (req.stepId != 1) {
            throw PromotionReceiveHelpers.targetChanged(
                "Cannot settle step ${req.stepId} of unknown operation ${req.operationId}: expected step 1.",
                linkedMapOf("operation_id" to req.operationId, "step_id" to req.stepId, "expected_step" to 1),
            )
        }
        repo.insertReceive(
            workspaceId = workspaceId,
            operationId = operationId,
            peerActorId = peerActorId,
            peerKeyId = peerKeyId,
            targetDeployment = deploymentName,
            planSha256 = req.planSha256,
            nextExpectedStep = 1,
            stoppedStep = 1,
            stoppedPayloadSha256 = req.payloadSha256,
        )
        return PromotionWireParser.EXACT_STRICT_MAPPER.valueToTree(PromotionReceiveHelpers.buildReconcileStopped(req))
    }

    private fun settleExistingWithoutReceipt(
        repo: PromotionReceiveRepository,
        workspaceId: UUID,
        operationId: UUID,
        existing: PromotionReceiveRecord,
        req: PromotionWire.ReconcileRequest,
    ): JsonNode {
        val stopped = existing.stoppedStep
        val matchesPlan = existing.planSha256 == req.planSha256
        val matchesStopped = stopped != null && req.stepId == stopped && existing.stoppedPayloadSha256 == req.payloadSha256
        if (matchesPlan && matchesStopped) {
            return PromotionWireParser.EXACT_STRICT_MAPPER.valueToTree(PromotionReceiveHelpers.buildReconcileStopped(req))
        }
        val refusal =
            when {
                existing.planSha256 != req.planSha256 -> {
                    PromotionReceiveHelpers.receiptConflict(req.operationId, req.stepId, "plan_sha256_mismatch")
                }

                stopped != null && req.stepId == stopped -> {
                    PromotionReceiveHelpers.receiptConflict(req.operationId, req.stepId, "stopped_payload_mismatch")
                }

                stopped != null -> {
                    PromotionReceiveHelpers.targetChanged(
                        "Operation ${req.operationId} is already stopped at step $stopped.",
                        linkedMapOf("operation_id" to req.operationId, "step_id" to req.stepId, "stopped_step" to stopped),
                    )
                }

                req.stepId != existing.nextExpectedStep -> {
                    PromotionReceiveHelpers.targetChanged(
                        "Cannot settle step ${req.stepId} of operation ${req.operationId}: " +
                            "next expected step is ${existing.nextExpectedStep}.",
                        linkedMapOf(
                            "operation_id" to req.operationId,
                            "step_id" to req.stepId,
                            "expected_step" to existing.nextExpectedStep,
                        ),
                    )
                }

                else -> {
                    null
                }
            }
        if (refusal != null) throw refusal
        repo.markStopped(workspaceId, operationId, req.stepId, req.payloadSha256)
        return PromotionWireParser.EXACT_STRICT_MAPPER.valueToTree(PromotionReceiveHelpers.buildReconcileStopped(req))
    }

    private fun portableFamily(
        registry: PromotableFamilyRegistry,
        family: FamilyKey,
        formatVersion: Int,
    ): PromotableFamily<*> {
        val found = registry.takeIf { it.isPortable(family) }?.requirePortable(family)
        if (found != null && formatVersion in found.descriptor.supportedFormatVersions) return found
        throw ApiException(
            PipelineErrorCodes.Versioning.PROMOTION_STEPS_UNSUPPORTED,
            "This server does not save releases of family '${family.wire}' in format $formatVersion. Nothing was saved.",
            linkedMapOf("family" to family.wire, "format_version" to formatVersion),
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun decodeAndVerifyEntries(
        workspaceId: UUID,
        registry: PromotableFamilyRegistry,
        promotable: PromotableFamily<*>,
        port: PromotionStepPort,
        step: PromotionStepShape.Step,
    ): List<DecodedEntry> {
        val typed = promotable as PromotableFamily<Any>
        val scope = OwnerScope.Workspace(workspaceId)
        return step.entries.map { entry -> decodeAndVerifyEntry(workspaceId, scope, registry, typed, port, step, entry) }
    }

    @Suppress("LongParameterList")
    private fun decodeAndVerifyEntry(
        workspaceId: UUID,
        scope: OwnerScope,
        registry: PromotableFamilyRegistry,
        typed: PromotableFamily<Any>,
        port: PromotionStepPort,
        step: PromotionStepShape.Step,
        entry: PromotionStepShape.Entry,
    ): DecodedEntry {
        val definition = decodeEntryPayload(typed, step, entry)
        val item = port.read(workspaceId, entry)
        val declaredPins = typed.declaredPins(scope, definition)
        verifyEntryIntegrity(scope, registry, typed, step, entry, definition, declaredPins)
        return DecodedEntry(
            entry = entry,
            definition = definition,
            name = typed.name(definition),
            displayName = typed.displayName(definition),
            declaredPins = declaredPins,
            item = item,
        )
    }

    private fun decodeEntryPayload(
        typed: PromotableFamily<Any>,
        step: PromotionStepShape.Step,
        entry: PromotionStepShape.Entry,
    ): Any {
        val payloadBytes = PromotionWireParser.EXACT_STRICT_MAPPER.writeValueAsBytes(entry.body)
        return try {
            typed.decode(payloadBytes, step.formatVersion, PromotionWireLimits.CODEC)
        } catch (e: IllegalArgumentException) {
            val cause = e.cause as? DatapipelinesException
            if (cause != null) throw cause
            val refusal =
                PromotionStepShape.malformed(
                    PromotionStepShape.REASON_ENTRY_INVALID,
                    "family" to step.family.wire,
                    "path" to "entries[${entry.index}].payload",
                )
            throw ApiException(refusal.code, refusal.message.orEmpty(), refusal.details, e)
        }
    }

    @Suppress("LongParameterList")
    private fun verifyEntryIntegrity(
        scope: OwnerScope,
        registry: PromotableFamilyRegistry,
        typed: PromotableFamily<Any>,
        step: PromotionStepShape.Step,
        entry: PromotionStepShape.Entry,
        definition: Any,
        declaredPins: List<co.datapipelines.dependencies.DeclaredPin>,
    ) {
        val actualKey = typed.identity(scope, definition).key
        val actualVersion = typed.version(definition)
        val recomputedHash = typed.digest(definition, step.formatVersion)
        val structural = PromotionPinResolver.verifyStructural(step.family, registry, declaredPins, entry.wirePins)
        val refusal =
            when {
                actualKey != entry.key || actualVersion != entry.version -> {
                    PromotionStepShape.malformed(
                        PromotionStepShape.REASON_ENTRY_INVALID,
                        "family" to step.family.wire,
                        "path" to "entries[${entry.index}]",
                    )
                }

                recomputedHash != entry.bodyHash -> {
                    ApiException(
                        typed.descriptor.errorCode("promotion.hash_mismatch"),
                        "Release ${entry.version} of '${typed.name(definition)}' does not match its body_hash. Nothing was saved.",
                        linkedMapOf(
                            "family" to step.family.wire,
                            "id" to entry.id,
                            "version" to entry.version,
                            "recomputed_body_hash" to recomputedHash,
                        ),
                    )
                }

                structural !is StructuralPinResult.Valid -> {
                    PromotionReceiveHelpers.structuralFailure(step.family, entry, structural)
                }

                else -> {
                    null
                }
            }
        if (refusal != null) throw refusal
    }

    private fun classify(
        workspaceId: UUID,
        family: FamilyKey,
        port: PromotionStepPort,
        decoded: DecodedEntry,
    ): Look {
        val live = port.storedVersion(workspaceId, decoded.entry.id, decoded.entry.version)
        if (live != null) {
            return if (live.released && live.bodyHash == decoded.entry.bodyHash) Look.DUPLICATE_ELIGIBLE else Look.CONFLICT
        }
        val staged = stagedVersionRepository?.findExact(workspaceId, family, decoded.entry.key, decoded.entry.version)
        if (staged != null) {
            return if (staged.bodyHash == decoded.entry.bodyHash) Look.DUPLICATE_STAGED else Look.CONFLICT
        }
        return Look.ABSENT
    }

    /** The family's conflict over the row [classify] judged: the eligible one when there is one, else the staged one. */
    private fun conflictOf(
        workspaceId: UUID,
        family: FamilyKey,
        port: PromotionStepPort,
        decoded: DecodedEntry,
    ): RuntimeException {
        val conflict = port.conflict(workspaceId, decoded.item)
        if (port.storedVersion(workspaceId, decoded.entry.id, decoded.entry.version) != null) return conflict
        val staged = stagedVersionRepository?.findExact(workspaceId, family, decoded.entry.key, decoded.entry.version)
        return if (staged == null) conflict else StagedConflict.over(conflict, staged.bodyHash)
    }

    @Suppress("UNCHECKED_CAST")
    private fun refuseMissingDatasources(
        workspaceId: UUID,
        promotable: PromotableFamily<*>,
        absent: List<DecodedEntry>,
    ) {
        if (absent.isEmpty()) return
        val typed = promotable as PromotableFamily<Any>
        val scope = OwnerScope.Workspace(workspaceId)
        val needed =
            absent.flatMapTo(sortedSetOf()) { dec ->
                typed
                    .requirements(scope, dec.definition)
                    .filter { it.kind == LocalRequirement.KIND_DATASOURCE }
                    .map { it.name }
            }
        if (needed.isEmpty()) return
        val missing = needed - inventory.datasourceNames(workspaceId).toSet()
        if (missing.isEmpty()) return
        throw ApiException(
            PipelineErrorCodes.Versioning.PROMOTION_MISSING_DATASOURCES,
            "This server does not have the datasources this step's releases use: ${missing.joinToString()}. Register them here " +
                "first. Nothing was saved.",
            linkedMapOf("missing_datasources" to missing.toList()),
        )
    }

    private fun checkNamesOutsideLock(
        workspaceId: UUID,
        family: FamilyKey,
        port: PromotionStepPort,
        decoded: List<DecodedEntry>,
    ) {
        decoded.groupBy { it.entry.key }.forEach { (key, entries) ->
            val id = entries.first().entry.id
            port.checkNames(workspaceId, id, entries.map { it.item })
            checkStagedNameCollision(workspaceId, family, port, key, id, entries)
        }
    }

    private fun checkStagedNameCollision(
        workspaceId: UUID,
        family: FamilyKey,
        port: PromotionStepPort,
        key: LogicalObjectKey,
        id: String,
        entries: List<DecodedEntry>,
    ) {
        val stagedRepo = stagedVersionRepository ?: return
        val existingStagedName = stagedRepo.findByIdentity(workspaceId, family, key).firstOrNull()?.logicalName
        if (existingStagedName != null) {
            entries.map { it.name }.distinct().forEach { incomingName ->
                port.checkStagedRename(workspaceId, id, existingStagedName, incomingName)
            }
        }
        val desc = families.registry?.descriptor(family) ?: return
        if (!desc.checksNameHeld) return
        entries.map { it.name }.distinct().forEach { name ->
            val other = stagedRepo.existsNameOwnedByOther(workspaceId, family, name, key)
            if (other != null) {
                throw ApiException(
                    PipelineErrorCodes.Versioning.PROMOTION_NAME_HELD,
                    "The ${family.wire} '${PromotionIdentities.legacyIdOf(family, key)}' cannot take name '$name' because another " +
                        "staged ${family.wire} already holds it. Nothing was saved.",
                    linkedMapOf(
                        "family" to family.wire,
                        "name" to name,
                        "held_by" to PromotionIdentities.legacyIdOf(family, other),
                    ),
                )
            }
        }
    }

    /** A2 step 2: the first look across live + staged outside the transaction; customer prechecks run for ABSENT only. */
    private fun precheckOutsideLock(
        workspaceId: UUID,
        promotable: PromotableFamily<*>,
        port: PromotionStepPort,
        decoded: List<DecodedEntry>,
        firstLook: List<Look>,
        actor: UUID,
    ): List<DecodedEntry> {
        val family = promotable.descriptor.key
        decoded.zip(firstLook).firstOrNull { it.second == Look.CONFLICT }?.let { throw conflictOf(workspaceId, family, port, it.first) }
        val absentIndexes = firstLook.indices.filter { firstLook[it] == Look.ABSENT }
        refuseMissingDatasources(workspaceId, promotable, absentIndexes.map { decoded[it] })
        checkNamesOutsideLock(workspaceId, family, port, decoded)
        return runAbsentPrechecks(workspaceId, port, decoded, absentIndexes, actor)
    }

    private fun runAbsentPrechecks(
        workspaceId: UUID,
        port: PromotionStepPort,
        decoded: List<DecodedEntry>,
        absentIndexes: List<Int>,
        actor: UUID,
    ): List<DecodedEntry> {
        if (absentIndexes.isEmpty()) return decoded
        val absentItems = absentIndexes.map { decoded[it].item }
        val checked =
            if (port is DashboardStepPort && stagingValidation != null && families.registry != null) {
                port.precheckWithStaging(workspaceId, absentItems, stagingValidation, families.registry)
            } else {
                val stagedTemplates =
                    if (port.family == FamilyKey.PARAMETER_SET) {
                        stagingValidation?.stagedTemplatePayloads(workspaceId).orEmpty()
                    } else {
                        emptyList()
                    }
                port.precheckWithStaged(workspaceId, absentItems, actor, stagedTemplates)
            }
        val result = decoded.toMutableList()
        absentIndexes.zip(checked).forEach { (idx, item) -> result[idx] = result[idx].copy(item = item) }
        return result
    }

    private class PushRun(
        val push: PromotionWire.PushStep,
        val payloadSha256: String,
        val operationId: UUID,
        val workspaceId: UUID,
        val peerActorId: UUID,
        val peerKeyId: String,
        val registry: PromotableFamilyRegistry,
        val promotable: PromotableFamily<*>,
        val port: PromotionStepPort,
        val step: PromotionStepShape.Step,
        val decoded: List<DecodedEntry>,
        val firstLook: List<Look>,
    )

    private inner class StepSave(
        private val run: PushRun,
    ) {
        private val workspaceId = run.workspaceId
        private val family = run.step.family
        private val port = run.port

        fun save(): JsonNode {
            lockAndCheckReceive()?.let { return it }
            val exposure = inventory.retainedUnderLock(workspaceId, family)
            if (run.push.exposureStamp != null && run.push.exposureStamp != exposure?.stamp) {
                throw PromotionReceiveHelpers.targetChanged(
                    "The retained comparison changed.",
                    mapOf("reason" to "exposure_changed", "family" to family.wire),
                )
            }
            port.lockForSave(workspaceId, run.step.ids)
            checkNamesOutsideLock(workspaceId, family, port, run.decoded)
            val looks = run.decoded.mapIndexed { idx, dec -> secondLook(dec, run.firstLook[idx]) }
            val scope = OwnerScope.Workspace(workspaceId)
            val lockedView =
                LayeredPromotionPinView(
                    base = RegistryPromotionPinView(run.registry, scope),
                    initialEntries = stagedVersionRepository?.toOverlayPinEntries(workspaceId).orEmpty(),
                )
            val effectiveStage = decideEffectiveStage(looks, lockedView, exposure)
            val existedBefore = snapshotExistedBefore()
            val outcomesByIdentity = LinkedHashMap<LogicalObjectKey, MutableList<PromotionWire.ReceiptOutcome>>()
            run.step.identities.forEach { outcomesByIdentity[it] = ArrayList() }
            val added = persistStepEntries(scope, looks, lockedView, effectiveStage, outcomesByIdentity)
            proveTie(looks, lockedView)
            updateEligiblePointers(effectiveStage, added)
            return commitReceiptAndAudit(effectiveStage, added, existedBefore, outcomesByIdentity)
        }

        private fun decideEffectiveStage(
            looks: List<Look>,
            lockedView: LayeredPromotionPinView,
            exposure: RetainedExposure.Complete?,
        ): Boolean {
            val incoming =
                run.decoded.mapIndexed { idx, dec ->
                    PromotionExposureClassifier.IncomingRelease(
                        key = dec.entry.key,
                        name = dec.name,
                        version = dec.entry.version,
                        definition = dec.definition,
                        absent = looks[idx] == Look.ABSENT,
                    )
                }
            val pinsByRelease = run.decoded.associate { (it.entry.key to it.entry.version) to it.declaredPins }
            return exposureClassifier.requiresStagingUnderLock(
                workspaceId = workspaceId,
                family = family,
                incoming = incoming,
                pinsOf = { pinsByRelease.getValue(it.key to it.version) },
                lockedPinView = lockedView,
                registry = run.registry,
                senderStageRequired = run.push.stageRequired,
                retained = exposure?.members.orEmpty().keys,
            )
        }

        private fun snapshotExistedBefore(): Map<LogicalObjectKey, Boolean> =
            run.step.identities.associateWith { key ->
                val liveObj = port.storedObject(workspaceId, PromotionIdentities.legacyIdOf(family, key))
                val stagedExists = stagedVersionRepository?.existsAnyIdentity(workspaceId, family, key) == true
                liveObj != null || stagedExists
            }

        private fun persistStepEntries(
            scope: OwnerScope,
            looks: List<Look>,
            lockedView: LayeredPromotionPinView,
            effectiveStage: Boolean,
            outcomesByIdentity: MutableMap<LogicalObjectKey, MutableList<PromotionWire.ReceiptOutcome>>,
        ): List<DecodedEntry> {
            val added = ArrayList<DecodedEntry>()
            val preparedRows = HashSet<LogicalObjectKey>()
            run.decoded.forEachIndexed { idx, dec ->
                val outcome = persistSingleEntry(scope, dec, looks[idx], lockedView, effectiveStage, preparedRows, added)
                outcomesByIdentity.getValue(dec.entry.key) += outcome
            }
            return added
        }

        @Suppress("LongParameterList")
        private fun persistSingleEntry(
            scope: OwnerScope,
            dec: DecodedEntry,
            look: Look,
            lockedView: LayeredPromotionPinView,
            effectiveStage: Boolean,
            preparedRows: MutableSet<LogicalObjectKey>,
            added: MutableList<DecodedEntry>,
        ): PromotionWire.ReceiptOutcome =
            when (look) {
                Look.DUPLICATE_ELIGIBLE -> recordDuplicate(scope, dec, lockedView, ReleaseVisibility.ELIGIBLE)
                Look.DUPLICATE_STAGED -> recordDuplicate(scope, dec, lockedView, ReleaseVisibility.STAGED)
                Look.ABSENT -> persistAbsentEntry(scope, dec, lockedView, effectiveStage, preparedRows, added)
                Look.CONFLICT -> throw conflictOf(workspaceId, family, port, dec)
            }

        private fun recordDuplicate(
            scope: OwnerScope,
            dec: DecodedEntry,
            lockedView: LayeredPromotionPinView,
            visibility: ReleaseVisibility,
        ): PromotionWire.ReceiptOutcome {
            lockedView.recordVerified(
                OverlayPinEntry(family, ScopedObjectKey(scope, dec.entry.key), dec.name, dec.entry.version, dec.entry.bodyHash, visibility),
            )
            val wireVis =
                if (visibility == ReleaseVisibility.STAGED) PromotionWire.VISIBILITY_STAGED else PromotionWire.VISIBILITY_ELIGIBLE
            return PromotionWire.ReceiptOutcome(dec.entry.version, dec.entry.bodyHash, PromotionWire.RESULT_UNCHANGED, wireVis)
        }

        @Suppress("LongParameterList")
        private fun persistAbsentEntry(
            scope: OwnerScope,
            dec: DecodedEntry,
            lockedView: LayeredPromotionPinView,
            effectiveStage: Boolean,
            preparedRows: MutableSet<LogicalObjectKey>,
            added: MutableList<DecodedEntry>,
        ): PromotionWire.ReceiptOutcome {
            verifyLockedPins(dec, lockedView)
            added += dec
            return if (effectiveStage) {
                stageEntry(scope, dec, lockedView)
                PromotionWire.ReceiptOutcome(
                    dec.entry.version,
                    dec.entry.bodyHash,
                    PromotionWire.RESULT_ADDED,
                    PromotionWire.VISIBILITY_STAGED,
                )
            } else {
                landEligibleEntry(scope, dec, lockedView, preparedRows)
                PromotionWire.ReceiptOutcome(
                    dec.entry.version,
                    dec.entry.bodyHash,
                    PromotionWire.RESULT_ADDED,
                    PromotionWire.VISIBILITY_ELIGIBLE,
                )
            }
        }

        private fun updateEligiblePointers(
            effectiveStage: Boolean,
            added: List<DecodedEntry>,
        ) {
            if (effectiveStage) return
            added.groupBy { it.entry.key }.forEach { (_, addedForObj) ->
                addedForObj.maxByOrNull { it.entry.version }?.let { port.setPointer(workspaceId, it.item) }
            }
        }

        private fun commitReceiptAndAudit(
            effectiveStage: Boolean,
            added: List<DecodedEntry>,
            existedBefore: Map<LogicalObjectKey, Boolean>,
            outcomesByIdentity: Map<LogicalObjectKey, List<PromotionWire.ReceiptOutcome>>,
        ): JsonNode {
            val lakeWarnings = lakeCheckOf(effectiveStage, added)
            val receipt =
                PromotionReceiveHelpers.buildReceipt(
                    push = run.push,
                    payloadSha256 = run.payloadSha256,
                    identities = run.step.identities,
                    existedBefore = existedBefore,
                    outcomesByIdentity = outcomesByIdentity,
                    lakeWarnings = lakeWarnings,
                )
            val receiptBytes = PromotionWireParser.writeCanonicalReceiptBytes(receipt)
            receiveRepository?.let { repo ->
                repo.advanceNextStep(workspaceId, run.operationId, run.push.stepId + 1)
                repo.insertReceipt(
                    workspaceId = workspaceId,
                    operationId = run.operationId,
                    stepId = run.push.stepId,
                    family = run.push.family,
                    formatVersion = run.push.formatVersion,
                    payloadSha256 = run.payloadSha256,
                    receiptBytes = receiptBytes,
                )
            }
            auditLogger.log(
                event = AUDIT_ACCEPTED,
                userId = run.peerActorId,
                details = PromotionReceiveHelpers.auditDetails(run.push.sourceEnv, run.push.workspace, run.peerKeyId, receipt),
            )
            scheduleCacheInvalidation(effectiveStage, added)
            log.info(
                "event=$AUDIT_ACCEPTED source_env={} workspace={} operation_id={} step_id={} family={} added={} unchanged={} staged={}",
                run.push.sourceEnv,
                run.push.workspace,
                run.push.operationId,
                run.push.stepId,
                run.push.family,
                receipt.counts.added,
                receipt.counts.unchanged,
                receipt.counts.staged,
            )
            return PromotionPayloadJson.tree(receiptBytes)
        }

        private fun scheduleCacheInvalidation(
            effectiveStage: Boolean,
            added: List<DecodedEntry>,
        ) {
            if (!effectiveStage && added.isNotEmpty() && TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(
                    object : TransactionSynchronization {
                        override fun afterCommit() {
                            afterCommitInvalidator(workspaceId, family)
                        }
                    },
                )
            }
        }

        private fun lockAndCheckReceive(): JsonNode? {
            val repo = receiveRepository ?: return null
            val existing =
                repo.findReceiveForUpdate(workspaceId, run.operationId)
                    ?: return registerNewReceive(repo)
            checkPeerBinding(existing, run.peerActorId, run.peerKeyId, run.push.operationId)
            repo.findReceipt(workspaceId, run.operationId, run.push.stepId)?.let { winning ->
                if (existing.planSha256 != run.push.planSha256 || winning.payloadSha256 != run.payloadSha256) {
                    throw PromotionReceiveHelpers.receiptConflict(run.push.operationId, run.push.stepId, "concurrent_digest_mismatch")
                }
                return PromotionPayloadJson.tree(winning.receiptBytes)
            }
            checkStoppedOrPlanConflict(
                existing,
                run.push.operationId,
                run.push.stepId,
                run.push.planSha256,
                run.payloadSha256,
                run.push.payloadSha256,
            )
            if (run.push.stepId != existing.nextExpectedStep) {
                throw PromotionReceiveHelpers.targetChanged(
                    "Operation ${run.push.operationId} expects step ${existing.nextExpectedStep}, got step ${run.push.stepId}.",
                    linkedMapOf(
                        "operation_id" to run.push.operationId,
                        "step_id" to run.push.stepId,
                        "expected_step" to existing.nextExpectedStep,
                    ),
                )
            }
            return null
        }

        private fun registerNewReceive(repo: PromotionReceiveRepository): JsonNode? {
            if (run.push.stepId != 1) {
                throw PromotionReceiveHelpers.targetChanged(
                    "New operation ${run.push.operationId} must start at step 1, got step ${run.push.stepId}.",
                    linkedMapOf("operation_id" to run.push.operationId, "step_id" to run.push.stepId, "expected_step" to 1),
                )
            }
            repo.insertReceive(
                workspaceId = workspaceId,
                operationId = run.operationId,
                peerActorId = run.peerActorId,
                peerKeyId = run.peerKeyId,
                targetDeployment = deploymentName,
                planSha256 = run.push.planSha256,
                nextExpectedStep = 1,
            )
            return null
        }

        private fun secondLook(
            dec: DecodedEntry,
            first: Look,
        ): Look {
            val now = classify(workspaceId, family, port, dec)
            if (now == Look.CONFLICT) throw conflictOf(workspaceId, family, port, dec)
            if ((first == Look.DUPLICATE_ELIGIBLE || first == Look.DUPLICATE_STAGED) && now == Look.ABSENT) {
                throw PromotionReceiveHelpers.targetChanged(
                    "The target changed while this step was being checked: release ${dec.entry.version} of '${dec.name}' disappeared.",
                    linkedMapOf("object" to linkedMapOf("family" to family.wire, "id" to dec.entry.id), "version" to dec.entry.version),
                )
            }
            return now
        }

        private fun verifyLockedPins(
            dec: DecodedEntry,
            lockedView: LayeredPromotionPinView,
        ) {
            val res = PromotionPinResolver.verifyLocked(lockedView, dec.declaredPins, dec.entry.wirePins)
            if (res !is LockedPinResult.Verified) {
                throw PromotionReceiveHelpers.lockedPinFailure(family, port, dec, res, run.registry)
            }
        }

        private fun stageEntry(
            scope: OwnerScope,
            dec: DecodedEntry,
            lockedView: LayeredPromotionPinView,
        ) {
            val repo =
                requireNotNull(stagedVersionRepository) {
                    "PromotionStagedVersionRepository is required when staging a release"
                }
            val resolver = stagingValidation?.stagedOnlyPipelineResolver(run.registry) ?: stagedPipelineResolver(repo)
            port.validateForStaging(workspaceId, dec.item, resolver, stagingValidation, run.registry)
            val record =
                PromotionReceiveHelpers.buildStagedRecord(
                    workspaceId = workspaceId,
                    family = family,
                    promotable = run.promotable,
                    formatVersion = run.push.formatVersion,
                    decoded = dec,
                    operationId = run.operationId,
                    stepId = run.push.stepId,
                )
            repo.insertStaged(record)
            lockedView.recordVerified(
                OverlayPinEntry(
                    family = family,
                    key = ScopedObjectKey(scope, dec.entry.key),
                    lookupKey = dec.name,
                    version = dec.entry.version,
                    bodyHash = dec.entry.bodyHash,
                    visibility = ReleaseVisibility.STAGED,
                ),
            )
        }

        private fun stagedPipelineResolver(repo: PromotionStagedVersionRepository): PipelineResolver {
            val deserializer = PipelineDeserializer()
            return PipelineResolver { wsId, name, version ->
                val identity =
                    repo
                        .findByName(wsId, FamilyKey.PIPELINE, name)
                        .maxByOrNull { it.version }
                        ?.canonicalIdentity
                        ?: families
                            .of(FamilyKey.PIPELINE)
                            .identityOf(wsId, name)
                            ?.let { PromotionIdentities.logicalKeyOf(FamilyKey.PIPELINE, it) }
                        ?: return@PipelineResolver null
                val staged =
                    repo.findExact(wsId, FamilyKey.PIPELINE, identity, version)
                        ?: return@PipelineResolver null
                val fam = run.registry.requirePortable(FamilyKey.PIPELINE)
                val decoded =
                    fam.decode(staged.portableBytes, staged.formatVersion, PromotionWireLimits.CODEC) as? PipelineReleasedDef
                        ?: return@PipelineResolver null
                ResolvedPipeline(
                    pipeline = deserializer.readOrThrow(decoded.bodyJson),
                    entityDiscarded = false,
                    callerOutputJson = decoded.callerOutputJson,
                )
            }
        }

        private fun landEligibleEntry(
            scope: OwnerScope,
            dec: DecodedEntry,
            lockedView: LayeredPromotionPinView,
            preparedRows: MutableSet<LogicalObjectKey>,
        ) {
            if (preparedRows.add(dec.entry.key)) {
                val highestAbsent =
                    run.decoded
                        .filterIndexed { i, d -> d.entry.key == dec.entry.key && run.firstLook[i] == Look.ABSENT }
                        .maxByOrNull { it.entry.version }
                        ?: dec
                val stored = port.storedObject(workspaceId, dec.entry.id)
                if (stored?.currentVersion == null) {
                    port.prepareRow(workspaceId, highestAbsent.item, stored != null, run.peerActorId)
                }
            }
            port.land(workspaceId, dec.item, run.peerActorId)
            lockedView.recordVerified(
                OverlayPinEntry(
                    family = family,
                    key = ScopedObjectKey(scope, dec.entry.key),
                    lookupKey = dec.name,
                    version = dec.entry.version,
                    bodyHash = dec.entry.bodyHash,
                    visibility = ReleaseVisibility.ELIGIBLE,
                ),
            )
        }

        private fun proveTie(
            looks: List<Look>,
            lockedView: LayeredPromotionPinView,
        ) {
            if (run.step.identities.size < 2) return
            val scope = OwnerScope.Workspace(workspaceId)
            val carried = run.decoded.map { it.entry.key to it.entry.version }.toSet()
            val rows =
                run.decoded.mapIndexed { idx, dec ->
                    val pins =
                        if (looks[idx] == Look.ABSENT) {
                            dec.entry.wirePins
                        } else {
                            dec.declaredPins.mapNotNull { dp ->
                                val targetKey = lockedView.resolveIdentity(dp.family, dp.lookupKey, dp.directKey)
                                targetKey?.let { key ->
                                    lockedView.findVerifiedRelease(dp.family, key, dp.version)?.let { verified ->
                                        WirePin(dp.family, key.key, dp.version, verified.bodyHash)
                                    }
                                }
                            }
                        }
                    dec.entry.key to pins
                }
            if (!PromotionStepShape.tiedKeys(family, carried, rows)) {
                throw PromotionStepShape.malformed(PromotionStepShape.REASON_OBJECTS_NOT_TIED, "family" to family.wire)
            }
        }

        /**
         * Judges EVERY release this step added against this deployment's lake registry, eligible or staged (R3-D3): an
         * eligible one by the rows its import indexed, a staged one by the same scanner's in-memory answer. `compared` is
         * claimed only when the sender's positions were held against all of them.
         */
        private fun lakeCheckOf(
            effectiveStage: Boolean,
            added: List<DecodedEntry>,
        ): PromotionWire.LakeWarnings {
            val check = lakeCheck ?: return PromotionWire.LakeWarnings.NOT_COMPARED
            val landed = added.mapNotNull { dec -> port.landed(workspaceId, dec.item)?.let { dec to it } }
            val judged = landed.map { (dec, entry) -> if (effectiveStage) entry.copy(references = stagedReferences(dec, entry)) else entry }
            check.refuseUnavailable(judged, PromotionRoutes.of(mapOf(family.wire to run.step.entries.map { it.body })))
            val senderRefs = run.push.lakeReferences ?: return PromotionWire.LakeWarnings.NOT_COMPARED
            return PromotionReceiveHelpers.lakeWarningsOf(
                check.compareResolutions(judged, senderRefs.map(PromotionReceiveHelpers::senderResolution)),
            )
        }

        private fun stagedReferences(
            dec: DecodedEntry,
            entry: LakePromotionCheck.Landed,
        ): List<LakeTableReference> =
            requireNotNull(stagedLakeScan) { "PromotionStagedLakeScan is required when staging a release the lake check judges" }
                .referencesOf(workspaceId, run.registry, entry, dec.definition)
    }

    fun refuseIfAuthoring() {
        if (!authoringEnabled) return
        throw ApiException(
            PipelineErrorCodes.Versioning.PROMOTION_TARGET_IS_AUTHORING,
            "This deployment has authoring enabled (datapipelines.deployment.authoring-enabled=true) and does not " +
                "accept promoted content — dev is where drafts live (versioning D7). Set authoring-enabled=false on " +
                "a promotion receiver.",
            mapOf("authoring_enabled" to true),
        )
    }

    companion object {
        const val AUDIT_ACCEPTED = "auth.promotion.accepted"
        const val DEFAULT_DEPLOYMENT_NAME = "target"
        private const val SHA256_HEX_LEN = 64
        private val ZERO_SHA256 = "0".repeat(SHA256_HEX_LEN)
    }
}

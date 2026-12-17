package co.datapipelines.web.pipelines

import co.datapipelines.application.lake.LakePromotionCheck
import co.datapipelines.application.lake.LakeTableIdentity
import co.datapipelines.application.promotion.PromotionCanonicalJson
import co.datapipelines.application.promotion.StagedVersionRecord
import co.datapipelines.dependencies.DeclaredPin
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LockedPinResult
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.PromotableFamily
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.dependencies.ReleaseVisibility
import co.datapipelines.dependencies.StructuralPinResult
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.release.ReleaseRefusal
import co.datapipelines.web.api.ApiException
import co.datapipelines.web.requestlimits.StrictRequestBodies
import java.time.Instant
import java.util.UUID

/** Shared receipt builders, refusal factories, and staged-row encoders for [PromotionReceiveService]. */
internal object PromotionReceiveHelpers {
    /** Decoded and structurally verified entry of an envelope v1 push step. */
    data class DecodedEntry(
        val entry: PromotionStepShape.Entry,
        val definition: Any,
        val name: String,
        val displayName: String,
        val declaredPins: List<DeclaredPin>,
        val item: StepItem,
    )

    enum class Look {
        ABSENT,
        DUPLICATE_ELIGIBLE,
        DUPLICATE_STAGED,
        CONFLICT,
    }

    fun buildReceipt(
        push: PromotionWire.PushStep,
        payloadSha256: String,
        identities: List<LogicalObjectKey>,
        existedBefore: Map<LogicalObjectKey, Boolean>,
        outcomesByIdentity: Map<LogicalObjectKey, List<PromotionWire.ReceiptOutcome>>,
        lakeWarnings: PromotionWire.LakeWarnings,
    ): PromotionWire.StepReceipt {
        val objects =
            identities.map { key ->
                PromotionWire.ReceiptObject(
                    identity = key.components,
                    objectCreated = existedBefore[key] != true,
                    outcomes = outcomesByIdentity.getValue(key),
                    metadata = emptyMap(),
                )
            }
        var added = 0
        var unchanged = 0
        var staged = 0
        objects.forEach { obj ->
            obj.outcomes.forEach { out ->
                if (out.result == PromotionWire.RESULT_ADDED) added++ else unchanged++
                if (out.visibility == PromotionWire.VISIBILITY_STAGED) staged++
            }
        }
        return PromotionWire.StepReceipt(
            envelopeVersion = PromotionWire.ENVELOPE_VERSION,
            operationId = push.operationId,
            stepId = push.stepId,
            planSha256 = push.planSha256,
            payloadSha256 = payloadSha256,
            workspace = push.workspace,
            family = push.family,
            formatVersion = push.formatVersion,
            objects = objects,
            counts = PromotionWire.ReceiptCounts(objects.size, added, unchanged, staged),
            lakeWarnings = lakeWarnings,
        )
    }

    fun buildReconcileStopped(req: PromotionWire.ReconcileRequest): PromotionWire.ReconcileStopped =
        PromotionWire.ReconcileStopped(
            envelopeVersion = PromotionWire.ENVELOPE_VERSION,
            reconcileOnly = true,
            workspace = req.workspace,
            sourceEnv = req.sourceEnv,
            operationId = req.operationId,
            stepId = req.stepId,
            planSha256 = req.planSha256,
            payloadSha256 = req.payloadSha256,
            result = PromotionWire.RECONCILE_RESULT_STOPPED,
        )

    @Suppress("UNCHECKED_CAST", "LongParameterList")
    fun buildStagedRecord(
        workspaceId: UUID,
        family: FamilyKey,
        promotable: PromotableFamily<*>,
        formatVersion: Int,
        decoded: DecodedEntry,
        operationId: UUID,
        stepId: Int,
    ): StagedVersionRecord {
        val typed = promotable as PromotableFamily<Any>
        val scope = OwnerScope.Workspace(workspaceId)
        val portableBytes = typed.encode(decoded.definition, formatVersion)
        val pinsJson = encodePinsJson(decoded.entry.wirePins)
        val reqsJson = encodeRequirementsJson(typed.requirements(scope, decoded.definition))
        val factsJson = encodeImpactFactsJson(typed.impact(scope, decoded.definition))
        return StagedVersionRecord(
            workspaceId = workspaceId,
            family = family,
            canonicalIdentity = decoded.entry.key,
            logicalName = decoded.name,
            displayName = decoded.displayName,
            version = decoded.entry.version,
            portableBytes = portableBytes,
            bodyHash = decoded.entry.bodyHash,
            formatVersion = formatVersion,
            pinsJson = pinsJson,
            localRequirementsJson = reqsJson,
            impactFactsJson = factsJson,
            sourceOperationId = operationId,
            sourceStepId = stepId,
            stagedAt = Instant.EPOCH,
        )
    }

    private fun encodePinsJson(wirePins: List<co.datapipelines.dependencies.WirePin>): String =
        canonicalJsonOf(
            wirePins.map { pin ->
                linkedMapOf(
                    "family" to pin.family.wire,
                    "identity" to pin.identity.components,
                    "version" to pin.version,
                    "body_hash" to pin.bodyHash,
                )
            },
        )

    private fun encodeRequirementsJson(requirements: List<co.datapipelines.dependencies.LocalRequirement>): String =
        canonicalJsonOf(requirements.map { req -> linkedMapOf("kind" to req.kind, "name" to req.name) })

    private fun encodeImpactFactsJson(facts: co.datapipelines.dependencies.ImpactFacts): String =
        canonicalJsonOf(
            linkedMapOf(
                "bindings" to facts.bindings,
                "policy_references" to facts.policyReferences,
                "uncertain" to facts.uncertain,
                "notes" to facts.notes,
            ),
        )

    private fun canonicalJsonOf(value: Any): String =
        String(PromotionCanonicalJson.encode(PromotionWireParser.EXACT_STRICT_MAPPER.valueToTree(value), PromotionWireLimits.DERIVED))

    fun auditDetails(
        sourceEnv: String,
        workspace: String,
        peerKeyId: String,
        receipt: PromotionWire.StepReceipt,
    ): Map<String, Any?> =
        linkedMapOf(
            "source_env" to sourceEnv,
            "workspace" to workspace,
            "peer_key_id" to peerKeyId,
            "operation_id" to receipt.operationId,
            "step_id" to receipt.stepId,
            "plan_sha256" to receipt.planSha256,
            "payload_sha256" to receipt.payloadSha256,
            "family" to receipt.family,
            "format_version" to receipt.formatVersion,
            "counts" to
                linkedMapOf(
                    "objects" to receipt.counts.objects,
                    "added" to receipt.counts.added,
                    "unchanged" to receipt.counts.unchanged,
                    "staged" to receipt.counts.staged,
                ),
            "lake_compared" to receipt.lakeWarnings.compared,
            "lake_warnings" to receipt.lakeWarnings.total,
            "objects" to
                receipt.objects.map { row ->
                    linkedMapOf(
                        "identity" to row.identity,
                        "object_created" to row.objectCreated,
                        "outcomes" to
                            row.outcomes.map { out ->
                                linkedMapOf(
                                    "version" to out.version,
                                    "body_hash" to out.bodyHash,
                                    "result" to out.result,
                                    "visibility" to out.visibility,
                                )
                            },
                    )
                },
        )

    fun structuralFailure(
        family: FamilyKey,
        entry: PromotionStepShape.Entry,
        result: StructuralPinResult,
    ): ApiException =
        when (result) {
            is StructuralPinResult.Missing -> {
                PromotionStepShape.malformed(PromotionStepShape.REASON_PINS_MISSING, "family" to family.wire, "version" to entry.version)
            }

            is StructuralPinResult.Mismatch -> {
                PromotionStepShape.malformed(PromotionStepShape.REASON_PINS_MISMATCH, "family" to family.wire, "version" to entry.version)
            }

            is StructuralPinResult.Valid -> {
                error("Valid result is not a failure")
            }
        }

    fun lockedPinFailure(
        stepFamily: FamilyKey,
        port: PromotionStepPort,
        decoded: DecodedEntry,
        result: LockedPinResult,
        registry: PromotableFamilyRegistry,
    ): RuntimeException =
        when (result) {
            is LockedPinResult.MissingDependency -> missingDependencyFailure(stepFamily, port, decoded, result, registry)
            is LockedPinResult.IdentityMismatch -> identityMismatchFailure(result)
            is LockedPinResult.VersionConflict -> versionConflictFailure(stepFamily, decoded, result, registry)
            is LockedPinResult.Verified -> error("Verified result is not a failure")
        }

    private fun missingDependencyFailure(
        stepFamily: FamilyKey,
        port: PromotionStepPort,
        decoded: DecodedEntry,
        result: LockedPinResult.MissingDependency,
        registry: PromotableFamilyRegistry,
    ): RuntimeException {
        val synthetic =
            PlannedPin(
                result.declared.family,
                result.declared.lookupKey,
                result.declared.version,
                result.declared.directKey?.encode() ?: result.declared.lookupKey,
                "",
            )
        return port.missingDependency(decoded.item, synthetic)
            ?: ApiException(
                PromotionFamilies.releaseCode(stepFamily, ReleaseRefusal.DEPENDENCY_NOT_RELEASED, registry),
                "Release ${decoded.entry.version} of '${decoded.name}' pins ${result.declared.family.wire} " +
                    "'${result.declared.lookupKey}' at version ${result.declared.version}, which this server does not store. " +
                    "Promote it first. Nothing was saved.",
                linkedMapOf(
                    "pin" to
                        linkedMapOf(
                            "family" to result.declared.family.wire,
                            "key" to result.declared.lookupKey,
                            "version" to result.declared.version,
                        ),
                    "pinned_by" to
                        linkedMapOf(
                            "family" to stepFamily.wire,
                            "id" to decoded.entry.id,
                            "version" to decoded.entry.version,
                        ),
                ),
            )
    }

    private fun identityMismatchFailure(result: LockedPinResult.IdentityMismatch): ApiException =
        ApiException(
            PipelineErrorCodes.Versioning.PROMOTION_PIN_IDENTITY_MISMATCH,
            "The ${result.declared.family.wire} '${result.declared.lookupKey}' this step pins is another object on this server. " +
                "Nothing was saved.",
            linkedMapOf(
                "family" to result.declared.family.wire,
                "key" to result.declared.lookupKey,
                "expected_id" to PromotionIdentities.legacyIdOf(result.declared.family, result.expectedId),
                "found_id" to PromotionIdentities.legacyIdOf(result.declared.family, result.foundId),
            ),
        )

    private fun versionConflictFailure(
        stepFamily: FamilyKey,
        decoded: DecodedEntry,
        result: LockedPinResult.VersionConflict,
        registry: PromotableFamilyRegistry,
    ): ApiException =
        ApiException(
            PromotionFamilies.conflictCode(result.declared.family, registry),
            "Release ${result.declared.version} of ${result.declared.family.wire} '${result.declared.lookupKey}' " +
                "is stored on this server with other content than release ${decoded.entry.version} of '${decoded.name}' pins. " +
                "Nothing was saved.",
            linkedMapOf(
                "object" to
                    linkedMapOf(
                        "family" to result.declared.family.wire,
                        "id" to PromotionIdentities.legacyIdOf(result.declared.family, result.resolvedKey.key),
                        "name" to result.declared.lookupKey,
                    ),
                "version" to result.declared.version,
                "pinned_by" to
                    linkedMapOf(
                        "family" to stepFamily.wire,
                        "id" to decoded.entry.id,
                        "version" to decoded.entry.version,
                    ),
            ),
        )

    fun receiptConflict(
        operationId: String,
        stepId: Int,
        reason: String,
    ): ApiException =
        ApiException(
            PipelineErrorCodes.Versioning.PROMOTION_RECEIPT_CONFLICT,
            "Step $stepId of operation $operationId conflicts with a previously recorded receipt or plan ($reason). Nothing was saved.",
            linkedMapOf("operation_id" to operationId, "step_id" to stepId, "reason" to reason),
        )

    fun peerForbidden(operationId: String): ApiException =
        ApiException(
            PipelineErrorCodes.Auth.PROMOTION_KEY_INVALID,
            "Operation $operationId is bound to another promotion peer. Nothing was saved.",
            linkedMapOf("operation_id" to operationId),
        )

    fun targetChanged(
        message: String,
        details: Map<String, Any?>,
    ): ApiException = ApiException(PipelineErrorCodes.Versioning.PROMOTION_TARGET_CHANGED, message, details)

    fun refuseEmptyNamespace(rows: List<PromotionWire.LakeReference>) {
        val expected = "a non-empty array"
        rows.forEachIndexed { index, row ->
            if (row.resolved.namespace.isEmpty()) {
                val path = "lake_references[$index].resolved.namespace"
                throw ApiException(
                    PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE,
                    "'$path' must be $expected.",
                    mapOf("reason" to StrictRequestBodies.REASON_WRONG_TYPE, "path" to path, "expected" to expected),
                )
            }
        }
    }

    fun senderResolution(row: PromotionWire.LakeReference) =
        LakePromotionCheck.SenderResolution(
            family = row.family,
            name = row.name,
            version = row.version,
            nodeId = row.nodeId,
            selector = row.selector,
            datasource = row.datasource,
            writtenCatalog = row.written.catalog,
            writtenSchema = row.written.schema,
            writtenTable = row.written.table,
            resolved = LakeTableIdentity(row.resolved.namespace, row.resolved.table),
        )

    fun lakeWarningsOf(comparison: LakePromotionCheck.ResolutionComparison) =
        PromotionWire.LakeWarnings(
            compared = true,
            total = comparison.total,
            rows =
                comparison.rows.map { warning ->
                    PromotionWire.LakeWarning(
                        family = warning.family,
                        name = warning.name,
                        version = warning.version,
                        nodeId = warning.nodeId,
                        selector = warning.selector,
                        datasource = warning.datasource,
                        written = PromotionWire.LakeWrittenName(warning.writtenCatalog, warning.writtenSchema, warning.writtenTable),
                        sender = PromotionWire.LakeIdentity(warning.sender.namespace, warning.sender.table),
                        target = PromotionWire.LakeIdentity(warning.target.namespace, warning.target.table),
                    )
                },
        )

    fun visibilityWire(visibility: ReleaseVisibility): String =
        if (visibility == ReleaseVisibility.STAGED) PromotionWire.VISIBILITY_STAGED else PromotionWire.VISIBILITY_ELIGIBLE
}

package co.datapipelines.web.pipelines

import co.datapipelines.executor.MAX_RECORDED_COLUMN_NAME_LENGTH
import co.datapipelines.executor.MAX_RECORDED_SCHEMA_COLUMNS
import co.datapipelines.executor.ResultConfig
import co.datapipelines.executor.ResultRetentionPolicy
import co.datapipelines.pipeline.ContextKeys
import co.datapipelines.pipeline.CreateLifecycle
import co.datapipelines.pipeline.DryRenderOutcome
import co.datapipelines.pipeline.NewPipeline
import co.datapipelines.pipeline.NodeType
import co.datapipelines.pipeline.OrgContext
import co.datapipelines.pipeline.Pipeline
import co.datapipelines.pipeline.PipelineDeserializer
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineJson
import co.datapipelines.pipeline.PipelineNames
import co.datapipelines.pipeline.PipelineRecord
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineResolver
import co.datapipelines.pipeline.PipelineSerializer
import co.datapipelines.pipeline.PipelineValidator
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.RequestLimits
import co.datapipelines.pipeline.TemplateDryRenderer
import co.datapipelines.pipeline.TemplateLookup
import co.datapipelines.pipeline.TemplateType
import co.datapipelines.pipeline.ValidationResult
import co.datapipelines.pipeline.WriteSurface
import co.datapipelines.pipeline.referencedContextKeys
import co.datapipelines.pipeline.release.GuardedTransaction
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.pipeline.release.ReleaseMutationGuard
import co.datapipelines.pipeline.release.ReleasedVersion
import co.datapipelines.pipeline.release.ReleasedVersionObserver
import co.datapipelines.pipeline.release.StagedVersionReservation
import co.datapipelines.pipeline.sampleContext
import co.datapipelines.typesystem.LogicalType
import co.datapipelines.web.api.ApiErrors
import co.datapipelines.web.api.ApiException
import co.datapipelines.web.api.RequestBodies
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.springframework.dao.DuplicateKeyException
import org.springframework.transaction.support.TransactionOperations
import java.time.Instant
import java.util.UUID

/**
 * The pipeline **import** act (rest-api.md §5.8, versioning §9), lifted out of
 * [PipelineTransferController] so a second caller can perform it.
 *
 * ## Two modes, decided by the payload
 *
 * - **Version-less** (the historical shape): allocate the next local version. An `id` that
 *   exists appends to that pipeline; otherwise the pipeline is created under that id.
 * - **Preserved-version** (versioning §9.2, D5): when the payload carries `version` —
 *   promotion always sends it, and so does export — the version number is **honored**:
 *   imports never renumber, because cross-environment renumbering silently breaks template
 *   pins (§9.1's verified latent defect). `body_hash` must ride along and is recomputed
 *   from the payload body (`pipeline.import.hash_mismatch` on a mismatch — the transfer-
 *   corruption and canonicalization-drift catcher). `released_at` is honored so §8's
 *   draft-run derivation stays truthful on the target.
 *
 * The D9 example seeder (`ExampleContentSeeder`) supplies the freshly provisioned personal
 * workspace and its owner through this same path; extracting it — rather than letting the
 * seeder re-implement an import — is what keeps the §12 validation, the id-collision
 * handling and the §13.2 error re-labelling identical on both paths.
 *
 * Everything HTTP stays in the controller: this returns [Imported] and lets the caller
 * decide between `201` and `200`.
 */
class PipelineImportService(
    private val pipelines: PipelineRepository,
    private val validator: PipelineValidator,
    private val deserializer: PipelineDeserializer = PipelineDeserializer(),
    private val serializer: PipelineSerializer = PipelineSerializer(),
    /**
     * The RECEIVING deployment's org tier (calculators design §0.5). Defaulted so the many
     * direct constructions keep compiling; production wires the bound one, which is the whole
     * point — the check below is about what THIS deployment provides, not what the sender did.
     */
    private val orgContext: OrgContext = OrgContext.DEFAULTS,
    /** Null disables the §0.5 bind scan — the seeder path, whose content is authored here. */
    private val templates: TemplateDryRenderer? = null,
    /**
     * #517 — the import's metadata transaction (a `TransactionTemplate` over `metadataTransactionManager` in production)
     * and the workspace writer guard it acquires first (record §4.3: imports are pin-affecting writers). A promotion
     * receive's outer transaction is joined. The defaults run directly, as a directly constructed test always did.
     */
    private val transactions: TransactionOperations = GuardedTransaction.DIRECT,
    private val guard: ReleaseMutationGuard = ReleaseMutationGuard.NONE,
    /**
     * #778 — told of the RELEASED version every import lands or re-confirms, inside the import's transaction: the lake
     * reference scanner indexes it against THIS deployment's registry, and a scanner that throws rolls the import back
     * (the owner's 2026-11-02 seam ruling). [ReleasedVersionObserver.NONE] for a directly constructed test.
     */
    private val observer: ReleasedVersionObserver = ReleasedVersionObserver.NONE,
    /**
     * #1287 — local result retention policy evaluated before persistence on import and promotion receipt
     * (409 `pipeline.import.result_policy_conflict`).
     */
    private val resultRetentionPolicy: ResultRetentionPolicy = ResultRetentionPolicy(ResultConfig()),
    private val stagedReservation: StagedVersionReservation = StagedVersionReservation.NONE,
) {
    /**
     * What the import stored, plus whether the pipeline row was created (`201`) or gained a version (`200`). [version]
     * (#778) is the RELEASED version number the import landed or found identical — the preserved number when the
     * payload carried one, which need not be [PipelineRecord.currentVersion].
     */
    data class Imported(
        val record: PipelineRecord,
        val canonical: String,
        val created: Boolean,
        val version: Int,
    )

    /**
     * Imports [body] — the portable pipeline JSON — into [workspaceId] on behalf of [actorId].
     *
     * @throws ApiException / `PipelineValidationException` exactly as the endpoint always has.
     */
    @Suppress("ThrowsCount", "LongMethod") // a boundary maps each distinct failure to its own catalogued 4xx
    fun import(
        body: String,
        workspaceId: UUID,
        actorId: UUID,
    ): Imported {
        val tree =
            RequestBodies.readTree(REQUEST_MAPPER, body, ApiErrors::malformedPipelineBody) as? ObjectNode
                ?: throw ApiErrors.malformedPipelineBody(IllegalArgumentException("not an object"))
        val requestedId =
            tree.remove("id")?.takeIf { it.isTextual }?.let { raw ->
                runCatching { UUID.fromString(raw.asText()) }.getOrNull()
                    ?: throw ApiException(
                        PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE,
                        "The import payload's 'id' is not a UUID.",
                        mapOf("id" to raw.asText().take(MAX_ECHOED_ID_CHARS)),
                    )
            }
        val preserved = preservedVersion(tree)
        SERVER_FIELDS.forEach(tree::remove)

        val pipeline = deserializer.readOrThrow(MAPPER.writeValueAsString(tree))
        // #517: validation reads every pin target, so it runs under the guard with the write.
        return GuardedTransaction.run(transactions, guard, workspaceId, ReleaseFamily.PIPELINE) {
            validateAndLand(workspaceId, requestedId, pipeline, preserved, actorId)
        }
    }

    /**
     * #523 (promotion-tree-walk R7.2) — one STEP entry of the pipeline family, read once, outside any transaction: the id,
     * the exact version and its preserved members, the body the family's own deserializer reads, its canonical form and
     * the hash recomputed by this deployment (a declared hash that differs is the import's own `hash_mismatch`). The
     * receiver has removed `pins` by name and checked `id` and `version` (§A rows 8 and 9).
     */
    @Suppress("ThrowsCount") // a bad id, a missing hash and a mismatched hash are the import's own three refusals
    fun readStepEntry(entry: ObjectNode): StepRelease {
        val tree = entry.deepCopy()
        val id =
            tree.remove("id")?.takeIf { it.isTextual }?.let { runCatching { UUID.fromString(it.asText()) }.getOrNull() }
                ?: throw ApiException(
                    PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE,
                    "The step entry's 'id' is not a UUID.",
                    mapOf("id" to (entry.get("id")?.asText() ?: "").take(MAX_ECHOED_ID_CHARS)),
                )
        val preserved = checkNotNull(preservedVersion(tree)) { "a step entry carries its version (§A row 9)" }
        SERVER_FIELDS.forEach(tree::remove)
        val pipeline = deserializer.readOrThrow(MAPPER.writeValueAsString(tree))
        val canonical = serializer.write(pipeline)
        val declared =
            preserved.bodyHash
                ?: throw ApiException(
                    PipelineErrorCodes.Import.HASH_MISMATCH,
                    "An import payload carrying 'version' must also carry its 'body_hash'.",
                    mapOf("reason" to "body_hash_missing", "pipeline_version" to preserved.version),
                )
        val recomputed = pipelines.computeBodyHash(canonical)
        if (recomputed != declared) {
            throw ApiException(
                PipelineErrorCodes.Import.HASH_MISMATCH,
                "The import payload's declared body_hash does not match its body.",
                mapOf(
                    "declared_body_hash" to declared.take(MAX_ECHOED_ID_CHARS),
                    "recomputed_body_hash" to recomputed.take(MAX_ECHOED_ID_CHARS),
                    "pipeline_version" to preserved.version,
                ),
            )
        }
        return StepRelease(id, preserved.version, recomputed, pipeline, canonical, preserved.releasedAt, preserved.callerOutputJson)
    }

    /**
     * #523 — one release of a step, as [readStepEntry] read it. [pipeline] is the body the family's validator judges;
     * [canonical] the stored form; [bodyHash] the hash this deployment recomputed (equal to the declared one).
     */
    data class StepRelease(
        val id: UUID,
        val version: Int,
        val bodyHash: String,
        val pipeline: Pipeline,
        val canonical: String,
        val releasedAt: Instant?,
        val callerOutputJson: String?,
    )

    /**
     * #523 (R7.4 (iii)) — an ABSENT release of a step, landed in the CALLER's transaction (the step's one transaction,
     * under the writer guard it took): the family's own import validation — the org keys, the validator over the rows
     * this transaction has written — then ONE version row at its exact number. No pointer and no name are written here:
     * the registry row exists already (created or renamed at (ii-a)), and the pointer is the step's last write (O13).
     * A number taken between the classification and the insert is the import's own version conflict.
     */
    fun landStepRelease(
        workspaceId: UUID,
        release: StepRelease,
        actorId: UUID,
    ) {
        refuseMissingContextKeys(release.pipeline, workspaceId)
        importValidation(release.pipeline.name, validator.validate(release.pipeline, workspaceId)).orThrow()
        requireImportResultPolicy(workspaceId, release.pipeline, release.bodyHash)
        val preserved = Preserved(release.version, release.bodyHash, release.releasedAt, release.callerOutputJson)
        val inserted =
            try {
                pipelines.insertStepVersion(
                    workspaceId,
                    release.id,
                    release.version,
                    release.canonical,
                    release.bodyHash,
                    release.releasedAt,
                    actorId,
                    release.callerOutputJson,
                )
            } catch (e: DuplicateKeyException) {
                throw versionConflict(pipelines.findVersionDetail(workspaceId, release.id, release.version), preserved, e)
            } ?: throw versionConflict(pipelines.findVersionDetail(workspaceId, release.id, release.version), preserved, null)
        check(
            pipelines.recordManagedLakeWrites(
                workspaceId,
                release.id,
                inserted.version,
                release.canonical,
                validator.writesManagedLake(release.pipeline, workspaceId),
            ) == 1,
        )
        observer.released(ReleasedVersion(workspaceId, ReleaseFamily.PIPELINE, release.id, inserted.version))
    }

    /**
     * #523 (R7.4 (ii-a)) — the registry row of a pipeline the step will give a pointer, written BEFORE any entry of the
     * step is validated, under the name of [highest] (the release the pointer will name): created when [stored] is
     * false, renamed while it has no pointer otherwise. A name another pipeline holds is
     * `pipeline.validation.duplicate_name`, never a version conflict; an id held elsewhere is the import's `id` answer.
     * True when the row was created.
     */
    fun prepareStepRow(
        workspaceId: UUID,
        highest: StepRelease,
        stored: Boolean,
        actorId: UUID,
    ): Boolean {
        if (stored) {
            pipelines.renameStepPipeline(workspaceId, highest.id, highest.pipeline.name)
            return false
        }
        try {
            pipelines.createStepPipeline(workspaceId, NewPipeline.from(highest.pipeline, ownerId = actorId, id = highest.id))
        } catch (e: DuplicateKeyException) {
            throw idAlreadyTaken(highest.id, e)
        }
        return true
    }

    /** #523 — the import's own version-conflict answer for [release] against what is stored at its number. */
    fun stepConflict(
        workspaceId: UUID,
        release: StepRelease,
    ): ApiException =
        versionConflict(
            pipelines.findVersionDetail(workspaceId, release.id, release.version),
            Preserved(release.version, release.bodyHash, release.releasedAt, release.callerOutputJson),
            null,
        )

    /**
     * #1291 A4 — validates a staged pipeline release over promotion-only dependency overlays without writing runtime
     * tables or touching warm template caches.
     */
    fun validateForStaging(
        workspaceId: UUID,
        release: StepRelease,
        templatesOverlay: TemplateDryRenderer,
        pipelinesOverlay: PipelineResolver,
        pipelineNamesOverlay: PipelineNames,
    ) {
        refuseMissingContextKeys(release.pipeline, workspaceId, templatesOverlay)
        val overlaid = validator.over(templatesOverlay, pipelinesOverlay, pipelineNamesOverlay)
        importValidation(release.pipeline.name, overlaid.validate(release.pipeline, workspaceId)).orThrow()
        requireImportResultPolicy(workspaceId, release.pipeline, release.bodyHash)
    }

    /**
     * #1287 — checks local result retention policy for a promotion step release before persistence.
     */
    fun requireStepResultPolicy(
        workspaceId: UUID,
        release: StepRelease,
    ) {
        requireImportResultPolicy(workspaceId, release.pipeline, release.bodyHash)
    }

    private fun validateAndLand(
        workspaceId: UUID,
        requestedId: UUID?,
        pipeline: Pipeline,
        preserved: Preserved?,
        actorId: UUID,
    ): Imported {
        // BEFORE §12: a body that binds an org key this deployment does not define is a
        // configuration conflict (409), not an authoring defect (400), and the two have different
        // people fixing them. The validator would also refuse it — as an unknown reference — so
        // the order here is what decides which answer the operator gets.
        refuseMissingContextKeys(pipeline, workspaceId)
        importValidation(pipeline.name, validator.validate(pipeline, workspaceId)).orThrow()
        val canonical = serializer.write(pipeline)
        val policyBodyHash =
            if (pipeline.settings.result?.isPolicyControlled == true) {
                preserved?.bodyHash ?: pipelines.computeBodyHash(canonical)
            } else {
                null
            }
        requireImportResultPolicy(workspaceId, pipeline, policyBodyHash)
        stagedReservation.requireNameNotStaged(workspaceId, "pipeline", pipeline.name, requestedId?.let { listOf(it.toString()) })
        if (requestedId != null && preserved != null) {
            stagedReservation.requireVersionNotStaged(workspaceId, "pipeline", listOf(requestedId.toString()), preserved.version, "import")
        }

        val imported =
            if (preserved != null) {
                importPreserved(workspaceId, requestedId, pipeline, canonical, preserved, actorId)
            } else {
                importNextLocal(workspaceId, requestedId, pipeline, canonical, actorId)
            }
        stagedReservation.requireVersionNotStaged(
            workspaceId,
            "pipeline",
            listOf(imported.record.id.toString()),
            imported.version,
            "import",
        )
        check(
            pipelines.recordManagedLakeWrites(
                workspaceId,
                imported.record.id,
                imported.version,
                canonical,
                validator.writesManagedLake(pipeline, workspaceId),
            ) == 1,
        )
        observer.released(ReleasedVersion(workspaceId, ReleaseFamily.PIPELINE, imported.record.id, imported.version))
        return imported
    }

    private fun requireImportResultPolicy(
        workspaceId: UUID,
        pipeline: Pipeline,
        bodyHash: String?,
    ) {
        resultRetentionPolicy.requireForImportOrPromotion(
            workspaceId = workspaceId,
            pipelineName = pipeline.name,
            bodyHash = bodyHash,
            resultSettings = pipeline.settings.result,
        )
    }

    /** The §9.2 payload: `version` plus the `body_hash` / `released_at` / `caller_output` (#328) that ride with it. */
    private data class Preserved(
        val version: Int,
        val bodyHash: String?,
        val releasedAt: Instant?,
        /** #328 — the validated D2 record JSON, or null when the payload carries none. */
        val callerOutputJson: String? = null,
    )

    /** The textual value of [field] when present as a JSON string, else null. */
    private fun textual(
        tree: ObjectNode,
        field: String,
    ): String? = tree.get(field)?.takeIf { it.isTextual }?.asText()

    private fun preservedVersion(tree: ObjectNode): Preserved? {
        val versionNode = tree.get("version") ?: return null
        if (!versionNode.isInt || versionNode.asInt() < 1) {
            throw ApiException(
                PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE,
                "'version', when present on an import payload, must be a positive integer.",
                mapOf("version" to versionNode.asText().take(MAX_ECHOED_ID_CHARS)),
            )
        }
        return Preserved(
            version = versionNode.asInt(),
            bodyHash = textual(tree, "body_hash"),
            releasedAt = textual(tree, "released_at")?.let(Instant::parse),
            callerOutputJson = callerOutputRecord(tree),
        )
    }

    /**
     * #328 — the payload's `caller_output` record, read and VALIDATED before the strip
     * (refuse at the entry point: a malformed record refuses the import — and, on promotion,
     * the whole batch — and nothing unchecked is ever stored). The shape is the D2 array:
     * at most [MAX_RECORDED_SCHEMA_COLUMNS] entries of
     * `{name, type, nullable}` — a non-empty name at most
     * [MAX_RECORDED_COLUMN_NAME_LENGTH] characters, `type` a
     * `LogicalType` wire value, `nullable` boolean or null. The bounds are the ONE spelling
     * the writer (`ExecutionRepository.recordedSchemaJson`) and this reader share.
     */
    private fun callerOutputRecord(tree: ObjectNode): String? {
        val node = tree.get("caller_output") ?: return null
        if (!node.isArray) {
            throw malformedCallerOutput(
                "'caller_output', when present on an import payload, must be an array of {name, type, nullable} columns.",
                "caller_output" to node.toString().take(MAX_ECHOED_ID_CHARS),
            )
        }
        if (node.size() > MAX_RECORDED_SCHEMA_COLUMNS) {
            throw malformedCallerOutput(
                "'caller_output' carries ${node.size()} columns; at most ${MAX_RECORDED_SCHEMA_COLUMNS} are recorded.",
                "count" to node.size(),
                "max" to MAX_RECORDED_SCHEMA_COLUMNS,
            )
        }
        node.forEach(::callerOutputColumn)
        return node.toString()
    }

    /** One `{name, type, nullable}` entry of the payload's `caller_output` record (#328). */
    private fun callerOutputColumn(column: JsonNode) {
        columnDefect(column)?.let { throw it }
    }

    /** The entry's first shape defect, or null when it conforms to the D2 record (#328). */
    private fun columnDefect(column: JsonNode): ApiException? {
        if (!column.isObject) {
            return malformedCallerOutput(
                "'caller_output' entries must be objects of {name, type, nullable}.",
                "caller_output" to column.toString().take(MAX_ECHOED_ID_CHARS),
            )
        }
        val name = column.path("name").textValue()
        if (name.isNullOrBlank() || name.length > MAX_RECORDED_COLUMN_NAME_LENGTH) {
            return malformedCallerOutput(
                "'caller_output' column names must be 1..${MAX_RECORDED_COLUMN_NAME_LENGTH} characters.",
                "name" to (name ?: "").take(MAX_ECHOED_ID_CHARS),
            )
        }
        val type = column.path("type").textValue()
        if (type.isNullOrBlank() || runCatching { LogicalType.fromWire(type) }.getOrNull() == null) {
            return malformedCallerOutput(
                "'caller_output' column '$name' carries an unknown type; use a LogicalType wire value.",
                "name" to name.take(MAX_ECHOED_ID_CHARS),
                "type" to (type ?: "").take(MAX_ECHOED_ID_CHARS),
            )
        }
        val nullable = column.get("nullable")
        return if (nullable != null && !nullable.isNull && !nullable.isBoolean) {
            malformedCallerOutput(
                "'caller_output' column '$name' carries a non-boolean 'nullable'.",
                "name" to name.take(MAX_ECHOED_ID_CHARS),
            )
        } else {
            null
        }
    }

    /** The one catalogued shape refusal for a malformed `caller_output` record (#328). */
    private fun malformedCallerOutput(
        message: String,
        vararg details: Pair<String, Any?>,
    ): ApiException = ApiException(PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE, message, details.toMap())

    /** Version-less import — today's allocate-next-local behavior (§9.2: "when absent"). */
    private fun importNextLocal(
        workspaceId: UUID,
        requestedId: UUID?,
        pipeline: Pipeline,
        canonical: String,
        actorId: UUID,
    ): Imported {
        val existing = requestedId?.let { pipelines.findById(workspaceId, it) }
        val record =
            if (existing != null) {
                pipelines.appendReleasedVersion(workspaceId, existing.id, pipeline, canonical, actorId)
                    ?: throw ApiErrors.pipelineNotFound(existing.id.toString())
            } else {
                try {
                    pipelines.create(
                        workspaceId,
                        NewPipeline.from(pipeline, ownerId = actorId, id = requestedId ?: UUID.randomUUID()),
                        canonical,
                        actorId,
                        // Not authoring (D55): an import carries content that was released where it
                        // came from, and the seeders ride this very path — the system actor is not
                        // an agent asking for a review, so version 1 lands RELEASED. The via stamp
                        // keeps the RELEASED arm's default: an import is not a keyed surface (§3.7).
                        CreateLifecycle.RELEASED,
                        WriteSurface.SESSION,
                    )
                } catch (e: DuplicateKeyException) {
                    throw idAlreadyTaken(requestedId, e)
                }
            }
        val version = checkNotNull(record.currentVersion) { "an import's pipeline row carries its RELEASED version" }
        return Imported(record = record, canonical = canonical, created = existing == null, version = version)
    }

    /**
     * Preserved-version import — §9.2's table, row by row. Version numbers are global
     * identities (D5): gaps below `current_version` are expected and harmless, a local
     * DRAFT is never clobbered, consumed (DISCARDED) numbers are never reused, and a
     * same-hash re-import of an old export is an idempotent no-op.
     */
    @Suppress("ThrowsCount", "LongMethod") // each §9.2 row is its own refusal; the length is the conflict table made literal
    private fun importPreserved(
        workspaceId: UUID,
        requestedId: UUID?,
        pipeline: Pipeline,
        canonical: String,
        preserved: Preserved,
        actorId: UUID,
    ): Imported {
        // Hash recompute guard — catches transfer corruption and canonicalization drift in
        // one place, before any classification.
        val declared =
            preserved.bodyHash
                ?: throw ApiException(
                    PipelineErrorCodes.Import.HASH_MISMATCH,
                    "An import payload carrying 'version' must also carry its 'body_hash'.",
                    mapOf("reason" to "body_hash_missing", "pipeline_version" to preserved.version),
                )
        val recomputed = pipelines.computeBodyHash(canonical)
        if (recomputed != declared) {
            throw ApiException(
                PipelineErrorCodes.Import.HASH_MISMATCH,
                "The import payload's declared body_hash does not match its body.",
                mapOf(
                    "declared_body_hash" to declared.take(MAX_ECHOED_ID_CHARS),
                    "recomputed_body_hash" to recomputed.take(MAX_ECHOED_ID_CHARS),
                    "pipeline_version" to preserved.version,
                ),
            )
        }

        val existing = requestedId?.let { pipelines.findById(workspaceId, it) }
        if (existing == null) {
            // Absent: insert as RELEASED at the exact version, released_at from source.
            try {
                val record =
                    pipelines.importPipelineVersion(
                        workspaceId,
                        NewPipeline.from(pipeline, ownerId = actorId, id = requestedId ?: UUID.randomUUID()),
                        preserved.version,
                        canonical,
                        declared,
                        preserved.releasedAt,
                        actorId,
                        preserved.callerOutputJson,
                    )
                return Imported(record, canonical, created = true, version = preserved.version)
            } catch (e: DuplicateKeyException) {
                throw idAlreadyTaken(requestedId, e)
            }
        }

        val target = pipelines.findVersionDetail(workspaceId, existing.id, preserved.version)
        return when {
            target == null -> {
                val inserted =
                    insertAbsentVersion(workspaceId, existing.id, preserved, pipeline, canonical, declared, actorId)
                if (inserted == null) {
                    // The number was taken between the read and the insert — classify per §9.2.
                    throw versionConflict(
                        pipelines.findVersionDetail(workspaceId, existing.id, preserved.version),
                        preserved,
                        null,
                    )
                }
                Imported(existing, canonical, created = false, version = preserved.version)
            }

            target.status == PipelineVersionStatus.RELEASED && target.bodyHash == declared -> {
                // Idempotent no-op: re-importing an old export is safe (§9.2).
                Imported(existing, canonical, created = false, version = preserved.version)
            }

            else -> {
                throw versionConflict(target, preserved, null)
            }
        }
    }

    /**
     * The absent-row insert; null when the number was taken between the read and the write
     * (sequential), the DuplicateKeyException when it was taken mid-statement (concurrent).
     */
    private fun insertAbsentVersion(
        workspaceId: UUID,
        pipelineId: UUID,
        preserved: Preserved,
        pipeline: Pipeline,
        canonical: String,
        declared: String,
        actorId: UUID,
    ): co.datapipelines.pipeline.PipelineVersionDetail? =
        try {
            pipelines.insertReleasedVersion(
                workspaceId,
                pipelineId,
                preserved.version,
                pipeline.name,
                pipeline.displayName,
                pipeline.description,
                canonical,
                declared,
                preserved.releasedAt,
                actorId,
                preserved.callerOutputJson,
            )
        } catch (e: DuplicateKeyException) {
            // The row appeared between the read and the insert — classify by what is there now (the insert ran
            // under a savepoint inside the guarded transaction, #517, so this read still answers).
            throw versionConflict(pipelines.findVersionDetail(workspaceId, pipelineId, preserved.version), preserved, e)
        }

    /**
     * The catalogued answer to "that id is taken" (021/F3).
     *
     * `pipelines.id` is a **global** primary key while every read on this path is
     * workspace-scoped (`findById(workspaceId, id)`), so the insert can collide on a row this
     * workspace cannot see: another workspace's pipeline, or a deleted pipeline whose id is
     * retained. The two are indistinguishable from here and the remedy is the same, so the
     * message names both rather than asserting the one this seam cannot know. A NAME collision
     * never arrives here — `PipelineRepository.create` matches `uq_pipelines_workspace_name`
     * first and raises `pipeline.validation.duplicate_name`, rethrowing anything else — so this
     * really is about the id. It matters most
     * on the D9 seeding path: an examples file carrying pipeline ids imports into the FIRST
     * personal workspace and then fails every subsequent user's first login — which is why the
     * shipped `examples.json` carries none.
     */
    private fun idAlreadyTaken(
        requestedId: UUID?,
        cause: DuplicateKeyException,
    ): ApiException =
        ApiException(
            PipelineErrorCodes.Import.VERSION_CONFLICT,
            "Pipeline id '$requestedId' is already taken. Pipeline ids are globally unique, so it belongs either " +
                "to another workspace or to a deleted pipeline whose id is retained; import the payload without " +
                "its 'id' to create this workspace's own copy.",
            mapOf("pipeline_id" to requestedId.toString()),
            cause,
        )

    private fun versionConflict(
        target: co.datapipelines.pipeline.PipelineVersionDetail?,
        preserved: Preserved,
        cause: Throwable?,
    ): ApiException =
        ApiException(
            PipelineErrorCodes.Import.VERSION_CONFLICT,
            when (target?.status) {
                PipelineVersionStatus.DRAFT -> {
                    "Version ${preserved.version} exists as a local draft; a local draft is never clobbered."
                }

                PipelineVersionStatus.DISCARDED -> {
                    "Version ${preserved.version} was discarded here; consumed version numbers are never reused."
                }

                else -> {
                    "Version ${preserved.version} exists with different content; never overwrite."
                }
            },
            buildMap {
                put("pipeline_version", preserved.version)
                put("declared_body_hash", preserved.bodyHash?.take(MAX_ECHOED_ID_CHARS) ?: "")
                put("target_body_hash", target?.bodyHash?.take(MAX_ECHOED_ID_CHARS) ?: "")
                put("target_status", target?.status?.name ?: "ABSENT")
            },
            cause,
        )

    /**
     * §13.2 `pipeline.import.context_key_missing` (calculators design §0.5) — refuse a body that
     * reads an `org_*` Context key this deployment does not define.
     *
     * ## Why the check is scoped to `org_`, and why it is at import
     *
     * Org keys are the one Context tier that legitimately DIFFERS between deployments: a sender
     * may define `org_region` and a receiver may not. Every other tier travels with the body
     * (parameters, calculator outputs) or is universal (the platform keys). So `org_` is exactly
     * the prefix where "the body reads a key that is not here" is possible, and restricting the
     * scan to it means no pipeline that imports today can start failing tomorrow.
     *
     * At import rather than at first run because the failure is otherwise INVISIBLE in the shape
     * that matters: a promoted pipeline whose `:org_currency_symbol` silently resolved to a
     * default would produce plausible, wrong numbers with no error anywhere. Versioning's
     * promotion story is the same argument (§11.3): re-run the environment-dependent rules on
     * the receiver, refuse there, and never let a deployment difference become a data difference.
     */
    private fun refuseMissingContextKeys(
        pipeline: Pipeline,
        workspaceId: UUID,
        rendererOverride: TemplateDryRenderer? = templates,
    ) {
        val provided =
            orgContext.keys + ContextKeys.PLATFORM + pipeline.parameters.keys +
                // Every key a node of the body writes (121: a multi-output node's whole set; #1245: a SCRIPT's too) — the
                // one derivation, so import and save-time validation cannot disagree about what the body itself provides.
                // Whether the reader is ORDERED after the writer is the validator's verdict (400), never this one's.
                pipeline.calculatorOutputs().keys + pipeline.scriptOutputKeys()
        val referenced = pipeline.referencedContextKeys() + sqlContextKeys(pipeline, workspaceId, provided, rendererOverride)
        val missing = referenced.filter { it.startsWith(ORG_PREFIX) && it !in provided }.distinct().sorted()
        if (missing.isEmpty()) return
        throw ApiException(
            PipelineErrorCodes.Import.CONTEXT_KEY_MISSING,
            "Imported pipeline '${pipeline.name}' reads organisation Context key(s) this deployment does not " +
                "define: ${missing.joinToString()}. Configure them under datapipelines.org.* (Configuration §3.21) " +
                "or import a body that does not read them.",
            mapOf("missing_context_keys" to missing, "provided_context_keys" to provided.filter { it.startsWith(ORG_PREFIX) }),
        )
    }

    /**
     * #1245 — the Context keys the body's SQL reads: every `:name` in each node's pinned import closure, plus the bare
     * `org_*` names a FreeMarker directive reads that nothing in [provided] supplies. The directives are settled by the
     * save's own dry render rather than by reading the text, so a guarded read (`<#if (org_region!"") == "EU">`) that
     * renders without the key needs nothing. Any other render outcome is the validator's to report, with its own code.
     */
    private fun sqlContextKeys(
        pipeline: Pipeline,
        workspaceId: UUID,
        provided: Set<String>,
        rendererOverride: TemplateDryRenderer? = templates,
    ): Set<String> {
        val renderer = rendererOverride ?: return emptySet()
        val bound = renderer.boundParametersInClosure(workspaceId, pipeline.nodes.map { it.template }.filter { it.id.isNotBlank() })
        val sample = pipeline.sampleContext(orgContext)
        val directives =
            pipeline.nodes
                .filterNot { it.type in NON_SQL_NODES || it.template.id.isBlank() }
                .map { it.template }
                .distinct()
                .filter { (renderer.lookup(workspaceId, it) as? TemplateLookup.Found)?.type == TemplateType.SQL }
                .mapNotNull { (renderer.dryRender(workspaceId, it, sample) as? DryRenderOutcome.UndeclaredVariable)?.variable }
                .filter { ORG_KEY.matches(it) && it !in provided }
        return LinkedHashSet(bound + directives)
    }

    /**
     * Re-labels environment-dependency failures with the §13.2 import codes; every other failure
     * keeps its §13.1 code and the exhaustive list (§17.2).
     *
     * ## Mixed failures (gate C, F10)
     * When missing-datasource AND missing-template failures occur together, the primary code is
     * `pipeline.import.missing_datasource` and `details` carries **both** sets —
     * `missing_datasources` and `missing_templates` — so one response tells the author everything
     * the environment lacks. The all-same-kind case keeps the single mapped code with its set in
     * details under the matching key.
     */

    private fun importValidation(
        name: String,
        result: ValidationResult,
    ): ValidationResult {
        if (result.isValid) return result
        val missingDatasource = result.withCode(PipelineErrorCodes.Validation.UNKNOWN_DATASOURCE)
        val missingTemplate =
            result.withCode(PipelineErrorCodes.Validation.TEMPLATE_NOT_FOUND) +
                result.withCode(PipelineErrorCodes.Validation.TEMPLATE_VERSION_NOT_FOUND)
        val rest = result.failures - missingDatasource.toSet() - missingTemplate.toSet()
        if (rest.isNotEmpty()) return result
        val primaryCode =
            if (missingDatasource.isNotEmpty()) {
                PipelineErrorCodes.Import.MISSING_DATASOURCE
            } else {
                PipelineErrorCodes.Import.MISSING_TEMPLATE
            }
        throw ApiException(
            primaryCode,
            "Imported pipeline '$name' has unmet dependencies in this environment.",
            buildMap {
                // `path` is the one field every ValidationFailure guarantees; detail keys vary by rule.
                if (missingDatasource.isNotEmpty()) put("missing_datasources", missingDatasource.map { it.path })
                if (missingTemplate.isNotEmpty()) put("missing_templates", missingTemplate.map { it.path })
                put(
                    "failures",
                    (missingDatasource + missingTemplate).map { mapOf("code" to it.code, "path" to it.path, "message" to it.message) },
                )
            },
        )
    }

    private companion object {
        /** §0.2 tier 1's key prefix — the one tier that legitimately differs between deployments. */
        const val ORG_PREFIX = "org_"

        /** A bare org key, whole: the one shape of an undeclared directive variable that names a deployment's own gap. */
        val ORG_KEY = Regex("org_[a-z0-9_]*")

        /** The node types whose `template` (if any) is not a SQL statement this deployment would render. */
        val NON_SQL_NODES = setOf(NodeType.CALCULATOR, NodeType.PIPELINE, NodeType.SCRIPT)

        val MAPPER = PipelineJson.objectMapper()

        /** [MAPPER]'s request copy — what the import body is read with (#291). */
        val REQUEST_MAPPER = RequestLimits.requestMapper(MAPPER)

        /**
         * Server-assigned fields an import payload may carry from an export; never
         * authoritative. The lifecycle fields (`status`, `body_hash`, `released_at`) ride
         * this list too — they were read (and honored) BEFORE the strip, per §9.2.
         */
        val SERVER_FIELDS =
            listOf(
                "version",
                "owner",
                "created_at",
                "updated_at",
                "status",
                "body_hash",
                "released_at",
                "current_version",
                "draft",
                // #328 — read (and validated) BEFORE the strip like the lifecycle fields; never
                // part of the canonical body, so the hash is untouched by the record.
                "caller_output",
            )

        /** Reflected client input is bounded before it reaches an error message. */
        const val MAX_ECHOED_ID_CHARS = 64
    }
}

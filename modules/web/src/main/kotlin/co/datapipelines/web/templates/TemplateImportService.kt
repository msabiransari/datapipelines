package co.datapipelines.web.templates

import co.datapipelines.pipeline.CreateLifecycle
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.RequestLimits
import co.datapipelines.pipeline.TemplateType
import co.datapipelines.pipeline.WriteSurface
import co.datapipelines.pipeline.release.GuardedTransaction
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.pipeline.release.ReleaseMutationGuard
import co.datapipelines.pipeline.release.StagedVersionReservation
import co.datapipelines.templates.CitableFacts
import co.datapipelines.templates.ExactJsonText
import co.datapipelines.templates.ImplementsIds
import co.datapipelines.templates.LibraryResolver
import co.datapipelines.templates.ScriptBlocks
import co.datapipelines.templates.Template
import co.datapipelines.templates.TemplateDeserializationOutcome
import co.datapipelines.templates.TemplateDeserializer
import co.datapipelines.templates.TemplateDraft
import co.datapipelines.templates.TemplateImplementsRepository
import co.datapipelines.templates.TemplateJson
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.templates.TemplateTypeRule
import co.datapipelines.templates.TemplateValidationException
import co.datapipelines.templates.TemplateValidationFailure
import co.datapipelines.templates.TemplateValidationResult
import co.datapipelines.templates.TemplateValidator
import co.datapipelines.templates.TemplateVersion
import co.datapipelines.web.api.ApiErrors
import co.datapipelines.web.api.ApiException
import co.datapipelines.web.api.RequestBodies
import com.fasterxml.jackson.databind.node.ObjectNode
import org.springframework.transaction.support.TransactionOperations
import java.time.Instant
import java.util.UUID

/**
 * The template-library **import** act (rest-api.md §8.8, versioning §9), lifted out of
 * [TemplatesController] so a second caller can perform it.
 *
 * ## Two modes, decided per entry (the §9.2 mirror)
 *
 * - **Version-less** (the historical shape): each entry is created, or versioned onto its
 *   id when that id already exists.
 * - **Preserved-version**: an entry carrying `version` is honored at its EXACT number —
 *   imports never renumber (D5: cross-env renumbering breaks pipeline pins, §9.1's
 *   verified defect). `body_hash` must ride along and is recomputed from the entry's
 *   content fields; a mismatch refuses the entry (the catalogued code for the
 *   template-side recompute guard is `template.version.conflict` with
 *   `details.reason = "hash_mismatch"` — `template.import.hash_mismatch` does not exist
 *   in §13, and this round adds no rows; the gap is raised in the handback).
 *
 * Per-entry semantics are unchanged — a failure aborts at that entry leaving the earlier
 * ones (a library import is re-runnable).
 *
 * ## `implements` travels, and lands where it resolves (7e, owner ruling 2026-09-25)
 *
 * An entry's cited facts (transform-nodes design §2.3) are outside the hash, so they never
 * decide a §9.2 classification. Learned facts are environment-local and never promoted, so an
 * id need not exist here: the entry keeps the ids [CitableFacts] admits for THIS workspace and
 * DROPS the rest — never a refusal, which would make every promotion of a citing script
 * impossible. The kept ids land on the version the import WROTE; the idempotent re-import of an
 * identical version writes nothing, citations included. A same-workspace export → import round
 * trip is lossless; a cross-deployment promotion lands with none.
 */
class TemplateImportService(
    private val templates: TemplateRepository,
    private val validator: TemplateValidator,
    /** 7e — which cited facts this workspace can hold (the lenient half of the §2.3 rule). */
    private val citableFacts: CitableFacts,
    /** 7e — where the kept citations land. */
    private val citations: TemplateImplementsRepository,
    private val deserializer: TemplateDeserializer = TemplateDeserializer(),
    /**
     * #517 — each entry's metadata transaction and the workspace writer guard it acquires first (record §4.3: imports
     * are pin-affecting writers). One transaction PER ENTRY keeps the per-entry semantics above; a promotion receive's
     * outer transaction is joined. The defaults run directly, as a directly constructed test always did.
     */
    private val transactions: TransactionOperations = GuardedTransaction.DIRECT,
    private val guard: ReleaseMutationGuard = ReleaseMutationGuard.NONE,
    private val stagedReservation: StagedVersionReservation = StagedVersionReservation.NONE,
) {
    /**
     * Imports the `{"templates": [...]}` [body] into [workspaceId] on behalf of [actorId].
     *
     * @return the stored templates, in body order.
     */
    fun import(
        body: String,
        workspaceId: UUID,
        actorId: UUID,
    ): List<Template> =
        importEntries(body).map { (entry, preserved) ->
            GuardedTransaction.run(transactions, guard, workspaceId, ReleaseFamily.TEMPLATE) {
                importEntry(workspaceId, entry, preserved, actorId)
            }
        }

    /** One entry, validated and landed under the guard. */
    private fun importEntry(
        workspaceId: UUID,
        entry: TemplateDraft,
        preserved: Preserved?,
        actorId: UUID,
    ): Template {
        // 7e: the citable subset only (see the class KDoc) — before validation, so the
        // validator's strict `implements_unresolved` never fires on an import.
        val cited = entry.implements?.let { ImplementsIds.keepCitable(workspaceId, it, citableFacts) }
        val draft = validator.validateOrThrow(entry.copy(implements = cited), workspaceId)
        val landed =
            if (preserved != null) {
                importPreserved(workspaceId, draft, preserved, actorId)
            } else {
                Landed(importNextLocal(workspaceId, draft, actorId), wrote = true)
            }
        if (cited == null || !landed.wrote) return landed.template
        val template = landed.template
        citations.replace(workspaceId, template.id, template.version, ImplementsIds.parseLenient(cited))
        return templates.findVersion(workspaceId, template.id, template.version) ?: template
    }

    // ---- the templates of a lookup-bearing dashboard import (#1234) -------------------------------------------

    /** #1234 — one payload of a dashboard bundle, as [import] reads it; [preserved] is null on a versionless one. */
    internal class BundleEntry(
        val draft: TemplateDraft,
        val preserved: Preserved?,
    )

    /** #1234 — the one entry of [body], read by [import]'s own reader. */
    internal fun readBundleEntry(body: String): BundleEntry =
        importEntries(body).single().let { (draft, preserved) -> BundleEntry(draft, preserved) }

    /** #1234 — the release an exact [entry] lands as, its declared hash verified against its content first. */
    internal fun bundleVersion(
        workspaceId: UUID,
        entry: BundleEntry,
    ): TemplateVersion {
        val draft = entry.draft
        val preserved = checkNotNull(entry.preserved) { "a versionless payload is no exact release" }
        val id = requireId(draft, preserved)
        return TemplateVersion(
            id = id,
            version = preserved.version,
            engine = draft.engine,
            type = draft.type ?: templates.findEstablishedType(workspaceId, id) ?: TemplateType.SQL,
            dialect = draft.dialect,
            isLibrary = draft.isLibrary,
            imports = draft.imports,
            body = draft.body,
            createdAt = Instant.EPOCH,
            createdBy = UNSTORED,
            bodyHash = verifiedHash(id, draft, preserved),
            contractJson = ScriptBlocks.writeContract(draft.contract),
        )
    }

    /**
     * #1234 — everything [import] would refuse about [entry], judged before anything is stored: its own rules with imports
     * resolved through [libraries] ([deferred] names the failures another payload may still cure), its hash, and what this
     * workspace holds at its id. An equal stored release does not excuse a differing type.
     */
    internal fun checkBundleEntry(
        workspaceId: UUID,
        entry: BundleEntry,
        libraries: LibraryResolver,
        deferred: (TemplateValidationFailure) -> Boolean,
    ) {
        val cited = entry.draft.implements?.let { ImplementsIds.keepCitable(workspaceId, it, citableFacts) }
        val draft = entry.draft.copy(implements = cited)
        val failures = validator.over(libraries).validate(draft, workspaceId).failures
        TemplateValidationResult(failures.filterNot(deferred)).orThrow()
        val id = entry.preserved?.let { requireId(draft, it) } ?: draft.id ?: return
        entry.preserved?.let { verifiedHash(id, draft, it) }
        templates.findEstablishedType(workspaceId, id)?.let { TemplateTypeRule.forExisting(draft, it) }
        entry.preserved?.let { requireAgreement(workspaceId, id, it) }
    }

    /** #1234 — refuses [supplied] when this workspace holds its exact version as anything but the same release. */
    internal fun requireAgreement(
        workspaceId: UUID,
        id: String,
        supplied: Preserved,
    ) {
        val target = templates.findVersionDetail(workspaceId, id, supplied.version) ?: return
        val same = target.status == PipelineVersionStatus.RELEASED && target.bodyHash == supplied.bodyHash
        if (!same) throw versionConflict(id, target, supplied)
    }

    /** #1234 — two payloads of one bundle at one exact version with different content: the conflict landing both would meet. */
    internal fun copiesDiffer(
        first: TemplateVersion,
        other: TemplateVersion,
    ): ApiException =
        ApiException(
            PipelineErrorCodes.Template.VERSION_CONFLICT,
            "The import supplies version ${other.version} of '${other.id}' more than once, with different content.",
            mapOf(
                "template_id" to other.id,
                "template_version" to other.version,
                "declared_body_hash" to other.bodyHash.take(MAX_ECHOED_VALUE_CHARS),
                "target_body_hash" to first.bodyHash.take(MAX_ECHOED_VALUE_CHARS),
                "target_status" to PipelineVersionStatus.RELEASED.name,
            ),
        )

    /** #1234 — [entry] landed exactly as [import] lands it, joining the caller's guarded transaction. */
    internal fun landBundleEntry(
        workspaceId: UUID,
        entry: BundleEntry,
        actorId: UUID,
    ): Template =
        GuardedTransaction.run(transactions, guard, workspaceId, ReleaseFamily.TEMPLATE) {
            importEntry(workspaceId, entry.draft, entry.preserved, actorId)
        }

    private fun requireId(
        draft: TemplateDraft,
        preserved: Preserved,
    ): String =
        draft.id ?: throw ApiException(
            PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE,
            "A preserved-version template import entry requires an 'id'.",
            mapOf("reason" to "id_missing", "template_version" to preserved.version),
        )

    /** The entry's declared hash, once it matches its content (§9.2's transfer-corruption and canonicalization-drift catcher). */
    private fun verifiedHash(
        id: String,
        draft: TemplateDraft,
        preserved: Preserved,
    ): String {
        val recomputed = recomputedHash(draft)
        if (preserved.bodyHash != recomputed) throw hashRefused(id, preserved, recomputed)
        return recomputed
    }

    /**
     * #523 (promotion-tree-walk R7.2) — one STEP entry of the template family, read once outside any transaction: the
     * family's own deserializer, the exact version, and the hash recomputed here (a declared hash that differs is the
     * import's own `hash_mismatch` conflict). The receiver has removed `pins` and checked `id` and `version`.
     */
    fun readStepEntry(entry: ObjectNode): StepRelease {
        val draft =
            when (val outcome = deserializer.fromTree(entry)) {
                is TemplateDeserializationOutcome.Parsed -> outcome.draft
                is TemplateDeserializationOutcome.Rejected -> throw TemplateValidationException(outcome.result)
            }
        val preserved = checkNotNull(preservedOf(entry)) { "a step entry carries its version (§A row 9)" }
        val id = checkNotNull(draft.id) { "a step entry carries its id (§A row 8)" }
        val recomputed = recomputedHash(draft)
        val declared = preserved.bodyHash
        if (declared != recomputed) throw hashRefused(id, preserved, recomputed)
        return StepRelease(id, preserved.version, recomputed, draft, preserved.releasedAt)
    }

    /** #523 — one template release of a step, as [readStepEntry] read it; [bodyHash] is this deployment's recompute. */
    data class StepRelease(
        val id: String,
        val version: Int,
        val bodyHash: String,
        val draft: TemplateDraft,
        val releasedAt: Instant?,
    )

    /** #523 (R7.4) — a template the step will create: its row, with no pointer and no version yet. */
    fun prepareStepRow(
        workspaceId: UUID,
        highest: StepRelease,
        actorId: UUID,
    ) = templates.createStepTemplate(workspaceId, highest.id, highest.draft.displayName, highest.draft.description, actorId)

    /**
     * #523 (R7.4 (iii)) — an ABSENT template release, landed in the CALLER's transaction: the family's own validation
     * (the citable subset first, as [import] does), the established type of the template — or, for the template this step
     * created, the create rule — then ONE version row at its exact number, and its citations. No pointer here (O13).
     */
    fun landStepRelease(
        workspaceId: UUID,
        release: StepRelease,
        actorId: UUID,
    ) {
        val cited = release.draft.implements?.let { ImplementsIds.keepCitable(workspaceId, it, citableFacts) }
        val draft = validator.validateOrThrow(release.draft.copy(implements = cited), workspaceId)
        val established = templates.findWorking(workspaceId, release.id)?.type ?: templates.findEstablishedType(workspaceId, release.id)
        val resolved = established?.let { TemplateTypeRule.forExisting(draft, it) } ?: TemplateTypeRule.forCreate(draft)
        templates.insertStepVersion(workspaceId, release.id, resolved, release.version, release.bodyHash, release.releasedAt, actorId)
            ?: throw stepConflict(workspaceId, release)
        if (cited != null) citations.replace(workspaceId, release.id, release.version, ImplementsIds.parseLenient(cited))
    }

    /**
     * #1291 A4 — validates a staged template release against a promotion-only [libraries] overlay and live/staged
     * established type without touching runtime tables or warm template caches.
     */
    fun validateForStaging(
        workspaceId: UUID,
        release: StepRelease,
        libraries: LibraryResolver,
        establishedStagedType: TemplateType? = null,
    ) {
        val cited = release.draft.implements?.let { ImplementsIds.keepCitable(workspaceId, it, citableFacts) }
        val draft = validator.over(libraries).validateOrThrow(release.draft.copy(implements = cited), workspaceId)
        val established =
            templates.findWorking(workspaceId, release.id)?.type
                ?: templates.findEstablishedType(workspaceId, release.id)
                ?: establishedStagedType
        established?.let { TemplateTypeRule.forExisting(draft, it) } ?: TemplateTypeRule.forCreate(draft)
    }

    /** #523 — the import's own version conflict for [release] against what is stored at its number. */
    fun stepConflict(
        workspaceId: UUID,
        release: StepRelease,
    ): ApiException {
        val preserved = Preserved(release.version, release.bodyHash, release.releasedAt)
        val target = templates.findVersionDetail(workspaceId, release.id, release.version) ?: throw ApiErrors.templateNotFound(release.id)
        return versionConflict(release.id, target, preserved)
    }

    /** #523 (O13) — the step's pointer: [highest] served, when the template has none. */
    fun setStepPointer(
        workspaceId: UUID,
        highest: StepRelease,
    ): Boolean = templates.setStepPointer(workspaceId, highest.id, highest.version, highest.draft.displayName, highest.draft.description)

    private fun recomputedHash(draft: TemplateDraft): String =
        templates.computeBodyHash(
            engine = draft.engine,
            dialect = draft.dialect?.wire,
            isLibrary = draft.isLibrary,
            importsJson = TemplateJson.writeImports(draft.imports),
            body = draft.body,
            contractJson = ScriptBlocks.writeContract(draft.contract),
            invariantsJson = ScriptBlocks.writeInvariants(draft.invariants),
            testsJson = ScriptBlocks.writeTests(draft.tests, draft.contract),
        )

    private fun hashRefused(
        id: String,
        preserved: Preserved,
        recomputed: String,
    ): ApiException {
        val declared = preserved.bodyHash
        return ApiException(
            PipelineErrorCodes.Template.VERSION_CONFLICT,
            if (declared == null) {
                "A template import entry carrying 'version' must also carry its 'body_hash'."
            } else {
                "The import entry's declared body_hash does not match its content."
            },
            mapOf(
                "reason" to "hash_mismatch",
                "template_id" to id,
                "template_version" to preserved.version,
                "declared_body_hash" to (declared?.take(MAX_ECHOED_VALUE_CHARS) ?: ""),
                "recomputed_body_hash" to recomputed.take(MAX_ECHOED_VALUE_CHARS),
            ),
        )
    }

    /** What one entry produced, and whether the import WROTE it (a §9.2 idempotent no-op did not). */
    private data class Landed(
        val template: Template,
        val wrote: Boolean,
    )

    /** The `templates` array, each entry deserialized to a draft beside its preserved-version fields. */
    @Suppress("ThrowsCount") // a boundary maps each distinct failure to its own catalogued 4xx
    private fun importEntries(body: String): List<Pair<TemplateDraft, Preserved?>> {
        val tree =
            RequestBodies.readTree(REQUEST_MAPPER, body, ApiErrors::malformedTemplateBody) as? ObjectNode
                ?: throw ApiException(
                    PipelineErrorCodes.Template.SCHEMA_VERSION_UNSUPPORTED,
                    "The import request body must be a JSON object.",
                    mapOf(ApiErrors.REASON to ApiErrors.MALFORMED_JSON),
                )
        val array =
            tree.get("templates")?.takeIf { it.isArray }
                ?: throw ApiException(
                    PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE,
                    "The import request requires a 'templates' array.",
                    mapOf(ApiErrors.REASON to "templates_missing"),
                )
        // Each entry's fixtures are bound from its exact text (#1038): the tree has already lost a
        // repeated member and the input names a stored body fixture was judged on.
        val exact = ExactJsonText.arrayEntries(body, "templates")?.takeIf { it.size == array.size() }
        return array.mapIndexed { index, entry ->
            val outcome = deserializer.fromTree(entry, exactJson = exact?.get(index))
            when (outcome) {
                is TemplateDeserializationOutcome.Parsed -> outcome.draft to preservedOf(entry as? ObjectNode)
                is TemplateDeserializationOutcome.Rejected -> throw TemplateValidationException(outcome.result)
            }
        }
    }

    /** The §9.2 per-entry payload: `version` plus the `body_hash` / `released_at` riding with it. */
    internal data class Preserved(
        val version: Int,
        val bodyHash: String?,
        val releasedAt: Instant?,
    )

    private fun preservedOf(entry: ObjectNode?): Preserved? {
        if (entry == null) return null
        val versionNode = entry.get("version") ?: return null
        if (!versionNode.isInt || versionNode.asInt() < 1) {
            throw ApiException(
                PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE,
                "'version', when present on a template import entry, must be a positive integer.",
                mapOf("version" to versionNode.asText().take(MAX_ECHOED_VALUE_CHARS)),
            )
        }
        val textual: (String) -> String? = { field -> entry.get(field)?.takeIf { it.isTextual }?.asText() }

        return Preserved(
            version = versionNode.asInt(),
            bodyHash = textual("body_hash"),
            releasedAt = textual("released_at")?.let(Instant::parse),
        )
    }

    /** Version-less import — today's create-or-version behavior. */
    private fun importNextLocal(
        workspaceId: UUID,
        draft: TemplateDraft,
        actorId: UUID,
    ): Template {
        val id = draft.id
        val created =
            if (id != null && templates.existsId(workspaceId, id)) {
                // 046 §5.3: importing onto an existing template inherits its established type; a
                // differing payload type is the same refusal a PUT would get.
                val resolved = resolvedAgainstExisting(workspaceId, id, draft)
                templates.appendReleasedVersion(workspaceId, id, resolved, actorId) ?: throw ApiErrors.templateNotFound(id)
            } else {
                // Not authoring (D55) — see PipelineImportService: promotion and the seeders land
                // released content through this path.
                templates.create(workspaceId, draft, actorId, CreateLifecycle.RELEASED, WriteSurface.SESSION)
            }
        stagedReservation.requireVersionNotStaged(workspaceId, "template", listOf(created.id), created.version, "import")
        return created
    }

    /** Preserved-version import — §9.2's table, mirrored. */
    @Suppress("ThrowsCount") // each §9.2 row is its own refusal
    private fun importPreserved(
        workspaceId: UUID,
        draft: TemplateDraft,
        preserved: Preserved,
        actorId: UUID,
    ): Landed {
        val id = requireId(draft, preserved)
        val declared = verifiedHash(id, draft, preserved)
        stagedReservation.requireVersionNotStaged(workspaceId, "template", listOf(id), preserved.version, "import")

        if (!templates.existsId(workspaceId, id)) {
            return Landed(
                templates.importTemplateVersion(workspaceId, draft, preserved.version, declared, preserved.releasedAt, actorId),
                wrote = true,
            )
        }
        val target = templates.findVersionDetail(workspaceId, id, preserved.version)
        return when {
            target == null -> {
                // 046 §5.3: an exact-version import onto an existing template inherits its
                // established type — the promotion copy of the immutability rule (a promoted
                // html template re-importing onto its sql namesake is refused, not coerced).
                val resolved = resolvedAgainstExisting(workspaceId, id, draft)
                templates.insertReleasedVersion(workspaceId, id, resolved, preserved.version, declared, preserved.releasedAt, actorId)
                Landed(templates.findVersion(workspaceId, id, preserved.version) ?: throw ApiErrors.templateNotFound(id), wrote = true)
            }

            target.status == PipelineVersionStatus.RELEASED && target.bodyHash == declared -> {
                // Idempotent no-op: re-importing an old export is safe (§9.2). Nothing is
                // written — the local version's citations included (7e).
                Landed(templates.findVersion(workspaceId, id, preserved.version) ?: throw ApiErrors.templateNotFound(id), wrote = false)
            }

            else -> {
                throw versionConflict(id, target, preserved)
            }
        }
    }

    /**
     * The §5.3 (046) existing-template resolution for imports: the payload inherits the
     * template's established type or is refused. The type is identical across every version
     * of the template by rule, so any version is as authoritative as another.
     *
     * Read first from the working version (a local template that exists only as a draft still
     * has an established type, and §5.3 inherits it — D55); when there is none — every version
     * DISCARDED (#883) — from the template's retained history. Such a template is registered
     * ([TemplateRepository.existsId] counts any status), and an import onto it lands the next
     * release and sets the NULL pointer (versioning §9.2, D60's first-import exception;
     * lifecycle row `{X,X}` import), on both import modes: the working-version read alone
     * answered `template.not_found` for a template that exists.
     */
    private fun resolvedAgainstExisting(
        workspaceId: UUID,
        id: String,
        draft: TemplateDraft,
    ): TemplateDraft {
        val established =
            templates.findWorking(workspaceId, id)?.type
                ?: templates.findEstablishedType(workspaceId, id)
                ?: throw ApiErrors.templateNotFound(id)
        return TemplateTypeRule.forExisting(draft, established)
    }

    private fun versionConflict(
        id: String,
        target: co.datapipelines.templates.TemplateVersionDetail,
        preserved: Preserved,
    ): ApiException =
        ApiException(
            PipelineErrorCodes.Template.VERSION_CONFLICT,
            when (target.status) {
                PipelineVersionStatus.DRAFT -> {
                    "Version ${preserved.version} of '$id' exists as a local draft; a local draft is never clobbered."
                }

                PipelineVersionStatus.DISCARDED -> {
                    "Version ${preserved.version} of '$id' was discarded here; consumed version numbers are never reused."
                }

                PipelineVersionStatus.RELEASED -> {
                    "Version ${preserved.version} of '$id' exists with different content; never overwrite."
                }
            },
            mapOf(
                "template_id" to id,
                "template_version" to preserved.version,
                "declared_body_hash" to (preserved.bodyHash?.take(MAX_ECHOED_VALUE_CHARS) ?: ""),
                "target_body_hash" to target.bodyHash.take(MAX_ECHOED_VALUE_CHARS),
                "target_status" to target.status.name,
            ),
        )

    private companion object {
        val MAPPER = TemplateJson.objectMapper()

        /** [MAPPER]'s request copy — what the import body is read with (#291). */
        val REQUEST_MAPPER = RequestLimits.requestMapper(MAPPER)

        /** Reflected client input is bounded before it reaches an error message. */
        const val MAX_ECHOED_VALUE_CHARS = 64

        /** The author stamped on a payload read before it is stored; nothing reads it. */
        val UNSTORED = UUID(0L, 0L)
    }
}

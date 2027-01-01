package co.datapipelines.pages

import co.datapipelines.typesystem.DatapipelinesException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.sql.Connection
import java.util.Base64
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/** Counter instrumentation observed by P2's saved-sample boundary control and tests (B 511/514). */
class EditorialCounters {
    val writes = AtomicLong()
    val workingReads = AtomicLong()
    val publishedReads = AtomicLong()

    fun reset() {
        writes.set(0L)
        workingReads.set(0L)
        publishedReads.set(0L)
    }
}

/**
 * Pure domain editorial record service (I 64, P5 A1–A3).
 *
 * Enforces [ScopedActor] capabilities without importing auth types, runs domain transitions inside the
 * caller's explicit content JDBC transaction under the content marker lock, and serves scoped operator,
 * working-preview and restricted-public reads.
 */
class RecordService(
    val counters: EditorialCounters = EditorialCounters(),
) {
    /** Context supplied by Application for executing one command under the locked content transaction. */
    data class WriteContext(
        val db: Connection,
        val schema: String,
        val bindingId: UUID,
        val activeShape: EditorialShape?,
        val shapeLoader: (UUID, Int) -> EditorialShape,
        val exposedReaders: List<ExposedReaderRequirement>,
        val presentation: PagesPresentation,
    )

    /** Result of executing one editorial command inside the locked content transaction. */
    sealed interface ExecutionOutcome {
        /** Command committed (or was a validated no-op) with the resulting receipt. */
        data class Applied(
            val receipt: RecordMutationReceipt,
            val noOp: Boolean = false,
        ) : ExecutionOutcome

        /** Concurrent create discovered an already-settled create receipt under the content lock. */
        data class ConcurrentCreateReplay(
            val existing: ContentCreateReceipt,
            val submittedDigest: String,
        ) : ExecutionOutcome
    }

    /** Executes one validated command inside the caller's locked content transaction. */
    fun execute(
        actor: ScopedActor,
        command: RecordCommand,
        ctx: WriteContext,
    ): ExecutionOutcome {
        counters.writes.incrementAndGet()
        return when (command) {
            is RecordCommand.Create -> executeCreate(actor, command, ctx)
            is RecordCommand.Replace -> executeReplace(actor, command, ctx)
            is RecordCommand.Publish -> executePublish(actor, command, ctx)
            is RecordCommand.Withdraw -> executeWithdraw(actor, command, ctx)
            is RecordCommand.Archive -> executeArchive(actor, command, ctx)
        }
    }

    /** Reads one UUID-ordered page of operator summaries in the caller's read-only writer snapshot. */
    @Suppress("LongParameterList")
    fun listOperator(
        actor: ScopedActor,
        db: Connection,
        schema: String,
        filter: RecordListFilter,
        limit: Int,
        cursor: String?,
        committedSequence: Long,
        visibilityTag: String,
    ): RecordListPage {
        requireCapability(actor, EditorialCapability.READ)
        counters.workingReads.incrementAndGet()
        if (limit !in 1..EditorialLimits.MAX_LIST_LIMIT) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Limit must be in 1..100")
        }
        val afterId = cursor?.let { decodeCursor(it, actor, filter, committedSequence, visibilityTag) }
        val repo = EditorialRecordRepository(db, schema)
        val (items, hasNext) = repo.listOperatorSummaries(actor.siteId, actor.recordType, filter, limit, afterId)
        val next =
            if (hasNext && items.isNotEmpty()) {
                encodeCursor(items.last().id, actor, filter, committedSequence, visibilityTag)
            } else {
                null
            }
        return RecordListPage(items, next)
    }

    /** Reads working editor fields and nullable published public fields in one snapshot (B 237, 253). */
    @Suppress("LongParameterList")
    fun getOperator(
        actor: ScopedActor,
        db: Connection,
        schema: String,
        recordId: UUID,
        shapeLoader: (UUID, Int) -> EditorialShape,
        presentation: PagesPresentation,
    ): RecordDetail {
        requireCapability(actor, EditorialCapability.READ)
        counters.workingReads.incrementAndGet()
        val repo = EditorialRecordRepository(db, schema)
        val (header, working, published) =
            repo.readOperatorDetail(actor.siteId, actor.recordType, recordId)
                ?: throw DatapipelinesException(PagesErrorCodes.CONTENT_NOT_FOUND, "Record not found")
        val workingShape = shapeLoader(working.shapeId, working.shapeVersion)
        val workingValues =
            EditorialValidation.validateStoredRevision(working.workingSlug, working.payloadJson, workingShape, presentation)
        val workingSnap =
            RecordRevisionSnapshot(
                revision = working.revision,
                slug = working.workingSlug,
                shapeId = working.shapeId,
                shapeVersion = working.shapeVersion,
                values = workingValues,
            )
        val publishedSnap =
            published?.let { pub ->
                val pubShape = shapeLoader(pub.shapeId, pub.shapeVersion)
                val raw = EditorialValidation.decodePayloadMap(pub.publicPayloadJson).orEmpty()
                val projected = EditorialValidation.projectAndValidateRow(raw, pubShape, pubShape.publicIds, presentation)
                RecordRevisionSnapshot(
                    revision = pub.publishedRevision,
                    slug = pub.publishedSlug,
                    shapeId = pub.shapeId,
                    shapeVersion = pub.shapeVersion,
                    values = projected,
                )
            }
        return RecordDetail(
            id = header.id,
            archived = header.archived,
            editRevision = header.editRevision,
            working = workingSnap,
            published = publishedSnap,
            createdAt = header.createdAt,
            createdBy = header.createdBy,
            updatedAt = header.updatedAt,
            updatedBy = header.updatedBy,
        )
    }

    /** Reads non-archived working revisions for preview on the writer pool, projecting only trusted public fields. */
    @Suppress("LongParameterList")
    fun readWorkingPreview(
        actor: ScopedActor,
        db: Connection,
        schema: String,
        query: RecordBindingQuery,
        presentation: PagesPresentation,
        activeShape: EditorialShape,
        shapeLoader: (UUID, Int) -> EditorialShape,
        deadlineNanos: Long = Long.MAX_VALUE,
        nanoClock: () -> Long = System::nanoTime,
    ): RecordBindingResult {
        requireCapability(actor, EditorialCapability.READ)
        require(actor.siteId == query.siteId && actor.recordType == query.recordType)
        counters.workingReads.incrementAndGet()
        return EditorialBindingReader(db, schema, nanoClock).readWorkingBindingRows(
            query,
            presentation,
            activeShape,
            shapeLoader,
            deadlineNanos,
        )
    }

    /** Reads published records through P4's restricted `published_content_view` on the reader pool. */
    @Suppress("LongParameterList")
    fun readPublished(
        db: Connection,
        schema: String,
        query: RecordBindingQuery,
        presentation: PagesPresentation,
        deadlineNanos: Long = Long.MAX_VALUE,
        nanoClock: () -> Long = System::nanoTime,
    ): RecordBindingResult {
        counters.publishedReads.incrementAndGet()
        return EditorialBindingReader(db, schema, nanoClock).readPublishedBindingRows(query, presentation, deadlineNanos)
    }

    /** Enumerates published detail URLs through P4's restricted `published_content_view`. */
    @Suppress("LongParameterList")
    fun readPublishedSitemap(
        db: Connection,
        schema: String,
        siteId: UUID,
        recordType: String,
        pathPrefix: String,
        literalPaths: Set<String>,
        maxUrls: Int,
        maxBytes: Long,
        deadlineNanos: Long,
        nanoClock: () -> Long = System::nanoTime,
    ): SitemapReadResult {
        counters.publishedReads.incrementAndGet()
        return EditorialBindingReader(db, schema, nanoClock).readPublishedSitemap(
            siteId,
            recordType,
            pathPrefix,
            literalPaths,
            maxUrls,
            maxBytes,
            deadlineNanos,
        )
    }

    private fun executeCreate(
        actor: ScopedActor,
        command: RecordCommand.Create,
        ctx: WriteContext,
    ): ExecutionOutcome {
        requireCapability(actor, EditorialCapability.EDIT)
        val active = ctx.activeShape ?: conflict("No active editor shape mapping")
        if (active.pin.shapeId != command.shapeVersion.shapeId || active.pin.shapeVersion != command.shapeVersion.shapeVersion) {
            conflict("Submitted shape version does not match active editor mapping")
        }
        val validatedValues = EditorialValidation.validateEditorSubmission(command.slug, command.values, active, ctx.presentation)
        val digest = EditorialValidation.canonicalCreateDigest(command.slug, active, validatedValues)
        val journal = ContentStoreJournal(ctx.db, ctx.schema)
        val existing =
            journal.findCreateReceipt(
                ctx.bindingId,
                actor.siteId,
                actor.recordType,
                actor.stableActor,
                actor.channelActorRevision,
                command.idempotencyKey,
            )
        if (existing != null) {
            return ExecutionOutcome.ConcurrentCreateReplay(existing, digest)
        }
        val repo = EditorialRecordRepository(ctx.db, ctx.schema)
        if (repo.countSiteRecords(actor.siteId) >= EditorialLimits.MAX_RECORDS_PER_SITE) {
            quota("Site record quota (${EditorialLimits.MAX_RECORDS_PER_SITE}) exceeded")
        }
        if (repo.countSiteRevisions(actor.siteId) >= EditorialLimits.MAX_REVISIONS_PER_SITE) {
            quota("Site revision quota (${EditorialLimits.MAX_REVISIONS_PER_SITE}) exceeded")
        }
        val recordId = UUID.randomUUID()
        val payloadJson = EditorialValidation.encodeCanonicalPayload(active.editorIds, validatedValues)
        repo.insertCreatedRecord(
            bindingId = ctx.bindingId,
            siteId = actor.siteId,
            recordType = actor.recordType,
            recordId = recordId,
            slug = command.slug,
            shapePin = active.pin,
            canonicalPayloadJson = payloadJson,
            stableActor = actor.stableActor,
            channelActorRevision = actor.channelActorRevision,
            idempotencyKey = command.idempotencyKey,
            commandDigest = digest,
        )
        return ExecutionOutcome.Applied(RecordMutationReceipt(recordId, editRevision = 1L, publishedRevision = null, created = true))
    }

    private fun executeReplace(
        actor: ScopedActor,
        command: RecordCommand.Replace,
        ctx: WriteContext,
    ): ExecutionOutcome {
        requireCapability(actor, EditorialCapability.EDIT)
        val repo = EditorialRecordRepository(ctx.db, ctx.schema)
        val record = repo.lockRecord(actor.siteId, actor.recordType, command.recordId) ?: notFound()
        val active = ctx.activeShape ?: conflict("No active editor shape mapping")
        if (active.pin.shapeId != command.shapeVersion.shapeId || active.pin.shapeVersion != command.shapeVersion.shapeVersion) {
            conflict("Submitted shape version does not match active editor mapping")
        }
        if (record.editRevision != command.expectedRevision) conflict("Stale expected_revision")
        if (record.archived) conflict("Cannot replace an archived record")
        val validatedValues = EditorialValidation.validateEditorSubmission(command.slug, command.values, active, ctx.presentation)
        val newPayloadJson = EditorialValidation.encodeCanonicalPayload(active.editorIds, validatedValues)
        val currentWorking = checkNotNull(repo.readRevision(record.id, record.workingRevision))
        val unchanged =
            currentWorking.shapeId == active.pin.shapeId &&
                currentWorking.shapeVersion == active.pin.shapeVersion &&
                currentWorking.workingSlug == command.slug &&
                canonicalEquals(currentWorking.payloadJson, active, validatedValues)
        if (unchanged) {
            return ExecutionOutcome.Applied(
                RecordMutationReceipt(record.id, record.editRevision, record.publishedRevision),
                noOp = true,
            )
        }
        if (repo.countSiteRevisions(actor.siteId) >= EditorialLimits.MAX_REVISIONS_PER_SITE) {
            quota("Site revision quota (${EditorialLimits.MAX_REVISIONS_PER_SITE}) exceeded")
        }
        val nextRev = repo.maxRevision(record.id) + 1L
        val newEdit = repo.replaceWorking(record, nextRev, command.slug, active.pin, newPayloadJson, actor.stableActor)
        return ExecutionOutcome.Applied(RecordMutationReceipt(record.id, newEdit, record.publishedRevision))
    }

    private fun executePublish(
        actor: ScopedActor,
        command: RecordCommand.Publish,
        ctx: WriteContext,
    ): ExecutionOutcome {
        requireInteractivePublish(actor)
        val repo = EditorialRecordRepository(ctx.db, ctx.schema)
        val record = repo.lockRecord(actor.siteId, actor.recordType, command.recordId) ?: notFound()
        if (record.editRevision != command.expectedRevision) conflict("Stale expected_revision")
        if (record.archived) conflict("Cannot publish an archived record")
        if (record.publishedRevision == record.workingRevision) {
            return ExecutionOutcome.Applied(
                RecordMutationReceipt(record.id, record.editRevision, record.publishedRevision),
                noOp = true,
            )
        }
        val working = checkNotNull(repo.readRevision(record.id, record.workingRevision))
        val workingShape = ctx.shapeLoader(working.shapeId, working.shapeVersion)
        val validatedValues =
            EditorialValidation.validateStoredRevision(working.workingSlug, working.payloadJson, workingShape, ctx.presentation)
        val compatible =
            EditorialValidation.isPublishCompatible(
                validatedValues,
                workingShape,
                ctx.activeShape,
                ctx.exposedReaders,
                ctx.presentation,
            )
        if (!compatible) {
            conflict("Working revision is incompatible with active mapping or exposed readers")
        }
        if (repo.hasCompetingPublishedSlug(actor.siteId, actor.recordType, working.workingSlug, record.id)) {
            conflict("Published slug '${working.workingSlug}' is already in use")
        }
        val publicValues = workingShape.publicIds.associateWith { validatedValues[it] }
        val publicJson = EditorialValidation.encodeCanonicalPayload(workingShape.publicIds, publicValues)
        val newEdit = repo.publishWorking(record, working, publicJson, actor.stableActor)
        return ExecutionOutcome.Applied(RecordMutationReceipt(record.id, newEdit, working.revision))
    }

    private fun executeWithdraw(
        actor: ScopedActor,
        command: RecordCommand.Withdraw,
        ctx: WriteContext,
    ): ExecutionOutcome {
        requireInteractivePublish(actor)
        val repo = EditorialRecordRepository(ctx.db, ctx.schema)
        val record = repo.lockRecord(actor.siteId, actor.recordType, command.recordId) ?: notFound()
        if (record.editRevision != command.expectedRevision) conflict("Stale expected_revision")
        if (record.archived) conflict("Cannot withdraw an archived record")
        if (record.publishedRevision == null) {
            return ExecutionOutcome.Applied(RecordMutationReceipt(record.id, record.editRevision, null), noOp = true)
        }
        val newEdit = repo.withdraw(record, actor.stableActor)
        return ExecutionOutcome.Applied(RecordMutationReceipt(record.id, newEdit, null))
    }

    private fun executeArchive(
        actor: ScopedActor,
        command: RecordCommand.Archive,
        ctx: WriteContext,
    ): ExecutionOutcome {
        requireInteractivePublish(actor)
        val repo = EditorialRecordRepository(ctx.db, ctx.schema)
        val record = repo.lockRecord(actor.siteId, actor.recordType, command.recordId) ?: notFound()
        if (record.editRevision != command.expectedRevision) conflict("Stale expected_revision")
        if (record.archived) {
            return ExecutionOutcome.Applied(RecordMutationReceipt(record.id, record.editRevision, null), noOp = true)
        }
        val newEdit = repo.archive(record, actor.stableActor)
        return ExecutionOutcome.Applied(RecordMutationReceipt(record.id, newEdit, null))
    }

    private fun canonicalEquals(
        storedJson: String,
        shape: EditorialShape,
        candidateValues: Map<String, PagesValue?>,
    ): Boolean {
        val raw = EditorialValidation.decodePayloadMap(storedJson) ?: return false
        val normalized = linkedMapOf<String, PagesValue?>()
        for (field in shape.editorFields) {
            val read =
                co.datapipelines.pages.internal.WireValues
                    .read(field, raw[field.id])
            if (read !is co.datapipelines.pages.internal.WireValues.Read.Value) return false
            normalized[field.id] = read.value
        }
        return EditorialValidation.encodeCanonicalPayload(shape.editorIds, normalized) ==
            EditorialValidation.encodeCanonicalPayload(shape.editorIds, candidateValues)
    }

    private fun requireCapability(
        actor: ScopedActor,
        capability: EditorialCapability,
    ) {
        if (!actor.holds(capability)) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_AUTHORING_DISABLED, "Missing required capability $capability")
        }
    }

    private fun requireInteractivePublish(actor: ScopedActor) {
        requireCapability(actor, EditorialCapability.PUBLISH)
        if (!actor.interactiveHuman) {
            throw DatapipelinesException(
                PagesErrorCodes.PAGE_AUTHORING_DISABLED,
                "Publication lifecycle requires interactive human session",
            )
        }
    }

    private fun encodeCursor(
        lastId: UUID,
        actor: ScopedActor,
        filter: RecordListFilter,
        committedSequence: Long,
        visibilityTag: String,
    ): String {
        val binding = cursorBindingHash(actor, filter, committedSequence, visibilityTag)
        val payload = "$lastId|$binding"
        return Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toByteArray(StandardCharsets.UTF_8))
    }

    private fun decodeCursor(
        cursor: String,
        actor: ScopedActor,
        filter: RecordListFilter,
        committedSequence: Long,
        visibilityTag: String,
    ): UUID {
        val decoded =
            runCatching { String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8) }.getOrNull()
                ?: throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Malformed operator cursor")
        val parts = decoded.split('|')
        val id = if (parts.size == 2) runCatching { UUID.fromString(parts[0]) }.getOrNull() else null
        val expected = cursorBindingHash(actor, filter, committedSequence, visibilityTag)
        if (id == null || !MessageDigest.isEqual(parts[1].toByteArray(), expected.toByteArray())) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Stale or foreign operator cursor")
        }
        return id
    }

    private fun cursorBindingHash(
        actor: ScopedActor,
        filter: RecordListFilter,
        committedSequence: Long,
        visibilityTag: String,
    ): String {
        val input =
            listOf(
                actor.workspaceId.toString(),
                actor.stableActor,
                actor.channelActorRevision,
                actor.siteId.toString(),
                actor.recordType,
                filter.name,
                committedSequence.toString(),
                visibilityTag,
            ).joinToString(":")
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input.toByteArray(StandardCharsets.UTF_8)))
    }

    private fun notFound(): Nothing = throw DatapipelinesException(PagesErrorCodes.CONTENT_NOT_FOUND, "Record not found")

    private fun conflict(message: String): Nothing = throw DatapipelinesException(PagesErrorCodes.CONTENT_CONFLICT, message)

    private fun quota(message: String): Nothing = throw DatapipelinesException(PagesErrorCodes.CONTENT_QUOTA, message)

    companion object {
        /** Protocol level registered under `writers.content-session` in `build-capabilities.json` (P-7). */
        const val WRITER_PROTOCOL_VERSION: Int = EditorialLimits.RECORD_WRITER_PROTOCOL_VERSION
        const val WRITER_ADAPTER_ID: String = "pages.editorial.record-writer"
    }
}

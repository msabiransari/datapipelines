package co.datapipelines.application.pages

import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.pages.ContentStoreBinding
import co.datapipelines.pages.ContentStoreBusyException
import co.datapipelines.pages.ContentStoreJournal
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.EditorialCapability
import co.datapipelines.pages.EditorialLimits
import co.datapipelines.pages.EditorialRecordRepository
import co.datapipelines.pages.EditorialShape
import co.datapipelines.pages.EditorialSqlDeadlines
import co.datapipelines.pages.EditorialValidation
import co.datapipelines.pages.ExposedReaderRequirement
import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentation
import co.datapipelines.pages.ParticipantMarkers
import co.datapipelines.pages.RecordBindingQuery
import co.datapipelines.pages.RecordBindingResult
import co.datapipelines.pages.RecordCommand
import co.datapipelines.pages.RecordDetail
import co.datapipelines.pages.RecordListFilter
import co.datapipelines.pages.RecordListPage
import co.datapipelines.pages.RecordMutationReceipt
import co.datapipelines.pages.RecordService
import co.datapipelines.pages.RecordShapePin
import co.datapipelines.pages.ScopedActor
import co.datapipelines.pages.SitemapReadResult
import co.datapipelines.pages.StoreRole
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.WorkspaceJournal
import co.datapipelines.pages.WorkspaceReservation
import co.datapipelines.pages.witness.WitnessHeadChangedException
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.pipeline.RequestLimits
import co.datapipelines.typesystem.DatapipelinesException
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import org.springframework.transaction.support.TransactionOperations
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.io.InputStream
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Deterministic test hooks for B 519/531/534/555 lock interleavings, cancellation interrupts, and pending-wait proofs. */
data class EditorialHooks(
    val onPendingWait: () -> Unit = {},
    val afterReservationBeforeContentLock: (WorkspaceReservation) -> Unit = {},
    val afterContentLockBeforeCommit: (WorkspaceReservation) -> Unit = {},
    val afterContentCommit: (WorkspaceReservation) -> Unit = {},
    val afterMetadataCommit: (WorkspaceReservation) -> Unit = {},
    val afterWitnessReady: (WorkspaceReservation) -> Unit = {},
    val afterOwningCancelCommit: (WorkspaceReservation) -> Unit = {},
    val afterPeerCancelCommit: (WorkspaceReservation) -> Unit = {},
    val beforePublicDisclosure: () -> Unit = {},
) {
    companion object {
        val NONE = EditorialHooks()
    }
}

/**
 * Application-layer editorial record orchestrator (B §§4–5, 8; I 64, 235–245; P5 A1–A3).
 *
 * Coordinates [EditorialSessionAuthority], [WorkspaceContinuity], [SiteContentStoreService],
 * [PagesContentStorePools] and [RecordService] while holding zero metadata transactions or connections
 * across witness or content-store calls, re-verifying live authority and authoritative site/type state
 * after waits and under reservation before effect/disclosure, enforcing visibility before mapping
 * diagnostics, decoding bounded wire inputs once, and propagating remaining monotonic lock/statement
 * deadlines across all content and metadata transactions.
 */
@Suppress("LongParameterList", "TooManyFunctions")
class EditorialRecordService(
    private val continuity: WorkspaceContinuity,
    private val authority: WorkspaceAuthority,
    private val transaction: TransactionOperations,
    private val jdbc: JdbcOperations,
    private val contentStores: SiteContentStoreService,
    private val sessionAuthority: EditorialSessionAuthority,
    private val presentation: PagesPresentation,
    val recordService: RecordService = RecordService(),
    private val maxRequestBytes: Long = RequestLimits.DEFAULT_MAX_REQUEST_BYTES,
    private val defaultDeadlineMs: Long = DEFAULT_DEADLINE_MS,
    override val protocolVersion: Int = RecordService.WRITER_PROTOCOL_VERSION,
) : PagesWriterAdapter {
    override val adapterId: String = RecordService.WRITER_ADAPTER_ID

    private val meta = EditorialMetadataQueries(jdbc, presentation)
    private val reads =
        EditorialReadCoordinator(
            continuity,
            transaction,
            jdbc,
            contentStores,
            sessionAuthority,
            presentation,
            recordService,
            meta,
        )

    /** Interactive human session editorial mutation (A1–A2, Roles). */
    @Suppress("LongParameterList")
    fun executeSession(
        principal: AuthenticatedPrincipal,
        workspaceId: UUID,
        siteId: UUID,
        recordType: String,
        command: RecordCommand,
        deadlineMs: Long = defaultDeadlineMs,
        hooks: EditorialHooks = EditorialHooks.NONE,
        operationId: UUID = UUID.randomUUID(),
    ): RecordMutationReceipt {
        outside()
        val requiredCap = requiredCapability(command)
        val authorize = { sessionAuthority.authorize(principal, workspaceId, siteId, recordType, requiredCap) }
        return executeAuthorized(authorize, command, deadlineMs, hooks, operationId)
    }

    /** Single-producer wire `Create` entry over a raw UTF-8 stream (closed `{slug, shape_version, values}`). */
    @Suppress("LongParameterList")
    fun executeSessionCreateWire(
        principal: AuthenticatedPrincipal,
        workspaceId: UUID,
        siteId: UUID,
        recordType: String,
        idempotencyKey: String,
        rawUtf8: InputStream,
        deadlineMs: Long = defaultDeadlineMs,
        hooks: EditorialHooks = EditorialHooks.NONE,
        operationId: UUID = UUID.randomUUID(),
    ): RecordMutationReceipt {
        outside()
        val authorize = { sessionAuthority.authorize(principal, workspaceId, siteId, recordType, EditorialCapability.EDIT) }
        authorize()
        val cmd =
            RecordCommand.Create.fromWire(
                rawUtf8 = rawUtf8,
                idempotencyKey = idempotencyKey,
                resolveShape = { ref -> local { db -> meta.resolveShapePinByRef(db, workspaceId, ref) } },
                maxBytes = maxRequestBytes,
            )
        return executeAuthorized(authorize, cmd, deadlineMs, hooks, operationId)
    }

    /** Byte-array convenience overload for [executeSessionCreateWire]. */
    @Suppress("LongParameterList")
    fun executeSessionCreateWire(
        principal: AuthenticatedPrincipal,
        workspaceId: UUID,
        siteId: UUID,
        recordType: String,
        idempotencyKey: String,
        rawUtf8: ByteArray,
        deadlineMs: Long = defaultDeadlineMs,
        hooks: EditorialHooks = EditorialHooks.NONE,
        operationId: UUID = UUID.randomUUID(),
    ): RecordMutationReceipt =
        executeSessionCreateWire(
            principal,
            workspaceId,
            siteId,
            recordType,
            idempotencyKey,
            rawUtf8.inputStream(),
            deadlineMs,
            hooks,
            operationId,
        )

    /** Single-producer wire `Replace` entry over a raw UTF-8 stream (closed `{expected_revision, slug, shape_version, values}`). */
    @Suppress("LongParameterList")
    fun executeSessionReplaceWire(
        principal: AuthenticatedPrincipal,
        workspaceId: UUID,
        siteId: UUID,
        recordType: String,
        recordId: UUID,
        rawUtf8: InputStream,
        deadlineMs: Long = defaultDeadlineMs,
        hooks: EditorialHooks = EditorialHooks.NONE,
        operationId: UUID = UUID.randomUUID(),
    ): RecordMutationReceipt {
        outside()
        val authorize = { sessionAuthority.authorize(principal, workspaceId, siteId, recordType, EditorialCapability.EDIT) }
        authorize()
        val cmd =
            RecordCommand.Replace.fromWire(
                recordId = recordId,
                rawUtf8 = rawUtf8,
                resolveShape = { ref -> local { db -> meta.resolveShapePinByRef(db, workspaceId, ref) } },
                maxBytes = maxRequestBytes,
            )
        return executeAuthorized(authorize, cmd, deadlineMs, hooks, operationId)
    }

    /** Byte-array convenience overload for [executeSessionReplaceWire]. */
    @Suppress("LongParameterList")
    fun executeSessionReplaceWire(
        principal: AuthenticatedPrincipal,
        workspaceId: UUID,
        siteId: UUID,
        recordType: String,
        recordId: UUID,
        rawUtf8: ByteArray,
        deadlineMs: Long = defaultDeadlineMs,
        hooks: EditorialHooks = EditorialHooks.NONE,
        operationId: UUID = UUID.randomUUID(),
    ): RecordMutationReceipt =
        executeSessionReplaceWire(
            principal,
            workspaceId,
            siteId,
            recordType,
            recordId,
            rawUtf8.inputStream(),
            deadlineMs,
            hooks,
            operationId,
        )

    /**
     * Common [RecordService] entry accepting a pre-verified [ScopedActor] with an explicit
     * `channel_actor_revision` (`"session"`, `"consent:<id>:<rev>"`, or `"service:<id>:<rev>"`).
     */
    fun executeDirect(
        actor: ScopedActor,
        command: RecordCommand,
        deadlineMs: Long = defaultDeadlineMs,
        hooks: EditorialHooks = EditorialHooks.NONE,
        operationId: UUID = UUID.randomUUID(),
    ): RecordMutationReceipt {
        outside()
        val requiredCap = requiredCapability(command)
        if (!actor.holds(requiredCap)) {
            throw DatapipelinesException(EditorialSessionAuthority.AUTH_FORBIDDEN, "Actor lacks $requiredCap")
        }
        return executeAuthorized({ actor }, command, deadlineMs, hooks, operationId)
    }

    /** Single-producer wire `Create` entry for direct [ScopedActor] callers. */
    @Suppress("LongParameterList")
    fun executeDirectCreateWire(
        actor: ScopedActor,
        idempotencyKey: String,
        rawUtf8: InputStream,
        deadlineMs: Long = defaultDeadlineMs,
        hooks: EditorialHooks = EditorialHooks.NONE,
        operationId: UUID = UUID.randomUUID(),
    ): RecordMutationReceipt {
        outside()
        if (!actor.holds(EditorialCapability.EDIT)) {
            throw DatapipelinesException(EditorialSessionAuthority.AUTH_FORBIDDEN, "Actor lacks EDIT")
        }
        val cmd =
            RecordCommand.Create.fromWire(
                rawUtf8 = rawUtf8,
                idempotencyKey = idempotencyKey,
                resolveShape = { ref -> local { db -> meta.resolveShapePinByRef(db, actor.workspaceId, ref) } },
                maxBytes = maxRequestBytes,
            )
        return executeAuthorized({ actor }, cmd, deadlineMs, hooks, operationId)
    }

    /** Authorized operator summary listing from a read-only writer-pool snapshot (A3). */
    @Suppress("LongParameterList")
    fun listOperator(
        principal: AuthenticatedPrincipal,
        workspaceId: UUID,
        siteId: UUID,
        recordType: String,
        filter: RecordListFilter = RecordListFilter.ALL,
        limit: Int = EditorialLimits.DEFAULT_LIST_LIMIT,
        cursor: String? = null,
        deadlineMs: Long = defaultDeadlineMs,
        hooks: EditorialHooks = EditorialHooks.NONE,
    ): RecordListPage {
        outside()
        return reads.listOperator(principal, workspaceId, siteId, recordType, filter, limit, cursor, deadlineNanos(deadlineMs), hooks)
    }

    /** Authorized operator record detail from a single read-only writer-pool snapshot (B 237, 253). */
    @Suppress("LongParameterList")
    fun getOperator(
        principal: AuthenticatedPrincipal,
        workspaceId: UUID,
        siteId: UUID,
        recordType: String,
        recordId: UUID,
        deadlineMs: Long = defaultDeadlineMs,
        hooks: EditorialHooks = EditorialHooks.NONE,
    ): RecordDetail {
        outside()
        return reads.getOperator(principal, workspaceId, siteId, recordType, recordId, deadlineNanos(deadlineMs), hooks)
    }

    /** Authorized working-preview reader on the writer pool projecting only trusted public fields (A3). */
    @Suppress("LongParameterList")
    fun readWorkingPreview(
        principal: AuthenticatedPrincipal,
        workspaceId: UUID,
        query: RecordBindingQuery,
        previewAuthorized: () -> Boolean,
        previewGrantApproved: () -> Boolean,
        deadlineMs: Long = defaultDeadlineMs,
        hooks: EditorialHooks = EditorialHooks.NONE,
    ): RecordBindingResult {
        outside()
        return reads.readWorkingPreview(
            principal,
            workspaceId,
            query,
            previewAuthorized,
            previewGrantApproved,
            deadlineNanos(deadlineMs),
            hooks,
        )
    }

    /** Public binding read strictly through P4's restricted reader login and published view (A3). */
    fun readPublicBinding(
        workspaceId: UUID,
        query: RecordBindingQuery,
        requireSiteEnabled: Boolean = true,
        deadlineMs: Long = defaultDeadlineMs,
        hooks: EditorialHooks = EditorialHooks.NONE,
    ): RecordBindingResult {
        outside()
        return reads.readPublicBinding(workspaceId, query, requireSiteEnabled, deadlineNanos(deadlineMs), hooks)
    }

    /** Bounded published sitemap enumeration strictly through P4's restricted reader login (B 178, A3). */
    @Suppress("LongParameterList")
    fun readPublicSitemap(
        workspaceId: UUID,
        siteId: UUID,
        recordType: String,
        shapeId: UUID,
        shapeVersion: Int,
        fields: List<String>,
        pathPrefix: String,
        literalPaths: Set<String> = emptySet(),
        maxUrls: Int = DEFAULT_SITEMAP_MAX_URLS,
        maxBytes: Long = DEFAULT_SITEMAP_MAX_BYTES,
        requireSiteEnabled: Boolean = true,
        deadlineMs: Long = defaultDeadlineMs,
        hooks: EditorialHooks = EditorialHooks.NONE,
    ): SitemapReadResult {
        outside()
        return reads.readPublicSitemap(
            workspaceId,
            siteId,
            recordType,
            shapeId,
            shapeVersion,
            fields,
            pathPrefix,
            literalPaths,
            maxUrls,
            maxBytes,
            requireSiteEnabled,
            deadlineNanos(deadlineMs),
            hooks,
        )
    }

    private fun executeAuthorized(
        authorize: () -> ScopedActor,
        command: RecordCommand,
        deadlineMs: Long,
        hooks: EditorialHooks,
        operationId: UUID,
    ): RecordMutationReceipt {
        EditorialValidation.enforceCommandBounds(command, maxRequestBytes)
        val deadlineNanos = deadlineNanos(deadlineMs)
        val initialActor = authorize()
        val scope = ContinuityScope(continuity.installation, initialActor.workspaceId)
        while (true) {
            authorize()
            val (pin, before, binding) =
                reads.pinBoundSiteAndPrefix(scope, initialActor.siteId, deadlineNanos, hooks, requireSiteEnabled = false)
            val actor = authorize()
            if (command is RecordCommand.Create) {
                val replayed = checkSettledCreateReplay(actor, command, binding, before, authorize, deadlineNanos)
                if (replayed != null) return replayed
            }
            val addressedId = addressedRecordId(command)
            if (addressedId != null) {
                val visible = reads.verifyRecordVisible(binding, scope, pin, actor.siteId, actor.recordType, addressedId, deadlineNanos)
                if (visible == null) {
                    sleepOrUnavailable(deadlineNanos)
                    continue
                }
                if (!visible) throw DatapipelinesException(PagesErrorCodes.CONTENT_NOT_FOUND, "Record not found")
            }
            prepareNewMutation(actor, command, binding)
            val reservation = tryReserveContentWrite(before, operationId, deadlineNanos, hooks) ?: continue
            return runReservedContentWrite(reservation, command, binding, authorize, deadlineNanos, deadlineMs, hooks)
        }
    }

    private fun addressedRecordId(command: RecordCommand): UUID? =
        when (command) {
            is RecordCommand.Create -> null
            is RecordCommand.Replace -> command.recordId
            is RecordCommand.Publish -> command.recordId
            is RecordCommand.Withdraw -> command.recordId
            is RecordCommand.Archive -> command.recordId
        }

    private data class MutationPrep(
        val activeShape: EditorialShape?,
        val exposedReaders: List<ExposedReaderRequirement>,
        val workspaceShapes: Map<Pair<UUID, Int>, EditorialShape>,
    )

    private fun prepareNewMutation(
        actor: ScopedActor,
        command: RecordCommand,
        binding: ContentStoreBinding,
    ): MutationPrep {
        val prep = loadMutationPrep(actor, command)
        preValidateBeforeReserve(command, prep, binding)
        return prep
    }

    private fun loadMutationPrep(
        actor: ScopedActor,
        command: RecordCommand,
        deadlineNanos: Long? = null,
    ): MutationPrep {
        val work: (Connection) -> MutationPrep = { db ->
            val activeShape = meta.loadActiveEditorShape(db, actor.workspaceId, actor.siteId, actor.recordType)
            val readers =
                if (command is RecordCommand.Publish) {
                    meta.loadExposedReaders(db, actor.workspaceId, actor.siteId, actor.recordType)
                } else {
                    emptyList()
                }
            val shapes =
                if (command is RecordCommand.Publish) {
                    meta.loadWorkspaceShapes(db, actor.workspaceId)
                } else {
                    emptyMap()
                }
            MutationPrep(activeShape, readers, shapes)
        }
        return if (deadlineNanos == null) local(work) else localBounded(deadlineNanos, work)
    }

    private fun reloadAuthoritativePrepUnderReservation(
        actor: ScopedActor,
        command: RecordCommand,
        binding: ContentStoreBinding,
        deadlineNanos: Long,
    ): MutationPrep {
        val prep =
            localBounded(deadlineNanos) { db ->
                val site =
                    meta.readSite(db, actor.workspaceId, actor.siteId)
                        ?: throw DatapipelinesException(PagesErrorCodes.CONTENT_NOT_FOUND, "Site not found")
                if (site.bindingId != binding.bindingId) {
                    throw DatapipelinesException(PagesErrorCodes.CONTENT_NOT_FOUND, "Site is not bound to content store")
                }
                val activeShape = meta.loadActiveEditorShape(db, actor.workspaceId, actor.siteId, actor.recordType)
                val readers =
                    if (command is RecordCommand.Publish) {
                        meta.loadExposedReaders(db, actor.workspaceId, actor.siteId, actor.recordType)
                    } else {
                        emptyList()
                    }
                val shapes =
                    if (command is RecordCommand.Publish) {
                        meta.loadWorkspaceShapes(db, actor.workspaceId)
                    } else {
                        emptyMap()
                    }
                MutationPrep(activeShape, readers, shapes)
            }
        if (command is RecordCommand.Create) {
            val active = requireMatchingActiveShape(prep.activeShape, command.shapeVersion)
            EditorialValidation.validateEditorSubmission(command.slug, command.values, active, presentation)
        }
        return prep
    }

    private fun preValidateBeforeReserve(
        command: RecordCommand,
        prep: MutationPrep,
        binding: ContentStoreBinding,
    ) {
        check(binding.schemaLevel > 0)
        when (command) {
            is RecordCommand.Create -> {
                val active = requireMatchingActiveShape(prep.activeShape, command.shapeVersion)
                EditorialValidation.validateEditorSubmission(command.slug, command.values, active, presentation)
            }

            is RecordCommand.Replace -> {
                val active = requireMatchingActiveShape(prep.activeShape, command.shapeVersion)
                EditorialValidation.validateEditorSubmission(command.slug, command.values, active, presentation)
            }

            is RecordCommand.Publish, is RecordCommand.Withdraw, is RecordCommand.Archive -> {}
        }
    }

    private fun requireMatchingActiveShape(
        active: EditorialShape?,
        submitted: RecordShapePin,
    ): EditorialShape {
        if (active == null ||
            active.pin.shapeId != submitted.shapeId ||
            active.pin.shapeVersion != submitted.shapeVersion
        ) {
            throw DatapipelinesException(PagesErrorCodes.CONTENT_CONFLICT, "Active editor shape mapping missing or stale")
        }
        return active
    }

    @Suppress("LongParameterList", "TooGenericExceptionCaught")
    private fun checkSettledCreateReplay(
        actor: ScopedActor,
        command: RecordCommand.Create,
        binding: ContentStoreBinding,
        before: WorkspacePrefix,
        authorize: () -> ScopedActor,
        deadlineNanos: Long,
    ): RecordMutationReceipt? {
        val existing =
            try {
                contentStores.storePools().withConnection(binding.bindingId, StoreRole.WRITER, remainingMs(deadlineNanos)) { db ->
                    val prevAuto = db.autoCommit
                    db.autoCommit = false
                    try {
                        EditorialSqlDeadlines.applyStatementTimeout(db, remainingMs(deadlineNanos))
                        val found =
                            ContentStoreJournal(db, binding.schemaName).findCreateReceipt(
                                binding.bindingId,
                                actor.siteId,
                                actor.recordType,
                                actor.stableActor,
                                actor.channelActorRevision,
                                command.idempotencyKey,
                            )
                        db.rollback()
                        found
                    } finally {
                        runCatching { db.rollback() }
                        runCatching { db.autoCommit = prevAuto }
                    }
                }
            } catch (failure: Exception) {
                if (EditorialSqlDeadlines.isPgTimeout(failure)) unavailable()
                throw failure
            } ?: return null
        val submittedShape =
            localBounded(deadlineNanos) { db ->
                meta.loadShape(db, actor.workspaceId, command.shapeVersion.shapeId, command.shapeVersion.shapeVersion)
            }
        val validatedValues = EditorialValidation.validateEditorSubmission(command.slug, command.values, submittedShape, presentation)
        val digest = EditorialValidation.canonicalCreateDigest(command.slug, submittedShape, validatedValues)
        if (existing.commandDigest != digest) {
            throw DatapipelinesException(PagesErrorCodes.CONTENT_CONFLICT, "Idempotency-Key reused with a different body")
        }
        authorize()
        val siteStillActive = localOrNull { db -> meta.readSite(db, actor.workspaceId, actor.siteId) } != null
        if (!siteStillActive) throw DatapipelinesException(PagesErrorCodes.CONTENT_NOT_FOUND, "Site not found")
        val pin =
            try {
                continuity.pin(actor.workspaceId)
            } catch (_: WitnessHeadChangedException) {
                return null
            } catch (e: DatapipelinesException) {
                if (e.code == PagesErrorCodes.PAGE_UNAVAILABLE) return null
                throw e
            }
        if (pin.ready?.head != before.position) return null
        return RecordMutationReceipt(
            id = existing.recordId,
            editRevision = existing.originalRevision,
            publishedRevision = null,
            created = false,
            replayed = true,
        )
    }

    @Suppress("LongParameterList")
    private fun runReservedContentWrite(
        reservation: WorkspaceReservation,
        command: RecordCommand,
        binding: ContentStoreBinding,
        authorize: () -> ScopedActor,
        deadlineNanos: Long,
        originalDeadlineMs: Long,
        hooks: EditorialHooks,
    ): RecordMutationReceipt {
        hooks.afterReservationBeforeContentLock(reservation)
        val preSettled = checkPreSettledAfterDeadline(reservation, binding, deadlineNanos, originalDeadlineMs)
        if (preSettled != null) return preSettled
        var outcome: RecordService.ExecutionOutcome? = null
        var admittedActor: ScopedActor? = null
        val contentReceipt =
            try {
                val currentActor = authorize()
                admittedActor = currentActor
                val freshPrep = reloadAuthoritativePrepUnderReservation(currentActor, command, binding, deadlineNanos)
                val shapeLoader = shapeLookup(freshPrep.workspaceShapes)
                withContentTx(binding.bindingId, deadlineNanos) { db ->
                    val journal = ContentStoreJournal(db, binding.schemaName)
                    journal.write(reservation, auditActor = currentActor.stableActor) { lockedDb ->
                        hooks.afterContentLockBeforeCommit(reservation)
                        val ctx =
                            RecordService.WriteContext(
                                db = lockedDb,
                                schema = binding.schemaName,
                                bindingId = binding.bindingId,
                                activeShape = freshPrep.activeShape,
                                shapeLoader = shapeLoader,
                                exposedReaders = freshPrep.exposedReaders,
                                presentation = presentation,
                            )
                        val exec = recordService.execute(currentActor, command, ctx)
                        outcome = exec
                        when (exec) {
                            is RecordService.ExecutionOutcome.Applied -> exec.receipt.id to exec.receipt.editRevision
                            is RecordService.ExecutionOutcome.ConcurrentCreateReplay -> throw ConcurrentReplaySignal(exec)
                        }
                    }
                }
            } catch (replay: ConcurrentReplaySignal) {
                settleCancellation(reservation, binding, deadlineNanos, hooks)
                val actor = checkNotNull(admittedActor)
                return resolveConcurrentReplay(replay.outcome, authorize, actor.workspaceId, actor.siteId)
            } catch (refusal: DatapipelinesException) {
                if (refusal is ContentStoreBusyException) throw refusal
                if (refusal.code == PagesErrorCodes.PAGE_UNAVAILABLE) {
                    val settled = checkPreSettledAfterDeadline(reservation, binding, deadlineNanos, originalDeadlineMs)
                    if (settled != null) return settled
                    throw refusal
                }
                settleCancellation(reservation, binding, deadlineNanos, hooks)
                throw refusal
            }
        hooks.afterContentCommit(reservation)
        if (contentReceipt.outcome == OperationOutcome.CANCELLED) {
            finishMetadataAndWitness(reservation, contentReceipt.outcome, deadlineNanos, hooks, isCancel = true)
            contentConflict("Record write reservation was cancelled")
        }
        finishMetadataAndWitness(reservation, contentReceipt.outcome, deadlineNanos, hooks, isCancel = false)
        val applied = outcome as? RecordService.ExecutionOutcome.Applied
        return applied?.receipt
            ?: readBackAppliedReceipt(binding, contentReceipt, deadlineNanos)
    }

    private fun readBackAppliedReceipt(
        binding: ContentStoreBinding,
        contentReceipt: co.datapipelines.pages.ContentOperationReceipt,
        deadlineNanos: Long,
    ): RecordMutationReceipt {
        val recId = checkNotNull(contentReceipt.recordId)
        val pubRev =
            contentStores.storePools().withConnection(binding.bindingId, StoreRole.WRITER, remainingMs(deadlineNanos)) { db ->
                EditorialRecordRepository(db, binding.schemaName).readPublishedRevision(recId)
            }
        return RecordMutationReceipt(recId, checkNotNull(contentReceipt.resultRevision), pubRev)
    }

    private fun shapeLookup(shapes: Map<Pair<UUID, Int>, EditorialShape>): (UUID, Int) -> EditorialShape =
        { sId, sVer ->
            shapes[sId to sVer] ?: throw DatapipelinesException(PagesErrorCodes.SHAPE_NOT_FOUND, "Shape $sId@$sVer not found")
        }

    private fun contentConflict(message: String): Nothing = throw DatapipelinesException(PagesErrorCodes.CONTENT_CONFLICT, message)

    private class ConcurrentReplaySignal(
        val outcome: RecordService.ExecutionOutcome.ConcurrentCreateReplay,
    ) : RuntimeException()

    private fun resolveConcurrentReplay(
        replay: RecordService.ExecutionOutcome.ConcurrentCreateReplay,
        authorize: () -> ScopedActor,
        workspaceId: UUID,
        siteId: UUID,
    ): RecordMutationReceipt {
        if (replay.existing.commandDigest != replay.submittedDigest) {
            throw DatapipelinesException(PagesErrorCodes.CONTENT_CONFLICT, "Idempotency-Key reused with a different body")
        }
        authorize()
        val siteStillActive = localOrNull { db -> meta.readSite(db, workspaceId, siteId) } != null
        if (!siteStillActive) throw DatapipelinesException(PagesErrorCodes.CONTENT_NOT_FOUND, "Site not found")
        continuity.pin(workspaceId)
        return RecordMutationReceipt(
            id = replay.existing.recordId,
            editRevision = replay.existing.originalRevision,
            publishedRevision = null,
            created = false,
            replayed = true,
        )
    }

    @Suppress("TooGenericExceptionCaught")
    private fun checkPreSettledAfterDeadline(
        reservation: WorkspaceReservation,
        binding: ContentStoreBinding,
        deadlineNanos: Long,
        originalDeadlineMs: Long,
    ): RecordMutationReceipt? {
        if (TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()) > 0L) return null
        val scope = reservation.target.metadata.scope
        val observed = observeStable(scope)
        if (observed.state == WorkspacePrefix.State.HELD) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_RECOVERY_HOLD, "Workspace admission held")
        }
        if (observed.state == WorkspacePrefix.State.PENDING && observed.pending == reservation) {
            unavailable()
        }
        val witnessed = observed.settledOutcome(reservation) ?: unavailable()
        val probeBudgetMs = minOf(POST_DEADLINE_PROBE_MS, originalDeadlineMs.coerceAtLeast(1L))
        val probeDeadline = deadlineNanos(probeBudgetMs)
        val metaReceipt =
            try {
                localBounded(probeDeadline) { db ->
                    listOfNotNull(WorkspaceJournal(db).readback(scope, reservation.operationId))
                }.singleOrNull()
            } catch (_: Exception) {
                null
            } ?: unavailable()
        val (contentReceipt, publishedRev) =
            try {
                probeContentSettlement(binding, reservation.operationId, probeDeadline)
            } catch (_: Exception) {
                null
            } ?: unavailable()
        return evaluateSettledProof(reservation, witnessed, metaReceipt, contentReceipt, publishedRev)
    }

    private fun probeContentSettlement(
        binding: ContentStoreBinding,
        operationId: UUID,
        probeDeadline: Long,
    ): Pair<co.datapipelines.pages.ContentOperationReceipt, Long?>? =
        contentStores.storePools().withConnection(binding.bindingId, StoreRole.WRITER, remainingMs(probeDeadline)) { db ->
            val prevAuto = db.autoCommit
            val prevReadOnly = db.isReadOnly
            db.autoCommit = false
            db.isReadOnly = true
            try {
                EditorialSqlDeadlines.applyStatementTimeout(db, remainingMs(probeDeadline))
                val op = ContentStoreJournal(db, binding.schemaName).readOperation(operationId)
                val pubRev = op?.recordId?.let { EditorialRecordRepository(db, binding.schemaName).readPublishedRevision(it) }
                db.rollback()
                op?.let { it to pubRev }
            } finally {
                runCatching { db.rollback() }
                runCatching { db.isReadOnly = prevReadOnly }
                runCatching { db.autoCommit = prevAuto }
            }
        }

    private fun evaluateSettledProof(
        reservation: WorkspaceReservation,
        witnessed: OperationOutcome,
        metaReceipt: co.datapipelines.pages.WorkspaceReceipt,
        contentReceipt: co.datapipelines.pages.ContentOperationReceipt,
        publishedRev: Long?,
    ): RecordMutationReceipt {
        val targetSeq = reservation.target.metadata.committedSequence
        val priorContent = checkNotNull(reservation.predecessor.markers.content)
        val targetContent = checkNotNull(reservation.target.content)
        val idsMatch =
            metaReceipt.operationId == reservation.operationId &&
                contentReceipt.operationId == reservation.operationId &&
                metaReceipt.metadata.committedSequence == targetSeq &&
                contentReceipt.reservedSequence == targetSeq
        if (!idsMatch) unavailable()
        if (witnessed == OperationOutcome.CANCELLED &&
            metaReceipt.outcome == OperationOutcome.CANCELLED &&
            contentReceipt.outcome == OperationOutcome.CANCELLED &&
            contentReceipt.committedEpoch == priorContent.epoch
        ) {
            contentConflict("Record write reservation was cancelled")
        }
        val committedOk =
            witnessed == OperationOutcome.COMMITTED &&
                metaReceipt.outcome == OperationOutcome.COMMITTED &&
                contentReceipt.outcome == OperationOutcome.COMMITTED &&
                metaReceipt.metadata == reservation.target.metadata &&
                contentReceipt.committedEpoch == targetContent.epoch
        if (!committedOk) unavailable()
        return RecordMutationReceipt(
            id = checkNotNull(contentReceipt.recordId),
            editRevision = checkNotNull(contentReceipt.resultRevision),
            publishedRevision = publishedRev,
        )
    }

    private fun observeStable(scope: ContinuityScope): WorkspacePrefix {
        repeat(WITNESS_RETRY_ATTEMPTS) {
            try {
                return continuity.observe(scope)
            } catch (_: WitnessHeadChangedException) {
                Thread.sleep(POLL_MS)
            }
        }
        return continuity.observe(scope)
    }

    private fun settleCancellation(
        reservation: WorkspaceReservation,
        binding: ContentStoreBinding,
        deadlineNanos: Long,
        hooks: EditorialHooks,
    ) {
        val scope = reservation.target.metadata.scope
        val control = observeStable(scope)
        if (control.state != WorkspacePrefix.State.PENDING || control.pending != reservation) return
        val contentReceipt =
            withContentTx(binding.bindingId, deadlineNanos) { db ->
                ContentStoreJournal(db, binding.schemaName).recover(reservation)
            }
        hooks.afterOwningCancelCommit(reservation)
        finishMetadataAndWitness(reservation, contentReceipt.outcome, deadlineNanos, hooks, isCancel = true)
    }

    private fun finishMetadataAndWitness(
        reservation: WorkspaceReservation,
        outcome: OperationOutcome,
        deadlineNanos: Long,
        hooks: EditorialHooks,
        isCancel: Boolean,
    ) {
        val scope = reservation.target.metadata.scope
        val control = observeStable(scope)
        if (control.state != WorkspacePrefix.State.PENDING || control.pending != reservation) return
        val metaReceipt =
            localBounded(deadlineNanos) { db ->
                if (outcome == OperationOutcome.CANCELLED) {
                    WorkspaceJournal(db).recover(reservation, control.deployment.fence)
                } else {
                    WorkspaceJournal(db).write(reservation, control.deployment.fence) { null }
                }
            }
        if (isCancel) hooks.afterPeerCancelCommit(reservation) else hooks.afterMetadataCommit(reservation)
        val settledContent =
            if (metaReceipt.outcome == OperationOutcome.CANCELLED) {
                checkNotNull(reservation.predecessor.markers.content)
                    .copy(committedSequence = reservation.target.metadata.committedSequence)
            } else {
                checkNotNull(reservation.target.content)
            }
        settleIfPending(reservation, metaReceipt, settledContent)
        if (!isCancel) hooks.afterWitnessReady(reservation)
    }

    @Suppress("TooGenericExceptionCaught")
    private fun settleIfPending(
        reservation: WorkspaceReservation,
        metaReceipt: co.datapipelines.pages.WorkspaceReceipt,
        settledContent: co.datapipelines.pages.ContentMarker,
    ) {
        val scope = reservation.target.metadata.scope
        val latest = observeStable(scope)
        if (latest.state != WorkspacePrefix.State.PENDING || latest.pending != reservation) return
        try {
            authority.settle(latest, metaReceipt, ParticipantMarkers(metaReceipt.metadata, settledContent))
        } catch (_: Exception) {
            val after = observeStable(scope)
            if (after.state == WorkspacePrefix.State.PENDING && after.pending == reservation) unavailable()
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun tryReserveContentWrite(
        before: WorkspacePrefix,
        operationId: UUID,
        deadlineNanos: Long,
        hooks: EditorialHooks,
    ): WorkspaceReservation? {
        val beforeMarkers = checkNotNull(before.markers)
        val beforeMeta = beforeMarkers.metadata
        val beforeContent = checkNotNull(beforeMarkers.content)
        val nextSeq = Math.incrementExact(beforeMeta.committedSequence)
        val nextMeta = beforeMeta.copy(committedSequence = nextSeq, epoch = Math.incrementExact(beforeMeta.epoch))
        val nextContent = beforeContent.copy(committedSequence = nextSeq, epoch = Math.incrementExact(beforeContent.epoch))
        return try {
            authority.reserve(before, operationId, ParticipantMarkers(nextMeta, nextContent))
        } catch (_: Exception) {
            hooks.onPendingWait()
            if (System.nanoTime() >= deadlineNanos) unavailable()
            Thread.sleep(POLL_MS)
            null
        }
    }

    private fun requiredCapability(command: RecordCommand): EditorialCapability =
        when (command) {
            is RecordCommand.Create, is RecordCommand.Replace -> EditorialCapability.EDIT
            is RecordCommand.Publish, is RecordCommand.Withdraw, is RecordCommand.Archive -> EditorialCapability.PUBLISH
        }

    @Suppress("TooGenericExceptionCaught")
    private fun <T> withContentTx(
        bindingId: UUID,
        deadlineNanos: Long,
        work: (Connection) -> T,
    ): T {
        val checkoutMs = remainingMs(deadlineNanos)
        return try {
            contentStores.storePools().withConnection(bindingId, StoreRole.WRITER, checkoutMs) { db ->
                db.autoCommit = false
                var committed = false
                try {
                    EditorialSqlDeadlines.applyTransactionDeadlines(db, remainingMs(deadlineNanos))
                    val result = work(db)
                    db.commit()
                    committed = true
                    result
                } finally {
                    if (!committed) runCatching { db.rollback() }
                    db.autoCommit = true
                }
            }
        } catch (failure: Exception) {
            if (EditorialSqlDeadlines.isPgTimeout(failure)) unavailable()
            throw failure
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun <T : Any> localBounded(
        deadlineNanos: Long,
        work: (Connection) -> T,
    ): T =
        try {
            local { db ->
                EditorialSqlDeadlines.applyTransactionDeadlines(db, remainingMs(deadlineNanos))
                work(db)
            }
        } catch (failure: Exception) {
            if (EditorialSqlDeadlines.isPgTimeout(failure)) unavailable()
            throw failure
        }

    private fun deadlineNanos(deadlineMs: Long): Long = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(deadlineMs.coerceAtLeast(1L))

    private fun remainingMs(deadlineNanos: Long): Long {
        val left = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
        if (left <= 0L) unavailable()
        return left
    }

    private fun sleepOrUnavailable(deadlineNanos: Long) {
        if (System.nanoTime() >= deadlineNanos) unavailable()
        Thread.sleep(POLL_MS)
    }

    private fun unavailable(): Nothing = throw DatapipelinesException(PagesErrorCodes.PAGE_UNAVAILABLE, "Workspace admission unavailable")

    private fun <T : Any> local(work: (Connection) -> T): T =
        checkNotNull(transaction.execute { checkNotNull(jdbc.execute(ConnectionCallback(work))) })

    private fun <T> localOrNull(work: (Connection) -> T?): T? = transaction.execute { jdbc.execute(ConnectionCallback(work)) }

    private fun outside() {
        check(!TransactionSynchronizationManager.isActualTransactionActive())
        check(!TransactionSynchronizationManager.isSynchronizationActive())
    }

    companion object {
        private const val DEFAULT_DEADLINE_MS = 3_000L
        private const val POST_DEADLINE_PROBE_MS = 250L
        private const val POLL_MS = 10L
        private const val WITNESS_RETRY_ATTEMPTS = 5
        private const val DEFAULT_SITEMAP_MAX_URLS = 1_000
        private const val DEFAULT_SITEMAP_MAX_BYTES = 262_144L
    }
}

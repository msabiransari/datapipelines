package co.datapipelines.application.pages

import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.pages.ContentStoreBinding
import co.datapipelines.pages.ContentStoreBusyException
import co.datapipelines.pages.ContentStoreJournal
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.EditorialCapability
import co.datapipelines.pages.EditorialLimits
import co.datapipelines.pages.EditorialShape
import co.datapipelines.pages.EditorialSqlDeadlines
import co.datapipelines.pages.EditorialValidation
import co.datapipelines.pages.ExposedReaderRequirement
import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentation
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
import co.datapipelines.pages.WorkspaceReservation
import co.datapipelines.pages.witness.WitnessHeadChangedException
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.pipeline.RequestLimits
import co.datapipelines.typesystem.DatapipelinesException
import org.springframework.jdbc.core.JdbcOperations
import org.springframework.transaction.support.TransactionOperations
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.io.InputStream
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Exact released projection presented to both working preview authorization checks. */
data class WorkingPreviewScope(
    val workspaceId: UUID,
    val siteId: UUID,
    val recordType: String,
    val shapePin: RecordShapePin,
    val fields: List<String>,
)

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
    val beforeContentReservation: () -> Unit = {},
    val beforeOperatorDisclosure: () -> Unit = {},
    val beforeReplayDisclosure: () -> Unit = {},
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
@Suppress("LongParameterList", "TooManyFunctions", "LargeClass")
class EditorialRecordService(
    private val continuity: WorkspaceContinuity,
    private val authority: WorkspaceAuthority,
    private val transaction: TransactionOperations,
    jdbc: JdbcOperations,
    private val contentStores: SiteContentStoreService,
    private val sessionAuthority: EditorialSessionAuthority,
    private val presentation: PagesPresentation,
    val recordService: RecordService = RecordService(),
    private val maxRequestBytes: Long = RequestLimits.DEFAULT_MAX_REQUEST_BYTES,
    private val defaultDeadlineMs: Long = DEFAULT_DEADLINE_MS,
    override val protocolVersion: Int = RecordService.WRITER_PROTOCOL_VERSION,
    private val nanoClock: () -> Long = System::nanoTime,
) : PagesWriterAdapter {
    override val adapterId: String = RecordService.WRITER_ADAPTER_ID

    private val meta = EditorialMetadataQueries(jdbc, presentation)
    private val settlement = EditorialWriteSettlement(continuity, authority, transaction, jdbc, contentStores)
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
            nanoClock,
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
        val authorize = {
            checkNotNull(
                transaction.execute {
                    sessionAuthority.authorize(principal, workspaceId, siteId, recordType, requiredCap, insideTransaction = true)
                },
            )
        }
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
        val authorize = {
            checkNotNull(
                transaction.execute {
                    sessionAuthority.authorize(
                        principal,
                        workspaceId,
                        siteId,
                        recordType,
                        EditorialCapability.EDIT,
                        insideTransaction = true,
                    )
                },
            )
        }
        authorize()
        val wireDeadline = settlement.deadlineNanos(deadlineMs)
        val cmd =
            RecordCommand.Create.fromWire(
                rawUtf8 = rawUtf8,
                idempotencyKey = idempotencyKey,
                resolveShape = { ref -> settlement.localBounded(wireDeadline) { db -> meta.resolveShapePinByRef(db, workspaceId, ref) } },
                maxBytes = maxRequestBytes,
            )
        return executeAuthorized(authorize, cmd, deadlineMs, hooks, operationId, wireDeadline)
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
        val authorize = {
            checkNotNull(
                transaction.execute {
                    sessionAuthority.authorize(
                        principal,
                        workspaceId,
                        siteId,
                        recordType,
                        EditorialCapability.EDIT,
                        insideTransaction = true,
                    )
                },
            )
        }
        authorize()
        val wireDeadline = settlement.deadlineNanos(deadlineMs)
        val cmd =
            RecordCommand.Replace.fromWire(
                recordId = recordId,
                rawUtf8 = rawUtf8,
                resolveShape = { ref -> settlement.localBounded(wireDeadline) { db -> meta.resolveShapePinByRef(db, workspaceId, ref) } },
                maxBytes = maxRequestBytes,
            )
        return executeAuthorized(authorize, cmd, deadlineMs, hooks, operationId, wireDeadline)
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
        val wireDeadline = settlement.deadlineNanos(deadlineMs)
        val cmd =
            RecordCommand.Create.fromWire(
                rawUtf8 = rawUtf8,
                idempotencyKey = idempotencyKey,
                resolveShape = { ref ->
                    settlement.localBounded(wireDeadline) { db -> meta.resolveShapePinByRef(db, actor.workspaceId, ref) }
                },
                maxBytes = maxRequestBytes,
            )
        return executeAuthorized({ actor }, cmd, deadlineMs, hooks, operationId, wireDeadline)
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
        val deadline = settlement.deadlineNanos(deadlineMs)
        return reads.listOperator(principal, workspaceId, siteId, recordType, filter, limit, cursor, deadline, hooks)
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
        return reads.getOperator(principal, workspaceId, siteId, recordType, recordId, settlement.deadlineNanos(deadlineMs), hooks)
    }

    /** Authorized working-preview reader on the writer pool projecting only trusted public fields (A3). */
    @Suppress("LongParameterList")
    fun readWorkingPreview(
        principal: AuthenticatedPrincipal,
        workspaceId: UUID,
        query: RecordBindingQuery,
        previewAuthorized: (WorkingPreviewScope) -> Boolean,
        previewGrantApproved: (WorkingPreviewScope) -> Boolean,
        deadlineMs: Long = defaultDeadlineMs,
        hooks: EditorialHooks = EditorialHooks.NONE,
        deadlineNanos: Long? = null,
    ): RecordBindingResult {
        outside()
        val effectiveDeadline = deadlineNanos ?: computeDeadlineNanos(deadlineMs)
        return reads.readWorkingPreview(
            principal,
            workspaceId,
            query,
            previewAuthorized,
            previewGrantApproved,
            effectiveDeadline,
            hooks,
        )
    }

    /** Public binding read strictly through P4's restricted reader login and published view (A3). */
    @Suppress("LongParameterList")
    fun readPublicBinding(
        workspaceId: UUID,
        query: RecordBindingQuery,
        requireSiteEnabled: Boolean = true,
        deadlineMs: Long = defaultDeadlineMs,
        hooks: EditorialHooks = EditorialHooks.NONE,
        deadlineNanos: Long? = null,
    ): RecordBindingResult {
        outside()
        val effectiveDeadline = deadlineNanos ?: computeDeadlineNanos(deadlineMs)
        return reads.readPublicBinding(workspaceId, query, requireSiteEnabled, effectiveDeadline, hooks)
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
        deadlineNanos: Long? = null,
    ): SitemapReadResult {
        outside()
        val effectiveDeadline = deadlineNanos ?: computeDeadlineNanos(deadlineMs)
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
            effectiveDeadline,
            hooks,
        )
    }

    private fun computeDeadlineNanos(deadlineMs: Long): Long = nanoClock() + TimeUnit.MILLISECONDS.toNanos(deadlineMs.coerceAtLeast(1L))

    private fun executeAuthorized(
        authorize: () -> ScopedActor,
        command: RecordCommand,
        deadlineMs: Long,
        hooks: EditorialHooks,
        operationId: UUID,
        deadlineNanos: Long = settlement.deadlineNanos(deadlineMs),
    ): RecordMutationReceipt {
        EditorialValidation.enforceCommandBounds(command, maxRequestBytes)
        val initialActor = authorize()
        val scope = ContinuityScope(continuity.installation, initialActor.workspaceId)
        var firstAttempt = true
        while (true) {
            attemptAuthorizedExecution(
                scope,
                initialActor.siteId,
                authorize,
                command,
                deadlineNanos,
                deadlineMs,
                hooks,
                operationId,
                recheckEntry = !firstAttempt,
            )?.let { return it }
            firstAttempt = false
        }
    }

    @Suppress("LongParameterList")
    private fun attemptAuthorizedExecution(
        scope: ContinuityScope,
        siteId: UUID,
        authorize: () -> ScopedActor,
        command: RecordCommand,
        deadlineNanos: Long,
        deadlineMs: Long,
        hooks: EditorialHooks,
        operationId: UUID,
        recheckEntry: Boolean = true,
    ): RecordMutationReceipt? {
        if (recheckEntry) authorize()
        val (pin, before, binding) =
            reads.pinBoundSiteAndPrefix(scope, siteId, deadlineNanos, hooks, requireSiteEnabled = false)
        val actor = authorize()
        if (command is RecordCommand.Create) {
            val replayed = checkSettledCreateReplay(actor, command, binding, before, authorize, deadlineNanos, hooks)
            if (replayed != null) return replayed
        }
        val addressedId = addressedRecordId(command)
        if (addressedId != null) {
            val visible = reads.verifyRecordVisible(binding, scope, pin, actor.siteId, actor.recordType, addressedId, deadlineNanos)
            if (visible == null) {
                settlement.sleepOrUnavailable(deadlineNanos)
                return null
            }
            if (!visible) notFound("Record not found")
        }
        prepareNewMutation(actor, command, binding, deadlineNanos)
        hooks.beforeContentReservation()
        val reservation = settlement.tryReserveContentWrite(before, operationId, deadlineNanos, hooks) ?: return null
        return runReservedContentWrite(reservation, command, binding, authorize, deadlineNanos, deadlineMs, hooks)
    }

    private fun prepareNewMutation(
        actor: ScopedActor,
        command: RecordCommand,
        binding: ContentStoreBinding,
        deadlineNanos: Long,
    ): MutationPrep {
        val prep = loadMutationPrep(actor, command, deadlineNanos)
        preValidateBeforeReserve(command, prep, binding, presentation)
        return prep
    }

    private fun loadMutationPrep(
        actor: ScopedActor,
        command: RecordCommand,
        deadlineNanos: Long,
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
        return settlement.localBounded(deadlineNanos, work)
    }

    private fun reloadAuthoritativePrepUnderReservation(
        actor: ScopedActor,
        command: RecordCommand,
        binding: ContentStoreBinding,
        deadlineNanos: Long,
    ): MutationPrep {
        val prep =
            settlement.localBounded(deadlineNanos) { db ->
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

    @Suppress("LongParameterList")
    private fun checkSettledCreateReplay(
        actor: ScopedActor,
        command: RecordCommand.Create,
        binding: ContentStoreBinding,
        before: WorkspacePrefix,
        authorize: () -> ScopedActor,
        deadlineNanos: Long,
        hooks: EditorialHooks,
    ): RecordMutationReceipt? {
        val existing = lookupCreateReceipt(actor, command, binding, deadlineNanos) ?: return null
        val submittedShape =
            settlement.localBounded(deadlineNanos) { db ->
                meta.loadShape(db, actor.workspaceId, command.shapeVersion.shapeId, command.shapeVersion.shapeVersion)
            }
        val validatedValues = EditorialValidation.validateEditorSubmission(command.slug, command.values, submittedShape, presentation)
        val digest = EditorialValidation.canonicalCreateDigest(command.slug, submittedShape, validatedValues)
        hooks.beforeReplayDisclosure()
        authorize()
        val siteStillActive = settlement.localBounded(deadlineNanos) { db -> meta.readSite(db, actor.workspaceId, actor.siteId) != null }
        if (!siteStillActive) notFound("Site not found")
        if (existing.commandDigest != digest) {
            settlement.contentConflict("Idempotency-Key reused with a different body")
        }
        val pin = tryPinForReplay(actor.workspaceId, deadlineNanos)
        return if (pin?.ready?.head == before.position) {
            RecordMutationReceipt(
                id = existing.recordId,
                editRevision = existing.originalRevision,
                publishedRevision = null,
                created = false,
                replayed = true,
            )
        } else {
            null
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun lookupCreateReceipt(
        actor: ScopedActor,
        command: RecordCommand.Create,
        binding: ContentStoreBinding,
        deadlineNanos: Long,
    ): co.datapipelines.pages.ContentCreateReceipt? =
        try {
            contentStores.storePools().withConnection(binding.bindingId, StoreRole.WRITER, settlement.remainingMs(deadlineNanos)) { db ->
                val prevAuto = db.autoCommit
                db.autoCommit = false
                try {
                    EditorialSqlDeadlines.applyStatementTimeout(db, settlement.remainingMs(deadlineNanos))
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
            if (EditorialSqlDeadlines.isPgTimeout(failure)) settlement.unavailable()
            throw failure
        }

    private fun tryPinForReplay(
        workspaceId: UUID,
        deadlineNanos: Long,
    ): co.datapipelines.pages.WorkspaceReadPin? =
        try {
            reads.pinAt(workspaceId, deadlineNanos)
        } catch (_: WitnessHeadChangedException) {
            null
        } catch (e: DatapipelinesException) {
            if (e.code == PagesErrorCodes.PAGE_UNAVAILABLE) null else throw e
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
        settlement
            .checkPreSettledAfterDeadline(reservation, binding, deadlineNanos, originalDeadlineMs, command) {
                requireDisclosureAuthority(authorize, deadlineNanos, originalDeadlineMs)
            }?.let { return it }
        var outcome: RecordService.ExecutionOutcome? = null
        var admittedActor: ScopedActor? = null
        val contentReceipt =
            try {
                val currentActor = authorize()
                admittedActor = currentActor
                val freshPrep = reloadAuthoritativePrepUnderReservation(currentActor, command, binding, deadlineNanos)
                val shapeLoader = shapeLookup(freshPrep.workspaceShapes)
                settlement.withContentTx(binding.bindingId, deadlineNanos) { db ->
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
                settlement.settleCancellation(reservation, binding, deadlineNanos, hooks)
                val actor = checkNotNull(admittedActor)
                return resolveConcurrentReplay(replay.outcome, authorize, actor.workspaceId, actor.siteId, deadlineNanos, hooks)
            } catch (busy: ContentStoreBusyException) {
                throw busy
            } catch (refusal: DatapipelinesException) {
                return handleWriteRefusal(refusal, reservation, binding, deadlineNanos, originalDeadlineMs, hooks, authorize, command)
            }
        hooks.afterContentCommit(reservation)
        if (contentReceipt.outcome == OperationOutcome.CANCELLED) {
            settlement.finishMetadataAndWitness(reservation, contentReceipt.outcome, deadlineNanos, hooks, isCancel = true)
            requireDisclosureAuthority(authorize, deadlineNanos, originalDeadlineMs)
            settlement.contentConflict("Record write reservation was cancelled")
        }
        settlement.finishMetadataAndWitness(reservation, contentReceipt.outcome, deadlineNanos, hooks, isCancel = false)
        val applied = outcome as? RecordService.ExecutionOutcome.Applied
        val receipt = applied?.receipt ?: settlement.readBackAppliedReceipt(binding, contentReceipt, command, deadlineNanos)
        requireDisclosureAuthority(authorize, deadlineNanos, originalDeadlineMs)
        return receipt
    }

    @Suppress("LongParameterList")
    private fun handleWriteRefusal(
        refusal: DatapipelinesException,
        reservation: WorkspaceReservation,
        binding: ContentStoreBinding,
        deadlineNanos: Long,
        originalDeadlineMs: Long,
        hooks: EditorialHooks,
        authorize: () -> ScopedActor,
        command: RecordCommand,
    ): RecordMutationReceipt {
        if (refusal.code == PagesErrorCodes.PAGE_UNAVAILABLE) {
            settlement
                .checkPreSettledAfterDeadline(reservation, binding, deadlineNanos, originalDeadlineMs, command) {
                    requireDisclosureAuthority(authorize, deadlineNanos, originalDeadlineMs)
                }?.let { return it }
            throw refusal
        }
        settlement.settleCancellation(reservation, binding, deadlineNanos, hooks)
        requireDisclosureAuthority(authorize, deadlineNanos, originalDeadlineMs)
        throw refusal
    }

    private fun requireDisclosureAuthority(
        authorize: () -> ScopedActor,
        deadline: Long,
        budgetMs: Long,
    ) {
        val actor = authorize()
        val probe = if (deadline <= System.nanoTime()) settlement.deadlineNanos(minOf(DISCLOSURE_PROBE_MS, budgetMs)) else deadline
        settlement.localBounded(probe) { db -> meta.readSite(db, actor.workspaceId, actor.siteId) ?: notFound("Site not found") }
    }

    private fun resolveConcurrentReplay(
        replay: RecordService.ExecutionOutcome.ConcurrentCreateReplay,
        authorize: () -> ScopedActor,
        workspaceId: UUID,
        siteId: UUID,
        deadlineNanos: Long,
        hooks: EditorialHooks,
    ): RecordMutationReceipt {
        hooks.beforeReplayDisclosure()
        authorize()
        val siteStillActive = settlement.localBounded(deadlineNanos) { db -> meta.readSite(db, workspaceId, siteId) != null }
        if (!siteStillActive) notFound("Site not found")
        if (replay.existing.commandDigest != replay.submittedDigest) {
            settlement.contentConflict("Idempotency-Key reused with a different body")
        }
        reads.pinAt(workspaceId, deadlineNanos)
        return RecordMutationReceipt(
            id = replay.existing.recordId,
            editRevision = replay.existing.originalRevision,
            publishedRevision = null,
            created = false,
            replayed = true,
        )
    }

    private fun notFound(message: String): Nothing = throw DatapipelinesException(PagesErrorCodes.CONTENT_NOT_FOUND, message)

    companion object {
        private const val DISCLOSURE_PROBE_MS = 250L
        private const val DEFAULT_DEADLINE_MS = 3_000L
        private const val DEFAULT_SITEMAP_MAX_URLS = 1_000
        private const val DEFAULT_SITEMAP_MAX_BYTES = 262_144L
    }
}

private fun requiredCapability(command: RecordCommand): EditorialCapability =
    when (command) {
        is RecordCommand.Create, is RecordCommand.Replace -> EditorialCapability.EDIT
        is RecordCommand.Publish, is RecordCommand.Withdraw, is RecordCommand.Archive -> EditorialCapability.PUBLISH
    }

private fun outside() {
    check(!TransactionSynchronizationManager.isActualTransactionActive())
    check(!TransactionSynchronizationManager.isSynchronizationActive())
}

private fun shapeLookup(shapes: Map<Pair<UUID, Int>, EditorialShape>): (UUID, Int) -> EditorialShape =
    { sId, sVer ->
        shapes[sId to sVer] ?: throw DatapipelinesException(PagesErrorCodes.SHAPE_NOT_FOUND, "Shape $sId@$sVer not found")
    }

private class ConcurrentReplaySignal(
    val outcome: RecordService.ExecutionOutcome.ConcurrentCreateReplay,
) : RuntimeException()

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

private fun preValidateBeforeReserve(
    command: RecordCommand,
    prep: MutationPrep,
    binding: ContentStoreBinding,
    presentation: PagesPresentation,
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

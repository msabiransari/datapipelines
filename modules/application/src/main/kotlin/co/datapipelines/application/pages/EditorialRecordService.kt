package co.datapipelines.application.pages

import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.pages.ContentStoreBinding
import co.datapipelines.pages.ContentStoreJournal
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.EditorialCapability
import co.datapipelines.pages.EditorialLimits
import co.datapipelines.pages.EditorialShape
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
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Deterministic test hooks for B 519/531/534/555 lock interleavings and pending-wait proofs. */
data class EditorialHooks(
    val onPendingWait: () -> Unit = {},
    val afterReservationBeforeContentLock: (WorkspaceReservation) -> Unit = {},
    val afterContentLockBeforeCommit: (WorkspaceReservation) -> Unit = {},
    val afterContentCommit: (WorkspaceReservation) -> Unit = {},
    val afterMetadataCommit: (WorkspaceReservation) -> Unit = {},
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
 * across witness or content-store calls and never using `@Transactional` for content operations.
 */
@Suppress("LongParameterList")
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
) {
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

    /** Authorized working-preview reader on the writer pool projecting only public fields (A3). */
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
        enforceCommandRawBytes(command)
        val deadlineNanos = deadlineNanos(deadlineMs)
        val initialActor = authorize()
        val scope = ContinuityScope(continuity.installation, initialActor.workspaceId)
        while (true) {
            val actor = authorize()
            val before = reads.waitForReadyPrefix(scope, deadlineNanos, hooks)
            val binding = reads.resolveSiteBinding(actor.workspaceId, actor.siteId, before)
            if (command is RecordCommand.Create) {
                val replayed = checkSettledCreateReplay(actor, command, binding, before, authorize, deadlineNanos)
                if (replayed != null) return replayed
            }
            val prep = prepareNewMutation(actor, command, binding)
            val reservation = tryReserveContentWrite(before, operationId, deadlineNanos, hooks) ?: continue
            return runReservedContentWrite(reservation, actor, command, binding, prep, authorize, deadlineNanos, hooks)
        }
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
        val prep =
            local { db ->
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
        preValidateBeforeReserve(command, prep, binding)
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

    @Suppress("LongParameterList")
    private fun checkSettledCreateReplay(
        actor: ScopedActor,
        command: RecordCommand.Create,
        binding: ContentStoreBinding,
        before: WorkspacePrefix,
        authorize: () -> ScopedActor,
        deadlineNanos: Long,
    ): RecordMutationReceipt? {
        val existing =
            contentStores.storePools().withConnection(binding.bindingId, StoreRole.WRITER, remainingMs(deadlineNanos)) { db ->
                ContentStoreJournal(db, binding.schemaName).findCreateReceipt(
                    binding.bindingId,
                    actor.siteId,
                    actor.recordType,
                    actor.stableActor,
                    actor.channelActorRevision,
                    command.idempotencyKey,
                )
            } ?: return null
        val submittedShape =
            local { db -> meta.loadShape(db, actor.workspaceId, command.shapeVersion.shapeId, command.shapeVersion.shapeVersion) }
        val validatedValues = EditorialValidation.validateEditorSubmission(command.slug, command.values, submittedShape, presentation)
        val digest = EditorialValidation.canonicalCreateDigest(command.slug, submittedShape, validatedValues)
        if (existing.commandDigest != digest) {
            throw DatapipelinesException(PagesErrorCodes.CONTENT_CONFLICT, "Idempotency-Key reused with a different body")
        }
        authorize()
        val pin =
            try {
                continuity.pin(actor.workspaceId)
            } catch (_: WitnessHeadChangedException) {
                return null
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
        actor: ScopedActor,
        command: RecordCommand,
        binding: ContentStoreBinding,
        prep: MutationPrep,
        authorize: () -> ScopedActor,
        deadlineNanos: Long,
        hooks: EditorialHooks,
    ): RecordMutationReceipt {
        hooks.afterReservationBeforeContentLock(reservation)
        val preSettled = checkPreSettledAfterDeadline(reservation, binding, deadlineNanos)
        if (preSettled != null) return preSettled
        val shapeLoader = shapeLookup(prep.workspaceShapes)
        var outcome: RecordService.ExecutionOutcome? = null
        val contentReceipt =
            try {
                withContentTx(binding.bindingId, remainingMs(deadlineNanos)) { db ->
                    val journal = ContentStoreJournal(db, binding.schemaName)
                    journal.write(reservation, auditActor = actor.stableActor) { lockedDb ->
                        hooks.afterContentLockBeforeCommit(reservation)
                        val ctx =
                            RecordService.WriteContext(
                                db = lockedDb,
                                schema = binding.schemaName,
                                bindingId = binding.bindingId,
                                activeShape = prep.activeShape,
                                shapeLoader = shapeLoader,
                                exposedReaders = prep.exposedReaders,
                                presentation = presentation,
                            )
                        val exec = recordService.execute(actor, command, ctx)
                        outcome = exec
                        when (exec) {
                            is RecordService.ExecutionOutcome.Applied -> exec.receipt.id to exec.receipt.editRevision
                            is RecordService.ExecutionOutcome.ConcurrentCreateReplay -> throw ConcurrentReplaySignal(exec)
                        }
                    }
                }
            } catch (replay: ConcurrentReplaySignal) {
                settleCancellation(reservation, binding)
                return resolveConcurrentReplay(replay.outcome, authorize, actor.workspaceId)
            } catch (refusal: DatapipelinesException) {
                settleCancellation(reservation, binding)
                throw refusal
            }
        hooks.afterContentCommit(reservation)
        if (contentReceipt.outcome == OperationOutcome.CANCELLED) {
            finishMetadataAndWitness(reservation, contentReceipt.outcome, hooks)
            contentConflict("Record write reservation was cancelled")
        }
        finishMetadataAndWitness(reservation, contentReceipt.outcome, hooks)
        val applied = outcome as? RecordService.ExecutionOutcome.Applied
        return applied?.receipt
            ?: RecordMutationReceipt(
                id = checkNotNull(contentReceipt.recordId),
                editRevision = checkNotNull(contentReceipt.resultRevision),
                publishedRevision = null,
            )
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
    ): RecordMutationReceipt {
        if (replay.existing.commandDigest != replay.submittedDigest) {
            throw DatapipelinesException(PagesErrorCodes.CONTENT_CONFLICT, "Idempotency-Key reused with a different body")
        }
        authorize()
        continuity.pin(workspaceId)
        return RecordMutationReceipt(
            id = replay.existing.recordId,
            editRevision = replay.existing.originalRevision,
            publishedRevision = null,
            created = false,
            replayed = true,
        )
    }

    private fun checkPreSettledAfterDeadline(
        reservation: WorkspaceReservation,
        binding: ContentStoreBinding,
        deadlineNanos: Long,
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
        val recorded =
            contentStores.storePools().withConnection(binding.bindingId, StoreRole.WRITER, defaultDeadlineMs) { db ->
                ContentStoreJournal(db, binding.schemaName).readOperation(reservation.operationId)
            } ?: unavailable()
        if (recorded.outcome == OperationOutcome.CANCELLED) {
            contentConflict("Record write reservation was cancelled")
        }
        return RecordMutationReceipt(
            id = checkNotNull(recorded.recordId),
            editRevision = checkNotNull(recorded.resultRevision),
            publishedRevision = null,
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
    ) {
        val scope = reservation.target.metadata.scope
        val control = observeStable(scope)
        if (control.state != WorkspacePrefix.State.PENDING || control.pending != reservation) return
        val contentReceipt =
            withContentTx(binding.bindingId, defaultDeadlineMs) { db ->
                ContentStoreJournal(db, binding.schemaName).recover(reservation)
            }
        finishMetadataAndWitness(reservation, contentReceipt.outcome, EditorialHooks.NONE)
    }

    private fun finishMetadataAndWitness(
        reservation: WorkspaceReservation,
        outcome: OperationOutcome,
        hooks: EditorialHooks,
    ) {
        val scope = reservation.target.metadata.scope
        val control = observeStable(scope)
        if (control.state != WorkspacePrefix.State.PENDING || control.pending != reservation) return
        val metaReceipt =
            local { db ->
                if (outcome == OperationOutcome.CANCELLED) {
                    WorkspaceJournal(db).recover(reservation, control.deployment.fence)
                } else {
                    WorkspaceJournal(db).write(reservation, control.deployment.fence) { null }
                }
            }
        hooks.afterMetadataCommit(reservation)
        val settledContent =
            if (metaReceipt.outcome == OperationOutcome.CANCELLED) {
                checkNotNull(reservation.predecessor.markers.content)
                    .copy(committedSequence = reservation.target.metadata.committedSequence)
            } else {
                checkNotNull(reservation.target.content)
            }
        settleIfPending(reservation, metaReceipt, settledContent)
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

    private fun enforceCommandRawBytes(command: RecordCommand) {
        val raw =
            when (command) {
                is RecordCommand.Create -> command.rawBodyBytes
                is RecordCommand.Replace -> command.rawBodyBytes
                else -> null
            } ?: return
        if (raw.size.toLong() > maxRequestBytes) {
            throw DatapipelinesException(
                PagesErrorCodes.PAGE_LIMIT_EXCEEDED,
                "Editorial body exceeds max-request-bytes ($maxRequestBytes)",
                mapOf("setting" to "max-request-bytes", "limit" to maxRequestBytes),
            )
        }
        EditorialValidation.decodeStrictJsonObject(raw, maxRequestBytes)
    }

    private fun requiredCapability(command: RecordCommand): EditorialCapability =
        when (command) {
            is RecordCommand.Create, is RecordCommand.Replace -> EditorialCapability.EDIT
            is RecordCommand.Publish, is RecordCommand.Withdraw, is RecordCommand.Archive -> EditorialCapability.PUBLISH
        }

    private fun <T> withContentTx(
        bindingId: UUID,
        deadlineMs: Long,
        work: (Connection) -> T,
    ): T =
        contentStores.storePools().withConnection(bindingId, StoreRole.WRITER, deadlineMs) { db ->
            db.autoCommit = false
            var committed = false
            try {
                val result = work(db)
                db.commit()
                committed = true
                result
            } finally {
                if (!committed) runCatching { db.rollback() }
                db.autoCommit = true
            }
        }

    private fun deadlineNanos(deadlineMs: Long): Long = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(deadlineMs.coerceAtLeast(1L))

    private fun remainingMs(deadlineNanos: Long): Long {
        val left = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
        if (left <= 0L) unavailable()
        return left
    }

    private fun unavailable(): Nothing = throw DatapipelinesException(PagesErrorCodes.PAGE_UNAVAILABLE, "Workspace admission unavailable")

    private fun <T : Any> local(work: (Connection) -> T): T =
        checkNotNull(transaction.execute { checkNotNull(jdbc.execute(ConnectionCallback(work))) })

    private fun outside() {
        check(!TransactionSynchronizationManager.isActualTransactionActive())
        check(!TransactionSynchronizationManager.isSynchronizationActive())
    }

    companion object {
        private const val DEFAULT_DEADLINE_MS = 3_000L
        private const val POLL_MS = 10L
        private const val WITNESS_RETRY_ATTEMPTS = 5
        private const val DEFAULT_SITEMAP_MAX_URLS = 1_000
        private const val DEFAULT_SITEMAP_MAX_BYTES = 262_144L
    }
}

package co.datapipelines.application.pages

import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.pages.ContentOperationReceipt
import co.datapipelines.pages.ContentStoreJournal
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignStatus
import co.datapipelines.pages.EditorialRecordRepository
import co.datapipelines.pages.EditorialShape
import co.datapipelines.pages.EditorialSqlDeadlines
import co.datapipelines.pages.EditorialValidation
import co.datapipelines.pages.ExposedReaderRequirement
import co.datapipelines.pages.LiveRecordRevision
import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentation
import co.datapipelines.pages.ParticipantMarkers
import co.datapipelines.pages.PostgresDesignRepository
import co.datapipelines.pages.RecordShapePin
import co.datapipelines.pages.SiteNames
import co.datapipelines.pages.StoreRole
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.WorkspaceJournal
import co.datapipelines.pages.WorkspaceReservation
import co.datapipelines.pages.cancelledMarker
import co.datapipelines.pages.witness.WitnessHeadChangedException
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.typesystem.DatapipelinesException
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import org.springframework.transaction.support.TransactionOperations
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Deterministic test hooks for B 519 two-order mapping/record and sweep interleavings.
 * Production uses [NONE].
 */
data class EditorMappingHooks(
    val onPendingWait: () -> Unit = {},
    val afterContentInspection: (WorkspaceReservation) -> Unit = {},
    val beforeMetadataLock: (WorkspaceReservation) -> Unit = {},
    val afterMetadataCommit: (WorkspaceReservation) -> Unit = {},
    val afterContentCommit: (WorkspaceReservation) -> Unit = {},
    val afterWitnessReady: (WorkspaceReservation) -> Unit = {},
) {
    companion object {
        val NONE = EditorMappingHooks()
    }
}

/** Human approval for one released shape and one site mapping. */
data class PublicWideningApproval(
    val workspaceId: UUID,
    val siteId: UUID,
    val recordType: String,
    val shapePin: RecordShapePin,
    val addedPublicFields: Set<String>,
) {
    fun matches(
        workspace: UUID,
        site: UUID,
        type: String,
        pin: RecordShapePin?,
    ): Boolean = workspaceId == workspace && siteId == site && recordType == type && shapePin == pin
}

/**
 * Keyed `site_editor_shapes` writer (B 255, 265, 378, 519; P5 P-3 & A3).
 *
 * Serializes with record writes through the exclusive [WorkspaceContinuity] reservation, requires an interactive
 * human actor, verifies field types/nullability/meaning and explicit approval of any added public fields against
 * both the previous mapping and live revisions plus exposed readers, releases all metadata connections before
 * witness or content calls, and enforces remaining monotonic lock/statement deadlines.
 */
@Suppress("LongParameterList", "TooManyFunctions")
class EditorShapeMappingService(
    private val continuity: WorkspaceContinuity,
    private val authority: WorkspaceAuthority,
    private val transaction: TransactionOperations,
    private val jdbc: JdbcOperations,
    private val contentStores: SiteContentStoreService?,
    private val presentation: PagesPresentation,
    private val sessionAuthority: EditorialSessionAuthority,
    private val defaultDeadlineMs: Long = DEFAULT_DEADLINE_MS,
    override val protocolVersion: Int = 1,
) : PagesWriterAdapter {
    override val adapterId: String = PagesWriterInventory.EDITOR_SHAPE_MAPPING

    private val metadataRepo = EditorialMetadataQueries(jdbc, presentation)

    /**
     * Sets or removes (`shapePin == null`) the keyed editor shape mapping for `(siteId, recordType)`.
     * Requires an interactive human actor and exact [approval] naming any newly added
     * public fields relative to the prior mapping/live revisions. Returns the committed `sites.revision`.
     */
    @Suppress("LongParameterList")
    fun setMapping(
        workspaceId: UUID,
        siteId: UUID,
        recordType: String,
        expectedSiteRevision: Long,
        shapePin: RecordShapePin?,
        deadlineMs: Long = defaultDeadlineMs,
        hooks: EditorMappingHooks = EditorMappingHooks.NONE,
        operationId: UUID = UUID.randomUUID(),
        principal: AuthenticatedPrincipal?,
        approval: PublicWideningApproval? = null,
    ): Long {
        outside()
        val actor = authorizeSiteManageInTx(principal, workspaceId)
        val approved = approval?.copy(addedPublicFields = approval.addedPublicFields.toSet())
        if (approved != null && !approved.matches(workspaceId, siteId, recordType, shapePin)) {
            mappingConflict("Public widening approval does not match the requested mapping")
        }
        if (!SiteNames.valid(recordType)) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Invalid record type '$recordType'")
        }
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(deadlineMs.coerceAtLeast(1L))
        val request =
            MappingRequest(
                workspaceId,
                siteId,
                recordType,
                expectedSiteRevision,
                shapePin,
                actor,
                approved?.addedPublicFields.orEmpty(),
                deadlineMs,
                deadlineNanos,
                hooks,
                operationId,
            )
        return executeWithRepin(request)
    }

    private data class MappingRequest(
        val workspaceId: UUID,
        val siteId: UUID,
        val recordType: String,
        val expectedSiteRevision: Long,
        val shapePin: RecordShapePin?,
        val principal: AuthenticatedPrincipal,
        val approvedAddedPublicFields: Set<String>,
        val originalDeadlineMs: Long,
        val deadlineNanos: Long,
        val hooks: EditorMappingHooks,
        val operationId: UUID,
    )

    private fun authorizeSiteManageInTx(
        principal: AuthenticatedPrincipal?,
        workspaceId: UUID,
    ): AuthenticatedPrincipal =
        checkNotNull(
            transaction.execute {
                sessionAuthority.authorizeSiteManage(principal, workspaceId, insideTransaction = true)
            },
        )

    private fun executeWithRepin(req: MappingRequest): Long {
        val scope = ContinuityScope(continuity.installation, req.workspaceId)
        while (true) {
            val before = waitForReady(scope, req.deadlineNanos, req.hooks)
            authorizeSiteManageInTx(req.principal, req.workspaceId)
            val plan = planMapping(req)
            if (plan.noOp) return req.expectedSiteRevision
            val reservation = tryReserve(before, req.operationId, req.deadlineNanos, req.hooks) ?: continue
            return applyUnderReservation(reservation, req)
        }
    }

    private data class MappingPlan(
        val previousShape: EditorialShape?,
        val proposed: EditorialShape?,
        val exposedReaders: List<ExposedReaderRequirement>,
        val noOp: Boolean,
    )

    private fun planMapping(
        req: MappingRequest,
        deadlineNanos: Long? = null,
    ): MappingPlan {
        val work: (Connection) -> MappingPlan = { db ->
            val currentRev = metadataRepo.readSiteRevision(db, req.workspaceId, req.siteId)
            if (currentRev != req.expectedSiteRevision) {
                throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Stale site revision")
            }
            val currentPin = metadataRepo.readEditorShapePin(db, req.workspaceId, req.siteId, req.recordType)
            val isNoOp =
                (req.shapePin == null && currentPin == null) ||
                    (req.shapePin != null && currentPin == (req.shapePin.shapeId to req.shapePin.shapeVersion))
            if (isNoOp) {
                MappingPlan(null, null, emptyList(), noOp = true)
            } else {
                val previous = currentPin?.let { (id, ver) -> metadataRepo.loadShape(db, req.workspaceId, id, ver) }
                val proposed = req.shapePin?.let { loadReleasedShape(db, req.workspaceId, it) }
                val readers = metadataRepo.loadExposedReaders(db, req.workspaceId, req.siteId, req.recordType)
                MappingPlan(previous, proposed, readers, noOp = false)
            }
        }
        return if (deadlineNanos == null) local(work) else localBounded(deadlineNanos, work)
    }

    private fun applyUnderReservation(
        reservation: WorkspaceReservation,
        req: MappingRequest,
    ): Long {
        val scope = reservation.target.metadata.scope
        val authoritativePlan =
            try {
                authorizeSiteManageInTx(req.principal, req.workspaceId)
                val freshPlan = planMapping(req, req.deadlineNanos)
                if (freshPlan.noOp) {
                    cancelMappingReservation(reservation, req.deadlineNanos, req.hooks)
                    return req.expectedSiteRevision
                }
                verifyMappingCompatibleUnderReservation(reservation, req, freshPlan)
                freshPlan
            } catch (refusal: DatapipelinesException) {
                if (refusal.code != PagesErrorCodes.PAGE_UNAVAILABLE) {
                    cancelMappingReservation(reservation, req.deadlineNanos, req.hooks)
                }
                throw refusal
            }
        req.hooks.afterContentInspection(reservation)
        req.hooks.beforeMetadataLock(reservation)
        val preSettled = checkPreSettledAfterDeadline(reservation, req)
        if (preSettled != null) return preSettled
        val control = observeStable(scope)
        val metaReceipt =
            try {
                commitMetadataMapping(reservation, control, req, authoritativePlan)
            } catch (refusal: DatapipelinesException) {
                if (refusal.code != PagesErrorCodes.PAGE_UNAVAILABLE) {
                    cancelMappingReservation(reservation, req.deadlineNanos, req.hooks)
                }
                throw refusal
            }
        if (metaReceipt.outcome == OperationOutcome.CANCELLED) {
            settlePeerAndWitness(reservation, metaReceipt, req.deadlineNanos, req.hooks)
            mappingConflict("Editor shape mapping reservation was cancelled")
        }
        req.hooks.afterMetadataCommit(reservation)
        settlePeerAndWitness(reservation, metaReceipt, req.deadlineNanos, req.hooks)
        return checkNotNull(metaReceipt.resultingSiteRevision)
    }

    @Suppress("TooGenericExceptionCaught")
    private fun verifyMappingCompatibleUnderReservation(
        reservation: WorkspaceReservation,
        req: MappingRequest,
        plan: MappingPlan,
    ) {
        val liveRevisions = readLiveRevisionsForReservation(reservation, req)
        if (plan.proposed == null) {
            if (liveRevisions.isNotEmpty() || plan.exposedReaders.isNotEmpty()) {
                mappingConflict("Cannot remove editor mapping while live records or dependent readers exist")
            }
            return
        }
        val shapesByPin = loadShapesForRevisions(req.workspaceId, liveRevisions)
        val pairs = liveRevisions.map { rev -> rev to shapesByPin.getValue(rev.shapeId to rev.shapeVersion) }
        val ok =
            EditorialValidation.isMappingSwitchCompatible(
                previousShape = plan.previousShape,
                proposed = plan.proposed,
                liveRevisions = pairs,
                exposedReaders = plan.exposedReaders,
                presentation = presentation,
                approvedAddedPublicFields = req.approvedAddedPublicFields,
            )
        if (!ok) mappingConflict("Proposed editor shape is incompatible or widens public fields without explicit approval")
    }

    @Suppress("TooGenericExceptionCaught")
    private fun readLiveRevisionsForReservation(
        reservation: WorkspaceReservation,
        req: MappingRequest,
    ): List<LiveRecordRevision> {
        val contentStore =
            reservation.predecessor.markers.content
                ?.store ?: return emptyList()
        val stores = contentStores ?: unavailable()
        val binding = stores.activeBinding(req.workspaceId)?.takeIf { it.bindingId == contentStore.bindingId } ?: unavailable()
        val leftMs = remainingMs(req.deadlineNanos)
        return try {
            stores.storePools().withConnection(binding.bindingId, StoreRole.WRITER, leftMs) { db ->
                val prevAuto = db.autoCommit
                db.autoCommit = false
                try {
                    EditorialSqlDeadlines.applyStatementTimeout(db, remainingMs(req.deadlineNanos))
                    val rows = EditorialRecordRepository(db, binding.schemaName).listLiveRevisionsForType(req.siteId, req.recordType)
                    db.rollback()
                    rows
                } finally {
                    runCatching { db.rollback() }
                    runCatching { db.autoCommit = prevAuto }
                }
            }
        } catch (failure: Exception) {
            if (EditorialSqlDeadlines.isPgTimeout(failure)) unavailable()
            throw failure
        }
    }

    private fun loadShapesForRevisions(
        workspaceId: UUID,
        revisions: List<LiveRecordRevision>,
    ): Map<Pair<UUID, Int>, EditorialShape> {
        val unique = revisions.map { it.shapeId to it.shapeVersion }.distinct()
        if (unique.isEmpty()) return emptyMap()
        return local { db -> unique.associateWith { (id, ver) -> metadataRepo.loadShape(db, workspaceId, id, ver) } }
    }

    private fun commitMetadataMapping(
        reservation: WorkspaceReservation,
        control: WorkspacePrefix,
        req: MappingRequest,
        plan: MappingPlan,
    ) = localBounded(req.deadlineNanos) { db ->
        val currentRev = metadataRepo.lockSiteRevision(db, req.workspaceId, req.siteId)
        if (currentRev != req.expectedSiteRevision) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Stale site revision")
        }
        sessionAuthority.authorizeSiteManage(req.principal, req.workspaceId, insideTransaction = true)
        plan.proposed?.pin?.let { pin ->
            if (loadReleasedShape(db, req.workspaceId, pin).pin != pin) mappingConflict("Released shape changed")
        }
        val lockedPin = metadataRepo.readEditorShapePin(db, req.workspaceId, req.siteId, req.recordType)
        val expectedPin = plan.previousShape?.pin?.let { it.shapeId to it.shapeVersion }
        if (lockedPin != expectedPin) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Editor shape mapping changed under reservation")
        }
        val lockedReaders = metadataRepo.loadExposedReaders(db, req.workspaceId, req.siteId, req.recordType)
        if (lockedReaders != plan.exposedReaders) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Exposed readers changed under reservation")
        }
        WorkspaceJournal(db).write(reservation, control.deployment.fence) {
            writeEditorShapeRow(db, req.workspaceId, req.siteId, req.recordType, plan.proposed?.pin)
            val nextRev = req.expectedSiteRevision + 1L
            db.prepareStatement("UPDATE sites SET revision = ? WHERE workspace_id = ? AND id = ?").use { st ->
                var i = 1
                st.setLong(i++, nextRev)
                st.setObject(i++, req.workspaceId)
                st.setObject(i, req.siteId)
                check(st.executeUpdate() == 1)
            }
            nextRev
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun checkPreSettledAfterDeadline(
        reservation: WorkspaceReservation,
        req: MappingRequest,
    ): Long? {
        if (TimeUnit.NANOSECONDS.toMillis(req.deadlineNanos - System.nanoTime()) > 0L) return null
        val scope = reservation.target.metadata.scope
        val observed = observeStable(scope)
        if (observed.state == WorkspacePrefix.State.HELD) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_RECOVERY_HOLD, "Workspace admission held")
        }
        if (observed.state == WorkspacePrefix.State.PENDING && observed.pending == reservation) {
            unavailable()
        }
        val witnessed = observed.settledOutcome(reservation) ?: unavailable()
        val probeBudgetMs = minOf(POST_DEADLINE_PROBE_MS, req.originalDeadlineMs.coerceAtLeast(1L))
        val probeDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(probeBudgetMs)
        val metaReceipt =
            try {
                localBounded(probeDeadline) { db ->
                    listOfNotNull(WorkspaceJournal(db).readback(scope, reservation.operationId))
                }.singleOrNull()
            } catch (_: Exception) {
                null
            } ?: unavailable()
        val contentOutcome = probePeerContentOutcome(reservation, req.workspaceId, probeDeadline)
        return evaluateMappingPostDeadline(reservation, witnessed, metaReceipt, contentOutcome)
    }

    @Suppress("TooGenericExceptionCaught")
    private fun probePeerContentOutcome(
        reservation: WorkspaceReservation,
        workspaceId: UUID,
        probeDeadline: Long,
    ): ContentOperationReceipt? {
        val priorStore =
            reservation.predecessor.markers.content
                ?.store ?: return null
        val stores = contentStores ?: unavailable()
        val binding = stores.activeBindingAt(workspaceId, probeDeadline)?.takeIf { it.bindingId == priorStore.bindingId } ?: unavailable()
        return try {
            stores.storePools().withConnection(binding.bindingId, StoreRole.WRITER, remainingMs(probeDeadline)) { db ->
                val prevAuto = db.autoCommit
                db.autoCommit = false
                try {
                    EditorialSqlDeadlines.applyStatementTimeout(db, remainingMs(probeDeadline))
                    val op = ContentStoreJournal(db, binding.schemaName).readOperation(reservation.operationId)
                    db.rollback()
                    op?.takeIf { it.reservedSequence == reservation.target.metadata.committedSequence }
                } finally {
                    runCatching { db.rollback() }
                    runCatching { db.autoCommit = prevAuto }
                }
            } ?: unavailable()
        } catch (_: Exception) {
            unavailable()
        }
    }

    private fun verifyPeerProof(
        reservation: WorkspaceReservation,
        witnessed: OperationOutcome,
        contentOutcome: ContentOperationReceipt?,
    ) {
        val seq = reservation.target.metadata.committedSequence
        val previous = reservation.predecessor.markers.content
        val epoch = if (witnessed == OperationOutcome.CANCELLED) previous?.epoch else reservation.target.content?.epoch
        if (previous != null) {
            val peer = contentOutcome ?: unavailable()
            val hasEffect = peer.recordId != null || peer.resultRevision != null || peer.refusalCode != null
            if (peer.operationId != reservation.operationId || peer.reservedSequence != seq) unavailable()
            if (
                peer.outcome != witnessed || peer.committedEpoch != epoch ||
                hasEffect
            ) {
                unavailable()
            }
        }
    }

    private fun evaluateMappingPostDeadline(
        reservation: WorkspaceReservation,
        witnessed: OperationOutcome,
        metaReceipt: co.datapipelines.pages.WorkspaceReceipt,
        contentOutcome: ContentOperationReceipt?,
    ): Long {
        verifyPeerProof(reservation, witnessed, contentOutcome)
        if (metaReceipt.operationId != reservation.operationId || metaReceipt.outcome != witnessed) unavailable()
        if (witnessed == OperationOutcome.CANCELLED && metaReceipt.metadata == reservation.cancelledMarker()) {
            mappingConflict("Editor shape mapping reservation was cancelled")
        }
        if (witnessed == OperationOutcome.COMMITTED &&
            metaReceipt.outcome == OperationOutcome.COMMITTED &&
            metaReceipt.metadata == reservation.target.metadata
        ) {
            return metaReceipt.resultingSiteRevision ?: unavailable()
        }
        unavailable()
    }

    private fun writeEditorShapeRow(
        db: Connection,
        workspaceId: UUID,
        siteId: UUID,
        recordType: String,
        pin: RecordShapePin?,
    ) {
        if (pin == null) {
            db.prepareStatement("DELETE FROM site_editor_shapes WHERE workspace_id = ? AND site_id = ? AND editor_type = ?").use { st ->
                var i = 1
                st.setObject(i++, workspaceId)
                st.setObject(i++, siteId)
                st.setString(i, recordType)
                st.executeUpdate()
            }
        } else {
            val sql =
                """
                INSERT INTO site_editor_shapes (workspace_id, site_id, editor_type, shape_id, shape_version)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (site_id, editor_type) DO UPDATE SET
                    shape_id = EXCLUDED.shape_id,
                    shape_version = EXCLUDED.shape_version
                """.trimIndent()
            db.prepareStatement(sql).use { st ->
                var i = 1
                st.setObject(i++, workspaceId)
                st.setObject(i++, siteId)
                st.setString(i++, recordType)
                st.setObject(i++, pin.shapeId)
                st.setInt(i, pin.shapeVersion)
                check(st.executeUpdate() == 1)
            }
        }
    }

    private fun settlePeerAndWitness(
        reservation: WorkspaceReservation,
        metaReceipt: co.datapipelines.pages.WorkspaceReceipt,
        deadlineNanos: Long,
        hooks: EditorMappingHooks,
    ) {
        val settledContent =
            if (metaReceipt.outcome == OperationOutcome.CANCELLED) {
                reservation.predecessor.markers.content
                    ?.copy(committedSequence = reservation.target.metadata.committedSequence)
            } else {
                reservation.target.content
            }
        if (settledContent != null) {
            checkNotNull(contentStores).asPeerSettlement().settlePeer(reservation, metaReceipt.outcome, deadlineNanos)
            hooks.afterContentCommit(reservation)
        }
        settleIfPending(reservation, metaReceipt, settledContent)
        hooks.afterWitnessReady(reservation)
    }

    private fun cancelMappingReservation(
        reservation: WorkspaceReservation,
        deadlineNanos: Long,
        hooks: EditorMappingHooks,
    ) {
        val scope = reservation.target.metadata.scope
        val control = observeStable(scope)
        if (control.state != WorkspacePrefix.State.PENDING || control.pending != reservation) return
        val metaReceipt = localBounded(deadlineNanos) { db -> WorkspaceJournal(db).recover(reservation, control.deployment.fence) }
        hooks.afterMetadataCommit(reservation)
        settlePeerAndWitness(reservation, metaReceipt, deadlineNanos, hooks)
    }

    @Suppress("TooGenericExceptionCaught")
    private fun settleIfPending(
        reservation: WorkspaceReservation,
        metaReceipt: co.datapipelines.pages.WorkspaceReceipt,
        settledContent: co.datapipelines.pages.ContentMarker?,
    ) {
        val scope = reservation.target.metadata.scope
        val current = observeStable(scope)
        if (current.state != WorkspacePrefix.State.PENDING || current.pending != reservation) return
        try {
            authority.settle(current, metaReceipt, ParticipantMarkers(metaReceipt.metadata, settledContent))
        } catch (_: Exception) {
            val after = observeStable(scope)
            if (after.state == WorkspacePrefix.State.PENDING && after.pending == reservation) unavailable()
        }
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

    private fun waitForReady(
        scope: ContinuityScope,
        deadlineNanos: Long,
        hooks: EditorMappingHooks,
    ): WorkspacePrefix {
        while (true) {
            val ready = tryWaitStep(scope, deadlineNanos, hooks)
            if (ready != null) return ready
        }
    }

    private fun tryWaitStep(
        scope: ContinuityScope,
        deadlineNanos: Long,
        hooks: EditorMappingHooks,
    ): WorkspacePrefix? {
        val prefix =
            try {
                continuity.observe(scope)
            } catch (_: WitnessHeadChangedException) {
                sleepOrUnavailable(deadlineNanos)
                return null
            }
        return when (prefix.state) {
            WorkspacePrefix.State.READY -> {
                tryPinReady(scope, prefix, deadlineNanos)
            }

            WorkspacePrefix.State.PENDING -> {
                hooks.onPendingWait()
                sleepOrUnavailable(deadlineNanos)
                null
            }

            WorkspacePrefix.State.HELD, WorkspacePrefix.State.RETIRED -> {
                throw DatapipelinesException(PagesErrorCodes.PAGE_RECOVERY_HOLD, "Workspace admission held")
            }

            WorkspacePrefix.State.UNUSED -> {
                throw DatapipelinesException(PagesErrorCodes.PAGE_NOT_FOUND, "Workspace has no sites")
            }
        }
    }

    private fun tryPinReady(
        scope: ContinuityScope,
        prefix: WorkspacePrefix,
        deadlineNanos: Long,
    ): WorkspacePrefix? =
        try {
            continuity.pin(scope.workspaceId)
            prefix
        } catch (_: WitnessHeadChangedException) {
            sleepOrUnavailable(deadlineNanos)
            null
        }

    private fun sleepOrUnavailable(deadlineNanos: Long) {
        if (System.nanoTime() >= deadlineNanos) unavailable()
        Thread.sleep(POLL_MS)
    }

    @Suppress("TooGenericExceptionCaught")
    private fun tryReserve(
        before: WorkspacePrefix,
        operationId: UUID,
        deadlineNanos: Long,
        hooks: EditorMappingHooks,
    ): WorkspaceReservation? {
        val markers = checkNotNull(before.markers)
        val nextSeq = Math.incrementExact(markers.metadata.committedSequence)
        val nextMeta = markers.metadata.copy(committedSequence = nextSeq, epoch = Math.incrementExact(markers.metadata.epoch))
        val nextContent = markers.content?.copy(committedSequence = nextSeq)
        return try {
            authority.reserve(before, operationId, ParticipantMarkers(nextMeta, nextContent))
        } catch (_: Exception) {
            hooks.onPendingWait()
            if (System.nanoTime() >= deadlineNanos) unavailable()
            Thread.sleep(POLL_MS)
            null
        }
    }

    private fun loadReleasedShape(
        db: Connection,
        workspaceId: UUID,
        pin: RecordShapePin,
    ): EditorialShape {
        val repo = PostgresDesignRepository(db, NoOpAdmission, authoring = true)
        val stored =
            repo.find(DesignAddress(workspaceId, DesignKind.SHAPE, pin.shapeId), pin.shapeVersion)
                ?: throw DatapipelinesException(PagesErrorCodes.SHAPE_NOT_FOUND, "Shape version not found")
        if (stored.status != DesignStatus.RELEASED) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Editor shape mapping requires a released shape")
        }
        return EditorialValidation.decodeShape(
            RecordShapePin(pin.shapeId, stored.version, stored.head.name, stored.digest),
            stored.canonical,
            presentation,
        )
    }

    private fun remainingMs(deadlineNanos: Long): Long {
        val left = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
        if (left <= 0L) unavailable()
        return left
    }

    private fun mappingConflict(message: String): Nothing = throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, message)

    private fun unavailable(): Nothing = throw DatapipelinesException(PagesErrorCodes.PAGE_UNAVAILABLE, "Workspace admission unavailable")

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

    private fun <T : Any> local(work: (Connection) -> T): T =
        checkNotNull(transaction.execute { checkNotNull(jdbc.execute(ConnectionCallback(work))) })

    private fun outside() {
        check(!TransactionSynchronizationManager.isActualTransactionActive())
        check(!TransactionSynchronizationManager.isSynchronizationActive())
    }

    private object NoOpAdmission : co.datapipelines.pages.DesignAdmission {
        override fun save(
            address: DesignAddress,
            candidate: co.datapipelines.pages.CompileResult.Compiled,
        ) {
            // Read-only shape lookup never mutates designs.
        }

        override fun change(
            version: co.datapipelines.pages.DesignVersion,
            operation: co.datapipelines.pages.DesignTransition,
            currentAfter: Int?,
        ) {
            // Read-only shape lookup never mutates designs.
        }
    }

    companion object {
        private const val DEFAULT_DEADLINE_MS = 3_000L
        private const val POST_DEADLINE_PROBE_MS = 250L
        private const val POLL_MS = 10L
        private const val WITNESS_RETRY_ATTEMPTS = 5
    }
}

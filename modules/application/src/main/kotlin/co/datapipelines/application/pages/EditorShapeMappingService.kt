package co.datapipelines.application.pages

import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignStatus
import co.datapipelines.pages.EditorialRecordRepository
import co.datapipelines.pages.EditorialShape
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
) {
    companion object {
        val NONE = EditorMappingHooks()
    }
}

/**
 * Keyed `site_editor_shapes` writer (B 255, 265, 378, 519; P5 P-3 & A3).
 *
 * Serializes with record writes through the exclusive [WorkspaceContinuity] reservation. Releases all metadata
 * connections before witness or content calls, inspects live working/published revisions under the reservation,
 * then commits or rolls back under the metadata marker lock (`site_continuity FOR UPDATE`).
 */
@Suppress("LongParameterList")
class EditorShapeMappingService(
    private val continuity: WorkspaceContinuity,
    private val authority: WorkspaceAuthority,
    private val transaction: TransactionOperations,
    private val jdbc: JdbcOperations,
    private val contentStores: SiteContentStoreService?,
    private val presentation: PagesPresentation,
    private val defaultDeadlineMs: Long = DEFAULT_DEADLINE_MS,
) {
    private val metadataRepo = EditorialMetadataQueries(jdbc, presentation)

    /**
     * Sets or removes (`shapePin == null`) the keyed editor shape mapping for `(siteId, recordType)`.
     * Returns the committed `sites.revision` from the settled metadata receipt.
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
    ): Long {
        outside()
        if (!SiteNames.valid(recordType)) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Invalid record type '$recordType'")
        }
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(deadlineMs.coerceAtLeast(1L))
        return executeWithRepin(workspaceId, siteId, recordType, expectedSiteRevision, shapePin, deadlineNanos, hooks, operationId)
    }

    @Suppress("LongParameterList")
    private fun executeWithRepin(
        workspaceId: UUID,
        siteId: UUID,
        recordType: String,
        expectedSiteRevision: Long,
        shapePin: RecordShapePin?,
        deadlineNanos: Long,
        hooks: EditorMappingHooks,
        operationId: UUID,
    ): Long {
        val scope = ContinuityScope(continuity.installation, workspaceId)
        while (true) {
            val before = waitForReady(scope, deadlineNanos, hooks)
            val plan = planMapping(workspaceId, siteId, recordType, expectedSiteRevision, shapePin)
            if (plan.noOp) return expectedSiteRevision
            val reservation = tryReserve(before, operationId, deadlineNanos, hooks) ?: continue
            return applyUnderReservation(
                reservation,
                workspaceId,
                siteId,
                recordType,
                expectedSiteRevision,
                plan,
                deadlineNanos,
                hooks,
            )
        }
    }

    private data class MappingPlan(
        val proposed: EditorialShape?,
        val exposedReaders: List<ExposedReaderRequirement>,
        val noOp: Boolean,
    )

    private fun planMapping(
        workspaceId: UUID,
        siteId: UUID,
        recordType: String,
        expectedSiteRevision: Long,
        shapePin: RecordShapePin?,
    ): MappingPlan =
        local { db ->
            val currentRev = metadataRepo.readSiteRevision(db, workspaceId, siteId)
            if (currentRev != expectedSiteRevision) {
                throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Stale site revision")
            }
            val currentPin = metadataRepo.readEditorShapePin(db, workspaceId, siteId, recordType)
            if (shapePin == null && currentPin == null) {
                return@local MappingPlan(null, emptyList(), noOp = true)
            }
            val samePin =
                shapePin != null &&
                    currentPin != null &&
                    currentPin == (shapePin.shapeId to shapePin.shapeVersion)
            if (samePin) {
                return@local MappingPlan(null, emptyList(), noOp = true)
            }
            val proposed = shapePin?.let { loadReleasedShape(db, workspaceId, it) }
            val readers = metadataRepo.loadExposedReaders(db, workspaceId, siteId, recordType)
            MappingPlan(proposed, readers, noOp = false)
        }

    @Suppress("LongParameterList")
    private fun applyUnderReservation(
        reservation: WorkspaceReservation,
        workspaceId: UUID,
        siteId: UUID,
        recordType: String,
        expectedSiteRevision: Long,
        plan: MappingPlan,
        deadlineNanos: Long,
        hooks: EditorMappingHooks,
    ): Long {
        val scope = reservation.target.metadata.scope
        val valid =
            try {
                verifyLiveRevisionsCompatible(reservation, workspaceId, siteId, recordType, plan, deadlineNanos)
                true
            } catch (refusal: DatapipelinesException) {
                cancelMappingReservation(reservation)
                throw refusal
            }
        check(valid)
        hooks.afterContentInspection(reservation)
        hooks.beforeMetadataLock(reservation)
        val control = continuity.observe(scope)
        val metaReceipt =
            try {
                commitMetadataMapping(reservation, control, workspaceId, siteId, recordType, expectedSiteRevision, plan)
            } catch (refusal: DatapipelinesException) {
                cancelMappingReservation(reservation)
                throw refusal
            }
        if (metaReceipt.outcome == OperationOutcome.CANCELLED) {
            settlePeerAndWitness(reservation, metaReceipt, hooks)
            mappingConflict("Editor shape mapping reservation was cancelled")
        }
        hooks.afterMetadataCommit(reservation)
        settlePeerAndWitness(reservation, metaReceipt, hooks)
        return checkNotNull(metaReceipt.resultingSiteRevision)
    }

    private fun verifyLiveRevisionsCompatible(
        reservation: WorkspaceReservation,
        workspaceId: UUID,
        siteId: UUID,
        recordType: String,
        plan: MappingPlan,
        deadlineNanos: Long,
    ) {
        val contentStore =
            reservation.predecessor.markers.content
                ?.store ?: return
        val stores = contentStores ?: unavailable()
        val binding = stores.activeBinding(workspaceId)?.takeIf { it.bindingId == contentStore.bindingId } ?: unavailable()
        val remainingMs = remainingMs(deadlineNanos)
        val liveRevisions: List<LiveRecordRevision> =
            stores.storePools().withConnection(binding.bindingId, StoreRole.WRITER, remainingMs) { db ->
                EditorialRecordRepository(db, binding.schemaName).listLiveRevisionsForType(siteId, recordType)
            }
        if (plan.proposed == null) {
            if (liveRevisions.isNotEmpty()) mappingConflict("Cannot remove editor mapping while live records exist")
            return
        }
        val shapesByPin = loadShapesForRevisions(workspaceId, liveRevisions)
        val pairs = liveRevisions.map { rev -> rev to shapesByPin.getValue(rev.shapeId to rev.shapeVersion) }
        val ok = EditorialValidation.isMappingSwitchCompatible(plan.proposed, pairs, plan.exposedReaders, presentation)
        if (!ok) mappingConflict("Proposed editor shape is incompatible with live revisions or exposed readers")
    }

    private fun loadShapesForRevisions(
        workspaceId: UUID,
        revisions: List<LiveRecordRevision>,
    ): Map<Pair<UUID, Int>, EditorialShape> {
        val unique = revisions.map { it.shapeId to it.shapeVersion }.distinct()
        if (unique.isEmpty()) return emptyMap()
        return local { db -> unique.associateWith { (id, ver) -> metadataRepo.loadShape(db, workspaceId, id, ver) } }
    }

    @Suppress("LongParameterList")
    private fun commitMetadataMapping(
        reservation: WorkspaceReservation,
        control: WorkspacePrefix,
        workspaceId: UUID,
        siteId: UUID,
        recordType: String,
        expectedSiteRevision: Long,
        plan: MappingPlan,
    ) = local { db ->
        val currentRev = metadataRepo.lockSiteRevision(db, workspaceId, siteId)
        if (currentRev != expectedSiteRevision) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Stale site revision")
        }
        WorkspaceJournal(db).write(reservation, control.deployment.fence) {
            writeEditorShapeRow(db, workspaceId, siteId, recordType, plan.proposed?.pin)
            val nextRev = expectedSiteRevision + 1L
            db.prepareStatement("UPDATE sites SET revision = ? WHERE workspace_id = ? AND id = ?").use { st ->
                var i = 1
                st.setLong(i++, nextRev)
                st.setObject(i++, workspaceId)
                st.setObject(i, siteId)
                check(st.executeUpdate() == 1)
            }
            nextRev
        }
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
            checkNotNull(contentStores).asPeerSettlement().settlePeer(reservation, metaReceipt.outcome)
            hooks.afterContentCommit(reservation)
        }
        val latestControl = observeStable(reservation.target.metadata.scope)
        if (latestControl.state == WorkspacePrefix.State.PENDING && latestControl.pending == reservation) {
            try {
                authority.settle(latestControl, metaReceipt, ParticipantMarkers(metaReceipt.metadata, settledContent))
            } catch (_: WitnessHeadChangedException) {
                val after = observeStable(reservation.target.metadata.scope)
                if (after.state == WorkspacePrefix.State.PENDING && after.pending == reservation) unavailable()
            }
        }
    }

    private fun cancelMappingReservation(reservation: WorkspaceReservation) {
        val scope = reservation.target.metadata.scope
        val control = observeStable(scope)
        if (control.state != WorkspacePrefix.State.PENDING || control.pending != reservation) return
        val metaReceipt = local { db -> WorkspaceJournal(db).recover(reservation, control.deployment.fence) }
        val settledContent =
            if (metaReceipt.outcome == OperationOutcome.CANCELLED) {
                reservation.predecessor.markers.content
                    ?.copy(committedSequence = reservation.target.metadata.committedSequence)
            } else {
                reservation.target.content
            }
        if (settledContent != null) {
            checkNotNull(contentStores).asPeerSettlement().settlePeer(reservation, metaReceipt.outcome)
        }
        val current = observeStable(scope)
        if (current.state == WorkspacePrefix.State.PENDING && current.pending == reservation) {
            try {
                authority.settle(current, metaReceipt, ParticipantMarkers(metaReceipt.metadata, settledContent))
            } catch (_: WitnessHeadChangedException) {
                val after = observeStable(scope)
                if (after.state == WorkspacePrefix.State.PENDING && after.pending == reservation) unavailable()
            }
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
        private const val POLL_MS = 10L
        private const val WITNESS_RETRY_ATTEMPTS = 5
    }
}

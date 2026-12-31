package co.datapipelines.application.pages

import co.datapipelines.pages.ContentMarker
import co.datapipelines.pages.ContentOperationReceipt
import co.datapipelines.pages.ContentStoreAttachRequest
import co.datapipelines.pages.ContentStoreBinding
import co.datapipelines.pages.ContentStoreCredentials
import co.datapipelines.pages.ContentStoreJournal
import co.datapipelines.pages.ContentStoreUnavailableException
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.EditorialRecordRepository
import co.datapipelines.pages.EditorialSqlDeadlines
import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.ParticipantMarkers
import co.datapipelines.pages.StoreLogin
import co.datapipelines.pages.StoreParticipant
import co.datapipelines.pages.StoreRole
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.WorkspaceJournal
import co.datapipelines.pages.WorkspaceReceipt
import co.datapipelines.pages.WorkspaceReservation
import co.datapipelines.pages.witness.BindingTuple
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.WitnessHeadChangedException
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.typesystem.DatapipelinesException
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import org.springframework.transaction.support.TransactionOperations
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Authorized store-setting and bound-store settlement service (B §4 `store` setting, B 519/531/536, P4 A1, r3 H.2.1).
 *
 * Coordinates first attach, sibling attach, credential rotation, eligible detach (including last-detach retirement),
 * bound session settlement, bound recovery, and startup physical-schema admission probes across metadata, witness,
 * and content store while holding zero metadata locks across witness or content-store calls.
 */
@Suppress("LongParameterList", "LargeClass")
class SiteContentStoreService(
    private val continuity: WorkspaceContinuity,
    private val authority: WorkspaceAuthority,
    private val transaction: TransactionOperations,
    private val jdbc: JdbcOperations,
    private val credentials: ContentStoreCredentials,
    private val pools: PagesContentStorePools,
    private val registryReader: () -> EnrollmentRecord,
    override val protocolVersion: Int = 1,
) : PagesWriterAdapter {
    override val adapterId: String = PagesWriterInventory.SITE_CONTENT_STORE
    private val repo = SiteContentStoreRepository(jdbc)
    private val everAttached =
        java.util.concurrent.ConcurrentHashMap
            .newKeySet<UUID>()

    @Volatile
    private var verifiedFleet: PagesCapabilities? = null

    /** Active (non-retired) content store binding for [workspaceId], or null when unbound. */
    fun activeBinding(workspaceId: UUID): ContentStoreBinding? =
        repo.loadWorkspaceBinding(workspaceId)?.takeIf { it.retiredAt == null }?.also { ensurePoolAttached(it) }

    internal fun activeBindingAt(
        workspaceId: UUID,
        deadlineNanos: Long,
    ): ContentStoreBinding? = bindingAt(workspaceId, deadlineNanos)?.takeIf { it.retiredAt == null }?.also { ensurePoolAttached(it) }

    private fun bindingAt(
        workspaceId: UUID,
        deadlineNanos: Long,
    ): ContentStoreBinding? = localBounded(deadlineNanos) { listOfNotNull(repo.loadWorkspaceBinding(workspaceId)) }.singleOrNull()

    /** Exposes the managed instance pools for P5 editorial readers and writers. */
    fun storePools(): PagesContentStorePools = pools

    /**
     * Lazy marker probe that opens pools on this peer when another peer has attached a new workspace binding,
     * while never re-attaching a binding that was previously attached and disposed locally.
     */
    fun asLazyMarkerProbe(): co.datapipelines.pages.ContentMarkerProbe =
        co.datapipelines.pages.ContentMarkerProbe { scope, bindingId ->
            if (!pools.isAttached(bindingId)) {
                repo
                    .loadWorkspaceBinding(scope.workspaceId)
                    ?.takeIf { it.retiredAt == null && it.bindingId == bindingId }
                    ?.let { ensurePoolAttached(it) }
            }
            pools.asMarkerProbe().readMarker(scope, bindingId)
        }

    /** Peer-marker settlement callback for metadata-owned bound writes (P5 P-10b, bounded lock/statement timeout). */
    fun asPeerSettlement(): BoundPeerSettlement =
        BoundPeerSettlement { reservation, outcome, deadlineNanos ->
            val scope = reservation.target.metadata.scope
            val priorStore =
                reservation.predecessor.markers.content
                    ?.store ?: reservation.target.content?.store
            val bindingId = checkNotNull(priorStore).bindingId
            val effectiveDeadline =
                if (deadlineNanos == Long.MAX_VALUE) {
                    System.nanoTime() +
                        java.util.concurrent.TimeUnit.MILLISECONDS
                            .toNanos(pools.defaultDeadlineMs)
                } else {
                    deadlineNanos
                }
            val binding =
                bindingAt(scope.workspaceId, effectiveDeadline)?.takeIf { it.bindingId == bindingId }
                    ?: throw ContentStoreUnavailableException("Bound content store missing for peer settlement")
            ensurePoolAttached(binding)
            withBoundedContentTx(binding.bindingId, effectiveDeadline) { db ->
                ContentStoreJournal(db, binding.schemaName).settlePeer(reservation, outcome)
            }
        }

    /**
     * Startup admission probe for all retained active (`retired_at IS NULL`) content-store bindings (d2, d5).
     * Runs before opening traffic or pools; refuses unsupported `content_store_state.schema_version` with
     * `page.incompatible` and releases any provisional static reservation on failure.
     */
    fun verifyStartupBindings(fleet: PagesCapabilities) {
        outside()
        verifiedFleet = fleet
        val record = registryReader()
        for (binding in repo.loadActiveBindings()) {
            attachBindingIntoPools(binding, record, fleet)
        }
    }

    private fun ensurePoolAttached(binding: ContentStoreBinding) {
        val fleet = verifiedFleet ?: return
        if (pools.isAttached(binding.bindingId) || binding.bindingId in everAttached) return
        synchronized(everAttached) {
            if (pools.isAttached(binding.bindingId) || binding.bindingId in everAttached) return
            val record = registryReader()
            attachBindingIntoPools(binding, record, fleet)
        }
    }

    private fun attachBindingIntoPools(
        binding: ContentStoreBinding,
        record: EnrollmentRecord,
        fleet: PagesCapabilities,
    ) {
        val tuple = findActiveTuple(record, binding.workspaceId, binding)
        record.selection(tuple)
        val reader =
            credentials.decrypt(
                binding.workspaceId,
                binding.bindingId,
                binding.credentialGeneration,
                StoreRole.READER,
                binding.readerEnvelope,
            )
        val writer =
            credentials.decrypt(
                binding.workspaceId,
                binding.bindingId,
                binding.credentialGeneration,
                StoreRole.WRITER,
                binding.writerEnvelope,
            )
        try {
            pools.attach(tuple, binding.credentialGeneration, fleet, reader, writer)
            everAttached.add(binding.bindingId)
        } finally {
            reader.close()
            writer.close()
        }
    }

    /**
     * Attaches a site to a provisioned content store. First attach verifies pristine `(0, 0)` content markers,
     * establishes workspace content membership, and advances both markers to the reserved sequence. Sibling attach
     * verifies the current content marker and adds `0` pool capacity.
     */
    fun attach(
        request: ContentStoreAttachRequest,
        fleet: PagesCapabilities,
        authorize: () -> Unit = {},
    ): Long {
        outside()
        authorize()
        val record = registryReader()
        val tuple =
            ContentStoreProbe.requireReservedTuple(
                record,
                continuity.installation,
                request.workspaceId,
                request.bindingId,
                request.host,
                request.port,
                request.database,
                request.schema,
            )
        val existing = repo.loadWorkspaceBinding(request.workspaceId)
        val isSibling = existing != null && existing.retiredAt == null
        if (isSibling && existing.bindingId != request.bindingId) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Workspace already bound to a different content store")
        }
        val credGen = if (isSibling) existing.credentialGeneration else 1L
        val reader = credentials.resolve(StoreRole.READER, request.readerSecretRef)
        val writer = credentials.resolve(StoreRole.WRITER, request.writerSecretRef)
        var succeeded = false
        return try {
            val probe = pools.attach(tuple, credGen, fleet, reader, writer)
            everAttached.add(request.bindingId)
            authorize()
            val revision =
                if (isSibling) {
                    attachSibling(request, tuple, existing, probe.marker, authorize)
                } else {
                    attachFirst(request, tuple, probe.schemaVersion, probe.marker, reader, writer, authorize)
                }
            succeeded = true
            revision
        } finally {
            if (!succeeded && !isSibling) pools.dispose(request.bindingId)
            reader.close()
            writer.close()
        }
    }

    /**
     * Rotates both reader and writer credential envelopes under expected site revision on the same role identities:
     * drains old physical connections first, probes new credentials, updates encrypted envelopes, and reopens pools.
     */
    @Suppress("LongParameterList")
    fun rotate(
        workspaceId: UUID,
        siteId: UUID,
        expectedRevision: Long,
        readerSecretRef: String,
        writerSecretRef: String,
        fleet: PagesCapabilities,
    ): Long {
        outside()
        val binding =
            repo.loadWorkspaceBinding(workspaceId)?.takeIf { it.retiredAt == null }
                ?: throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "No active content store to rotate")
        val record = registryReader()
        val tuple = findActiveTuple(record, workspaceId, binding)
        val nextGen = binding.credentialGeneration + 1L
        val newReader = credentials.resolve(StoreRole.READER, readerSecretRef)
        val newWriter = credentials.resolve(StoreRole.WRITER, writerSecretRef)
        return try {
            val probe = pools.rotate(tuple, nextGen, fleet, newReader, newWriter)
            val readerEnv = credentials.encrypt(workspaceId, binding.bindingId, nextGen, StoreRole.READER, newReader)
            val writerEnv = credentials.encrypt(workspaceId, binding.bindingId, nextGen, StoreRole.WRITER, newWriter)
            local { db ->
                repo.applyRotation(
                    db,
                    workspaceId,
                    siteId,
                    expectedRevision,
                    binding.bindingId,
                    nextGen,
                    probe.schemaVersion,
                    readerEnv,
                    writerEnv,
                )
            }
        } finally {
            newReader.close()
            newWriter.close()
        }
    }

    /**
     * Eligible store detach (`store = null`). Requires the site disabled and free of retained records, editor mappings,
     * and unsettled work. Clears this site's store grants and exposed routes; last detach settles final markers,
     * marks `site_content_stores.retired_at`, and disposes the binding's pools.
     */
    fun detach(
        workspaceId: UUID,
        siteId: UUID,
        expectedRevision: Long,
        deadlineMs: Long = DEFAULT_DETACH_DEADLINE_MS,
        authorize: () -> Unit = {},
    ): Long {
        outside()
        authorize()
        val scope = ContinuityScope(continuity.installation, workspaceId)
        val deadlineNanos =
            System.nanoTime() +
                java.util.concurrent.TimeUnit.MILLISECONDS
                    .toNanos(deadlineMs.coerceAtLeast(1L))
        var before = waitForReadyDetach(scope, deadlineNanos)
        authorize()
        val currentStore = before.markers?.metadata?.store
        val binding = repo.loadWorkspaceBinding(workspaceId)
        if (currentStore == null || binding == null || binding.retiredAt != null) {
            return detachNoOp(workspaceId, siteId, expectedRevision)
        }
        val lastDetach = repo.countOtherBoundSites(workspaceId, siteId, binding.bindingId) == 0
        val beforeMarkers = checkNotNull(before.markers)
        val beforeMeta = beforeMarkers.metadata
        val nextSeq = Math.incrementExact(beforeMeta.committedSequence)
        val nextMeta =
            beforeMeta.copy(
                committedSequence = nextSeq,
                epoch = Math.incrementExact(beforeMeta.epoch),
                store = if (lastDetach) null else currentStore,
            )
        val nextContent = if (lastDetach) null else checkNotNull(beforeMarkers.content).copy(committedSequence = nextSeq)
        val operationId = UUID.randomUUID()
        val reservation = authority.reserve(before, operationId, ParticipantMarkers(nextMeta, nextContent))
        val control = continuity.observe(scope)
        val newRevision =
            try {
                authorize()
                verifyDetachContentUnderReservation(binding, siteId, beforeMeta.committedSequence)
                local { db ->
                    authorize()
                    repo.verifySiteDetachEligible(db, workspaceId, siteId, expectedRevision, binding.bindingId)
                    val receipt =
                        WorkspaceJournal(db).write(reservation, control.deployment.fence) {
                            repo.clearSiteBinding(db, workspaceId, siteId, expectedRevision, lastDetach)
                        }
                    checkNotNull(receipt.resultingSiteRevision)
                }
            } catch (refusal: DatapipelinesException) {
                cancelDetachReservation(reservation, binding, control)
                throw refusal
            }
        if (!lastDetach) {
            withContentTx(binding.bindingId) { db ->
                ContentStoreJournal(db, binding.schemaName).settlePeer(reservation, OperationOutcome.COMMITTED)
            }
        }
        val finalReceipt = WorkspaceReceipt(operationId, nextMeta, OperationOutcome.COMMITTED, newRevision)
        authority.settle(control, finalReceipt, ParticipantMarkers(nextMeta, nextContent))
        if (lastDetach) pools.dispose(binding.bindingId)
        return newRevision
    }

    private fun waitForReadyDetach(
        scope: ContinuityScope,
        deadlineNanos: Long,
    ): co.datapipelines.pages.witness.WorkspacePrefix {
        while (true) {
            tryReadyForDetach(scope, deadlineNanos)?.let { return it }
        }
    }

    private fun tryReadyForDetach(
        scope: ContinuityScope,
        deadlineNanos: Long,
    ): co.datapipelines.pages.witness.WorkspacePrefix? {
        val observed =
            try {
                continuity.observe(scope)
            } catch (_: WitnessHeadChangedException) {
                sleepDetachOrThrow(deadlineNanos, "Workspace witness moving")
                return null
            }
        return when (observed.state) {
            co.datapipelines.pages.witness.WorkspacePrefix.State.HELD -> {
                throw DatapipelinesException(PagesErrorCodes.PAGE_RECOVERY_HOLD, "Workspace is held")
            }

            co.datapipelines.pages.witness.WorkspacePrefix.State.PENDING -> {
                sleepDetachOrThrow(deadlineNanos, "Pending workspace reservation at detach deadline")
                null
            }

            else -> {
                try {
                    continuity.pin(scope.workspaceId)
                    observed
                } catch (_: WitnessHeadChangedException) {
                    sleepDetachOrThrow(deadlineNanos, "Workspace witness moving")
                    null
                }
            }
        }
    }

    private fun sleepDetachOrThrow(
        deadlineNanos: Long,
        message: String,
    ) {
        val left =
            java.util.concurrent.TimeUnit.NANOSECONDS
                .toMillis(deadlineNanos - System.nanoTime())
        if (left <= 0L) throw DatapipelinesException(PagesErrorCodes.PAGE_UNAVAILABLE, message)
        Thread.sleep(minOf(DETACH_POLL_MS, left))
    }

    private fun verifyDetachContentUnderReservation(
        binding: ContentStoreBinding,
        siteId: UUID,
        expectedSequence: Long,
    ) {
        val blocked =
            pools.withConnection(binding.bindingId, StoreRole.WRITER) { db ->
                val retained = ContentStoreJournal(db, binding.schemaName).hasRetainedRecords(siteId)
                val unsettled = EditorialRecordRepository(db, binding.schemaName).hasUnsettledOperations(expectedSequence)
                retained || unsettled
            }
        if (blocked) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Site retains content records or unsettled work")
        }
    }

    private fun cancelDetachReservation(
        reservation: WorkspaceReservation,
        binding: ContentStoreBinding,
        control: co.datapipelines.pages.witness.WorkspacePrefix,
    ) {
        val metaReceipt = local { db -> WorkspaceJournal(db).recover(reservation, control.deployment.fence) }
        withContentTx(binding.bindingId) { db ->
            ContentStoreJournal(db, binding.schemaName).settlePeer(reservation, metaReceipt.outcome)
        }
        val cancelledContent =
            checkNotNull(reservation.predecessor.markers.content)
                .copy(committedSequence = reservation.target.metadata.committedSequence)
        authority.settle(control, metaReceipt, ParticipantMarkers(metaReceipt.metadata, cancelledContent))
    }

    /**
     * Executes an ordinary session write against a bound workspace, coordinating witness reservation, content-store
     * commit (with receipt and marker), metadata receipt/marker, and ready witness settlement.
     */
    fun writeSession(
        workspaceId: UUID,
        operationId: UUID = UUID.randomUUID(),
        auditActor: String? = null,
        effect: (Connection) -> Pair<UUID?, Long?>,
    ): ContentOperationReceipt {
        outside()
        val pin = continuity.pin(workspaceId)
        val before = continuity.observe(pin.scope)
        val beforeMeta = checkNotNull(before.markers?.metadata)
        val beforeContent = checkNotNull(before.markers?.content) { "Workspace has no attached content store" }
        val binding =
            repo.loadWorkspaceBinding(workspaceId)?.takeIf { it.retiredAt == null && it.bindingId == beforeContent.store.bindingId }
                ?: throw ContentStoreUnavailableException("Bound content store row missing")
        val nextSeq = Math.incrementExact(beforeMeta.committedSequence)
        val nextMeta = beforeMeta.copy(committedSequence = nextSeq, epoch = Math.incrementExact(beforeMeta.epoch))
        val nextContent = beforeContent.copy(committedSequence = nextSeq, epoch = Math.incrementExact(beforeContent.epoch))
        val reservation = authority.reserve(before, operationId, ParticipantMarkers(nextMeta, nextContent))
        return executeBoundReservation(reservation, binding, auditActor, effect)
    }

    /**
     * Recovers a pending bound-store reservation by competing on the owning content marker lock first
     * with bounded transaction-local PostgreSQL lock/statement deadlines, finishing metadata, and settling ready.
     * Optional [afterContentCommit] supports restart tests (B 519).
     */
    fun recoverBound(
        reservation: WorkspaceReservation,
        afterContentCommit: (() -> Unit)? = null,
        deadlineMs: Long = pools.defaultDeadlineMs,
    ): ContentOperationReceipt =
        recoverBoundAt(
            reservation,
            System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(deadlineMs.coerceAtLeast(1L)),
            afterContentCommit,
        )

    /** Propagate the sweep's original deadline through both participant transactions. */
    fun recoverBoundAt(
        reservation: WorkspaceReservation,
        deadlineNanos: Long,
        afterContentCommit: (() -> Unit)? = null,
    ): ContentOperationReceipt {
        outside()
        remainingDeadlineMs(deadlineNanos)
        val scope = reservation.target.metadata.scope
        val storeParticipant =
            reservation.target.content?.store
                ?: reservation.predecessor.markers.content
                    ?.store
                ?: throw ContentStoreUnavailableException("No content store participant in reservation")
        val binding =
            bindingAt(scope.workspaceId, deadlineNanos)?.takeIf { it.bindingId == storeParticipant.bindingId }
                ?: throw ContentStoreUnavailableException("Bound content store missing for recovery")
        ensurePoolAttached(binding)
        val control = continuity.observe(scope)
        val contentReceipt =
            withBoundedContentTx(binding.bindingId, deadlineNanos) { db ->
                ContentStoreJournal(db, binding.schemaName).recover(reservation)
            }
        afterContentCommit?.invoke()
        val metaReceipt =
            localBounded(deadlineNanos) { db ->
                if (contentReceipt.outcome == OperationOutcome.COMMITTED) {
                    WorkspaceJournal(db).write(reservation, control.deployment.fence) { null }
                } else {
                    WorkspaceJournal(db).recover(reservation, control.deployment.fence)
                }
            }
        val settledContent =
            if (contentReceipt.outcome == OperationOutcome.CANCELLED) {
                reservation.predecessor.markers.content
                    ?.copy(committedSequence = reservation.target.metadata.committedSequence)
            } else {
                reservation.target.content
            }
        settleBoundIfPending(reservation, metaReceipt, settledContent)
        return contentReceipt
    }

    @Suppress("TooGenericExceptionCaught")
    private fun settleBoundIfPending(
        reservation: WorkspaceReservation,
        metaReceipt: WorkspaceReceipt,
        settledContent: ContentMarker?,
    ) {
        val scope = reservation.target.metadata.scope
        val latest = observeStable(scope)
        if (latest.state != co.datapipelines.pages.witness.WorkspacePrefix.State.PENDING || latest.pending != reservation) return
        try {
            authority.settle(latest, metaReceipt, ParticipantMarkers(metaReceipt.metadata, settledContent))
        } catch (failure: Exception) {
            val after = observeStable(scope)
            if (after.state == co.datapipelines.pages.witness.WorkspacePrefix.State.PENDING && after.pending == reservation) {
                throw failure
            }
        }
    }

    private fun observeStable(scope: ContinuityScope): co.datapipelines.pages.witness.WorkspacePrefix {
        repeat(WITNESS_RETRY_ATTEMPTS) {
            try {
                return continuity.observe(scope)
            } catch (_: WitnessHeadChangedException) {
                Thread.sleep(DETACH_POLL_MS)
            }
        }
        return continuity.observe(scope)
    }

    private fun executeBoundReservation(
        reservation: WorkspaceReservation,
        binding: ContentStoreBinding,
        auditActor: String?,
        effect: (Connection) -> Pair<UUID?, Long?>,
    ): ContentOperationReceipt {
        val scope = reservation.target.metadata.scope
        val control = continuity.observe(scope)
        val contentReceipt =
            withContentTx(binding.bindingId) { db ->
                ContentStoreJournal(db, binding.schemaName).write(reservation, auditActor, effect)
            }
        val metaReceipt =
            local { db ->
                if (contentReceipt.outcome == OperationOutcome.CANCELLED) {
                    WorkspaceJournal(db).recover(reservation, control.deployment.fence)
                } else {
                    WorkspaceJournal(db).write(reservation, control.deployment.fence) { null }
                }
            }
        val settledContent =
            if (contentReceipt.outcome == OperationOutcome.CANCELLED) {
                checkNotNull(reservation.predecessor.markers.content).copy(
                    committedSequence = checkNotNull(reservation.target.content).committedSequence,
                )
            } else {
                checkNotNull(reservation.target.content)
            }
        authority.settle(control, metaReceipt, ParticipantMarkers(metaReceipt.metadata, settledContent))
        return contentReceipt
    }

    @Suppress("LongParameterList")
    private fun attachFirst(
        request: ContentStoreAttachRequest,
        tuple: BindingTuple,
        schemaVersion: Int,
        observedContent: ContentMarker,
        readerLogin: StoreLogin,
        writerLogin: StoreLogin,
        authorize: () -> Unit,
    ): Long {
        if (observedContent.committedSequence != 0L || observedContent.epoch != 0L) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "First attach requires pristine (0,0) content store")
        }
        val pin = continuity.pin(request.workspaceId)
        val before = continuity.observe(pin.scope)
        authorize()
        val beforeMeta = checkNotNull(before.markers?.metadata)
        val participant = StoreParticipant(request.bindingId, 1L)
        val nextSeq = Math.incrementExact(beforeMeta.committedSequence)
        val nextMeta = beforeMeta.copy(committedSequence = nextSeq, epoch = Math.incrementExact(beforeMeta.epoch), store = participant)
        val nextContent = ContentMarker(pin.scope, participant, nextSeq, 1L)
        val operationId = UUID.randomUUID()
        val reservation = authority.reserve(before, operationId, ParticipantMarkers(nextMeta, nextContent))
        val control = continuity.observe(pin.scope)
        val readerEnv = credentials.encrypt(request.workspaceId, request.bindingId, 1L, StoreRole.READER, readerLogin)
        val writerEnv = credentials.encrypt(request.workspaceId, request.bindingId, 1L, StoreRole.WRITER, writerLogin)
        val newRevision =
            try {
                local { db ->
                    authorize()
                    val receipt =
                        WorkspaceJournal(db).write(reservation, control.deployment.fence) {
                            repo.upsertContentStoreRow(db, request, tuple, schemaVersion, readerEnv, writerEnv)
                            repo.bindSiteRow(db, request.workspaceId, request.siteId, request.expectedRevision, request.bindingId)
                        }
                    checkNotNull(receipt.resultingSiteRevision)
                }
            } catch (refusal: DatapipelinesException) {
                val metaReceipt = local { db -> WorkspaceJournal(db).recover(reservation, control.deployment.fence) }
                authority.settle(control, metaReceipt, ParticipantMarkers(metaReceipt.metadata, null))
                throw refusal
            }
        withContentTx(request.bindingId) { db ->
            ContentStoreJournal(db, request.schema).advanceFirstAttach(pin.scope, participant, nextSeq, 1L, operationId)
        }
        val finalReceipt = WorkspaceReceipt(operationId, nextMeta, OperationOutcome.COMMITTED, newRevision)
        authority.settle(control, finalReceipt, ParticipantMarkers(nextMeta, nextContent))
        return newRevision
    }

    private fun attachSibling(
        request: ContentStoreAttachRequest,
        tuple: BindingTuple,
        existing: ContentStoreBinding,
        observedContent: ContentMarker,
        authorize: () -> Unit,
    ): Long {
        val pre = continuity.observe(ContinuityScope(continuity.installation, request.workspaceId))
        if (pre.state == co.datapipelines.pages.witness.WorkspacePrefix.State.READY) {
            val expectedContent = pre.markers?.content
            if (expectedContent == null || observedContent != expectedContent) {
                throw DatapipelinesException(PagesErrorCodes.PAGE_INCOMPATIBLE, "Content store marker disagrees with active membership")
            }
        }
        val pin = continuity.pin(request.workspaceId)
        val before = continuity.observe(pin.scope)
        authorize()
        val beforeMarkers = checkNotNull(before.markers)
        val expectedContent = beforeMarkers.content
        if (expectedContent == null || observedContent != expectedContent) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_INCOMPATIBLE, "Content store marker disagrees with active membership")
        }
        val beforeMeta = beforeMarkers.metadata
        val nextSeq = Math.incrementExact(beforeMeta.committedSequence)
        val nextMeta = beforeMeta.copy(committedSequence = nextSeq, epoch = Math.incrementExact(beforeMeta.epoch))
        val nextContent = expectedContent.copy(committedSequence = nextSeq)
        val operationId = UUID.randomUUID()
        val reservation = authority.reserve(before, operationId, ParticipantMarkers(nextMeta, nextContent))
        val control = continuity.observe(pin.scope)
        val newRevision =
            try {
                local { db ->
                    authorize()
                    val receipt =
                        WorkspaceJournal(db).write(reservation, control.deployment.fence) {
                            repo.bindSiteRow(db, request.workspaceId, request.siteId, request.expectedRevision, existing.bindingId)
                        }
                    checkNotNull(receipt.resultingSiteRevision)
                }
            } catch (refusal: DatapipelinesException) {
                cancelDetachReservation(reservation, existing, control)
                throw refusal
            }
        withContentTx(existing.bindingId) { db ->
            ContentStoreJournal(db, tuple.target.server.schema).write(reservation) { null to null }
        }
        val finalReceipt = WorkspaceReceipt(operationId, nextMeta, OperationOutcome.COMMITTED, newRevision)
        authority.settle(control, finalReceipt, ParticipantMarkers(nextMeta, nextContent))
        return newRevision
    }

    private fun detachNoOp(
        workspaceId: UUID,
        siteId: UUID,
        expectedRevision: Long,
    ): Long =
        local { db ->
            val rev = repo.lockSiteRevision(db, workspaceId, siteId)
            if (rev != expectedRevision) throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Stale site revision")
            rev
        }

    private fun findActiveTuple(
        record: EnrollmentRecord,
        workspaceId: UUID,
        binding: ContentStoreBinding,
    ): BindingTuple =
        record.bindings.keys.singleOrNull {
            it.installationId == continuity.installation &&
                it.workspaceId == workspaceId &&
                it.bindingId == binding.bindingId &&
                it.target.systemIdentifier == binding.databaseIdentity &&
                it.target.server.schema == binding.schemaName
        } ?: throw ContentStoreUnavailableException("Active content store reservation missing")

    @Suppress("TooGenericExceptionCaught")
    private fun <T> withBoundedContentTx(
        bindingId: UUID,
        deadlineNanos: Long,
        work: (Connection) -> T,
    ): T {
        val checkoutMs = remainingDeadlineMs(deadlineNanos)
        return try {
            pools.withConnection(bindingId, StoreRole.WRITER, checkoutMs) { db ->
                db.autoCommit = false
                var committed = false
                try {
                    EditorialSqlDeadlines.applyTransactionDeadlines(db, remainingDeadlineMs(deadlineNanos))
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
            if (EditorialSqlDeadlines.isPgTimeout(failure)) {
                throw DatapipelinesException(PagesErrorCodes.PAGE_UNAVAILABLE, "Content store lock or statement deadline exceeded")
            }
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
                EditorialSqlDeadlines.applyTransactionDeadlines(db, remainingDeadlineMs(deadlineNanos))
                work(db)
            }
        } catch (failure: Exception) {
            if (EditorialSqlDeadlines.isPgTimeout(failure)) {
                throw DatapipelinesException(PagesErrorCodes.PAGE_UNAVAILABLE, "Metadata lock or statement deadline exceeded")
            }
            throw failure
        }

    private fun <T> withContentTx(
        bindingId: UUID,
        work: (Connection) -> T,
    ): T =
        pools.withConnection(bindingId, StoreRole.WRITER) { db ->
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

    private fun <T : Any> local(work: (Connection) -> T): T =
        checkNotNull(transaction.execute { checkNotNull(jdbc.execute(ConnectionCallback(work))) })

    private companion object {
        const val DEFAULT_DETACH_DEADLINE_MS: Long = 500L
        const val DETACH_POLL_MS: Long = 10L
        const val WITNESS_RETRY_ATTEMPTS: Int = 5
    }
}

private fun remainingDeadlineMs(deadlineNanos: Long): Long {
    val left =
        java.util.concurrent.TimeUnit.NANOSECONDS
            .toMillis(deadlineNanos - System.nanoTime())
    if (left <= 0L) throw DatapipelinesException(PagesErrorCodes.PAGE_UNAVAILABLE, "Recovery deadline exceeded")
    return left
}

private fun outside() {
    check(!TransactionSynchronizationManager.isActualTransactionActive())
    check(!TransactionSynchronizationManager.isSynchronizationActive())
}

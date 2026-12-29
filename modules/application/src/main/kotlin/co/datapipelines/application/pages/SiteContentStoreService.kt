package co.datapipelines.application.pages

import co.datapipelines.pages.ContentMarker
import co.datapipelines.pages.ContentOperationReceipt
import co.datapipelines.pages.ContentStoreAttachRequest
import co.datapipelines.pages.ContentStoreBinding
import co.datapipelines.pages.ContentStoreCredentials
import co.datapipelines.pages.ContentStoreJournal
import co.datapipelines.pages.ContentStoreUnavailableException
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.MetadataMarker
import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.ParticipantMarkers
import co.datapipelines.pages.StoreParticipant
import co.datapipelines.pages.StoreRole
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.WorkspaceJournal
import co.datapipelines.pages.WorkspaceReceipt
import co.datapipelines.pages.WorkspaceReservation
import co.datapipelines.pages.witness.BindingTuple
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.typesystem.DatapipelinesException
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import org.springframework.transaction.support.TransactionOperations
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.sql.Connection
import java.util.UUID

/**
 * Authorized store-setting and bound-store settlement service (B §4 `store` setting, B 519/531/536, P4 A1, r3 H.2.1).
 *
 * Coordinates first attach, sibling attach, credential rotation, eligible detach (including last-detach retirement),
 * bound session settlement, bound recovery, and startup physical-schema admission probes across metadata, witness,
 * and content store while holding zero metadata locks across witness or content-store calls.
 */
@Suppress("LongParameterList")
class SiteContentStoreService(
    private val continuity: WorkspaceContinuity,
    private val authority: WorkspaceAuthority,
    private val transaction: TransactionOperations,
    private val jdbc: JdbcOperations,
    private val credentials: ContentStoreCredentials,
    private val pools: PagesContentStorePools,
    private val registryReader: () -> EnrollmentRecord,
) {
    /**
     * Startup admission probe for all retained active (`retired_at IS NULL`) content-store bindings (d2, d5).
     * Runs before opening traffic or pools; refuses unsupported `content_store_state.schema_version` with
     * `page.incompatible` and releases any provisional static reservation on failure.
     */
    fun verifyStartupBindings(fleet: PagesCapabilities) {
        outside()
        val record = registryReader()
        val bindings = loadActiveBindings()
        for (binding in bindings) {
            val tuple =
                record.bindings.keys.singleOrNull {
                    it.installationId == continuity.installation &&
                        it.workspaceId == binding.workspaceId &&
                        it.bindingId == binding.bindingId &&
                        it.target.systemIdentifier == binding.databaseIdentity &&
                        it.target.server.schema == binding.schemaName
                } ?: throw ContentStoreUnavailableException("Retained content store lacks verified enrollment reservation")
            record.selection(tuple)
            val reader = credentials.decrypt(binding.workspaceId, binding.bindingId, binding.credentialGeneration, StoreRole.READER, binding.readerEnvelope)
            val writer = credentials.decrypt(binding.workspaceId, binding.bindingId, binding.credentialGeneration, StoreRole.WRITER, binding.writerEnvelope)
            try {
                pools.attach(tuple, binding.credentialGeneration, fleet, reader, writer)
            } finally {
                reader.close()
                writer.close()
            }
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
    ): Long {
        outside()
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
        val existing = loadWorkspaceBinding(request.workspaceId)
        val isSibling = existing != null && existing.retiredAt == null
        if (isSibling && existing.bindingId != request.bindingId) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Workspace already bound to a different content store")
        }
        val credGen = if (isSibling) existing.credentialGeneration else 1L
        val reader = credentials.resolve(StoreRole.READER, request.readerSecretRef)
        val writer = credentials.resolve(StoreRole.WRITER, request.writerSecretRef)
        return try {
            val probe = pools.attach(tuple, credGen, fleet, reader, writer)
            if (isSibling) {
                attachSibling(request, tuple, existing, probe.marker)
            } else {
                attachFirst(request, tuple, probe.schemaVersion, probe.marker, reader, writer)
            }
        } catch (failure: Throwable) {
            if (!isSibling) pools.dispose(request.bindingId)
            throw failure
        } finally {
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
        val binding = loadWorkspaceBinding(workspaceId)?.takeIf { it.retiredAt == null }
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
            commitRotation(workspaceId, siteId, expectedRevision, binding.bindingId, nextGen, probe.schemaVersion, readerEnv, writerEnv)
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
    ): Long {
        outside()
        val pin = continuity.pin(workspaceId)
        val before = continuity.observe(pin.scope)
        val currentStore = before.markers?.metadata?.store
        val binding = loadWorkspaceBinding(workspaceId)
        if (currentStore == null || binding == null || binding.retiredAt != null) {
            return detachNoOp(workspaceId, siteId, expectedRevision)
        }
        val hasRecords =
            pools.withConnection(binding.bindingId, StoreRole.WRITER) { db ->
                ContentStoreJournal(db, binding.schemaName).hasRetainedRecords(siteId)
            }
        if (hasRecords) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Site retains content records")
        }
        val otherSitesCount = countOtherBoundSites(workspaceId, siteId, binding.bindingId)
        val lastDetach = otherSitesCount == 0
        val operationId = UUID.randomUUID()
        val beforeMarkers = checkNotNull(before.markers)
        val beforeMeta = beforeMarkers.metadata
        val nextSeq = Math.incrementExact(beforeMeta.committedSequence)
        val nextMeta =
            beforeMeta.copy(
                committedSequence = nextSeq,
                epoch = Math.incrementExact(beforeMeta.epoch),
                store = if (lastDetach) null else currentStore,
            )
        val nextContent =
            if (lastDetach) {
                null
            } else {
                checkNotNull(beforeMarkers.content).copy(committedSequence = nextSeq)
            }
        val reservation = authority.reserve(before, operationId, ParticipantMarkers(nextMeta, nextContent))
        val control = continuity.observe(pin.scope)
        val newRevision =
            local { db ->
                verifySiteDetachEligible(db, workspaceId, siteId, expectedRevision, binding.bindingId)
                val receipt =
                    WorkspaceJournal(db).write(reservation, control.deployment.fence) {
                        clearSiteBinding(db, workspaceId, siteId, expectedRevision, lastDetach)
                    }
                checkNotNull(receipt.resultingSiteRevision)
            }
        if (!lastDetach) {
            pools.withConnection(binding.bindingId, StoreRole.WRITER) { db ->
                db.autoCommit = false
                try {
                    ContentStoreJournal(db, binding.schemaName).write(reservation) { null to null }
                    db.commit()
                } catch (ex: Throwable) {
                    runCatching { db.rollback() }
                    throw ex
                } finally {
                    db.autoCommit = true
                }
            }
        }
        val finalReceipt = WorkspaceReceipt(operationId, nextMeta, OperationOutcome.COMMITTED, newRevision)
        authority.settle(control, finalReceipt, ParticipantMarkers(nextMeta, nextContent))
        if (lastDetach) pools.dispose(binding.bindingId)
        return newRevision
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
        val binding = loadWorkspaceBinding(workspaceId)?.takeIf { it.retiredAt == null && it.bindingId == beforeContent.store.bindingId }
            ?: throw ContentStoreUnavailableException("Bound content store row missing")
        val nextSeq = Math.incrementExact(beforeMeta.committedSequence)
        val nextMeta = beforeMeta.copy(committedSequence = nextSeq, epoch = Math.incrementExact(beforeMeta.epoch))
        val nextContent = beforeContent.copy(committedSequence = nextSeq, epoch = Math.incrementExact(beforeContent.epoch))
        val reservation = authority.reserve(before, operationId, ParticipantMarkers(nextMeta, nextContent))
        return executeBoundReservation(reservation, binding, auditActor, effect)
    }

    /** Recovers a pending bound-store reservation by competing on both participant marker locks and settling ready. */
    fun recoverBound(reservation: WorkspaceReservation): ContentOperationReceipt {
        outside()
        val targetContent = checkNotNull(reservation.target.content)
        val scope = reservation.target.metadata.scope
        val binding = loadWorkspaceBinding(scope.workspaceId)?.takeIf { it.bindingId == targetContent.store.bindingId }
            ?: throw ContentStoreUnavailableException("Bound content store missing for recovery")
        val control = continuity.observe(scope)
        val contentReceipt =
            pools.withConnection(binding.bindingId, StoreRole.WRITER) { db ->
                db.autoCommit = false
                try {
                    val rec = ContentStoreJournal(db, binding.schemaName).recover(reservation)
                    db.commit()
                    rec
                } catch (ex: Throwable) {
                    runCatching { db.rollback() }
                    throw ex
                } finally {
                    db.autoCommit = true
                }
            }
        val metaReceipt =
            local { db ->
                if (contentReceipt.outcome == OperationOutcome.COMMITTED) {
                    WorkspaceJournal(db).write(reservation, control.deployment.fence) { null }
                } else {
                    WorkspaceJournal(db).recover(reservation, control.deployment.fence)
                }
            }
        val settledContent =
            if (contentReceipt.outcome == OperationOutcome.CANCELLED) {
                checkNotNull(reservation.predecessor.markers.content).copy(committedSequence = targetContent.committedSequence)
            } else {
                targetContent
            }
        authority.settle(control, metaReceipt, ParticipantMarkers(metaReceipt.metadata, settledContent))
        return contentReceipt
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
            pools.withConnection(binding.bindingId, StoreRole.WRITER) { db ->
                db.autoCommit = false
                try {
                    val rec = ContentStoreJournal(db, binding.schemaName).write(reservation, auditActor, effect)
                    db.commit()
                    rec
                } catch (ex: Throwable) {
                    runCatching { db.rollback() }
                    throw ex
                } finally {
                    db.autoCommit = true
                }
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
        readerLogin: co.datapipelines.pages.StoreLogin,
        writerLogin: co.datapipelines.pages.StoreLogin,
    ): Long {
        if (observedContent.committedSequence != 0L || observedContent.epoch != 0L) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "First attach requires pristine (0,0) content store")
        }
        val pin = continuity.pin(request.workspaceId)
        val before = continuity.observe(pin.scope)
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
            local { db ->
                val receipt =
                    WorkspaceJournal(db).write(reservation, control.deployment.fence) {
                        upsertContentStoreRow(db, request, tuple, schemaVersion, readerEnv, writerEnv)
                        bindSiteRow(db, request.workspaceId, request.siteId, request.expectedRevision, request.bindingId)
                    }
                checkNotNull(receipt.resultingSiteRevision)
            }
        pools.withConnection(request.bindingId, StoreRole.WRITER) { db ->
            db.autoCommit = false
            try {
                ContentStoreJournal(db, request.schema).advanceFirstAttach(pin.scope, participant, nextSeq, 1L, operationId)
                db.commit()
            } catch (ex: Throwable) {
                runCatching { db.rollback() }
                throw ex
            } finally {
                db.autoCommit = true
            }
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
    ): Long {
        val pin = continuity.pin(request.workspaceId)
        val before = continuity.observe(pin.scope)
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
            local { db ->
                val receipt =
                    WorkspaceJournal(db).write(reservation, control.deployment.fence) {
                        bindSiteRow(db, request.workspaceId, request.siteId, request.expectedRevision, existing.bindingId)
                    }
                checkNotNull(receipt.resultingSiteRevision)
            }
        pools.withConnection(existing.bindingId, StoreRole.WRITER) { db ->
            db.autoCommit = false
            try {
                ContentStoreJournal(db, tuple.target.server.schema).write(reservation) { null to null }
                db.commit()
            } catch (ex: Throwable) {
                runCatching { db.rollback() }
                throw ex
            } finally {
                db.autoCommit = true
            }
        }
        val finalReceipt = WorkspaceReceipt(operationId, nextMeta, OperationOutcome.COMMITTED, newRevision)
        authority.settle(control, finalReceipt, ParticipantMarkers(nextMeta, nextContent))
        return newRevision
    }

    @Suppress("LongParameterList")
    private fun commitRotation(
        workspaceId: UUID,
        siteId: UUID,
        expectedRevision: Long,
        bindingId: UUID,
        nextGen: Long,
        schemaLevel: Int,
        readerEnv: ByteArray,
        writerEnv: ByteArray,
    ): Long =
        local { db ->
            val currentRev = lockSiteRevision(db, workspaceId, siteId)
            if (currentRev != expectedRevision) throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Stale site revision")
            val sql =
                """
                UPDATE site_content_stores
                   SET reader_envelope = ?, writer_envelope = ?, credential_generation = ?, schema_level = ?
                 WHERE workspace_id = ? AND binding_id = ? AND retired_at IS NULL
                """.trimIndent()
            db.prepareStatement(sql).use { st ->
                st.setBytes(1, readerEnv)
                st.setBytes(2, writerEnv)
                st.setLong(3, nextGen)
                st.setInt(4, schemaLevel)
                st.setObject(5, workspaceId)
                st.setObject(6, bindingId)
                check(st.executeUpdate() == 1)
            }
            val nextRev = expectedRevision + 1L
            db.prepareStatement("UPDATE sites SET revision = ? WHERE workspace_id = ? AND id = ?").use { st ->
                st.setLong(1, nextRev)
                st.setObject(2, workspaceId)
                st.setObject(3, siteId)
                check(st.executeUpdate() == 1)
            }
            nextRev
        }

    private fun detachNoOp(
        workspaceId: UUID,
        siteId: UUID,
        expectedRevision: Long,
    ): Long =
        local { db ->
            val rev = lockSiteRevision(db, workspaceId, siteId)
            if (rev != expectedRevision) throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Stale site revision")
            rev
        }

    private fun verifySiteDetachEligible(
        db: Connection,
        workspaceId: UUID,
        siteId: UUID,
        expectedRevision: Long,
        bindingId: UUID,
    ) {
        val sql = "SELECT enabled, revision, binding_id FROM sites WHERE workspace_id = ? AND id = ? FOR UPDATE"
        db.prepareStatement(sql).use { st ->
            st.setObject(1, workspaceId)
            st.setObject(2, siteId)
            st.executeQuery().use { rs ->
                if (!rs.next()) throw DatapipelinesException(PagesErrorCodes.PAGE_NOT_FOUND, "Site not found")
                if (rs.getLong("revision") != expectedRevision) {
                    throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Stale site revision")
                }
                if (rs.getBoolean("enabled")) {
                    throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Disable site before detaching store")
                }
                if (rs.getObject("binding_id", UUID::class.java) != bindingId) {
                    throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Site is not bound to this store")
                }
            }
        }
        val hasMappings =
            db.prepareStatement("SELECT 1 FROM site_editor_shapes WHERE workspace_id = ? AND site_id = ? LIMIT 1").use { st ->
                st.setObject(1, workspaceId)
                st.setObject(2, siteId)
                st.executeQuery().use { it.next() }
            }
        if (hasMappings) throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Site retains editor mappings")
    }

    private fun clearSiteBinding(
        db: Connection,
        workspaceId: UUID,
        siteId: UUID,
        expectedRevision: Long,
        lastDetach: Boolean,
    ): Long {
        db.prepareStatement("DELETE FROM site_exposure_grants WHERE workspace_id = ? AND site_id = ? AND binding_id IS NOT NULL").use { st ->
            st.setObject(1, workspaceId)
            st.setObject(2, siteId)
            st.executeUpdate()
        }
        db.prepareStatement("DELETE FROM site_routes WHERE workspace_id = ? AND site_id = ?").use { st ->
            st.setObject(1, workspaceId)
            st.setObject(2, siteId)
            st.executeUpdate()
        }
        val nextRev = expectedRevision + 1L
        db.prepareStatement("UPDATE sites SET binding_id = NULL, revision = ? WHERE workspace_id = ? AND id = ?").use { st ->
            st.setLong(1, nextRev)
            st.setObject(2, workspaceId)
            st.setObject(3, siteId)
            check(st.executeUpdate() == 1)
        }
        if (lastDetach) {
            db.prepareStatement("UPDATE site_content_stores SET retired_at = now() WHERE workspace_id = ?").use { st ->
                st.setObject(1, workspaceId)
                check(st.executeUpdate() == 1)
            }
        }
        return nextRev
    }

    @Suppress("LongParameterList")
    private fun upsertContentStoreRow(
        db: Connection,
        request: ContentStoreAttachRequest,
        tuple: BindingTuple,
        schemaLevel: Int,
        readerEnv: ByteArray,
        writerEnv: ByteArray,
    ) {
        val sql =
            """
            INSERT INTO site_content_stores (
                workspace_id, binding_id, database_identity, schema_name, schema_level,
                reader_envelope, writer_envelope, credential_generation, epoch, retired_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, 1, 1, NULL)
            ON CONFLICT (workspace_id) DO UPDATE SET
                binding_id = EXCLUDED.binding_id,
                database_identity = EXCLUDED.database_identity,
                schema_name = EXCLUDED.schema_name,
                schema_level = EXCLUDED.schema_level,
                reader_envelope = EXCLUDED.reader_envelope,
                writer_envelope = EXCLUDED.writer_envelope,
                credential_generation = 1,
                epoch = 1,
                retired_at = NULL
            WHERE site_content_stores.retired_at IS NOT NULL
            """.trimIndent()
        db.prepareStatement(sql).use { st ->
            st.setObject(1, request.workspaceId)
            st.setObject(2, request.bindingId)
            st.setString(3, tuple.target.systemIdentifier)
            st.setString(4, request.schema)
            st.setInt(5, schemaLevel)
            st.setBytes(6, readerEnv)
            st.setBytes(7, writerEnv)
            check(st.executeUpdate() == 1)
        }
    }

    private fun bindSiteRow(
        db: Connection,
        workspaceId: UUID,
        siteId: UUID,
        expectedRevision: Long,
        bindingId: UUID,
    ): Long {
        val current = lockSiteRevision(db, workspaceId, siteId)
        if (current != expectedRevision) throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Stale site revision")
        val nextRev = expectedRevision + 1L
        db.prepareStatement("UPDATE sites SET binding_id = ?, revision = ? WHERE workspace_id = ? AND id = ?").use { st ->
            st.setObject(1, bindingId)
            st.setLong(2, nextRev)
            st.setObject(3, workspaceId)
            st.setObject(4, siteId)
            check(st.executeUpdate() == 1)
        }
        return nextRev
    }

    private fun lockSiteRevision(
        db: Connection,
        workspaceId: UUID,
        siteId: UUID,
    ): Long =
        db.prepareStatement("SELECT revision FROM sites WHERE workspace_id = ? AND id = ? FOR UPDATE").use { st ->
            st.setObject(1, workspaceId)
            st.setObject(2, siteId)
            st.executeQuery().use { rs ->
                if (!rs.next()) throw DatapipelinesException(PagesErrorCodes.PAGE_NOT_FOUND, "Site not found")
                rs.getLong("revision")
            }
        }

    private fun countOtherBoundSites(
        workspaceId: UUID,
        siteId: UUID,
        bindingId: UUID,
    ): Int =
        checkNotNull(
            jdbc.queryForObject(
                "SELECT count(*) FROM sites WHERE workspace_id = ? AND binding_id = ? AND id <> ?",
                Int::class.java,
                workspaceId,
                bindingId,
                siteId,
            ),
        )

    private fun loadWorkspaceBinding(workspaceId: UUID): ContentStoreBinding? =
        jdbc
            .query(
                "SELECT workspace_id, binding_id, database_identity, schema_name, schema_level, " +
                    "reader_envelope, writer_envelope, credential_generation, epoch, retired_at " +
                    "FROM site_content_stores WHERE workspace_id = ?",
                { rs, _ -> rs.toBinding() },
                workspaceId,
            ).singleOrNull()

    private fun loadActiveBindings(): List<ContentStoreBinding> =
        jdbc.query(
            "SELECT workspace_id, binding_id, database_identity, schema_name, schema_level, " +
                "reader_envelope, writer_envelope, credential_generation, epoch, retired_at " +
                "FROM site_content_stores WHERE retired_at IS NULL ORDER BY workspace_id",
        ) { rs, _ -> rs.toBinding() }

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

    private fun java.sql.ResultSet.toBinding(): ContentStoreBinding =
        ContentStoreBinding(
            workspaceId = getObject("workspace_id", UUID::class.java),
            bindingId = getObject("binding_id", UUID::class.java),
            databaseIdentity = getString("database_identity"),
            schemaName = getString("schema_name"),
            schemaLevel = getInt("schema_level"),
            readerEnvelope = getBytes("reader_envelope"),
            writerEnvelope = getBytes("writer_envelope"),
            credentialGeneration = getLong("credential_generation"),
            epoch = getLong("epoch"),
            retiredAt = getTimestamp("retired_at")?.toInstant(),
        )

    private fun <T : Any> local(work: (Connection) -> T): T =
        checkNotNull(transaction.execute { checkNotNull(jdbc.execute(ConnectionCallback(work))) })

    private fun outside() {
        check(!TransactionSynchronizationManager.isActualTransactionActive())
        check(!TransactionSynchronizationManager.isSynchronizationActive())
    }
}

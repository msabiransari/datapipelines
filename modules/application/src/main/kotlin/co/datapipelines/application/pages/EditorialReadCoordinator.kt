package co.datapipelines.application.pages

import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.pages.ContentMarker
import co.datapipelines.pages.ContentStoreBinding
import co.datapipelines.pages.ContentStoreJournal
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.EditorialBindingReader
import co.datapipelines.pages.EditorialCapability
import co.datapipelines.pages.EditorialRecordRepository
import co.datapipelines.pages.EditorialShape
import co.datapipelines.pages.EditorialSqlDeadlines
import co.datapipelines.pages.EditorialValidation
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentation
import co.datapipelines.pages.PublicRecordGrant
import co.datapipelines.pages.RecordBindingQuery
import co.datapipelines.pages.RecordBindingResult
import co.datapipelines.pages.RecordDetail
import co.datapipelines.pages.RecordListFilter
import co.datapipelines.pages.RecordListPage
import co.datapipelines.pages.RecordService
import co.datapipelines.pages.ScopedActor
import co.datapipelines.pages.ServingParticipants
import co.datapipelines.pages.SitemapReadResult
import co.datapipelines.pages.StoreRole
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.WorkspaceReadPin
import co.datapipelines.pages.witness.WitnessHeadChangedException
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.typesystem.DatapipelinesException
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import org.springframework.transaction.support.TransactionOperations
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Coordinates operator snapshots, working previews, public binding reads and sitemap enumeration
 * under [EditorialRecordService], ensuring zero metadata connections are held during witness or content calls,
 * re-verifying live authority after waits and before disclosure, trusting only authoritative released shapes,
 * and enforcing transaction-local statement timeouts and whole-request deadlines.
 */
@Suppress("LongParameterList", "TooManyFunctions")
internal class EditorialReadCoordinator(
    private val continuity: WorkspaceContinuity,
    private val transaction: TransactionOperations,
    private val jdbc: JdbcOperations,
    private val contentStores: SiteContentStoreService,
    private val sessionAuthority: EditorialSessionAuthority,
    private val presentation: PagesPresentation,
    private val recordService: RecordService,
    private val meta: EditorialMetadataQueries,
    private val nanoClock: () -> Long = System::nanoTime,
) {
    @Suppress("LongParameterList")
    fun listOperator(
        principal: AuthenticatedPrincipal,
        workspaceId: UUID,
        siteId: UUID,
        recordType: String,
        filter: RecordListFilter,
        limit: Int,
        cursor: String?,
        deadlineNanos: Long,
        hooks: EditorialHooks,
    ): RecordListPage {
        val scope = ContinuityScope(continuity.installation, workspaceId)
        while (true) {
            authorizeInTx(principal, workspaceId, siteId, recordType)
            val (pin, _, binding) = pinBoundSiteAndPrefix(scope, siteId, deadlineNanos, hooks, requireSiteEnabled = false)
            val actor = authorizeInTx(principal, workspaceId, siteId, recordType)
            val expectedContent = checkNotNull(pin.ready?.markers?.content)
            val (observedMarker, page) =
                readOnlySnapshot(binding, StoreRole.WRITER, scope, expectedContent, deadlineNanos) { db ->
                    recordService.listOperator(
                        actor = actor,
                        db = db,
                        schema = binding.schemaName,
                        filter = filter,
                        limit = limit,
                        cursor = cursor,
                        committedSequence = expectedContent.committedSequence,
                        visibilityTag = "${binding.bindingId}:${expectedContent.store.generation}",
                    )
                }
            if (observedMarker == expectedContent && isPinStillValid(pin, deadlineNanos)) {
                hooks.beforeOperatorDisclosure()
                requireOperatorDisclosure(principal, workspaceId, siteId, recordType, deadlineNanos)
                return page
            }
            checkDeadline(deadlineNanos)
        }
    }

    @Suppress("LongParameterList")
    fun getOperator(
        principal: AuthenticatedPrincipal,
        workspaceId: UUID,
        siteId: UUID,
        recordType: String,
        recordId: UUID,
        deadlineNanos: Long,
        hooks: EditorialHooks,
    ): RecordDetail {
        val scope = ContinuityScope(continuity.installation, workspaceId)
        while (true) {
            authorizeInTx(principal, workspaceId, siteId, recordType)
            val (pin, _, binding) = pinBoundSiteAndPrefix(scope, siteId, deadlineNanos, hooks, requireSiteEnabled = false)
            val actor = authorizeInTx(principal, workspaceId, siteId, recordType)
            val expectedContent = checkNotNull(pin.ready?.markers?.content)
            val (_, refs) =
                readOnlySnapshot(binding, StoreRole.WRITER, scope, expectedContent, deadlineNanos) { db ->
                    val repo = EditorialRecordRepository(db, binding.schemaName)
                    val detail = repo.readOperatorDetail(siteId, recordType, recordId) ?: notFound("Record not found")
                    val (_, working, published) = detail
                    listOfNotNull(working.shapeId to working.shapeVersion, published?.let { it.shapeId to it.shapeVersion }).toSet()
                }
            val shapes = loadReferencedShapes(workspaceId, refs, deadlineNanos)
            val (observedMarker, detail) =
                readOnlySnapshot(binding, StoreRole.WRITER, scope, expectedContent, deadlineNanos) { db ->
                    recordService.getOperator(actor, db, binding.schemaName, recordId, shapeLookup(shapes), presentation)
                }
            if (observedMarker == expectedContent && isPinStillValid(pin, deadlineNanos)) {
                hooks.beforeOperatorDisclosure()
                requireOperatorDisclosure(principal, workspaceId, siteId, recordType, deadlineNanos)
                return detail
            }
            checkDeadline(deadlineNanos)
        }
    }

    private data class PreviewMeta(
        val targetShape: EditorialShape,
        val activeShape: EditorialShape,
    )

    @Suppress("LongParameterList")
    fun readWorkingPreview(
        principal: AuthenticatedPrincipal,
        workspaceId: UUID,
        query: RecordBindingQuery,
        previewAuthorized: (WorkingPreviewScope) -> Boolean,
        previewGrantApproved: (WorkingPreviewScope) -> Boolean,
        deadlineNanos: Long,
        hooks: EditorialHooks,
    ): RecordBindingResult {
        val scope = ContinuityScope(continuity.installation, workspaceId)
        while (true) {
            sessionAuthority.authorize(principal, workspaceId, query.siteId, query.recordType, EditorialCapability.READ)
            val (pin, _, binding) = pinBoundSiteAndPrefix(scope, query.siteId, deadlineNanos, hooks, requireSiteEnabled = false)
            val actor = sessionAuthority.authorize(principal, workspaceId, query.siteId, query.recordType, EditorialCapability.READ)
            val pm = loadTrustedPreviewMeta(deadlineNanos, workspaceId, query)
            val trustedQuery = query.copy(shape = pm.targetShape, fields = java.util.List.copyOf(query.fields))
            val grant = WorkingPreviewScope(workspaceId, query.siteId, query.recordType, pm.targetShape.pin, trustedQuery.fields)
            requirePreviewFlags(grant, previewAuthorized, previewGrantApproved)
            validatePreviewProjection(pm.activeShape, trustedQuery)
            val expectedContent = checkNotNull(pin.ready?.markers?.content)
            val (_, refs) =
                readOnlySnapshot(binding, StoreRole.WRITER, scope, expectedContent, deadlineNanos) { db ->
                    EditorialBindingReader(db, binding.schemaName, nanoClock).workingPins(trustedQuery, deadlineNanos)
                }
            val target = trustedQuery.shape.pin
            val shapes = loadReferencedShapes(workspaceId, refs + (target.shapeId to target.shapeVersion), deadlineNanos)
            val (observedMarker, result) =
                readOnlySnapshot(binding, StoreRole.WRITER, scope, expectedContent, deadlineNanos) { db ->
                    recordService.readWorkingPreview(
                        actor = actor,
                        db = db,
                        schema = binding.schemaName,
                        query = trustedQuery,
                        presentation = presentation,
                        activeShape = pm.activeShape,
                        shapeLoader = shapeLookup(shapes),
                        deadlineNanos = deadlineNanos,
                        nanoClock = nanoClock,
                    )
                }
            val consistent = observedMarker == expectedContent && isPinStillValid(pin, deadlineNanos)
            if (consistent) hooks.beforeOperatorDisclosure()
            if (consistent) {
                requirePreviewFlags(grant, previewAuthorized, previewGrantApproved)
                requireOperatorDisclosure(principal, workspaceId, query.siteId, query.recordType, deadlineNanos)
                return result
            }
            checkDeadline(deadlineNanos)
        }
    }

    fun readPublicBinding(
        workspaceId: UUID,
        query: RecordBindingQuery,
        requireSiteEnabled: Boolean,
        deadlineNanos: Long,
        hooks: EditorialHooks,
    ): RecordBindingResult {
        val scope = ContinuityScope(continuity.installation, workspaceId)
        while (true) {
            val (pin, _, binding) = pinBoundSiteAndPrefix(scope, query.siteId, deadlineNanos, hooks, requireSiteEnabled)
            val authoritativeShape = localBounded(deadlineNanos) { db -> meta.loadReleasedShapeByPin(db, workspaceId, query.shape.pin) }
            val trustedQuery = query.copy(shape = authoritativeShape)
            EditorialValidation.validateBindingDescriptors(authoritativeShape, trustedQuery.fields, presentation)
            requireMatchingPublicGrant(deadlineNanos, workspaceId, binding.bindingId, trustedQuery)
            val expectedContent = checkNotNull(pin.ready?.markers?.content)
            val (observedMarker, result) =
                readOnlySnapshot(binding, StoreRole.READER, scope, expectedContent, deadlineNanos) { db ->
                    recordService.readPublished(db, binding.schemaName, trustedQuery, presentation, deadlineNanos, nanoClock)
                }
            hooks.beforePublicDisclosure()
            val grantStillValid = hasMatchingPublicGrant(deadlineNanos, workspaceId, binding.bindingId, trustedQuery, requireSiteEnabled)
            if (!grantStillValid) {
                pageNotFound("Public record grant revoked or site disabled")
            }
            if (observedMarker == expectedContent && isPinStillValid(pin, deadlineNanos)) {
                checkNotExpired(deadlineNanos)
                return result
            }
            checkDeadline(deadlineNanos)
        }
    }

    @Suppress("LongParameterList")
    fun readPublicSitemap(
        workspaceId: UUID,
        siteId: UUID,
        recordType: String,
        shapeId: UUID,
        shapeVersion: Int,
        fields: List<String>,
        pathPrefix: String,
        literalPaths: Set<String>,
        maxUrls: Int,
        maxBytes: Long,
        requireSiteEnabled: Boolean,
        deadlineNanos: Long,
        hooks: EditorialHooks,
    ): SitemapReadResult {
        val scope = ContinuityScope(continuity.installation, workspaceId)
        while (true) {
            val (pin, _, binding) = pinBoundSiteAndPrefix(scope, siteId, deadlineNanos, hooks, requireSiteEnabled)
            val authoritativeShape = localBounded(deadlineNanos) { db -> meta.loadReleasedShape(db, workspaceId, shapeId, shapeVersion) }
            EditorialValidation.validateBindingDescriptors(authoritativeShape, fields, presentation)
            val validGrant =
                hasMatchingSitemapGrant(
                    deadlineNanos,
                    workspaceId,
                    binding.bindingId,
                    siteId,
                    recordType,
                    authoritativeShape,
                    fields,
                    requireSiteEnabled = false,
                )
            if (!validGrant) pageNotFound("No matching enabled public record grant for sitemap")
            val expectedContent = checkNotNull(pin.ready?.markers?.content)
            val (observedMarker, result) =
                readOnlySnapshot(binding, StoreRole.READER, scope, expectedContent, deadlineNanos) { db ->
                    recordService.readPublishedSitemap(
                        db,
                        binding.schemaName,
                        siteId,
                        recordType,
                        pathPrefix,
                        literalPaths,
                        maxUrls,
                        maxBytes,
                        deadlineNanos,
                        nanoClock,
                    )
                }
            hooks.beforePublicDisclosure()
            val stillValid =
                hasMatchingSitemapGrant(
                    deadlineNanos,
                    workspaceId,
                    binding.bindingId,
                    siteId,
                    recordType,
                    authoritativeShape,
                    fields,
                    requireSiteEnabled,
                )
            if (!stillValid) pageNotFound("Public record grant revoked")
            if (observedMarker == expectedContent && isPinStillValid(pin, deadlineNanos)) {
                checkNotExpired(deadlineNanos)
                return result
            }
            checkDeadline(deadlineNanos)
        }
    }

    /**
     * Checks addressed record existence on a verified read-only content snapshot before mapping/pin preflight
     * (`1351-r2.4`). Returns `null` if the snapshot was stale so the caller can repin within its deadline.
     */
    @Suppress("LongParameterList")
    fun verifyRecordVisible(
        binding: ContentStoreBinding,
        scope: ContinuityScope,
        pin: WorkspaceReadPin,
        siteId: UUID,
        recordType: String,
        recordId: UUID,
        deadlineNanos: Long,
    ): Boolean? {
        val expectedContent = checkNotNull(pin.ready?.markers?.content)
        val (observedMarker, exists) =
            readOnlySnapshot(binding, StoreRole.WRITER, scope, expectedContent, deadlineNanos) { db ->
                EditorialRecordRepository(db, binding.schemaName).recordExists(siteId, recordType, recordId)
            }
        return if (observedMarker == expectedContent && isPinStillValid(pin, deadlineNanos)) exists else null
    }

    fun waitForReadyPrefix(
        scope: ContinuityScope,
        deadlineNanos: Long,
        hooks: EditorialHooks,
    ): WorkspacePrefix {
        while (true) {
            val prefix =
                try {
                    continuity.observe(scope)
                } catch (_: WitnessHeadChangedException) {
                    checkDeadline(deadlineNanos)
                    continue
                }
            when (prefix.state) {
                WorkspacePrefix.State.READY -> {
                    return prefix
                }

                WorkspacePrefix.State.PENDING -> {
                    hooks.onPendingWait()
                    val remaining = deadlineNanos - nanoClock()
                    if (remaining <= 0L) unavailable()
                    val sleepMs = minOf(POLL_MS, ((remaining + NANOS_ROUNDING_PAD) / NANOS_PER_MILLI).coerceAtLeast(1L))
                    Thread.sleep(sleepMs)
                }

                WorkspacePrefix.State.HELD, WorkspacePrefix.State.RETIRED -> {
                    throw DatapipelinesException(PagesErrorCodes.PAGE_RECOVERY_HOLD, "Workspace admission held")
                }

                WorkspacePrefix.State.UNUSED -> {
                    throw DatapipelinesException(PagesErrorCodes.CONTENT_NOT_FOUND, "Workspace has no sites")
                }
            }
        }
    }

    fun resolveSiteBinding(
        deadlineNanos: Long,
        workspaceId: UUID,
        siteId: UUID,
        prefix: WorkspacePrefix,
        requireSiteEnabled: Boolean = false,
    ): ContentStoreBinding {
        val site =
            localBounded(deadlineNanos) { db -> meta.readSite(db, workspaceId, siteId) ?: notFound("Site not found") }
        if (requireSiteEnabled && !site.enabled) pageNotFound("Site is disabled")
        val bound =
            prefix.markers?.content?.store
                ?: throw DatapipelinesException(PagesErrorCodes.PAGE_REQUIREMENT_MISSING, "Workspace has no attached content store")
        if (site.bindingId != bound.bindingId) notFound("Site is not bound to workspace content store")
        return contentStores.activeBindingAt(workspaceId, deadlineNanos)?.takeIf { it.bindingId == bound.bindingId }
            ?: unavailable()
    }

    fun pinBoundSiteAndPrefix(
        scope: ContinuityScope,
        siteId: UUID,
        deadlineNanos: Long,
        hooks: EditorialHooks,
        requireSiteEnabled: Boolean,
    ): Triple<WorkspaceReadPin, WorkspacePrefix, ContentStoreBinding> {
        while (true) {
            tryPinBoundSiteOnce(scope, siteId, deadlineNanos, hooks, requireSiteEnabled)?.let { return it }
            checkDeadline(deadlineNanos)
        }
    }

    private fun tryPinBoundSiteOnce(
        scope: ContinuityScope,
        siteId: UUID,
        deadlineNanos: Long,
        hooks: EditorialHooks,
        requireSiteEnabled: Boolean,
    ): Triple<WorkspaceReadPin, WorkspacePrefix, ContentStoreBinding>? {
        val prefix = waitForReadyPrefix(scope, deadlineNanos, hooks)
        val pin =
            try {
                pinAt(scope.workspaceId, deadlineNanos)
            } catch (_: WitnessHeadChangedException) {
                return null
            } catch (e: DatapipelinesException) {
                if (e.code != PagesErrorCodes.PAGE_UNAVAILABLE || nanoClock() >= deadlineNanos) throw e
                hooks.onPendingWait()
                return null
            }
        if (pin.ready?.head != prefix.position) return null
        val binding = resolveSiteBinding(deadlineNanos, scope.workspaceId, siteId, prefix, requireSiteEnabled)
        return Triple(pin, prefix, binding)
    }

    private fun loadTrustedPreviewMeta(
        deadlineNanos: Long,
        workspaceId: UUID,
        query: RecordBindingQuery,
    ): PreviewMeta =
        localBounded(deadlineNanos) { db ->
            val targetShape = meta.loadReleasedShapeByPin(db, workspaceId, query.shape.pin)
            val activeShape =
                meta.loadActiveEditorShape(db, workspaceId, query.siteId, query.recordType)
                    ?: throw DatapipelinesException(PagesErrorCodes.CONTENT_CONFLICT, "Active editor mapping absent for working preview")
            PreviewMeta(targetShape, activeShape)
        }

    private fun validatePreviewProjection(
        activeShape: EditorialShape,
        trustedQuery: RecordBindingQuery,
    ) {
        EditorialValidation.validateBindingDescriptors(trustedQuery.shape, trustedQuery.fields, presentation)
        if (!EditorialValidation.isWorkingPreviewCompatible(activeShape, trustedQuery.shape, trustedQuery.fields)) {
            throw DatapipelinesException(
                PagesErrorCodes.PAGE_BINDING_INVALID,
                "Working preview projection is incompatible with active editor mapping",
            )
        }
    }

    private fun requirePreviewFlags(
        grant: WorkingPreviewScope,
        previewAuthorized: (WorkingPreviewScope) -> Boolean,
        previewGrantApproved: (WorkingPreviewScope) -> Boolean,
    ) {
        if (!previewAuthorized(grant)) {
            throw DatapipelinesException(EditorialSessionAuthority.AUTH_FORBIDDEN, "Preview unauthorized")
        }
        if (!previewGrantApproved(grant)) {
            pageNotFound("Preview source grant absent")
        }
    }

    private fun requireMatchingPublicGrant(
        deadlineNanos: Long,
        workspaceId: UUID,
        bindingId: UUID,
        query: RecordBindingQuery,
    ) {
        if (!hasMatchingPublicGrant(deadlineNanos, workspaceId, bindingId, query, requireSiteEnabled = false)) {
            pageNotFound("No matching enabled public record grant")
        }
    }

    private fun hasMatchingPublicGrant(
        deadlineNanos: Long,
        workspaceId: UUID,
        bindingId: UUID,
        query: RecordBindingQuery,
        requireSiteEnabled: Boolean,
    ): Boolean =
        localBounded(deadlineNanos) { db ->
            val site = meta.readSite(db, workspaceId, query.siteId) ?: return@localBounded false
            if (requireSiteEnabled && !site.enabled) return@localBounded false
            val grants: List<PublicRecordGrant> = meta.loadRecordGrants(db, workspaceId, query.siteId, query.recordType)
            grants.any {
                it.matches(
                    bindingId,
                    query.siteId,
                    query.recordType,
                    query.shape.pin.shapeId,
                    query.shape.pin.shapeVersion,
                    query.fields,
                    query.shape.pin.digest,
                )
            }
        }

    @Suppress("LongParameterList")
    private fun hasMatchingSitemapGrant(
        deadlineNanos: Long,
        workspaceId: UUID,
        bindingId: UUID,
        siteId: UUID,
        recordType: String,
        authoritativeShape: EditorialShape,
        fields: List<String>,
        requireSiteEnabled: Boolean,
    ): Boolean =
        localBounded(deadlineNanos) { db ->
            val site = meta.readSite(db, workspaceId, siteId) ?: return@localBounded false
            if (requireSiteEnabled && !site.enabled) return@localBounded false
            meta.loadRecordGrants(db, workspaceId, siteId, recordType).any {
                it.matches(
                    bindingId,
                    siteId,
                    recordType,
                    authoritativeShape.pin.shapeId,
                    authoritativeShape.pin.shapeVersion,
                    fields,
                    authoritativeShape.pin.digest,
                )
            }
        }

    @Suppress("TooGenericExceptionCaught")
    private fun <T> readOnlySnapshot(
        binding: ContentStoreBinding,
        role: StoreRole,
        scope: ContinuityScope,
        expected: ContentMarker,
        deadlineNanos: Long,
        work: (Connection) -> T,
    ): Pair<ContentMarker?, T> =
        try {
            contentStores.storePools().withConnection(binding.bindingId, role, remainingMs(deadlineNanos)) { db ->
                executeReadOnlySnapshotTx(db, binding, scope, expected, deadlineNanos, work)
            }
        } catch (failure: Exception) {
            if (EditorialSqlDeadlines.isPgTimeout(failure)) unavailable()
            throw failure
        }

    private fun <T> executeReadOnlySnapshotTx(
        db: Connection,
        binding: ContentStoreBinding,
        scope: ContinuityScope,
        expected: ContentMarker,
        deadlineNanos: Long,
        work: (Connection) -> T,
    ): Pair<ContentMarker?, T> {
        val prevAutoCommit = db.autoCommit
        val prevReadOnly = db.isReadOnly
        val prevIsolation = db.transactionIsolation
        db.autoCommit = false
        db.isReadOnly = true
        db.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
        try {
            if (deadlineNanos != Long.MAX_VALUE) {
                EditorialSqlDeadlines.tighten(db, remainingMs(deadlineNanos))
                checkNotExpired(deadlineNanos)
            }
            val marker = ContentStoreJournal(db, binding.schemaName).observeMarker(scope, expected.store)
            val value = work(db)
            db.rollback()
            return marker to value
        } finally {
            runCatching { db.rollback() }
            runCatching { db.transactionIsolation = prevIsolation }
            runCatching { db.isReadOnly = prevReadOnly }
            runCatching { db.autoCommit = prevAutoCommit }
        }
    }

    private fun loadReferencedShapes(
        workspaceId: UUID,
        pins: Set<Pair<UUID, Int>>,
        deadlineNanos: Long,
    ): Map<Pair<UUID, Int>, EditorialShape> =
        localBounded(deadlineNanos) { db ->
            pins.associateWith { (id, version) -> meta.loadShape(db, workspaceId, id, version) }
        }

    private fun shapeLookup(shapes: Map<Pair<UUID, Int>, EditorialShape>): (UUID, Int) -> EditorialShape =
        { sId, sVer ->
            shapes[sId to sVer] ?: throw DatapipelinesException(PagesErrorCodes.SHAPE_NOT_FOUND, "Shape $sId@$sVer not found")
        }

    fun pinAt(
        workspaceId: UUID,
        deadlineNanos: Long,
    ): WorkspaceReadPin =
        continuity
            .pin(workspaceId) { scope ->
                localBounded(deadlineNanos) { db -> ServingParticipants.captured(db, scope.installationId, scope.workspaceId) }
            }.also { checkNotExpired(deadlineNanos) }

    private fun isPinStillValid(
        pin: WorkspaceReadPin,
        deadlineNanos: Long,
    ): Boolean =
        try {
            pinAt(pin.scope.workspaceId, deadlineNanos) == pin
        } catch (_: WitnessHeadChangedException) {
            false
        } catch (_: DatapipelinesException) {
            false
        }

    private fun authorizeInTx(
        principal: AuthenticatedPrincipal,
        workspaceId: UUID,
        siteId: UUID,
        recordType: String,
    ): ScopedActor =
        checkNotNull(
            transaction.execute {
                sessionAuthority.authorize(principal, workspaceId, siteId, recordType, EditorialCapability.READ, insideTransaction = true)
            },
        )

    private fun requireOperatorDisclosure(
        principal: AuthenticatedPrincipal,
        workspaceId: UUID,
        siteId: UUID,
        recordType: String,
        deadlineNanos: Long,
    ) {
        authorizeInTx(principal, workspaceId, siteId, recordType)
        localBounded(deadlineNanos) { db -> meta.readSite(db, workspaceId, siteId) ?: notFound("Site not found") }
    }

    private fun remainingMs(deadlineNanos: Long): Long {
        val leftNanos = deadlineNanos - nanoClock()
        if (leftNanos <= 0L) unavailable()
        return (leftNanos - 1L) / NANOS_PER_MILLI + 1L
    }

    private fun checkNotExpired(deadlineNanos: Long) {
        if (nanoClock() >= deadlineNanos) unavailable()
    }

    private fun checkDeadline(deadlineNanos: Long) {
        val leftNanos = deadlineNanos - nanoClock()
        if (leftNanos <= 0L) unavailable()
        val sleepMs = minOf(POLL_MS, ((leftNanos + NANOS_ROUNDING_PAD) / NANOS_PER_MILLI).coerceAtLeast(1L))
        Thread.sleep(sleepMs)
    }

    private fun notFound(message: String): Nothing = throw DatapipelinesException(PagesErrorCodes.CONTENT_NOT_FOUND, message)

    private fun pageNotFound(message: String): Nothing = throw DatapipelinesException(PagesErrorCodes.PAGE_NOT_FOUND, message)

    private fun unavailable(): Nothing = throw DatapipelinesException(PagesErrorCodes.PAGE_UNAVAILABLE, "Workspace admission unavailable")

    @Suppress("TooGenericExceptionCaught") // Spring translates SQL failures, preserve unrelated causes.
    private fun <T : Any> localBounded(
        deadlineNanos: Long,
        work: (Connection) -> T,
    ): T =
        try {
            val result =
                transaction.execute {
                    jdbc.execute(
                        ConnectionCallback { db ->
                            EditorialSqlDeadlines.applyTransactionDeadlines(db, remainingMs(deadlineNanos))
                            work(db)
                        },
                    )
                }
            checkNotExpired(deadlineNanos)
            checkNotNull(result)
        } catch (failure: Exception) {
            if (EditorialSqlDeadlines.isPgTimeout(failure)) unavailable()
            throw failure
        }

    companion object {
        private const val POLL_MS = 10L
        private const val NANOS_ROUNDING_PAD = 999_999L
        private const val NANOS_PER_MILLI = 1_000_000L
    }
}

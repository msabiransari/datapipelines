package co.datapipelines.application.pages

import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.pages.ContentMarker
import co.datapipelines.pages.ContentStoreBinding
import co.datapipelines.pages.ContentStoreJournal
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.EditorialCapability
import co.datapipelines.pages.EditorialShape
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentation
import co.datapipelines.pages.PublicRecordGrant
import co.datapipelines.pages.RecordBindingQuery
import co.datapipelines.pages.RecordBindingResult
import co.datapipelines.pages.RecordDetail
import co.datapipelines.pages.RecordListFilter
import co.datapipelines.pages.RecordListPage
import co.datapipelines.pages.RecordService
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
 * under [EditorialRecordService], ensuring zero metadata connections are held during witness or content calls.
 */
@Suppress("LongParameterList")
internal class EditorialReadCoordinator(
    private val continuity: WorkspaceContinuity,
    private val transaction: TransactionOperations,
    private val jdbc: JdbcOperations,
    private val contentStores: SiteContentStoreService,
    private val sessionAuthority: EditorialSessionAuthority,
    private val presentation: PagesPresentation,
    private val recordService: RecordService,
    private val meta: EditorialMetadataQueries,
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
            val actor = sessionAuthority.authorize(principal, workspaceId, siteId, recordType, EditorialCapability.READ)
            val (pin, binding) = pinBoundSite(scope, siteId, deadlineNanos, hooks, requireSiteEnabled = false)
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
            if (observedMarker == expectedContent && isPinStillValid(pin)) {
                sessionAuthority.authorize(principal, workspaceId, siteId, recordType, EditorialCapability.READ)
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
            val actor = sessionAuthority.authorize(principal, workspaceId, siteId, recordType, EditorialCapability.READ)
            val (pin, binding) = pinBoundSite(scope, siteId, deadlineNanos, hooks, requireSiteEnabled = false)
            val shapes = local { db -> meta.loadWorkspaceShapes(db, workspaceId) }
            val expectedContent = checkNotNull(pin.ready?.markers?.content)
            val (observedMarker, detail) =
                readOnlySnapshot(binding, StoreRole.WRITER, scope, expectedContent, deadlineNanos) { db ->
                    recordService.getOperator(actor, db, binding.schemaName, recordId, shapeLookup(shapes), presentation)
                }
            if (observedMarker == expectedContent && isPinStillValid(pin)) {
                sessionAuthority.authorize(principal, workspaceId, siteId, recordType, EditorialCapability.READ)
                return detail
            }
            checkDeadline(deadlineNanos)
        }
    }

    @Suppress("LongParameterList")
    fun readWorkingPreview(
        principal: AuthenticatedPrincipal,
        workspaceId: UUID,
        query: RecordBindingQuery,
        previewAuthorized: () -> Boolean,
        previewGrantApproved: () -> Boolean,
        deadlineNanos: Long,
        hooks: EditorialHooks,
    ): RecordBindingResult {
        val scope = ContinuityScope(continuity.installation, workspaceId)
        while (true) {
            requirePreviewFlags(previewAuthorized, previewGrantApproved)
            val actor = sessionAuthority.authorize(principal, workspaceId, query.siteId, query.recordType, EditorialCapability.READ)
            val (pin, binding) = pinBoundSite(scope, query.siteId, deadlineNanos, hooks, requireSiteEnabled = false)
            requireActiveMappingForPreview(workspaceId, query.siteId, query.recordType)
            val expectedContent = checkNotNull(pin.ready?.markers?.content)
            val (observedMarker, result) =
                readOnlySnapshot(binding, StoreRole.WRITER, scope, expectedContent, deadlineNanos) { db ->
                    recordService.readWorkingPreview(actor, db, binding.schemaName, query, presentation)
                }
            val consistent = observedMarker == expectedContent && isPinStillValid(pin)
            if (consistent && previewAuthorized() && previewGrantApproved()) {
                sessionAuthority.authorize(principal, workspaceId, query.siteId, query.recordType, EditorialCapability.READ)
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
            val (pin, binding) = pinBoundSite(scope, query.siteId, deadlineNanos, hooks, requireSiteEnabled)
            requireMatchingPublicGrant(workspaceId, binding.bindingId, query)
            val expectedContent = checkNotNull(pin.ready?.markers?.content)
            val (observedMarker, result) =
                readOnlySnapshot(binding, StoreRole.READER, scope, expectedContent, deadlineNanos) { db ->
                    recordService.readPublished(db, binding.schemaName, query, presentation)
                }
            hooks.beforePublicDisclosure()
            val grantStillValid = hasMatchingPublicGrant(workspaceId, binding.bindingId, query, requireSiteEnabled)
            if (!grantStillValid) {
                throw DatapipelinesException(PagesErrorCodes.PAGE_NOT_FOUND, "Public record grant revoked or site disabled")
            }
            if (observedMarker == expectedContent && isPinStillValid(pin)) return result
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
            val (pin, binding) = pinBoundSite(scope, siteId, deadlineNanos, hooks, requireSiteEnabled)
            if (!hasMatchingSitemapGrant(workspaceId, binding.bindingId, siteId, recordType, shapeId, shapeVersion, fields, false)) {
                throw DatapipelinesException(PagesErrorCodes.PAGE_NOT_FOUND, "No matching enabled public record grant for sitemap")
            }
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
                    )
                }
            val stillValid =
                hasMatchingSitemapGrant(
                    workspaceId,
                    binding.bindingId,
                    siteId,
                    recordType,
                    shapeId,
                    shapeVersion,
                    fields,
                    requireSiteEnabled,
                )
            if (!stillValid) throw DatapipelinesException(PagesErrorCodes.PAGE_NOT_FOUND, "Public record grant revoked")
            if (observedMarker == expectedContent && isPinStillValid(pin)) return result
            checkDeadline(deadlineNanos)
        }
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
                    if (System.nanoTime() >= deadlineNanos) unavailable()
                    Thread.sleep(POLL_MS)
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
        workspaceId: UUID,
        siteId: UUID,
        prefix: WorkspacePrefix,
        requireSiteEnabled: Boolean = false,
    ): ContentStoreBinding {
        val site =
            localOrNull { db -> meta.readSite(db, workspaceId, siteId) }
                ?: notFound("Site not found")
        if (requireSiteEnabled && !site.enabled) pageNotFound("Site is disabled")
        val bound =
            prefix.markers?.content?.store
                ?: throw DatapipelinesException(PagesErrorCodes.PAGE_REQUIREMENT_MISSING, "Workspace has no attached content store")
        if (site.bindingId != bound.bindingId) notFound("Site is not bound to workspace content store")
        return contentStores.activeBinding(workspaceId)?.takeIf { it.bindingId == bound.bindingId }
            ?: unavailable()
    }

    private fun pinBoundSite(
        scope: ContinuityScope,
        siteId: UUID,
        deadlineNanos: Long,
        hooks: EditorialHooks,
        requireSiteEnabled: Boolean,
    ): Pair<WorkspaceReadPin, ContentStoreBinding> {
        while (true) {
            val prefix = waitForReadyPrefix(scope, deadlineNanos, hooks)
            val pin =
                try {
                    continuity.pin(scope.workspaceId)
                } catch (_: WitnessHeadChangedException) {
                    checkDeadline(deadlineNanos)
                    continue
                }
            val binding = resolveSiteBinding(scope.workspaceId, siteId, prefix, requireSiteEnabled)
            return pin to binding
        }
    }

    private fun requirePreviewFlags(
        previewAuthorized: () -> Boolean,
        previewGrantApproved: () -> Boolean,
    ) {
        if (!previewAuthorized()) {
            throw DatapipelinesException(EditorialSessionAuthority.AUTH_FORBIDDEN, "Preview unauthorized")
        }
        if (!previewGrantApproved()) {
            pageNotFound("Preview source grant absent")
        }
    }

    private fun requireActiveMappingForPreview(
        workspaceId: UUID,
        siteId: UUID,
        recordType: String,
    ) {
        val pin = localOrNull { db -> meta.readEditorShapePin(db, workspaceId, siteId, recordType) }
        if (pin == null) {
            throw DatapipelinesException(PagesErrorCodes.CONTENT_CONFLICT, "Active editor mapping absent for working preview")
        }
    }

    private fun requireMatchingPublicGrant(
        workspaceId: UUID,
        bindingId: UUID,
        query: RecordBindingQuery,
    ) {
        if (!hasMatchingPublicGrant(workspaceId, bindingId, query, requireSiteEnabled = false)) {
            pageNotFound("No matching enabled public record grant")
        }
    }

    private fun hasMatchingPublicGrant(
        workspaceId: UUID,
        bindingId: UUID,
        query: RecordBindingQuery,
        requireSiteEnabled: Boolean,
    ): Boolean =
        local { db ->
            val site = meta.readSite(db, workspaceId, query.siteId) ?: return@local false
            if (requireSiteEnabled && !site.enabled) return@local false
            val grants: List<PublicRecordGrant> = meta.loadRecordGrants(db, workspaceId, query.siteId, query.recordType)
            grants.any {
                it.matches(bindingId, query.siteId, query.recordType, query.shape.pin.shapeId, query.shape.pin.shapeVersion, query.fields)
            }
        }

    @Suppress("LongParameterList")
    private fun hasMatchingSitemapGrant(
        workspaceId: UUID,
        bindingId: UUID,
        siteId: UUID,
        recordType: String,
        shapeId: UUID,
        shapeVersion: Int,
        fields: List<String>,
        requireSiteEnabled: Boolean,
    ): Boolean =
        local { db ->
            val site = meta.readSite(db, workspaceId, siteId) ?: return@local false
            if (requireSiteEnabled && !site.enabled) return@local false
            meta.loadRecordGrants(db, workspaceId, siteId, recordType).any {
                it.matches(bindingId, siteId, recordType, shapeId, shapeVersion, fields)
            }
        }

    private fun <T> readOnlySnapshot(
        binding: ContentStoreBinding,
        role: StoreRole,
        scope: ContinuityScope,
        expected: ContentMarker,
        deadlineNanos: Long,
        work: (Connection) -> T,
    ): Pair<ContentMarker?, T> =
        contentStores.storePools().withConnection(binding.bindingId, role, remainingMs(deadlineNanos)) { db ->
            val prevAutoCommit = db.autoCommit
            val prevReadOnly = db.isReadOnly
            val prevIsolation = db.transactionIsolation
            db.autoCommit = false
            db.isReadOnly = true
            db.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
            try {
                val marker = ContentStoreJournal(db, binding.schemaName).observeMarker(scope, expected.store)
                val value = work(db)
                db.rollback()
                marker to value
            } finally {
                runCatching { db.rollback() }
                runCatching { db.transactionIsolation = prevIsolation }
                runCatching { db.isReadOnly = prevReadOnly }
                runCatching { db.autoCommit = prevAutoCommit }
            }
        }

    private fun shapeLookup(shapes: Map<Pair<UUID, Int>, EditorialShape>): (UUID, Int) -> EditorialShape =
        { sId, sVer ->
            shapes[sId to sVer] ?: throw DatapipelinesException(PagesErrorCodes.SHAPE_NOT_FOUND, "Shape $sId@$sVer not found")
        }

    private fun isPinStillValid(pin: WorkspaceReadPin): Boolean =
        try {
            continuity.revalidate(pin)
            true
        } catch (_: WitnessHeadChangedException) {
            false
        } catch (_: DatapipelinesException) {
            false
        }

    private fun remainingMs(deadlineNanos: Long): Long {
        val left = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
        if (left <= 0L) unavailable()
        return left
    }

    private fun checkDeadline(deadlineNanos: Long) {
        if (System.nanoTime() >= deadlineNanos) unavailable()
        Thread.sleep(POLL_MS)
    }

    private fun notFound(message: String): Nothing = throw DatapipelinesException(PagesErrorCodes.CONTENT_NOT_FOUND, message)

    private fun pageNotFound(message: String): Nothing = throw DatapipelinesException(PagesErrorCodes.PAGE_NOT_FOUND, message)

    private fun unavailable(): Nothing = throw DatapipelinesException(PagesErrorCodes.PAGE_UNAVAILABLE, "Workspace admission unavailable")

    private fun <T : Any> local(work: (Connection) -> T): T =
        checkNotNull(transaction.execute { checkNotNull(jdbc.execute(ConnectionCallback(work))) })

    private fun <T> localOrNull(work: (Connection) -> T?): T? = transaction.execute { jdbc.execute(ConnectionCallback(work)) }

    companion object {
        private const val POLL_MS = 10L
    }
}

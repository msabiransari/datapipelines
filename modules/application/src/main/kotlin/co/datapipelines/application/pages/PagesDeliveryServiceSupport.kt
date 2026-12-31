package co.datapipelines.application.pages

import co.datapipelines.pages.BindingValues
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.ContentStoreBusyException
import co.datapipelines.pages.EditorialLimits
import co.datapipelines.pages.EditorialShape
import co.datapipelines.pages.LimitSetting
import co.datapipelines.pages.LiveQueryValidationResult
import co.datapipelines.pages.PageBindingCatalog
import co.datapipelines.pages.PageNavigation
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentation
import co.datapipelines.pages.PagesSourceDescriptors
import co.datapipelines.pages.PagesValue
import co.datapipelines.pages.PreviewRecordsMode
import co.datapipelines.pages.PreviewSnapshot
import co.datapipelines.pages.ReadPurpose
import co.datapipelines.pages.RecordBindingDescriptor
import co.datapipelines.pages.RecordBindingQuery
import co.datapipelines.pages.RecordShapePin
import co.datapipelines.pages.RenderResult
import co.datapipelines.typesystem.DatapipelinesException
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Cohesive helpers for [PagesDeliveryService]: exposure-grant source lookup, editorial record binding
 * delegation, binding-order grouping, and bundled-logo active-site verification (#1353).
 */
internal object PagesDeliveryServiceSupport {
    private const val COL_FIRST = 1
    private const val HTTP_BAD_REQUEST = 400
    private const val HTTP_NOT_FOUND = 404
    private const val HTTP_CONTENT_TOO_LARGE = 413
    private const val HTTP_TOO_MANY_REQUESTS = 429
    private const val HTTP_INTERNAL_SERVER_ERROR = 500
    private const val HTTP_SERVICE_UNAVAILABLE = 503
    private val JSON_MAPPER = ObjectMapper()

    internal sealed interface FragmentTarget {
        data object FullPage : FragmentTarget

        data object StaticComponent : FragmentTarget

        data class BoundComponent(
            val bindingId: String,
        ) : FragmentTarget

        data object UnknownComponent : FragmentTarget
    }

    internal fun resolveFragmentTarget(
        compiled: CompileResult.Compiled,
        fragmentInstance: String?,
    ): FragmentTarget {
        if (fragmentInstance == null) return FragmentTarget.FullPage
        val component =
            compiled.plan
                ?.components
                ?.firstOrNull { it.instanceId == fragmentInstance }
                ?: return FragmentTarget.UnknownComponent
        val bindingId = component.bindingId ?: return FragmentTarget.StaticComponent
        return FragmentTarget.BoundComponent(bindingId)
    }

    internal fun previewNavigation(
        snapshot: PreviewSnapshot,
        rawQuery: Map<String, List<String>>,
        validQuery: LiveQueryValidationResult.Valid,
    ): PageNavigation {
        val scope = snapshot.scopePath
        val flatQuery =
            rawQuery
                .filterKeys { !it.startsWith("p_") }
                .entries
                .associate { (k, v) -> k to v.firstOrNull().orEmpty() }
        return PageNavigation(
            pageId = snapshot.pageId.toString(),
            version = snapshot.pageVersion,
            path = scope,
            query = flatQuery,
            positions = validQuery.pages,
            assetBase = scope,
            canonicalUrl = null,
            detail = snapshot.detail,
        )
    }

    internal fun mapRenderResult(result: RenderResult): PagesDeliveryOutcome =
        when (result) {
            is RenderResult.Html -> {
                PagesDeliveryOutcome.Html(result.body, result.metadata.contentType, result.metadata.cacheControl)
            }

            RenderResult.Overflow -> {
                PagesDeliveryOutcome.Refused(
                    HTTP_CONTENT_TOO_LARGE,
                    PagesErrorCodes.PAGE_LIMIT_EXCEEDED,
                    setting = RenderResult.Overflow.setting,
                )
            }

            is RenderResult.InvalidAsset -> {
                PagesDeliveryOutcome.Refused(HTTP_BAD_REQUEST, PagesErrorCodes.PAGE_INVALID_ASSET)
            }

            is RenderResult.ValueRejected -> {
                PagesDeliveryOutcome.Refused(HTTP_INTERNAL_SERVER_ERROR, PagesErrorCodes.PAGE_BINDING_INVALID)
            }
        }

    internal fun buildCanonicalPath(
        path: String,
        query: Map<String, List<String>>,
    ): String {
        if (query.isEmpty()) return path
        val encoded =
            query.entries
                .sortedBy { it.key }
                .flatMap { (k, vals) -> vals.map { "$k=$it" } }
                .joinToString("&")
        return if (encoded.isEmpty()) path else "$path?$encoded"
    }

    internal fun renderSitemapXml(
        urls: List<String>,
        maxBytes: Long,
    ): ByteArray? {
        val header = """<?xml version="1.0" encoding="UTF-8"?><urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">"""
        val footer = "</urlset>"
        val sb = StringBuilder(header)
        for (url in urls) {
            val escaped = escapeXml(url)
            val entry = "<url><loc>$escaped</loc></url>"
            if ((sb.length + entry.length + footer.length).toLong() > maxBytes) return null
            sb.append(entry)
        }
        sb.append(footer)
        val bytes = sb.toString().toByteArray(Charsets.UTF_8)
        return if (bytes.size.toLong() <= maxBytes) bytes else null
    }

    internal fun escapeXml(raw: String): String =
        raw
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")

    @Suppress("LongParameterList", "ReturnCount")
    internal fun readPipelineBatch(
        coordinator: PagesReadCoordinator,
        presentation: PagesPresentation,
        readLimits: PagesReadLimits,
        workspaceId: UUID,
        siteId: UUID,
        compiled: CompileResult.Compiled,
        validQuery: LiveQueryValidationResult.Valid,
        purpose: ReadPurpose,
        fragmentBindingId: String?,
        selectedBindingIds: Set<String>?,
        deadline: Long,
        remainingProjectedBytes: AtomicLong,
        merged: MutableMap<String, BindingValues>,
        approvedSources: Map<String, UUID>,
    ): PagesDeliveryOutcome.Refused? {
        val result =
            coordinator.read(
                PagesLiveReadRequest(
                    workspaceId = workspaceId,
                    site = siteId.toString(),
                    purpose = purpose,
                    compiled = compiled,
                    presentation = presentation,
                    approvedSources = approvedSources,
                    parameterValues = validQuery.parameters,
                    pageNumbers = validQuery.pages,
                    fragmentBindingId = fragmentBindingId,
                    limits = readLimits,
                    deadlineNanos = deadline,
                    remainingProjectedBytes = remainingProjectedBytes,
                    selectedBindingIds = selectedBindingIds,
                ),
            )
        if (result is PagesCoordinatorReadResult.Refused) {
            val setting =
                if (result.wholeReadFailure is PagesWholeReadFailure.ProjectedBytesExceeded) {
                    LimitSetting.MAX_PROJECTED_BYTES.key
                } else {
                    null
                }
            return PagesDeliveryOutcome.Refused(
                status = result.status,
                code = result.code,
                retryAfterSeconds = result.retryAfterSeconds,
                setting = setting,
                correlationId = result.correlationId,
            )
        }
        for ((bindingId, outcome) in (result as PagesCoordinatorReadResult.Success).bindings) {
            merged[bindingId] =
                when (outcome) {
                    is PagesBindingReadOutcome.Rows -> BindingValues.Rows(outcome.rows, outcome.hasNextPage)
                    is PagesBindingReadOutcome.OptionalUnavailable -> BindingValues.Unavailable
                    is PagesBindingReadOutcome.MissingDetail -> BindingValues.Rows(emptyList(), false)
                }
        }
        return null
    }

    internal fun isCustomerRouteDisclosureActive(
        jdbc: JdbcOperations,
        workspaceId: UUID,
        siteId: UUID,
        pageId: UUID,
        version: Int,
        metadata: PagesMetadataRead,
    ): Boolean =
        metadata.execute(
            jdbc,
            ConnectionCallback { db ->
                db
                    .prepareStatement(
                        """
                        SELECT 1 FROM site_routes r
                          JOIN sites s ON s.id = r.site_id AND s.workspace_id = r.workspace_id
                          JOIN workspaces w ON w.id = s.workspace_id
                         WHERE r.workspace_id = ? AND r.site_id = ? AND r.page_id = ?
                           AND r.exposed_version = ? AND r.active AND s.enabled AND NOT w.is_deleted AND w.deactivated_at IS NULL
                        """.trimIndent(),
                    ).use { st ->
                        var idx = 1
                        st.setObject(idx++, workspaceId)
                        st.setObject(idx++, siteId)
                        st.setObject(idx++, pageId)
                        st.setInt(idx, version)
                        st.executeQuery().use { it.next() }
                    }
            },
        ) == true

    internal sealed interface BindingBatch {
        data class Pipelines(
            val ids: Set<String>,
        ) : BindingBatch

        data class Records(
            val descriptors: List<RecordBindingDescriptor>,
        ) : BindingBatch
    }

    internal fun planBindingBatches(
        catalog: PageBindingCatalog?,
        fragmentBindingId: String?,
    ): List<BindingBatch> {
        if (catalog == null) return emptyList()
        val pipelineIds = catalog.pipelineBindings.map { it.id }.toSet()
        val recordsById = catalog.recordBindings.associateBy { it.id }
        val ordered =
            if (fragmentBindingId != null) {
                listOf(fragmentBindingId).filter { it in pipelineIds || it in recordsById }
            } else {
                catalog.bindingOrder.filter { it in pipelineIds || it in recordsById }
            }
        val batches = mutableListOf<BindingBatch>()
        val pendingPipelines = linkedSetOf<String>()
        val pendingRecords = mutableListOf<RecordBindingDescriptor>()

        fun flushPipelines() {
            if (pendingPipelines.isNotEmpty()) {
                batches += BindingBatch.Pipelines(pendingPipelines.toSet())
                pendingPipelines.clear()
            }
        }

        fun flushRecords() {
            if (pendingRecords.isNotEmpty()) {
                batches += BindingBatch.Records(pendingRecords.toList())
                pendingRecords.clear()
            }
        }
        for (id in ordered) {
            if (id in pipelineIds) {
                flushRecords()
                pendingPipelines += id
            } else {
                recordsById[id]?.let {
                    flushPipelines()
                    pendingRecords += it
                }
            }
        }
        flushPipelines()
        flushRecords()
        return batches
    }

    fun loadBundledLogoIfActive(
        db: Connection,
        siteId: UUID,
        assetHash: String,
    ): VerifiedSiteAsset? {
        val bundled = Pages.bundledLogoPng(assetHash) ?: return null
        val activeSql =
            """
            SELECT 1
              FROM sites s
              JOIN workspaces w ON w.id = s.workspace_id
             WHERE s.id = ? AND s.enabled AND NOT w.is_deleted AND w.deactivated_at IS NULL
            """.trimIndent()
        return db.prepareStatement(activeSql).use { st ->
            st.setObject(COL_FIRST, siteId)
            st.executeQuery().use { rs ->
                if (rs.next()) VerifiedSiteAsset("image/png", bundled, assetHash) else null
            }
        }
    }

    fun loadApprovedPipelineSources(
        jdbc: JdbcOperations,
        workspaceId: UUID,
        siteId: UUID,
        metadata: PagesMetadataRead = PagesMetadataRead(Long.MAX_VALUE, System::nanoTime),
    ): Map<String, UUID> =
        metadata
            .execute(
                jdbc,
                ConnectionCallback { db ->
                    val sql =
                        """
                        SELECT sources_json::text
                          FROM site_exposure_grants
                         WHERE workspace_id = ? AND site_id = ? AND enabled = true AND binding_id IS NULL
                         ORDER BY grant_id
                        """.trimIndent()
                    val approved = linkedMapOf<String, UUID>()
                    db.prepareStatement(sql).use { st ->
                        st.setObject(1, workspaceId)
                        st.setObject(2, siteId)
                        st.executeQuery().use { rs ->
                            while (rs.next()) {
                                parsePipelineSourcesJson(rs.getString(COL_FIRST), approved)
                            }
                        }
                    }
                    approved
                },
            ).orEmpty()

    private fun parsePipelineSourcesJson(
        rawJson: String?,
        out: MutableMap<String, UUID>,
    ) {
        if (rawJson.isNullOrBlank()) return
        val node = runCatching { JSON_MAPPER.readTree(rawJson) }.getOrNull() ?: return
        if (node.isObject) {
            for ((name, value) in node.properties()) {
                val uuid = value.takeIf { it.isTextual }?.asText()?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                if (name.isNotBlank() && uuid != null) out[name] = uuid
            }
        } else if (node.isArray) {
            for (item in node) {
                val name = (item.get("name") ?: item.get("datasource"))?.takeIf { it.isTextual }?.asText()
                val inc = item.get("incarnation_id")?.takeIf { it.isTextual }?.asText()
                val uuid = inc?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                if (!name.isNullOrBlank() && uuid != null) out[name] = uuid
            }
        }
    }

    @Suppress("LongParameterList", "ReturnCount")
    fun loadRecordBindingValues(
        jdbc: JdbcOperations,
        editorialRecords: EditorialRecordService?,
        readLimits: PagesReadLimits,
        workspaceId: UUID,
        siteId: UUID,
        compiled: CompileResult.Compiled,
        validQuery: LiveQueryValidationResult.Valid,
        purpose: ReadPurpose,
        fragmentBindingId: String?,
        out: MutableMap<String, BindingValues>,
        deadlineNanos: Long = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(readLimits.deadlineMs),
        remainingProjectedBytes: AtomicLong = AtomicLong(readLimits.maxProjectedBytes),
        nanoClock: () -> Long = System::nanoTime,
        selectedTargets: List<RecordBindingDescriptor>? = null,
        recordsMode: PreviewRecordsMode = PreviewRecordsMode.PUBLISHED,
        workingPrincipal: co.datapipelines.auth.AuthenticatedPrincipal? = null,
        workingPreviewAuthorized: (WorkingPreviewScope) -> Boolean = { false },
        workingPreviewGrantApproved: (WorkingPreviewScope) -> Boolean = { false },
    ): PagesDeliveryOutcome.Refused? {
        val targets =
            selectedTargets ?: run {
                val catalog = PagesSourceDescriptors.from(compiled) ?: return null
                if (fragmentBindingId == null) {
                    catalog.recordBindings
                } else {
                    catalog.recordBindings.filter { it.id == fragmentBindingId }
                }
            }
        if (targets.isEmpty()) return null
        val service = editorialRecords ?: return PagesDeliveryOutcome.Refused(HTTP_SERVICE_UNAVAILABLE, PagesErrorCodes.PAGE_UNAVAILABLE)
        for (binding in targets) {
            val failure =
                readSingleRecordBinding(
                    jdbc = jdbc,
                    service = service,
                    readLimits = readLimits,
                    workspaceId = workspaceId,
                    siteId = siteId,
                    binding = binding,
                    validQuery = validQuery,
                    purpose = purpose,
                    out = out,
                    deadlineNanos = deadlineNanos,
                    remainingProjectedBytes = remainingProjectedBytes,
                    nanoClock = nanoClock,
                    recordsMode = recordsMode,
                    workingPrincipal = workingPrincipal,
                    workingPreviewAuthorized = workingPreviewAuthorized,
                    workingPreviewGrantApproved = workingPreviewGrantApproved,
                )
            if (failure != null) return failure
        }
        return null
    }

    @Suppress("LongParameterList", "ReturnCount")
    internal fun readSingleRecordBinding(
        jdbc: JdbcOperations,
        service: EditorialRecordService,
        readLimits: PagesReadLimits,
        workspaceId: UUID,
        siteId: UUID,
        binding: RecordBindingDescriptor,
        validQuery: LiveQueryValidationResult.Valid,
        purpose: ReadPurpose,
        out: MutableMap<String, BindingValues>,
        deadlineNanos: Long = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(readLimits.deadlineMs),
        remainingProjectedBytes: AtomicLong = AtomicLong(readLimits.maxProjectedBytes),
        nanoClock: () -> Long = System::nanoTime,
        recordsMode: PreviewRecordsMode = PreviewRecordsMode.PUBLISHED,
        workingPrincipal: co.datapipelines.auth.AuthenticatedPrincipal? = null,
        workingPreviewAuthorized: (WorkingPreviewScope) -> Boolean = { false },
        workingPreviewGrantApproved: (WorkingPreviewScope) -> Boolean = { false },
    ): PagesDeliveryOutcome.Refused? {
        if (nanoClock() >= deadlineNanos) {
            return PagesDeliveryOutcome.Refused(HTTP_SERVICE_UNAVAILABLE, PagesErrorCodes.PAGE_UNAVAILABLE)
        }
        val remainingBudget = remainingProjectedBytes.get()
        if (remainingBudget < 0L) {
            return projectedBudgetExceeded()
        }
        val shapeId =
            resolveShapeId(jdbc, workspaceId, binding.shapePin.name, PagesMetadataRead(deadlineNanos, nanoClock))
                ?: return PagesDeliveryOutcome.Refused(HTTP_NOT_FOUND, PagesErrorCodes.PAGE_NOT_FOUND)
        val query = buildRecordBindingQuery(shapeId, siteId, binding, validQuery, readLimits, remainingBudget)
        return executeRecordBindingRead(
            service,
            workspaceId,
            query,
            binding,
            readLimits,
            purpose,
            deadlineNanos,
            remainingProjectedBytes,
            nanoClock,
            out,
            recordsMode,
            workingPrincipal,
            workingPreviewAuthorized,
            workingPreviewGrantApproved,
        )
    }

    @Suppress("LongParameterList")
    private fun buildRecordBindingQuery(
        shapeId: UUID,
        siteId: UUID,
        binding: RecordBindingDescriptor,
        validQuery: LiveQueryValidationResult.Valid,
        readLimits: PagesReadLimits,
        remainingBudget: Long,
    ): RecordBindingQuery {
        val pin = RecordShapePin(shapeId, binding.shapePin.version, binding.shapePin.name, binding.shapePin.digest)
        val fieldIds = binding.publicFields.map { it.id }
        val shape = EditorialShape(pin, binding.publicFields, fieldIds, fieldIds)
        val slug = binding.slugParameter?.let { (validQuery.parameters[it] as? PagesValue.Text)?.value }
        return RecordBindingQuery(
            siteId = siteId,
            recordType = binding.recordType,
            shape = shape,
            fields = fieldIds,
            many = binding.many,
            required = binding.required,
            pageSize = binding.pageSize,
            page = validQuery.pages[binding.id] ?: 1,
            slug = slug,
            maxRows = readLimits.maxRows.coerceIn(1, EditorialLimits.MAX_ROWS),
            maxSourceBytes = readLimits.maxSourceBytes,
            maxProjectedBytes = remainingBudget,
        )
    }

    @Suppress("LongParameterList", "ReturnCount")
    private fun executeRecordBindingRead(
        service: EditorialRecordService,
        workspaceId: UUID,
        query: RecordBindingQuery,
        binding: RecordBindingDescriptor,
        readLimits: PagesReadLimits,
        purpose: ReadPurpose,
        deadlineNanos: Long,
        remainingProjectedBytes: AtomicLong,
        nanoClock: () -> Long,
        out: MutableMap<String, BindingValues>,
        recordsMode: PreviewRecordsMode = PreviewRecordsMode.PUBLISHED,
        workingPrincipal: co.datapipelines.auth.AuthenticatedPrincipal? = null,
        workingPreviewAuthorized: (WorkingPreviewScope) -> Boolean = { false },
        workingPreviewGrantApproved: (WorkingPreviewScope) -> Boolean = { false },
    ): PagesDeliveryOutcome.Refused? =
        try {
            val res =
                if (purpose == ReadPurpose.PREVIEW && recordsMode == PreviewRecordsMode.WORKING) {
                    val principal =
                        workingPrincipal
                            ?: return PagesDeliveryOutcome.Refused(HTTP_NOT_FOUND, PagesErrorCodes.PAGE_NOT_FOUND)
                    service.readWorkingPreview(
                        principal = principal,
                        workspaceId = workspaceId,
                        query = query,
                        previewAuthorized = workingPreviewAuthorized,
                        previewGrantApproved = workingPreviewGrantApproved,
                        deadlineMs = readLimits.deadlineMs,
                        deadlineNanos = deadlineNanos,
                    )
                } else {
                    service.readPublicBinding(
                        workspaceId = workspaceId,
                        query = query,
                        requireSiteEnabled = purpose == ReadPurpose.SITE_READ,
                        deadlineMs = readLimits.deadlineMs,
                        deadlineNanos = deadlineNanos,
                    )
                }
            if (nanoClock() >= deadlineNanos) {
                PagesDeliveryOutcome.Refused(HTTP_SERVICE_UNAVAILABLE, PagesErrorCodes.PAGE_UNAVAILABLE)
            } else if (remainingProjectedBytes.addAndGet(-res.projectedBytes) < 0L) {
                projectedBudgetExceeded()
            } else {
                out[binding.id] =
                    if (res.optionalBindingFailed) {
                        BindingValues.Unavailable
                    } else {
                        BindingValues.Rows(res.rows.map { it.values }, res.hasNext)
                    }
                null
            }
        } catch (busy: ContentStoreBusyException) {
            PagesDeliveryOutcome.Refused(
                HTTP_TOO_MANY_REQUESTS,
                PagesErrorCodes.PAGE_BUSY,
                retryAfterSeconds = busy.retryAfterSeconds.toInt().coerceAtLeast(1),
            )
        } catch (ex: DatapipelinesException) {
            mapRecordBindingException(ex, binding, deadlineNanos, remainingProjectedBytes, nanoClock, out)
        }

    @Suppress("LongParameterList", "ReturnCount")
    private fun mapRecordBindingException(
        ex: DatapipelinesException,
        binding: RecordBindingDescriptor,
        deadlineNanos: Long,
        remainingProjectedBytes: AtomicLong,
        nanoClock: () -> Long,
        out: MutableMap<String, BindingValues>,
    ): PagesDeliveryOutcome.Refused? {
        if (ex.code == PagesErrorCodes.PAGE_LIMIT_EXCEEDED) {
            val setting = (ex.details["setting"] as? String) ?: LimitSetting.MAX_PROJECTED_BYTES.key
            return PagesDeliveryOutcome.Refused(HTTP_CONTENT_TOO_LARGE, PagesErrorCodes.PAGE_LIMIT_EXCEEDED, setting = setting)
        }
        if (ex.code == PagesErrorCodes.CONTENT_NOT_FOUND && !binding.required && !binding.many) {
            out[binding.id] = BindingValues.Rows(emptyList(), false)
            return null
        }
        val consumed =
            if (ex.code == PagesErrorCodes.PAGE_BINDING_INVALID) {
                (ex.details["projected_bytes"] as? Number)?.toLong()?.coerceAtLeast(0L) ?: 0L
            } else {
                0L
            }
        if (remainingProjectedBytes.addAndGet(-consumed) < 0L) return projectedBudgetExceeded()
        val canDegradeOptional =
            !binding.required &&
                ex.code == PagesErrorCodes.PAGE_BINDING_INVALID &&
                nanoClock() < deadlineNanos &&
                remainingProjectedBytes.get() >= 0L
        if (canDegradeOptional) {
            out[binding.id] = BindingValues.Unavailable
            return null
        }
        return PagesDeliveryOutcome.Refused(PagesErrorCodes.status(ex.code), ex.code)
    }

    private fun projectedBudgetExceeded(): PagesDeliveryOutcome.Refused =
        PagesDeliveryOutcome.Refused(
            HTTP_CONTENT_TOO_LARGE,
            PagesErrorCodes.PAGE_LIMIT_EXCEEDED,
            setting = LimitSetting.MAX_PROJECTED_BYTES.key,
        )

    private fun resolveShapeId(
        jdbc: JdbcOperations,
        workspaceId: UUID,
        shapeName: String,
        metadata: PagesMetadataRead,
    ): UUID? =
        metadata.execute(
            jdbc,
            ConnectionCallback { db ->
                db.prepareStatement("SELECT id FROM shapes WHERE workspace_id = ? AND name = ?").use { st ->
                    st.setObject(1, workspaceId)
                    st.setString(2, shapeName)
                    st.executeQuery().use { rs -> if (rs.next()) rs.getObject(COL_FIRST, UUID::class.java) else null }
                }
            },
        )
}

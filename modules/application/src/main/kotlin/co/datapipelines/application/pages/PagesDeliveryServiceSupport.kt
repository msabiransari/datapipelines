package co.datapipelines.application.pages

import co.datapipelines.pages.BindingValues
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.EditorialLimits
import co.datapipelines.pages.EditorialShape
import co.datapipelines.pages.LiveQueryValidationResult
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesSourceDescriptors
import co.datapipelines.pages.PagesValue
import co.datapipelines.pages.ReadPurpose
import co.datapipelines.pages.RecordBindingDescriptor
import co.datapipelines.pages.RecordBindingQuery
import co.datapipelines.pages.RecordShapePin
import co.datapipelines.typesystem.DatapipelinesException
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import java.sql.Connection
import java.util.UUID

/**
 * Cohesive helpers for [PagesDeliveryService]: exposure-grant source lookup, editorial record binding
 * delegation, and bundled-logo active-site verification (#1353).
 */
internal object PagesDeliveryServiceSupport {
    private const val COL_FIRST = 1
    private const val HTTP_NOT_FOUND = 404
    private const val HTTP_SERVICE_UNAVAILABLE = 503
    private val JSON_MAPPER = ObjectMapper()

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
    ): Map<String, UUID> =
        jdbc
            .execute(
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
    ): PagesDeliveryOutcome.Refused? {
        val catalog = PagesSourceDescriptors.from(compiled) ?: return null
        val targets =
            if (fragmentBindingId == null) {
                catalog.recordBindings
            } else {
                catalog.recordBindings.filter { it.id == fragmentBindingId }
            }
        if (targets.isEmpty()) return null
        val service = editorialRecords ?: return PagesDeliveryOutcome.Refused(HTTP_SERVICE_UNAVAILABLE, PagesErrorCodes.PAGE_UNAVAILABLE)
        for (binding in targets) {
            val failure = readSingleRecordBinding(jdbc, service, readLimits, workspaceId, siteId, binding, validQuery, purpose, out)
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
    ): PagesDeliveryOutcome.Refused? {
        val shapeId =
            resolveShapeId(jdbc, workspaceId, binding.shapePin.name)
                ?: return PagesDeliveryOutcome.Refused(HTTP_NOT_FOUND, PagesErrorCodes.PAGE_NOT_FOUND)
        val pin = RecordShapePin(shapeId, binding.shapePin.version, binding.shapePin.name, binding.shapePin.digest)
        val fieldIds = binding.publicFields.map { it.id }
        val shape = EditorialShape(pin, binding.publicFields, fieldIds, fieldIds)
        val slug = binding.slugParameter?.let { (validQuery.parameters[it] as? PagesValue.Text)?.value }
        val query =
            RecordBindingQuery(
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
                maxProjectedBytes = readLimits.maxProjectedBytes,
            )
        return try {
            val res =
                service.readPublicBinding(
                    workspaceId = workspaceId,
                    query = query,
                    requireSiteEnabled = purpose == ReadPurpose.SITE_READ,
                    deadlineMs = readLimits.deadlineMs,
                )
            out[binding.id] =
                if (res.optionalBindingFailed) {
                    BindingValues.Unavailable
                } else {
                    BindingValues.Rows(res.rows.map { it.values }, res.hasNext)
                }
            null
        } catch (ex: DatapipelinesException) {
            PagesDeliveryOutcome.Refused(PagesErrorCodes.status(ex.code), ex.code)
        }
    }

    private fun resolveShapeId(
        jdbc: JdbcOperations,
        workspaceId: UUID,
        shapeName: String,
    ): UUID? =
        jdbc.execute(
            ConnectionCallback { db ->
                db.prepareStatement("SELECT id FROM shapes WHERE workspace_id = ? AND name = ?").use { st ->
                    st.setObject(1, workspaceId)
                    st.setString(2, shapeName)
                    st.executeQuery().use { rs -> if (rs.next()) rs.getObject(COL_FIRST, UUID::class.java) else null }
                }
            },
        )
}

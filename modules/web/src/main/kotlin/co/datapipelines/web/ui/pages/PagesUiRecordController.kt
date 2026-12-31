package co.datapipelines.web.ui.pages

import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.EditorialRecordService
import co.datapipelines.application.pages.EditorialSessionAuthority
import co.datapipelines.auth.Permission
import co.datapipelines.auth.RequiredScope
import co.datapipelines.pages.ContentStoreBusyException
import co.datapipelines.pages.EditorialCapability
import co.datapipelines.pages.EditorialLimits
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesTextKey
import co.datapipelines.pages.PagesTextProvider
import co.datapipelines.pages.RecordCommand
import co.datapipelines.pages.RecordListFilter
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.api.currentPrincipal
import co.datapipelines.web.pages.PagesSystemJsonSupport
import co.datapipelines.web.ui.ShellPage
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.beans.factory.ObjectProvider
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import java.util.UUID

/** Describes one rendered editorial input control from the active released shape. */
data class RecordFormField(
    val id: String,
    val label: String,
    val type: String,
    val required: Boolean,
    val value: String,
    val checked: Boolean = false,
)

/**
 * Platform UI views and generated forms for editorial records (#1354 A1/A2, B 237–239, 555).
 *
 * Preserves the server-generated hidden `idempotency_key` across retries, maps an omitted unchecked
 * BOOLEAN checkbox to explicit `false`, and maps P5 writer-capacity refusals to `429` + `Retry-After: 1`.
 */
@Controller
@RequestMapping("/pages-admin/{workspaceId}/sites/{site}/types/{type}/records")
@Suppress("TooManyFunctions")
class PagesUiRecordController(
    private val editorialRecords: ObjectProvider<EditorialRecordService>,
    private val sessionAuthority: EditorialSessionAuthority,
    private val compatibility: DesignCompatibility,
    private val jdbc: NamedParameterJdbcTemplate,
    private val text: PagesTextProvider,
) : ShellPage {
    @GetMapping
    @RequiredScope(Permission.CONTENT_READ)
    @Suppress("LongParameterList")
    fun list(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @PathVariable type: String,
        @RequestParam(required = false) status: String?,
        @RequestParam(defaultValue = "20") limit: Int,
        @RequestParam(required = false) cursor: String?,
        response: HttpServletResponse,
        model: Model,
    ): String {
        PagesUiSupport.noStore(response)
        PagesUiSupport.stampCommon(model, text)
        val principal = currentPrincipal()
        return handleEditorialCall(model, response, onError = { "pages/error" }) {
            val filter = parseFilter(status)
            val page =
                requireService().listOperator(
                    principal,
                    workspaceId,
                    site,
                    type,
                    filter,
                    limit.coerceIn(1, EditorialLimits.MAX_LIST_LIMIT),
                    cursor,
                )
            model.addAttribute("workspaceId", workspaceId)
            model.addAttribute("siteId", site)
            model.addAttribute("recordType", type)
            model.addAttribute("items", page.items)
            model.addAttribute("nextCursor", page.nextCursor)
            "pages/records-list"
        }
    }

    @GetMapping("/{id}")
    @RequiredScope(Permission.CONTENT_READ)
    fun detail(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @PathVariable type: String,
        @PathVariable id: UUID,
        response: HttpServletResponse,
        model: Model,
    ): String {
        PagesUiSupport.noStore(response)
        PagesUiSupport.stampCommon(model, text)
        val principal = currentPrincipal()
        return handleEditorialCall(model, response, onError = { "pages/error" }) {
            val detail = requireService().getOperator(principal, workspaceId, site, type, id)
            model.addAttribute("workspaceId", workspaceId)
            model.addAttribute("siteId", site)
            model.addAttribute("recordType", type)
            model.addAttribute("record", detail)
            "pages/record-detail"
        }
    }

    @GetMapping("/new")
    @RequiredScope(Permission.CONTENT_EDIT)
    fun newForm(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @PathVariable type: String,
        response: HttpServletResponse,
        model: Model,
    ): String {
        PagesUiSupport.noStore(response)
        PagesUiSupport.stampCommon(model, text)
        val principal = currentPrincipal()
        return handleEditorialCall(model, response, onError = { "pages/error" }) {
            sessionAuthority.authorize(principal, workspaceId, site, type, EditorialCapability.EDIT)
            val continuity = compatibility.continuity
            val pin = continuity?.pin(workspaceId)
            requireSite(workspaceId, site)
            val activeShape = loadActiveShape(workspaceId, site, type)
            sessionAuthority.authorize(principal, workspaceId, site, type, EditorialCapability.EDIT)
            if (pin != null) continuity.revalidate(pin)
            populateRecordForm(
                model = model,
                workspaceId = workspaceId,
                siteId = site,
                recordType = type,
                recordId = null,
                slug = "",
                shapeVersion = activeShape?.shapeRef.orEmpty(),
                expectedRevision = null,
                idempotencyKey = UUID.randomUUID().toString(),
                fields = buildFormFields(activeShape?.fields.orEmpty(), emptyMap()),
            )
            "pages/record-form"
        }
    }

    @PostMapping
    @RequiredScope(Permission.CONTENT_EDIT)
    @Suppress("LongParameterList")
    fun create(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @PathVariable type: String,
        @RequestParam(defaultValue = "") slug: String,
        @RequestParam(name = "shape_version", defaultValue = "") shapeVersion: String,
        @RequestParam(name = "idempotency_key", defaultValue = "") idempotencyKey: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
        model: Model,
    ): Any {
        PagesUiSupport.noStore(response)
        PagesUiSupport.stampCommon(model, text)
        val principal = currentPrincipal()
        val preservedKey = idempotencyKey.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        var activeShape: ActiveShapeMeta? = null
        var values: Map<String, Any?> = emptyMap()
        var authorized = false
        return handleEditorialCall(
            model,
            response,
            onError = {
                if (!authorized) {
                    "pages/error"
                } else {
                    populateRecordForm(
                        model,
                        workspaceId,
                        site,
                        type,
                        null,
                        slug,
                        shapeVersion,
                        null,
                        preservedKey,
                        buildFormFields(activeShape?.fields.orEmpty(), values),
                    )
                    "pages/record-form"
                }
            },
        ) {
            sessionAuthority.authorize(principal, workspaceId, site, type, EditorialCapability.EDIT)
            authorized = true
            activeShape = loadActiveShape(workspaceId, site, type)
            values = extractFormValues(activeShape?.fields.orEmpty(), request)
            val wireBody =
                PagesSystemJsonSupport.requestMapper.writeValueAsBytes(
                    mapOf("slug" to slug, "shape_version" to shapeVersion, "values" to values),
                )
            val receipt =
                requireService().executeSessionCreateWire(
                    principal = principal,
                    workspaceId = workspaceId,
                    siteId = site,
                    recordType = type,
                    idempotencyKey = preservedKey,
                    rawUtf8 = wireBody,
                )
            PagesUiSupport.seeOther("/pages-admin/$workspaceId/sites/$site/types/$type/records/${receipt.id}")
        }
    }

    @GetMapping("/{id}/edit")
    @RequiredScope(Permission.CONTENT_EDIT)
    fun editForm(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @PathVariable type: String,
        @PathVariable id: UUID,
        response: HttpServletResponse,
        model: Model,
    ): String {
        PagesUiSupport.noStore(response)
        PagesUiSupport.stampCommon(model, text)
        val principal = currentPrincipal()
        return handleEditorialCall(model, response, onError = { "pages/error" }) {
            val detail = requireService().getOperator(principal, workspaceId, site, type, id)
            val activeShape = loadActiveShape(workspaceId, site, type)
            populateRecordForm(
                model = model,
                workspaceId = workspaceId,
                siteId = site,
                recordType = type,
                recordId = id,
                slug = detail.working.slug,
                shapeVersion = activeShape?.shapeRef ?: detail.working.shapeVersion.toString(),
                expectedRevision = detail.editRevision,
                idempotencyKey = "",
                fields =
                    buildFormFields(
                        activeShape?.fields.orEmpty(),
                        detail.working.values.mapValues { (_, v) -> PagesSystemJsonSupport.unwrapValue(v) },
                    ),
            )
            "pages/record-form"
        }
    }

    @PostMapping("/{id}/save")
    @RequiredScope(Permission.CONTENT_EDIT)
    @Suppress("LongParameterList")
    fun save(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @PathVariable type: String,
        @PathVariable id: UUID,
        @RequestParam(defaultValue = "") slug: String,
        @RequestParam(name = "shape_version", defaultValue = "") shapeVersion: String,
        @RequestParam(name = "expected_revision") expectedRevision: Long,
        request: HttpServletRequest,
        response: HttpServletResponse,
        model: Model,
    ): Any {
        PagesUiSupport.noStore(response)
        PagesUiSupport.stampCommon(model, text)
        val principal = currentPrincipal()
        var activeShape: ActiveShapeMeta? = null
        var values: Map<String, Any?> = emptyMap()
        var authorized = false
        return handleEditorialCall(
            model,
            response,
            onError = {
                if (!authorized) {
                    "pages/error"
                } else {
                    populateRecordForm(
                        model,
                        workspaceId,
                        site,
                        type,
                        id,
                        slug,
                        shapeVersion,
                        expectedRevision,
                        "",
                        buildFormFields(activeShape?.fields.orEmpty(), values),
                    )
                    "pages/record-form"
                }
            },
        ) {
            sessionAuthority.authorize(principal, workspaceId, site, type, EditorialCapability.EDIT)
            authorized = true
            activeShape = loadActiveShape(workspaceId, site, type)
            values = extractFormValues(activeShape?.fields.orEmpty(), request)
            val wireBody =
                PagesSystemJsonSupport.requestMapper.writeValueAsBytes(
                    mapOf(
                        "expected_revision" to expectedRevision,
                        "slug" to slug,
                        "shape_version" to shapeVersion,
                        "values" to values,
                    ),
                )
            requireService().executeSessionReplaceWire(
                principal = principal,
                workspaceId = workspaceId,
                siteId = site,
                recordType = type,
                recordId = id,
                rawUtf8 = wireBody,
            )
            PagesUiSupport.seeOther("/pages-admin/$workspaceId/sites/$site/types/$type/records/$id")
        }
    }

    @GetMapping("/{id}/publish")
    @RequiredScope(Permission.CONTENT_PUBLISH)
    fun publishForm(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @PathVariable type: String,
        @PathVariable id: UUID,
        response: HttpServletResponse,
        model: Model,
    ): String = confirmForm(workspaceId, site, type, id, "publish", response, model)

    @PostMapping("/{id}/publish")
    @RequiredScope(Permission.CONTENT_PUBLISH)
    fun publishSubmit(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @PathVariable type: String,
        @PathVariable id: UUID,
        @RequestParam(name = "expected_revision") expectedRevision: Long,
        response: HttpServletResponse,
        model: Model,
    ): Any =
        confirmSubmit(
            workspaceId,
            site,
            type,
            id,
            "publish",
            expectedRevision,
            RecordCommand.Publish(id, expectedRevision),
            response,
            model,
        )

    @GetMapping("/{id}/withdraw")
    @RequiredScope(Permission.CONTENT_PUBLISH)
    fun withdrawForm(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @PathVariable type: String,
        @PathVariable id: UUID,
        response: HttpServletResponse,
        model: Model,
    ): String = confirmForm(workspaceId, site, type, id, "withdraw", response, model)

    @PostMapping("/{id}/withdraw")
    @RequiredScope(Permission.CONTENT_PUBLISH)
    fun withdrawSubmit(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @PathVariable type: String,
        @PathVariable id: UUID,
        @RequestParam(name = "expected_revision") expectedRevision: Long,
        response: HttpServletResponse,
        model: Model,
    ): Any =
        confirmSubmit(
            workspaceId,
            site,
            type,
            id,
            "withdraw",
            expectedRevision,
            RecordCommand.Withdraw(id, expectedRevision),
            response,
            model,
        )

    @GetMapping("/{id}/archive")
    @RequiredScope(Permission.CONTENT_PUBLISH)
    fun archiveForm(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @PathVariable type: String,
        @PathVariable id: UUID,
        response: HttpServletResponse,
        model: Model,
    ): String = confirmForm(workspaceId, site, type, id, "archive", response, model)

    @PostMapping("/{id}/archive")
    @RequiredScope(Permission.CONTENT_PUBLISH)
    fun archiveSubmit(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @PathVariable type: String,
        @PathVariable id: UUID,
        @RequestParam(name = "expected_revision") expectedRevision: Long,
        response: HttpServletResponse,
        model: Model,
    ): Any =
        confirmSubmit(
            workspaceId,
            site,
            type,
            id,
            "archive",
            expectedRevision,
            RecordCommand.Archive(id, expectedRevision),
            response,
            model,
        )

    @Suppress("LongParameterList")
    private fun confirmForm(
        workspaceId: UUID,
        siteId: UUID,
        recordType: String,
        recordId: UUID,
        action: String,
        response: HttpServletResponse,
        model: Model,
    ): String {
        PagesUiSupport.noStore(response)
        PagesUiSupport.stampCommon(model, text)
        val principal = currentPrincipal()
        return handleEditorialCall(model, response, onError = { "pages/error" }) {
            val detail = requireService().getOperator(principal, workspaceId, siteId, recordType, recordId)
            populateConfirm(model, workspaceId, siteId, recordType, recordId, action, detail.editRevision)
            "pages/record-confirm"
        }
    }

    @Suppress("LongParameterList")
    private fun confirmSubmit(
        workspaceId: UUID,
        siteId: UUID,
        recordType: String,
        recordId: UUID,
        action: String,
        expectedRevision: Long,
        command: RecordCommand,
        response: HttpServletResponse,
        model: Model,
    ): Any {
        PagesUiSupport.noStore(response)
        PagesUiSupport.stampCommon(model, text)
        val principal = currentPrincipal()
        return handleEditorialCall(
            model,
            response,
            onError = {
                populateConfirm(model, workspaceId, siteId, recordType, recordId, action, expectedRevision)
                "pages/record-confirm"
            },
        ) {
            requireService().executeSession(principal, workspaceId, siteId, recordType, command)
            PagesUiSupport.seeOther("/pages-admin/$workspaceId/sites/$siteId/types/$recordType/records/$recordId")
        }
    }

    private inline fun <T> handleEditorialCall(
        model: Model,
        response: HttpServletResponse,
        onError: () -> T,
        block: () -> T,
    ): T =
        try {
            block()
        } catch (ex: DatapipelinesException) {
            PagesUiSupport.applyError(model, response, ex, text)
            onError()
        } catch (ex: ContentStoreBusyException) {
            PagesUiSupport.applyError(model, response, ex, text)
            onError()
        }

    private data class ActiveShapeMeta(
        val shapeRef: String,
        val fields: List<ShapeFieldMeta>,
    )

    private data class ShapeFieldMeta(
        val id: String,
        val label: String,
        val type: String,
        val required: Boolean,
    )

    /** The create form answers a site of another workspace as the record routes do: not found (`1354-r2.3`). */
    private fun requireSite(
        workspaceId: UUID,
        siteId: UUID,
    ) {
        val held =
            jdbc.query(
                "SELECT 1 FROM sites WHERE workspace_id = :ws AND id = :site",
                mapOf("ws" to workspaceId, "site" to siteId),
            ) { _, _ ->
                true
            }
        if (held.isEmpty()) throw DatapipelinesException(PagesErrorCodes.CONTENT_NOT_FOUND, "Site not found")
    }

    private fun loadActiveShape(
        workspaceId: UUID,
        siteId: UUID,
        recordType: String,
    ): ActiveShapeMeta? {
        val sql =
            """
            SELECT s.name AS shape_name, e.shape_version, v.body_json::text AS body_text
              FROM site_editor_shapes e
              JOIN shapes s ON s.workspace_id = e.workspace_id AND s.id = e.shape_id
              JOIN shape_versions v ON v.workspace_id = e.workspace_id AND v.object_id = e.shape_id AND v.version = e.shape_version
             WHERE e.workspace_id = :ws AND e.site_id = :site AND e.editor_type = :type
            """.trimIndent()
        return jdbc
            .query(sql, mapOf("ws" to workspaceId, "site" to siteId, "type" to recordType)) { rs, _ ->
                val ref = "${rs.getString("shape_name")}@${rs.getInt("shape_version")}"
                val node = PagesSystemJsonSupport.requestMapper.readTree(rs.getString("body_text"))
                val fields =
                    node
                        .get("fields")
                        ?.mapNotNull { f ->
                            val fid = f.get("id")?.asText() ?: return@mapNotNull null
                            val ftype = f.get("type")?.asText() ?: "STRING"
                            val req = f.get("nullable")?.asBoolean() == false
                            ShapeFieldMeta(fid, f.get("label")?.asText() ?: fid, ftype, req)
                        }.orEmpty()
                ActiveShapeMeta(ref, fields)
            }.firstOrNull()
    }

    private fun buildFormFields(
        meta: List<ShapeFieldMeta>,
        values: Map<String, Any?>,
    ): List<RecordFormField> =
        meta.map { f ->
            val current = values[f.id]
            RecordFormField(
                id = f.id,
                label = f.label,
                type = f.type,
                required = f.required,
                value = current?.toString().orEmpty(),
                checked = current == true || current?.toString()?.equals("true", ignoreCase = true) == true,
            )
        }

    /**
     * Extracts typed values from form parameters (`field_<id>`).
     * For BOOLEAN controls, an omitted unchecked checkbox resolves to explicit `false` (B 133-135, 555).
     */
    private fun extractFormValues(
        meta: List<ShapeFieldMeta>,
        request: HttpServletRequest,
    ): Map<String, Any?> {
        val rawJson = request.getParameter("values_json")
        if (!rawJson.isNullOrBlank()) return parseValuesJsonParam(rawJson)
        return meta.associate { field -> field.id to coerceFieldValue(field, request.getParameter("field_${field.id}")) }
    }

    private fun parseValuesJsonParam(rawJson: String): Map<String, Any?> {
        val node =
            try {
                PagesSystemJsonSupport.requestMapper.readTree(rawJson)
            } catch (_: Exception) {
                throw DatapipelinesException(PagesErrorCodes.CONTENT_INVALID_RECORD, "Invalid values JSON")
            }
        if (node == null || !node.isObject) {
            throw DatapipelinesException(PagesErrorCodes.CONTENT_INVALID_RECORD, "values_json must be a JSON object")
        }
        @Suppress("UNCHECKED_CAST")
        return PagesSystemJsonSupport.requestMapper.convertValue(node, Map::class.java) as Map<String, Any?>
    }

    private fun coerceFieldValue(
        field: ShapeFieldMeta,
        raw: String?,
    ): Any? =
        when (field.type.uppercase()) {
            "BOOLEAN" -> raw != null && (raw == "true" || raw == "on" || raw == "1")
            "INTEGER", "BIGINTEGER" -> if (raw.isNullOrBlank()) null else raw.toLongOrNull() ?: raw
            else -> raw
        }

    @Suppress("LongParameterList")
    private fun populateRecordForm(
        model: Model,
        workspaceId: UUID,
        siteId: UUID,
        recordType: String,
        recordId: UUID?,
        slug: String,
        shapeVersion: String,
        expectedRevision: Long?,
        idempotencyKey: String,
        fields: List<RecordFormField>,
    ) {
        val base = "/pages-admin/$workspaceId/sites/$siteId/types/$recordType/records"
        model.addAttribute("workspaceId", workspaceId)
        model.addAttribute("siteId", siteId)
        model.addAttribute("recordType", recordType)
        model.addAttribute("recordId", recordId)
        model.addAttribute("actionUrl", if (recordId == null) base else "$base/$recordId/save")
        model.addAttribute("cancelUrl", if (recordId == null) base else "$base/$recordId")
        model.addAttribute("slugValue", slug)
        model.addAttribute("shapeVersionValue", shapeVersion)
        model.addAttribute("expectedRevision", expectedRevision)
        model.addAttribute("idempotencyKey", idempotencyKey)
        model.addAttribute("fields", fields)
    }

    @Suppress("LongParameterList")
    private fun populateConfirm(
        model: Model,
        workspaceId: UUID,
        siteId: UUID,
        recordType: String,
        recordId: UUID,
        action: String,
        expectedRevision: Long,
    ) {
        val base = "/pages-admin/$workspaceId/sites/$siteId/types/$recordType/records/$recordId"
        model.addAttribute("heading", text.text(PagesTextKey.CONFIRM_RECORD_HEADING, mapOf("action" to action)))
        model.addAttribute("action", action)
        model.addAttribute("actionUrl", "$base/$action")
        model.addAttribute("cancelUrl", base)
        model.addAttribute("expectedRevision", expectedRevision)
    }

    private fun parseFilter(status: String?): RecordListFilter =
        when (status?.lowercase()) {
            null, "" -> RecordListFilter.ALL
            "working" -> RecordListFilter.WORKING
            "published" -> RecordListFilter.PUBLISHED
            "archived" -> RecordListFilter.ARCHIVED
            else -> throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Invalid record status filter '$status'")
        }

    private fun requireService(): EditorialRecordService =
        editorialRecords.ifAvailable
            ?: throw DatapipelinesException(PagesErrorCodes.PAGE_ENROLLMENT_REQUIRED, "Editorial records require operator enrollment")
}

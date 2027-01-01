package co.datapipelines.web.pages

import co.datapipelines.application.pages.DesignDetailView
import co.datapipelines.application.pages.DesignLifecycleReceiptView
import co.datapipelines.application.pages.DesignListPage
import co.datapipelines.application.pages.DesignMutationReceiptView
import co.datapipelines.application.pages.EditorialSessionAuthority
import co.datapipelines.application.pages.PagesAuthoringService
import co.datapipelines.application.pages.SiteGrantInput
import co.datapipelines.application.pages.SiteListPage
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.Permission
import co.datapipelines.pages.ContentStoreAttachRequest
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesValue
import co.datapipelines.pages.RecordDetail
import co.datapipelines.pages.RecordListPage
import co.datapipelines.pages.RecordRevisionSnapshot
import co.datapipelines.pipeline.RequestLimits
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.api.ApiResponse
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import java.util.UUID

/** Shared JSON parsing, envelope helpers, and strict depth/shape validation for Pages System controllers (#1354). */
@Suppress("TooManyFunctions")
internal object PagesSystemJsonSupport {
    internal val requestMapper: ObjectMapper = RequestLimits.requestMapper(ObjectMapper())
    private val MAPPER: ObjectMapper get() = requestMapper

    fun parseObject(
        rawBody: String,
        errorCode: String,
    ): JsonNode {
        val node = readJsonTree(rawBody, errorCode)
        if (node == null || !node.isObject) {
            throw DatapipelinesException(errorCode, "Request body must be a JSON object", mapOf("reason" to "malformed_json"))
        }
        return node
    }

    private fun readJsonTree(
        rawBody: String,
        errorCode: String,
    ): JsonNode? =
        try {
            MAPPER.readTree(rawBody)
        } catch (_: com.fasterxml.jackson.core.exc.StreamConstraintsException) {
            throw DatapipelinesException(
                errorCode,
                "Request JSON exceeds maximum nesting depth or stream limit",
                mapOf("reason" to "malformed_json"),
            )
        } catch (_: Exception) {
            throw DatapipelinesException(errorCode, "Malformed JSON body", mapOf("reason" to "malformed_json"))
        }

    fun extractDesignBodyBytes(
        root: JsonNode,
        kind: DesignKind,
    ): ByteArray {
        val errorCode = if (kind == DesignKind.PAGE) PagesErrorCodes.PAGE_INVALID_DESIGN else PagesErrorCodes.SHAPE_INVALID_DESIGN
        val bodyNode =
            root.get("body")
                ?: throw DatapipelinesException(errorCode, "Missing required 'body' field", mapOf("field" to "body"))
        return when {
            bodyNode.isObject -> {
                MAPPER.writeValueAsBytes(bodyNode)
            }

            bodyNode.isTextual -> {
                val text = bodyNode.asText()
                // Verify nested/escaped JSON parses within the same depth cap.
                parseObject(text, errorCode)
                text.toByteArray(Charsets.UTF_8)
            }

            else -> {
                throw DatapipelinesException(errorCode, "Field 'body' must be a JSON object or JSON string", mapOf("field" to "body"))
            }
        }
    }

    fun requireString(
        node: JsonNode,
        field: String,
        errorCode: String = PagesErrorCodes.PAGE_INVALID_REQUEST,
    ): String =
        node.get(field)?.takeIf { it.isTextual }?.asText()
            ?: throw DatapipelinesException(errorCode, "Missing or invalid string field '$field'", mapOf("field" to field))

    fun optionalString(
        node: JsonNode,
        field: String,
        errorCode: String = PagesErrorCodes.PAGE_INVALID_REQUEST,
    ): String? {
        val value = node.get(field) ?: return null
        if (value.isNull) return null
        if (!value.isTextual) {
            throw DatapipelinesException(errorCode, "Field '$field' must be a string", mapOf("field" to field))
        }
        return value.asText()
    }

    fun requireLong(
        node: JsonNode,
        field: String,
        errorCode: String = PagesErrorCodes.PAGE_INVALID_REQUEST,
    ): Long =
        node.get(field)?.takeIf { it.isIntegralNumber }?.asLong()
            ?: throw DatapipelinesException(errorCode, "Missing or invalid integer field '$field'", mapOf("field" to field))

    fun optionalLong(
        node: JsonNode,
        field: String,
        errorCode: String = PagesErrorCodes.PAGE_INVALID_REQUEST,
    ): Long? {
        val value = node.get(field) ?: return null
        if (value.isNull) return null
        if (!value.isIntegralNumber) {
            throw DatapipelinesException(errorCode, "Field '$field' must be an integer", mapOf("field" to field))
        }
        return value.asLong()
    }

    fun requireInt(
        node: JsonNode,
        field: String,
        errorCode: String = PagesErrorCodes.PAGE_INVALID_REQUEST,
    ): Int =
        node.get(field)?.takeIf { it.isIntegralNumber }?.asInt()
            ?: throw DatapipelinesException(errorCode, "Missing or invalid integer field '$field'", mapOf("field" to field))

    fun optionalInt(
        node: JsonNode,
        field: String,
        errorCode: String = PagesErrorCodes.PAGE_INVALID_REQUEST,
    ): Int? {
        val value = node.get(field) ?: return null
        if (value.isNull) return null
        if (!value.isIntegralNumber) {
            throw DatapipelinesException(errorCode, "Field '$field' must be an integer", mapOf("field" to field))
        }
        return value.asInt()
    }

    fun requireBoolean(
        node: JsonNode,
        field: String,
        errorCode: String = PagesErrorCodes.PAGE_INVALID_REQUEST,
    ): Boolean =
        node.get(field)?.takeIf { it.isBoolean }?.asBoolean()
            ?: throw DatapipelinesException(errorCode, "Missing or invalid boolean field '$field'", mapOf("field" to field))

    fun optionalBoolean(
        node: JsonNode,
        field: String,
        default: Boolean = false,
        errorCode: String = PagesErrorCodes.PAGE_INVALID_REQUEST,
    ): Boolean {
        val value = node.get(field) ?: return default
        if (value.isNull) return default
        if (!value.isBoolean) {
            throw DatapipelinesException(errorCode, "Field '$field' must be a boolean", mapOf("field" to field))
        }
        return value.asBoolean()
    }

    fun requireUuid(
        node: JsonNode,
        field: String,
        errorCode: String = PagesErrorCodes.PAGE_INVALID_REQUEST,
    ): UUID {
        val raw = requireString(node, field, errorCode)
        return parseCanonicalUuid(raw, field, errorCode)
    }

    fun parseCanonicalUuid(
        raw: String,
        field: String,
        errorCode: String = PagesErrorCodes.PAGE_INVALID_REQUEST,
    ): UUID =
        try {
            UUID.fromString(raw).also {
                require(it.toString() == raw) { "non-canonical UUID" }
            }
        } catch (_: IllegalArgumentException) {
            throw DatapipelinesException(errorCode, "Invalid UUID in field '$field'", mapOf("field" to field))
        }

    fun optionalStringMap(
        node: JsonNode,
        field: String,
    ): Map<String, String>? {
        val value = node.get(field) ?: return null
        if (value.isNull) return null
        if (!value.isObject) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Field '$field' must be a JSON object")
        }
        return buildMap {
            for ((k, v) in value.properties()) {
                if (v.isNull) continue
                if (!v.isValueNode) {
                    throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Input '$k' must be a scalar value")
                }
                put(k, v.asText())
            }
        }
    }

    fun parseRawQueryMap(node: JsonNode): Map<String, List<String>> {
        val value = node.get("inputs") ?: return emptyMap()
        if (value.isNull) return emptyMap()
        if (!value.isObject) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Field 'inputs' must be a JSON object")
        }
        return buildMap {
            for ((k, v) in value.properties()) {
                when {
                    v.isNull -> Unit
                    v.isArray -> put(k, v.map { it.asText() })
                    v.isValueNode -> put(k, listOf(v.asText()))
                    else -> throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Invalid preview input '$k'")
                }
            }
        }
    }

    fun parseGrantInput(value: JsonNode): SiteGrantInput {
        if (!value.isObject) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Grant value must be a JSON object")
        }
        val allowed = setOf("source", "datasources", "store_binding_id", "shape", "fields", "predicate", "audience", "enabled")
        val unknown = value.fieldNames().asSequence().firstOrNull { it !in allowed }
        if (unknown != null) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Unknown grant field '$unknown'")
        }
        val datasources = parseGrantDatasources(value.get("datasources"))
        val bindingId = optionalString(value, "store_binding_id")?.let { parseCanonicalUuid(it, "store_binding_id") }
        val fields = parseGrantFields(value.get("fields"))
        return SiteGrantInput(
            source = requireString(value, "source"),
            datasources = datasources,
            storeBindingId = bindingId,
            shape = requireString(value, "shape"),
            fields = fields,
            predicate = requireString(value, "predicate"),
            audience = requireString(value, "audience"),
            enabled = requireBoolean(value, "enabled"),
        )
    }

    private fun parseGrantDatasources(dsNode: JsonNode?): List<String>? {
        if (dsNode == null || dsNode.isNull) return null
        if (!dsNode.isArray) throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "datasources must be an array")
        return dsNode.map {
            if (!it.isTextual) throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "datasources must be strings")
            it.asText()
        }
    }

    private fun parseGrantFields(fieldsNode: JsonNode?): List<String> {
        if (fieldsNode == null || !fieldsNode.isArray) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Grant requires fields array")
        }
        return fieldsNode.map {
            if (!it.isTextual) throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Grant fields must be strings")
            it.asText()
        }
    }

    fun parseStoreAttachRequest(
        workspaceId: UUID,
        siteId: UUID,
        expectedRevision: Long,
        value: JsonNode,
    ): ContentStoreAttachRequest {
        if (!value.isObject) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Store value must be a JSON object")
        }
        return ContentStoreAttachRequest(
            workspaceId = workspaceId,
            siteId = siteId,
            expectedRevision = expectedRevision,
            bindingId = requireUuid(value, "binding_id"),
            host = requireString(value, "host"),
            port = requireInt(value, "port"),
            database = requireString(value, "database"),
            schema = requireString(value, "schema"),
            readerSecretRef = requireString(value, "reader_secret_ref"),
            writerSecretRef = requireString(value, "writer_secret_ref"),
        )
    }

    fun verifyHumanPermission(
        authority: EditorialSessionAuthority,
        principal: AuthenticatedPrincipal,
        workspaceId: UUID,
        permission: Permission,
    ) {
        authority.authorizeWorkspacePermission(principal, workspaceId, permission, requireLiveMfa = true)
    }

    fun <T : Any> okNoStore(data: T): ResponseEntity<ApiResponse<T>> =
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.of(data))

    fun <T : Any> createdNoStore(data: T): ResponseEntity<ApiResponse<T>> =
        ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore()).body(ApiResponse.of(data))

    fun designListToMap(page: DesignListPage): Map<String, Any?> =
        buildMap {
            put(
                "items",
                page.items.map {
                    mapOf(
                        "id" to it.id.toString(),
                        "name" to it.name,
                        "revision" to it.revision,
                        "current_version" to it.currentVersion,
                        "draft_version" to it.draftVersion,
                    )
                },
            )
            page.nextCursor?.let { put("next_cursor", it) }
        }

    fun designDetailToMap(detail: DesignDetailView): Map<String, Any?> =
        buildMap {
            put("id", detail.id.toString())
            put("name", detail.name)
            put("version", detail.version)
            put("status", detail.status.name)
            put("revision", detail.revision)
            put("hash", detail.hash)
            put("body", detail.body)
            if (detail.unmetRequirements.isNotEmpty()) put("unmet_requirements", detail.unmetRequirements)
            detail.siteRevision?.let { put("site_revision", it) }
            detail.exposedVersion?.let { put("exposed_version", it) }
        }

    fun designReceiptToMap(receipt: DesignMutationReceiptView): Map<String, Any?> =
        mapOf(
            "id" to receipt.id.toString(),
            "version" to receipt.version,
            "revision" to receipt.revision,
            "hash" to receipt.hash,
            "issues" to receipt.issues,
            "requirements" to receipt.requirements,
            "review_url" to receipt.reviewUrl,
        )

    fun lifecycleReceiptToMap(
        receipt: DesignLifecycleReceiptView,
        includeSiteFields: Boolean,
    ): Map<String, Any?> =
        buildMap {
            put("id", receipt.id.toString())
            put("current_version", receipt.currentVersion)
            put("design_revision", receipt.designRevision)
            if (includeSiteFields && receipt.siteRevision != null) {
                put("exposed_version", receipt.exposedVersion)
                put("site_revision", receipt.siteRevision)
            }
        }

    fun siteListToMap(page: SiteListPage): Map<String, Any?> =
        buildMap {
            put(
                "items",
                page.items.map {
                    mapOf(
                        "id" to it.id.toString(),
                        "name" to it.name,
                        "revision" to it.revision,
                        "enabled" to it.enabled,
                        "origin" to it.origin,
                    )
                },
            )
            page.nextCursor?.let { put("next_cursor", it) }
        }

    fun recordListToMap(page: RecordListPage): Map<String, Any?> =
        buildMap {
            put(
                "items",
                page.items.map {
                    mapOf(
                        "id" to it.id.toString(),
                        "archived" to it.archived,
                        "edit_revision" to it.editRevision,
                        "working_revision" to it.workingRevision,
                        "published_revision" to it.publishedRevision,
                    )
                },
            )
            page.nextCursor?.let { put("next_cursor", it) }
        }

    fun recordDetailToMap(detail: RecordDetail): Map<String, Any?> =
        mapOf(
            "id" to detail.id.toString(),
            "archived" to detail.archived,
            "edit_revision" to detail.editRevision,
            "working" to snapshotToMap(detail.working),
            "published" to detail.published?.let(::snapshotToMap),
            "created_at" to detail.createdAt.toString(),
            "created_by" to detail.createdBy,
            "updated_at" to detail.updatedAt.toString(),
            "updated_by" to detail.updatedBy,
        )

    private fun snapshotToMap(snapshot: RecordRevisionSnapshot): Map<String, Any?> =
        mapOf(
            "revision" to snapshot.revision,
            "slug" to snapshot.slug,
            "shape_id" to snapshot.shapeId.toString(),
            "shape_version" to snapshot.shapeVersion,
            "values" to snapshot.values.mapValues { (_, v) -> unwrapValue(v) },
        )

    fun unwrapValue(value: PagesValue?): Any? =
        when (value) {
            null -> null
            is PagesValue.Bool -> value.value
            is PagesValue.Integral -> value.value
            is PagesValue.Approximate -> value.value
            is PagesValue.Exact -> value.value
            is PagesValue.Text -> value.value
        }
}

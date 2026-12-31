package co.datapipelines.web.pages

import co.datapipelines.application.pages.EditorialRecordService
import co.datapipelines.auth.Permission
import co.datapipelines.auth.RequiredScope
import co.datapipelines.pages.EditorialLimits
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.RecordCommand
import co.datapipelines.pages.RecordListFilter
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.api.ApiResponse
import co.datapipelines.web.api.currentPrincipal
import org.springframework.beans.factory.ObjectProvider
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * System JSON endpoints for editorial record list/detail, create/replace, and publish/withdraw/archive (#1354 A1/A2).
 *
 * Delegates every authority check, wire decode, and continuity-fenced transaction to P5's [EditorialRecordService].
 */
@RestController
@RequestMapping("/api/system/v1/workspaces/{workspaceId}/sites/{site}/types/{type}/records")
class PagesSystemRecordController(
    private val editorialRecords: ObjectProvider<EditorialRecordService>,
) {
    @GetMapping
    @RequiredScope(Permission.CONTENT_READ)
    fun list(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @PathVariable type: String,
        @RequestParam(required = false) status: String?,
        @RequestParam(defaultValue = "20") limit: Int,
        @RequestParam(required = false) cursor: String?,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> {
        val principal = currentPrincipal()
        val filter = parseFilter(status)
        if (limit !in 1..EditorialLimits.MAX_LIST_LIMIT) {
            throw DatapipelinesException(
                PagesErrorCodes.PAGE_INVALID_REQUEST,
                "Limit must be between 1 and ${EditorialLimits.MAX_LIST_LIMIT}",
            )
        }
        val page = requireService().listOperator(principal, workspaceId, site, type, filter, limit, cursor)
        return PagesSystemJsonSupport.okNoStore(PagesSystemJsonSupport.recordListToMap(page))
    }

    @GetMapping("/{id}")
    @RequiredScope(Permission.CONTENT_READ)
    fun detail(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @PathVariable type: String,
        @PathVariable id: UUID,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> {
        val principal = currentPrincipal()
        val detail = requireService().getOperator(principal, workspaceId, site, type, id)
        return PagesSystemJsonSupport.okNoStore(PagesSystemJsonSupport.recordDetailToMap(detail))
    }

    @PostMapping
    @RequiredScope(Permission.CONTENT_EDIT)
    fun create(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @PathVariable type: String,
        @RequestHeader(name = "Idempotency-Key", required = false) idempotencyKey: String?,
        @RequestBody rawBody: String,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> {
        val principal = currentPrincipal()
        // Enforce nesting depth and valid JSON object before checking Idempotency-Key or passing to P5's wire parser.
        PagesSystemJsonSupport.parseObject(rawBody, PagesErrorCodes.CONTENT_INVALID_RECORD)
        val key =
            idempotencyKey?.takeIf { it.isNotBlank() }
                ?: throw DatapipelinesException(PagesErrorCodes.CONTENT_INVALID_RECORD, "Idempotency-Key header is required")
        val receipt =
            requireService().executeSessionCreateWire(
                principal = principal,
                workspaceId = workspaceId,
                siteId = site,
                recordType = type,
                idempotencyKey = key,
                rawUtf8 = rawBody.toByteArray(Charsets.UTF_8),
            )
        val httpStatus = if (receipt.created) HttpStatus.CREATED else HttpStatus.OK
        return ResponseEntity
            .status(httpStatus)
            .cacheControl(CacheControl.noStore())
            .body(
                ApiResponse.of(
                    mapOf(
                        "id" to receipt.id.toString(),
                        "edit_revision" to receipt.editRevision,
                        "published_revision" to receipt.publishedRevision,
                        "created" to receipt.created,
                        "replayed" to receipt.replayed,
                    ),
                ),
            )
    }

    @PutMapping("/{id}")
    @RequiredScope(Permission.CONTENT_EDIT)
    fun replace(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @PathVariable type: String,
        @PathVariable id: UUID,
        @RequestBody rawBody: String,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> {
        val principal = currentPrincipal()
        PagesSystemJsonSupport.parseObject(rawBody, PagesErrorCodes.CONTENT_INVALID_RECORD)
        val receipt =
            requireService().executeSessionReplaceWire(
                principal = principal,
                workspaceId = workspaceId,
                siteId = site,
                recordType = type,
                recordId = id,
                rawUtf8 = rawBody.toByteArray(Charsets.UTF_8),
            )
        return PagesSystemJsonSupport.okNoStore(
            mapOf(
                "id" to receipt.id.toString(),
                "edit_revision" to receipt.editRevision,
                "published_revision" to receipt.publishedRevision,
            ),
        )
    }

    @PostMapping("/{id}/publish")
    @RequiredScope(Permission.CONTENT_PUBLISH)
    fun publish(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @PathVariable type: String,
        @PathVariable id: UUID,
        @RequestBody rawBody: String,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> =
        transition(workspaceId, site, type, id, rawBody) { rev -> RecordCommand.Publish(id, rev) }

    @PostMapping("/{id}/withdraw")
    @RequiredScope(Permission.CONTENT_PUBLISH)
    fun withdraw(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @PathVariable type: String,
        @PathVariable id: UUID,
        @RequestBody rawBody: String,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> =
        transition(workspaceId, site, type, id, rawBody) { rev -> RecordCommand.Withdraw(id, rev) }

    @PostMapping("/{id}/archive")
    @RequiredScope(Permission.CONTENT_PUBLISH)
    fun archive(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @PathVariable type: String,
        @PathVariable id: UUID,
        @RequestBody rawBody: String,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> =
        transition(workspaceId, site, type, id, rawBody) { rev -> RecordCommand.Archive(id, rev) }

    private fun transition(
        workspaceId: UUID,
        site: UUID,
        type: String,
        id: UUID,
        rawBody: String,
        build: (Long) -> RecordCommand,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> {
        val principal = currentPrincipal()
        val root = PagesSystemJsonSupport.parseObject(rawBody, PagesErrorCodes.PAGE_INVALID_REQUEST)
        val expectedRevision = PagesSystemJsonSupport.requireLong(root, "expected_revision")
        val receipt = requireService().executeSession(principal, workspaceId, site, type, build(expectedRevision))
        return PagesSystemJsonSupport.okNoStore(
            mapOf(
                "id" to receipt.id.toString(),
                "edit_revision" to receipt.editRevision,
                "published_revision" to receipt.publishedRevision,
            ),
        )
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

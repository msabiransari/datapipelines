package co.datapipelines.web.pages

import co.datapipelines.application.pages.EditorialSessionAuthority
import co.datapipelines.application.pages.SiteManagementService
import co.datapipelines.application.pages.SiteStatusOutcome
import co.datapipelines.application.pages.SiteStatusReader
import co.datapipelines.auth.Permission
import co.datapipelines.auth.RequiredScope
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.api.ApiResponse
import co.datapipelines.web.api.currentPrincipal
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * System JSON endpoints for site management, keyed settings/grants/policies/editor-shapes,
 * exposure activation/deactivation, and held-workspace reconciliation (#1354 A2).
 *
 * Every verb requires human-only `site.manage` + live MFA assurance.
 */
@RestController
@RequestMapping("/api/system/v1/workspaces/{workspaceId}/sites")
@RequiredScope(Permission.SITE_MANAGE)
@Suppress("TooManyFunctions")
class PagesSystemSiteController(
    private val sites: SiteManagementService,
    private val statusReader: SiteStatusReader,
    private val sessionAuthority: EditorialSessionAuthority,
) {
    @GetMapping
    fun list(
        @PathVariable workspaceId: UUID,
        @RequestParam(defaultValue = "20") limit: Int,
        @RequestParam(required = false) cursor: String?,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> {
        val principal = currentPrincipal()
        val auth = {
            sessionAuthority.authorizeSiteManage(principal, workspaceId)
            Unit
        }
        val page = statusReader.listSites(workspaceId, principal.userId, limit, cursor, beforeDisclosure = auth)
        return PagesSystemJsonSupport.okNoStore(PagesSystemJsonSupport.siteListToMap(page))
    }

    @GetMapping("/{site}")
    fun detail(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> {
        val principal = currentPrincipal()
        val auth = {
            sessionAuthority.authorizeSiteManage(principal, workspaceId)
            Unit
        }
        val status = statusReader.readSiteStatus(workspaceId, site, beforeDisclosure = auth)
        return PagesSystemJsonSupport.okNoStore(statusToMap(status))
    }

    @PostMapping
    fun create(
        @PathVariable workspaceId: UUID,
        @RequestBody rawBody: String,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> {
        val principal = currentPrincipal()
        val auth = siteAuth(principal, workspaceId)
        auth()
        val root = PagesSystemJsonSupport.parseObject(rawBody, PagesErrorCodes.PAGE_INVALID_REQUEST)
        val name = PagesSystemJsonSupport.requireString(root, "name")
        val created = sites.createSite(workspaceId, name, auth)
        return PagesSystemJsonSupport.createdNoStore(
            mapOf(
                "id" to created.id.toString(),
                "name" to created.name,
                "enabled" to false,
                "revision" to created.revision,
            ),
        )
    }

    @PutMapping("/{site}/origin")
    fun setOrigin(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @RequestBody rawBody: String,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> {
        val principal = currentPrincipal()
        val auth = siteAuth(principal, workspaceId)
        auth()
        val root = PagesSystemJsonSupport.parseObject(rawBody, PagesErrorCodes.PAGE_INVALID_REQUEST)
        val expectedRevision = PagesSystemJsonSupport.requireLong(root, "expected_revision")
        if (!root.has("value")) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Missing required 'value' field")
        }
        val origin = PagesSystemJsonSupport.optionalString(root, "value")
        val rev = sites.setOrigin(workspaceId, site, expectedRevision, origin, auth)
        return statusResponse(workspaceId, site, rev, auth)
    }

    @PutMapping("/{site}/enabled")
    fun setEnabled(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @RequestBody rawBody: String,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> {
        val principal = currentPrincipal()
        val auth = siteAuth(principal, workspaceId)
        auth()
        val root = PagesSystemJsonSupport.parseObject(rawBody, PagesErrorCodes.PAGE_INVALID_REQUEST)
        val expectedRevision = PagesSystemJsonSupport.requireLong(root, "expected_revision")
        val enabled = PagesSystemJsonSupport.requireBoolean(root, "value")
        val rev = sites.setEnabled(workspaceId, site, expectedRevision, enabled, auth)
        return statusResponse(workspaceId, site, rev, auth)
    }

    @PutMapping("/{site}/branding")
    fun setBranding(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @RequestBody rawBody: String,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> {
        val principal = currentPrincipal()
        val auth = siteAuth(principal, workspaceId)
        auth()
        val root = PagesSystemJsonSupport.parseObject(rawBody, PagesErrorCodes.PAGE_INVALID_REQUEST)
        val expectedRevision = PagesSystemJsonSupport.requireLong(root, "expected_revision")
        val valueNode =
            root.get("value")
                ?: throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Missing required 'value' field")
        val rev =
            if (valueNode.isNull) {
                sites.setBranding(workspaceId, site, expectedRevision, null, null, auth)
            } else {
                if (!valueNode.isObject) {
                    throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Branding value must be a JSON object")
                }
                val alt = PagesSystemJsonSupport.requireString(valueNode, "alt")
                val png = PagesSystemJsonSupport.requireString(valueNode, "png_base64")
                sites.setBranding(workspaceId, site, expectedRevision, alt, png, auth)
            }
        return statusResponse(workspaceId, site, rev, auth)
    }

    @PutMapping("/{site}/store")
    fun setStore(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @RequestBody rawBody: String,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> {
        val principal = currentPrincipal()
        val auth = siteAuth(principal, workspaceId)
        auth()
        val root = PagesSystemJsonSupport.parseObject(rawBody, PagesErrorCodes.PAGE_INVALID_REQUEST)
        val expectedRevision = PagesSystemJsonSupport.requireLong(root, "expected_revision")
        val valueNode =
            root.get("value")
                ?: throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Missing required 'value' field")
        val req =
            if (valueNode.isNull) {
                null
            } else {
                PagesSystemJsonSupport.parseStoreAttachRequest(workspaceId, site, expectedRevision, valueNode)
            }
        val rev = sites.setStore(workspaceId, site, expectedRevision, req, auth)
        return statusResponse(workspaceId, site, rev, auth)
    }

    @PutMapping("/{site}/grants/{grantId}")
    fun setGrant(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @PathVariable grantId: UUID,
        @RequestBody rawBody: String,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> {
        val principal = currentPrincipal()
        val auth = siteAuth(principal, workspaceId)
        auth()
        val root = PagesSystemJsonSupport.parseObject(rawBody, PagesErrorCodes.PAGE_INVALID_REQUEST)
        val expectedRevision = PagesSystemJsonSupport.requireLong(root, "expected_revision")
        val valueNode =
            root.get("value")
                ?: throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Missing required 'value' field")
        val input = if (valueNode.isNull) null else PagesSystemJsonSupport.parseGrantInput(valueNode)
        val rev = sites.setGrant(workspaceId, site, grantId, expectedRevision, input, auth)
        return statusResponse(workspaceId, site, rev, auth)
    }

    @PutMapping("/{site}/policies/{name}")
    fun setPolicy(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @PathVariable name: String,
        @RequestBody rawBody: String,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> {
        val principal = currentPrincipal()
        val auth = siteAuth(principal, workspaceId)
        auth()
        val root = PagesSystemJsonSupport.parseObject(rawBody, PagesErrorCodes.PAGE_INVALID_REQUEST)
        val expectedRevision = PagesSystemJsonSupport.requireLong(root, "expected_revision")
        val valueNode =
            root.get("value")
                ?: throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Missing required 'value' field")
        val mode =
            if (valueNode.isNull) {
                null
            } else {
                if (!valueNode.isObject) {
                    throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Policy value must be an object")
                }
                PagesSystemJsonSupport.requireString(valueNode, "mode")
            }
        val rev = sites.setPolicy(workspaceId, site, name, expectedRevision, mode, auth)
        return statusResponse(workspaceId, site, rev, auth)
    }

    @PutMapping("/{site}/editor-shapes/{type}")
    fun setEditorShape(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @PathVariable type: String,
        @RequestBody rawBody: String,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> {
        val principal = currentPrincipal()
        val auth = siteAuth(principal, workspaceId)
        auth()
        val root = PagesSystemJsonSupport.parseObject(rawBody, PagesErrorCodes.PAGE_INVALID_REQUEST)
        val expectedRevision = PagesSystemJsonSupport.requireLong(root, "expected_revision")
        val valueNode =
            root.get("value")
                ?: throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Missing required 'value' field")
        val (shapeRef, approvedFields) =
            if (valueNode.isNull) {
                null to emptySet()
            } else {
                if (!valueNode.isObject) {
                    throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Editor shape value must be an object")
                }
                val shape = PagesSystemJsonSupport.requireString(valueNode, "shape")
                val approved =
                    valueNode
                        .get("approved_added_public_fields")
                        ?.takeIf { it.isArray }
                        ?.mapNotNull { if (it.isTextual) it.asText() else null }
                        ?.toSet()
                        .orEmpty()
                shape to approved
            }
        val rev = sites.setEditorShape(principal, workspaceId, site, type, expectedRevision, shapeRef, approvedFields)
        return statusResponse(workspaceId, site, rev, auth)
    }

    @PostMapping("/{site}/pages/{id}/activate")
    fun activatePage(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @PathVariable id: UUID,
        @RequestBody rawBody: String,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> {
        val principal = currentPrincipal()
        val auth = siteAuth(principal, workspaceId)
        auth()
        val root = PagesSystemJsonSupport.parseObject(rawBody, PagesErrorCodes.PAGE_INVALID_REQUEST)
        val version = PagesSystemJsonSupport.requireInt(root, "version")
        val expectedRevision = PagesSystemJsonSupport.requireLong(root, "expected_revision")
        val probeInputs = PagesSystemJsonSupport.optionalStringMap(root, "inputs")
        val receipt = sites.activatePage(workspaceId, site, id, version, expectedRevision, probeInputs, auth)
        return PagesSystemJsonSupport.okNoStore(
            mapOf(
                "site_id" to receipt.siteId.toString(),
                "page_id" to receipt.pageId.toString(),
                "exposed_version" to receipt.exposedVersion,
                "site_revision" to receipt.siteRevision,
            ),
        )
    }

    @PostMapping("/{site}/pages/{id}/deactivate")
    fun deactivatePage(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @PathVariable id: UUID,
        @RequestBody rawBody: String,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> {
        val principal = currentPrincipal()
        val auth = siteAuth(principal, workspaceId)
        auth()
        val root = PagesSystemJsonSupport.parseObject(rawBody, PagesErrorCodes.PAGE_INVALID_REQUEST)
        val version = PagesSystemJsonSupport.requireInt(root, "version")
        val expectedRevision = PagesSystemJsonSupport.requireLong(root, "expected_revision")
        val receipt = sites.deactivatePage(workspaceId, site, id, version, expectedRevision, auth)
        return PagesSystemJsonSupport.okNoStore(
            mapOf(
                "site_id" to receipt.siteId.toString(),
                "page_id" to receipt.pageId.toString(),
                "exposed_version" to receipt.exposedVersion,
                "site_revision" to receipt.siteRevision,
            ),
        )
    }

    @PostMapping("/{site}/reconcile")
    fun reconcile(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @RequestBody rawBody: String,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> {
        val principal = currentPrincipal()
        val auth = siteAuth(principal, workspaceId)
        auth()
        val root = PagesSystemJsonSupport.parseObject(rawBody, PagesErrorCodes.PAGE_INVALID_REQUEST)
        val expectedRevision = PagesSystemJsonSupport.requireLong(root, "expected_revision")
        val evidenceId = PagesSystemJsonSupport.requireUuid(root, "evidence_id")
        val outcome = sites.reconcile(workspaceId, site, expectedRevision, evidenceId, auth)
        return PagesSystemJsonSupport.okNoStore(statusToMap(outcome))
    }

    private fun siteAuth(
        principal: co.datapipelines.auth.AuthenticatedPrincipal,
        workspaceId: UUID,
    ): () -> Unit =
        {
            sessionAuthority.authorizeSiteManage(principal, workspaceId)
        }

    private fun statusResponse(
        workspaceId: UUID,
        siteId: UUID,
        settledRevision: Long,
        authorize: () -> Unit,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> =
        PagesSystemJsonSupport.okNoStore(
            statusToMap(statusReader.statusOrCompactReceipt(workspaceId, siteId, settledRevision, beforeDisclosure = authorize)),
        )

    private fun statusToMap(outcome: SiteStatusOutcome): Map<String, Any?> =
        when (outcome) {
            is SiteStatusOutcome.Ready -> outcome.toJsonMap()
            is SiteStatusOutcome.HeldRecovery -> outcome.toJsonMap()
            is SiteStatusOutcome.CompactPending -> outcome.toJsonMap()
        }
}

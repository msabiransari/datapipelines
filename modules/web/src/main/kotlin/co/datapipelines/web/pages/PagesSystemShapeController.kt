package co.datapipelines.web.pages

import co.datapipelines.application.pages.EditorialSessionAuthority
import co.datapipelines.application.pages.PagesAuthoringService
import co.datapipelines.auth.Permission
import co.datapipelines.auth.RequiredScope
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignTransition
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.api.ApiResponse
import co.datapipelines.web.api.currentPrincipal
import co.datapipelines.web.ui.pages.PrivatePageAccess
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

/** System JSON endpoints for shape designs and shape lifecycle verbs (#1354 A1/A2). */
@RestController
@RequestMapping("/api/system/v1/workspaces/{workspaceId}/shapes")
@Suppress("TooManyFunctions")
class PagesSystemShapeController(
    private val authoring: PagesAuthoringService,
    private val access: PrivatePageAccess,
    private val sessionAuthority: EditorialSessionAuthority,
) {
    @GetMapping
    @RequiredScope(Permission.SHAPE_READ)
    fun list(
        @PathVariable workspaceId: UUID,
        @RequestParam(defaultValue = "20") limit: Int,
        @RequestParam(required = false) cursor: String?,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> {
        val principal = currentPrincipal()
        val page =
            authoring.listDesigns(
                workspaceId = workspaceId,
                kind = DesignKind.SHAPE,
                actorId = principal.userId,
                resolveLens = { resolveShapeLens(principal, workspaceId) },
                limit = limit,
                cursor = cursor,
            )
        return PagesSystemJsonSupport.okNoStore(PagesSystemJsonSupport.designListToMap(page))
    }

    @GetMapping("/{id}")
    @RequiredScope(Permission.SHAPE_READ)
    fun detail(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestParam(required = false) version: Int?,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> {
        val principal = currentPrincipal()
        val view =
            authoring.getDesign(
                workspaceId = workspaceId,
                kind = DesignKind.SHAPE,
                id = id,
                requestedVersion = version,
                resolveLens = { resolveShapeLens(principal, workspaceId) },
            )
        return PagesSystemJsonSupport.okNoStore(PagesSystemJsonSupport.designDetailToMap(view))
    }

    @PostMapping
    @RequiredScope(Permission.SHAPE_EDIT)
    fun create(
        @PathVariable workspaceId: UUID,
        @RequestBody rawBody: String,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> {
        val principal = currentPrincipal()
        val root = PagesSystemJsonSupport.parseObject(rawBody, PagesErrorCodes.SHAPE_INVALID_DESIGN)
        val bodyBytes = PagesSystemJsonSupport.extractDesignBodyBytes(root, DesignKind.SHAPE)
        val receipt =
            authoring.createDesign(workspaceId, DesignKind.SHAPE, principal.userId, bodyBytes) {
                sessionAuthority.authorizeWorkspacePermission(principal, workspaceId, Permission.SHAPE_EDIT)
            }
        return PagesSystemJsonSupport.createdNoStore(PagesSystemJsonSupport.designReceiptToMap(receipt))
    }

    @PutMapping("/{id}")
    @RequiredScope(Permission.SHAPE_EDIT)
    fun replace(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestBody rawBody: String,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> {
        val principal = currentPrincipal()
        val root = PagesSystemJsonSupport.parseObject(rawBody, PagesErrorCodes.SHAPE_INVALID_DESIGN)
        val expectedHash = PagesSystemJsonSupport.optionalString(root, "expected_hash", PagesErrorCodes.PAGE_INVALID_REQUEST)
        val bodyBytes = PagesSystemJsonSupport.extractDesignBodyBytes(root, DesignKind.SHAPE)
        val receipt =
            authoring.replaceDesign(workspaceId, DesignKind.SHAPE, id, principal.userId, bodyBytes, expectedHash) {
                sessionAuthority.authorizeWorkspacePermission(principal, workspaceId, Permission.SHAPE_EDIT)
            }
        return PagesSystemJsonSupport.okNoStore(PagesSystemJsonSupport.designReceiptToMap(receipt))
    }

    @PostMapping("/validate")
    @RequiredScope(Permission.SHAPE_EDIT)
    fun validate(
        @PathVariable workspaceId: UUID,
        @RequestBody rawBody: String,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> {
        val principal = currentPrincipal()
        val root = PagesSystemJsonSupport.parseObject(rawBody, PagesErrorCodes.SHAPE_INVALID_DESIGN)
        val bodyBytes = PagesSystemJsonSupport.extractDesignBodyBytes(root, DesignKind.SHAPE)
        val res =
            authoring.validateDesign(workspaceId, DesignKind.SHAPE, bodyBytes) {
                sessionAuthority.authorizeWorkspacePermission(principal, workspaceId, Permission.SHAPE_EDIT)
            }
        return PagesSystemJsonSupport.okNoStore(
            mapOf("valid" to res.valid, "issues" to res.issues, "requirements" to res.requirements),
        )
    }

    @PostMapping("/{id}/release")
    @RequiredScope(Permission.SHAPE_RELEASE)
    fun release(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestBody rawBody: String,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> = lifecycle(workspaceId, id, DesignTransition.RELEASE, rawBody)

    @PostMapping("/{id}/switch")
    @RequiredScope(Permission.SHAPE_RELEASE)
    fun switchVersion(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestBody rawBody: String,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> = lifecycle(workspaceId, id, DesignTransition.SWITCH, rawBody)

    @PostMapping("/{id}/discard")
    @RequiredScope(Permission.SHAPE_RELEASE)
    fun discard(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestBody rawBody: String,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> = lifecycle(workspaceId, id, DesignTransition.DISCARD, rawBody)

    @PostMapping("/{id}/restore")
    @RequiredScope(Permission.SHAPE_RELEASE)
    fun restore(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestBody rawBody: String,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> = lifecycle(workspaceId, id, DesignTransition.RESTORE, rawBody)

    @PostMapping("/{id}/purge")
    @RequiredScope(Permission.SHAPE_RELEASE)
    fun purge(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestBody rawBody: String,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> = lifecycle(workspaceId, id, DesignTransition.PURGE, rawBody)

    private fun lifecycle(
        workspaceId: UUID,
        id: UUID,
        verb: DesignTransition,
        rawBody: String,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> {
        val principal = currentPrincipal()
        PagesSystemJsonSupport.verifyHumanPermission(sessionAuthority, principal, workspaceId, Permission.SHAPE_RELEASE)
        val root = PagesSystemJsonSupport.parseObject(rawBody, PagesErrorCodes.PAGE_INVALID_REQUEST)
        val version = PagesSystemJsonSupport.requireInt(root, "version")
        val expectedHash = PagesSystemJsonSupport.requireString(root, "expected_hash")
        val expectedRevision = PagesSystemJsonSupport.requireLong(root, "expected_revision")
        val receipt =
            authoring.lifecycleTransition(
                workspaceId = workspaceId,
                kind = DesignKind.SHAPE,
                id = id,
                verb = verb,
                version = version,
                expectedHash = expectedHash,
                expectedRevision = expectedRevision,
                expectedSiteRevision = null,
                exposeFirst = false,
                probeInputs = null,
                actorId = principal.userId,
                authorizeWrite = {
                    PagesSystemJsonSupport.verifyHumanPermission(sessionAuthority, principal, workspaceId, Permission.SHAPE_RELEASE)
                },
            )
        return PagesSystemJsonSupport.okNoStore(PagesSystemJsonSupport.lifecycleReceiptToMap(receipt, includeSiteFields = false))
    }

    private fun resolveShapeLens(
        principal: co.datapipelines.auth.AuthenticatedPrincipal,
        workspaceId: UUID,
    ): ReadLens {
        sessionAuthority.authorizeWorkspacePermission(principal, workspaceId, Permission.SHAPE_READ)
        val view =
            access.view(workspaceId, Permission.SHAPE_READ) ?: throw DatapipelinesException("workspace.not_found", "Workspace not found")
        if (!view.shapesAvailable) {
            throw DatapipelinesException(PipelineErrorCodes.Navigation.VIEW_UNAVAILABLE, "Promotion view unavailable")
        }
        return view.shapes
    }
}

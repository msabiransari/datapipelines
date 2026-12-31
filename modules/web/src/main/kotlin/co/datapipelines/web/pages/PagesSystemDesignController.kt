package co.datapipelines.web.pages

import co.datapipelines.application.pages.EditorialSessionAuthority
import co.datapipelines.application.pages.LivePreviewCommand
import co.datapipelines.application.pages.LivePreviewMintOutcome
import co.datapipelines.application.pages.LivePreviewMintRequest
import co.datapipelines.application.pages.PagesAuthoringService
import co.datapipelines.application.pages.PreviewSessionBinding
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.JwtService
import co.datapipelines.auth.OidcSuccessHandler
import co.datapipelines.auth.Permission
import co.datapipelines.auth.RequiredScope
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignTransition
import co.datapipelines.pages.PagesChannel
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PreviewRecordsMode
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.api.ApiResponse
import co.datapipelines.web.api.currentPrincipal
import co.datapipelines.web.ui.pages.PrivatePageAccess
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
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
 * System JSON endpoints for page catalog, page designs, page lifecycle verbs, and live preview minting (#1354 A1–A3).
 *
 * Workspace confinement runs in `ScopeInterceptor` before role checks; catalog reads never consult promotion targets.
 */
@RestController
@RequestMapping("/api/system/v1/workspaces/{workspaceId}/pages")
@Suppress("LongParameterList", "TooManyFunctions")
class PagesSystemDesignController(
    private val authoring: PagesAuthoringService,
    private val access: PrivatePageAccess,
    private val sessionAuthority: EditorialSessionAuthority,
    private val livePreview: LivePreviewCommand,
    private val jwtService: JwtService,
    private val authProperties: AuthProperties,
    private val jdbc: NamedParameterJdbcTemplate,
) {
    @GetMapping("/catalog")
    @RequiredScope(Permission.PAGE_READ)
    fun catalog(
        @PathVariable workspaceId: UUID,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> {
        val principal = currentPrincipal()
        val cat =
            authoring.catalog(workspaceId) {
                sessionAuthority.authorizeWorkspacePermission(principal, workspaceId, Permission.PAGE_READ)
            }
        return PagesSystemJsonSupport.okNoStore(
            mapOf(
                "format_version" to cat.formatVersion,
                "layouts" to cat.layouts,
                "components" to cat.components,
                "types" to cat.types,
            ),
        )
    }

    @GetMapping
    @RequiredScope(Permission.PAGE_READ)
    fun list(
        @PathVariable workspaceId: UUID,
        @RequestParam(defaultValue = "20") limit: Int,
        @RequestParam(required = false) cursor: String?,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> {
        val principal = currentPrincipal()
        val page =
            authoring.listDesigns(
                workspaceId = workspaceId,
                kind = DesignKind.PAGE,
                actorId = principal.userId,
                resolveLens = { resolvePageLens(principal, workspaceId) },
                limit = limit,
                cursor = cursor,
            )
        return PagesSystemJsonSupport.okNoStore(PagesSystemJsonSupport.designListToMap(page))
    }

    @GetMapping("/{id}")
    @RequiredScope(Permission.PAGE_READ)
    fun detail(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestParam(required = false) version: Int?,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> {
        val principal = currentPrincipal()
        val view =
            authoring.getDesign(
                workspaceId = workspaceId,
                kind = DesignKind.PAGE,
                id = id,
                requestedVersion = version,
                resolveLens = { resolvePageLens(principal, workspaceId) },
            )
        return PagesSystemJsonSupport.okNoStore(PagesSystemJsonSupport.designDetailToMap(view))
    }

    @PostMapping
    @RequiredScope(Permission.PAGE_EDIT)
    fun create(
        @PathVariable workspaceId: UUID,
        @RequestBody rawBody: String,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> {
        val principal = currentPrincipal()
        val root = PagesSystemJsonSupport.parseObject(rawBody, PagesErrorCodes.PAGE_INVALID_DESIGN)
        val bodyBytes = PagesSystemJsonSupport.extractDesignBodyBytes(root, DesignKind.PAGE)
        val receipt =
            authoring.createDesign(workspaceId, DesignKind.PAGE, principal.userId, bodyBytes) {
                sessionAuthority.authorizeWorkspacePermission(principal, workspaceId, Permission.PAGE_EDIT)
            }
        return PagesSystemJsonSupport.createdNoStore(PagesSystemJsonSupport.designReceiptToMap(receipt))
    }

    @PutMapping("/{id}")
    @RequiredScope(Permission.PAGE_EDIT)
    fun replace(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestBody rawBody: String,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> {
        val principal = currentPrincipal()
        val root = PagesSystemJsonSupport.parseObject(rawBody, PagesErrorCodes.PAGE_INVALID_DESIGN)
        val expectedHash = PagesSystemJsonSupport.optionalString(root, "expected_hash", PagesErrorCodes.PAGE_INVALID_REQUEST)
        val bodyBytes = PagesSystemJsonSupport.extractDesignBodyBytes(root, DesignKind.PAGE)
        val receipt =
            authoring.replaceDesign(workspaceId, DesignKind.PAGE, id, principal.userId, bodyBytes, expectedHash) {
                sessionAuthority.authorizeWorkspacePermission(principal, workspaceId, Permission.PAGE_EDIT)
            }
        return PagesSystemJsonSupport.okNoStore(PagesSystemJsonSupport.designReceiptToMap(receipt))
    }

    @PostMapping("/validate")
    @RequiredScope(Permission.PAGE_EDIT)
    fun validate(
        @PathVariable workspaceId: UUID,
        @RequestBody rawBody: String,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> {
        val principal = currentPrincipal()
        val root = PagesSystemJsonSupport.parseObject(rawBody, PagesErrorCodes.PAGE_INVALID_DESIGN)
        val bodyBytes = PagesSystemJsonSupport.extractDesignBodyBytes(root, DesignKind.PAGE)
        val res =
            authoring.validateDesign(workspaceId, DesignKind.PAGE, bodyBytes) {
                sessionAuthority.authorizeWorkspacePermission(principal, workspaceId, Permission.PAGE_EDIT)
            }
        return PagesSystemJsonSupport.okNoStore(
            mapOf("valid" to res.valid, "issues" to res.issues, "requirements" to res.requirements),
        )
    }

    @PostMapping("/{id}/release")
    @RequiredScope(Permission.PAGE_RELEASE)
    fun release(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestBody rawBody: String,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> = lifecycle(workspaceId, id, DesignTransition.RELEASE, rawBody)

    @PostMapping("/{id}/switch")
    @RequiredScope(Permission.PAGE_RELEASE)
    fun switchVersion(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestBody rawBody: String,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> = lifecycle(workspaceId, id, DesignTransition.SWITCH, rawBody)

    @PostMapping("/{id}/discard")
    @RequiredScope(Permission.PAGE_RELEASE)
    fun discard(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestBody rawBody: String,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> = lifecycle(workspaceId, id, DesignTransition.DISCARD, rawBody)

    @PostMapping("/{id}/restore")
    @RequiredScope(Permission.PAGE_RELEASE)
    fun restore(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestBody rawBody: String,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> = lifecycle(workspaceId, id, DesignTransition.RESTORE, rawBody)

    @PostMapping("/{id}/purge")
    @RequiredScope(Permission.PAGE_RELEASE)
    fun purge(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestBody rawBody: String,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> = lifecycle(workspaceId, id, DesignTransition.PURGE, rawBody)

    @PostMapping("/{id}/preview")
    @RequiredScope(Permission.PAGE_PREVIEW)
    fun preview(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestBody rawBody: String,
        request: HttpServletRequest,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> {
        val principal = currentPrincipal()
        val parsed = parsePreviewRequest(workspaceId, id, rawBody)
        val sessionId = bindRestPreviewSession(request, principal, workspaceId)
        val outcome =
            livePreview.mint(
                LivePreviewMintRequest(
                    workspaceId = workspaceId,
                    siteId = parsed.siteId,
                    pageId = id,
                    requestedVersion = parsed.version,
                    expectedBodyHash = parsed.expectedHash,
                    rawQuery = parsed.rawQuery,
                    detail = parsed.detail,
                    sessionId = sessionId,
                    actorId = principal.userId,
                    channel = PagesChannel.REST,
                    recordsMode = parsed.recordsMode,
                ),
            )
        return when (outcome) {
            is LivePreviewMintOutcome.Minted -> {
                val reviewUrl = "/pages-admin/$workspaceId/pages/$id/preview?version=${outcome.snapshot.pageVersion}"
                PagesSystemJsonSupport.okNoStore(
                    mapOf(
                        "handoff" to outcome.token,
                        "preview_origin" to outcome.previewOrigin.url,
                        "exchange_url" to "${outcome.previewOrigin.url}/preview/exchange",
                        "expires_at" to outcome.expiresAtEpochSeconds,
                        "version" to outcome.snapshot.pageVersion,
                        "records" to outcome.snapshot.recordsMode.wire,
                        "review_url" to reviewUrl,
                    ),
                )
            }

            is LivePreviewMintOutcome.Refused -> {
                val details = outcome.setting?.let { mapOf("setting" to it) }.orEmpty()
                throw DatapipelinesException(outcome.code, outcome.message, details)
            }
        }
    }

    private data class ParsedPreviewRequest(
        val version: Int?,
        val expectedHash: String,
        val recordsMode: PreviewRecordsMode,
        val rawQuery: Map<String, List<String>>,
        val detail: String?,
        val siteId: UUID,
    )

    private fun parsePreviewRequest(
        workspaceId: UUID,
        id: UUID,
        rawBody: String,
    ): ParsedPreviewRequest {
        val root = PagesSystemJsonSupport.parseObject(rawBody, PagesErrorCodes.PAGE_INVALID_REQUEST)
        val version = PagesSystemJsonSupport.optionalInt(root, "version")
        val expectedHash = PagesSystemJsonSupport.requireString(root, "expected_hash")
        val recordsMode =
            PreviewRecordsMode.parseOrNull(PagesSystemJsonSupport.optionalString(root, "records"))
                ?: throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Field 'records' must be 'published' or 'working'")
        val rawQuery = PagesSystemJsonSupport.parseRawQueryMap(root)
        val detail = PagesSystemJsonSupport.optionalString(root, "detail")
        val siteId =
            PagesSystemJsonSupport
                .optionalString(root, "site_id")
                ?.let { PagesSystemJsonSupport.parseCanonicalUuid(it, "site_id") }
                ?: resolveSiteForPage(workspaceId, id, version)
        return ParsedPreviewRequest(version, expectedHash, recordsMode, rawQuery, detail, siteId)
    }

    private fun bindRestPreviewSession(
        request: HttpServletRequest,
        principal: AuthenticatedPrincipal,
        workspaceId: UUID,
    ): String {
        val rawSessionJwt = request.cookies?.firstOrNull { it.name == OidcSuccessHandler.SESSION_COOKIE }?.value
        return PreviewSessionBinding.bindFromSessionCookie(
            rawJwt = rawSessionJwt,
            principal = principal,
            workspaceId = workspaceId,
            channel = PagesChannel.REST,
            jwtService = jwtService,
            authProperties = authProperties,
        ) ?: throw DatapipelinesException(co.datapipelines.auth.AuthErrorCodes.SESSION_INVALID, "Valid interactive session required")
    }

    private fun lifecycle(
        workspaceId: UUID,
        id: UUID,
        verb: DesignTransition,
        rawBody: String,
    ): ResponseEntity<ApiResponse<Map<String, Any?>>> {
        val principal = currentPrincipal()
        PagesSystemJsonSupport.verifyHumanPermission(sessionAuthority, principal, workspaceId, Permission.PAGE_RELEASE)
        val root = PagesSystemJsonSupport.parseObject(rawBody, PagesErrorCodes.PAGE_INVALID_REQUEST)
        val version = PagesSystemJsonSupport.requireInt(root, "version")
        val expectedHash = PagesSystemJsonSupport.requireString(root, "expected_hash")
        val expectedRevision = PagesSystemJsonSupport.requireLong(root, "expected_revision")
        val expectedSiteRevision = PagesSystemJsonSupport.optionalLong(root, "expected_site_revision")
        val exposeFirst = PagesSystemJsonSupport.optionalBoolean(root, "expose_first", default = false)
        val probeInputs = PagesSystemJsonSupport.optionalStringMap(root, "inputs")
        val receipt =
            authoring.lifecycleTransition(
                workspaceId = workspaceId,
                kind = DesignKind.PAGE,
                id = id,
                verb = verb,
                version = version,
                expectedHash = expectedHash,
                expectedRevision = expectedRevision,
                expectedSiteRevision = expectedSiteRevision,
                exposeFirst = exposeFirst,
                probeInputs = probeInputs,
                actorId = principal.userId,
                authorizeWrite = {
                    PagesSystemJsonSupport.verifyHumanPermission(sessionAuthority, principal, workspaceId, Permission.PAGE_RELEASE)
                },
            )
        return PagesSystemJsonSupport.okNoStore(PagesSystemJsonSupport.lifecycleReceiptToMap(receipt, includeSiteFields = true))
    }

    private fun resolvePageLens(
        principal: co.datapipelines.auth.AuthenticatedPrincipal,
        workspaceId: UUID,
    ): ReadLens {
        sessionAuthority.authorizeWorkspacePermission(principal, workspaceId, Permission.PAGE_READ)
        val view =
            access.view(workspaceId, Permission.PAGE_READ) ?: throw DatapipelinesException("workspace.not_found", "Workspace not found")
        if (!view.pagesAvailable) {
            throw DatapipelinesException(PipelineErrorCodes.Navigation.VIEW_UNAVAILABLE, "Promotion view unavailable")
        }
        return view.pages
    }

    private fun resolveSiteForPage(
        workspaceId: UUID,
        pageId: UUID,
        requestedVersion: Int? = null,
    ): UUID {
        val versionFilter = if (requestedVersion != null) "AND pv.version = :ver" else ""
        val sql =
            """
            SELECT s.id FROM sites s
              LEFT JOIN site_routes r ON r.workspace_id = s.workspace_id AND r.site_id = s.id AND r.page_id = :pageId
             WHERE s.workspace_id = :ws
               AND (r.page_id IS NOT NULL OR s.name = (
                   SELECT pv.body_json->>'site' FROM page_versions pv
                    WHERE pv.workspace_id = :ws AND pv.object_id = :pageId $versionFilter
                    ORDER BY pv.version DESC LIMIT 1
               ))
             ORDER BY (s.name = (
                   SELECT pv.body_json->>'site' FROM page_versions pv
                    WHERE pv.workspace_id = :ws AND pv.object_id = :pageId $versionFilter
                    ORDER BY pv.version DESC LIMIT 1
             )) DESC, (r.page_id IS NOT NULL) DESC, s.id
             LIMIT 1
            """.trimIndent()
        val params =
            buildMap<String, Any> {
                put("ws", workspaceId)
                put("pageId", pageId)
                if (requestedVersion != null) put("ver", requestedVersion)
            }
        return jdbc
            .query(sql, params) { rs, _ -> rs.getObject(1, UUID::class.java) }
            .firstOrNull()
            ?: UUID(0L, 0L)
    }
}

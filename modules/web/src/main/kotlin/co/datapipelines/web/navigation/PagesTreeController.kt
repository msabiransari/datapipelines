package co.datapipelines.web.navigation

import co.datapipelines.application.lens.PromoterLens
import co.datapipelines.application.pages.DesignBrowser
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.Permission
import co.datapipelines.auth.RequiredScope
import co.datapipelines.pipeline.NavigationFamily
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.api.ApiResponse
import co.datapipelines.web.api.currentPrincipal
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/** Production System reads use just the request's selected workspace and the promotion view of this actor. */
@RestController
class PagesTreeController(
    private val lens: PromoterLens,
    private val designs: DesignBrowser,
) {
    private val projection = TreeProjection()

    @GetMapping("/api/system/v1/workspaces/{workspaceId}/pages/tree")
    @RequiredScope(Permission.PAGE_READ)
    fun pagesTree(
        @PathVariable workspaceId: UUID,
        @RequestParam(defaultValue = "") root: String,
        @RequestParam(required = false) parent: String?,
        @RequestParam(required = false) cursor: String?,
    ): ResponseEntity<ApiResponse<TreePage>> = selected(workspaceId, root, parent ?: root, null, cursor)

    @GetMapping("/api/system/v1/workspaces/{workspaceId}/pages/tree/search")
    @RequiredScope(Permission.PAGE_READ)
    fun pagesSearch(
        @PathVariable workspaceId: UUID,
        @RequestParam(defaultValue = "") root: String,
        @RequestParam q: String,
        @RequestParam(required = false) cursor: String?,
    ): ResponseEntity<ApiResponse<TreePage>> = selected(workspaceId, root, root, q, cursor)

    private fun selected(
        workspaceId: UUID,
        root: String,
        parent: String,
        query: String?,
        cursor: String?,
    ): ResponseEntity<ApiResponse<TreePage>> {
        val principal = verifiedSession(workspaceId)
        val view = lens.viewFor(principal)
        val admitted = view.pages
        if (!view.pagesAvailable) {
            throw DatapipelinesException(PipelineErrorCodes.Navigation.VIEW_UNAVAILABLE, "Navigation view is unavailable; retry")
        }
        val tree =
            projection.page(
                NavigationFamily.PAGES,
                workspaceId,
                principal.userId,
                admitted,
                root,
                parent,
                query,
                cursor,
                load = designs::navigation,
            )
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.of(tree))
    }

    private fun verifiedSession(workspaceId: UUID): co.datapipelines.auth.AuthenticatedPrincipal {
        val principal = currentPrincipal()
        if (principal.workspace?.id != workspaceId) {
            throw DatapipelinesException("workspace.not_found", "Workspace not found")
        }
        if (principal.authMethod != AuthMethod.OIDC) {
            throw DatapipelinesException(PipelineErrorCodes.Auth.SESSION_REQUIRED, "Navigation requires an interactive session")
        }
        return principal
    }
}

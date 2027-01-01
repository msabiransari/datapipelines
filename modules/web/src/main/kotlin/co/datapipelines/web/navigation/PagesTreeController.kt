package co.datapipelines.web.navigation

import co.datapipelines.application.pages.DesignBrowser
import co.datapipelines.auth.Permission
import co.datapipelines.auth.RequiredScope
import co.datapipelines.pipeline.NavigationFamily
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.api.ApiResponse
import co.datapipelines.web.api.currentPrincipal
import co.datapipelines.web.ui.pages.PrivatePageAccess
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
    private val access: PrivatePageAccess,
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
        val principal = currentPrincipal()
        val admitted = visible(workspaceId)
        val pin = designs.pin(workspaceId)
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
        if (pin != null) {
            if (visible(workspaceId) != admitted) unavailable()
            designs.revalidate(pin)
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.of(tree))
    }

    private fun visible(workspaceId: UUID): ReadLens {
        val view = access.view(workspaceId) ?: throw DatapipelinesException("workspace.not_found", "Workspace not found")
        val admitted = view.pages
        if (!view.pagesAvailable) unavailable()
        return admitted
    }

    private fun unavailable(): Nothing =
        throw DatapipelinesException(PipelineErrorCodes.Navigation.VIEW_UNAVAILABLE, "Navigation view is unavailable; retry")
}

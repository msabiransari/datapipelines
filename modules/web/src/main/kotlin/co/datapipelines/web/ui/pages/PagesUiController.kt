package co.datapipelines.web.ui.pages

import co.datapipelines.application.pages.EditorialSessionAuthority
import co.datapipelines.application.pages.PagesAuthoringService
import co.datapipelines.auth.Permission
import co.datapipelines.auth.RequiredScope
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignStatus
import co.datapipelines.pages.PagesTextKey
import co.datapipelines.pages.PagesTextProvider
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.api.currentPrincipal
import co.datapipelines.web.ui.ShellPage
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.beans.factory.ObjectProvider
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.server.ResponseStatusException
import java.util.UUID

private const val COLLECTION = "/pages-admin/{workspaceId}/pages"

@Controller
class PagesUiController(
    private val saved: PrivateDisclosure,
    private val authoring: ObjectProvider<PagesAuthoringService>? = null,
    private val sessionAuthority: ObjectProvider<EditorialSessionAuthority>? = null,
    private val text: PagesTextProvider = PagesTextProvider.ENGLISH,
) : ShellPage {
    @GetMapping(COLLECTION)
    @RequiredScope(Permission.PAGE_READ)
    fun index(
        @PathVariable workspaceId: UUID,
        request: HttpServletRequest,
        response: HttpServletResponse,
        model: Model,
    ): String = display(workspaceId, null, request, response, model)

    @GetMapping("$COLLECTION/{id}")
    @RequiredScope(Permission.PAGE_READ)
    fun detail(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        request: HttpServletRequest,
        response: HttpServletResponse,
        model: Model,
    ): String = display(workspaceId, id, request, response, model)

    private fun requestedVersion(request: HttpServletRequest): Int? {
        val versions = request.getParameterValues("version") ?: return null
        val value = versions.singleOrNull()
        return value?.toIntOrNull()?.takeIf { it > 0 && it.toString() == value }
            ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST)
    }

    private fun display(
        workspaceId: UUID,
        id: UUID?,
        request: HttpServletRequest,
        response: HttpServletResponse,
        model: Model,
    ): String {
        response.setHeader("Cache-Control", "private, no-store")
        PagesUiSupport.stampCommon(model, text)
        model.addAttribute("workspaceId", workspaceId)
        model.addAttribute("sampleLabel", text.text(PagesTextKey.DEMO_SAMPLE_DATA))
        model.addAttribute("pagesRoot", "/pages-admin/$workspaceId/pages")
        val rows =
            try {
                saved.choices(workspaceId, id)
            } catch (failure: SampleRefusal) {
                if (failure.status != HttpServletResponse.SC_SERVICE_UNAVAILABLE ||
                    id != null
                ) {
                    throw ResponseStatusException(HttpStatus.NOT_FOUND)
                }
                model.addAttribute("unavailable", true)
                emptyList()
            } catch (ex: DatapipelinesException) {
                PagesUiSupport.applyError(model, response, ex, text)
                return "pages/error"
            }
        if (id != null && rows.isEmpty()) throw ResponseStatusException(HttpStatus.NOT_FOUND)
        val choices = if (id == null) rows.distinctBy { it.id } else rows
        val number = requestedVersion(request)
        val selected = if (id == null) null else select(choices, number)
        val unmet =
            if (id != null && selected != null) {
                runCatching {
                    val principal = currentPrincipal()
                    authoring
                        ?.ifAvailable
                        ?.getDesign(
                            workspaceId,
                            DesignKind.PAGE,
                            id,
                            selected.version,
                            {
                                sessionAuthority?.ifAvailable?.authorizeWorkspacePermission(principal, workspaceId, Permission.PAGE_READ)
                                ReadLens.Everything
                            },
                        )?.unmetRequirements
                }.getOrNull().orEmpty()
            } else {
                emptyList()
            }
        model.addAttribute("choices", choices)
        model.addAttribute("detail", id != null)
        model.addAttribute("selected", selected)
        model.addAttribute("unmetRequirements", unmet)
        return "pages/saved"
    }

    private fun select(
        choices: List<SavedChoice>,
        version: Int?,
    ): SavedChoice? {
        if (version != null) {
            return choices.firstOrNull { it.version == version } ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
        }
        return choices.firstOrNull { it.current } ?: choices.firstOrNull { it.status == DesignStatus.DRAFT }
    }
}

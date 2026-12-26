package co.datapipelines.web.ui.pages

import co.datapipelines.auth.Permission
import co.datapipelines.auth.RequiredScope
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignStatus
import co.datapipelines.pages.SampleResult
import co.datapipelines.web.ui.ThemeResolver
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.server.ResponseStatusException
import java.util.UUID

private const val COLLECTION = "/pages-admin/{workspaceId}/pages"

@Controller
class PagesUiController(
    private val saved: SavedPages,
    private val theme: ThemeResolver,
) {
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

    private fun display(
        workspaceId: UUID,
        id: UUID?,
        request: HttpServletRequest,
        response: HttpServletResponse,
        model: Model,
    ): String {
        response.setHeader("Cache-Control", "no-store")
        model.addAttribute("activeTheme", theme.resolve(request))
        model.addAttribute("pagesRoot", "/pages-admin/$workspaceId/pages")
        val rows =
            try {
                saved.choices(workspaceId, id)
            } catch (failure: SampleRefusal) {
                if (failure.status != 503 || id != null) throw ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND)
                model.addAttribute("unavailable", true)
                emptyList()
            }
        if (id != null && rows.isEmpty()) throw ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND)
        val choices = if (id == null) rows.distinctBy { it.id } else rows
        val number = request.getParameter("version")
        val selected =
            when {
                id == null -> null
                number != null -> choices.firstOrNull { it.version.toString() == number }
                else -> choices.firstOrNull { it.current } ?: choices.firstOrNull { it.status == DesignStatus.DRAFT }
            }
        model.addAttribute("choices", choices)
        model.addAttribute("detail", id != null)
        model.addAttribute("selected", selected)
        return "pages/saved"
    }
}

@Controller
class PagesSampleController(
    private val saved: SavedPages,
    private val documents: SampleDocuments,
) {
    @GetMapping("/pages-admin/{workspaceId}/pages/{id}/sample")
    @RequiredScope(Permission.PAGE_READ)
    fun sample(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        val started = System.nanoTime()
        val address = DesignAddress(workspaceId, DesignKind.PAGE, id)
        when (val result = saved.sample(address, SampleSelection.parse(request), started)) {
            is SampleResult.Document -> documents.send(response, result)
            SampleResult.Overflow -> documents.refuse(response, 413, SampleResult.Overflow.setting)
        }
    }

    @ExceptionHandler(SampleRefusal::class)
    fun refusal(
        failure: SampleRefusal,
        response: HttpServletResponse,
    ) = documents.refuse(response, failure.status, failure.setting)

    @ExceptionHandler(org.springframework.web.method.annotation.MethodArgumentTypeMismatchException::class)
    fun malformed(response: HttpServletResponse) = documents.write(response, 400)

    @ExceptionHandler(Exception::class)
    fun fault(response: HttpServletResponse) = documents.write(response, 500)
}

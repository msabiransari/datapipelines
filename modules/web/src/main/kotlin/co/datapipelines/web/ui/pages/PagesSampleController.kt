package co.datapipelines.web.ui.pages

import co.datapipelines.auth.Permission
import co.datapipelines.auth.RequiredScope
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.SampleResult
import co.datapipelines.web.api.clientDisconnected
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Controller
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.ResponseBody
import org.springframework.web.servlet.HandlerMapping
import java.util.UUID

@Controller
class PagesSampleController(
    private val saved: SavedPages,
    private val documents: SampleDocuments,
) {
    @GetMapping("/pages-admin/{workspaceId}/pages/{id}/sample")
    @ResponseBody
    @RequiredScope(Permission.PAGE_READ)
    fun sample(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        val started = System.nanoTime()
        val address = DesignAddress(workspaceId, DesignKind.PAGE, id)
        val selection = SampleSelection.parse(request)
        val result = saved.sample(address, selection, started)
        saved.verifyDisclosure(address, selection, started)
        when (result) {
            is SampleResult.Document -> {
                documents.send(response, result)
            }

            SampleResult.Overflow -> {
                documents.refuse(
                    response,
                    HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE,
                    SampleResult.Overflow.setting,
                )
            }
        }
    }

    @ExceptionHandler(SampleRefusal::class)
    @ResponseBody
    fun refusal(
        failure: SampleRefusal,
        response: HttpServletResponse,
    ) = documents.refuse(response, failure.status, failure.setting)

    @ExceptionHandler(org.springframework.web.method.annotation.MethodArgumentTypeMismatchException::class)
    @ResponseBody
    fun malformed(response: HttpServletResponse) = documents.write(response, HttpServletResponse.SC_BAD_REQUEST)

    @ExceptionHandler(Exception::class)
    @ResponseBody
    fun fault(
        error: Exception,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        if (clientDisconnected(error, request, log)) return
        val variables = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE) as? Map<*, *>
        val causes = generateSequence<Throwable>(error) { it.cause }.take(MAX_CAUSES).toList()
        log.error(
            "500 {} workspace={} page={} failures={} at {}",
            request.method,
            parsedId(variables?.get("workspaceId")),
            parsedId(variables?.get("id")),
            causes.joinToString(" -> ") { it.javaClass.name },
            causes
                .last()
                .stackTrace
                .firstOrNull()
                ?.toString() ?: "-",
        )
        documents.write(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR)
    }

    private fun parsedId(value: Any?): String {
        val raw = value as? String ?: return "-"
        return try {
            UUID.fromString(raw).toString()
        } catch (_: IllegalArgumentException) {
            "-"
        }
    }

    private companion object {
        const val MAX_CAUSES = 8
        val log = LoggerFactory.getLogger(PagesSampleController::class.java)
    }
}

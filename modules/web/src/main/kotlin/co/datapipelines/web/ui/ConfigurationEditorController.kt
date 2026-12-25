package co.datapipelines.web.ui

import co.datapipelines.auth.Permission
import co.datapipelines.auth.RequiredScope
import co.datapipelines.web.api.currentPrincipal
import co.datapipelines.web.configuration.ConfigurationSessionAccess
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpHeaders
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping

/** The editor shell carries no values. The configuration API authorizes every read and mutation separately. */
@Controller
class ConfigurationEditorController(
    private val access: ConfigurationSessionAccess,
) : ShellPage {
    @GetMapping("/admin/configuration")
    @RequiredScope(Permission.CONFIGURATION_MANAGE)
    fun configuration(
        model: Model,
        response: HttpServletResponse,
    ): String? {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store")
        val principal = currentPrincipal()
        val refusal = access.refusalNow(principal)
        if (refusal != null) {
            response.status = refusal.status
            response.flushBuffer()
            return null
        }
        model.addAttribute("isSuperAdmin", principal.isSuperAdmin)
        return "admin/configuration"
    }
}

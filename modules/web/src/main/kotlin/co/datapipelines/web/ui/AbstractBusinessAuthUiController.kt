package co.datapipelines.web.ui

import co.datapipelines.application.registry.AuthRegistryFacade
import co.datapipelines.application.registry.SystemAuthProviderService
import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.auth.BusinessRequestAuthException
import co.datapipelines.auth.BusinessRequestAuthorizer
import co.datapipelines.auth.Permission
import co.datapipelines.auth.RequiredScope
import jakarta.servlet.http.HttpServletRequest
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping

/**
 * Conditional Business-side authentication administration screen (`GET /admin/auth/business`, #1293 §A.2).
 *
 * Declared `abstract` so unconditional `@ComponentScan` NEVER registers it; concrete registration
 * occurs ONLY inside [co.datapipelines.web.config.BusinessAuthWebAutoConfiguration] when both
 * `datapipelines.business.enabled=true` and a verified `BusinessBrowserCallerPort` bean are present.
 */
@Controller
abstract class AbstractBusinessAuthUiController(
    private val themeResolver: ThemeResolver,
    private val systemService: SystemAuthProviderService,
) : ShellPage {
    @GetMapping("/admin/auth/business")
    @RequiredScope(Permission.BUSINESS_AUTH_ADMIN)
    fun businessRegistry(
        model: Model,
        request: HttpServletRequest,
    ): String {
        model.addAttribute("activeTheme", themeResolver.resolve(request))
        val caller =
            request.getAttribute(BusinessRequestAuthorizer.BUSINESS_PRINCIPAL_ATTR) as? BusinessBrowserPrincipal
                ?: throw BusinessRequestAuthException(
                    status = HTTP_FORBIDDEN,
                    code = BusinessRequestAuthorizer.CODE_NOT_ALLOWED,
                    message = "Business caller required",
                    userMessage = "You do not have permission to view Business authentication administration.",
                )
        val perms = caller.grantedPermissions
        model.addAttribute("authSide", "business")
        model.addAttribute("pageContextDigest", caller.pageContextDigestHex)
        model.addAttribute("canConfigureProviders", AuthRegistryFacade.PROVIDERS_CONFIGURE_CODE in perms)
        model.addAttribute("canManageClients", AuthRegistryFacade.CLIENTS_MANAGE_CODE in perms)
        model.addAttribute("canManageServices", AuthRegistryFacade.SERVICES_MANAGE_CODE in perms)
        model.addAttribute("canManagePrincipals", AuthRegistryFacade.PRINCIPALS_MANAGE_CODE in perms)
        model.addAttribute("canManageTenants", AuthRegistryFacade.TENANTS_MANAGE_CODE in perms)
        model.addAttribute(
            "eligibleProviders",
            if (AuthRegistryFacade.PROVIDERS_CONFIGURE_CODE in perms) systemService.listEligibleProvidersForBusinessView() else emptyList(),
        )
        model.addAttribute("businessServiceActive", true)
        return "admin/auth/business"
    }

    private companion object {
        const val HTTP_FORBIDDEN = 403
    }
}

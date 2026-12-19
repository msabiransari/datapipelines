package co.datapipelines.web.ui

import co.datapipelines.application.registry.AuthRegistryFacade
import co.datapipelines.application.registry.ProviderListView
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.application.registry.SystemAuthProviderService
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.auth.BusinessRequestAuthException
import co.datapipelines.auth.BusinessRequestAuthorizer
import co.datapipelines.auth.Permission
import co.datapipelines.auth.RequiredScope
import jakarta.servlet.http.HttpServletRequest
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping

/**
 * Always-on Admin -> Auth management pages (#1293 §A.2):
 * - `/admin/auth` (shared landing; renders strictly one verified side with visible children only)
 * - `/admin/auth/system` (System-only policy and login-method status)
 * - `/admin/auth/providers` (shared providers view with strictly separate System vs Business models)
 *
 * Forms submit exclusively to the REST APIs (`/api/system/v1/admin/auth/providers` or
 * `/api/business/v1/admin/auth/...`). No Business-only data or navigation appears on the System side,
 * and no System secrets, URLs, or credentials appear on the Business side.
 */
@Controller
class AdminAuthUiController(
    private val themeResolver: ThemeResolver,
    private val systemService: SystemAuthProviderService,
    private val authProperties: AuthProperties,
) : ShellPage {
    @GetMapping("/admin/auth")
    @RequiredScope(Permission.AUTH_PROVIDERS_MANAGE)
    fun landing(
        model: Model,
        request: HttpServletRequest,
    ): String {
        model.addAttribute("activeTheme", themeResolver.resolve(request))
        val business = businessPrincipal(request)
        if (business != null) {
            return renderBusinessLanding(model, business)
        }
        val system = requireSystemPrincipal()
        val state = systemService.readStateSummary()
        model.addAttribute("authSide", "system")
        model.addAttribute("canManageSystemProviders", system.isSuperAdmin)
        model.addAttribute("canManageBusinessAuth", false)
        model.addAttribute("canConfigureBusinessProviders", false)
        model.addAttribute("registryRevision", state.registryRevision)
        model.addAttribute("configDriftDetected", state.configDriftDetected)
        model.addAttribute("configDriftSummary", state.configDriftSummary)
        model.addAttribute("localEnabled", authProperties.local.enabled)
        return "admin/auth/index"
    }

    @GetMapping("/admin/auth/system")
    @RequiredScope(Permission.AUTH_PROVIDERS_MANAGE)
    fun systemPolicy(
        model: Model,
        request: HttpServletRequest,
    ): String {
        model.addAttribute("activeTheme", themeResolver.resolve(request))
        val system = requireSystemPrincipal()
        val list = loadSystemProviders(system)
        model.addAttribute("authSide", "system")
        model.addAttribute("canManageSystemProviders", system.isSuperAdmin)
        model.addAttribute("localEnabled", authProperties.local.enabled)
        model.addAttribute("baseUrl", authProperties.baseUrl.orEmpty())
        model.addAttribute("registryRevision", list.registryRevision)
        model.addAttribute("configDriftDetected", list.configDriftDetected)
        model.addAttribute("configDriftSummary", list.configDriftSummary)
        model.addAttribute("providers", list.providers)
        return "admin/auth/system"
    }

    @GetMapping("/admin/auth/providers")
    @RequiredScope(Permission.AUTH_PROVIDERS_MANAGE)
    fun providers(
        model: Model,
        request: HttpServletRequest,
    ): String {
        model.addAttribute("activeTheme", themeResolver.resolve(request))
        val business = businessPrincipal(request)
        if (business != null) {
            if (AuthRegistryFacade.PROVIDERS_CONFIGURE_CODE !in business.grantedPermissions) {
                throw BusinessRequestAuthException(
                    status = HTTP_FORBIDDEN,
                    code = BusinessRequestAuthorizer.CODE_NOT_ALLOWED,
                    message = "Business provider page requires providers.configure",
                    userMessage = "You do not have permission to view Business provider bindings.",
                    details = mapOf("reason" to "providers_configure_required"),
                )
            }
            model.addAttribute("authSide", "business")
            model.addAttribute("canManageSystemProviders", false)
            model.addAttribute("canConfigureBusinessProviders", true)
            model.addAttribute("eligibleProviders", systemService.listEligibleProvidersForBusinessView())
            model.addAttribute("pageContextDigest", business.pageContextDigestHex)
            return "admin/auth/providers"
        }
        val system = requireSystemPrincipal()
        val list = loadSystemProviders(system)
        model.addAttribute("authSide", "system")
        model.addAttribute("canManageSystemProviders", system.isSuperAdmin)
        model.addAttribute("canConfigureBusinessProviders", false)
        model.addAttribute("registryRevision", list.registryRevision)
        model.addAttribute("configDriftDetected", list.configDriftDetected)
        model.addAttribute("configDriftSummary", list.configDriftSummary)
        model.addAttribute("providers", list.providers)
        return "admin/auth/providers"
    }

    private fun renderBusinessLanding(
        model: Model,
        business: BusinessBrowserPrincipal,
    ): String {
        if (business.grantedPermissions.isEmpty()) {
            throw BusinessRequestAuthException(
                status = HTTP_FORBIDDEN,
                code = BusinessRequestAuthorizer.CODE_NOT_ALLOWED,
                message = "No visible Business auth administration child",
                userMessage = "You do not have permission to access Business authentication administration.",
                details = mapOf("reason" to "no_visible_child"),
            )
        }
        model.addAttribute("authSide", "business")
        model.addAttribute("canManageSystemProviders", false)
        model.addAttribute("canManageBusinessAuth", true)
        model.addAttribute(
            "canConfigureBusinessProviders",
            AuthRegistryFacade.PROVIDERS_CONFIGURE_CODE in business.grantedPermissions,
        )
        model.addAttribute("pageContextDigest", business.pageContextDigestHex)
        return "admin/auth/index"
    }

    private fun loadSystemProviders(system: AuthenticatedPrincipal): ProviderListView =
        when (val outcome = systemService.listProviders(system, limit = DEFAULT_LIMIT, offset = 0)) {
            is RegistryCommandOutcome.Applied -> {
                outcome.value
            }

            is RegistryCommandOutcome.Pending, is RegistryCommandOutcome.Replayed -> {
                error("A registry read never answers ${outcome::class.simpleName}")
            }

            is RegistryCommandOutcome.Rejected -> {
                throw BusinessRequestAuthException(
                    status = outcome.status,
                    code = outcome.code,
                    message = outcome.message,
                    userMessage = outcome.message,
                    details = mapOf("reason" to outcome.reason),
                )
            }
        }

    private fun requireSystemPrincipal(): AuthenticatedPrincipal =
        SecurityContextHolder.getContext().authentication?.principal as? AuthenticatedPrincipal
            ?: throw BusinessRequestAuthException(
                status = HTTP_UNAUTHORIZED,
                code = "auth.unauthenticated",
                message = "System session required",
                userMessage = "Please sign in to continue.",
            )

    private fun businessPrincipal(request: HttpServletRequest): BusinessBrowserPrincipal? =
        request.getAttribute(BusinessRequestAuthorizer.BUSINESS_PRINCIPAL_ATTR) as? BusinessBrowserPrincipal

    private companion object {
        const val DEFAULT_LIMIT = 100
        const val HTTP_UNAUTHORIZED = 401
        const val HTTP_FORBIDDEN = 403
    }
}

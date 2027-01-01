package co.datapipelines.web.ui.pages

import co.datapipelines.application.lens.PromoterLens
import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.DesignCompilation
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.SampleStatusWriter
import co.datapipelines.auth.SecurityHeaders
import co.datapipelines.auth.WorkspaceRepository
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PagesTextKey
import co.datapipelines.pages.SampleResult
import co.datapipelines.pipeline.AuthoringGuard
import co.datapipelines.pipeline.OrgContext
import co.datapipelines.web.config.PagesProperties
import jakarta.servlet.DispatcherType
import jakarta.servlet.Filter
import jakarta.servlet.RequestDispatcher
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.Ordered
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate

class SampleDocuments(
    org: OrgContext,
) : SampleStatusWriter {
    val presentation = PagesPresentations.productionDefault(org.values[OrgContext.CURRENCY_CODE] as? String)

    override fun write(
        response: HttpServletResponse,
        status: Int,
    ) = refuse(response, status, null)

    fun refuse(
        response: HttpServletResponse,
        status: Int,
        setting: String?,
    ) {
        val title =
            when (status) {
                HttpServletResponse.SC_BAD_REQUEST -> PagesTextKey.STATUS_BAD_REQUEST
                HttpServletResponse.SC_UNAUTHORIZED -> PagesTextKey.STATUS_UNAUTHORIZED
                HttpServletResponse.SC_FORBIDDEN -> PagesTextKey.STATUS_FORBIDDEN
                HttpServletResponse.SC_NOT_FOUND -> PagesTextKey.STATUS_NOT_FOUND
                HttpServletResponse.SC_CONFLICT -> PagesTextKey.STATUS_CHANGED
                HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE -> PagesTextKey.STATUS_LIMIT_EXCEEDED
                HttpServletResponse.SC_SERVICE_UNAVAILABLE -> PagesTextKey.STATUS_UNAVAILABLE
                else -> PagesTextKey.STATUS_FAULT
            }
        send(response, Pages.statusDocuments().render(status, title, title, setting, presentation))
    }

    fun send(
        response: HttpServletResponse,
        document: SampleResult.Document,
    ) {
        if (response.isCommitted) return
        response.resetBuffer()
        response.status = document.status
        response.setHeader("Location", null)
        response.setHeader("HX-Redirect", null)
        response.setHeader("Content-Security-Policy", document.contentSecurityPolicy)
        response.setHeader("Cache-Control", "private, no-store")
        response.setHeader("X-Frame-Options", "SAMEORIGIN")
        response.setHeader("Referrer-Policy", "no-referrer")
        response.setHeader("X-Content-Type-Options", "nosniff")
        response.setHeader("X-Robots-Tag", "noindex")
        response.contentType = "text/html;charset=UTF-8"
        val bytes = document.body
        response.setContentLength(bytes.size)
        response.outputStream.write(bytes)
        response.flushBuffer()
    }
}

/** Mark the original request before authentication. Only a marked request can carry this policy to /error. */
@Configuration(proxyBeanMethods = false)
class SampleDispatchConfiguration {
    @Bean
    fun sampleDocuments(org: OrgContext): SampleDocuments = SampleDocuments(org)

    @Bean
    fun privatePageAccess(
        workspaces: WorkspaceRepository,
        factors: MfaRepository,
        providers: AuthProviderRepository,
        lens: PromoterLens,
    ): PrivatePageAccess = PrivatePageAccess(workspaces, factors, providers, lens)

    @Bean
    fun savedPages(
        jdbc: NamedParameterJdbcTemplate,
        access: PrivatePageAccess,
        properties: PagesProperties,
        compilation: DesignCompilation,
        compatibility: DesignCompatibility,
        documents: SampleDocuments,
        guard: AuthoringGuard,
    ): SavedPages = SavedPages(jdbc, access, properties, compilation, compatibility, documents, guard.developmentPosture)

    @Bean
    fun privateDisclosure(
        saved: SavedPages,
        compatibility: DesignCompatibility,
    ): PrivateDisclosure = PrivateDisclosure(saved, compatibility.continuity)

    @Bean
    fun sampleDispatch(documents: SampleDocuments): FilterRegistrationBean<Filter> =
        FilterRegistrationBean<Filter>(PagesSampleDispatchFilter(documents)).apply {
            order = Ordered.HIGHEST_PRECEDENCE + 1
            setDispatcherTypes(DispatcherType.REQUEST, DispatcherType.ERROR, DispatcherType.FORWARD)
        }
}

private const val LAST_ERROR_STATUS = 599

class PagesSampleDispatchFilter(
    private val documents: SampleDocuments,
) : Filter {
    override fun doFilter(
        request: jakarta.servlet.ServletRequest,
        response: jakarta.servlet.ServletResponse,
        chain: jakarta.servlet.FilterChain,
    ) {
        val http = request as HttpServletRequest
        val reply = response as HttpServletResponse
        if (http.dispatcherType == DispatcherType.REQUEST) SecurityHeaders.markSample(http, documents)
        if (http.dispatcherType == DispatcherType.REQUEST || !SecurityHeaders.isSample(http)) {
            chain.doFilter(request, response)
        } else {
            val error = request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE) as? Int
            val status = if (http.dispatcherType == DispatcherType.ERROR) error else reply.status
            val refusal = status?.takeIf { it in HttpServletResponse.SC_BAD_REQUEST..LAST_ERROR_STATUS }
            documents.write(reply, refusal ?: HttpServletResponse.SC_INTERNAL_SERVER_ERROR)
        }
    }
}

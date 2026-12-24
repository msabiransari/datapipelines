package co.datapipelines.integration

import co.datapipelines.auth.AuditLogger
import co.datapipelines.auth.AuthAttributes
import co.datapipelines.auth.AuthException
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.BusinessRequestAuthorizer
import co.datapipelines.auth.ClientAddressResolver
import co.datapipelines.auth.JwtService
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.OidcSuccessHandler
import co.datapipelines.auth.SharedLoginDirectoryPort
import java.time.Instant

/**
 * Runs the real `JwtAuthenticationFilter` over one request. `tests/integration-tests` compiles without the servlet and
 * Spring Security APIs (they reach it only at run time through `modules:auth`), so the filter, the request, the chain
 * and the security context are reached by name.
 */
internal object SessionFilterProbe {
    private const val FILTER_PARAMETERS = 9
    private const val SESSION_COOKIE = OidcSuccessHandler.SESSION_COOKIE

    fun filter(
        jwt: JwtService,
        mfaRepository: MfaRepository,
        props: AuthProperties,
        providers: AuthProviderRepository,
        directory: SharedLoginDirectoryPort?,
        audit: AuditLogger? = null,
    ): Any {
        val type = Class.forName("co.datapipelines.auth.JwtAuthenticationFilter")
        val constructor = type.constructors.single { it.parameterCount == FILTER_PARAMETERS }
        val clock: () -> Instant = Instant::now
        return constructor.newInstance(
            jwt,
            mfaRepository,
            props,
            ClientAddressResolver(emptyList()),
            clock,
            providers,
            BusinessRequestAuthorizer.NONE,
            directory,
            audit,
        )
    }

    /** The principal the filter installed for a request carrying [session], and the error it recorded. */
    fun present(
        filter: Any,
        session: String,
    ): Pair<AuthenticatedPrincipal?, AuthException?> = use(filter, session).let { it.principal to it.error }

    /** What one request carrying [session] got: [present]'s answer and whether the response cleared the cookie (#1337 D5). */
    data class Use(
        val principal: AuthenticatedPrincipal?,
        val error: AuthException?,
        val cookieCleared: Boolean,
    )

    fun use(
        filter: Any,
        session: String,
    ): Use {
        val holder = Class.forName("org.springframework.security.core.context.SecurityContextHolder")
        holder.getMethod("clearContext").invoke(null)
        val cookieType = Class.forName("jakarta.servlet.http.Cookie")
        val cookies =
            java.lang.reflect.Array
                .newInstance(cookieType, 1)
        val cookie = cookieType.getConstructor(String::class.java, String::class.java).newInstance(SESSION_COOKIE, session)
        java.lang.reflect.Array
            .set(cookies, 0, cookie)
        val request = mock("MockHttpServletRequest", "GET", "/api/v1/whoami")
        request.javaClass.getMethod("setCookies", cookies.javaClass).invoke(request, cookies)
        val response = mock("MockHttpServletResponse")
        filter.javaClass
            .getMethod("doFilter", servletType("ServletRequest"), servletType("ServletResponse"), servletType("FilterChain"))
            .invoke(filter, request, response, mock("MockFilterChain"))
        val context = holder.getMethod("getContext").invoke(null)
        val authentication = context.javaClass.getMethod("getAuthentication").invoke(context)
        val principal = authentication?.let { it.javaClass.getMethod("getPrincipal").invoke(it) } as? AuthenticatedPrincipal
        holder.getMethod("clearContext").invoke(null)
        val error = request.javaClass.getMethod("getAttribute", String::class.java).invoke(request, AuthAttributes.AUTH_ERROR)
        val written = response.javaClass.getMethod("getCookie", String::class.java).invoke(response, SESSION_COOKIE)
        val cleared = written != null && cookieType.getMethod("getMaxAge").invoke(written) == 0
        return Use(principal, error as? AuthException, cleared)
    }

    private fun mock(
        simpleName: String,
        vararg args: String,
    ): Any {
        val type = Class.forName("org.springframework.mock.web.$simpleName")
        return type.getConstructor(*Array(args.size) { String::class.java }).newInstance(*args)
    }

    private fun servletType(simpleName: String): Class<*> = Class.forName("jakarta.servlet.$simpleName")
}

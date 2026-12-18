package co.datapipelines.auth

import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import jakarta.servlet.http.Cookie
import jakarta.servlet.http.HttpServletRequest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.method.HandlerMethod
import java.util.Base64
import java.util.UUID

class BusinessRequestAuthorizerScopeTest {
    private val mapper = ObjectMapper()
    private val errorWriter = AuthErrorWriter(mapper)
    private val auditLogger = mockk<AuditLogger>(relaxed = true)

    private class SampleHandlers {
        @RequiredScope(Permission.AUTH_PROVIDERS_MANAGE)
        fun sharedPage() = Unit

        @RequiredScope(Permission.BUSINESS_CLIENTS_MANAGE)
        fun businessClients() = Unit

        @RequiredScope(Permission.PIPELINE_READ)
        fun systemPipelines() = Unit
    }

    @AfterEach
    fun clearContext() {
        SecurityContextHolder.clearContext()
    }

    @Test
    fun `scope interceptor admits verified Business caller on allowed routes and denies System on Business API`() {
        val bizPrincipal =
            BusinessBrowserPrincipal(
                subjectPrincipalId = UUID.randomUUID(),
                clientId = UUID.randomUUID(),
                audience = "https://auth.example/business",
                sessionId = UUID.randomUUID(),
                scopeKind = "business",
                tenantId = null,
                contextRevision = 1L,
                sessionRevision = 1L,
                pageContextDigestHex = "a".repeat(64),
                correlationId = UUID.randomUUID(),
                grantedPermissions = setOf("clients.manage"),
            )
        val authorizer =
            object : BusinessRequestAuthorizer {
                override fun isEnabled(): Boolean = true

                override fun authenticate(request: HttpServletRequest): BusinessRequestAuthResult =
                    BusinessRequestAuthResult.Verified(bizPrincipal)

                override fun authorize(
                    principal: BusinessBrowserPrincipal,
                    permission: Permission,
                    request: HttpServletRequest,
                ): BusinessRequestAuthResult = BusinessRequestAuthResult.Verified(principal)
            }
        val interceptor = ScopeInterceptor(errorWriter, auditLogger, authorizer)

        // Business caller allowed on Business API route
        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken(bizPrincipal, null, emptyList())
        val bizReq = MockHttpServletRequest("GET", "/api/business/v1/admin/auth/clients")
        val bizResp = MockHttpServletResponse()
        val bizMethod = HandlerMethod(SampleHandlers(), SampleHandlers::class.java.getDeclaredMethod("businessClients"))
        interceptor.preHandle(bizReq, bizResp, bizMethod) shouldBe true

        // Business caller allowed on shared GET /admin/auth/providers
        val sharedReq = MockHttpServletRequest("GET", "/admin/auth/providers")
        val sharedResp = MockHttpServletResponse()
        val sharedMethod = HandlerMethod(SampleHandlers(), SampleHandlers::class.java.getDeclaredMethod("sharedPage"))
        interceptor.preHandle(sharedReq, sharedResp, sharedMethod) shouldBe true

        // Business caller DENIED on non-Business System route
        val sysReq = MockHttpServletRequest("GET", "/api/v1/pipelines")
        val sysResp = MockHttpServletResponse()
        val sysMethod = HandlerMethod(SampleHandlers(), SampleHandlers::class.java.getDeclaredMethod("systemPipelines"))
        interceptor.preHandle(sysReq, sysResp, sysMethod) shouldBe false
        sysResp.status shouldBe 403
        sysResp.contentAsString.contains("application.not_allowed") shouldBe true

        // System super admin DENIED on Business API route with F01 application.not_allowed
        val superAdmin =
            AuthenticatedPrincipal(
                userId = UUID.randomUUID(),
                email = "admin@example.com",
                displayName = "Admin",
                authMethod = AuthMethod.OIDC,
                workspace = WorkspaceContext.superAdminOver(UUID.randomUUID(), "acme", null),
                superAdmin = true,
            )
        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken(superAdmin, null, emptyList())
        val sysToBizResp = MockHttpServletResponse()
        interceptor.preHandle(bizReq, sysToBizResp, bizMethod) shouldBe false
        sysToBizResp.status shouldBe 403
        sysToBizResp.contentAsString.contains("application.not_allowed") shouldBe true
    }

    @Test
    fun `jwt filter refuses mixed System and Business credentials on shared auth page without fallback`() {
        val secret = Base64.getEncoder().encodeToString(ByteArray(32) { 9 })
        val authProps = AuthProperties()
        val jwtService = JwtService(JwtProperties(secret), authProps)
        val mfaRepo = mockk<MfaRepository>(relaxed = true)
        val bizPrincipal =
            BusinessBrowserPrincipal(
                subjectPrincipalId = UUID.randomUUID(),
                clientId = UUID.randomUUID(),
                audience = "https://auth.example/business",
                sessionId = UUID.randomUUID(),
                scopeKind = "business",
                tenantId = null,
                contextRevision = 1L,
                sessionRevision = 1L,
                pageContextDigestHex = "b".repeat(64),
                correlationId = UUID.randomUUID(),
            )
        val authorizer =
            object : BusinessRequestAuthorizer {
                override fun isEnabled(): Boolean = true

                override fun authenticate(request: HttpServletRequest): BusinessRequestAuthResult =
                    BusinessRequestAuthResult.Verified(bizPrincipal)

                override fun authorize(
                    principal: BusinessBrowserPrincipal,
                    permission: Permission,
                    request: HttpServletRequest,
                ): BusinessRequestAuthResult = BusinessRequestAuthResult.Verified(principal)
            }
        val filter =
            JwtAuthenticationFilter(
                jwtService = jwtService,
                mfaRepository = mfaRepo,
                authProperties = authProps,
                clientAddressResolver = ClientAddressResolver(emptyList()),
                businessAuthorizer = authorizer,
            )
        val req = MockHttpServletRequest("GET", "/admin/auth/providers")
        req.setCookies(Cookie(OidcSuccessHandler.SESSION_COOKIE, "any-session-token"))
        val resp = MockHttpServletResponse()
        filter.doFilter(req, resp, MockFilterChain())
        SecurityContextHolder.getContext().authentication shouldBe null
        val err = req.getAttribute(AuthAttributes.AUTH_ERROR) as BusinessRequestAuthException
        err.status shouldBe 403
        err.code shouldBe BusinessRequestAuthorizer.CODE_NOT_ALLOWED
    }
}

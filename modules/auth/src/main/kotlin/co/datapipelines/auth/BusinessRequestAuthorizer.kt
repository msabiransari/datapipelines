package co.datapipelines.auth

import jakarta.servlet.http.HttpServletRequest
import java.util.UUID

/**
 * Verified Business browser caller installed on the request ONLY for Business-eligible
 * auth-administration routes (#1293 §A.2). Deliberately NOT an [AuthenticatedPrincipal], so
 * System workspace resolution, System [ScopeMatrix], System controllers, and MCP can never
 * treat a Business browser caller as a System principal.
 */
data class BusinessBrowserPrincipal(
    val subjectPrincipalId: UUID,
    val clientId: UUID,
    val audience: String,
    val sessionId: UUID,
    val scopeKind: String,
    val tenantId: UUID?,
    val contextRevision: Long,
    val sessionRevision: Long,
    val pageContextDigestHex: String,
    val correlationId: UUID,
    val grantedPermissions: Set<String> = emptySet(),
) {
    fun hasPermission(code: String): Boolean = code in grantedPermissions
}

/** Outcome of authenticating or authorizing a Business browser request on a protected route. */
sealed interface BusinessRequestAuthResult {
    /** No Business browser credential was presented on this request. */
    data object Absent : BusinessRequestAuthResult

    /** Verified Business browser caller; may carry the current granted permission codes. */
    data class Verified(
        val principal: BusinessBrowserPrincipal,
    ) : BusinessRequestAuthResult

    /** Fail-closed denial using F01 `application.*` error codes. */
    data class Denied(
        val status: Int,
        val code: String,
        val message: String,
        val userMessage: String,
        val details: Map<String, Any?> = emptyMap(),
    ) : BusinessRequestAuthResult
}

/**
 * Auth-owned exception carrying a Business-side F01 error through [AuthAttributes.AUTH_ERROR]
 * so [AuthEntryPoint] emits the exact HTTP status and `application.*` code fail closed.
 */
class BusinessRequestAuthException(
    status: Int,
    code: String,
    message: String,
    userMessage: String,
    details: Map<String, Any?> = emptyMap(),
) : AuthException(
        status = status,
        code = code,
        message = message,
        userMessage = userMessage,
        details = details,
    )

/**
 * Auth-owned port bridging [JwtAuthenticationFilter] and [ScopeInterceptor] to the Business
 * authorization layer without `modules/auth` depending on `modules/authorization` (#1293 §A.2).
 *
 * Defaults to [NONE] (fail closed) whenever `datapipelines.business.enabled=false` or no
 * verified `BusinessBrowserCallerPort` is registered.
 */
interface BusinessRequestAuthorizer {
    /** True only when Business mode is enabled AND a verified caller port is wired. */
    fun isEnabled(): Boolean

    /**
     * Authenticates a Business browser credential from [request] if one is presented.
     * Never falls back to System credentials and never accepts unverified headers.
     */
    fun authenticate(request: HttpServletRequest): BusinessRequestAuthResult

    /**
     * Authorizes [principal] against live primary-PostgreSQL Business grants and
     * `X-Page-Context` for [permission] on [request].
     */
    fun authorize(
        principal: BusinessBrowserPrincipal,
        permission: Permission,
        request: HttpServletRequest,
    ): BusinessRequestAuthResult

    companion object {
        const val BUSINESS_PRINCIPAL_ATTR = "co.datapipelines.auth.business.principal"
        const val PAGE_CONTEXT_HEADER = "X-Page-Context"
        const val CODE_INVALID_INPUT = "application.invalid_input"
        const val CODE_INVALID_TOKEN = "application.invalid_token"
        const val CODE_NOT_ALLOWED = "application.not_allowed"
        const val CODE_NOT_FOUND = "application.not_found"
        const val CODE_CONTEXT_CHANGED = "application.context_changed"
        const val CODE_CONFLICT = "application.conflict"
        const val CODE_UNAVAILABLE = "application.unavailable"

        private const val HTTP_FORBIDDEN = 403

        val NONE: BusinessRequestAuthorizer =
            object : BusinessRequestAuthorizer {
                override fun isEnabled(): Boolean = false

                override fun authenticate(request: HttpServletRequest): BusinessRequestAuthResult = BusinessRequestAuthResult.Absent

                override fun authorize(
                    principal: BusinessBrowserPrincipal,
                    permission: Permission,
                    request: HttpServletRequest,
                ): BusinessRequestAuthResult =
                    BusinessRequestAuthResult.Denied(
                        status = HTTP_FORBIDDEN,
                        code = CODE_NOT_ALLOWED,
                        message = "Business authentication administration is not enabled",
                        userMessage = "You do not have permission to perform this action.",
                        details = mapOf("reason" to "business_disabled"),
                    )
            }
    }
}

/** Route classification for shared and Business-only auth-administration surfaces (#1293 §A.2). */
object BusinessAuthRoutes {
    const val SHARED_AUTH_INDEX = "/admin/auth"
    const val SHARED_AUTH_PROVIDERS = "/admin/auth/providers"
    const val SYSTEM_AUTH_PAGE = "/admin/auth/system"
    const val BUSINESS_AUTH_PAGE = "/admin/auth/business"
    const val SYSTEM_ADMIN_API_PREFIX = "/api/system/v1/admin/auth"
    const val BUSINESS_ADMIN_API_PREFIX = "/api/business/v1/admin/auth"

    private val SHARED_GET_PAGES = setOf(SHARED_AUTH_INDEX, SHARED_AUTH_PROVIDERS)

    fun isSharedAuthPage(path: String): Boolean = path in SHARED_GET_PAGES

    fun isBusinessApiRoute(path: String): Boolean = path == BUSINESS_ADMIN_API_PREFIX || path.startsWith("$BUSINESS_ADMIN_API_PREFIX/")

    fun isBusinessOnlyRoute(path: String): Boolean = path == BUSINESS_AUTH_PAGE || isBusinessApiRoute(path)

    fun isBusinessEligibleRoute(path: String): Boolean = isSharedAuthPage(path) || isBusinessOnlyRoute(path)
}

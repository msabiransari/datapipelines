package co.datapipelines.application.registry

import co.datapipelines.auth.BusinessAuthRoutes
import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.auth.BusinessRequestAuthResult
import co.datapipelines.auth.BusinessRequestAuthorizer
import co.datapipelines.auth.Permission
import co.datapipelines.auth.business.BusinessGrantRepository
import co.datapipelines.auth.business.BusinessIdentityRepository
import co.datapipelines.auth.business.BusinessInstallationRepository
import co.datapipelines.auth.decodedAppPath
import co.datapipelines.authorization.BusinessBrowserCallerOutcome
import co.datapipelines.authorization.BusinessBrowserCallerPort
import co.datapipelines.authorization.BusinessSeedPins
import co.datapipelines.authorization.Digest32
import jakarta.servlet.http.HttpServletRequest
import org.springframework.dao.DataAccessException
import java.time.Instant

/**
 * Bridges [BusinessBrowserCallerPort] and live primary-PostgreSQL Business grant checks into
 * `modules/auth`'s [BusinessRequestAuthorizer] (#1293 §A.2).
 *
 * Registered ONLY when `datapipelines.business.enabled=true` AND a verified [BusinessBrowserCallerPort]
 * bean exists. Rejects acting/impersonation, non-human/inactive principals, disabled clients or
 * admissions, stale `X-Page-Context` digests, and missing Business administration permissions.
 *
 * Both entries read the request path through [decodedAppPath], the text the outer filter and interceptor classify
 * (#1331). A path that cannot be read is denied here and never reaches the caller port.
 */
class BusinessRequestAuthorizerAdapter(
    private val callerPort: BusinessBrowserCallerPort,
    private val installationRepo: BusinessInstallationRepository,
    private val identityRepo: BusinessIdentityRepository,
    private val grantRepo: BusinessGrantRepository,
    private val clock: () -> Instant = Instant::now,
) : BusinessRequestAuthorizer {
    override fun isEnabled(): Boolean = true

    override fun authenticate(request: HttpServletRequest): BusinessRequestAuthResult {
        val path = request.decodedAppPath() ?: return offSurface()
        val outcome =
            callerPort.resolve(
                authorizationHeader = request.getHeader("Authorization"),
                cookieHeader = request.getHeader("Cookie"),
                pageContextHeader = request.getHeader(BusinessRequestAuthorizer.PAGE_CONTEXT_HEADER),
                requestPath = path,
                requestMethod = request.method,
            )
        return when (outcome) {
            BusinessBrowserCallerOutcome.Absent -> {
                BusinessRequestAuthResult.Absent
            }

            is BusinessBrowserCallerOutcome.Rejected -> {
                BusinessRequestAuthResult.Denied(
                    status = outcome.error.httpStatus,
                    code = outcome.error.code,
                    message = "Business caller authentication failed",
                    userMessage = "Please sign in to continue.",
                    details = mapOf("reason" to outcome.reason),
                )
            }

            is BusinessBrowserCallerOutcome.Verified -> {
                val caller = outcome.caller
                if (caller.actorPrincipalId != null) {
                    return BusinessRequestAuthResult.Denied(
                        status = HTTP_FORBIDDEN,
                        code = BusinessRequestAuthorizer.CODE_NOT_ALLOWED,
                        message = "Acting sessions cannot administer authentication registry",
                        userMessage = "You do not have permission to perform this action.",
                        details = mapOf("reason" to "acting_forbidden"),
                    )
                }
                BusinessRequestAuthResult.Verified(
                    BusinessBrowserPrincipal(
                        subjectPrincipalId = caller.subjectPrincipalId,
                        clientId = caller.clientId,
                        audience = caller.audience,
                        sessionId = caller.sessionId,
                        scopeKind = caller.scope.kind.wire,
                        tenantId = caller.scope.tenantId,
                        contextRevision = caller.contextRevision,
                        sessionRevision = caller.sessionRevision,
                        pageContextDigestHex = caller.pageContextDigest.hex(),
                        correlationId = caller.correlationId,
                    ),
                )
            }
        }
    }

    override fun authorize(
        principal: BusinessBrowserPrincipal,
        permission: Permission,
        request: HttpServletRequest,
    ): BusinessRequestAuthResult =
        try {
            authorizeLive(principal, permission, request)
        } catch (_: DataAccessException) {
            BusinessRequestAuthResult.Denied(
                status = HTTP_UNAVAILABLE,
                code = BusinessRequestAuthorizer.CODE_UNAVAILABLE,
                message = "Business authorization database unavailable",
                userMessage = "Service temporarily unavailable.",
                details = mapOf("reason" to "primary_unavailable"),
            )
        }

    @Suppress("CyclomaticComplexMethod", "ReturnCount")
    private fun authorizeLive(
        principal: BusinessBrowserPrincipal,
        permission: Permission,
        request: HttpServletRequest,
    ): BusinessRequestAuthResult {
        val inst = installationRepo.findInstallation()
        if (inst == null || inst.serviceState != "ENABLED") {
            return denied(HTTP_UNAVAILABLE, BusinessRequestAuthorizer.CODE_UNAVAILABLE, "business_disabled")
        }
        val path = request.decodedAppPath() ?: return offSurface()
        if (BusinessAuthRoutes.isBusinessApiRoute(path)) {
            val pageCtx = request.getHeader(BusinessRequestAuthorizer.PAGE_CONTEXT_HEADER)?.trim()
            if (pageCtx.isNullOrEmpty()) {
                return denied(HTTP_CONFLICT, BusinessRequestAuthorizer.CODE_CONTEXT_CHANGED, "page_context_missing")
            }
            val presentedDigest = runCatching { Digest32.fromHex(pageCtx).hex() }.getOrNull()
            if (presentedDigest == null || presentedDigest != principal.pageContextDigestHex) {
                return denied(HTTP_CONFLICT, BusinessRequestAuthorizer.CODE_CONTEXT_CHANGED, "page_context_stale")
            }
        }
        val livePrincipal = identityRepo.findPrincipal(principal.subjectPrincipalId)
        if (livePrincipal == null || livePrincipal.kind != "human" || livePrincipal.status != "ACTIVE") {
            return denied(HTTP_FORBIDDEN, BusinessRequestAuthorizer.CODE_NOT_ALLOWED, "principal_inactive")
        }
        val client = identityRepo.findClient(principal.clientId)
        if (client == null || !client.enabled || client.state != "ACTIVE") {
            return denied(HTTP_FORBIDDEN, BusinessRequestAuthorizer.CODE_NOT_ALLOWED, "client_inactive")
        }
        val admission = identityRepo.findClientAdmission(principal.clientId, principal.subjectPrincipalId, principal.audience)
        if (admission == null || admission.status != "ACTIVE") {
            return denied(HTTP_FORBIDDEN, BusinessRequestAuthorizer.CODE_NOT_ALLOWED, "client_not_admitted")
        }
        val session = identityRepo.findSession(principal.sessionId)
        if (!isSessionCurrent(session, principal, inst.restoreEpoch)) {
            return denied(HTTP_CONFLICT, BusinessRequestAuthorizer.CODE_CONTEXT_CHANGED, "session_or_context_stale")
        }

        val held = resolveHeldAdminPermissions(principal)
        val requiredCode = requiredBusinessPermission(permission)
        val admitted =
            when {
                requiredCode != null -> requiredCode in held

                permission == Permission.BUSINESS_AUTH_ADMIN -> held.isNotEmpty()

                permission == Permission.AUTH_PROVIDERS_MANAGE &&
                    request.method == "GET" &&
                    BusinessAuthRoutes.isSharedAuthPage(path) -> held.isNotEmpty()

                else -> false
            }
        if (!admitted) {
            return denied(HTTP_FORBIDDEN, BusinessRequestAuthorizer.CODE_NOT_ALLOWED, "business_permission_required")
        }
        return BusinessRequestAuthResult.Verified(principal.copy(grantedPermissions = held))
    }

    private fun isSessionCurrent(
        session: co.datapipelines.auth.business.BusinessSessionRow?,
        principal: BusinessBrowserPrincipal,
        restoreEpoch: Long,
    ): Boolean {
        val active = session != null && session.state == "ACTIVE" && session.expiresAt.isAfter(clock())
        val matchingRevisions =
            session != null &&
                session.sessionRevision == principal.sessionRevision &&
                session.contextRevision == principal.contextRevision &&
                session.restoreEpoch == restoreEpoch
        return active && matchingRevisions
    }

    private fun resolveHeldAdminPermissions(principal: BusinessBrowserPrincipal): Set<String> {
        val codes = linkedSetOf<String>()
        for (code in ADMIN_PERMISSION_CODES) {
            val conferring =
                grantRepo
                    .findConferringAssignments(principal.subjectPrincipalId, code)
                    .filter { a -> a.scope == "business" || (a.scope == "tenant" && a.tenantId == principal.tenantId) }
            if (conferring.isNotEmpty()) {
                codes.add(code)
            }
        }
        return codes
    }

    private fun requiredBusinessPermission(permission: Permission): String? =
        when (permission) {
            Permission.BUSINESS_PROVIDERS_CONFIGURE -> BusinessSeedPins.PROVIDERS_CONFIGURE_CODE
            Permission.BUSINESS_CLIENTS_MANAGE -> BusinessSeedPins.CLIENTS_MANAGE_CODE
            Permission.BUSINESS_SERVICES_MANAGE -> BusinessSeedPins.SERVICES_MANAGE_CODE
            Permission.BUSINESS_PRINCIPALS_MANAGE -> BusinessSeedPins.PRINCIPALS_MANAGE_CODE
            Permission.BUSINESS_TENANTS_MANAGE -> BusinessSeedPins.TENANTS_MANAGE_CODE
            else -> null
        }

    private fun offSurface() = denied(HTTP_FORBIDDEN, BusinessRequestAuthorizer.CODE_NOT_ALLOWED, "business_off_surface")

    private fun denied(
        status: Int,
        code: String,
        reason: String,
    ): BusinessRequestAuthResult.Denied =
        BusinessRequestAuthResult.Denied(
            status = status,
            code = code,
            message = "Business request denied: $reason",
            userMessage = "You do not have permission to perform this action.",
            details = mapOf("reason" to reason),
        )

    private companion object {
        const val HTTP_FORBIDDEN = 403
        const val HTTP_CONFLICT = 409
        const val HTTP_UNAVAILABLE = 503
        val ADMIN_PERMISSION_CODES: Set<String> = BusinessSeedPins.SEEDED_ADMIN_PERMISSIONS.values.toSet()
    }
}

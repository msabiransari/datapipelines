package co.datapipelines.web.authapi

import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.MfaService
import co.datapipelines.auth.Permission
import co.datapipelines.auth.RequiredScope
import co.datapipelines.auth.SameOriginGuard
import co.datapipelines.auth.SessionRequiredException
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.web.api.ApiErrorResponse
import co.datapipelines.web.api.ApiResponse
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * Super-admin assisted MFA recovery endpoint (#1237, dp-auth-spec §4, §7.6).
 *
 * Session-only (`Permission.AUTH_FACTOR_RECOVER`): deactivates the target human member's active
 * authenticator, increments `epoch` (immediately invalidating every management session for that
 * member across all replicas), clears open challenges and prior enrollment authorizations, and
 * returns a single-use 15-minute enrollment authorization token with `Cache-Control: no-store`.
 */
@RestController
@RequestMapping("/api/v1/auth/mfa")
class MfaRecoveryController(
    private val mfaService: MfaService,
    private val sameOriginGuard: SameOriginGuard,
) {
    @PostMapping("/members/{id}/recovery")
    @RequiredScope(Permission.AUTH_FACTOR_RECOVER)
    fun recoverMember(
        @PathVariable id: UUID,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        sameOriginGuard.requireSameOrigin(request)
        val principal = requireSessionPrincipal()
        val issued =
            mfaService.recoverMember(
                targetMemberId = id,
                actorUserId = principal.userId,
                issuedVia = MfaService.ISSUED_VIA_ADMIN_RECOVERY,
            ) ?: return memberNotFound(id)
        return ResponseEntity
            .ok()
            .cacheControl(CacheControl.noStore())
            .body(
                ApiResponse.of(
                    mapOf(
                        "member_id" to issued.memberId.toString(),
                        "epoch" to issued.epoch,
                        "enrollment_token" to issued.enrollmentToken,
                        "expires_at" to issued.expiresAt.toString(),
                    ),
                ),
            )
    }

    private fun requireSessionPrincipal(): AuthenticatedPrincipal {
        val principal =
            SecurityContextHolder.getContext().authentication?.principal as? AuthenticatedPrincipal
                ?: throw SessionRequiredException("auth.factor.recover")
        if (principal.authMethod != AuthMethod.OIDC || principal.keyRole != null) {
            throw SessionRequiredException("auth.factor.recover")
        }
        return principal
    }

    private fun memberNotFound(id: UUID): ResponseEntity<Any> =
        ResponseEntity
            .status(HttpStatus.NOT_FOUND)
            .cacheControl(CacheControl.noStore())
            .body(
                ApiErrorResponse.of(
                    code = PipelineErrorCodes.Execution.NOT_FOUND,
                    message = "Member '$id' not found.",
                    details = mapOf("reason" to "user_not_found", "user_id" to id.toString()),
                    userMessage = "We couldn't find that user.",
                ),
            )
}

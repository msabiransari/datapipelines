package co.datapipelines.web.authapi

import co.datapipelines.application.registry.EntryApprovalView
import co.datapipelines.application.registry.EntryApproveCommand
import co.datapipelines.application.registry.EntryPage
import co.datapipelines.application.registry.EntryWithdrawCommand
import co.datapipelines.application.registry.ProviderCreateCommand
import co.datapipelines.application.registry.ProviderDetailView
import co.datapipelines.application.registry.ProviderListView
import co.datapipelines.application.registry.ProviderRevokeCommand
import co.datapipelines.application.registry.ProviderUpdateCommand
import co.datapipelines.application.registry.ProviderView
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.application.registry.SystemAuthProviderService
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.Permission
import co.datapipelines.auth.RequiredScope
import co.datapipelines.auth.SameOriginGuard
import co.datapipelines.pipeline.RequestLimits
import co.datapipelines.web.api.ApiErrorResponse
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.HttpMediaTypeNotSupportedException
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * System-side shared identity provider registry REST API (#1293 §A.2).
 *
 * Always-on under `/api/system/v1/admin/auth/providers`, gated on [Permission.AUTH_PROVIDERS_MANAGE]
 * (`SESSION_ONLY`, `INSTANCE`, live super administrator + current MFA via `LiveSessionAssurance`).
 * Enforces [SameOriginGuard] on every mutation, rejects unknown JSON properties strictly, and
 * emits `Cache-Control: no-store` on every response.
 */
@RestController
@RequestMapping("/api/system/v1/admin/auth/providers")
class SystemAuthProvidersController(
    private val service: SystemAuthProviderService,
    private val sameOriginGuard: SameOriginGuard,
    objectMapper: ObjectMapper,
) {
    private val strictMapper: ObjectMapper =
        RequestLimits.requestMapper(
            objectMapper.copy().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true),
        )

    @GetMapping
    @RequiredScope(Permission.AUTH_PROVIDERS_MANAGE)
    fun list(
        @RequestParam(defaultValue = "50") limit: Int,
        @RequestParam(defaultValue = "0") offset: Int,
    ): ResponseEntity<Any> = respond(service.listProviders(requirePrincipal(), limit, offset))

    @GetMapping("/{id}")
    @RequiredScope(Permission.AUTH_PROVIDERS_MANAGE)
    fun get(
        @PathVariable id: UUID,
        request: HttpServletRequest,
    ): ResponseEntity<Any> =
        if (EntryHttp.accepts(request)) {
            entryList(id, request)
        } else {
            EntryHttp.legacyView(request, respond(service.getProvider(requirePrincipal(), id)))
        }

    /** The entry view of this provider (#1338): its approvals, one keyset page at a time; `cursor` is the only parameter. */
    private fun entryList(
        id: UUID,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        val cursor = request.getParameterValues(CURSOR)
        if (request.parameterMap.keys.any { it != CURSOR } || (cursor != null && cursor.size != 1)) {
            return EntryHttp.invalid(CODE, "invalid_parameter", "The only parameter is cursor")
        }
        return EntryHttp.respond(service.listEntryApprovals(requirePrincipal(), id, cursor?.single()), ::serializeEntry)
    }

    @PostMapping
    @RequiredScope(Permission.AUTH_PROVIDERS_MANAGE)
    fun create(
        @RequestBody body: JsonNode,
        @RequestHeader(value = "Idempotency-Key", required = false) idempotencyKey: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        sameOriginGuard.requireSameOrigin(request)
        val dto = parseStrict<CreateProviderBody>(body) ?: return badRequest("invalid_json", "Invalid or unknown fields in request body")
        val cmd =
            ProviderCreateCommand(
                registrationId = dto.registrationId.orEmpty(),
                protocol = dto.protocol ?: "oidc",
                displayName = dto.displayName.orEmpty(),
                systemEnabled = dto.systemEnabled ?: true,
                issuerUri = dto.issuerUri,
                discoveryUri = dto.discoveryUri,
                authorizationUri = dto.authorizationUri,
                tokenUri = dto.tokenUri,
                userInfoUri = dto.userInfoUri,
                userNameAttribute = dto.userNameAttribute,
                emailsUri = dto.emailsUri,
                scopes = dto.scopes ?: emptyList(),
                pictureHosts = dto.pictureHosts ?: emptyList(),
                approvedOrigins = dto.approvedOrigins ?: emptyList(),
                callbackUri = dto.callbackUri,
                clientId = dto.clientId.orEmpty(),
                clientSecret = dto.clientSecret,
                trustEmailWithoutVerifiedClaim = dto.trustEmailWithoutVerifiedClaim ?: false,
                idempotencyKey = idempotencyKey,
            )
        return respond(service.createProvider(requirePrincipal(), cmd))
    }

    @PutMapping("/{id}")
    @RequiredScope(Permission.AUTH_PROVIDERS_MANAGE)
    fun update(
        @PathVariable id: UUID,
        @RequestBody body: RegistryItemBody,
        @RequestHeader(value = "Idempotency-Key", required = false) idempotencyKey: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        sameOriginGuard.requireSameOrigin(request)
        if (EntryHttp.sends(request)) return entryCommand(id, body, idempotencyKey, request)
        val dto =
            parseStrict<UpdateProviderBody>(body.tree) ?: return badRequest("invalid_json", "Invalid or unknown fields in request body")
        val rev = dto.expectedRevision ?: return badRequest("missing_expected_revision", "expected_revision is required")
        val cmd =
            ProviderUpdateCommand(
                expectedRevision = rev,
                displayName = dto.displayName,
                state = dto.state,
                systemEnabled = dto.systemEnabled,
                scopes = dto.scopes,
                pictureHosts = dto.pictureHosts,
                approvedOrigins = dto.approvedOrigins,
                clientId = dto.clientId,
                clientSecret = dto.clientSecret,
                trustEmailWithoutVerifiedClaim = dto.trustEmailWithoutVerifiedClaim,
                refreshMetadata = dto.refreshMetadata ?: false,
                idempotencyKey = idempotencyKey,
            )
        return respond(service.updateProvider(requirePrincipal(), id, cmd))
    }

    @DeleteMapping("/{id}")
    @RequiredScope(Permission.AUTH_PROVIDERS_MANAGE)
    fun revoke(
        @PathVariable id: UUID,
        @RequestBody(required = false) body: JsonNode?,
        @RequestHeader(value = "Idempotency-Key", required = false) idempotencyKey: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        sameOriginGuard.requireSameOrigin(request)
        if (body == null || body.isNull || body.isMissingNode) {
            return RegistryHttpAnswers.unsupportedDeleteBody(request, "auth.provider.invalid_input")
                ?: badRequest("missing_body", "expected_revision and reason are required")
        }
        val dto = parseStrict<RevokeProviderBody>(body) ?: return badRequest("invalid_json", "Invalid or unknown fields in request body")
        val rev = dto.expectedRevision ?: return badRequest("missing_expected_revision", "expected_revision is required")
        val cmd = ProviderRevokeCommand(expectedRevision = rev, reason = dto.reason.orEmpty(), idempotencyKey = idempotencyKey)
        return respond(service.revokeProvider(requirePrincipal(), id, cmd))
    }

    /**
     * An entry `PUT` (#1338): `approve` records one exact pair under the provider's current trust revision; `withdraw`
     * ends one approval of this provider. The body carries exactly one action's fields, never a legacy field.
     */
    private fun entryCommand(
        id: UUID,
        body: RegistryItemBody,
        idempotencyKey: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        EntryHttp.commandHeaderRefusal(request, idempotencyKey, CODE)?.let { return it }
        val actor = requirePrincipal()
        val tree = body.tree
        return when (EntryHttp.actionOf(body, ENTRY_FIELDS)) {
            APPROVE -> approveOf(tree, idempotencyKey)?.let { EntryHttp.respond(service.approveEntry(actor, id, it), ::serializeEntry) }
            WITHDRAW -> withdrawOf(tree, idempotencyKey)?.let { EntryHttp.respond(service.withdrawEntry(actor, id, it), ::serializeEntry) }
            else -> null
        } ?: EntryHttp.invalid(CODE, "invalid_entry_command", "Invalid, missing or unknown fields for this entry action")
    }

    private fun approveOf(
        body: JsonNode,
        idempotencyKey: String?,
    ): EntryApproveCommand? {
        val origin = EntryHttp.nullableText(body, "origin") as? EntryHttp.Field.Value
        val revision = EntryHttp.revision(body, "expected_provider_revision")
        val side = EntryHttp.text(body, "side")
        val kind = EntryHttp.text(body, "kind")
        val redirect = EntryHttp.text(body, "redirect")
        return if (listOf(origin, revision, side, kind, redirect).any { it == null }) {
            null
        } else {
            EntryApproveCommand(
                requireNotNull(revision),
                requireNotNull(side),
                requireNotNull(kind),
                origin?.value,
                requireNotNull(redirect),
                idempotencyKey,
            )
        }
    }

    private fun withdrawOf(
        body: JsonNode,
        idempotencyKey: String?,
    ): EntryWithdrawCommand? {
        val revision = EntryHttp.revision(body, "expected_provider_revision")
        val approvalId = EntryHttp.uuid(body, "approval_id")
        val approvalRevision = EntryHttp.revision(body, "expected_approval_revision")
        val reason = EntryHttp.text(body, "reason")
        return if (listOf(revision, approvalId, approvalRevision, reason).any { it == null }) {
            null
        } else {
            EntryWithdrawCommand(
                requireNotNull(revision),
                requireNotNull(approvalId),
                requireNotNull(approvalRevision),
                requireNotNull(reason),
                idempotencyKey,
            )
        }
    }

    private fun serializeEntry(value: Any?): Any? =
        when (value) {
            is EntryApprovalView -> EntryHttp.approvalRow(value)
            is EntryPage<*> -> EntryHttp.pageOf(value) { EntryHttp.approvalRow(it as EntryApprovalView) }
            else -> value
        }

    /** Returns this registry's error envelope when Spring cannot convert a request body. */
    @ExceptionHandler(HttpMessageNotReadableException::class, HttpMediaTypeNotSupportedException::class)
    fun onUnreadableBody(error: Exception): ResponseEntity<Any> = RegistryHttpAnswers.unreadableBody(error, "auth.provider.invalid_input")

    private inline fun <reified T> parseStrict(body: JsonNode): T? {
        if (!body.isObject) return null
        return try {
            strictMapper.treeToValue(body, T::class.java)
        } catch (_: JsonProcessingException) {
            null
        }
    }

    /** The success status comes from the outcome itself (R2-D5): 201 on a first create, 200 on its replay, 202 while pending. */
    private fun <T> respond(outcome: RegistryCommandOutcome<T>): ResponseEntity<Any> = RegistryHttpAnswers.respond(outcome, ::serialize)

    private fun serialize(value: Any?): Any? =
        when (value) {
            is ProviderView -> {
                serializeProvider(value)
            }

            is ProviderListView -> {
                linkedMapOf(
                    "registry_revision" to value.registryRevision,
                    "initialized" to value.initialized,
                    "config_drift_detected" to value.configDriftDetected,
                    "config_drift_summary" to value.configDriftSummary,
                    "providers" to value.providers.map(::serializeProvider),
                )
            }

            is ProviderDetailView -> {
                mapOf(
                    "registry_revision" to value.registryRevision,
                    "provider" to serializeProvider(value.provider),
                    "versions" to
                        value.versions.map { v ->
                            mapOf(
                                "revision" to v.revision,
                                "metadata_digest" to v.metadataDigest,
                                "jwks_digest" to v.jwksDigest,
                                "validated_at" to v.validatedAt.toString(),
                                "expires_at" to v.expiresAt?.toString(),
                            )
                        },
                )
            }

            else -> {
                value
            }
        }

    private fun serializeProvider(p: ProviderView): Map<String, Any?> =
        linkedMapOf(
            "id" to p.id.toString(),
            "registration_id" to p.registrationId,
            "protocol" to p.protocol,
            "state" to p.state,
            "system_enabled" to p.systemEnabled,
            "display_name" to p.displayName,
            "issuer_uri" to p.issuerUri,
            "discovery_uri" to p.discoveryUri,
            "jwks_uri" to p.jwksUri,
            "authorization_uri" to p.authorizationUri,
            "token_uri" to p.tokenUri,
            "user_info_uri" to p.userInfoUri,
            "user_name_attribute" to p.userNameAttribute,
            "emails_uri" to p.emailsUri,
            "scopes" to p.scopes,
            "picture_hosts" to p.pictureHosts,
            "trust_email_without_verified_claim" to p.trustEmailWithoutVerifiedClaim,
            "approved_redirects" to p.approvedRedirects,
            "approved_origins" to p.approvedOrigins,
            "callback_uri" to p.callbackUri,
            "client_id" to p.clientId,
            "credential_ref" to p.credentialRef,
            "credential_version" to p.credentialVersion,
            "owner_id" to p.ownerId,
            "current_version" to p.currentVersion,
            "revision" to p.revision,
            "metadata_expires_at" to p.metadataExpiresAt?.toString(),
            "revoked_at" to p.revokedAt?.toString(),
            "created_at" to p.createdAt.toString(),
            "updated_at" to p.updatedAt.toString(),
        )

    private fun badRequest(
        reason: String,
        message: String,
    ): ResponseEntity<Any> =
        ResponseEntity
            .status(HttpStatus.BAD_REQUEST)
            .cacheControl(CacheControl.noStore())
            .body(ApiErrorResponse.of(code = "auth.provider.invalid_input", message = message, details = mapOf("reason" to reason)))

    private fun requirePrincipal(): AuthenticatedPrincipal =
        requireNotNull(SecurityContextHolder.getContext().authentication?.principal as? AuthenticatedPrincipal) {
            "Authenticated principal missing after ScopeInterceptor"
        }

    private companion object {
        const val CODE = "auth.provider.invalid_input"
        const val CURSOR = "cursor"
        const val APPROVE = "approve"
        const val WITHDRAW = "withdraw"

        /** The exact fields of each entry action besides `action` (#1338). */
        val ENTRY_FIELDS =
            mapOf(
                APPROVE to setOf("expected_provider_revision", "side", "kind", "origin", "redirect"),
                WITHDRAW to setOf("expected_provider_revision", "approval_id", "expected_approval_revision", "reason"),
            )
    }

    private data class CreateProviderBody(
        @JsonProperty("registration_id") val registrationId: String? = null,
        @JsonProperty("protocol") val protocol: String? = null,
        @JsonProperty("display_name") val displayName: String? = null,
        @JsonProperty("system_enabled") val systemEnabled: Boolean? = null,
        @JsonProperty("issuer_uri") val issuerUri: String? = null,
        @JsonProperty("discovery_uri") val discoveryUri: String? = null,
        @JsonProperty("authorization_uri") val authorizationUri: String? = null,
        @JsonProperty("token_uri") val tokenUri: String? = null,
        @JsonProperty("user_info_uri") val userInfoUri: String? = null,
        @JsonProperty("user_name_attribute") val userNameAttribute: String? = null,
        @JsonProperty("emails_uri") val emailsUri: String? = null,
        @JsonProperty("scopes") val scopes: List<String>? = null,
        @JsonProperty("picture_hosts") val pictureHosts: List<String>? = null,
        @JsonProperty("approved_origins") val approvedOrigins: List<String>? = null,
        @JsonProperty("callback_uri") val callbackUri: String? = null,
        @JsonProperty("client_id") val clientId: String? = null,
        @JsonProperty("client_secret") val clientSecret: String? = null,
        @JsonProperty("trust_email_without_verified_claim") val trustEmailWithoutVerifiedClaim: Boolean? = null,
    )

    private data class UpdateProviderBody(
        @JsonProperty("expected_revision") val expectedRevision: Long? = null,
        @JsonProperty("display_name") val displayName: String? = null,
        @JsonProperty("state") val state: String? = null,
        @JsonProperty("system_enabled") val systemEnabled: Boolean? = null,
        @JsonProperty("scopes") val scopes: List<String>? = null,
        @JsonProperty("picture_hosts") val pictureHosts: List<String>? = null,
        @JsonProperty("approved_origins") val approvedOrigins: List<String>? = null,
        @JsonProperty("client_id") val clientId: String? = null,
        @JsonProperty("client_secret") val clientSecret: String? = null,
        @JsonProperty("trust_email_without_verified_claim") val trustEmailWithoutVerifiedClaim: Boolean? = null,
        @JsonProperty("refresh_metadata") val refreshMetadata: Boolean? = null,
    )

    private data class RevokeProviderBody(
        @JsonProperty("expected_revision") val expectedRevision: Long? = null,
        @JsonProperty("reason") val reason: String? = null,
    )
}

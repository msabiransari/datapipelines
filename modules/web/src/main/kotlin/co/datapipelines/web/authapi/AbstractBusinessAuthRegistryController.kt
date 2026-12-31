package co.datapipelines.web.authapi

import co.datapipelines.application.registry.AdmissionCreateCmd
import co.datapipelines.application.registry.AdmissionUpdateCmd
import co.datapipelines.application.registry.BusinessAuthRegistryService
import co.datapipelines.application.registry.ClientCreateCmd
import co.datapipelines.application.registry.ClientUpdateCmd
import co.datapipelines.application.registry.ProviderBindingCreateCmd
import co.datapipelines.application.registry.ProviderBindingUpdateCmd
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.application.registry.RevokeByRevisionCmd
import co.datapipelines.application.registry.ServiceCreateCmd
import co.datapipelines.application.registry.ServiceKeyPinCmd
import co.datapipelines.application.registry.ServiceUpdateCmd
import co.datapipelines.application.registry.TenantBindingCreateCmd
import co.datapipelines.application.registry.TenantBindingUpdateCmd
import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.auth.BusinessRequestAuthorizer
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
import java.time.Instant
import java.util.UUID

/**
 * Conditional Business-side authentication registry REST API (#1293 §A.2):
 * 5 collections (`provider-bindings`, `clients`, `services`, `admissions`, `tenant-bindings`) × 5 routes
 * (`GET`, `GET /{id}`, `POST`, `PUT /{id}`, `DELETE /{id}`).
 *
 * Declared `abstract` so unconditional `@ComponentScan` NEVER registers it; concrete registration
 * occurs ONLY inside [co.datapipelines.web.config.BusinessAuthWebAutoConfiguration] when both
 * `datapipelines.business.enabled=true` and a verified `BusinessBrowserCallerPort` bean are present.
 */
@RestController
@RequestMapping("/api/business/v1/admin/auth")
@Suppress("TooManyFunctions")
abstract class AbstractBusinessAuthRegistryController(
    private val service: BusinessAuthRegistryService,
    private val sameOriginGuard: SameOriginGuard,
    objectMapper: ObjectMapper,
) {
    private val strictMapper: ObjectMapper =
        RequestLimits.requestMapper(
            objectMapper.copy().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true),
        )
    private val entries = BusinessEntryHttp(service)

    // ------------------------------------------------------------------ 1. provider-bindings

    @GetMapping("/provider-bindings")
    @RequiredScope(Permission.BUSINESS_PROVIDERS_CONFIGURE)
    fun listProviderBindings(
        @RequestParam(defaultValue = "50") limit: Int,
        @RequestParam(defaultValue = "0") offset: Int,
        request: HttpServletRequest,
    ): ResponseEntity<Any> = respond(service.listProviderBindings(requireCaller(request), limit, offset))

    @GetMapping("/provider-bindings/{id}")
    @RequiredScope(Permission.BUSINESS_PROVIDERS_CONFIGURE)
    fun getProviderBinding(
        @PathVariable id: UUID,
        request: HttpServletRequest,
    ): ResponseEntity<Any> = respond(service.getProviderBinding(requireCaller(request), id))

    @PostMapping("/provider-bindings")
    @RequiredScope(Permission.BUSINESS_PROVIDERS_CONFIGURE)
    fun createProviderBinding(
        @RequestBody body: JsonNode,
        @RequestHeader(value = "Idempotency-Key", required = false) idempotencyKey: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        sameOriginGuard.requireSameOrigin(request)
        val dto = parseStrict<ProviderBindingCreateBody>(body) ?: return badRequest("invalid_json")
        val providerId = dto.providerId ?: return badRequest("missing_provider_id")
        val clientId = dto.clientId ?: return badRequest("missing_client_id")
        val cmd = ProviderBindingCreateCmd(providerId, clientId, dto.audience.orEmpty(), dto.label.orEmpty(), idempotencyKey)
        return respond(service.createProviderBinding(requireCaller(request), cmd))
    }

    @PutMapping("/provider-bindings/{id}")
    @RequiredScope(Permission.BUSINESS_PROVIDERS_CONFIGURE)
    fun updateProviderBinding(
        @PathVariable id: UUID,
        @RequestBody body: JsonNode,
        @RequestHeader(value = "Idempotency-Key", required = false) idempotencyKey: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        sameOriginGuard.requireSameOrigin(request)
        val dto = parseStrict<ProviderBindingUpdateBody>(body) ?: return badRequest("invalid_json")
        val rev = dto.expectedRevision ?: return badRequest("missing_expected_revision")
        val cmd = ProviderBindingUpdateCmd(rev, dto.label, dto.state, idempotencyKey)
        return respond(service.updateProviderBinding(requireCaller(request), id, cmd))
    }

    @DeleteMapping("/provider-bindings/{id}")
    @RequiredScope(Permission.BUSINESS_PROVIDERS_CONFIGURE)
    fun revokeProviderBinding(
        @PathVariable id: UUID,
        @RequestBody(required = false) body: JsonNode?,
        @RequestHeader(value = "Idempotency-Key", required = false) idempotencyKey: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        sameOriginGuard.requireSameOrigin(request)
        val cmd = parseRevoke(body, idempotencyKey) ?: return invalidRevokeBody(request)
        return respond(service.revokeProviderBinding(requireCaller(request), id, cmd))
    }

    // ------------------------------------------------------------------ 2. clients

    @GetMapping("/clients")
    @RequiredScope(Permission.BUSINESS_CLIENTS_MANAGE)
    fun listClients(
        @RequestParam(defaultValue = "50") limit: Int,
        @RequestParam(defaultValue = "0") offset: Int,
        request: HttpServletRequest,
    ): ResponseEntity<Any> = respond(service.listClients(requireCaller(request), limit, offset))

    @GetMapping("/clients/{id}")
    @RequiredScope(Permission.BUSINESS_CLIENTS_MANAGE)
    fun getClient(
        @PathVariable id: UUID,
        request: HttpServletRequest,
    ): ResponseEntity<Any> =
        if (EntryHttp.accepts(request)) {
            entries.list(requireCaller(request), id, request)
        } else {
            EntryHttp.legacyView(request, respond(service.getClient(requireCaller(request), id)))
        }

    @PostMapping("/clients")
    @RequiredScope(Permission.BUSINESS_CLIENTS_MANAGE)
    fun createClient(
        @RequestBody body: JsonNode,
        @RequestHeader(value = "Idempotency-Key", required = false) idempotencyKey: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        sameOriginGuard.requireSameOrigin(request)
        val dto = parseStrict<ClientCreateBody>(body) ?: return badRequest("invalid_json")
        val cmd =
            ClientCreateCmd(
                code = dto.code.orEmpty(),
                displayName = dto.displayName.orEmpty(),
                kind = dto.kind.orEmpty(),
                browserOrigin = dto.browserOrigin,
                defaultAudience = dto.defaultAudience,
                redirects = dto.redirects ?: emptyList(),
                audiences = dto.audiences ?: emptyList(),
                idempotencyKey = idempotencyKey,
            )
        return respond(service.createClient(requireCaller(request), cmd))
    }

    @PutMapping("/clients/{id}")
    @RequiredScope(Permission.BUSINESS_CLIENTS_MANAGE)
    fun updateClient(
        @PathVariable id: UUID,
        @RequestBody body: RegistryItemBody,
        @RequestHeader(value = "Idempotency-Key", required = false) idempotencyKey: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        sameOriginGuard.requireSameOrigin(request)
        if (EntryHttp.sends(request)) return entries.command(requireCaller(request), id, body, idempotencyKey, request)
        val dto = parseStrict<ClientUpdateBody>(body.tree) ?: return badRequest("invalid_json")
        val rev = dto.expectedRevision ?: return badRequest("missing_expected_revision")
        val cmd =
            ClientUpdateCmd(
                expectedRevision = rev,
                displayName = dto.displayName,
                state = dto.state,
                browserOrigin = dto.browserOrigin,
                defaultAudience = dto.defaultAudience,
                redirects = dto.redirects,
                audiences = dto.audiences,
                idempotencyKey = idempotencyKey,
            )
        return respond(service.updateClient(requireCaller(request), id, cmd))
    }

    @DeleteMapping("/clients/{id}")
    @RequiredScope(Permission.BUSINESS_CLIENTS_MANAGE)
    fun revokeClient(
        @PathVariable id: UUID,
        @RequestBody(required = false) body: JsonNode?,
        @RequestHeader(value = "Idempotency-Key", required = false) idempotencyKey: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        sameOriginGuard.requireSameOrigin(request)
        val cmd = parseRevoke(body, idempotencyKey) ?: return invalidRevokeBody(request)
        return respond(service.revokeClient(requireCaller(request), id, cmd))
    }

    // ------------------------------------------------------------------ 3. services

    @GetMapping("/services")
    @RequiredScope(Permission.BUSINESS_SERVICES_MANAGE)
    fun listServices(
        @RequestParam(defaultValue = "50") limit: Int,
        @RequestParam(defaultValue = "0") offset: Int,
        request: HttpServletRequest,
    ): ResponseEntity<Any> = respond(service.listServices(requireCaller(request), limit, offset))

    @GetMapping("/services/{id}")
    @RequiredScope(Permission.BUSINESS_SERVICES_MANAGE)
    fun getService(
        @PathVariable id: UUID,
        request: HttpServletRequest,
    ): ResponseEntity<Any> = respond(service.getService(requireCaller(request), id))

    @PostMapping("/services")
    @RequiredScope(Permission.BUSINESS_SERVICES_MANAGE)
    fun createService(
        @RequestBody body: JsonNode,
        @RequestHeader(value = "Idempotency-Key", required = false) idempotencyKey: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        sameOriginGuard.requireSameOrigin(request)
        val cmdOrError = parseServiceCreateCommand(body, idempotencyKey)
        return cmdOrError.fold(
            onFailure = { badRequest(it.message ?: "invalid_json") },
            onSuccess = { respond(service.createService(requireCaller(request), it)) },
        )
    }

    private fun parseServiceCreateCommand(
        body: JsonNode,
        idempotencyKey: String?,
    ): Result<ServiceCreateCmd> {
        val dto = parseStrict<ServiceCreateBody>(body) ?: return Result.failure(IllegalArgumentException("invalid_json"))
        val clientId = dto.clientId ?: return Result.failure(IllegalArgumentException("missing_client_id"))
        val servicePrincipalId = dto.servicePrincipalId ?: return Result.failure(IllegalArgumentException("missing_service_principal_id"))
        val keyPin = dto.initialKey?.let(::toKeyPinCmd)
        return if (dto.initialKey != null && keyPin == null) {
            Result.failure(IllegalArgumentException("invalid_service_key_pin"))
        } else {
            Result.success(ServiceCreateCmd(clientId, servicePrincipalId, keyPin, idempotencyKey))
        }
    }

    @PutMapping("/services/{id}")
    @RequiredScope(Permission.BUSINESS_SERVICES_MANAGE)
    fun updateService(
        @PathVariable id: UUID,
        @RequestBody body: JsonNode,
        @RequestHeader(value = "Idempotency-Key", required = false) idempotencyKey: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        sameOriginGuard.requireSameOrigin(request)
        val dto = parseStrict<ServiceUpdateBody>(body) ?: return badRequest("invalid_json")
        val rev = dto.expectedRevision ?: return badRequest("missing_expected_revision")
        val addKey = dto.addKey?.let(::toKeyPinCmd)
        if (dto.addKey != null && addKey == null) return badRequest("invalid_service_key_pin")
        val cmd = ServiceUpdateCmd(rev, dto.servicePrincipalId, addKey, dto.retireKeyId, idempotencyKey)
        return respond(service.updateService(requireCaller(request), id, cmd))
    }

    @DeleteMapping("/services/{id}")
    @RequiredScope(Permission.BUSINESS_SERVICES_MANAGE)
    fun revokeService(
        @PathVariable id: UUID,
        @RequestBody(required = false) body: JsonNode?,
        @RequestHeader(value = "Idempotency-Key", required = false) idempotencyKey: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        sameOriginGuard.requireSameOrigin(request)
        val cmd = parseRevoke(body, idempotencyKey) ?: return invalidRevokeBody(request)
        return respond(service.revokeService(requireCaller(request), id, cmd))
    }

    // ------------------------------------------------------------------ 4. admissions

    @GetMapping("/admissions")
    @RequiredScope(Permission.BUSINESS_PRINCIPALS_MANAGE)
    fun listAdmissions(
        @RequestParam(defaultValue = "50") limit: Int,
        @RequestParam(defaultValue = "0") offset: Int,
        request: HttpServletRequest,
    ): ResponseEntity<Any> = respond(service.listAdmissions(requireCaller(request), limit, offset))

    @GetMapping("/admissions/{id}")
    @RequiredScope(Permission.BUSINESS_PRINCIPALS_MANAGE)
    fun getAdmission(
        @PathVariable id: UUID,
        request: HttpServletRequest,
    ): ResponseEntity<Any> = respond(service.getAdmission(requireCaller(request), id))

    @PostMapping("/admissions")
    @RequiredScope(Permission.BUSINESS_PRINCIPALS_MANAGE)
    fun createAdmission(
        @RequestBody body: JsonNode,
        @RequestHeader(value = "Idempotency-Key", required = false) idempotencyKey: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        sameOriginGuard.requireSameOrigin(request)
        val dto = parseStrict<AdmissionCreateBody>(body) ?: return badRequest("invalid_json")
        val clientId = dto.clientId ?: return badRequest("missing_client_id")
        val principalId = dto.principalId ?: return badRequest("missing_principal_id")
        val cmd = AdmissionCreateCmd(clientId, principalId, dto.audience.orEmpty(), dto.approvalId, idempotencyKey)
        return respond(service.createAdmission(requireCaller(request), cmd))
    }

    @PutMapping("/admissions/{id}")
    @RequiredScope(Permission.BUSINESS_PRINCIPALS_MANAGE)
    fun updateAdmission(
        @PathVariable id: UUID,
        @RequestBody body: JsonNode,
        @RequestHeader(value = "Idempotency-Key", required = false) idempotencyKey: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        sameOriginGuard.requireSameOrigin(request)
        val dto = parseStrict<AdmissionUpdateBody>(body) ?: return badRequest("invalid_json")
        val rev = dto.expectedRevision ?: return badRequest("missing_expected_revision")
        val cmd = AdmissionUpdateCmd(rev, dto.status.orEmpty(), idempotencyKey, dto.approvalId)
        return respond(service.updateAdmission(requireCaller(request), id, cmd))
    }

    @DeleteMapping("/admissions/{id}")
    @RequiredScope(Permission.BUSINESS_PRINCIPALS_MANAGE)
    fun revokeAdmission(
        @PathVariable id: UUID,
        @RequestBody(required = false) body: JsonNode?,
        @RequestHeader(value = "Idempotency-Key", required = false) idempotencyKey: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        sameOriginGuard.requireSameOrigin(request)
        val cmd = parseRevoke(body, idempotencyKey) ?: return invalidRevokeBody(request)
        return respond(service.revokeAdmission(requireCaller(request), id, cmd))
    }

    // ------------------------------------------------------------------ 5. tenant-bindings

    @GetMapping("/tenant-bindings")
    @RequiredScope(Permission.BUSINESS_TENANTS_MANAGE)
    fun listTenantBindings(
        @RequestParam(required = false) admissionId: UUID?,
        @RequestParam(defaultValue = "50") limit: Int,
        @RequestParam(defaultValue = "0") offset: Int,
        request: HttpServletRequest,
    ): ResponseEntity<Any> = respond(service.listTenantBindings(requireCaller(request), admissionId, limit, offset))

    @GetMapping("/tenant-bindings/{id}")
    @RequiredScope(Permission.BUSINESS_TENANTS_MANAGE)
    fun getTenantBinding(
        @PathVariable id: UUID,
        request: HttpServletRequest,
    ): ResponseEntity<Any> = respond(service.getTenantBinding(requireCaller(request), id))

    @PostMapping("/tenant-bindings")
    @RequiredScope(Permission.BUSINESS_TENANTS_MANAGE)
    fun createTenantBinding(
        @RequestBody body: JsonNode,
        @RequestHeader(value = "Idempotency-Key", required = false) idempotencyKey: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        sameOriginGuard.requireSameOrigin(request)
        val dto = parseStrict<TenantBindingCreateBody>(body) ?: return badRequest("invalid_json")
        val admissionId = dto.admissionId ?: return badRequest("missing_admission_id")
        val cmd = TenantBindingCreateCmd(admissionId, dto.scope.orEmpty(), dto.tenantId, dto.approvalId, idempotencyKey)
        return respond(service.createTenantBinding(requireCaller(request), cmd))
    }

    @PutMapping("/tenant-bindings/{id}")
    @RequiredScope(Permission.BUSINESS_TENANTS_MANAGE)
    fun updateTenantBinding(
        @PathVariable id: UUID,
        @RequestBody body: JsonNode,
        @RequestHeader(value = "Idempotency-Key", required = false) idempotencyKey: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        sameOriginGuard.requireSameOrigin(request)
        val dto = parseStrict<TenantBindingUpdateBody>(body) ?: return badRequest("invalid_json")
        val rev = dto.expectedRevision ?: return badRequest("missing_expected_revision")
        val cmd = TenantBindingUpdateCmd(rev, dto.state.orEmpty(), idempotencyKey, dto.approvalId)
        return respond(service.updateTenantBinding(requireCaller(request), id, cmd))
    }

    @DeleteMapping("/tenant-bindings/{id}")
    @RequiredScope(Permission.BUSINESS_TENANTS_MANAGE)
    fun revokeTenantBinding(
        @PathVariable id: UUID,
        @RequestBody(required = false) body: JsonNode?,
        @RequestHeader(value = "Idempotency-Key", required = false) idempotencyKey: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        sameOriginGuard.requireSameOrigin(request)
        val cmd = parseRevoke(body, idempotencyKey) ?: return invalidRevokeBody(request)
        return respond(service.revokeTenantBinding(requireCaller(request), id, cmd))
    }

    // ------------------------------------------------------------------ Helpers

    private fun invalidRevokeBody(request: HttpServletRequest): ResponseEntity<Any> =
        RegistryHttpAnswers.unsupportedDeleteBody(request, BusinessRequestAuthorizer.CODE_INVALID_INPUT)
            ?: badRequest("invalid_revoke_body")

    private fun parseRevoke(
        body: JsonNode?,
        idempotencyKey: String?,
    ): RevokeByRevisionCmd? {
        if (body == null || body.isNull || body.isMissingNode) return null
        val dto = parseStrict<RevokeBody>(body) ?: return null
        val rev = dto.expectedRevision ?: return null
        return RevokeByRevisionCmd(expectedRevision = rev, reason = dto.reason.orEmpty(), idempotencyKey = idempotencyKey)
    }

    private fun toKeyPinCmd(dto: ServiceKeyPinBody): ServiceKeyPinCmd? {
        val owner = dto.ownerPrincipalId ?: return null
        val from = dto.validFrom?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: return null
        val until = dto.validUntil?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: return null
        return ServiceKeyPinCmd(
            kid = dto.kid.orEmpty(),
            keySource = dto.keySource.orEmpty(),
            publicKeyJwkJson = dto.publicKeyJwkJson,
            managedJwksUri = dto.managedJwksUri,
            ownerPrincipalId = owner,
            validFrom = from,
            validUntil = until,
        )
    }

    /** Returns this registry's error envelope when Spring cannot convert a request body. */
    @ExceptionHandler(HttpMessageNotReadableException::class, HttpMediaTypeNotSupportedException::class)
    fun onUnreadableBody(error: Exception): ResponseEntity<Any> =
        RegistryHttpAnswers.unreadableBody(error, BusinessRequestAuthorizer.CODE_INVALID_INPUT)

    private inline fun <reified T> parseStrict(body: JsonNode): T? {
        if (!body.isObject) return null
        return try {
            strictMapper.treeToValue(body, T::class.java)
        } catch (_: JsonProcessingException) {
            null
        }
    }

    /** The success status comes from the outcome itself (R2-D5): 201 on a first create, 200 on its replay, 202 while pending. */
    private fun <T> respond(outcome: RegistryCommandOutcome<T>): ResponseEntity<Any> = RegistryHttpAnswers.respond(outcome) { it }

    private fun badRequest(reason: String): ResponseEntity<Any> =
        ResponseEntity
            .status(HttpStatus.BAD_REQUEST)
            .cacheControl(CacheControl.noStore())
            .body(
                ApiErrorResponse.of(
                    code = BusinessRequestAuthorizer.CODE_INVALID_INPUT,
                    message = "Invalid request body",
                    details = mapOf("reason" to reason),
                ),
            )

    private fun requireCaller(request: HttpServletRequest): BusinessBrowserPrincipal =
        requireNotNull(request.getAttribute(BusinessRequestAuthorizer.BUSINESS_PRINCIPAL_ATTR) as? BusinessBrowserPrincipal) {
            "Verified Business caller missing after ScopeInterceptor"
        }

    private data class ProviderBindingCreateBody(
        @JsonProperty("provider_id") val providerId: UUID? = null,
        @JsonProperty("client_id") val clientId: UUID? = null,
        @JsonProperty("audience") val audience: String? = null,
        @JsonProperty("label") val label: String? = null,
    )

    private data class ProviderBindingUpdateBody(
        @JsonProperty("expected_revision") val expectedRevision: Long? = null,
        @JsonProperty("label") val label: String? = null,
        @JsonProperty("state") val state: String? = null,
    )

    private data class ClientCreateBody(
        @JsonProperty("code") val code: String? = null,
        @JsonProperty("display_name") val displayName: String? = null,
        @JsonProperty("kind") val kind: String? = null,
        @JsonProperty("browser_origin") val browserOrigin: String? = null,
        @JsonProperty("default_audience") val defaultAudience: String? = null,
        @JsonProperty("redirects") val redirects: List<String>? = null,
        @JsonProperty("audiences") val audiences: List<String>? = null,
    )

    private data class ClientUpdateBody(
        @JsonProperty("expected_revision") val expectedRevision: Long? = null,
        @JsonProperty("display_name") val displayName: String? = null,
        @JsonProperty("state") val state: String? = null,
        @JsonProperty("browser_origin") val browserOrigin: String? = null,
        @JsonProperty("default_audience") val defaultAudience: String? = null,
        @JsonProperty("redirects") val redirects: List<String>? = null,
        @JsonProperty("audiences") val audiences: List<String>? = null,
    )

    private data class ServiceKeyPinBody(
        @JsonProperty("kid") val kid: String? = null,
        @JsonProperty("key_source") val keySource: String? = null,
        @JsonProperty("public_key_jwk_json") val publicKeyJwkJson: String? = null,
        @JsonProperty("managed_jwks_uri") val managedJwksUri: String? = null,
        @JsonProperty("owner_principal_id") val ownerPrincipalId: UUID? = null,
        @JsonProperty("valid_from") val validFrom: String? = null,
        @JsonProperty("valid_until") val validUntil: String? = null,
    )

    private data class ServiceCreateBody(
        @JsonProperty("client_id") val clientId: UUID? = null,
        @JsonProperty("service_principal_id") val servicePrincipalId: UUID? = null,
        @JsonProperty("initial_key") val initialKey: ServiceKeyPinBody? = null,
    )

    private data class ServiceUpdateBody(
        @JsonProperty("expected_revision") val expectedRevision: Long? = null,
        @JsonProperty("service_principal_id") val servicePrincipalId: UUID? = null,
        @JsonProperty("add_key") val addKey: ServiceKeyPinBody? = null,
        @JsonProperty("retire_key_id") val retireKeyId: UUID? = null,
    )

    private data class AdmissionCreateBody(
        @JsonProperty("client_id") val clientId: UUID? = null,
        @JsonProperty("principal_id") val principalId: UUID? = null,
        @JsonProperty("audience") val audience: String? = null,
        @JsonProperty("approval_id") val approvalId: UUID? = null,
    )

    private data class AdmissionUpdateBody(
        @JsonProperty("expected_revision") val expectedRevision: Long? = null,
        @JsonProperty("status") val status: String? = null,
        @JsonProperty("approval_id") val approvalId: UUID? = null,
    )

    private data class TenantBindingCreateBody(
        @JsonProperty("admission_id") val admissionId: UUID? = null,
        @JsonProperty("scope") val scope: String? = null,
        @JsonProperty("tenant_id") val tenantId: UUID? = null,
        @JsonProperty("approval_id") val approvalId: UUID? = null,
    )

    private data class TenantBindingUpdateBody(
        @JsonProperty("expected_revision") val expectedRevision: Long? = null,
        @JsonProperty("state") val state: String? = null,
        @JsonProperty("approval_id") val approvalId: UUID? = null,
    )

    private data class RevokeBody(
        @JsonProperty("expected_revision") val expectedRevision: Long? = null,
        @JsonProperty("reason") val reason: String? = null,
    )
}

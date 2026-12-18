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
import co.datapipelines.web.api.ApiErrorResponse
import co.datapipelines.web.api.ApiResponse
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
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
        objectMapper.copy().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true)

    // ------------------------------------------------------------------ 1. provider-bindings

    @GetMapping("/provider-bindings")
    @RequiredScope(Permission.BUSINESS_PROVIDERS_CONFIGURE)
    fun listProviderBindings(
        @RequestParam(defaultValue = "50") limit: Int,
        @RequestParam(defaultValue = "0") offset: Int,
    ): ResponseEntity<Any> = respond(service.listProviderBindings(limit, offset), HttpStatus.OK)

    @GetMapping("/provider-bindings/{id}")
    @RequiredScope(Permission.BUSINESS_PROVIDERS_CONFIGURE)
    fun getProviderBinding(
        @PathVariable id: UUID,
    ): ResponseEntity<Any> = respond(service.getProviderBinding(id), HttpStatus.OK)

    @PostMapping("/provider-bindings")
    @RequiredScope(Permission.BUSINESS_PROVIDERS_CONFIGURE)
    fun createProviderBinding(
        @RequestBody rawBody: String,
        @RequestHeader(value = "Idempotency-Key", required = false) idempotencyKey: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        sameOriginGuard.requireSameOrigin(request)
        val dto = parseStrict<ProviderBindingCreateBody>(rawBody) ?: return badRequest("invalid_json")
        val providerId = dto.providerId ?: return badRequest("missing_provider_id")
        val clientId = dto.clientId ?: return badRequest("missing_client_id")
        val cmd = ProviderBindingCreateCmd(providerId, clientId, dto.audience.orEmpty(), dto.label.orEmpty(), idempotencyKey)
        return respond(service.createProviderBinding(requireCaller(request), cmd), HttpStatus.CREATED)
    }

    @PutMapping("/provider-bindings/{id}")
    @RequiredScope(Permission.BUSINESS_PROVIDERS_CONFIGURE)
    fun updateProviderBinding(
        @PathVariable id: UUID,
        @RequestBody rawBody: String,
        @RequestHeader(value = "Idempotency-Key", required = false) idempotencyKey: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        sameOriginGuard.requireSameOrigin(request)
        val dto = parseStrict<ProviderBindingUpdateBody>(rawBody) ?: return badRequest("invalid_json")
        val rev = dto.expectedRevision ?: return badRequest("missing_expected_revision")
        val cmd = ProviderBindingUpdateCmd(rev, dto.label, dto.state, idempotencyKey)
        return respond(service.updateProviderBinding(requireCaller(request), id, cmd), HttpStatus.OK)
    }

    @DeleteMapping("/provider-bindings/{id}")
    @RequiredScope(Permission.BUSINESS_PROVIDERS_CONFIGURE)
    fun revokeProviderBinding(
        @PathVariable id: UUID,
        @RequestBody(required = false) rawBody: String?,
        @RequestHeader(value = "Idempotency-Key", required = false) idempotencyKey: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        sameOriginGuard.requireSameOrigin(request)
        val cmd = parseRevoke(rawBody, idempotencyKey) ?: return badRequest("invalid_revoke_body")
        return respond(service.revokeProviderBinding(requireCaller(request), id, cmd), HttpStatus.OK)
    }

    // ------------------------------------------------------------------ 2. clients

    @GetMapping("/clients")
    @RequiredScope(Permission.BUSINESS_CLIENTS_MANAGE)
    fun listClients(
        @RequestParam(defaultValue = "50") limit: Int,
        @RequestParam(defaultValue = "0") offset: Int,
    ): ResponseEntity<Any> = respond(service.listClients(limit, offset), HttpStatus.OK)

    @GetMapping("/clients/{id}")
    @RequiredScope(Permission.BUSINESS_CLIENTS_MANAGE)
    fun getClient(
        @PathVariable id: UUID,
    ): ResponseEntity<Any> = respond(service.getClient(id), HttpStatus.OK)

    @PostMapping("/clients")
    @RequiredScope(Permission.BUSINESS_CLIENTS_MANAGE)
    fun createClient(
        @RequestBody rawBody: String,
        @RequestHeader(value = "Idempotency-Key", required = false) idempotencyKey: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        sameOriginGuard.requireSameOrigin(request)
        val dto = parseStrict<ClientCreateBody>(rawBody) ?: return badRequest("invalid_json")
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
        return respond(service.createClient(requireCaller(request), cmd), HttpStatus.CREATED)
    }

    @PutMapping("/clients/{id}")
    @RequiredScope(Permission.BUSINESS_CLIENTS_MANAGE)
    fun updateClient(
        @PathVariable id: UUID,
        @RequestBody rawBody: String,
        @RequestHeader(value = "Idempotency-Key", required = false) idempotencyKey: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        sameOriginGuard.requireSameOrigin(request)
        val dto = parseStrict<ClientUpdateBody>(rawBody) ?: return badRequest("invalid_json")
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
        return respond(service.updateClient(requireCaller(request), id, cmd), HttpStatus.OK)
    }

    @DeleteMapping("/clients/{id}")
    @RequiredScope(Permission.BUSINESS_CLIENTS_MANAGE)
    fun revokeClient(
        @PathVariable id: UUID,
        @RequestBody(required = false) rawBody: String?,
        @RequestHeader(value = "Idempotency-Key", required = false) idempotencyKey: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        sameOriginGuard.requireSameOrigin(request)
        val cmd = parseRevoke(rawBody, idempotencyKey) ?: return badRequest("invalid_revoke_body")
        return respond(service.revokeClient(requireCaller(request), id, cmd), HttpStatus.OK)
    }

    // ------------------------------------------------------------------ 3. services

    @GetMapping("/services")
    @RequiredScope(Permission.BUSINESS_SERVICES_MANAGE)
    fun listServices(
        @RequestParam(defaultValue = "50") limit: Int,
        @RequestParam(defaultValue = "0") offset: Int,
    ): ResponseEntity<Any> = respond(service.listServices(limit, offset), HttpStatus.OK)

    @GetMapping("/services/{id}")
    @RequiredScope(Permission.BUSINESS_SERVICES_MANAGE)
    fun getService(
        @PathVariable id: UUID,
    ): ResponseEntity<Any> = respond(service.getService(id), HttpStatus.OK)

    @PostMapping("/services")
    @RequiredScope(Permission.BUSINESS_SERVICES_MANAGE)
    fun createService(
        @RequestBody rawBody: String,
        @RequestHeader(value = "Idempotency-Key", required = false) idempotencyKey: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        sameOriginGuard.requireSameOrigin(request)
        val cmdOrError = parseServiceCreateCommand(rawBody, idempotencyKey)
        return cmdOrError.fold(
            onFailure = { badRequest(it.message ?: "invalid_json") },
            onSuccess = { respond(service.createService(requireCaller(request), it), HttpStatus.CREATED) },
        )
    }

    private fun parseServiceCreateCommand(
        rawBody: String,
        idempotencyKey: String?,
    ): Result<ServiceCreateCmd> {
        val dto = parseStrict<ServiceCreateBody>(rawBody) ?: return Result.failure(IllegalArgumentException("invalid_json"))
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
        @RequestBody rawBody: String,
        @RequestHeader(value = "Idempotency-Key", required = false) idempotencyKey: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        sameOriginGuard.requireSameOrigin(request)
        val dto = parseStrict<ServiceUpdateBody>(rawBody) ?: return badRequest("invalid_json")
        val rev = dto.expectedRevision ?: return badRequest("missing_expected_revision")
        val addKey = dto.addKey?.let(::toKeyPinCmd)
        if (dto.addKey != null && addKey == null) return badRequest("invalid_service_key_pin")
        val cmd = ServiceUpdateCmd(rev, dto.servicePrincipalId, addKey, dto.retireKeyId, idempotencyKey)
        return respond(service.updateService(requireCaller(request), id, cmd), HttpStatus.OK)
    }

    @DeleteMapping("/services/{id}")
    @RequiredScope(Permission.BUSINESS_SERVICES_MANAGE)
    fun revokeService(
        @PathVariable id: UUID,
        @RequestBody(required = false) rawBody: String?,
        @RequestHeader(value = "Idempotency-Key", required = false) idempotencyKey: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        sameOriginGuard.requireSameOrigin(request)
        val cmd = parseRevoke(rawBody, idempotencyKey) ?: return badRequest("invalid_revoke_body")
        return respond(service.revokeService(requireCaller(request), id, cmd), HttpStatus.OK)
    }

    // ------------------------------------------------------------------ 4. admissions

    @GetMapping("/admissions")
    @RequiredScope(Permission.BUSINESS_PRINCIPALS_MANAGE)
    fun listAdmissions(
        @RequestParam(defaultValue = "50") limit: Int,
        @RequestParam(defaultValue = "0") offset: Int,
    ): ResponseEntity<Any> = respond(service.listAdmissions(limit, offset), HttpStatus.OK)

    @GetMapping("/admissions/{id}")
    @RequiredScope(Permission.BUSINESS_PRINCIPALS_MANAGE)
    fun getAdmission(
        @PathVariable id: UUID,
    ): ResponseEntity<Any> = respond(service.getAdmission(id), HttpStatus.OK)

    @PostMapping("/admissions")
    @RequiredScope(Permission.BUSINESS_PRINCIPALS_MANAGE)
    fun createAdmission(
        @RequestBody rawBody: String,
        @RequestHeader(value = "Idempotency-Key", required = false) idempotencyKey: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        sameOriginGuard.requireSameOrigin(request)
        val dto = parseStrict<AdmissionCreateBody>(rawBody) ?: return badRequest("invalid_json")
        val clientId = dto.clientId ?: return badRequest("missing_client_id")
        val principalId = dto.principalId ?: return badRequest("missing_principal_id")
        val cmd = AdmissionCreateCmd(clientId, principalId, dto.audience.orEmpty(), idempotencyKey)
        return respond(service.createAdmission(requireCaller(request), cmd), HttpStatus.CREATED)
    }

    @PutMapping("/admissions/{id}")
    @RequiredScope(Permission.BUSINESS_PRINCIPALS_MANAGE)
    fun updateAdmission(
        @PathVariable id: UUID,
        @RequestBody rawBody: String,
        @RequestHeader(value = "Idempotency-Key", required = false) idempotencyKey: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        sameOriginGuard.requireSameOrigin(request)
        val dto = parseStrict<AdmissionUpdateBody>(rawBody) ?: return badRequest("invalid_json")
        val rev = dto.expectedRevision ?: return badRequest("missing_expected_revision")
        val cmd = AdmissionUpdateCmd(rev, dto.status.orEmpty(), idempotencyKey)
        return respond(service.updateAdmission(requireCaller(request), id, cmd), HttpStatus.OK)
    }

    @DeleteMapping("/admissions/{id}")
    @RequiredScope(Permission.BUSINESS_PRINCIPALS_MANAGE)
    fun revokeAdmission(
        @PathVariable id: UUID,
        @RequestBody(required = false) rawBody: String?,
        @RequestHeader(value = "Idempotency-Key", required = false) idempotencyKey: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        sameOriginGuard.requireSameOrigin(request)
        val cmd = parseRevoke(rawBody, idempotencyKey) ?: return badRequest("invalid_revoke_body")
        return respond(service.revokeAdmission(requireCaller(request), id, cmd), HttpStatus.OK)
    }

    // ------------------------------------------------------------------ 5. tenant-bindings

    @GetMapping("/tenant-bindings")
    @RequiredScope(Permission.BUSINESS_TENANTS_MANAGE)
    fun listTenantBindings(
        @RequestParam(required = false) admissionId: UUID?,
        @RequestParam(defaultValue = "50") limit: Int,
        @RequestParam(defaultValue = "0") offset: Int,
    ): ResponseEntity<Any> = respond(service.listTenantBindings(admissionId, limit, offset), HttpStatus.OK)

    @GetMapping("/tenant-bindings/{id}")
    @RequiredScope(Permission.BUSINESS_TENANTS_MANAGE)
    fun getTenantBinding(
        @PathVariable id: UUID,
    ): ResponseEntity<Any> = respond(service.getTenantBinding(id), HttpStatus.OK)

    @PostMapping("/tenant-bindings")
    @RequiredScope(Permission.BUSINESS_TENANTS_MANAGE)
    fun createTenantBinding(
        @RequestBody rawBody: String,
        @RequestHeader(value = "Idempotency-Key", required = false) idempotencyKey: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        sameOriginGuard.requireSameOrigin(request)
        val dto = parseStrict<TenantBindingCreateBody>(rawBody) ?: return badRequest("invalid_json")
        val admissionId = dto.admissionId ?: return badRequest("missing_admission_id")
        val cmd = TenantBindingCreateCmd(admissionId, dto.scope.orEmpty(), dto.tenantId, idempotencyKey)
        return respond(service.createTenantBinding(requireCaller(request), cmd), HttpStatus.CREATED)
    }

    @PutMapping("/tenant-bindings/{id}")
    @RequiredScope(Permission.BUSINESS_TENANTS_MANAGE)
    fun updateTenantBinding(
        @PathVariable id: UUID,
        @RequestBody rawBody: String,
        @RequestHeader(value = "Idempotency-Key", required = false) idempotencyKey: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        sameOriginGuard.requireSameOrigin(request)
        val dto = parseStrict<TenantBindingUpdateBody>(rawBody) ?: return badRequest("invalid_json")
        val rev = dto.expectedRevision ?: return badRequest("missing_expected_revision")
        val cmd = TenantBindingUpdateCmd(rev, dto.state.orEmpty(), idempotencyKey)
        return respond(service.updateTenantBinding(requireCaller(request), id, cmd), HttpStatus.OK)
    }

    @DeleteMapping("/tenant-bindings/{id}")
    @RequiredScope(Permission.BUSINESS_TENANTS_MANAGE)
    fun revokeTenantBinding(
        @PathVariable id: UUID,
        @RequestBody(required = false) rawBody: String?,
        @RequestHeader(value = "Idempotency-Key", required = false) idempotencyKey: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        sameOriginGuard.requireSameOrigin(request)
        val cmd = parseRevoke(rawBody, idempotencyKey) ?: return badRequest("invalid_revoke_body")
        return respond(service.revokeTenantBinding(requireCaller(request), id, cmd), HttpStatus.OK)
    }

    // ------------------------------------------------------------------ Helpers

    private fun parseRevoke(
        rawBody: String?,
        idempotencyKey: String?,
    ): RevokeByRevisionCmd? {
        val body = rawBody?.takeIf { it.isNotBlank() } ?: return null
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
            approvedOrigins = dto.approvedOrigins ?: emptyList(),
            ownerPrincipalId = owner,
            validFrom = from,
            validUntil = until,
        )
    }

    private inline fun <reified T> parseStrict(raw: String): T? =
        try {
            strictMapper.readValue(raw, T::class.java)
        } catch (_: JsonProcessingException) {
            null
        }

    private fun <T> respond(
        outcome: RegistryCommandOutcome<T>,
        successStatus: HttpStatus,
    ): ResponseEntity<Any> =
        when (outcome) {
            is RegistryCommandOutcome.Applied -> {
                val status = if (outcome.replayed && successStatus == HttpStatus.CREATED) HttpStatus.OK else successStatus
                ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(ApiResponse.of(outcome.value))
            }

            is RegistryCommandOutcome.PendingSettlement -> {
                ResponseEntity
                    .status(HttpStatus.ACCEPTED)
                    .cacheControl(CacheControl.noStore())
                    .body(
                        ApiResponse.of(
                            mapOf(
                                "status" to "pending_settlement",
                                "transition_id" to outcome.transitionId.toString(),
                                "resource" to outcome.value,
                            ),
                        ),
                    )
            }

            is RegistryCommandOutcome.Rejected -> {
                ResponseEntity
                    .status(outcome.status)
                    .cacheControl(CacheControl.noStore())
                    .body(
                        ApiErrorResponse.of(
                            code = outcome.code,
                            message = outcome.message,
                            details = mapOf("reason" to outcome.reason),
                        ),
                    )
            }
        }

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
        @JsonProperty("approved_origins") val approvedOrigins: List<String>? = null,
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
    )

    private data class AdmissionUpdateBody(
        @JsonProperty("expected_revision") val expectedRevision: Long? = null,
        @JsonProperty("status") val status: String? = null,
    )

    private data class TenantBindingCreateBody(
        @JsonProperty("admission_id") val admissionId: UUID? = null,
        @JsonProperty("scope") val scope: String? = null,
        @JsonProperty("tenant_id") val tenantId: UUID? = null,
    )

    private data class TenantBindingUpdateBody(
        @JsonProperty("expected_revision") val expectedRevision: Long? = null,
        @JsonProperty("state") val state: String? = null,
    )

    private data class RevokeBody(
        @JsonProperty("expected_revision") val expectedRevision: Long? = null,
        @JsonProperty("reason") val reason: String? = null,
    )
}

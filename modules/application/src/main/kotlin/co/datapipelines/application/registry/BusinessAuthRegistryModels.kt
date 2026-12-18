package co.datapipelines.application.registry

import co.datapipelines.auth.business.BusinessClientRow
import co.datapipelines.auth.business.BusinessServiceKeyRow
import co.datapipelines.auth.business.BusinessServiceMappingRow
import java.time.Instant
import java.util.UUID

data class ProviderBindingCreateCmd(
    val providerId: UUID,
    val clientId: UUID,
    val audience: String,
    val label: String,
    val idempotencyKey: String? = null,
)

data class ProviderBindingUpdateCmd(
    val expectedRevision: Long,
    val label: String? = null,
    val state: String? = null,
    val idempotencyKey: String? = null,
)

data class ClientCreateCmd(
    val code: String,
    val displayName: String,
    val kind: String,
    val browserOrigin: String? = null,
    val defaultAudience: String? = null,
    val redirects: List<String> = emptyList(),
    val audiences: List<String> = emptyList(),
    val idempotencyKey: String? = null,
)

data class ClientUpdateCmd(
    val expectedRevision: Long,
    val displayName: String? = null,
    val state: String? = null,
    val browserOrigin: String? = null,
    val defaultAudience: String? = null,
    val redirects: List<String>? = null,
    val audiences: List<String>? = null,
    val idempotencyKey: String? = null,
)

/**
 * The origins the operator approves for Business credentials (#1293 round 5, R5-D5), canonical, from
 * `datapipelines.business.auth.managed-jwks-origins` and `datapipelines.business.auth.native-redirect-origins`. Empty
 * refuses: no managed key set is fetched and no native client is registered until an origin is listed.
 */
data class BusinessTrustedOrigins(
    val managedJwks: Set<String> = emptySet(),
    val nativeRedirect: Set<String> = emptySet(),
)

data class ServiceKeyPinCmd(
    val kid: String,
    val keySource: String,
    val publicKeyJwkJson: String? = null,
    val managedJwksUri: String? = null,
    val ownerPrincipalId: UUID,
    val validFrom: Instant,
    val validUntil: Instant,
)

data class ServiceCreateCmd(
    val clientId: UUID,
    val servicePrincipalId: UUID,
    val initialKey: ServiceKeyPinCmd? = null,
    val idempotencyKey: String? = null,
)

data class ServiceUpdateCmd(
    val expectedRevision: Long,
    val servicePrincipalId: UUID? = null,
    val addKey: ServiceKeyPinCmd? = null,
    val retireKeyId: UUID? = null,
    val idempotencyKey: String? = null,
)

data class AdmissionCreateCmd(
    val clientId: UUID,
    val principalId: UUID,
    val audience: String,
    /** An approval recorded for exactly this change; required when the caller admits itself (R2-D8). */
    val approvalId: UUID? = null,
    val idempotencyKey: String? = null,
)

data class AdmissionUpdateCmd(
    val expectedRevision: Long,
    val status: String,
    val idempotencyKey: String? = null,
    /** Required when the caller enables an admission of its own principal (R2-D8). */
    val approvalId: UUID? = null,
)

data class TenantBindingCreateCmd(
    val admissionId: UUID,
    val scope: String,
    val tenantId: UUID? = null,
    /** An approval recorded for exactly this change; required on the caller's own admission (R2-D8). */
    val approvalId: UUID? = null,
    val idempotencyKey: String? = null,
)

data class TenantBindingUpdateCmd(
    val expectedRevision: Long,
    val state: String,
    val idempotencyKey: String? = null,
    /** Required when the caller enables a binding on its own admission (R2-D8). */
    val approvalId: UUID? = null,
)

data class RevokeByRevisionCmd(
    val expectedRevision: Long,
    val reason: String,
    val idempotencyKey: String? = null,
)

data class ClientProfileView(
    val client: BusinessClientRow,
    val redirects: List<String>,
    val audiences: List<String>,
)

data class ServiceProfileView(
    val mapping: BusinessServiceMappingRow,
    val keys: List<BusinessServiceKeyRow>,
)

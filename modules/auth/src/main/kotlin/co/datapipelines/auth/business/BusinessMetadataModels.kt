package co.datapipelines.auth.business

import java.time.Instant
import java.util.UUID

/** Immutable V1 seed identifiers shared inside `modules/auth` (mirrors `V1__business_metadata.sql`). */
object BusinessSeedConstants {
    val DEFAULT_TENANT_ID: UUID = UUID.fromString("00000000-0000-4000-8000-00000000b001")
    const val DEFAULT_TENANT_CODE: String = "default"
    val ADMIN_ROLE_ID: UUID = UUID.fromString("00000000-0000-4000-8000-00000000b100")
    const val ADMIN_ROLE_CODE: String = "business.admin"
    const val ADMIN_ROLE_VERSION: Int = 1
    val BUILTIN_OWNER_WORKSPACE_ID: UUID = UUID.fromString("00000000-0000-4000-8000-00000000b000")
    const val INSTALLATION_SINGLETON_KEY: Short = 1
    const val PROOF_TTL_MINUTES: Long = 10L
    const val RESERVED_IMPERSONATE_PERMISSION: String = "principal.impersonate"

    /** The version of the built-in role and of each of its six permissions; no other version of them is ever selected. */
    const val BUILT_IN_VERSION: Int = 1
    val BUILT_IN_PERMISSION_IDS: Set<UUID> =
        setOf(
            UUID.fromString("00000000-0000-4000-8000-00000000b201"),
            UUID.fromString("00000000-0000-4000-8000-00000000b202"),
            UUID.fromString("00000000-0000-4000-8000-00000000b203"),
            UUID.fromString("00000000-0000-4000-8000-00000000b204"),
            UUID.fromString("00000000-0000-4000-8000-00000000b205"),
            UUID.fromString("00000000-0000-4000-8000-00000000b206"),
        )
}

data class BusinessInstallationRow(
    val singletonKey: Short,
    val installationId: UUID,
    val restoreEpoch: Long,
    val authorizationRevision: Long,
    val multiTenantEnabled: Boolean,
    val defaultTenantId: UUID,
    val setupCompleted: Boolean,
    val setupCompletedAt: Instant?,
    val serviceState: String,
    val updatedAt: Instant,
)

data class BusinessTenantRow(
    val id: UUID,
    val code: String,
    val displayName: String,
    val isDefault: Boolean,
    val status: String,
    val revision: Long,
)

data class BusinessPrincipalRow(
    val id: UUID,
    val kind: String,
    val status: String,
    val ownerPrincipalId: UUID?,
    val revision: Long,
)

data class BusinessIdentityLinkRow(
    val id: UUID,
    val principalId: UUID,
    val issuer: String,
    val subject: String,
    val status: String,
    val revision: Long,
    val sourceRevision: Long,
    val revokedAt: Instant?,
    val providerId: UUID? = null,
    val authBindingId: UUID,
)

/** Non-authenticating raw target intent (`CreatePendingIdentityLink`, V3 `business_auth.identity_link_intents`). */
data class BusinessIdentityLinkIntentRow(
    val id: UUID,
    val principalId: UUID,
    val issuer: String,
    val subject: String,
    val status: String,
    val revision: Long,
    val sourceRevision: Long,
    val revokedAt: Instant?,
)

/** Staged verified enrollment attempt (`#1254`, V3 `business_auth.identity_link_attempts`). */
data class BusinessIdentityLinkAttemptRow(
    val attemptId: UUID,
    val linkId: UUID,
    val principalId: UUID,
    val providerId: UUID,
    val providerRevision: Long,
    val authIdentityId: UUID,
    val authBindingId: UUID,
    val generation: Long,
    val state: String,
    val domainReceiptId: String?,
    val expectedPinsJson: String,
)

data class BusinessMembershipRow(
    val id: UUID,
    val tenantId: UUID,
    val principalId: UUID,
    val status: String,
    val validFrom: Instant,
    val validUntil: Instant?,
    val revision: Long,
)

data class BusinessClientRow(
    val id: UUID,
    val code: String,
    val kind: String,
    val enabled: Boolean,
    val revision: Long,
    val displayName: String = code,
    val state: String = if (enabled) "ACTIVE" else "DISABLED",
    val pkceMethod: String? = null,
    val tokenEndpointAuthMethod: String = if (kind == "confidential") "private_key_jwt" else "none",
    val browserOrigin: String? = null,
    val defaultAudience: String? = null,
    val revokedAt: Instant? = null,
)

data class BusinessProviderBindingRow(
    val id: UUID,
    val providerId: UUID,
    val clientId: UUID,
    val audience: String,
    val label: String,
    val state: String,
    val revision: Long,
    val revokedAt: Instant?,
)

data class BusinessClientRedirectRow(
    val id: UUID,
    val clientId: UUID,
    val clientKind: String,
    val exactUri: String,
    val state: String,
    val revision: Long,
    val createdAt: Instant,
)

data class BusinessClientAudienceRow(
    val id: UUID,
    val clientId: UUID,
    val audience: String,
    val state: String,
    val revision: Long,
    val createdAt: Instant,
)

data class BusinessAdmissionScopeRow(
    val id: UUID,
    val admissionId: UUID,
    val scope: String,
    val tenantId: UUID?,
    val state: String,
    val revision: Long,
    val revokedAt: Instant?,
)

data class BusinessServiceKeyRow(
    val id: UUID,
    val clientId: UUID,
    val kid: String,
    val keySource: String,
    val publicKeyJwkJson: String?,
    val managedJwksUri: String?,
    val ownerPrincipalId: UUID,
    val state: String,
    val validFrom: Instant,
    val validUntil: Instant,
    val retiredAt: Instant?,
    val revision: Long,
    /** SHA-256 hex of the managed key set the pin was checked against (R5-D6); null for a `public_jwk` pin. */
    val managedJwksDigest: String? = null,
)

/**
 * Single-statement primary-PostgreSQL resolution snapshot for `ClientRegistry.resolve` (#1293 §A.3).
 * Keeps query count strictly bounded and independent of sibling client/binding/admission counts.
 */
data class BusinessClientResolutionRow(
    val serviceState: String,
    val installationRevision: Long,
    val registryRevision: Long,
    val client: BusinessClientRow?,
    val audienceApproved: Boolean,
    val principal: BusinessPrincipalRow?,
    val serviceOwnerPrincipalId: UUID?,
    val serviceOwnerActive: Boolean,
    val serviceMappingRevision: Long?,
    val admission: BusinessClientAdmissionRow?,
    val admissionScope: BusinessAdmissionScopeRow?,
    val tenantActive: Boolean,
    val membershipCurrent: Boolean,
    val evaluatedAt: Instant,
)

data class BusinessClientAdmissionRow(
    val id: UUID,
    val clientId: UUID,
    val principalId: UUID,
    val audience: String,
    val status: String,
    val revision: Long,
)

data class BusinessServiceMappingRow(
    val clientId: UUID,
    val servicePrincipalId: UUID,
    val clientCode: String,
    val clientEnabled: Boolean,
    val principalStatus: String,
    val ownerPrincipalId: UUID?,
    val revision: Long,
)

data class BusinessDatasourceBindingRow(
    val id: UUID,
    val workspaceId: UUID,
    val logicalName: String,
    val physicalDatasourceName: String,
    val status: String,
    val revision: Long,
)

data class BusinessDefinitionVersionRow(
    val kind: String,
    val definitionId: UUID,
    val code: String,
    val ownerWorkspaceId: UUID,
    val version: Int,
    val status: String,
    val contentJson: String,
    val contentDigest: String,
    val delegable: Boolean,
    val privileged: Boolean,
    val retired: Boolean,
    val permissionPins: Set<Pair<UUID, Int>>,
)

data class BusinessActiveManifestRow(
    val kind: String,
    val definitionId: UUID,
    val selectedVersion: Int,
    val authorizationRevision: Long,
)

data class BusinessRoleGenerationRow(
    val roleNamespace: String,
    val roleId: UUID,
    val perRoleGeneration: Long,
    val evictionGeneration: Long,
)

data class BusinessCustomRoleRow(
    val id: UUID,
    val code: String,
    val status: String,
    val activeVersion: Int?,
    val revision: Long,
)

data class BusinessCustomRoleVersionRow(
    val customRoleId: UUID,
    val version: Int,
    val status: String,
    val contentJson: String,
    val contentDigest: String,
    val permissionPins: Set<Pair<UUID, Int>>,
)

data class BusinessAssignmentRow(
    val id: UUID,
    val principalId: UUID,
    val roleNamespace: String,
    val roleId: UUID,
    val customRoleVersion: Int?,
    val scope: String,
    val tenantId: UUID?,
    val status: String,
    val provenance: String,
    val grantRevision: Long,
    val sourceRevision: Long,
    val validFrom: Instant,
    val validUntil: Instant?,
    val revokedAt: Instant?,
    val holdAssignmentId: UUID? = null,
)

data class BusinessApprovalRow(
    val id: UUID,
    val initiatorPrincipalId: UUID,
    val approverPrincipalId: UUID,
    val scope: String,
    val tenantId: UUID?,
    val changeDigest: String,
    val expectedRevisionsJson: String,
    val status: String,
    val expiresAt: Instant,
    val consumedAt: Instant?,
)

data class BusinessSessionRow(
    val sid: UUID,
    val clientId: UUID,
    val subjectPrincipalId: UUID,
    val actorPrincipalId: UUID?,
    val selectedAssignmentId: UUID?,
    val sessionRevision: Long,
    val contextRevision: Long,
    val restoreEpoch: Long,
    val state: String,
    val expiresAt: Instant,
)

data class BusinessCommandReceiptRow(
    val id: UUID,
    val commandIdentityKey: String,
    val callerPrincipalId: UUID,
    val clientId: UUID?,
    val actorPrincipalId: UUID?,
    val scope: String,
    val tenantId: UUID?,
    val commandKind: String,
    val requestDigest: String,
    val state: String,
    val transitionId: UUID?,
    val resultRef: String?,
    val resultRevision: Long?,
    val correlationId: UUID,
)

data class BusinessSetupProofRow(
    val id: UUID,
    val proofDigest: String,
    val purpose: String,
    val targetPrincipalId: UUID,
    val operatorId: String,
    val reviewerId: String?,
    val evidenceRef: String,
    val reasonCode: String,
    val expectedRevision: Long,
    val restoreEpoch: Long,
    val status: String,
    val expiresAt: Instant,
    val consumedAt: Instant?,
)

/** One released permission version as a role pins it; [selected] says whether the active manifest selects that version. */
data class BusinessPermissionPinDetail(
    val permissionId: UUID,
    val permissionVersion: Int,
    val code: String,
    val delegable: Boolean,
    val privileged: Boolean,
    val retired: Boolean,
    val selected: Boolean,
)

/** One assignment with what the primary says now about everything it depends on. */
data class BusinessAssignmentUsabilityRow(
    val assignment: BusinessAssignmentRow,
    val started: Boolean,
    val ended: Boolean,
    val tenantActive: Boolean,
    val membershipCurrent: Boolean,
    val roleUsable: Boolean,
    val tenantAssignmentConflict: Boolean,
)

/** Who holds a code, in any definition kind or as a custom role. */
data class BusinessCodeOwnerRow(
    val kind: String,
    val ownerId: UUID,
)

/** The version-independent facts of one definition: they are fixed by its first version. */
data class BusinessDefinitionHeadRow(
    val code: String,
    val ownerWorkspaceId: UUID,
    val retired: Boolean,
)

data class BusinessReverseRefsRow(
    val permissionId: UUID,
    val permissionVersion: Int?,
    val standardRoles: Set<Pair<UUID, Int>>,
    val policies: Set<Pair<UUID, Int>>,
    val customRoles: Set<Pair<UUID, Int>>,
)

/**
 * One grant resolution as one statement read it. The `…Current`, `…Usable` and `…Active` flags were decided by the primary at
 * [evaluatedAt]; [assignment] is null both for an unknown id and for an assignment of another principal.
 */
data class BusinessGrantLookupRow(
    val serviceState: String,
    val restoreEpoch: Long,
    val authorizationRevision: Long,
    val principal: BusinessPrincipalRow?,
    val ownerActive: Boolean,
    val actor: BusinessPrincipalRow?,
    val actorAssignmentUsable: Boolean,
    val clientEnabled: Boolean,
    val admission: BusinessClientAdmissionRow?,
    val assignment: BusinessAssignmentRow?,
    val assignmentCurrent: Boolean,
    val tenantActive: Boolean,
    val membership: BusinessMembershipRow?,
    val membershipCurrent: Boolean,
    val usableRoleVersion: Int?,
    val perRoleGeneration: Long?,
    val evictionGeneration: Long?,
    val evaluatedAt: Instant,
    val tenantAssignmentConflict: Boolean,
    val actorTenantAssignmentConflict: Boolean,
)

/** A tenant authority lookup shares one database time and authorization revision with its assignment. */
data class BusinessTenantAssignmentSnapshot(
    val serviceState: String,
    val authorizationRevision: Long,
    val evaluatedAt: Instant,
    val conflict: Boolean,
    val assignment: BusinessAssignmentRow?,
    val roleVersion: Int?,
)

data class BusinessSetupIssueRequest(
    val targetPrincipalId: UUID,
    val operatorId: String,
    val reviewerId: String? = null,
    val evidenceRef: String,
    val reasonCode: String,
    val expectedRevision: Long? = null,
    val correlationId: UUID = UUID.randomUUID(),
)

data class BusinessSetupIssueResult(
    val proofId: UUID,
    val purpose: String,
    val targetPrincipalId: UUID,
    val proofToken: String,
    val expectedRevision: Long,
    val restoreEpoch: Long,
    val expiresAt: Instant,
    val correlationId: UUID,
) {
    /** Never print the one-time proof token in logs or exceptions. */
    override fun toString(): String =
        "BusinessSetupIssueResult(proofId=$proofId, purpose=$purpose, targetPrincipalId=$targetPrincipalId, " +
            "proofToken=<redacted>, expectedRevision=$expectedRevision, restoreEpoch=$restoreEpoch, " +
            "expiresAt=$expiresAt, correlationId=$correlationId)"
}

data class BusinessSetupConfirmRequest(
    val proofToken: String,
    val targetPrincipalId: UUID,
    val issuer: String? = null,
    val subject: String? = null,
    val operatorId: String? = null,
    val evidenceRef: String? = null,
    val expectedRevision: Long? = null,
    val correlationId: UUID = UUID.randomUUID(),
) {
    override fun toString(): String =
        "BusinessSetupConfirmRequest(proofToken=<redacted>, targetPrincipalId=$targetPrincipalId, " +
            "expectedRevision=$expectedRevision, operatorId=$operatorId, correlationId=$correlationId)"
}

data class BusinessSetupConfirmResult(
    val purpose: String,
    val principalId: UUID,
    val identityLinkId: UUID?,
    val assignmentId: UUID,
    val resultingRevision: Long,
    val correlationId: UUID,
)

/** Typed failure thrown by [BusinessSetupService] with safe reason codes and never containing raw proofs. */
class BusinessSetupException(
    val code: String,
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/**
 * Internal verified intent supplied only by #1298's configured startup caller to
 * [BusinessSetupService.reserveConfiguredSetup] (#1337 §A.2).
 */
data class VerifiedConfiguredSetupIntent(
    val intentId: UUID,
    val operatorId: String,
    val evidenceRef: String,
    val reasonCode: String,
    val correlationId: UUID = UUID.randomUUID(),
)

/** Committed result of [BusinessSetupService.reserveConfiguredSetup] (#1337 §A.2). */
data class BusinessConfiguredSetupResult<T>(
    val targetPrincipalId: UUID,
    val identityId: UUID,
    val identityRevision: Long,
    val generation: Long,
    val value: T,
    val correlationId: UUID,
)

/** Verified Business enrollment attempt passed to `reservePending` (#1337 §A.2, #1254). */
data class VerifiedBusinessEnrollmentAttempt(
    val attemptId: UUID,
    val linkId: UUID,
    val principalId: UUID,
    val providerId: UUID,
    val providerRevision: Long,
    val issuer: String,
    val subject: String,
    val verifiedEmail: String,
    val sourceRevision: Long = 1L,
    val actorId: String = "business:enrollment",
    val correlationId: UUID = UUID.randomUUID(),
) {
    override fun toString(): String =
        "VerifiedBusinessEnrollmentAttempt(attemptId=$attemptId, linkId=$linkId, principalId=$principalId, providerId=$providerId)"
}

/** Result of `reservePending` handed to #1254 / #1300 (#1337 §A.2). */
data class BusinessEnrollmentReservation(
    val attemptId: UUID,
    val linkId: UUID,
    val principalId: UUID,
    val identityId: UUID,
    val identityRevision: Long,
    val bindingId: UUID,
    val bindingRevision: Long,
    val generation: Long,
    val correlationId: UUID,
)

/** Result of verifying an enrollment attempt (#1254). Production default refuses missing verifier. */
sealed interface AttemptVerificationResult {
    data object Verified : AttemptVerificationResult

    data class Refused(
        val reasonCode: String,
    ) : AttemptVerificationResult
}

/** Port implemented by #1254 (isolated test doubles in test source sets only; production defaults FAIL_CLOSED). */
fun interface BusinessIdentityAttemptVerifier {
    fun verifyAttempt(attempt: VerifiedBusinessEnrollmentAttempt): AttemptVerificationResult

    companion object {
        val FAIL_CLOSED: BusinessIdentityAttemptVerifier =
            BusinessIdentityAttemptVerifier { AttemptVerificationResult.Refused("verifier_unavailable") }
    }
}

/** Result of verifying a committed #1300 domain receipt. Production default refuses missing verifier. */
sealed interface DomainReceiptVerificationResult {
    data object Confirmed : DomainReceiptVerificationResult

    data class Refused(
        val reasonCode: String,
    ) : DomainReceiptVerificationResult
}

/** Port implemented by #1300 (isolated test doubles in test source sets only; production defaults FAIL_CLOSED). */
fun interface BusinessDomainReceiptVerifier {
    fun verifyCommittedReceipt(
        attempt: BusinessIdentityLinkAttemptRow,
        domainReceiptId: String,
    ): DomainReceiptVerificationResult

    companion object {
        val FAIL_CLOSED: BusinessDomainReceiptVerifier =
            BusinessDomainReceiptVerifier { _, _ -> DomainReceiptVerificationResult.Refused("verifier_unavailable") }
    }
}

/** The rows a Business reduction ends, with fixed SQL expressions for reading their state and revision. */
enum class BusinessReductionTarget(
    val wire: String,
    internal val table: String,
    internal val stateExpression: String = "status",
    internal val revisionColumn: String = "revision",
    internal val idColumn: String = "id",
) {
    ASSIGNMENT("assignment", "business_auth.assignments", revisionColumn = "grant_revision"),
    PRINCIPAL("principal", "business_auth.principals"),

    /**
     * One link lineage (#1337 r3 D3): the bound link, or the raw target intent of the same id while no bound link exists.
     * Revoking either is the same `RevokeIdentityLink` reduction with the same receipt.
     */
    IDENTITY_LINK(
        "identity_link",
        "(SELECT l.id, l.status, l.revision FROM business_auth.identity_links l " +
            "UNION ALL SELECT i.id, i.status, i.revision FROM business_auth.identity_link_intents i " +
            "WHERE NOT EXISTS (SELECT 1 FROM business_auth.identity_links b WHERE b.id = i.id)) AS link_lineage",
    ),
    MEMBERSHIP("membership", "business_auth.memberships"),
    CLIENT_ADMISSION("client_admission", "business_auth.client_admissions"),
    CLIENT("client", "business_auth.clients", stateExpression = "CASE WHEN enabled THEN 'ENABLED' ELSE 'DISABLED' END"),

    /** The rows a registry command ends (#1293 round 2, R2-D5); a provider is read through the System repository. */
    PROVIDER("provider", "public.auth_providers", stateExpression = "state"),
    PROVIDER_SYSTEM(
        "provider_system",
        "public.auth_providers",
        stateExpression = "CASE WHEN system_enabled THEN 'SYSTEM_ENABLED' ELSE 'SYSTEM_DISABLED' END",
    ),
    PROVIDER_BINDING("provider_binding", "business_auth.provider_bindings", stateExpression = "state"),
    CLIENT_PROFILE("client_profile", "business_auth.clients", stateExpression = "state"),
    CLIENT_AUDIENCE("client_audience", "business_auth.client_audiences", stateExpression = "state"),
    CLIENT_REDIRECT("client_redirect", "business_auth.client_redirects", stateExpression = "state"),
    SERVICE_KEY("service_key", "business_auth.service_keys", stateExpression = "state"),
    ADMISSION_SCOPE("admission_scope", "business_auth.admission_scopes", stateExpression = "state"),

    /** A System approval of one exact origin and return (#1338), read through the System repository on either side. */
    ENTRY_APPROVAL(
        "entry_approval",
        "public.auth_entry_approvals",
        stateExpression = "state",
        revisionColumn = "approval_revision",
        idColumn = "approval_id",
    ),

    /** A System client's entry binding (#1338; its writer is #1333's). */
    SYSTEM_ENTRY("system_entry", "public.auth_system_entries", revisionColumn = "entry_revision", idColumn = "entry_id"),

    /** A Business client's entry binding (#1338). */
    CLIENT_ENTRY("client_entry", "business_auth.client_entries", revisionColumn = "entry_revision", idColumn = "entry_id"),
    ;

    /** Whether the row lives in the System schema, which is readable with Business off. */
    val isSystem: Boolean get() = table.startsWith("public.")

    companion object {
        private val BY_WIRE = entries.associateBy(BusinessReductionTarget::wire)

        fun fromWireOrNull(value: String): BusinessReductionTarget? = BY_WIRE[value]
    }
}

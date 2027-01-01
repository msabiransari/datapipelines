package co.datapipelines.authorization

import java.time.Instant
import java.util.UUID

/**
 * Immutable built-in Business metadata identifiers seeded in `business_auth` V1 (#1292 §A.3.4).
 *
 * Downstream consumers (#1293, #1239, #1297) import these exact UUIDs and codes directly rather
 * than duplicating literal strings or IDs.
 */
object BusinessSeedPins {
    /** Fixed built-in owner workspace UUID for platform-seeded Business definitions. */
    val BUILT_IN_OWNER_WORKSPACE_ID: UUID = UUID.fromString("00000000-0000-4000-8000-00000000b000")

    /** Fixed UUID of the single real default tenant seeded once by V1. */
    val DEFAULT_TENANT_ID: UUID = UUID.fromString("00000000-0000-4000-8000-00000000b001")
    const val DEFAULT_TENANT_CODE: String = "default"

    /** Reserved immutable standard role `business.admin` v1. */
    val BUSINESS_ADMIN_ROLE_ID: UUID = UUID.fromString("00000000-0000-4000-8000-00000000b100")
    const val BUSINESS_ADMIN_ROLE_CODE: String = "business.admin"
    const val BUSINESS_ADMIN_ROLE_VERSION: Int = 1
    const val INITIAL_GENERATION: Long = 1L

    /** Reserved support acting permission code (never granted to `business.admin` or custom roles). */
    const val PRINCIPAL_IMPERSONATE_CODE: String = "principal.impersonate"

    /** Six exact administration permissions seeded in V1 and pinned to `business.admin` v1. */
    val PROVIDERS_CONFIGURE_ID: UUID = UUID.fromString("00000000-0000-4000-8000-00000000b201")
    val CLIENTS_MANAGE_ID: UUID = UUID.fromString("00000000-0000-4000-8000-00000000b202")
    val SERVICES_MANAGE_ID: UUID = UUID.fromString("00000000-0000-4000-8000-00000000b203")
    val PRINCIPALS_MANAGE_ID: UUID = UUID.fromString("00000000-0000-4000-8000-00000000b204")
    val TENANTS_MANAGE_ID: UUID = UUID.fromString("00000000-0000-4000-8000-00000000b205")
    val ASSIGNMENTS_MANAGE_ID: UUID = UUID.fromString("00000000-0000-4000-8000-00000000b206")

    const val PROVIDERS_CONFIGURE_CODE: String = "providers.configure"
    const val CLIENTS_MANAGE_CODE: String = "clients.manage"
    const val SERVICES_MANAGE_CODE: String = "services.manage"
    const val PRINCIPALS_MANAGE_CODE: String = "principals.manage"
    const val TENANTS_MANAGE_CODE: String = "tenants.manage"
    const val ASSIGNMENTS_MANAGE_CODE: String = "assignments.manage"

    val SEEDED_ADMIN_PERMISSIONS: Map<UUID, String> =
        linkedMapOf(
            PROVIDERS_CONFIGURE_ID to PROVIDERS_CONFIGURE_CODE,
            CLIENTS_MANAGE_ID to CLIENTS_MANAGE_CODE,
            SERVICES_MANAGE_ID to SERVICES_MANAGE_CODE,
            PRINCIPALS_MANAGE_ID to PRINCIPALS_MANAGE_CODE,
            TENANTS_MANAGE_ID to TENANTS_MANAGE_CODE,
            ASSIGNMENTS_MANAGE_ID to ASSIGNMENTS_MANAGE_CODE,
        )

    /** Reserved permission codes that custom roles may never include. */
    val RESERVED_SUPPORT_PERMISSIONS: Set<String> = setOf(PRINCIPAL_IMPERSONATE_CODE)
}

private const val BUSINESS_HTTP_BAD_REQUEST = 400
private const val BUSINESS_HTTP_UNAUTHORIZED = 401
private const val BUSINESS_HTTP_FORBIDDEN = 403
private const val BUSINESS_HTTP_NOT_FOUND = 404
private const val BUSINESS_HTTP_CONFLICT = 409
private const val BUSINESS_HTTP_UNAVAILABLE = 503

/**
 * Maps Business metadata failures strictly to F01's `application.*` error contract (#1292 §A.2).
 * No new public error codes are introduced.
 */
enum class BusinessError(
    val code: String,
    val httpStatus: Int,
) {
    INVALID_INPUT("application.invalid_input", BUSINESS_HTTP_BAD_REQUEST),
    UNAUTHENTICATED("application.invalid_token", BUSINESS_HTTP_UNAUTHORIZED),
    DENIED("application.not_allowed", BUSINESS_HTTP_FORBIDDEN),
    CONCEALED("application.not_found", BUSINESS_HTTP_NOT_FOUND),
    CONFLICT("application.conflict", BUSINESS_HTTP_CONFLICT),
    CONTEXT_CHANGED("application.context_changed", BUSINESS_HTTP_CONFLICT),
    IMPAIRED("application.unavailable", BUSINESS_HTTP_UNAVAILABLE),
}

enum class BusinessPrincipalKind(
    val wire: String,
) {
    HUMAN("human"),
    SERVICE("service"),
    ;

    companion object {
        private val BY_WIRE = entries.associateBy(BusinessPrincipalKind::wire)

        fun fromWire(value: String): BusinessPrincipalKind =
            requireNotNull(BY_WIRE[value]) { "Unsupported Business principal kind: $value" }
    }
}

enum class BusinessPrincipalStatus(
    val wire: String,
) {
    ACTIVE("ACTIVE"),
    DISABLED("DISABLED"),
    REVOKED("REVOKED"),
    ;

    companion object {
        private val BY_WIRE = entries.associateBy(BusinessPrincipalStatus::wire)

        fun fromWire(value: String): BusinessPrincipalStatus =
            requireNotNull(BY_WIRE[value]) { "Unsupported Business principal status: $value" }
    }
}

enum class BusinessIdentityLinkStatus(
    val wire: String,
) {
    PENDING("PENDING"),
    ACTIVE("ACTIVE"),
    REVOKED("REVOKED"),
    QUARANTINED("QUARANTINED"),
    ;

    companion object {
        private val BY_WIRE = entries.associateBy(BusinessIdentityLinkStatus::wire)

        fun fromWire(value: String): BusinessIdentityLinkStatus =
            requireNotNull(BY_WIRE[value]) { "Unsupported Business identity link status: $value" }
    }
}

enum class BusinessMembershipStatus(
    val wire: String,
) {
    ACTIVE("ACTIVE"),
    DISABLED("DISABLED"),
    REVOKED("REVOKED"),
    ;

    companion object {
        private val BY_WIRE = entries.associateBy(BusinessMembershipStatus::wire)

        fun fromWire(value: String): BusinessMembershipStatus =
            requireNotNull(BY_WIRE[value]) { "Unsupported Business membership status: $value" }
    }
}

enum class BusinessClientKind(
    val wire: String,
) {
    BROWSER("browser"),
    NATIVE("native"),
    CONFIDENTIAL("confidential"),
    ;

    companion object {
        private val BY_WIRE = entries.associateBy(BusinessClientKind::wire)

        fun fromWire(value: String): BusinessClientKind = requireNotNull(BY_WIRE[value]) { "Unsupported Business client kind: $value" }
    }
}

enum class BusinessClientAdmissionStatus(
    val wire: String,
) {
    ACTIVE("ACTIVE"),
    DISABLED("DISABLED"),
    REVOKED("REVOKED"),
    ;

    companion object {
        private val BY_WIRE = entries.associateBy(BusinessClientAdmissionStatus::wire)

        fun fromWire(value: String): BusinessClientAdmissionStatus =
            requireNotNull(BY_WIRE[value]) { "Unsupported Business client admission status: $value" }
    }
}

enum class BusinessScopeKind(
    val wire: String,
) {
    TENANT("tenant"),
    BUSINESS("business"),
    ;

    companion object {
        private val BY_WIRE = entries.associateBy(BusinessScopeKind::wire)

        fun fromWire(value: String): BusinessScopeKind = requireNotNull(BY_WIRE[value]) { "Unsupported Business scope: $value" }
    }
}

/** Explicit Business scope: requires a real tenant UUID iff [kind] is [BusinessScopeKind.TENANT]. */
data class BusinessScope(
    val kind: BusinessScopeKind,
    val tenantId: UUID? = null,
) {
    init {
        when (kind) {
            BusinessScopeKind.TENANT -> require(tenantId != null) { "Tenant scope requires a non-null tenantId" }
            BusinessScopeKind.BUSINESS -> require(tenantId == null) { "Business scope forbids a tenantId" }
        }
    }

    /** True when this scope covers [target] (Business covers Business and any tenant; tenant covers only itself). */
    fun covers(target: BusinessScope): Boolean =
        when (kind) {
            BusinessScopeKind.BUSINESS -> true
            BusinessScopeKind.TENANT -> target.kind == BusinessScopeKind.TENANT && target.tenantId == tenantId
        }

    companion object {
        val BUSINESS: BusinessScope = BusinessScope(BusinessScopeKind.BUSINESS, null)

        fun tenant(tenantId: UUID): BusinessScope = BusinessScope(BusinessScopeKind.TENANT, tenantId)
    }
}

enum class BusinessRoleNamespace(
    val wire: String,
) {
    STANDARD("standard"),
    CUSTOM("custom"),
    ;

    companion object {
        private val BY_WIRE = entries.associateBy(BusinessRoleNamespace::wire)

        fun fromWire(value: String): BusinessRoleNamespace =
            requireNotNull(BY_WIRE[value]) { "Unsupported Business role namespace: $value" }
    }
}

enum class BusinessDefinitionKind(
    val wire: String,
) {
    PERMISSION("permission"),
    STANDARD_ROLE("standard_role"),
    POLICY("policy"),
    ;

    companion object {
        private val BY_WIRE = entries.associateBy(BusinessDefinitionKind::wire)

        fun fromWire(value: String): BusinessDefinitionKind =
            requireNotNull(BY_WIRE[value]) { "Unsupported Business definition kind: $value" }
    }
}

enum class BusinessDefinitionStatus(
    val wire: String,
) {
    DRAFT("DRAFT"),
    RELEASED("RELEASED"),
    DISCARDED("DISCARDED"),
    ;

    companion object {
        private val BY_WIRE = entries.associateBy(BusinessDefinitionStatus::wire)

        fun fromWire(value: String): BusinessDefinitionStatus =
            requireNotNull(BY_WIRE[value]) { "Unsupported Business definition status: $value" }
    }
}

enum class BusinessAssignmentStatus(
    val wire: String,
) {
    ACTIVE("ACTIVE"),
    DISABLED("DISABLED"),
    REVOKED("REVOKED"),
    ;

    companion object {
        private val BY_WIRE = entries.associateBy(BusinessAssignmentStatus::wire)

        fun fromWire(value: String): BusinessAssignmentStatus =
            requireNotNull(BY_WIRE[value]) { "Unsupported Business assignment status: $value" }
    }
}

enum class BusinessCustomRoleStatus(
    val wire: String,
) {
    ACTIVE("ACTIVE"),
    DISABLED("DISABLED"),
    RETIRED("RETIRED"),
    ;

    companion object {
        private val BY_WIRE = entries.associateBy(BusinessCustomRoleStatus::wire)

        fun fromWire(value: String): BusinessCustomRoleStatus =
            requireNotNull(BY_WIRE[value]) { "Unsupported Business custom role status: $value" }
    }
}

/**
 * The stored states of a Business session. A protocol session (#1239) starts unbound or without a chosen assignment and
 * ends as [ENDED]; the older sessions only ever used [ACTIVE], [PENDING_TRANSITION], [REVOKED] and [EXPIRED].
 */
enum class BusinessSessionState(
    val wire: String,
) {
    UNBOUND("UNBOUND"),
    NO_ACCESS("NO_ACCESS"),
    CHOOSING("CHOOSING"),
    ACTIVE("ACTIVE"),
    ACTING("ACTING"),
    PENDING_TRANSITION("PENDING_TRANSITION"),
    ENDED("ENDED"),
    REVOKED("REVOKED"),
    EXPIRED("EXPIRED"),
    ;

    companion object {
        private val BY_WIRE = entries.associateBy(BusinessSessionState::wire)

        fun fromWire(value: String): BusinessSessionState = requireNotNull(BY_WIRE[value]) { "Unsupported Business session state: $value" }
    }
}

enum class BusinessTenantStatus(
    val wire: String,
) {
    ACTIVE("ACTIVE"),
    DISABLED("DISABLED"),
    ;

    companion object {
        private val BY_WIRE = entries.associateBy(BusinessTenantStatus::wire)

        fun fromWire(value: String): BusinessTenantStatus = requireNotNull(BY_WIRE[value]) { "Unsupported Business tenant status: $value" }
    }
}

/** Half-open validity interval `[validFrom, validUntil)` where null end is unbounded (§A.3.1). */
data class ValidityInterval(
    val validFrom: Instant,
    val validUntil: Instant? = null,
) {
    init {
        require(validUntil == null || validUntil.isAfter(validFrom)) {
            "ValidityInterval requires validUntil > validFrom"
        }
    }

    /** True iff [at] lies in `[validFrom, validUntil)`. */
    fun isActiveAt(at: Instant): Boolean = !at.isBefore(validFrom) && (validUntil == null || at.isBefore(validUntil))

    /** True iff this half-open interval overlaps [other]; adjacent ranges do NOT overlap. */
    fun overlaps(other: ValidityInterval): Boolean {
        val endsAfterOtherStarts = validUntil == null || validUntil.isAfter(other.validFrom)
        val otherEndsAfterStarts = other.validUntil == null || other.validUntil.isAfter(validFrom)
        return endsAfterOtherStarts && otherEndsAfterStarts
    }

    /** True iff this interval is contained within a grantor's [grantorValidUntil] bound. */
    fun withinBound(grantorValidUntil: Instant?): Boolean =
        when {
            grantorValidUntil == null -> true
            validUntil == null -> false
            else -> !validUntil.isAfter(grantorValidUntil)
        }
}

/** Pair of role cache generation counters for R10 (#1295). */
data class RoleGenerationPair(
    val roleNamespace: BusinessRoleNamespace,
    val roleId: UUID,
    val perRoleGeneration: Long,
    val evictionGeneration: Long,
) {
    init {
        require(perRoleGeneration >= 1L && evictionGeneration >= 1L) { "Generations must be positive" }
    }
}

/** Exact endpoint pin referencing one immutable permission version. */
data class PermissionVersionPin(
    val permissionId: UUID,
    val permissionVersion: Int,
) {
    init {
        require(permissionVersion >= 1) { "permissionVersion must be positive" }
    }
}

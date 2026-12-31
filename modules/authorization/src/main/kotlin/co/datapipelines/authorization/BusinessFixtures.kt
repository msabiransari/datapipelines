package co.datapipelines.authorization

import java.time.Instant
import java.util.UUID

/**
 * Deterministic in-memory fixtures for Business metadata ports (#1292 §A.2).
 *
 * Used by unit tests and downstream lanes before live storage is wired; never registered in production.
 */
class InMemoryBusinessDirectory(
    principals: Collection<BusinessPrincipalRecord> = emptyList(),
    links: Collection<BusinessIdentityLinkRecord> = emptyList(),
    serviceMappings: Collection<BusinessServiceMappingRecord> = emptyList(),
) : BusinessDirectory {
    private val principalsById = principals.associateBy { it.id }
    private val linksByIssuerSubject = links.associateBy { it.issuer to it.subject }
    private val mappingsByClient = serviceMappings.associateBy { it.clientId }

    override fun lookup(
        issuer: String,
        subject: String,
    ): BusinessDirectoryLookupResult {
        val link = linksByIssuerSubject[issuer to subject] ?: return BusinessDirectoryLookupResult.NotFound
        val principal = principalsById[link.principalId] ?: return BusinessDirectoryLookupResult.NotFound
        return BusinessDirectoryLookupResult.Found(principal, link)
    }

    override fun findPrincipal(principalId: UUID): BusinessPrincipalRecord? = principalsById[principalId]

    override fun findServiceByClient(clientId: UUID): BusinessServiceMappingRecord? = mappingsByClient[clientId]
}

/** Deterministic fixture for [BusinessGrantStore] with explicit seed data and clock. */
class InMemoryBusinessGrantStore(
    private val resolutions: Map<BusinessGrantResolveRequest, BusinessGrantResolution>,
    private val tenantAssignments: Map<Pair<UUID, UUID>, TenantAssignmentResult> = emptyMap(),
) : BusinessGrantStore,
    BusinessTenantAssignmentReader {
    override fun resolve(request: BusinessGrantResolveRequest): BusinessGrantResolution =
        resolutions[request] ?: BusinessGrantResolution.Rejected(BusinessError.DENIED, "assignment_inactive")

    override fun current(
        principalId: UUID,
        tenantId: UUID,
    ): TenantAssignmentResult =
        tenantAssignments[principalId to tenantId] ?: TenantAssignmentResult.Rejected(BusinessError.DENIED, "assignment_inactive")
}

/** Deterministic fixture for [BusinessDefinitions] returning seeded immutable versions and reverse refs. */
class InMemoryBusinessDefinitions(
    private val authorizationRevision: Long = 1L,
    private val restoreEpoch: Long = 1L,
    initialVersions: List<StagedDefinitionVersion> = emptyList(),
    private val activeSelections: Map<Pair<BusinessDefinitionKind, UUID>, Int> = emptyMap(),
) : BusinessDefinitions {
    private val stored = initialVersions.toMutableList()

    override fun stage(request: StageDefinitionRequest): BusinessDefinitionOutcome<StagedDefinitionVersion> {
        val existing = stored.firstOrNull { it.kind == request.kind && it.definitionId == request.definitionId }
        val duplicate =
            stored.firstOrNull {
                it.kind == request.kind && it.definitionId == request.definitionId && it.version == request.version
            }
        return when {
            existing != null && existing.ownerWorkspaceId != request.ownerWorkspaceId -> conflict("owner_workspace_mismatch")
            existing != null && existing.code != request.code -> conflict("definition_code_immutable")
            duplicate == null -> add(request)
            duplicate.contentDigest != request.contentDigest -> conflict("version_digest_conflict")
            else -> releaseIfDraft(duplicate, request)
        }
    }

    private fun conflict(reason: String) = BusinessDefinitionOutcome.Rejected(BusinessError.CONFLICT, reason)

    private fun releaseIfDraft(
        duplicate: StagedDefinitionVersion,
        request: StageDefinitionRequest,
    ): BusinessDefinitionOutcome<StagedDefinitionVersion> {
        if (duplicate.status != BusinessDefinitionStatus.DRAFT || request.status != BusinessDefinitionStatus.RELEASED) {
            return BusinessDefinitionOutcome.Success(duplicate)
        }
        val released = duplicate.copy(status = BusinessDefinitionStatus.RELEASED)
        stored[stored.indexOf(duplicate)] = released
        return BusinessDefinitionOutcome.Success(released)
    }

    private fun add(request: StageDefinitionRequest): BusinessDefinitionOutcome<StagedDefinitionVersion> {
        val version =
            StagedDefinitionVersion(
                kind = request.kind,
                definitionId = request.definitionId,
                code = request.code,
                ownerWorkspaceId = request.ownerWorkspaceId,
                version = request.version,
                status = request.status,
                contentJson = request.contentJson,
                contentDigest = request.contentDigest,
                delegable = request.delegable,
                privileged = request.privileged,
                permissionPins = request.permissionPins,
                retired = false,
            )
        stored += version
        return BusinessDefinitionOutcome.Success(version)
    }

    override fun snapshot(authorizationRevision: Long?): BusinessDefinitionOutcome<BusinessDefinitionSnapshot> {
        if (authorizationRevision != null && authorizationRevision != this.authorizationRevision) {
            return BusinessDefinitionOutcome.Rejected(BusinessError.CONFLICT, "authorization_revision_mismatch")
        }
        val permIds = stored.filter { it.kind == BusinessDefinitionKind.PERMISSION }.map { it.definitionId }.distinct()
        val reverse = permIds.associateWith { computeReverse(it, null) }
        return BusinessDefinitionOutcome.Success(
            BusinessDefinitionSnapshot(
                authorizationRevision = this.authorizationRevision,
                restoreEpoch = restoreEpoch,
                activeSelections = activeSelections,
                versions = stored.toList(),
                reverseReferencesByPermission = reverse,
            ),
        )
    }

    override fun reverseReferences(
        permissionId: UUID,
        permissionVersion: Int?,
    ): BusinessDefinitionOutcome<PermissionReverseReferences> =
        BusinessDefinitionOutcome.Success(computeReverse(permissionId, permissionVersion))

    private fun computeReverse(
        permissionId: UUID,
        permissionVersion: Int?,
    ): PermissionReverseReferences {
        val roles =
            stored
                .filter { it.kind == BusinessDefinitionKind.STANDARD_ROLE && matchesPin(it, permissionId, permissionVersion) }
                .map { it.definitionId to it.version }
                .toSet()
        val policies =
            stored
                .filter { it.kind == BusinessDefinitionKind.POLICY && matchesPin(it, permissionId, permissionVersion) }
                .map { it.definitionId to it.version }
                .toSet()
        return PermissionReverseReferences(permissionId, permissionVersion, roles, policies, emptySet())
    }

    private fun matchesPin(
        version: StagedDefinitionVersion,
        permissionId: UUID,
        permissionVersion: Int?,
    ): Boolean =
        version.permissionPins.any { pin ->
            pin.permissionId == permissionId && (permissionVersion == null || pin.permissionVersion == permissionVersion)
        }
}

/** Deterministic helper building a seeded [BusinessAdminReceipt] for unit fixtures. */
object BusinessFixtureFactory {
    fun sampleReceipt(
        commandKind: String,
        revision: Long,
        correlationId: UUID = UUID.randomUUID(),
        replayed: Boolean = false,
        transitionId: UUID? = null,
    ): BusinessAdminReceipt =
        BusinessAdminReceipt(
            receiptId = UUID.randomUUID(),
            commandKind = commandKind,
            resultRef = "fixture:$commandKind:$revision",
            resultingRevision = revision,
            correlationId = correlationId,
            replayed = replayed,
            transitionId = transitionId,
        )

    fun unboundedInterval(from: Instant = Instant.EPOCH): ValidityInterval = ValidityInterval(from, null)
}

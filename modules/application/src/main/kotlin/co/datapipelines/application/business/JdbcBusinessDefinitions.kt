package co.datapipelines.application.business

import co.datapipelines.auth.business.BusinessDefinitionHeadRow
import co.datapipelines.auth.business.BusinessDefinitionVersionRow
import co.datapipelines.auth.business.BusinessInstallationRow
import co.datapipelines.auth.business.BusinessSeedConstants
import co.datapipelines.authorization.BusinessDefinitionKind
import co.datapipelines.authorization.BusinessDefinitionOutcome
import co.datapipelines.authorization.BusinessDefinitionSnapshot
import co.datapipelines.authorization.BusinessDefinitionStatus
import co.datapipelines.authorization.BusinessDefinitions
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.PermissionReverseReferences
import co.datapipelines.authorization.StageDefinitionRequest
import co.datapipelines.authorization.StagedDefinitionVersion
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.transaction.TransactionException
import java.util.UUID

/**
 * Primary-DB adapter implementing [BusinessDefinitions] (#1292). A definition keeps its first code and owner, a released
 * version never changes, and every refusal is a typed answer: no database exception leaves this port.
 */
internal class JdbcBusinessDefinitions(
    private val repos: BusinessRepositories,
    private val transactions: BusinessTransactions,
) : BusinessDefinitions {
    private val definitionRepo = repos.definitions

    override fun stage(request: StageDefinitionRequest): BusinessDefinitionOutcome<StagedDefinitionVersion> =
        answered {
            transactions.run { status ->
                val installation = repos.installation.lockInstallationForUpdate()
                repos.customRoles.lockRolesForUpdate(lockedRole(request))
                val refusal = refusalOf(request, installation)
                if (refusal == null) {
                    BusinessDefinitionOutcome.Success(store(request).toStagedVersion())
                } else {
                    status.setRollbackOnly()
                    BusinessDefinitionOutcome.Rejected(refusal.error, refusal.reason)
                }
            }
        }

    override fun snapshot(authorizationRevision: Long?): BusinessDefinitionOutcome<BusinessDefinitionSnapshot> =
        answered {
            transactions.readConsistently {
                val installation = repos.installation.findInstallation()
                when {
                    installation == null -> {
                        BusinessDefinitionOutcome.Rejected(BusinessError.IMPAIRED, "business_not_installed")
                    }

                    authorizationRevision != null && authorizationRevision != installation.authorizationRevision -> {
                        BusinessDefinitionOutcome.Rejected(BusinessError.CONFLICT, BusinessAdminCore.REVISION_MISMATCH)
                    }

                    else -> {
                        BusinessDefinitionOutcome.Success(readSnapshot(installation))
                    }
                }
            }
        }

    override fun reverseReferences(
        permissionId: UUID,
        permissionVersion: Int?,
    ): BusinessDefinitionOutcome<PermissionReverseReferences> =
        answered { BusinessDefinitionOutcome.Success(referencesOf(permissionId, permissionVersion)) }

    private fun lockedRole(request: StageDefinitionRequest): List<Pair<String, UUID>> =
        if (request.kind == BusinessDefinitionKind.STANDARD_ROLE) listOf("standard" to request.definitionId) else emptyList()

    private fun refusalOf(
        request: StageDefinitionRequest,
        installation: BusinessInstallationRow,
    ): OpResult.Fail? {
        val existing = definitionRepo.findDefinitionVersion(request.kind.wire, request.definitionId, request.version)
        return disabledRefusal(installation)
            ?: BusinessContentDigest.refusal(request.contentJson, request.contentDigest)
            ?: builtInRefusal(request)
            ?: headRefusal(request, definitionRepo.findDefinitionHead(request.kind.wire, request.definitionId), existing != null)
            ?: existing?.let { versionRefusal(request, it) }
            ?: pinRefusal(request)
    }

    private fun disabledRefusal(installation: BusinessInstallationRow): OpResult.Fail? =
        if (installation.serviceState == "ENABLED") null else OpResult.Fail(BusinessError.IMPAIRED, BusinessAdminCore.BUSINESS_DISABLED)

    private fun builtInRefusal(request: StageDefinitionRequest): OpResult.Fail? =
        if (BusinessAdminPolicy.isBuiltIn(request.kind, request.definitionId) &&
            request.version != BusinessSeedConstants.BUILT_IN_VERSION
        ) {
            conflict(BusinessAdminPolicy.BUILT_IN_IMMUTABLE)
        } else {
            null
        }

    /** A definition is fixed by its first version; a new one needs a code nobody else uses, in any kind. */
    private fun headRefusal(
        request: StageDefinitionRequest,
        head: BusinessDefinitionHeadRow?,
        versionExists: Boolean,
    ): OpResult.Fail? =
        when {
            head == null -> {
                if (definitionRepo.findCodeOwners(request.code).isEmpty()) null else conflict("definition_code_taken")
            }

            head.ownerWorkspaceId != request.ownerWorkspaceId -> {
                conflict("owner_workspace_mismatch")
            }

            head.code != request.code -> {
                conflict("definition_code_immutable")
            }

            head.retired && !versionExists -> {
                conflict("definition_retired")
            }

            else -> {
                null
            }
        }

    /** Staging the same content again is answered with the stored version; anything else is another version. */
    private fun versionRefusal(
        request: StageDefinitionRequest,
        existing: BusinessDefinitionVersionRow,
    ): OpResult.Fail? {
        val same =
            existing.contentDigest == request.contentDigest &&
                existing.permissionPins == pinsOf(request) &&
                existing.delegable == request.delegable &&
                existing.privileged == request.privileged
        return when {
            !same -> conflict("version_digest_conflict")
            existing.retired && isRelease(request, existing) -> conflict("definition_retired")
            else -> null
        }
    }

    private fun pinRefusal(request: StageDefinitionRequest): OpResult.Fail? {
        val pins = pinsOf(request)
        val resolved = definitionRepo.loadPermissionPinDetails(pins)
        return if (resolved.size != pins.size || resolved.any { it.retired }) conflict("permission_pin_unresolved") else null
    }

    private fun store(request: StageDefinitionRequest): BusinessDefinitionVersionRow {
        val existing = definitionRepo.findDefinitionVersion(request.kind.wire, request.definitionId, request.version)
        return when {
            existing == null -> {
                insert(request)
            }

            isRelease(request, existing) -> {
                definitionRepo.releaseDraft(request.kind.wire, request.definitionId, request.version)
                requireNotNull(definitionRepo.findDefinitionVersion(request.kind.wire, request.definitionId, request.version))
            }

            else -> {
                existing
            }
        }
    }

    private fun isRelease(
        request: StageDefinitionRequest,
        existing: BusinessDefinitionVersionRow,
    ): Boolean = request.status == BusinessDefinitionStatus.RELEASED && existing.status == BusinessDefinitionStatus.DRAFT.wire

    private fun insert(request: StageDefinitionRequest): BusinessDefinitionVersionRow =
        when (request.kind) {
            BusinessDefinitionKind.PERMISSION -> {
                definitionRepo.insertPermissionVersion(
                    request.definitionId,
                    request.code,
                    request.ownerWorkspaceId,
                    request.version,
                    request.status.wire,
                    request.contentJson,
                    request.contentDigest,
                    request.delegable,
                    request.privileged,
                )
            }

            BusinessDefinitionKind.STANDARD_ROLE -> {
                definitionRepo.insertStandardRoleVersion(
                    request.definitionId,
                    request.code,
                    request.ownerWorkspaceId,
                    request.version,
                    request.status.wire,
                    request.contentJson,
                    request.contentDigest,
                    pinsOf(request),
                )
            }

            BusinessDefinitionKind.POLICY -> {
                definitionRepo.insertPolicyVersion(
                    request.definitionId,
                    request.code,
                    request.ownerWorkspaceId,
                    request.version,
                    request.status.wire,
                    request.contentJson,
                    request.contentDigest,
                    pinsOf(request),
                )
            }
        }

    private fun pinsOf(request: StageDefinitionRequest): Set<Pair<UUID, Int>> =
        request.permissionPins.map { it.permissionId to it.permissionVersion }.toSet()

    private fun readSnapshot(installation: BusinessInstallationRow): BusinessDefinitionSnapshot {
        val versions = definitionRepo.listAllDefinitionVersions().map { it.toStagedVersion() }
        return BusinessDefinitionSnapshot(
            authorizationRevision = installation.authorizationRevision,
            restoreEpoch = installation.restoreEpoch,
            activeSelections =
                definitionRepo.listActiveManifest().associate {
                    (BusinessDefinitionKind.fromWire(it.kind) to it.definitionId) to it.selectedVersion
                },
            versions = versions,
            reverseReferencesByPermission =
                versions
                    .filter { it.kind == BusinessDefinitionKind.PERMISSION }
                    .map { it.definitionId }
                    .distinct()
                    .associateWith { referencesOf(it, null) },
        )
    }

    private fun referencesOf(
        permissionId: UUID,
        permissionVersion: Int?,
    ): PermissionReverseReferences {
        val refs = definitionRepo.findReverseReferences(permissionId, permissionVersion)
        return PermissionReverseReferences(
            permissionId = refs.permissionId,
            permissionVersion = refs.permissionVersion,
            standardRoles = refs.standardRoles,
            policies = refs.policies,
            customRoles = refs.customRoles,
        )
    }

    private fun <T> answered(block: () -> BusinessDefinitionOutcome<T>): BusinessDefinitionOutcome<T> =
        try {
            block()
        } catch (ex: DataIntegrityViolationException) {
            failed(BusinessError.CONFLICT, "constraint_conflict", ex)
        } catch (ex: DataAccessException) {
            failed(BusinessError.IMPAIRED, "metadata_unavailable", ex)
        } catch (ex: TransactionException) {
            failed(BusinessError.IMPAIRED, "metadata_unavailable", ex)
        }

    private fun failed(
        error: BusinessError,
        reason: String,
        cause: RuntimeException,
    ): BusinessDefinitionOutcome.Rejected {
        log.warn("Business definitions not available: reason={} failure={}", reason, cause.javaClass.simpleName)
        return BusinessDefinitionOutcome.Rejected(error, reason)
    }

    private fun conflict(reason: String) = OpResult.Fail(BusinessError.CONFLICT, reason)

    private companion object {
        val log = LoggerFactory.getLogger(JdbcBusinessDefinitions::class.java)
    }
}

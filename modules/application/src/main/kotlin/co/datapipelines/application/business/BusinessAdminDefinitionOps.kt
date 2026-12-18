package co.datapipelines.application.business

import co.datapipelines.auth.business.BusinessCustomRoleRow
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessCustomRoleStatus
import co.datapipelines.authorization.BusinessDefinitionKind
import co.datapipelines.authorization.BusinessDefinitionStatus
import co.datapipelines.authorization.BusinessError
import java.util.UUID

/**
 * Custom roles, the active manifest, retirement and cache eviction (#1292). A role's `per_role_generation` moves only
 * when its active permission mapping changes; eviction moves only its `eviction_generation`.
 */
internal class BusinessAdminDefinitionOps(
    private val repos: BusinessRepositories,
    private val rolePins: BusinessRolePins,
) {
    private val definitionRepo = repos.definitions
    private val customRoleRepo = repos.customRoles

    fun handle(facts: CommandFacts): OpResult? =
        when (val command = facts.attempt.command) {
            is BusinessAdminCommand.CreateCustomRole -> createCustomRole(command)
            is BusinessAdminCommand.StageCustomRoleVersion -> stageCustomRoleVersion(command)
            is BusinessAdminCommand.ActivateCustomRoleVersion -> activateCustomRoleVersion(command)
            is BusinessAdminCommand.SetCustomRoleStatus -> setCustomRoleStatus(command)
            is BusinessAdminCommand.ActivateManifest -> activateManifest(command, facts)
            is BusinessAdminCommand.EvictRoleCache -> evictRoleCache(command)
            is BusinessAdminCommand.RetireDefinition -> retireDefinition(command)
            else -> null
        }

    private fun createCustomRole(cmd: BusinessAdminCommand.CreateCustomRole): OpResult {
        val code = cmd.code.trim()
        val codeError = BusinessAdminPolicy.validateCustomRoleCode(cmd.code)
        return when {
            codeError != null -> OpResult.Fail(BusinessError.INVALID_INPUT, codeError)
            definitionRepo.findCodeOwners(code).isNotEmpty() -> conflict("role_code_already_reserved")
            else -> OpResult.Ok("custom_role:${cmd.customRoleId}") { customRoleRepo.createCustomRole(cmd.customRoleId, code) }
        }
    }

    private fun stageCustomRoleVersion(cmd: BusinessAdminCommand.StageCustomRoleVersion): OpResult {
        val role = customRoleRepo.findCustomRole(cmd.customRoleId) ?: return unknownRole()
        val pins = cmd.permissionPins.map { it.permissionId to it.permissionVersion }.toSet()
        val failure =
            BusinessContentDigest.refusal(cmd.contentJson, cmd.contentDigest)
                ?: retiredRefusal(role)
                ?: BusinessAdminPolicy.customRolePinRefusal(pins.size, rolePins.details(pins))
        return failure ?: stageChange(cmd, pins)
    }

    private fun stageChange(
        cmd: BusinessAdminCommand.StageCustomRoleVersion,
        pins: Set<Pair<UUID, Int>>,
    ): OpResult {
        val existing = customRoleRepo.findCustomRoleVersion(cmd.customRoleId, cmd.version)
        val resultRef = "custom_role:${cmd.customRoleId}:v${cmd.version}"
        return when {
            existing == null -> {
                OpResult.Ok(resultRef) {
                    customRoleRepo.insertCustomRoleVersion(
                        cmd.customRoleId,
                        cmd.version,
                        cmd.status.wire,
                        cmd.contentJson,
                        cmd.contentDigest,
                        pins,
                    )
                }
            }

            existing.contentDigest != cmd.contentDigest || existing.permissionPins != pins -> {
                conflict("version_digest_conflict")
            }

            else -> {
                OpResult.Ok(resultRef) {
                    if (cmd.status == BusinessDefinitionStatus.RELEASED) {
                        customRoleRepo.releaseCustomRoleVersion(cmd.customRoleId, cmd.version)
                    }
                }
            }
        }
    }

    private fun activateCustomRoleVersion(cmd: BusinessAdminCommand.ActivateCustomRoleVersion): OpResult {
        val role = customRoleRepo.findCustomRole(cmd.customRoleId) ?: return unknownRole()
        val version = customRoleRepo.findCustomRoleVersion(cmd.customRoleId, cmd.version)
        val failure =
            when {
                role.status != "ACTIVE" -> conflict("custom_role_not_active")
                version == null -> OpResult.Fail(BusinessError.CONCEALED, "custom_role_version_not_found")
                version.status != "RELEASED" -> conflict("custom_role_version_not_released")
                else -> pinRefusal(version.permissionPins) ?: missingGeneration(setOf(CUSTOM to role.id))
            }
        return failure ?: OpResult.Ok("custom_role:${role.id}:active=${cmd.version}") {
            customRoleRepo.activateCustomRoleVersion(role.id, cmd.version)
            if (role.activeVersion != cmd.version) customRoleRepo.bumpPerRoleGeneration(CUSTOM, role.id)
        }
    }

    private fun setCustomRoleStatus(cmd: BusinessAdminCommand.SetCustomRoleStatus): OpResult {
        val role = customRoleRepo.findCustomRole(cmd.customRoleId) ?: return unknownRole()
        val activating = cmd.status == BusinessCustomRoleStatus.ACTIVE
        val activePins =
            role.activeVersion
                ?.takeIf { activating }
                ?.let { customRoleRepo.findCustomRoleVersion(role.id, it)?.permissionPins }
        val failure =
            retiredRefusal(role)
                ?: activePins?.let(::pinRefusal)
                ?: missingGeneration(setOf(CUSTOM to role.id))
        return failure ?: OpResult.Ok("custom_role:${role.id}:${cmd.status.wire}") {
            customRoleRepo.updateCustomRoleStatus(role.id, cmd.status.wire)
            if (role.status != cmd.status.wire) customRoleRepo.bumpPerRoleGeneration(CUSTOM, role.id)
            if (!activating) repos.identity.endSessionsOfRole(CUSTOM, role.id)
        }
    }

    private fun activateManifest(
        cmd: BusinessAdminCommand.ActivateManifest,
        facts: CommandFacts,
    ): OpResult {
        val changes =
            cmd.selections.filter { (key, version) -> definitionRepo.findSelectedVersion(key.first.wire, key.second) != version }
        val failure = cmd.selections.firstNotNullOfOrNull { (key, version) -> selectionRefusal(key.first, key.second, version) }
        if (failure != null) return failure
        val nextRevision = facts.installation.authorizationRevision + 1
        return OpResult.Ok("manifest:rev=$nextRevision:changed=${changes.size}") {
            changes.forEach { (key, version) ->
                definitionRepo.upsertActiveManifestEntry(key.first.wire, key.second, version, nextRevision)
            }
            // Read after every selection is written, so a role and its permission changed together count once.
            bump(changes.keys.flatMap { (kind, id) -> mappedRoles(kind, id) }.toSet())
        }
    }

    private fun selectionRefusal(
        kind: BusinessDefinitionKind,
        definitionId: UUID,
        version: Int,
    ): OpResult.Fail? {
        val staged = definitionRepo.findDefinitionVersion(kind.wire, definitionId, version)
        return when {
            staged == null -> OpResult.Fail(BusinessError.CONCEALED, "definition_version_not_found")
            staged.status != "RELEASED" || staged.retired -> conflict("definition_not_releasable")
            else -> missingGeneration(mappedRoles(kind, definitionId))
        }
    }

    /** The roles whose active mapping a change of this definition alters. */
    private fun mappedRoles(
        kind: BusinessDefinitionKind,
        definitionId: UUID,
    ): Set<Pair<String, UUID>> =
        when (kind) {
            BusinessDefinitionKind.STANDARD_ROLE -> setOf(STANDARD to definitionId)
            BusinessDefinitionKind.PERMISSION -> definitionRepo.findRolesActivelyPinning(definitionId)
            BusinessDefinitionKind.POLICY -> emptySet()
        }

    private fun evictRoleCache(cmd: BusinessAdminCommand.EvictRoleCache): OpResult {
        val role = cmd.roleNamespace.wire to cmd.roleId
        return when {
            customRoleRepo.lockRolesForUpdate(listOf(role)).isEmpty() -> {
                OpResult.Fail(BusinessError.CONCEALED, "role_not_found")
            }

            else -> {
                missingGeneration(setOf(role)) ?: OpResult.Ok("role_cache_evicted:${role.first}:${role.second}") {
                    customRoleRepo.bumpEvictionGeneration(role.first, role.second)
                }
            }
        }
    }

    private fun retireDefinition(cmd: BusinessAdminCommand.RetireDefinition): OpResult {
        val head = definitionRepo.findDefinitionHead(cmd.kind.wire, cmd.definitionId)
        val roles = if (head == null) emptySet() else mappedRoles(cmd.kind, cmd.definitionId)
        val failure =
            when {
                head == null -> OpResult.Fail(BusinessError.CONCEALED, "definition_not_found")
                head.retired -> conflict("definition_retired")
                else -> missingGeneration(roles)
            }
        return failure ?: OpResult.Ok("definition_retired:${cmd.kind.wire}:${cmd.definitionId}") {
            definitionRepo.retireDefinition(cmd.kind.wire, cmd.definitionId, cmd.reason.trim())
            bump(roles)
        }
    }

    private fun bump(roles: Set<Pair<String, UUID>>) {
        roles.sortedBy { "${it.first}:${it.second}" }.forEach { (namespace, roleId) ->
            customRoleRepo.bumpPerRoleGeneration(namespace, roleId)
        }
    }

    /** A role without its generation row cannot say that its mapping changed, so nothing about it is changed. */
    private fun missingGeneration(roles: Set<Pair<String, UUID>>): OpResult.Fail? =
        if (roles.all { (namespace, roleId) -> customRoleRepo.findRoleGeneration(namespace, roleId) != null }) {
            null
        } else {
            OpResult.Fail(BusinessError.IMPAIRED, GENERATION_MISSING)
        }

    private fun pinRefusal(pins: Set<Pair<UUID, Int>>): OpResult.Fail? =
        BusinessAdminPolicy.customRolePinRefusal(pins.size, rolePins.details(pins))

    private fun retiredRefusal(role: BusinessCustomRoleRow): OpResult.Fail? =
        if (role.status == "RETIRED") conflict("custom_role_retired") else null

    private fun unknownRole() = OpResult.Fail(BusinessError.CONCEALED, "custom_role_not_found")

    private fun conflict(reason: String) = OpResult.Fail(BusinessError.CONFLICT, reason)

    companion object {
        const val GENERATION_MISSING = "role_generation_missing"
        private const val CUSTOM = "custom"
        private const val STANDARD = "standard"
    }
}

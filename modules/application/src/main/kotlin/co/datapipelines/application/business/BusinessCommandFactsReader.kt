package co.datapipelines.application.business

import co.datapipelines.auth.business.BusinessApprovalRow
import co.datapipelines.auth.business.BusinessAssignmentRow
import co.datapipelines.auth.business.BusinessIdentityLinkIntentRow
import co.datapipelines.auth.business.BusinessIdentityLinkRow
import co.datapipelines.auth.business.BusinessInstallationRow
import co.datapipelines.auth.business.BusinessPrincipalRow
import co.datapipelines.authorization.BusinessAdminCommand
import java.util.UUID

/**
 * Reads the rows a command depends on, and locks them in the one order every Business transaction uses: the
 * installation row (already held by the caller), the directory keys of the command (#1337 r3 D4, also taken by the
 * caller), principals by id, role codes, then assignments, links, raw link intents and approvals. A restore's
 * assignments and links come in the same phase, each kind by id (#1337 r4 E9), so its write takes no new lock.
 *
 * A principal that only a row names is read from the row first, locked, and compared once the row itself is locked.
 */
internal class BusinessCommandFactsReader(
    private val repos: BusinessRepositories,
) {
    /** The rows as they are, unlocked: enough to say who asks and about what, never to decide a change. */
    fun read(
        attempt: CommandAttempt,
        installation: BusinessInstallationRow,
    ): CommandFacts {
        val rows = readRows(attempt)
        val principals = withOwners(principalIds(attempt, rows)).mapNotNull(repos.identity::findPrincipal)
        return facts(attempt, installation, principals.associateBy { it.id }, rows)
    }

    /** The same rows, locked; null when a row named another principal once it was locked than when it was read. */
    fun lock(
        attempt: CommandAttempt,
        installation: BusinessInstallationRow,
    ): CommandFacts? {
        val seen = readRows(attempt)
        val principals = repos.identity.lockPrincipalsForUpdate(withOwners(principalIds(attempt, seen)))
        repos.customRoles.lockRolesForUpdate(rolesOf(attempt.command))
        val locked =
            CommandRows(
                assignment = seen.assignment?.let { repos.grants.findAssignmentForUpdate(it.id) },
                link = seen.link?.let { repos.identity.findIdentityLinkForUpdate(it.id) },
                approval = seen.approval?.let { repos.installation.findApprovalForUpdate(it.id) },
                intent = seen.intent?.let { repos.identity.findIdentityLinkIntentForUpdate(it.id) },
                restored =
                    RestoredRows(
                        assignments = seen.restored.assignments.mapNotNull { repos.grants.findAssignmentForUpdate(it.id) },
                        links = seen.restored.links.mapNotNull { repos.identity.findIdentityLinkForUpdate(it.id) },
                    ),
            )
        if (locked.principals() != seen.principals()) return null
        return facts(attempt, installation, principals.associateBy { it.id }, locked)
    }

    private fun facts(
        attempt: CommandAttempt,
        installation: BusinessInstallationRow,
        principals: Map<UUID, BusinessPrincipalRow>,
        rows: CommandRows,
    ): CommandFacts =
        CommandFacts(
            attempt = attempt,
            installation = installation,
            now = repos.installation.currentDbTime(),
            principals = principals,
            assignment = rows.assignment,
            link = rows.link,
            approval = rows.approval,
            intent = rows.intent,
            restored = rows.restored,
        )

    private fun readRows(attempt: CommandAttempt): CommandRows =
        CommandRows(
            assignment = assignmentId(attempt.command)?.let(repos.grants::findAssignment),
            link = linkId(attempt.command)?.let(repos.identity::findIdentityLink),
            approval = attempt.proof.approvalId?.let(repos.installation::findApproval),
            intent = revokedLinkId(attempt.command)?.let(repos.identity::findIdentityLinkIntent),
            restored = (attempt.command as? BusinessAdminCommand.RestoreQuarantine)?.let(::restoredRows) ?: RestoredRows(),
        )

    private fun restoredRows(command: BusinessAdminCommand.RestoreQuarantine) =
        RestoredRows(
            assignments = command.revokedAssignmentIds.sortedBy(UUID::toString).mapNotNull(repos.grants::findAssignment),
            links = command.revokedLinkIds.sortedBy(UUID::toString).mapNotNull(repos.identity::findIdentityLink),
        )

    private fun principalIds(
        attempt: CommandAttempt,
        rows: CommandRows,
    ): Set<UUID> = attempt.editors + namedPrincipals(attempt.command) + rows.principals()

    private fun withOwners(ids: Set<UUID>): Set<UUID> = ids + repos.identity.findOwnerIds(ids)

    private fun assignmentId(command: BusinessAdminCommand): UUID? =
        when (command) {
            is BusinessAdminCommand.RevokeAssignment -> command.assignmentId
            is BusinessAdminCommand.DisableAssignment -> command.assignmentId
            else -> null
        }

    private fun linkId(command: BusinessAdminCommand): UUID? =
        when (command) {
            is BusinessAdminCommand.ActivateIdentityLink -> command.linkId
            is BusinessAdminCommand.RevokeIdentityLink -> command.linkId
            else -> null
        }

    /** A revocation names a link lineage: the bound link, or the raw target intent of the same id (#1337 r3 D3). */
    private fun revokedLinkId(command: BusinessAdminCommand): UUID? = (command as? BusinessAdminCommand.RevokeIdentityLink)?.linkId

    private fun namedPrincipals(command: BusinessAdminCommand): Set<UUID> =
        when (command) {
            is BusinessAdminCommand.CreatePrincipal -> setOfNotNull(command.ownerPrincipalId)
            is BusinessAdminCommand.SetPrincipalStatus -> setOf(command.principalId)
            is BusinessAdminCommand.CreatePendingIdentityLink -> setOf(command.principalId)
            is BusinessAdminCommand.UpsertMembership -> setOf(command.principalId)
            is BusinessAdminCommand.UpsertClientAdmission -> setOf(command.principalId)
            is BusinessAdminCommand.BindServiceClient -> setOf(command.servicePrincipalId)
            is BusinessAdminCommand.GrantAssignment -> setOf(command.principalId)
            is BusinessAdminCommand.RecordApproval -> setOf(command.initiatorPrincipalId)
            is BusinessAdminCommand.CreateSession -> setOfNotNull(command.subjectPrincipalId, command.actorPrincipalId)
            else -> emptySet()
        }

    private fun rolesOf(command: BusinessAdminCommand): Set<Pair<String, UUID>> =
        when (command) {
            is BusinessAdminCommand.StageCustomRoleVersion -> {
                setOf(CUSTOM to command.customRoleId)
            }

            is BusinessAdminCommand.ActivateCustomRoleVersion -> {
                setOf(CUSTOM to command.customRoleId)
            }

            is BusinessAdminCommand.SetCustomRoleStatus -> {
                setOf(CUSTOM to command.customRoleId)
            }

            is BusinessAdminCommand.GrantAssignment -> {
                setOf(command.roleNamespace.wire to command.roleId)
            }

            is BusinessAdminCommand.EvictRoleCache -> {
                setOf(command.roleNamespace.wire to command.roleId)
            }

            is BusinessAdminCommand.ActivateManifest -> {
                command.selections.keys
                    .flatMap { rolesOf(it.first.wire, it.second) }
                    .toSet()
            }

            is BusinessAdminCommand.RetireDefinition -> {
                rolesOf(command.kind.wire, command.definitionId)
            }

            else -> {
                emptySet()
            }
        }

    private fun rolesOf(
        kind: String,
        definitionId: UUID,
    ): Set<Pair<String, UUID>> =
        when (kind) {
            "standard_role" -> setOf("standard" to definitionId)
            "permission" -> repos.definitions.findRolesActivelyPinning(definitionId)
            else -> emptySet()
        }

    /** The rows of a command that name a principal of their own. */
    private data class CommandRows(
        val assignment: BusinessAssignmentRow?,
        val link: BusinessIdentityLinkRow?,
        val approval: BusinessApprovalRow?,
        val intent: BusinessIdentityLinkIntentRow?,
        val restored: RestoredRows,
    ) {
        fun principals(): Set<UUID> =
            setOfNotNull(
                assignment?.principalId,
                link?.principalId,
                approval?.initiatorPrincipalId,
                approval?.approverPrincipalId,
                intent?.principalId,
            ) + restored.principals()
    }

    private companion object {
        const val CUSTOM = "custom"
    }
}

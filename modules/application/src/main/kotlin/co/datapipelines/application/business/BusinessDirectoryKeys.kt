package co.datapipelines.application.business

import co.datapipelines.auth.DirectoryKeyLock
import co.datapipelines.auth.DirectoryKeySet
import co.datapipelines.auth.LoginSide
import co.datapipelines.auth.SharedLoginDirectoryPort
import co.datapipelines.auth.business.BusinessIdentityLinkRow
import co.datapipelines.auth.business.BusinessPrincipalRow
import co.datapipelines.authorization.BusinessAdminCommand
import java.util.UUID

/**
 * The directory half of the one lock order (#1337 r3 D4): an administration command that changes login keys names them
 * from unlocked reads, locks them after the installation row and before its principals and links, and compares them once
 * those are locked. A key set that changed hands in between is the existing `lock_set_drift` answer.
 */
internal class BusinessDirectoryKeys(
    private val repos: BusinessRepositories,
    private val directory: SharedLoginDirectoryPort?,
) {
    /** What was asked and what was locked. */
    data class Locked(
        val request: DirectoryKeyLock,
        val keys: DirectoryKeySet,
    )

    fun lock(command: BusinessAdminCommand): Locked? {
        val port = directory ?: return null
        val request = requestOf(command, repos.identity::findPrincipal, repos.identity::findIdentityLink) ?: return null
        return Locked(request, port.lockKeys(request))
    }

    /** True when the locked rows of the command name the same keys as the unlocked reads did. */
    fun unchanged(
        locked: Locked?,
        facts: CommandFacts,
    ): Boolean {
        if (directory == null) return true
        val now = requestOf(facts.attempt.command, facts.principals::get) { id -> facts.link?.takeIf { it.id == id } }
        return now == locked?.request
    }

    private fun requestOf(
        command: BusinessAdminCommand,
        principal: (UUID) -> BusinessPrincipalRow?,
        link: (UUID) -> BusinessIdentityLinkRow?,
    ): DirectoryKeyLock? =
        when (command) {
            is BusinessAdminCommand.SetPrincipalStatus -> {
                principal(command.principalId)?.takeIf { it.kind == HUMAN }?.let { DirectoryKeyLock(LoginSide.BUSINESS, accountId = it.id) }
            }

            is BusinessAdminCommand.ActivateIdentityLink -> {
                link(command.linkId)?.let { DirectoryKeyLock(LoginSide.BUSINESS, bindingId = it.authBindingId, providerId = it.providerId) }
            }

            is BusinessAdminCommand.RevokeIdentityLink -> {
                link(command.linkId)?.let { DirectoryKeyLock(LoginSide.BUSINESS, bindingId = it.authBindingId) }
            }

            else -> {
                null
            }
        }

    private companion object {
        const val HUMAN = "human"
    }
}

package co.datapipelines.application.business

import co.datapipelines.auth.DirectoryKeyLock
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
    /** Locks the keys [command] names, and answers what it named; null when it names none. */
    fun lock(command: BusinessAdminCommand): DirectoryKeyLock? {
        val port = directory ?: return null
        return requestOf(command, repos.identity::findPrincipal, repos.identity::findIdentityLink)?.also(port::lockKeys)
    }

    /**
     * True when the locked rows of the command name the same keys as the unlocked reads did. The rows behind one request
     * can not change meanwhile: every writer of a Business key holds the installation row, as this command does.
     */
    fun unchanged(
        locked: DirectoryKeyLock?,
        facts: CommandFacts,
    ): Boolean =
        directory == null ||
            locked ==
            requestOf(facts.attempt.command, facts.principals::get) { id ->
                facts.link?.takeIf { it.id == id } ?: facts.restored.links.find { it.id == id }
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
                link(command.linkId)?.let {
                    DirectoryKeyLock(LoginSide.BUSINESS, bindingIds = setOf(it.authBindingId), providerId = it.providerId)
                }
            }

            is BusinessAdminCommand.RevokeIdentityLink -> {
                link(command.linkId)?.let { DirectoryKeyLock(LoginSide.BUSINESS, bindingIds = setOf(it.authBindingId)) }
            }

            // r4 E9: the one command that ends several links; parking the waiting links changes no login key.
            is BusinessAdminCommand.RestoreQuarantine -> {
                command.revokedLinkIds
                    .mapNotNull { link(it)?.authBindingId }
                    .toSet()
                    .takeIf { it.isNotEmpty() }
                    ?.let { DirectoryKeyLock(LoginSide.BUSINESS, bindingIds = it) }
            }

            else -> {
                null
            }
        }

    private companion object {
        const val HUMAN = "human"
    }
}

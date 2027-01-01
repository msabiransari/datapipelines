package co.datapipelines.application.oauth

import co.datapipelines.auth.business.BusinessClientRow
import co.datapipelines.auth.business.BusinessProviderRegistryRepository
import co.datapipelines.auth.oauth.IssuerEndpoints
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.authorization.EntryKind
import co.datapipelines.authorization.InteractiveClient
import co.datapipelines.authorization.InteractiveClientReader
import co.datapipelines.authorization.InteractiveClientResolution
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.SignInBinding
import co.datapipelines.authorization.SignInBindings
import co.datapipelines.authorization.WriteFenceTargets
import java.time.Instant
import java.util.UUID

/** The Business half of the interactive client reads (#1239 §A.1): live registrations on primary, before anybody is known. */
internal class BusinessInteractiveClients(
    private val registry: BusinessProviderRegistryRepository,
    private val now: () -> Instant,
    private val endpoints: IssuerEndpoints,
) {
    /** A browser client counts only on this issuer's own site: elsewhere no browser would send the session cookie back. */
    fun read(
        clientId: UUID,
        resource: String,
    ): InteractiveClientResolution {
        val row = registry.findClient(clientId) ?: return InteractiveClientResolution.Denied(SystemInteractiveClients.UNKNOWN)
        val kind = EntryKind.fromWireOrNull(row.kind)?.takeIf { row.live() }
        val redirects = registry.listActiveClientRedirects(row.id).map { it.exactUri }.toSet()
        return when {
            kind == null || redirects.isEmpty() || (kind == EntryKind.BROWSER) != (row.browserOrigin != null) -> {
                InteractiveClientResolution.Denied(SystemInteractiveClients.NOT_INTERACTIVE)
            }

            row.browserOrigin?.let(endpoints::sameSite) == false -> {
                InteractiveClientResolution.Denied(DIFFERENT_SITE)
            }

            registry.listActiveClientAudiences(row.id).none { it.audience == resource } -> {
                InteractiveClientResolution.Denied(SystemInteractiveClients.RESOURCE_MISMATCH)
            }

            else -> {
                InteractiveClientResolution.Resolved(interactive(row, kind, resource, redirects))
            }
        }
    }

    /** By label and then binding id, compared by code point, so every replica offers the same order. */
    fun bindings(
        clientId: UUID,
        resource: String,
    ): SignInBindings =
        when (val client = read(clientId, resource)) {
            is InteractiveClientResolution.Denied -> SignInBindings.Denied(client.reason)
            is InteractiveClientResolution.Unavailable -> SignInBindings.Unavailable(client.reason)
            is InteractiveClientResolution.Resolved -> SignInBindings.Listed(live(clientId, resource))
        }

    private fun live(
        clientId: UUID,
        resource: String,
    ): List<SignInBinding> =
        registry
            .findActiveProviderBindings(clientId, resource, now())
            .keys
            .mapNotNull(registry::findProviderBinding)
            .map {
                SignInBinding(
                    providerId = it.providerId,
                    label = it.label,
                    bindingId = it.id,
                    bindingRevision = it.revision,
                    fenceTarget = WriteFenceTargets.providerBinding(NAMESPACE, it.providerId, clientId, resource),
                )
            }.sortedWith(compareBy({ it.label }, { it.bindingId.toString() }))

    private fun interactive(
        row: BusinessClientRow,
        kind: EntryKind,
        resource: String,
        redirects: Set<String>,
    ) = InteractiveClient(
        side = RegistrySide.BUSINESS,
        clientId = row.id,
        resource = resource,
        kind = kind,
        origin = row.browserOrigin,
        redirects = redirects,
        acceptsWorkspace = false,
        clientRevision = row.revision,
        fenceTargets = setOf(WriteFenceTargets.client(NAMESPACE, row.id.toString())),
    )

    private fun BusinessClientRow.live() = enabled && state == ACTIVE && revokedAt == null

    companion object {
        /** The registered origin is on another site than the issuer. */
        const val DIFFERENT_SITE = "origin_not_same_site"
        private const val ACTIVE = "ACTIVE"
        private val NAMESPACE = OauthSide.BUSINESS.namespace
    }
}

/** Both halves behind the one port; a side that is not installed knows no client. */
internal class SidedInteractiveClients(
    private val system: SystemInteractiveClients,
    private val business: BusinessInteractiveClients?,
    private val transactions: OauthTransactions,
) : InteractiveClientReader {
    override fun readInteractiveClient(
        side: RegistrySide,
        clientId: UUID,
        resource: String,
    ): InteractiveClientResolution {
        val read =
            transactions.read {
                when (side) {
                    RegistrySide.SYSTEM -> system.read(clientId, resource)
                    RegistrySide.BUSINESS -> business?.read(clientId, resource) ?: InteractiveClientResolution.Denied(NOT_INSTALLED)
                }
            }
        return when (read) {
            is Step.Done -> read.value
            is Step.Refused -> InteractiveClientResolution.Denied(read.reason)
            is Step.Unavailable -> InteractiveClientResolution.Unavailable(read.reason)
        }
    }

    override fun listSignInBindings(
        clientId: UUID,
        resource: String,
    ): SignInBindings =
        when (val read = transactions.read { business?.bindings(clientId, resource) ?: SignInBindings.Denied(NOT_INSTALLED) }) {
            is Step.Done -> read.value
            is Step.Refused -> SignInBindings.Denied(read.reason)
            is Step.Unavailable -> SignInBindings.Unavailable(read.reason)
        }

    private companion object {
        const val NOT_INSTALLED = "side_not_installed"
    }
}

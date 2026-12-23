package co.datapipelines.application.registry

import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.auth.business.BusinessClientRow
import co.datapipelines.auth.business.BusinessProviderBindingRow
import co.datapipelines.authorization.EntryPins
import co.datapipelines.authorization.EntryResolution
import co.datapipelines.authorization.EntryTenantConstraint
import co.datapipelines.authorization.ResolvedEntry
import co.datapipelines.authorization.VerifiedEntryRequest
import io.kotest.matchers.types.shouldBeInstanceOf
import java.util.UUID

/** One browser client registered at [origin], its provider binding, its approved exact pair and one live entry. */
internal data class EntryPair(
    val client: BusinessClientRow,
    val binding: BusinessProviderBindingRow,
    val origin: String,
    val approval: EntryApprovalView,
    val entry: ClientEntryView,
) {
    val redirect: String get() = "$origin/cb"
}

/**
 * A Business installation with an administrator, a System super administrator and one real provider (#1338). Everything
 * is written through the commands an operator uses; [registry] is the reader the callback position calls.
 */
internal class EntryWorld(
    val rig: RegistryRig,
) {
    val admin: UUID = rig.biz.bootstrapAdmin()
    val operator: BusinessBrowserPrincipal = rig.callers.live(admin)
    val superAdmin: AuthenticatedPrincipal = rig.superAdmin()
    val provider: ProviderView = rig.createProvider(superAdmin)
    val registry = JdbcEntryRegistry(rig.entryRepo, rig.businessEntryRepo)

    fun pair(
        code: String,
        tenant: UUID? = null,
    ): EntryPair {
        val origin = "https://$code.example.test"
        val client = client(code, origin, "$origin/cb")
        val binding = binding(client.id, code)
        val approval = rig.entries.approve(superAdmin, provider.id, origin, "$origin/cb")
        return EntryPair(client, binding, origin, approval, rig.entries.bind(operator, client.id, approval, binding.id, AUDIENCE, tenant))
    }

    fun client(
        code: String,
        origin: String,
        redirect: String,
    ): BusinessClientRow =
        rig.business
            .createClient(
                operator,
                ClientCreateCmd(
                    code = "entry-$code",
                    displayName = "Entry $code",
                    kind = "browser",
                    browserOrigin = origin,
                    redirects = listOf(redirect),
                    audiences = listOf(AUDIENCE),
                ),
            ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
            .value.client

    fun binding(
        clientId: UUID,
        label: String,
    ): BusinessProviderBindingRow =
        rig.business
            .createProviderBinding(operator, ProviderBindingCreateCmd(provider.id, clientId, AUDIENCE, label))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessProviderBindingRow>>()
            .value

    /** Applies [change] to the client at its current revision and returns the revision it moved to. */
    fun updateClient(
        clientId: UUID,
        change: (Long) -> ClientUpdateCmd,
    ): Long =
        rig.business
            .updateClient(operator, clientId, change(rig.entries.clientRevision(operator, clientId)))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
            .value.client.revision

    fun updateBinding(
        pair: EntryPair,
        change: (Long) -> ProviderBindingUpdateCmd,
    ): Long =
        rig.business
            .updateProviderBinding(operator, pair.binding.id, change(pair.binding.revision))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessProviderBindingRow>>()
            .value.revision

    fun updateProvider(change: (Long) -> ProviderUpdateCommand): ProviderView =
        rig.system
            .updateProvider(superAdmin, provider.id, change(rig.entries.providerRevision(superAdmin, provider.id)))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
            .value

    /** The exact request of [pair]; a crossed request changes one field of it. */
    fun request(
        pair: EntryPair,
        tenant: UUID? = pair.entry.fixedTenantId,
    ): VerifiedEntryRequest =
        EntryFixture
            .request(pair.client.id, provider.id, AUDIENCE, pair.origin, pair.redirect)
            .copy(tenant = tenant?.let(EntryTenantConstraint::Fixed) ?: EntryTenantConstraint.None)

    fun resolved(pair: EntryPair): ResolvedEntry =
        registry.resolveEntry(request(pair)).shouldBeInstanceOf<EntryResolution.Resolved>().entry

    /** What a consumer that pinned [pins] is told now: `resolved`, or the refusal's reason. */
    fun recheck(pins: EntryPins): String =
        when (val answer = registry.recheck(pins)) {
            is EntryResolution.Resolved -> RESOLVED
            is EntryResolution.Denied -> answer.reason
            is EntryResolution.Unavailable -> "unavailable:${answer.reason}"
        }

    companion object {
        const val AUDIENCE = "https://api.example.test/entry"
        const val RESOLVED = "resolved"
    }
}

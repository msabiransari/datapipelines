package co.datapipelines.application.registry

import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.authorization.EntryKind
import co.datapipelines.authorization.EntryTenantConstraint
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.VerifiedEntryRequest
import io.kotest.matchers.types.shouldBeInstanceOf
import java.util.UUID

/**
 * Synthetic entry fixtures (#1338) through the real writers: a System super admin approves one exact pair on the System
 * provider route, and a Business administrator binds it on the client route. Interactive resolution needs both.
 */
internal class EntryFixture(
    private val system: SystemAuthProviderService,
    private val business: BusinessAuthRegistryService,
) {
    fun approve(
        admin: AuthenticatedPrincipal,
        providerId: UUID,
        origin: String?,
        redirect: String,
        kind: String = "browser",
        side: String = "business",
    ): EntryApprovalView {
        val revision = providerRevision(admin, providerId)
        return system
            .approveEntry(admin, providerId, EntryApproveCommand(revision, side, kind, origin, redirect, UUID.randomUUID().toString()))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<EntryApprovalView>>()
            .value
    }

    fun providerRevision(
        admin: AuthenticatedPrincipal,
        providerId: UUID,
    ): Long =
        system
            .getProvider(admin, providerId)
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderDetailView>>()
            .value.provider.revision

    fun clientRevision(
        caller: BusinessBrowserPrincipal,
        clientId: UUID,
    ): Long =
        business
            .getClient(caller, clientId)
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
            .value.client.revision

    @Suppress("LongParameterList")
    fun bindCommand(
        caller: BusinessBrowserPrincipal,
        clientId: UUID,
        approval: EntryApprovalView,
        bindingId: UUID,
        audience: String,
        tenant: UUID? = null,
        sibling: ClientEntryView? = null,
    ) = ClientEntryBindCommand(
        expectedClientRevision = clientRevision(caller, clientId),
        approvalId = approval.approvalId,
        expectedApprovalRevision = approval.approvalRevision,
        providerBindingId = bindingId,
        audience = audience,
        fixedTenantId = tenant,
        siblingEntryId = sibling?.entryId,
        expectedSiblingRevision = sibling?.entryRevision,
        idempotencyKey = UUID.randomUUID().toString(),
    )

    @Suppress("LongParameterList")
    fun bind(
        caller: BusinessBrowserPrincipal,
        clientId: UUID,
        approval: EntryApprovalView,
        bindingId: UUID,
        audience: String,
        tenant: UUID? = null,
        sibling: ClientEntryView? = null,
    ): ClientEntryView =
        business
            .bindClientEntry(caller, clientId, bindCommand(caller, clientId, approval, bindingId, audience, tenant, sibling))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientEntryView>>()
            .value

    fun end(
        caller: BusinessBrowserPrincipal,
        entry: ClientEntryView,
        reason: String = "entry ended",
    ): RegistryCommandOutcome<ClientEntryView> =
        business.endClientEntry(
            caller,
            entry.clientId,
            ClientEntryEndCommand(
                clientRevision(caller, entry.clientId),
                entry.entryId,
                entry.entryRevision,
                reason,
                UUID.randomUUID().toString(),
            ),
        )

    fun withdraw(
        admin: AuthenticatedPrincipal,
        providerId: UUID,
        approval: EntryApprovalView,
        reason: String = "pair withdrawn",
    ): RegistryCommandOutcome<EntryApprovalView> =
        system.withdrawEntry(
            admin,
            providerId,
            EntryWithdrawCommand(
                providerRevision(admin, providerId),
                approval.approvalId,
                approval.approvalRevision,
                reason,
                UUID.randomUUID().toString(),
            ),
        )

    companion object {
        @Suppress("LongParameterList")
        fun request(
            clientId: UUID,
            providerId: UUID,
            audience: String,
            origin: String?,
            redirect: String,
            tenant: UUID? = null,
        ) = VerifiedEntryRequest(
            side = RegistrySide.BUSINESS,
            clientId = clientId,
            providerId = providerId,
            audience = audience,
            kind = if (origin == null) EntryKind.NATIVE else EntryKind.BROWSER,
            trustedOrigin = origin,
            redirect = redirect,
            tenant = tenant?.let(EntryTenantConstraint::Fixed) ?: EntryTenantConstraint.None,
        )
    }
}

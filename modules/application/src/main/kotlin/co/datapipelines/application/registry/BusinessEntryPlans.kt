package co.datapipelines.application.registry

import co.datapipelines.application.registry.BusinessAuthRegistrySupport.Companion.ACTIVE
import co.datapipelines.application.registry.BusinessAuthRegistrySupport.Companion.NS
import co.datapipelines.application.registry.BusinessClientPlans.Companion.conflict
import co.datapipelines.application.registry.BusinessClientPlans.Companion.notFound
import co.datapipelines.application.registry.BusinessClientPlans.Companion.pin
import co.datapipelines.auth.AuthEntryApprovalRow
import co.datapipelines.auth.AuthEntryRepository
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.business.BusinessClientEntryDraft
import co.datapipelines.auth.business.BusinessClientEntryRow
import co.datapipelines.auth.business.BusinessClientRow
import co.datapipelines.auth.business.BusinessEntryRepository
import co.datapipelines.auth.business.BusinessInstallationRepository
import co.datapipelines.auth.business.BusinessProviderBindingRow
import co.datapipelines.auth.business.BusinessProviderRegistryRepository
import co.datapipelines.auth.business.BusinessReductionTarget
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessSeedPins
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.EntryKind
import co.datapipelines.authorization.ResolvedTargetScope
import java.time.Instant
import java.util.UUID

/**
 * The Business entry writer (#1338, implementation §2.4): binds one of the installation's own interactive clients to
 * one exact System approval of `side=business`, and ends such a binding. Every check reads the locked rows: the public
 * approval and provider (`FOR SHARE`), then the client, its provider binding and live entries and the application
 * parent (`FOR UPDATE`), after the installation anchor the engine holds.
 *
 * A bind grants nothing: no membership, admission, app allowance or provider binding. Changing a live binding means
 * ending it first and binding afresh, which allocates a new entry id. An end closes exactly that entry's side-local fence.
 */
@Suppress("TooManyFunctions")
internal class BusinessEntryPlans(
    private val authProviderRepo: AuthProviderRepository,
    private val approvals: AuthEntryRepository,
    private val registryRepo: BusinessProviderRegistryRepository,
    private val installationRepo: BusinessInstallationRepository,
    private val entries: BusinessEntryRepository,
    private val trustedOrigins: BusinessTrustedOrigins,
    private val clock: () -> Instant,
) {
    /** Input checks made before any lock; null when the command may be planned. */
    fun bindInputRefusal(cmd: ClientEntryBindCommand): RegistryCommandOutcome.Rejected? {
        val reason =
            when {
                cmd.expectedClientRevision < 1L || cmd.expectedApprovalRevision < 1L -> INVALID_REVISION
                (cmd.siblingEntryId == null) != (cmd.expectedSiblingRevision == null) -> "invalid_sibling"
                (cmd.expectedSiblingRevision ?: 1L) < 1L -> INVALID_REVISION
                cmd.audience.isBlank() || cmd.audience.length > MAX_AUDIENCE -> "invalid_audience"
                else -> null
            }
        return reason?.let { BusinessRegistryErrors.invalid(it, it) }
    }

    fun endInputRefusal(cmd: ClientEntryEndCommand): RegistryCommandOutcome.Rejected? {
        val reason =
            when {
                cmd.expectedClientRevision < 1L || cmd.expectedEntryRevision < 1L -> INVALID_REVISION
                else -> EntryInputRules.reasonRefusal(cmd.reason)
            }
        return reason?.let { BusinessRegistryErrors.invalid(it, it) }
    }

    fun view(
        row: BusinessClientEntryRow,
        state: String,
        clientRevision: Long,
    ) = ClientEntryView(
        entryId = row.entryId,
        entryRevision = row.entryRevision,
        state = state,
        clientId = row.clientId,
        clientRevision = clientRevision,
        approvalId = row.approvalId,
        approvalRevision = row.approvalRevision,
        providerBindingId = row.providerBindingId,
        appKey = row.appKey,
        audience = row.audience,
        fixedTenantId = row.fixedTenantId,
    )

    // ------------------------------------------------------------------ bind

    fun bind(
        clientId: UUID,
        cmd: ClientEntryBindCommand,
        context: BusinessPlanContext,
        locked: Boolean,
    ): RegistryPlan<ClientEntryView> {
        if (!locked) return BusinessClientPlans.routeOnly()
        val installationId = entries.currentInstallationId() ?: return conflict(BUSINESS_DISABLED)
        return when (val trust = lockTrust(cmd)) {
            is Checked.Refused -> trust.plan
            is Checked.Ok -> bindLocal(installationId, clientId, cmd, trust.value, context)
        }
    }

    private fun bindLocal(
        installationId: UUID,
        clientId: UUID,
        cmd: ClientEntryBindCommand,
        trust: Pair<AuthEntryApprovalRow, Long>,
        context: BusinessPlanContext,
    ): RegistryPlan<ClientEntryView> {
        val (approval, providerRevision) = trust
        val local =
            when (val parts = lockLocal(clientId, cmd, approval, context)) {
                is Checked.Refused -> return parts.plan
                is Checked.Ok -> parts.value
            }
        return when (val group = groupOf(installationId, local, cmd, context)) {
            is Checked.Refused -> group.plan
            is Checked.Ok -> bindWrite(installationId, group.value, local, approval, providerRevision, cmd)
        }
    }

    /** The public approval, then its provider, both `FOR SHARE`; the approval must serve this side under current trust. */
    private fun lockTrust(cmd: ClientEntryBindCommand): Checked<Pair<AuthEntryApprovalRow, Long>> {
        val approval =
            approvals.findApprovalForShare(cmd.approvalId)?.takeIf { it.side == AuthEntryApprovalRow.SIDE_BUSINESS }
                ?: return Checked.Refused(notFound(APPROVAL_NOT_FOUND))
        val provider = authProviderRepo.findProviderByIdForShare(approval.providerId)
        val reason =
            when {
                !approval.isActive -> APPROVAL_WITHDRAWN
                approval.approvalRevision != cmd.expectedApprovalRevision -> REVISION_MISMATCH
                provider == null || !provider.isEligibleForBusiness(clock()) -> "provider_not_eligible"
                provider.trustRevision != approval.providerRevision -> TRUST_SUPERSEDED
                else -> null
            }
        return reason?.let { Checked.Refused(conflict(it)) } ?: Checked.Ok(approval to approval.providerRevision)
    }

    /** The client and its provider binding, locked, checked against the approval's exact kind, origin, return and resource. */
    private fun lockLocal(
        clientId: UUID,
        cmd: ClientEntryBindCommand,
        approval: AuthEntryApprovalRow,
        context: BusinessPlanContext?,
    ): Checked<LocalParts> {
        val client = registryRepo.findClientForUpdate(clientId) ?: return Checked.Refused(notFound(BusinessClientPlans.CLIENT_NOT_FOUND))
        val binding = registryRepo.findProviderBindingForUpdate(cmd.providerBindingId)
        val reason =
            clientRefusal(client, cmd, approval)
                ?: bindingRefusal(binding, client, approval, cmd.audience)
                ?: tenantRefusal(cmd.fixedTenantId, context)
        if (reason != null) return Checked.Refused(conflictOrForbidden(reason))
        val live = entries.liveEntriesOfClientForUpdate(client.id)
        val duplicate =
            live.any {
                it.approvalId == approval.approvalId && it.audience == cmd.audience &&
                    it.fixedTenantId == cmd.fixedTenantId
            }
        if (duplicate) return Checked.Refused(conflict(ENTRY_EXISTS))
        return Checked.Ok(LocalParts(client, requireNotNull(binding), live))
    }

    private fun clientRefusal(
        client: BusinessClientRow,
        cmd: ClientEntryBindCommand,
        approval: AuthEntryApprovalRow,
    ): String? {
        val kind = EntryKind.fromWireOrNull(client.kind)
        return when {
            client.revision != cmd.expectedClientRevision -> REVISION_MISMATCH
            !client.enabled || client.state != ACTIVE -> "client_inactive"
            kind == null -> "entry_not_interactive"
            kind.wire != approval.kind -> "entry_kind_mismatch"
            !originMatches(kind, client, approval) -> "entry_origin_mismatch"
            registryRepo.listActiveClientRedirects(client.id).none { it.exactUri == approval.redirect } -> "entry_redirect_not_registered"
            !registryRepo.hasApprovedAudience(client.id, cmd.audience) -> "audience_not_approved"
            else -> null
        }
    }

    /** A browser client's canonical origin is the approval's; a native return stays within the configured native origins. */
    private fun originMatches(
        kind: EntryKind,
        client: BusinessClientRow,
        approval: AuthEntryApprovalRow,
    ): Boolean =
        when (kind) {
            EntryKind.BROWSER -> {
                approval.origin != null && EntryInputRules.canonicalOrigin(client.browserOrigin) == approval.origin
            }

            EntryKind.NATIVE -> {
                approval.origin == null &&
                    EntryInputRules.originOfReturn(kind, approval.redirect) in trustedOrigins.nativeRedirect
            }
        }

    private fun bindingRefusal(
        binding: BusinessProviderBindingRow?,
        client: BusinessClientRow,
        approval: AuthEntryApprovalRow,
        audience: String,
    ): String? =
        when {
            binding == null -> BINDING_NOT_FOUND

            binding.state != ACTIVE -> "provider_binding_inactive"

            binding.providerId != approval.providerId ||
                binding.clientId != client.id ||
                binding.audience != audience -> "provider_binding_mismatch"

            else -> null
        }

    /**
     * A fixed tenant must be active and within the caller's `tenants.manage` coverage; a bind never grants membership. A
     * bind with no administrator ([context] null, the R5 host writer) cannot fix a tenant.
     */
    private fun tenantRefusal(
        tenantId: UUID?,
        context: BusinessPlanContext?,
    ): String? {
        if (tenantId == null) return null
        val tenant = installationRepo.findTenant(tenantId)
        return when {
            tenant == null || tenant.status != ACTIVE -> "tenant_inactive"
            context == null || !context.ledger.covers(BusinessScope.tenant(tenantId), TENANTS) -> TENANT_NOT_COVERED
            else -> null
        }
    }

    /**
     * The application the entry joins, locked. A client lives in one application. A founding bind uses the client's own
     * UUID; a join or replacement names a sibling entry at its revision and needs coverage over every registration of
     * that application, including an ended sibling's recorded tenant.
     */
    private fun groupOf(
        installationId: UUID,
        local: LocalParts,
        cmd: ClientEntryBindCommand,
        context: BusinessPlanContext,
    ): Checked<UUID> {
        val sibling = cmd.siblingEntryId?.let { entries.findEntry(it, forUpdate = true) }
        siblingRefusal(installationId, sibling, cmd)?.let { return Checked.Refused(it) }
        val appKey = sibling?.appKey ?: local.live.firstOrNull()?.appKey ?: local.client.id
        if (local.live.any { it.appKey != appKey }) return Checked.Refused(conflict(GROUP_CONFLICT))
        val app = entries.findApplicationForUpdate(installationId, appKey)
        if (app == null && appKey != local.client.id) return Checked.Refused(conflict(GROUP_CONFLICT))
        // Joining any existing application, named through a sibling or through the client's own live entries, needs
        // coverage over every registration in it; only a newly founded application has none to cover.
        val uncovered = app != null && entries.registrationsOfApplication(installationId, appKey).any { !covers(it.fixedTenantId, context) }
        return if (uncovered) Checked.Refused(conflictOrForbidden(TENANT_NOT_COVERED)) else Checked.Ok(appKey)
    }

    private fun siblingRefusal(
        installationId: UUID,
        sibling: BusinessClientEntryRow?,
        cmd: ClientEntryBindCommand,
    ): RegistryPlan.Refuse? =
        when {
            cmd.siblingEntryId == null -> null
            sibling == null || sibling.installationId != installationId -> notFound(ENTRY_NOT_FOUND)
            sibling.entryRevision != cmd.expectedSiblingRevision -> conflict(REVISION_MISMATCH)
            else -> null
        }

    private fun covers(
        tenantId: UUID?,
        context: BusinessPlanContext,
    ): Boolean = context.ledger.covers(tenantId?.let(BusinessScope::tenant) ?: BusinessScope.BUSINESS, TENANTS)

    private fun bindWrite(
        installationId: UUID,
        appKey: UUID,
        local: LocalParts,
        approval: AuthEntryApprovalRow,
        providerRevision: Long,
        cmd: ClientEntryBindCommand,
    ): RegistryPlan.Write<ClientEntryView> =
        RegistryPlan.Write(closure = null) {
            if (appKey == local.client.id && entries.findApplicationForUpdate(installationId, appKey) == null) {
                entries.insertApplication(installationId, local.client.id)
            }
            val row =
                entries.insertEntry(
                    BusinessClientEntryDraft(
                        entryId = UUID.randomUUID(),
                        installationId = installationId,
                        appKey = appKey,
                        clientId = local.client.id,
                        clientKind = local.client.kind,
                        clientRevision = local.client.revision,
                        providerBindingId = local.binding.id,
                        providerBindingRevision = local.binding.revision,
                        approvalId = approval.approvalId,
                        approvalRevision = approval.approvalRevision,
                        providerId = approval.providerId,
                        providerRevision = providerRevision,
                        audience = cmd.audience,
                        fixedTenantId = cmd.fixedTenantId,
                    ),
                )
            RegistryWrite(view(row, EntryStates.ACTIVE, local.client.revision), entryPin(row))
        }

    /**
     * The R5 host writer's bind (#1298 through [EntryWriter]): the same locked trust and local checks as a management
     * bind, into exactly [appKey], with no sibling and no fixed tenant. The caller holds the installation lock and owns the
     * transaction; nothing here commits. [hostRefusal] is the writer's own check of the client and application; it runs
     * once the client row is locked, in the lock order of a management bind, before the client is compared with [cmd].
     */
    fun bindDirect(
        installationId: UUID,
        clientId: UUID,
        cmd: ClientEntryBindCommand,
        appKey: UUID,
        hostRefusal: () -> String?,
    ): Checked<ClientEntryView> {
        val trust =
            when (val checked = lockTrust(cmd)) {
                is Checked.Refused -> return checked
                is Checked.Ok -> checked.value
            }
        val local =
            when (val parts = hostLocal(clientId, cmd, trust.first, hostRefusal)) {
                is Checked.Refused -> return parts
                is Checked.Ok -> parts.value
            }
        if (local.live.any { it.appKey != appKey }) return Checked.Refused(conflict(GROUP_CONFLICT))
        val write = bindWrite(installationId, appKey, local, trust.first, trust.second, cmd)
        return Checked.Ok(write.apply().value)
    }

    private fun hostLocal(
        clientId: UUID,
        cmd: ClientEntryBindCommand,
        approval: AuthEntryApprovalRow,
        hostRefusal: () -> String?,
    ): Checked<LocalParts> {
        registryRepo.findClientForUpdate(clientId) ?: return Checked.Refused(notFound(BusinessClientPlans.CLIENT_NOT_FOUND))
        hostRefusal()?.let { return Checked.Refused(conflict(it)) }
        return lockLocal(clientId, cmd, approval, context = null)
    }

    // ------------------------------------------------------------------ end

    /**
     * Ends one live entry of this client. The closure is the entry's own side-local fence, resolved to its fixed tenant or
     * Business-wide for a chooser entry, so the caller must cover that scope; no other entry's authority moves.
     */
    fun end(
        clientId: UUID,
        cmd: ClientEntryEndCommand,
        context: BusinessPlanContext,
        locked: Boolean,
    ): RegistryPlan<ClientEntryView> {
        val client = (if (locked) registryRepo.findClientForUpdate(clientId) else registryRepo.findClient(clientId))
        val entry = entries.findEntry(cmd.entryId, forUpdate = locked)?.takeIf { it.clientId == clientId }
        val reason =
            when {
                client == null || entry == null -> return notFound(ENTRY_NOT_FOUND)
                client.revision != cmd.expectedClientRevision || entry.entryRevision != cmd.expectedEntryRevision -> REVISION_MISMATCH
                !entry.isActive -> "entry_ended"
                entry.fixedTenantId != null && !covers(entry.fixedTenantId, context) -> TENANT_NOT_COVERED
                else -> null
            }
        if (reason != null) return RegistryPlan.Refuse(conflictOrForbidden(reason).rejection)
        val scope = entry.fixedTenantId?.let { ResolvedTargetScope.Tenant(NS, it.toString()) } ?: ResolvedTargetScope.BusinessWide(NS)
        val closure = RegistryClosure(ClosureScope.Authority.entryBinding(NS, entry.entryId), scope)
        return RegistryPlan.Write(closure) {
            val ended = requireNotNull(entries.endEntry(entry.entryId, entry.entryRevision)) { "The locked entry moved on" }
            RegistryWrite(view(ended, EntryStates.ENDED, client.revision), entryPin(ended))
        }
    }

    // ------------------------------------------------------------------ list

    fun page(
        clientId: UUID,
        after: UUID?,
    ): EntryPage<ClientEntryView>? {
        val client = registryRepo.findClient(clientId) ?: return null
        val rows = entries.pageEntries(clientId, after, EntryCursors.PAGE_SIZE)
        return EntryCursors.page(rows, EntryCursors.ENTRIES, clientId, { it.first.entryId }) { (row, state) ->
            view(row, state, client.revision)
        }
    }

    private fun entryPin(row: BusinessClientEntryRow) =
        pin(BusinessReductionTarget.CLIENT_ENTRY, row.entryId, row.status, row.entryRevision)

    private fun conflictOrForbidden(reason: String): RegistryPlan.Refuse =
        if (reason == TENANT_NOT_COVERED) RegistryPlan.Refuse(BusinessRegistryErrors.forbidden(reason)) else conflict(reason)

    private data class LocalParts(
        val client: BusinessClientRow,
        val binding: BusinessProviderBindingRow,
        val live: List<BusinessClientEntryRow>,
    )

    /** A checked step: its value, or the refusal the command answers with. */
    sealed interface Checked<out T> {
        data class Ok<T>(
            val value: T,
        ) : Checked<T>

        data class Refused(
            val plan: RegistryPlan.Refuse,
        ) : Checked<Nothing>
    }

    companion object {
        /** The registry command that ends an entry: its receipt, transition target and closure reader all name it. */
        const val KIND_ENTRY_END = "client_entry.end"
        const val ENTRY_NOT_FOUND = "entry_not_found"
        const val APPROVAL_NOT_FOUND = "entry_approval_not_found"
        const val APPROVAL_WITHDRAWN = "entry_approval_withdrawn"
        const val TRUST_SUPERSEDED = "entry_trust_superseded"
        const val ENTRY_EXISTS = "entry_exists"
        const val GROUP_CONFLICT = "entry_group_conflict"
        const val TENANT_NOT_COVERED = "tenant_not_covered"
        const val BINDING_NOT_FOUND = BusinessClientPlans.BINDING_NOT_FOUND
        const val REVISION_MISMATCH = BusinessClientPlans.REVISION_MISMATCH
        const val INVALID_REVISION = "invalid_revision"
        const val BUSINESS_DISABLED = "business_disabled"
        private const val TENANTS = BusinessSeedPins.TENANTS_MANAGE_CODE
        private const val MAX_AUDIENCE = 512
    }
}

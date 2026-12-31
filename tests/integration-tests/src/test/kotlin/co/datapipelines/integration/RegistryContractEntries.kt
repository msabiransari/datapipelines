package co.datapipelines.integration

import co.datapipelines.application.registry.ClientEntryBindCommand
import co.datapipelines.application.registry.ClientEntryView
import co.datapipelines.application.registry.EntryApprovalView
import co.datapipelines.application.registry.EntryApproveCommand
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.authorization.EntryKind
import co.datapipelines.authorization.EntryTenantConstraint
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.VerifiedEntryRequest
import io.kotest.matchers.types.shouldBeInstanceOf
import java.util.UUID

/**
 * Synthetic browser entries for the registry contract replicas (#1338). Since V79 an interactive client resolves only
 * through one exact System approval of its origin and return plus a separately authorized binding. This approves the
 * client's own registered origin and first return through the real System writer, binds it to the client's provider
 * binding through the real Business writer, and returns the verified request a callback would carry. Reads of current
 * revisions go through the migration login, so a replica's statement counter sees only the writes.
 */
internal class RegistryContractEntries(
    private val harness: BusinessMetadataContractHarness,
    private val replica: RegistryContractReplica,
    private val superAdmin: AuthenticatedPrincipal = RegistryContractFixtures.seedSuperAdmin(harness),
) {
    /**
     * Approves and binds one entry of [clientId] for [audience] through [providerId] at [exactReturn] (the client's first
     * active return when absent), and returns its verified request.
     */
    fun enter(
        caller: BusinessBrowserPrincipal,
        clientId: UUID,
        providerId: UUID,
        audience: String,
        tenant: UUID? = null,
        exactReturn: String? = null,
    ): VerifiedEntryRequest {
        val origin = text("SELECT browser_origin FROM business_auth.clients WHERE id = ?", clientId)
        val redirect =
            exactReturn ?: requireNotNull(
                text(
                    "SELECT exact_uri FROM business_auth.client_redirects WHERE client_id = ? AND state = 'ACTIVE' " +
                        "ORDER BY exact_uri LIMIT 1",
                    clientId,
                ),
            ) { "client $clientId has no active redirect" }
        val (approvalId, approvalRevision) = approval(providerId, origin, redirect)
        bind(caller, clientId, providerId, approvalId, approvalRevision, audience, tenant)
        return VerifiedEntryRequest(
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

    /** The live approval of this exact pair under the provider's current revision, approved now when there is none. */
    private fun approval(
        providerId: UUID,
        origin: String?,
        redirect: String,
    ): Pair<UUID, Long> {
        val revision = requireNotNull(text("SELECT revision::text FROM public.auth_providers WHERE id = ?", providerId)).toLong()
        val live =
            text(
                "SELECT approval_id || '/' || approval_revision FROM public.auth_entry_approvals WHERE side = 'business' " +
                    "AND provider_id = ? AND provider_revision = ? AND coalesce(origin, '') = ? AND redirect = ? AND state = 'ACTIVE'",
                providerId,
                revision,
                origin.orEmpty(),
                redirect,
            )
        if (live != null) return UUID.fromString(live.substringBefore('/')) to live.substringAfter('/').toLong()
        val command =
            EntryApproveCommand(
                revision,
                "business",
                if (origin ==
                    null
                ) {
                    "native"
                } else {
                    "browser"
                },
                origin,
                redirect,
                UUID.randomUUID().toString(),
            )
        return replica.systemService
            .approveEntry(superAdmin, providerId, command)
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<EntryApprovalView>>()
            .value
            .let { it.approvalId to it.approvalRevision }
    }

    @Suppress("LongParameterList")
    private fun bind(
        caller: BusinessBrowserPrincipal,
        clientId: UUID,
        providerId: UUID,
        approvalId: UUID,
        approvalRevision: Long,
        audience: String,
        tenant: UUID?,
    ): ClientEntryView {
        val binding =
            UUID.fromString(
                text(
                    "SELECT id::text FROM business_auth.provider_bindings " +
                        "WHERE client_id = ? AND provider_id = ? AND audience = ? AND state = 'ACTIVE'",
                    clientId,
                    providerId,
                    audience,
                ),
            )
        val clientRevision = requireNotNull(text("SELECT revision::text FROM business_auth.clients WHERE id = ?", clientId)).toLong()
        val command =
            ClientEntryBindCommand(
                expectedClientRevision = clientRevision,
                approvalId = approvalId,
                expectedApprovalRevision = approvalRevision,
                providerBindingId = binding,
                audience = audience,
                fixedTenantId = tenant,
                siblingEntryId = null,
                expectedSiblingRevision = null,
                idempotencyKey = UUID.randomUUID().toString(),
            )
        return replica.businessService
            .bindClientEntry(caller, clientId, command)
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientEntryView>>()
            .value
    }

    private fun text(
        sql: String,
        vararg args: Any,
    ): String? = harness.migrator.queryForList(sql, String::class.java, *args).singleOrNull()
}

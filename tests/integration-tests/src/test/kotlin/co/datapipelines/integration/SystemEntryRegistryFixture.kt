package co.datapipelines.integration

import co.datapipelines.application.registry.EntryApprovalView
import co.datapipelines.application.registry.EntryApproveCommand
import co.datapipelines.application.registry.EntryWithdrawCommand
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.authorization.EntryKind
import co.datapipelines.authorization.EntryPins
import co.datapipelines.authorization.EntryResolution
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.SystemEntryClientReader
import co.datapipelines.authorization.SystemEntryClientRegistration
import co.datapipelines.authorization.VerifiedEntryRequest
import co.datapipelines.authorization.WriteFenceTargets
import io.kotest.matchers.types.shouldBeInstanceOf
import java.util.UUID

/** Resolve and recheck of the Business and of the System entry on [replica]. */
internal fun entryTrustAnswers(
    business: EntryLineage,
    system: SystemEntry,
    replica: RegistryContractReplica,
): List<String> = listOf(business.resolveOn(replica), business.recheckOn(replica), system.resolveOn(replica), system.recheckOn(replica))

/**
 * One System entry of [provider]: the approval goes through the real writer; its row and the client registration are
 * synthetic, because the System client administration arrives with #1333.
 */
internal fun RegistryDeployment.systemEntry(
    provider: UUID,
    revision: Long,
    client: UUID = UUID.randomUUID(),
): SystemEntry {
    val approval = approveSystem(provider, revision)
    val entry = SystemEntry(UUID.randomUUID(), client, provider, approval)
    harness.migrator.update(
        "INSERT INTO public.oauth_system_clients (id, profile, kind, label, resource, origin, redirects_json, owner_user_id, " +
            "owner_epoch) VALUES (?, 'serving_browser', 'browser', 'Synthetic', ?, ?, jsonb_build_array(CAST(? AS text)), ?, 1) " +
            "ON CONFLICT (id) DO NOTHING",
        client,
        AUDIENCE,
        ORIGIN,
        REDIRECT,
        superAdmin.userId,
    )
    harness.migrator.update(
        "INSERT INTO public.auth_system_entries (entry_id, client_id, client_revision, approval_id, approval_kind, " +
            "approval_revision, provider_id, provider_revision, audience) VALUES (?, ?, 1, ?, 'browser', ?, ?, ?, ?)",
        entry.entryId,
        entry.clientId,
        approval.approvalId,
        approval.approvalRevision,
        provider,
        approval.providerRevision,
        AUDIENCE,
    )
    return entry
}

internal fun RegistryDeployment.approveSystem(
    provider: UUID,
    revision: Long,
): EntryApprovalView =
    r1.systemService
        .approveEntry(superAdmin, provider, EntryApproveCommand(revision, "system", "browser", ORIGIN, REDIRECT))
        .shouldBeInstanceOf<RegistryCommandOutcome.Applied<EntryApprovalView>>()
        .value

internal class SystemEntry(
    val entryId: UUID,
    val clientId: UUID,
    private val providerId: UUID,
    private val approval: EntryApprovalView,
) {
    val approvalId: UUID get() = approval.approvalId
    val approvalFence: FenceTarget get() = WriteFenceTargets.entryApproval(approvalId.toString())
    val entryFences: Set<FenceTarget> get() =
        setOf(
            WriteFenceTargets.upstreamAuthority(WriteFenceTargets.SHARED_NAMESPACE, providerId.toString()),
            approvalFence,
            WriteFenceTargets.entryBinding("system", entryId.toString()),
        )

    private val reader =
        SystemEntryClientReader { id ->
            SystemEntryClientRegistration(clientId, 1L, true, EntryKind.BROWSER, ORIGIN, setOf(REDIRECT), setOf(AUDIENCE))
                .takeIf { id == clientId }
        }

    fun withdrawCommand(revision: Long) =
        EntryWithdrawCommand(revision, approvalId, approval.approvalRevision, "Replace provider", "withdraw-$approvalId")

    fun writer(deployment: RegistryDeployment) =
        SystemEntryAdmissionFixture(
            deployment.harness,
            deployment.superAdmin.userId,
            resolve(deployment.r1).shouldBeInstanceOf<EntryResolution.Resolved>().entry,
        )

    fun resolveOn(replica: RegistryContractReplica): String = resolve(replica).outcomeWord()

    fun resolve(replica: RegistryContractReplica): EntryResolution =
        replica
            .entryRegistry(reader)
            .resolveEntry(
                VerifiedEntryRequest(RegistrySide.SYSTEM, clientId, providerId, AUDIENCE, EntryKind.BROWSER, ORIGIN, REDIRECT),
            )

    fun recheckOn(replica: RegistryContractReplica): String =
        replica
            .entryRegistry(reader)
            .recheck(
                EntryPins(
                    side = RegistrySide.SYSTEM,
                    entryId = entryId,
                    entryRevision = 1L,
                    approvalId = approval.approvalId,
                    approvalRevision = approval.approvalRevision,
                    providerId = providerId,
                    providerRevision = approval.providerRevision,
                    clientId = clientId,
                    clientRevision = 1L,
                ),
            ).outcomeWord()
}

private const val ORIGIN = "https://system.example.test"
private const val REDIRECT = "https://system.example.test/cb"
private const val AUDIENCE = "https://api.example.test/entry"

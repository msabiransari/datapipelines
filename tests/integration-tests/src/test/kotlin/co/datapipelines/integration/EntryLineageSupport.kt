package co.datapipelines.integration

import co.datapipelines.application.registry.ClientEntryEndCommand
import co.datapipelines.application.registry.EntryWithdrawCommand
import co.datapipelines.application.registry.JdbcEntryRegistry
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.auth.AuthEntryRepository
import co.datapipelines.auth.business.BusinessEntryRepository
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.ClientResolution
import co.datapipelines.authorization.EntryPins
import co.datapipelines.authorization.EntryRegistry
import co.datapipelines.authorization.EntryResolution
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.SystemEntryClientReader
import co.datapipelines.authorization.VerifiedEntryRequest
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteAdmissionRecord
import co.datapipelines.authorization.WriteFenceTargets
import co.datapipelines.authorization.WriterSettlementOutcome
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.util.UUID

/** The answer of a resolve or a recheck in one word: `resolved`, or the reason of the denial. */
internal const val RESOLVED = "resolved"

/**
 * One sign-in lineage of the entry races (#1338): an approved and bound entry, a person admitted through it, and that
 * person's write linked to the entry's own three fences, the way #1239 and #1294 link them in production. A fixture that
 * finds fewer than three fences fails, so no race below can pass on a write that depends on nothing.
 */
internal class EntryLineage(
    private val deployment: RegistryDeployment,
    val providerId: UUID,
    val clientId: UUID,
    val request: VerifiedEntryRequest,
    val scope: BusinessScope = BusinessScope.BUSINESS,
) {
    val dependant: RegistryDependant
    val pins: EntryPins

    init {
        val base = deployment.humanDependant(clientId, request.audience, scope).second
        val resolved =
            deployment.r1.clientRegistry
                .resolve(clientId, request.audience, base.principalId, scope, request)
                .shouldBeInstanceOf<ClientResolution.Resolved>()
        pins =
            resolved.admission.entry
                .shouldNotBeNull()
                .pins
        val linked = resolved.admission.fenceTargets intersect setOf(approvalFence, entryFence, upstreamFence)
        check(linked.size == ENTRY_FENCES) { "The resolve linked ${linked.size} of $ENTRY_FENCES entry fences" }
        dependant = base.copy(extraFences = base.extraFences + linked)
    }

    val approvalFence: FenceTarget get() = WriteFenceTargets.entryApproval(pins.approvalId.toString())
    val entryFence: FenceTarget get() = WriteFenceTargets.entryBinding(RegistryDeployment.NS, pins.entryId.toString())
    val upstreamFence: FenceTarget get() =
        WriteFenceTargets.upstreamAuthority(WriteFenceTargets.SHARED_NAMESPACE, providerId.toString())

    fun withdrawCommand(on: RegistryContractReplica = deployment.r1): EntryWithdrawCommand =
        EntryWithdrawCommand(
            expectedProviderRevision = requireNotNull(on.providerRepo.findProviderById(providerId)).revision,
            approvalId = pins.approvalId,
            expectedApprovalRevision = pins.approvalRevision,
            reason = "withdrawn by the contract test",
            idempotencyKey = "withdraw-${pins.approvalId}",
        )

    fun endCommand(): ClientEntryEndCommand =
        ClientEntryEndCommand(
            expectedClientRevision = pins.clientRevision,
            entryId = pins.entryId,
            expectedEntryRevision = pins.entryRevision,
            reason = "ended by the contract test",
            idempotencyKey = "end-${pins.entryId}",
        )

    fun resolveOn(replica: RegistryContractReplica): String =
        when (val answer = replica.clientRegistry.resolve(clientId, request.audience, dependant.principalId, scope, request)) {
            is ClientResolution.Resolved -> RESOLVED
            is ClientResolution.Denied -> answer.reason
            is ClientResolution.Unavailable -> "unavailable:${answer.reason}"
        }

    fun recheckOn(replica: RegistryContractReplica): String = replica.entryRegistry().recheck(pins).outcomeWord()

    private companion object {
        const val ENTRY_FENCES = 3
    }
}

internal fun EntryResolution.outcomeWord(): String =
    when (this) {
        is EntryResolution.Resolved -> RESOLVED
        is EntryResolution.Denied -> reason
        is EntryResolution.Unavailable -> "unavailable:$reason"
    }

/** The entry registry of this replica; [systemClients] stands in for the System client reader #1239 supplies. */
internal fun RegistryContractReplica.entryRegistry(systemClients: SystemEntryClientReader? = null): EntryRegistry =
    JdbcEntryRegistry(AuthEntryRepository(jdbc), BusinessEntryRepository(jdbc), systemClients)

/** A browser client of its own with one approved, bound entry through [providerId], and a person admitted through it. */
internal fun RegistryDeployment.lineage(
    providerId: UUID,
    code: String,
): EntryLineage {
    val client = createBrowserClient(code).client.id
    val audience = "aud-$code"
    createBinding(providerId, client, audience, code)
    return EntryLineage(this, providerId, client, enter(client, providerId, audience))
}

/** The entry of [beside]'s own client that is fixed to [tenant], and a member of that tenant admitted through it. */
internal fun RegistryDeployment.tenantLineage(
    beside: EntryLineage,
    tenant: UUID,
): EntryLineage {
    val request = enter(beside.clientId, beside.providerId, beside.request.audience, tenant = tenant)
    return EntryLineage(this, beside.providerId, beside.clientId, request, BusinessScope.tenant(tenant))
}

/** Provisions the fences of one write of [lineage] and admits it on [replica]. */
internal fun RegistryDeployment.admitLineage(
    lineage: EntryLineage,
    replica: RegistryContractReplica,
): WriteAdmissionRecord = admit(lineage.dependant, replica).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>().record

/** The write settles through its own receipt, and the recovery worker of [replica] then sees it. */
internal fun RegistryDeployment.settleLineageWrite(
    write: WriteAdmissionRecord,
    replica: RegistryContractReplica,
) {
    replica.baseReplica.admissionStore.recordTerminalOutcome(
        write.decisionId,
        write.commandDigest,
        WriterSettlementOutcome.Committed(UUID.randomUUID()),
    )
    biz.sweep(replica.baseReplica)
}

/** The fence exists and is open; a fence nobody provisioned would say nothing. */
internal fun RegistryDeployment.shouldBeOpen(target: FenceTarget) {
    val read = fence(target)
    withClue("fence $target") {
        read.epoch.shouldNotBeNull()
        read.closed shouldBe false
    }
}

/** What exactly one applied withdrawal of [one] leaves: one transition, one receipt, one audit row, nothing of [other]. */
internal fun RegistryDeployment.assertWithdrawnOnce(
    one: EntryLineage,
    other: EntryLineage,
) {
    val approval = one.pins.approvalId
    biz.text("SELECT state || ':' || approval_revision FROM public.auth_entry_approvals WHERE approval_id = ?", approval) shouldBe
        "WITHDRAWN:2"
    val transition = transitionOf(approval.toString())
    count("public.write_transitions") shouldBe 1L
    biz.text("SELECT state FROM public.write_transitions WHERE transition_id = ?", transition) shouldBe "completed"
    count("public.auth_registry_commands", "command_kind = 'entry.withdraw'") shouldBe 1L
    biz.text("SELECT state FROM public.auth_registry_commands WHERE transition_id = ?", transition) shouldBe "APPLIED"
    successfulWithdrawals() shouldBe listOf("${one.providerId}/$approval")
    fence(one.approvalFence).closed shouldBe true
    shouldBeOpen(one.upstreamFence)
    shouldBeOpen(other.approvalFence)
    biz.text("SELECT state FROM public.auth_entry_approvals WHERE approval_id = ?", other.pins.approvalId) shouldBe "ACTIVE"
}

/** Provider and approval of every withdrawal the audit records as done; a repeat is recorded as `REPEATED`. */
internal fun RegistryDeployment.successfulWithdrawals(): List<String> =
    harness.migrator
        .queryForList(
            "SELECT provider_id || '/' || approval_id FROM public.auth_registry_audit " +
                "WHERE action = 'entry.withdraw' AND outcome IN ('ALLOWED', 'PENDING')",
            String::class.java,
        ).map { checkNotNull(it) { "the query selects only non-null values" } }

/** The one transition whose authority carries [authorityId]. */
internal fun RegistryDeployment.transitionOf(authorityId: String): UUID =
    requireNotNull(
        harness.migrator.queryForObject(
            "SELECT transition_id FROM public.write_transitions WHERE authority_id LIKE '%' || ? || '%'",
            UUID::class.java,
            authorityId,
        ),
    )

/** A settled command answers its repeat from the receipt alone: 200, `APPLIED`, and the first transition. */
internal fun RegistryCommandOutcome<*>.shouldReplay(transition: UUID) {
    val replayed = shouldBeInstanceOf<RegistryCommandOutcome.Replayed>()
    Triple(replayed.status, replayed.state, replayed.transitionId) shouldBe
        Triple(RegistryCommandOutcome.HTTP_OK, "APPLIED", transition)
}

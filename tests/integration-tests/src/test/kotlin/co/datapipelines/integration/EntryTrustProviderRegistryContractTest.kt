package co.datapipelines.integration

import co.datapipelines.application.registry.EntryApprovalView
import co.datapipelines.application.registry.EntryApproveCommand
import co.datapipelines.application.registry.ProviderUpdateCommand
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.authorization.AuthorityScopeResolution
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.EntryKind
import co.datapipelines.authorization.EntryPins
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.ResolvedTargetScope
import co.datapipelines.authorization.SystemEntryClientReader
import co.datapipelines.authorization.SystemEntryClientRegistration
import co.datapipelines.authorization.TransitionAction
import co.datapipelines.authorization.TransitionAudience
import co.datapipelines.authorization.TransitionCommand
import co.datapipelines.authorization.TransitionError
import co.datapipelines.authorization.TransitionOutcome
import co.datapipelines.authorization.TransitionPins
import co.datapipelines.authorization.VerifiedEntryRequest
import co.datapipelines.authorization.VerifiedTransitionContext
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteScopeKind
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/** #1338: what a change of the provider's trust does to every entry under it, and who may close a shared approval. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EntryTrustProviderRegistryContractTest {
    private val database by lazy { SharedE2e.scratchDatabase("provider_registry_entry_trust_1338") }
    private val harness by lazy { BusinessMetadataContractHarness(database) }

    @BeforeAll
    fun startDatabase() = harness.provisionAndMigrate()

    @Test
    fun `replaced trust closes the upstream fence once, ends both sides' entries, and only a new approval and bind resolve again`() {
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("et-trust")
            val business = lineage(provider.id, "et-trust-1")
            val system = systemEntry(provider.id, provider.revision)
            settleLineageWrite(admitLineage(business, r1), r1)
            val open = fence(business.upstreamFence)
            listOf(r1, r2).forEach { answers(business, system, it) shouldBe List(ANSWERS) { RESOLVED } }

            // The new client ID replaces the trust; the closed state is what closes the shared fence with it.
            val replaced =
                r1.systemService
                    .updateProvider(
                        superAdmin,
                        provider.id,
                        ProviderUpdateCommand(provider.revision, state = "DISABLED", clientId = "client-et-replaced"),
                    ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            replaced.status shouldBe RegistryCommandOutcome.HTTP_OK

            count("public.write_transitions") shouldBe 1L
            fence(business.upstreamFence) shouldBe ContractFenceRead(requireNotNull(open.epoch) + 1, closed = true)
            // The client registry finds no usable provider binding before it asks for the entry.
            val inactive = listOf("provider_binding_required") + List(ANSWERS - 1) { "provider_inactive" }
            listOf(r1, r2).forEach { answers(business, system, it) shouldBe inactive }

            r2.systemService
                .updateProvider(superAdmin, provider.id, ProviderUpdateCommand(provider.revision + 1, state = "ACTIVE"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            listOf(r1, r2).forEach { answers(business, system, it) shouldBe List(ANSWERS) { SUPERSEDED } }

            r1.businessService
                .endClientEntry(caller, business.clientId, business.endCommand())
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            val renewed =
                EntryLineage(this, provider.id, business.clientId, enter(business.clientId, provider.id, business.request.audience))
            renewed.pins.approvalId shouldNotBe business.pins.approvalId
            renewed.pins.entryId shouldNotBe business.pins.entryId
            listOf(r1, r2).forEach { replica ->
                listOf(renewed.recheckOn(replica), renewed.resolveOn(replica)) shouldBe listOf(RESOLVED, RESOLVED)
                business.recheckOn(replica) shouldNotBe RESOLVED
                system.recheckOn(replica) shouldBe SUPERSEDED
            }
            count("public.write_transitions", "authority_kind = 'upstream'") shouldBe 1L
        }
    }

    @Test
    fun `a withdrawal whose resolved target names another approval is out of scope and closes neither`() {
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("et-scope").id
            val one = lineage(provider, "et-scope-1")
            val two = lineage(provider, "et-scope-2")
            listOf(one, two).forEach { settleLineageWrite(admitLineage(it, r1), r1) }
            r1.baseReplica.resolvedScopes = { _, _ -> setOf(ResolvedTargetScope.SharedEntryApproval(two.pins.approvalId.toString())) }

            r1.systemService
                .withdrawEntry(superAdmin, provider, one.withdrawCommand())
                .shouldBeRefused(HTTP_FORBIDDEN, "target_out_of_scope")
            assertNeitherClosed(one, two)

            // The same command with the honest resolver is the control: only the named target was wrong.
            r2.systemService
                .withdrawEntry(superAdmin, provider, one.withdrawCommand())
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            assertWithdrawnOnce(one, two)
        }
    }

    @Test
    fun `a Business caller can close no shared approval, and the Business resolver verifies none`() {
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("et-biz").id
            val one = lineage(provider, "et-biz-1")
            val two = lineage(provider, "et-biz-2")
            listOf(one, two).forEach { settleLineageWrite(admitLineage(it, r1), r1) }
            val closure = ClosureScope.Authority.entryApproval(one.pins.approvalId)
            val command =
                TransitionCommand(
                    action = TransitionAction.AUTHORITY_INVALIDATION,
                    retryId = "et-biz-close",
                    closure = closure,
                    expectedRevision = biz.revision(),
                    targetRef = "business:administration",
                    pins = TransitionPins(sourceId = one.pins.approvalId.toString(), sourceRevision = 1L),
                )

            r1.baseReplica.recovery.transitions
                .begin(command, businessContext()) shouldBe
                TransitionOutcome.Rejected(TransitionError.NOT_ALLOWED, "caller_refused")
            r1.baseReplica.targetResolver
                .resolveAuthority(closure, businessContext(), underFenceLocks = false)
                .shouldBeInstanceOf<AuthorityScopeResolution.Unverified>()
            assertNeitherClosed(one, two)
        }
    }

    private fun RegistryDeployment.assertNeitherClosed(vararg lineages: EntryLineage) {
        count("public.write_transitions") shouldBe 0L
        successfulWithdrawals() shouldBe emptyList()
        lineages.forEach { lineage ->
            shouldBeOpen(lineage.approvalFence)
            count(
                "public.auth_entry_approvals",
                "approval_id = ? AND state = 'ACTIVE' AND approval_revision = 1",
                lineage.pins.approvalId,
            ) shouldBe
                1L
            lineage.recheckOn(r2) shouldBe RESOLVED
        }
    }

    private fun RegistryDeployment.businessContext() =
        VerifiedTransitionContext(
            audience = TransitionAudience.BUSINESS,
            callerKind = WriteCallerKind.HUMAN,
            callerId = admin.toString(),
            clientId = BusinessContractScenario.OPERATOR_CLIENT.toString(),
            subjectId = admin.toString(),
            actorId = null,
            sid = null,
            namespace = RegistryDeployment.NS,
            scope = WriteScopeKind.BUSINESS,
            tenantId = null,
            workspaceId = null,
            activeTargetRef = "business:administration",
            activeRevision = biz.revision(),
            verifiedProofDigest = Digest32.of(ByteArray(Digest32.BYTE_LENGTH) { 7 }),
        )

    /** Resolve and recheck of the Business and of the System entry on [replica]. */
    private fun answers(
        business: EntryLineage,
        system: SystemEntry,
        replica: RegistryContractReplica,
    ): List<String> = listOf(business.resolveOn(replica), business.recheckOn(replica), system.resolveOn(replica), system.recheckOn(replica))

    /**
     * One System entry of [provider]: the approval goes through the real writer; its row and the client registration are
     * synthetic, because #1239 owns the System clients.
     */
    private fun RegistryDeployment.systemEntry(
        provider: UUID,
        revision: Long,
    ): SystemEntry {
        val approval =
            r1.systemService
                .approveEntry(superAdmin, provider, EntryApproveCommand(revision, "system", "browser", ORIGIN, REDIRECT))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<EntryApprovalView>>()
                .value
        val entry = SystemEntry(UUID.randomUUID(), UUID.randomUUID(), provider, approval)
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

    private class SystemEntry(
        val entryId: UUID,
        val clientId: UUID,
        private val providerId: UUID,
        private val approval: EntryApprovalView,
    ) {
        private val reader =
            SystemEntryClientReader { id ->
                SystemEntryClientRegistration(clientId, 1L, true, EntryKind.BROWSER, ORIGIN, setOf(REDIRECT), setOf(AUDIENCE))
                    .takeIf { id == clientId }
            }

        fun resolveOn(replica: RegistryContractReplica): String =
            replica
                .entryRegistry(reader)
                .resolveEntry(
                    VerifiedEntryRequest(RegistrySide.SYSTEM, clientId, providerId, AUDIENCE, EntryKind.BROWSER, ORIGIN, REDIRECT),
                ).outcomeWord()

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

    private companion object {
        const val HTTP_FORBIDDEN = 403
        const val ANSWERS = 4
        const val SUPERSEDED = "entry_trust_superseded"
        const val ORIGIN = "https://system.example.test"
        const val REDIRECT = "https://system.example.test/cb"
        const val AUDIENCE = "https://api.example.test/entry"
    }
}

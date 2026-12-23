package co.datapipelines.application.registry

import co.datapipelines.auth.AuthProviderRow
import co.datapipelines.auth.business.BusinessAdmissionScopeRow
import co.datapipelines.auth.business.BusinessClientAdmissionRow
import co.datapipelines.auth.business.BusinessProviderBindingRow
import co.datapipelines.auth.business.BusinessReductionTarget
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessPrincipalKind
import co.datapipelines.authorization.EligibilityEvidence
import co.datapipelines.authorization.EligibilityVerdict
import co.datapipelines.authorization.TransitionAction
import co.datapipelines.authorization.TransitionPins
import co.datapipelines.authorization.TransitionView
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteScopeKind
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.time.Instant
import java.util.UUID

/**
 * R3-D14 reduction-pin proof across all eight registry targets on real PostgreSQL: exact `result_ref` pin,
 * `RegistryTransitionEligibility.gather` eligible before drift, and `registry_row_changed` + `Changed` after one
 * more committed change, plus enum parity with `#1292`'s six targets in `ReductionPinBusinessMetadataContractTest`.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RegistryReductionPinsIntegrationTest {
    private val rig = RegistryRig()
    private val biz = rig.biz

    @BeforeEach
    fun reset() = rig.reset()

    @AfterAll
    fun close() = rig.close()

    @Test
    fun `R3-D14 - the six 1292 targets, eight registry targets and three 1338 entry targets are exactly BusinessReductionTarget entries`() {
        val combined = BUSINESS_CORE_TARGETS + REGISTRY_TARGETS + ENTRY_TARGETS
        combined.size shouldBe 17
        combined shouldContainExactlyInAnyOrder BusinessReductionTarget.entries
    }

    @ParameterizedTest
    @EnumSource(
        BusinessReductionTarget::class,
        names = [
            "PROVIDER",
            "PROVIDER_SYSTEM",
            "PROVIDER_BINDING",
            "CLIENT_PROFILE",
            "CLIENT_AUDIENCE",
            "CLIENT_REDIRECT",
            "SERVICE_KEY",
            "ADMISSION_SCOPE",
        ],
    )
    fun `each registry reduction target stores its exact pin and detects row drift`(target: BusinessReductionTarget) {
        val ended = endTarget(target)
        val expectedRef = "${target.wire}:${ended.rowId}:${ended.readStateAndRev()}"
        val receiptRef =
            if (target.isSystem) {
                rig.text("SELECT result_ref FROM public.auth_registry_commands WHERE transition_id = ?", ended.transitionId)
            } else {
                rig.text("SELECT result_ref FROM business_auth.command_receipts WHERE transition_id = ?", ended.transitionId)
            }
        receiptRef shouldBe expectedRef

        val eligibility = eligibilityAdapter()
        val transition = transitionView(ended.transitionId, ended.namespace)
        val now = Instant.now()
        val before = eligibility.gather(transition, now.plusSeconds(30)).shouldBeInstanceOf<EligibilityEvidence.Observed>()
        before.eligible shouldBe true
        eligibility.recheck(transition, before, emptyMap(), now) shouldBe EligibilityVerdict.Eligible

        ended.mutateAgain()
        val after = eligibility.gather(transition, now.plusSeconds(30)).shouldBeInstanceOf<EligibilityEvidence.Observed>()
        after.eligible shouldBe false
        after.reason shouldBe RegistryTransitionEligibility.REGISTRY_CHANGED
        eligibility.recheck(transition, after, emptyMap(), now) shouldBe
            EligibilityVerdict.Changed(RegistryTransitionEligibility.REGISTRY_CHANGED)
    }

    private fun eligibilityAdapter(): RegistryTransitionEligibility =
        RegistryTransitionEligibility(
            mapOf(
                "system" to SystemReceiptBook(rig.providerRepo),
                "shared" to SystemReceiptBook(rig.providerRepo),
                "business" to BusinessReceiptBook(rig.bed.repositories.installation, rig.bed.repositories.identity),
            ),
        )

    private fun endTarget(target: BusinessReductionTarget): EndedTarget =
        when (target) {
            BusinessReductionTarget.PROVIDER -> endProvider()
            BusinessReductionTarget.PROVIDER_SYSTEM -> endProviderSystem()
            BusinessReductionTarget.PROVIDER_BINDING -> endProviderBinding()
            BusinessReductionTarget.CLIENT_PROFILE -> endClientProfile()
            BusinessReductionTarget.CLIENT_AUDIENCE -> endClientAudience()
            BusinessReductionTarget.CLIENT_REDIRECT -> endClientRedirect()
            BusinessReductionTarget.SERVICE_KEY -> endServiceKey()
            BusinessReductionTarget.ADMISSION_SCOPE -> endAdmissionScope()
            else -> error("Not a registry target: $target")
        }

    private fun endProvider(): EndedTarget {
        val admin = rig.superAdmin()
        val p = rig.createProvider(admin)
        rig.system
            .updateProvider(admin, p.id, ProviderUpdateCommand(p.revision, state = AuthProviderRow.STATE_DISABLED))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        return EndedTarget(
            rowId = p.id,
            transitionId = latestTransitionId(),
            namespace = "system",
            readStateAndRev = { requireNotNull(rig.text("SELECT state || ':' || revision FROM public.auth_providers WHERE id = ?", p.id)) },
            mutateAgain = {
                rig.system
                    .updateProvider(admin, p.id, ProviderUpdateCommand(p.revision + 1, displayName = "Drifted"))
                    .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            },
        )
    }

    private fun endProviderSystem(): EndedTarget {
        val admin = rig.superAdmin()
        val p = rig.createProvider(admin)
        rig.system
            .updateProvider(admin, p.id, ProviderUpdateCommand(p.revision, systemEnabled = false))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        val expr = "CASE WHEN system_enabled THEN 'SYSTEM_ENABLED' ELSE 'SYSTEM_DISABLED' END || ':' || revision"
        return EndedTarget(
            rowId = p.id,
            transitionId = latestTransitionId(),
            namespace = "system",
            readStateAndRev = { requireNotNull(rig.text("SELECT $expr FROM public.auth_providers WHERE id = ?", p.id)) },
            mutateAgain = {
                rig.system
                    .updateProvider(admin, p.id, ProviderUpdateCommand(p.revision + 1, displayName = "DriftedSys"))
                    .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            },
        )
    }

    private fun endProviderBinding(): EndedTarget {
        val op = rig.callers.live(biz.bootstrapAdmin())
        val client = browserClient(op, "pin-pb")
        val binding =
            rig.business
                .createProviderBinding(op, ProviderBindingCreateCmd(RegistryRig.SEEDED_PROVIDER, client.id, "aud-pin-pb", "SSO"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessProviderBindingRow>>()
                .value
        rig.business
            .updateProviderBinding(op, binding.id, ProviderBindingUpdateCmd(binding.revision, state = "DISABLED"))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        return EndedTarget(
            rowId = binding.id,
            transitionId = latestTransitionId(),
            namespace = "business",
            readStateAndRev = {
                requireNotNull(rig.text("SELECT state || ':' || revision FROM business_auth.provider_bindings WHERE id = ?", binding.id))
            },
            mutateAgain = {
                rig.business
                    .revokeProviderBinding(op, binding.id, RevokeByRevisionCmd(binding.revision + 1, "drifted"))
                    .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            },
        )
    }

    private fun endClientProfile(): EndedTarget {
        val op = rig.callers.live(biz.bootstrapAdmin())
        val client = browserClient(op, "pin-cp")
        rig.business
            .updateClient(op, client.id, ClientUpdateCmd(client.revision, state = "DISABLED"))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        return EndedTarget(
            rowId = client.id,
            transitionId = latestTransitionId(),
            namespace = "business",
            readStateAndRev = {
                requireNotNull(rig.text("SELECT state || ':' || revision FROM business_auth.clients WHERE id = ?", client.id))
            },
            mutateAgain = {
                rig.business
                    .revokeClient(op, client.id, RevokeByRevisionCmd(client.revision + 1, "drifted"))
                    .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            },
        )
    }

    private fun endClientAudience(): EndedTarget {
        val op = rig.callers.live(biz.bootstrapAdmin())
        val client = browserClient(op, "pin-ca", audiences = listOf("aud-drop", "aud-keep"))
        val sql = "SELECT id::text FROM business_auth.client_audiences WHERE client_id = ? AND audience = 'aud-drop'"
        val audId = UUID.fromString(requireNotNull(rig.text(sql, client.id)))
        rig.business
            .updateClient(op, client.id, ClientUpdateCmd(client.revision, audiences = listOf("aud-keep")))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        return EndedTarget(
            rowId = audId,
            transitionId = latestTransitionId(),
            namespace = "business",
            readStateAndRev = {
                requireNotNull(rig.text("SELECT state || ':' || revision FROM business_auth.client_audiences WHERE id = ?", audId))
            },
            mutateAgain = {
                rig.business
                    .updateClient(op, client.id, ClientUpdateCmd(client.revision + 1, audiences = listOf("aud-drop", "aud-keep")))
                    .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            },
        )
    }

    private fun endClientRedirect(): EndedTarget {
        val op = rig.callers.live(biz.bootstrapAdmin())
        val drop = "https://pin-cr.test/drop"
        val keep = "https://pin-cr.test/keep"
        val client = browserClient(op, "pin-cr", redirects = listOf(drop, keep))
        val redId =
            UUID.fromString(
                requireNotNull(
                    rig.text("SELECT id::text FROM business_auth.client_redirects WHERE client_id = ? AND exact_uri = ?", client.id, drop),
                ),
            )
        rig.business
            .updateClient(op, client.id, ClientUpdateCmd(client.revision, redirects = listOf(keep)))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        return EndedTarget(
            rowId = redId,
            transitionId = latestTransitionId(),
            namespace = "business",
            readStateAndRev = {
                requireNotNull(rig.text("SELECT state || ':' || revision FROM business_auth.client_redirects WHERE id = ?", redId))
            },
            mutateAgain = {
                rig.business
                    .updateClient(op, client.id, ClientUpdateCmd(client.revision + 1, redirects = listOf(drop, keep)))
                    .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            },
        )
    }

    private fun endServiceKey(): EndedTarget {
        val admin = biz.bootstrapAdmin()
        val op = rig.callers.live(admin)
        val client =
            rig.business
                .createClient(op, ClientCreateCmd("pin-sk", "pin-sk", "confidential", audiences = listOf("aud-pin-sk")))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
                .value.client
        val sp = UUID.randomUUID()
        biz.applied(BusinessAdminCommand.CreatePrincipal(sp, BusinessPrincipalKind.SERVICE, admin), admin)
        val keyPin =
            ServiceKeyPinCmd(
                kid = "k-pin",
                keySource = "public_jwk",
                publicKeyJwkJson = TestJwks.rsa("k-pin"),
                ownerPrincipalId = admin,
                validFrom = Instant.now().minusSeconds(60),
                validUntil = Instant.now().plusSeconds(3600),
            )
        val svc =
            rig.business
                .createService(op, ServiceCreateCmd(client.id, sp, initialKey = keyPin))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ServiceProfileView>>()
                .value
        val keyId = svc.keys.single().id
        rig.business
            .updateService(op, client.id, ServiceUpdateCmd(svc.mapping.revision, retireKeyId = keyId))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        return EndedTarget(
            rowId = keyId,
            transitionId = latestTransitionId(),
            namespace = "business",
            readStateAndRev = {
                requireNotNull(rig.text("SELECT state || ':' || revision FROM business_auth.service_keys WHERE id = ?", keyId))
            },
            mutateAgain = {
                rig.bed.migrator.update("UPDATE business_auth.service_keys SET revision = revision + 1 WHERE id = ?", keyId) shouldBe 1
            },
        )
    }

    private fun endAdmissionScope(): EndedTarget {
        val admin = biz.bootstrapAdmin()
        val op = rig.callers.live(admin)
        val client = browserClient(op, "pin-as")
        val adm =
            rig.business
                .createAdmission(op, AdmissionCreateCmd(client.id, biz.human(admin), "aud-pin-as"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessClientAdmissionRow>>()
                .value
        val scope =
            rig.business
                .createTenantBinding(op, TenantBindingCreateCmd(adm.id, "business"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessAdmissionScopeRow>>()
                .value
        rig.business
            .updateTenantBinding(op, scope.id, TenantBindingUpdateCmd(scope.revision, "DISABLED"))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        return EndedTarget(
            rowId = scope.id,
            transitionId = latestTransitionId(),
            namespace = "business",
            readStateAndRev = {
                requireNotNull(rig.text("SELECT state || ':' || revision FROM business_auth.admission_scopes WHERE id = ?", scope.id))
            },
            mutateAgain = {
                rig.business
                    .revokeTenantBinding(op, scope.id, RevokeByRevisionCmd(scope.revision + 1, "drifted"))
                    .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            },
        )
    }

    private fun browserClient(
        op: co.datapipelines.auth.BusinessBrowserPrincipal,
        code: String,
        redirects: List<String> = listOf("https://$code.test/cb"),
        audiences: List<String> = listOf("aud-$code"),
    ) = rig.business
        .createClient(op, ClientCreateCmd(code, code, "browser", "https://$code.test", redirects = redirects, audiences = audiences))
        .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
        .value.client

    private fun latestTransitionId(): UUID =
        UUID.fromString(
            requireNotNull(rig.text("SELECT transition_id::text FROM public.write_transitions ORDER BY created_at DESC LIMIT 1")),
        )

    private fun transitionView(
        id: UUID,
        namespace: String,
    ): TransitionView =
        TransitionView(
            transitionId = id,
            action = TransitionAction.AUTHORITY_INVALIDATION,
            namespace = namespace,
            callerKind = WriteCallerKind.HUMAN,
            callerId = UUID.randomUUID().toString(),
            clientId = "client",
            subjectId = UUID.randomUUID().toString(),
            actorId = null,
            sid = null,
            scope = if (namespace == "system") WriteScopeKind.SYSTEM else WriteScopeKind.BUSINESS,
            tenantId = null,
            workspaceId = null,
            targetRef = "registry:pin:$id",
            pins = TransitionPins(id.toString(), 1L, id.toString()),
            expectedRevision = 1L,
            pendingRevision = 2L,
            createdAt = Instant.now(),
        )

    private data class EndedTarget(
        val rowId: UUID,
        val transitionId: UUID,
        val namespace: String,
        val readStateAndRev: () -> String,
        val mutateAgain: () -> Unit,
    )

    private companion object {
        val BUSINESS_CORE_TARGETS =
            listOf(
                BusinessReductionTarget.ASSIGNMENT,
                BusinessReductionTarget.PRINCIPAL,
                BusinessReductionTarget.IDENTITY_LINK,
                BusinessReductionTarget.MEMBERSHIP,
                BusinessReductionTarget.CLIENT_ADMISSION,
                BusinessReductionTarget.CLIENT,
            )
        val REGISTRY_TARGETS =
            listOf(
                BusinessReductionTarget.PROVIDER,
                BusinessReductionTarget.PROVIDER_SYSTEM,
                BusinessReductionTarget.PROVIDER_BINDING,
                BusinessReductionTarget.CLIENT_PROFILE,
                BusinessReductionTarget.CLIENT_AUDIENCE,
                BusinessReductionTarget.CLIENT_REDIRECT,
                BusinessReductionTarget.SERVICE_KEY,
                BusinessReductionTarget.ADMISSION_SCOPE,
            )

        /** #1338: the System approval, the System entry and the Business client entry each carry their own revision pin. */
        val ENTRY_TARGETS =
            listOf(
                BusinessReductionTarget.ENTRY_APPROVAL,
                BusinessReductionTarget.SYSTEM_ENTRY,
                BusinessReductionTarget.CLIENT_ENTRY,
            )
    }
}

package co.datapipelines.integration

import co.datapipelines.application.admission.WriteAdmissionDigests
import co.datapipelines.application.registry.EntryWithdrawCommand
import co.datapipelines.application.registry.ProviderUpdateCommand
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.JwtProperties
import co.datapipelines.auth.JwtService
import co.datapipelines.authorization.AuthorityScopeResolution
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.ResolvedTargetScope
import co.datapipelines.authorization.TransitionAction
import co.datapipelines.authorization.TransitionAudience
import co.datapipelines.authorization.TransitionCommand
import co.datapipelines.authorization.TransitionError
import co.datapipelines.authorization.TransitionOutcome
import co.datapipelines.authorization.TransitionPins
import co.datapipelines.authorization.VerifiedTransitionContext
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteScopeKind
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.response.Response
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/** #1338: what a change of the provider's trust does to every entry under it, and who may close a shared approval. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EntryTrustProviderRegistryContractTest {
    private val database by lazy { SharedE2e.scratchDatabase("provider_registry_entry_trust_1338") }
    private val harness by lazy {
        val jwt = JwtService(JwtProperties(secret = SharedApp.jwtSecret), AuthProperties())
        BusinessMetadataContractHarness(database, WriteAdmissionDigests(jwt.deriveSubkey(WriteAdmissionDigests.SUBKEY_LABEL)))
    }

    @BeforeAll
    fun startDatabase() = harness.provisionAndMigrate()

    @Test
    fun `renaming a provider advances management revision and preserves both replicas' entry pins`() {
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("et-rename")
            val business = lineage(provider.id, "et-rename-1")
            val system = systemEntry(provider.id, provider.revision)
            val expected = List(ANSWERS) { RESOLVED }
            listOf(r1, r2).forEach { entryTrustAnswers(business, system, it) shouldBe expected }

            bootProviderRegistryHttpFixture(database).use { app ->
                val port = app.environment.getRequiredProperty("local.server.port").toInt()
                val renamed = putProvider(port, provider.id, """{"expected_revision":${provider.revision},"display_name":"Renamed"}""")
                renamed.statusCode() shouldBe 200
                renamed.jsonPath().getLong("data.revision") shouldBe provider.revision + 1
                listOf(r2, r1).forEach { entryTrustAnswers(business, system, it) shouldBe expected }
            }
        }
    }

    private fun RegistryDeployment.putProvider(
        port: Int,
        providerId: UUID,
        body: String,
    ): Response {
        val session =
            E2eSession.jwt(
                SharedApp.jwtSecret,
                superAdmin.userId.toString(),
                superAdmin.email,
                workspace = null,
                seedAuthenticator = false,
            )
        return given()
            .port(port)
            .cookie(E2eSession.COOKIE, session)
            .cookie(E2eSession.CSRF_COOKIE, E2eSession.CSRF_TOKEN)
            .header(E2eSession.CSRF_HEADER, E2eSession.CSRF_TOKEN)
            .header("Origin", "http://localhost:$port")
            .contentType(ContentType.JSON)
            .accept(ContentType.JSON)
            .body(body)
            .put("/api/system/v1/admin/auth/providers/$providerId")
    }

    @Test
    fun `disable closes shared trust once and reenable keeps the old entry pins superseded`() {
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("et-trust")
            val business = lineage(provider.id, "et-trust-1")
            val system = systemEntry(provider.id, provider.revision)
            settleLineageWrite(admitLineage(business, r1), r1)
            val open = fence(business.upstreamFence)
            listOf(r1, r2).forEach { entryTrustAnswers(business, system, it) shouldBe List(ANSWERS) { RESOLVED } }

            // Disable advances the entry trust revision and closes the upstream fence.
            val replaced =
                r1.systemService
                    .updateProvider(
                        superAdmin,
                        provider.id,
                        ProviderUpdateCommand(provider.revision, state = "DISABLED"),
                    ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            replaced.status shouldBe RegistryCommandOutcome.HTTP_OK

            count("public.write_transitions") shouldBe 1L
            fence(business.upstreamFence) shouldBe ContractFenceRead(requireNotNull(open.epoch) + 1, closed = true)
            // The client registry finds no usable provider binding before it asks for the entry.
            val inactive = listOf("provider_binding_required") + List(ANSWERS - 1) { "provider_inactive" }
            listOf(r1, r2).forEach { entryTrustAnswers(business, system, it) shouldBe inactive }

            r2.systemService
                .updateProvider(superAdmin, provider.id, ProviderUpdateCommand(provider.revision + 1, state = "ACTIVE"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            listOf(r1, r2).forEach { entryTrustAnswers(business, system, it) shouldBe List(ANSWERS) { SUPERSEDED } }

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
    fun `provider PUT refuses replacing a client ID while a live approval has no binding`() {
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("et-put")
            val approval = approveSystem(provider.id, provider.revision)
            bootProviderRegistryHttpFixture(database).use { app ->
                app.getBean(WriteAdmissionDigests::class.java).keyPinHex() shouldBe harness.digests.keyPinHex()
                val port = app.environment.getRequiredProperty("local.server.port").toInt()
                val before = replacementEffects(provider.id)
                val body = """{"expected_revision":${provider.revision},"client_id":"et-put-next"}"""

                val refused = putProvider(port, provider.id, body)
                refused.statusCode() shouldBe HTTP_CONFLICT
                refused.jsonPath().getString("error.code") shouldBe "resource.conflict"
                refused.jsonPath().getString("error.details.reason") shouldBe WITHDRAW_FIRST
                replacementEffects(provider.id) shouldBe before

                val withdraw =
                    EntryWithdrawCommand(provider.revision, approval.approvalId, approval.approvalRevision, "Replace", "et-put-w")
                r2.systemService.withdrawEntry(superAdmin, provider.id, withdraw).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
                val accepted = putProvider(port, provider.id, body)
                withClue(accepted.asString()) { accepted.statusCode() shouldBe 200 }
                val replaced = requireNotNull(r2.providerRepo.findProviderById(provider.id))
                replaced.clientId shouldBe "et-put-next"
                replaced.trustRevision shouldBe approval.providerRevision + 1
            }
        }
    }

    @Test
    fun `an old approval still blocks replacement when the provider is already disabled`() {
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("et-closed")
            val business = lineage(provider.id, "et-closed-b")
            val disabled =
                r1.systemService
                    .updateProvider(superAdmin, provider.id, ProviderUpdateCommand(provider.revision, state = "DISABLED"))
                    .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            disabled.status shouldBe RegistryCommandOutcome.HTTP_OK
            val closed = fence(business.upstreamFence)
            closed.closed shouldBe true
            val before = replacementEffects(provider.id)
            val command = ProviderUpdateCommand(provider.revision + 1, clientId = "et-closed-next", idempotencyKey = "et-closed-1")

            r2.systemService.updateProvider(superAdmin, provider.id, command).shouldBeRefused(HTTP_CONFLICT, WITHDRAW_FIRST)
            replacementEffects(provider.id) shouldBe before

            val withdraw = business.withdrawCommand()
            withdraw.expectedProviderRevision shouldBe provider.revision + 1
            r2.systemService.withdrawEntry(superAdmin, provider.id, withdraw).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            val lastTrust = requireNotNull(r2.providerRepo.findProviderById(provider.id)).trustRevision
            val fresh = command.copy(idempotencyKey = "et-closed-2")
            r1.systemService.updateProvider(superAdmin, provider.id, fresh).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            val replaced = requireNotNull(r2.providerRepo.findProviderById(provider.id))
            replaced.state shouldBe "DISABLED"
            replaced.trustRevision shouldBe lastTrust + 1
            fence(business.upstreamFence) shouldBe closed
            r2.systemService.updateProvider(superAdmin, provider.id, fresh).shouldBeInstanceOf<RegistryCommandOutcome.Replayed>()
            r1.systemService.withdrawEntry(superAdmin, provider.id, withdraw).shouldBeInstanceOf<RegistryCommandOutcome.Replayed>()
            requireNotNull(r2.providerRepo.findProviderById(provider.id)) shouldBe replaced
            r1.systemService
                .updateProvider(superAdmin, provider.id, ProviderUpdateCommand(replaced.revision, state = "ACTIVE"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            fence(business.upstreamFence) shouldBe ContractFenceRead(requireNotNull(closed.epoch) + 1L, closed = false)
            business.recheckOn(r2) shouldBe "entry_approval_withdrawn"
        }
    }

    private fun RegistryDeployment.replacementEffects(providerId: UUID): List<Any?> =
        listOf(r2.providerRepo.findProviderById(providerId), r2.providerRepo.readRegistryState()) +
            listOf(
                "public.auth_provider_namespaces",
                "public.auth_provider_versions",
                "public.auth_entry_approvals",
                "public.auth_system_entries",
                "business_auth.client_entries",
                "public.auth_registry_commands",
                "public.write_transitions",
                "public.write_transition_fences",
                "public.write_fences",
            ).map { table -> harness.migrator.queryForList("SELECT t::text FROM $table t ORDER BY 1", String::class.java) }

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

    private companion object {
        const val HTTP_FORBIDDEN = 403
        const val HTTP_CONFLICT = 409
        const val WITHDRAW_FIRST = "entry_approvals_must_be_withdrawn"
        const val ANSWERS = 4
        const val SUPERSEDED = "entry_trust_superseded"
    }
}

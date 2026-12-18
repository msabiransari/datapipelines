package co.datapipelines.application.registry

import co.datapipelines.application.business.RecordedStatement
import co.datapipelines.auth.AuthProviderRow
import co.datapipelines.auth.business.BusinessAdmissionScopeRow
import co.datapipelines.auth.business.BusinessClientAdmissionRow
import co.datapipelines.auth.business.BusinessProviderBindingRow
import co.datapipelines.authorization.AuthorityKind
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessPrincipalKind
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.TransitionAction
import co.datapipelines.authorization.TransitionAudience
import co.datapipelines.authorization.TransitionCommand
import co.datapipelines.authorization.TransitionOutcome
import co.datapipelines.authorization.TransitionPins
import co.datapipelines.authorization.VerifiedTransitionContext
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteFenceTargets
import co.datapipelines.authorization.WriteScopeKind
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Single-replica A1 proofs on real PostgreSQL (#1293 round 4): A1 b (eight Business rows on inactive runtime),
 * A1 m (Business off touches no business_auth table), A1 n (metadata refresh runs before locking the registry),
 * A1 o (lock order across System/Business reductions and createProviderBinding), and A1 p (unowned authority).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RegistrySingleReplicaA1IntegrationTest {
    private val rig = RegistryRig()
    private val biz = rig.biz

    @BeforeEach
    fun reset() = rig.reset()

    @AfterAll
    fun close() = rig.close()

    @Test
    fun `A1 b - inactive runtime refuses every Business row of R2-D4 without changing rows, fences or revisions`() {
        val cases = buildInactiveCases()
        cases.map(InactiveCase::name) shouldContainExactly BUSINESS_CLOSURE_ROWS
        cases.forEach { case ->
            val snapshot = rowSnapshot(case.table, case.stateColumn, case.rowId)
            val fences = rig.count("public.write_fences")
            val transitions = rig.count("public.write_transitions")
            val authRev = biz.revision()
            val refused = case.invoke().shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
            refused.status shouldBe HTTP_UNAVAILABLE
            refused.reason shouldBe UNAVAILABLE
            rowSnapshot(case.table, case.stateColumn, case.rowId) shouldBe snapshot
            rig.count("public.write_fences") shouldBe fences
            rig.count("public.write_transitions") shouldBe transitions
            biz.revision() shouldBe authRev
        }
    }

    private fun buildInactiveCases(): List<InactiveCase> {
        val admin = biz.bootstrapAdmin()
        val op = rig.callers.live(admin)
        val browser = createBrowser(op, "a1b-web", listOf("https://a1b-web.test/a", "https://a1b-web.test/b"), listOf("aud-1", "aud-2"))
        val binding =
            rig.business
                .createProviderBinding(op, ProviderBindingCreateCmd(RegistryRig.SEEDED_PROVIDER, browser.id, "aud-1", "SSO"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessProviderBindingRow>>()
                .value
        val conf = createConfidential(op, "a1b-svc")
        val svcPrincipal = UUID.randomUUID()
        biz.applied(BusinessAdminCommand.CreatePrincipal(svcPrincipal, BusinessPrincipalKind.SERVICE, admin), admin)
        val service =
            rig.business
                .createService(op, ServiceCreateCmd(conf.id, svcPrincipal, initialKey = serviceKey(admin, "k-retire")))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ServiceProfileView>>()
                .value
        val keyId = service.keys.single().id
        val admission =
            rig.business
                .createAdmission(op, AdmissionCreateCmd(browser.id, biz.human(admin), "aud-1"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessClientAdmissionRow>>()
                .value
        val scope =
            rig.business
                .createTenantBinding(op, TenantBindingCreateCmd(admission.id, "business"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessAdmissionScopeRow>>()
                .value
        val audienceId = rowUuid("business_auth.client_audiences", "client_id = ? AND audience = ?", browser.id, "aud-2")
        val redirectId = rowUuid("business_auth.client_redirects", "client_id = ? AND exact_uri = ?", browser.id, "https://a1b-web.test/b")
        return listOf(
            InactiveCase("provider_binding", "business_auth.provider_bindings", binding.id, "state") {
                rig.inactiveBusiness.updateProviderBinding(op, binding.id, ProviderBindingUpdateCmd(binding.revision, state = "DISABLED"))
            },
            InactiveCase("client", "business_auth.clients", browser.id, "state") {
                rig.inactiveBusiness.updateClient(op, browser.id, ClientUpdateCmd(browser.revision, state = "DISABLED"))
            },
            InactiveCase("client_audience", "business_auth.client_audiences", audienceId, "state") {
                rig.inactiveBusiness.updateClient(op, browser.id, ClientUpdateCmd(browser.revision, audiences = listOf("aud-1")))
            },
            InactiveCase("client_redirect", "business_auth.client_redirects", redirectId, "state") {
                rig.inactiveBusiness.updateClient(
                    op,
                    browser.id,
                    ClientUpdateCmd(browser.revision, redirects = listOf("https://a1b-web.test/a")),
                )
            },
            InactiveCase("service", "business_auth.clients", conf.id, "state") {
                rig.inactiveBusiness.revokeService(op, conf.id, RevokeByRevisionCmd(service.mapping.revision, "gone"))
            },
            InactiveCase("service_key", "business_auth.service_keys", keyId, "state") {
                rig.inactiveBusiness.updateService(op, conf.id, ServiceUpdateCmd(service.mapping.revision, retireKeyId = keyId))
            },
            InactiveCase("client_admission", "business_auth.client_admissions", admission.id, "status") {
                rig.inactiveBusiness.updateAdmission(op, admission.id, AdmissionUpdateCmd(admission.revision, "DISABLED"))
            },
            InactiveCase("admission_scope", "business_auth.admission_scopes", scope.id, "state") {
                rig.inactiveBusiness.updateTenantBinding(op, scope.id, TenantBindingUpdateCmd(scope.revision, "DISABLED"))
            },
        )
    }

    @Test
    fun `A1 m - revoking a provider with Business off closes the shared fence and touches no business_auth table`() {
        val admin = rig.superAdmin()
        rig.bed.withSystemAuthority(eligibility = { it }) { systemOnly ->
            val system = rig.systemOver(systemOnly)
            val provider =
                system
                    .createProvider(
                        admin,
                        ProviderCreateCommand(
                            registrationId = "a1m",
                            protocol = AuthProviderRow.PROTOCOL_OIDC,
                            displayName = "A1m",
                            issuerUri = "${rig.issuerBase}/corp",
                            clientId = "c",
                        ),
                    ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
                    .value
            val sql =
                rig.bed.dataSource.record {
                    system
                        .revokeProvider(admin, provider.id, ProviderRevokeCommand(provider.revision, "decommissioned"))
                        .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
                }
            rig.fence(WriteFenceTargets.upstreamAuthority("shared", provider.id.toString())).closed shouldBe true
            sql.any { "write_fences" in it.sql.lowercase() }.shouldBeTrue()
            sql.none { "business_auth" in it.sql.lowercase() }.shouldBeTrue()
        }
    }

    @Test
    fun `A1 n - restore with metadata refresh fetches before locking the registry and leaves fence closed on failure`() {
        val admin = rig.superAdmin()
        val provider = rig.createProvider(admin)
        val disabled =
            rig.system
                .updateProvider(admin, provider.id, ProviderUpdateCommand(provider.revision, state = AuthProviderRow.STATE_DISABLED))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
                .value
        val fenceBefore = rig.fence(WriteFenceTargets.upstreamAuthority("shared", provider.id.toString()))
        val rowBefore = rig.providerRow(provider.id)
        val commandsBefore = rig.count("public.auth_registry_commands")
        val auditsBefore = rig.count("public.auth_registry_audit", "provider_id = ?", provider.id)
        val requestArrived = CountDownLatch(1)
        rig.issuerFails.set(true)
        rig.onIssuerRequest = { requestArrived.countDown() }

        val outcome =
            rig.bed.migratorConnection().use { holder ->
                holder.autoCommit = false
                holder.createStatement().use { st ->
                    st.executeQuery("SELECT singleton_key FROM public.auth_registry_state FOR UPDATE").use { it.next().shouldBeTrue() }
                }
                val future =
                    CompletableFuture.supplyAsync {
                        rig.system.updateProvider(
                            admin,
                            provider.id,
                            ProviderUpdateCommand(
                                expectedRevision = disabled.revision,
                                state = AuthProviderRow.STATE_ACTIVE,
                                refreshMetadata = true,
                                idempotencyKey = "a1n-refresh-fail",
                            ),
                        )
                    }
                requestArrived.await(WAIT_SECONDS, TimeUnit.SECONDS).shouldBeTrue()
                holder.rollback()
                future.get(WAIT_SECONDS, TimeUnit.SECONDS)
            }

        val refused = outcome.shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
        refused.status shouldBe HTTP_CONFLICT
        refused.reason shouldBe "metadata_fetch_failed"
        rig.fence(WriteFenceTargets.upstreamAuthority("shared", provider.id.toString())) shouldBe fenceBefore
        fenceBefore.closed shouldBe true
        rig.providerRow(provider.id) shouldBe rowBefore
        rig.count("public.auth_registry_commands") shouldBe commandsBefore
        rig.count("public.auth_registry_audit", "provider_id = ?", provider.id) shouldBe auditsBefore + 1L
    }

    @Test
    fun `A1 o - reducing commands and createProviderBinding follow the global lock order`() {
        val admin = rig.superAdmin()
        val provider = rig.createProvider(admin)
        val systemSql =
            rig.bed.dataSource.record {
                rig.system
                    .updateProvider(admin, provider.id, ProviderUpdateCommand(provider.revision, state = AuthProviderRow.STATE_DISABLED))
                    .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            }
        assertOrder(
            systemSql,
            listOf(
                { "pg_advisory_xact_lock" in it },
                { "from write_fences" in it && "for update" in it },
                { "from public.auth_registry_state" in it && "for update" in it },
                { "from public.users" in it && "for share" in it },
                { "from public.auth_providers" in it && "for update" in it },
            ),
        )

        val bizAdmin = biz.bootstrapAdmin()
        val op = rig.callers.live(bizAdmin)
        val browser = createBrowser(op, "a1o-web", listOf("https://a1o-web.test/cb"), listOf("aud-a1o"))
        val createSql =
            rig.bed.dataSource.record {
                rig.business
                    .createProviderBinding(op, ProviderBindingCreateCmd(RegistryRig.SEEDED_PROVIDER, browser.id, "aud-a1o", "SSO"))
                    .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            }
        assertOrder(
            createSql,
            listOf(
                { "from business_auth.installation" in it && "for update" in it },
                { "from public.auth_providers" in it && "for share" in it },
            ),
        )

        val disableSql =
            rig.bed.dataSource.record {
                rig.business
                    .updateClient(op, browser.id, ClientUpdateCmd(browser.revision, state = "DISABLED"))
                    .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            }
        assertOrder(
            disableSql,
            listOf(
                { "pg_advisory_xact_lock" in it },
                { "from write_fences" in it && "for update" in it },
                { "from business_auth.installation" in it && "for update" in it },
                { "from business_auth.principals" in it },
                { "from business_auth.assignments" in it },
                { "from business_auth.clients" in it && "for update" in it },
            ),
        )
    }

    @Test
    fun `A1 p - composite adapters reject an unowned authority with target_out_of_scope and write no fence`() {
        val fencesBefore = rig.count("public.write_fences")
        val targetId = UUID.randomUUID().toString()
        val callerId = UUID.randomUUID().toString()
        val unowned = ClosureScope.Authority("system", AuthorityKind.GRANT, targetId)
        val outcome =
            rig.bed.recovery.transitions.begin(
                TransitionCommand(
                    action = TransitionAction.AUTHORITY_INVALIDATION,
                    retryId = "a1p-$targetId",
                    closure = unowned,
                    expectedRevision = 1L,
                    targetRef = "foreign:$targetId",
                    pins = TransitionPins(targetId, 1L, targetId),
                ),
                VerifiedTransitionContext(
                    audience = TransitionAudience.SYSTEM,
                    callerKind = WriteCallerKind.HUMAN,
                    callerId = callerId,
                    clientId = "system-admin",
                    subjectId = callerId,
                    actorId = null,
                    sid = null,
                    namespace = "system",
                    scope = WriteScopeKind.SYSTEM,
                    tenantId = null,
                    workspaceId = null,
                    activeTargetRef = "system:administration",
                    activeRevision = 1L,
                    verifiedProofDigest = Digest32.fromHex(RegistryDigests.sha256Hex("a1p:$targetId")),
                ),
            )
        val rejected = outcome.shouldBeInstanceOf<TransitionOutcome.Rejected>()
        rejected.reason shouldBe "target_out_of_scope"
        rig.count("public.write_fences") shouldBe fencesBefore
    }

    private fun assertOrder(
        statements: List<RecordedStatement>,
        predicates: List<(String) -> Boolean>,
    ) {
        val normalized = statements.map { it.sql.lowercase().replace(Regex("\\s+"), " ") }
        var previous = -1
        predicates.forEach { predicate ->
            val idx = ((previous + 1) until normalized.size).firstOrNull { predicate(normalized[it]) } ?: -1
            idx shouldBeGreaterThanOrEqual 0
            if (previous >= 0) previous shouldBeLessThan idx
            previous = idx
        }
    }

    private fun createBrowser(
        op: co.datapipelines.auth.BusinessBrowserPrincipal,
        code: String,
        redirects: List<String>,
        audiences: List<String>,
    ) = rig.business
        .createClient(op, ClientCreateCmd(code, code, "browser", "https://$code.test", redirects = redirects, audiences = audiences))
        .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
        .value.client

    private fun createConfidential(
        op: co.datapipelines.auth.BusinessBrowserPrincipal,
        code: String,
    ) = rig.business
        .createClient(op, ClientCreateCmd(code, code, "confidential", audiences = listOf("aud-$code")))
        .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
        .value.client

    private fun serviceKey(
        owner: UUID,
        kid: String,
    ) = ServiceKeyPinCmd(
        kid = kid,
        keySource = "public_jwk",
        publicKeyJwkJson = """{"kty":"RSA","kid":"$kid","n":"AQAB","e":"AQAB"}""",
        ownerPrincipalId = owner,
        validFrom = Instant.now().minusSeconds(60),
        validUntil = Instant.now().plusSeconds(3600),
    )

    private fun rowUuid(
        table: String,
        where: String,
        vararg args: Any,
    ): UUID = UUID.fromString(requireNotNull(rig.text("SELECT id::text FROM $table WHERE $where", *args)))

    private fun rowSnapshot(
        table: String,
        stateColumn: String,
        id: UUID,
    ): String = requireNotNull(rig.text("SELECT $stateColumn || '|' || revision || '|' || updated_at FROM $table WHERE id = ?", id))

    private data class InactiveCase(
        val name: String,
        val table: String,
        val rowId: UUID,
        val stateColumn: String,
        val invoke: () -> RegistryCommandOutcome<*>,
    )

    private companion object {
        const val HTTP_CONFLICT = 409
        const val HTTP_UNAVAILABLE = 503
        const val UNAVAILABLE = "transition_runtime_unavailable"
        const val WAIT_SECONDS = 10L
        val BUSINESS_CLOSURE_ROWS =
            listOf(
                "provider_binding",
                "client",
                "client_audience",
                "client_redirect",
                "service",
                "service_key",
                "client_admission",
                "admission_scope",
            )
    }
}

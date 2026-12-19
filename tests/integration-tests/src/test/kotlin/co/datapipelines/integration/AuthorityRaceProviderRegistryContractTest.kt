package co.datapipelines.integration

import co.datapipelines.application.registry.ClientCreateCmd
import co.datapipelines.application.registry.ClientUpdateCmd
import co.datapipelines.application.registry.ProviderUpdateCommand
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.application.registry.RegistryIdentityKeys
import co.datapipelines.auth.BusinessRequestAuthorizer
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessAdminOutcome
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessSeedPins
import co.datapipelines.authorization.WriteFenceTargets
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.sql.DriverManager
import java.util.UUID

/**
 * Two-replica authority-revocation and duplicate-command races (#1293 round 4: A2 a, A2 b, A2 h, A3 h).
 * Every race runs through [RegistryDeployment.race] and asserts `wait_event_type=Lock` from the autocommit observer.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AuthorityRaceProviderRegistryContractTest {
    private val database by lazy { SharedE2e.scratchDatabase("provider_registry_auth_races_1293") }
    private val harness by lazy { BusinessMetadataContractHarness(database) }

    @BeforeAll
    fun startDatabase() = harness.provisionAndMigrate()

    @Test
    fun `A2 a - client create waiting behind grant revocation is refused 403 with no row, no receipt and DENIED audit`() {
        RegistryDeployment.withDeployment(harness) {
            val (grantId, baseCaller) = businessCallerHolding(BusinessSeedPins.CLIENTS_MANAGE_ID)
            // Populate grantedPermissions as the interceptor would; the service must decide from locked stored rows.
            val c = baseCaller.copy(grantedPermissions = setOf(BusinessSeedPins.CLIENTS_MANAGE_CODE))
            val createCmd =
                ClientCreateCmd(
                    code = "a2a-raced",
                    displayName = "Raced",
                    kind = "confidential",
                    audiences = listOf("aud-a2a"),
                    idempotencyKey = "a2a-key",
                )
            val revokeCmd = BusinessAdminCommand.RevokeAssignment(grantId, BusinessScope.BUSINESS, 2L, "revoked")
            val (revoked, created) =
                race(
                    RegistryDeployment.LOCK_INSTALLATION,
                    first = { biz.send(revokeCmd, ContractSender(admin)) },
                    second = { r2.businessService.createClient(c, createCmd) },
                )

            val revApplied = revoked.shouldBeInstanceOf<BusinessAdminOutcome.Applied>()
            val refused = created.shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
            refused.status shouldBe HTTP_FORBIDDEN
            refused.code shouldBe BusinessRequestAuthorizer.CODE_NOT_ALLOWED
            count("business_auth.clients", "code = ?", "a2a-raced") shouldBe 0L
            val identityKey =
                RegistryIdentityKeys.business(
                    c.subjectPrincipalId,
                    c.clientId,
                    c.scopeKind,
                    c.tenantId,
                    "client.create",
                    null,
                    "a2a-key",
                )
            count("business_auth.command_receipts", "command_identity_key = ?", identityKey) shouldBe 0L
            biz.revision() shouldBe revApplied.receipt.resultingRevision
            harness.migrator.queryForList(
                "SELECT outcome FROM business_auth.audit_events WHERE correlation_id = ? AND action = 'client.create'",
                String::class.java,
                c.correlationId,
            ) shouldBe listOf("DENIED")
        }
    }

    @Test
    fun `A2 b - client disable waiting behind grant revocation is refused 403 with no transition and unchanged fence`() {
        RegistryDeployment.withDeployment(harness) {
            val target = createBrowserClient("a2b-target").client
            val clientFence = WriteFenceTargets.client(RegistryDeployment.NS, target.id.toString())
            r1.baseReplica.admissionStore.provisionFences(listOf(harness.digests.fenceKey(clientFence)))
            val fenceBefore = fence(clientFence)
            val (grantId, baseCaller) = businessCallerHolding(BusinessSeedPins.CLIENTS_MANAGE_ID)
            val c = baseCaller.copy(grantedPermissions = setOf(BusinessSeedPins.CLIENTS_MANAGE_CODE))
            val revokeCmd = BusinessAdminCommand.RevokeAssignment(grantId, BusinessScope.BUSINESS, 2L, "revoked")
            val disableCmd = ClientUpdateCmd(target.revision, state = "DISABLED", idempotencyKey = "a2b-dis")

            val (revoked, disabled) =
                race(
                    RegistryDeployment.LOCK_INSTALLATION,
                    first = { biz.send(revokeCmd, ContractSender(admin)) },
                    second = { r2.businessService.updateClient(c, target.id, disableCmd) },
                )

            revoked.shouldBeInstanceOf<BusinessAdminOutcome.Applied>()
            disabled.shouldBeInstanceOf<RegistryCommandOutcome.Rejected>().status shouldBe HTTP_FORBIDDEN
            count("public.write_transitions", "authority_id = ?", target.id.toString()) shouldBe 0L
            fence(clientFence) shouldBe fenceBefore
        }
    }

    @Test
    fun `A2 h - System provider update waiting behind super-admin demotion answers 403 auth role_required`() {
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("a2h-demote")
            val rowBefore = providerRow(provider.id)
            val commandsBefore = count("public.auth_registry_commands")
            val updateCmd = ProviderUpdateCommand(provider.revision, displayName = "DemotedEdit", idempotencyKey = "a2h-demote")

            val (_, updateOutcome) =
                race(
                    RegistryDeployment.LOCK_SYSTEM_STATE,
                    first = { mutateUnderSystemLock("UPDATE public.users SET is_admin = FALSE WHERE id = ?", superAdmin.userId) },
                    second = { r2.systemService.updateProvider(superAdmin, provider.id, updateCmd) },
                )

            val refused = updateOutcome.shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
            refused.status shouldBe HTTP_FORBIDDEN
            refused.code shouldBe "auth.role_required"
            providerRow(provider.id) shouldBe rowBefore
            count("public.auth_registry_commands") shouldBe commandsBefore
        }
    }

    @Test
    fun `A2 h - System provider update waiting behind MFA epoch advance answers 401 auth mfa_required`() {
        RegistryDeployment.withDeployment(harness) {
            val provider = createProvider("a2h-mfa")
            val rowBefore = providerRow(provider.id)
            val commandsBefore = count("public.auth_registry_commands")
            val updateCmd = ProviderUpdateCommand(provider.revision, displayName = "StaleMfaEdit", idempotencyKey = "a2h-mfa")

            val (_, updateOutcome) =
                race(
                    RegistryDeployment.LOCK_SYSTEM_STATE,
                    first = {
                        mutateUnderSystemLock(
                            "UPDATE public.member_authenticators SET epoch = epoch + 1 WHERE member_id = ?",
                            superAdmin.userId,
                        )
                    },
                    second = { r2.systemService.updateProvider(superAdmin, provider.id, updateCmd) },
                )

            val refused = updateOutcome.shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
            refused.status shouldBe HTTP_UNAUTHORIZED
            refused.code shouldBe "auth.mfa_required"
            providerRow(provider.id) shouldBe rowBefore
            count("public.auth_registry_commands") shouldBe commandsBefore
        }
    }

    @Test
    fun `A3 h - two replicas sending the same caller, key and body apply once and replay the second`() {
        RegistryDeployment.withDeployment(harness) {
            val target = createBrowserClient("a3h-dup").client
            val key = "a3h-same-key"
            val cmd = ClientUpdateCmd(target.revision, displayName = "RenamedOnce", idempotencyKey = key)

            val (firstOutcome, secondOutcome) =
                race(
                    RegistryDeployment.LOCK_INSTALLATION,
                    first = { r1.businessService.updateClient(caller, target.id, cmd) },
                    second = { r2.businessService.updateClient(caller, target.id, cmd) },
                )

            firstOutcome.shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            val replayed = secondOutcome.shouldBeInstanceOf<RegistryCommandOutcome.Replayed>()
            replayed.state shouldBe "APPLIED"
            replayed.status shouldBe RegistryCommandOutcome.HTTP_OK
            biz.text("SELECT revision::text FROM business_auth.clients WHERE id = ?", target.id) shouldBe (target.revision + 1).toString()
            val identityKey =
                RegistryIdentityKeys.business(
                    caller.subjectPrincipalId,
                    caller.clientId,
                    caller.scopeKind,
                    caller.tenantId,
                    "client.update",
                    target.id.toString(),
                    key,
                )
            count("business_auth.command_receipts", "command_identity_key = ?", identityKey) shouldBe 1L
        }
    }

    private fun mutateUnderSystemLock(
        updateSql: String,
        id: UUID,
    ) {
        DriverManager.getConnection(database.jdbcUrl, MetadataLogins.MIGRATOR, database.password).use { conn ->
            conn.autoCommit = false
            conn.prepareStatement(RegistryDeployment.LOCK_SYSTEM_STATE).use { it.executeQuery().close() }
            conn.prepareStatement(updateSql).use { st ->
                st.setObject(1, id)
                st.executeUpdate() shouldBe 1
            }
            conn.commit()
        }
    }

    private fun RegistryDeployment.providerRow(id: UUID): String =
        requireNotNull(biz.text("SELECT state || '|' || display_name || '|' || revision FROM public.auth_providers WHERE id = ?", id))

    private companion object {
        const val HTTP_UNAUTHORIZED = 401
        const val HTTP_FORBIDDEN = 403
    }
}

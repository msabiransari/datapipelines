package co.datapipelines.application.business

import co.datapipelines.auth.business.BusinessAssignmentRow
import co.datapipelines.auth.business.BusinessClientAdmissionRow
import co.datapipelines.auth.business.BusinessClientRow
import co.datapipelines.auth.business.BusinessCommandReceiptRow
import co.datapipelines.auth.business.BusinessCustomRoleRepository
import co.datapipelines.auth.business.BusinessCustomRoleRow
import co.datapipelines.auth.business.BusinessCustomRoleVersionRow
import co.datapipelines.auth.business.BusinessDatasourceBindingRow
import co.datapipelines.auth.business.BusinessDefinitionRepository
import co.datapipelines.auth.business.BusinessGrantLookupRow
import co.datapipelines.auth.business.BusinessGrantRepository
import co.datapipelines.auth.business.BusinessIdentityLinkRow
import co.datapipelines.auth.business.BusinessIdentityRepository
import co.datapipelines.auth.business.BusinessInstallationRepository
import co.datapipelines.auth.business.BusinessInstallationRow
import co.datapipelines.auth.business.BusinessMembershipRow
import co.datapipelines.auth.business.BusinessPermissionPinDetail
import co.datapipelines.auth.business.BusinessPrincipalRow
import co.datapipelines.auth.business.BusinessSeedConstants
import co.datapipelines.auth.business.BusinessSessionRow
import co.datapipelines.auth.business.BusinessTenantRow
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessAdminOutcome
import co.datapipelines.authorization.BusinessAdminProof
import co.datapipelines.authorization.BusinessCustomRoleStatus
import co.datapipelines.authorization.BusinessDefinitionKind
import co.datapipelines.authorization.BusinessDefinitionStatus
import co.datapipelines.authorization.BusinessDirectoryLookupResult
import co.datapipelines.authorization.BusinessDomainOccupancy
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessGrantResolution
import co.datapipelines.authorization.BusinessGrantResolveRequest
import co.datapipelines.authorization.BusinessMembershipStatus
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessSeedPins
import co.datapipelines.authorization.BusinessTenantStatus
import co.datapipelines.authorization.PermissionVersionPin
import co.datapipelines.authorization.ValidityInterval
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/**
 * Fast unit tests covering [BusinessAdminExecutor], [BusinessAdminIdentityOps], [BusinessAdminGrantOps],
 * and [JdbcBusinessDirectory] / [JdbcBusinessGrantStore] branches (#1292).
 */
class BusinessAdminAndPortsUnitTest {
    private val now = Instant.parse("2026-08-01T12:00:00Z")
    private val adminId = UUID.randomUUID()
    private val principalId = UUID.randomUUID()
    private val clientId = UUID.randomUUID()
    private val tenantId = UUID.randomUUID()
    private val assignId = UUID.randomUUID()
    private val roleId = UUID.randomUUID()
    private val installEnabled =
        BusinessInstallationRow(
            singletonKey = 1,
            installationId = UUID.randomUUID(),
            restoreEpoch = 1L,
            authorizationRevision = 5L,
            multiTenantEnabled = true,
            defaultTenantId = BusinessSeedConstants.DEFAULT_TENANT_ID,
            setupCompleted = true,
            setupCompletedAt = now,
            serviceState = "ENABLED",
            updatedAt = now,
        )

    @Test
    fun `BusinessAdminExecutor covers pending transitions, settlement, disabled service, and stale revision`() {
        val installRepo = mockk<BusinessInstallationRepository>(relaxed = true)
        val identityRepo = mockk<BusinessIdentityRepository>(relaxed = true)
        val defRepo = mockk<BusinessDefinitionRepository>(relaxed = true)
        val customRepo = mockk<BusinessCustomRoleRepository>(relaxed = true)
        val grantRepo = mockk<BusinessGrantRepository>(relaxed = true)
        val exec = BusinessAdminExecutor(installRepo, identityRepo, defRepo, customRepo, grantRepo)
        val cmd = BusinessAdminCommand.SetTenantStatus(tenantId, BusinessTenantStatus.DISABLED)
        val proof = adminProof()
        val tid = UUID.randomUUID()
        val receipt = pendingReceipt(cmd, proof, tid)

        every { installRepo.lockInstallationForUpdate() } returns installEnabled
        every { installRepo.currentDbTime() } returns now
        every { installRepo.findCommandReceiptForUpdate(any()) } returns null
        every {
            installRepo.insertCommandReceipt(
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
            )
        } returns receipt

        val pending = exec.recordPendingTransition(cmd, proof, tid)
        pending.transitionId shouldBe tid
        pending.receipt.replayed shouldBe false

        every { installRepo.findCommandReceiptForUpdate(any()) } returns receipt
        exec
            .apply(cmd, 5L, proof)
            .shouldBeInstanceOf<BusinessAdminOutcome.Pending>()
            .receipt.replayed shouldBe true

        every { installRepo.findCommandReceiptByTransitionForUpdate(tid) } returns null
        exec.settleTransitionReceipt(tid, "APPLIED", "ref", 6L) shouldBe 0
        every { installRepo.findCommandReceiptByTransitionForUpdate(tid) } returns receipt
        every { installRepo.settleCommandReceipt(receipt.id, "APPLIED", "ref", 6L) } returns 1
        exec.settleTransitionReceipt(tid, "APPLIED", "ref", 6L) shouldBe 1

        every { installRepo.findCommandReceiptForUpdate(any()) } returns null
        every { installRepo.lockInstallationForUpdate() } returns installEnabled.copy(serviceState = "DISABLED")
        exec.apply(cmd, 5L, proof).shouldBeInstanceOf<BusinessAdminOutcome.Rejected>().error shouldBe BusinessError.IMPAIRED

        every { installRepo.lockInstallationForUpdate() } returns installEnabled
        exec.apply(cmd, 4L, proof).shouldBeInstanceOf<BusinessAdminOutcome.Rejected>().error shouldBe BusinessError.CONFLICT
        exec.apply(cmd, 5L, proof.copy(capabilities = emptySet())).shouldBeInstanceOf<BusinessAdminOutcome.Rejected>().error shouldBe
            BusinessError.DENIED
    }

    @Test
    fun `BusinessAdminIdentityOps exercises tenant status, identity links, memberships, clients, and bindings`() {
        val installRepo = mockk<BusinessInstallationRepository>(relaxed = true)
        val identityRepo = mockk<BusinessIdentityRepository>(relaxed = true)
        val grantRepo = mockk<BusinessGrantRepository>(relaxed = true)
        val ops = BusinessAdminIdentityOps(installRepo, identityRepo, grantRepo, BusinessDomainOccupancy.FAIL_CLOSED)

        every { installRepo.findTenant(tenantId) } returns null
        ops
            .handle(BusinessAdminCommand.SetTenantStatus(tenantId, BusinessTenantStatus.DISABLED), installEnabled, now)
            .shouldBeInstanceOf<OpResult.Fail>()
            .error shouldBe BusinessError.CONCEALED

        every { installRepo.findTenant(tenantId) } returns BusinessTenantRow(tenantId, "default", "Default", true, "ACTIVE", 1L)
        ops
            .handle(BusinessAdminCommand.SetTenantStatus(tenantId, BusinessTenantStatus.DISABLED), installEnabled, now)
            .shouldBeInstanceOf<OpResult.Fail>()
            .reason shouldBe "default_tenant_cannot_be_disabled"

        every { installRepo.findTenant(tenantId) } returns BusinessTenantRow(tenantId, "t2", "T2", false, "ACTIVE", 1L)
        ops
            .handle(BusinessAdminCommand.SetTenantStatus(tenantId, BusinessTenantStatus.DISABLED), installEnabled, now)
            .shouldBeInstanceOf<OpResult.Ok>()

        val linkId = UUID.randomUUID()
        val link = BusinessIdentityLinkRow(linkId, principalId, "https://idp", "sub", "PENDING", 1L, 2L, null)
        every { identityRepo.findIdentityLinkForUpdate(linkId) } returns null
        ops
            .handle(BusinessAdminCommand.ActivateIdentityLink(linkId, 2L), installEnabled, now)
            .shouldBeInstanceOf<OpResult.Fail>()
            .error shouldBe BusinessError.CONCEALED
        ops
            .handle(BusinessAdminCommand.RevokeIdentityLink(linkId, 2L, "r"), installEnabled, now)
            .shouldBeInstanceOf<OpResult.Fail>()
            .error shouldBe BusinessError.CONCEALED

        every { identityRepo.findIdentityLinkForUpdate(linkId) } returns link.copy(status = "REVOKED")
        ops
            .handle(BusinessAdminCommand.ActivateIdentityLink(linkId, 2L), installEnabled, now)
            .shouldBeInstanceOf<OpResult.Fail>()
            .reason shouldBe "revoked_link_cannot_be_reactivated"

        every { identityRepo.findIdentityLinkForUpdate(linkId) } returns link
        ops
            .handle(BusinessAdminCommand.ActivateIdentityLink(linkId, 1L), installEnabled, now)
            .shouldBeInstanceOf<OpResult.Fail>()
            .reason shouldBe "stale_source_revision"
        ops
            .handle(BusinessAdminCommand.ActivateIdentityLink(linkId, 2L), installEnabled, now)
            .shouldBeInstanceOf<OpResult.Ok>()
        ops
            .handle(BusinessAdminCommand.RevokeIdentityLink(linkId, 1L, "r"), installEnabled, now)
            .shouldBeInstanceOf<OpResult.Fail>()
            .reason shouldBe "stale_source_revision"
        ops
            .handle(BusinessAdminCommand.RevokeIdentityLink(linkId, 2L, "r"), installEnabled, now)
            .shouldBeInstanceOf<OpResult.Ok>()

        verifyMembershipAndClientOps(ops, installRepo, identityRepo)
    }

    @Test
    fun `BusinessAdminGrantOps covers custom role staging, activation, status, disable, retire, and prepare disable`() {
        val installRepo = mockk<BusinessInstallationRepository>(relaxed = true)
        val identityRepo = mockk<BusinessIdentityRepository>(relaxed = true)
        val defRepo = mockk<BusinessDefinitionRepository>(relaxed = true)
        val customRepo = mockk<BusinessCustomRoleRepository>(relaxed = true)
        val grantRepo = mockk<BusinessGrantRepository>(relaxed = true)
        val ops = BusinessAdminGrantOps(installRepo, identityRepo, defRepo, customRepo, grantRepo)
        val proof = adminProof()
        val permId = UUID.randomUUID()
        val digest = "a".repeat(64)

        val role = BusinessCustomRoleRow(roleId, "custom.ops", "ACTIVE", null, 1L)
        val ver = BusinessCustomRoleVersionRow(roleId, 1, "RELEASED", "{}", digest, setOf(permId to 1))
        val pin = BusinessPermissionPinDetail(permId, 1, "items.read", true, false, false)

        every { customRepo.findCustomRoleForUpdate(roleId) } returns role
        every { customRepo.findCustomRoleVersion(roleId, 1) } returns ver
        val stageCmd =
            BusinessAdminCommand.StageCustomRoleVersion(
                roleId,
                1,
                BusinessDefinitionStatus.RELEASED,
                "{}",
                digest,
                setOf(PermissionVersionPin(permId, 1)),
            )
        ops.handle(stageCmd, proof, 6L, now).shouldBeInstanceOf<OpResult.Ok>()
        ops
            .handle(stageCmd.copy(contentDigest = "b".repeat(64)), proof, 6L, now)
            .shouldBeInstanceOf<OpResult.Fail>()
            .reason shouldBe "version_digest_conflict"

        every { defRepo.loadPermissionPinDetails(any()) } returns listOf(pin)
        ops.handle(BusinessAdminCommand.ActivateCustomRoleVersion(roleId, 1), proof, 6L, now).shouldBeInstanceOf<OpResult.Ok>()
        ops
            .handle(BusinessAdminCommand.SetCustomRoleStatus(roleId, BusinessCustomRoleStatus.RETIRED, "old"), proof, 6L, now)
            .shouldBeInstanceOf<OpResult.Ok>()

        every { customRepo.findCustomRoleForUpdate(roleId) } returns null
        ops
            .handle(BusinessAdminCommand.SetCustomRoleStatus(roleId, BusinessCustomRoleStatus.RETIRED, "old"), proof, 6L, now)
            .shouldBeInstanceOf<OpResult.Fail>()
            .error shouldBe BusinessError.CONCEALED

        every { grantRepo.findAssignmentForUpdate(assignId) } returns sampleAssignment(assignId, principalId, roleId, 2L)
        ops
            .handle(BusinessAdminCommand.DisableAssignment(assignId, BusinessScope.BUSINESS, 2L, "pause"), proof, 6L, now)
            .shouldBeInstanceOf<OpResult.Ok>()

        every { defRepo.retireDefinition("permission", permId, "done") } returns 1
        ops
            .handle(BusinessAdminCommand.RetireDefinition(BusinessDefinitionKind.PERMISSION, permId, "done"), proof, 6L, now)
            .shouldBeInstanceOf<OpResult.Ok>()

        ops.handle(BusinessAdminCommand.PrepareDisable("maintenance"), proof, 6L, now).shouldBeInstanceOf<OpResult.Ok>()
    }

    @Test
    fun `JdbcBusinessDirectory and JdbcBusinessGrantStore enforce every rejection and actor branch`() {
        val identityRepo = mockk<BusinessIdentityRepository>()
        val grantRepo = mockk<BusinessGrantRepository>()
        val dir = JdbcBusinessDirectory(identityRepo)
        val store = JdbcBusinessGrantStore(grantRepo, identityRepo)

        every { identityRepo.findPrincipal(principalId) } returns BusinessPrincipalRow(principalId, "human", "ACTIVE", null, 1L)
        every { identityRepo.findIdentityLinkByIssuerSubject("https://idp", "missing") } returns null
        dir.findPrincipal(principalId)?.id shouldBe principalId
        dir.lookup("https://idp", "missing") shouldBe BusinessDirectoryLookupResult.NotFound

        val req = BusinessGrantResolveRequest(principalId, clientId, "aud", assignId)
        every { grantRepo.lookupGrantSnapshot(any(), any(), any(), any(), any(), any()) } returns null
        store.resolve(req).shouldBeInstanceOf<BusinessGrantResolution.Rejected>().error shouldBe BusinessError.IMPAIRED

        val actorId = UUID.randomUUID()
        val actorAssignId = UUID.randomUUID()
        val baseSnap = baseGrantSnapshot(actorId, actorAssignId)
        every { grantRepo.lookupGrantSnapshot(any(), any(), any(), any(), any(), any()) } returns
            baseSnap.copy(installation = installEnabled.copy(serviceState = "DISABLED"))
        store.resolve(req).shouldBeInstanceOf<BusinessGrantResolution.Rejected>().reason shouldBe "business_disabled"

        every { grantRepo.lookupGrantSnapshot(any(), any(), any(), any(), any(), any()) } returns baseSnap.copy(principal = null)
        store.resolve(req).shouldBeInstanceOf<BusinessGrantResolution.Rejected>().reason shouldBe "principal_inactive"

        every { grantRepo.lookupGrantSnapshot(any(), any(), any(), any(), any(), any()) } returns
            baseSnap.copy(client = BusinessClientRow(clientId, "cli", "browser", false, 1L))
        store.resolve(req).shouldBeInstanceOf<BusinessGrantResolution.Rejected>().reason shouldBe "client_disabled"

        every { grantRepo.lookupGrantSnapshot(any(), any(), any(), any(), any(), any()) } returns baseSnap.copy(admission = null)
        store.resolve(req).shouldBeInstanceOf<BusinessGrantResolution.Rejected>().reason shouldBe "client_not_admitted"

        every { grantRepo.lookupGrantSnapshot(any(), any(), any(), any(), any(), any()) } returns
            baseSnap.copy(actor = BusinessPrincipalRow(actorId, "service", "ACTIVE", principalId, 1L))
        store
            .resolve(req.copy(actorPrincipalId = actorId, actorAssignmentId = actorAssignId))
            .shouldBeInstanceOf<BusinessGrantResolution.Rejected>()
            .reason shouldBe "actor_inactive"

        every { grantRepo.lookupGrantSnapshot(any(), any(), any(), any(), any(), any()) } returns
            baseSnap.copy(actorAssignment = null)
        store
            .resolve(req.copy(actorPrincipalId = actorId, actorAssignmentId = actorAssignId))
            .shouldBeInstanceOf<BusinessGrantResolution.Rejected>()
            .reason shouldBe "actor_assignment_inactive"

        every { grantRepo.lookupGrantSnapshot(any(), any(), any(), any(), any(), any()) } returns baseSnap
        store
            .resolve(req.copy(actorPrincipalId = actorId, actorAssignmentId = actorAssignId))
            .shouldBeInstanceOf<BusinessGrantResolution.Resolved>()
            .actor
            ?.id shouldBe actorId
    }

    private fun verifyMembershipAndClientOps(
        ops: BusinessAdminIdentityOps,
        installRepo: BusinessInstallationRepository,
        identityRepo: BusinessIdentityRepository,
    ) {
        val memId = UUID.randomUUID()
        val memCmd =
            BusinessAdminCommand.UpsertMembership(
                memId,
                tenantId,
                principalId,
                BusinessMembershipStatus.ACTIVE,
                ValidityInterval(now, null),
            )
        every { installRepo.findTenant(tenantId) } returns BusinessTenantRow(tenantId, "t2", "T2", false, "DISABLED", 1L)
        ops.handle(memCmd, installEnabled, now).shouldBeInstanceOf<OpResult.Fail>().reason shouldBe "tenant_disabled"

        every { installRepo.findTenant(tenantId) } returns BusinessTenantRow(tenantId, "t2", "T2", false, "ACTIVE", 1L)
        every { identityRepo.lockPrincipalsForUpdate(listOf(principalId)) } returns emptyList()
        ops.handle(memCmd, installEnabled, now).shouldBeInstanceOf<OpResult.Fail>().error shouldBe BusinessError.CONCEALED

        every { identityRepo.lockPrincipalsForUpdate(listOf(principalId)) } returns
            listOf(BusinessPrincipalRow(principalId, "human", "ACTIVE", null, 1L))
        every { identityRepo.upsertMembership(any(), any(), any(), any(), any(), any()) } returns
            BusinessMembershipRow(memId, tenantId, principalId, "ACTIVE", now, null, 1L)
        ops.handle(memCmd, installEnabled, now).shouldBeInstanceOf<OpResult.Ok>()

        every { identityRepo.findClient(clientId) } returns null
        ops
            .handle(BusinessAdminCommand.SetClientEnabled(clientId, false, "r"), installEnabled, now)
            .shouldBeInstanceOf<OpResult.Fail>()
            .error shouldBe BusinessError.CONCEALED

        every { identityRepo.findClient(clientId) } returns BusinessClientRow(clientId, "cli", "browser", true, 1L)
        every { identityRepo.listActiveSessionsByClient(clientId) } returns
            listOf(BusinessSessionRow(UUID.randomUUID(), clientId, principalId, null, assignId, 1L, 1L, 1L, "ACTIVE", now.plusSeconds(60)))
        ops
            .handle(BusinessAdminCommand.SetClientEnabled(clientId, false, "r"), installEnabled, now)
            .shouldBeInstanceOf<OpResult.Ok>()

        val bindId = UUID.randomUUID()
        val wsId = UUID.randomUUID()
        every { identityRepo.upsertDatasourceBinding(bindId, wsId, "orders", "pg_prod") } returns
            BusinessDatasourceBindingRow(bindId, wsId, "orders", "pg_prod", "ACTIVE", 1L)
        ops
            .handle(BusinessAdminCommand.UpsertDatasourceBinding(bindId, wsId, "orders", "pg_prod"), installEnabled, now)
            .shouldBeInstanceOf<OpResult.Ok>()
    }

    private fun baseGrantSnapshot(
        actorId: UUID,
        actorAssignId: UUID,
    ): BusinessGrantLookupRow =
        BusinessGrantLookupRow(
            installation = installEnabled,
            principal = BusinessPrincipalRow(principalId, "human", "ACTIVE", null, 1L),
            actor = BusinessPrincipalRow(actorId, "human", "ACTIVE", null, 1L),
            actorAssignment =
                BusinessAssignmentRow(
                    actorAssignId,
                    actorId,
                    "standard",
                    BusinessSeedPins.BUSINESS_ADMIN_ROLE_ID,
                    null,
                    "business",
                    null,
                    "ACTIVE",
                    "adm",
                    1L,
                    1L,
                    now.minusSeconds(10),
                    null,
                    null,
                ),
            membership = null,
            client = BusinessClientRow(clientId, "cli", "browser", true, 1L),
            admission = BusinessClientAdmissionRow(UUID.randomUUID(), clientId, principalId, "aud", "ACTIVE", 1L),
            assignment =
                BusinessAssignmentRow(
                    assignId,
                    principalId,
                    "standard",
                    BusinessSeedPins.BUSINESS_ADMIN_ROLE_ID,
                    null,
                    "business",
                    null,
                    "ACTIVE",
                    "adm",
                    1L,
                    1L,
                    now.minusSeconds(10),
                    null,
                    null,
                ),
            roleActiveVersion = 1,
            customRoleStatus = null,
            generations = null,
            evaluatedAt = now,
        )

    private fun pendingReceipt(
        cmd: BusinessAdminCommand,
        proof: BusinessAdminProof,
        tid: UUID,
    ): BusinessCommandReceiptRow =
        BusinessCommandReceiptRow(
            id = UUID.randomUUID(),
            commandIdentityKey = BusinessAdminPolicy.commandIdentityKey(cmd, proof),
            callerPrincipalId = adminId,
            clientId = null,
            actorPrincipalId = null,
            scope = "business",
            tenantId = null,
            commandKind = cmd.commandKind,
            requestDigest = BusinessAdminPolicy.requestDigest(cmd),
            state = "PENDING",
            transitionId = tid,
            resultRef = "transition:$tid",
            resultRevision = 5L,
            correlationId = proof.correlationId,
        )

    private fun sampleAssignment(
        id: UUID,
        pid: UUID,
        rid: UUID,
        srcRev: Long,
    ): BusinessAssignmentRow =
        BusinessAssignmentRow(id, pid, "standard", rid, null, "business", null, "ACTIVE", "adm", 1L, srcRev, now, null, null)

    private fun adminProof(): BusinessAdminProof =
        BusinessAdminProof(
            callerPrincipalId = adminId,
            callerScope = BusinessScope.BUSINESS,
            capabilities = BusinessSeedPins.SEEDED_ADMIN_PERMISSIONS.values.toSet(),
            retryId = "retry-${UUID.randomUUID()}",
        )
}

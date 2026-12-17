package co.datapipelines.application.business

import co.datapipelines.auth.business.BusinessApprovalRow
import co.datapipelines.auth.business.BusinessIdentityRepository
import co.datapipelines.auth.business.BusinessInstallationRepository
import co.datapipelines.auth.business.BusinessInstallationRow
import co.datapipelines.auth.business.BusinessPermissionPinDetail
import co.datapipelines.auth.business.BusinessSeedConstants
import co.datapipelines.auth.business.BusinessSessionRow
import co.datapipelines.auth.business.BusinessSetupConfirmRequest
import co.datapipelines.auth.business.BusinessSetupConfirmResult
import co.datapipelines.auth.business.BusinessSetupIssueRequest
import co.datapipelines.auth.business.BusinessSetupIssueResult
import co.datapipelines.auth.business.BusinessSetupService
import co.datapipelines.authorization.AuthorityKind
import co.datapipelines.authorization.AuthorityScopeResolution
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessAdminProof
import co.datapipelines.authorization.BusinessAssignmentRecord
import co.datapipelines.authorization.BusinessAssignmentStatus
import co.datapipelines.authorization.BusinessClientAdmissionRecord
import co.datapipelines.authorization.BusinessClientAdmissionStatus
import co.datapipelines.authorization.BusinessCustomRoleStatus
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessGrantResolution
import co.datapipelines.authorization.BusinessGrantStore
import co.datapipelines.authorization.BusinessMembershipStatus
import co.datapipelines.authorization.BusinessPrincipalKind
import co.datapipelines.authorization.BusinessPrincipalRecord
import co.datapipelines.authorization.BusinessPrincipalStatus
import co.datapipelines.authorization.BusinessRoleNamespace
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessSeedPins
import co.datapipelines.authorization.BusinessTenantStatus
import co.datapipelines.authorization.CanonicalValue
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.EligibilityEvidence
import co.datapipelines.authorization.EligibilityVerdict
import co.datapipelines.authorization.LiveAuthorityVerdict
import co.datapipelines.authorization.ReductionBinding
import co.datapipelines.authorization.ReductionScopeResolution
import co.datapipelines.authorization.ResolvedTargetScope
import co.datapipelines.authorization.RoleGenerationPair
import co.datapipelines.authorization.TargetApplyOutcome
import co.datapipelines.authorization.TransitionAudience
import co.datapipelines.authorization.TransitionView
import co.datapipelines.authorization.ValidityInterval
import co.datapipelines.authorization.VerifiedTransitionContext
import co.datapipelines.authorization.WriteAdmissionCommand
import co.datapipelines.authorization.WriteAuthorityContext
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteChannel
import co.datapipelines.authorization.WriteFenceTargets
import co.datapipelines.authorization.WriteScopeKind
import co.datapipelines.authorization.WriteSubjectKind
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/**
 * Unit proofs covering F02 Business authority/transition adapters, [BusinessAdminPolicy],
 * and [BusinessOperatorFacade] branches (#1292).
 */
class BusinessApplicationCoverageTest {
    private val now = Instant.parse("2026-08-01T12:00:00Z")
    private val principalId = UUID.randomUUID()
    private val clientId = UUID.randomUUID()
    private val assignId = UUID.randomUUID()
    private val sid = UUID.randomUUID()

    @Test
    fun `BusinessLiveWriteAuthority enforces scope, IDs, session epochs, grant revision, disclosure, and close audit`() {
        val grantStore = mockk<BusinessGrantStore>()
        val identityRepo = mockk<BusinessIdentityRepository>()
        val installRepo = mockk<BusinessInstallationRepository>(relaxed = true)
        every { installRepo.findInstallation() } returns installRow(restoreEpoch = 2L, rev = 5L)
        every { installRepo.currentDbTime() } returns now
        every { identityRepo.findSession(sid) } returns
            BusinessSessionRow(sid, clientId, principalId, null, assignId, 1L, 1L, 2L, "ACTIVE", now.plusSeconds(60))
        every { grantStore.resolve(any()) } returns resolvedGrant(1L)

        val authority =
            BusinessLiveWriteAuthority(grantStore, identityRepo, installRepo) { ctx ->
                if (ctx.subjectId == principalId.toString()) assignId to null else null
            }

        val okAuth = writeAuthority(scope = WriteScopeKind.BUSINESS)
        val okCmd = writeCmd(okAuth)
        authority.requireCurrent(okCmd, emptyMap()).shouldBeInstanceOf<LiveAuthorityVerdict.Current>()
        authority.requireDisclosureAllowed(okAuth, UUID.randomUUID()).shouldBeInstanceOf<LiveAuthorityVerdict.Current>()
        val closeTid = UUID.randomUUID()
        authority.invalidateOnClose(closeTid, mapOf(Digest32.of(ByteArray(32) { 1 }) to 2L))
        verify {
            installRepo.appendAuditEvent(
                correlationId = closeTid,
                action = "business.fences.closed",
                scope = "installation",
                outcome = "ALLOWED",
                reasonCode = "f02_close",
                beforeRevision = 5L,
                afterRevision = 5L,
                detailsJson = """{"closedFenceCount":1}""",
            )
        }

        verifyAuthorityInputRefusals(authority)
        verifySessionRefusals(authority, identityRepo, installRepo, okCmd)

        every { grantStore.resolve(any()) } returns BusinessGrantResolution.Rejected(BusinessError.DENIED, "principal_suspended")
        authority
            .requireCurrent(okCmd, emptyMap())
            .shouldBeInstanceOf<LiveAuthorityVerdict.Denied>()
            .reason shouldBe "principal_suspended"

        every { grantStore.resolve(any()) } returns resolvedGrant(99L)
        authority
            .requireCurrent(okCmd, emptyMap())
            .shouldBeInstanceOf<LiveAuthorityVerdict.Denied>()
            .reason shouldBe "grant_revision_stale"
    }

    @Test
    fun `BusinessTransitionTargetResolver handles enabled, disabled, missing, business, and tenant scopes`() {
        val identityRepo = mockk<BusinessIdentityRepository>(relaxed = true)
        val installRepo = mockk<BusinessInstallationRepository>()
        val enabled = installRow(restoreEpoch = 1L, rev = 3L, multiTenant = true)
        val disabled = enabled.copy(serviceState = "DISABLED")

        val resolver = BusinessTransitionTargetResolver(identityRepo, installRepo)
        val bizCtx = transitionContext(tenantId = null)
        val tenantCtx = transitionContext(tenantId = UUID.randomUUID().toString())
        val authScope = ClosureScope.Authority("business", AuthorityKind.PRINCIPAL, principalId.toString())
        val binding = ReductionBinding(assignId.toString(), "op.write", "res-1")
        val redScope = ClosureScope.Reduction(setOf(binding))

        every { installRepo.findInstallation() } returns null
        resolver.resolveAuthority(authScope, bizCtx, false).shouldBeInstanceOf<AuthorityScopeResolution.Unverified>()
        resolver.resolveReduction(redScope, bizCtx, false).shouldBeInstanceOf<ReductionScopeResolution.Unverified>()

        every { installRepo.findInstallation() } returns disabled
        resolver.resolveAuthority(authScope, bizCtx, false).shouldBeInstanceOf<AuthorityScopeResolution.Unverified>()
        resolver.resolveReduction(redScope, bizCtx, false).shouldBeInstanceOf<ReductionScopeResolution.Unverified>()

        every { installRepo.findInstallation() } returns enabled
        resolver
            .resolveAuthority(ClosureScope.Authority("business", AuthorityKind.PRINCIPAL, "bad-id"), bizCtx, false)
            .shouldBeInstanceOf<AuthorityScopeResolution.Unverified>()
        resolver
            .resolveAuthority(authScope, bizCtx, underFenceLocks = true)
            .shouldBeInstanceOf<AuthorityScopeResolution.Resolved>()
            .scopes shouldBe setOf(ResolvedTargetScope.BusinessWide("business"))
        verify { identityRepo.lockPrincipalsForUpdate(listOf(principalId)) }
        resolver
            .resolveAuthority(authScope, tenantCtx, underFenceLocks = false)
            .shouldBeInstanceOf<AuthorityScopeResolution.Resolved>()
            .scopes
            .single()
            .shouldBeInstanceOf<ResolvedTargetScope.Tenant>()
        resolver
            .resolveReduction(redScope, tenantCtx, false)
            .shouldBeInstanceOf<ReductionScopeResolution.Resolved>()
            .byBinding[binding]
            .shouldBeInstanceOf<ResolvedTargetScope.Tenant>()
    }

    @Test
    fun `BusinessTransitionEligibility and Applier enforce enabled state and settle transition receipts`() {
        val installRepo = mockk<BusinessInstallationRepository>()
        val enabled = installRow(restoreEpoch = 1L, rev = 3L, multiTenant = true)
        val disabled = enabled.copy(serviceState = "DISABLED")
        every { installRepo.currentDbTime() } returns now

        val eligibility = BusinessTransitionEligibility(installRepo)
        val view = mockk<TransitionView>(relaxed = true)
        val tid = UUID.randomUUID()
        every { view.transitionId } returns tid
        every { view.pendingRevision } returns 4L

        every { installRepo.findInstallation() } returns null
        eligibility.gather(view, now.plusSeconds(30)).shouldBeInstanceOf<EligibilityEvidence.Unavailable>()
        eligibility
            .recheck(view, EligibilityEvidence.Unavailable("x"), emptyMap(), now)
            .shouldBeInstanceOf<EligibilityVerdict.Unavailable>()

        every { installRepo.findInstallation() } returns disabled
        eligibility.gather(view, now.plusSeconds(30)).shouldBeInstanceOf<EligibilityEvidence.Unavailable>()
        eligibility
            .recheck(view, EligibilityEvidence.Observed(now, true, "ok"), emptyMap(), now)
            .shouldBeInstanceOf<EligibilityVerdict.Unavailable>()

        every { installRepo.findInstallation() } returns enabled
        val obs = eligibility.gather(view, now.plusSeconds(30)).shouldBeInstanceOf<EligibilityEvidence.Observed>()
        eligibility.recheck(view, obs, emptyMap(), now) shouldBe EligibilityVerdict.Eligible
        eligibility
            .recheck(view, EligibilityEvidence.Observed(now, false, "no"), emptyMap(), now)
            .shouldBeInstanceOf<EligibilityVerdict.Unavailable>()

        val executor = mockk<BusinessAdminExecutor>(relaxed = true)
        val applier = BusinessTransitionApplier(executor)
        applier.apply(view, emptyMap()).shouldBeInstanceOf<TargetApplyOutcome.Applied>()
        verify { executor.settleTransitionReceipt(tid, "APPLIED", any(), 4L) }
    }

    @Test
    fun `BusinessAdminPolicy covers authority reduction, scope containment, and custom role validation`() {
        val t1 = UUID.randomUUID()
        val t2 = UUID.randomUUID()
        val id = UUID.randomUUID()
        val reducing =
            listOf(
                BusinessAdminCommand.SetPrincipalStatus(id, BusinessPrincipalStatus.DISABLED, "r"),
                BusinessAdminCommand.RevokeIdentityLink(id, 1L, "r"),
                BusinessAdminCommand.SetClientEnabled(id, false, "r"),
                BusinessAdminCommand.UpsertClientAdmission(id, id, id, "a", BusinessClientAdmissionStatus.REVOKED),
                BusinessAdminCommand.SetCustomRoleStatus(id, BusinessCustomRoleStatus.RETIRED, "r"),
                BusinessAdminCommand.RevokeAssignment(id, BusinessScope.BUSINESS, 1L, "r"),
                BusinessAdminCommand.DisableAssignment(id, BusinessScope.BUSINESS, 1L, "r"),
                BusinessAdminCommand.UpsertMembership(id, t1, id, BusinessMembershipStatus.REVOKED, ValidityInterval(now, null)),
                BusinessAdminCommand.SetTenantStatus(t1, BusinessTenantStatus.DISABLED),
            )
        reducing.forEach { BusinessAdminPolicy.isAuthorityReducing(it) shouldBe true }
        BusinessAdminPolicy.isAuthorityReducing(BusinessAdminCommand.CreateTenant(t1, "c", "d")) shouldBe false

        BusinessAdminPolicy.scopeContains(BusinessScope.tenant(t1), BusinessScope.tenant(t1)) shouldBe true
        BusinessAdminPolicy.scopeContains(BusinessScope.tenant(t1), BusinessScope.tenant(t2)) shouldBe false
        BusinessAdminPolicy.scopeContains(BusinessScope.tenant(t1), BusinessScope.BUSINESS) shouldBe false

        BusinessAdminPolicy.validateCustomRoleCode(" ") shouldBe "custom_role_code_invalid"
        BusinessAdminPolicy.validateCustomRoleCode("a*b") shouldBe "custom_role_code_wildcard_or_space"
        BusinessAdminPolicy.validateCustomRoleCode("business.x") shouldBe "custom_role_code_reserved_prefix"
        BusinessAdminPolicy.validateCustomRoleCode("custom.ok") shouldBe null

        val pinOk = BusinessPermissionPinDetail(id, 1, "items.read", delegable = true, privileged = false, retired = false)
        BusinessAdminPolicy.validateCustomRolePins(0, emptyList())?.first shouldBe BusinessError.INVALID_INPUT
        BusinessAdminPolicy.validateCustomRolePins(2, listOf(pinOk))?.first shouldBe BusinessError.CONFLICT
        BusinessAdminPolicy.validateCustomRolePins(1, listOf(pinOk.copy(retired = true)))?.first shouldBe BusinessError.CONFLICT
        val impPin = pinOk.copy(code = BusinessSeedConstants.RESERVED_IMPERSONATE_PERMISSION)
        BusinessAdminPolicy.validateCustomRolePins(1, listOf(impPin))?.first shouldBe BusinessError.DENIED
        BusinessAdminPolicy.validateCustomRolePins(1, listOf(pinOk.copy(code = "items.*")))?.first shouldBe BusinessError.INVALID_INPUT
        BusinessAdminPolicy.validateCustomRolePins(1, listOf(pinOk)) shouldBe null
    }

    @Test
    fun `BusinessAdminPolicy enforces delegation subset, validity ceiling, and approval checks`() {
        val t1 = UUID.randomUUID()
        val id = UUID.randomUUID()
        val pinOk = BusinessPermissionPinDetail(id, 1, "items.read", delegable = true, privileged = false, retired = false)
        val tenantProof =
            BusinessAdminProof(
                callerPrincipalId = principalId,
                callerScope = BusinessScope.tenant(t1),
                capabilities = emptySet(),
                retryId = "r-tenant-1",
                delegablePermissions = setOf("items.read"),
                callerValidUntil = now.plusSeconds(3600),
            )
        val shortValid = ValidityInterval(now, now.plusSeconds(60))
        BusinessAdminPolicy
            .validateGrantorAuthority(tenantProof, BusinessScope.BUSINESS, ValidityInterval(now, null), listOf(pinOk))
            ?.second shouldBe "scope_escalation_refused"
        BusinessAdminPolicy
            .validateGrantorAuthority(tenantProof, BusinessScope.tenant(t1), shortValid, listOf(pinOk.copy(delegable = false)))
            ?.second shouldBe "permission_not_delegable"
        BusinessAdminPolicy
            .validateGrantorAuthority(tenantProof, BusinessScope.tenant(t1), shortValid, listOf(pinOk.copy(code = "items.write")))
            ?.second shouldBe "grant_exceeds_delegable_subset"
        val tooLong = ValidityInterval(now, now.plusSeconds(7200))
        BusinessAdminPolicy
            .validateGrantorAuthority(tenantProof, BusinessScope.tenant(t1), tooLong, listOf(pinOk))
            ?.second shouldBe "grant_exceeds_caller_validity"
        BusinessAdminPolicy.validateGrantorAuthority(tenantProof, BusinessScope.tenant(t1), shortValid, listOf(pinOk)) shouldBe null

        val approval =
            BusinessApprovalRow(
                id = id,
                initiatorPrincipalId = principalId,
                approverPrincipalId = UUID.randomUUID(),
                scope = "business",
                tenantId = null,
                changeDigest = "dig",
                expectedRevisionsJson = """{"expectedRevision":3}""",
                status = "APPROVED",
                expiresAt = now.plusSeconds(60),
                consumedAt = null,
            )
        BusinessAdminPolicy.validateApproval(null, tenantProof, BusinessScope.BUSINESS, "dig", 3L, now)?.first shouldBe
            BusinessError.CONCEALED
        val used = approval.copy(consumedAt = now)
        BusinessAdminPolicy.validateApproval(used, tenantProof, BusinessScope.BUSINESS, "dig", 3L, now)?.second shouldBe
            "approval_already_used"
        val expired = approval.copy(expiresAt = now.minusSeconds(1))
        BusinessAdminPolicy.validateApproval(expired, tenantProof, BusinessScope.BUSINESS, "dig", 3L, now)?.second shouldBe
            "approval_expired"
        val self = approval.copy(approverPrincipalId = principalId)
        BusinessAdminPolicy.validateApproval(self, tenantProof, BusinessScope.BUSINESS, "dig", 3L, now)?.second shouldBe
            "self_approval_refused"
    }

    @Test
    fun `BusinessOperatorFacade delegates setup issuance, recovery, confirmation, and revision lookup`() {
        val setup = mockk<BusinessSetupService>()
        val install = mockk<BusinessInstallationRepository>()
        val facade = BusinessOperatorFacade(setup, install)
        val req = BusinessSetupIssueRequest(principalId, "op", null, "ev", "init")
        val issued =
            BusinessSetupIssueResult(UUID.randomUUID(), "bootstrap", principalId, "tok", 1L, 1L, now.plusSeconds(60), req.correlationId)
        val confReq = BusinessSetupConfirmRequest("tok", principalId, "https://idp", "sub", "op")
        val conf = BusinessSetupConfirmResult("bootstrap", principalId, UUID.randomUUID(), assignId, 2L, confReq.correlationId)

        every { setup.issueBootstrapProof(req) } returns issued
        every { setup.issueRecoveryProof(req) } returns issued
        every { setup.confirmProof(confReq) } returns conf
        every { install.findInstallation() } returns installRow(restoreEpoch = 1L, rev = 7L)

        facade.issueBootstrapProof(req) shouldBe issued
        facade.issueRecoveryProof(req) shouldBe issued
        facade.confirmProof(confReq) shouldBe conf
        facade.isEnabledAndInstalled() shouldBe true
    }

    private fun installRow(
        restoreEpoch: Long,
        rev: Long,
        multiTenant: Boolean = false,
        state: String = "ENABLED",
    ): BusinessInstallationRow =
        BusinessInstallationRow(
            singletonKey = 1,
            installationId = UUID.randomUUID(),
            restoreEpoch = restoreEpoch,
            authorizationRevision = rev,
            multiTenantEnabled = multiTenant,
            defaultTenantId = BusinessSeedConstants.DEFAULT_TENANT_ID,
            setupCompleted = true,
            setupCompletedAt = now,
            serviceState = state,
            updatedAt = now,
        )

    private fun resolvedGrant(grantRevision: Long): BusinessGrantResolution.Resolved =
        BusinessGrantResolution.Resolved(
            principal = BusinessPrincipalRecord(principalId, BusinessPrincipalKind.HUMAN, BusinessPrincipalStatus.ACTIVE, null, 1L),
            actor = null,
            membership = null,
            clientAdmission =
                BusinessClientAdmissionRecord(
                    UUID.randomUUID(),
                    clientId,
                    principalId,
                    "aud",
                    BusinessClientAdmissionStatus.ACTIVE,
                    1L,
                ),
            assignment =
                BusinessAssignmentRecord(
                    id = assignId,
                    principalId = principalId,
                    roleNamespace = BusinessRoleNamespace.STANDARD,
                    roleId = BusinessSeedPins.BUSINESS_ADMIN_ROLE_ID,
                    customRoleVersion = null,
                    scope = BusinessScope.BUSINESS,
                    status = BusinessAssignmentStatus.ACTIVE,
                    provenance = "adm",
                    grantRevision = grantRevision,
                    sourceRevision = 1L,
                    validity = ValidityInterval(now.minusSeconds(10), null),
                ),
            roleNamespace = BusinessRoleNamespace.STANDARD,
            roleId = BusinessSeedPins.BUSINESS_ADMIN_ROLE_ID,
            roleVersion = 1,
            grantRevision = grantRevision,
            generations = RoleGenerationPair(BusinessRoleNamespace.STANDARD, BusinessSeedPins.BUSINESS_ADMIN_ROLE_ID, 1L, 1L),
            restoreEpoch = 2L,
            authorizationRevision = 5L,
            evaluatedAt = now,
        )

    private fun verifyAuthorityInputRefusals(authority: BusinessLiveWriteAuthority) {
        authority
            .requireCurrent(writeCmd(writeAuthority(scope = WriteScopeKind.SYSTEM)), emptyMap())
            .shouldBeInstanceOf<LiveAuthorityVerdict.Denied>()
            .reason shouldBe "unsupported_scope_for_business_authority"
        authority
            .requireCurrent(writeCmd(writeAuthority(subjectId = "not-uuid")), emptyMap())
            .shouldBeInstanceOf<LiveAuthorityVerdict.Denied>()
            .reason shouldBe "invalid_subject_id"
        authority
            .requireCurrent(writeCmd(writeAuthority(clientId = "not-uuid")), emptyMap())
            .shouldBeInstanceOf<LiveAuthorityVerdict.Denied>()
            .reason shouldBe "invalid_client_id"
        authority
            .requireCurrent(writeCmd(writeAuthority(subjectId = UUID.randomUUID().toString())), emptyMap())
            .shouldBeInstanceOf<LiveAuthorityVerdict.Denied>()
            .reason shouldBe "assignment_unresolved"
    }

    private fun verifySessionRefusals(
        authority: BusinessLiveWriteAuthority,
        identityRepo: BusinessIdentityRepository,
        installRepo: BusinessInstallationRepository,
        okCmd: WriteAdmissionCommand,
    ) {
        val validSession = BusinessSessionRow(sid, clientId, principalId, null, assignId, 1L, 1L, 2L, "ACTIVE", now.plusSeconds(60))
        every { identityRepo.findSession(sid) } returns null
        authority.requireCurrent(okCmd, emptyMap()).shouldBeInstanceOf<LiveAuthorityVerdict.Denied>().reason shouldBe "session_not_found"

        every { identityRepo.findSession(sid) } returns validSession.copy(state = "REVOKED")
        authority.requireCurrent(okCmd, emptyMap()).shouldBeInstanceOf<LiveAuthorityVerdict.Denied>().reason shouldBe "session_not_active"

        every { identityRepo.findSession(sid) } returns validSession.copy(expiresAt = now.minusSeconds(1))
        authority.requireCurrent(okCmd, emptyMap()).shouldBeInstanceOf<LiveAuthorityVerdict.Denied>().reason shouldBe "session_expired"

        every { identityRepo.findSession(sid) } returns validSession.copy(restoreEpoch = 1L)
        authority.requireCurrent(okCmd, emptyMap()).shouldBeInstanceOf<LiveAuthorityVerdict.Denied>().reason shouldBe
            "session_restore_epoch_stale"

        every { identityRepo.findSession(sid) } returns validSession.copy(sessionRevision = 9L)
        authority.requireCurrent(okCmd, emptyMap()).shouldBeInstanceOf<LiveAuthorityVerdict.Denied>().reason shouldBe
            "session_revision_stale"

        every { identityRepo.findSession(sid) } returns validSession.copy(contextRevision = 9L)
        authority.requireCurrent(okCmd, emptyMap()).shouldBeInstanceOf<LiveAuthorityVerdict.Denied>().reason shouldBe
            "context_revision_stale"

        every { identityRepo.findSession(sid) } returns validSession
        every { installRepo.findInstallation() } returns null
        authority.requireCurrent(okCmd, emptyMap()).shouldBeInstanceOf<LiveAuthorityVerdict.Denied>().reason shouldBe
            "business_not_installed"
        every { installRepo.findInstallation() } returns installRow(restoreEpoch = 2L, rev = 5L)
    }

    private fun writeAuthority(
        scope: WriteScopeKind = WriteScopeKind.BUSINESS,
        subjectId: String = principalId.toString(),
        clientId: String = this.clientId.toString(),
    ): WriteAuthorityContext =
        WriteAuthorityContext(
            callerKind = WriteCallerKind.HUMAN,
            callerId = subjectId,
            clientId = clientId,
            subjectId = subjectId,
            subjectKind = WriteSubjectKind.HUMAN,
            acting = false,
            actorId = null,
            channel = WriteChannel.REST,
            audience = "aud",
            scope = scope,
            tenantId = null,
            workspaceId = null,
            resourceWorkspaceId = BusinessSeedPins.BUILT_IN_OWNER_WORKSPACE_ID.toString(),
            datasourceId = "ds-1",
            operationId = "op.write",
            version = 1,
            resourceId = "res-1",
            resourceVersion = 1,
            policyId = "pol-1",
            policyVersion = 1,
            roleId = BusinessSeedPins.BUSINESS_ADMIN_ROLE_ID.toString(),
            action = "write",
            grantRevision = 1L,
            sid = sid,
            sessionRevision = 1L,
            contextRevision = 1L,
        )

    private fun writeCmd(authority: WriteAuthorityContext): WriteAdmissionCommand =
        WriteAdmissionCommand(
            authority = authority,
            retryKey = "rk-1",
            method = "POST",
            concreteTarget = "/api/business/v1/write",
            inputs = CanonicalValue.Obj.EMPTY,
            deadline = now.plusSeconds(30),
            fenceTargets = WriteFenceTargets.forAdmission("business", authority),
        )

    private fun transitionContext(tenantId: String?): VerifiedTransitionContext =
        VerifiedTransitionContext(
            audience = TransitionAudience.BUSINESS,
            callerKind = WriteCallerKind.HUMAN,
            callerId = principalId.toString(),
            clientId = clientId.toString(),
            subjectId = principalId.toString(),
            actorId = null,
            sid = sid,
            namespace = "business",
            scope = if (tenantId == null) WriteScopeKind.BUSINESS else WriteScopeKind.TENANT,
            tenantId = tenantId,
            workspaceId = null,
            activeTargetRef = "business",
            activeRevision = 3L,
            verifiedProofDigest = Digest32.of(ByteArray(32) { 7 }),
        )
}

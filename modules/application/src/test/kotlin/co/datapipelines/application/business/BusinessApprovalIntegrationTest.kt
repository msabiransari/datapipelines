package co.datapipelines.application.business

import co.datapipelines.auth.business.BusinessSeedConstants
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessAdminOutcome
import co.datapipelines.authorization.BusinessAdminProof
import co.datapipelines.authorization.BusinessControlledAuthorityKind
import co.datapipelines.authorization.BusinessCustomRoleStatus
import co.datapipelines.authorization.BusinessDefinitionKind
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessPrincipalKind
import co.datapipelines.authorization.BusinessPrincipalStatus
import co.datapipelines.authorization.BusinessRoleNamespace
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessSeedPins
import co.datapipelines.authorization.ValidityInterval
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.Duration
import java.util.UUID

/** A privileged change needs a distinct person's approval of exactly that change (#1292 A3). */
internal class BusinessApprovalIntegrationTest : BusinessPortSuite() {
    private val admin by lazy { administrator() }

    private fun grantTo(principalId: UUID) = biz.adminGrant(principalId, biz.always())

    private fun approvalStatus(approvalId: UUID): String? =
        bed.migrator.queryForObject("SELECT status FROM business_auth.approvals WHERE id = ?", String::class.java, approvalId)

    @Test
    fun `an administrator cannot grant the administrator role alone`() {
        biz.refused(grantTo(biz.human(admin)), admin) shouldBe denied("approval_required")
    }

    @Test
    fun `nobody records an approval until somebody holds the approval authority`() {
        val approver = biz.human(admin)
        val command = grantTo(biz.human(admin))
        val approval = biz.approval(UUID.randomUUID(), command, admin, biz.revision() + 1)

        biz.refused(approval, approver) shouldBe impaired("approval_authority_unconfigured")

        holds(BusinessControlledAuthorityKind.APPROVAL, approver)
        biz.applied(approval, approver)
        approvalStatus(approval.approvalId) shouldBe "APPROVED"
        biz.refused(biz.approval(UUID.randomUUID(), command, admin, 1L), admin) shouldBe denied("caller_not_authorized")
    }

    @Test
    fun `an approved change is applied once`() {
        val grantee = biz.human(admin)
        val approver = biz.approver(admin)
        val command = grantTo(grantee)
        val approvalId = biz.approve(command, admin, approver)

        biz.applied(command, admin, approvalId)

        approvalStatus(approvalId) shouldBe "CONSUMED"
        biz.count("business_auth.assignments", "principal_id = '$grantee' AND status = 'ACTIVE'") shouldBe 1L
        biz.refused(command.copy(assignmentId = UUID.randomUUID()), Sender(admin, approvalId = approvalId)) shouldBe
            conflict("approval_already_used")
    }

    @Test
    fun `an approval serves nobody but its initiator`() {
        val other = biz.secondAdmin(admin)
        val approver = biz.approver(admin)
        val command = grantTo(biz.human(admin))
        val approvalId = biz.approve(command, admin, approver)

        biz.refused(command, Sender(other, approvalId = approvalId)) shouldBe denied("approval_initiator_mismatch")
        biz.refused(command, Sender(other, approvalId = UUID.randomUUID())) shouldBe denied("approval_initiator_mismatch")
        approvalStatus(approvalId) shouldBe "APPROVED"
    }

    @ParameterizedTest
    @ValueSource(longs = [-1L, 1L])
    fun `an approval for another revision is refused`(offset: Long) {
        val approver = biz.approver(admin)
        val command = grantTo(biz.human(admin))
        val approval = biz.approval(UUID.randomUUID(), command, admin, biz.revision() + 1 + offset)
        biz.applied(approval, approver)

        biz.refused(command, Sender(admin, approvalId = approval.approvalId)) shouldBe conflict("approval_revision_mismatch")
    }

    @Test
    fun `revision twelve and revision one are never mistaken for each other`() {
        val approver = biz.approver(admin)
        val command = grantTo(biz.human(admin))
        val one = biz.approval(UUID.randomUUID(), command, admin, pinnedRevision = 1L)
        val twelve = biz.approval(UUID.randomUUID(), command, admin, pinnedRevision = 12L)
        biz.applied(one, approver)
        biz.applied(twelve, approver)

        mapOf(12L to one, 1L to twelve).forEach { (revision, approval) ->
            bed.migrator.update("UPDATE business_auth.installation SET authorization_revision = ?", revision)
            biz.refused(command, Sender(admin, approvalId = approval.approvalId)) shouldBe conflict("approval_revision_mismatch")
        }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "{}",
            """{"authorization_revision":"1"}""",
            """{"authorizationRevision":1}""",
            """{"authorization_revision":1.5}""",
            """{"authorization_revision":0}""",
            "[1]",
            "not json",
        ],
    )
    fun `an approval that pins no integer revision is not recorded`(revisions: String) {
        val approver = biz.approver(admin)
        val approval = biz.approval(UUID.randomUUID(), grantTo(biz.human(admin)), admin, 1L).copy(expectedRevisionsJson = revisions)

        biz.refused(approval, approver) shouldBe invalid("approval_revisions_invalid")
    }

    @Test
    fun `an approval planted without a revision is refused again when it is used`() {
        val command = grantTo(biz.human(admin))
        val approvalId = biz.approve(command, admin, biz.approver(admin))
        bed.migrator.update("UPDATE business_auth.approvals SET expected_revisions_json = '{}'::jsonb WHERE id = ?", approvalId)

        biz.refused(command, Sender(admin, approvalId = approvalId)) shouldBe invalid("approval_revisions_invalid")
    }

    @Test
    fun `nobody approves what benefits them and a lost approver approves nothing`() {
        val approver = biz.approver(admin)
        val forApprover = grantTo(approver)
        biz.refused(forApprover, Sender(admin, approvalId = biz.approve(forApprover, admin, approver))) shouldBe
            denied("self_approval_refused")

        val command = grantTo(biz.human(admin))
        val losing = biz.approve(command, admin, approver)
        holds(BusinessControlledAuthorityKind.APPROVAL)
        biz.refused(command, Sender(admin, approvalId = losing)) shouldBe denied("approver_not_eligible")

        holds(BusinessControlledAuthorityKind.APPROVAL, approver)
        bed.migrator.update("UPDATE business_auth.principals SET status = 'DISABLED' WHERE id = ?", approver)
        biz.refused(command, Sender(admin, approvalId = losing)) shouldBe denied("approver_not_eligible")

        bed.migrator.update("UPDATE business_auth.principals SET status = 'ACTIVE' WHERE id = ?", approver)
        bed.controlled.clear()
        biz.refused(command, Sender(admin, approvalId = losing)) shouldBe impaired("approval_authority_unconfigured")
    }

    @Test
    fun `an approval holds for one change at one scope until it expires`() {
        biz.multiTenant(admin)
        val tenantId = biz.tenant(admin)
        val approver = biz.approver(admin)
        val command = grantTo(biz.human(admin))
        val other = grantTo(biz.human(admin))

        biz.refused(other, Sender(admin, approvalId = biz.approve(command, admin, approver))) shouldBe conflict("approval_digest_mismatch")

        val elsewhere =
            biz
                .approval(
                    UUID.randomUUID(),
                    command,
                    admin,
                    biz.revision() + 1,
                ).copy(targetScope = BusinessScope.tenant(tenantId))
        biz.applied(elsewhere, approver)
        biz.refused(command, Sender(admin, approvalId = elsewhere.approvalId)) shouldBe conflict("approval_scope_mismatch")

        val expired = biz.approve(command, admin, approver)
        bed.migrator.update("UPDATE business_auth.approvals SET expires_at = clock_timestamp() WHERE id = ?", expired)
        biz.refused(command, Sender(admin, approvalId = expired)) shouldBe conflict("approval_expired")
    }

    @Test
    fun `an approval that could never be used is not recorded`() {
        val approver = biz.approver(admin)
        val approval = biz.approval(UUID.randomUUID(), grantTo(biz.human(admin)), admin, 1L)

        biz.refused(approval.copy(initiatorPrincipalId = approver), approver) shouldBe denied("self_approval_refused")
        biz.refused(approval.copy(expiresAt = biz.now()), approver) shouldBe invalid("approval_expiry_in_past")
        biz.refused(approval.copy(changeDigest = "ABC"), approver) shouldBe invalid("approval_digest_invalid")
        biz.refused(approval.copy(initiatorPrincipalId = UUID.randomUUID()), approver) shouldBe concealed("principal_not_found")
        biz.refused(approval.copy(targetScope = BusinessScope.tenant(UUID.randomUUID())), approver) shouldBe concealed("tenant_not_found")
    }

    @Test
    fun `a custom role never pins a privileged permission`() {
        val roleId = UUID.randomUUID()
        val ordinary = biz.ordinaryPermission(admin)
        biz.applied(BusinessAdminCommand.CreateCustomRole(roleId, "custom.helper"), admin)
        biz.refused(biz.customVersion(roleId, setOf(BusinessSeedPins.ASSIGNMENTS_MANAGE_ID)), admin) shouldBe denied(NOT_DELEGABLE)
        biz.refused(biz.customVersion(roleId, emptySet()), admin) shouldBe invalid("custom_role_empty_permissions")
        biz.refused(biz.customVersion(roleId, setOf(UUID.randomUUID())), admin) shouldBe denied(NOT_DELEGABLE)

        biz.applied(biz.customVersion(roleId, setOf(ordinary)), admin)
        plantPrivilegedPin(roleId)
        biz.refused(BusinessAdminCommand.ActivateCustomRoleVersion(roleId, 1), admin) shouldBe denied(NOT_DELEGABLE)

        bed.migrator.update("UPDATE business_auth.custom_roles SET active_version = 1 WHERE id = ?", roleId)
        val grant = biz.grant(biz.human(admin), roleId).copy(roleNamespace = BusinessRoleNamespace.CUSTOM, customRoleVersion = 1)
        biz.refused(grant, admin) shouldBe denied(NOT_DELEGABLE)
        biz.refused(BusinessAdminCommand.SetCustomRoleStatus(roleId, BusinessCustomRoleStatus.ACTIVE, "again"), admin) shouldBe
            denied(NOT_DELEGABLE)
    }

    private fun plantPrivilegedPin(roleId: UUID) {
        bed.migrator.update(
            "INSERT INTO business_auth.custom_role_permissions (custom_role_id, custom_role_version, permission_id, permission_version) " +
                "VALUES (?, 1, ?, 1)",
            roleId,
            BusinessSeedPins.ASSIGNMENTS_MANAGE_ID,
        )
    }

    @Test
    fun `a custom role pins neither the reserved acting permission nor an unselected version`() {
        val reserved = UUID.randomUUID()
        biz.staged(biz.permission(reserved, code = BusinessSeedPins.PRINCIPAL_IMPERSONATE_CODE))
        biz.selected(admin, BusinessDefinitionKind.PERMISSION, reserved)
        val unselected = UUID.randomUUID()
        biz.staged(biz.permission(unselected))
        val roleId = UUID.randomUUID()
        biz.applied(BusinessAdminCommand.CreateCustomRole(roleId, "custom.reserved"), admin)

        listOf(reserved, unselected).forEach {
            biz.refused(biz.customVersion(roleId, setOf(it)), admin) shouldBe denied(NOT_DELEGABLE)
        }
    }

    @Test
    fun `without a configured authority nobody defines a role or evicts a cache`() {
        val caller = biz.bootstrapAdmin()
        val commands = BusinessCommandSamples.bySource(biz)

        commands.getValue(BusinessCommandSamples.DEFINITION).also { it.size shouldBe DEFINITION_COMMANDS }.forEach {
            withClue(it.commandKind) { biz.refused(it, caller) shouldBe impaired("definition_authority_unconfigured") }
        }
        biz.refused(commands.getValue(BusinessCommandSamples.CACHE_EVICTION).single(), caller) shouldBe
            impaired("cache_eviction_authority_unconfigured")
    }

    @Test
    fun `a grantor hands on ordinary roles inside its own scope and time`() {
        biz.multiTenant(admin)
        val own = biz.tenant(admin)
        val other = biz.tenant(admin)
        val grantor = biz.human(admin)
        biz.member(admin, own, grantor)
        val until = biz.now().plus(Duration.ofDays(1))
        val managers = biz.standardRole(admin, BusinessSeedPins.ASSIGNMENTS_MANAGE_ID)
        val ordinary = biz.standardRole(admin, biz.ordinaryPermission(admin))
        val authority = biz.grant(grantor, managers, BusinessScope.tenant(own), validity = ValidityInterval(biz.always().validFrom, until))
        biz.granted(admin, authority, approved = true)
        val inside = ValidityInterval(biz.now(), until.minusSeconds(1))
        val grant = biz.grant(biz.human(admin), ordinary, BusinessScope.tenant(own), validity = inside)

        biz.refused(grant.copy(principalId = grantor), grantor) shouldBe denied("approval_required")
        biz.refused(grant.copy(targetScope = BusinessScope.tenant(other)), grantor) shouldBe denied("scope_escalation_refused")
        biz.refused(grant.copy(targetScope = BusinessScope.BUSINESS), grantor) shouldBe denied("scope_escalation_refused")
        val longer = ValidityInterval(inside.validFrom, until.plusSeconds(1))
        biz.refused(grant.copy(validity = longer), grantor) shouldBe denied("grant_exceeds_caller_validity")
        biz.refused(grant.copy(validity = ValidityInterval(inside.validFrom, null)), grantor) shouldBe
            denied("grant_exceeds_caller_validity")
        biz.applied(grant, grantor)
    }

    @Test
    fun `a change of a role its editor holds needs an approval`() {
        val permission = biz.ordinaryPermission(admin)
        val wider = biz.ordinaryPermission(admin)
        val roleId = biz.customRole(admin, permission)
        val toSelf = biz.grant(admin, roleId).copy(roleNamespace = BusinessRoleNamespace.CUSTOM, customRoleVersion = 1)
        biz.appliedWithApproval(toSelf, admin)
        biz.applied(biz.customVersion(roleId, setOf(permission, wider), version = 2), admin)
        val activation = BusinessAdminCommand.ActivateCustomRoleVersion(roleId, 2)

        biz.refused(activation, admin) shouldBe denied("approval_required")
        biz.appliedWithApproval(activation, admin)

        biz.applied(BusinessAdminCommand.SetCustomRoleStatus(roleId, BusinessCustomRoleStatus.DISABLED, "pause"), admin)
        biz.refused(BusinessAdminCommand.SetCustomRoleStatus(roleId, BusinessCustomRoleStatus.ACTIVE, "resume"), admin) shouldBe
            denied("approval_required")
    }

    @Test
    fun `a manifest that makes a held role privileged needs an approval`() {
        val ordinary = biz.ordinaryPermission(admin)
        val roleId = biz.standardRole(admin, ordinary)
        val holder = biz.human(admin)
        val selection = { version: Int ->
            BusinessAdminCommand.ActivateManifest(mapOf((BusinessDefinitionKind.STANDARD_ROLE to roleId) to version))
        }
        biz.granted(admin, biz.grant(holder, roleId), approved = false)
        val code = biz.role(roleId, setOf(ordinary)).code
        biz.staged(biz.role(roleId, setOf(ordinary), code, version = 2))
        biz.staged(biz.role(roleId, setOf(ordinary, BusinessSeedPins.CLIENTS_MANAGE_ID), code, version = 3))

        biz.applied(selection(2), admin)
        biz.refused(selection(3), admin) shouldBe denied("approval_required")
        biz.appliedWithApproval(selection(3), admin)
        // Taking the permission away again alters nobody who edits, and adds nothing privileged.
        biz.applied(selection(1), admin)
    }

    @Test
    fun `a session with an actor needs the acting authority for that actor`() {
        val clientId = biz.client(admin)
        val subject = biz.human(admin)
        val actor = biz.human(admin)
        biz.admitted(admin, clientId, subject)
        val session = biz.session(clientId, subject, null).copy(actorPrincipalId = actor)

        biz.refused(session, admin) shouldBe impaired("acting_authority_unconfigured")
        holds(BusinessControlledAuthorityKind.ACTING, admin)
        biz.refused(session, admin) shouldBe denied("caller_not_authorized")
        holds(BusinessControlledAuthorityKind.ACTING, actor)
        biz.applied(session, admin)
        biz.sessionState(session.sid) shouldBe "ACTIVE"
    }

    @Test
    fun `proof and session actors need their own acting authority`() {
        val proofActor = biz.human(admin)
        val sessionActor = biz.human(admin)
        val session = sessionForOrdinarySubject().copy(actorPrincipalId = sessionActor)
        val sender = Sender(admin, actor = proofActor)

        assertSessionRefusal(session, sender, impaired("acting_authority_unconfigured"))
        holds(BusinessControlledAuthorityKind.ACTING, proofActor)
        assertSessionRefusal(session, sender, denied("caller_not_authorized"))
        holds(BusinessControlledAuthorityKind.ACTING, sessionActor)
        assertSessionRefusal(session, sender, denied("caller_not_authorized"))

        holds(BusinessControlledAuthorityKind.ACTING, proofActor, sessionActor)
        val receipt = biz.applied(session, sender)
        biz.sessionState(session.sid) shouldBe "ACTIVE"
        bed.migrator.queryForObject(
            "SELECT actor_principal_id FROM business_auth.sessions WHERE sid = ?",
            UUID::class.java,
            session.sid,
        ) shouldBe sessionActor
        bed.migrator.queryForObject(
            "SELECT actor_principal_id FROM business_auth.command_receipts WHERE id = ?",
            UUID::class.java,
            receipt.receiptId,
        ) shouldBe proofActor
    }

    @Test
    fun `a proof actor must be an active human even with acting authority`() {
        val disabled = biz.human(admin)
        val service = UUID.randomUUID()
        val sessionActor = biz.human(admin)
        biz.applied(BusinessAdminCommand.CreatePrincipal(service, BusinessPrincipalKind.SERVICE, admin), admin)
        bed.migrator.update("UPDATE business_auth.principals SET status = 'DISABLED' WHERE id = ?", disabled)
        holds(BusinessControlledAuthorityKind.ACTING, disabled, service, sessionActor)
        val session = sessionForOrdinarySubject().copy(actorPrincipalId = sessionActor)

        assertSessionRefusal(session, Sender(admin, actor = disabled), denied("caller_not_authorized"))
        assertSessionRefusal(session, Sender(admin, actor = service), denied("caller_not_authorized"))
    }

    @Test
    fun `a session cannot act as its own subject`() {
        val session = sessionForOrdinarySubject()
        holds(BusinessControlledAuthorityKind.ACTING, session.subjectPrincipalId)
        assertSessionRefusal(
            session.copy(actorPrincipalId = session.subjectPrincipalId),
            Sender(admin),
            invalid("session_actor_is_subject"),
        )
    }

    private fun sessionForOrdinarySubject(): BusinessAdminCommand.CreateSession {
        val subject = biz.human(admin)
        val client = biz.client(admin)
        biz.admitted(admin, client, subject)
        return biz.session(client, subject, null)
    }

    private fun assertSessionRefusal(
        session: BusinessAdminCommand.CreateSession,
        sender: Sender,
        expected: Refusal,
    ) {
        val revision = biz.revision()
        val proof = BusinessAdminProof(sender.caller, sender.clientId, sender.actor, sender.retryId)
        val attempt = CommandAttempt(session, revision, proof)
        biz.administration.apply(session, revision, proof) shouldBe
            BusinessAdminOutcome.Rejected(expected.error, expected.reason, proof.correlationId)
        biz.count("business_auth.sessions", "sid = '${session.sid}'") shouldBe 0L
        bed.repositories.installation.findCommandReceipt(attempt.identityKey) shouldBe null
        assertDeniedAudit(proof.correlationId, expected)
        biz.revision() shouldBe revision
    }

    private fun assertDeniedAudit(
        correlationId: UUID,
        expected: Refusal,
    ) {
        val auditOutcome = if (expected.error == BusinessError.IMPAIRED) "IMPAIRED" else "DENIED"
        bed.migrator.query(
            "SELECT outcome, reason_code FROM business_auth.audit_events WHERE correlation_id = ?",
            { rs, _ -> rs.getString(1) to rs.getString(2) },
            correlationId,
        ) shouldBe listOf(auditOutcome to expected.reason)
    }

    @Test
    fun `principals manage alone cannot activate a privileged login or its own login`() {
        val manager = principalManager()
        val pending = pendingLink(admin)
        val command = BusinessAdminCommand.ActivateIdentityLink(pending, 1L)
        val before = bed.repositories.identity.findIdentityLink(pending)
        val proof = BusinessAdminProof(manager, retryId = "privileged-link")
        val refusal = denied("approval_required")

        biz.administration.apply(command, biz.revision(), proof) shouldBe
            BusinessAdminOutcome.Rejected(refusal.error, refusal.reason, proof.correlationId)
        bed.repositories.identity.findIdentityLink(pending) shouldBe before
        before?.status shouldBe "PENDING"
        assertDeniedAudit(proof.correlationId, refusal)
        biz.refused(command, admin) shouldBe refusal
    }

    @Test
    fun `a pending privileged login and an active ordinary login need no approval`() {
        val manager = principalManager()
        val ordinary = biz.human(admin)
        val ordinaryLink = pendingLink(ordinary, manager)
        biz.applied(BusinessAdminCommand.ActivateIdentityLink(ordinaryLink, 1L), manager)
        bed.repositories.identity
            .findIdentityLink(ordinaryLink)
            ?.status shouldBe "ACTIVE"
        bed.repositories.identity
            .findIdentityLink(pendingLink(admin, manager))
            ?.status shouldBe "PENDING"
    }

    @Test
    fun `activating a privileged login consumes an independent approval for that login`() {
        val manager = principalManager()
        val pending = pendingLink(admin)
        val command = BusinessAdminCommand.ActivateIdentityLink(pending, 1L)
        holds(BusinessControlledAuthorityKind.APPROVAL, admin)
        val selfApproval = biz.approve(command, manager, admin)
        biz.refused(command, Sender(manager, approvalId = selfApproval)) shouldBe denied("self_approval_refused")
        approvalStatus(selfApproval) shouldBe "APPROVED"

        val approval = biz.approve(command, manager, biz.approver(admin))
        biz.applied(command, manager, approval)
        bed.repositories.identity
            .findIdentityLink(pending)
            ?.status shouldBe "ACTIVE"
        approvalStatus(approval) shouldBe "CONSUMED"
        biz.refused(command, Sender(manager, approvalId = approval)) shouldBe conflict("approval_already_used")
    }

    @Test
    fun `only a session for the privileged subject needs approval`() {
        val manager = principalManager()
        val ordinary = sessionForOrdinarySubject()
        biz.admitted(admin, ordinary.clientId, admin)
        val privileged = ordinary.copy(sid = UUID.randomUUID(), subjectPrincipalId = admin)

        assertSessionRefusal(privileged, Sender(manager), denied("approval_required"))
        biz.applied(ordinary, manager)
        biz.sessionState(ordinary.sid) shouldBe "ACTIVE"
    }

    @Test
    fun `a future privileged grant requires approval for a login and an expired grant does not`() {
        val manager = principalManager()
        val subject = biz.human(admin)
        val grant = biz.adminGrant(subject, ValidityInterval(biz.now().plus(Duration.ofDays(1)), null))
        biz.appliedWithApproval(grant, admin)
        val command = BusinessAdminCommand.ActivateIdentityLink(pendingLink(subject, manager), 1L)
        biz.refused(command, manager) shouldBe denied("approval_required")

        bed.migrator.update(
            "UPDATE business_auth.assignments SET valid_from = clock_timestamp() - INTERVAL '2 days', " +
                "valid_until = clock_timestamp() - INTERVAL '1 day' WHERE id = ?",
            grant.assignmentId,
        ) shouldBe 1
        biz.applied(command, manager)
    }

    private fun principalManager(): UUID {
        val manager = biz.human(admin)
        val role = biz.standardRole(admin, BusinessSeedPins.PRINCIPALS_MANAGE_ID)
        biz.appliedWithApproval(biz.grant(manager, role), admin)
        return manager
    }

    private fun pendingLink(
        subject: UUID,
        @Suppress("UNUSED_PARAMETER") caller: UUID = admin,
    ): UUID {
        val id = UUID.randomUUID()
        return biz.stageVerifiedPendingLink(subject, email = "approval-$id@example.test", subject = "subject-$id", linkId = id)
    }

    @Test
    fun `the built in administrator role is recognised by its id alone`() {
        val command = BusinessAdminCommand.SetPrincipalStatus(biz.human(admin), BusinessPrincipalStatus.ACTIVE, "noop")
        biz.send(command, Sender(admin)).shouldBeInstanceOf<BusinessAdminOutcome.Applied>()
        BusinessAdminPolicy.isBuiltIn(BusinessDefinitionKind.STANDARD_ROLE, BusinessSeedConstants.ADMIN_ROLE_ID) shouldBe true
        BusinessAdminPolicy.isBuiltIn(BusinessDefinitionKind.STANDARD_ROLE, UUID.randomUUID()) shouldBe false
    }

    private companion object {
        const val NOT_DELEGABLE = "permission_not_delegable"
        const val DEFINITION_COMMANDS = 6
    }
}

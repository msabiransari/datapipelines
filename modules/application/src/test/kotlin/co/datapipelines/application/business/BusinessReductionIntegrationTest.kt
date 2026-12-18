package co.datapipelines.application.business

import co.datapipelines.authorization.AuthorityKind
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessAdminOutcome
import co.datapipelines.authorization.BusinessClientAdmissionStatus
import co.datapipelines.authorization.BusinessControlledAuthorityKind
import co.datapipelines.authorization.BusinessMembershipStatus
import co.datapipelines.authorization.BusinessPrincipalKind
import co.datapipelines.authorization.BusinessPrincipalStatus
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.TransitionAction
import co.datapipelines.authorization.TransitionAudience
import co.datapipelines.authorization.TransitionCommand
import co.datapipelines.authorization.TransitionOutcome
import co.datapipelines.authorization.TransitionPins
import co.datapipelines.authorization.VerifiedTransitionContext
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteScopeKind
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.util.UUID

/** Ending one authority goes through the transition service and through nothing else (#1292 A4). */
internal class BusinessReductionIntegrationTest : BusinessPortSuite() {
    private val admin by lazy { administrator() }
    private val clientId by lazy { biz.client(admin) }

    /** A person with an ordinary role, an admission, an active link and a session that selects the grant. */
    private inner class Holder {
        val id: UUID = biz.human(admin)
        val roleId: UUID = biz.standardRole(admin, biz.ordinaryPermission(admin))
        val assignmentId: UUID = biz.granted(admin, biz.grant(id, roleId), approved = false)
        val linkId: UUID = UUID.randomUUID()
        val sid: UUID

        init {
            biz.admitted(admin, clientId, id)
            biz.applied(BusinessAdminCommand.CreatePendingIdentityLink(linkId, id, "https://idp.example", "sub-$id"), admin)
            biz.applied(BusinessAdminCommand.ActivateIdentityLink(linkId, 1L), admin)
            sid = biz.opened(admin, biz.session(clientId, id, assignmentId))
        }

        fun revokeGrant(sourceRevision: Long = 2L) =
            BusinessAdminCommand.RevokeAssignment(assignmentId, BusinessScope.BUSINESS, sourceRevision, "left")

        fun disable() = BusinessAdminCommand.SetPrincipalStatus(id, BusinessPrincipalStatus.DISABLED, "left")

        fun revokeLink() = BusinessAdminCommand.RevokeIdentityLink(linkId, 2L, "left")

        fun admit(): WriteAdmissionOutcome = bed.admit(SampleWrite(id, clientId, assignmentId, roleId, sid).command(bed, biz.now()))
    }

    private fun assignmentStatus(id: UUID): String? =
        bed.migrator.queryForObject("SELECT status FROM business_auth.assignments WHERE id = ?", String::class.java, id)

    private fun receiptState(id: UUID): String? =
        bed.migrator.queryForObject("SELECT state FROM business_auth.command_receipts WHERE id = ?", String::class.java, id)

    private fun closedFences() = biz.count("public.write_fences", "closed")

    /** Lets the recovery worker settle the waiting write and finish every transition that can finish. */
    private fun sweep() {
        bed.migrator.update("UPDATE public.write_recovery_work SET next_attempt_at = clock_timestamp() - INTERVAL '1 second'")
        bed.recovery.runtime.tick()
    }

    @Test
    fun `without a transition service a reduction changes nothing`() {
        val holder = Holder()
        val clock = biz.revision()
        val production = bed.withoutTransitions.administration
        listOf(holder.revokeGrant(), holder.disable(), holder.revokeLink()).forEach {
            biz.refused(it, Sender(admin), production) shouldBe impaired("transition_runtime_unavailable")
        }
        biz.revision() shouldBe clock
        assignmentStatus(holder.assignmentId) shouldBe "ACTIVE"
    }

    @Test
    fun `a reduction needs a proof a human and an existing target`() {
        val holder = Holder()
        biz.refused(holder.revokeGrant(), Sender(admin, clientId = null)) shouldBe invalid("transition_proof_required")
        biz.refused(holder.revokeGrant(), Sender(admin, revision = 0L)) shouldBe conflict("authorization_revision_mismatch")
        biz.refused(holder.revokeGrant(), Sender(admin, revision = 1L)) shouldBe conflict("authorization_revision_mismatch")
        biz.refused(holder.revokeGrant(sourceRevision = 0L), admin) shouldBe invalid("source_revision_invalid")

        val service = UUID.randomUUID()
        biz.applied(BusinessAdminCommand.CreatePrincipal(service, BusinessPrincipalKind.SERVICE, admin), admin)
        biz.appliedWithApproval(biz.adminGrant(service, biz.always()), admin)
        biz.refused(holder.revokeGrant(), service) shouldBe denied("reduction_requires_human_caller")

        val unknown = UUID.randomUUID()
        val active = BusinessClientAdmissionStatus.REVOKED
        mapOf(
            BusinessAdminCommand.SetPrincipalStatus(unknown, BusinessPrincipalStatus.DISABLED, "x") to "principal_not_found",
            BusinessAdminCommand.RevokeIdentityLink(unknown, 1L, "x") to "identity_link_not_found",
            BusinessAdminCommand.SetClientEnabled(unknown, enabled = false, reason = "x") to "client_not_found",
            BusinessAdminCommand.UpsertClientAdmission(unknown, clientId, unknown, "aud", active) to "principal_not_found",
        ).forEach { (command, reason) -> withClue(command) { biz.refused(command, admin) shouldBe concealed(reason) } }
        closedFences() shouldBe 0L
    }

    @Test
    fun `each reduction ends its own row once`() {
        val already = conflict("reduction_already_applied")
        val grant = Holder()
        biz.applied(BusinessAdminCommand.DisableAssignment(grant.assignmentId, BusinessScope.BUSINESS, 2L, "pause"), admin)
        biz.refused(BusinessAdminCommand.DisableAssignment(grant.assignmentId, BusinessScope.BUSINESS, 2L, "pause"), admin) shouldBe already
        biz.applied(grant.revokeGrant(), admin)
        assignmentStatus(grant.assignmentId) shouldBe "REVOKED"
        biz.refused(BusinessAdminCommand.DisableAssignment(grant.assignmentId, BusinessScope.BUSINESS, 3L, "pause"), admin) shouldBe
            conflict("revoked_assignment_is_terminal")

        val person = Holder()
        val ended = BusinessClientAdmissionStatus.REVOKED
        val admission = BusinessAdminCommand.UpsertClientAdmission(UUID.randomUUID(), clientId, person.id, "aud", ended)
        listOf(admission, person.revokeLink(), person.disable()).forEach {
            biz.applied(it, admin)
            biz.refused(it, admin) shouldBe already
        }
        val client = BusinessAdminCommand.SetClientEnabled(clientId, enabled = false, reason = "retired")
        biz.applied(client, admin)
        biz.refused(client, admin) shouldBe already

        val revoked = BusinessAdminCommand.SetPrincipalStatus(person.id, BusinessPrincipalStatus.REVOKED, "gone")
        biz.applied(revoked, admin)
        biz.refused(person.disable(), admin) shouldBe conflict("revoked_principal_is_terminal")
        biz.count("business_auth.command_receipts", "state <> 'APPLIED'") shouldBe 0L
    }

    @Test
    fun `an older source revision ends nothing`() {
        val holder = Holder()
        val newer = biz.grant(holder.id, holder.roleId).copy(sourceRevision = 7L)
        biz.applied(holder.revokeGrant(sourceRevision = 5L), admin)
        biz.refused(newer.copy(sourceRevision = 5L), admin) shouldBe conflict("stale_source_revision")
        biz.applied(newer, admin)
        val command = BusinessAdminCommand.RevokeAssignment(newer.assignmentId, BusinessScope.BUSINESS, 6L, "late")
        biz.refused(command, admin) shouldBe conflict("stale_source_revision")
    }

    @Test
    fun `a waiting reduction is pending until the worker settles the write and then keeps its receipt`() {
        val holder = Holder()
        holder.admit().shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
        val command = holder.revokeGrant()
        val sender = Sender(admin, revision = biz.revision(), retryId = "revoke-grant")

        val pending = biz.send(command, sender).shouldBeInstanceOf<BusinessAdminOutcome.Pending>()
        receiptState(pending.receipt.receiptId) shouldBe "PENDING"
        val again = biz.send(command, sender).shouldBeInstanceOf<BusinessAdminOutcome.Pending>()
        again.receipt.receiptId shouldBe pending.receipt.receiptId

        sweep()

        receiptState(pending.receipt.receiptId) shouldBe "APPLIED"
        val done = biz.applied(command, sender)
        done.receiptId shouldBe pending.receipt.receiptId
        done.replayed shouldBe true
    }

    @Test
    fun `a transition that fails settles its receipt rejected on the retry and reopens nothing`() {
        val holder = Holder()
        holder.admit().shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
        val first = Sender(admin, revision = biz.revision(), retryId = "revoke-link")
        val link = biz.send(holder.revokeLink(), first).shouldBeInstanceOf<BusinessAdminOutcome.Pending>()
        // The principal's fence is closed already, so this one is written without a new close.
        val second = Sender(admin, revision = biz.revision(), retryId = "disable-person")
        val person = biz.send(holder.disable(), second).shouldBeInstanceOf<BusinessAdminOutcome.Pending>()

        sweep()
        sweep()

        val answer = biz.refused(holder.revokeLink(), first)
        answer.reason shouldBe "transition_failed"
        receiptState(link.receipt.receiptId) shouldBe "REJECTED"
        biz.refused(holder.revokeLink(), first) shouldBe answer
        biz.count("business_auth.identity_links", "id = '${holder.linkId}' AND status = 'REVOKED'") shouldBe 1L
        receiptState(person.receipt.receiptId) shouldBe "APPLIED"
        biz.count("business_auth.command_receipts", "state = 'PENDING'") shouldBe 0L
    }

    @Test
    fun `an authority nobody asked to end through a command is not closed`() {
        val holder = Holder()
        val transitions = bed.recovery.transitions
        val ids = mapOf(holder.assignmentId to "authority_revision_stale", UUID.randomUUID() to "authority_not_found")
        ids.keys.forEach { id ->
            val command = grantRemoval(id)
            transitions.begin(command, context(revision = 1L)).shouldBeInstanceOf<TransitionOutcome.Rejected>()
        }
        transitions
            .begin(grantRemoval(holder.assignmentId, biz.revision()), context(biz.revision()))
            .shouldBeInstanceOf<TransitionOutcome.Rejected>()
        closedFences() shouldBe 0L
        biz.count("public.write_transitions") shouldBe 0L
        assignmentStatus(holder.assignmentId) shouldBe "ACTIVE"
    }

    private fun grantRemoval(
        id: UUID,
        revision: Long = 1L,
    ) = TransitionCommand(
        action = TransitionAction.GRANT_REMOVAL,
        retryId = "direct-$id-$revision",
        closure = ClosureScope.Authority("business", AuthorityKind.GRANT, id.toString()),
        expectedRevision = revision,
        targetRef = "business:assignment.revoke:$id",
        pins = TransitionPins(sourceId = id.toString(), sourceRevision = revision, grantPins = listOf(id.toString())),
    )

    private fun context(revision: Long) =
        VerifiedTransitionContext(
            audience = TransitionAudience.BUSINESS,
            callerKind = WriteCallerKind.HUMAN,
            callerId = admin.toString(),
            clientId = BusinessScenario.OPERATOR_CLIENT.toString(),
            subjectId = admin.toString(),
            actorId = null,
            sid = null,
            namespace = "business",
            scope = WriteScopeKind.BUSINESS,
            tenantId = null,
            workspaceId = null,
            activeTargetRef = "business:administration",
            activeRevision = revision,
            verifiedProofDigest = BusinessScenario.digestOf("direct"),
        )

    @Test
    fun `a membership ends in its tenant through a caller who covers that tenant`() {
        biz.multiTenant(admin)
        val tenantId = biz.tenant(admin)
        val member = biz.human(admin)
        biz.member(admin, tenantId, member)
        val actor = biz.human(admin)
        holds(BusinessControlledAuthorityKind.ACTING, actor)
        val ended =
            BusinessAdminCommand.UpsertMembership(
                UUID.randomUUID(),
                tenantId,
                member,
                BusinessMembershipStatus.DISABLED,
                biz.always(),
            )

        biz.applied(ended, Sender(admin, actor = actor))

        biz.refused(ended, admin) shouldBe conflict("reduction_already_applied")
        biz.count("business_auth.memberships", "principal_id = '$member' AND status = 'DISABLED'") shouldBe 1L
    }
}

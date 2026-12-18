package co.datapipelines.application.business

import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessAdminOutcome
import co.datapipelines.authorization.BusinessControlledAuthorityKind
import co.datapipelines.authorization.BusinessMembershipStatus
import co.datapipelines.authorization.BusinessPrincipalKind
import co.datapipelines.authorization.BusinessPrincipalStatus
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessSeedPins
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.UUID

/** What a caller may do is read from the stored rows and decided against the stored target (#1292 A2). */
internal class BusinessCallerAuthorityIntegrationTest : BusinessPortSuite() {
    private val admin by lazy { administrator() }

    private fun newPrincipal() = BusinessAdminCommand.CreatePrincipal(UUID.randomUUID(), BusinessPrincipalKind.HUMAN)

    @Test
    fun `an unknown caller cannot grant the administrator role`() {
        val user = biz.human(admin)
        val before = biz.count("business_auth.assignments")

        biz.refused(biz.adminGrant(user, biz.always()), UUID.randomUUID()) shouldBe denied(NOT_AUTHORIZED)

        biz.count("business_auth.assignments") shouldBe before
    }

    @Test
    fun `a person without a grant is refused every command there is`() {
        val nobody = biz.human(admin)
        BusinessControlledAuthorityKind.entries.forEach { holds(it) }
        val commands = BusinessCommandSamples.bySource(biz).values.flatten()

        commands.forEach { command ->
            withClue(command.commandKind) { biz.refused(command, nobody) shouldBe denied(NOT_AUTHORIZED) }
        }

        val known = BusinessAdminCommand::class.java.declaredClasses.filter { BusinessAdminCommand::class.java.isAssignableFrom(it) }
        commands.map { it.javaClass }.toSet() shouldBe known.toSet()
        known.size shouldBe COMMAND_COUNT
    }

    @Test
    fun `an expired grant admits nothing`() {
        biz.multiTenant(admin)
        bed.migrator.update("UPDATE business_auth.assignments SET valid_until = clock_timestamp() WHERE principal_id = ?", admin)

        biz.refused(BusinessAdminCommand.CreateTenant(UUID.randomUUID(), "late", "Late"), admin) shouldBe denied(NOT_AUTHORIZED)
    }

    @Test
    fun `a disabled caller and a service whose owner is disabled are refused`() {
        val second = biz.secondAdmin(admin)
        val owner = biz.human(admin)
        val service = UUID.randomUUID()
        biz.applied(BusinessAdminCommand.CreatePrincipal(service, BusinessPrincipalKind.SERVICE, owner), admin)
        biz.appliedWithApproval(biz.adminGrant(service, biz.always()), admin)
        biz.applied(newPrincipal(), service)

        listOf(second, owner).forEach {
            biz.applied(BusinessAdminCommand.SetPrincipalStatus(it, BusinessPrincipalStatus.DISABLED, "left"), admin)
        }

        biz.refused(newPrincipal(), second) shouldBe denied(NOT_AUTHORIZED)
        biz.refused(newPrincipal(), service) shouldBe denied(NOT_AUTHORIZED)
    }

    @ParameterizedTest
    @ValueSource(strings = ["tenants.manage", "principals.manage", "clients.manage", "services.manage", "assignments.manage"])
    fun `one permission admits its own commands and nobody elses`(permission: String) {
        val permissionId =
            BusinessSeedPins.SEEDED_ADMIN_PERMISSIONS.entries
                .single { it.value == permission }
                .key
        val holder = biz.human(admin)
        val roleId = biz.standardRole(admin, permissionId)
        biz.granted(admin, biz.grant(holder, roleId), approved = true)
        BusinessControlledAuthorityKind.entries.forEach { holds(it, admin) }
        val commands = BusinessCommandSamples.bySource(biz)
        val ownCommand =
            if (permission == BusinessAdminPolicy.ASSIGNMENTS_MANAGE) {
                biz.grant(biz.human(admin), biz.standardRole(admin, biz.ordinaryPermission(admin)))
            } else {
                commands.getValue(permission).first()
            }

        biz.applied(ownCommand, holder)

        (commands - permission).forEach { (source, others) ->
            withClue(source) { biz.refused(others.first(), holder) shouldBe denied(NOT_AUTHORIZED) }
        }
    }

    @Test
    fun `a holder in one tenant cannot revoke a business wide assignment and cannot tell that it exists`() {
        val (holder, tenantId) = tenantAssignmentManager()
        val target = biz.assignmentOf(admin)
        val scope = BusinessScope.tenant(tenantId)

        val answer = biz.refused(BusinessAdminCommand.RevokeAssignment(target, scope, 2L, "grab"), holder)

        answer shouldBe concealed("assignment_not_found")
        answer shouldBe biz.refused(BusinessAdminCommand.RevokeAssignment(UUID.randomUUID(), scope, 2L, "grab"), holder)
        answer shouldBe biz.refused(BusinessAdminCommand.DisableAssignment(target, BusinessScope.BUSINESS, 2L, "grab"), holder)
        biz.count("business_auth.assignments", "id = '$target' AND status = 'ACTIVE'") shouldBe 1L
    }

    @Test
    fun `a scope that is not the stored one names no assignment even for an administrator`() {
        val (holder, tenantId) = tenantAssignmentManager()
        val target = biz.assignmentOf(holder)

        biz.refused(BusinessAdminCommand.RevokeAssignment(target, BusinessScope.BUSINESS, 2L, "typo"), admin) shouldBe
            concealed("assignment_not_found")
        biz.applied(BusinessAdminCommand.RevokeAssignment(target, BusinessScope.tenant(tenantId), 2L, "done"), admin)
    }

    @Test
    fun `a tenant grant without a current membership admits nothing`() {
        val (holder, tenantId) = tenantAssignmentManager()
        val scope = BusinessScope.tenant(tenantId)
        bed.migrator.update("UPDATE business_auth.memberships SET status = 'DISABLED' WHERE principal_id = ?", holder)

        biz.refused(BusinessAdminCommand.RevokeAssignment(UUID.randomUUID(), scope, 2L, "late"), holder) shouldBe denied(NOT_AUTHORIZED)
        biz.count("business_auth.memberships", "status = '${BusinessMembershipStatus.DISABLED.wire}'") shouldBe 1L
    }

    @Test
    fun `a repeat is answered with its receipt only while the caller still holds the authority`() {
        val second = biz.secondAdmin(admin)
        val command = newPrincipal()
        val sender = Sender(second, revision = biz.revision(), retryId = "same-command")
        val first = biz.applied(command, sender)

        val repeated = biz.applied(command, sender)
        repeated.replayed shouldBe true
        repeated.receiptId shouldBe first.receiptId

        val grant = biz.assignmentOf(second)
        biz.applied(BusinessAdminCommand.RevokeAssignment(grant, BusinessScope.BUSINESS, 2L, "left"), admin)
        biz.refused(command, sender) shouldBe denied(NOT_AUTHORIZED)
    }

    @Test
    fun `a rejected receipt is repeated as the refusal it stored`() {
        val command = newPrincipal()
        val sender = Sender(admin, revision = biz.revision(), retryId = "was-rejected")
        val receiptId = biz.applied(command, sender).receiptId
        bed.migrator.update(
            "UPDATE business_auth.command_receipts SET state = 'REJECTED', result_ref = ? WHERE id = ?",
            BusinessReceipts.rejectionRef(OpResult.Fail(conflict("").error, "stored_reason")),
            receiptId,
        )

        biz.refused(command, sender) shouldBe conflict("stored_reason")
    }

    @Test
    fun `a caller acted for needs an active human actor who holds the acting authority`() {
        val actor = biz.human(admin)
        biz.refused(newPrincipal(), Sender(admin, actor = actor)) shouldBe impaired("acting_authority_unconfigured")
        holds(BusinessControlledAuthorityKind.ACTING)
        biz.refused(newPrincipal(), Sender(admin, actor = actor)) shouldBe denied(NOT_AUTHORIZED)
        holds(BusinessControlledAuthorityKind.ACTING, actor)
        biz.applied(newPrincipal(), Sender(admin, actor = actor))
        biz.refused(newPrincipal(), Sender(admin, actor = UUID.randomUUID())) shouldBe denied(NOT_AUTHORIZED)
    }

    @Test
    fun `the same retry id with another command is a conflict`() {
        val sender = Sender(admin, retryId = "reused")
        biz.send(newPrincipal(), sender).shouldBeInstanceOf<BusinessAdminOutcome.Applied>()

        biz.refused(newPrincipal(), sender) shouldBe conflict("idempotency_digest_mismatch")
    }

    /** A person who manages assignments in one new tenant only. */
    private fun tenantAssignmentManager(): Pair<UUID, UUID> {
        biz.multiTenant(admin)
        val tenantId = biz.tenant(admin)
        val holder = biz.human(admin)
        biz.member(admin, tenantId, holder)
        val roleId = biz.standardRole(admin, BusinessSeedPins.ASSIGNMENTS_MANAGE_ID)
        biz.granted(admin, biz.grant(holder, roleId, BusinessScope.tenant(tenantId)), approved = true)
        return holder to tenantId
    }

    private companion object {
        const val NOT_AUTHORIZED = "caller_not_authorized"
        const val COMMAND_COUNT = 28
    }
}

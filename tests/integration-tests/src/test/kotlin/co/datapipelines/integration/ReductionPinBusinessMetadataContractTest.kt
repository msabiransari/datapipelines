package co.datapipelines.integration

import co.datapipelines.auth.business.BusinessReductionTarget
import co.datapipelines.authorization.AuthorityKind
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessAdminOutcome
import co.datapipelines.authorization.BusinessClientAdmissionStatus
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessMembershipStatus
import co.datapipelines.authorization.BusinessPrincipalStatus
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteFenceTargets
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import java.util.UUID

/** A reduction settles only while its exact stored row version is still present. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReductionPinBusinessMetadataContractTest {
    private val database by lazy { SharedE2e.scratchDatabase("business_reduction_pins_1292") }
    private val harness by lazy { BusinessMetadataContractHarness(database) }

    @BeforeAll
    fun startDatabase() {
        harness.provisionAndMigrate()
    }

    private data class Target(
        val command: BusinessAdminCommand,
        val id: UUID,
        val table: String,
        val state: String = "status",
        val revision: String = "revision",
    )

    @ParameterizedTest
    @EnumSource(
        BusinessReductionTarget::class,
        names = ["ASSIGNMENT", "PRINCIPAL", "IDENTITY_LINK", "MEMBERSHIP", "CLIENT_ADMISSION", "CLIENT"],
    )
    fun `each reduction stores the state and revision from its own row`(kind: BusinessReductionTarget) {
        harness.inReductionDeployment {
            val target = target(kind)
            val commands =
                if (kind == BusinessReductionTarget.ASSIGNMENT) {
                    listOf(disable(target.id), target.command)
                } else {
                    listOf(target.command)
                }
            commands.forEach { command ->
                val receipt = biz.applied(command, admin)
                val row =
                    biz.text(
                        "SELECT ${target.state} || ':' || ${target.revision} FROM business_auth.${target.table} WHERE id = ?",
                        target.id,
                    )
                receipt.resultRef shouldBe "${kind.wire}:${target.id}:$row"
                biz.text("SELECT result_ref FROM business_auth.command_receipts WHERE id = ?", receipt.receiptId) shouldBe receipt.resultRef
            }
        }
    }

    private fun ReductionContractDeployment.target(kind: BusinessReductionTarget): Target {
        val person = holder()
        return when (kind) {
            BusinessReductionTarget.ASSIGNMENT -> {
                Target(revoke(person.assignmentId, sourceRevision = 3L), person.assignmentId, "assignments", revision = "grant_revision")
            }

            BusinessReductionTarget.PRINCIPAL -> {
                Target(
                    BusinessAdminCommand.SetPrincipalStatus(person.id, BusinessPrincipalStatus.DISABLED, "left"),
                    person.id,
                    "principals",
                )
            }

            BusinessReductionTarget.IDENTITY_LINK -> {
                val link =
                    biz.stageVerifiedPendingLink(
                        principalId = person.id,
                        email = "pin-${UUID.randomUUID()}@example.test",
                        subject = "person-${UUID.randomUUID()}",
                    )
                Target(BusinessAdminCommand.RevokeIdentityLink(link, 2L, "left"), link, "identity_links")
            }

            BusinessReductionTarget.MEMBERSHIP -> {
                val (member, end) = membership()
                Target(end, member, "memberships")
            }

            BusinessReductionTarget.CLIENT_ADMISSION -> {
                val admission = first.repositories.identity.findClientAdmission(client, person.id, BusinessContractScenario.AUDIENCE)
                val id = requireNotNull(admission).id
                val end =
                    BusinessAdminCommand.UpsertClientAdmission(
                        id,
                        client,
                        person.id,
                        BusinessContractScenario.AUDIENCE,
                        BusinessClientAdmissionStatus.REVOKED,
                    )
                Target(end, id, "client_admissions")
            }

            BusinessReductionTarget.CLIENT -> {
                Target(
                    BusinessAdminCommand.SetClientEnabled(client, enabled = false, reason = "left"),
                    client,
                    "clients",
                    state = "CASE WHEN enabled THEN 'ENABLED' ELSE 'DISABLED' END",
                )
            }

            // A registry command's pin (#1293 R2-D5) is asserted by the registry contract suite, not by a #1292 command.
            BusinessReductionTarget.PROVIDER, BusinessReductionTarget.PROVIDER_SYSTEM, BusinessReductionTarget.PROVIDER_BINDING,
            BusinessReductionTarget.CLIENT_PROFILE, BusinessReductionTarget.CLIENT_AUDIENCE, BusinessReductionTarget.CLIENT_REDIRECT,
            BusinessReductionTarget.SERVICE_KEY, BusinessReductionTarget.ADMISSION_SCOPE,
            BusinessReductionTarget.ENTRY_APPROVAL, BusinessReductionTarget.SYSTEM_ENTRY, BusinessReductionTarget.CLIENT_ENTRY,
            -> {
                error("$kind is a registry target")
            }
        }
    }

    private fun ReductionContractDeployment.membership(): Pair<UUID, BusinessAdminCommand.UpsertMembership> {
        biz.applied(BusinessAdminCommand.SetMultiTenantMode(enabled = true), admin)
        val tenant = biz.tenant(admin)
        val person = holder(BusinessScope.tenant(tenant))
        val membership = requireNotNull(first.repositories.identity.findMembership(tenant, person.id))
        return membership.id to biz.membership(tenant, person.id, BusinessMembershipStatus.DISABLED)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `an unchanged assignment or membership settles the pending receipt`(endMembership: Boolean) {
        harness.inReductionDeployment {
            val (person, command) = pendingTarget(endMembership)
            biz.admit(person).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            val pending = biz.send(command, ContractSender(admin)).shouldBeInstanceOf<BusinessAdminOutcome.Pending>()

            biz.sweep(second)

            biz.receiptState(pending.receipt.receiptId) shouldBe "APPLIED"
        }
    }

    @Test
    fun `changing a disabled grant to a revoked grant prevents its earlier receipt from settling applied`() {
        harness.inReductionDeployment {
            val person = holder()
            val command = disable(person.assignmentId)
            biz.admit(person).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            val sender = ContractSender(admin, revision = biz.revision())
            val pending = biz.send(command, sender).shouldBeInstanceOf<BusinessAdminOutcome.Pending>()
            biz
                .send(
                    revoke(person.assignmentId, sourceRevision = 3L),
                    ContractSender(admin),
                ).shouldBeInstanceOf<BusinessAdminOutcome.Pending>()
            biz.assignmentState(person.assignmentId) shouldBe "REVOKED"

            assertFailedPin(command, sender, pending, person, AuthorityKind.GRANT)
        }
    }

    @Test
    fun `an inactive grant row change alone prevents finalization`() {
        harness.inReductionDeployment {
            val person = holder()
            val command = disable(person.assignmentId)
            biz.admit(person).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            val sender = ContractSender(admin, revision = biz.revision())
            val pending = biz.send(command, sender).shouldBeInstanceOf<BusinessAdminOutcome.Pending>()

            // A second transition would claim the same fence and independently refuse the first finalization.
            harness.migrator.update(
                """
                UPDATE business_auth.assignments
                   SET status = 'REVOKED', revoked_at = clock_timestamp(), grant_revision = grant_revision + 1
                 WHERE id = ? AND status = 'DISABLED'
                """,
                person.assignmentId,
            ) shouldBe 1
            val fence =
                ClosureScope
                    .Authority(
                        "business",
                        AuthorityKind.GRANT,
                        person.assignmentId.toString(),
                    ).fenceTargets("business")
                    .single()
            val key = harness.digests.fenceKey(fence).bytes()
            harness.migrator
                .queryForObject(
                    "SELECT count(*) FROM public.write_transition_fences WHERE fence_key = ?",
                    Long::class.java,
                    key,
                ).shouldBe(1L)
            biz.assignmentState(person.assignmentId) shouldBe "REVOKED"

            assertFailedPin(command, sender, pending, person, AuthorityKind.GRANT)
        }
    }

    @Test
    fun `a membership revision change in the same state prevents finalization`() {
        harness.inReductionDeployment {
            val (person, command) = pendingTarget(endMembership = true)
            biz.admit(person).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            val sender = ContractSender(admin, revision = biz.revision())
            val pending = biz.send(command, sender).shouldBeInstanceOf<BusinessAdminOutcome.Pending>()
            harness.migrator.update(
                "UPDATE business_auth.memberships SET revision = revision + 1 " +
                    "WHERE tenant_id = ? AND principal_id = ? AND status = 'DISABLED'",
                person.scope.tenantId,
                person.id,
            ) shouldBe 1

            assertFailedPin(command, sender, pending, person, AuthorityKind.BINDING)
        }
    }

    @Test
    fun `another grant of the same person does not drift the pinned row`() {
        harness.inReductionDeployment {
            val person = holder()
            val other = biz.grant(person.id, biz.ordinaryRole(admin)).also { biz.applied(it, admin) }
            biz.admit(person).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            val pending = biz.send(revoke(person.assignmentId), ContractSender(admin)).shouldBeInstanceOf<BusinessAdminOutcome.Pending>()

            biz.applied(revoke(other.assignmentId), admin)
            biz.sweep(second)

            biz.receiptState(pending.receipt.receiptId) shouldBe "APPLIED"
        }
    }

    @Test
    fun `a three segment reduction reference cannot finalize its transition`() {
        harness.inReductionDeployment {
            val person = holder()
            biz.admit(person).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            val sender = ContractSender(admin, revision = biz.revision())
            val command = revoke(person.assignmentId)
            val pending = biz.send(command, sender).shouldBeInstanceOf<BusinessAdminOutcome.Pending>()
            harness.migrator.update(
                "UPDATE business_auth.command_receipts SET result_ref = ? WHERE id = ?",
                "assignment:${person.assignmentId}:REVOKED",
                pending.receipt.receiptId,
            ) shouldBe 1

            assertFailedPin(command, sender, pending, person, AuthorityKind.GRANT)
        }
    }

    private fun ReductionContractDeployment.pendingTarget(endMembership: Boolean): Pair<ContractHolder, BusinessAdminCommand> =
        if (endMembership) {
            biz.applied(BusinessAdminCommand.SetMultiTenantMode(enabled = true), admin)
            val tenant = biz.tenant(admin)
            val person = holder(BusinessScope.tenant(tenant))
            person to biz.membership(tenant, person.id, BusinessMembershipStatus.DISABLED)
        } else {
            val person = holder()
            person to revoke(person.assignmentId)
        }

    private fun ReductionContractDeployment.assertFailedPin(
        command: BusinessAdminCommand,
        sender: ContractSender,
        pending: BusinessAdminOutcome.Pending,
        person: ContractHolder,
        kind: AuthorityKind,
    ) {
        biz.sweep(second)
        val id = pending.receipt.receiptId
        biz.receiptState(id) shouldBe "PENDING"
        biz.refusal(biz.send(command, sender, second)) shouldBe ContractRefusal(BusinessError.CONTEXT_CHANGED, "transition_failed")
        biz.receiptState(id) shouldBe "REJECTED"

        val fences =
            when (kind) {
                AuthorityKind.BINDING -> setOf(WriteFenceTargets.membership("business", person.id, requireNotNull(person.scope.tenantId)))
                AuthorityKind.GRANT -> ClosureScope.Authority("business", kind, person.assignmentId.toString()).fenceTargets("business")
                else -> ClosureScope.Authority("business", kind, person.id.toString()).fenceTargets("business")
            }
        fences.forEach { fence ->
            val key = harness.digests.fenceKey(fence).bytes()
            harness.migrator.queryForObject("SELECT closed FROM public.write_fences WHERE fence_key = ?", Boolean::class.java, key) shouldBe
                true
        }
        biz.admit(person, second) shouldBe WriteAdmissionOutcome.Denied(reason = "fence_closed")
    }

    private fun disable(grant: UUID) = BusinessAdminCommand.DisableAssignment(grant, BusinessScope.BUSINESS, 2L, "left")
}

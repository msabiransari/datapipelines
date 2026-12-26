package co.datapipelines.application.oauth

import co.datapipelines.application.business.Sender
import co.datapipelines.application.registry.RegistryRig
import co.datapipelines.authorization.AuthorityKind
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessAdminOutcome
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.ResolvedTargetScope
import co.datapipelines.authorization.TransitionOutcome
import co.datapipelines.authorization.WriteAdmissionOutcome
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test

/**
 * An administrator's own reduction, through the public transition service, finds the write an OAuth grant already has under
 * way, waits for exactly that decision, and stops the next one (#1239 §A.4). On both sides, and another person's write is
 * no part of it.
 */
class OauthHeldDecisionIntegrationTest {
    @Test
    fun `closing a System member waits for the write their grant has under way, and not for the service's`() {
        SystemWriteRig.use { rig ->
            val transitions = rig.world.fixture
            val command = rig.command(rig.verified(rig.world.memberBearer()), "w1")
            val held =
                rig
                    .admit(command)
                    .shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
                    .record.decisionId
            rig.world.access.admissions
                .remove(rig.world.admissionOf(rig.world.service).id)
            rig.world.admit(rig.world.service, rig.world.serviceUser, null, listOf(SystemOauthWorld.action(SystemWriteRig.ACTION)))
            val service = rig.command(rig.verified(rig.world.serviceBearer()), "s1")
            rig.admit(service).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            val closure = ClosureScope.Authority("system", AuthorityKind.PRINCIPAL, rig.world.member.toString())
            transitions.seedAuthorityScope(closure, ResolvedTargetScope.Workspace(rig.world.workspace.toString()))
            val begun = transitions.transitions.begin(transitions.invalidation("disable", closure), transitions.systemAdmin())
            val pending = begun.shouldBeInstanceOf<TransitionOutcome.Pending>()
            rig.world.linked() shouldBe listOf("${pending.transitionId}|$held")
            rig.admit(command.copy(retryKey = "w2")) shouldBe WriteAdmissionOutcome.Denied(reason = "fence_closed")
            withClue("the service writes on") {
                rig.admit(service.copy(retryKey = "s2")).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            }
        }
    }

    @Test
    fun `revoking a Business assignment waits for the write its grant has under way`() {
        RegistryRig().use { rig ->
            BusinessWriteRig.use(BusinessDelegationWorld(rig)) { writes ->
                val people = writes.world.people
                val command = writes.command(writes.verified(), "w1")
                val held = writes.admitted(command).record.decisionId
                val assignment = people.biz.assignmentOf(writes.world.person.principalId)
                val pending =
                    people.biz
                        .send(
                            BusinessAdminCommand.RevokeAssignment(assignment, BusinessScope.BUSINESS, 1L, "left"),
                            Sender(people.entries.admin),
                        ).shouldBeInstanceOf<BusinessAdminOutcome.Pending>()
                rig.bed.migrator.queryForList(LINKED, String::class.java) shouldBe listOf("${pending.transitionId}|$held")
                writes.admit(command.copy(retryKey = "w2")).shouldBeInstanceOf<WriteAdmissionOutcome.Denied>()
            }
        }
    }

    private fun SystemOauthWorld.linked(): List<String?> = owner.queryForList(LINKED, String::class.java)

    private companion object {
        const val LINKED = "SELECT transition_id || '|' || decision_id FROM public.write_transition_decisions"
    }
}

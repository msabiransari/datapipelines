package co.datapipelines.application.oauth

import co.datapipelines.application.registry.RegistryRig
import co.datapipelines.authorization.ClientSideVerdict
import co.datapipelines.authorization.IssuanceGrant
import co.datapipelines.authorization.TransitionAction
import co.datapipelines.authorization.TransitionPins
import co.datapipelines.authorization.TransitionView
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteScopeKind
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.util.UUID

/** The one credential issuance of a completed context switch is authorized for the session it left behind only (#1239 §A.4). */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BusinessCredentialIssuanceIntegrationTest {
    private val rig = RegistryRig()
    private val inExchange = TransactionTemplate(rig.bed.transactionManager)

    @AfterAll
    fun close() = rig.close()

    @Test
    fun `the session in the state its transition committed is authorized once, in the exchange's own transaction`() {
        val world = BusinessDelegationWorld(rig)
        val family =
            rig.bed.migrator.queryForObject(
                "SELECT id FROM business_auth.oauth_families WHERE session_id = ? AND kind = 'code_child'",
                UUID::class.java,
                world.session.sid,
            )
        val view = world.switched()
        world.authorize(view) shouldBe IssuanceGrant(view.transitionId, view.pendingRevision, requireNotNull(family))
        withClue("outside a transaction nothing could be taken back") {
            shouldThrow<IllegalStateException> { world.issuance().authorize(view) }.message shouldContain "unavailable"
        }
    }

    @Test
    fun `whatever is not that session is refused and takes the exchange back`() {
        val world = BusinessDelegationWorld(rig)
        val view = world.switched()
        mapOf(
            "not_a_business_context_switch" to view.copy(action = TransitionAction.ACTING_START),
            "not_a_business_context_switch " to view.copy(namespace = "system"),
            "session_missing" to view.copy(sid = null),
            "session_moved" to view.copy(pendingRevision = view.pendingRevision + 1),
            "session_mismatch" to view.copy(subjectId = UUID.randomUUID().toString()),
            "session_mismatch " to view.copy(clientId = UUID.randomUUID().toString()),
            "target_mismatch" to view.copy(pins = view.pins.copy(targetId = UUID.randomUUID().toString())),
            "target_mismatch " to view.copy(pins = view.pins.copy(targetRevision = 99)),
        ).forEach { (reason, altered) ->
            withClue(reason) { shouldThrow<IllegalStateException> { world.authorize(altered) }.message shouldContain reason.trim() }
        }
        world.people.side.verdict = ClientSideVerdict.Unavailable("closed")
        shouldThrow<IllegalStateException> { world.authorize(view) }.message shouldContain "issuance unavailable"
        world.people.side.verdict = ClientSideVerdict.Open
        world.authorize(view)
        world.sql("UPDATE business_auth.sessions SET state = 'REVOKED', ended_at = now() WHERE sid = ?", world.session.sid)
        shouldThrow<IllegalStateException> { world.authorize(view) }.message shouldContain "issuance refused"
    }

    private fun BusinessDelegationWorld.issuance() = BusinessOauthFacade.credentialIssuance(people.replicaA.spec)

    private fun BusinessDelegationWorld.authorize(view: TransitionView): IssuanceGrant? = inExchange.execute { issuance().authorize(view) }

    /** The view of a switch that ended in the very state this session is in, as #1294's applier will leave it. */
    private fun BusinessDelegationWorld.switched(): TransitionView {
        val selection = requireNotNull(session.selection)
        val subject = person.principalId.toString()
        return TransitionView(
            transitionId = UUID.randomUUID(),
            action = TransitionAction.CONTEXT_SWITCH,
            namespace = "business",
            callerKind = WriteCallerKind.HUMAN,
            callerId = subject,
            clientId = session.clientId.toString(),
            subjectId = subject,
            actorId = null,
            sid = session.sid,
            scope = WriteScopeKind.BUSINESS,
            tenantId = null,
            workspaceId = null,
            targetRef = "business",
            pins =
                TransitionPins(
                    sourceId = "another-assignment",
                    sourceRevision = 1,
                    targetId = selection.assignmentId.toString(),
                    targetRevision = selection.assignmentRevision,
                ),
            expectedRevision = session.sessionRevision,
            pendingRevision = session.sessionRevision,
            createdAt = Instant.now(),
        )
    }
}

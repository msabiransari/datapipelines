package co.datapipelines.authorization

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

class TransitionContractTest {
    private val sid = UUID.fromString("00000000-0000-4000-8000-000000000005")
    private val transitionId = UUID.fromString("00000000-0000-4000-8000-000000000600")
    private val digest = Digest32.of(ByteArray(32) { 0x02 })
    private val pins =
        TransitionPins(sourceId = "tenant-1", sourceRevision = 1, targetId = "tenant-2", targetRevision = 1, grantPins = listOf("g"))

    @Test
    fun `enums round-trip their wire values and refuse unknown ones`() {
        TransitionAction.entries.forEach { assertEquals(it, TransitionAction.fromWire(it.wire)) }
        TransitionProofKind.entries.forEach { assertEquals(it, TransitionProofKind.fromWire(it.wire)) }
        TransitionLifecycle.entries.forEach { assertEquals(it, TransitionLifecycle.fromWire(it.wire)) }
        assertThrows(IllegalArgumentException::class.java) { TransitionAction.fromWire("context.reselect") }
        assertThrows(IllegalArgumentException::class.java) { TransitionProofKind.fromWire("cookie") }
        assertThrows(IllegalArgumentException::class.java) { TransitionLifecycle.fromWire("unknown") }
        assertNull(TransitionLifecycle.FAILED.stage)
        assertEquals(TransitionStage.TERMINATED, TransitionLifecycle.TERMINATED.stage)
        assertTrue(TransitionAction.LOGOUT.terminates && TransitionAction.ACTING_END.terminates)
        assertTrue(TransitionAction.CONTEXT_SWITCH.exchangesCredential && TransitionAction.ACTING_START.exchangesCredential)
        assertEquals(
            setOf(TransitionAction.GRANT_REMOVAL, TransitionAction.AUTHORITY_INVALIDATION, TransitionAction.ACCESS_REDUCTION),
            TransitionAction.entries.filter { it.proofKind == TransitionProofKind.ADMIN }.toSet(),
        )
        assertTrue(TransitionProofKind.BROWSER.purpose != TransitionProofKind.ADMIN.purpose)
        assertEquals("/api/system/v1/transitions/$transitionId", TransitionAudience.SYSTEM.statusUrl(transitionId))
        assertEquals("/api/business/v1/transitions/$transitionId", TransitionAudience.BUSINESS.statusUrl(transitionId))
        assertEquals(BindingKind.entries.map { it.wire }.toSet(), setOf("role", "policy", "operation", "scope"))
        assertEquals(AuthorityKind.entries.map { it.wire }.toSet(), setOf("principal", "grant", "client", "binding"))
    }

    @Test
    fun `closure scopes derive the fences of every matching device`() {
        assertEquals(
            setOf(FenceTarget("business:1", FenceDimension.SESSION, listOf(sid.toString()))),
            ClosureScope.Session(sid).fenceTargets("business:1"),
        )
        val principal = ClosureScope.Authority("business:1", AuthorityKind.PRINCIPAL, "user-1").fenceTargets("ignored")
        assertEquals(
            setOf(FenceDimension.PRINCIPAL, FenceDimension.ACTOR, FenceDimension.DELEGATION),
            principal.map { it.dimension }.toSet(),
        )
        assertTrue(principal.all { it.authorityNamespace == "business:1" && it.stableIds == listOf("user-1") })
        val reduction =
            ClosureScope.Reduction(setOf(ReductionBinding(BindingKind.ROLE, "r1", 2), ReductionBinding(BindingKind.POLICY, "p1", 3)))
        assertEquals(
            setOf(listOf("role:r1"), listOf("policy:p1")),
            reduction.fenceTargets("business:1").map { it.stableIds }.toSet(),
        )
        assertEquals(
            reduction.fenceTargets("business:1").first { it.stableIds == listOf("role:r1") },
            ClosureScope.Authority("business:1", AuthorityKind.BINDING, "role:r1").fenceTargets("business:1").single(),
        )
        assertThrows(IllegalArgumentException::class.java) { ClosureScope.Reduction(emptySet()) }
        assertThrows(IllegalArgumentException::class.java) { ClosureScope.Authority(" ", AuthorityKind.GRANT, "g") }
        assertThrows(IllegalArgumentException::class.java) { ClosureScope.Authority("ns", AuthorityKind.GRANT, " ") }
        assertThrows(IllegalArgumentException::class.java) { ReductionBinding(BindingKind.ROLE, " ", 1) }
        assertThrows(IllegalArgumentException::class.java) { ReductionBinding(BindingKind.ROLE, "r", 0) }
    }

    @Test
    fun `commands accept only the closure each action allows`() {
        val session = ClosureScope.Session(sid)
        val grant = ClosureScope.Authority("ns", AuthorityKind.GRANT, "g1")
        val client = ClosureScope.Authority("ns", AuthorityKind.CLIENT, "c1")
        val reduction = ClosureScope.Reduction(setOf(ReductionBinding(BindingKind.OPERATION, "op", 1)))
        val allowed =
            mapOf(
                TransitionAction.CONTEXT_SWITCH to session,
                TransitionAction.ACTING_START to session,
                TransitionAction.ACTING_END to session,
                TransitionAction.LOGOUT to session,
                TransitionAction.GRANT_REMOVAL to grant,
                TransitionAction.AUTHORITY_INVALIDATION to client,
                TransitionAction.ACCESS_REDUCTION to reduction,
            )
        allowed.forEach { (action, closure) -> TransitionCommand(action, "r", closure, 1, "t", pins) }
        assertThrows(IllegalArgumentException::class.java) { TransitionCommand(TransitionAction.LOGOUT, "r", grant, 1, "t", pins) }
        assertThrows(IllegalArgumentException::class.java) { TransitionCommand(TransitionAction.GRANT_REMOVAL, "r", client, 1, "t", pins) }
        assertThrows(IllegalArgumentException::class.java) {
            TransitionCommand(TransitionAction.AUTHORITY_INVALIDATION, "r", session, 1, "t", pins)
        }
        assertThrows(
            IllegalArgumentException::class.java,
        ) { TransitionCommand(TransitionAction.ACCESS_REDUCTION, "r", grant, 1, "t", pins) }
        assertThrows(IllegalArgumentException::class.java) { TransitionCommand(TransitionAction.LOGOUT, " ", session, 1, "t", pins) }
        assertThrows(
            IllegalArgumentException::class.java,
        ) { TransitionCommand(TransitionAction.LOGOUT, "x".repeat(257), session, 1, "t", pins) }
        assertThrows(IllegalArgumentException::class.java) { TransitionCommand(TransitionAction.LOGOUT, "r", session, 0, "t", pins) }
        assertThrows(IllegalArgumentException::class.java) { TransitionCommand(TransitionAction.LOGOUT, "r", session, 1, " ", pins) }
    }

    @Test
    fun `pins refuse blank ids and non-positive revisions`() {
        assertThrows(IllegalArgumentException::class.java) { TransitionPins(" ", 1) }
        assertThrows(IllegalArgumentException::class.java) { TransitionPins("s", 0) }
        assertThrows(IllegalArgumentException::class.java) { TransitionPins("s", 1, targetRevision = 0) }
        assertThrows(IllegalArgumentException::class.java) { TransitionPins("s", 1, grantPins = listOf(" ")) }
        assertThrows(IllegalArgumentException::class.java) { TransitionPins("s", 1, targetId = " ") }
        TransitionPins("s", 1, expiresAt = Instant.EPOCH, approvalId = "a", delegationId = "d")
    }

    @Test
    fun `verified contexts follow the admission identity and scope rules`() {
        context()
        context(callerKind = WriteCallerKind.HUMAN, callerId = "actor-1", actorId = "actor-1")
        context(callerKind = WriteCallerKind.DELEGATED, callerId = "svc-1")
        context(callerKind = WriteCallerKind.SERVICE, callerId = "svc-1", subjectId = "svc-1", sid = null)
        context(scope = WriteScopeKind.WORKSPACE, tenantId = null, workspaceId = "ws-1")
        context(scope = WriteScopeKind.SYSTEM, tenantId = null)
        val refused =
            listOf(
                { context(callerId = "someone-else") },
                { context(callerKind = WriteCallerKind.DELEGATED, callerId = "user-1") },
                { context(callerKind = WriteCallerKind.SERVICE, callerId = "svc-1") },
                { context(actorId = "user-1") },
                { context(actorId = " ") },
                { context(scope = WriteScopeKind.TENANT, tenantId = null) },
                { context(scope = WriteScopeKind.WORKSPACE, tenantId = "t", workspaceId = "w") },
                { context(scope = WriteScopeKind.BUSINESS) },
                { context(activeRevision = 0) },
                { context(namespace = " ") },
                { context(clientId = " ") },
            )
        refused.forEach { assertThrows(IllegalArgumentException::class.java) { it() } }
    }

    @Test
    fun `outcomes map to their F01 statuses and proofs never print their secret`() {
        assertEquals(202, TransitionOutcome.Pending(transitionId, 1, 5, "/x", null).httpStatus)
        val completed = TransitionOutcome.Completed(transitionId, 2)
        assertEquals(200, completed.httpStatus)
        assertFalse(completed.credentialExchange)
        assertTrue(TransitionOutcome.Completed(transitionId, 2, issuance = IssuanceGrant(transitionId, 2, transitionId)).credentialExchange)
        assertEquals(200, TransitionOutcome.Unchanged(1).httpStatus)
        assertEquals(204, TransitionOutcome.Terminated(transitionId).httpStatus)
        val statuses = TransitionError.entries.associate { it.code to TransitionOutcome.Rejected(it, "r").httpStatus }
        assertEquals(
            mapOf(
                "application.invalid_input" to 400,
                "application.invalid_token" to 401,
                "application.not_allowed" to 403,
                "application.not_found" to 404,
                "application.conflict" to 409,
                "application.context_changed" to 409,
                "application.unavailable" to 503,
            ),
            statuses,
        )
        assertEquals(5, TransitionOutcome.RETRY_AFTER_SECONDS)
        val presenter = ProofPresenter("c", "u", "u", null, sid, digest)
        val proof = TransitionProof(TransitionProofKind.BROWSER, "SENTINEL-SECRET", presenter)
        val issued = IssuedTransitionProof(TransitionProofKind.ADMIN, "SENTINEL-SECRET", Instant.EPOCH)
        assertEquals("SENTINEL-SECRET", proof.secret())
        assertEquals("SENTINEL-SECRET", issued.secret())
        assertFalse(proof.toString().contains("SENTINEL"))
        assertFalse(issued.toString().contains("SENTINEL"))
        assertEquals(TransitionProofKind.ADMIN, issued.kind)
        assertEquals(Instant.EPOCH, issued.expiresAt)
    }

    @Test
    fun `ports are functional and evidence and verdicts are typed`() {
        val view =
            TransitionView(
                transitionId,
                TransitionAction.LOGOUT,
                "ns",
                WriteCallerKind.HUMAN,
                "u",
                "c",
                "u",
                null,
                sid,
                WriteScopeKind.TENANT,
                "t",
                null,
                "t",
                pins,
                1,
                2,
                Instant.EPOCH,
            )
        val applier = TransitionTargetApplier { _, _ -> TargetApplyOutcome.Applied() }
        val issuance = CredentialIssuance { IssuanceGrant(it.transitionId, it.pendingRevision, it.transitionId) }
        assertEquals(TargetApplyOutcome.Applied(), applier.apply(view, emptyMap()))
        assertEquals(2, issuance.authorize(view).activeRevision)
        assertEquals("x", (EligibilityEvidence.Unavailable("x")).reason)
        assertTrue(EligibilityEvidence.Observed(Instant.EPOCH, true, "ok").eligible)
        assertEquals("c", EligibilityVerdict.Changed("c").reason)
        assertEquals("u", EligibilityVerdict.Unavailable("u").reason)
        assertEquals("c", TargetApplyOutcome.Changed("c").reason)
        assertEquals("u", TargetApplyOutcome.Unavailable("u").reason)
    }

    private fun context(
        callerKind: WriteCallerKind = WriteCallerKind.HUMAN,
        callerId: String = "user-1",
        clientId: String = "client-1",
        subjectId: String = "user-1",
        actorId: String? = null,
        sid: UUID? = this.sid,
        namespace: String = "business:1",
        scope: WriteScopeKind = WriteScopeKind.TENANT,
        tenantId: String? = "tenant-1",
        workspaceId: String? = null,
        activeRevision: Long = 1,
    ) = VerifiedTransitionContext(
        TransitionAudience.BUSINESS,
        callerKind,
        callerId,
        clientId,
        subjectId,
        actorId,
        sid,
        namespace,
        scope,
        tenantId,
        workspaceId,
        "tenant-1",
        activeRevision,
        digest,
    )
}

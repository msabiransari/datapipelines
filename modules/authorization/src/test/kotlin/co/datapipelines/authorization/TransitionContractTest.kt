package co.datapipelines.authorization

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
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
        AuthorityKind.entries.forEach { assertEquals(it, AuthorityKind.fromWire(it.wire)) }
        assertThrows(IllegalArgumentException::class.java) { AuthorityKind.fromWire("role") }
        assertEquals(
            AuthorityKind.entries.map { it.wire }.toSet(),
            setOf("principal", "grant", "client", "binding", "upstream", "entry_approval"),
        )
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
        assertEquals(setOf(WriteFenceTargets.grant("ns", "g")), ClosureScope.Authority("ns", AuthorityKind.GRANT, "g").fenceTargets("x"))
        assertEquals(setOf(WriteFenceTargets.client("ns", "c")), ClosureScope.Authority("ns", AuthorityKind.CLIENT, "c").fenceTargets("x"))
        assertEquals(
            setOf(WriteFenceTargets.upstreamAuthority("shared", "idp")),
            ClosureScope.Authority("shared", AuthorityKind.UPSTREAM, "idp").fenceTargets("x"),
        )
        val reduction = ClosureScope.Reduction(setOf(ReductionBinding("g1", "op", "r1", 2), ReductionBinding("g2", "op", "r1", 3)))
        assertEquals(
            setOf(listOf("g1", "op", "r1"), listOf("g2", "op", "r1")),
            reduction.fenceTargets("business:1").map { it.stableIds }.toSet(),
        )
        // A binding authority, a reduction and an admission name one fence.
        val binding = ClosureScope.Authority.binding("business:1", "g1", "op", "r1")
        assertEquals(setOf(ReductionBinding("g1", "op", "r1").fenceTarget("business:1")), binding.fenceTargets("ignored"))
        assertTrue(binding.fenceTargets("ignored").single() in WriteFenceTargets.forAdmission("business:1", authority(), grantId = "g1"))
        assertThrows(IllegalArgumentException::class.java) { ClosureScope.Reduction(emptySet()) }
        assertThrows(IllegalArgumentException::class.java) { ClosureScope.Authority(" ", AuthorityKind.GRANT, "g") }
        assertThrows(IllegalArgumentException::class.java) { ClosureScope.Authority("ns", AuthorityKind.GRANT, " ") }
        assertThrows(IllegalArgumentException::class.java) { ReductionBinding(" ", "op", "r") }
        assertThrows(IllegalArgumentException::class.java) { ReductionBinding("g", " ", "r") }
        assertThrows(IllegalArgumentException::class.java) { ReductionBinding("g", "op", " ") }
        assertThrows(IllegalArgumentException::class.java) { ReductionBinding("g", "op", "r", 0) }
        assertThrows(IllegalArgumentException::class.java) { ReductionBinding("g", "op", "r", roleId = " ") }
        // Optional scope pins on ReductionBinding (#1286 D2, #1298).
        ReductionBinding("g", "op", "r", scope = WriteScopeKind.TENANT, tenantId = "tenant-1")
        ReductionBinding("g", "op", "r", scope = WriteScopeKind.WORKSPACE, workspaceId = "ws-1")
        ReductionBinding("g", "op", "r", scope = WriteScopeKind.BUSINESS)
        ReductionBinding("g", "op", "r", scope = WriteScopeKind.SYSTEM)
        assertThrows(IllegalArgumentException::class.java) { ReductionBinding("g", "op", "r", tenantId = "tenant-1") }
        assertThrows(IllegalArgumentException::class.java) { ReductionBinding("g", "op", "r", workspaceId = "ws-1") }
        assertThrows(IllegalArgumentException::class.java) { ReductionBinding("g", "op", "r", scope = WriteScopeKind.TENANT) }
        assertThrows(IllegalArgumentException::class.java) {
            ReductionBinding("g", "op", "r", scope = WriteScopeKind.TENANT, tenantId = " ")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ReductionBinding("g", "op", "r", scope = WriteScopeKind.TENANT, tenantId = "t", workspaceId = "w")
        }
        assertThrows(IllegalArgumentException::class.java) { ReductionBinding("g", "op", "r", scope = WriteScopeKind.WORKSPACE) }
        assertThrows(IllegalArgumentException::class.java) {
            ReductionBinding("g", "op", "r", scope = WriteScopeKind.BUSINESS, tenantId = "t")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ReductionBinding("g", "op", "r", scope = WriteScopeKind.SYSTEM, workspaceId = "w")
        }
    }

    @Test
    fun `target scope contract validates scopes and FAIL_CLOSED refuses authority and reduction targets`() {
        assertEquals("idp-1", ResolvedTargetScope.SharedUpstream("idp-1").providerId)
        assertEquals("ws-1", ResolvedTargetScope.Workspace("ws-1").workspaceId)
        assertEquals("business:1", ResolvedTargetScope.BusinessWide("business:1").namespace)
        assertEquals("tenant-1", ResolvedTargetScope.Tenant("business:1", "tenant-1").tenantId)
        assertThrows(IllegalArgumentException::class.java) { ResolvedTargetScope.SharedUpstream(" ") }
        assertThrows(IllegalArgumentException::class.java) { ResolvedTargetScope.Workspace(" ") }
        assertThrows(IllegalArgumentException::class.java) { ResolvedTargetScope.BusinessWide("system") }
        assertThrows(IllegalArgumentException::class.java) { ResolvedTargetScope.BusinessWide("shared") }
        assertThrows(IllegalArgumentException::class.java) { ResolvedTargetScope.Tenant("system", "t") }
        assertThrows(IllegalArgumentException::class.java) { ResolvedTargetScope.Tenant("business:1", " ") }
        assertThrows(IllegalArgumentException::class.java) { AuthorityScopeResolution.Resolved(emptySet()) }
        assertThrows(IllegalArgumentException::class.java) { ReductionScopeResolution.Resolved(emptyMap()) }

        val auth = ClosureScope.Authority("business:1", AuthorityKind.GRANT, "g-1")
        val red = ClosureScope.Reduction(setOf(ReductionBinding("g-1", "op", "r-1")))
        assertTrue(
            TransitionTargetResolver.FAIL_CLOSED.resolveAuthority(auth, context(), false) is AuthorityScopeResolution.Unverified,
        )
        assertTrue(
            TransitionTargetResolver.FAIL_CLOSED.resolveReduction(red, context(), true) is ReductionScopeResolution.Unverified,
        )
        assertEquals(
            setOf(ResolvedTargetScope.SystemInstance),
            AuthorityScopeResolution.Resolved(ResolvedTargetScope.SystemInstance).scopes,
        )
    }

    @Test
    fun `a closed authority has one unambiguous persisted identity and the right number of ids`() {
        assertEquals(
            ClosedAuthority("ns", AuthorityKind.GRANT, "g|1"),
            ClosureScope.Authority("ns", AuthorityKind.GRANT, "g|1").closed(),
        )
        assertEquals(
            "1:g|4:op|x|1:r",
            ClosureScope.Authority
                .binding("ns", "g", "op|x", "r")
                .closed()
                .id,
        )
        assertNotEquals(
            ClosureScope.Authority.binding("ns", "a", "b|1:c", "d").closed(),
            ClosureScope.Authority.binding("ns", "a", "b", "c|1:d").closed(),
        )
        val refused =
            listOf(
                { ClosureScope.Authority("ns", AuthorityKind.BINDING, "role:r1") },
                { ClosureScope.Authority("ns", AuthorityKind.BINDING, listOf("g", "op")) },
                { ClosureScope.Authority("ns", AuthorityKind.GRANT, listOf("g", "op", "r")) },
                { ClosureScope.Authority("ns", AuthorityKind.GRANT, emptyList()) },
                { ClosureScope.Authority("ns", AuthorityKind.GRANT, "g".repeat(513)) },
                { ClosureScope.Authority("n".repeat(257), AuthorityKind.GRANT, "g") },
            )
        refused.forEach { assertThrows(IllegalArgumentException::class.java) { it() } }
    }

    @Test
    fun `an admission is fenced under each identity it runs for`() {
        val base =
            setOf(
                WriteFenceTargets.client("ns", "client-1"),
                WriteFenceTargets.principal("ns", "user-1"),
                WriteFenceTargets.session("ns", sid),
                WriteFenceTargets.grant("ns", "role-1"),
                WriteFenceTargets.operationBinding("ns", "role-1", "op", "r1"),
            )
        assertEquals(base, WriteFenceTargets.forAdmission("ns", authority()))
        // An acting person is the caller: fenced as the actor, not a second time as a principal.
        val acting = authority().copy(callerId = "admin-1", actorId = "admin-1", acting = true)
        assertEquals(base + WriteFenceTargets.actor("ns", "admin-1"), WriteFenceTargets.forAdmission("ns", acting))
        // A delegated caller is a principal of its own, next to the subject, the actor and the delegators.
        val delegated = acting.copy(callerKind = WriteCallerKind.DELEGATED, callerId = "svc-1")
        val upstream = WriteFenceTargets.upstreamAuthority("shared", "provider-1")
        assertEquals(
            base + upstream +
                setOf(
                    WriteFenceTargets.principal("ns", "svc-1"),
                    WriteFenceTargets.actor("ns", "admin-1"),
                    WriteFenceTargets.delegation("ns", "user-7"),
                ),
            WriteFenceTargets.forAdmission("ns", delegated, delegatorIds = setOf("user-7"), upstreamAuthorityTargets = setOf(upstream)),
        )
        val service =
            authority().copy(
                callerKind = WriteCallerKind.SERVICE,
                callerId = "svc-1",
                subjectId = "svc-1",
                subjectKind = WriteSubjectKind.SERVICE,
                sid = null,
                sessionRevision = null,
                contextRevision = null,
            )
        val other = WriteFenceTargets.forAdmission("ns", service, grantId = "g-9")
        assertTrue(WriteFenceTargets.grant("ns", "g-9") in other && other.none { it.dimension == FenceDimension.SESSION })
    }

    @Test
    fun `commands accept only the closure each action allows`() {
        val session = ClosureScope.Session(sid)
        val grant = ClosureScope.Authority("ns", AuthorityKind.GRANT, "g1")
        val client = ClosureScope.Authority("ns", AuthorityKind.CLIENT, "c1")
        val reduction = ClosureScope.Reduction(setOf(ReductionBinding("g", "op", "r")))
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
        assertNull(EligibilityEvidence.Observed(Instant.EPOCH, true, "ok").validUntil)
        assertNull(view.closedAuthority)
        assertEquals("c", EligibilityVerdict.Changed("c").reason)
        assertEquals("u", EligibilityVerdict.Unavailable("u").reason)
        assertEquals("c", TargetApplyOutcome.Changed("c").reason)
        assertEquals("u", TargetApplyOutcome.Unavailable("u").reason)
    }

    private fun authority() =
        WriteAuthorityContext(
            callerKind = WriteCallerKind.HUMAN,
            callerId = "user-1",
            clientId = "client-1",
            subjectId = "user-1",
            subjectKind = WriteSubjectKind.HUMAN,
            acting = false,
            actorId = null,
            channel = WriteChannel.REST,
            audience = "dp:business:1",
            scope = WriteScopeKind.TENANT,
            tenantId = "tenant-1",
            workspaceId = null,
            resourceWorkspaceId = "ws-1",
            datasourceId = "ds-1",
            operationId = "op",
            version = 1,
            resourceId = "r1",
            resourceVersion = 1,
            policyId = "policy-1",
            policyVersion = 1,
            roleId = "role-1",
            action = "write",
            grantRevision = 1,
            sid = sid,
            sessionRevision = 1,
            contextRevision = 1,
        )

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

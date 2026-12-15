package co.datapipelines.integration

import co.datapipelines.authorization.AuthorityKind
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.ReductionBinding
import co.datapipelines.authorization.ResolvedTargetScope
import co.datapipelines.authorization.TransitionAction
import co.datapipelines.authorization.TransitionAudience
import co.datapipelines.authorization.TransitionCommand
import co.datapipelines.authorization.TransitionError
import co.datapipelines.authorization.TransitionOutcome
import co.datapipelines.authorization.TransitionPins
import co.datapipelines.authorization.VerifiedTransitionContext
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteAdmissionState
import co.datapipelines.authorization.WriteFenceTargets
import co.datapipelines.authorization.WriteScopeKind
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.util.UUID

/** Round-4 live two-database proofs for D2 (pre-close intra-namespace target-scope authorization). */
internal object WriteRecoveryTargetScopeScenarios {
    fun targetScopeAuthorizationLive(harness: TransitionRecoveryHarness) {
        harness.reset()
        val scopes = seedLiveTargetScopes(harness)
        val t2Sid = UUID.randomUUID()
        val t2Fences = harness.base.defaultFences(sessionId = t2Sid, grantId = "grant-t2")
        harness.base.seedLiveGrant(
            grantId = "grant-t2",
            subjectId = "user-1",
            sessionId = t2Sid,
            tenantId = "tenant-2",
            fenceTargets = t2Fences,
        )
        harness.instance().use { inst ->
            inst.spring.store.provisionFences(t2Fences.map(harness.base.digests::fenceKey))
            inst.spring.store
                .admit(
                    harness.base
                        .buildCommand(retryKey = "t2-live", grantId = "grant-t2", sessionId = t2Sid, fenceTargets = t2Fences)
                        .let { it.copy(authority = it.authority.copy(tenantId = "tenant-2")) },
                ).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            val fencesBefore = harness.metadataCount("write_fences")
            assertLiveTargetScopeRefusals(harness, inst, scopes)
            harness.metadataCount("write_fences") shouldBe fencesBefore
            harness.metadataCount("write_transitions") shouldBe 0L
            assertLiveTargetScopePermitsAndSharedUpstream(harness, inst, scopes, t2Sid)
        }
    }

    fun rejectsAuthorityDrift(harness: TransitionRecoveryHarness) {
        val ns = TransitionRecoveryHarness.NAMESPACE
        val first = ResolvedTargetScope.Tenant(ns, "tenant-1")
        val second = ResolvedTargetScope.Tenant(ns, "tenant-2")
        listOf(
            AuthorityKind.GRANT to listOf(second),
            AuthorityKind.GRANT to listOf(ResolvedTargetScope.BusinessWide(ns)),
            AuthorityKind.PRINCIPAL to listOf(first, second),
        ).forEachIndexed { i, (kind, changed) ->
            val target = ClosureScope.Authority(ns, kind, "wide-drift-$i")
            assertAuthorizedDriftRollback(harness, invalidation("authority-drift-$i", target), harness.admin()) { locked ->
                val resolution = if (locked) changed else listOf(first)
                harness.seedAuthorityScope(target, *resolution.toTypedArray())
            }
        }
    }

    fun rejectsReductionDrift(harness: TransitionRecoveryHarness) {
        val ns = TransitionRecoveryHarness.NAMESPACE
        val system =
            harness.admin().copy(
                audience = TransitionAudience.SYSTEM,
                namespace = "system",
                scope = WriteScopeKind.SYSTEM,
                activeTargetRef = "system",
            )
        val ws1 = ResolvedTargetScope.Workspace("ws-1")
        listOf(
            Triple(harness.admin(), ResolvedTargetScope.Tenant(ns, "tenant-1"), ResolvedTargetScope.Tenant(ns, "tenant-2")),
            Triple(system, ws1, ResolvedTargetScope.Workspace("ws-2")),
            Triple(system, ws1, ResolvedTargetScope.SystemInstance),
        ).forEachIndexed { i, (caller, first, changed) ->
            val binding = ReductionBinding("reduction-drift-$i", "settings.update", "settings:general", 1)
            assertAuthorizedDriftRollback(harness, harness.reduction("binding-drift-$i", binding), caller) { locked ->
                harness.seedBindingScope(caller.namespace, binding, if (locked) changed else first)
            }
        }
    }

    private fun assertAuthorizedDriftRollback(
        harness: TransitionRecoveryHarness,
        command: TransitionCommand,
        caller: VerifiedTransitionContext,
        seedScope: (Boolean) -> Unit,
    ) {
        harness.reset()
        harness.seedDefaultGrant()
        seedScope(false)
        val phases = mutableListOf<Boolean>()
        var drift = true
        val onResolve: (Boolean) -> Unit = { locked ->
            phases += locked
            if (drift && locked) seedScope(true)
        }
        harness.instance(onTargetScopeResolve = onResolve).use { instance ->
            val defaultFences = harness.base.defaultFences().map(harness.base.digests::fenceKey)
            instance.spring.store.provisionFences(defaultFences)
            val admitted =
                instance.spring.store
                    .admit(harness.base.buildCommand(retryKey = "unaffected-admission"))
                    .shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            val countsBefore = metadataCounts(harness)
            val fenceStatesBefore = fenceStates(harness)
            countsBefore shouldBe listOf(defaultFences.size.toLong(), 0L, 1L, 1L)
            val result = instance.transitions.begin(command, caller)
            phases shouldBe listOf(false, true)
            result shouldBe TransitionOutcome.Rejected(TransitionError.NOT_ALLOWED, "target_scope_changed")
            result.httpStatus shouldBe 403
            metadataCounts(harness) shouldBe countsBefore
            fenceStates(harness) shouldBe fenceStatesBefore
            instance.record(admitted.record.decisionId)?.state shouldBe WriteAdmissionState.ADMITTED

            drift = false
            seedScope(false)
            phases.clear()
            val first = instance.transitions.begin(command, caller).shouldBeInstanceOf<TransitionOutcome.Completed>()
            phases shouldBe listOf(false, true)
            val retry = instance.transitions.begin(command, caller).shouldBeInstanceOf<TransitionOutcome.Completed>()
            retry.transitionId shouldBe first.transitionId
            retry.proof shouldBe null
            phases shouldBe listOf(false, true)
        }
    }

    private fun metadataCounts(harness: TransitionRecoveryHarness): List<Long> =
        listOf("write_fences", "write_transitions", "write_admissions", "write_recovery_work").map { harness.metadataCount(it) }

    private fun fenceStates(harness: TransitionRecoveryHarness): List<Triple<String, Long, Boolean>> =
        harness.base.metadataAdminConnection().use { conn ->
            conn.createStatement().executeQuery("SELECT encode(fence_key, 'hex'), epoch, closed FROM write_fences ORDER BY fence_key").use {
                buildList {
                    while (it.next()) add(Triple(it.getString(1), it.getLong(2), it.getBoolean(3)))
                }
            }
        }

    private fun seedLiveTargetScopes(harness: TransitionRecoveryHarness): LiveTargets {
        val bns = TransitionRecoveryHarness.NAMESPACE
        val sys = "system"
        val t1 = ResolvedTargetScope.Tenant(bns, "tenant-1")
        val t2 = ResolvedTargetScope.Tenant(bns, "tenant-2")
        val ws1 = ResolvedTargetScope.Workspace("ws-1")
        val ws2 = ResolvedTargetScope.Workspace("ws-2")
        val targets =
            LiveTargets(
                t1Grant = ClosureScope.Authority(bns, AuthorityKind.GRANT, "grant-1"),
                t2Grant = ClosureScope.Authority(bns, AuthorityKind.GRANT, "grant-t2"),
                wideClient = ClosureScope.Authority(bns, AuthorityKind.CLIENT, "client-wide"),
                multiTenant = ClosureScope.Authority(bns, AuthorityKind.PRINCIPAL, "user-multi"),
                t1Red =
                    ReductionBinding(
                        "grant-1",
                        "settings.update",
                        "settings:general",
                        1,
                        scope = WriteScopeKind.TENANT,
                        tenantId = "tenant-1",
                    ),
                t2Red = ReductionBinding("grant-t2", "settings.update", "settings:general", 1),
                ws1Grant = ClosureScope.Authority(sys, AuthorityKind.GRANT, "sys-g1"),
                ws2Grant = ClosureScope.Authority(sys, AuthorityKind.GRANT, "sys-g2"),
                sysGlobal = ClosureScope.Authority(sys, AuthorityKind.CLIENT, "sys-global"),
                ws1Red =
                    ReductionBinding(
                        "sys-g1",
                        "settings.update",
                        "settings:general",
                        1,
                        scope = WriteScopeKind.WORKSPACE,
                        workspaceId = "ws-1",
                    ),
                ws2Red = ReductionBinding("sys-g2", "settings.update", "settings:general", 1),
                sharedIdp = ClosureScope.Authority("shared", AuthorityKind.UPSTREAM, "idp-1"),
            )
        harness.seedAuthorityScope(targets.t1Grant, t1)
        harness.seedAuthorityScope(targets.t2Grant, t2)
        harness.seedAuthorityScope(targets.wideClient, ResolvedTargetScope.BusinessWide(bns))
        harness.seedAuthorityScope(targets.multiTenant, t1, t2)
        harness.seedBindingScope(bns, targets.t1Red, t1)
        harness.seedBindingScope(bns, targets.t2Red, t2)
        harness.seedAuthorityScope(targets.ws1Grant, ws1)
        harness.seedAuthorityScope(targets.ws2Grant, ws2)
        harness.seedAuthorityScope(targets.sysGlobal, ResolvedTargetScope.SystemInstance)
        harness.seedBindingScope(sys, targets.ws1Red, ws1)
        harness.seedBindingScope(sys, targets.ws2Red, ws2)
        harness.seedAuthorityScope(targets.sharedIdp, ResolvedTargetScope.SharedUpstream("idp-1"))
        return targets
    }

    private fun assertLiveTargetScopeRefusals(
        harness: TransitionRecoveryHarness,
        inst: TransitionInstance,
        t: LiveTargets,
    ) {
        val tenant1 = harness.browser().copy(activeTargetRef = "tenant-1")
        val ws1 =
            harness.admin().copy(
                audience = TransitionAudience.SYSTEM,
                namespace = "system",
                scope = WriteScopeKind.WORKSPACE,
                workspaceId = "ws-1",
                activeTargetRef = "ws-1",
            )
        val sys = ws1.copy(scope = WriteScopeKind.SYSTEM, workspaceId = null, activeTargetRef = "system")
        listOf(
            "tenant->t2 grant" to (invalidation("r1", t.t2Grant) to tenant1),
            "tenant->business-wide" to (invalidation("r2", t.wideClient) to tenant1),
            "tenant->multi-tenant" to (invalidation("r3", t.multiTenant) to tenant1),
            "tenant->t2 reduction" to (harness.reduction("r4", t.t2Red) to tenant1),
            "workspace->ws2 grant" to (invalidation("r5", t.ws2Grant) to ws1),
            "workspace->system-global" to (invalidation("r6", t.sysGlobal) to ws1),
            "workspace->ws2 reduction" to (harness.reduction("r7", t.ws2Red) to ws1),
            "system->shared non-upstream" to
                (invalidation("r8", ClosureScope.Authority("shared", AuthorityKind.PRINCIPAL, "p-1")) to sys),
        ).forEach { (label, pair) ->
            withClue(label) {
                inst.transitions
                    .begin(pair.first, pair.second)
                    .shouldBeInstanceOf<TransitionOutcome.Rejected>()
                    .error shouldBe
                    TransitionError.NOT_ALLOWED
            }
        }
    }

    private fun assertLiveTargetScopePermitsAndSharedUpstream(
        harness: TransitionRecoveryHarness,
        inst: TransitionInstance,
        t: LiveTargets,
        t2Sid: UUID,
    ) {
        val tenant1 = harness.browser().copy(activeTargetRef = "tenant-1")
        val ws1 =
            harness.admin().copy(
                audience = TransitionAudience.SYSTEM,
                namespace = "system",
                scope = WriteScopeKind.WORKSPACE,
                workspaceId = "ws-1",
                activeTargetRef = "ws-1",
            )
        val sys = ws1.copy(scope = WriteScopeKind.SYSTEM, workspaceId = null, activeTargetRef = "system")
        inst.transitions.begin(invalidation("ok-t1", t.t1Grant), tenant1).shouldBeInstanceOf<TransitionOutcome.Completed>()
        inst.transitions.begin(harness.reduction("ok-t1-red", t.t1Red), tenant1).shouldBeInstanceOf<TransitionOutcome.Completed>()
        inst.transitions.begin(invalidation("ok-ws1", t.ws1Grant), ws1).shouldBeInstanceOf<TransitionOutcome.Completed>()
        inst.transitions.begin(harness.reduction("ok-ws1-red", t.ws1Red), ws1).shouldBeInstanceOf<TransitionOutcome.Completed>()
        inst.transitions.begin(invalidation("ok-biz-wide", t.wideClient), harness.admin()).shouldBeInstanceOf<TransitionOutcome.Completed>()

        val idp1Fences =
            harness.base.defaultFences(sessionId = t2Sid, grantId = "grant-idp1") +
                WriteFenceTargets.upstreamAuthority("shared", "idp-1")
        val idp2Fences =
            harness.base.defaultFences(sessionId = t2Sid, grantId = "grant-idp2") +
                WriteFenceTargets.upstreamAuthority("shared", "idp-2")
        harness.base.seedLiveGrant(
            grantId = "grant-idp1",
            subjectId = "user-1",
            sessionId = t2Sid,
            tenantId = "tenant-2",
            fenceTargets = idp1Fences,
        )
        harness.base.seedLiveGrant(
            grantId = "grant-idp2",
            subjectId = "user-1",
            sessionId = t2Sid,
            tenantId = "tenant-2",
            fenceTargets = idp2Fences,
        )
        inst.spring.store.provisionFences((idp1Fences + idp2Fences).map(harness.base.digests::fenceKey))
        inst.transitions.begin(invalidation("ok-shared-idp1", t.sharedIdp), sys).shouldBeInstanceOf<TransitionOutcome.Completed>()
        inst.spring.store
            .admit(
                harness.base
                    .buildCommand(retryKey = "after-idp1", grantId = "grant-idp1", sessionId = t2Sid, fenceTargets = idp1Fences)
                    .let { it.copy(authority = it.authority.copy(tenantId = "tenant-2")) },
            ).shouldBeInstanceOf<WriteAdmissionOutcome.Denied>()
            .reason shouldBe "fence_closed"
        inst.spring.store
            .admit(
                harness.base
                    .buildCommand(retryKey = "after-idp2", grantId = "grant-idp2", sessionId = t2Sid, fenceTargets = idp2Fences)
                    .let { it.copy(authority = it.authority.copy(tenantId = "tenant-2")) },
            ).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
    }

    private fun invalidation(
        retryId: String,
        closure: ClosureScope.Authority,
    ) = TransitionCommand(
        TransitionAction.AUTHORITY_INVALIDATION,
        retryId,
        closure,
        1,
        "authority:${closure.ids.first()}",
        TransitionPins(closure.ids.first(), 1, targetId = closure.ids.first()),
    )

    private data class LiveTargets(
        val t1Grant: ClosureScope.Authority,
        val t2Grant: ClosureScope.Authority,
        val wideClient: ClosureScope.Authority,
        val multiTenant: ClosureScope.Authority,
        val t1Red: ReductionBinding,
        val t2Red: ReductionBinding,
        val ws1Grant: ClosureScope.Authority,
        val ws2Grant: ClosureScope.Authority,
        val sysGlobal: ClosureScope.Authority,
        val ws1Red: ReductionBinding,
        val ws2Red: ReductionBinding,
        val sharedIdp: ClosureScope.Authority,
    )
}

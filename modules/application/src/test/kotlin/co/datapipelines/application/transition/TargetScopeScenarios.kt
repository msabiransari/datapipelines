package co.datapipelines.application.transition

import co.datapipelines.authorization.AuthorityKind
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.ReductionBinding
import co.datapipelines.authorization.ResolvedTargetScope
import co.datapipelines.authorization.TransitionCommand
import co.datapipelines.authorization.TransitionError
import co.datapipelines.authorization.TransitionOutcome
import co.datapipelines.authorization.VerifiedTransitionContext
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteAdmissionState
import co.datapipelines.authorization.WriteScopeKind
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.util.UUID

/** #1286 D2: pre-close intra-namespace target-scope authorization for Tenant, Workspace, Business, and System callers. */
internal object TargetScopeScenarios {
    private const val BNS = TransitionFixture.NAMESPACE
    private const val SYS = TransitionAuthorityRules.SYSTEM_NAMESPACE

    fun tenantScopeIsolation() {
        onCleanFixture { f ->
            val targets = seedTenantTargets(f)
            val tenant1Admin = f.admin().copy(scope = WriteScopeKind.TENANT, tenantId = "tenant-1", activeTargetRef = "tenant-1")
            val t2Sid = UUID.randomUUID()
            f
                .admit("t2-before", sid = t2Sid, subjectId = "user-t2", grantId = "grant-t2")
                .shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            val fencesBefore = f.count("write_fences")
            val admissionsBefore = f.count("write_admissions")
            val workBefore = f.count("write_recovery_work")
            val t2FenceBefore = f.fence(targets.t2Grant.fenceTargets(BNS).single())

            assertAllRejected(f, tenant1Admin, tenantRefusals(f, targets))
            f.count("write_fences") shouldBe fencesBefore
            f.count("write_transitions") shouldBe 0
            f.count("write_admissions") shouldBe admissionsBefore
            f.count("write_recovery_work") shouldBe workBefore
            f.fence(targets.t2Grant.fenceTargets(BNS).single()) shouldBe t2FenceBefore
            f
                .admit("t2-after", sid = t2Sid, subjectId = "user-t2", grantId = "grant-t2")
                .shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()

            listOf(
                f.invalidation("ok-t1-grant", targets.t1Grant),
                f.invalidation("ok-t1-binding", targets.t1Binding),
                f.invalidation("ok-t1-principal", targets.t1Principal),
                f.reduction("ok-t1-red", targets.t1Red),
            ).forEach { f.transitions.begin(it, tenant1Admin).shouldBeInstanceOf<TransitionOutcome.Completed>() }
        }
    }

    fun workspaceScopeIsolation() {
        onCleanFixture { f ->
            val targets = seedWorkspaceTargets(f)
            val ws1Admin = f.systemAdmin("ws-1")
            val ws2Fence = targets.ws2Grant.fenceTargets(SYS).single()
            f.store.provisionFences(listOf(f.digests.fenceKey(ws2Fence)))
            val fencesBefore = f.count("write_fences")
            val ws2FenceBefore = f.fence(ws2Fence)

            assertAllRejected(f, ws1Admin, workspaceRefusals(f, targets))
            f.count("write_fences") shouldBe fencesBefore
            f.count("write_transitions") shouldBe 0
            f.fence(ws2Fence) shouldBe ws2FenceBefore

            listOf(
                f.invalidation("ok-ws1-grant", targets.ws1Grant),
                f.invalidation("ok-ws1-binding", targets.ws1Binding),
                f.invalidation("ok-ws1-client", targets.ws1Client),
                f.invalidation("ok-ws1-principal", targets.ws1Principal),
                f.reduction("ok-ws1-red", targets.ws1Red),
            ).forEach { f.transitions.begin(it, ws1Admin).shouldBeInstanceOf<TransitionOutcome.Completed>() }
        }
    }

    /** Proves Step A + Step B two-phase checks, drift rollback under fence locks, and unavailable/throwing containment. */
    fun twoPhaseResolutionAndDriftRollback() {
        onCleanFixture { f ->
            val t1 = ResolvedTargetScope.Tenant(BNS, "tenant-1")
            val t2 = ResolvedTargetScope.Tenant(BNS, "tenant-2")
            val tenant1Admin = f.admin().copy(scope = WriteScopeKind.TENANT, tenantId = "tenant-1", activeTargetRef = "tenant-1")
            val drifting = ClosureScope.Authority(BNS, AuthorityKind.GRANT, "grant-drift")
            f.seedAuthorityScope(drifting, t1)

            val observedPhases = mutableListOf<Boolean>()
            f.targetResolver.onResolve = { underLocks ->
                observedPhases += underLocks
                if (underLocks) f.seedAuthorityScope(drifting, t2)
            }
            f.transitions
                .begin(f.invalidation("drift-1", drifting), tenant1Admin)
                .shouldBeInstanceOf<TransitionOutcome.Rejected>()
                .error shouldBe TransitionError.NOT_ALLOWED
            observedPhases shouldBe listOf(false, true)
            f.count("write_fences") shouldBe 0
            f.count("write_transitions") shouldBe 0

            f.targetResolver.onResolve = {}
            f.targetResolver.unavailable = true
            f.transitions
                .begin(f.invalidation("unavail-1", drifting), f.admin())
                .shouldBeInstanceOf<TransitionOutcome.Rejected>()
                .error shouldBe TransitionError.UNAVAILABLE
            f.targetResolver.unavailable = false
            f.targetResolver.throwsOnResolve = true
            f.transitions
                .begin(f.invalidation("throw-1", drifting), f.admin())
                .shouldBeInstanceOf<TransitionOutcome.Rejected>()
                .error shouldBe TransitionError.UNAVAILABLE
            f.targetResolver.throwsOnResolve = false
            f.count("write_fences") shouldBe 0
            f.count("write_transitions") shouldBe 0

            f.transitions.begin(f.invalidation("biz-ok", drifting), f.admin()).shouldBeInstanceOf<TransitionOutcome.Completed>()
            val sysGlobal = ClosureScope.Authority(SYS, AuthorityKind.CLIENT, "global-c")
            f.seedAuthorityScope(sysGlobal, ResolvedTargetScope.SystemInstance)
            f.transitions.begin(f.invalidation("sys-ok", sysGlobal), f.systemAdmin()).shouldBeInstanceOf<TransitionOutcome.Completed>()
        }
    }

    fun authorizedDriftRollsBack() {
        onCleanFixture { f ->
            val first = ResolvedTargetScope.Tenant(BNS, "tenant-1")
            val second = ResolvedTargetScope.Tenant(BNS, "tenant-2")
            listOf(
                AuthorityKind.GRANT to listOf(second),
                AuthorityKind.GRANT to listOf(ResolvedTargetScope.BusinessWide(BNS)),
                AuthorityKind.PRINCIPAL to listOf(first, second),
            ).forEachIndexed { i, (kind, changed) ->
                val target = ClosureScope.Authority(BNS, kind, "drift-authority-$i")
                verifyDriftRollback(f, f.invalidation("drift-authority-$i", target), f.admin()) { locked ->
                    f.seedAuthorityScope(target, *(if (locked) changed else listOf(first)).toTypedArray())
                }
            }
            listOf(
                Triple(f.admin(), first, second),
                Triple(f.systemAdmin(), ResolvedTargetScope.Workspace("ws-1"), ResolvedTargetScope.Workspace("ws-2")),
                Triple(f.systemAdmin(), ResolvedTargetScope.Workspace("ws-1"), ResolvedTargetScope.SystemInstance),
            ).forEachIndexed { i, (caller, before, changed) ->
                val binding = TransitionFixture.binding("drift-reduction-$i")
                verifyDriftRollback(f, f.reduction("drift-reduction-$i", binding), caller) { locked ->
                    f.seedBindingScope(caller.namespace, binding, if (locked) changed else before)
                }
            }
        }
    }

    private fun verifyDriftRollback(
        f: TransitionFixture,
        command: TransitionCommand,
        caller: VerifiedTransitionContext,
        seedScope: (Boolean) -> Unit,
    ) {
        val phases = mutableListOf<Boolean>()
        val retry = "unaffected-${command.retryId}"
        f.admit(retry).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
        val counts = listOf("write_fences", "write_transitions", "write_admissions", "write_recovery_work")
        val before = counts.map { f.count(it) }
        val admittedFences = f.fencesFor(TransitionFixture.SID, "user-1", "grant-1")
        val fenceStates = admittedFences.map(f::fence)
        val admittedBefore = f.count("write_admissions", "state = '${WriteAdmissionState.ADMITTED.name.lowercase()}'")
        seedScope(false)
        f.targetResolver.onResolve = { locked ->
            phases += locked
            if (locked) seedScope(true)
        }
        val rejected = f.transitions.begin(command, caller)
        phases shouldBe listOf(false, true)
        rejected shouldBe TransitionOutcome.Rejected(TransitionError.NOT_ALLOWED, "target_scope_changed")
        rejected.httpStatus shouldBe 403
        counts.map { f.count(it) } shouldBe before
        admittedFences.map(f::fence) shouldBe fenceStates
        f.count("write_admissions", "state = '${WriteAdmissionState.ADMITTED.name.lowercase()}'") shouldBe admittedBefore

        f.targetResolver.onResolve = { phases += it }
        seedScope(false)
        phases.clear()
        val completed = f.transitions.begin(command, caller).shouldBeInstanceOf<TransitionOutcome.Completed>()
        val replay = f.transitions.begin(command, caller).shouldBeInstanceOf<TransitionOutcome.Completed>()
        replay.transitionId shouldBe completed.transitionId
        replay.proof shouldBe null
        phases shouldBe listOf(false, true)
        f.targetResolver.onResolve = {}
    }

    private fun assertAllRejected(
        f: TransitionFixture,
        caller: VerifiedTransitionContext,
        cases: List<Pair<String, TransitionCommand>>,
    ) {
        cases.forEach { (label, cmd) ->
            withClue(label) {
                f.transitions
                    .begin(cmd, caller)
                    .shouldBeInstanceOf<TransitionOutcome.Rejected>()
                    .error shouldBe
                    TransitionError.NOT_ALLOWED
            }
        }
    }

    private fun seedTenantTargets(f: TransitionFixture): TenantTargets {
        val t1 = ResolvedTargetScope.Tenant(BNS, "tenant-1")
        val t2 = ResolvedTargetScope.Tenant(BNS, "tenant-2")
        val bWide = ResolvedTargetScope.BusinessWide(BNS)
        val targets =
            TenantTargets(
                t1Grant = ClosureScope.Authority(BNS, AuthorityKind.GRANT, "grant-t1"),
                t1Binding = ClosureScope.Authority.binding(BNS, "grant-t1", TransitionFixture.OPERATION, TransitionFixture.RESOURCE),
                t1Principal = ClosureScope.Authority(BNS, AuthorityKind.PRINCIPAL, "user-t1"),
                t1Red = TransitionFixture.binding("grant-t1").copy(scope = WriteScopeKind.TENANT, tenantId = "tenant-1"),
                t2Grant = ClosureScope.Authority(BNS, AuthorityKind.GRANT, "grant-t2"),
                t2Binding = ClosureScope.Authority.binding(BNS, "grant-t2", TransitionFixture.OPERATION, TransitionFixture.RESOURCE),
                t2Principal = ClosureScope.Authority(BNS, AuthorityKind.PRINCIPAL, "user-t2"),
                wideClient = ClosureScope.Authority(BNS, AuthorityKind.CLIENT, "client-wide"),
                multiPrincipal = ClosureScope.Authority(BNS, AuthorityKind.PRINCIPAL, "user-multi"),
                t2Red = TransitionFixture.binding("grant-t2"),
                wideRed = TransitionFixture.binding("grant-wide"),
            )
        f.seedAuthorityScope(targets.t1Grant, t1)
        f.seedAuthorityScope(targets.t1Binding, t1)
        f.seedAuthorityScope(targets.t1Principal, t1)
        f.seedBindingScope(BNS, targets.t1Red, t1)
        f.seedAuthorityScope(targets.t2Grant, t2)
        f.seedAuthorityScope(targets.t2Binding, t2)
        f.seedAuthorityScope(targets.t2Principal, t2)
        f.seedAuthorityScope(targets.wideClient, bWide)
        f.seedAuthorityScope(targets.multiPrincipal, t1, t2)
        f.seedBindingScope(BNS, targets.t2Red, t2)
        f.seedBindingScope(BNS, targets.wideRed, bWide)
        return targets
    }

    private fun tenantRefusals(
        f: TransitionFixture,
        t: TenantTargets,
    ): List<Pair<String, TransitionCommand>> =
        listOf(
            "sibling tenant grant" to f.invalidation("r-t2-grant", t.t2Grant),
            "sibling tenant binding" to f.invalidation("r-t2-binding", t.t2Binding),
            "sibling tenant principal" to f.invalidation("r-t2-principal", t.t2Principal),
            "business-wide client" to f.invalidation("r-wide-client", t.wideClient),
            "multi-tenant principal" to f.invalidation("r-multi-principal", t.multiPrincipal),
            "upstream in tenant scope" to f.invalidation("r-upstream", ClosureScope.Authority(BNS, AuthorityKind.UPSTREAM, "idp-1")),
            "unverified target" to f.invalidation("r-unknown", ClosureScope.Authority(BNS, AuthorityKind.GRANT, "grant-missing")),
            "sibling tenant reduction" to f.reduction("r-red-t2", t.t2Red),
            "business-wide reduction" to f.reduction("r-red-wide", t.wideRed),
            "unverified reduction" to f.reduction("r-red-unknown", TransitionFixture.binding("grant-missing")),
            "mismatched pin reduction" to f.reduction("r-red-pin", t.t1Red.copy(scope = WriteScopeKind.TENANT, tenantId = "tenant-2")),
        )

    private fun seedWorkspaceTargets(f: TransitionFixture): WorkspaceTargets {
        val ws1 = ResolvedTargetScope.Workspace("ws-1")
        val ws2 = ResolvedTargetScope.Workspace("ws-2")
        val sysWide = ResolvedTargetScope.SystemInstance
        val targets =
            WorkspaceTargets(
                ws1Grant = ClosureScope.Authority(SYS, AuthorityKind.GRANT, "sys-grant-ws1"),
                ws1Binding = ClosureScope.Authority.binding(SYS, "sys-grant-ws1", TransitionFixture.OPERATION, TransitionFixture.RESOURCE),
                ws1Client = ClosureScope.Authority(SYS, AuthorityKind.CLIENT, "sys-client-ws1"),
                ws1Principal = ClosureScope.Authority(SYS, AuthorityKind.PRINCIPAL, "sys-user-ws1"),
                ws1Red =
                    ReductionBinding(
                        "sys-grant-ws1",
                        TransitionFixture.OPERATION,
                        TransitionFixture.RESOURCE,
                        1,
                        scope = WriteScopeKind.WORKSPACE,
                        workspaceId = "ws-1",
                    ),
                ws2Client = ClosureScope.Authority(SYS, AuthorityKind.CLIENT, "sys-client-ws2"),
                ws2Grant = ClosureScope.Authority(SYS, AuthorityKind.GRANT, "sys-grant-ws2"),
                sysClient = ClosureScope.Authority(SYS, AuthorityKind.CLIENT, "sys-client-global"),
                multiWs = ClosureScope.Authority(SYS, AuthorityKind.PRINCIPAL, "sys-user-multi"),
                ws2Red = ReductionBinding("sys-grant-ws2", TransitionFixture.OPERATION, TransitionFixture.RESOURCE, 1),
                sysRed = ReductionBinding("sys-grant-global", TransitionFixture.OPERATION, TransitionFixture.RESOURCE, 1),
            )
        f.seedAuthorityScope(targets.ws1Grant, ws1)
        f.seedAuthorityScope(targets.ws1Binding, ws1)
        f.seedAuthorityScope(targets.ws1Client, ws1)
        f.seedAuthorityScope(targets.ws1Principal, ws1)
        f.seedBindingScope(SYS, targets.ws1Red, ws1)
        f.seedAuthorityScope(targets.ws2Client, ws2)
        f.seedAuthorityScope(targets.ws2Grant, ws2)
        f.seedAuthorityScope(targets.sysClient, sysWide)
        f.seedAuthorityScope(targets.multiWs, ws1, ws2)
        f.seedBindingScope(SYS, targets.ws2Red, ws2)
        f.seedBindingScope(SYS, targets.sysRed, sysWide)
        return targets
    }

    private fun workspaceRefusals(
        f: TransitionFixture,
        t: WorkspaceTargets,
    ): List<Pair<String, TransitionCommand>> =
        listOf(
            "sibling workspace client" to f.invalidation("r-ws2-client", t.ws2Client),
            "sibling workspace grant" to f.invalidation("r-ws2-grant", t.ws2Grant),
            "system-wide client" to f.invalidation("r-sys-client", t.sysClient),
            "multi-workspace principal" to f.invalidation("r-multi-ws", t.multiWs),
            "upstream in workspace scope" to f.invalidation("r-ws-up", ClosureScope.Authority(SYS, AuthorityKind.UPSTREAM, "idp-1")),
            "unverified system target" to f.invalidation("r-sys-missing", ClosureScope.Authority(SYS, AuthorityKind.GRANT, "missing")),
            "sibling workspace reduction" to f.reduction("r-red-ws2", t.ws2Red),
            "system-wide reduction" to f.reduction("r-red-sys", t.sysRed),
            "unverified reduction" to f.reduction("r-red-miss", TransitionFixture.binding("missing")),
        )

    private data class TenantTargets(
        val t1Grant: ClosureScope.Authority,
        val t1Binding: ClosureScope.Authority,
        val t1Principal: ClosureScope.Authority,
        val t1Red: ReductionBinding,
        val t2Grant: ClosureScope.Authority,
        val t2Binding: ClosureScope.Authority,
        val t2Principal: ClosureScope.Authority,
        val wideClient: ClosureScope.Authority,
        val multiPrincipal: ClosureScope.Authority,
        val t2Red: ReductionBinding,
        val wideRed: ReductionBinding,
    )

    private data class WorkspaceTargets(
        val ws1Grant: ClosureScope.Authority,
        val ws1Binding: ClosureScope.Authority,
        val ws1Client: ClosureScope.Authority,
        val ws1Principal: ClosureScope.Authority,
        val ws1Red: ReductionBinding,
        val ws2Client: ClosureScope.Authority,
        val ws2Grant: ClosureScope.Authority,
        val sysClient: ClosureScope.Authority,
        val multiWs: ClosureScope.Authority,
        val ws2Red: ReductionBinding,
        val sysRed: ReductionBinding,
    )
}

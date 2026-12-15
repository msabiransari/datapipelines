package co.datapipelines.application.transition

import co.datapipelines.application.SharedPostgres
import co.datapipelines.authorization.AuthorityKind
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.TransitionAudience
import co.datapipelines.authorization.TransitionError
import co.datapipelines.authorization.TransitionOutcome
import co.datapipelines.authorization.VerifiedTransitionContext
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteFenceTargets
import co.datapipelines.authorization.WriteScopeKind
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf

/** #1286 D4 and D5: which authority an administrator reaches, and which writes closing it stops. */
internal object AuthorityIsolationScenarios {
    fun refusals() {
        onCleanFixture { f ->
            val business = f.admin()
            val cases: List<Triple<String, VerifiedTransitionContext, String>> =
                listOf(
                    Triple("business to system", business, "system"),
                    Triple("business to shared", business, "shared"),
                    Triple("business to another business", business, "business:other"),
                    Triple("system workspace to shared", f.systemAdmin("ws-1"), "shared"),
                    Triple("system workspace to business", f.systemAdmin("ws-1"), "business:1"),
                    Triple("system instance to business", f.systemAdmin(), "business:1"),
                    Triple("business audience in system", business.copy(namespace = "system"), "system"),
                    Triple("business audience in shared", business.copy(namespace = "shared"), "shared"),
                    Triple("business audience, system scope", business.copy(scope = WriteScopeKind.SYSTEM), "business:1"),
                    Triple("system audience in business", business.copy(audience = TransitionAudience.SYSTEM), "business:1"),
                    Triple("system audience, business scope", f.systemAdmin().copy(scope = WriteScopeKind.BUSINESS), "system"),
                    Triple("shared non-upstream principal", f.systemAdmin(), "shared"),
                )
            cases.forEach { (case, context, namespace) ->
                withClue(case) {
                    val closure = ClosureScope.Authority(namespace, AuthorityKind.PRINCIPAL, "root")
                    f.transitions.begin(f.invalidation("cross-$case", closure), context) shouldBe
                        TransitionOutcome.Rejected(TransitionError.NOT_ALLOWED, TransitionCoordinator.REASON_CALLER_REFUSED)
                    f.count("write_fences") shouldBe 0
                    f.count("write_transitions") shouldBe 0
                }
            }
        }
    }

    fun permittedAndPersisted() {
        onCleanFixture { f ->
            val grant = ClosureScope.Authority(TransitionFixture.NAMESPACE, AuthorityKind.GRANT, "grant-1")
            val binding = ClosureScope.Authority.binding(TransitionFixture.NAMESPACE, "grant-1", "op|x", "r")
            val cases =
                listOf(
                    Triple(f.admin(), grant, "business:1/grant/grant-1"),
                    Triple(f.admin(), binding, "business:1/binding/7:grant-1|4:op|x|1:r"),
                    Triple(f.systemAdmin("ws-1"), ClosureScope.Authority("system", AuthorityKind.CLIENT, "c-1"), "system/client/c-1"),
                    Triple(f.systemAdmin(), ClosureScope.Authority("shared", AuthorityKind.UPSTREAM, "idp-1"), "shared/upstream/idp-1"),
                )
            cases.forEachIndexed { index, (context, closure, persisted) ->
                val done =
                    f.transitions
                        .begin(
                            f.invalidation("ok-$index", closure),
                            context,
                        ).shouldBeInstanceOf<TransitionOutcome.Completed>()
                SharedPostgres.ownerJdbc.queryForObject(
                    "SELECT authority_namespace || '/' || authority_kind || '/' || authority_id " +
                        "FROM write_transitions WHERE transition_id = ?",
                    String::class.java,
                    done.transitionId,
                ) shouldBe persisted
                closure.fenceTargets(context.namespace).forEach { f.fence(it)["closed"] shouldBe true }
            }
            // A session transition records no authority.
            f.transitions.begin(f.switchCommand(), f.browser()).shouldBeInstanceOf<TransitionOutcome.Completed>()
            f.count("write_transitions", "authority_namespace IS NULL AND authority_kind IS NULL AND authority_id IS NULL") shouldBe 1
        }
    }

    /** The same principal in each of its four roles, alone; another principal's write goes on. */
    fun principalInEveryRole() {
        val principal = "person-p"
        onCleanFixture { f ->
            val own = f.authorityOf(subjectId = principal)
            val delegated = f.authorityOf(subjectId = "user-9").copy(callerKind = WriteCallerKind.DELEGATED, callerId = "svc-1")
            val roles =
                mapOf(
                    "subject" to (own to emptySet()),
                    "caller" to (delegated.copy(callerId = principal) to emptySet()),
                    "delegator" to (delegated to setOf(principal)),
                    "actor" to (delegated.copy(acting = true, actorId = principal) to emptySet<String>()),
                )
            roles.forEach { (role, write) ->
                withClue(role) { f.admitAs("before-$role", write.first, write.second).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>() }
            }
            f.admitAs("before-other", delegated).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            val closure = ClosureScope.Authority(TransitionFixture.NAMESPACE, AuthorityKind.PRINCIPAL, principal)
            val pending = f.transitions.begin(f.invalidation("disable", closure), f.admin()).shouldBeInstanceOf<TransitionOutcome.Pending>()
            f.count("write_transition_decisions", "transition_id = '${pending.transitionId}'") shouldBe roles.size.toLong()
            roles.forEach { (role, write) ->
                withClue(role) {
                    f.admitAs("after-$role", write.first, write.second) shouldBe WriteAdmissionOutcome.Denied(reason = "fence_closed")
                }
            }
            f.admitAs("after-other", delegated).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
        }
    }

    /** Closing the shared trust in a provider stops the Business writes that rely on it, and no write of another provider. */
    fun sharedUpstreamProvider() {
        onCleanFixture { f ->
            val closed = WriteFenceTargets.upstreamAuthority(TransitionAuthorityRules.SHARED_NAMESPACE, "idp-1")
            val other = WriteFenceTargets.upstreamAuthority(TransitionAuthorityRules.SHARED_NAMESPACE, "idp-2")
            val decision = f.admit("before", extraFences = setOf(closed)).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>().record
            val closure = ClosureScope.Authority(TransitionAuthorityRules.SHARED_NAMESPACE, AuthorityKind.UPSTREAM, "idp-1")
            f.transitions.begin(f.invalidation("distrust", closure), f.admin()) shouldBe
                TransitionOutcome.Rejected(TransitionError.NOT_ALLOWED, TransitionCoordinator.REASON_CALLER_REFUSED)
            val pending =
                f.transitions.begin(f.invalidation("distrust", closure), f.systemAdmin()).shouldBeInstanceOf<TransitionOutcome.Pending>()
            f.count(
                "write_transition_decisions",
                "transition_id = '${pending.transitionId}' AND decision_id = '${decision.decisionId}'",
            ) shouldBe 1
            f.admit("after", extraFences = setOf(closed)) shouldBe WriteAdmissionOutcome.Denied(reason = "fence_closed")
            f.admit("other", extraFences = setOf(other)).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
        }
    }
}

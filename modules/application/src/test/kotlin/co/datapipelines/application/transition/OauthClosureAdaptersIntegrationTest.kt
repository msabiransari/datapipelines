package co.datapipelines.application.transition

import co.datapipelines.auth.oauth.OauthRevocationRepository
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.authorization.AuthorityKind
import co.datapipelines.authorization.ClosedAuthority
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.EligibilityEvidence
import co.datapipelines.authorization.EligibilityVerdict
import co.datapipelines.authorization.TargetApplyOutcome
import co.datapipelines.authorization.TransitionAction
import co.datapipelines.authorization.TransitionEligibility
import co.datapipelines.authorization.TransitionPins
import co.datapipelines.authorization.TransitionTargetApplier
import co.datapipelines.authorization.TransitionView
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteScopeKind
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/**
 * Which transitions recovery answers itself, refuses, or hands to their own adapter (#1239 §A.4, D5). The database refuses
 * a malformed row, so the adapters are given one directly, as a database restored without that constraint would give it.
 */
class OauthClosureAdaptersIntegrationTest {
    @Test
    fun `each of the nine exact rows is answered by the closure itself`() {
        val asked = AskedAdapters()
        EXACT.forEach { (label, row) ->
            withClue(label) {
                asked.eligibility.gather(row, SOON) shouldBe EligibilityEvidence.Observed(NOW, eligible = true, reason = "oauth_revocation")
                asked.eligibility.recheck(row, EVIDENCE, emptyMap(), NOW) shouldBe EligibilityVerdict.Eligible
                asked.applier.apply(row, emptyMap()) shouldBe TargetApplyOutcome.Applied()
            }
        }
        EXACT.size shouldBe 9
        asked.calls.shouldBeEmpty()
    }

    @Test
    fun `a reserved executor's row that no writer stores is refused, reaches no other adapter and changes nothing`() {
        onCleanFixture { f ->
            val seed = OauthClosureSeed()
            f.assembly.oauthClosures(OauthRevocationRepository(f.jdbc, OauthSide.SYSTEM)).begin(seed.revoke("control"))
            val before = snapshot(f)
            val asked = AskedAdapters()
            malformed().forEach { (label, row) ->
                withClue(label) {
                    asked.eligibility.gather(row, SOON) shouldBe EligibilityEvidence.Observed(NOW, eligible = false, reason = MALFORMED)
                    asked.eligibility.recheck(row, EVIDENCE, emptyMap(), NOW) shouldBe EligibilityVerdict.Changed(MALFORMED)
                    asked.applier.apply(row, emptyMap()) shouldBe TargetApplyOutcome.Changed(MALFORMED)
                }
            }
            asked.calls.shouldBeEmpty()
            snapshot(f) shouldBe before
            f.issuance.grants.shouldBeEmpty()
        }
    }

    @Test
    fun `every other caller's row reaches its own adapter exactly once and gets that answer`() {
        val child = EXACT.getValue("system code_child")
        val others =
            mapOf(
                "a browser logout" to
                    child.copy(
                        action = TransitionAction.LOGOUT,
                        callerKind = WriteCallerKind.HUMAN,
                        callerId = "u",
                        subjectId = "u",
                        sid = UUID.randomUUID(),
                        targetRef = "session:1",
                        closedAuthority = null,
                    ),
                "an administrator's grant removal" to
                    child.copy(callerKind = WriteCallerKind.HUMAN, callerId = "u", clientId = "c", subjectId = "u"),
                "a person named like the executor" to child.copy(callerKind = WriteCallerKind.HUMAN),
                "another maintenance executor" to child.copy(callerId = "other-maintenance"),
            )
        others.forEach { (label, row) ->
            withClue(label) {
                val asked = AskedAdapters()
                asked.eligibility.gather(row, SOON) shouldBeSameInstanceAs EVIDENCE
                asked.eligibility.recheck(row, EVIDENCE, emptyMap(), NOW) shouldBeSameInstanceAs VERDICT
                asked.applier.apply(row, emptyMap()) shouldBeSameInstanceAs APPLIED
                asked.calls shouldBe listOf("gather", "recheck", "apply")
            }
        }
    }

    /** The two private adapters over a delegate that records every question it is asked. */
    private class AskedAdapters {
        val calls = mutableListOf<String>()
        val eligibility =
            OauthClosureEligibility(
                object : TransitionEligibility {
                    override fun gather(
                        transition: TransitionView,
                        deadline: Instant,
                    ): EligibilityEvidence = EVIDENCE.also { calls += "gather" }

                    override fun recheck(
                        transition: TransitionView,
                        evidence: EligibilityEvidence,
                        lockedEpochs: Map<Digest32, Long>,
                        now: Instant,
                    ): EligibilityVerdict = VERDICT.also { calls += "recheck" }
                },
                Clock.fixed(NOW, ZoneOffset.UTC),
            )
        val applier = OauthClosureApplier(TransitionTargetApplier { _, _ -> APPLIED.also { calls += "apply" } })
    }

    private fun snapshot(f: TransitionFixture): List<List<Map<String, Any?>>> =
        listOf("write_transitions", "write_transition_fences", "write_fences", "oauth_families", "oauth_grants", "oauth_revocations")
            .map { f.jdbc.jdbcTemplate.queryForList("SELECT to_jsonb(t)::text AS stored FROM public.$it t ORDER BY 1") }

    private fun malformed(): Map<String, TransitionView> {
        val child = EXACT.getValue("system code_child")
        val business = EXACT.getValue("business code_child")
        val key = EXACT.getValue("system signing_key")
        return mapOf(
            "a session target" to child.copy(targetRef = "session:$ID"),
            "a registry target" to child.copy(targetRef = "registry:provider:$ID"),
            "an unknown kind" to child.copy(targetRef = "oauth:synthetic"),
            "a kind and an authority that disagree" to child.copy(targetRef = "oauth:service:$ID"),
            "an authority of another id" to child.copy(closedAuthority = grant("system", "oauth-family:${UUID(0, 1)}")),
            "no authority" to child.copy(closedAuthority = null),
            "an upper-case id" to child.copy(targetRef = "oauth:code_child:${ID.uppercase()}"),
            "a Business executor in the System namespace" to business.copy(namespace = "system"),
            "a Business executor in a namespace of its own" to
                business.copy(namespace = "business:1", closedAuthority = grant("business:1", "oauth-family:$ID")),
            "a Business originating action" to
                business.copy(targetRef = "oauth:origin_authority:$ID", closedAuthority = grant("business", "oauth-action:$ID")),
            "a key of the other side" to key.copy(targetRef = "oauth:signing_key:business-$ID"),
            "another action" to child.copy(action = TransitionAction.AUTHORITY_INVALIDATION),
            "another scope" to child.copy(scope = WriteScopeKind.BUSINESS),
            "a session id" to child.copy(sid = UUID.randomUUID()),
            "an actor" to child.copy(actorId = "someone"),
            "a tenant" to child.copy(tenantId = "t-1"),
            "a workspace" to child.copy(workspaceId = "ws-1"),
            "a client that is not the executor" to child.copy(clientId = "c"),
            "a subject that is not the executor" to child.copy(subjectId = "u"),
        )
    }

    private companion object {
        const val ID = "8f1c2d3e-0000-4000-8000-00000000000a"
        const val MALFORMED = "oauth_closure_malformed"
        val NOW: Instant = Instant.parse("2026-12-27T00:00:00Z")
        val SOON: Instant = NOW.plusSeconds(5)
        val EVIDENCE = EligibilityEvidence.Observed(NOW, eligible = true, reason = "delegate")
        val VERDICT = EligibilityVerdict.Unavailable("delegate")
        val APPLIED = TargetApplyOutcome.Changed("delegate")

        val EXACT: Map<String, TransitionView> =
            listOf(
                exact("system", "code_child", grant("system", "oauth-family:$ID")),
                exact("system", "consent", grant("system", "oauth-consent:$ID")),
                exact("system", "service", grant("system", "oauth-service:$ID")),
                exact("system", "origin_authority", grant("system", "oauth-action:$ID")),
                exact("system", "signing_key", key("system", "18:issuer-signing-key|13:dp-system+jwt|43:system-$ID")),
                exact("business", "code_child", grant("business", "oauth-family:$ID")),
                exact("business", "consent", grant("business", "oauth-consent:$ID")),
                exact("business", "service", grant("business", "oauth-service:$ID")),
                exact("business", "signing_key", key("business", "18:issuer-signing-key|15:dp-business+jwt|45:business-$ID")),
            ).toMap()

        fun grant(
            namespace: String,
            id: String,
        ) = ClosedAuthority(namespace, AuthorityKind.GRANT, id)

        fun key(
            namespace: String,
            id: String,
        ) = ClosedAuthority(namespace, AuthorityKind.BINDING, id)

        fun exact(
            side: String,
            kind: String,
            authority: ClosedAuthority,
        ): Pair<String, TransitionView> {
            val isKey = kind == "signing_key"
            val executor = "oauth-closure-$side"
            return "$side $kind" to
                TransitionView(
                    transitionId = UUID.randomUUID(),
                    action = if (isKey) TransitionAction.AUTHORITY_INVALIDATION else TransitionAction.GRANT_REMOVAL,
                    namespace = side,
                    callerKind = WriteCallerKind.MAINTENANCE,
                    callerId = executor,
                    clientId = executor,
                    subjectId = executor,
                    actorId = null,
                    sid = null,
                    scope = if (side == "system") WriteScopeKind.SYSTEM else WriteScopeKind.BUSINESS,
                    tenantId = null,
                    workspaceId = null,
                    targetRef = if (isKey) "oauth:$kind:$side-$ID" else "oauth:$kind:$ID",
                    pins = TransitionPins(sourceId = "receipt", sourceRevision = 1),
                    expectedRevision = 1,
                    pendingRevision = 2,
                    createdAt = NOW,
                    closedAuthority = authority,
                )
        }
    }
}

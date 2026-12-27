package co.datapipelines.authorization

import co.datapipelines.authorization.OauthContractFixtures.ASSIGNMENT
import co.datapipelines.authorization.OauthContractFixtures.CLIENT
import co.datapipelines.authorization.OauthContractFixtures.LATER
import co.datapipelines.authorization.OauthContractFixtures.LINEAGE_FENCE
import co.datapipelines.authorization.OauthContractFixtures.NOW
import co.datapipelines.authorization.OauthContractFixtures.PERSON
import co.datapipelines.authorization.OauthContractFixtures.id
import co.datapipelines.authorization.OauthContractFixtures.selection
import co.datapipelines.authorization.OauthContractFixtures.signIn
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

/**
 * The refusals of each #1239 port are told apart by their type and never by their text: 401, 403, 409 and 503 follow from
 * the type, so a denial that equalled an outage of the same reason would answer the wrong one.
 */
class OauthTypedOutcomesTest {
    private val refusals: Map<String, List<Any>> =
        mapOf(
            "opening a session" to
                listOf(
                    SessionOpenOutcome.Denied(REASON),
                    SessionOpenOutcome.Conflict(REASON, CLIENT, null),
                    SessionOpenOutcome.Impaired(REASON),
                ),
            "checking a session" to
                listOf(
                    BrowserSessionVerdict.Denied(REASON),
                    BrowserSessionVerdict.Conflict(REASON),
                    BrowserSessionVerdict.Impaired(REASON),
                ),
            "issuing a resource grant" to
                listOf(
                    ResourceGrantOutcome.Restricted(BusinessSessionState.CHOOSING),
                    ResourceGrantOutcome.Denied(REASON),
                    ResourceGrantOutcome.Conflict(REASON),
                    ResourceGrantOutcome.Impaired(REASON),
                ),
            "using a Business grant" to
                listOf(
                    BusinessGrantVerdict.Restricted(BusinessSessionState.CHOOSING),
                    BusinessGrantVerdict.Denied(REASON),
                    BusinessGrantVerdict.Conflict(REASON),
                    BusinessGrantVerdict.Impaired(REASON),
                ),
            "using a System grant" to
                listOf(
                    SystemGrantVerdict.Refused(REASON),
                    SystemGrantVerdict.Denied(REASON),
                    SystemGrantVerdict.Unavailable(REASON),
                ),
            "minting for a System client" to
                listOf(
                    SystemMintDecision.Denied(REASON),
                    SystemMintDecision.Stale(REASON),
                    SystemMintDecision.Unavailable(REASON),
                ),
            "using a System client" to
                listOf(SystemUseDecision.Denied(REASON), SystemUseDecision.Stale(REASON), SystemUseDecision.Unavailable(REASON)),
            "asking for a System confirmation" to
                listOf(SystemConsentDecision.Denied(REASON), SystemConsentDecision.Unavailable(REASON)),
            "asking for a Business confirmation" to
                listOf(DelegationConsentState.Ended(REASON), DelegationConsentState.Unavailable(REASON)),
            "preparing a pickup" to
                listOf(
                    DelegationPreparation.Denied(REASON),
                    DelegationPreparation.Conflict(REASON),
                    DelegationPreparation.Unavailable(REASON),
                ),
            "picking up a subject token" to
                listOf(
                    DelegationSubjectOutcome.Denied(REASON),
                    DelegationSubjectOutcome.Conflict(REASON),
                    DelegationSubjectOutcome.Unavailable(REASON),
                ),
            "withdrawing a confirmation" to
                listOf(
                    DelegationWithdrawalOutcome.Ended,
                    DelegationWithdrawalOutcome.Settling,
                    DelegationWithdrawalOutcome.Unknown,
                    DelegationWithdrawalOutcome.Unavailable(REASON),
                ),
            "sealing a proof" to listOf(SignInProofIssue.Denied(REASON), SignInProofIssue.Unavailable(REASON)),
            "starting a link" to listOf(LinkBegin.Denied(REASON), LinkBegin.Unavailable(REASON)),
            "reading an intent" to listOf(LinkIntentReading.Denied(REASON), LinkIntentReading.Unavailable(REASON)),
            "reading a proof" to listOf(SignInProofVerdict.Denied(REASON), SignInProofVerdict.Unavailable(REASON)),
            "reading a client" to
                listOf(InteractiveClientResolution.Denied(REASON), InteractiveClientResolution.Unavailable(REASON)),
            "listing providers" to
                listOf(SignInBindings.Listed(emptyList()), SignInBindings.Denied(REASON), SignInBindings.Unavailable(REASON)),
            "asking who is eligible" to
                listOf(EligibilityAnswerV1.Answered(emptyList()), EligibilityAnswerV1.Unavailable(REASON)),
            "asking about a tenant" to listOf(TenantAccessVerdict.Denied(REASON), TenantAccessVerdict.Unavailable(REASON)),
            "asking about a target" to listOf(ActingTargetVerdict.Denied(REASON), ActingTargetVerdict.Unavailable(REASON)),
            "asking about a side" to
                listOf(ClientSideVerdict.Closed(REASON), ClientSideVerdict.Stale(REASON), ClientSideVerdict.Unavailable(REASON)),
        )

    @Test
    fun `two refusals of one port are never equal, whatever their reason`() {
        assertEquals(PORTS, refusals.size)
        refusals.forEach { (port, outcomes) -> assertEquals(outcomes.size, outcomes.toSet().size, port) }
    }

    @Test
    fun `an allowed answer keeps the exact facts it allows`() {
        val eligible = EligibleCandidate(ASSIGNMENT, selection.scope, NOW, LATER)
        assertEquals(listOf(eligible), EligibilityAnswerV1.Answered(listOf(eligible)).eligible)
        assertEquals(7L, TenantAccessVerdict.Allowed(7L).revision)
        val binding = SignInBinding(signIn.providerId, "Example sign-in", signIn.providerBindingId, 1L, LINEAGE_FENCE)
        assertEquals(
            LINEAGE_FENCE,
            SignInBindings
                .Listed(listOf(binding))
                .bindings
                .single()
                .fenceTarget,
        )
        val authority = OauthContractFixtures.mintAuthority()
        assertEquals(authority, SystemMintDecision.Allowed(authority).authority)
        assertEquals(setOf(LINEAGE_FENCE), SystemUseDecision.Allowed(OauthContractFixtures.action, setOf(LINEAGE_FENCE)).fenceTargets)
        val confirmed = OauthContractFixtures.consent()
        assertEquals(confirmed, SystemConsentDecision.Live(confirmed).consent)
        val withdrawal = DelegationWithdrawal(confirmed.authorizationId, 1L, PERSON, "correlation-1")
        assertEquals(PERSON, withdrawal.subjectId)
    }

    @Test
    fun `a verified proof names what it was bound to and not who signed in`() {
        val proof =
            VerifiedSignInProof(
                proofId = id(74),
                purpose = SignInProofPurpose.TRANSITION_STATUS,
                clientId = CLIENT,
                providerId = signIn.providerId,
                providerRevision = 1L,
                attemptId = id(75),
                identity = VerifiedUpstreamIdentity("https://idp.example", SUBJECT, NOW, "$SUBJECT@example.test", LATER),
                principalId = PERSON,
                identityLinkId = signIn.identityLinkId,
                link = null,
                transitionId = id(71),
                expiresAt = LATER,
            )
        val shown = SignInProofVerdict.Verified(proof).toString()
        assertEquals(true, id(71).toString() in shown)
        assertFalse(SUBJECT in shown || "idp.example" in shown)
    }

    private companion object {
        const val REASON = "same_reason"
        const val SUBJECT = "synthetic-upstream-subject"
        const val PORTS = 22
    }
}

package co.datapipelines.authorization

import co.datapipelines.authorization.OauthContractFixtures.ACTOR
import co.datapipelines.authorization.OauthContractFixtures.ASSIGNMENT
import co.datapipelines.authorization.OauthContractFixtures.AUDIENCE
import co.datapipelines.authorization.OauthContractFixtures.BACKEND
import co.datapipelines.authorization.OauthContractFixtures.CLIENT
import co.datapipelines.authorization.OauthContractFixtures.NOW
import co.datapipelines.authorization.OauthContractFixtures.PERSON
import co.datapipelines.authorization.OauthContractFixtures.SYSTEM_AUDIENCE
import co.datapipelines.authorization.OauthContractFixtures.TENANT
import co.datapipelines.authorization.OauthContractFixtures.action
import co.datapipelines.authorization.OauthContractFixtures.id
import co.datapipelines.authorization.OauthContractFixtures.selection
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** What a deployment answers before the owner of a gate has delivered it (#1239 §A.4): every default refuses. */
class OauthRefusingDefaultsTest {
    @Test
    fun `no side is open and no clearance or owner epoch is known`() {
        for (side in RegistrySide.entries) {
            assertEquals(
                ClientSideVerdict.Unavailable("client_side_access_not_installed"),
                ClientSideAccess.REFUSING.requireOpen(id(1), side, "scope", 1L),
            )
            for (work in SideWorkClass.entries) {
                assertEquals(
                    ClientSideVerdict.Unavailable("ordinary_side_access_not_installed"),
                    OrdinarySideAccess.REFUSING.requireCurrent(side, "scope", work),
                )
            }
            assertNull(SideClearanceSource.ABSENT.current(side))
            assertNull(OwnerEpochReader.ABSENT.currentEpoch(side, PERSON))
        }
    }

    @Test
    fun `nobody is eligible, no tenant is granted and nobody acts`() {
        val request =
            EligibilityRequestV1(
                decisionId = id(60),
                callerPrincipalId = PERSON,
                subjectPrincipalId = PERSON,
                actorPrincipalId = null,
                clientId = CLIENT,
                audience = AUDIENCE,
                binding = EligibilityBinding(id(20), id(22), id(21)),
                candidates = listOf(EligibilityCandidate(ASSIGNMENT, selection.scope)),
                primaryTime = NOW,
            )
        assertEquals(EligibilityAnswerV1.Unavailable("eligibility_not_installed"), EligibilityHook.ABSENT.v1(request))
        assertEquals(TenantAccessVerdict.Unavailable("tenant_access_not_installed"), TenantAccessState.ABSENT.check(PERSON, TENANT))
        val pair = ActingTargetRequest(id(61), ACTOR, id(62), PERSON, ASSIGNMENT, CLIENT, selection.scope, NOW)
        assertEquals(ActingTargetVerdict.Unavailable("acting_policy_not_installed"), ActingTargetPolicy.ABSENT.check(pair))
    }

    @Test
    fun `no System credential can be minted or used`() {
        val access = SystemClientAccess.Refusing
        val lineage = OauthContractFixtures.systemGrant().lineage
        val service = OauthContractFixtures.service
        assertEquals(
            SystemMintDecision.Unavailable("system_client_access_not_installed"),
            access.resolveForMint(OauthContractFixtures.clientPins, service, SYSTEM_AUDIENCE, null),
        )
        assertEquals(
            SystemUseDecision.Unavailable("system_client_access_not_installed"),
            access.authorizeUse(lineage, OauthContractFixtures.target, action.action),
        )
        assertFalse(ManagedOnboardingRegistration.NONE.isRegistered(CLIENT, AUDIENCE))
        assertEquals(LinkIntentReading.Denied("link_intent_reader_absent"), LinkIntentReader.NONE.current(id(75)))
        assertNull(SystemWriteTargetResolver.FAIL_CLOSED.resolve("pipeline.execute", 1, "resource", 1))
    }

    @Test
    fun `nothing is delegated on either side`() {
        val consents = SystemDelegationConsents.Refusing
        val request = SystemConsentRequest(OauthContractFixtures.member, CLIENT, SYSTEM_AUDIENCE, OauthContractFixtures.selectors)
        val refused = SystemConsentDecision.Unavailable("system_delegation_consents_not_installed")
        assertEquals(refused, consents.forPickup(request))
        assertEquals(refused, consents.current(BACKEND))
        assertEquals(
            DelegationConsentState.Unavailable("delegation_consents_not_installed"),
            BusinessDelegationConsents.ABSENT.current(id(30)),
        )
    }
}

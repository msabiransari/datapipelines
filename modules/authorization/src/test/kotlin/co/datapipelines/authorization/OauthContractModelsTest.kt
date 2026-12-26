package co.datapipelines.authorization

import co.datapipelines.authorization.OauthContractFixtures.ACTOR
import co.datapipelines.authorization.OauthContractFixtures.ASSIGNMENT
import co.datapipelines.authorization.OauthContractFixtures.AUDIENCE
import co.datapipelines.authorization.OauthContractFixtures.CLIENT
import co.datapipelines.authorization.OauthContractFixtures.LATER
import co.datapipelines.authorization.OauthContractFixtures.LINEAGE_FENCE
import co.datapipelines.authorization.OauthContractFixtures.NOW
import co.datapipelines.authorization.OauthContractFixtures.PERSON
import co.datapipelines.authorization.OauthContractFixtures.assertRefused
import co.datapipelines.authorization.OauthContractFixtures.id
import co.datapipelines.authorization.OauthContractFixtures.selection
import co.datapipelines.authorization.OauthContractFixtures.session
import co.datapipelines.authorization.OauthContractFixtures.signIn
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The #1239 models refuse every shape that would let a session, a grant or an eligibility answer stand on less than its
 * exact facts, and none of the ones that carry a credential ever prints it.
 */
class OauthContractModelsTest {
    @Test
    fun `a session has a selection, a subject and an actor exactly when its state says so`() {
        val selected = setOf(BusinessSessionState.ACTIVE, BusinessSessionState.ACTING)
        BusinessSessionState.entries.forEach { state ->
            val session = session(state)
            assertEquals(state in selected, session.selection != null)
            assertEquals(state == BusinessSessionState.UNBOUND, session.subjectPrincipalId == null)
            assertEquals(state == BusinessSessionState.ACTING, session.actorPrincipalId != null)
        }

        val selectionRule = "Exactly an active or acting session has a selection"
        assertRefused(selectionRule) { session().copy(selection = null) }
        assertRefused(selectionRule) { session(BusinessSessionState.CHOOSING).copy(selection = selection) }
        assertRefused("Only an unbound session has no subject") { session().copy(subjectPrincipalId = null) }
        assertRefused("Only an unbound session has no subject") { session(BusinessSessionState.UNBOUND).copy(subjectPrincipalId = PERSON) }
        assertRefused("Exactly an acting session has an actor") { session().copy(actorPrincipalId = ACTOR) }
        assertRefused("Exactly an acting session has an actor") { session(BusinessSessionState.ACTING).copy(actorPrincipalId = null) }
    }

    @Test
    fun `an interactive client pairs a browser with its origin and has a return`() {
        val browser =
            InteractiveClient(
                side = RegistrySide.BUSINESS,
                clientId = CLIENT,
                resource = AUDIENCE,
                kind = EntryKind.BROWSER,
                origin = "https://app.example",
                redirects = setOf("https://app.example/return"),
                acceptsWorkspace = false,
                clientRevision = 1L,
                fenceTargets = setOf(LINEAGE_FENCE),
            )
        assertNull(browser.copy(kind = EntryKind.NATIVE, origin = null).origin)
        assertRefused("Only a browser client has an origin") { browser.copy(origin = null) }
        assertRefused("Only a browser client has an origin") { browser.copy(kind = EntryKind.NATIVE) }
        assertRefused("An interactive client has a return and a positive revision") { browser.copy(redirects = emptySet()) }
        assertRefused("An interactive client has a return and a positive revision") { browser.copy(clientRevision = 0L) }
    }

    @Test
    fun `an eligibility check names one caller, one subject and each candidate once`() {
        val candidate = EligibilityCandidate(ASSIGNMENT, selection.scope)
        val own =
            EligibilityRequestV1(
                decisionId = id(60),
                callerPrincipalId = PERSON,
                subjectPrincipalId = PERSON,
                actorPrincipalId = null,
                clientId = CLIENT,
                audience = AUDIENCE,
                binding = EligibilityBinding(signIn.providerId, signIn.providerBindingId, signIn.identityLinkId),
                candidates = listOf(candidate),
                primaryTime = NOW,
            )
        assertEquals(ACTOR, own.copy(callerPrincipalId = ACTOR, actorPrincipalId = ACTOR).callerPrincipalId)
        assertRefused("A check names its audience") { own.copy(audience = " ") }
        assertRefused("An actor is never the subject") { own.copy(actorPrincipalId = PERSON) }
        assertRefused("The caller is the actor or the subject") { own.copy(callerPrincipalId = ACTOR) }
        assertRefused("The caller is the actor or the subject") { own.copy(actorPrincipalId = ACTOR) }
        assertRefused("Every candidate is asked once") { own.copy(candidates = listOf(candidate, candidate)) }
    }

    @Test
    fun `an eligible interval includes its start and excludes its end`() {
        val eligible = EligibleCandidate(ASSIGNMENT, selection.scope, NOW, LATER)
        assertFalse(eligible.covers(NOW.minusNanos(1)))
        assertTrue(eligible.covers(NOW))
        assertTrue(eligible.covers(LATER.minusNanos(1)))
        assertFalse(eligible.covers(LATER))
    }

    @Test
    fun `the eligibility operation keeps its frozen version one identity`() {
        assertEquals("eligibility.check", EligibilityHook.OPERATION_ID)
        assertEquals("eligibility.check.v1", EligibilityHook.SCHEMA)
        assertEquals(WriteChannel.INTERNAL, EligibilityHook.CHANNEL)
        assertEquals(2L, EligibilityHook.TIMEOUT.seconds)
    }

    @Test
    fun `wire values round trip and an unknown one is refused`() {
        SignInProofPurpose.entries.forEach { assertEquals(it, SignInProofPurpose.fromWire(it.wire)) }
        SystemGrantScope.entries.forEach { assertEquals(it, SystemGrantScope.fromWire(it.wire)) }
        assertRefused("Unsupported proof purpose: password_reset") { SignInProofPurpose.fromWire("password_reset") }
        assertRefused("Unsupported System grant scope: tenant") { SystemGrantScope.fromWire("tenant") }
        assertEquals(listOf("read", "write", "maintenance"), SideWorkClass.entries.map { it.wire })
    }

    @Test
    fun `each proof target is for its own purpose`() {
        val link = SignInProofTarget.IdentityLink(LinkProofSubject(PERSON, id(70), id(10), 4L))
        val status = SignInProofTarget.TransitionStatus(id(71), PERSON, signIn.identityLinkId)
        val targets = listOf(SignInProofTarget.ManagedOnboarding, link, status)
        assertEquals(SignInProofPurpose.entries.toList(), targets.map { it.purpose })
    }

    @Test
    fun `a clearance names a scope at a positive epoch`() {
        assertEquals(1L, SideClearance(id(1), "system", 1L).epoch)
        assertRefused("A clearance names a scope at a positive epoch") { SideClearance(id(1), " ", 1L) }
        assertRefused("A clearance names a scope at a positive epoch") { SideClearance(id(1), "system", 0L) }
    }

    @Test
    fun `an identity needs an issuer and a subject and prints neither`() {
        val identity = VerifiedUpstreamIdentity("https://idp.example", SECRET, NOW)
        assertFalse(SECRET in identity.toString() || "idp.example" in identity.toString())
        val message = "A verified identity has an issuer and a subject"
        assertRefused(message) { identity.copy(issuer = " ") }
        assertRefused(message) { identity.copy(subject = "") }
    }

    @Test
    fun `nothing that carries a credential prints it`() {
        val holders =
            listOf(
                IssuedSessionCredentials(SECRET, SECRET, LATER, SECRET),
                TransitionStatusFallback("/status/1", SECRET),
                SessionOpenRequest(SECRET, "https://app.example", mapOf(CLIENT to SECRET), SECRET),
                BrowserSessionProofs(CLIENT, SECRET, SECRET, SECRET, "https://app.example"),
                IssuedResourceGrant(id(12), SECRET, selection.scope, LATER, 600L),
                IssuedDelegationSubject(SECRET, id(72), id(73), 1L, LATER),
                SignInProofBinding(RegistrySide.BUSINESS, CLIENT, "https://app.example", SECRET),
                IssuedSignInProof(id(74), SECRET, LATER),
            )
        holders.forEach { assertFalse(SECRET in it.toString()) { "${it.javaClass.simpleName} prints its credential" } }
        // The outcomes that wrap them print through them.
        val credentials = IssuedSessionCredentials(SECRET, SECRET, LATER, SECRET)
        val wrapped =
            listOf(
                SessionOpenOutcome.Active(session(), credentials),
                SessionOpenOutcome.Restricted(session(BusinessSessionState.CHOOSING), credentials),
                SessionOpenOutcome.Conflict("unsettled", CLIENT, TransitionStatusFallback("/status/1", SECRET)),
                ResourceGrantOutcome.Active(IssuedResourceGrant(id(12), SECRET, selection.scope, LATER, 600L)),
                DelegationSubjectOutcome.Issued(IssuedDelegationSubject(SECRET, id(72), id(73), 1L, LATER)),
                SignInProofIssue.Issued(IssuedSignInProof(id(74), SECRET, LATER)),
            )
        wrapped.forEach { assertFalse(SECRET in it.toString()) { "${it.javaClass.simpleName} prints a credential" } }
    }

    @Test
    fun `only an opened session is part of an open outcome`() {
        val credentials = IssuedSessionCredentials("a", "b", LATER, "c")
        assertNotNull(SessionOpenOutcome.Active(session(), credentials).session)
        assertNotNull(SessionOpenOutcome.Restricted(session(BusinessSessionState.NO_ACCESS), credentials).session)
        val refused =
            listOf(
                SessionOpenOutcome.Denied("opening_grant_spent"),
                SessionOpenOutcome.Conflict("unsettled", CLIENT, null),
                SessionOpenOutcome.Impaired("primary"),
            )
        refused.forEach { assertNull(it.session) }
    }

    @Test
    fun `a Business confirmation is pinned at positive revisions`() {
        val consent =
            LockedDelegationConsent(
                authorizationId = id(30),
                authorizationRevision = 1L,
                principalId = PERSON,
                sid = id(10),
                sessionRevision = 4L,
                contextRevision = 5L,
                clientId = CLIENT,
                assignmentId = ASSIGNMENT,
                assignmentRevision = 3L,
                delegationClientId = id(4),
                ownerEpoch = 1L,
                enableEpoch = 1L,
                delegationKeyId = id(32),
                operationGrantId = id(31),
                operationGrantRevision = 1L,
                targetAudience = AUDIENCE,
                operation = OauthContractFixtures.use.delegated,
                generation = 1L,
                expiresAt = LATER,
            )
        val broken =
            listOf(
                { consent.copy(authorizationRevision = 0L) },
                { consent.copy(sessionRevision = 0L) },
                { consent.copy(contextRevision = 0L) },
                { consent.copy(assignmentRevision = 0L) },
                { consent.copy(ownerEpoch = 0L) },
                { consent.copy(enableEpoch = 0L) },
                { consent.copy(operationGrantRevision = 0L) },
                { consent.copy(generation = 0L) },
            )
        broken.forEach { assertRefused("Consent revisions are positive", it) }
        assertThrows(IllegalArgumentException::class.java) { consent.copy(generation = -1L) }
    }

    private companion object {
        const val SECRET = "synthetic-credential-value"
    }
}

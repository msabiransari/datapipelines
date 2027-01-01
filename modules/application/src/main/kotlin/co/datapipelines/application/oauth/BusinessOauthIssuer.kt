package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.BusinessSignInBackend
import co.datapipelines.auth.oauth.OauthBackend
import co.datapipelines.authorization.BrowserSessionVerifier
import co.datapipelines.authorization.BusinessBrowserCallerPort
import co.datapipelines.authorization.BusinessDelegationSubjectIssuer
import co.datapipelines.authorization.DelegationWithdrawals
import co.datapipelines.authorization.GrantVerifier
import co.datapipelines.authorization.ResourceGrantIssuer
import co.datapipelines.authorization.SessionIssuer
import co.datapipelines.authorization.SignInProofIssuer
import co.datapipelines.authorization.SignInProofVerifier

/**
 * One assembled Business issuer (#1239). The web layer mounts [oauth] and [signIn]; every other member is a port that a
 * later owner calls inside DP, and none of them is a bean or a route by itself.
 */
class BusinessOauthIssuer internal constructor(
    system: OauthBackend,
    parts: BusinessOauthParts,
    systemResource: String,
) {
    private val people = BusinessPeople(parts)
    private val evidence = BusinessEvidence(parts)
    private val selections = BusinessSelections(parts)
    private val reader = BusinessSessionReader(parts, people)
    private val browser = BrowserProofs(parts)
    private val writer = OAuthBrowserSessionWriter(parts)
    private val mint = BusinessMint(parts)
    private val sessionAuthority = VerifiedSessionAuthority(parts, reader, selections)
    private val links = LinkSignIns(parts, reader)
    private val proofs = BusinessSignInProofs(parts, evidence, people, reader, links)

    internal val business: BusinessOauthBackend = BusinessOauthRuntime(parts, people, selections, BusinessNativeGrant(parts, writer, mint))

    /** The protocol routes of both sides. */
    val oauth: OauthBackend = SidedOauthBackend(system, business, systemResource)

    val sessions: SessionIssuer =
        BusinessSessionOpening(parts, people, selections, PreviousSessions(parts, evidence), reader, writer)

    /** The provider list, the provider's return and the session opening. */
    val signIn: BusinessSignInBackend = BusinessSignInRuntime(parts, BusinessCallbackFlow(parts, people, evidence, links), sessions)

    /** Verifies the browser of the session routes (#1294). */
    val sessionVerifier: BrowserSessionVerifier = BusinessSessionVerification(parts, reader, browser)

    /** Gives a verified session its resource grants (#1294). */
    val resourceGrants: ResourceGrantIssuer = BusinessResourceGrants(parts, sessionAuthority, mint)

    /** Issues the subject token of a confirmation inside the transaction that records the pickup (#1296). */
    val delegationSubjects: BusinessDelegationSubjectIssuer =
        BusinessDelegationSubjects(parts, sessionAuthority, BusinessDelegationStanding(parts), mint)

    /** Ends a person's confirmation for the registry that recorded it (#1296). */
    val delegationWithdrawals: DelegationWithdrawals =
        ConsentWithdrawals(parts.transactions, OauthFamilyEnd(parts.transactions, parts.families, parts::closer)) { id ->
            parts.confirmations.find(id)?.let { ConfirmedFamily(it.id, it.pins.authorizationRevision, it.pins.principalId) }
        }

    /** Verifies a Business resource bearer (#1295, #1298). */
    val grantVerifier: GrantVerifier = BusinessGrantVerification(parts, BusinessGrantJudge(parts))

    /** The browser caller of protected Business routes; #1295 registers it. */
    val browserCallers: BusinessBrowserCallerPort = BusinessBrowserCallers(parts, reader, browser)

    val proofIssuer: SignInProofIssuer = proofs

    val proofVerifier: SignInProofVerifier = proofs
}

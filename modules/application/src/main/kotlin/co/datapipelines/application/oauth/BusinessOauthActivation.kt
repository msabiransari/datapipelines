package co.datapipelines.application.oauth

import co.datapipelines.application.transition.ConditionalTransitions
import co.datapipelines.authorization.BusinessDelegationConsents
import co.datapipelines.authorization.ClientSideAccess
import co.datapipelines.authorization.EligibilityHook
import co.datapipelines.authorization.LinkIntentReader
import co.datapipelines.authorization.ManagedOnboardingRegistration
import co.datapipelines.authorization.OwnerEpochReader
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.SideClearance
import co.datapipelines.authorization.SideClearanceSource
import co.datapipelines.authorization.TenantAccessState

/** What a person's Business sign-in additionally waits for. Each default refuses. */
class BusinessHumanPolicies(
    /** B01's evaluator, bound by #1300. */
    val eligibility: EligibilityHook = EligibilityHook.ABSENT,
    /** The onboarding apps of #1254. */
    val onboarding: ManagedOnboardingRegistration = ManagedOnboardingRegistration.NONE,
    /** The link intents of #1254. */
    val linkIntents: LinkIntentReader = LinkIntentReader.NONE,
)

/** What a delegation to a backend additionally waits for, both delivered by #1296. Each default refuses. */
class BusinessDelegationPolicies(
    /** The live epoch of a backend's owner, which moves when the owner loses their active status. */
    val ownerEpochs: OwnerEpochReader = OwnerEpochReader.ABSENT,
    /** The confirmations people gave. */
    val consents: BusinessDelegationConsents = BusinessDelegationConsents.ABSENT,
)

/**
 * What Business issuance needs beyond its own tables: Recovery's clearance of the Business side, the removed tenants of
 * #1254, the policies of people's sign-ins and the closure of what it issued (#1239 §A.4). #1327 builds one through
 * `WriteRecoveryAssembly.businessOauthActivation`. Without one the Business issuer answers `temporarily_unavailable`.
 */
@Suppress("LongParameterList") // one activation: every parameter is a separately delivered part
class BusinessOauthActivation internal constructor(
    sideAccess: ClientSideAccess,
    clearance: SideClearanceSource,
    internal val tenantAccess: TenantAccessState,
    policies: BusinessHumanPolicies,
    internal val delegation: BusinessDelegationPolicies,
    internal val closures: OauthGrantClosures,
    /** Ends a browser's earlier session with every write it admitted before a new one replaces it. */
    internal val transitions: ConditionalTransitions,
) {
    internal val eligibility = EligibilityChecks(policies.eligibility)
    internal val onboarding = policies.onboarding
    internal val linkIntents = policies.linkIntents
    private val gate = OauthSideGate(RegistrySide.BUSINESS, sideAccess, clearance)

    /** The clearance this operation runs under; asked again by every operation and never kept. */
    internal fun requireOpen(): SideClearance = gate.requireOpen()
}

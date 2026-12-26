package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.authorization.ClientSideAccess
import co.datapipelines.authorization.OwnerEpochReader
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.SideClearance
import co.datapipelines.authorization.SideClearanceSource
import co.datapipelines.authorization.SystemClientAccess
import co.datapipelines.authorization.SystemDelegationConsents
import co.datapipelines.authorization.SystemMintDecision

/**
 * What System issuance needs beyond its own tables: the client projection, Recovery's clearance, the owner generations and
 * the closure of what it issued (#1239 §A.4). #1327 builds one through `WriteRecoveryAssembly.systemOauthActivation` once
 * every part is delivered. Without one the issuer answers `temporarily_unavailable` before it writes anything.
 */
class SystemOauthActivation internal constructor(
    internal val access: SystemClientAccess,
    sideAccess: ClientSideAccess,
    clearance: SideClearanceSource,
    internal val ownerEpochs: OwnerEpochReader,
    internal val closures: OauthGrantClosures,
    /** Members' confirmations (#1333). Until they are installed nothing is delegated and every other grant works. */
    internal val consents: SystemDelegationConsents = SystemDelegationConsents.Refusing,
) {
    private val gate = OauthSideGate(RegistrySide.SYSTEM, sideAccess, clearance)

    /** The clearance this operation runs under; asked again by every operation and never kept. */
    internal fun requireOpen(): SideClearance = gate.requireOpen()
}

/** An allowed mint, or the refusal that [denied] names; an unavailable projection stays an outage. */
internal fun SystemMintDecision.orStop(denied: OauthError) =
    when (this) {
        is SystemMintDecision.Allowed -> authority
        is SystemMintDecision.Denied -> refuse(denied, reason)
        is SystemMintDecision.Stale -> refuse(denied, reason)
        is SystemMintDecision.Unavailable -> unavailable(reason)
    }

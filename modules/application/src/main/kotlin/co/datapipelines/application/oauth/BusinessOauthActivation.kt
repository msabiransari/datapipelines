package co.datapipelines.application.oauth

import co.datapipelines.authorization.ClientSideAccess
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.SideClearance
import co.datapipelines.authorization.SideClearanceSource
import co.datapipelines.authorization.TenantAccessState

/**
 * What Business issuance needs beyond its own tables: Recovery's clearance of the Business side, the removed tenants of
 * #1254 and the closure of what it issued (#1239 §A.4). #1327 builds one through
 * `WriteRecoveryAssembly.businessOauthActivation`. Without one the Business issuer answers `temporarily_unavailable`.
 */
class BusinessOauthActivation internal constructor(
    sideAccess: ClientSideAccess,
    clearance: SideClearanceSource,
    internal val tenantAccess: TenantAccessState,
    internal val closures: OauthGrantClosures,
) {
    private val gate = OauthSideGate(RegistrySide.BUSINESS, sideAccess, clearance)

    /** The clearance this operation runs under; asked again by every operation and never kept. */
    internal fun requireOpen(): SideClearance = gate.requireOpen()
}

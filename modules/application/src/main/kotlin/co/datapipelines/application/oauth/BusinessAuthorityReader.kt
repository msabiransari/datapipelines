package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.BusinessCredentialRepository
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessGrantResolution
import co.datapipelines.authorization.BusinessGrantResolveRequest
import co.datapipelines.authorization.BusinessGrantStore
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessSelection
import co.datapipelines.authorization.ClientRegistry
import co.datapipelines.authorization.ClientResolution
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.ResolvedClientAdmission
import co.datapipelines.authorization.TenantAccessState
import co.datapipelines.authorization.TenantAccessVerdict
import co.datapipelines.authorization.VerifiedEntryRequest
import co.datapipelines.authorization.WriteFenceTargets
import java.time.Instant
import java.util.UUID

/** Whose authority through which client is read; a person's always names the exact [entry] of their sign-in. */
internal class BusinessHolder(
    val principalId: UUID,
    val clientId: UUID,
    val audience: String,
    val entry: VerifiedEntryRequest? = null,
)

/** One assignment that the grant store, the client registry and the tenant removals all admit now. */
internal class BusinessAuthority(
    val grant: BusinessGrantResolution.Resolved,
    val admission: ResolvedClientAdmission,
    val roleCode: String,
) {
    val scope: BusinessScope get() = grant.assignment.scope

    val selection: BusinessSelection
        get() =
            BusinessSelection(
                principalId = grant.principal.id,
                assignmentId = grant.assignment.id,
                assignmentRevision = grant.grantRevision,
                roleId = grant.roleId,
                roleCode = roleCode,
                roleVersion = grant.roleVersion,
                scope = scope,
            )

    val pins: BusinessAuthorityPins
        get() =
            BusinessAuthorityPins(
                admissionId = admission.admissionId,
                admissionRevision = pinned(admission.revisions.admissionRevision),
                admissionScopeId = admission.admissionScopeId,
                admissionScopeRevision = pinned(admission.revisions.admissionScopeRevision),
                clientRevision = pinned(admission.revisions.clientRevision),
                assignmentId = grant.assignment.id,
                assignmentRevision = grant.grantRevision,
                roleId = grant.roleId,
                roleVersion = grant.roleVersion,
                roleGeneration = grant.generations.perRoleGeneration,
                evictionGeneration = grant.generations.evictionGeneration,
                membershipId = grant.membership?.id,
                membershipRevision = grant.membership?.revision,
            )

    /** When the assignment or its membership ends by itself, whichever is first. */
    val validUntil: Instant?
        get() =
            listOfNotNull(
                grant.assignment.validity.validUntil,
                grant.membership?.validity?.validUntil,
            ).minOrNull()

    /** The fences of this authority. Of a service's keys only [kid] counts: retiring a sibling key ends nothing here. */
    fun fenceTargets(kid: String?): Set<FenceTarget> {
        val siblings =
            admission.serviceKeys
                .filter { it.kid != kid }
                .map { WriteFenceTargets.serviceKey(NAMESPACE, admission.clientId, it.kid) }
        return admission.fenceTargets - siblings.toSet() + WriteFenceTargets.grant(NAMESPACE, grant.assignment.id.toString())
    }

    private fun pinned(revision: Long?): Long = requireNotNull(revision) { "a resolved admission has its revisions" }

    private companion object {
        val NAMESPACE = OauthSide.BUSINESS.namespace
    }
}

internal sealed interface BusinessAuthorityAnswer {
    class Live(
        val authority: BusinessAuthority,
    ) : BusinessAuthorityAnswer

    /** This assignment gives nothing here now; another one still may. */
    class None(
        val reason: String,
    ) : BusinessAuthorityAnswer

    /** Nobody can say. Never read as an absence. */
    class Unknown(
        val reason: String,
    ) : BusinessAuthorityAnswer
}

/**
 * Reads Business authority on primary, always whole and never from a cache (#1239 §A.2/§A.3). The caller's transaction holds
 * the installation row in share mode while it relies on the answer: every Business command holds it for update, so a
 * change commits either before the read or after the effect.
 */
internal class BusinessAuthorityReader(
    private val grants: BusinessGrantStore,
    private val clients: ClientRegistry,
    private val credentials: BusinessCredentialRepository,
) {
    fun read(
        holder: BusinessHolder,
        assignmentId: UUID,
        tenants: TenantAccessState,
    ): BusinessAuthorityAnswer {
        val request = BusinessGrantResolveRequest(holder.principalId, holder.clientId, holder.audience, assignmentId)
        return when (val grant = grants.resolve(request)) {
            is BusinessGrantResolution.Rejected -> grant.error.answer(grant.reason)
            is BusinessGrantResolution.Resolved -> tenantRefusal(holder, grant, tenants) ?: admitted(holder, grant)
        }
    }

    /** Every current assignment of [holder] in stored order, or [only] one; refuses to judge an unreasonable number of them. */
    fun readAll(
        holder: BusinessHolder,
        tenants: TenantAccessState,
        only: UUID? = null,
        accepts: (BusinessScope) -> Boolean,
    ): List<BusinessAuthorityAnswer> {
        val rows = credentials.currentAssignments(holder.principalId, MAX_CANDIDATES + 1)
        if (rows.size > MAX_CANDIDATES) return listOf(BusinessAuthorityAnswer.Unknown("too_many_candidates"))
        return rows
            .filter { only == null || it.assignmentId == only }
            .filter { accepts(it.tenantId?.let(BusinessScope::tenant) ?: BusinessScope.BUSINESS) }
            .map { read(holder, it.assignmentId, tenants) }
    }

    private fun tenantRefusal(
        holder: BusinessHolder,
        grant: BusinessGrantResolution.Resolved,
        tenants: TenantAccessState,
    ): BusinessAuthorityAnswer? {
        val tenant = grant.assignment.scope.tenantId ?: return null
        return when (val verdict = tenants.check(holder.principalId, tenant)) {
            is TenantAccessVerdict.Allowed -> null
            is TenantAccessVerdict.Denied -> BusinessAuthorityAnswer.None(verdict.reason)
            is TenantAccessVerdict.Unavailable -> BusinessAuthorityAnswer.Unknown(verdict.reason)
        }
    }

    private fun admitted(
        holder: BusinessHolder,
        grant: BusinessGrantResolution.Resolved,
    ): BusinessAuthorityAnswer {
        val scope = grant.assignment.scope
        val resolution =
            if (holder.entry == null) {
                clients.resolve(holder.clientId, holder.audience, holder.principalId, scope)
            } else {
                clients.resolve(holder.clientId, holder.audience, holder.principalId, scope, holder.entry)
            }
        return when (resolution) {
            is ClientResolution.Denied -> {
                resolution.error.answer(resolution.reason)
            }

            is ClientResolution.Unavailable -> {
                BusinessAuthorityAnswer.Unknown(resolution.reason)
            }

            is ClientResolution.Resolved -> {
                val code = credentials.roleCode(grant.roleId)
                if (code == null) {
                    BusinessAuthorityAnswer.Unknown("role_code_missing")
                } else {
                    BusinessAuthorityAnswer.Live(BusinessAuthority(grant, resolution.admission, code))
                }
            }
        }
    }

    private fun BusinessError.answer(reason: String): BusinessAuthorityAnswer =
        if (this == BusinessError.IMPAIRED) BusinessAuthorityAnswer.Unknown(reason) else BusinessAuthorityAnswer.None(reason)

    companion object {
        const val MAX_CANDIDATES = 256
    }
}

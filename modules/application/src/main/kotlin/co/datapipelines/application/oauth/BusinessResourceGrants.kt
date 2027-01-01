package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.BusinessGrantType
import co.datapipelines.authorization.BusinessSelection
import co.datapipelines.authorization.IssuedResourceGrant
import co.datapipelines.authorization.ResourceGrantIssuer
import co.datapipelines.authorization.ResourceGrantOutcome
import co.datapipelines.authorization.VerifiedBusinessSession
import java.util.UUID

/** Issues a resource grant from a session its caller verified (#1239 §A.2, step 4). */
internal class BusinessResourceGrants(
    private val parts: BusinessOauthParts,
    private val authority: VerifiedSessionAuthority,
    private val mint: BusinessMint,
) : ResourceGrantIssuer {
    override fun issue(session: VerifiedBusinessSession): ResourceGrantOutcome {
        val selected = session.selection ?: return ResourceGrantOutcome.Restricted(session.state)
        val step =
            authority.prepare(session, selected).then { prepared ->
                parts.gated { operation -> issue(operation, session, selected, prepared) }
            }
        return when (step) {
            is Step.Done -> {
                ResourceGrantOutcome.Active(step.value)
            }

            is Step.Unavailable -> {
                ResourceGrantOutcome.Impaired(step.reason)
            }

            is Step.Refused -> {
                SystemOauthParts.noteRefusal("business_resource_grant", step.error, step.reason)
                if (step.reason == VerifiedSessionAuthority.MOVED) {
                    ResourceGrantOutcome.Conflict(step.reason)
                } else {
                    ResourceGrantOutcome.Denied(step.reason)
                }
            }
        }
    }

    private fun issue(
        operation: BusinessOperation,
        session: VerifiedBusinessSession,
        selection: BusinessSelection,
        prepared: PreparedAuthority,
    ): IssuedResourceGrant {
        parts.requireSigner(prepared.firstKey)
        val live = authority.require(operation, session, selection, prepared.choice)
        val row = live.session.stored.row
        val source = SessionGrantSource(BusinessGrantType.SESSION, row, live.session.familyId, null, UUID.randomUUID().toString())
        val credential = source.credential(operation, live.person, live.selected, parts.grants.primaryNow())
        val minted = mint.write(credential)
        return IssuedResourceGrant(minted.grantId, minted.value, live.selected.authority.scope, minted.expiresAt, minted.seconds)
    }
}

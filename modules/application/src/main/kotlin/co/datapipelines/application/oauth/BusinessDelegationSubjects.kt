package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.BusinessConsentFamily
import co.datapipelines.auth.oauth.BusinessGrantDelegationPin
import co.datapipelines.auth.oauth.BusinessGrantSignInPin
import co.datapipelines.auth.oauth.BusinessGrantType
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.authorization.BusinessDelegationSubjectIssuer
import co.datapipelines.authorization.BusinessSelection
import co.datapipelines.authorization.DelegationPickup
import co.datapipelines.authorization.DelegationPreparation
import co.datapipelines.authorization.DelegationSubjectOutcome
import co.datapipelines.authorization.IssuedDelegationSubject
import co.datapipelines.authorization.LockedDelegationConsent
import co.datapipelines.authorization.PreparedDelegation
import co.datapipelines.authorization.VerifiedBusinessSession

/**
 * Issues the subject token of a confirmation (#1239 §A.2 for #1296). It holds nothing of its own open: the token, the new
 * generation of the family and the audit record are part of the caller's transaction, beside the request it recorded.
 */
internal class BusinessDelegationSubjects(
    private val parts: BusinessOauthParts,
    private val authority: VerifiedSessionAuthority,
    private val standing: BusinessDelegationStanding,
    private val mint: BusinessMint,
) : BusinessDelegationSubjectIssuer {
    private class Prepared(
        val session: VerifiedBusinessSession,
        val selection: BusinessSelection,
        val authority: PreparedAuthority,
    ) : PreparedDelegation

    override fun prepare(session: VerifiedBusinessSession): DelegationPreparation {
        val selection = session.selection ?: return DelegationPreparation.Denied("session_without_authority")
        return when (val step = authority.prepare(session, selection)) {
            is Step.Done -> {
                DelegationPreparation.Ready(Prepared(session, selection, step.value))
            }

            is Step.Unavailable -> {
                DelegationPreparation.Unavailable(step.reason)
            }

            is Step.Refused -> {
                SystemOauthParts.noteRefusal("business_delegation", step.error, step.reason)
                if (step.reason in CONFLICTS) DelegationPreparation.Conflict(step.reason) else DelegationPreparation.Denied(step.reason)
            }
        }
    }

    override fun issueOrReplace(pickup: DelegationPickup): DelegationSubjectOutcome =
        when (val step = parts.transactions.join { parts.open { operation -> issue(operation, pickup) } }) {
            is Step.Done -> {
                DelegationSubjectOutcome.Issued(step.value)
            }

            is Step.Unavailable -> {
                DelegationSubjectOutcome.Unavailable(step.reason)
            }

            is Step.Refused -> {
                SystemOauthParts.noteRefusal("business_delegation", step.error, step.reason)
                if (step.reason in CONFLICTS) {
                    DelegationSubjectOutcome.Conflict(step.reason)
                } else {
                    DelegationSubjectOutcome.Denied(step.reason)
                }
            }
        }

    private fun issue(
        operation: BusinessOperation,
        pickup: DelegationPickup,
    ): IssuedDelegationSubject {
        val prepared =
            (pickup.prepared as? Prepared)?.takeIf { it.session === pickup.session } ?: refuse(DENIED, "prepared_for_another_session")
        val consent = pickup.consent
        requireSameSession(consent, prepared)
        parts.requireSigner(prepared.authority.firstKey)
        val backend = standing.requireBackend(operation, consent, DENIED)
        val live = authority.require(operation, pickup.session, prepared.selection, prepared.authority.choice)
        backend.requireScope(live.selected.authority.scope, DENIED)
        standing.requireUnmoved(operation, consent, DENIED)
        val family = standing.requireFamily(consent, DENIED)
        if (consent.generation != family.generation + 1) refuse(DENIED, GENERATION_MOVED)
        val credential = credential(operation, pickup, live, backend, family)
        val minted = mint.write(credential)
        if (!parts.confirmations.advance(family.id, family.generation, minted.grantId)) refuse(DENIED, GENERATION_MOVED)
        return IssuedDelegationSubject(minted.value, minted.grantId, family.id, consent.generation, minted.expiresAt)
    }

    /** The confirmation was given in this very session, in the context and with the assignment it still has. */
    private fun requireSameSession(
        consent: LockedDelegationConsent,
        prepared: Prepared,
    ) {
        val session = prepared.session
        val samePerson = session.subjectPrincipalId == consent.principalId && session.clientId == consent.clientId
        val sameContext =
            session.sid == consent.sid && session.sessionRevision == consent.sessionRevision &&
                session.contextRevision == consent.contextRevision
        val selection = prepared.selection
        val sameAssignment =
            selection.assignmentId == consent.assignmentId && selection.assignmentRevision == consent.assignmentRevision
        if (!samePerson || !sameContext || !sameAssignment) refuse(DENIED, "confirmed_in_another_session")
    }

    private fun credential(
        operation: BusinessOperation,
        pickup: DelegationPickup,
        live: SessionAuthority,
        backend: LiveBackend,
        family: BusinessConsentFamily,
    ): BusinessCredential {
        val consent = pickup.consent
        val issuedAt = SystemMint.tokenStart(parts.grants.primaryNow())
        val row = live.session.stored.row
        val authority = live.selected.authority
        val signedIn = live.person.entry.pins
        val sessionEnd = earliestEnd(row.expiresAt, live.selected.until, authority.validUntil)
        return BusinessCredential(
            type = BusinessGrantType.DELEGATION_SUBJECT,
            familyId = family.id,
            authority = authority,
            audience = parts.endpoints.token,
            pins =
                BusinessFlowPins(
                    entry = signedIn,
                    linkRevision = live.person.link.revision,
                    authority = authority.pins,
                    eligibleUntil = live.selected.until,
                    delegation = consent,
                ),
            epochs = operation.epochs,
            issuedAt = issuedAt,
            expiresAt = BusinessMint.tokenEnd(issuedAt, DENIED, sessionEnd, consent.expiresAt, family.expiresAt, backend.end),
            correlationId = pickup.requestId.toString(),
            requestDigest = pickup.requestDigest.hex(),
            signIn =
                BusinessGrantSignInPin(
                    sid = row.sid,
                    sessionRevision = row.sessionRevision,
                    contextRevision = row.contextRevision,
                    entryId = signedIn.entryId,
                    providerBindingId = bindingId(signedIn),
                    identityLinkId = live.person.link.id,
                ),
            delegation =
                BusinessGrantDelegationPin(
                    delegationClientId = backend.client.id,
                    ownerEpoch = backend.client.ownerEpoch,
                    operationGrantId = consent.operationGrantId,
                    generation = consent.generation,
                    parentGrantId = null,
                ),
        )
    }

    private companion object {
        val DENIED = OauthError.ACCESS_DENIED
        const val GENERATION_MOVED = "generation_moved"
        val CONFLICTS = setOf(VerifiedSessionAuthority.MOVED, GENERATION_MOVED)
    }
}

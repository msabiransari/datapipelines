package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.BusinessCode
import co.datapipelines.auth.oauth.BusinessCodeHolder
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.OpaqueSecrets
import co.datapipelines.auth.oauth.StoredOpeningGrant
import co.datapipelines.authorization.BusinessSessionState
import co.datapipelines.authorization.SessionIssuer
import co.datapipelines.authorization.SessionOpenOutcome
import co.datapipelines.authorization.SessionOpenRequest

/**
 * Opens a browser session from one opening credential (#1239 §A.2, step 3). Everything the sign-in was verified under is
 * read again. An earlier session of this client in the same browser ends first, with every write it admitted; while that
 * is not settled nothing is opened. A decided answer spends the credential, and only an outage leaves it for a retry.
 */
internal class BusinessSessionOpening(
    private val parts: BusinessOauthParts,
    private val people: BusinessPeople,
    private val selections: BusinessSelections,
    private val previous: PreviousSessions,
    private val reader: BusinessSessionReader,
    private val writer: OAuthBrowserSessionWriter,
) : SessionIssuer {
    /** An opening grant that this origin may use, with the code it came from. */
    internal class Opening(
        val grant: StoredOpeningGrant,
        val code: BusinessCode,
    )

    override fun open(request: SessionOpenRequest): SessionOpenOutcome {
        val opening =
            when (val found = parts.gated { find(request) }) {
                is Step.Done -> found.value
                is Step.Refused -> return denied(found)
                is Step.Unavailable -> return SessionOpenOutcome.Impaired(found.reason)
            }
        return when (val step = opened(opening, request)) {
            is Step.Done -> {
                step.value
            }

            is Step.Unavailable -> {
                SessionOpenOutcome.Impaired(step.reason)
            }

            is Step.Refused -> {
                val spent = parts.transactions.run { parts.signIn.openings.consume(opening.grant.row.id, null) }
                if (spent is Step.Unavailable) SessionOpenOutcome.Impaired(spent.reason) else denied(step)
            }
        }
    }

    private fun denied(step: Step.Refused): SessionOpenOutcome {
        SystemOauthParts.noteRefusal("business_open", step.error, step.reason)
        return SessionOpenOutcome.Denied(step.reason)
    }

    private fun find(request: SessionOpenRequest): Opening {
        if (!OPENING_FORM.matches(request.openingGrant)) refuse(DENIED, "opening_malformed")
        val grant =
            parts.signIn.openings.findByDigest(OpaqueSecrets.openingDigest(request.openingGrant)) ?: refuse(DENIED, "opening_unknown")
        if (!grant.usable) refuse(DENIED, "opening_not_usable")
        if (grant.row.origin != request.origin) refuse(DENIED, "origin_mismatch")
        parts.requireRegistered(grant.row, request.origin)
        val code = requireNotNull(parts.signIn.codes.find(grant.row.codeId)) { "an opening grant has its code" }
        return Opening(grant, code)
    }

    private fun opened(
        opening: Opening,
        request: SessionOpenRequest,
    ): Step<SessionOpenOutcome> =
        chosen(opening).then { choice ->
            previous.settle(opening, request).then { blocked ->
                if (blocked.conflict !=
                    null
                ) {
                    Step.Done(blocked.conflict)
                } else {
                    write(opening, request, choice)
                }
            }
        }

    private class Chosen(
        val choice: BusinessChoice?,
    )

    private fun chosen(opening: Opening): Step<Chosen> =
        if (opening.code.holder is BusinessCodeHolder.Unbound) {
            Step.Done(Chosen(null))
        } else {
            selections.choose { operation -> people.requireHolder(parts, operation, opening.code, DENIED) }.then { Step.Done(Chosen(it)) }
        }

    private fun write(
        opening: Opening,
        request: SessionOpenRequest,
        chosen: Chosen,
    ): Step<SessionOpenOutcome> =
        parts.gated { operation ->
            parts.holdInstallation()
            parts.requireRegistered(opening.grant.row, request.origin)
            if (operation.epochs.restore != opening.grant.row.restoreEpoch) refuse(DENIED, "restore_epoch_advanced")
            val written = writer.open(operation, opening.grant.row, holder(operation, opening, chosen))
            val session = reader.describe(reader.requireLive(operation, parts.signIn.sessions.find(written.row.sid), DENIED))
            if (session.state == BusinessSessionState.ACTIVE) {
                SessionOpenOutcome.Active(session, written.credentials)
            } else {
                SessionOpenOutcome.Restricted(session, written.credentials)
            }
        }

    private fun holder(
        operation: BusinessOperation,
        opening: Opening,
        chosen: Chosen,
    ): SessionHolder {
        val unbound = opening.code.holder as? BusinessCodeHolder.Unbound
        if (unbound != null) return people.requireUnbound(operation, opening.code, unbound.evidenceProofId, DENIED)
        val person = people.requireHolder(parts, operation, opening.code, DENIED)
        val choice = requireNotNull(chosen.choice) { "a person was asked about" }
        val confirmed = selections.confirm(operation, person, choice, DENIED)
        val onboarding = operation.active.onboarding.isRegistered(person.entry.pins.clientId, person.entry.audience)
        if (confirmed.eligible.isEmpty() && !onboarding) refuse(DENIED, confirmed.absent ?: "no_assignment")
        return SessionHolder.Person(person, confirmed)
    }

    companion object {
        val DENIED = OauthError.ACCESS_DENIED
        private val OPENING_FORM = Regex("${BusinessCodeExchange.OPENING_PREFIX}[A-Za-z0-9_-]{43}")
    }
}

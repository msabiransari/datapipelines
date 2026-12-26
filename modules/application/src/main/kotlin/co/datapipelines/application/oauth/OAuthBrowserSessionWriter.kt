package co.datapipelines.application.oauth

import co.datapipelines.application.business.AuditOutcome
import co.datapipelines.auth.oauth.BusinessCode
import co.datapipelines.auth.oauth.BusinessCodeHolder
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.OpaqueSecrets
import co.datapipelines.auth.oauth.OpeningGrantRow
import co.datapipelines.auth.oauth.ProtocolSessionRow
import co.datapipelines.auth.oauth.SealedPageProof
import co.datapipelines.auth.oauth.SessionBearerRow
import co.datapipelines.auth.oauth.SessionLimits
import co.datapipelines.authorization.BusinessSessionState
import co.datapipelines.authorization.EntryPins
import co.datapipelines.authorization.IssuedSessionCredentials
import java.security.SecureRandom
import java.time.Instant
import java.util.HexFormat
import java.util.UUID

/** Who a new session is for: a person with their confirmed choices, or a verified identity nobody linked yet. */
internal sealed interface SessionHolder {
    class Person(
        val person: BusinessPerson,
        val choices: ConfirmedChoices,
    ) : SessionHolder

    class Unbound(
        val entry: EntryPins,
        val evidenceProofId: UUID,
        val evidenceEnd: Instant,
    ) : SessionHolder
}

/** A stored session with the credentials its browser gets once. */
internal class WrittenSession(
    val row: ProtocolSessionRow,
    val credentials: IssuedSessionCredentials,
)

/**
 * The only writer of sessions that a verified sign-in opens (#1239 §A.2, step 3). The administrative session command keeps
 * its own rules and never reaches this. It runs inside the caller's transaction, which has verified the sign-in, the client
 * and the choices and now also spends the opening grant: all of it is stored, or none of it.
 */
internal class OAuthBrowserSessionWriter(
    private val parts: BusinessOauthParts,
) {
    fun insertNative(
        operation: BusinessOperation,
        person: BusinessPerson,
        selected: EligibleAuthority,
    ): ProtocolSessionRow {
        val row = personRow(operation, person, ConfirmedChoices(listOf(selected), null), origin = null)
        parts.signIn.sessions.insert(row, null)
        audit(row)
        return row
    }

    fun open(
        operation: BusinessOperation,
        opening: OpeningGrantRow,
        holder: SessionHolder,
    ): WrittenSession {
        val row =
            when (holder) {
                is SessionHolder.Person -> personRow(operation, holder.person, holder.choices, opening.origin)
                is SessionHolder.Unbound -> unboundRow(operation, opening, holder)
            }
        val locator = OpaqueSecrets.generate()
        parts.signIn.sessions.insert(row, OpaqueSecrets.sessionLocatorDigest(locator))
        if (!parts.signIn.openings.consume(opening.id, row.sid)) refuse(OauthError.ACCESS_DENIED, "opening_spent")
        if (!parts.grants.bindSession(opening.familyId, row.sid, row.subjectPrincipalId, row.expiresAt)) {
            refuse(OauthError.ACCESS_DENIED, "opening_family_ended")
        }
        val credentials = credentials(row, locator)
        audit(row)
        return WrittenSession(row, credentials)
    }

    /** One choice selects itself, several wait for the person, none leaves the session without any authority. */
    private fun personRow(
        operation: BusinessOperation,
        person: BusinessPerson,
        choices: ConfirmedChoices,
        origin: String?,
    ): ProtocolSessionRow {
        val selected = choices.eligible.singleOrNull()
        val now = parts.grants.primaryNow()
        val state =
            when {
                selected != null -> BusinessSessionState.ACTIVE
                choices.eligible.isEmpty() -> BusinessSessionState.NO_ACCESS
                else -> BusinessSessionState.CHOOSING
            }
        val pins =
            BusinessFlowPins(
                entry = person.entry.pins,
                linkRevision = person.link.revision,
                authority = selected?.authority?.pins,
                eligibleUntil = selected?.until,
                authorizationEpoch = operation.epochs.authorization,
            )
        return ProtocolSessionRow(
            sid = UUID.randomUUID(),
            clientId = person.entry.pins.clientId,
            state = state.wire,
            subjectPrincipalId = person.principalId,
            actorPrincipalId = null,
            selectedAssignmentId = selected?.authority?.pins?.assignmentId,
            origin = origin,
            entryId = person.entry.pins.entryId,
            identityLinkId = person.link.id,
            evidenceProofId = null,
            pinsJson = BusinessFlowPinsCodec.encode(pins),
            sessionRevision = 1,
            contextRevision = 1,
            restoreEpoch = operation.epochs.restore,
            createdAt = now,
            expiresAt = earliestEnd(now.plus(SessionLimits.ABSOLUTE), selected?.until, selected?.authority?.validUntil),
        )
    }

    /** It ends with the sealed evidence behind it, so onboarding is never offered on evidence that is already gone. */
    private fun unboundRow(
        operation: BusinessOperation,
        opening: OpeningGrantRow,
        holder: SessionHolder.Unbound,
    ) = ProtocolSessionRow(
        sid = UUID.randomUUID(),
        clientId = opening.clientId,
        state = BusinessSessionState.UNBOUND.wire,
        subjectPrincipalId = null,
        actorPrincipalId = null,
        selectedAssignmentId = null,
        origin = opening.origin,
        entryId = holder.entry.entryId,
        identityLinkId = null,
        evidenceProofId = holder.evidenceProofId,
        pinsJson = BusinessFlowPinsCodec.encode(BusinessFlowPins(holder.entry, authorizationEpoch = operation.epochs.authorization)),
        sessionRevision = 1,
        contextRevision = 1,
        restoreEpoch = operation.epochs.restore,
        createdAt = parts.grants.primaryNow(),
        expiresAt = holder.evidenceEnd,
    )

    private fun credentials(
        row: ProtocolSessionRow,
        locator: String,
    ): IssuedSessionCredentials {
        val bearer = BEARER_PREFIX + OpaqueSecrets.generate()
        val bearerEnd = earliestEnd(row.createdAt.plus(SessionLimits.BEARER), row.expiresAt)
        parts.signIn.sessions.addBearer(
            SessionBearerRow(row.sid, row.clientId, row.sessionRevision, row.contextRevision, row.restoreEpoch),
            OpaqueSecrets.sessionBearerDigest(bearer),
            row.createdAt,
            bearerEnd,
        )
        val proof = HexFormat.of().formatHex(ByteArray(PROOF_BYTES).also(random::nextBytes))
        val proofId = UUID.randomUUID()
        parts.signIn.sessions.replacePageProof(
            row,
            SealedPageProof(proofId, row.contextRevision, parts.signIn.sealer.seal(proof, proofContext(proofId))),
            OpaqueSecrets.pageProofDigest(proof),
            parts.signIn.sealer.currentKeyVersion(),
            row.createdAt,
        )
        return IssuedSessionCredentials(locator, bearer, bearerEnd, proof)
    }

    private fun audit(row: ProtocolSessionRow) {
        parts.installation.appendAuditEvent(
            correlationId = row.sid,
            action = SESSION_OPENED,
            scope = "business",
            outcome = AuditOutcome.ALLOWED.name,
            reasonCode = row.state.lowercase(),
            callerId = row.subjectPrincipalId?.toString(),
            subjectPrincipalId = row.subjectPrincipalId,
            detailsJson = """{"client_id":"${row.clientId}","sid":"${row.sid}","entry_id":"${row.entryId}"}""",
        )
    }

    companion object {
        const val SESSION_OPENED = "business.session.opened"
        const val BEARER_PREFIX = "dpa_session_"
        private const val PROOF_BYTES = 32
        private val random = SecureRandom()

        fun proofContext(proofId: UUID): String = "business-page-proof:$proofId"
    }
}

/** The verified identity of an unbound code, while its evidence, its entry and the registered onboarding all stand. */
internal fun BusinessPeople.requireUnbound(
    operation: BusinessOperation,
    code: BusinessCode,
    evidenceProofId: UUID,
    denied: OauthError,
): SessionHolder.Unbound {
    operation.epochs.requireSame(code.epochs.authorization, code.epochs.restore, denied)
    require(code.holder is BusinessCodeHolder.Unbound) { "a linked code has a person" }
    val entry = requireNotNull(BusinessFlowPinsCodec.decode(code.pinsJson).entry) { "a code pins its entry" }
    return requireEvidence(operation, entry, evidenceProofId, denied)
}

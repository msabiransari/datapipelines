package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.StoredProtocolSession
import co.datapipelines.authorization.BusinessSessionState
import co.datapipelines.authorization.ResolvedEntry
import co.datapipelines.authorization.VerifiedBusinessSession
import java.util.UUID

/** A session whose whole lineage held in the reading transaction. */
internal class LiveSession(
    val stored: StoredProtocolSession,
    val familyId: UUID,
    val entry: ResolvedEntry,
    /** Null exactly for an unbound session. */
    val person: BusinessPerson?,
    /** Present exactly while an assignment is selected. */
    val authority: BusinessAuthority?,
) {
    val state: BusinessSessionState get() = BusinessSessionState.fromWire(stored.row.state)
}

/**
 * Reads a session again under everything it was opened with (#1239 §A.2, step 4): its times, the epochs, the family its
 * code opened, the entry, the exact identity link, and the selected assignment at its pinned revisions.
 */
internal class BusinessSessionReader(
    private val parts: BusinessOauthParts,
    private val people: BusinessPeople,
) {
    fun requireLive(
        operation: BusinessOperation,
        stored: StoredProtocolSession?,
        denied: OauthError,
    ): LiveSession {
        if (stored == null || !stored.live) refuse(denied, "session_not_live")
        val row = stored.row
        val pins = BusinessFlowPinsCodec.decode(row.pinsJson)
        operation.epochs.requireSame(requireNotNull(pins.authorizationEpoch) { "a session pins its epoch" }, row.restoreEpoch, denied)
        val familyId = parts.signIn.sessions.openFamily(row.sid) ?: refuse(denied, "session_family_ended")
        val subject = row.subjectPrincipalId
        val link = row.identityLinkId
        if (subject == null || link == null) return unbound(operation, stored, familyId, pins, denied)
        val person = people.require(pins, subject, link, denied)
        return LiveSession(stored, familyId, person.entry, person, authority(operation, stored, person, pins, denied))
    }

    private fun unbound(
        operation: BusinessOperation,
        stored: StoredProtocolSession,
        familyId: UUID,
        pins: BusinessFlowPins,
        denied: OauthError,
    ): LiveSession {
        val evidence = requireNotNull(stored.row.evidenceProofId) { "an unbound session has its evidence" }
        people.requireEvidence(operation, requireNotNull(pins.entry) { "a session pins its entry" }, evidence, denied)
        return LiveSession(stored, familyId, people.requireEntry(pins.entry, denied), null, null)
    }

    private fun authority(
        operation: BusinessOperation,
        stored: StoredProtocolSession,
        person: BusinessPerson,
        pins: BusinessFlowPins,
        denied: OauthError,
    ): BusinessAuthority? {
        val row = stored.row
        // Acting also needs the live approval of #1300; without it nobody is taken for the represented person.
        if (row.actorPrincipalId != null) refuse(denied, "acting_not_supported")
        val assignment = row.selectedAssignmentId?.takeIf { row.state == BusinessSessionState.ACTIVE.wire } ?: return null
        return when (val answer = parts.authorities.read(person.holder, assignment, operation.active.tenantAccess)) {
            is BusinessAuthorityAnswer.Unknown -> {
                unavailable(answer.reason)
            }

            is BusinessAuthorityAnswer.None -> {
                refuse(denied, answer.reason)
            }

            is BusinessAuthorityAnswer.Live -> {
                answer.authority.takeIf { it.pins == pins.authority }
                    ?: refuse(denied, "original_pins_changed")
            }
        }
    }

    fun describe(live: LiveSession): VerifiedBusinessSession {
        val row = live.stored.row
        return VerifiedBusinessSession(
            sid = row.sid,
            clientId = row.clientId,
            audience = live.entry.audience,
            origin = row.origin,
            state = live.state,
            subjectPrincipalId = row.subjectPrincipalId,
            actorPrincipalId = row.actorPrincipalId,
            lineage = live.person?.lineage,
            selection = live.authority?.selection,
            sessionRevision = row.sessionRevision,
            contextRevision = row.contextRevision,
            expiresAt = row.expiresAt,
            verifiedAt = parts.grants.primaryNow(),
        )
    }
}

package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.BusinessGrantSignInPin
import co.datapipelines.auth.oauth.BusinessGrantType
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.ProtocolSessionRow
import java.time.Instant
import java.util.UUID

/** The session a person's resource grant comes from. The grant ends with the session, the eligibility or the assignment. */
internal class SessionGrantSource(
    private val type: BusinessGrantType,
    private val session: ProtocolSessionRow,
    private val familyId: UUID,
    private val codeId: UUID?,
    private val correlationId: String,
) {
    fun credential(
        operation: BusinessOperation,
        person: BusinessPerson,
        selected: EligibleAuthority,
        now: Instant,
    ): BusinessCredential {
        val issuedAt = SystemMint.tokenStart(now)
        val authority = selected.authority
        return BusinessCredential(
            type = type,
            familyId = familyId,
            authority = authority,
            audience = person.entry.audience,
            pins =
                BusinessFlowPins(
                    entry = person.entry.pins,
                    linkRevision = person.link.revision,
                    authority = authority.pins,
                    eligibleUntil = selected.until,
                ),
            epochs = operation.epochs,
            issuedAt = issuedAt,
            expiresAt =
                BusinessMint.tokenEnd(issuedAt, OauthError.INVALID_GRANT, session.expiresAt, selected.until, authority.validUntil),
            correlationId = correlationId,
            codeId = codeId,
            signIn =
                BusinessGrantSignInPin(
                    sid = session.sid,
                    sessionRevision = session.sessionRevision,
                    contextRevision = session.contextRevision,
                    entryId = session.entryId,
                    providerBindingId = bindingId(person.entry.pins),
                    identityLinkId = person.link.id,
                ),
        )
    }
}

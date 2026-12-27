package co.datapipelines.application.oauth

import co.datapipelines.auth.business.BusinessIdentityLinkRow
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.authorization.BusinessSignInLineage
import co.datapipelines.authorization.EligibilityBinding
import co.datapipelines.authorization.EntryPins
import co.datapipelines.authorization.EntryResolution
import co.datapipelines.authorization.EntryTenantConstraint
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.ResolvedEntry
import co.datapipelines.authorization.SignInProofPurpose
import co.datapipelines.authorization.VerifiedEntryRequest
import java.util.UUID

/** The request that resolves this very entry again. */
internal fun ResolvedEntry.request() =
    VerifiedEntryRequest(
        side = RegistrySide.BUSINESS,
        clientId = pins.clientId,
        providerId = pins.providerId,
        audience = audience,
        kind = kind,
        trustedOrigin = origin,
        redirect = redirect,
        tenant = fixedTenantId?.let(EntryTenantConstraint::Fixed) ?: EntryTenantConstraint.None,
    )

/** One active human behind the exact link they signed in through, at the entry they came in by. */
internal class BusinessPerson(
    val link: BusinessIdentityLinkRow,
    val entry: ResolvedEntry,
) {
    val principalId: UUID get() = link.principalId

    val holder get() = BusinessHolder(principalId, entry.pins.clientId, entry.audience, entry.request())

    val binding get() = EligibilityBinding(entry.pins.providerId, bindingId(entry.pins), link.id)

    val lineage
        get() =
            BusinessSignInLineage(
                providerId = entry.pins.providerId,
                providerRevision = entry.pins.providerRevision,
                providerBindingId = bindingId(entry.pins),
                providerBindingRevision = requireNotNull(entry.pins.providerBindingRevision) { "a Business entry pins its binding" },
                identityLinkId = link.id,
                identityLinkRevision = link.revision,
                entryId = entry.pins.entryId,
            )
}

internal fun bindingId(pins: EntryPins): UUID = requireNotNull(pins.providerBindingId) { "a Business entry pins its binding" }

/** Reads a person's sign-in facts on primary; every flow and every later use asks the same questions (#1239 §A.2). */
internal class BusinessPeople(
    private val parts: BusinessOauthParts,
) {
    /** The entry with exactly its pinned revisions; its client, provider, binding, origin and return all still hold. */
    fun requireEntry(
        pins: EntryPins,
        denied: OauthError,
    ): ResolvedEntry =
        when (val found = parts.signIn.entries.recheck(pins)) {
            is EntryResolution.Resolved -> found.entry
            is EntryResolution.Denied -> refuse(denied, found.reason)
            is EntryResolution.Unavailable -> unavailable(found.reason)
        }

    /** The person behind [linkId] at its pinned revision, signed in through [pins]' entry. */
    fun require(
        pins: BusinessFlowPins,
        principalId: UUID,
        linkId: UUID,
        denied: OauthError,
    ): BusinessPerson {
        val entry = requireEntry(requireNotNull(pins.entry) { "a sign-in pins its entry" }, denied)
        val link = parts.identity.findIdentityLink(linkId) ?: refuse(denied, "identity_link_missing")
        if (link.principalId != principalId || link.revision != pins.linkRevision) refuse(denied, "identity_link_moved")
        requireUsable(link, entry.pins.providerId, denied)
        return BusinessPerson(link, entry)
    }

    /** Sealed evidence of an identity nobody linked, still unspent, while onboarding is registered for the client. */
    fun requireEvidence(
        operation: BusinessOperation,
        entryPins: EntryPins,
        evidenceProofId: UUID,
        denied: OauthError,
    ): SessionHolder.Unbound {
        val entry = requireEntry(entryPins, denied)
        if (!operation.active.onboarding.isRegistered(entry.pins.clientId, entry.audience)) refuse(denied, "onboarding_not_registered")
        val proof = parts.signIn.proofs.find(evidenceProofId) ?: refuse(denied, EVIDENCE_NOT_USABLE)
        parts.requireUsableEvidence(proof, SignInProofPurpose.MANAGED_ONBOARDING, denied, EVIDENCE_NOT_USABLE)
        return SessionHolder.Unbound(entry.pins, evidenceProofId, proof.row.expiresAt)
    }

    /** An active link of an active human, made at exactly [providerId]. */
    fun requireUsable(
        link: BusinessIdentityLinkRow,
        providerId: UUID,
        denied: OauthError,
    ) {
        if (link.status != ACTIVE || link.revokedAt != null) refuse(denied, "identity_link_not_active")
        if (link.providerId != providerId) refuse(denied, "identity_link_provider_mismatch")
        val principal = parts.identity.findPrincipal(link.principalId)
        if (principal == null || principal.status != ACTIVE || principal.kind != HUMAN) refuse(denied, "principal_not_active")
    }

    private companion object {
        const val ACTIVE = "ACTIVE"
        const val HUMAN = "human"
        const val EVIDENCE_NOT_USABLE = "evidence_not_usable"
    }
}

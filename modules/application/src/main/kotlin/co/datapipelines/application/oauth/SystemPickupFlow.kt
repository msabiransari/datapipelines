package co.datapipelines.application.oauth

import co.datapipelines.auth.LoginMethod
import co.datapipelines.auth.oauth.AuthorizeOutcome
import co.datapipelines.auth.oauth.AuthorizeRequest
import co.datapipelines.auth.oauth.DelegationSelectors
import co.datapipelines.auth.oauth.ManagementSession
import co.datapipelines.auth.oauth.ManagementSessionReader
import co.datapipelines.auth.oauth.NewSystemAttempt
import co.datapipelines.auth.oauth.NewSystemCode
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.OauthPurpose
import co.datapipelines.auth.oauth.OpaqueSecrets
import co.datapipelines.auth.oauth.PickupBinding
import co.datapipelines.auth.oauth.PresentedSignIn
import co.datapipelines.authorization.EntryPins
import co.datapipelines.authorization.EntryResolution
import co.datapipelines.authorization.InteractiveClient
import co.datapipelines.authorization.LockedSystemConsent
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.SideClearance
import co.datapipelines.authorization.SystemConsentDecision
import co.datapipelines.authorization.SystemConsentRequest
import co.datapipelines.authorization.SystemDelegationSelectors
import co.datapipelines.authorization.SystemSubject
import co.datapipelines.authorization.VerifiedEntryRequest
import co.datapipelines.authorization.WriteChannel
import java.util.UUID

/**
 * `GET /oauth2/authorize` with `purpose=system_delegation_pickup` (#1239 §A.2; client-administration R4 step 3): a member who
 * confirmed that a backend may do one operation for them hands their application a code for it.
 *
 * It never starts a login. The confirmation belongs to one sign-in, so a request without that live sign-in has nothing to
 * pick up. Attempt, its use and the code are one transaction, and nothing here moves the confirmation or its deadline.
 */
internal class SystemPickupFlow(
    private val parts: SystemOauthParts,
    private val interactive: SystemInteractiveClients,
    private val standing: SystemDelegationStanding,
) {
    fun authorize(
        request: AuthorizeRequest,
        asked: DelegationSelectors,
        session: ManagementSessionReader,
    ): AuthorizeOutcome {
        val read =
            parts.transactions.read {
                val client = interactive.requireReturn(request.clientId, request.resource, request.redirectUri)
                if (!client.acceptsWorkspace) refuse(OauthError.INVALID_TARGET, "not_a_serving_client")
                Verified(client, asked.typed())
            }
        val verified =
            when (read) {
                is Step.Done -> {
                    read.value
                }

                is Step.Unavailable -> {
                    return AuthorizeOutcome.Local(OauthError.TEMPORARILY_UNAVAILABLE)
                }

                is Step.Refused -> {
                    SystemOauthParts.noteRefusal(OPERATION, read.error, read.reason)
                    return AuthorizeOutcome.Local(read.error)
                }
            }
        val step =
            when (val presented = session.read()) {
                ManagementSession.Unavailable -> {
                    Step.Done(AuthorizeOutcome.Local(OauthError.TEMPORARILY_UNAVAILABLE))
                }

                ManagementSession.Absent -> {
                    Step.Refused(DENIED, "pickup_without_sign_in")
                }

                is ManagementSession.Present -> {
                    parts.gated { active, clearance -> issue(active, clearance, request, verified, presented.signIn) }
                }
            }
        return when (step) {
            is Step.Done -> {
                step.value
            }

            is Step.Unavailable -> {
                AuthorizeOutcome.Return(request.redirectUri, OauthError.TEMPORARILY_UNAVAILABLE, request.state)
            }

            is Step.Refused -> {
                SystemOauthParts.noteRefusal(OPERATION, step.error, step.reason)
                AuthorizeOutcome.Return(request.redirectUri, step.error, request.state)
            }
        }
    }

    private class Verified(
        val client: InteractiveClient,
        val selectors: SystemDelegationSelectors,
    )

    private fun issue(
        active: SystemOauthActivation,
        clearance: SideClearance,
        request: AuthorizeRequest,
        verified: Verified,
        signIn: PresentedSignIn,
    ): AuthorizeOutcome {
        parts.approvals.holdSystemRegistry()
        val login = LoginEvidence.of(signIn)
        parts.checks.requireLiveSignIn(signIn.pin, login, DENIED)
        val consent = requireConfirmation(active, verified, signIn)
        val entry = requireOriginalEntry(request, verified.client, signIn, consent)
        val live = standing.requireLive(active, consent, DelegatingSignIn(login, entry), DENIED)
        return write(request, verified, signIn, live, SystemFlowPins(entry, login, delegation = consent), clearance)
    }

    /** The one confirmation of exactly these selectors, this member, this sign-in and this application. */
    private fun requireConfirmation(
        active: SystemOauthActivation,
        verified: Verified,
        signIn: PresentedSignIn,
    ): LockedSystemConsent {
        val member = SystemSubject.Member(signIn.pin.memberId, signIn.pin.ceremonyId, signIn.pin.factorEpoch)
        val asked = SystemConsentRequest(member, verified.client.clientId, verified.client.resource, verified.selectors)
        val consent =
            when (val found = active.consents.forPickup(asked)) {
                is SystemConsentDecision.Live -> found.consent
                is SystemConsentDecision.Denied -> refuse(DENIED, found.reason)
                is SystemConsentDecision.Unavailable -> unavailable(found.reason)
            }
        val answers =
            consent.member == member && consent.selectors == asked.selectors && consent.audience == asked.audience &&
                consent.origin.clientId == asked.originClientId
        if (!answers) refuse(DENIED, "confirmation_of_another_request")
        return consent
    }

    /** The approved entry the member's own access came through; the pickup must be able to use that same one. */
    private fun requireOriginalEntry(
        request: AuthorizeRequest,
        client: InteractiveClient,
        signIn: PresentedSignIn,
        consent: LockedSystemConsent,
    ): EntryPins {
        val original = parts.confirmations.entryOfOrigin(consent.originAuthorityId) ?: refuse(DENIED, "originating_authority_ended")
        val providers =
            if (signIn.loginMethod == LoginMethod.OIDC) {
                listOfNotNull(signIn.providerPin?.id)
            } else {
                parts.approvals.findSystemEntryProviders(
                    client.clientId,
                    client.resource,
                    client.kind.wire,
                    client.origin,
                    request.redirectUri,
                )
            }
        return providers
            .asSequence()
            .mapNotNull { provider -> entryThrough(provider, request, client) }
            .firstOrNull { it.entryId == original }
            ?: refuse(DENIED, "entry_mismatch")
    }

    private fun entryThrough(
        provider: UUID,
        request: AuthorizeRequest,
        client: InteractiveClient,
    ): EntryPins? {
        val wanted =
            VerifiedEntryRequest(
                side = RegistrySide.SYSTEM,
                clientId = client.clientId,
                providerId = provider,
                audience = client.resource,
                kind = client.kind,
                trustedOrigin = client.origin,
                redirect = request.redirectUri,
            )
        return when (val found = parts.entries.resolveEntry(wanted)) {
            is EntryResolution.Resolved -> found.entry.pins
            is EntryResolution.Denied -> null
            is EntryResolution.Unavailable -> unavailable(found.reason)
        }
    }

    @Suppress("LongParameterList") // the verified parts of one pickup, written together
    private fun write(
        request: AuthorizeRequest,
        verified: Verified,
        signIn: PresentedSignIn,
        live: LiveDelegation,
        pins: SystemFlowPins,
        clearance: SideClearance,
    ): AuthorizeOutcome {
        val now = parts.attempts.primaryNow()
        val expiresAt = earliestEnd(now.plus(parts.limits.codeTtl), live.end)
        val locator = OpaqueSecrets.locatorDigest(OpaqueSecrets.generate())
        val entry = requireNotNull(pins.entry) { "a pickup pins its entry" }
        val id = UUID.randomUUID()
        parts.attempts.insert(
            NewSystemAttempt(
                id = id,
                purpose = OauthPurpose.SYSTEM_DELEGATION_PICKUP,
                locatorDigest = locator,
                clientId = verified.client.clientId,
                clientIncarnation = verified.client.clientRevision,
                resource = verified.client.resource,
                redirectUri = request.redirectUri,
                origin = verified.client.origin,
                stateSealed = parts.sealer.seal(request.state, SystemAuthorizationFlow.attemptContext(id)),
                encryptionKeyVersion = parts.sealer.currentKeyVersion(),
                codeChallenge = request.codeChallenge,
                providerId = entry.providerId,
                entryId = entry.entryId,
                workspaceId = verified.selectors.workspaceId,
                pinsJson = SystemFlowPinsCodec.encode(pins),
                authorizationEpoch = clearance.epoch,
                createdAt = now,
                expiresAt = now.plus(parts.limits.attemptTtl),
                pickup = PickupBinding(signIn.pin, SystemConsentJson.selectors(verified.selectors)),
            ),
        )
        check(parts.attempts.settle(id, consumed = true)) { "a new attempt is used once" }
        val attempt = requireNotNull(parts.attempts.findByLocator(locator)) { "the attempt was just stored" }
        val code = OpaqueSecrets.generate()
        val codeId = UUID.randomUUID()
        val granted = pins.copy(admissionRevision = live.origin.admissionRevision, actions = listOf(live.consent.origin.action))
        parts.codes.insert(
            NewSystemCode(
                id = codeId,
                codeDigest = OpaqueSecrets.codeDigest(code),
                attempt = attempt,
                signIn = signIn.pin,
                workspaceId = verified.selectors.workspaceId,
                admissionId = live.origin.admissionId,
                pinsJson = SystemFlowPinsCodec.encode(granted),
                createdAt = now,
                expiresAt = expiresAt,
                consentFamilyId = live.family.id,
            ),
        )
        val noted = mapOf("client_id" to attempt.clientId, "code_id" to codeId, "authorization_id" to live.consent.authorizationId)
        parts.audit.log(SystemAuthorizationFlow.CODE_ISSUED, signIn.pin.memberId, null, null, null, noted)
        return AuthorizeOutcome.Code(request.redirectUri, code, request.state)
    }

    private companion object {
        const val OPERATION = "pickup"
        val DENIED = OauthError.ACCESS_DENIED

        fun DelegationSelectors.typed(): SystemDelegationSelectors {
            val known = WriteChannel.entries.singleOrNull { it.wire == channel } ?: refuse(OauthError.INVALID_REQUEST, "channel_unknown")
            return SystemDelegationSelectors(workspaceId, backendId, kid, resourceId, operationId, version, known, action)
        }
    }
}

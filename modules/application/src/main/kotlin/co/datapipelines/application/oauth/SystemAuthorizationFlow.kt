package co.datapipelines.application.oauth

import co.datapipelines.auth.LoginMethod
import co.datapipelines.auth.oauth.AuthorizeOutcome
import co.datapipelines.auth.oauth.AuthorizeRequest
import co.datapipelines.auth.oauth.NewSystemAttempt
import co.datapipelines.auth.oauth.NewSystemCode
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.OauthPurpose
import co.datapipelines.auth.oauth.OpaqueSecrets
import co.datapipelines.auth.oauth.PresentedSignIn
import co.datapipelines.auth.oauth.SystemAttempt
import co.datapipelines.authorization.EntryPins
import co.datapipelines.authorization.EntryResolution
import co.datapipelines.authorization.InteractiveClient
import co.datapipelines.authorization.InteractiveClientResolution
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.SideClearance
import co.datapipelines.authorization.SystemGrantScope
import co.datapipelines.authorization.SystemMintAuthority
import co.datapipelines.authorization.SystemSubject
import co.datapipelines.authorization.VerifiedEntryRequest
import java.time.Instant
import java.util.UUID

/**
 * `GET /oauth2/authorize` for an ordinary System sign-in (#1239 §A.1).
 *
 * The registration, the return and the resource are checked first; until they hold, every answer stays on this server. From
 * then on a refusal goes to that verified return. A live management session gets its code at once; without one the verified
 * request waits in an attempt, bound to this browser, until the same login completes its second factor.
 */
internal class SystemAuthorizationFlow(
    private val parts: SystemOauthParts,
    private val interactive: SystemInteractiveClients,
) {
    fun authorize(
        request: AuthorizeRequest,
        signIn: PresentedSignIn?,
    ): AuthorizeOutcome {
        val client =
            when (val read = verifiedClient(request.clientId, request.resource, request.redirectUri)) {
                is Step.Done -> read.value
                is Step.Refused -> return local(read)
                is Step.Unavailable -> return AuthorizeOutcome.Local(OauthError.TEMPORARILY_UNAVAILABLE)
            }
        val step =
            when (val shape = parts.transactions.read { requireShape(request, client) }) {
                is Step.Refused -> {
                    shape
                }

                is Step.Unavailable -> {
                    shape
                }

                is Step.Done -> {
                    parts.gated { active, clearance ->
                        if (signIn == null) beginLogin(request, client, clearance) else issueNow(active, clearance, request, client, signIn)
                    }
                }
            }
        return answer(step, request.redirectUri, request.state)
    }

    /** Continues after a login. Anything but this browser's own pending attempt for this very sign-in leaves no trace. */
    fun resume(
        locator: String?,
        signIn: PresentedSignIn?,
    ): AuthorizeOutcome {
        if (locator == null || signIn == null) return AuthorizeOutcome.NothingToResume
        val found = parts.transactions.read { Found(parts.attempts.findByLocator(OpaqueSecrets.locatorDigest(locator))) }
        if (found is Step.Unavailable) return AuthorizeOutcome.Local(OauthError.TEMPORARILY_UNAVAILABLE)
        val attempt =
            (found as? Step.Done)?.value?.attempt?.takeIf {
                it.pending && it.purpose == OauthPurpose.ORDINARY && it.signIn == signIn.pin
            } ?: return AuthorizeOutcome.NothingToResume
        return resume(attempt, signIn)
    }

    private class Found(
        val attempt: SystemAttempt?,
    )

    private fun resume(
        attempt: SystemAttempt,
        signIn: PresentedSignIn,
    ): AuthorizeOutcome {
        when (val read = verifiedClient(attempt.clientId, attempt.resource, attempt.redirectUri)) {
            is Step.Done -> Unit
            is Step.Refused -> return local(read)
            is Step.Unavailable -> return AuthorizeOutcome.Local(OauthError.TEMPORARILY_UNAVAILABLE)
        }
        val state = parts.sealer.open(attempt.stateSealed, attemptContext(attempt.id))
        val pins = SystemFlowPinsCodec.decode(attempt.pinsJson)
        val step =
            parts.gated { active, clearance ->
                SystemOauthParts.requireEpoch(clearance, attempt.authorizationEpoch, OauthError.ACCESS_DENIED)
                val entry = requireNotNull(pins.entry) { "an attempt pins its entry" }
                val admitted =
                    admit(active, signIn, Wanted(attempt.clientId, attempt.clientIncarnation, attempt.resource, attempt.workspaceId)) {
                        parts.checks.requireEntry(entry, OauthError.ACCESS_DENIED).pins
                    }
                issue(attempt, state, signIn, admitted)
            }
        if (step is Step.Refused) parts.transactions.run { parts.attempts.settle(attempt.id, consumed = false) }
        return answer(step, attempt.redirectUri, state)
    }

    private fun verifiedClient(
        clientId: UUID,
        resource: String,
        redirectUri: String,
    ): Step<InteractiveClient> =
        parts.transactions.read {
            when (val read = interactive.read(clientId, resource)) {
                is InteractiveClientResolution.Resolved -> {
                    read.client.takeIf { redirectUri in it.redirects } ?: refuse(OauthError.INVALID_REQUEST, "redirect_not_registered")
                }

                is InteractiveClientResolution.Denied -> {
                    refuse(
                        if (read.reason ==
                            SystemInteractiveClients.RESOURCE_MISMATCH
                        ) {
                            OauthError.INVALID_TARGET
                        } else {
                            OauthError.INVALID_REQUEST
                        },
                        read.reason,
                    )
                }

                is InteractiveClientResolution.Unavailable -> {
                    unavailable(read.reason)
                }
            }
        }

    private fun requireShape(
        request: AuthorizeRequest,
        client: InteractiveClient,
    ) {
        SystemMintChecks.requireScope(request.scope, SystemGrantScope.WORKSPACE)
        if (request.workspaceId != null && !client.acceptsWorkspace) refuse(OauthError.INVALID_REQUEST, "workspace_selector_not_allowed")
    }

    /** Stores the verified request for the login that follows; the browser keeps only the random locator. */
    private fun beginLogin(
        request: AuthorizeRequest,
        client: InteractiveClient,
        clearance: SideClearance,
    ): AuthorizeOutcome {
        val locator = OpaqueSecrets.generate()
        val entry = resolveEntry(request, client, null)
        store(request, client, entry, clearance, locator)
        return AuthorizeOutcome.LoginRequired(locator, parts.limits.attemptTtl.seconds)
    }

    /** The one-transaction path of a member who is already signed in: attempt, its use and the code together. */
    private fun issueNow(
        active: SystemOauthActivation,
        clearance: SideClearance,
        request: AuthorizeRequest,
        client: InteractiveClient,
        signIn: PresentedSignIn,
    ): AuthorizeOutcome {
        val admitted =
            admit(active, signIn, Wanted(client.clientId, client.clientRevision, client.resource, request.workspaceId)) {
                resolveEntry(request, client, signIn)
            }
        val locator = OpaqueSecrets.generate()
        store(request, client, admitted.entry, clearance, locator)
        val attempt = requireNotNull(parts.attempts.findByLocator(OpaqueSecrets.locatorDigest(locator))) { "the attempt was just stored" }
        return issue(attempt, request.state, signIn, admitted)
    }

    private fun store(
        request: AuthorizeRequest,
        client: InteractiveClient,
        entry: EntryPins,
        clearance: SideClearance,
        locator: String,
    ) {
        val id = UUID.randomUUID()
        val now = parts.attempts.primaryNow()
        parts.attempts.insert(
            NewSystemAttempt(
                id = id,
                purpose = OauthPurpose.ORDINARY,
                locatorDigest = OpaqueSecrets.locatorDigest(locator),
                clientId = client.clientId,
                clientIncarnation = client.clientRevision,
                resource = client.resource,
                redirectUri = request.redirectUri,
                origin = client.origin,
                stateSealed = parts.sealer.seal(request.state, attemptContext(id)),
                encryptionKeyVersion = parts.sealer.currentKeyVersion(),
                codeChallenge = request.codeChallenge,
                providerId = entry.providerId,
                entryId = entry.entryId,
                workspaceId = request.workspaceId,
                pinsJson = SystemFlowPinsCodec.encode(SystemFlowPins(entry)),
                authorizationEpoch = clearance.epoch,
                createdAt = now,
                expiresAt = now.plus(parts.limits.attemptTtl),
            ),
        )
    }

    /**
     * The one approved entry of this request. A federated session can enter only through its own provider. A password session,
     * or a login that has not happened yet, needs the application to have exactly one approved provider (or to name it).
     */
    private fun resolveEntry(
        request: AuthorizeRequest,
        client: InteractiveClient,
        signIn: PresentedSignIn?,
    ): EntryPins {
        val federated = signIn?.takeIf { it.loginMethod == LoginMethod.OIDC }
        val provider =
            federated?.let { it.providerPin?.id ?: refuse(OauthError.ACCESS_DENIED, "provider_pin_missing") }
                ?: request.providerId
                ?: parts.approvals
                    .findSystemEntryProviders(client.clientId, client.resource, client.kind.wire, client.origin, request.redirectUri)
                    .singleOrNull()
                ?: refuse(OauthError.ACCESS_DENIED, "entry_provider_not_unique")
        if (request.providerId != null && request.providerId != provider) refuse(OauthError.ACCESS_DENIED, "provider_mismatch")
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
            is EntryResolution.Denied -> refuse(OauthError.ACCESS_DENIED, found.reason)
            is EntryResolution.Unavailable -> unavailable(found.reason)
        }
    }

    private class Wanted(
        val clientId: UUID,
        val incarnation: Long,
        val resource: String,
        val workspaceId: UUID?,
    )

    private class Admitted(
        val entry: EntryPins,
        val authority: SystemMintAuthority,
        val signInEnd: Instant,
    )

    private fun admit(
        active: SystemOauthActivation,
        signIn: PresentedSignIn,
        wanted: Wanted,
        entry: () -> EntryPins,
    ): Admitted {
        parts.approvals.holdSystemRegistry()
        val login = LoginEvidence.of(signIn)
        val denied = OauthError.ACCESS_DENIED
        val ceremony = parts.checks.requireLiveSignIn(signIn.pin, login, denied)
        val client = parts.checks.requireClient(wanted.clientId, wanted.incarnation, active.ownerEpochs, denied)
        val pins = entry()
        parts.checks.requireProvider(login, pins, denied)
        val member = SystemSubject.Member(signIn.pin.memberId, signIn.pin.ceremonyId, signIn.pin.factorEpoch)
        val authority = active.access.resolveForMint(client, member, wanted.resource, wanted.workspaceId).orStop(denied)
        parts.checks.requireAdmission(authority, SystemMintRequest(client, member, wanted.workspaceId), denied)
        if (authority.scope != SystemGrantScope.WORKSPACE) refuse(denied, "scope_not_interactive")
        return Admitted(pins, authority, ceremony.expiresAt)
    }

    private fun issue(
        attempt: SystemAttempt,
        state: String,
        signIn: PresentedSignIn,
        admitted: Admitted,
    ): AuthorizeOutcome {
        if (!parts.attempts.settle(attempt.id, consumed = true)) return AuthorizeOutcome.NothingToResume
        val now = parts.attempts.primaryNow()
        val authority = admitted.authority
        val expiresAt =
            earliestEnd(now.plus(parts.limits.codeTtl), admitted.signInEnd, authority.expiresAt, lastDeadline(authority.actions))
        if (!expiresAt.isAfter(now)) refuse(OauthError.ACCESS_DENIED, "authority_expired")
        val code = OpaqueSecrets.generate()
        val id = UUID.randomUUID()
        val pins = SystemFlowPins(admitted.entry, LoginEvidence.of(signIn), authority.admissionRevision, authority.actions)
        parts.codes.insertOrdinary(
            NewSystemCode(
                id = id,
                codeDigest = OpaqueSecrets.codeDigest(code),
                attempt = attempt,
                signIn = signIn.pin,
                workspaceId = requireNotNull(authority.workspaceId) { "a workspace authority names its workspace" },
                admissionId = authority.admissionId,
                pinsJson = SystemFlowPinsCodec.encode(pins),
                createdAt = now,
                expiresAt = expiresAt,
            ),
        )
        parts.audit.log(
            CODE_ISSUED,
            signIn.pin.memberId,
            null,
            null,
            null,
            mapOf("client_id" to attempt.clientId, "code_id" to id, "workspace_id" to authority.workspaceId),
        )
        return AuthorizeOutcome.Code(attempt.redirectUri, code, state)
    }

    private fun answer(
        step: Step<AuthorizeOutcome>,
        redirectUri: String,
        state: String,
    ): AuthorizeOutcome =
        when (step) {
            is Step.Done -> {
                step.value
            }

            is Step.Unavailable -> {
                AuthorizeOutcome.Return(redirectUri, OauthError.TEMPORARILY_UNAVAILABLE, state)
            }

            is Step.Refused -> {
                SystemOauthParts.noteRefusal(OPERATION, step.error, step.reason)
                AuthorizeOutcome.Return(redirectUri, step.error, state)
            }
        }

    private fun local(step: Step.Refused): AuthorizeOutcome {
        SystemOauthParts.noteRefusal(OPERATION, step.error, step.reason)
        return AuthorizeOutcome.Local(step.error)
    }

    private fun attemptContext(id: UUID): String = "oauth-attempt-state:$id"

    companion object {
        const val CODE_ISSUED = "auth.oauth_code.issued"
        private const val OPERATION = "authorize"
    }
}

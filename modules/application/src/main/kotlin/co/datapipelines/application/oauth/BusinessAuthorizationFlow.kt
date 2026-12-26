package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.AuthorizeOutcome
import co.datapipelines.auth.oauth.AuthorizeRequest
import co.datapipelines.auth.oauth.BusinessEntryPin
import co.datapipelines.auth.oauth.BusinessEpochPin
import co.datapipelines.auth.oauth.BusinessRequestPin
import co.datapipelines.auth.oauth.BusinessResourceTokens
import co.datapipelines.auth.oauth.NewBusinessAttempt
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.OpaqueSecrets
import co.datapipelines.auth.oauth.UpstreamStart
import co.datapipelines.authorization.EntryPins
import co.datapipelines.authorization.EntryResolution
import co.datapipelines.authorization.EntryTenantConstraint
import co.datapipelines.authorization.InteractiveClient
import co.datapipelines.authorization.InteractiveClientResolution
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.VerifiedEntryRequest
import java.util.UUID

/** One registration check for every step of a person's sign-in, before anything about the person is read. */
internal fun BusinessOauthParts.requireInteractive(
    clientId: UUID,
    resource: String,
    unknown: OauthError,
): InteractiveClient =
    when (val read = signIn.clients.read(clientId, resource)) {
        is InteractiveClientResolution.Resolved -> {
            read.client
        }

        is InteractiveClientResolution.Denied -> {
            refuse(if (read.reason == SystemInteractiveClients.RESOURCE_MISMATCH) OauthError.INVALID_TARGET else unknown, read.reason)
        }

        is InteractiveClientResolution.Unavailable -> {
            unavailable(read.reason)
        }
    }

/**
 * `GET /oauth2/authorize` for a person at a Business application (#1239 §A.2, step 1).
 *
 * The registration, the return and the resource are checked first; until they hold, every answer stays on this server. The
 * request then waits in an attempt while the browser signs in at the approved provider with a state, nonce and verifier of
 * this server's own. The client's state never travels upstream.
 */
internal class BusinessAuthorizationFlow(
    private val parts: BusinessOauthParts,
) {
    fun authorize(request: AuthorizeRequest): AuthorizeOutcome {
        val client =
            when (val read = parts.transactions.read { verifiedClient(request) }) {
                is Step.Done -> read.value
                is Step.Refused -> return BusinessAnswers.local(OPERATION, read)
                is Step.Unavailable -> return AuthorizeOutcome.Local(OauthError.TEMPORARILY_UNAVAILABLE)
            }
        // The provider is read outside a transaction: it may fetch its key document.
        val step =
            parts.gated { resolveEntry(request, client) }.then { entry ->
                when (val start = parts.signIn.upstream.begin(entry.providerId)) {
                    is UpstreamStart.Refused -> Step.Refused(OauthError.ACCESS_DENIED, start.reason)
                    is UpstreamStart.Unavailable -> Step.Unavailable(start.reason)
                    is UpstreamStart.Ready -> parts.gated { operation -> store(operation, request, client, entry, start) }
                }
            }
        return BusinessAnswers.toReturn(OPERATION, step, request.redirectUri, request.state)
    }

    private fun verifiedClient(request: AuthorizeRequest): InteractiveClient =
        parts
            .requireInteractive(request.clientId, request.resource, OauthError.INVALID_REQUEST)
            .takeIf { request.redirectUri in it.redirects } ?: refuse(OauthError.INVALID_REQUEST, "redirect_not_registered")

    /** The one approved entry of this request. The request may name the provider; it can never name or loosen a tenant. */
    private fun resolveEntry(
        request: AuthorizeRequest,
        client: InteractiveClient,
    ): EntryPins {
        if (request.scope != null &&
            request.scope != BusinessResourceTokens.SESSION_SCOPE
        ) {
            refuse(OauthError.INVALID_SCOPE, "scope_unknown")
        }
        if (request.workspaceId != null) refuse(OauthError.INVALID_REQUEST, "workspace_selector_not_allowed")
        val approved =
            parts.credentials
                .approvedEntries(client.clientId, client.resource, client.kind.wire, client.origin, request.redirectUri)
                .filter { request.providerId == null || it.providerId == request.providerId }
        val choice =
            approved.singleOrNull() ?: refuse(OauthError.ACCESS_DENIED, if (approved.isEmpty()) "entry_missing" else "entry_not_unique")
        val wanted =
            VerifiedEntryRequest(
                side = RegistrySide.BUSINESS,
                clientId = client.clientId,
                providerId = choice.providerId,
                audience = client.resource,
                kind = client.kind,
                trustedOrigin = client.origin,
                redirect = request.redirectUri,
                tenant = choice.fixedTenantId?.let(EntryTenantConstraint::Fixed) ?: EntryTenantConstraint.None,
            )
        return when (val found = parts.signIn.entries.resolveEntry(wanted)) {
            is EntryResolution.Resolved -> found.entry.pins
            is EntryResolution.Denied -> refuse(OauthError.ACCESS_DENIED, found.reason)
            is EntryResolution.Unavailable -> unavailable(found.reason)
        }
    }

    private fun store(
        operation: BusinessOperation,
        request: AuthorizeRequest,
        client: InteractiveClient,
        entry: EntryPins,
        start: UpstreamStart.Ready,
    ): AuthorizeOutcome {
        val id = UUID.randomUUID()
        val locator = OpaqueSecrets.generate()
        val now = parts.grants.primaryNow()
        val ttl = parts.signIn.limits.attemptTtl
        parts.signIn.attempts.insert(
            NewBusinessAttempt(
                id = id,
                browserDigest = OpaqueSecrets.locatorDigest(locator),
                upstreamStateDigest = OpaqueSecrets.upstreamStateDigest(start.secrets.state),
                request = requestPin(request, client, entry),
                stateSealed = parts.signIn.sealer.seal(request.state, AttemptSecrets.stateContext(id)),
                upstreamSealed = parts.signIn.sealer.seal(AttemptSecrets.encode(start.secrets), AttemptSecrets.upstreamContext(id)),
                encryptionKeyVersion = parts.signIn.sealer.currentKeyVersion(),
                pinsJson = BusinessFlowPinsCodec.encode(BusinessFlowPins(entry = entry)),
                epochs = BusinessEpochPin(operation.epochs.authorization, operation.epochs.restore),
                createdAt = now,
                expiresAt = now.plus(ttl),
            ),
        )
        return AuthorizeOutcome.UpstreamRequired(start.location, locator, ttl.seconds)
    }

    private fun requestPin(
        request: AuthorizeRequest,
        client: InteractiveClient,
        entry: EntryPins,
    ) = BusinessRequestPin(
        clientId = client.clientId,
        clientRevision = client.clientRevision,
        resource = client.resource,
        redirectUri = request.redirectUri,
        origin = client.origin,
        codeChallenge = request.codeChallenge,
        entry =
            BusinessEntryPin(
                entryId = entry.entryId,
                entryRevision = entry.entryRevision,
                providerId = entry.providerId,
                providerRevision = entry.providerRevision,
                bindingId = bindingId(entry),
                bindingRevision = requireNotNull(entry.providerBindingRevision) { "a Business entry pins its binding" },
            ),
    )

    private companion object {
        const val OPERATION = "business_authorize"
    }
}

/** How a step ends at the browser: locally until the return is verified, and at that return from then on. */
internal object BusinessAnswers {
    fun local(
        operation: String,
        step: Step.Refused,
    ): AuthorizeOutcome {
        SystemOauthParts.noteRefusal(operation, step.error, step.reason)
        return AuthorizeOutcome.Local(step.error)
    }

    fun toReturn(
        operation: String,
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
                SystemOauthParts.noteRefusal(operation, step.error, step.reason)
                AuthorizeOutcome.Return(redirectUri, step.error, state)
            }
        }
}

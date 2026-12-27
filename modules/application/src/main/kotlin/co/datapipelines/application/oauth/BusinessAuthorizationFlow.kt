package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.AuthorizeOutcome
import co.datapipelines.auth.oauth.AuthorizeRequest
import co.datapipelines.auth.oauth.BusinessEntryPin
import co.datapipelines.auth.oauth.BusinessEpochPin
import co.datapipelines.auth.oauth.BusinessLinkPin
import co.datapipelines.auth.oauth.BusinessRequestPin
import co.datapipelines.auth.oauth.BusinessResourceTokens
import co.datapipelines.auth.oauth.NewBusinessAttempt
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.OpaqueSecrets
import co.datapipelines.auth.oauth.OpeningGrantRow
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
 * Why the application may not use [grant] from [origin] now, or null while it may: a live browser registration on this
 * issuer's site, at exactly the origin the grant was made for and the request comes from. A step that changes or releases
 * something asks inside its own transaction and under the installation row, which every change of a registration locks.
 */
internal fun BusinessOauthParts.registrationRefusal(
    grant: OpeningGrantRow,
    origin: String,
): String? =
    when (val read = signIn.clients.read(grant.clientId, grant.audience)) {
        is InteractiveClientResolution.Resolved -> {
            "registration_moved".takeIf {
                read.client.origin != grant.origin ||
                    grant.origin != origin
            }
        }

        is InteractiveClientResolution.Denied -> {
            read.reason
        }

        is InteractiveClientResolution.Unavailable -> {
            unavailable(read.reason)
        }
    }

internal fun BusinessOauthParts.requireRegistered(
    grant: OpeningGrantRow,
    origin: String,
) {
    registrationRefusal(grant, origin)?.let { refuse(BusinessSessionOpening.DENIED, it) }
}

/** A verified request that may leave for its provider. [link] is present exactly when an identity is added to a person. */
internal class AttemptStart(
    val client: InteractiveClient,
    val entry: EntryPins,
    val redirectUri: String,
    val state: String,
    val codeChallenge: String?,
    val link: BusinessLinkPin?,
)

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
            parts.gated { requestedEntry(request, client) }.then { entry ->
                when (val start = parts.signIn.upstream.begin(entry.providerId)) {
                    is UpstreamStart.Refused -> Step.Refused(OauthError.ACCESS_DENIED, start.reason)
                    is UpstreamStart.Unavailable -> Step.Unavailable(start.reason)
                    is UpstreamStart.Ready -> parts.gated { operation -> signIn(operation, request, client, entry, start) }
                }
            }
        return BusinessAnswers.toReturn(OPERATION, step, request.redirectUri, request.state)
    }

    private fun verifiedClient(request: AuthorizeRequest): InteractiveClient =
        parts
            .requireInteractive(request.clientId, request.resource, OauthError.INVALID_REQUEST)
            .takeIf { request.redirectUri in it.redirects } ?: refuse(OauthError.INVALID_REQUEST, "redirect_not_registered")

    /** The request may name the provider; it can never name or loosen a tenant. */
    private fun requestedEntry(
        request: AuthorizeRequest,
        client: InteractiveClient,
    ): EntryPins {
        if (request.scope != null &&
            request.scope != BusinessResourceTokens.SESSION_SCOPE
        ) {
            refuse(OauthError.INVALID_SCOPE, "scope_unknown")
        }
        if (request.workspaceId != null) refuse(OauthError.INVALID_REQUEST, "workspace_selector_not_allowed")
        return resolveEntry(client, request.redirectUri, request.providerId)
    }

    /** The one approved entry of [client] at this return, at [providerId] when one is asked for. */
    fun resolveEntry(
        client: InteractiveClient,
        redirectUri: String,
        providerId: UUID?,
    ): EntryPins {
        val approved =
            parts.credentials
                .approvedEntries(client.clientId, client.resource, client.kind.wire, client.origin, redirectUri)
                .filter { providerId == null || it.providerId == providerId }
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
                redirect = redirectUri,
                tenant = choice.fixedTenantId?.let(EntryTenantConstraint::Fixed) ?: EntryTenantConstraint.None,
            )
        return when (val found = parts.signIn.entries.resolveEntry(wanted)) {
            is EntryResolution.Resolved -> found.entry.pins
            is EntryResolution.Denied -> refuse(OauthError.ACCESS_DENIED, found.reason)
            is EntryResolution.Unavailable -> unavailable(found.reason)
        }
    }

    private fun signIn(
        operation: BusinessOperation,
        request: AuthorizeRequest,
        client: InteractiveClient,
        entry: EntryPins,
        upstream: UpstreamStart.Ready,
    ): AuthorizeOutcome {
        val start = AttemptStart(client, entry, request.redirectUri, request.state, request.codeChallenge, link = null)
        return checkNotNull(store(operation, start, upstream)) { "only a link sign-in can find its place taken" }
    }

    /** Keeps the attempt while the browser is at its provider. Null only for a link sign-in whose intent already has one. */
    fun store(
        operation: BusinessOperation,
        start: AttemptStart,
        upstream: UpstreamStart.Ready,
    ): AuthorizeOutcome.UpstreamRequired? {
        val id = UUID.randomUUID()
        val locator = OpaqueSecrets.generate()
        val now = parts.grants.primaryNow()
        val ttl = parts.signIn.limits.attemptTtl
        val stored =
            parts.signIn.attempts.insert(
                NewBusinessAttempt(
                    id = id,
                    browserDigest = OpaqueSecrets.locatorDigest(locator),
                    upstreamStateDigest = OpaqueSecrets.upstreamStateDigest(upstream.secrets.state),
                    request = requestPin(start),
                    stateSealed = parts.signIn.sealer.seal(start.state, AttemptSecrets.stateContext(id)),
                    upstreamSealed = parts.signIn.sealer.seal(AttemptSecrets.encode(upstream.secrets), AttemptSecrets.upstreamContext(id)),
                    encryptionKeyVersion = parts.signIn.sealer.currentKeyVersion(),
                    pinsJson = BusinessFlowPinsCodec.encode(BusinessFlowPins(entry = start.entry)),
                    epochs = BusinessEpochPin(operation.epochs.authorization, operation.epochs.restore),
                    createdAt = now,
                    expiresAt = now.plus(ttl),
                    link = start.link,
                ),
            )
        return if (stored) AuthorizeOutcome.UpstreamRequired(upstream.location, locator, ttl.seconds) else null
    }

    private fun requestPin(start: AttemptStart) =
        BusinessRequestPin(
            clientId = start.client.clientId,
            clientRevision = start.client.clientRevision,
            resource = start.client.resource,
            redirectUri = start.redirectUri,
            origin = start.client.origin,
            codeChallenge = start.codeChallenge,
            entry =
                BusinessEntryPin(
                    entryId = start.entry.entryId,
                    entryRevision = start.entry.entryRevision,
                    providerId = start.entry.providerId,
                    providerRevision = start.entry.providerRevision,
                    bindingId = bindingId(start.entry),
                    bindingRevision = requireNotNull(start.entry.providerBindingRevision) { "a Business entry pins its binding" },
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

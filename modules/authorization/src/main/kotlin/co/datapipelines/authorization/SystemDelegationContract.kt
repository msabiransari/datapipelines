package co.datapipelines.authorization

import java.time.Instant
import java.util.UUID

/**
 * The public names of one delegated System operation (#1239 §A.2; client-administration R4). The application knows all of
 * them from its own work, so naming them proves nothing: they only select which confirmation is meant.
 */
data class SystemDelegationSelectors(
    val workspaceId: UUID,
    val backendId: UUID,
    /** The backend's registered key the member reviewed. */
    val kid: String,
    val resourceId: UUID,
    val operationId: String,
    /** The immutable version of the resource. */
    val version: Int,
    val channel: WriteChannel,
    val action: String,
) {
    init {
        require(kid.isNotBlank() && operationId.isNotBlank() && action.isNotBlank()) { "A selector is never blank" }
        require(version >= 1) { "A resource version is positive" }
    }

    /** Whether [target] and [performed] are exactly this operation; a target that names no operation never is. */
    fun covers(
        target: SystemUseTarget,
        performed: String,
    ): Boolean =
        performed == action && target.workspaceId == workspaceId && target.resourceId == resourceId.toString() &&
            target.resourceVersion == version && target.channel == channel && target.operationId == operationId
}

/** One of the two halves of a confirmation: a registered client with the admission and approved action it was reviewed with. */
data class SystemDelegationParty(
    val clientId: UUID,
    val incarnation: Long,
    val admissionId: UUID,
    val admissionRevision: Long,
    val action: SystemActionPin,
) {
    init {
        require(incarnation >= 1L && admissionRevision >= 1L) { "Confirmation pins are positive" }
    }
}

/**
 * A member's live confirmation that one backend may do one operation for them, as its owning registry holds it locked.
 * Everything in it is what the member reviewed; a credential stays pinned to all of it. [expiresAt] is exclusive and
 * nothing that is issued under the confirmation moves it.
 */
data class LockedSystemConsent(
    val authorizationId: UUID,
    val authorizationRevision: Long,
    /** The confirmation's own OAuth family, opened with it. */
    val familyId: UUID,
    val member: SystemSubject.Member,
    val selectors: SystemDelegationSelectors,
    /** The serving resource the backend may call. */
    val audience: String,
    /** The originating action authority of the member's own sign-in through [origin]'s application. */
    val originAuthorityId: UUID,
    val originAuthorityRevision: Long,
    val origin: SystemDelegationParty,
    val backend: SystemDelegationParty,
    val backendKeyRevision: Long,
    val expiresAt: Instant,
) {
    init {
        require(authorizationRevision >= 1L && originAuthorityRevision >= 1L && backendKeyRevision >= 1L) {
            "Confirmation revisions are positive"
        }
        require(backend.clientId == selectors.backendId && backend.clientId != origin.clientId) { "The backend is the selected one" }
        require(origin.action.action == selectors.action && backend.action.action == selectors.action) {
            "Both halves approve the selected action"
        }
        require(audience.isNotBlank()) { "A confirmation names its resource" }
    }
}

/** What a verified pickup asks for. */
data class SystemConsentRequest(
    val member: SystemSubject.Member,
    val originClientId: UUID,
    val audience: String,
    val selectors: SystemDelegationSelectors,
)

/** Typed outcome of [SystemDelegationConsents]. Only [Live] can lead to a credential. */
sealed interface SystemConsentDecision {
    data class Live(
        val consent: LockedSystemConsent,
    ) : SystemConsentDecision

    /** No confirmation, more than one, or one that is withdrawn, revised or over. */
    data class Denied(
        val reason: String,
    ) : SystemConsentDecision

    data class Unavailable(
        val reason: String,
    ) : SystemConsentDecision
}

/**
 * Reads the members' confirmations on primary (#1333 implements it). Both calls run inside the caller's metadata transaction
 * and hold what they return in share mode, so a withdrawal commits before the credential or after it.
 */
interface SystemDelegationConsents {
    /** The one live confirmation of exactly [request]; an absent and an ambiguous one are both denied. */
    fun forPickup(request: SystemConsentRequest): SystemConsentDecision

    /** The confirmation [authorizationId] as it stands now, whatever sign-in asks. */
    fun current(authorizationId: UUID): SystemConsentDecision

    /** The default: nobody can confirm anything, so nothing is delegated. */
    object Refusing : SystemDelegationConsents {
        const val REASON = "system_delegation_consents_not_installed"

        override fun forPickup(request: SystemConsentRequest): SystemConsentDecision = SystemConsentDecision.Unavailable(REASON)

        override fun current(authorizationId: UUID): SystemConsentDecision = SystemConsentDecision.Unavailable(REASON)
    }
}

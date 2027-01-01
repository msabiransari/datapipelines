package co.datapipelines.authorization

import java.util.UUID

/** One enabled interactive client exactly as registered, read on primary before a sign-in begins (#1239 §A.1). */
data class InteractiveClient(
    val side: RegistrySide,
    val clientId: UUID,
    val resource: String,
    val kind: EntryKind,
    /** The registered origin of a browser client; null for a native one. */
    val origin: String?,
    val redirects: Set<String>,
    /** Whether a sign-in of this client may name the workspace it wants; only a System serving client may. */
    val acceptsWorkspace: Boolean,
    /** The security identity the sign-in pins. */
    val clientRevision: Long,
    val fenceTargets: Set<FenceTarget>,
) {
    init {
        require((kind == EntryKind.BROWSER) == (origin != null)) { "Only a browser client has an origin" }
        require(redirects.isNotEmpty() && clientRevision >= 1L) { "An interactive client has a return and a positive revision" }
    }
}

/** Typed outcome of [InteractiveClientReader.readInteractiveClient]. */
sealed interface InteractiveClientResolution {
    data class Resolved(
        val client: InteractiveClient,
    ) : InteractiveClientResolution

    /** Unknown, disabled, not interactive, or registered for another resource; the caller tells the browser none of it. */
    data class Denied(
        val reason: String,
    ) : InteractiveClientResolution

    data class Unavailable(
        val reason: String,
    ) : InteractiveClientResolution
}

/** One provider a Business sign-in may use, in the order it is offered. Only id and label leave the server. */
data class SignInBinding(
    val providerId: UUID,
    val label: String,
    val bindingId: UUID,
    val bindingRevision: Long,
    val fenceTarget: FenceTarget,
)

/** Typed outcome of [InteractiveClientReader.listSignInBindings]. */
sealed interface SignInBindings {
    data class Listed(
        val bindings: List<SignInBinding>,
    ) : SignInBindings

    data class Denied(
        val reason: String,
    ) : SignInBindings

    data class Unavailable(
        val reason: String,
    ) : SignInBindings
}

/** The two read-only questions a sign-in asks before anybody is known. Neither discloses membership or conveys admission. */
interface InteractiveClientReader {
    fun readInteractiveClient(
        side: RegistrySide,
        clientId: UUID,
        resource: String,
    ): InteractiveClientResolution

    /** The Business providers of one client, by label and then binding id. */
    fun listSignInBindings(
        clientId: UUID,
        resource: String,
    ): SignInBindings
}

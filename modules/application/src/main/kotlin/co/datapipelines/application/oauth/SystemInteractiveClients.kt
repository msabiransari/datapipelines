package co.datapipelines.application.oauth

import co.datapipelines.auth.OauthSystemClientRepository
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.authorization.EntryKind
import co.datapipelines.authorization.InteractiveClient
import co.datapipelines.authorization.InteractiveClientResolution
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.WriteFenceTargets
import java.util.UUID

/** The System half of `readInteractiveClient` (#1239 §A.1): the live registration, before anybody is known. */
internal class SystemInteractiveClients(
    private val clients: OauthSystemClientRepository,
) {
    fun read(
        clientId: UUID,
        resource: String,
    ): InteractiveClientResolution {
        val row = clients.find(clientId) ?: return InteractiveClientResolution.Denied(UNKNOWN)
        val kind = EntryKind.fromWireOrNull(row.kind)?.takeIf { row.state == SystemMintChecks.ACTIVE }
        return when {
            kind == null -> {
                InteractiveClientResolution.Denied(NOT_INTERACTIVE)
            }

            row.resource != resource -> {
                InteractiveClientResolution.Denied(RESOURCE_MISMATCH)
            }

            else -> {
                InteractiveClientResolution.Resolved(
                    InteractiveClient(
                        side = RegistrySide.SYSTEM,
                        clientId = row.id,
                        resource = row.resource,
                        kind = kind,
                        origin = row.origin,
                        redirects = row.redirects,
                        acceptsWorkspace = row.profile.startsWith(SERVING_PREFIX),
                        clientRevision = row.incarnation,
                        fenceTargets = setOf(WriteFenceTargets.client(RegistrySide.SYSTEM.wire, row.id.toString())),
                    ),
                )
            }
        }
    }

    /** The client whose registered return an authorize request may be answered at. */
    fun requireReturn(
        clientId: UUID,
        resource: String,
        redirectUri: String,
    ): InteractiveClient =
        require(clientId, resource, OauthError.INVALID_REQUEST).takeIf { redirectUri in it.redirects }
            ?: refuse(OauthError.INVALID_REQUEST, "redirect_not_registered")

    /** The public client that redeems a code; a browser sends exactly its registered origin, a native one none. */
    fun requireRedeemer(
        clientId: UUID,
        resource: String,
        origin: String?,
    ): InteractiveClient =
        require(clientId, resource, OauthError.INVALID_CLIENT).takeIf { it.origin == origin }
            ?: refuse(OauthError.INVALID_REQUEST, "origin_mismatch")

    private fun require(
        clientId: UUID,
        resource: String,
        unknown: OauthError,
    ): InteractiveClient =
        when (val read = read(clientId, resource)) {
            is InteractiveClientResolution.Resolved -> {
                read.client
            }

            is InteractiveClientResolution.Denied -> {
                refuse(if (read.reason == RESOURCE_MISMATCH) OauthError.INVALID_TARGET else unknown, read.reason)
            }

            is InteractiveClientResolution.Unavailable -> {
                unavailable(read.reason)
            }
        }

    companion object {
        const val UNKNOWN = "client_unknown"
        const val NOT_INTERACTIVE = "client_not_interactive"
        const val RESOURCE_MISMATCH = "resource_mismatch"

        /** The profiles whose requests may name a workspace (client-administration R4). */
        const val SERVING_PREFIX = "serving_"
    }
}

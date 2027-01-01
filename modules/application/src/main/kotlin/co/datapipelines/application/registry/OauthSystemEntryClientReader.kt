package co.datapipelines.application.registry

import co.datapipelines.auth.OauthSystemClientRepository
import co.datapipelines.authorization.EntryKind
import co.datapipelines.authorization.SystemEntryClientReader
import co.datapipelines.authorization.SystemEntryClientRegistration
import java.util.UUID

/**
 * The System OAuth client registrations as the entry registry reads them (#1239 for #1338).
 *
 * The pinned revision is the registration's security incarnation, never its management revision: a label change leaves
 * every entry usable, and an origin or return that moved away and came back carries a new incarnation, so an entry
 * approved before the change is answered `registration_replaced`. Only an interactive client (browser or native) can have
 * an entry; a service or delegation registration reads as absent.
 */
class OauthSystemEntryClientReader(
    private val clients: OauthSystemClientRepository,
) : SystemEntryClientReader {
    override fun registration(clientId: UUID): SystemEntryClientRegistration? {
        val row = clients.find(clientId) ?: return null
        val kind = EntryKind.fromWireOrNull(row.kind) ?: return null
        return SystemEntryClientRegistration(
            clientId = row.id,
            incarnation = row.incarnation,
            active = row.state == ACTIVE,
            kind = kind,
            origin = row.origin,
            redirects = row.redirects,
            audiences = setOf(row.resource),
        )
    }

    private companion object {
        const val ACTIVE = "ACTIVE"
    }
}

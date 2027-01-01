package co.datapipelines.application.oauth

import co.datapipelines.authorization.EntryPins
import co.datapipelines.authorization.RegistrySide
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import java.util.UUID

/** The parts of stored pins both sides write the same way; every read refuses a missing or mistyped field. */
internal object PinsJson {
    private val nodes = JsonNodeFactory.instance

    fun entryNode(pins: EntryPins): ObjectNode {
        val node =
            nodes
                .objectNode()
                .put("entry_id", pins.entryId.toString())
                .put("entry_revision", pins.entryRevision)
                .put("approval_id", pins.approvalId.toString())
                .put("approval_revision", pins.approvalRevision)
                .put("provider_id", pins.providerId.toString())
                .put("provider_revision", pins.providerRevision)
                .put("client_id", pins.clientId.toString())
                .put("client_revision", pins.clientRevision)
        pins.providerBindingId?.let { node.put("provider_binding_id", it.toString()) }
        pins.providerBindingRevision?.let { node.put("provider_binding_revision", it) }
        return node
    }

    fun entryOf(
        side: RegistrySide,
        node: JsonNode,
    ) = EntryPins(
        side = side,
        entryId = node.uuid("entry_id"),
        entryRevision = node.revision("entry_revision"),
        approvalId = node.uuid("approval_id"),
        approvalRevision = node.revision("approval_revision"),
        providerId = node.uuid("provider_id"),
        providerRevision = node.revision("provider_revision"),
        clientId = node.uuid("client_id"),
        clientRevision = node.revision("client_revision"),
        providerBindingId = if (node.has("provider_binding_id")) node.uuid("provider_binding_id") else null,
        providerBindingRevision = if (node.has("provider_binding_revision")) node.revision("provider_binding_revision") else null,
    )
}

internal fun JsonNode.text(name: String): String = requireNotNull(get(name)?.textValue()) { "Pins lack $name" }

internal fun JsonNode.uuid(name: String): UUID = UUID.fromString(text(name))

internal fun JsonNode.revision(name: String): Long =
    requireNotNull(get(name)?.takeIf { it.isIntegralNumber }) { "Pins lack $name" }.longValue()

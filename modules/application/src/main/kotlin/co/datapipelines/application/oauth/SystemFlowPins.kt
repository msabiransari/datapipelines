package co.datapipelines.application.oauth

import co.datapipelines.auth.LoginBindingPin
import co.datapipelines.auth.LoginMethod
import co.datapipelines.auth.ProviderPin
import co.datapipelines.auth.oauth.PresentedSignIn
import co.datapipelines.authorization.EntryPins
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.SystemActionPin
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import java.time.Instant
import java.util.UUID

/** The credential a member proved at the sign-in a code or grant came from. */
internal data class LoginEvidence(
    val method: LoginMethod,
    val providerPin: ProviderPin?,
    val bindingPin: LoginBindingPin?,
) {
    companion object {
        fun of(signIn: PresentedSignIn) = LoginEvidence(signIn.loginMethod, signIn.providerPin, signIn.bindingPin)
    }
}

/**
 * Everything an attempt, a code or a grant stays pinned to beyond its own columns (#1239 §A.1), stored as `pins_json`.
 * An attempt pins its entry only; a code adds the login evidence, the admission revision and the eligible actions; a
 * service grant has no entry and no login. It holds identifiers, revisions and deadlines, never a credential.
 */
internal data class SystemFlowPins(
    val entry: EntryPins?,
    val login: LoginEvidence? = null,
    val admissionRevision: Long? = null,
    val actions: List<SystemActionPin> = emptyList(),
    val clientKeyRevision: Long? = null,
    val serviceRevision: Long? = null,
)

/** The closed v1 JSON form of [SystemFlowPins]; an unknown version or field is refused on every read. */
internal object SystemFlowPinsCodec {
    private const val VERSION = 1
    private val mapper = ObjectMapper()
    private val nodes = JsonNodeFactory.instance
    private val KEYS = setOf("v", "entry", "login", "admission_revision", "actions", "client_key_revision", "service_revision")

    fun encode(pins: SystemFlowPins): String {
        val root = nodes.objectNode().put("v", VERSION)
        pins.entry?.let { root.set<JsonNode>("entry", entryNode(it)) }
        pins.login?.let { root.set<JsonNode>("login", loginNode(it)) }
        pins.admissionRevision?.let { root.put("admission_revision", it) }
        pins.clientKeyRevision?.let { root.put("client_key_revision", it) }
        pins.serviceRevision?.let { root.put("service_revision", it) }
        if (pins.actions.isNotEmpty()) {
            val array = root.putArray("actions")
            pins.actions.sortedWith(ACTION_ORDER).forEach { array.add(actionNode(it)) }
        }
        return mapper.writeValueAsString(root)
    }

    fun decode(json: String): SystemFlowPins {
        val root = mapper.readTree(json)
        require(root is ObjectNode && root.path("v").asInt() == VERSION) { "Unsupported pins version" }
        require(root.fieldNames().asSequence().all { it in KEYS }) { "Pins carry an unknown field" }
        return SystemFlowPins(
            entry = root.get("entry")?.let(::entryOf),
            login = root.get("login")?.let(::loginOf),
            admissionRevision = root.get("admission_revision")?.longValue(),
            actions = root.get("actions")?.map(::actionOf).orEmpty(),
            clientKeyRevision = root.get("client_key_revision")?.longValue(),
            serviceRevision = root.get("service_revision")?.longValue(),
        )
    }

    private fun entryNode(pins: EntryPins): ObjectNode =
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

    private fun entryOf(node: JsonNode) =
        EntryPins(
            side = RegistrySide.SYSTEM,
            entryId = node.uuid("entry_id"),
            entryRevision = node.revision("entry_revision"),
            approvalId = node.uuid("approval_id"),
            approvalRevision = node.revision("approval_revision"),
            providerId = node.uuid("provider_id"),
            providerRevision = node.revision("provider_revision"),
            clientId = node.uuid("client_id"),
            clientRevision = node.revision("client_revision"),
        )

    private fun loginNode(login: LoginEvidence): ObjectNode {
        val node = nodes.objectNode().put("method", login.method.amr)
        login.providerPin?.let { node.put("provider_id", it.id.toString()).put("provider_revision", it.revision) }
        login.bindingPin?.let { node.put("binding_id", it.id.toString()).put("binding_revision", it.revision) }
        return node
    }

    private fun loginOf(node: JsonNode) =
        LoginEvidence(
            method = LoginMethod.entries.single { it.amr == node.text("method") },
            providerPin = if (node.has("provider_id")) ProviderPin(node.uuid("provider_id"), node.revision("provider_revision")) else null,
            bindingPin = if (node.has("binding_id")) LoginBindingPin(node.uuid("binding_id"), node.revision("binding_revision")) else null,
        )

    private fun actionNode(pin: SystemActionPin): ObjectNode {
        val node =
            nodes
                .objectNode()
                .put("action", pin.action)
                .put("grant_id", pin.grantId.toString())
                .put("grant_revision", pin.grantRevision)
                .put("approval_pins", pin.approvalPins)
        pin.expiresAt?.let { node.put("expires_at", it.toString()) }
        return node
    }

    private fun actionOf(node: JsonNode) =
        SystemActionPin(
            action = node.text("action"),
            grantId = node.uuid("grant_id"),
            grantRevision = node.revision("grant_revision"),
            expiresAt = node.get("expires_at")?.textValue()?.let(Instant::parse),
            approvalPins = node.text("approval_pins"),
        )

    private fun JsonNode.text(name: String): String = requireNotNull(get(name)?.textValue()) { "Pins lack $name" }

    private fun JsonNode.uuid(name: String): UUID = UUID.fromString(text(name))

    private fun JsonNode.revision(name: String): Long =
        requireNotNull(get(name)?.takeIf { it.isIntegralNumber }) { "Pins lack $name" }.longValue()

    private val ACTION_ORDER = compareBy<SystemActionPin>({ it.action }, { it.grantId })
}

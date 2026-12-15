package co.datapipelines.application.transition

import co.datapipelines.authorization.TransitionAction
import co.datapipelines.authorization.TransitionPins
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import java.time.Instant
import java.time.format.DateTimeParseException

/**
 * The closed v1 `target_pins_json` object (#1286 §A.1): exact keys per action, validated on write and on every read.
 * It holds identifiers and revisions only, never a credential or raw request input.
 */
internal object TransitionPinsCodec {
    private val mapper = ObjectMapper()
    private val nodes = JsonNodeFactory.instance

    private val COMMON = setOf(KEY_V, KEY_ACTION, KEY_CLIENT, KEY_SOURCE_ID, KEY_SOURCE_REVISION)
    private val LIST_KEYS = setOf(KEY_GRANTS, KEY_POLICIES, KEY_OPERATIONS)
    private val GRANTED_ACTIONS =
        setOf(TransitionAction.CONTEXT_SWITCH, TransitionAction.ACTING_START, TransitionAction.GRANT_REMOVAL)

    /** The keys each action carries beyond [COMMON]; every other key is refused. */
    val KEYS_BY_ACTION: Map<TransitionAction, Set<String>> =
        mapOf(
            TransitionAction.CONTEXT_SWITCH to setOf(KEY_TARGET_ID, KEY_TARGET_REVISION, KEY_GRANTS),
            TransitionAction.ACTING_START to setOf(KEY_TARGET_ID, KEY_TARGET_REVISION, KEY_GRANTS, KEY_DELEGATION, KEY_EXPIRES),
            TransitionAction.ACTING_END to emptySet(),
            TransitionAction.LOGOUT to emptySet(),
            TransitionAction.GRANT_REMOVAL to setOf(KEY_GRANTS),
            TransitionAction.AUTHORITY_INVALIDATION to setOf(KEY_TARGET_ID),
            TransitionAction.ACCESS_REDUCTION to setOf(KEY_TARGET_REVISION, KEY_GRANTS, KEY_POLICIES, KEY_OPERATIONS, KEY_APPROVAL),
        )

    /** Encodes [pins] for [action]; refuses a missing required or a present foreign value. */
    fun encode(
        action: TransitionAction,
        clientId: String,
        pins: TransitionPins,
    ): String {
        val allowed = KEYS_BY_ACTION.getValue(action)
        val present = presentKeys(pins)
        require(present.all { it in allowed }) { "Pins carry a key action ${action.wire} does not allow" }
        require(allowed.filter { it !in LIST_KEYS }.all { it in present }) { "Pins lack a key action ${action.wire} requires" }
        require(action !in GRANTED_ACTIONS || pins.grantPins.isNotEmpty()) { "Action ${action.wire} pins at least one grant" }
        require(!(action == TransitionAction.ACCESS_REDUCTION && pins.policyPins.isEmpty() && pins.operationPins.isEmpty())) {
            "A reduction pins at least one policy or operation"
        }
        val node =
            nodes.objectNode().apply {
                put(KEY_V, VERSION)
                put(KEY_ACTION, action.wire)
                put(KEY_CLIENT, clientId)
                put(KEY_SOURCE_ID, pins.sourceId)
                put(KEY_SOURCE_REVISION, pins.sourceRevision)
            }
        writeOptional(node, allowed, pins)
        return mapper.writeValueAsString(node)
    }

    /** Decodes a stored object for [action], refusing any key set other than the action's exact one. */
    fun decode(
        action: TransitionAction,
        clientId: String,
        json: String,
    ): TransitionPins {
        val node = mapper.readTree(json)
        require(node is ObjectNode) { "Pins must be an object" }
        val expected = COMMON + KEYS_BY_ACTION.getValue(action)
        val keys = node.fieldNames().asSequence().toSet()
        require(keys == expected) { "Pins key set does not match action ${action.wire}" }
        require(node.path(KEY_V).asInt() == VERSION && node.path(KEY_ACTION).asText() == action.wire) { "Pins version or action mismatch" }
        require(node.path(KEY_CLIENT).asText() == clientId) { "Pins client mismatch" }
        return TransitionPins(
            sourceId = node.path(KEY_SOURCE_ID).textValue() ?: throw IllegalArgumentException("source_id"),
            sourceRevision = node.path(KEY_SOURCE_REVISION).longValue(),
            targetId = node.get(KEY_TARGET_ID)?.textValue(),
            targetRevision = node.get(KEY_TARGET_REVISION)?.longValue(),
            grantPins = strings(node.get(KEY_GRANTS)),
            policyPins = strings(node.get(KEY_POLICIES)),
            operationPins = strings(node.get(KEY_OPERATIONS)),
            delegationId = node.get(KEY_DELEGATION)?.textValue(),
            approvalId = node.get(KEY_APPROVAL)?.textValue(),
            expiresAt = node.get(KEY_EXPIRES)?.textValue()?.let(::instant),
        )
    }

    private fun presentKeys(pins: TransitionPins): Set<String> =
        buildSet {
            if (pins.targetId != null) add(KEY_TARGET_ID)
            if (pins.targetRevision != null) add(KEY_TARGET_REVISION)
            if (pins.grantPins.isNotEmpty()) add(KEY_GRANTS)
            if (pins.policyPins.isNotEmpty()) add(KEY_POLICIES)
            if (pins.operationPins.isNotEmpty()) add(KEY_OPERATIONS)
            if (pins.delegationId != null) add(KEY_DELEGATION)
            if (pins.approvalId != null) add(KEY_APPROVAL)
            if (pins.expiresAt != null) add(KEY_EXPIRES)
        }

    /** A reduction may pin only policies or only operations, so an empty pin list is written when its key is allowed. */
    private fun writeOptional(
        node: ObjectNode,
        allowed: Set<String>,
        pins: TransitionPins,
    ) {
        pins.targetId?.let { node.put(KEY_TARGET_ID, it) }
        pins.targetRevision?.let { node.put(KEY_TARGET_REVISION, it) }
        listOf(KEY_GRANTS to pins.grantPins, KEY_POLICIES to pins.policyPins, KEY_OPERATIONS to pins.operationPins)
            .filter { (key, _) -> key in allowed }
            .forEach { (key, values) -> node.putArray(key).apply { values.sorted().forEach(::add) } }
        pins.delegationId?.let { node.put(KEY_DELEGATION, it) }
        pins.approvalId?.let { node.put(KEY_APPROVAL, it) }
        pins.expiresAt?.let { node.put(KEY_EXPIRES, it.toString()) }
    }

    private fun strings(node: JsonNode?): List<String> {
        if (node == null) return emptyList()
        require(node.isArray && node.all { it.isTextual }) { "Pin lists hold strings" }
        return node.map { it.textValue() }
    }

    private fun instant(text: String): Instant =
        try {
            Instant.parse(text)
        } catch (e: DateTimeParseException) {
            throw IllegalArgumentException("expires_at is not an instant", e)
        }

    const val VERSION = 1
    private const val KEY_V = "v"
    private const val KEY_ACTION = "action"
    private const val KEY_CLIENT = "client_id"
    private const val KEY_SOURCE_ID = "source_id"
    private const val KEY_SOURCE_REVISION = "source_revision"
    private const val KEY_TARGET_ID = "target_id"
    private const val KEY_TARGET_REVISION = "target_revision"
    private const val KEY_GRANTS = "grant_pins"
    private const val KEY_POLICIES = "policy_pins"
    private const val KEY_OPERATIONS = "operation_pins"
    private const val KEY_DELEGATION = "delegation_id"
    private const val KEY_APPROVAL = "approval_id"
    private const val KEY_EXPIRES = "expires_at"
}

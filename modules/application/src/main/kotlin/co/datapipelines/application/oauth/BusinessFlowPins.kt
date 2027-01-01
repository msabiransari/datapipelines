package co.datapipelines.application.oauth

import co.datapipelines.authorization.EntryPins
import co.datapipelines.authorization.LockedDelegationConsent
import co.datapipelines.authorization.RegistrySide
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import java.time.Instant
import java.util.UUID

/** The exact revisions of one selected Business authority; a later use must find every one of them unchanged. */
internal data class BusinessAuthorityPins(
    val admissionId: UUID,
    val admissionRevision: Long,
    val admissionScopeId: UUID,
    val admissionScopeRevision: Long,
    val clientRevision: Long,
    val assignmentId: UUID,
    val assignmentRevision: Long,
    val roleId: UUID,
    val roleVersion: Int,
    val roleGeneration: Long,
    val evictionGeneration: Long,
    val membershipId: UUID?,
    val membershipRevision: Long?,
)

/**
 * Everything a Business attempt, code, session or grant stays pinned to beyond its own columns (#1239 §A.2), stored as
 * `pins_json`. A service pins its mapping and key; a person pins the entry and link they signed in through and the end of the
 * eligibility interval that admitted them. It holds identifiers, revisions and instants, never a credential.
 */
internal data class BusinessFlowPins(
    val entry: EntryPins? = null,
    val linkRevision: Long? = null,
    val authority: BusinessAuthorityPins? = null,
    val eligibleUntil: Instant? = null,
    val serviceMappingRevision: Long? = null,
    val clientKeyRevision: Long? = null,
    /** Of a session, whose row has no column for it. */
    val authorizationEpoch: Long? = null,
    /** The whole confirmation behind a subject token and what is exchanged from it. */
    val delegation: LockedDelegationConsent? = null,
)

/** The closed v1 JSON form of [BusinessFlowPins]; an unknown version or field is refused on every read. */
internal object BusinessFlowPinsCodec {
    private const val VERSION = 1
    private val mapper = ObjectMapper()
    private val nodes = JsonNodeFactory.instance
    private val KEYS =
        setOf(
            "v",
            "entry",
            "link_revision",
            "authority",
            "eligible_until",
            "service_mapping_revision",
            "client_key_revision",
            "authorization_epoch",
            "delegation",
        )

    fun encode(pins: BusinessFlowPins): String {
        val root = nodes.objectNode().put("v", VERSION)
        pins.entry?.let { root.set<JsonNode>("entry", PinsJson.entryNode(it)) }
        pins.linkRevision?.let { root.put("link_revision", it) }
        pins.authority?.let { root.set<JsonNode>("authority", authorityNode(it)) }
        pins.eligibleUntil?.let { root.put("eligible_until", it.toString()) }
        pins.serviceMappingRevision?.let { root.put("service_mapping_revision", it) }
        pins.clientKeyRevision?.let { root.put("client_key_revision", it) }
        pins.authorizationEpoch?.let { root.put("authorization_epoch", it) }
        pins.delegation?.let { root.set<JsonNode>("delegation", BusinessConsentJson.node(it)) }
        return mapper.writeValueAsString(root)
    }

    fun decode(json: String): BusinessFlowPins {
        val root = mapper.readTree(json)
        require(root is ObjectNode && root.path("v").asInt() == VERSION) { "Unsupported pins version" }
        require(root.fieldNames().asSequence().all { it in KEYS }) { "Pins carry an unknown field" }
        return BusinessFlowPins(
            entry = root.get("entry")?.let { PinsJson.entryOf(RegistrySide.BUSINESS, it) },
            linkRevision = root.revisionOrNull("link_revision"),
            authority = root.get("authority")?.let(::authorityOf),
            eligibleUntil = root.get("eligible_until")?.let { Instant.parse(root.text("eligible_until")) },
            serviceMappingRevision = root.revisionOrNull("service_mapping_revision"),
            clientKeyRevision = root.revisionOrNull("client_key_revision"),
            authorizationEpoch = root.revisionOrNull("authorization_epoch"),
            delegation = root.get("delegation")?.let(BusinessConsentJson::of),
        )
    }

    private fun authorityNode(pins: BusinessAuthorityPins): ObjectNode {
        val node =
            nodes
                .objectNode()
                .put("admission_id", pins.admissionId.toString())
                .put("admission_revision", pins.admissionRevision)
                .put("admission_scope_id", pins.admissionScopeId.toString())
                .put("admission_scope_revision", pins.admissionScopeRevision)
                .put("client_revision", pins.clientRevision)
                .put("assignment_id", pins.assignmentId.toString())
                .put("assignment_revision", pins.assignmentRevision)
                .put("role_id", pins.roleId.toString())
                .put("role_version", pins.roleVersion)
                .put("role_generation", pins.roleGeneration)
                .put("eviction_generation", pins.evictionGeneration)
        pins.membershipId?.let { node.put("membership_id", it.toString()) }
        pins.membershipRevision?.let { node.put("membership_revision", it) }
        return node
    }

    private fun authorityOf(node: JsonNode) =
        BusinessAuthorityPins(
            admissionId = node.uuid("admission_id"),
            admissionRevision = node.revision("admission_revision"),
            admissionScopeId = node.uuid("admission_scope_id"),
            admissionScopeRevision = node.revision("admission_scope_revision"),
            clientRevision = node.revision("client_revision"),
            assignmentId = node.uuid("assignment_id"),
            assignmentRevision = node.revision("assignment_revision"),
            roleId = node.uuid("role_id"),
            roleVersion = Math.toIntExact(node.revision("role_version")),
            roleGeneration = node.revision("role_generation"),
            evictionGeneration = node.revision("eviction_generation"),
            membershipId = if (node.has("membership_id")) node.uuid("membership_id") else null,
            membershipRevision = node.revisionOrNull("membership_revision"),
        )

    private fun JsonNode.revisionOrNull(name: String): Long? = if (has(name)) revision(name) else null
}

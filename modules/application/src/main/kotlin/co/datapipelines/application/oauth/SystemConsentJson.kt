package co.datapipelines.application.oauth

import co.datapipelines.authorization.LockedSystemConsent
import co.datapipelines.authorization.SystemDelegationParty
import co.datapipelines.authorization.SystemDelegationSelectors
import co.datapipelines.authorization.SystemSubject
import co.datapipelines.authorization.WriteChannel
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import java.time.Instant

/**
 * The closed JSON form of a member's confirmation inside the pins of a code or grant (#1239 §A.2). The whole reviewed tuple
 * is kept, so the confirmation as it stands now is compared with all of it and never with a part.
 */
internal object SystemConsentJson {
    private val mapper = ObjectMapper()
    private val nodes = JsonNodeFactory.instance
    private const val FACTOR_EPOCH = "factor_epoch"
    private const val REVOCATION_EPOCH = "revocation_epoch"

    /** The keys of a confirmation besides the sign-in's account, which is exactly one of the two keys above. */
    private val CONSENT_KEYS =
        setOf(
            "authorization_id",
            "authorization_revision",
            "family_id",
            "member_id",
            "ceremony_id",
            "selectors",
            "audience",
            "origin_authority_id",
            "origin_authority_revision",
            "origin",
            "backend",
            "backend_key_revision",
            "expires_at",
        )
    private val SELECTOR_KEYS =
        setOf("workspace_id", "backend_id", "kid", "resource_id", "operation_id", "version", "channel", "action")
    private val PARTY_KEYS = setOf("client_id", "incarnation", "admission_id", "admission_revision", "action")

    /** The form an attempt stores its selectors in. */
    fun selectors(selectors: SystemDelegationSelectors): String = mapper.writeValueAsString(selectorNode(selectors))

    fun node(consent: LockedSystemConsent): ObjectNode {
        val node =
            nodes
                .objectNode()
                .put("authorization_id", consent.authorizationId.toString())
                .put("authorization_revision", consent.authorizationRevision)
                .put("family_id", consent.familyId.toString())
                .put("member_id", consent.member.userId.toString())
                .put("ceremony_id", consent.member.ceremonyId.toString())
                .put("audience", consent.audience)
                .put("origin_authority_id", consent.originAuthorityId.toString())
                .put("origin_authority_revision", consent.originAuthorityRevision)
                .put("backend_key_revision", consent.backendKeyRevision)
                .put("expires_at", consent.expiresAt.toString())
        consent.member.factorEpoch?.let { node.put(FACTOR_EPOCH, it) }
        consent.member.revocationEpoch?.let { node.put(REVOCATION_EPOCH, it) }
        node.set<JsonNode>("selectors", selectorNode(consent.selectors))
        node.set<JsonNode>("origin", partyNode(consent.origin))
        node.set<JsonNode>("backend", partyNode(consent.backend))
        return node
    }

    fun of(node: JsonNode): LockedSystemConsent {
        val account = if (node.has(FACTOR_EPOCH)) FACTOR_EPOCH else REVOCATION_EPOCH
        node.requireClosed(CONSENT_KEYS + account)
        return LockedSystemConsent(
            authorizationId = node.uuid("authorization_id"),
            authorizationRevision = node.revision("authorization_revision"),
            familyId = node.uuid("family_id"),
            member = memberOf(node, account),
            selectors = selectorsOf(node.path("selectors")),
            audience = node.text("audience"),
            originAuthorityId = node.uuid("origin_authority_id"),
            originAuthorityRevision = node.revision("origin_authority_revision"),
            origin = partyOf(node.path("origin")),
            backend = partyOf(node.path("backend")),
            backendKeyRevision = node.revision("backend_key_revision"),
            expiresAt = Instant.parse(node.text("expires_at")),
        )
    }

    private fun selectorNode(selectors: SystemDelegationSelectors): ObjectNode =
        nodes
            .objectNode()
            .put("workspace_id", selectors.workspaceId.toString())
            .put("backend_id", selectors.backendId.toString())
            .put("kid", selectors.kid)
            .put("resource_id", selectors.resourceId.toString())
            .put("operation_id", selectors.operationId)
            .put("version", selectors.version)
            .put("channel", selectors.channel.wire)
            .put("action", selectors.action)

    private fun selectorsOf(node: JsonNode): SystemDelegationSelectors {
        node.requireClosed(SELECTOR_KEYS)
        return SystemDelegationSelectors(
            workspaceId = node.uuid("workspace_id"),
            backendId = node.uuid("backend_id"),
            kid = node.text("kid"),
            resourceId = node.uuid("resource_id"),
            operationId = node.text("operation_id"),
            version = node.count("version"),
            channel = WriteChannel.fromWire(node.text("channel")),
            action = node.text("action"),
        )
    }

    private fun partyNode(party: SystemDelegationParty): ObjectNode {
        val node =
            nodes
                .objectNode()
                .put("client_id", party.clientId.toString())
                .put("incarnation", party.incarnation)
                .put("admission_id", party.admissionId.toString())
                .put("admission_revision", party.admissionRevision)
        node.set<JsonNode>("action", SystemFlowPinsCodec.actionNode(party.action))
        return node
    }

    private fun partyOf(node: JsonNode): SystemDelegationParty {
        node.requireClosed(PARTY_KEYS)
        return SystemDelegationParty(
            clientId = node.uuid("client_id"),
            incarnation = node.revision("incarnation"),
            admissionId = node.uuid("admission_id"),
            admissionRevision = node.revision("admission_revision"),
            action = SystemFlowPinsCodec.actionOf(node.path("action")),
        )
    }

    private fun JsonNode.count(name: String): Int = Math.toIntExact(revision(name))

    private fun memberOf(
        node: JsonNode,
        account: String,
    ): SystemSubject.Member {
        val epoch = node.count(account)
        val verified = account == FACTOR_EPOCH
        return SystemSubject.Member(
            node.uuid("member_id"),
            node.uuid("ceremony_id"),
            factorEpoch = epoch.takeIf { verified },
            revocationEpoch = epoch.takeUnless { verified },
        )
    }

    private fun JsonNode.requireClosed(keys: Set<String>) {
        require(isObject && fieldNames().asSequence().toSet() == keys) { "A pinned confirmation is complete and closed" }
    }
}

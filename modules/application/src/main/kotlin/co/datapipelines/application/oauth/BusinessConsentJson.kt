package co.datapipelines.application.oauth

import co.datapipelines.authorization.DelegatedOperation
import co.datapipelines.authorization.LockedDelegationConsent
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import java.time.Instant

/**
 * The closed JSON form of a person's confirmation inside the pins of a grant (#1239 §A.2). It is kept whole, so the
 * confirmation as it stands now is compared with all of it and never with a part.
 */
internal object BusinessConsentJson {
    private val CONSENT_KEYS =
        setOf(
            "authorization_id",
            "authorization_revision",
            "principal_id",
            "sid",
            "session_revision",
            "context_revision",
            "client_id",
            "assignment_id",
            "assignment_revision",
            "delegation_client_id",
            "owner_epoch",
            "enable_epoch",
            "delegation_key_id",
            "operation_grant_id",
            "operation_grant_revision",
            "target_audience",
            "operation",
            "generation",
            "expires_at",
        )
    private val OPERATION_KEYS = setOf("operation_id", "version", "channel", "action", "resource_id")

    fun node(consent: LockedDelegationConsent): ObjectNode {
        val node =
            JsonNodeFactory.instance
                .objectNode()
                .put("authorization_id", consent.authorizationId.toString())
                .put("authorization_revision", consent.authorizationRevision)
                .put("principal_id", consent.principalId.toString())
                .put("sid", consent.sid.toString())
                .put("session_revision", consent.sessionRevision)
                .put("context_revision", consent.contextRevision)
                .put("client_id", consent.clientId.toString())
                .put("assignment_id", consent.assignmentId.toString())
                .put("assignment_revision", consent.assignmentRevision)
                .put("delegation_client_id", consent.delegationClientId.toString())
                .put("owner_epoch", consent.ownerEpoch)
                .put("enable_epoch", consent.enableEpoch)
                .put("delegation_key_id", consent.delegationKeyId.toString())
                .put("operation_grant_id", consent.operationGrantId.toString())
                .put("operation_grant_revision", consent.operationGrantRevision)
                .put("target_audience", consent.targetAudience)
                .put("generation", consent.generation)
                .put("expires_at", consent.expiresAt.toString())
        node
            .putObject("operation")
            .put("operation_id", consent.operation.operationId)
            .put("version", consent.operation.version)
            .put("channel", consent.operation.channel)
            .put("action", consent.operation.action)
            .put("resource_id", consent.operation.resourceId)
        return node
    }

    fun of(node: JsonNode): LockedDelegationConsent {
        node.requireClosed(CONSENT_KEYS)
        return LockedDelegationConsent(
            authorizationId = node.uuid("authorization_id"),
            authorizationRevision = node.revision("authorization_revision"),
            principalId = node.uuid("principal_id"),
            sid = node.uuid("sid"),
            sessionRevision = node.revision("session_revision"),
            contextRevision = node.revision("context_revision"),
            clientId = node.uuid("client_id"),
            assignmentId = node.uuid("assignment_id"),
            assignmentRevision = node.revision("assignment_revision"),
            delegationClientId = node.uuid("delegation_client_id"),
            ownerEpoch = node.revision("owner_epoch"),
            enableEpoch = node.revision("enable_epoch"),
            delegationKeyId = node.uuid("delegation_key_id"),
            operationGrantId = node.uuid("operation_grant_id"),
            operationGrantRevision = node.revision("operation_grant_revision"),
            targetAudience = node.text("target_audience"),
            operation = operationOf(node.path("operation")),
            generation = node.revision("generation"),
            expiresAt = Instant.parse(node.text("expires_at")),
        )
    }

    private fun operationOf(node: JsonNode): DelegatedOperation {
        node.requireClosed(OPERATION_KEYS)
        return DelegatedOperation(
            operationId = node.text("operation_id"),
            version = Math.toIntExact(node.revision("version")),
            channel = node.text("channel"),
            action = node.text("action"),
            resourceId = node.text("resource_id"),
        )
    }

    private fun JsonNode.requireClosed(keys: Set<String>) {
        require(isObject && fieldNames().asSequence().toSet() == keys) { "A pinned confirmation is complete and closed" }
    }
}

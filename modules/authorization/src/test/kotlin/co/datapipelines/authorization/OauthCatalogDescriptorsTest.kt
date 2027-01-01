package co.datapipelines.authorization

import com.fasterxml.jackson.databind.JsonNode
import com.networknt.schema.SchemaRegistry
import com.networknt.schema.SpecificationVersion
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The OAuth protocol rows of both catalogs: who calls them, whether a retry is safe, and which wire forms are closed. */
class OauthCatalogDescriptorsTest {
    private val catalogs = listOf("standalone.json", "business.json")

    @Test
    fun `the packaged catalogs hold the counted operations the README names`() {
        assertEquals(listOf(27, 88), catalogs.map { ContractJson.fixture(it).path("operations").size() })
        val readme = requireNotNull(ContractJson.resource("README.md"))
        assertTrue(readme.contains("`standalone.json` has 27 operations and `business.json` has 88."), "README counts")
    }

    @Test
    fun `discovery and key documents are anonymous reads of their own resource`() {
        val expected =
            mapOf(
                "oauth.discovery" to listOf("/.well-known/oauth-authorization-server", "dp.oauth.issuer", ISSUER),
                "system.resource.metadata" to
                    listOf("/.well-known/oauth-protected-resource/api/system/v1/", "dp.system.api", "$ISSUER/api/system/v1/"),
                "system.resource.keys" to listOf("/.well-known/system-jwks.json", "dp.system.api", ISSUER),
            )
        for (catalog in catalogs) {
            for ((id, row) in expected) {
                val node = operation(catalog, id)
                assertEquals(row, listOf("route", "resource_id", "audience").map { node.path(it).asText() }, "$catalog $id")
                assertEquals(listOf("anonymous"), node.path("caller_kinds").map(JsonNode::asText), "$catalog $id")
                assertEquals(
                    listOf("GET", "protocol", "setup", "none", "discovery", "none", "read", "read"),
                    listOf("method", "purpose", "policy_kind", "scope", "pre_role", "internal_edge", "access", "retry")
                        .map { node.path(it).asText() },
                    "$catalog $id",
                )
            }
        }
    }

    @Test
    fun `authorize token and revoke name their callers access and retry`() {
        val expected =
            mapOf(
                "oauth.authorize" to Triple(listOf("human"), "read", "read"),
                "oauth.token" to Triple(listOf("human", "service", "delegated"), "write", "never"),
                "oauth.revoke" to Triple(listOf("human", "service", "delegated"), "write", "idempotent"),
            )
        for (catalog in catalogs) {
            for ((id, row) in expected) {
                val node = operation(catalog, id)
                val actual =
                    Triple(node.path("caller_kinds").map(JsonNode::asText), node.path("access").asText(), node.path("retry").asText())
                assertEquals(row, actual, "$catalog $id")
            }
        }
    }

    @Test
    fun `ordinary and pickup forms are closed and cannot stand in for each other`() {
        for (catalog in catalogs) {
            assertForms(catalog, "oauth.authorize", ordinary = ORDINARY_QUERY, pickup = PICKUP_QUERY)
            assertForms(catalog, "oauth.token", ordinary = ORDINARY_REDEMPTION, pickup = PICKUP_REDEMPTION)
            assertEquals(true, accepts(catalog, "oauth.authorize", emptyMap()), "$catalog queryless resume")
            assertEquals(true, accepts(catalog, "oauth.revoke", mapOf("token" to "t", "client_id" to "web")), "$catalog revoke")
            assertEquals(false, accepts(catalog, "oauth.revoke", PICKUP_REDEMPTION), "$catalog pickup at revoke")
        }
    }

    private fun assertForms(
        catalog: String,
        operation: String,
        ordinary: Map<String, String>,
        pickup: Map<String, String>,
    ) {
        assertEquals(true, accepts(catalog, operation, ordinary), "$catalog $operation ordinary")
        assertEquals(true, accepts(catalog, operation, pickup), "$catalog $operation pickup")
        for (field in pickup.keys) {
            val short = pickup - field
            // Without its purpose a redemption is the ordinary form; every other omission is refused.
            val stillOrdinary = short == ordinary
            assertEquals(stillOrdinary, accepts(catalog, operation, short), "$catalog $operation pickup without $field")
        }
        assertEquals(false, accepts(catalog, operation, pickup + ("extra" to "x")), "$catalog $operation pickup with an extra field")
        assertEquals(false, accepts(catalog, operation, ordinary + ("backend_id" to UUID)), "$catalog $operation ordinary with a selector")
        assertEquals(false, accepts(catalog, operation, pickup + ("purpose" to "other")), "$catalog $operation purpose")
    }

    private fun accepts(
        catalog: String,
        operation: String,
        fields: Map<String, String>,
    ): Boolean {
        val schema = operation(catalog, operation).path("input_schema")
        return REGISTRY.getSchema(schema).validate(ContractJson.mapper.valueToTree<JsonNode>(fields)).isEmpty()
    }

    private fun operation(
        catalog: String,
        id: String,
    ): JsonNode = ContractJson.fixture(catalog).path("operations").single { it.path("operation_id").asText() == id }

    private companion object {
        const val ISSUER = "https://auth.example.test"
        const val UUID = "00000000-0000-4000-8000-000000000001"
        val REGISTRY: SchemaRegistry = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
        val DIGEST = "a".repeat(43)

        val ORDINARY_QUERY =
            mapOf(
                "response_type" to "code",
                "client_id" to "web",
                "redirect_uri" to "https://app.example.test/callback",
                "state" to "s",
                "code_challenge_method" to "S256",
                "code_challenge" to DIGEST,
                "resource" to "$ISSUER/api/system/v1/",
            )
        val PICKUP_QUERY =
            ORDINARY_QUERY +
                mapOf(
                    "purpose" to "system_delegation_pickup",
                    "workspace_id" to UUID,
                    "backend_id" to UUID,
                    "kid" to "key-1",
                    "resource_id" to UUID,
                    "operation_id" to "record.read",
                    "version" to "1",
                    "channel" to "rest",
                    "action" to "record.read",
                )
        val ORDINARY_REDEMPTION =
            mapOf(
                "grant_type" to "authorization_code",
                "code" to DIGEST,
                "client_id" to "web",
                "redirect_uri" to "https://app.example.test/callback",
                "resource" to "$ISSUER/api/system/v1/",
                "code_verifier" to DIGEST,
            )
        val PICKUP_REDEMPTION = ORDINARY_REDEMPTION + ("purpose" to "system_delegation_pickup")
    }
}

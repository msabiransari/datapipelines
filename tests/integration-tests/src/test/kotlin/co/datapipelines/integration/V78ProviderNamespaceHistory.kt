package co.datapipelines.integration

import co.datapipelines.auth.AuthProviderNamespaceRow
import co.datapipelines.auth.AuthProviderRow
import co.datapipelines.auth.ProviderNamespaceBackfill
import co.datapipelines.auth.ProviderNamespaceBackfillHistory
import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.jdbc.core.JdbcTemplate
import java.sql.ResultSet
import java.util.UUID

/** The two backfill operations that read or write columns that changed after the V78 checkpoint. */
internal class V78ProviderNamespaceHistory(
    private val jdbc: JdbcTemplate,
    private val mapper: ObjectMapper,
) : ProviderNamespaceBackfillHistory {
    override fun findProvidersWithoutNamespace(): List<AuthProviderRow> =
        jdbc.query(
            """
            SELECT p.*
              FROM public.auth_providers p
             WHERE NOT EXISTS (
                 SELECT 1 FROM public.auth_provider_namespaces n
                  WHERE n.provider_id = p.id AND n.provider_revision = p.revision
             )
             ORDER BY p.created_at, p.id
            """.trimIndent(),
        ) { row, _ -> provider(row) }

    override fun recordNamespaceBackfill(row: AuthProviderNamespaceRow) {
        jdbc.update(
            """
            INSERT INTO public.auth_registry_audit (
                id, correlation_id, provider_id, action, outcome, reason_code, before_revision, after_revision, details_json
            ) VALUES (gen_random_uuid(), gen_random_uuid(), ?, ?, 'ALLOWED', 'namespace_backfilled', ?, ?, ?::jsonb)
            """.trimIndent(),
            row.providerId,
            ProviderNamespaceBackfill.ACTION,
            row.providerRevision,
            row.providerRevision,
            mapper.writeValueAsString(mapOf("namespace_kind" to row.namespaceKind.wire, "namespace_state" to row.state)),
        )
    }

    private fun provider(row: ResultSet): AuthProviderRow =
        AuthProviderRow(
            id = row.getObject("id", UUID::class.java),
            registrationId = row.getString("registration_id"),
            protocol = row.getString("protocol"),
            state = row.getString("state"),
            systemEnabled = row.getBoolean("system_enabled"),
            displayName = row.getString("display_name"),
            issuerUri = row.getString("issuer_uri"),
            discoveryUri = row.getString("discovery_uri"),
            jwksUri = row.getString("jwks_uri"),
            authorizationUri = row.getString("authorization_uri"),
            tokenUri = row.getString("token_uri"),
            userInfoUri = row.getString("user_info_uri"),
            userNameAttribute = row.getString("user_name_attribute"),
            emailsUri = row.getString("emails_uri"),
            scopes = strings(row, "scopes_json"),
            pictureHosts = strings(row, "picture_hosts_json"),
            trustEmailWithoutVerifiedClaim = row.getBoolean("trust_email_without_verified_claim"),
            approvedRedirects = strings(row, "approved_redirects_json"),
            approvedOrigins = strings(row, "approved_origins_json"),
            callbackUri = row.getString("callback_uri"),
            clientId = row.getString("client_id"),
            credentialRef = row.getString("credential_ref"),
            credentialVersion = row.getInt("credential_version"),
            clientSecretSealed = row.getBytes("client_secret_sealed"),
            encryptionKeyVersion = (row.getObject("encryption_key_version") as? Number)?.toInt(),
            ownerId = row.getString("owner_id"),
            currentVersion = row.getLong("current_version"),
            revision = row.getLong("revision"),
            trustRevision = row.getLong("revision"),
            metadataExpiresAt = row.getTimestamp("metadata_expires_at")?.toInstant(),
            revokedAt = row.getTimestamp("revoked_at")?.toInstant(),
            createdAt = row.getTimestamp("created_at").toInstant(),
            updatedAt = row.getTimestamp("updated_at").toInstant(),
        )

    private fun strings(
        row: ResultSet,
        column: String,
    ): List<String> = mapper.readValue(row.getString(column), STRINGS)

    private companion object {
        val STRINGS = object : TypeReference<List<String>>() {}
    }
}

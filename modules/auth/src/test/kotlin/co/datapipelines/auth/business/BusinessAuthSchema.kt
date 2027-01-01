package co.datapipelines.auth.business

import co.datapipelines.auth.MetadataLogins
import co.datapipelines.auth.RepoFiles
import co.datapipelines.auth.SharedPostgres
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/**
 * A migrated scratch database with the public and the Business schema, one verified OIDC provider and a READY login
 * directory, for the repository suites of this package (#1292, #1337). The two logins are the shipped ones.
 */
internal class BusinessAuthSchema private constructor(
    val migrator: JdbcTemplate,
    val runtime: JdbcTemplate,
) {
    companion object {
        const val ISSUER = "https://idp.example"
        val PROVIDER: UUID = UUID.fromString("00000000-0000-4000-8000-00000000a001")
        private const val RESOURCES = "modules/app/src/main/resources/db"
        private val BUSINESS_MIGRATIONS =
            listOf(
                "V1__business_metadata.sql",
                "V2__business_provider_registry.sql",
                "V3__business_shared_login_directory.sql",
                "V4__business_client_entries.sql",
                "V5__tenant_role_cardinality.sql",
                "R__tenant_role_cardinality_downgrade_barrier.sql",
                "V6__assignment_restore_obligations.sql",
                "R__assignment_restore_downgrade_barrier.sql",
                "V7__oauth_grants.sql",
            )

        fun create(database: String): BusinessAuthSchema {
            val scratch = SharedPostgres.scratchDatabase(database)
            MetadataLogins.provision(scratch.jdbcUrl, scratch.username, scratch.password)
            val migrator = JdbcTemplate(DriverManagerDataSource(scratch.jdbcUrl, MetadataLogins.MIGRATOR, scratch.password))
            val runtime = JdbcTemplate(DriverManagerDataSource(scratch.jdbcUrl, MetadataLogins.RUNTIME, scratch.password))
            migrator.execute("CREATE SCHEMA IF NOT EXISTS business_auth")
            val business = BUSINESS_MIGRATIONS.map { "$RESOURCES/business-auth/$it" }
            RepoFiles.MIGRATION_PATHS.forEach { migrator.execute(MetadataLogins.migration(RepoFiles.read(it))) }
            val transactions = TransactionTemplate(DataSourceTransactionManager(requireNotNull(migrator.dataSource)))
            business.forEach { path ->
                transactions.executeWithoutResult { migrator.execute(MetadataLogins.migration(RepoFiles.read(path))) }
            }
            migrator.execute(SEED_PROVIDER)
            migrator.execute(RepoFiles.read("$RESOURCES/reconciliation/V78__shared_login_directory_reconcile.sql"))
            return BusinessAuthSchema(migrator, runtime)
        }

        private val SEED_PROVIDER =
            """
            INSERT INTO public.auth_providers (
                id, registration_id, protocol, state, system_enabled, display_name,
                issuer_uri, discovery_uri, jwks_uri, authorization_uri, token_uri,
                callback_uri, client_id, credential_ref, owner_id
            ) VALUES (
                '$PROVIDER', 'idp-example', 'oidc', 'ACTIVE', FALSE, 'Example IdP',
                '$ISSUER', '$ISSUER/.well-known/openid-configuration',
                '$ISSUER/jwks', '$ISSUER/authorize', '$ISSUER/token',
                'https://app.example/login/oauth2/code/idp-example', 'cid-example',
                'sealed:provider:example:v1', 'test-seed'
            );
            INSERT INTO public.auth_provider_namespaces (
                provider_id, provider_revision, namespace_kind, namespace_value, subject_rule_id, evidence_revision, state
            ) VALUES (
                '$PROVIDER', 1, 'oidc_issuer', '$ISSUER', 'oidc:sub:v1', 'oidc:oidc:sub:v1:rev:1', 'VERIFIED'
            );
            """.trimIndent()
    }
}

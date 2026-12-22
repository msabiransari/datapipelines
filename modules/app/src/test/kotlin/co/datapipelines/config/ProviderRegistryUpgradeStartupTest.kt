package co.datapipelines.config

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.MetadataLogins
import co.datapipelines.OidcDiscoveryStub
import co.datapipelines.SharedPostgres
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.dao.DataAccessException
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.util.UUID

/**
 * The upgrade of an installation that predates the provider registry (#1293 round 5, U1 to U5; R5-D9; #1337, U6 to U8): public history at
 * V76 and Business history at V1, with one principal, one client, one admission and one identity link for issuer X.
 * The real start-up path runs; with Business enabled the one-time configuration import commits after the public migration
 * and before the Business migration, so Business V2's issuer backfill finds the configured provider.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class ProviderRegistryUpgradeStartupTest {
    private val postgres get() = SharedPostgres.postgres
    private val stub = OidcDiscoveryStub()
    private val issuerX get() = stub.issuerFor(PROVIDER_X)
    private lateinit var upgraded: String

    @AfterAll
    fun stopStub() = stub.close()

    @Test
    @Order(1)
    fun `U1 - Business enabled on a V76 and V1 installation imports X first and binds the link to it`() {
        upgraded = prepared("provider_upgrade_u1", listOf(issuerX))
        val before = seededCounts(upgraded)

        boot(upgraded, business = true)

        val owner = owner(upgraded)
        val provider = owner.queryForObject("SELECT id FROM public.auth_providers WHERE issuer_uri = ?", UUID::class.java, issuerX)
        owner.queryForObject("SELECT provider_id FROM business_auth.identity_links WHERE subject = 'sub-x'", UUID::class.java) shouldBe
            provider
        // #1337 V78 + Business V3: verified namespace persisted before V2; legacy Business link individually QUARANTINED
        // without email; readiness finalized READY with unchanged legacy counts.
        owner.queryForObject(
            "SELECT state FROM public.auth_provider_namespaces WHERE provider_id = ? AND provider_revision = 1",
            String::class.java,
            provider,
        ) shouldBe "VERIFIED"
        owner.queryForObject(
            "SELECT status FROM business_auth.identity_links WHERE subject = 'sub-x'",
            String::class.java,
        ) shouldBe "QUARANTINED"
        owner.queryForObject(
            "SELECT state || ':' || (identity_id IS NULL) FROM public.auth_identity_bindings WHERE subject = 'sub-x'",
            String::class.java,
        ) shouldBe "QUARANTINED:true"
        owner.queryForObject(
            "SELECT phase || ':' || quarantined_count FROM public.auth_directory_readiness WHERE singleton_key = 1",
            String::class.java,
        ) shouldBe "READY:1"
        businessVersions(upgraded) shouldContain "2"
        businessVersions(upgraded) shouldContain "3"
        seededCounts(upgraded) shouldBe before
        count(owner, "public.auth_providers") shouldBe 1L
        count(owner, "public.auth_registry_audit WHERE action = 'provider.config_import'") shouldBe 1L
    }

    @Test
    @Order(2)
    fun `U2 - a second link whose issuer Y is not configured stops the Business migration and leaves V1`() {
        val url = prepared("provider_upgrade_u2", listOf(issuerX, stub.issuerFor("corp-y")))

        val failure = shouldThrow<Exception> { boot(url, business = true) }

        generateSequence<Throwable>(failure) { it.cause }.joinToString(" | ") { it.message.orEmpty() } shouldContain
            "no matching OIDC provider"
        owner(url).queryForList(
            "SELECT coalesce(version, '') FROM business_auth.flyway_schema_history",
            String::class.java,
        ) shouldNotContain "2"
        owner(url).queryForList(
            "SELECT column_name FROM information_schema.columns " +
                "WHERE table_schema = 'business_auth' AND table_name = 'identity_links'",
            String::class.java,
        ) shouldNotContain "provider_id"
        publicVersions(url) shouldContain "77"
        publicVersions(url) shouldContain "78"
        // #1337: a second connection sees public readiness HELD while Business V2/V3 did not complete.
        owner(url).queryForObject(
            "SELECT phase FROM public.auth_directory_readiness WHERE singleton_key = 1",
            String::class.java,
        ) shouldBe "HELD"
    }

    @Test
    @Order(3)
    fun `U3 - the owner cannot insert a second OIDC provider for issuer X`() {
        val failure =
            shouldThrow<DuplicateKeyException> {
                owner(upgraded).update(
                    """
                    INSERT INTO public.auth_providers (
                        id, registration_id, protocol, state, system_enabled, display_name, issuer_uri, discovery_uri, jwks_uri,
                        callback_uri, client_id, credential_ref, credential_version, owner_id, current_version, revision,
                        metadata_expires_at, created_at, updated_at
                    ) VALUES (gen_random_uuid(), 'corp-x-again', 'oidc', 'ACTIVE', TRUE, 'Again', ?, ?, ?,
                              'http://localhost:8080/login/oauth2/code/corp-x-again', 'c', 'r', 1, 'system', 1, 1,
                              NOW() + INTERVAL '1 hour', NOW(), NOW())
                    """.trimIndent(),
                    issuerX,
                    "$issuerX/.well-known/openid-configuration",
                    "$issuerX/protocol/openid-connect/certs",
                )
            }
        failure.message.orEmpty() shouldContain "uq_auth_providers_oidc_issuer"
    }

    @Test
    @Order(4)
    fun `U4 - the runtime role holds exactly the registry grants and can create no table`() {
        val owner = owner(upgraded)
        val readWrite = BUSINESS_TABLES.map { "business_auth.$it" } + PUBLIC_READ_WRITE.map { "public.$it" }
        val readOnly = PUBLIC_READ_ONLY.map { "public.$it" }
        (readWrite + APPEND_ONLY.map { "public.$it" } + readOnly).forEach { table ->
            val expected =
                when (table) {
                    in readOnly -> listOf("SELECT")
                    in readWrite -> listOf("INSERT", "SELECT", "UPDATE")
                    else -> listOf("INSERT", "SELECT")
                }
            privileges(owner, table) shouldContainExactly expected
        }
        val runtime = JdbcTemplate(DriverManagerDataSource(upgraded, MetadataLogins.RUNTIME, postgres.password))
        shouldThrow<DataAccessException> { runtime.update("UPDATE public.auth_directory_readiness SET phase = 'HELD'") }
        listOf("public", "business_auth").forEach { schema ->
            shouldThrow<DataAccessException> { runtime.execute("CREATE TABLE $schema.u4_refused (id INT)") }
        }
    }

    @Test
    @Order(5)
    fun `U5 - Business off first records the import, then enabling it migrates V1 and V2 with the provider unchanged`() {
        val url = SharedPostgres.scratchDatabase("provider_upgrade_u5")
        MetadataLogins.provision(url, postgres.username, postgres.password)
        flyway(url).target("76").load().migrate()

        boot(url, business = false)

        val owner = owner(url)
        publicVersions(url) shouldContain "77"
        publicVersions(url) shouldContain "78"
        owner.queryForObject("SELECT phase FROM public.auth_directory_readiness WHERE singleton_key = 1", String::class.java) shouldBe
            "READY"
        owner.queryForObject("SELECT to_regclass('business_auth.provider_bindings')::text", String::class.java) shouldBe null
        owner.queryForObject(
            "SELECT count(*) FROM public.auth_registry_state WHERE initialized AND config_import_digest IS NOT NULL",
            Long::class.java,
        ) shouldBe 1L
        val providers = count(owner, "public.auth_providers")
        val providerIdBefore = owner.queryForObject("SELECT id FROM public.auth_providers WHERE issuer_uri = ?", UUID::class.java, issuerX)

        boot(url, business = true)

        businessVersions(url) shouldContainExactly listOf("1", "2", "3")
        count(owner, "public.auth_providers") shouldBe providers
        owner.queryForObject("SELECT id FROM public.auth_providers WHERE issuer_uri = ?", UUID::class.java, issuerX) shouldBe
            providerIdBefore
        count(owner, "public.auth_registry_audit WHERE action = 'provider.config_import'") shouldBe 1L
        owner.queryForObject("SELECT phase FROM public.auth_directory_readiness WHERE singleton_key = 1", String::class.java) shouldBe
            "READY"
    }

    @Test
    @Order(6)
    fun `U6 - clean local-only startup without OIDC providers reaches READY and offline reconciliation is idempotent`() {
        val url = SharedPostgres.scratchDatabase("provider_upgrade_u6_local")
        MetadataLogins.provision(url, postgres.username, postgres.password)
        SpringApplicationBuilder(DatapipelinesApplication::class.java)
            .run(
                "--server.port=0",
                "--management.server.port=0",
                "--spring.datasource.url=$url",
                "--spring.datasource.username=${MetadataLogins.RUNTIME}",
                "--spring.datasource.password=${postgres.password}",
                "--spring.flyway.user=${MetadataLogins.MIGRATOR}",
                "--spring.flyway.password=${postgres.password}",
                "--datapipelines.redis.host=${SharedRedis.host}",
                "--datapipelines.redis.port=${SharedRedis.port}",
                "--datapipelines.redis.password=${SharedRedis.PASSWORD}",
                "--datapipelines.jwt.secret=$SECRET",
                "--datapipelines.db.encryption-key=$SECRET",
                "--datapipelines.auth.local.enabled=true",
                "--datapipelines.auth.base-url=http://localhost:8080",
                "--datapipelines.business.enabled=false",
            ).close()
        val owner = owner(url)
        owner.queryForObject("SELECT phase FROM public.auth_directory_readiness WHERE singleton_key = 1", String::class.java) shouldBe
            "READY"
        val reconcileSql =
            checkNotNull(javaClass.classLoader.getResource("db/reconciliation/V78__shared_login_directory_reconcile.sql")).readText()
        JdbcTemplate(DriverManagerDataSource(url, MetadataLogins.MIGRATOR, postgres.password)).execute(reconcileSql)
        owner.queryForObject("SELECT phase FROM public.auth_directory_readiness WHERE singleton_key = 1", String::class.java) shouldBe
            "READY"
    }

    @Test
    @Order(7)
    fun `U7 - an upgrade stopped between the import and Business V3 resumes with the same provider and no second import`() {
        val url = prepared("provider_upgrade_u7", listOf(issuerX))
        val owner = owner(url)
        val before = seededCounts(url)
        // V3 creates this table, so a leftover of the same name stops V3 after the import and V2 have committed.
        val migrator = JdbcTemplate(DriverManagerDataSource(url, MetadataLogins.MIGRATOR, postgres.password))
        migrator.execute("CREATE TABLE business_auth.identity_link_intents (id INT)")

        val failure = shouldThrow<Exception> { boot(url, business = true) }

        generateSequence<Throwable>(failure) { it.cause }.joinToString(" | ") { it.message.orEmpty() } shouldContain
            "identity_link_intents"

        businessVersions(url) shouldContainExactly listOf("1", "2")
        phase(url) shouldBe "HELD"
        val provider = owner.queryForObject("SELECT id FROM public.auth_providers WHERE issuer_uri = ?", UUID::class.java, issuerX)
        count(owner, "public.auth_identity_bindings") shouldBe 0L

        migrator.execute("DROP TABLE business_auth.identity_link_intents")
        boot(url, business = true)

        businessVersions(url) shouldContainExactly listOf("1", "2", "3")
        phase(url) shouldBe "READY"
        seededCounts(url) shouldBe before
        owner.queryForObject("SELECT id FROM public.auth_providers WHERE issuer_uri = ?", UUID::class.java, issuerX) shouldBe provider
        count(owner, "public.auth_registry_audit WHERE action = 'provider.config_import'") shouldBe 1L
        owner.queryForObject(
            "SELECT b.state || ':' || b.provider_id FROM public.auth_identity_bindings b " +
                "JOIN business_auth.identity_links l ON l.auth_binding_id = b.id AND l.principal_id = b.local_account_id",
            String::class.java,
        ) shouldBe "QUARANTINED:$provider"
    }

    @Test
    @Order(8)
    fun `U8 - a restart with changed provider configuration rewrites no trust, mapping or binding`() {
        val owner = owner(upgraded)
        val trust =
            "SELECT p.client_id || ':' || p.revision || ':' || n.namespace_value || ':' || n.evidence_revision || ':' || b.id " +
                "FROM public.auth_providers p JOIN public.auth_provider_namespaces n ON n.provider_id = p.id " +
                "JOIN public.auth_identity_bindings b ON b.provider_id = p.id"
        val before = owner.queryForList(trust, String::class.java)
        before.size shouldBe 1

        val drifted = settings(upgraded, business = true).map { it.replace("client-id=client-x", "client-id=another-client") }
        SpringApplicationBuilder(DatapipelinesApplication::class.java).run(*drifted.toTypedArray()).close()

        owner.queryForList(trust, String::class.java) shouldBe before
        phase(upgraded) shouldBe "READY"
        count(owner, "public.auth_registry_audit WHERE action = 'provider.config_drift'") shouldBe 1L
    }

    private fun phase(url: String): String? =
        owner(url).queryForObject("SELECT phase FROM public.auth_directory_readiness WHERE singleton_key = 1", String::class.java)

    /** A database at public V76 and Business V1, seeded as V1 data with one link per issuer in [issuers]. */
    private fun prepared(
        name: String,
        issuers: List<String>,
    ): String {
        val url = SharedPostgres.scratchDatabase(name)
        MetadataLogins.provision(url, postgres.username, postgres.password)
        flyway(url).target("76").load().migrate()
        businessFlyway(url).target("1").load().migrate()
        val owner = owner(url)
        val principal = UUID.randomUUID()
        val client = UUID.randomUUID()
        owner.update("INSERT INTO business_auth.principals (id, kind) VALUES (?, 'human')", principal)
        owner.update("INSERT INTO business_auth.clients (id, code, kind) VALUES (?, 'legacy-client', 'confidential')", client)
        owner.update(
            "INSERT INTO business_auth.client_admissions (id, client_id, principal_id, audience) " +
                "VALUES (?, ?, ?, 'https://api.example/legacy')",
            UUID.randomUUID(),
            client,
            principal,
        )
        issuers.forEachIndexed { index, issuer ->
            owner.update(
                "INSERT INTO business_auth.identity_links (id, principal_id, issuer, subject, status) VALUES (?, ?, ?, ?, 'ACTIVE')",
                UUID.randomUUID(),
                principal,
                issuer,
                if (index == 0) "sub-x" else "sub-$index",
            )
        }
        return url
    }

    private fun seededCounts(url: String): List<Long> =
        listOf("principals", "clients", "client_admissions", "identity_links").map { count(owner(url), "business_auth.$it") }

    private fun privileges(
        owner: JdbcTemplate,
        table: String,
    ): List<String> =
        owner.queryForList(
            "SELECT privilege_type FROM information_schema.role_table_grants " +
                "WHERE grantee = ? AND table_schema || '.' || table_name = ? ORDER BY 1",
            String::class.java,
            MetadataLogins.RUNTIME,
            table,
        )

    private fun boot(
        url: String,
        business: Boolean,
    ) = SpringApplicationBuilder(DatapipelinesApplication::class.java).run(*settings(url, business)).close()

    private fun settings(
        url: String,
        business: Boolean,
    ) = arrayOf(
        "--server.port=0",
        "--management.server.port=0",
        "--spring.datasource.url=$url",
        "--spring.datasource.username=${MetadataLogins.RUNTIME}",
        "--spring.datasource.password=${postgres.password}",
        "--spring.flyway.user=${MetadataLogins.MIGRATOR}",
        "--spring.flyway.password=${postgres.password}",
        "--datapipelines.redis.host=${SharedRedis.host}",
        "--datapipelines.redis.port=${SharedRedis.port}",
        "--datapipelines.redis.password=${SharedRedis.PASSWORD}",
        "--datapipelines.jwt.secret=$SECRET",
        "--datapipelines.db.encryption-key=$SECRET",
        "--datapipelines.auth.local.enabled=true",
        "--datapipelines.auth.base-url=http://localhost:8080",
        "--datapipelines.auth.oidc.providers[0].name=$PROVIDER_X",
        "--datapipelines.auth.oidc.providers[0].client-id=client-x",
        "--datapipelines.auth.oidc.providers[0].client-secret=secret-x",
        "--datapipelines.auth.oidc.providers[0].issuer-uri=$issuerX",
        "--datapipelines.auth.oidc.providers[0].display-name=Corp X",
        "--datapipelines.business.enabled=$business",
    )

    private fun flyway(url: String) =
        Flyway
            .configure()
            .dataSource(DriverManagerDataSource(url, MetadataLogins.MIGRATOR, postgres.password))
            .locations("classpath:db/migration")
            .placeholders(mapOf("runtimeRole" to MetadataLogins.RUNTIME))

    private fun businessFlyway(url: String) =
        Flyway
            .configure()
            .dataSource(DriverManagerDataSource(url, MetadataLogins.MIGRATOR, postgres.password))
            .locations("classpath:db/business-auth")
            .schemas("business_auth")
            .defaultSchema("business_auth")
            .createSchemas(true)
            .table("flyway_schema_history")
            .placeholders(mapOf("runtimeRole" to MetadataLogins.RUNTIME))

    private fun owner(url: String) = JdbcTemplate(DriverManagerDataSource(url, postgres.username, postgres.password))

    private fun count(
        jdbc: JdbcTemplate,
        from: String,
    ): Long = jdbc.queryForObject("SELECT count(*) FROM $from", Long::class.java) ?: -1L

    private fun publicVersions(url: String): List<String> =
        owner(url).queryForList(
            "SELECT version FROM public.flyway_schema_history WHERE success AND version IS NOT NULL",
            String::class.java,
        )

    private fun businessVersions(url: String): List<String> =
        owner(url).queryForList(
            "SELECT version FROM business_auth.flyway_schema_history WHERE success AND version IS NOT NULL ORDER BY installed_rank",
            String::class.java,
        )

    private companion object {
        const val PROVIDER_X = "corp-x"
        val BUSINESS_TABLES =
            listOf(
                "provider_bindings",
                "client_redirects",
                "client_audiences",
                "admission_scopes",
                "service_keys",
                "identity_link_intents",
                "identity_link_attempts",
            )
        val PUBLIC_READ_WRITE = listOf("auth_providers", "auth_registry_state", "auth_registry_commands", "auth_provider_namespaces")
        val PUBLIC_READ_ONLY = listOf("auth_directory_readiness", "auth_directory_inventory")
        val APPEND_ONLY = listOf("auth_registry_audit", "auth_provider_versions", "auth_directory_audit")
        private val SECRET = ConfigSnapshots.secret(32)
    }
}

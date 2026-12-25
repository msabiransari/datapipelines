package co.datapipelines.config

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.MetadataLogins
import co.datapipelines.OidcDiscoveryStub
import co.datapipelines.SharedPostgres
import io.kotest.matchers.shouldBe
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.TestInstance
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.util.UUID

/**
 * The installation [ProviderRegistryUpgradeStartupTest] upgrades (#1293, #1337): a database at public V76 and Business V1
 * with one configured provider X, the real start-up path over it, and what a second connection reads afterwards.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
internal abstract class ProviderUpgradeStartupBed {
    protected val postgres get() = SharedPostgres.postgres
    protected val stub = OidcDiscoveryStub()
    protected val issuerX get() = stub.issuerFor(PROVIDER_X)

    @AfterAll
    fun stopStub() = stub.close()

    protected fun onlyLink(url: String): UUID =
        requireNotNull(owner(url).queryForObject("SELECT id FROM business_auth.identity_links", UUID::class.java))

    protected fun migrator(url: String) = JdbcTemplate(DriverManagerDataSource(url, MetadataLogins.MIGRATOR, postgres.password))

    protected fun runtime(url: String) = JdbcTemplate(DriverManagerDataSource(url, MetadataLogins.RUNTIME, postgres.password))

    protected fun legacySystemUser(
        url: String,
        email: String,
        provider: String,
        subject: String,
    ): UUID {
        val id = UUID.randomUUID()
        owner(url).update(
            "INSERT INTO public.users (id, email, display_name, provider, provider_subject, is_active, is_admin) " +
                "VALUES (?, ?, 'Legacy', ?, ?, TRUE, FALSE)",
            id,
            email,
            provider,
            subject,
        )
        return id
    }

    protected fun dispositions(
        url: String,
        vararg sources: UUID,
    ): List<String?> =
        sources.map {
            owner(url)
                .queryForList("SELECT disposition FROM public.auth_directory_inventory WHERE source_id = ?", String::class.java, it)
                .singleOrNull()
        }

    protected fun held(url: String): String? =
        owner(url).queryForObject(
            "SELECT phase || ':' || COALESCE(hold_reason, '-') || ':expected=' || expected_system_count || '/' || " +
                "expected_business_count || " +
                "':conflicts=' || outstanding_conflicts FROM public.auth_directory_readiness",
            String::class.java,
        )

    /** The documented repair (docs/metadata-db.md §7.17), as the migration login. */
    protected fun runbook(url: String) = DirectoryRepairRunbook(DriverManagerDataSource(url, MetadataLogins.MIGRATOR, postgres.password))

    protected fun principalOf(
        url: String,
        link: UUID,
    ): UUID =
        requireNotNull(
            owner(url).queryForObject("SELECT principal_id FROM business_auth.identity_links WHERE id = ?", UUID::class.java, link),
        )

    /** Every binding a second connection sees, with its ID: who holds which credential. */
    protected fun bindings(url: String): List<String> =
        owner(url)
            .queryForList(
                "SELECT concat_ws(':', id, side, local_account_id, subject, state) FROM public.auth_identity_bindings ORDER BY subject",
                String::class.java,
            ).map { checkNotNull(it) { "the query selects only non-null values" } }

    protected fun phase(url: String): String? =
        owner(url).queryForObject("SELECT phase FROM public.auth_directory_readiness WHERE singleton_key = 1", String::class.java)

    /** A database at public V76 and Business V1, seeded as V1 data with one link per issuer in [issuers]. */
    protected fun prepared(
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

    protected fun seededCounts(url: String): List<Long> =
        listOf("principals", "clients", "client_admissions", "identity_links").map { count(owner(url), "business_auth.$it") }

    protected fun boot(
        url: String,
        business: Boolean,
    ) = SpringApplicationBuilder(DatapipelinesApplication::class.java).run(*settings(url, business)).close()

    protected fun settings(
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

    protected fun flyway(url: String) =
        Flyway
            .configure()
            .dataSource(DriverManagerDataSource(url, MetadataLogins.MIGRATOR, postgres.password))
            .locations("classpath:db/migration")
            .placeholders(mapOf("runtimeRole" to MetadataLogins.RUNTIME))

    protected fun businessFlyway(url: String) =
        Flyway
            .configure()
            .dataSource(DriverManagerDataSource(url, MetadataLogins.MIGRATOR, postgres.password))
            .locations("classpath:db/business-auth")
            .schemas("business_auth")
            .defaultSchema("business_auth")
            .createSchemas(true)
            .table("flyway_schema_history")
            .placeholders(mapOf("runtimeRole" to MetadataLogins.RUNTIME))

    protected fun owner(url: String) = JdbcTemplate(DriverManagerDataSource(url, postgres.username, postgres.password))

    protected fun count(
        jdbc: JdbcTemplate,
        from: String,
    ): Long = jdbc.queryForObject("SELECT count(*) FROM $from", Long::class.java) ?: -1L

    protected fun assertEmptyInventoryDigest(url: String) {
        val digest =
            owner(url).queryForObject(
                "SELECT baseline_identity_digest FROM public.auth_directory_readiness",
                String::class.java,
            )
        digest shouldBe "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
    }

    protected fun publicVersions(url: String): List<String> =
        owner(url)
            .queryForList(
                "SELECT version FROM public.flyway_schema_history WHERE success AND version IS NOT NULL",
                String::class.java,
            ).map { checkNotNull(it) { "the query selects only non-null versions" } }

    protected fun businessVersions(url: String): List<String> =
        owner(url)
            .queryForList(
                "SELECT version FROM business_auth.flyway_schema_history WHERE success AND version IS NOT NULL ORDER BY installed_rank",
                String::class.java,
            ).map { checkNotNull(it) { "the query selects only non-null versions" } }

    protected companion object {
        const val PROVIDER_X = "corp-x"

        /** What V79 and Business V4 add (#1338): no upgrade or start-up writes a row to any of them. */
        val PUBLIC_ENTRY_TABLES = listOf("public.auth_entry_approvals", "public.auth_system_entries")
        val ENTRY_TABLES = PUBLIC_ENTRY_TABLES + listOf("business_auth.applications", "business_auth.client_entries")
        val SECRET = ConfigSnapshots.secret(32)
    }
}

/** Captures the original rows of a disposable V78 upgrade for the verified-checkpoint restore tests. */
internal class LegacyDirectoryCheckpoint(
    private val reader: JdbcTemplate,
    private val writer: JdbcTemplate,
) {
    fun removePerson(person: UUID): List<CheckpointRow> {
        val identity =
            requireNotNull(
                reader.queryForObject("SELECT auth_identity_id FROM public.users WHERE id = ?", UUID::class.java, person),
            )
        val rows = listOf(checkpoint("public.auth_identities", identity), checkpoint("public.users", person))
        rows.asReversed().forEach { it.remove(writer) }
        writer.update("DELETE FROM public.auth_directory_inventory WHERE source_id = ?", person) shouldBe 1
        return rows
    }

    /** A person's directory row, own row and binding, in the order a restore writes them (docs/metadata-db.md §7.17). */
    fun person(person: UUID): List<CheckpointRow> {
        val identity =
            requireNotNull(
                reader.queryForObject("SELECT auth_identity_id FROM public.users WHERE id = ?", UUID::class.java, person),
            )
        return listOf(checkpoint("public.auth_identities", identity), checkpoint("public.users", person)) + bindingsNaming(person)
    }

    /** A bound Business link's binding and the link itself, in the order a restore writes them. */
    fun boundLink(link: UUID): List<CheckpointRow> {
        val binding =
            requireNotNull(
                reader.queryForObject("SELECT auth_binding_id FROM business_auth.identity_links WHERE id = ?", UUID::class.java, link),
            )
        return listOf(checkpoint("public.auth_identity_bindings", binding), checkpoint("business_auth.identity_links", link))
    }

    fun remove(rows: List<CheckpointRow>) = rows.asReversed().forEach { it.remove(writer) }

    private fun bindingsNaming(person: UUID): List<CheckpointRow> =
        reader
            .queryForList(
                "SELECT id FROM public.auth_identity_bindings WHERE side = 'system' AND local_account_id = ?",
                UUID::class.java,
                person,
            ).map { checkNotNull(it) { "the query selects only non-null values" } }
            .map { checkpoint("public.auth_identity_bindings", it) }

    fun removeLink(link: UUID): CheckpointRow {
        val saved = checkpoint("business_auth.identity_links", link)
        saved.remove(writer)
        writer.update("DELETE FROM public.auth_directory_inventory WHERE source_id = ?", link) shouldBe 1
        return saved
    }

    private fun checkpoint(
        table: String,
        id: UUID,
    ): CheckpointRow =
        CheckpointRow(
            table,
            id,
            requireNotNull(reader.queryForObject("SELECT to_jsonb(t)::text FROM $table t WHERE id = ?", String::class.java, id)),
        )

    fun restore(rows: List<CheckpointRow>) = rows.forEach { it.restore(writer) }

    fun stagedCredential(id: UUID): StagedCredential =
        reader
            .query(
                "SELECT owner_id, normalized_email, raw_issuer, raw_subject FROM public.auth_directory_inventory WHERE source_id = ?",
                { row, _ ->
                    StagedCredential(
                        row.getObject("owner_id", UUID::class.java),
                        row.getString("normalized_email"),
                        row.getString("raw_issuer"),
                        row.getString("raw_subject"),
                    )
                },
                id,
            ).single()

    data class StagedCredential(
        val owner: UUID,
        val email: String?,
        val issuer: String,
        val subject: String,
    )

    data class CheckpointRow(
        val table: String,
        val id: UUID,
        val data: String,
    ) {
        fun remove(jdbc: JdbcTemplate) {
            jdbc.update("DELETE FROM $table WHERE id = ?", id) shouldBe 1
        }

        fun restore(jdbc: JdbcTemplate) {
            jdbc.update("INSERT INTO $table SELECT * FROM jsonb_populate_record(NULL::$table, CAST(? AS jsonb))", data) shouldBe 1
        }
    }
}

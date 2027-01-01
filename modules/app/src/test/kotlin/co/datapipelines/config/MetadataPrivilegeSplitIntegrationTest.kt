package co.datapipelines.config

import co.datapipelines.MetadataLogins
import co.datapipelines.SharedPostgres
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.sql.SQLException

/**
 * V70 and the two logins, as PostgreSQL enforces them (#1236, metadata-db.md §7.9): what the runtime login may do, what
 * it is refused, what a third login is refused, what later migrations get, and that upgraded installations — including
 * one carrying pre-existing global and per-schema default privileges on the migration login — end in exactly the state
 * a fresh one does.
 *
 * "Refused" always means SQLSTATE 42501 on that login's own connection, never an inference from a grant.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class MetadataPrivilegeSplitIntegrationTest {
    private val postgres get() = SharedPostgres.postgres
    private lateinit var fresh: Installation
    private lateinit var upgraded: Installation
    private lateinit var upgradedWithDefaults: Installation
    private val allInstallations get() = listOf(fresh, upgraded, upgradedWithDefaults)

    private data class Installation(
        val label: String,
        val dbName: String,
        val url: String,
    )

    @BeforeAll
    fun prepareInstallations() {
        val freshDb = "metadata_split_fresh"
        fresh = Installation("fresh", freshDb, SharedPostgres.scratchDatabase(freshDb))
        MetadataLogins.provision(fresh.url, postgres.username, postgres.password)
        migrate(fresh.url, MetadataLogins.MIGRATOR)

        val upgradedDb = "metadata_split_upgraded"
        upgraded = Installation("upgraded", upgradedDb, SharedPostgres.scratchDatabase(upgradedDb))
        migrate(upgraded.url, postgres.username, "69")
        administrator(upgraded.url).execute(
            "INSERT INTO workspaces (id, name, display_name) VALUES ('$LEGACY_ID', 'legacy', 'Before the split')",
        )
        MetadataLogins.provision(upgraded.url, postgres.username, postgres.password)
        migrate(upgraded.url, MetadataLogins.MIGRATOR)

        val defaultsDb = "metadata_split_upgraded_defaults"
        upgradedWithDefaults = Installation("upgraded_defaults", defaultsDb, SharedPostgres.scratchDatabase(defaultsDb))
        migrate(upgradedWithDefaults.url, postgres.username, "69")
        administrator(upgradedWithDefaults.url).execute(
            "INSERT INTO workspaces (id, name, display_name) VALUES ('$LEGACY_ID', 'legacy', 'Before the split')",
        )
        MetadataLogins.provision(upgradedWithDefaults.url, postgres.username, postgres.password)
        seedInheritedDefaults(upgradedWithDefaults.url)
        migrate(upgradedWithDefaults.url, MetadataLogins.MIGRATOR)

        administrator(fresh.url).execute("DROP ROLE IF EXISTS $OUTSIDER")
        administrator(fresh.url).execute("CREATE ROLE $OUTSIDER LOGIN PASSWORD '${postgres.password}'")
    }

    private fun seedInheritedDefaults(url: String) {
        val admin = administrator(url)
        val targets = "PUBLIC, ${MetadataLogins.RUNTIME}"
        admin.execute("ALTER DEFAULT PRIVILEGES FOR ROLE ${MetadataLogins.MIGRATOR} GRANT ALL ON TABLES TO $targets")
        admin.execute("ALTER DEFAULT PRIVILEGES FOR ROLE ${MetadataLogins.MIGRATOR} GRANT ALL ON SEQUENCES TO $targets")
        admin.execute("ALTER DEFAULT PRIVILEGES FOR ROLE ${MetadataLogins.MIGRATOR} IN SCHEMA public GRANT ALL ON TABLES TO $targets")
        admin.execute("ALTER DEFAULT PRIVILEGES FOR ROLE ${MetadataLogins.MIGRATOR} IN SCHEMA public GRANT ALL ON SEQUENCES TO $targets")
    }

    @Test
    fun `the Business runtime can read and delete hold members but cannot manufacture or rewrite them`() {
        val url = SharedPostgres.scratchDatabase("metadata_split_business_hold")
        MetadataLogins.provision(url, postgres.username, postgres.password)
        val flyway =
            Flyway
                .configure()
                .dataSource(login(url, MetadataLogins.MIGRATOR))
                .locations("classpath:db/migration", "classpath:db/downgrade-barrier")
                .placeholders(mapOf("runtimeRole" to MetadataLogins.RUNTIME))
                .load()
        MetadataLoginGuard(MetadataLogins.RUNTIME, login(url, MetadataLogins.RUNTIME), businessEnabled = true).migrate(flyway)
        val grants =
            administrator(url).queryForList(
                """
            SELECT privilege_type FROM information_schema.role_table_grants
             WHERE table_schema = 'business_auth' AND table_name = 'assignment_hold_members' AND grantee = ?
             ORDER BY privilege_type
            """,
                String::class.java,
                MetadataLogins.RUNTIME,
            )
        grants shouldBe listOf("DELETE", "SELECT")
        val restoreGrants =
            administrator(url).queryForList(
                """
                SELECT privilege_type FROM information_schema.role_table_grants
                 WHERE table_schema = 'business_auth' AND table_name = 'assignment_restore_observations' AND grantee = ?
                 ORDER BY privilege_type
                """,
                String::class.java,
                MetadataLogins.RUNTIME,
            )
        restoreGrants shouldBe listOf("INSERT", "SELECT")
        val runtime = runtime(url)
        runtime.queryForObject("SELECT count(*) FROM business_auth.assignment_hold_members", Long::class.java) shouldBe 0L
        runtime.update("DELETE FROM business_auth.assignment_hold_members WHERE FALSE") shouldBe 0
        listOf(
            "INSERT INTO business_auth.assignment_hold_members VALUES (gen_random_uuid(), gen_random_uuid(), gen_random_uuid(), 'active')",
            "UPDATE business_auth.assignment_hold_members SET phase = 'ended' WHERE FALSE",
            "DELETE FROM business_auth.assignment_restore_boundaries WHERE FALSE",
            "UPDATE business_auth.assignment_hold_recovery SET tenant_id = gen_random_uuid() WHERE FALSE",
        ).forEach { sql ->
            val failure = shouldThrow<DataAccessException> { runtime.execute(sql) }
            (failure.mostSpecificCause as SQLException).sqlState shouldBe INSUFFICIENT_PRIVILEGE
        }
    }

    // ------------------------------------------------------------------ the state the migrations leave

    @Test
    @Order(1)
    fun `every object belongs to the migration login, and the runtime login holds rows and nothing else`() {
        val inventory = inventory(fresh.url)
        // The published inventory: what an operator can compare an installation with.
        println("metadata privilege inventory, ${inventory.size} objects:\n" + inventory.joinToString("\n"))

        inventory.size shouldBeGreaterThan 50
        inventory shouldContain "schema customer_auth owner=${MetadataLogins.MIGRATOR} runtime=USAGE public=-"
        inventory.forEach { line ->
            val expected =
                when {
                    line.startsWith("schema ") -> "USAGE"
                    line.startsWith("sequence ") -> "SELECT,USAGE"
                    line.startsWith("table public.flyway_schema_history ") -> "-"
                    line.substringAfter(' ').substringBefore(' ') in READ_ONLY -> "SELECT"
                    line.startsWith("table public.system_config_state ") -> "SELECT,UPDATE"
                    line.substringAfter(' ').substringBefore(' ') in APPEND_ONLY -> "INSERT,SELECT"
                    line.substringAfter(' ').substringBefore(' ') in NO_DELETE -> "INSERT,SELECT,UPDATE"
                    else -> "DELETE,INSERT,SELECT,UPDATE"
                }
            withClue(line) { line.substringAfter(" runtime=").substringBefore(' ') shouldBe expected }
            withClue(line) { line.substringAfter(" public=") shouldBe "-" }
            // `public` itself may still belong to pg_database_owner, which is whoever owns the database: the migration login.
            withClue(line) {
                (line.substringAfter(" owner=").substringBefore(' ') in setOf(MetadataLogins.MIGRATOR, "pg_database_owner")) shouldBe true
            }
        }
    }

    @Test
    @Order(1)
    fun `neither login is in any role or holds any ability beyond logging in`() {
        allInstallations.forEach { installation ->
            val administrator = administrator(installation.url)
            listOf(MetadataLogins.RUNTIME, MetadataLogins.MIGRATOR).forEach { login ->
                withClue("${installation.label}:$login") {
                    administrator.queryForList(
                        "SELECT r.rolname FROM pg_auth_members m JOIN pg_roles r ON r.oid = m.roleid WHERE m.member = ?::regrole",
                        String::class.java,
                        login,
                    ) shouldBe emptyList()
                    administrator.queryForObject(
                        "SELECT rolcanlogin AND NOT (rolsuper OR rolcreatedb OR rolcreaterole OR rolreplication OR rolbypassrls) " +
                            "FROM pg_roles WHERE rolname = ?",
                        Boolean::class.java,
                        login,
                    ) shouldBe true
                }
            }
            withClue(installation.label) {
                administrator.queryForObject(
                    "SELECT pg_get_userbyid(datdba) FROM pg_database WHERE datname = current_database()",
                    String::class.java,
                ) shouldBe MetadataLogins.MIGRATOR
            }
        }
    }

    @Test
    @Order(1)
    fun `upgraded installations match fresh in object inventory, default privileges and surviving data`() {
        val freshInventory = inventory(fresh.url)
        val freshDefaults = defaultPrivileges(fresh.url)
        allInstallations.forEach { installation ->
            val defaults = defaultPrivileges(installation.url)
            println("pg_default_acl (${installation.label}):\n" + defaults.joinToString("\n"))
            withClue("${installation.label} pg_default_acl") {
                defaults shouldBe freshDefaults
                // Global routine default must exist (overriding PostgreSQL's built-in PUBLIC EXECUTE) and exclude PUBLIC.
                defaults shouldContain "<global> routine grantee=${MetadataLogins.MIGRATOR} privs=EXECUTE"
                val nonOwner = defaults.filterNot { it.contains(" grantee=${MetadataLogins.MIGRATOR} ") }
                nonOwner shouldContainExactly
                    listOf(
                        "customer_auth sequence grantee=${MetadataLogins.RUNTIME} privs=SELECT,USAGE",
                        "customer_auth table grantee=${MetadataLogins.RUNTIME} privs=DELETE,INSERT,SELECT,UPDATE",
                        "public sequence grantee=${MetadataLogins.RUNTIME} privs=SELECT,USAGE",
                        "public table grantee=${MetadataLogins.RUNTIME} privs=DELETE,INSERT,SELECT,UPDATE",
                    )
            }
        }

        listOf(upgraded, upgradedWithDefaults).forEach { installation ->
            withClue(installation.label) {
                inventory(installation.url) shouldBe freshInventory
                runtime(installation.url).queryForObject(
                    "SELECT display_name FROM workspaces WHERE id = '$LEGACY_ID'",
                    String::class.java,
                ) shouldBe "Before the split"
                runtime(installation.url).update(
                    "UPDATE workspaces SET display_name = 'After it' WHERE id = '$LEGACY_ID'",
                ) shouldBe 1
            }
        }
    }

    @Test
    @Order(1)
    fun `provisioning again changes nothing`() {
        val before = inventory(fresh.url)
        MetadataLogins.provision(fresh.url, postgres.username, postgres.password)
        inventory(fresh.url) shouldBe before
    }

    // ------------------------------------------------------------------ the runtime login

    @Test
    @Order(2)
    fun `the runtime login reads and writes rows, and draws from a sequence`() {
        allInstallations.forEach { installation ->
            withClue(installation.label) {
                val runtime = runtime(installation.url)
                runtime.queryForObject("SELECT current_user", String::class.java) shouldBe MetadataLogins.RUNTIME

                runtime.update("INSERT INTO workspaces (id, name, display_name) VALUES ('$DML_ID', 'dml', 'One')") shouldBe 1
                runtime.update("UPDATE workspaces SET display_name = 'Two' WHERE id = '$DML_ID'") shouldBe 1
                runtime.queryForObject("SELECT display_name FROM workspaces WHERE id = '$DML_ID'", String::class.java) shouldBe "Two"
                runtime.update("DELETE FROM workspaces WHERE id = '$DML_ID'") shouldBe 1

                val sequences =
                    administrator(installation.url).queryForList(
                        "SELECT format('%I.%I', schemaname, sequencename) FROM pg_sequences",
                        String::class.java,
                    )
                sequences.size shouldBeGreaterThan 0
                sequences.forEach { runtime.queryForObject("SELECT nextval('$it')", Long::class.java) }
            }
        }
    }

    @ValueSource(
        strings = [
            "CREATE TABLE public.planted (id INT)",
            "CREATE TABLE customer_auth.planted (id INT)",
            "CREATE TEMPORARY TABLE planted (id INT)",
            "CREATE SCHEMA planted",
            "CREATE FUNCTION public.planted() RETURNS INT LANGUAGE sql AS 'SELECT 1'",
            "CREATE INDEX planted ON users (email)",
            "CREATE TRIGGER planted BEFORE DELETE ON users FOR EACH ROW EXECUTE FUNCTION suppress_redundant_updates_trigger()",
            "ALTER TABLE users ADD COLUMN planted INT",
            "ALTER TABLE users DISABLE TRIGGER ALL",
            "ALTER TABLE users OWNER TO CURRENT_USER",
            "ALTER DATABASE __DB__ OWNER TO CURRENT_USER",
            "ALTER SCHEMA customer_auth RENAME TO planted",
            "ALTER DEFAULT PRIVILEGES FOR ROLE dp_migrator GRANT ALL ON TABLES TO PUBLIC",
            "DROP TABLE users CASCADE",
            "DROP SCHEMA customer_auth",
            "TRUNCATE users CASCADE",
            "COMMENT ON TABLE users IS 'planted'",
            "SELECT * FROM flyway_schema_history",
            "INSERT INTO flyway_schema_history SELECT * FROM flyway_schema_history",
            "UPDATE flyway_schema_history SET success = FALSE",
            "DELETE FROM flyway_schema_history",
            "UPDATE public.auth_directory_readiness SET phase = 'READY'",
            "DELETE FROM public.auth_directory_inventory",
            "DELETE FROM public.auth_directory_legacy_registrations",
            "SET ROLE dp_migrator",
            "SET SESSION AUTHORIZATION dp_migrator",
            "SET session_replication_role = replica",
            "CREATE ROLE planted",
            "GRANT dp_migrator TO dp_runtime",
        ],
    )
    @ParameterizedTest
    @Order(2)
    fun `the runtime login is refused`(statementTemplate: String) {
        allInstallations.forEach { installation ->
            val statement = statementTemplate.replace("__DB__", installation.dbName)
            val before = inventory(installation.url)
            refusedTo(installation, MetadataLogins.RUNTIME, statement)
            withClue(installation.label) { inventory(installation.url) shouldBe before }
        }
    }

    @Test
    @Order(2)
    fun `a grant the runtime login attempts grants nothing`() {
        // PostgreSQL answers a GRANT without the right to make it with a WARNING, so only its effect can be judged.
        allInstallations.forEach { installation ->
            val before = inventory(installation.url)
            runCatching { runtime(installation.url).execute("GRANT ALL ON ALL TABLES IN SCHEMA public TO PUBLIC") }
            withClue(installation.label) { inventory(installation.url) shouldBe before }
        }
    }

    // ------------------------------------------------------------------ everyone else

    @ValueSource(
        strings = [
            "SELECT * FROM public.users",
            "SELECT * FROM public.flyway_schema_history",
            "CREATE TABLE public.planted (id INT)",
            "CREATE TABLE customer_auth.planted (id INT)",
            "CREATE TEMPORARY TABLE planted (id INT)",
            "SELECT nextval('public.audit_log_id_seq')",
            "SELECT public.auth_directory_subject_reserved_by_unknown_witness('probe')",
            "SELECT public.auth_directory_placeholder_login('local', 'probe@example.test', 'probe@example.test')",
            "SELECT public.auth_legacy_login_email_key('probe@example.test')",
        ],
    )
    @ParameterizedTest
    @Order(2)
    fun `a third login, with only what PUBLIC has, is refused`(statement: String) {
        allInstallations.forEach { installation ->
            refusedTo(installation, OUTSIDER, statement)
        }
    }

    @Test
    @Order(2)
    fun `the runtime login can execute the shared unknown-witness predicate and cannot write the legacy registration record`() {
        allInstallations.forEach { installation ->
            withClue(installation.label) {
                runtime(installation.url).queryForObject(
                    "SELECT public.auth_directory_subject_reserved_by_unknown_witness('probe')",
                    Boolean::class.java,
                ) shouldBe false
                // #1337 r17 X3 rule 2: the one placeholder definition and the key it compares under are the runtime's to call.
                runtime(installation.url).queryForObject(
                    "SELECT public.auth_directory_placeholder_login('local', 'Probe@Example.test', 'probe@example.test')",
                    Boolean::class.java,
                ) shouldBe true
            }
        }
    }

    // ------------------------------------------------------------------ what comes later

    @Test
    @Order(3)
    fun `what a later migration creates or alters is the application's to use and nobody else's`() {
        allInstallations.forEach { installation ->
            val migrator = JdbcTemplate(login(installation.url, MetadataLogins.MIGRATOR))
            listOf("public", "customer_auth").forEach { schema ->
                migrator.execute("CREATE TABLE $schema.later (id BIGSERIAL PRIMARY KEY, name TEXT)")
                migrator.execute("CREATE SEQUENCE $schema.later_numbers")

                withClue("${installation.label}:$schema.later relacl") {
                    relationAcl(installation.url, schema, "later") shouldBe
                        "table $schema.later owner=${MetadataLogins.MIGRATOR} runtime=DELETE,INSERT,SELECT,UPDATE public=-"
                }
                withClue("${installation.label}:$schema.later_numbers relacl") {
                    relationAcl(installation.url, schema, "later_numbers") shouldBe
                        "sequence $schema.later_numbers owner=${MetadataLogins.MIGRATOR} runtime=SELECT,USAGE public=-"
                }

                val runtime = runtime(installation.url)
                runtime.update("INSERT INTO $schema.later (name) VALUES ('a')") shouldBe 1
                runtime.update("UPDATE $schema.later SET name = 'b'") shouldBe 1
                runtime.queryForObject("SELECT nextval('$schema.later_numbers')", Long::class.java) shouldBe 1L
                refusedTo(installation, MetadataLogins.RUNTIME, "TRUNCATE $schema.later")
                refusedTo(installation, MetadataLogins.RUNTIME, "DROP TABLE $schema.later")
                refusedTo(installation, OUTSIDER, "SELECT * FROM $schema.later")

                // And a migration after that one can change it, with the rows the application wrote in it.
                migrator.execute("ALTER TABLE $schema.later ADD COLUMN added INT NOT NULL DEFAULT 7")
                runtime.queryForObject("SELECT added FROM $schema.later WHERE name = 'b'", Int::class.java) shouldBe 7
                runtime.update("DELETE FROM $schema.later") shouldBe 1
            }

            migrator.execute("ALTER TABLE workspaces ADD COLUMN later_column INT")
            runtime(installation.url).update("UPDATE workspaces SET later_column = 1") shouldBeGreaterThan 0
            migrator.execute("CREATE FUNCTION public.later_function() RETURNS INT LANGUAGE sql AS 'SELECT 1'")
            refusedTo(installation, MetadataLogins.RUNTIME, "SELECT public.later_function()")
        }
    }

    @Test
    @Order(2)
    fun `the runtime login can lock configuration state and cannot rewrite immutable history`() {
        allInstallations.forEach { installation ->
            val runtime = runtime(installation.url)
            runtime.queryForObject(
                "SELECT singleton_key FROM public.system_config_state WHERE singleton_key = 1 FOR UPDATE",
                Int::class.java,
            ) shouldBe 1
            runtime.update("UPDATE public.system_config_state SET first_run = TRUE WHERE singleton_key = 1") shouldBe 1
            refusedTo(
                installation,
                MetadataLogins.RUNTIME,
                "INSERT INTO public.system_config_state (singleton_key, first_run) VALUES (1, TRUE)",
            )
            refusedTo(installation, MetadataLogins.RUNTIME, "DELETE FROM public.system_config_state WHERE FALSE")
            refusedTo(installation, MetadataLogins.RUNTIME, "TRUNCATE public.system_config_state")
            refusedTo(installation, MetadataLogins.RUNTIME, "TRUNCATE public.system_config_instances")
            refusedTo(installation, MetadataLogins.RUNTIME, "CREATE TABLE public.configuration_runtime_probe (id INTEGER)")

            CONFIGURATION_HISTORY.forEach { (table, column) ->
                runtime.queryForObject("SELECT count(*) FROM $table", Int::class.java) shouldBe 0
                refusedTo(installation, MetadataLogins.RUNTIME, "UPDATE $table SET $column = $column WHERE FALSE")
                refusedTo(installation, MetadataLogins.RUNTIME, "DELETE FROM $table WHERE FALSE")
                refusedTo(installation, MetadataLogins.RUNTIME, "TRUNCATE $table")
            }
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun refusedTo(
        installation: Installation,
        login: String,
        statement: String,
    ) {
        val refusal = shouldThrow<DataAccessException> { JdbcTemplate(login(installation.url, login)).execute(statement) }
        withClue("${installation.label} $login: $statement -> ${refusal.mostSpecificCause.message}") {
            (refusal.mostSpecificCause as SQLException).sqlState shouldBe INSUFFICIENT_PRIVILEGE
        }
    }

    /** Direct read of `pg_default_acl` for the migration login, expanded with `aclexplode`. */
    private fun defaultPrivileges(url: String): List<String> =
        administrator(url)
            .queryForList(
                """
                SELECT entry FROM (
                    SELECT coalesce(n.nspname, '<global>') || ' ' ||
                           CASE d.defaclobjtype
                               WHEN 'r' THEN 'table'
                               WHEN 'S' THEN 'sequence'
                               WHEN 'f' THEN 'routine'
                               WHEN 'T' THEN 'type'
                               WHEN 'n' THEN 'schema'
                               ELSE d.defaclobjtype::text
                           END || ' grantee=' ||
                           CASE WHEN a.grantee = 0 THEN 'PUBLIC' ELSE pg_get_userbyid(a.grantee) END ||
                           ' privs=' || string_agg(a.privilege_type, ',' ORDER BY a.privilege_type COLLATE "C") AS entry
                      FROM pg_catalog.pg_default_acl d
                      LEFT JOIN pg_catalog.pg_namespace n ON n.oid = d.defaclnamespace
                      JOIN LATERAL aclexplode(d.defaclacl) a ON true
                     WHERE d.defaclrole = '${MetadataLogins.MIGRATOR}'::regrole
                     GROUP BY n.nspname, d.defaclobjtype, a.grantee
                ) AS defaults
                ORDER BY entry COLLATE "C"
                """.trimIndent(),
                String::class.java,
            ).map { checkNotNull(it) { "a catalog read renders every row as text" } }

    /** Direct read of one relation's `relacl`, expanded with `aclexplode`. */
    private fun relationAcl(
        url: String,
        schema: String,
        name: String,
    ): String =
        administrator(url).queryForObject(
            """
            SELECT CASE c.relkind WHEN 'S' THEN 'sequence' ELSE 'table' END || ' ' ||
                   n.nspname || '.' || c.relname || ' owner=' || pg_get_userbyid(c.relowner) ||
                   ' runtime=' || coalesce(string_agg(a.privilege_type, ',' ORDER BY a.privilege_type COLLATE "C")
                                             FILTER (WHERE a.grantee = '${MetadataLogins.RUNTIME}'::regrole), '-') ||
                   ' public=' || coalesce(string_agg(a.privilege_type, ',' ORDER BY a.privilege_type COLLATE "C")
                                            FILTER (WHERE a.grantee = 0), '-')
              FROM pg_catalog.pg_class c
              JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
              LEFT JOIN LATERAL aclexplode(
                  coalesce(c.relacl, acldefault(CASE c.relkind WHEN 'S' THEN 's' ELSE 'r' END::"char", c.relowner))
              ) a ON true
             WHERE n.nspname = ? AND c.relname = ?
             GROUP BY c.relkind, n.nspname, c.relname, c.relowner
            """.trimIndent(),
            String::class.java,
            schema,
            name,
        )!!

    /** Every schema, table and sequence of the installation: who owns it, and what the runtime login and PUBLIC hold on it. */
    private fun inventory(url: String): List<String> =
        administrator(url)
            .queryForList(
                """
                WITH objects(kind, name, owner, acl, acl_kind) AS (
                    SELECT 'schema', n.nspname::text, n.nspowner, n.nspacl, 'n'::"char"
                      FROM pg_namespace n WHERE n.nspname IN ('public', 'customer_auth')
                    UNION ALL
                    SELECT CASE c.relkind WHEN 'S' THEN 'sequence' ELSE 'table' END, n.nspname || '.' || c.relname, c.relowner, c.relacl,
                           CASE c.relkind WHEN 'S' THEN 's' ELSE 'r' END::"char"
                      FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
                     WHERE n.nspname IN ('public', 'customer_auth') AND c.relkind IN ('r', 'p', 'v', 'm', 'S')
                )
                SELECT kind || ' ' || name || ' owner=' || pg_get_userbyid(owner) ||
                       ' runtime=' || coalesce(string_agg(a.privilege_type, ',' ORDER BY a.privilege_type COLLATE "C")
                                                 FILTER (WHERE a.grantee = '${MetadataLogins.RUNTIME}'::regrole), '-') ||
                       ' public=' || coalesce(string_agg(a.privilege_type, ',' ORDER BY a.privilege_type COLLATE "C")
                                                FILTER (WHERE a.grantee = 0), '-')
                  FROM objects LEFT JOIN LATERAL aclexplode(coalesce(acl, acldefault(acl_kind, owner))) a ON true
                 GROUP BY kind, name, owner
                 ORDER BY 1
                """.trimIndent(),
                String::class.java,
            ).map { checkNotNull(it) { "a catalog read renders every row as text" } }

    private fun migrate(
        url: String,
        login: String,
        target: String = "latest",
    ) {
        Flyway
            .configure()
            .dataSource(login(url, login))
            .locations("classpath:db/migration")
            .placeholders(mapOf("runtimeRole" to MetadataLogins.RUNTIME))
            .target(target)
            .load()
            .migrate()
    }

    private fun runtime(url: String) = JdbcTemplate(login(url, MetadataLogins.RUNTIME))

    private fun administrator(url: String) = JdbcTemplate(login(url, postgres.username))

    private fun login(
        url: String,
        name: String,
    ) = DriverManagerDataSource(url, name, postgres.password)

    private companion object {
        const val OUTSIDER = "split_outsider"
        const val INSUFFICIENT_PRIVILEGE = "42501"
        const val LEGACY_ID = "5b117000-0000-0000-0000-000000000001"
        const val DML_ID = "5b117000-0000-0000-0000-000000000002"

        val CONFIGURATION_HISTORY =
            mapOf(
                "public.system_config_settings" to "policy",
                "public.system_config_revisions" to "actor",
                "public.system_config_commands" to "actor",
                "public.system_config_audit" to "actor",
            )

        /** V77/V78/V79 (#1293, #1337, #1338): least-privilege runtime grants on registry and shared login directory tables. */
        val READ_ONLY =
            setOf(
                "public.pages_source_certifications",
                "public.auth_directory_readiness",
                "public.auth_directory_inventory",
                "public.auth_directory_legacy_registrations",
            )
        val APPEND_ONLY =
            setOf(
                "public.auth_provider_versions",
                "public.auth_registry_audit",
                "public.auth_directory_audit",
                "public.site_operations",
                // V81 (#1239): which writes one OAuth grant decided.
                "public.oauth_write_provenance",
            ) +
                CONFIGURATION_HISTORY.keys
        val NO_DELETE =
            setOf(
                "public.auth_registry_state",
                "public.auth_providers",
                "public.auth_registry_commands",
                "public.shapes",
                "public.pages",
                "public.sites",
                "public.site_content_stores",
                "public.site_continuity",
                "public.auth_provider_namespaces",
                // V79 (#1338): an approval is withdrawn and an entry ended in place, never deleted.
                "public.auth_entry_approvals",
                "public.auth_system_entries",
                // V81 (#1239): registrations, keys and closure receipts end in place, never deleted.
                "public.oauth_system_clients",
                "public.oauth_system_services",
                "public.oauth_system_service_keys",
                "public.oauth_system_delegation_keys",
                "public.oauth_system_admissions",
                "public.oauth_signing_keys",
                "public.oauth_revocations",
                "public.oauth_revocation_targets",
                "public.oauth_issuer_key_commands",
            )
    }
}

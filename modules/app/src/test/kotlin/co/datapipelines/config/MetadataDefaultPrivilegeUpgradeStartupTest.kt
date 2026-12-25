package co.datapipelines.config

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.MetadataLogins
import co.datapipelines.SharedPostgres
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.sql.SQLException
import javax.sql.DataSource

/**
 * Real application start-up on a populated V69 installation where the runtime login is a member of ordinary roles
 * (`near -> far`) and the migration login carries pre-existing default privileges for those roles (#1236,
 * metadata-db.md §7.9):
 *
 * A. Start is refused naming both roles, and a whole-state snapshot proves nothing changed.
 * B. Once the two defaults are revoked (with both memberships kept), the start succeeds and upgrades to V70.
 * C. Objects a later migration creates carry only the owner and the runtime login in `relacl`, with no excess
 *    effective privilege for the runtime login or either role, and `TRUNCATE` is refused directly and after `SET ROLE`.
 * D. A default privilege added in `customer_auth` after the split causes the next start to refuse with history intact.
 *
 * Uses its own logins and roles — never the shared `dp_runtime`/`dp_migrator`, because role memberships are
 * cluster-wide on the shared PostgreSQL container.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class MetadataDefaultPrivilegeUpgradeStartupTest {
    private data class InstallationSnapshot(
        val flywayHistory: List<Map<String, Any?>>,
        val workspaceRow: List<Map<String, Any?>>,
        val migratorDefaults: List<String>,
        val databaseOwner: String,
        val schemaOwners: List<String>,
        val relationOwners: List<String>,
        val memberships: List<String>,
        val customerAuthExists: Boolean,
    )

    private val postgres get() = SharedPostgres.postgres
    private lateinit var url: String
    private lateinit var administrator: JdbcTemplate

    @BeforeAll
    fun installation() {
        url = SharedPostgres.scratchDatabase(DB_NAME)
        administrator = JdbcTemplate(login(postgres.username))
        administrator.execute("DROP ROLE IF EXISTS $NEAR")
        administrator.execute("DROP ROLE IF EXISTS $FAR")
        administrator.execute("CREATE ROLE $NEAR NOLOGIN")
        administrator.execute("CREATE ROLE $FAR NOLOGIN")

        flyway(administrator.dataSource!!).target("$BEFORE_SPLIT").load().migrate()
        administrator.execute(
            "INSERT INTO workspaces (id, name, display_name) VALUES ('$LEGACY_ID', '$LEGACY_NAME', '$LEGACY_DISPLAY')",
        )
        MetadataLogins.provision(url, postgres.username, postgres.password, RUNTIME, MIGRATOR)

        administrator.execute("GRANT $FAR TO $NEAR")
        administrator.execute("GRANT $NEAR TO $RUNTIME")
        administrator.execute("ALTER DEFAULT PRIVILEGES FOR ROLE $MIGRATOR GRANT ALL ON TABLES TO $FAR")
        administrator.execute("ALTER DEFAULT PRIVILEGES FOR ROLE $MIGRATOR IN SCHEMA public GRANT ALL ON SEQUENCES TO $NEAR")
    }

    @AfterAll
    fun cleanUpMemberships() {
        runCatching { administrator.execute("REVOKE $NEAR FROM $RUNTIME") }
        runCatching { administrator.execute("REVOKE $FAR FROM $NEAR") }
    }

    @Test
    @Order(1)
    fun `A - start is refused naming both held roles and leaves the V69 installation untouched`() {
        val before = snapshot()
        newestVersion() shouldBe BEFORE_SPLIT
        before.customerAuthExists shouldBe false
        before.workspaceRow.size shouldBe 1

        val said = startExpectingRefusal()
        println("step A refusal:\n$said")

        said shouldContain DEFAULT_PRIVILEGE_PREFIX
        said shouldContain "$FAR on tables in every schema"
        said shouldContain "$NEAR on sequences in schema public"
        said shouldContain "Run the role provisioning step"
        said shouldNotContain postgres.host + ":"

        val after = snapshot()
        assertSnapshotEqual(before, after)
        newestVersion() shouldBe BEFORE_SPLIT
        after.customerAuthExists shouldBe false
    }

    @Test
    @Order(2)
    fun `B - after revoking the two defaults while keeping both memberships, start succeeds and upgrades`() {
        administrator.execute("ALTER DEFAULT PRIVILEGES FOR ROLE $MIGRATOR REVOKE ALL ON TABLES FROM $FAR")
        administrator.execute("ALTER DEFAULT PRIVILEGES FOR ROLE $MIGRATOR IN SCHEMA public REVOKE ALL ON SEQUENCES FROM $NEAR")

        SpringApplicationBuilder(DatapipelinesApplication::class.java).run(*settings()).close()

        newestVersion() shouldBe LATEST
        flyway(login(MIGRATOR))
            .load()
            .info()
            .pending()
            .size shouldBe 0
        customerAuthExists() shouldBe true
        workspaceRow().single()["display_name"] shouldBe LEGACY_DISPLAY
        heldMemberships() shouldContain "$FAR->$NEAR"
        heldMemberships() shouldContain "$NEAR->$RUNTIME"

        val defaults = migratorDefaults()
        println("step B pg_default_acl:\n" + defaults.joinToString("\n"))
        defaults shouldContainExactly
            listOf(
                "<global> routine grantee=$MIGRATOR privs=EXECUTE",
                "customer_auth sequence grantee=$RUNTIME privs=SELECT,USAGE",
                "customer_auth table grantee=$RUNTIME privs=DELETE,INSERT,SELECT,UPDATE",
                "public sequence grantee=$RUNTIME privs=SELECT,USAGE",
                "public table grantee=$RUNTIME privs=DELETE,INSERT,SELECT,UPDATE",
            )
    }

    @Test
    @Order(3)
    fun `C - later objects belong to the migration login with restricted relacl and effective privileges only`() {
        val migrator = JdbcTemplate(login(MIGRATOR))
        val runtime = JdbcTemplate(login(RUNTIME))
        listOf("public", "customer_auth").forEach { schema ->
            val table = "$schema.later_after_upgrade"
            val sequence = "$schema.later_after_upgrade_seq"
            migrator.execute("CREATE TABLE $table (id BIGSERIAL PRIMARY KEY, label TEXT)")
            migrator.execute("CREATE SEQUENCE $sequence")

            assertOwnerAndAcl(schema, "later_after_upgrade", listOf("$MIGRATOR=arwdDxt/$MIGRATOR", "$RUNTIME=arwd/$MIGRATOR"))
            assertOwnerAndAcl(schema, "later_after_upgrade_seq", listOf("$MIGRATOR=rwU/$MIGRATOR", "$RUNTIME=rU/$MIGRATOR"))
            assertEffectiveTablePrivileges(table)
            assertEffectiveSequencePrivileges(sequence)

            runtime.update("INSERT INTO $table (label) VALUES ('ok')") shouldBe 1
            runtime.queryForObject("SELECT nextval('$sequence')", Long::class.java) shouldBe 1L
            assertTruncateRefused(runtime, table)
            assertTruncateRefusedAfterSetRole(table, NEAR)
        }
    }

    @Test
    @Order(4)
    fun `D - a SELECT default on customer_auth tables for far is refused at the next start with history unchanged`() {
        val historyBefore = flywayHistory()
        try {
            administrator.execute(
                "ALTER DEFAULT PRIVILEGES FOR ROLE $MIGRATOR IN SCHEMA customer_auth GRANT SELECT ON TABLES TO $FAR",
            )
            val said = startExpectingRefusal()
            println("step D refusal:\n$said")

            said shouldContain DEFAULT_PRIVILEGE_PREFIX
            said shouldContain "$FAR on tables in schema customer_auth"
            said shouldContain "Run the role provisioning step"
            said shouldNotContain postgres.host + ":"
            withClue("flyway_schema_history moved on step D refusal") { flywayHistory() shouldBe historyBefore }
        } finally {
            administrator.execute(
                "ALTER DEFAULT PRIVILEGES FOR ROLE $MIGRATOR IN SCHEMA customer_auth REVOKE SELECT ON TABLES FROM $FAR",
            )
        }
    }

    // ------------------------------------------------------------------ assertions

    private fun assertOwnerAndAcl(
        schema: String,
        name: String,
        expectedAcl: List<String>,
    ) {
        val owner =
            administrator.queryForObject(
                """
                SELECT pg_catalog.pg_get_userbyid(c.relowner)
                  FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
                 WHERE n.nspname = ? AND c.relname = ?
                """.trimIndent(),
                String::class.java,
                schema,
                name,
            )
        withClue("$schema.$name owner") { owner shouldBe MIGRATOR }

        val acl =
            administrator.queryForList(
                """
                SELECT entry FROM (
                    SELECT a::text AS entry
                      FROM pg_catalog.pg_class c
                      JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace,
                           unnest(c.relacl) AS a
                     WHERE n.nspname = ? AND c.relname = ?
                ) AS entries
                ORDER BY entry COLLATE "C"
                """.trimIndent(),
                String::class.java,
                schema,
                name,
            )
        println("step C relacl $schema.$name: {${acl.joinToString(",")}}")
        withClue("$schema.$name relacl") { acl shouldContainExactly expectedAcl }
    }

    private fun assertEffectiveTablePrivileges(table: String) {
        val allowed = listOf("SELECT", "INSERT", "UPDATE", "DELETE")
        val forbidden = listOf("TRUNCATE", "REFERENCES", "TRIGGER")
        allowed.forEach { priv ->
            withClue("$RUNTIME $priv on $table") { hasTablePrivilege(RUNTIME, table, priv) shouldBe true }
        }
        forbidden.forEach { priv ->
            withClue("$RUNTIME $priv on $table") { hasTablePrivilege(RUNTIME, table, priv) shouldBe false }
        }
        listOf(NEAR, FAR).forEach { role ->
            (allowed + forbidden).forEach { priv ->
                withClue("$role $priv on $table") { hasTablePrivilege(role, table, priv) shouldBe false }
            }
        }
    }

    private fun assertEffectiveSequencePrivileges(sequence: String) {
        listOf("USAGE", "SELECT").forEach { priv ->
            withClue("$RUNTIME $priv on $sequence") { hasSequencePrivilege(RUNTIME, sequence, priv) shouldBe true }
        }
        withClue("$RUNTIME UPDATE on $sequence") { hasSequencePrivilege(RUNTIME, sequence, "UPDATE") shouldBe false }
        listOf(NEAR, FAR).forEach { role ->
            listOf("USAGE", "SELECT", "UPDATE").forEach { priv ->
                withClue("$role $priv on $sequence") { hasSequencePrivilege(role, sequence, priv) shouldBe false }
            }
        }
    }

    private fun assertTruncateRefused(
        runtime: JdbcTemplate,
        table: String,
    ) {
        val refusal = shouldThrow<DataAccessException> { runtime.execute("TRUNCATE $table") }
        withClue("$RUNTIME TRUNCATE $table -> ${refusal.mostSpecificCause.message}") {
            (refusal.mostSpecificCause as SQLException).sqlState shouldBe INSUFFICIENT_PRIVILEGE
        }
    }

    private fun assertTruncateRefusedAfterSetRole(
        table: String,
        role: String,
    ) {
        login(RUNTIME).connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("SET ROLE $role")
                val activeRole =
                    statement.executeQuery("SELECT current_user").use { rs ->
                        rs.next()
                        rs.getString(1)
                    }
                withClue("active role after SET ROLE") { activeRole shouldBe role }
                val refusal = shouldThrow<SQLException> { statement.execute("TRUNCATE $table") }
                withClue("$RUNTIME after SET ROLE $role: TRUNCATE $table -> ${refusal.message}") {
                    refusal.sqlState shouldBe INSUFFICIENT_PRIVILEGE
                }
            }
        }
    }

    private fun assertSnapshotEqual(
        before: InstallationSnapshot,
        after: InstallationSnapshot,
    ) {
        withClue("flyway_schema_history changed") { after.flywayHistory shouldBe before.flywayHistory }
        withClue("workspace row changed") { after.workspaceRow shouldBe before.workspaceRow }
        withClue("pg_default_acl changed") { after.migratorDefaults shouldBe before.migratorDefaults }
        withClue("database owner changed") { after.databaseOwner shouldBe before.databaseOwner }
        withClue("schema owners changed") { after.schemaOwners shouldBe before.schemaOwners }
        withClue("relation owners changed") { after.relationOwners shouldBe before.relationOwners }
        withClue("memberships changed") { after.memberships shouldBe before.memberships }
        withClue("customer_auth existence changed") { after.customerAuthExists shouldBe before.customerAuthExists }
    }

    // ------------------------------------------------------------------ snapshot & queries

    private fun snapshot(): InstallationSnapshot =
        InstallationSnapshot(
            flywayHistory = flywayHistory(),
            workspaceRow = workspaceRow(),
            migratorDefaults = migratorDefaults(),
            databaseOwner = databaseOwner(),
            schemaOwners = schemaOwners(),
            relationOwners = relationOwners(),
            memberships = allMemberships(),
            customerAuthExists = customerAuthExists(),
        )

    private fun databaseOwner(): String =
        administrator.queryForObject(
            "SELECT datname || '=' || pg_catalog.pg_get_userbyid(datdba) " +
                "FROM pg_catalog.pg_database WHERE datname = current_database()",
            String::class.java,
        )!!

    private fun schemaOwners(): List<String> =
        administrator
            .queryForList(
                """
                SELECT entry FROM (
                    SELECT nspname || '=' || pg_catalog.pg_get_userbyid(nspowner) AS entry
                      FROM pg_catalog.pg_namespace
                ) AS schemas
                ORDER BY entry COLLATE "C"
                """.trimIndent(),
                String::class.java,
            ).map { checkNotNull(it) { "a catalog read renders every row as text" } }

    private fun relationOwners(): List<String> =
        administrator
            .queryForList(
                """
                SELECT entry FROM (
                    SELECT n.nspname || '.' || c.relname || ':' || c.relkind::text || '=' ||
                           pg_catalog.pg_get_userbyid(c.relowner) AS entry
                      FROM pg_catalog.pg_class c
                      JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
                     WHERE n.nspname NOT LIKE 'pg\_%' AND n.nspname <> 'information_schema'
                ) AS relations
                ORDER BY entry COLLATE "C"
                """.trimIndent(),
                String::class.java,
            ).map { checkNotNull(it) { "a catalog read renders every row as text" } }

    private fun allMemberships(): List<String> =
        administrator
            .queryForList(
                """
                SELECT entry FROM (
                    SELECT r.rolname || '->' || u.rolname || ' by ' || g.rolname ||
                           ' admin=' || m.admin_option || ' inherit=' || m.inherit_option ||
                           ' set=' || m.set_option AS entry
                      FROM pg_catalog.pg_auth_members m
                      JOIN pg_catalog.pg_roles r ON r.oid = m.roleid
                      JOIN pg_catalog.pg_roles u ON u.oid = m.member
                      JOIN pg_catalog.pg_roles g ON g.oid = m.grantor
                ) AS memberships
                ORDER BY entry COLLATE "C"
                """.trimIndent(),
                String::class.java,
            ).map { checkNotNull(it) { "a catalog read renders every row as text" } }

    private fun migratorDefaults(): List<String> =
        administrator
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
                           CASE WHEN a.grantee = 0 THEN 'PUBLIC' ELSE pg_catalog.pg_get_userbyid(a.grantee) END ||
                           ' privs=' || string_agg(a.privilege_type, ',' ORDER BY a.privilege_type COLLATE "C") AS entry
                      FROM pg_catalog.pg_default_acl d
                      LEFT JOIN pg_catalog.pg_namespace n ON n.oid = d.defaclnamespace
                      JOIN LATERAL pg_catalog.aclexplode(d.defaclacl) a ON true
                     WHERE d.defaclrole = ?::regrole
                     GROUP BY n.nspname, d.defaclobjtype, a.grantee
                ) AS defaults
                ORDER BY entry COLLATE "C"
                """.trimIndent(),
                String::class.java,
                MIGRATOR,
            ).map { checkNotNull(it) { "a catalog read renders every row as text" } }

    private fun heldMemberships(): List<String> =
        administrator
            .queryForList(
                """
                SELECT r.rolname || '->' || u.rolname
                  FROM pg_catalog.pg_auth_members m
                  JOIN pg_catalog.pg_roles r ON r.oid = m.roleid
                  JOIN pg_catalog.pg_roles u ON u.oid = m.member
                 ORDER BY 1
                """.trimIndent(),
                String::class.java,
            ).map { checkNotNull(it) { "a catalog read renders every row as text" } }

    private fun flywayHistory(): List<Map<String, Any?>> =
        administrator.queryForList("SELECT * FROM flyway_schema_history ORDER BY installed_rank")

    private fun workspaceRow(): List<Map<String, Any?>> =
        administrator.queryForList("SELECT id::text, name, display_name FROM workspaces WHERE id = '$LEGACY_ID'")

    private fun newestVersion(): Int =
        administrator.queryForObject(
            "SELECT max(version::int) FROM flyway_schema_history WHERE success AND version IS NOT NULL",
            Int::class.java,
        ) ?: 0

    private fun customerAuthExists(): Boolean =
        (
            administrator.queryForObject(
                "SELECT count(*) FROM pg_catalog.pg_namespace WHERE nspname = 'customer_auth'",
                Int::class.java,
            ) ?: 0
        ) > 0

    private fun hasTablePrivilege(
        role: String,
        table: String,
        privilege: String,
    ): Boolean =
        administrator.queryForObject(
            "SELECT pg_catalog.has_table_privilege(?, ?, ?)",
            Boolean::class.java,
            role,
            table,
            privilege,
        )!!

    private fun hasSequencePrivilege(
        role: String,
        sequence: String,
        privilege: String,
    ): Boolean =
        administrator.queryForObject(
            "SELECT pg_catalog.has_sequence_privilege(?, ?, ?)",
            Boolean::class.java,
            role,
            sequence,
            privilege,
        )!!

    // ------------------------------------------------------------------ boot helpers

    private fun startExpectingRefusal(): String {
        val failure =
            shouldThrow<Exception> {
                SpringApplicationBuilder(DatapipelinesApplication::class.java).run(*settings()).close()
            }
        return generateSequence<Throwable>(failure) { it.cause }.last().message.orEmpty()
    }

    private fun settings() =
        arrayOf(
            "--server.port=0",
            "--management.server.port=0",
            "--spring.datasource.url=$url",
            "--spring.datasource.username=$RUNTIME",
            "--spring.datasource.password=${postgres.password}",
            "--spring.flyway.user=$MIGRATOR",
            "--spring.flyway.password=${postgres.password}",
            "--datapipelines.redis.host=${SharedRedis.host}",
            "--datapipelines.redis.port=${SharedRedis.port}",
            "--datapipelines.redis.password=${SharedRedis.PASSWORD}",
            "--datapipelines.jwt.secret=$SECRET",
            "--datapipelines.db.encryption-key=$SECRET",
            "--datapipelines.auth.local.enabled=true",
        )

    private fun flyway(dataSource: DataSource) =
        Flyway
            .configure()
            .dataSource(dataSource)
            .locations("classpath:db/migration")
            .placeholders(mapOf("runtimeRole" to RUNTIME))

    private fun login(name: String): DataSource = DriverManagerDataSource(url, name, postgres.password)

    private companion object {
        const val DB_NAME = "metadata_default_acl_upgrade"
        const val RUNTIME = "defacl_upgrade_runtime"
        const val MIGRATOR = "defacl_upgrade_migrator"
        const val NEAR = "defacl_upgrade_near"
        const val FAR = "defacl_upgrade_far"
        const val BEFORE_SPLIT = 69
        const val SPLIT = 70
        const val LATEST = 79
        const val INSUFFICIENT_PRIVILEGE = "42501"
        const val LEGACY_ID = "5b117000-0000-0000-0000-000000000055"
        const val LEGACY_NAME = "legacy_defacl"
        const val LEGACY_DISPLAY = "Before the split"
        const val DEFAULT_PRIVILEGE_PREFIX =
            "the migration login's default privileges name a role the runtime login is a member of " +
                "(revoke the default privilege or the membership): "
        private val SECRET = ConfigSnapshots.secret(32)
    }
}

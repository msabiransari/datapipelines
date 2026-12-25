package co.datapipelines.config

import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.testcontainers.containers.Container
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.MountableFile
import java.io.File
import java.sql.DriverManager

/**
 * Runs the SHIPPED `deploy/postgres/provision-roles.sh sample` script inside a dedicated PostgreSQL 16 container
 * (#1236, deployment.md §4.1.1).
 *
 * Per-class container by design (DEVELOPMENT.md §9.1): this suite's subject is cluster-wide roles, memberships and
 * database ownership snapshots, which must not share cluster state with other suites.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SampleRoleProvisioningIntegrationTest {
    private val postgres: PostgreSQLContainer =
        PostgreSQLContainer("postgres:16-alpine")
            .withDatabaseName(META_DB)
            .withUsername(ADMIN)
            .withPassword(ADMIN_PASSWORD)

    private lateinit var adminMeta: JdbcTemplate

    @BeforeAll
    fun startAndProvisionMetadata() {
        postgres.start()
        val deployPostgres = File(repoRoot(), "deploy/postgres")
        listOf("provision-roles.sh", "login.sql", "ownership.sql").forEach { name ->
            val file = File(deployPostgres, name)
            check(file.isFile) { "missing shipped provisioning file: ${file.absolutePath}" }
            postgres.copyFileToContainer(MountableFile.forHostPath(file.toPath()), "/opt/postgres-roles/$name")
        }
        adminMeta = jdbc(META_DB, ADMIN, ADMIN_PASSWORD)
        adminMeta.execute("CREATE TABLE public.meta_probe (id SERIAL PRIMARY KEY, label TEXT)")

        val init =
            runScript(
                mode = "metadata",
                env =
                    mapOf(
                        "SPRING_DATASOURCE_USERNAME" to RUNTIME,
                        "SPRING_DATASOURCE_PASSWORD" to RUNTIME_PASSWORD,
                        "SPRING_FLYWAY_USER" to MIGRATOR,
                        "SPRING_FLYWAY_PASSWORD" to MIGRATOR_PASSWORD,
                    ),
            )
        withClue("metadata provisioning failed: ${init.stdout}\n${init.stderr}") { init.exitCode shouldBe 0 }
        adminMeta.queryForObject(
            "SELECT pg_get_userbyid(datdba) FROM pg_database WHERE datname = ?",
            String::class.java,
            META_DB,
        ) shouldBe MIGRATOR
    }

    @AfterAll
    fun stop() {
        postgres.stop()
    }

    // ------------------------------------------------------------------ rejected cases

    @ParameterizedTest
    @ValueSource(strings = [RUNTIME, MIGRATOR, ADMIN])
    fun `reader matching a protected identity is refused with state unchanged`(reader: String) {
        assertRefused(
            overrides = mapOf("SAMPLE_DB_USER" to reader),
            expectedVariable = "SAMPLE_DB_USER",
            expectedAbsentRole = LOADER,
        )
    }

    @ParameterizedTest
    @ValueSource(strings = [RUNTIME, MIGRATOR, ADMIN])
    fun `loader matching a protected identity is refused with state unchanged`(loader: String) {
        assertRefused(
            overrides = mapOf("SAMPLE_PG_PROVISION_USER" to loader),
            expectedVariable = "SAMPLE_PG_PROVISION_USER",
        )
    }

    @Test
    fun `loader equal to reader is refused with state unchanged`() {
        assertRefused(
            overrides = mapOf("SAMPLE_PG_PROVISION_USER" to "same_sample_login", "SAMPLE_DB_USER" to "same_sample_login"),
            expectedVariable = "SAMPLE_PG_PROVISION_USER",
            expectedAbsentRole = "same_sample_login",
        )
    }

    @Test
    fun `sample database equal to metadata database is refused with owner and state unchanged`() {
        assertRefused(
            overrides = mapOf("SAMPLE_PG_DB" to META_DB),
            expectedVariable = "SAMPLE_PG_DB",
            expectedAbsentRole = LOADER,
        )
        adminMeta.queryForObject(
            "SELECT pg_get_userbyid(datdba) FROM pg_database WHERE datname = ?",
            String::class.java,
            META_DB,
        ) shouldBe MIGRATOR
    }

    @Test
    fun `sample database owned by a metadata login is refused with state unchanged`() {
        val ownedByMigrator = "migrator_owned_db"
        adminMeta.execute("""CREATE DATABASE "$ownedByMigrator" OWNER "$MIGRATOR"""")
        try {
            assertRefused(
                overrides = mapOf("SAMPLE_PG_DB" to ownedByMigrator),
                expectedVariable = "SAMPLE_PG_DB",
                expectedAbsentRole = LOADER,
            )
        } finally {
            adminMeta.execute("""DROP DATABASE IF EXISTS "$ownedByMigrator" WITH (FORCE)""")
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["SPRING_DATASOURCE_USERNAME", "SPRING_FLYWAY_USER"])
    fun `missing metadata login name is refused with state unchanged`(missingKey: String) {
        assertRefused(
            omit = setOf(missingKey),
            expectedVariable = missingKey,
            expectedAbsentRole = LOADER,
        )
    }

    @Test
    fun `existing reader that is a member of runtime login is refused with state unchanged`() {
        val reader = "reader_in_runtime"
        val middle = "reader_mid_group"
        adminMeta.execute("CREATE ROLE $middle NOLOGIN")
        adminMeta.execute("CREATE ROLE $reader LOGIN PASSWORD '$READER_PASSWORD'")
        adminMeta.execute("GRANT $RUNTIME TO $middle")
        adminMeta.execute("GRANT $middle TO $reader")
        try {
            assertRefused(
                overrides = mapOf("SAMPLE_DB_USER" to reader),
                expectedVariable = "SAMPLE_DB_USER",
                expectedAbsentRole = LOADER,
            )
        } finally {
            adminMeta.execute("DROP ROLE IF EXISTS $reader")
            adminMeta.execute("DROP ROLE IF EXISTS $middle")
        }
    }

    @Test
    fun `existing loader that is a member of runtime login is refused with state unchanged`() {
        val loader = "loader_in_runtime"
        adminMeta.execute("CREATE ROLE $loader LOGIN PASSWORD '$LOADER_PASSWORD'")
        adminMeta.execute("GRANT $RUNTIME TO $loader")
        try {
            assertRefused(
                overrides = mapOf("SAMPLE_PG_PROVISION_USER" to loader),
                expectedVariable = "SAMPLE_PG_PROVISION_USER",
            )
        } finally {
            adminMeta.execute("DROP ROLE IF EXISTS $loader")
        }
    }

    @ParameterizedTest
    @CsvSource(
        "SUPERUSER,reader_super",
        "CREATEDB,reader_createdb",
        "CREATEROLE,reader_createrole",
        "REPLICATION,reader_repl",
        "BYPASSRLS,reader_bypassrls",
    )
    fun `existing reader with elevated attribute is refused with state unchanged`(
        attribute: String,
        reader: String,
    ) {
        adminMeta.execute("CREATE ROLE $reader LOGIN $attribute PASSWORD '$READER_PASSWORD'")
        try {
            assertRefused(
                overrides = mapOf("SAMPLE_DB_USER" to reader),
                expectedVariable = "SAMPLE_DB_USER",
                expectedAbsentRole = LOADER,
            )
        } finally {
            adminMeta.execute("DROP ROLE IF EXISTS $reader")
        }
    }

    // ------------------------------------------------------------------ accepted cases

    @Test
    fun `fresh install creates loader with CREATEDB and CREATEROLE and not superuser`() {
        val freshLoader = "dp_fresh_loader"
        val freshReader = "dp_fresh_reader"
        val freshDb = "dp_fresh_trips"
        try {
            val result =
                runSample(
                    overrides =
                        mapOf(
                            "SAMPLE_PG_PROVISION_USER" to freshLoader,
                            "SAMPLE_DB_USER" to freshReader,
                            "SAMPLE_PG_DB" to freshDb,
                        ),
                )
            withClue("${result.stdout}\n${result.stderr}") { result.exitCode shouldBe 0 }
            assertNoSecretsInOutput(result)

            val attrs =
                adminMeta.queryForMap(
                    "SELECT rolcanlogin, rolsuper, rolcreatedb, rolcreaterole, rolreplication, rolbypassrls " +
                        "FROM pg_roles WHERE rolname = ?",
                    freshLoader,
                )
            attrs["rolcanlogin"] shouldBe true
            attrs["rolsuper"] shouldBe false
            attrs["rolcreatedb"] shouldBe true
            attrs["rolcreaterole"] shouldBe true
            attrs["rolreplication"] shouldBe false
            attrs["rolbypassrls"] shouldBe false
            canConnect(META_DB, freshLoader, LOADER_PASSWORD) shouldBe true
        } finally {
            adminMeta.execute("DROP ROLE IF EXISTS $freshLoader")
        }
    }

    @Test
    fun `refresh hands administrator sample database and reader to loader and second run changes nothing`() {
        val refreshLoader = "dp_refresh_loader"
        val refreshReader = "dp_refresh_reader"
        val refreshDb = "dp_refresh_trips"
        adminMeta.execute("""CREATE DATABASE "$refreshDb" OWNER "$ADMIN"""")
        adminMeta.execute("CREATE ROLE $refreshReader LOGIN PASSWORD '$READER_PASSWORD'")
        val sampleAdmin = jdbc(refreshDb, ADMIN, ADMIN_PASSWORD)
        sampleAdmin.execute("CREATE TABLE public.trips (id SERIAL PRIMARY KEY, fare NUMERIC)")
        sampleAdmin.execute("CREATE SEQUENCE public.trip_seq")
        val env =
            mapOf(
                "SAMPLE_PG_PROVISION_USER" to refreshLoader,
                "SAMPLE_DB_USER" to refreshReader,
                "SAMPLE_PG_DB" to refreshDb,
            )
        try {
            val first = runSample(overrides = env)
            withClue("${first.stdout}\n${first.stderr}") { first.exitCode shouldBe 0 }
            assertNoSecretsInOutput(first)

            adminMeta.queryForObject(
                "SELECT pg_get_userbyid(datdba) FROM pg_database WHERE datname = ?",
                String::class.java,
                refreshDb,
            ) shouldBe refreshLoader
            objectOwners(sampleAdmin) shouldContain "table public.trips owner=$refreshLoader"
            objectOwners(sampleAdmin) shouldContain "sequence public.trip_seq owner=$refreshLoader"
            adminMeta.queryForObject(
                """
                SELECT bool_or(m.admin_option)
                  FROM pg_auth_members m
                  JOIN pg_roles r ON r.oid = m.roleid
                  JOIN pg_roles u ON u.oid = m.member
                 WHERE r.rolname = ? AND u.rolname = ?
                """.trimIndent(),
                Boolean::class.java,
                refreshReader,
                refreshLoader,
            ) shouldBe true

            val afterFirst = snapshot(extraDbs = listOf(refreshDb))
            val second = runSample(overrides = env)
            withClue("${second.stdout}\n${second.stderr}") { second.exitCode shouldBe 0 }
            assertNoSecretsInOutput(second)

            val afterSecond = snapshot(extraDbs = listOf(refreshDb))
            // login.sql sets the loader's password on each run (fresh SCRAM salt); every attribute, membership,
            // database owner, object owner and every other role's password hash must be identical.
            assertSnapshotEqual(afterFirst, afterSecond, allowPasswordRefreshFor = setOf(refreshLoader))
            canConnect(refreshDb, refreshLoader, LOADER_PASSWORD) shouldBe true
        } finally {
            adminMeta.execute("""DROP DATABASE IF EXISTS "$refreshDb" WITH (FORCE)""")
            adminMeta.execute("DROP ROLE IF EXISTS $refreshReader")
            adminMeta.execute("DROP ROLE IF EXISTS $refreshLoader")
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun assertRefused(
        overrides: Map<String, String> = emptyMap(),
        omit: Set<String> = emptySet(),
        expectedVariable: String,
        expectedAbsentRole: String? = null,
    ) {
        val before = snapshot()
        val result = runSample(overrides = overrides, omit = omit)
        val after = snapshot()

        assertSnapshotEqual(before, after)
        if (expectedAbsentRole != null) {
            adminMeta.queryForObject(
                "SELECT count(*) FROM pg_roles WHERE rolname = ?",
                Int::class.java,
                expectedAbsentRole,
            ) shouldBe 0
        }
        withClue("expected non-zero exit; stdout=${result.stdout}\nstderr=${result.stderr}") {
            result.exitCode shouldNotBe 0
        }
        val combined = result.stdout + "\n" + result.stderr
        withClue("expected variable $expectedVariable in output:\n$combined") {
            combined shouldContain expectedVariable
        }
        assertNoSecretsInOutput(result)
    }

    private fun assertNoSecretsInOutput(result: Container.ExecResult) {
        val combined = result.stdout + "\n" + result.stderr
        listOf(ADMIN_PASSWORD, RUNTIME_PASSWORD, MIGRATOR_PASSWORD, LOADER_PASSWORD, READER_PASSWORD, "SCRAM-SHA-256").forEach {
            combined shouldNotContain it
        }
    }

    private fun runSample(
        overrides: Map<String, String> = emptyMap(),
        omit: Set<String> = emptySet(),
    ): Container.ExecResult {
        val base =
            linkedMapOf(
                "SPRING_DATASOURCE_USERNAME" to RUNTIME,
                "SPRING_FLYWAY_USER" to MIGRATOR,
                "SAMPLE_PG_PROVISION_USER" to LOADER,
                "SAMPLE_PG_PROVISION_PASSWORD" to LOADER_PASSWORD,
                "SAMPLE_PG_DB" to SAMPLE_DB,
                "SAMPLE_DB_USER" to READER,
            )
        base.putAll(overrides)
        omit.forEach(base::remove)
        return runScript(mode = "sample", env = base)
    }

    private fun runScript(
        mode: String,
        env: Map<String, String>,
    ): Container.ExecResult {
        val fullEnv =
            linkedMapOf(
                "PGHOST" to "127.0.0.1",
                "PGPORT" to "5432",
                "PGUSER" to ADMIN,
                "PGPASSWORD" to ADMIN_PASSWORD,
                "PGDATABASE" to META_DB,
            )
        fullEnv.putAll(env)
        val command =
            buildList {
                add("env")
                add("-i")
                add("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
                fullEnv.forEach { (k, v) -> add("$k=$v") }
                add("/bin/sh")
                add("/opt/postgres-roles/provision-roles.sh")
                add(mode)
            }
        return postgres.execInContainer(*command.toTypedArray())
    }

    private data class ClusterSnapshot(
        val roleAttributes: List<String>,
        val passwordHashes: Map<String, String?>,
        val memberships: List<String>,
        val databaseOwners: List<String>,
        val objectOwnersByDb: Map<String, List<String>>,
    )

    private fun snapshot(extraDbs: List<String> = emptyList()): ClusterSnapshot {
        val roleAttributes =
            adminMeta
                .queryForList(
                    """
                    SELECT rolname || ':' || rolsuper || ',' || rolinherit || ',' || rolcreaterole || ',' ||
                           rolcreatedb || ',' || rolcanlogin || ',' || rolreplication || ',' || rolbypassrls
                      FROM pg_catalog.pg_roles
                     ORDER BY rolname COLLATE "C"
                    """.trimIndent(),
                    String::class.java,
                ).map { checkNotNull(it) { "a catalog read renders every row as text" } }
        val hashes = linkedMapOf<String, String?>()
        adminMeta.query(
            """SELECT rolname, rolpassword FROM pg_catalog.pg_authid ORDER BY rolname COLLATE "C"""",
        ) { rs ->
            hashes[rs.getString(1)] = rs.getString(2)
        }
        val memberships =
            adminMeta
                .queryForList(
                    """
                    SELECT entry FROM (
                        SELECT r.rolname || '->' || u.rolname || ' by ' || g.rolname ||
                               ' admin=' || m.admin_option || ' inherit=' || m.inherit_option || ' set=' || m.set_option AS entry
                          FROM pg_catalog.pg_auth_members m
                          JOIN pg_catalog.pg_roles r ON r.oid = m.roleid
                          JOIN pg_catalog.pg_roles u ON u.oid = m.member
                          JOIN pg_catalog.pg_roles g ON g.oid = m.grantor
                    ) AS memberships
                     ORDER BY entry COLLATE "C"
                    """.trimIndent(),
                    String::class.java,
                ).map { checkNotNull(it) { "a catalog read renders every row as text" } }
        val databaseOwners =
            adminMeta
                .queryForList(
                    """
                    SELECT datname || '=' || pg_catalog.pg_get_userbyid(datdba)
                      FROM pg_catalog.pg_database
                     ORDER BY datname COLLATE "C"
                    """.trimIndent(),
                    String::class.java,
                ).map { checkNotNull(it) { "a catalog read renders every row as text" } }
        val ownersByDb =
            (listOf(META_DB) + extraDbs).associateWith { db ->
                objectOwners(jdbc(db, ADMIN, ADMIN_PASSWORD))
            }
        return ClusterSnapshot(roleAttributes, hashes, memberships, databaseOwners, ownersByDb)
    }

    private fun assertSnapshotEqual(
        before: ClusterSnapshot,
        after: ClusterSnapshot,
        allowPasswordRefreshFor: Set<String> = emptySet(),
    ) {
        withClue("role attributes changed") { after.roleAttributes shouldBe before.roleAttributes }
        withClue("memberships changed") { after.memberships shouldBe before.memberships }
        withClue("database owners changed") { after.databaseOwners shouldBe before.databaseOwners }
        withClue("object owners changed") { after.objectOwnersByDb shouldBe before.objectOwnersByDb }
        val changedPasswords =
            (before.passwordHashes.keys + after.passwordHashes.keys)
                .filter { role -> role !in allowPasswordRefreshFor && before.passwordHashes[role] != after.passwordHashes[role] }
                .sorted()
        withClue("password hash state was different for roles: $changedPasswords") {
            changedPasswords shouldBe emptyList()
        }
    }

    private fun objectOwners(db: JdbcTemplate): List<String> =
        db
            .queryForList(
                """
                SELECT entry FROM (
                    SELECT 'schema ' || n.nspname || ' owner=' || pg_catalog.pg_get_userbyid(n.nspowner) AS entry
                      FROM pg_catalog.pg_namespace n
                     WHERE n.nspname IN ('public', 'customer_auth')
                    UNION ALL
                    SELECT CASE c.relkind WHEN 'S' THEN 'sequence ' ELSE 'table ' END ||
                           n.nspname || '.' || c.relname || ' owner=' || pg_catalog.pg_get_userbyid(c.relowner)
                      FROM pg_catalog.pg_class c
                      JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
                     WHERE n.nspname IN ('public', 'customer_auth') AND c.relkind IN ('r', 'p', 'v', 'm', 'f', 'S')
                    UNION ALL
                    SELECT 'routine ' || p.oid::regprocedure::text || ' owner=' || pg_catalog.pg_get_userbyid(p.proowner)
                      FROM pg_catalog.pg_proc p
                      JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
                     WHERE n.nspname IN ('public', 'customer_auth')
                    UNION ALL
                    SELECT 'type ' || t.oid::regtype::text || ' owner=' || pg_catalog.pg_get_userbyid(t.typowner)
                      FROM pg_catalog.pg_type t
                      JOIN pg_catalog.pg_namespace n ON n.oid = t.typnamespace
                      LEFT JOIN pg_catalog.pg_class c ON c.oid = t.typrelid
                     WHERE n.nspname IN ('public', 'customer_auth')
                       AND (t.typtype IN ('e', 'd', 'r') OR c.relkind = 'c')
                ) AS owners
                ORDER BY entry COLLATE "C"
                """.trimIndent(),
                String::class.java,
            ).map { checkNotNull(it) { "a catalog read renders every row as text" } }

    private fun jdbc(
        db: String,
        user: String,
        password: String,
    ): JdbcTemplate {
        val url = postgres.jdbcUrl.substringBefore('?').substringBeforeLast('/') + "/$db"
        return JdbcTemplate(DriverManagerDataSource(url, user, password))
    }

    private fun canConnect(
        db: String,
        user: String,
        password: String,
    ): Boolean {
        val url = postgres.jdbcUrl.substringBefore('?').substringBeforeLast('/') + "/$db"
        return runCatching {
            DriverManager.getConnection(url, user, password).use { conn ->
                conn.createStatement().use { st -> st.executeQuery("SELECT 1").use { it.next() } }
            }
        }.getOrDefault(false)
    }

    private fun repoRoot(): File =
        generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }

    private companion object {
        const val META_DB = "datapipelines"
        const val ADMIN = "dp_admin"
        const val ADMIN_PASSWORD = "admin-secret-value-1236"
        const val RUNTIME = "dp_runtime"
        const val RUNTIME_PASSWORD = "runtime-secret-value-1236"
        const val MIGRATOR = "dp_migrator"
        const val MIGRATOR_PASSWORD = "migrator-secret-value-1236"
        const val LOADER = "dp_sample_loader"
        const val LOADER_PASSWORD = "loader-secret-value-1236"
        const val READER = "dp_demo_ro"
        const val READER_PASSWORD = "reader-secret-value-1236"
        const val SAMPLE_DB = "dp_sample_trips"
    }
}

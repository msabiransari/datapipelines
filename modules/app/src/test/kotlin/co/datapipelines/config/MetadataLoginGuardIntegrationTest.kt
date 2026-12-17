package co.datapipelines.config

import co.datapipelines.MetadataLogins
import co.datapipelines.SharedPostgres
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import javax.sql.DataSource

/**
 * [MetadataLoginGuard] against a real PostgreSQL and the real Flyway (#1236, metadata-db.md §7.9): an installation at
 * the last migration BEFORE the split, provisioned, then spoiled one way at a time.
 *
 * Each spoiled installation must be refused naming what is wrong, with its migration history exactly as it was; each
 * is then put right again, and the last case shows the same database migrating once nothing is wrong with it.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class MetadataLoginGuardIntegrationTest {
    /** One thing wrong with the installation: how it is done and undone as the administrator, and what names it. */
    data class Fault(
        val name: String,
        val plant: List<String>,
        val restore: List<String>,
        val said: String,
    ) {
        override fun toString() = name
    }

    private lateinit var url: String
    private lateinit var administrator: JdbcTemplate

    @BeforeAll
    fun installation() {
        url = SharedPostgres.scratchDatabase("metadata_login_guard")
        val postgres = SharedPostgres.postgres
        administrator = JdbcTemplate(DriverManagerDataSource(url, postgres.username, postgres.password))
        administrator.execute("DROP ROLE IF EXISTS $BETWEEN")
        administrator.execute("CREATE ROLE $BETWEEN NOLOGIN")
        administrator.execute("DROP ROLE IF EXISTS $FAR")
        administrator.execute("CREATE ROLE $FAR NOLOGIN")
        // Before the split: one login, the administrator, ran every migration and owned all of it.
        flyway(administrator.dataSource!!).target("$BEFORE_SPLIT").load().migrate()
        MetadataLogins.provision(url, postgres.username, postgres.password, RUNTIME, MIGRATOR)
    }

    @ParameterizedTest
    @MethodSource("faults")
    @Order(2)
    fun `a spoiled installation is refused by name, before any migration runs`(fault: Fault) {
        refusesUntilRestored(fault, BEFORE_SPLIT)
    }

    @Test
    @Order(2)
    fun `a runtime login that does not exist is refused`() {
        shouldThrow<IllegalStateException> { start(runtime = "guard_nobody", pool = login(RUNTIME)) }.message shouldContain "does not exist"
        version() shouldBe BEFORE_SPLIT
    }

    @Test
    @Order(2)
    fun `an application pool that signs in as someone else is refused`() {
        shouldThrow<IllegalStateException> { start(pool = login(MIGRATOR)) }.message shouldContain
            "signs in as a login other than spring.datasource.username"
        version() shouldBe BEFORE_SPLIT
    }

    @Test
    @Order(1)
    fun `a membership in a plain role with no default privilege is allowed`() {
        try {
            administrator.execute("GRANT $BETWEEN TO $RUNTIME")
            problemsNow() shouldBe emptyList()
            version() shouldBe BEFORE_SPLIT
        } finally {
            administrator.execute("REVOKE $BETWEEN FROM $RUNTIME")
        }
    }

    @Test
    @Order(1)
    fun `a default privilege for a role the runtime login is not in is allowed`() {
        try {
            administrator.execute("ALTER DEFAULT PRIVILEGES FOR ROLE $MIGRATOR GRANT ALL ON TABLES TO $FAR")
            administrator.execute("ALTER DEFAULT PRIVILEGES FOR ROLE $MIGRATOR IN SCHEMA public GRANT ALL ON SEQUENCES TO $FAR")
            problemsNow() shouldBe emptyList()
            version() shouldBe BEFORE_SPLIT
        } finally {
            administrator.execute("ALTER DEFAULT PRIVILEGES FOR ROLE $MIGRATOR IN SCHEMA public REVOKE ALL ON SEQUENCES FROM $FAR")
            administrator.execute("ALTER DEFAULT PRIVILEGES FOR ROLE $MIGRATOR REVOKE ALL ON TABLES FROM $FAR")
        }
    }

    @Test
    @Order(1)
    fun `at V69, defaults of ALL on tables and sequences for PUBLIC and the runtime login are allowed`() {
        val targets = "PUBLIC, $RUNTIME"
        try {
            administrator.execute("ALTER DEFAULT PRIVILEGES FOR ROLE $MIGRATOR GRANT ALL ON TABLES TO $targets")
            administrator.execute("ALTER DEFAULT PRIVILEGES FOR ROLE $MIGRATOR GRANT ALL ON SEQUENCES TO $targets")
            administrator.execute("ALTER DEFAULT PRIVILEGES FOR ROLE $MIGRATOR IN SCHEMA public GRANT ALL ON TABLES TO $targets")
            administrator.execute("ALTER DEFAULT PRIVILEGES FOR ROLE $MIGRATOR IN SCHEMA public GRANT ALL ON SEQUENCES TO $targets")
            problemsNow() shouldBe emptyList()
            version() shouldBe BEFORE_SPLIT
        } finally {
            administrator.execute("ALTER DEFAULT PRIVILEGES FOR ROLE $MIGRATOR IN SCHEMA public REVOKE ALL ON SEQUENCES FROM $targets")
            administrator.execute("ALTER DEFAULT PRIVILEGES FOR ROLE $MIGRATOR IN SCHEMA public REVOKE ALL ON TABLES FROM $targets")
            administrator.execute("ALTER DEFAULT PRIVILEGES FOR ROLE $MIGRATOR REVOKE ALL ON SEQUENCES FROM $targets")
            administrator.execute("ALTER DEFAULT PRIVILEGES FOR ROLE $MIGRATOR REVOKE ALL ON TABLES FROM $targets")
        }
    }

    @Test
    @Order(3)
    fun `the same installation migrates once nothing is wrong, and starts again after`() {
        start()
        version() shouldBe LATEST
        start()
        version() shouldBe LATEST
    }

    @ParameterizedTest
    @MethodSource("faultsAfterTheSplit")
    @Order(4)
    fun `an installation spoiled after the split is refused at its next start`(fault: Fault) {
        refusesUntilRestored(fault, LATEST)
    }

    private fun refusesUntilRestored(
        fault: Fault,
        version: Int,
    ) {
        val history = history()
        try {
            fault.plant.forEach(administrator::execute)
            val refusal = shouldThrow<IllegalStateException> { start() }.message.orEmpty()

            refusal shouldContain fault.said
            refusal shouldContain "Run the role provisioning step"
            refusal shouldNotContain SharedPostgres.postgres.host + ":"
            withClue("the migration history moved") { history() shouldBe history }
        } finally {
            fault.restore.forEach(administrator::execute)
        }
        // The fault was the only thing wrong: without it the guard asks for nothing. Only looked at, not migrated —
        // the cases after this one need the installation where it is.
        version() shouldBe version
        problemsNow() shouldBe emptyList()
    }

    private fun problemsNow(): List<String> =
        try {
            guard().migrate(flyway(login(MIGRATOR)).target(version().toString()).load())
            emptyList()
        } catch (e: IllegalStateException) {
            listOf(e.message.orEmpty())
        }

    private fun start(
        runtime: String = RUNTIME,
        pool: DataSource = login(RUNTIME),
    ) = guard(runtime, pool).migrate(flyway(login(MIGRATOR)).load())

    private fun guard(
        runtime: String = RUNTIME,
        pool: DataSource = login(RUNTIME),
    ) = MetadataLoginGuard(runtime, pool)

    private fun flyway(dataSource: DataSource) =
        Flyway
            .configure()
            .dataSource(dataSource)
            .locations("classpath:db/migration")
            .placeholders(mapOf("runtimeRole" to RUNTIME))

    private fun login(name: String): DataSource = DriverManagerDataSource(url, name, SharedPostgres.postgres.password)

    private fun version(): Int =
        administrator.queryForObject("SELECT max(version::int) FROM flyway_schema_history WHERE success", Int::class.java) ?: 0

    private fun history(): List<Map<String, Any?>> =
        administrator.queryForList("SELECT * FROM flyway_schema_history ORDER BY installed_rank")

    private companion object {
        const val RUNTIME = "guard_runtime"
        const val MIGRATOR = "guard_migrator"

        /** A role neither login is: what a membership goes through. */
        const val BETWEEN = "guard_between"

        /** A second role neither login is: what a two-step membership reaches. */
        const val FAR = "guard_far"
        const val BEFORE_SPLIT = 69
        const val SPLIT = 70
        const val LATEST = 76
        const val DEFAULT_PRIVILEGE_PREFIX =
            "the migration login's default privileges name a role the runtime login is a member of " +
                "(revoke the default privilege or the membership): "

        private fun fault(
            name: String,
            said: String,
            plant: List<String>,
            restore: List<String>,
        ) = Fault(name, plant, restore, said)

        private fun granted(
            privilege: String,
            target: String,
            said: String,
        ) = fault(
            "$privilege on $target",
            "the runtime login holds: $said",
            listOf("GRANT $privilege ON $target TO $RUNTIME"),
            listOf("REVOKE $privilege ON $target FROM $RUNTIME"),
        )

        private fun member(
            name: String,
            role: String,
            plant: List<String>,
            restore: List<String>,
        ) = fault(name, "the runtime login is a member of: $role", plant, restore)

        private fun defaultPrivilege(
            name: String,
            target: String,
            plant: List<String>,
            restore: List<String>,
        ) = fault(name, "$DEFAULT_PRIVILEGE_PREFIX$target", plant, restore)

        @JvmStatic
        fun faults(): List<Fault> = attributes() + memberships() + owned() + grants() + defaultPrivileges()

        private fun attributes() =
            listOf("SUPERUSER", "CREATEDB", "CREATEROLE", "BYPASSRLS", "REPLICATION").map {
                fault(
                    it,
                    "the runtime login is a superuser, or may",
                    listOf("ALTER ROLE $RUNTIME $it"),
                    listOf("ALTER ROLE $RUNTIME NO$it"),
                )
            } +
                fault(
                    "NOLOGIN",
                    "the runtime role may not log in",
                    listOf("ALTER ROLE $RUNTIME NOLOGIN"),
                    listOf("ALTER ROLE $RUNTIME LOGIN"),
                )

        private fun memberships() =
            listOf(
                member("the owner", MIGRATOR, listOf("GRANT $MIGRATOR TO $RUNTIME"), listOf("REVOKE $MIGRATOR FROM $RUNTIME")),
                member(
                    "the owner, through another role",
                    MIGRATOR,
                    listOf("GRANT $MIGRATOR TO $BETWEEN", "GRANT $BETWEEN TO $RUNTIME"),
                    listOf("REVOKE $BETWEEN FROM $RUNTIME", "REVOKE $MIGRATOR FROM $BETWEEN"),
                ),
                member(
                    "an elevated role it would have to SET ROLE to",
                    BETWEEN,
                    listOf("ALTER ROLE $BETWEEN CREATEROLE", "GRANT $BETWEEN TO $RUNTIME WITH INHERIT FALSE"),
                    listOf("REVOKE $BETWEEN FROM $RUNTIME", "ALTER ROLE $BETWEEN NOCREATEROLE"),
                ),
                member(
                    "a role it may hand out",
                    BETWEEN,
                    listOf("GRANT $BETWEEN TO $RUNTIME WITH ADMIN OPTION"),
                    listOf("REVOKE $BETWEEN FROM $RUNTIME"),
                ),
                member(
                    "a predefined role",
                    "pg_write_all_data",
                    listOf("GRANT pg_write_all_data TO $RUNTIME"),
                    listOf("REVOKE pg_write_all_data FROM $RUNTIME"),
                ),
            )

        private fun owned() =
            listOf(
                fault(
                    "owns the database",
                    "owns, itself or through a role it is a member of,: database metadata_login_guard",
                    listOf("ALTER DATABASE metadata_login_guard OWNER TO $RUNTIME"),
                    listOf("ALTER DATABASE metadata_login_guard OWNER TO $MIGRATOR"),
                ),
                fault(
                    "owns a table",
                    "owns, itself or through a role it is a member of,: table users",
                    listOf("ALTER TABLE users OWNER TO $RUNTIME"),
                    listOf("ALTER TABLE users OWNER TO $MIGRATOR"),
                ),
                fault(
                    "holds a role that owns a table",
                    "owns, itself or through a role it is a member of,: table users",
                    listOf("ALTER TABLE users OWNER TO $BETWEEN", "GRANT $BETWEEN TO $RUNTIME"),
                    listOf("REVOKE $BETWEEN FROM $RUNTIME", "ALTER TABLE users OWNER TO $MIGRATOR"),
                ),
                fault(
                    "a table the migration login does not own",
                    "the migration login does not own: relation users",
                    listOf("ALTER TABLE users OWNER TO ${SharedPostgres.postgres.username}"),
                    listOf("ALTER TABLE users OWNER TO $MIGRATOR"),
                ),
            )

        private fun grants() =
            listOf(
                granted("TRUNCATE", "TABLE users", "TRUNCATE on table users"),
                granted("TRIGGER", "TABLE users", "TRIGGER on table users"),
                granted("INSERT", "TABLE flyway_schema_history", "INSERT on the migration history"),
                granted("CREATE", "SCHEMA public", "CREATE on schema public"),
                granted("TEMPORARY", "DATABASE metadata_login_guard", "TEMPORARY on the database"),
                fault(
                    "a grant it may pass on",
                    "the runtime login holds: SELECT on table users",
                    listOf("GRANT SELECT ON users TO $RUNTIME WITH GRANT OPTION"),
                    listOf("REVOKE SELECT ON users FROM $RUNTIME CASCADE"),
                ),
                fault(
                    "a grant through a role it holds",
                    "the runtime login holds: TRUNCATE on table users",
                    listOf("GRANT TRUNCATE ON users TO $BETWEEN", "GRANT $BETWEEN TO $RUNTIME"),
                    listOf("REVOKE $BETWEEN FROM $RUNTIME", "REVOKE TRUNCATE ON users FROM $BETWEEN"),
                ),
            )

        private fun defaultPrivileges() =
            listOf(
                defaultPrivilege(
                    "default on tables in every schema for a direct member role",
                    "$BETWEEN on tables in every schema",
                    listOf(
                        "ALTER DEFAULT PRIVILEGES FOR ROLE $MIGRATOR GRANT ALL ON TABLES TO $BETWEEN",
                        "GRANT $BETWEEN TO $RUNTIME",
                    ),
                    listOf(
                        "REVOKE $BETWEEN FROM $RUNTIME",
                        "ALTER DEFAULT PRIVILEGES FOR ROLE $MIGRATOR REVOKE ALL ON TABLES FROM $BETWEEN",
                    ),
                ),
                defaultPrivilege(
                    "default EXECUTE on routines in every schema with NOINHERIT membership",
                    "$BETWEEN on routines in every schema",
                    listOf(
                        "ALTER DEFAULT PRIVILEGES FOR ROLE $MIGRATOR GRANT EXECUTE ON ROUTINES TO $BETWEEN",
                        "GRANT $BETWEEN TO $RUNTIME WITH INHERIT FALSE",
                    ),
                    listOf(
                        "REVOKE $BETWEEN FROM $RUNTIME",
                        "ALTER DEFAULT PRIVILEGES FOR ROLE $MIGRATOR REVOKE EXECUTE ON ROUTINES FROM $BETWEEN",
                    ),
                ),
                defaultPrivilege(
                    "default of SELECT only on tables in every schema",
                    "$BETWEEN on tables in every schema",
                    listOf(
                        "ALTER DEFAULT PRIVILEGES FOR ROLE $MIGRATOR GRANT SELECT ON TABLES TO $BETWEEN",
                        "GRANT $BETWEEN TO $RUNTIME",
                    ),
                    listOf(
                        "REVOKE $BETWEEN FROM $RUNTIME",
                        "ALTER DEFAULT PRIVILEGES FOR ROLE $MIGRATOR REVOKE SELECT ON TABLES FROM $BETWEEN",
                    ),
                ),
                defaultPrivilege(
                    "default on sequences in schema public for a role two memberships away",
                    "$FAR on sequences in schema public",
                    listOf(
                        "ALTER DEFAULT PRIVILEGES FOR ROLE $MIGRATOR IN SCHEMA public GRANT ALL ON SEQUENCES TO $FAR",
                        "GRANT $FAR TO $BETWEEN",
                        "GRANT $BETWEEN TO $RUNTIME",
                    ),
                    listOf(
                        "REVOKE $BETWEEN FROM $RUNTIME",
                        "REVOKE $FAR FROM $BETWEEN",
                        "ALTER DEFAULT PRIVILEGES FOR ROLE $MIGRATOR IN SCHEMA public REVOKE ALL ON SEQUENCES FROM $FAR",
                    ),
                ),
            )

        @JvmStatic
        fun faultsAfterTheSplit() =
            listOf(
                fault(
                    "owns a customer_auth table",
                    "owns, itself or through a role it is a member of,: table customer_auth.planted",
                    listOf("CREATE TABLE customer_auth.planted (id INT)", "ALTER TABLE customer_auth.planted OWNER TO $RUNTIME"),
                    listOf("DROP TABLE customer_auth.planted"),
                ),
                fault(
                    "owns the customer_auth schema",
                    "owns, itself or through a role it is a member of,: schema customer_auth",
                    listOf("ALTER SCHEMA customer_auth OWNER TO $RUNTIME"),
                    listOf("ALTER SCHEMA customer_auth OWNER TO $MIGRATOR"),
                ),
                granted("CREATE", "SCHEMA customer_auth", "CREATE on schema customer_auth"),
                granted("UPDATE", "TABLE flyway_schema_history", "UPDATE on the migration history"),
                defaultPrivilege(
                    "default on tables in schema customer_auth",
                    "$BETWEEN on tables in schema customer_auth",
                    listOf(
                        "ALTER DEFAULT PRIVILEGES FOR ROLE $MIGRATOR IN SCHEMA customer_auth GRANT ALL ON TABLES TO $BETWEEN",
                        "GRANT $BETWEEN TO $RUNTIME",
                    ),
                    listOf(
                        "REVOKE $BETWEEN FROM $RUNTIME",
                        "ALTER DEFAULT PRIVILEGES FOR ROLE $MIGRATOR IN SCHEMA customer_auth REVOKE ALL ON TABLES FROM $BETWEEN",
                    ),
                ),
            )
    }
}

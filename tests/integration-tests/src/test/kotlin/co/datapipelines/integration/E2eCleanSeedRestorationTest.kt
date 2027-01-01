package co.datapipelines.integration

import co.datapipelines.application.configuration.ConfigurationSnapshotProvider
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import java.io.File
import java.sql.DriverManager

/**
 * A shared-data reset must leave the database as a fresh migration leaves it for what the next context needs: V53's
 * singleton for the managed-lake startup check, and V61's built-in lake profiles, without which no managed table can
 * be created (its INSERT takes the default profile by a sub-select).
 */
class E2eCleanSeedRestorationTest : SharedOneProviderOidcE2eBase() {
    @Autowired private lateinit var jdbc: JdbcTemplate

    @Test
    fun `a seed reset restores the lake control singleton in normal mode`() {
        E2eClean.beforeSeeding()

        jdbc.queryForList("SELECT id::text || ':' || mode FROM lake_control", String::class.java) shouldBe listOf("1:normal")
        jdbc.queryForList("SELECT singleton_key FROM auth_registry_state", Int::class.java) shouldBe listOf(1)
    }

    @Test
    fun `a pre-context reset restores the lake control singleton before a later startup`() {
        E2eClean.beforeContext()

        jdbc.queryForList("SELECT id::text || ':' || mode FROM lake_control", String::class.java) shouldBe listOf("1:normal")
    }

    @Test
    fun `a seed reset restores the built-in lake profiles exactly as a fresh migration writes them`() {
        val fresh = SharedE2e.scratchDatabase("e2eclean_profiles")
        MetadataLogins.provision(fresh.jdbcUrl, fresh.username, fresh.password)
        DriverManager.getConnection(fresh.jdbcUrl, fresh.username, fresh.password).use { connection ->
            connection.createStatement().use { statement ->
                migrationFiles().forEach { statement.execute(MetadataLogins.migration(it.readText())) }
            }
        }
        val migrated =
            DriverManager.getConnection(fresh.jdbcUrl, fresh.username, fresh.password).use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery(PROFILE_ROWS).use { rows ->
                        generateSequence { if (rows.next()) rows.getString(1) else null }.toList()
                    }
                }
            }
        migrated shouldHaveSize 2
        val migratedDigest =
            DriverManager.getConnection(fresh.jdbcUrl, fresh.username, fresh.password).use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery(READINESS_DIGEST).use { row ->
                        check(row.next())
                        row.getString(1)
                    }
                }
            }

        E2eClean.beforeSeeding()

        jdbc.queryForList(PROFILE_ROWS, String::class.java) shouldBe migrated
        jdbc.queryForList(READINESS_DIGEST, String::class.java) shouldBe listOf(migratedDigest)
    }

    /** On a database of its own. No other context reads it, so a second import cannot close the admission of a live server. */
    @Test
    fun `a migrated installation is new and a fresh context imports it once`() {
        val owned = ConfigurationBootDatabase("configuration_seed_reference")
        owned.migrateThrough("81")
        configurationSeed(owned.migrator) shouldBe listOf(listOf(1, true, null, null, null))

        val imported =
            owned.boot(managedFixture = false).use { fresh ->
                requireNotNull(fresh.getBean(ConfigurationSnapshotProvider::class.java).capture()).target.id
            }
        imported.revision shouldBe 1L
        owned.head() shouldBe imported
        owned.imports() shouldBe 1

        owned.migrator.execute("TRUNCATE ${configurationTables(owned.migrator).joinToString { "public.$it" }}")
        owned.migrator.execute("INSERT INTO public.system_config_state (singleton_key, first_run) VALUES (1, TRUE)")
        owned.boot(managedFixture = false).use { fresh ->
            val head = requireNotNull(fresh.getBean(ConfigurationSnapshotProvider::class.java).capture()).target.id
            check(head.generation != imported.generation) { "A new installation must be followed by a fresh import" }
            head.revision shouldBe 1L
            owned.head() shouldBe head
            owned.imports() shouldBe 1
        }
    }

    @Test
    fun `no reset can reach the configuration tables through a foreign key`() {
        val references = "SELECT DISTINCT conrelid::regclass::text FROM pg_constraint WHERE contype = 'f' AND confrelid::regclass::text "
        val prefix = E2eClean.CONFIGURATION_TABLES.replace("_", "\\_")
        configurationTables(jdbc) shouldHaveSize 6
        jdbc.queryForList("$references LIKE '$prefix%'", String::class.java).forEach { it shouldStartWith E2eClean.CONFIGURATION_TABLES }
        jdbc
            .queryForList("$references NOT LIKE '$prefix%' AND conrelid::regclass::text LIKE '$prefix%'", String::class.java)
            .shouldBeEmpty()
    }

    private fun configurationTables(reader: JdbcTemplate): List<String> =
        reader
            .queryForList("SELECT tablename FROM pg_tables WHERE schemaname = 'public' ORDER BY tablename", String::class.java)
            .map { checkNotNull(it) }
            .filter { it.startsWith(E2eClean.CONFIGURATION_TABLES) }

    private fun configurationSeed(reader: JdbcTemplate): List<List<Any?>> =
        reader.query(
            """
            SELECT singleton_key, first_run, generation, head_revision, initialized_at
            FROM public.system_config_state ORDER BY singleton_key
            """.trimIndent(),
        ) { row, _ -> listOf(row.getInt(1), row.getBoolean(2), row.getObject(3), row.getObject(4), row.getObject(5)) }

    private companion object {
        /** Every column a fresh migration decides, in one comparable line per profile, byte-ordered. */
        const val PROFILE_ROWS =
            "SELECT name || '|' || is_default || '|' || seed_pending || '|' || (created_by IS NULL) || '|' || " +
                "(updated_by IS NULL) || '|' || values_json::text FROM lake_profiles ORDER BY name COLLATE \"C\""
        const val READINESS_DIGEST = "SELECT baseline_identity_digest FROM auth_directory_readiness"
        const val MIGRATION_DIR = "modules/app/src/main/resources/db/migration"
        val VERSION_PREFIX = Regex("""^V(\d+)__.*\.sql$""")

        /** Every migration in Flyway's version order, found by walking up to the repository root. */
        fun migrationFiles(): List<File> {
            var dir: File? = File("").absoluteFile
            while (dir != null && !File(dir, MIGRATION_DIR).isDirectory) dir = dir.parentFile
            val migrations = File(requireNotNull(dir) { "$MIGRATION_DIR not found walking up" }, MIGRATION_DIR)
            return migrations
                .listFiles { f: File -> f.isFile }
                .orEmpty()
                .mapNotNull { f -> VERSION_PREFIX.matchEntire(f.name)?.let { it.groupValues[1].toInt() to f } }
                .sortedBy { it.first }
                .map { it.second }
                .also { require(it.isNotEmpty()) { "no migrations under $migrations" } }
        }
    }
}

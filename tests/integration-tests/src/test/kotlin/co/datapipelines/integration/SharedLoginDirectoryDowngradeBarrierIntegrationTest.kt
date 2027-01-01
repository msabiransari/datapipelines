package co.datapipelines.integration

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.sql.SQLException

/**
 * Downgrade-barrier and documented rollback proof for V78 (`shared login directory`, #1337, metadata-db §7.17):
 *
 * 1. A prior binary whose migration set stops at V77 and lacks `R__shared_login_directory_downgrade_barrier.sql`
 *    is REFUSED by Flyway validation (`Detected applied migration not resolved locally`) on V78 metadata.
 * 2. Executing the exact fenced rollback SQL documented in `docs/metadata-db.md` §7.17 cleanly restores V77
 *    (so the V77 binary validates cleanly) and refuses when any migration later than V78 is applied.
 * 3. Re-migrating forward with V78 + barrier succeeds cleanly.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class SharedLoginDirectoryDowngradeBarrierIntegrationTest {
    private val db: SharedE2e.SharedPostgresRef by lazy { SharedE2e.scratchDatabase("v78_downgrade_barrier") }
    private lateinit var previousBinary: File
    private lateinit var previousBarriers: File
    private lateinit var shipped: File
    private lateinit var shippedBarriers: File

    @BeforeAll
    fun stageMigrations(
        @TempDir work: Path,
    ) {
        MetadataLogins.provision(db.jdbcUrl, db.username, db.password)
        val allShipped = repoFile("modules/app/src/main/resources/db/migration")
        val allBarriers = repoFile("modules/app/src/main/resources/db/downgrade-barrier")

        previousBinary = work.resolve("previous").toFile().also(File::mkdirs)
        previousBarriers = work.resolve("previous-barriers").toFile().also(File::mkdirs)
        shipped = work.resolve("shipped").toFile().also(File::mkdirs)
        shippedBarriers = work.resolve("shipped-barriers").toFile().also(File::mkdirs)

        allShipped.listFiles { f -> f.isFile && f.name.endsWith(".sql") }.orEmpty().forEach { file ->
            val v =
                VERSION_REGEX
                    .matchEntire(file.name)
                    ?.groupValues
                    ?.get(1)
                    ?.toInt() ?: return@forEach
            if (v <= 77) Files.copy(file.toPath(), previousBinary.toPath().resolve(file.name))
            if (v <= 78) Files.copy(file.toPath(), shipped.toPath().resolve(file.name))
        }
        // A barrier of a later schema generation (#1338's V79) belongs to a later binary than the V78 one staged here.
        allBarriers.listFiles { f -> f.isFile && f.name.endsWith(".sql") && f.name !in LATER_BARRIERS }.orEmpty().forEach { file ->
            Files.copy(file.toPath(), shippedBarriers.toPath().resolve(file.name))
            if (file.name != BARRIER_FILE) {
                Files.copy(file.toPath(), previousBarriers.toPath().resolve(file.name))
            }
        }
    }

    @Test
    @Order(1)
    fun `V78 and its downgrade barrier migrate cleanly over a V77 database with a legacy human user`() {
        migrate(db, previousBinary, previousBarriers)
        execute(
            "INSERT INTO public.users (id, email, display_name, provider, provider_subject, is_active, is_admin) " +
                "VALUES ('11111111-1111-4111-8111-111111111111', 'legacy-v77@example.test', 'Legacy', 'local'," +
                " 'legacy-v77@example.test', TRUE, FALSE)",
        )

        migrate(db, shipped, shippedBarriers)

        history() shouldContain "78|shared login directory"
        history() shouldContain "R|shared login directory downgrade barrier"
        query("SELECT count(*)::text FROM public.auth_identities WHERE normalized_email = 'legacy-v77@example.test'") shouldBe listOf("1")
        validate(db, shipped, shippedBarriers) shouldBe null
    }

    @Test
    @Order(2)
    fun `a prior V77 binary without the V78 barrier is refused on V78 metadata`() {
        val refusal = validate(db, previousBinary, previousBarriers)
        requireNotNull(refusal) shouldContain "Detected applied migration not resolved locally"
    }

    @Test
    @Order(3)
    fun `the documented V78 rollback restores V77 cleanly and lets the V77 binary validate`() {
        execute(documentedRollback())

        history() shouldNotContain "78|shared login directory"
        history() shouldNotContain "R|shared login directory downgrade barrier"
        query("SELECT to_regclass('public.auth_identities')::text") shouldBe listOf(null)
        query("SELECT to_regclass('public.auth_directory_legacy_registrations')::text") shouldBe listOf(null)
        query("SELECT to_regprocedure('public.auth_directory_subject_reserved_by_unknown_witness(text)')::text") shouldBe listOf(null)
        query("SELECT to_regprocedure('public.auth_directory_placeholder_login(text,text,text)')::text") shouldBe listOf(null)
        query("SELECT to_regprocedure('public.auth_providers_refuse_reserved_registration_id()')::text") shouldBe listOf(null)
        query("SELECT count(*)::text FROM pg_catalog.pg_trigger WHERE tgname = 'trg_auth_providers_reserved_registration_id'") shouldBe
            listOf("0")
        query("SELECT count(*)::text FROM public.users WHERE email = 'legacy-v77@example.test'") shouldBe listOf("1")
        validate(db, previousBinary, previousBarriers) shouldBe null
    }

    @Test
    @Order(4)
    fun `the current V78 scripts migrate the rolled-back database forward again cleanly`() {
        migrate(db, shipped, shippedBarriers)

        history() shouldContain "78|shared login directory"
        history() shouldContain "R|shared login directory downgrade barrier"
        validate(db, shipped, shippedBarriers) shouldBe null
    }

    @Test
    @Order(5)
    fun `the documented V78 rollback refuses when a later migration exists`() {
        execute(
            "INSERT INTO public.flyway_schema_history " +
                "(installed_rank, version, description, type, script, checksum, installed_by, execution_time, success) " +
                "VALUES ((SELECT COALESCE(MAX(installed_rank), 0) + 1 FROM public.flyway_schema_history), " +
                "'79', 'future placeholder', 'SQL', 'V79__future_placeholder.sql', 0, current_user, 1, TRUE)",
        )
        try {
            val refusal = shouldThrow<SQLException> { execute(documentedRollback()) }
            requireNotNull(refusal.message) shouldContain "V78 rollback refused: later migrations"
        } finally {
            execute("DELETE FROM public.flyway_schema_history WHERE version = '79'")
        }
    }

    private fun documentedRollback(): String {
        val doc = repoFile("docs/metadata-db.md").readText()
        val block = doc.substringAfter(ROLLBACK_START).substringBefore(ROLLBACK_END)
        block.contains("BEGIN;") shouldBe true
        return block.substringAfter("```sql").substringBefore("```").trim()
    }

    private fun history(): List<String?> =
        query("SELECT COALESCE(version, 'R') || '|' || description FROM public.flyway_schema_history ORDER BY installed_rank")

    private fun execute(sql: String) {
        DriverManager.getConnection(db.jdbcUrl, MetadataLogins.MIGRATOR, db.password).use { conn ->
            conn.createStatement().use { it.execute(sql) }
        }
    }

    private fun query(sql: String): List<String?> =
        DriverManager.getConnection(db.jdbcUrl, MetadataLogins.MIGRATOR, db.password).use { conn ->
            conn.createStatement().use { st ->
                st.executeQuery(sql).use { rs ->
                    buildList { while (rs.next()) add(rs.getString(1)) }
                }
            }
        }

    private fun migrate(
        target: SharedE2e.SharedPostgresRef,
        vararg locations: File,
    ) {
        val flyway = loadFlyway(target, *locations)
        invoke(flyway, "migrate")
    }

    private fun validate(
        target: SharedE2e.SharedPostgresRef,
        vararg locations: File,
    ): String? {
        val flyway = loadFlyway(target, *locations)
        return runCatching { invoke(flyway, "validate") }.exceptionOrNull()?.message
    }

    private fun loadFlyway(
        target: SharedE2e.SharedPostgresRef,
        vararg locations: File,
    ): Any {
        val flywayClass = Class.forName("org.flywaydb.core.Flyway")
        val cfg = flywayClass.getMethod("configure").invoke(null)
        cfg.javaClass
            .getMethod("dataSource", String::class.java, String::class.java, String::class.java)
            .invoke(cfg, target.jdbcUrl, MetadataLogins.MIGRATOR, target.password)
        cfg.javaClass
            .getMethod("locations", Array<String>::class.java)
            .invoke(cfg, locations.map { "filesystem:${it.absolutePath}" }.toTypedArray())
        cfg.javaClass
            .getMethod("placeholders", Map::class.java)
            .invoke(cfg, mapOf("runtimeRole" to MetadataLogins.RUNTIME))
        return cfg.javaClass.getMethod("load").invoke(cfg)
    }

    private fun invoke(
        target: Any,
        method: String,
    ) {
        try {
            target.javaClass.getMethod(method).invoke(target)
        } catch (e: InvocationTargetException) {
            throw IllegalStateException(e.targetException.message, e)
        }
    }

    private fun repoFile(relative: String): File {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }
        return File(root, relative)
    }

    private companion object {
        val VERSION_REGEX = Regex("""^V(\d+)__.*\.sql$""")
        const val BARRIER_FILE = "R__shared_login_directory_downgrade_barrier.sql"
        val LATER_BARRIERS = setOf("R__browser_entry_approval_downgrade_barrier.sql", "R__oauth_grants_downgrade_barrier.sql")
        const val ROLLBACK_START = "<!-- v78-rollback:start -->"
        const val ROLLBACK_END = "<!-- v78-rollback:end -->"
    }
}

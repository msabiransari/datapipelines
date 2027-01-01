package co.datapipelines.integration

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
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
 * The downgrade barrier of V81 and the two documented rollback blocks (#1239, metadata-db §7.22): a V80 binary refuses
 * the upgraded schema, the blocks refuse while an OAuth fact exists, and what they leave is the catalog of V80 and
 * Business V6.
 *
 * Cases 1 to 5 run on the files the two binaries shipped, whatever this repository has added since. Case 6 then takes
 * the same database to the head of the repository.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class OauthGrantsDowngradeBarrierIntegrationTest {
    private val db = SharedE2e.scratchDatabase("oauth_grants_downgrade_barrier")

    private lateinit var previous: List<File>
    private lateinit var shipped: List<File>
    private lateinit var previousBusiness: File
    private lateinit var shippedBusiness: File
    private lateinit var headPublic: List<File>
    private lateinit var headBusiness: File
    private lateinit var before: List<String?>

    @BeforeAll
    fun stageMigrations(
        @TempDir work: Path,
    ) {
        MetadataLogins.provision(db.jdbcUrl, db.username, db.password)
        val resources = "modules/app/src/main/resources/db"
        headPublic = listOf(repoFile("$resources/migration"), repoFile("$resources/downgrade-barrier"))
        headBusiness = repoFile("$resources/business-auth")
        val (migrations, barriers) = headPublic
        previous =
            listOf(
                stage(work, "previous", migrations, ceiling = 80),
                stage(work, "previous-barriers", barriers, repeatables = V80_BARRIERS),
            )
        shipped =
            listOf(
                stage(work, "shipped", migrations, ceiling = 81),
                stage(work, "shipped-barriers", barriers, repeatables = V80_BARRIERS + BARRIER_FILE),
            )
        previousBusiness = stage(work, "previous-business", headBusiness, ceiling = 6, repeatables = V80_BUSINESS_BARRIERS)
        shippedBusiness = stage(work, "shipped-business", headBusiness, ceiling = 7, repeatables = V80_BUSINESS_BARRIERS)
        stagedAsShipped()
        invoke(flyway(previous, business = false), "migrate")
        invoke(flyway(listOf(previousBusiness), business = true), "migrate")
        before = catalog()
    }

    @Test
    @Order(1)
    fun `a V80 binary is refused on V81 metadata`() {
        validate(previous) shouldBe null
        execute(PUBLIC_ROWS)
        val stored = transitions()
        stored.size shouldBe 2

        invoke(flyway(shipped, business = false), "migrate")
        invoke(flyway(listOf(shippedBusiness), business = true), "migrate")

        transitions() shouldBe stored
        history() shouldContain "81|oauth grants"
        history() shouldContain "R|oauth grants downgrade barrier"
        catalog() shouldNotBe before
        validate(shipped) shouldBe null
        requireNotNull(validate(previous)) shouldContain "Detected applied migration not resolved locally: oauth grants downgrade barrier"
    }

    @Test
    @Order(2)
    fun `the public block refuses while Business V7 is applied`() {
        val upgraded = catalog()
        shouldThrow<SQLException> { execute(rollback("v81")) }.message.orEmpty() shouldContain
            "V81 rollback refused: Business V7 is applied"
        catalog() shouldBe upgraded
        history() shouldContain "81|oauth grants"
    }

    @Test
    @Order(3)
    fun `both blocks refuse while a closure of their side is recorded and change nothing`() {
        execute(closure("business", "business"))
        refusesWithoutChange("v7-business", "Business V7 rollback refused: 1 OAuth facts are recorded")
        execute("DELETE FROM public.write_transitions WHERE proof_kind = 'oauth_internal'")

        execute(rollback("v7-business"))
        businessHistory() shouldNotContain "7"

        execute(closure("system", "system"))
        refusesWithoutChange("v81", "V81 rollback refused: 1 OAuth facts are recorded")
        execute("DELETE FROM public.write_transitions WHERE proof_kind = 'oauth_internal'")
    }

    @Test
    @Order(4)
    fun `the public block refuses while a later migration is applied`() {
        execute(
            "INSERT INTO public.flyway_schema_history " +
                "(installed_rank, version, description, type, script, checksum, installed_by, execution_time, success) " +
                "VALUES ((SELECT MAX(installed_rank) + 1 FROM public.flyway_schema_history), " +
                "'82', 'future placeholder', 'SQL', 'V82__future_placeholder.sql', 0, current_user, 1, TRUE)",
        )
        refusesWithoutChange("v81", "V81 rollback refused: later migrations (82) are applied")
        execute("DELETE FROM public.flyway_schema_history WHERE version = '82'")
    }

    @Test
    @Order(5)
    fun `the blocks restore the V80 and Business V6 catalog, and the upgrade runs forward again`() {
        val stored = transitions()
        stored.size shouldBe 2
        execute(rollback("v81"))

        catalog() shouldBe before
        transitions() shouldBe stored
        history() shouldNotContain "81|oauth grants"
        validate(previous) shouldBe null

        invoke(flyway(shipped, business = false), "migrate")
        invoke(flyway(listOf(shippedBusiness), business = true), "migrate")
        validate(shipped) shouldBe null
        businessHistory() shouldContain "7"
    }

    @Test
    @Order(6)
    fun `the head of the repository migrates that history, and the public block names every later migration first`() {
        val later = versions(headPublic.first()).filter { it > 81 }
        later.shouldNotBeEmpty()

        invoke(flyway(headPublic, business = false), "migrate")
        invoke(flyway(listOf(headBusiness), business = true), "migrate")

        publicVersions().dropWhile { it != 81 } shouldBe listOf(81) + later
        validate(headPublic) shouldBe null
        validate(listOf(headBusiness), business = true) shouldBe null
        requireNotNull(validate(previous)) shouldContain "Detected applied migration not resolved locally: oauth grants downgrade barrier"

        // All three reasons to refuse hold at once: later migrations, Business V7 and a recorded fact.
        businessHistory() shouldContain "7"
        execute(closure("system", "system"))
        query("SELECT scope FROM public.write_transitions WHERE proof_kind = 'oauth_internal'") shouldBe listOf("system")
        refusesWithoutChange("v81", "V81 rollback refused: later migrations (${later.joinToString(", ")}) are applied")
        execute("DELETE FROM public.write_transitions WHERE proof_kind = 'oauth_internal'")
    }

    private fun refusesWithoutChange(
        block: String,
        reason: String,
    ) {
        val state = catalog() + history() + businessHistory()
        shouldThrow<SQLException> { execute(rollback(block)) }.message.orEmpty() shouldContain reason
        catalog() + history() + businessHistory() shouldBe state
    }

    /** Every stored transition, whole. */
    private fun transitions(): List<String?> = query("SELECT to_jsonb(w)::text FROM public.write_transitions w ORDER BY w.command_id")

    /** Every column, constraint, index and runtime grant of both schemas, Flyway's own tables apart. */
    private fun catalog(): List<String?> = query(CATALOG_SQL)

    /** Copies the versioned scripts up to [ceiling] and the [repeatables], each by its name. */
    private fun stage(
        work: Path,
        name: String,
        source: File,
        ceiling: Int = 0,
        repeatables: List<String> = emptyList(),
    ): File {
        val dir = work.resolve(name).toFile().also(File::mkdirs)
        val versioned = scripts(source).filter { file -> versionOf(file)?.let { it <= ceiling } == true }
        (versioned + repeatables.map(source::resolve)).forEach { Files.copy(it.toPath(), dir.toPath().resolve(it.name)) }
        return dir
    }

    /**
     * The staged sets are what the two binaries shipped, judged by file name before anything is migrated. The V80 sets are
     * compared with fixed members and sizes, because a file missing from both sides still leaves the pair one file apart.
     */
    private fun stagedAsShipped() {
        val (previousMigrations, previousBarriers) = previous
        val (shippedMigrations, shippedBarriers) = shipped
        versions(previousMigrations) shouldBe (1..80) - 35
        repeatables(previousMigrations) shouldBe emptyList()
        names(previousMigrations).size shouldBe 79
        names(previousBarriers) shouldBe V80_BARRIERS
        names(previousBarriers).size shouldBe 4
        versions(previousBusiness) shouldBe (1..6).toList()
        repeatables(previousBusiness) shouldBe V80_BUSINESS_BARRIERS
        names(previousBusiness).size shouldBe 8

        names(shippedMigrations) shouldBe (names(previousMigrations) + "V81__oauth_grants.sql").sorted()
        names(shippedBarriers) shouldBe (names(previousBarriers) + BARRIER_FILE).sorted()
        names(shippedBusiness) shouldBe (names(previousBusiness) + "V7__oauth_grants.sql").sorted()
    }

    private fun scripts(dir: File): List<File> = dir.listFiles { file -> file.isFile && file.name.endsWith(".sql") }.orEmpty().toList()

    private fun names(dir: File): List<String> = scripts(dir).map { it.name }.sorted()

    private fun versions(dir: File): List<Int> = scripts(dir).mapNotNull(::versionOf).sorted()

    private fun repeatables(dir: File): List<String> = scripts(dir).filter { versionOf(it) == null }.map { it.name }.sorted()

    private fun versionOf(script: File): Int? =
        script.name
            .takeIf { it.startsWith("V") }
            ?.removePrefix("V")
            ?.substringBefore("__")
            ?.toInt()

    private fun rollback(name: String): String {
        val doc = repoFile("docs/metadata-db.md").readText()
        doc.split("<!-- $name-rollback:start -->").size shouldBe 2
        val block = doc.substringAfter("<!-- $name-rollback:start -->").substringBefore("<!-- $name-rollback:end -->")
        block.contains("BEGIN;") shouldBe true
        return block.substringAfter("```sql").substringBefore("```").trim()
    }

    private fun history(): List<String?> =
        query("SELECT COALESCE(version, 'R') || '|' || description FROM public.flyway_schema_history ORDER BY installed_rank")

    private fun publicVersions(): List<Int> =
        query("SELECT version FROM public.flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank")
            .map { requireNotNull(it).toInt() }

    private fun businessHistory(): List<String?> =
        query("SELECT version FROM business_auth.flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank")

    private fun execute(sql: String) {
        DriverManager.getConnection(db.jdbcUrl, MetadataLogins.MIGRATOR, db.password).use { conn ->
            conn.createStatement().use { it.execute(sql) }
        }
    }

    private fun query(sql: String): List<String?> =
        DriverManager.getConnection(db.jdbcUrl, MetadataLogins.MIGRATOR, db.password).use { conn ->
            conn.createStatement().use { st ->
                st.executeQuery(sql).use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
            }
        }

    private fun validate(
        locations: List<File>,
        business: Boolean = false,
    ): String? = runCatching { invoke(flyway(locations, business), "validate") }.exceptionOrNull()?.message

    private fun flyway(
        locations: List<File>,
        business: Boolean,
    ): Any {
        val cfg = Class.forName("org.flywaydb.core.Flyway").getMethod("configure").invoke(null)

        fun set(
            name: String,
            type: Class<*>,
            value: Any,
        ) {
            cfg.javaClass.getMethod(name, type).invoke(cfg, value)
        }
        cfg.javaClass
            .getMethod("dataSource", String::class.java, String::class.java, String::class.java)
            .invoke(cfg, db.jdbcUrl, MetadataLogins.MIGRATOR, db.password)
        set("locations", Array<String>::class.java, locations.map { "filesystem:${it.absolutePath}" }.toTypedArray())
        set("placeholders", Map::class.java, mapOf("runtimeRole" to MetadataLogins.RUNTIME))
        if (business) {
            set("schemas", Array<String>::class.java, arrayOf("business_auth"))
            set("defaultSchema", String::class.java, "business_auth")
        }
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
        const val BARRIER_FILE = "R__oauth_grants_downgrade_barrier.sql"

        /** The public barriers a V80 binary shipped. */
        val V80_BARRIERS =
            listOf(
                "R__browser_entry_approval_downgrade_barrier.sql",
                "R__execution_commit_outcome_downgrade_barrier.sql",
                "R__published_endpoint_method_downgrade_barrier.sql",
                "R__shared_login_directory_downgrade_barrier.sql",
            )

        /** The Business repeatables a V80 binary shipped. */
        val V80_BUSINESS_BARRIERS =
            listOf("R__assignment_restore_downgrade_barrier.sql", "R__tenant_role_cardinality_downgrade_barrier.sql")

        const val CATALOG_SQL =
            """
            SELECT entry FROM (
                SELECT 'column ' || table_schema || '.' || table_name || '.' || column_name || ' ' || data_type || ' ' ||
                       is_nullable || ' ' || coalesce(column_default, '-') AS entry
                  FROM information_schema.columns
                 WHERE table_schema IN ('public', 'business_auth') AND table_name <> 'flyway_schema_history'
                UNION ALL
                SELECT 'constraint ' || conrelid::regclass || ' ' || conname || ' ' || pg_get_constraintdef(oid)
                  FROM pg_constraint
                 WHERE connamespace IN ('public'::regnamespace, 'business_auth'::regnamespace) AND conrelid <> 0
                   AND conrelid::regclass::text NOT LIKE '%flyway_schema_history'
                UNION ALL
                SELECT 'index ' || indexdef FROM pg_indexes
                 WHERE schemaname IN ('public', 'business_auth') AND tablename <> 'flyway_schema_history'
                UNION ALL
                SELECT 'grant ' || table_schema || '.' || table_name || ' ' || grantee || ' ' || privilege_type
                  FROM information_schema.role_table_grants
                 WHERE table_schema IN ('public', 'business_auth') AND table_name <> 'flyway_schema_history'
            ) listed ORDER BY entry COLLATE "C"
            """

        /** One administrator's and one browser's transition, as a V80 binary stored them. */
        val PUBLIC_ROWS =
            """
            INSERT INTO public.write_transitions (transition_id, command_id, command_digest, original_proof_digest, proof_digest,
                caller_kind, caller_id, client_id, subject_id, action, namespace, scope, target_ref, sid, target_pins_json, proof_kind,
                proof_expires_at, expected_revision, pending_revision, active_revision, authority_namespace, authority_kind, authority_id)
            VALUES
                (gen_random_uuid(), sha256('admin-1'), sha256('admin-2'), sha256('admin-3'), sha256('admin-4'), 'human', 'u', 'c', 'u',
                 'authority.invalidate', 'business:1', 'business', 'principal:p-1', NULL,
                 '{"v":"1","action":"authority.invalidate"}', 'admin', clock_timestamp() + INTERVAL '4 minutes', 1, 2, 1,
                 'business:1', 'principal', 'p-1'),
                (gen_random_uuid(), sha256('browser-1'), sha256('browser-2'), sha256('browser-3'), sha256('browser-4'), 'human', 'u', 'c',
                 'u', 'session.logout', 'business:1', 'business', 'session:s-1', gen_random_uuid(),
                 '{"v":"1","action":"session.logout"}', 'browser', clock_timestamp() + INTERVAL '4 minutes', 1, 2, 1, NULL, NULL, NULL)
            """.trimIndent()

        /** One pending closure of an OAuth code family, as the stored-only proof kind records it. */
        fun closure(
            namespace: String,
            scope: String,
        ): String =
            "INSERT INTO public.write_transitions (transition_id, command_id, command_digest, caller_kind, caller_id, client_id, " +
                "subject_id, action, namespace, scope, target_ref, target_pins_json, original_proof_digest, proof_kind, " +
                "proof_digest, proof_expires_at, expected_revision, pending_revision, active_revision, " +
                "authority_namespace, authority_kind, authority_id) VALUES (gen_random_uuid(), " +
                "sha256('$namespace-command'), sha256('$namespace-digest'), 'maintenance', 'oauth-closure-$scope', " +
                "'oauth-closure-$scope', 'oauth-closure-$scope', 'grant.remove', '$namespace', '$scope', " +
                "'oauth:code_child:8f1c2d3e-0000-4000-8000-000000000001', " +
                "'{\"v\":\"1\",\"action\":\"grant.remove\"}'::jsonb, sha256('$namespace-proof'), 'oauth_internal', NULL, NULL, " +
                "1, 2, 1, '$namespace', 'grant', 'oauth-family:8f1c2d3e-0000-4000-8000-000000000001')"
    }
}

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
import java.util.UUID
import io.kotest.matchers.string.shouldNotContain as shouldNotContainText

/**
 * Downgrade barrier and documented rollback of V79 and Business V4 (`browser entry approval`, #1338, metadata-db §7.18):
 *
 * 1. A V78 binary, whose migrations stop at V78 and Business V3 and which lacks
 *    `R__browser_entry_approval_downgrade_barrier.sql`, is refused by Flyway validation on V79 metadata.
 * 2. The exact fenced block of `docs/metadata-db.md` §7.18 restores V78 and Business V3, so the V78 binary validates.
 * 3. The current scripts migrate the rolled-back database forward again.
 * 4. The block refuses, changing nothing, while a later migration or a recorded entry closure exists.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class BrowserEntryApprovalDowngradeBarrierIntegrationTest {
    private val db: SharedE2e.SharedPostgresRef by lazy { SharedE2e.scratchDatabase("v79_downgrade_barrier") }
    private lateinit var previousBinary: File
    private lateinit var previousBarriers: File
    private lateinit var previousBusiness: File
    private lateinit var shipped: File
    private lateinit var shippedBarriers: File
    private lateinit var shippedBusiness: File
    private lateinit var businessV5: File

    @BeforeAll
    fun stageMigrations(
        @TempDir work: Path,
    ) {
        MetadataLogins.provision(db.jdbcUrl, db.username, db.password)
        val resources = "modules/app/src/main/resources/db"
        previousBinary = stage(work, "previous", repoFile("$resources/migration")) { it <= PREVIOUS_PUBLIC }
        shipped = stage(work, "shipped", repoFile("$resources/migration")) { it <= SHIPPED_PUBLIC }
        previousBusiness = stage(work, "previous-business", repoFile("$resources/business-auth")) { it <= PREVIOUS_BUSINESS }
        shippedBusiness = stage(work, "shipped-business", repoFile("$resources/business-auth")) { it <= SHIPPED_BUSINESS }
        businessV5 = stage(work, "business-v5", repoFile("$resources/business-auth")) { it <= 5 }
        val holdMarker = "R__tenant_role_cardinality_downgrade_barrier.sql"
        Files.copy(repoFile("$resources/business-auth/$holdMarker").toPath(), businessV5.resolve(holdMarker).toPath())
        previousBarriers = work.resolve("previous-barriers").toFile().also(File::mkdirs)
        shippedBarriers = work.resolve("shipped-barriers").toFile().also(File::mkdirs)
        repoFile("$resources/downgrade-barrier").listFiles { f -> f.isFile && f.name.endsWith(".sql") }.orEmpty().forEach { file ->
            if (file.name in LATER_BARRIERS) return@forEach
            Files.copy(file.toPath(), shippedBarriers.toPath().resolve(file.name))
            if (file.name != BARRIER_FILE) Files.copy(file.toPath(), previousBarriers.toPath().resolve(file.name))
        }
    }

    @Test
    @Order(1)
    fun `V79 and Business V4 migrate cleanly over a V78 installation with Business`() {
        migrate(previousBinary, previousBarriers)
        migrateBusiness(previousBusiness)

        migrate(shipped, shippedBarriers)
        migrateBusiness(shippedBusiness)

        history() shouldContain "79|browser entry approval"
        history() shouldContain "R|browser entry approval downgrade barrier"
        businessHistory() shouldContain "4"
        query("SELECT to_regclass('business_auth.client_entries')::text") shouldBe listOf("business_auth.client_entries")
        validate(shipped, shippedBarriers) shouldBe null
    }

    @Test
    @Order(2)
    fun `a V78 binary without the V79 barrier is refused on V79 metadata`() {
        val refusal = validate(previousBinary, previousBarriers)
        requireNotNull(refusal) shouldContain "Detected applied migration not resolved locally"
    }

    @Test
    @Order(3)
    fun `the documented rollback refuses while an entry closure is recorded and changes nothing`() {
        for ((label, insert) in ENTRY_CLOSURES) {
            execute(insert)
            try {
                val refusal = shouldThrow<SQLException> { execute(documentedRollback()) }
                requireNotNull(refusal.message) shouldContain "V79 rollback refused: 1 entry closures are recorded"
                history() shouldContain "79|browser entry approval"
                businessHistory() shouldContain "4"
                query("SELECT to_regclass('public.auth_entry_approvals')::text") shouldBe listOf("auth_entry_approvals")
                query(TRUST_REVISION_COLUMN) shouldBe listOf("1")
            } finally {
                execute("DELETE FROM public.write_transitions WHERE target_ref = '$label'")
            }
        }
    }

    @Test
    @Order(4)
    fun `the documented rollback refuses when a later migration exists`() {
        execute(
            "INSERT INTO public.flyway_schema_history " +
                "(installed_rank, version, description, type, script, checksum, installed_by, execution_time, success) " +
                "VALUES ((SELECT COALESCE(MAX(installed_rank), 0) + 1 FROM public.flyway_schema_history), " +
                "'80', 'future placeholder', 'SQL', 'V80__future_placeholder.sql', 0, current_user, 1, TRUE)",
        )
        try {
            val refusal = shouldThrow<SQLException> { execute(documentedRollback()) }
            requireNotNull(refusal.message) shouldContain "V79 rollback refused: later migrations (80) are applied"
            history() shouldContain "79|browser entry approval"
        } finally {
            execute("DELETE FROM public.flyway_schema_history WHERE version = '80'")
        }
    }

    @Test
    @Order(5)
    fun `the documented rollback restores V78 and Business V3 and lets the V78 binary validate`() {
        execute(documentedRollback())

        history() shouldNotContain "79|browser entry approval"
        history() shouldNotContain "R|browser entry approval downgrade barrier"
        businessHistory() shouldNotContain "4"
        query("SELECT to_regclass('public.auth_entry_approvals')::text") shouldBe listOf(null)
        query("SELECT to_regclass('public.auth_system_entries')::text") shouldBe listOf(null)
        query("SELECT to_regclass('business_auth.client_entries')::text") shouldBe listOf(null)
        query("SELECT to_regclass('business_auth.applications')::text") shouldBe listOf(null)
        query(COLUMN_SQL) shouldBe listOf("0")
        query(TRUST_REVISION_COLUMN) shouldBe listOf("0")
        query(CHECK_SQL).single().orEmpty() shouldNotContainText "entry_approval"
        validate(previousBinary, previousBarriers) shouldBe null
    }

    @Test
    @Order(6)
    fun `the current scripts migrate the rolled-back database forward again cleanly`() {
        migrate(shipped, shippedBarriers)
        migrateBusiness(shippedBusiness)

        history() shouldContain "79|browser entry approval"
        history() shouldContain "R|browser entry approval downgrade barrier"
        businessHistory() shouldContain "4"
        query(COLUMN_SQL) shouldBe listOf("1")
        query(TRUST_REVISION_COLUMN) shouldBe listOf("1")
        requireNotNull(query(CHECK_SQL).single()) shouldContain "entry_approval"
        validate(shipped, shippedBarriers) shouldBe null
    }

    @Test
    @Order(7)
    fun `Business V5 refuses the prior migration inventory and restoring a V4 checkpoint validates again`() {
        val harness = BusinessMetadataContractHarness(db)
        val old = flyway(listOf(shippedBusiness), business = true)
        val publicHistory = history()
        val priorBusinessHistory = businessHistory()
        val checkpoint = harness.checkpoint()
        try {
            migrateBusiness(businessV5)
            businessHistory() shouldContain "5"
            query("SELECT script FROM business_auth.flyway_schema_history WHERE version IS NULL") shouldContain
                "R__tenant_role_cardinality_downgrade_barrier.sql"
            shouldThrow<IllegalStateException> { invoke(old, "migrate") }.message shouldContain
                "Detected applied migration not resolved locally"
            shouldThrow<SQLException> { execute(documentedRollback()) }.message shouldContain
                "V79 rollback refused: later Business migrations (5) are applied"
            history() shouldBe publicHistory
        } finally {
            harness.restore(checkpoint)
        }
        history() shouldBe publicHistory
        businessHistory() shouldBe priorBusinessHistory
        invoke(flyway(listOf(shippedBusiness), business = true), "validate")
    }

    @Test
    @Order(8)
    fun `Business V6 restores a legacy empty quarantine marker and the V5 checkpoint still validates`() {
        migrateBusiness(businessV5)
        val knownBirth = stageLegacyBirthReceipts()
        execute(
            """
            WITH changed AS (
                UPDATE business_auth.installation SET restore_epoch = restore_epoch + 1,
                    authorization_revision = authorization_revision + 1 RETURNING restore_epoch, authorization_revision
            )
            INSERT INTO business_auth.command_receipts (
                id, command_identity_key, caller_principal_id, scope, command_kind, request_digest, state,
                result_ref, result_revision, correlation_id
            ) SELECT gen_random_uuid(), repeat('a', 64), gen_random_uuid(), 'business', 'installation.restore_quarantine',
                repeat('b', 64), 'APPLIED', 'restore_quarantine:epoch=' || restore_epoch, authorization_revision, gen_random_uuid()
                FROM changed
            """,
        )
        val harness = BusinessMetadataContractHarness(db)
        val checkpoint = harness.checkpoint()
        val originalHistory = businessHistory()
        val legacy = flyway(listOf(businessV5), business = true)
        try {
            migrateBusiness(repoFile("modules/app/src/main/resources/db/business-auth"))
            businessHistory() shouldContain "6"
            query("SELECT script FROM business_auth.flyway_schema_history WHERE version IS NULL") shouldContain
                "R__assignment_restore_downgrade_barrier.sql"
            query("SELECT count(*) FROM business_auth.assignment_restore_boundaries WHERE restore_epoch IS NOT NULL") shouldBe listOf("1")
            query("SELECT count(*) FROM business_auth.assignment_restore_observations") shouldBe listOf("0")
            query("SELECT assignment_id::text FROM business_auth.assignment_births") shouldBe listOf(knownBirth.toString())
            query("SELECT authorization_revision FROM business_auth.assignment_births") shouldBe listOf("2")
            shouldThrow<IllegalStateException> { invoke(legacy, "validate") }.message shouldContain "assignment restore downgrade barrier"
        } finally {
            harness.restore(checkpoint)
        }
        businessHistory() shouldBe originalHistory
        invoke(legacy, "validate")
    }

    /** Creates one attributable birth and one with two plausible creation receipts on the V5 schema. */
    private fun stageLegacyBirthReceipts(): UUID {
        val known = UUID.randomUUID()
        val ambiguous = UUID.randomUUID()
        execute(
            """
            INSERT INTO business_auth.principals (id, kind)
            VALUES ('$known', 'human'), ('$ambiguous', 'human');
            INSERT INTO business_auth.assignments (
                id, principal_id, principal_kind, role_namespace, role_id, standard_role_id,
                scope, tenant_id, provenance, valid_from
            )
            SELECT p.id, p.id, 'human', 'standard', selected_role.id, selected_role.id,
                   'tenant', tenant.id, 'legacy-birth-fixture', clock_timestamp()
              FROM business_auth.principals p
             CROSS JOIN (SELECT id FROM business_auth.standard_roles ORDER BY id LIMIT 1) selected_role
             CROSS JOIN (SELECT id FROM business_auth.tenants WHERE is_default) tenant
             WHERE p.id IN ('$known', '$ambiguous');
            INSERT INTO business_auth.command_receipts (
                id, command_identity_key, caller_principal_id, scope, tenant_id, command_kind,
                request_digest, state, result_ref, result_revision, correlation_id
            )
            SELECT gen_random_uuid(), repeat(input.token, 64), a.principal_id, 'tenant', a.tenant_id, 'assignment.grant',
                   repeat('f', 64), 'APPLIED', 'assignment:' || a.id, input.revision, gen_random_uuid()
              FROM (VALUES ('$known'::uuid, 'c', 2), ('$ambiguous'::uuid, 'd', 3), ('$ambiguous'::uuid, 'e', 4))
                input (assignment_id, token, revision)
              JOIN business_auth.assignments a ON a.id = input.assignment_id;
            UPDATE business_auth.installation SET authorization_revision = 4;
            """.trimIndent(),
        )
        return known
    }

    private fun stage(
        work: Path,
        name: String,
        source: File,
        keep: (Int) -> Boolean,
    ): File {
        val dir = work.resolve(name).toFile().also(File::mkdirs)
        source.listFiles { f -> f.isFile && f.name.endsWith(".sql") }.orEmpty().forEach { file ->
            val version =
                VERSION_REGEX
                    .matchEntire(file.name)
                    ?.groupValues
                    ?.get(1)
                    ?.toInt()
            if (version != null && keep(version)) Files.copy(file.toPath(), dir.toPath().resolve(file.name))
        }
        return dir
    }

    private fun documentedRollback(): String {
        val doc = repoFile("docs/metadata-db.md").readText()
        doc.split(ROLLBACK_START).size shouldBe 2
        val block = doc.substringAfter(ROLLBACK_START).substringBefore(ROLLBACK_END)
        block.contains("BEGIN;") shouldBe true
        return block.substringAfter("```sql").substringBefore("```").trim()
    }

    private fun history(): List<String?> =
        query("SELECT COALESCE(version, 'R') || '|' || description FROM public.flyway_schema_history ORDER BY installed_rank")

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
                st.executeQuery(sql).use { rs ->
                    buildList { while (rs.next()) add(rs.getString(1)) }
                }
            }
        }

    private fun migrate(vararg locations: File) {
        invoke(flyway(locations.toList(), business = false), "migrate")
    }

    private fun migrateBusiness(location: File) {
        invoke(flyway(listOf(location), business = true), "migrate")
    }

    private fun validate(vararg locations: File): String? =
        runCatching { invoke(flyway(locations.toList(), business = false), "validate") }.exceptionOrNull()?.message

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
            set("createSchemas", Boolean::class.javaPrimitiveType!!, true)
            set("table", String::class.java, "flyway_schema_history")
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
        const val TRUST_REVISION_COLUMN =
            "SELECT count(*) FROM information_schema.columns WHERE table_schema = 'public' " +
                "AND table_name = 'auth_providers' AND column_name = 'trust_revision'"

        val VERSION_REGEX = Regex("""^V(\d+)__.*\.sql$""")
        const val PREVIOUS_PUBLIC = 78
        const val SHIPPED_PUBLIC = 79
        const val PREVIOUS_BUSINESS = 3
        const val SHIPPED_BUSINESS = 4
        const val BARRIER_FILE = "R__browser_entry_approval_downgrade_barrier.sql"

        /** The barrier of V81: a V79 release neither ships it nor has the table it comments on. */
        val LATER_BARRIERS = setOf("R__oauth_grants_downgrade_barrier.sql")
        const val ROLLBACK_START = "<!-- v79-rollback:start -->"
        const val ROLLBACK_END = "<!-- v79-rollback:end -->"
        const val COLUMN_SQL =
            "SELECT count(*)::text FROM information_schema.columns " +
                "WHERE table_schema = 'public' AND table_name = 'auth_registry_audit' AND column_name = 'approval_id'"
        const val CHECK_SQL =
            "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = 'chk_write_transitions_authority'"

        /** One pending closure of each entry authority: a shared approval withdrawal and a Business entry end. */
        val ENTRY_CLOSURES =
            listOf(
                "entry-approval-closure" to
                    closure(
                        "entry-approval-closure",
                        "system",
                        "system",
                        "shared",
                        "entry_approval",
                        "8f1c2d3e-0000-4000-8000-000000000001",
                    ),
                "entry-binding-closure" to
                    closure(
                        "entry-binding-closure",
                        "business",
                        "business",
                        "business",
                        "binding",
                        "13:entry_binding|36:8f1c2d3e-0000-4000-8000-000000000002|5:entry",
                    ),
            )

        @Suppress("LongParameterList")
        fun closure(
            label: String,
            namespace: String,
            scope: String,
            authorityNamespace: String,
            authorityKind: String,
            authorityId: String,
        ): String =
            "INSERT INTO public.write_transitions (transition_id, command_id, command_digest, caller_kind, caller_id, client_id, " +
                "subject_id, action, namespace, scope, target_ref, target_pins_json, original_proof_digest, proof_kind, " +
                "proof_digest, proof_expires_at, expected_revision, pending_revision, active_revision, " +
                "authority_namespace, authority_kind, authority_id) VALUES (gen_random_uuid(), " +
                "sha256(convert_to('$label-command', 'UTF8')), sha256(convert_to('$label-digest', 'UTF8')), " +
                "'human', 'synthetic-admin', 'synthetic-client', 'synthetic-admin', 'authority.invalidate', '$namespace', " +
                "'$scope', '$label', '{\"v\":\"1\",\"action\":\"authority.invalidate\"}'::jsonb, " +
                "sha256(convert_to('$label-proof', 'UTF8')), 'admin', sha256(convert_to('$label-proof-now', 'UTF8')), " +
                "clock_timestamp() + INTERVAL '1 minute', 1, 2, 1, '$authorityNamespace', '$authorityKind', '$authorityId')"
    }
}

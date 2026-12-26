package co.datapipelines.integration

import co.datapipelines.application.admission.WriteAdmissionDigests
import co.datapipelines.application.admission.WriteAdmissionRepository
import co.datapipelines.application.business.BusinessMetadataRuntime
import co.datapipelines.application.directory.SharedLoginDirectoryCoordinator
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.SharedLoginDirectoryPort
import co.datapipelines.auth.SharedLoginDirectoryRepository
import co.datapipelines.auth.business.BusinessMetadataConfiguration
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessAdminOutcome
import co.datapipelines.authorization.BusinessAdminProof
import co.datapipelines.authorization.BusinessClientKind
import co.datapipelines.authorization.BusinessDefinitionOutcome
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessGrantResolution
import co.datapipelines.authorization.BusinessGrantResolveRequest
import co.datapipelines.web.config.AuthorityTransitionAutoConfiguration
import co.datapipelines.web.config.BusinessWebConfiguration
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.PlatformTransactionManager
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID

/**
 * Business metadata as it is shipped (#1292): the migrated schema, its rollback, the packaged `dp-admin`, the one façade
 * bean over a real database, and that nothing of it reaches the promotion tables.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PackagingBusinessMetadataContractTest {
    private val database: SharedE2e.SharedPostgresRef by lazy { SharedE2e.scratchDatabase("business_contract_1292") }
    private val rollbackDb: SharedE2e.SharedPostgresRef by lazy { SharedE2e.scratchDatabase("business_rollback_1292") }
    private val cliDb: SharedE2e.SharedPostgresRef by lazy { SharedE2e.scratchDatabase("business_cli_1292") }
    private val harness by lazy { BusinessMetadataContractHarness(database) }

    @BeforeAll
    fun startDatabase() {
        harness.provisionAndMigrate()
    }

    @BeforeEach
    fun emptyDatabase() {
        harness.reset()
    }

    @Test
    fun `switched on the context holds one façade whose four ports answer from the database`() {
        val runtimeLogin = DriverManagerDataSource(database.jdbcUrl, MetadataLogins.RUNTIME, database.password)
        ApplicationContextRunner()
            .withBean(JdbcTemplate::class.java, { JdbcTemplate(runtimeLogin) })
            .withBean("metadataTransactionManager", PlatformTransactionManager::class.java, { DataSourceTransactionManager(runtimeLogin) })
            .withBean(SharedLoginDirectoryPort::class.java, {
                SharedLoginDirectoryCoordinator(
                    SharedLoginDirectoryRepository(JdbcTemplate(runtimeLogin), jacksonObjectMapper()),
                    DataSourceTransactionManager(runtimeLogin),
                )
            })
            .withBean(AuthProviderRepository::class.java, { AuthProviderRepository(JdbcTemplate(runtimeLogin), jacksonObjectMapper()) })
            .withBean(WriteAdmissionRepository::class.java, { WriteAdmissionRepository(NamedParameterJdbcTemplate(runtimeLogin)) })
            .withBean(WriteAdmissionDigests::class.java, { WriteAdmissionDigests(ByteArray(DIGEST_KEY_BYTES) { 1 }) })
            .withConfiguration(AutoConfigurations.of(AuthorityTransitionAutoConfiguration::class.java))
            .withUserConfiguration(BusinessMetadataConfiguration::class.java, BusinessWebConfiguration::class.java)
            .withPropertyValues("datapipelines.business.enabled=true")
            .run { context ->
                val runtime = context.getBean(BusinessMetadataRuntime::class.java)
                val nobody = UUID.randomUUID()
                runtime.isActive shouldBe true
                runtime.directory.findPrincipal(nobody) shouldBe null
                runtime.grants
                    .resolve(BusinessGrantResolveRequest(nobody, nobody, "aud", nobody))
                    .shouldBeInstanceOf<BusinessGrantResolution.Rejected>()
                    .error shouldBe BusinessError.DENIED
                runtime.definitions.snapshot().shouldBeInstanceOf<BusinessDefinitionOutcome.Success<*>>()
                runtime.administration
                    .apply(BusinessAdminCommand.SetMultiTenantMode(enabled = true), 1L, BusinessAdminProof(nobody, retryId = "wiring"))
                    .shouldBeInstanceOf<BusinessAdminOutcome.Rejected>()
                    .reason shouldBe "caller_not_authorized"
            }
    }

    @Test
    fun `business_auth schema enforces hygiene, 5A_1 coverage, zero cross-schema FKs, and append-only audit`() {
        DriverManager.getConnection(database.jdbcUrl, database.username, database.password).use { conn ->
            verifySchemaHygiene(conn)
            verifySection5aCoverage(conn)
        }
        verifyAuditAppendOnlyAcrossAllModules()
    }

    @Test
    fun `rollback rehearsal drops business_auth cleanly on an isolated copy leaving public Flyway history untouched`() {
        MetadataLogins.provision(rollbackDb.jdbcUrl, rollbackDb.username, rollbackDb.password)
        DpAdminCli.migrateWithSplitLogins(rollbackDb)
        harness.migrateBusiness(rollbackDb)

        DriverManager.getConnection(rollbackDb.jdbcUrl, MetadataLogins.MIGRATOR, rollbackDb.password).use { conn ->
            val publicBefore = queryList(conn, "SELECT version FROM public.flyway_schema_history ORDER BY installed_rank")
            conn.createStatement().use { it.execute("DROP SCHEMA business_auth CASCADE") }
            val publicAfter = queryList(conn, "SELECT version FROM public.flyway_schema_history ORDER BY installed_rank")
            publicAfter shouldBe publicBefore
            queryList(conn, "SELECT nspname FROM pg_namespace WHERE nspname = 'business_auth'").shouldBeEmpty()
        }
    }

    @Test
    fun `packaged bootJar dp-admin enforces disabled gate, stdin-only proof, bootstrap, recovery, and redaction`() {
        MetadataLogins.provision(cliDb.jdbcUrl, cliDb.username, cliDb.password)
        DpAdminCli.migrateWithSplitLogins(cliDb)
        harness.migrateBusiness(cliDb)

        val admin1 = UUID.randomUUID()
        val admin2 = UUID.randomUUID()
        verifyDisabledAndArgvRefusal(admin1)
        val boot =
            runCli(
                true,
                null,
                "business-bootstrap",
                "--target",
                admin1.toString(),
                "--operator",
                "op-1",
                "--evidence",
                "ev-boot-cli",
                "--reason",
                "initial",
                "--revision",
                "1",
            )
        boot.exitCode shouldBe 0
        val token = boot.stdout.trim()
        boot.stderr shouldNotContain token

        val confirm =
            runCli(
                true,
                "$token\n",
                "business-confirm",
                "--target",
                admin1.toString(),
                "--revision",
                "1",
            )
        confirm.exitCode shouldBe 0
        confirm.stdout.trim() shouldBe "OK"
        confirm.stdout shouldNotContain token
        confirm.stderr shouldNotContain token

        verifyPackagedRecovery(admin2)
    }

    @Test
    fun `Business rows stay out of every promotion table`() {
        val marker = "LOCAL_BIZ_MARKER_1292_SECRET"
        harness.openReplica().use { replica ->
            val biz = BusinessContractScenario(harness, replica)
            val admin = biz.administrator()
            listOf(
                BusinessAdminCommand.SetMultiTenantMode(enabled = true),
                BusinessAdminCommand.CreateTenant(UUID.randomUUID(), "mk-tenant", marker),
                BusinessAdminCommand.RegisterClient(UUID.randomUUID(), "mk-client", BusinessClientKind.BROWSER),
                BusinessAdminCommand.CreateCustomRole(UUID.randomUUID(), "custom.marker"),
                BusinessAdminCommand.UpsertDatasourceBinding(UUID.randomUUID(), UUID.randomUUID(), marker, "pg_local"),
            ).forEach { biz.applied(it, admin) }
        }
        verifyNoSyntheticLeakInPromotionTables(marker)
    }

    @Test
    fun `every reason code in the Business sources is documented`() {
        val application = File(harness.root, "modules/application/src/main/kotlin/co/datapipelines/application/business")
        val setup = File(harness.root, "modules/auth/src/main/kotlin/co/datapipelines/auth/business/BusinessSetupService.kt")
        val sources = application.walkTopDown().filter { it.extension == "kt" }.toList() + setup
        val notReasons = setOf("standard_role", "authorization_revision", "prepare_disable", "f02_close", "decision_id", "writer_id")
        val used =
            sources
                .flatMap { REASON_LITERAL.findAll(it.readText()).map { match -> match.groupValues[1] } }
                .filter { it !in notReasons }
                .toSet()
        val documented =
            File(harness.root, "docs/enums.md").readText().substringAfter("### 64.1").substringBefore("\n---")

        (used.size > REASON_FLOOR) shouldBe true
        used.filter { "`$it`" !in documented }.shouldBeEmpty()
    }

    private fun verifySchemaHygiene(conn: Connection) {
        val tables =
            queryList(
                conn,
                "SELECT table_name FROM information_schema.tables " +
                    "WHERE table_schema = 'business_auth' AND table_type = 'BASE TABLE' ORDER BY 1",
            )
        // #1292 V1 left 30; #1293 V2 adds 5; #1337 V3 adds identity_link_intents and identity_link_attempts;
        // #1338 V4 adds applications and client_entries; #1339 V5 adds assignment_hold_members and V6 adds eight restore tables;
        // #1239 V7 adds seventeen OAuth, session bearer and page proof tables.
        tables.size shouldBe 65
        tables shouldContain "flyway_schema_history"
        tables shouldContain "assignment_hold_members"
        queryList(conn, "SELECT trigger_name FROM information_schema.triggers WHERE trigger_schema = 'business_auth'").shouldBeEmpty()
        queryList(
            conn,
            "SELECT table_name || '.' || column_name FROM information_schema.columns " +
                "WHERE table_schema = 'business_auth' AND table_name <> 'flyway_schema_history' " +
                "AND data_type = 'timestamp without time zone'",
        ).shouldBeEmpty()
        queryList(
            conn,
            "SELECT table_name || '.' || column_name FROM information_schema.columns " +
                "WHERE table_schema = 'business_auth' AND ((data_type = 'jsonb') <> (column_name LIKE '%\\_json'))",
        ).shouldBeEmpty()
        queryList(
            conn,
            "SELECT c.conname FROM pg_constraint c " +
                "JOIN pg_class src ON src.oid = c.conrelid JOIN pg_namespace sn ON sn.oid = src.relnamespace " +
                "JOIN pg_class dst ON dst.oid = c.confrelid JOIN pg_namespace dn ON dn.oid = dst.relnamespace " +
                "WHERE sn.nspname = 'business_auth' AND c.contype = 'f' AND dn.nspname = 'public' " +
                "AND dst.relname IN ('users', 'workspace_members')",
        ).shouldBeEmpty()
        queryList(conn, "SELECT table_name FROM information_schema.tables WHERE table_schema = 'customer_auth'").shouldBeEmpty()
    }

    private fun verifySection5aCoverage(conn: Connection) {
        val tables =
            queryList(
                conn,
                "SELECT table_name FROM information_schema.tables " +
                    "WHERE table_schema = 'business_auth' AND table_type = 'BASE TABLE' AND table_name <> 'flyway_schema_history'",
            )
        val docText = File(harness.root, "docs/metadata-db.md").readText()
        val section5a = docText.substringAfter("## 5A.").substringBefore("\n## ")
        val documentedBusiness =
            Regex("""^\|\s*`business_auth\.([a-z_]+)`\s*\|""", RegexOption.MULTILINE)
                .findAll(section5a)
                .map { it.groupValues[1] }
                .toList()
        documentedBusiness shouldContainExactlyInAnyOrder tables
    }

    private fun verifyAuditAppendOnlyAcrossAllModules() {
        val forbidden = Regex("""(?i)\b(UPDATE|DELETE\s+FROM|TRUNCATE)\s+(?:ONLY\s+)?business_auth\.audit_events\b""")
        val offenders =
            File(harness.root, "modules")
                .walkTopDown()
                .filter { it.isFile && it.path.contains("/src/main/") && it.extension in setOf("kt", "sql") }
                .flatMap { f -> forbidden.findAll(f.readText()).map { "${f.name}: ${it.value}" }.toList() }
                .toList()
        offenders.shouldBeEmpty()
    }

    private fun verifyDisabledAndArgvRefusal(admin1: UUID) {
        val disabled =
            runCli(
                false,
                null,
                "business-bootstrap",
                "--target",
                admin1.toString(),
                "--operator",
                "op-1",
                "--evidence",
                "ev-disabled",
                "--reason",
                "test",
                "--revision",
                "1",
            )
        disabled.exitCode shouldBe 1
        disabled.stdout.trim() shouldBe ""

        val argvProof =
            runCli(
                true,
                null,
                "business-confirm",
                "--target",
                admin1.toString(),
                "--revision",
                "1",
                "--proof",
                "SYNTHETIC_PROOF_MARKER_1292",
            )
        argvProof.exitCode shouldBe 2
        argvProof.stderr shouldNotContain "SYNTHETIC_PROOF_MARKER_1292"
    }

    private fun verifyPackagedRecovery(admin2: UUID) {
        val baseArgs =
            arrayOf(
                "business-recover",
                "--target",
                admin2.toString(),
                "--operator",
                "op-1",
                "--reviewer",
                "rev-2",
                "--revision",
                "2",
            )
        val blocked = runCli(true, null, *baseArgs, "--evidence", "ev-rec-blocked", "--reason", "not_lost")
        blocked.exitCode shouldBe 1
        blocked.stdout.trim() shouldBe ""

        // Simulate total admin loss; verify packaged recovery restores administration without linking an identity.
        DriverManager.getConnection(cliDb.jdbcUrl, MetadataLogins.MIGRATOR, cliDb.password).use { conn ->
            conn.createStatement().use { it.executeUpdate("UPDATE business_auth.assignments SET status = 'REVOKED', revoked_at = NOW()") }
        }
        val rec = runCli(true, null, *baseArgs, "--evidence", "ev-rec-cli", "--reason", "break_glass")
        rec.exitCode shouldBe 0
        val recToken = rec.stdout.trim()
        val recConfirm = runCli(true, "$recToken\n", "business-confirm", "--target", admin2.toString(), "--revision", "2")
        recConfirm.exitCode shouldBe 0
        recConfirm.stdout.trim() shouldBe "OK"
        recConfirm.stdout shouldNotContain recToken
        recConfirm.stderr shouldNotContain recToken
        DriverManager.getConnection(cliDb.jdbcUrl, MetadataLogins.RUNTIME, cliDb.password).use { conn ->
            queryList(conn, "SELECT id::text FROM business_auth.identity_links").shouldBeEmpty()
        }
    }

    private fun runCli(
        businessEnabled: Boolean,
        stdinText: String?,
        vararg args: String,
    ): DpAdminCli.Result = harness.runPackagedDpAdmin(cliDb, businessEnabled, stdinText, *args)

    private fun verifyNoSyntheticLeakInPromotionTables(marker: String) {
        DriverManager.getConnection(database.jdbcUrl, database.username, database.password).use { conn ->
            val leaked =
                queryList(
                    conn,
                    "SELECT canonical_identity FROM public.promotion_staged_version " +
                        "WHERE convert_from(portable_bytes, 'UTF8') LIKE '%$marker%' " +
                        "OR pins_json::text LIKE '%$marker%' OR local_requirements_json::text LIKE '%$marker%' " +
                        "UNION ALL SELECT operation_id::text FROM public.promotion_receipt " +
                        "WHERE convert_from(receipt_bytes, 'UTF8') LIKE '%$marker%' " +
                        "UNION ALL SELECT operation_id::text FROM public.promotion_send " +
                        "WHERE step_pushes_json::text LIKE '%$marker%' OR receipts_json::text LIKE '%$marker%'",
                )
            leaked.shouldBeEmpty()
        }
    }

    private companion object {
        /** A whole string literal in snake case: every reason code is one, and little else is. */
        val REASON_LITERAL = Regex("\"([a-z]+(?:_[a-z0-9]+)+)\"")
        const val REASON_FLOOR = 120
        const val DIGEST_KEY_BYTES = 32
    }
}

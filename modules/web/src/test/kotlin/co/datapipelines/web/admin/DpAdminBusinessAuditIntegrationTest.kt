package co.datapipelines.web.admin

import ch.qos.logback.classic.Logger
import co.datapipelines.auth.business.BusinessDigestSupport
import co.datapipelines.logcapture.SnapshotListAppender
import co.datapipelines.web.MetadataLogins
import co.datapipelines.web.SharedPostgres
import co.datapipelines.web.TestRepoFiles
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.slf4j.LoggerFactory
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionTemplate
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.util.UUID

/** The Business subcommands of `dp-admin`, run in this process against a real database (#1292 A7). */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DpAdminBusinessAuditIntegrationTest {
    private val scratch = SharedPostgres.scratchDatabase("dp_admin_business").also(::migrate)
    private val jdbc = JdbcTemplate(DriverManagerDataSource(scratch.jdbcUrl, MetadataLogins.RUNTIME, scratch.password))

    private fun migrate(database: SharedPostgres.DatabaseRef) {
        MetadataLogins.provision(database.jdbcUrl, database.username, database.password)
        val dataSource = DriverManagerDataSource(database.jdbcUrl, MetadataLogins.MIGRATOR, database.password)
        val owner = JdbcTemplate(dataSource)
        val resources = "modules/app/src/main/resources/db"
        TestRepoFiles.migrationPaths().forEach { path -> owner.execute(MetadataLogins.migration(TestRepoFiles.read(path))) }
        owner.execute("CREATE SCHEMA IF NOT EXISTS business_auth")
        val transactions = TransactionTemplate(DataSourceTransactionManager(dataSource))
        TestRepoFiles.migrationPaths("$resources/business-auth").forEach { path ->
            transactions.executeWithoutResult { owner.execute(MetadataLogins.migration(TestRepoFiles.read(path))) }
        }
        owner.execute(TestRepoFiles.read("$resources/reconciliation/V78__shared_login_directory_reconcile.sql"))
    }

    private data class Run(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
        val logs: List<String>,
    )

    private fun dpAdmin(
        vararg args: String,
        stdin: String = "",
        url: String = scratch.jdbcUrl,
    ): Run {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val appender = SnapshotListAppender()
        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        val exitCode =
            try {
                DpAdminMain.executeWithSeams(
                    args = arrayOf(*args),
                    out = PrintStream(out, true, StandardCharsets.UTF_8),
                    err = PrintStream(err, true, StandardCharsets.UTF_8),
                    propertyOverrides =
                        mapOf(
                            "spring.datasource.url" to url,
                            "spring.datasource.username" to MetadataLogins.RUNTIME,
                            "spring.datasource.password" to scratch.password,
                            "datapipelines.business.enabled" to "true",
                        ),
                    // The context start resets logging, so the capture begins after it.
                    extraInitializers =
                        listOf(
                            ApplicationContextInitializer<ConfigurableApplicationContext> { root.addAppender(appender) },
                        ),
                    stdin = stdin.byteInputStream(),
                )
            } finally {
                root.detachAppender(appender)
            }
        return Run(exitCode, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8), appender.messages())
    }

    private fun issue(
        subcommand: String,
        target: UUID,
        revision: Long,
        vararg more: String,
    ) = dpAdmin(
        subcommand,
        "--target",
        target.toString(),
        "--operator",
        "op-1",
        "--evidence",
        "ticket-1",
        "--reason",
        "drill",
        "--revision",
        revision.toString(),
        *more,
    )

    private fun confirm(
        target: UUID,
        proof: String,
        revision: Long,
    ) = dpAdmin("business-confirm", "--target", target.toString(), "--revision", revision.toString(), stdin = "$proof\n")

    @Test
    fun `every refused Business command leaves one row and shows its proof to nobody`() {
        val administrator = UUID.randomUUID()
        val issued = issue("business-bootstrap", administrator, revision = 1L)
        withClue(issued.stderr) { issued.exitCode shouldBe 0 }
        confirm(administrator, issued.stdout.trim(), revision = 1L).exitCode shouldBe 0
        val known = auditIds()

        val target = UUID.randomUUID()
        val marker = "marker-${UUID.randomUUID()}"
        val refused =
            listOf(
                issue("business-bootstrap", target, revision = 2L) to Expected("business.bootstrap.issue", "already_bootstrapped", "op-1"),
                issue("business-recover", target, 2L, "--reviewer", "rev-1") to
                    Expected("business.recovery.issue", "recovery_not_eligible", "op-1", "rev-1"),
                confirm(administrator, marker, revision = 2L) to Expected("business.setup.confirm", "proof_invalid", "op-1"),
            )

        refused.forEach { (run, expected) ->
            run.exitCode shouldBe 1
            run.stdout shouldBe ""
            run.stderr shouldContain expected.reason
            run.logs.shouldNotBeEmpty()
        }
        val rows =
            jdbc.queryForList("SELECT * FROM business_auth.audit_events").filter { it["id"] !in known }
        rows.map { Expected(it["action"], it["reason_code"], it["operator_id"], it["reviewer_id"]) }.toSet() shouldBe
            refused.map { it.second }.toSet()
        rows.map { it["outcome"] } shouldBe List(refused.size) { "DENIED" }
        rows.map { it["subject_principal_id"] }.toSet() shouldBe setOf(target, administrator)

        listOf(marker, BusinessDigestSupport.sha256Hex(marker)).forEach { secret ->
            rows.toString() shouldNotContain secret
            refused.forEach { (run, _) -> (run.stderr + run.logs) shouldNotContain secret }
        }
    }

    private data class Expected(
        val action: Any?,
        val reason: String,
        val operator: Any?,
        val reviewer: Any? = null,
    ) {
        constructor(action: Any?, reason: Any?, operator: Any?, reviewer: Any?) : this(action, reason.toString(), operator, reviewer)
    }

    private fun auditIds(): Set<Any?> = jdbc.queryForList("SELECT id FROM business_auth.audit_events").map { it["id"] }.toSet()

    @Test
    fun `without the schema a Business command says only what kind of failure it met`() {
        val bare = SharedPostgres.postgres.jdbcUrl
        val run =
            dpAdmin("business-confirm", "--target", UUID.randomUUID().toString(), "--revision", "1", stdin = "no-proof\n", url = bare)
        run.exitCode shouldBe 1
        run.stderr shouldContain "Business metadata is not available"
        run.stderr shouldNotContain "SELECT"
    }
}
